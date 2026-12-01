package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeScreenUtilsTest {

    @Test
    fun formatDraftDuration_formatsTenthsMinutesAndClampsNegatives() {
        assertEquals("0:00.0", HomeScreenUtils.formatDraftDuration(-500L))
        assertEquals("0:00.0", HomeScreenUtils.formatDraftDuration(0L))
        assertEquals("0:02.5", HomeScreenUtils.formatDraftDuration(2500L))
        assertEquals("0:15.5", HomeScreenUtils.formatDraftDuration(15520L))
        assertEquals("0:50.3", HomeScreenUtils.formatDraftDuration(50300L))
        assertEquals("1:18.0", HomeScreenUtils.formatDraftDuration(78000L))
        assertEquals("1:00.0", HomeScreenUtils.formatDraftDuration(59960L))
    }

    @Test
    fun selectionHelpers_toggleSelectAllAndPruneWorkCorrectly() {
        val allIds = listOf("d1", "d2", "d3")

        val afterFirst = HomeScreenUtils.toggleDraftSelection(emptySet(), "d2")
        assertEquals(setOf("d2"), afterFirst)

        val afterSecond = HomeScreenUtils.toggleDraftSelection(afterFirst, "d1")
        assertEquals(setOf("d2", "d1"), afterSecond)

        val afterDeselect = HomeScreenUtils.toggleDraftSelection(afterSecond, "d2")
        assertEquals(setOf("d1"), afterDeselect)

        val allSelected = HomeScreenUtils.toggleSelectAllDrafts(afterDeselect, allIds)
        assertEquals(setOf("d1", "d2", "d3"), allSelected)

        val noneSelected = HomeScreenUtils.toggleSelectAllDrafts(allSelected, allIds)
        assertEquals(emptySet<String>(), noneSelected)

        val pruned = HomeScreenUtils.pruneSelection(setOf("d1", "d2", "deleted"), listOf("d2", "d3"))
        assertEquals(setOf("d2"), pruned)
    }
}
