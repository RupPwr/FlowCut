package com.flowcut.app.features.mosaic

import com.flowcut.app.core.feature.PassCtx
import com.flowcut.app.core.feature.SimpleBaseFrameInfo
import com.flowcut.app.core.feature.SimplePassCtx
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.DefaultRenderServices
import com.flowcut.app.engine.LayerTexture
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.MosaicDrawer
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.QuadDrawer
import com.flowcut.app.engine.RenderServices
import com.flowcut.app.engine.TextureProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

class MosaicLayerRendererTest {

    private lateinit var mockMosaicDrawer: MockMosaicDrawer
    private lateinit var mockTextureProvider: MockTextureProvider
    private lateinit var mockQuadDrawer: MockQuadDrawer
    private lateinit var services: RenderServices
    private lateinit var renderer: MosaicLayerRenderer

    private class MockMosaicDrawer : MosaicDrawer {
        var drawCallCount = 0
        var lastVideoTexId: Int = 0
        var lastVideoMat: FloatArray? = null
        var lastCrop: FloatArray? = null
        var lastTransform: ClipTransform? = null
        var lastStyle: Int = 0
        var lastIntensity: Float = 0f
        var lastFeather: Float = 0f
        var lastOpacity: Float = 0f
        var lastDisplayWidth: Int = 0
        var lastDisplayHeight: Int = 0

        override fun drawMosaicRegion(
            videoTexId: Int,
            videoMat: FloatArray,
            crop: FloatArray,
            transform: ClipTransform,
            mosaicStyle: Int,
            mosaicIntensity: Float,
            mosaicFeather: Float,
            opacity: Float,
            displayWidth: Int,
            displayHeight: Int
        ) {
            drawCallCount++
            lastVideoTexId = videoTexId
            lastVideoMat = videoMat.clone()
            lastCrop = crop.clone()
            lastTransform = transform
            lastStyle = mosaicStyle
            lastIntensity = mosaicIntensity
            lastFeather = mosaicFeather
            lastOpacity = opacity
            lastDisplayWidth = displayWidth
            lastDisplayHeight = displayHeight
        }
    }

    private class MockTextureProvider : TextureProvider {
        override fun getTexture(item: OverlayItem): LayerTexture? = null
        override fun releaseTexture(itemId: String) {}
        override fun releaseKind(kind: String) {}
    }

    private class MockQuadDrawer : QuadDrawer {
        override fun drawOverlayQuad(
            texId: Int, texWidth: Int, texHeight: Int, transform: ClipTransform,
            opacity: Float, displayWidth: Int, displayHeight: Int, cropLeft: Float,
            cropTop: Float, cropRight: Float, cropBottom: Float, maskType: Int,
            maskFeather: Float, maskInvert: Boolean, chromaEnabled: Boolean,
            chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float,
            adjustBrightness: Float, adjustContrast: Float, adjustSaturation: Float,
            adjustClarity: Float, adjustUhd: Float
        ) {}
    }

    @Before
    fun setUp() {
        mockMosaicDrawer = MockMosaicDrawer()
        mockTextureProvider = MockTextureProvider()
        mockQuadDrawer = MockQuadDrawer()
        services = DefaultRenderServices(
            quadDrawer = mockQuadDrawer,
            textureProvider = mockTextureProvider,
            mosaicDrawer = mockMosaicDrawer
        )
        renderer = MosaicLayerRenderer()
        renderer.attachRenderServices(services)
    }

    private fun createDummyCtx(videoTexId: Int = 101): PassCtx {
        val matrix = FloatArray(16) { if (it % 5 == 0) 1.0f else 0.0f }
        val crop = floatArrayOf(0.9f, 0.8f)
        return SimplePassCtx(
            tUs = 1_000_000L,
            snapshot = TimelineSnapshot.EMPTY,
            activeSet = ActiveSet(0),
            outputWidth = 1080,
            outputHeight = 1920,
            baseFrame = SimpleBaseFrameInfo(
                textureId = videoTexId,
                matrix = matrix,
                crop = crop
            )
        )
    }

    @Test
    fun testMosaicDrawCallsMosaicDrawerWithBaseFrameInfo() {
        val item = OverlayItem(
            id = "mosaic_1",
            type = LayerType.MOSAIC,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L,
            mosaicStyle = 2,
            mosaicIntensity = 0.75f,
            mosaicFeather = 0.15f
        )
        val ctx = createDummyCtx(videoTexId = 555)

        renderer.draw(item, ctx, selected = false)

        assertEquals(1, mockMosaicDrawer.drawCallCount)
        assertEquals(555, mockMosaicDrawer.lastVideoTexId)
        assertEquals(2, mockMosaicDrawer.lastStyle)
        assertEquals(0.75f, mockMosaicDrawer.lastIntensity, 0.001f)
        assertEquals(0.15f, mockMosaicDrawer.lastFeather, 0.001f)
        assertEquals(1.0f, mockMosaicDrawer.lastOpacity, 0.001f)
        assertEquals(1080, mockMosaicDrawer.lastDisplayWidth)
        assertEquals(1920, mockMosaicDrawer.lastDisplayHeight)
        assertNotNull(mockMosaicDrawer.lastVideoMat)
        assertNotNull(mockMosaicDrawer.lastCrop)
        assertEquals(0.9f, mockMosaicDrawer.lastCrop!![0], 0.001f)
        assertEquals(0.8f, mockMosaicDrawer.lastCrop!![1], 0.001f)
    }

    @Test
    fun testIgnoresNonMosaicOrZeroOpacityOrMissingTexture() {
        val nonMosaic = OverlayItem(
            id = "text_item",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L
        )
        renderer.draw(nonMosaic, createDummyCtx(), selected = false)
        assertEquals(0, mockMosaicDrawer.drawCallCount)

        val zeroOpacity = OverlayItem(
            id = "transparent_mosaic",
            type = LayerType.MOSAIC,
            laneIndex = 0,
            zIndex = 0,
            transform = ClipTransform(opacity = 0.0f),
            startUs = 0L,
            endUs = 3_000_000L
        )
        renderer.draw(zeroOpacity, createDummyCtx(), selected = false)
        assertEquals(0, mockMosaicDrawer.drawCallCount)

        val missingTexCtx = createDummyCtx(videoTexId = 0)
        val normalMosaic = OverlayItem(
            id = "normal_mosaic",
            type = LayerType.MOSAIC,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L
        )
        renderer.draw(normalMosaic, missingTexCtx, selected = false)
        assertEquals(0, mockMosaicDrawer.drawCallCount)
    }

    @Test
    fun testNoMosaicStyleSkipsDrawingAndRestoresOriginalVideo() {
        val noMosaicItem = OverlayItem(
            id = "no_mosaic_item",
            type = LayerType.MOSAIC,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L,
            mosaicStyle = -1,
            mosaicIntensity = 0.75f,
            mosaicFeather = 0.10f
        )

        renderer.draw(noMosaicItem, createDummyCtx(videoTexId = 555), selected = true)

        assertEquals(0, mockMosaicDrawer.drawCallCount)
    }
}
