package com.flowcut.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreEditSelectionLogicTest {

    private fun candidate(
        id: String,
        durationMin: Int,
        durationExtraSec: Int = 0
    ): PreEditVideoCandidate = PreEditVideoCandidate(
        id = id,
        uriString = "content://media/video/$id",
        displayName = "Video_$id.mp4",
        durationMs = (durationMin * 60_000L) + (durationExtraSec * 1_000L),
        rawWidth = 1920,
        rawHeight = 1080,
        rotation = 0,
        displayWidth = 1920,
        displayHeight = 1080,
        frameRate = 30,
        videoMime = "video/avc",
        fileSizeBytes = 250L * 1024L * 1024L
    )

    @Test
    fun needsPreEditCanvas_triggersForSingleOver15MinOrCombinedOver15Min() {
        val shortA = candidate("a", durationMin = 6)
        val shortB = candidate("b", durationMin = 8)
        val shortC = candidate("c", durationMin = 4)
        val long20m = candidate("long", durationMin = 20)

        // Short clips totaling <= 15m go straight to Editor
        assertFalse(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortA, shortB)))
        // Single > 15m video MUST open Pre-Editing Canvas instead of rejecting
        assertTrue(PreEditSelectionLogic.needsPreEditCanvas(listOf(long20m)))
        // Multiple short clips totaling > 15m MUST open Pre-Editing Canvas
        assertTrue(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortA, shortB, shortC)))
        // Appending 6m video to an existing 10m project exceeds 15m -> opens Pre-Editing Canvas
        assertTrue(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortA), existingProjectDurationMs = 10 * 60_000L))
        // Appending 4m video to an existing 10m project fits -> direct import
        assertFalse(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortC), existingProjectDurationMs = 10 * 60_000L))
    }

    @Test
    fun singleLongVideo_initializesClampedTo15MinAndTrimsAccurately() {
        val long25m = candidate("v1", durationMin = 25)
        var state = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.NEW_PROJECT,
            candidates = listOf(long25m)
        )

        assertEquals(1, state.items.size)
        assertTrue(state.items[0].included)
        assertEquals(0L, state.items[0].primaryRange.startMs)
        assertEquals(15 * 60_000L, state.items[0].primaryRange.endMs)
        assertEquals(15 * 60_000L, state.combinedProjectDurationMs)
        assertTrue(state.isDurationLimitReached)

        // User trims to [03:00 .. 08:00] (5 minutes)
        state = PreEditSelectionLogic.updateRange(
            state = state,
            videoIndex = 0,
            slot = TrimSlot.PRIMARY,
            requestedStartMs = 3 * 60_000L,
            requestedEndMs = 8 * 60_000L,
            anchorIsLeft = false
        )
        assertEquals(3 * 60_000L, state.items[0].primaryRange.startMs)
        assertEquals(8 * 60_000L, state.items[0].primaryRange.endMs)
        assertEquals(5 * 60_000L, state.totalSelectedDurationMs)
        assertEquals(10 * 60_000L, state.remainingDurationMs)

        // Sliding window preserves exact 5m duration
        state = PreEditSelectionLogic.slideRange(state, videoIndex = 0, slot = TrimSlot.PRIMARY, deltaMs = 4 * 60_000L)
        assertEquals(7 * 60_000L, state.items[0].primaryRange.startMs)
        assertEquals(12 * 60_000L, state.items[0].primaryRange.endMs)

        // Trying to expand past 15m clamps strictly to 15m with notice
        state = PreEditSelectionLogic.updateRange(
            state = state,
            videoIndex = 0,
            slot = TrimSlot.PRIMARY,
            requestedStartMs = 2 * 60_000L,
            requestedEndMs = 22 * 60_000L,
            anchorIsLeft = false
        )
        assertEquals(15 * 60_000L, state.items[0].primaryRange.durationMs)
        assertNotNull(state.limitNotice)
    }

    @Test
    fun dualTrim_enablesTwoIndependentBoxesAndProducesTwoSeparateClipsInOrder() {
        val long30m = candidate("v1", durationMin = 30)
        var state = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.NEW_PROJECT,
            candidates = listOf(long30m)
        )

        // Case A: Part 1 currently occupies full 15:00 -> enabling Part 2 rebalances Part 1 cleanly so both fit within 15:00
        state = PreEditSelectionLogic.enableSecondaryTrim(state, videoIndex = 0)
        assertNotNull(state.items[0].secondaryRange)
        assertEquals(TrimSlot.SECONDARY, state.activeSlot)
        assertEquals(2, state.totalSelectedClipCount)
        assertTrue(state.combinedProjectDurationMs <= PreEditSelectionLogic.MAX_TOTAL_DURATION_MS)
        assertEquals(7 * 60_000L + 30_000L, state.items[0].primaryRange.durationMs)
        assertEquals(7 * 60_000L + 30_000L, state.items[0].secondaryRange!!.durationMs)

        // Independently adjust Part 1 to [01:00 .. 05:00] (4m) and Part 2 to [20:00 .. 26:00] (6m)
        state = PreEditSelectionLogic.updateRange(state, 0, TrimSlot.PRIMARY, 1 * 60_000L, 5 * 60_000L, false)
        state = PreEditSelectionLogic.updateRange(state, 0, TrimSlot.SECONDARY, 20 * 60_000L, 26 * 60_000L, false)

        assertEquals(10 * 60_000L, state.totalSelectedDurationMs)
        assertEquals(5 * 60_000L, state.remainingDurationMs)

        // Trying to stretch Part 2 to 12m (4m + 12m = 16m > 15m) clamps Part 2 strictly to 11m
        state = PreEditSelectionLogic.updateRange(state, 0, TrimSlot.SECONDARY, 16 * 60_000L, 28 * 60_000L, false)
        assertEquals(11 * 60_000L, state.items[0].secondaryRange!!.durationMs)
        assertEquals(15 * 60_000L, state.combinedProjectDurationMs)

        val segments = PreEditSelectionLogic.collectConfirmedSegments(state)
        assertEquals(2, segments.size)
        assertEquals(1, segments[0].partIndex)
        assertEquals(1 * 60_000L, segments[0].startMs)
        assertEquals(5 * 60_000L, segments[0].endMs)
        assertEquals(2, segments[1].partIndex)
        assertEquals(16 * 60_000L, segments[1].startMs)
        assertEquals(27 * 60_000L, segments[1].endMs)

        // Disabling Part 2 restores single-clip state
        state = PreEditSelectionLogic.disableSecondaryTrim(state, videoIndex = 0)
        assertNull(state.items[0].secondaryRange)
        assertEquals(1, state.totalSelectedClipCount)
    }

    @Test
    fun multipleVideos_preservesOrderEnforces15MinCombinedBudgetAndBlocksOverflow() {
        val v1 = candidate("1", durationMin = 4)   // short
        val v2 = candidate("2", durationMin = 22)  // long > 15m
        val v3 = candidate("3", durationMin = 6)   // short
        val v4 = candidate("4", durationMin = 18)  // long > 15m

        var state = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.NEW_PROJECT,
            candidates = listOf(v1, v2, v3, v4)
        )

        // Auto-focuses first video needing attention (v2 at index 1)
        assertEquals(1, state.activeVideoIndex)
        // Initial allocation: v1=4m, v2=11m (clamped), v3=paused, v4=paused -> total 15:00
        assertTrue(state.items[0].included)
        assertEquals(4 * 60_000L, state.items[0].selectedDurationMs)
        assertTrue(state.items[1].included)
        assertEquals(11 * 60_000L, state.items[1].selectedDurationMs)
        assertFalse(state.items[2].included)
        assertFalse(state.items[3].included)
        assertEquals(15 * 60_000L, state.combinedProjectDurationMs)

        // Attempting to include v3 while 15:00 limit is full is blocked with clear notice
        state = PreEditSelectionLogic.toggleIncludeVideo(state, videoIndex = 2)
        assertFalse(state.items[2].included)
        assertNotNull(state.limitNotice)

        // Trim v2 down to [05:00 .. 08:00] (3m) -> total = 7m, remaining = 8m
        state = PreEditSelectionLogic.updateRange(state, 1, TrimSlot.PRIMARY, 5 * 60_000L, 8 * 60_000L, false)
        assertEquals(8 * 60_000L, state.remainingDurationMs)

        // Now include v3 (6m) -> total = 13m, remaining = 2m
        state = PreEditSelectionLogic.toggleIncludeVideo(state, videoIndex = 2)
        assertTrue(state.items[2].included)
        assertEquals(6 * 60_000L, state.items[2].selectedDurationMs)
        assertEquals(2 * 60_000L, state.remainingDurationMs)

        // Now include v4 (18m) -> capped automatically to remaining 2m! Total = 15:00
        state = PreEditSelectionLogic.toggleIncludeVideo(state, videoIndex = 3)
        assertTrue(state.items[3].included)
        assertEquals(2 * 60_000L, state.items[3].selectedDurationMs)
        assertEquals(15 * 60_000L, state.combinedProjectDurationMs)

        // Add Dual Trim on v2 (currently 3m, total 15m -> rebalances v2 into two 1.5m clips)
        state = PreEditSelectionLogic.enableSecondaryTrim(state, videoIndex = 1)
        assertEquals(5, state.totalSelectedClipCount)
        assertEquals(15 * 60_000L, state.combinedProjectDurationMs)

        // Confirm preserves strict order: v1, v2-part1, v2-part2, v3, v4
        val segments = PreEditSelectionLogic.collectConfirmedSegments(state)
        assertEquals(listOf("1", "2", "2", "3", "4"), segments.map { it.candidate.id })
        assertEquals(listOf(1, 1, 2, 1, 1), segments.map { it.partIndex })
        assertEquals(15 * 60_000L, segments.sumOf { it.durationMs })
    }

    @Test
    fun appendToExistingProject_respectsExistingTimelineDurationAndClipSlots() {
        val long20m = candidate("extra", durationMin = 20)
        var state = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.APPEND_TO_EDITOR,
            candidates = listOf(long20m),
            existingProjectDurationMs = 11 * 60_000L,
            existingClipCount = 29,
            maxClipCount = 30
        )

        // Remaining duration = 4m, remaining clip slots = 1
        assertEquals(4 * 60_000L, state.totalSelectedDurationMs)
        assertEquals(15 * 60_000L, state.combinedProjectDurationMs)
        assertEquals(0, state.remainingClipSlots)

        // Dual trim must be blocked because clip limit (30) is full
        state = PreEditSelectionLogic.enableSecondaryTrim(state, videoIndex = 0)
        assertNull(state.items[0].secondaryRange)
        assertNotNull(state.limitNotice)
        assertTrue(state.canConfirm)
    }

    @Test
    fun formatTimeMs_formatsMinutesAndHoursCleanly() {
        assertEquals("00:00", PreEditSelectionLogic.formatTimeMs(0L))
        assertEquals("04:05", PreEditSelectionLogic.formatTimeMs(245_000L))
        assertEquals("15:00", PreEditSelectionLogic.formatTimeMs(900_000L))
        assertEquals("1:05:09", PreEditSelectionLogic.formatTimeMs(3_909_000L))
    }
}
