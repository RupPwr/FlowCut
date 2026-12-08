#pragma once

#include <oboe/Oboe.h>

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>

#include "audio/NativeAudioTrackDecoder.h"
#include "audio/NativeMasterClock.h"

namespace flowcut {

/**
 * Low-latency Oboe stereo float32 real-time multi-track mixer.
 *
 * Real-time guarantees inside [onAudioReady]:
 * - ZERO heap allocations
 * - ZERO mutex locks
 * - ZERO JNI calls
 * - ZERO logging
 *
 * Mixes up to [NativeAudioTrackDecoder::kMaxTracks] lock-free ring buffers with per-track
 * gain/mute, ~5 ms de-click fade-in/out ramps on play/pause/seek transitions, smooth soft-limiting
 * in [-1.0f, 1.0f], and advances [NativeMasterClock] using Oboe's CLOCK_MONOTONIC timestamps.
 * Automatically reopens the Oboe stream in [onErrorAfterClose] on audio routing disconnects.
 */
class NativeOboeMixer : public oboe::AudioStreamDataCallback,
                        public oboe::AudioStreamErrorCallback {
public:
    static constexpr int32_t kSampleRate = 48000;
    static constexpr int32_t kChannels = 2;
    static constexpr float kDeclickRampFrames = 240.0f; // 5 ms @ 48 kHz

    NativeOboeMixer(NativeMasterClock& clock, NativeAudioTrackDecoder& trackDecoder);
    ~NativeOboeMixer() override;

    NativeOboeMixer(const NativeOboeMixer&) = delete;
    NativeOboeMixer& operator=(const NativeOboeMixer&) = delete;

    bool startPlayback();
    void pausePlayback();
    void onSeek();
    void release();

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        int32_t numFrames
    ) override;

    void onErrorAfterClose(oboe::AudioStream* audioStream, oboe::Result error) override;

private:
    bool openStreamLocked();
    void closeStreamLocked();
    static inline float softLimit(float x) noexcept;

    NativeMasterClock& clock_;
    NativeAudioTrackDecoder& trackDecoder_;

    std::mutex streamMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    std::atomic<bool> shuttingDown_{false};
    std::atomic<bool> streamOpened_{false};
    std::atomic<uint64_t> fadeTriggerGeneration_{0};

    // Audio-thread-private de-click envelope state (accessed ONLY in onAudioReady)
    float currentRampGain_{0.0f};
    uint64_t rtObservedFadeGen_{0};
    bool rtWasPlaying_{false};
};

} // namespace flowcut
