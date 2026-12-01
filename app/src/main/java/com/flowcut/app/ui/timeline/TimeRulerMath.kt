package com.flowcut.app.ui.timeline

import kotlin.math.ceil

/**
 * Pure, zero-allocation math for Time Ruler label intervals and tick subdivisions.
 *
 * All functions return primitive values so TimelineCanvas.onDraw obeys Rule R10
 * (zero heap allocations on the hot draw path) while guaranteeing that adjacent
 * time labels never overlap at any zoom level, screen density, or font scale.
 */
object TimeRulerMath {

    const val MIN_LABEL_SPACING_DP = 52f
    const val LABEL_HORIZONTAL_GAP_DP = 22f
    const val MIN_MINOR_TICK_SPACING_DP = 7f

    private const val SECONDS_PER_HOUR = 3_600L

    /**
     * Human-friendly time ruler intervals in ascending order (seconds):
     * 1s, 2s, 5s, 10s, 15s, 30s, 1m, 2m, 5m, 10m, 15m, 30m, 1h.
     */
    val MAJOR_INTERVALS_SEC: LongArray = longArrayOf(
        1L,
        2L,
        5L,
        10L,
        15L,
        30L,
        60L,
        120L,
        300L,
        600L,
        900L,
        1800L,
        3600L
    )

    private val SUB_DIVS_1 = intArrayOf(10, 5, 2, 1)
    private val SUB_DIVS_2 = intArrayOf(10, 4, 2, 1)
    private val SUB_DIVS_5 = intArrayOf(5, 1)
    private val SUB_DIVS_10 = intArrayOf(10, 5, 2, 1)
    private val SUB_DIVS_15 = intArrayOf(15, 3, 1)
    private val SUB_DIVS_30 = intArrayOf(6, 3, 2, 1)
    private val SUB_DIVS_60 = intArrayOf(6, 4, 2, 1)
    private val SUB_DIVS_120 = intArrayOf(4, 2, 1)
    private val SUB_DIVS_300 = intArrayOf(5, 1)
    private val SUB_DIVS_600 = intArrayOf(10, 5, 2, 1)
    private val SUB_DIVS_900 = intArrayOf(3, 1)
    private val SUB_DIVS_1800 = intArrayOf(6, 3, 2, 1)
    private val SUB_DIVS_HOUR_PLUS = intArrayOf(6, 4, 2, 1)

    /**
     * Computes the minimum center-to-center pixel spacing required between adjacent
     * time ruler labels so they always remain readable with comfortable breathing room.
     */
    fun minLabelSpacingPx(density: Float, sampleLabelWidthPx: Float): Float {
        val safeDensity = density.coerceAtLeast(0.5f)
        val safeLabelWidth = sampleLabelWidthPx.coerceAtLeast(0f)
        val floorPx = MIN_LABEL_SPACING_DP * safeDensity
        val labelPlusGapPx = safeLabelWidth + (LABEL_HORIZONTAL_GAP_DP * safeDensity)
        return maxOf(floorPx, labelPlusGapPx)
    }

    /**
     * Selects the smallest clean major label interval (in seconds) whose rendered pixel
     * distance (`step * pxPerSec`) is at least [minLabelSpacingPx].
     *
     * Guarantees zero label overlap for any positive finite [pxPerSec].
     */
    fun computeMajorStepSec(pxPerSec: Double, minLabelSpacingPx: Float): Long {
        if (!pxPerSec.isFinite() || pxPerSec <= 0.0) return 10L
        val requiredPx = minLabelSpacingPx.coerceAtLeast(1f).toDouble()

        for (i in MAJOR_INTERVALS_SEC.indices) {
            val candidate = MAJOR_INTERVALS_SEC[i]
            if (candidate * pxPerSec >= requiredPx) {
                return candidate
            }
        }

        // Defensive fallback beyond 1 hour: snap up to clean whole-hour multiples
        val neededSec = ceil(requiredPx / pxPerSec).toLong().coerceAtLeast(SECONDS_PER_HOUR)
        val hours = (neededSec + SECONDS_PER_HOUR - 1L) / SECONDS_PER_HOUR
        return hours * SECONDS_PER_HOUR
    }

    /**
     * Selects a clean, exact-divisor subdivision count for minor ticks between adjacent
     * major labels while keeping minor tick spacing at least [minTickSpacingPx].
     */
    fun computeSubDivisions(
        majorStepSec: Long,
        pxPerSec: Double,
        minTickSpacingPx: Float
    ): Int {
        if (!pxPerSec.isFinite() || pxPerSec <= 0.0 || majorStepSec <= 0L) return 1
        val safeMinTickPx = minTickSpacingPx.coerceAtLeast(1f).toDouble()
        val majorSpanPx = majorStepSec * pxPerSec

        val candidates = when (majorStepSec) {
            1L -> SUB_DIVS_1
            2L -> SUB_DIVS_2
            5L -> SUB_DIVS_5
            10L -> SUB_DIVS_10
            15L -> SUB_DIVS_15
            30L -> SUB_DIVS_30
            60L -> SUB_DIVS_60
            120L -> SUB_DIVS_120
            300L -> SUB_DIVS_300
            600L -> SUB_DIVS_600
            900L -> SUB_DIVS_900
            1800L -> SUB_DIVS_1800
            else -> SUB_DIVS_HOUR_PLUS
        }

        for (i in candidates.indices) {
            val div = candidates[i]
            if (majorSpanPx / div >= safeMinTickPx) {
                return div
            }
        }
        return 1
    }

    /**
     * Returns the first non-negative major tick second at or before [leftSec] aligned to
     * [majorStepSec], ensuring sub-ticks and trailing label characters entering from the
     * left edge of the viewport stay smoothly visible.
     */
    fun firstMajorSec(leftSec: Long, majorStepSec: Long): Long {
        if (majorStepSec <= 0L) return leftSec.coerceAtLeast(0L)
        val clamped = leftSec.coerceAtLeast(0L)
        return (clamped / majorStepSec) * majorStepSec
    }
}
