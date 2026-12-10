#pragma once

#include <oboe/Oboe.h>

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>

#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeMasterClock.h"

namespace flowcut {

/**
 * Low-latency Oboe stereo float32 real-time audio output driven by [NativeAudioMixerPipeline].
 *
 * Real-time guarantees inside [onAudioReady]:
 * - ZERO heap allocations
 * - ZERO mutex locks
 * - ZERO JNI calls
 * - ZERO logging
 * - O(numFrames) regardless of total active audio track count (unlimited tracks pre-mixed off-RT).
 *
 * Applies ~5 ms de-click fade-in/out ramps on play/pause/seek transitions, smooth cubic soft-limiting
 * in [-1.0f, 1.0f], and advances [NativeMasterClock] using Oboe's CLOCK_MONOTONIC timestamps.
 */
class NativeOboeMixer : public oboe::AudioStreamDataCallback,
                        public oboe::AudioStreamErrorCallback {
public:
    static constexpr int32_t kSampleRate = 48000;
    static constexpr int32_t kChannels = 2;
    static constexpr float kDeclickRampFrames = 240.0f; // 5 ms @ 48 kHz

    NativeOboeMixer(NativeMasterClock& clock, NativeAudioMixerPipeline& mixerPipeline);
    ~NativeOboeMixer() override;

    NativeOboeMixer(const NativeOboeMixer&) = delete;
    NativeOboeMixer& operator=(const NativeOboeMixer&) = delete;

    bool startPlayback();
    void pausePlayback();
    /** Closes the Oboe audio stream on background (`ON_STOP`); next `startPlayback()` reopens cleanly. */
    void closeStream();
    void onSeek();
    void release();

    [[nodiscard]] int64_t callbackCount() const noexcept {
        return callbackCount_.load(std::memory_order_acquire);
    }
    [[nodiscard]] bool isStreamOpen() const noexcept {
        return streamOpened_.load(std::memory_order_acquire);
    }
    [[nodiscard]] std::string audioApiName() const;
    [[nodiscard]] int32_t activeSampleRate() const;
    [[nodiscard]] int32_t activeFramesPerBurst() const;

    void setAudioDuckGain(float gain) noexcept;

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        int32_t numFrames
    ) override;

    void onErrorAfterClose(oboe::AudioStream* audioStream, oboe::Result error) override;

private:
    bool openStreamLocked();
    void closeStreamLocked();

    NativeMasterClock& clock_;
    NativeAudioMixerPipeline& mixerPipeline_;

    mutable std::mutex streamMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    std::atomic<bool> shuttingDown_{false};
    std::atomic<bool> suspended_{false};
    std::atomic<bool> streamOpened_{false};
    std::atomic<uint64_t> fadeTriggerGeneration_{0};
    std::atomic<int64_t> callbackCount_{0};
    std::atomic<float> duckGain_{1.0f};

    // Audio-thread-private de-click envelope state (accessed ONLY in onAudioReady)
    float currentRampGain_{0.0f};
    uint64_t rtObservedFadeGen_{0};
    bool rtWasPlaying_{false};
};

} // namespace flowcut
