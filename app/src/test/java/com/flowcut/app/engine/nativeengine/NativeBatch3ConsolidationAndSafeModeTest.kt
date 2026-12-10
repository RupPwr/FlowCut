package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.storage.decodeFullDraft
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Batch 3 consolidation verification:
 * 1. Single C++20 media engine routing with zero legacy Kotlin engine allocation.
 * 2. NativeEngineCircuitBreaker -> in-engine C++ Safe Mode (crash-loop auto-trip + export SW policy).
 * 3. Backward-compatible ProjectStore deserialization for legacy saved drafts with obsolete fields.
 * 4. Structural removal of all 33 legacy Kotlin preview/audio/export/proxy files.
 */
class NativeBatch3ConsolidationAndSafeModeTest {

    @Before
    fun setUp() {
        NativeEngineConfig.resetForTesting()
    }

    @After
    fun tearDown() {
        NativeEngineConfig.resetForTesting()
    }

    @Test
    fun nativeEngineRoutingIsUnconditionallyConsolidatedToCpp() {
        assertTrue(NativeEngineConfig.USE_NATIVE_ENGINE)
        assertTrue(NativeEngineConfig.isNativeEngineActive())
        assertTrue(NativeEngineConfig.nativeEngineEnabledFlow.value)

        assertEquals(ActivePreviewBackend.NATIVE_CPP, NativeEngineCoexistencePolicy.resolveActiveBackend(true))
        assertEquals(ActivePreviewBackend.NATIVE_CPP, NativeEngineCoexistencePolicy.resolveActiveBackend(false))
        assertFalse(NativeEngineCoexistencePolicy.shouldAllocateLegacyEngine(true))
        assertFalse(NativeEngineCoexistencePolicy.shouldAllocateLegacyEngine(false))
        assertTrue(NativeEngineCoexistencePolicy.shouldAllocateNativeEngine(true))
        assertTrue(NativeEngineCoexistencePolicy.shouldAllocateNativeEngine(false))
        assertFalse(NativeEngineCoexistencePolicy.shouldScheduleLegacyPipProxy(true))
        assertFalse(NativeEngineCoexistencePolicy.shouldScheduleLegacyPipProxy(false))
        assertTrue(NativeEngineCoexistencePolicy.shouldBypassLegacyHdrRejection(true))
        assertTrue(NativeEngineCoexistencePolicy.shouldBypassLegacyHdrRejection(false))
    }

    @Test
    fun circuitBreakerAutoTripsSafeModeAfterTwoUnresolvedInitAttempts() {
        assertFalse(NativeEngineConfig.isSafeModeActive())
        assertFalse(NativeEngineCircuitBreaker.isTripped())
        assertEquals(0, NativeEngineCircuitBreaker.pendingNativeInitCount)

        // First init start + success resets counter cleanly without tripping.
        assertFalse(NativeEngineCircuitBreaker.markNativeInitStarted())
        assertEquals(1, NativeEngineCircuitBreaker.pendingNativeInitCount)
        NativeEngineCircuitBreaker.markNativeInitSucceeded()
        assertEquals(0, NativeEngineCircuitBreaker.pendingNativeInitCount)
        assertFalse(NativeEngineConfig.isSafeModeActive())

        // Two consecutive unresolved init starts auto-trip C++ Safe Mode.
        assertFalse(NativeEngineCircuitBreaker.markNativeInitStarted())
        assertFalse(NativeEngineConfig.isSafeModeActive())
        assertTrue(NativeEngineCircuitBreaker.markNativeInitStarted())
        assertTrue(NativeEngineConfig.isSafeModeActive())
        assertTrue(NativeEngineConfig.NATIVE_SAFE_MODE)
        assertTrue(NativeEngineConfig.nativeSafeModeFlow.value)
        assertTrue(NativeEngineCircuitBreaker.isTripped())
        assertTrue(NativeEngineCircuitBreaker.tripReason.contains("Auto Safe Mode"))

        // Even while Safe Mode is active, FlowCut stays on C++ (never routes to legacy Kotlin).
        assertTrue(NativeEngineConfig.isNativeEngineActive())

        // Reset clears Safe Mode and pending counter.
        NativeEngineConfig.resetSafeMode(null)
        assertFalse(NativeEngineConfig.isSafeModeActive())
        assertFalse(NativeEngineConfig.nativeSafeModeFlow.value)
        assertEquals(0, NativeEngineCircuitBreaker.pendingNativeInitCount)
    }

    @Test
    fun persistedCrashLoopCountAutoTripsSafeModeOnRestore() {
        NativeEngineCircuitBreaker.restorePersistedState(
            safeMode = false,
            reason = "",
            pendingInitCount = NativeEngineCircuitBreaker.AUTO_TRIP_INIT_FAILURE_THRESHOLD
        )
        assertTrue(NativeEngineCircuitBreaker.isSafeModeActive())
        assertTrue(NativeEngineCircuitBreaker.tripReason.contains("Auto Safe Mode"))
    }

    @Test
    fun safeModeForcesExportPolicyToPass2SwDecodeSwEncodeAndLowMemoryCaps() {
        val spec = OutputSpec(
            aspect = Aspect.R9_16,
            shortSide = 1080,
            fps = 30,
            quality = Quality.HIGH,
            codec = OutCodec.AVC
        )
        val hwChoice = ExportCapabilities.Choice(
            codecName = "c2.qti.avc.encoder",
            hardware = true,
            width = 1080,
            height = 1920,
            displayWidth = 1080,
            displayHeight = 1920,
            encodeRotationDegrees = 0,
            minBps = 500_000,
            maxBps = 40_000_000,
            supportsVbr = true,
            supportedProfile = 8,
            supportedLevel = 4096
        )
        val highTierProfile = DeviceProfile(
            sdk = 34,
            totalRamMb = 8192L,
            isLowRam = false,
            mediaPerfClass = 33,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 8,
            cpuCores = 8,
            is64Bit = true,
            hw4kEnc = true
        )

        val normalPass = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = hwChoice,
            requestedBitrateBps = 12_000_000,
            allowSoftware = true,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = highTierProfile,
            hasPipLayers = false,
            isThermallyThrottled = false,
            safeMode = false
        )
        assertEquals(0, normalPass.retryPass)
        assertFalse(normalPass.forceSoftwareDecode)
        assertFalse(normalPass.forceSoftwareEncode)
        assertFalse(normalPass.lowMemoryMode)
        assertEquals(2048, normalPass.overlayMaxBitmapDimPx)

        val safePass = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = hwChoice,
            requestedBitrateBps = 12_000_000,
            allowSoftware = true,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = highTierProfile,
            hasPipLayers = false,
            isThermallyThrottled = false,
            safeMode = true
        )
        assertEquals(2, safePass.retryPass)
        assertTrue(safePass.forceSoftwareDecode)
        assertTrue(safePass.forceSoftwareEncode)
        assertTrue(safePass.lowMemoryMode)
        assertEquals(1024, safePass.overlayMaxBitmapDimPx)
        assertEquals(128_000, safePass.audioBitrateBps)
        // Strictly preserves user-selected resolution & FPS.
        assertEquals(1080, safePass.encodeWidth)
        assertEquals(1920, safePass.encodeHeight)
        assertEquals(30, safePass.fps)
    }

    @Test
    fun legacySavedDraftWithObsoleteProxyAndEngineFieldsDeserializesCleanly() {
        val legacyJson = """
            {
              "version": 2,
              "draftId": "legacy-draft-001",
              "title": "Old Project With Proxy Fields",
              "updatedAtMs": 1700000000000,
              "useLegacyRenderer": true,
              "legacyEngineMode": "KOTLIN_GL",
              "proxyCacheVersion": 3,
              "project": {
                "schemaVersion": 1,
                "clips": [
                  {
                    "id": "clip-1",
                    "path": "content://media/external/video/media/42",
                    "durationMs": 5000,
                    "width": 1920,
                    "height": 1080,
                    "rotation": 0,
                    "proxyPath": "/data/user/0/com.flowcut.app/cache/proxies/clip-1_proxy.mp4",
                    "legacyProxyReady": true
                  }
                ],
                "transitions": []
              },
              "aspectRatioModeName": "RATIO_16_9",
              "isMainTrackMuted": false,
              "layerItems": [
                {
                  "id": "pip-1",
                  "type": "VIDEO",
                  "laneIndex": 1,
                  "zIndex": 10,
                  "startUs": 500000,
                  "endUs": 3500000,
                  "mediaPath": "content://media/external/video/media/99",
                  "proxyPath": "/data/user/0/com.flowcut.app/cache/proxies/pip-1_proxy.mp4",
                  "proxyUri": "file:///data/user/0/com.flowcut.app/cache/proxies/pip-1_proxy.mp4",
                  "intrinsicWidth": 1920,
                  "intrinsicHeight": 1080
                }
              ]
            }
        """.trimIndent()

        val draft = decodeFullDraft(legacyJson)
        assertEquals("legacy-draft-001", draft.draftId)
        assertEquals("Old Project With Proxy Fields", draft.title)
        assertEquals("RATIO_16_9", draft.aspectRatioModeName)
        assertEquals(1, draft.project.clips.size)
        assertEquals("clip-1", draft.project.clips[0].id)
        assertEquals("content://media/external/video/media/42", draft.project.clips[0].path)
        assertEquals(1, draft.layerItems.size)
        assertEquals("pip-1", draft.layerItems[0].id)
        assertEquals("content://media/external/video/media/99", draft.layerItems[0].mediaPath)
    }

    @Test
    fun all33LegacyKotlinMediaEngineFilesAreDeleted() {
        val mainSrcRoot = listOf(
            File("src/main/java/com/flowcut/app"),
            File("app/src/main/java/com/flowcut/app")
        ).firstOrNull { it.exists() && it.isDirectory }
            ?: error("Could not locate app/src/main/java/com/flowcut/app")

        val deletedLegacyRelativePaths = listOf(
            // Legacy Preview GL/Decode (20)
            "engine/PreviewRenderer.kt",
            "engine/PreviewEngine.kt",
            "engine/FrameDriver.kt",
            "engine/FrameSource.kt",
            "engine/TransitionRenderer.kt",
            "engine/GaussianBlurPipeline.kt",
            "engine/OverlayStagePass.kt",
            "engine/OverlayTextureCache.kt",
            "engine/gl/GlFrameBufferPool.kt",
            "engine/gl/GlStateCache.kt",
            "engine/gl/RenderScratchBuffers.kt",
            "engine/PipVideoStreamDecoder.kt",
            "engine/PipMultiLayerScheduler.kt",
            "engine/PipDecodePolicy.kt",
            "engine/SeekDecisionEngine.kt",
            "engine/PreviewPrewarmGuard.kt",
            "engine/PlaybackReadinessPolicy.kt",
            "engine/PreviewLoadingCoordinator.kt",
            "engine/export/FrameGate.kt",
            "engine/media/ColorInfoCheck.kt",
            // Legacy Audio Engine (5)
            "audio/AudioEngine.kt",
            "audio/AudioFeature.kt",
            "audio/ClipAudioContributor.kt",
            "audio/ClipAudioDecoder.kt",
            "audio/AudioMixScratchBuffer.kt",
            // Legacy Export & PiP Proxy (8)
            "engine/ExportEngine.kt",
            "engine/export/ExportSurfaceSession.kt",
            "engine/export/ExportRotationBlitter.kt",
            "engine/export/ExportPipCodecSetup.kt",
            "engine/export/ExportPipDecoderManager.kt",
            "engine/export/ExportPipStreamDecoder.kt",
            "engine/proxy/PipProxyGenerator.kt",
            "engine/proxy/ProxyStore.kt"
        )
        assertEquals(33, deletedLegacyRelativePaths.size)

        val stillPresent = deletedLegacyRelativePaths.filter { rel ->
            File(mainSrcRoot, rel).exists()
        }
        assertTrue(
            "Expected all 33 legacy Kotlin media engine files to be deleted, still present: $stillPresent",
            stillPresent.isEmpty()
        )
    }
}
