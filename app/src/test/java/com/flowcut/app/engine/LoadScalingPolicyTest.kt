package com.flowcut.app.engine

import com.flowcut.app.core.feature.LayerRenderer
import com.flowcut.app.core.feature.PassCtx
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadScalingPolicyTest {

    @Test
    fun resolveScalesPreviewTextStickerImageAndPipAcrossTiersAndLoad() {
        val lightHigh = LoadScalingPolicy.resolve(
            tier = Tier.HIGH,
            governorLevel = Level.FULL,
            activeVisualCount = 4,
            activePipCount = 1,
            cpuCores = 8
        )
        assertEquals(LoadScalingPolicy.DEFAULT_PREVIEW_TEXT_TEX_PIXELS, lightHigh.maxTextTexPixels)
        assertEquals(LoadScalingPolicy.DEFAULT_PREVIEW_STICKER_DIM, lightHigh.previewStickerMaxDim)
        assertEquals(LoadScalingPolicy.DEFAULT_PREVIEW_IMAGE_DIM, lightHigh.previewImageMaxDim)
        assertEquals(1.0f, lightHigh.pipDimScaleFactor, 0.0001f)
        assertEquals(6, lightHigh.audioDecodeThreads)

        // Max load: 40 Text/Stickers + 4 PIPs = 44 visual layers on MID & LOW devices
        val maxMid = LoadScalingPolicy.resolve(
            tier = Tier.MID,
            governorLevel = Level.FULL,
            activeVisualCount = 44,
            activePipCount = 4,
            cpuCores = 6
        )
        assertEquals(LoadScalingPolicy.HEAVY_LOAD_TEXT_TEX_PIXELS, maxMid.maxTextTexPixels)
        assertEquals(LoadScalingPolicy.HEAVY_LOAD_STICKER_DIM, maxMid.previewStickerMaxDim)
        assertEquals(LoadScalingPolicy.MODERATE_LOAD_IMAGE_DIM, maxMid.previewImageMaxDim)
        assertTrue("Mid tier at 44 layers + 4 PIPs should gently trim PIP preview dims", maxMid.pipDimScaleFactor < 1.0f)

        val maxLow = LoadScalingPolicy.resolve(
            tier = Tier.LOW,
            governorLevel = Level.MINIMAL,
            activeVisualCount = 44,
            activePipCount = 4,
            cpuCores = 4
        )
        assertEquals(LoadScalingPolicy.LOW_TIER_HEAVY_TEXT_TEX_PIXELS, maxLow.maxTextTexPixels)
        assertEquals(LoadScalingPolicy.LOW_TIER_HEAVY_STICKER_DIM, maxLow.previewStickerMaxDim)
        assertEquals(LoadScalingPolicy.HEAVY_LOAD_IMAGE_DIM, maxLow.previewImageMaxDim)
        assertTrue("Low tier at max load must scale PIP preview more aggressively than Mid tier", maxLow.pipDimScaleFactor < maxMid.pipDimScaleFactor)
        assertEquals(4, maxLow.audioDecodeThreads)
    }

    @Test
    fun shouldFreezeDynamicTextRebakeOnlyDuringLivePlaybackOrScrubWithExistingTex() {
        assertTrue(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = true,
                isScrubOrFling = false,
                isExport = false,
                hasExistingMatchingTex = true
            )
        )
        assertTrue(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = false,
                isScrubOrFling = true,
                isExport = false,
                hasExistingMatchingTex = true
            )
        )
        // Paused editing MUST allow dynamic high-res re-bake
        assertFalse(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = false,
                isScrubOrFling = false,
                isExport = false,
                hasExistingMatchingTex = true
            )
        )
        // Offline export MUST NEVER freeze dynamic text quality
        assertFalse(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = true,
                isScrubOrFling = false,
                isExport = true,
                hasExistingMatchingTex = true
            )
        )
        // First-time bake with no cached texture MUST NOT freeze
        assertFalse(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = true,
                isScrubOrFling = false,
                isExport = false,
                hasExistingMatchingTex = false
            )
        )
    }

    @Test
    fun fastOverlayQuadEligibilityCoversPlainQuadsAndRejectsEffects() {
        assertTrue(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = false,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 1,
                chromaEnabled = false,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = true,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = false,
                colorAdjustIsIdentity = false,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = false,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0.2f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
    }

    @Test
    fun scalePipPreviewDimPreservesAlignmentAndFloor() {
        assertEquals(640, LoadScalingPolicy.scalePipPreviewDim(640, 1.0f))
        val scaled = LoadScalingPolicy.scalePipPreviewDim(640, 0.72f)
        assertEquals(0, scaled % 16)
        assertTrue(scaled in 224 until 640)
        assertEquals(224, LoadScalingPolicy.scalePipPreviewDim(240, 0.6f))
    }

    @Test
    fun overlayStagePassBatches44SimultaneousLayersInSingleBatchScope() {
        val items = mutableListOf<OverlayItem>()
        for (i in 0 until 40) {
            items.add(
                OverlayItem(
                    id = "text_sticker_$i",
                    type = if (i % 2 == 0) LayerType.TEXT else LayerType.STICKER,
                    laneIndex = i % 4,
                    zIndex = i,
                    startUs = 0L,
                    endUs = 5_000_000L,
                    text = if (i % 2 == 0) "Caption $i" else "🔥"
                )
            )
        }
        for (p in 0 until 4) {
            items.add(
                OverlayItem(
                    id = "pip_$p",
                    type = LayerType.VIDEO,
                    laneIndex = p,
                    zIndex = 40 + p,
                    startUs = 0L,
                    endUs = 5_000_000L,
                    mediaPath = "/fake/pip_$p.mp4"
                )
            )
        }
        val plan = CompiledLayerPlan.compile(items)
        val activeLayerSet = ActiveLayerSet()
        PreviewRenderer.currentLayerPlan = plan

        var beginBatchCalls = 0
        var endBatchCalls = 0
        var batchActive = false
        var drawnInsideBatch = 0

        val trackingQuadDrawer = object : QuadDrawer {
            override fun beginOverlayBatch() {
                assertFalse("Batch should not nest", batchActive)
                batchActive = true
                beginBatchCalls++
            }

            override fun endOverlayBatch() {
                assertTrue("endOverlayBatch must match beginOverlayBatch", batchActive)
                batchActive = false
                endBatchCalls++
            }

            override fun drawOverlayQuad(
                texId: Int,
                texWidth: Int,
                texHeight: Int,
                transform: ClipTransform,
                opacity: Float,
                displayWidth: Int,
                displayHeight: Int,
                cropLeft: Float,
                cropTop: Float,
                cropRight: Float,
                cropBottom: Float,
                maskType: Int,
                maskFeather: Float,
                maskInvert: Boolean,
                chromaEnabled: Boolean,
                chromaColorArgb: Int,
                chromaThreshold: Float,
                chromaBlend: Float,
                adjustBrightness: Float,
                adjustContrast: Float,
                adjustSaturation: Float,
                adjustClarity: Float,
                adjustUhd: Float
            ) {
                if (batchActive) drawnInsideBatch++
            }
        }

        val dummyTextureProvider = object : TextureProvider {
            override fun getTexture(item: OverlayItem): LayerTexture? = null
            override fun releaseTexture(itemId: String) {}
            override fun releaseKind(kind: String) {}
        }

        val services = DefaultRenderServices(trackingQuadDrawer, dummyTextureProvider)
        val host = object : OverlayHost {
            override val activeLayerSet: ActiveLayerSet = activeLayerSet
            override val selectedOverlayIdForPreview: String? = "text_sticker_10"
        }

        val pass = OverlayStagePass(host = host, renderServices = services)
        pass.passScopeRunner = { _, _, _, action -> action() }
        pass.registerLayerRenderer(object : LayerRenderer {
            override val id: String = "test_all_visuals"
            override val kinds: Set<String> = setOf("TEXT", "STICKER", "VIDEO")
            override fun onGlCreated() {}
            override fun onGlDestroyed() {}
            override fun draw(layer: com.flowcut.app.core.feature.LayerItem, ctx: PassCtx, selected: Boolean) {
                trackingQuadDrawer.drawOverlayQuad(1, 256, 256, ClipTransform())
            }
        })

        val ctx = com.flowcut.app.core.feature.SimplePassCtx(
            tUs = 1_000_000L,
            snapshot = com.flowcut.app.core.timeline.TimelineSnapshot(
                version = 1L,
                project = com.flowcut.app.core.model.Project(clips = emptyList())
            ),
            activeSet = com.flowcut.app.core.timeline.ActiveSet(laneCount = 4),
            outputWidth = 1080,
            outputHeight = 1920,
            baseFrame = com.flowcut.app.core.feature.SimpleBaseFrameInfo(
                textureId = 0,
                matrix = FloatArray(16),
                crop = floatArrayOf(1f, 1f)
            )
        )
        pass.draw(ctx)

        assertEquals("All 44 visual layers (40 Text/Sticker + 4 PIPs) must draw inside batch", 44, drawnInsideBatch)
        assertEquals("beginOverlayBatch must be called exactly once per frame", 1, beginBatchCalls)
        assertEquals("endOverlayBatch must be called exactly once per frame", 1, endBatchCalls)
        assertFalse("Batch must be closed after OverlayStagePass.draw()", batchActive)

        PreviewRenderer.currentLayerPlan = CompiledLayerPlan.EMPTY
    }
}
