package com.flowcut.app.ui

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.ui.timeline.TimelineTrimMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private fun testOverlay(
        id: String,
        type: LayerType,
        startUs: Long,
        endUs: Long,
        laneIndex: Int = 0,
        zIndex: Int = 0,
        sourceInUs: Long = 0L,
        naturalDurationUs: Long = 0L,
        speed: Float = 1.0f
    ): OverlayItem = OverlayItem(
        id = id,
        type = type,
        laneIndex = laneIndex,
        startUs = startUs,
        endUs = endUs,
        zIndex = zIndex,
        sourceInUs = sourceInUs,
        naturalDurationUs = naturalDurationUs,
        speed = speed
    )

    @Test
    fun `overlay trim moves strictly from own edge and preserves opposite edge for all layer types`() {
        val allTypes = listOf(
            LayerType.TEXT,
            LayerType.STICKER,
            LayerType.FILTER,
            LayerType.EFFECT,
            LayerType.MOSAIC,
            LayerType.IMAGE,
            LayerType.VIDEO,
            LayerType.AUDIO
        )
        for (type in allTypes) {
            val item = testOverlay(
                id = "ovl_${type.name}",
                type = type,
                startUs = 4_000_000L,
                endUs = 8_000_000L,
                sourceInUs = if (type == LayerType.VIDEO || type == LayerType.AUDIO) 2_000_000L else 0L,
                naturalDurationUs = if (type == LayerType.VIDEO || type == LayerType.AUDIO) 10_000_000L else 0L
            )
            val bounds = TimelineTrimMath.resolveOverlayTrimBounds(
                items = listOf(item),
                itemId = item.id,
                totalProjectDurationUs = 20_000_000L
            )
            assertNotNull("Bounds must resolve for $type", bounds)
            bounds!!

            // Zero delta touch must never jump or snap anywhere (e.g. never jumps to playhead)
            val leftZero = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = true, effectiveTimelineDeltaUs = 0L)
            assertEquals(4_000_000L, leftZero.startUs)
            assertEquals(8_000_000L, leftZero.endUs)
            assertFalse(leftZero.hitBoundary)

            // Slow precision drag (+25ms on left handle) moves only left edge, keeps right edge invariant
            val leftPrecision = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = true, effectiveTimelineDeltaUs = 25_000L)
            assertEquals(4_025_000L, leftPrecision.startUs)
            assertEquals(8_000_000L, leftPrecision.endUs)
            assertFalse(leftPrecision.hitBoundary)

            // Fast drag (-1.5s on left handle) moves smoothly from 4.0s to 2.5s
            val leftFast = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = true, effectiveTimelineDeltaUs = -1_500_000L)
            assertEquals(2_500_000L, leftFast.startUs)
            assertEquals(8_000_000L, leftFast.endUs)
            assertFalse(leftFast.hitBoundary)

            // Right handle drag (+2.0s) moves only right edge, keeps left edge strictly at 4.0s
            val rightFast = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = false, effectiveTimelineDeltaUs = 2_000_000L)
            assertEquals(4_000_000L, rightFast.startUs)
            assertEquals(10_000_000L, rightFast.endUs)
            assertFalse(rightFast.hitBoundary)
        }
    }

    @Test
    fun `very short overlay clip under 200ms never jumps or crashes when trimming either handle`() {
        val shortOverlay = testOverlay(
            id = "short_text",
            type = LayerType.TEXT,
            startUs = 5_000_000L,
            endUs = 5_080_000L // 80ms (< 200ms)
        )
        val bounds = TimelineTrimMath.resolveOverlayTrimBounds(
            items = listOf(shortOverlay),
            itemId = shortOverlay.id,
            totalProjectDurationUs = 15_000_000L
        )!!

        assertEquals(80_000L, bounds.minDurationUs)
        assertEquals(5_000_000L, bounds.maxAllowedStartUs)
        assertEquals(5_080_000L, bounds.minAllowedEndUs)

        // Dragging left handle inward past right edge clamps at 5.0s without flipping or shifting right edge
        val leftInward = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = true, effectiveTimelineDeltaUs = 500_000L)
        assertEquals(5_000_000L, leftInward.startUs)
        assertEquals(5_080_000L, leftInward.endUs)
        assertTrue(leftInward.hitBoundary)

        // Dragging right handle outward extends smoothly from 5.08s
        val rightOutward = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = false, effectiveTimelineDeltaUs = 1_000_000L)
        assertEquals(5_000_000L, rightOutward.startUs)
        assertEquals(6_080_000L, rightOutward.endUs)
        assertFalse(rightOutward.hitBoundary)
    }

    @Test
    fun `speed-modified PIP and audio overlays enforce natural media start and end limits`() {
        // 2x speed audio: sourceIn = 2.0s (so max left-extend on timeline is 1.0s),
        // naturalDuration = 10.0s (remaining media = 8.0s -> max timeline span = 4.0s from initialStartUs)
        val audio = testOverlay(
            id = "aud_2x",
            type = LayerType.AUDIO,
            startUs = 3_000_000L,
            endUs = 5_000_000L,
            sourceInUs = 2_000_000L,
            naturalDurationUs = 10_000_000L,
            speed = 2.0f
        )
        val bounds = TimelineTrimMath.resolveOverlayTrimBounds(
            items = listOf(audio),
            itemId = audio.id,
            totalProjectDurationUs = 20_000_000L
        )!!

        // Left limit: 3.0s - (2.0s / 2.0) = 2.0s
        assertEquals(2_000_000L, bounds.minAllowedStartUs)
        // Right limit: 3.0s + ((10.0s - 2.0s) / 2.0) = 7.0s
        assertEquals(7_000_000L, bounds.maxAllowedEndUs)

        val pastMediaStart = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = true, effectiveTimelineDeltaUs = -2_000_000L)
        assertEquals(2_000_000L, pastMediaStart.startUs)
        assertEquals(5_000_000L, pastMediaStart.endUs)
        assertTrue(pastMediaStart.hitBoundary)
        assertTrue(pastMediaStart.hitMediaStartLimit)

        val pastMediaEnd = TimelineTrimMath.evaluateOverlayTrimDrag(bounds, isLeftHandle = false, effectiveTimelineDeltaUs = 5_000_000L)
        assertEquals(3_000_000L, pastMediaEnd.startUs)
        assertEquals(7_000_000L, pastMediaEnd.endUs)
        assertTrue(pastMediaEnd.hitBoundary)
        assertTrue(pastMediaEnd.hitMediaEndLimit)
    }

    @Test
    fun `overlay trim enforces same-lane and same-type neighbor non-overlap without blocking other lanes`() {
        val leftNeighbor = testOverlay(id = "pip_l", type = LayerType.VIDEO, laneIndex = 1, startUs = 0L, endUs = 2_000_000L)
        val targetPip = testOverlay(id = "pip_mid", type = LayerType.IMAGE, laneIndex = 1, startUs = 3_000_000L, endUs = 6_000_000L)
        val rightNeighbor = testOverlay(id = "pip_r", type = LayerType.IMAGE, laneIndex = 1, startUs = 7_500_000L, endUs = 9_000_000L)
        val otherLanePip = testOverlay(id = "pip_other", type = LayerType.VIDEO, laneIndex = 0, startUs = 2_500_000L, endUs = 6_500_000L)

        val pipBounds = TimelineTrimMath.resolveOverlayTrimBounds(
            items = listOf(leftNeighbor, targetPip, rightNeighbor, otherLanePip),
            itemId = targetPip.id,
            totalProjectDurationUs = 15_000_000L
        )!!
        assertEquals(2_000_000L, pipBounds.minAllowedStartUs)
        assertEquals(7_500_000L, pipBounds.maxAllowedEndUs)

        // Same-type FILTER items cannot overlap each other, while EFFECT does not block FILTER
        val fLeft = testOverlay(id = "f1", type = LayerType.FILTER, startUs = 0L, endUs = 1_500_000L)
        val fMid = testOverlay(id = "f2", type = LayerType.FILTER, startUs = 2_000_000L, endUs = 4_000_000L)
        val effectSpan = testOverlay(id = "e1", type = LayerType.EFFECT, startUs = 1_000_000L, endUs = 5_000_000L)
        val filterBounds = TimelineTrimMath.resolveOverlayTrimBounds(
            items = listOf(fLeft, fMid, effectSpan),
            itemId = fMid.id,
            totalProjectDurationUs = 10_000_000L
        )!!
        assertEquals(1_500_000L, filterBounds.minAllowedStartUs)
        assertEquals(10_000_000L, filterBounds.maxAllowedEndUs)
    }

    @Test
    fun `clampOverlayAutoScrollStepUs stops cleanly at exact boundary with zero drift`() {
        val text = testOverlay(id = "t1", type = LayerType.TEXT, startUs = 2_000_000L, endUs = 9_500_000L)
        val bounds = TimelineTrimMath.resolveOverlayTrimBounds(
            items = listOf(text),
            itemId = text.id,
            totalProjectDurationUs = 10_000_000L
        )!!

        // 500ms left before project end; finger dragged +350ms -> 150ms auto-scroll remaining
        val step1 = TimelineTrimMath.clampOverlayAutoScrollStepUs(
            bounds = bounds,
            isLeftHandle = false,
            dragDeltaUs = 350_000L,
            accumulatedAutoScrollUs = 0L,
            candidateStepDeltaUs = 200_000L
        )
        assertEquals(150_000L, step1)

        // At exact boundary (350ms + 150ms = 500ms), further outward auto-scroll must be 0L
        val step2 = TimelineTrimMath.clampOverlayAutoScrollStepUs(
            bounds = bounds,
            isLeftHandle = false,
            dragDeltaUs = 350_000L,
            accumulatedAutoScrollUs = 150_000L,
            candidateStepDeltaUs = 200_000L
        )
        assertEquals(0L, step2)
    }

    @Test
    fun `computeEdgeAutoScrollSpeedFactor guards inward drags starting inside edge zone`() {
        val canvasW = 1000f
        val edgeZone = 100f
        val slop = 12f

        // Handle started near right edge (x = 940), user trims INWARD to x = 920 -> MUST NOT auto-scroll!
        val inwardFromRight = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
            fingerX = 920f,
            startTouchX = 940f,
            canvasWidth = canvasW,
            edgeZonePx = edgeZone,
            dragSlopPx = slop
        )
        assertEquals(0f, inwardFromRight, 0.0001f)

        // Same handle dragged OUTWARD past startTouchX + slop (x = 970) -> smooth positive auto-scroll
        val outwardFromRight = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
            fingerX = 970f,
            startTouchX = 940f,
            canvasWidth = canvasW,
            edgeZonePx = edgeZone,
            dragSlopPx = slop
        )
        assertTrue(outwardFromRight > 0f && outwardFromRight <= 1f)

        // Handle started near left edge (x = 50), user trims INWARD to x = 70 -> MUST NOT auto-scroll!
        val inwardFromLeft = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
            fingerX = 70f,
            startTouchX = 50f,
            canvasWidth = canvasW,
            edgeZonePx = edgeZone,
            dragSlopPx = slop
        )
        assertEquals(0f, inwardFromLeft, 0.0001f)

        // Center of viewport -> 0
        val center = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
            fingerX = 500f,
            startTouchX = 500f,
            canvasWidth = canvasW,
            edgeZonePx = edgeZone,
            dragSlopPx = slop
        )
        assertEquals(0f, center, 0.0001f)
    }

    @Test
    fun `computeSlopCompensatedOriginX removes initial drag slop jump cleanly`() {
        val originRight = TimelineTrimMath.computeSlopCompensatedOriginX(
            startTouchX = 200f,
            currentFingerX = 213f,
            dragSlopPx = 12f
        )
        assertEquals(212f, originRight, 0.001f)
        // Immediate delta after crossing slop is 1px instead of a sudden 13px pop!
        assertEquals(1f, 213f - originRight, 0.001f)

        val originLeft = TimelineTrimMath.computeSlopCompensatedOriginX(
            startTouchX = 200f,
            currentFingerX = 186f,
            dragSlopPx = 12f
        )
        assertEquals(188f, originLeft, 0.001f)
        assertEquals(-2f, 186f - originLeft, 0.001f)
    }

    @Test
    fun `still photo and solid color clips extend freely past 3s and 30s up to remaining project budget`() {
        val stillMap = TimeMap(inUs = 0L, outUs = 0L, speedNum = 0, speedDen = 100)
        // Even if underlying mp4 is 3s (3_000_000L), still clip must NOT be locked at 3s or 30s
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = stillMap,
            reportedNaturalUs = 3_000_000L,
            clipDurationMs = 3_000L,
            otherClipsDurationUs = 60_000_000L, // 1 min used by other clips -> 14 min remaining
            maxProjectTimelineUs = TimelineTrimMath.MAX_PROJECT_TIMELINE_US,
            isStill = true
        )
        assertTrue(bounds.isFreeze)
        assertEquals(200L, bounds.minFreezeDurationMs)
        assertEquals(14L * 60L * 1_000L, bounds.maxFreezeDurationMs)

        // Dragging right handle outward by +7s extends duration smoothly from 3s to 10s
        val extendedTo10s = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 7_000_000L
        )
        assertEquals(0L, extendedTo10s.inUs)
        assertEquals(0L, extendedTo10s.outUs)
        assertEquals(10_000L, extendedTo10s.freezeDurationMs)
        assertFalse(extendedTo10s.hitBoundary)

        // Dragging right handle outward by +42s extends past 30s freeze ceiling to 45s
        val extendedTo45s = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 42_000_000L
        )
        assertEquals(45_000L, extendedTo45s.freezeDurationMs)
        assertFalse(extendedTo45s.hitBoundary)

        // Dragging right handle past remaining 14-min project budget clamps cleanly at 14 min
        val clampedAtProjectCap = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = 20L * 60L * 1_000_000L
        )
        assertEquals(14L * 60L * 1_000L, clampedAtProjectCap.freezeDurationMs)
        assertTrue(clampedAtProjectCap.hitBoundary)

        // Dragging right handle inward past 200ms clamps cleanly at 200ms
        val trimmedToMin = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            effectiveTimelineDeltaUs = -5_000_000L
        )
        assertEquals(200L, trimmedToMin.freezeDurationMs)
        assertTrue(trimmedToMin.hitBoundary)
    }

    @Test
    fun `still clip left handle trims shorter and extends longer while keeping opposite edge anchored`() {
        val stillMap = TimeMap(inUs = 0L, outUs = 0L, speedNum = 0, speedDen = 100)
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = stillMap,
            reportedNaturalUs = 3_000_000L,
            clipDurationMs = 3_000L,
            isStill = true
        )

        // Dragging left handle right by +1.2s shortens clip from 3.0s to 1.8s
        val leftTrimmed = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = true,
            effectiveTimelineDeltaUs = 1_200_000L
        )
        assertEquals(1_800L, leftTrimmed.freezeDurationMs)
        assertEquals(0L, leftTrimmed.inUs)
        assertEquals(0L, leftTrimmed.outUs)
        assertFalse(leftTrimmed.hitBoundary)

        // Virtual playhead shifts by -(initial - current) = -1.2s so right edge stays visually anchored
        val anchoredPlayheadTrim = TimelineTrimMath.computeVirtualPlayheadUs(
            initialPlayheadUs = 5_000_000L,
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            currentInUs = leftTrimmed.inUs,
            currentFreezeDurationMs = leftTrimmed.freezeDurationMs,
            isLeftHandle = true,
            accumulatedAutoScrollUs = 0L,
            isStill = true
        )
        assertEquals(3_800_000L, anchoredPlayheadTrim)

        // Dragging left handle left by -4.0s extends still clip from 3.0s to 7.0s
        val leftExtended = TimelineTrimMath.evaluateClipTrimDrag(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = true,
            effectiveTimelineDeltaUs = -4_000_000L
        )
        assertEquals(7_000L, leftExtended.freezeDurationMs)
        assertFalse(leftExtended.hitBoundary)

        // Virtual playhead shifts by +4.0s so right edge remains strictly anchored
        val anchoredPlayheadExtend = TimelineTrimMath.computeVirtualPlayheadUs(
            initialPlayheadUs = 5_000_000L,
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            currentInUs = leftExtended.inUs,
            currentFreezeDurationMs = leftExtended.freezeDurationMs,
            isLeftHandle = true,
            accumulatedAutoScrollUs = 0L,
            isStill = true
        )
        assertEquals(9_000_000L, anchoredPlayheadExtend)
    }

    @Test
    fun `still clip edge auto-scroll extends past 3s and 30s and stops cleanly at project cap`() {
        val stillMap = TimeMap(inUs = 0L, outUs = 0L, speedNum = 0, speedDen = 100)
        // Project cap = 40s, clip currently 3s -> 37s remaining room
        val bounds = TimelineTrimMath.resolveClipTrimBounds(
            initialMap = stillMap,
            reportedNaturalUs = 3_000_000L,
            clipDurationMs = 3_000L,
            otherClipsDurationUs = 0L,
            maxProjectTimelineUs = 40_000_000L,
            isStill = true
        )

        // Already dragged +35s (38s total, past 30s!) -> 2s remaining before 40s cap
        val stepPast30s = TimelineTrimMath.clampAutoScrollStepUs(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            dragDeltaUs = 35_000_000L,
            accumulatedAutoScrollUs = 0L,
            candidateStepDeltaUs = 1_500_000L
        )
        assertEquals(1_500_000L, stepPast30s)

        // Next 1.5s step only has 500ms room left -> clamps cleanly to 500ms
        val stepAtCap = TimelineTrimMath.clampAutoScrollStepUs(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            dragDeltaUs = 35_000_000L,
            accumulatedAutoScrollUs = 1_500_000L,
            candidateStepDeltaUs = 1_500_000L
        )
        assertEquals(500_000L, stepAtCap)

        // Once at 40s cap, further outward auto-scroll returns 0L
        val stepPastCap = TimelineTrimMath.clampAutoScrollStepUs(
            initialMap = stillMap,
            initialClipDurationMs = 3_000L,
            bounds = bounds,
            isLeftHandle = false,
            dragDeltaUs = 35_000_000L,
            accumulatedAutoScrollUs = 2_000_000L,
            candidateStepDeltaUs = 1_500_000L
        )
        assertEquals(0L, stepPastCap)
    }

    @Test
    fun `computeEdgeAutoScrollSpeedFactor progressively accelerates toward left and right edges`() {
        val canvasW = 1000f
        val edgeZone = 200f
        val margin = 20f
        val slop = 12f
        val startCenter = 500f

        // Right edge: finger moves progressively closer to right screen edge (800 -> 845 -> 890 -> 935 -> 980)
        val r0 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(800f, startCenter, canvasW, edgeZone, slop, margin)
        val r1 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(845f, startCenter, canvasW, edgeZone, slop, margin)
        val r2 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(890f, startCenter, canvasW, edgeZone, slop, margin)
        val r3 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(935f, startCenter, canvasW, edgeZone, slop, margin)
        val r4 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(980f, startCenter, canvasW, edgeZone, slop, margin)

        assertEquals(0f, r0, 0.0001f)
        assertTrue("Speed must increase monotonically: r1=$r1 r2=$r2 r3=$r3 r4=$r4", r1 > 0f && r2 > r1 && r3 > r2 && r4 > r3)
        // True progressive (convex) acceleration: increment near edge must exceed increment near entry
        assertTrue("Acceleration must steepen closer to edge", (r4 - r3) > (r2 - r1))
        // Saturation margin allows hitting full speed cleanly right next to the edge
        assertEquals(1.0f, r4, 0.0001f)

        // Left edge must be perfectly symmetric (negated)
        val l1 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(155f, startCenter, canvasW, edgeZone, slop, margin)
        val l2 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(110f, startCenter, canvasW, edgeZone, slop, margin)
        val l3 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(65f, startCenter, canvasW, edgeZone, slop, margin)
        val l4 = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(20f, startCenter, canvasW, edgeZone, slop, margin)

        assertEquals(-r1, l1, 0.0001f)
        assertEquals(-r2, l2, 0.0001f)
        assertEquals(-r3, l3, 0.0001f)
        assertEquals(-1.0f, l4, 0.0001f)

        // Narrow screen clamps effective edge zone so left & right zones never overlap
        val narrowEffective = TimelineTrimMath.computeEffectiveEdgeZonePx(canvasWidth = 300f, baseEdgeZonePx = 200f)
        assertEquals(84f, narrowEffective, 0.001f)
    }

    @Test
    fun `smoothEdgeScrollVelocity ramps smoothly and stops instantaneously on exit or reversal`() {
        val target = 600f
        val v1 = TimelineTrimMath.smoothEdgeScrollVelocity(0f, target, 0.016f)
        val v2 = TimelineTrimMath.smoothEdgeScrollVelocity(v1, target, 0.016f)
        val v3 = TimelineTrimMath.smoothEdgeScrollVelocity(v2, target, 0.016f)

        // Smooth gradual ramp up toward target without overshoot
        assertTrue(v1 > 0f && v1 < target)
        assertTrue(v2 > v1 && v2 < target)
        assertTrue(v3 > v2 && v3 < target)

        // Instant stop when finger exits edge zone (target == 0f)
        assertEquals(0f, TimelineTrimMath.smoothEdgeScrollVelocity(v3, 0f, 0.016f), 0.0001f)

        // Instant zeroing on sudden direction reversal
        assertEquals(0f, TimelineTrimMath.smoothEdgeScrollVelocity(v3, -300f, 0.016f), 0.0001f)
    }
}
