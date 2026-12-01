package com.flowcut.app.ui.timeline

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import kotlin.math.roundToLong

data class TimelineClipTrimBounds(
    val isFreeze: Boolean,
    val maxSourceUs: Long,
    val minSourceSpanUs: Long,
    val maxSourceSpanUs: Long,
    val minAllowedInUs: Long,
    val maxAllowedInUs: Long,
    val minAllowedOutUs: Long,
    val maxAllowedOutUs: Long,
    val minFreezeDurationMs: Long,
    val maxFreezeDurationMs: Long
)

data class TimelineClipTrimStep(
    val inUs: Long,
    val outUs: Long,
    val freezeDurationMs: Long,
    val hitBoundary: Boolean
)

/**
 * Pure, unit-testable math for Timeline trim handle gestures.
 * Guarantees handles never exceed a clip's true available source duration (even for very short
 * clips, speed-modified clips, or freeze clips) and keeps timeline/playhead math synchronized
 * with the clamped clip boundaries.
 */
object TimelineTrimMath {

    const val MIN_TIMELINE_CLIP_US: Long = 200_000L
    const val MIN_FREEZE_DURATION_MS: Long = 200L
    const val MAX_FREEZE_DURATION_MS: Long = 30_000L
    const val MAX_PROJECT_TIMELINE_US: Long = 15L * 60L * 1_000_000L

    fun minSourceDurationUsForSpeed(
        speedNum: Int,
        speedDen: Int,
        minTimelineDurationUs: Long = MIN_TIMELINE_CLIP_US
    ): Long {
        if (speedNum <= 0 || speedDen <= 0) return minTimelineDurationUs
        val num = minTimelineDurationUs * speedNum.toLong()
        val den = speedDen.toLong()
        return (num + den - 1L) / den
    }

    fun maxSourceSpanUsForSpeed(
        speedNum: Int,
        speedDen: Int,
        maxTimelineDurationUs: Long
    ): Long {
        if (maxTimelineDurationUs <= 0L) return 0L
        if (speedNum <= 0 || speedDen <= 0) return maxTimelineDurationUs
        return (maxTimelineDurationUs * speedNum.toLong()) / speedDen.toLong()
    }

    fun timelineDurationUsForRange(
        inUs: Long,
        outUs: Long,
        speedNum: Int = 1,
        speedDen: Int = 1
    ): Long {
        val spanUs = (outUs - inUs).coerceAtLeast(0L)
        if (speedNum <= 0 || speedDen <= 0) return spanUs
        return (spanUs * speedDen.toLong()) / speedNum.toLong()
    }

    fun timelineDeltaToSourceDeltaUs(
        timelineDeltaUs: Long,
        speedNum: Int,
        speedDen: Int
    ): Long {
        if (speedNum <= 0 || speedDen <= 0) return timelineDeltaUs
        return ((timelineDeltaUs.toDouble() * speedNum.toDouble()) / speedDen.toDouble()).roundToLong()
    }

    fun sourceDeltaToTimelineDeltaUs(
        sourceDeltaUs: Long,
        speedNum: Int,
        speedDen: Int
    ): Long {
        if (speedNum <= 0 || speedDen <= 0) return sourceDeltaUs
        return ((sourceDeltaUs.toDouble() * speedDen.toDouble()) / speedNum.toDouble()).roundToLong()
    }

    /**
     * Resolves strict, non-inflated trim bounds for a clip on the timeline.
     * - Never mixes slow-motion [clipDurationMs] into source media bounds.
     * - Never inflates clips shorter than [MIN_TIMELINE_CLIP_US] past their actual duration.
     * - Always enforces the project's [maxProjectTimelineUs] ceiling.
     */
    fun resolveClipTrimBounds(
        initialMap: TimeMap,
        reportedNaturalUs: Long,
        clipDurationMs: Long,
        otherClipsDurationUs: Long = 0L,
        maxProjectTimelineUs: Long = MAX_PROJECT_TIMELINE_US
    ): TimelineClipTrimBounds {
        val safeInitialDurMs = clipDurationMs.coerceAtLeast(0L)
        val remainingTimelineBudgetUs = (maxProjectTimelineUs - otherClipsDurationUs.coerceAtLeast(0L))
            .coerceAtLeast(msToUs(safeInitialDurMs))

        if (initialMap.speedNum == 0) {
            val minFreezeMs = minOf(MIN_FREEZE_DURATION_MS, safeInitialDurMs).coerceAtLeast(1L)
            val maxBudgetMs = usToMs(remainingTimelineBudgetUs).coerceAtLeast(safeInitialDurMs)
            val maxFreezeMs = minOf(MAX_FREEZE_DURATION_MS, maxBudgetMs).coerceAtLeast(safeInitialDurMs)
            return TimelineClipTrimBounds(
                isFreeze = true,
                maxSourceUs = initialMap.inUs.coerceAtLeast(0L),
                minSourceSpanUs = 0L,
                maxSourceSpanUs = 0L,
                minAllowedInUs = initialMap.inUs.coerceAtLeast(0L),
                maxAllowedInUs = initialMap.inUs.coerceAtLeast(0L),
                minAllowedOutUs = initialMap.inUs.coerceAtLeast(0L),
                maxAllowedOutUs = initialMap.inUs.coerceAtLeast(0L),
                minFreezeDurationMs = minFreezeMs,
                maxFreezeDurationMs = maxFreezeMs
            )
        }

        val initialInUs = initialMap.inUs.coerceAtLeast(0L)
        val initialOutUs = maxOf(initialInUs, initialMap.outUs)
        val initialSpanUs = (initialOutUs - initialInUs).coerceAtLeast(0L)

        // True source ceiling: prefer reported media file duration; never mix slow-mo timeline durationMs
        val maxSourceUs = when {
            reportedNaturalUs > 0L -> maxOf(reportedNaturalUs, initialOutUs)
            initialOutUs > 0L -> initialOutUs
            else -> msToUs(safeInitialDurMs)
        }.coerceAtLeast(0L)

        val speedMinSourceUs = minSourceDurationUsForSpeed(initialMap.speedNum, initialMap.speedDen)
        // If the clip itself is already shorter than speedMinSourceUs, preserve its current span
        // as the floor instead of crashing coerceIn or artificially extending beyond actual duration.
        val minSourceSpanUs = minOf(speedMinSourceUs, initialSpanUs, maxSourceUs).coerceAtLeast(0L)

        val budgetMaxSourceSpanUs = maxSourceSpanUsForSpeed(
            speedNum = initialMap.speedNum,
            speedDen = initialMap.speedDen,
            maxTimelineDurationUs = remainingTimelineBudgetUs
        ).coerceAtLeast(initialSpanUs)
        val maxSourceSpanUs = minOf(maxSourceUs, budgetMaxSourceSpanUs).coerceAtLeast(minSourceSpanUs)

        val minAllowedInUs = maxOf(0L, initialOutUs - maxSourceSpanUs).coerceAtMost(initialInUs)
        val maxAllowedInUs = (initialOutUs - minSourceSpanUs).coerceIn(minAllowedInUs, maxSourceUs)

        val minAllowedOutUs = (initialInUs + minSourceSpanUs).coerceAtMost(maxSourceUs)
        val maxAllowedOutUs = minOf(maxSourceUs, initialInUs + maxSourceSpanUs).coerceAtLeast(minAllowedOutUs)

        return TimelineClipTrimBounds(
            isFreeze = false,
            maxSourceUs = maxSourceUs,
            minSourceSpanUs = minSourceSpanUs,
            maxSourceSpanUs = maxSourceSpanUs,
            minAllowedInUs = minAllowedInUs,
            maxAllowedInUs = maxAllowedInUs,
            minAllowedOutUs = minAllowedOutUs,
            maxAllowedOutUs = maxAllowedOutUs,
            minFreezeDurationMs = MIN_FREEZE_DURATION_MS,
            maxFreezeDurationMs = MAX_FREEZE_DURATION_MS
        )
    }

    /**
     * Evaluates a single pointer drag position into clamped clip trim state.
     */
    fun evaluateClipTrimDrag(
        initialMap: TimeMap,
        initialClipDurationMs: Long,
        bounds: TimelineClipTrimBounds,
        isLeftHandle: Boolean,
        effectiveTimelineDeltaUs: Long
    ): TimelineClipTrimStep {
        if (bounds.isFreeze) {
            val deltaMs = usToMs(effectiveTimelineDeltaUs)
            val desiredMs = if (isLeftHandle) {
                initialClipDurationMs - deltaMs
            } else {
                initialClipDurationMs + deltaMs
            }
            val clampedMs = desiredMs.coerceIn(bounds.minFreezeDurationMs, bounds.maxFreezeDurationMs)
            return TimelineClipTrimStep(
                inUs = initialMap.inUs,
                outUs = initialMap.inUs,
                freezeDurationMs = clampedMs,
                hitBoundary = desiredMs != clampedMs
            )
        }

        val sourceDeltaUs = timelineDeltaToSourceDeltaUs(
            timelineDeltaUs = effectiveTimelineDeltaUs,
            speedNum = initialMap.speedNum,
            speedDen = initialMap.speedDen
        )

        return if (isLeftHandle) {
            val desiredInUs = initialMap.inUs + sourceDeltaUs
            val clampedInUs = desiredInUs.coerceIn(bounds.minAllowedInUs, bounds.maxAllowedInUs)
            TimelineClipTrimStep(
                inUs = clampedInUs,
                outUs = initialMap.outUs,
                freezeDurationMs = initialClipDurationMs,
                hitBoundary = desiredInUs != clampedInUs
            )
        } else {
            val desiredOutUs = initialMap.outUs + sourceDeltaUs
            val clampedOutUs = desiredOutUs.coerceIn(bounds.minAllowedOutUs, bounds.maxAllowedOutUs)
            TimelineClipTrimStep(
                inUs = initialMap.inUs,
                outUs = clampedOutUs,
                freezeDurationMs = initialClipDurationMs,
                hitBoundary = desiredOutUs != clampedOutUs
            )
        }
    }

    /**
     * Clamps an edge-zone auto-scroll step so accumulated auto-scroll stops cleanly at the exact
     * trim boundary and never drifts the timeline or wakes preview once clamped.
     */
    fun clampAutoScrollStepUs(
        initialMap: TimeMap,
        initialClipDurationMs: Long,
        bounds: TimelineClipTrimBounds,
        isLeftHandle: Boolean,
        dragDeltaUs: Long,
        accumulatedAutoScrollUs: Long,
        candidateStepDeltaUs: Long
    ): Long {
        if (candidateStepDeltaUs == 0L) return 0L
        val currentEffectiveUs = dragDeltaUs + accumulatedAutoScrollUs
        val currentStep = evaluateClipTrimDrag(
            initialMap = initialMap,
            initialClipDurationMs = initialClipDurationMs,
            bounds = bounds,
            isLeftHandle = isLeftHandle,
            effectiveTimelineDeltaUs = currentEffectiveUs
        )
        val nextStep = evaluateClipTrimDrag(
            initialMap = initialMap,
            initialClipDurationMs = initialClipDurationMs,
            bounds = bounds,
            isLeftHandle = isLeftHandle,
            effectiveTimelineDeltaUs = currentEffectiveUs + candidateStepDeltaUs
        )

        if (bounds.isFreeze) {
            if (nextStep.freezeDurationMs == currentStep.freezeDurationMs) return 0L
            val actualDeltaMs = nextStep.freezeDurationMs - currentStep.freezeDurationMs
            val actualTimelineDeltaUs = if (isLeftHandle) -msToUs(actualDeltaMs) else msToUs(actualDeltaMs)
            return if (candidateStepDeltaUs > 0L) {
                actualTimelineDeltaUs.coerceIn(0L, candidateStepDeltaUs)
            } else {
                actualTimelineDeltaUs.coerceIn(candidateStepDeltaUs, 0L)
            }
        }

        val currentEdgeUs = if (isLeftHandle) currentStep.inUs else currentStep.outUs
        val nextEdgeUs = if (isLeftHandle) nextStep.inUs else nextStep.outUs
        if (nextEdgeUs == currentEdgeUs) return 0L

        val actualTimelineDeltaUs = sourceDeltaToTimelineDeltaUs(
            sourceDeltaUs = nextEdgeUs - currentEdgeUs,
            speedNum = initialMap.speedNum,
            speedDen = initialMap.speedDen
        )
        return if (candidateStepDeltaUs > 0L) {
            actualTimelineDeltaUs.coerceIn(0L, candidateStepDeltaUs)
        } else {
            actualTimelineDeltaUs.coerceIn(candidateStepDeltaUs, 0L)
        }
    }

    /**
     * Computes the virtual timeline playhead position during an active trim drag so the opposite
     * clip edge stays visually anchored while dragging either handle at any playback speed.
     */
    fun computeVirtualPlayheadUs(
        initialPlayheadUs: Long,
        initialMap: TimeMap,
        initialClipDurationMs: Long,
        currentInUs: Long,
        currentFreezeDurationMs: Long,
        isLeftHandle: Boolean,
        accumulatedAutoScrollUs: Long
    ): Long {
        if (!isLeftHandle) {
            return initialPlayheadUs + accumulatedAutoScrollUs
        }
        val leftTimelineShiftUs = if (initialMap.speedNum == 0) {
            msToUs(initialClipDurationMs - currentFreezeDurationMs)
        } else {
            sourceDeltaToTimelineDeltaUs(
                sourceDeltaUs = currentInUs - initialMap.inUs,
                speedNum = initialMap.speedNum,
                speedDen = initialMap.speedDen
            )
        }
        return initialPlayheadUs - leftTimelineShiftUs + accumulatedAutoScrollUs
    }
}
