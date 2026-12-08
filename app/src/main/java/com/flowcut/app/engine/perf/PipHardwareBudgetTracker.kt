package com.flowcut.app.engine.perf

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free runtime hardware PiP decoder budget tracker with cooldown-based gradual recovery.
 *
 * When a hardware `MediaCodec` throws `ERROR_RECLAIMED` or `ERROR_INSUFFICIENT_RESOURCE`,
 * [recordExhaustion] immediately ratchets the live HW admission cap down by 1 (floor 0) so
 * sibling PiP layers route straight to cooperatively paced software decode without stalling.
 *
 * After a transient VPU spike (e.g., background camera or export), sustained stable playback
 * for [recoveryCooldownMs] (default 30s) without further exhaustion errors gradually restores
 * the cap by `+1` up to the device matrix limit — unless [DeviceQuirks.preferSoftwarePipDecode]
 * explicitly mandates software-only PiP decoding.
 *
 * Pure Kotlin (zero `android.*` dependencies) for deterministic JVM unit testing.
 */
class PipHardwareBudgetTracker(
    val recoveryCooldownMs: Long = DEFAULT_RECOVERY_COOLDOWN_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val liveCap = AtomicInteger(Int.MAX_VALUE)
    private val lastBudgetEventMs = AtomicLong(0L)

    /** Current raw cap (`Int.MAX_VALUE` means unrestricted by exhaustion). */
    val currentCap: Int
        get() = liveCap.get()

    /**
     * Resolves the effective runtime HW PiP decoder cap against [baseMaxHwDecoders] and
     * [preferSoftwarePipDecode].
     */
    fun effectiveCap(
        baseMaxHwDecoders: Int,
        preferSoftwarePipDecode: Boolean = false
    ): Int {
        if (preferSoftwarePipDecode) return 0
        val safeBase = baseMaxHwDecoders.coerceAtLeast(0)
        return minOf(liveCap.get(), safeBase)
    }

    /**
     * Immediately ratchets the HW admission cap down by 1 (floor 0) and restarts the
     * recovery cooldown timer from [nowMs].
     */
    fun recordExhaustion(
        baseMaxHwDecoders: Int,
        nowMs: Long = clockMs()
    ): Int {
        val safeBase = baseMaxHwDecoders.coerceAtLeast(0)
        lastBudgetEventMs.set(nowMs)
        while (true) {
            val cur = liveCap.get()
            val effectiveCur = minOf(cur, safeBase)
            val next = (effectiveCur - 1).coerceAtLeast(0)
            if (liveCap.compareAndSet(cur, next)) {
                return next
            }
        }
    }

    /**
     * Gradually restores the HW admission cap by `+1` up to [baseMaxHwDecoders] after
     * [recoveryCooldownMs] of sustained active playback without exhaustion events.
     *
     * Never restores HW admission when [preferSoftwarePipDecode] is true.
     * Lock-free and zero-allocation on the 60fps preview loop.
     */
    fun maybeRecover(
        baseMaxHwDecoders: Int,
        preferSoftwarePipDecode: Boolean,
        isActivelyPlaying: Boolean,
        nowMs: Long = clockMs()
    ): Int {
        if (preferSoftwarePipDecode) return 0
        val safeBase = baseMaxHwDecoders.coerceAtLeast(0)
        val cur = liveCap.get()
        if (cur >= safeBase || cur == Int.MAX_VALUE) return cur
        if (!isActivelyPlaying) return cur

        val lastEvent = lastBudgetEventMs.get()
        if (lastEvent == 0L) {
            lastBudgetEventMs.compareAndSet(0L, nowMs)
            return cur
        }
        if (nowMs - lastEvent < recoveryCooldownMs) return cur

        if (lastBudgetEventMs.compareAndSet(lastEvent, nowMs)) {
            while (true) {
                val latest = liveCap.get()
                if (latest >= safeBase || latest == Int.MAX_VALUE) return latest
                val next = (latest + 1).coerceAtMost(safeBase)
                if (liveCap.compareAndSet(latest, next)) {
                    return next
                }
            }
        }
        return liveCap.get()
    }

    /** Resets tracker state (e.g., when device profile is reconfigured or in tests). */
    fun reset(initialCap: Int = Int.MAX_VALUE) {
        liveCap.set(initialCap)
        lastBudgetEventMs.set(0L)
    }

    companion object {
        /** Sustained stable playback window required before restoring +1 HW decoder slot. */
        const val DEFAULT_RECOVERY_COOLDOWN_MS: Long = 30_000L
    }
}
