package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowCutSliderMathTest {

    @Test
    fun valueToFraction_handlesStandardAndBipolarRanges() {
        assertEquals(0f, FlowCutSliderMath.valueToFraction(0f, 0f..1f), 0.0001f)
        assertEquals(0.72f, FlowCutSliderMath.valueToFraction(0.72f, 0f..1f), 0.0001f)
        assertEquals(1f, FlowCutSliderMath.valueToFraction(1f, 0f..1f), 0.0001f)

        // Bipolar range (-50..50)
        assertEquals(0.5f, FlowCutSliderMath.valueToFraction(0f, -50f..50f), 0.0001f)
        assertEquals(0f, FlowCutSliderMath.valueToFraction(-80f, -50f..50f), 0.0001f)
        assertEquals(1f, FlowCutSliderMath.valueToFraction(80f, -50f..50f), 0.0001f)
    }

    @Test
    fun fractionToValue_handlesContinuousAndDiscreteSteps() {
        // Continuous
        assertEquals(0.72f, FlowCutSliderMath.fractionToValue(0.72f, 0f..1f, steps = 0), 0.0001f)
        assertEquals(1.0f, FlowCutSliderMath.fractionToValue(0.5f, 0f..2f, steps = 0), 0.0001f)

        // Discrete steps = 3 -> 4 intervals -> 5 positions (0, 1, 2, 3, 4)
        assertEquals(0f, FlowCutSliderMath.fractionToValue(0.10f, 0f..4f, steps = 3), 0.0001f)
        assertEquals(1f, FlowCutSliderMath.fractionToValue(0.24f, 0f..4f, steps = 3), 0.0001f)
        assertEquals(2f, FlowCutSliderMath.fractionToValue(0.51f, 0f..4f, steps = 3), 0.0001f)
        assertEquals(3f, FlowCutSliderMath.fractionToValue(0.76f, 0f..4f, steps = 3), 0.0001f)
        assertEquals(4f, FlowCutSliderMath.fractionToValue(0.95f, 0f..4f, steps = 3), 0.0001f)
    }

    @Test
    fun positionToFraction_and_positionToValue_clampAndSnapCorrectly() {
        assertEquals(0f, FlowCutSliderMath.positionToFraction(-50f, 20f, 220f), 0.0001f)
        assertEquals(0.5f, FlowCutSliderMath.positionToFraction(120f, 20f, 220f), 0.0001f)
        assertEquals(1f, FlowCutSliderMath.positionToFraction(500f, 20f, 220f), 0.0001f)
        assertEquals(0.25f, FlowCutSliderMath.positionToFraction(68f, 20f, 220f, steps = 3), 0.0001f)

        assertEquals(0f, FlowCutSliderMath.positionToValue(-50f, 20f, 220f, 0f..100f), 0.0001f)
        assertEquals(50f, FlowCutSliderMath.positionToValue(120f, 20f, 220f, 0f..100f), 0.0001f)
        assertEquals(100f, FlowCutSliderMath.positionToValue(500f, 20f, 220f, 0f..100f), 0.0001f)
    }

    @Test
    fun bubbleOffsetX_centersAndClampsWithinContainerBounds() {
        // Near left edge: clamped to 0
        assertEquals(0f, FlowCutSliderMath.bubbleOffsetX(10f, 60f, 300f), 0.0001f)
        // Middle: centered directly above thumb
        assertEquals(120f, FlowCutSliderMath.bubbleOffsetX(150f, 60f, 300f), 0.0001f)
        // Near right edge: clamped to containerWidth - bubbleWidth
        assertEquals(240f, FlowCutSliderMath.bubbleOffsetX(295f, 60f, 300f), 0.0001f)
    }

    @Test
    fun computePopupOrigin_placesOverlayAboveSliderAndClampsScreenEdges() {
        // Standard placement with full shadow padding
        val standard = FlowCutSliderMath.computePopupOrigin(
            anchorLeft = 48,
            anchorTop = 500,
            popupHeightPx = 46, // 30 bubble + 2 * 8 shadowPad
            shadowPadPx = 8,
            gapPx = 4
        )
        assertEquals(40, standard.originX)
        assertEquals(458, standard.originY) // 500 - 4 - 46 + 8 = 458 -> pill bottom at 458 + 38 = 496 (gap = 4)
        assertEquals(8, standard.anchorOffsetInPopupX)

        // Flush with left screen edge: originX clamped to 0, anchorOffsetInPopupX compensates cleanly
        val flushLeft = FlowCutSliderMath.computePopupOrigin(
            anchorLeft = 3,
            anchorTop = 500,
            popupHeightPx = 46,
            shadowPadPx = 8,
            gapPx = 4
        )
        assertEquals(0, flushLeft.originX)
        assertEquals(3, flushLeft.anchorOffsetInPopupX)

        // Near top screen edge: originY clamped to 0 so overlay stays on-screen
        val nearTop = FlowCutSliderMath.computePopupOrigin(
            anchorLeft = 48,
            anchorTop = 10,
            popupHeightPx = 46,
            shadowPadPx = 8,
            gapPx = 4
        )
        assertEquals(0, nearTop.originY)
    }

    @Test
    fun shouldEmitValue_filtersMicroJitterWhileAllowingStepsAndEndpoints() {
        // First emission (NaN lastEmitted) always emits
        assertTrue(FlowCutSliderMath.shouldEmitValue(0.5f, Float.NaN, 0f..1f))
        // Identical value suppressed
        assertFalse(FlowCutSliderMath.shouldEmitValue(0.5f, 0.5f, 0f..1f))
        // Sub-epsilon digitizer jitter (< 0.05% of range) suppressed
        assertFalse(FlowCutSliderMath.shouldEmitValue(0.5002f, 0.5f, 0f..1f))
        // Meaningful delta emitted
        assertTrue(FlowCutSliderMath.shouldEmitValue(0.501f, 0.5f, 0f..1f))
        // Exact endpoints always emitted even from within epsilon
        assertTrue(FlowCutSliderMath.shouldEmitValue(0f, 0.0002f, 0f..1f))
        assertTrue(FlowCutSliderMath.shouldEmitValue(1f, 0.9998f, 0f..1f))
        // Discrete steps always emit when step value changes
        assertTrue(FlowCutSliderMath.shouldEmitValue(0.25f, 0.0f, 0f..1f, steps = 3))
        assertFalse(FlowCutSliderMath.shouldEmitValue(0.25f, 0.25f, 0f..1f, steps = 3))
    }

    @Test
    fun defaultFormatValue_formatsPercentIntegerAndDecimalRangesCleanly() {
        assertEquals("72", FlowCutSliderMath.defaultFormatValue(0.72f, 0f..1f))
        assertEquals("0", FlowCutSliderMath.defaultFormatValue(0f, 0f..1f))
        assertEquals("100", FlowCutSliderMath.defaultFormatValue(1f, 0f..1f))
        assertEquals("-25", FlowCutSliderMath.defaultFormatValue(-25.2f, -50f..50f))
        assertEquals("1.5", FlowCutSliderMath.defaultFormatValue(1.5f, 0.2f..4.0f))
        assertEquals("2", FlowCutSliderMath.defaultFormatValue(2.0f, 0.2f..4.0f))
    }
}
