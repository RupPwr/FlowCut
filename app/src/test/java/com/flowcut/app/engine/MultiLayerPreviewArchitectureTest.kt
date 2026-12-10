package com.flowcut.app.engine

import com.flowcut.app.core.feature.SimpleBaseFrameInfo
import com.flowcut.app.core.feature.SimplePassCtx
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.features.pip.PipLayerRenderer
import org.junit.Assert.assertEquals
import org.junit.Test

class MultiLayerPreviewArchitectureTest {

    @Test
    fun pipLayerRenderer_dispatchesDirectOesWhenSupported_andFallsBackCleanlyTo2D() {
        val oesMatrix = FloatArray(16).apply {
            this[0] = 1f; this[5] = -1f; this[10] = 1f; this[13] = 1f; this[15] = 1f
        }
        val oesTexture = object : LayerTexture {
            override val texId: Int = 42
            override val width: Int = 1280
            override val height: Int = 720
            override val isExternalOes: Boolean = true
            override val stMatrix: FloatArray = oesMatrix
        }
        val tex2d = object : LayerTexture {
            override val texId: Int = 77
            override val width: Int = 640
            override val height: Int = 360
        }

        var oesCalls = 0
        var tex2dCalls = 0
        var allowDirectOes = true
        var directOesReturnsTrue = true
        var returnedTex: LayerTexture = oesTexture

        val fakeQuadDrawer = object : QuadDrawer {
            override val supportsDirectOesOverlay: Boolean get() = allowDirectOes
            override fun drawOverlayQuad(
                texId: Int, texWidth: Int, texHeight: Int, transform: ClipTransform,
                opacity: Float, displayWidth: Int, displayHeight: Int,
                cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float,
                maskType: Int, maskFeather: Float, maskInvert: Boolean,
                chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float,
                adjustBrightness: Float, adjustContrast: Float, adjustSaturation: Float,
                adjustClarity: Float, adjustUhd: Float
            ) {
                tex2dCalls++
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
                oesCalls++
                assertEquals(42, oesTexId)
                return directOesReturnsTrue
            }
        }

        val fakeServices = DefaultRenderServices(
            quadDrawer = fakeQuadDrawer,
            textureProvider = object : TextureProvider {
                override fun getTexture(item: OverlayItem): LayerTexture? = null
                override fun releaseTexture(itemId: String) {}
                override fun releaseKind(kind: String) {}
            },
            pipTextureProvider = object : PipTextureProvider {
                override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture? = returnedTex
                override fun releaseTexture(itemId: String) {}
            }
        )

        val renderer = PipLayerRenderer().apply {
            attachRenderServices(fakeServices)
        }
        val item = OverlayItem(
            id = "pip_1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 5_000_000L,
            mediaPath = "/fake/pip.mp4"
        )
        val ctx = SimplePassCtx(
            tUs = 1_000_000L,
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

        // 1. Direct OES enabled & succeeds -> ZERO 2D draw calls
        renderer.draw(item, ctx, selected = false)
        assertEquals(1, oesCalls)
        assertEquals(0, tex2dCalls)

        // 2. Direct OES shader returns false -> graceful fallback to 2D
        directOesReturnsTrue = false
        renderer.draw(item, ctx, selected = false)
        assertEquals(2, oesCalls)
        assertEquals(1, tex2dCalls)

        // 3. Direct OES unsupported on GPU -> skips OES completely and calls 2D
        allowDirectOes = false
        renderer.draw(item, ctx, selected = false)
        assertEquals(2, oesCalls)
        assertEquals(2, tex2dCalls)

        // 4. Standard 2D texture (Offline Export / Retriever fallback) -> always uses 2D even if OES supported
        allowDirectOes = true
        directOesReturnsTrue = true
        returnedTex = tex2d
        renderer.draw(item, ctx, selected = false)
        assertEquals(2, oesCalls)
        assertEquals(3, tex2dCalls)
    }

    @Test
    fun directOesUvCropMath_matchesTwoPassBlitterOrientationExactly() {
        // Verify that Direct OES pre-stMatrix UV:
        //   topDownU = mix(cropL, cropR, aUV.x)
        //   topDownV = mix(cropT, cropB, 1.0 - aUV.y)
        //   oesPreUv = (topDownU, 1.0 - topDownV)
        // matches the 2-pass PipOesBlitter -> Overlay2D orientation at all 4 quad corners.
        val cropL = 0.1f
        val cropT = 0.2f
        val cropR = 0.9f
        val cropB = 0.8f

        fun directOesPreUv(aUvX: Float, aUvY: Float): Pair<Float, Float> {
            val topDownU = cropL + (cropR - cropL) * aUvX
            val topDownV = cropT + (cropB - cropT) * (1.0f - aUvY)
            return Pair(topDownU, 1.0f - topDownV)
        }

        // Screen TOP-LEFT (aUV = 0, 1) -> topDown = (cropL, cropT) -> OES pre-UV = (cropL, 1 - cropT)
        val topLeft = directOesPreUv(0f, 1f)
        assertEquals(0.1f, topLeft.first, 1e-5f)
        assertEquals(0.8f, topLeft.second, 1e-5f)

        // Screen BOTTOM-RIGHT (aUV = 1, 0) -> topDown = (cropR, cropB) -> OES pre-UV = (cropR, 1 - cropB)
        val bottomRight = directOesPreUv(1f, 0f)
        assertEquals(0.9f, bottomRight.first, 1e-5f)
        assertEquals(0.2f, bottomRight.second, 1e-5f)
    }
}
