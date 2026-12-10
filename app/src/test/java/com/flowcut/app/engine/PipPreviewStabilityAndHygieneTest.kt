package com.flowcut.app.engine

import com.flowcut.app.core.feature.SimpleBaseFrameInfo
import com.flowcut.app.core.feature.SimplePassCtx
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.features.pip.PipLayerRenderer
import org.junit.Assert.assertEquals
import org.junit.Test

class PipPreviewStabilityAndHygieneTest {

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
}
