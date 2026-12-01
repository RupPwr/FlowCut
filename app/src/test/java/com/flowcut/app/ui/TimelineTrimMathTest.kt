package com.flowcut.app.ui

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.ui.timeline.TimelineTrimMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineTrimMathTest {

    @Test
    fun `very short clip under 200ms never crashes or extends beyond actual duration`() {
        val shortMap = TimeMap(inUs = 0L, outUs = 120_000L, speedNum = 100, speedDen = 100)
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = shortMap,
            reportedNaturalUs = 120_000L,
            clipDurationMs = 120L
        )
        assertEquals(120_000L, bounds.maxSourceUs)
        assertEquals(120_000L, bounds.maxAllowedOutUs)
        assertEquals(0L, bounds.minAllowedInUs)

        // Drag right handle 2 seconds past the 120ms clip end
        val rightStep = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = shortMap,
            initialClipDurationMs = 120L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 2_000_000L
        )
        assertEquals(0L, rightStep.inUs)
        assertEquals(120_000L, rightStep.outUs)
        assertTrue(rightStep.hitBoundary)

        // Drag left handle 2 seconds before 0
        val leftStep = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = shortMap,
            initialClipDurationMs = 120L,
            bounds = bounds,
            isLeftHandle = true,
            effectiveTimelineDeltaUs = -2_000_000L
        )
        assertEquals(0L, leftStep.inUs)
        assertEquals(120_000L, leftStep.outUs)
        assertTrue(leftStep.hitBoundary)
    }

    @Test
    fun `slow motion clip maxSourceUs is never inflated by longer timeline durationMs`() {
        // 1.5s natural source clip at 0.5x has 3.0s timeline durationMs
        val slowMap = TimeMap(inUs = 0L, outUs = 1_500_000L, speedNum = 50, speedDen = 100)
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = slowMap,
            reportedNaturalUs = 1_500_000L,
            clipDurationMs = 3_000L
        )
        assertEquals(1_500_000L, bounds.maxSourceUs)
        assertEquals(1_500_000L, bounds.maxAllowedOutUs)

        // Trying to drag right handle further right must clamp strictly at 1.5s source
        val step = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = slowMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 1_000_000L
        )
        assertEquals(1_500_000L, step.outUs)
        assertTrue(step.hitBoundary)
    }

    @Test
    fun `speed-modified clip scales timeline drag delta accurately into source delta`() {
        // 2x speed clip: 1s timeline drag == 2s source delta
        val fastMap = TimeMap(inUs = 1_000_000L, outUs = 5_000_000L, speedNum = 200, speedDen = 100)
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = fastMap,
            reportedNaturalUs = 8_000_000L,
            clipDurationMs = 2_000L
        )
        // Drag right handle by +1s timeline -> +2s source -> outUs = 7s (within 8s max)
        val extendStep = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = fastMap,
            initialClipDurationMs = 2_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 1_000_000L
        )
        assertEquals(7_000_000L, extendStep.outUs)
        assertFalse(extendStep.hitBoundary)

        // Drag right handle by +5s timeline -> +10s source -> clamped strictly to 8s natural duration
        val pastEndStep = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = fastMap,
            initialClipDurationMs = 2_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 5_000_000L
        )
        assertEquals(8_000_000L, pastEndStep.outUs)
        assertTrue(pastEndStep.hitBoundary)
    }

    @Test
    fun `autoScrollStep returns zero once clamped at clip boundary and never overshoots`() {
        val map = TimeMap(inUs = 0L, outUs = 800_000L, speedNum = 100, speedDen = 100)
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = map,
            reportedNaturalUs = 1_000_000L,
            clipDurationMs = 800L
        )

        // Remaining room is 200ms; finger already dragged +150ms -> only 50ms room left
        val partialStep = TimelineTrimMath.clampAutoScrollStepUs(
            initialMap = map,
            initialClipDurationMs = 800L,
            bounds = bounds,
            isLeftHandle = false,
            dragDeltaUs = 150_000L,
            accumulatedAutoScrollUs = 0L,
            candidateStepDeltaUs = 100_000L
        )
        assertEquals(50_000L, partialStep)

        // Once accumulated hits the 200ms remaining slack, further positive auto-scroll must be 0L
        val clampedStep = TimelineTrimMath.clampAutoScrollStepUs(
            initialMap = map,
            initialClipDurationMs = 800L,
            bounds = bounds,
            isLeftHandle = false,
            dragDeltaUs = 150_000L,
            accumulatedAutoScrollUs = 50_000L,
            candidateStepDeltaUs = 100_000L
        )
        assertEquals(0L, clampedStep)
    }

    @Test
    fun `freeze clip preserves inUs == outUs and clamps timeline duration in 200ms to 30s`() {
        val freezeMap = TimeMap(inUs = 2_500_000L, outUs = 2_500_000L, speedNum = 0, speedDen = 100)
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = freezeMap,
            reportedNaturalUs = 5_000_000L,
            clipDurationMs = 3_000L
        )
        assertTrue(bounds.isFreeze)

        val extended = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = freezeMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 40_000_000L
        )
        assertEquals(2_500_000L, extended.inUs)
        assertEquals(2_500_000L, extended.outUs)
        assertEquals(30_000L, extended.freezeDurationMs)
        assertTrue(extended.hitBoundary)
    }

    @Test
    fun `computeVirtualPlayheadUs accounts for speed when dragging left handle`() {
        // 2x speed clip: trimming +1s of source shifts timeline by +0.5s
        val fastMap = TimeMap(inUs = 0L, outUs = 4_000_000L, speedNum = 200, speedDen = 100)
        val virtualPlayheadUs = TimelineTrimMath.computeVirtualPlayheadUs(
            initialPlayheadUs = 1_000_000L,
            initialMap = fastMap,
            initialClipDurationMs = 2_000L,
            currentInUs = 1_000_000L,
            currentFreezeDurationMs = 2_000L,
            isLeftHandle = true,
            accumulatedAutoScrollUs = 0L
        )
        assertEquals(500_000L, virtualPlayheadUs)
    }
}
