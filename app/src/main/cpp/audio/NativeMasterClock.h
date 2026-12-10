#pragma once

#include <atomic>
#include <cstdint>

namespace flowcut {

/**
 * Lock-free authoritative timeline master clock driven by Oboe's real-time audio stream
 * (`CLOCK_MONOTONIC` timestamp + rendered frame progression), with automatic fallback to
 * `CLOCK_MONOTONIC` when audio is muted/silent or recovering from a routing disconnect.
 *
 * Safe for concurrent lock-free reads from GL render and video decoder threads and wait-free
 * updates from Oboe's real-time `onAudioReady()` callback.
 */
class NativeMasterClock {
public:
    NativeMasterClock();

    void play() noexcept;
    void pause() noexcept;
    void seekTo(int64_t timelineUs) noexcept;
    void setPlaybackRate(float rate) noexcept;
    void setAudioStreamHealthy(bool healthy) noexcept;

    /**
     * Wait-free real-time audio callback hook: advances audio-driven timeline position and
     * publishes an atomic snapshot anchored to [presentationMonoNs] (or current CLOCK_MONOTONIC
     * if [presentationMonoNs] <= 0). Zero allocations, zero locks.
     */
    void onAudioCallbackRendered(
        int32_t framesRendered,
        int32_t sampleRate,
        int64_t presentationMonoNs
    ) noexcept;

    /** Lock-free authoritative timeline position in microseconds. */
    int64_t getCurrentTimelineUs() const noexcept;
    bool isPlaying() const noexcept;
    float getPlaybackRate() const noexcept;
    uint64_t getSeekGeneration() const noexcept;

    static int64_t monotonicNowNs() noexcept;

private:
    struct AnchorSlot {
        std::atomic<int64_t> timelineUs{0};
        std::atomic<int64_t> monoNs{0};
        std::atomic<uint64_t> controlEpoch{0};
    };

    void publishControlAnchor(int64_t timelineUs, int64_t monoNs, uint64_t epoch) noexcept;

    alignas(64) std::atomic<bool> playing_{false};
    alignas(64) std::atomic<bool> audioStreamHealthy_{false};
    alignas(64) std::atomic<float> playbackRate_{1.0f};
    alignas(64) std::atomic<uint64_t> seekGeneration_{0};
    alignas(64) std::atomic<uint64_t> controlEpoch_{1};

    // Double-buffered control anchors (written on play/pause/seek/rate change)
    AnchorSlot controlSlots_[2];
    alignas(64) std::atomic<uint32_t> activeControlSlot_{0};

    // Double-buffered RT audio anchors (written exclusively by Oboe onAudioReady)
    AnchorSlot audioSlots_[2];
    alignas(64) std::atomic<uint32_t> activeAudioSlot_{0};

    // Audio-thread-private progression state (accessed ONLY inside onAudioCallbackRendered)
    uint64_t rtObservedControlEpoch_{0};
    int64_t rtTimelineUs_{0};
    int64_t rtAnchorMonoNs_{0};

    // Per-epoch monotonic floor ensuring interpolation handoffs never step backwards
    alignas(64) mutable std::atomic<uint64_t> highWaterEpoch_{1};
    alignas(64) mutable std::atomic<int64_t> highWaterTimelineUs_{0};
};

} // namespace flowcut
