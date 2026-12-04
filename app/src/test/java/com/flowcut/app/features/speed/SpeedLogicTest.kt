package com.flowcut.app.features.speed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SpeedLogicTest {

    @Test
    fun `speedToSlider and sliderToSpeed round trip at 1_0x snaps cleanly`() {
        val slider = SpeedLogic.speedToSlider(1.0f)
        val speed = SpeedLogic.sliderToSpeed(slider)
        assertEquals(1.0f, speed, 0.001f)
    }

    @Test
    fun `slider snaps magnetically near 1_0x`() {
        val speedNear = SpeedLogic.sliderToSpeed(0.36f)
        assertEquals(1.0f, speedNear, 0.001f)
    }

    @Test
    fun `speedToFraction calculates exact rationals`() {
        val (num1, den1) = SpeedLogic.speedToFraction(1.5f)
        assertEquals(150, num1)
        assertEquals(100, den1)

        val (num2, den2) = SpeedLogic.speedToFraction(0.5f)
        assertEquals(50, num2)
        assertEquals(100, den2)
    }

    @Test
    fun `preset speeds cover full 0_2 to 4_0 range`() {
        assertTrue(SpeedLogic.PRESET_SPEEDS.contains(0.2f))
        assertTrue(SpeedLogic.PRESET_SPEEDS.contains(0.75f))
        assertTrue(SpeedLogic.PRESET_SPEEDS.contains(1.0f))
        assertTrue(SpeedLogic.PRESET_SPEEDS.contains(1.25f))
        assertTrue(SpeedLogic.PRESET_SPEEDS.contains(4.0f))
    }

    @Test
    fun `computeResultingDurationMs scales source span accurately and enforces minimum floor`() {
        // 10s source at 2.0x => 5000ms
        assertEquals(5_000L, SpeedLogic.computeResultingDurationMs(10_000_000L, 2.0f))
        // 10s source at 0.5x => 20000ms
        assertEquals(20_000L, SpeedLogic.computeResultingDurationMs(10_000_000L, 0.5f))
        // 10s source at 1.0x => 10000ms
        assertEquals(10_000L, SpeedLogic.computeResultingDurationMs(10_000_000L, 1.0f))
        // Tiny source respects minimum clip duration floor
        assertEquals(SpeedLogic.MIN_CLIP_DURATION_MS, SpeedLogic.computeResultingDurationMs(10_000L, 4.0f))
        // Non-finite speed falls back to 1.0x safely
        assertEquals(4_000L, SpeedLogic.computeResultingDurationMs(4_000_000L, Float.NaN))
    }

    @Test
    fun `nudgeSpeed steps cleanly and clamps within supported speed bounds`() {
        assertEquals(1.1f, SpeedLogic.nudgeSpeed(1.0f, +1), 0.001f)
        assertEquals(0.95f, SpeedLogic.nudgeSpeed(1.0f, -1), 0.001f)
        assertEquals(SpeedLogic.MIN_SPEED, SpeedLogic.nudgeSpeed(0.22f, -1), 0.001f)
        assertEquals(SpeedLogic.MAX_SPEED, SpeedLogic.nudgeSpeed(3.98f, +1), 0.001f)
    }

    @Test
    fun `isFreezeTimeMap identifies zero-speed freeze frames without false positives`() {
        assertTrue(SpeedLogic.isFreezeTimeMap(com.flowcut.app.core.time.TimeMap(0L, 0L, speedNum = 0, speedDen = 100)))
        assertTrue(SpeedLogic.isFreezeTimeMap(com.flowcut.app.core.time.TimeMap(0L, 3_000_000L, speedNum = 0, speedDen = 100)))
        assertTrue(!SpeedLogic.isFreezeTimeMap(com.flowcut.app.core.time.TimeMap(0L, 5_000_000L, speedNum = 100, speedDen = 100)))
        assertTrue(!SpeedLogic.isFreezeTimeMap(null))
    }

    @Test
    fun `slider tick marks are monotonically ordered in 0 to 1 slider space`() {
        var prev = -1f
        for ((tick, label) in SpeedLogic.SLIDER_TICK_MARKS) {
            assertTrue(label.isNotBlank())
            val pos = SpeedLogic.speedToSlider(tick)
            assertTrue("Tick $tick out of bounds: $pos", pos in 0f..1f)
            assertTrue("Tick $tick not monotonic: $pos <= $prev", pos > prev)
            prev = pos
        }
        assertEquals(0f, SpeedLogic.speedToSlider(SpeedLogic.MIN_SPEED), 0.0001f)
        assertEquals(1f, SpeedLogic.speedToSlider(SpeedLogic.MAX_SPEED), 0.0001f)
    }
}

