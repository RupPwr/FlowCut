package com.flowcut.app.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure, JVM-testable geometry helpers shared between PreviewBox, EditorScreen,
 * PreviewRenderer, and ExportEngine so canvas sizing, buffer aspect rounding,
 * and micro-mismatch edge snapping stay 100% aligned across all aspect ratios.
 */
object PreviewAspectFitMath {

    /**
     * Codec macroblock alignment (16px) frequently produces clips whose coded
     * aspect ratio differs from the canonical canvas ratio by 0.5%-2.2%
     * (e.g., 1080x1904 = 0.5672 vs 9:16 = 0.5625 -> 0.84%; 848x480 = 1.7667
     * vs 16:9 = 1.7778 -> 0.62%). When the clip is unrotated (or a cardinal
     * 90-degree multiple) and within this relative tolerance of the canvas,
     * snap-cover fills the canvas edge-to-edge so no distracting 1-6px gap or
     * hairline blur strip appears along the perimeter.
     */
    const val MICRO_MISMATCH_TOLERANCE: Float = 0.025f

    private const val CARDINAL_ROTATION_EPS_DEG: Float = 0.05f
    private const val MIN_ASPECT: Float = 0.05f
    private const val MAX_ASPECT: Float = 20.0f

    data class CanvasBoxSize(
        val width: Float,
        val height: Float
    )

    data class BufferSize(
        val width: Int,
        val height: Int
    )

    /**
     * Computes the exact largest rectangle with [targetAspect] (width / height)
     * that fits completely inside [containerWidth] x [containerHeight].
     */
    fun computeCanvasBoxSize(
        containerWidth: Float,
        containerHeight: Float,
        targetAspect: Float
    ): CanvasBoxSize {
        if (!containerWidth.isFinite() || !containerHeight.isFinite() ||
            containerWidth <= 0f || containerHeight <= 0f
        ) {
            return CanvasBoxSize(0f, 0f)
        }
        val safeAspect = sanitizeAspect(targetAspect)
        val containerAspect = containerWidth / containerHeight
        return if (safeAspect >= containerAspect) {
            CanvasBoxSize(
                width = containerWidth,
                height = (containerWidth / safeAspect).coerceAtMost(containerHeight)
            )
        } else {
            CanvasBoxSize(
                width = (containerHeight * safeAspect).coerceAtMost(containerWidth),
                height = containerHeight
            )
        }
    }

    /**
     * Computes even-aligned SurfaceView buffer dimensions whose aspect ratio
     * matches [targetAspect] as closely as possible (using nearest-even rounding
     * instead of floor truncation, which can skew ratios by up to 2px).
     */
    fun computePreviewBufferSize(
        targetAspect: Float,
        shortSidePx: Int = 720
    ): BufferSize {
        val safeShort = ((shortSidePx / 2f).roundToInt() * 2).coerceAtLeast(2)
        val safeAspect = sanitizeAspect(targetAspect)
        return if (safeAspect >= 1f) {
            val h = safeShort
            val w = roundToNearestEven(h * safeAspect)
            BufferSize(width = w, height = h)
        } else {
            val w = safeShort
            val h = roundToNearestEven(w / safeAspect)
            BufferSize(width = w, height = h)
        }
    }

    /**
     * Returns true when [videoAspect] rotated by [rotationDeg] matches
     * [canvasAspect] closely enough that edge-to-edge cover removes codec
     * macroblock gaps without perceptible cropping.
     */
    fun shouldSnapCoverMicroMismatch(
        videoAspect: Float,
        canvasAspect: Float,
        rotationDeg: Float = 0f,
        tolerance: Float = MICRO_MISMATCH_TOLERANCE
    ): Boolean {
        if (!videoAspect.isFinite() || !canvasAspect.isFinite() ||
            videoAspect <= 0f || canvasAspect <= 0f
        ) {
            return false
        }
        val normRot = ((rotationDeg % 360f) + 360f) % 360f
        val distToQuarter = normRot % 90f
        val isCardinal = distToQuarter <= CARDINAL_ROTATION_EPS_DEG ||
            (90f - distToQuarter) <= CARDINAL_ROTATION_EPS_DEG
        if (!isCardinal) return false

        val quarterTurns = ((normRot / 90f).roundToInt()) % 4
        val effectiveAspect = if (quarterTurns == 1 || quarterTurns == 3) {
            1f / videoAspect
        } else {
            videoAspect
        }
        val relDiff = abs(effectiveAspect - canvasAspect) / max(effectiveAspect, canvasAspect)
        return relDiff <= tolerance
    }

    /**
     * Computes base foreground scale along X and Y in normalized screen coordinates
     * so that the video fits tightly inside [canvasAspect], snapping to edge-to-edge
     * cover when [shouldSnapCoverMicroMismatch] holds.
     */
    fun computeForegroundBaseScale(
        videoAspect: Float,
        canvasAspect: Float,
        rotationDeg: Float
    ): Pair<Float, Float> {
        val safeVideo = sanitizeAspect(videoAspect)
        val safeCanvas = sanitizeAspect(canvasAspect)
        val rad = Math.toRadians(rotationDeg.toDouble())
        val absCos = abs(kotlin.math.cos(rad)).toFloat()
        val absSin = abs(kotlin.math.sin(rad)).toFloat()

        val maxBaseW = safeCanvas / (safeVideo * absCos + absSin).coerceAtLeast(0.0001f)
        val maxBaseH = 1.0f / (safeVideo * absSin + absCos).coerceAtLeast(0.0001f)
        val base = if (shouldSnapCoverMicroMismatch(safeVideo, safeCanvas, rotationDeg)) {
            max(maxBaseW, maxBaseH)
        } else {
            minOf(maxBaseW, maxBaseH)
        }
        return (base * safeVideo / safeCanvas) to base
    }

    private fun sanitizeAspect(aspect: Float): Float {
        if (!aspect.isFinite() || aspect <= 0f) return 16f / 9f
        return aspect.coerceIn(MIN_ASPECT, MAX_ASPECT)
    }

    private fun roundToNearestEven(value: Float): Int {
        if (!value.isFinite() || value <= 2f) return 2
        return ((value / 2f).roundToInt() * 2).coerceAtLeast(2)
    }
}
