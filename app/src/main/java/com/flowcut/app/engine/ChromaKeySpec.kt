package com.flowcut.app.engine

import kotlin.math.roundToInt

/**
 * Per-clip Chroma Key configuration for Main Clip layers.
 * Uses the exact same parameterization as PIP/Image overlays (`chromaEnabled`, `chromaColorArgb`,
 * `chromaThreshold`, `chromaBlend`) so shader math, live preview, export, and UI behave identically.
 *
 * Parameter ranges:
 * - [threshold] maps linearly to UI **Strength** (0..100 -> 0.0f..0.80f).
 * - [shadow] maps linearly to UI **Shadow** (0..100 -> 0.0f..0.40f).
 */
data class ClipChromaKey(
    val enabled: Boolean = false,
    val colorArgb: Int = DEFAULT_KEY_COLOR_ARGB,
    val threshold: Float = 0.0f,
    val shadow: Float = 0.0f
) {
    /** True only when keying will visibly affect output pixels. */
    val isEffectivelyActive: Boolean
        get() = enabled && threshold > MIN_ACTIVE_THRESHOLD

    companion object {
        const val DEFAULT_KEY_COLOR_ARGB: Int = 0xFF00FF00.toInt()
        const val MAX_THRESHOLD: Float = 0.80f
        const val MAX_SHADOW: Float = 0.40f
        const val MIN_ACTIVE_THRESHOLD: Float = 0.001f

        val DEFAULT = ClipChromaKey()
    }
}

/**
 * Pure-Kotlin conversions and sampling utilities shared by Main Clip and PIP Chroma Key UI/engine.
 */
object ChromaKeyMath {

    /** Default Strength percentage applied automatically on first color pick when Strength is 0. */
    const val INITIAL_PICK_STRENGTH_PERCENT: Int = 25

    /** Default Shadow percentage applied automatically on first color pick when both are 0. */
    const val INITIAL_PICK_SHADOW_PERCENT: Int = 15

    fun strengthPercentToThreshold(percent: Int): Float {
        val clamped = percent.coerceIn(0, 100)
        return (clamped / 100f) * ClipChromaKey.MAX_THRESHOLD
    }

    fun thresholdToStrengthPercent(threshold: Float): Int {
        if (!threshold.isFinite()) return 0
        val norm = (threshold / ClipChromaKey.MAX_THRESHOLD).coerceIn(0f, 1f)
        return (norm * 100f).roundToInt().coerceIn(0, 100)
    }

    fun shadowPercentToBlend(percent: Int): Float {
        val clamped = percent.coerceIn(0, 100)
        return (clamped / 100f) * ClipChromaKey.MAX_SHADOW
    }

    fun blendToShadowPercent(blend: Float): Int {
        if (!blend.isFinite()) return 0
        val norm = (blend / ClipChromaKey.MAX_SHADOW).coerceIn(0f, 1f)
        return (norm * 100f).roundToInt().coerceIn(0, 100)
    }

    fun clampSampleNormCoord(norm: Float): Float {
        if (!norm.isFinite()) return 0.5f
        return norm.coerceIn(0.0f, 1.0f)
    }

    /**
     * Averages an RGBA8888 byte buffer (4 bytes per pixel) into an opaque ARGB8888 color int.
     * Used by the GL 3x3 patch reader so sensor noise / video compression artifacts don't jitter
     * the sampled chroma key color while dragging the reticle.
     */
    fun averageRgbaPatchToArgb(rgbaBytes: ByteArray, pixelCount: Int): Int {
        if (pixelCount <= 0 || rgbaBytes.size < pixelCount * 4) {
            return ClipChromaKey.DEFAULT_KEY_COLOR_ARGB
        }
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (i in 0 until pixelCount) {
            val base = i * 4
            sumR += (rgbaBytes[base].toInt() and 0xFF)
            sumG += (rgbaBytes[base + 1].toInt() and 0xFF)
            sumB += (rgbaBytes[base + 2].toInt() and 0xFF)
        }
        val avgR = (sumR / pixelCount).toInt().coerceIn(0, 255)
        val avgG = (sumG / pixelCount).toInt().coerceIn(0, 255)
        val avgB = (sumB / pixelCount).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (avgR shl 16) or (avgG shl 8) or avgB
    }
}
