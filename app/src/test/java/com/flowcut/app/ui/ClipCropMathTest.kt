package com.flowcut.app.ui

import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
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
    fun applySmoothCardinalSnap_preservesContinuousPrecisionOutsideCardinalMagnet() {
        val (smooth, didSnap) = ClipCropMath.applySmoothCardinalSnap(12.347f)
        assertEquals(12.347f, smooth, 0.0001f)
        assertFalse(didSnap)

        val (snappedZero, didSnapZero) = ClipCropMath.applySmoothCardinalSnap(-0.42f)
        assertEquals(0f, snappedZero, 0.0001f)
        assertTrue(didSnapZero)

        val (snappedNinety, didSnapNinety) = ClipCropMath.applySmoothCardinalSnap(90.4f)
        assertEquals(90f, snappedNinety, 0.0001f)
        assertTrue(didSnapNinety)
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

    @Test
    fun computeCenteredCropFraction_cropsHorizontallyOrVerticallyWithoutDistortingSource() {
        // ORIGINAL never crops source frame
        val (origW, origH) = ClipCropMath.computeCenteredCropFraction(1920, 1080, AspectRatioMode.ORIGINAL)
        assertEquals(1.0f, origW, 0.0001f)
        assertEquals(1.0f, origH, 0.0001f)

        // 16:9 landscape video cropped to 1:1 square trims left/right only (cropW = 9/16, cropH = 1)
        val (sqFromLandW, sqFromLandH) = ClipCropMath.computeCenteredCropFraction(1920, 1080, AspectRatioMode.RATIO_1_1)
        assertEquals(9f / 16f, sqFromLandW, 0.0005f)
        assertEquals(1.0f, sqFromLandH, 0.0001f)

        // 9:16 portrait video cropped to 1:1 square trims top/bottom only (cropW = 1, cropH = 9/16)
        val (sqFromPortW, sqFromPortH) = ClipCropMath.computeCenteredCropFraction(1080, 1920, AspectRatioMode.RATIO_1_1)
        assertEquals(1.0f, sqFromPortW, 0.0001f)
        assertEquals(9f / 16f, sqFromPortH, 0.0005f)

        // 9:16 portrait video cropped to 16:9 trims top/bottom (cropW = 1, cropH = (9/16)/(16/9) = 81/256)
        val (landFromPortW, landFromPortH) = ClipCropMath.computeCenteredCropFraction(1080, 1920, AspectRatioMode.RATIO_16_9)
        assertEquals(1.0f, landFromPortW, 0.0001f)
        assertEquals(81f / 256f, landFromPortH, 0.0005f)

        // 16:9 landscape video cropped to 9:16 trims left/right (cropW = 81/256, cropH = 1)
        val (portFromLandW, portFromLandH) = ClipCropMath.computeCenteredCropFraction(1920, 1080, AspectRatioMode.RATIO_9_16)
        assertEquals(81f / 256f, portFromLandW, 0.0005f)
        assertEquals(1.0f, portFromLandH, 0.0001f)
    }

    @Test
    fun computeVideoAspect_matchesSelectedPerClipCropAspectForAllModes() {
        for (mode in AspectRatioMode.entries) {
            val transform = ClipTransform(cropAspectMode = mode)
            val effectiveLandscape = PreviewRenderer.computeVideoAspect(1920, 1080, transform)
            val effectivePortrait = PreviewRenderer.computeVideoAspect(1080, 1920, transform)

            if (mode == AspectRatioMode.ORIGINAL) {
                assertEquals(16f / 9f, effectiveLandscape, 0.001f)
                assertEquals(9f / 16f, effectivePortrait, 0.001f)
            } else {
                val expected = PreviewRenderer.resolveTargetCropAspect(mode)
                assertEquals("Landscape clip cropped to ${mode.label}", expected, effectiveLandscape, 0.002f)
                assertEquals("Portrait clip cropped to ${mode.label}", expected, effectivePortrait, 0.002f)
            }
        }
    }

    @Test
    fun clipTransformDraft_roundTripsPerClipCropAspectMode() {
        val original = ClipTransform(
            rotationDeg = -14.5f,
            isFlippedH = true,
            scale = 1.25f,
            panX = 0.1f,
            panY = -0.05f,
            opacity = 0.9f,
            cropAspectMode = AspectRatioMode.RATIO_4_5,
            customCropEnabled = true,
            cropLeft = 0.12f,
            cropTop = 0.08f,
            cropRight = 0.86f,
            cropBottom = 0.92f
        )
        val restored = original.toDraft().toDomain()
        assertEquals(original, restored)
        assertTrue(restored.hasActiveCustomCrop)
    }

    @Test
    fun clampCustomCropRect_enforcesNormalizedBoundsAndMinimumSpan() {
        val collapsed = ClipCropMath.clampCustomCropRect(0.6f, 0.7f, 0.62f, 0.71f)
        assertTrue(collapsed.width >= ClipCropMath.MIN_CUSTOM_CROP_SPAN - 0.0001f)
        assertTrue(collapsed.height >= ClipCropMath.MIN_CUSTOM_CROP_SPAN - 0.0001f)
        assertTrue(collapsed.left in 0f..1f && collapsed.right in 0f..1f)
        assertTrue(collapsed.top in 0f..1f && collapsed.bottom in 0f..1f)

        val nonFinite = ClipCropMath.clampCustomCropRect(Float.NaN, -5f, Float.POSITIVE_INFINITY, 2f)
        assertEquals(0f, nonFinite.left, 0.0001f)
        assertEquals(0f, nonFinite.top, 0.0001f)
        assertEquals(1f, nonFinite.right, 0.0001f)
        assertEquals(1f, nonFinite.bottom, 0.0001f)
    }

    @Test
    fun customCropHandles_hitTestAndDragCornersEdgesAndInterior() {
        val rect = ClipCropMath.CustomCropRect(0.2f, 0.2f, 0.8f, 0.8f)

        assertEquals(
            ClipCropMath.CustomCropHandle.TOP_LEFT,
            ClipCropMath.hitTestCustomCropHandle(0.21f, 0.19f, rect)
        )
        assertEquals(
            ClipCropMath.CustomCropHandle.BOTTOM_RIGHT,
            ClipCropMath.hitTestCustomCropHandle(0.79f, 0.81f, rect)
        )
        assertEquals(
            ClipCropMath.CustomCropHandle.LEFT,
            ClipCropMath.hitTestCustomCropHandle(0.2f, 0.5f, rect)
        )
        assertEquals(
            ClipCropMath.CustomCropHandle.MOVE,
            ClipCropMath.hitTestCustomCropHandle(0.5f, 0.5f, rect)
        )
        assertEquals(
            ClipCropMath.CustomCropHandle.NONE,
            ClipCropMath.hitTestCustomCropHandle(0.01f, 0.01f, rect)
        )

        val resized = ClipCropMath.dragCustomCropHandle(
            rect,
            ClipCropMath.CustomCropHandle.TOP_LEFT,
            deltaNormX = 0.1f,
            deltaNormY = 0.05f
        )
        assertEquals(0.3f, resized.left, 0.0001f)
        assertEquals(0.25f, resized.top, 0.0001f)
        assertEquals(0.8f, resized.right, 0.0001f)
        assertEquals(0.8f, resized.bottom, 0.0001f)

        // Interior move preserves exact width & height while clamping to [0, 1]
        val moved = ClipCropMath.dragCustomCropHandle(
            rect,
            ClipCropMath.CustomCropHandle.MOVE,
            deltaNormX = 0.5f,
            deltaNormY = -0.5f
        )
        assertEquals(0.4f, moved.left, 0.0001f)
        assertEquals(1.0f, moved.right, 0.0001f)
        assertEquals(0.0f, moved.top, 0.0001f)
        assertEquals(0.6f, moved.bottom, 0.0001f)
    }

    @Test
    fun initialCustomCropRectForMode_andComputeVideoAspect_honorCustomRect() {
        val seededSquare = ClipCropMath.initialCustomCropRectForMode(1920, 1080, AspectRatioMode.RATIO_1_1)
        assertEquals(9f / 16f, seededSquare.width, 0.001f)
        assertEquals(1.0f, seededSquare.height, 0.001f)

        val customTransform = ClipTransform(
            customCropEnabled = true,
            cropLeft = 0.25f,
            cropTop = 0.0f,
            cropRight = 0.75f,
            cropBottom = 1.0f
        )
        // Half-width crop of 1920x1080 => 960x1080 = 8:9 aspect
        val customAspect = PreviewRenderer.computeVideoAspect(1920, 1080, customTransform)
        assertEquals(960f / 1080f, customAspect, 0.002f)

        assertTrue(
            ClipCropMath.isModified(
                selectedMode = AspectRatioMode.ORIGINAL,
                rotationDeg = 0f,
                customCropEnabled = true,
                customRect = ClipCropMath.CustomCropRect(0.1f, 0f, 0.9f, 1f)
            )
        )
        assertFalse(
            ClipCropMath.isModified(
                selectedMode = AspectRatioMode.ORIGINAL,
                rotationDeg = 0f,
                customCropEnabled = true,
                customRect = ClipCropMath.CustomCropRect.FULL
            )
        )
    }

    @Test
    fun previewVideoQuad_fitsClipInsideCanvasAndRoundTripsRotatedFlippedCoords() {
        // At 0°, a 16:9 clip inside a 16:9 canvas (1080 x 607.5) fills the canvas edge-to-edge
        val unrotated = ClipCropMath.computePreviewVideoQuad(
            containerWidthPx = 1080f,
            containerHeightPx = 1080f,
            targetCanvasAspect = 16f / 9f,
            clipDisplayWidth = 1920,
            clipDisplayHeight = 1080,
            rotationDeg = 0f,
            isFlippedH = false
        )
        assertTrue(unrotated.isValid)
        assertEquals(540f, unrotated.centerX, 0.01f)
        assertEquals(540f, unrotated.centerY, 0.01f)
        assertEquals(1080f, unrotated.width, 0.5f)
        assertEquals(607.5f, unrotated.height, 0.5f)

        // At 35° rotation, PreviewRenderer shrinks the quad so all 4 rotated corners stay within canvas bounds
        val rotated = ClipCropMath.computePreviewVideoQuad(
            containerWidthPx = 1080f,
            containerHeightPx = 1080f,
            targetCanvasAspect = 16f / 9f,
            clipDisplayWidth = 1920,
            clipDisplayHeight = 1080,
            rotationDeg = 35f,
            isFlippedH = true
        )
        assertTrue(rotated.isValid)
        assertTrue(rotated.width < unrotated.width)
        val canvasTop = 540f - 607.5f * 0.5f
        val canvasBottom = 540f + 607.5f * 0.5f
        for ((cx, cy) in listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f)) {
            val (sx, sy) = ClipCropMath.normToScreen(cx, cy, rotated)
            assertTrue("Corner X=$sx inside [0, 1080]", sx in -0.5f..1080.5f)
            assertTrue("Corner Y=$sy inside [$canvasTop, $canvasBottom]", sy in (canvasTop - 0.5f)..(canvasBottom + 0.5f))
        }

        val testPoints = listOf(0f to 0f, 1f to 0f, 0.25f to 0.75f, 0.8f to 0.3f, 0.5f to 0.5f)
        for (angle in listOf(0f, 35f, -90f, 180f)) {
            for (flipped in listOf(false, true)) {
                val q = ClipCropMath.computePreviewVideoQuad(
                    containerWidthPx = 1080f,
                    containerHeightPx = 1080f,
                    targetCanvasAspect = 16f / 9f,
                    clipDisplayWidth = 1920,
                    clipDisplayHeight = 1080,
                    rotationDeg = angle,
                    isFlippedH = flipped
                )
                for ((nx, ny) in testPoints) {
                    val (sx, sy) = ClipCropMath.normToScreen(nx, ny, q)
                    val (rx, ry) = ClipCropMath.screenToNorm(sx, sy, q)
                    assertEquals("Round-trip X for angle=$angle flipped=$flipped", nx, rx, 0.001f)
                    assertEquals("Round-trip Y for angle=$angle flipped=$flipped", ny, ry, 0.001f)
                }
            }
        }
    }

    @Test
    fun previewCropHitTestAndPinchResize_handleCornersEdgesInteriorAndBounds() {
        val quad = ClipCropMath.computePreviewVideoQuad(
            containerWidthPx = 1000f,
            containerHeightPx = 1000f,
            targetCanvasAspect = 1f,
            clipDisplayWidth = 1000,
            clipDisplayHeight = 1000,
            rotationDeg = 20f,
            isFlippedH = false
        )
        val rect = ClipCropMath.CustomCropRect(0.2f, 0.25f, 0.8f, 0.75f)

        val (tlX, tlY) = ClipCropMath.normToScreen(rect.left, rect.top, quad)
        assertEquals(
            ClipCropMath.CustomCropHandle.TOP_LEFT,
            ClipCropMath.hitTestPreviewCropHandlePx(tlX + 4f, tlY - 4f, rect, quad, 32f, 20f)
        )

        val (rightMidX, rightMidY) = ClipCropMath.normToScreen(rect.right, 0.5f, quad)
        assertEquals(
            ClipCropMath.CustomCropHandle.RIGHT,
            ClipCropMath.hitTestPreviewCropHandlePx(rightMidX, rightMidY, rect, quad, 32f, 20f)
        )

        val (centerX, centerY) = ClipCropMath.normToScreen(0.5f, 0.5f, quad)
        assertEquals(
            ClipCropMath.CustomCropHandle.MOVE,
            ClipCropMath.hitTestPreviewCropHandlePx(centerX, centerY, rect, quad, 32f, 20f)
        )

        // Screen delta maps cleanly into normalized video delta when horizontally flipped
        val flippedQuad = ClipCropMath.computePreviewVideoQuad(
            containerWidthPx = 1000f,
            containerHeightPx = 1000f,
            targetCanvasAspect = 1f,
            clipDisplayWidth = 1000,
            clipDisplayHeight = 1000,
            rotationDeg = 0f,
            isFlippedH = true
        )
        val (dx, dy) = ClipCropMath.screenDeltaToNormDelta(100f, 50f, flippedQuad)
        assertEquals(-0.1f, dx, 0.001f)
        assertEquals(0.05f, dy, 0.001f)

        // Pinch shrinks/expands around center while respecting [0, 1] and MIN_CUSTOM_CROP_SPAN
        val shrunk = ClipCropMath.pinchCustomCropRect(rect, scaleFactor = 0.5f, deltaNormX = 0f, deltaNormY = 0f)
        assertEquals(0.3f, shrunk.width, 0.001f)
        assertEquals(0.25f, shrunk.height, 0.001f)

        val tiny = ClipCropMath.pinchCustomCropRect(rect, scaleFactor = 0.05f, deltaNormX = 0f, deltaNormY = 0f)
        assertTrue(tiny.width >= ClipCropMath.MIN_CUSTOM_CROP_SPAN - 0.0001f)
        assertTrue(tiny.height >= ClipCropMath.MIN_CUSTOM_CROP_SPAN - 0.0001f)

        val expanded = ClipCropMath.pinchCustomCropRect(rect, scaleFactor = 5f, deltaNormX = 0.4f, deltaNormY = -0.3f)
        assertEquals(0f, expanded.left, 0.0001f)
        assertEquals(0f, expanded.top, 0.0001f)
        assertEquals(1f, expanded.right, 0.0001f)
        assertEquals(1f, expanded.bottom, 0.0001f)
    }
}

