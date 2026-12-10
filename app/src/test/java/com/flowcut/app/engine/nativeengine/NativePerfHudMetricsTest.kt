package com.flowcut.app.engine.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the Phase 5A Live Native Perf HUD config flags, JSON telemetry parsing,
 * label formatting, and safe JVM fallback.
 */
class NativePerfHudMetricsTest {

    @Test
    fun featureFlags_matchBatch3Defaults() {
        NativeEngineConfig.resetForTesting()
        assertTrue(NativeEngineConfig.USE_NATIVE_ENGINE)
        assertFalse(NativeEngineConfig.SHOW_NATIVE_PERF_HUD)
        assertTrue(NativeEngineConfig.nativeEngineEnabledFlow.value)
        assertFalse(NativeEngineConfig.nativePerfHudEnabledFlow.value)
    }

    @Test
    fun bridgeGetPerfMetrics_degradesGracefullyOnJvmWithoutNativeLibrary() {
        val metrics = NativeEngineBridge.getPerfMetrics(0L)
        assertEquals(0f, metrics.previewFps, 1e-4f)
        assertEquals(0L, metrics.droppedFrames)
        assertEquals("MID", metrics.governorTier)
        assertEquals(720, metrics.governorCapPx)
        assertFalse(metrics.hasLastExport)
        assertEquals("Exp --", metrics.lastExportLabel())
    }

    @Test
    fun jsonParsingAndFormatting_rendersAllHudLinesAccurately() {
        val rawJson = """
            {
              "previewFps": 59.8,
              "droppedFrames": 2,
              "governorTier": "MID",
              "governorCapPx": 720,
              "renderWidth": 406,
              "renderHeight": 720,
              "mainHwDecoders": 1,
              "mainSwDecoders": 0,
              "pipHwDecoders": 0,
              "pipSwDecoders": 2,
              "hasLastExport": true,
              "lastExportWidth": 1080,
              "lastExportHeight": 1920,
              "lastExportEncoderIsHw": true,
              "lastExportRetryPass": 0,
              "lastExportSpeedX": 2.45
            }
        """.trimIndent()

        val parsed = NativePerfMetrics.fromJson(rawJson)
        assertEquals(59.8f, parsed.previewFps, 0.01f)
        assertEquals(2L, parsed.droppedFrames)
        assertEquals("MID", parsed.governorTier)
        assertEquals(720, parsed.governorCapPx)
        assertEquals(406, parsed.renderWidth)
        assertEquals(720, parsed.renderHeight)
        assertEquals(1, parsed.mainHwDecoders)
        assertEquals(0, parsed.mainSwDecoders)
        assertEquals(0, parsed.pipHwDecoders)
        assertEquals(2, parsed.pipSwDecoders)
        assertTrue(parsed.hasLastExport)

        assertEquals("FPS 59.8 · Drop 2", parsed.previewFpsLabel())
        assertEquals("MID / 720p (406x720)", parsed.governorResolutionLabel())
        assertEquals("Dec M 1HW/0SW · PiP 0HW/2SW", parsed.decoderModesLabel())
        assertEquals("Exp 1080x1920 HW P0 2.45x", parsed.lastExportLabel())
    }

    @Test
    fun jsonParsing_handlesMalformedInputAndSwExportPassSafely() {
        val fallback = NativePerfMetrics.fromJson("{not-valid-json")
        assertEquals("MID / 720p", fallback.governorResolutionLabel())
        assertEquals("Exp --", fallback.lastExportLabel())

        val swExport = NativePerfMetrics(
            governorTier = "LOW",
            governorCapPx = 540,
            governorStepDowns = 2,
            emaFrameTimeMs = 24.5f,
            quirkOpRateFailures = 1,
            quirkMainHwFailures = 3,
            quirkPipHwFailures = 2,
            hasLastExport = true,
            lastExportWidth = 720,
            lastExportHeight = 1280,
            lastExportEncoderIsHw = false,
            lastExportRetryPass = 2,
            lastExportSpeedX = 0.85f
        )
        assertEquals("LOW / 540p", swExport.governorResolutionLabel())
        assertEquals("Exp 720x1280 SW P2 0.85x", swExport.lastExportLabel())

        val rawQuirkJson = """
            {
              "previewFps": 30.0,
              "governorStepDowns": 2,
              "emaFrameTimeMs": 28.75,
              "quirkOpRateFailures": 1,
              "quirkMainHwFailures": 3,
              "quirkPipHwFailures": 2
            }
        """.trimIndent()
        val parsedQuirk = NativePerfMetrics.fromJson(rawQuirkJson)
        assertEquals(2, parsedQuirk.governorStepDowns)
        assertEquals(28.75f, parsedQuirk.emaFrameTimeMs, 0.01f)
        assertEquals(1, parsedQuirk.quirkOpRateFailures)
        assertEquals(3, parsedQuirk.quirkMainHwFailures)
        assertEquals(2, parsedQuirk.quirkPipHwFailures)
    }
}
