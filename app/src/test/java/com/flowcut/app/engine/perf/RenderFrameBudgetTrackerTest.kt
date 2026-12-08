package com.flowcut.app.engine.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderFrameBudgetTrackerTest {

    private val budget60Ns = 16_666_667L

    @Test
    fun steadyWithinBudgetFramesRemainCalmWithAccurateAverageAndP95() {
        val tracker = RenderFrameBudgetTracker(windowSize = 20, targetFrameBudgetNs = budget60Ns)
        var tNs = 1_000_000_000L
        for (i in 1..20) {
            val drawNs = i * 500_000L // 0.5ms .. 10.0ms (all within 16.67ms)
            val over = tracker.recordFrame(drawNs, tNs, isPlaying = true)
            assertFalse(over)
            tNs += 16_666_667L
        }

        assertEquals(20, tracker.sampleCount)
        assertEquals(5_250_000L, tracker.rollingAvgDrawNs)
        // p95 index = (19 * 95) / 100 = 18 -> 19th sorted element = 9.5ms
        assertEquals(9_500_000L, tracker.p95DrawNs)
        assertEquals(16_666_667L, tracker.rollingAvgIntervalNs)
        assertEquals(0f, tracker.overBudgetPct, 0.001f)
        assertEquals(0, tracker.consecutiveOverBudgetStreak)
        assertEquals(FrameBudgetPressure.CALM, tracker.pressureState)
    }

    @Test
    fun consecutiveOverBudgetFramesEscalateModerateThenSevereAndRecoverWithHysteresis() {
        val tracker = RenderFrameBudgetTracker(
            windowSize = 20,
            targetFrameBudgetNs = budget60Ns,
            moderateStreakThreshold = 4,
            severeStreakThreshold = 8,
            recoveryCalmFrames = 10
        )
        var tNs = 1_000_000_000L

        // 3 over-budget frames: below moderate streak threshold
        repeat(3) {
            assertTrue(tracker.recordFrame(20_000_000L, tNs, isPlaying = true))
            tNs += 20_000_000L
        }
        assertEquals(FrameBudgetPressure.CALM, tracker.pressureState)

        // 4th over-budget frame triggers MODERATE_JANK
        assertTrue(tracker.recordFrame(20_000_000L, tNs, isPlaying = true))
        tNs += 20_000_000L
        assertEquals(FrameBudgetPressure.MODERATE_JANK, tracker.pressureState)

        // 4 more (total 8 consecutive) triggers SEVERE_JANK
        repeat(4) {
            tracker.recordFrame(25_000_000L, tNs, isPlaying = true)
            tNs += 25_000_000L
        }
        assertEquals(8, tracker.consecutiveOverBudgetStreak)
        assertEquals(FrameBudgetPressure.SEVERE_JANK, tracker.pressureState)

        // Feed calm frames: flush out severe samples and satisfy recoveryCalmFrames hysteresis
        repeat(20) {
            tracker.recordFrame(5_000_000L, tNs, isPlaying = true)
            tNs += 16_666_667L
        }
        assertEquals(0, tracker.consecutiveOverBudgetStreak)
        assertEquals(0f, tracker.overBudgetPct, 0.001f)
        assertEquals(FrameBudgetPressure.CALM, tracker.pressureState)
    }

    @Test
    fun ringBufferEvictsOldSamplesAndPausedGapsDoNotSkewIntervals() {
        val tracker = RenderFrameBudgetTracker(windowSize = 10, targetFrameBudgetNs = budget60Ns)
        var tNs = 1_000_000_000L

        // Record 10 slow frames
        repeat(10) {
            tracker.recordFrame(25_000_000L, tNs, isPlaying = true)
            tNs += 16_000_000L
        }
        assertEquals(100f, tracker.overBudgetPct, 0.001f)

        // Simulate a 5-second pause gap
        tracker.onPlaybackPaused()
        tNs += 5_000_000_000L

        // Resume with 10 fast frames at 16ms intervals
        repeat(10) {
            tracker.recordFrame(4_000_000L, tNs, isPlaying = true)
            tNs += 16_000_000L
        }
        assertEquals(10, tracker.sampleCount)
        assertEquals(4_000_000L, tracker.rollingAvgDrawNs)
        assertEquals(0f, tracker.overBudgetPct, 0.001f)
        assertEquals(16_000_000L, tracker.rollingAvgIntervalNs)
    }

    @Test
    fun integratesWithQualityGovernorProactiveDowngradeAndCautiousUpgrade() {
        val governor = QualityGovernor(upgradeAfterMs = 10_000L)

        // Proactive downgrade from FULL -> REDUCED on MODERATE_JANK even when thermal/mem are calm
        val level1 = governor.update(
            nowMs = 1_000L,
            moderate = false,
            severe = false,
            headroom = Float.NaN,
            lateFramePct = 0f,
            memLow = false,
            budgetPressure = FrameBudgetPressure.MODERATE_JANK
        )
        assertEquals(Level.REDUCED, level1)

        // Escalate immediately to MINIMAL on SEVERE_JANK
        val level2 = governor.update(
            nowMs = 2_000L,
            moderate = false,
            severe = false,
            headroom = Float.NaN,
            lateFramePct = 0f,
            memLow = false,
            budgetPressure = FrameBudgetPressure.SEVERE_JANK
        )
        assertEquals(Level.MINIMAL, level2)

        // Calm starts recovery timer; does not jump immediately
        val level3 = governor.update(
            nowMs = 5_000L,
            moderate = false,
            severe = false,
            headroom = Float.NaN,
            lateFramePct = 0f,
            memLow = false,
            budgetPressure = FrameBudgetPressure.CALM
        )
        assertEquals(Level.MINIMAL, level3)

        // After 10s sustained calm, steps up one level to REDUCED
        val level4 = governor.update(
            nowMs = 15_000L,
            moderate = false,
            severe = false,
            headroom = Float.NaN,
            lateFramePct = 0f,
            memLow = false,
            budgetPressure = FrameBudgetPressure.CALM
        )
        assertEquals(Level.REDUCED, level4)

        // Start second calm window and step up to FULL
        governor.update(16_000L, false, false, Float.NaN, 0f, false, FrameBudgetPressure.CALM)
        val level5 = governor.update(26_000L, false, false, Float.NaN, 0f, false, FrameBudgetPressure.CALM)
        assertEquals(Level.FULL, level5)
    }
}
