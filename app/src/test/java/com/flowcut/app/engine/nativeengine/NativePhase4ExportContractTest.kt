package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.GpuTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure JVM contract tests for Phase 4 Native C++ Offline Export Engine:
 * - 3-pass cross-device retry ladder (2GB 32-bit Unisoc, MediaTek single-VPU, Exynos, Flagship Snapdragon)
 * - CTU/16px macroblock dimension alignment & landscape-only 4K portrait rotation matrix hints
 * - Strict `*.secure` encoder exclusion & config validation
 * - Lock-free `NativeExportLifecycleMachine` pause/resume/cancel precedence
 * - `NativeExportSuspendGuard` preview suspend/resume coordination
 * - Single JNI Gateway invariant & `NativeEngineConfig.USE_NATIVE_ENGINE == false` default
 */
class NativePhase4ExportContractTest {

    private fun unisoc2GbProfile() = DeviceProfile(
        sdk = 30,
        totalRamMb = 2048L,
        isLowRam = true,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 2,
        cpuCores = 4,
        is64Bit = false,
        hwAvcDecMaxPps = 62_208_000L,
        hwAvcDec4k = false,
        hw4kEnc = false,
        gpuTier = GpuTier.LOW,
        manufacturer = "motorola",
        hardware = "ums512",
        socModel = "Unisoc T700"
    )

    private fun mediatekSingleVpuProfile() = DeviceProfile(
        sdk = 31,
        totalRamMb = 4096L,
        isLowRam = false,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 4,
        cpuCores = 8,
        is64Bit = true,
        hwAvcDecMaxPps = 124_416_000L,
        hwAvcDec4k = false,
        hw4kEnc = false,
        gpuTier = GpuTier.MID,
        manufacturer = "Xiaomi",
        hardware = "mt6769t",
        socModel = "Helio G80"
    )

    private fun flagshipSnapdragonProfile() = DeviceProfile(
        sdk = 34,
        totalRamMb = 12288L,
        isLowRam = false,
        mediaPerfClass = 34,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 16,
        cpuCores = 8,
        is64Bit = true,
        hwHevcEnc1080p = true,
        hw1440pEnc = true,
        hw4kEnc = true,
        hwAvcDecMaxPps = 995_328_000L,
        hwAvcDec4k = true,
        gpuTier = GpuTier.FLAGSHIP,
        hasVulkan11 = true,
        glEsVersionMajor = 3,
        glEsVersionMinor = 2,
        manufacturer = "Samsung",
        hardware = "qcom",
        socModel = "SM8650"
    )

    private fun sampleHwChoice(
        codecName: String = "c2.qti.avc.encoder",
        width: Int = 1080,
        height: Int = 1920,
        encodeRotationDegrees: Int = 0,
        displayWidth: Int = width,
        displayHeight: Int = height
    ) = ExportCapabilities.Choice(
        codecName = codecName,
        hardware = true,
        width = width,
        height = height,
        minBps = 500_000,
        maxBps = 120_000_000,
        supportsVbr = true,
        supportedProfile = 8,
        supportedLevel = 4096,
        encodeRotationDegrees = encodeRotationDegrees,
        displayWidth = displayWidth,
        displayHeight = displayHeight
    )

    private fun sampleSwChoice(width: Int = 1080, height: Int = 1920) = ExportCapabilities.Choice(
        codecName = "c2.android.avc.encoder",
        hardware = false,
        width = width,
        height = height,
        minBps = 500_000,
        maxBps = 45_000_000,
        supportsVbr = true
    )

    @Test
    fun retryLadder_progressesCleanlyAcrossThreePassesWithoutDroppingResolutionOrFps() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 60, Quality.HIGH, OutCodec.AVC)
        val flagship = flagshipSnapdragonProfile()

        // Pass 0: Primary hardware encode + hardware decode, zero thermal delay
        val pass0 = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleHwChoice(),
            requestedBitrateBps = 20_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = flagship,
            hasPipLayers = true
        )
        assertEquals(0, pass0.retryPass)
        assertFalse(pass0.forceSoftwareDecode)
        assertFalse(pass0.forceSoftwareEncode)
        assertEquals(0, pass0.thermalPaceDelayMs)
        assertEquals(1080, pass0.displayWidth)
        assertEquals(1920, pass0.displayHeight)
        assertEquals(60, pass0.fps)
        assertEquals(2048, pass0.overlayMaxBitmapDimPx)

        // Pass 1: Software decode + software encode fallback, mild thermal pacing
        val pass1 = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleSwChoice(),
            requestedBitrateBps = 20_000_000,
            allowSoftware = true,
            softwareOnly = true,
            lowMemoryMode = false,
            deviceProfile = flagship,
            hasPipLayers = true
        )
        assertEquals(1, pass1.retryPass)
        assertTrue(pass1.forceSoftwareDecode)
        assertTrue(pass1.forceSoftwareEncode)
        assertEquals(6, pass1.thermalPaceDelayMs)
        assertEquals(0, pass1.profile)
        assertEquals(0, pass1.level)
        assertEquals(1080, pass1.displayWidth)
        assertEquals(1920, pass1.displayHeight)
        assertEquals(60, pass1.fps)

        // Pass 2: Low-memory safe mode with reduced bitrate & tighter overlay cap, exact resolution/FPS preserved
        val pass2 = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleSwChoice(),
            requestedBitrateBps = 20_000_000,
            allowSoftware = true,
            softwareOnly = true,
            lowMemoryMode = true,
            deviceProfile = flagship,
            hasPipLayers = true
        )
        assertEquals(2, pass2.retryPass)
        assertTrue(pass2.forceSoftwareDecode)
        assertTrue(pass2.forceSoftwareEncode)
        assertTrue(pass2.lowMemoryMode)
        assertTrue(pass2.videoBitrateBps < pass0.videoBitrateBps)
        assertEquals(128_000, pass2.audioBitrateBps)
        assertEquals(12, pass2.thermalPaceDelayMs)
        assertEquals(1024, pass2.overlayMaxBitmapDimPx)
        assertEquals(1080, pass2.displayWidth)
        assertEquals(1920, pass2.displayHeight)
        assertEquals(60, pass2.fps)
    }

    @Test
    fun constrainedChipsets_enableSafeSwDecodeAndThermalPacingAutomatically() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)

        // 2GB 32-bit Unisoc forces safe FFmpeg SW decode + 128kbps audio, with 0ms sleep on Pass 0
        // unless Android PowerManager reports SEVERE+ thermal throttling (4ms).
        val unisocPass = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleHwChoice(codecName = "c2.unisoc.avc.encoder"),
            requestedBitrateBps = 12_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = unisoc2GbProfile(),
            hasPipLayers = false
        )
        assertTrue(unisocPass.forceSoftwareDecode)
        assertEquals(0, unisocPass.thermalPaceDelayMs)
        assertEquals(128_000, unisocPass.audioBitrateBps)
        assertEquals(1536, unisocPass.overlayMaxBitmapDimPx)

        val unisocThrottledPass = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleHwChoice(codecName = "c2.unisoc.avc.encoder"),
            requestedBitrateBps = 12_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = unisoc2GbProfile(),
            hasPipLayers = false,
            isThermallyThrottled = true
        )
        assertEquals(4, unisocThrottledPass.thermalPaceDelayMs)

        // MediaTek single-VPU with PiP forces SW decode to prevent simultaneous VPU starvation;
        // Pass 0 avoids thermal sleep unless actually throttled.
        val mtkPipPass = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleHwChoice(codecName = "c2.mtk.avc.encoder"),
            requestedBitrateBps = 12_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = mediatekSingleVpuProfile(),
            hasPipLayers = true
        )
        assertTrue(mtkPipPass.forceSoftwareDecode)
        assertEquals(0, mtkPipPass.thermalPaceDelayMs)

        val mtkThrottledPass = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleHwChoice(codecName = "c2.mtk.avc.encoder"),
            requestedBitrateBps = 12_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = mediatekSingleVpuProfile(),
            hasPipLayers = true,
            isThermallyThrottled = true
        )
        assertEquals(4, mtkThrottledPass.thermalPaceDelayMs)
    }

    @Test
    fun landscape4kPortraitRotation_andAlignment_andSecureCodecExclusion() {
        val spec4kPortrait = OutputSpec(Aspect.R9_16, 2160, 60, Quality.HIGH, OutCodec.HEVC)
        val rotated4kChoice = sampleHwChoice(
            codecName = "c2.mtk.hevc.encoder",
            width = 3840,
            height = 2160,
            encodeRotationDegrees = 90,
            displayWidth = 2160,
            displayHeight = 3840
        )
        val cfg = NativeExportPolicy.resolvePassConfig(
            spec = spec4kPortrait,
            choice = rotated4kChoice,
            requestedBitrateBps = 45_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = flagshipSnapdragonProfile()
        )
        assertEquals(NativeExportPolicy.CODEC_ID_HEVC, cfg.videoCodecId)
        assertEquals(3840, cfg.encodeWidth)
        assertEquals(2160, cfg.encodeHeight)
        assertEquals(2160, cfg.displayWidth)
        assertEquals(3840, cfg.displayHeight)
        assertEquals(90, cfg.encodeRotationDegrees)
        assertTrue(NativeExportPolicy.validateExportConfig("/tmp/out.mp4", cfg).valid)

        // Alignment helper rounds cleanly to macroblock/CTU boundaries
        assertEquals(1088, NativeExportPolicy.alignDimension(1080, 16))
        assertEquals(720, NativeExportPolicy.alignDimension(720, 16))
        assertEquals(16, NativeExportPolicy.alignDimension(4, 16))

        // Secure encoders are ALWAYS stripped & rejected
        assertTrue(NativeExportPolicy.isSecureCodecName("c2.qti.avc.encoder.secure"))
        assertTrue(NativeExportPolicy.isSecureCodecName("OMX.qcom.video.encoder.avc.secure"))
        assertFalse(NativeExportPolicy.isSecureCodecName("c2.qti.avc.encoder"))

        val secureChoice = sampleHwChoice(codecName = "c2.qti.avc.encoder.secure")
        val sanitized = NativeExportPolicy.resolvePassConfig(
            spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC),
            choice = secureChoice,
            requestedBitrateBps = 12_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = flagshipSnapdragonProfile()
        )
        assertEquals("", sanitized.preferredEncoderName)

        // Direct validation rejects manually injected secure codec names & odd dimensions
        assertFalse(
            NativeExportPolicy.validateExportConfig(
                "/tmp/out.mp4",
                cfg.copy(preferredEncoderName = "c2.exynos.h264.encoder.secure")
            ).valid
        )
        assertFalse(
            NativeExportPolicy.validateExportConfig(
                "/tmp/out.mp4",
                cfg.copy(encodeWidth = 1081)
            ).valid
        )
        assertFalse(NativeExportPolicy.validateExportConfig("", cfg).valid)
    }

    @Test
    fun lifecycleMachine_andExportSuspendGuard_preserveOrderingAndCancelPrecedence() {
        val sm = NativeExportLifecycleMachine()
        assertEquals(NativeExportLifecycleMachine.STATE_IDLE, sm.currentState())
        assertTrue(sm.beginRun())
        assertTrue(sm.requestPause())
        assertTrue(sm.isPaused())
        assertFalse(sm.requestPause()) // idempotent
        assertTrue(sm.requestResume())
        assertFalse(sm.isPaused())

        // Cancel always overrides paused state and blocks subsequent resume/complete
        assertTrue(sm.requestPause())
        assertTrue(sm.requestCancel())
        assertTrue(sm.isCancelled())
        assertFalse(sm.isPaused())
        assertFalse(sm.requestResume())
        assertFalse(sm.markCompleted())

        // Preview suspend guard preserves playhead across export lifecycle
        val suspendGuard = NativeExportSuspendGuard()
        assertTrue(suspendGuard.onSuspend(currentPlayheadMs = 4250L, isCurrentlyPlaying = true))
        assertTrue(suspendGuard.isSuspended)
        assertFalse(suspendGuard.canStartPlayback())
        assertEquals(4250L, suspendGuard.onResume())
        assertFalse(suspendGuard.isSuspended)
        assertTrue(suspendGuard.canStartPlayback())
    }

    @Test
    fun guardrails_nativeEngineDefaultTrue_andSingleJniGatewayEnforced() {
        // Native C++ engine is locked as the primary default path in Batch 1
        NativeEngineConfig.resetForTesting()
        assertTrue(NativeEngineConfig.USE_NATIVE_ENGINE)

        // Single JNI gateway: NO Kotlin file other than NativeEngineBridge.kt may declare `external fun`
        val javaRoot = listOf(
            File("src/main/java"),
            File("app/src/main/java")
        ).firstOrNull { it.isDirectory }
        assertTrue("Expected Kotlin source directory to exist", javaRoot != null)

        val externalFunPattern = Regex("""\bexternal\s+fun\b""")
        val violatingFiles = mutableListOf<String>()
        javaRoot!!.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                if (file.name != "NativeEngineBridge.kt") {
                    val text = file.readText()
                    if (externalFunPattern.containsMatchIn(text)) {
                        violatingFiles.add(file.relativeTo(javaRoot).path)
                    }
                }
            }
        assertEquals(
            "All JNI `external fun` declarations MUST live strictly inside NativeEngineBridge.kt",
            emptyList<String>(),
            violatingFiles
        )
    }
}
