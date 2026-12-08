package com.flowcut.app.engine

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.GpuTier
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.PreviewAdaptivePolicy
import com.flowcut.app.engine.perf.QualityGovernor
import com.flowcut.app.engine.perf.Tier
import com.flowcut.app.engine.perf.TierPolicy
import com.flowcut.app.engine.perf.UiPerfMonitor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Cross-device adaptive preview verification matrix covering Android 11–16 real hardware profiles:
 * - Moto E40 (Android 11 / API 30, Unisoc T700, Mali-G52 3EE MC2, 4GB RAM, 90Hz)
 * - Redmi 9 Prime (Android 12 / API 31, MediaTek Helio G80, Mali-G52 MC2, 4GB RAM, 60Hz)
 * - Xiaomi Note 11T 5G (Android 13 / API 33, Dimensity 810, Mali-G57 MC2, 6–8GB RAM, 90Hz)
 * - OPPO K14x 5G (Android 16 / API 36, 5G mid-range SoC, 6–8GB RAM, 120Hz)
 * - Flagship High-End (Android 15/16, 12GB RAM, 4K60 VPU, 120Hz)
 */
class CrossDeviceAdaptivePreviewTest {

    private val motoE40Android11 = DeviceProfile(
        sdk = 30,
        totalRamMb = 3680L,
        isLowRam = false,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 16, // Unisoc HAL inflates maxSupportedInstances
        cpuCores = 8,
        gpuTier = GpuTier.LOW,
        hwAvcDecMaxPps = 62_208_000L, // 1080p30 real PerformancePoint
        hwAvcDec4k = false,
        hw4kEnc = false,
        displayRefreshHz = 90f
    )

    private val redmi9PrimeAndroid12 = DeviceProfile(
        sdk = 31,
        totalRamMb = 3720L,
        isLowRam = false,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = true, // MTK Helio G80 reports 1080p60 enc & 16 dec instances
        hwAvcDecInstances = 16,
        cpuCores = 8,
        gpuTier = GpuTier.MID,
        hwAvcDecMaxPps = 124_416_000L, // 1080p60 single-core VPU ceiling
        hwAvcDec4k = false,
        hw4kEnc = false,
        displayRefreshHz = 60f
    )

    private val xiaomiNote11t5gAndroid13 = DeviceProfile(
        sdk = 33,
        totalRamMb = 5820L, // 6GB SKU
        isLowRam = false,
        mediaPerfClass = 31,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 16,
        cpuCores = 8,
        gpuTier = GpuTier.HIGH,
        hasVulkan11 = true,
        glEsVersionMajor = 3,
        glEsVersionMinor = 2,
        hwAvcDecMaxPps = 248_832_000L, // 4K30 / 1080p120 VPU
        hwAvcDec4k = true,
        hw4kEnc = false,
        displayRefreshHz = 90f
    )

    private val oppoK14x5gAndroid16 = DeviceProfile(
        sdk = 36,
        totalRamMb = 7680L, // 8GB SKU
        isLowRam = false,
        mediaPerfClass = 34,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 16,
        cpuCores = 8,
        gpuTier = GpuTier.HIGH,
        hasVulkan11 = true,
        glEsVersionMajor = 3,
        glEsVersionMinor = 2,
        hwAvcDecMaxPps = 248_832_000L,
        hwAvcDec4k = true,
        hw4kEnc = true,
        displayRefreshHz = 120f
    )

    private val flagshipAndroid16 = DeviceProfile(
        sdk = 36,
        totalRamMb = 12288L,
        isLowRam = false,
        mediaPerfClass = 35,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 32,
        cpuCores = 8,
        gpuTier = GpuTier.FLAGSHIP,
        hasVulkan11 = true,
        glEsVersionMajor = 3,
        glEsVersionMinor = 2,
        hwAvcDecMaxPps = 497_664_000L, // 4K60 VPU
        hwAvcDec4k = true,
        hw4kEnc = true,
        displayRefreshHz = 120f
    )

    @Before
    fun setUp() {
        UiPerfMonitor.reset()
    }

    @After
    fun tearDown() {
        UiPerfMonitor.reset()
    }

    @Test
    fun singleVpuConstrainedDetection_distinguishesHelioG80AndUnisocFromDimensityAnd5G() {
        assertTrue(motoE40Android11.isSingleVpuConstrained())
        assertTrue(redmi9PrimeAndroid12.isSingleVpuConstrained())
        assertFalse(xiaomiNote11t5gAndroid13.isSingleVpuConstrained())
        assertFalse(oppoK14x5gAndroid16.isSingleVpuConstrained())
        assertFalse(flagshipAndroid16.isSingleVpuConstrained())

        assertEquals(Tier.LOW, TierPolicy.tier(motoE40Android11))
        assertEquals(Tier.LOW, TierPolicy.tier(redmi9PrimeAndroid12))
        assertEquals(Tier.MID, TierPolicy.tier(xiaomiNote11t5gAndroid13))
        assertEquals(Tier.HIGH, TierPolicy.tier(oppoK14x5gAndroid16))
        assertEquals(Tier.HIGH, TierPolicy.tier(flagshipAndroid16))
    }

    @Test
    fun redmi9PrimeSingleVpu_blocksRaw1080pHwPipStarvationButAdmitsLightweightProxy() {
        val tier = TierPolicy.tier(redmi9PrimeAndroid12)
        val budget = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = redmi9PrimeAndroid12,
            tier = tier,
            activePipCount = 2
        )
        val vpuBudget = PreviewAdaptivePolicy.computeEffectivePipVpuBudgetPps(redmi9PrimeAndroid12, tier)

        // Single-VPU Helio G80 allows at most 1 HW PIP slot and keeps VPU headroom bounded (~39M pps).
        assertEquals(1, budget.maxHardwareStreamDecoders)
        assertTrue("Expected constrained VPU budget <= 45M pps, got $vpuBudget", vpuBudget <= 45_000_000L)

        // Raw 1080p30 PIP (~62M pps) must NOT starve Helio G80's shared VPU alongside Main Clip.
        val raw1080pAdmitted = PipDecodePolicy.canAdmitHardwarePipDecoder(
            activeHwPipCount = 0,
            maxHardwareStreamDecoders = budget.maxHardwareStreamDecoders,
            activeHwPixelsPerSec = 0L,
            candidateWidth = 1920,
            candidateHeight = 1080,
            candidateFps = 30,
            isUsingProxy = false,
            tier = tier,
            vpuBudgetPpsOverride = vpuBudget
        )
        assertFalse("Raw 1080p PIP should not over-subscribe Helio G80 single-core VPU", raw1080pAdmitted)

        // Lightweight 640x360 proxy (~6.9M pps) fits cleanly into the remaining VPU headroom!
        val proxyAdmitted = PipDecodePolicy.canAdmitHardwarePipDecoder(
            activeHwPipCount = 0,
            maxHardwareStreamDecoders = budget.maxHardwareStreamDecoders,
            activeHwPixelsPerSec = 0L,
            candidateWidth = 640,
            candidateHeight = 360,
            candidateFps = 30,
            isUsingProxy = true,
            tier = tier,
            vpuBudgetPpsOverride = vpuBudget
        )
        assertTrue("Proxy PIP must be hardware-accelerated on Redmi 9 Prime", proxyAdmitted)

        // Preview surface adapts to 540p when PIPs are active (reducing Mali-G52 fill-rate by ~44%).
        assertEquals(
            540,
            PreviewAdaptivePolicy.resolvePreviewSurfaceShortSidePx(
                device = redmi9PrimeAndroid12,
                tier = tier,
                hasVideoPips = true
            )
        )
    }

    @Test
    fun xiaomiNote11t5gAndFlagship_keepFullPerformanceWithoutArtificialRestrictions() {
        // Xiaomi Note 11T 5G (Android 13, 90Hz): zero artificial playback pacing or codec restriction
        val notePacing = PreviewAdaptivePolicy.resolvePlaybackFramePacing(
            displayRefreshHz = xiaomiNote11t5gAndroid13.displayRefreshHz,
            sdk = xiaomiNote11t5gAndroid13.sdk
        )
        assertEquals(0L, notePacing.minPlaybackRenderIntervalNs)
        assertEquals(0f, notePacing.preferredSurfaceFrameRateHz, 0.001f)

        val noteHints = PreviewAdaptivePolicy.resolveMainCodecConfigHints(xiaomiNote11t5gAndroid13, clipFps = 30)
        assertEquals(Short.MAX_VALUE.toInt(), noteHints.operatingRate)
        assertTrue(noteHints.useLowLatency)

        val noteVpu = PreviewAdaptivePolicy.computeEffectivePipVpuBudgetPps(xiaomiNote11t5gAndroid13)
        assertTrue(
            "Xiaomi Note 11T 5G should admit raw 1080p30 HW PIP",
            PipDecodePolicy.canAdmitHardwarePipDecoder(
                activeHwPipCount = 0,
                maxHardwareStreamDecoders = 2,
                activeHwPixelsPerSec = 0L,
                candidateWidth = 1920,
                candidateHeight = 1080,
                candidateFps = 30,
                isUsingProxy = false,
                tier = Tier.MID,
                vpuBudgetPpsOverride = noteVpu
            )
        )
        assertEquals(
            720,
            PreviewAdaptivePolicy.resolvePreviewSurfaceShortSidePx(
                device = xiaomiNote11t5gAndroid13,
                hasVideoPips = true
            )
        )

        // Flagship Android 16: full 4 HW PIP slots + 720p preview + 4K60 VPU headroom
        val flagshipBudget = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = flagshipAndroid16,
            activePipCount = 4
        )
        assertEquals(4, flagshipBudget.maxActiveStreamDecoders)
        assertEquals(4, flagshipBudget.maxHardwareStreamDecoders)
        assertEquals(
            720,
            PreviewAdaptivePolicy.resolvePreviewSurfaceShortSidePx(
                device = flagshipAndroid16,
                hasVideoPips = true
            )
        )
    }

    @Test
    fun oppoK14x5gAndroid16_locks120HzTo60HzCadenceAndPreventsFalseJankDowngrade() {
        // 1. Display pacing locks 120Hz playback onto exact 2:1 60Hz cadence & votes 60Hz ARR surface rate
        val pacing = PreviewAdaptivePolicy.resolvePlaybackFramePacing(
            displayRefreshHz = oppoK14x5gAndroid16.displayRefreshHz,
            sdk = oppoK14x5gAndroid16.sdk
        )
        assertEquals(PreviewAdaptivePolicy.HIGH_REFRESH_60HZ_PACE_NS, pacing.minPlaybackRenderIntervalNs)
        assertEquals(60f, pacing.preferredSurfaceFrameRateHz, 0.001f)
        assertEquals(
            PreviewAdaptivePolicy.HIGH_REFRESH_60HZ_PACE_NS,
            PreviewAdaptivePolicy.resolvePlaybackRenderIntervalNs(120f)
        )

        // 2. Android 16 Codec2 hints use bounded operating rate (60..120) and pipelined output (no low-latency stalls)
        val codecHints = PreviewAdaptivePolicy.resolveMainCodecConfigHints(oppoK14x5gAndroid16, clipFps = 60)
        assertEquals(120, codecHints.operatingRate)
        assertFalse(codecHints.useLowLatency)

        // 3. Smooth 10ms-14ms Compose frames flagged as isJank=true by 120Hz JankStats must NOT trigger QualityGovernor!
        repeat(60) { i ->
            UiPerfMonitor.recordFrame(
                frameDurationUiNanos = 11_500_000L, // 11.5ms (> 8.33ms 120Hz, well inside 16.67ms 60Hz)
                isJank = true,
                nowNs = (i + 1) * 8_333_333L
            )
        }
        val jankPct = UiPerfMonitor.sampleWindowJankPct()
        assertEquals(0f, jankPct, 0.001f)

        val governor = QualityGovernor()
        val level = governor.update(
            nowMs = 5_000L,
            moderate = false,
            severe = false,
            headroom = Float.NaN,
            lateFramePct = jankPct,
            memLow = false
        )
        assertEquals("120Hz smooth frames must NOT downgrade OPPO K14x 5G from FULL", Level.FULL, level)

        // Genuine >18.5ms jank IS still caught properly.
        repeat(10) { i ->
            UiPerfMonitor.recordFrame(24_000_000L, isJank = true, nowNs = (i + 1) * 16_666_666L)
        }
        assertTrue(UiPerfMonitor.sampleWindowJankPct() > 90f)
    }

    @Test
    fun allDevicesSupportUpToFourActivePipsWithoutEvictionAndAllowBoundedStreamRecovery() {
        val allDevices = listOf(
            motoE40Android11,
            redmi9PrimeAndroid12,
            xiaomiNote11t5gAndroid13,
            oppoK14x5gAndroid16,
            flagshipAndroid16
        )
        for (device in allDevices) {
            for (pipCount in 1..4) {
                val budget = PipDecodePolicy.resolveActiveMultiLayerBudget(
                    device = device,
                    activePipCount = pipCount,
                    governorLevel = Level.FULL
                )
                assertTrue(
                    "Device sdk=${device.sdk} must keep all $pipCount active PIPs alive (got ${budget.maxActiveStreamDecoders})",
                    budget.maxActiveStreamDecoders >= pipCount
                )
                assertTrue(budget.previewMaxDim >= 320)
                assertTrue(budget.targetStreamFps >= 12)
            }
        }

        // Moto E40 Android 11 transient stream failure recovery:
        assertFalse(
            PreviewAdaptivePolicy.shouldAllowStreamRecoveryRetry(
                failedAtMs = 10_000L,
                nowMs = 11_000L,
                retryCount = 0
            )
        )
        assertTrue(
            PreviewAdaptivePolicy.shouldAllowStreamRecoveryRetry(
                failedAtMs = 10_000L,
                nowMs = 12_600L,
                retryCount = 0
            )
        )
        assertTrue(
            PreviewAdaptivePolicy.shouldAllowStreamRecoveryRetry(
                failedAtMs = 10_000L,
                nowMs = 12_600L,
                retryCount = 1
            )
        )
        assertFalse(
            PreviewAdaptivePolicy.shouldAllowStreamRecoveryRetry(
                failedAtMs = 10_000L,
                nowMs = 20_000L,
                retryCount = PreviewAdaptivePolicy.MAX_STREAM_RECOVERY_RETRIES
            )
        )
    }

    @Test
    fun governorPipFpsScaling_preservesHighAndMidHeadroomWithoutOverThrottling() {
        assertEquals(30, PreviewAdaptivePolicy.resolveGovernorPipUpdateFps(Tier.HIGH, 30, Level.REDUCED))
        assertEquals(24, PreviewAdaptivePolicy.resolveGovernorPipUpdateFps(Tier.MID, 30, Level.REDUCED))
        assertEquals(15, PreviewAdaptivePolicy.resolveGovernorPipUpdateFps(Tier.LOW, 15, Level.REDUCED))
        assertEquals(20, PreviewAdaptivePolicy.resolveGovernorPipUpdateFps(Tier.HIGH, 30, Level.MINIMAL))
        assertEquals(15, PreviewAdaptivePolicy.resolveGovernorPipUpdateFps(Tier.MID, 30, Level.MINIMAL))
        assertEquals(12, PreviewAdaptivePolicy.resolveGovernorPipUpdateFps(Tier.LOW, 15, Level.MINIMAL))
    }
}
