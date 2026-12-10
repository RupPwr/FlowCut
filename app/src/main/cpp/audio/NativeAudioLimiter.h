#pragma once

#include <algorithm>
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
 * Exact 1-to-1 C++20 port of Kotlin `ClipAudioContributor.computeMultiStreamHeadroomGain(activeStreamCount)`:
 *  - `<= 1` stream: unity gain `1.0f`.
 *  - `>= 2` simultaneous streams: equal-power headroom `1.0f / sqrt(N)` so overlapping Main + PiP +
 *    Audio overlays sum cleanly without harsh clipping.
 */
[[nodiscard]] inline float computeMultiStreamHeadroomGain(int32_t activeStreamCount) noexcept {
    if (activeStreamCount <= 1) {
        return 1.0f;
    }
    return static_cast<float>(1.0 / std::sqrt(static_cast<double>(activeStreamCount)));
}

/**
 * Unified soft-knee saturation limiter shared verbatim between Real-Time Preview (`NativeOboeMixer`)
 * and Offline Export (`NativeAudioMixerPipeline::renderOfflineFrames`).
 *
 * Exact 1-to-1 C++20 port of Kotlin `ClipAudioContributor.softLimit(x)`:
 *  - `|x| <= 0.6f`: completely linear, zero harmonic distortion.
 *  - `|x| > 0.6f`: smooth asymptotic compression toward `+-0.99f` without hard clipping.
 *  - Non-finite inputs clamp cleanly to `0.0f`.
 *
 * Strictly zero-allocation, lock-free, branch-light, and O(1) for `onAudioReady` RT safety.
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

} // namespace flowcut::audio_dsp
