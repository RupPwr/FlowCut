package com.flowcut.app.shared

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BackgroundWorkGateTest {

    @Before
    fun setUp() {
        BackgroundWorkGate.resetForTest()
    }

    @After
    fun tearDown() {
        BackgroundWorkGate.resetForTest()
    }

    @Test
    fun `defers heavy work while interactive and throughout settle cooldown`() {
        val t0 = 1_000_000_000L
        assertFalse(BackgroundWorkGate.shouldDeferHeavyWork(t0))

        // Active scrolling/playback defers heavy background processing immediately
        BackgroundWorkGate.setInteractiveActive(true, nowNs = t0)
        assertTrue(BackgroundWorkGate.shouldDeferHeavyWork(t0))
        assertTrue(BackgroundWorkGate.shouldDeferHeavyWork(t0 + 5_000_000_000L))

        // Releasing interactive state enters the 250ms settle cooldown
        val tStop = t0 + 1_000_000_000L
        BackgroundWorkGate.setInteractiveActive(false, nowNs = tStop)
        assertTrue(BackgroundWorkGate.shouldDeferHeavyWork(tStop))
        assertTrue(BackgroundWorkGate.shouldDeferHeavyWork(tStop + BackgroundWorkGate.SETTLE_COOLDOWN_NS - 1L))

        // Once cooldown elapses, background work may resume
        assertFalse(BackgroundWorkGate.shouldDeferHeavyWork(tStop + BackgroundWorkGate.SETTLE_COOLDOWN_NS))
        assertFalse(BackgroundWorkGate.shouldDeferHeavyWork(tStop + BackgroundWorkGate.SETTLE_COOLDOWN_NS + 100_000_000L))
    }

    @Test
    fun `awaitIdle suspends until interactive activity and cooldown finish`() = runBlocking {
        BackgroundWorkGate.setInteractiveActive(true)
        var resumed = false
        val waiter = async {
            BackgroundWorkGate.awaitIdle(pollMs = 10L)
            resumed = true
        }
        delay(30L)
        assertFalse("awaitIdle must remain suspended while interactive", resumed)

        // Reset timestamps in the past so cooldown finishes immediately
        BackgroundWorkGate.resetForTest()
        waiter.await()
        assertTrue("awaitIdle should resume once gate is idle", resumed)
    }
}
