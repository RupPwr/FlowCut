package com.flowcut.app.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Export4K60CapabilitiesAndRotationTest {

    @Test
    fun portrait4K60_onLandscapeOnlyMediaTekHwEncoder_usesRotated3840x2160With90Hint() {
        val portrait4k60 = OutputSpec(Aspect.R9_16, 2160, 60, Quality.HIGH, OutCodec.HEVC)

        // Simulates MediaTek / Xiaomi HW encoder: supports up to 3840x2160 @ 60 FPS, rejects portrait 2160x3840
        val res = ExportCapabilities.evaluateOrientationSupport(
            spec = portrait4k60,
            alignW = 16,
            alignH = 16,
            isSizeSupported = { w, h -> w in 64..3840 && h in 64..2160 && w % 16 == 0 && h % 16 == 0 },
            areSizeAndRateSupported = { w, h, fps -> w <= 3840 && h <= 2160 && fps <= 60.0 }
        )

        assertTrue(res.sizeSupported)
        assertTrue(res.sizeAndRateSupported)
        assertEquals(3840, res.encodeWidth)
        assertEquals(2160, res.encodeHeight)
        assertEquals(2160, res.displayWidth)
        assertEquals(3840, res.displayHeight)
        assertEquals(90, res.encodeRotationDegrees)
    }

    @Test
    fun coarseCtuAlignment32_doesNotRound2160UpTo2176AboveCap() {
        val portrait4k60 = OutputSpec(Aspect.R9_16, 2160, 60, Quality.HIGH, OutCodec.HEVC)

        // Simulates an HEVC HW encoder declaring heightAlignment=32 and strict maxHeight=2160
        // (half-up rounding 2160 -> 2176 would exceed maxHeight=2160; floor-aligned 2144 is valid and <=16px delta)
        val res = ExportCapabilities.evaluateOrientationSupport(
            spec = portrait4k60,
            alignW = 32,
            alignH = 32,
            isSizeSupported = { w, h -> w in 64..3840 && h in 64..2160 && w % 32 == 0 && h % 32 == 0 },
            areSizeAndRateSupported = { w, h, fps -> w <= 3840 && h <= 2160 && fps <= 60.0 }
        )

        assertTrue(res.sizeSupported)
        assertTrue(res.sizeAndRateSupported)
        assertEquals(3840, res.encodeWidth)
        assertEquals(2144, res.encodeHeight)
        assertEquals(2144, res.displayWidth)
        assertEquals(3840, res.displayHeight)
        assertEquals(90, res.encodeRotationDegrees)

        // Verify ExportVerifier accepts the 16px CTU-aligned upright display dimensions at 60 FPS
        val verification = ExportVerifier.verifyMetrics(
            requestedSpec = portrait4k60,
            expectedWidth = res.displayWidth,
            expectedHeight = res.displayHeight,
            actualWidth = res.displayWidth,
            actualHeight = res.displayHeight,
            actualFps = 60.0,
            videoSampleCount = 180,
            fileSizeBytes = 25_000_000L,
            codecName = "c2.mtk.hevc.encoder",
            isHardwareEncoded = true
        )
        assertTrue(verification.passed)
    }

    @Test
    fun nativePortraitSupportingHwEncoder_keepsZeroRotation() {
        val portrait4k60 = OutputSpec(Aspect.R9_16, 2160, 60, Quality.HIGH, OutCodec.HEVC)

        val res = ExportCapabilities.evaluateOrientationSupport(
            spec = portrait4k60,
            alignW = 16,
            alignH = 16,
            isSizeSupported = { w, h -> w <= 4096 && h <= 4096 },
            areSizeAndRateSupported = { _, _, fps -> fps <= 60.0 }
        )

        assertTrue(res.sizeSupported)
        assertTrue(res.sizeAndRateSupported)
        assertEquals(2160, res.encodeWidth)
        assertEquals(3840, res.encodeHeight)
        assertEquals(2160, res.displayWidth)
        assertEquals(3840, res.displayHeight)
        assertEquals(0, res.encodeRotationDegrees)
    }

    @Test
    fun rankCandidates_rotatedHwStrictlyOutranksSoftwareEncoders() {
        val rotatedHw = ExportCapabilities.EncoderCandidateInfo(
            choice = ExportCapabilities.Choice(
                codecName = "c2.mtk.hevc.encoder",
                hardware = true,
                width = 3840,
                height = 2160,
                minBps = 200_000,
                maxBps = 100_000_000,
                isCanonicalCodec2 = true,
                encodeRotationDegrees = 90,
                displayWidth = 2160,
                displayHeight = 3840
            ),
            sizeSupported = true,
            sizeAndRateSupported = true
        )
        val unrotatedSw = ExportCapabilities.EncoderCandidateInfo(
            choice = ExportCapabilities.Choice(
                codecName = "c2.android.hevc.encoder",
                hardware = false,
                width = 2160,
                height = 3840,
                minBps = 200_000,
                maxBps = 40_000_000,
                isCanonicalCodec2 = true,
                encodeRotationDegrees = 0,
                displayWidth = 2160,
                displayHeight = 3840
            ),
            sizeSupported = true,
            sizeAndRateSupported = true
        )

        val ranked = ExportCapabilities.rankCandidates(listOf(unrotatedSw, rotatedHw), allowSoftware = true)
        assertEquals(2, ranked.size)
        assertEquals("c2.mtk.hevc.encoder", ranked[0].codecName)
        assertEquals(90, ranked[0].encodeRotationDegrees)
        assertEquals("c2.android.hevc.encoder", ranked[1].codecName)
    }

    @Test
    fun choosePreferredCodec_prefersHevcFor4K60WhenHevcHwSupports60AndAvcDoesNot() {
        val avc30Only = listOf(
            ExportCapabilities.EncoderCandidateInfo(
                choice = ExportCapabilities.Choice(
                    codecName = "c2.mtk.avc.encoder",
                    hardware = true,
                    width = 3840,
                    height = 2160,
                    minBps = 200_000,
                    maxBps = 60_000_000,
                    encodeRotationDegrees = 90,
                    displayWidth = 2160,
                    displayHeight = 3840
                ),
                sizeSupported = true,
                sizeAndRateSupported = false
            )
        )
        val hevc60Hw = listOf(
            ExportCapabilities.EncoderCandidateInfo(
                choice = ExportCapabilities.Choice(
                    codecName = "c2.mtk.hevc.encoder",
                    hardware = true,
                    width = 3840,
                    height = 2160,
                    minBps = 200_000,
                    maxBps = 100_000_000,
                    encodeRotationDegrees = 90,
                    displayWidth = 2160,
                    displayHeight = 3840
                ),
                sizeSupported = true,
                sizeAndRateSupported = true
            )
        )

        assertEquals(
            OutCodec.HEVC,
            ExportCapabilities.choosePreferredCodec(
                shortSide = 2160,
                fps = 60,
                avcHwCandidates = avc30Only,
                hevcHwCandidates = hevc60Hw
            )
        )

        // At 1080p 30 FPS where AVC HW also supports full rate, AVC stays default for maximum compatibility
        val avcFullHw = listOf(avc30Only[0].copy(sizeAndRateSupported = true))
        assertEquals(
            OutCodec.AVC,
            ExportCapabilities.choosePreferredCodec(
                shortSide = 1080,
                fps = 30,
                avcHwCandidates = avcFullHw,
                hevcHwCandidates = hevc60Hw
            )
        )
    }

    @Test
    fun nativeExportPolicy_resolves90DegreeRotationHintForLandscapeEncodedPortrait() {
        assertEquals(
            90,
            com.flowcut.app.engine.nativeengine.NativeExportPolicy.resolveRotationMatrixHint(
                requestedWidth = 2160,
                requestedHeight = 3840,
                encodeWidth = 3840,
                encodeHeight = 2160,
                choiceRotationDegrees = 90
            )
        )
        assertEquals(
            90,
            com.flowcut.app.engine.nativeengine.NativeExportPolicy.resolveRotationMatrixHint(
                requestedWidth = 2160,
                requestedHeight = 3840,
                encodeWidth = 3840,
                encodeHeight = 2160,
                choiceRotationDegrees = 0
            )
        )
        assertEquals(
            0,
            com.flowcut.app.engine.nativeengine.NativeExportPolicy.resolveRotationMatrixHint(
                requestedWidth = 1920,
                requestedHeight = 1080,
                encodeWidth = 1920,
                encodeHeight = 1080,
                choiceRotationDegrees = 0
            )
        )
    }

    @Test
    fun exportVerifier_rejectsSilentDowngradeFrom4K60To1440p30() {
        val portrait4k60 = OutputSpec(Aspect.R9_16, 2160, 60, Quality.HIGH, OutCodec.HEVC)

        val downgraded = ExportVerifier.verifyMetrics(
            requestedSpec = portrait4k60,
            expectedWidth = 2160,
            expectedHeight = 3840,
            actualWidth = 1440,
            actualHeight = 2560,
            actualFps = 30.0,
            videoSampleCount = 90,
            fileSizeBytes = 10_000_000L,
            codecName = "c2.mtk.avc.encoder",
            isHardwareEncoded = true
        )
        assertFalse(downgraded.passed)
        assertTrue(downgraded.failureReason?.contains("2160") == true)
    }
}
