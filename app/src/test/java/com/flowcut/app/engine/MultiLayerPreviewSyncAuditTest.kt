package com.flowcut.app.engine

import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Multi-device (Android 11+ Low-End, Mid-Range, High-End) audit test suite for
 * Main Clip + 1..4 simultaneous PIP preview playback, Pause freeze fence,
 * Resume/Seek lockstep readiness, anti-livelock scheduling, BufferQueue backpressure,
 * cold-start visibility fairness, proxy hot-swap safety, and offline Export invariants.
 */
class MultiLayerPreviewSyncAuditTest {

    private val lowEndAndroid11 = DeviceProfile(
        sdk = 30,
        totalRamMb = 3072L,
        isLowRam = true,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 3
    )

    private val midRangeAndroid12 = DeviceProfile(
        sdk = 31,
        totalRamMb = 4096L,
        isLowRam = false,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 5
    )

    private val highEndAndroid14 = DeviceProfile(
        sdk = 34,
        totalRamMb = 8192L,
        isLowRam = false,
        mediaPerfClass = 33,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 8
    )

    @Test
    fun allDeviceTiers_keepAll1To4ActivePipsAliveWhileProtectingMainClipHeadroom() {
        val profiles = listOf(
            Triple(lowEndAndroid11, Tier.LOW, 0),
            Triple(midRangeAndroid12, Tier.MID, 2),
            Triple(highEndAndroid14, Tier.HIGH, 4)
        )

        for ((device, tier, expectedMaxHw) in profiles) {
            for (activePips in 1..4) {
                for (level in Level.entries) {
                    val budget = PipDecodePolicy.resolveActiveMultiLayerBudget(
                        device = device,
                        tier = tier,
                        governorLevel = level,
                        activePipCount = activePips
                    )
                    assertTrue(
                        "Tier=$tier pips=$activePips level=$level must never evict active PIPs",
                        budget.maxActiveStreamDecoders >= activePips
                    )
                    assertTrue(
                        "Tier=$tier HW allocation must never steal Main Video reserved slots",
                        budget.maxHardwareStreamDecoders <= expectedMaxHw
                    )
                    assertTrue(
                        "Tier=$tier previewMaxDim must remain legible (>=320px)",
                        budget.previewMaxDim >= 320
                    )
                    assertTrue(
                        "Tier=$tier targetStreamFps must remain >= 12fps",
                        budget.targetStreamFps >= 12
                    )
                }
            }
        }
    }

    @Test
    fun pauseFreezeFence_freezesSyncedAndEosPipsImmediatelyAndSuppressesPostPauseStepping() {
        val frameDurUs = 33_333L

        // PIP already within 2 frames of paused Master Clock freezes immediately (zero late stepping).
        assertTrue(
            PipDecodePolicy.shouldFreezeImmediatelyOnPause(
                lastRenderedPtsUs = 1_960_000L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = frameDurUs,
                outputEos = false
            )
        )

        // PIP slightly ahead of paused target freezes immediately.
        assertTrue(
            PipDecodePolicy.shouldFreezeImmediatelyOnPause(
                lastRenderedPtsUs = 2_033_333L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = frameDurUs,
                outputEos = false
            )
        )

        // PIP at clip tail / EOS freezes immediately without re-seek ping-pong.
        assertTrue(
            PipDecodePolicy.shouldFreezeImmediatelyOnPause(
                lastRenderedPtsUs = 4_966_666L,
                targetSourceUs = 5_000_000L,
                frameDurationUs = frameDurUs,
                outputEos = true,
                mediaDurationUs = 5_000_000L
            )
        )

        // Cold-start blank PIP (-1L), scrub keyframe-only PIP, or lagging PIP (>2 frames behind)
        // must NOT freeze blank/stale — it converges silently to the exact paused frame.
        assertFalse(
            PipDecodePolicy.shouldFreezeImmediatelyOnPause(
                lastRenderedPtsUs = -1L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = frameDurUs,
                outputEos = false
            )
        )
        assertFalse(
            PipDecodePolicy.shouldFreezeImmediatelyOnPause(
                lastRenderedPtsUs = 2_000_000L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastRenderWasScrubKeyframeOnly = true
            )
        )
        assertFalse(
            PipDecodePolicy.shouldFreezeImmediatelyOnPause(
                lastRenderedPtsUs = 1_400_000L,
                targetSourceUs = 2_000_000L,
                frameDurationUs = frameDurUs,
                outputEos = false
            )
        )

        // While paused, intermediate catch-up frames MUST NEVER be presented (eliminates post-pause stepping).
        assertFalse(
            PipDecodePolicy.shouldPresentIntermediatePipFrame(
                isPaused = true,
                isColdStart = false,
                isOutputEos = false,
                pendingUnconsumedFrames = 0,
                pendingPtsUs = 1_600_000L,
                lastRenderedPtsUs = 1_400_000L
            )
        )
        assertFalse(
            PipDecodePolicy.shouldPresentIntermediatePipFrame(
                isPaused = true,
                isColdStart = true,
                isOutputEos = false,
                pendingUnconsumedFrames = 0,
                pendingPtsUs = 1_600_000L,
                lastRenderedPtsUs = -1L
            )
        )
        // Exception: cold-start PIP that hits EOS before target must show its final frame instead of staying blank.
        assertTrue(
            PipDecodePolicy.shouldPresentIntermediatePipFrame(
                isPaused = true,
                isColdStart = true,
                isOutputEos = true,
                pendingUnconsumedFrames = 0,
                pendingPtsUs = 1_900_000L,
                lastRenderedPtsUs = -1L
            )
        )
    }

    @Test
    fun activePlayback_enforcesBufferQueueBackpressureAndAlwaysShowsColdStartFirstFrame() {
        // Cold-start first frame always renders so no PIP remains invisible.
        assertTrue(
            PipDecodePolicy.shouldPresentIntermediatePipFrame(
                isPaused = false,
                isColdStart = true,
                isOutputEos = false,
                pendingUnconsumedFrames = 2,
                pendingPtsUs = 33_333L,
                lastRenderedPtsUs = -1L
            )
        )
        // Normal playback with empty/single-buffered queue presents fresher frame.
        assertTrue(
            PipDecodePolicy.shouldPresentIntermediatePipFrame(
                isPaused = false,
                isColdStart = false,
                isOutputEos = false,
                pendingUnconsumedFrames = 1,
                pendingPtsUs = 533_333L,
                lastRenderedPtsUs = 500_000L
            )
        )
        // BufferQueue backpressure: drop intermediate slice frame when >= 2 unconsumed frames are already queued.
        assertFalse(
            PipDecodePolicy.shouldPresentIntermediatePipFrame(
                isPaused = false,
                isColdStart = false,
                isOutputEos = false,
                pendingUnconsumedFrames = 2,
                pendingPtsUs = 566_666L,
                lastRenderedPtsUs = 500_000L
            )
        )
        // Never present an older/duplicate intermediate frame.
        assertFalse(
            PipDecodePolicy.shouldPresentIntermediatePipFrame(
                isPaused = false,
                isColdStart = false,
                isOutputEos = false,
                pendingUnconsumedFrames = 0,
                pendingPtsUs = 500_000L,
                lastRenderedPtsUs = 500_000L
            )
        )
    }

    @Test
    fun antiLivelockPreemption_neverCancelsMonotonicForwardPlaybackDuringLowEndFrameDrops() {
        val frameDurUs = 33_333L
        val sw4ThresholdUs = PipDecodePolicy.computeForwardSeekThresholdUs(
            isUsingHardwareCodec = false,
            activePipCount = 4,
            governorLevel = Level.FULL
        )

        // Even severe Low-End vsync hiccups (180ms, 500ms, 1.5s forward) MUST NOT preempt in-flight decode!
        for (forwardJumpUs in longArrayOf(180_000L, 500_000L, 1_500_000L, sw4ThresholdUs)) {
            assertFalse(
                "Forward jump ${forwardJumpUs}us during playback must not trigger preemption livelock",
                PipDecodePolicy.shouldPreemptOnTargetUpdate(
                    prevTargetUs = 1_000_000L,
                    newTargetUs = 1_000_000L + forwardJumpUs,
                    frameDurationUs = frameDurUs,
                    forwardSeekThresholdUs = sw4ThresholdUs,
                    isScrubbing = false
                )
            )
        }

        // Backward seek or large forward timeline jump (> threshold) DOES preempt cleanly.
        assertTrue(
            PipDecodePolicy.shouldPreemptOnTargetUpdate(
                prevTargetUs = 2_000_000L,
                newTargetUs = 1_500_000L,
                frameDurationUs = frameDurUs,
                forwardSeekThresholdUs = sw4ThresholdUs,
                isScrubbing = false
            )
        )
        assertTrue(
            PipDecodePolicy.shouldPreemptOnTargetUpdate(
                prevTargetUs = 1_000_000L,
                newTargetUs = 1_000_000L + sw4ThresholdUs + 200_000L,
                frameDurationUs = frameDurUs,
                forwardSeekThresholdUs = sw4ThresholdUs,
                isScrubbing = false
            )
        )

        // Interactive fast-scrubbing preempts promptly once user moves > 160ms away.
        assertTrue(
            PipDecodePolicy.shouldPreemptOnTargetUpdate(
                prevTargetUs = 1_000_000L,
                newTargetUs = 1_250_000L,
                frameDurationUs = frameDurUs,
                forwardSeekThresholdUs = sw4ThresholdUs,
                isScrubbing = true
            )
        )
    }

    @Test
    fun codecAwareStallDetection_protectsLowEndSwColdStartWhileKeepingFastHwRecovery() {
        // Wedged hardware decoder still recovers quickly at 18 passes / 650ms.
        assertTrue(
            PipDecodePolicy.isStreamStalledForCodec(
                consecutiveZeroOutputPasses = 18,
                activeNoOutputMs = 650L,
                isUsingHardwareCodec = true,
                hasDisplayedFrame = false
            )
        )

        // Low-End software cold-start decoder under 4-PIP load must NOT falsely fail at 20 passes / 800ms.
        assertFalse(
            PipDecodePolicy.isStreamStalledForCodec(
                consecutiveZeroOutputPasses = 20,
                activeNoOutputMs = 800L,
                isUsingHardwareCodec = false,
                hasDisplayedFrame = false
            )
        )
        assertFalse(
            PipDecodePolicy.isStreamStalledForCodec(
                consecutiveZeroOutputPasses = 40,
                activeNoOutputMs = 1_500L,
                isUsingHardwareCodec = false,
                hasDisplayedFrame = false
            )
        )
        // Genuinely broken SW cold-start still recovers once active decode exceeds 45 passes & 1800ms.
        assertTrue(
            PipDecodePolicy.isStreamStalledForCodec(
                consecutiveZeroOutputPasses = 45,
                activeNoOutputMs = 1_800L,
                isUsingHardwareCodec = false,
                hasDisplayedFrame = false
            )
        )

        // Running SW decoder (already displayed frame) uses moderate 28 passes / 1100ms recovery.
        assertFalse(
            PipDecodePolicy.isStreamStalledForCodec(
                consecutiveZeroOutputPasses = 20,
                activeNoOutputMs = 900L,
                isUsingHardwareCodec = false,
                hasDisplayedFrame = true
            )
        )
        assertTrue(
            PipDecodePolicy.isStreamStalledForCodec(
                consecutiveZeroOutputPasses = 28,
                activeNoOutputMs = 1_100L,
                isUsingHardwareCodec = false,
                hasDisplayedFrame = true
            )
        )
    }

    @Test
    fun cooperativeSwDecodeGate_prioritizesColdStartInvisiblePipWithoutStarvingSiblings() {
        val gate = CooperativeSwDecodeGate(initialMaxPermits = 1)
        val acquiredOrder = java.util.concurrent.CopyOnWriteArrayList<String>()
        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val waitersQueued = CountDownLatch(2)

        // Hold the sole Low-End SW permit first.
        val holder = Thread {
            assertTrue(gate.tryAcquire(500L, highPriority = false) { false })
            holderEntered.countDown()
            releaseHolder.await(2, TimeUnit.SECONDS)
            gate.release()
        }
        holder.start()
        assertTrue(holderEntered.await(2, TimeUnit.SECONDS))

        // Queue a normal running PIP, then a cold-start invisible PIP (highPriority = true).
        val normalWaiter = Thread {
            waitersQueued.countDown()
            if (gate.tryAcquire(1_500L, highPriority = false) { false }) {
                try {
                    acquiredOrder.add("normal")
                } finally {
                    gate.release()
                }
            }
        }
        val coldStartWaiter = Thread {
            waitersQueued.countDown()
            if (gate.tryAcquire(1_500L, highPriority = true) { false }) {
                try {
                    acquiredOrder.add("cold_start")
                } finally {
                    gate.release()
                }
            }
        }

        normalWaiter.start()
        coldStartWaiter.start()
        assertTrue(waitersQueued.await(2, TimeUnit.SECONDS))
        Thread.sleep(30L) // Let both waiters park on slotAvailable condition
        releaseHolder.countDown()

        holder.join(2_000L)
        normalWaiter.join(2_000L)
        coldStartWaiter.join(2_000L)

        assertEquals(2, acquiredOrder.size)
        assertEquals("Cold-start invisible PIP should acquire SW gate before steady-state sibling", "cold_start", acquiredOrder[0])
        assertEquals("normal", acquiredOrder[1])

        // Verify fairness bound: repeated highPriority requests cannot starve normal siblings.
        val normalCompleted = AtomicInteger(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val hpFlooder = Thread {
            while (!stop.get()) {
                if (gate.tryAcquire(50L, highPriority = true) { stop.get() }) {
                    Thread.sleep(1L)
                    gate.release()
                }
            }
        }
        val steadySibling = Thread {
            if (gate.tryAcquire(1_500L, highPriority = false) { false }) {
                try {
                    normalCompleted.incrementAndGet()
                } finally {
                    gate.release()
                }
            }
        }
        hpFlooder.start()
        Thread.sleep(10L)
        steadySibling.start()
        steadySibling.join(2_000L)
        stop.set(true)
        hpFlooder.join(2_000L)

        assertEquals("Steady sibling must never be starved by cold-start priority", 1, normalCompleted.get())
    }

    @Test
    fun proxyHotSwapSafety_andLookaheadWarming_avoidMidPlaybackDropoutsAndPopIn() {
        // Active HW PIP mid-playback should NOT tear down decoder when proxy finishes.
        assertFalse(
            PipDecodePolicy.shouldHotSwapToProxyNow(
                isActivelyPlaying = true,
                hasDisplayedFrame = true,
                isUsingHardwareCodec = true,
                currentWidth = 1920,
                currentHeight = 1080
            )
        )
        // Paused or pre-first-frame PIP swaps immediately to proxy.
        assertTrue(
            PipDecodePolicy.shouldHotSwapToProxyNow(
                isActivelyPlaying = false,
                hasDisplayedFrame = true,
                isUsingHardwareCodec = true,
                currentWidth = 1920,
                currentHeight = 1080
            )
        )
        assertTrue(
            PipDecodePolicy.shouldHotSwapToProxyNow(
                isActivelyPlaying = true,
                hasDisplayedFrame = false,
                isUsingHardwareCodec = true,
                currentWidth = 1920,
                currentHeight = 1080
            )
        )
        // Struggling SW decoder on >=1080p original media swaps to lightweight proxy immediately.
        assertTrue(
            PipDecodePolicy.shouldHotSwapToProxyNow(
                isActivelyPlaying = true,
                hasDisplayedFrame = true,
                isUsingHardwareCodec = false,
                currentWidth = 1920,
                currentHeight = 1080
            )
        )

        // Lookahead warms upcoming PIP entering within 1.2s when spare warm slots exist.
        assertTrue(
            PipDecodePolicy.shouldLookaheadWarmPip(
                timelineUs = 2_000_000L,
                pipStartUs = 2_900_000L,
                pipEndUs = 6_000_000L,
                lookaheadUs = 1_200_000L,
                activeStreamCount = 3,
                maxTotalStreams = 5
            )
        )
        // Does not warm if too far ahead, already active, or pool full.
        assertFalse(
            PipDecodePolicy.shouldLookaheadWarmPip(
                timelineUs = 2_000_000L,
                pipStartUs = 4_000_000L,
                pipEndUs = 6_000_000L,
                lookaheadUs = 1_200_000L,
                activeStreamCount = 2,
                maxTotalStreams = 5
            )
        )
        assertFalse(
            PipDecodePolicy.shouldLookaheadWarmPip(
                timelineUs = 2_000_000L,
                pipStartUs = 2_900_000L,
                pipEndUs = 6_000_000L,
                lookaheadUs = 1_200_000L,
                activeStreamCount = 5,
                maxTotalStreams = 5
            )
        )
    }

    @Test
    fun playPauseResumeSeekReadiness_synchronizesMainAnd4PipsWithoutUnnecessaryStalls() {
        // Pause -> Resume when Main + all 4 PIPs + Audio are ready starts in 0ms.
        assertEquals(
            PlayStartDecision.START_IMMEDIATELY,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true,
                isHeavyMultiLayer = true
            )
        )

        // Play tapped right after fast scrub/fling or wrap-to-start with 4 PIPs prepares lockstep first.
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = true,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true,
                isHeavyMultiLayer = true
            )
        )
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = true,
                isMainVideoReady = true,
                areActivePipsReady = true,
                isAudioReady = true,
                isHeavyMultiLayer = true
            )
        )
        // Play tapped while any active PIP is still cold-starting waits cleanly up to device budget.
        assertEquals(
            PlayStartDecision.SHOW_LOADER_AND_PREPARE,
            PlaybackReadinessPolicy.decidePlayStart(
                hasMainClips = true,
                wasScrubbingOrFlinging = false,
                didWrapToStart = false,
                isMainVideoReady = true,
                areActivePipsReady = false,
                isAudioReady = true,
                isHeavyMultiLayer = true
            )
        )

        // Device readiness budgets scale monotonically from High-End -> Mid-Range -> Low-End for 4 PIPs.
        val highBudget = PlaybackReadinessPolicy.resolveBudget(Tier.HIGH, activePipCount = 4)
        val midBudget = PlaybackReadinessPolicy.resolveBudget(Tier.MID, activePipCount = 4)
        val lowBudget = PlaybackReadinessPolicy.resolveBudget(Tier.LOW, activePipCount = 4)
        assertTrue(highBudget.maxWaitMs < midBudget.maxWaitMs)
        assertTrue(midBudget.maxWaitMs < lowBudget.maxWaitMs)
        assertTrue(lowBudget.minAudioBufferedMs >= midBudget.minAudioBufferedMs)

        // Scrub/fling mode detection matches timeline scrolling & interactive modes.
        assertTrue(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.SCRUBBING))
        assertTrue(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.FLINGING))
        assertTrue(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.PAUSED, isTimelineScrolling = true))
        assertFalse(PlaybackReadinessPolicy.isScrubOrFlingMode(PlayMode.PAUSED, isTimelineScrolling = false))

        // Export invariant: offline synchronous export NEVER uses keyframe shortcut or preview downscaling.
        assertFalse(
            PipDecodePolicy.shouldUseKeyframeFastPath(
                isSynchronousExport = true,
                hasReadyProxy = false,
                lastBucket = 0L,
                targetBucket = 250L,
                lastDecodeDurationMs = 500L
            )
        )
    }
}
