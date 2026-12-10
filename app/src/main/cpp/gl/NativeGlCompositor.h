#pragma once

#include <GLES3/gl3.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>

#include "core/NativeTimelineSnapshot.h"
#include "gl/NativeFboPool.h"
#include "gl/NativeImageTextureCache.h"
#include "gl/NativeOverlayTextureCache.h"
#include "gl/NativeShaderProgramCache.h"
#include "video/NativeVideoTypes.h"

namespace flowcut {

/**
 * Per-slot normalized transform, crop, opacity, and visibility parameters (legacy compatibility).
 * Packed across JNI as 11 floats per slot (55 floats total for 5 composited slots).
 */
struct NativeLayerTransform {
    float centerX = 0.5f;
    float centerY = 0.5f;
    float scaleX = 1.0f;
    float scaleY = 1.0f;
    float rotationRad = 0.0f;
    float cropL = 0.0f;
    float cropT = 0.0f;
    float cropR = 1.0f;
    float cropB = 1.0f;
    float opacity = 1.0f;
    float visible = 0.0f;
};

/**
 * Snapshot of a single surface slot's latched texture state on `NativeRenderThread`.
 */
struct NativeSlotFrameInput {
    GLuint oesTexId = 0;
    GLuint swTexId = 0;
    std::array<float, 16> stMatrix{};
    bool hasFrame = false;
    bool is2D = false;
};

/**
 * Unified input bundle for `NativeGlCompositor::renderFrame(...)` (target-agnostic across
 * real-time Preview `targetFbo = 0` and Phase 4 offline Export encoder FBOs).
 */
struct NativeFrameInputs {
    static constexpr int kTotalSlots = video_policy::kTotalSurfaceSlots; // 6
    std::array<NativeSlotFrameInput, kTotalSlots> slots{};
    int32_t fallbackMainSlot = video_policy::kMainSlotA;
    NativeImageTextureCache* imageCache = nullptr;
    NativeOverlayTextureCache* overlayCache = nullptr;
    bool reducedBlurTaps = false;
    int32_t previewShortSideCapOverridePx = 0; // >0 overrides shortSideCapPx_ for preview ONLY (targetFbo == 0)
    bool bypassPreviewScale = false;           // true during Phase 4 offline export (always full resolution & full blur quality)
    int32_t encodeRotationDegrees = 0;         // 0, 90, 180, 270 (landscape-only 4K portrait HW encoder rotation blit)
    std::function<int32_t(int32_t)> slotIndexForItemId;
    bool* outMainFrameRendered = nullptr;
    bool* outUsedDirectSinglePass = nullptr;
};

/**
 * Unified Multi-Pass OpenGL ES 3.0 Render Graph (`NativeFboPool` + `NativeShaderProgramCache`):
 *
 *  Pass 1: Source Normalize (OES `samplerExternalOES` or SW/Still/Freeze `sampler2D` + crop -> RGBA8 2D FBO)
 *  Pass 2: Optional Dual-Kawase + 13-tap Separable Gaussian Background Blur Pyramid (`bgMode == 2`)
 *  Pass 3: Clip Composite (Background Black/Solid/Blur/6 Gradients + Fg Transform + 12 Color Adjusts + Chroma Key)
 *  Pass 4: Main-Track GLSL Transition Blend (`uType 0..8` with quadratic ease-in-out) blending FBO_A & FBO_B
 *  Pass 5: Global Visual Effect (`effectId 0..8`) & Filter (`filterId 0..11`) Pass (per-clip + overlay lanes)
 *  Pass 6: PiP Video Overlay Composite (up to 4 simultaneous OES/SW 2D PiP layers)
 *  Pass 7: Target-agnostic final blit to `targetFbo` (`0` = Preview Window, or Export Encoder FBO)
 */
class NativeGlCompositor {
public:
    static constexpr int kMaxSlots = 5;
    static constexpr int kFloatsPerTransform = 11;

    NativeGlCompositor();
    ~NativeGlCompositor();

    NativeGlCompositor(const NativeGlCompositor&) = delete;
    NativeGlCompositor& operator=(const NativeGlCompositor&) = delete;

    bool onSurfaceCreated(int32_t shortSideCapPx);
    void onSurfaceChanged(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx);

    /** Thread-safe legacy transform update from UI/Kotlin thread. */
    void updateLayerTransforms(const float* packedTransforms, int32_t slotCount);

    /**
     * Unified target-agnostic multi-pass render entry point.
     * Renders [snapshot] at [timelineUs] into [targetFbo] at `(targetWidth, targetHeight)`:
     *  - Preview calls with `targetFbo = 0`, `(viewWidth(), viewHeight())` (internally capped to 540p/720p).
     *  - Phase 4 Export calls with `targetFbo = encoderFbo`, `(exportWidth, exportHeight)` at full resolution.
     */
    bool renderFrame(
        const NativeTimelineSnapshot& snapshot,
        int64_t timelineUs,
        GLuint targetFbo,
        int32_t targetWidth,
        int32_t targetHeight,
        const NativeFrameInputs& inputs
    );

    /**
     * Legacy fallback draw entry point used before the first `NativeTimelineSnapshot` arrives
     * (or by legacy unit tests / smoke checks).
     */
    void onDrawFrame(
        const std::array<GLuint, kMaxSlots>& oesTexIds,
        const std::array<GLuint, kMaxSlots>& swTexIds,
        const std::array<std::array<float, 16>, kMaxSlots>& stMatrices,
        uint32_t readyMask,
        uint32_t sw2dMask
    );

    /**
     * Runs Phase 3A Layer-5 diagnostics on the current GL context: compiles all 10 GLES 3.00 es
     * shader programs, verifies FBO pool reuse (zero reallocations), and executes a synthetic
     * multi-pass frame with 0 GL errors.
     */
    bool runPhase3ADiagnostics(std::string& outSummary);

    /** Sets tier-scaled FBO pool cap (LOW: 10, MID: 14, HIGH: 18). GL thread only. */
    void setMaxFboPoolEntries(size_t maxEntries);

    /** Evicts idle pooled FBOs under OS memory pressure (0=SOFT, 1=AGGRESSIVE, 2=EMERGENCY). GL thread only. */
    void trimMemoryOnGlThread(int32_t level);

    void release();

    [[nodiscard]] int32_t fboWidth() const noexcept { return fboWidth_; }
    [[nodiscard]] int32_t fboHeight() const noexcept { return fboHeight_; }
    [[nodiscard]] int32_t renderWidthAtomic() const noexcept {
        return atomicFboWidth_.load(std::memory_order_acquire);
    }
    [[nodiscard]] int32_t renderHeightAtomic() const noexcept {
        return atomicFboHeight_.load(std::memory_order_acquire);
    }
    [[nodiscard]] int32_t viewWidth() const noexcept { return viewWidth_; }
    [[nodiscard]] int32_t viewHeight() const noexcept { return viewHeight_; }

    static void computeCappedFboSize(
        int32_t viewW,
        int32_t viewH,
        int32_t shortSideCapPx,
        int32_t& outW,
        int32_t& outH
    ) noexcept;

    /** Quadratic ease-in-out matching `ProgramTimeline.ease` 1-to-1. */
    static float easeTransitionProgress(float linearP) noexcept;

private:
    struct ClipRenderOutput {
        NativeFboTarget fbo;
        bool hasRealFrame = false;
    };

    void drawFullscreenQuad() const noexcept;
    void destroyGeometry();

    ClipRenderOutput renderSingleClip(
        const NativeVideoItem& clip,
        int32_t clipIndexInMain,
        int64_t timelineUs,
        int32_t workW,
        int32_t workH,
        float canvasAspect,
        const NativeFrameInputs& inputs,
        bool reducedBlurTaps = false
    );

    static bool canUseDirectSinglePass(
        const NativeTimelineSnapshot& snapshot,
        const NativeVideoItem& activeClip,
        int64_t timelineUs,
        GLuint targetFbo
    ) noexcept;

    bool tryRenderDirectSinglePass(
        const NativeVideoItem& clip,
        int32_t clipIndexInMain,
        int64_t timelineUs,
        GLuint targetFbo,
        int32_t targetWidth,
        int32_t targetHeight,
        float canvasAspect,
        int32_t encodeRotationDeg,
        const NativeFrameInputs& inputs,
        bool& outHasRealFrame
    );

    NativeFboTarget renderBlurPyramid(
        GLuint srcTex2D,
        int32_t srcW,
        int32_t srcH,
        float blurLevel,
        bool reducedTaps = false
    );

    NativeFboTarget renderTransitionPass(
        GLuint texA,
        GLuint texB,
        int32_t typeGlId,
        float easedP,
        int32_t workW,
        int32_t workH
    );

    NativeFboTarget renderGlobalEffectFilterPass(
        GLuint srcTex,
        int32_t filterId,
        float filterIntensity,
        int32_t effectId,
        float effectIntensity,
        float timeSec,
        int32_t workW,
        int32_t workH
    );

    NativeFboTarget renderUnifiedOverlaysPass(
        NativeFboTarget& sceneFbo,
        const NativeTimelineSnapshot& snapshot,
        int64_t timelineUs,
        const NativeFrameInputs& inputs,
        int32_t workW,
        int32_t workH,
        bool reducedBlurTaps
    );

    void blitToTarget(
        GLuint srcTex,
        GLuint targetFbo,
        int32_t targetW,
        int32_t targetH,
        bool flipY,
        int32_t rotationDeg = 0
    );

    NativeFboPool fboPool_;
    NativeShaderProgramCache shaderCache_;

    GLuint vao_ = 0;
    GLuint vbo_ = 0;

    int32_t viewWidth_ = 0;
    int32_t viewHeight_ = 0;
    int32_t shortSideCapPx_ = 720;
    int32_t fboWidth_ = 0;
    int32_t fboHeight_ = 0;
    std::atomic<int32_t> atomicFboWidth_{0};
    std::atomic<int32_t> atomicFboHeight_{0};

    // Thread-safe staging for legacy transform path
    std::mutex transformMutex_;
    std::array<NativeLayerTransform, kMaxSlots> stagedTransforms_{};
    std::array<NativeLayerTransform, kMaxSlots> activeTransforms_{};
};

} // namespace flowcut
