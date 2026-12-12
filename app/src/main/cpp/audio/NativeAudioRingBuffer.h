#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>

namespace flowcut {

/**
 * Lock-free Single-Producer Single-Consumer (SPSC) stereo float32 PCM ring buffer.
 *
 * Capacity is 131,072 stereo frames (~2.73 seconds at 48,000 Hz, power of two for bitmask wrap).
 * - Producer thread exclusively advances writePos_.
 * - Real-time Oboe consumer thread exclusively advances readPos_.
 * - Zero heap allocations and zero mutex locks in writeFrames(), readAndMixAdd(), skipFrames(),
 *   and requestFlush().
 */
class NativeAudioRingBuffer {
public:
    static constexpr uint32_t kChannels = 2;
    static constexpr uint32_t kCapacityFrames = 131072; // 2^17 frames (~2.73s @ 48 kHz)
    static constexpr uint32_t kFrameMask = kCapacityFrames - 1;

    NativeAudioRingBuffer()
        : buffer_(std::make_unique<float[]>(static_cast<size_t>(kCapacityFrames) * kChannels)) {}

    NativeAudioRingBuffer(const NativeAudioRingBuffer&) = delete;
    NativeAudioRingBuffer& operator=(const NativeAudioRingBuffer&) = delete;

    /**
     * Signals from control/UI thread that a seek/flush is starting so the RT consumer stops
     * playing stale pre-seek samples until the producer commits the new post-seek barrier.
     */
    void requestFlush() noexcept {
        discardPending_.store(true, std::memory_order_release);
        flushEpoch_.fetch_add(1, std::memory_order_release);
    }

    /**
     * Producer-only (called inside resetForSeek() before writing post-seek samples):
     * Atomically marks [writePos_] as the exact start boundary of the new post-seek epoch.
     * - While playing (consumer active): consumer jumps readPos_ up to [flushBarrierPos_] without
     *   ever discarding post-seek samples written after [flushBarrierPos_].
     * - While paused/idle (consumer inactive): advances readPos_ = writePos_ safely so availableWrite()
     *   stays full across repeated paused seeks and availableRead() drops to 0 for immediate pre-roll.
     */
    void commitFlushAtWritePos(bool consumerPlaying) noexcept {
        const uint64_t w = writePos_.load(std::memory_order_relaxed);
        // Publish barrier with seq_cst before inspecting consumerInCallback_ (Dekker pair with readAndMixAdd).
        flushBarrierPos_.store(w, std::memory_order_seq_cst);
        flushEpoch_.fetch_add(1, std::memory_order_release);
        if (!consumerPlaying && consumerInCallback_.load(std::memory_order_seq_cst) == 0u) {
            advanceReadPosMonotonic(w);
        }
        discardPending_.store(false, std::memory_order_release);
    }

    /**
     * Producer-only: when consumer is paused/stopped and not inside readAndMixAdd(), reclaims
     * already-flushed pre-barrier space so repeated paused seeks never exhaust ring capacity.
     */
    void reclaimFlushedIfConsumerIdle() noexcept {
        const uint64_t barrier = flushBarrierPos_.load(std::memory_order_seq_cst);
        if (consumerInCallback_.load(std::memory_order_seq_cst) == 0u) {
            advanceReadPosMonotonic(barrier);
        }
    }

    /** Hard reset safe ONLY when both producer and consumer are stopped. */
    void clearWhenStopped() noexcept {
        writePos_.store(0, std::memory_order_relaxed);
        readPos_.store(0, std::memory_order_relaxed);
        flushBarrierPos_.store(0, std::memory_order_relaxed);
        discardPending_.store(false, std::memory_order_relaxed);
        flushEpoch_.store(0, std::memory_order_relaxed);
    }

    [[nodiscard]] uint32_t flushEpoch() const noexcept {
        return flushEpoch_.load(std::memory_order_acquire);
    }

    /** Unread post-flush stereo frames currently buffered and ready for playback. */
    uint32_t availableRead() const noexcept {
        if (discardPending_.load(std::memory_order_acquire)) {
            return 0;
        }
        const uint64_t w = writePos_.load(std::memory_order_acquire);
        const uint64_t r = readPos_.load(std::memory_order_acquire);
        const uint64_t barrier = flushBarrierPos_.load(std::memory_order_acquire);
        const uint64_t effectiveRead = std::max(r, barrier);
        return (w >= effectiveRead) ? static_cast<uint32_t>(w - effectiveRead) : 0;
    }

    /** Free stereo frames available for producer to write without overwriting unread/in-flight slots. */
    uint32_t availableWrite() const noexcept {
        const uint64_t w = writePos_.load(std::memory_order_relaxed);
        const uint64_t r = readPos_.load(std::memory_order_acquire);
        const uint64_t used = (w >= r) ? (w - r) : 0;
        return (used < kCapacityFrames) ? static_cast<uint32_t>(kCapacityFrames - used) : 0;
    }

    /** Producer-only: writes up to [frameCount] interleaved stereo float frames. Zero allocations. */
    uint32_t writeFrames(const float* srcStereo, uint32_t frameCount) noexcept {
        if (srcStereo == nullptr || frameCount == 0) return 0;
        const uint64_t w = writePos_.load(std::memory_order_relaxed);
        const uint64_t r = readPos_.load(std::memory_order_acquire);
        const uint64_t used = (w >= r) ? (w - r) : 0;
        const uint32_t freeFrames =
            (used < kCapacityFrames) ? static_cast<uint32_t>(kCapacityFrames - used) : 0;
        const uint32_t toWrite = std::min(frameCount, freeFrames);
        if (toWrite == 0) return 0;

        const uint32_t startIdx = static_cast<uint32_t>(w & kFrameMask);
        const uint32_t firstPart = std::min(toWrite, kCapacityFrames - startIdx);
        const uint32_t secondPart = toWrite - firstPart;

        std::memcpy(
            buffer_.get() + static_cast<size_t>(startIdx) * kChannels,
            srcStereo,
            static_cast<size_t>(firstPart) * kChannels * sizeof(float)
        );
        if (secondPart > 0) {
            std::memcpy(
                buffer_.get(),
                srcStereo + static_cast<size_t>(firstPart) * kChannels,
                static_cast<size_t>(secondPart) * kChannels * sizeof(float)
            );
        }
        writePos_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    /** Producer-only: writes [frameCount] stereo silence frames without needing a source buffer. */
    uint32_t writeSilence(uint32_t frameCount) noexcept {
        if (frameCount == 0) return 0;
        const uint64_t w = writePos_.load(std::memory_order_relaxed);
        const uint64_t r = readPos_.load(std::memory_order_acquire);
        const uint64_t used = (w >= r) ? (w - r) : 0;
        const uint32_t freeFrames =
            (used < kCapacityFrames) ? static_cast<uint32_t>(kCapacityFrames - used) : 0;
        const uint32_t toWrite = std::min(frameCount, freeFrames);
        if (toWrite == 0) return 0;

        const uint32_t startIdx = static_cast<uint32_t>(w & kFrameMask);
        const uint32_t firstPart = std::min(toWrite, kCapacityFrames - startIdx);
        const uint32_t secondPart = toWrite - firstPart;

        std::memset(
            buffer_.get() + static_cast<size_t>(startIdx) * kChannels,
            0,
            static_cast<size_t>(firstPart) * kChannels * sizeof(float)
        );
        if (secondPart > 0) {
            std::memset(buffer_.get(), 0, static_cast<size_t>(secondPart) * kChannels * sizeof(float));
        }
        writePos_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    /**
     * Consumer-only (Oboe RT callback): reads up to [frameCount] stereo frames, multiplies by
     * [gain], and adds them into [dstStereo]. Strictly lock-free, wait-free, and zero-allocation.
     * Never discards post-seek samples written at or after [flushBarrierPos_].
     */
    uint32_t readAndMixAdd(float* dstStereo, uint32_t frameCount, float gain) noexcept {
        if (frameCount == 0) return 0;

        // Dekker entry fence paired with commitFlushAtWritePos/reclaimFlushedIfConsumerIdle.
        consumerInCallback_.fetch_add(1, std::memory_order_seq_cst);
        struct CallbackScope {
            std::atomic<uint32_t>& counter;
            ~CallbackScope() noexcept {
                counter.fetch_sub(1, std::memory_order_release);
            }
        } scope{consumerInCallback_};

        const uint64_t barrier = flushBarrierPos_.load(std::memory_order_seq_cst);
        const uint64_t w = writePos_.load(std::memory_order_acquire);
        uint64_t r = readPos_.load(std::memory_order_acquire);

        if (discardPending_.load(std::memory_order_acquire)) {
            // Seek flush is in flight on mixer worker: output silence instead of stale pre-seek audio.
            if (r < barrier) {
                advanceReadPosMonotonic(barrier);
            }
            return 0;
        }

        if (r < barrier) {
            // Advance cleanly over pre-seek samples to exact post-seek start; preserve [barrier, w).
            r = barrier;
        }

        const uint32_t avail = (w >= r) ? static_cast<uint32_t>(w - r) : 0;
        const uint32_t toRead = std::min(frameCount, avail);
        if (toRead == 0) {
            advanceReadPosMonotonic(r);
            return 0;
        }

        if (dstStereo != nullptr && gain > 0.0001f) {
            const uint32_t startIdx = static_cast<uint32_t>(r & kFrameMask);
            const uint32_t firstPart = std::min(toRead, kCapacityFrames - startIdx);
            const uint32_t secondPart = toRead - firstPart;

            const float* src1 = buffer_.get() + static_cast<size_t>(startIdx) * kChannels;
            const uint32_t firstSamples = firstPart * kChannels;
            for (uint32_t i = 0; i < firstSamples; ++i) {
                dstStereo[i] += src1[i] * gain;
            }
            if (secondPart > 0) {
                const float* src2 = buffer_.get();
                float* dst2 = dstStereo + firstSamples;
                const uint32_t secondSamples = secondPart * kChannels;
                for (uint32_t i = 0; i < secondSamples; ++i) {
                    dst2[i] += src2[i] * gain;
                }
            }
        }

        advanceReadPosMonotonic(r + toRead);
        return toRead;
    }

private:
    void advanceReadPosMonotonic(uint64_t target) noexcept {
        uint64_t cur = readPos_.load(std::memory_order_acquire);
        while (cur < target &&
               !readPos_.compare_exchange_weak(
                   cur, target, std::memory_order_acq_rel, std::memory_order_acquire)) {
        }
    }

    std::unique_ptr<float[]> buffer_;
    alignas(64) std::atomic<uint64_t> writePos_{0};
    alignas(64) std::atomic<uint64_t> readPos_{0};
    alignas(64) std::atomic<uint64_t> flushBarrierPos_{0};
    alignas(64) std::atomic<uint32_t> flushEpoch_{0};
    alignas(64) std::atomic<bool> discardPending_{false};
    alignas(64) std::atomic<uint32_t> consumerInCallback_{0};
};

} // namespace flowcut
