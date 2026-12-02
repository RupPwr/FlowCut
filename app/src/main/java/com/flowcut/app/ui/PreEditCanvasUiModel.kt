package com.flowcut.app.ui

import com.flowcut.app.storage.PreEditImportMode
import com.flowcut.app.storage.PreEditSelectionLogic
import com.flowcut.app.storage.PreEditSessionState
import com.flowcut.app.storage.PreEditVideoItem
import com.flowcut.app.storage.TrimRangeMs
import com.flowcut.app.storage.TrimSlot

/**
 * Pure-Kotlin presentation model for the Select & Trim Clips screen.
 * Keeps button labels, visibility flags, and budget formatting deterministic and unit-testable.
 */
data class PreEditHeaderUiState(
    val title: String,
    val subtitle: String?,
    val ctaLabel: String,
    val canConfirm: Boolean,
    val budgetLabel: String,
    val remainingLabel: String,
    val budgetProgress: Float,
    val isLimitReached: Boolean
)

data class PreEditActionBarUiState(
    val isClipIncluded: Boolean,
    val hasSecondaryCut: Boolean,
    val activeSlot: TrimSlot,
    val canPotentiallyAddSecondCut: Boolean,
    val showIncludeExcludeButton: Boolean,
    val includeExcludeLabel: String
)

object PreEditCanvasUiModel {

    fun buildHeader(session: PreEditSessionState): PreEditHeaderUiState {
        val clipCount = session.totalSelectedClipCount
        val ctaVerb = if (session.mode == PreEditImportMode.APPEND_TO_EDITOR) "Add" else "Import"
        val ctaLabel = if (clipCount > 0) "$ctaVerb ($clipCount)" else ctaVerb

        val subtitle = if (session.items.size > 1) {
            "Clip ${session.activeVideoIndex + 1} of ${session.items.size}"
        } else {
            null
        }

        val usedText = PreEditSelectionLogic.formatTimeMs(session.combinedProjectDurationMs)
        val maxText = PreEditSelectionLogic.formatTimeMs(session.maxTotalDurationMs)
        val budgetPrefix = if (session.existingProjectDurationMs > 0L) "Timeline" else "Selected"
        val budgetLabel = "$budgetPrefix $usedText / $maxText"

        val isFull = session.isDurationLimitReached
        val remainingLabel = if (isFull) {
            "Limit reached"
        } else {
            "${PreEditSelectionLogic.formatTimeMs(session.remainingDurationMs)} left"
        }

        val ratio = (session.combinedProjectDurationMs.toFloat() /
            session.maxTotalDurationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)

        return PreEditHeaderUiState(
            title = "Select & Trim",
            subtitle = subtitle,
            ctaLabel = ctaLabel,
            canConfirm = session.canConfirm,
            budgetLabel = budgetLabel,
            remainingLabel = remainingLabel,
            budgetProgress = ratio,
            isLimitReached = isFull
        )
    }

    fun buildActionBar(session: PreEditSessionState, activeItem: PreEditVideoItem): PreEditActionBarUiState {
        val hasSecond = activeItem.secondaryRange != null
        val canAddSecond = activeItem.included &&
            !hasSecond &&
            session.remainingClipSlots >= 1 &&
            activeItem.candidate.durationMs >= PreEditSelectionLogic.MIN_SEGMENT_MS * 2 &&
            (!session.isDurationLimitReached || activeItem.primaryRange.durationMs >= PreEditSelectionLogic.MIN_SEGMENT_MS * 2)

        val showIncludeExclude = session.items.size > 1 || !activeItem.included
        val includeExcludeLabel = if (activeItem.included) "Exclude" else "Include"

        return PreEditActionBarUiState(
            isClipIncluded = activeItem.included,
            hasSecondaryCut = hasSecond,
            activeSlot = session.activeSlot,
            canPotentiallyAddSecondCut = canAddSecond,
            showIncludeExcludeButton = showIncludeExclude,
            includeExcludeLabel = includeExcludeLabel
        )
    }

    fun activeRange(item: PreEditVideoItem?, activeSlot: TrimSlot): TrimRangeMs {
        if (item == null) return TrimRangeMs(0L, PreEditSelectionLogic.MIN_SEGMENT_MS)
        return if (activeSlot == TrimSlot.SECONDARY && item.secondaryRange != null) {
            item.secondaryRange
        } else {
            item.primaryRange
        }
    }

    fun siblingGhostRange(item: PreEditVideoItem?, activeSlot: TrimSlot): TrimRangeMs? {
        if (item == null || item.secondaryRange == null) return null
        return if (activeSlot == TrimSlot.SECONDARY) item.primaryRange else item.secondaryRange
    }

    fun clipQueueCaption(item: PreEditVideoItem): String = when {
        !item.included -> "Excluded"
        item.secondaryRange != null -> "2 cuts · ${PreEditSelectionLogic.formatTimeMs(item.selectedDurationMs)}"
        else -> PreEditSelectionLogic.formatTimeMs(item.selectedDurationMs)
    }
}
