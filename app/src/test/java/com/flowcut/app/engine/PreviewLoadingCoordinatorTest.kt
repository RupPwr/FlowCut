package com.flowcut.app.engine

import com.flowcut.app.core.playback.PlayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewLoadingCoordinatorTest {

    @Test
    fun playToPause_isNotTreatedAsPausedJump_andNeverShowsLoader() {
        val coordinator = PreviewLoadingCoordinator()

        // Playback advances ~16.7ms (> 15ms threshold) on the tick before Pause.
        assertFalse(
            PreviewLoadingCoordinator.shouldTreatAsPausedJump(
                previousMode = PlayMode.PLAYING,
                currentMode = PlayMode.PAUSED,
                previousTimeUs = 1_000_000L,
                currentTimeUs = 1_016_667L
            )
        )

        coordinator.onModeChanged(PlayMode.PLAYING, targetTimeUs = 1_000_000L)
        val pauseDecision = coordinator.onModeChanged(PlayMode.PAUSED, targetTimeUs = 1_016_667L)
        assertFalse(pauseDecision.showSeekLoader)

        // Even if the renderer reports waiting at the paused playback timestamp,
        // it is already settled from playback and must not show the loading bar.
        val lateWaitingDecision = coordinator.onRendererWaitingChanged(
            waiting = true,
            playMode = PlayMode.PAUSED,
            isTimelineScrolling = false,
            targetTimeUs = 1_016_667L,
            isFirstFrameLatched = true
        )
        assertFalse(lateWaitingDecision.showSeekLoader)
        assertFalse(lateWaitingDecision.shouldStartGuardTimer)
    }

    @Test
    fun pausedToPausedJump_isRecognizedAsPausedJump() {
        assertTrue(
            PreviewLoadingCoordinator.shouldTreatAsPausedJump(
                previousMode = PlayMode.PAUSED,
                currentMode = PlayMode.PAUSED,
                previousTimeUs = 1_000_000L,
                currentTimeUs = 1_250_000L
            )
        )
        assertFalse(
            PreviewLoadingCoordinator.shouldTreatAsPausedJump(
                previousMode = PlayMode.PAUSED,
                currentMode = PlayMode.PAUSED,
                previousTimeUs = 1_000_000L,
                currentTimeUs = 1_010_000L
            )
        )
    }

    @Test
    fun repeatedPlayPauseCycles_neverEnterLoadingLoop() {
        val coordinator = PreviewLoadingCoordinator()
        var timeUs = 0L

        repeat(20) {
            timeUs += 33_333L
            val playDecision = coordinator.onModeChanged(PlayMode.PLAYING, targetTimeUs = timeUs)
            assertFalse(playDecision.showSeekLoader)

            timeUs += 250_000L
            val pauseDecision = coordinator.onModeChanged(PlayMode.PAUSED, targetTimeUs = timeUs)
            assertFalse(pauseDecision.showSeekLoader)

            val waitingDecision = coordinator.onRendererWaitingChanged(
                waiting = true,
                playMode = PlayMode.PAUSED,
                isTimelineScrolling = false,
                targetTimeUs = timeUs,
                isFirstFrameLatched = true
            )
            assertFalse("Spurious loader on Play->Pause cycle $it", waitingDecision.showSeekLoader)
        }
    }

    @Test
    fun pausedSeekGuardTimeout_settlesTargetAndNeverReopensLoopWithoutScrolling() {
        val coordinator = PreviewLoadingCoordinator()
        val seekTargetUs = 4_500_000L

        // User performs an explicit paused seek that requires slow decoding.
        coordinator.onExplicitSeekRequested(seekTargetUs)
        val waitingDecision = coordinator.onRendererWaitingChanged(
            waiting = true,
            playMode = PlayMode.PAUSED,
            isTimelineScrolling = false,
            targetTimeUs = seekTargetUs,
            isFirstFrameLatched = true
        )
        assertTrue(waitingDecision.showSeekLoader)
        assertTrue(waitingDecision.shouldStartGuardTimer)

        // Guard timeout fires once and settles the target.
        val timeoutAction = coordinator.onGuardTimeout(
            firedGeneration = waitingDecision.guardGeneration,
            currentTargetTimeUs = seekTargetUs
        )
        assertTrue(timeoutAction.shouldSettleRenderer)
        assertFalse(timeoutAction.showSeekLoader)

        // Subsequent draws at the EXACT same paused timestamp must NOT re-open the loader
        // (regression test for the ~1-second infinite Processing bar loop).
        repeat(5) {
            val retryDecision = coordinator.onRendererWaitingChanged(
                waiting = true,
                playMode = PlayMode.PAUSED,
                isTimelineScrolling = false,
                targetTimeUs = seekTargetUs,
                isFirstFrameLatched = true
            )
            assertFalse("Loop re-triggered on attempt $it", retryDecision.showSeekLoader)
            assertFalse(retryDecision.shouldStartGuardTimer)
        }

        // Moving to a genuinely new timestamp later can still show a loader if slow.
        val newTargetUs = 9_200_000L
        coordinator.onExplicitSeekRequested(newTargetUs)
        val newSeekDecision = coordinator.onRendererWaitingChanged(
            waiting = true,
            playMode = PlayMode.PAUSED,
            isTimelineScrolling = false,
            targetTimeUs = newTargetUs,
            isFirstFrameLatched = true
        )
        assertTrue(newSeekDecision.showSeekLoader)
    }

    @Test
    fun fastScrubbing_invalidatesOlderPendingRequestsAndGuardTimers() {
        val coordinator = PreviewLoadingCoordinator()

        // Initial slow seek starts a guard timer at generation G1.
        coordinator.onExplicitSeekRequested(2_000_000L)
        val slowSeek = coordinator.onRendererWaitingChanged(
            waiting = true,
            playMode = PlayMode.PAUSED,
            isTimelineScrolling = false,
            targetTimeUs = 2_000_000L,
            isFirstFrameLatched = true
        )
        assertTrue(slowSeek.showSeekLoader)
        val staleGen = slowSeek.guardGeneration

        // User immediately begins fast scrubbing across many timestamps.
        val scrubStart = coordinator.onModeChanged(PlayMode.SCRUBBING, targetTimeUs = 2_500_000L)
        assertFalse(scrubStart.showSeekLoader)
        assertTrue(coordinator.currentGeneration() > staleGen)

        for (step in 1..15) {
            val targetUs = 2_500_000L + step * 400_000L
            // Waiting callbacks arriving during scrub must be ignored.
            val d = coordinator.onRendererWaitingChanged(
                waiting = true,
                playMode = PlayMode.SCRUBBING,
                isTimelineScrolling = false,
                targetTimeUs = targetUs,
                isFirstFrameLatched = true
            )
            assertFalse(d.showSeekLoader)
        }

        // Stale guard timer from before the scrub must be completely ignored.
        val staleTimeout = coordinator.onGuardTimeout(staleGen, currentTargetTimeUs = 8_500_000L)
        assertFalse(staleTimeout.shouldSettleRenderer)
        assertFalse(staleTimeout.showSeekLoader)

        // End scrub -> settles cleanly to PAUSED without preemptive spinner.
        val endScrub = coordinator.onModeChanged(PlayMode.PAUSED, targetTimeUs = 8_500_000L)
        assertFalse(endScrub.showSeekLoader)
    }

    @Test
    fun timelineScrolling_immediatelyCancelsSeekLoaderAndStaleTimers() {
        val coordinator = PreviewLoadingCoordinator()
        coordinator.onExplicitSeekRequested(3_000_000L)
        val waiting = coordinator.onRendererWaitingChanged(
            waiting = true,
            playMode = PlayMode.PAUSED,
            isTimelineScrolling = false,
            targetTimeUs = 3_000_000L,
            isFirstFrameLatched = true
        )
        assertTrue(waiting.showSeekLoader)

        // Timeline scroll begins -> cancels active guard and suppresses loader.
        val scrollStart = coordinator.onTimelineScrollingChanged(isScrolling = true)
        assertFalse(scrollStart.showSeekLoader)

        val duringScroll = coordinator.onRendererWaitingChanged(
            waiting = true,
            playMode = PlayMode.PAUSED,
            isTimelineScrolling = true,
            targetTimeUs = 3_400_000L,
            isFirstFrameLatched = true
        )
        assertFalse(duringScroll.showSeekLoader)

        // Old timer from before timeline scroll must be ignored.
        val staleAction = coordinator.onGuardTimeout(waiting.guardGeneration, currentTargetTimeUs = 3_400_000L)
        assertFalse(staleAction.shouldSettleRenderer)
    }

    @Test
    fun shouldWaitForPausedFrame_neverWaitsWhenDecoderIsIdleAndFrameIsLatched() {
        // Idle decoder with an already latched frame must NOT set isWaitingForFrame=true.
        assertFalse(
            PreviewLoadingCoordinator.shouldWaitForPausedFrame(
                isPaused = true,
                isCatchingUp = true,
                isFirstFrameLatched = true,
                anyDecoderActivelyWorking = false
            )
        )

        // Genuine cold start (no first frame yet) or active decoding MUST wait.
        assertTrue(
            PreviewLoadingCoordinator.shouldWaitForPausedFrame(
                isPaused = true,
                isCatchingUp = true,
                isFirstFrameLatched = false,
                anyDecoderActivelyWorking = false
            )
        )
        assertTrue(
            PreviewLoadingCoordinator.shouldWaitForPausedFrame(
                isPaused = true,
                isCatchingUp = true,
                isFirstFrameLatched = true,
                anyDecoderActivelyWorking = true
            )
        )

        // Non-paused modes never enter paused waiting state.
        assertFalse(
            PreviewLoadingCoordinator.shouldWaitForPausedFrame(
                isPaused = false,
                isCatchingUp = true,
                isFirstFrameLatched = true,
                anyDecoderActivelyWorking = true
            )
        )
    }

    @Test
    fun isFramePtsNearTarget_respects24fpsAnd30fpsFrameDurations() {
        // 24fps clip (41.67ms per frame): paused 38ms past the displayed frame PTS is still valid.
        assertTrue(
            PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = 1_000_000L,
                targetUs = 1_038_000L,
                frameDurationUs = 41_667L
            )
        )

        // 30fps clip (33.33ms per frame): paused 35ms past frame PTS is valid.
        assertTrue(
            PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = 2_000_000L,
                targetUs = 2_035_000L,
                frameDurationUs = 33_333L
            )
        )

        // Genuine seek far away (250ms) is NOT considered near.
        assertFalse(
            PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = 2_000_000L,
                targetUs = 2_250_000L,
                frameDurationUs = 33_333L
            )
        )

        // Uninitialized (-1L) is never near.
        assertFalse(
            PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = -1L,
                targetUs = 0L,
                frameDurationUs = 33_333L
            )
        )
    }

    @Test
    fun staleCrossThreadDecision_detectedByGenerationMismatch() {
        val coordinator = PreviewLoadingCoordinator()
        coordinator.onExplicitSeekRequested(5_000_000L)

        // GLThread computes decision at generation G.
        val glDecision = coordinator.onRendererWaitingChanged(
            waiting = true,
            playMode = PlayMode.PAUSED,
            isTimelineScrolling = false,
            targetTimeUs = 5_000_000L,
            isFirstFrameLatched = true
        )
        assertTrue(glDecision.showSeekLoader)

        // Before GLThread's runnable posts to Main, user hits Play.
        coordinator.onModeChanged(PlayMode.PLAYING, targetTimeUs = 5_000_000L)

        // Main thread checks generation equality and discards the stale GLThread decision.
        assertFalse(glDecision.guardGeneration == coordinator.currentGeneration())
        assertEquals(PreviewLoadingCoordinator.NO_TARGET, coordinator.currentSettledTargetUs())
    }
}
