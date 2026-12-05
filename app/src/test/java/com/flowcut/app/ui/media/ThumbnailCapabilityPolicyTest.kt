package com.flowcut.app.ui.media

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailCapabilityPolicyTest {

    private val ultraLowDevice = DeviceProfile(
        sdk = 30,
        totalRamMb = 2048,
        isLowRam = true,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 2,
        cpuCores = 4,
        is64Bit = false
    )

    private val lowDevice = DeviceProfile(
        sdk = 31,
        totalRamMb = 3072,
        isLowRam = false,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 3,
        cpuCores = 4,
        is64Bit = true
    )

    private val midDevice = DeviceProfile(
        sdk = 33,
        totalRamMb = 4500,
        isLowRam = false,
        mediaPerfClass = 31,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 6,
        cpuCores = 8,
        is64Bit = true
    )

    private val highDevice = DeviceProfile(
        sdk = 34,
        totalRamMb = 6400,
        isLowRam = false,
        mediaPerfClass = 33,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 8,
        cpuCores = 8,
        is64Bit = true
    )

    private val flagshipDevice = DeviceProfile(
        sdk = 36,
        totalRamMb = 12288,
        isLowRam = false,
        mediaPerfClass = 35,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 16,
        cpuCores = 8,
        is64Bit = true,
        hwHevcEnc1080p = true,
        hw4kEnc = true
    )

    @Test
    fun classifiesAllFiveAndroid11To16DeviceTiers() {
        assertEquals(ThumbnailTier.ULTRA_LOW, ThumbnailCapabilityPolicy.classifyTier(ultraLowDevice))
        assertEquals(ThumbnailTier.LOW, ThumbnailCapabilityPolicy.classifyTier(lowDevice))
        assertEquals(ThumbnailTier.MID, ThumbnailCapabilityPolicy.classifyTier(midDevice))
        assertEquals(ThumbnailTier.HIGH, ThumbnailCapabilityPolicy.classifyTier(highDevice))
        assertEquals(ThumbnailTier.FLAGSHIP, ThumbnailCapabilityPolicy.classifyTier(flagshipDevice))
    }

    @Test
    fun scalesResourcesMonotonicallyAndProtectsPreviewDecoderHeadroom() {
        val pUltra = ThumbnailCapabilityPolicy.resolve(ultraLowDevice)
        val pLow = ThumbnailCapabilityPolicy.resolve(lowDevice)
        val pMid = ThumbnailCapabilityPolicy.resolve(midDevice)
        val pHigh = ThumbnailCapabilityPolicy.resolve(highDevice)
        val pFlag = ThumbnailCapabilityPolicy.resolve(flagshipDevice)

        assertTrue(pUltra.tileWidthPx < pLow.tileWidthPx)
        assertTrue(pLow.tileWidthPx < pMid.tileWidthPx)
        assertTrue(pMid.tileWidthPx < pHigh.tileWidthPx)
        assertTrue(pHigh.tileWidthPx < pFlag.tileWidthPx)

        assertTrue(pUltra.maxMemBytes < pLow.maxMemBytes)
        assertTrue(pLow.maxMemBytes < pMid.maxMemBytes)
        assertTrue(pMid.maxMemBytes < pHigh.maxMemBytes)
        assertTrue(pHigh.maxMemBytes < pFlag.maxMemBytes)

        // Entry-level devices strictly use 1 decode worker / 1 retriever slot to avoid HW codec exhaustion
        assertEquals(1, pUltra.maxDecodeWorkers)
        assertEquals(1, pUltra.maxRetrieverSlots)
        assertEquals(1, pLow.maxDecodeWorkers)
        assertEquals(1, pLow.maxRetrieverSlots)

        // Flagships unlock 3 workers while still reserving plenty of HW instances for Preview
        assertEquals(3, pFlag.maxDecodeWorkers)
        assertTrue(pFlag.maxRetrieverSlots <= flagshipDevice.hwAvcDecInstances - 2)

        // Mid-range device with scarce HW decoders (only 3 instances) stays capped at 1 worker
        val scarceCodecMid = midDevice.copy(hwAvcDecInstances = 3)
        val pScarce = ThumbnailCapabilityPolicy.resolve(scarceCodecMid)
        assertEquals(1, pScarce.maxDecodeWorkers)
        assertEquals(1, pScarce.maxRetrieverSlots)
    }

    @Test
    fun governorAndThermalPressureDowngradeImmediately() {
        val fullFlagship = ThumbnailCapabilityPolicy.resolve(flagshipDevice, governorLevel = Level.FULL)
        val reducedFlagship = ThumbnailCapabilityPolicy.resolve(
            flagshipDevice,
            governorLevel = Level.REDUCED,
            isThermalThrottling = true
        )
        val minimalFlagship = ThumbnailCapabilityPolicy.resolve(
            flagshipDevice,
            governorLevel = Level.MINIMAL,
            isMemoryLow = true
        )

        assertEquals(3, fullFlagship.maxDecodeWorkers)
        assertTrue(fullFlagship.allowAccurateRefinement)
        assertTrue(fullFlagship.allowLiveSingleLaneWhileScrub)

        assertEquals(1, reducedFlagship.maxDecodeWorkers)
        assertFalse(reducedFlagship.allowLiveSingleLaneWhileScrub)
        assertTrue(reducedFlagship.maxMemEntries < fullFlagship.maxMemEntries)

        assertEquals(1, minimalFlagship.maxDecodeWorkers)
        assertFalse(minimalFlagship.allowAccurateRefinement)
        assertTrue(minimalFlagship.maxMemEntries <= 48)
        assertEquals(500L, minimalFlagship.idleRetrieverReleaseMs)
    }

    @Test
    fun velocityAndHardwareAwareThrottleProtectsTimelineAndPreview() {
        val lowProfile = ThumbnailCapabilityPolicy.resolve(lowDevice)
        val midProfile = ThumbnailCapabilityPolicy.resolve(midDevice)
        val flagshipProfile = ThumbnailCapabilityPolicy.resolve(flagshipDevice)

        // Flinging ALWAYS uses DISK_ONLY across every device
        assertEquals(
            ThumbnailService.ThrottleMode.DISK_ONLY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = true,
                isScrubbing = false,
                isPlaying = false,
                scrollSpeedPxPerSec = 100f,
                backgroundWorkDeferred = false,
                profile = flagshipProfile
            )
        )

        // Gentle scrubbing uses live SINGLE_LANE on Mid/Flagship, but DISK_ONLY on Low-end
        assertEquals(
            ThumbnailService.ThrottleMode.SINGLE_LANE,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = true,
                isPlaying = false,
                scrollSpeedPxPerSec = 400f,
                backgroundWorkDeferred = true,
                profile = midProfile
            )
        )
        assertEquals(
            ThumbnailService.ThrottleMode.DISK_ONLY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = true,
                isPlaying = false,
                scrollSpeedPxPerSec = 400f,
                backgroundWorkDeferred = true,
                profile = lowProfile
            )
        )

        // Fast scrubbing exceeds velocity cap -> DISK_ONLY even on Mid/Flagship
        assertEquals(
            ThumbnailService.ThrottleMode.DISK_ONLY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = true,
                isPlaying = false,
                scrollSpeedPxPerSec = 2_000f,
                backgroundWorkDeferred = true,
                profile = flagshipProfile
            )
        )

        // Live playback ALWAYS uses DISK_ONLY even on Flagship so PreviewRenderer + AudioEngine have zero HW decoder contention
        assertEquals(
            ThumbnailService.ThrottleMode.DISK_ONLY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = false,
                isPlaying = true,
                scrollSpeedPxPerSec = 0f,
                backgroundWorkDeferred = false,
                profile = flagshipProfile
            )
        )
        assertFalse(flagshipProfile.allowLiveSingleLaneWhilePlaying)

        // Settled idle state uses FULL
        assertEquals(
            ThumbnailService.ThrottleMode.FULL,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = false,
                isPlaying = false,
                scrollSpeedPxPerSec = 0f,
                backgroundWorkDeferred = false,
                profile = midProfile
            )
        )
    }

    @Test
    fun latencyTrackerAvoidsOneStrikeBanAndRecoversAfterCooldown() {
        var fakeNowMs = 1_000L
        val tracker = ClipDecodeLatencyTracker(nowMsProvider = { fakeNowMs })
        val midProfile = ThumbnailCapabilityPolicy.resolve(midDevice)
        val clipPath = "/data/clips/heavy_4k.mp4"

        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))

        // A single slow frame does NOT permanently ban accurate seeking!
        tracker.recordAccurateDecode(clipPath, elapsedMs = 210L, succeeded = true, profile = midProfile)
        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))

        // A fast decode resets the slow streak
        tracker.recordAccurateDecode(clipPath, elapsedMs = 45L, succeeded = true, profile = midProfile)
        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))

        // Sustained slow streak enters temporary cooldown
        tracker.recordAccurateDecode(clipPath, elapsedMs = 240L, succeeded = true, profile = midProfile)
        tracker.recordAccurateDecode(clipPath, elapsedMs = 250L, succeeded = true, profile = midProfile)
        tracker.recordAccurateDecode(clipPath, elapsedMs = 260L, succeeded = true, profile = midProfile)
        assertFalse(tracker.shouldUseAccurateSeek(clipPath, midProfile))
        assertTrue(tracker.isCoolingDown(clipPath))

        // Once cooldown elapses, tracker re-enables accurate probing
        fakeNowMs += midProfile.accurateCooldownMs + 100L
        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))
        assertFalse(tracker.isCoolingDown(clipPath))
    }

    @Test
    fun zoomedOutPlayheadScrollBucketRemainsResponsive() {
        val zoomedOutCellStep = ThumbnailCapabilityPolicy.computeTimelineCellStepUs(pxPerSec = 8.0, dpPerSec = 4.0)
        assertEquals(5_000_000L, zoomedOutCellStep)

        // Even with 5s cell steps, scrolling 1.2s advances the trigger bucket so edge clips load promptly
        val b0 = ThumbnailCapabilityPolicy.computePlayheadScrollBucket(0L, zoomedOutCellStep)
        val b1 = ThumbnailCapabilityPolicy.computePlayheadScrollBucket(1_200_000L, zoomedOutCellStep)
        assertTrue(b1 > b0)
    }

    @Test
    fun classifiesGpuTiersAndAdaptsToWeakGpuAndSmallHeap() {
        assertEquals(
            com.flowcut.app.engine.perf.GpuTier.LOW,
            DeviceProfile.classifyGpuTier(
                totalRamMb = 2048L,
                isLowRam = true,
                mediaPerfClass = 0,
                hwAvcEnc1080p60 = false,
                hw4kEnc = false,
                glEsVersionMajor = 3,
                glEsVersionMinor = 0,
                hasVulkan11 = false
            )
        )
        assertEquals(
            com.flowcut.app.engine.perf.GpuTier.MID,
            DeviceProfile.classifyGpuTier(
                totalRamMb = 4500L,
                isLowRam = false,
                mediaPerfClass = 31,
                hwAvcEnc1080p60 = true,
                hw4kEnc = false,
                glEsVersionMajor = 3,
                glEsVersionMinor = 2,
                hasVulkan11 = false
            )
        )
        assertEquals(
            com.flowcut.app.engine.perf.GpuTier.HIGH,
            DeviceProfile.classifyGpuTier(
                totalRamMb = 6400L,
                isLowRam = false,
                mediaPerfClass = 31,
                hwAvcEnc1080p60 = true,
                hw4kEnc = false,
                glEsVersionMajor = 3,
                glEsVersionMinor = 2,
                hasVulkan11 = true
            )
        )
        assertEquals(
            com.flowcut.app.engine.perf.GpuTier.FLAGSHIP,
            DeviceProfile.classifyGpuTier(
                totalRamMb = 12288L,
                isLowRam = false,
                mediaPerfClass = 35,
                hwAvcEnc1080p60 = true,
                hw4kEnc = true,
                glEsVersionMajor = 3,
                glEsVersionMinor = 2,
                hasVulkan11 = true
            )
        )

        // Weak GPU on a mid-range RAM phone throttles UI upload cadence & caps texture footprint
        val weakGpuMid = midDevice.copy(gpuTier = com.flowcut.app.engine.perf.GpuTier.LOW)
        val pWeakGpu = ThumbnailCapabilityPolicy.resolve(weakGpuMid)
        assertTrue(pWeakGpu.notifyThrottleMs >= 56L)
        assertTrue(pWeakGpu.interTileYieldMs >= 6L)
        assertTrue(pWeakGpu.maxGpuTextureBytes <= 5L * 1024L * 1024L)
        assertFalse(pWeakGpu.allowLiveSingleLaneWhileScrub)

        // Small Dalvik heap class clamps RAM/GPU budget safely
        val smallHeapHigh = highDevice.copy(memoryClassMb = 96)
        val pSmallHeap = ThumbnailCapabilityPolicy.resolve(smallHeapHigh)
        assertTrue(pSmallHeap.maxMemBytes <= 10L * 1024L * 1024L)
        assertTrue(pSmallHeap.maxGpuTextureBytes <= 10L * 1024L * 1024L)

        // Ultra-low device in FULL level supports accurate frames with cooperative CPU pacing
        val pUltraFull = ThumbnailCapabilityPolicy.resolve(ultraLowDevice, governorLevel = Level.FULL)
        assertTrue(pUltraFull.allowAccurateRefinement)
        assertTrue(pUltraFull.interTileYieldMs >= 10L)
        assertTrue(pUltraFull.notifyThrottleMs >= 60L)
    }

    @Test
    fun computeTileSampleUsIsTrimAccurateSpeedAwareAndDuplicateFree() {
        // Trimmed clip starting at 1.35s: cell 0 MUST sample exact trim start (never floor to 1.0s!)
        val c0 = ThumbnailCapabilityPolicy.computeTileSampleUs(
            localTimelineUs = 0L,
            cellStepUs = 500_000L,
            clipInUs = 1_350_000L,
            clipOutUs = 5_000_000L
        )
        assertEquals(1_350_000L, c0)

        val c1 = ThumbnailCapabilityPolicy.computeTileSampleUs(
            localTimelineUs = 500_000L,
            cellStepUs = 500_000L,
            clipInUs = 1_350_000L,
            clipOutUs = 5_000_000L
        )
        assertTrue("Sampled frame must stay >= clipInUs", c1 >= 1_350_000L)
        assertTrue("Adjacent cell must advance past cell 0", c1 > c0)

        // 0.5x slow-motion with 500ms cells must produce distinct 250ms timestamps (zero duplicates!)
        val slowSamples = (0..3).map { idx ->
            ThumbnailCapabilityPolicy.computeTileSampleUs(
                localTimelineUs = idx * 500_000L,
                cellStepUs = 500_000L,
                clipInUs = 0L,
                clipOutUs = 4_000_000L,
                speedNum = 50,
                speedDen = 100
            )
        }
        assertEquals(listOf(0L, 250_000L, 500_000L, 750_000L), slowSamples)

        // 0.25x slow-motion with 500ms cells must produce strictly increasing unique timestamps
        val quarterSamples = (0..3).map { idx ->
            ThumbnailCapabilityPolicy.computeTileSampleUs(
                localTimelineUs = idx * 500_000L,
                cellStepUs = 500_000L,
                clipInUs = 0L,
                clipOutUs = 4_000_000L,
                speedNum = 25,
                speedDen = 100
            )
        }
        for (i in 1 until quarterSamples.size) {
            assertTrue("0.25x slow-mo cells must not duplicate", quarterSamples[i] > quarterSamples[i - 1])
        }

        // 2.0x fast-motion scales source time accurately
        assertEquals(
            2_000_000L,
            ThumbnailCapabilityPolicy.computeTileSampleUs(
                localTimelineUs = 1_000_000L,
                cellStepUs = 500_000L,
                clipInUs = 0L,
                clipOutUs = 6_000_000L,
                speedNum = 200,
                speedDen = 100
            )
        )

        // Still clips collapse to 0L; freeze-frame video clips hold clipInUs
        assertEquals(
            0L,
            ThumbnailCapabilityPolicy.computeTileSampleUs(
                localTimelineUs = 2_000_000L,
                cellStepUs = 500_000L,
                clipInUs = 0L,
                clipOutUs = 5_000_000L,
                isStill = true
            )
        )
        assertEquals(
            1_800_000L,
            ThumbnailCapabilityPolicy.computeTileSampleUs(
                localTimelineUs = 2_000_000L,
                cellStepUs = 500_000L,
                clipInUs = 1_800_000L,
                clipOutUs = 5_000_000L,
                speedNum = 0,
                speedDen = 100
            )
        )
    }

    @Test
    fun computeMaxFallbackDeltaUsIsTightlyBounded() {
        val normalDelta = ThumbnailCapabilityPolicy.computeMaxFallbackDeltaUs(cellStepUs = 500_000L)
        assertTrue(normalDelta in 500_000L..1_500_000L)

        val zoomedOutDelta = ThumbnailCapabilityPolicy.computeMaxFallbackDeltaUs(cellStepUs = 5_000_000L)
        assertEquals(1_500_000L, zoomedOutDelta)

        assertEquals(0L, ThumbnailCapabilityPolicy.computeMaxFallbackDeltaUs(cellStepUs = 500_000L, isStill = true))
        assertEquals(0L, ThumbnailCapabilityPolicy.computeMaxFallbackDeltaUs(cellStepUs = 500_000L, speedNum = 0))
    }
}
