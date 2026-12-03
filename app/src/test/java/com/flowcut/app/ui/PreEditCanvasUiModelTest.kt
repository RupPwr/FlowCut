package com.flowcut.app.ui

import com.flowcut.app.storage.PreEditImportMode
import com.flowcut.app.storage.PreEditSelectionLogic
import com.flowcut.app.storage.PreEditVideoCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreEditCanvasUiModelTest {

    private fun candidate(id: String, durationMs: Long): PreEditVideoCandidate =
        PreEditVideoCandidate(
            id = id,
            uriString = "content://media/$id",
            displayName = "$id.mp4",
            durationMs = durationMs,
            rawWidth = 1920,
            rawHeight = 1080,
            rotation = 0,
            displayWidth = 1920,
            displayHeight = 1080,
            frameRate = 30,
            videoMime = "video/avc",
            fileSizeBytes = 1024L
        )

    @Test
    fun singleLongVideo_buildsCleanImportTrimUiState() {
        var session = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.NEW_PROJECT,
            candidates = listOf(candidate("long", 20 * 60_000L))
        )

        session = PreEditSelectionLogic.updateRange(
            state = session,
            videoIndex = 0,
            requestedStartMs = 199_700L, // 3:19.7
            requestedEndMs = 939_000L,   // 15:39.0 -> 12:19.3
            anchorIsLeft = false
        )

        val uiState = PreEditCanvasUiModel.buildTrimUiState(session)
        assertEquals("Import", uiState.headerTitle)
        assertTrue(uiState.canConfirm)
        assertEquals("3:19.7", uiState.startTimeLabel)
        assertEquals("Total 12:19.3", uiState.totalDurationLabel)
        assertEquals("15:39.0", uiState.endTimeLabel)
        assertFalse(uiState.showMultiClipStrip)
    }

    @Test
    fun appendModeMultiClip_usesAddTitleAndShowsMultiClipStrip() {
        val session = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.APPEND_TO_EDITOR,
            candidates = listOf(
                candidate("a", 8 * 60_000L),
                candidate("b", 10 * 60_000L)
            )
        )

        val uiState = PreEditCanvasUiModel.buildTrimUiState(session)
        assertEquals("Add", uiState.headerTitle)
        assertTrue(uiState.canConfirm)
        assertTrue(uiState.showMultiClipStrip)

        val item0 = session.items[0]
        assertEquals("08:00", PreEditCanvasUiModel.clipQueueCaption(item0))

        val excluded = PreEditSelectionLogic.toggleIncludeVideo(session, videoIndex = 1).items[1]
        assertEquals("Excluded", PreEditCanvasUiModel.clipQueueCaption(excluded))
    }
}
