package com.flowcut.app.engine.perf

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated recoverable exception thrown when [CodecWatchdog] detects that an active
 * hardware or software codec has made zero progress beyond its configured stall threshold.
 *
 * Allows callers (such as [com.flowcut.app.engine.export.ExportCoordinator]) to tear down
 * wedged `MediaCodec` + EGL resources, record the stall in [SessionGuard], and fall back
 * cleanly to the next safe candidate (e.g., software `c2.android.*` pass).
 */
class CodecStallException(
    val stage: String,
    val stalledMs: Long,
    val codecName: String? = null,
    message: String = "Codec stalled in $stage after ${stalledMs}ms" +
        if (codecName != null) " ($codecName)" else ""
) : RuntimeException(message)

/**
 * Lightweight, thread-safe, zero-allocation-in-hot-path progress watchdog for active
 * MediaCodec encode/decode loops.
 *
 * Design guarantees:
 * - Zero object allocations on [markProgress] / [heartbeat] (single atomic long write).
 * - Uses a single shared daemon [ScheduledExecutorService] instead of spawning threads per frame.
 * - Fires [onStall] at most once per armed window and sets [isStalled] atomically.
 * - Pure JVM (zero `android.*` imports) with injectable [clockMs] and [scheduler] for
 *   deterministic unit testing.
 */
class CodecWatchdog(
    val name: String,
    initialThresholdMs: Long = EXPORT_HW_STALL_THRESHOLD_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scheduler: ScheduledExecutorService = sharedScheduler,
    private val pollIntervalMsOverride: Long? = null,
    private val onStall: (stalledMs: Long) -> Unit = {}
) {
    private val thresholdMsAtomic = AtomicLong(initialThresholdMs.coerceAtLeast(1L))
    private val lastProgressMs = AtomicLong(0L)
    private val stalledDurationMs = AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private val stalled = AtomicBoolean(false)
    private val scheduledTask = AtomicReference<ScheduledFuture<*>?>(null)

    // Pre-allocated tick runnable to avoid per-check allocations.
    private val tickRunnable = Runnable { evaluateNow() }

    val thresholdMs: Long
        get() = thresholdMsAtomic.get()

    val isRunning: Boolean
        get() = running.get()

    val isStalled: Boolean
        get() = stalled.get()

    val lastStalledDurationMs: Long
        get() = stalledDurationMs.get()

    /**
     * Arms (or re-arms) the watchdog with [thresholdMs] and starts periodic stall checks.
     * Any previously scheduled check for this instance is cancelled cleanly first.
     */
    fun start(thresholdMs: Long = thresholdMsAtomic.get()) {
        val safeThreshold = thresholdMs.coerceAtLeast(1L)
        thresholdMsAtomic.set(safeThreshold)
        stalled.set(false)
        stalledDurationMs.set(0L)
        lastProgressMs.set(clockMs())
        running.set(true)

        val pollMs = (pollIntervalMsOverride ?: (safeThreshold / 4L).coerceIn(50L, 500L))
            .coerceAtLeast(10L)

        val newFuture = try {
            scheduler.scheduleAtFixedRate(tickRunnable, pollMs, pollMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            null
        }
        val previous = scheduledTask.getAndSet(newFuture)
        previous?.cancel(false)

        // If stop() raced with start(), ensure we don't leak the freshly scheduled task.
        if (!running.get()) {
            scheduledTask.getAndSet(null)?.cancel(false)
        }
    }

    /**
     * Records forward progress from the codec hot path. Lock-free and zero-allocation.
     */
    fun markProgress() {
        lastProgressMs.lazySet(clockMs())
    }

    /**
     * Alias for [markProgress].
     */
    fun heartbeat() {
        markProgress()
    }

    /**
     * Evaluates whether elapsed time since the last heartbeat has exceeded [thresholdMs].
     * Callable both by the background scheduler tick and inline inside synchronous loops.
     *
     * Returns `true` if stalled (either newly tripped or already tripped).
     */
    fun evaluateNow(): Boolean {
        if (stalled.get()) return true
        if (!running.get()) return false

        val last = lastProgressMs.get()
        if (last == 0L) return false

        val elapsed = clockMs() - last
        val limit = thresholdMsAtomic.get()
        if (elapsed >= limit) {
            // Atomic running -> false transition guarantees stop() cannot race with onStall(),
            // and stalled false -> true guarantees onStall() fires strictly once per armed window.
            if (running.compareAndSet(true, false) && stalled.compareAndSet(false, true)) {
                stalledDurationMs.set(elapsed)
                scheduledTask.getAndSet(null)?.cancel(false)
                try {
                    onStall(elapsed)
                } catch (_: Throwable) {
                    // Never allow listener exceptions to terminate the shared scheduler thread.
                }
                return true
            }
        }
        return stalled.get()
    }

    /**
     * Disarms stall monitoring cleanly (e.g., when paused, idle, or exiting a codec loop).
     * Preserves [isStalled] state until [start] or [reset] is called.
     */
    fun stop() {
        running.set(false)
        scheduledTask.getAndSet(null)?.cancel(false)
    }

    /**
     * Stops monitoring and clears [isStalled] and timestamp state for reuse.
     */
    fun reset() {
        stop()
        stalled.set(false)
        stalledDurationMs.set(0L)
        lastProgressMs.set(0L)
    }

    fun elapsedSinceLastProgressMs(): Long {
        if (!running.get() && !stalled.get()) return 0L
        val last = lastProgressMs.get()
        if (last == 0L) return 0L
        return (clockMs() - last).coerceAtLeast(0L)
    }

    companion object {
        /** Export hardware encoder/decoder stall threshold (5 seconds without frame progress). */
        const val EXPORT_HW_STALL_THRESHOLD_MS: Long = 5_000L

        /** Export software / low-memory mode stall threshold (8 seconds without frame progress). */
        const val EXPORT_SW_LOW_MEM_STALL_THRESHOLD_MS: Long = 8_000L

        /** Preview decoder stall threshold while actively playing (2.5 seconds without frame progress). */
        const val PREVIEW_DECODE_STALL_THRESHOLD_MS: Long = 2_500L

        private val sharedScheduler: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "FlowCut-CodecWatchdog").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
        }
    }
}
