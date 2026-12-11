#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeAudioLimiter.h"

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
      trackScratch_(static_cast<size_t>(kMixChunkFrames) * kOutputChannels, 0.0f),
      sidechainActivityScratch_(static_cast<size_t>(kMixChunkFrames), 0.0f) {}

NativeAudioMixerPipeline::~NativeAudioMixerPipeline() {
    releaseAll();
}

bool NativeAudioMixerPipeline::configureTracks(const std::vector<NativeAudioTrackSpec>& specs) {
    std::vector<StagedTrack> duplicated;
    duplicated.reserve(specs.size());

    for (const auto& s : specs) {
        if (s.fd < 0 || s.timelineEndUs <= s.timelineStartUs) continue;
        auto sharedFd = sharedFdPool_.acquire(s.fd);
        if (!sharedFd || !sharedFd->valid()) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup(fd) failed while staging audio track");
            continue;
        }
        NativeAudioTrackSpec copy = s;
        copy.fd = sharedFd->fd();
        copy.length = resolveFileLength(sharedFd->fd(), s.length);
        copy.timelineStartUs = std::max<int64_t>(0, s.timelineStartUs);
        copy.timelineEndUs = std::max<int64_t>(copy.timelineStartUs + 1, s.timelineEndUs);
        copy.sourceInUs = std::max<int64_t>(0, s.sourceInUs);
        copy.volume = std::clamp(s.volume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume);
        copy.fadeInUs = std::max<int64_t>(0, s.fadeInUs);
        copy.fadeOutUs = std::max<int64_t>(0, s.fadeOutUs);
        copy.speed = (std::isfinite(s.speed) && s.speed > 0.01f)
            ? std::clamp(s.speed, audio_dsp::kMinAudioSpeed, audio_dsp::kMaxAudioSpeed)
            : 1.0f;
        copy.dsp.sanitize();
        if (!copy.volumeKeyframes.empty()) {
            for (auto& kf : copy.volumeKeyframes) {
                kf.localTimeMs = std::max<int64_t>(0, kf.localTimeMs);
                kf.volume = std::isfinite(kf.volume)
                    ? std::clamp(kf.volume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
                    : 1.0f;
            }
            std::stable_sort(
                copy.volumeKeyframes.begin(),
                copy.volumeKeyframes.end(),
                [](const NativeAudioVolumeKeyframe& a, const NativeAudioVolumeKeyframe& b) {
                    return a.localTimeMs < b.localTimeMs;
                }
            );
        }
        duplicated.push_back(StagedTrack{std::move(copy), std::move(sharedFd)});
    }

    {
        std::lock_guard<std::mutex> lock(controlMutex_);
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
    sharedFdPool_.clearWeakIndex();
    masterMixBuffer_.clearWhenStopped();
    configuredTrackCount_.store(0, std::memory_order_relaxed);
}

void NativeAudioMixerPipeline::closeAllTrackEntries() {
    for (auto& entry : tracks_) {
        if (entry.decoder) {
            entry.decoder->close();
            entry.decoder.reset();
        }
        entry.sharedFd.reset();
        entry.spec.fd = -1;
    }
    tracks_.clear();
}

void NativeAudioMixerPipeline::applyPendingTracksLocked() {
    std::vector<StagedTrack> incoming = std::move(pendingSpecs_);
    pendingSpecs_.clear();
    hasPendingConfig_ = false;

    closeAllTrackEntries();
    tracks_.reserve(incoming.size());
    for (auto& staged : incoming) {
        TrackEntry entry;
        entry.spec = std::move(staged.spec);
        entry.sharedFd = std::move(staged.sharedFd);
        entry.spec.fd = (entry.sharedFd && entry.sharedFd->valid()) ? entry.sharedFd->fd() : -1;
        tracks_.push_back(std::move(entry));
    }
    configuredTrackCount_.store(tracks_.size(), std::memory_order_relaxed);
    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Configured %zu unlimited FFmpeg audio track(s) (48kHz stereo float32, sharedFds=%zu)",
        tracks_.size(),
        sharedFdPool_.liveCount()
    );
}

void NativeAudioMixerPipeline::resetForSeek(int64_t targetTimelineUs) {
    mixCursorUs_ = std::max<int64_t>(0, targetTimelineUs);
    busHeadroomGain_ = 1.0f;
    sidechainDucker_.reset();
    masterMixBuffer_.requestFlush();
    for (auto& entry : tracks_) {
        entry.expectedSourceUs = -1;
        entry.smoothedGain = -1.0f;
        if (entry.dsp) {
            entry.dsp->resetState();
        }
    }
}

void NativeAudioMixerPipeline::attachSnapshotMetadata(
    std::vector<NativeAudioTrackSpec>& specs,
    const NativeTimelineSnapshot& snapshot
) {
    if (specs.empty() || snapshot.audioItems.empty()) return;
    std::vector<bool> matched(snapshot.audioItems.size(), false);
    for (auto& spec : specs) {
        int bestIdx = -1;
        for (size_t i = 0; i < snapshot.audioItems.size(); ++i) {
            if (matched[i]) continue;
            const auto& item = snapshot.audioItems[i];
            if (item.trackKind == spec.trackKind &&
                item.timelineStartUs == spec.timelineStartUs &&
                item.timelineEndUs == spec.timelineEndUs &&
                item.timeMap.sourceStartUs() == spec.sourceInUs) {
                bestIdx = static_cast<int>(i);
                break;
            }
        }
        if (bestIdx >= 0) {
            matched[static_cast<size_t>(bestIdx)] = true;
            const auto& item = snapshot.audioItems[static_cast<size_t>(bestIdx)];
            spec.timeMap = item.timeMap;
            spec.animation = item.animation;
        }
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
        auto sharedFd = sharedFdPool_.acquire(s.fd);
        if (!sharedFd || !sharedFd->valid()) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup(fd) failed while staging offline audio track");
            continue;
        }
        TrackEntry entry;
        entry.spec = s;
        entry.spec.fd = sharedFd->fd();
        entry.spec.length = resolveFileLength(sharedFd->fd(), s.length);
        entry.spec.timelineStartUs = std::max<int64_t>(0, s.timelineStartUs);
        entry.spec.timelineEndUs = std::max<int64_t>(entry.spec.timelineStartUs + 1, s.timelineEndUs);
        entry.spec.sourceInUs = std::max<int64_t>(0, s.sourceInUs);
        entry.spec.volume = std::clamp(s.volume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume);
        entry.spec.fadeInUs = std::max<int64_t>(0, s.fadeInUs);
        entry.spec.fadeOutUs = std::max<int64_t>(0, s.fadeOutUs);
        entry.spec.speed = (std::isfinite(s.speed) && s.speed > 0.01f)
            ? std::clamp(s.speed, audio_dsp::kMinAudioSpeed, audio_dsp::kMaxAudioSpeed)
            : 1.0f;
        entry.spec.dsp.sanitize();
        if (!entry.spec.volumeKeyframes.empty()) {
            for (auto& kf : entry.spec.volumeKeyframes) {
                kf.localTimeMs = std::max<int64_t>(0, kf.localTimeMs);
                kf.volume = std::isfinite(kf.volume)
                    ? std::clamp(kf.volume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
                    : 1.0f;
            }
            std::stable_sort(
                entry.spec.volumeKeyframes.begin(),
                entry.spec.volumeKeyframes.end(),
                [](const NativeAudioVolumeKeyframe& a, const NativeAudioVolumeKeyframe& b) {
                    return a.localTimeMs < b.localTimeMs;
                }
            );
        }
        entry.sharedFd = std::move(sharedFd);
        tracks_.push_back(std::move(entry));
    }
    configuredTrackCount_.store(tracks_.size(), std::memory_order_relaxed);
    mixCursorUs_ = 0;
    busHeadroomGain_ = 1.0f;
    sidechainDucker_.reset();
    return true;
}

void NativeAudioMixerPipeline::renderOfflineFrames(
    int64_t startTimelineUs,
    float* outInterleavedStereo,
    int32_t frameCount
) {
    if (outInterleavedStereo == nullptr || frameCount <= 0) return;
    mixWindowIntoBuffer(std::max<int64_t>(0, startTimelineUs), outInterleavedStereo, frameCount);

    // Unified soft-knee limiter shared verbatim with Real-Time Preview (NativeOboeMixer) & Kotlin.
    const size_t totalSamples = static_cast<size_t>(frameCount) * kOutputChannels;
    for (size_t i = 0; i < totalSamples; ++i) {
        outInterleavedStereo[i] = audio_dsp::softLimitSample(outInterleavedStereo[i]);
    }
}

bool NativeAudioMixerPipeline::mixTrackEntryIntoBuffer(
    TrackEntry& entry,
    int64_t chunkStartUs,
    int64_t chunkEndUs,
    int64_t preopenHorizonUs,
    int64_t evictBeforeUs,
    int32_t frameCount,
    float* outInterleavedStereo,
    const float* sidechainActivityOrNull
) {
    const auto& s = entry.spec;
    const double usPerFrame = 1000000.0 / static_cast<double>(kOutputSampleRate);
    // ~5 ms per-sample de-zipper coefficient @ 48 kHz for click-free volume keyframes & ducking
    constexpr float kGainDezipperAlpha = 0.004158f;

    // Evict decoders well behind cursor or well ahead of lookahead horizon to bound FDs/RAM.
    const bool inWindow = (s.timelineEndUs >= evictBeforeUs && s.timelineStartUs <= preopenHorizonUs);
    if (!inWindow) {
        if (entry.decoder) {
            entry.decoder->close();
            entry.decoder.reset();
            entry.expectedSourceUs = -1;
            entry.smoothedGain = -1.0f;
            if (entry.dsp) {
                entry.dsp->resetState();
            }
        }
        return false;
    }

    // Skip muted tracks (or zero-volume tracks without volume keyframes) from active decoding.
    if (s.muted || (s.volume <= 0.0001f && s.volumeKeyframes.empty())) {
        return false;
    }

    // Lazily open FFmpeg decoder for tracks entering lookahead window.
    if (!entry.decoder && !entry.openFailed) {
        const int trackFd = (entry.sharedFd && entry.sharedFd->valid()) ? entry.sharedFd->fd() : -1;
        auto dec = std::make_unique<NativeAudioTrackDecoder>();
        if (trackFd >= 0 && dec->open(trackFd, s.length)) {
            entry.decoder = std::move(dec);
            entry.expectedSourceUs = -1;
            entry.smoothedGain = -1.0f;
        } else {
            entry.openFailed = true;
            return false;
        }
    }
    if (!entry.decoder) return false;

    // Check whether track actually overlaps [chunkStartUs, chunkEndUs).
    const int64_t overlapStartUs = std::max(chunkStartUs, s.timelineStartUs);
    const int64_t overlapEndUs = std::min(chunkEndUs, s.timelineEndUs);
    if (overlapEndUs <= overlapStartUs) {
        return false;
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
    if (endFrame <= startFrame) return false;

    const bool hasTrackDsp = !s.dsp.isTrackDspBypassed();
    if (hasTrackDsp) {
        if (!entry.dsp) {
            entry.dsp = std::make_unique<NativeTrackAudioDsp>();
        }
        if (entry.dsp->config() != s.dsp) {
            entry.dsp->configure(s.dsp);
        }
    }

    const int64_t clipDurUs = s.timelineEndUs - s.timelineStartUs;
    const bool isMainTrack = (s.trackKind == static_cast<int32_t>(NativeAudioTrackKind::MainClip));
    const bool hasPiecewiseTimeMap = !s.timeMap.empty();
    const bool hasVolumeKeyframes = !s.volumeKeyframes.empty();
    const bool applyDucking = (sidechainActivityOrNull != nullptr && s.dsp.autoDuck && s.dsp.duckAmount > 0.001f);
    const bool useDezipper = hasVolumeKeyframes || applyDucking;
    bool trackContributed = false;

    int32_t curFrame = startFrame;
    while (curFrame < endFrame) {
        const int64_t subOffsetUs = static_cast<int64_t>(
            std::llround(static_cast<double>(curFrame - startFrame) * usPerFrame)
        );
        const int64_t subTimelineUs = overlapStartUs + subOffsetUs;
        const int64_t subLocalUs = std::max<int64_t>(0, subTimelineUs - s.timelineStartUs);

        bool segIsFreeze = false;
        float segSpeed = s.speed;
        int32_t segFrames = endFrame - curFrame;
        int64_t desiredSourceUs = s.sourceInUs + static_cast<int64_t>(
            std::llround(static_cast<double>(subLocalUs) * static_cast<double>(s.speed))
        );

        if (hasPiecewiseTimeMap) {
            const auto& segs = s.timeMap.segments();
            const NativeTimeSegment* activeSeg = &segs.back();
            for (const auto& seg : segs) {
                if (subLocalUs < seg.localTimelineEndUs) {
                    activeSeg = &seg;
                    break;
                }
            }
            segIsFreeze = activeSeg->isFreezeSegment();
            if (!segIsFreeze) {
                const float rawSpeed = static_cast<float>(activeSeg->speedNum) /
                    static_cast<float>(std::max<int32_t>(1, activeSeg->speedDen));
                segSpeed = (std::isfinite(rawSpeed) && rawSpeed > 0.01f)
                    ? std::clamp(rawSpeed, audio_dsp::kMinAudioSpeed, audio_dsp::kMaxAudioSpeed)
                    : 1.0f;
            } else {
                segSpeed = 0.0f;
            }
            const int64_t remSegUs = std::max<int64_t>(1, activeSeg->localTimelineEndUs - subLocalUs);
            const int32_t maxFramesInSeg = std::max<int32_t>(
                1,
                static_cast<int32_t>(std::ceil(
                    static_cast<double>(remSegUs) * static_cast<double>(kOutputSampleRate) / 1000000.0
                ))
            );
            segFrames = std::min<int32_t>(endFrame - curFrame, maxFramesInSeg);
            desiredSourceUs = s.timeMap.timelineToSourceUs(subLocalUs);
        }

        if (segIsFreeze || segSpeed <= 0.001f) {
            // Freeze-frame segments emit exact digital silence (matching Kotlin) and force
            // exact re-sync when the following non-freeze segment begins.
            entry.expectedSourceUs = -1;
            entry.smoothedGain = -1.0f;
            curFrame += segFrames;
            continue;
        }

        if (entry.expectedSourceUs < 0 ||
            std::abs(entry.expectedSourceUs - desiredSourceUs) > kSeekToleranceUs) {
            if (!entry.decoder->seekToSourceUs(desiredSourceUs)) {
                break;
            }
            if (entry.dsp) {
                entry.dsp->resetState();
            }
            entry.smoothedGain = -1.0f;
            entry.expectedSourceUs = desiredSourceUs;
        }

        const int32_t readFrames = entry.decoder->readStereoFrames(
            trackScratch_.data(),
            segFrames,
            segSpeed
        );
        if (readFrames <= 0) {
            break;
        }

        // Run unified C++20 per-track DSP (Denoise -> 5-Band EQ -> Voice FX) on producer thread.
        // Completely bypassed with zero CPU overhead when flat/off.
        if (hasTrackDsp && entry.dsp) {
            entry.dsp->processBlock(trackScratch_.data(), readFrames);
        }

        for (int32_t f = 0; f < readFrames; ++f) {
            const int64_t frameOffsetUs = static_cast<int64_t>(std::llround(static_cast<double>(f) * usPerFrame));
            const int64_t frameLocalUs = subLocalUs + frameOffsetUs;
            const float frameSliderVol = hasVolumeKeyframes
                ? evaluateAudioVolumeKeyframes(s.volumeKeyframes, frameLocalUs, s.volume)
                : s.volume;

            float targetGain = NativeAudioTrackDecoder::computeEnvelopeGain(
                frameLocalUs,
                clipDurUs,
                s.fadeInUs,
                s.fadeOutUs,
                frameSliderVol,
                s.muted,
                &s.animation
            );

            if (targetGain > 0.0001f && isMainTrack && !activeTransitions_.empty()) {
                const int64_t frameTimelineUs = subTimelineUs + frameOffsetUs;
                constexpr int64_t kBoundaryTolUs = 2000; // 2ms alignment tolerance
                for (const auto& tr : activeTransitions_) {
                    if (frameTimelineUs >= tr.timelineStartUs && frameTimelineUs <= tr.timelineEndUs) {
                        if (std::abs(s.timelineEndUs - tr.timelineEndUs) <= kBoundaryTolUs) {
                            targetGain *= NativeAudioTrackDecoder::computeEqualPowerCrossfadeGain(
                                frameTimelineUs, tr.timelineStartUs, tr.timelineEndUs, /*isOutgoing=*/true
                            );
                        } else if (std::abs(s.timelineStartUs - tr.timelineStartUs) <= kBoundaryTolUs) {
                            targetGain *= NativeAudioTrackDecoder::computeEqualPowerCrossfadeGain(
                                frameTimelineUs, tr.timelineStartUs, tr.timelineEndUs, /*isOutgoing=*/false
                            );
                        }
                    }
                }
            }

            if (applyDucking) {
                const float activity = sidechainActivityOrNull[curFrame + f];
                const float duckGain = std::clamp(1.0f - s.dsp.duckAmount * activity, 0.05f, 1.0f);
                targetGain *= duckGain;
            }

            float appliedGain = targetGain;
            if (useDezipper) {
                if (entry.smoothedGain < 0.0f) {
                    entry.smoothedGain = targetGain;
                } else {
                    entry.smoothedGain += (targetGain - entry.smoothedGain) * kGainDezipperAlpha;
                }
                appliedGain = entry.smoothedGain;
            }
            if (appliedGain <= 0.0001f) continue;

            trackContributed = true;
            const size_t dstIdx = static_cast<size_t>(curFrame + f) * kOutputChannels;
            const size_t srcIdx = static_cast<size_t>(f) * kOutputChannels;
            outInterleavedStereo[dstIdx] += trackScratch_[srcIdx] * appliedGain;
            outInterleavedStereo[dstIdx + 1] += trackScratch_[srcIdx + 1] * appliedGain;
        }

        const double sourceAdvanceUs =
            (static_cast<double>(readFrames) * 1000000.0 / static_cast<double>(kOutputSampleRate)) *
            static_cast<double>(segSpeed);
        entry.expectedSourceUs += static_cast<int64_t>(std::llround(sourceAdvanceUs));
        curFrame += readFrames;

        if (readFrames < segFrames) {
            break; // Source reached EOF
        }
    }

    return trackContributed;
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

    bool anyAutoDuckTrack = false;
    for (const auto& entry : tracks_) {
        if (entry.spec.dsp.autoDuck && entry.spec.dsp.duckAmount > 0.001f && !entry.spec.muted) {
            anyAutoDuckTrack = true;
            break;
        }
    }

    bool mainContributed = false;
    int32_t overlayContributed = 0;

    if (!anyAutoDuckTrack) {
        // Zero-overhead single-pass fast path when no track enables Auto-Ducking.
        for (auto& entry : tracks_) {
            const bool contributed = mixTrackEntryIntoBuffer(
                entry, chunkStartUs, chunkEndUs, preopenHorizonUs, evictBeforeUs,
                frameCount, outInterleavedStereo, nullptr
            );
            if (contributed) {
                if (entry.spec.trackKind == static_cast<int32_t>(NativeAudioTrackKind::MainClip)) {
                    mainContributed = true;
                } else {
                    ++overlayContributed;
                }
            }
        }
    } else {
        // Two-pass deterministic sidechain auto-ducking:
        // Pass 1: Mix all foreground tracks (non-ducked Main/PiP/Voiceover/Speech tracks).
        for (auto& entry : tracks_) {
            if (entry.spec.dsp.autoDuck) continue;
            const bool contributed = mixTrackEntryIntoBuffer(
                entry, chunkStartUs, chunkEndUs, preopenHorizonUs, evictBeforeUs,
                frameCount, outInterleavedStereo, nullptr
            );
            if (contributed) {
                if (entry.spec.trackKind == static_cast<int32_t>(NativeAudioTrackKind::MainClip)) {
                    mainContributed = true;
                } else {
                    ++overlayContributed;
                }
            }
        }

        // Compute smooth sidechain speech envelope from the mixed foreground bus (never self-ducking).
        if (sidechainActivityScratch_.size() < static_cast<size_t>(frameCount)) {
            sidechainActivityScratch_.resize(static_cast<size_t>(frameCount), 0.0f);
        }
        sidechainDucker_.analyzeForeground(outInterleavedStereo, frameCount, sidechainActivityScratch_.data());

        // Pass 2: Mix ducked background tracks attenuated smoothly by foreground speech activity.
        for (auto& entry : tracks_) {
            if (!entry.spec.dsp.autoDuck) continue;
            const bool contributed = mixTrackEntryIntoBuffer(
                entry, chunkStartUs, chunkEndUs, preopenHorizonUs, evictBeforeUs,
                frameCount, outInterleavedStereo, sidechainActivityScratch_.data()
            );
            if (contributed) {
                if (entry.spec.trackKind == static_cast<int32_t>(NativeAudioTrackKind::MainClip)) {
                    mainContributed = true;
                } else {
                    ++overlayContributed;
                }
            }
        }
    }

    // Equal-power multi-stream headroom (1 / sqrt(activeStreams)) with smooth per-frame glide
    // matching ClipAudioContributor.kt:271-274,955-966 (transparent 1.0f unity for single stream).
    const int32_t activeStreams = (mainContributed ? 1 : 0) + overlayContributed;
    const float targetHeadroom = audio_dsp::computeMultiStreamHeadroomGain(activeStreams);
    if (activeStreams > 1 || std::fabs(busHeadroomGain_ - targetHeadroom) > 1e-5f) {
        float busGain = busHeadroomGain_;
        for (int32_t f = 0; f < frameCount; ++f) {
            busGain += (targetHeadroom - busGain) * audio_dsp::kHeadroomSmoothAlpha;
            const size_t idx = static_cast<size_t>(f) * kOutputChannels;
            outInterleavedStereo[idx] *= busGain;
            outInterleavedStereo[idx + 1] *= busGain;
        }
        busHeadroomGain_ = busGain;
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
