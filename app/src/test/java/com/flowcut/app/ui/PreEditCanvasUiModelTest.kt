package com.flowcut.app.ui

import com.flowcut.app.storage.PreEditImportMode
import com.flowcut.app.storage.PreEditSelectionLogic
import com.flowcut.app.storage.PreEditVideoCandidate
import com.flowcut.app.storage.TrimRangeMs
import com.flowcut.app.storage.TrimSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreEditCanvasUiModelTest {

    private fun candidate(id: String, durationMs: Long): PreEditVideoCandidate =
        PreEditVideoCandidate(
            id = id,
            uriString = "content://media/$id",
            displayName = "$id.mp4",
            durationMs = durationMs,
            rawWidth = 1080,
            rawHeight = 1920,
            rotation = 0,
            displayWidth = 1080,
            displayHeight = 1920,
            frameRate = 30,
            videoMime = "video/avc",
            fileSizeBytes = 10_000_000L
        )

    @Test
    fun singleOverLimitVideo_buildsCleanHeaderAndActionBar() {
        val session = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.NEW_PROJECT,
            candidates = listOf(candidate("v1", 20 * 60_000L))
        )

        val header = PreEditCanvasUiModel.buildHeader(session)
        assertEquals("Select & Trim", header.title)
        assertNull(header.subtitle)
        assertEquals("Import (1)", header.ctaLabel)
        assertTrue(header.canConfirm)
        assertEquals("Selected 15:00 / 15:00", header.budgetLabel)
        assertEquals("Limit reached", header.remainingLabel)
        assertTrue(header.isLimitReached)
        assertEquals(1.0f, header.budgetProgress, 1e-5f)

        val activeItem = session.activeItem!!
        val actionBar = PreEditCanvasUiModel.buildActionBar(session, activeItem)
        assertTrue(actionBar.isClipIncluded)
        assertFalse(actionBar.hasSecondaryCut)
        assertTrue(actionBar.canPotentiallyAddSecondCut)
        assertFalse(actionBar.showIncludeExcludeButton)
    }

    @Test
    fun dualTrimAndAppendMode_updatesActiveRangeGhostRangeAndCaptions() {
        var session = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.APPEND_TO_EDITOR,
            candidates = listOf(candidate("v1", 12 * 60_000L), candidate("v2", 10 * 60_000L)),
            existingProjectDurationMs = 5 * 60_000L
        )
        // Trim clip 1 to 4 minutes and enable Part 2
        session = PreEditSelectionLogic.updateRange(
            state = session,
            videoIndex = 0,
            slot = TrimSlot.PRIMARY,
            requestedStartMs = 0L,
            requestedEndMs = 4 * 60_000L,
            anchorIsLeft = false
        )
        session = PreEditSelectionLogic.enableSecondaryTrim(session, videoIndex = 0)

        val header = PreEditCanvasUiModel.buildHeader(session)
        assertEquals("Clip 1 of 2", header.subtitle)
        assertEquals("Add (2)", header.ctaLabel)
        assertTrue(header.budgetLabel.startsWith("Timeline "))

        val item0 = session.items[0]
        val actionBar = PreEditCanvasUiModel.buildActionBar(session, item0)
        assertTrue(actionBar.hasSecondaryCut)
        assertEquals(TrimSlot.SECONDARY, actionBar.activeSlot)
        assertTrue(actionBar.showIncludeExcludeButton)
        assertEquals("Exclude", actionBar.includeExcludeLabel)

        val activeR = PreEditCanvasUiModel.activeRange(item0, session.activeSlot)
        val ghostR = PreEditCanvasUiModel.siblingGhostRange(item0, session.activeSlot)
        assertEquals(item0.secondaryRange, activeR)
        assertEquals(TrimRangeMs(0L, 4 * 60_000L), ghostR)

        assertTrue(PreEditCanvasUiModel.clipQueueCaption(item0).startsWith("2 cuts · "))

        // Excluded clip shows clean "Excluded" caption and "Include" action label
        val item1 = session.items[1]
        assertFalse(item1.included)
        assertEquals("Excluded", PreEditCanvasUiModel.clipQueueCaption(item1))
        val excludedBar = PreEditCanvasUiModel.buildActionBar(session, item1)
        assertEquals("Include", excludedBar.includeExcludeLabel)
        assertTrue(excludedBar.showIncludeExcludeButton)
    }
}
