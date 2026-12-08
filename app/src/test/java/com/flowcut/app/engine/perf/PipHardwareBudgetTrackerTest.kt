package com.flowcut.app.engine.perf

import org.junit.Assert.assertEquals
import org.junit.Test

class PipHardwareBudgetTrackerTest {

    @Test
    fun ratchetDownOnExhaustionAndFloorAtZero() {
        var nowMs = 1_000L
        val tracker = PipHardwareBudgetTracker(recoveryCooldownMs = 30_000L, clockMs = { nowMs })

        assertEquals(3, tracker.effectiveCap(baseMaxHwDecoders = 3))
        assertEquals(2, tracker.recordExhaustion(baseMaxHwDecoders = 3, nowMs = nowMs))
        assertEquals(2, tracker.effectiveCap(baseMaxHwDecoders = 3))

        nowMs += 500L
        assertEquals(1, tracker.recordExhaustion(baseMaxHwDecoders = 3, nowMs = nowMs))
        nowMs += 500L
        assertEquals(0, tracker.recordExhaustion(baseMaxHwDecoders = 3, nowMs = nowMs))
        // Repeated exhaustion stays safely floored at 0
        nowMs += 500L
        assertEquals(0, tracker.recordExhaustion(baseMaxHwDecoders = 3, nowMs = nowMs))
        assertEquals(0, tracker.effectiveCap(baseMaxHwDecoders = 3))
    }

    @Test
    fun gradualCooldownRecoveryOnlyDuringSustainedActivePlayback() {
        var nowMs = 10_000L
        val tracker = PipHardwareBudgetTracker(recoveryCooldownMs = 30_000L, clockMs = { nowMs })

        // Exhaust down from 2 -> 0
        tracker.recordExhaustion(baseMaxHwDecoders = 2, nowMs = nowMs)
        tracker.recordExhaustion(baseMaxHwDecoders = 2, nowMs = nowMs)
        assertEquals(0, tracker.effectiveCap(baseMaxHwDecoders = 2))

        // Before 30s cooldown: no recovery
        nowMs += 29_999L
        assertEquals(
            0,
            tracker.maybeRecover(baseMaxHwDecoders = 2, preferSoftwarePipDecode = false, isActivelyPlaying = true, nowMs = nowMs)
        )

        // While paused at >=30s: still no recovery
        nowMs += 1L
        assertEquals(
            0,
            tracker.maybeRecover(baseMaxHwDecoders = 2, preferSoftwarePipDecode = false, isActivelyPlaying = false, nowMs = nowMs)
        )

        // Active playback at 30s: restores +1 (0 -> 1)
        assertEquals(
            1,
            tracker.maybeRecover(baseMaxHwDecoders = 2, preferSoftwarePipDecode = false, isActivelyPlaying = true, nowMs = nowMs)
        )

        // Immediate second check does not double-increment
        nowMs += 5_000L
        assertEquals(
            1,
            tracker.maybeRecover(baseMaxHwDecoders = 2, preferSoftwarePipDecode = false, isActivelyPlaying = true, nowMs = nowMs)
        )

        // Another full 30s stable playback restores 1 -> 2 and caps at baseMaxHwDecoders
        nowMs += 25_000L
        assertEquals(
            2,
            tracker.maybeRecover(baseMaxHwDecoders = 2, preferSoftwarePipDecode = false, isActivelyPlaying = true, nowMs = nowMs)
        )
        nowMs += 60_000L
        assertEquals(
            2,
            tracker.maybeRecover(baseMaxHwDecoders = 2, preferSoftwarePipDecode = false, isActivelyPlaying = true, nowMs = nowMs)
        )
    }

    @Test
    fun preferSoftwarePipDecodeNeverRecoversHardwareSlots() {
        var nowMs = 5_000L
        val tracker = PipHardwareBudgetTracker(recoveryCooldownMs = 10_000L, clockMs = { nowMs })

        assertEquals(0, tracker.effectiveCap(baseMaxHwDecoders = 3, preferSoftwarePipDecode = true))
        tracker.recordExhaustion(baseMaxHwDecoders = 3, nowMs = nowMs)
        nowMs += 120_000L

        assertEquals(
            0,
            tracker.maybeRecover(baseMaxHwDecoders = 3, preferSoftwarePipDecode = true, isActivelyPlaying = true, nowMs = nowMs)
        )
        assertEquals(0, tracker.effectiveCap(baseMaxHwDecoders = 3, preferSoftwarePipDecode = true))
    }

    @Test
    fun resetRestoresUnrestrictedBudget() {
        val tracker = PipHardwareBudgetTracker(recoveryCooldownMs = 30_000L)
        tracker.recordExhaustion(baseMaxHwDecoders = 2, nowMs = 1_000L)
        tracker.recordExhaustion(baseMaxHwDecoders = 2, nowMs = 1_500L)
        assertEquals(0, tracker.currentCap)

        tracker.reset()
        assertEquals(Int.MAX_VALUE, tracker.currentCap)
        assertEquals(2, tracker.effectiveCap(baseMaxHwDecoders = 2))
    }
}
