package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.perf.DeviceHardwareIdentity
import com.flowcut.app.engine.perf.DeviceQuirkRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verification Suite for FlowCut Preview Smoothness Upgrade:
 * 1. Two-stage timeline scrubbing (latest-wins fast keyframe-only coalescing -> exact frame settle).
 * 2. Audio-master late-frame drop (> 40 ms) + SW keyframe catch-up jump (> 350 ms) + cooldown guard.
 * 3. Startup tier-locked preview pacing (LOW 540p/30fps/<=5 blur taps/1 HW PiP vs MID 720p/30-60fps vs HIGH 1080p/60fps).
 * 4. GL_RENDERER-aware GPU tier classification (PowerVR Rogue GE8320/GE8300, Mali-G52 MC1, Mali-T830/T720, Adreno 505/506/610).
 * 5. Offline export full-resolution parity invariance.
 */
class PreviewSmoothnessAndScrubPolicyTest {

    // =========================================================================
    // 1. Two-Stage Timeline Scrubbing & Latest-Wins Coalescing
    // =========================================================================

    @Test
    fun twoStageScrub_coalescesRapidDragEventsLatestWins_andSnapsExactOnSettle() {
        val coalescer = TwoStageScrubCoalescer(minScrubIntervalMs = 33L)

        // Start fast scrub
        coalescer.onScrubStart()
        assertTrue(coalescer.isFastScrubbing)

        // First move dispatches immediately as fast keyframe-only seek
        assertEquals(
            TwoStageScrubCoalescer.Action.DispatchFastKeyframeSeek(1_000L),
            coalescer.onScrubMove(targetMs = 1_000L, nowMs = 100L)
        )

        // Duplicate unchanged position is ignored (0 wasted JNI calls)
        assertEquals(
            TwoStageScrubCoalescer.Action.NoOp,
            coalescer.onScrubMove(targetMs = 1_000L, nowMs = 108L)
        )

        // Rapid mid-drag updates within 33 ms window coalesce latest-wins (never queue stale positions)
        val defer1 = coalescer.onScrubMove(targetMs = 1_250L, nowMs = 110L)
        assertTrue(defer1 is TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek)
        assertEquals(1_250L, (defer1 as TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek).pendingTargetMs)
        assertEquals(23L, defer1.delayMs)

        val defer2 = coalescer.onScrubMove(targetMs = 1_600L, nowMs = 118L)
        assertTrue(defer2 is TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek)
        assertEquals(1_600L, (defer2 as TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek).pendingTargetMs)

        val defer3 = coalescer.onScrubMove(targetMs = 2_400L, nowMs = 125L)
        assertTrue(defer3 is TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek)
        assertEquals(2_400L, (defer3 as TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek).pendingTargetMs)

        // When coalesced timer fires, ONLY the latest position (2_400L) is dispatched — 1_250L & 1_600L were dropped
        assertEquals(
            TwoStageScrubCoalescer.Action.DispatchFastKeyframeSeek(2_400L),
            coalescer.onCoalescedTimerFired(nowMs = 134L)
        )
        assertEquals(null, coalescer.pendingScrubTargetMs)

        // Queue one more move right before finger lift
        val deferBeforeLift = coalescer.onScrubMove(targetMs = 2_780L, nowMs = 142L)
        assertTrue(deferBeforeLift is TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek)

        // Finger release (`onScrubEnd`) switches isFastScrubbing=false and dispatches exact settle seek at 2_780L
        assertEquals(
            TwoStageScrubCoalescer.Action.DispatchExactSettleSeek(2_780L),
            coalescer.onScrubEnd()
        )
        assertFalse(coalescer.isFastScrubbing)
        assertEquals(null, coalescer.pendingScrubTargetMs)

        // Late stale timer firing after settle must be a complete NoOp
        assertEquals(
            TwoStageScrubCoalescer.Action.NoOp,
            coalescer.onCoalescedTimerFired(nowMs = 175L)
        )
    }

    @Test
    fun twoStageScrub_singleTapDirectSeek_alwaysDispatchesExactFrame() {
        val coalescer = TwoStageScrubCoalescer(minScrubIntervalMs = 45L)
        assertFalse(coalescer.isFastScrubbing)

        assertEquals(
            TwoStageScrubCoalescer.Action.DispatchExactSettleSeek(4_321L),
            coalescer.onDirectSeek(4_321L)
        )
        assertFalse(coalescer.isFastScrubbing)
        assertEquals(4_321L, coalescer.lastDispatchedTargetMs)
    }

    // =========================================================================
    // 2. Audio-Master Late-Frame Drop & SW Keyframe Catch-Up Policy
    // =========================================================================

    @Test
    fun lateFrameDropPolicy_enforces40msDropAnd350msSwKeyframeCatchup() {
        assertEquals(40_000L, PreviewSmoothnessPolicy.LATE_DROP_THRESHOLD_US)
        assertEquals(350_000L, PreviewSmoothnessPolicy.SW_KEYFRAME_CATCHUP_THRESHOLD_US)
        assertEquals(500_000L, PreviewSmoothnessPolicy.HW_HARD_SEEK_THRESHOLD_US)

        // Within 40 ms threshold -> RENDER
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.RENDER,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 1_040_000L,
                isSoftwareBackend = false
            )
        )

        // 41 ms behind audio master clock -> DROP_FRAME (both HW and SW)
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.DROP_FRAME,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 1_041_000L,
                isSoftwareBackend = false
            )
        )
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.DROP_FRAME,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 1_200_000L,
                isSoftwareBackend = true
            )
        )

        // > 350 ms behind on SW -> KEYFRAME_CATCHUP_SEEK straight to audio master timestamp
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.KEYFRAME_CATCHUP_SEEK,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 1_360_000L,
                isSoftwareBackend = true,
                msSinceLastHardSeek = 300L
            )
        )

        // Cooldown prevents seek thrashing when catch-up just fired (< 300 ms ago)
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.DROP_FRAME,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 1_360_000L,
                isSoftwareBackend = true,
                msSinceLastHardSeek = 100L
            )
        )

        // HW at 360 ms still drops frame cleanly; > 500 ms triggers HW catch-up seek
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.DROP_FRAME,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 1_360_000L,
                isSoftwareBackend = false
            )
        )
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.KEYFRAME_CATCHUP_SEEK,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 1_550_000L,
                isSoftwareBackend = false
            )
        )

        // Final EOS frame is always rendered instead of dropped
        assertEquals(
            PreviewSmoothnessPolicy.FrameSyncAction.RENDER,
            PreviewSmoothnessPolicy.evaluateActivePlaybackFrame(
                framePtsUs = 1_000_000L,
                masterTargetUs = 2_000_000L,
                isSoftwareBackend = true,
                inputEos = true
            )
        )
    }

    // =========================================================================
    // 3. Startup Tier-Locked Preview Pacing (LOW 30fps vs MID vs HIGH 60fps)
    // =========================================================================

    @Test
    fun startupTierPacing_lowMidHighProfilesAndVsyncCadenceGate() {
        val low = PreviewSmoothnessPolicy.pacingProfileFor(NativePerformanceGovernorPolicy.Tier.LOW)
        assertEquals(540, low.initialPreviewCapPx)
        assertEquals(480, low.minPreviewCapPx)
        assertEquals(30f, low.startupPreviewFps, 0.01f)
        assertEquals(33.333f, low.frameIntervalMs, 0.05f)
        assertTrue("LOW tier blur taps must be <= 5", low.maxBlurTaps <= 5)
        assertEquals(1, low.maxHwPipSlots)
        assertTrue(low.preferSwPipFallback)
        assertEquals(10, low.fboPoolMaxEntries)
        assertEquals(8, low.imageCacheMaxTextures)

        val mid = PreviewSmoothnessPolicy.pacingProfileFor(NativePerformanceGovernorPolicy.Tier.MID)
        assertEquals(720, mid.initialPreviewCapPx)
        assertEquals(60f, mid.startupPreviewFps, 0.01f)
        assertEquals(30f, mid.minAdaptivePreviewFps, 0.01f)
        assertEquals(13, mid.maxBlurTaps)
        assertEquals(2, mid.maxHwPipSlots)

        val high = PreviewSmoothnessPolicy.pacingProfileFor(NativePerformanceGovernorPolicy.Tier.HIGH)
        assertEquals(1080, high.initialPreviewCapPx)
        assertEquals(60f, high.startupPreviewFps, 0.01f)
        assertEquals(60f, high.minAdaptivePreviewFps, 0.01f)
        assertEquals(13, high.maxBlurTaps)
        assertTrue(high.maxHwPipSlots in 3..4)
        assertEquals(18, high.fboPoolMaxEntries)
        assertEquals(16, high.imageCacheMaxTextures)

        // Verify 30 FPS vsync cadence gate on a 60 Hz display (16.667 ms vsyncs): draws every 2nd tick (exact 30 FPS)
        val vsync60HzNs = 16_666_667L
        var lastDrawnNs = 0L
        var drawnCountLow = 0
        for (tick in 1..60) {
            val nowNs = tick * vsync60HzNs
            if (PreviewSmoothnessPolicy.shouldDrawOnVsync(nowNs, lastDrawnNs, targetFps = 30f)) {
                drawnCountLow++
                lastDrawnNs = nowNs
            }
        }
        assertEquals("LOW 30 FPS pacing on 60Hz display must render exactly 30 frames/sec", 30, drawnCountLow)

        // Verify 30 FPS vsync cadence gate on a 120 Hz display (8.333 ms vsyncs): draws every 4th tick (exact 30 FPS)
        val vsync120HzNs = 8_333_333L
        lastDrawnNs = 0L
        var drawnCountLow120 = 0
        for (tick in 1..120) {
            val nowNs = tick * vsync120HzNs
            if (PreviewSmoothnessPolicy.shouldDrawOnVsync(nowNs, lastDrawnNs, targetFps = 30f)) {
                drawnCountLow120++
                lastDrawnNs = nowNs
            }
        }
        assertEquals("LOW 30 FPS pacing on 120Hz display must render exactly 30 frames/sec", 30, drawnCountLow120)

        // Verify HIGH 60 FPS pacing draws on every 60 Hz vsync tick
        lastDrawnNs = 0L
        var drawnCountHigh = 0
        for (tick in 1..60) {
            val nowNs = tick * vsync60HzNs
            if (PreviewSmoothnessPolicy.shouldDrawOnVsync(nowNs, lastDrawnNs, targetFps = 60f)) {
                drawnCountHigh++
                lastDrawnNs = nowNs
            }
        }
        assertEquals("HIGH 60 FPS pacing on 60Hz display must render all 60 frames/sec", 60, drawnCountHigh)
    }

    @Test
    fun startupRamTier_3gbAnd4gbPhonesStartImmediatelyInLowTier() {
        for (ramMb in listOf(2048L, 3072L, 4096L)) {
            val policy = NativePerformanceGovernorPolicy.evaluate(
                NativePerformanceGovernorPolicy.DeviceProfileInput(
                    manufacturer = "Generic",
                    brand = "Generic",
                    hardware = "qcom",
                    boardPlatform = "unknown_soc",
                    socModel = "Unknown",
                    glRenderer = "Unknown GPU",
                    sdkInt = 31,
                    totalRamMb = ramMb,
                    is64Bit = true
                )
            )
            assertEquals("RAM=${ramMb}MB must start in LOW tier immediately", NativePerformanceGovernorPolicy.Tier.LOW, policy.tier)
            assertEquals(540, policy.initialPreviewCapPx)
            assertEquals(30f, policy.targetPreviewFps, 0.01f)
            assertTrue(policy.reducedBlurTaps)
            assertTrue(policy.maxBlurTaps <= 5)
            assertEquals(1, policy.maxHwPipSlots)
        }
    }

    // =========================================================================
    // 4. GL_RENDERER-Aware GPU Tier Classification
    // =========================================================================

    @Test
    fun glRendererClassification_knownEntryLevelGpusImmediatelyReceiveLowTierColdStart() {
        val lowRenderers = listOf(
            "PowerVR Rogue GE8320",
            "PowerVR Rogue GE8300",
            "PowerVR GE8320",
            "Mali-G52 MC1",
            "Mali-G52",
            "Mali-T830",
            "Mali-T720",
            "Mali-G31",
            "Adreno (TM) 505",
            "Adreno (TM) 506",
            "Adreno (TM) 610"
        )

        for (renderer in lowRenderers) {
            assertTrue("Expected $renderer to be classified as low-tier GPU", NativePerformanceGovernorPolicy.isLowTierGpuRenderer(renderer))

            // Even with 8 GB RAM and generic/unknown SoC strings, GL_RENDERER alone forces LOW tier on cold start
            val policy = NativePerformanceGovernorPolicy.evaluate(
                NativePerformanceGovernorPolicy.DeviceProfileInput(
                    manufacturer = "OEM",
                    brand = "OEM",
                    hardware = "generic",
                    boardPlatform = "generic",
                    socModel = "",
                    glRenderer = renderer,
                    sdkInt = 33,
                    totalRamMb = 8192L,
                    is64Bit = true
                )
            )
            assertEquals("$renderer must classify as LOW tier", NativePerformanceGovernorPolicy.Tier.LOW, policy.tier)
            assertEquals("$renderer must receive 540p preview cap", 540, policy.initialPreviewCapPx)
            assertEquals("$renderer must receive 30 FPS pacing", 30f, policy.targetPreviewFps, 0.01f)
            assertTrue("$renderer must use reduced blur taps", policy.reducedBlurTaps)
            assertTrue("$renderer blur taps must be <= 5", policy.maxBlurTaps <= 5)
            assertEquals("$renderer must receive conservative FBO cap", 10, policy.fboPoolMaxEntries)
            assertEquals("$renderer must receive conservative texture cap", 8, policy.imageCacheMaxTextures)
            assertEquals("$renderer must receive 64 MB overlay cache cap", 64, policy.overlayCacheBudgetMb)

            // Also verify Kotlin DeviceQuirkRegistry marks it single-VPU for conservative HW admission
            val quirks = DeviceQuirkRegistry.evaluate(
                DeviceHardwareIdentity(
                    manufacturer = "OEM",
                    glRenderer = renderer,
                    sdk = 33
                )
            )
            assertTrue("$renderer must flag isSingleVpuChipset in DeviceQuirkRegistry", quirks.isSingleVpuChipset)
        }
    }

    @Test
    fun glRendererClassification_midAndHighGpusReceive720pAnd1080p60Fps() {
        val midPolicy = NativePerformanceGovernorPolicy.evaluate(
            NativePerformanceGovernorPolicy.DeviceProfileInput(
                manufacturer = "Xiaomi",
                socModel = "Snapdragon 732G",
                glRenderer = "Adreno (TM) 618",
                sdkInt = 33,
                totalRamMb = 6144L,
                is64Bit = true
            )
        )
        assertFalse(NativePerformanceGovernorPolicy.isLowTierGpuRenderer("Adreno (TM) 618"))
        assertEquals(NativePerformanceGovernorPolicy.Tier.MID, midPolicy.tier)
        assertEquals(720, midPolicy.initialPreviewCapPx)
        assertEquals(60f, midPolicy.targetPreviewFps, 0.01f)
        assertEquals(30f, midPolicy.minAdaptivePreviewFps, 0.01f)
        assertFalse(midPolicy.reducedBlurTaps)

        val highPolicy = NativePerformanceGovernorPolicy.evaluate(
            NativePerformanceGovernorPolicy.DeviceProfileInput(
                manufacturer = "Samsung",
                socModel = "SM8650",
                glRenderer = "Adreno (TM) 750",
                sdkInt = 35,
                totalRamMb = 12288L,
                is64Bit = true
            )
        )
        assertFalse(NativePerformanceGovernorPolicy.isLowTierGpuRenderer("Adreno (TM) 750"))
        assertFalse(NativePerformanceGovernorPolicy.isLowTierGpuRenderer("Immortalis-G720"))
        assertEquals(NativePerformanceGovernorPolicy.Tier.HIGH, highPolicy.tier)
        assertEquals(1080, highPolicy.initialPreviewCapPx)
        assertEquals(60f, highPolicy.targetPreviewFps, 0.01f)
        assertFalse(highPolicy.reducedBlurTaps)
        assertEquals(13, highPolicy.maxBlurTaps)
        assertEquals(3, highPolicy.maxHwPipSlots)
        assertEquals(18, highPolicy.fboPoolMaxEntries)
        assertEquals(16, highPolicy.imageCacheMaxTextures)
    }

    // =========================================================================
    // 5. Offline Export Parity Invariance
    // =========================================================================

    @Test
    fun offlineExport_alwaysIgnoresLowTierPreviewCapAndRendersFullResolution() {
        val lowPolicy = NativePerformanceGovernorPolicy.evaluate(
            NativePerformanceGovernorPolicy.DeviceProfileInput(
                glRenderer = "PowerVR Rogue GE8320",
                totalRamMb = 3072L,
                is64Bit = true
            )
        )
        assertEquals(540, lowPolicy.initialPreviewCapPx)

        // Preview scales 1080x1920 down to 540x960
        val (prevW, prevH) = NativePerformanceGovernorPolicy.resolveRenderDimensions(
            surfaceW = 1080,
            surfaceH = 1920,
            activePreviewCapPx = lowPolicy.initialPreviewCapPx,
            isExport = false
        )
        assertEquals(540, prevW)
        assertEquals(960, prevH)

        // Offline export ALWAYS preserves full 1080x1920 (and 2160x3840) regardless of LOW preview tier
        val (expW, expH) = NativePerformanceGovernorPolicy.resolveRenderDimensions(
            surfaceW = 1080,
            surfaceH = 1920,
            activePreviewCapPx = lowPolicy.initialPreviewCapPx,
            isExport = true
        )
        assertEquals(1080, expW)
        assertEquals(1920, expH)
    }
}
