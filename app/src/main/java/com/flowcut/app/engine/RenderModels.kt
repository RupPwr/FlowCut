package com.flowcut.app.engine

import android.opengl.Matrix
import com.flowcut.app.core.feature.FrameCtx
import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.core.model.TransitionType
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlayheadReader
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Default preview canvas dimensions (720x1280, 9:16 portrait).
 * Export stays at full user-selected output resolution.
 */
const val PREVIEW_W: Int = 720
const val PREVIEW_H: Int = 1280

/** Active core architecture flag (always true). */
const val USE_NEW_CORE: Boolean = true

typealias ClipFilterState = ClipFilterParams

/**
 * Minimal [PlayheadReader] implementation for testing or standalone playback.
 */
class DefaultPlayheadReader(
    @Volatile override var timeUs: Long = 0L,
    @Volatile override var mode: PlayMode = PlayMode.PAUSED,
    @Volatile override var generation: Int = 0
) : PlayheadReader

/**
 * Zero-allocation container holding resolved frame metadata.
 */
class ResolvedFrame {
    var clipAIndex: Int = -1
    var clipAId: String? = null
    var clipAPath: String? = null
    var clipASourceUs: Long = 0L

    var isTransition: Boolean = false
    var clipBIndex: Int = -1
    var clipBId: String? = null
    var clipBPath: String? = null
    var clipBSourceUs: Long = 0L

    var transitionType: TransitionType = TransitionType.NONE
    var linearP: Float = 0f
    var generation: Int = 0
    var tUs: Long = 0L

    fun reset() {
        clipAIndex = -1
        clipAId = null
        clipAPath = null
        clipASourceUs = 0L
        isTransition = false
        clipBIndex = -1
        clipBId = null
        clipBPath = null
        clipBSourceUs = 0L
        transitionType = TransitionType.NONE
        linearP = 0f
        generation = 0
        tUs = 0L
    }
}

/**
 * Reusable [FrameCtx] implementation without heap allocation.
 */
class MutableFrameCtx : FrameCtx {
    override var tUs: Long = 0L
    override var snapshot: TimelineSnapshot = TimelineSnapshot.EMPTY
    override var active: ActiveSet = ActiveSet(0)
    override var outputWidth: Int = PREVIEW_W
    override var outputHeight: Int = PREVIEW_H
}

/**
 * Reusable zero-allocation holder for resolved filter/effect preset and intensity state.
 */
class MutableFilterEffectOut {
    var filterPresetId: Int = 0
    var filterIntensity: Float = 1.0f
    var effectPresetId: Int = 0
    var effectIntensity: Float = 1.0f
}

/**
 * Per-clip transform state: rotation in degrees (continuous Float),
 * horizontal mirror, scale, pan, opacity, and crop rect / aspect mode.
 */
data class ClipTransform(
    var rotationDeg: Float = 0f,
    var isFlippedH: Boolean = false,
    var scale: Float = 1.0f, // 0.25f to 5.0f
    var panX: Float = 0.0f,  // normalized screen offset
    var panY: Float = 0.0f,  // normalized screen offset
    var opacity: Float = 1.0f, // 0.0f to 1.0f, default 1.0f = 100%
    var cropAspectMode: AspectRatioMode = AspectRatioMode.ORIGINAL,
    var customCropEnabled: Boolean = false,
    var cropLeft: Float = 0.0f,
    var cropTop: Float = 0.0f,
    var cropRight: Float = 1.0f,
    var cropBottom: Float = 1.0f
) {
    val hasActiveCustomCrop: Boolean
        get() = customCropEnabled && (
            cropLeft > 0.001f ||
            cropTop > 0.001f ||
            cropRight < 0.999f ||
            cropBottom < 0.999f
        )

    companion object {
        val DEFAULT = ClipTransform(0f, false, 1.0f, 0.0f, 0.0f, 1.0f, AspectRatioMode.ORIGINAL)
    }
}

/**
 * Per-clip color adjustment state:
 * Normalized values in -1.0f..1.0f (sharpness & sharpPlus in 0.0f..1.0f), all defaulting to 0.0f.
 */
data class ClipColorAdjust(
    val brightness: Float = 0f,  // -1f..1f (UI: -50 to +50)
    val contrast: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val saturation: Float = 0f,  // -1f..1f (UI: -50 to +50, -1f = grayscale)
    val exposure: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val warmth: Float = 0f,      // -1f..1f (UI: -50 to +50, cool to warm)
    val tint: Float = 0f,        // -1f..1f (UI: -50 to +50, green to magenta)
    val highlights: Float = 0f,  // -1f..1f (UI: -50 to +50)
    val shadows: Float = 0f,     // -1f..1f (UI: -50 to +50)
    val sharpness: Float = 0f,   //  0f..1f (UI:  0 to 100)
    val vignette: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val clarity: Float = 0f,     // -1f..1f (UI: -50 to +50)
    val sharpPlus: Float = 0f    //  0f..1f (UI:  0 to 100)
) {
    val isIdentity: Boolean get() =
        brightness == 0f && contrast == 0f && saturation == 0f &&
        exposure == 0f && warmth == 0f && tint == 0f &&
        highlights == 0f && shadows == 0f && sharpness == 0f && vignette == 0f &&
        clarity == 0f && sharpPlus == 0f

    companion object {
        val DEFAULT = ClipColorAdjust()
    }
}

/**
 * Per-clip canvas background state:
 * NONE (black padding), COLOR (solid ARGB color), BLUR (Gaussian blur of the clip), or gradient index.
 */
enum class BackgroundType { NONE, COLOR, BLUR }

data class ClipBackground(
    val type: BackgroundType = BackgroundType.NONE,
    val colorArgb: Int = 0xFF000000.toInt(), // Used when type == COLOR
    val blurLevel: Float = 0.5f,             // 0.1f..1.0f (presets: 0.25f, 0.5f, 0.75f, 1.0f)
    val gradientIndex: Int = -1              // -1 = none, 0..5 = smooth 2-color vertical gradients
) {
    companion object {
        val DEFAULT = ClipBackground()
    }
}

/**
 * 12 Pro aspect ratios supported across Preview and Export.
 * All export dimensions are even integers divisible by 2 for MediaCodec H.264/HEVC compatibility.
 */
enum class AspectRatioMode(
    val id: Int,
    val label: String,
    val aspect: Float,
    val exportWidth: Int,
    val exportHeight: Int,
    val ratioWidth: Int = 9,
    val ratioHeight: Int = 16
) {
    ORIGINAL(-1, "Original", 0f, 0, 0, 0, 0),
    RATIO_9_16(0, "9:16", 9f / 16f, 1080, 1920, 9, 16),
    RATIO_16_9(1, "16:9", 16f / 9f, 1920, 1080, 16, 9),
    RATIO_1_1(2, "1:1", 1f / 1f, 1080, 1080, 1, 1),
    RATIO_4_5(3, "4:5", 4f / 5f, 1080, 1350, 4, 5),
    RATIO_4_3(4, "4:3", 4f / 3f, 1440, 1080, 4, 3),
    RATIO_3_4(5, "3:4", 3f / 4f, 1080, 1440, 3, 4),
    RATIO_5_4(6, "5:4", 5f / 4f, 1350, 1080, 5, 4),
    RATIO_3_2(7, "3:2", 3f / 2f, 1620, 1080, 3, 2),
    RATIO_2_3(8, "2:3", 2f / 3f, 1080, 1620, 2, 3),
    RATIO_2_1(9, "2:1", 2f / 1f, 1920, 960, 2, 1),
    RATIO_1_2(10, "1:2", 1f / 2f, 960, 1920, 1, 2),
    RATIO_21_9(11, "21:9", 21f / 9f, 1920, 822, 21, 9);

    val width: Int get() = exportWidth
    val height: Int get() = exportHeight

    companion object {
        fun fromIndex(index: Int): AspectRatioMode =
            entries.firstOrNull { it.id == index } ?: entries.getOrNull(index) ?: RATIO_9_16

        fun fromLabel(label: String): AspectRatioMode =
            entries.firstOrNull { it.label.equals(label, ignoreCase = true) } ?: RATIO_9_16
    }
}

/**
 * Pure geometry, crop, background-packing, color-packing, and overlay projection math
 * shared across UI sheets, [NativeTimelineSnapshotMapper], and unit tests.
 */
object ClipRenderMath {

    fun packBackground(bg: ClipBackground, outParams: FloatArray): Int {
        if (bg.gradientIndex in 0..5) {
            outParams[0] = bg.gradientIndex.toFloat()
            outParams[1] = 0f
            outParams[2] = 0f
            outParams[3] = 0f
            return 3
        }
        return when (bg.type) {
            BackgroundType.NONE -> {
                outParams[0] = 0f
                outParams[1] = 0f
                outParams[2] = 0f
                outParams[3] = 0f
                0
            }
            BackgroundType.COLOR -> {
                val r = ((bg.colorArgb ushr 16) and 0xFF) / 255f
                val g = ((bg.colorArgb ushr 8) and 0xFF) / 255f
                val b = (bg.colorArgb and 0xFF) / 255f
                val a = ((bg.colorArgb ushr 24) and 0xFF) / 255f
                outParams[0] = r
                outParams[1] = g
                outParams[2] = b
                outParams[3] = a
                1
            }
            BackgroundType.BLUR -> {
                outParams[0] = 0f
                outParams[1] = 0f
                outParams[2] = 0f
                outParams[3] = bg.blurLevel.coerceIn(0.01f, 1.0f)
                2
            }
        }
    }

    fun resolveTargetCropAspect(mode: AspectRatioMode): Float = when {
        mode == AspectRatioMode.ORIGINAL -> 0f
        mode.aspect > 0f -> mode.aspect
        mode.ratioWidth > 0 && mode.ratioHeight > 0 -> mode.ratioWidth.toFloat() / mode.ratioHeight.toFloat()
        else -> 0f
    }

    fun computeCenteredCropUvFraction(
        displayWidth: Int,
        displayHeight: Int,
        mode: AspectRatioMode,
        outWh: FloatArray
    ) {
        if (mode == AspectRatioMode.ORIGINAL) {
            outWh[0] = 1.0f
            outWh[1] = 1.0f
            return
        }
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
        val targetAspect = resolveTargetCropAspect(mode)
        if (targetAspect <= 0f) {
            outWh[0] = 1.0f
            outWh[1] = 1.0f
            return
        }
        if (srcAspect > targetAspect) {
            outWh[0] = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
            outWh[1] = 1.0f
        } else {
            outWh[0] = 1.0f
            outWh[1] = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
        }
    }

    fun applyClipCropToTexMatrix(
        rawMat: FloatArray,
        outMat: FloatArray,
        displayWidth: Int,
        displayHeight: Int,
        transform: ClipTransform,
        scratchCropMat: FloatArray
    ) {
        if (transform.customCropEnabled) {
            val left = transform.cropLeft.coerceIn(0f, 0.9f)
            val top = transform.cropTop.coerceIn(0f, 0.9f)
            val right = transform.cropRight.coerceIn(left + 0.1f, 1f)
            val bottom = transform.cropBottom.coerceIn(top + 0.1f, 1f)
            val cw = (right - left).coerceIn(0.05f, 1.0f)
            val ch = (bottom - top).coerceIn(0.05f, 1.0f)
            if (abs(cw - 1.0f) < 0.0001f && abs(ch - 1.0f) < 0.0001f) {
                System.arraycopy(rawMat, 0, outMat, 0, 16)
                return
            }
            for (i in 0 until 16) scratchCropMat[i] = 0f
            scratchCropMat[0] = cw
            scratchCropMat[5] = ch
            scratchCropMat[10] = 1.0f
            scratchCropMat[12] = left
            scratchCropMat[13] = 1.0f - bottom
            scratchCropMat[15] = 1.0f
            Matrix.multiplyMM(outMat, 0, rawMat, 0, scratchCropMat, 0)
            return
        }
        val mode = transform.cropAspectMode
        if (mode == AspectRatioMode.ORIGINAL) {
            System.arraycopy(rawMat, 0, outMat, 0, 16)
            return
        }
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
        val targetAspect = resolveTargetCropAspect(mode)
        if (targetAspect <= 0f) {
            System.arraycopy(rawMat, 0, outMat, 0, 16)
            return
        }
        val cw: Float
        val ch: Float
        if (srcAspect > targetAspect) {
            cw = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
            ch = 1.0f
        } else {
            cw = 1.0f
            ch = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
        }
        if (abs(cw - 1.0f) < 0.0001f && abs(ch - 1.0f) < 0.0001f) {
            System.arraycopy(rawMat, 0, outMat, 0, 16)
            return
        }
        for (i in 0 until 16) scratchCropMat[i] = 0f
        scratchCropMat[0] = cw
        scratchCropMat[5] = ch
        scratchCropMat[10] = 1.0f
        scratchCropMat[12] = 0.5f * (1.0f - cw)
        scratchCropMat[13] = 0.5f * (1.0f - ch)
        scratchCropMat[15] = 1.0f
        Matrix.multiplyMM(outMat, 0, rawMat, 0, scratchCropMat, 0)
    }

    fun computeVideoAspect(
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        transform: ClipTransform = ClipTransform.DEFAULT,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ): Float {
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        var cropW = (cropRight - cropLeft).coerceIn(0.05f, 1.0f)
        var cropH = (cropBottom - cropTop).coerceIn(0.05f, 1.0f)
        if (transform.customCropEnabled &&
            cropLeft == 0.0f && cropTop == 0.0f && cropRight == 1.0f && cropBottom == 1.0f
        ) {
            val left = transform.cropLeft.coerceIn(0f, 0.9f)
            val top = transform.cropTop.coerceIn(0f, 0.9f)
            val right = transform.cropRight.coerceIn(left + 0.1f, 1f)
            val bottom = transform.cropBottom.coerceIn(top + 0.1f, 1f)
            cropW = (right - left).coerceIn(0.05f, 1.0f)
            cropH = (bottom - top).coerceIn(0.05f, 1.0f)
        } else if (transform.cropAspectMode != AspectRatioMode.ORIGINAL &&
            cropLeft == 0.0f && cropTop == 0.0f && cropRight == 1.0f && cropBottom == 1.0f
        ) {
            val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
            val targetAspect = resolveTargetCropAspect(transform.cropAspectMode)
            if (targetAspect > 0f) {
                if (srcAspect > targetAspect) {
                    cropW = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
                    cropH = 1.0f
                } else {
                    cropW = 1.0f
                    cropH = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
                }
            }
        }
        return ((rawW * cropW) / (rawH * cropH)).coerceIn(0.01f, 100f)
    }

    fun shouldUseAutoBlurBackground(
        bgMode: Int,
        transform: ClipTransform,
        videoAspect: Float,
        canvasAspect: Float
    ): Boolean {
        if (bgMode != 0) return false
        if (transform.hasActiveCustomCrop || transform.cropAspectMode != AspectRatioMode.ORIGINAL) return false
        if (transform.scale < 0.999f) return true
        if (PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, canvasAspect, transform.rotationDeg)) {
            return false
        }
        return abs(videoAspect - canvasAspect) > 0.01f
    }

    fun isForegroundCoveringCanvas(
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ): Boolean {
        val normRot = ((transform.rotationDeg % 360f) + 360f) % 360f
        val nearestCardinal = ((normRot / 90.0).roundToInt() * 90) % 360
        if (abs(normRot - nearestCardinal) > 0.05f) {
            return false
        }
        val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform)

        val rad = Math.toRadians(normRot.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val maxBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val maxBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
        val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

        val wV = baseSize * videoAspect
        val hV = baseSize

        val scale = transform.scale.coerceIn(0.1f, 10.0f)
        val hw = ((wV * cosA + hV * sinA) / aScreen) * scale
        val hh = (wV * sinA + hV * cosA) * scale
        val eps = 1e-4f

        return (transform.panX - hw <= -0.5f + eps) &&
            (transform.panX + hw >= 0.5f - eps) &&
            (transform.panY - hh <= -0.5f + eps) &&
            (transform.panY + hh >= 0.5f - eps)
    }

    fun computeFgNormMatrix(
        outMat: FloatArray,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ) {
        Matrix.setIdentityM(outMat, 0)
        val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform, cropLeft, cropTop, cropRight, cropBottom)

        val rad = Math.toRadians(transform.rotationDeg.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val maxBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val maxBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
        val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

        val wV = baseSize * videoAspect
        val hV = baseSize

        val scaleVidX = 0.5f / wV
        val scaleVidY = 0.5f / hV

        Matrix.translateM(outMat, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(outMat, 0, scaleVidX, scaleVidY, 1f)
        val sInv = 1.0f / transform.scale.coerceIn(0.1f, 10.0f)
        Matrix.scaleM(outMat, 0, sInv, sInv, 1f)
        if (transform.rotationDeg != 0f) {
            Matrix.rotateM(outMat, 0, transform.rotationDeg, 0f, 0f, 1f)
        }
        if (transform.isFlippedH) {
            Matrix.scaleM(outMat, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(outMat, 0, aScreen, 1.0f, 1f)
        Matrix.translateM(outMat, 0, -0.5f - transform.panX, -0.5f - transform.panY, 0f)
    }

    fun computeBgNormMatrix(
        outMat: FloatArray,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ) {
        Matrix.setIdentityM(outMat, 0)
        val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val rot = (((Math.round(transform.rotationDeg / 90.0).toInt() * 90) % 360 + 360) % 360)
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        val videoAspect = (rawW / rawH).coerceIn(0.01f, 100f)

        val rad = Math.toRadians(rot.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val minBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val minBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val bgBaseSize = maxOf(minBaseW, minBaseH)

        val bgWV = bgBaseSize * videoAspect
        val bgHV = bgBaseSize

        val scaleBgX = 0.5f / bgWV
        val scaleBgY = 0.5f / bgHV

        Matrix.translateM(outMat, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(outMat, 0, scaleBgX, scaleBgY, 1f)
        if (rot != 0) {
            Matrix.rotateM(outMat, 0, rot.toFloat(), 0f, 0f, 1f)
        }
        if (transform.isFlippedH) {
            Matrix.scaleM(outMat, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(outMat, 0, aScreen, 1.0f, 1f)
        Matrix.translateM(outMat, 0, -0.5f, -0.5f, 0f)
    }

    fun packAdjust(adjust: ClipColorAdjust, out0: FloatArray, out1: FloatArray, out2: FloatArray) {
        out0[0] = adjust.brightness
        out0[1] = adjust.contrast
        out0[2] = adjust.saturation
        out0[3] = adjust.exposure
        out1[0] = adjust.warmth
        out1[1] = adjust.tint
        out1[2] = adjust.highlights
        out1[3] = adjust.shadows
        out2[0] = adjust.sharpness
        out2[1] = adjust.vignette
        out2[2] = adjust.clarity
        out2[3] = adjust.sharpPlus
    }

    fun calculateClipCrop(
        displayWidth: Int,
        displayHeight: Int,
        transform: ClipTransform,
        out: FloatArray,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ) {
        val cropW = (cropRight - cropLeft).coerceIn(0.01f, 1.0f)
        val cropH = (cropBottom - cropTop).coerceIn(0.01f, 1.0f)
        out[0] = cropW
        out[1] = cropH
    }

    fun calculateCropInto(displayWidth: Int, displayHeight: Int, out: FloatArray) {
        val aspect = displayWidth.toFloat() / displayHeight.toFloat()
        val target = if (RenderStateStore.canvasAspectRatio > 0f) RenderStateStore.canvasAspectRatio else (9f / 16f)
        if (aspect > target) {
            out[0] = target / aspect
            out[1] = 1.0f
        } else {
            out[0] = 1.0f
            out[1] = aspect / target
        }
    }

    fun calculateCrop(clip: com.flowcut.app.model.Clip, canvasAspectRatio: Float = RenderStateStore.canvasAspectRatio): FloatArray {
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

    fun applyTransformMatrix(
        mat: FloatArray,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ) {
        computeFgNormMatrix(mat, transform, displayWidth, displayHeight, canvasAspect, cropLeft, cropTop, cropRight, cropBottom)
    }

    fun computeScissorRect(
        width: Int,
        height: Int,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        out: IntArray,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ): Boolean {
        val aScreen = if (canvasAspect > 0f) canvasAspect else if (height > 0) width.toFloat() / height.toFloat() else (9.0f / 16.0f)
        val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform)

        val rad = Math.toRadians(transform.rotationDeg.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val maxBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val maxBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
        val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

        val wV = baseSize * videoAspect
        val hV = baseSize

        val scale = transform.scale.coerceIn(0.1f, 10.0f)
        val rx = ((wV * cosA + hV * sinA) / aScreen) * scale
        val ry = (wV * sinA + hV * cosA) * scale

        val leftNorm = 0.5f + transform.panX - rx
        val rightNorm = 0.5f + transform.panX + rx
        val bottomNorm = 0.5f + transform.panY - ry
        val topNorm = 0.5f + transform.panY + ry
        val eps = 1e-4f

        if (leftNorm <= eps && rightNorm >= 1f - eps && bottomNorm <= eps && topNorm >= 1f - eps) {
            out[0] = 0
            out[1] = 0
            out[2] = width
            out[3] = height
            return false
        }

        val xMin = floor((leftNorm * width).toDouble()).toInt().coerceIn(0, width)
        val xMax = ceil((rightNorm * width).toDouble()).toInt().coerceIn(0, width)
        val yMin = floor((bottomNorm * height).toDouble()).toInt().coerceIn(0, height)
        val yMax = ceil((topNorm * height).toDouble()).toInt().coerceIn(0, height)

        out[0] = xMin
        out[1] = yMin
        out[2] = (xMax - xMin).coerceAtLeast(0)
        out[3] = (yMax - yMin).coerceAtLeast(0)
        return true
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
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ): Boolean {
        val aScreen = if (displayHeight > 0) displayWidth.toFloat() / displayHeight.toFloat()
        else if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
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
        val diag = sqrt(hw * hw + hh * hh) * scale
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
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ) {
        val aScreen = if (displayHeight > 0) displayWidth.toFloat() / displayHeight.toFloat()
        else if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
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

        Matrix.setIdentityM(outMvp, 0)
        Matrix.translateM(outMvp, 0, transform.panX * 2.0f, transform.panY * 2.0f, 0f)
        Matrix.scaleM(outMvp, 0, 1.0f, aScreen, 1.0f)
        if (transform.rotationDeg != 0f) {
            Matrix.rotateM(outMvp, 0, -transform.rotationDeg, 0f, 0f, 1f)
        }
        if (transform.isFlippedH) {
            Matrix.scaleM(outMvp, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(outMvp, 0, hw * scale, hh * scale, 1f)
    }

    fun toLegacyClip(clip: Clip): com.flowcut.app.model.Clip {
        val tm = clip.timeMap
        val effDurMs = if (tm != null && tm.speedNum > 0 && tm.outUs > 0L) {
            usToMs(tm.outUs)
        } else {
            maxOf(clip.durationMs, usToMs(tm?.outUs ?: 0L))
        }
        return com.flowcut.app.model.Clip(
            id = clip.id,
            path = clip.path,
            durationMs = effDurMs,
            width = clip.width,
            height = clip.height,
            rotation = clip.rotation,
            frameRate = clip.frameRate,
            isStill = clip.isStill
        )
    }
}
