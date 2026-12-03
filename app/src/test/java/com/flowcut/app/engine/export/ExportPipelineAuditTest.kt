package com.flowcut.app.engine.export

import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.core.model.ClipRenderParams
import com.flowcut.app.core.model.Project
import com.flowcut.app.core.model.Transition
import com.flowcut.app.core.model.TransitionType as CoreTransitionType
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.ActiveLayerSet
import com.flowcut.app.engine.BackgroundType
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.ExportDecodePolicy
import com.flowcut.app.engine.ExportEngine
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.model.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportPipelineAuditTest {

    @Test
    fun exportRenderStateIsImmutableAgainstSubsequentEditorMutations() {
        val transforms = mutableMapOf("c1" to ClipTransform(scale = 1.5f, rotationDeg = 15f, opacity = 0.8f))
        val adjusts = mutableMapOf("c1" to ClipColorAdjust(brightness = 0.25f, contrast = 0.1f))
        val backgrounds = mutableMapOf("c1" to ClipBackground(type = BackgroundType.COLOR, colorArgb = 0xFF112233.toInt()))
        val filters = mutableMapOf("c1" to ClipFilterParams(filterPresetId = 3, filterIntensity = 0.7f))
        val junctions = mutableMapOf(0 to 4)
        val volumes = mutableMapOf("c1" to 0.4f)
        val layers = mutableListOf(
            OverlayItem(id = "txt1", type = LayerType.TEXT, laneIndex = 0, startUs = 0L, endUs = 2_000_000L, zIndex = 1, text = "Hello"),
            OverlayItem(id = "aud1", type = LayerType.AUDIO, laneIndex = 0, startUs = 0L, endUs = 3_000_000L, zIndex = 0, mediaPath = "/tmp/a.mp3", volume = 0.8f),
            OverlayItem(id = "pip1", type = LayerType.VIDEO, laneIndex = 0, startUs = 500_000L, endUs = 2_500_000L, zIndex = 2, mediaPath = "/tmp/p.mp4", volume = 0.6f),
            OverlayItem(id = "pipMuted", type = LayerType.VIDEO, laneIndex = 1, startUs = 500_000L, endUs = 2_500_000L, zIndex = 3, mediaPath = "/tmp/p2.mp4", volume = 0.0f)
        )

        val state = ExportRenderState.captureFromEditor(
            transforms = transforms,
            colorAdjusts = adjusts,
            backgrounds = backgrounds,
            liveFilterOverrides = filters,
            junctionTransitions = junctions,
            volumes = volumes,
            isMainTrackMuted = false,
            layerItems = layers
        )

        // Mutate every source collection after capture
        transforms["c1"] = ClipTransform.DEFAULT
        adjusts.clear()
        backgrounds.clear()
        filters.clear()
        junctions[0] = 0
        volumes["c1"] = 2.0f
        layers.clear()

        // Snapshot remains intact and isolated
        assertEquals(1.5f, state.getClipTransform("c1").scale, 0.0001f)
        assertEquals(0.8f, state.getClipTransform("c1").opacity, 0.0001f)
        assertEquals(0.25f, state.getClipColorAdjust("c1").brightness, 0.0001f)
        assertEquals(BackgroundType.COLOR, state.getClipBackground("c1").type)
        assertEquals(3, state.getLiveFilterOverride("c1")?.filterPresetId)
        assertEquals(4, state.getJunctionTransitionType(0))
        assertEquals(0.4f, state.getClipVolume("c1"), 0.0001f)
        assertFalse(state.isMainTrackMuted)
        assertEquals(4, state.layerPlan.items.size)
        // Audio overlays should include AUDIO + unmuted VIDEO PIP, excluding muted VIDEO PIP
        assertEquals(listOf("aud1", "pip1"), state.audioOverlays.map { it.id })
    }

    @Test
    fun exportRenderStateStoreSnapshotIsIsolatedFromLaterStoreChanges() {
        RenderStateStore.resetAll()
        RenderStateStore.setClipTransform("cA", ClipTransform(scale = 2.0f))
        RenderStateStore.setClipVolume("cA", 0.5f)
        RenderStateStore.isMainTrackMuted = true

        val state = ExportRenderState.captureFromRenderStateStore()

        RenderStateStore.setClipTransform("cA", ClipTransform(scale = 0.5f))
        RenderStateStore.setClipVolume("cA", 1.5f)
        RenderStateStore.isMainTrackMuted = false

        assertEquals(2.0f, state.getClipTransform("cA").scale, 0.0001f)
        assertEquals(0.5f, state.getClipVolume("cA"), 0.0001f)
        assertTrue(state.isMainTrackMuted)

        RenderStateStore.resetAll()
    }

    @Test
    fun exportDecodePolicyPrerollAndReuseRespects30And60Fps() {
        val tol30 = ExportDecodePolicy.prerollToleranceUs(frameDurationUs = 33_333L, exportFps = 30)
        val tol60 = ExportDecodePolicy.prerollToleranceUs(frameDurationUs = 16_667L, exportFps = 60)
        assertTrue("30fps tolerance should be <= 16ms", tol30 in 4_000L..16_000L)
        assertTrue("60fps tolerance should be <= 8.5ms", tol60 in 4_000L..8_500L)

        // Never reuse when no frame has been latched yet
        assertFalse(
            ExportDecodePolicy.shouldReuseLatchedFrame(
                localUs = 0L,
                lastRenderedPtsUs = -1L,
                lastRenderedLocalUs = -1L,
                frameDurationUs = 33_333L,
                exportFps = 30,
                outputEos = false
            )
        )

        // Freeze frame (identical localUs) reuses latched frame
        assertTrue(
            ExportDecodePolicy.shouldReuseLatchedFrame(
                localUs = 1_000_000L,
                lastRenderedPtsUs = 1_000_000L,
                lastRenderedLocalUs = 1_000_000L,
                frameDurationUs = 33_333L,
                exportFps = 30,
                outputEos = false
            )
        )

        // 30fps source exported at 60fps: halfway frame (16.6ms later) reuses latched frame
        assertTrue(
            ExportDecodePolicy.shouldReuseLatchedFrame(
                localUs = 1_016_667L,
                lastRenderedPtsUs = 1_000_000L,
                lastRenderedLocalUs = 1_000_000L,
                frameDurationUs = 33_333L,
                exportFps = 60,
                outputEos = false
            )
        )

        // Next source frame (33.3ms later) must decode, not reuse
        assertFalse(
            ExportDecodePolicy.shouldReuseLatchedFrame(
                localUs = 1_033_333L,
                lastRenderedPtsUs = 1_000_000L,
                lastRenderedLocalUs = 1_016_667L,
                frameDurationUs = 33_333L,
                exportFps = 60,
                outputEos = false
            )
        )

        // Confirmed EOS holds final frame cleanly instead of requesting new decode
        assertTrue(
            ExportDecodePolicy.shouldReuseLatchedFrame(
                localUs = 2_050_000L,
                lastRenderedPtsUs = 2_000_000L,
                lastRenderedLocalUs = 2_000_000L,
                frameDurationUs = 33_333L,
                exportFps = 30,
                outputEos = true
            )
        )
    }

    @Test
    fun exportDecodePolicySeeksOnSmallBackwardOvershootAndLargeForwardJumps() {
        // Small 50ms backward overshoot MUST trigger seek (old code ignored <= 200ms)
        assertTrue(
            ExportDecodePolicy.shouldSeekBeforeForwardDecode(
                localUs = 500_000L,
                lastRenderedPtsUs = 550_000L,
                currentPtsUs = 550_000L,
                frameDurationUs = 33_333L,
                exportFps = 30,
                outputEos = false
            )
        )

        // Normal 4x speed forward step (133ms) continues forward decode without flush
        assertFalse(
            ExportDecodePolicy.shouldSeekBeforeForwardDecode(
                localUs = 633_333L,
                lastRenderedPtsUs = 500_000L,
                currentPtsUs = 500_000L,
                frameDurationUs = 33_333L,
                exportFps = 30,
                outputEos = false
            )
        )

        // Large forward jump (> 1.5s) seeks to keyframe
        assertTrue(
            ExportDecodePolicy.shouldSeekBeforeForwardDecode(
                localUs = 3_000_000L,
                lastRenderedPtsUs = 500_000L,
                currentPtsUs = 500_000L,
                frameDurationUs = 33_333L,
                exportFps = 30,
                outputEos = false
            )
        )

        // Enough decode attempts for 4x-10x speed streams
        assertTrue(ExportDecodePolicy.exportMaxDecodeAttempts(16_667L, 60) >= 360)
    }

    @Test
    fun safeTextBakeScalePreventsAsymmetric4KTextureClamping() {
        // Standard label fits comfortably at 2x on 4096 GPU
        assertEquals(
            2.0f,
            ExportDecodePolicy.resolveSafeTextBakeScale(
                requestedBakeScale = 2.0f,
                unscaledBmpW = 800,
                unscaledBmpH = 220,
                maxTexDim = 4096
            ),
            0.001f
        )

        // Wide banner (2200px) at 2x would exceed 4096 -> smoothly scales down uniformly
        val safeWide = ExportDecodePolicy.resolveSafeTextBakeScale(
            requestedBakeScale = 2.0f,
            unscaledBmpW = 2200,
            unscaledBmpH = 300,
            maxTexDim = 4096
        )
        assertTrue(safeWide < 2.0f && safeWide > 1.8f)
        assertTrue((2200 * safeWide) <= 4096f)

        // 1x preview stays 1x
        assertEquals(
            1.0f,
            ExportDecodePolicy.resolveSafeTextBakeScale(1.0f, 1200, 400, 4096),
            0.001f
        )

        // Max-zoom text resolves quantized crisp high-res bake tiers and stays safely within maxTexDim
        assertEquals(2.0f, ExportDecodePolicy.resolveTextZoomBakeScale(1.0f, 1.0f), 0.001f)
        assertEquals(4.0f, ExportDecodePolicy.resolveTextZoomBakeScale(1.0f, 2.5f), 0.001f)
        assertEquals(6.0f, ExportDecodePolicy.resolveTextZoomBakeScale(1.0f, 5.0f), 0.001f)
        val safeMaxZoom = ExportDecodePolicy.resolveSafeTextBakeScale(
            requestedBakeScale = ExportDecodePolicy.resolveTextZoomBakeScale(1.0f, 5.0f),
            unscaledBmpW = 500,
            unscaledBmpH = 180,
            maxTexDim = 4096
        )
        assertEquals(6.0f, safeMaxZoom, 0.001f)
        assertTrue((500 * safeMaxZoom) <= 4096f)
    }

    @Test
    fun resolveExportFrameMaintainsExactSyncAcrossTrimSpeedFreezeAndTransitions() {
        val clipTrimmed2x = Clip(
            id = "c1",
            path = "/tmp/1.mp4",
            durationMs = 2000L, // timeline duration: 2s
            width = 1920,
            height = 1080,
            rotation = 0,
            frameRate = 30,
            timeMap = TimeMap(inUs = 3_000_000L, outUs = 7_000_000L, speedNum = 2, speedDen = 1)
        )
        val clipFreeze = Clip(
            id = "c2",
            path = "/tmp/2.mp4",
            durationMs = 1500L,
            width = 1920,
            height = 1080,
            rotation = 0,
            frameRate = 30,
            timeMap = TimeMap(inUs = 1_500_000L, outUs = 1_500_000L, speedNum = 0, speedDen = 1)
        )
        val snapshot = TimelineSnapshot(
            version = 1L,
            project = Project(
                clips = listOf(clipTrimmed2x, clipFreeze),
                transitions = listOf(Transition(CoreTransitionType.FADE, durationMs = 500L))
            )
        )

        val activeSet = ActiveSet(snapshot.lanes.size)

        // Frame 0 at 60fps: tUs = 0 -> clip 0 at source inUs = 3_000_000
        val f0 = ExportEngine.resolveExportFrame(snapshot, frameIndex = 0, fps = 60, activeSet = activeSet)
        assertEquals(0, f0.clipAIndex)
        assertEquals(3_000_000L, f0.sourceUsA)
        assertFalse(f0.isTransition)

        // Frame 30 at 60fps: tUs = 500_000 -> at 2x speed, sourceUsA = 3_000_000 + 1_000_000 = 4_000_000
        val f30 = ExportEngine.resolveExportFrame(snapshot, frameIndex = 30, fps = 60, activeSet = activeSet)
        assertEquals(0, f30.clipAIndex)
        assertEquals(4_000_000L, f30.sourceUsA)
        assertFalse(f30.isTransition)

        // Mid-transition at 1750ms -> frame 105 at 60fps (transition window is [1500ms, 2000ms])
        val fTrans = ExportEngine.resolveExportFrame(snapshot, frameIndex = 105, fps = 60, activeSet = activeSet)
        assertTrue(fTrans.isTransition)
        assertEquals(0, fTrans.clipAIndex)
        assertEquals(1, fTrans.clipBIndex)
        assertEquals(TransitionType.FADE, fTrans.transitionType)
        assertTrue(fTrans.linearP in 0.45f..0.55f)
        assertTrue(fTrans.easedP in 0.45f..0.55f)
        // Clip B is frozen at 1_500_000us
        assertEquals(1_500_000L, fTrans.sourceUsB)

        // Post-transition at 2200ms -> frame 132 at 60fps -> clip 1 only, frozen at 1_500_000us
        val fPost = ExportEngine.resolveExportFrame(snapshot, frameIndex = 132, fps = 60, activeSet = activeSet)
        assertFalse(fPost.isTransition)
        assertEquals(1, fPost.clipAIndex)
        assertEquals(1_500_000L, fPost.sourceUsA)
    }

    @Test
    fun exportFilterAndEffectResolutionMatchesPreviewParity() {
        val clip = Clip(
            id = "c1",
            path = "/tmp/1.mp4",
            durationMs = 5000L,
            width = 1920,
            height = 1080,
            rotation = 0,
            renderParams = ClipRenderParams(
                filter = ClipFilterParams(filterPresetId = 2, filterIntensity = 0.6f)
            )
        )
        val layers = listOf(
            OverlayItem(
                id = "flt1",
                type = LayerType.FILTER,
                laneIndex = 0,
                startUs = 1_000_000L,
                endUs = 3_000_000L,
                zIndex = 1,
                filterPresetId = 7,
                filterIntensity = 0.9f
            ),
            OverlayItem(
                id = "eff1",
                type = LayerType.EFFECT,
                laneIndex = 0,
                startUs = 1_500_000L,
                endUs = 2_500_000L,
                zIndex = 2,
                effectPresetId = 4,
                effectIntensity = 0.8f
            )
        )
        val renderState = ExportRenderState.captureFromEditor(
            transforms = emptyMap(),
            colorAdjusts = emptyMap(),
            backgrounds = emptyMap(),
            liveFilterOverrides = emptyMap(),
            junctionTransitions = emptyMap(),
            volumes = emptyMap(),
            isMainTrackMuted = false,
            layerItems = layers
        )

        val activeLayerSet = ActiveLayerSet()

        // Before overlay range: clip-level filter applies
        val at500ms = PreviewRenderer.resolveFilterAndEffectState(
            clip = clip,
            liveOverride = renderState.getLiveFilterOverride(clip.id),
            plan = renderState.layerPlan,
            tUs = 500_000L,
            activeLayerSet = activeLayerSet
        )
        assertEquals(2, at500ms.filterPresetId)
        assertEquals(0.6f, at500ms.filterIntensity, 0.001f)
        assertEquals(0, at500ms.effectPresetId)

        // Inside both filter + effect layer ranges: both override accurately
        val at2000ms = PreviewRenderer.resolveFilterAndEffectState(
            clip = clip,
            liveOverride = renderState.getLiveFilterOverride(clip.id),
            plan = renderState.layerPlan,
            tUs = 2_000_000L,
            activeLayerSet = activeLayerSet
        )
        assertEquals(7, at2000ms.filterPresetId)
        assertEquals(0.9f, at2000ms.filterIntensity, 0.001f)
        assertEquals(4, at2000ms.effectPresetId)
        assertEquals(0.8f, at2000ms.effectIntensity, 0.001f)
    }
}
