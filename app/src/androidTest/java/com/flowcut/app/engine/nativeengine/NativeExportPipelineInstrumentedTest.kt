package com.flowcut.app.engine.nativeengine

import android.media.MediaMetadataRetriever
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Real-device Android instrumented test for Phase 4 Native C++ Offline Export Pipeline.
 *
 * Executes a real end-to-end 1.0s 720x1280 @ 30fps export entirely inside C++
 * (`NativeGlCompositor` -> `AMediaCodec` H.264 surface encoder + `NativeOfflineAudioEncoder`
 * 440Hz AAC -> `NativeFfmpegMp4Muxer` `+faststart`), then validates the produced MP4 with BOTH:
 * 1. Native FFmpeg `libavformat` metadata probe (`NativeEngineBridge.probeMediaMetadataFromPath`)
 * 2. Android platform `MediaMetadataRetriever`
 * 3. Direct ISO BMFF atom scan confirming `moov` appears before `mdat` (`+faststart`)
 */
@RunWith(AndroidJUnit4::class)
class NativeExportPipelineInstrumentedTest {

    @Test
    fun syntheticNativeExport_producesValidPlayableFaststartMp4WithVideoAndAudio() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("libflowcut_native.so failed to load", NativeEngineBridge.isNativeLibraryLoaded)

        val outFile = File(context.cacheDir, "phase4_smoke_${System.currentTimeMillis()}.mp4")
        try {
            val summary = NativeEngineBridge.runExportSmokeTest(outFile.absolutePath)
            assertTrue("Expected PASS from native export smoke test, got: $summary", summary.startsWith("PASS"))
            assertTrue("Output MP4 missing: ${outFile.absolutePath}", outFile.exists())
            assertTrue("Output MP4 too small (${outFile.length()} bytes)", outFile.length() > 4096L)

            // 1. Validate with native FFmpeg libavformat metadata probe
            val ffMeta = NativeEngineBridge.probeMediaMetadataFromPath(outFile.absolutePath)
            assertNotNull("FFmpeg probe returned null for ${outFile.absolutePath}", ffMeta)
            ffMeta!!
            assertTrue("Expected FFmpeg displayWidth=720, got ${ffMeta.displayWidth}", ffMeta.displayWidth == 720)
            assertTrue("Expected FFmpeg displayHeight=1280, got ${ffMeta.displayHeight}", ffMeta.displayHeight == 1280)
            assertTrue(
                "Expected duration ~1000ms, got ${ffMeta.durationUs}us",
                ffMeta.durationUs in 750_000L..1_400_000L
            )
            assertTrue("Expected AAC audio track in exported MP4", ffMeta.hasAudio)
            assertTrue("Expected 48kHz audio sample rate, got ${ffMeta.audioSampleRate}", ffMeta.audioSampleRate == 48_000)

            // 2. Validate with Android platform MediaMetadataRetriever
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(outFile.absolutePath)
                val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)

                val dispW = if (rot == 90 || rot == 270) h else w
                val dispH = if (rot == 90 || rot == 270) w else h
                Log.i(
                    "FlowCutPhase5Test",
                    "MMR disp=${dispW}x${dispH} rot=$rot durMs=$durMs hasVideo=$hasVideo hasAudio=$hasAudio " +
                        "mime=${retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)}"
                )
                assertTrue("Expected Android display 720x1280, got ${dispW}x${dispH}", dispW == 720 && dispH == 1280)
                assertTrue("Expected Android duration ~1000ms, got ${durMs}ms", durMs in 750L..1400L)
                assertTrue("Expected HAS_VIDEO=yes, got $hasVideo", hasVideo == "yes")
                assertTrue("Expected HAS_AUDIO=yes, got $hasAudio", hasAudio == "yes")
            } finally {
                try { retriever.release() } catch (_: Throwable) {}
            }

            // 3. Verify ISO BMFF +faststart layout (moov atom offset < mdat atom offset)
            val (moovOffset, mdatOffset) = scanTopLevelMp4Atoms(outFile)
            val hudMetrics = NativeEngineBridge.getPerfMetrics(0L)
            Log.i(
                "FlowCutPhase5Test",
                "ExportSmokeSummary=$summary | fileBytes=${outFile.length()} | " +
                    "ffCodec=${ffMeta.videoCodec} ffDisp=${ffMeta.displayWidth}x${ffMeta.displayHeight} " +
                    "ffDurUs=${ffMeta.durationUs} ffFps=${ffMeta.fps} ffHasAudio=${ffMeta.hasAudio} " +
                    "ffSr=${ffMeta.audioSampleRate} ffCh=${ffMeta.audioChannels} | " +
                    "moov=$moovOffset mdat=$mdatOffset | perfHud=${hudMetrics.governorResolutionLabel()} | ${hudMetrics.lastExportLabel()}"
            )
            assertTrue("Expected valid moov ($moovOffset) and mdat ($mdatOffset) atoms", moovOffset >= 0L && mdatOffset >= 0L)
            assertTrue("Expected +faststart (moov=$moovOffset < mdat=$mdatOffset)", moovOffset < mdatOffset)
            assertTrue("Expected lastExport telemetry recorded in C++", hudMetrics.hasLastExport)
        } finally {
            try { outFile.delete() } catch (_: Throwable) {}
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
