#include "audio/NativeMasterClock.h"

#include <time.h>

#include <algorithm>
#include <cmath>

namespace flowcut {

NativeMasterClock::NativeMasterClock() {
    const int64_t nowNs = monotonicNowNs();
    publishControlAnchor(0, nowNs, 1);
}

int64_t NativeMasterClock::monotonicNowNs() noexcept {
    struct timespec ts {};
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

void NativeMasterClock::publishControlAnchor(int64_t timelineUs, int64_t monoNs, uint64_t epoch) noexcept {
    const uint32_t nextIdx = activeControlSlot_.load(std::memory_order_relaxed) ^ 1U;
    AnchorSlot& slot = controlSlots_[nextIdx];
    slot.timelineUs.store(timelineUs, std::memory_order_relaxed);
    slot.monoNs.store(monoNs, std::memory_order_relaxed);
    slot.controlEpoch.store(epoch, std::memory_order_relaxed);
    activeControlSlot_.store(nextIdx, std::memory_order_release);
}

void NativeMasterClock::play() noexcept {
    if (playing_.load(std::memory_order_acquire)) return;
    const int64_t currentUs = getCurrentTimelineUs();
    const int64_t nowNs = monotonicNowNs();
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchor(currentUs, nowNs, nextEpoch);
    playing_.store(true, std::memory_order_release);
}

void NativeMasterClock::pause() noexcept {
    if (!playing_.load(std::memory_order_acquire)) return;
    const int64_t frozenUs = getCurrentTimelineUs();
    const int64_t nowNs = monotonicNowNs();
    playing_.store(false, std::memory_order_release);
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchor(frozenUs, nowNs, nextEpoch);
}

void NativeMasterClock::seekTo(int64_t timelineUs) noexcept {
    const int64_t clampedUs = std::max<int64_t>(0, timelineUs);
    const int64_t nowNs = monotonicNowNs();
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchor(clampedUs, nowNs, nextEpoch);
    seekGeneration_.fetch_add(1, std::memory_order_release);
}

void NativeMasterClock::setPlaybackRate(float rate) noexcept {
    const float clamped = (std::isfinite(rate) && rate > 0.05f) ? std::min(rate, 8.0f) : 1.0f;
    const int64_t currentUs = getCurrentTimelineUs();
    const int64_t nowNs = monotonicNowNs();
    playbackRate_.store(clamped, std::memory_order_release);
    const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    publishControlAnchor(currentUs, nowNs, nextEpoch);
}

void NativeMasterClock::setAudioStreamHealthy(bool healthy) noexcept {
    const bool wasHealthy = audioStreamHealthy_.load(std::memory_order_acquire);
    if (wasHealthy == healthy) return;
    if (!healthy && playing_.load(std::memory_order_acquire)) {
        // Re-anchor CLOCK_MONOTONIC fallback to current audio timeline seamlessly before dropping health.
        const int64_t currentUs = getCurrentTimelineUs();
        const int64_t nowNs = monotonicNowNs();
        const uint64_t nextEpoch = controlEpoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
        publishControlAnchor(currentUs, nowNs, nextEpoch);
    }
    audioStreamHealthy_.store(healthy, std::memory_order_release);
}

void NativeMasterClock::onAudioCallbackRendered(
    int32_t framesRendered,
    int32_t sampleRate,
    int64_t presentationMonoNs
) noexcept {
    if (framesRendered <= 0 || sampleRate <= 0) return;
    if (!playing_.load(std::memory_order_acquire)) return;

    const uint32_t ctrlIdx = activeControlSlot_.load(std::memory_order_acquire);
    const AnchorSlot& ctrl = controlSlots_[ctrlIdx];
    const uint64_t ctrlEpoch = ctrl.controlEpoch.load(std::memory_order_acquire);

    if (rtObservedControlEpoch_ != ctrlEpoch) {
        rtTimelineUs_ = ctrl.timelineUs.load(std::memory_order_relaxed);
        rtObservedControlEpoch_ = ctrlEpoch;
    }

    const float rate = playbackRate_.load(std::memory_order_relaxed);
    const double deltaUs = (static_cast<double>(framesRendered) * 1000000.0 / static_cast<double>(sampleRate)) *
        static_cast<double>(rate);
    rtTimelineUs_ += static_cast<int64_t>(deltaUs);

    const int64_t anchorNs = (presentationMonoNs > 0) ? presentationMonoNs : monotonicNowNs();
    const uint32_t nextAudioIdx = activeAudioSlot_.load(std::memory_order_relaxed) ^ 1U;
    AnchorSlot& out = audioSlots_[nextAudioIdx];
    out.timelineUs.store(rtTimelineUs_, std::memory_order_relaxed);
    out.monoNs.store(anchorNs, std::memory_order_relaxed);
    out.controlEpoch.store(ctrlEpoch, std::memory_order_release);
    activeAudioSlot_.store(nextAudioIdx, std::memory_order_release);
}

int64_t NativeMasterClock::getCurrentTimelineUs() const noexcept {
    const uint32_t ctrlIdx = activeControlSlot_.load(std::memory_order_acquire);
    const AnchorSlot& ctrl = controlSlots_[ctrlIdx];
    const int64_t ctrlTimelineUs = ctrl.timelineUs.load(std::memory_order_relaxed);
    const int64_t ctrlMonoNs = ctrl.monoNs.load(std::memory_order_relaxed);
    const uint64_t ctrlEpoch = ctrl.controlEpoch.load(std::memory_order_acquire);

    if (!playing_.load(std::memory_order_acquire)) {
        return ctrlTimelineUs;
    }

    const int64_t nowNs = monotonicNowNs();
    const float rate = playbackRate_.load(std::memory_order_acquire);

    if (audioStreamHealthy_.load(std::memory_order_acquire)) {
        const uint32_t audioIdx = activeAudioSlot_.load(std::memory_order_acquire);
        const AnchorSlot& audio = audioSlots_[audioIdx];
        const uint64_t audioEpoch = audio.controlEpoch.load(std::memory_order_acquire);
        if (audioEpoch == ctrlEpoch) {
            const int64_t aTimelineUs = audio.timelineUs.load(std::memory_order_relaxed);
            const int64_t aMonoNs = audio.monoNs.load(std::memory_order_relaxed);
            const int64_t deltaNs = nowNs - aMonoNs;
            // Clamp interpolation window to avoid wild jumps on suspended callbacks.
            const int64_t clampedDeltaNs = std::clamp<int64_t>(deltaNs, -100000000LL, 250000000LL);
            const int64_t interpUs = static_cast<int64_t>(
                (static_cast<double>(clampedDeltaNs) / 1000.0) * static_cast<double>(rate)
            );
            return std::max<int64_t>(0, aTimelineUs + interpUs);
        }
    }

    // Smooth CLOCK_MONOTONIC fallback when audio stream is silent/recovering or warming up.
    const int64_t elapsedNs = std::max<int64_t>(0, nowNs - ctrlMonoNs);
    const int64_t elapsedUs = static_cast<int64_t>(
        (static_cast<double>(elapsedNs) / 1000.0) * static_cast<double>(rate)
    );
    return std::max<int64_t>(0, ctrlTimelineUs + elapsedUs);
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
