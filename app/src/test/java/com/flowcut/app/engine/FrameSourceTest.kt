package com.flowcut.app.engine

import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.Project
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlaybackController
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameSourceTest {

    @Test
    fun `shouldReusePreviousFrame returns false when lastRenderedPtsUs is negative`() {
        assertFalse(FrameSource.shouldReusePreviousFrame(-1L, 0L, 16_666L, PlayMode.PLAYING))
        assertFalse(FrameSource.shouldReusePreviousFrame(-1L, 0L, 16_666L, PlayMode.PAUSED))
        assertFalse(FrameSource.shouldReusePreviousFrame(-1L, 0L, 16_666L, PlayMode.SCRUBBING))
        assertFalse(FrameSource.shouldReusePreviousFrame(-1L, 0L, 16_666L, PlayMode.FLINGING))
    }

    @Test
    fun `60 fps clip frame reuse decisions during playback`() {
        val duration60fpsUs = 16_666L
        val lastPtsUs = 0L

        // Exact frame start and mid-frame (prior to next frame deadline)
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 0L, duration60fpsUs, PlayMode.PLAYING))
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 5_000L, duration60fpsUs, PlayMode.PLAYING))
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 8_000L, duration60fpsUs, PlayMode.PLAYING))

        // Slight jitter backwards within tolerance (tolerance = 16666 / 4 = 4166us)
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, -2_000L, duration60fpsUs, PlayMode.PLAYING))
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, -4_000L, duration60fpsUs, PlayMode.PLAYING))

        // Large backward jump beyond tolerance
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, -10_000L, duration60fpsUs, PlayMode.PLAYING))

        // Next frame due (vsync tick at 16.6ms) - must NOT reuse previous frame
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 16_666L, duration60fpsUs, PlayMode.PLAYING))
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 20_000L, duration60fpsUs, PlayMode.PLAYING))
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 33_333L, duration60fpsUs, PlayMode.PLAYING))
    }

    @Test
    fun `30 fps clip on 60 Hz display frame reuse cadence`() {
        val duration30fpsUs = 33_333L
        val lastPtsUs = 0L

        // Tick 1 (t = 0us): current frame
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 0L, duration30fpsUs, PlayMode.PLAYING))

        // Tick 2 (t = 16.666ms): on 60 Hz screen, next 30fps frame (at 33.3ms) is not due yet.
        // The first frame must be reused for the 2nd display tick!
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 16_666L, duration30fpsUs, PlayMode.PLAYING))

        // Tick 3 (t = 33.333ms): next frame is due! Must NOT reuse first frame.
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 33_333L, duration30fpsUs, PlayMode.PLAYING))

        // Subsequent ticks ahead
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 50_000L, duration30fpsUs, PlayMode.PLAYING))
    }

    @Test
    fun `24 fps clip on 60 Hz display frame reuse cadence`() {
        val duration24fpsUs = 41_666L
        val lastPtsUs = 0L

        // Tick 1 (t = 0us): current frame
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 0L, duration24fpsUs, PlayMode.PLAYING))

        // Tick 2 (t = 16.666ms): 24fps frame 1 (at 41.6ms) not due yet -> reuse frame 0
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 16_666L, duration24fpsUs, PlayMode.PLAYING))

        // Tick 3 (t = 33.333ms): deadline (41666 - 10416 = 31250us) reached -> do not reuse, fetch frame 1
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 33_333L, duration24fpsUs, PlayMode.PLAYING))
    }

    @Test
    fun `non-PLAYING mode preserves legacy window`() {
        val lastPtsUs = 100_000L
        val durationUs = 16_666L // 60 fps

        // Legacy window is (localUs - 25_000L)..(localUs + 45_000L)
        // Equivalently: localUs in (lastPtsUs - 45_000L)..(lastPtsUs + 25_000L) -> 55_000L..125_000L

        // PAUSED
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 100_000L, durationUs, PlayMode.PAUSED))
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 110_000L, durationUs, PlayMode.PAUSED))
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 70_000L, durationUs, PlayMode.PAUSED))
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 130_000L, durationUs, PlayMode.PAUSED))
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 50_000L, durationUs, PlayMode.PAUSED))

        // SCRUBBING
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 110_000L, durationUs, PlayMode.SCRUBBING))
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 130_000L, durationUs, PlayMode.SCRUBBING))

        // FLINGING
        assertTrue(FrameSource.shouldReusePreviousFrame(lastPtsUs, 110_000L, durationUs, PlayMode.FLINGING))
        assertFalse(FrameSource.shouldReusePreviousFrame(lastPtsUs, 130_000L, durationUs, PlayMode.FLINGING))
    }

    @Test
    fun `decodeForwardDeadlineNs keeps PLAYING slice well inside 60fps vsync budget`() {
        val playingDeadlineNs = FrameSource.decodeForwardDeadlineNs(PlayMode.PLAYING)
        val pausedDeadlineNs = FrameSource.decodeForwardDeadlineNs(PlayMode.PAUSED)
        assertTrue("PLAYING deadline must stay <= 8ms to preserve 60fps headroom", playingDeadlineNs in 1_000_000L..8_000_000L)
        assertTrue("Non-playing deadline must stay bounded <= 16ms", pausedDeadlineNs in playingDeadlineNs..16_000_000L)
    }

    @Test
    fun `decodeForwardBudgetNs uses strict 7ms steady-state and 20ms burst during post-scrub catchup`() {
        assertEquals(7_000_000L, FrameSource.decodeForwardBudgetNs(PlayMode.PLAYING, isCatchingUp = false))
        assertEquals(20_000_000L, FrameSource.decodeForwardBudgetNs(PlayMode.PLAYING, isCatchingUp = true))
        assertEquals(12_000_000L, FrameSource.decodeForwardBudgetNs(PlayMode.PAUSED, isCatchingUp = false))
    }

    @Test
    fun `shouldReseekDuringPrewarm detects forward GOP drift and backward jumps without re-seeking stable targets`() {
        val frameDur = 33_333L
        // Stable prewarm target (e.g., standby prewarm or steady pause): must NOT re-seek
        assertFalse(
            FrameSource.shouldReseekDuringPrewarm(
                targetUs = 12_500_000L,
                currentPtsUs = 10_800_000L,
                lastSeekTargetUs = 12_500_000L,
                prewarmSyncUs = 10_000_000L,
                syncFramePtsUs = 10_000_000L,
                frameDurationUs = frameDur,
                keyframeIntervalUs = 5_000_000L
            )
        )

        // Fast scrub jumped forward into a distant GOP on a long video: MUST re-seek
        assertTrue(
            FrameSource.shouldReseekDuringPrewarm(
                targetUs = 180_000_000L,
                currentPtsUs = 10_800_000L,
                lastSeekTargetUs = 12_500_000L,
                prewarmSyncUs = 10_000_000L,
                syncFramePtsUs = 175_000_000L,
                frameDurationUs = frameDur,
                keyframeIntervalUs = 5_000_000L
            )
        )

        // Fast scrub jumped backward before current prewarm position: MUST re-seek
        assertTrue(
            FrameSource.shouldReseekDuringPrewarm(
                targetUs = 4_000_000L,
                currentPtsUs = 10_800_000L,
                lastSeekTargetUs = 12_500_000L,
                prewarmSyncUs = 10_000_000L,
                syncFramePtsUs = 0L,
                frameDurationUs = frameDur,
                keyframeIntervalUs = 5_000_000L
            )
        )

        // Without .idx keyframe index: large forward scrub jump must still re-seek
        assertTrue(
            FrameSource.shouldReseekDuringPrewarm(
                targetUs = 180_000_000L,
                currentPtsUs = 10_800_000L,
                lastSeekTargetUs = 12_500_000L,
                prewarmSyncUs = 10_000_000L,
                syncFramePtsUs = null,
                frameDurationUs = frameDur,
                keyframeIntervalUs = 2_000_000L
            )
        )
    }

    @Test
    fun `shouldContinueSameGopDuringPlay avoids redundant flush after fast scrub and jumps on new GOP`() {
        // Immediately after fast scrub to 124.2s where keyframe 120.0s is already decoded: continue without flush
        assertTrue(
            FrameSource.shouldContinueSameGopDuringPlay(
                localUs = 124_200_000L,
                currentPtsUs = 120_000_000L,
                lastSeekTargetUs = 124_200_000L,
                lastFastSeekKeyframeUs = 120_000_000L,
                isCatchingUpFromSeek = false,
                outputEos = false,
                inputEos = false,
                syncFramePtsUs = 120_000_000L,
                keyframeIntervalUs = 5_000_000L
            )
        )

        // Playback advanced past next keyframe (125.0s) while decoder is still at 121.0s: jump straight to new GOP!
        assertFalse(
            FrameSource.shouldContinueSameGopDuringPlay(
                localUs = 125_200_000L,
                currentPtsUs = 121_000_000L,
                lastSeekTargetUs = 124_900_000L,
                lastFastSeekKeyframeUs = -1L,
                isCatchingUpFromSeek = true,
                outputEos = false,
                inputEos = false,
                syncFramePtsUs = 125_000_000L,
                keyframeIntervalUs = 5_000_000L
            )
        )

        // Without .idx, fast scrub keyframe interval still prevents redundant flush within same GOP
        assertTrue(
            FrameSource.shouldContinueSameGopDuringPlay(
                localUs = 123_500_000L,
                currentPtsUs = 120_000_000L,
                lastSeekTargetUs = 123_500_000L,
                lastFastSeekKeyframeUs = 120_000_000L,
                isCatchingUpFromSeek = false,
                outputEos = false,
                inputEos = false,
                syncFramePtsUs = null,
                keyframeIntervalUs = 5_000_000L
            )
        )

        // EOS or backward jump must seek instead of continuing forward
        assertFalse(
            FrameSource.shouldContinueSameGopDuringPlay(
                localUs = 124_200_000L,
                currentPtsUs = 120_000_000L,
                lastSeekTargetUs = 124_200_000L,
                lastFastSeekKeyframeUs = 120_000_000L,
                isCatchingUpFromSeek = true,
                outputEos = true,
                inputEos = false,
                syncFramePtsUs = 120_000_000L,
                keyframeIntervalUs = 5_000_000L
            )
        )
    }

    @Test
    fun `shouldRenderFallbackFrameToPreventBlackScreen renders only when surface is unlatched`() {
        assertTrue(FrameSource.shouldRenderFallbackFrameToPreventBlackScreen(lastRenderedPtsUs = -1L, hasPendingFrame = true))
        assertFalse(FrameSource.shouldRenderFallbackFrameToPreventBlackScreen(lastRenderedPtsUs = -1L, hasPendingFrame = false))
        assertFalse(FrameSource.shouldRenderFallbackFrameToPreventBlackScreen(lastRenderedPtsUs = 120_000_000L, hasPendingFrame = true))
    }

    @Test
    fun `SeekDecisionEngine resumes same-GOP catchup after fast scrub without redundant flush`() {
        val decision = SeekDecisionEngine.evaluate(
            targetUs = 124_200_000L,
            currentPtsUs = 120_000_000L,
            lastRenderedPtsUs = 120_000_000L,
            state = SeekState(lastTargetUs = 124_200_000L, lastFast = true, outcome = SeekOutcome.REACHED),
            frameDurationUs = 33_333L,
            isScrubbing = false,
            isPaused = true,
            isCatchingUpFromSeek = false,
            syncFramePtsUs = 120_000_000L
        )
        assertEquals(SeekAction.RESUME_CATCHUP, decision.action)

        // Crossing into a newer GOP still flushes and jumps to the newer keyframe
        val newGopDecision = SeekDecisionEngine.evaluate(
            targetUs = 126_000_000L,
            currentPtsUs = 120_000_000L,
            lastRenderedPtsUs = 120_000_000L,
            state = SeekState(lastTargetUs = 124_200_000L, lastFast = true, outcome = SeekOutcome.REACHED),
            frameDurationUs = 33_333L,
            isScrubbing = false,
            isPaused = true,
            isCatchingUpFromSeek = false,
            syncFramePtsUs = 125_000_000L
        )
        assertEquals(SeekAction.FLUSH_AND_SEEK, newGopDecision.action)
    }

    @Test
    fun `slider scrub using beginScrub and scrubBy stays in SCRUBBING mode and plays from exact final position`() {
        val longClip = Clip(
            id = "long-clip",
            path = "/storage/long_10min.mp4",
            durationMs = 600_000L,
            width = 1080,
            height = 1920,
            rotation = 0,
            frameRate = 30,
            timeMap = TimeMap(inUs = 0L, outUs = 600_000_000L)
        )
        val holder = SnapshotHolder()
        holder.current = TimelineSnapshot(1L, Project(clips = listOf(longClip)))
        val controller = PlaybackController(holder = holder)

        var frameNs = 1_000_000_000L
        controller.beginScrub()
        var lastTargetUs = controller.playhead.timeUs
        val targets = listOf(50_000_000L, 180_000_000L, 420_000_000L, 315_500_000L)
        for (targetUs in targets) {
            controller.scrubBy(targetUs - lastTargetUs)
            lastTargetUs = targetUs
            frameNs += 16_666_667L
            controller.tick(frameNs)
            assertEquals(PlayMode.SCRUBBING, controller.playhead.mode)
            assertEquals(targetUs, controller.playhead.timeUs)
        }

        controller.endScrub(0.0)
        controller.seekTo(lastTargetUs)
        controller.play()
        frameNs += 16_666_667L
        controller.tick(frameNs)
        assertEquals(PlayMode.PLAYING, controller.playhead.mode)
        assertEquals(315_500_000L, controller.playhead.timeUs)
    }

    @Test
    fun `shouldHoldSlightlyAheadFrameDuringPlay holds slightly ahead 24fps and 30fps frames during monotonic playback`() {
        val duration24fpsUs = 41_666L
        // Decoded frame PTS landed at 125ms while playhead is at 100ms advancing from 84ms
        assertTrue(
            FrameSource.shouldHoldSlightlyAheadFrameDuringPlay(
                lastRenderedPtsUs = 125_000L,
                localUs = 100_000L,
                lastRenderedLocalUs = 84_000L,
                frameDurationUs = duration24fpsUs
            )
        )
        // Must NOT hold if target jumped backwards significantly (real seek backward)
        assertFalse(
            FrameSource.shouldHoldSlightlyAheadFrameDuringPlay(
                lastRenderedPtsUs = 125_000L,
                localUs = 100_000L,
                lastRenderedLocalUs = 200_000L,
                frameDurationUs = duration24fpsUs
            )
        )
        // Must NOT hold if decoded PTS is far ahead beyond the 2-frame/80ms window
        assertFalse(
            FrameSource.shouldHoldSlightlyAheadFrameDuringPlay(
                lastRenderedPtsUs = 500_000L,
                localUs = 100_000L,
                lastRenderedLocalUs = 84_000L,
                frameDurationUs = duration24fpsUs
            )
        )
    }

    @Test
    fun `isAtConfirmedClipTail latches single-frame 0us clip and container-longer-than-video tail`() {
        val frame30Us = 33_333L
        // Very short / single-frame clip where final video frame PTS is 0L
        assertTrue(
            FrameSource.isAtConfirmedClipTail(
                localUs = 250_000L,
                lastRenderedPtsUs = 0L,
                lastVideoPtsUs = 0L,
                clipDurationUs = 250_000L,
                frameDurationUs = frame30Us,
                outputEos = true
            )
        )

        // Container duration (1.8s) exceeds last decoded video frame PTS (1.4s) by 400ms (> 120ms tolerance)
        assertTrue(
            FrameSource.isAtConfirmedClipTail(
                localUs = 1_799_000L,
                lastRenderedPtsUs = 1_400_000L,
                lastVideoPtsUs = 1_400_000L,
                clipDurationUs = 1_800_000L,
                frameDurationUs = frame30Us,
                outputEos = true
            )
        )

        // Dragging backward inside clip (< lastVideoPtsUs - frameDurationUs) must release tail latch
        assertFalse(
            FrameSource.isAtConfirmedClipTail(
                localUs = 900_000L,
                lastRenderedPtsUs = 1_400_000L,
                lastVideoPtsUs = 1_400_000L,
                clipDurationUs = 1_800_000L,
                frameDurationUs = frame30Us,
                outputEos = true
            )
        )
    }
}
