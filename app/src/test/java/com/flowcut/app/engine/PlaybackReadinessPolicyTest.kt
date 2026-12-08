package com.flowcut.app.engine

import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.editor.LoadingSources
import com.flowcut.app.editor.LoadingStateManager
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackReadinessPolicyTest {

    @Test
    fun resolveBudget_adaptsAcrossDeviceTiersPipCountAndGovernorPressure() {
        val high0 = PlaybackReadinessPolicy.resolveBudget(Tier.HIGH, activePipCount = 0, governorLevel = Level.FULL)
        val high4 = PlaybackReadinessPolicy.resolveBudget(Tier.HIGH, activePipCount = 4, governorLevel = Level.FULL)
        val mid4 = PlaybackReadinessPolicy.resolveBudget(Tier.MID, activePipCount = 4, governorLevel = Level.FULL)
        val low4 = PlaybackReadinessPolicy.resolveBudget(Tier.LOW, activePipCount = 4, governorLevel = Level.FULL)
        val low4Minimal = PlaybackReadinessPolicy.resolveBudget(Tier.LOW, activePipCount = 4, governorLevel = Level.MINIMAL)

        assertTrue("4 PIPs should get more readiness budget than 0 PIPs on HIGH", high4.maxWaitMs > high0.maxWaitMs)
        assertTrue("MID 4-PIP budget should exceed HIGH 4-PIP budget", mid4.maxWaitMs > high4.maxWaitMs)
        assertTrue("LOW 4-PIP budget should exceed MID 4-PIP budget", low4.maxWaitMs > mid4.maxWaitMs)
        assertTrue("Governor MINIMAL pressure should grant headroom up to 3200ms cap", low4Minimal.maxWaitMs in low4.maxWaitMs..3_200L)

        assertTrue("LOW 4-PIP should require a deeper audio prebuffer floor than HIGH 0-PIP", low4.minAudioBufferedMs > high0.minAudioBufferedMs)
        assertEquals(16L, high4.pollIntervalMs)
    }

    @Test
    fun decidePlayStart_startsImmediatelyOnlyWhenSettledAndAllStreamsReady() {
        assertEquals(
            PlayStartDecision.START_IMMEDIATELY,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true
            )
        )

        // Immediately after fast scrubbing/flinging, must show loader & prepare exact frames
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = true,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true
            )
        )

        // Wrapping from end-of-timeline to 0 must prepare decoders at 0
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = true,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true
            )
        )

        // Any single unready subsystem triggers loader & prepare
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = false,
                areActivePipsReady = true,
                isAudioReady = true
            )
        )
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = false,
                isAudioReady = true
            )
        )
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = false
            )
        )
    }

    @Test
    fun decidePlayStart_normalLightweightPlaybackStartsImmediatelyWithoutUnnecessaryLoader() {
        // Normal single-clip Play (no active PIPs / audio overlays): even if cold audio isn't buffered yet,
        // ready Main Video starts immediately with zero unnecessary processing or loading indicator.
        assertEquals(
            PlayStartDecision.START_IMMEDIATELY,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = false,
                isHeavyMultiLayer = false
            )
        )

        // Normal replay from start on single ready clip starts immediately without flashing a loader
        assertEquals(
            PlayStartDecision.START_IMMEDIATELY,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = true,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = false,
                isHeavyMultiLayer = false
            )
        )

        // Only when Main Video itself is genuinely unready (cold init / unlatched frame) does single-clip show indicator
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = false,
                areActivePipsReady = true,
                isAudioReady = true,
                isHeavyMultiLayer = false
            )
        )
    }

    @Test
    fun shouldKeepWaiting_stopsWhenAllReadyOrAtBudgetCap() {
        assertFalse(
            PlaybackReadinessPolicy.shouldKeepWaiting(
                hasMainClips = true,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true,
                elapsedMs = 32L,
                maxWaitMs = 1_600L
            )
        )
        assertTrue(
            PlaybackReadinessPolicy.shouldKeepWaiting(
                hasMainClips = true,
                isMainVideoReady = true,
                areActivePipsReady = false,
                isAudioReady = true,
                elapsedMs = 400L,
                maxWaitMs = 1_600L
            )
        )
        assertFalse(
            "Must release gracefully once adaptive maxWaitMs expires so editor never hangs",
            PlaybackReadinessPolicy.shouldKeepWaiting(
                hasMainClips = true,
                isMainVideoReady = true,
                areActivePipsReady = false,
                isAudioReady = true,
                elapsedMs = 1_600L,
                maxWaitMs = 1_600L
            )
        )
    }

    @Test
    fun isPipFrameReadyForPlayback_handlesExactWindowAndClipTail() {
        assertFalse(
            PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
                renderedOrBlittedPtsUs = -1L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = 33_333L
            )
        )
        assertTrue(
            PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
                renderedOrBlittedPtsUs = 1_966_667L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = 33_333L
            )
        )
        assertFalse(
            "Stale fast-scrub keyframe 1.2s behind target must NOT count as ready",
            PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
                renderedOrBlittedPtsUs = 800_000L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = 33_333L
            )
        )
        assertTrue(
            "EOS tail frame should count as ready at clip end",
            PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
                renderedOrBlittedPtsUs = 4_960_000L,
                targetSourceUs = 5_000_000L,
                frameDurationUs = 33_333L,
                outputEos = true,
                mediaDurationUs = 5_000_000L
            )
        )
    }

    @Test
    fun shouldPreemptStalePipDecode_preemptsFastScrubJumpsAndBackwardReversals() {
        // Large fast-scrub jump (> 160ms) immediately preempts stale pass
        assertTrue(
            PlaybackReadinessPolicy.shouldPreemptStalePipDecode(
                isScrubbing = true,
                liveTargetUs = 4_500_000L,
                passTargetUs = 2_000_000L,
                currentDecoderPtsUs = 1_800_000L,
                frameDurationUs = 33_333L,
                forwardSeekThresholdUs = 400_000L
            )
        )
        // Tiny sub-threshold scrub jitter should not churn decoder
        assertFalse(
            PlaybackReadinessPolicy.shouldPreemptStalePipDecode(
                isScrubbing = true,
                liveTargetUs = 2_050_000L,
                passTargetUs = 2_000_000L,
                currentDecoderPtsUs = 1_960_000L,
                frameDurationUs = 33_333L,
                forwardSeekThresholdUs = 400_000L
            )
        )
        // Steady normal playback forward step does not preempt
        assertFalse(
            PlaybackReadinessPolicy.shouldPreemptStalePipDecode(
                isScrubbing = false,
                liveTargetUs = 2_033_333L,
                passTargetUs = 2_000_000L,
                currentDecoderPtsUs = 1_966_667L,
                frameDurationUs = 33_333L,
                forwardSeekThresholdUs = 400_000L
            )
        )
        // Backward jump during normal mode preempts immediately
        assertTrue(
            PlaybackReadinessPolicy.shouldPreemptStalePipDecode(
                isScrubbing = false,
                liveTargetUs = 1_000_000L,
                passTargetUs = 2_000_000L,
                currentDecoderPtsUs = 1_900_000L,
                frameDurationUs = 33_333L,
                forwardSeekThresholdUs = 400_000L
            )
        )
    }

    @Test
    fun isScrubOrFlingMode_detectsActiveMotionStates() {
        assertTrue(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.SCRUBBING, false))
        assertTrue(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.FLINGING, false))
        assertTrue(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.PAUSED, isTimelineScrolling = true))
        assertFalse(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.PAUSED, isTimelineScrolling = false))
        assertFalse(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.PLAYING, isTimelineScrolling = false))
    }

    @Test
    fun shouldMonitorPostScrubProcessing_monitorsOnlyWhenHeavyMultiLayerStreamsNeedPrep() {
        // Lightweight single-clip tracks stay covered by Main seek monitoring; zero post-scrub PIP/audio poll
        assertFalse(
            PlaybackReadinessPolicy.shouldMonitorPostScrubProcessing(
                hasMainClips = true,
                isHeavyMultiLayer = false,
                isMainVideoReady = false,
                areActivePipsReady = true,
                isAudioReady = false
            )
        )

        // Heavy multi-layer tracks where all streams are already ready do not trigger loading monitoring
        assertFalse(
            PlaybackReadinessPolicy.shouldMonitorPostScrubProcessing(
                hasMainClips = true,
                isHeavyMultiLayer = true,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true
            )
        )

        // Heavy multi-layer tracks with pending PIP or audio decoding trigger automatic pre-Play monitoring
        assertTrue(
            PlaybackReadinessPolicy.shouldMonitorPostScrubProcessing(
                hasMainClips = true,
                isHeavyMultiLayer = true,
                isMainVideoReady = true,
                areActivePipsReady = false,
                isAudioReady = true
            )
        )
        assertTrue(
            PlaybackReadinessPolicy.shouldMonitorPostScrubProcessing(
                hasMainClips = true,
                isHeavyMultiLayer = true,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = false
            )
        )
    }

    @Test
    fun loadingStateManager_postScrubAndPlaybackPrepHonorAntiFlickerAndSeamlessHandoff() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = LoadingStateManager(scope, delayMs = 80L)

            // Fast post-scrub/play prep (< delayMs) never shows loader at all
            manager.startLoading(LoadingSources.PLAYBACK_PREP, "Processing...", immediate = false)
            assertFalse("Short PLAYBACK_PREP must not show loader before delayMs", manager.isLoadingVisible.value)
            delay(30L)
            manager.stopLoading(LoadingSources.PLAYBACK_PREP)
            delay(80L)
            assertFalse("Completed fast prep must never flash loader", manager.isLoadingVisible.value)

            // Heavy post-scrub processing shows loader automatically before Play after delayMs,
            // hands off to PLAYBACK_PREP without flickering, and hides immediately once complete.
            manager.startLoading(LoadingSources.POST_SCRUB_PREP, "Processing...", immediate = false)
            delay(110L)
            assertTrue("Heavy post-scrub prep becomes visible after delayMs", manager.isLoadingVisible.value)

            manager.startLoading(LoadingSources.PLAYBACK_PREP, "Processing...", immediate = false)
            manager.stopLoading(LoadingSources.POST_SCRUB_PREP)
            assertTrue("Seamless handoff to PLAYBACK_PREP keeps loader visible", manager.isLoadingVisible.value)

            manager.stopLoading(LoadingSources.PLAYBACK_PREP)
            assertFalse("Completion immediately hides loader at 0ms", manager.isLoadingVisible.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun loadingStateManager_immediateModeShowsExistingLoaderWithoutDelayAndHidesInstantly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = LoadingStateManager(scope, delayMs = 80L)

            // Immediate PLAYBACK_PREP makes existing FlowCutLoadingIndicator visible at 0ms
            manager.startLoading(LoadingSources.PLAYBACK_PREP, "Processing...", immediate = true)
            assertTrue("Immediate PLAYBACK_PREP must show loader immediately without delay", manager.isLoadingVisible.value)

            // Stopping clears loader immediately
            manager.stopLoading(LoadingSources.PLAYBACK_PREP)
            assertFalse("Stopping PLAYBACK_PREP must hide loader immediately", manager.isLoadingVisible.value)

            // Non-immediate loading preserves anti-flicker debounce
            manager.startLoading(LoadingSources.SEEKING, "Loading...", immediate = false)
            assertFalse("Non-immediate SEEKING must not flash at 0ms", manager.isLoadingVisible.value)
            delay(130L)
            assertTrue("Non-immediate SEEKING becomes visible after delayMs", manager.isLoadingVisible.value)
            manager.stopLoading(LoadingSources.SEEKING)
            assertFalse(manager.isLoadingVisible.value)
        } finally {
            scope.cancel()
        }
    }
}
