package com.flowcut.app.engine

import com.flowcut.app.core.feature.SimpleBaseFrameInfo
import com.flowcut.app.core.feature.SimplePassCtx
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.features.pip.PipLayerRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipPreviewStabilityAndHygieneTest {

    @Test
    fun schedulerZeroAllocUpdateAndForceFaultIsolate() {
        val scheduler = PipMultiLayerScheduler()
        var nowMs = 1_000L

        // Healthy slices stay non-isolated and update EMA in place
        repeat(4) {
            nowMs += 33L
            val isolated = scheduler.updateSliceTelemetry(
                itemId = "pip-a",
                sliceElapsedMs = 10L,
                framesDecoded = 2,
                lagUs = 12_000L,
                nowMs = nowMs,
                activePipCount = 2,
                isColdStart = false
            )
            assertFalse(isolated)
        }
        assertEquals(5L, scheduler.getLayerEmaDecodeMs("pip-a"))
        assertFalse(scheduler.isLayerFaultIsolated("pip-a", nowMs))

        // Watchdog-triggered forceFaultIsolate immediately demotes priority without touching siblings
        scheduler.forceFaultIsolate("pip-a", nowMs = nowMs, durationMs = 3_000L)
        assertTrue(scheduler.isLayerFaultIsolated("pip-a", nowMs + 100L))
        assertEquals(
            PipSchedulePriority.FAULT_ISOLATED,
            scheduler.resolvePriority(
                itemId = "pip-a",
                isColdStart = false,
                isPaused = false,
                isScrubbing = false,
                lagUs = 100_000L,
                frameDurationUs = 33_333L,
                nowMs = nowMs + 100L
            )
        )
        assertFalse(scheduler.isLayerFaultIsolated("pip-b", nowMs + 100L))

        // Isolation expires cleanly after window
        assertFalse(scheduler.isLayerFaultIsolated("pip-a", nowMs + 3_001L))
    }

    @Test
    fun pipLayerRendererInvalidatesGlStateCacheBeforeFallback2dDraw() {
        val events = mutableListOf<String>()
        val oesTex = object : LayerTexture {
            override val texId: Int = 11
            override val width: Int = 640
            override val height: Int = 360
            override val isExternalOes: Boolean = true
            override val stMatrix: FloatArray = FloatArray(16)
        }
        val fallback2dTex = object : LayerTexture {
            override val texId: Int = 22
            override val width: Int = 640
            override val height: Int = 360
        }

        var queryCount = 0
        val pipProvider = object : PipTextureProvider {
            override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture {
                queryCount++
                events.add("getVideoTexture:$queryCount")
                return if (queryCount == 1) oesTex else fallback2dTex
            }
            override fun releaseTexture(itemId: String) {}
        }

        val quadDrawer = object : QuadDrawer {
            override val supportsDirectOesOverlay: Boolean = true
            override fun invalidateGlStateCache() {
                events.add("invalidateGlStateCache")
            }
            override fun drawOverlayOesQuadWithClipAdjust(
                oesTexId: Int, stMatrix: FloatArray, texWidth: Int, texHeight: Int,
                transform: ClipTransform, opacity: Float, displayWidth: Int, displayHeight: Int,
                cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float,
                maskType: Int, maskFeather: Float, maskInvert: Boolean,
                chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float,
                colorAdjust: ClipColorAdjust, legacyBrightness: Float, legacyContrast: Float,
                legacySaturation: Float, legacyClarity: Float, legacyUhd: Float
            ): Boolean {
                events.add("drawOes:$oesTexId")
                return false // Simulate Direct-OES failure mid-batch
            }
            override fun drawOverlayQuad(
                texId: Int, texWidth: Int, texHeight: Int, transform: ClipTransform,
                opacity: Float, displayWidth: Int, displayHeight: Int,
                cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float,
                maskType: Int, maskFeather: Float, maskInvert: Boolean,
                chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float,
                adjustBrightness: Float, adjustContrast: Float, adjustSaturation: Float,
                adjustClarity: Float, adjustUhd: Float
            ) {
                events.add("draw2d:$texId")
            }
        }

        val noOpTex = object : TextureProvider {
            override fun getTexture(item: OverlayItem): LayerTexture? = null
            override fun releaseTexture(itemId: String) {}
            override fun releaseKind(kind: String) {}
        }

        val renderer = PipLayerRenderer(
            DefaultRenderServices(
                quadDrawer = quadDrawer,
                textureProvider = noOpTex,
                pipTextureProvider = pipProvider
            )
        )

        val item = OverlayItem(
            id = "pip-1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 2_000_000L,
            mediaPath = "/tmp/sample.mp4",
            intrinsicWidth = 640,
            intrinsicHeight = 360
        )
        val ctx = SimplePassCtx(
            tUs = 500_000L,
            snapshot = TimelineSnapshot.EMPTY,
            activeSet = ActiveSet(0),
            outputWidth = 1080,
            outputHeight = 1920,
            baseFrame = SimpleBaseFrameInfo(
                textureId = 1,
                matrix = FloatArray(16),
                crop = floatArrayOf(1f, 1f)
            )
        )

        renderer.draw(item, ctx, selected = false)

        assertEquals(
            listOf("getVideoTexture:1", "drawOes:11", "getVideoTexture:2", "invalidateGlStateCache", "draw2d:22"),
            events
        )
    }

    @Test
    fun overlayStagePassInvalidatesGlStateCacheAfterBeginFrame() {
        val events = mutableListOf<String>()
        val pipProvider = object : PipTextureProvider {
            override fun beginFrame(timelineUs: Long, plan: CompiledLayerPlan, activeLayerSet: ActiveLayerSet) {
                events.add("beginFrame")
            }
            override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture? = null
            override fun releaseTexture(itemId: String) {}
        }
        val quadDrawer = object : QuadDrawer {
            override fun invalidateGlStateCache() {
                events.add("invalidateGlStateCache")
            }
            override fun beginOverlayBatch() {
                events.add("beginOverlayBatch")
            }
            override fun endOverlayBatch() {
                events.add("endOverlayBatch")
            }
            override fun drawOverlayQuad(
                texId: Int, texWidth: Int, texHeight: Int, transform: ClipTransform,
                opacity: Float, displayWidth: Int, displayHeight: Int,
                cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float,
                maskType: Int, maskFeather: Float, maskInvert: Boolean,
                chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float,
                adjustBrightness: Float, adjustContrast: Float, adjustSaturation: Float,
                adjustClarity: Float, adjustUhd: Float
            ) {}
        }
        val noOpTex = object : TextureProvider {
            override fun getTexture(item: OverlayItem): LayerTexture? = null
            override fun releaseTexture(itemId: String) {}
            override fun releaseKind(kind: String) {}
        }
        val services = DefaultRenderServices(quadDrawer, noOpTex, pipTextureProvider = pipProvider)
        val item = OverlayItem(
            id = "pip-stage",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 2_000_000L,
            mediaPath = "/tmp/sample.mp4"
        )
        val plan = CompiledLayerPlan(
            items = listOf(item),
            segments = arrayOf(
                Segment(
                    startUs = 0L,
                    endUs = 2_000_000L,
                    activeVisualIndices = intArrayOf(0),
                    activeFilterIndices = intArrayOf()
                )
            )
        )
        val prevPlan = PreviewRenderer.currentLayerPlan
        PreviewRenderer.setLayerPlan(plan)
        try {
            val host = object : OverlayHost {
                override val activeLayerSet: ActiveLayerSet = ActiveLayerSet()
                override val selectedOverlayIdForPreview: String? = null
            }
            val stagePass = OverlayStagePass(host, services)
            stagePass.passScopeRunner = { _, _, _, action -> action() }
            stagePass.draw(
                SimplePassCtx(
                    tUs = 500_000L,
                    snapshot = TimelineSnapshot.EMPTY,
                    activeSet = ActiveSet(0),
                    outputWidth = 720,
                    outputHeight = 1280,
                    baseFrame = SimpleBaseFrameInfo(1, FloatArray(16), floatArrayOf(1f, 1f))
                )
            )
            assertEquals(
                listOf("beginFrame", "invalidateGlStateCache", "beginOverlayBatch", "endOverlayBatch"),
                events
            )
        } finally {
            PreviewRenderer.setLayerPlan(prevPlan)
        }
    }

    @Test
    fun resolveEffectivePipBucketFpsFollowsMatrixCeilingUpTo60() {
        // HIGH/FLAGSHIP 60fps stream is no longer hard-clamped to 30fps
        assertEquals(
            60,
            OverlayTextureCache.resolveEffectivePipBucketFps(explicitFps = 0, targetStreamFps = 60)
        )
        // Explicit user/preview cap still honored below ceiling
        assertEquals(
            24,
            OverlayTextureCache.resolveEffectivePipBucketFps(explicitFps = 24, targetStreamFps = 60)
        )
        // LOW/single-VPU conservative targetStreamFps still enforced even if explicitFps is higher
        assertEquals(
            20,
            OverlayTextureCache.resolveEffectivePipBucketFps(explicitFps = 60, targetStreamFps = 20)
        )
        // Synchronous export override honored up to 60fps
        assertEquals(
            60,
            OverlayTextureCache.resolveEffectivePipBucketFps(
                explicitFps = 24,
                targetStreamFps = 20,
                isSynchronous = true,
                exportFpsOverride = 60
            )
        )
    }
}
