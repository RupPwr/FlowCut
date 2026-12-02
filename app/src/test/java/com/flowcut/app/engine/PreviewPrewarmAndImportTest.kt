package com.flowcut.app.engine

import com.flowcut.app.storage.CodecStallWatchdog
import com.flowcut.app.storage.ImportProgressMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewPrewarmAndImportTest {

    @Test
    fun prewarmGuard_exhaustsSlotAfterMaxCodecStartFailures() {
        val guard = PreviewPrewarmGuard(
            maxCodecStartFailures = 3,
            maxPrewarmSteps = 10,
            maxCatchUpSteps = 10,
            minRetryIntervalMs = 12L
        )
        guard.syncSlotKey(slot = 0, clipId = "c1", clipPath = "/a.mp4", targetUs = 0L)

        assertTrue(guard.onCodecStartAttempt(slot = 0, succeeded = false, nowMs = 100L))
        assertFalse(guard.isExhausted(0))

        assertTrue(guard.onCodecStartAttempt(slot = 0, succeeded = false, nowMs = 120L))
        assertFalse(guard.isExhausted(0))

        // 3rd failure trips circuit breaker and stops GLThread retry loop
        assertFalse(guard.onCodecStartAttempt(slot = 0, succeeded = false, nowMs = 140L))
        assertTrue(guard.isExhausted(0))
        // Slot B remains unaffected
        assertFalse(guard.isExhausted(1))
    }

    @Test
    fun prewarmGuard_pacesRetriesByMinRetryInterval() {
        val guard = PreviewPrewarmGuard(
            maxCodecStartFailures = 3,
            maxPrewarmSteps = 10,
            maxCatchUpSteps = 10,
            minRetryIntervalMs = 12L
        )
        guard.syncSlotKey(slot = 0, clipId = "c1", clipPath = "/a.mp4", targetUs = 500_000L)

        // First retry at t=1000ms schedules immediately
        assertTrue(guard.onPrewarmStep(slot = 0, reachedStage3 = false, nowMs = 1000L))
        // Retry 5ms later is throttled (prevents 99% CPU GLThread spin)
        assertFalse(guard.onPrewarmStep(slot = 0, reachedStage3 = false, nowMs = 1005L))
        // Retry 15ms after last scheduled retry is allowed
        assertTrue(guard.onPrewarmStep(slot = 0, reachedStage3 = false, nowMs = 1015L))
    }

    @Test
    fun prewarmGuard_exhaustsAfterMaxPrewarmAndCatchUpStepsAndResetsOnNewClipOrLatch() {
        val guard = PreviewPrewarmGuard(
            maxCodecStartFailures = 3,
            maxPrewarmSteps = 4,
            maxCatchUpSteps = 3,
            minRetryIntervalMs = 0L
        )
        guard.syncSlotKey(slot = 0, clipId = "c1", clipPath = "/a.mp4", targetUs = 0L)
        repeat(3) { step ->
            assertTrue(guard.onPrewarmStep(slot = 0, reachedStage3 = false, nowMs = step * 20L))
        }
        assertFalse(guard.onPrewarmStep(slot = 0, reachedStage3 = false, nowMs = 100L))
        assertTrue(guard.isExhausted(0))

        // Latching a frame resets the circuit breaker
        guard.onFrameLatched(0)
        assertFalse(guard.isExhausted(0))

        // Catch-up cap also trips cleanly
        assertTrue(guard.onCatchUpStep(slot = 0, renderedFrame = false, nowMs = 200L))
        assertTrue(guard.onCatchUpStep(slot = 0, renderedFrame = false, nowMs = 220L))
        assertFalse(guard.onCatchUpStep(slot = 0, renderedFrame = false, nowMs = 240L))
        assertTrue(guard.isExhausted(0))

        // Seeking to a different bucket or switching clips resets the slot state
        guard.syncSlotKey(slot = 0, clipId = "c2", clipPath = "/b.mp4", targetUs = 0L)
        assertFalse(guard.isExhausted(0))
    }

    @Test
    fun importProgressMath_computesMonotonicMultiClipAndStageProgress() {
        assertEquals(0.0f, ImportProgressMath.overallProgress(0, 4, 0.0f), 1e-5f)
        assertEquals(0.125f, ImportProgressMath.overallProgress(0, 4, 0.5f), 1e-5f)
        assertEquals(0.5f, ImportProgressMath.overallProgress(1, 4, 1.0f), 1e-5f)
        assertEquals(1.0f, ImportProgressMath.overallProgress(3, 4, 1.0f), 1e-5f)
        assertEquals(1.0f, ImportProgressMath.overallProgress(0, 0, 0.5f), 1e-5f)

        assertEquals(0.15f, ImportProgressMath.stageProgress(0.15f, 1.0f, 0.0f), 1e-5f)
        assertEquals(0.575f, ImportProgressMath.stageProgress(0.15f, 1.0f, 0.5f), 1e-5f)
        assertEquals(1.0f, ImportProgressMath.stageProgress(0.15f, 1.0f, 1.0f), 1e-5f)

        assertEquals(0.0f, ImportProgressMath.copyFraction(0L, 0L), 1e-5f)
        assertEquals(0.25f, ImportProgressMath.copyFraction(256L, 1024L), 1e-5f)
        assertEquals(1.0f, ImportProgressMath.copyFraction(2048L, 1024L), 1e-5f)
    }

    @Test
    fun codecStallWatchdog_tripsOnIterationOrDurationLimitAndResetsOnProgress() {
        val watchdog = CodecStallWatchdog(maxStallIterations = 5, maxStallDurationMs = 1000L)
        watchdog.recordProgress(nowMs = 100L)

        // 4 idle iterations within duration limit -> OK
        assertFalse(watchdog.recordIdle(nowMs = 200L))
        assertFalse(watchdog.recordIdle(nowMs = 300L))
        assertFalse(watchdog.recordIdle(nowMs = 400L))
        assertFalse(watchdog.recordIdle(nowMs = 500L))

        // Progress resets idle counters
        watchdog.recordProgress(nowMs = 600L)
        assertFalse(watchdog.recordIdle(nowMs = 700L))

        // Duration limit exceeded even with fewer than maxStallIterations
        assertTrue(watchdog.recordIdle(nowMs = 1650L))

        // Iteration limit trips independently
        val iterDog = CodecStallWatchdog(maxStallIterations = 3, maxStallDurationMs = 60_000L)
        iterDog.recordProgress(nowMs = 0L)
        assertFalse(iterDog.recordIdle(nowMs = 10L))
        assertFalse(iterDog.recordIdle(nowMs = 20L))
        assertTrue(iterDog.recordIdle(nowMs = 30L))
    }
}
