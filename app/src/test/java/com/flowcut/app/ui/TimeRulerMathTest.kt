package com.flowcut.app.ui

import com.flowcut.app.ui.timeline.TimeRulerMath
import com.flowcut.app.ui.timeline.TimelineZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class TimeRulerMathTest {

    @Test
    fun noLabelOverlapAcrossEntireZoomRangeDensitiesAndFontScales() {
        val densities = floatArrayOf(1f, 2f, 3f, 4f)
        val fontScales = floatArrayOf(1f, 1.3f, 1.75f, 2.0f)

        // Sweep logarithmically from ultra zoomed-out (0.01 dp/s) through MIN..MAX zoom (0.4..400 dp/s)
        var dpPerSec = 0.01
        while (dpPerSec <= TimelineZoomState.MAX_DP_PER_SECOND) {
            for (density in densities) {
                val pxPerSec = dpPerSec * density
                for (fontScale in fontScales) {
                    // Worst-case 9sp "888:88" width ~36dp * fontScale
                    val sampleLabelWidthPx = 36f * density * fontScale
                    val minSpacingPx = TimeRulerMath.minLabelSpacingPx(density, sampleLabelWidthPx)
                    val stepSec = TimeRulerMath.computeMajorStepSec(pxPerSec, minSpacingPx)

                    val actualSpacingPx = stepSec * pxPerSec
                    assertTrue(
                        "Labels overlap at dpPerSec=$dpPerSec density=$density fontScale=$fontScale: " +
                            "step=${stepSec}s actualSpacingPx=$actualSpacingPx < minSpacingPx=$minSpacingPx",
                        actualSpacingPx + 1e-6 >= minSpacingPx
                    )

                    val gapPx = actualSpacingPx - sampleLabelWidthPx
                    val expectedMinGapPx = TimeRulerMath.LABEL_HORIZONTAL_GAP_DP * density
                    assertTrue(
                        "Insufficient clear gap between labels at dpPerSec=$dpPerSec: gapPx=$gapPx < $expectedMinGapPx",
                        gapPx + 1e-3 >= expectedMinGapPx
                    )
                }
            }
            dpPerSec *= 1.25
        }
    }

    @Test
    fun zoomOutPastTenSecondsExpandsToCleanIntervalsInsteadOfCappingAtTen() {
        val density = 3f
        val sampleLabelWidthPx = 27f * density // ~"88:88" at 9sp
        val minSpacingPx = TimeRulerMath.minLabelSpacingPx(density, sampleLabelWidthPx)

        // Default zoom (75 dp/s) -> 1s
        assertEquals(1L, TimeRulerMath.computeMajorStepSec(75.0 * density, minSpacingPx))
        // Mid zoom-out (30 dp/s) -> 2s
        assertEquals(2L, TimeRulerMath.computeMajorStepSec(30.0 * density, minSpacingPx))
        // 12 dp/s -> 5s
        assertEquals(5L, TimeRulerMath.computeMajorStepSec(12.0 * density, minSpacingPx))
        // 6 dp/s -> 10s
        assertEquals(10L, TimeRulerMath.computeMajorStepSec(6.0 * density, minSpacingPx))
        // 4 dp/s -> 10s would only be 40dp (< 52dp), must bump to 15s (60dp)
        assertEquals(15L, TimeRulerMath.computeMajorStepSec(4.0 * density, minSpacingPx))
        // 2 dp/s -> 30s (60dp)
        assertEquals(30L, TimeRulerMath.computeMajorStepSec(2.0 * density, minSpacingPx))
        // 1 dp/s -> 60s / 1:00 (60dp)
        assertEquals(60L, TimeRulerMath.computeMajorStepSec(1.0 * density, minSpacingPx))
        // 0.5 dp/s -> 120s / 2:00 (60dp)
        assertEquals(120L, TimeRulerMath.computeMajorStepSec(0.5 * density, minSpacingPx))
        // Minimum zoom (0.4 dp/s) -> 300s / 5:00 (120dp, never stuck at 10s!)
        assertEquals(
            300L,
            TimeRulerMath.computeMajorStepSec(TimelineZoomState.MIN_DP_PER_SECOND * density, minSpacingPx)
        )
    }

    @Test
    fun subdivisionsDivideMajorStepExactlyInMicrosecondsAndRespectMinTickSpacing() {
        val density = 3f
        val minTickSpacingPx = TimeRulerMath.MIN_MINOR_TICK_SPACING_DP * density
        val sampleLabelWidthPx = 27f * density
        val minLabelSpacingPx = TimeRulerMath.minLabelSpacingPx(density, sampleLabelWidthPx)

        val testDpPerSecValues = doubleArrayOf(
            400.0, 200.0, 75.0, 30.0, 15.0, 8.0, 4.0, 2.0, 1.0, 0.5, 0.4, 0.1, 0.02, 0.005
        )
        for (dpPerSec in testDpPerSecValues) {
            val pxPerSec = dpPerSec * density
            val majorStepSec = TimeRulerMath.computeMajorStepSec(pxPerSec, minLabelSpacingPx)
            val subDivs = TimeRulerMath.computeSubDivisions(majorStepSec, pxPerSec, minTickSpacingPx)

            assertTrue("subDivisions must be >= 1", subDivs >= 1)

            val majorStepUs = TimeUnit.SECONDS.toMicros(majorStepSec)
            assertEquals(
                "majorStepUs ($majorStepUs) must divide evenly by subDivs ($subDivs) for exact marker alignment",
                0L,
                majorStepUs % subDivs
            )

            if (subDivs > 1) {
                val tickSpacingPx = (majorStepSec * pxPerSec) / subDivs
                assertTrue(
                    "Minor ticks too dense at dpPerSec=$dpPerSec: tickSpacingPx=$tickSpacingPx < $minTickSpacingPx",
                    tickSpacingPx + 1e-6 >= minTickSpacingPx
                )
            }
        }
    }

    @Test
    fun firstMajorSecAlignsToMajorStepAndHandlesBoundaries() {
        assertEquals(0L, TimeRulerMath.firstMajorSec(-5L, 30L))
        assertEquals(0L, TimeRulerMath.firstMajorSec(0L, 30L))
        assertEquals(0L, TimeRulerMath.firstMajorSec(29L, 30L))
        assertEquals(30L, TimeRulerMath.firstMajorSec(30L, 30L))
        assertEquals(30L, TimeRulerMath.firstMajorSec(45L, 30L))
        assertEquals(300L, TimeRulerMath.firstMajorSec(599L, 300L))
        assertEquals(600L, TimeRulerMath.firstMajorSec(600L, 300L))
    }

    @Test
    fun extremeZoomOutAndInvalidInputsAreHandledSafely() {
        // Invalid pxPerSec -> safe default
        assertEquals(10L, TimeRulerMath.computeMajorStepSec(0.0, 150f))
        assertEquals(10L, TimeRulerMath.computeMajorStepSec(-5.0, 150f))
        assertEquals(10L, TimeRulerMath.computeMajorStepSec(Double.NaN, 150f))
        assertEquals(10L, TimeRulerMath.computeMajorStepSec(Double.POSITIVE_INFINITY, 150f))

        // Extreme zoom out beyond 1 hour snaps cleanly to whole-hour multiples
        val step = TimeRulerMath.computeMajorStepSec(pxPerSec = 0.01, minLabelSpacingPx = 100f)
        assertEquals(0L, step % 3600L)
        assertTrue(step * 0.01 >= 100.0)
    }
}
