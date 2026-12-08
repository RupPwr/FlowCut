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

    /** Signals consumer to discard all queued frames atomically on next read (lock-free seek clear). */
    void requestFlush() noexcept {
        flushEpoch_.fetch_add(1, std::memory_order_release);
    }

    /** Hard reset safe ONLY when both producer and consumer are stopped. */
    void clearWhenStopped() noexcept {
        writePos_.store(0, std::memory_order_relaxed);
        readPos_.store(0, std::memory_order_relaxed);
        const uint32_t epoch = flushEpoch_.load(std::memory_order_relaxed);
        consumerObservedEpoch_.store(epoch, std::memory_order_relaxed);
    }

    /** Frames currently available to read (approximate when called off consumer thread). */
    uint32_t availableRead() const noexcept {
        const uint64_t w = writePos_.load(std::memory_order_acquire);
        const uint64_t r = readPos_.load(std::memory_order_acquire);
        return (w >= r) ? static_cast<uint32_t>(w - r) : 0;
    }

    /** Free stereo frames available for producer to write. */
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
     * [gain], and adds them into [dstStereo]. If [gain] <= 0 or [dstStereo] == nullptr, consumes
     * frames without mixing so timeline phase stays synchronized.
     */
    uint32_t readAndMixAdd(float* dstStereo, uint32_t frameCount, float gain) noexcept {
        if (frameCount == 0) return 0;
        const uint64_t w = writePos_.load(std::memory_order_acquire);
        uint64_t r = readPos_.load(std::memory_order_relaxed);

        const uint32_t epoch = flushEpoch_.load(std::memory_order_acquire);
        if (consumerObservedEpoch_.load(std::memory_order_relaxed) != epoch) {
            r = w;
            readPos_.store(r, std::memory_order_release);
            consumerObservedEpoch_.store(epoch, std::memory_order_relaxed);
            return 0;
        }

        const uint32_t avail = (w >= r) ? static_cast<uint32_t>(w - r) : 0;
        const uint32_t toRead = std::min(frameCount, avail);
        if (toRead == 0) return 0;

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

        readPos_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

private:
    std::unique_ptr<float[]> buffer_;
    alignas(64) std::atomic<uint64_t> writePos_{0};
    alignas(64) std::atomic<uint64_t> readPos_{0};
    alignas(64) std::atomic<uint32_t> flushEpoch_{0};
    alignas(64) std::atomic<uint32_t> consumerObservedEpoch_{0};
};

} // namespace flowcut
