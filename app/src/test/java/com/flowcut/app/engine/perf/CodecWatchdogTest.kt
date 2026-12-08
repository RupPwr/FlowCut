package com.flowcut.app.engine.perf

import com.flowcut.app.engine.FrameSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class CodecWatchdogTest {

    @Test
    fun regularMarkProgressPreventsStallTriggers() {
        var nowMs = 1_000L
        val stallCount = AtomicInteger(0)
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val watchdog = CodecWatchdog(
                name = "test_progress",
                initialThresholdMs = CodecWatchdog.EXPORT_HW_STALL_THRESHOLD_MS,
                clockMs = { nowMs },
                scheduler = scheduler,
                pollIntervalMsOverride = 60_000L, // manual evaluation for deterministic clock control
                onStall = { stallCount.incrementAndGet() }
            )
            watchdog.start()

            // Simulate 20 seconds of steady frame progress every 1000ms (< 5000ms threshold)
            repeat(20) {
                nowMs += 1_000L
                assertFalse(watchdog.evaluateNow())
                watchdog.markProgress()
            }

            assertFalse(watchdog.isStalled)
            assertTrue(watchdog.isRunning)
            assertEquals(0, stallCount.get())
            watchdog.stop()
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun missingProgressBeyondThresholdTripsExactlyOnceAndSetsIsStalled() {
        var nowMs = 10_000L
        val stallCount = AtomicInteger(0)
        val reportedStallMs = AtomicLong(0L)
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val watchdog = CodecWatchdog(
                name = "test_stall_once",
                initialThresholdMs = CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS,
                clockMs = { nowMs },
                scheduler = scheduler,
                pollIntervalMsOverride = 60_000L,
                onStall = { stalledMs ->
                    stallCount.incrementAndGet()
                    reportedStallMs.set(stalledMs)
                }
            )
            watchdog.start()

            // Just shy of threshold (2499ms) -> not stalled
            nowMs += 2_499L
            assertFalse(watchdog.evaluateNow())
            assertFalse(watchdog.isStalled)
            assertEquals(0, stallCount.get())

            // Crossing threshold (2500ms) -> trips once
            nowMs += 1L
            assertTrue(watchdog.evaluateNow())
            assertTrue(watchdog.isStalled)
            assertFalse(watchdog.isRunning)
            assertEquals(1, stallCount.get())
            assertEquals(2_500L, reportedStallMs.get())

            // Repeated evaluations after stall must NOT re-fire onStall
            nowMs += 10_000L
            assertTrue(watchdog.evaluateNow())
            assertTrue(watchdog.evaluateNow())
            assertEquals(1, stallCount.get())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun backgroundSchedulerDetectsStallAsynchronouslyAndFiresOnce() {
        val stallLatch = CountDownLatch(1)
        val stallCount = AtomicInteger(0)
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val watchdog = CodecWatchdog(
                name = "test_async_stall",
                initialThresholdMs = 60L,
                scheduler = scheduler,
                pollIntervalMsOverride = 15L,
                onStall = {
                    stallCount.incrementAndGet()
                    stallLatch.countDown()
                }
            )
            watchdog.start()
            assertTrue("Watchdog should trip asynchronously within 1s", stallLatch.await(1, TimeUnit.SECONDS))
            assertTrue(watchdog.isStalled)
            assertEquals(1, stallCount.get())
            watchdog.stop()
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun stopAndResetCancelPendingStallDetectionAndAllowCleanReuse() {
        var nowMs = 5_000L
        val stallCount = AtomicInteger(0)
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val watchdog = CodecWatchdog(
                name = "test_stop_reset",
                initialThresholdMs = CodecWatchdog.EXPORT_HW_STALL_THRESHOLD_MS,
                clockMs = { nowMs },
                scheduler = scheduler,
                pollIntervalMsOverride = 20L,
                onStall = { stallCount.incrementAndGet() }
            )
            watchdog.start()

            // Pause/stop before threshold, then advance clock well past threshold -> must NOT stall
            nowMs += 2_000L
            watchdog.stop()
            nowMs += 20_000L
            assertFalse(watchdog.evaluateNow())
            assertFalse(watchdog.isStalled)
            assertEquals(0, stallCount.get())

            // Re-arm with SW low-memory threshold (8000ms), trigger stall, then reset cleanly
            watchdog.start(CodecWatchdog.EXPORT_SW_LOW_MEM_STALL_THRESHOLD_MS)
            nowMs += 7_999L
            assertFalse(watchdog.evaluateNow())
            nowMs += 1L
            assertTrue(watchdog.evaluateNow())
            assertTrue(watchdog.isStalled)
            assertEquals(1, stallCount.get())

            watchdog.reset()
            assertFalse(watchdog.isStalled)
            assertFalse(watchdog.isRunning)
            assertEquals(0L, watchdog.elapsedSinceLastProgressMs())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun frameSourceSoftwarePromotionHelpersClassifyCorrectly() {
        val stall = CodecStallException(stage = "FrameSource.frameAtExport", stalledMs = 5000L)
        assertTrue(FrameSource.shouldPromoteToSoftwareForException(stall))
        assertFalse(FrameSource.shouldPromoteToSoftwareForException(IllegalArgumentException("non-codec")))
        assertFalse(FrameSource.shouldPromoteToSoftwareForException(null))

        assertTrue(FrameSource.isSoftwareCodecName("c2.android.avc.decoder"))
        assertTrue(FrameSource.isSoftwareCodecName("OMX.google.h264.decoder"))
        assertFalse(FrameSource.isSoftwareCodecName("c2.qti.avc.decoder"))
        assertFalse(FrameSource.isSoftwareCodecName("c2.mtk.hevc.decoder"))
    }
}
