package com.flowcut.app.engine.export

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class ExportVerificationResult(
    val requestedSpec: OutputSpec,
    val expectedWidth: Int,
    val expectedHeight: Int,
    val actualWidth: Int,
    val actualHeight: Int,
    val actualFps: Double,
    val videoSampleCount: Int,
    val fileSizeBytes: Long,
    val codecName: String,
    val isHardwareEncoded: Boolean,
    val passed: Boolean,
    val failureReason: String? = null,
    val hasAudioTrack: Boolean = true,
    val audioSampleCount: Int = 0,
    val videoDurationMs: Long = 0L,
    val audioDurationMs: Long = 0L,
    val avSyncDriftMs: Long = 0L
) {
    fun summaryLabel(): String {
        val fpsRounded = if (actualFps > 0.0) actualFps.roundToInt() else requestedSpec.fps
        val mode = if (isHardwareEncoded) "HW" else "SW"
        val syncTag = if (hasAudioTrack && audioSampleCount > 0) " · A/V Sync OK" else ""
        return "Verified ${actualWidth}×${actualHeight} · ${fpsRounded} FPS ($mode)$syncTag"
    }
}

class ExportVerificationException(
    val result: ExportVerificationResult
) : IllegalStateException(
    result.failureReason
        ?: "Export output verification failed for ${Resolutions.label(result.requestedSpec.shortSide)} ${result.requestedSpec.fps} FPS"
)

/**
 * Verifies that a finalized exported MP4 strictly matches the user-selected Resolution, FPS,
 * audio track integrity, and Audio/Video duration synchronization.
 * Pure metric verification logic is isolated in [verifyMetrics] for deterministic JVM unit testing.
 */
object ExportVerifier {

    private const val MIN_VALID_FILE_BYTES = 1024L
    private const val MAX_ALIGNMENT_DELTA_PX = 16
    private const val MIN_AV_SYNC_TOLERANCE_MS = 350L

    /**
     * Pure-Kotlin verification check against expected resolution, FPS, audio integrity, and A/V sync.
     * Allows standard codec macroblock alignment (<= 16 px) while strictly rejecting any
     * resolution downgrade, frame-rate downgrade, missing expected audio, or severe A/V drift.
     */
    fun verifyMetrics(
        requestedSpec: OutputSpec,
        expectedWidth: Int,
        expectedHeight: Int,
        actualWidth: Int,
        actualHeight: Int,
        actualFps: Double,
        videoSampleCount: Int,
        fileSizeBytes: Long,
        codecName: String = "",
        isHardwareEncoded: Boolean = true,
        expectAudioTrack: Boolean = false,
        hasAudioTrack: Boolean = true,
        audioSampleCount: Int = 0,
        videoDurationMs: Long = 0L,
        audioDurationMs: Long = 0L
    ): ExportVerificationResult {
        val reqLabel = "${Resolutions.label(requestedSpec.shortSide)} (${expectedWidth}×${expectedHeight}) @ ${requestedSpec.fps} FPS"
        val avDriftMs = if (hasAudioTrack && videoDurationMs > 0L && audioDurationMs > 0L) {
            abs(videoDurationMs - audioDurationMs)
        } else {
            0L
        }

        fun fail(reason: String) = ExportVerificationResult(
            requestedSpec = requestedSpec,
            expectedWidth = expectedWidth,
            expectedHeight = expectedHeight,
            actualWidth = actualWidth,
            actualHeight = actualHeight,
            actualFps = actualFps,
            videoSampleCount = videoSampleCount,
            fileSizeBytes = fileSizeBytes,
            codecName = codecName,
            isHardwareEncoded = isHardwareEncoded,
            passed = false,
            failureReason = reason,
            hasAudioTrack = hasAudioTrack,
            audioSampleCount = audioSampleCount,
            videoDurationMs = videoDurationMs,
            audioDurationMs = audioDurationMs,
            avSyncDriftMs = avDriftMs
        )

        if (fileSizeBytes < MIN_VALID_FILE_BYTES) {
            return fail("Export verification failed for $reqLabel: output file is empty or incomplete ($fileSizeBytes bytes).")
        }

        if (actualWidth <= 0 || actualHeight <= 0) {
            return fail("Export verification failed for $reqLabel: no valid video track found in output file.")
        }

        val reqBase = requestedSpec.size()
        val expectedShort = minOf(reqBase.w, reqBase.h)
        val expectedLong = maxOf(reqBase.w, reqBase.h)
        val actualShort = minOf(actualWidth, actualHeight)
        val actualLong = maxOf(actualWidth, actualHeight)

        val directMatch = abs(actualWidth - expectedWidth) <= MAX_ALIGNMENT_DELTA_PX &&
            abs(actualHeight - expectedHeight) <= MAX_ALIGNMENT_DELTA_PX
        val tierMatch = abs(actualShort - expectedShort) <= MAX_ALIGNMENT_DELTA_PX &&
            abs(actualLong - expectedLong) <= MAX_ALIGNMENT_DELTA_PX

        if (!directMatch || !tierMatch) {
            return fail(
                "Export verification failed: selected ${expectedWidth}×${expectedHeight} " +
                    "(${Resolutions.label(requestedSpec.shortSide)}), but encoder produced ${actualWidth}×${actualHeight}."
            )
        }

        // Verify FPS whenever we have multiple frames or a reported frame rate
        val expectedFps = requestedSpec.fps.toDouble()
        val fpsTolerance = maxOf(2.0, expectedFps * 0.08)
        if (videoSampleCount >= 4 && actualFps > 0.0) {
            if (abs(actualFps - expectedFps) > fpsTolerance) {
                val actualFpsStr = String.format(Locale.US, "%.1f", actualFps)
                return fail(
                    "Export verification failed: selected ${requestedSpec.fps} FPS, " +
                        "but output video was encoded at $actualFpsStr FPS."
                )
            }
        } else if (actualFps > 0.0 && abs(actualFps - expectedFps) > fpsTolerance) {
            val actualFpsStr = String.format(Locale.US, "%.1f", actualFps)
            return fail(
                "Export verification failed: selected ${requestedSpec.fps} FPS, " +
                    "but output video metadata reported $actualFpsStr FPS."
            )
        }

        // Verify Audio track presence and A/V duration synchronization when audio was muxed
        if (expectAudioTrack) {
            if (!hasAudioTrack || audioSampleCount <= 0) {
                return fail(
                    "Export verification failed for $reqLabel: audio track is missing or contains no encoded samples."
                )
            }
            if (videoDurationMs >= 1000L && audioDurationMs > 0L) {
                val syncToleranceMs = maxOf(MIN_AV_SYNC_TOLERANCE_MS, (videoDurationMs * 0.06).toLong())
                if (avDriftMs > syncToleranceMs) {
                    return fail(
                        "Export verification failed: audio/video duration mismatch detected " +
                            "(video=${videoDurationMs}ms, audio=${audioDurationMs}ms, drift=${avDriftMs}ms)."
                    )
                }
            }
        }

        return ExportVerificationResult(
            requestedSpec = requestedSpec,
            expectedWidth = expectedWidth,
            expectedHeight = expectedHeight,
            actualWidth = actualWidth,
            actualHeight = actualHeight,
            actualFps = if (actualFps > 0.0) actualFps else expectedFps,
            videoSampleCount = videoSampleCount,
            fileSizeBytes = fileSizeBytes,
            codecName = codecName,
            isHardwareEncoded = isHardwareEncoded,
            passed = true,
            failureReason = null,
            hasAudioTrack = hasAudioTrack,
            audioSampleCount = audioSampleCount,
            videoDurationMs = videoDurationMs,
            audioDurationMs = audioDurationMs,
            avSyncDriftMs = avDriftMs
        )
    }

    /**
     * Inspects a finalized local MP4 file with [MediaExtractor] (and [MediaMetadataRetriever] fallback)
     * to verify its real encoded dimensions, frame rate, audio track integrity, and A/V sync before
     * publishing to Gallery.
     */
    fun verifyFile(
        file: File,
        requestedSpec: OutputSpec,
        expectedWidth: Int,
        expectedHeight: Int,
        codecName: String,
        isHardwareEncoded: Boolean,
        expectAudioTrack: Boolean = false
    ): ExportVerificationResult {
        val fileSize = if (file.exists()) file.length() else 0L
        if (fileSize < MIN_VALID_FILE_BYTES) {
            return verifyMetrics(
                requestedSpec = requestedSpec,
                expectedWidth = expectedWidth,
                expectedHeight = expectedHeight,
                actualWidth = 0,
                actualHeight = 0,
                actualFps = 0.0,
                videoSampleCount = 0,
                fileSizeBytes = fileSize,
                codecName = codecName,
                isHardwareEncoded = isHardwareEncoded,
                expectAudioTrack = expectAudioTrack,
                hasAudioTrack = false
            )
        }

        // Wave 3: Route post-export verification through C++ FFmpeg NativeMetadataProbe when
        // Native mode is active (zero MediaExtractor/MediaMetadataRetriever overhead or OEM quirks).
        if (com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
            )
        ) {
            val nativeMeta = com.flowcut.app.engine.nativeengine.NativeEngineBridge
                .probeMediaMetadataFromPath(file.absolutePath)
            if (nativeMeta != null && nativeMeta.hasVideo && nativeMeta.displayWidth > 0 && nativeMeta.displayHeight > 0) {
                val effFps = if (nativeMeta.fps > 0.1f) nativeMeta.fps.toDouble() else 0.0
                val vidDurMs = (if (nativeMeta.videoDurationUs > 0L) nativeMeta.videoDurationUs else nativeMeta.durationUs) / 1000L
                val audDurMs = if (nativeMeta.hasAudio) {
                    (if (nativeMeta.audioDurationUs > 0L) nativeMeta.audioDurationUs else nativeMeta.durationUs) / 1000L
                } else {
                    0L
                }
                val estVideoSamples = if (vidDurMs > 0L && effFps > 0.1) {
                    ((vidDurMs.toDouble() / 1000.0) * effFps).roundToInt().coerceAtLeast(1)
                } else {
                    1
                }
                val estAudioSamples = if (nativeMeta.hasAudio && audDurMs > 0L) {
                    (audDurMs.toDouble() / 21.333).roundToInt().coerceAtLeast(1)
                } else if (nativeMeta.hasAudio) {
                    1
                } else {
                    0
                }
                return verifyMetrics(
                    requestedSpec = requestedSpec,
                    expectedWidth = expectedWidth,
                    expectedHeight = expectedHeight,
                    actualWidth = nativeMeta.displayWidth,
                    actualHeight = nativeMeta.displayHeight,
                    actualFps = effFps,
                    videoSampleCount = estVideoSamples,
                    fileSizeBytes = fileSize,
                    codecName = codecName,
                    isHardwareEncoded = isHardwareEncoded,
                    expectAudioTrack = expectAudioTrack,
                    hasAudioTrack = nativeMeta.hasAudio,
                    audioSampleCount = estAudioSamples,
                    videoDurationMs = vidDurMs,
                    audioDurationMs = audDurMs
                )
            }
        }

        var actualWidth = 0
        var actualHeight = 0
        var formatFps = 0.0
        var measuredFps = 0.0
        var sampleCount = 0
        var videoDurationMs = 0L
        var hasAudioTrack = false
        var audioSampleCount = 0
        var audioDurationMs = 0L

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            var videoFormat: MediaFormat? = null
            var audioTrack = -1
            var audioFormat: MediaFormat? = null
            for (t in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(t)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (videoTrack < 0 && mime.startsWith("video/")) {
                    videoTrack = t
                    videoFormat = fmt
                } else if (audioTrack < 0 && mime.startsWith("audio/")) {
                    audioTrack = t
                    audioFormat = fmt
                }
            }

            if (videoTrack >= 0 && videoFormat != null) {
                val rawW = if (videoFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                    videoFormat.getInteger(MediaFormat.KEY_WIDTH)
                } else 0
                val rawH = if (videoFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                    videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
                } else 0
                val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    videoFormat.getInteger(MediaFormat.KEY_ROTATION)
                } else 0
                val cropLeft = if (videoFormat.containsKey("crop-left")) videoFormat.getInteger("crop-left") else null
                val cropRight = if (videoFormat.containsKey("crop-right")) videoFormat.getInteger("crop-right") else null
                val cropTop = if (videoFormat.containsKey("crop-top")) videoFormat.getInteger("crop-top") else null
                val cropBottom = if (videoFormat.containsKey("crop-bottom")) videoFormat.getInteger("crop-bottom") else null
                val (dispW, dispH) = Android16ExportCompat.resolveDisplayDimensions(
                    rawWidth = rawW,
                    rawHeight = rawH,
                    rotationDegrees = rotation,
                    cropLeft = cropLeft,
                    cropRight = cropRight,
                    cropTop = cropTop,
                    cropBottom = cropBottom
                )
                actualWidth = dispW
                actualHeight = dispH

                formatFps = readFrameRateFromFormat(videoFormat)
                val metaVideoDurUs = readDurationUsFromFormat(videoFormat)

                extractor.selectTrack(videoTrack)
                var firstPtsUs = -1L
                var lastPtsUs = -1L
                while (true) {
                    val pts = extractor.sampleTime
                    if (pts < 0L) break
                    if (firstPtsUs < 0L) firstPtsUs = pts
                    if (pts > lastPtsUs) lastPtsUs = pts
                    sampleCount++
                    if (!extractor.advance()) break
                }
                extractor.unselectTrack(videoTrack)

                val spanUs = lastPtsUs - firstPtsUs
                if (sampleCount >= 2 && spanUs > 0L) {
                    measuredFps = ((sampleCount - 1).toDouble() * 1_000_000.0) / spanUs.toDouble()
                    val frameStepUs = (1_000_000L / requestedSpec.fps.coerceAtLeast(1))
                    videoDurationMs = ((spanUs + frameStepUs) / 1000L).coerceAtLeast(1L)
                } else if (metaVideoDurUs > 0L) {
                    videoDurationMs = metaVideoDurUs / 1000L
                }
            }

            if (audioTrack >= 0 && audioFormat != null) {
                hasAudioTrack = true
                val metaAudioDurUs = readDurationUsFromFormat(audioFormat)
                extractor.selectTrack(audioTrack)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                var firstAudioPtsUs = -1L
                var lastAudioPtsUs = -1L
                while (true) {
                    val pts = extractor.sampleTime
                    if (pts < 0L) break
                    if (firstAudioPtsUs < 0L) firstAudioPtsUs = pts
                    if (pts > lastAudioPtsUs) lastAudioPtsUs = pts
                    audioSampleCount++
                    if (!extractor.advance()) break
                }
                extractor.unselectTrack(audioTrack)

                val audioSpanUs = lastAudioPtsUs - firstAudioPtsUs
                audioDurationMs = when {
                    metaAudioDurUs > 0L -> metaAudioDurUs / 1000L
                    audioSampleCount >= 2 && audioSpanUs > 0L -> ((audioSpanUs + 21_333L) / 1000L).coerceAtLeast(1L)
                    else -> 0L
                }
            }
        } catch (_: Throwable) {
            // Fall through to MediaMetadataRetriever fallback below
        } finally {
            try { extractor.release() } catch (_: Throwable) {}
        }

        // Fallback probe with MediaMetadataRetriever if needed
        if (actualWidth <= 0 || actualHeight <= 0 || (measuredFps <= 0.0 && formatFps <= 0.0)) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                if (actualWidth <= 0 || actualHeight <= 0) {
                    val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (rot == 90 || rot == 270) {
                        actualWidth = h
                        actualHeight = w
                    } else {
                        actualWidth = w
                        actualHeight = h
                    }
                }
                if (measuredFps <= 0.0 && formatFps <= 0.0) {
                    val capFps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toDoubleOrNull() ?: 0.0
                    if (capFps > 0.0) {
                        formatFps = capFps
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val frames = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0L
                        val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        if (frames >= 2L && durMs > 0L) {
                            measuredFps = (frames.toDouble() * 1000.0) / durMs.toDouble()
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { retriever.release() } catch (_: Throwable) {}
            }
        }

        val effectiveFps = when {
            measuredFps > 0.0 -> measuredFps
            formatFps > 0.0 -> formatFps
            else -> 0.0
        }

        return verifyMetrics(
            requestedSpec = requestedSpec,
            expectedWidth = expectedWidth,
            expectedHeight = expectedHeight,
            actualWidth = actualWidth,
            actualHeight = actualHeight,
            actualFps = effectiveFps,
            videoSampleCount = sampleCount,
            fileSizeBytes = fileSize,
            codecName = codecName,
            isHardwareEncoded = isHardwareEncoded,
            expectAudioTrack = expectAudioTrack,
            hasAudioTrack = hasAudioTrack,
            audioSampleCount = audioSampleCount,
            videoDurationMs = videoDurationMs,
            audioDurationMs = audioDurationMs
        )
    }

    private fun readFrameRateFromFormat(format: MediaFormat): Double {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0.0
        return try {
            format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
        } catch (_: Throwable) {
            try {
                format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble()
            } catch (_: Throwable) {
                0.0
            }
        }
    }

    private fun readDurationUsFromFormat(format: MediaFormat): Long {
        if (!format.containsKey(MediaFormat.KEY_DURATION)) return 0L
        return try {
            format.getLong(MediaFormat.KEY_DURATION)
        } catch (_: Throwable) {
            0L
        }
    }
}
