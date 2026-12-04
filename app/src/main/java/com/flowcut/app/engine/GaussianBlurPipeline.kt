package com.flowcut.app.engine

import android.opengl.GLES11Ext
import android.opengl.GLES30
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin mathematical planner and analytical 13-tap linear-sampled Gaussian kernel
 * generator for [GaussianBlurPipeline]. Decoupled from OpenGL ES so every invariant
 * (normalization, unimodality, continuity across pyramid levels, aspect preservation)
 * can be verified deterministically in JVM unit tests.
 */
object GaussianBlurMath {

    const val MAX_L1_DIM = 384
    const val MIN_FBO_DIM = 16
    const val MAX_PASS_SIGMA = 2.25f
    const val MIN_PASS_SIGMA = 0.25f
    const val MAX_PASS_COUNT = 8

    // Exact 1D spatial variances (in Level-1 texel^2 units) contributed by the
    // Dual-Kawase binomial downsample and 8-tap tent upsample filters.
    const val OVERHEAD_VAR_L1 = 0.0f
    const val OVERHEAD_VAR_L2 = 2.0833333f   // 0.75 (L1->L2) + 1.3333333 (L2->L1)
    const val OVERHEAD_VAR_L3 = 10.4166667f  // 0.75 + 3.0 (down) + 5.3333333 + 1.3333333 (up)

    const val L1_MAX_SIGMA = 3.2f
    const val L2_MAX_SIGMA = 7.5f

    data class PyramidDims(
        val w1: Int,
        val h1: Int,
        val w2: Int,
        val h2: Int,
        val w3: Int,
        val h3: Int
    )

    /**
     * Mutable pre-allocated plan holder used on the GL hot path to keep allocations at zero (Rule R10).
     */
    class BlurPlan(
        var targetLevel: Int = 1,
        var passCount: Int = 1,
        var passSigma: Float = 0.5f,
        var targetSigmaRef: Float = 0.5f
    )

    fun computePyramidDims(viewportWidth: Int, viewportHeight: Int): PyramidDims {
        val vpW = if (viewportWidth > 0) viewportWidth else 1080
        val vpH = if (viewportHeight > 0) viewportHeight else 1920
        val maxVp = max(vpW, vpH).toFloat()
        val scale = min(1.0f, MAX_L1_DIM.toFloat() / maxVp)

        val w1 = alignEven((vpW * scale).roundToInt().coerceAtLeast(MIN_FBO_DIM))
        val h1 = alignEven((vpH * scale).roundToInt().coerceAtLeast(MIN_FBO_DIM))
        val w2 = alignEven((w1 / 2).coerceAtLeast(MIN_FBO_DIM))
        val h2 = alignEven((h1 / 2).coerceAtLeast(MIN_FBO_DIM))
        val w3 = alignEven((w2 / 2).coerceAtLeast(MIN_FBO_DIM))
        val h3 = alignEven((h2 / 2).coerceAtLeast(MIN_FBO_DIM))
        return PyramidDims(w1, h1, w2, h2, w3, h3)
    }

    private fun alignEven(v: Int): Int {
        val clamped = v.coerceAtLeast(MIN_FBO_DIM)
        return if ((clamped and 1) == 0) clamped else clamped + 1
    }

    /**
     * Maps UI blurLevel in [0, 1] to a smooth perceptual Gaussian sigma in Level-1 reference texels
     * (normalized to 384px max dimension so Preview and Export match identically).
     */
    fun targetSigmaRef(blurLevel: Float): Float {
        val b = blurLevel.coerceIn(0.0f, 1.0f)
        return 0.5f + 21.5f * b.pow(1.35f)
    }

    /**
     * Populates [outPlan] with the exact pyramid level, pass count, and per-pass texel sigma
     * such that total effective variance matches targetSigmaRef^2 continuously with zero jumps
     * and every Gaussian pass stays within [MIN_PASS_SIGMA, MAX_PASS_SIGMA] (strictly Nyquist-safe).
     */
    fun planPasses(blurLevel: Float, outPlan: BlurPlan) {
        val sigmaRef = targetSigmaRef(blurLevel)
        val targetVar = sigmaRef * sigmaRef

        val level: Int
        val levelScale: Float
        val overheadVar: Float
        when {
            sigmaRef <= L1_MAX_SIGMA -> {
                level = 1
                levelScale = 1.0f
                overheadVar = OVERHEAD_VAR_L1
            }
            sigmaRef <= L2_MAX_SIGMA -> {
                level = 2
                levelScale = 2.0f
                overheadVar = OVERHEAD_VAR_L2
            }
            else -> {
                level = 3
                levelScale = 4.0f
                overheadVar = OVERHEAD_VAR_L3
            }
        }

        val residualVarRef = max(0.0625f, targetVar - overheadVar)
        val sigmaAtLevel = sqrt(residualVarRef) / levelScale
        val rawPasses = ceil(((sigmaAtLevel / MAX_PASS_SIGMA) * (sigmaAtLevel / MAX_PASS_SIGMA)).toDouble()).toInt()
        val passCount = rawPasses.coerceIn(1, MAX_PASS_COUNT)
        val passSigma = (sigmaAtLevel / sqrt(passCount.toFloat())).coerceAtLeast(MIN_PASS_SIGMA)

        outPlan.targetLevel = level
        outPlan.passCount = passCount
        outPlan.passSigma = passSigma
        outPlan.targetSigmaRef = sigmaRef
    }

    /**
     * Reconstructs the effective total sigma in Level-1 reference texels for a [BlurPlan],
     * used for verifying mathematical continuity across pyramid transitions.
     */
    fun effectiveSigmaRef(plan: BlurPlan): Float {
        val (scale, overhead) = when (plan.targetLevel) {
            1 -> 1.0f to OVERHEAD_VAR_L1
            2 -> 2.0f to OVERHEAD_VAR_L2
            else -> 4.0f to OVERHEAD_VAR_L3
        }
        val passRefSigma = plan.passSigma * scale
        return sqrt(overhead + plan.passCount * passRefSigma * passRefSigma)
    }

    /**
     * Computes exact hardware-bilinear-folded weights and offsets for a 13-tap 1D Gaussian kernel
     * (discrete offsets 0, ±1, ±2, ±3, ±4, ±5, ±6) into pre-allocated [outWeights] (size >= 4)
     * and [outOffsets] (size >= 4).
     *
     * In the fragment shader, 7 texture fetches reproduce the exact 13-tap discrete Gaussian:
     *   sum = tex(uv) * w[0]
     *       + (tex(uv + dir*o[1]) + tex(uv - dir*o[1])) * w[1]
     *       + (tex(uv + dir*o[2]) + tex(uv - dir*o[2])) * w[2]
     *       + (tex(uv + dir*o[3]) + tex(uv - dir*o[3])) * w[3]
     *
     * Guaranteed invariants:
     * - w[0] + 2*(w[1] + w[2] + w[3]) == 1.0f
     * - All weights >= 0, no NaN/Inf even for tiny sigma
     * - Zero gaps between adjacent underlying texels (step == 1.0 texel), eliminating ghosting.
     */
    fun computeGaussian13LinearTaps(
        sigma: Float,
        outWeights: FloatArray,
        outOffsets: FloatArray
    ) {
        val s = sigma.coerceAtLeast(MIN_PASS_SIGMA).toDouble()
        val invTwoSigmaSq = 1.0 / (2.0 * s * s)

        val g0 = 1.0
        val g1 = exp(-1.0 * invTwoSigmaSq)
        val g2 = exp(-4.0 * invTwoSigmaSq)
        val g3 = exp(-9.0 * invTwoSigmaSq)
        val g4 = exp(-16.0 * invTwoSigmaSq)
        val g5 = exp(-25.0 * invTwoSigmaSq)
        val g6 = exp(-36.0 * invTwoSigmaSq)

        val norm = g0 + 2.0 * (g1 + g2 + g3 + g4 + g5 + g6)
        val n0 = g0 / norm
        val n1 = g1 / norm
        val n2 = g2 / norm
        val n3 = g3 / norm
        val n4 = g4 / norm
        val n5 = g5 / norm
        val n6 = g6 / norm

        val w1 = n1 + n2
        val w2 = n3 + n4
        val w3 = n5 + n6

        outWeights[0] = n0.toFloat()
        outWeights[1] = w1.toFloat()
        outWeights[2] = w2.toFloat()
        outWeights[3] = w3.toFloat()

        outOffsets[0] = 0.0f
        outOffsets[1] = if (w1 > 1e-7) ((1.0 * n1 + 2.0 * n2) / w1).toFloat() else 1.0f
        outOffsets[2] = if (w2 > 1e-7) ((3.0 * n3 + 4.0 * n4) / w2).toFloat() else 3.0f
        outOffsets[3] = if (w3 > 1e-7) ((5.0 * n5 + 6.0 * n6) / w3).toFloat() else 5.0f
    }
}

/**
 * Multi-pass OpenGL ES 3.0 Downsampled Separable Gaussian + Dual-Kawase Pyramid Blur Pipeline.
 *
 * Eliminates the ghosting, frame-layering, and overlapping artifacts caused by wide-stride
 * sparse sampling of un-mipmapped external OES video textures.
 *
 * Architecture:
 * 1. Anti-aliased 3x3 Gaussian pre-filter downsample from external OES video (in canvas UV space,
 *    applying crop + bgMat so the blur is strictly circular and isotropic regardless of video
 *    rotation, flip, or aspect ratio) into Level 1 (max 384px).
 * 2. Progressive Dual-Kawase binomial downsampling (L1 -> L2 -> L3) as needed for wider blur radii.
 * 3. Multiple passes of exact 13-tap separable Gaussian H+V convolution (7 bilinear taps per axis)
 *    with unit texel stride (strictly Nyquist-compliant, zero ghosting).
 * 4. Smooth Dual-Kawase 8-tap circular tent upsampling back up to Level 1 (zero bilinear blockiness).
 *
 * Zero per-frame heap allocations (Rule R10) and full GL state save/restore (FBO, viewport,
 * scissor, blend, texture units).
 */
internal class GaussianBlurPipeline(
    private val buildProgramFn: (name: String, vertexSrc: String, fragmentSrc: String) -> Int
) {

    private var programsInitialized = false
    private var programsFailed = false

    // Program A: External OES -> Level 1 anti-aliased 3x3 Gaussian downsample
    private var progOesDown = 0
    private var uOesTexLoc = -1
    private var uOesMatLoc = -1
    private var uOesCropLoc = -1
    private var uOesDstTexelLoc = -1

    // Program B: 2D -> 2D Dual-Kawase 5-tap binomial downsample (2x)
    private var progDown2D = 0
    private var uDown2DTexLoc = -1
    private var uDown2DSrcTexelLoc = -1

    // Program C: 1D Separable 13-tap linear-sampled Gaussian (H or V)
    private var progGauss1D = 0
    private var uGaussTexLoc = -1
    private var uGaussDirLoc = -1
    private var uGaussWeightsLoc = -1
    private var uGaussOffsetsLoc = -1

    // Program D: 2D -> 2D Dual-Kawase 8-tap circular tent upsample (2x)
    private var progUp2D = 0
    private var uUp2DTexLoc = -1
    private var uUp2DHalfPixelLoc = -1

    // Pre-allocated pyramid targets:
    // L1: outA (slot 0), outB (slot 1), scratch (ping-pong partner for both slots)
    // L2: a, b (ping-pong)
    // L3: a, b (ping-pong)
    private val fbos = IntArray(7)
    private val texs = IntArray(7)
    private var allocatedVpW = 0
    private var allocatedVpH = 0
    private var dims = GaussianBlurMath.PyramidDims(0, 0, 0, 0, 0, 0)
    private var fbosReady = false

    // Pre-allocated hot-path scratch buffers (Rule R10: zero allocation during draw)
    private val savedViewport = IntArray(4)
    private val savedFbo = IntArray(1)
    private val blurWeights = FloatArray(4)
    private val blurOffsets = FloatArray(4)
    private val plan = GaussianBlurMath.BlurPlan()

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

    // Anti-aliased 3x3 Gaussian-weighted downsample from OES video into Level-1 canvas space.
    private val oesDownFragmentShaderSource = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;

        uniform samplerExternalOES uTex;
        uniform mat4 uMat;
        uniform vec2 uCrop;
        uniform vec2 uDstTexel;

        in vec2 vUV;
        out vec4 outColor;

        void main() {
            vec2 cropUv = (vUV - 0.5) * uCrop + 0.5;
            vec2 center = (uMat * vec4(cropUv, 0.0, 1.0)).xy;
            vec2 dx = (uMat * vec4(uDstTexel.x * uCrop.x * 0.333333, 0.0, 0.0, 0.0)).xy;
            vec2 dy = (uMat * vec4(0.0, uDstTexel.y * uCrop.y * 0.333333, 0.0, 0.0)).xy;

            vec3 sum = texture(uTex, clamp(center, 0.001, 0.999)).rgb * 0.25;
            sum += texture(uTex, clamp(center + dx, 0.001, 0.999)).rgb * 0.125;
            sum += texture(uTex, clamp(center - dx, 0.001, 0.999)).rgb * 0.125;
            sum += texture(uTex, clamp(center + dy, 0.001, 0.999)).rgb * 0.125;
            sum += texture(uTex, clamp(center - dy, 0.001, 0.999)).rgb * 0.125;
            sum += texture(uTex, clamp(center + dx + dy, 0.001, 0.999)).rgb * 0.0625;
            sum += texture(uTex, clamp(center - dx + dy, 0.001, 0.999)).rgb * 0.0625;
            sum += texture(uTex, clamp(center + dx - dy, 0.001, 0.999)).rgb * 0.0625;
            sum += texture(uTex, clamp(center - dx - dy, 0.001, 0.999)).rgb * 0.0625;

            outColor = vec4(sum, 1.0);
        }
    """.trimIndent()

    // Dual-Kawase 5-tap symmetric binomial downsample (exact 4x4 [1,3,3,1] kernel via bilinear taps).
    private val down2DFragmentShaderSource = """
        #version 300 es
        precision highp float;

        uniform sampler2D uTex;
        uniform vec2 uSrcTexel;

        in vec2 vUV;
        out vec4 outColor;

        void main() {
            vec3 sum = texture(uTex, vUV).rgb * 0.5;
            sum += texture(uTex, vUV + vec2( uSrcTexel.x,  uSrcTexel.y)).rgb * 0.125;
            sum += texture(uTex, vUV + vec2(-uSrcTexel.x,  uSrcTexel.y)).rgb * 0.125;
            sum += texture(uTex, vUV + vec2( uSrcTexel.x, -uSrcTexel.y)).rgb * 0.125;
            sum += texture(uTex, vUV + vec2(-uSrcTexel.x, -uSrcTexel.y)).rgb * 0.125;
            outColor = vec4(sum, 1.0);
        }
    """.trimIndent()

    // Exact 13-tap 1D separable Gaussian via 7 hardware bilinear fetches (zero loops, zero ghosting).
    private val gauss1DFragmentShaderSource = """
        #version 300 es
        precision highp float;

        uniform sampler2D uTex;
        uniform vec2 uDir;
        uniform vec4 uWeights;
        uniform vec4 uOffsets;

        in vec2 vUV;
        out vec4 outColor;

        void main() {
            vec3 sum = texture(uTex, vUV).rgb * uWeights.x;
            vec2 o1 = uDir * uOffsets.y;
            vec2 o2 = uDir * uOffsets.z;
            vec2 o3 = uDir * uOffsets.w;
            sum += (texture(uTex, vUV + o1).rgb + texture(uTex, vUV - o1).rgb) * uWeights.y;
            sum += (texture(uTex, vUV + o2).rgb + texture(uTex, vUV - o2).rgb) * uWeights.z;
            sum += (texture(uTex, vUV + o3).rgb + texture(uTex, vUV - o3).rgb) * uWeights.w;
            outColor = vec4(sum, 1.0);
        }
    """.trimIndent()

    // Dual-Kawase 8-tap circular tent upsample (eliminates bilinear grid/diamond artifacts).
    private val up2DFragmentShaderSource = """
        #version 300 es
        precision highp float;

        uniform sampler2D uTex;
        uniform vec2 uHalfPixel;

        in vec2 vUV;
        out vec4 outColor;

        void main() {
            vec3 sum = texture(uTex, vUV + vec2(-uHalfPixel.x * 2.0, 0.0)).rgb;
            sum += texture(uTex, vUV + vec2(-uHalfPixel.x,  uHalfPixel.y)).rgb * 2.0;
            sum += texture(uTex, vUV + vec2(0.0,  uHalfPixel.y * 2.0)).rgb;
            sum += texture(uTex, vUV + vec2( uHalfPixel.x,  uHalfPixel.y)).rgb * 2.0;
            sum += texture(uTex, vUV + vec2( uHalfPixel.x * 2.0, 0.0)).rgb;
            sum += texture(uTex, vUV + vec2( uHalfPixel.x, -uHalfPixel.y)).rgb * 2.0;
            sum += texture(uTex, vUV + vec2(0.0, -uHalfPixel.y * 2.0)).rgb;
            sum += texture(uTex, vUV + vec2(-uHalfPixel.x, -uHalfPixel.y)).rgb * 2.0;
            outColor = vec4(sum * 0.083333333, 1.0);
        }
    """.trimIndent()

    /**
     * Clears stale GL object IDs when a new EGL context is initialized.
     */
    fun resetHandlesOnContextLost() {
        programsInitialized = false
        programsFailed = false
        progOesDown = 0
        progDown2D = 0
        progGauss1D = 0
        progUp2D = 0
        for (i in fbos.indices) {
            fbos[i] = 0
            texs[i] = 0
        }
        allocatedVpW = 0
        allocatedVpH = 0
        fbosReady = false
    }

    fun release(hasGlContext: Boolean) {
        if (hasGlContext) {
            if (progOesDown != 0) GLES30.glDeleteProgram(progOesDown)
            if (progDown2D != 0) GLES30.glDeleteProgram(progDown2D)
            if (progGauss1D != 0) GLES30.glDeleteProgram(progGauss1D)
            if (progUp2D != 0) GLES30.glDeleteProgram(progUp2D)
            deletePyramidFbos(hasGlContext = true)
        }
        resetHandlesOnContextLost()
    }

    private fun ensurePrograms(): Boolean {
        if (programsInitialized) return !programsFailed
        programsInitialized = true
        return try {
            progOesDown = buildProgramFn("BlurOesDown", vertexShaderSource, oesDownFragmentShaderSource)
            uOesTexLoc = GLES30.glGetUniformLocation(progOesDown, "uTex")
            uOesMatLoc = GLES30.glGetUniformLocation(progOesDown, "uMat")
            uOesCropLoc = GLES30.glGetUniformLocation(progOesDown, "uCrop")
            uOesDstTexelLoc = GLES30.glGetUniformLocation(progOesDown, "uDstTexel")

            progDown2D = buildProgramFn("BlurDown2D", vertexShaderSource, down2DFragmentShaderSource)
            uDown2DTexLoc = GLES30.glGetUniformLocation(progDown2D, "uTex")
            uDown2DSrcTexelLoc = GLES30.glGetUniformLocation(progDown2D, "uSrcTexel")

            progGauss1D = buildProgramFn("BlurGauss1D", vertexShaderSource, gauss1DFragmentShaderSource)
            uGaussTexLoc = GLES30.glGetUniformLocation(progGauss1D, "uTex")
            uGaussDirLoc = GLES30.glGetUniformLocation(progGauss1D, "uDir")
            uGaussWeightsLoc = GLES30.glGetUniformLocation(progGauss1D, "uWeights")
            uGaussOffsetsLoc = GLES30.glGetUniformLocation(progGauss1D, "uOffsets")

            progUp2D = buildProgramFn("BlurUp2D", vertexShaderSource, up2DFragmentShaderSource)
            uUp2DTexLoc = GLES30.glGetUniformLocation(progUp2D, "uTex")
            uUp2DHalfPixelLoc = GLES30.glGetUniformLocation(progUp2D, "uHalfPixel")

            programsFailed = false
            true
        } catch (_: Throwable) {
            if (progOesDown != 0) {
                try { GLES30.glDeleteProgram(progOesDown) } catch (_: Throwable) {}
                progOesDown = 0
            }
            if (progDown2D != 0) {
                try { GLES30.glDeleteProgram(progDown2D) } catch (_: Throwable) {}
                progDown2D = 0
            }
            if (progGauss1D != 0) {
                try { GLES30.glDeleteProgram(progGauss1D) } catch (_: Throwable) {}
                progGauss1D = 0
            }
            if (progUp2D != 0) {
                try { GLES30.glDeleteProgram(progUp2D) } catch (_: Throwable) {}
                progUp2D = 0
            }
            programsFailed = true
            false
        }
    }

    private fun deletePyramidFbos(hasGlContext: Boolean) {
        if (hasGlContext) {
            var hasFbo = false
            var hasTex = false
            for (i in fbos.indices) {
                if (fbos[i] != 0) hasFbo = true
                if (texs[i] != 0) hasTex = true
            }
            if (hasFbo) {
                GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
            }
            if (hasTex) {
                GLES30.glDeleteTextures(texs.size, texs, 0)
            }
        }
        for (i in fbos.indices) {
            fbos[i] = 0
            texs[i] = 0
        }
        fbosReady = false
    }

    private fun ensurePyramidFbos(vpW: Int, vpH: Int): Boolean {
        if (fbosReady && allocatedVpW == vpW && allocatedVpH == vpH) {
            return true
        }
        val nextDims = GaussianBlurMath.computePyramidDims(vpW, vpH)
        if (fbosReady && nextDims == dims) {
            allocatedVpW = vpW
            allocatedVpH = vpH
            return true
        }

        deletePyramidFbos(hasGlContext = true)
        dims = nextDims
        allocatedVpW = vpW
        allocatedVpH = vpH

        GLES30.glGenFramebuffers(fbos.size, fbos, 0)
        GLES30.glGenTextures(texs.size, texs, 0)

        var ok = true
        for (i in fbos.indices) {
            val w: Int
            val h: Int
            when (i) {
                IDX_L1_OUT_A, IDX_L1_OUT_B, IDX_L1_SCRATCH -> {
                    w = dims.w1
                    h = dims.h1
                }
                IDX_L2_A, IDX_L2_B -> {
                    w = dims.w2
                    h = dims.h2
                }
                else -> {
                    w = dims.w3
                    h = dims.h3
                }
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[i])
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA8,
                w,
                h,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[i])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                texs[i],
                0
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                ok = false
                break
            }
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        if (!ok) {
            deletePyramidFbos(hasGlContext = true)
            return false
        }
        fbosReady = true
        return true
    }

    /**
     * Renders a true multi-pass Gaussian blurred 2D texture from [oesTexId] in canvas UV space.
     *
     * @param vaoId Shared fullscreen quad VAO bound during blur passes.
     * @param oesTexId Source external OES video texture.
     * @param mat 4x4 UV matrix (e.g. bgMatA / videoMat) mapping cropped canvas UV -> OES UV.
     * @param crop 2-float crop vector applied around 0.5 before [mat].
     * @param blurLevel Blur strength in (0.0, 1.0].
     * @param slotIndex 0 for Slot A (writes to L1_OUT_A) or 1 for Slot B (writes to L1_OUT_B without clobbering A).
     * @param explicitWidth Optional surface width override; falls back to active GL_VIEWPORT width.
     * @param explicitHeight Optional surface height override; falls back to active GL_VIEWPORT height.
     * @return GL_TEXTURE_2D handle containing the blurred image, or 0 if unavailable.
     */
    fun renderBlur(
        vaoId: Int,
        oesTexId: Int,
        mat: FloatArray,
        crop: FloatArray,
        blurLevel: Float,
        slotIndex: Int,
        explicitWidth: Int = 0,
        explicitHeight: Int = 0
    ): Int {
        if (vaoId == 0 || oesTexId == 0 || blurLevel <= 0.001f) return 0
        if (!ensurePrograms()) return 0

        GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, savedFbo, 0)
        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, savedViewport, 0)
        val wasScissorEnabled = GLES30.glIsEnabled(GLES30.GL_SCISSOR_TEST)
        val wasBlendEnabled = GLES30.glIsEnabled(GLES30.GL_BLEND)

        val vpW = if (explicitWidth > 0) explicitWidth else savedViewport[2]
        val vpH = if (explicitHeight > 0) explicitHeight else savedViewport[3]

        try {
            if (wasScissorEnabled) GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            if (wasBlendEnabled) GLES30.glDisable(GLES30.GL_BLEND)

            if (!ensurePyramidFbos(vpW, vpH)) {
                return 0
            }

            GaussianBlurMath.planPasses(blurLevel, plan)
            GaussianBlurMath.computeGaussian13LinearTaps(plan.passSigma, blurWeights, blurOffsets)

            val outL1Idx = if (slotIndex == 0) IDX_L1_OUT_A else IDX_L1_OUT_B

            GLES30.glBindVertexArray(vaoId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

            // Step 1: Anti-aliased 3x3 Gaussian downsample from OES video -> L1 output target
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[outL1Idx])
            GLES30.glViewport(0, 0, dims.w1, dims.h1)
            GLES30.glUseProgram(progOesDown)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES30.glUniform1i(uOesTexLoc, 0)
            GLES30.glUniformMatrix4fv(uOesMatLoc, 1, false, mat, 0)
            GLES30.glUniform2fv(uOesCropLoc, 1, crop, 0)
            GLES30.glUniform2f(uOesDstTexelLoc, 1.0f / dims.w1.toFloat(), 1.0f / dims.h1.toFloat())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

            when (plan.targetLevel) {
                1 -> {
                    runSeparableGaussian(
                        srcDstIdx = outL1Idx,
                        scratchIdx = IDX_L1_SCRATCH,
                        width = dims.w1,
                        height = dims.h1,
                        passCount = plan.passCount
                    )
                }
                2 -> {
                    runDownsample2D(
                        srcIdx = outL1Idx,
                        srcW = dims.w1,
                        srcH = dims.h1,
                        dstIdx = IDX_L2_A,
                        dstW = dims.w2,
                        dstH = dims.h2
                    )
                    runSeparableGaussian(
                        srcDstIdx = IDX_L2_A,
                        scratchIdx = IDX_L2_B,
                        width = dims.w2,
                        height = dims.h2,
                        passCount = plan.passCount
                    )
                    runUpsample2D(
                        srcIdx = IDX_L2_A,
                        srcW = dims.w2,
                        srcH = dims.h2,
                        dstIdx = outL1Idx,
                        dstW = dims.w1,
                        dstH = dims.h1
                    )
                }
                else -> {
                    runDownsample2D(
                        srcIdx = outL1Idx,
                        srcW = dims.w1,
                        srcH = dims.h1,
                        dstIdx = IDX_L2_A,
                        dstW = dims.w2,
                        dstH = dims.h2
                    )
                    runDownsample2D(
                        srcIdx = IDX_L2_A,
                        srcW = dims.w2,
                        srcH = dims.h2,
                        dstIdx = IDX_L3_A,
                        dstW = dims.w3,
                        dstH = dims.h3
                    )
                    runSeparableGaussian(
                        srcDstIdx = IDX_L3_A,
                        scratchIdx = IDX_L3_B,
                        width = dims.w3,
                        height = dims.h3,
                        passCount = plan.passCount
                    )
                    runUpsample2D(
                        srcIdx = IDX_L3_A,
                        srcW = dims.w3,
                        srcH = dims.h3,
                        dstIdx = IDX_L2_A,
                        dstW = dims.w2,
                        dstH = dims.h2
                    )
                    runUpsample2D(
                        srcIdx = IDX_L2_A,
                        srcW = dims.w2,
                        srcH = dims.h2,
                        dstIdx = outL1Idx,
                        dstW = dims.w1,
                        dstH = dims.h1
                    )
                }
            }

            return texs[outL1Idx]
        } finally {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            GLES30.glBindVertexArray(0)
            GLES30.glUseProgram(0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, savedFbo[0])
            if (savedViewport[2] > 0 && savedViewport[3] > 0) {
                GLES30.glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3])
            }
            if (wasScissorEnabled) GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
            if (wasBlendEnabled) GLES30.glEnable(GLES30.GL_BLEND)
        }
    }

    private fun runDownsample2D(
        srcIdx: Int,
        srcW: Int,
        srcH: Int,
        dstIdx: Int,
        dstW: Int,
        dstH: Int
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[dstIdx])
        GLES30.glViewport(0, 0, dstW, dstH)
        GLES30.glUseProgram(progDown2D)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[srcIdx])
        GLES30.glUniform1i(uDown2DTexLoc, 0)
        GLES30.glUniform2f(uDown2DSrcTexelLoc, 1.0f / srcW.toFloat(), 1.0f / srcH.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun runSeparableGaussian(
        srcDstIdx: Int,
        scratchIdx: Int,
        width: Int,
        height: Int,
        passCount: Int
    ) {
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(progGauss1D)
        GLES30.glUniform1i(uGaussTexLoc, 0)
        GLES30.glUniform4fv(uGaussWeightsLoc, 1, blurWeights, 0)
        GLES30.glUniform4fv(uGaussOffsetsLoc, 1, blurOffsets, 0)

        val invW = 1.0f / width.toFloat()
        val invH = 1.0f / height.toFloat()

        for (i in 0 until passCount) {
            // Horizontal pass: srcDst -> scratch
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[scratchIdx])
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[srcDstIdx])
            GLES30.glUniform2f(uGaussDirLoc, invW, 0.0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // Vertical pass: scratch -> srcDst
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[srcDstIdx])
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[scratchIdx])
            GLES30.glUniform2f(uGaussDirLoc, 0.0f, invH)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    private fun runUpsample2D(
        srcIdx: Int,
        srcW: Int,
        srcH: Int,
        dstIdx: Int,
        dstW: Int,
        dstH: Int
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[dstIdx])
        GLES30.glViewport(0, 0, dstW, dstH)
        GLES30.glUseProgram(progUp2D)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[srcIdx])
        GLES30.glUniform1i(uUp2DTexLoc, 0)
        GLES30.glUniform2f(uUp2DHalfPixelLoc, 0.5f / srcW.toFloat(), 0.5f / srcH.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    companion object {
        private const val IDX_L1_OUT_A = 0
        private const val IDX_L1_OUT_B = 1
        private const val IDX_L1_SCRATCH = 2
        private const val IDX_L2_A = 3
        private const val IDX_L2_B = 4
        private const val IDX_L3_A = 5
        private const val IDX_L3_B = 6
    }
}
