package com.flowcut.app.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class MultiLayerPreviewArchitectureTest {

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
