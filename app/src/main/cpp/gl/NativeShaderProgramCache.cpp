#include "gl/NativeShaderProgramCache.h"

#include <GLES2/gl2ext.h>
#include <android/log.h>

namespace flowcut {
namespace {

constexpr const char* kShaderTag = "FlowCutShaderCache";

// Shared fullscreen quad vertex shader (standard GL bottom-up UV: (0,0)=bottom-left, (1,1)=top-right)
constexpr const char* kQuadVertexEssl3 = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

constexpr const char* kQuadVertexEssl1 = R"(#version 100
attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

// 1) Normalize OES -> upright RGBA8 2D texture
constexpr const char* kNormalizeOesFragEssl3 = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform samplerExternalOES uTex0;
uniform mat4 uStMatrix;
void main() {
    vec2 stUv = (uStMatrix * vec4(vUv, 0.0, 1.0)).xy;
    fragColor = texture(uTex0, stUv);
}
)";

constexpr const char* kNormalizeOesFragEssl1 = R"(#version 100
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uTex0;
uniform mat4 uStMatrix;
void main() {
    vec2 stUv = (uStMatrix * vec4(vUv, 0.0, 1.0)).xy;
    gl_FragColor = texture2D(uTex0, stUv);
}
)";

// 2) Normalize 2D (FFmpeg SW fallback / Still Image / Freeze Frame) -> upright RGBA8 2D texture
constexpr const char* kNormalize2DFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTex0;
uniform mat4 uStMatrix;
void main() {
    vec2 stUv = (uStMatrix * vec4(vUv, 0.0, 1.0)).xy;
    fragColor = texture(uTex0, stUv);
}
)";

// 3) ClipComposite: Background (Black/Solid/Blur/6 Gradients) + Foreground Transform + 12 Color Adjusts + Chroma Key
// Exact 1-to-1 port of TransitionRenderer.kt BASE_FRAGMENT_SHADER_BODY + applyColorAdjust()
constexpr const char* kClipCompositeFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex0;      // Normalized upright clip texture (crop already baked into matrix or sampled)
uniform sampler2D uTex1;      // Optional blurred background texture (Dual-Kawase + Gaussian pyramid)

uniform mat4 uFgNormMatrix;
uniform mat4 uBgNormMatrix;
uniform int uBgMode;          // 0=Black, 1=SolidColor, 2=Blur, 3=Gradient
uniform vec4 uBgParams;       // Mode1: RGBA, Mode2: a=blurLevel, Mode3: r=gradientIndex (0..5)
uniform float uBgTexValid;    // 1.0 if uTex1 holds a valid blurred pyramid texture
uniform float uFlipV;         // 1.0 if vertically flipped
uniform float uOpacity;

// 12 Color Adjustments packed identically to PreviewRenderer.packAdjust:
// uAdjust0 = (brightness, contrast, saturation, exposure)
// uAdjust1 = (warmth, tint, highlights, shadows)
// uAdjust2 = (sharpness, vignette, clarity, sharpPlus/uhd)
uniform vec4 uAdjust0;
uniform vec4 uAdjust1;
uniform vec4 uAdjust2;
uniform vec2 uTexelSize;

// Optional Chroma Key
uniform float uChromaEnabled;
uniform vec3 uChromaKeyColor;
uniform float uChromaThreshold;
uniform float uChromaShadow;

// Main-Clip Mask (6 shapes + smooth AA feather + invert + center/size/rotation/cornerRadius)
uniform int uMaskType;
uniform float uMaskFeather;
uniform int uMaskInvert;
uniform vec4 uMaskGeom0; // (centerX, centerY, width, height)
uniform vec2 uMaskGeom1; // (rotationRad, cornerRadius)

float sdHeartClip(vec2 p) {
    p.y = -p.y + 0.25;
    p.x = abs(p.x) * 1.15;
    if (p.y + p.x > 1.0) {
        return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355;
    }
    vec2 d1 = p - vec2(0.0, 1.0);
    vec2 d2 = p - 0.5 * max(p.x + p.y, 0.0);
    return sqrt(min(dot(d1, d1), dot(d2, d2))) * sign(p.x - p.y);
}

float sdStar5Clip(vec2 p, float r, float rf) {
    const vec2 k1 = vec2(0.809016994375, -0.587785252292);
    const vec2 k2 = vec2(-k1.x, k1.y);
    p.x = abs(p.x);
    p -= 2.0 * max(dot(k1, p), 0.0) * k1;
    p -= 2.0 * max(dot(k2, p), 0.0) * k2;
    p.x = abs(p.x);
    p.y -= r;
    vec2 ba = rf * vec2(-k1.y, k1.x) - vec2(0.0, 1.0);
    float h = clamp(dot(p, ba) / dot(ba, ba), 0.0, r);
    return length(p - ba * h) * sign(p.y * ba.x - p.x * ba.y);
}

float evaluateClipMaskAlpha(vec2 uv) {
    if (uMaskType <= 0) return 1.0;
    vec2 delta = (uv - vec2(uMaskGeom0.x, 1.0 - uMaskGeom0.y)) * 2.0;
    float rot = uMaskGeom1.x;
    float c = cos(rot);
    float s = sin(rot);
    vec2 pr = vec2(c * delta.x + s * delta.y, -s * delta.x + c * delta.y);

    float halfW = max(uMaskGeom0.z, 0.05);
    float halfH = max(uMaskGeom0.w, 0.05);
    float minHalf = min(halfW, halfH);
    float d = 0.0;

    if (uMaskType == 1) {
        vec2 q = pr / vec2(halfW, halfH);
        d = (length(q) - 1.0) * minHalf;
    } else if (uMaskType == 2) {
        float cr = clamp(uMaskGeom1.y, 0.0, 1.0) * minHalf;
        vec2 q = abs(pr) - (vec2(halfW, halfH) - vec2(cr));
        d = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - cr;
    } else if (uMaskType == 3) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdHeartClip(q) * (minHalf / 0.85);
    } else if (uMaskType == 4) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdStar5Clip(q, 0.85, 0.45) * (minHalf / 0.85);
    } else if (uMaskType == 5) {
        d = pr.y;
    } else if (uMaskType == 6) {
        d = abs(pr.y) - (halfH * 0.53);
    }

    float feather = 0.004 + clamp(uMaskFeather, 0.0, 1.0) * 0.65;
    float m = 1.0 - smoothstep(-feather, feather, d);
    if (uMaskInvert == 1) {
        m = 1.0 - m;
    }
    return clamp(m, 0.0, 1.0);
}

vec4 applyColorAdjust(vec4 color, vec2 uv) {
    float brightness = uAdjust0.x;
    float contrast   = uAdjust0.y;
    float saturation = uAdjust0.z;
    float exposure   = uAdjust0.w;
    float warmth     = uAdjust1.x;
    float tint       = uAdjust1.y;
    float highlights = uAdjust1.z;
    float shadows    = uAdjust1.w;
    float sharpness  = uAdjust2.x;
    float vignette   = uAdjust2.y;
    float clarity    = uAdjust2.z;
    float uhd        = uAdjust2.w;

    if (sharpness > 0.001) {
        vec2 ts = uTexelSize;
        vec3 sL = texture(uTex0, clamp(uv - vec2(ts.x, 0.0), vec2(0.0), vec2(1.0))).rgb;
        vec3 sR = texture(uTex0, clamp(uv + vec2(ts.x, 0.0), vec2(0.0), vec2(1.0))).rgb;
        vec3 sD = texture(uTex0, clamp(uv - vec2(0.0, ts.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 sU = texture(uTex0, clamp(uv + vec2(0.0, ts.y), vec2(0.0), vec2(1.0))).rgb;
        color.rgb += (color.rgb * 4.0 - (sL + sR + sD + sU)) * (sharpness * 1.2);
    }

    if (abs(clarity) > 0.001) {
        vec2 cStep = uTexelSize * 2.2;
        vec3 c0 = texture(uTex0, clamp(uv + vec2( cStep.x,  cStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 c1 = texture(uTex0, clamp(uv + vec2(-cStep.x,  cStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 c2 = texture(uTex0, clamp(uv + vec2( cStep.x, -cStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 c3 = texture(uTex0, clamp(uv + vec2(-cStep.x, -cStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 cAvg = (c0 + c1 + c2 + c3) * 0.25;
        float cLuma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
        float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
        vec3 localDetail = clamp(color.rgb - cAvg, vec3(-0.35), vec3(0.35));
        color.rgb += localDetail * (clarity * 0.85 * midWeight);
    }

    if (uhd > 0.001) {
        vec2 ts = uTexelSize;
        vec3 uL = texture(uTex0, clamp(uv - vec2(ts.x, 0.0), vec2(0.0), vec2(1.0))).rgb;
        vec3 uR = texture(uTex0, clamp(uv + vec2(ts.x, 0.0), vec2(0.0), vec2(1.0))).rgb;
        vec3 uD = texture(uTex0, clamp(uv - vec2(0.0, ts.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 uU = texture(uTex0, clamp(uv + vec2(0.0, ts.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 fineDetail = clamp(color.rgb - (uL + uR + uD + uU) * 0.25, vec3(-0.22), vec3(0.22));
        vec2 dStep = ts * 2.0;
        vec3 d0 = texture(uTex0, clamp(uv + vec2( dStep.x,  dStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 d1 = texture(uTex0, clamp(uv + vec2(-dStep.x,  dStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 d2 = texture(uTex0, clamp(uv + vec2( dStep.x, -dStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 d3 = texture(uTex0, clamp(uv + vec2(-dStep.x, -dStep.y), vec2(0.0), vec2(1.0))).rgb;
        vec3 structDetail = clamp(color.rgb - (d0 + d1 + d2 + d3) * 0.25, vec3(-0.20), vec3(0.20));
        color.rgb += fineDetail * (uhd * 1.15) + structDetail * (uhd * 0.42);
        color.rgb = (color.rgb - 0.5) * (1.0 + uhd * 0.14) + 0.5;
        float uhdLuma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
        color.rgb = mix(vec3(uhdLuma), color.rgb, 1.0 + uhd * 0.12);
    }

    if (abs(exposure) > 0.001) {
        color.rgb *= exp2(exposure * 1.2);
    }
    if (abs(brightness) > 0.001) {
        color.rgb += brightness * 0.35;
    }

    if (abs(shadows) > 0.001 || abs(highlights) > 0.001) {
        float luma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
        float clampedLuma = clamp(luma, 0.0, 1.0);
        float shadowW = (1.0 - clampedLuma) * (1.0 - clampedLuma);
        float highW = clampedLuma * clampedLuma;
        color.rgb += (shadows * shadowW + highlights * highW) * 0.35;
    }

    if (abs(contrast) > 0.001) {
        color.rgb = (color.rgb - 0.5) * (1.0 + contrast * 0.85) + 0.5;
    }

    if (abs(saturation) > 0.001) {
        float lumaAfter = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
        color.rgb = mix(vec3(lumaAfter), color.rgb, max(0.0, 1.0 + saturation));
    }

    if (abs(warmth) > 0.001) {
        color.r += warmth * 0.12;
        color.b -= warmth * 0.12;
    }
    if (abs(tint) > 0.001) {
        color.g -= tint * 0.10;
        color.r += tint * 0.05;
        color.b += tint * 0.05;
    }

    if (abs(vignette) > 0.001) {
        float dist = length(uv - vec2(0.5));
        float vig = smoothstep(0.25, 0.85, dist);
        if (vignette > 0.0) {
            color.rgb *= max(0.0, 1.0 - vignette * vig);
        } else {
            color.rgb *= (1.0 + vignette * vig);
        }
    }

    color.rgb = clamp(color.rgb, 0.0, 1.0);
    return color;
}

vec4 evaluateBackground(vec2 screenUv) {
    if (uBgMode == 1) {
        return vec4(uBgParams.rgb, 1.0);
    } else if (uBgMode == 2) {
        vec2 bgNorm = (uBgNormMatrix * vec4(screenUv, 0.0, 1.0)).xy;
        vec2 bgUv = clamp(bgNorm, vec2(0.0), vec2(1.0));
        vec4 blurCol = (uBgTexValid > 0.5)
            ? texture(uTex1, bgUv)
            : texture(uTex0, bgUv);
        float b = clamp(uBgParams.a, 0.01, 1.0);
        if (b < 0.06 && uBgTexValid > 0.5) {
            vec4 sharpCol = texture(uTex0, bgUv);
            float t = clamp((b - 0.01) / 0.05, 0.0, 1.0);
            blurCol = mix(sharpCol, blurCol, t);
        }
        return vec4(blurCol.rgb * 0.88, 1.0);
    } else if (uBgMode == 3) {
        int gIdx = int(uBgParams.r + 0.5);
        vec3 cTop = vec3(0.0);
        vec3 cBot = vec3(0.0);
        if (gIdx == 0)      { cTop = vec3(0.12, 0.05, 0.25); cBot = vec3(0.55, 0.10, 0.45); }
        else if (gIdx == 1) { cTop = vec3(0.05, 0.10, 0.25); cBot = vec3(0.00, 0.50, 0.65); }
        else if (gIdx == 2) { cTop = vec3(0.65, 0.20, 0.10); cBot = vec3(0.25, 0.05, 0.15); }
        else if (gIdx == 3) { cTop = vec3(0.05, 0.20, 0.15); cBot = vec3(0.10, 0.45, 0.40); }
        else if (gIdx == 4) { cTop = vec3(0.10, 0.12, 0.28); cBot = vec3(0.60, 0.25, 0.35); }
        else                { cTop = vec3(0.20, 0.20, 0.22); cBot = vec3(0.04, 0.04, 0.05); }
        // Match TransitionRenderer.kt:380,611 vertical gradient direction on bottom-up UVs
        return vec4(mix(cTop, cBot, screenUv.y), 1.0);
    }
    return vec4(0.0, 0.0, 0.0, 1.0);
}

void main() {
    vec2 fgNorm = (uFgNormMatrix * vec4(vUv, 0.0, 1.0)).xy;
    if (uFlipV > 0.5) {
        fgNorm.y = 1.0 - fgNorm.y;
    }
    bool insideFg = (fgNorm.x >= 0.0 && fgNorm.x <= 1.0 && fgNorm.y >= 0.0 && fgNorm.y <= 1.0);

    vec4 bgCol = evaluateBackground(vUv);
    if (!insideFg) {
        fragColor = bgCol;
        return;
    }

    vec4 fgCol = texture(uTex0, fgNorm);
    fgCol = applyColorAdjust(fgCol, fgNorm);

    float alpha = clamp(fgCol.a * uOpacity, 0.0, 1.0);
    if (uChromaEnabled > 0.5 && uChromaThreshold > 0.001) {
        // Exact TransitionRenderer.kt:432-447 chroma key math (lumaDiff + lumaWeight shadow weighting)
        float y1 = dot(fgCol.rgb, vec3(0.299, 0.587, 0.114));
        float cb1 = (fgCol.b - y1) * 0.564;
        float cr1 = (fgCol.r - y1) * 0.713;

        float yKey = dot(uChromaKeyColor, vec3(0.299, 0.587, 0.114));
        float cbKey = (uChromaKeyColor.b - yKey) * 0.564;
        float crKey = (uChromaKeyColor.r - yKey) * 0.713;

        float chromaDist = length(vec2(cb1 - cbKey, cr1 - crKey));
        float lumaDiff = abs(y1 - yKey);
        float shadowNorm = clamp(uChromaShadow / 0.40, 0.0, 1.0);
        float lumaWeight = mix(0.55, 0.18, shadowNorm);
        float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
        float feather = mix(0.02, 0.14, shadowNorm);
        alpha *= smoothstep(uChromaThreshold, uChromaThreshold + feather, totalDist);
    }

    if (uMaskType > 0) {
        alpha *= evaluateClipMaskAlpha(fgNorm);
    }

    fragColor = vec4(mix(bgCol.rgb, fgCol.rgb, alpha), 1.0);
}
)";

// 4) Dual-Kawase / 5-tap binomial downsample (GaussianBlurPipeline.kt)
constexpr const char* kBlurDown2DFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTex0;
uniform vec2 uTexelSize;
void main() {
    vec2 h = uTexelSize * 0.5;
    vec4 sum = texture(uTex0, vUv) * 0.25;
    sum += texture(uTex0, vUv + vec2(-h.x, -h.y)) * 0.1875;
    sum += texture(uTex0, vUv + vec2( h.x, -h.y)) * 0.1875;
    sum += texture(uTex0, vUv + vec2(-h.x,  h.y)) * 0.1875;
    sum += texture(uTex0, vUv + vec2( h.x,  h.y)) * 0.1875;
    fragColor = sum;
}
)";

// 5) 13-tap linear-sampled separable Gaussian 1D pass (GaussianBlurPipeline.kt)
constexpr const char* kBlurGauss1DFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTex0;
uniform vec2 uDir;
uniform float uWeights[7];
uniform float uOffsets[7];
uniform int uTapCount;
void main() {
    vec4 sum = texture(uTex0, vUv) * uWeights[0];
    for (int i = 1; i < 7; i++) {
        if (i >= uTapCount) break;
        vec2 off = uDir * uOffsets[i];
        sum += (texture(uTex0, vUv + off) + texture(uTex0, vUv - off)) * uWeights[i];
    }
    fragColor = sum;
}
)";

// 6) 8-tap circular tent upsample (GaussianBlurPipeline.kt)
constexpr const char* kBlurUp2DFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTex0;
uniform vec2 uTexelSize;
void main() {
    vec2 o = uTexelSize * 0.5;
    vec4 sum = vec4(0.0);
    sum += texture(uTex0, vUv + vec2(-o.x * 2.0,  0.0));
    sum += texture(uTex0, vUv + vec2( o.x * 2.0,  0.0));
    sum += texture(uTex0, vUv + vec2( 0.0,       -o.y * 2.0));
    sum += texture(uTex0, vUv + vec2( 0.0,        o.y * 2.0));
    sum += texture(uTex0, vUv + vec2(-o.x, -o.y)) * 2.0;
    sum += texture(uTex0, vUv + vec2( o.x, -o.y)) * 2.0;
    sum += texture(uTex0, vUv + vec2(-o.x,  o.y)) * 2.0;
    sum += texture(uTex0, vUv + vec2( o.x,  o.y)) * 2.0;
    fragColor = sum * (1.0 / 12.0);
}
)";

// 7) TransitionBlend: All 9 GLSL transition types (uType 0..8) ported 1-to-1 from TransitionRenderer.kt
constexpr const char* kTransitionBlendFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex0; // Clip A composited FBO
uniform sampler2D uTex1; // Clip B composited FBO
uniform int uType;       // 0..8
uniform float uP;        // Eased transition progress [0..1]

vec4 sA(vec2 uv) { return texture(uTex0, clamp(uv, vec2(0.0), vec2(1.0))); }
vec4 sB(vec2 uv) { return texture(uTex1, clamp(uv, vec2(0.0), vec2(1.0))); }

void main() {
    vec2 uv = vUv;
    vec4 c;
    if (uType == 1) {
        // Crossfade
        c = mix(sA(uv), sB(uv), uP);
    } else if (uType == 2) {
        // Dip to Black
        c = (uP < 0.5) ? sA(uv) * (1.0 - uP * 2.0) : sB(uv) * ((uP - 0.5) * 2.0);
    } else if (uType == 3) {
        // Dip to White
        c = (uP < 0.5) ? mix(sA(uv), vec4(1.0), uP * 2.0) : mix(sB(uv), vec4(1.0), (1.0 - uP) * 2.0);
    } else if (uType == 4) {
        // Slide Left
        if (uv.x > 1.0 - uP) {
            c = sB(vec2(uv.x - (1.0 - uP), uv.y));
        } else {
            c = sA(vec2(uv.x + uP, uv.y));
        }
    } else if (uType == 5) {
        // Slide Right
        if (uv.x < uP) {
            c = sB(vec2(uv.x + (1.0 - uP), uv.y));
        } else {
            c = sA(vec2(uv.x - uP, uv.y));
        }
    } else if (uType == 6) {
        // Zoom In
        float sa = 1.0 + 0.8 * uP;
        c = mix(sA((uv - vec2(0.5)) / sa + vec2(0.5)), sB(uv), uP);
    } else if (uType == 7) {
        // Zoom Out
        float sa = max(0.1, 1.0 - 0.6 * uP);
        c = mix(sA((uv - vec2(0.5)) / sa + vec2(0.5)), sB(uv), uP);
    } else if (uType == 8) {
        // Wipe / Circle (matches TransitionRenderer.kt case 8)
        float feather = 0.05;
        float prog = uP * (1.0 + feather);
        float m = smoothstep(prog - feather, prog, uv.y);
        c = mix(sB(uv), sA(uv), m);
    } else {
        // 0 = Hard Cut
        c = sA(uv);
    }
    fragColor = vec4(c.rgb, 1.0);
}
)";

// 8) GlobalEffectFilter: All 8 Visual Effect presets + All 11 Filter presets (TransitionRenderer.kt 1-to-1)
constexpr const char* kGlobalEffectFilterFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex0;
uniform int uFilterId;
uniform float uFilterIntensity;
uniform int uEffectId;
uniform float uEffectIntensity;
uniform float uTimeSec;

vec2 applyUvEffects(vec2 uv) {
    if (uEffectId == 0 || uEffectIntensity <= 0.001) return uv;
    float eInt = clamp(uEffectIntensity, 0.0, 1.0);
    if (uEffectId == 4) {
        // Pulse / Beat Zoom
        float cycle = mod(uTimeSec, 0.85);
        float p = sin(cycle * 3.14159265 / 0.85);
        float pulse = pow(max(0.0, p), 4.0) * (0.08 * eInt);
        return (uv - vec2(0.5)) / (1.0 + pulse) + vec2(0.5);
    } else if (uEffectId == 5) {
        // Camera Shake
        float sX = sin(uTimeSec * 11.0) * 0.6 + sin(uTimeSec * 23.0) * 0.4;
        float sY = cos(uTimeSec * 13.0) * 0.6 + cos(uTimeSec * 29.0) * 0.4;
        return uv + vec2(sX, sY) * (0.02 * eInt);
    } else if (uEffectId == 8) {
        // Pixelate Mosaic
        float grid = mix(180.0, 20.0, eInt);
        return floor(uv * grid) / grid;
    }
    return uv;
}

vec3 applyFilter(vec3 rgb) {
    if (uFilterId == 0 || uFilterIntensity <= 0.001) return rgb;
    float fInt = clamp(uFilterIntensity, 0.0, 1.0);
    float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    vec3 filtered = rgb;

    if (uFilterId == 1) {
        // Vivid
        vec3 sat = mix(vec3(luma), rgb, 1.45);
        filtered = sat * sat * (3.0 - 2.0 * sat);
    } else if (uFilterId == 2) {
        // Warm
        filtered = rgb * vec3(1.16, 1.05, 0.88) + vec3(0.06, 0.03, 0.0);
    } else if (uFilterId == 3) {
        // Cool
        filtered = rgb * vec3(0.88, 1.02, 1.20) + vec3(0.0, 0.02, 0.08) * (1.0 - luma);
    } else if (uFilterId == 4) {
        // Teal & Orange
        filtered = rgb + vec3(-0.05, 0.08, 0.16) * (1.0 - luma) + vec3(0.18, 0.08, -0.06) * luma;
        filtered = (filtered - 0.5) * 1.15 + 0.5;
    } else if (uFilterId == 5) {
        // Vintage
        vec3 lifted = rgb * 0.88 + vec3(0.08, 0.06, 0.04);
        vec3 sepia = vec3(luma * 1.15, luma * 0.95, luma * 0.78);
        filtered = mix(lifted, sepia, 0.55);
    } else if (uFilterId == 6) {
        // Noir
        float cLuma = smoothstep(0.10, 0.90, luma);
        filtered = vec3(cLuma);
    } else if (uFilterId == 7) {
        // Fade
        vec3 lifted = rgb * 0.80 + vec3(0.14);
        float lLuma = dot(lifted, vec3(0.2126, 0.7152, 0.0722));
        filtered = mix(vec3(lLuma), lifted, 0.70);
    } else if (uFilterId == 8) {
        // Neon
        vec3 neon = vec3(
            rgb.r * 1.30 + 0.12 * (1.0 - rgb.g),
            rgb.g * 0.75,
            rgb.b * 1.40 + 0.15 * (1.0 - rgb.r)
        );
        filtered = mix(rgb, neon, 0.85);
    } else if (uFilterId == 9) {
        // Golden
        filtered = pow(clamp(rgb * vec3(1.25, 1.04, 0.80), 0.0, 1.0), vec3(0.90))
                 + vec3(0.07, 0.04, 0.0) * luma;
    } else if (uFilterId == 10) {
        // Moody
        vec3 crushed = max(vec3(0.0), (rgb - 0.08) / 0.92);
        float cLuma = dot(crushed, vec3(0.2126, 0.7152, 0.0722));
        vec3 desat = mix(vec3(cLuma), crushed, 0.55);
        filtered = pow(clamp(desat, 0.0, 1.0), vec3(1.25));
    } else if (uFilterId == 11) {
        // Pastel
        vec3 soft = (rgb - 0.5) * 0.72 + 0.55;
        filtered = soft * vec3(1.06, 1.03, 1.09) + vec3(0.05, 0.05, 0.06);
    }
    return mix(rgb, clamp(filtered, 0.0, 1.0), fInt);
}

void main() {
    vec2 effUv = clamp(applyUvEffects(vUv), vec2(0.0), vec2(1.0));
    vec4 baseCol = texture(uTex0, effUv);
    vec3 rgb = baseCol.rgb;

    if (uEffectId > 0 && uEffectIntensity > 0.001) {
        float eInt = clamp(uEffectIntensity, 0.0, 1.0);
        if (uEffectId == 1) {
            // RGB Glitch Split
            float splitOffset = 0.025 * eInt;
            float r = texture(uTex0, clamp(effUv + vec2(splitOffset, 0.0), vec2(0.0), vec2(1.0))).r;
            float b = texture(uTex0, clamp(effUv - vec2(splitOffset, 0.0), vec2(0.0), vec2(1.0))).b;
            rgb = vec3(r, rgb.g, b);
        } else if (uEffectId == 2) {
            // Vignette
            float dist = length(effUv - vec2(0.5));
            float vig = smoothstep(0.25, 0.82, dist);
            rgb *= mix(1.0, 1.0 - 0.80 * vig, eInt);
        } else if (uEffectId == 3) {
            // VHS Scanlines
            float scan = sin((effUv.y + uTimeSec * 0.05) * 650.0) * 0.5 + 0.5;
            float lineFactor = clamp(scan * 0.30 + 0.80, 0.0, 1.0);
            vec3 vhs = rgb * lineFactor * vec3(1.06, 1.00, 0.90);
            rgb = mix(rgb, vhs, eInt);
        } else if (uEffectId == 6) {
            // Flash Strobe
            float cycle = mod(uTimeSec, 0.50);
            float f = sin(cycle * 3.14159265 / 0.50);
            float flash = pow(max(0.0, f), 6.0) * eInt;
            rgb = mix(rgb, vec3(1.0), flash * 0.85);
        } else if (uEffectId == 7) {
            // Dream Glow
            float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            float glowWeight = smoothstep(0.35, 0.85, luma);
            vec3 glowCol = rgb + vec3(0.28, 0.22, 0.35) * glowWeight;
            rgb = mix(rgb, glowCol, eInt);
        }
    }

    rgb = applyFilter(rgb);
    fragColor = vec4(clamp(rgb, 0.0, 1.0), baseCol.a);
}
)";

// 9) DisplayBlit: Final fullscreen copy to targetFbo (0 for Preview window, or encoder surface in Phase 4)
// Supports exact 90/180/270 degree rotation matching ExportRotationMath::mapDestinationUvToSourceUv.
constexpr const char* kDisplayBlitFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTex0;
uniform float uFlipY;
uniform int uRotationDeg;
void main() {
    vec2 uv = vUv;
    if (uRotationDeg == 90) {
        uv = vec2(vUv.y, 1.0 - vUv.x);
    } else if (uRotationDeg == 270) {
        uv = vec2(1.0 - vUv.y, vUv.x);
    } else if (uRotationDeg == 180) {
        uv = vec2(1.0 - vUv.x, 1.0 - vUv.y);
    }
    if (uFlipY > 0.5) {
        uv = vec2(uv.x, 1.0 - uv.y);
    }
    fragColor = texture(uTex0, uv);
}
)";

// 9b) DirectClipOes / DirectClip2D: 1-Pass Direct-to-Target Fast Path (skips Normalize + ClipFBO + DisplayBlit)
// Pixel-identical to Normalize -> ClipComposite (neutral color, no chroma/blur) -> DisplayBlit (~3x less bandwidth).
constexpr const char* kDirectClipOesFragEssl3 = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uTex0;
uniform mat4 uStMatrix;
uniform mat4 uFgNormMatrix;
uniform int uBgMode;
uniform vec4 uBgParams;
uniform float uFlipV;
uniform float uFlipY;
uniform float uOpacity;
uniform int uRotationDeg;

vec4 evaluateDirectBg(vec2 screenUv) {
    if (uBgMode == 1) {
        return vec4(uBgParams.rgb, 1.0);
    } else if (uBgMode == 3) {
        int gIdx = int(uBgParams.r + 0.5);
        vec3 cTop = vec3(0.0);
        vec3 cBot = vec3(0.0);
        if (gIdx == 0)      { cTop = vec3(0.12, 0.05, 0.25); cBot = vec3(0.55, 0.10, 0.45); }
        else if (gIdx == 1) { cTop = vec3(0.05, 0.10, 0.25); cBot = vec3(0.00, 0.50, 0.65); }
        else if (gIdx == 2) { cTop = vec3(0.65, 0.20, 0.10); cBot = vec3(0.25, 0.05, 0.15); }
        else if (gIdx == 3) { cTop = vec3(0.05, 0.20, 0.15); cBot = vec3(0.10, 0.45, 0.40); }
        else if (gIdx == 4) { cTop = vec3(0.10, 0.12, 0.28); cBot = vec3(0.60, 0.25, 0.35); }
        else                { cTop = vec3(0.20, 0.20, 0.22); cBot = vec3(0.04, 0.04, 0.05); }
        return vec4(mix(cTop, cBot, screenUv.y), 1.0);
    }
    return vec4(0.0, 0.0, 0.0, 1.0);
}

void main() {
    vec2 screenUv = vUv;
    if (uRotationDeg == 90) {
        screenUv = vec2(vUv.y, 1.0 - vUv.x);
    } else if (uRotationDeg == 270) {
        screenUv = vec2(1.0 - vUv.y, vUv.x);
    } else if (uRotationDeg == 180) {
        screenUv = vec2(1.0 - vUv.x, 1.0 - vUv.y);
    }
    if (uFlipY > 0.5) {
        screenUv = vec2(screenUv.x, 1.0 - screenUv.y);
    }

    vec2 fgNorm = (uFgNormMatrix * vec4(screenUv, 0.0, 1.0)).xy;
    if (uFlipV > 0.5) {
        fgNorm.y = 1.0 - fgNorm.y;
    }
    vec4 bgCol = evaluateDirectBg(screenUv);
    if (fgNorm.x < 0.0 || fgNorm.x > 1.0 || fgNorm.y < 0.0 || fgNorm.y > 1.0) {
        fragColor = bgCol;
        return;
    }

    vec2 stUv = (uStMatrix * vec4(fgNorm, 0.0, 1.0)).xy;
    vec4 fgCol = texture(uTex0, stUv);
    float alpha = clamp(fgCol.a * uOpacity, 0.0, 1.0);
    fragColor = vec4(mix(bgCol.rgb, fgCol.rgb, alpha), 1.0);
}
)";

constexpr const char* kDirectClipOesFragEssl1 = R"(#version 100
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;

uniform samplerExternalOES uTex0;
uniform mat4 uStMatrix;
uniform mat4 uFgNormMatrix;
uniform int uBgMode;
uniform vec4 uBgParams;
uniform float uFlipV;
uniform float uFlipY;
uniform float uOpacity;
uniform int uRotationDeg;

vec4 evaluateDirectBg(vec2 screenUv) {
    if (uBgMode == 1) {
        return vec4(uBgParams.rgb, 1.0);
    } else if (uBgMode == 3) {
        int gIdx = int(uBgParams.r + 0.5);
        vec3 cTop = vec3(0.0);
        vec3 cBot = vec3(0.0);
        if (gIdx == 0)      { cTop = vec3(0.12, 0.05, 0.25); cBot = vec3(0.55, 0.10, 0.45); }
        else if (gIdx == 1) { cTop = vec3(0.05, 0.10, 0.25); cBot = vec3(0.00, 0.50, 0.65); }
        else if (gIdx == 2) { cTop = vec3(0.65, 0.20, 0.10); cBot = vec3(0.25, 0.05, 0.15); }
        else if (gIdx == 3) { cTop = vec3(0.05, 0.20, 0.15); cBot = vec3(0.10, 0.45, 0.40); }
        else if (gIdx == 4) { cTop = vec3(0.10, 0.12, 0.28); cBot = vec3(0.60, 0.25, 0.35); }
        else                { cTop = vec3(0.20, 0.20, 0.22); cBot = vec3(0.04, 0.04, 0.05); }
        return vec4(mix(cTop, cBot, screenUv.y), 1.0);
    }
    return vec4(0.0, 0.0, 0.0, 1.0);
}

void main() {
    vec2 screenUv = vUv;
    if (uRotationDeg == 90) {
        screenUv = vec2(vUv.y, 1.0 - vUv.x);
    } else if (uRotationDeg == 270) {
        screenUv = vec2(1.0 - vUv.y, vUv.x);
    } else if (uRotationDeg == 180) {
        screenUv = vec2(1.0 - vUv.x, 1.0 - vUv.y);
    }
    if (uFlipY > 0.5) {
        screenUv = vec2(screenUv.x, 1.0 - screenUv.y);
    }

    vec2 fgNorm = (uFgNormMatrix * vec4(screenUv, 0.0, 1.0)).xy;
    if (uFlipV > 0.5) {
        fgNorm.y = 1.0 - fgNorm.y;
    }
    vec4 bgCol = evaluateDirectBg(screenUv);
    if (fgNorm.x < 0.0 || fgNorm.x > 1.0 || fgNorm.y < 0.0 || fgNorm.y > 1.0) {
        gl_FragColor = bgCol;
        return;
    }

    vec2 stUv = (uStMatrix * vec4(fgNorm, 0.0, 1.0)).xy;
    vec4 fgCol = texture2D(uTex0, stUv);
    float alpha = clamp(fgCol.a * uOpacity, 0.0, 1.0);
    gl_FragColor = vec4(mix(bgCol.rgb, fgCol.rgb, alpha), 1.0);
}
)";

constexpr const char* kDirectClip2DFragEssl3 = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex0;
uniform mat4 uStMatrix;
uniform mat4 uFgNormMatrix;
uniform int uBgMode;
uniform vec4 uBgParams;
uniform float uFlipV;
uniform float uFlipY;
uniform float uOpacity;
uniform int uRotationDeg;

vec4 evaluateDirectBg(vec2 screenUv) {
    if (uBgMode == 1) {
        return vec4(uBgParams.rgb, 1.0);
    } else if (uBgMode == 3) {
        int gIdx = int(uBgParams.r + 0.5);
        vec3 cTop = vec3(0.0);
        vec3 cBot = vec3(0.0);
        if (gIdx == 0)      { cTop = vec3(0.12, 0.05, 0.25); cBot = vec3(0.55, 0.10, 0.45); }
        else if (gIdx == 1) { cTop = vec3(0.05, 0.10, 0.25); cBot = vec3(0.00, 0.50, 0.65); }
        else if (gIdx == 2) { cTop = vec3(0.65, 0.20, 0.10); cBot = vec3(0.25, 0.05, 0.15); }
        else if (gIdx == 3) { cTop = vec3(0.05, 0.20, 0.15); cBot = vec3(0.10, 0.45, 0.40); }
        else if (gIdx == 4) { cTop = vec3(0.10, 0.12, 0.28); cBot = vec3(0.60, 0.25, 0.35); }
        else                { cTop = vec3(0.20, 0.20, 0.22); cBot = vec3(0.04, 0.04, 0.05); }
        return vec4(mix(cTop, cBot, screenUv.y), 1.0);
    }
    return vec4(0.0, 0.0, 0.0, 1.0);
}

void main() {
    vec2 screenUv = vUv;
    if (uRotationDeg == 90) {
        screenUv = vec2(vUv.y, 1.0 - vUv.x);
    } else if (uRotationDeg == 270) {
        screenUv = vec2(1.0 - vUv.y, vUv.x);
    } else if (uRotationDeg == 180) {
        screenUv = vec2(1.0 - vUv.x, 1.0 - vUv.y);
    }
    if (uFlipY > 0.5) {
        screenUv = vec2(screenUv.x, 1.0 - screenUv.y);
    }

    vec2 fgNorm = (uFgNormMatrix * vec4(screenUv, 0.0, 1.0)).xy;
    if (uFlipV > 0.5) {
        fgNorm.y = 1.0 - fgNorm.y;
    }
    vec4 bgCol = evaluateDirectBg(screenUv);
    if (fgNorm.x < 0.0 || fgNorm.x > 1.0 || fgNorm.y < 0.0 || fgNorm.y > 1.0) {
        fragColor = bgCol;
        return;
    }

    vec2 stUv = (uStMatrix * vec4(fgNorm, 0.0, 1.0)).xy;
    vec4 fgCol = texture(uTex0, stUv);
    float alpha = clamp(fgCol.a * uOpacity, 0.0, 1.0);
    fragColor = vec4(mix(bgCol.rgb, fgCol.rgb, alpha), 1.0);
}
)";

// =========================================================================
// 11-12) Phase 3B Overlay Shaders (Graphic 2D & Video OES):
//   Exact Kotlin parity: MVP transform, Crop, Mask 1..6 (Circle, RoundedRect,
//   Heart, Star5, LinearSplit, MirrorBand), YCbCr Chroma Key + spill suppression,
//   Full 12-parameter Color Adjustments, and Premultiplied Alpha zero-halo blending.
// =========================================================================
constexpr const char* kOverlayMvpVertexEssl3 = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uOverlayMvp;
uniform mat4 uStMatrix;
uniform vec4 uCropBounds;
out vec2 vTexUV;
out vec2 vPreUV;
out vec2 vLocalUV;
out vec2 vScreenUV;
void main() {
    vec4 clipPos = uOverlayMvp * vec4(aPos, 0.0, 1.0);
    gl_Position = clipPos;
    vScreenUV = clipPos.xy * 0.5 + 0.5;
    vLocalUV = aUv;
    float topDownU = mix(uCropBounds.x, uCropBounds.z, aUv.x);
    float topDownV = mix(uCropBounds.y, uCropBounds.w, 1.0 - aUv.y);
    vec2 preUv = vec2(topDownU, 1.0 - topDownV);
    vPreUV = preUv;
    vTexUV = (uStMatrix * vec4(preUv, 0.0, 1.0)).xy;
}
)";

constexpr const char* kOverlayMvpVertexEssl1 = R"(
attribute vec2 aPos;
attribute vec2 aUv;
uniform mat4 uOverlayMvp;
uniform mat4 uStMatrix;
uniform vec4 uCropBounds;
varying vec2 vTexUV;
varying vec2 vPreUV;
varying vec2 vLocalUV;
varying vec2 vScreenUV;
void main() {
    vec4 clipPos = uOverlayMvp * vec4(aPos, 0.0, 1.0);
    gl_Position = clipPos;
    vScreenUV = clipPos.xy * 0.5 + 0.5;
    vLocalUV = aUv;
    float topDownU = mix(uCropBounds.x, uCropBounds.z, aUv.x);
    float topDownV = mix(uCropBounds.y, uCropBounds.w, 1.0 - aUv.y);
    vec2 preUv = vec2(topDownU, 1.0 - topDownV);
    vPreUV = preUv;
    vTexUV = (uStMatrix * vec4(preUv, 0.0, 1.0)).xy;
}
)";

constexpr const char* kOverlayGraphic2DFragEssl3 = R"(#version 300 es
precision highp float;
uniform sampler2D uTex0;
uniform sampler2D uTex1; // Backdrop FBO texture (bound only when uBlendMode > 0)
uniform mat4 uStMatrix;
uniform vec4 uCropBounds;
uniform float uOpacity;
uniform int uPremultiplied;
uniform int uBlendMode;
uniform int uMaskType;
uniform float uMaskFeather;
uniform int uMaskInvert;
uniform vec4 uMaskGeom0; // (centerX, centerY, width, height)
uniform vec2 uMaskGeom1; // (rotationRad, cornerRadius)
uniform int uChromaEnabled;
uniform vec3 uChromaKeyColor;
uniform float uChromaThreshold;
uniform float uChromaShadow;
uniform int uUseClipAdjust;
uniform vec4 uAdjust0;
uniform vec4 uAdjust1;
uniform vec4 uAdjust2;
uniform vec2 uTexelSize;
in vec2 vTexUV;
in vec2 vPreUV;
in vec2 vLocalUV;
in vec2 vScreenUV;
out vec4 fragColor;

float sdHeart(vec2 p) {
    p.y = -p.y + 0.25;
    p.x = abs(p.x) * 1.15;
    if (p.y + p.x > 1.0) {
        return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355;
    }
    vec2 d1 = p - vec2(0.0, 1.0);
    vec2 d2 = p - 0.5 * max(p.x + p.y, 0.0);
    return sqrt(min(dot(d1, d1), dot(d2, d2))) * sign(p.x - p.y);
}

float sdStar5(vec2 p, float r, float rf) {
    const vec2 k1 = vec2(0.809016994375, -0.587785252292);
    const vec2 k2 = vec2(-k1.x, k1.y);
    p.x = abs(p.x);
    p -= 2.0 * max(dot(k1, p), 0.0) * k1;
    p -= 2.0 * max(dot(k2, p), 0.0) * k2;
    p.x = abs(p.x);
    p.y -= r;
    vec2 ba = rf * vec2(-k1.y, k1.x) - vec2(0.0, 1.0);
    float h = clamp(dot(p, ba) / dot(ba, ba), 0.0, r);
    return length(p - ba * h) * sign(p.y * ba.x - p.x * ba.y);
}

float evaluateMaskAlpha(vec2 uv) {
    if (uMaskType <= 0) return 1.0;
    vec2 delta = (uv - vec2(uMaskGeom0.x, 1.0 - uMaskGeom0.y)) * 2.0;
    float rot = uMaskGeom1.x;
    float c = cos(rot);
    float s = sin(rot);
    vec2 pr = vec2(c * delta.x + s * delta.y, -s * delta.x + c * delta.y);

    float halfW = max(uMaskGeom0.z, 0.05);
    float halfH = max(uMaskGeom0.w, 0.05);
    float minHalf = min(halfW, halfH);
    float d = 0.0;

    if (uMaskType == 1) {
        vec2 q = pr / vec2(halfW, halfH);
        d = (length(q) - 1.0) * minHalf;
    } else if (uMaskType == 2) {
        float cr = clamp(uMaskGeom1.y, 0.0, 1.0) * minHalf;
        vec2 q = abs(pr) - (vec2(halfW, halfH) - vec2(cr));
        d = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - cr;
    } else if (uMaskType == 3) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdHeart(q) * (minHalf / 0.85);
    } else if (uMaskType == 4) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdStar5(q, 0.85, 0.45) * (minHalf / 0.85);
    } else if (uMaskType == 5) {
        d = pr.y;
    } else if (uMaskType == 6) {
        d = abs(pr.y) - (halfH * 0.53);
    }

    float feather = 0.004 + clamp(uMaskFeather, 0.0, 1.0) * 0.65;
    float m = 1.0 - smoothstep(-feather, feather, d);
    if (uMaskInvert == 1) {
        m = 1.0 - m;
    }
    return clamp(m, 0.0, 1.0);
}

float softLightChannel(float dst, float src) {
    if (src <= 0.5) {
        return dst - (1.0 - 2.0 * src) * dst * (1.0 - dst);
    }
    float g = (dst <= 0.25)
        ? (((16.0 * dst - 12.0) * dst + 4.0) * dst)
        : sqrt(max(dst, 0.0));
    return dst + (2.0 * src - 1.0) * (g - dst);
}

vec3 applyBlendMode(vec3 dst, vec3 src, int mode) {
    if (mode == 1) {
        return dst * src;
    } else if (mode == 2) {
        return vec3(1.0) - (vec3(1.0) - dst) * (vec3(1.0) - src);
    } else if (mode == 3) {
        return vec3(
            (dst.r < 0.5) ? (2.0 * dst.r * src.r) : (1.0 - 2.0 * (1.0 - dst.r) * (1.0 - src.r)),
            (dst.g < 0.5) ? (2.0 * dst.g * src.g) : (1.0 - 2.0 * (1.0 - dst.g) * (1.0 - src.g)),
            (dst.b < 0.5) ? (2.0 * dst.b * src.b) : (1.0 - 2.0 * (1.0 - dst.b) * (1.0 - src.b))
        );
    } else if (mode == 4) {
        return min(dst + src, vec3(1.0));
    } else if (mode == 5) {
        return min(dst, src);
    } else if (mode == 6) {
        return max(dst, src);
    } else if (mode == 7) {
        return vec3(
            softLightChannel(dst.r, src.r),
            softLightChannel(dst.g, src.g),
            softLightChannel(dst.b, src.b)
        );
    }
    return src;
}

vec3 sample2DAtPre(vec2 preOffset, vec2 preMin, vec2 preMax) {
    vec2 clampedPre = clamp(vPreUV + preOffset, preMin, preMax);
    vec2 uv = (uStMatrix * vec4(clampedPre, 0.0, 1.0)).xy;
    vec4 s = texture(uTex0, uv);
    if (uPremultiplied == 1 && s.a > 0.0001) {
        return clamp(s.rgb / s.a, 0.0, 1.0);
    }
    return s.rgb;
}

void main() {
    vec4 texColor = texture(uTex0, vTexUV);
    float srcAlpha = texColor.a;
    if (srcAlpha <= 0.001 || uOpacity <= 0.001) discard;

    vec3 rgb = (uPremultiplied == 1)
        ? clamp(texColor.rgb / max(srcAlpha, 0.0001), 0.0, 1.0)
        : texColor.rgb;

    float maskAlpha = evaluateMaskAlpha(vLocalUV);

    float chromaAlpha = 1.0;
    if (uChromaEnabled == 1) {
        float ySrc = dot(rgb, vec3(0.299, 0.587, 0.114));
        float cbSrc = (rgb.b - ySrc) * 0.564;
        float crSrc = (rgb.r - ySrc) * 0.713;

        float yKey = dot(uChromaKeyColor, vec3(0.299, 0.587, 0.114));
        float cbKey = (uChromaKeyColor.b - yKey) * 0.564;
        float crKey = (uChromaKeyColor.r - yKey) * 0.713;

        float chromaDist = distance(vec2(cbSrc, crSrc), vec2(cbKey, crKey));
        float lumaDiff = abs(ySrc - yKey);
        float shadowNorm = clamp(uChromaShadow / 0.40, 0.0, 1.0);
        float lumaWeight = mix(0.55, 0.18, shadowNorm);
        float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
        float feather = mix(0.02, 0.14, shadowNorm);
        chromaAlpha = smoothstep(uChromaThreshold, uChromaThreshold + feather, totalDist);

        // Spill suppression along keyed fringe
        float spillAmt = (1.0 - smoothstep(uChromaThreshold, uChromaThreshold + feather * 2.2, totalDist)) * 0.55;
        if (spillAmt > 0.001) {
            rgb = mix(rgb, vec3(ySrc), spillAmt);
        }
    }

    float finalAlpha = clamp(srcAlpha * uOpacity * maskAlpha * chromaAlpha, 0.0, 1.0);
    if (finalAlpha <= 0.001) discard;

    if (uUseClipAdjust == 1) {
        vec2 preMin = vec2(min(uCropBounds.x, uCropBounds.z), 1.0 - max(uCropBounds.y, uCropBounds.w));
        vec2 preMax = vec2(max(uCropBounds.x, uCropBounds.z), 1.0 - min(uCropBounds.y, uCropBounds.w));
        float cBrightness = uAdjust0.x;
        float cContrast = uAdjust0.y;
        float cSaturation = uAdjust0.z;
        float cExposure = uAdjust0.w;
        float cWarmth = uAdjust1.x;
        float cTint = uAdjust1.y;
        float cHighlights = uAdjust1.z;
        float cShadows = uAdjust1.w;
        float cSharpness = uAdjust2.x;
        float cVignette = uAdjust2.y;
        float cClarity = uAdjust2.z;
        float cUhd = uAdjust2.w;

        if (abs(cSharpness) > 0.001) {
            vec3 blur4 = (
                sample2DAtPre(vec2( uTexelSize.x, 0.0), preMin, preMax) +
                sample2DAtPre(vec2(-uTexelSize.x, 0.0), preMin, preMax) +
                sample2DAtPre(vec2(0.0,  uTexelSize.y), preMin, preMax) +
                sample2DAtPre(vec2(0.0, -uTexelSize.y), preMin, preMax)
            ) * 0.25;
            rgb += (rgb - blur4) * (cSharpness * 1.4);
        }
        if (abs(cClarity) > 0.001) {
            vec2 cStep = uTexelSize * 2.2;
            vec3 cAvg = (
                sample2DAtPre(vec2( cStep.x,  cStep.y), preMin, preMax) +
                sample2DAtPre(vec2(-cStep.x,  cStep.y), preMin, preMax) +
                sample2DAtPre(vec2( cStep.x, -cStep.y), preMin, preMax) +
                sample2DAtPre(vec2(-cStep.x, -cStep.y), preMin, preMax)
            ) * 0.25;
            float cLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
            rgb += clamp(rgb - cAvg, -0.35, 0.35) * (cClarity * 0.85 * midWeight);
        }
        if (cUhd > 0.001) {
            vec3 fineAvg = (
                sample2DAtPre(vec2(-uTexelSize.x, 0.0), preMin, preMax) +
                sample2DAtPre(vec2( uTexelSize.x, 0.0), preMin, preMax) +
                sample2DAtPre(vec2(0.0, -uTexelSize.y), preMin, preMax) +
                sample2DAtPre(vec2(0.0,  uTexelSize.y), preMin, preMax)
            ) * 0.25;
            vec3 fineDetail = clamp(rgb - fineAvg, -0.22, 0.22);
            vec2 s2 = uTexelSize * 2.0;
            vec3 wideAvg = (
                sample2DAtPre(vec2( s2.x,  s2.y), preMin, preMax) +
                sample2DAtPre(vec2(-s2.x,  s2.y), preMin, preMax) +
                sample2DAtPre(vec2( s2.x, -s2.y), preMin, preMax) +
                sample2DAtPre(vec2(-s2.x, -s2.y), preMin, preMax)
            ) * 0.25;
            vec3 structDetail = clamp(rgb - wideAvg, -0.20, 0.20);
            rgb += fineDetail * (cUhd * 1.15) + structDetail * (cUhd * 0.42);
            rgb = (rgb - 0.5) * (1.0 + cUhd * 0.14) + 0.5;
            float uLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            rgb = mix(vec3(uLuma), rgb, 1.0 + cUhd * 0.12);
        }

        rgb *= exp2(cExposure * 1.2);
        rgb += cBrightness * 0.35;
        float l2 = clamp(dot(rgb, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        float shW = (1.0 - l2) * (1.0 - l2);
        float hiW = l2 * l2;
        rgb += (cShadows * shW + cHighlights * hiW) * 0.35;
        rgb = (rgb - 0.5) * (1.0 + cContrast * 0.85) + 0.5;
        float la = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        rgb = mix(vec3(la), rgb, max(0.0, 1.0 + cSaturation));
        rgb.r += cWarmth * 0.12 + cTint * 0.05;
        rgb.g -= cTint * 0.10;
        rgb.b += -cWarmth * 0.12 + cTint * 0.05;
        float dist = length(vLocalUV - vec2(0.5, 0.5));
        float vigFactor = smoothstep(0.25, 0.85, dist);
        if (cVignette > 0.0) {
            rgb *= max(0.0, 1.0 - cVignette * vigFactor);
        } else if (cVignette < 0.0) {
            rgb *= (1.0 + cVignette * vigFactor);
        }
        rgb = clamp(rgb, 0.0, 1.0);
    }

    if (uBlendMode > 0) {
        vec4 dstCol = texture(uTex1, clamp(vScreenUV, vec2(0.0), vec2(1.0)));
        vec3 dstRgb = (dstCol.a > 0.0001) ? clamp(dstCol.rgb / dstCol.a, 0.0, 1.0) : dstCol.rgb;
        vec3 blended = clamp(applyBlendMode(dstRgb, rgb, uBlendMode), 0.0, 1.0);
        vec3 outRgb = mix(dstRgb, blended, finalAlpha);
        float outAlpha = clamp(dstCol.a + finalAlpha * (1.0 - dstCol.a), 0.0, 1.0);
        fragColor = vec4(outRgb, outAlpha);
    } else {
        // Output premultiplied RGBA for clean GL_ONE / GL_ONE_MINUS_SRC_ALPHA compositing (zero dark halos)
        fragColor = vec4(rgb * finalAlpha, finalAlpha);
    }
}
)";

constexpr const char* kOverlayVideoOesFragEssl3 = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex0;
uniform sampler2D uTex1; // Backdrop FBO texture (bound only when uBlendMode > 0)
uniform mat4 uStMatrix;
uniform vec4 uCropBounds;
uniform float uOpacity;
uniform int uBlendMode;
uniform int uMaskType;
uniform float uMaskFeather;
uniform int uMaskInvert;
uniform vec4 uMaskGeom0; // (centerX, centerY, width, height)
uniform vec2 uMaskGeom1; // (rotationRad, cornerRadius)
uniform int uChromaEnabled;
uniform vec3 uChromaKeyColor;
uniform float uChromaThreshold;
uniform float uChromaShadow;
uniform int uUseClipAdjust;
uniform vec4 uAdjust0;
uniform vec4 uAdjust1;
uniform vec4 uAdjust2;
uniform vec2 uTexelSize;
in vec2 vTexUV;
in vec2 vPreUV;
in vec2 vLocalUV;
in vec2 vScreenUV;
out vec4 fragColor;

float sdHeart(vec2 p) {
    p.y = -p.y + 0.25;
    p.x = abs(p.x) * 1.15;
    if (p.y + p.x > 1.0) {
        return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355;
    }
    vec2 d1 = p - vec2(0.0, 1.0);
    vec2 d2 = p - 0.5 * max(p.x + p.y, 0.0);
    return sqrt(min(dot(d1, d1), dot(d2, d2))) * sign(p.x - p.y);
}

float sdStar5(vec2 p, float r, float rf) {
    const vec2 k1 = vec2(0.809016994375, -0.587785252292);
    const vec2 k2 = vec2(-k1.x, k1.y);
    p.x = abs(p.x);
    p -= 2.0 * max(dot(k1, p), 0.0) * k1;
    p -= 2.0 * max(dot(k2, p), 0.0) * k2;
    p.x = abs(p.x);
    p.y -= r;
    vec2 ba = rf * vec2(-k1.y, k1.x) - vec2(0.0, 1.0);
    float h = clamp(dot(p, ba) / dot(ba, ba), 0.0, r);
    return length(p - ba * h) * sign(p.y * ba.x - p.x * ba.y);
}

float evaluateMaskAlpha(vec2 uv) {
    if (uMaskType <= 0) return 1.0;
    vec2 delta = (uv - vec2(uMaskGeom0.x, 1.0 - uMaskGeom0.y)) * 2.0;
    float rot = uMaskGeom1.x;
    float c = cos(rot);
    float s = sin(rot);
    vec2 pr = vec2(c * delta.x + s * delta.y, -s * delta.x + c * delta.y);

    float halfW = max(uMaskGeom0.z, 0.05);
    float halfH = max(uMaskGeom0.w, 0.05);
    float minHalf = min(halfW, halfH);
    float d = 0.0;

    if (uMaskType == 1) {
        vec2 q = pr / vec2(halfW, halfH);
        d = (length(q) - 1.0) * minHalf;
    } else if (uMaskType == 2) {
        float cr = clamp(uMaskGeom1.y, 0.0, 1.0) * minHalf;
        vec2 q = abs(pr) - (vec2(halfW, halfH) - vec2(cr));
        d = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - cr;
    } else if (uMaskType == 3) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdHeart(q) * (minHalf / 0.85);
    } else if (uMaskType == 4) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdStar5(q, 0.85, 0.45) * (minHalf / 0.85);
    } else if (uMaskType == 5) {
        d = pr.y;
    } else if (uMaskType == 6) {
        d = abs(pr.y) - (halfH * 0.53);
    }

    float feather = 0.004 + clamp(uMaskFeather, 0.0, 1.0) * 0.65;
    float m = 1.0 - smoothstep(-feather, feather, d);
    if (uMaskInvert == 1) {
        m = 1.0 - m;
    }
    return clamp(m, 0.0, 1.0);
}

float softLightChannel(float dst, float src) {
    if (src <= 0.5) {
        return dst - (1.0 - 2.0 * src) * dst * (1.0 - dst);
    }
    float g = (dst <= 0.25)
        ? (((16.0 * dst - 12.0) * dst + 4.0) * dst)
        : sqrt(max(dst, 0.0));
    return dst + (2.0 * src - 1.0) * (g - dst);
}

vec3 applyBlendMode(vec3 dst, vec3 src, int mode) {
    if (mode == 1) {
        return dst * src;
    } else if (mode == 2) {
        return vec3(1.0) - (vec3(1.0) - dst) * (vec3(1.0) - src);
    } else if (mode == 3) {
        return vec3(
            (dst.r < 0.5) ? (2.0 * dst.r * src.r) : (1.0 - 2.0 * (1.0 - dst.r) * (1.0 - src.r)),
            (dst.g < 0.5) ? (2.0 * dst.g * src.g) : (1.0 - 2.0 * (1.0 - dst.g) * (1.0 - src.g)),
            (dst.b < 0.5) ? (2.0 * dst.b * src.b) : (1.0 - 2.0 * (1.0 - dst.b) * (1.0 - src.b))
        );
    } else if (mode == 4) {
        return min(dst + src, vec3(1.0));
    } else if (mode == 5) {
        return min(dst, src);
    } else if (mode == 6) {
        return max(dst, src);
    } else if (mode == 7) {
        return vec3(
            softLightChannel(dst.r, src.r),
            softLightChannel(dst.g, src.g),
            softLightChannel(dst.b, src.b)
        );
    }
    return src;
}

vec3 sampleOesAtPre(vec2 preOffset, vec2 preMin, vec2 preMax) {
    vec2 clampedPre = clamp(vPreUV + preOffset, preMin, preMax);
    vec2 uv = (uStMatrix * vec4(clampedPre, 0.0, 1.0)).xy;
    return texture(uTex0, uv).rgb;
}

void main() {
    vec4 texColor = texture(uTex0, vTexUV);
    if (texColor.a <= 0.001 || uOpacity <= 0.001) discard;
    vec3 rgb = texColor.rgb;

    float maskAlpha = evaluateMaskAlpha(vLocalUV);

    float chromaAlpha = 1.0;
    if (uChromaEnabled == 1) {
        float ySrc = dot(rgb, vec3(0.299, 0.587, 0.114));
        float cbSrc = (rgb.b - ySrc) * 0.564;
        float crSrc = (rgb.r - ySrc) * 0.713;

        float yKey = dot(uChromaKeyColor, vec3(0.299, 0.587, 0.114));
        float cbKey = (uChromaKeyColor.b - yKey) * 0.564;
        float crKey = (uChromaKeyColor.r - yKey) * 0.713;

        float chromaDist = distance(vec2(cbSrc, crSrc), vec2(cbKey, crKey));
        float lumaDiff = abs(ySrc - yKey);
        float shadowNorm = clamp(uChromaShadow / 0.40, 0.0, 1.0);
        float lumaWeight = mix(0.55, 0.18, shadowNorm);
        float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
        float feather = mix(0.02, 0.14, shadowNorm);
        chromaAlpha = smoothstep(uChromaThreshold, uChromaThreshold + feather, totalDist);

        float spillAmt = (1.0 - smoothstep(uChromaThreshold, uChromaThreshold + feather * 2.2, totalDist)) * 0.55;
        if (spillAmt > 0.001) {
            rgb = mix(rgb, vec3(ySrc), spillAmt);
        }
    }

    float finalAlpha = clamp(texColor.a * uOpacity * maskAlpha * chromaAlpha, 0.0, 1.0);
    if (finalAlpha <= 0.001) discard;

    if (uUseClipAdjust == 1) {
        vec2 preMin = vec2(min(uCropBounds.x, uCropBounds.z), 1.0 - max(uCropBounds.y, uCropBounds.w));
        vec2 preMax = vec2(max(uCropBounds.x, uCropBounds.z), 1.0 - min(uCropBounds.y, uCropBounds.w));
        float cBrightness = uAdjust0.x;
        float cContrast = uAdjust0.y;
        float cSaturation = uAdjust0.z;
        float cExposure = uAdjust0.w;
        float cWarmth = uAdjust1.x;
        float cTint = uAdjust1.y;
        float cHighlights = uAdjust1.z;
        float cShadows = uAdjust1.w;
        float cSharpness = uAdjust2.x;
        float cVignette = uAdjust2.y;
        float cClarity = uAdjust2.z;
        float cUhd = uAdjust2.w;

        if (abs(cSharpness) > 0.001) {
            vec3 blur4 = (
                sampleOesAtPre(vec2( uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2(-uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2(0.0,  uTexelSize.y), preMin, preMax) +
                sampleOesAtPre(vec2(0.0, -uTexelSize.y), preMin, preMax)
            ) * 0.25;
            rgb += (rgb - blur4) * (cSharpness * 1.4);
        }
        if (abs(cClarity) > 0.001) {
            vec2 cStep = uTexelSize * 2.2;
            vec3 cAvg = (
                sampleOesAtPre(vec2( cStep.x,  cStep.y), preMin, preMax) +
                sampleOesAtPre(vec2(-cStep.x,  cStep.y), preMin, preMax) +
                sampleOesAtPre(vec2( cStep.x, -cStep.y), preMin, preMax) +
                sampleOesAtPre(vec2(-cStep.x, -cStep.y), preMin, preMax)
            ) * 0.25;
            float cLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
            rgb += clamp(rgb - cAvg, -0.35, 0.35) * (cClarity * 0.85 * midWeight);
        }
        if (cUhd > 0.001) {
            vec3 fineAvg = (
                sampleOesAtPre(vec2(-uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2( uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2(0.0, -uTexelSize.y), preMin, preMax) +
                sampleOesAtPre(vec2(0.0,  uTexelSize.y), preMin, preMax)
            ) * 0.25;
            vec3 fineDetail = clamp(rgb - fineAvg, -0.22, 0.22);
            vec2 s2 = uTexelSize * 2.0;
            vec3 wideAvg = (
                sampleOesAtPre(vec2( s2.x,  s2.y), preMin, preMax) +
                sampleOesAtPre(vec2(-s2.x,  s2.y), preMin, preMax) +
                sampleOesAtPre(vec2( s2.x, -s2.y), preMin, preMax) +
                sampleOesAtPre(vec2(-s2.x, -s2.y), preMin, preMax)
            ) * 0.25;
            vec3 structDetail = clamp(rgb - wideAvg, -0.20, 0.20);
            rgb += fineDetail * (cUhd * 1.15) + structDetail * (cUhd * 0.42);
            rgb = (rgb - 0.5) * (1.0 + cUhd * 0.14) + 0.5;
            float uLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            rgb = mix(vec3(uLuma), rgb, 1.0 + cUhd * 0.12);
        }

        rgb *= exp2(cExposure * 1.2);
        rgb += cBrightness * 0.35;
        float l2 = clamp(dot(rgb, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        float shW = (1.0 - l2) * (1.0 - l2);
        float hiW = l2 * l2;
        rgb += (cShadows * shW + cHighlights * hiW) * 0.35;
        rgb = (rgb - 0.5) * (1.0 + cContrast * 0.85) + 0.5;
        float la = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        rgb = mix(vec3(la), rgb, max(0.0, 1.0 + cSaturation));
        rgb.r += cWarmth * 0.12 + cTint * 0.05;
        rgb.g -= cTint * 0.10;
        rgb.b += -cWarmth * 0.12 + cTint * 0.05;
        float dist = length(vLocalUV - vec2(0.5, 0.5));
        float vigFactor = smoothstep(0.25, 0.85, dist);
        if (cVignette > 0.0) {
            rgb *= max(0.0, 1.0 - cVignette * vigFactor);
        } else if (cVignette < 0.0) {
            rgb *= (1.0 + cVignette * vigFactor);
        }
        rgb = clamp(rgb, 0.0, 1.0);
    }

    if (uBlendMode > 0) {
        vec4 dstCol = texture(uTex1, clamp(vScreenUV, vec2(0.0), vec2(1.0)));
        vec3 dstRgb = (dstCol.a > 0.0001) ? clamp(dstCol.rgb / dstCol.a, 0.0, 1.0) : dstCol.rgb;
        vec3 blended = clamp(applyBlendMode(dstRgb, rgb, uBlendMode), 0.0, 1.0);
        vec3 outRgb = mix(dstRgb, blended, finalAlpha);
        float outAlpha = clamp(dstCol.a + finalAlpha * (1.0 - dstCol.a), 0.0, 1.0);
        fragColor = vec4(outRgb, outAlpha);
    } else {
        fragColor = vec4(rgb * finalAlpha, finalAlpha);
    }
}
)";

constexpr const char* kOverlayVideoOesFragEssl1 = R"(
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES uTex0;
uniform sampler2D uTex1;
uniform mat4 uStMatrix;
uniform vec4 uCropBounds;
uniform float uOpacity;
uniform int uBlendMode;
uniform int uMaskType;
uniform float uMaskFeather;
uniform int uMaskInvert;
uniform vec4 uMaskGeom0;
uniform vec2 uMaskGeom1;
uniform int uChromaEnabled;
uniform vec3 uChromaKeyColor;
uniform float uChromaThreshold;
uniform float uChromaShadow;
uniform int uUseClipAdjust;
uniform vec4 uAdjust0;
uniform vec4 uAdjust1;
uniform vec4 uAdjust2;
uniform vec2 uTexelSize;
varying vec2 vTexUV;
varying vec2 vPreUV;
varying vec2 vLocalUV;
varying vec2 vScreenUV;

float sdHeart(vec2 p) {
    p.y = -p.y + 0.25;
    p.x = abs(p.x) * 1.15;
    if (p.y + p.x > 1.0) {
        return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355;
    }
    vec2 d1 = p - vec2(0.0, 1.0);
    vec2 d2 = p - 0.5 * max(p.x + p.y, 0.0);
    return sqrt(min(dot(d1, d1), dot(d2, d2))) * sign(p.x - p.y);
}

float sdStar5(vec2 p, float r, float rf) {
    vec2 k1 = vec2(0.809016994375, -0.587785252292);
    vec2 k2 = vec2(-k1.x, k1.y);
    p.x = abs(p.x);
    p -= 2.0 * max(dot(k1, p), 0.0) * k1;
    p -= 2.0 * max(dot(k2, p), 0.0) * k2;
    p.x = abs(p.x);
    p.y -= r;
    vec2 ba = rf * vec2(-k1.y, k1.x) - vec2(0.0, 1.0);
    float h = clamp(dot(p, ba) / dot(ba, ba), 0.0, r);
    return length(p - ba * h) * sign(p.y * ba.x - p.x * ba.y);
}

float evaluateMaskAlpha(vec2 uv) {
    if (uMaskType <= 0) return 1.0;
    vec2 delta = (uv - vec2(uMaskGeom0.x, 1.0 - uMaskGeom0.y)) * 2.0;
    float rot = uMaskGeom1.x;
    float c = cos(rot);
    float s = sin(rot);
    vec2 pr = vec2(c * delta.x + s * delta.y, -s * delta.x + c * delta.y);

    float halfW = max(uMaskGeom0.z, 0.05);
    float halfH = max(uMaskGeom0.w, 0.05);
    float minHalf = min(halfW, halfH);
    float d = 0.0;

    if (uMaskType == 1) {
        vec2 q = pr / vec2(halfW, halfH);
        d = (length(q) - 1.0) * minHalf;
    } else if (uMaskType == 2) {
        float cr = clamp(uMaskGeom1.y, 0.0, 1.0) * minHalf;
        vec2 q = abs(pr) - (vec2(halfW, halfH) - vec2(cr));
        d = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - cr;
    } else if (uMaskType == 3) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdHeart(q) * (minHalf / 0.85);
    } else if (uMaskType == 4) {
        vec2 q = (pr / vec2(halfW, halfH)) * 0.85;
        d = sdStar5(q, 0.85, 0.45) * (minHalf / 0.85);
    } else if (uMaskType == 5) {
        d = pr.y;
    } else if (uMaskType == 6) {
        d = abs(pr.y) - (halfH * 0.53);
    }

    float feather = 0.004 + clamp(uMaskFeather, 0.0, 1.0) * 0.65;
    float m = 1.0 - smoothstep(-feather, feather, d);
    if (uMaskInvert == 1) {
        m = 1.0 - m;
    }
    return clamp(m, 0.0, 1.0);
}

float softLightChannel(float dst, float src) {
    if (src <= 0.5) {
        return dst - (1.0 - 2.0 * src) * dst * (1.0 - dst);
    }
    float g = (dst <= 0.25)
        ? (((16.0 * dst - 12.0) * dst + 4.0) * dst)
        : sqrt(max(dst, 0.0));
    return dst + (2.0 * src - 1.0) * (g - dst);
}

vec3 applyBlendMode(vec3 dst, vec3 src, int mode) {
    if (mode == 1) {
        return dst * src;
    } else if (mode == 2) {
        return vec3(1.0) - (vec3(1.0) - dst) * (vec3(1.0) - src);
    } else if (mode == 3) {
        return vec3(
            (dst.r < 0.5) ? (2.0 * dst.r * src.r) : (1.0 - 2.0 * (1.0 - dst.r) * (1.0 - src.r)),
            (dst.g < 0.5) ? (2.0 * dst.g * src.g) : (1.0 - 2.0 * (1.0 - dst.g) * (1.0 - src.g)),
            (dst.b < 0.5) ? (2.0 * dst.b * src.b) : (1.0 - 2.0 * (1.0 - dst.b) * (1.0 - src.b))
        );
    } else if (mode == 4) {
        return min(dst + src, vec3(1.0));
    } else if (mode == 5) {
        return min(dst, src);
    } else if (mode == 6) {
        return max(dst, src);
    } else if (mode == 7) {
        return vec3(
            softLightChannel(dst.r, src.r),
            softLightChannel(dst.g, src.g),
            softLightChannel(dst.b, src.b)
        );
    }
    return src;
}

vec3 sampleOesAtPre(vec2 preOffset, vec2 preMin, vec2 preMax) {
    vec2 clampedPre = clamp(vPreUV + preOffset, preMin, preMax);
    vec2 uv = (uStMatrix * vec4(clampedPre, 0.0, 1.0)).xy;
    return texture2D(uTex0, uv).rgb;
}

void main() {
    vec4 texColor = texture2D(uTex0, vTexUV);
    if (texColor.a <= 0.001 || uOpacity <= 0.001) discard;
    vec3 rgb = texColor.rgb;

    float maskAlpha = evaluateMaskAlpha(vLocalUV);

    float chromaAlpha = 1.0;
    if (uChromaEnabled == 1) {
        float ySrc = dot(rgb, vec3(0.299, 0.587, 0.114));
        float cbSrc = (rgb.b - ySrc) * 0.564;
        float crSrc = (rgb.r - ySrc) * 0.713;
        float yKey = dot(uChromaKeyColor, vec3(0.299, 0.587, 0.114));
        float cbKey = (uChromaKeyColor.b - yKey) * 0.564;
        float crKey = (uChromaKeyColor.r - yKey) * 0.713;
        float chromaDist = distance(vec2(cbSrc, crSrc), vec2(cbKey, crKey));
        float lumaDiff = abs(ySrc - yKey);
        float shadowNorm = clamp(uChromaShadow / 0.40, 0.0, 1.0);
        float lumaWeight = mix(0.55, 0.18, shadowNorm);
        float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
        float feather = mix(0.02, 0.14, shadowNorm);
        chromaAlpha = smoothstep(uChromaThreshold, uChromaThreshold + feather, totalDist);

        float spillAmt = (1.0 - smoothstep(uChromaThreshold, uChromaThreshold + feather * 2.2, totalDist)) * 0.55;
        if (spillAmt > 0.001) {
            rgb = mix(rgb, vec3(ySrc), spillAmt);
        }
    }

    float finalAlpha = clamp(texColor.a * uOpacity * maskAlpha * chromaAlpha, 0.0, 1.0);
    if (finalAlpha <= 0.001) discard;

    if (uUseClipAdjust == 1) {
        vec2 preMin = vec2(min(uCropBounds.x, uCropBounds.z), 1.0 - max(uCropBounds.y, uCropBounds.w));
        vec2 preMax = vec2(max(uCropBounds.x, uCropBounds.z), 1.0 - min(uCropBounds.y, uCropBounds.w));
        float cBrightness = uAdjust0.x;
        float cContrast = uAdjust0.y;
        float cSaturation = uAdjust0.z;
        float cExposure = uAdjust0.w;
        float cWarmth = uAdjust1.x;
        float cTint = uAdjust1.y;
        float cHighlights = uAdjust1.z;
        float cShadows = uAdjust1.w;
        float cSharpness = uAdjust2.x;
        float cVignette = uAdjust2.y;
        float cClarity = uAdjust2.z;
        float cUhd = uAdjust2.w;

        if (abs(cSharpness) > 0.001) {
            vec3 blur4 = (
                sampleOesAtPre(vec2( uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2(-uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2(0.0,  uTexelSize.y), preMin, preMax) +
                sampleOesAtPre(vec2(0.0, -uTexelSize.y), preMin, preMax)
            ) * 0.25;
            rgb += (rgb - blur4) * (cSharpness * 1.4);
        }
        if (abs(cClarity) > 0.001) {
            vec2 cStep = uTexelSize * 2.2;
            vec3 cAvg = (
                sampleOesAtPre(vec2( cStep.x,  cStep.y), preMin, preMax) +
                sampleOesAtPre(vec2(-cStep.x,  cStep.y), preMin, preMax) +
                sampleOesAtPre(vec2( cStep.x, -cStep.y), preMin, preMax) +
                sampleOesAtPre(vec2(-cStep.x, -cStep.y), preMin, preMax)
            ) * 0.25;
            float cLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
            rgb += clamp(rgb - cAvg, -0.35, 0.35) * (cClarity * 0.85 * midWeight);
        }
        if (cUhd > 0.001) {
            vec3 fineAvg = (
                sampleOesAtPre(vec2(-uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2( uTexelSize.x, 0.0), preMin, preMax) +
                sampleOesAtPre(vec2(0.0, -uTexelSize.y), preMin, preMax) +
                sampleOesAtPre(vec2(0.0,  uTexelSize.y), preMin, preMax)
            ) * 0.25;
            vec3 fineDetail = clamp(rgb - fineAvg, -0.22, 0.22);
            vec2 s2 = uTexelSize * 2.0;
            vec3 wideAvg = (
                sampleOesAtPre(vec2( s2.x,  s2.y), preMin, preMax) +
                sampleOesAtPre(vec2(-s2.x,  s2.y), preMin, preMax) +
                sampleOesAtPre(vec2( s2.x, -s2.y), preMin, preMax) +
                sampleOesAtPre(vec2(-s2.x, -s2.y), preMin, preMax)
            ) * 0.25;
            vec3 structDetail = clamp(rgb - wideAvg, -0.20, 0.20);
            rgb += fineDetail * (cUhd * 1.15) + structDetail * (cUhd * 0.42);
            rgb = (rgb - 0.5) * (1.0 + cUhd * 0.14) + 0.5;
            float uLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            rgb = mix(vec3(uLuma), rgb, 1.0 + cUhd * 0.12);
        }

        rgb *= exp2(cExposure * 1.2);
        rgb += cBrightness * 0.35;
        float l2 = clamp(dot(rgb, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        float shW = (1.0 - l2) * (1.0 - l2);
        float hiW = l2 * l2;
        rgb += (cShadows * shW + cHighlights * hiW) * 0.35;
        rgb = (rgb - 0.5) * (1.0 + cContrast * 0.85) + 0.5;
        float la = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        rgb = mix(vec3(la), rgb, max(0.0, 1.0 + cSaturation));
        rgb.r += cWarmth * 0.12 + cTint * 0.05;
        rgb.g -= cTint * 0.10;
        rgb.b += -cWarmth * 0.12 + cTint * 0.05;
        float dist = length(vLocalUV - vec2(0.5, 0.5));
        float vigFactor = smoothstep(0.25, 0.85, dist);
        if (cVignette > 0.0) {
            rgb *= max(0.0, 1.0 - cVignette * vigFactor);
        } else if (cVignette < 0.0) {
            rgb *= (1.0 + cVignette * vigFactor);
        }
        rgb = clamp(rgb, 0.0, 1.0);
    }

    if (uBlendMode > 0) {
        vec4 dstCol = texture2D(uTex1, clamp(vScreenUV, vec2(0.0), vec2(1.0)));
        vec3 dstRgb = (dstCol.a > 0.0001) ? clamp(dstCol.rgb / dstCol.a, 0.0, 1.0) : dstCol.rgb;
        vec3 blended = clamp(applyBlendMode(dstRgb, rgb, uBlendMode), 0.0, 1.0);
        vec3 outRgb = mix(dstRgb, blended, finalAlpha);
        float outAlpha = clamp(dstCol.a + finalAlpha * (1.0 - dstCol.a), 0.0, 1.0);
        gl_FragColor = vec4(outRgb, outAlpha);
    } else {
        gl_FragColor = vec4(rgb * finalAlpha, finalAlpha);
    }
}
)";

// =========================================================================
// 12) Phase 3B Mosaic / Privacy Blur Region Shader (exact styles 0..7 parity)
//     Samples underlying 2D composite FBO (uTex0) and optional blurred FBO (uTex1).
// =========================================================================
constexpr const char* kMosaicRegionVertexEssl3 = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uOverlayMvp;
out vec2 vScreenUV;
out vec2 vLocalUV;
void main() {
    vec4 clipPos = uOverlayMvp * vec4(aPos, 0.0, 1.0);
    gl_Position = clipPos;
    vScreenUV = clipPos.xy * 0.5 + 0.5;
    vLocalUV = aUv;
}
)";

constexpr const char* kMosaicRegionFragEssl3 = R"(#version 300 es
precision highp float;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform int uUseBlurTex;
uniform int uMosaicStyle;
uniform float uMosaicIntensity;
uniform float uMosaicFeather;
uniform float uOpacity;
uniform vec2 uTexelSize;
in vec2 vScreenUV;
in vec2 vLocalUV;
out vec4 fragColor;

void main() {
    vec2 su = clamp(vScreenUV, vec2(0.001), vec2(0.999));
    vec3 color = vec3(0.0);

    if (uMosaicStyle == 0) {
        // Style 0: Classic Pixelate Grid
        float blockSpan = max(0.005, uMosaicIntensity * 0.06);
        float aspect = uTexelSize.y / max(uTexelSize.x, 0.0001);
        vec2 grid = vec2(blockSpan, blockSpan * aspect);
        vec2 quantUV = (floor(su / grid) + 0.5) * grid;
        color = texture(uTex0, clamp(quantUV, vec2(0.001), vec2(0.999))).rgb;
    } else if (uMosaicStyle == 1) {
        // Style 1: Smooth Gaussian Blur (pooled pyramid texture)
        if (uUseBlurTex == 1) {
            color = texture(uTex1, su).rgb;
        } else {
            float radius = uMosaicIntensity * 14.0;
            vec3 acc = vec3(0.0);
            float wSum = 0.0;
            for (int x = -2; x <= 2; x++) {
                for (int y = -2; y <= 2; y++) {
                    vec2 off = vec2(float(x), float(y)) * uTexelSize * radius;
                    float w = 1.0 / (1.0 + float(x * x + y * y));
                    acc += texture(uTex0, clamp(su + off, vec2(0.001), vec2(0.999))).rgb * w;
                    wSum += w;
                }
            }
            color = acc / max(wSum, 0.001);
        }
    } else if (uMosaicStyle == 2) {
        // Style 2: Halftone / Dot Matrix (exact TransitionRenderer.kt:1902-1910 luminance-scaled radius)
        float dotSpacing = max(0.008, uMosaicIntensity * 0.045);
        vec2 cell = fract(su / dotSpacing) - 0.5;
        float dist = length(cell);
        vec2 centerUv = floor(su / dotSpacing) * dotSpacing + dotSpacing * 0.5;
        vec3 centerCol = texture(uTex0, clamp(centerUv, vec2(0.001), vec2(0.999))).rgb;
        float luma = dot(centerCol, vec3(0.299, 0.587, 0.114));
        float dotRadius = 0.46 * (1.0 - luma * 0.5);
        float dotMask = smoothstep(dotRadius, dotRadius - 0.06, dist);
        color = mix(vec3(0.06, 0.06, 0.08), centerCol * 1.25, dotMask);
    } else if (uMosaicStyle == 3) {
        // Style 3: Solid Blackout Censor Bar
        color = vec3(0.04, 0.04, 0.05);
    } else if (uMosaicStyle == 4) {
        // Style 4: Diamond / Crystal Mosaic (exact TransitionRenderer.kt:1915-1921)
        float span = max(0.008, uMosaicIntensity * 0.065);
        vec2 p = su / span;
        vec2 id = floor(p);
        vec2 f = fract(p) - 0.5;
        float diamond = step(abs(f.x) + abs(f.y), 0.5);
        vec2 cellCenter = (id + 0.5 + (1.0 - diamond) * sign(f) * 0.5) * span;
        color = texture(uTex0, clamp(cellCenter, vec2(0.001), vec2(0.999))).rgb;
    } else if (uMosaicStyle == 5) {
        // Style 5: Frosted Grain Jitter (exact TransitionRenderer.kt:1923-1927)
        vec2 grainCell = floor(su * 260.0);
        float h1 = fract(sin(dot(grainCell, vec2(12.9898, 78.233))) * 43758.5453);
        float h2 = fract(sin(dot(grainCell, vec2(93.9898, 67.345))) * 24634.6345);
        vec2 jitter = (vec2(h1, h2) - 0.5) * max(0.008, uMosaicIntensity * 0.045);
        color = texture(uTex0, clamp(su + jitter, vec2(0.001), vec2(0.999))).rgb;
    } else if (uMosaicStyle == 6) {
        // Style 6: Scanline / CRT Censor (exact TransitionRenderer.kt:1929-1936)
        float band = max(0.006, uMosaicIntensity * 0.035);
        float bandY = floor(su.y / band) * band + band * 0.5;
        float localY = fract(su.y / band);
        float bandX = band * 0.6;
        float sampleX = floor(su.x / bandX) * bandX + bandX * 0.5;
        vec3 col = texture(uTex0, clamp(vec2(sampleX, bandY), vec2(0.001), vec2(0.999))).rgb;
        float scan = mix(0.62, 1.0, smoothstep(0.0, 0.25, localY) * smoothstep(1.0, 0.75, localY));
        color = col * scan;
    } else {
        // Style 7: Solid White Censor
        color = vec3(0.94, 0.95, 0.97);
    }

    float edgeDist = min(min(vLocalUV.x, 1.0 - vLocalUV.x), min(vLocalUV.y, 1.0 - vLocalUV.y));
    float feather = max(0.001, uMosaicFeather);
    float edgeAlpha = smoothstep(0.0, feather, edgeDist);
    float finalAlpha = clamp(edgeAlpha * uOpacity, 0.0, 1.0);
    if (finalAlpha <= 0.001) discard;

    fragColor = vec4(color * finalAlpha, finalAlpha);
}
)";

} // namespace

NativeShaderProgramCache::~NativeShaderProgramCache() {
    programs_.fill(CachedShaderProgram{});
}

const char* NativeShaderProgramCache::keyName(ShaderProgramKey key) noexcept {
    switch (key) {
        case ShaderProgramKey::NormalizeOes: return "NormalizeOes";
        case ShaderProgramKey::Normalize2D: return "Normalize2D";
        case ShaderProgramKey::ClipComposite: return "ClipComposite";
        case ShaderProgramKey::BlurDown2D: return "BlurDown2D";
        case ShaderProgramKey::BlurGauss1D: return "BlurGauss1D";
        case ShaderProgramKey::BlurUp2D: return "BlurUp2D";
        case ShaderProgramKey::TransitionBlend: return "TransitionBlend";
        case ShaderProgramKey::GlobalEffectFilter: return "GlobalEffectFilter";
        case ShaderProgramKey::DisplayBlit: return "DisplayBlit";
        case ShaderProgramKey::OverlayGraphic2D: return "OverlayGraphic2D";
        case ShaderProgramKey::OverlayVideoOes: return "OverlayVideoOes";
        case ShaderProgramKey::MosaicRegion: return "MosaicRegion";
        case ShaderProgramKey::DirectClipOes: return "DirectClipOes";
        case ShaderProgramKey::DirectClip2D: return "DirectClip2D";
        default: return "Unknown";
    }
}

const CachedShaderProgram* NativeShaderProgramCache::get(ShaderProgramKey key) {
    const size_t idx = static_cast<size_t>(key);
    if (idx >= static_cast<size_t>(ShaderProgramKey::Count)) return nullptr;

    CachedShaderProgram& entry = programs_[idx];
    if (!entry.attempted) {
        entry.attempted = true;
        entry.valid = compileProgram(key, entry);
    }
    return entry.valid ? &entry : nullptr;
}

bool NativeShaderProgramCache::compileAllForDiagnostics(std::string& outFailedNames) {
    outFailedNames.clear();
    bool allOk = true;
    for (size_t i = 0; i < static_cast<size_t>(ShaderProgramKey::Count); ++i) {
        const auto key = static_cast<ShaderProgramKey>(i);
        if (get(key) == nullptr) {
            allOk = false;
            if (!outFailedNames.empty()) outFailedNames += ",";
            outFailedNames += keyName(key);
        }
    }
    return allOk;
}

void NativeShaderProgramCache::releaseAll() {
    for (auto& entry : programs_) {
        if (entry.program != 0u) {
            glDeleteProgram(entry.program);
        }
        entry = CachedShaderProgram{};
    }
    lastErrorLog_.clear();
}

GLuint NativeShaderProgramCache::compileShaderStage(GLenum type, const char* src, const char* label) {
    GLuint shader = glCreateShader(type);
    if (shader == 0u) return 0u;
    glShaderSource(shader, 1, &src, nullptr);
    glCompileShader(shader);
    GLint compiled = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled == GL_TRUE) return shader;

    char logBuf[1024];
    GLsizei len = 0;
    glGetShaderInfoLog(shader, sizeof(logBuf), &len, logBuf);
    lastErrorLog_ = std::string(label) + ": " + std::string(logBuf, static_cast<size_t>(len > 0 ? len : 0));
    __android_log_print(
        ANDROID_LOG_WARN, kShaderTag,
        "Shader compile failed (%s type=0x%x): %s", label, type, logBuf
    );
    glDeleteShader(shader);
    return 0u;
}

GLuint NativeShaderProgramCache::linkProgram(
    const char* vsSrc,
    const char* fsSrc,
    bool bindLegacyAttribs,
    const char* label
) {
    GLuint vs = compileShaderStage(GL_VERTEX_SHADER, vsSrc, label);
    if (vs == 0u) return 0u;
    GLuint fs = compileShaderStage(GL_FRAGMENT_SHADER, fsSrc, label);
    if (fs == 0u) {
        glDeleteShader(vs);
        return 0u;
    }

    GLuint prog = glCreateProgram();
    if (prog == 0u) {
        glDeleteShader(vs);
        glDeleteShader(fs);
        return 0u;
    }
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    if (bindLegacyAttribs) {
        glBindAttribLocation(prog, 0, "aPos");
        glBindAttribLocation(prog, 1, "aUv");
    }
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);

    GLint linked = GL_FALSE;
    glGetProgramiv(prog, GL_LINK_STATUS, &linked);
    if (linked == GL_TRUE) return prog;

    char logBuf[1024];
    GLsizei len = 0;
    glGetProgramInfoLog(prog, sizeof(logBuf), &len, logBuf);
    lastErrorLog_ = std::string(label) + " link: " + std::string(logBuf, static_cast<size_t>(len > 0 ? len : 0));
    __android_log_print(
        ANDROID_LOG_WARN, kShaderTag,
        "Program link failed (%s): %s", label, logBuf
    );
    glDeleteProgram(prog);
    return 0u;
}

bool NativeShaderProgramCache::compileProgram(ShaderProgramKey key, CachedShaderProgram& out) {
    const char* name = keyName(key);
    GLuint prog = 0u;

    switch (key) {
        case ShaderProgramKey::NormalizeOes:
            prog = linkProgram(kQuadVertexEssl3, kNormalizeOesFragEssl3, false, "NormalizeOes_essl3");
            if (prog == 0u) {
                prog = linkProgram(kQuadVertexEssl1, kNormalizeOesFragEssl1, true, "NormalizeOes_essl1");
            }
            break;
        case ShaderProgramKey::Normalize2D:
            prog = linkProgram(kQuadVertexEssl3, kNormalize2DFragEssl3, false, name);
            break;
        case ShaderProgramKey::ClipComposite:
            prog = linkProgram(kQuadVertexEssl3, kClipCompositeFragEssl3, false, name);
            break;
        case ShaderProgramKey::BlurDown2D:
            prog = linkProgram(kQuadVertexEssl3, kBlurDown2DFragEssl3, false, name);
            break;
        case ShaderProgramKey::BlurGauss1D:
            prog = linkProgram(kQuadVertexEssl3, kBlurGauss1DFragEssl3, false, name);
            break;
        case ShaderProgramKey::BlurUp2D:
            prog = linkProgram(kQuadVertexEssl3, kBlurUp2DFragEssl3, false, name);
            break;
        case ShaderProgramKey::TransitionBlend:
            prog = linkProgram(kQuadVertexEssl3, kTransitionBlendFragEssl3, false, name);
            break;
        case ShaderProgramKey::GlobalEffectFilter:
            prog = linkProgram(kQuadVertexEssl3, kGlobalEffectFilterFragEssl3, false, name);
            break;
        case ShaderProgramKey::DisplayBlit:
            prog = linkProgram(kQuadVertexEssl3, kDisplayBlitFragEssl3, false, name);
            break;
        case ShaderProgramKey::OverlayGraphic2D:
            prog = linkProgram(kOverlayMvpVertexEssl3, kOverlayGraphic2DFragEssl3, false, name);
            break;
        case ShaderProgramKey::OverlayVideoOes:
            prog = linkProgram(kOverlayMvpVertexEssl3, kOverlayVideoOesFragEssl3, false, "OverlayVideoOes_essl3");
            if (prog == 0u) {
                prog = linkProgram(kOverlayMvpVertexEssl1, kOverlayVideoOesFragEssl1, true, "OverlayVideoOes_essl1");
            }
            break;
        case ShaderProgramKey::MosaicRegion:
            prog = linkProgram(kMosaicRegionVertexEssl3, kMosaicRegionFragEssl3, false, name);
            break;
        case ShaderProgramKey::DirectClipOes:
            prog = linkProgram(kQuadVertexEssl3, kDirectClipOesFragEssl3, false, "DirectClipOes_essl3");
            if (prog == 0u) {
                prog = linkProgram(kQuadVertexEssl1, kDirectClipOesFragEssl1, true, "DirectClipOes_essl1");
            }
            break;
        case ShaderProgramKey::DirectClip2D:
            prog = linkProgram(kQuadVertexEssl3, kDirectClip2DFragEssl3, false, name);
            break;
        default:
            return false;
    }

    if (prog == 0u) return false;
    out.program = prog;

    // Cache all uniform locations once at compile time.
    out.uTex0 = glGetUniformLocation(prog, "uTex0");
    out.uTex1 = glGetUniformLocation(prog, "uTex1");
    out.uStMatrix = glGetUniformLocation(prog, "uStMatrix");
    out.uFgNormMatrix = glGetUniformLocation(prog, "uFgNormMatrix");
    out.uBgNormMatrix = glGetUniformLocation(prog, "uBgNormMatrix");
    out.uBgMode = glGetUniformLocation(prog, "uBgMode");
    out.uBgParams = glGetUniformLocation(prog, "uBgParams");
    out.uBgTexValid = glGetUniformLocation(prog, "uBgTexValid");
    out.uAdjust0 = glGetUniformLocation(prog, "uAdjust0");
    out.uAdjust1 = glGetUniformLocation(prog, "uAdjust1");
    out.uAdjust2 = glGetUniformLocation(prog, "uAdjust2");
    out.uTexelSize = glGetUniformLocation(prog, "uTexelSize");
    out.uOpacity = glGetUniformLocation(prog, "uOpacity");
    out.uChromaEnabled = glGetUniformLocation(prog, "uChromaEnabled");
    out.uChromaKeyColor = glGetUniformLocation(prog, "uChromaKeyColor");
    out.uChromaThreshold = glGetUniformLocation(prog, "uChromaThreshold");
    out.uChromaShadow = glGetUniformLocation(prog, "uChromaShadow");
    out.uFlipV = glGetUniformLocation(prog, "uFlipV");

    out.uDir = glGetUniformLocation(prog, "uDir");
    out.uWeights = glGetUniformLocation(prog, "uWeights");
    out.uOffsets = glGetUniformLocation(prog, "uOffsets");
    out.uTapCount = glGetUniformLocation(prog, "uTapCount");

    out.uType = glGetUniformLocation(prog, "uType");
    out.uP = glGetUniformLocation(prog, "uP");

    out.uFilterId = glGetUniformLocation(prog, "uFilterId");
    out.uFilterIntensity = glGetUniformLocation(prog, "uFilterIntensity");
    out.uEffectId = glGetUniformLocation(prog, "uEffectId");
    out.uEffectIntensity = glGetUniformLocation(prog, "uEffectIntensity");
    out.uTimeSec = glGetUniformLocation(prog, "uTimeSec");

    out.uFlipY = glGetUniformLocation(prog, "uFlipY");
    out.uRotationDeg = glGetUniformLocation(prog, "uRotationDeg");

    // Phase 3B Overlay / Mask / Chroma / Mosaic uniforms
    out.uOverlayMvp = glGetUniformLocation(prog, "uOverlayMvp");
    out.uCropBounds = glGetUniformLocation(prog, "uCropBounds");
    out.uMaskType = glGetUniformLocation(prog, "uMaskType");
    out.uMaskFeather = glGetUniformLocation(prog, "uMaskFeather");
    out.uMaskInvert = glGetUniformLocation(prog, "uMaskInvert");
    out.uMaskGeom0 = glGetUniformLocation(prog, "uMaskGeom0");
    out.uMaskGeom1 = glGetUniformLocation(prog, "uMaskGeom1");
    out.uBlendMode = glGetUniformLocation(prog, "uBlendMode");
    out.uPremultiplied = glGetUniformLocation(prog, "uPremultiplied");
    out.uUseClipAdjust = glGetUniformLocation(prog, "uUseClipAdjust");
    out.uMosaicStyle = glGetUniformLocation(prog, "uMosaicStyle");
    out.uMosaicIntensity = glGetUniformLocation(prog, "uMosaicIntensity");
    out.uMosaicFeather = glGetUniformLocation(prog, "uMosaicFeather");
    out.uUseBlurTex = glGetUniformLocation(prog, "uUseBlurTex");

    glUseProgram(prog);
    if (out.uTex0 >= 0) glUniform1i(out.uTex0, 0);
    if (out.uTex1 >= 0) glUniform1i(out.uTex1, 1);
    glUseProgram(0);
    return true;
}

} // namespace flowcut
