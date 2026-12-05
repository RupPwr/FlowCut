package com.flowcut.app.ui.timeline

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.trackGroup
import kotlin.math.abs
import kotlin.math.exp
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
 * Immutable, precomputed trim bounds for an overlay layer item (Pin/Text/Sticker/Filter/Effect/
 * Mosaic, PIP Video/Image, or Music/Audio) captured once at pointer-down so every drag frame is
 * O(1), allocation-free, and strictly preserves the opposite edge without drifting.
 */
data class TimelineOverlayTrimBounds(
    val initialStartUs: Long,
    val initialEndUs: Long,
    val initialSourceInUs: Long,
    val speed: Double,
    val minDurationUs: Long,
    val minAllowedStartUs: Long,
    val maxAllowedStartUs: Long,
    val minAllowedEndUs: Long,
    val maxAllowedEndUs: Long,
    val minMediaStartUs: Long,
    val maxMediaEndUs: Long,
    val maxProjectEndUs: Long,
    val hasNaturalDurationLimit: Boolean
)

data class TimelineOverlayTrimStep(
    val startUs: Long,
    val endUs: Long,
    val hitBoundary: Boolean,
    val hitMediaStartLimit: Boolean = false,
    val hitMediaEndLimit: Boolean = false,
    val hitProjectEndLimit: Boolean = false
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
        maxProjectTimelineUs: Long = MAX_PROJECT_TIMELINE_US,
        isStill: Boolean = false
    ): TimelineClipTrimBounds {
        val safeInitialDurMs = clipDurationMs.coerceAtLeast(0L)
        val remainingTimelineBudgetUs = (maxProjectTimelineUs - otherClipsDurationUs.coerceAtLeast(0L))
            .coerceAtLeast(msToUs(safeInitialDurMs))

        if (initialMap.speedNum == 0 || isStill) {
            val minFreezeMs = minOf(MIN_FREEZE_DURATION_MS, safeInitialDurMs).coerceAtLeast(1L)
            val maxBudgetMs = usToMs(remainingTimelineBudgetUs).coerceAtLeast(safeInitialDurMs)
            val maxFreezeMs = if (isStill) {
                maxBudgetMs
            } else {
                minOf(MAX_FREEZE_DURATION_MS, maxBudgetMs).coerceAtLeast(safeInitialDurMs)
            }
            val anchorInUs = if (isStill) 0L else initialMap.inUs.coerceAtLeast(0L)
            return TimelineClipTrimBounds(
                isFreeze = true,
                maxSourceUs = anchorInUs,
                minSourceSpanUs = 0L,
                maxSourceSpanUs = 0L,
                minAllowedInUs = anchorInUs,
                maxAllowedInUs = anchorInUs,
                minAllowedOutUs = anchorInUs,
                maxAllowedOutUs = anchorInUs,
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
                inUs = bounds.minAllowedInUs,
                outUs = bounds.minAllowedInUs,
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
     * Computes the virtual timeline playhead position during an active main-clip trim drag so the
     * opposite clip edge stays visually anchored while dragging either handle at any playback speed.
     */
    fun computeVirtualPlayheadUs(
        initialPlayheadUs: Long,
        initialMap: TimeMap,
        initialClipDurationMs: Long,
        currentInUs: Long,
        currentFreezeDurationMs: Long,
        isLeftHandle: Boolean,
        accumulatedAutoScrollUs: Long,
        isStill: Boolean = false
    ): Long {
        if (!isLeftHandle) {
            return initialPlayheadUs + accumulatedAutoScrollUs
        }
        val leftTimelineShiftUs = if (initialMap.speedNum == 0 || isStill) {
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

    /**
     * Resolves immutable, per-handle trim bounds for any overlay layer item (Pin, Text, Sticker,
     * Filter, Effect, Mosaic, PIP Video/Image, or Music/Audio) from its pre-drag snapshot.
     *
     * Guarantees:
     * - Opposite edge is never shifted or inflated when trimming either handle.
     * - Very short clips (< 200ms) preserve their current span as the floor without jumping.
     * - Same-row/same-type neighbor non-overlap, natural media limits (with speed), and project
     *   boundaries are enforced deterministically.
     */
    fun resolveOverlayTrimBounds(
        items: List<OverlayItem>,
        itemId: String,
        totalProjectDurationUs: Long
    ): TimelineOverlayTrimBounds? {
        val target = items.firstOrNull { it.id == itemId } ?: return null
        val initialStartUs = target.startUs.coerceAtLeast(0L)
        val initialEndUs = maxOf(initialStartUs, target.endUs)
        val initialDurUs = (initialEndUs - initialStartUs).coerceAtLeast(0L)
        val minDurationUs = minOf(OverlayItem.MIN_DURATION_US, initialDurUs).coerceAtLeast(1L)

        val speedVal = if (target.speed > 0f && target.speed.isFinite()) target.speed.toDouble() else 1.0
        val hasNaturalLimit = target.naturalDurationUs > 0L

        val minMediaStartUs = if (hasNaturalLimit) {
            val leadUs = (target.sourceInUs.coerceAtLeast(0L).toDouble() / speedVal).roundToLong()
            (initialStartUs - leadUs).coerceAtMost(initialStartUs)
        } else {
            0L
        }

        val maxMediaEndUs = if (hasNaturalLimit) {
            val remainingMediaUs = (target.naturalDurationUs - target.sourceInUs).coerceAtLeast(0L)
            val maxTimelineSpanUs = (remainingMediaUs.toDouble() / speedVal).roundToLong()
            maxOf(initialEndUs, initialStartUs + maxTimelineSpanUs)
        } else {
            Long.MAX_VALUE
        }

        val maxProjectEndUs = maxOf(
            totalProjectDurationUs.coerceAtLeast(OverlayItem.MIN_DURATION_US),
            initialEndUs
        )

        var prevNeighborEndUs = 0L
        var nextNeighborStartUs = maxProjectEndUs
        val group = target.trackGroup()
        val targetLane = target.laneIndex.coerceIn(0, 3)

        if (target.type == LayerType.FILTER || target.type == LayerType.EFFECT) {
            for (i in items.indices) {
                val other = items[i]
                if (other.id == itemId || other.type != target.type) continue
                if (other.endUs <= initialStartUs && other.endUs > prevNeighborEndUs) {
                    prevNeighborEndUs = other.endUs
                }
                if (other.startUs >= initialEndUs && other.startUs < nextNeighborStartUs) {
                    nextNeighborStartUs = other.startUs
                }
            }
        } else if (group != null) {
            for (i in items.indices) {
                val other = items[i]
                if (other.id == itemId || other.trackGroup() != group) continue
                if (other.laneIndex.coerceIn(0, 3) != targetLane) continue
                if (other.endUs <= initialStartUs && other.endUs > prevNeighborEndUs) {
                    prevNeighborEndUs = other.endUs
                }
                if (other.startUs >= initialEndUs && other.startUs < nextNeighborStartUs) {
                    nextNeighborStartUs = other.startUs
                }
            }
        }

        val minAllowedStartUs = maxOf(0L, prevNeighborEndUs, minMediaStartUs).coerceAtMost(initialStartUs)
        val maxAllowedStartUs = (initialEndUs - minDurationUs).coerceIn(minAllowedStartUs, initialEndUs)

        val minAllowedEndUs = (initialStartUs + minDurationUs).coerceAtMost(initialEndUs).coerceAtLeast(initialStartUs)
        val maxAllowedEndUs = minOf(nextNeighborStartUs, maxProjectEndUs, maxMediaEndUs)
            .coerceAtLeast(maxOf(minAllowedEndUs, initialEndUs))

        return TimelineOverlayTrimBounds(
            initialStartUs = initialStartUs,
            initialEndUs = initialEndUs,
            initialSourceInUs = target.sourceInUs.coerceAtLeast(0L),
            speed = speedVal,
            minDurationUs = minDurationUs,
            minAllowedStartUs = minAllowedStartUs,
            maxAllowedStartUs = maxAllowedStartUs,
            minAllowedEndUs = minAllowedEndUs,
            maxAllowedEndUs = maxAllowedEndUs,
            minMediaStartUs = minMediaStartUs,
            maxMediaEndUs = maxMediaEndUs,
            maxProjectEndUs = maxProjectEndUs,
            hasNaturalDurationLimit = hasNaturalLimit
        )
    }

    /**
     * Evaluates a single pointer drag delta into exact, clamped overlay start/end timestamps.
     * Strictly moves ONLY the dragged handle from its own initial position while keeping the
     * opposite edge invariant and completely independent of the Playhead.
     */
    fun evaluateOverlayTrimDrag(
        bounds: TimelineOverlayTrimBounds,
        isLeftHandle: Boolean,
        effectiveTimelineDeltaUs: Long
    ): TimelineOverlayTrimStep {
        return if (isLeftHandle) {
            val desiredStartUs = bounds.initialStartUs + effectiveTimelineDeltaUs
            val clampedStartUs = desiredStartUs.coerceIn(bounds.minAllowedStartUs, bounds.maxAllowedStartUs)
            TimelineOverlayTrimStep(
                startUs = clampedStartUs,
                endUs = bounds.initialEndUs,
                hitBoundary = desiredStartUs != clampedStartUs,
                hitMediaStartLimit = bounds.hasNaturalDurationLimit && desiredStartUs < bounds.minMediaStartUs
            )
        } else {
            val desiredEndUs = bounds.initialEndUs + effectiveTimelineDeltaUs
            val clampedEndUs = desiredEndUs.coerceIn(bounds.minAllowedEndUs, bounds.maxAllowedEndUs)
            TimelineOverlayTrimStep(
                startUs = bounds.initialStartUs,
                endUs = clampedEndUs,
                hitBoundary = desiredEndUs != clampedEndUs,
                hitMediaEndLimit = bounds.hasNaturalDurationLimit && desiredEndUs > bounds.maxMediaEndUs,
                hitProjectEndLimit = !bounds.hasNaturalDurationLimit && desiredEndUs > bounds.maxProjectEndUs
            )
        }
    }

    /**
     * Clamps an overlay edge-zone auto-scroll step so viewport panning stops cleanly the instant
     * the trimmed handle reaches its exact min/max boundary (zero drift or jitter).
     */
    fun clampOverlayAutoScrollStepUs(
        bounds: TimelineOverlayTrimBounds,
        isLeftHandle: Boolean,
        dragDeltaUs: Long,
        accumulatedAutoScrollUs: Long,
        candidateStepDeltaUs: Long
    ): Long {
        if (candidateStepDeltaUs == 0L) return 0L
        val currentEffectiveUs = dragDeltaUs + accumulatedAutoScrollUs
        val currentStep = evaluateOverlayTrimDrag(bounds, isLeftHandle, currentEffectiveUs)
        val nextStep = evaluateOverlayTrimDrag(bounds, isLeftHandle, currentEffectiveUs + candidateStepDeltaUs)
        val actualStepUs = if (isLeftHandle) {
            nextStep.startUs - currentStep.startUs
        } else {
            nextStep.endUs - currentStep.endUs
        }
        if (actualStepUs == 0L) return 0L
        return if (candidateStepDeltaUs > 0L) {
            actualStepUs.coerceIn(0L, candidateStepDeltaUs)
        } else {
            actualStepUs.coerceIn(candidateStepDeltaUs, 0L)
        }
    }

    /**
     * Computes a responsive edge detection zone width clamped cleanly for narrow/landscape viewports
     * so left and right edge zones never overlap.
     */
    fun computeEffectiveEdgeZonePx(
        canvasWidth: Float,
        baseEdgeZonePx: Float
    ): Float {
        if (canvasWidth <= 0f || baseEdgeZonePx <= 0f) return 0f
        return baseEdgeZonePx.coerceAtMost(canvasWidth * 0.28f)
    }

    /**
     * Computes a smooth, progressively accelerating directional edge-zone auto-scroll speed factor
     * in [-1f, 1f]. Speed starts gently as the handle enters the edge zone and ramps progressively
     * faster the closer the handle approaches the screen edge, reaching full speed cleanly within
     * [edgeSaturationMarginPx] so Android gesture-navigation edges never block top speed.
     * Prevents false auto-scrolling when a handle originally starts near a screen edge and the
     * user drags inward toward the center of the viewport.
     */
    fun computeEdgeAutoScrollSpeedFactor(
        fingerX: Float,
        startTouchX: Float,
        canvasWidth: Float,
        edgeZonePx: Float,
        dragSlopPx: Float,
        edgeSaturationMarginPx: Float = 0f
    ): Float {
        val effectiveZone = computeEffectiveEdgeZonePx(canvasWidth, edgeZonePx)
        if (effectiveZone <= 0f) return 0f
        val safeMargin = edgeSaturationMarginPx.coerceIn(0f, effectiveZone * 0.35f)
        val effectiveSpan = (effectiveZone - safeMargin).coerceAtLeast(1f)

        if (fingerX < effectiveZone) {
            val startedInLeftEdge = startTouchX < effectiveZone
            if (startedInLeftEdge && fingerX > startTouchX - dragSlopPx) return 0f
            val norm = ((effectiveZone - fingerX) / effectiveSpan).coerceIn(0f, 1f)
            return -(0.12f * norm + 0.28f * norm * norm + 0.60f * norm * norm * norm)
        }
        val rightEdgeStart = canvasWidth - effectiveZone
        if (fingerX > rightEdgeStart) {
            val startedInRightEdge = startTouchX > rightEdgeStart
            if (startedInRightEdge && fingerX < startTouchX + dragSlopPx) return 0f
            val norm = ((fingerX - rightEdgeStart) / effectiveSpan).coerceIn(0f, 1f)
            return 0.12f * norm + 0.28f * norm * norm + 0.60f * norm * norm * norm
        }
        return 0f
    }

    /**
     * Frame-rate-independent exponential velocity smoothing for edge auto-scroll.
     * Smooths acceleration into the edge zone to prevent sudden jolts while stopping
     * instantaneously when the finger exits the edge zone or reverses direction.
     */
    fun smoothEdgeScrollVelocity(
        currentSpeedPxPerSec: Float,
        targetSpeedPxPerSec: Float,
        dtSec: Float
    ): Float {
        if (targetSpeedPxPerSec == 0f || currentSpeedPxPerSec * targetSpeedPxPerSec < 0f) {
            return 0f
        }
        if (dtSec <= 0f) return currentSpeedPxPerSec
        val accelerating = abs(targetSpeedPxPerSec) > abs(currentSpeedPxPerSec)
        val tauSec = if (accelerating) 0.085f else 0.045f
        val clampedDt = dtSec.coerceIn(0.001f, 0.050f)
        val alpha = (1.0 - exp((-clampedDt / tauSec).toDouble())).toFloat().coerceIn(0f, 1f)
        return currentSpeedPxPerSec + (targetSpeedPxPerSec - currentSpeedPxPerSec) * alpha
    }

    /**
     * Removes the initial drag-slop jump so precision trimming ramps smoothly from 0px
     * right after passing [dragSlopPx], while preserving exact 1:1 tracking at any drag speed.
     */
    fun computeSlopCompensatedOriginX(
        startTouchX: Float,
        currentFingerX: Float,
        dragSlopPx: Float
    ): Float {
        val dx = currentFingerX - startTouchX
        if (abs(dx) <= dragSlopPx) return currentFingerX
        return if (dx > 0f) startTouchX + dragSlopPx else startTouchX - dragSlopPx
    }
}
