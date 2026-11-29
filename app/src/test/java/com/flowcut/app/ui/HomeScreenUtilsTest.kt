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
}
