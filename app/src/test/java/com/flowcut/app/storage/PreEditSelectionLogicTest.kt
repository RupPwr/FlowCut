package com.flowcut.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreEditSelectionLogicTest {

    private fun candidate(
        id: String,
        durationMs: Long,
        name: String = "$id.mp4"
    ): PreEditVideoCandidate = PreEditVideoCandidate(
        id = id,
        uriString = "content://media/$id",
        displayName = name,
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
    fun needsPreEditCanvas_triggersForSingleOver15MinOrCombinedOver15Min() {
        val shortA = candidate("a", 6 * 60_000L)
        val shortB = candidate("b", 7 * 60_000L)
        val shortC = candidate("c", 4 * 60_000L)
        val long20m = candidate("long", 20 * 60_000L)

        assertFalse(PreEditSelectionLogic.needsPreEditCanvas(emptyList()))
        assertFalse(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortA, shortB)))
        assertTrue(PreEditSelectionLogic.needsPreEditCanvas(listOf(long20m)))
        assertTrue(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortA, shortB, shortC)))
        assertTrue(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortA), existingProjectDurationMs = 10 * 60_000L))
        assertFalse(PreEditSelectionLogic.needsPreEditCanvas(listOf(shortC), existingProjectDurationMs = 10 * 60_000L))
    }

    @Test
    fun singleLongVideo_initializesAndTrimsStartAndEndWithin15MinLimit() {
        val long30m = candidate("long", 30 * 60_000L)
        var state = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.NEW_PROJECT,
            candidates = listOf(long30m)
        )

        assertEquals(1, state.items.size)
        assertTrue(state.items[0].included)
        assertEquals(0L, state.items[0].primaryRange.startMs)
        assertEquals(PreEditSelectionLogic.MAX_TOTAL_DURATION_MS, state.items[0].primaryRange.endMs)
        assertTrue(state.canConfirm)

        // Trim start & end cleanly
        state = PreEditSelectionLogic.updateRange(
            state = state,
            videoIndex = 0,
            requestedStartMs = 2 * 60_000L,
            requestedEndMs = 10 * 60_000L,
            anchorIsLeft = false
        )
        assertEquals(2 * 60_000L, state.items[0].primaryRange.startMs)
        assertEquals(10 * 60_000L, state.items[0].primaryRange.endMs)
        assertEquals(8 * 60_000L, state.totalSelectedDurationMs)

        // Slide trimmed window preserving exact duration
        state = PreEditSelectionLogic.slideRange(state, videoIndex = 0, deltaMs = 4 * 60_000L)
        assertEquals(6 * 60_000L, state.items[0].primaryRange.startMs)
        assertEquals(14 * 60_000L, state.items[0].primaryRange.endMs)

        // Attempting to expand beyond 15 minutes clamps cleanly
        state = PreEditSelectionLogic.updateRange(
            state = state,
            videoIndex = 0,
            requestedStartMs = 6 * 60_000L,
            requestedEndMs = 25 * 60_000L,
            anchorIsLeft = false
        )
        assertEquals(PreEditSelectionLogic.MAX_TOTAL_DURATION_MS, state.items[0].primaryRange.durationMs)
        assertEquals(21 * 60_000L, state.items[0].primaryRange.endMs)

        val segments = PreEditSelectionLogic.collectConfirmedSegments(state)
        assertEquals(1, segments.size)
        assertEquals(6 * 60_000L, segments[0].startMs)
        assertEquals(21 * 60_000L, segments[0].endMs)
        assertEquals(1, segments[0].partIndex)
    }

    @Test
    fun multiVideoSelection_preservesExactOrderAndEnforces15MinCombinedBudget() {
        val v1 = candidate("v1", 6 * 60_000L)
        val v2 = candidate("v2", 12 * 60_000L)
        val v3 = candidate("v3", 5 * 60_000L)
        val v4 = candidate("v4", 3 * 60_000L)

        var state = PreEditSelectionLogic.createInitialSession(
            mode = PreEditImportMode.NEW_PROJECT,
            candidates = listOf(v1, v2, v3, v4)
        )

        assertTrue(state.items[0].included)
        assertEquals(6 * 60_000L, state.items[0].primaryRange.durationMs)
        assertTrue(state.items[1].included)
        assertEquals(9 * 60_000L, state.items[1].primaryRange.durationMs)
        assertFalse(state.items[2].included)
        assertFalse(state.items[3].included)
        assertEquals(PreEditSelectionLogic.MAX_TOTAL_DURATION_MS, state.totalSelectedDurationMs)

        // Cannot include v3 while full
        state = PreEditSelectionLogic.toggleIncludeVideo(state, videoIndex = 2)
        assertFalse(state.items[2].included)

        // Trim v2 down to 3 min -> frees 6 min
        state = PreEditSelectionLogic.updateRange(state, 1, 5 * 60_000L, 8 * 60_000L, false)
        assertEquals(6 * 60_000L, state.remainingDurationMs)

        // Include v3 (5 min) and v4 (clamped to remaining 1 min)
        state = PreEditSelectionLogic.toggleIncludeVideo(state, videoIndex = 2)
        assertTrue(state.items[2].included)
        assertEquals(5 * 60_000L, state.items[2].primaryRange.durationMs)

        state = PreEditSelectionLogic.toggleIncludeVideo(state, videoIndex = 3)
        assertTrue(state.items[3].included)
        assertEquals(1 * 60_000L, state.items[3].primaryRange.durationMs)
        assertEquals(PreEditSelectionLogic.MAX_TOTAL_DURATION_MS, state.totalSelectedDurationMs)

        val segments = PreEditSelectionLogic.collectConfirmedSegments(state)
        assertEquals(listOf("v1", "v2", "v3", "v4"), segments.map { it.candidate.id })
        assertTrue(segments.sumOf { it.durationMs } <= PreEditSelectionLogic.MAX_TOTAL_DURATION_MS)
    }

    @Test
    fun formatHelpers_produceExpectedTimestampFormats() {
        assertEquals("00:00", PreEditSelectionLogic.formatTimeMs(0L))
        assertEquals("04:05", PreEditSelectionLogic.formatTimeMs(245_000L))
        assertEquals("15:00", PreEditSelectionLogic.formatTimeMs(900_000L))
        assertEquals("1:05:09", PreEditSelectionLogic.formatTimeMs(3_909_000L))

        assertEquals("0:00.0", PreEditSelectionLogic.formatCompactPreciseTimeMs(0L))
        assertEquals("3:19.7", PreEditSelectionLogic.formatCompactPreciseTimeMs(199_700L))
        assertEquals("15:39.0", PreEditSelectionLogic.formatCompactPreciseTimeMs(939_000L))
    }
}
