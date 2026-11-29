package com.flowcut.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor

class GaussianBlurPipelineTest {

    @Test
    fun linearTaps_areNormalizedFiniteAndBoundedAcrossAllSigmas() {
        val weights = FloatArray(4)
        val offsets = FloatArray(4)
        val sigmas = floatArrayOf(0.001f, 0.1f, 0.25f, 0.5f, 0.85f, 1.2f, 1.75f, 2.25f, 3.0f)

        for (sigma in sigmas) {
            GaussianBlurMath.computeGaussian13LinearTaps(sigma, weights, offsets)

            val totalWeight = weights[0] + 2.0f * (weights[1] + weights[2] + weights[3])
            assertEquals("Weights must sum to 1.0 for sigma=$sigma", 1.0f, totalWeight, 1e-5f)

            for (i in 0 until 4) {
                assertFalse("Weight[$i] must not be NaN for sigma=$sigma", weights[i].isNaN())
                assertFalse("Offset[$i] must not be NaN for sigma=$sigma", offsets[i].isNaN())
                assertTrue("Weight[$i] must be >= 0 for sigma=$sigma", weights[i] >= 0.0f)
                assertTrue("Offset[$i] must be in [0, 6] for sigma=$sigma", offsets[i] in 0.0f..6.0f)
            }
            assertEquals(0.0f, offsets[0], 1e-6f)
            assertTrue("o1 must stay in [1, 2]", offsets[1] in 1.0f..2.0f)
            assertTrue("o2 must stay in [3, 4]", offsets[2] in 3.0f..4.0f)
            assertTrue("o3 must stay in [5, 6]", offsets[3] in 5.0f..6.0f)
        }
    }

    @Test
    fun linear7TapShader_matchesExact13TapDiscreteGaussian() {
        val n = 64
        val signal = FloatArray(n) { i ->
            when {
                i in 10..18 -> 1.0f
                i == 32 -> 1.0f
                i % 3 == 0 -> 0.7f
                else -> 0.15f
            }
        }

        val sigmas = floatArrayOf(0.5f, 1.0f, 1.6f, 2.25f)
        val weights = FloatArray(4)
        val offsets = FloatArray(4)

        for (sigma in sigmas) {
            GaussianBlurMath.computeGaussian13LinearTaps(sigma, weights, offsets)

            // Reference discrete 13-tap Gaussian
            val raw = DoubleArray(7) { k -> exp(-(k * k) / (2.0 * sigma * sigma)) }
            val norm = raw[0] + 2.0 * (1..6).sumOf { raw[it] }
            val discrete = DoubleArray(7) { k -> raw[k] / norm }

            for (x in 8 until n - 8) {
                var expected = signal[x] * discrete[0]
                for (k in 1..6) {
                    expected += (signal[x + k] + signal[x - k]) * discrete[k]
                }

                // Simulated GL_LINEAR 7-tap shader evaluation
                val actual = signal[x] * weights[0] +
                    (sampleLinear(signal, x + offsets[1]) + sampleLinear(signal, x - offsets[1])) * weights[1] +
                    (sampleLinear(signal, x + offsets[2]) + sampleLinear(signal, x - offsets[2])) * weights[2] +
                    (sampleLinear(signal, x + offsets[3]) + sampleLinear(signal, x - offsets[3])) * weights[3]

                assertEquals(
                    "Linear 7-tap must equal exact 13-tap Gaussian at x=$x, sigma=$sigma",
                    expected.toFloat(),
                    actual,
                    1e-5f
                )
            }
        }
    }

    @Test
    fun impulseResponse_isStrictlyUnimodalSymmetricAndGhostFree() {
        val size = 129
        val center = size / 2
        val weights = FloatArray(4)
        val offsets = FloatArray(4)

        for (passes in intArrayOf(1, 2, 4)) {
            GaussianBlurMath.computeGaussian13LinearTaps(2.1f, weights, offsets)

            var buf = FloatArray(size)
            buf[center] = 1.0f

            repeat(passes) {
                val next = FloatArray(size)
                for (x in 0 until size) {
                    next[x] = buf[x] * weights[0] +
                        (sampleLinear(buf, x + offsets[1]) + sampleLinear(buf, x - offsets[1])) * weights[1] +
                        (sampleLinear(buf, x + offsets[2]) + sampleLinear(buf, x - offsets[2])) * weights[2] +
                        (sampleLinear(buf, x + offsets[3]) + sampleLinear(buf, x - offsets[3])) * weights[3]
                }
                buf = next
            }

            // Total energy conservation (no over-brightening or darkening)
            assertEquals("Energy must be conserved for passes=$passes", 1.0f, buf.sum(), 1e-4f)

            // Symmetry and strict unimodality (zero secondary ghost peaks)
            for (d in 1..40) {
                assertEquals(
                    "Impulse response must be symmetric at d=$d",
                    buf[center - d],
                    buf[center + d],
                    1e-5f
                )
                assertTrue(
                    "No ghosting allowed: response at d=$d (${buf[center + d]}) must be <= d=${d - 1} (${buf[center + d - 1]})",
                    buf[center + d] <= buf[center + d - 1] + 1e-6f
                )
            }
        }
    }

    @Test
    fun blurPlan_isContinuousMonotonicAndNyquistSafeAcrossFullRange() {
        val plan = GaussianBlurMath.BlurPlan()
        var prevEffective = 0.0f

        for (step in 1..100) {
            val blurLevel = step / 100.0f
            GaussianBlurMath.planPasses(blurLevel, plan)

            assertTrue("Target level must be in 1..3", plan.targetLevel in 1..3)
            assertTrue("Pass count must be in 1..MAX_PASS_COUNT", plan.passCount in 1..GaussianBlurMath.MAX_PASS_COUNT)
            assertTrue(
                "Per-pass sigma (${plan.passSigma}) must stay <= MAX_PASS_SIGMA (${GaussianBlurMath.MAX_PASS_SIGMA}) to prevent ghosting",
                plan.passSigma <= GaussianBlurMath.MAX_PASS_SIGMA + 1e-4f
            )
            assertTrue(
                "Per-pass sigma (${plan.passSigma}) must stay >= MIN_PASS_SIGMA",
                plan.passSigma >= GaussianBlurMath.MIN_PASS_SIGMA
            )

            val eff = GaussianBlurMath.effectiveSigmaRef(plan)
            assertEquals(
                "Effective sigma must continuously match targetSigmaRef at blurLevel=$blurLevel",
                plan.targetSigmaRef,
                eff,
                0.05f
            )
            assertTrue(
                "Effective sigma must increase monotonically ($prevEffective -> $eff at step=$step)",
                eff > prevEffective
            )
            prevEffective = eff
        }
    }

    @Test
    fun pyramidDims_preserveAspectRatioAndStayConsistentAcrossResolutions() {
        // 9:16 across 720p, 1080p, and 4K must yield identical canonical pyramid sizes
        val p720 = GaussianBlurMath.computePyramidDims(720, 1280)
        val p1080 = GaussianBlurMath.computePyramidDims(1080, 1920)
        val p4k = GaussianBlurMath.computePyramidDims(2160, 3840)

        assertEquals(p720, p1080)
        assertEquals(p1080, p4k)
        assertEquals(216, p1080.w1)
        assertEquals(384, p1080.h1)
        assertEquals(108, p1080.w2)
        assertEquals(192, p1080.h2)
        assertEquals(54, p1080.w3)
        assertEquals(96, p1080.h3)

        // 16:9 landscape
        val landscape = GaussianBlurMath.computePyramidDims(1920, 1080)
        assertEquals(384, landscape.w1)
        assertEquals(216, landscape.h1)
        val aspectErr = abs((landscape.w1.toFloat() / landscape.h1.toFloat()) - (16.0f / 9.0f))
        assertTrue("Landscape aspect ratio must be preserved", aspectErr < 0.02f)

        // 1:1 square
        val square = GaussianBlurMath.computePyramidDims(1080, 1080)
        assertEquals(384, square.w1)
        assertEquals(384, square.h1)

        // Degenerate / zero input falls back cleanly with safe bounds
        val fallback = GaussianBlurMath.computePyramidDims(0, 0)
        assertTrue(fallback.w3 >= GaussianBlurMath.MIN_FBO_DIM)
        assertTrue(fallback.h3 >= GaussianBlurMath.MIN_FBO_DIM)
    }

    private fun sampleLinear(arr: FloatArray, x: Float): Float {
        val clamped = x.coerceIn(0.0f, (arr.size - 1).toFloat())
        val i0 = floor(clamped).toInt()
        val i1 = (i0 + 1).coerceAtMost(arr.size - 1)
        val frac = clamped - i0
        return arr[i0] * (1.0f - frac) + arr[i1] * frac
    }
}
