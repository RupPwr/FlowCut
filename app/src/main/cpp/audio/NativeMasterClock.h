#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <mutex>

namespace flowcut {

/**
 * Lock-free, zero-allocation 5-sample running median + slow EMA (alpha=0.08) latency smoother
 * for Bluetooth A2DP / OEM HAL latency compensation (`C-3`).
 *
 * Rejects non-finite, negative, >500ms outliers, and transient MediaTek timestamp staircase jumps
 * (a single or double spike is eliminated by the 5-sample median before reaching the EMA).
 */
class NativeLatencySmoother {
public:
    static constexpr int32_t kWindowSize = 5;
    static constexpr double kMaxValidLatencyMs = 500.0;
    static constexpr int64_t kMaxValidLatencyUs = 500000LL;
    static constexpr double kEmaAlpha = 0.08;

    void reset() noexcept {
        window_.fill(0);
        count_ = 0;
        writeIdx_ = 0;
        smoothedUs_ = 0;
        initialized_ = false;
    }

    /** Seeds a baseline latency estimate (e.g. OpenSLES buffer size) without EMA lag. */
    void seedUs(int64_t baselineUs) noexcept {
        const int64_t clamped = std::clamp<int64_t>(baselineUs, 0LL, kMaxValidLatencyUs);
        window_.fill(clamped);
        count_ = kWindowSize;
        writeIdx_ = 0;
        smoothedUs_ = clamped;
        initialized_ = true;
    }

    /** Feeds a raw HAL latency reading in milliseconds and returns the smoothed latency in us. */
    int64_t pushSampleMs(double latencyMs) noexcept {
        if (!std::isfinite(latencyMs) || latencyMs < 0.0 || latencyMs > kMaxValidLatencyMs) {
            return smoothedUs_;
        }
        const int64_t rawUs = std::clamp<int64_t>(
            static_cast<int64_t>(std::llround(latencyMs * 1000.0)),
            0LL,
            kMaxValidLatencyUs
        );
        window_[static_cast<size_t>(writeIdx_)] = rawUs;
        writeIdx_ = (writeIdx_ + 1) % kWindowSize;
        if (count_ < kWindowSize) {
            ++count_;
        }

        // Insertion-sort up to 5 elements on the stack (zero heap allocs, RT-safe).
        std::array<int64_t, kWindowSize> sorted{};
        for (int32_t i = 0; i < count_; ++i) {
            const int64_t val = window_[static_cast<size_t>(i)];
            int32_t j = i - 1;
            while (j >= 0 && sorted[static_cast<size_t>(j)] > val) {
                sorted[static_cast<size_t>(j + 1)] = sorted[static_cast<size_t>(j)];
                --j;
            }
            sorted[static_cast<size_t>(j + 1)] = val;
        }
        const int64_t medianUs = sorted[static_cast<size_t>(count_ / 2)];

        if (!initialized_) {
            smoothedUs_ = medianUs;
            initialized_ = true;
        } else {
            const double delta = static_cast<double>(medianUs - smoothedUs_) * kEmaAlpha;
            smoothedUs_ = std::clamp<int64_t>(
                smoothedUs_ + static_cast<int64_t>(std::llround(delta)),
                0LL,
                kMaxValidLatencyUs
            );
        }
        return smoothedUs_;
    }

    [[nodiscard]] int64_t currentUs() const noexcept { return smoothedUs_; }
    [[nodiscard]] bool isInitialized() const noexcept { return initialized_; }

private:
    std::array<int64_t, kWindowSize> window_{};
    int32_t count_{0};
    int32_t writeIdx_{0};
    int64_t smoothedUs_{0};
    bool initialized_{false};
};

/**
 * Lock-free authoritative timeline master clock driven by Oboe's real-time audio stream
 * (`CLOCK_MONOTONIC` timestamp + rendered frame progression), with automatic fallback to
 * `CLOCK_MONOTONIC` when audio is muted/silent or recovering from a routing disconnect.
 *
 * Concurrency guarantees:
 * - Control-plane writers (play/pause/seekTo/setPlaybackRate/setAudioStreamHealthy) serialize
 *   via a lightweight writer mutex so concurrent UI + Oboe error callbacks can NEVER race on
 *   controlSlots_.
 * - Real-time readers/writers (onAudioCallbackRendered, getCurrentTimelineUs, setOutputLatencyUs)
 *   are 100% lock-free, zero-allocation, and protected against torn reads via per-slot seqlock +
 *   64-bit packed (epoch, highWaterUs) atomic monotonic floor.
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
     * Lock-free smoothed output HAL / Bluetooth A2DP latency update (in microseconds, clamped
     * to [0, 500_000]). Safe to call from RT audio thread.
     */
    void setOutputLatencyUs(int64_t latencyUs) noexcept;
    [[nodiscard]] int64_t getOutputLatencyUs() const noexcept;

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
        std::atomic<uint64_t> seq{0}; // even = stable, odd = writer active
        std::atomic<int64_t> timelineUs{0};
        std::atomic<int64_t> monoNs{0};
        std::atomic<uint64_t> controlEpoch{0};
    };

    struct AnchorSnapshot {
        int64_t timelineUs = 0;
        int64_t monoNs = 0;
        uint64_t controlEpoch = 0;
    };

    static constexpr uint64_t kHighWaterUsBits = 44u;
    static constexpr uint64_t kHighWaterUsMask = (1ULL << kHighWaterUsBits) - 1ULL;
    static constexpr uint64_t kHighWaterEpochMask = (1ULL << (64u - kHighWaterUsBits)) - 1ULL;

    static uint64_t packHighWater(uint64_t epoch, int64_t timelineUs) noexcept;
    static AnchorSnapshot readAnchorLockFree(
        const AnchorSlot (&slots)[2],
        const std::atomic<uint32_t>& activeSlot
    ) noexcept;

    // Must be called ONLY while holding controlWriteMutex_ (or in constructor).
    void publishControlAnchorLocked(int64_t timelineUs, int64_t monoNs, uint64_t epoch) noexcept;

    // Serializes control-plane writers ONLY; NEVER acquired by getCurrentTimelineUs/onAudioCallbackRendered.
    mutable std::mutex controlWriteMutex_;

    alignas(64) std::atomic<bool> playing_{false};
    alignas(64) std::atomic<bool> audioStreamHealthy_{false};
    alignas(64) std::atomic<float> playbackRate_{1.0f};
    alignas(64) std::atomic<uint64_t> seekGeneration_{0};
    alignas(64) std::atomic<uint64_t> controlEpoch_{1};
    alignas(64) std::atomic<int64_t> outputLatencyUs_{0};

    // Double-buffered control anchors (written on play/pause/seek/rate/health change)
    AnchorSlot controlSlots_[2];
    alignas(64) std::atomic<uint32_t> activeControlSlot_{0};

    // Double-buffered RT audio anchors (written exclusively by Oboe onAudioReady)
    AnchorSlot audioSlots_[2];
    alignas(64) std::atomic<uint32_t> activeAudioSlot_{0};

    // Audio-thread-private progression state (accessed ONLY inside onAudioCallbackRendered)
    uint64_t rtObservedControlEpoch_{0};
    int64_t rtTimelineUs_{0};
    int64_t rtAnchorMonoNs_{0};

    // Single 64-bit atomic packing (epoch[63:44] | timelineUs[43:0]) ensuring zero torn reads
    // and strictly monotonic non-backward progression within each control epoch.
    alignas(64) mutable std::atomic<uint64_t> highWaterPacked_{0};
};

} // namespace flowcut
