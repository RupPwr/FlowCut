package com.flowcut.app.engine

import com.flowcut.app.storage.CodecStallWatchdog
import com.flowcut.app.storage.ImportProgressMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewPrewarmAndImportTest {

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
