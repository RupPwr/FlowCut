package com.flowcut.app.engine.perf

import com.flowcut.app.engine.FrameSource
import com.flowcut.app.engine.LoadScalingPolicy
import com.flowcut.app.engine.OverlayTextureCache
import com.flowcut.app.engine.PipDecodePolicy
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.ExportCapabilityResolver
import com.flowcut.app.engine.export.ExportDevicePolicy
import com.flowcut.app.ui.media.ThumbnailCapabilityPolicy
import com.flowcut.app.ui.media.ThumbnailService
import com.flowcut.app.ui.media.ThumbnailTier
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeviceCapabilityMatrixTest {

    private val ultraLowProfile = DeviceProfile(
        sdk = 30,
        totalRamMb = 2048L,
        isLowRam = true,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 2,
        cpuCores = 4,
        is64Bit = false,
        gpuTier = GpuTier.LOW
    )

    private val helioG80Profile = DeviceProfile(
        sdk = 31,
        totalRamMb = 3720L,
        isLowRam = false,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 16,
        cpuCores = 8,
        is64Bit = true,
        hw1440pEnc = true, // Even if HAL claims 1440p, single-VPU + quirk caps at 1080p
        hw4kEnc = false,
        gpuTier = GpuTier.MID,
        hwAvcDecMaxPps = 124_416_000L,
        manufacturer = "Xiaomi",
        hardware = "mt6769t",
        socModel = "MT6769V/CT",
        glRenderer = "Mali-G52 MC2"
    )

    private val mid1080pOnlyProfile = DeviceProfile(
        sdk = 33,
        totalRamMb = 5500L,
        isLowRam = false,
        mediaPerfClass = 31,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 6,
        cpuCores = 8,
        is64Bit = true,
        hw1440pEnc = false,
        hw4kEnc = false,
        gpuTier = GpuTier.MID
    )

    private val mid1440pCapableProfile = mid1080pOnlyProfile.copy(
        hw1440pEnc = true,
        hw4kEnc = true // Even with 4K HW block, MID tier caps safely at 1440p
    )

    private val high1440pOnlyProfile = DeviceProfile(
        sdk = 34,
        totalRamMb = 8192L,
        isLowRam = false,
        mediaPerfClass = 33,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 8,
        cpuCores = 8,
        is64Bit = true,
        hw1440pEnc = true,
        hw4kEnc = false,
        gpuTier = GpuTier.HIGH
    )

    private val flagship4kProfile = DeviceProfile(
        sdk = 35,
        totalRamMb = 12288L,
        isLowRam = false,
        mediaPerfClass = 35,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 16,
        cpuCores = 8,
        is64Bit = true,
        hwHevcEnc1080p = true,
        hw1440pEnc = true,
        hw4kEnc = true,
        gpuTier = GpuTier.FLAGSHIP,
        hasVulkan11 = true,
        glEsVersionMajor = 3,
        glEsVersionMinor = 2,
        hwAvcDecMaxPps = 497_664_000L,
        hwAvcDec4k = true,
        manufacturer = "Samsung",
        hardware = "qcom",
        board = "pineapple",
        socModel = "SM8650",
        glRenderer = "Adreno (TM) 750"
    )

    @Before
    fun setUp() {
        DeviceCapabilityStore.resetToDefault()
    }

    @After
    fun tearDown() {
        DeviceCapabilityStore.resetToDefault()
    }

    @Test
    fun tierConsolidation_allPoliciesAgreeWithSingleMatrixAcrossAllFiveTiers() {
        val cases = listOf(
            ultraLowProfile to Triple(DeviceTier.ULTRA_LOW, Tier.LOW, ThumbnailTier.ULTRA_LOW),
            helioG80Profile to Triple(DeviceTier.LOW, Tier.LOW, ThumbnailTier.LOW),
            mid1440pCapableProfile to Triple(DeviceTier.MID, Tier.MID, ThumbnailTier.MID),
            high1440pOnlyProfile to Triple(DeviceTier.FLAGSHIP, Tier.HIGH, ThumbnailTier.FLAGSHIP),
            high1440pOnlyProfile.copy(totalRamMb = 6400L, mediaPerfClass = 31) to Triple(DeviceTier.HIGH, Tier.HIGH, ThumbnailTier.HIGH),
            flagship4kProfile to Triple(DeviceTier.FLAGSHIP, Tier.HIGH, ThumbnailTier.FLAGSHIP)
        )

        for ((profile, expected) in cases) {
            val (expectedDeviceTier, expectedTier, expectedThumbTier) = expected
            val matrix = DeviceCapabilityMatrix.resolve(profile)

            assertEquals(expectedDeviceTier, matrix.deviceTier)
            assertEquals(expectedTier, matrix.tier)
            assertEquals(expectedTier, TierPolicy.tier(profile))
            assertEquals(expectedTier, ExportDevicePolicy.resolveEffectiveTier(profile))
            assertEquals(expectedThumbTier, ThumbnailCapabilityPolicy.classifyTier(profile))
            assertEquals(expectedThumbTier, ThumbnailCapabilityPolicy.classifyTier(matrix))

            val loadFromMatrix = LoadScalingPolicy.resolve(matrix, Level.FULL, activeVisualCount = 30, activePipCount = 3)
            val loadFromLegacy = LoadScalingPolicy.resolve(matrix.tier, Level.FULL, 30, 3, profile.cpuCores)
            assertEquals(loadFromLegacy, loadFromMatrix)
        }
    }

    @Test
    fun exportResolutionResolution_unlocks4kOnlyOnVerifiedHighFlagshipWithoutQuirkCaps() {
        // ULTRA_LOW and LOW/single-VPU -> 1080p cap
        val ultraLowMatrix = DeviceCapabilityMatrix.resolve(ultraLowProfile)
        assertEquals(1080, ultraLowMatrix.maxSafeExportResolution)
        assertEquals(listOf(480, 720, 1080), ultraLowMatrix.supportedExportResolutions)
        assertFalse(ultraLowMatrix.supports1440pExport)
        assertFalse(ultraLowMatrix.supports4kExport)

        val helioMatrix = DeviceCapabilityMatrix.resolve(helioG80Profile)
        assertTrue(helioMatrix.isSingleVpu)
        assertEquals(1080, helioMatrix.maxSafeExportResolution)
        assertEquals(listOf(480, 720, 1080), helioMatrix.supportedExportResolutions)

        // MID without 1440p HW encoder -> 1080p; MID with 1440p HW encoder -> 1440p (never 4K)
        val mid1080Matrix = DeviceCapabilityMatrix.resolve(mid1080pOnlyProfile)
        assertEquals(1080, mid1080Matrix.maxSafeExportResolution)

        val mid1440Matrix = DeviceCapabilityMatrix.resolve(mid1440pCapableProfile)
        assertEquals(1440, mid1440Matrix.maxSafeExportResolution)
        assertTrue(mid1440Matrix.supports1440pExport)
        assertFalse(mid1440Matrix.supports4kExport)

        // HIGH/FLAGSHIP without verified 4K HW encoder -> 1440p
        val high1440Matrix = DeviceCapabilityMatrix.resolve(high1440pOnlyProfile)
        assertEquals(1440, high1440Matrix.maxSafeExportResolution)
        assertFalse(high1440Matrix.supports4kExport)

        // FLAGSHIP with verified 4K HW encoder and no quirk cap -> 2160p (4K)
        val flagshipMatrix = DeviceCapabilityMatrix.resolve(flagship4kProfile)
        assertEquals(2160, flagshipMatrix.maxSafeExportResolution)
        assertEquals(listOf(480, 720, 1080, 1440, 2160), flagshipMatrix.supportedExportResolutions)
        assertTrue(flagshipMatrix.supports4kExport)

        // Explicit DeviceQuirks.maxSafeExportHeight overrides even a flagship profile
        val quirkCappedFlagship = DeviceCapabilityMatrix.resolve(
            flagship4kProfile,
            DeviceQuirks(maxSafeExportHeight = 1440)
        )
        assertEquals(1440, quirkCappedFlagship.maxSafeExportResolution)
        assertFalse(quirkCappedFlagship.supports4kExport)
    }

    @Test
    fun exportCapabilityResolver_buildReportDowngrades4kWhenCandidateListHasNoHardware4k() {
        val hw1080Cand = listOf(
            ExportCapabilities.EncoderCandidateInfo(
                choice = ExportCapabilities.Choice("c2.qti.avc", hardware = true, width = 1080, height = 1920, minBps = 200_000, maxBps = 80_000_000),
                sizeSupported = true,
                sizeAndRateSupported = true
            )
        )
        val sw4kCand = listOf(
            ExportCapabilities.EncoderCandidateInfo(
                choice = ExportCapabilities.Choice("c2.android.avc", hardware = false, width = 2160, height = 3840, minBps = 200_000, maxBps = 45_000_000),
                sizeSupported = true,
                sizeAndRateSupported = false
            )
        )
        val matrix = DeviceCapabilityMatrix.resolve(flagship4kProfile)

        // Case A: Verified HW 4K candidate -> report keeps 2160p
        val fullHwCandidates = buildMap {
            for (r in matrix.supportedExportResolutions) {
                for (f in ExportCapabilityResolver.STANDARD_FPS) {
                    put(r to f, hw1080Cand to emptyList<ExportCapabilities.EncoderCandidateInfo>())
                }
            }
        }
        val hw4kReport = ExportCapabilityResolver.buildReport(matrix, fullHwCandidates)
        assertEquals(2160, hw4kReport.maxSafeExportResolution)
        assertTrue(hw4kReport.lookup(2160, 30)?.isHardware == true)

        // Case B: Only SW candidate at 2160p -> report caps safely at 1440p
        val noHw4kCandidates = fullHwCandidates.toMutableMap().apply {
            for (f in ExportCapabilityResolver.STANDARD_FPS) {
                put(2160 to f, sw4kCand to emptyList())
            }
        }
        val cappedReport = ExportCapabilityResolver.buildReport(matrix, noHw4kCandidates)
        assertEquals(1440, cappedReport.maxSafeExportResolution)
        assertEquals(null, cappedReport.lookup(2160, 30))
    }

    @Test
    fun quirksFlowThroughPreviewAdaptiveAndPipDecodePolicies() {
        val helioMatrix = DeviceCapabilityMatrix.resolve(helioG80Profile)
        val hints = PreviewAdaptivePolicy.resolveMainCodecConfigHints(helioMatrix, clipFps = 30)
        assertTrue("Helio G80 API 31 must disable KEY_OPERATING_RATE", hints.disableOperatingRateKey)
        assertFalse(hints.useLowLatency)

        val pipProfile = PipDecodePolicy.resolvePlaybackProfile(helioMatrix)
        assertEquals(
            "Helio G80 API 31 preferSoftwarePipDecode quirk must set HW PIP decoders to 0",
            0,
            pipProfile.maxHardwareStreamDecoders
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun deviceCapabilityStore_routesLegacyStaticGlobalsThroughSingleHolder() {
        val flagshipMatrix = DeviceCapabilityStore.updateProfile(flagship4kProfile)

        assertEquals(flagshipMatrix, DeviceCapabilityStore.currentMatrix())
        assertEquals(flagship4kProfile, OverlayTextureCache.defaultDeviceProfile)
        assertEquals(flagship4kProfile, FrameSource.activeDeviceProfile)
        assertEquals(ThumbnailTier.FLAGSHIP, ThumbnailService.activeProfile.tier)
        assertEquals(2160, ExportCapabilityResolver.maxExportResolution())

        // Updating via legacy setter still updates the single central store
        OverlayTextureCache.defaultDeviceProfile = helioG80Profile
        assertEquals(DeviceTier.LOW, DeviceCapabilityStore.currentDeviceTier())
        assertEquals(helioG80Profile, FrameSource.activeDeviceProfile)
        assertEquals(ThumbnailTier.LOW, ThumbnailService.activeProfile.tier)
        assertEquals(1080, ExportCapabilityResolver.maxExportResolution())
    }
}
