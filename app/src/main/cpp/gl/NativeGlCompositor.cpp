#include "gl/NativeGlCompositor.h"

#include <GLES2/gl2ext.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstring>

namespace flowcut {
namespace {

constexpr const char* kDiagTag = "FlowCutNativeDiag";

constexpr const char* kVertexShaderEssl3 = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

constexpr const char* kFragmentShaderEssl3 = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uMainTex;
uniform samplerExternalOES uPipTex0;
uniform samplerExternalOES uPipTex1;
uniform samplerExternalOES uPipTex2;
uniform samplerExternalOES uPipTex3;

uniform sampler2D uSwTex0;
uniform sampler2D uSwTex1;
uniform sampler2D uSwTex2;
uniform sampler2D uSwTex3;
uniform sampler2D uSwTex4;

uniform float uSlotIs2D[5];
uniform mat4 uStMatrix[5];
uniform vec4 uLayerRect[5]; // centerX, centerY, scaleX, scaleY
uniform vec4 uLayerCrop[5]; // cropL, cropT, cropR, cropB
uniform vec4 uLayerMeta[5]; // cosRot, sinRot, opacity, visible

bool computeLayerUv(int idx, out vec2 stUv) {
    vec4 meta = uLayerMeta[idx];
    if (meta.w < 0.5 || meta.z <= 0.001) return false;
    vec4 rect = uLayerRect[idx];
    vec2 d = vUv - rect.xy;
    vec2 r = vec2(d.x * meta.x + d.y * meta.y, -d.x * meta.y + d.y * meta.x);
    vec2 local = r / max(rect.zw, vec2(0.0001)) + vec2(0.5);
    vec4 crop = uLayerCrop[idx];
    if (local.x < crop.x || local.x > crop.z || local.y < crop.y || local.y > crop.w) {
        return false;
    }
    vec4 transformed = uStMatrix[idx] * vec4(local.x, 1.0 - local.y, 0.0, 1.0);
    stUv = transformed.xy;
    return true;
}

void main() {
    vec3 acc = vec3(0.0);
    vec2 uv;

    if (computeLayerUv(0, uv)) {
        vec4 s = (uSlotIs2D[0] > 0.5) ? texture(uSwTex0, uv) : texture(uMainTex, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[0].z, 0.0, 1.0));
    }
    if (computeLayerUv(1, uv)) {
        vec4 s = (uSlotIs2D[1] > 0.5) ? texture(uSwTex1, uv) : texture(uPipTex0, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[1].z, 0.0, 1.0));
    }
    if (computeLayerUv(2, uv)) {
        vec4 s = (uSlotIs2D[2] > 0.5) ? texture(uSwTex2, uv) : texture(uPipTex1, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[2].z, 0.0, 1.0));
    }
    if (computeLayerUv(3, uv)) {
        vec4 s = (uSlotIs2D[3] > 0.5) ? texture(uSwTex3, uv) : texture(uPipTex2, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[3].z, 0.0, 1.0));
    }
    if (computeLayerUv(4, uv)) {
        vec4 s = (uSlotIs2D[4] > 0.5) ? texture(uSwTex4, uv) : texture(uPipTex3, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[4].z, 0.0, 1.0));
    }

    fragColor = vec4(acc, 1.0);
}
)";

constexpr const char* kDisplayFragmentShaderEssl3 = R"(#version 300 es
precision mediump float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uFboTex;
void main() {
    fragColor = texture(uFboTex, vec2(vUv.x, 1.0 - vUv.y));
}
)";

// Fallback ESSL 1.00 shaders for OEM drivers missing GL_OES_EGL_image_external_essl3
constexpr const char* kVertexShaderEssl1 = R"(#version 100
attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

constexpr const char* kFragmentShaderEssl1 = R"(#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;

varying vec2 vUv;

uniform samplerExternalOES uMainTex;
uniform samplerExternalOES uPipTex0;
uniform samplerExternalOES uPipTex1;
uniform samplerExternalOES uPipTex2;
uniform samplerExternalOES uPipTex3;

uniform sampler2D uSwTex0;
uniform sampler2D uSwTex1;
uniform sampler2D uSwTex2;
uniform sampler2D uSwTex3;
uniform sampler2D uSwTex4;

uniform float uSlotIs2D[5];
uniform mat4 uStMatrix[5];
uniform vec4 uLayerRect[5];
uniform vec4 uLayerCrop[5];
uniform vec4 uLayerMeta[5];

bool computeLayerUv(int idx, out vec2 stUv) {
    vec4 meta = uLayerMeta[idx];
    if (meta.w < 0.5 || meta.z <= 0.001) return false;
    vec4 rect = uLayerRect[idx];
    vec2 d = vUv - rect.xy;
    vec2 r = vec2(d.x * meta.x + d.y * meta.y, -d.x * meta.y + d.y * meta.x);
    vec2 local = r / max(rect.zw, vec2(0.0001)) + vec2(0.5);
    vec4 crop = uLayerCrop[idx];
    if (local.x < crop.x || local.x > crop.z || local.y < crop.y || local.y > crop.w) {
        return false;
    }
    vec4 transformed = uStMatrix[idx] * vec4(local.x, 1.0 - local.y, 0.0, 1.0);
    stUv = transformed.xy;
    return true;
}

void main() {
    vec3 acc = vec3(0.0);
    vec2 uv;

    if (computeLayerUv(0, uv)) {
        vec4 s = (uSlotIs2D[0] > 0.5) ? texture2D(uSwTex0, uv) : texture2D(uMainTex, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[0].z, 0.0, 1.0));
    }
    if (computeLayerUv(1, uv)) {
        vec4 s = (uSlotIs2D[1] > 0.5) ? texture2D(uSwTex1, uv) : texture2D(uPipTex0, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[1].z, 0.0, 1.0));
    }
    if (computeLayerUv(2, uv)) {
        vec4 s = (uSlotIs2D[2] > 0.5) ? texture2D(uSwTex2, uv) : texture2D(uPipTex1, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[2].z, 0.0, 1.0));
    }
    if (computeLayerUv(3, uv)) {
        vec4 s = (uSlotIs2D[3] > 0.5) ? texture2D(uSwTex3, uv) : texture2D(uPipTex2, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[3].z, 0.0, 1.0));
    }
    if (computeLayerUv(4, uv)) {
        vec4 s = (uSlotIs2D[4] > 0.5) ? texture2D(uSwTex4, uv) : texture2D(uPipTex3, uv);
        acc = mix(acc, s.rgb, clamp(s.a * uLayerMeta[4].z, 0.0, 1.0));
    }

    gl_FragColor = vec4(acc, 1.0);
}
)";

constexpr const char* kDisplayFragmentShaderEssl1 = R"(#version 100
precision mediump float;
varying vec2 vUv;
uniform sampler2D uFboTex;
void main() {
    gl_FragColor = texture2D(uFboTex, vec2(vUv.x, 1.0 - vUv.y));
}
)";

constexpr float kFullscreenQuad[16] = {
    -1.0f, -1.0f, 0.0f, 1.0f,
     1.0f, -1.0f, 1.0f, 1.0f,
    -1.0f,  1.0f, 0.0f, 0.0f,
     1.0f,  1.0f, 1.0f, 0.0f,
};

GLuint compileShader(GLenum type, const char* src, const char* label) {
    GLuint shader = glCreateShader(type);
    if (shader == 0) return 0;
    glShaderSource(shader, 1, &src, nullptr);
    glCompileShader(shader);
    GLint compiled = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled == GL_TRUE) return shader;

    char logBuf[512];
    GLsizei len = 0;
    glGetShaderInfoLog(shader, sizeof(logBuf), &len, logBuf);
    __android_log_print(
        ANDROID_LOG_WARN, kDiagTag,
        "GL shader compile failed (%s type=%u): %s", label, type, logBuf
    );
    glDeleteShader(shader);
    return 0;
}

GLuint linkProgram(const char* vsSrc, const char* fsSrc, bool bindAttribLocations, const char* label) {
    GLuint vs = compileShader(GL_VERTEX_SHADER, vsSrc, label);
    if (vs == 0) return 0;
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, fsSrc, label);
    if (fs == 0) {
        glDeleteShader(vs);
        return 0;
    }
    GLuint prog = glCreateProgram();
    if (prog == 0) {
        glDeleteShader(vs);
        glDeleteShader(fs);
        return 0;
    }
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    if (bindAttribLocations) {
        glBindAttribLocation(prog, 0, "aPos");
        glBindAttribLocation(prog, 1, "aUv");
    }
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);

    GLint linked = GL_FALSE;
    glGetProgramiv(prog, GL_LINK_STATUS, &linked);
    if (linked == GL_TRUE) return prog;

    char logBuf[512];
    GLsizei len = 0;
    glGetProgramInfoLog(prog, sizeof(logBuf), &len, logBuf);
    __android_log_print(
        ANDROID_LOG_WARN, kDiagTag,
        "GL program link failed (%s): %s", label, logBuf
    );
    glDeleteProgram(prog);
    return 0;
}

int32_t alignEven(int32_t v) noexcept {
    return std::max<int32_t>(2, (v + 1) & ~1);
}

void logGlErrorIfAny(const char* stage) {
    const GLenum err = glGetError();
    if (err != GL_NO_ERROR) {
        __android_log_print(ANDROID_LOG_WARN, kDiagTag, "GL error at %s: 0x%x", stage, err);
    }
}

} // namespace

NativeGlCompositor::NativeGlCompositor() {
    stagedTransforms_[0].visible = 1.0f;
    stagedTransforms_[0].opacity = 1.0f;
}

NativeGlCompositor::~NativeGlCompositor() {
    release();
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
    compositeProgram_ = 0;
    displayProgram_ = 0;
    vao_ = 0;
    vbo_ = 0;
    fbo_ = 0;
    fboColorTex_ = 0;
    fboWidth_ = 0;
    fboHeight_ = 0;
    shortSideCapPx_ = std::clamp<int32_t>(shortSideCapPx, 240, 1080);

    const bool ok = buildPrograms();
    if (!ok) {
        __android_log_print(
            ANDROID_LOG_ERROR, kDiagTag,
            "GL init failed: compositeProg=%u displayProg=%u",
            compositeProgram_, displayProgram_
        );
        return false;
    }

    glGenVertexArrays(1, &vao_);
    glGenBuffers(1, &vbo_);
    glBindVertexArray(vao_);
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kFullscreenQuad), kFullscreenQuad, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<const void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<const void*>(2 * sizeof(float)));
    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    logGlErrorIfAny("onSurfaceCreated");

    return true;
}

bool NativeGlCompositor::buildPrograms() {
    compositeProgram_ = linkProgram(kVertexShaderEssl3, kFragmentShaderEssl3, false, "composite_essl3");
    if (compositeProgram_ == 0) {
        compositeProgram_ = linkProgram(kVertexShaderEssl1, kFragmentShaderEssl1, true, "composite_essl1");
    }
    displayProgram_ = linkProgram(kVertexShaderEssl3, kDisplayFragmentShaderEssl3, false, "display_essl3");
    if (displayProgram_ == 0) {
        displayProgram_ = linkProgram(kVertexShaderEssl1, kDisplayFragmentShaderEssl1, true, "display_essl1");
    }
    if (compositeProgram_ == 0 || displayProgram_ == 0) {
        destroyProgramsAndGeometry();
        return false;
    }

    // Cache all uniform locations once at link time (zero lookups during draw hot-path).
    uOesTexLoc_[0] = glGetUniformLocation(compositeProgram_, "uMainTex");
    uOesTexLoc_[1] = glGetUniformLocation(compositeProgram_, "uPipTex0");
    uOesTexLoc_[2] = glGetUniformLocation(compositeProgram_, "uPipTex1");
    uOesTexLoc_[3] = glGetUniformLocation(compositeProgram_, "uPipTex2");
    uOesTexLoc_[4] = glGetUniformLocation(compositeProgram_, "uPipTex3");

    uSwTexLoc_[0] = glGetUniformLocation(compositeProgram_, "uSwTex0");
    uSwTexLoc_[1] = glGetUniformLocation(compositeProgram_, "uSwTex1");
    uSwTexLoc_[2] = glGetUniformLocation(compositeProgram_, "uSwTex2");
    uSwTexLoc_[3] = glGetUniformLocation(compositeProgram_, "uSwTex3");
    uSwTexLoc_[4] = glGetUniformLocation(compositeProgram_, "uSwTex4");

    uSlotIs2DLoc_ = glGetUniformLocation(compositeProgram_, "uSlotIs2D");
    uStMatrixLoc_ = glGetUniformLocation(compositeProgram_, "uStMatrix");
    uLayerRectLoc_ = glGetUniformLocation(compositeProgram_, "uLayerRect");
    uLayerCropLoc_ = glGetUniformLocation(compositeProgram_, "uLayerCrop");
    uLayerMetaLoc_ = glGetUniformLocation(compositeProgram_, "uLayerMeta");

    glUseProgram(compositeProgram_);
    for (int i = 0; i < kMaxSlots; ++i) {
        if (uOesTexLoc_[i] >= 0) {
            glUniform1i(uOesTexLoc_[i], i);
        }
        if (uSwTexLoc_[i] >= 0) {
            glUniform1i(uSwTexLoc_[i], kMaxSlots + i);
        }
    }

    uDisplayTexLoc_ = glGetUniformLocation(displayProgram_, "uFboTex");
    glUseProgram(displayProgram_);
    if (uDisplayTexLoc_ >= 0) {
        glUniform1i(uDisplayTexLoc_, 0);
    }
    glUseProgram(0);
    return true;
}

void NativeGlCompositor::onSurfaceChanged(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx) {
    viewWidth_ = std::max<int32_t>(2, viewWidth);
    viewHeight_ = std::max<int32_t>(2, viewHeight);
    if (shortSideCapPx > 0) {
        shortSideCapPx_ = std::clamp<int32_t>(shortSideCapPx, 240, 1080);
    }
    ensurePreviewFbo();
    __android_log_print(
        ANDROID_LOG_INFO,
        kDiagTag,
        "GL resize: displaySize=%dx%d fboSize=%dx%d cap=%d",
        viewWidth_, viewHeight_, fboWidth_, fboHeight_, shortSideCapPx_
    );
}

void NativeGlCompositor::ensurePreviewFbo() {
    if (viewWidth_ <= 0 || viewHeight_ <= 0) return;

    int32_t desiredW = 0;
    int32_t desiredH = 0;
    computeCappedFboSize(viewWidth_, viewHeight_, shortSideCapPx_, desiredW, desiredH);

    if (fbo_ != 0 && fboWidth_ == desiredW && fboHeight_ == desiredH) {
        return;
    }

    destroyPreviewFbo();

    glGenTextures(1, &fboColorTex_);
    glBindTexture(GL_TEXTURE_2D, fboColorTex_);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, desiredW, desiredH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);

    glGenFramebuffers(1, &fbo_);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, fboColorTex_, 0);
    const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glBindTexture(GL_TEXTURE_2D, 0);

    if (status != GL_FRAMEBUFFER_COMPLETE) {
        __android_log_print(
            ANDROID_LOG_WARN, kDiagTag,
            "Preview FBO incomplete (status=0x%x); falling back to direct viewport draw", status
        );
        destroyPreviewFbo();
        return;
    }

    fboWidth_ = desiredW;
    fboHeight_ = desiredH;
    logGlErrorIfAny("ensurePreviewFbo");
}

void NativeGlCompositor::destroyPreviewFbo() {
    if (fbo_ != 0) {
        glDeleteFramebuffers(1, &fbo_);
        fbo_ = 0;
    }
    if (fboColorTex_ != 0) {
        glDeleteTextures(1, &fboColorTex_);
        fboColorTex_ = 0;
    }
    fboWidth_ = 0;
    fboHeight_ = 0;
}

void NativeGlCompositor::destroyProgramsAndGeometry() {
    if (vao_ != 0) {
        glDeleteVertexArrays(1, &vao_);
        vao_ = 0;
    }
    if (vbo_ != 0) {
        glDeleteBuffers(1, &vbo_);
        vbo_ = 0;
    }
    if (compositeProgram_ != 0) {
        glDeleteProgram(compositeProgram_);
        compositeProgram_ = 0;
    }
    if (displayProgram_ != 0) {
        glDeleteProgram(displayProgram_);
        displayProgram_ = 0;
    }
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

void NativeGlCompositor::onDrawFrame(
    const std::array<GLuint, kMaxSlots>& oesTexIds,
    const std::array<GLuint, kMaxSlots>& swTexIds,
    const std::array<std::array<float, 16>, kMaxSlots>& stMatrices,
    uint32_t readyMask,
    uint32_t sw2dMask
) {
    if (compositeProgram_ == 0 || displayProgram_ == 0 || vao_ == 0 ||
        viewWidth_ <= 0 || viewHeight_ <= 0) {
        return;
    }

    {
        std::lock_guard<std::mutex> lock(transformMutex_);
        activeTransforms_ = stagedTransforms_;
    }

    for (int i = 0; i < kMaxSlots; ++i) {
        std::memcpy(flatStMatrices_.data() + (i * 16), stMatrices[i].data(), 16 * sizeof(float));
        const NativeLayerTransform& t = activeTransforms_[i];
        const int base = i * 4;
        flatRects_[base + 0] = t.centerX;
        flatRects_[base + 1] = t.centerY;
        flatRects_[base + 2] = t.scaleX;
        flatRects_[base + 3] = t.scaleY;

        flatCrops_[base + 0] = t.cropL;
        flatCrops_[base + 1] = t.cropT;
        flatCrops_[base + 2] = t.cropR;
        flatCrops_[base + 3] = t.cropB;

        const bool use2d = ((sw2dMask & (1u << i)) != 0u) && (swTexIds[i] != 0u);
        const GLuint boundTex = use2d ? swTexIds[i] : oesTexIds[i];
        const bool slotReady = ((readyMask & (1u << i)) != 0u) && (boundTex != 0u);

        flatSlotIs2D_[i] = use2d ? 1.0f : 0.0f;
        flatMeta_[base + 0] = std::cos(t.rotationRad);
        flatMeta_[base + 1] = std::sin(t.rotationRad);
        flatMeta_[base + 2] = std::clamp(t.opacity, 0.0f, 1.0f);
        flatMeta_[base + 3] = (slotReady && t.visible > 0.5f) ? 1.0f : 0.0f;
    }

    const bool useCappedFbo = (fbo_ != 0 && fboColorTex_ != 0 && fboWidth_ > 0 && fboHeight_ > 0);
    if (useCappedFbo) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
        glViewport(0, 0, fboWidth_, fboHeight_);
    } else {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, viewWidth_, viewHeight_);
    }

    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_SCISSOR_TEST);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    glUseProgram(compositeProgram_);
    for (int i = 0; i < kMaxSlots; ++i) {
        glActiveTexture(GL_TEXTURE0 + static_cast<GLenum>(i));
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexIds[i]);
        glActiveTexture(GL_TEXTURE0 + static_cast<GLenum>(kMaxSlots + i));
        glBindTexture(GL_TEXTURE_2D, swTexIds[i]);
    }

    if (uSlotIs2DLoc_ >= 0) {
        glUniform1fv(uSlotIs2DLoc_, kMaxSlots, flatSlotIs2D_.data());
    }
    if (uStMatrixLoc_ >= 0) {
        glUniformMatrix4fv(uStMatrixLoc_, kMaxSlots, GL_FALSE, flatStMatrices_.data());
    }
    if (uLayerRectLoc_ >= 0) {
        glUniform4fv(uLayerRectLoc_, kMaxSlots, flatRects_.data());
    }
    if (uLayerCropLoc_ >= 0) {
        glUniform4fv(uLayerCropLoc_, kMaxSlots, flatCrops_.data());
    }
    if (uLayerMetaLoc_ >= 0) {
        glUniform4fv(uLayerMetaLoc_, kMaxSlots, flatMeta_.data());
    }

    glBindVertexArray(vao_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

    if (useCappedFbo) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, viewWidth_, viewHeight_);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);

        glUseProgram(displayProgram_);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, fboColorTex_);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glBindTexture(GL_TEXTURE_2D, 0);
    }

    glBindVertexArray(0);
    glActiveTexture(GL_TEXTURE0);
    glUseProgram(0);
}

void NativeGlCompositor::release() {
    destroyPreviewFbo();
    destroyProgramsAndGeometry();
    viewWidth_ = 0;
    viewHeight_ = 0;
}

} // namespace flowcut
