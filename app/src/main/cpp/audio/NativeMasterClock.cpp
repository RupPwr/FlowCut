#include "audio/NativeMasterClock.h"

#include <time.h>

#include <algorithm>
#include <cmath>

namespace flowcut {

NativeMasterClock::NativeMasterClock() {
    const int64_t nowNs = monotonicNowNs();
    publishControlAnchorLocked(0, nowNs, 1);
}

int64_t NativeMasterClock::monotonicNowNs() noexcept {
    struct timespec ts {};
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

uint64_t NativeMasterClock::packHighWater(uint64_t epoch, int64_t timelineUs) noexcept {
    const uint64_t clampedUs = static_cast<uint64_t>(
        std::clamp<int64_t>(timelineUs, 0, static_cast<int64_t>(kHighWaterUsMask))
    );
    return ((epoch & kHighWaterEpochMask) << kHighWaterUsBits) | (clampedUs & kHighWaterUsMask);
}

NativeMasterClock::AnchorSnapshot NativeMasterClock::readAnchorLockFree(
    const AnchorSlot (&slots)[2],
    const std::atomic<uint32_t>& activeSlot
) noexcept {
    AnchorSnapshot snap{};
    for (int attempt = 0; attempt < 8; ++attempt) {
        const uint32_t idx = activeSlot.load(std::memory_order_acquire) & 1U;
        const AnchorSlot& slot = slots[idx];
        const uint64_t s1 = slot.seq.load(std::memory_order_acquire);
        if ((s1 & 1ULL) != 0ULL) {
            continue;
        }
        snap.timelineUs = slot.timelineUs.load(std::memory_order_relaxed);
        snap.monoNs = slot.monoNs.load(std::memory_order_relaxed);
        snap.controlEpoch = slot.controlEpoch.load(std::memory_order_relaxed);
        std::atomic_thread_fence(std::memory_order_acquire);
        const uint64_t s2 = slot.seq.load(std::memory_order_acquire);
        if (s1 == s2) {
            return snap;
        }
    }
    // Bounded RT fallback (practically unreachable): return latest slot snapshot.
    const uint32_t idx = activeSlot.load(std::memory_order_acquire) & 1U;
    const AnchorSlot& slot = slots[idx];
    snap.timelineUs = slot.timelineUs.load(std::memory_order_relaxed);
    snap.monoNs = slot.monoNs.load(std::memory_order_relaxed);
    snap.controlEpoch = slot.controlEpoch.load(std::memory_order_acquire);
    return snap;
}

void NativeMasterClock::publishControlAnchorLocked(
    int64_t timelineUs,
    int64_t monoNs,
    uint64_t epoch
) noexcept {
    const int64_t safeUs = std::max<int64_t>(0, timelineUs);
    highWaterPacked_.store(packHighWater(epoch, safeUs), std::memory_order_release);

    const uint32_t nextIdx = (activeControlSlot_.load(std::memory_order_relaxed) ^ 1U) & 1U;
    AnchorSlot& slot = controlSlots_[nextIdx];
    const uint64_t seq = slot.seq.load(std::memory_order_relaxed);
    slot.seq.store(seq + 1ULL, std::memory_order_release);
    slot.timelineUs.store(safeUs, std::memory_order_relaxed);
    slot.monoNs.store(monoNs, std::memory_order_relaxed);
    slot.controlEpoch.store(epoch, std::memory_order_relaxed);
    slot.seq.store(seq + 2ULL, std::memory_order_release);
    activeControlSlot_.store(nextIdx, std::memory_order_release);
}

void NativeMasterClock::play() noexcept {
    std::lock_guard<std::mutex> lock(controlWriteMutex_);
    if (playing_.load(std::memory_order_acquire)) return;
    const int64_t currentUs = getCurrentTimelineUs();
    const int64_t nowNs = monotonicNowNs();
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchorLocked(currentUs, nowNs, nextEpoch);
    playing_.store(true, std::memory_order_release);
}

void NativeMasterClock::pause() noexcept {
    std::lock_guard<std::mutex> lock(controlWriteMutex_);
    if (!playing_.load(std::memory_order_acquire)) return;
    const int64_t frozenUs = getCurrentTimelineUs();
    const int64_t nowNs = monotonicNowNs();
    playing_.store(false, std::memory_order_release);
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchorLocked(frozenUs, nowNs, nextEpoch);
}

void NativeMasterClock::seekTo(int64_t timelineUs) noexcept {
    std::lock_guard<std::mutex> lock(controlWriteMutex_);
    const int64_t clampedUs = std::max<int64_t>(0, timelineUs);
    const int64_t nowNs = monotonicNowNs();
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchorLocked(clampedUs, nowNs, nextEpoch);
    seekGeneration_.fetch_add(1, std::memory_order_release);
}

void NativeMasterClock::setPlaybackRate(float rate) noexcept {
    std::lock_guard<std::mutex> lock(controlWriteMutex_);
    const float clamped = (std::isfinite(rate) && rate > 0.05f) ? std::min(rate, 8.0f) : 1.0f;
    const int64_t currentUs = getCurrentTimelineUs();
    const int64_t nowNs = monotonicNowNs();
    playbackRate_.store(clamped, std::memory_order_release);
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchorLocked(currentUs, nowNs, nextEpoch);
}

void NativeMasterClock::setAudioStreamHealthy(bool healthy) noexcept {
    std::lock_guard<std::mutex> lock(controlWriteMutex_);
    const bool wasHealthy = audioStreamHealthy_.load(std::memory_order_acquire);
    if (wasHealthy == healthy) return;
    if (!healthy && playing_.load(std::memory_order_acquire)) {
        // Re-anchor CLOCK_MONOTONIC fallback to current audio timeline seamlessly before dropping health.
        const int64_t currentUs = getCurrentTimelineUs();
        const int64_t nowNs = monotonicNowNs();
        const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
        publishControlAnchorLocked(currentUs, nowNs, nextEpoch);
    }
    audioStreamHealthy_.store(healthy, std::memory_order_release);
}

void NativeMasterClock::setOutputLatencyUs(int64_t latencyUs) noexcept {
    const int64_t clamped = std::clamp<int64_t>(
        latencyUs, 0LL, NativeLatencySmoother::kMaxValidLatencyUs
    );
    outputLatencyUs_.store(clamped, std::memory_order_release);
}

int64_t NativeMasterClock::getOutputLatencyUs() const noexcept {
    return outputLatencyUs_.load(std::memory_order_acquire);
}

void NativeMasterClock::onAudioCallbackRendered(
    int32_t framesRendered,
    int32_t sampleRate,
    int64_t presentationMonoNs
) noexcept {
    // STRICT REAL-TIME PATH: ZERO locks, ZERO allocations.
    if (framesRendered <= 0 || sampleRate <= 0) return;
    if (!playing_.load(std::memory_order_acquire)) return;

    const AnchorSnapshot ctrl = readAnchorLockFree(controlSlots_, activeControlSlot_);
    const uint64_t ctrlEpoch = ctrl.controlEpoch;

    const int64_t wallNowNs = monotonicNowNs();
    const int64_t cbMonoNs = (presentationMonoNs > 0) ? presentationMonoNs : wallNowNs;
    const float rate = playbackRate_.load(std::memory_order_relaxed);
    const double burstWallUs = (static_cast<double>(framesRendered) * 1000000.0) / static_cast<double>(sampleRate);
    const int64_t burstWallNs = static_cast<int64_t>(std::llround(burstWallUs * 1000.0));
    const int64_t deltaUs = static_cast<int64_t>(std::llround(burstWallUs * static_cast<double>(rate)));

    if (rtObservedControlEpoch_ != ctrlEpoch) {
        // Anchor strictly to ctrl.timelineUs + deltaUs (matching NativeAudioMixerPipeline, which
        // begins mixing from ctrl.timelineUs). Never add Oboe startup warmup latency, which would
        // inject a permanent 30-120ms A/V lip-sync offset on every play().
        rtTimelineUs_ = ctrl.timelineUs + deltaUs;
        rtAnchorMonoNs_ = cbMonoNs + burstWallNs;
        rtObservedControlEpoch_ = ctrlEpoch;
    } else {
        rtTimelineUs_ += deltaUs;
        if (presentationMonoNs > 0) {
            rtAnchorMonoNs_ = presentationMonoNs;
        } else {
            rtAnchorMonoNs_ += burstWallNs;
            const int64_t errNs = (cbMonoNs + burstWallNs) - rtAnchorMonoNs_;
            if (std::abs(errNs) > 50000000LL) {
                rtAnchorMonoNs_ = cbMonoNs + burstWallNs;
            } else {
                rtAnchorMonoNs_ += errNs / 20;
            }
        }
    }

    const uint32_t nextAudioIdx = (activeAudioSlot_.load(std::memory_order_relaxed) ^ 1U) & 1U;
    AnchorSlot& out = audioSlots_[nextAudioIdx];
    const uint64_t seq = out.seq.load(std::memory_order_relaxed);
    out.seq.store(seq + 1ULL, std::memory_order_release);
    out.timelineUs.store(rtTimelineUs_, std::memory_order_relaxed);
    out.monoNs.store(rtAnchorMonoNs_, std::memory_order_relaxed);
    out.controlEpoch.store(ctrlEpoch, std::memory_order_relaxed);
    out.seq.store(seq + 2ULL, std::memory_order_release);
    activeAudioSlot_.store(nextAudioIdx, std::memory_order_release);
}

int64_t NativeMasterClock::getCurrentTimelineUs() const noexcept {
    // STRICT LOCK-FREE READ PATH: ZERO locks, ZERO allocations.
    const AnchorSnapshot ctrl = readAnchorLockFree(controlSlots_, activeControlSlot_);

    if (!playing_.load(std::memory_order_acquire)) {
        return ctrl.timelineUs;
    }

    const int64_t nowNs = monotonicNowNs();
    const float rate = playbackRate_.load(std::memory_order_acquire);
    const bool audioHealthy = audioStreamHealthy_.load(std::memory_order_acquire);
    int64_t candidateUs = -1;

    if (audioHealthy) {
        const AnchorSnapshot audio = readAnchorLockFree(audioSlots_, activeAudioSlot_);
        if (audio.controlEpoch == ctrl.controlEpoch) {
            const int64_t deltaNs = nowNs - audio.monoNs;
            const int64_t clampedDeltaNs = std::clamp<int64_t>(deltaNs, -100000000LL, 250000000LL);
            const int64_t interpUs = static_cast<int64_t>(
                (static_cast<double>(clampedDeltaNs) / 1000.0) * static_cast<double>(rate)
            );
            const int64_t outLatUs = outputLatencyUs_.load(std::memory_order_acquire);
            const int64_t latTimelineUs = (outLatUs > 0)
                ? static_cast<int64_t>(std::llround(static_cast<double>(outLatUs) * static_cast<double>(rate)))
                : 0LL;
            candidateUs = std::max<int64_t>(0, audio.timelineUs + interpUs - latTimelineUs);
        }
    }

    if (candidateUs < 0) {
        const int64_t elapsedNs = std::max<int64_t>(0, nowNs - ctrl.monoNs);
        constexpr int64_t kAudioStartupGraceNs = 150000000LL; // 150 ms Oboe callback warmup window
        if (audioHealthy && elapsedNs < kAudioStartupGraceNs) {
            // Audio stream is healthy and warming up to render from ctrl.timelineUs: hold cleanly
            // at ctrl.timelineUs so video launches in 0ms lockstep with the first audio callback.
            candidateUs = std::max<int64_t>(0, ctrl.timelineUs);
        } else {
            // Smooth CLOCK_MONOTONIC fallback when audio stream is unhealthy/silent or stalled.
            const int64_t effectiveElapsedNs = audioHealthy
                ? std::max<int64_t>(0, elapsedNs - kAudioStartupGraceNs)
                : elapsedNs;
            const int64_t elapsedUs = static_cast<int64_t>(
                (static_cast<double>(effectiveElapsedNs) / 1000.0) * static_cast<double>(rate)
            );
            candidateUs = std::max<int64_t>(0, ctrl.timelineUs + elapsedUs);
        }
    }

    // Atomic single-word (epoch, highWaterUs) CAS floor: zero torn reads, strictly monotonic
    // non-backward progression within each control epoch (preserves MediaTek smoothness).
    const uint64_t expectedEpoch20 = ctrl.controlEpoch & kHighWaterEpochMask;
    uint64_t packed = highWaterPacked_.load(std::memory_order_acquire);
    while (((packed >> kHighWaterUsBits) & kHighWaterEpochMask) == expectedEpoch20) {
        const int64_t hwUs = static_cast<int64_t>(packed & kHighWaterUsMask);
        if (candidateUs <= hwUs) {
            return hwUs;
        }
        const uint64_t desired = packHighWater(ctrl.controlEpoch, candidateUs);
        if (highWaterPacked_.compare_exchange_weak(
                packed, desired, std::memory_order_acq_rel, std::memory_order_acquire)) {
            return candidateUs;
        }
    }
    return candidateUs;
}

bool NativeMasterClock::isPlaying() const noexcept {
    return playing_.load(std::memory_order_acquire);
}

float NativeMasterClock::getPlaybackRate() const noexcept {
    return playbackRate_.load(std::memory_order_acquire);
}

uint64_t NativeMasterClock::getSeekGeneration() const noexcept {
    return seekGeneration_.load(std::memory_order_acquire);
}

} // namespace flowcut
