#include "gl/NativeGlCompositor.h"

#include <GLES2/gl2ext.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <sstream>

namespace flowcut {
namespace {

constexpr const char* kDiagTag = "FlowCutNativeDiag";
constexpr float kPi = 3.14159265358979323846f;

// Fullscreen triangle strip with standard GL bottom-up UV: (0,0)=bottom-left, (1,1)=top-right
constexpr float kFullscreenQuadBottomUp[16] = {
    -1.0f, -1.0f, 0.0f, 0.0f,
     1.0f, -1.0f, 1.0f, 0.0f,
    -1.0f,  1.0f, 0.0f, 1.0f,
     1.0f,  1.0f, 1.0f, 1.0f,
};

int32_t alignEven(int32_t v) noexcept {
    return std::max<int32_t>(2, (v + 1) & ~1);
}

void setIdentity4x4(float* m) noexcept {
    std::memset(m, 0, 16 * sizeof(float));
    m[0] = 1.0f;
    m[5] = 1.0f;
    m[10] = 1.0f;
    m[15] = 1.0f;
}

// Column-major 4x4 matrix multiply: out = a * b (identical to android.opengl.Matrix.multiplyMM)
void multiply4x4(float* out, const float* a, const float* b) noexcept {
    float r[16];
    for (int col = 0; col < 4; ++col) {
        for (int row = 0; row < 4; ++row) {
            r[col * 4 + row] =
                a[0 * 4 + row] * b[col * 4 + 0] +
                a[1 * 4 + row] * b[col * 4 + 1] +
                a[2 * 4 + row] * b[col * 4 + 2] +
                a[3 * 4 + row] * b[col * 4 + 3];
        }
    }
    std::memcpy(out, r, sizeof(r));
}

void translate4x4(float* m, float x, float y, float z) noexcept {
    for (int i = 0; i < 4; ++i) {
        m[12 + i] += m[0 + i] * x + m[4 + i] * y + m[8 + i] * z;
    }
}

void scale4x4(float* m, float sx, float sy, float sz) noexcept {
    for (int i = 0; i < 4; ++i) {
        m[0 + i] *= sx;
        m[4 + i] *= sy;
        m[8 + i] *= sz;
    }
}

void rotateZ4x4(float* m, float angleDeg) noexcept {
    const float rad = angleDeg * (kPi / 180.0f);
    const float c = std::cos(rad);
    const float s = std::sin(rad);
    float rot[16];
    setIdentity4x4(rot);
    rot[0] = c;  rot[4] = -s;
    rot[1] = s;  rot[5] = c;
    multiply4x4(m, m, rot);
}

bool shouldSnapCoverMicroMismatch(float videoAspect, float canvasAspect, float rotationDeg) noexcept {
    const float normRot = std::fmod(std::fmod(rotationDeg, 360.0f) + 360.0f, 360.0f);
    const float nearestCardinal = std::fmod(std::round(normRot / 90.0f) * 90.0f, 360.0f);
    if (std::fabs(normRot - nearestCardinal) > 0.05f) return false;
    const float effAspect = (std::fabs(nearestCardinal - 90.0f) < 1.0f ||
                             std::fabs(nearestCardinal - 270.0f) < 1.0f)
        ? (1.0f / std::max(0.01f, videoAspect))
        : videoAspect;
    const float ratio = std::max(effAspect, canvasAspect) / std::max(0.0001f, std::min(effAspect, canvasAspect));
    return ratio <= 1.025f;
}

float computeEffectiveVideoAspect(const NativeVideoItem& clip) noexcept {
    const float rawW = (clip.displayWidth > 0) ? static_cast<float>(clip.displayWidth) : 1080.0f;
    const float rawH = (clip.displayHeight > 0) ? static_cast<float>(clip.displayHeight) : 1920.0f;
    float cropW = 1.0f;
    float cropH = 1.0f;

    if (clip.transform.customCropEnabled) {
        const float l = std::clamp(clip.transform.cropL, 0.0f, 0.9f);
        const float t = std::clamp(clip.transform.cropT, 0.0f, 0.9f);
        const float r = std::clamp(clip.transform.cropR, l + 0.1f, 1.0f);
        const float b = std::clamp(clip.transform.cropB, t + 0.1f, 1.0f);
        cropW = std::clamp(r - l, 0.05f, 1.0f);
        cropH = std::clamp(b - t, 0.05f, 1.0f);
    } else if (clip.transform.targetCropAspect > 0.01f) {
        const float srcAspect = std::clamp(rawW / rawH, 0.01f, 100.0f);
        const float targetAspect = clip.transform.targetCropAspect;
        if (srcAspect > targetAspect) {
            cropW = std::clamp(targetAspect / srcAspect, 0.05f, 1.0f);
            cropH = 1.0f;
        } else {
            cropW = 1.0f;
            cropH = std::clamp(srcAspect / targetAspect, 0.05f, 1.0f);
        }
    }
    return std::clamp((rawW * cropW) / std::max(0.0001f, rawH * cropH), 0.01f, 100.0f);
}

// Exact 1-to-1 port of PreviewRenderer.applyClipCropToTexMatrix
void composeCropOntoStMatrix(
    const float* rawStMat,
    float* outMat,
    const NativeVideoItem& clip
) noexcept {
    if (clip.transform.customCropEnabled) {
        const float l = std::clamp(clip.transform.cropL, 0.0f, 0.9f);
        const float t = std::clamp(clip.transform.cropT, 0.0f, 0.9f);
        const float r = std::clamp(clip.transform.cropR, l + 0.1f, 1.0f);
        const float b = std::clamp(clip.transform.cropB, t + 0.1f, 1.0f);
        const float cw = std::clamp(r - l, 0.05f, 1.0f);
        const float ch = std::clamp(b - t, 0.05f, 1.0f);
        if (std::fabs(cw - 1.0f) < 0.0001f && std::fabs(ch - 1.0f) < 0.0001f) {
            std::memcpy(outMat, rawStMat, 16 * sizeof(float));
            return;
        }
        float cropMat[16];
        setIdentity4x4(cropMat);
        cropMat[0] = cw;
        cropMat[5] = ch;
        cropMat[12] = l;
        cropMat[13] = 1.0f - b; // GL bottom-up UV vs top-down cropTop/cropBottom
        multiply4x4(outMat, rawStMat, cropMat);
        return;
    }

    if (clip.transform.targetCropAspect > 0.01f) {
        const float rawW = (clip.displayWidth > 0) ? static_cast<float>(clip.displayWidth) : 1080.0f;
        const float rawH = (clip.displayHeight > 0) ? static_cast<float>(clip.displayHeight) : 1920.0f;
        const float srcAspect = std::clamp(rawW / rawH, 0.01f, 100.0f);
        const float targetAspect = clip.transform.targetCropAspect;
        float cw = 1.0f;
        float ch = 1.0f;
        if (srcAspect > targetAspect) {
            cw = std::clamp(targetAspect / srcAspect, 0.05f, 1.0f);
        } else {
            ch = std::clamp(srcAspect / targetAspect, 0.05f, 1.0f);
        }
        if (std::fabs(cw - 1.0f) < 0.0001f && std::fabs(ch - 1.0f) < 0.0001f) {
            std::memcpy(outMat, rawStMat, 16 * sizeof(float));
            return;
        }
        float cropMat[16];
        setIdentity4x4(cropMat);
        cropMat[0] = cw;
        cropMat[5] = ch;
        cropMat[12] = 0.5f * (1.0f - cw);
        cropMat[13] = 0.5f * (1.0f - ch);
        multiply4x4(outMat, rawStMat, cropMat);
        return;
    }

    std::memcpy(outMat, rawStMat, 16 * sizeof(float));
}

// Exact 1-to-1 port of PreviewRenderer.computeFgNormMatrix (accepting evaluated keyframes + clip animation)
void computeFgNormMatrix(
    float* outMat,
    const NativeVideoItem& clip,
    const NativeEvaluatedTransform& evalTf,
    float canvasAspect
) noexcept {
    setIdentity4x4(outMat);
    const float aScreen = (canvasAspect > 0.01f) ? canvasAspect : (9.0f / 16.0f);
    const float videoAspect = computeEffectiveVideoAspect(clip);
    const float rotDeg = evalTf.rotationDeg;

    const float rad = rotDeg * (kPi / 180.0f);
    const float c = std::fabs(std::cos(rad));
    const float s = std::fabs(std::sin(rad));

    const float maxBaseW = (0.5f * aScreen) / std::max(0.0001f, videoAspect * c + s);
    const float maxBaseH = 0.5f / std::max(0.0001f, videoAspect * s + c);
    const bool snapCover = shouldSnapCoverMicroMismatch(videoAspect, aScreen, rotDeg);
    const float baseSize = snapCover ? std::max(maxBaseW, maxBaseH) : std::min(maxBaseW, maxBaseH);

    const float wv = baseSize * videoAspect;
    const float hv = baseSize;
    const float scaleVidX = 0.5f / std::max(0.0001f, wv);
    const float scaleVidY = 0.5f / std::max(0.0001f, hv);

    translate4x4(outMat, 0.5f, 0.5f, 0.0f);
    scale4x4(outMat, scaleVidX, scaleVidY, 1.0f);
    const float userScale = std::clamp(evalTf.scale, 0.01f, 10.0f);
    const float sInv = 1.0f / userScale;
    scale4x4(outMat, sInv, sInv, 1.0f);
    if (std::fabs(rotDeg) > 0.001f) {
        rotateZ4x4(outMat, rotDeg);
    }
    if (evalTf.flipH) {
        scale4x4(outMat, -1.0f, 1.0f, 1.0f);
    }
    scale4x4(outMat, aScreen, 1.0f, 1.0f);
    translate4x4(outMat, -0.5f - evalTf.panX, -0.5f - evalTf.panY, 0.0f);
}

// Exact 1-to-1 port of PreviewRenderer.computeBgNormMatrix
void computeBgNormMatrix(float* outMat, const NativeVideoItem& clip, float canvasAspect) noexcept {
    setIdentity4x4(outMat);
    const float aScreen = (canvasAspect > 0.01f) ? canvasAspect : (9.0f / 16.0f);
    const int rot = (((static_cast<int>(std::llround(clip.transform.rotationDeg / 90.0f)) * 90) % 360) + 360) % 360;
    const float rawW = (clip.displayWidth > 0) ? static_cast<float>(clip.displayWidth) : 1080.0f;
    const float rawH = (clip.displayHeight > 0) ? static_cast<float>(clip.displayHeight) : 1920.0f;
    const float videoAspect = std::clamp(rawW / rawH, 0.01f, 100.0f);

    const float rad = static_cast<float>(rot) * (kPi / 180.0f);
    const float c = std::fabs(std::cos(rad));
    const float s = std::fabs(std::sin(rad));

    const float minBaseW = (0.5f * aScreen) / std::max(0.0001f, videoAspect * c + s);
    const float minBaseH = 0.5f / std::max(0.0001f, videoAspect * s + c);
    const float bgBaseSize = std::max(minBaseW, minBaseH);

    const float scaleBgX = 0.5f / std::max(0.0001f, bgBaseSize * videoAspect);
    const float scaleBgY = 0.5f / std::max(0.0001f, bgBaseSize);

    translate4x4(outMat, 0.5f, 0.5f, 0.0f);
    scale4x4(outMat, scaleBgX, scaleBgY, 1.0f);
    if (rot != 0) {
        rotateZ4x4(outMat, static_cast<float>(rot));
    }
    if (clip.transform.isFlippedH) {
        scale4x4(outMat, -1.0f, 1.0f, 1.0f);
    }
    scale4x4(outMat, aScreen, 1.0f, 1.0f);
    translate4x4(outMat, -0.5f, -0.5f, 0.0f);
}

// Linear-sampled separable Gaussian kernel:
// - Full quality (export + MID/HIGH preview): radius=6 -> 13-tap kernel (up to 4 linear fetches)
// - Reduced LOW-tier preview (`reducedTaps == true`): radius=2 -> 5-tap kernel (<= 5 taps, 2 linear fetches)
void buildGaussianTaps(
    float sigma,
    bool reducedTaps,
    float* outWeights,
    float* outOffsets,
    int32_t& outTapCount
) noexcept {
    constexpr int kMaxRadius = 6;
    const int radius = reducedTaps ? 2 : kMaxRadius;
    const float safeSigma = std::max(0.25f, sigma);
    const float invTwoSigma2 = 1.0f / (2.0f * safeSigma * safeSigma);

    float discrete[kMaxRadius + 1] = {};
    float sum = 1.0f;
    discrete[0] = 1.0f;
    for (int i = 1; i <= radius; ++i) {
        discrete[i] = std::exp(-static_cast<float>(i * i) * invTwoSigma2);
        sum += 2.0f * discrete[i];
    }
    for (int i = 0; i <= radius; ++i) {
        discrete[i] /= sum;
    }

    outWeights[0] = discrete[0];
    outOffsets[0] = 0.0f;
    int taps = 1;
    for (int i = 1; i <= radius; i += 2) {
        const float w0 = discrete[i];
        const float w1 = (i + 1 <= radius) ? discrete[i + 1] : 0.0f;
        const float wCombined = w0 + w1;
        if (wCombined > 1e-5f) {
            outWeights[taps] = wCombined;
            outOffsets[taps] = (w0 * static_cast<float>(i) + w1 * static_cast<float>(i + 1)) / wCombined;
            ++taps;
        }
    }
    outTapCount = taps;
}

float resolveEffectiveTransitionProgress(float linearP, bool latchedA, bool latchedB) noexcept {
    const float p = std::clamp(linearP, 0.0f, 1.0f);
    if (latchedA && latchedB) return p;
    if (latchedA && !latchedB) return 0.0f;
    if (!latchedA && latchedB) return 1.0f;
    return p;
}

} // namespace

NativeGlCompositor::NativeGlCompositor() {
    stagedTransforms_[0].visible = 1.0f;
    stagedTransforms_[0].opacity = 1.0f;
}

NativeGlCompositor::~NativeGlCompositor() {
    release();
}

float NativeGlCompositor::easeTransitionProgress(float linearP) noexcept {
    const float p = std::clamp(linearP, 0.0f, 1.0f);
    if (p < 0.5f) {
        return 2.0f * p * p;
    }
    const float f = -2.0f * p + 2.0f;
    return 1.0f - (f * f) * 0.5f;
}

void NativeGlCompositor::computeCappedFboSize(
    int32_t viewW,
    int32_t viewH,
    int32_t shortSideCapPx,
    int32_t& outW,
    int32_t& outH
) noexcept {
    const int32_t safeW = std::max<int32_t>(2, viewW);
    const int32_t safeH = std::max<int32_t>(2, viewH);
    const int32_t cap = std::clamp<int32_t>(shortSideCapPx, 240, 1080);

    const int32_t shortSide = std::min(safeW, safeH);
    if (shortSide <= cap) {
        outW = alignEven(safeW);
        outH = alignEven(safeH);
        return;
    }

    const double scale = static_cast<double>(cap) / static_cast<double>(shortSide);
    outW = alignEven(static_cast<int32_t>(std::llround(static_cast<double>(safeW) * scale)));
    outH = alignEven(static_cast<int32_t>(std::llround(static_cast<double>(safeH) * scale)));
}

bool NativeGlCompositor::onSurfaceCreated(int32_t shortSideCapPx) {
    release();
    shortSideCapPx_ = std::clamp<int32_t>(shortSideCapPx, 240, 1080);

    // Eagerly compile only the lightweight core blit & normalize shaders; heavy effects/transitions compile lazily.
    const bool coreOk =
        (shaderCache_.get(ShaderProgramKey::DisplayBlit) != nullptr) &&
        (shaderCache_.get(ShaderProgramKey::Normalize2D) != nullptr) &&
        (shaderCache_.get(ShaderProgramKey::NormalizeOes) != nullptr);
    if (!coreOk) {
        __android_log_print(
            ANDROID_LOG_ERROR, kDiagTag,
            "NativeGlCompositor core shader init failed: %s",
            shaderCache_.lastErrorLog().c_str()
        );
        return false;
    }

    glGenVertexArrays(1, &vao_);
    glGenBuffers(1, &vbo_);
    glBindVertexArray(vao_);
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kFullscreenQuadBottomUp), kFullscreenQuadBottomUp, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<const void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<const void*>(2 * sizeof(float)));
    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    return true;
}

void NativeGlCompositor::onSurfaceChanged(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx) {
    viewWidth_ = std::max<int32_t>(2, viewWidth);
    viewHeight_ = std::max<int32_t>(2, viewHeight);
    if (shortSideCapPx > 0) {
        shortSideCapPx_ = std::clamp<int32_t>(shortSideCapPx, 240, 1080);
    }
    computeCappedFboSize(viewWidth_, viewHeight_, shortSideCapPx_, fboWidth_, fboHeight_);
    atomicFboWidth_.store(fboWidth_, std::memory_order_release);
    atomicFboHeight_.store(fboHeight_, std::memory_order_release);
    __android_log_print(
        ANDROID_LOG_INFO, kDiagTag,
        "GL resize: displaySize=%dx%d fboSize=%dx%d cap=%d",
        viewWidth_, viewHeight_, fboWidth_, fboHeight_, shortSideCapPx_
    );
}

void NativeGlCompositor::updateLayerTransforms(const float* packedTransforms, int32_t slotCount) {
    if (packedTransforms == nullptr || slotCount <= 0) return;
    const int32_t count = std::min<int32_t>(slotCount, kMaxSlots);

    std::lock_guard<std::mutex> lock(transformMutex_);
    for (int32_t i = 0; i < kMaxSlots; ++i) {
        if (i < count) {
            const float* p = packedTransforms + (i * kFloatsPerTransform);
            NativeLayerTransform& t = stagedTransforms_[i];
            t.centerX = p[0];
            t.centerY = p[1];
            t.scaleX = p[2];
            t.scaleY = p[3];
            t.rotationRad = p[4];
            t.cropL = p[5];
            t.cropT = p[6];
            t.cropR = p[7];
            t.cropB = p[8];
            t.opacity = p[9];
            t.visible = p[10];
        } else {
            stagedTransforms_[i].visible = 0.0f;
        }
    }
}

void NativeGlCompositor::drawFullscreenQuad() const noexcept {
    glBindVertexArray(vao_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

NativeFboTarget NativeGlCompositor::renderBlurPyramid(
    GLuint srcTex2D,
    int32_t srcW,
    int32_t srcH,
    float blurLevel,
    bool reducedTaps
) {
    const auto* progDown = shaderCache_.get(ShaderProgramKey::BlurDown2D);
    const auto* progGauss = shaderCache_.get(ShaderProgramKey::BlurGauss1D);
    const auto* progUp = shaderCache_.get(ShaderProgramKey::BlurUp2D);
    if (!progDown || !progGauss || !progUp || srcTex2D == 0u) {
        return NativeFboTarget{};
    }

    const float b = std::clamp(blurLevel, 0.01f, 1.0f);
    // Exact GaussianBlurMath scaling: L1 max dimension = 384px (256px on LOW tier preview), L2 = L1/2, L3 = L2/2
    const int32_t baseDim = reducedTaps ? 256 : 384;
    const float srcAspect = static_cast<float>(std::max(1, srcW)) / static_cast<float>(std::max(1, srcH));
    int32_t l1W = baseDim;
    int32_t l1H = baseDim;
    if (srcAspect >= 1.0f) {
        l1W = baseDim;
        l1H = alignEven(std::max<int32_t>(16, static_cast<int32_t>(std::llround(static_cast<float>(baseDim) / srcAspect))));
    } else {
        l1H = baseDim;
        l1W = alignEven(std::max<int32_t>(16, static_cast<int32_t>(std::llround(static_cast<float>(baseDim) * srcAspect))));
    }
    const int32_t l2W = alignEven(std::max<int32_t>(16, l1W / 2));
    const int32_t l2H = alignEven(std::max<int32_t>(16, l1H / 2));
    const int32_t l3W = alignEven(std::max<int32_t>(16, l2W / 2));
    const int32_t l3H = alignEven(std::max<int32_t>(16, l2H / 2));

    const float targetSigma = 0.5f + 21.5f * std::pow(b, 1.35f);
    int32_t activeLevels = (targetSigma <= 3.0f) ? 1 : ((targetSigma <= 8.0f) ? 2 : 3);
    if (reducedTaps) {
        activeLevels = std::min<int32_t>(activeLevels, 2);
    }
    const float levelScale = (activeLevels == 1) ? 1.0f : ((activeLevels == 2) ? 2.0f : 4.0f);
    const float localSigma = std::clamp(targetSigma / levelScale, 0.6f, 4.0f);

    // Downsample src -> L1 -> (L2 -> L3)
    NativeFboTarget l1 = fboPool_.acquire(l1W, l1H);
    if (!l1.valid()) return NativeFboTarget{};

    auto runDown = [&](GLuint inTex, int32_t inW, int32_t inH, const NativeFboTarget& dst) {
        glBindFramebuffer(GL_FRAMEBUFFER, dst.fbo);
        glViewport(0, 0, dst.width, dst.height);
        glUseProgram(progDown->program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, inTex);
        if (progDown->uTexelSize >= 0) {
            glUniform2f(progDown->uTexelSize, 1.0f / static_cast<float>(std::max(1, inW)), 1.0f / static_cast<float>(std::max(1, inH)));
        }
        drawFullscreenQuad();
    };

    runDown(srcTex2D, srcW, srcH, l1);
    NativeFboTarget current = l1;

    if (activeLevels >= 2) {
        NativeFboTarget l2 = fboPool_.acquire(l2W, l2H);
        if (l2.valid()) {
            runDown(current.tex, current.width, current.height, l2);
            fboPool_.release(current);
            current = l2;
        }
    }
    if (activeLevels >= 3) {
        NativeFboTarget l3 = fboPool_.acquire(l3W, l3H);
        if (l3.valid()) {
            runDown(current.tex, current.width, current.height, l3);
            fboPool_.release(current);
            current = l3;
        }
    }

    // Separable Gaussian H + V at coarsest pyramid level (<= 5 taps on LOW-tier preview, full 13-tap on MID/HIGH & export)
    float weights[7] = {};
    float offsets[7] = {};
    int32_t tapCount = 1;
    buildGaussianTaps(localSigma, reducedTaps, weights, offsets, tapCount);

    NativeFboTarget tempH = fboPool_.acquire(current.width, current.height);
    if (tempH.valid()) {
        glBindFramebuffer(GL_FRAMEBUFFER, tempH.fbo);
        glViewport(0, 0, tempH.width, tempH.height);
        glUseProgram(progGauss->program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, current.tex);
        if (progGauss->uDir >= 0) glUniform2f(progGauss->uDir, 1.0f / static_cast<float>(current.width), 0.0f);
        if (progGauss->uWeights >= 0) glUniform1fv(progGauss->uWeights, 7, weights);
        if (progGauss->uOffsets >= 0) glUniform1fv(progGauss->uOffsets, 7, offsets);
        if (progGauss->uTapCount >= 0) glUniform1i(progGauss->uTapCount, tapCount);
        drawFullscreenQuad();

        // Vertical pass back into current
        glBindFramebuffer(GL_FRAMEBUFFER, current.fbo);
        glViewport(0, 0, current.width, current.height);
        glBindTexture(GL_TEXTURE_2D, tempH.tex);
        if (progGauss->uDir >= 0) glUniform2f(progGauss->uDir, 0.0f, 1.0f / static_cast<float>(current.height));
        drawFullscreenQuad();

        fboPool_.release(tempH);
    }

    // Tent upsample back to L1 for silky-smooth backdrop sampling
    auto runUp = [&](NativeFboTarget& src, int32_t dstW, int32_t dstH) {
        NativeFboTarget up = fboPool_.acquire(dstW, dstH);
        if (!up.valid()) return;
        glBindFramebuffer(GL_FRAMEBUFFER, up.fbo);
        glViewport(0, 0, up.width, up.height);
        glUseProgram(progUp->program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, src.tex);
        if (progUp->uTexelSize >= 0) {
            glUniform2f(progUp->uTexelSize, 1.0f / static_cast<float>(src.width), 1.0f / static_cast<float>(src.height));
        }
        drawFullscreenQuad();
        fboPool_.release(src);
        src = up;
    };

    if (activeLevels >= 3) runUp(current, l2W, l2H);
    if (activeLevels >= 2) runUp(current, l1W, l1H);

    return current;
}

NativeGlCompositor::ClipRenderOutput NativeGlCompositor::renderSingleClip(
    const NativeVideoItem& clip,
    int32_t clipIndexInMain,
    int64_t timelineUs,
    int32_t workW,
    int32_t workH,
    float canvasAspect,
    const NativeFrameInputs& inputs,
    bool reducedBlurTaps
) {
    ClipRenderOutput out;
    const auto* progComp = shaderCache_.get(ShaderProgramKey::ClipComposite);
    if (!progComp) return out;

    GLuint srcTex2D = 0u;
    int32_t srcW = workW;
    int32_t srcH = workH;
    NativeFboTarget ownedNormFbo;
    bool hasRealFrame = false;

    // 1) Resolve source texture (Static Image / Freeze-Frame Cache OR Live Video Slot)
    if (clip.usesStaticTextureCache() && inputs.imageCache != nullptr) {
        const bool isFreeze = clip.isFreezeFrame();
        const int64_t freezeUs = clip.timeMap.sourceStartUs();
        const std::string cacheKey = NativeImageTextureCache::makeCacheKey(
            clip.mediaUri, clip.isStill, isFreeze, freezeUs
        );
        const NativeCachedImageTexture cached = inputs.imageCache->resolveOrRequestOnGlThread(
            cacheKey, clip.mediaUri, clip.isStill, isFreeze, freezeUs, clip.rotation
        );
        if (cached.valid()) {
            hasRealFrame = true;
            const bool needsCrop = clip.transform.customCropEnabled || clip.transform.targetCropAspect > 0.01f;
            if (!needsCrop) {
                // Direct zero-copy sample of bottom-up cached GL_TEXTURE_2D!
                srcTex2D = cached.texId;
                srcW = cached.width;
                srcH = cached.height;
            } else {
                const auto* progNorm2D = shaderCache_.get(ShaderProgramKey::Normalize2D);
                if (progNorm2D) {
                    ownedNormFbo = fboPool_.acquire(workW, workH);
                    if (ownedNormFbo.valid()) {
                        float ident[16];
                        float croppedMat[16];
                        setIdentity4x4(ident);
                        composeCropOntoStMatrix(ident, croppedMat, clip);
                        glBindFramebuffer(GL_FRAMEBUFFER, ownedNormFbo.fbo);
                        glViewport(0, 0, ownedNormFbo.width, ownedNormFbo.height);
                        glUseProgram(progNorm2D->program);
                        glActiveTexture(GL_TEXTURE0);
                        glBindTexture(GL_TEXTURE_2D, cached.texId);
                        if (progNorm2D->uStMatrix >= 0) {
                            glUniformMatrix4fv(progNorm2D->uStMatrix, 1, GL_FALSE, croppedMat);
                        }
                        drawFullscreenQuad();
                        srcTex2D = ownedNormFbo.tex;
                        srcW = ownedNormFbo.width;
                        srcH = ownedNormFbo.height;
                    }
                }
            }
        }
    } else {
        int32_t slotIdx = -1;
        if (inputs.slotIndexForItemId) {
            slotIdx = inputs.slotIndexForItemId(clip.itemId);
        }
        if (slotIdx < 0 || slotIdx >= NativeFrameInputs::kTotalSlots) {
            slotIdx = (clipIndexInMain % 2 == 0) ? video_policy::kMainSlotA : video_policy::kMainSlotB;
        }
        if (!inputs.slots[slotIdx].hasFrame &&
            inputs.fallbackMainSlot >= 0 &&
            inputs.fallbackMainSlot < NativeFrameInputs::kTotalSlots &&
            inputs.slots[inputs.fallbackMainSlot].hasFrame) {
            slotIdx = inputs.fallbackMainSlot;
        }

        const NativeSlotFrameInput& slot = inputs.slots[slotIdx];
        if (slot.hasFrame) {
            const bool is2D = slot.is2D && slot.swTexId != 0u;
            const GLuint rawTex = is2D ? slot.swTexId : slot.oesTexId;
            const auto* progNorm = shaderCache_.get(
                is2D ? ShaderProgramKey::Normalize2D : ShaderProgramKey::NormalizeOes
            );
            if (progNorm && rawTex != 0u) {
                ownedNormFbo = fboPool_.acquire(workW, workH);
                if (ownedNormFbo.valid()) {
                    float croppedSt[16];
                    composeCropOntoStMatrix(slot.stMatrix.data(), croppedSt, clip);

                    glBindFramebuffer(GL_FRAMEBUFFER, ownedNormFbo.fbo);
                    glViewport(0, 0, ownedNormFbo.width, ownedNormFbo.height);
                    glUseProgram(progNorm->program);
                    glActiveTexture(GL_TEXTURE0);
                    glBindTexture(is2D ? GL_TEXTURE_2D : GL_TEXTURE_EXTERNAL_OES, rawTex);
                    if (progNorm->uStMatrix >= 0) {
                        glUniformMatrix4fv(progNorm->uStMatrix, 1, GL_FALSE, croppedSt);
                    }
                    drawFullscreenQuad();
                    srcTex2D = ownedNormFbo.tex;
                    srcW = ownedNormFbo.width;
                    srcH = ownedNormFbo.height;
                    hasRealFrame = true;
                }
            }
        }
    }

    // 2) Optional Dual-Kawase + Gaussian background blur pyramid when bgMode == 2
    NativeFboTarget blurFbo;
    const NativeBackgroundSpec& bg = clip.effects.background;
    if (bg.mode == 2 && srcTex2D != 0u) {
        blurFbo = renderBlurPyramid(srcTex2D, srcW, srcH, bg.blurLevel, reducedBlurTaps);
    }

    // 3) Composite Clip (Background + Foreground Geometry + 12 Color Adjusts + Chroma Key) into FBO
    NativeFboTarget clipFbo = fboPool_.acquire(workW, workH);
    if (!clipFbo.valid()) {
        if (blurFbo.valid()) fboPool_.release(blurFbo);
        if (ownedNormFbo.valid()) fboPool_.release(ownedNormFbo);
        return out;
    }

    glBindFramebuffer(GL_FRAMEBUFFER, clipFbo.fbo);
    glViewport(0, 0, clipFbo.width, clipFbo.height);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    if (srcTex2D != 0u) {
        // Evaluate BOTH main-clip keyframes AND main-clip IN/OUT/LOOP animations (zero allocations)
        NativeEvaluatedTransform baseTf;
        baseTf.scale = clip.transform.userScale;
        baseTf.panX = clip.transform.panX;
        baseTf.panY = clip.transform.panY;
        baseTf.rotationDeg = clip.transform.rotationDeg;
        baseTf.opacity = clip.transform.opacity;
        baseTf.flipH = clip.transform.isFlippedH;
        baseTf.flipV = clip.transform.isFlippedV;
        baseTf.cropLeft = clip.transform.cropL;
        baseTf.cropTop = clip.transform.cropT;
        baseTf.cropRight = clip.transform.cropR;
        baseTf.cropBottom = clip.transform.cropB;

        const NativeEvaluatedTransform evalTf = (!clip.keyframes.empty() || clip.animation.isActive())
            ? NativeKeyframeEvaluator::evaluateOverlayTransform(
                  baseTf,
                  clip.keyframes,
                  clip.animation,
                  clip.timelineStartUs,
                  clip.timelineEndUs,
                  timelineUs
              )
            : baseTf;

        float fgMat[16];
        float bgMat[16];
        computeFgNormMatrix(fgMat, clip, evalTf, canvasAspect);
        computeBgNormMatrix(bgMat, clip, canvasAspect);

        glUseProgram(progComp->program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, srcTex2D);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, blurFbo.valid() ? blurFbo.tex : srcTex2D);

        if (progComp->uFgNormMatrix >= 0) glUniformMatrix4fv(progComp->uFgNormMatrix, 1, GL_FALSE, fgMat);
        if (progComp->uBgNormMatrix >= 0) glUniformMatrix4fv(progComp->uBgNormMatrix, 1, GL_FALSE, bgMat);
        if (progComp->uBgMode >= 0) glUniform1i(progComp->uBgMode, bg.mode);

        // Pack uBgParams matching PreviewRenderer.packBackground 1-to-1
        float bgParams[4] = {0.0f, 0.0f, 0.0f, 0.0f};
        if (bg.mode == 3 && bg.gradientIndex >= 0 && bg.gradientIndex <= 5) {
            bgParams[0] = static_cast<float>(bg.gradientIndex);
        } else if (bg.mode == 1) {
            const auto argb = static_cast<uint32_t>(bg.colorArgb);
            bgParams[0] = static_cast<float>((argb >> 16) & 0xFFu) / 255.0f;
            bgParams[1] = static_cast<float>((argb >> 8) & 0xFFu) / 255.0f;
            bgParams[2] = static_cast<float>(argb & 0xFFu) / 255.0f;
            bgParams[3] = static_cast<float>((argb >> 24) & 0xFFu) / 255.0f;
        } else if (bg.mode == 2) {
            bgParams[3] = std::clamp(bg.blurLevel, 0.01f, 1.0f);
        }
        if (progComp->uBgParams >= 0) glUniform4fv(progComp->uBgParams, 1, bgParams);
        if (progComp->uBgTexValid >= 0) glUniform1f(progComp->uBgTexValid, blurFbo.valid() ? 1.0f : 0.0f);
        if (progComp->uFlipV >= 0) glUniform1f(progComp->uFlipV, evalTf.flipV ? 1.0f : 0.0f);
        if (progComp->uOpacity >= 0) glUniform1f(progComp->uOpacity, std::clamp(evalTf.opacity, 0.0f, 1.0f));

        // Pack all 12 Color Adjustments
        const NativeColorAdjust& a = clip.effects.colorAdjust;
        if (progComp->uAdjust0 >= 0) glUniform4f(progComp->uAdjust0, a.brightness, a.contrast, a.saturation, a.exposure);
        if (progComp->uAdjust1 >= 0) glUniform4f(progComp->uAdjust1, a.warmth, a.tint, a.highlights, a.shadows);
        if (progComp->uAdjust2 >= 0) glUniform4f(progComp->uAdjust2, a.sharpness, a.vignette, a.clarity, a.uhd);
        if (progComp->uTexelSize >= 0) {
            glUniform2f(progComp->uTexelSize, 1.0f / static_cast<float>(std::max(1, srcW)), 1.0f / static_cast<float>(std::max(1, srcH)));
        }

        // Pack Chroma Key
        const NativeChromaKeySpec& ck = clip.effects.chromaKey;
        if (progComp->uChromaEnabled >= 0) glUniform1f(progComp->uChromaEnabled, ck.enabled ? 1.0f : 0.0f);
        if (progComp->uChromaKeyColor >= 0) {
            const auto argb = static_cast<uint32_t>(ck.keyColorArgb);
            glUniform3f(
                progComp->uChromaKeyColor,
                static_cast<float>((argb >> 16) & 0xFFu) / 255.0f,
                static_cast<float>((argb >> 8) & 0xFFu) / 255.0f,
                static_cast<float>(argb & 0xFFu) / 255.0f
            );
        }
        if (progComp->uChromaThreshold >= 0) glUniform1f(progComp->uChromaThreshold, ck.threshold);
        if (progComp->uChromaShadow >= 0) glUniform1f(progComp->uChromaShadow, ck.shadow);

        // Pack Main-Clip Mask (unified 6-shape SDF + feather + invert + geometry)
        const NativeMaskSpec& mk = clip.mask;
        if (progComp->uMaskType >= 0) glUniform1i(progComp->uMaskType, mk.type);
        if (progComp->uMaskFeather >= 0) glUniform1f(progComp->uMaskFeather, std::clamp(mk.feather, 0.0f, 1.0f));
        if (progComp->uMaskInvert >= 0) glUniform1i(progComp->uMaskInvert, mk.invert ? 1 : 0);
        if (progComp->uMaskGeom0 >= 0) {
            glUniform4f(
                progComp->uMaskGeom0,
                std::clamp(mk.centerX, 0.0f, 1.0f),
                std::clamp(mk.centerY, 0.0f, 1.0f),
                std::clamp(mk.width, 0.05f, 2.0f),
                std::clamp(mk.height, 0.05f, 2.0f)
            );
        }
        if (progComp->uMaskGeom1 >= 0) {
            glUniform2f(
                progComp->uMaskGeom1,
                mk.rotationDeg * (kPi / 180.0f),
                std::clamp(mk.cornerRadius, 0.0f, 1.0f)
            );
        }

        drawFullscreenQuad();
    }

    if (blurFbo.valid()) fboPool_.release(blurFbo);
    if (ownedNormFbo.valid()) fboPool_.release(ownedNormFbo);

    out.fbo = clipFbo;
    out.hasRealFrame = hasRealFrame;
    return out;
}

bool NativeGlCompositor::canUseDirectSinglePass(
    const NativeTimelineSnapshot& snapshot,
    const NativeVideoItem& activeClip,
    int64_t timelineUs,
    GLuint targetFbo
) noexcept {
    if (targetFbo != 0u) return false;
    if (!activeClip.effects.colorAdjust.isNeutral()) return false;
    if (activeClip.effects.chromaKey.enabled) return false;
    if (activeClip.mask.type != 0) return false; // Masked main clip must composite over background via ClipComposite
    if (activeClip.effects.background.mode == 2) return false; // Blurred background requires pyramid FBOs
    if (activeClip.effects.filterPresetId > 0 && activeClip.effects.filterIntensity > 0.001f) return false;
    if (activeClip.effects.effectPresetId > 0 && activeClip.effects.effectIntensity > 0.001f) return false;

    for (const auto& fx : snapshot.overlayEffects) {
        if (timelineUs >= fx.timelineStartUs && timelineUs < fx.timelineEndUs &&
            fx.presetId > 0 && fx.intensity > 0.001f) {
            return false;
        }
    }
    for (const auto& ov : snapshot.overlayClips) {
        if (ov.transform.visible && timelineUs >= ov.timelineStartUs && timelineUs < ov.timelineEndUs) {
            return false;
        }
    }
    for (const auto& go : snapshot.graphicOverlays) {
        if (go.transform.visible && timelineUs >= go.timelineStartUs && timelineUs < go.timelineEndUs) {
            return false;
        }
    }
    return true;
}

bool NativeGlCompositor::tryRenderDirectSinglePass(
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
) {
    outHasRealFrame = false;

    bool is2D = false;
    GLuint rawTex = 0u;
    std::array<float, 16> rawStMatrix = {
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 0.0f, 1.0f
    };

    if (clip.usesStaticTextureCache()) {
        if (inputs.imageCache == nullptr) return false;
        const bool isFreeze = clip.isFreezeFrame();
        const int64_t freezeUs = clip.timeMap.sourceStartUs();
        const std::string cacheKey = NativeImageTextureCache::makeCacheKey(
            clip.mediaUri, clip.isStill, isFreeze, freezeUs
        );
        const NativeCachedImageTexture cached = inputs.imageCache->resolveOrRequestOnGlThread(
            cacheKey, clip.mediaUri, clip.isStill, isFreeze, freezeUs, clip.rotation
        );
        if (!cached.valid()) return false;
        is2D = true;
        rawTex = cached.texId;
        outHasRealFrame = true;
    } else {
        int32_t slotIdx = -1;
        if (inputs.slotIndexForItemId) {
            slotIdx = inputs.slotIndexForItemId(clip.itemId);
        }
        if (slotIdx < 0 || slotIdx >= NativeFrameInputs::kTotalSlots) {
            slotIdx = (clipIndexInMain % 2 == 0) ? video_policy::kMainSlotA : video_policy::kMainSlotB;
        }
        if (!inputs.slots[slotIdx].hasFrame &&
            inputs.fallbackMainSlot >= 0 &&
            inputs.fallbackMainSlot < NativeFrameInputs::kTotalSlots &&
            inputs.slots[inputs.fallbackMainSlot].hasFrame) {
            slotIdx = inputs.fallbackMainSlot;
        }
        const NativeSlotFrameInput& slot = inputs.slots[slotIdx];
        if (!slot.hasFrame) return false;
        is2D = slot.is2D && slot.swTexId != 0u;
        rawTex = is2D ? slot.swTexId : slot.oesTexId;
        if (rawTex == 0u) return false;
        rawStMatrix = slot.stMatrix;
        outHasRealFrame = true;
    }

    const auto* prog = shaderCache_.get(
        is2D ? ShaderProgramKey::DirectClip2D : ShaderProgramKey::DirectClipOes
    );
    if (!prog) return false;

    NativeEvaluatedTransform baseTf;
    baseTf.scale = clip.transform.userScale;
    baseTf.panX = clip.transform.panX;
    baseTf.panY = clip.transform.panY;
    baseTf.rotationDeg = clip.transform.rotationDeg;
    baseTf.opacity = clip.transform.opacity;
    baseTf.flipH = clip.transform.isFlippedH;
    baseTf.flipV = clip.transform.isFlippedV;
    baseTf.cropLeft = clip.transform.cropL;
    baseTf.cropTop = clip.transform.cropT;
    baseTf.cropRight = clip.transform.cropR;
    baseTf.cropBottom = clip.transform.cropB;

    const NativeEvaluatedTransform evalTf = (!clip.keyframes.empty() || clip.animation.isActive())
        ? NativeKeyframeEvaluator::evaluateOverlayTransform(
              baseTf,
              clip.keyframes,
              clip.animation,
              clip.timelineStartUs,
              clip.timelineEndUs,
              timelineUs
          )
        : baseTf;

    float croppedSt[16];
    composeCropOntoStMatrix(rawStMatrix.data(), croppedSt, clip);

    float fgMat[16];
    computeFgNormMatrix(fgMat, clip, evalTf, canvasAspect);

    const NativeBackgroundSpec& bg = clip.effects.background;
    float bgParams[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    if (bg.mode == 3 && bg.gradientIndex >= 0 && bg.gradientIndex <= 5) {
        bgParams[0] = static_cast<float>(bg.gradientIndex);
    } else if (bg.mode == 1) {
        const auto argb = static_cast<uint32_t>(bg.colorArgb);
        bgParams[0] = static_cast<float>((argb >> 16) & 0xFFu) / 255.0f;
        bgParams[1] = static_cast<float>((argb >> 8) & 0xFFu) / 255.0f;
        bgParams[2] = static_cast<float>(argb & 0xFFu) / 255.0f;
        bgParams[3] = static_cast<float>((argb >> 24) & 0xFFu) / 255.0f;
    }

    glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
    glViewport(0, 0, targetWidth, targetHeight);
    glUseProgram(prog->program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(is2D ? GL_TEXTURE_2D : GL_TEXTURE_EXTERNAL_OES, rawTex);

    if (prog->uStMatrix >= 0) glUniformMatrix4fv(prog->uStMatrix, 1, GL_FALSE, croppedSt);
    if (prog->uFgNormMatrix >= 0) glUniformMatrix4fv(prog->uFgNormMatrix, 1, GL_FALSE, fgMat);
    if (prog->uBgMode >= 0) glUniform1i(prog->uBgMode, bg.mode);
    if (prog->uBgParams >= 0) glUniform4fv(prog->uBgParams, 1, bgParams);
    if (prog->uFlipV >= 0) glUniform1f(prog->uFlipV, evalTf.flipV ? 1.0f : 0.0f);
    if (prog->uFlipY >= 0) glUniform1f(prog->uFlipY, 0.0f);
    if (prog->uOpacity >= 0) glUniform1f(prog->uOpacity, std::clamp(evalTf.opacity, 0.0f, 1.0f));
    if (prog->uRotationDeg >= 0) glUniform1i(prog->uRotationDeg, encodeRotationDeg);

    drawFullscreenQuad();
    return true;
}

NativeFboTarget NativeGlCompositor::renderTransitionPass(
    GLuint texA,
    GLuint texB,
    int32_t typeGlId,
    float easedP,
    int32_t workW,
    int32_t workH
) {
    const auto* prog = shaderCache_.get(ShaderProgramKey::TransitionBlend);
    if (!prog) return NativeFboTarget{};

    NativeFboTarget out = fboPool_.acquire(workW, workH);
    if (!out.valid()) return out;

    glBindFramebuffer(GL_FRAMEBUFFER, out.fbo);
    glViewport(0, 0, out.width, out.height);
    glUseProgram(prog->program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, texA);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, texB);
    if (prog->uType >= 0) glUniform1i(prog->uType, typeGlId);
    if (prog->uP >= 0) glUniform1f(prog->uP, std::clamp(easedP, 0.0f, 1.0f));
    drawFullscreenQuad();
    return out;
}

NativeFboTarget NativeGlCompositor::renderGlobalEffectFilterPass(
    GLuint srcTex,
    int32_t filterId,
    float filterIntensity,
    int32_t effectId,
    float effectIntensity,
    float timeSec,
    int32_t workW,
    int32_t workH
) {
    const auto* prog = shaderCache_.get(ShaderProgramKey::GlobalEffectFilter);
    if (!prog) return NativeFboTarget{};

    NativeFboTarget out = fboPool_.acquire(workW, workH);
    if (!out.valid()) return out;

    glBindFramebuffer(GL_FRAMEBUFFER, out.fbo);
    glViewport(0, 0, out.width, out.height);
    glUseProgram(prog->program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, srcTex);
    if (prog->uFilterId >= 0) glUniform1i(prog->uFilterId, filterId);
    if (prog->uFilterIntensity >= 0) glUniform1f(prog->uFilterIntensity, std::clamp(filterIntensity, 0.0f, 1.0f));
    if (prog->uEffectId >= 0) glUniform1i(prog->uEffectId, effectId);
    if (prog->uEffectIntensity >= 0) glUniform1f(prog->uEffectIntensity, std::clamp(effectIntensity, 0.0f, 1.0f));
    if (prog->uTimeSec >= 0) glUniform1f(prog->uTimeSec, timeSec);
    drawFullscreenQuad();
    return out;
}

NativeFboTarget NativeGlCompositor::renderUnifiedOverlaysPass(
    NativeFboTarget& sceneFbo,
    const NativeTimelineSnapshot& snapshot,
    int64_t timelineUs,
    const NativeFrameInputs& inputs,
    int32_t workW,
    int32_t workH,
    bool reducedBlurTaps
) {
    if (!sceneFbo.valid()) return sceneFbo;
    if (snapshot.overlayClips.empty() && snapshot.graphicOverlays.empty()) {
        return sceneFbo;
    }

    struct UnifiedOverlayRef {
        bool isVideoPip = false;
        int32_t zOrder = 0;
        const std::string* stableKey = nullptr;
        size_t index = 0;
    };

    std::vector<UnifiedOverlayRef> activeItems;
    activeItems.reserve(snapshot.overlayClips.size() + snapshot.graphicOverlays.size());

    for (size_t i = 0; i < snapshot.overlayClips.size(); ++i) {
        const auto& ov = snapshot.overlayClips[i];
        if (!ov.transform.visible) continue;
        if (timelineUs < ov.timelineStartUs || timelineUs >= ov.timelineEndUs) continue;
        activeItems.push_back(UnifiedOverlayRef{true, ov.zOrder, &ov.stableKey, i});
    }
    for (size_t i = 0; i < snapshot.graphicOverlays.size(); ++i) {
        const auto& g = snapshot.graphicOverlays[i];
        if (!g.transform.visible) continue;
        if (timelineUs < g.timelineStartUs || timelineUs >= g.timelineEndUs) continue;
        activeItems.push_back(UnifiedOverlayRef{false, g.zOrder, &g.stableKey, i});
    }

    if (activeItems.empty()) {
        return sceneFbo;
    }

    // Deterministic back-to-front ordering matching Kotlin Z-index compositing.
    std::stable_sort(activeItems.begin(), activeItems.end(),
        [](const UnifiedOverlayRef& a, const UnifiedOverlayRef& b) {
            if (a.zOrder != b.zOrder) return a.zOrder < b.zOrder;
            if (a.stableKey != nullptr && b.stableKey != nullptr) {
                return *a.stableKey < *b.stableKey;
            }
            return a.index < b.index;
        });

    // Top-down 0-deg matrix mapping preUv=(topDownU, 1-topDownV) -> (topDownU, topDownV) for Android Bitmaps.
    static constexpr float kTopDownBitmapStMatrix[16] = {
        1.0f,  0.0f, 0.0f, 0.0f,
        0.0f, -1.0f, 0.0f, 0.0f,
        0.0f,  0.0f, 1.0f, 0.0f,
        0.0f,  1.0f, 0.0f, 1.0f,
    };

    auto buildBaseEvalTransform = [](const NativeClipTransform& tr) noexcept -> NativeEvaluatedTransform {
        NativeEvaluatedTransform ev;
        ev.scale = (tr.userScale > 0.0001f) ? tr.userScale : std::max(0.05f, tr.scaleX);
        ev.panX = tr.panX;
        ev.panY = tr.panY;
        ev.rotationDeg = tr.rotationDeg;
        ev.opacity = std::clamp(tr.opacity, 0.0f, 1.0f);
        ev.flipH = tr.isFlippedH;
        ev.flipV = tr.isFlippedV;
        ev.cropLeft = std::clamp(tr.cropL, 0.0f, 0.95f);
        ev.cropTop = std::clamp(tr.cropT, 0.0f, 0.95f);
        ev.cropRight = std::clamp(tr.cropR, ev.cropLeft + 0.05f, 1.0f);
        ev.cropBottom = std::clamp(tr.cropB, ev.cropTop + 0.05f, 1.0f);
        return ev;
    };

    auto uploadCommonOverlayUniforms = [&](
        const CachedShaderProgram* prog,
        const std::array<float, 16>& mvp,
        const float* stMatrix,
        const NativeEvaluatedTransform& ev,
        const NativeMaskSpec& mask,
        const NativeChromaKeySpec& ck,
        const NativeColorAdjust& adj,
        int32_t texW,
        int32_t texH,
        int32_t premultipliedFlag,
        int32_t blendMode
    ) {
        if (prog->uOverlayMvp >= 0) glUniformMatrix4fv(prog->uOverlayMvp, 1, GL_FALSE, mvp.data());
        if (prog->uStMatrix >= 0) glUniformMatrix4fv(prog->uStMatrix, 1, GL_FALSE, stMatrix);
        if (prog->uCropBounds >= 0) {
            glUniform4f(prog->uCropBounds, ev.cropLeft, ev.cropTop, ev.cropRight, ev.cropBottom);
        }
        if (prog->uOpacity >= 0) glUniform1f(prog->uOpacity, std::clamp(ev.opacity, 0.0f, 1.0f));
        if (prog->uPremultiplied >= 0) glUniform1i(prog->uPremultiplied, premultipliedFlag);
        if (prog->uBlendMode >= 0) glUniform1i(prog->uBlendMode, std::clamp(blendMode, 0, 7));

        if (prog->uMaskType >= 0) glUniform1i(prog->uMaskType, mask.type);
        if (prog->uMaskFeather >= 0) glUniform1f(prog->uMaskFeather, std::clamp(mask.feather, 0.0f, 1.0f));
        if (prog->uMaskInvert >= 0) glUniform1i(prog->uMaskInvert, mask.invert ? 1 : 0);
        if (prog->uMaskGeom0 >= 0) {
            glUniform4f(
                prog->uMaskGeom0,
                std::clamp(mask.centerX, 0.0f, 1.0f),
                std::clamp(mask.centerY, 0.0f, 1.0f),
                std::clamp(mask.width, 0.05f, 2.0f),
                std::clamp(mask.height, 0.05f, 2.0f)
            );
        }
        if (prog->uMaskGeom1 >= 0) {
            glUniform2f(
                prog->uMaskGeom1,
                mask.rotationDeg * (kPi / 180.0f),
                std::clamp(mask.cornerRadius, 0.0f, 1.0f)
            );
        }

        if (prog->uChromaEnabled >= 0) glUniform1i(prog->uChromaEnabled, ck.enabled ? 1 : 0);
        if (prog->uChromaKeyColor >= 0) {
            const auto argb = static_cast<uint32_t>(ck.keyColorArgb);
            glUniform3f(
                prog->uChromaKeyColor,
                static_cast<float>((argb >> 16) & 0xFFu) / 255.0f,
                static_cast<float>((argb >> 8) & 0xFFu) / 255.0f,
                static_cast<float>(argb & 0xFFu) / 255.0f
            );
        }
        if (prog->uChromaThreshold >= 0) glUniform1f(prog->uChromaThreshold, ck.threshold);
        if (prog->uChromaShadow >= 0) glUniform1f(prog->uChromaShadow, ck.shadow);

        const bool useAdj = !adj.isNeutral();
        if (prog->uUseClipAdjust >= 0) glUniform1i(prog->uUseClipAdjust, useAdj ? 1 : 0);
        if (useAdj) {
            if (prog->uAdjust0 >= 0) glUniform4f(prog->uAdjust0, adj.brightness, adj.contrast, adj.saturation, adj.exposure);
            if (prog->uAdjust1 >= 0) glUniform4f(prog->uAdjust1, adj.warmth, adj.tint, adj.highlights, adj.shadows);
            if (prog->uAdjust2 >= 0) glUniform4f(prog->uAdjust2, adj.sharpness, adj.vignette, adj.clarity, adj.uhd);
            if (prog->uTexelSize >= 0) {
                glUniform2f(prog->uTexelSize, 1.0f / static_cast<float>(std::max(1, texW)), 1.0f / static_cast<float>(std::max(1, texH)));
            }
        }
    };

    // Zero-regression fast path for NORMAL (0): direct hardware GL_BLEND onto sceneFbo (0 extra FBOs).
    // Non-normal blend modes (1..7): acquire recycled ping-pong FBO from fboPool_, blit backdrop,
    // sample backdrop via uTex1 with GL_BLEND disabled, and swap sceneFbo.
    auto drawOverlayQuad = [&](
        const CachedShaderProgram* prog,
        GLenum srcTexTarget,
        GLuint srcTexId,
        const std::array<float, 16>& mvp,
        const float* stMatrix,
        const NativeEvaluatedTransform& ev,
        const NativeMaskSpec& mask,
        const NativeChromaKeySpec& ck,
        const NativeColorAdjust& adj,
        int32_t texW,
        int32_t texH,
        int32_t premultipliedFlag,
        int32_t rawBlendMode
    ) {
        const int32_t blendMode = std::clamp(rawBlendMode, 0, 7);
        if (blendMode == 0) {
            glBindFramebuffer(GL_FRAMEBUFFER, sceneFbo.fbo);
            glViewport(0, 0, sceneFbo.width, sceneFbo.height);
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);

            glUseProgram(prog->program);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(srcTexTarget, srcTexId);
            uploadCommonOverlayUniforms(
                prog, mvp, stMatrix, ev, mask, ck, adj, texW, texH, premultipliedFlag, 0
            );
            drawFullscreenQuad();
            return;
        }

        const auto* progBlit = shaderCache_.get(ShaderProgramKey::DisplayBlit);
        NativeFboTarget nextFbo = progBlit ? fboPool_.acquire(workW, workH) : NativeFboTarget{};
        if (!nextFbo.valid()) {
            // Graceful fallback to NORMAL hardware blend if FBO pool allocation ever fails.
            glBindFramebuffer(GL_FRAMEBUFFER, sceneFbo.fbo);
            glViewport(0, 0, sceneFbo.width, sceneFbo.height);
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glUseProgram(prog->program);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(srcTexTarget, srcTexId);
            uploadCommonOverlayUniforms(
                prog, mvp, stMatrix, ev, mask, ck, adj, texW, texH, premultipliedFlag, 0
            );
            drawFullscreenQuad();
            return;
        }

        // 1) Copy current backdrop into nextFbo so discarded overlay fragments keep the backdrop intact
        glDisable(GL_BLEND);
        glBindFramebuffer(GL_FRAMEBUFFER, nextFbo.fbo);
        glViewport(0, 0, nextFbo.width, nextFbo.height);
        glUseProgram(progBlit->program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, sceneFbo.tex);
        if (progBlit->uFlipY >= 0) glUniform1f(progBlit->uFlipY, 0.0f);
        if (progBlit->uRotationDeg >= 0) glUniform1i(progBlit->uRotationDeg, 0);
        drawFullscreenQuad();

        // 2) Draw blended overlay quad with GL_BLEND disabled and uTex1 bound to backdrop sceneFbo.tex
        glUseProgram(prog->program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(srcTexTarget, srcTexId);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, sceneFbo.tex);
        uploadCommonOverlayUniforms(
            prog, mvp, stMatrix, ev, mask, ck, adj, texW, texH, premultipliedFlag, blendMode
        );
        drawFullscreenQuad();

        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0);

        fboPool_.release(sceneFbo);
        sceneFbo = nextFbo;
    };

    for (const auto& ref : activeItems) {
        if (ref.isVideoPip) {
            const auto& ov = snapshot.overlayClips[ref.index];
            int32_t slotIdx = -1;
            if (inputs.slotIndexForItemId) {
                slotIdx = inputs.slotIndexForItemId(ov.itemId);
            }
            if (slotIdx < 1 || slotIdx > 4) {
                slotIdx = static_cast<int32_t>(ref.index) + 1;
            }
            if (slotIdx < 1 || slotIdx > 4) continue;

            const NativeSlotFrameInput& slot = inputs.slots[slotIdx];
            if (!slot.hasFrame) continue;

            const bool use2d = slot.is2D && slot.swTexId != 0u;
            const GLuint rawTex = use2d ? slot.swTexId : slot.oesTexId;
            if (rawTex == 0u) continue;

            const NativeEvaluatedTransform ev = NativeKeyframeEvaluator::evaluateOverlayTransform(
                buildBaseEvalTransform(ov.transform),
                ov.keyframes,
                ov.animation,
                ov.timelineStartUs,
                ov.timelineEndUs,
                timelineUs
            );
            if (ev.opacity <= 0.001f) continue;

            const int32_t texW = (ov.displayWidth > 0) ? ov.displayWidth : workW;
            const int32_t texH = (ov.displayHeight > 0) ? ov.displayHeight : workH;
            std::array<float, 16> mvp{};
            NativeKeyframeEvaluator::computeOverlayMvp(mvp, ev, texW, texH, workW, workH);

            const auto* prog = shaderCache_.get(
                use2d ? ShaderProgramKey::OverlayGraphic2D : ShaderProgramKey::OverlayVideoOes
            );
            if (!prog) continue;

            drawOverlayQuad(
                prog,
                use2d ? GL_TEXTURE_2D : GL_TEXTURE_EXTERNAL_OES,
                rawTex,
                mvp,
                slot.stMatrix.data(),
                ev,
                ov.mask,
                ov.effects.chromaKey,
                ov.effects.colorAdjust,
                texW,
                texH,
                0,
                ov.blendMode
            );
            continue;
        }

        // Graphic or Mosaic overlay item
        const auto& g = snapshot.graphicOverlays[ref.index];
        const NativeEvaluatedTransform ev = NativeKeyframeEvaluator::evaluateOverlayTransform(
            buildBaseEvalTransform(g.transform),
            g.keyframes,
            g.animation,
            g.timelineStartUs,
            g.timelineEndUs,
            timelineUs
        );
        if (ev.opacity <= 0.001f) continue;

        if (g.layerKind == NativeGraphicOverlayItem::kKindMosaic) {
            const auto* progMosaic = shaderCache_.get(ShaderProgramKey::MosaicRegion);
            const auto* progBlit = shaderCache_.get(ShaderProgramKey::DisplayBlit);
            if (!progMosaic || !progBlit) continue;

            NativeFboTarget nextFbo = fboPool_.acquire(workW, workH);
            if (!nextFbo.valid()) continue;

            // Optional pooled Gaussian blur pyramid when Mosaic style == 1 (Smooth Blur)
            NativeFboTarget blurFbo;
            if (g.mosaic.style == 1) {
                blurFbo = renderBlurPyramid(sceneFbo.tex, workW, workH, g.mosaic.intensity, reducedBlurTaps);
            }

            // Copy underlying composite into nextFbo (opaque, no blend)
            glDisable(GL_BLEND);
            glBindFramebuffer(GL_FRAMEBUFFER, nextFbo.fbo);
            glViewport(0, 0, nextFbo.width, nextFbo.height);
            glUseProgram(progBlit->program);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, sceneFbo.tex);
            if (progBlit->uFlipY >= 0) glUniform1f(progBlit->uFlipY, 0.0f);
            if (progBlit->uRotationDeg >= 0) glUniform1i(progBlit->uRotationDeg, 0);
            drawFullscreenQuad();

            // Draw mosaic region with premultiplied feather blending onto nextFbo
            const int32_t regionW = (g.intrinsicWidth > 0) ? g.intrinsicWidth : 1;
            const int32_t regionH = (g.intrinsicHeight > 0) ? g.intrinsicHeight : 1;
            std::array<float, 16> mvp{};
            NativeKeyframeEvaluator::computeOverlayMvp(mvp, ev, regionW, regionH, workW, workH);

            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glUseProgram(progMosaic->program);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, sceneFbo.tex);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, blurFbo.valid() ? blurFbo.tex : sceneFbo.tex);
            if (progMosaic->uOverlayMvp >= 0) glUniformMatrix4fv(progMosaic->uOverlayMvp, 1, GL_FALSE, mvp.data());
            if (progMosaic->uUseBlurTex >= 0) glUniform1i(progMosaic->uUseBlurTex, blurFbo.valid() ? 1 : 0);
            if (progMosaic->uMosaicStyle >= 0) glUniform1i(progMosaic->uMosaicStyle, g.mosaic.style);
            if (progMosaic->uMosaicIntensity >= 0) glUniform1f(progMosaic->uMosaicIntensity, std::clamp(g.mosaic.intensity, 0.01f, 1.0f));
            if (progMosaic->uMosaicFeather >= 0) glUniform1f(progMosaic->uMosaicFeather, std::clamp(g.mosaic.feather, 0.0f, 0.45f));
            if (progMosaic->uOpacity >= 0) glUniform1f(progMosaic->uOpacity, std::clamp(ev.opacity, 0.0f, 1.0f));
            if (progMosaic->uTexelSize >= 0) {
                glUniform2f(progMosaic->uTexelSize, 1.0f / static_cast<float>(std::max(1, workW)), 1.0f / static_cast<float>(std::max(1, workH)));
            }
            drawFullscreenQuad();

            if (blurFbo.valid()) fboPool_.release(blurFbo);
            fboPool_.release(sceneFbo);
            sceneFbo = nextFbo;
            continue;
        }

        // TEXT / CAPTION / STICKER / STATIC IMAGE PiP via Zero-GC NativeOverlayTextureCache
        if (inputs.overlayCache == nullptr) continue;
        NativeOverlayTextureHandle handle;
        if (!inputs.overlayCache->resolveTextureOnGlThread(g.stableKey, g.contentHash, handle) ||
            handle.textureId == 0u || handle.width <= 0 || handle.height <= 0) {
            continue;
        }

        const auto* prog2D = shaderCache_.get(ShaderProgramKey::OverlayGraphic2D);
        if (!prog2D) continue;

        std::array<float, 16> mvp{};
        NativeKeyframeEvaluator::computeOverlayMvp(mvp, ev, handle.width, handle.height, workW, workH);

        drawOverlayQuad(
            prog2D,
            GL_TEXTURE_2D,
            handle.textureId,
            mvp,
            kTopDownBitmapStMatrix,
            ev,
            g.mask,
            g.chromaKey,
            g.colorAdjust,
            handle.width,
            handle.height,
            handle.premultipliedAlpha ? 1 : 0,
            g.blendMode
        );
    }

    glDisable(GL_BLEND);
    return sceneFbo;
}

void NativeGlCompositor::blitToTarget(
    GLuint srcTex,
    GLuint targetFbo,
    int32_t targetW,
    int32_t targetH,
    bool flipY,
    int32_t rotationDeg
) {
    const auto* prog = shaderCache_.get(ShaderProgramKey::DisplayBlit);
    if (!prog) return;

    glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
    glViewport(0, 0, targetW, targetH);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    if (srcTex != 0u) {
        glUseProgram(prog->program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, srcTex);
        if (prog->uFlipY >= 0) glUniform1f(prog->uFlipY, flipY ? 1.0f : 0.0f);
        if (prog->uRotationDeg >= 0) {
            const int32_t normRot = ((rotationDeg % 360) + 360) % 360;
            glUniform1i(prog->uRotationDeg, normRot);
        }
        drawFullscreenQuad();
        glBindTexture(GL_TEXTURE_2D, 0);
    }
}

bool NativeGlCompositor::renderFrame(
    const NativeTimelineSnapshot& snapshot,
    int64_t timelineUs,
    GLuint targetFbo,
    int32_t targetWidth,
    int32_t targetHeight,
    const NativeFrameInputs& inputs
) {
    if (vao_ == 0u || targetWidth <= 0 || targetHeight <= 0) {
        return false;
    }

    fboPool_.beginFrame();
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_SCISSOR_TEST);

    // Preview (targetFbo == 0 && !bypassPreviewScale) renders internally at governor-capped resolution;
    // Offline Export (targetFbo != 0 || bypassPreviewScale) ALWAYS renders full resolution and full blur quality.
    const bool isExport = (targetFbo != 0u) || inputs.bypassPreviewScale;
    const bool reducedBlur = (!isExport) && inputs.reducedBlurTaps;
    const int32_t normEncRot = ((inputs.encodeRotationDegrees % 360) + 360) % 360;
    const bool swapWorkDims = isExport && (normEncRot == 90 || normEncRot == 270);

    int32_t workW = swapWorkDims ? targetHeight : targetWidth;
    int32_t workH = swapWorkDims ? targetWidth : targetHeight;
    if (!isExport) {
        const int32_t effCap = (inputs.previewShortSideCapOverridePx > 0)
            ? inputs.previewShortSideCapOverridePx
            : shortSideCapPx_;
        computeCappedFboSize(targetWidth, targetHeight, effCap, workW, workH);
        fboWidth_ = workW;
        fboHeight_ = workH;
        atomicFboWidth_.store(workW, std::memory_order_release);
        atomicFboHeight_.store(workH, std::memory_order_release);
    }

    const float canvasAspect = (snapshot.canvasWidth > 0 && snapshot.canvasHeight > 0)
        ? (static_cast<float>(snapshot.canvasWidth) / static_cast<float>(snapshot.canvasHeight))
        : (static_cast<float>(workW) / static_cast<float>(std::max(1, workH)));

    if (snapshot.mainClips.empty()) {
        blitToTarget(0u, targetFbo, targetWidth, targetHeight, false, normEncRot);
        fboPool_.endFrame();
        glBindVertexArray(0);
        glActiveTexture(GL_TEXTURE0);
        glUseProgram(0);
        return true;
    }

    // 1) Resolve active transition or active single main clip at timelineUs
    const NativeTransitionItem* activeTrans = nullptr;
    for (const auto& tr : snapshot.transitions) {
        if (tr.typeGlId > 0 && tr.durationUs > 0 &&
            timelineUs >= tr.timelineStartUs && timelineUs < tr.timelineEndUs &&
            tr.junctionIndex >= 0 &&
            static_cast<size_t>(tr.junctionIndex + 1) < snapshot.mainClips.size()) {
            activeTrans = &tr;
            break;
        }
    }

    NativeFboTarget sceneFbo;
    const NativeVideoItem* primaryFilterClip = nullptr;
    bool mainRendered = false;

    if (activeTrans != nullptr) {
        const int32_t idxA = activeTrans->junctionIndex;
        const int32_t idxB = idxA + 1;
        const NativeVideoItem& clipA = snapshot.mainClips[static_cast<size_t>(idxA)];
        const NativeVideoItem& clipB = snapshot.mainClips[static_cast<size_t>(idxB)];

        ClipRenderOutput outA = renderSingleClip(clipA, idxA, timelineUs, workW, workH, canvasAspect, inputs, reducedBlur);
        ClipRenderOutput outB = renderSingleClip(clipB, idxB, timelineUs, workW, workH, canvasAspect, inputs, reducedBlur);
        mainRendered = outA.hasRealFrame || outB.hasRealFrame;

        const float linearP = static_cast<float>(timelineUs - activeTrans->timelineStartUs) /
                              static_cast<float>(std::max<int64_t>(1, activeTrans->durationUs));
        const float effP = resolveEffectiveTransitionProgress(linearP, outA.hasRealFrame, outB.hasRealFrame);
        const float easedP = easeTransitionProgress(effP);
        primaryFilterClip = (easedP < 0.5f) ? &clipA : &clipB;

        if (outA.fbo.valid() && outB.fbo.valid()) {
            sceneFbo = renderTransitionPass(
                outA.fbo.tex, outB.fbo.tex, activeTrans->typeGlId, easedP, workW, workH
            );
            fboPool_.release(outA.fbo);
            fboPool_.release(outB.fbo);
        } else if (outA.fbo.valid()) {
            sceneFbo = outA.fbo;
            if (outB.fbo.valid()) fboPool_.release(outB.fbo);
        } else {
            sceneFbo = outB.fbo;
        }
    } else {
        size_t activeIdx = snapshot.mainClips.size() - 1;
        for (size_t i = 0; i < snapshot.mainClips.size(); ++i) {
            const auto& mc = snapshot.mainClips[i];
            if (timelineUs >= mc.timelineStartUs && timelineUs < mc.timelineEndUs) {
                activeIdx = i;
                break;
            }
            if (timelineUs < mc.timelineStartUs) {
                activeIdx = i;
                break;
            }
        }
        const NativeVideoItem& activeClip = snapshot.mainClips[activeIdx];
        primaryFilterClip = &activeClip;

        // 1-Pass Direct-to-Target Fast Path (skips Normalize + ClipFBO + DisplayBlit => ~3x less GPU bandwidth)
        if (canUseDirectSinglePass(snapshot, activeClip, timelineUs, targetFbo)) {
            bool directRendered = false;
            if (tryRenderDirectSinglePass(
                    activeClip,
                    static_cast<int32_t>(activeIdx),
                    timelineUs,
                    targetFbo,
                    targetWidth,
                    targetHeight,
                    canvasAspect,
                    normEncRot,
                    inputs,
                    directRendered
                )) {
                if (inputs.outMainFrameRendered != nullptr) {
                    *inputs.outMainFrameRendered = directRendered;
                }
                if (inputs.outUsedDirectSinglePass != nullptr) {
                    *inputs.outUsedDirectSinglePass = true;
                }
                fboPool_.endFrame();
                glBindVertexArray(0);
                glActiveTexture(GL_TEXTURE0);
                glUseProgram(0);
                return true;
            }
        }

        ClipRenderOutput outClip = renderSingleClip(
            activeClip, static_cast<int32_t>(activeIdx), timelineUs, workW, workH, canvasAspect, inputs, reducedBlur
        );
        sceneFbo = outClip.fbo;
        mainRendered = outClip.hasRealFrame;
    }

    if (inputs.outMainFrameRendered != nullptr) {
        *inputs.outMainFrameRendered = mainRendered;
    }

    // 2) Global Visual Effect & Filter Pass (per-clip + overlay-lane FILTER / EFFECT override + IN/OUT/LOOP animation)
    if (sceneFbo.valid() && primaryFilterClip != nullptr) {
        int32_t filterId = primaryFilterClip->effects.filterPresetId;
        float filterInt = (filterId > 0) ? primaryFilterClip->effects.filterIntensity : 0.0f;
        int32_t effectId = primaryFilterClip->effects.effectPresetId;
        float effectInt = (effectId > 0) ? primaryFilterClip->effects.effectIntensity : 0.0f;

        for (const auto& fx : snapshot.overlayEffects) {
            if (timelineUs >= fx.timelineStartUs && timelineUs < fx.timelineEndUs) {
                const int64_t fxDurUs = std::max<int64_t>(1, fx.timelineEndUs - fx.timelineStartUs);
                const int64_t fxLocalUs = std::clamp<int64_t>(timelineUs - fx.timelineStartUs, 0, fxDurUs);
                const float animMult = fx.animation.isActive()
                    ? NativeKeyframeEvaluator::evaluateFilterEffectIntensityMultiplier(
                          fx.animation, fxLocalUs, fxDurUs
                      )
                    : 1.0f;
                if (fx.isEffect) {
                    effectId = fx.presetId;
                    effectInt = (fx.presetId > 0) ? (fx.intensity * animMult) : 0.0f;
                } else {
                    filterId = fx.presetId;
                    filterInt = (fx.presetId > 0) ? (fx.intensity * animMult) : 0.0f;
                }
            }
        }

        if ((filterId > 0 && filterInt > 0.001f) || (effectId > 0 && effectInt > 0.001f)) {
            const float timeSec = static_cast<float>(static_cast<double>(timelineUs) / 1000000.0);
            NativeFboTarget graded = renderGlobalEffectFilterPass(
                sceneFbo.tex, filterId, filterInt, effectId, effectInt, timeSec, workW, workH
            );
            if (graded.valid()) {
                fboPool_.release(sceneFbo);
                sceneFbo = graded;
            }
        }
    }

    // 3) Phase 3B Unified Z-Ordered Overlay Pass (Video PiP + Text/Sticker/Image + Mosaic/Blur + Keyframes/Masks/Chroma)
    if (sceneFbo.valid() && (!snapshot.overlayClips.empty() || !snapshot.graphicOverlays.empty())) {
        sceneFbo = renderUnifiedOverlaysPass(
            sceneFbo, snapshot, timelineUs, inputs, workW, workH, reducedBlur
        );
    }

    // 4) Final Blit to targetFbo (0 for Preview Window or Export Encoder Surface, with optional rotation)
    blitToTarget(sceneFbo.valid() ? sceneFbo.tex : 0u, targetFbo, targetWidth, targetHeight, false, normEncRot);

    if (sceneFbo.valid()) {
        fboPool_.release(sceneFbo);
    }
    fboPool_.endFrame();

    glBindVertexArray(0);
    glActiveTexture(GL_TEXTURE0);
    glUseProgram(0);
    return true;
}

void NativeGlCompositor::onDrawFrame(
    const std::array<GLuint, kMaxSlots>& oesTexIds,
    const std::array<GLuint, kMaxSlots>& swTexIds,
    const std::array<std::array<float, 16>, kMaxSlots>& stMatrices,
    uint32_t readyMask,
    uint32_t sw2dMask
) {
    if (vao_ == 0u || viewWidth_ <= 0 || viewHeight_ <= 0) return;

    {
        std::lock_guard<std::mutex> lock(transformMutex_);
        activeTransforms_ = stagedTransforms_;
    }

    // Build a minimal synthetic single-clip snapshot so legacy callers & diagnostics still render cleanly.
    NativeTimelineSnapshot synth;
    synth.canvasWidth = viewWidth_;
    synth.canvasHeight = viewHeight_;

    NativeVideoItem mainClip;
    mainClip.itemId = 1;
    mainClip.isMain = true;
    mainClip.timelineStartUs = 0;
    mainClip.timelineEndUs = 10000000;
    mainClip.displayWidth = viewWidth_;
    mainClip.displayHeight = viewHeight_;
    mainClip.transform.visible = activeTransforms_[0].visible > 0.5f;
    mainClip.transform.opacity = activeTransforms_[0].opacity;
    synth.mainClips.push_back(mainClip);

    NativeFrameInputs inputs;
    for (int i = 0; i < kMaxSlots; ++i) {
        const bool is2D = ((sw2dMask & (1u << i)) != 0u) && (swTexIds[i] != 0u);
        const GLuint tex = is2D ? swTexIds[i] : oesTexIds[i];
        const bool ready = ((readyMask & (1u << i)) != 0u) && (tex != 0u);
        inputs.slots[i].oesTexId = oesTexIds[i];
        inputs.slots[i].swTexId = swTexIds[i];
        inputs.slots[i].stMatrix = stMatrices[i];
        inputs.slots[i].is2D = is2D;
        inputs.slots[i].hasFrame = ready;
    }
    inputs.fallbackMainSlot = 0;
    inputs.slotIndexForItemId = [](int32_t) { return 0; };

    renderFrame(synth, 0, 0u, viewWidth_, viewHeight_, inputs);
}

bool NativeGlCompositor::runPhase3ADiagnostics(std::string& outSummary) {
    std::ostringstream oss;
    while (glGetError() != GL_NO_ERROR) {}

    std::string failedShaders;
    const bool allShadersOk = shaderCache_.compileAllForDiagnostics(failedShaders);

    // Create a tiny 64x64 RGBA8 test texture and execute 2 full multi-pass frames (blur + color + transition + effect/filter)
    // to verify FBO pool zero-reallocation reuse and 0 GL errors across all passes.
    GLuint testTex = 0u;
    glGenTextures(1, &testTex);
    std::vector<uint8_t> pixels(64u * 64u * 4u, 180u);
    glBindTexture(GL_TEXTURE_2D, testTex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 64, 64, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
    glBindTexture(GL_TEXTURE_2D, 0);

    NativeTimelineSnapshot diagSnap;
    diagSnap.version = 1;
    diagSnap.totalDurationUs = 4000000;
    diagSnap.canvasWidth = 360;
    diagSnap.canvasHeight = 640;

    NativeVideoItem cA;
    cA.itemId = 10;
    cA.isMain = true;
    cA.timelineStartUs = 0;
    cA.timelineEndUs = 2500000;
    cA.displayWidth = 640;
    cA.displayHeight = 360;
    cA.effects.background.mode = 2; // Blur pyramid!
    cA.effects.background.blurLevel = 0.65f;
    cA.effects.colorAdjust.brightness = 0.1f;
    cA.effects.colorAdjust.clarity = 0.25f;
    cA.effects.colorAdjust.uhd = 0.3f;
    cA.effects.filterPresetId = 4; // Teal & Orange
    cA.effects.filterIntensity = 0.8f;
    cA.effects.effectPresetId = 3; // VHS Scanlines
    cA.effects.effectIntensity = 0.5f;
    cA.mask.type = 2; // RoundedRect main-clip mask
    cA.mask.feather = 0.15f;
    cA.mask.cornerRadius = 0.25f;

    NativeVideoItem cB = cA;
    cB.itemId = 11;
    cB.timelineStartUs = 1500000;
    cB.timelineEndUs = 4000000;
    cB.effects.background.mode = 3; // Gradient
    cB.effects.background.gradientIndex = 1;
    cB.mask.type = 0;

    diagSnap.mainClips.push_back(cA);
    diagSnap.mainClips.push_back(cB);

    NativeTransitionItem tr;
    tr.junctionIndex = 0;
    tr.typeGlId = 4; // Slide Left
    tr.durationUs = 1000000;
    tr.timelineStartUs = 1500000;
    tr.timelineEndUs = 2500000;
    diagSnap.transitions.push_back(tr);

    // Phase 3B + Batch 2 synthetic Graphic (Text/Sticker) + Blend Mode + Mosaic + Keyframes + Mask
    NativeOverlayTextureCache diagOverlayCache;
    diagOverlayCache.stageRgbaUpload("diag_text", 424242LL, pixels.data(), 64, 64, 64 * 4, true);
    diagOverlayCache.drainPendingOnGlThread();

    NativeGraphicOverlayItem diagGraphic;
    diagGraphic.itemId = 101;
    diagGraphic.stableKey = "diag_text";
    diagGraphic.layerKind = NativeGraphicOverlayItem::kKindText;
    diagGraphic.contentHash = 424242LL;
    diagGraphic.zOrder = 2;
    diagGraphic.timelineStartUs = 0;
    diagGraphic.timelineEndUs = 4000000;
    diagGraphic.intrinsicWidth = 64;
    diagGraphic.intrinsicHeight = 64;
    diagGraphic.transform.userScale = 0.6f;
    diagGraphic.blendMode = 3; // OVERLAY (exercises ping-pong NativeFboPool backdrop blend)
    diagGraphic.mask.type = 1; // Circle mask
    diagGraphic.mask.feather = 0.12f;
    diagGraphic.animation.inType = 1; // Fade in
    diagGraphic.keyframes.push_back(NativeKeyframe{0, -0.1f, 0.0f, 0.5f, 0.0f, 0.8f});
    diagGraphic.keyframes.push_back(NativeKeyframe{4000000, 0.1f, 0.0f, 0.8f, 15.0f, 1.0f});
    diagSnap.graphicOverlays.push_back(diagGraphic);

    NativeGraphicOverlayItem diagMosaic;
    diagMosaic.itemId = 102;
    diagMosaic.stableKey = "diag_mosaic";
    diagMosaic.layerKind = NativeGraphicOverlayItem::kKindMosaic;
    diagMosaic.zOrder = 3;
    diagMosaic.timelineStartUs = 0;
    diagMosaic.timelineEndUs = 4000000;
    diagMosaic.transform.userScale = 0.35f;
    diagMosaic.mosaic.style = 1; // Smooth Gaussian Blur
    diagMosaic.mosaic.intensity = 0.6f;
    diagMosaic.mosaic.feather = 0.08f;
    diagSnap.graphicOverlays.push_back(diagMosaic);

    NativeFrameInputs inputs;
    float ident[16];
    setIdentity4x4(ident);
    for (int s : {0, 5}) {
        inputs.slots[s].swTexId = testTex;
        inputs.slots[s].is2D = true;
        inputs.slots[s].hasFrame = true;
        std::memcpy(inputs.slots[s].stMatrix.data(), ident, sizeof(ident));
    }
    inputs.fallbackMainSlot = 0;
    inputs.overlayCache = &diagOverlayCache;
    inputs.slotIndexForItemId = [](int32_t id) { return (id == 11) ? 5 : 0; };

    bool draw1Ok = false;
    bool draw2Ok = false;
    size_t createdAfter1 = 0;
    size_t createdAfter2 = 0;
    size_t reusedAfter2 = 0;

    if (allShadersOk) {
        draw1Ok = renderFrame(diagSnap, 2000000, 0u, 360, 640, inputs);
        createdAfter1 = fboPool_.totalCreated();
        draw2Ok = renderFrame(diagSnap, 2100000, 0u, 360, 640, inputs);
        createdAfter2 = fboPool_.totalCreated();
        reusedAfter2 = fboPool_.totalReused();
        glFinish();
    }

    const GLenum glErr = glGetError();
    diagOverlayCache.releaseGl();
    glDeleteTextures(1, &testTex);

    const bool zeroPerFrameAlloc = draw1Ok && draw2Ok && (createdAfter2 == createdAfter1) && (reusedAfter2 > 0);
    const bool passed = allShadersOk && zeroPerFrameAlloc && (glErr == GL_NO_ERROR);

    const size_t shaderCount = static_cast<size_t>(ShaderProgramKey::Count);
    oss << "phase3Shaders="
        << (allShadersOk
                ? (std::to_string(shaderCount) + "/" + std::to_string(shaderCount) + " OK")
                : ("FAIL(" + failedShaders + ")"))
        << " fboPool(created=" << createdAfter2 << ",reused=" << reusedAfter2
        << ",zeroAlloc=" << (zeroPerFrameAlloc ? "OK" : "FAIL") << ")"
        << " glErr=0x" << std::hex << static_cast<unsigned>(glErr) << std::dec;
    outSummary = oss.str();
    return passed;
}

void NativeGlCompositor::destroyGeometry() {
    if (vao_ != 0u) {
        glDeleteVertexArrays(1, &vao_);
        vao_ = 0u;
    }
    if (vbo_ != 0u) {
        glDeleteBuffers(1, &vbo_);
        vbo_ = 0u;
    }
}

void NativeGlCompositor::setMaxFboPoolEntries(size_t maxEntries) {
    fboPool_.setMaxPoolEntries(maxEntries);
}

void NativeGlCompositor::trimMemoryOnGlThread(int32_t level) {
    fboPool_.trimIdle(level);
}

void NativeGlCompositor::release() {
    fboPool_.releaseAll();
    shaderCache_.releaseAll();
    destroyGeometry();
    viewWidth_ = 0;
    viewHeight_ = 0;
    fboWidth_ = 0;
    fboHeight_ = 0;
    atomicFboWidth_.store(0, std::memory_order_release);
    atomicFboHeight_.store(0, std::memory_order_release);
}

} // namespace flowcut
