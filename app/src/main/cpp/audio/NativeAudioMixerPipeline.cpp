#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeAudioLimiter.h"

#include <android/log.h>
#include <sys/resource.h>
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
constexpr int64_t kDriftResyncThresholdUs = 40000; // 40 ms sustained playhead drift trigger
constexpr int32_t kDriftConsecutiveTrigger = 4;    // 4 consecutive checks (~20-32 ms)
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

    std::vector<std::string> nextTrackIds;
    nextTrackIds.reserve(duplicated.size());
    for (const auto& staged : duplicated) {
        nextTrackIds.push_back(staged.spec.itemId);
    }

    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        pendingSpecs_ = std::move(duplicated);
        configuredTrackIds_ = std::move(nextTrackIds);
        pendingParamUpdates_.clear();
        hasPendingParamUpdates_ = false;
        configuredTrackCount_.store(pendingSpecs_.size(), std::memory_order_relaxed);
        hasPendingConfig_ = true;
        suspended_ = false;
        pendingSuspendRelease_ = false;
        suspendedAtomic_.store(false, std::memory_order_release);
        stopRequested_ = false;
        if (!workerStarted_) {
            workerStarted_ = true;
            workerThread_ = std::thread(&NativeAudioMixerPipeline::workerLoop, this);
        }
    }
    controlCv_.notify_all();
    return true;
}

bool NativeAudioMixerPipeline::updateTrackParams(const std::vector<NativeAudioTrackSpec>& updatedParams) {
    std::vector<NativeAudioTrackSpec> sanitized;
    sanitized.reserve(updatedParams.size());
    for (const auto& s : updatedParams) {
        NativeAudioTrackSpec copy = s;
        copy.volume = std::isfinite(s.volume)
            ? std::clamp(s.volume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
            : 1.0f;
        copy.fadeInUs = std::max<int64_t>(0, s.fadeInUs);
        copy.fadeOutUs = std::max<int64_t>(0, s.fadeOutUs);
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
        sanitized.push_back(std::move(copy));
    }

    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        if (sanitized.size() != configuredTrackIds_.size()) {
            return false;
        }
        for (size_t i = 0; i < sanitized.size(); ++i) {
            if (!configuredTrackIds_[i].empty() && !sanitized[i].itemId.empty() &&
                configuredTrackIds_[i] != sanitized[i].itemId) {
                return false;
            }
        }
        if (hasPendingConfig_ && pendingSpecs_.size() == sanitized.size()) {
            for (size_t i = 0; i < sanitized.size(); ++i) {
                auto& dst = pendingSpecs_[i].spec;
                dst.volume = sanitized[i].volume;
                dst.muted = sanitized[i].muted;
                dst.fadeInUs = sanitized[i].fadeInUs;
                dst.fadeOutUs = sanitized[i].fadeOutUs;
                dst.dsp = sanitized[i].dsp;
                dst.volumeKeyframes = sanitized[i].volumeKeyframes;
                if (sanitized[i].animation.inType > 0 || sanitized[i].animation.outType > 0 ||
                    sanitized[i].animation.loopType > 0 || dst.animation.inType > 0 ||
                    dst.animation.outType > 0 || dst.animation.loopType > 0) {
                    dst.animation = sanitized[i].animation;
                }
            }
        } else {
            pendingParamUpdates_ = std::move(sanitized);
            hasPendingParamUpdates_ = true;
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

void NativeAudioMixerPipeline::notifyWake() {
    controlCv_.notify_all();
}

void NativeAudioMixerPipeline::suspendForBackground() {
    bool waitForWorker = false;
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        suspended_ = true;
        suspendedAtomic_.store(true, std::memory_order_release);
        pendingSpecs_.clear();
        hasPendingConfig_ = false;
        if (workerStarted_ && !stopRequested_) {
            pendingSuspendRelease_ = true;
            waitForWorker = true;
        }
    }
    masterMixBuffer_.requestFlush();
    controlCv_.notify_all();

    if (waitForWorker) {
        std::unique_lock<std::mutex> lock(controlMutex_);
        suspendAckCv_.wait_for(lock, std::chrono::milliseconds(500), [&]() {
            return !pendingSuspendRelease_ || !workerStarted_ || stopRequested_;
        });
    } else {
        releaseDecodersAndFdsForSuspend();
    }
}

void NativeAudioMixerPipeline::resumeFromBackground() {
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        suspended_ = false;
        pendingSuspendRelease_ = false;
        suspendedAtomic_.store(false, std::memory_order_release);
    }
    controlCv_.notify_all();
}

void NativeAudioMixerPipeline::trimIdleDecoders() {
    if (clock_.isPlaying()) return;
    bool notify = false;
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        if (workerStarted_ && !stopRequested_) {
            pendingTrimDecoders_ = true;
            notify = true;
        }
    }
    if (notify) {
        controlCv_.notify_all();
    } else {
        closeIdleDecodersOnly();
    }
}

void NativeAudioMixerPipeline::releaseAll() {
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        stopRequested_ = true;
        suspended_ = false;
        pendingSuspendRelease_ = false;
        pendingTrimDecoders_ = false;
        suspendedAtomic_.store(false, std::memory_order_release);
        pendingSpecs_.clear();
        pendingParamUpdates_.clear();
        configuredTrackIds_.clear();
        pendingTransitions_.clear();
        hasPendingConfig_ = false;
        hasPendingParamUpdates_ = false;
        hasPendingTransitions_ = false;
    }
    masterMixBuffer_.requestFlush();
    controlCv_.notify_all();
    suspendAckCv_.notify_all();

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
    activeDecoderCount_.store(0, std::memory_order_release);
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
    activeDecoderCount_.store(0, std::memory_order_release);
}

void NativeAudioMixerPipeline::releaseDecodersAndFdsForSuspend() {
    for (auto& entry : tracks_) {
        if (entry.decoder) {
            entry.decoder->close();
            entry.decoder.reset();
        }
        entry.sharedFd.reset();
        entry.spec.fd = -1;
        entry.expectedSourceUs = -1;
        entry.smoothedGain = -1.0f;
        entry.openFailed = false;
        if (entry.dsp) {
            entry.dsp->resetState();
        }
    }
    sidechainDucker_.reset();
    masterLimiter_.reset();
    sharedFdPool_.clearWeakIndex();
    masterMixBuffer_.clearWhenStopped();
    activeDecoderCount_.store(0, std::memory_order_release);
    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Suspended audio mixer for background: released decoders & FDs (preservedSpecs=%zu, liveFds=%zu)",
        tracks_.size(),
        sharedFdPool_.liveCount()
    );
}

void NativeAudioMixerPipeline::closeIdleDecodersOnly() {
    size_t closedCount = 0;
    for (auto& entry : tracks_) {
        if (entry.decoder) {
            entry.decoder->close();
            entry.decoder.reset();
            entry.expectedSourceUs = -1;
            entry.smoothedGain = -1.0f;
            entry.openFailed = false;
            ++closedCount;
        }
        if (entry.dsp) {
            entry.dsp->resetState();
        }
    }
    activeDecoderCount_.store(0, std::memory_order_release);
    if (closedCount > 0) {
        __android_log_print(
            ANDROID_LOG_INFO, kLogTag,
            "Trimmed %zu idle FFmpeg audio decoder(s) under memory pressure",
            closedCount
        );
    }
}

void NativeAudioMixerPipeline::recountActiveDecoders() noexcept {
    size_t openCount = 0;
    for (const auto& entry : tracks_) {
        if (entry.decoder) ++openCount;
    }
    activeDecoderCount_.store(openCount, std::memory_order_release);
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

void NativeAudioMixerPipeline::applyPendingParamUpdatesLocked() {
    std::vector<NativeAudioTrackSpec> updates = std::move(pendingParamUpdates_);
    pendingParamUpdates_.clear();
    hasPendingParamUpdates_ = false;
    if (updates.size() != tracks_.size()) {
        return;
    }

    // Update audio parameters strictly in-place without closing/reopening FFmpeg decoders,
    // without touching entry.smoothedGain (so dezipper glides smoothly), and without flushing PCM.
    for (size_t i = 0; i < tracks_.size(); ++i) {
        auto& dst = tracks_[i].spec;
        const auto& src = updates[i];
        if (!dst.itemId.empty() && !src.itemId.empty() && dst.itemId != src.itemId) {
            continue;
        }
        dst.volume = src.volume;
        dst.muted = src.muted;
        dst.fadeInUs = src.fadeInUs;
        dst.fadeOutUs = src.fadeOutUs;
        dst.dsp = src.dsp;
        dst.volumeKeyframes = src.volumeKeyframes;
        dst.animation = src.animation;
    }
}

void NativeAudioMixerPipeline::resetForSeek(int64_t targetTimelineUs) {
    mixCursorUs_ = std::max<int64_t>(0, targetTimelineUs);
    mixCursorExactUs_ = static_cast<double>(mixCursorUs_);
    consecutiveDriftChecks_ = 0;
    lastResyncMono_ = std::chrono::steady_clock::now();
    sidechainDucker_.reset();
    masterLimiter_.reset();
    masterMixBuffer_.commitFlushAtWritePos(clock_.isPlaying());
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
    std::vector<bool> specMatched(specs.size(), false);

    // Pass 1: Deterministic exact matching by stable itemId (matches stableKey or numeric itemId).
    for (size_t sIdx = 0; sIdx < specs.size(); ++sIdx) {
        auto& spec = specs[sIdx];
        if (spec.itemId.empty()) continue;
        for (size_t i = 0; i < snapshot.audioItems.size(); ++i) {
            if (matched[i]) continue;
            const auto& item = snapshot.audioItems[i];
            if ((!item.stableKey.empty() && item.stableKey == spec.itemId) ||
                std::to_string(item.itemId) == spec.itemId) {
                matched[i] = true;
                specMatched[sIdx] = true;
                spec.timeMap = item.timeMap;
                spec.animation = item.animation;
                break;
            }
        }
    }

    // Pass 2: Legacy tuple fallback ONLY when itemId was not provided or did not match.
    for (size_t sIdx = 0; sIdx < specs.size(); ++sIdx) {
        if (specMatched[sIdx]) continue;
        auto& spec = specs[sIdx];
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
    mixCursorExactUs_ = 0.0;
    sidechainDucker_.reset();
    masterLimiter_.reset();
    return true;
}

void NativeAudioMixerPipeline::renderOfflineFrames(
    int64_t startTimelineUs,
    float* outInterleavedStereo,
    int32_t frameCount
) {
    if (outInterleavedStereo == nullptr || frameCount <= 0) return;
    const int64_t baseUs = std::max<int64_t>(0, startTimelineUs);

    // Render in exact 240-frame (5,000 us) sub-blocks matching live preview granularity,
    // using identical FFmpeg decode, DSP, and NativeBrickwallLimiter (-1.0 dBFS / -0.3 dBFS)
    // inside mixWindowIntoBuffer() for 1:1 preview-to-export parity.
    int32_t offsetFrames = 0;
    while (offsetFrames < frameCount) {
        const int32_t subFrames = std::min<int32_t>(kMixChunkFrames, frameCount - offsetFrames);
        const int64_t subStartUs = baseUs +
            (static_cast<int64_t>(offsetFrames) * 1000000LL) / kOutputSampleRate;
        mixWindowIntoBuffer(
            subStartUs,
            outInterleavedStereo + static_cast<size_t>(offsetFrames) * kOutputChannels,
            subFrames,
            1.0f
        );
        offsetFrames += subFrames;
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
    const float* sidechainActivityOrNull,
    float masterRate
) {
    const auto& s = entry.spec;
    const double safeMasterRate = (std::isfinite(masterRate) && masterRate > 0.05f)
        ? std::clamp<double>(static_cast<double>(masterRate), static_cast<double>(audio_dsp::kMinAudioSpeed), 8.0)
        : 1.0;
    const double usPerFrame = (1000000.0 / static_cast<double>(kOutputSampleRate)) * safeMasterRate;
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
            recountActiveDecoders();
        }
        return false;
    }

    // Skip muted or zero-volume tracks unless smoothedGain is still ramping down from a live toggle.
    const bool effectivelySilent = s.muted || (s.volume <= 0.0001f && s.volumeKeyframes.empty());
    if (effectivelySilent && entry.smoothedGain <= 0.0001f) {
        return false;
    }

    // Lazily open FFmpeg decoder for tracks entering lookahead window.
    if (!entry.decoder && !entry.openFailed) {
        const int trackFd = (entry.sharedFd && entry.sharedFd->valid()) ? entry.sharedFd->fd() : -1;
        if (trackFd < 0) {
            // FDs were released on background suspend; wait cleanly for foreground restore.
            return false;
        }
        auto dec = std::make_unique<NativeAudioTrackDecoder>();
        if (dec->open(trackFd, s.length)) {
            entry.decoder = std::move(dec);
            entry.expectedSourceUs = -1;
            entry.smoothedGain = -1.0f;
            recountActiveDecoders();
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
        static_cast<int32_t>(std::floor(static_cast<double>(overlapStartUs - chunkStartUs) / usPerFrame)),
        0,
        frameCount
    );
    const int32_t endFrame = std::clamp<int32_t>(
        static_cast<int32_t>(std::ceil(static_cast<double>(overlapEndUs - chunkStartUs) / usPerFrame)),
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
                static_cast<int32_t>(std::ceil(static_cast<double>(remSegUs) / usPerFrame))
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

        const float effectiveSpeed = std::clamp(
            static_cast<float>(static_cast<double>(segSpeed) * safeMasterRate),
            audio_dsp::kMinAudioSpeed,
            audio_dsp::kMaxAudioSpeed
        );

        const int32_t readFrames = entry.decoder->readStereoFrames(
            trackScratch_.data(),
            segFrames,
            effectiveSpeed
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

            // Always de-zipper track gain (~5 ms exponential glide) so live volume drags,
            // mute toggles, fades, keyframes, and ducking are 100% click-free.
            if (entry.smoothedGain < 0.0f) {
                entry.smoothedGain = targetGain;
            } else {
                entry.smoothedGain += (targetGain - entry.smoothedGain) * kGainDezipperAlpha;
            }
            const float appliedGain = entry.smoothedGain;
            if (appliedGain <= 0.0001f) continue;

            trackContributed = true;
            const size_t dstIdx = static_cast<size_t>(curFrame + f) * kOutputChannels;
            const size_t srcIdx = static_cast<size_t>(f) * kOutputChannels;
            outInterleavedStereo[dstIdx] += trackScratch_[srcIdx] * appliedGain;
            outInterleavedStereo[dstIdx + 1] += trackScratch_[srcIdx + 1] * appliedGain;
        }

        const double sourceAdvanceUs =
            (static_cast<double>(readFrames) * 1000000.0 / static_cast<double>(kOutputSampleRate)) *
            static_cast<double>(effectiveSpeed);
        entry.expectedSourceUs += static_cast<int64_t>(std::llround(sourceAdvanceUs));
        // Validate expectedSourceUs against decoder's actual source cursor so any drift is caught immediately.
        if (!entry.decoder->isEof()) {
            const int64_t actualSourceUs = entry.decoder->currentSourceUs();
            if (std::abs(actualSourceUs - entry.expectedSourceUs) > kSeekToleranceUs) {
                entry.expectedSourceUs = actualSourceUs;
            }
        }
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
    int32_t frameCount,
    float masterRate
) {
    if (outInterleavedStereo == nullptr || frameCount <= 0) return;

    const double safeMasterRate = (std::isfinite(masterRate) && masterRate > 0.05f)
        ? std::clamp<double>(static_cast<double>(masterRate), static_cast<double>(audio_dsp::kMinAudioSpeed), 8.0)
        : 1.0;
    const int64_t chunkDurUs = (std::fabs(safeMasterRate - 1.0) < 1e-6)
        ? (static_cast<int64_t>(frameCount) * 1000000LL) / kOutputSampleRate
        : static_cast<int64_t>(std::llround(
            (static_cast<double>(frameCount) * 1000000.0 / static_cast<double>(kOutputSampleRate)) * safeMasterRate
        ));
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
                frameCount, outInterleavedStereo, nullptr, masterRate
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
                frameCount, outInterleavedStereo, nullptr, masterRate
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
                frameCount, outInterleavedStereo, sidechainActivityScratch_.data(), masterRate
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

    // Transparent look-ahead brickwall limiter (-1.0 dBFS unity threshold, -0.3 dBFS hard ceiling)
    // shared verbatim by BOTH live preview and offline export (`H-3`). No 1/sqrt(N) bus pumping.
    (void)mainContributed;
    (void)overlayContributed;
    masterLimiter_.processBlock(outInterleavedStereo, frameCount);
}

void NativeAudioMixerPipeline::renderNextMixChunk(float masterRate) {
    const double safeMasterRate = (std::isfinite(masterRate) && masterRate > 0.05f)
        ? std::clamp<double>(static_cast<double>(masterRate), static_cast<double>(audio_dsp::kMinAudioSpeed), 8.0)
        : 1.0;
    const int64_t chunkStartUs = mixCursorUs_;
    mixWindowIntoBuffer(chunkStartUs, mixScratch_.data(), kMixChunkFrames, static_cast<float>(safeMasterRate));
    masterMixBuffer_.writeFrames(mixScratch_.data(), static_cast<uint32_t>(kMixChunkFrames));
    mixCursorExactUs_ += static_cast<double>(kChunkDurationUs) * safeMasterRate;
    mixCursorUs_ = static_cast<int64_t>(std::llround(mixCursorExactUs_));
}

void NativeAudioMixerPipeline::workerLoop() {
    // Elevate audio producer priority to ANDROID_PRIORITY_AUDIO (-16) to prevent budget-phone
    // background/UI scheduling preemption from starving Oboe's ring buffer (`H-1`).
    (void)::setpriority(PRIO_PROCESS, 0, -16);

    observedSeekGen_ = clock_.getSeekGeneration();
    observedPlaybackRate_ = std::clamp(clock_.getPlaybackRate(), audio_dsp::kMinAudioSpeed, 8.0f);
    mixCursorUs_ = clock_.getCurrentTimelineUs();
    mixCursorExactUs_ = static_cast<double>(mixCursorUs_);
    lastResyncMono_ = std::chrono::steady_clock::now();

    while (true) {
        bool shouldStop = false;
        bool configChanged = false;
        bool doSuspendRelease = false;
        bool isSuspendedNow = false;
        bool doTrimIdle = false;
        {
            std::unique_lock<std::mutex> lock(controlMutex_);
            if (stopRequested_) {
                shouldStop = true;
            } else {
                if (pendingSuspendRelease_) {
                    doSuspendRelease = true;
                }
                if (!suspended_) {
                    if (hasPendingConfig_) {
                        applyPendingTracksLocked();
                        configChanged = true;
                    }
                    if (hasPendingParamUpdates_) {
                        applyPendingParamUpdatesLocked();
                    }
                    if (hasPendingTransitions_) {
                        activeTransitions_ = pendingTransitions_;
                        hasPendingTransitions_ = false;
                    }
                    if (pendingTrimDecoders_) {
                        pendingTrimDecoders_ = false;
                        doTrimIdle = true;
                    }
                }
                isSuspendedNow = suspended_;
            }
        }
        if (shouldStop) break;

        if (doSuspendRelease) {
            releaseDecodersAndFdsForSuspend();
            {
                std::lock_guard<std::mutex> lock(controlMutex_);
                pendingSuspendRelease_ = false;
            }
            suspendAckCv_.notify_all();
        }

        if (isSuspendedNow) {
            std::unique_lock<std::mutex> lock(controlMutex_);
            controlCv_.wait(lock, [&]() {
                return stopRequested_ || !suspended_ || pendingSuspendRelease_ || hasPendingConfig_;
            });
            continue;
        }

        if (doTrimIdle && !clock_.isPlaying()) {
            closeIdleDecodersOnly();
            std::unique_lock<std::mutex> lock(controlMutex_);
            if (stopRequested_ || suspended_ || pendingSuspendRelease_ || hasPendingConfig_ ||
                hasPendingParamUpdates_ || hasPendingTransitions_) {
                continue;
            }
            controlCv_.wait(lock, [&]() {
                return stopRequested_ || suspended_ || pendingSuspendRelease_ ||
                       hasPendingConfig_ || hasPendingParamUpdates_ || hasPendingTransitions_ ||
                       clock_.isPlaying() ||
                       clock_.getSeekGeneration() != observedSeekGen_ ||
                       std::fabs(std::clamp(clock_.getPlaybackRate(), audio_dsp::kMinAudioSpeed, 8.0f) - observedPlaybackRate_) > 0.001f;
            });
            continue;
        }

        const float masterRate = std::clamp(clock_.getPlaybackRate(), audio_dsp::kMinAudioSpeed, 8.0f);
        const bool rateChanged = std::fabs(masterRate - observedPlaybackRate_) > 0.001f;
        const uint64_t seekGen = clock_.getSeekGeneration();
        if (configChanged || seekGen != observedSeekGen_ || rateChanged) {
            observedSeekGen_ = seekGen;
            observedPlaybackRate_ = masterRate;
            resetForSeek(clock_.getCurrentTimelineUs());
        }

        const bool playing = clock_.isPlaying();
        if (!playing) {
            consecutiveDriftChecks_ = 0;
            masterMixBuffer_.reclaimFlushedIfConsumerIdle();
        } else {
            // Continuous drift supervisor: compare heard audio playhead (accounting for both ring
            // buffer depth AND smoothed BT/HAL output latency) against MasterClock.
            const auto nowMono = std::chrono::steady_clock::now();
            const int64_t outLatUs = clock_.getOutputLatencyUs();
            const int64_t graceMs = std::max<int64_t>(200, (outLatUs / 1000LL) + 150LL);
            if ((nowMono - lastResyncMono_) >= std::chrono::milliseconds(graceMs)) {
                const uint32_t bufferedFrames = masterMixBuffer_.availableRead();
                const int64_t bufferedTimelineUs = static_cast<int64_t>(std::llround(
                    (static_cast<double>(bufferedFrames) * 1000000.0 / static_cast<double>(kOutputSampleRate)) *
                    static_cast<double>(masterRate)
                ));
                const int64_t outLatTimelineUs = static_cast<int64_t>(std::llround(
                    static_cast<double>(outLatUs) * static_cast<double>(masterRate)
                ));
                const int64_t heardTimelineUs = std::max<int64_t>(
                    0, mixCursorUs_ - bufferedTimelineUs - outLatTimelineUs
                );
                const int64_t clockUs = clock_.getCurrentTimelineUs();
                const int64_t driftUs = heardTimelineUs - clockUs;
                if (std::abs(driftUs) > kDriftResyncThresholdUs) {
                    if (++consecutiveDriftChecks_ >= kDriftConsecutiveTrigger) {
                        __android_log_print(
                            ANDROID_LOG_WARN, kLogTag,
                            "Audio drift supervisor resync: heard=%lldus clock=%lldus drift=%lldus lat=%lldus rate=%.2f",
                            static_cast<long long>(heardTimelineUs),
                            static_cast<long long>(clockUs),
                            static_cast<long long>(driftUs),
                            static_cast<long long>(outLatUs),
                            masterRate
                        );
                        resetForSeek(clockUs + outLatTimelineUs);
                        continue;
                    }
                } else {
                    consecutiveDriftChecks_ = 0;
                }
            }
        }

        const uint32_t targetBuffered = playing ? kTargetBufferFramesPlaying : kTargetBufferFramesPaused;
        const uint32_t currentlyBuffered = masterMixBuffer_.availableRead();
        const uint32_t freeSpace = masterMixBuffer_.availableWrite();

        if (currentlyBuffered < targetBuffered && freeSpace >= static_cast<uint32_t>(kMixChunkFrames)) {
            renderNextMixChunk(masterRate);
            continue;
        }

        // Park cleanly when buffer is full (playing) or primed (paused).
        std::unique_lock<std::mutex> lock(controlMutex_);
        if (stopRequested_ || suspended_ || pendingSuspendRelease_ || pendingTrimDecoders_ ||
            hasPendingConfig_ || hasPendingParamUpdates_ || hasPendingTransitions_) continue;
        if (playing) {
            controlCv_.wait_for(lock, std::chrono::milliseconds(8), [&]() {
                return stopRequested_ || suspended_ || pendingSuspendRelease_ || pendingTrimDecoders_ ||
                       hasPendingConfig_ || hasPendingParamUpdates_ || hasPendingTransitions_ ||
                       clock_.getSeekGeneration() != observedSeekGen_ ||
                       std::fabs(std::clamp(clock_.getPlaybackRate(), audio_dsp::kMinAudioSpeed, 8.0f) - observedPlaybackRate_) > 0.001f;
            });
        } else {
            controlCv_.wait(lock, [&]() {
                return stopRequested_ || suspended_ || pendingSuspendRelease_ || pendingTrimDecoders_ ||
                       hasPendingConfig_ || hasPendingParamUpdates_ || hasPendingTransitions_ ||
                       clock_.isPlaying() ||
                       clock_.getSeekGeneration() != observedSeekGen_ ||
                       std::fabs(std::clamp(clock_.getPlaybackRate(), audio_dsp::kMinAudioSpeed, 8.0f) - observedPlaybackRate_) > 0.001f;
            });
        }
    }

    closeAllTrackEntries();
}

} // namespace flowcut
