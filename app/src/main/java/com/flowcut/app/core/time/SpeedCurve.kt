package com.flowcut.app.core.time

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure Kotlin Curve Speed (Speed Ramp) model & piecewise integration engine.
 *
 * Strictly pure Kotlin (`core/` layer): zero Android, UI, engine, or audio dependencies.
 * Samples smooth speed curves (`0.1x..8.0x`) into monotonic piecewise [TimeMapSegment]s
 * whose integrated duration matches `NativeTimeMap` in C++ 1:1 (0 ms A/V drift across
 * both live preview and offline export).
 */
@Immutable
@Serializable
data class SpeedCurvePoint(
    val normPos: Float,
    val speed: Float
) {
    fun sanitized(): SpeedCurvePoint = SpeedCurvePoint(
        normPos = if (normPos.isFinite()) normPos.coerceIn(0f, 1f) else 0f,
        speed = if (speed.isFinite()) speed.coerceIn(MIN_CURVE_SPEED, MAX_CURVE_SPEED) else 1.0f
    )

    companion object {
        const val MIN_CURVE_SPEED = 0.1f
        const val MAX_CURVE_SPEED = 8.0f
    }
}

/**
 * Pure monotonic piecewise time-map segment produced by [SpeedCurve.sampleToSegments].
 * Maps directly onto C++ `NativeTimeSegment` in Snapshot v5.
 */
@Immutable
@Serializable
data class TimeMapSegment(
    val localTimelineStartUs: Long,
    val localTimelineEndUs: Long,
    val sourceStartUs: Long,
    val sourceEndUs: Long,
    val speedNum: Int,
    val speedDen: Int,
    val isFreeze: Boolean = false
)

enum class SpeedCurvePreset(
    val id: String,
    val displayName: String,
    val defaultPoints: List<SpeedCurvePoint>
) {
    NONE(
        id = "none",
        displayName = "None",
        defaultPoints = listOf(
            SpeedCurvePoint(0.0f, 1.0f),
            SpeedCurvePoint(1.0f, 1.0f)
        )
    ),
    MONTAGE(
        id = "montage",
        displayName = "Montage",
        defaultPoints = listOf(
            SpeedCurvePoint(0.00f, 0.50f),
            SpeedCurvePoint(0.25f, 0.50f),
            SpeedCurvePoint(0.50f, 3.50f),
            SpeedCurvePoint(0.75f, 0.75f),
            SpeedCurvePoint(1.00f, 1.00f)
        )
    ),
    HERO(
        id = "hero",
        displayName = "Hero",
        defaultPoints = listOf(
            SpeedCurvePoint(0.00f, 2.50f),
            SpeedCurvePoint(0.28f, 0.35f),
            SpeedCurvePoint(0.66f, 0.35f),
            SpeedCurvePoint(0.86f, 3.00f),
            SpeedCurvePoint(1.00f, 1.50f)
        )
    ),
    BULLET(
        id = "bullet",
        displayName = "Bullet",
        defaultPoints = listOf(
            SpeedCurvePoint(0.00f, 4.00f),
            SpeedCurvePoint(0.22f, 4.00f),
            SpeedCurvePoint(0.45f, 0.30f),
            SpeedCurvePoint(0.76f, 0.50f),
            SpeedCurvePoint(1.00f, 2.50f)
        )
    ),
    JUMP_CUT(
        id = "jump_cut",
        displayName = "Jump Cut",
        defaultPoints = listOf(
            SpeedCurvePoint(0.00f, 1.00f),
            SpeedCurvePoint(0.20f, 4.50f),
            SpeedCurvePoint(0.42f, 0.65f),
            SpeedCurvePoint(0.66f, 4.50f),
            SpeedCurvePoint(0.85f, 0.75f),
            SpeedCurvePoint(1.00f, 1.00f)
        )
    ),
    FLASH_IN(
        id = "flash_in",
        displayName = "Flash In",
        defaultPoints = listOf(
            SpeedCurvePoint(0.00f, 5.00f),
            SpeedCurvePoint(0.25f, 2.80f),
            SpeedCurvePoint(0.55f, 1.00f),
            SpeedCurvePoint(1.00f, 1.00f)
        )
    ),
    FLASH_OUT(
        id = "flash_out",
        displayName = "Flash Out",
        defaultPoints = listOf(
            SpeedCurvePoint(0.00f, 1.00f),
            SpeedCurvePoint(0.45f, 1.00f),
            SpeedCurvePoint(0.75f, 2.80f),
            SpeedCurvePoint(1.00f, 5.00f)
        )
    ),
    CUSTOM(
        id = "custom",
        displayName = "Custom",
        defaultPoints = listOf(
            SpeedCurvePoint(0.00f, 1.00f),
            SpeedCurvePoint(0.25f, 1.00f),
            SpeedCurvePoint(0.50f, 1.00f),
            SpeedCurvePoint(0.75f, 1.00f),
            SpeedCurvePoint(1.00f, 1.00f)
        )
    );

    fun toCurve(): SpeedCurve = SpeedCurve(
        presetId = id,
        points = defaultPoints
    )

    companion object {
        val BUILTIN_RAMPS: List<SpeedCurvePreset> = listOf(
            MONTAGE, HERO, BULLET, JUMP_CUT, FLASH_IN, FLASH_OUT
        )

        fun fromId(id: String?): SpeedCurvePreset =
            entries.firstOrNull { it.id == id } ?: CUSTOM
    }
}

@Immutable
@Serializable
data class SpeedCurve(
    val presetId: String = SpeedCurvePreset.CUSTOM.id,
    val points: List<SpeedCurvePoint> = SpeedCurvePreset.CUSTOM.defaultPoints
) {
    /**
     * Returns sorted, clamped control points guaranteed to span `[0.0f, 1.0f]` with >= 2 points.
     */
    fun normalizedPoints(): List<SpeedCurvePoint> {
        if (points.isEmpty()) return SpeedCurvePreset.NONE.defaultPoints
        val sorted = points
            .map { it.sanitized() }
            .sortedBy { it.normPos }

        // Deduplicate points with nearly identical normPos (keeping last value)
        val merged = ArrayList<SpeedCurvePoint>(sorted.size + 2)
        for (pt in sorted) {
            if (merged.isNotEmpty() && (pt.normPos - merged.last().normPos) < 0.0005f) {
                merged[merged.lastIndex] = pt
            } else {
                merged.add(pt)
            }
        }

        if (merged.isEmpty()) return SpeedCurvePreset.NONE.defaultPoints
        if (merged.first().normPos > 0.0005f) {
            merged.add(0, SpeedCurvePoint(0f, merged.first().speed))
        } else {
            merged[0] = merged[0].copy(normPos = 0f)
        }
        if (merged.last().normPos < 0.9995f) {
            merged.add(SpeedCurvePoint(1f, merged.last().speed))
        } else {
            merged[merged.lastIndex] = merged.last().copy(normPos = 1f)
        }
        return merged
    }

    /**
     * Smooth C1 cosine-eased speed evaluation at normalized source position `u in [0, 1]`.
     * Guaranteed strictly bounded within `[0.1f, 8.0f]` (no spline ringing/overshoot).
     */
    fun evaluateSpeedAt(normSourcePos: Float): Float {
        val pts = normalizedPoints()
        val u = if (normSourcePos.isFinite()) normSourcePos.coerceIn(0f, 1f) else 0f
        if (u <= pts.first().normPos) return pts.first().speed
        if (u >= pts.last().normPos) return pts.last().speed

        var hi = 1
        while (hi < pts.size && pts[hi].normPos < u) {
            hi++
        }
        if (hi >= pts.size) return pts.last().speed
        val p0 = pts[hi - 1]
        val p1 = pts[hi]
        val span = (p1.normPos - p0.normPos).coerceAtLeast(1e-5f)
        val t = ((u - p0.normPos) / span).coerceIn(0f, 1f)
        // Smooth cosine ease: zero derivative at every control point, strictly monotonic between p0 and p1
        val smoothT = (0.5 * (1.0 - cos(PI * t.toDouble()))).toFloat()
        val raw = p0.speed + (p1.speed - p0.speed) * smoothT
        return raw.coerceIn(SpeedCurvePoint.MIN_CURVE_SPEED, SpeedCurvePoint.MAX_CURVE_SPEED)
    }

    /**
     * True when this curve represents a non-trivial ramp (not flat 1.0x NONE).
     */
    fun isNonTrivial(): Boolean {
        if (presetId == SpeedCurvePreset.NONE.id) return false
        val pts = normalizedPoints()
        return pts.any { kotlin.math.abs(it.speed - 1.0f) > 0.005f }
    }

    /**
     * Samples the curve over `[sourceInUs, sourceOutUs]` into strictly monotonic, contiguous
     * piecewise [TimeMapSegment]s using Simpson 3-point reciprocal integration `dt = ∫ ds / v(s)`.
     *
     * Guarantees:
     * - Monotonic non-overlapping `localTimelineStartUs < localTimelineEndUs`
     * - Contiguous `sourceStartUs -> sourceEndUs` covering `[sourceInUs, sourceOutUs]` exactly
     * - Total timeline duration >= [MIN_CLIP_TIMELINE_US] (200 ms) unless `sourceSpan <= 0`
     */
    fun sampleToSegments(
        sourceInUs: Long,
        sourceOutUs: Long,
        sampleCount: Int = DEFAULT_SAMPLE_COUNT
    ): List<TimeMapSegment> {
        val safeIn = max(0L, sourceInUs)
        val safeOut = max(safeIn, sourceOutUs)
        val sourceSpanUs = safeOut - safeIn
        if (sourceSpanUs <= 0L) {
            return listOf(
                TimeMapSegment(
                    localTimelineStartUs = 0L,
                    localTimelineEndUs = MIN_CLIP_TIMELINE_US,
                    sourceStartUs = safeIn,
                    sourceEndUs = safeIn,
                    speedNum = 0,
                    speedDen = SPEED_DEN,
                    isFreeze = true
                )
            )
        }

        val n = sampleCount.coerceIn(MIN_SAMPLE_COUNT, MAX_SAMPLE_COUNT)
        val rawTimelineDurs = LongArray(n)
        val segSrcStarts = LongArray(n)
        val segSrcEnds = LongArray(n)
        var totalTimelineUs = 0L

        for (i in 0 until n) {
            val u0 = i.toDouble() / n.toDouble()
            val u1 = (i + 1).toDouble() / n.toDouble()
            val uMid = 0.5 * (u0 + u1)

            val s0 = safeIn + ((sourceSpanUs * i.toLong()) / n.toLong())
            val s1 = if (i == n - 1) safeOut else safeIn + ((sourceSpanUs * (i + 1).toLong()) / n.toLong())
            segSrcStarts[i] = s0
            segSrcEnds[i] = s1

            val ds = max(1L, s1 - s0).toDouble()
            val v0 = evaluateSpeedAt(u0.toFloat()).toDouble()
            val vMid = evaluateSpeedAt(uMid.toFloat()).toDouble()
            val v1 = evaluateSpeedAt(u1.toFloat()).toDouble()
            // Simpson's rule on 1/v(s)
            val dt = ds * ((1.0 / v0) + (4.0 / vMid) + (1.0 / v1)) / 6.0
            val durUs = max(1L, dt.roundToLong())
            rawTimelineDurs[i] = durUs
            totalTimelineUs += durUs
        }

        // Enforce 200ms minimum timeline duration cleanly by proportional scaling if needed
        if (totalTimelineUs < MIN_CLIP_TIMELINE_US && totalTimelineUs > 0L) {
            val scale = MIN_CLIP_TIMELINE_US.toDouble() / totalTimelineUs.toDouble()
            var scaledSum = 0L
            for (i in 0 until n) {
                val scaled = if (i == n - 1) {
                    max(1L, MIN_CLIP_TIMELINE_US - scaledSum)
                } else {
                    max(1L, (rawTimelineDurs[i].toDouble() * scale).roundToLong())
                }
                rawTimelineDurs[i] = scaled
                scaledSum += scaled
            }
        }

        val result = ArrayList<TimeMapSegment>(n)
        var cursorTimelineUs = 0L
        for (i in 0 until n) {
            val segDurUs = rawTimelineDurs[i]
            val segEndUs = cursorTimelineUs + segDurUs
            val s0 = segSrcStarts[i]
            val s1 = segSrcEnds[i]
            val ds = max(0L, s1 - s0)
            val effSpeed = if (segDurUs > 0L) {
                (ds.toDouble() / segDurUs.toDouble()).coerceIn(
                    SpeedCurvePoint.MIN_CURVE_SPEED.toDouble(),
                    SpeedCurvePoint.MAX_CURVE_SPEED.toDouble()
                )
            } else 1.0
            val speedNum = max(100, (effSpeed * SPEED_DEN.toDouble()).roundToInt())
            result.add(
                TimeMapSegment(
                    localTimelineStartUs = cursorTimelineUs,
                    localTimelineEndUs = segEndUs,
                    sourceStartUs = s0,
                    sourceEndUs = s1,
                    speedNum = speedNum,
                    speedDen = SPEED_DEN,
                    isFreeze = false
                )
            )
            cursorTimelineUs = segEndUs
        }
        return result
    }

    /**
     * Exact integrated timeline duration in microseconds matching [sampleToSegments].
     */
    fun computeTimelineDurationUs(
        sourceInUs: Long,
        sourceOutUs: Long,
        sampleCount: Int = DEFAULT_SAMPLE_COUNT
    ): Long {
        val segs = sampleToSegments(sourceInUs, sourceOutUs, sampleCount)
        return segs.lastOrNull()?.localTimelineEndUs ?: MIN_CLIP_TIMELINE_US
    }

    /**
     * Maps a local clip timeline timestamp (`0..totalDurationUs`) to exact source timestamp
     * using the exact same piecewise linear interpolation as C++ `NativeTimeMap::timelineToSourceUs`.
     */
    fun sourceUsAt(
        localTimelineUs: Long,
        sourceInUs: Long,
        sourceOutUs: Long,
        sampleCount: Int = DEFAULT_SAMPLE_COUNT
    ): Long {
        val segs = sampleToSegments(sourceInUs, sourceOutUs, sampleCount)
        if (segs.isEmpty()) return max(0L, sourceInUs)
        val t = max(0L, localTimelineUs)
        val last = segs.last()
        if (t >= last.localTimelineEndUs) return last.sourceEndUs

        for (seg in segs) {
            if (t <= seg.localTimelineEndUs) {
                if (seg.isFreeze || seg.speedNum == 0) return seg.sourceStartUs
                val segDur = seg.localTimelineEndUs - seg.localTimelineStartUs
                if (segDur <= 0L) return seg.sourceStartUs
                val localDelta = (t - seg.localTimelineStartUs).coerceIn(0L, segDur)
                val srcSpan = seg.sourceEndUs - seg.sourceStartUs
                val srcDelta = ((srcSpan.toDouble() * localDelta.toDouble()) / segDur.toDouble()).roundToLong()
                return (seg.sourceStartUs + srcDelta).coerceIn(seg.sourceStartUs, seg.sourceEndUs)
            }
        }
        return last.sourceEndUs
    }

    /**
     * Effective average speed (`sourceSpan / timelineDuration`) for fallback linear TimeMap fields.
     */
    fun averageSpeed(
        sourceInUs: Long,
        sourceOutUs: Long,
        sampleCount: Int = DEFAULT_SAMPLE_COUNT
    ): Float {
        val sourceSpanUs = max(0L, sourceOutUs - sourceInUs)
        if (sourceSpanUs <= 0L) return 1.0f
        val timelineDurUs = computeTimelineDurationUs(sourceInUs, sourceOutUs, sampleCount).coerceAtLeast(1L)
        return (sourceSpanUs.toDouble() / timelineDurUs.toDouble())
            .toFloat()
            .coerceIn(SpeedCurvePoint.MIN_CURVE_SPEED, SpeedCurvePoint.MAX_CURVE_SPEED)
    }

    /**
     * Splits this speed curve at [splitSourceUs] inside `[sourceInUs, sourceOutUs]` into two
     * independent [SpeedCurve]s whose normalized domains `[0, 1]` represent the left and right halves.
     */
    fun splitAtSourceUs(
        splitSourceUs: Long,
        sourceInUs: Long,
        sourceOutUs: Long
    ): Pair<SpeedCurve, SpeedCurve> {
        val span = (sourceOutUs - sourceInUs).coerceAtLeast(1L)
        val splitU = ((splitSourceUs - sourceInUs).toDouble() / span.toDouble())
            .toFloat()
            .coerceIn(0.01f, 0.99f)
        val splitSpeed = evaluateSpeedAt(splitU)
        val pts = normalizedPoints()

        val leftPts = ArrayList<SpeedCurvePoint>()
        for (p in pts) {
            if (p.normPos < splitU - 0.001f) {
                leftPts.add(SpeedCurvePoint((p.normPos / splitU).coerceIn(0f, 1f), p.speed))
            }
        }
        leftPts.add(SpeedCurvePoint(1.0f, splitSpeed))

        val rightPts = ArrayList<SpeedCurvePoint>()
        rightPts.add(SpeedCurvePoint(0.0f, splitSpeed))
        val rightSpan = (1f - splitU).coerceAtLeast(1e-4f)
        for (p in pts) {
            if (p.normPos > splitU + 0.001f) {
                rightPts.add(SpeedCurvePoint(((p.normPos - splitU) / rightSpan).coerceIn(0f, 1f), p.speed))
            }
        }

        val leftCurve = SpeedCurve(presetId = SpeedCurvePreset.CUSTOM.id, points = leftPts).let {
            SpeedCurve(presetId = SpeedCurvePreset.CUSTOM.id, points = it.normalizedPoints())
        }
        val rightCurve = SpeedCurve(presetId = SpeedCurvePreset.CUSTOM.id, points = rightPts).let {
            SpeedCurve(presetId = SpeedCurvePreset.CUSTOM.id, points = it.normalizedPoints())
        }
        return leftCurve to rightCurve
    }

    companion object {
        const val DEFAULT_SAMPLE_COUNT = 24
        const val MIN_SAMPLE_COUNT = 4
        const val MAX_SAMPLE_COUNT = 48
        const val SPEED_DEN = 1000
        const val MIN_CLIP_TIMELINE_US = 200_000L
    }
}
