package com.flowcut.app.engine

import com.flowcut.app.editor.EditorUndoHistory
import com.flowcut.app.editor.EditorUndoSnapshot
import com.flowcut.app.editor.isOverlayActiveAtTime
import com.flowcut.app.editor.resolveSelectionIndexAfterClipDelete
import com.flowcut.app.model.Project
import com.flowcut.app.shared.BackgroundWorkGate
import com.flowcut.app.storage.ClipAnimationDraft
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.OverlayItemDraft
import com.flowcut.app.storage.decodeFullDraft
import com.flowcut.app.storage.projectJson
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import com.flowcut.app.ui.FilterSheetUiSpec
import com.flowcut.app.ui.LayerAnimationSessionState
import com.flowcut.app.ui.LayerAnimationSheetUiSpec
import com.flowcut.app.ui.LayerAnimationTargetType
import com.flowcut.app.ui.ToolbarOrderingSpec
import com.flowcut.app.ui.animationPresetsForTarget
import com.flowcut.app.ui.computeAnimationPreviewSeekUs
import com.flowcut.app.ui.resolveLifecycleRestorePlayheadUs
import com.flowcut.app.ui.shouldDeselectOverlayOnEmptyPreviewTap
import com.flowcut.app.ui.timeline.TimelineHitTester
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs

/**
 * Comprehensive verification suite covering:
 * 1. Text selection deselect on empty Preview tap
 * 2. Strict Pin/Text timeline range clipping and active-time bounds
 * 3. Background work deferral & exact lifecycle playhead restoration
 * 4. Automatic next/previous clip selection after deleting a Main Clip
 * 5. Unified Animation Engine (In / Out / Loop) across Main Clip, Visual Overlays,
 *    Filter/Effect, and Music/Audio + State, Export, Undo/Redo, Persistence & UI Session
 */
class EditorPolishAndAnimationAuditTest {

    @Before
    fun setUp() {
        RenderStateStore.resetAll()
        BackgroundWorkGate.resetForTest()
    }

    @After
    fun tearDown() {
        RenderStateStore.resetAll()
        BackgroundWorkGate.resetForTest()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 1. Text Selection & Deselect on Empty Preview Space
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun emptyPreviewTapDeselectsTextOverlayAndTextToolbarMode() {
        assertTrue(
            shouldDeselectOverlayOnEmptyPreviewTap(
                hasHitOverlay = false,
                isInsideSelectedBox = false,
                selectedOverlayId = "txt_1",
                isTextToolbarActive = false
            )
        )
        assertTrue(
            shouldDeselectOverlayOnEmptyPreviewTap(
                hasHitOverlay = false,
                isInsideSelectedBox = false,
                selectedOverlayId = null,
                isTextToolbarActive = true
            )
        )
        assertFalse(
            shouldDeselectOverlayOnEmptyPreviewTap(
                hasHitOverlay = true,
                isInsideSelectedBox = false,
                selectedOverlayId = "txt_1",
                isTextToolbarActive = true
            )
        )
        assertFalse(
            shouldDeselectOverlayOnEmptyPreviewTap(
                hasHitOverlay = false,
                isInsideSelectedBox = true,
                selectedOverlayId = "txt_1",
                isTextToolbarActive = true
            )
        )
        assertFalse(
            shouldDeselectOverlayOnEmptyPreviewTap(
                hasHitOverlay = false,
                isInsideSelectedBox = false,
                selectedOverlayId = null,
                isTextToolbarActive = false
            )
        )
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 2. Pin Text Range Strict Bounds (Timeline Snippet Clip + Render Visibility)
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun pinBarSnippetClipRightNeverExceedsPinBarBounds() {
        // Wide bar without duration badge -> clipped strictly at endX - gapPx inside pin bar
        assertEquals(
            236f,
            TimelineHitTester.computePinBarSnippetClipRight(
                startX = 100f,
                endX = 240f,
                badgeLeft = 200f,
                showDurationBadge = false,
                gapPx = 4f
            ),
            1e-4f
        )

        // Wide bar with duration badge -> clipped before badgeLeft - gapPx
        assertEquals(
            196f,
            TimelineHitTester.computePinBarSnippetClipRight(
                startX = 100f,
                endX = 240f,
                badgeLeft = 200f,
                showDurationBadge = true,
                gapPx = 4f
            ),
            1e-4f
        )

        // Very narrow bar where badgeLeft - gapPx < startX -> clamped safely to startX (never negative width)
        assertEquals(
            100f,
            TimelineHitTester.computePinBarSnippetClipRight(
                startX = 100f,
                endX = 112f,
                badgeLeft = 95f,
                showDurationBadge = true,
                gapPx = 4f
            ),
            1e-4f
        )

        // Degenerate reversed/zero bar -> clamped to startX
        assertEquals(
            100f,
            TimelineHitTester.computePinBarSnippetClipRight(
                startX = 100f,
                endX = 100f,
                badgeLeft = 100f,
                showDurationBadge = false,
                gapPx = 4f
            ),
            1e-4f
        )
    }

    @Test
    fun overlayVisibilityEnforcesStrictHalfOpenInterval() {
        val start = 2_000_000L
        val end = 5_000_000L
        assertFalse(isOverlayActiveAtTime(start, end, 1_999_999L))
        assertTrue(isOverlayActiveAtTime(start, end, 2_000_000L))
        assertTrue(isOverlayActiveAtTime(start, end, 3_500_000L))
        assertTrue(isOverlayActiveAtTime(start, end, 4_999_999L))
        assertFalse(isOverlayActiveAtTime(start, end, 5_000_000L))
        assertFalse(isOverlayActiveAtTime(start, end, 6_000_000L))

        val textItem = OverlayItem(
            id = "pin_text_1",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 1,
            startUs = start,
            endUs = end,
            text = "Pinned Caption"
        )
        val plan = CompiledLayerPlan.compile(listOf(textItem))
        val activeSet = ActiveLayerSet()

        plan.resolveAt(1_999_999L, activeSet)
        assertEquals(0, activeSet.visualCount)

        plan.resolveAt(2_000_000L, activeSet)
        assertEquals(1, activeSet.visualCount)

        plan.resolveAt(4_999_999L, activeSet)
        assertEquals(1, activeSet.visualCount)

        plan.resolveAt(5_000_000L, activeSet)
        assertEquals(0, activeSet.visualCount)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 3. Background Work Deferral & Lifecycle Preview Frame Restore
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun backgroundWorkGateDefersHeavyWorkWhileAppBackgrounded() {
        assertFalse(BackgroundWorkGate.isAppBackgrounded())
        assertFalse(BackgroundWorkGate.shouldDeferHeavyWork())

        BackgroundWorkGate.setAppBackgrounded(true)
        assertTrue(BackgroundWorkGate.isAppBackgrounded())
        assertTrue(BackgroundWorkGate.shouldDeferHeavyWork())

        BackgroundWorkGate.setAppBackgrounded(false)
        assertFalse(BackgroundWorkGate.isAppBackgrounded())
        assertFalse(BackgroundWorkGate.shouldDeferHeavyWork())
    }

    @Test
    fun lifecycleRestorePlayheadPreservesExactFrameAndClampsToTotalDuration() {
        // Exact saved timestamp takes priority over stale controller/VM values
        assertEquals(
            7_432_100L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = 7_432_100L,
                currentPlayheadUs = 0L,
                vmPlayheadMs = 1_200L,
                totalDurationMs = 10_000L
            )
        )

        // Clamps to totalDurationMs if project shrank
        assertEquals(
            5_000_000L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = 9_000_000L,
                currentPlayheadUs = 0L,
                vmPlayheadMs = 0L,
                totalDurationMs = 5_000L
            )
        )

        // Falls back to current controller playhead when savedPlayheadUs < 0
        assertEquals(
            3_250_000L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = -1L,
                currentPlayheadUs = 3_250_000L,
                vmPlayheadMs = 1_000L,
                totalDurationMs = 10_000L
            )
        )

        // Falls back to VM playhead when controller was freshly recreated at 0
        assertEquals(
            4_100_000L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = -1L,
                currentPlayheadUs = 0L,
                vmPlayheadMs = 4_100L,
                totalDurationMs = 10_000L
            )
        )
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 4. Automatic Clip Selection After Deleting a Main Clip
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun clipDeleteAutoSelectsNextOrFallsBackToPreviousOrNull() {
        // Delete first clip of 3 -> remaining 2 -> selects new index 0 (former next clip)
        assertEquals(0, resolveSelectionIndexAfterClipDelete(deletedIndex = 0, remainingClipCount = 2))
        // Delete middle clip (index 1) of 3 -> remaining 2 -> selects index 1 (former clip 2)
        assertEquals(1, resolveSelectionIndexAfterClipDelete(deletedIndex = 1, remainingClipCount = 2))
        // Delete last clip (index 2) of 3 -> remaining 2 -> selects index 1 (previous clip)
        assertEquals(1, resolveSelectionIndexAfterClipDelete(deletedIndex = 2, remainingClipCount = 2))
        // Delete only clip (index 0) -> remaining 0 -> null
        assertNull(resolveSelectionIndexAfterClipDelete(deletedIndex = 0, remainingClipCount = 0))
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 5. Unified Animation Engine (In / Out / Loop), State, Undo, Export, Persistence
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun shortClipNormalizesInAndOutDurationsProportionallyWithoutOverlap() {
        // Clip is 600ms; requested In = 500ms, Out = 500ms -> should split 300ms / 300ms
        val effIn = LayerAnimationEvaluator.resolveEffectiveInDurationUs(
            layerDurationUs = 600_000L,
            inType = 1,
            inDurationUs = 500_000L,
            outType = 1,
            outDurationUs = 500_000L
        )
        val effOut = LayerAnimationEvaluator.resolveEffectiveOutDurationUs(
            layerDurationUs = 600_000L,
            inType = 1,
            inDurationUs = 500_000L,
            outType = 1,
            outDurationUs = 500_000L
        )
        assertEquals(300_000L, effIn)
        assertEquals(300_000L, effOut)
        assertTrue(effIn + effOut <= 600_000L)
    }

    @Test
    fun visualInOutLoopAnimationsEvaluateSmoothlyWithZeroAllocation() {
        val base = ClipTransform(scale = 1.0f, panX = 0f, panY = 0f, rotationDeg = 0f, opacity = 1.0f)
        val out = ClipTransform()

        // IN: Fade In + Zoom In at t=0 starts nearly invisible & small, finishes at full scale/opacity
        val animIn = ClipAnimation(inType = 2, inDurationUs = 500_000L)
        val startRes = LayerAnimationEvaluator.applyClipAnimation(base, animIn, 0L, 3_000_000L, out)
        assertSame(out, startRes)
        assertTrue(startRes.opacity <= 0.01f)
        assertTrue(startRes.scale < 0.2f)

        val midRes = LayerAnimationEvaluator.applyClipAnimation(base, animIn, 250_000L, 3_000_000L, out)
        assertTrue(midRes.opacity in 0.5f..0.95f)
        assertTrue(midRes.scale in 0.5f..0.98f)

        val settledRes = LayerAnimationEvaluator.applyClipAnimation(base, animIn, 1_000_000L, 3_000_000L, out)
        assertEquals(1.0f, settledRes.opacity, 1e-4f)
        assertEquals(1.0f, settledRes.scale, 1e-4f)

        // OUT: Spin Out (id=8) rotates and fades near end
        val animOut = ClipAnimation(outType = 8, outDurationUs = 500_000L)
        val outMid = LayerAnimationEvaluator.applyClipAnimation(base, animOut, 2_750_000L, 3_000_000L, out)
        assertTrue(outMid.rotationDeg < -10f)
        assertEquals(0.5f, outMid.opacity, 0.05f)

        // LOOP: Spin (id=4) with configurable 1.0s loopDurationUs completes 180° at 0.5s and wraps seamlessly
        val animLoop = ClipAnimation(loopType = 4, loopDurationUs = 1_000_000L)
        val loopHalf = LayerAnimationEvaluator.applyClipAnimation(base, animLoop, 500_000L, 4_000_000L, out)
        assertEquals(180f, loopHalf.rotationDeg, 0.5f)
        val loopSecondCycleHalf = LayerAnimationEvaluator.applyClipAnimation(base, animLoop, 1_500_000L, 4_000_000L, out)
        assertEquals(180f, loopSecondCycleHalf.rotationDeg, 0.5f)
    }

    @Test
    fun animatedTransformEvaluatorMatchesLayerAnimationEvaluator() {
        val overlay = OverlayItem(
            id = "pip_1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 2,
            startUs = 1_000_000L,
            endUs = 5_000_000L,
            animInType = 8,
            animInDurationUs = 600_000L,
            animOutType = 4,
            animOutDurationUs = 400_000L,
            animLoopType = 1,
            animLoopDurationUs = 1_200_000L
        )
        val evaluator = AnimatedTransformEvaluator()
        val outClip = ClipTransform()
        val clipAnim = ClipAnimation(
            inType = overlay.animInType,
            inDurationUs = overlay.animInDurationUs,
            outType = overlay.animOutType,
            outDurationUs = overlay.animOutDurationUs,
            loopType = overlay.animLoopType,
            loopDurationUs = overlay.animLoopDurationUs
        )

        for (tUs in listOf(1_000_000L, 1_300_000L, 2_500_000L, 4_800_000L)) {
            val outOverlay = evaluator.evaluate(overlay, tUs)
            LayerAnimationEvaluator.applyClipAnimation(
                base = overlay.transform,
                anim = clipAnim,
                localUs = tUs - overlay.startUs,
                clipDurationUs = overlay.endUs - overlay.startUs,
                outTransform = outClip
            )
            assertEquals(outClip.scale, outOverlay.scale, 1e-5f)
            assertEquals(outClip.panX, outOverlay.panX, 1e-5f)
            assertEquals(outClip.panY, outOverlay.panY, 1e-5f)
            assertEquals(outClip.rotationDeg, outOverlay.rotationDeg, 1e-4f)
            assertEquals(outClip.opacity, outOverlay.opacity, 1e-5f)
        }
    }

    @Test
    fun filterAndEffectAnimationModulatesResolvedIntensityAcrossTimeline() {
        val filterItem = OverlayItem(
            id = "flt_anim",
            type = LayerType.FILTER,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 4_000_000L,
            filterPresetId = 3,
            filterIntensity = 1.0f,
            animInType = 1, // Linear Fade In
            animInDurationUs = 1_000_000L,
            animOutType = 1, // Linear Fade Out
            animOutDurationUs = 1_000_000L
        )
        val plan = CompiledLayerPlan.compile(listOf(filterItem))
        val activeSet = ActiveLayerSet()

        val atStart = PreviewRenderer.resolveFilterAndEffectState(null, null, plan, 0L, activeSet)
        assertEquals(0.0f, atStart.filterIntensity, 1e-4f)

        val atHalfIn = PreviewRenderer.resolveFilterAndEffectState(null, null, plan, 500_000L, activeSet)
        assertEquals(0.5f, atHalfIn.filterIntensity, 0.02f)

        val atMiddle = PreviewRenderer.resolveFilterAndEffectState(null, null, plan, 2_000_000L, activeSet)
        assertEquals(1.0f, atMiddle.filterIntensity, 1e-4f)

        val atHalfOut = PreviewRenderer.resolveFilterAndEffectState(null, null, plan, 3_500_000L, activeSet)
        assertEquals(0.5f, atHalfOut.filterIntensity, 0.02f)
    }

    @Test
    fun audioAnimationEnvelopeModulatesInOutAndLoopGainSmoothly() {
        // Inactive returns unity gain
        assertEquals(
            1.0f,
            LayerAnimationEvaluator.evaluateAudioAnimationGain(0, 500_000L, 0, 500_000L, 0, 1_000_000L, 500_000L, 3_000_000L),
            1e-6f
        )

        // Linear Fade In (1) starts at 0, reaches 0.5 midway, 1.0 after
        val g0 = LayerAnimationEvaluator.evaluateAudioAnimationGain(1, 1_000_000L, 0, 500_000L, 0, 1_000_000L, 0L, 3_000_000L)
        val gMid = LayerAnimationEvaluator.evaluateAudioAnimationGain(1, 1_000_000L, 0, 500_000L, 0, 1_000_000L, 500_000L, 3_000_000L)
        val gFull = LayerAnimationEvaluator.evaluateAudioAnimationGain(1, 1_000_000L, 0, 500_000L, 0, 1_000_000L, 1_500_000L, 3_000_000L)
        assertEquals(0.0f, g0, 1e-4f)
        assertEquals(0.5f, gMid, 0.02f)
        assertEquals(1.0f, gFull, 1e-4f)

        // Loop Pulse Beat (1) oscillates within [0.45f, 1.0f]
        val beatPeak = LayerAnimationEvaluator.evaluateAudioAnimationGain(0, 500_000L, 0, 500_000L, 1, 1_000_000L, 0L, 4_000_000L)
        val beatTrough = LayerAnimationEvaluator.evaluateAudioAnimationGain(0, 500_000L, 0, 500_000L, 1, 1_000_000L, 500_000L, 4_000_000L)
        assertTrue(beatPeak > 0.95f)
        assertTrue(abs(beatTrough - 0.45f) < 0.05f)
    }

    @Test
    fun renderStateStoreExportSnapshotUndoAndProjectJsonRoundTripAnimations() {
        val anim = ClipAnimation(
            inType = 2,
            inDurationUs = 700_000L,
            outType = 8,
            outDurationUs = 450_000L,
            loopType = 1,
            loopDurationUs = 1_200_000L
        )
        RenderStateStore.setClipAnimation("clip_a", anim)
        assertEquals(anim, RenderStateStore.getClipAnimation("clip_a"))

        // Copy metadata to duplicated/split clip
        RenderStateStore.copyClipMetadata("clip_a", "clip_b")
        assertEquals(anim, RenderStateStore.getClipAnimation("clip_b"))

        // ExportRenderState captures clip animations cleanly
        val exportState = ExportRenderState.captureFromRenderStateStore()
        assertEquals(anim, exportState.getClipAnimation("clip_a"))
        assertEquals(anim, exportState.getClipAnimation("clip_b"))

        // Undo/Redo preserves clip animations
        val history = EditorUndoHistory()
        val beforeSnap = EditorUndoSnapshot(project = Project(clips = emptyList()), animations = emptyMap())
        val afterSnap = EditorUndoSnapshot(project = Project(clips = emptyList()), animations = mapOf("clip_a" to anim))
        history.push(beforeSnap)
        val undone = history.undo(afterSnap)
        assertNotNull(undone)
        assertTrue(undone!!.animations.isEmpty())
        val redone = history.redo(beforeSnap)
        assertNotNull(redone)
        assertEquals(anim, redone!!.animations["clip_a"])

        // ProjectStore JSON round-trip preserves both Main Clip animations and Overlay loopDurationUs
        val overlay = OverlayItem(
            id = "aud_1",
            type = LayerType.AUDIO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 4_000_000L,
            animInType = 2,
            animInDurationUs = 600_000L,
            animOutType = 3,
            animOutDurationUs = 500_000L,
            animLoopType = 2,
            animLoopDurationUs = 2_000_000L
        )
        val draft = FullProjectDraft(
            draftId = "proj_anim",
            title = "Anim Test",
            layerItems = listOf(overlay.toDraft()),
            clipAnimations = mapOf("clip_a" to anim.toDraft())
        )
        val encoded = projectJson.encodeToString(draft)
        val decoded = decodeFullDraft(encoded)
        assertNotNull(decoded)
        assertEquals(anim, decoded!!.clipAnimations["clip_a"]?.toDomain())
        val decodedOverlay = decoded.layerItems.first().toDomain()
        assertEquals(2_000_000L, decodedOverlay.animLoopDurationUs)
        assertEquals(2, decodedOverlay.animLoopType)

        // Backwards compatibility: missing clipAnimations / animLoopDurationUs defaults safely
        val defaultDraft = ClipAnimationDraft().toDomain()
        assertEquals(ClipAnimation.DEFAULT, defaultDraft)
        assertEquals(ClipAnimation.DEFAULT_LOOP_DURATION_US, OverlayItemDraft(id = "x", type = "TEXT", laneIndex = 0, zIndex = 0, startUs = 0L, endUs = 1_000_000L).toDomain().animLoopDurationUs)
    }

    @Test
    fun animationSessionStateAndPreviewSeekWorkAcrossAllLayerTypes() {
        // Verify toolbars expose Animation on Main Clip, Text, Sticker, PIP, and Audio
        assertTrue(ToolbarOrderingSpec.MAIN_CLIP_OPTIONS.contains("Animation"))
        assertTrue(ToolbarOrderingSpec.TEXT_OPTIONS.contains("Animation"))
        assertTrue(ToolbarOrderingSpec.STICKER_OPTIONS.contains("Animation"))
        assertTrue(ToolbarOrderingSpec.PIP_OPTIONS.contains("Animation"))
        assertTrue(ToolbarOrderingSpec.AUDIO_ITEM_OPTIONS.contains("Animation"))

        val session = LayerAnimationSessionState()
        val mainAnim = ClipAnimation(inType = 1, outType = 3, loopType = 2, loopDurationUs = 900_000L)
        session.openForMainClip(0, "c1", 2_000_000L, 4_000_000L, mainAnim)
        assertTrue(session.isVisible)
        assertEquals(LayerAnimationTargetType.MAIN_CLIP, session.targetType)
        assertEquals(1, session.inType)
        assertEquals(3, session.outType)
        assertEquals(2, session.loopType)
        assertEquals(900_000L, session.loopDurationUs)

        // Out tab seeks near the end of the layer so user immediately previews Out animation
        val outSeek = computeAnimationPreviewSeekUs(
            activeTab = 1,
            layerStartUs = 2_000_000L,
            layerDurationUs = 4_000_000L,
            inDurationUs = 500_000L,
            outDurationUs = 600_000L
        )
        assertTrue(outSeek in 5_000_000L..5_500_000L)

        // In and Loop tabs seek to layer start
        assertEquals(2_000_000L, computeAnimationPreviewSeekUs(0, 2_000_000L, 4_000_000L, 500_000L, 500_000L))
        assertEquals(2_000_000L, computeAnimationPreviewSeekUs(2, 2_000_000L, 4_000_000L, 500_000L, 500_000L))

        // Presets map properly for Visual, Filter/Effect, and Audio
        assertEquals(LayerAnimationPresets.VISUAL_IN, animationPresetsForTarget(LayerAnimationTargetType.MAIN_CLIP, 0))
        assertEquals(LayerAnimationPresets.VISUAL_OUT, animationPresetsForTarget(LayerAnimationTargetType.VISUAL_OVERLAY, 1))
        assertEquals(LayerAnimationPresets.FILTER_LOOP, animationPresetsForTarget(LayerAnimationTargetType.FILTER_EFFECT, 2))
        assertEquals(LayerAnimationPresets.AUDIO_IN, animationPresetsForTarget(LayerAnimationTargetType.AUDIO, 0))

        // Reset clears all 3 animation channels
        session.resetAll()
        assertEquals(0, session.inType)
        assertEquals(0, session.outType)
        assertEquals(0, session.loopType)
    }

    @Test
    fun animationSheetUiSpecEnforcesFiveColumnCleanConsistentLayout() {
        assertEquals(5, LayerAnimationSheetUiSpec.GRID_COLUMNS)
        assertFalse(LayerAnimationSheetUiSpec.SHOW_UNSELECTED_ITEM_BACKGROUND)
        assertFalse(LayerAnimationSheetUiSpec.SHOW_BOTTOM_PLAY_PAUSE_BUTTON)

        // Spacing & padding match the unified Filter/Effect/Mosaic 5-column bottom sheet contract
        assertEquals(FilterSheetUiSpec.GRID_SPACING, LayerAnimationSheetUiSpec.GRID_SPACING)
        assertEquals(FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING, LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING)
        assertEquals(FilterSheetUiSpec.SHEET_TOP_PADDING, LayerAnimationSheetUiSpec.SHEET_TOP_PADDING)
        assertEquals(FilterSheetUiSpec.SHEET_BOTTOM_PADDING, LayerAnimationSheetUiSpec.SHEET_BOTTOM_PADDING)
        assertEquals(FilterSheetUiSpec.SECTION_SPACING, LayerAnimationSheetUiSpec.SECTION_SPACING)

        // Verify compact row counts under 5-column layout (zero wasted trailing rows)
        fun rowCount(count: Int): Int = (count + LayerAnimationSheetUiSpec.GRID_COLUMNS - 1) / LayerAnimationSheetUiSpec.GRID_COLUMNS
        assertEquals(2, rowCount(LayerAnimationPresets.VISUAL_IN.size))
        assertEquals(2, rowCount(LayerAnimationPresets.VISUAL_OUT.size))
        assertEquals(2, rowCount(LayerAnimationPresets.VISUAL_LOOP.size))
        assertEquals(1, rowCount(LayerAnimationPresets.FILTER_IN.size))
        assertEquals(1, rowCount(LayerAnimationPresets.AUDIO_IN.size))
    }
}
