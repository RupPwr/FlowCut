package com.flowcut.app.engine.export

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Distinct real processing phases of the offline export pipeline.
 */
enum class ExportPhase(val defaultLabel: String) {
    PREPARING("Preparing encoders"),
    RENDERING("Rendering & encoding"),
    FINALIZING("Finalizing MP4"),
    VERIFYING("Verifying output"),
    SAVING("Saving to Gallery"),
    PAUSED("Paused"),
    COMPLETED("Export complete"),
    FAILED("Export failed")
}

/**
 * Real-time telemetry snapshot produced by [ExportProgressTracker].
 * Progress is strictly monotonic and driven by actual pipeline work (never simulated).
 */
data class ExportProgressSnapshot(
    val progress: Float = 0f,
    val phase: ExportPhase = ExportPhase.PREPARING,
    val phaseLabel: String = phase.defaultLabel,
    val renderedFrames: Int = 0,
    val totalFrames: Int = 0,
    val currentFps: Double = 0.0,
    val etaSeconds: Long? = null,
    val isPaused: Boolean = false
) {
    fun formattedEta(): String? {
        val sec = etaSeconds ?: return null
        if (sec <= 0L) return null
        val mins = sec / 60L
        val remSec = sec % 60L
        return if (mins > 0L) {
            "~${mins}m ${remSec}s left"
        } else {
            "~${remSec}s left"
        }
    }
}

/**
 * Pure-Kotlin weighted multi-phase progress and pause-aware ETA tracker.
 *
 * Phase weight allocation:
 * - PREPARING:  0.00 -> 0.02 (encoder selection, EGL setup, shader precompile)
 * - RENDERING:  0.02 -> 0.90 (frame-by-frame GL render, audio mix, MediaCodec encode)
 * - FINALIZING: 0.90 -> 0.94 (EOS flush + MediaMuxer stop/write moov)
 * - VERIFYING:  0.94 -> 0.96 (real resolution, FPS, audio track & A/V sync check)
 * - SAVING:     0.96 -> 1.00 (incremental MediaStore byte copy + publish)
 *
 * Zero `android.*` dependencies for 100% deterministic JVM unit testing.
 */
class ExportProgressTracker(
    private val totalFrames: Int,
    startTimeMs: Long = 0L
) {
    companion object {
        const val WEIGHT_PREPARE_END = 0.02f
        const val WEIGHT_RENDER_END = 0.90f
        const val WEIGHT_FINALIZE_END = 0.94f
        const val WEIGHT_VERIFY_END = 0.96f
        const val WEIGHT_SAVE_END = 1.00f
    }

    private val safeTotalFrames = totalFrames.coerceAtLeast(1)
    private var renderStartTimeMs: Long = startTimeMs
    private var pausedStartMs: Long? = null
    private var totalPausedMs: Long = 0L
    private var smoothedFps: Double = 0.0
    private var lastFrameSampleTimeMs: Long = startTimeMs
    private var lastFrameSampleIndex: Int = 0
    private var currentProgress: Float = 0f
    private var lastPhase: ExportPhase = ExportPhase.PREPARING
    private var lastRenderedFrames: Int = 0

    fun onPreparing(subFraction: Float = 0.5f): ExportProgressSnapshot {
        val p = (subFraction.coerceIn(0f, 1f) * WEIGHT_PREPARE_END)
        currentProgress = max(currentProgress, p)
        lastPhase = ExportPhase.PREPARING
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = ExportPhase.PREPARING,
            phaseLabel = ExportPhase.PREPARING.defaultLabel,
            renderedFrames = 0,
            totalFrames = safeTotalFrames
        )
    }

    fun onRenderStarted(nowMs: Long): ExportProgressSnapshot {
        renderStartTimeMs = nowMs
        lastFrameSampleTimeMs = nowMs
        lastFrameSampleIndex = 0
        totalPausedMs = 0L
        pausedStartMs = null
        currentProgress = max(currentProgress, WEIGHT_PREPARE_END)
        lastPhase = ExportPhase.RENDERING
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = ExportPhase.RENDERING,
            phaseLabel = ExportPhase.RENDERING.defaultLabel,
            renderedFrames = 0,
            totalFrames = safeTotalFrames
        )
    }

    fun onPaused(nowMs: Long): ExportProgressSnapshot {
        if (pausedStartMs == null) {
            pausedStartMs = nowMs
        }
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = ExportPhase.PAUSED,
            phaseLabel = ExportPhase.PAUSED.defaultLabel,
            renderedFrames = lastRenderedFrames,
            totalFrames = safeTotalFrames,
            currentFps = 0.0,
            etaSeconds = null,
            isPaused = true
        )
    }

    fun onResumed(nowMs: Long): ExportProgressSnapshot {
        val pStart = pausedStartMs
        if (pStart != null && nowMs >= pStart) {
            totalPausedMs += (nowMs - pStart)
        }
        pausedStartMs = null
        lastFrameSampleTimeMs = nowMs
        lastFrameSampleIndex = lastRenderedFrames
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = lastPhase,
            phaseLabel = lastPhase.defaultLabel,
            renderedFrames = lastRenderedFrames,
            totalFrames = safeTotalFrames,
            currentFps = smoothedFps,
            etaSeconds = computeEtaSeconds(lastRenderedFrames, smoothedFps),
            isPaused = false
        )
    }

    fun onFrameCompleted(completedFrames: Int, nowMs: Long): ExportProgressSnapshot {
        val clampedFrames = completedFrames.coerceIn(0, safeTotalFrames)
        lastRenderedFrames = clampedFrames
        lastPhase = ExportPhase.RENDERING

        val renderFrac = clampedFrames.toFloat() / safeTotalFrames.toFloat()
        val p = WEIGHT_PREPARE_END + renderFrac * (WEIGHT_RENDER_END - WEIGHT_PREPARE_END)
        currentProgress = max(currentProgress, p.coerceIn(0f, WEIGHT_RENDER_END))

        val activeElapsedMs = (nowMs - renderStartTimeMs - totalPausedMs).coerceAtLeast(1L)
        val deltaMs = nowMs - lastFrameSampleTimeMs
        val deltaFrames = clampedFrames - lastFrameSampleIndex
        if (deltaMs >= 350L && deltaFrames > 0) {
            val instantFps = (deltaFrames.toDouble() * 1000.0) / deltaMs.toDouble()
            smoothedFps = if (smoothedFps <= 0.0) {
                instantFps
            } else {
                smoothedFps * 0.72 + instantFps * 0.28
            }
            lastFrameSampleTimeMs = nowMs
            lastFrameSampleIndex = clampedFrames
        } else if (smoothedFps <= 0.0 && clampedFrames >= 3 && activeElapsedMs >= 100L) {
            smoothedFps = (clampedFrames.toDouble() * 1000.0) / activeElapsedMs.toDouble()
        }

        val etaSec = computeEtaSeconds(clampedFrames, smoothedFps)
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = ExportPhase.RENDERING,
            phaseLabel = ExportPhase.RENDERING.defaultLabel,
            renderedFrames = clampedFrames,
            totalFrames = safeTotalFrames,
            currentFps = smoothedFps,
            etaSeconds = etaSec,
            isPaused = false
        )
    }

    fun onFinalizing(subFraction: Float = 0.5f): ExportProgressSnapshot {
        val f = subFraction.coerceIn(0f, 1f)
        val p = WEIGHT_RENDER_END + f * (WEIGHT_FINALIZE_END - WEIGHT_RENDER_END)
        currentProgress = max(currentProgress, p)
        lastPhase = ExportPhase.FINALIZING
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = ExportPhase.FINALIZING,
            phaseLabel = ExportPhase.FINALIZING.defaultLabel,
            renderedFrames = safeTotalFrames,
            totalFrames = safeTotalFrames,
            currentFps = smoothedFps,
            etaSeconds = null
        )
    }

    fun onVerifying(): ExportProgressSnapshot {
        currentProgress = max(currentProgress, WEIGHT_FINALIZE_END + (WEIGHT_VERIFY_END - WEIGHT_FINALIZE_END) * 0.5f)
        lastPhase = ExportPhase.VERIFYING
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = ExportPhase.VERIFYING,
            phaseLabel = ExportPhase.VERIFYING.defaultLabel,
            renderedFrames = safeTotalFrames,
            totalFrames = safeTotalFrames,
            currentFps = smoothedFps,
            etaSeconds = null
        )
    }

    fun onSaving(copiedBytes: Long, totalBytes: Long): ExportProgressSnapshot {
        val frac = if (totalBytes > 0L) {
            (copiedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            1f
        }
        val p = WEIGHT_VERIFY_END + frac * (WEIGHT_SAVE_END - WEIGHT_VERIFY_END)
        currentProgress = max(currentProgress, p.coerceIn(0f, 0.999f))
        lastPhase = ExportPhase.SAVING
        return ExportProgressSnapshot(
            progress = currentProgress,
            phase = ExportPhase.SAVING,
            phaseLabel = ExportPhase.SAVING.defaultLabel,
            renderedFrames = safeTotalFrames,
            totalFrames = safeTotalFrames,
            currentFps = smoothedFps,
            etaSeconds = null
        )
    }

    fun onCompleted(): ExportProgressSnapshot {
        currentProgress = 1f
        lastPhase = ExportPhase.COMPLETED
        return ExportProgressSnapshot(
            progress = 1f,
            phase = ExportPhase.COMPLETED,
            phaseLabel = ExportPhase.COMPLETED.defaultLabel,
            renderedFrames = safeTotalFrames,
            totalFrames = safeTotalFrames,
            currentFps = smoothedFps,
            etaSeconds = 0L
        )
    }

    private fun computeEtaSeconds(completedFrames: Int, fps: Double): Long? {
        if (fps <= 0.1 || completedFrames < 2) return null
        val remainingFrames = (safeTotalFrames - completedFrames).coerceAtLeast(0)
        if (remainingFrames == 0) return 1L
        val renderRemSec = remainingFrames.toDouble() / fps
        // Add a modest 1.5s overhead for muxer finalize + verify + MediaStore copy
        return (renderRemSec + 1.5).roundToLong().coerceAtLeast(1L)
    }
}

/**
 * Lock-free, zero-busy-wait Pause / Resume / Cancel gate for the offline export loop.
 *
 * Designed so UI/Main Thread calls ([pause], [resume], [cancel], [isPaused], [isCancelled])
 * are strictly lock-free atomic operations that can NEVER block or cause ANRs:
 * - Calling [pause] causes the export coroutine to suspend cleanly at the next frame boundary
 *   via [awaitIfPausedSuspend] without holding any OS thread blocked.
 * - Calling [resume] wakes the suspended export immediately.
 * - Calling [cancel] wakes any paused worker immediately and makes await return `false`.
 */
class ExportPauseGate {
    companion object {
        private const val STATE_RUNNING = 0
        private const val STATE_PAUSED = 1
        private const val STATE_CANCELLED = 2
    }

    private val state = AtomicInteger(STATE_RUNNING)
    private val resumeDeferred = AtomicReference<CompletableDeferred<Boolean>?>(null)
    private val resumeLatch = AtomicReference<CountDownLatch?>(null)

    fun reset() {
        state.set(STATE_RUNNING)
        resumeDeferred.getAndSet(null)?.complete(true)
        resumeLatch.getAndSet(null)?.countDown()
    }

    fun pause(): Boolean = state.compareAndSet(STATE_RUNNING, STATE_PAUSED)

    fun resume(): Boolean {
        if (!state.compareAndSet(STATE_PAUSED, STATE_RUNNING)) {
            return false
        }
        resumeDeferred.getAndSet(null)?.complete(true)
        resumeLatch.getAndSet(null)?.countDown()
        return true
    }

    fun cancel() {
        state.set(STATE_CANCELLED)
        resumeDeferred.getAndSet(null)?.complete(false)
        resumeLatch.getAndSet(null)?.countDown()
    }

    fun isPaused(): Boolean = state.get() == STATE_PAUSED

    fun isCancelled(): Boolean = state.get() == STATE_CANCELLED

    /**
     * Non-blocking coroutine suspension while paused (zero blocked threads, zero lock contention).
     * Invokes [onEnterPause] once before suspending and [onExitPause] once upon resuming.
     *
     * @return `true` if execution should continue, `false` if cancelled.
     */
    suspend fun awaitIfPausedSuspend(
        onEnterPause: () -> Unit = {},
        onExitPause: () -> Unit = {}
    ): Boolean {
        val initial = state.get()
        if (initial == STATE_CANCELLED) return false
        if (initial == STATE_RUNNING) return true

        onEnterPause()
        var shouldContinue = true
        while (true) {
            when (state.get()) {
                STATE_CANCELLED -> {
                    shouldContinue = false
                    break
                }
                STATE_RUNNING -> {
                    shouldContinue = true
                    break
                }
            }
            val signal = CompletableDeferred<Boolean>()
            resumeDeferred.set(signal)
            // Double-check after publishing signal to prevent any lost-wakeup race
            when (state.get()) {
                STATE_CANCELLED -> {
                    resumeDeferred.compareAndSet(signal, null)
                    signal.complete(false)
                    shouldContinue = false
                    break
                }
                STATE_RUNNING -> {
                    resumeDeferred.compareAndSet(signal, null)
                    signal.complete(true)
                    shouldContinue = true
                    break
                }
            }
            shouldContinue = signal.await()
        }
        if (shouldContinue && state.get() != STATE_CANCELLED) {
            onExitPause()
            return state.get() != STATE_CANCELLED
        }
        return false
    }

    /**
     * Synchronous pause waiter for non-coroutine callers and JVM unit tests.
     * Invokes [onEnterPause] once before parking and [onExitPause] once upon resuming.
     *
     * @return `true` if execution should continue, `false` if cancelled (or interrupted).
     */
    fun awaitIfPaused(
        onEnterPause: () -> Unit = {},
        onExitPause: () -> Unit = {}
    ): Boolean {
        val initial = state.get()
        if (initial == STATE_CANCELLED) return false
        if (initial == STATE_RUNNING) return true

        onEnterPause()
        var shouldContinue = true
        while (true) {
            when (state.get()) {
                STATE_CANCELLED -> {
                    shouldContinue = false
                    break
                }
                STATE_RUNNING -> {
                    shouldContinue = true
                    break
                }
            }
            val latch = CountDownLatch(1)
            resumeLatch.set(latch)
            when (state.get()) {
                STATE_CANCELLED -> {
                    resumeLatch.compareAndSet(latch, null)
                    latch.countDown()
                    shouldContinue = false
                    break
                }
                STATE_RUNNING -> {
                    resumeLatch.compareAndSet(latch, null)
                    latch.countDown()
                    shouldContinue = true
                    break
                }
            }
            try {
                latch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                resumeLatch.compareAndSet(latch, null)
                return false
            }
        }
        if (shouldContinue && state.get() != STATE_CANCELLED) {
            onExitPause()
            return state.get() != STATE_CANCELLED
        }
        return false
    }
}
