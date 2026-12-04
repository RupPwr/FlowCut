package com.flowcut.app.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure, deterministic, zero-allocation synchronization policy for dual-clip transitions
 * across PreviewRenderer, ClipAudioContributor, and ExportEngine.
 */
object TransitionSyncPolicy {

    const val SAME_FILE_SPLIT_CONTINUITY_TOLERANCE_US: Long = 50_000L
    const val STANDBY_PREWARM_CUT_WINDOW_US: Long = 3_000_000L
    const val STANDBY_PREWARM_TRANSITION_WINDOW_US: Long = 4_000_000L
    const val STANDBY_PREWARM_PAST_TOLERANCE_US: Long = -500_000L

    /**
     * Determines whether the standby decoder slot should prewarm the upcoming clip [nextClipPath]
     * off the GL thread.
     *
     * Key invariants:
     * - Never prewarm during active scrubbing/flinging (prevents decoder thrash).
     * - During a hard cut (`hasActiveTransition == false`), continuous same-file splits reuse
     *   the active decoder seamlessly without spawning a second hardware codec.
     * - During an active transition (`hasActiveTransition == true`), BOTH clips MUST be decoded
     *   concurrently even when they come from a split of the exact same video file!
     * - When paused right before an active transition (e.g., immediately after applying a
     *   transition or seeking just before a junction), prewarm proactively so playback starts
     *   at locked 60fps with zero first-frame stall.
     */
    fun shouldPrewarmStandbyClip(
        nextClipPath: String,
        currentClipPath: String,
        nextClipInUs: Long,
        currentClipOutUs: Long,
        hasActiveTransition: Boolean,
        isPlaying: Boolean,
        isPaused: Boolean,
        isScrubbing: Boolean,
        timeUntilTransitionUs: Long
    ): Boolean {
        if (isScrubbing) return false
        if (!isPlaying && !(isPaused && hasActiveTransition)) return false

        val isContinuousSameFileSplit = (nextClipPath == currentClipPath) &&
            abs(nextClipInUs - currentClipOutUs) <= SAME_FILE_SPLIT_CONTINUITY_TOLERANCE_US
        if (isContinuousSameFileSplit && !hasActiveTransition) return false

        val maxWindowUs = if (hasActiveTransition) {
            STANDBY_PREWARM_TRANSITION_WINDOW_US
        } else {
            STANDBY_PREWARM_CUT_WINDOW_US
        }
        return timeUntilTransitionUs in STANDBY_PREWARM_PAST_TOLERANCE_US..maxWindowUs
    }

    /**
     * Resolves the effective linear transition progress [0f..1f] strictly locked to the
     * playhead clock while guarding against uninitialized/unlatched SurfaceTextures.
     *
     * - When both slots have latched valid frames for their respective clips, returns the
     *   exact clamped clock-driven [targetLinearP] (zero backward jump when starting playback
     *   mid-transition, zero artificial lag relative to timeline & audio).
     * - If incoming Clip B has not latched a valid frame yet while outgoing Clip A is latched,
     *   holds cleanly at `0f` (pure Clip A) instead of blending against a black/stale texture.
     * - If outgoing Clip A has not latched yet while incoming Clip B is latched (e.g. backward
     *   scrub into the end of a transition), holds cleanly at `1f` (pure Clip B).
     */
    fun resolveEffectiveTransitionProgress(
        targetLinearP: Float,
        outgoingLatched: Boolean,
        incomingLatched: Boolean
    ): Float {
        val clamped = targetLinearP.coerceIn(0.0f, 1.0f)
        return when {
            outgoingLatched && !incomingLatched -> 0.0f
            !outgoingLatched && incomingLatched -> 1.0f
            else -> clamped
        }
    }

    /**
     * Returns the expected source timestamp for physical decoder Slot 0 (Slot A)
     * given whether the outgoing clip currently resides on Slot B.
     */
    fun slot0TargetSourceUs(
        isOutgoingOnSlotB: Boolean,
        clipASourceUs: Long,
        clipBSourceUs: Long
    ): Long = if (isOutgoingOnSlotB) clipBSourceUs else clipASourceUs

    /**
     * Returns the expected source timestamp for physical decoder Slot 1 (Slot B)
     * given whether the outgoing clip currently resides on Slot B.
     */
    fun slot1TargetSourceUs(
        isOutgoingOnSlotB: Boolean,
        clipASourceUs: Long,
        clipBSourceUs: Long
    ): Long = if (isOutgoingOnSlotB) clipASourceUs else clipBSourceUs

    /**
     * Equal-power outgoing gain `cos(p * PI / 2)` for smooth constant-loudness audio crossfades.
     */
    fun equalPowerGainA(linearP: Float): Float =
        cos(linearP.coerceIn(0f, 1f).toDouble() * (PI * 0.5)).toFloat()

    /**
     * Equal-power incoming gain `sin(p * PI / 2)` for smooth constant-loudness audio crossfades.
     */
    fun equalPowerGainB(linearP: Float): Float =
        sin(linearP.coerceIn(0f, 1f).toDouble() * (PI * 0.5)).toFloat()

    /**
     * Applies a smooth linear gain ramp across stereo interleaved samples in [buf]
     * from [startGain] at frame 0 to [endGain] at frame [frames] - 1, eliminating
     * 10ms block-boundary zipper artifacts during fast audio transitions.
     */
    fun applyStereoGainRamp(
        buf: FloatArray,
        frames: Int,
        startGain: Float,
        endGain: Float
    ) {
        if (frames <= 0) return
        if (frames == 1) {
            val g = 0.5f * (startGain + endGain)
            buf[0] *= g
            buf[1] *= g
            return
        }
        val step = (endGain - startGain) / (frames - 1).toFloat()
        var g = startGain
        var idx = 0
        for (i in 0 until frames) {
            buf[idx] *= g
            buf[idx + 1] *= g
            g += step
            idx += 2
        }
    }
}
