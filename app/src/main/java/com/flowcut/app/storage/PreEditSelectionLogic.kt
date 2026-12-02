package com.flowcut.app.storage

import com.flowcut.app.shared.SharedConstants
import kotlin.math.max
import kotlin.math.min

enum class PreEditImportMode {
    NEW_PROJECT,
    APPEND_TO_EDITOR
}

enum class TrimSlot {
    PRIMARY,
    SECONDARY
}

data class TrimRangeMs(
    val startMs: Long,
    val endMs: Long
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

data class PreEditVideoCandidate(
    val id: String,
    val uriString: String,
    val displayName: String,
    val durationMs: Long,
    val rawWidth: Int,
    val rawHeight: Int,
    val rotation: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val frameRate: Int,
    val videoMime: String,
    val fileSizeBytes: Long
)

data class PreEditVideoItem(
    val candidate: PreEditVideoCandidate,
    val included: Boolean,
    val primaryRange: TrimRangeMs,
    val secondaryRange: TrimRangeMs? = null
) {
    val isOverLimitSource: Boolean
        get() = candidate.durationMs > PreEditSelectionLogic.MAX_TOTAL_DURATION_MS

    val selectedDurationMs: Long
        get() = if (!included) 0L else primaryRange.durationMs + (secondaryRange?.durationMs ?: 0L)

    val selectedClipCount: Int
        get() = if (!included) 0 else 1 + if (secondaryRange != null) 1 else 0
}

data class PreEditSessionState(
    val mode: PreEditImportMode,
    val existingProjectDurationMs: Long = 0L,
    val existingClipCount: Int = 0,
    val maxTotalDurationMs: Long = PreEditSelectionLogic.MAX_TOTAL_DURATION_MS,
    val maxClipCount: Int = 30,
    val items: List<PreEditVideoItem> = emptyList(),
    val activeVideoIndex: Int = 0,
    val activeSlot: TrimSlot = TrimSlot.PRIMARY,
    val limitNotice: String? = null
) {
    val activeItem: PreEditVideoItem?
        get() = items.getOrNull(activeVideoIndex)

    val totalSelectedDurationMs: Long
        get() = items.sumOf { it.selectedDurationMs }

    val combinedProjectDurationMs: Long
        get() = existingProjectDurationMs + totalSelectedDurationMs

    val remainingDurationMs: Long
        get() = (maxTotalDurationMs - combinedProjectDurationMs).coerceAtLeast(0L)

    val totalSelectedClipCount: Int
        get() = items.sumOf { it.selectedClipCount }

    val remainingClipSlots: Int
        get() = (maxClipCount - existingClipCount - totalSelectedClipCount).coerceAtLeast(0)

    val isDurationLimitReached: Boolean
        get() = remainingDurationMs < PreEditSelectionLogic.MIN_SEGMENT_MS

    val canConfirm: Boolean
        get() = totalSelectedClipCount > 0 &&
            combinedProjectDurationMs <= maxTotalDurationMs &&
            (existingClipCount + totalSelectedClipCount) <= maxClipCount
}

data class ConfirmedImportSegment(
    val candidate: PreEditVideoCandidate,
    val startMs: Long,
    val endMs: Long,
    val partIndex: Int
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * Pure-Kotlin state machine for the Pre-Editing Canvas / Clip Selection Screen.
 *
 * Handles:
 * - Single >15-minute video trimming without outright rejection.
 * - Independent Dual Trim Selection (2 trimming boxes per video -> 2 separate clips).
 * - Multi-video ordering and strict combined 15-minute timeline budget enforcement.
 *
 * Zero android.* imports for 100% deterministic JVM unit testing.
 */
object PreEditSelectionLogic {
    const val MIN_SEGMENT_MS: Long = 1_000L
    const val MAX_TOTAL_DURATION_MS: Long = SharedConstants.MAX_PROJECT_DURATION_MS

    /**
     * Returns true whenever any selected video exceeds 15 minutes OR the combined duration
     * (including existing project timeline when appending) exceeds the 15-minute timeline limit.
     */
    fun needsPreEditCanvas(
        candidates: List<PreEditVideoCandidate>,
        existingProjectDurationMs: Long = 0L,
        maxTotalDurationMs: Long = MAX_TOTAL_DURATION_MS
    ): Boolean {
        if (candidates.isEmpty()) return false
        var sum = existingProjectDurationMs.coerceAtLeast(0L)
        for (c in candidates) {
            if (c.durationMs > maxTotalDurationMs) return true
            sum += c.durationMs
            if (sum > maxTotalDurationMs) return true
        }
        return false
    }

    /**
     * Initializes a Pre-Editing Canvas session for 1 or more selected videos while preserving
     * exact user selection order and strictly staying within [maxTotalDurationMs] and [maxClipCount].
     */
    fun createInitialSession(
        mode: PreEditImportMode,
        candidates: List<PreEditVideoCandidate>,
        existingProjectDurationMs: Long = 0L,
        existingClipCount: Int = 0,
        maxTotalDurationMs: Long = MAX_TOTAL_DURATION_MS,
        maxClipCount: Int = 30
    ): PreEditSessionState {
        var remainingMs = (maxTotalDurationMs - existingProjectDurationMs).coerceAtLeast(0L)
        var remainingSlots = (maxClipCount - existingClipCount).coerceAtLeast(0)
        val items = mutableListOf<PreEditVideoItem>()
        var firstNeedsAttentionIndex = -1
        var anyClamped = false
        var anyPausedForLimit = false

        for ((idx, candidate) in candidates.withIndex()) {
            val safeDur = candidate.durationMs.coerceAtLeast(MIN_SEGMENT_MS)
            val isLong = safeDur > maxTotalDurationMs

            if (remainingMs >= MIN_SEGMENT_MS && remainingSlots >= 1) {
                val allocEnd = min(safeDur, remainingMs)
                if (allocEnd < safeDur) {
                    anyClamped = true
                    if (firstNeedsAttentionIndex == -1) firstNeedsAttentionIndex = idx
                }
                if (isLong && firstNeedsAttentionIndex == -1) {
                    firstNeedsAttentionIndex = idx
                }
                items.add(
                    PreEditVideoItem(
                        candidate = candidate,
                        included = true,
                        primaryRange = TrimRangeMs(0L, allocEnd),
                        secondaryRange = null
                    )
                )
                remainingMs = (remainingMs - allocEnd).coerceAtLeast(0L)
                remainingSlots = (remainingSlots - 1).coerceAtLeast(0)
            } else {
                anyPausedForLimit = true
                if (firstNeedsAttentionIndex == -1) firstNeedsAttentionIndex = idx
                // Store a sensible default range ready if the user frees space and includes it later
                val standbyEnd = min(safeDur, maxTotalDurationMs)
                items.add(
                    PreEditVideoItem(
                        candidate = candidate,
                        included = false,
                        primaryRange = TrimRangeMs(0L, standbyEnd),
                        secondaryRange = null
                    )
                )
            }
        }

        val initialNotice = when {
            anyPausedForLimit ->
                "15:00 timeline limit reached. Trim selected videos to include remaining clips."
            candidates.size == 1 && candidates[0].durationMs > maxTotalDurationMs ->
                "Video is longer than 15:00. Select up to ${formatTimeMs((maxTotalDurationMs - existingProjectDurationMs).coerceAtLeast(0L))} or use Dual Trim."
            anyClamped ->
                "Combined duration exceeds 15:00. Trim your clips to stay within the 15:00 limit."
            else -> null
        }

        return PreEditSessionState(
            mode = mode,
            existingProjectDurationMs = existingProjectDurationMs.coerceAtLeast(0L),
            existingClipCount = existingClipCount.coerceAtLeast(0),
            maxTotalDurationMs = maxTotalDurationMs,
            maxClipCount = maxClipCount,
            items = items,
            activeVideoIndex = if (firstNeedsAttentionIndex >= 0) firstNeedsAttentionIndex else 0,
            activeSlot = TrimSlot.PRIMARY,
            limitNotice = initialNotice
        )
    }

    fun selectVideo(state: PreEditSessionState, index: Int): PreEditSessionState {
        if (index !in state.items.indices) return state
        return state.copy(
            activeVideoIndex = index,
            activeSlot = TrimSlot.PRIMARY
        )
    }

    fun selectSlot(state: PreEditSessionState, slot: TrimSlot): PreEditSessionState {
        val item = state.activeItem ?: return state
        if (slot == TrimSlot.SECONDARY && item.secondaryRange == null) return state
        return state.copy(activeSlot = slot)
    }

    fun clearNotice(state: PreEditSessionState): PreEditSessionState =
        if (state.limitNotice == null) state else state.copy(limitNotice = null)

    /**
     * Maximum duration allowed for [slot] on [videoIndex] without exceeding the 15-minute
     * combined timeline limit or the source video's own duration.
     */
    fun maxAllowedDurationForSlot(
        state: PreEditSessionState,
        videoIndex: Int,
        slot: TrimSlot
    ): Long {
        val item = state.items.getOrNull(videoIndex) ?: return 0L
        val currentSlotDur = if (!item.included) {
            0L
        } else when (slot) {
            TrimSlot.PRIMARY -> item.primaryRange.durationMs
            TrimSlot.SECONDARY -> item.secondaryRange?.durationMs ?: 0L
        }
        val available = state.remainingDurationMs + currentSlotDur
        return min(item.candidate.durationMs, available).coerceAtLeast(0L)
    }

    /**
     * Updates start/end boundaries for [slot] on [videoIndex], enforcing [MIN_SEGMENT_MS],
     * source video bounds, and the combined 15-minute timeline budget.
     */
    fun updateRange(
        state: PreEditSessionState,
        videoIndex: Int,
        slot: TrimSlot,
        requestedStartMs: Long,
        requestedEndMs: Long,
        anchorIsLeft: Boolean? = null
    ): PreEditSessionState {
        val item = state.items.getOrNull(videoIndex) ?: return state
        if (!item.included) return state
        if (slot == TrimSlot.SECONDARY && item.secondaryRange == null) return state

        val videoDur = item.candidate.durationMs.coerceAtLeast(MIN_SEGMENT_MS)
        val minDur = min(MIN_SEGMENT_MS, videoDur)
        val maxSpan = maxAllowedDurationForSlot(state, videoIndex, slot).coerceAtLeast(minDur)

        var start = requestedStartMs.coerceIn(0L, videoDur)
        var end = requestedEndMs.coerceIn(0L, videoDur)
        if (end < start) {
            val tmp = start
            start = end
            end = tmp
        }

        // Enforce minimum segment length
        if (end - start < minDur) {
            if (anchorIsLeft == true) {
                start = (end - minDur).coerceAtLeast(0L)
                end = min(videoDur, start + minDur)
            } else {
                end = (start + minDur).coerceAtMost(videoDur)
                start = max(0L, end - minDur)
            }
        }

        // Enforce maximum span allowed by the 15:00 combined timeline budget
        var hitLimit = false
        if (end - start > maxSpan) {
            hitLimit = true
            if (anchorIsLeft == true) {
                start = (end - maxSpan).coerceAtLeast(0L)
            } else {
                end = (start + maxSpan).coerceAtMost(videoDur)
            }
        }

        val updatedRange = TrimRangeMs(start, end)
        val updatedItem = when (slot) {
            TrimSlot.PRIMARY -> item.copy(primaryRange = updatedRange)
            TrimSlot.SECONDARY -> item.copy(secondaryRange = updatedRange)
        }
        val updatedItems = state.items.toMutableList().apply {
            this[videoIndex] = updatedItem
        }
        val nextNotice = if (hitLimit) {
            "Maximum 15:00 combined timeline duration reached."
        } else {
            null
        }
        return state.copy(
            items = updatedItems,
            activeVideoIndex = videoIndex,
            activeSlot = slot,
            limitNotice = nextNotice
        )
    }

    /**
     * Translates an entire trim box by [deltaMs] while keeping its exact duration unchanged.
     */
    fun slideRange(
        state: PreEditSessionState,
        videoIndex: Int,
        slot: TrimSlot,
        deltaMs: Long
    ): PreEditSessionState {
        val item = state.items.getOrNull(videoIndex) ?: return state
        if (!item.included) return state
        val current = when (slot) {
            TrimSlot.PRIMARY -> item.primaryRange
            TrimSlot.SECONDARY -> item.secondaryRange ?: return state
        }
        val span = current.durationMs
        val videoDur = item.candidate.durationMs.coerceAtLeast(span)
        val maxStart = (videoDur - span).coerceAtLeast(0L)
        val newStart = (current.startMs + deltaMs).coerceIn(0L, maxStart)
        val newEnd = (newStart + span).coerceAtMost(videoDur)
        val updatedRange = TrimRangeMs(newStart, newEnd)
        val updatedItem = when (slot) {
            TrimSlot.PRIMARY -> item.copy(primaryRange = updatedRange)
            TrimSlot.SECONDARY -> item.copy(secondaryRange = updatedRange)
        }
        val updatedItems = state.items.toMutableList().apply {
            this[videoIndex] = updatedItem
        }
        return state.copy(
            items = updatedItems,
            activeVideoIndex = videoIndex,
            activeSlot = slot
        )
    }

    /**
     * Activates the second independent Trimming Box (Dual Trim) on [videoIndex].
     *
     * Smart budget handling:
     * - If spare timeline budget exists, places Part 2 in the largest unused part of the video.
     * - If budget is currently full because Part 1 on THIS video already holds >= 2s, automatically
     *   rebalances Part 1 to make room so the user can immediately adjust both boxes within 15:00.
     * - If other videos already consume the entire 15:00 budget (or clip slots are full), blocks
     *   addition and sets an explicit [PreEditSessionState.limitNotice].
     */
    fun enableSecondaryTrim(
        state: PreEditSessionState,
        videoIndex: Int
    ): PreEditSessionState {
        val item = state.items.getOrNull(videoIndex) ?: return state
        if (item.secondaryRange != null) {
            return state.copy(activeVideoIndex = videoIndex, activeSlot = TrimSlot.SECONDARY)
        }
        if (!item.included) {
            return state.copy(
                limitNotice = "Include this video first before adding Part 2."
            )
        }
        if (state.remainingClipSlots < 1) {
            return state.copy(
                limitNotice = "Maximum clip limit reached (${state.maxClipCount} clips)."
            )
        }

        val videoDur = item.candidate.durationMs
        if (videoDur < MIN_SEGMENT_MS * 2) {
            return state.copy(
                limitNotice = "Video is too short to split into two separate selections."
            )
        }

        var workingPrimary = item.primaryRange
        var budgetForPart2 = state.remainingDurationMs
        var notice: String? = null

        if (budgetForPart2 < MIN_SEGMENT_MS) {
            // Can we rebalance from Part 1 of THIS video?
            if (workingPrimary.durationMs >= MIN_SEGMENT_MS * 2) {
                val newPrimaryDur = workingPrimary.durationMs / 2L
                val freed = workingPrimary.durationMs - newPrimaryDur
                workingPrimary = TrimRangeMs(workingPrimary.startMs, workingPrimary.startMs + newPrimaryDur)
                budgetForPart2 = freed
                notice = "Adjusted Part 1 to fit both selections within the 15:00 limit."
            } else {
                return state.copy(
                    limitNotice = "15:00 timeline limit reached. Trim another clip to add Part 2."
                )
            }
        }

        val secondaryRange = placeSecondaryRange(
            videoDurationMs = videoDur,
            primary = workingPrimary,
            maxDurationMs = budgetForPart2
        )

        val updatedItem = item.copy(
            primaryRange = workingPrimary,
            secondaryRange = secondaryRange
        )
        val updatedItems = state.items.toMutableList().apply {
            this[videoIndex] = updatedItem
        }
        return state.copy(
            items = updatedItems,
            activeVideoIndex = videoIndex,
            activeSlot = TrimSlot.SECONDARY,
            limitNotice = notice
        )
    }

    fun disableSecondaryTrim(
        state: PreEditSessionState,
        videoIndex: Int
    ): PreEditSessionState {
        val item = state.items.getOrNull(videoIndex) ?: return state
        if (item.secondaryRange == null) return state
        val updatedItems = state.items.toMutableList().apply {
            this[videoIndex] = item.copy(secondaryRange = null)
        }
        return state.copy(
            items = updatedItems,
            activeVideoIndex = videoIndex,
            activeSlot = TrimSlot.PRIMARY,
            limitNotice = null
        )
    }

    /**
     * Toggles whether [videoIndex] is included in the final import batch.
     * Enforces 15-minute duration limit and clip slot limit when re-including a skipped video.
     */
    fun toggleIncludeVideo(
        state: PreEditSessionState,
        videoIndex: Int
    ): PreEditSessionState {
        val item = state.items.getOrNull(videoIndex) ?: return state
        if (item.included) {
            val updatedItems = state.items.toMutableList().apply {
                this[videoIndex] = item.copy(included = false, secondaryRange = null)
            }
            return state.copy(
                items = updatedItems,
                activeVideoIndex = videoIndex,
                activeSlot = TrimSlot.PRIMARY,
                limitNotice = null
            )
        }

        if (state.remainingClipSlots < 1) {
            return state.copy(
                activeVideoIndex = videoIndex,
                limitNotice = "Maximum clip limit reached (${state.maxClipCount} clips)."
            )
        }
        if (state.remainingDurationMs < MIN_SEGMENT_MS) {
            return state.copy(
                activeVideoIndex = videoIndex,
                limitNotice = "15:00 timeline limit reached. Trim another clip to include this video."
            )
        }

        val safeDur = item.candidate.durationMs.coerceAtLeast(MIN_SEGMENT_MS)
        val allocDur = min(safeDur, state.remainingDurationMs)
        val clampedStart = item.primaryRange.startMs.coerceIn(0L, (safeDur - allocDur).coerceAtLeast(0L))
        val newRange = TrimRangeMs(clampedStart, (clampedStart + allocDur).coerceAtMost(safeDur))
        val updatedItems = state.items.toMutableList().apply {
            this[videoIndex] = item.copy(
                included = true,
                primaryRange = newRange,
                secondaryRange = null
            )
        }
        val notice = if (allocDur < safeDur) {
            "Clip trimmed to ${formatTimeMs(allocDur)} to fit remaining 15:00 timeline budget."
        } else {
            null
        }
        return state.copy(
            items = updatedItems,
            activeVideoIndex = videoIndex,
            activeSlot = TrimSlot.PRIMARY,
            limitNotice = notice
        )
    }

    /**
     * Produces the ordered flat list of segments to import into Main Editor.
     * Strict order: Video 0 (Part 1, optional Part 2) -> Video 1 (Part 1, optional Part 2) -> ...
     * Strictly guarantees combined duration <= [PreEditSessionState.maxTotalDurationMs]
     * and total clip count <= [PreEditSessionState.maxClipCount].
     */
    fun collectConfirmedSegments(state: PreEditSessionState): List<ConfirmedImportSegment> {
        val result = mutableListOf<ConfirmedImportSegment>()
        var remainingMs = (state.maxTotalDurationMs - state.existingProjectDurationMs).coerceAtLeast(0L)
        var remainingSlots = (state.maxClipCount - state.existingClipCount).coerceAtLeast(0)

        for (item in state.items) {
            if (!item.included) continue
            if (remainingSlots <= 0 || remainingMs < MIN_SEGMENT_MS) break

            val p = item.primaryRange
            val pDur = min(p.durationMs, remainingMs)
            if (pDur >= MIN_SEGMENT_MS) {
                val pEnd = (p.startMs + pDur).coerceAtMost(item.candidate.durationMs)
                result.add(
                    ConfirmedImportSegment(
                        candidate = item.candidate,
                        startMs = p.startMs,
                        endMs = pEnd,
                        partIndex = 1
                    )
                )
                remainingMs = (remainingMs - (pEnd - p.startMs)).coerceAtLeast(0L)
                remainingSlots--
            }

            val s = item.secondaryRange
            if (s != null && remainingSlots > 0 && remainingMs >= MIN_SEGMENT_MS) {
                val sDur = min(s.durationMs, remainingMs)
                if (sDur >= MIN_SEGMENT_MS) {
                    val sEnd = (s.startMs + sDur).coerceAtMost(item.candidate.durationMs)
                    result.add(
                        ConfirmedImportSegment(
                            candidate = item.candidate,
                            startMs = s.startMs,
                            endMs = sEnd,
                            partIndex = 2
                        )
                    )
                    remainingMs = (remainingMs - (sEnd - s.startMs)).coerceAtLeast(0L)
                    remainingSlots--
                }
            }
        }
        return result
    }

    fun formatTimeMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%02d:%02d", mins, secs)
        }
    }

    fun formatPreciseTimeMs(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val tenths = (safe % 1000L) / 100L
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d.%d", hours, mins, secs, tenths)
        } else {
            String.format("%02d:%02d.%d", mins, secs, tenths)
        }
    }

    private fun placeSecondaryRange(
        videoDurationMs: Long,
        primary: TrimRangeMs,
        maxDurationMs: Long
    ): TrimRangeMs {
        val afterStart = primary.endMs
        val afterGap = (videoDurationMs - afterStart).coerceAtLeast(0L)
        val beforeGap = primary.startMs.coerceAtLeast(0L)
        val desiredMax = maxDurationMs.coerceAtLeast(MIN_SEGMENT_MS)

        // Prefer the unused region after Part 1; if too small, use the region before Part 1.
        return when {
            afterGap >= MIN_SEGMENT_MS && afterGap >= beforeGap -> {
                val len = min(afterGap, desiredMax)
                // If huge unused tail exists on a very long video, start cleanly after a small visual gap when room allows
                val gapOffset = if (afterGap - len >= 2_000L) min(afterGap - len, (afterGap - len) / 2L) else 0L
                val start = (afterStart + gapOffset).coerceAtMost(videoDurationMs - len)
                TrimRangeMs(start, start + len)
            }
            beforeGap >= MIN_SEGMENT_MS -> {
                val len = min(beforeGap, desiredMax)
                val start = (beforeGap - len).coerceAtLeast(0L) / 2L
                TrimRangeMs(start, start + len)
            }
            else -> {
                // Fallback when Part 1 covers nearly the entire video
                val len = min(videoDurationMs / 2L, desiredMax).coerceAtLeast(MIN_SEGMENT_MS)
                val start = (videoDurationMs - len).coerceAtLeast(0L)
                TrimRangeMs(start, min(videoDurationMs, start + len))
            }
        }
    }
}
