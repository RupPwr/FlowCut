package com.flowcut.app.ui

import com.flowcut.app.engine.AspectRatioMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipCropMathTest {

    @Test
    fun normalizeAngleDeg_wrapsArbitraryDegreesIntoSignedRange() {
        assertEquals(0f, ClipCropMath.normalizeAngleDeg(0f), 0.0001f)
        assertEquals(0f, ClipCropMath.normalizeAngleDeg(360f), 0.0001f)
        assertEquals(0f, ClipCropMath.normalizeAngleDeg(-360f), 0.0001f)
        assertEquals(90f, ClipCropMath.normalizeAngleDeg(90f), 0.0001f)
        assertEquals(-90f, ClipCropMath.normalizeAngleDeg(270f), 0.0001f)
        assertEquals(90f, ClipCropMath.normalizeAngleDeg(-270f), 0.0001f)
        assertEquals(180f, ClipCropMath.normalizeAngleDeg(180f), 0.0001f)
        assertEquals(-180f, ClipCropMath.normalizeAngleDeg(-180f), 0.0001f)
        assertEquals(0f, ClipCropMath.normalizeAngleDeg(Float.NaN), 0.0001f)
        assertEquals(0f, ClipCropMath.normalizeAngleDeg(Float.POSITIVE_INFINITY), 0.0001f)
    }

    @Test
    fun applyDragDelta_draggingLeftRotatesClockwiseAndClampsBounds() {
        // 7 px per degree: dragging left by 35 px advances angle by +5.0°
        val clockwise = ClipCropMath.applyDragDelta(0f, dragDeltaPx = -35f, pxPerDegree = 7f)
        assertEquals(5f, clockwise, 0.001f)

        // Dragging right by 14 px moves counter-clockwise by -2.0°
        val counterClockwise = ClipCropMath.applyDragDelta(5f, dragDeltaPx = 14f, pxPerDegree = 7f)
        assertEquals(3f, counterClockwise, 0.001f)

        // Clamped strictly to [-180°, +180°]
        val upper = ClipCropMath.applyDragDelta(175f, dragDeltaPx = -200f, pxPerDegree = 7f)
        assertEquals(180f, upper, 0.001f)

        val lower = ClipCropMath.applyDragDelta(-175f, dragDeltaPx = 200f, pxPerDegree = 7f)
        assertEquals(-180f, lower, 0.001f)
    }

    @Test
    fun snapAndRoundAngle_snapsGentlyAtCardinalsAndPreservesFineTenthDegreePrecision() {
        val (zeroSnap, zeroDidSnap) = ClipCropMath.snapAndRoundAngle(0.32f)
        assertEquals(0f, zeroSnap, 0.0001f)
        assertTrue(zeroDidSnap)

        val (ninetySnap, ninetyDidSnap) = ClipCropMath.snapAndRoundAngle(-89.6f)
        assertEquals(-90f, ninetySnap, 0.0001f)
        assertTrue(ninetyDidSnap)

        val (fineAngle, fineDidSnap) = ClipCropMath.snapAndRoundAngle(12.34f)
        assertEquals(12.3f, fineAngle, 0.0001f)
        assertFalse(fineDidSnap)

        val (noSnap, didSnapDisabled) = ClipCropMath.snapAndRoundAngle(0.32f, enableCardinalSnap = false)
        assertEquals(0.3f, noSnap, 0.0001f)
        assertFalse(didSnapDisabled)
    }

    @Test
    fun nudgeAngle_stepsPreciselyAndClampsWithinRange() {
        assertEquals(1.0f, ClipCropMath.nudgeAngle(0f, 1f), 0.0001f)
        assertEquals(-1.0f, ClipCropMath.nudgeAngle(0f, -1f), 0.0001f)
        assertEquals(13.5f, ClipCropMath.nudgeAngle(12.5f, 1f), 0.0001f)
        assertEquals(180f, ClipCropMath.nudgeAngle(179.6f, 1f), 0.0001f)
        assertEquals(-180f, ClipCropMath.nudgeAngle(-179.6f, -1f), 0.0001f)
    }

    @Test
    fun formatAngle_formatsZeroPositiveAndNegativeConsistently() {
        assertEquals("0.0°", ClipCropMath.formatAngle(0f))
        assertEquals("0.0°", ClipCropMath.formatAngle(-0.02f))
        assertEquals("+14.5°", ClipCropMath.formatAngle(14.5f))
        assertEquals("-8.2°", ClipCropMath.formatAngle(-8.24f))
        assertEquals("+90.0°", ClipCropMath.formatAngle(90f))
    }

    @Test
    fun aspectRatioMetadata_coversAllSupportedAspectRatioModes() {
        val entries = AspectRatioMode.entries
        assertTrue(entries.size >= 13)
        for (mode in entries) {
            assertTrue(ClipCropMath.subtitleForAspectRatio(mode).isNotBlank())
            assertTrue(ClipCropMath.frameAspectForIcon(mode) > 0f)
        }
    }

    @Test
    fun isModified_detectsRatioOrRotationChanges() {
        assertFalse(ClipCropMath.isModified(AspectRatioMode.ORIGINAL, 0f))
        assertTrue(ClipCropMath.isModified(AspectRatioMode.RATIO_16_9, 0f))
        assertTrue(ClipCropMath.isModified(AspectRatioMode.ORIGINAL, 1.2f))
        assertTrue(ClipCropMath.isModified(AspectRatioMode.RATIO_1_1, -15f))
    }
}
