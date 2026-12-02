package com.flowcut.app.engine

/**
 * Pure-Kotlin circuit breaker and retry pacer for preview decoder pre-warming.
 *
 * Prevents GLThread from spinning at 99% CPU (causing input-dispatch ANRs) when a codec
 * repeatedly fails to start or a MediaCodec decoder stalls during paused/seek pre-warming.
 */
class PreviewPrewarmGuard(
    private val maxCodecStartFailures: Int = DEFAULT_MAX_CODEC_START_FAILURES,
    private val maxPrewarmSteps: Int = DEFAULT_MAX_PREWARM_STEPS,
    private val maxCatchUpSteps: Int = DEFAULT_MAX_CATCHUP_STEPS,
    private val minRetryIntervalMs: Long = DEFAULT_MIN_RETRY_INTERVAL_MS
) {
    companion object {
        const val DEFAULT_MAX_CODEC_START_FAILURES = 3
        const val DEFAULT_MAX_PREWARM_STEPS = 45
        const val DEFAULT_MAX_CATCHUP_STEPS = 45
        const val DEFAULT_MIN_RETRY_INTERVAL_MS = 12L
        const val PREWARM_STEP_BUDGET_NS = 10_000_000L
    }

    private class SlotState {
        var clipKey: String = ""
        var codecStartFailures: Int = 0
        var prewarmSteps: Int = 0
        var catchUpSteps: Int = 0
        var lastRetryMs: Long = Long.MIN_VALUE
        var exhausted: Boolean = false

        fun reset(newKey: String) {
            clipKey = newKey
            codecStartFailures = 0
            prewarmSteps = 0
            catchUpSteps = 0
            lastRetryMs = Long.MIN_VALUE
            exhausted = false
        }
    }

    private val slotA = SlotState()
    private val slotB = SlotState()

    private fun slotState(slot: Int): SlotState = if (slot == 0) slotA else slotB

    fun resetAll() {
        slotA.reset("")
        slotB.reset("")
    }

    fun resetSlot(slot: Int) {
        slotState(slot).reset("")
    }

    /**
     * Ensures counters reset whenever the slot switches to a different clip/path or seek bucket.
     */
    fun syncSlotKey(slot: Int, clipId: String, clipPath: String, targetUs: Long) {
        val bucket = targetUs / 250_000L
        val key = "$clipId|$clipPath|$bucket"
        val state = slotState(slot)
        if (state.clipKey != key) {
            state.reset(key)
        }
    }

    fun isExhausted(slot: Int): Boolean = slotState(slot).exhausted

    fun onFrameLatched(slot: Int) {
        val state = slotState(slot)
        state.codecStartFailures = 0
        state.prewarmSteps = 0
        state.catchUpSteps = 0
        state.exhausted = false
    }

    /**
     * Records a `startCodecAndSeek` attempt and returns true if another paused render retry
     * should be scheduled.
     */
    fun onCodecStartAttempt(slot: Int, succeeded: Boolean, nowMs: Long): Boolean {
        val state = slotState(slot)
        if (succeeded) {
            state.codecStartFailures = 0
            return shouldSchedulePacedRetry(state, nowMs)
        }
        state.codecStartFailures++
        if (state.codecStartFailures >= maxCodecStartFailures) {
            state.exhausted = true
            return false
        }
        return shouldSchedulePacedRetry(state, nowMs)
    }

    /**
     * Records a `stepPrewarmTo` call and returns true if another paused render retry
     * should be scheduled.
     */
    fun onPrewarmStep(slot: Int, reachedStage3: Boolean, nowMs: Long): Boolean {
        val state = slotState(slot)
        if (reachedStage3) {
            state.prewarmSteps = 0
            return shouldSchedulePacedRetry(state, nowMs)
        }
        state.prewarmSteps++
        if (state.prewarmSteps >= maxPrewarmSteps) {
            state.exhausted = true
            return false
        }
        return shouldSchedulePacedRetry(state, nowMs)
    }

    /**
     * Records a paused seek-catchup retry and returns true if another render retry should run.
     */
    fun onCatchUpStep(slot: Int, renderedFrame: Boolean, nowMs: Long): Boolean {
        val state = slotState(slot)
        if (renderedFrame) {
            state.catchUpSteps = 0
            return shouldSchedulePacedRetry(state, nowMs)
        }
        state.catchUpSteps++
        if (state.catchUpSteps >= maxCatchUpSteps) {
            state.exhausted = true
            return false
        }
        return shouldSchedulePacedRetry(state, nowMs)
    }

    private fun shouldSchedulePacedRetry(state: SlotState, nowMs: Long): Boolean {
        if (state.exhausted) return false
        val last = state.lastRetryMs
        if (last != Long.MIN_VALUE && (nowMs - last) < minRetryIntervalMs) {
            return false
        }
        state.lastRetryMs = nowMs
        return true
    }
}
