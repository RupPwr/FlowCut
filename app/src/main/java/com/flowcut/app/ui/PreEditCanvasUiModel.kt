package com.flowcut.app.ui

import com.flowcut.app.storage.PreEditImportMode
import com.flowcut.app.storage.PreEditSelectionLogic
import com.flowcut.app.storage.PreEditSessionState
import com.flowcut.app.storage.PreEditVideoItem
import com.flowcut.app.storage.TrimRangeMs

/**
 * Pure-Kotlin presentation model for the simple Select & Trim screen.
 */
data class PreEditTrimUiState(
    val headerTitle: String,
    val canConfirm: Boolean,
    val startTimeLabel: String,
    val totalDurationLabel: String,
    val endTimeLabel: String,
    val showMultiClipStrip: Boolean
)

object PreEditCanvasUiModel {

    fun buildTrimUiState(session: PreEditSessionState): PreEditTrimUiState {
        val activeRange = activeRange(session.activeItem)
        val headerTitle = if (session.mode == PreEditImportMode.APPEND_TO_EDITOR) "Add" else "Import"
        val startText = PreEditSelectionLogic.formatCompactPreciseTimeMs(activeRange.startMs)
        val endText = PreEditSelectionLogic.formatCompactPreciseTimeMs(activeRange.endMs)
        val totalText = "Total ${PreEditSelectionLogic.formatCompactPreciseTimeMs(activeRange.durationMs)}"

        return PreEditTrimUiState(
            headerTitle = headerTitle,
            canConfirm = session.canConfirm,
            startTimeLabel = startText,
            totalDurationLabel = totalText,
            endTimeLabel = endText,
            showMultiClipStrip = session.items.size > 1
        )
    }

    fun activeRange(item: PreEditVideoItem?): TrimRangeMs {
        if (item == null) return TrimRangeMs(0L, PreEditSelectionLogic.MIN_SEGMENT_MS)
        return item.primaryRange
    }

    fun clipQueueCaption(item: PreEditVideoItem): String = if (!item.included) {
        "Excluded"
    } else {
        PreEditSelectionLogic.formatTimeMs(item.selectedDurationMs)
    }
}
