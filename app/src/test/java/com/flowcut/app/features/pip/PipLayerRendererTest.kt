package com.flowcut.app.features.pip

import com.flowcut.app.core.feature.PassCtx
import com.flowcut.app.core.feature.SimpleBaseFrameInfo
import com.flowcut.app.core.feature.SimplePassCtx
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.DefaultRenderServices
import com.flowcut.app.engine.LayerTexture
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.PipTextureProvider
import com.flowcut.app.engine.QuadDrawer
import com.flowcut.app.engine.RenderServices
import com.flowcut.app.engine.TextureProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PipLayerRendererTest {

    private lateinit var mockPipTextureProvider: MockPipTextureProvider
    private lateinit var mockTextureProvider: MockTextureProvider
    private lateinit var mockQuadDrawer: MockQuadDrawer
    private lateinit var services: RenderServices
    private lateinit var renderer: PipLayerRenderer

    private class MockLayerTexture(
        override val texId: Int = 303,
        override val width: Int = 640,
        override val height: Int = 360
    ) : LayerTexture

    private class MockPipTextureProvider : PipTextureProvider {
        val requestedItems = mutableListOf<String>()
        val requestedTimestamps = mutableListOf<Long>()
        val releasedItems = mutableListOf<String>()
        var textureToReturn: LayerTexture? = MockLayerTexture()

        override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture? {
            requestedItems.add(item.id)
            requestedTimestamps.add(timelineUs)
            return textureToReturn
        }

        override fun releaseTexture(itemId: String) {
            releasedItems.add(itemId)
        }
    }

    private class MockTextureProvider : TextureProvider {
        override fun getTexture(item: OverlayItem): LayerTexture? = null
        override fun releaseTexture(itemId: String) {}
        override fun releaseKind(kind: String) {}
    }

    private class MockQuadDrawer : QuadDrawer {
        var drawCallCount = 0
        var lastTexId: Int = 0
        var lastTexWidth: Int = 0
        var lastTexHeight: Int = 0
        var lastTransform: ClipTransform? = null
        var lastOpacity: Float = 0f
        var lastDisplayWidth: Int = 0
        var lastDisplayHeight: Int = 0
        var lastCropLeft: Float = 0f
        var lastCropTop: Float = 0f
        var lastCropRight: Float = 1f
        var lastCropBottom: Float = 1f
        var lastMaskType: Int = 0
        var lastMaskFeather: Float = 0f
        var lastMaskInvert: Boolean = false
        var lastChromaEnabled: Boolean = false
        var lastChromaColorArgb: Int = 0
        var lastChromaThreshold: Float = 0f
        var lastChromaBlend: Float = 0f
        var lastAdjustBrightness: Float = 0f
        var lastAdjustContrast: Float = 1f
        var lastAdjustSaturation: Float = 1f
        var lastAdjustClarity: Float = 0f
        var lastAdjustUhd: Float = 0f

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
            drawCallCount++
            lastTexId = texId
            lastTexWidth = texWidth
            lastTexHeight = texHeight
            lastTransform = transform
            lastOpacity = opacity
            lastDisplayWidth = displayWidth
            lastDisplayHeight = displayHeight
            lastCropLeft = cropLeft
            lastCropTop = cropTop
            lastCropRight = cropRight
            lastCropBottom = cropBottom
            lastMaskType = maskType
            lastMaskFeather = maskFeather
            lastMaskInvert = maskInvert
            lastChromaEnabled = chromaEnabled
            lastChromaColorArgb = chromaColorArgb
            lastChromaThreshold = chromaThreshold
            lastChromaBlend = chromaBlend
            lastAdjustBrightness = adjustBrightness
            lastAdjustClarity = adjustClarity
            lastAdjustUhd = adjustUhd
            lastAdjustContrast = adjustContrast
            lastAdjustSaturation = adjustSaturation
        }
    }

    @Before
    fun setUp() {
        mockPipTextureProvider = MockPipTextureProvider()
        mockTextureProvider = MockTextureProvider()
        mockQuadDrawer = MockQuadDrawer()
        services = DefaultRenderServices(
            quadDrawer = mockQuadDrawer,
            textureProvider = mockTextureProvider,
            pipTextureProvider = mockPipTextureProvider
        )
        renderer = PipLayerRenderer()
        renderer.attachRenderServices(services)
    }

    private fun createDummyCtx(tUs: Long = 1_500_000L): PassCtx {
        return SimplePassCtx(
            tUs = tUs,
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
    }

    @Test
    fun testPipDrawCallsPipTextureProviderAndQuadDrawer() {
        val item = OverlayItem(
            id = "pip_video_1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L,
            mediaPath = "/sdcard/pip.mp4",
            cropLeft = 0.1f,
            cropTop = 0.2f,
            cropRight = 0.9f,
            cropBottom = 0.8f,
            maskType = 1,
            maskFeather = 0.08f,
            maskInvert = true,
            chromaEnabled = true,
            chromaColorArgb = 0xFF00FF00.toInt(),
            chromaThreshold = 0.3f,
            chromaBlend = 0.15f,
            adjustBrightness = 0.05f,
            adjustContrast = 1.1f,
            adjustSaturation = 1.2f
        )
        val ctx = createDummyCtx(tUs = 1_250_000L)

        renderer.draw(item, ctx, selected = false)

        assertEquals(listOf("pip_video_1"), mockPipTextureProvider.requestedItems)
        assertEquals(listOf(1_250_000L), mockPipTextureProvider.requestedTimestamps)
        assertEquals(1, mockQuadDrawer.drawCallCount)
        assertEquals(303, mockQuadDrawer.lastTexId)
        assertEquals(640, mockQuadDrawer.lastTexWidth)
        assertEquals(360, mockQuadDrawer.lastTexHeight)
        assertEquals(1080, mockQuadDrawer.lastDisplayWidth)
        assertEquals(1920, mockQuadDrawer.lastDisplayHeight)
        assertEquals(0.1f, mockQuadDrawer.lastCropLeft, 0.001f)
        assertEquals(0.2f, mockQuadDrawer.lastCropTop, 0.001f)
        assertEquals(0.9f, mockQuadDrawer.lastCropRight, 0.001f)
        assertEquals(0.8f, mockQuadDrawer.lastCropBottom, 0.001f)
        assertEquals(1, mockQuadDrawer.lastMaskType)
        assertEquals(0.08f, mockQuadDrawer.lastMaskFeather, 0.001f)
        assertTrue(mockQuadDrawer.lastMaskInvert)
        assertTrue(mockQuadDrawer.lastChromaEnabled)
        assertEquals(0xFF00FF00.toInt(), mockQuadDrawer.lastChromaColorArgb)
        assertEquals(0.3f, mockQuadDrawer.lastChromaThreshold, 0.001f)
        assertEquals(0.15f, mockQuadDrawer.lastChromaBlend, 0.001f)
        assertEquals(0.05f, mockQuadDrawer.lastAdjustBrightness, 0.001f)
        assertEquals(1.1f, mockQuadDrawer.lastAdjustContrast, 0.001f)
        assertEquals(1.2f, mockQuadDrawer.lastAdjustSaturation, 0.001f)
    }

    @Test
    fun testIgnoresNonVideoOrZeroOpacityOrMissingTexture() {
        val nonVideo = OverlayItem(
            id = "image_item",
            type = LayerType.IMAGE,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L
        )
        renderer.draw(nonVideo, createDummyCtx(), selected = false)
        assertEquals(0, mockQuadDrawer.drawCallCount)

        val zeroOpacity = OverlayItem(
            id = "transparent_video",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 0,
            transform = ClipTransform(opacity = 0.0f),
            startUs = 0L,
            endUs = 3_000_000L
        )
        renderer.draw(zeroOpacity, createDummyCtx(), selected = false)
        assertEquals(0, mockQuadDrawer.drawCallCount)

        mockPipTextureProvider.textureToReturn = null
        val normalVideo = OverlayItem(
            id = "normal_video",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L
        )
        renderer.draw(normalVideo, createDummyCtx(), selected = false)
        assertEquals(0, mockQuadDrawer.drawCallCount)
    }
}
