#pragma once

#include <oboe/Oboe.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeMasterClock.h"

namespace flowcut {

/**
 * Cross-device hardened Oboe stereo real-time audio output driven by [NativeAudioMixerPipeline].
 *
 * Key guarantees:
 * - 4-tier Oboe open fallback chain driven by `NativeDeviceQuirkRegistry::currentAudioQuirkProfile()`:
 *   1. AAudio + (LowLatency if device-allowed else None) + Float32
 *   2. AAudio + None + Float32
 *   3. AAudio + None + Int16 (lock-free TPDF-dithered float32->int16 conversion)
 *   4. OpenSLES + None + Int16
 * - Dynamic burst-based buffer sizing + adaptive off-RT xRun buffer expansion up to max burst cap.
 * - Lock-free fractional sample-rate parity when hardware opens at != 48 kHz (44.1 kHz, 16 kHz BT SCO).
 * - Smoothed 5-sample median + slow EMA Bluetooth/HAL latency polling fed into `NativeMasterClock`.
 * - Single reusable off-RT control worker for async exponential-backoff reopen and buffer expansion.
 * - Click-free ~5 ms fade-out before pause, ~3 ms/~5 ms seek crossfade, and ~5 ms smoothed duck gain.
 *
 * Real-time guarantees inside [onAudioReady]:
 * - ZERO heap allocations
 * - ZERO mutex locks
 * - ZERO JNI calls
 * - ZERO logging
 * - ZERO syscalls / condition-variable notifications
 */
class NativeOboeMixer : public oboe::AudioStreamDataCallback,
                        public oboe::AudioStreamErrorCallback {
public:
    static constexpr int32_t kSampleRate = 48000;
    static constexpr int32_t kChannels = 2;
    static constexpr float kDeclickRampFrames = 240.0f; // 5 ms @ 48 kHz
    static constexpr int32_t kMaxRtCallbackFrames = 8192;
    static constexpr int32_t kMaxRtSrcFrames = 24576;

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
    [[nodiscard]] int32_t activeBufferSizeInFrames() const;
    [[nodiscard]] bool isInt16Output() const noexcept {
        return activeFormat_.load(std::memory_order_acquire) ==
               static_cast<int32_t>(oboe::AudioFormat::I16);
    }

    void setAudioDuckGain(float gain) noexcept;

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        int32_t numFrames
    ) override;

    void onErrorAfterClose(oboe::AudioStream* audioStream, oboe::Result error) override;

private:
    void ensureControlWorkerStarted();
    void stopControlWorker();
    void controlWorkerLoop();

    bool openStreamLocked();
    void closeStreamLocked();
    void pullResampled48kToActiveRateRt(
        float* dstInterleaved,
        int32_t outFrames,
        int32_t targetSampleRate
    ) noexcept;
    void writeFloatScratchToOutputRt(
        void* audioData,
        int32_t frameOffset,
        int32_t chunkFrames,
        bool useInt16
    ) noexcept;

    NativeMasterClock& clock_;
    NativeAudioMixerPipeline& mixerPipeline_;

    mutable std::mutex streamMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;

    // Single reusable off-RT worker for async backoff reopen & adaptive xRun buffer expansion
    std::mutex controlWorkerMutex_;
    std::condition_variable controlWorkerCv_;
    std::thread controlWorkerThread_;
    bool controlWorkerStarted_{false};
    bool controlWorkerStop_{false};

    std::atomic<bool> shuttingDown_{false};
    std::atomic<bool> suspended_{false};
    std::atomic<bool> streamOpened_{false};
    std::atomic<bool> pendingReopen_{false};
    std::atomic<bool> pendingBufferExpand_{false};
    std::atomic<bool> pauseFadeRequested_{false};
    std::atomic<bool> seekFadeRequested_{false};
    std::atomic<uint64_t> fadeTriggerGeneration_{0};
    std::atomic<int64_t> callbackCount_{0};
    std::atomic<float> duckGain_{1.0f};
    std::atomic<float> rtRampGainSnapshot_{0.0f};

    // Active stream config atomics (written off-RT under streamMutex_, read lock-free in RT)
    std::atomic<int32_t> activeSampleRate_{kSampleRate};
    std::atomic<int32_t> activeFormat_{static_cast<int32_t>(oboe::AudioFormat::Float)};
    std::atomic<int32_t> activeAudioApi_{static_cast<int32_t>(oboe::AudioApi::Unspecified)};
    std::atomic<int32_t> activeFramesPerBurst_{192};
    std::atomic<int32_t> activeBufferFrames_{384};
    std::atomic<int32_t> maxTargetBufferFrames_{768};

    // Pre-allocated RT scratch buffers (allocated ONCE in constructor, NEVER resized in RT)
    std::vector<float> rtFloatScratch_;
    std::vector<float> rtSrcBuf_;

    // Audio-thread-private state (accessed ONLY inside onAudioReady or while stream is stopped)
    float currentRampGain_{0.0f};
    float rtSmoothedDuck_{1.0f};
    float rtDuckAlpha_{0.004158f};        // 1 - exp(-1 / (0.005 * 48000))
    float rtRampStep_{1.0f / 240.0f};     // ~5 ms ramp
    float rtSeekDownStep_{1.0f / 144.0f}; // ~3 ms seek fade-down
    bool rtSeekFadingDown_{false};
    uint64_t rtObservedFadeGen_{0};
    bool rtWasPlaying_{false};
    int32_t rtSrcAvailFrames_{0};
    double rtSrcPhase_{0.0};
    int32_t rtLastXRunCount_{0};
    int32_t rtXRunCooldownCallbacks_{0};
    int32_t rtLatencyPollCounter_{0};
    uint32_t rtDitherState_{0x9E3779B9u};
    NativeLatencySmoother latencySmoother_;
};

} // namespace flowcut
