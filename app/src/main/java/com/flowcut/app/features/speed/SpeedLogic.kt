/**
 * Feature:     speed
 * File role:   logic
 * Responsible: Pure speed calculations, piecewise slider mapping, and TimeMap transformations
 * Depends on:  core/time, shared
 * Used by:     SpeedCommands, SpeedUi
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.speed

import com.flowcut.app.core.time.TimeMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure logic and calculations for playback speed.
 */
object SpeedLogic {

    const val MIN_SPEED: Float = 0.2f
    const val MAX_SPEED: Float = 4.0f
    const val MIN_CLIP_DURATION_MS: Long = 200L

    val PRESET_SPEEDS = listOf(0.2f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 4.0f)

    val SLIDER_TICK_MARKS: List<Pair<Float, String>> = listOf(
        0.2f to "0.2x",
        1.0f to "1x",
        2.0f to "2x",
        3.0f to "3x",
        4.0f to "4x"
    )

    /**
     * Maps speed (0.2x..4.0x) to a non-linear slider position (0.0..1.0)
     * giving higher precision to slow-mo ranges (0.2x..1.0x).
     */
    fun speedToSlider(speed: Float): Float {
        val s = if (speed.isFinite()) speed.coerceIn(MIN_SPEED, MAX_SPEED) else 1.0f
        return if (s <= 1.0f) {
            ((s - 0.2f) / 0.8f) * 0.35f
        } else {
            0.35f + ((s - 1.0f) / 3.0f) * 0.65f
        }
    }

    /**
     * Maps slider position (0.0..1.0) back to speed with magnetic snapping around 1.0x.
     */
    fun sliderToSpeed(slider: Float, maxSpeed: Float = MAX_SPEED): Float {
        val safeMax = maxSpeed.coerceIn(MIN_SPEED, MAX_SPEED)
        val p = if (slider.isFinite()) slider.coerceIn(0.0f, 1.0f) else 0.35f
        val rawSpeed = if (p <= 0.35f) {
            val t = p / 0.35f
            0.2f + t * 0.8f
        } else {
            val t = (p - 0.35f) / 0.65f
            1.0f + t * 3.0f
        }
        val snapped = if (abs(rawSpeed - 1.0f) <= 0.05f) {
            1.0f
        } else if (rawSpeed <= 1.0f) {
            ((rawSpeed * 20f).roundToInt() / 20f)
        } else {
            ((rawSpeed * 10f).roundToInt() / 10f)
        }
        return snapped.coerceIn(MIN_SPEED, safeMax)
    }

    /**
     * Precision +/- nudge: 0.05x steps in slow-mo (0.2x..1.0x), 0.1x steps above 1.0x.
     */
    fun nudgeSpeed(currentSpeed: Float, direction: Int, maxSpeed: Float = MAX_SPEED): Float {
        val safeMax = maxSpeed.coerceIn(MIN_SPEED, MAX_SPEED)
        val safeCurrent = if (currentSpeed.isFinite()) currentSpeed.coerceIn(MIN_SPEED, safeMax) else 1.0f
        val next = when {
            direction < 0 -> {
                val step = if (safeCurrent <= 1.001f) 0.05f else 0.1f
                safeCurrent - step
            }
            direction > 0 -> {
                val step = if (safeCurrent < 0.999f) 0.05f else 0.1f
                safeCurrent + step
            }
            else -> safeCurrent
        }
        val rounded = if (next <= 1.0f) {
            (next * 20f).roundToInt() / 20f
        } else {
            (next * 10f).roundToInt() / 10f
        }
        return rounded.coerceIn(MIN_SPEED, safeMax)
    }

    /**
     * Computes resulting clip duration in milliseconds from source span and target speed.
     */
    fun computeResultingDurationMs(
        sourceSpanUs: Long,
        speed: Float,
        minDurationMs: Long = MIN_CLIP_DURATION_MS
    ): Long {
        if (sourceSpanUs <= 0L) return minDurationMs
        val safeSpeed = if (speed.isFinite()) speed.coerceIn(MIN_SPEED, MAX_SPEED) else 1.0f
        val (num, den) = speedToFraction(safeSpeed)
        val safeNum = maxOf(1, num)
        val timelineDurUs = (sourceSpanUs * den.toLong()) / safeNum.toLong()
        return maxOf(minDurationMs, timelineDurUs / 1000L)
    }

    /**
     * Returns true when the given TimeMap represents a freeze-frame clip (speedNum == 0).
     */
    fun isFreezeTimeMap(timeMap: TimeMap?): Boolean = timeMap != null && timeMap.speedNum == 0

    /**
     * Converts a decimal speed into a rational fraction (speedNum / speedDen).
     */
    fun speedToFraction(speed: Float): Pair<Int, Int> {
        val safeSpeed = if (speed.isFinite()) speed.coerceIn(MIN_SPEED, MAX_SPEED) else 1.0f
        val roundedHundredths = maxOf(1, (safeSpeed * 100f).roundToInt())
        return Pair(roundedHundredths, 100)
    }

    /**
     * Creates a new [TimeMap] for the target speed preserving existing trim inUs / outUs.
     */
    fun createSpeedTimeMap(
        currentMap: TimeMap?,
        clipDurationMs: Long,
        speed: Float
    ): TimeMap {
        val (num, den) = speedToFraction(speed)
        val inUs = currentMap?.inUs ?: 0L
        val outUs = currentMap?.outUs ?: (clipDurationMs * 1000L)
        return TimeMap(
            inUs = inUs,
            outUs = outUs,
            speedNum = num,
            speedDen = den
        )
    }
}
