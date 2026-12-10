package com.flowcut.app.engine.export

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ExportDevicePolicyTest {

    private val lowEndAndroid11 = DeviceProfile(
        sdk = 30,
        totalRamMb = 2800L,
        isLowRam = true,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 2,
        cpuCores = 4,
        is64Bit = false,
        hwHevcEnc1080p = false,
        hw4kEnc = false
    )

    private val midRangeAndroid13 = DeviceProfile(
        sdk = 33,
        totalRamMb = 5500L,
        isLowRam = false,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 4,
        cpuCores = 8,
        is64Bit = true,
        hwHevcEnc1080p = true,
        hw4kEnc = false
    )

    private val highEndAndroid15 = DeviceProfile(
        sdk = 35,
        totalRamMb = 12288L,
        isLowRam = false,
        mediaPerfClass = 34,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 8,
        cpuCores = 8,
        is64Bit = true,
        hwHevcEnc1080p = true,
        hw4kEnc = true
    )

    @Test
    fun resolveEffectiveTier_downgrades32BitAndQuadCoreDevices() {
        assertEquals(Tier.LOW, ExportDevicePolicy.resolveEffectiveTier(lowEndAndroid11))
        assertEquals(Tier.MID, ExportDevicePolicy.resolveEffectiveTier(midRangeAndroid13))
        assertEquals(Tier.HIGH, ExportDevicePolicy.resolveEffectiveTier(highEndAndroid15))

        // 8GB device running 32-bit ABI should never run at full HIGH memory budgets
        val highRam32Bit = highEndAndroid15.copy(is64Bit = false)
        assertEquals(Tier.MID, ExportDevicePolicy.resolveEffectiveTier(highRam32Bit))

        // 6GB quad-core device should step down to LOW
        val midRamQuadCore = midRangeAndroid13.copy(cpuCores = 4)
        assertEquals(Tier.LOW, ExportDevicePolicy.resolveEffectiveTier(midRamQuadCore))
    }

    @Test
    fun buildRuntimePlan_scalesMemoryBudgetsSafelyAcrossTiersAndResolutions() {
        val spec4k60 = OutputSpec(Aspect.R9_16, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val lowSignals = ExportRuntimeSignals(availableRamMb = 360L, isLowMemory = true)

        val lowPlan = ExportDevicePolicy.buildRuntimePlan(
            profile = lowEndAndroid11,
            spec = spec4k60,
            signals = lowSignals,
            isHardwareEncoder = false
        )
        val midPlan = ExportDevicePolicy.buildRuntimePlan(
            profile = midRangeAndroid13,
            spec = spec4k60,
            signals = ExportRuntimeSignals(availableRamMb = 2048L),
            isHardwareEncoder = true
        )
        val highPlan = ExportDevicePolicy.buildRuntimePlan(
            profile = highEndAndroid15,
            spec = spec4k60,
            signals = ExportRuntimeSignals(availableRamMb = 6144L),
            isHardwareEncoder = true
        )

        // Strict ordering: Low-End < Mid-Range < High-End
        assertTrue(lowPlan.overlayTexBudgetMb < midPlan.overlayTexBudgetMb)
        assertTrue(midPlan.overlayTexBudgetMb < highPlan.overlayTexBudgetMb)
        assertTrue(lowPlan.overlayTexBudgetMb in 16..32)
        assertEquals(1.0f, lowPlan.textBakeScale, 0.001f)
        assertEquals(2.0f, highPlan.textBakeScale, 0.001f)
        assertEquals(2, lowPlan.maxAudioOverlayDecoders)
        assertEquals(4, midPlan.maxAudioOverlayDecoders)
        assertEquals(6, highPlan.maxAudioOverlayDecoders)
        assertTrue(lowPlan.pipMaxDim <= 640)
        assertEquals(1440, highPlan.pipMaxDim)
        assertTrue(lowPlan.useLowCpuPriority)
        assertFalse(highPlan.useLowCpuPriority)
        assertTrue(lowPlan.frameGateTimeoutMs > highPlan.frameGateTimeoutMs)
        assertEquals(128_000, lowPlan.audioBitrateBps)
        assertEquals(192_000, highPlan.audioBitrateBps)
    }

    @Test
    fun effectiveBitrateBps_trimsSoftwareAndLowEnd4kBitratesWithinCodecBounds() {
        val spec4k60 = OutputSpec(Aspect.R9_16, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val swChoice = ExportCapabilities.Choice(
            codecName = "c2.android.avc.encoder",
            hardware = false,
            width = 2160,
            height = 3840,
            minBps = 200_000,
            maxBps = 100_000_000
        )
        val hwChoice = swChoice.copy(codecName = "c2.qti.avc.encoder", hardware = true)
        val requested = 70_000_000

        val lowSwBps = ExportDevicePolicy.effectiveBitrateBps(lowEndAndroid11, spec4k60, swChoice, requested)
        val midSwBps = ExportDevicePolicy.effectiveBitrateBps(midRangeAndroid13, spec4k60, swChoice, requested)
        val highSwBps = ExportDevicePolicy.effectiveBitrateBps(highEndAndroid15, spec4k60, swChoice, requested)
        val highHwBps = ExportDevicePolicy.effectiveBitrateBps(highEndAndroid15, spec4k60, hwChoice, requested)

        assertTrue(lowSwBps < midSwBps)
        assertTrue(midSwBps < highSwBps)
        assertEquals(45_000_000, highSwBps)
        assertEquals(70_000_000, highHwBps)
    }

    @Test
    fun evaluatePacing_handlesThermalHeadroomBatteryAndLowRamProgressively() {
        val cool = ExportDevicePolicy.evaluatePacing(
            profile = highEndAndroid15,
            signals = ExportRuntimeSignals(availableRamMb = 4096L, thermalLevel = ExportThermalLevel.NORMAL, thermalHeadroom = 0.4f),
            isHardwareEncoder = true,
            isHighRes = true
        )
        assertEquals(0L, cool.delayMs)
        assertFalse(cool.shouldTrimCaches)
        assertFalse(cool.shouldFlushGpu)

        val moderate = ExportDevicePolicy.evaluatePacing(
            profile = midRangeAndroid13,
            signals = ExportRuntimeSignals(thermalLevel = ExportThermalLevel.MODERATE),
            isHardwareEncoder = true,
            isHighRes = false
        )
        val severe = ExportDevicePolicy.evaluatePacing(
            profile = midRangeAndroid13,
            signals = ExportRuntimeSignals(thermalLevel = ExportThermalLevel.SEVERE),
            isHardwareEncoder = true,
            isHighRes = false
        )
        val criticalSw = ExportDevicePolicy.evaluatePacing(
            profile = midRangeAndroid13,
            signals = ExportRuntimeSignals(thermalLevel = ExportThermalLevel.NORMAL, thermalHeadroom = 0.96f),
            isHardwareEncoder = false,
            isHighRes = true
        )

        assertTrue(moderate.delayMs > 0L)
        assertTrue(severe.delayMs > moderate.delayMs)
        assertTrue(severe.shouldTrimCaches)
        assertTrue(criticalSw.delayMs > severe.delayMs)
        assertTrue(criticalSw.shouldTrimCaches)
        assertTrue(criticalSw.shouldFlushGpu)

        // Low battery discharging triggers mild throttling; charging disables battery throttling
        val lowBatDischarging = ExportDevicePolicy.evaluatePacing(
            profile = midRangeAndroid13,
            signals = ExportRuntimeSignals(batteryPercent = 12, isCharging = false),
            isHardwareEncoder = true
        )
        val lowBatCharging = ExportDevicePolicy.evaluatePacing(
            profile = midRangeAndroid13,
            signals = ExportRuntimeSignals(batteryPercent = 12, isCharging = true),
            isHardwareEncoder = true
        )
        assertTrue(lowBatDischarging.delayMs > 0L)
        assertEquals(0L, lowBatCharging.delayMs)
    }

    @Test
    fun rankCandidates_prefersCanonicalCodec2WithinSameTier() {
        val legacyOmx = ExportCapabilities.Choice(
            codecName = "OMX.qcom.video.encoder.avc",
            hardware = true,
            width = 1080,
            height = 1920,
            minBps = 200_000,
            maxBps = 60_000_000,
            isCanonicalCodec2 = false
        )
        val canonicalC2 = legacyOmx.copy(
            codecName = "c2.qti.avc.encoder",
            isCanonicalCodec2 = true
        )
        val ranked = ExportCapabilities.rankCandidates(
            candidates = listOf(
                ExportCapabilities.EncoderCandidateInfo(legacyOmx, sizeSupported = true, sizeAndRateSupported = true),
                ExportCapabilities.EncoderCandidateInfo(canonicalC2, sizeSupported = true, sizeAndRateSupported = true)
            ),
            allowSoftware = true
        )
        assertEquals(listOf("c2.qti.avc.encoder", "OMX.qcom.video.encoder.avc"), ranked.map { it.codecName })
    }

    @Test
    fun classifyFailureAction_distinguishesAbortLowMemorySameSpecAndRetryableErrors() {
        val req = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val failedVerification = ExportVerifier.verifyMetrics(
            requestedSpec = req,
            expectedWidth = 3840,
            expectedHeight = 2160,
            actualWidth = 2560,
            actualHeight = 1440,
            actualFps = 30.0,
            videoSampleCount = 180,
            fileSizeBytes = 200_000L
        )
        assertEquals(
            FailureRecoveryAction.ABORT_IMMEDIATELY,
            ExportDevicePolicy.classifyFailureAction(ExportVerificationException(failedVerification))
        )
        assertEquals(
            FailureRecoveryAction.RETRY_LOW_MEMORY_SAME_SPEC,
            ExportDevicePolicy.classifyFailureAction(OutOfMemoryError("Failed to allocate 32MB"))
        )
        assertEquals(
            FailureRecoveryAction.RETRY_LOW_MEMORY_SAME_SPEC,
            ExportDevicePolicy.classifyFailureAction(RuntimeException("Wrapper", OutOfMemoryError()))
        )
        assertEquals(
            FailureRecoveryAction.ABORT_IMMEDIATELY,
            ExportDevicePolicy.classifyFailureAction(IOException("write failed: ENOSPC (No space left on device)"))
        )
        assertEquals(
            FailureRecoveryAction.ABORT_IMMEDIATELY,
            ExportDevicePolicy.classifyFailureAction(IllegalStateException("Failed to create MediaStore entry"))
        )
        assertEquals(
            FailureRecoveryAction.ABORT_IMMEDIATELY,
            ExportDevicePolicy.classifyFailureAction(IllegalStateException("Export cancelled by user"))
        )
        assertEquals(
            FailureRecoveryAction.TRY_NEXT_CANDIDATE,
            ExportDevicePolicy.classifyFailureAction(IllegalStateException("MediaCodec configure failed"))
        )
    }

    @Test
    fun buildRuntimePlan_lowMemoryModeTightensCachesWithoutReducingResolution() {
        val spec4k60 = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val normalSw = ExportDevicePolicy.buildRuntimePlan(
            profile = midRangeAndroid13,
            spec = spec4k60,
            isHardwareEncoder = false,
            lowMemoryMode = false
        )
        val lowMemSw = ExportDevicePolicy.buildRuntimePlan(
            profile = midRangeAndroid13,
            spec = spec4k60,
            isHardwareEncoder = false,
            lowMemoryMode = true
        )

        assertTrue(lowMemSw.isMemoryConstrained)
        assertEquals(12, lowMemSw.overlayTexBudgetMb)
        assertEquals(1.0f, lowMemSw.textBakeScale, 0.001f)
        assertEquals(480, lowMemSw.pipMaxDim)
        assertEquals(1, lowMemSw.maxAudioOverlayDecoders)
        assertEquals(12, lowMemSw.periodicTrimIntervalFrames)
        assertTrue(lowMemSw.overlayTexBudgetMb < normalSw.overlayTexBudgetMb)
        assertTrue(lowMemSw.maxPendingMuxerBytes < normalSw.maxPendingMuxerBytes)
        assertTrue(lowMemSw.frameGateTimeoutMs >= 10_000L)
    }

    @Test
    fun mapAndroidThermalStatus_mapsApi29ConstantsAccurately() {
        assertEquals(ExportThermalLevel.NORMAL, ExportDevicePolicy.mapAndroidThermalStatus(0))
        assertEquals(ExportThermalLevel.NORMAL, ExportDevicePolicy.mapAndroidThermalStatus(1))
        assertEquals(ExportThermalLevel.MODERATE, ExportDevicePolicy.mapAndroidThermalStatus(2))
        assertEquals(ExportThermalLevel.SEVERE, ExportDevicePolicy.mapAndroidThermalStatus(3))
        assertEquals(ExportThermalLevel.CRITICAL, ExportDevicePolicy.mapAndroidThermalStatus(4))
        assertEquals(ExportThermalLevel.CRITICAL, ExportDevicePolicy.mapAndroidThermalStatus(6))
    }

    @Test
    fun midExportLivePacing_preservesRetryFloorAndEscalatesDynamicallyOnHeatOrLowRam() {
        // Cool Pass 0 keeps 0ms delay; Pass 1 baseline delay (10ms) stays >= 10ms even when cool.
        val coolDecision = ExportDevicePolicy.evaluatePacing(
            profile = midRangeAndroid13,
            signals = ExportRuntimeSignals(availableRamMb = 2048L, thermalLevel = ExportThermalLevel.NORMAL),
            isHardwareEncoder = true
        )
        assertEquals(0, com.flowcut.app.engine.nativeengine.NativeExportPolicy.resolveLivePaceDelayMs(0, coolDecision))
        assertEquals(10, com.flowcut.app.engine.nativeengine.NativeExportPolicy.resolveLivePaceDelayMs(10, coolDecision))

        // Mid-export thermal escalation to SEVERE + critical RAM escalates live delay above baseline and requests cache/GPU trim.
        val severeLowRamDecision = ExportDevicePolicy.evaluatePacing(
            profile = midRangeAndroid13,
            signals = ExportRuntimeSignals(availableRamMb = 300L, isLowMemory = true, thermalLevel = ExportThermalLevel.SEVERE),
            isHardwareEncoder = true,
            isHighRes = true
        )
        assertEquals(22, com.flowcut.app.engine.nativeengine.NativeExportPolicy.resolveLivePaceDelayMs(10, severeLowRamDecision))
        assertTrue(severeLowRamDecision.shouldTrimCaches)
        assertTrue(severeLowRamDecision.shouldFlushGpu)
    }
}
