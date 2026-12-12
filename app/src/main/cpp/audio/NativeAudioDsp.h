#pragma once

#include <array>
#include <cstdint>
#include <vector>

namespace flowcut {

/**
 * Per-track deterministic C++20 audio DSP configuration shared 1:1 between
 * Live Preview (`NativeAudioMixerPipeline` producer thread) and Offline Export
 * (`NativeAudioMixerPipeline::renderOfflineFrames` -> `NativeOfflineAudioEncoder`).
 *
 * Strictly non-AI, zero-cost bypass when flat/off, zero heap allocation during audio processing.
 */
struct NativeAudioDspConfig {
    static constexpr int32_t kEqBandCount = 5;
    static constexpr float kMinEqDb = -12.0f;
    static constexpr float kMaxEqDb = 12.0f;
    static constexpr float kMaxDuckAmount = 0.90f;

    static constexpr int32_t kVoiceEffectNone = 0;
    static constexpr int32_t kVoiceEffectChipmunk = 1;
    static constexpr int32_t kVoiceEffectDeep = 2;
    static constexpr int32_t kVoiceEffectRobot = 3;
    static constexpr int32_t kVoiceEffectEcho = 4;
    static constexpr int32_t kVoiceEffectRadio = 5;
    static constexpr int32_t kVoiceEffectHall = 6;
    static constexpr int32_t kVoiceEffectMax = 6;

    // 5-Band EQ gains in dB: [60Hz, 230Hz, 910Hz, 3600Hz, 12000Hz]
    std::array<float, kEqBandCount> eqBandsDb{0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
    int32_t voiceEffect = kVoiceEffectNone; // 0..6
    float noiseReduction = 0.0f;            // 0.0f..1.0f
    bool autoDuck = false;
    float duckAmount = 0.72f;               // 0.0f..0.90f (0.72f ~= -11 dB attenuation)

    void sanitize() noexcept;

    [[nodiscard]] bool isEqActive() const noexcept;
    [[nodiscard]] bool isVoiceEffectActive() const noexcept;
    [[nodiscard]] bool isDenoiseActive() const noexcept;
    /** True when all per-track DSP stages (EQ, Voice FX, Denoise) are inactive -> zero CPU cost. */
    [[nodiscard]] bool isTrackDspBypassed() const noexcept;

    bool operator==(const NativeAudioDspConfig& other) const noexcept = default;
};

/**
 * Single volume automation keyframe attached to a Main Clip or Audio Track.
 * Timestamps are local to the clip/track timeline start (`localTimeMs >= 0`).
 */
struct NativeAudioVolumeKeyframe {
    int64_t localTimeMs = 0;
    float volume = 1.0f; // Slider volume [0.0f .. 2.0f]

    bool operator==(const NativeAudioVolumeKeyframe& other) const noexcept = default;
};

/**
 * Evaluates piecewise-linear slider volume (`0.0f..2.0f`) at `localUs` from a sorted list of
 * `NativeAudioVolumeKeyframe`s. Returns `fallbackVolume` when `keyframes` is empty.
 */
[[nodiscard]] float evaluateAudioVolumeKeyframes(
    const std::vector<NativeAudioVolumeKeyframe>& keyframes,
    int64_t localUs,
    float fallbackVolume
) noexcept;

/**
 * Pre-allocated, zero-heap-allocation-in-render stereo 48 kHz float32 DSP processor for a single track:
 *  1. Non-AI DSP Noise Reduction: 2nd-order Butterworth HPF (85..110 Hz) + stereo-linked smooth
 *     downward expander / noise gate (5 ms attack, 30 ms hold, 90 ms release).
 *  2. 5-Band RBJ Biquad Equalizer (60 Hz Low-Shelf, 230 / 910 / 3600 Hz Peak Q=1.0, 12 kHz High-Shelf).
 *  3. 7 Duration-Preserving Voice Effects (None, Chipmunk +6st, Deep -5st, Robot 55Hz ring+comb,
 *     Echo 240ms, Radio 300-3200Hz bandpass + tanh warmth, Hall Schroeder reverb).
 *
 * All delay buffers are pre-allocated in `prepare()` and cleanly zeroed in `resetState()` on seek.
 */
class NativeTrackAudioDsp {
public:
    static constexpr int32_t kSampleRate = 48000;
    static constexpr int32_t kChannels = 2;

    NativeTrackAudioDsp();
    ~NativeTrackAudioDsp() = default;

    NativeTrackAudioDsp(const NativeTrackAudioDsp&) = delete;
    NativeTrackAudioDsp& operator=(const NativeTrackAudioDsp&) = delete;

    /** Configures DSP parameters and updates filter coefficients only when values change. */
    void configure(const NativeAudioDspConfig& config);

    /** Flushes all filter delay lines, reverb/echo tails, and envelope states cleanly on seek(). */
    void resetState() noexcept;

    /**
     * Processes `frameCount` interleaved stereo float32 frames in-place.
     * Guaranteed zero heap allocations and zero locks. Immediate zero-cost return when bypassed.
     */
    void processBlock(float* interleavedStereo, int32_t frameCount) noexcept;

    [[nodiscard]] const NativeAudioDspConfig& config() const noexcept { return config_; }
    [[nodiscard]] bool isBypassed() const noexcept { return config_.isTrackDspBypassed(); }

private:
    struct StereoBiquad {
        float b0 = 1.0f;
        float b1 = 0.0f;
        float b2 = 0.0f;
        float a1 = 0.0f;
        float a2 = 0.0f;
        float targetB0 = 1.0f;
        float targetB1 = 0.0f;
        float targetB2 = 0.0f;
        float targetA1 = 0.0f;
        float targetA2 = 0.0f;
        float stepB0 = 0.0f;
        float stepB1 = 0.0f;
        float stepB2 = 0.0f;
        float stepA1 = 0.0f;
        float stepA2 = 0.0f;
        int32_t slewRemaining = 0;
        bool initialized = false;
        float z1L = 0.0f;
        float z2L = 0.0f;
        float z1R = 0.0f;
        float z2R = 0.0f;
        bool active = false;

        void snapToTarget() noexcept {
            b0 = targetB0;
            b1 = targetB1;
            b2 = targetB2;
            a1 = targetA1;
            a2 = targetA2;
            slewRemaining = 0;
        }

        void setTargetCoefficients(
            float nb0, float nb1, float nb2, float na1, float na2,
            int32_t slewSamples
        ) noexcept {
            targetB0 = nb0;
            targetB1 = nb1;
            targetB2 = nb2;
            targetA1 = na1;
            targetA2 = na2;
            if (!initialized || slewSamples <= 1) {
                snapToTarget();
                initialized = true;
                return;
            }
            const float inv = 1.0f / static_cast<float>(slewSamples);
            stepB0 = (targetB0 - b0) * inv;
            stepB1 = (targetB1 - b1) * inv;
            stepB2 = (targetB2 - b2) * inv;
            stepA1 = (targetA1 - a1) * inv;
            stepA2 = (targetA2 - a2) * inv;
            slewRemaining = slewSamples;
        }

        void reset() noexcept {
            snapToTarget();
            z1L = 0.0f;
            z2L = 0.0f;
            z1R = 0.0f;
            z2R = 0.0f;
        }

        inline void process(float& l, float& r) noexcept {
            if (slewRemaining > 0) {
                b0 += stepB0;
                b1 += stepB1;
                b2 += stepB2;
                a1 += stepA1;
                a2 += stepA2;
                if (--slewRemaining == 0) {
                    snapToTarget();
                }
            }
            const float outL = b0 * l + z1L;
            z1L = b1 * l - a1 * outL + z2L;
            z2L = b2 * l - a2 * outL;
            l = outL;

            const float outR = b0 * r + z1R;
            z1R = b1 * r - a1 * outR + z2R;
            z2R = b2 * r - a2 * outR;
            r = outR;
        }
    };

    struct CombFilter {
        std::vector<float> buf;
        int32_t index = 0;
        float filterStore = 0.0f;

        void allocate(int32_t length) {
            buf.assign(static_cast<size_t>(length), 0.0f);
            index = 0;
            filterStore = 0.0f;
        }

        void reset() noexcept {
            std::fill(buf.begin(), buf.end(), 0.0f);
            index = 0;
            filterStore = 0.0f;
        }

        inline float process(float input, float feedback, float damp1, float damp2) noexcept {
            const float output = buf[static_cast<size_t>(index)];
            filterStore = output * damp2 + filterStore * damp1;
            buf[static_cast<size_t>(index)] = input + filterStore * feedback;
            if (++index >= static_cast<int32_t>(buf.size())) index = 0;
            return output;
        }
    };

    struct AllpassFilter {
        std::vector<float> buf;
        int32_t index = 0;

        void allocate(int32_t length) {
            buf.assign(static_cast<size_t>(length), 0.0f);
            index = 0;
        }

        void reset() noexcept {
            std::fill(buf.begin(), buf.end(), 0.0f);
            index = 0;
        }

        inline float process(float input, float feedback) noexcept {
            const float bufOut = buf[static_cast<size_t>(index)];
            const float output = -input + bufOut;
            buf[static_cast<size_t>(index)] = input + bufOut * feedback;
            if (++index >= static_cast<int32_t>(buf.size())) index = 0;
            return output;
        }
    };

    void ensureBuffersAllocated();
    void updateEqCoefficients() noexcept;
    void updateDenoiseCoefficients() noexcept;
    void updateRadioCoefficients() noexcept;

    void processDenoise(float* interleavedStereo, int32_t frameCount) noexcept;
    void processEq(float* interleavedStereo, int32_t frameCount) noexcept;
    void processPitchShift(float* interleavedStereo, int32_t frameCount, float pitchRatio) noexcept;
    void processRobot(float* interleavedStereo, int32_t frameCount) noexcept;
    void processEcho(float* interleavedStereo, int32_t frameCount) noexcept;
    void processRadio(float* interleavedStereo, int32_t frameCount) noexcept;
    void processHall(float* interleavedStereo, int32_t frameCount) noexcept;

    NativeAudioDspConfig config_;
    bool buffersPrepared_ = false;
    bool eqActiveCached_ = false;

    // 5-Band EQ biquads (with 64-sample click-free coefficient slew)
    static constexpr int32_t kEqSlewSamples = 64;
    std::array<StereoBiquad, NativeAudioDspConfig::kEqBandCount> eqFilters_;
    std::array<float, NativeAudioDspConfig::kEqBandCount> cachedEqDb_{0.0f, 0.0f, 0.0f, 0.0f, 0.0f};

    // DSP Noise Reduction (HPF + precomputed linear-domain downward expander LUT, zero log10/pow/exp per block)
    static constexpr int32_t kDenoiseLutSize = 256;
    StereoBiquad denoiseHpf_;
    float cachedNoiseReduction_ = -1.0f;
    float denoiseEnvAttackAlpha_ = 0.0f;
    float denoiseEnvReleaseAlpha_ = 0.0f;
    float denoiseGainAttackAlpha_ = 0.0f;
    float denoiseGainReleaseAlpha_ = 0.0f;
    float denoiseKneeTopLinear_ = 1.0f;
    float denoiseInvKneeTopLinear_ = 1.0f;
    std::array<float, kDenoiseLutSize + 1> denoiseGainLut_{};
    float denoiseEnv_ = 0.0f;
    float denoiseGain_ = 1.0f;
    int32_t denoiseHoldCounter_ = 0;

    // Radio bandpass filters (300 Hz HPF + 3200 Hz LPF)
    StereoBiquad radioHpf_;
    StereoBiquad radioLpf_;

    // Granular pitch shifter (Chipmunk +6st / Deep -5st) — pre-allocated circular stereo buffer
    static constexpr int32_t kPitchBufFrames = 4096; // Power of 2
    static constexpr int32_t kPitchBufMask = kPitchBufFrames - 1;
    static constexpr int32_t kPitchWindowFrames = 1440; // 30 ms @ 48 kHz
    std::vector<float> pitchBufL_;
    std::vector<float> pitchBufR_;
    int32_t pitchWritePos_ = 0;
    float pitchPhase_ = 0.0f;

    // Robot 55 Hz ring modulator + 11 ms metallic comb delay
    static constexpr int32_t kRobotCombFrames = 528; // 11 ms @ 48 kHz
    std::vector<float> robotCombL_;
    std::vector<float> robotCombR_;
    int32_t robotCombPos_ = 0;
    float robotOscPhase_ = 0.0f;

    // Echo 240 ms stereo delay line
    static constexpr int32_t kEchoDelayFrames = 11520; // 240 ms @ 48 kHz
    std::vector<float> echoBufL_;
    std::vector<float> echoBufR_;
    int32_t echoPos_ = 0;

    // Hall Schroeder reverb (4 parallel stereo combs + 2 series stereo allpasses)
    std::array<CombFilter, 4> hallCombsL_;
    std::array<CombFilter, 4> hallCombsR_;
    std::array<AllpassFilter, 2> hallAllpassL_;
    std::array<AllpassFilter, 2> hallAllpassR_;
};

/**
 * Deterministic sidechain auto-ducking envelope tracker shared between live preview
 * and offline export inside `NativeAudioMixerPipeline`.
 *
 * Tracks foreground RMS/peak activity above ~-32 dBFS with ~35 ms attack and ~320 ms release,
 * producing per-frame `duckActivity` in [0.0f .. 1.0f]. Ducked tracks apply:
 *     `gain = 1.0f - duckAmount * duckActivity`
 */
class NativeSidechainDucker {
public:
    static constexpr int32_t kSampleRate = 48000;
    // Speech detection threshold: -32 dBFS ~= 0.02511886f
    static constexpr float kSpeechThresholdLinear = 0.02511886f;

    NativeSidechainDucker() noexcept;

    void reset() noexcept;

    /**
     * Analyzes `frameCount` interleaved stereo foreground samples and fills `outActivity[0..frameCount)`
     * with smoothed sidechain activity in `[0.0f .. 1.0f]`. Zero heap allocations.
     */
    void analyzeForeground(
        const float* foregroundInterleavedStereo,
        int32_t frameCount,
        float* outActivity
    ) noexcept;

    [[nodiscard]] float currentActivity() const noexcept { return duckActivity_; }

private:
    float rmsAlpha_ = 0.0f;
    float attackAlpha_ = 0.0f;
    float releaseAlpha_ = 0.0f;
    float rmsSqState_ = 0.0f;
    float duckActivity_ = 0.0f;
};

} // namespace flowcut
