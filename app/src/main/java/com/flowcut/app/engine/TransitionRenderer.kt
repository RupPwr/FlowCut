package com.flowcut.app.engine

import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.flowcut.app.BuildConfig
import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.model.Clip
import com.flowcut.app.model.TransitionType
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.UUID

typealias ClipFilterState = ClipFilterParams

data class DrawSpec(
    var type: TransitionType = TransitionType.NONE,
    var transitionType: Int = -1,
    var easedP: Float = 0f,
    var swapTextures: Boolean = false,
    var matA: FloatArray = FloatArray(16),
    var matB: FloatArray = FloatArray(16),
    var cropA: FloatArray = FloatArray(2),
    var cropB: FloatArray = FloatArray(2),
    var opacityA: Float = 1.0f,
    var opacityB: Float = 1.0f,
    var adjA0: FloatArray? = null,
    var adjA1: FloatArray? = null,
    var adjA2: FloatArray? = null,
    var adjB0: FloatArray? = null,
    var adjB1: FloatArray? = null,
    var adjB2: FloatArray? = null,
    var texelSize: FloatArray? = null,
    var fgNormMatA: FloatArray? = null,
    var fgNormMatB: FloatArray? = null,
    var bgMatA: FloatArray? = null,
    var bgMatB: FloatArray? = null,
    var bgModeA: Int = 0,
    var bgModeB: Int = 0,
    var bgParamsA: FloatArray? = null,
    var bgParamsB: FloatArray? = null,
    var filterPresetId: Int = 0,
    var filterIntensity: Float = 0.0f,
    var effectPresetId: Int = 0,
    var effectIntensity: Float = 0.0f,
    var timeSec: Float = 0.0f,
    var aspectRatio: Float = 9.0f / 16.0f,
    var clipBrightness: Float = 0f,
    var clipContrast: Float = 1f,
    var clipSaturation: Float = 1f,
    var clipWarmth: Float = 0f,
    var clipVignette: Float = 0f,
    var chromaEnabledA: Boolean = false,
    var chromaColorArgbA: Int = ClipChromaKey.DEFAULT_KEY_COLOR_ARGB,
    var chromaThresholdA: Float = 0.0f,
    var chromaBlendA: Float = 0.0f,
    var chromaEnabledB: Boolean = false,
    var chromaColorArgbB: Int = ClipChromaKey.DEFAULT_KEY_COLOR_ARGB,
    var chromaThresholdB: Float = 0.0f,
    var chromaBlendB: Float = 0.0f
)

class TransitionRenderer(private val cacheDir: File? = null) : QuadDrawer, MosaicDrawer {

    private var vaoId = 0
    private var vboId = 0
    private var texAId = 0
    private var texBId = 0

    // Strict rule for live preview: compile at most ONE lazy program per frame call.
    // Offline export enables unlimitedLazyCompile via precompileAllPrograms().
    @Volatile
    private var lazyCompileBudgetRemaining = 1

    @Volatile
    private var unlimitedLazyCompile = false

    // GL-thread-only temporary bypass flags used strictly during un-keyed color-picker sampling passes.
    var forceDisableMainClipChroma: Boolean = false
    var forceDisableOverlayChroma: Boolean = false

    private var glRenderer: String = ""
    private var glVersion: String = ""

    private class BaseUniforms {
        var programId = 0
        var uTexALoc = -1
        var uMatALoc = -1
        var uCropALoc = -1
        var uOpacityALoc = -1
        var uFgNormMatALoc = -1
        var uBgMatALoc = -1
        var uBgModeALoc = -1
        var uBgParamsALoc = -1
        var uTexelSizeLoc = -1
        var uBlurTexALoc = -1
        var uUseBlurTexALoc = -1
    }

    private class GradeEffectUniforms {
        var programId = 0
        var uTexALoc = -1
        var uMatALoc = -1
        var uCropALoc = -1
        var uOpacityALoc = -1
        var uFgNormMatALoc = -1
        var uBgMatALoc = -1
        var uBgModeALoc = -1
        var uBgParamsALoc = -1
        var uTexelSizeLoc = -1
        var uBlurTexALoc = -1
        var uUseBlurTexALoc = -1
        var uAdjA0Loc = -1
        var uAdjA1Loc = -1
        var uAdjA2Loc = -1
        var uFilterPresetIdLoc = -1
        var uFilterIntensityLoc = -1
        var uEffectPresetIdLoc = -1
        var uEffectIntensityLoc = -1
        var uTimeSecLoc = -1
        var uChromaEnabledALoc = -1
        var uChromaKeyRgbALoc = -1
        var uChromaThresholdALoc = -1
        var uChromaBlendALoc = -1
    }

    private class TransitionUniforms {
        var programId = 0
        var uTexALoc = -1
        var uTexBLoc = -1
        var uMatALoc = -1
        var uMatBLoc = -1
        var uCropALoc = -1
        var uCropBLoc = -1
        var uPLoc = -1
        var uTypeLoc = -1
        var uAspectLoc = -1
        var uAdjA0Loc = -1
        var uAdjA1Loc = -1
        var uAdjA2Loc = -1
        var uAdjB0Loc = -1
        var uAdjB1Loc = -1
        var uAdjB2Loc = -1
        var uTexelSizeLoc = -1
        var uFgNormMatALoc = -1
        var uFgNormMatBLoc = -1
        var uBgMatALoc = -1
        var uBgMatBLoc = -1
        var uBgModeALoc = -1
        var uBgModeBLoc = -1
        var uBgParamsALoc = -1
        var uBgParamsBLoc = -1
        var uBlurTexALoc = -1
        var uBlurTexBLoc = -1
        var uUseBlurTexALoc = -1
        var uUseBlurTexBLoc = -1
        var uOpacityALoc = -1
        var uOpacityBLoc = -1
        var uFilterPresetIdLoc = -1
        var uFilterIntensityLoc = -1
        var uEffectPresetIdLoc = -1
        var uEffectIntensityLoc = -1
        var uTimeSecLoc = -1
        var uChromaEnabledALoc = -1
        var uChromaKeyRgbALoc = -1
        var uChromaThresholdALoc = -1
        var uChromaBlendALoc = -1
        var uChromaEnabledBLoc = -1
        var uChromaKeyRgbBLoc = -1
        var uChromaThresholdBLoc = -1
        var uChromaBlendBLoc = -1
    }

    private val baseUniforms = BaseUniforms()
    private val gradeEffectUniforms = GradeEffectUniforms()
    private val transitionUniforms = TransitionUniforms()
    private val blurPipeline = GaussianBlurPipeline { name, vs, fs -> buildProgram(name, vs, fs) }

    // Fast overlay compositor program (4 uniforms, mediump, zero SDF/chroma/grading ALU)
    private var overlayFastProgramId = 0
    private var uFastOverlayMatLoc = -1
    private var uFastOverlayTexLoc = -1
    private var uFastOverlayOpacityLoc = -1
    private var uFastCropBoundsLoc = -1

    // Zero-allocation overlay batch state tracking (eliminates per-quad GL state churn for 40+ layers)
    private var inOverlayBatch = false
    private var batchBoundProgramId = 0
    private var batchBoundTexId = 0
    private var batchBoundOesTexId = 0
    private var batchFastCropL = Float.NaN
    private var batchFastCropT = Float.NaN
    private var batchFastCropR = Float.NaN
    private var batchFastCropB = Float.NaN
    private var batchFastOpacity = Float.NaN
    private var batchFastOesCropL = Float.NaN
    private var batchFastOesCropT = Float.NaN
    private var batchFastOesCropR = Float.NaN
    private var batchFastOesCropB = Float.NaN
    private var batchFastOesOpacity = Float.NaN

    // Zero-copy Direct External OES PIP overlay programs (eliminates per-PIP offscreen FBO blit pass)
    @Volatile
    private var oesOverlayFailed = false
    private var overlayFastOesProgramId = 0
    private var uFastOesOverlayMatLoc = -1
    private var uFastOesSTMatrixLoc = -1
    private var uFastOesOverlayTexLoc = -1
    private var uFastOesOverlayOpacityLoc = -1
    private var uFastOesCropBoundsLoc = -1

    private var overlayOesProgramId = 0
    private var uOesOverlayMatLoc = -1
    private var uOesSTMatrixLoc = -1
    private var uOesOverlayTexLoc = -1
    private var uOesOverlayOpacityLoc = -1
    private var uOesCropBoundsLoc = -1
    private var uOesMaskTypeLoc = -1
    private var uOesMaskFeatherLoc = -1
    private var uOesMaskInvertLoc = -1
    private var uOesChromaEnabledLoc = -1
    private var uOesChromaKeyRgbLoc = -1
    private var uOesChromaThresholdLoc = -1
    private var uOesChromaBlendLoc = -1
    private var uOesAdjustBrightnessLoc = -1
    private var uOesAdjustContrastLoc = -1
    private var uOesAdjustSaturationLoc = -1
    private var uOesAdjustClarityLoc = -1
    private var uOesAdjustUhdLoc = -1
    private var uOesUseClipColorAdjustLoc = -1
    private var uOesClipAdj0Loc = -1
    private var uOesClipAdj1Loc = -1
    private var uOesClipAdj2Loc = -1
    private var uOesOverlayTexelSizeLoc = -1

    // Full overlay compositor program and uniforms (masks, chroma key, clip color adjustments)
    private var overlayProgramId = 0
    private var uOverlayMatLoc = -1
    private var uOverlayTexLoc = -1
    private var uOverlayOpacityLoc = -1
    private var uCropBoundsLoc = -1
    private var uMaskTypeLoc = -1
    private var uMaskFeatherLoc = -1
    private var uMaskInvertLoc = -1
    private var uChromaEnabledLoc = -1
    private var uChromaKeyRgbLoc = -1
    private var uChromaThresholdLoc = -1
    private var uChromaBlendLoc = -1
    private var uAdjustBrightnessLoc = -1
    private var uAdjustContrastLoc = -1
    private var uAdjustSaturationLoc = -1
    private var uAdjustClarityLoc = -1
    private var uAdjustUhdLoc = -1
    private var uUseClipColorAdjustLoc = -1
    private var uClipAdj0Loc = -1
    private var uClipAdj1Loc = -1
    private var uClipAdj2Loc = -1
    private var uOverlayTexelSizeLoc = -1
    private val overlayMvp = FloatArray(16)

    // Mosaic Pass Program and Uniforms (Phase 9)
    private var mosaicProgramId = 0
    private var uMosaicMvpLoc = -1
    private var uMosaicVideoTexLoc = -1
    private var uMosaicVideoMatLoc = -1
    private var uMosaicCropLoc = -1
    private var uMosaicStyleLoc = -1
    private var uMosaicIntensityLoc = -1
    private var uMosaicFeatherLoc = -1
    private var uMosaicOpacityLoc = -1
    private var uMosaicTexelSizeLoc = -1
    private var uMosaicBlurTexLoc = -1
    private var uMosaicUseBlurTexLoc = -1
    private val mosaicTexelSize = FloatArray(2)
    private val defaultCrop = floatArrayOf(1f, 1f)

    // Pre-allocated fallback arrays for zero allocations (Rule R10)
    private val defaultAdj = FloatArray(4)
    private val defaultTexelSize = floatArrayOf(1f / 720f, 1f / 1280f)
    private val defaultIdentityMat = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f }
    private val defaultBgParams = FloatArray(4)

    private val vertexShaderSource = """
        #version 300 es
        layout(location = 0) in vec4 aPos;
        layout(location = 1) in vec2 aUV;
        out vec2 vUV;
        void main() {
            gl_Position = aPos;
            vUV = aUV;
        }
    """.trimIndent()

    // Program 1: Base Passthrough (< 10ms compile on Mali/Adreno).
    // Single external OES texture, ZERO transitions, ZERO filters, ZERO effects, ZERO loops.
    private val baseFragmentShaderSource = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;

        uniform samplerExternalOES uTexA;
        uniform sampler2D uBlurTexA;
        uniform int uUseBlurTexA;
        uniform mat4 uMatA;
        uniform vec2 uCropA;
        uniform mat4 uFgNormMatA;
        uniform mat4 uBgMatA;
        uniform int uBgModeA;
        uniform vec4 uBgParamsA;
        uniform float uOpacityA;
        uniform vec2 uTexelSize;

        in vec2 vUV;
        out vec4 outColor;

        vec4 sampleGaussianBg(vec2 canvasUv, vec2 bgUv, float blurLevel) {
            if (blurLevel <= 0.001 || uUseBlurTexA == 0) {
                return vec4(texture(uTexA, clamp(bgUv, 0.001, 0.999)).rgb * 0.88, 1.0);
            }
            vec3 blurred = texture(uBlurTexA, clamp(canvasUv, 0.0, 1.0)).rgb;
            if (blurLevel < 0.06) {
                vec3 sharp = texture(uTexA, clamp(bgUv, 0.001, 0.999)).rgb;
                blurred = mix(sharp, blurred, smoothstep(0.0, 0.06, blurLevel));
            }
            return vec4(blurred * 0.88, 1.0);
        }

        void main() {
            vec2 cropUv = (vUV - 0.5) * uCropA + 0.5;
            vec2 fgCoord = (uFgNormMatA * vec4(cropUv, 0.0, 1.0)).xy;
            float edgeDist = min(min(fgCoord.x, 1.0 - fgCoord.x), min(fgCoord.y, 1.0 - fgCoord.y));
            float feather = max(fwidth(fgCoord.x), fwidth(fgCoord.y)) * 1.25;
            if (feather < 0.0005) feather = 0.0005;
            // Inside [0,1] stays full 1.0 opacity (zero border seam when flush with canvas); smooth AA just outside.
            float fgAlpha = smoothstep(-feather, 0.0, edgeDist);
            fgAlpha *= clamp(uOpacityA, 0.0, 1.0);

            if (fgAlpha >= 0.999) {
                vec2 texUv = (uMatA * vec4(clamp(fgCoord, 0.0, 1.0), 0.0, 1.0)).xy;
                outColor = texture(uTexA, texUv);
                return;
            }

            vec4 bg = vec4(0.0, 0.0, 0.0, 1.0);
            if (fgAlpha < 0.999) {
                if (uBgModeA == 1) {
                    bg = vec4(uBgParamsA.rgb, 1.0);
                } else if (uBgModeA == 2) {
                    vec2 bgUv = (uBgMatA * vec4(cropUv, 0.0, 1.0)).xy;
                    bg = sampleGaussianBg(vUV, bgUv, uBgParamsA.a);
                } else if (uBgModeA == 3) {
                    int gIdx = int(uBgParamsA.r + 0.5);
                    vec3 cTop = vec3(0.12, 0.05, 0.25);
                    vec3 cBot = vec3(0.55, 0.10, 0.45);
                    if (gIdx == 1) {
                        cTop = vec3(0.05, 0.10, 0.25);
                        cBot = vec3(0.00, 0.50, 0.65);
                    } else if (gIdx == 2) {
                        cTop = vec3(0.65, 0.20, 0.10);
                        cBot = vec3(0.25, 0.05, 0.15);
                    } else if (gIdx == 3) {
                        cTop = vec3(0.05, 0.20, 0.15);
                        cBot = vec3(0.10, 0.45, 0.40);
                    } else if (gIdx == 4) {
                        cTop = vec3(0.10, 0.12, 0.28);
                        cBot = vec3(0.60, 0.25, 0.35);
                    } else if (gIdx == 5) {
                        cTop = vec3(0.20, 0.20, 0.22);
                        cBot = vec3(0.04, 0.04, 0.05);
                    }
                    bg = vec4(mix(cTop, cBot, cropUv.y), 1.0);
                }
            }

            if (fgAlpha <= 0.0) {
                outColor = bg;
                return;
            }

            vec2 texUv = (uMatA * vec4(fgCoord, 0.0, 1.0)).xy;
            vec4 fg = texture(uTexA, texUv);
            outColor = mix(bg, fg, fgAlpha);
        }
    """.trimIndent()

    // Program 2: Color Grade & Effect Variant (Compiled lazily only when color/filter/effect active).
    // Single external OES texture, loop-free.
    private val gradeEffectFragmentShaderSource = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;

        uniform samplerExternalOES uTexA;
        uniform sampler2D uBlurTexA;
        uniform int uUseBlurTexA;
        uniform mat4 uMatA;
        uniform vec2 uCropA;
        uniform mat4 uFgNormMatA;
        uniform mat4 uBgMatA;
        uniform int uBgModeA;
        uniform vec4 uBgParamsA;
        uniform float uOpacityA;
        uniform vec2 uTexelSize;

        uniform vec4 uAdjA0;
        uniform vec4 uAdjA1;
        uniform vec4 uAdjA2;

        uniform int uFilterPresetId;
        uniform float uFilterIntensity;
        uniform int uEffectPresetId;
        uniform float uEffectIntensity;
        uniform float uTimeSec;

        uniform int uChromaEnabledA;
        uniform vec3 uChromaKeyRgbA;
        uniform float uChromaThresholdA;
        uniform float uChromaBlendA;

        in vec2 vUV;
        out vec4 outColor;

        float computeChromaAlpha(vec3 rgb, int enabled, vec3 keyRgb, float threshold, float shadowParam) {
            if (enabled == 0 || threshold <= 0.001) return 1.0;
            float y1 = dot(rgb, vec3(0.299, 0.587, 0.114));
            float cb1 = (rgb.b - y1) * 0.564;
            float cr1 = (rgb.r - y1) * 0.713;
            float yKey = dot(keyRgb, vec3(0.299, 0.587, 0.114));
            float cbKey = (keyRgb.b - yKey) * 0.564;
            float crKey = (keyRgb.r - yKey) * 0.713;
            float chromaDist = length(vec2(cb1 - cbKey, cr1 - crKey));
            float lumaDiff = abs(y1 - yKey);
            float shadowNorm = clamp(shadowParam / 0.40, 0.0, 1.0);
            float lumaWeight = mix(0.55, 0.18, shadowNorm);
            float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
            float feather = mix(0.02, 0.14, shadowNorm);
            return smoothstep(threshold, threshold + feather, totalDist);
        }

        vec4 applyColorAdjust(samplerExternalOES tex, vec2 uv, vec4 adj0, vec4 adj1, vec4 adj2, vec2 texelSize) {
            if (dot(abs(adj0), vec4(1.0)) == 0.0 &&
                dot(abs(adj1), vec4(1.0)) == 0.0 &&
                dot(abs(adj2), vec4(1.0)) == 0.0) {
                return texture(tex, uv);
            }

            float brightness = adj0.x;
            float contrast   = adj0.y;
            float saturation = adj0.z;
            float exposure   = adj0.w;

            float warmth     = adj1.x;
            float tint       = adj1.y;
            float highlights = adj1.z;
            float shadows    = adj1.w;

            float sharpness  = adj2.x;
            float vignette   = adj2.y;
            float clarity    = adj2.z;
            float uhd        = adj2.w;

            vec4 color = texture(tex, uv);

            if (sharpness > 0.001) {
                vec3 nLeft  = texture(tex, uv - vec2(texelSize.x, 0.0)).rgb;
                vec3 nRight = texture(tex, uv + vec2(texelSize.x, 0.0)).rgb;
                vec3 nDown  = texture(tex, uv - vec2(0.0, texelSize.y)).rgb;
                vec3 nUp    = texture(tex, uv + vec2(0.0, texelSize.y)).rgb;
                vec3 neighbors = nLeft + nRight + nDown + nUp;
                color.rgb += (color.rgb * 4.0 - neighbors) * (sharpness * 1.2);
            }

            if (abs(clarity) > 0.001) {
                vec2 cStep = texelSize * 2.2;
                vec3 cAvg = (
                    texture(tex, uv + vec2( cStep.x,  cStep.y)).rgb +
                    texture(tex, uv + vec2(-cStep.x,  cStep.y)).rgb +
                    texture(tex, uv + vec2( cStep.x, -cStep.y)).rgb +
                    texture(tex, uv + vec2(-cStep.x, -cStep.y)).rgb
                ) * 0.25;
                float cLuma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
                float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
                vec3 localDetail = clamp(color.rgb - cAvg, -0.35, 0.35);
                color.rgb += localDetail * (clarity * 0.85 * midWeight);
            }

            if (uhd > 0.001) {
                vec3 uL = texture(tex, uv - vec2(texelSize.x, 0.0)).rgb;
                vec3 uR = texture(tex, uv + vec2(texelSize.x, 0.0)).rgb;
                vec3 uD = texture(tex, uv - vec2(0.0, texelSize.y)).rgb;
                vec3 uU = texture(tex, uv + vec2(0.0, texelSize.y)).rgb;
                vec3 fineAvg = (uL + uR + uD + uU) * 0.25;
                vec3 fineDetail = clamp(color.rgb - fineAvg, -0.22, 0.22);

                vec2 uStep2 = texelSize * 2.0;
                vec3 wideAvg = (
                    texture(tex, uv + vec2( uStep2.x,  uStep2.y)).rgb +
                    texture(tex, uv + vec2(-uStep2.x,  uStep2.y)).rgb +
                    texture(tex, uv + vec2( uStep2.x, -uStep2.y)).rgb +
                    texture(tex, uv + vec2(-uStep2.x, -uStep2.y)).rgb
                ) * 0.25;
                vec3 structDetail = clamp(color.rgb - wideAvg, -0.20, 0.20);

                color.rgb += fineDetail * (uhd * 1.15) + structDetail * (uhd * 0.42);
                color.rgb = (color.rgb - 0.5) * (1.0 + uhd * 0.14) + 0.5;
                float uLuma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
                color.rgb = mix(vec3(uLuma), color.rgb, 1.0 + uhd * 0.12);
            }

            color.rgb *= exp2(exposure * 1.2);
            color.rgb += brightness * 0.35;

            float luma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
            float shadowWeight = (1.0 - clamp(luma, 0.0, 1.0)) * (1.0 - clamp(luma, 0.0, 1.0));
            float highlightWeight = clamp(luma, 0.0, 1.0) * clamp(luma, 0.0, 1.0);
            color.rgb += (shadows * shadowWeight + highlights * highlightWeight) * 0.35;

            color.rgb = (color.rgb - 0.5) * (1.0 + contrast * 0.85) + 0.5;

            float lumaAfter = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
            color.rgb = mix(vec3(lumaAfter), color.rgb, max(0.0, 1.0 + saturation));

            color.r += warmth * 0.12;
            color.b -= warmth * 0.12;
            color.g -= tint * 0.10;
            color.r += tint * 0.05;
            color.b += tint * 0.05;

            float dist = length(uv - vec2(0.5, 0.5));
            float vigFactor = smoothstep(0.25, 0.85, dist);
            if (vignette > 0.0) {
                color.rgb *= max(0.0, 1.0 - vignette * vigFactor);
            } else if (vignette < 0.0) {
                color.rgb *= (1.0 + vignette * vigFactor);
            }

            color.rgb = clamp(color.rgb, 0.0, 1.0);
            return color;
        }

        vec4 sampleGaussianBg(vec2 canvasUv, vec2 bgUv, float blurLevel) {
            if (blurLevel <= 0.001 || uUseBlurTexA == 0) {
                return vec4(texture(uTexA, clamp(bgUv, 0.001, 0.999)).rgb * 0.88, 1.0);
            }
            vec3 blurred = texture(uBlurTexA, clamp(canvasUv, 0.0, 1.0)).rgb;
            if (blurLevel < 0.06) {
                vec3 sharp = texture(uTexA, clamp(bgUv, 0.001, 0.999)).rgb;
                blurred = mix(sharp, blurred, smoothstep(0.0, 0.06, blurLevel));
            }
            return vec4(blurred * 0.88, 1.0);
        }

        vec4 sampleClip(vec2 uv) {
            vec2 cropUv = (uv - 0.5) * uCropA + 0.5;
            vec2 fgCoord = (uFgNormMatA * vec4(cropUv, 0.0, 1.0)).xy;
            float edgeDist = min(min(fgCoord.x, 1.0 - fgCoord.x), min(fgCoord.y, 1.0 - fgCoord.y));
            float feather = max(fwidth(fgCoord.x), fwidth(fgCoord.y)) * 1.25;
            if (feather < 0.0005) feather = 0.0005;
            float fgAlpha = smoothstep(-feather, 0.0, edgeDist);
            fgAlpha *= clamp(uOpacityA, 0.0, 1.0);

            // Compute foreground color once so GLSL compilers inline applyColorAdjust once per clip sample.
            vec4 fg = vec4(0.0);
            if (fgAlpha > 0.0) {
                vec2 texUv = (uMatA * vec4(clamp(fgCoord, 0.0, 1.0), 0.0, 1.0)).xy;
                fg = applyColorAdjust(uTexA, texUv, uAdjA0, uAdjA1, uAdjA2, uTexelSize);
                if (uChromaEnabledA == 1) {
                    fgAlpha *= computeChromaAlpha(fg.rgb, uChromaEnabledA, uChromaKeyRgbA, uChromaThresholdA, uChromaBlendA);
                }
            }
            if (fgAlpha >= 0.999) {
                return fg;
            }

            vec4 bg = vec4(0.0, 0.0, 0.0, 1.0);
            if (fgAlpha < 0.999) {
                if (uBgModeA == 1) {
                    bg = vec4(uBgParamsA.rgb, 1.0);
                } else if (uBgModeA == 2) {
                    vec2 bgUv = (uBgMatA * vec4(cropUv, 0.0, 1.0)).xy;
                    bg = sampleGaussianBg(uv, bgUv, uBgParamsA.a);
                } else if (uBgModeA == 3) {
                    int gIdx = int(uBgParamsA.r + 0.5);
                    vec3 cTop = vec3(0.12, 0.05, 0.25);
                    vec3 cBot = vec3(0.55, 0.10, 0.45);
                    if (gIdx == 1) {
                        cTop = vec3(0.05, 0.10, 0.25);
                        cBot = vec3(0.00, 0.50, 0.65);
                    } else if (gIdx == 2) {
                        cTop = vec3(0.65, 0.20, 0.10);
                        cBot = vec3(0.25, 0.05, 0.15);
                    } else if (gIdx == 3) {
                        cTop = vec3(0.05, 0.20, 0.15);
                        cBot = vec3(0.10, 0.45, 0.40);
                    } else if (gIdx == 4) {
                        cTop = vec3(0.10, 0.12, 0.28);
                        cBot = vec3(0.60, 0.25, 0.35);
                    } else if (gIdx == 5) {
                        cTop = vec3(0.20, 0.20, 0.22);
                        cBot = vec3(0.04, 0.04, 0.05);
                    }
                    bg = vec4(mix(cTop, cBot, cropUv.y), 1.0);
                }
            }

            if (fgAlpha <= 0.0) {
                return bg;
            }
            return mix(bg, fg, fgAlpha);
        }

        vec2 applyUvEffects(vec2 uv, int effectId, float intensity, float timeSec) {
            if (effectId == 0 || intensity <= 0.001) return uv;
            vec2 effUv = uv;
            if (effectId == 4) {
                float cycle = mod(timeSec, 0.85);
                float p = sin(cycle * 3.14159265 / 0.85);
                float pulse = pow(max(0.0, p), 4.0) * (0.08 * clamp(intensity, 0.0, 1.0));
                effUv = (effUv - 0.5) / (1.0 + pulse) + 0.5;
            } else if (effectId == 5) {
                float sX = sin(timeSec * 11.0) * 0.6 + sin(timeSec * 23.0) * 0.4;
                float sY = cos(timeSec * 13.0) * 0.6 + cos(timeSec * 29.0) * 0.4;
                vec2 shake = vec2(sX, sY) * (0.02 * clamp(intensity, 0.0, 1.0));
                effUv += shake;
            } else if (effectId == 8) {
                float minGrid = 20.0;
                float maxGrid = 180.0;
                float grid = mix(maxGrid, minGrid, clamp(intensity, 0.0, 1.0));
                effUv = floor(effUv * grid) / grid;
            }
            return effUv;
        }

        vec3 applyFilter(vec3 inRgb, int presetId, float intensity) {
            if (presetId == 0 || intensity <= 0.001) return inRgb;
            float luma = dot(inRgb, vec3(0.2126, 0.7152, 0.0722));
            vec3 filtered = inRgb;

            if (presetId == 1) {
                vec3 sat = mix(vec3(luma), inRgb, 1.45);
                filtered = sat * sat * (3.0 - 2.0 * sat);
            } else if (presetId == 2) {
                filtered = inRgb * vec3(1.16, 1.05, 0.88) + vec3(0.06, 0.03, 0.0);
            } else if (presetId == 3) {
                vec3 coolTint = inRgb * vec3(0.88, 1.02, 1.20);
                filtered = coolTint + vec3(0.0, 0.02, 0.08) * (1.0 - luma);
            } else if (presetId == 4) {
                vec3 shadowTeal = vec3(-0.05, 0.08, 0.16) * (1.0 - luma);
                vec3 highlightOrange = vec3(0.18, 0.08, -0.06) * luma;
                filtered = inRgb + shadowTeal + highlightOrange;
                filtered = (filtered - 0.5) * 1.15 + 0.5;
            } else if (presetId == 5) {
                vec3 lifted = inRgb * 0.88 + vec3(0.08, 0.06, 0.04);
                vec3 sepia = vec3(luma * 1.15, luma * 0.95, luma * 0.78);
                filtered = mix(lifted, sepia, 0.55);
            } else if (presetId == 6) {
                float noirVal = smoothstep(0.10, 0.90, luma);
                filtered = vec3(noirVal);
            } else if (presetId == 7) {
                vec3 lifted = inRgb * 0.80 + 0.14;
                float lLuma = dot(lifted, vec3(0.2126, 0.7152, 0.0722));
                filtered = mix(vec3(lLuma), lifted, 0.70);
            } else if (presetId == 8) {
                vec3 neon;
                neon.r = inRgb.r * 1.30 + 0.12 * (1.0 - inRgb.g);
                neon.g = inRgb.g * 0.75;
                neon.b = inRgb.b * 1.40 + 0.15 * (1.0 - inRgb.r);
                filtered = mix(inRgb, neon, 0.85);
            } else if (presetId == 9) {
                vec3 amber = vec3(1.25, 1.04, 0.80);
                filtered = pow(clamp(inRgb * amber, 0.0, 1.0), vec3(0.90)) + vec3(0.07, 0.04, 0.0) * luma;
            } else if (presetId == 10) {
                vec3 crushed = max(vec3(0.0), (inRgb - 0.08) / 0.92);
                float cLuma = dot(crushed, vec3(0.2126, 0.7152, 0.0722));
                vec3 desat = mix(vec3(cLuma), crushed, 0.55);
                filtered = pow(clamp(desat, 0.0, 1.0), vec3(1.25));
            } else if (presetId == 11) {
                vec3 soft = (inRgb - 0.5) * 0.72 + 0.55;
                filtered = soft * vec3(1.06, 1.03, 1.09) + vec3(0.05, 0.05, 0.06);
            }

            filtered = clamp(filtered, 0.0, 1.0);
            return mix(inRgb, filtered, clamp(intensity, 0.0, 1.0));
        }

        vec4 sampleClipGlitchChannel(vec2 uv) {
            vec2 cropUv = (uv - 0.5) * uCropA + 0.5;
            vec2 fgCoord = (uFgNormMatA * vec4(cropUv, 0.0, 1.0)).xy;
            if (fgCoord.x < 0.0 || fgCoord.x > 1.0 || fgCoord.y < 0.0 || fgCoord.y > 1.0 || uOpacityA <= 0.001) {
                return sampleClip(uv);
            }
            vec2 texUv = (uMatA * vec4(fgCoord, 0.0, 1.0)).xy;
            // Skip 13-tap spatial clarity/sharpness/UHD convolutions on the displaced R/B glitch channels
            // while keeping point color grading (brightness/contrast/saturation/warmth/vignette) identical.
            return applyColorAdjust(uTexA, texUv, uAdjA0, uAdjA1, vec4(0.0, uAdjA2.y, 0.0, 0.0), uTexelSize);
        }

        void main() {
            vec2 effUv = applyUvEffects(vUV, uEffectPresetId, uEffectIntensity, uTimeSec);
            vec4 c;

            if (uEffectPresetId == 1 && uEffectIntensity > 0.001) {
                float splitOffset = 0.025 * clamp(uEffectIntensity, 0.0, 1.0);
                float r = sampleClipGlitchChannel(vec2(effUv.x + splitOffset, effUv.y)).r;
                vec4 centerCol = sampleClip(effUv);
                float b = sampleClipGlitchChannel(vec2(effUv.x - splitOffset, effUv.y)).b;
                c = vec4(r, centerCol.g, b, centerCol.a);
            } else {
                c = sampleClip(effUv);
            }

            if (uEffectPresetId > 0 && uEffectIntensity > 0.001) {
                if (uEffectPresetId == 2) {
                    float dist = length(effUv - vec2(0.5, 0.5));
                    float vig = smoothstep(0.25, 0.82, dist);
                    c.rgb *= mix(1.0, 1.0 - 0.80 * vig, clamp(uEffectIntensity, 0.0, 1.0));
                } else if (uEffectPresetId == 3) {
                    float scan = sin((effUv.y + uTimeSec * 0.05) * 650.0) * 0.5 + 0.5;
                    float lineFactor = clamp(scan * 0.30 + 0.80, 0.0, 1.0);
                    vec3 vhsCol = c.rgb * lineFactor * vec3(1.06, 1.0, 0.90);
                    c.rgb = mix(c.rgb, vhsCol, clamp(uEffectIntensity, 0.0, 1.0));
                } else if (uEffectPresetId == 6) {
                    float cycle = mod(uTimeSec, 0.50);
                    float f = sin(cycle * 3.14159265 / 0.50);
                    float flash = pow(max(0.0, f), 6.0) * clamp(uEffectIntensity, 0.0, 1.0);
                    c.rgb = mix(c.rgb, vec3(1.0), flash * 0.85);
                } else if (uEffectPresetId == 7) {
                    float glowLuma = dot(c.rgb, vec3(0.2126, 0.7152, 0.0722));
                    float glowWeight = smoothstep(0.35, 0.85, glowLuma);
                    vec3 glowCol = c.rgb + vec3(0.28, 0.22, 0.35) * glowWeight;
                    c.rgb = mix(c.rgb, glowCol, clamp(uEffectIntensity, 0.0, 1.0));
                }
            }

            c.rgb = applyFilter(c.rgb, uFilterPresetId, uFilterIntensity);
            outColor = vec4(c.rgb, 1.0);
        }
    """.trimIndent()

    // Program 3: Dual-Texture Transition Program (Compiled lazily only during transitions).
    private val transitionFragmentShaderSource = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;

        uniform samplerExternalOES uTexA;
        uniform samplerExternalOES uTexB;
        uniform sampler2D uBlurTexA;
        uniform sampler2D uBlurTexB;
        uniform int uUseBlurTexA;
        uniform int uUseBlurTexB;
        uniform mat4 uMatA;
        uniform mat4 uMatB;
        uniform vec2 uCropA;
        uniform vec2 uCropB;
        uniform float uP;
        uniform int uType;
        uniform float uAspect;

        uniform vec4 uAdjA0;
        uniform vec4 uAdjA1;
        uniform vec4 uAdjA2;
        uniform vec4 uAdjB0;
        uniform vec4 uAdjB1;
        uniform vec4 uAdjB2;
        uniform vec2 uTexelSize;

        uniform mat4 uFgNormMatA;
        uniform mat4 uFgNormMatB;
        uniform mat4 uBgMatA;
        uniform mat4 uBgMatB;
        uniform int uBgModeA;
        uniform int uBgModeB;
        uniform vec4 uBgParamsA;
        uniform vec4 uBgParamsB;
        uniform float uOpacityA;
        uniform float uOpacityB;

        uniform int uFilterPresetId;
        uniform float uFilterIntensity;
        uniform int uEffectPresetId;
        uniform float uEffectIntensity;
        uniform float uTimeSec;

        uniform int uChromaEnabledA;
        uniform vec3 uChromaKeyRgbA;
        uniform float uChromaThresholdA;
        uniform float uChromaBlendA;
        uniform int uChromaEnabledB;
        uniform vec3 uChromaKeyRgbB;
        uniform float uChromaThresholdB;
        uniform float uChromaBlendB;

        in vec2 vUV;
        out vec4 outColor;

        float computeChromaAlpha(vec3 rgb, int enabled, vec3 keyRgb, float threshold, float shadowParam) {
            if (enabled == 0 || threshold <= 0.001) return 1.0;
            float y1 = dot(rgb, vec3(0.299, 0.587, 0.114));
            float cb1 = (rgb.b - y1) * 0.564;
            float cr1 = (rgb.r - y1) * 0.713;
            float yKey = dot(keyRgb, vec3(0.299, 0.587, 0.114));
            float cbKey = (keyRgb.b - yKey) * 0.564;
            float crKey = (keyRgb.r - yKey) * 0.713;
            float chromaDist = length(vec2(cb1 - cbKey, cr1 - crKey));
            float lumaDiff = abs(y1 - yKey);
            float shadowNorm = clamp(shadowParam / 0.40, 0.0, 1.0);
            float lumaWeight = mix(0.55, 0.18, shadowNorm);
            float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
            float feather = mix(0.02, 0.14, shadowNorm);
            return smoothstep(threshold, threshold + feather, totalDist);
        }

        vec4 applyColorAdjust(samplerExternalOES tex, vec2 uv, vec4 adj0, vec4 adj1, vec4 adj2, vec2 texelSize) {
            if (dot(abs(adj0), vec4(1.0)) == 0.0 &&
                dot(abs(adj1), vec4(1.0)) == 0.0 &&
                dot(abs(adj2), vec4(1.0)) == 0.0) {
                return texture(tex, uv);
            }

            float brightness = adj0.x;
            float contrast   = adj0.y;
            float saturation = adj0.z;
            float exposure   = adj0.w;

            float warmth     = adj1.x;
            float tint       = adj1.y;
            float highlights = adj1.z;
            float shadows    = adj1.w;

            float sharpness  = adj2.x;
            float vignette   = adj2.y;
            float clarity    = adj2.z;
            float uhd        = adj2.w;

            vec4 color = texture(tex, uv);

            if (sharpness > 0.001) {
                vec3 nLeft  = texture(tex, uv - vec2(texelSize.x, 0.0)).rgb;
                vec3 nRight = texture(tex, uv + vec2(texelSize.x, 0.0)).rgb;
                vec3 nDown  = texture(tex, uv - vec2(0.0, texelSize.y)).rgb;
                vec3 nUp    = texture(tex, uv + vec2(0.0, texelSize.y)).rgb;
                vec3 neighbors = nLeft + nRight + nDown + nUp;
                color.rgb += (color.rgb * 4.0 - neighbors) * (sharpness * 1.2);
            }

            if (abs(clarity) > 0.001) {
                vec2 cStep = texelSize * 2.2;
                vec3 cAvg = (
                    texture(tex, uv + vec2( cStep.x,  cStep.y)).rgb +
                    texture(tex, uv + vec2(-cStep.x,  cStep.y)).rgb +
                    texture(tex, uv + vec2( cStep.x, -cStep.y)).rgb +
                    texture(tex, uv + vec2(-cStep.x, -cStep.y)).rgb
                ) * 0.25;
                float cLuma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
                float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
                vec3 localDetail = clamp(color.rgb - cAvg, -0.35, 0.35);
                color.rgb += localDetail * (clarity * 0.85 * midWeight);
            }

            if (uhd > 0.001) {
                vec3 uL = texture(tex, uv - vec2(texelSize.x, 0.0)).rgb;
                vec3 uR = texture(tex, uv + vec2(texelSize.x, 0.0)).rgb;
                vec3 uD = texture(tex, uv - vec2(0.0, texelSize.y)).rgb;
                vec3 uU = texture(tex, uv + vec2(0.0, texelSize.y)).rgb;
                vec3 fineAvg = (uL + uR + uD + uU) * 0.25;
                vec3 fineDetail = clamp(color.rgb - fineAvg, -0.22, 0.22);

                vec2 uStep2 = texelSize * 2.0;
                vec3 wideAvg = (
                    texture(tex, uv + vec2( uStep2.x,  uStep2.y)).rgb +
                    texture(tex, uv + vec2(-uStep2.x,  uStep2.y)).rgb +
                    texture(tex, uv + vec2( uStep2.x, -uStep2.y)).rgb +
                    texture(tex, uv + vec2(-uStep2.x, -uStep2.y)).rgb
                ) * 0.25;
                vec3 structDetail = clamp(color.rgb - wideAvg, -0.20, 0.20);

                color.rgb += fineDetail * (uhd * 1.15) + structDetail * (uhd * 0.42);
                color.rgb = (color.rgb - 0.5) * (1.0 + uhd * 0.14) + 0.5;
                float uLuma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
                color.rgb = mix(vec3(uLuma), color.rgb, 1.0 + uhd * 0.12);
            }

            color.rgb *= exp2(exposure * 1.2);
            color.rgb += brightness * 0.35;

            float luma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
            float shadowWeight = (1.0 - clamp(luma, 0.0, 1.0)) * (1.0 - clamp(luma, 0.0, 1.0));
            float highlightWeight = clamp(luma, 0.0, 1.0) * clamp(luma, 0.0, 1.0);
            color.rgb += (shadows * shadowWeight + highlights * highlightWeight) * 0.35;

            color.rgb = (color.rgb - 0.5) * (1.0 + contrast * 0.85) + 0.5;

            float lumaAfter = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
            color.rgb = mix(vec3(lumaAfter), color.rgb, max(0.0, 1.0 + saturation));

            color.r += warmth * 0.12;
            color.b -= warmth * 0.12;
            color.g -= tint * 0.10;
            color.r += tint * 0.05;
            color.b += tint * 0.05;

            float dist = length(uv - vec2(0.5, 0.5));
            float vigFactor = smoothstep(0.25, 0.85, dist);
            if (vignette > 0.0) {
                color.rgb *= max(0.0, 1.0 - vignette * vigFactor);
            } else if (vignette < 0.0) {
                color.rgb *= (1.0 + vignette * vigFactor);
            }

            color.rgb = clamp(color.rgb, 0.0, 1.0);
            return color;
        }

        vec4 sampleGaussianBgA(vec2 canvasUv, vec2 bgUv, float blurLevel) {
            if (blurLevel <= 0.001 || uUseBlurTexA == 0) {
                return vec4(texture(uTexA, clamp(bgUv, 0.001, 0.999)).rgb * 0.88, 1.0);
            }
            vec3 blurred = texture(uBlurTexA, clamp(canvasUv, 0.0, 1.0)).rgb;
            if (blurLevel < 0.06) {
                vec3 sharp = texture(uTexA, clamp(bgUv, 0.001, 0.999)).rgb;
                blurred = mix(sharp, blurred, smoothstep(0.0, 0.06, blurLevel));
            }
            return vec4(blurred * 0.88, 1.0);
        }

        vec4 sampleGaussianBgB(vec2 canvasUv, vec2 bgUv, float blurLevel) {
            if (blurLevel <= 0.001 || uUseBlurTexB == 0) {
                return vec4(texture(uTexB, clamp(bgUv, 0.001, 0.999)).rgb * 0.88, 1.0);
            }
            vec3 blurred = texture(uBlurTexB, clamp(canvasUv, 0.0, 1.0)).rgb;
            if (blurLevel < 0.06) {
                vec3 sharp = texture(uTexB, clamp(bgUv, 0.001, 0.999)).rgb;
                blurred = mix(sharp, blurred, smoothstep(0.0, 0.06, blurLevel));
            }
            return vec4(blurred * 0.88, 1.0);
        }

        vec4 sampleClipA(vec2 uv) {
            vec2 cropUv = (uv - 0.5) * uCropA + 0.5;
            vec2 fgCoord = (uFgNormMatA * vec4(cropUv, 0.0, 1.0)).xy;
            float edgeDist = min(min(fgCoord.x, 1.0 - fgCoord.x), min(fgCoord.y, 1.0 - fgCoord.y));
            // Deterministic texel feather avoids 2x2 quad fwidth() derivative spikes across Slide seams
            float feather = max(max(uTexelSize.x, uTexelSize.y) * 1.5, 0.0005);
            float fgAlpha = smoothstep(-feather, 0.0, edgeDist);
            fgAlpha *= clamp(uOpacityA, 0.0, 1.0);

            // Single applyColorAdjust call site per clip reduces shader compiler expansion overhead.
            vec4 fg = vec4(0.0);
            if (fgAlpha > 0.0) {
                vec2 texUv = (uMatA * vec4(clamp(fgCoord, 0.0, 1.0), 0.0, 1.0)).xy;
                fg = applyColorAdjust(uTexA, texUv, uAdjA0, uAdjA1, uAdjA2, uTexelSize);
                if (uChromaEnabledA == 1) {
                    fgAlpha *= computeChromaAlpha(fg.rgb, uChromaEnabledA, uChromaKeyRgbA, uChromaThresholdA, uChromaBlendA);
                }
            }
            if (fgAlpha >= 0.999) {
                return fg;
            }

            vec4 bg = vec4(0.0, 0.0, 0.0, 1.0);
            if (fgAlpha < 0.999) {
                if (uBgModeA == 1) {
                    bg = vec4(uBgParamsA.rgb, 1.0);
                } else if (uBgModeA == 2) {
                    vec2 bgUv = (uBgMatA * vec4(cropUv, 0.0, 1.0)).xy;
                    bg = sampleGaussianBgA(uv, bgUv, uBgParamsA.a);
                } else if (uBgModeA == 3) {
                    int gIdx = int(uBgParamsA.r + 0.5);
                    vec3 cTop = vec3(0.12, 0.05, 0.25);
                    vec3 cBot = vec3(0.55, 0.10, 0.45);
                    if (gIdx == 1) {
                        cTop = vec3(0.05, 0.10, 0.25);
                        cBot = vec3(0.00, 0.50, 0.65);
                    } else if (gIdx == 2) {
                        cTop = vec3(0.65, 0.20, 0.10);
                        cBot = vec3(0.25, 0.05, 0.15);
                    } else if (gIdx == 3) {
                        cTop = vec3(0.05, 0.20, 0.15);
                        cBot = vec3(0.10, 0.45, 0.40);
                    } else if (gIdx == 4) {
                        cTop = vec3(0.10, 0.12, 0.28);
                        cBot = vec3(0.60, 0.25, 0.35);
                    } else if (gIdx == 5) {
                        cTop = vec3(0.20, 0.20, 0.22);
                        cBot = vec3(0.04, 0.04, 0.05);
                    }
                    bg = vec4(mix(cTop, cBot, cropUv.y), 1.0);
                }
            }

            if (fgAlpha <= 0.0) return bg;
            return mix(bg, fg, fgAlpha);
        }

        vec4 sampleClipB(vec2 uv) {
            vec2 cropUv = (uv - 0.5) * uCropB + 0.5;
            vec2 fgCoord = (uFgNormMatB * vec4(cropUv, 0.0, 1.0)).xy;
            float edgeDist = min(min(fgCoord.x, 1.0 - fgCoord.x), min(fgCoord.y, 1.0 - fgCoord.y));
            // Deterministic texel feather avoids 2x2 quad fwidth() derivative spikes across Slide seams
            float feather = max(max(uTexelSize.x, uTexelSize.y) * 1.5, 0.0005);
            float fgAlpha = smoothstep(-feather, 0.0, edgeDist);
            fgAlpha *= clamp(uOpacityB, 0.0, 1.0);

            vec4 fg = vec4(0.0);
            if (fgAlpha > 0.0) {
                vec2 texUv = (uMatB * vec4(clamp(fgCoord, 0.0, 1.0), 0.0, 1.0)).xy;
                fg = applyColorAdjust(uTexB, texUv, uAdjB0, uAdjB1, uAdjB2, uTexelSize);
                if (uChromaEnabledB == 1) {
                    fgAlpha *= computeChromaAlpha(fg.rgb, uChromaEnabledB, uChromaKeyRgbB, uChromaThresholdB, uChromaBlendB);
                }
            }
            if (fgAlpha >= 0.999) {
                return fg;
            }

            vec4 bg = vec4(0.0, 0.0, 0.0, 1.0);
            if (fgAlpha < 0.999) {
                if (uBgModeB == 1) {
                    bg = vec4(uBgParamsB.rgb, 1.0);
                } else if (uBgModeB == 2) {
                    vec2 bgUv = (uBgMatB * vec4(cropUv, 0.0, 1.0)).xy;
                    bg = sampleGaussianBgB(uv, bgUv, uBgParamsB.a);
                } else if (uBgModeB == 3) {
                    int gIdx = int(uBgParamsB.r + 0.5);
                    vec3 cTop = vec3(0.12, 0.05, 0.25);
                    vec3 cBot = vec3(0.55, 0.10, 0.45);
                    if (gIdx == 1) {
                        cTop = vec3(0.05, 0.10, 0.25);
                        cBot = vec3(0.00, 0.50, 0.65);
                    } else if (gIdx == 2) {
                        cTop = vec3(0.65, 0.20, 0.10);
                        cBot = vec3(0.25, 0.05, 0.15);
                    } else if (gIdx == 3) {
                        cTop = vec3(0.05, 0.20, 0.15);
                        cBot = vec3(0.10, 0.45, 0.40);
                    } else if (gIdx == 4) {
                        cTop = vec3(0.10, 0.12, 0.28);
                        cBot = vec3(0.60, 0.25, 0.35);
                    } else if (gIdx == 5) {
                        cTop = vec3(0.20, 0.20, 0.22);
                        cBot = vec3(0.04, 0.04, 0.05);
                    }
                    bg = vec4(mix(cTop, cBot, cropUv.y), 1.0);
                }
            }

            if (fgAlpha <= 0.0) return bg;
            return mix(bg, fg, fgAlpha);
        }

        vec4 sA(vec2 uv) { return sampleClipA(uv); }
        vec4 sB(vec2 uv) { return sampleClipB(uv); }

        vec4 sampleScene(vec2 uv) {
            if (uType == 0) {
                return sA(uv);
            } else if (uType == 1) {
                return mix(sA(uv), sB(uv), uP);
            } else if (uType == 2) {
                if (uP < 0.5) {
                    float f = 1.0 - (uP * 2.0);
                    return sA(uv) * f;
                } else {
                    float f = (uP - 0.5) * 2.0;
                    return sB(uv) * f;
                }
            } else if (uType == 3) {
                if (uP < 0.5) {
                    float f = uP * 2.0;
                    return mix(sA(uv), vec4(1.0, 1.0, 1.0, 1.0), f);
                } else {
                    float f = (1.0 - uP) * 2.0;
                    return mix(sB(uv), vec4(1.0, 1.0, 1.0, 1.0), f);
                }
            } else if (uType == 4) {
                if (uv.x > 1.0 - uP) {
                    return sB(vec2(uv.x - (1.0 - uP), uv.y));
                } else {
                    return sA(vec2(uv.x + uP, uv.y));
                }
            } else if (uType == 5) {
                if (uv.x < uP) {
                    return sB(vec2(uv.x + (1.0 - uP), uv.y));
                } else {
                    return sA(vec2(uv.x - uP, uv.y));
                }
            } else if (uType == 6) {
                float sa = 1.0 + 0.8 * uP;
                vec4 a = sA((uv - 0.5) / sa + 0.5);
                vec4 b = sB(uv);
                return mix(a, b, uP);
            } else if (uType == 7) {
                float sa = max(0.1, 1.0 - 0.6 * uP);
                vec4 a = sA((uv - 0.5) / sa + 0.5);
                vec4 b = sB(uv);
                return mix(a, b, uP);
            } else if (uType == 8) {
                float feather = 0.05;
                float progress = uP * (1.0 + feather);
                float m = smoothstep(progress - feather, progress, uv.y);
                return mix(sB(uv), sA(uv), m);
            } else {
                return mix(sA(uv), sB(uv), uP);
            }
        }

        vec2 applyUvEffects(vec2 uv, int effectId, float intensity, float timeSec) {
            if (effectId == 0 || intensity <= 0.001) return uv;
            vec2 effUv = uv;
            if (effectId == 4) {
                float cycle = mod(timeSec, 0.85);
                float p = sin(cycle * 3.14159265 / 0.85);
                float pulse = pow(max(0.0, p), 4.0) * (0.08 * clamp(intensity, 0.0, 1.0));
                effUv = (effUv - 0.5) / (1.0 + pulse) + 0.5;
            } else if (effectId == 5) {
                float sX = sin(timeSec * 11.0) * 0.6 + sin(timeSec * 23.0) * 0.4;
                float sY = cos(timeSec * 13.0) * 0.6 + cos(timeSec * 29.0) * 0.4;
                vec2 shake = vec2(sX, sY) * (0.02 * clamp(intensity, 0.0, 1.0));
                effUv += shake;
            } else if (effectId == 8) {
                float minGrid = 20.0;
                float maxGrid = 180.0;
                float grid = mix(maxGrid, minGrid, clamp(intensity, 0.0, 1.0));
                effUv = floor(effUv * grid) / grid;
            }
            return effUv;
        }

        vec3 applyFilter(vec3 inRgb, int presetId, float intensity) {
            if (presetId == 0 || intensity <= 0.001) return inRgb;
            float luma = dot(inRgb, vec3(0.2126, 0.7152, 0.0722));
            vec3 filtered = inRgb;

            if (presetId == 1) {
                vec3 sat = mix(vec3(luma), inRgb, 1.45);
                filtered = sat * sat * (3.0 - 2.0 * sat);
            } else if (presetId == 2) {
                filtered = inRgb * vec3(1.16, 1.05, 0.88) + vec3(0.06, 0.03, 0.0);
            } else if (presetId == 3) {
                vec3 coolTint = inRgb * vec3(0.88, 1.02, 1.20);
                filtered = coolTint + vec3(0.0, 0.02, 0.08) * (1.0 - luma);
            } else if (presetId == 4) {
                vec3 shadowTeal = vec3(-0.05, 0.08, 0.16) * (1.0 - luma);
                vec3 highlightOrange = vec3(0.18, 0.08, -0.06) * luma;
                filtered = inRgb + shadowTeal + highlightOrange;
                filtered = (filtered - 0.5) * 1.15 + 0.5;
            } else if (presetId == 5) {
                vec3 lifted = inRgb * 0.88 + vec3(0.08, 0.06, 0.04);
                vec3 sepia = vec3(luma * 1.15, luma * 0.95, luma * 0.78);
                filtered = mix(lifted, sepia, 0.55);
            } else if (presetId == 6) {
                float noirVal = smoothstep(0.10, 0.90, luma);
                filtered = vec3(noirVal);
            } else if (presetId == 7) {
                vec3 lifted = inRgb * 0.80 + 0.14;
                float lLuma = dot(lifted, vec3(0.2126, 0.7152, 0.0722));
                filtered = mix(vec3(lLuma), lifted, 0.70);
            } else if (presetId == 8) {
                vec3 neon;
                neon.r = inRgb.r * 1.30 + 0.12 * (1.0 - inRgb.g);
                neon.g = inRgb.g * 0.75;
                neon.b = inRgb.b * 1.40 + 0.15 * (1.0 - inRgb.r);
                filtered = mix(inRgb, neon, 0.85);
            } else if (presetId == 9) {
                vec3 amber = vec3(1.25, 1.04, 0.80);
                filtered = pow(clamp(inRgb * amber, 0.0, 1.0), vec3(0.90)) + vec3(0.07, 0.04, 0.0) * luma;
            } else if (presetId == 10) {
                vec3 crushed = max(vec3(0.0), (inRgb - 0.08) / 0.92);
                float cLuma = dot(crushed, vec3(0.2126, 0.7152, 0.0722));
                vec3 desat = mix(vec3(cLuma), crushed, 0.55);
                filtered = pow(clamp(desat, 0.0, 1.0), vec3(1.25));
            } else if (presetId == 11) {
                vec3 soft = (inRgb - 0.5) * 0.72 + 0.55;
                filtered = soft * vec3(1.06, 1.03, 1.09) + vec3(0.05, 0.05, 0.06);
            }

            filtered = clamp(filtered, 0.0, 1.0);
            return mix(inRgb, filtered, clamp(intensity, 0.0, 1.0));
        }

        void main() {
            vec2 effUv = applyUvEffects(vUV, uEffectPresetId, uEffectIntensity, uTimeSec);
            vec4 c;

            if (uEffectPresetId == 1 && uEffectIntensity > 0.001) {
                float splitOffset = 0.025 * clamp(uEffectIntensity, 0.0, 1.0);
                float r = sampleScene(vec2(effUv.x + splitOffset, effUv.y)).r;
                vec4 centerCol = sampleScene(effUv);
                float b = sampleScene(vec2(effUv.x - splitOffset, effUv.y)).b;
                c = vec4(r, centerCol.g, b, centerCol.a);
            } else {
                c = sampleScene(effUv);
            }

            if (uEffectPresetId > 0 && uEffectIntensity > 0.001) {
                if (uEffectPresetId == 2) {
                    float dist = length(effUv - vec2(0.5, 0.5));
                    float vig = smoothstep(0.25, 0.82, dist);
                    c.rgb *= mix(1.0, 1.0 - 0.80 * vig, clamp(uEffectIntensity, 0.0, 1.0));
                } else if (uEffectPresetId == 3) {
                    float scan = sin((effUv.y + uTimeSec * 0.05) * 650.0) * 0.5 + 0.5;
                    float lineFactor = clamp(scan * 0.30 + 0.80, 0.0, 1.0);
                    vec3 vhsCol = c.rgb * lineFactor * vec3(1.06, 1.0, 0.90);
                    c.rgb = mix(c.rgb, vhsCol, clamp(uEffectIntensity, 0.0, 1.0));
                } else if (uEffectPresetId == 6) {
                    float cycle = mod(uTimeSec, 0.50);
                    float f = sin(cycle * 3.14159265 / 0.50);
                    float flash = pow(max(0.0, f), 6.0) * clamp(uEffectIntensity, 0.0, 1.0);
                    c.rgb = mix(c.rgb, vec3(1.0), flash * 0.85);
                } else if (uEffectPresetId == 7) {
                    float glowLuma = dot(c.rgb, vec3(0.2126, 0.7152, 0.0722));
                    float glowWeight = smoothstep(0.35, 0.85, glowLuma);
                    vec3 glowCol = c.rgb + vec3(0.28, 0.22, 0.35) * glowWeight;
                    c.rgb = mix(c.rgb, glowCol, clamp(uEffectIntensity, 0.0, 1.0));
                }
            }

            c.rgb = applyFilter(c.rgb, uFilterPresetId, uFilterIntensity);
            outColor = vec4(c.rgb, 1.0);
        }
    """.trimIndent()

    private val overlayFastVertexShaderSource = """
        #version 300 es
        layout(location = 0) in vec4 aPos;
        layout(location = 1) in vec2 aUV;
        uniform mat4 uOverlayMat;
        uniform vec4 uCropBounds;
        out vec2 vTexUV;
        void main() {
            gl_Position = uOverlayMat * aPos;
            vTexUV = vec2(
                mix(uCropBounds.x, uCropBounds.z, aUV.x),
                mix(uCropBounds.y, uCropBounds.w, 1.0 - aUV.y)
            );
        }
    """.trimIndent()

    private val overlayFastFragmentShaderSource = """
        #version 300 es
        precision mediump float;
        uniform sampler2D uOverlayTex;
        uniform float uOverlayOpacity;
        in vec2 vTexUV;
        out vec4 outColor;
        void main() {
            vec4 texColor = texture(uOverlayTex, vTexUV);
            float finalAlpha = texColor.a * uOverlayOpacity;
            if (finalAlpha <= 0.001) {
                discard;
            }
            outColor = vec4(texColor.rgb, finalAlpha);
        }
    """.trimIndent()

    private val overlayVertexShaderSource = """
        #version 300 es
        layout(location = 0) in vec4 aPos;
        layout(location = 1) in vec2 aUV;
        uniform mat4 uOverlayMat;
        uniform vec4 uCropBounds;
        out vec2 vTexUV;
        out vec2 vLocalUV;
        void main() {
            gl_Position = uOverlayMat * aPos;
            vLocalUV = aUV;
            vTexUV = vec2(
                mix(uCropBounds.x, uCropBounds.z, aUV.x),
                mix(uCropBounds.y, uCropBounds.w, 1.0 - aUV.y)
            );
        }
    """.trimIndent()

    private val overlayFragmentShaderSource = """
        #version 300 es
        precision highp float;
        uniform sampler2D uOverlayTex;
        uniform float uOverlayOpacity;

        uniform int uChromaEnabled;
        uniform vec3 uChromaKeyRgb;
        uniform float uChromaThreshold;
        uniform float uChromaBlend;

        uniform int uMaskType;
        uniform float uMaskFeather;
        uniform int uMaskInvert;

        uniform float uAdjustBrightness;
        uniform float uAdjustContrast;
        uniform float uAdjustSaturation;
        uniform float uAdjustClarity;
        uniform float uAdjustUhd;
        uniform int uUseClipColorAdjust;
        uniform vec4 uClipAdj0;
        uniform vec4 uClipAdj1;
        uniform vec4 uClipAdj2;
        uniform vec2 uOverlayTexelSize;
        uniform vec4 uCropBounds;

        in vec2 vTexUV;
        in vec2 vLocalUV;
        out vec4 outColor;

        float sdHeart(vec2 p) {
            p.y = -p.y + 0.25;
            p.x = abs(p.x) * 1.15;
            if (p.y + p.x > 1.0) {
                return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355;
            }
            return sqrt(min(dot(p - vec2(0.0, 1.0), p - vec2(0.0, 1.0)),
                            dot(p - 0.5 * max(p.x + p.y, 0.0), p - 0.5 * max(p.x + p.y, 0.0)))) * sign(p.x - p.y);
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

        void main() {
            vec4 texColor = texture(uOverlayTex, vTexUV);

            float chromaAlpha = 1.0;
            if (uChromaEnabled == 1 && uChromaThreshold > 0.001) {
                float y1 = dot(texColor.rgb, vec3(0.299, 0.587, 0.114));
                float cb1 = (texColor.b - y1) * 0.564;
                float cr1 = (texColor.r - y1) * 0.713;
                float yKey = dot(uChromaKeyRgb, vec3(0.299, 0.587, 0.114));
                float cbKey = (uChromaKeyRgb.b - yKey) * 0.564;
                float crKey = (uChromaKeyRgb.r - yKey) * 0.713;
                float chromaDist = length(vec2(cb1 - cbKey, cr1 - crKey));
                float lumaDiff = abs(y1 - yKey);
                float shadowNorm = clamp(uChromaBlend / 0.40, 0.0, 1.0);
                float lumaWeight = mix(0.55, 0.18, shadowNorm);
                float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
                float feather = mix(0.02, 0.14, shadowNorm);
                chromaAlpha = smoothstep(uChromaThreshold, uChromaThreshold + feather, totalDist);
            }

            float maskAlpha = 1.0;
            if (uMaskType > 0) {
                vec2 p = (vLocalUV - 0.5) * 2.0;
                float d = 0.0;
                if (uMaskType == 1) {
                    d = length(p) - 0.85;
                } else if (uMaskType == 2) {
                    vec2 q = abs(p) - vec2(0.70);
                    d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - 0.15;
                } else if (uMaskType == 3) {
                    d = sdHeart(p);
                } else if (uMaskType == 4) {
                    d = sdStar5(p, 0.85, 0.45);
                } else if (uMaskType == 5) {
                    d = p.y;
                } else if (uMaskType == 6) {
                    d = abs(p.y) - 0.45;
                }
                float feather = max(uMaskFeather, 0.001);
                maskAlpha = 1.0 - smoothstep(-feather, feather + 0.005, d);
                if (uMaskInvert == 1) {
                    maskAlpha = 1.0 - maskAlpha;
                }
            }

            float finalAlpha = texColor.a * clamp(uOverlayOpacity, 0.0, 1.0) * chromaAlpha * maskAlpha;

            vec3 rgb = texColor.rgb;
            vec2 uvMin = uCropBounds.xy;
            vec2 uvMax = uCropBounds.zw;

            if (uUseClipColorAdjust == 1) {
                float cBrightness = uClipAdj0.x;
                float cContrast   = uClipAdj0.y;
                float cSaturation = uClipAdj0.z;
                float cExposure   = uClipAdj0.w;

                float cWarmth     = uClipAdj1.x;
                float cTint       = uClipAdj1.y;
                float cHighlights = uClipAdj1.z;
                float cShadows    = uClipAdj1.w;

                float cSharpness  = uClipAdj2.x;
                float cVignette   = uClipAdj2.y;
                float cClarity    = uClipAdj2.z;
                float cUhd        = uClipAdj2.w;

                if (cSharpness > 0.001) {
                    vec3 nLeft  = texture(uOverlayTex, clamp(vTexUV - vec2(uOverlayTexelSize.x, 0.0), uvMin, uvMax)).rgb;
                    vec3 nRight = texture(uOverlayTex, clamp(vTexUV + vec2(uOverlayTexelSize.x, 0.0), uvMin, uvMax)).rgb;
                    vec3 nDown  = texture(uOverlayTex, clamp(vTexUV - vec2(0.0, uOverlayTexelSize.y), uvMin, uvMax)).rgb;
                    vec3 nUp    = texture(uOverlayTex, clamp(vTexUV + vec2(0.0, uOverlayTexelSize.y), uvMin, uvMax)).rgb;
                    vec3 neighbors = nLeft + nRight + nDown + nUp;
                    rgb += (rgb * 4.0 - neighbors) * (cSharpness * 1.2);
                }

                if (abs(cClarity) > 0.001) {
                    vec2 cStep = uOverlayTexelSize * 2.2;
                    vec3 cAvg = (
                        texture(uOverlayTex, clamp(vTexUV + vec2( cStep.x,  cStep.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-cStep.x,  cStep.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2( cStep.x, -cStep.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-cStep.x, -cStep.y), uvMin, uvMax)).rgb
                    ) * 0.25;
                    float cLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
                    vec3 localDetail = clamp(rgb - cAvg, -0.35, 0.35);
                    rgb += localDetail * (cClarity * 0.85 * midWeight);
                }

                if (cUhd > 0.001) {
                    vec3 uL = texture(uOverlayTex, clamp(vTexUV - vec2(uOverlayTexelSize.x, 0.0), uvMin, uvMax)).rgb;
                    vec3 uR = texture(uOverlayTex, clamp(vTexUV + vec2(uOverlayTexelSize.x, 0.0), uvMin, uvMax)).rgb;
                    vec3 uD = texture(uOverlayTex, clamp(vTexUV - vec2(0.0, uOverlayTexelSize.y), uvMin, uvMax)).rgb;
                    vec3 uU = texture(uOverlayTex, clamp(vTexUV + vec2(0.0, uOverlayTexelSize.y), uvMin, uvMax)).rgb;
                    vec3 fineAvg = (uL + uR + uD + uU) * 0.25;
                    vec3 fineDetail = clamp(rgb - fineAvg, -0.22, 0.22);

                    vec2 uStep2 = uOverlayTexelSize * 2.0;
                    vec3 wideAvg = (
                        texture(uOverlayTex, clamp(vTexUV + vec2( uStep2.x,  uStep2.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-uStep2.x,  uStep2.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2( uStep2.x, -uStep2.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-uStep2.x, -uStep2.y), uvMin, uvMax)).rgb
                    ) * 0.25;
                    vec3 structDetail = clamp(rgb - wideAvg, -0.20, 0.20);

                    rgb += fineDetail * (cUhd * 1.15) + structDetail * (cUhd * 0.42);
                    rgb = (rgb - 0.5) * (1.0 + cUhd * 0.14) + 0.5;
                    float uLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    rgb = mix(vec3(uLuma), rgb, 1.0 + cUhd * 0.12);
                }

                rgb *= exp2(cExposure * 1.2);
                rgb += cBrightness * 0.35;

                float cLuma2 = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                float shadowWeight = (1.0 - clamp(cLuma2, 0.0, 1.0)) * (1.0 - clamp(cLuma2, 0.0, 1.0));
                float highlightWeight = clamp(cLuma2, 0.0, 1.0) * clamp(cLuma2, 0.0, 1.0);
                rgb += (cShadows * shadowWeight + cHighlights * highlightWeight) * 0.35;

                rgb = (rgb - 0.5) * (1.0 + cContrast * 0.85) + 0.5;

                float lumaAfter = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                rgb = mix(vec3(lumaAfter), rgb, max(0.0, 1.0 + cSaturation));

                rgb.r += cWarmth * 0.12;
                rgb.b -= cWarmth * 0.12;
                rgb.g -= cTint * 0.10;
                rgb.r += cTint * 0.05;
                rgb.b += cTint * 0.05;

                float dist = length(vLocalUV - vec2(0.5, 0.5));
                float vigFactor = smoothstep(0.25, 0.85, dist);
                if (cVignette > 0.0) {
                    rgb *= max(0.0, 1.0 - cVignette * vigFactor);
                } else if (cVignette < 0.0) {
                    rgb *= (1.0 + cVignette * vigFactor);
                }

                rgb = clamp(rgb, 0.0, 1.0);
            } else {
                if (abs(uAdjustClarity) > 0.001) {
                    vec2 cStep = uOverlayTexelSize * 2.2;
                    vec3 cAvg = (
                        texture(uOverlayTex, clamp(vTexUV + vec2( cStep.x,  cStep.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-cStep.x,  cStep.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2( cStep.x, -cStep.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-cStep.x, -cStep.y), uvMin, uvMax)).rgb
                    ) * 0.25;
                    float cLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
                    vec3 localDetail = clamp(rgb - cAvg, -0.35, 0.35);
                    rgb += localDetail * (uAdjustClarity * 0.85 * midWeight);
                }

                if (uAdjustUhd > 0.001) {
                    vec3 uL = texture(uOverlayTex, clamp(vTexUV - vec2(uOverlayTexelSize.x, 0.0), uvMin, uvMax)).rgb;
                    vec3 uR = texture(uOverlayTex, clamp(vTexUV + vec2(uOverlayTexelSize.x, 0.0), uvMin, uvMax)).rgb;
                    vec3 uD = texture(uOverlayTex, clamp(vTexUV - vec2(0.0, uOverlayTexelSize.y), uvMin, uvMax)).rgb;
                    vec3 uU = texture(uOverlayTex, clamp(vTexUV + vec2(0.0, uOverlayTexelSize.y), uvMin, uvMax)).rgb;
                    vec3 fineAvg = (uL + uR + uD + uU) * 0.25;
                    vec3 fineDetail = clamp(rgb - fineAvg, -0.22, 0.22);

                    vec2 uStep2 = uOverlayTexelSize * 2.0;
                    vec3 wideAvg = (
                        texture(uOverlayTex, clamp(vTexUV + vec2( uStep2.x,  uStep2.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-uStep2.x,  uStep2.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2( uStep2.x, -uStep2.y), uvMin, uvMax)).rgb +
                        texture(uOverlayTex, clamp(vTexUV + vec2(-uStep2.x, -uStep2.y), uvMin, uvMax)).rgb
                    ) * 0.25;
                    vec3 structDetail = clamp(rgb - wideAvg, -0.20, 0.20);

                    rgb += fineDetail * (uAdjustUhd * 1.15) + structDetail * (uAdjustUhd * 0.42);
                    rgb = (rgb - 0.5) * (1.0 + uAdjustUhd * 0.14) + 0.5;
                    float uLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    rgb = mix(vec3(uLuma), rgb, 1.0 + uAdjustUhd * 0.12);
                }

                rgb += uAdjustBrightness;
                rgb = (rgb - 0.5) * uAdjustContrast + 0.5;
                float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                rgb = mix(vec3(luma), rgb, uAdjustSaturation);
                rgb = clamp(rgb, 0.0, 1.0);
            }

            outColor = vec4(rgb, finalAlpha);
        }
    """.trimIndent()

    // Zero-copy direct OES fast overlay program: samples MediaCodec SurfaceTexture directly on FBO 0
    // with SurfaceTexture's transform matrix (uSTMatrix), avoiding intermediate FBO blits & VRAM allocations.
    private val overlayFastOesVertexShaderSource = """
        #version 300 es
        layout(location = 0) in vec4 aPos;
        layout(location = 1) in vec2 aUV;
        uniform mat4 uOverlayMat;
        uniform mat4 uSTMatrix;
        uniform vec4 uCropBounds;
        out vec2 vTexUV;
        void main() {
            gl_Position = uOverlayMat * aPos;
            float topDownU = mix(uCropBounds.x, uCropBounds.z, aUV.x);
            float topDownV = mix(uCropBounds.y, uCropBounds.w, 1.0 - aUV.y);
            vec2 oesPreUv = vec2(topDownU, 1.0 - topDownV);
            vTexUV = (uSTMatrix * vec4(oesPreUv, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val overlayFastOesFragmentShaderSource = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        uniform samplerExternalOES uOverlayTex;
        uniform float uOverlayOpacity;
        in vec2 vTexUV;
        out vec4 outColor;
        void main() {
            vec4 texColor = texture(uOverlayTex, vTexUV);
            float finalAlpha = texColor.a * uOverlayOpacity;
            if (finalAlpha <= 0.001) {
                discard;
            }
            outColor = vec4(texColor.rgb, finalAlpha);
        }
    """.trimIndent()

    // Zero-copy direct OES full overlay program (masks, chroma key, clip color adjustments).
    // Neighbor taps clamp inside crop bounds in pre-STMatrix space before applying uSTMatrix so
    // rotated (90/180/270 deg) or cropped hardware SurfaceTextures sample cleanly.
    private val overlayOesVertexShaderSource = """
        #version 300 es
        layout(location = 0) in vec4 aPos;
        layout(location = 1) in vec2 aUV;
        uniform mat4 uOverlayMat;
        uniform mat4 uSTMatrix;
        uniform vec4 uCropBounds;
        out vec2 vTexUV;
        out vec2 vPreUV;
        out vec2 vLocalUV;
        void main() {
            gl_Position = uOverlayMat * aPos;
            vLocalUV = aUV;
            float topDownU = mix(uCropBounds.x, uCropBounds.z, aUV.x);
            float topDownV = mix(uCropBounds.y, uCropBounds.w, 1.0 - aUV.y);
            vec2 oesPreUv = vec2(topDownU, 1.0 - topDownV);
            vPreUV = oesPreUv;
            vTexUV = (uSTMatrix * vec4(oesPreUv, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val overlayOesFragmentShaderSource = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;
        uniform samplerExternalOES uOverlayTex;
        uniform mat4 uSTMatrix;
        uniform float uOverlayOpacity;

        uniform int uChromaEnabled;
        uniform vec3 uChromaKeyRgb;
        uniform float uChromaThreshold;
        uniform float uChromaBlend;

        uniform int uMaskType;
        uniform float uMaskFeather;
        uniform int uMaskInvert;

        uniform float uAdjustBrightness;
        uniform float uAdjustContrast;
        uniform float uAdjustSaturation;
        uniform float uAdjustClarity;
        uniform float uAdjustUhd;
        uniform int uUseClipColorAdjust;
        uniform vec4 uClipAdj0;
        uniform vec4 uClipAdj1;
        uniform vec4 uClipAdj2;
        uniform vec2 uOverlayTexelSize;
        uniform vec4 uCropBounds;

        in vec2 vTexUV;
        in vec2 vPreUV;
        in vec2 vLocalUV;
        out vec4 outColor;

        vec3 sampleOesClamped(vec2 preUv, vec2 preMin, vec2 preMax) {
            vec2 clamped = clamp(preUv, preMin, preMax);
            vec2 mapped = (uSTMatrix * vec4(clamped, 0.0, 1.0)).xy;
            return texture(uOverlayTex, mapped).rgb;
        }

        float sdHeart(vec2 p) {
            p.y = -p.y + 0.25;
            p.x = abs(p.x) * 1.15;
            if (p.y + p.x > 1.0) {
                return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355;
            }
            return sqrt(min(dot(p - vec2(0.0, 1.0), p - vec2(0.0, 1.0)),
                            dot(p - 0.5 * max(p.x + p.y, 0.0), p - 0.5 * max(p.x + p.y, 0.0)))) * sign(p.x - p.y);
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

        void main() {
            vec4 texColor = texture(uOverlayTex, vTexUV);

            float chromaAlpha = 1.0;
            if (uChromaEnabled == 1 && uChromaThreshold > 0.001) {
                float y1 = dot(texColor.rgb, vec3(0.299, 0.587, 0.114));
                float cb1 = (texColor.b - y1) * 0.564;
                float cr1 = (texColor.r - y1) * 0.713;
                float yKey = dot(uChromaKeyRgb, vec3(0.299, 0.587, 0.114));
                float cbKey = (uChromaKeyRgb.b - yKey) * 0.564;
                float crKey = (uChromaKeyRgb.r - yKey) * 0.713;
                float chromaDist = length(vec2(cb1 - cbKey, cr1 - crKey));
                float lumaDiff = abs(y1 - yKey);
                float shadowNorm = clamp(uChromaBlend / 0.40, 0.0, 1.0);
                float lumaWeight = mix(0.55, 0.18, shadowNorm);
                float totalDist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));
                float feather = mix(0.02, 0.14, shadowNorm);
                chromaAlpha = smoothstep(uChromaThreshold, uChromaThreshold + feather, totalDist);
            }

            float maskAlpha = 1.0;
            if (uMaskType > 0) {
                vec2 p = (vLocalUV - 0.5) * 2.0;
                float d = 0.0;
                if (uMaskType == 1) {
                    d = length(p) - 0.85;
                } else if (uMaskType == 2) {
                    vec2 q = abs(p) - vec2(0.70);
                    d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - 0.15;
                } else if (uMaskType == 3) {
                    d = sdHeart(p);
                } else if (uMaskType == 4) {
                    d = sdStar5(p, 0.85, 0.45);
                } else if (uMaskType == 5) {
                    d = p.y;
                } else if (uMaskType == 6) {
                    d = abs(p.y) - 0.45;
                }
                float feather = max(uMaskFeather, 0.001);
                maskAlpha = 1.0 - smoothstep(-feather, feather + 0.005, d);
                if (uMaskInvert == 1) {
                    maskAlpha = 1.0 - maskAlpha;
                }
            }

            float finalAlpha = texColor.a * clamp(uOverlayOpacity, 0.0, 1.0) * chromaAlpha * maskAlpha;

            vec3 rgb = texColor.rgb;
            vec2 preMin = vec2(uCropBounds.x, 1.0 - uCropBounds.w);
            vec2 preMax = vec2(uCropBounds.z, 1.0 - uCropBounds.y);

            if (uUseClipColorAdjust == 1) {
                float cBrightness = uClipAdj0.x;
                float cContrast   = uClipAdj0.y;
                float cSaturation = uClipAdj0.z;
                float cExposure   = uClipAdj0.w;

                float cWarmth     = uClipAdj1.x;
                float cTint       = uClipAdj1.y;
                float cHighlights = uClipAdj1.z;
                float cShadows    = uClipAdj1.w;

                float cSharpness  = uClipAdj2.x;
                float cVignette   = uClipAdj2.y;
                float cClarity    = uClipAdj2.z;
                float cUhd        = uClipAdj2.w;

                if (cSharpness > 0.001) {
                    vec3 nLeft  = sampleOesClamped(vPreUV - vec2(uOverlayTexelSize.x, 0.0), preMin, preMax);
                    vec3 nRight = sampleOesClamped(vPreUV + vec2(uOverlayTexelSize.x, 0.0), preMin, preMax);
                    vec3 nDown  = sampleOesClamped(vPreUV - vec2(0.0, uOverlayTexelSize.y), preMin, preMax);
                    vec3 nUp    = sampleOesClamped(vPreUV + vec2(0.0, uOverlayTexelSize.y), preMin, preMax);
                    vec3 neighbors = nLeft + nRight + nDown + nUp;
                    rgb += (rgb * 4.0 - neighbors) * (cSharpness * 1.2);
                }

                if (abs(cClarity) > 0.001) {
                    vec2 cStep = uOverlayTexelSize * 2.2;
                    vec3 cAvg = (
                        sampleOesClamped(vPreUV + vec2( cStep.x,  cStep.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-cStep.x,  cStep.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2( cStep.x, -cStep.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-cStep.x, -cStep.y), preMin, preMax)
                    ) * 0.25;
                    float cLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
                    vec3 localDetail = clamp(rgb - cAvg, -0.35, 0.35);
                    rgb += localDetail * (cClarity * 0.85 * midWeight);
                }

                if (cUhd > 0.001) {
                    vec3 uL = sampleOesClamped(vPreUV - vec2(uOverlayTexelSize.x, 0.0), preMin, preMax);
                    vec3 uR = sampleOesClamped(vPreUV + vec2(uOverlayTexelSize.x, 0.0), preMin, preMax);
                    vec3 uD = sampleOesClamped(vPreUV - vec2(0.0, uOverlayTexelSize.y), preMin, preMax);
                    vec3 uU = sampleOesClamped(vPreUV + vec2(0.0, uOverlayTexelSize.y), preMin, preMax);
                    vec3 fineAvg = (uL + uR + uD + uU) * 0.25;
                    vec3 fineDetail = clamp(rgb - fineAvg, -0.22, 0.22);

                    vec2 uStep2 = uOverlayTexelSize * 2.0;
                    vec3 wideAvg = (
                        sampleOesClamped(vPreUV + vec2( uStep2.x,  uStep2.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-uStep2.x,  uStep2.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2( uStep2.x, -uStep2.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-uStep2.x, -uStep2.y), preMin, preMax)
                    ) * 0.25;
                    vec3 structDetail = clamp(rgb - wideAvg, -0.20, 0.20);

                    rgb += fineDetail * (cUhd * 1.15) + structDetail * (cUhd * 0.42);
                    rgb = (rgb - 0.5) * (1.0 + cUhd * 0.14) + 0.5;
                    float uLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    rgb = mix(vec3(uLuma), rgb, 1.0 + cUhd * 0.12);
                }

                rgb *= exp2(cExposure * 1.2);
                rgb += cBrightness * 0.35;

                float cLuma2 = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                float shadowWeight = (1.0 - clamp(cLuma2, 0.0, 1.0)) * (1.0 - clamp(cLuma2, 0.0, 1.0));
                float highlightWeight = clamp(cLuma2, 0.0, 1.0) * clamp(cLuma2, 0.0, 1.0);
                rgb += (cShadows * shadowWeight + cHighlights * highlightWeight) * 0.35;

                rgb = (rgb - 0.5) * (1.0 + cContrast * 0.85) + 0.5;

                float lumaAfter = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                rgb = mix(vec3(lumaAfter), rgb, max(0.0, 1.0 + cSaturation));

                rgb.r += cWarmth * 0.12;
                rgb.b -= cWarmth * 0.12;
                rgb.g -= cTint * 0.10;
                rgb.r += cTint * 0.05;
                rgb.b += cTint * 0.05;

                float dist = length(vLocalUV - vec2(0.5, 0.5));
                float vigFactor = smoothstep(0.25, 0.85, dist);
                if (cVignette > 0.0) {
                    rgb *= max(0.0, 1.0 - cVignette * vigFactor);
                } else if (cVignette < 0.0) {
                    rgb *= (1.0 + cVignette * vigFactor);
                }

                rgb = clamp(rgb, 0.0, 1.0);
            } else {
                if (abs(uAdjustClarity) > 0.001) {
                    vec2 cStep = uOverlayTexelSize * 2.2;
                    vec3 cAvg = (
                        sampleOesClamped(vPreUV + vec2( cStep.x,  cStep.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-cStep.x,  cStep.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2( cStep.x, -cStep.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-cStep.x, -cStep.y), preMin, preMax)
                    ) * 0.25;
                    float cLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    float midWeight = clamp(4.0 * cLuma * (1.0 - cLuma) + 0.22, 0.0, 1.0);
                    vec3 localDetail = clamp(rgb - cAvg, -0.35, 0.35);
                    rgb += localDetail * (uAdjustClarity * 0.85 * midWeight);
                }

                if (uAdjustUhd > 0.001) {
                    vec3 uL = sampleOesClamped(vPreUV - vec2(uOverlayTexelSize.x, 0.0), preMin, preMax);
                    vec3 uR = sampleOesClamped(vPreUV + vec2(uOverlayTexelSize.x, 0.0), preMin, preMax);
                    vec3 uD = sampleOesClamped(vPreUV - vec2(0.0, uOverlayTexelSize.y), preMin, preMax);
                    vec3 uU = sampleOesClamped(vPreUV + vec2(0.0, uOverlayTexelSize.y), preMin, preMax);
                    vec3 fineAvg = (uL + uR + uD + uU) * 0.25;
                    vec3 fineDetail = clamp(rgb - fineAvg, -0.22, 0.22);

                    vec2 uStep2 = uOverlayTexelSize * 2.0;
                    vec3 wideAvg = (
                        sampleOesClamped(vPreUV + vec2( uStep2.x,  uStep2.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-uStep2.x,  uStep2.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2( uStep2.x, -uStep2.y), preMin, preMax) +
                        sampleOesClamped(vPreUV + vec2(-uStep2.x, -uStep2.y), preMin, preMax)
                    ) * 0.25;
                    vec3 structDetail = clamp(rgb - wideAvg, -0.20, 0.20);

                    rgb += fineDetail * (uAdjustUhd * 1.15) + structDetail * (uAdjustUhd * 0.42);
                    rgb = (rgb - 0.5) * (1.0 + uAdjustUhd * 0.14) + 0.5;
                    float uLuma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                    rgb = mix(vec3(uLuma), rgb, 1.0 + uAdjustUhd * 0.12);
                }

                rgb += uAdjustBrightness;
                rgb = (rgb - 0.5) * uAdjustContrast + 0.5;
                float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                rgb = mix(vec3(luma), rgb, uAdjustSaturation);
                rgb = clamp(rgb, 0.0, 1.0);
            }

            outColor = vec4(rgb, finalAlpha);
        }
    """.trimIndent()

    private val mosaicVertexShaderSource = """
        #version 300 es
        layout(location = 0) in vec4 aPos;
        layout(location = 1) in vec2 aUV;
        uniform mat4 uMosaicMvp;
        out vec2 vLocalUV;
        out vec2 vScreenUV;
        void main() {
            gl_Position = uMosaicMvp * aPos;
            vLocalUV = aUV;
            vScreenUV = (gl_Position.xy / gl_Position.w) * 0.5 + 0.5;
        }
    """.trimIndent()

    private val mosaicFragmentShaderSource = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;

        uniform samplerExternalOES uVideoTex;
        uniform sampler2D uBlurTex;
        uniform int uUseBlurTex;
        uniform mat4 uVideoMat;
        uniform vec2 uCrop;
        uniform int uMosaicStyle;
        uniform float uMosaicIntensity;
        uniform float uMosaicFeather;
        uniform float uOpacity;
        uniform vec2 uTexelSize;

        in vec2 vLocalUV;
        in vec2 vScreenUV;
        out vec4 outColor;

        vec4 sampleVid(vec2 suv) {
            vec2 cropUv = (suv - 0.5) * uCrop + 0.5;
            vec2 vidUv = (uVideoMat * vec4(cropUv, 0.0, 1.0)).xy;
            return texture(uVideoTex, clamp(vidUv, 0.001, 0.999));
        }

        void main() {
            float edgeDist = min(min(vLocalUV.x, 1.0 - vLocalUV.x), min(vLocalUV.y, 1.0 - vLocalUV.y));
            float feather = max(0.001, uMosaicFeather);
            float edgeAlpha = smoothstep(0.0, feather, edgeDist);
            if (edgeAlpha <= 0.001) {
                discard;
            }

            vec4 finalColor = vec4(0.0, 0.0, 0.0, 1.0);

            if (uMosaicStyle == 0) {
                float blockSpan = max(0.005, uMosaicIntensity * 0.06);
                vec2 blockUv = floor(vScreenUV / blockSpan) * blockSpan + blockSpan * 0.5;
                finalColor = sampleVid(blockUv);
            } else if (uMosaicStyle == 1) {
                if (uUseBlurTex == 1) {
                    finalColor = vec4(texture(uBlurTex, clamp(vScreenUV, 0.0, 1.0)).rgb, 1.0);
                } else {
                    finalColor = sampleVid(vScreenUV);
                }
            } else if (uMosaicStyle == 2) {
                float dotSpacing = max(0.008, uMosaicIntensity * 0.045);
                vec2 cell = fract(vScreenUV / dotSpacing) - 0.5;
                float dist = length(cell);
                vec2 centerUv = floor(vScreenUV / dotSpacing) * dotSpacing + dotSpacing * 0.5;
                vec4 centerCol = sampleVid(centerUv);
                float luma = dot(centerCol.rgb, vec3(0.299, 0.587, 0.114));
                float dotRadius = 0.46 * (1.0 - luma * 0.5);
                float dotMask = smoothstep(dotRadius, dotRadius - 0.06, dist);
                vec3 dotColor = mix(vec3(0.06, 0.06, 0.08), centerCol.rgb * 1.25, dotMask);
                finalColor = vec4(dotColor, 1.0);
            } else if (uMosaicStyle == 3) {
                finalColor = vec4(0.04, 0.04, 0.05, 1.0);
            } else if (uMosaicStyle == 4) {
                float span = max(0.008, uMosaicIntensity * 0.065);
                vec2 p = vScreenUV / span;
                vec2 id = floor(p);
                vec2 f = fract(p) - 0.5;
                float diamond = step(abs(f.x) + abs(f.y), 0.5);
                vec2 cellCenter = (id + 0.5 + (1.0 - diamond) * sign(f) * 0.5) * span;
                finalColor = sampleVid(cellCenter);
            } else if (uMosaicStyle == 5) {
                vec2 grainCell = floor(vScreenUV * 260.0);
                float h1 = fract(sin(dot(grainCell, vec2(12.9898, 78.233))) * 43758.5453);
                float h2 = fract(sin(dot(grainCell, vec2(93.9898, 67.345))) * 24634.6345);
                vec2 jitter = (vec2(h1, h2) - 0.5) * max(0.008, uMosaicIntensity * 0.045);
                finalColor = sampleVid(vScreenUV + jitter);
            } else if (uMosaicStyle == 6) {
                float band = max(0.006, uMosaicIntensity * 0.035);
                float bandY = floor(vScreenUV.y / band) * band + band * 0.5;
                float localY = fract(vScreenUV.y / band);
                float bandX = band * 0.6;
                float sampleX = floor(vScreenUV.x / bandX) * bandX + bandX * 0.5;
                vec4 col = sampleVid(vec2(sampleX, bandY));
                float scan = mix(0.62, 1.0, smoothstep(0.0, 0.25, localY) * smoothstep(1.0, 0.75, localY));
                finalColor = vec4(col.rgb * scan, 1.0);
            } else if (uMosaicStyle == 7) {
                finalColor = vec4(0.94, 0.95, 0.97, 1.0);
            }

            outColor = vec4(finalColor.rgb, finalColor.a * edgeAlpha * uOpacity);
        }
    """.trimIndent()

    private val quadVertices = floatArrayOf(
        -1.0f, -1.0f, 0.0f, 0.0f,
         1.0f, -1.0f, 1.0f, 0.0f,
        -1.0f,  1.0f, 0.0f, 1.0f,
         1.0f,  1.0f, 1.0f, 1.0f
    )

    fun init() {
        // Clear any stale handles from a previous/lost EGL context so every shader program
        // (including lazily compiled grade/overlay/mosaic programs) recompiles cleanly.
        baseUniforms.programId = 0
        gradeEffectUniforms.programId = 0
        transitionUniforms.programId = 0
        overlayFastProgramId = 0
        overlayProgramId = 0
        overlayFastOesProgramId = 0
        overlayOesProgramId = 0
        oesOverlayFailed = false
        mosaicProgramId = 0
        inOverlayBatch = false
        batchBoundProgramId = 0
        batchBoundTexId = 0
        batchBoundOesTexId = 0
        vaoId = 0
        vboId = 0
        texAId = 0
        texBId = 0
        glRenderer = ""
        glVersion = ""
        programBinarySupported = null
        blurPipeline.resetHandlesOnContextLost()

        // Base passthrough program: compiled immediately in < 10ms
        baseUniforms.programId = buildProgram("BasePassthrough", vertexShaderSource, baseFragmentShaderSource)
        initBaseUniforms()

        // Eagerly probe/compile the tiny Direct OES fast overlay program (< 2ms) so
        // supportsDirectOesOverlay is 100% accurate BEFORE frame 0 on Mali-G52 (Android 11)
        // and ANGLE (Android 16) GPUs, preventing first-frame invisible PIPs.
        getOrCompileOverlayFastOesProgram()

        // Load Transition program during init() only if its binary is already cached on disk (~2ms);
        // never synchronously invoke mali-compiler for the full transition shader on surface init.
        tryPreloadTransitionProgramFromDisk()

        // Setup VAO & VBO
        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        vaoId = vaos[0]
        GLES30.glBindVertexArray(vaoId)

        val vbos = IntArray(1)
        GLES30.glGenBuffers(1, vbos, 0)
        vboId = vbos[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)

        val buffer: FloatBuffer = ByteBuffer.allocateDirect(quadVertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(quadVertices)
        buffer.position(0)

        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            quadVertices.size * 4,
            buffer,
            GLES30.GL_STATIC_DRAW
        )

        // aPos: location 0, 2 floats, stride = 16
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)

        // aUV: location 1, 2 floats, stride = 16, offset = 8
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)

        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        // Generate 2 external textures
        val textures = IntArray(2)
        GLES30.glGenTextures(2, textures, 0)
        texAId = textures[0]
        texBId = textures[1]

        setupExternalTexture(texAId)
        setupExternalTexture(texBId)
    }

    /**
     * Eagerly compiles all shader programs (GradeEffect, Transition, Overlay, Mosaic) and
     * disables the per-frame lazy-compile budget. Intended for offline export so frame 0
     * never drops filters, transitions, text, stickers, PIP, or mosaic layers.
     */
    fun precompileAllPrograms() {
        unlimitedLazyCompile = true
        lazyCompileBudgetRemaining = Int.MAX_VALUE
        try { getOrCompileGradeEffectProgram() } catch (_: Throwable) {}
        try { getOrCompileTransitionProgram(forceCompile = true) } catch (_: Throwable) {}
        try { getOrCompileOverlayFastProgram() } catch (_: Throwable) {}
        try { getOrCompileOverlayProgram() } catch (_: Throwable) {}
        try { getOrCompileMosaicProgram() } catch (_: Throwable) {}
    }

    private fun initBaseUniforms() {
        val p = baseUniforms.programId
        baseUniforms.uTexALoc = GLES30.glGetUniformLocation(p, "uTexA")
        baseUniforms.uMatALoc = GLES30.glGetUniformLocation(p, "uMatA")
        baseUniforms.uCropALoc = GLES30.glGetUniformLocation(p, "uCropA")
        baseUniforms.uOpacityALoc = GLES30.glGetUniformLocation(p, "uOpacityA")
        baseUniforms.uFgNormMatALoc = GLES30.glGetUniformLocation(p, "uFgNormMatA")
        baseUniforms.uBgMatALoc = GLES30.glGetUniformLocation(p, "uBgMatA")
        baseUniforms.uBgModeALoc = GLES30.glGetUniformLocation(p, "uBgModeA")
        baseUniforms.uBgParamsALoc = GLES30.glGetUniformLocation(p, "uBgParamsA")
        baseUniforms.uTexelSizeLoc = GLES30.glGetUniformLocation(p, "uTexelSize")
        baseUniforms.uBlurTexALoc = GLES30.glGetUniformLocation(p, "uBlurTexA")
        baseUniforms.uUseBlurTexALoc = GLES30.glGetUniformLocation(p, "uUseBlurTexA")
    }

    private fun getOrCompileGradeEffectProgram(): Int {
        if (gradeEffectUniforms.programId != 0) return gradeEffectUniforms.programId
        if (lazyCompileBudgetRemaining <= 0) return baseUniforms.programId
        lazyCompileBudgetRemaining--
        gradeEffectUniforms.programId = buildProgram("GradeEffect", vertexShaderSource, gradeEffectFragmentShaderSource)
        val p = gradeEffectUniforms.programId
        gradeEffectUniforms.uTexALoc = GLES30.glGetUniformLocation(p, "uTexA")
        gradeEffectUniforms.uMatALoc = GLES30.glGetUniformLocation(p, "uMatA")
        gradeEffectUniforms.uCropALoc = GLES30.glGetUniformLocation(p, "uCropA")
        gradeEffectUniforms.uOpacityALoc = GLES30.glGetUniformLocation(p, "uOpacityA")
        gradeEffectUniforms.uFgNormMatALoc = GLES30.glGetUniformLocation(p, "uFgNormMatA")
        gradeEffectUniforms.uBgMatALoc = GLES30.glGetUniformLocation(p, "uBgMatA")
        gradeEffectUniforms.uBgModeALoc = GLES30.glGetUniformLocation(p, "uBgModeA")
        gradeEffectUniforms.uBgParamsALoc = GLES30.glGetUniformLocation(p, "uBgParamsA")
        gradeEffectUniforms.uTexelSizeLoc = GLES30.glGetUniformLocation(p, "uTexelSize")
        gradeEffectUniforms.uBlurTexALoc = GLES30.glGetUniformLocation(p, "uBlurTexA")
        gradeEffectUniforms.uUseBlurTexALoc = GLES30.glGetUniformLocation(p, "uUseBlurTexA")
        gradeEffectUniforms.uAdjA0Loc = GLES30.glGetUniformLocation(p, "uAdjA0")
        gradeEffectUniforms.uAdjA1Loc = GLES30.glGetUniformLocation(p, "uAdjA1")
        gradeEffectUniforms.uAdjA2Loc = GLES30.glGetUniformLocation(p, "uAdjA2")
        gradeEffectUniforms.uFilterPresetIdLoc = GLES30.glGetUniformLocation(p, "uFilterPresetId")
        gradeEffectUniforms.uFilterIntensityLoc = GLES30.glGetUniformLocation(p, "uFilterIntensity")
        gradeEffectUniforms.uEffectPresetIdLoc = GLES30.glGetUniformLocation(p, "uEffectPresetId")
        gradeEffectUniforms.uEffectIntensityLoc = GLES30.glGetUniformLocation(p, "uEffectIntensity")
        gradeEffectUniforms.uTimeSecLoc = GLES30.glGetUniformLocation(p, "uTimeSec")
        gradeEffectUniforms.uChromaEnabledALoc = GLES30.glGetUniformLocation(p, "uChromaEnabledA")
        gradeEffectUniforms.uChromaKeyRgbALoc = GLES30.glGetUniformLocation(p, "uChromaKeyRgbA")
        gradeEffectUniforms.uChromaThresholdALoc = GLES30.glGetUniformLocation(p, "uChromaThresholdA")
        gradeEffectUniforms.uChromaBlendALoc = GLES30.glGetUniformLocation(p, "uChromaBlendA")
        return gradeEffectUniforms.programId
    }

    private var lastLoggedTransP: Float = -1f

    private fun tryPreloadTransitionProgramFromDisk() {
        if (transitionUniforms.programId != 0) return
        val cacheFile = getCacheFile("Transition", vertexShaderSource, transitionFragmentShaderSource) ?: return
        if (!cacheFile.exists() || !isProgramBinarySupported()) return
        val program = GLES30.glCreateProgram()
        if (program == 0) return
        if (tryLoadFromDisk(program, cacheFile)) {
            transitionUniforms.programId = program
            bindTransitionUniforms(program)
        } else {
            GLES30.glDeleteProgram(program)
        }
    }

    fun isTransitionProgramReady(): Boolean = transitionUniforms.programId != 0

    /**
     * Proactively compiles or loads the transition shader program on the GL thread
     * before playback enters a transition, eliminating first-transition compile freezes.
     */
    fun prewarmTransitionProgram() {
        if (transitionUniforms.programId != 0) return
        tryPreloadTransitionProgramFromDisk()
        if (transitionUniforms.programId == 0) {
            getOrCompileTransitionProgram(forceCompile = true)
        }
    }

    fun getOrCompileTransitionProgram(forceCompile: Boolean = false): Int {
        if (transitionUniforms.programId != 0) return transitionUniforms.programId
        if (!forceCompile && lazyCompileBudgetRemaining <= 0) return baseUniforms.programId
        if (!forceCompile) lazyCompileBudgetRemaining--
        transitionUniforms.programId = buildProgram("Transition", vertexShaderSource, transitionFragmentShaderSource)
        bindTransitionUniforms(transitionUniforms.programId)
        return transitionUniforms.programId
    }

    private fun bindTransitionUniforms(p: Int) {
        transitionUniforms.uTexALoc = GLES30.glGetUniformLocation(p, "uTexA")
        transitionUniforms.uTexBLoc = GLES30.glGetUniformLocation(p, "uTexB")
        transitionUniforms.uMatALoc = GLES30.glGetUniformLocation(p, "uMatA")
        transitionUniforms.uMatBLoc = GLES30.glGetUniformLocation(p, "uMatB")
        transitionUniforms.uCropALoc = GLES30.glGetUniformLocation(p, "uCropA")
        transitionUniforms.uCropBLoc = GLES30.glGetUniformLocation(p, "uCropB")
        transitionUniforms.uPLoc = GLES30.glGetUniformLocation(p, "uP")
        transitionUniforms.uTypeLoc = GLES30.glGetUniformLocation(p, "uType")
        transitionUniforms.uAspectLoc = GLES30.glGetUniformLocation(p, "uAspect")
        transitionUniforms.uAdjA0Loc = GLES30.glGetUniformLocation(p, "uAdjA0")
        transitionUniforms.uAdjA1Loc = GLES30.glGetUniformLocation(p, "uAdjA1")
        transitionUniforms.uAdjA2Loc = GLES30.glGetUniformLocation(p, "uAdjA2")
        transitionUniforms.uAdjB0Loc = GLES30.glGetUniformLocation(p, "uAdjB0")
        transitionUniforms.uAdjB1Loc = GLES30.glGetUniformLocation(p, "uAdjB1")
        transitionUniforms.uAdjB2Loc = GLES30.glGetUniformLocation(p, "uAdjB2")
        transitionUniforms.uTexelSizeLoc = GLES30.glGetUniformLocation(p, "uTexelSize")
        transitionUniforms.uFgNormMatALoc = GLES30.glGetUniformLocation(p, "uFgNormMatA")
        transitionUniforms.uFgNormMatBLoc = GLES30.glGetUniformLocation(p, "uFgNormMatB")
        transitionUniforms.uBgMatALoc = GLES30.glGetUniformLocation(p, "uBgMatA")
        transitionUniforms.uBgMatBLoc = GLES30.glGetUniformLocation(p, "uBgMatB")
        transitionUniforms.uBgModeALoc = GLES30.glGetUniformLocation(p, "uBgModeA")
        transitionUniforms.uBgModeBLoc = GLES30.glGetUniformLocation(p, "uBgModeB")
        transitionUniforms.uBgParamsALoc = GLES30.glGetUniformLocation(p, "uBgParamsA")
        transitionUniforms.uBgParamsBLoc = GLES30.glGetUniformLocation(p, "uBgParamsB")
        transitionUniforms.uBlurTexALoc = GLES30.glGetUniformLocation(p, "uBlurTexA")
        transitionUniforms.uBlurTexBLoc = GLES30.glGetUniformLocation(p, "uBlurTexB")
        transitionUniforms.uUseBlurTexALoc = GLES30.glGetUniformLocation(p, "uUseBlurTexA")
        transitionUniforms.uUseBlurTexBLoc = GLES30.glGetUniformLocation(p, "uUseBlurTexB")
        transitionUniforms.uOpacityALoc = GLES30.glGetUniformLocation(p, "uOpacityA")
        transitionUniforms.uOpacityBLoc = GLES30.glGetUniformLocation(p, "uOpacityB")
        transitionUniforms.uFilterPresetIdLoc = GLES30.glGetUniformLocation(p, "uFilterPresetId")
        transitionUniforms.uFilterIntensityLoc = GLES30.glGetUniformLocation(p, "uFilterIntensity")
        transitionUniforms.uEffectPresetIdLoc = GLES30.glGetUniformLocation(p, "uEffectPresetId")
        transitionUniforms.uEffectIntensityLoc = GLES30.glGetUniformLocation(p, "uEffectIntensity")
        transitionUniforms.uTimeSecLoc = GLES30.glGetUniformLocation(p, "uTimeSec")
        transitionUniforms.uChromaEnabledALoc = GLES30.glGetUniformLocation(p, "uChromaEnabledA")
        transitionUniforms.uChromaKeyRgbALoc = GLES30.glGetUniformLocation(p, "uChromaKeyRgbA")
        transitionUniforms.uChromaThresholdALoc = GLES30.glGetUniformLocation(p, "uChromaThresholdA")
        transitionUniforms.uChromaBlendALoc = GLES30.glGetUniformLocation(p, "uChromaBlendA")
        transitionUniforms.uChromaEnabledBLoc = GLES30.glGetUniformLocation(p, "uChromaEnabledB")
        transitionUniforms.uChromaKeyRgbBLoc = GLES30.glGetUniformLocation(p, "uChromaKeyRgbB")
        transitionUniforms.uChromaThresholdBLoc = GLES30.glGetUniformLocation(p, "uChromaThresholdB")
        transitionUniforms.uChromaBlendBLoc = GLES30.glGetUniformLocation(p, "uChromaBlendB")
    }

    private fun getOrCompileOverlayFastProgram(): Int {
        if (overlayFastProgramId != 0) return overlayFastProgramId
        // Tiny 6-instruction mediump shader compiles in <2ms (and loads from disk cache in <0.5ms);
        // never gated behind lazyCompileBudgetRemaining so frame-0 text/sticker overlays draw immediately.
        overlayFastProgramId = buildProgram("OverlayFast", overlayFastVertexShaderSource, overlayFastFragmentShaderSource)
        uFastOverlayMatLoc = GLES30.glGetUniformLocation(overlayFastProgramId, "uOverlayMat")
        uFastOverlayTexLoc = GLES30.glGetUniformLocation(overlayFastProgramId, "uOverlayTex")
        uFastOverlayOpacityLoc = GLES30.glGetUniformLocation(overlayFastProgramId, "uOverlayOpacity")
        uFastCropBoundsLoc = GLES30.glGetUniformLocation(overlayFastProgramId, "uCropBounds")
        return overlayFastProgramId
    }

    private fun getOrCompileOverlayProgram(): Int {
        if (overlayProgramId != 0) return overlayProgramId
        if (lazyCompileBudgetRemaining <= 0) return 0
        lazyCompileBudgetRemaining--
        overlayProgramId = buildProgram("Overlay", overlayVertexShaderSource, overlayFragmentShaderSource)
        uOverlayMatLoc = GLES30.glGetUniformLocation(overlayProgramId, "uOverlayMat")
        uOverlayTexLoc = GLES30.glGetUniformLocation(overlayProgramId, "uOverlayTex")
        uOverlayOpacityLoc = GLES30.glGetUniformLocation(overlayProgramId, "uOverlayOpacity")
        uCropBoundsLoc = GLES30.glGetUniformLocation(overlayProgramId, "uCropBounds")
        uMaskTypeLoc = GLES30.glGetUniformLocation(overlayProgramId, "uMaskType")
        uMaskFeatherLoc = GLES30.glGetUniformLocation(overlayProgramId, "uMaskFeather")
        uMaskInvertLoc = GLES30.glGetUniformLocation(overlayProgramId, "uMaskInvert")
        uChromaEnabledLoc = GLES30.glGetUniformLocation(overlayProgramId, "uChromaEnabled")
        uChromaKeyRgbLoc = GLES30.glGetUniformLocation(overlayProgramId, "uChromaKeyRgb")
        uChromaThresholdLoc = GLES30.glGetUniformLocation(overlayProgramId, "uChromaThreshold")
        uChromaBlendLoc = GLES30.glGetUniformLocation(overlayProgramId, "uChromaBlend")
        uAdjustBrightnessLoc = GLES30.glGetUniformLocation(overlayProgramId, "uAdjustBrightness")
        uAdjustContrastLoc = GLES30.glGetUniformLocation(overlayProgramId, "uAdjustContrast")
        uAdjustSaturationLoc = GLES30.glGetUniformLocation(overlayProgramId, "uAdjustSaturation")
        uAdjustClarityLoc = GLES30.glGetUniformLocation(overlayProgramId, "uAdjustClarity")
        uAdjustUhdLoc = GLES30.glGetUniformLocation(overlayProgramId, "uAdjustUhd")
        uUseClipColorAdjustLoc = GLES30.glGetUniformLocation(overlayProgramId, "uUseClipColorAdjust")
        uClipAdj0Loc = GLES30.glGetUniformLocation(overlayProgramId, "uClipAdj0")
        uClipAdj1Loc = GLES30.glGetUniformLocation(overlayProgramId, "uClipAdj1")
        uClipAdj2Loc = GLES30.glGetUniformLocation(overlayProgramId, "uClipAdj2")
        uOverlayTexelSizeLoc = GLES30.glGetUniformLocation(overlayProgramId, "uOverlayTexelSize")
        return overlayProgramId
    }

    override val supportsDirectOesOverlay: Boolean
        get() = !oesOverlayFailed && vaoId != 0

    private fun getOrCompileOverlayFastOesProgram(): Int {
        if (overlayFastOesProgramId != 0) return overlayFastOesProgramId
        if (oesOverlayFailed) return 0
        return try {
            val prog = buildProgram("OverlayFastOes", overlayFastOesVertexShaderSource, overlayFastOesFragmentShaderSource)
            overlayFastOesProgramId = prog
            uFastOesOverlayMatLoc = GLES30.glGetUniformLocation(prog, "uOverlayMat")
            uFastOesSTMatrixLoc = GLES30.glGetUniformLocation(prog, "uSTMatrix")
            uFastOesOverlayTexLoc = GLES30.glGetUniformLocation(prog, "uOverlayTex")
            uFastOesOverlayOpacityLoc = GLES30.glGetUniformLocation(prog, "uOverlayOpacity")
            uFastOesCropBoundsLoc = GLES30.glGetUniformLocation(prog, "uCropBounds")
            prog
        } catch (_: Throwable) {
            oesOverlayFailed = true
            0
        }
    }

    private fun getOrCompileOverlayOesProgram(): Int {
        if (overlayOesProgramId != 0) return overlayOesProgramId
        if (oesOverlayFailed) return 0
        if (lazyCompileBudgetRemaining <= 0) return 0
        lazyCompileBudgetRemaining--
        return try {
            val prog = buildProgram("OverlayOes", overlayOesVertexShaderSource, overlayOesFragmentShaderSource)
            overlayOesProgramId = prog
            uOesOverlayMatLoc = GLES30.glGetUniformLocation(prog, "uOverlayMat")
            uOesSTMatrixLoc = GLES30.glGetUniformLocation(prog, "uSTMatrix")
            uOesOverlayTexLoc = GLES30.glGetUniformLocation(prog, "uOverlayTex")
            uOesOverlayOpacityLoc = GLES30.glGetUniformLocation(prog, "uOverlayOpacity")
            uOesCropBoundsLoc = GLES30.glGetUniformLocation(prog, "uCropBounds")
            uOesMaskTypeLoc = GLES30.glGetUniformLocation(prog, "uMaskType")
            uOesMaskFeatherLoc = GLES30.glGetUniformLocation(prog, "uMaskFeather")
            uOesMaskInvertLoc = GLES30.glGetUniformLocation(prog, "uMaskInvert")
            uOesChromaEnabledLoc = GLES30.glGetUniformLocation(prog, "uChromaEnabled")
            uOesChromaKeyRgbLoc = GLES30.glGetUniformLocation(prog, "uChromaKeyRgb")
            uOesChromaThresholdLoc = GLES30.glGetUniformLocation(prog, "uChromaThreshold")
            uOesChromaBlendLoc = GLES30.glGetUniformLocation(prog, "uChromaBlend")
            uOesAdjustBrightnessLoc = GLES30.glGetUniformLocation(prog, "uAdjustBrightness")
            uOesAdjustContrastLoc = GLES30.glGetUniformLocation(prog, "uAdjustContrast")
            uOesAdjustSaturationLoc = GLES30.glGetUniformLocation(prog, "uAdjustSaturation")
            uOesAdjustClarityLoc = GLES30.glGetUniformLocation(prog, "uAdjustClarity")
            uOesAdjustUhdLoc = GLES30.glGetUniformLocation(prog, "uAdjustUhd")
            uOesUseClipColorAdjustLoc = GLES30.glGetUniformLocation(prog, "uUseClipColorAdjust")
            uOesClipAdj0Loc = GLES30.glGetUniformLocation(prog, "uClipAdj0")
            uOesClipAdj1Loc = GLES30.glGetUniformLocation(prog, "uClipAdj1")
            uOesClipAdj2Loc = GLES30.glGetUniformLocation(prog, "uClipAdj2")
            uOesOverlayTexelSizeLoc = GLES30.glGetUniformLocation(prog, "uOverlayTexelSize")
            prog
        } catch (_: Throwable) {
            oesOverlayFailed = true
            0
        }
    }

    private fun getOrCompileMosaicProgram(): Int {
        if (mosaicProgramId != 0) return mosaicProgramId
        if (lazyCompileBudgetRemaining <= 0) return 0
        lazyCompileBudgetRemaining--
        mosaicProgramId = buildProgram("Mosaic", mosaicVertexShaderSource, mosaicFragmentShaderSource)
        uMosaicMvpLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uMosaicMvp")
        uMosaicVideoTexLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uVideoTex")
        uMosaicVideoMatLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uVideoMat")
        uMosaicCropLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uCrop")
        uMosaicStyleLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uMosaicStyle")
        uMosaicIntensityLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uMosaicIntensity")
        uMosaicFeatherLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uMosaicFeather")
        uMosaicOpacityLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uOpacity")
        uMosaicTexelSizeLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uTexelSize")
        uMosaicBlurTexLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uBlurTex")
        uMosaicUseBlurTexLoc = GLES30.glGetUniformLocation(mosaicProgramId, "uUseBlurTex")
        return mosaicProgramId
    }

    private fun setupExternalTexture(textureId: Int) {
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    fun textureIdA(): Int = texAId
    fun textureIdB(): Int = texBId

    fun recreateTextureA(): Int {
        if (texAId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(texAId), 0)
            texAId = 0
        }
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        texAId = textures[0]
        setupExternalTexture(texAId)
        return texAId
    }

    fun recreateTextureB(): Int {
        if (texBId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(texBId), 0)
            texBId = 0
        }
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        texBId = textures[0]
        setupExternalTexture(texBId)
        return texBId
    }

    private fun hasActiveColorAdjust(spec: DrawSpec, useSlotB: Boolean): Boolean {
        val adj0 = if (useSlotB) spec.adjB0 else spec.adjA0
        val adj1 = if (useSlotB) spec.adjB1 else spec.adjA1
        val adj2 = if (useSlotB) spec.adjB2 else spec.adjA2
        if (adj0 != null && (adj0[0] != 0f || adj0[1] != 0f || adj0[2] != 0f || adj0[3] != 0f)) return true
        if (adj1 != null && (adj1[0] != 0f || adj1[1] != 0f || adj1[2] != 0f || adj1[3] != 0f)) return true
        if (adj2 != null && (adj2[0] != 0f || adj2[1] != 0f || adj2[2] != 0f || adj2[3] != 0f)) return true
        return false
    }

    fun draw(spec: DrawSpec) {
        lazyCompileBudgetRemaining = if (unlimitedLazyCompile) Int.MAX_VALUE else 1

        val isSlotBPrimary = (spec.opacityA <= 0.001f && spec.opacityB > 0.001f)
        val isRealTransition = (spec.transitionType > 0 || spec.type != TransitionType.NONE)

        if (isRealTransition) {
            // Never skip transition shader compilation on an active transition frame;
            // falling back to baseUniforms would flash a 1-frame hard cut.
            val prog = getOrCompileTransitionProgram(forceCompile = true)
            if (prog == transitionUniforms.programId && prog != 0) {
                drawTransition(spec)
                return
            }
        }

        val hasActiveChroma = !forceDisableMainClipChroma && if (isSlotBPrimary) {
            spec.chromaEnabledB && spec.chromaThresholdB > ClipChromaKey.MIN_ACTIVE_THRESHOLD
        } else {
            spec.chromaEnabledA && spec.chromaThresholdA > ClipChromaKey.MIN_ACTIVE_THRESHOLD
        }
        val hasGradeOrEffect = spec.filterPresetId != 0 || spec.effectPresetId != 0 || hasActiveColorAdjust(spec, isSlotBPrimary) || hasActiveChroma
        if (hasGradeOrEffect) {
            val prog = getOrCompileGradeEffectProgram()
            if (prog == gradeEffectUniforms.programId && prog != 0) {
                drawGradeEffect(spec, isSlotBPrimary)
                return
            }
        }

        drawBase(spec, isSlotBPrimary)
    }

    private fun drawBase(spec: DrawSpec, isSlotBPrimary: Boolean) {
        val activeTexId = if (isSlotBPrimary) texBId else texAId
        val mat = if (isSlotBPrimary) spec.matB else spec.matA
        val crop = if (isSlotBPrimary) spec.cropB else spec.cropA
        val opacity = if (isSlotBPrimary) spec.opacityB else spec.opacityA
        val fgNormMat = if (isSlotBPrimary) (spec.fgNormMatB ?: defaultIdentityMat) else (spec.fgNormMatA ?: defaultIdentityMat)
        val bgMat = if (isSlotBPrimary) (spec.bgMatB ?: defaultIdentityMat) else (spec.bgMatA ?: defaultIdentityMat)
        val bgMode = if (isSlotBPrimary) spec.bgModeB else spec.bgModeA
        val bgParams = if (isSlotBPrimary) (spec.bgParamsB ?: defaultBgParams) else (spec.bgParamsA ?: defaultBgParams)

        val blurTexId = if (bgMode == 2 && bgParams[3] > 0.001f) {
            blurPipeline.renderBlur(vaoId, activeTexId, bgMat, crop, bgParams[3], slotIndex = 0)
        } else {
            0
        }

        val p = baseUniforms.programId
        GLES30.glUseProgram(p)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, activeTexId)
        GLES30.glUniform1i(baseUniforms.uTexALoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexId)
        GLES30.glUniform1i(baseUniforms.uBlurTexALoc, 1)
        GLES30.glUniform1i(baseUniforms.uUseBlurTexALoc, if (blurTexId != 0) 1 else 0)

        GLES30.glUniformMatrix4fv(baseUniforms.uMatALoc, 1, false, mat, 0)
        GLES30.glUniform2fv(baseUniforms.uCropALoc, 1, crop, 0)
        GLES30.glUniformMatrix4fv(baseUniforms.uFgNormMatALoc, 1, false, fgNormMat, 0)
        GLES30.glUniformMatrix4fv(baseUniforms.uBgMatALoc, 1, false, bgMat, 0)
        GLES30.glUniform1i(baseUniforms.uBgModeALoc, bgMode)
        GLES30.glUniform4fv(baseUniforms.uBgParamsALoc, 1, bgParams, 0)
        GLES30.glUniform1f(baseUniforms.uOpacityALoc, opacity)
        GLES30.glUniform2fv(baseUniforms.uTexelSizeLoc, 1, spec.texelSize ?: defaultTexelSize, 0)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)

        if (blurTexId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUseProgram(0)
    }

    private fun drawGradeEffect(spec: DrawSpec, isSlotBPrimary: Boolean) {
        val activeTexId = if (isSlotBPrimary) texBId else texAId
        val mat = if (isSlotBPrimary) spec.matB else spec.matA
        val crop = if (isSlotBPrimary) spec.cropB else spec.cropA
        val opacity = if (isSlotBPrimary) spec.opacityB else spec.opacityA
        val fgNormMat = if (isSlotBPrimary) (spec.fgNormMatB ?: defaultIdentityMat) else (spec.fgNormMatA ?: defaultIdentityMat)
        val bgMat = if (isSlotBPrimary) (spec.bgMatB ?: defaultIdentityMat) else (spec.bgMatA ?: defaultIdentityMat)
        val bgMode = if (isSlotBPrimary) spec.bgModeB else spec.bgModeA
        val bgParams = if (isSlotBPrimary) (spec.bgParamsB ?: defaultBgParams) else (spec.bgParamsA ?: defaultBgParams)

        val blurTexId = if (bgMode == 2 && bgParams[3] > 0.001f) {
            blurPipeline.renderBlur(vaoId, activeTexId, bgMat, crop, bgParams[3], slotIndex = 0)
        } else {
            0
        }

        val p = gradeEffectUniforms.programId
        GLES30.glUseProgram(p)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, activeTexId)
        GLES30.glUniform1i(gradeEffectUniforms.uTexALoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexId)
        GLES30.glUniform1i(gradeEffectUniforms.uBlurTexALoc, 1)
        GLES30.glUniform1i(gradeEffectUniforms.uUseBlurTexALoc, if (blurTexId != 0) 1 else 0)

        GLES30.glUniformMatrix4fv(gradeEffectUniforms.uMatALoc, 1, false, mat, 0)
        GLES30.glUniform2fv(gradeEffectUniforms.uCropALoc, 1, crop, 0)
        GLES30.glUniformMatrix4fv(gradeEffectUniforms.uFgNormMatALoc, 1, false, fgNormMat, 0)
        GLES30.glUniformMatrix4fv(gradeEffectUniforms.uBgMatALoc, 1, false, bgMat, 0)
        GLES30.glUniform1i(gradeEffectUniforms.uBgModeALoc, bgMode)
        GLES30.glUniform4fv(gradeEffectUniforms.uBgParamsALoc, 1, bgParams, 0)
        GLES30.glUniform1f(gradeEffectUniforms.uOpacityALoc, opacity)
        GLES30.glUniform2fv(gradeEffectUniforms.uTexelSizeLoc, 1, spec.texelSize ?: defaultTexelSize, 0)

        val adj0 = if (isSlotBPrimary) (spec.adjB0 ?: defaultAdj) else (spec.adjA0 ?: defaultAdj)
        val adj1 = if (isSlotBPrimary) (spec.adjB1 ?: defaultAdj) else (spec.adjA1 ?: defaultAdj)
        val adj2 = if (isSlotBPrimary) (spec.adjB2 ?: defaultAdj) else (spec.adjA2 ?: defaultAdj)
        GLES30.glUniform4fv(gradeEffectUniforms.uAdjA0Loc, 1, adj0, 0)
        GLES30.glUniform4fv(gradeEffectUniforms.uAdjA1Loc, 1, adj1, 0)
        GLES30.glUniform4fv(gradeEffectUniforms.uAdjA2Loc, 1, adj2, 0)
        GLES30.glUniform1i(gradeEffectUniforms.uFilterPresetIdLoc, spec.filterPresetId)
        GLES30.glUniform1f(gradeEffectUniforms.uFilterIntensityLoc, spec.filterIntensity)
        GLES30.glUniform1i(gradeEffectUniforms.uEffectPresetIdLoc, spec.effectPresetId)
        GLES30.glUniform1f(gradeEffectUniforms.uEffectIntensityLoc, spec.effectIntensity)
        GLES30.glUniform1f(gradeEffectUniforms.uTimeSecLoc, spec.timeSec)
        val chromaEnabled = !forceDisableMainClipChroma && if (isSlotBPrimary) spec.chromaEnabledB else spec.chromaEnabledA
        val chromaArgb = if (isSlotBPrimary) spec.chromaColorArgbB else spec.chromaColorArgbA
        val chromaThreshold = if (isSlotBPrimary) spec.chromaThresholdB else spec.chromaThresholdA
        val chromaBlend = if (isSlotBPrimary) spec.chromaBlendB else spec.chromaBlendA
        GLES30.glUniform1i(gradeEffectUniforms.uChromaEnabledALoc, if (chromaEnabled) 1 else 0)
        GLES30.glUniform3f(
            gradeEffectUniforms.uChromaKeyRgbALoc,
            ((chromaArgb shr 16) and 0xFF) / 255.0f,
            ((chromaArgb shr 8) and 0xFF) / 255.0f,
            (chromaArgb and 0xFF) / 255.0f
        )
        GLES30.glUniform1f(gradeEffectUniforms.uChromaThresholdALoc, chromaThreshold)
        GLES30.glUniform1f(gradeEffectUniforms.uChromaBlendALoc, chromaBlend)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)

        if (blurTexId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUseProgram(0)
    }

    private fun drawTransition(spec: DrawSpec) {
        val outgoingTex = if (spec.swapTextures) texBId else texAId
        val incomingTex = if (spec.swapTextures) texAId else texBId
        val bgParamsA = spec.bgParamsA ?: defaultBgParams
        val bgParamsB = spec.bgParamsB ?: defaultBgParams
        val bgMatA = spec.bgMatA ?: defaultIdentityMat
        val bgMatB = spec.bgMatB ?: defaultIdentityMat

        val blurTexA = if (spec.bgModeA == 2 && bgParamsA[3] > 0.001f) {
            blurPipeline.renderBlur(vaoId, outgoingTex, bgMatA, spec.cropA, bgParamsA[3], slotIndex = 0)
        } else {
            0
        }
        val blurTexB = if (spec.bgModeB == 2 && bgParamsB[3] > 0.001f) {
            blurPipeline.renderBlur(vaoId, incomingTex, bgMatB, spec.cropB, bgParamsB[3], slotIndex = 1)
        } else {
            0
        }

        val p = transitionUniforms.programId
        GLES30.glUseProgram(p)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, outgoingTex)
        GLES30.glUniform1i(transitionUniforms.uTexALoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, incomingTex)
        GLES30.glUniform1i(transitionUniforms.uTexBLoc, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexA)
        GLES30.glUniform1i(transitionUniforms.uBlurTexALoc, 2)
        GLES30.glUniform1i(transitionUniforms.uUseBlurTexALoc, if (blurTexA != 0) 1 else 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexB)
        GLES30.glUniform1i(transitionUniforms.uBlurTexBLoc, 3)
        GLES30.glUniform1i(transitionUniforms.uUseBlurTexBLoc, if (blurTexB != 0) 1 else 0)

        GLES30.glUniformMatrix4fv(transitionUniforms.uMatALoc, 1, false, spec.matA, 0)
        GLES30.glUniformMatrix4fv(transitionUniforms.uMatBLoc, 1, false, spec.matB, 0)
        GLES30.glUniform2fv(transitionUniforms.uCropALoc, 1, spec.cropA, 0)
        GLES30.glUniform2fv(transitionUniforms.uCropBLoc, 1, spec.cropB, 0)
        GLES30.glUniform1f(transitionUniforms.uPLoc, spec.easedP)

        val glType = if (spec.transitionType > 0) {
            spec.transitionType
        } else {
            when (spec.type) {
                TransitionType.NONE -> 0
                TransitionType.SLIDE -> 4
                TransitionType.CIRCLE -> 8
                TransitionType.ZOOM -> 6
                TransitionType.FADE -> 1
            }
        }
        GLES30.glUniform1i(transitionUniforms.uTypeLoc, glType)
        if (BuildConfig.DEBUG && kotlin.math.abs(spec.easedP - lastLoggedTransP) >= 0.05f) {
            lastLoggedTransP = spec.easedP
            android.util.Log.d("FlowCutTrans", "type=${spec.transitionType} glType=$glType p=${spec.easedP}")
        }
        GLES30.glUniform1f(transitionUniforms.uAspectLoc, spec.aspectRatio)
        GLES30.glUniform4fv(transitionUniforms.uAdjA0Loc, 1, spec.adjA0 ?: defaultAdj, 0)
        GLES30.glUniform4fv(transitionUniforms.uAdjA1Loc, 1, spec.adjA1 ?: defaultAdj, 0)
        GLES30.glUniform4fv(transitionUniforms.uAdjA2Loc, 1, spec.adjA2 ?: defaultAdj, 0)
        GLES30.glUniform4fv(transitionUniforms.uAdjB0Loc, 1, spec.adjB0 ?: defaultAdj, 0)
        GLES30.glUniform4fv(transitionUniforms.uAdjB1Loc, 1, spec.adjB1 ?: defaultAdj, 0)
        GLES30.glUniform4fv(transitionUniforms.uAdjB2Loc, 1, spec.adjB2 ?: defaultAdj, 0)
        GLES30.glUniform2fv(transitionUniforms.uTexelSizeLoc, 1, spec.texelSize ?: defaultTexelSize, 0)
        GLES30.glUniformMatrix4fv(transitionUniforms.uFgNormMatALoc, 1, false, spec.fgNormMatA ?: defaultIdentityMat, 0)
        GLES30.glUniformMatrix4fv(transitionUniforms.uFgNormMatBLoc, 1, false, spec.fgNormMatB ?: defaultIdentityMat, 0)
        GLES30.glUniformMatrix4fv(transitionUniforms.uBgMatALoc, 1, false, bgMatA, 0)
        GLES30.glUniformMatrix4fv(transitionUniforms.uBgMatBLoc, 1, false, bgMatB, 0)
        GLES30.glUniform1i(transitionUniforms.uBgModeALoc, spec.bgModeA)
        GLES30.glUniform1i(transitionUniforms.uBgModeBLoc, spec.bgModeB)
        GLES30.glUniform4fv(transitionUniforms.uBgParamsALoc, 1, bgParamsA, 0)
        GLES30.glUniform4fv(transitionUniforms.uBgParamsBLoc, 1, bgParamsB, 0)
        GLES30.glUniform1f(transitionUniforms.uOpacityALoc, spec.opacityA)
        GLES30.glUniform1f(transitionUniforms.uOpacityBLoc, spec.opacityB)
        GLES30.glUniform1i(transitionUniforms.uFilterPresetIdLoc, spec.filterPresetId)
        GLES30.glUniform1f(transitionUniforms.uFilterIntensityLoc, spec.filterIntensity)
        GLES30.glUniform1i(transitionUniforms.uEffectPresetIdLoc, spec.effectPresetId)
        GLES30.glUniform1f(transitionUniforms.uEffectIntensityLoc, spec.effectIntensity)
        GLES30.glUniform1f(transitionUniforms.uTimeSecLoc, spec.timeSec)
        val effChromaA = !forceDisableMainClipChroma && spec.chromaEnabledA
        val effChromaB = !forceDisableMainClipChroma && spec.chromaEnabledB
        GLES30.glUniform1i(transitionUniforms.uChromaEnabledALoc, if (effChromaA) 1 else 0)
        GLES30.glUniform3f(
            transitionUniforms.uChromaKeyRgbALoc,
            ((spec.chromaColorArgbA shr 16) and 0xFF) / 255.0f,
            ((spec.chromaColorArgbA shr 8) and 0xFF) / 255.0f,
            (spec.chromaColorArgbA and 0xFF) / 255.0f
        )
        GLES30.glUniform1f(transitionUniforms.uChromaThresholdALoc, spec.chromaThresholdA)
        GLES30.glUniform1f(transitionUniforms.uChromaBlendALoc, spec.chromaBlendA)
        GLES30.glUniform1i(transitionUniforms.uChromaEnabledBLoc, if (effChromaB) 1 else 0)
        GLES30.glUniform3f(
            transitionUniforms.uChromaKeyRgbBLoc,
            ((spec.chromaColorArgbB shr 16) and 0xFF) / 255.0f,
            ((spec.chromaColorArgbB shr 8) and 0xFF) / 255.0f,
            (spec.chromaColorArgbB and 0xFF) / 255.0f
        )
        GLES30.glUniform1f(transitionUniforms.uChromaThresholdBLoc, spec.chromaThresholdB)
        GLES30.glUniform1f(transitionUniforms.uChromaBlendBLoc, spec.chromaBlendB)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)

        if (blurTexB != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        if (blurTexA != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUseProgram(0)
    }

    override fun drawOverlayQuad(
        texId: Int,
        texWidth: Int,
        texHeight: Int,
        transform: ClipTransform,
        opacity: Float,
        displayWidth: Int,
        displayHeight: Int,
        cropLeft: Float,
        cropTop: Float,
        cropRight: Float,
        cropBottom: Float,
        maskType: Int,
        maskFeather: Float,
        maskInvert: Boolean,
        chromaEnabled: Boolean,
        chromaColorArgb: Int,
        chromaThreshold: Float,
        chromaBlend: Float,
        adjustBrightness: Float,
        adjustContrast: Float,
        adjustSaturation: Float,
        adjustClarity: Float,
        adjustUhd: Float
    ) {
        drawOverlayQuadInternal(
            texId = texId,
            texWidth = texWidth,
            texHeight = texHeight,
            transform = transform,
            opacity = opacity,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropRight = cropRight,
            cropBottom = cropBottom,
            maskType = maskType,
            maskFeather = maskFeather,
            maskInvert = maskInvert,
            chromaEnabled = chromaEnabled,
            chromaColorArgb = chromaColorArgb,
            chromaThreshold = chromaThreshold,
            chromaBlend = chromaBlend,
            adjustBrightness = adjustBrightness,
            adjustContrast = adjustContrast,
            adjustSaturation = adjustSaturation,
            adjustClarity = adjustClarity,
            adjustUhd = adjustUhd,
            colorAdjust = ClipColorAdjust.DEFAULT
        )
    }

    override fun drawOverlayQuadWithClipAdjust(
        texId: Int,
        texWidth: Int,
        texHeight: Int,
        transform: ClipTransform,
        opacity: Float,
        displayWidth: Int,
        displayHeight: Int,
        cropLeft: Float,
        cropTop: Float,
        cropRight: Float,
        cropBottom: Float,
        maskType: Int,
        maskFeather: Float,
        maskInvert: Boolean,
        chromaEnabled: Boolean,
        chromaColorArgb: Int,
        chromaThreshold: Float,
        chromaBlend: Float,
        colorAdjust: ClipColorAdjust,
        legacyBrightness: Float,
        legacyContrast: Float,
        legacySaturation: Float,
        legacyClarity: Float,
        legacyUhd: Float
    ) {
        drawOverlayQuadInternal(
            texId = texId,
            texWidth = texWidth,
            texHeight = texHeight,
            transform = transform,
            opacity = opacity,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropRight = cropRight,
            cropBottom = cropBottom,
            maskType = maskType,
            maskFeather = maskFeather,
            maskInvert = maskInvert,
            chromaEnabled = chromaEnabled,
            chromaColorArgb = chromaColorArgb,
            chromaThreshold = chromaThreshold,
            chromaBlend = chromaBlend,
            adjustBrightness = legacyBrightness,
            adjustContrast = legacyContrast,
            adjustSaturation = legacySaturation,
            adjustClarity = legacyClarity,
            adjustUhd = legacyUhd,
            colorAdjust = colorAdjust
        )
    }

    override fun beginOverlayBatch() {
        if (inOverlayBatch) return
        inOverlayBatch = true
        batchBoundProgramId = 0
        batchBoundTexId = 0
        batchBoundOesTexId = 0
        batchFastCropL = Float.NaN
        batchFastCropT = Float.NaN
        batchFastCropR = Float.NaN
        batchFastCropB = Float.NaN
        batchFastOpacity = Float.NaN
        batchFastOesCropL = Float.NaN
        batchFastOesCropT = Float.NaN
        batchFastOesCropR = Float.NaN
        batchFastOesCropB = Float.NaN
        batchFastOesOpacity = Float.NaN
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindVertexArray(vaoId)
    }

    override fun endOverlayBatch() {
        if (!inOverlayBatch) return
        val hadOesBind = batchBoundOesTexId != 0
        inOverlayBatch = false
        batchBoundProgramId = 0
        batchBoundTexId = 0
        batchBoundOesTexId = 0
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        if (hadOesBind) {
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        }
        GLES30.glUseProgram(0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    override fun drawOverlayOesQuadWithClipAdjust(
        oesTexId: Int,
        stMatrix: FloatArray,
        texWidth: Int,
        texHeight: Int,
        transform: ClipTransform,
        opacity: Float,
        displayWidth: Int,
        displayHeight: Int,
        cropLeft: Float,
        cropTop: Float,
        cropRight: Float,
        cropBottom: Float,
        maskType: Int,
        maskFeather: Float,
        maskInvert: Boolean,
        chromaEnabled: Boolean,
        chromaColorArgb: Int,
        chromaThreshold: Float,
        chromaBlend: Float,
        colorAdjust: ClipColorAdjust,
        legacyBrightness: Float,
        legacyContrast: Float,
        legacySaturation: Float,
        legacyClarity: Float,
        legacyUhd: Float
    ): Boolean {
        if (oesTexId <= 0 || oesOverlayFailed || vaoId == 0) return false
        val effectiveOpacity = (if (kotlin.math.abs(opacity - transform.opacity) < 0.0001f) opacity else transform.opacity * opacity).coerceIn(0f, 1f)
        if (effectiveOpacity <= 0.001f) return true

        if (isOverlayOffScreen(transform, texWidth, texHeight, displayWidth, displayHeight, cropLeft, cropTop, cropRight, cropBottom)) {
            return true
        }

        val effOverlayChroma = chromaEnabled && !forceDisableOverlayChroma
        val useFastPath = LoadScalingPolicy.isFastOverlayQuadEligible(
            maskType = maskType,
            chromaEnabled = effOverlayChroma,
            colorAdjustIsIdentity = colorAdjust.isIdentity,
            legacyBrightness = legacyBrightness,
            legacyContrast = legacyContrast,
            legacySaturation = legacySaturation,
            legacyClarity = legacyClarity,
            legacyUhd = legacyUhd
        )

        if (useFastPath) {
            val fastProg = getOrCompileOverlayFastOesProgram()
            if (fastProg == 0) return false
            computeOverlayMvp(overlayMvp, transform, texWidth, texHeight, displayWidth, displayHeight, cropLeft, cropTop, cropRight, cropBottom)
            if (inOverlayBatch) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                if (batchBoundTexId != 0) {
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                    batchBoundTexId = 0
                }
                if (batchBoundProgramId != fastProg) {
                    GLES30.glUseProgram(fastProg)
                    GLES30.glUniform1i(uFastOesOverlayTexLoc, 0)
                    batchBoundProgramId = fastProg
                    batchFastOesCropL = Float.NaN
                    batchFastOesOpacity = Float.NaN
                }
                if (batchBoundOesTexId != oesTexId) {
                    GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                    batchBoundOesTexId = oesTexId
                }
                if (batchFastOesOpacity != effectiveOpacity) {
                    GLES30.glUniform1f(uFastOesOverlayOpacityLoc, effectiveOpacity)
                    batchFastOesOpacity = effectiveOpacity
                }
                if (batchFastOesCropL != cropLeft || batchFastOesCropT != cropTop ||
                    batchFastOesCropR != cropRight || batchFastOesCropB != cropBottom
                ) {
                    GLES30.glUniform4f(uFastOesCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
                    batchFastOesCropL = cropLeft
                    batchFastOesCropT = cropTop
                    batchFastOesCropR = cropRight
                    batchFastOesCropB = cropBottom
                }
                GLES30.glUniformMatrix4fv(uFastOesSTMatrixLoc, 1, false, stMatrix, 0)
                GLES30.glUniformMatrix4fv(uFastOesOverlayMatLoc, 1, false, overlayMvp, 0)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            } else {
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                GLES30.glUseProgram(fastProg)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                GLES30.glUniform1i(uFastOesOverlayTexLoc, 0)
                GLES30.glUniform1f(uFastOesOverlayOpacityLoc, effectiveOpacity)
                GLES30.glUniform4f(uFastOesCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
                GLES30.glUniformMatrix4fv(uFastOesSTMatrixLoc, 1, false, stMatrix, 0)
                GLES30.glUniformMatrix4fv(uFastOesOverlayMatLoc, 1, false, overlayMvp, 0)
                GLES30.glBindVertexArray(vaoId)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glBindVertexArray(0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                GLES30.glUseProgram(0)
                GLES30.glDisable(GLES30.GL_BLEND)
            }
            return true
        }

        val prog = getOrCompileOverlayOesProgram()
        if (prog == 0) {
            // If lazy compile budget was consumed this frame, fall back for 1 frame to fast OES
            // rather than dropping the PIP layer completely.
            val fastProg = getOrCompileOverlayFastOesProgram()
            if (fastProg == 0) return false
            computeOverlayMvp(overlayMvp, transform, texWidth, texHeight, displayWidth, displayHeight, cropLeft, cropTop, cropRight, cropBottom)
            if (inOverlayBatch) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                if (batchBoundTexId != 0) {
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                    batchBoundTexId = 0
                }
                if (batchBoundProgramId != fastProg) {
                    GLES30.glUseProgram(fastProg)
                    GLES30.glUniform1i(uFastOesOverlayTexLoc, 0)
                    batchBoundProgramId = fastProg
                    batchFastOesCropL = Float.NaN
                    batchFastOesOpacity = Float.NaN
                }
                if (batchBoundOesTexId != oesTexId) {
                    GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                    batchBoundOesTexId = oesTexId
                }
                GLES30.glUniform1f(uFastOesOverlayOpacityLoc, effectiveOpacity)
                GLES30.glUniform4f(uFastOesCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
                GLES30.glUniformMatrix4fv(uFastOesSTMatrixLoc, 1, false, stMatrix, 0)
                GLES30.glUniformMatrix4fv(uFastOesOverlayMatLoc, 1, false, overlayMvp, 0)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            } else {
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                GLES30.glUseProgram(fastProg)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                GLES30.glUniform1i(uFastOesOverlayTexLoc, 0)
                GLES30.glUniform1f(uFastOesOverlayOpacityLoc, effectiveOpacity)
                GLES30.glUniform4f(uFastOesCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
                GLES30.glUniformMatrix4fv(uFastOesSTMatrixLoc, 1, false, stMatrix, 0)
                GLES30.glUniformMatrix4fv(uFastOesOverlayMatLoc, 1, false, overlayMvp, 0)
                GLES30.glBindVertexArray(vaoId)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glBindVertexArray(0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                GLES30.glUseProgram(0)
                GLES30.glDisable(GLES30.GL_BLEND)
            }
            return true
        }

        if (inOverlayBatch) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            if (batchBoundTexId != 0) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                batchBoundTexId = 0
            }
            if (batchBoundProgramId != prog) {
                GLES30.glUseProgram(prog)
                GLES30.glUniform1i(uOesOverlayTexLoc, 0)
                batchBoundProgramId = prog
            }
            if (batchBoundOesTexId != oesTexId) {
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                batchBoundOesTexId = oesTexId
            }
        } else {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glUseProgram(prog)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES30.glUniform1i(uOesOverlayTexLoc, 0)
        }
        GLES30.glUniformMatrix4fv(uOesSTMatrixLoc, 1, false, stMatrix, 0)
        GLES30.glUniform1f(uOesOverlayOpacityLoc, effectiveOpacity)

        GLES30.glUniform4f(uOesCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
        GLES30.glUniform1i(uOesMaskTypeLoc, maskType)
        GLES30.glUniform1f(uOesMaskFeatherLoc, maskFeather)
        GLES30.glUniform1i(uOesMaskInvertLoc, if (maskInvert) 1 else 0)

        GLES30.glUniform1i(uOesChromaEnabledLoc, if (effOverlayChroma) 1 else 0)
        val r = ((chromaColorArgb shr 16) and 0xFF) / 255.0f
        val g = ((chromaColorArgb shr 8) and 0xFF) / 255.0f
        val b = (chromaColorArgb and 0xFF) / 255.0f
        GLES30.glUniform3f(uOesChromaKeyRgbLoc, r, g, b)
        GLES30.glUniform1f(uOesChromaThresholdLoc, chromaThreshold)
        GLES30.glUniform1f(uOesChromaBlendLoc, chromaBlend)

        GLES30.glUniform1f(uOesAdjustBrightnessLoc, legacyBrightness)
        GLES30.glUniform1f(uOesAdjustContrastLoc, legacyContrast)
        GLES30.glUniform1f(uOesAdjustSaturationLoc, legacySaturation)
        GLES30.glUniform1f(uOesAdjustClarityLoc, legacyClarity)
        GLES30.glUniform1f(uOesAdjustUhdLoc, legacyUhd)
        val useClipAdjust = !colorAdjust.isIdentity
        GLES30.glUniform1i(uOesUseClipColorAdjustLoc, if (useClipAdjust) 1 else 0)
        GLES30.glUniform4f(
            uOesClipAdj0Loc,
            colorAdjust.brightness,
            colorAdjust.contrast,
            colorAdjust.saturation,
            colorAdjust.exposure
        )
        GLES30.glUniform4f(
            uOesClipAdj1Loc,
            colorAdjust.warmth,
            colorAdjust.tint,
            colorAdjust.highlights,
            colorAdjust.shadows
        )
        GLES30.glUniform4f(
            uOesClipAdj2Loc,
            colorAdjust.sharpness,
            colorAdjust.vignette,
            colorAdjust.clarity,
            colorAdjust.sharpPlus
        )
        val invTexW = 1.0f / texWidth.coerceAtLeast(1).toFloat()
        val invTexH = 1.0f / texHeight.coerceAtLeast(1).toFloat()
        GLES30.glUniform2f(uOesOverlayTexelSizeLoc, invTexW, invTexH)

        computeOverlayMvp(overlayMvp, transform, texWidth, texHeight, displayWidth, displayHeight, cropLeft, cropTop, cropRight, cropBottom)
        GLES30.glUniformMatrix4fv(uOesOverlayMatLoc, 1, false, overlayMvp, 0)

        if (inOverlayBatch) {
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        } else {
            GLES30.glBindVertexArray(vaoId)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindVertexArray(0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            GLES30.glUseProgram(0)
            GLES30.glDisable(GLES30.GL_BLEND)
        }
        return true
    }

    private fun drawOverlayQuadInternal(
        texId: Int,
        texWidth: Int,
        texHeight: Int,
        transform: ClipTransform,
        opacity: Float,
        displayWidth: Int,
        displayHeight: Int,
        cropLeft: Float,
        cropTop: Float,
        cropRight: Float,
        cropBottom: Float,
        maskType: Int,
        maskFeather: Float,
        maskInvert: Boolean,
        chromaEnabled: Boolean,
        chromaColorArgb: Int,
        chromaThreshold: Float,
        chromaBlend: Float,
        adjustBrightness: Float,
        adjustContrast: Float,
        adjustSaturation: Float,
        adjustClarity: Float,
        adjustUhd: Float,
        colorAdjust: ClipColorAdjust
    ) {
        if (texId <= 0) return
        // Callers pass opacity = effTransform.opacity; avoid squaring opacity while respecting distinct external multipliers.
        val effectiveOpacity = (if (kotlin.math.abs(opacity - transform.opacity) < 0.0001f) opacity else transform.opacity * opacity).coerceIn(0f, 1f)
        if (effectiveOpacity <= 0.001f) return

        if (isOverlayOffScreen(transform, texWidth, texHeight, displayWidth, displayHeight, cropLeft, cropTop, cropRight, cropBottom)) {
            return
        }

        val effOverlayChroma = chromaEnabled && !forceDisableOverlayChroma
        val useFastPath = LoadScalingPolicy.isFastOverlayQuadEligible(
            maskType = maskType,
            chromaEnabled = effOverlayChroma,
            colorAdjustIsIdentity = colorAdjust.isIdentity,
            legacyBrightness = adjustBrightness,
            legacyContrast = adjustContrast,
            legacySaturation = adjustSaturation,
            legacyClarity = adjustClarity,
            legacyUhd = adjustUhd
        )

        if (useFastPath) {
            val fastProg = getOrCompileOverlayFastProgram()
            if (fastProg != 0) {
                computeOverlayMvp(overlayMvp, transform, texWidth, texHeight, displayWidth, displayHeight, cropLeft, cropTop, cropRight, cropBottom)
                if (inOverlayBatch) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    if (batchBoundOesTexId != 0) {
                        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                        batchBoundOesTexId = 0
                    }
                    if (batchBoundProgramId != fastProg) {
                        GLES30.glUseProgram(fastProg)
                        GLES30.glUniform1i(uFastOverlayTexLoc, 0)
                        batchBoundProgramId = fastProg
                        batchFastCropL = Float.NaN
                        batchFastOpacity = Float.NaN
                    }
                    if (batchBoundTexId != texId) {
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                        batchBoundTexId = texId
                    }
                    if (batchFastOpacity != effectiveOpacity) {
                        GLES30.glUniform1f(uFastOverlayOpacityLoc, effectiveOpacity)
                        batchFastOpacity = effectiveOpacity
                    }
                    if (batchFastCropL != cropLeft || batchFastCropT != cropTop ||
                        batchFastCropR != cropRight || batchFastCropB != cropBottom
                    ) {
                        GLES30.glUniform4f(uFastCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
                        batchFastCropL = cropLeft
                        batchFastCropT = cropTop
                        batchFastCropR = cropRight
                        batchFastCropB = cropBottom
                    }
                    GLES30.glUniformMatrix4fv(uFastOverlayMatLoc, 1, false, overlayMvp, 0)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                } else {
                    GLES30.glEnable(GLES30.GL_BLEND)
                    GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                    GLES30.glUseProgram(fastProg)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                    GLES30.glUniform1i(uFastOverlayTexLoc, 0)
                    GLES30.glUniform1f(uFastOverlayOpacityLoc, effectiveOpacity)
                    GLES30.glUniform4f(uFastCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
                    GLES30.glUniformMatrix4fv(uFastOverlayMatLoc, 1, false, overlayMvp, 0)
                    GLES30.glBindVertexArray(vaoId)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                    GLES30.glBindVertexArray(0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                    GLES30.glUseProgram(0)
                    GLES30.glDisable(GLES30.GL_BLEND)
                }
                return
            }
        }

        val prog = getOrCompileOverlayProgram()
        if (prog == 0) return

        if (inOverlayBatch) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            if (batchBoundOesTexId != 0) {
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                batchBoundOesTexId = 0
            }
            if (batchBoundProgramId != prog) {
                GLES30.glUseProgram(prog)
                GLES30.glUniform1i(uOverlayTexLoc, 0)
                batchBoundProgramId = prog
            }
            if (batchBoundTexId != texId) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                batchBoundTexId = texId
            }
        } else {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glUseProgram(prog)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glUniform1i(uOverlayTexLoc, 0)
        }
        GLES30.glUniform1f(uOverlayOpacityLoc, effectiveOpacity)

        GLES30.glUniform4f(uCropBoundsLoc, cropLeft, cropTop, cropRight, cropBottom)
        GLES30.glUniform1i(uMaskTypeLoc, maskType)
        GLES30.glUniform1f(uMaskFeatherLoc, maskFeather)
        GLES30.glUniform1i(uMaskInvertLoc, if (maskInvert) 1 else 0)

        GLES30.glUniform1i(uChromaEnabledLoc, if (effOverlayChroma) 1 else 0)
        val r = ((chromaColorArgb shr 16) and 0xFF) / 255.0f
        val g = ((chromaColorArgb shr 8) and 0xFF) / 255.0f
        val b = (chromaColorArgb and 0xFF) / 255.0f
        GLES30.glUniform3f(uChromaKeyRgbLoc, r, g, b)
        GLES30.glUniform1f(uChromaThresholdLoc, chromaThreshold)
        GLES30.glUniform1f(uChromaBlendLoc, chromaBlend)

        GLES30.glUniform1f(uAdjustBrightnessLoc, adjustBrightness)
        GLES30.glUniform1f(uAdjustContrastLoc, adjustContrast)
        GLES30.glUniform1f(uAdjustSaturationLoc, adjustSaturation)
        GLES30.glUniform1f(uAdjustClarityLoc, adjustClarity)
        GLES30.glUniform1f(uAdjustUhdLoc, adjustUhd)
        val useClipAdjust = !colorAdjust.isIdentity
        GLES30.glUniform1i(uUseClipColorAdjustLoc, if (useClipAdjust) 1 else 0)
        GLES30.glUniform4f(
            uClipAdj0Loc,
            colorAdjust.brightness,
            colorAdjust.contrast,
            colorAdjust.saturation,
            colorAdjust.exposure
        )
        GLES30.glUniform4f(
            uClipAdj1Loc,
            colorAdjust.warmth,
            colorAdjust.tint,
            colorAdjust.highlights,
            colorAdjust.shadows
        )
        GLES30.glUniform4f(
            uClipAdj2Loc,
            colorAdjust.sharpness,
            colorAdjust.vignette,
            colorAdjust.clarity,
            colorAdjust.sharpPlus
        )
        val invTexW = 1.0f / texWidth.coerceAtLeast(1).toFloat()
        val invTexH = 1.0f / texHeight.coerceAtLeast(1).toFloat()
        GLES30.glUniform2f(uOverlayTexelSizeLoc, invTexW, invTexH)

        computeOverlayMvp(overlayMvp, transform, texWidth, texHeight, displayWidth, displayHeight, cropLeft, cropTop, cropRight, cropBottom)
        GLES30.glUniformMatrix4fv(uOverlayMatLoc, 1, false, overlayMvp, 0)

        if (inOverlayBatch) {
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        } else {
            GLES30.glBindVertexArray(vaoId)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindVertexArray(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glUseProgram(0)
            GLES30.glDisable(GLES30.GL_BLEND)
        }
    }

    fun drawOverlayQuad(
        texId: Int,
        transform: ClipTransform,
        opacity: Float = 1.0f,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920
    ) {
        drawOverlayQuad(texId, 1, 1, transform, opacity, displayWidth, displayHeight)
    }

    override fun drawMosaicRegion(
        videoTexId: Int,
        videoMat: FloatArray,
        crop: FloatArray,
        transform: ClipTransform,
        mosaicStyle: Int,
        mosaicIntensity: Float,
        mosaicFeather: Float,
        opacity: Float,
        displayWidth: Int,
        displayHeight: Int
    ) {
        if (mosaicStyle < 0) return
        val effectiveOpacity = (if (kotlin.math.abs(opacity - transform.opacity) < 0.0001f) opacity else transform.opacity * opacity).coerceIn(0f, 1f)
        if (effectiveOpacity <= 0.001f) return
        if (videoTexId <= 0) return

        val prog = getOrCompileMosaicProgram()
        if (prog == 0) return

        val clampedIntensity = mosaicIntensity.coerceIn(0.1f, 1.0f)
        val blurTexId = if (mosaicStyle == 1) {
            blurPipeline.renderBlur(
                vaoId = vaoId,
                oesTexId = videoTexId,
                mat = videoMat,
                crop = crop,
                blurLevel = clampedIntensity,
                slotIndex = 0,
                explicitWidth = displayWidth,
                explicitHeight = displayHeight
            )
        } else {
            0
        }

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        GLES30.glUseProgram(prog)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexId)
        GLES30.glUniform1i(uMosaicVideoTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurTexId)
        GLES30.glUniform1i(uMosaicBlurTexLoc, 1)
        GLES30.glUniform1i(uMosaicUseBlurTexLoc, if (blurTexId != 0) 1 else 0)

        GLES30.glUniformMatrix4fv(uMosaicVideoMatLoc, 1, false, videoMat, 0)
        GLES30.glUniform2fv(uMosaicCropLoc, 1, crop, 0)
        GLES30.glUniform1i(uMosaicStyleLoc, mosaicStyle)
        GLES30.glUniform1f(uMosaicIntensityLoc, clampedIntensity)
        GLES30.glUniform1f(uMosaicFeatherLoc, mosaicFeather.coerceIn(0.0f, 0.3f))
        GLES30.glUniform1f(uMosaicOpacityLoc, effectiveOpacity)

        val tw = if (displayWidth > 0) 1f / displayWidth.toFloat() else 1f / 1080f
        val th = if (displayHeight > 0) 1f / displayHeight.toFloat() else 1f / 1920f
        mosaicTexelSize[0] = tw
        mosaicTexelSize[1] = th
        GLES30.glUniform2fv(uMosaicTexelSizeLoc, 1, mosaicTexelSize, 0)

        computeOverlayMvp(overlayMvp, transform, 1, 1, displayWidth, displayHeight, 0f, 0f, 1f, 1f)
        GLES30.glUniformMatrix4fv(uMosaicMvpLoc, 1, false, overlayMvp, 0)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)

        if (blurTexId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        if (inOverlayBatch) {
            // Restore active overlay batch invariants so subsequent overlays in the same pass keep valid GL state
            batchBoundProgramId = 0
            batchBoundTexId = 0
            batchBoundOesTexId = 0
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glBindVertexArray(vaoId)
        } else {
            GLES30.glUseProgram(0)
            GLES30.glDisable(GLES30.GL_BLEND)
        }
    }

    private var programBinarySupported: Boolean? = null

    private fun hasCurrentGlContext(): Boolean {
        return try {
            EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
            false
        }
    }

    private fun isProgramBinarySupported(): Boolean {
        programBinarySupported?.let { return it }
        val supported = try {
            val count = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_NUM_PROGRAM_BINARY_FORMATS, count, 0)
            count[0] > 0
        } catch (_: Throwable) {
            false
        }
        programBinarySupported = supported
        return supported
    }

    private fun drainGlErrors() {
        try {
            var guard = 0
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR && guard < 8) {
                guard++
            }
        } catch (_: Throwable) {}
    }

    fun release() {
        val hasGl = hasCurrentGlContext()
        if (baseUniforms.programId != 0) {
            if (hasGl) GLES30.glDeleteProgram(baseUniforms.programId)
            baseUniforms.programId = 0
        }
        if (gradeEffectUniforms.programId != 0) {
            if (hasGl) GLES30.glDeleteProgram(gradeEffectUniforms.programId)
            gradeEffectUniforms.programId = 0
        }
        if (transitionUniforms.programId != 0) {
            if (hasGl) GLES30.glDeleteProgram(transitionUniforms.programId)
            transitionUniforms.programId = 0
        }
        if (overlayFastProgramId != 0) {
            if (hasGl) GLES30.glDeleteProgram(overlayFastProgramId)
            overlayFastProgramId = 0
        }
        if (overlayProgramId != 0) {
            if (hasGl) GLES30.glDeleteProgram(overlayProgramId)
            overlayProgramId = 0
        }
        if (overlayFastOesProgramId != 0) {
            if (hasGl) GLES30.glDeleteProgram(overlayFastOesProgramId)
            overlayFastOesProgramId = 0
        }
        if (overlayOesProgramId != 0) {
            if (hasGl) GLES30.glDeleteProgram(overlayOesProgramId)
            overlayOesProgramId = 0
        }
        oesOverlayFailed = false
        inOverlayBatch = false
        batchBoundProgramId = 0
        batchBoundTexId = 0
        batchBoundOesTexId = 0
        if (mosaicProgramId != 0) {
            if (hasGl) GLES30.glDeleteProgram(mosaicProgramId)
            mosaicProgramId = 0
        }
        if (vaoId != 0) {
            if (hasGl) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            vaoId = 0
        }
        if (vboId != 0) {
            if (hasGl) GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
            vboId = 0
        }
        if (texAId != 0 || texBId != 0) {
            if (hasGl) GLES30.glDeleteTextures(2, intArrayOf(texAId, texBId), 0)
            texAId = 0
            texBId = 0
        }
        blurPipeline.release(hasGl)
        programBinarySupported = null
    }

    private fun ensureGlStrings() {
        if (glRenderer.isEmpty()) {
            glRenderer = GLES30.glGetString(GLES30.GL_RENDERER) ?: "unknown"
            glVersion = GLES30.glGetString(GLES30.GL_VERSION) ?: "unknown"
        }
    }

    private fun getCacheFile(name: String, vsSrc: String, fsSrc: String): File? {
        val dir = cacheDir ?: return null
        if (!dir.exists()) dir.mkdirs()
        ensureGlStrings()
        val combined = "$name:${vsSrc.hashCode()}:${fsSrc.hashCode()}:$glRenderer:$glVersion:${android.os.Build.FINGERPRINT}"
        val hash = combined.hashCode().toUInt().toString(16)
        return File(dir, "fc_shader_${name}_$hash.bin")
    }

    private fun tryLoadFromDisk(program: Int, cacheFile: File): Boolean {
        if (!isProgramBinarySupported() || !cacheFile.exists()) return false
        return try {
            val bytes = cacheFile.readBytes()
            if (bytes.size <= 4) {
                try { cacheFile.delete() } catch (_: Throwable) {}
                return false
            }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
            val binaryFormat = buffer.int
            val binaryLength = bytes.size - 4
            val payload = ByteBuffer.allocateDirect(binaryLength).order(ByteOrder.nativeOrder())
            payload.put(bytes, 4, binaryLength)
            payload.position(0)
            drainGlErrors()
            GLES30.glProgramBinary(program, binaryFormat, payload, binaryLength)
            val glErr = GLES30.glGetError()
            val linkStatus = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
            val ok = (glErr == GLES30.GL_NO_ERROR) && (linkStatus[0] == GLES30.GL_TRUE)
            if (!ok) {
                drainGlErrors()
                try { cacheFile.delete() } catch (_: Throwable) {}
            }
            ok
        } catch (e: Exception) {
            drainGlErrors()
            try { cacheFile.delete() } catch (_: Throwable) {}
            if (BuildConfig.DEBUG) {
                android.util.Log.w("FlowCutShader", "Disk cache read failed for ${cacheFile.name}: ${e.message}")
            }
            false
        }
    }

    private fun saveToDisk(program: Int, cacheFile: File) {
        if (!isProgramBinarySupported()) return
        try {
            val length = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_PROGRAM_BINARY_LENGTH, length, 0)
            if (length[0] <= 0) return
            val binary = ByteBuffer.allocateDirect(length[0]).order(ByteOrder.nativeOrder())
            val lengthOut = IntArray(1)
            val formatOut = IntArray(1)
            drainGlErrors()
            GLES30.glGetProgramBinary(program, length[0], lengthOut, 0, formatOut, 0, binary)
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                drainGlErrors()
                return
            }
            if (lengthOut[0] > 0) {
                val bytes = ByteArray(4 + lengthOut[0])
                val wrap = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
                wrap.putInt(formatOut[0])
                binary.position(0)
                binary.get(bytes, 4, lengthOut[0])
                val parent = cacheFile.parentFile
                val tmp = File(parent, "${cacheFile.name}.${UUID.randomUUID()}.tmp")
                try {
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(cacheFile)) {
                        tmp.copyTo(cacheFile, overwrite = true)
                        tmp.delete()
                    }
                } catch (io: Throwable) {
                    try { tmp.delete() } catch (_: Throwable) {}
                    throw io
                }
                if (BuildConfig.DEBUG) {
                    android.util.Log.d("FlowCutShader", "Saved binary cache ${cacheFile.name} (${lengthOut[0]} bytes)")
                }
            }
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) {
                android.util.Log.w("FlowCutShader", "Disk cache save failed for ${cacheFile.name}: ${e.message}")
            }
        }
    }

    private fun buildProgram(name: String, vertexSrc: String, fragmentSrc: String): Int {
        val program = GLES30.glCreateProgram()
        if (program == 0) {
            error("glCreateProgram returned 0 for $name")
        }
        val cacheFile = getCacheFile(name, vertexSrc, fragmentSrc)
        val t0 = android.os.SystemClock.elapsedRealtime()

        if (cacheFile != null && tryLoadFromDisk(program, cacheFile)) {
            if (BuildConfig.DEBUG) {
                val dt = android.os.SystemClock.elapsedRealtime() - t0
                android.util.Log.d("FlowCutShader", "$name loaded from binary cache in $dt ms")
            }
            return program
        }

        var vs = 0
        var fs = 0
        try {
            vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
            fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
            GLES30.glAttachShader(program, vs)
            GLES30.glAttachShader(program, fs)
            if (cacheFile != null && isProgramBinarySupported()) {
                GLES30.glProgramParameteri(program, GLES30.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GLES30.GL_TRUE)
            }

            val tLink = android.os.SystemClock.elapsedRealtime()
            GLES30.glLinkProgram(program)
            if (BuildConfig.DEBUG) {
                val linkDt = android.os.SystemClock.elapsedRealtime() - tLink
                android.util.Log.d("FlowCutShader", "$name link $linkDt ms")
            }

            val status = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES30.glGetProgramInfoLog(program)
                error("Error linking $name program: $log")
            }

            if (cacheFile != null) {
                saveToDisk(program, cacheFile)
            }
            return program
        } catch (t: Throwable) {
            GLES30.glDeleteProgram(program)
            throw t
        } finally {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("Error compiling shader ($type): $log")
        }
        return shader
    }

    companion object {
        @Volatile
        var canvasAspect: Float = 9.0f / 16.0f

        fun calculateCrop(clip: Clip, canvasAspectRatio: Float = canvasAspect): FloatArray {
            if (clip.displayWidth <= 0 || clip.displayHeight <= 0) {
                return floatArrayOf(1.0f, 1.0f)
            }
            val aspect = clip.displayWidth.toFloat() / clip.displayHeight.toFloat()
            val target = if (canvasAspectRatio > 0f) canvasAspectRatio else (9f / 16f)
            return if (aspect > target) {
                floatArrayOf(target / aspect, 1.0f)
            } else {
                floatArrayOf(1.0f, aspect / target)
            }
        }

        fun isOverlayOffScreen(
            transform: ClipTransform,
            texWidth: Int = 1,
            texHeight: Int = 1,
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            cropLeft: Float = 0.0f,
            cropTop: Float = 0.0f,
            cropRight: Float = 1.0f,
            cropBottom: Float = 1.0f,
            canvasAspect: Float = Companion.canvasAspect
        ): Boolean {
            val aScreen = if (displayHeight > 0) displayWidth.toFloat() / displayHeight.toFloat() else if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
            val tw = if (texWidth > 0) texWidth.toFloat() else 1f
            val th = if (texHeight > 0) texHeight.toFloat() else 1f
            val cropW = (cropRight - cropLeft).coerceIn(0.01f, 1.0f)
            val cropH = (cropBottom - cropTop).coerceIn(0.01f, 1.0f)
            val aTex = ((tw * cropW) / (th * cropH)).coerceIn(0.01f, 100f)

            var hw = 0.6f
            var hh = hw / aTex
            if (hh * aScreen > 0.6f) {
                val factor = 0.6f / (hh * aScreen)
                hw *= factor
                hh *= factor
            }

            val scale = transform.scale.coerceIn(0.01f, 10.0f)
            val diag = kotlin.math.sqrt(hw * hw + hh * hh) * scale
            val rx = diag
            val ry = diag * aScreen

            val cx = transform.panX * 2.0f
            val cy = transform.panY * 2.0f

            val left = cx - rx
            val right = cx + rx
            val bottom = cy - ry
            val top = cy + ry

            return right < -1.0f || left > 1.0f || top < -1.0f || bottom > 1.0f
        }

        fun computeOverlayMvp(
            outMvp: FloatArray,
            transform: ClipTransform,
            texWidth: Int = 1,
            texHeight: Int = 1,
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            cropLeft: Float = 0.0f,
            cropTop: Float = 0.0f,
            cropRight: Float = 1.0f,
            cropBottom: Float = 1.0f,
            canvasAspect: Float = Companion.canvasAspect
        ) {
            val aScreen = if (displayHeight > 0) displayWidth.toFloat() / displayHeight.toFloat() else if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
            val tw = if (texWidth > 0) texWidth.toFloat() else 1f
            val th = if (texHeight > 0) texHeight.toFloat() else 1f
            val cropW = (cropRight - cropLeft).coerceIn(0.01f, 1.0f)
            val cropH = (cropBottom - cropTop).coerceIn(0.01f, 1.0f)
            val aTex = ((tw * cropW) / (th * cropH)).coerceIn(0.01f, 100f)

            var hw = 0.6f
            var hh = hw / aTex
            if (hh * aScreen > 0.6f) {
                val factor = 0.6f / (hh * aScreen)
                hw *= factor
                hh *= factor
            }

            val scale = transform.scale.coerceIn(0.01f, 10.0f)

            android.opengl.Matrix.setIdentityM(outMvp, 0)
            android.opengl.Matrix.translateM(outMvp, 0, transform.panX * 2.0f, transform.panY * 2.0f, 0f)
            android.opengl.Matrix.scaleM(outMvp, 0, 1.0f, aScreen, 1.0f)
            if (transform.rotationDeg != 0f) {
                android.opengl.Matrix.rotateM(outMvp, 0, -transform.rotationDeg, 0f, 0f, 1f)
            }
            if (transform.isFlippedH) {
                android.opengl.Matrix.scaleM(outMvp, 0, -1f, 1f, 1f)
            }
            android.opengl.Matrix.scaleM(outMvp, 0, hw * scale, hh * scale, 1f)
        }
    }
}
