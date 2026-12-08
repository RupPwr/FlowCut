package com.flowcut.app.engine

import com.flowcut.app.engine.perf.Level
import java.util.concurrent.ConcurrentHashMap

/**
 * Scheduling priority tier for cooperative software PIP decoding.
 * Higher-priority layers (cold starts and lagging healthy layers) preempt steady or
 * fault-isolated layers while strict starvation bounds guarantee forward progress for all.
 */
enum class PipSchedulePriority(val rank: Int) {
    /** Cold-start PIP waiting for its very first visible frame (never stay blank). */
    COLD_START(3),
    /** Healthy PIP layer lagging behind the master timeline clock (needs immediate catch-up). */
    LAGGING_HEALTHY(2),
    /** Healthy PIP layer tracking smoothly within target cadence. */
    STEADY_HEALTHY(1),
    /**
     * Slow/stalled/over-budget PIP isolated so its latency or decoder hiccups NEVER
     * starve sibling PIP layers, Main Clip playback, or UI responsiveness.
     */
    FAULT_ISOLATED(0)
}

/**
 * Immutable snapshot of a single PIP layer's real-time decode health and isolation state.
 */
data class PipLayerHealthSnapshot(
    val itemId: String,
    val emaFrameDecodeMs: Long,
    val lastLagUs: Long,
    val consecutiveSlowSlices: Int,
    val isFaultIsolated: Boolean,
    val faultIsolatedUntilMs: Long,
    val lastSliceAtMs: Long
)

/**
 * Pure-Kotlin coordinated multi-layer PIP scheduler & single-layer fault-isolation controller.
 *
 * Design principles:
 * - Zero `android.*` imports for 100% deterministic JVM unit & stress testing.
 * - Zero heap allocations on steady-state per-slice telemetry updates (mutates pre-existing
 *   per-layer slot objects in place).
 * - Single-layer fault isolation: if one PIP layer (e.g., an un-proxied 4K HEVC/high-bitrate clip
 *   or damaged stream) repeatedly exceeds decode latency budgets or produces zero output across
 *   multiple slices, ONLY that layer enters a time-bounded fault-isolation window:
 *   1. Its cooperative SW gate priority drops to [PipSchedulePriority.FAULT_ISOLATED] so healthy
 *      sibling PIP layers (1..3) and Main Clip proceed at full cadence without stuttering.
 *   2. Its per-slice decode budget shrinks so it never monopolizes the SW gate.
 *   3. It NEVER blocks [PlaybackReadinessPolicy] when the user taps Play.
 *   4. Once its decode latency recovers or the isolation window expires, it automatically promotes
 *      back to full healthy cadence without hiding the PIP or degrading export quality.
 */
class PipMultiLayerScheduler {

    private class MutableLayerHealth(val itemId: String) {
        @Volatile var emaFrameDecodeMs: Long = 0L
        @Volatile var lastLagUs: Long = 0L
        @Volatile var consecutiveSlowSlices: Int = 0
        @Volatile var consecutiveHealthySlices: Int = 0
        @Volatile var faultIsolatedUntilMs: Long = 0L
        @Volatile var lastSliceAtMs: Long = 0L
    }

    private val layerHealth = ConcurrentHashMap<String, MutableLayerHealth>(8)

    /**
     * Zero-allocation hot-path telemetry update mutating the per-layer slot in place.
     * Returns `true` when the layer is currently fault-isolated.
     * Read updated EMA via [getLayerEmaDecodeMs] without allocating a snapshot object.
     */
    fun updateSliceTelemetry(
        itemId: String,
        sliceElapsedMs: Long,
        framesDecoded: Int,
        lagUs: Long,
        nowMs: Long,
        activePipCount: Int,
        isColdStart: Boolean
    ): Boolean {
        val slot = layerHealth.computeIfAbsent(itemId) { MutableLayerHealth(it) }
        val safeElapsed = sliceElapsedMs.coerceAtLeast(1L)
        val perFrameMs = if (framesDecoded > 0) {
            (safeElapsed / framesDecoded.toLong()).coerceAtLeast(1L)
        } else {
            safeElapsed
        }

        val prevEma = slot.emaFrameDecodeMs
        val newEma = if (prevEma <= 0L) {
            perFrameMs
        } else {
            // Fast-reacting integer EMA (alpha = 0.35) with zero float/object allocations
            ((prevEma * 65L) + (perFrameMs * 35L)) / 100L
        }
        slot.emaFrameDecodeMs = newEma
        slot.lastLagUs = lagUs.coerceAtLeast(0L)
        slot.lastSliceAtMs = nowMs

        val slowThresholdMs = slowSliceThresholdMs(activePipCount)
        val isSlowOrStalled = !isColdStart && (
            (framesDecoded == 0 && safeElapsed >= slowThresholdMs) ||
                perFrameMs >= slowThresholdMs ||
                lagUs >= SEVERE_LAG_ISOLATION_US
            )

        if (isSlowOrStalled) {
            slot.consecutiveSlowSlices = (slot.consecutiveSlowSlices + 1).coerceAtMost(100)
            slot.consecutiveHealthySlices = 0
            if (shouldFaultIsolateLayer(
                    consecutiveSlowSlices = slot.consecutiveSlowSlices,
                    emaFrameDecodeMs = newEma,
                    lagUs = lagUs,
                    activePipCount = activePipCount
                )
            ) {
                val durationMs = computeFaultIsolationWindowMs(slot.consecutiveSlowSlices, activePipCount)
                slot.faultIsolatedUntilMs = maxOf(slot.faultIsolatedUntilMs, nowMs + durationMs)
            }
        } else if (framesDecoded > 0 && perFrameMs < slowThresholdMs) {
            slot.consecutiveHealthySlices = (slot.consecutiveHealthySlices + 1).coerceAtMost(100)
            if (slot.consecutiveHealthySlices >= HEALTHY_RECOVERY_SLICES) {
                slot.consecutiveSlowSlices = 0
                if (nowMs >= slot.faultIsolatedUntilMs || perFrameMs <= (slowThresholdMs / 2L).coerceAtLeast(6L)) {
                    slot.faultIsolatedUntilMs = 0L
                }
            }
        }

        return nowMs < slot.faultIsolatedUntilMs
    }

    /**
     * Updates slice telemetry and returns an immutable [PipLayerHealthSnapshot] (for diagnostics
     * and tests). Hot render/decode loops should prefer zero-alloc [updateSliceTelemetry].
     */
    fun recordSliceTelemetry(
        itemId: String,
        sliceElapsedMs: Long,
        framesDecoded: Int,
        lagUs: Long,
        nowMs: Long,
        activePipCount: Int,
        isColdStart: Boolean
    ): PipLayerHealthSnapshot {
        val isolated = updateSliceTelemetry(
            itemId = itemId,
            sliceElapsedMs = sliceElapsedMs,
            framesDecoded = framesDecoded,
            lagUs = lagUs,
            nowMs = nowMs,
            activePipCount = activePipCount,
            isColdStart = isColdStart
        )
        val slot = layerHealth[itemId]!!
        return PipLayerHealthSnapshot(
            itemId = itemId,
            emaFrameDecodeMs = slot.emaFrameDecodeMs,
            lastLagUs = slot.lastLagUs,
            consecutiveSlowSlices = slot.consecutiveSlowSlices,
            isFaultIsolated = isolated,
            faultIsolatedUntilMs = slot.faultIsolatedUntilMs,
            lastSliceAtMs = slot.lastSliceAtMs
        )
    }

    /**
     * Immediately places [itemId] into fault-isolation (e.g., when [CodecWatchdog] detects a
     * stalled OEM MediaCodec) so sibling PiP layers and playback readiness never block on it.
     */
    fun forceFaultIsolate(itemId: String, nowMs: Long, durationMs: Long = 3_000L) {
        val slot = layerHealth.computeIfAbsent(itemId) { MutableLayerHealth(it) }
        slot.consecutiveSlowSlices = maxOf(slot.consecutiveSlowSlices, 3)
        slot.consecutiveHealthySlices = 0
        slot.faultIsolatedUntilMs = maxOf(slot.faultIsolatedUntilMs, nowMs + durationMs.coerceAtLeast(500L))
        slot.lastSliceAtMs = nowMs
    }

    fun isLayerFaultIsolated(itemId: String, nowMs: Long): Boolean {
        val slot = layerHealth[itemId] ?: return false
        return nowMs < slot.faultIsolatedUntilMs
    }

    fun getEmaFrameDecodeMs(itemId: String): Long {
        return layerHealth[itemId]?.emaFrameDecodeMs ?: 0L
    }

    fun getLayerEmaDecodeMs(itemId: String): Long = getEmaFrameDecodeMs(itemId)

    fun resolvePriority(
        itemId: String,
        isColdStart: Boolean,
        isPaused: Boolean,
        isScrubbing: Boolean,
        lagUs: Long,
        frameDurationUs: Long,
        nowMs: Long
    ): PipSchedulePriority {
        if (isColdStart || isPaused || isScrubbing) {
            return PipSchedulePriority.COLD_START
        }
        val slot = layerHealth[itemId]
        if (slot != null && nowMs < slot.faultIsolatedUntilMs) {
            return PipSchedulePriority.FAULT_ISOLATED
        }
        val safeFrameUs = frameDurationUs.coerceIn(16_000L, 120_000L)
        if (lagUs >= maxOf(safeFrameUs * 2L, 80_000L)) {
            return PipSchedulePriority.LAGGING_HEALTHY
        }
        return PipSchedulePriority.STEADY_HEALTHY
    }

    fun computeAdaptiveSliceBudgetMs(
        baseSwSliceBudgetMs: Long,
        itemId: String,
        activePipCount: Int,
        isColdStart: Boolean,
        isPaused: Boolean,
        governorLevel: Level,
        nowMs: Long
    ): Long {
        if (isColdStart) return maxOf(baseSwSliceBudgetMs, 32L).coerceAtMost(42L)
        if (isPaused) return maxOf(baseSwSliceBudgetMs, 28L).coerceAtMost(36L)

        val isolated = isLayerFaultIsolated(itemId, nowMs)
        val safeActive = activePipCount.coerceIn(1, PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
        return computeSliceBudgetForState(
            baseSwSliceBudgetMs = baseSwSliceBudgetMs,
            isFaultIsolated = isolated,
            activePipCount = safeActive,
            governorLevel = governorLevel
        )
    }

    fun removeLayer(itemId: String) {
        layerHealth.remove(itemId)
    }

    fun clear() {
        layerHealth.clear()
    }

    fun snapshot(itemId: String, nowMs: Long): PipLayerHealthSnapshot? {
        val slot = layerHealth[itemId] ?: return null
        return PipLayerHealthSnapshot(
            itemId = slot.itemId,
            emaFrameDecodeMs = slot.emaFrameDecodeMs,
            lastLagUs = slot.lastLagUs,
            consecutiveSlowSlices = slot.consecutiveSlowSlices,
            isFaultIsolated = nowMs < slot.faultIsolatedUntilMs,
            faultIsolatedUntilMs = slot.faultIsolatedUntilMs,
            lastSliceAtMs = slot.lastSliceAtMs
        )
    }

    companion object {
        const val SEVERE_LAG_ISOLATION_US: Long = 450_000L
        const val MIN_SLOW_SLICES_FOR_ISOLATION: Int = 3
        const val HEALTHY_RECOVERY_SLICES: Int = 3
        const val BASE_FAULT_ISOLATION_MS: Long = 1_500L
        const val MAX_FAULT_ISOLATION_MS: Long = 4_000L

        fun slowSliceThresholdMs(activePipCount: Int): Long {
            return when (activePipCount.coerceIn(1, PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)) {
                1 -> 28L
                2 -> 20L
                3 -> 16L
                else -> 13L
            }
        }

        fun shouldFaultIsolateLayer(
            consecutiveSlowSlices: Int,
            emaFrameDecodeMs: Long,
            lagUs: Long,
            activePipCount: Int
        ): Boolean {
            // Single-layer isolation only activates when multiple PIPs compete OR a single layer is severely stalled.
            if (activePipCount <= 1) {
                return consecutiveSlowSlices >= 5 && (emaFrameDecodeMs >= 40L || lagUs >= 900_000L)
            }
            if (consecutiveSlowSlices >= MIN_SLOW_SLICES_FOR_ISOLATION) return true
            return consecutiveSlowSlices >= 2 && lagUs >= SEVERE_LAG_ISOLATION_US && emaFrameDecodeMs >= slowSliceThresholdMs(activePipCount)
        }

        fun computeFaultIsolationWindowMs(consecutiveSlowSlices: Int, activePipCount: Int): Long {
            val scale = (consecutiveSlowSlices - MIN_SLOW_SLICES_FOR_ISOLATION + 1).coerceIn(1, 3)
            val base = if (activePipCount >= 3) BASE_FAULT_ISOLATION_MS else 1_200L
            return (base * scale).coerceAtMost(MAX_FAULT_ISOLATION_MS)
        }

        fun computeSliceBudgetForState(
            baseSwSliceBudgetMs: Long,
            isFaultIsolated: Boolean,
            activePipCount: Int,
            governorLevel: Level
        ): Long {
            val safeBase = baseSwSliceBudgetMs.coerceIn(10L, 32L)
            if (isFaultIsolated) {
                // Keep fault-isolated layer slices tight so healthy sibling PIPs never wait long on the SW gate.
                return when {
                    activePipCount >= 3 -> 10L
                    activePipCount == 2 -> 12L
                    else -> 14L
                }
            }
            return when (governorLevel) {
                Level.MINIMAL -> minOf(safeBase, 16L)
                Level.REDUCED -> minOf(safeBase, 18L)
                Level.FULL -> safeBase
            }
        }

        /**
         * Determines whether a lagging PIP stream should perform a zero-rewind forward sync-keyframe
         * leap instead of linearly decoding dozens of dead frames or rewinding backwards inside the
         * same GOP.
         *
         * Returns true ONLY when:
         * - Playback is moving forward (`targetUs > currentDecoderPtsUs`),
         * - Lag exceeds a meaningful catch-up threshold (>= 280ms for SW / fault-isolated, or >= 600ms for HW),
         * - AND we are NOT inside a proven same-GOP guard window (`noForwardSeekUntilUs`),
         * - AND a forward sync keyframe is plausibly at/before `targetUs` beyond `currentDecoderPtsUs`
         *   (`lastSeenSyncPtsUs + estimatedGopUs <= targetUs` or `lagUs >= estimatedGopUs`).
         */
        fun shouldAttemptForwardSyncLeap(
            targetUs: Long,
            currentDecoderPtsUs: Long,
            lastSeenSyncPtsUs: Long,
            estimatedGopUs: Long,
            noForwardSeekUntilUs: Long,
            isUsingHardwareCodec: Boolean,
            isFaultIsolated: Boolean,
            isPaused: Boolean,
            isScrubbing: Boolean
        ): Boolean {
            if (isPaused || isScrubbing || currentDecoderPtsUs < 0L) return false
            val lagUs = targetUs - currentDecoderPtsUs
            if (lagUs <= 0L) return false
            if (noForwardSeekUntilUs > 0L && targetUs < noForwardSeekUntilUs) return false

            val minLeapLagUs = when {
                isFaultIsolated -> 220_000L
                !isUsingHardwareCodec -> 320_000L
                else -> 650_000L
            }
            if (lagUs < minLeapLagUs) return false

            val safeGopUs = estimatedGopUs.coerceIn(33_333L, 4_000_000L)
            if (lastSeenSyncPtsUs >= 0L) {
                return targetUs >= lastSeenSyncPtsUs + safeGopUs
            }
            return lagUs >= safeGopUs
        }

        /**
         * Returns true if a PIP layer should be awaited by `areActivePipsReadyForPlayback()`.
         * Permanently failed or fault-isolated PIP layers NEVER block Play startup for Main Clip
         * or healthy sibling PIP layers.
         */
        fun isLayerEligibleForReadinessWait(
            isFailed: Boolean,
            isFaultIsolated: Boolean,
            streamDisabled: Boolean
        ): Boolean {
            return !isFailed && !isFaultIsolated && !streamDisabled
        }
    }
}
