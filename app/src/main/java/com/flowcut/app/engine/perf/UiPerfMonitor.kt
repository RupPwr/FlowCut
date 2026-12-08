package com.flowcut.app.engine.perf

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free, zero-allocation UI / Timeline frame pacing telemetry collector fed by
 * MainActivity's JankStats listener and sampled by the Editor performance governor.
 *
 * Also tracks short-term consecutive severe UI jank bursts so the Timeline can adapt
 * within ~100ms instead of waiting for the 3-second governor window when scrolling
 * many simultaneous layers on low-end Android 11+ hardware.
 */
object UiPerfMonitor {
    private const val SEVERE_JANK_NANOS = 32_000_000L // >= 2 frames dropped on 60Hz
    private const val PRESSURE_HOLD_NANOS = 2_000_000_000L // decay pressure after 2s smooth frames

    private val totalFrames = AtomicLong(0L)
    private val jankFrames = AtomicLong(0L)
    private val severeJankStreak = AtomicInteger(0)
    private val lastSevereJankNs = AtomicLong(0L)

    @Volatile
    private var lastSampledTotalFrames: Long = 0L

    @Volatile
    private var lastSampledJankFrames: Long = 0L

    /**
     * Records a single UI frame from JankStats. Zero allocations, safe on any thread.
     */
    fun recordFrame(frameDurationUiNanos: Long, isJank: Boolean, nowNs: Long = System.nanoTime()) {
        totalFrames.incrementAndGet()
        if (isJank && frameDurationUiNanos > 20_000_000L) {
            jankFrames.incrementAndGet()
            if (frameDurationUiNanos >= SEVERE_JANK_NANOS) {
                severeJankStreak.incrementAndGet()
                lastSevereJankNs.set(nowNs)
            } else {
                // Mild single-frame hiccup halves the severe streak slowly
                val cur = severeJankStreak.get()
                if (cur > 0) severeJankStreak.compareAndSet(cur, cur - 1)
            }
        } else {
            val cur = severeJankStreak.get()
            if (cur > 0) severeJankStreak.compareAndSet(cur, 0)
        }
    }

    /**
     * Returns UI jank percentage in [0f, 100f] since the previous call to [sampleWindowJankPct],
     * or 0f if fewer than [minFrames] frames rendered in that window.
     */
    fun sampleWindowJankPct(minFrames: Long = 10L): Float {
        val curTotal = totalFrames.get()
        val curJank = jankFrames.get()
        val dTotal = curTotal - lastSampledTotalFrames
        val dJank = curJank - lastSampledJankFrames
        lastSampledTotalFrames = curTotal
        lastSampledJankFrames = curJank
        if (dTotal < minFrames || dJank <= 0L) return 0f
        return ((dJank.toFloat() / dTotal.toFloat()) * 100f).coerceIn(0f, 100f)
    }

    /**
     * True while recent consecutive severe UI frame drops indicate live scroll/draw contention.
     * Automatically decays after [PRESSURE_HOLD_NANOS] without severe jank.
     */
    fun isTransientUiPressureActive(nowNs: Long = System.nanoTime()): Boolean {
        if (severeJankStreak.get() >= 3) return true
        val lastNs = lastSevereJankNs.get()
        return lastNs != 0L && (nowNs - lastNs) in 0L..PRESSURE_HOLD_NANOS && severeJankStreak.get() > 0
    }

    fun reset() {
        totalFrames.set(0L)
        jankFrames.set(0L)
        severeJankStreak.set(0)
        lastSevereJankNs.set(0L)
        lastSampledTotalFrames = 0L
        lastSampledJankFrames = 0L
    }
}
