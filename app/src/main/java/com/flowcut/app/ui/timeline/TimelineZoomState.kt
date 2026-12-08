package com.flowcut.app.ui.timeline

import androidx.compose.runtime.Stable
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

/**
 * Zoom state and coordinate mapping for TimelineCanvas (Section 8).
 * Manages dpPerSecond clamped to [0.4, 400.0] and provides single-rounding,
 * zero-allocation coordinate conversions between time (us) and Canvas pixels (X).
 */
@Stable
class TimelineZoomState(
    initialDpPerSecond: Double = DEFAULT_DP_PER_SECOND
) {
    companion object {
        const val MIN_DP_PER_SECOND = 0.4    // Fits 15 min (900s) on screen
        const val MAX_DP_PER_SECOND = 400.0  // Maximum zoom
        const val DEFAULT_DP_PER_SECOND = 75.0
        private val US_PER_SECOND = TimeUnit.SECONDS.toMicros(1L).toDouble()
    }

    @Volatile
    var dpPerSecond: Double = initialDpPerSecond.coerceIn(MIN_DP_PER_SECOND, MAX_DP_PER_SECOND)

    fun updateZoom(factor: Float) {
        dpPerSecond = (dpPerSecond * factor).coerceIn(MIN_DP_PER_SECOND, MAX_DP_PER_SECOND)
    }

    fun pxPerSecond(density: Float): Double = dpPerSecond * density

    fun pxPerUs(density: Float): Double = pxPerSecond(density) / US_PER_SECOND

    /**
     * Converts time (us) to Canvas X pixel position using precomputed offsetPx and integer halfWidthPx.
     * Prevents redundant recalculations on the hot path (Rule R10 & Section 8).
     */
    fun timeUsToX(tUs: Long, offsetPx: Long, halfWidthPx: Int, pxUs: Double): Float {
        val itemPx = Math.round(tUs * pxUs)
        return (itemPx - offsetPx + halfWidthPx).toFloat()
    }

    /**
     * Converts Canvas X pixel position to timeline time (us) using precomputed offsetPx and integer halfWidthPx.
     */
    fun xToTimeUs(x: Float, offsetPx: Long, halfWidthPx: Int, pxUs: Double): Long {
        if (pxUs <= 0.0) return 0L
        val targetPx = x - halfWidthPx + offsetPx
        val targetUs = Math.round(targetPx / pxUs)
        return targetUs.coerceAtLeast(0L)
    }

    /**
     * Converts time (us) to Canvas X pixel position.
     * When tUs == playheadUs, the result is exactly halfWidthPx (the fixed center playhead line).
     */
    fun timeUsToX(tUs: Long, playheadUs: Long, halfWidthPx: Float, density: Float): Float {
        val pxUs = pxPerUs(density)
        val offsetPx = (playheadUs * pxUs).roundToLong()
        val itemPx = (tUs * pxUs).roundToLong()
        return (itemPx - offsetPx + halfWidthPx).toFloat()
    }

    /**
     * Converts a Canvas X pixel position to timeline time (us).
     */
    fun xToTimeUs(x: Float, playheadUs: Long, halfWidthPx: Float, density: Float): Long {
        val pxUs = pxPerUs(density)
        val offsetPx = (playheadUs * pxUs).roundToLong()
        val targetPx = x - halfWidthPx + offsetPx
        val targetUs = Math.round(targetPx / pxUs)
        return targetUs.coerceAtLeast(0L)
    }
}

