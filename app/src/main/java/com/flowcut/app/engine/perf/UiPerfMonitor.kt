package com.flowcut.app.engine.perf

import java.util.concurrent.atomic.AtomicInteger

/**
 * Lock-free, zero-allocation UI frame jank sampler fed by AndroidX JankStats.
 * Reports sliding-window UI jank percentage to [QualityGovernor] without heap allocations.
 */
object UiPerfMonitor {
    private val windowFrames = AtomicInteger(0)
    private val windowJankFrames = AtomicInteger(0)

    fun recordFrame(frameDurationUiNanos: Long, isJank: Boolean) {
        windowFrames.incrementAndGet()
        if (isJank || frameDurationUiNanos > 24_000_000L) {
            windowJankFrames.incrementAndGet()
        }
    }

    fun sampleWindowJankPct(): Float {
        val total = windowFrames.getAndSet(0)
        val jank = windowJankFrames.getAndSet(0)
        if (total <= 0) return 0f
        return (jank.toFloat() / total.toFloat()) * 100f
    }

    fun reset() {
        windowFrames.set(0)
        windowJankFrames.set(0)
    }
}
