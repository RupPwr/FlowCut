package com.flowcut.app.ui.media

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.GpuTier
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
    fun enforcesExactTenSecondThumbnailFrequencyIncludingPartialFinalSegment() {
        // Required benchmarks: 1 min = 6, 7m30s = 45, 15 min = 90
        assertEquals(6, ThumbnailCapabilityPolicy.computeSegmentCount(60_000_000L))
        assertEquals(45, ThumbnailCapabilityPolicy.computeSegmentCount(450_000_000L))
        assertEquals(90, ThumbnailCapabilityPolicy.computeSegmentCount(900_000_000L))

        // Exact 10s boundary must not emit an extra thumbnail
        assertEquals(1, ThumbnailCapabilityPolicy.computeSegmentCount(10_000_000L))
        assertEquals(2, ThumbnailCapabilityPolicy.computeSegmentCount(10_000_001L))

        // Partial final segments always receive their own thumbnail
        assertEquals(7, ThumbnailCapabilityPolicy.computeSegmentCount(65_000_000L))
        assertEquals(1, ThumbnailCapabilityPolicy.computeSegmentCount(4_000_000L))
        assertEquals(0, ThumbnailCapabilityPolicy.computeSegmentCount(0L))

        // Still image and freeze-frame collapse to 1 unique thumbnail
        assertEquals(1, ThumbnailCapabilityPolicy.computeSegmentCount(60_000_000L, isStill = true))
        assertEquals(1, ThumbnailCapabilityPolicy.computeSegmentCount(60_000_000L, speedNum = 0))
    }

    @Test
    fun plansUniqueAccurateTenSecondTimestampsWithoutDuplicates() {
        // 1-minute clip -> 6 unique timestamps: 0s, 10s, 20s, 30s, 40s, 50s
        val oneMin = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = 60_000_000L,
            clipInUs = 0L,
            clipOutUs = 60_000_000L
        )
        assertEquals(6, oneMin.size)
        assertEquals(listOf(0L, 10_000_000L, 20_000_000L, 30_000_000L, 40_000_000L, 50_000_000L), oneMin.toList())

        // 15-minute clip -> 90 strictly increasing unique timestamps
        val fifteenMin = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = 900_000_000L,
            clipInUs = 0L,
            clipOutUs = 900_000_000L
        )
        assertEquals(90, fifteenMin.size)
        assertEquals(0L, fifteenMin.first())
        assertEquals(890_000_000L, fifteenMin.last())
        for (i in 1 until fifteenMin.size) {
            assertEquals(10_000_000L, fifteenMin[i] - fifteenMin[i - 1])
        }

        // 7m30s (450s) -> 45 unique timestamps
        val sevenHalfMin = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = 450_000_000L,
            clipInUs = 0L,
            clipOutUs = 450_000_000L
        )
        assertEquals(45, sevenHalfMin.size)
        assertEquals(440_000_000L, sevenHalfMin.last())

        // 65s clip -> 7 unique timestamps including partial segment [60s..65s)
        val sixtyFiveSec = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = 65_000_000L,
            clipInUs = 0L,
            clipOutUs = 65_000_000L
        )
        assertEquals(7, sixtyFiveSec.size)
        assertEquals(60_000_000L, sixtyFiveSec.last())

        // Trimmed clip [3.5s..28.5s] (25s duration -> 3 segments: 3.5s, 13.5s, 23.5s)
        val trimmed = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = 25_000_000L,
            clipInUs = 3_500_000L,
            clipOutUs = 28_500_000L
        )
        assertEquals(listOf(3_500_000L, 13_500_000L, 23_500_000L), trimmed.toList())

        // Speed-aware 0.5x slow-mo (30s timeline -> 15s source: 0s, 5s, 10s)
        val slowMo = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = 30_000_000L,
            clipInUs = 0L,
            clipOutUs = 15_000_000L,
            speedNum = 50,
            speedDen = 100
        )
        assertEquals(listOf(0L, 5_000_000L, 10_000_000L), slowMo.toList())

        // Speed-aware 2.0x fast-mo (30s timeline -> 60s source: 0s, 20s, 40s)
        val fastMo = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = 30_000_000L,
            clipInUs = 0L,
            clipOutUs = 60_000_000L,
            speedNum = 200,
            speedDen = 100
        )
        assertEquals(listOf(0L, 20_000_000L, 40_000_000L), fastMo.toList())
    }

    @Test
    fun classifiesAllFiveAndroid11To16DeviceTiers() {
        assertEquals(ThumbnailTier.ULTRA_LOW, ThumbnailCapabilityPolicy.classifyTier(ultraLowDevice))
        assertEquals(ThumbnailTier.LOW, ThumbnailCapabilityPolicy.classifyTier(lowDevice))
        assertEquals(ThumbnailTier.MID, ThumbnailCapabilityPolicy.classifyTier(midDevice))
        assertEquals(ThumbnailTier.HIGH, ThumbnailCapabilityPolicy.classifyTier(highDevice))
        assertEquals(ThumbnailTier.FLAGSHIP, ThumbnailCapabilityPolicy.classifyTier(flagshipDevice))
    }

    @Test
    fun enforcesCompactResolutionFourToFiveMbDiskBudgetAndBoundedLruRamAcrossTiers() {
        val pUltra = ThumbnailCapabilityPolicy.resolve(ultraLowDevice)
        val pLow = ThumbnailCapabilityPolicy.resolve(lowDevice)
        val pMid = ThumbnailCapabilityPolicy.resolve(midDevice)
        val pHigh = ThumbnailCapabilityPolicy.resolve(highDevice)
        val pFlag = ThumbnailCapabilityPolicy.resolve(flagshipDevice)

        // Monotonic compact low-res scaling (<= 160x90 max)
        assertTrue(pUltra.tileWidthPx < pLow.tileWidthPx)
        assertTrue(pLow.tileWidthPx < pMid.tileWidthPx)
        assertTrue(pMid.tileWidthPx < pHigh.tileWidthPx)
        assertTrue(pHigh.tileWidthPx < pFlag.tileWidthPx)
        assertTrue(pFlag.tileWidthPx <= 160)
        assertTrue(pFlag.tileHeightPx <= 90)

        // Disk cache tightly targets 4-5 MB for 90 WebP thumbnails across all tiers,
        // while compact RGB_565 RAM budgets comfortably retain a full 90-tile clip across
        // scrolling and playhead moves without unbounded growth.
        for (p in listOf(pUltra, pLow, pMid, pHigh, pFlag)) {
            assertTrue("Disk cap must stay within 4..5 MB, got ${p.maxDiskBytes}", p.maxDiskBytes in (4L * 1024L * 1024L)..(5L * 1024L * 1024L))
            val ninetyTileRgb565Bytes = 90L * p.tileWidthPx.toLong() * p.tileHeightPx.toLong() * 2L
            assertTrue("Decoded RAM LRU cap must fit a full 90-tile clip while staying bounded, got ${p.maxMemEntries}", p.maxMemEntries in 100..320)
            assertTrue("Decoded RAM byte cap (${p.maxMemBytes}) must fit 90 RGB_565 tiles ($ninetyTileRgb565Bytes)", p.maxMemBytes >= ninetyTileRgb565Bytes)
            assertTrue("Decoded RAM byte cap must stay <= 10 MB, got ${p.maxMemBytes}", p.maxMemBytes <= 10L * 1024L * 1024L)
        }

        // Adaptive batch sizes scale monotonically with device tier
        assertTrue(pUltra.backgroundBatchSize < pLow.backgroundBatchSize)
        assertTrue(pLow.backgroundBatchSize < pMid.backgroundBatchSize)
        assertTrue(pMid.backgroundBatchSize < pHigh.backgroundBatchSize)
        assertTrue(pHigh.backgroundBatchSize < pFlag.backgroundBatchSize)

        // Parallelism respects HW codec headroom (at least 2 reserved for Preview/Export)
        assertEquals(1, pUltra.maxDecodeWorkers)
        assertEquals(1, pLow.maxDecodeWorkers)
        assertEquals(3, pFlag.maxDecodeWorkers)
        assertTrue(pFlag.maxRetrieverSlots <= flagshipDevice.hwAvcDecInstances - 2)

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
        assertTrue(fullFlagship.allowLiveSingleLaneWhilePlaying)

        assertEquals(1, reducedFlagship.maxDecodeWorkers)
        assertFalse(reducedFlagship.allowLiveSingleLaneWhileScrub)
        assertFalse(reducedFlagship.allowLiveSingleLaneWhilePlaying)
        assertTrue(reducedFlagship.maxMemEntries < fullFlagship.maxMemEntries)
        assertTrue(reducedFlagship.backgroundBatchSize < fullFlagship.backgroundBatchSize)

        assertEquals(1, minimalFlagship.maxDecodeWorkers)
        assertFalse(minimalFlagship.allowAccurateRefinement)
        assertTrue(minimalFlagship.maxMemEntries <= 32)
        assertTrue(minimalFlagship.maxMemBytes <= 768L * 1024L)
        assertEquals(500L, minimalFlagship.idleRetrieverReleaseMs)
    }

    @Test
    fun velocityPlaybackAndPauseThrottleProtectsTimelineAndPreview() {
        val lowProfile = ThumbnailCapabilityPolicy.resolve(lowDevice)
        val midProfile = ThumbnailCapabilityPolicy.resolve(midDevice)
        val flagshipProfile = ThumbnailCapabilityPolicy.resolve(flagshipDevice)

        // Explicit pause ALWAYS forces DISK_ONLY
        assertEquals(
            ThumbnailService.ThrottleMode.DISK_ONLY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = false,
                isPlaying = false,
                scrollSpeedPxPerSec = 0f,
                backgroundWorkDeferred = false,
                profile = flagshipProfile,
                isExplicitlyPaused = true
            )
        )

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

        // Playback runs at LOW_PRIORITY on Mid/Flagship (Full level) and DISK_ONLY on Low-end
        assertEquals(
            ThumbnailService.ThrottleMode.LOW_PRIORITY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = false,
                isPlaying = true,
                scrollSpeedPxPerSec = 0f,
                backgroundWorkDeferred = false,
                profile = midProfile
            )
        )
        assertEquals(
            ThumbnailService.ThrottleMode.LOW_PRIORITY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = false,
                isPlaying = true,
                scrollSpeedPxPerSec = 0f,
                backgroundWorkDeferred = false,
                profile = flagshipProfile
            )
        )
        assertEquals(
            ThumbnailService.ThrottleMode.DISK_ONLY,
            ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = false,
                isScrubbing = false,
                isPlaying = true,
                scrollSpeedPxPerSec = 0f,
                backgroundWorkDeferred = false,
                profile = lowProfile
            )
        )

        // Gentle scrub -> SINGLE_LANE on Mid, DISK_ONLY on Low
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

        // Settled idle -> FULL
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
    fun timelineCellStepRemainsStrictlyTenSecondsAcrossAllZoomLevelsAndDisablesNeighborFallback() {
        assertEquals(10_000_000L, ThumbnailCapabilityPolicy.computeTimelineCellStepUs(pxPerSec = 2.0, dpPerSec = 1.0))
        assertEquals(10_000_000L, ThumbnailCapabilityPolicy.computeTimelineCellStepUs(pxPerSec = 80.0, dpPerSec = 30.0))
        assertEquals(10_000_000L, ThumbnailCapabilityPolicy.computeTimelineCellStepUs(pxPerSec = 400.0, dpPerSec = 150.0))

        // Zero fallback delta guarantees adjacent 10-second segments never leak duplicate frames
        assertEquals(0L, ThumbnailCapabilityPolicy.computeMaxFallbackDeltaUs())
        assertEquals(0L, ThumbnailCapabilityPolicy.computeMaxFallbackDeltaUs(isStill = true))
    }

    @Test
    fun latencyTrackerAvoidsOneStrikeBanAndRecoversAfterCooldown() {
        var fakeNowMs = 1_000L
        val tracker = ClipDecodeLatencyTracker(nowMsProvider = { fakeNowMs })
        val midProfile = ThumbnailCapabilityPolicy.resolve(midDevice)
        val clipPath = "/data/clips/heavy_4k.mp4"

        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))
        tracker.recordAccurateDecode(clipPath, elapsedMs = 260L, succeeded = true, profile = midProfile)
        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))

        tracker.recordAccurateDecode(clipPath, elapsedMs = 45L, succeeded = true, profile = midProfile)
        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))

        repeat(midProfile.accurateSlowStreakThreshold) {
            tracker.recordAccurateDecode(clipPath, elapsedMs = 300L, succeeded = true, profile = midProfile)
        }
        assertFalse(tracker.shouldUseAccurateSeek(clipPath, midProfile))
        assertTrue(tracker.isCoolingDown(clipPath))

        fakeNowMs += midProfile.accurateCooldownMs + 100L
        assertTrue(tracker.shouldUseAccurateSeek(clipPath, midProfile))
        assertFalse(tracker.isCoolingDown(clipPath))
    }

    @Test
    fun adaptsWeakGpuAndSmallHeapSafely() {
        val weakGpuMid = midDevice.copy(gpuTier = GpuTier.LOW)
        val pWeakGpu = ThumbnailCapabilityPolicy.resolve(weakGpuMid)
        assertTrue(pWeakGpu.notifyThrottleMs >= 56L)
        assertTrue(pWeakGpu.interTileYieldMs >= 8L)
        assertTrue(pWeakGpu.maxGpuTextureBytes <= 2_048L * 1024L)
        assertTrue(pWeakGpu.maxMemEntries >= 90)
        assertFalse(pWeakGpu.allowLiveSingleLaneWhileScrub)
        assertFalse(pWeakGpu.allowLiveSingleLaneWhilePlaying)

        val smallHeapHigh = highDevice.copy(memoryClassMb = 64)
        val pSmallHeap = ThumbnailCapabilityPolicy.resolve(smallHeapHigh)
        assertTrue(pSmallHeap.maxMemBytes <= 2_048L * 1024L)
    }

    @Test
    fun pipThumbnailCountCapsLargestAtThreeAndAllocatesOneToTwoForSmallerLayers() {
        val largestUs = 60_000_000L // 60s largest PIP
        // Largest PIP layer gets at most 3 thumbnails (never more, even for 15-minute PIP)
        assertEquals(
            3,
            ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                pipDurationUs = largestUs,
                maxPipDurationUs = largestUs,
                isImage = false
            )
        )
        assertEquals(
            3,
            ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                pipDurationUs = 900_000_000L,
                maxPipDurationUs = 900_000_000L,
                isImage = false
            )
        )
        // Medium PIP (20s vs 60s max) gets 2 thumbnails
        assertEquals(
            2,
            ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                pipDurationUs = 20_000_000L,
                maxPipDurationUs = largestUs,
                isImage = false
            )
        )
        // Small PIP (5s vs 60s max) gets 1 thumbnail
        assertEquals(
            1,
            ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                pipDurationUs = 5_000_000L,
                maxPipDurationUs = largestUs,
                isImage = false
            )
        )
        // Short standalone PIP (8s) gets 2; very short (2.5s) gets 1; IMAGE always gets 1
        assertEquals(
            2,
            ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                pipDurationUs = 8_000_000L,
                maxPipDurationUs = 8_000_000L,
                isImage = false
            )
        )
        assertEquals(
            1,
            ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                pipDurationUs = 2_500_000L,
                maxPipDurationUs = 2_500_000L,
                isImage = false
            )
        )
        assertEquals(
            1,
            ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                pipDurationUs = 60_000_000L,
                maxPipDurationUs = 60_000_000L,
                isImage = true
            )
        )
    }

    @Test
    fun pipPlannedTimestampsAreUniqueAndReuseMainClipTenSecondCache() {
        val sixtySecUs = 60_000_000L
        val mainTimestamps = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
            clipDurationUs = sixtySecUs,
            clipInUs = 0L,
            clipOutUs = sixtySecUs
        ).toSet()

        val pipTimestamps = ThumbnailCapabilityPolicy.planPipThumbnailTimestampsUs(
            pipDurationUs = sixtySecUs,
            maxPipDurationUs = sixtySecUs,
            sourceInUs = 0L,
            naturalDurationUs = sixtySecUs,
            speed = 1f,
            isImage = false
        )
        assertEquals(3, pipTimestamps.size)
        assertEquals(3, pipTimestamps.toSet().size)
        // Every planned PIP timestamp on a >=30s clip aligns cleanly with Main Clip Layer's 10s cache
        for (ts in pipTimestamps) {
            assertTrue("Expected PIP timestamp $ts to reuse Main Clip 10s cache", ts in mainTimestamps)
        }

        // Static image PIP always plans strictly 1 timestamp at 0L
        val imageTs = ThumbnailCapabilityPolicy.planPipThumbnailTimestampsUs(
            pipDurationUs = 15_000_000L,
            maxPipDurationUs = 60_000_000L,
            sourceInUs = 5_000_000L,
            naturalDurationUs = 0L,
            isImage = true
        )
        assertEquals(1, imageTs.size)
        assertEquals(0L, imageTs[0])
    }

    @Test
    fun pipAspectPreservingTileWidthAndSpaceAdaptiveSlotMappingPreventStretching() {
        val rowH = 100f
        // Portrait 9:16, Square 1:1, Landscape 16:9, Ultrawide 21:9 preserve exact proportions
        assertEquals(56.25f, ThumbnailCapabilityPolicy.computeAspectPreservingTileWidthPx(rowH, 1080, 1920), 0.1f)
        assertEquals(100f, ThumbnailCapabilityPolicy.computeAspectPreservingTileWidthPx(rowH, 1000, 1000), 0.1f)
        assertEquals(177.78f, ThumbnailCapabilityPolicy.computeAspectPreservingTileWidthPx(rowH, 1920, 1080), 0.1f)
        assertEquals(233.33f, ThumbnailCapabilityPolicy.computeAspectPreservingTileWidthPx(rowH, 2520, 1080), 0.1f)
        // Degenerate extreme panorama safely clamps to 2.4x rather than exploding tile width
        assertEquals(240f, ThumbnailCapabilityPolicy.computeAspectPreservingTileWidthPx(rowH, 5000, 500), 0.1f)

        // Available space adapts display slots automatically while strictly reusing only 1..3 generated tiles
        val tileW = 177.78f
        assertEquals(1, ThumbnailCapabilityPolicy.computePipDisplaySlotCount(itemWidthPx = 120f, tileWidthPx = tileW))
        assertEquals(2, ThumbnailCapabilityPolicy.computePipDisplaySlotCount(itemWidthPx = 320f, tileWidthPx = tileW))
        assertEquals(6, ThumbnailCapabilityPolicy.computePipDisplaySlotCount(itemWidthPx = 1000f, tileWidthPx = tileW))

        // Narrow space (1 slot) -> [0]
        assertEquals(0, ThumbnailCapabilityPolicy.computePipDisplaySlotGenIndex(0, totalDisplaySlots = 1, generatedCount = 3))
        // Medium space (2 slots from 3 generated) -> [0, 2]
        assertEquals(0, ThumbnailCapabilityPolicy.computePipDisplaySlotGenIndex(0, totalDisplaySlots = 2, generatedCount = 3))
        assertEquals(2, ThumbnailCapabilityPolicy.computePipDisplaySlotGenIndex(1, totalDisplaySlots = 2, generatedCount = 3))
        // Zoomed-in wide space (6 slots from 3 generated) -> [0, 0, 1, 1, 2, 2] with zero extra decodes
        val wideMapping = (0 until 6).map {
            ThumbnailCapabilityPolicy.computePipDisplaySlotGenIndex(it, totalDisplaySlots = 6, generatedCount = 3)
        }
        assertEquals(listOf(0, 0, 1, 1, 2, 2), wideMapping)
    }

    @Test
    fun sourceAnchoredSplitReusesExistingCachedTimestampsForBothHalves() {
        val fullClipOutUs = 60_000_000L
        val fullCount = ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentCount(
            clipInUs = 0L,
            clipOutUs = fullClipOutUs
        )
        assertEquals(6, fullCount)
        val cachedFullClipTimestamps = (0 until fullCount).map { seg ->
            ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentSampleUs(
                segmentIndex = seg,
                clipInUs = 0L,
                clipOutUs = fullClipOutUs
            )
        }.toSet()
        assertEquals(
            setOf(0L, 10_000_000L, 20_000_000L, 30_000_000L, 40_000_000L, 50_000_000L),
            cachedFullClipTimestamps
        )

        // Split at an arbitrary non-10s boundary (13.4s)
        val splitUs = 13_400_000L
        val leftCount = ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentCount(
            clipInUs = 0L,
            clipOutUs = splitUs
        )
        val rightCount = ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentCount(
            clipInUs = splitUs,
            clipOutUs = fullClipOutUs
        )
        assertEquals(2, leftCount)  // buckets 0s, 10s
        assertEquals(5, rightCount) // buckets 10s, 20s, 30s, 40s, 50s

        val leftTimestamps = (0 until leftCount).map { seg ->
            ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentSampleUs(
                segmentIndex = seg,
                clipInUs = 0L,
                clipOutUs = splitUs
            )
        }
        val rightTimestamps = (0 until rightCount).map { seg ->
            ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentSampleUs(
                segmentIndex = seg,
                clipInUs = splitUs,
                clipOutUs = fullClipOutUs
            )
        }

        assertEquals(listOf(0L, 10_000_000L), leftTimestamps)
        assertEquals(listOf(10_000_000L, 20_000_000L, 30_000_000L, 40_000_000L, 50_000_000L), rightTimestamps)
        // 100% cache hit on BOTH halves — zero invalidated keys, zero redundant regenerations
        assertTrue(leftTimestamps.all { it in cachedFullClipTimestamps })
        assertTrue(rightTimestamps.all { it in cachedFullClipTimestamps })

        // Subsequent split of the right half at 27.8s still hits 100% of original cached keys
        val secondSplitUs = 27_800_000L
        val thirdCount = ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentCount(
            clipInUs = secondSplitUs,
            clipOutUs = fullClipOutUs
        )
        val thirdTimestamps = (0 until thirdCount).map { seg ->
            ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentSampleUs(
                segmentIndex = seg,
                clipInUs = secondSplitUs,
                clipOutUs = fullClipOutUs
            )
        }
        assertEquals(listOf(20_000_000L, 30_000_000L, 40_000_000L, 50_000_000L), thirdTimestamps)
        assertTrue(thirdTimestamps.all { it in cachedFullClipTimestamps })
    }

    @Test
    fun sourceAnchoredSlotLookupsHitCachedKeysAcrossZoomLevelsAndSpeed() {
        val cachedKeys = setOf(0L, 10_000_000L, 20_000_000L, 30_000_000L, 40_000_000L, 50_000_000L)
        val rightInUs = 13_400_000L
        val rightOutUs = 60_000_000L

        // Verify zoomed-in, default, and zoomed-out scales all resolve exclusively to canonical 10s keys
        val scalesPxPerUs = listOf(0.000002, 0.00005, 0.00025)
        for (pxPerUs in scalesPxPerUs) {
            for (slot in 0..8) {
                val sampleUs = ThumbnailCapabilityPolicy.computeSourceAnchoredSlotSampleUs(
                    slotIndex = slot,
                    tileWidthPx = 120f,
                    pxPerUs = pxPerUs,
                    clipInUs = rightInUs,
                    clipOutUs = rightOutUs,
                    speedNum = 100,
                    speedDen = 100,
                    isStill = false
                )
                assertTrue("Expected slot sample $sampleUs at pxPerUs=$pxPerUs to hit canonical cache", sampleUs in cachedKeys)
            }
        }

        // Still image and freeze-frame always collapse to 1 canonical key at 0L
        assertEquals(1, ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentCount(rightInUs, rightOutUs, isStill = true))
        assertEquals(0L, ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentSampleUs(0, rightInUs, rightOutUs, isStill = true))
        assertEquals(
            0L,
            ThumbnailCapabilityPolicy.computeSourceAnchoredSlotSampleUs(
                slotIndex = 3,
                tileWidthPx = 120f,
                pxPerUs = 0.0001,
                clipInUs = rightInUs,
                clipOutUs = rightOutUs,
                isStill = true
            )
        )
    }
}
