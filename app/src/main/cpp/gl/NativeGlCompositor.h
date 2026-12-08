#pragma once

#include <GLES3/gl3.h>

#include <array>
#include <cstdint>
#include <mutex>

namespace flowcut {

/**
 * Per-slot normalized transform, crop, opacity, and visibility parameters.
 * Packed across JNI as 11 floats per slot (55 floats total for 5 slots).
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
 * Zero-GC single-pass OpenGL ES 3.0 multi-OES compositor.
 *
 * Pass 1: Binds up to 5 GL_TEXTURE_EXTERNAL_OES textures simultaneously (slot 0 = Main,
 *         slots 1..4 = PiPs), samples each with its own ASurfaceTexture 4x4 ST matrix, and
 *         composites into an internal RGBA8 preview FBO capped at 540p or 720p.
 * Pass 2: Draws the capped FBO color texture onto the default display framebuffer using a
 *         dedicated fullscreen 2D textured quad shader (avoiding glBlitFramebuffer format
 *         mismatches on Mali/PowerVR/Adreno GPUs).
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

    /** Thread-safe transform update from UI/Kotlin thread (copies into pre-allocated staging array). */
    void updateLayerTransforms(const float* packedTransforms, int32_t slotCount);

    /**
     * GL-thread zero-GC single-pass composite into the capped preview FBO followed by a
     * rock-solid fullscreen 2D textured quad draw to the default display framebuffer.
     */
    void onDrawFrame(
        const std::array<GLuint, kMaxSlots>& oesTexIds,
        const std::array<std::array<float, 16>, kMaxSlots>& stMatrices,
        uint32_t readyMask
    );

    void release();

    int32_t fboWidth() const noexcept { return fboWidth_; }
    int32_t fboHeight() const noexcept { return fboHeight_; }
    int32_t viewWidth() const noexcept { return viewWidth_; }
    int32_t viewHeight() const noexcept { return viewHeight_; }

    static void computeCappedFboSize(
        int32_t viewW,
        int32_t viewH,
        int32_t shortSideCapPx,
        int32_t& outW,
        int32_t& outH
    ) noexcept;

private:
    bool buildPrograms();
    void ensurePreviewFbo();
    void destroyPreviewFbo();
    void destroyProgramsAndGeometry();

    GLuint compositeProgram_ = 0;
    GLuint displayProgram_ = 0;
    GLuint vao_ = 0;
    GLuint vbo_ = 0;
    GLuint fbo_ = 0;
    GLuint fboColorTex_ = 0;

    int32_t viewWidth_ = 0;
    int32_t viewHeight_ = 0;
    int32_t shortSideCapPx_ = 720;
    int32_t fboWidth_ = 0;
    int32_t fboHeight_ = 0;

    // Cached uniform locations (resolved once at link time; zero lookups during onDrawFrame)
    std::array<GLint, kMaxSlots> uTexLoc_{{-1, -1, -1, -1, -1}};
    GLint uStMatrixLoc_ = -1;
    GLint uLayerRectLoc_ = -1;
    GLint uLayerCropLoc_ = -1;
    GLint uLayerMetaLoc_ = -1;
    GLint uDisplayTexLoc_ = -1;

    // Thread-safe staging for layer transforms
    std::mutex transformMutex_;
    std::array<NativeLayerTransform, kMaxSlots> stagedTransforms_{};

    // Pre-allocated GL-thread uniform upload buffers (zero heap allocations per frame)
    std::array<NativeLayerTransform, kMaxSlots> activeTransforms_{};
    std::array<float, kMaxSlots * 16> flatStMatrices_{};
    std::array<float, kMaxSlots * 4> flatRects_{};
    std::array<float, kMaxSlots * 4> flatCrops_{};
    std::array<float, kMaxSlots * 4> flatMeta_{};
};

} // namespace flowcut
