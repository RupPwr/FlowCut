#include "audio/NativeAudioMixerPipeline.h"

#include <android/log.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutAudioMixer";
constexpr int64_t kChunkDurationUs =
    (static_cast<int64_t>(NativeAudioMixerPipeline::kMixChunkFrames) * 1000000LL) /
    NativeAudioMixerPipeline::kOutputSampleRate; // 5000 us
constexpr int64_t kTrackPreopenAheadUs = 1500000;  // 1.5 s lookahead
constexpr int64_t kTrackEvictBehindUs = 250000;    // 250 ms behind cursor
constexpr int64_t kSeekToleranceUs = 45000;        // 45 ms drift threshold before re-seek
constexpr uint32_t kTargetBufferFramesPlaying = 28800; // 600 ms ahead while playing
constexpr uint32_t kTargetBufferFramesPaused = 4800;   // 100 ms primed while paused

int64_t resolveFileLength(int fd, int64_t requested) {
    if (requested > 0) return requested;
    struct stat st {};
    if (::fstat(fd, &st) == 0 && st.st_size > 0) return static_cast<int64_t>(st.st_size);
    const off_t endPos = ::lseek(fd, 0, SEEK_END);
    if (endPos > 0) {
        ::lseek(fd, 0, SEEK_SET);
        return static_cast<int64_t>(endPos);
    }
    return 0x7fffffffLL;
}

} // namespace

NativeAudioMixerPipeline::NativeAudioMixerPipeline(NativeMasterClock& clock)
    : clock_(clock),
      mixScratch_(static_cast<size_t>(kMixChunkFrames) * kOutputChannels, 0.0f),
      trackScratch_(static_cast<size_t>(kMixChunkFrames) * kOutputChannels, 0.0f) {}

NativeAudioMixerPipeline::~NativeAudioMixerPipeline() {
    releaseAll();
}

bool NativeAudioMixerPipeline::configureTracks(const std::vector<NativeAudioTrackSpec>& specs) {
    std::vector<NativeAudioTrackSpec> duplicated;
    duplicated.reserve(specs.size());

    for (const auto& s : specs) {
        if (s.fd < 0 || s.timelineEndUs <= s.timelineStartUs) continue;
        const int dupFd = ::dup(s.fd);
        if (dupFd < 0) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup(fd) failed while staging audio track");
            continue;
        }
        NativeAudioTrackSpec copy = s;
        copy.fd = dupFd;
        copy.length = resolveFileLength(dupFd, s.length);
        copy.timelineStartUs = std::max<int64_t>(0, s.timelineStartUs);
        copy.timelineEndUs = std::max<int64_t>(copy.timelineStartUs + 1, s.timelineEndUs);
        copy.sourceInUs = std::max<int64_t>(0, s.sourceInUs);
        copy.volume = std::clamp(s.volume, 0.0f, 2.0f);
        copy.fadeInUs = std::max<int64_t>(0, s.fadeInUs);
        copy.fadeOutUs = std::max<int64_t>(0, s.fadeOutUs);
        copy.speed = (std::isfinite(s.speed) && s.speed > 0.01f)
            ? std::clamp(s.speed, 0.25f, 4.0f)
            : 1.0f;
        duplicated.push_back(copy);
    }

    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        for (const auto& oldSpec : pendingSpecs_) {
            if (oldSpec.fd >= 0) ::close(oldSpec.fd);
        }
        pendingSpecs_ = std::move(duplicated);
        configuredTrackCount_.store(pendingSpecs_.size(), std::memory_order_relaxed);
        hasPendingConfig_ = true;
        stopRequested_ = false;
        if (!workerStarted_) {
            workerStarted_ = true;
            workerThread_ = std::thread(&NativeAudioMixerPipeline::workerLoop, this);
        }
    }
    controlCv_.notify_all();
    return true;
}

void NativeAudioMixerPipeline::setTransitions(const std::vector<NativeTransitionItem>& transitions) {
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        pendingTransitions_.clear();
        for (const auto& tr : transitions) {
            if (tr.typeGlId > 0 && tr.durationUs > 0 && tr.timelineEndUs > tr.timelineStartUs) {
                pendingTransitions_.push_back(tr);
            }
        }
        hasPendingTransitions_ = true;
    }
    controlCv_.notify_all();
}

void NativeAudioMixerPipeline::notifySeekOrWake() {
    masterMixBuffer_.requestFlush();
    controlCv_.notify_all();
}

void NativeAudioMixerPipeline::releaseAll() {
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        stopRequested_ = true;
        for (const auto& oldSpec : pendingSpecs_) {
            if (oldSpec.fd >= 0) ::close(oldSpec.fd);
        }
        pendingSpecs_.clear();
        pendingTransitions_.clear();
        hasPendingConfig_ = false;
        hasPendingTransitions_ = false;
    }
    masterMixBuffer_.requestFlush();
    controlCv_.notify_all();

    if (workerThread_.joinable()) {
        workerThread_.join();
    }
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        workerStarted_ = false;
    }
    closeAllTrackEntries();
    masterMixBuffer_.clearWhenStopped();
    configuredTrackCount_.store(0, std::memory_order_relaxed);
}

void NativeAudioMixerPipeline::closeAllTrackEntries() {
    for (auto& entry : tracks_) {
        if (entry.decoder) {
            entry.decoder->close();
            entry.decoder.reset();
        }
        if (entry.ownedFd >= 0) {
            ::close(entry.ownedFd);
            entry.ownedFd = -1;
        }
        entry.spec.fd = -1;
    }
    tracks_.clear();
}

void NativeAudioMixerPipeline::applyPendingTracksLocked() {
    std::vector<NativeAudioTrackSpec> incoming = std::move(pendingSpecs_);
    pendingSpecs_.clear();
    hasPendingConfig_ = false;

    closeAllTrackEntries();
    tracks_.reserve(incoming.size());
    for (const auto& s : incoming) {
        TrackEntry entry;
        entry.spec = s;
        entry.ownedFd = s.fd;
        tracks_.push_back(std::move(entry));
    }
    configuredTrackCount_.store(tracks_.size(), std::memory_order_relaxed);
    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Configured %zu unlimited FFmpeg audio track(s) (48kHz stereo float32)",
        tracks_.size()
    );
}

void NativeAudioMixerPipeline::resetForSeek(int64_t targetTimelineUs) {
    mixCursorUs_ = std::max<int64_t>(0, targetTimelineUs);
    masterMixBuffer_.requestFlush();
    for (auto& entry : tracks_) {
        entry.expectedSourceUs = -1;
    }
}

bool NativeAudioMixerPipeline::configureTracksOffline(
    const std::vector<NativeAudioTrackSpec>& specs,
    const std::vector<NativeTransitionItem>& transitions
) {
    releaseAll();
    activeTransitions_.clear();
    for (const auto& tr : transitions) {
        if (tr.typeGlId > 0 && tr.durationUs > 0 && tr.timelineEndUs > tr.timelineStartUs) {
            activeTransitions_.push_back(tr);
        }
    }

    tracks_.reserve(specs.size());
    for (const auto& s : specs) {
        if (s.fd < 0 || s.timelineEndUs <= s.timelineStartUs) continue;
        const int dupFd = ::dup(s.fd);
        if (dupFd < 0) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup(fd) failed while staging offline audio track");
            continue;
        }
        TrackEntry entry;
        entry.spec = s;
        entry.spec.fd = dupFd;
        entry.spec.length = resolveFileLength(dupFd, s.length);
        entry.spec.timelineStartUs = std::max<int64_t>(0, s.timelineStartUs);
        entry.spec.timelineEndUs = std::max<int64_t>(entry.spec.timelineStartUs + 1, s.timelineEndUs);
        entry.spec.sourceInUs = std::max<int64_t>(0, s.sourceInUs);
        entry.spec.volume = std::clamp(s.volume, 0.0f, 2.0f);
        entry.spec.fadeInUs = std::max<int64_t>(0, s.fadeInUs);
        entry.spec.fadeOutUs = std::max<int64_t>(0, s.fadeOutUs);
        entry.spec.speed = (std::isfinite(s.speed) && s.speed > 0.01f)
            ? std::clamp(s.speed, 0.25f, 4.0f)
            : 1.0f;
        entry.ownedFd = dupFd;
        tracks_.push_back(std::move(entry));
    }
    configuredTrackCount_.store(tracks_.size(), std::memory_order_relaxed);
    mixCursorUs_ = 0;
    return true;
}

void NativeAudioMixerPipeline::renderOfflineFrames(
    int64_t startTimelineUs,
    float* outInterleavedStereo,
    int32_t frameCount
) {
    if (outInterleavedStereo == nullptr || frameCount <= 0) return;
    mixWindowIntoBuffer(std::max<int64_t>(0, startTimelineUs), outInterleavedStereo, frameCount);

    // Gentle soft-clip limiter so multi-track sums never wrap/distort in AAC encoding.
    const size_t totalSamples = static_cast<size_t>(frameCount) * kOutputChannels;
    for (size_t i = 0; i < totalSamples; ++i) {
        const float s = outInterleavedStereo[i];
        if (!std::isfinite(s)) {
            outInterleavedStereo[i] = 0.0f;
        } else if (s > 1.0f || s < -1.0f) {
            outInterleavedStereo[i] = std::tanh(s);
        }
    }
}

void NativeAudioMixerPipeline::mixWindowIntoBuffer(
    int64_t chunkStartUs,
    float* outInterleavedStereo,
    int32_t frameCount
) {
    if (outInterleavedStereo == nullptr || frameCount <= 0) return;

    const int64_t chunkDurUs =
        (static_cast<int64_t>(frameCount) * 1000000LL) / kOutputSampleRate;
    const int64_t chunkEndUs = chunkStartUs + std::max<int64_t>(1, chunkDurUs);
    std::memset(outInterleavedStereo, 0, static_cast<size_t>(frameCount) * kOutputChannels * sizeof(float));

    if (trackScratch_.size() < static_cast<size_t>(frameCount) * kOutputChannels) {
        trackScratch_.resize(static_cast<size_t>(frameCount) * kOutputChannels, 0.0f);
    }

    const int64_t preopenHorizonUs = chunkEndUs + kTrackPreopenAheadUs;
    const int64_t evictBeforeUs = std::max<int64_t>(0, chunkStartUs - kTrackEvictBehindUs);

    for (auto& entry : tracks_) {
        const auto& s = entry.spec;

        // Evict decoders well behind cursor or well ahead of lookahead horizon to bound FDs/RAM.
        const bool inWindow = (s.timelineEndUs >= evictBeforeUs && s.timelineStartUs <= preopenHorizonUs);
        if (!inWindow) {
            if (entry.decoder) {
                entry.decoder->close();
                entry.decoder.reset();
                entry.expectedSourceUs = -1;
            }
            continue;
        }

        // Skip muted tracks from active decoding while keeping them eligible if unmuted later.
        if (s.muted || s.volume <= 0.0001f) {
            continue;
        }

        // Lazily open FFmpeg decoder for tracks entering lookahead window.
        if (!entry.decoder && !entry.openFailed) {
            auto dec = std::make_unique<NativeAudioTrackDecoder>();
            if (dec->open(entry.ownedFd, s.length)) {
                entry.decoder = std::move(dec);
                entry.expectedSourceUs = -1;
            } else {
                entry.openFailed = true;
                continue;
            }
        }
        if (!entry.decoder) continue;

        // Check whether track actually overlaps [chunkStartUs, chunkEndUs).
        const int64_t overlapStartUs = std::max(chunkStartUs, s.timelineStartUs);
        const int64_t overlapEndUs = std::min(chunkEndUs, s.timelineEndUs);
        if (overlapEndUs <= overlapStartUs) {
            continue;
        }

        const int32_t startFrame = std::clamp<int32_t>(
            static_cast<int32_t>(((overlapStartUs - chunkStartUs) * kOutputSampleRate) / 1000000LL),
            0,
            frameCount
        );
        const int32_t endFrame = std::clamp<int32_t>(
            static_cast<int32_t>(((overlapEndUs - chunkStartUs) * kOutputSampleRate) / 1000000LL),
            startFrame,
            frameCount
        );
        const int32_t activeFrames = endFrame - startFrame;
        if (activeFrames <= 0) continue;

        // Compute exact expected source timestamp for overlapStartUs.
        const int64_t localStartUs = overlapStartUs - s.timelineStartUs;
        const int64_t desiredSourceUs = s.sourceInUs + static_cast<int64_t>(
            std::llround(static_cast<double>(localStartUs) * static_cast<double>(s.speed))
        );

        if (entry.expectedSourceUs < 0 ||
            std::abs(entry.expectedSourceUs - desiredSourceUs) > kSeekToleranceUs) {
            if (!entry.decoder->seekToSourceUs(desiredSourceUs)) {
                continue;
            }
            entry.expectedSourceUs = desiredSourceUs;
        }

        const int32_t readFrames = entry.decoder->readStereoFrames(
            trackScratch_.data(),
            activeFrames,
            s.speed
        );
        if (readFrames <= 0) {
            continue;
        }

        const int64_t clipDurUs = s.timelineEndUs - s.timelineStartUs;
        const double usPerFrame = 1000000.0 / static_cast<double>(kOutputSampleRate);
        const bool isMainTrack = (s.trackKind == static_cast<int32_t>(NativeAudioTrackKind::MainClip));

        for (int32_t f = 0; f < readFrames; ++f) {
            const int64_t frameOffsetUs = static_cast<int64_t>(std::llround(static_cast<double>(f) * usPerFrame));
            const int64_t frameLocalUs = localStartUs + frameOffsetUs;
            float gain = NativeAudioTrackDecoder::computeEnvelopeGain(
                frameLocalUs,
                clipDurUs,
                s.fadeInUs,
                s.fadeOutUs,
                s.volume,
                s.muted
            );
            if (gain <= 0.0001f) continue;

            if (isMainTrack && !activeTransitions_.empty()) {
                const int64_t frameTimelineUs = overlapStartUs + frameOffsetUs;
                constexpr int64_t kBoundaryTolUs = 2000; // 2ms alignment tolerance
                for (const auto& tr : activeTransitions_) {
                    if (frameTimelineUs >= tr.timelineStartUs && frameTimelineUs <= tr.timelineEndUs) {
                        if (std::abs(s.timelineEndUs - tr.timelineEndUs) <= kBoundaryTolUs) {
                            gain *= NativeAudioTrackDecoder::computeEqualPowerCrossfadeGain(
                                frameTimelineUs, tr.timelineStartUs, tr.timelineEndUs, /*isOutgoing=*/true
                            );
                        } else if (std::abs(s.timelineStartUs - tr.timelineStartUs) <= kBoundaryTolUs) {
                            gain *= NativeAudioTrackDecoder::computeEqualPowerCrossfadeGain(
                                frameTimelineUs, tr.timelineStartUs, tr.timelineEndUs, /*isOutgoing=*/false
                            );
                        }
                    }
                }
            }
            if (gain <= 0.0001f) continue;

            const size_t dstIdx = static_cast<size_t>(startFrame + f) * kOutputChannels;
            const size_t srcIdx = static_cast<size_t>(f) * kOutputChannels;
            outInterleavedStereo[dstIdx] += trackScratch_[srcIdx] * gain;
            outInterleavedStereo[dstIdx + 1] += trackScratch_[srcIdx + 1] * gain;
        }

        const double sourceAdvanceUs =
            (static_cast<double>(readFrames) * 1000000.0 / static_cast<double>(kOutputSampleRate)) *
            static_cast<double>(s.speed);
        entry.expectedSourceUs += static_cast<int64_t>(std::llround(sourceAdvanceUs));
    }
}

void NativeAudioMixerPipeline::renderNextMixChunk() {
    const int64_t chunkStartUs = mixCursorUs_;
    const int64_t chunkEndUs = chunkStartUs + kChunkDurationUs;
    mixWindowIntoBuffer(chunkStartUs, mixScratch_.data(), kMixChunkFrames);
    masterMixBuffer_.writeFrames(mixScratch_.data(), static_cast<uint32_t>(kMixChunkFrames));
    mixCursorUs_ = chunkEndUs;
}

void NativeAudioMixerPipeline::workerLoop() {
    observedSeekGen_ = clock_.getSeekGeneration();
    mixCursorUs_ = clock_.getCurrentTimelineUs();

    while (true) {
        bool shouldStop = false;
        bool configChanged = false;
        {
            std::unique_lock<std::mutex> lock(controlMutex_);
            if (stopRequested_) {
                shouldStop = true;
            } else {
                if (hasPendingConfig_) {
                    applyPendingTracksLocked();
                    configChanged = true;
                }
                if (hasPendingTransitions_) {
                    activeTransitions_ = pendingTransitions_;
                    hasPendingTransitions_ = false;
                }
            }
        }
        if (shouldStop) break;

        const uint64_t seekGen = clock_.getSeekGeneration();
        if (configChanged || seekGen != observedSeekGen_) {
            observedSeekGen_ = seekGen;
            resetForSeek(clock_.getCurrentTimelineUs());
        }

        const bool playing = clock_.isPlaying();
        const uint32_t targetBuffered = playing ? kTargetBufferFramesPlaying : kTargetBufferFramesPaused;
        const uint32_t currentlyBuffered = masterMixBuffer_.availableRead();
        const uint32_t freeSpace = masterMixBuffer_.availableWrite();

        if (currentlyBuffered < targetBuffered && freeSpace >= static_cast<uint32_t>(kMixChunkFrames)) {
            renderNextMixChunk();
            continue;
        }

        // Park cleanly when buffer is full (playing) or primed (paused).
        std::unique_lock<std::mutex> lock(controlMutex_);
        if (stopRequested_ || hasPendingConfig_ || hasPendingTransitions_) continue;
        if (playing) {
            controlCv_.wait_for(lock, std::chrono::milliseconds(8), [&]() {
                return stopRequested_ || hasPendingConfig_ || hasPendingTransitions_ ||
                       clock_.getSeekGeneration() != observedSeekGen_;
            });
        } else {
            controlCv_.wait(lock, [&]() {
                return stopRequested_ || hasPendingConfig_ || hasPendingTransitions_ ||
                       clock_.isPlaying() ||
                       clock_.getSeekGeneration() != observedSeekGen_;
            });
        }
    }

    closeAllTrackEntries();
}

} // namespace flowcut
