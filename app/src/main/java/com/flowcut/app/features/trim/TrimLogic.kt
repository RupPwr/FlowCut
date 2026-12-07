/**
 * Feature:     trim
 * File role:   logic
 * Responsible: Pure calculation of clip in/out boundaries and time maps
 * Depends on:  core/time, shared
 * Used by:     TrimCommands, TrimUi
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.trim

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.shared.SharedConstants
import com.flowcut.app.ui.media.ThumbnailCapabilityPolicy
import kotlin.math.abs
import kotlin.math.roundToLong

enum class TrimTrackTouchTarget {
    NONE,
    LEFT_HANDLE,
    RIGHT_HANDLE,
    CLIP_SCRUB
}

data class GlobalTrimClipInput(
    val originalIndex: Int,
    val clipStartUs: Long,
    val clipEndUs: Long,
    val currentMap: TimeMap,
    val durationMs: Long,
    val isStill: Boolean = false
)

data class GlobalTrimClipPlan(
    val originalIndex: Int,
    val newInUs: Long,
    val newOutUs: Long,
    val speedNum: Int,
    val speedDen: Int,
    val newDurationMs: Long
)

data class GlobalTrimPlan(
    val clampedStartUs: Long,
    val clampedEndUs: Long,
    val effectiveShiftStartUs: Long,
    val kept: List<GlobalTrimClipPlan>
)

data class GlobalFilmstripClip(
    val path: String,
    val startUs: Long,
    val endUs: Long,
    val map: TimeMap,
    val isStill: Boolean = false
)

data class FilmstripSlot(
    val path: String,
    val sourceTimeUs: Long,
    val clipDurationUs: Long = 0L,
    val allowDecodeIfMissing: Boolean = true
)

/**
 * Pure functions for trim calculations.
 */
object TrimLogic {

    const val FREEZE_MAX_DURATION_US: Long = 30_000_000L
    const val STILL_TRIM_SHEET_BASE_MAX_US: Long = 60_000_000L

    /**
     * Calculates updated in/out points clamped to valid source range, minimum duration,
     * and optional maximum span. Never throws even when [maxSourceUs] < [minDurationUs].
     */
    fun clampTrimRange(
        desiredInUs: Long,
        desiredOutUs: Long,
        maxSourceUs: Long,
        minDurationUs: Long = SharedConstants.MIN_TRIM_DURATION_US,
        maxSpanUs: Long = maxSourceUs
    ): Pair<Long, Long> {
        if (maxSourceUs <= 0L) return Pair(0L, 0L)
        val effectiveMin = minDurationUs.coerceIn(0L, maxSourceUs)
        val effectiveMaxSpan = maxSpanUs.coerceIn(effectiveMin, maxSourceUs)
        val clampedIn = desiredInUs.coerceIn(0L, maxSourceUs - effectiveMin)
        val maxAllowedOut = minOf(maxSourceUs, clampedIn + effectiveMaxSpan)
        val clampedOut = desiredOutUs.coerceIn(clampedIn + effectiveMin, maxAllowedOut)
        return Pair(clampedIn, clampedOut)
    }

    /**
     * Computes the minimum source span (in microseconds) required so that the resulting
     * timeline duration after applying playback speed is at least [minTimelineDurationUs].
     */
    fun minSourceDurationUsForSpeed(
        speedNum: Int,
        speedDen: Int,
        minTimelineDurationUs: Long = SharedConstants.MIN_TRIM_DURATION_US
    ): Long {
        if (speedNum <= 0 || speedDen <= 0) return minTimelineDurationUs
        val num = minTimelineDurationUs * speedNum.toLong()
        val den = speedDen.toLong()
        return (num + den - 1L) / den
    }

    /**
     * Computes the maximum source span (in microseconds) corresponding to [maxTimelineDurationUs]
     * at the given playback speed.
     */
    fun maxSourceSpanUsForSpeed(
        speedNum: Int,
        speedDen: Int,
        maxTimelineDurationUs: Long
    ): Long {
        if (maxTimelineDurationUs <= 0L) return 0L
        if (speedNum <= 0 || speedDen <= 0) return maxTimelineDurationUs
        return (maxTimelineDurationUs * speedNum.toLong()) / speedDen.toLong()
    }

    /**
     * Converts a source [inUs]..[outUs] range into its effective timeline duration in microseconds.
     */
    fun timelineDurationUsForRange(
        inUs: Long,
        outUs: Long,
        speedNum: Int = 1,
        speedDen: Int = 1
    ): Long {
        val spanUs = (outUs - inUs).coerceAtLeast(0L)
        if (speedNum <= 0 || speedDen <= 0) return spanUs
        return (spanUs * speedDen.toLong()) / speedNum.toLong()
    }

    /**
     * Resolves the true maximum trimmable range in microseconds for a clip without mixing
     * slow-motion timeline durations into source media bounds.
     */
    fun resolveClipMaxSourceUs(
        initialMap: TimeMap?,
        reportedNaturalUs: Long,
        clipDurationMs: Long,
        isStill: Boolean = false
    ): Long {
        if (isStill) {
            return maxOf(STILL_TRIM_SHEET_BASE_MAX_US, msToUs(clipDurationMs))
        }
        if (initialMap?.speedNum == 0) {
            return maxOf(FREEZE_MAX_DURATION_US, msToUs(clipDurationMs))
        }
        val fallbackSourceUs = initialMap?.outUs ?: msToUs(clipDurationMs)
        val resolved = maxOf(
            reportedNaturalUs,
            initialMap?.outUs ?: 0L,
            fallbackSourceUs
        )
        return if (resolved > 0L) resolved else SharedConstants.MIN_TRIM_DURATION_US
    }

    /**
     * Generates a new [TimeMap] with updated trim boundaries, preserving existing playback speed
     * and freeze-frame invariants, and allowing extension up to [maxSourceUs] when supplied.
     */
    fun createTrimmedTimeMap(
        currentMap: TimeMap?,
        clipDurationMs: Long,
        newInUs: Long,
        newOutUs: Long,
        maxSourceUs: Long? = null
    ): TimeMap {
        if (currentMap != null && currentMap.speedNum == 0) {
            return TimeMap(
                inUs = currentMap.inUs,
                outUs = currentMap.inUs,
                speedNum = 0,
                speedDen = currentMap.speedDen
            )
        }
        val speedNum = currentMap?.speedNum ?: 1
        val speedDen = currentMap?.speedDen ?: 1
        val resolvedMaxUs = maxSourceUs ?: (currentMap?.outUs ?: msToUs(clipDurationMs))
        val minSourceUs = minSourceDurationUsForSpeed(speedNum, speedDen)
        val (safeIn, safeOut) = clampTrimRange(
            desiredInUs = newInUs,
            desiredOutUs = newOutUs,
            maxSourceUs = resolvedMaxUs,
            minDurationUs = minSourceUs
        )
        return TimeMap(
            inUs = safeIn,
            outUs = safeOut,
            speedNum = speedNum,
            speedDen = speedDen
        )
    }

    /**
     * Plans a global timeline trim across multiple clips safely without crashing on short timelines,
     * out-of-bounds trim edges, non-1x speeds, freeze frames, or sub-minimum partial slivers.
     *
     * Returns `null` when the trim is invalid or a no-op (covers `[0, totalUs]`).
     */
    fun planGlobalTimelineTrim(
        clips: List<GlobalTrimClipInput>,
        totalUs: Long,
        globalStartUs: Long,
        globalEndUs: Long,
        minDurationUs: Long = SharedConstants.MIN_TRIM_DURATION_US
    ): GlobalTrimPlan? {
        if (clips.isEmpty() || totalUs < minDurationUs) return null
        val (clampedStart, clampedEnd) = clampTrimRange(
            desiredInUs = globalStartUs,
            desiredOutUs = globalEndUs,
            maxSourceUs = totalUs,
            minDurationUs = minDurationUs
        )
        if (clampedEnd - clampedStart < minDurationUs) return null
        if (clampedStart == 0L && clampedEnd == totalUs) return null

        val minDurMs = usToMs(minDurationUs).coerceAtLeast(1L)
        val maxFreezeMs = usToMs(FREEZE_MAX_DURATION_US)
        val kept = mutableListOf<GlobalTrimClipPlan>()
        var firstKeptClipStartUs: Long? = null

        var bestFallbackInput: GlobalTrimClipInput? = null
        var bestFallbackRemainingUs = -1L

        for (input in clips) {
            if (input.clipEndUs <= clampedStart || input.clipStartUs >= clampedEnd) {
                continue
            }
            val trimStartTimelineUs = maxOf(input.clipStartUs, clampedStart)
            val trimEndTimelineUs = minOf(input.clipEndUs, clampedEnd)
            val remainingTimelineUs = trimEndTimelineUs - trimStartTimelineUs

            if (remainingTimelineUs > bestFallbackRemainingUs) {
                bestFallbackRemainingUs = remainingTimelineUs
                bestFallbackInput = input
            }

            // Drop sub-minimum slivers instead of inflating them into phantom 200ms clips
            if (remainingTimelineUs < minDurationUs) {
                continue
            }

            val plan = buildClipPlanForWindow(
                input = input,
                trimStartTimelineUs = trimStartTimelineUs,
                trimEndTimelineUs = trimEndTimelineUs,
                minDurationUs = minDurationUs,
                minDurMs = minDurMs,
                maxFreezeMs = maxFreezeMs
            )
            if (firstKeptClipStartUs == null) {
                firstKeptClipStartUs = trimStartTimelineUs
            }
            kept.add(plan)
        }

        if (kept.isEmpty()) {
            val midUs = clampedStart + (clampedEnd - clampedStart) / 2L
            val fallbackInput = bestFallbackInput
                ?: clips.firstOrNull { midUs in it.clipStartUs..it.clipEndUs }
                ?: clips[clips.size / 2]
            val trimStartTimelineUs = maxOf(fallbackInput.clipStartUs, clampedStart)
            val trimEndTimelineUs = minOf(fallbackInput.clipEndUs, clampedEnd)
                .coerceAtLeast(trimStartTimelineUs)
            val fallbackPlan = buildClipPlanForWindow(
                input = fallbackInput,
                trimStartTimelineUs = trimStartTimelineUs,
                trimEndTimelineUs = trimEndTimelineUs,
                minDurationUs = minDurationUs,
                minDurMs = minDurMs,
                maxFreezeMs = maxFreezeMs
            )
            firstKeptClipStartUs = trimStartTimelineUs
            kept.add(fallbackPlan)
        }

        val effectiveShiftStartUs = firstKeptClipStartUs ?: clampedStart
        return GlobalTrimPlan(
            clampedStartUs = clampedStart,
            clampedEndUs = clampedEnd,
            effectiveShiftStartUs = effectiveShiftStartUs,
            kept = kept
        )
    }

    private fun buildClipPlanForWindow(
        input: GlobalTrimClipInput,
        trimStartTimelineUs: Long,
        trimEndTimelineUs: Long,
        minDurationUs: Long,
        minDurMs: Long,
        maxFreezeMs: Long
    ): GlobalTrimClipPlan {
        val oldMap = input.currentMap
        val speedNum = oldMap.speedNum
        val speedDen = oldMap.speedDen
        val remainingTimelineUs = (trimEndTimelineUs - trimStartTimelineUs).coerceAtLeast(0L)

        if (speedNum == 0 || input.isStill) {
            val anchorInUs = if (input.isStill) 0L else oldMap.inUs
            val maxCapMs = if (input.isStill) {
                maxOf(input.durationMs, usToMs(remainingTimelineUs)).coerceAtLeast(minDurMs)
            } else {
                maxFreezeMs
            }
            return GlobalTrimClipPlan(
                originalIndex = input.originalIndex,
                newInUs = anchorInUs,
                newOutUs = anchorInUs,
                speedNum = 0,
                speedDen = speedDen,
                newDurationMs = usToMs(remainingTimelineUs).coerceIn(minDurMs, maxCapMs)
            )
        }

        val deltaStartTimelineUs = (trimStartTimelineUs - input.clipStartUs).coerceAtLeast(0L)
        val deltaEndTimelineUs = (input.clipEndUs - trimEndTimelineUs).coerceAtLeast(0L)
        val deltaStartSourceUs = (deltaStartTimelineUs * speedNum.toLong()) / speedDen.toLong()
        val deltaEndSourceUs = (deltaEndTimelineUs * speedNum.toLong()) / speedDen.toLong()

        val sourceSpanUs = (oldMap.outUs - oldMap.inUs).coerceAtLeast(0L)
        val minSourceUs = minSourceDurationUsForSpeed(speedNum, speedDen, minDurationUs)
        val desiredLocalIn = deltaStartSourceUs.coerceIn(0L, sourceSpanUs)
        val desiredLocalOut = (sourceSpanUs - deltaEndSourceUs).coerceIn(0L, sourceSpanUs)
        val (safeLocalIn, safeLocalOut) = clampTrimRange(
            desiredInUs = desiredLocalIn,
            desiredOutUs = desiredLocalOut,
            maxSourceUs = sourceSpanUs,
            minDurationUs = minSourceUs
        )
        val newInUs = oldMap.inUs + safeLocalIn
        val newOutUs = oldMap.inUs + safeLocalOut
        val timelineDurUs = timelineDurationUsForRange(newInUs, newOutUs, speedNum, speedDen)
        val newDurationMs = usToMs(timelineDurUs).coerceAtLeast(minDurMs)

        return GlobalTrimClipPlan(
            originalIndex = input.originalIndex,
            newInUs = newInUs,
            newOutUs = newOutUs,
            speedNum = speedNum,
            speedDen = speedDen,
            newDurationMs = newDurationMs
        )
    }

    /**
     * Remaps junction transition style modes for surviving clips after a global timeline trim.
     * Only preserves junctions where both adjacent original clips survived consecutively.
     */
    fun remapJunctionModesForKeptClips(
        existingModes: Map<Int, Int>,
        keptOriginalIndices: List<Int>
    ): Map<Int, Int> {
        if (keptOriginalIndices.size < 2 || existingModes.isEmpty()) return emptyMap()
        val remapped = mutableMapOf<Int, Int>()
        for (j in 0 until keptOriginalIndices.size - 1) {
            val origA = keptOriginalIndices[j]
            val origB = keptOriginalIndices[j + 1]
            if (origB == origA + 1) {
                existingModes[origA]?.let { mode ->
                    remapped[j] = mode
                }
            }
        }
        return remapped
    }

    /**
     * Resolves a compact, resource-efficient visual slot budget (`6..8`) for the Trim Bottom Sheet
     * based on the device's active thumbnail profile.
     */
    fun resolveFilmstripSlotCount(devicePreferredCount: Int): Int =
        devicePreferredCount.coerceIn(6, 8)

    /**
     * Computes duration-proportional filmstrip thumbnail slots aligned strictly with the Main Clip
     * Layer's canonical 10-second segment cadence (`ThumbnailCapabilityPolicy.computeSegmentSampleUs`)
     * so Trim Bottom Sheet reuses already-cached RAM/disk thumbnails with zero duplicate decoding.
     *
     * Multi-clip Global Trim behavior:
     * - Allocates visual slots proportionally to clip duration across `[0, maxSourceUs]`.
     * - Within each slot window, picks the clip with the largest overlap (favoring longer clips).
     * - When clip count exceeds the compact slot budget, short clips below the significance
     *   threshold are skipped in favor of longer clips (`allowDecodeIfMissing = false` so already
     *   cached tiles still display at zero cost while no new decodes are wasted on tiny clips).
     */
    fun buildFilmstripSlots(
        slotCount: Int,
        maxSourceUs: Long,
        isGlobal: Boolean,
        isFreezeClip: Boolean,
        singleClipPath: String,
        singleClipFreezeUs: Long = 0L,
        globalClips: List<GlobalFilmstripClip> = emptyList(),
        singleClipInUs: Long = 0L,
        singleClipOutUs: Long = maxSourceUs,
        singleClipSpeedNum: Int = 100,
        singleClipSpeedDen: Int = 100,
        singleClipIsStill: Boolean = false
    ): List<FilmstripSlot> {
        if (slotCount <= 0 || maxSourceUs <= 0L) return emptyList()
        val segmentStepUs = ThumbnailCapabilityPolicy.SEGMENT_DURATION_US

        if (!isGlobal) {
            if (singleClipPath.isEmpty()) return emptyList()
            if (singleClipIsStill) {
                return List(slotCount) {
                    FilmstripSlot(
                        path = singleClipPath,
                        sourceTimeUs = 0L,
                        clipDurationUs = maxSourceUs,
                        allowDecodeIfMissing = true
                    )
                }
            }
            if (isFreezeClip) {
                val safeFreezeUs = singleClipFreezeUs.coerceAtLeast(0L)
                return List(slotCount) {
                    FilmstripSlot(
                        path = singleClipPath,
                        sourceTimeUs = safeFreezeUs,
                        clipDurationUs = maxSourceUs,
                        allowDecodeIfMissing = true
                    )
                }
            }
            val safeSpeedNum = if (singleClipSpeedNum > 0) singleClipSpeedNum else 100
            val safeSpeedDen = if (singleClipSpeedDen > 0) singleClipSpeedDen else 100
            val activeInUs = singleClipInUs.coerceIn(0L, maxSourceUs)
            val activeOutUs = singleClipOutUs.coerceIn(activeInUs, maxSourceUs)
            val activeTimelineDurUs = timelineDurationUsForRange(activeInUs, activeOutUs, safeSpeedNum, safeSpeedDen)
            val activeSegCount = ThumbnailCapabilityPolicy.computeSegmentCount(
                durationUs = activeTimelineDurUs,
                isStill = false,
                speedNum = safeSpeedNum
            )
            val sourceSegCount = ThumbnailCapabilityPolicy.computeSegmentCount(
                durationUs = maxSourceUs,
                isStill = false,
                speedNum = 100
            )
            return List(slotCount) { idx ->
                val slotSourceUs = ((idx.toLong() * maxSourceUs) / slotCount.toLong())
                    .coerceIn(0L, maxSourceUs)
                val sampleUs = if (activeOutUs > activeInUs &&
                    activeSegCount > 0 &&
                    slotSourceUs in activeInUs..activeOutUs
                ) {
                    // Align directly onto Main Clip Layer's cached 10-second segment cadence
                    val localTimelineUs = timelineDurationUsForRange(
                        inUs = activeInUs,
                        outUs = slotSourceUs,
                        speedNum = safeSpeedNum,
                        speedDen = safeSpeedDen
                    )
                    val segIdx = (localTimelineUs / segmentStepUs).toInt().coerceIn(0, activeSegCount - 1)
                    ThumbnailCapabilityPolicy.computeSegmentSampleUs(
                        segmentIndex = segIdx,
                        clipInUs = activeInUs,
                        clipOutUs = activeOutUs,
                        speedNum = safeSpeedNum,
                        speedDen = safeSpeedDen,
                        isStill = false
                    )
                } else {
                    // Trimmed-off source tail: snap to canonical 10-second source grid for cache reuse
                    val segIdx = (slotSourceUs / segmentStepUs).toInt().coerceIn(0, (sourceSegCount - 1).coerceAtLeast(0))
                    ThumbnailCapabilityPolicy.computeSegmentSampleUs(
                        segmentIndex = segIdx,
                        clipInUs = 0L,
                        clipOutUs = maxSourceUs,
                        speedNum = 100,
                        speedDen = 100,
                        isStill = false
                    )
                }
                FilmstripSlot(
                    path = singleClipPath,
                    sourceTimeUs = sampleUs,
                    clipDurationUs = maxSourceUs,
                    allowDecodeIfMissing = true
                )
            }
        }

        val validClips = globalClips.filter { it.path.isNotEmpty() && it.endUs > it.startUs }
        if (validClips.isEmpty()) return emptyList()

        val manyClips = validClips.size > slotCount
        // When clip count exceeds the compact slot budget, treat clips shorter than half a slot
        // width (minimum 1s) as low-priority short clips to skip new generation in favor of long clips.
        val minSignificantDurUs = maxOf(maxSourceUs / (slotCount.toLong() * 2L), 1_000_000L)

        // Pass 1: Assign each proportional slot window to its dominant (longest-overlap / longest) clip
        val slotOwners = arrayOfNulls<GlobalFilmstripClip>(slotCount)
        val slotCentersUs = LongArray(slotCount)
        val firstSlotForClip = HashMap<GlobalFilmstripClip, Int>(slotCount * 2)

        for (idx in 0 until slotCount) {
            val slotStartUs = (idx.toLong() * maxSourceUs) / slotCount.toLong()
            val slotEndUs = (((idx + 1L) * maxSourceUs) / slotCount.toLong()).coerceAtLeast(slotStartUs + 1L)
            val slotMidUs = slotStartUs + (slotEndUs - slotStartUs) / 2L
            slotCentersUs[idx] = slotMidUs

            var bestSignificant: GlobalFilmstripClip? = null
            var bestSigOverlap = -1L
            var bestSigDur = -1L

            var bestAny: GlobalFilmstripClip? = null
            var bestAnyOverlap = -1L
            var bestAnyDur = -1L

            for (clip in validClips) {
                val overlapStart = maxOf(clip.startUs, slotStartUs)
                val overlapEnd = minOf(clip.endUs, slotEndUs)
                val overlapUs = overlapEnd - overlapStart
                if (overlapUs <= 0L) continue

                val clipDurUs = clip.endUs - clip.startUs
                if (overlapUs > bestAnyOverlap || (overlapUs == bestAnyOverlap && clipDurUs > bestAnyDur)) {
                    bestAnyOverlap = overlapUs
                    bestAnyDur = clipDurUs
                    bestAny = clip
                }
                if (clipDurUs >= minSignificantDurUs) {
                    if (overlapUs > bestSigOverlap || (overlapUs == bestSigOverlap && clipDurUs > bestSigDur)) {
                        bestSigOverlap = overlapUs
                        bestSigDur = clipDurUs
                        bestSignificant = clip
                    }
                }
            }

            val chosen = bestSignificant
                ?: bestAny
                ?: validClips.minByOrNull { c ->
                    when {
                        slotMidUs < c.startUs -> c.startUs - slotMidUs
                        slotMidUs > c.endUs -> slotMidUs - c.endUs
                        else -> 0L
                    }
                }
                ?: validClips.first()

            slotOwners[idx] = chosen
            if (!firstSlotForClip.containsKey(chosen)) {
                firstSlotForClip[chosen] = idx
            }
        }

        // Pass 2: Map each assigned slot onto the owning clip's canonical 10-second segment timestamp
        return List(slotCount) { idx ->
            val clip = slotOwners[idx] ?: validClips.first()
            val clipDurUs = (clip.endUs - clip.startUs).coerceAtLeast(1L)
            val isStill = clip.isStill
            val segCount = ThumbnailCapabilityPolicy.computeSegmentCount(
                durationUs = clipDurUs,
                isStill = isStill,
                speedNum = clip.map.speedNum
            )
            val segIdx = if (segCount <= 1 || isStill || clip.map.speedNum <= 0 || firstSlotForClip[clip] == idx) {
                // First slot for each clip always reuses segment 0 (clipInUs), guaranteed cached first
                0
            } else {
                val localUs = (slotCentersUs[idx] - clip.startUs).coerceIn(0L, (clipDurUs - 1L).coerceAtLeast(0L))
                (localUs / segmentStepUs).toInt().coerceIn(0, segCount - 1)
            }
            val sampleUs = ThumbnailCapabilityPolicy.computeSegmentSampleUs(
                segmentIndex = segIdx,
                clipInUs = clip.map.inUs,
                clipOutUs = clip.map.outUs,
                speedNum = clip.map.speedNum,
                speedDen = clip.map.speedDen,
                isStill = isStill
            )
            val allowDecode = !manyClips || clipDurUs >= minSignificantDurUs
            FilmstripSlot(
                path = clip.path,
                sourceTimeUs = sampleUs,
                clipDurationUs = clipDurUs,
                allowDecodeIfMissing = allowDecode
            )
        }
    }

    /**
     * Produces a deduplicated, long-clip-prioritized list of unique canonical thumbnail slots that
     * are eligible for background decoding if not already present in the shared cache.
     * Short skipped clips (`allowDecodeIfMissing == false`) are excluded from new generation.
     */
    fun planUniqueThumbnailRequests(slots: List<FilmstripSlot>): List<FilmstripSlot> {
        if (slots.isEmpty()) return emptyList()
        val seen = HashSet<String>(slots.size * 2)
        val unique = ArrayList<FilmstripSlot>(slots.size)
        for (slot in slots) {
            if (slot.path.isEmpty() || !slot.allowDecodeIfMissing) continue
            val dedupKey = "${slot.path}:${slot.sourceTimeUs}"
            if (seen.add(dedupKey)) {
                unique.add(slot)
            }
        }
        // Prioritize longer clips first so they decode before shorter clips if anything is uncached
        unique.sortByDescending { it.clipDurationUs }
        return unique
    }

    /**
     * Pure snapshot of a single vsync tick during Trim Tool segment preview playback.
     */
    data class TrimPreviewStep(
        val elapsedUs: Long,
        val timelineUs: Long,
        val trackUs: Long,
        val reachedEnd: Boolean
    )

    const val MAX_TRIM_PREVIEW_FRAME_DT_US: Long = 50_000L

    /**
     * Resolves the starting elapsed offset (in timeline microseconds) when pressing Play in Trim Tool:
     * resumes cleanly from [pausedTrackUs] if paused strictly inside `[trackStartUs, trackEndUs)`,
     * or restarts from `0L` if cleared, out of bounds, or within 1 frame of the end.
     */
    fun resolveTrimPreviewResumeElapsedUs(
        pausedTrackUs: Long,
        trackStartUs: Long,
        trackEndUs: Long,
        segmentDurationUs: Long
    ): Long {
        if (segmentDurationUs <= 0L || pausedTrackUs < 0L) return 0L
        val trackSpanUs = trackEndUs - trackStartUs
        if (trackSpanUs <= 0L) return 0L
        if (pausedTrackUs <= trackStartUs || pausedTrackUs >= trackEndUs) return 0L
        val fraction = (pausedTrackUs - trackStartUs).toDouble() / trackSpanUs.toDouble()
        val resumedElapsedUs = (fraction * segmentDurationUs.toDouble()).toLong()
            .coerceIn(0L, segmentDurationUs)
        // If essentially at the end (<= 33ms left), restart cleanly from the beginning
        return if (segmentDurationUs - resumedElapsedUs <= 33_333L) 0L else resumedElapsedUs
    }

    /**
     * Advances the Trim Tool preview clock by one monotonic vsync step.
     * Guarantees strictly non-decreasing [TrimPreviewStep.timelineUs] and [TrimPreviewStep.trackUs],
     * clamps frame spikes to [MAX_TRIM_PREVIEW_FRAME_DT_US], and signals [TrimPreviewStep.reachedEnd]
     * cleanly at the segment Out boundary without looping.
     */
    fun stepTrimPreviewPlayback(
        prevElapsedUs: Long,
        frameDeltaNs: Long,
        segmentStartUs: Long,
        segmentEndUs: Long,
        trackStartUs: Long,
        trackEndUs: Long
    ): TrimPreviewStep {
        val segmentDurationUs = (segmentEndUs - segmentStartUs).coerceAtLeast(0L)
        val endFrameTimelineUs = maxOf(segmentStartUs, segmentEndUs - 1_000L)
        if (segmentDurationUs <= 0L) {
            return TrimPreviewStep(
                elapsedUs = 0L,
                timelineUs = endFrameTimelineUs,
                trackUs = trackEndUs.coerceAtLeast(trackStartUs),
                reachedEnd = true
            )
        }
        val clampedDtUs = if (frameDeltaNs > 0L) {
            (frameDeltaNs / 1_000L).coerceIn(0L, MAX_TRIM_PREVIEW_FRAME_DT_US)
        } else {
            0L
        }
        val nextElapsedUs = (prevElapsedUs.coerceAtLeast(0L) + clampedDtUs).coerceAtMost(segmentDurationUs)
        val reachedEnd = nextElapsedUs >= segmentDurationUs
        val timelineUs = if (reachedEnd) {
            endFrameTimelineUs
        } else {
            (segmentStartUs + nextElapsedUs).coerceIn(segmentStartUs, endFrameTimelineUs)
        }
        val safeTrackEndUs = maxOf(trackStartUs, trackEndUs)
        val trackUs = if (reachedEnd) {
            safeTrackEndUs
        } else {
            val fraction = nextElapsedUs.toDouble() / segmentDurationUs.toDouble()
            (trackStartUs + ((safeTrackEndUs - trackStartUs).toDouble() * fraction).toLong())
                .coerceIn(trackStartUs, safeTrackEndUs)
        }
        return TrimPreviewStep(
            elapsedUs = nextElapsedUs,
            timelineUs = timelineUs,
            trackUs = trackUs,
            reachedEnd = reachedEnd
        )
    }

    /**
     * Classifies a pointer-down x-coordinate on the Trim track into left handle, right handle,
     * interior clip scrubbing, or none.
     *
     * Handles keep generous outer hit zones plus a bounded inner grace strip so users can grab
     * handles reliably while keeping the clip interior freely scrubbable even on narrow trims.
     */
    fun resolveTrackTouchTarget(
        touchX: Float,
        selectionLeftX: Float,
        selectionRightX: Float,
        handleWidthPx: Float,
        handleOuterHitRadiusPx: Float,
        handleInnerHitMarginPx: Float,
        lockLeftHandle: Boolean
    ): TrimTrackTouchTarget {
        if (!touchX.isFinite() || !selectionLeftX.isFinite() || !selectionRightX.isFinite()) {
            return TrimTrackTouchTarget.NONE
        }
        val safeLeftX = minOf(selectionLeftX, selectionRightX)
        val safeRightX = maxOf(selectionLeftX, selectionRightX)
        val selectedWidth = safeRightX - safeLeftX

        val leftCenterX = safeLeftX - handleWidthPx / 2f
        val rightCenterX = safeRightX + handleWidthPx / 2f
        val leftDist = abs(touchX - leftCenterX)
        val rightDist = abs(touchX - rightCenterX)

        if (touchX <= safeLeftX) {
            if (!lockLeftHandle) return TrimTrackTouchTarget.LEFT_HANDLE
            return if (rightDist <= handleOuterHitRadiusPx) {
                TrimTrackTouchTarget.RIGHT_HANDLE
            } else {
                TrimTrackTouchTarget.NONE
            }
        }
        if (touchX >= safeRightX) {
            return TrimTrackTouchTarget.RIGHT_HANDLE
        }

        val effectiveInnerMargin = minOf(
            handleInnerHitMarginPx.coerceAtLeast(0f),
            selectedWidth * 0.18f
        )
        val inLeftInner = !lockLeftHandle && (touchX - safeLeftX) <= effectiveInnerMargin
        val inRightInner = (safeRightX - touchX) <= effectiveInnerMargin

        return when {
            inLeftInner && inRightInner -> {
                if (leftDist <= rightDist) TrimTrackTouchTarget.LEFT_HANDLE
                else TrimTrackTouchTarget.RIGHT_HANDLE
            }
            inLeftInner -> TrimTrackTouchTarget.LEFT_HANDLE
            inRightInner -> TrimTrackTouchTarget.RIGHT_HANDLE
            else -> TrimTrackTouchTarget.CLIP_SCRUB
        }
    }

    /**
     * Converts a horizontal touch coordinate on the Trim track into an exact track timestamp
     * in microseconds, clamped cleanly to `[minTrackUs, maxTrackUs]` within `[0L, maxSourceUs]`.
     */
    fun resolveScrubTrackUs(
        touchX: Float,
        trackLeftPx: Float,
        trackWidthPx: Float,
        maxSourceUs: Long,
        minTrackUs: Long,
        maxTrackUs: Long
    ): Long {
        if (maxSourceUs <= 0L) return 0L
        val safeMinUs = minTrackUs.coerceIn(0L, maxSourceUs)
        val safeMaxUs = maxTrackUs.coerceIn(safeMinUs, maxSourceUs)
        if (!touchX.isFinite() || !trackLeftPx.isFinite() || !trackWidthPx.isFinite() || trackWidthPx <= 0f) {
            return safeMinUs
        }
        val normalized = ((touchX - trackLeftPx).toDouble() / trackWidthPx.toDouble()).coerceIn(0.0, 1.0)
        val rawUs = (normalized * maxSourceUs.toDouble()).roundToLong()
        return rawUs.coerceIn(safeMinUs, safeMaxUs)
    }

    /**
     * Maps a scrubbed track timestamp inside `[trackStartUs, trackEndUs]` to the corresponding
     * timeline timestamp for preview rendering inside `[segmentStartUs, segmentEndUs]`.
     */
    fun resolveScrubTimelineUs(
        trackUs: Long,
        trackStartUs: Long,
        trackEndUs: Long,
        segmentStartUs: Long,
        segmentEndUs: Long
    ): Long {
        val safeSegStartUs = segmentStartUs.coerceAtLeast(0L)
        val safeSegEndUs = maxOf(safeSegStartUs, segmentEndUs)
        val endFrameTimelineUs = maxOf(safeSegStartUs, safeSegEndUs - 1_000L)
        val segmentDurationUs = safeSegEndUs - safeSegStartUs
        if (segmentDurationUs <= 0L) return endFrameTimelineUs

        val safeTrackStartUs = trackStartUs.coerceAtLeast(0L)
        val safeTrackEndUs = maxOf(safeTrackStartUs, trackEndUs)
        val trackSpanUs = safeTrackEndUs - safeTrackStartUs
        if (trackSpanUs <= 0L) return safeSegStartUs

        val clampedTrackUs = trackUs.coerceIn(safeTrackStartUs, safeTrackEndUs)
        if (clampedTrackUs >= safeTrackEndUs) return endFrameTimelineUs

        val fraction = (clampedTrackUs - safeTrackStartUs).toDouble() / trackSpanUs.toDouble()
        val offsetUs = (fraction * segmentDurationUs.toDouble()).roundToLong()
        return (safeSegStartUs + offsetUs).coerceIn(safeSegStartUs, endFrameTimelineUs)
    }
}
