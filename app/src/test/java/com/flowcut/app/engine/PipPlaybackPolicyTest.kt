package com.flowcut.app.engine

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipPlaybackPolicyTest {

    @Test
    fun resolvePlaybackProfile_reservesMainVideoHardwareHeadroomAcrossTiers() {
        val lowEnd = DeviceProfile(
            sdk = 30,
            totalRamMb = 2800L,
            isLowRam = true,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = false,
            hwAvcDecInstances = 3
        )
        val lowProfile = PipDecodePolicy.resolvePlaybackProfile(lowEnd, Tier.LOW)
        assertEquals(0, lowProfile.maxHardwareStreamDecoders)
        assertEquals(2, lowProfile.maxConcurrentStreamDecoders)
        assertEquals(540, lowProfile.previewMaxDim)

        val midRange = DeviceProfile(
            sdk = 31,
            totalRamMb = 4096L,
            isLowRam = false,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 5
        )
        val midProfile = PipDecodePolicy.resolvePlaybackProfile(midRange, Tier.MID)
        assertEquals(2, midProfile.maxHardwareStreamDecoders)
        assertEquals(3, midProfile.maxConcurrentStreamDecoders)
        assertEquals(640, midProfile.previewMaxDim)

        val highEnd = DeviceProfile(
            sdk = 34,
            totalRamMb = 8192L,
            isLowRam = false,
            mediaPerfClass = 33,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 8
        )
        val highProfile = PipDecodePolicy.resolvePlaybackProfile(highEnd, Tier.HIGH)
        assertEquals(4, highProfile.maxHardwareStreamDecoders)
        assertEquals(4, highProfile.maxConcurrentStreamDecoders)
        assertEquals(720, highProfile.previewMaxDim)
        assertEquals(60, highProfile.maxStreamFps)

        // High-RAM device with tight HW decoder pool must still reserve Main Video slots
        val constrainedHigh = highEnd.copy(hwAvcDecInstances = 3)
        val constrainedProfile = PipDecodePolicy.resolvePlaybackProfile(constrainedHigh, Tier.HIGH)
        assertEquals(0, constrainedProfile.maxHardwareStreamDecoders)
        assertTrue(constrainedProfile.maxConcurrentStreamDecoders >= 2)
    }

    @Test
    fun decideStreamAction_streamsContinuouslyForwardWithoutSpuriousFlushes() {
        val frameDurUs = 33_333L

        // Cold start requires initial seek & flush
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 500_000L,
                lastRenderedPtsUs = -1L,
                currentDecoderPtsUs = -1L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = -1L
            )
        )

        // Same frame window holds without wasted decode
        assertEquals(
            PipStreamAction.HOLD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 510_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Advancing monotonically to next frame decodes sequentially forward (never flushes)
        assertEquals(
            PipStreamAction.DECODE_FORWARD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 533_333L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Fast 2x/4x forward advance within 2.5s still streams forward without GOP seek stall
        assertEquals(
            PipStreamAction.DECODE_FORWARD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 1_500_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Large forward jump > 2.5s seeks cleanly to target GOP
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 4_000_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Backward scrub seeks cleanly
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 200_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )
    }

    @Test
    fun decideStreamAction_holdsConfirmedEosTailAndRecoversOnBackwardSeek() {
        val frameDurUs = 33_333L

        // At clip tail after EOS: hold final frame (no ping-pong seek loop)
        assertEquals(
            PipStreamAction.HOLD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 5_000_000L,
                lastRenderedPtsUs = 4_966_000L,
                currentDecoderPtsUs = 4_966_000L,
                frameDurationUs = frameDurUs,
                outputEos = true,
                lastVideoPtsUs = 4_966_000L
            )
        )

        // Scrubbing backward out of EOS triggers clean SEEK_AND_FLUSH
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 2_000_000L,
                lastRenderedPtsUs = 4_966_000L,
                currentDecoderPtsUs = 4_966_000L,
                frameDurationUs = frameDurUs,
                outputEos = true,
                lastVideoPtsUs = 4_966_000L
            )
        )
    }

    @Test
    fun stallAndIdleReclamationAndAspectDims_behaveDeterministically() {
        assertFalse(PipDecodePolicy.isStreamStalled(consecutiveZeroOutputPasses = 5, elapsedWithoutFrameMs = 200L))
        assertFalse(PipDecodePolicy.isStreamStalled(consecutiveZeroOutputPasses = 20, elapsedWithoutFrameMs = 300L))
        assertTrue(PipDecodePolicy.isStreamStalled(consecutiveZeroOutputPasses = 20, elapsedWithoutFrameMs = 700L))

        assertFalse(PipDecodePolicy.shouldReclaimIdleStream(lastAccessMs = 1000L, nowMs = 2500L, idleReleaseMs = 3000L))
        assertTrue(PipDecodePolicy.shouldReclaimIdleStream(lastAccessMs = 1000L, nowMs = 4500L, idleReleaseMs = 3000L))

        val (portW, portH) = PipDecodePolicy.computeAdaptivePreviewDims(1080, 1920, maxDimCap = 720)
        assertEquals(720, portH)
        assertEquals(404, portW)
        assertEquals(0, portW % 2)
        assertEquals(0, portH % 2)

        val (landW, landH) = PipDecodePolicy.computeAdaptivePreviewDims(1920, 1080, maxDimCap = 540)
        assertEquals(540, landW)
        assertEquals(302, landH)
        assertEquals(0, landW % 2)
        assertEquals(0, landH % 2)
    }

    @Test
    fun resolveActiveMultiLayerBudget_supportsAllFourPipsWithoutEvictionAcrossAllTiers() {
        val lowEnd = DeviceProfile(
            sdk = 30,
            totalRamMb = 2800L,
            isLowRam = true,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = false,
            hwAvcDecInstances = 3
        )
        val midRange = DeviceProfile(
            sdk = 31,
            totalRamMb = 4096L,
            isLowRam = false,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 5
        )
        val highEnd = DeviceProfile(
            sdk = 34,
            totalRamMb = 8192L,
            isLowRam = false,
            mediaPerfClass = 33,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 8
        )

        // Low-End with 4 simultaneous PIPs: ALL 4 stay alive (zero eviction thrash!),
        // 0 HW PIPs (Main Video protected), 1 cooperative SW decode at a time (zero CPU ANR),
        // adaptive 360p preview resolution & 20fps cadence with 20ms SW slice.
        val low4 = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = lowEnd,
            tier = Tier.LOW,
            governorLevel = com.flowcut.app.engine.perf.Level.FULL,
            activePipCount = 4
        )
        assertEquals(4, low4.maxActiveStreamDecoders)
        assertEquals(0, low4.maxHardwareStreamDecoders)
        assertEquals(1, low4.maxConcurrentSwDecodes)
        assertEquals(360, low4.previewMaxDim)
        assertEquals(20, low4.targetStreamFps)
        assertEquals(20L, low4.swSliceBudgetMs)

        // Mid-Range with 4 simultaneous PIPs: ALL 4 stay alive, 2 HW + 2 SW cooperative, 480p @ 24fps.
        val mid4 = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = midRange,
            tier = Tier.MID,
            governorLevel = com.flowcut.app.engine.perf.Level.FULL,
            activePipCount = 4
        )
        assertEquals(4, mid4.maxActiveStreamDecoders)
        assertEquals(2, mid4.maxHardwareStreamDecoders)
        assertEquals(2, mid4.maxConcurrentSwDecodes)
        assertEquals(480, mid4.previewMaxDim)
        assertEquals(24, mid4.targetStreamFps)

        // High-End with 4 simultaneous PIPs: ALL 4 stay alive on HW (4 spare HW after reserving 3 for Main), 640p @ 30fps.
        val high4 = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = highEnd,
            tier = Tier.HIGH,
            governorLevel = com.flowcut.app.engine.perf.Level.FULL,
            activePipCount = 4
        )
        assertEquals(4, high4.maxActiveStreamDecoders)
        assertEquals(4, high4.maxHardwareStreamDecoders)
        assertEquals(640, high4.previewMaxDim)
        assertEquals(30, high4.targetStreamFps)
    }

    @Test
    fun resolveActiveMultiLayerBudget_respondsToGovernorPressureAndLiveHwExhaustion() {
        val highEnd = DeviceProfile(
            sdk = 34,
            totalRamMb = 8192L,
            isLowRam = false,
            mediaPerfClass = 33,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 8
        )
        val full1 = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = highEnd,
            tier = Tier.HIGH,
            governorLevel = com.flowcut.app.engine.perf.Level.FULL,
            activePipCount = 1
        )
        val reduced4 = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = highEnd,
            tier = Tier.HIGH,
            governorLevel = com.flowcut.app.engine.perf.Level.REDUCED,
            activePipCount = 4
        )
        val minimal4 = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = highEnd,
            tier = Tier.HIGH,
            governorLevel = com.flowcut.app.engine.perf.Level.MINIMAL,
            activePipCount = 4,
            liveHwBudgetCap = 0
        )

        // Governor pressure must strictly step down resolution & cadence (never maxOf!),
        // while still keeping all 4 PIP layers visible.
        assertEquals(4, reduced4.maxActiveStreamDecoders)
        assertEquals(4, minimal4.maxActiveStreamDecoders)
        assertTrue(reduced4.previewMaxDim < full1.previewMaxDim)
        assertTrue(minimal4.previewMaxDim < reduced4.previewMaxDim)
        assertTrue(reduced4.targetStreamFps < full1.targetStreamFps)
        assertTrue(minimal4.targetStreamFps < reduced4.targetStreamFps)
        assertTrue(minimal4.targetStreamFps >= 12)
        // Runtime hardware exhaustion signal immediately drops HW allocation to 0 & limits SW concurrency to 1
        assertEquals(0, minimal4.maxHardwareStreamDecoders)
        assertEquals(1, minimal4.maxConcurrentSwDecodes)
        assertEquals(0, minimal4.maxOffscreenWarmDecoders)
    }

    @Test
    fun proxyAdmission_renderStormSuppression_andExportAccuracy_arePreserved() {
        // Proxy generation adapts to stacked PIPs & 4K even on HIGH tier
        assertTrue(PipDecodePolicy.shouldAutoGenerateProxy(Tier.LOW, totalVideoPipCount = 1))
        assertTrue(PipDecodePolicy.shouldAutoGenerateProxy(Tier.MID, totalVideoPipCount = 1))
        assertFalse(PipDecodePolicy.shouldAutoGenerateProxy(Tier.HIGH, totalVideoPipCount = 1, intrinsicWidth = 1920, intrinsicHeight = 1080))
        assertTrue(PipDecodePolicy.shouldAutoGenerateProxy(Tier.HIGH, totalVideoPipCount = 2, intrinsicWidth = 1920, intrinsicHeight = 1080))
        assertTrue(PipDecodePolicy.shouldAutoGenerateProxy(Tier.HIGH, totalVideoPipCount = 1, intrinsicWidth = 3840, intrinsicHeight = 2160))
        assertTrue(PipDecodePolicy.shouldAutoGenerateProxy(Tier.HIGH, totalVideoPipCount = 1, hwExhausted = true))

        // Render-storm suppression: first frame always renders, paused always renders,
        // redundant mid-playback PIP callbacks are suppressed while FrameDriver drives vsync.
        assertTrue(PipDecodePolicy.shouldNotifyFrameReadyOnGl(isActivelyPlaying = true, hasDisplayedFirstFrame = false))
        assertFalse(PipDecodePolicy.shouldNotifyFrameReadyOnGl(isActivelyPlaying = true, hasDisplayedFirstFrame = true))
        assertTrue(PipDecodePolicy.shouldNotifyFrameReadyOnGl(isActivelyPlaying = false, hasDisplayedFirstFrame = true))

        // Lagging 4-PIP SW stream uses tighter forward jump threshold than single HW stream
        val hwThreshold = PipDecodePolicy.computeForwardSeekThresholdUs(
            isUsingHardwareCodec = true,
            activePipCount = 1,
            governorLevel = com.flowcut.app.engine.perf.Level.FULL
        )
        val sw4Threshold = PipDecodePolicy.computeForwardSeekThresholdUs(
            isUsingHardwareCodec = false,
            activePipCount = 4,
            governorLevel = com.flowcut.app.engine.perf.Level.FULL
        )
        assertTrue(sw4Threshold < hwThreshold)

        // Offline export NEVER uses keyframe approximation fast-path
        assertFalse(
            PipDecodePolicy.shouldUseKeyframeFastPath(
                isSynchronousExport = true,
                hasReadyProxy = false,
                lastBucket = 0L,
                targetBucket = 100L,
                lastDecodeDurationMs = 200L
            )
        )
    }

    @Test
    fun cooperativeSwDecodeGate_boundsConcurrencyAndAllowsAllFourWorkersToProgress() {
        val gate = CooperativeSwDecodeGate(initialMaxPermits = 1)
        val activeNow = java.util.concurrent.atomic.AtomicInteger(0)
        val peakActive = java.util.concurrent.atomic.AtomicInteger(0)
        val completedCounts = IntArray(4)
        val threads = Array(4) { idx ->
            Thread {
                var slices = 0
                val deadline = System.currentTimeMillis() + 3_000L
                while (slices < 4 && System.currentTimeMillis() < deadline) {
                    if (gate.tryAcquire(200L) { false }) {
                        try {
                            val cur = activeNow.incrementAndGet()
                            peakActive.accumulateAndGet(cur) { a, b -> maxOf(a, b) }
                            Thread.sleep(5L)
                            slices++
                        } finally {
                            activeNow.decrementAndGet()
                            gate.release()
                        }
                    }
                }
                completedCounts[idx] = slices
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(5_000L) }

        assertEquals(1, peakActive.get())
        for (i in 0 until 4) {
            assertEquals("Worker $i should complete all 4 cooperative slices", 4, completedCounts[i])
        }

        // Dynamic permit upgrade to 2 (e.g., Mid-Range / High-End) takes effect cleanly
        gate.updateMaxPermits(2)
        assertTrue(gate.tryAcquire(100L) { false })
        assertTrue(gate.tryAcquire(100L) { false })
        assertFalse(gate.tryAcquire(20L) { false })
        gate.release()
        gate.release()
    }

    @Test
    fun hardwareOperatingRate_antiGopRewind_andNearestVsyncHold_preventVideoStutter() {
        // Hardware VPU must NEVER be downclocked below 30fps even when target cadence is 20fps
        assertEquals(30, PipDecodePolicy.computeEffectiveHardwareOperatingRate(nativeVideoFps = 24, targetStreamFps = 20))
        assertEquals(30, PipDecodePolicy.computeEffectiveHardwareOperatingRate(nativeVideoFps = 30, targetStreamFps = 24))
        assertEquals(60, PipDecodePolicy.computeEffectiveHardwareOperatingRate(nativeVideoFps = 60, targetStreamFps = 30))
        assertEquals(60, PipDecodePolicy.computeEffectiveHardwareOperatingRate(nativeVideoFps = 120, targetStreamFps = 60))

        // Forward-lag seek inside same GOP (sync=0s, GOP=3s, current=1.2s, target=2.5s) is suppressed
        assertTrue(
            PipDecodePolicy.shouldSuppressForwardLagSeek(
                targetUs = 2_500_000L,
                currentDecoderPtsUs = 1_200_000L,
                lastSeenSyncPtsUs = 0L,
                estimatedGopUs = 3_000_000L,
                noForwardSeekUntilUs = -1L
            )
        )
        // Forward-lag seek past next GOP boundary (target=3.5s >= 0 + 3.0s) is allowed
        assertFalse(
            PipDecodePolicy.shouldSuppressForwardLagSeek(
                targetUs = 3_500_000L,
                currentDecoderPtsUs = 1_200_000L,
                lastSeenSyncPtsUs = 0L,
                estimatedGopUs = 3_000_000L,
                noForwardSeekUntilUs = -1L
            )
        )
        // Explicit cooldown after a same-GOP landing suppresses repeat rewind thrashing
        assertTrue(
            PipDecodePolicy.shouldSuppressForwardLagSeek(
                targetUs = 4_000_000L,
                currentDecoderPtsUs = 1_500_000L,
                lastSeenSyncPtsUs = 0L,
                estimatedGopUs = 2_500_000L,
                noForwardSeekUntilUs = 5_000_000L
            )
        )
        // Backward scrub is NEVER suppressed
        assertFalse(
            PipDecodePolicy.shouldSuppressForwardLagSeek(
                targetUs = 500_000L,
                currentDecoderPtsUs = 1_200_000L,
                lastSeenSyncPtsUs = 0L,
                estimatedGopUs = 3_000_000L,
                noForwardSeekUntilUs = 5_000_000L
            )
        )

        // Nearest-vsync HOLD boundary on 30fps stream (frameDur = 33.3ms, half = 16.6ms):
        // +10ms holds, +20ms starts DECODE_FORWARD ahead of vsync instead of waiting until +25ms
        assertEquals(
            PipStreamAction.HOLD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 510_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = 33_333L,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )
        assertEquals(
            PipStreamAction.DECODE_FORWARD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 520_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = 33_333L,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )
    }
}
