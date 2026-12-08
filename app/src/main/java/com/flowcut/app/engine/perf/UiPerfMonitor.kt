package com.flowcut.app.engine.perf

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight lock-free UI jank tracker feeding [QualityGovernor] and [TimelineAdaptivePolicy].
 *
 * Tracks per-window jank percentage for [EditorViewModel] periodic sampling and detects
 * short bursts of consecutive severe UI frames (>32ms) so timeline rendering and background
 * thumbnail decoding yield immediately during transient frame pressure.
 */
object UiPerfMonitor {

    /**
     * Minimum UI frame duration (18.5ms) before a JankStats flag counts toward preview quality
     * downgrade. On 90Hz/120Hz Android 13-16 displays (e.g. OPPO K14x 5G), JankStats flags
     * smooth 9ms-15ms frames as jank relative to the 8.33ms 120Hz budget even though 60fps
     * video preview has plenty of headroom.
     */
    const val EFFECTIVE_JANK_NS: Long = 18_500_000L
    private const val SEVERE_JANK_NS: Long = 32_000_000L
    private const val SEVERE_BURST_COUNT: Int = 3
    private const val TRANSIENT_PRESSURE_HOLD_NS: Long = 2_000_000_000L

    private val windowTotalFrames = AtomicInteger(0)
    private val windowJankFrames = AtomicInteger(0)
    private val consecutiveSevereJanks = AtomicInteger(0)
    private val pressureUntilNs = AtomicLong(0L)

    fun recordFrame(
        frameDurationUiNanos: Long,
        isJank: Boolean,
        nowNs: Long = System.nanoTime()
    ) {
        windowTotalFrames.incrementAndGet()
        val effectiveJank = isJank && (frameDurationUiNanos <= 0L || frameDurationUiNanos >= EFFECTIVE_JANK_NS)
        if (effectiveJank) {
            windowJankFrames.incrementAndGet()
        }
        if (effectiveJank && frameDurationUiNanos >= SEVERE_JANK_NS) {
            val streak = consecutiveSevereJanks.incrementAndGet()
            if (streak >= SEVERE_BURST_COUNT) {
                val targetUntil = nowNs + TRANSIENT_PRESSURE_HOLD_NS
                var prev = pressureUntilNs.get()
                while (targetUntil > prev && !pressureUntilNs.compareAndSet(prev, targetUntil)) {
                    prev = pressureUntilNs.get()
                }
            }
        } else {
            consecutiveSevereJanks.set(0)
        }
    }

    fun isTransientUiPressureActive(nowNs: Long = System.nanoTime()): Boolean {
        val until = pressureUntilNs.get()
        return until > 0L && nowNs < until
    }

    fun sampleWindowJankPct(): Float {
        val total = windowTotalFrames.getAndSet(0)
        val jank = windowJankFrames.getAndSet(0)
        if (total <= 0) return 0f
        return ((jank.coerceIn(0, total).toFloat() * 100f) / total.toFloat())
    }

    fun reset() {
        windowTotalFrames.set(0)
        windowJankFrames.set(0)
        consecutiveSevereJanks.set(0)
        pressureUntilNs.set(0L)
    }
}
