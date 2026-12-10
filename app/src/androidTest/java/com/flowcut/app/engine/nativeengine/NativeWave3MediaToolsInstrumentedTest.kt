package com.flowcut.app.engine.nativeengine

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportVerifier
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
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

/**
 * Real-device Android instrumented test for Wave 3 C++ FFmpeg media tools:
 * 1. `NativeThumbnailExtractor`: single-frame (`ARGB_8888` + `RGB_565`) and single-demuxer batch
 *    strip extraction producing non-black, aspect-preserving bitmaps.
 * 2. `NativeFfmpegRemuxer`: lossless trimmed MP4 remux (`+faststart`) and lossless Video-to-Audio
 *    `.m4a` stream extraction smaller than the source MP4.
 * 3. `ExportVerifier`: verified end-to-end via C++ `NativeMetadataProbe` when Native mode is active.
 */
@RunWith(AndroidJUnit4::class)
class NativeWave3MediaToolsInstrumentedTest {

    @Test
    fun wave3NativeTools_thumbnailsRemuxAudioExtractAndExportVerifier_succeedEndToEnd() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("libflowcut_native.so failed to load", NativeEngineBridge.isNativeLibraryLoaded)

        val ts = System.currentTimeMillis()
        val srcMp4 = File(context.cacheDir, "wave3_src_$ts.mp4")
        val trimmedMp4 = File(context.cacheDir, "wave3_trim_$ts.mp4")
        val extractedM4a = File(context.cacheDir, "wave3_audio_$ts.m4a")

        val prevNativeEnabled = NativeEngineConfig.isNativeEngineEnabled(context)
        try {
            // 0. Generate a real 1.0s 720x1280 @ 30fps H.264 + 440Hz AAC synthetic MP4
            val smokeSummary = NativeEngineBridge.runExportSmokeTest(srcMp4.absolutePath)
            assertTrue("Synthetic export smoke test failed: $smokeSummary", smokeSummary.startsWith("PASS"))
            assertTrue("Synthetic MP4 missing", srcMp4.exists() && srcMp4.length() > 4096L)

            // 1. Single-frame thumbnail extraction (ARGB_8888 & RGB_565)
            val argbBmp = Bitmap.createBitmap(144, 256, Bitmap.Config.ARGB_8888)
            val rgb565Bmp = Bitmap.createBitmap(144, 256, Bitmap.Config.RGB_565)
            try {
                assertTrue(
                    "ARGB_8888 accurate frame extract failed",
                    NativeEngineBridge.extractFrameToBitmap(
                        filePath = srcMp4.absolutePath,
                        timeUs = 350_000L,
                        targetBitmap = argbBmp,
                        fastKeyframe = false
                    )
                )
                assertTrue("ARGB_8888 frame should contain non-black pixels", hasNonBlackPixels(argbBmp))

                assertTrue(
                    "RGB_565 keyframe extract failed",
                    NativeEngineBridge.extractFrameToBitmap(
                        filePath = srcMp4.absolutePath,
                        timeUs = 0L,
                        targetBitmap = rgb565Bmp,
                        fastKeyframe = true
                    )
                )
                assertTrue("RGB_565 frame should contain non-black pixels", hasNonBlackPixels(rgb565Bmp))
            } finally {
                argbBmp.recycle()
                rgb565Bmp.recycle()
            }

            // 2. Single-demuxer batch thumbnail strip extraction
            val stripTimes = longArrayOf(0L, 250_000L, 500_000L, 750_000L)
            val stripBitmaps = NativeEngineBridge.extractScaledThumbnailStrip(
                filePath = srcMp4.absolutePath,
                timestampsUs = stripTimes,
                maxEdgePx = 256,
                fastKeyframe = true,
                preferredConfig = Bitmap.Config.RGB_565
            )
            try {
                assertEquals("Expected 4 strip bitmaps", 4, stripBitmaps.size)
                for ((idx, bmp) in stripBitmaps.withIndex()) {
                    assertNotNull("Strip bitmap[$idx] was null", bmp)
                    bmp!!
                    assertTrue("Strip bitmap[$idx] exceeds 256px cap", maxOf(bmp.width, bmp.height) <= 256)
                    assertTrue("Strip bitmap[$idx] is all black", hasNonBlackPixels(bmp))
                }
            } finally {
                for (b in stripBitmaps) {
                    try { b?.recycle() } catch (_: Throwable) {}
                }
            }

            // 3. Lossless FFmpeg trimmed MP4 remux (+faststart)
            val remuxRes = NativeEngineBridge.remuxTrimmedMp4FromPath(
                inputPath = srcMp4.absolutePath,
                outputPath = trimmedMp4.absolutePath,
                startUs = 0L,
                endUs = 600_000L,
                orientationHint = 0,
                includeAudio = true
            )
            assertTrue("FFmpeg trimmed remux failed", remuxRes.success)
            assertTrue("Expected video packets written > 0", remuxRes.videoPacketsWritten > 0L)
            assertTrue("Trimmed MP4 missing", trimmedMp4.exists() && trimmedMp4.length() > 1024L)
            val trimMeta = NativeEngineBridge.probeMediaMetadataFromPath(trimmedMp4.absolutePath)
            assertNotNull("FFmpeg probe failed on trimmed MP4", trimMeta)
            trimMeta!!
            assertTrue("Trimmed MP4 must have video", trimMeta.hasVideo)
            assertEquals(720, trimMeta.displayWidth)
            assertEquals(1280, trimMeta.displayHeight)
            val (moovOff, mdatOff) = scanTopLevelMp4Atoms(trimmedMp4)
            assertTrue("Trimmed MP4 must be +faststart (moov=$moovOff < mdat=$mdatOff)", moovOff in 0 until mdatOff)

            // 4. Lossless Video-to-Audio .m4a stream extraction
            val audioRes = NativeEngineBridge.extractAudioStreamFromPath(
                inputPath = srcMp4.absolutePath,
                outputPath = extractedM4a.absolutePath
            )
            assertTrue("FFmpeg audio extraction failed", audioRes.success)
            assertTrue("Expected audio packets written > 0", audioRes.audioPacketsWritten > 0L)
            assertTrue("Extracted .m4a missing", extractedM4a.exists() && extractedM4a.length() > 512L)
            assertTrue(
                "Extracted audio (${extractedM4a.length()}B) should be smaller than source MP4 (${srcMp4.length()}B)",
                extractedM4a.length() < srcMp4.length()
            )
            val audioMeta = NativeEngineBridge.probeMediaMetadataFromPath(extractedM4a.absolutePath)
            assertNotNull("FFmpeg probe failed on extracted .m4a", audioMeta)
            audioMeta!!
            assertTrue("Extracted .m4a must contain audio track", audioMeta.hasAudio)
            assertFalse("Extracted .m4a must NOT contain video track", audioMeta.hasVideo)
            assertEquals(48_000, audioMeta.audioSampleRate)

            // 5. ExportVerifier via NativeMetadataProbe in Native mode
            NativeEngineConfig.setNativeEngineEnabled(context, true)
            val verifyRes = ExportVerifier.verifyFile(
                file = srcMp4,
                requestedSpec = OutputSpec(
                    aspect = Aspect.R9_16,
                    shortSide = 720,
                    fps = 30,
                    quality = Quality.HIGH,
                    codec = OutCodec.AVC
                ),
                expectedWidth = 720,
                expectedHeight = 1280,
                codecName = "video/avc",
                isHardwareEncoded = true,
                expectAudioTrack = true
            )
            assertTrue(
                "ExportVerifier failed via NativeMetadataProbe: ${verifyRes.failureReason}",
                verifyRes.passed
            )
            assertEquals(720, verifyRes.actualWidth)
            assertEquals(1280, verifyRes.actualHeight)
            assertTrue(verifyRes.hasAudioTrack)
        } finally {
            NativeEngineConfig.setNativeEngineEnabled(context, prevNativeEnabled)
            try { srcMp4.delete() } catch (_: Throwable) {}
            try { trimmedMp4.delete() } catch (_: Throwable) {}
            try { extractedM4a.delete() } catch (_: Throwable) {}
        }
    }

    private fun hasNonBlackPixels(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return false
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = bmp.getPixel(x, y)
                if (Color.red(c) > 8 || Color.green(c) > 8 || Color.blue(c) > 8) {
                    return true
                }
                x += stepX
            }
            y += stepY
        }
        return false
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
