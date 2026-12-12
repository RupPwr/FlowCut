#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace flowcut::audio_dsp {

// Matches ClipAudioContributor.kt audio speed bounds (0.1x..10.0x) and WSOLA upper threshold (4.0x).
inline constexpr float kMinAudioSpeed = 0.1f;
inline constexpr float kMaxAudioSpeed = 10.0f;
inline constexpr float kMaxWsolaSpeed = 4.0f;
inline constexpr float kMinSliderVolume = 0.0f;
inline constexpr float kMaxSliderVolume = 2.0f;
inline constexpr float kMaxPerceptualGain = 4.0f;
inline constexpr float kHeadroomSmoothAlpha = 0.015f;

/**
 * Exact 1-to-1 C++20 port of Kotlin `ClipAudioContributor.computeEffectiveGain(sliderVol)`:
 *  - `0.0..1.0`: quadratic perceptual attenuation (`sliderVol^2`) so 50% sounds like half loudness.
 *  - `1.0..2.0`: linear high-impact boost up to `4.0x` (+12 dB) at 200%.
 *
 * Strictly zero-allocation and noexcept for real-time audio safety.
 */
[[nodiscard]] inline float computePerceptualGain(float sliderVol) noexcept {
    if (!std::isfinite(sliderVol) || sliderVol <= 0.0001f) {
        return 0.0f;
    }
    const float v = std::clamp(sliderVol, kMinSliderVolume, kMaxSliderVolume);
    return (v <= 1.0f) ? (v * v) : (1.0f + (v - 1.0f) * 3.0f);
}

/**
 * Legacy helper retained for backward-compatibility tests.
 * Live preview & offline export no longer apply `1/sqrt(N)` bus attenuation (`H-3`), relying on
 * `NativeBrickwallLimiter` instead so adding SFX/voiceover never pumps background music volume.
 */
[[nodiscard]] inline float computeMultiStreamHeadroomGain(int32_t activeStreamCount) noexcept {
    if (activeStreamCount <= 1) {
        return 1.0f;
    }
    return static_cast<float>(1.0 / std::sqrt(static_cast<double>(activeStreamCount)));
}

/**
 * Legacy stateless soft-knee saturation helper retained for compatibility tests.
 * Active Preview & Export buses use `NativeBrickwallLimiter` (`H-3`).
 */
[[nodiscard]] inline float softLimitSample(float x) noexcept {
    if (!std::isfinite(x)) {
        return 0.0f;
    }
    const float absX = std::fabs(x);
    if (absX <= 0.6f) {
        return x;
    }
    const float sign = (x >= 0.0f) ? 1.0f : -1.0f;
    const float diff = absX - 0.6f;
    return sign * (0.6f + 0.39f * (diff / (0.39f + diff)));
}

/**
 * Transparent stereo-linked look-ahead brickwall limiter (`H-3`) shared verbatim by BOTH
 * Real-Time Preview (`NativeAudioMixerPipeline::renderNextMixChunk`) and Offline Export
 * (`NativeAudioMixerPipeline::renderOfflineFrames`).
 *
 * Acoustic specification (@ 48 kHz stereo float32):
 *  - Threshold: -1.0 dBFS (`0.89125094f`). Strictly `1.0x` unity gain below threshold
 *    (0% harmonic distortion, 0 dB loudness loss on mastered commercial music).
 *  - Ceiling:   -0.3 dBFS (`0.96605088f`). True hard ceiling even with 4-8 overlapping hot tracks.
 *  - Look-ahead: 1.5 ms (72 stereo frames) inline zero-allocation ring delay line.
 *  - Ballistics: 0.5 ms fast attack, 65 ms smooth release, stereo-linked peak detection so stereo
 *    image never shifts under heavy limiting.
 *  - Zero heap allocations, zero locks, deterministic across preview and offline export.
 */
class NativeBrickwallLimiter {
public:
    static constexpr int32_t kSampleRate = 48000;
    static constexpr int32_t kChannels = 2;
    static constexpr int32_t kLookaheadFrames = 72;         // 1.5 ms @ 48 kHz
    static constexpr float kThresholdLinear = 0.89125094f;  // -1.0 dBFS
    static constexpr float kCeilingLinear = 0.96605088f;    // -0.3 dBFS
    static constexpr float kKneeHeadroom = kCeilingLinear - kThresholdLinear;
    static constexpr float kAttackAlpha = 0.04081054f;      // 1 - exp(-1 / (0.0005 * 48000))
    static constexpr float kReleaseAlpha = 0.00032046f;     // 1 - exp(-1 / (0.065 * 48000))

    NativeBrickwallLimiter() noexcept {
        reset();
    }

    void reset() noexcept {
        delayLine_.fill(0.0f);
        writePos_ = 0;
        gain_ = 1.0f;
    }

    /** Processes [frameCount] interleaved stereo float32 frames in-place. Zero heap allocations. */
    void processBlock(float* interleavedStereo, int32_t frameCount) noexcept {
        if (interleavedStereo == nullptr || frameCount <= 0) return;

        float g = gain_;
        int32_t pos = writePos_;

        for (int32_t f = 0; f < frameCount; ++f) {
            const size_t idx = static_cast<size_t>(f) * kChannels;
            const float inL = std::isfinite(interleavedStereo[idx]) ? interleavedStereo[idx] : 0.0f;
            const float inR = std::isfinite(interleavedStereo[idx + 1]) ? interleavedStereo[idx + 1] : 0.0f;

            // Read delayed stereo frame from inline look-ahead ring buffer.
            const size_t dIdx = static_cast<size_t>(pos) * kChannels;
            const float delL = delayLine_[dIdx];
            const float delR = delayLine_[dIdx + 1];

            // Store incoming frame into delay line.
            delayLine_[dIdx] = inL;
            delayLine_[dIdx + 1] = inR;
            pos = (pos + 1 < kLookaheadFrames) ? (pos + 1) : 0;

            // Stereo-linked look-ahead peak detection with C1-continuous knee above -1.0 dBFS.
            const float inPeak = std::max(std::fabs(inL), std::fabs(inR));
            float targetGain = 1.0f;
            if (inPeak > kThresholdLinear) {
                const float excess = inPeak - kThresholdLinear;
                const float desiredPeak = kThresholdLinear +
                    kKneeHeadroom * (excess / (kKneeHeadroom + excess));
                targetGain = desiredPeak / inPeak;
            }

            if (targetGain < g) {
                g += (targetGain - g) * kAttackAlpha;
            } else {
                g += (targetGain - g) * kReleaseAlpha;
                if (g > 0.999999f && targetGain >= 1.0f) {
                    g = 1.0f;
                }
            }

            // Brickwall safety guard on delayed output: guarantees |out| <= kCeilingLinear always.
            const float delPeak = std::max(std::fabs(delL), std::fabs(delR));
            float appliedGain = g;
            if (delPeak * appliedGain > kCeilingLinear && delPeak > 1e-9f) {
                appliedGain = kCeilingLinear / delPeak;
                g = appliedGain;
            }

            interleavedStereo[idx] = std::clamp(delL * appliedGain, -kCeilingLinear, kCeilingLinear);
            interleavedStereo[idx + 1] = std::clamp(delR * appliedGain, -kCeilingLinear, kCeilingLinear);
        }

        gain_ = g;
        writePos_ = pos;
    }

    [[nodiscard]] float currentGain() const noexcept { return gain_; }

private:
    std::array<float, static_cast<size_t>(kLookaheadFrames) * kChannels> delayLine_{};
    int32_t writePos_{0};
    float gain_{1.0f};
};

} // namespace flowcut::audio_dsp
