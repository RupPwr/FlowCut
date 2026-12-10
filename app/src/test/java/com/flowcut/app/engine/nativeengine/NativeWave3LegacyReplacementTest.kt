package com.flowcut.app.engine.nativeengine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Wave 3 unit tests verifying:
 * 1. Circuit breaker + NativeEngineConfig.isNativeEngineActive() transitions.
 * 2. Legacy PipProxyGenerator shutdown in Native mode & re-enable on disable/circuit-break.
 * 3. 10-bit/HDR import unlock in Native mode vs strict 8-bit AVC/HEVC enforcement in legacy mode.
 * 4. NativeMediaMetadata HDR/bitDepth/per-stream duration DTO contract.
 * 5. Bounded thumbnail dimension math (<= 384px strip clamping, aspect ratio preservation) and
 *    graceful JVM degradation of Wave 3 JNI wrappers without libflowcut_native.so.
 * 6. Architectural invariants: single JNI gateway (`NativeEngineBridge.kt`), ProGuard keep rules,
 *    and CMake registration of Wave 3 C++ media tools.
 */
class NativeWave3LegacyReplacementTest {

    @Before
    fun setUp() {
        NativeEngineConfig.resetForTesting()
    }

    @After
    fun tearDown() {
        NativeEngineConfig.resetForTesting()
    }

    @Test
    fun circuitBreaker_tripsAndDisablesNativeModeCleanly() {
        assertTrue(NativeEngineConfig.isNativeEngineActive())

        NativeEngineConfig.setNativeEngineEnabledForTesting(false)
        assertFalse(NativeEngineConfig.isNativeEngineActive())

        NativeEngineConfig.setNativeEngineEnabledForTesting(true)
        assertTrue(NativeEngineConfig.isNativeEngineActive())
        assertFalse(NativeEngineCircuitBreaker.isTripped())

        NativeEngineCircuitBreaker.trip("codec_init_crash")
        assertTrue(NativeEngineCircuitBreaker.isTripped())
        assertEquals("codec_init_crash", NativeEngineCircuitBreaker.tripReason)
        assertFalse(NativeEngineConfig.isNativeEngineActive())

        NativeEngineCircuitBreaker.reset()
        assertFalse(NativeEngineCircuitBreaker.isTripped())
        assertEquals("", NativeEngineCircuitBreaker.tripReason)
        assertTrue(NativeEngineConfig.isNativeEngineActive())
    }

    @Test
    fun pipProxyPolicy_disabledWhenNativeActive_reenabledOnDisableOrCircuitBreak() {
        // Legacy mode -> schedule legacy PipProxyGenerator
        NativeEngineConfig.setNativeEngineEnabledForTesting(false)
        assertTrue(
            NativeEngineCoexistencePolicy.shouldScheduleLegacyPipProxy(
                NativeEngineConfig.isNativeEngineActive()
            )
        )

        // Native active -> skip legacy PipProxyGenerator completely
        NativeEngineConfig.setNativeEngineEnabledForTesting(true)
        assertFalse(
            NativeEngineCoexistencePolicy.shouldScheduleLegacyPipProxy(
                NativeEngineConfig.isNativeEngineActive()
            )
        )

        // Circuit breaker tripped -> seamlessly re-enable legacy PipProxyGenerator
        NativeEngineCircuitBreaker.trip("surface_error")
        assertTrue(
            NativeEngineCoexistencePolicy.shouldScheduleLegacyPipProxy(
                NativeEngineConfig.isNativeEngineActive()
            )
        )
    }

    @Test
    fun hdrAndCodecPolicy_unlocks10BitAndExtendedCodecsInNativeModeOnly() {
        assertFalse(NativeEngineCoexistencePolicy.shouldBypassLegacyHdrRejection(false))
        assertTrue(NativeEngineCoexistencePolicy.shouldBypassLegacyHdrRejection(true))

        // Legacy mode: strictly AVC/HEVC, rejects Dolby Vision / VP9 / AV1
        assertTrue(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("video/avc", false))
        assertTrue(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("video/hevc", false))
        assertFalse(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("video/dolby-vision", false))
        assertFalse(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("video/x-vnd.on2.vp9", false))
        assertFalse(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("av1", false))

        // Native mode: unlocks HEVC/AVC 10-bit/HDR, Dolby Vision base layer, VP9, AV1, MPEG-4
        assertTrue(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("h264", true))
        assertTrue(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("hevc", true))
        assertTrue(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("vp9", true))
        assertTrue(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("av1", true))
        assertTrue(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("video/dolby-vision", true))
        assertFalse(NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport("", true))
    }

    @Test
    fun nativeMediaMetadata_preservesHdrBitDepthAndPerStreamDurations() {
        val hdr10Portrait = NativeMediaMetadata(
            width = 3840,
            height = 2160,
            durationUs = 12_500_000L,
            fps = 60.0f,
            rotation = 90,
            videoCodec = "hevc",
            audioSampleRate = 48_000,
            audioChannels = 2,
            hasAudio = true,
            usedFfmpeg = true,
            bitDepth = 10,
            isHdr = true,
            hasVideo = true,
            videoDurationUs = 12_500_000L,
            audioDurationUs = 12_480_000L
        )
        assertEquals(2160, hdr10Portrait.displayWidth)
        assertEquals(3840, hdr10Portrait.displayHeight)
        assertEquals(10, hdr10Portrait.bitDepth)
        assertTrue(hdr10Portrait.isHdr)
        assertTrue(hdr10Portrait.hasVideo)
        assertEquals(12_500_000L, hdr10Portrait.videoDurationUs)
        assertEquals(12_480_000L, hdr10Portrait.audioDurationUs)
    }

    @Test
    fun boundedThumbDimensions_clamp4KAndPreserveAspectRatio() {
        // 4K 16:9 landscape clamped to 384px long edge -> 384x216
        val (lw, lh) = NativeEngineBridge.computeBoundedThumbSize(3840, 2160, maxEdgePx = 384)
        assertEquals(384, lw)
        assertEquals(216, lh)

        // 4K 9:16 portrait clamped to 256px long edge -> 144x256
        val (pw, ph) = NativeEngineBridge.computeBoundedThumbSize(2160, 3840, maxEdgePx = 256)
        assertEquals(144, pw)
        assertEquals(256, ph)

        // Small image smaller than cap stays unscaled
        val (sw, sh) = NativeEngineBridge.computeBoundedThumbSize(160, 90, maxEdgePx = 384)
        assertEquals(160, sw)
        assertEquals(90, sh)

        // Degenerate dimensions safely fall back to bounded square
        val (dw, dh) = NativeEngineBridge.computeBoundedThumbSize(0, 0, maxEdgePx = 256)
        assertEquals(256, dw)
        assertEquals(256, dh)
    }

    @Test
    fun wave3BridgeMethods_degradeGracefullyWithoutNativeLibOnJvm() {
        assertFalse(NativeEngineBridge.isNativeLibraryLoaded)
        assertFalse(
            NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = true,
                nativeLibLoaded = NativeEngineBridge.isNativeLibraryLoaded
            )
        )
        val remux = NativeEngineBridge.remuxTrimmedMp4FromPath(
            inputPath = "/nonexistent/in.mp4",
            outputPath = "/nonexistent/out.mp4",
            startUs = 0L,
            endUs = 1_000_000L
        )
        assertFalse(remux.success)
        assertEquals(0L, remux.videoPacketsWritten)

        val audioExtract = NativeEngineBridge.extractAudioStreamFromPath(
            inputPath = "/nonexistent/in.mp4",
            outputPath = "/nonexistent/out.m4a"
        )
        assertFalse(audioExtract.success)
        assertEquals(0L, audioExtract.audioPacketsWritten)

        val token1 = NativeEngineBridge.nextThumbnailStripCancelToken()
        val token2 = NativeEngineBridge.nextThumbnailStripCancelToken()
        assertTrue("Cancel tokens must strictly increase", token2 > token1)
        NativeEngineBridge.cancelThumbnailStrip(token1)
    }

    @Test
    fun architecturalGuardrails_singleJniGatewayProguardAndCmakeWired() {
        val appDir = resolveAppModuleDir()
        assertTrue("Could not locate app module dir: ${appDir.absolutePath}", appDir.exists())

        // 1. Single JNI Gateway: ONLY NativeEngineBridge.kt may declare `external fun`
        val javaRoot = File(appDir, "src/main/java")
        val filesWithExternalFun = javaRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                file.readLines().any { line ->
                    val trimmed = line.trim()
                    !trimmed.startsWith("//") && !trimmed.startsWith("*") &&
                        Regex("""\bexternal\s+fun\b""").containsMatchIn(trimmed)
                }
            }
            .map { it.name }
            .toList()
        assertEquals(
            "Single JNI gateway violated: external fun must exist ONLY in NativeEngineBridge.kt",
            listOf("NativeEngineBridge.kt"),
            filesWithExternalFun
        )

        // 2. ProGuard keep rules cover Wave 3 DTOs
        val proguard = File(appDir, "proguard-rules.pro").readText()
        assertTrue(proguard.contains("NativeRemuxResult"))
        assertTrue(proguard.contains("NativeEngineCircuitBreaker"))

        // 3. Wave 3 C++ sources exist and are registered in CMakeLists.txt
        val cppRoot = File(appDir, "src/main/cpp")
        assertTrue(File(cppRoot, "video/NativeColorConversion.h").exists())
        assertTrue(File(cppRoot, "media/NativeThumbnailExtractor.h").exists())
        assertTrue(File(cppRoot, "media/NativeThumbnailExtractor.cpp").exists())
        assertTrue(File(cppRoot, "media/NativeFfmpegRemuxer.h").exists())
        assertTrue(File(cppRoot, "media/NativeFfmpegRemuxer.cpp").exists())

        val cmake = File(cppRoot, "CMakeLists.txt").readText()
        assertTrue(cmake.contains("media/NativeThumbnailExtractor.cpp"))
        assertTrue(cmake.contains("media/NativeFfmpegRemuxer.cpp"))
    }

    private fun resolveAppModuleDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val direct = File(cwd, "src/main/java")
        if (direct.exists()) return cwd
        val nested = File(cwd, "app")
        if (File(nested, "src/main/java").exists()) return nested
        return cwd
    }
}
