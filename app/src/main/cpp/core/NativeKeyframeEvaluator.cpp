#include "core/NativeKeyframeEvaluator.h"

#include <algorithm>
#include <cmath>

namespace flowcut {
namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kTwoPi = 6.28318530717958647692f;
constexpr float kDegToRad = kPi / 180.0f;

void setIdentity4x4(std::array<float, 16>& m) noexcept {
    m.fill(0.0f);
    m[0] = 1.0f;
    m[5] = 1.0f;
    m[10] = 1.0f;
    m[15] = 1.0f;
}

void postTranslate4x4(std::array<float, 16>& m, float tx, float ty) noexcept {
    // Column-major post-multiply by T(tx, ty, 0): col3 += col0*tx + col1*ty
    for (int i = 0; i < 4; ++i) {
        m[12 + i] += m[i] * tx + m[4 + i] * ty;
    }
}

void postScale4x4(std::array<float, 16>& m, float sx, float sy) noexcept {
    for (int i = 0; i < 4; ++i) {
        m[i] *= sx;
        m[4 + i] *= sy;
    }
}

void postRotateZ4x4(std::array<float, 16>& m, float angleDeg) noexcept {
    const float rad = angleDeg * kDegToRad;
    const float c = std::cos(rad);
    const float s = std::sin(rad);
    for (int i = 0; i < 4; ++i) {
        const float m0 = m[i];
        const float m1 = m[4 + i];
        m[i] = m0 * c + m1 * s;
        m[4 + i] = m1 * c - m0 * s;
    }
}

} // namespace

int64_t NativeKeyframeEvaluator::resolveEffectiveInDurationUs(
    int64_t layerDurationUs,
    int32_t inType,
    int64_t inDurationUs,
    int32_t outType,
    int64_t outDurationUs
) noexcept {
    if (inType <= 0 || layerDurationUs <= 0) return 0;
    const int64_t minDur = std::min(kMinInOutDurationUs, layerDurationUs);
    const int64_t clampedIn = std::clamp(inDurationUs, minDur, layerDurationUs);
    if (outType <= 0) return clampedIn;
    const int64_t clampedOut = std::clamp(outDurationUs, minDur, layerDurationUs);
    const int64_t combined = clampedIn + clampedOut;
    if (combined <= layerDurationUs) {
        return clampedIn;
    }
    const double scaled = (static_cast<double>(clampedIn) / static_cast<double>(combined)) *
                          static_cast<double>(layerDurationUs);
    return std::max<int64_t>(1, static_cast<int64_t>(scaled));
}

int64_t NativeKeyframeEvaluator::resolveEffectiveOutDurationUs(
    int64_t layerDurationUs,
    int32_t inType,
    int64_t inDurationUs,
    int32_t outType,
    int64_t outDurationUs
) noexcept {
    if (outType <= 0 || layerDurationUs <= 0) return 0;
    const int64_t minDur = std::min(kMinInOutDurationUs, layerDurationUs);
    const int64_t clampedOut = std::clamp(outDurationUs, minDur, layerDurationUs);
    if (inType <= 0) return clampedOut;
    const int64_t clampedIn = std::clamp(inDurationUs, minDur, layerDurationUs);
    const int64_t combined = clampedIn + clampedOut;
    if (combined <= layerDurationUs) {
        return clampedOut;
    }
    const double scaled = (static_cast<double>(clampedOut) / static_cast<double>(combined)) *
                          static_cast<double>(layerDurationUs);
    return std::max<int64_t>(1, static_cast<int64_t>(scaled));
}

NativeEvaluatedTransform NativeKeyframeEvaluator::evaluateOverlayTransform(
    const NativeEvaluatedTransform& base,
    const std::vector<NativeKeyframe>& keyframes,
    const NativeAnimationSpec& anim,
    int64_t startUs,
    int64_t endUs,
    int64_t timelineUs
) noexcept {
    NativeEvaluatedTransform out = base;
    if (!anim.isActive() && keyframes.empty()) {
        out.scale = std::max(0.01f, out.scale);
        out.opacity = std::clamp(out.opacity, 0.0f, 1.0f);
        return out;
    }

    const int64_t durationUs = std::max<int64_t>(1, endUs - startUs);
    const int64_t localUs = std::clamp<int64_t>(timelineUs - startUs, 0, durationUs);

    float scale = base.scale;
    float panX = base.panX;
    float panY = base.panY;
    float rotationDeg = base.rotationDeg;
    float opacity = base.opacity;

    // 0. Keyframe Transform Interpolation (exact smoothstep parity with Kotlin AnimatedTransformEvaluator)
    if (!keyframes.empty()) {
        if (keyframes.size() == 1) {
            const NativeKeyframe& kf = keyframes[0];
            panX = kf.panX;
            panY = kf.panY;
            scale = kf.scale;
            rotationDeg = kf.rotationDeg;
            opacity = kf.opacity;
        } else {
            const NativeKeyframe* minKf = &keyframes[0];
            const NativeKeyframe* maxKf = &keyframes[0];
            const NativeKeyframe* bestBefore = nullptr;
            const NativeKeyframe* bestAfter = nullptr;
            for (const NativeKeyframe& kf : keyframes) {
                if (kf.offsetUs < minKf->offsetUs) minKf = &kf;
                if (kf.offsetUs >= maxKf->offsetUs) maxKf = &kf;
                if (kf.offsetUs <= localUs &&
                    (bestBefore == nullptr || kf.offsetUs >= bestBefore->offsetUs)) {
                    bestBefore = &kf;
                }
                if (kf.offsetUs >= localUs &&
                    (bestAfter == nullptr || kf.offsetUs <= bestAfter->offsetUs)) {
                    bestAfter = &kf;
                }
            }
            if (bestBefore == nullptr) {
                panX = minKf->panX;
                panY = minKf->panY;
                scale = minKf->scale;
                rotationDeg = minKf->rotationDeg;
                opacity = minKf->opacity;
            } else if (bestAfter == nullptr) {
                panX = maxKf->panX;
                panY = maxKf->panY;
                scale = maxKf->scale;
                rotationDeg = maxKf->rotationDeg;
                opacity = maxKf->opacity;
            } else if (bestBefore->offsetUs >= bestAfter->offsetUs) {
                panX = bestBefore->panX;
                panY = bestBefore->panY;
                scale = bestBefore->scale;
                rotationDeg = bestBefore->rotationDeg;
                opacity = bestBefore->opacity;
            } else {
                const double span = static_cast<double>(std::max<int64_t>(1, bestAfter->offsetUs - bestBefore->offsetUs));
                const float linearT = static_cast<float>(
                    std::clamp(static_cast<double>(localUs - bestBefore->offsetUs) / span, 0.0, 1.0)
                );
                const float t = linearT * linearT * (3.0f - 2.0f * linearT);
                panX = bestBefore->panX + (bestAfter->panX - bestBefore->panX) * t;
                panY = bestBefore->panY + (bestAfter->panY - bestBefore->panY) * t;
                scale = bestBefore->scale + (bestAfter->scale - bestBefore->scale) * t;
                rotationDeg = bestBefore->rotationDeg + (bestAfter->rotationDeg - bestBefore->rotationDeg) * t;
                opacity = bestBefore->opacity + (bestAfter->opacity - bestBefore->opacity) * t;
            }
        }
    }

    const int64_t remainingUs = std::max<int64_t>(0, durationUs - localUs);
    const int64_t effInDurUs = resolveEffectiveInDurationUs(
        durationUs, anim.inType, anim.inDurationUs, anim.outType, anim.outDurationUs
    );
    const int64_t effOutDurUs = resolveEffectiveOutDurationUs(
        durationUs, anim.inType, anim.inDurationUs, anim.outType, anim.outDurationUs
    );

    // 1. IN Animation (IDs 1..9 matching Kotlin LayerAnimationPresets.VISUAL_IN)
    if (anim.inType > 0 && effInDurUs > 0 && localUs < effInDurUs) {
        const float progress = std::clamp(
            static_cast<float>(localUs) / static_cast<float>(effInDurUs), 0.0f, 1.0f
        );
        const float inv = 1.0f - progress;
        const float easeOutCubic = 1.0f - inv * inv * inv;
        switch (anim.inType) {
            case 1: // Fade In
                opacity *= easeOutCubic;
                break;
            case 2: // Zoom In
                scale *= (0.08f + 0.92f * easeOutCubic);
                opacity *= easeOutCubic;
                break;
            case 3: // Zoom Out
                scale *= (1.0f + 1.25f * (1.0f - easeOutCubic));
                opacity *= easeOutCubic;
                break;
            case 4: // Slide Left (enter from right)
                panX += (1.0f - easeOutCubic) * 0.75f;
                opacity *= (0.2f + 0.8f * easeOutCubic);
                break;
            case 5: // Slide Right (enter from left)
                panX -= (1.0f - easeOutCubic) * 0.75f;
                opacity *= (0.2f + 0.8f * easeOutCubic);
                break;
            case 6: // Slide Up (enter from bottom)
                panY -= (1.0f - easeOutCubic) * 0.75f;
                opacity *= (0.2f + 0.8f * easeOutCubic);
                break;
            case 7: // Slide Down (enter from top)
                panY += (1.0f - easeOutCubic) * 0.75f;
                opacity *= (0.2f + 0.8f * easeOutCubic);
                break;
            case 8: // Spin In
                rotationDeg += (1.0f - easeOutCubic) * 360.0f;
                scale *= (0.12f + 0.88f * easeOutCubic);
                opacity *= easeOutCubic;
                break;
            case 9: { // Pop Bounce
                float overshoot = 1.0f;
                if (progress < 0.6f) {
                    overshoot = (progress / 0.6f) * 1.35f;
                } else if (progress < 0.85f) {
                    overshoot = 1.35f - ((progress - 0.6f) / 0.25f) * 0.45f;
                } else {
                    overshoot = 0.90f + ((progress - 0.85f) / 0.15f) * 0.10f;
                }
                scale *= std::max(0.05f, overshoot);
                opacity *= std::clamp(progress * 1.5f, 0.0f, 1.0f);
                break;
            }
            default:
                break;
        }
    }

    // 2. OUT Animation (IDs 1..8 matching Kotlin LayerAnimationPresets.VISUAL_OUT)
    if (anim.outType > 0 && effOutDurUs > 0 && remainingUs < effOutDurUs) {
        const float progress = std::clamp(
            static_cast<float>(remainingUs) / static_cast<float>(effOutDurUs), 0.0f, 1.0f
        );
        const float inv = 1.0f - progress;
        const float easeInCubic = inv * inv * inv;
        switch (anim.outType) {
            case 1: // Fade Out
                opacity *= progress;
                break;
            case 2: // Zoom In (grow away)
                scale *= (1.0f + 1.25f * easeInCubic);
                opacity *= progress;
                break;
            case 3: // Zoom Out (shrink away)
                scale *= std::max(0.02f, progress * progress);
                opacity *= progress;
                break;
            case 4: // Slide Left
                panX -= easeInCubic * 0.75f;
                opacity *= progress;
                break;
            case 5: // Slide Right
                panX += easeInCubic * 0.75f;
                opacity *= progress;
                break;
            case 6: // Slide Up
                panY += easeInCubic * 0.75f;
                opacity *= progress;
                break;
            case 7: // Slide Down
                panY -= easeInCubic * 0.75f;
                opacity *= progress;
                break;
            case 8: // Spin Out
                rotationDeg -= easeInCubic * 360.0f;
                scale *= (0.12f + 0.88f * progress);
                opacity *= progress;
                break;
            default:
                break;
        }
    }

    // 3. LOOP Animation (IDs 1..6 matching Kotlin LayerAnimationPresets.VISUAL_LOOP)
    if (anim.loopType > 0) {
        const int64_t periodUs = std::clamp(anim.loopDurationUs, kMinLoopDurationUs, kMaxLoopDurationUs);
        const float cycleFrac = static_cast<float>(localUs % periodUs) / static_cast<float>(periodUs);
        const float loopPhase = cycleFrac * kTwoPi;
        const float sinVal = std::sin(loopPhase);
        const float cosVal = std::cos(loopPhase);
        switch (anim.loopType) {
            case 1: // Pulse
                scale *= (1.0f + 0.16f * sinVal);
                break;
            case 2: // Float
                panY += 0.06f * sinVal;
                break;
            case 3: // Pendulum
                rotationDeg += 16.0f * sinVal;
                break;
            case 4: // Spin
                rotationDeg += cycleFrac * 360.0f;
                break;
            case 5: { // Flash
                const float flash = 0.25f + 0.75f * (0.5f + 0.5f * cosVal);
                opacity *= flash;
                break;
            }
            case 6: { // Wiggle
                const float quickSin = std::sin(loopPhase * 3.0f);
                rotationDeg += 12.0f * quickSin;
                panX += 0.035f * cosVal;
                break;
            }
            default:
                break;
        }
    }

    out.scale = std::max(0.01f, scale);
    out.panX = panX;
    out.panY = panY;
    out.rotationDeg = rotationDeg;
    out.opacity = std::clamp(opacity, 0.0f, 1.0f);
    return out;
}

float NativeKeyframeEvaluator::evaluateFilterEffectIntensityMultiplier(
    const NativeAnimationSpec& anim,
    int64_t localUs,
    int64_t layerDurationUs
) noexcept {
    if (!anim.isActive()) return 1.0f;
    const int64_t safeDurUs = std::max<int64_t>(1, layerDurationUs);
    const int64_t clampedLocalUs = std::clamp<int64_t>(localUs, 0, safeDurUs);
    const int64_t remainingUs = std::max<int64_t>(0, safeDurUs - clampedLocalUs);
    const int64_t effInDurUs = resolveEffectiveInDurationUs(
        safeDurUs, anim.inType, anim.inDurationUs, anim.outType, anim.outDurationUs
    );
    const int64_t effOutDurUs = resolveEffectiveOutDurationUs(
        safeDurUs, anim.inType, anim.inDurationUs, anim.outType, anim.outDurationUs
    );

    float mult = 1.0f;
    if (anim.inType > 0 && effInDurUs > 0 && clampedLocalUs < effInDurUs) {
        const float p = std::clamp(static_cast<float>(clampedLocalUs) / static_cast<float>(effInDurUs), 0.0f, 1.0f);
        const float smooth = p * p * (3.0f - 2.0f * p);
        const float inv = 1.0f - p;
        switch (anim.inType) {
            case 1: mult *= p; break;
            case 2: mult *= smooth; break;
            case 3: mult *= (1.0f - inv * inv * inv); break;
            case 4: mult *= std::clamp(p * (0.65f + 0.35f * std::fabs(std::sin(p * 3.0f * kPi))), 0.0f, 1.0f); break;
            default: break;
        }
    }
    if (anim.outType > 0 && effOutDurUs > 0 && remainingUs < effOutDurUs) {
        const float p = std::clamp(static_cast<float>(remainingUs) / static_cast<float>(effOutDurUs), 0.0f, 1.0f);
        const float smooth = p * p * (3.0f - 2.0f * p);
        switch (anim.outType) {
            case 1: mult *= p; break;
            case 2: mult *= smooth; break;
            case 3: mult *= (p * p); break;
            case 4: mult *= std::clamp(p * (0.65f + 0.35f * std::fabs(std::sin(p * 3.0f * kPi))), 0.0f, 1.0f); break;
            default: break;
        }
    }
    if (anim.loopType > 0) {
        const int64_t periodUs = std::clamp(anim.loopDurationUs, kMinLoopDurationUs, kMaxLoopDurationUs);
        const float cycleFrac = static_cast<float>(clampedLocalUs % periodUs) / static_cast<float>(periodUs);
        const float phase = cycleFrac * kTwoPi;
        const float wave = 0.5f + 0.5f * std::sin(phase);
        switch (anim.loopType) {
            case 1: mult *= (0.45f + 0.55f * wave); break;
            case 2: mult *= (0.25f + 0.75f * (0.5f - 0.5f * std::cos(phase))); break;
            case 3: mult *= (std::sin(phase) >= 0.0f ? 1.0f : 0.2f); break;
            case 4: mult *= (0.35f + 0.65f * std::fabs(std::sin(phase))); break;
            default: break;
        }
    }
    return std::clamp(mult, 0.0f, 1.0f);
}

float NativeKeyframeEvaluator::evaluateAudioAnimationGain(
    const NativeAnimationSpec& anim,
    int64_t localUs,
    int64_t layerDurationUs
) noexcept {
    if (!anim.isActive()) return 1.0f;
    const int64_t safeDurUs = std::max<int64_t>(1, layerDurationUs);
    const int64_t clampedLocalUs = std::clamp<int64_t>(localUs, 0, safeDurUs);
    const int64_t remainingUs = std::max<int64_t>(0, safeDurUs - clampedLocalUs);
    const int64_t effInDurUs = resolveEffectiveInDurationUs(
        safeDurUs, anim.inType, anim.inDurationUs, anim.outType, anim.outDurationUs
    );
    const int64_t effOutDurUs = resolveEffectiveOutDurationUs(
        safeDurUs, anim.inType, anim.inDurationUs, anim.outType, anim.outDurationUs
    );

    float gain = 1.0f;
    if (anim.inType > 0 && effInDurUs > 0 && clampedLocalUs < effInDurUs) {
        const float p = std::clamp(
            static_cast<float>(clampedLocalUs) / static_cast<float>(effInDurUs), 0.0f, 1.0f
        );
        const float smooth = p * p * (3.0f - 2.0f * p);
        const float inv = 1.0f - p;
        switch (anim.inType) {
            case 1: // Linear Fade In
                gain *= p;
                break;
            case 2: // Smooth S-Curve Swell
                gain *= smooth;
                break;
            case 3: // Fast Rise
                gain *= (1.0f - inv * inv * inv);
                break;
            case 4: // Pulse Rise
                gain *= std::clamp(p * (0.6f + 0.4f * std::fabs(std::sin(p * 3.0f * kPi))), 0.0f, 1.0f);
                break;
            default:
                break;
        }
    }

    if (anim.outType > 0 && effOutDurUs > 0 && remainingUs < effOutDurUs) {
        const float p = std::clamp(
            static_cast<float>(remainingUs) / static_cast<float>(effOutDurUs), 0.0f, 1.0f
        );
        const float smooth = p * p * (3.0f - 2.0f * p);
        switch (anim.outType) {
            case 1: // Linear Fade Out
                gain *= p;
                break;
            case 2: // Smooth Tail
                gain *= smooth;
                break;
            case 3: // Quick Drop
                gain *= (p * p);
                break;
            case 4: // Pulse Fade
                gain *= std::clamp(p * (0.6f + 0.4f * std::fabs(std::sin(p * 3.0f * kPi))), 0.0f, 1.0f);
                break;
            default:
                break;
        }
    }

    if (anim.loopType > 0) {
        const int64_t periodUs = std::clamp(anim.loopDurationUs, kMinLoopDurationUs, kMaxLoopDurationUs);
        const float cycleFrac = static_cast<float>(clampedLocalUs % periodUs) / static_cast<float>(periodUs);
        const float phase = cycleFrac * kTwoPi;
        switch (anim.loopType) {
            case 1: // Pulse Beat
                gain *= (0.45f + 0.55f * (0.5f + 0.5f * std::cos(phase)));
                break;
            case 2: // Breathe Wave
                gain *= (0.35f + 0.65f * (0.5f - 0.5f * std::cos(phase)));
                break;
            case 3: // Tremolo
                gain *= (0.50f + 0.50f * (0.5f + 0.5f * std::sin(phase * 3.0f)));
                break;
            case 4: { // Heartbeat double-thump
                float beat = 0.45f;
                if (cycleFrac < 0.18f) {
                    beat = 0.5f + 0.5f * std::sin((cycleFrac / 0.18f) * kPi);
                } else if (cycleFrac >= 0.24f && cycleFrac <= 0.40f) {
                    beat = 0.45f + 0.45f * std::sin(((cycleFrac - 0.24f) / 0.16f) * kPi);
                }
                gain *= std::clamp(beat, 0.35f, 1.0f);
                break;
            }
            default:
                break;
        }
    }

    return std::clamp(gain, 0.0f, 1.0f);
}

void NativeKeyframeEvaluator::computeOverlayMvp(
    std::array<float, 16>& outMvp,
    const NativeEvaluatedTransform& transform,
    int32_t texWidth,
    int32_t texHeight,
    int32_t displayWidth,
    int32_t displayHeight
) noexcept {
    const float aScreen = (displayHeight > 0 && displayWidth > 0)
        ? (static_cast<float>(displayWidth) / static_cast<float>(displayHeight))
        : (9.0f / 16.0f);
    const float tw = (texWidth > 0) ? static_cast<float>(texWidth) : 1.0f;
    const float th = (texHeight > 0) ? static_cast<float>(texHeight) : 1.0f;
    const float cropW = std::clamp(transform.cropRight - transform.cropLeft, 0.01f, 1.0f);
    const float cropH = std::clamp(transform.cropBottom - transform.cropTop, 0.01f, 1.0f);
    const float aTex = std::clamp((tw * cropW) / (th * cropH), 0.01f, 100.0f);

    float hw = 0.6f;
    float hh = hw / aTex;
    if (hh * aScreen > 0.6f) {
        const float factor = 0.6f / (hh * aScreen);
        hw *= factor;
        hh *= factor;
    }

    const float scale = std::clamp(transform.scale, 0.01f, 10.0f);

    setIdentity4x4(outMvp);
    postTranslate4x4(outMvp, transform.panX * 2.0f, transform.panY * 2.0f);
    postScale4x4(outMvp, 1.0f, aScreen);
    if (std::fabs(transform.rotationDeg) > 1e-4f) {
        postRotateZ4x4(outMvp, -transform.rotationDeg);
    }
    if (transform.flipH || transform.flipV) {
        postScale4x4(outMvp, transform.flipH ? -1.0f : 1.0f, transform.flipV ? -1.0f : 1.0f);
    }
    postScale4x4(outMvp, hw * scale, hh * scale);
}

} // namespace flowcut
