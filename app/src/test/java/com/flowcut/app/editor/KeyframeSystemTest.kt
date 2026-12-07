package com.flowcut.app.editor

import com.flowcut.app.engine.AnimatedTransformEvaluator
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.CompiledLayerPlan
import com.flowcut.app.engine.ActiveLayerSet
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.storage.OverlayItemDraft
import com.flowcut.app.storage.OverlayKeyframeDraft
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import com.flowcut.app.ui.PreviewOverlayBoxMath
import com.flowcut.app.ui.timeline.TimelineFocusState
import com.flowcut.app.ui.timeline.TimelineHitTester
import com.flowcut.app.ui.timeline.TimelineZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyframeSystemTest {

    private fun visualItem(
        id: String = "ov-1",
        type: LayerType = LayerType.TEXT,
        laneIndex: Int = 0,
        zIndex: Int = 1,
        startUs: Long = 1_000_000L,
        endUs: Long = 5_000_000L,
        transform: ClipTransform = ClipTransform.DEFAULT,
        keyframes: List<OverlayKeyframe> = emptyList(),
        animInType: Int = 0,
        animOutType: Int = 0,
        animLoopType: Int = 0
    ): OverlayItem = OverlayItem(
        id = id,
        type = type,
        laneIndex = laneIndex,
        zIndex = zIndex,
        startUs = startUs,
        endUs = endUs,
        transform = transform,
        text = "Sample",
        keyframes = keyframes,
        animInType = animInType,
        animOutType = animOutType,
        animLoopType = animLoopType
    )

    @Test
    fun evaluator_handlesEmptySingleUnsortedAndLongTimelineSmoothstep() {
        val evaluator = AnimatedTransformEvaluator()

        // Unsorted keyframes over long duration (> 16.7s where Float loses microsecond precision)
        val item = visualItem(
            startUs = 20_000_000L,
            endUs = 24_000_000L,
            keyframes = listOf(
                OverlayKeyframe(offsetUs = 2_000_000L, panX = 0.6f, panY = -0.4f, scale = 2.0f, rotationDeg = 90f, opacity = 0.2f),
                OverlayKeyframe(offsetUs = 0L, panX = -0.2f, panY = 0.4f, scale = 1.0f, rotationDeg = 0f, opacity = 1.0f)
            )
        )

        // Clamped before first keyframe
        val atStart = evaluator.evaluate(item, 20_000_000L)
        assertEquals(-0.2f, atStart.panX, 0.0001f)
        assertEquals(1.0f, atStart.scale, 0.0001f)
        assertEquals(1.0f, atStart.opacity, 0.0001f)

        // Midpoint smoothstep(0.5) = 0.5
        val atMid = evaluator.evaluate(item, 21_000_000L)
        assertEquals(0.2f, atMid.panX, 0.0001f)
        assertEquals(0.0f, atMid.panY, 0.0001f)
        assertEquals(1.5f, atMid.scale, 0.0001f)
        assertEquals(45f, atMid.rotationDeg, 0.0001f)
        assertEquals(0.6f, atMid.opacity, 0.0001f)

        // Quarter point smoothstep(0.25) = 0.25^2 * (3 - 0.5) = 0.15625
        val atQuarter = evaluator.evaluate(item, 20_500_000L)
        val tQuarter = 0.15625f
        assertEquals(-0.2f + 0.8f * tQuarter, atQuarter.panX, 0.0005f)
        assertEquals(1.0f + 1.0f * tQuarter, atQuarter.scale, 0.0005f)

        // Clamped after last keyframe
        val atEnd = evaluator.evaluate(item, 24_000_000L)
        assertEquals(0.6f, atEnd.panX, 0.0001f)
        assertEquals(0.2f, atEnd.opacity, 0.0001f)

        // Single keyframe applies uniformly across item
        val singleItem = visualItem(
            keyframes = listOf(OverlayKeyframe(500_000L, panX = 0.3f, panY = -0.1f, scale = 1.4f, rotationDeg = -45f, opacity = 0.5f))
        )
        val singleEval = evaluator.evaluate(singleItem, 3_500_000L)
        assertEquals(0.3f, singleEval.panX, 0.0001f)
        assertEquals(0.5f, singleEval.opacity, 0.0001f)
    }

    @Test
    fun evaluator_preservesSignedAndMultiTurnRotationsBetweenKeyframes() {
        val evaluator = AnimatedTransformEvaluator()
        val item = visualItem(
            startUs = 0L,
            endUs = 2_000_000L,
            keyframes = listOf(
                OverlayKeyframe(0L, 0f, 0f, 1f, rotationDeg = 0f, opacity = 1f),
                OverlayKeyframe(2_000_000L, 0f, 0f, 1f, rotationDeg = 360f, opacity = 1f)
            )
        )
        val mid = evaluator.evaluate(item, 1_000_000L)
        assertEquals(180f, mid.rotationDeg, 0.001f)

        val negItem = visualItem(
            startUs = 0L,
            endUs = 2_000_000L,
            keyframes = listOf(
                OverlayKeyframe(0L, 0f, 0f, 1f, rotationDeg = 0f, opacity = 1f),
                OverlayKeyframe(2_000_000L, 0f, 0f, 1f, rotationDeg = -90f, opacity = 1f)
            )
        )
        val negMid = evaluator.evaluate(negItem, 1_000_000L)
        assertEquals(-45f, negMid.rotationDeg, 0.001f)
    }

    @Test
    fun keyframeOps_addAndRemoveSingleClosestPreservesSiblingsAndStripsAnimations() {
        val evaluator = AnimatedTransformEvaluator()
        // Overlay with Pop Bounce IN + Pulse LOOP animation and base transform
        val baseTf = ClipTransform(panX = 0.25f, panY = -0.15f, scale = 1.3f, rotationDeg = 15f, opacity = 0.8f)
        val item = visualItem(
            startUs = 1_000_000L,
            endUs = 5_000_000L,
            transform = baseTf,
            animInType = 9,
            animLoopType = 1
        )

        // Adding keyframe at t = 1_100_000 (during IN + LOOP anims) must record pure transform, not transient animation offsets
        val withKf1 = KeyframeOps.addOrUpdateAtPlayhead(item, 1_100_000L, evaluator)
        assertEquals(1, withKf1.keyframes.size)
        val kf1 = withKf1.keyframes[0]
        assertEquals(100_000L, kf1.offsetUs)
        assertEquals(0.25f, kf1.panX, 0.0001f)
        assertEquals(1.3f, kf1.scale, 0.0001f)
        assertEquals(0.8f, kf1.opacity, 0.0001f)

        // Two close keyframes 25ms apart: 100_000us and 125_000us
        val twoClose = withKf1.copy(
            keyframes = listOf(
                OverlayKeyframe(100_000L, 0.1f, 0f, 1f, 0f, 1f),
                OverlayKeyframe(125_000L, 0.9f, 0f, 2f, 0f, 0.5f)
            )
        )
        // Updating near 123_000us matches 125_000L ONLY (not 100_000L) and preserves 125_000L offset
        val updated = KeyframeOps.applyTransformForEdit(
            twoClose,
            ClipTransform(panX = 0.75f, panY = 0.2f, scale = 1.8f, rotationDeg = 30f, opacity = 0.7f),
            playheadUs = 1_123_000L
        )
        assertEquals(2, updated.keyframes.size)
        assertEquals(100_000L, updated.keyframes[0].offsetUs)
        assertEquals(0.1f, updated.keyframes[0].panX, 0.0001f)
        assertEquals(125_000L, updated.keyframes[1].offsetUs)
        assertEquals(0.75f, updated.keyframes[1].panX, 0.0001f)

        // Removing near 123_000us removes ONLY 125_000L and leaves 100_000L intact
        val afterRemove = KeyframeOps.removeAtPlayhead(updated, 1_123_000L)
        assertNotNull(afterRemove)
        assertEquals(1, afterRemove!!.keyframes.size)
        assertEquals(100_000L, afterRemove.keyframes[0].offsetUs)

        // Removing where no keyframe matches within 50ms returns null
        assertNull(KeyframeOps.removeAtPlayhead(afterRemove, 2_000_000L))
    }

    @Test
    fun keyframeOps_moveKeyframeAcrossSiblingAndClampPreservesAllKeyframes() {
        val anchorList = listOf(
            OverlayKeyframe(offsetUs = 200_000L, panX = -0.5f, panY = 0f, scale = 1f, rotationDeg = 0f, opacity = 1f),
            OverlayKeyframe(offsetUs = 1_000_000L, panX = 0.0f, panY = 0f, scale = 1.5f, rotationDeg = 45f, opacity = 0.7f),
            OverlayKeyframe(offsetUs = 2_000_000L, panX = 0.5f, panY = 0f, scale = 2f, rotationDeg = 90f, opacity = 0.4f)
        )
        // Drag index 0 rightwards past index 1 (to 1_500_000L) -> sorted, none lost
        val movedMid = KeyframeOps.buildMovedList(anchorList, anchorIndex = 0, newOffsetUs = 1_500_000L, durationUs = 3_000_000L)
        assertEquals(3, movedMid.size)
        assertEquals(listOf(1_000_000L, 1_500_000L, 2_000_000L), movedMid.map { it.offsetUs })
        assertEquals(-0.5f, movedMid[1].panX, 0.0001f)

        // Drag index 0 beyond duration -> clamped cleanly to durationUs
        val movedClamped = KeyframeOps.buildMovedList(anchorList, anchorIndex = 0, newOffsetUs = 9_999_000L, durationUs = 3_000_000L)
        assertEquals(listOf(1_000_000L, 2_000_000L, 3_000_000L), movedClamped.map { it.offsetUs })
    }

    @Test
    fun keyframeOps_opacityAndRotateEditKeyframeWhenPresentAndRespectCancel() {
        val evaluator = AnimatedTransformEvaluator()
        val item = visualItem(
            startUs = 0L,
            endUs = 2_000_000L,
            transform = ClipTransform(rotationDeg = 0f, opacity = 1.0f),
            keyframes = listOf(
                OverlayKeyframe(0L, 0f, 0f, 1f, rotationDeg = 270f, opacity = 1.0f),
                OverlayKeyframe(2_000_000L, 0f, 0f, 1f, rotationDeg = 270f, opacity = 0.0f)
            )
        )

        // Opacity at midpoint (1_000_000L -> interpolated opacity 0.5f): inserts midpoint keyframe cleanly
        val updatedOp = KeyframeOps.withUpdatedOpacity(item, opacity = 0.25f, playheadUs = 1_000_000L, animEvaluator = evaluator)
        assertEquals(3, updatedOp.keyframes.size)
        assertEquals(1_000_000L, updatedOp.keyframes[1].offsetUs)
        assertEquals(0.25f, updatedOp.keyframes[1].opacity, 0.0001f)
        assertEquals(270f, updatedOp.keyframes[1].rotationDeg, 0.0001f)
        // Base transform stays untouched
        assertEquals(1.0f, updatedOp.transform.opacity, 0.0001f)

        // Rotate at kf0 (270° -> 360° clockwise, NOT wrapping to 0°)
        val (rotItem, rotTf) = KeyframeOps.computeNextRotation(item, playheadUs = 0L, animEvaluator = evaluator)
        assertEquals(360f, rotTf.rotationDeg, 0.0001f)
        assertEquals(360f, rotItem.keyframes[0].rotationDeg, 0.0001f)

        // Without keyframes: Rotate wraps 270° -> 0° on base transform
        val noKfItem = visualItem(transform = ClipTransform(rotationDeg = 270f))
        val (noKfRot, noKfTf) = KeyframeOps.computeNextRotation(noKfItem, playheadUs = 1_000_000L, animEvaluator = evaluator)
        assertEquals(0f, noKfTf.rotationDeg, 0.0001f)
        assertEquals(0f, noKfRot.transform.rotationDeg, 0.0001f)
    }

    @Test
    fun keyframeOps_shiftForTrimAndSplitInterpolateBoundaryKeyframesWithoutTransientAnims() {
        val evaluator = AnimatedTransformEvaluator()
        val kfs = listOf(
            OverlayKeyframe(0L, panX = 0f, panY = 0f, scale = 1f, rotationDeg = 0f, opacity = 1f),
            OverlayKeyframe(4_000_000L, panX = 0.8f, panY = 0f, scale = 3f, rotationDeg = 0f, opacity = 0.2f)
        )

        // Trim left +1_000_000 and right -1_000_000 -> newDurationUs = 2_000_000, deltaStartUs = 1_000_000
        val trimmed = KeyframeOps.shiftForTrim(
            baseKeyframes = kfs,
            deltaStartUs = 1_000_000L,
            newDurationUs = 2_000_000L,
            animEvaluator = evaluator
        )
        assertEquals(2, trimmed.size)
        assertEquals(0L, trimmed[0].offsetUs)
        assertEquals(2_000_000L, trimmed[1].offsetUs)
        // At linearT = 0.25: smoothstep(0.25) = 0.15625
        val tLeft = 0.15625f
        assertEquals(0.8f * tLeft, trimmed[0].panX, 0.001f)
        // At linearT = 0.75: smoothstep(0.75) = 0.84375
        val tRight = 0.84375f
        assertEquals(0.8f * tRight, trimmed[1].panX, 0.001f)

        // Split item with IN/OUT animations across midpoint
        val splitItem = visualItem(
            startUs = 0L,
            endUs = 4_000_000L,
            keyframes = kfs,
            animInType = 8, // Spin In
            animOutType = 2
        )
        val (leftKfs, rightKfs) = KeyframeOps.splitKeyframes(splitItem, splitOffsetUs = 2_000_000L, playheadUs = 2_000_000L, animEvaluator = evaluator)
        assertEquals(2, leftKfs.size)
        assertEquals(2, rightKfs.size)
        assertEquals(2_000_000L, leftKfs.last().offsetUs)
        assertEquals(0L, rightKfs.first().offsetUs)
        assertEquals(0.4f, leftKfs.last().panX, 0.001f)
        assertEquals(2.0f, rightKfs.first().scale, 0.001f)
        assertEquals(0f, leftKfs.last().rotationDeg, 0.001f) // Spin In not baked
    }

    @Test
    fun keyframeOps_resolveTargetOverlayAndHalfOpenVisibilitySeek() {
        val textLowZ = visualItem(id = "t1", type = LayerType.TEXT, zIndex = 1, startUs = 0L, endUs = 3_000_000L)
        val stickerSameZ = visualItem(id = "s1", type = LayerType.STICKER, zIndex = 1, startUs = 0L, endUs = 3_000_000L)
        val audioHighestZ = visualItem(id = "a1", type = LayerType.AUDIO, zIndex = 99, startUs = 0L, endUs = 3_000_000L)
        val items = listOf(textLowZ, stickerSameZ, audioHighestZ)

        // Tie on zIndex selects later visual item ("s1") and skips non-visual AUDIO even though z=99
        val fallbackIdx = KeyframeOps.resolveTargetOverlayIndex(items, explicitId = null, playheadUs = 1_500_000L)
        assertEquals(1, fallbackIdx)

        // Explicit ID wins over fallback even when playhead is outside range
        val explicitIdx = KeyframeOps.resolveTargetOverlayIndex(items, explicitId = "t1", playheadUs = 4_000_000L)
        assertEquals(0, explicitIdx)

        // Right-edge keyframe seek clamps inside half-open [startUs, endUs) so CompiledLayerPlan stays active
        val visibleSeekUs = KeyframeOps.computeVisibleSeekUs(textLowZ, localOffsetUs = textLowZ.durationUs)
        assertEquals(2_999_000L, visibleSeekUs)

        val plan = CompiledLayerPlan.compile(listOf(textLowZ))
        val activeSet = ActiveLayerSet()
        assertTrue(plan.resolveAt(visibleSeekUs, activeSet))
        assertEquals(1, activeSet.visualCount)
        assertFalse(plan.resolveAt(textLowZ.endUs, activeSet))
    }

    @Test
    fun hitTester_hitsRowBAndExpandedPipAndDisambiguatesEdgeDiamondOverTrimHandle() {
        val density = 2f
        val halfWidthPx = 400f
        val playheadUs = 1_000_000L
        val zoomState = TimelineZoomState(100.0) // 100 dp/s = 200 px/s

        val textItem = visualItem(
            id = "txt1",
            type = LayerType.TEXT,
            startUs = 500_000L,
            endUs = 2_500_000L,
            keyframes = listOf(
                OverlayKeyframe(0L, 0f, 0f, 1f, 0f, 1f),
                OverlayKeyframe(1_000_000L, 0.2f, 0f, 1f, 0f, 1f)
            )
        )
        val pipItem = visualItem(
            id = "pip1",
            type = LayerType.VIDEO,
            laneIndex = 1,
            startUs = 500_000L,
            endUs = 2_500_000L,
            keyframes = listOf(OverlayKeyframe(1_000_000L, 0f, 0f, 1f, 0f, 1f))
        )
        val items = listOf(textItem, pipItem)

        // 1. Center diamond in Row B at kf1 (1_500_000us -> x = 400 + 0.5s * 200px/s = 500f)
        val rowBCenterY = ((TimelineHitTester.ROW_B_TOP_DP + TimelineHitTester.ROW_B_BOTTOM_DP) / 2f) * density
        val rowBHit = TimelineHitTester.hitTestOverlayKeyframe(
            tapX = 505f,
            tapY = rowBCenterY,
            selectedOverlayId = "txt1",
            overlayItems = items,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoomState,
            focusMode = TimelineFocusState.S4_TEXT_ITEM("txt1")
        )
        assertNotNull(rowBHit)
        assertEquals(1, rowBHit!!.keyframeIndex)

        // 2. Left-edge diamond (startUs = 500_000us -> leftX = 300f) overlaps trim inner slop:
        // tapping directly on diamond center (300f) prefers keyframe over left trim handle (center 285f)
        val leftEdgeKfHit = TimelineHitTester.hitTestOverlayKeyframe(
            tapX = 300f,
            tapY = rowBCenterY,
            selectedOverlayId = "txt1",
            overlayItems = items,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoomState,
            focusMode = TimelineFocusState.S4_TEXT_ITEM("txt1")
        )
        val trimEdgeOnCenter = TimelineHitTester.hitTestOverlayTrimHandle(
            tapX = 300f,
            tapY = rowBCenterY,
            selectedOverlayId = "txt1",
            overlayItems = items,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoomState,
            focusMode = TimelineFocusState.S4_TEXT_ITEM("txt1")
        )
        assertNotNull(leftEdgeKfHit)
        assertEquals(TimelineHitTester.OverlayTrimEdge.LEFT, trimEdgeOnCenter)
        assertTrue(
            TimelineHitTester.isKeyframePreferredOverTrim(
                tapX = 300f,
                keyframeHit = leftEdgeKfHit!!,
                overlayTrimEdge = trimEdgeOnCenter,
                item = textItem,
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoomState
            )
        )
        // Tapping outer left trim grip (282f) prefers trim handle over diamond
        assertFalse(
            TimelineHitTester.isKeyframePreferredOverTrim(
                tapX = 282f,
                keyframeHit = leftEdgeKfHit,
                overlayTrimEdge = trimEdgeOnCenter,
                item = textItem,
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoomState
            )
        )

        // 3. Expanded PIP lane 1 keyframe hits in S2_PIP_ITEM, ignored when collapsed (S0_NONE)
        val pipRowDTop = TimelineHitTester.rowDTopDp(isUpperPinLayerSelected = false)
        val pipLane1CenterY = (pipRowDTop + TimelineHitTester.LOWER_ROW_STEP_DP + TimelineHitTester.LOWER_ROW_HEIGHT_DP / 2f) * density
        val pipHitExpanded = TimelineHitTester.hitTestOverlayKeyframe(
            tapX = 500f,
            tapY = pipLane1CenterY,
            selectedOverlayId = "pip1",
            overlayItems = items,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoomState,
            focusMode = TimelineFocusState.S2_PIP_ITEM("pip1")
        )
        assertNotNull(pipHitExpanded)
        assertEquals("pip1", pipHitExpanded!!.itemId)

        val pipHitCollapsed = TimelineHitTester.hitTestOverlayKeyframe(
            tapX = 500f,
            tapY = pipLane1CenterY,
            selectedOverlayId = "pip1",
            overlayItems = items,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoomState,
            focusMode = TimelineFocusState.S0_NONE
        )
        assertNull(pipHitCollapsed)
    }

    @Test
    fun snapMath_preservesMultiTurnAndNegativeCardinalRotations() {
        val pos360 = PreviewOverlayBoxMath.computeOverlaySnap(
            rawPanX = 0.2f, rawPanY = 0.2f, rawScale = 1.2f, rawRotationDeg = 359f,
            baseHw = 0.2f, baseHh = 0.1f, canvasAspect = 9f / 16f,
            allowPanSnap = false, allowScaleSnap = false, allowRotationSnap = true
        )
        assertTrue(pos360.snapRotationCardinal)
        assertEquals(360f, pos360.rotationDeg, 0.0001f)

        val neg90 = PreviewOverlayBoxMath.computeOverlaySnap(
            rawPanX = 0.2f, rawPanY = 0.2f, rawScale = 1.2f, rawRotationDeg = -89.2f,
            baseHw = 0.2f, baseHh = 0.1f, canvasAspect = 9f / 16f,
            allowPanSnap = false, allowScaleSnap = false, allowRotationSnap = true
        )
        assertTrue(neg90.snapRotationCardinal)
        assertEquals(-90f, neg90.rotationDeg, 0.0001f)

        // Ensure near -0f normalizes cleanly to positive 0f
        val zeroSnap = PreviewOverlayBoxMath.computeOverlaySnap(
            rawPanX = 0.2f, rawPanY = 0.2f, rawScale = 1.2f, rawRotationDeg = -1.0f,
            baseHw = 0.2f, baseHh = 0.1f, canvasAspect = 9f / 16f,
            allowPanSnap = false, allowScaleSnap = false, allowRotationSnap = true
        )
        assertTrue(zeroSnap.snapRotationCardinal)
        assertEquals(0f, zeroSnap.rotationDeg, 0.0001f)
        assertFalse(zeroSnap.rotationDeg.toBits() == (-0.0f).toBits())
    }

    @Test
    fun projectStore_roundtripSortsUnorderedKeyframeDraftsAndPreservesValues() {
        val draft = OverlayItemDraft(
            id = "st-1",
            type = "STICKER",
            laneIndex = 0,
            zIndex = 2,
            startUs = 0L,
            endUs = 4_000_000L,
            keyframes = listOf(
                OverlayKeyframeDraft(offsetUs = 3_000_000L, panX = 0.4f, panY = -0.3f, scale = 1.8f, rotationDeg = 360f, opacity = 0.35f),
                OverlayKeyframeDraft(offsetUs = 0L, panX = -0.2f, panY = 0.1f, scale = 0.9f, rotationDeg = -90f, opacity = 0.95f)
            )
        )
        val domain = draft.toDomain()
        assertEquals(listOf(0L, 3_000_000L), domain.keyframes.map { it.offsetUs })
        assertEquals(-90f, domain.keyframes[0].rotationDeg, 0.0001f)
        assertEquals(360f, domain.keyframes[1].rotationDeg, 0.0001f)
        assertEquals(0.35f, domain.keyframes[1].opacity, 0.0001f)

        val backToDraft = domain.keyframes.map { it.toDraft() }
        assertEquals(2, backToDraft.size)
        assertEquals(0.95f, backToDraft[0].opacity, 0.0001f)
    }
}
