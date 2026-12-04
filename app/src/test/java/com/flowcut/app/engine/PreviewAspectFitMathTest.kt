package com.flowcut.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PreviewAspectFitMathTest {

    @Test
    fun computeCanvasBoxSize_fitsAll13AspectRatioModesWithoutOverflowOrAspectDrift() {
        val containers = listOf(
            360f to 420f,  // Tall phone preview container
            400f to 260f,  // Wide preview container when bottom sheet is open
            800f to 800f   // Square tablet container
        )
        for ((cw, ch) in containers) {
            for (mode in AspectRatioMode.entries) {
                val aspect = if (mode == AspectRatioMode.ORIGINAL) 9f / 16f else mode.aspect
                val box = PreviewAspectFitMath.computeCanvasBoxSize(cw, ch, aspect)
                assertTrue("Width must fit container ($mode): ${box.width} <= $cw", box.width <= cw + 0.001f)
                assertTrue("Height must fit container ($mode): ${box.height} <= $ch", box.height <= ch + 0.001f)
                assertTrue("Box must touch at least one container axis ($mode)",
                    abs(box.width - cw) < 0.01f || abs(box.height - ch) < 0.01f)
                assertEquals("Aspect must match target ($mode)", aspect, box.width / box.height, 0.002f)
            }
        }
    }

    @Test
    fun computePreviewBufferSize_producesEvenDimensionsWithMinimalAspectError() {
        for (mode in AspectRatioMode.entries) {
            val aspect = if (mode == AspectRatioMode.ORIGINAL) 1080f / 1920f else mode.aspect
            val buf = PreviewAspectFitMath.computePreviewBufferSize(aspect, shortSidePx = 720)
            assertEquals("Buffer width must be even ($mode)", 0, buf.width % 2)
            assertEquals("Buffer height must be even ($mode)", 0, buf.height % 2)
            val actualAspect = buf.width.toFloat() / buf.height.toFloat()
            val relErr = abs(actualAspect - aspect) / aspect
            assertTrue("Buffer aspect error too high for $mode: $relErr", relErr < 0.003f)
        }
    }

    @Test
    fun shouldSnapCoverMicroMismatch_absorbsMacroblockPaddingWithoutCroppingDifferentRatios() {
        // 1080x1904 (16px padded portrait) on 9:16 canvas -> 0.84% diff => snap edge-to-edge
        assertTrue(PreviewAspectFitMath.shouldSnapCoverMicroMismatch(1080f / 1904f, 9f / 16f))
        // 848x480 (16px padded landscape) on 16:9 canvas -> 0.62% diff => snap edge-to-edge
        assertTrue(PreviewAspectFitMath.shouldSnapCoverMicroMismatch(848f / 480f, 16f / 9f))
        // Portrait video rotated 90 degrees on 16:9 canvas => snap edge-to-edge
        assertTrue(PreviewAspectFitMath.shouldSnapCoverMicroMismatch(9f / 16f, 16f / 9f, rotationDeg = 90f))
        // Non-cardinal rotation does NOT snap cover
        assertFalse(PreviewAspectFitMath.shouldSnapCoverMicroMismatch(9f / 16f, 9f / 16f, rotationDeg = 12f))
        // Genuinely different ratios (4:3 on 16:9 = 25% diff, 16:9 on 9:16) do NOT snap cover
        assertFalse(PreviewAspectFitMath.shouldSnapCoverMicroMismatch(4f / 3f, 16f / 9f))
        assertFalse(PreviewAspectFitMath.shouldSnapCoverMicroMismatch(16f / 9f, 9f / 16f))
        assertFalse(PreviewAspectFitMath.shouldSnapCoverMicroMismatch(1f, 9f / 16f))
    }

    @Test
    fun previewRenderer_matchingAndPaddedClipsCoverCanvasWithNoAutoBlurOrScissorClip() {
        val paddedPortraitTransform = ClipTransform.DEFAULT
        val canvasAspect = 9f / 16f
        val videoAspect = PreviewRenderer.computeVideoAspect(1080, 1904, paddedPortraitTransform)

        assertFalse(
            "Padded 1080x1904 clip on 9:16 canvas should NOT trigger auto-blur bars",
            PreviewRenderer.shouldUseAutoBlurBackground(0, paddedPortraitTransform, videoAspect, canvasAspect)
        )
        assertTrue(
            "Padded 1080x1904 clip on 9:16 canvas should cover full canvas",
            PreviewRenderer.isForegroundCoveringCanvas(paddedPortraitTransform, 1080, 1904, canvasAspect)
        )

        val scissor = IntArray(4)
        val needsScissor = PreviewRenderer.computeScissorRect(
            width = 720,
            height = 1280,
            transform = paddedPortraitTransform,
            displayWidth = 1080,
            displayHeight = 1904,
            out = scissor,
            canvasAspect = canvasAspect
        )
        assertFalse("Full-covering clip should not clip edges via scissor", needsScissor)
    }

    @Test
    fun previewRenderer_distinctAspectRatioStillEnablesAutoBlurAndCentersCleanly() {
        val landscapeOnPortrait = ClipTransform.DEFAULT
        val canvasAspect = 9f / 16f
        val videoAspect = PreviewRenderer.computeVideoAspect(1920, 1080, landscapeOnPortrait)

        assertTrue(
            PreviewRenderer.shouldUseAutoBlurBackground(0, landscapeOnPortrait, videoAspect, canvasAspect)
        )
        assertFalse(
            PreviewRenderer.isForegroundCoveringCanvas(landscapeOnPortrait, 1920, 1080, canvasAspect)
        )

        val scissor = IntArray(4)
        val needsScissor = PreviewRenderer.computeScissorRect(
            width = 720,
            height = 1280,
            transform = landscapeOnPortrait,
            displayWidth = 1920,
            displayHeight = 1080,
            out = scissor,
            canvasAspect = canvasAspect
        )
        assertTrue(needsScissor)
        // Landscape 16:9 inside 720x1280 => full width 720, centered vertically (height = 405)
        assertEquals(0, scissor[0])
        assertEquals(720, scissor[2])
        assertTrue("Centered scissor height should be >= 405px with ceiling rounding", scissor[3] >= 405)
    }
}
