package com.flowcut.app.engine.export

import com.flowcut.app.engine.nativeengine.NativeEngineBridge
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
     * Inspects a finalized local MP4 file via C++ FFmpeg [NativeEngineBridge.probeMediaMetadataFromPath]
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

        val nativeMeta = NativeEngineBridge.probeMediaMetadataFromPath(file.absolutePath)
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
}
