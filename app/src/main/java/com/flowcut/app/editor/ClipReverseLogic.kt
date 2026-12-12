package com.flowcut.app.editor

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.model.Clip
import java.io.File

/**
 * Pure, JVM-testable state transitions and validation logic for Feature Batch 4's
 * non-destructive Reverse Video Clip tool.
 */
object ClipReverseLogic {
    const val REVERSED_CLIPS_CACHE_DIR_NAME: String = "reversed_clips"
    const val NOT_A_VIDEO_MESSAGE: String = "Reverse is only available for video clips"
    const val NOT_ENOUGH_STORAGE_MESSAGE: String = "Not enough storage space to reverse this clip"

    /**
     * Returns true only for motion video clips. Still images, generated solid-color clips,
     * and freeze-frame clips (`speedNum == 0`) are rejected cleanly.
     */
    fun isReversibleClip(clip: Clip, timeMap: TimeMap? = null): Boolean {
        if (clip.isStill) return false
        if (clip.path.isBlank()) return false
        if (clip.path.endsWith(".fcolor", ignoreCase = true)) return false
        if (clip.path.startsWith("color://", ignoreCase = true)) return false
        if (timeMap != null && timeMap.speedNum == 0) return false
        return true
    }

    /**
     * Computes the `[trimInUs, trimOutUs]` source window to reverse for [clip].
     */
    fun resolveReverseSourceRangeUs(
        clip: Clip,
        timeMap: TimeMap?,
        naturalDurationUs: Long
    ): Pair<Long, Long> {
        val fallbackOut = maxOf(msToUs(clip.durationMs), naturalDurationUs).coerceAtLeast(200_000L)
        val inUs = (timeMap?.inUs ?: 0L).coerceAtLeast(0L)
        val rawOut = (timeMap?.outUs ?: fallbackOut).coerceAtLeast(inUs + 200_000L)
        val clampedOut = if (naturalDurationUs > inUs) {
            rawOut.coerceAtMost(naturalDurationUs)
        } else {
            rawOut
        }
        return inUs to maxOf(inUs + 1_000L, clampedOut)
    }

    /**
     * Checks whether [usableSpaceBytes] satisfies the conservative storage threshold for reversing
     * a source clip of size [sourceFileBytes].
     */
    fun hasSufficientStorage(usableSpaceBytes: Long, sourceFileBytes: Long): Boolean {
        if (usableSpaceBytes <= 0L) return false
        val safeSource = sourceFileBytes.coerceAtLeast(0L)
        val required = maxOf(
            64L * 1024L * 1024L,
            ((safeSource.toDouble() * 1.35).toLong()) + (32L * 1024L * 1024L)
        )
        return usableSpaceBytes >= required
    }

    /**
     * Applies a newly produced (or cached) reversed MP4 at [reversedPath] onto [clip],
     * preserving [originalUri] for instant zero-reencode toggling back to normal playback.
     */
    fun applyReversedState(
        clip: Clip,
        reversedPath: String,
        reversedDurationUs: Long,
        currentTimeMap: TimeMap?
    ): Pair<Clip, TimeMap> {
        val originalSource = clip.originalUri?.takeIf { it.isNotBlank() } ?: clip.path
        val safeDurUs = reversedDurationUs.coerceAtLeast(200_000L)
        val speedNum = currentTimeMap?.speedNum?.takeIf { it > 0 } ?: 100
        val speedDen = currentTimeMap?.speedDen?.takeIf { it > 0 } ?: 100
        val newMap = TimeMap(
            inUs = 0L,
            outUs = safeDurUs,
            speedNum = speedNum,
            speedDen = speedDen
        )
        val timelineDurMs = usToMs(newMap.timelineDurationUs()).coerceAtLeast(200L)
        val updatedClip = clip.copy(
            path = reversedPath,
            durationMs = timelineDurMs,
            isReversed = true,
            originalUri = originalSource,
            reversedUri = reversedPath
        )
        return updatedClip to newMap
    }

    /**
     * Instant non-destructive toggle from reversed back to [clip.originalUri], keeping
     * [clip.reversedUri] intact in cache so re-enabling Reverse or Undo/Redo needs zero re-encoding.
     */
    fun toggleBackToOriginal(
        clip: Clip,
        currentTimeMap: TimeMap?,
        restoredOriginalTimeMap: TimeMap?,
        originalNaturalDurationUs: Long
    ): Pair<Clip, TimeMap>? {
        if (!clip.isReversed) return null
        val origUri = clip.originalUri?.takeIf { it.isNotBlank() } ?: return null
        val speedNum = currentTimeMap?.speedNum?.takeIf { it > 0 } ?: 100
        val speedDen = currentTimeMap?.speedDen?.takeIf { it > 0 } ?: 100
        val targetMap = restoredOriginalTimeMap ?: run {
            val baseOut = when {
                originalNaturalDurationUs > 0L && currentTimeMap != null && currentTimeMap.outUs > 0L ->
                    currentTimeMap.outUs.coerceAtMost(originalNaturalDurationUs)
                originalNaturalDurationUs > 0L -> originalNaturalDurationUs
                currentTimeMap != null && currentTimeMap.outUs > 0L -> currentTimeMap.outUs
                else -> msToUs(clip.durationMs)
            }.coerceAtLeast(200_000L)
            TimeMap(
                inUs = 0L,
                outUs = baseOut,
                speedNum = speedNum,
                speedDen = speedDen
            )
        }
        val timelineDurMs = usToMs(targetMap.timelineDurationUs()).coerceAtLeast(200L)
        val updatedClip = clip.copy(
            path = origUri,
            durationMs = timelineDurMs,
            isReversed = false,
            originalUri = origUri,
            reversedUri = clip.reversedUri ?: clip.path
        )
        return updatedClip to targetMap
    }

    /**
     * Returns true if [clip] already has an existing cached reversed MP4 on disk that can be
     * toggled back ON instantaneously without re-running C++ reverse encoding.
     */
    fun canInstantReEnableReverse(
        clip: Clip,
        cachedRangeMatches: Boolean = true,
        fileExists: (String) -> Boolean = { path -> File(path).let { it.exists() && it.length() > 0L } }
    ): Boolean {
        if (clip.isReversed || !cachedRangeMatches) return false
        val revPath = clip.reversedUri?.takeIf { it.isNotBlank() } ?: return false
        return fileExists(revPath)
    }

    /**
     * Deletes orphaned cached reversed video files in [reversedCacheDir] whose absolute paths are
     * not present in [referencedPaths]. Returns the number of deleted files.
     */
    fun deleteOrphanReversedFiles(
        reversedCacheDir: File,
        referencedPaths: Set<String>
    ): Int {
        if (!reversedCacheDir.exists() || !reversedCacheDir.isDirectory) return 0
        var deleted = 0
        reversedCacheDir.listFiles()?.forEach { file ->
            if (file.isFile && !referencedPaths.contains(file.absolutePath)) {
                if (file.delete()) {
                    deleted++
                }
            }
        }
        return deleted
    }
}
