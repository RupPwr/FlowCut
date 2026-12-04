package com.flowcut.app.storage

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.model.MIN_CLIP_MS

/**
 * Pure-Kotlin planning, buffer sizing, PTS normalization, and safety rules for
 * fast lossless trimmed-segment remuxing (zero decoding, zero re-encoding).
 *
 * Kept free of `android.*` dependencies for 100% deterministic JVM unit testing.
 */
object TrimmedRemuxPlanner {

    const val DEFAULT_SAMPLE_BUFFER_BYTES = 2 * 1024 * 1024 // 2 MB initial direct buffer
    const val MAX_SAMPLE_BUFFER_BYTES = 16 * 1024 * 1024    // 16 MB cap for ultra-high-bitrate 4K IDR frames
    const val END_GOP_MARGIN_US = 250_000L                  // +250ms cover for final GOP / B-frame reorder
    const val MAX_FULL_FILE_FALLBACK_BYTES = 250L * 1024L * 1024L // Never silently copy multi-GB files on remux failure
    const val MAX_EARLY_AUDIO_SKIP_PACKETS = 500            // Guard against broken audio seek scanning minutes of audio

    data class RemuxWindow(
        val syncOffsetUs: Long,
        val videoStopUs: Long,
        val audioStopUs: Long,
        val targetDurationUs: Long
    )

    /**
     * Computes exact lossless extraction bounds given the requested trim `[startUs..endUs]`
     * and the actual keyframe timestamp [firstVideoPtsUs] landed on by `SEEK_TO_PREVIOUS_SYNC`.
     */
    fun computeRemuxWindow(
        startUs: Long,
        endUs: Long,
        firstVideoPtsUs: Long
    ): RemuxWindow {
        val safeStart = startUs.coerceAtLeast(0L)
        val minDurUs = msToUs(MIN_CLIP_MS)
        val safeEnd = endUs.coerceAtLeast(safeStart + minDurUs)
        val syncOffset = minOf(firstVideoPtsUs.coerceAtLeast(0L), safeStart).coerceAtLeast(0L)
        return RemuxWindow(
            syncOffsetUs = syncOffset,
            videoStopUs = safeEnd + END_GOP_MARGIN_US,
            audioStopUs = safeEnd + END_GOP_MARGIN_US,
            targetDurationUs = (safeEnd - safeStart).coerceAtLeast(minDurUs)
        )
    }

    /**
     * Computes the exact post-remux [TimeMap] so editor playback starts/ends at the user's
     * millisecond-accurate trim points even when the lossless MP4 begins at an earlier keyframe.
     */
    fun computePostRemuxTimeMap(
        requestedStartUs: Long,
        requestedEndUs: Long,
        syncOffsetUs: Long,
        muxedDurationUs: Long
    ): Pair<TimeMap, Long> {
        val minDurUs = msToUs(MIN_CLIP_MS)
        val targetDurUs = (requestedEndUs - requestedStartUs).coerceAtLeast(minDurUs)
        val trimInUs = (requestedStartUs - syncOffsetUs).coerceAtLeast(0L)
        val naturalDurUs = maxOf(muxedDurationUs, trimInUs + targetDurUs)
        val trimOutUs = (trimInUs + targetDurUs).coerceIn(trimInUs + minDurUs, naturalDurUs)
        return TimeMap(trimInUs, trimOutUs) to naturalDurUs
    }

    /**
     * Returns true if Android's `MediaMuxer(MUXER_OUTPUT_MPEG_4)` supports muxing [mime]
     * cleanly without throwing `IllegalStateException` or corrupting the MP4 track table.
     */
    fun isMp4MuxableAudioMime(mime: String, sdkInt: Int): Boolean {
        val lower = mime.lowercase()
        return when (lower) {
            "audio/mp4a-latm",
            "audio/mp4a",
            "audio/3gpp",
            "audio/amr-wb" -> true
            "audio/opus" -> sdkInt >= 29
            else -> false
        }
    }

    /**
     * Computes a safe new ByteBuffer capacity when an incoming compressed frame exceeds
     * [currentCapacity], avoiding `IllegalArgumentException: Buffer too small` on large IDR frames.
     */
    fun computeNextBufferCapacity(
        currentCapacity: Int,
        neededBytes: Int,
        maxCapacity: Int = MAX_SAMPLE_BUFFER_BYTES
    ): Int {
        if (neededBytes <= currentCapacity) return currentCapacity
        if (neededBytes > maxCapacity) return -1
        var next = currentCapacity.coerceAtLeast(256 * 1024)
        while (next < neededBytes && next < maxCapacity) {
            next = (next * 2).coerceAtMost(maxCapacity)
        }
        return maxOf(next, neededBytes).coerceAtMost(maxCapacity)
    }

    /**
     * Computes normalized monotonic progress (`0f..1f`) from the current packet timestamp
     * inside `[syncOffsetUs..endUs]`.
     */
    fun computeRemuxProgress(
        currentPtsUs: Long,
        syncOffsetUs: Long,
        endUs: Long
    ): Float {
        val span = (endUs - syncOffsetUs).coerceAtLeast(1L)
        val elapsed = (currentPtsUs - syncOffsetUs).coerceAtLeast(0L)
        return (elapsed.toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Prevents catastrophic multi-minute full-file copies over Scoped Storage when a multi-GB
     * source file cannot be losslessly remuxed. Small files (`<= 250 MB`) with ample disk space
     * may still safely fall back to direct copy + TimeMap.
     */
    fun shouldAllowFullFileFallback(
        fileSizeBytes: Long,
        usableSpaceBytes: Long
    ): Boolean {
        if (fileSizeBytes <= 0L) return usableSpaceBytes >= 300L * 1024L * 1024L
        if (fileSizeBytes > MAX_FULL_FILE_FALLBACK_BYTES) return false
        val required = (fileSizeBytes * 1.15).toLong()
        return usableSpaceBytes >= required
    }

    /**
     * Checks whether `(rawW, rawH)` fits within a hardware decoder's supported width/height bounds
     * in either native or rotated orientation, preventing false-negative checks that trigger
     * unnecessary full re-encoding (`downscaleTo1080p`) of trimmed clips.
     */
    fun isSizeWithinDecoderBounds(
        rawW: Int,
        rawH: Int,
        minWidth: Int,
        maxWidth: Int,
        minHeight: Int,
        maxHeight: Int
    ): Boolean {
        if (rawW <= 0 || rawH <= 0) return false
        val directFits = rawW in minWidth..maxWidth && rawH in minHeight..maxHeight
        val rotatedFits = rawH in minWidth..maxWidth && rawW in minHeight..maxHeight
        return directFits || rotatedFits
    }
}
