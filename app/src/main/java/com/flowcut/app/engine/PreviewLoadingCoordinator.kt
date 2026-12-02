package com.flowcut.app.engine

import com.flowcut.app.core.playback.PlayMode
import kotlin.math.abs

/**
 * Pure, thread-safe decision output from [PreviewLoadingCoordinator].
 */
data class PreviewLoadingDecision(
    val showSeekLoader: Boolean,
    val shouldStartGuardTimer: Boolean = false,
    val guardGeneration: Long = 0L
)

/**
 * Pure decision returned when a scheduled seek-loader safety timer fires.
 */
data class GuardTimeoutAction(
    val shouldSettleRenderer: Boolean,
    val showSeekLoader: Boolean = false
)

/**
 * Single source of truth coordinating preview seek-loading state across Play, Pause,
 * Fast Scrubbing, Playhead Jumps, Timeline Scrolling, and Renderer wait callbacks.
 *
 * Pure Kotlin (zero `android.*` dependencies) so every state transition is
 * deterministically verified by JVM unit tests.
 *
 * Core invariants:
 * 1. Never show the seek loader during PLAYING, SCRUBBING, FLINGING, or active timeline scrolling.
 * 2. Play -> Pause immediately settles the current playback timestamp and never triggers a seek loader.
 * 3. Every newer mode transition, scrub, or explicit seek increments [generation], invalidating
 *    any older pending guard timer or stale waiting notification ("latest wins").
 * 4. Once a paused timestamp has settled (via Play -> Pause or guard timeout), repeated draws at
 *    the same timestamp cannot re-open the seek loader (prevents 1-second ping-pong loops).
 */
class PreviewLoadingCoordinator {

    private var generation: Long = 0L
    private var lastMode: PlayMode = PlayMode.PAUSED
    private var rendererWaiting: Boolean = false
    private var settledTargetUs: Long = NO_TARGET

    @Synchronized
    fun currentGeneration(): Long = generation

    @Synchronized
    fun currentSettledTargetUs(): Long = settledTargetUs

    @Synchronized
    fun onModeChanged(
        mode: PlayMode,
        targetTimeUs: Long,
        isTimelineScrolling: Boolean = false
    ): PreviewLoadingDecision {
        val prevMode = lastMode
        lastMode = mode

        // Play -> Pause: frame is already on screen from active playback.
        // Mark current timestamp settled immediately so no spurious loader can appear.
        if (prevMode == PlayMode.PLAYING && mode == PlayMode.PAUSED) {
            generation++
            rendererWaiting = false
            settledTargetUs = targetTimeUs
            return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
        }

        // Active playback, scrubbing, flinging, or manual timeline scroll:
        // cancel any older seek-loader request immediately.
        if (mode != PlayMode.PAUSED || isTimelineScrolling) {
            generation++
            rendererWaiting = false
            settledTargetUs = NO_TARGET
            return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
        }

        // Settling from SCRUBBING / FLINGING to PAUSED:
        // invalidate any stale scrub-era timers and allow a genuine accurate decode for the new position,
        // without preemptively showing a loader before the renderer confirms real decoding work.
        if (prevMode == PlayMode.SCRUBBING || prevMode == PlayMode.FLINGING) {
            generation++
            rendererWaiting = false
            settledTargetUs = NO_TARGET
            return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
        }

        return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
    }

    @Synchronized
    fun onTimelineScrollingChanged(
        isScrolling: Boolean
    ): PreviewLoadingDecision {
        if (isScrolling) {
            generation++
            rendererWaiting = false
            settledTargetUs = NO_TARGET
        }
        return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
    }

    /**
     * Called when the user explicitly seeks/jumps the playhead, finishes a scrub,
     * or performs an edit while paused. Cancels any stale pending guard timer and
     * clears the settled latch for the new target without prematurely showing the loader.
     */
    @Synchronized
    fun onExplicitSeekRequested(
        targetTimeUs: Long,
        clearSettledUnconditionally: Boolean = false
    ): PreviewLoadingDecision {
        generation++
        rendererWaiting = false
        if (clearSettledUnconditionally ||
            settledTargetUs == NO_TARGET ||
            abs(targetTimeUs - settledTargetUs) > SETTLED_TOLERANCE_US
        ) {
            settledTargetUs = NO_TARGET
        }
        return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
    }

    @Synchronized
    fun onRendererWaitingChanged(
        waiting: Boolean,
        playMode: PlayMode,
        isTimelineScrolling: Boolean,
        targetTimeUs: Long,
        isFirstFrameLatched: Boolean
    ): PreviewLoadingDecision {
        if (!waiting) {
            rendererWaiting = false
            generation++
            return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
        }

        // Never show seek loader while playing, scrubbing, flinging, or scrolling timeline.
        if (playMode != PlayMode.PAUSED || isTimelineScrolling) {
            rendererWaiting = false
            return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
        }

        // Loop-breaker: if this exact paused timestamp has already settled (from Play -> Pause
        // or a previous guard timeout), do not re-trigger the loader at the same position.
        if (isFirstFrameLatched &&
            settledTargetUs != NO_TARGET &&
            abs(targetTimeUs - settledTargetUs) <= SETTLED_TOLERANCE_US
        ) {
            rendererWaiting = false
            return PreviewLoadingDecision(showSeekLoader = false, guardGeneration = generation)
        }

        generation++
        rendererWaiting = true
        return PreviewLoadingDecision(
            showSeekLoader = true,
            shouldStartGuardTimer = isFirstFrameLatched,
            guardGeneration = generation
        )
    }

    @Synchronized
    fun onGuardTimeout(
        firedGeneration: Long,
        currentTargetTimeUs: Long
    ): GuardTimeoutAction {
        if (firedGeneration != generation || !rendererWaiting) {
            return GuardTimeoutAction(shouldSettleRenderer = false, showSeekLoader = false)
        }
        generation++
        rendererWaiting = false
        settledTargetUs = currentTargetTimeUs
        return GuardTimeoutAction(shouldSettleRenderer = true, showSeekLoader = false)
    }

    @Synchronized
    fun reset() {
        generation++
        lastMode = PlayMode.PAUSED
        rendererWaiting = false
        settledTargetUs = NO_TARGET
    }

    companion object {
        const val NO_TARGET: Long = Long.MIN_VALUE
        const val SETTLED_TOLERANCE_US: Long = 20_000L

        /**
         * Returns true ONLY for a genuine paused-to-paused playhead jump.
         * A PLAYING -> PAUSED transition (where the last playback tick advanced >15ms)
         * is NOT a paused jump and must never trigger a seek or loading spinner.
         */
        fun shouldTreatAsPausedJump(
            previousMode: PlayMode,
            currentMode: PlayMode,
            previousTimeUs: Long,
            currentTimeUs: Long,
            jumpThresholdUs: Long = 15_000L
        ): Boolean {
            return previousMode == PlayMode.PAUSED &&
                currentMode == PlayMode.PAUSED &&
                previousTimeUs != -1L &&
                abs(currentTimeUs - previousTimeUs) > jumpThresholdUs
        }

        /**
         * Returns true ONLY when the renderer is paused, genuinely needs a newer frame,
         * and actually has decoder/surface work in flight (or has not latched any first frame yet).
         * When the decoder is idle and a frame is already latched, returning false prevents
         * setting `isWaitingForFrame = true` with no active producer to clear it.
         */
        fun shouldWaitForPausedFrame(
            isPaused: Boolean,
            isCatchingUp: Boolean,
            isFirstFrameLatched: Boolean,
            anyDecoderActivelyWorking: Boolean
        ): Boolean {
            if (!isPaused || !isCatchingUp) return false
            return !isFirstFrameLatched || anyDecoderActivelyWorking
        }

        /**
         * Frame-rate-aware tolerance check for whether [lastRenderedPtsUs] already satisfies
         * [targetUs] without needing an extra paused catch-up seek.
         *
         * On 24fps (41.7ms), 25fps (40ms), 30fps (33.3ms), and VFR clips, the nearest real
         * video frame PTS is regularly 26-45ms before [targetUs]; using a hardcoded 25ms
         * window falsely treated settled frames as stale and triggered repeated catch-up loops.
         */
        fun isFramePtsNearTarget(
            lastRenderedPtsUs: Long,
            targetUs: Long,
            frameDurationUs: Long
        ): Boolean {
            if (lastRenderedPtsUs == -1L) return false
            val boundedFrameDur = frameDurationUs.coerceIn(16_000L, 120_000L)
            val tolBeforeUs = maxOf(25_000L, boundedFrameDur + 12_000L)
            val tolAfterUs = maxOf(45_000L, boundedFrameDur + 15_000L)
            return lastRenderedPtsUs >= targetUs - tolBeforeUs &&
                lastRenderedPtsUs <= targetUs + tolAfterUs
        }
    }
}
