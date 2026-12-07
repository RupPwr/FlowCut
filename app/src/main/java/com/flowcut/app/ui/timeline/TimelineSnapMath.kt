package com.flowcut.app.ui.timeline

import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.OverlayItem
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure, allocation-light magnetic snap math for timeline editing.
 *
 * Collects alignment anchors across:
 * - Timeline boundaries (0L, totalTimelineUs)
 * - Current Playhead position
 * - Main track clip start & end points
 * - All overlay items' (PIP, Text, Sticker, Audio, Filter, Effect, Mosaic) start & end points
 *
 * Uses a gentle pixel-space threshold so elements snap smoothly into alignment
 * without fighting fine manual adjustments.
 */
object TimelineSnapMath {

    const val DEFAULT_SNAP_THRESHOLD_DP: Float = 7.5f
    const val LIVE_SNAP_ENTER_THRESHOLD_DP: Float = 5.5f
    const val LIVE_SNAP_EXIT_MULTIPLIER: Float = 1.45f
    const val MIN_SNAP_THRESHOLD_US: Long = 25_000L
    const val MAX_SNAP_THRESHOLD_US: Long = 220_000L

    data class EdgeSnapResult(
        val timeUs: Long,
        val snapped: Boolean,
        val guideUs: Long
    )

    data class SpanSnapResult(
        val startUs: Long,
        val endUs: Long,
        val snapped: Boolean,
        val guideUs: Long
    )

    /**
     * Converts a gentle dp-based magnetic pull radius into microseconds at the current zoom.
     */
    fun computeThresholdUs(
        pxPerUs: Double,
        density: Float,
        thresholdDp: Float = DEFAULT_SNAP_THRESHOLD_DP
    ): Long {
        if (pxPerUs <= 0.0 || density <= 0f) return MIN_SNAP_THRESHOLD_US
        val thresholdPx = thresholdDp * density
        return (thresholdPx / pxPerUs).roundToLong().coerceIn(MIN_SNAP_THRESHOLD_US, MAX_SNAP_THRESHOLD_US)
    }

    /**
     * Collects all relevant magnetic alignment timestamps on the timeline.
     *
     * @param excludeOverlayId Overlay currently being moved or trimmed (excluded so it never snaps to itself).
     * @param excludeMainClipEdgeIndex Main clip index whose edge is currently being trimmed (-1 if none).
     * @param excludeMainClipIsLeft True if the left edge of [excludeMainClipEdgeIndex] is being trimmed.
     * @param includePlayhead True to include [playheadUs] as a snap anchor.
     */
    fun collectSnapTargets(
        snapshot: TimelineSnapshot,
        overlayItems: List<OverlayItem>,
        playheadUs: Long,
        excludeOverlayId: String? = null,
        excludeMainClipEdgeIndex: Int = -1,
        excludeMainClipIsLeft: Boolean = false,
        includePlayhead: Boolean = true
    ): LongArray {
        val totalUs = msToUs(snapshot.totalMs).coerceAtLeast(0L)
        val clipCount = snapshot.main.n
        var laneItemCount = 0
        for (l in snapshot.lanes.indices) {
            laneItemCount += snapshot.lanes[l].n
        }
        val maxEntries = 3 + (clipCount * 2) + (overlayItems.size * 2) + (laneItemCount * 2)
        val raw = LongArray(maxEntries)
        var count = 0

        fun addTarget(tUs: Long) {
            if (tUs < 0L) return
            if (count < raw.size) {
                raw[count++] = tUs
            }
        }

        addTarget(0L)
        if (totalUs > 0L) {
            addTarget(totalUs)
        }
        if (includePlayhead && playheadUs >= 0L) {
            addTarget(playheadUs)
        }

        for (i in 0 until clipCount) {
            val startUs = msToUs(snapshot.main.startMs[i])
            val endUs = msToUs(snapshot.main.endMs[i])
            val skipStart = (i == excludeMainClipEdgeIndex && excludeMainClipIsLeft) ||
                (excludeMainClipEdgeIndex >= 0 && !excludeMainClipIsLeft && i > excludeMainClipEdgeIndex)
            val skipEnd = (i == excludeMainClipEdgeIndex && !excludeMainClipIsLeft) ||
                (excludeMainClipEdgeIndex >= 0 && !excludeMainClipIsLeft && i > excludeMainClipEdgeIndex)
            if (!skipStart) addTarget(startUs)
            if (!skipEnd) addTarget(endUs)
        }

        for (i in overlayItems.indices) {
            val item = overlayItems[i]
            if (excludeOverlayId != null && item.id == excludeOverlayId) continue
            addTarget(item.startUs)
            addTarget(item.endUs)
        }

        for (l in snapshot.lanes.indices) {
            val lane = snapshot.lanes[l]
            for (idx in 0 until lane.n) {
                addTarget(msToUs(lane.startMs[idx]))
                addTarget(msToUs(lane.endMs[idx]))
            }
        }

        return if (count == raw.size) raw else raw.copyOf(count)
    }

    /**
     * Applies a light magnetic snap to a single timestamp (trim handle edge or keyframe).
     */
    fun snapEdge(
        candidateUs: Long,
        targets: LongArray,
        thresholdUs: Long,
        minUs: Long = 0L,
        maxUs: Long = Long.MAX_VALUE
    ): EdgeSnapResult {
        if (thresholdUs <= 0L || targets.isEmpty()) {
            return EdgeSnapResult(candidateUs.coerceIn(minUs, maxUs), snapped = false, guideUs = Long.MIN_VALUE)
        }
        var bestTarget = Long.MIN_VALUE
        var bestDist = Long.MAX_VALUE
        for (i in targets.indices) {
            val t = targets[i]
            if (t < minUs || t > maxUs) continue
            val d = abs(candidateUs - t)
            if (d <= thresholdUs && d < bestDist) {
                bestDist = d
                bestTarget = t
            }
        }
        return if (bestTarget != Long.MIN_VALUE) {
            EdgeSnapResult(timeUs = bestTarget, snapped = true, guideUs = bestTarget)
        } else {
            EdgeSnapResult(timeUs = candidateUs.coerceIn(minUs, maxUs), snapped = false, guideUs = Long.MIN_VALUE)
        }
    }

    /**
     * Applies a light magnetic snap to a fixed-duration span (moving a PIP, Text, Sticker, Audio, or Pin).
     * Evaluates both start and end edges against [targets] and snaps to the closer anchor within [thresholdUs].
     */
    fun snapSpan(
        candidateStartUs: Long,
        durationUs: Long,
        minStartUs: Long,
        maxStartUs: Long,
        targets: LongArray,
        thresholdUs: Long
    ): SpanSnapResult {
        val clampedMin = minStartUs.coerceAtLeast(0L)
        val clampedMax = maxStartUs.coerceAtLeast(clampedMin)
        val clampedStart = candidateStartUs.coerceIn(clampedMin, clampedMax)
        val safeDur = durationUs.coerceAtLeast(0L)

        if (thresholdUs <= 0L || targets.isEmpty()) {
            return SpanSnapResult(
                startUs = clampedStart,
                endUs = clampedStart + safeDur,
                snapped = false,
                guideUs = Long.MIN_VALUE
            )
        }

        val candidateEndUs = clampedStart + safeDur
        var bestStart = clampedStart
        var bestGuide = Long.MIN_VALUE
        var bestDist = Long.MAX_VALUE

        for (i in targets.indices) {
            val t = targets[i]

            // Check start-edge alignment
            if (t in clampedMin..clampedMax) {
                val dStart = abs(clampedStart - t)
                if (dStart <= thresholdUs && dStart < bestDist) {
                    bestDist = dStart
                    bestStart = t
                    bestGuide = t
                }
            }

            // Check end-edge alignment
            val startForEndSnap = t - safeDur
            if (startForEndSnap in clampedMin..clampedMax) {
                val dEnd = abs(candidateEndUs - t)
                if (dEnd <= thresholdUs && dEnd < bestDist) {
                    bestDist = dEnd
                    bestStart = startForEndSnap
                    bestGuide = t
                }
            }
        }

        return if (bestGuide != Long.MIN_VALUE) {
            SpanSnapResult(
                startUs = bestStart,
                endUs = bestStart + safeDur,
                snapped = true,
                guideUs = bestGuide
            )
        } else {
            SpanSnapResult(
                startUs = clampedStart,
                endUs = clampedStart + safeDur,
                snapped = false,
                guideUs = Long.MIN_VALUE
            )
        }
    }

    /**
     * Hysteresis-stabilized magnetic edge snap:
     * captures gently within [enterThresholdUs], holds cleanly against micro-tremors up to
     * `enterThresholdUs * LIVE_SNAP_EXIT_MULTIPLIER`, and detaches smoothly when dragged past it.
     */
    fun snapEdgeWithHysteresis(
        candidateUs: Long,
        targets: LongArray,
        enterThresholdUs: Long,
        previousGuideUs: Long = Long.MIN_VALUE,
        minUs: Long = 0L,
        maxUs: Long = Long.MAX_VALUE
    ): EdgeSnapResult {
        val clamped = candidateUs.coerceIn(minUs, maxUs)
        if (enterThresholdUs <= 0L || targets.isEmpty()) {
            return EdgeSnapResult(clamped, snapped = false, guideUs = Long.MIN_VALUE)
        }

        val exitThresholdUs = (enterThresholdUs * LIVE_SNAP_EXIT_MULTIPLIER)
            .roundToLong()
            .coerceAtLeast(enterThresholdUs)

        var bestEnterTarget = Long.MIN_VALUE
        var bestEnterDist = Long.MAX_VALUE
        for (i in targets.indices) {
            val t = targets[i]
            if (t < minUs || t > maxUs) continue
            val d = abs(clamped - t)
            if (d <= enterThresholdUs && d < bestEnterDist) {
                bestEnterDist = d
                bestEnterTarget = t
            }
        }

        if (previousGuideUs != Long.MIN_VALUE && previousGuideUs in minUs..maxUs) {
            val prevDist = abs(clamped - previousGuideUs)
            if (bestEnterTarget != Long.MIN_VALUE && bestEnterTarget != previousGuideUs && bestEnterDist < prevDist) {
                return EdgeSnapResult(timeUs = bestEnterTarget, snapped = true, guideUs = bestEnterTarget)
            }
            if (prevDist <= exitThresholdUs) {
                return EdgeSnapResult(timeUs = previousGuideUs, snapped = true, guideUs = previousGuideUs)
            }
        }

        return if (bestEnterTarget != Long.MIN_VALUE) {
            EdgeSnapResult(timeUs = bestEnterTarget, snapped = true, guideUs = bestEnterTarget)
        } else {
            EdgeSnapResult(timeUs = clamped, snapped = false, guideUs = Long.MIN_VALUE)
        }
    }

    /**
     * Hysteresis-stabilized magnetic span snap evaluating both start and end edges cleanly.
     */
    fun snapSpanWithHysteresis(
        candidateStartUs: Long,
        durationUs: Long,
        minStartUs: Long,
        maxStartUs: Long,
        targets: LongArray,
        enterThresholdUs: Long,
        previousGuideUs: Long = Long.MIN_VALUE
    ): SpanSnapResult {
        val clampedMin = minStartUs.coerceAtLeast(0L)
        val clampedMax = maxStartUs.coerceAtLeast(clampedMin)
        val clampedStart = candidateStartUs.coerceIn(clampedMin, clampedMax)
        val safeDur = durationUs.coerceAtLeast(0L)

        if (enterThresholdUs <= 0L || targets.isEmpty()) {
            return SpanSnapResult(clampedStart, clampedStart + safeDur, snapped = false, guideUs = Long.MIN_VALUE)
        }

        val exitThresholdUs = (enterThresholdUs * LIVE_SNAP_EXIT_MULTIPLIER)
            .roundToLong()
            .coerceAtLeast(enterThresholdUs)
        val candidateEndUs = clampedStart + safeDur

        var bestEnterStart = clampedStart
        var bestEnterGuide = Long.MIN_VALUE
        var bestEnterDist = Long.MAX_VALUE
        for (i in targets.indices) {
            val t = targets[i]
            if (t in clampedMin..clampedMax) {
                val dStart = abs(clampedStart - t)
                if (dStart <= enterThresholdUs && dStart < bestEnterDist) {
                    bestEnterDist = dStart
                    bestEnterStart = t
                    bestEnterGuide = t
                }
            }
            val startForEndSnap = t - safeDur
            if (startForEndSnap in clampedMin..clampedMax) {
                val dEnd = abs(candidateEndUs - t)
                if (dEnd <= enterThresholdUs && dEnd < bestEnterDist) {
                    bestEnterDist = dEnd
                    bestEnterStart = startForEndSnap
                    bestEnterGuide = t
                }
            }
        }

        if (previousGuideUs != Long.MIN_VALUE) {
            var lockedStart = Long.MIN_VALUE
            var prevDist = Long.MAX_VALUE
            if (previousGuideUs in clampedMin..clampedMax) {
                val dStart = abs(clampedStart - previousGuideUs)
                if (dStart < prevDist) {
                    prevDist = dStart
                    lockedStart = previousGuideUs
                }
            }
            val startForEndSnap = previousGuideUs - safeDur
            if (startForEndSnap in clampedMin..clampedMax) {
                val dEnd = abs(candidateEndUs - previousGuideUs)
                if (dEnd < prevDist) {
                    prevDist = dEnd
                    lockedStart = startForEndSnap
                }
            }

            if (lockedStart != Long.MIN_VALUE) {
                if (bestEnterGuide != Long.MIN_VALUE && bestEnterGuide != previousGuideUs && bestEnterDist < prevDist) {
                    return SpanSnapResult(bestEnterStart, bestEnterStart + safeDur, snapped = true, guideUs = bestEnterGuide)
                }
                if (prevDist <= exitThresholdUs) {
                    return SpanSnapResult(lockedStart, lockedStart + safeDur, snapped = true, guideUs = previousGuideUs)
                }
            }
        }

        return if (bestEnterGuide != Long.MIN_VALUE) {
            SpanSnapResult(bestEnterStart, bestEnterStart + safeDur, snapped = true, guideUs = bestEnterGuide)
        } else {
            SpanSnapResult(clampedStart, clampedStart + safeDur, snapped = false, guideUs = Long.MIN_VALUE)
        }
    }
}
