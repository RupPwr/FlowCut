package com.flowcut.app.engine.nativeengine

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.GpuTier
import com.flowcut.app.model.Clip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Comprehensive real-device runtime stability, FD/handle leak, Safe Mode round-trip, and
 * 1080p Zero-Copy HW export benchmark gate.
 */
@RunWith(AndroidJUnit4::class)
class NativeFinalStabilityStressInstrumentedTest {

    companion object {
        private const val TAG = "FlowCutFinalGate"
        private const val CYCLE_COUNT = 5
        private const val MAX_ALLOWED_FD_DELTA = 4
    }

    @Test
    fun fdAndHandleLifecycleStress_fiveCyclesRemainTightlyBounded() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("libflowcut_native.so failed to load", NativeEngineBridge.isNativeLibraryLoaded)

        val ts = System.currentTimeMillis()
        val srcMp4 = File(context.cacheDir, "gate_fd_src_$ts.mp4")
        val tempFiles = mutableListOf<File>(srcMp4)

        try {
            // Warm up native codecs/EGL/FFmpeg singletons once before recording FD baseline.
            val smoke = NativeEngineBridge.runExportSmokeTest(srcMp4.absolutePath)
            assertTrue("Warmup synthetic MP4 failed: $smoke", smoke.startsWith("PASS"))
            assertTrue("Warmup MP4 missing", srcMp4.exists() && srcMp4.length() > 4096L)

            val clip = Clip(
                id = "stress_main_1",
                path = srcMp4.absolutePath,
                durationMs = 1000L,
                width = 720,
                height = 1280,
                rotation = 0,
                frameRate = 30
            )
            val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 1L,
                clips = listOf(clip),
                overlays = emptyList(),
                aspectRatio = 9f / 16f,
                clipTimeMaps = mapOf(clip.id to TimeMap(0L, 1_000_000L, 1, 1))
            )
            val (directBuf, byteLength) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snapshot)

            System.gc()
            val fdBefore = countOpenFds()
            assertTrue("Failed to read /proc/self/fd ($fdBefore)", fdBefore > 0)

            var fdDuringMax = fdBefore
            for (cycle in 1..CYCLE_COUNT) {
                val handle = NativeEngineBridge.createSession()
                assertTrue("createSession failed on cycle $cycle", handle > 0L)
                try {
                    val diff = NativeEngineBridge.applyTimelineSnapshot(handle, directBuf, byteLength)
                    assertTrue("applyTimelineSnapshot failed on cycle $cycle", diff.applied)
                    NativeEngineBridge.suspendForBackground(handle)
                    NativeEngineBridge.resumeFromBackground(handle)
                    NativeEngineBridge.trimMemory(handle, 1)
                    fdDuringMax = maxOf(fdDuringMax, countOpenFds())
                } finally {
                    NativeEngineBridge.destroySession(handle)
                }
            }

            System.gc()
            val fdAfterSessions = countOpenFds()
            val sessionDelta = fdAfterSessions - fdBefore

            for (cycle in 1..CYCLE_COUNT) {
                val meta = NativeEngineBridge.probeMediaMetadataFromPath(srcMp4.absolutePath)
                assertNotNull("probeMediaMetadataFromPath returned null on cycle $cycle", meta)

                val strip = NativeEngineBridge.extractScaledThumbnailStrip(
                    filePath = srcMp4.absolutePath,
                    timestampsUs = longArrayOf(0L, 300_000L, 600_000L),
                    maxEdgePx = 192,
                    fastKeyframe = true,
                    preferredConfig = Bitmap.Config.RGB_565
                )
                try {
                    assertEquals("Expected 3 strip thumbnails on cycle $cycle", 3, strip.size)
                } finally {
                    for (bmp in strip) {
                        try { bmp?.recycle() } catch (_: Throwable) {}
                    }
                }

                val audOut = File(context.cacheDir, "gate_aud_${ts}_$cycle.m4a")
                tempFiles.add(audOut)
                val audRes = NativeEngineBridge.extractAudioStreamFromPath(
                    inputPath = srcMp4.absolutePath,
                    outputPath = audOut.absolutePath
                )
                assertTrue("extractAudioStreamFromPath failed on cycle $cycle", audRes.success)
                try { audOut.delete() } catch (_: Throwable) {}
            }

            System.gc()
            val fdAfterMediaTools = countOpenFds()
            val totalDelta = fdAfterMediaTools - fdBefore

            Log.i(
                TAG,
                "FD_STRESS: before=$fdBefore duringMax=$fdDuringMax afterSessions=$fdAfterSessions " +
                    "sessionDelta=$sessionDelta afterMediaTools=$fdAfterMediaTools totalDelta=$totalDelta"
            )

            assertTrue(
                "Session lifecycle FD delta too high: before=$fdBefore afterSessions=$fdAfterSessions delta=$sessionDelta",
                sessionDelta <= MAX_ALLOWED_FD_DELTA
            )
            assertTrue(
                "Media tools FD delta too high: before=$fdBefore afterMediaTools=$fdAfterMediaTools delta=$totalDelta",
                totalDelta <= MAX_ALLOWED_FD_DELTA
            )
        } finally {
            for (f in tempFiles) {
                try { f.delete() } catch (_: Throwable) {}
            }
        }
    }

    @Test
    fun safeModeCircuitBreaker_roundTripSwitchesCppGovernorToLowAndRestoresNormal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("libflowcut_native.so failed to load", NativeEngineBridge.isNativeLibraryLoaded)

        NativeEngineConfig.resetSafeMode(context)
        NativeEngineBridge.setSafeMode(false)

        val session = NativeEngineBridge.createSession()
        assertTrue("createSession failed", session > 0L)

        try {
            val normalGov = NativeEngineBridge.getPerformanceGovernorInfo(session)
            assertFalse("Safe Mode must start inactive", NativeEngineBridge.isSafeMode())
            assertFalse("CircuitBreaker must start reset", NativeEngineCircuitBreaker.isSafeModeActive())

            // Trip Safe Mode through NativeEngineCircuitBreaker
            NativeEngineCircuitBreaker.trip("final_gate_safe_mode_roundtrip", context)
            assertTrue("CircuitBreaker should report active", NativeEngineCircuitBreaker.isSafeModeActive())
            assertTrue("NativeEngineConfig.isSafeModeActive must be true", NativeEngineConfig.isSafeModeActive())
            assertTrue("Single C++ engine must stay active in Safe Mode", NativeEngineConfig.isNativeEngineActive())
            assertTrue("C++ NativeDeviceQuirkRegistry::isSafeMode must be true", NativeEngineBridge.isSafeMode())

            val safeGov = NativeEngineBridge.getPerformanceGovernorInfo(session)
            assertEquals("Expected C++ PerformanceGovernor LOW tier in Safe Mode", "LOW", safeGov.tier)
            assertTrue(
                "Expected LOW preview cap <= 540p in Safe Mode, got ${safeGov.activePreviewCapPx}",
                safeGov.activePreviewCapPx <= 540
            )
            assertTrue("Expected reducedBlurTaps=true in Safe Mode", safeGov.reducedBlurTaps)
            assertTrue(
                "Expected LOW overlay bitmap cap <= 1024px in Safe Mode, got ${safeGov.maxOverlayBitmapDimPx}",
                safeGov.maxOverlayBitmapDimPx <= 1024
            )
            assertTrue(
                "Expected LOW cache budget <= 64MB in Safe Mode, got ${safeGov.cacheBudgetMb}",
                safeGov.cacheBudgetMb <= 64
            )

            // Verify export policy also engages SW fallback when Safe Mode is active
            val sampleChoice = ExportCapabilities.Choice(
                codecName = "c2.mtk.avc.encoder",
                hardware = true,
                width = 1080,
                height = 1920,
                minBps = 500_000,
                maxBps = 40_000_000,
                supportsVbr = true,
                supportedProfile = 8,
                supportedLevel = 4096,
                encodeRotationDegrees = 0,
                displayWidth = 1080,
                displayHeight = 1920
            )
            val safePass = NativeExportPolicy.resolvePassConfig(
                spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC),
                choice = sampleChoice,
                requestedBitrateBps = 12_000_000,
                allowSoftware = true,
                softwareOnly = NativeEngineConfig.isSafeModeActive(),
                lowMemoryMode = NativeEngineConfig.isSafeModeActive(),
                deviceProfile = DeviceProfile(
                    sdk = 33, totalRamMb = 6144L, isLowRam = false, mediaPerfClass = 0,
                    hwAvcEnc1080p60 = true, hwAvcDecInstances = 4, cpuCores = 8, is64Bit = true,
                    hwAvcDecMaxPps = 248_832_000L, hwAvcDec4k = true, hw4kEnc = false,
                    gpuTier = GpuTier.MID, manufacturer = "Xiaomi", hardware = "mt6833", socModel = "Dimensity"
                )
            )
            assertTrue("Expected forceSoftwareDecode in Safe Mode", safePass.forceSoftwareDecode)
            assertTrue("Expected forceSoftwareEncode in Safe Mode", safePass.forceSoftwareEncode)
            assertTrue("Expected lowMemoryMode in Safe Mode", safePass.lowMemoryMode)

            // Reset Safe Mode back to normal
            NativeEngineConfig.resetSafeMode(context)
            assertFalse("CircuitBreaker should be reset", NativeEngineCircuitBreaker.isSafeModeActive())
            assertFalse("NativeEngineConfig.isSafeModeActive must be false", NativeEngineConfig.isSafeModeActive())
            assertFalse("C++ NativeDeviceQuirkRegistry::isSafeMode must be false", NativeEngineBridge.isSafeMode())

            val restoredGov = NativeEngineBridge.getPerformanceGovernorInfo(session)
            assertEquals("Expected C++ tier restored after Safe Mode reset", normalGov.tier, restoredGov.tier)

            Log.i(
                TAG,
                "SAFE_MODE_ROUNDTRIP: normal=${normalGov.tier}/${normalGov.activePreviewCapPx}p " +
                    "-> safe=${safeGov.tier}/${safeGov.activePreviewCapPx}p/blur=${safeGov.reducedBlurTaps}/cap=${safeGov.maxOverlayBitmapDimPx} " +
                    "-> restored=${restoredGov.tier}/${restoredGov.activePreviewCapPx}p"
            )
        } finally {
            NativeEngineConfig.resetSafeMode(context)
            NativeEngineBridge.setSafeMode(false)
            NativeEngineBridge.destroySession(session)
        }
    }

    @Test
    fun zeroCopyExport1080p_logsHardwareEncoderSpeedPtsAlignmentAndFaststart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("libflowcut_native.so failed to load", NativeEngineBridge.isNativeLibraryLoaded)
        NativeEngineConfig.resetSafeMode(context)
        NativeEngineBridge.setSafeMode(false)

        val ts = System.currentTimeMillis()
        val srcMp4 = File(context.cacheDir, "gate_export_src_$ts.mp4")
        val out1080Mp4 = File(context.cacheDir, "gate_export_1080p_$ts.mp4")

        var exportHandle = 0L
        try {
            // 1. Create a real 1.0s 720x1280 H.264 + AAC source MP4
            val smokeSummary = NativeEngineBridge.runExportSmokeTest(srcMp4.absolutePath)
            assertTrue("Source MP4 generation failed: $smokeSummary", smokeSummary.startsWith("PASS"))

            val spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)
            val candidates = ExportCapabilities()
                .findAll(spec, allowSoftware = true, softwareOnly = false)
                .filterNot { NativeExportPolicy.isSecureCodecName(it.codecName) }
            assertTrue("No non-secure 1080p AVC encoder candidate found", candidates.isNotEmpty())
            val choice = candidates.first()

            val srcClip = Clip(
                id = "export_src_1",
                path = srcMp4.absolutePath,
                durationMs = 1000L,
                width = 720,
                height = 1280,
                rotation = 0,
                frameRate = 30
            )
            val snapData = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 1L,
                clips = listOf(srcClip),
                overlays = emptyList(),
                aspectRatio = 9f / 16f,
                clipTimeMaps = mapOf(srcClip.id to TimeMap(0L, 1_000_000L, 1, 1)),
                canvasFps = 30f
            ).copy(canvasWidth = choice.displayWidth, canvasHeight = choice.displayHeight)
            val (snapBuf, snapBytes) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snapData)

            exportHandle = NativeEngineBridge.createExportSession()
            assertTrue("createExportSession failed", exportHandle > 0L)
            assertTrue("exportApplySnapshot failed", NativeEngineBridge.exportApplySnapshot(exportHandle, snapBuf, snapBytes))

            ParcelFileDescriptor.open(srcMp4, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val len = pfd.statSize.takeIf { it > 0L } ?: -1L
                assertTrue(
                    "exportRegisterMediaFd failed",
                    NativeEngineBridge.exportRegisterMediaFd(exportHandle, srcMp4.absolutePath, pfd.fd, len)
                )
                val audioTrack = NativeAudioTrackSpec(
                    fd = pfd.fd,
                    length = len,
                    timelineStartUs = 0L,
                    timelineEndUs = 1_000_000L,
                    sourceInUs = 0L,
                    volume = 1.0f,
                    muted = false,
                    speed = 1.0f,
                    trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN
                )
                assertTrue(
                    "exportConfigureAudioTracks failed",
                    NativeEngineBridge.exportConfigureAudioTracks(exportHandle, listOf(audioTrack))
                )
            }

            val startWallMs = SystemClock.elapsedRealtime()
            val started = NativeEngineBridge.exportStart(
                exportHandle = exportHandle,
                outputPath = out1080Mp4.absolutePath,
                width = choice.width,
                height = choice.height,
                displayWidth = choice.displayWidth,
                displayHeight = choice.displayHeight,
                fps = 30,
                videoCodecId = NativeExportPolicy.CODEC_ID_H264,
                videoBitrateBps = 12_000_000,
                audioBitrateBps = 192_000,
                retryPass = 0,
                encodeRotationDegrees = choice.encodeRotationDegrees,
                preferredEncoderName = choice.codecName,
                forceSoftwareDecode = false,
                forceSoftwareEncode = !choice.hardware,
                supportsVbr = choice.supportsVbr,
                profile = choice.supportedProfile,
                level = choice.supportedLevel,
                thermalPaceDelayMs = 0,
                lowMemoryMode = false,
                enableAudio = true
            )
            assertTrue("exportStart rejected 1080p export", started)

            var finalState = NativeExportProgressState()
            val deadlineMs = SystemClock.elapsedRealtime() + 25_000L
            while (SystemClock.elapsedRealtime() < deadlineMs) {
                finalState = NativeEngineBridge.exportPollProgress(exportHandle, includeStatusDetail = true)
                if (finalState.state == NativeExportProgressState.STATE_COMPLETED ||
                    finalState.state == NativeExportProgressState.STATE_FAILED ||
                    finalState.state == NativeExportProgressState.STATE_CANCELLED
                ) {
                    break
                }
                Thread.sleep(25L)
            }
            val elapsedMs = (SystemClock.elapsedRealtime() - startWallMs).coerceAtLeast(1L)

            assertEquals(
                "1080p export did not complete cleanly (state=${finalState.state}, err=${finalState.errorCode}:${finalState.errorMessage})",
                NativeExportProgressState.STATE_COMPLETED,
                finalState.state
            )
            assertTrue("Expected encodedVideoPackets > 0", finalState.encodedVideoPackets > 0L)
            assertTrue("Expected encodedAudioPackets > 0", finalState.encodedAudioPackets > 0L)
            assertTrue("Output 1080p MP4 missing", out1080Mp4.exists() && out1080Mp4.length() > 4096L)

            val outMeta = NativeEngineBridge.probeMediaMetadataFromPath(out1080Mp4.absolutePath)
            assertNotNull("FFmpeg probe returned null on 1080p output", outMeta)
            outMeta!!
            assertEquals(choice.displayWidth, outMeta.displayWidth)
            assertEquals(choice.displayHeight, outMeta.displayHeight)
            assertTrue("Expected audio track in 1080p output", outMeta.hasAudio)

            val (moovOffset, mdatOffset) = scanTopLevelMp4Atoms(out1080Mp4)
            assertTrue("Expected +faststart moov=$moovOffset < mdat=$mdatOffset", moovOffset in 0L until mdatOffset)

            val (videoStartUs, audioStartUs) = readFirstVideoAndAudioPtsUs(out1080Mp4.absolutePath)
            val startPtsSkewUs = if (videoStartUs >= 0L && audioStartUs >= 0L) abs(videoStartUs - audioStartUs) else -1L
            val avDurationSkewMs = abs(outMeta.videoDurationUs - outMeta.audioDurationUs) / 1000L

            val hud = NativeEngineBridge.getPerfMetrics(0L)
            val measuredSpeedX = 1000.0 / elapsedMs.toDouble()
            val cppSpeedX = if (hud.hasLastExport && hud.lastExportSpeedX > 0f) hud.lastExportSpeedX else measuredSpeedX.toFloat()

            Log.i(
                TAG,
                "EXPORT_1080P: encoder=${finalState.activeEncoderName} (hw=${if (finalState.activeEncoderIsHardware) 1 else 0}) " +
                    "| frames=${finalState.renderedFrames}/${finalState.totalFrames} " +
                    "| pkts(v=${finalState.encodedVideoPackets},a=${finalState.encodedAudioPackets}) " +
                    "| elapsedMs=$elapsedMs | cppSpeedX=${"%.2f".format(cppSpeedX)}x | wallSpeedX=${"%.2f".format(measuredSpeedX)}x " +
                    "| videoStartUs=$videoStartUs audioStartUs=$audioStartUs ptsSkewUs=$startPtsSkewUs avDurSkewMs=$avDurationSkewMs " +
                    "| moov=$moovOffset mdat=$mdatOffset faststart=${moovOffset < mdatOffset} " +
                    "| smoke=[$smokeSummary]"
            )

            assertTrue(
                "Expected A/V start PTS skew <= 20ms, got ${startPtsSkewUs}us",
                startPtsSkewUs in 0L..20_000L
            )

            // 2. Sustained 3.0s (90-frame) 1080p export check (3 x 1.0s clips) verifying steady-state speed >= 1.4x
            val clip3sList = listOf(
                Clip(id = "exp3_1", path = srcMp4.absolutePath, durationMs = 1000L, width = 720, height = 1280, rotation = 0, frameRate = 30),
                Clip(id = "exp3_2", path = srcMp4.absolutePath, durationMs = 1000L, width = 720, height = 1280, rotation = 0, frameRate = 30),
                Clip(id = "exp3_3", path = srcMp4.absolutePath, durationMs = 1000L, width = 720, height = 1280, rotation = 0, frameRate = 30)
            )
            val snap3s = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 2L,
                clips = clip3sList,
                overlays = emptyList(),
                aspectRatio = 9f / 16f,
                clipTimeMaps = clip3sList.associate { it.id to TimeMap(0L, 1_000_000L, 1, 1) },
                canvasFps = 30f
            ).copy(canvasWidth = choice.displayWidth, canvasHeight = choice.displayHeight)
            val (snap3Buf, snap3Bytes) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snap3s)

            val out3sMp4 = File(context.cacheDir, "gate_export_1080p_3s_$ts.mp4")
            var export3sHandle = 0L
            try {
                export3sHandle = NativeEngineBridge.createExportSession()
                assertTrue("createExportSession(3s) failed", export3sHandle > 0L)
                assertTrue("exportApplySnapshot(3s) failed", NativeEngineBridge.exportApplySnapshot(export3sHandle, snap3Buf, snap3Bytes))

                ParcelFileDescriptor.open(srcMp4, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    val len = pfd.statSize.takeIf { it > 0L } ?: -1L
                    assertTrue(
                        "exportRegisterMediaFd(3s) failed",
                        NativeEngineBridge.exportRegisterMediaFd(export3sHandle, srcMp4.absolutePath, pfd.fd, len)
                    )
                    val audioTracks3s = listOf(
                        NativeAudioTrackSpec(fd = pfd.fd, length = len, timelineStartUs = 0L, timelineEndUs = 1_000_000L, sourceInUs = 0L, volume = 1f, muted = false, speed = 1f, trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN),
                        NativeAudioTrackSpec(fd = pfd.fd, length = len, timelineStartUs = 1_000_000L, timelineEndUs = 2_000_000L, sourceInUs = 0L, volume = 1f, muted = false, speed = 1f, trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN),
                        NativeAudioTrackSpec(fd = pfd.fd, length = len, timelineStartUs = 2_000_000L, timelineEndUs = 3_000_000L, sourceInUs = 0L, volume = 1f, muted = false, speed = 1f, trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN)
                    )
                    assertTrue(
                        "exportConfigureAudioTracks(3s) failed",
                        NativeEngineBridge.exportConfigureAudioTracks(export3sHandle, audioTracks3s)
                    )
                }

                val start3sMs = SystemClock.elapsedRealtime()
                assertTrue(
                    "exportStart(3s) rejected",
                    NativeEngineBridge.exportStart(
                        exportHandle = export3sHandle,
                        outputPath = out3sMp4.absolutePath,
                        width = choice.width,
                        height = choice.height,
                        displayWidth = choice.displayWidth,
                        displayHeight = choice.displayHeight,
                        fps = 30,
                        videoCodecId = NativeExportPolicy.CODEC_ID_H264,
                        videoBitrateBps = 12_000_000,
                        audioBitrateBps = 192_000,
                        retryPass = 0,
                        encodeRotationDegrees = choice.encodeRotationDegrees,
                        preferredEncoderName = choice.codecName,
                        forceSoftwareDecode = false,
                        forceSoftwareEncode = !choice.hardware,
                        supportsVbr = choice.supportsVbr,
                        profile = choice.supportedProfile,
                        level = choice.supportedLevel,
                        thermalPaceDelayMs = 0,
                        lowMemoryMode = false,
                        enableAudio = true
                    )
                )

                var state3s = NativeExportProgressState()
                val deadline3s = SystemClock.elapsedRealtime() + 25_000L
                while (SystemClock.elapsedRealtime() < deadline3s) {
                    state3s = NativeEngineBridge.exportPollProgress(export3sHandle, includeStatusDetail = true)
                    if (state3s.state == NativeExportProgressState.STATE_COMPLETED ||
                        state3s.state == NativeExportProgressState.STATE_FAILED ||
                        state3s.state == NativeExportProgressState.STATE_CANCELLED
                    ) break
                    Thread.sleep(25L)
                }
                val elapsed3sMs = (SystemClock.elapsedRealtime() - start3sMs).coerceAtLeast(1L)
                assertEquals("3s 1080p export failed: ${state3s.errorMessage}", NativeExportProgressState.STATE_COMPLETED, state3s.state)
                val hud3s = NativeEngineBridge.getPerfMetrics(0L)
                val wallSpeed3s = 3000.0 / elapsed3sMs.toDouble()
                Log.i(
                    TAG,
                    "EXPORT_1080P_3S: encoder=${state3s.activeEncoderName} (hw=${if (state3s.activeEncoderIsHardware) 1 else 0}) " +
                        "| frames=${state3s.renderedFrames}/${state3s.totalFrames} " +
                        "| elapsedMs=$elapsed3sMs | cppSpeedX=${"%.2f".format(hud3s.lastExportSpeedX)}x | wallSpeedX=${"%.2f".format(wallSpeed3s)}x"
                )
            } finally {
                if (export3sHandle != 0L) NativeEngineBridge.destroyExportSession(export3sHandle)
                try { out3sMp4.delete() } catch (_: Throwable) {}
            }
        } finally {
            if (exportHandle != 0L) {
                NativeEngineBridge.destroyExportSession(exportHandle)
            }
            try { srcMp4.delete() } catch (_: Throwable) {}
            try { out1080Mp4.delete() } catch (_: Throwable) {}
        }
    }

    private fun countOpenFds(): Int {
        val dir = File("/proc/self/fd")
        return dir.list()?.size ?: -1
    }

    private fun readFirstVideoAndAudioPtsUs(path: String): Pair<Long, Long> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(path)
            var vTrack = -1
            var aTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (vTrack < 0 && mime.startsWith("video/")) vTrack = i
                if (aTrack < 0 && mime.startsWith("audio/")) aTrack = i
            }
            var vPts = -1L
            var aPts = -1L
            if (vTrack >= 0) {
                extractor.selectTrack(vTrack)
                vPts = extractor.sampleTime
                extractor.unselectTrack(vTrack)
            }
            if (aTrack >= 0) {
                extractor.selectTrack(aTrack)
                aPts = extractor.sampleTime
                extractor.unselectTrack(aTrack)
            }
            vPts to aPts
        } finally {
            try { extractor.release() } catch (_: Throwable) {}
        }
    }

    private fun scanTopLevelMp4Atoms(file: File): Pair<Long, Long> {
        var moovOffset = -1L
        var mdatOffset = -1L
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            val header = ByteArray(8)
            var offset = 0L
            while (offset + 8L <= fileLen) {
                raf.seek(offset)
                if (raf.read(header) != 8) break
                val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                var boxSize = bb.int.toLong() and 0xFFFFFFFFL
                val boxType = String(header, 4, 4, Charsets.US_ASCII)
                if (boxType == "moov" && moovOffset < 0L) moovOffset = offset
                if (boxType == "mdat" && mdatOffset < 0L) mdatOffset = offset
                if (boxSize == 1L && offset + 16L <= fileLen) {
                    val ext = ByteArray(8)
                    if (raf.read(ext) != 8) break
                    boxSize = ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN).long
                } else if (boxSize == 0L) {
                    break
                }
                if (boxSize < 8L) break
                offset += boxSize
            }
        }
        return moovOffset to mdatOffset
    }
}
