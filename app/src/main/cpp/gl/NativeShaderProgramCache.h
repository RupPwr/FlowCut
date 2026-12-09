#pragma once

#include <GLES3/gl3.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <string>

namespace flowcut {

enum class ShaderProgramKey : size_t {
    NormalizeOes = 0,
    Normalize2D = 1,
    ClipComposite = 2,
    BlurDown2D = 3,
    BlurGauss1D = 4,
    BlurUp2D = 5,
    TransitionBlend = 6,
    GlobalEffectFilter = 7,
    OverlayComposite = 8,
    DisplayBlit = 9,
    OverlayGraphic2D = 10,
    OverlayVideoOes = 11,
    MosaicRegion = 12,
    Count = 13,
};

struct CachedShaderProgram {
    GLuint program = 0;
    bool attempted = false;
    bool valid = false;

    // Commonly used cached uniform locations (populated once upon link; zero runtime lookups)
    GLint uTex0 = -1;
    GLint uTex1 = -1;
    GLint uStMatrix = -1;
    GLint uFgNormMatrix = -1;
    GLint uBgNormMatrix = -1;
    GLint uBgMode = -1;
    GLint uBgParams = -1;
    GLint uBgTexValid = -1;
    GLint uAdjust0 = -1;
    GLint uAdjust1 = -1;
    GLint uAdjust2 = -1;
    GLint uTexelSize = -1;
    GLint uOpacity = -1;
    GLint uChromaEnabled = -1;
    GLint uChromaKeyColor = -1;
    GLint uChromaThreshold = -1;
    GLint uChromaShadow = -1;
    GLint uFlipV = -1;

    // Blur uniforms
    GLint uDir = -1;
    GLint uWeights = -1;
    GLint uOffsets = -1;
    GLint uTapCount = -1;

    // Transition uniforms
    GLint uType = -1;
    GLint uP = -1;

    // Global Effect & Filter uniforms
    GLint uFilterId = -1;
    GLint uFilterIntensity = -1;
    GLint uEffectId = -1;
    GLint uEffectIntensity = -1;
    GLint uTimeSec = -1;

    // Legacy Overlay (PiP) uniforms
    std::array<GLint, 4> uPipOesTex{{-1, -1, -1, -1}};
    std::array<GLint, 4> uPipSwTex{{-1, -1, -1, -1}};
    GLint uSlotIs2D = -1;
    GLint uPipStMatrix = -1;
    GLint uLayerRect = -1;
    GLint uLayerCrop = -1;
    GLint uLayerMeta = -1;
    GLint uLayerColor = -1;

    // Display blit uniforms
    GLint uFlipY = -1;
    GLint uRotationDeg = -1;

    // Phase 3B Overlay (Graphic 2D / Video OES) + Mask + Chroma + Mosaic uniforms
    GLint uOverlayMvp = -1;
    GLint uCropBounds = -1;
    GLint uMaskType = -1;
    GLint uMaskFeather = -1;
    GLint uMaskInvert = -1;
    GLint uPremultiplied = -1;
    GLint uUseClipAdjust = -1;
    GLint uMosaicStyle = -1;
    GLint uMosaicIntensity = -1;
    GLint uMosaicFeather = -1;
    GLint uUseBlurTex = -1;
};

/**
 * Lazy-compiling, cached OpenGL ES 3.00 es shader program registry with compile/link error log
 * diagnostics. Strictly invoked on `NativeRenderThread` (with GL context current).
 *
 * Ports FlowCut's exact Kotlin shader math 1-to-1 from `TransitionRenderer.kt` and
 * `GaussianBlurPipeline.kt` (all 12 color adjustments, 11 filter presets, 8 effect presets,
 * 9 transition types, 4 background modes / 6 gradients, and Dual-Kawase + 13-tap Gaussian blur).
 */
class NativeShaderProgramCache {
public:
    NativeShaderProgramCache() = default;
    ~NativeShaderProgramCache();

    NativeShaderProgramCache(const NativeShaderProgramCache&) = delete;
    NativeShaderProgramCache& operator=(const NativeShaderProgramCache&) = delete;

    /** Lazily compiles & links [key] on first use and caches all uniform locations. */
    const CachedShaderProgram* get(ShaderProgramKey key);

    /**
     * Compiles and validates all Phase 3A shader programs up-front for Layer 5 real-device
     * diagnostics. Returns true iff every shader compiled & linked cleanly.
     */
    bool compileAllForDiagnostics(std::string& outFailedNames);

    /** Deletes all compiled GL programs (must run with GL context current). */
    void releaseAll();

    [[nodiscard]] const std::string& lastErrorLog() const noexcept { return lastErrorLog_; }
    static const char* keyName(ShaderProgramKey key) noexcept;

private:
    bool compileProgram(ShaderProgramKey key, CachedShaderProgram& outProg);
    GLuint compileShaderStage(GLenum type, const char* src, const char* label);
    GLuint linkProgram(const char* vsSrc, const char* fsSrc, bool bindLegacyAttribs, const char* label);

    std::array<CachedShaderProgram, static_cast<size_t>(ShaderProgramKey::Count)> programs_{};
    std::string lastErrorLog_;
};

} // namespace flowcut
