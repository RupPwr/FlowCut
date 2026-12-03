package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowCutColorMathTest {

    @Test
    fun rgbArgbConversions_roundTripAndClampSafely() {
        val color = FlowCutColorMath.rgbToArgb(41, 124, 232)
        assertEquals(0xFF297CE8.toInt(), color)
        assertEquals(41, FlowCutColorMath.red(color))
        assertEquals(124, FlowCutColorMath.green(color))
        assertEquals(232, FlowCutColorMath.blue(color))
        assertEquals("RGB(41, 124, 232)", FlowCutColorMath.formatRgbLabel(color))
        assertEquals("#297CE8", FlowCutColorMath.formatHexLabel(color))

        // Out-of-range inputs clamp cleanly to 0..255
        assertEquals(0xFF00FF00.toInt(), FlowCutColorMath.rgbToArgb(-20, 999, 0))
    }

    @Test
    fun hsvConversions_roundTripPrimaryAndCustomColorsAccurately() {
        val samples = listOf(
            0xFFFFFFFF.toInt(),
            0xFF000000.toInt(),
            0xFFFF0000.toInt(),
            0xFF00FF00.toInt(),
            0xFF0000FF.toInt(),
            0xFFFFFF00.toInt(),
            0xFF00FFFF.toInt(),
            0xFFFF00FF.toInt(),
            0xFF297CE8.toInt(),
            0xFFFF6E40.toInt()
        )
        for (sample in samples) {
            val hsv = FlowCutColorMath.argbToHsv(sample)
            val roundTripped = FlowCutColorMath.hsvToArgb(hsv[0], hsv[1], hsv[2])
            assertTrue(
                "Red channel mismatch for ${FlowCutColorMath.formatHexLabel(sample)}",
                kotlin.math.abs(FlowCutColorMath.red(sample) - FlowCutColorMath.red(roundTripped)) <= 1
            )
            assertTrue(
                "Green channel mismatch for ${FlowCutColorMath.formatHexLabel(sample)}",
                kotlin.math.abs(FlowCutColorMath.green(sample) - FlowCutColorMath.green(roundTripped)) <= 1
            )
            assertTrue(
                "Blue channel mismatch for ${FlowCutColorMath.formatHexLabel(sample)}",
                kotlin.math.abs(FlowCutColorMath.blue(sample) - FlowCutColorMath.blue(roundTripped)) <= 1
            )
        }
    }

    @Test
    fun applyHueSelection_liftsGrayscaleSoNewHueIsImmediatelyVisible() {
        // Starting from pure white (S=0, V=1) -> dragging hue to 120° produces vivid green
        val fromWhite = FlowCutColorMath.applyHueSelection(120f, 0f, 1f)
        assertEquals(120f, fromWhite[0], 0.001f)
        assertTrue(fromWhite[1] >= 0.85f)
        assertEquals(1f, fromWhite[2], 0.001f)

        // Starting from pure black (S=0, V=0) -> dragging hue to 240° lifts both S and V
        val fromBlack = FlowCutColorMath.applyHueSelection(240f, 0f, 0f)
        assertEquals(240f, fromBlack[0], 0.001f)
        assertTrue(fromBlack[1] >= 0.85f)
        assertTrue(fromBlack[2] >= 0.85f)

        // Already-colored selection preserves user's existing saturation and brightness
        val fromColor = FlowCutColorMath.applyHueSelection(180f, 0.5f, 0.7f)
        assertEquals(180f, fromColor[0], 0.001f)
        assertEquals(0.5f, fromColor[1], 0.001f)
        assertEquals(0.7f, fromColor[2], 0.001f)
    }

    @Test
    fun isLightColor_distinguishesBrightAndDarkColors() {
        assertTrue(FlowCutColorMath.isLightColor(0xFFFFFFFF.toInt()))
        assertTrue(FlowCutColorMath.isLightColor(0xFFFFEB3B.toInt()))
        assertFalse(FlowCutColorMath.isLightColor(0xFF000000.toInt()))
        assertFalse(FlowCutColorMath.isLightColor(0xFF0251C0.toInt()))
    }
}
