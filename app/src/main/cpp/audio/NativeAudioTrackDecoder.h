#pragma once

#include <cstdint>
#include <deque>
#include <string>
#include <vector>

#include "audio/NativeAudioDsp.h"
#include "core/NativeTimeMap.h"
#include "core/NativeTimelineSnapshot.h"
#include "media/NativeFfmpegDemuxer.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libswresample/swresample.h>
}

namespace flowcut {

enum class NativeAudioTrackKind : int32_t {
    MainClip = 0,
    PipVideo = 1,
    AudioOverlay = 2,
};

struct NativeAudioTrackSpec {
    int fd = -1;
    int64_t length = -1;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    int64_t sourceInUs = 0;
    float volume = 1.0f;
    bool muted = false;
    int64_t fadeInUs = 0;
    int64_t fadeOutUs = 0;
    float speed = 1.0f;
    int32_t trackKind = static_cast<int32_t>(NativeAudioTrackKind::MainClip);
    std::string itemId;
    NativeTimeMap timeMap;
    NativeAnimationSpec animation;
    NativeAudioDspConfig dsp;
    std::vector<NativeAudioVolumeKeyframe> volumeKeyframes;
};

/**
 * Single-track RAII FFmpeg audio decoder (`NativeFfmpegDemuxer` + `libavcodec` + `libswresample`)
 * producing 48,000 Hz stereo interleaved float32 PCM (pure FFmpeg, zero linear resampler at 1x).
 *
 * Includes:
 *  - High-precision `SwrContext` conversion from any sample format/channel layout/sample rate,
 *    with dynamic mid-stream re-initialization for HE-AAC v1/v2 SBR/PS format shifts.
 *  - Zero-latency pass-through at 1.0x speed, pitch-preserving Hann WSOLA time-scale modification
 *    with deterministic phase accumulation + normalized cross-correlation (NCC) + EOF tail flush
 *    for moderate non-1.0x speeds (0.1x..4.0x), and anti-aliased box-decimation resampling for
 *    high-speed playback (>4.0x..10.0x).
 *  - Quadratic perceptual volume (`ClipAudioContributor` parity), microsecond-accurate fade-in /
 *    fade-out envelopes, and `AUDIO_IN/OUT/LOOP` animation gain evaluation.
 */
class NativeAudioTrackDecoder {
public:
    static constexpr int32_t kOutputSampleRate = 48000;
    static constexpr int32_t kOutputChannels = 2;

    NativeAudioTrackDecoder() = default;
    ~NativeAudioTrackDecoder();

    NativeAudioTrackDecoder(const NativeAudioTrackDecoder&) = delete;
    NativeAudioTrackDecoder& operator=(const NativeAudioTrackDecoder&) = delete;

    bool open(int fd, int64_t length);
    void close();

    bool seekToSourceUs(int64_t sourceUs);

    /**
     * Produces up to [requestedFrames] stereo float32 frames into [outStereo] at [speed] (0.1x..10.0x).
     * Returns number of frames written (`< requestedFrames` only on EOF).
     */
    int32_t readStereoFrames(float* outStereo, int32_t requestedFrames, float speed);

    [[nodiscard]] bool isOpen() const noexcept { return codecCtx_ != nullptr && swrCtx_ != nullptr; }
    [[nodiscard]] bool isEof() const noexcept { return eof_; }
    [[nodiscard]] int64_t currentSourceUs() const noexcept { return currentSourceUs_; }

    /**
     * Computes microsecond-accurate fade-in / fade-out envelope multiplied by quadratic perceptual
     * volume (`ClipAudioContributor::computeEffectiveGain`) and optional `AUDIO_IN/OUT/LOOP`
     * animation gain (`0` if muted).
     * Proportionally clamps overlapping fades so `fadeIn + fadeOut <= clipDurationUs`.
     */
    static float computeEnvelopeGain(
        int64_t localUs,
        int64_t clipDurationUs,
        int64_t fadeInUs,
        int64_t fadeOutUs,
        float volume,
        bool muted,
        const NativeAnimationSpec* animation = nullptr
    ) noexcept;

    /**
     * Computes equal-power audio crossfade gain (`cos(p * PI/2)` outgoing, `sin(p * PI/2)` incoming)
     * matching `TransitionSyncPolicy.equalPowerGainA/B` 1-to-1 across `[transStartUs, transEndUs]`.
     */
    static float computeEqualPowerCrossfadeGain(
        int64_t timelineUs,
        int64_t transStartUs,
        int64_t transEndUs,
        bool isOutgoing
    ) noexcept;

private:
    bool ensureSwrForFormat(int sampleRate, AVSampleFormat sampleFmt, const AVChannelLayout& inLayout);
    bool decodeMoreSourceFrames(int32_t minFramesNeeded);
    bool appendResampledFrame(const AVFrame* frame);
    int32_t produceWsolaFrames(float* outStereo, int32_t requestedFrames, float speed);
    int32_t produceHighSpeedFrames(float* outStereo, int32_t requestedFrames, float speed);
    void resetWsolaState();

    NativeFfmpegDemuxer demuxer_;
    AVCodecContext* codecCtx_ = nullptr;
    SwrContext* swrCtx_ = nullptr;
    int swrInSampleRate_ = 0;
    AVSampleFormat swrInSampleFmt_ = AV_SAMPLE_FMT_NONE;
    AVChannelLayout swrInLayout_{};
    bool swrInLayoutValid_ = false;
    AVPacket* packet_ = nullptr;
    AVFrame* frame_ = nullptr;

    // Resampled 48kHz stereo float32 FIFO (interleaved L, R)
    std::vector<float> pcmFifo_;
    size_t pcmReadFrameOffset_ = 0;

    // WSOLA state for moderate non-1.0x pitch-preserving time scaling (0.1x..4.0x)
    static constexpr int32_t kWsolaWindowFrames = 960;  // 20 ms @ 48 kHz
    static constexpr int32_t kWsolaHopFrames = 480;     // 10 ms synthesis hop (50% overlap)
    static constexpr int32_t kWsolaSearchFrames = 120;  // +-2.5 ms correlation search
    std::vector<float> hannWindow_;
    std::vector<float> wsolaOverlap_;
    std::vector<float> wsolaOutFifo_;
    size_t wsolaOutReadOffset_ = 0;
    double wsolaInputPosFrames_ = 0.0;
    bool wsolaPrimed_ = false;
    bool wsolaEofFlushed_ = false;

    // Anti-aliased high-speed (>4.0x..10.0x) fractional frame cursor & active speed mode
    double highSpeedInputPosFrames_ = 0.0;
    int32_t lastSpeedMode_ = 0; // 0 = 1.0x pass-through, 1 = WSOLA, 2 = >4x decimation

    // Clickless 64-frame (~1.33 ms) linear micro-crossfade across curve speed regime boundaries
    static constexpr int32_t kModeSwitchFadeFrames = 64;
    float lastOutputSampleL_ = 0.0f;
    float lastOutputSampleR_ = 0.0f;
    int32_t modeSwitchFadeRemaining_ = 0;

    int64_t sourceAnchorUs_ = 0;
    int64_t pcmTotalDroppedFrames_ = 0;
    int64_t currentSourceUs_ = 0;
    bool inputEos_ = false;
    bool eof_ = false;
};

} // namespace flowcut
