package com.flowcut.app.storage

/**
 * Pure-Kotlin progress aggregator and codec stall-watchdog helper for media clip import.
 *
 * Ensures multi-clip imports report smooth, monotonically advancing overall progress (0f..1f)
 * across probe, byte-copy, remux, and downscale transcode stages, and prevents MediaCodec
 * stall loops from freezing the import dialog indefinitely.
 */
object ImportProgressMath {

    fun overallProgress(
        itemIndex: Int,
        totalItems: Int,
        itemFraction: Float
    ): Float {
        if (totalItems <= 0) return 1f
        val safeIndex = itemIndex.coerceIn(0, totalItems - 1)
        val safeItemFrac = itemFraction.coerceIn(0f, 1f)
        return ((safeIndex.toFloat() + safeItemFrac) / totalItems.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Combines two-stage import progress: e.g. probe stage (0..15%) + copy/prepare stage (15..100%).
     */
    fun stageProgress(
        stageStart: Float,
        stageEnd: Float,
        localFraction: Float
    ): Float {
        val lo = stageStart.coerceIn(0f, 1f)
        val hi = stageEnd.coerceIn(lo, 1f)
        return (lo + (hi - lo) * localFraction.coerceIn(0f, 1f)).coerceIn(0f, 1f)
    }

    fun copyFraction(bytesCopied: Long, totalBytes: Long): Float {
        if (totalBytes <= 0L) return 0f
        return (bytesCopied.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
    }
}

/**
 * Tracks forward progress during MediaCodec transcoding so a stalled hardware/software codec
 * aborts cleanly instead of spinning forever on "Importing...".
 */
class CodecStallWatchdog(
    private val maxStallIterations: Int = 250,
    private val maxStallDurationMs: Long = 12_000L
) {
    private var idleIterations: Int = 0
    private var lastProgressMs: Long = Long.MIN_VALUE

    fun recordProgress(nowMs: Long) {
        idleIterations = 0
        lastProgressMs = nowMs
    }

    /**
     * Records a loop iteration where neither decoder nor encoder made progress.
     * Returns true when the stall threshold is exceeded and transcoding must abort.
     */
    fun recordIdle(nowMs: Long): Boolean {
        if (lastProgressMs == Long.MIN_VALUE) {
            lastProgressMs = nowMs
        }
        idleIterations++
        val elapsedMs = nowMs - lastProgressMs
        return idleIterations >= maxStallIterations || elapsedMs >= maxStallDurationMs
    }
}
