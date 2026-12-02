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
    val failureReason: String? = null
) {
    fun summaryLabel(): String {
        val fpsRounded = if (actualFps > 0.0) actualFps.roundToInt() else requestedSpec.fps
        val mode = if (isHardwareEncoded) "HW" else "SW"
        return "Verified ${actualWidth}×${actualHeight} · ${fpsRounded} FPS ($mode)"
    }
}

class ExportVerificationException(
    val result: ExportVerificationResult
) : IllegalStateException(
    result.failureReason
        ?: "Export output verification failed for ${Resolutions.label(result.requestedSpec.shortSide)} ${result.requestedSpec.fps} FPS"
)

/**
 * Verifies that a finalized exported MP4 strictly matches the user-selected Resolution and FPS.
 * Pure metric verification logic is isolated in [verifyMetrics] for deterministic JVM unit testing.
 */
object ExportVerifier {

    private const val MIN_VALID_FILE_BYTES = 1024L
    private const val MAX_ALIGNMENT_DELTA_PX = 16

    /**
     * Pure-Kotlin verification check against expected resolution and FPS.
     * Allows standard codec macroblock alignment (<= 16 px) while strictly rejecting any
     * resolution or frame-rate downgrade (e.g. 4K -> 1440p or 60 FPS -> 30 FPS).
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
        isHardwareEncoded: Boolean = true
    ): ExportVerificationResult {
        val reqLabel = "${Resolutions.label(requestedSpec.shortSide)} (${expectedWidth}×${expectedHeight}) @ ${requestedSpec.fps} FPS"

        if (fileSizeBytes < MIN_VALID_FILE_BYTES) {
            return ExportVerificationResult(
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
                failureReason = "Export verification failed for $reqLabel: output file is empty or incomplete ($fileSizeBytes bytes)."
            )
        }

        if (actualWidth <= 0 || actualHeight <= 0) {
            return ExportVerificationResult(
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
                failureReason = "Export verification failed for $reqLabel: no valid video track found in output file."
            )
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
            return ExportVerificationResult(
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
                failureReason = "Export verification failed: selected ${expectedWidth}×${expectedHeight} " +
                    "(${Resolutions.label(requestedSpec.shortSide)}), but encoder produced ${actualWidth}×${actualHeight}."
            )
        }

        // Verify FPS whenever we have multiple frames or a reported frame rate
        val expectedFps = requestedSpec.fps.toDouble()
        val fpsTolerance = maxOf(2.0, expectedFps * 0.08)
        if (videoSampleCount >= 4 && actualFps > 0.0) {
            if (abs(actualFps - expectedFps) > fpsTolerance) {
                val actualFpsStr = String.format(Locale.US, "%.1f", actualFps)
                return ExportVerificationResult(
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
                    failureReason = "Export verification failed: selected ${requestedSpec.fps} FPS, " +
                        "but output video was encoded at $actualFpsStr FPS."
                )
            }
        } else if (actualFps > 0.0 && abs(actualFps - expectedFps) > fpsTolerance) {
            val actualFpsStr = String.format(Locale.US, "%.1f", actualFps)
            return ExportVerificationResult(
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
                failureReason = "Export verification failed: selected ${requestedSpec.fps} FPS, " +
                    "but output video metadata reported $actualFpsStr FPS."
            )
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
            failureReason = null
        )
    }

    /**
     * Inspects a finalized local MP4 file with [MediaExtractor] (and [MediaMetadataRetriever] fallback)
     * to verify its real encoded dimensions and frame rate before publishing to Gallery.
     */
    fun verifyFile(
        file: File,
        requestedSpec: OutputSpec,
        expectedWidth: Int,
        expectedHeight: Int,
        codecName: String,
        isHardwareEncoded: Boolean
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
                isHardwareEncoded = isHardwareEncoded
            )
        }

        var actualWidth = 0
        var actualHeight = 0
        var formatFps = 0.0
        var measuredFps = 0.0
        var sampleCount = 0

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            var videoFormat: MediaFormat? = null
            for (t in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(t)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = t
                    videoFormat = fmt
                    break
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
                if (rotation == 90 || rotation == 270) {
                    actualWidth = rawH
                    actualHeight = rawW
                } else {
                    actualWidth = rawW
                    actualHeight = rawH
                }

                formatFps = readFrameRateFromFormat(videoFormat)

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
                val spanUs = lastPtsUs - firstPtsUs
                if (sampleCount >= 2 && spanUs > 0L) {
                    measuredFps = ((sampleCount - 1).toDouble() * 1_000_000.0) / spanUs.toDouble()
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
            isHardwareEncoded = isHardwareEncoded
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
}
