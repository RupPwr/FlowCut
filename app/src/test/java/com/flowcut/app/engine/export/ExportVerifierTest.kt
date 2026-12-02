package com.flowcut.app.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportVerifierTest {

    @Test
    fun verifyMetricsPassesExact4K60Match() {
        val spec = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val result = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 3840,
            expectedHeight = 2160,
            actualWidth = 3840,
            actualHeight = 2160,
            actualFps = 59.94,
            videoSampleCount = 300,
            fileSizeBytes = 12_500_000L,
            codecName = "c2.android.avc.encoder",
            isHardwareEncoded = false
        )

        assertTrue(result.passed)
        assertNull(result.failureReason)
        assertEquals("Verified 3840×2160 · 60 FPS (SW)", result.summaryLabel())
    }

    @Test
    fun verifyMetricsAllowsCodecMacroblockAlignmentUpTo16Px() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)
        val result = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 1088,
            expectedHeight = 1920,
            actualWidth = 1088,
            actualHeight = 1920,
            actualFps = 30.0,
            videoSampleCount = 90,
            fileSizeBytes = 2_000_000L,
            codecName = "c2.qti.avc.encoder",
            isHardwareEncoded = true
        )

        assertTrue(result.passed)
        assertNull(result.failureReason)
        assertEquals("Verified 1088×1920 · 30 FPS (HW)", result.summaryLabel())
    }

    @Test
    fun verifyMetricsRejectsSilentResolutionDowngrade4KTo1440p() {
        val spec = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val result = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 3840,
            expectedHeight = 2160,
            actualWidth = 2560,
            actualHeight = 1440,
            actualFps = 60.0,
            videoSampleCount = 300,
            fileSizeBytes = 8_000_000L
        )

        assertFalse(result.passed)
        assertTrue(result.failureReason!!.contains("3840×2160"))
        assertTrue(result.failureReason!!.contains("2560×1440"))
    }

    @Test
    fun verifyMetricsRejectsSilentFpsDowngrade60To30() {
        val spec = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val result = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 3840,
            expectedHeight = 2160,
            actualWidth = 3840,
            actualHeight = 2160,
            actualFps = 30.0,
            videoSampleCount = 150,
            fileSizeBytes = 8_000_000L
        )

        assertFalse(result.passed)
        assertTrue(result.failureReason!!.contains("60 FPS"))
        assertTrue(result.failureReason!!.contains("30.0 FPS"))
    }

    @Test
    fun verifyMetricsRejectsEmptyOrCorruptFile() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 60, Quality.HIGH, OutCodec.AVC)
        val result = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 1080,
            expectedHeight = 1920,
            actualWidth = 1080,
            actualHeight = 1920,
            actualFps = 60.0,
            videoSampleCount = 60,
            fileSizeBytes = 128L
        )

        assertFalse(result.passed)
        assertTrue(result.failureReason!!.contains("empty", ignoreCase = true))
    }
}
