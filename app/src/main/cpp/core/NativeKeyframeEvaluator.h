#pragma once

#include <array>
#include <cstdint>
#include <vector>

namespace flowcut {

struct NativeKeyframe {
    int64_t offsetUs = 0; // relative to item startUs
    float panX = 0.0f;
    float panY = 0.0f;
    float scale = 1.0f;
    float rotationDeg = 0.0f;
    float opacity = 1.0f;

    bool operator==(const NativeKeyframe& other) const noexcept = default;
};

struct NativeAnimationSpec {
    int32_t inType = 0;
    int64_t inDurationUs = 500000;
    int32_t outType = 0;
    int64_t outDurationUs = 500000;
    int32_t loopType = 0;
    int64_t loopDurationUs = 1500000;

    [[nodiscard]] bool isActive() const noexcept {
        return inType > 0 || outType > 0 || loopType > 0;
    }

    bool operator==(const NativeAnimationSpec& other) const noexcept = default;
};

struct NativeEvaluatedTransform {
    float scale = 1.0f;
    float panX = 0.0f;
    float panY = 0.0f;
    float rotationDeg = 0.0f;
    float opacity = 1.0f;
    bool flipH = false;
    bool flipV = false;
    float cropLeft = 0.0f;
    float cropTop = 0.0f;
    float cropRight = 1.0f;
    float cropBottom = 1.0f;
};

/**
 * Pure C++20 Keyframe & Layer Animation Evaluator with exact 1-to-1 parity to Kotlin
 * `AnimatedTransformEvaluator`, `LayerAnimationEvaluator`, and `TransitionRenderer.computeOverlayMvp`.
 *
 * Zero heap allocations on the 60fps render thread.
 */
class NativeKeyframeEvaluator {
public:
    static constexpr int64_t kMinInOutDurationUs = 100000;
    static constexpr int64_t kMaxInOutDurationUs = 5000000;
    static constexpr int64_t kMinLoopDurationUs = 250000;
    static constexpr int64_t kMaxLoopDurationUs = 4000000;

    static int64_t resolveEffectiveInDurationUs(
        int64_t layerDurationUs,
        int32_t inType,
        int64_t inDurationUs,
        int32_t outType,
        int64_t outDurationUs
    ) noexcept;

    static int64_t resolveEffectiveOutDurationUs(
        int64_t layerDurationUs,
        int32_t inType,
        int64_t inDurationUs,
        int32_t outType,
        int64_t outDurationUs
    ) noexcept;

    /**
     * Evaluates keyframes (smoothstep interpolation) followed by IN, OUT, and LOOP animations
     * at [timelineUs] for a layer spanning [startUs, endUs).
     */
    static NativeEvaluatedTransform evaluateOverlayTransform(
        const NativeEvaluatedTransform& base,
        const std::vector<NativeKeyframe>& keyframes,
        const NativeAnimationSpec& anim,
        int64_t startUs,
        int64_t endUs,
        int64_t timelineUs
    ) noexcept;

    /**
     * Evaluates an intensity multiplier [0..1] for Filter/Effect lanes (1-to-1 Kotlin parity).
     */
    static float evaluateFilterEffectIntensityMultiplier(
        const NativeAnimationSpec& anim,
        int64_t localUs,
        int64_t layerDurationUs
    ) noexcept;

    /**
     * Evaluates an amplitude/gain envelope multiplier [0..1] for Audio/Music layers
     * (1-to-1 parity with Kotlin LayerAnimationEvaluator.evaluateAudioAnimationGain).
     */
    static float evaluateAudioAnimationGain(
        const NativeAnimationSpec& anim,
        int64_t localUs,
        int64_t layerDurationUs
    ) noexcept;

    /**
     * Computes column-major 4x4 OpenGL MVP matrix matching `TransitionRenderer.computeOverlayMvp`.
     */
    static void computeOverlayMvp(
        std::array<float, 16>& outMvp,
        const NativeEvaluatedTransform& transform,
        int32_t texWidth,
        int32_t texHeight,
        int32_t displayWidth,
        int32_t displayHeight
    ) noexcept;
};

} // namespace flowcut
