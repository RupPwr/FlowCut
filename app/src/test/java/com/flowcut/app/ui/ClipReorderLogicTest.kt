package com.flowcut.app.ui

import com.flowcut.app.model.Clip
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipReorderLogicTest {

    private fun clip(id: String, durationMs: Long = 3000L): Clip =
        Clip(id = id, path = "/tmp/$id.mp4", durationMs = durationMs, width = 1080, height = 1920, rotation = 0)

    @Test
    fun reorderListMovesForwardBackwardAndIgnoresInvalidBounds() {
        val initial = listOf("A", "B", "C", "D")
        assertEquals(listOf("B", "C", "A", "D"), ClipReorderLogic.reorderList(initial, 0, 2))
        assertEquals(listOf("D", "A", "B", "C"), ClipReorderLogic.reorderList(initial, 3, 0))
        assertEquals(listOf("A", "C", "B", "D"), ClipReorderLogic.reorderList(initial, 2, 1))
        assertEquals(initial, ClipReorderLogic.reorderList(initial, 1, 1))
        assertEquals(initial, ClipReorderLogic.reorderList(initial, -1, 2))
        assertEquals(initial, ClipReorderLogic.reorderList(initial, 0, 9))
        assertEquals(emptyList<String>(), ClipReorderLogic.reorderList(emptyList<String>(), 0, 0))
    }

    @Test
    fun permutationAndOrderChangeValidation() {
        val original = listOf("c1", "c2", "c3")
        assertTrue(ClipReorderLogic.isValidPermutation(original, listOf("c3", "c1", "c2")))
        assertFalse(ClipReorderLogic.isValidPermutation(original, listOf("c1", "c1", "c2")))
        assertFalse(ClipReorderLogic.isValidPermutation(original, listOf("c1", "c2")))
        assertFalse(ClipReorderLogic.isValidPermutation(original, listOf("c1", "c2", "c9")))

        assertFalse(ClipReorderLogic.hasOrderChanged(original, listOf("c1", "c2", "c3")))
        assertTrue(ClipReorderLogic.hasOrderChanged(original, listOf("c2", "c1", "c3")))
    }

    @Test
    fun remapTransitionsPreservesIntactAdjacentPairsAndResetsBrokenPairs() {
        val a = clip("A", 4000L)
        val b = clip("B", 3000L)
        val c = clip("C", 2000L)
        val originalClips = listOf(a, b, c)
        val tAB = Transition(TransitionType.FADE, 800L)
        val tBC = Transition(TransitionType.SLIDE, 600L)

        // Move C to front -> [C, A, B]: (C, A) is new -> NONE; (A, B) stayed intact -> preserves tAB
        val reordered = listOf(c, a, b)
        val remapped = ClipReorderLogic.remapTransitionsForReorder(
            originalClips = originalClips,
            reorderedClips = reordered,
            originalTransitions = listOf(tAB, tBC)
        )

        assertEquals(2, remapped.size)
        assertEquals(TransitionType.NONE, remapped[0].type)
        assertEquals(0L, remapped[0].durationMs)
        assertEquals(TransitionType.FADE, remapped[1].type)
        assertEquals(800L, remapped[1].durationMs)
    }

    @Test
    fun remapJunctionModesPreservesOnlyIntactPairs() {
        val a = clip("A")
        val b = clip("B")
        val c = clip("C")
        val original = listOf(a, b, c)
        val reordered = listOf(c, a, b)

        val remapped = ClipReorderLogic.remapJunctionModesForReorder(
            originalClips = original,
            reorderedClips = reordered,
            existingModes = mapOf(0 to 4, 1 to 7)
        )

        // Pair (A, B) moved from junction 0 -> junction 1; pair (B, C) was broken
        assertEquals(mapOf(1 to 4), remapped)
    }

    @Test
    fun resolveSyncedPlayheadMsAfterReorderTracksFocusedClipStart() {
        val a = clip("A", 3000L)
        val b = clip("B", 4000L)
        val c = clip("C", 2000L)
        val reordered = listOf(b, c, a)
        val transitions = listOf(
            Transition(TransitionType.NONE, 0L),
            Transition(TransitionType.NONE, 0L)
        )

        // Focus clip A -> now starts at 4000 + 2000 = 6000ms
        assertEquals(
            6000L,
            ClipReorderLogic.resolveSyncedPlayheadMsAfterReorder(
                reorderedClips = reordered,
                reorderedTransitions = transitions,
                focusClipId = "A",
                previousPlayheadMs = 1500L
            )
        )

        // Focus clip B -> now starts at 0ms
        assertEquals(
            0L,
            ClipReorderLogic.resolveSyncedPlayheadMsAfterReorder(
                reorderedClips = reordered,
                reorderedTransitions = transitions,
                focusClipId = "B",
                previousPlayheadMs = 5000L
            )
        )

        // No focus clip -> clamps previous playhead cleanly into new total duration (9000ms)
        assertEquals(
            9000L,
            ClipReorderLogic.resolveSyncedPlayheadMsAfterReorder(
                reorderedClips = reordered,
                reorderedTransitions = transitions,
                focusClipId = null,
                previousPlayheadMs = 15000L
            )
        )
    }

    @Test
    fun dragOffsetAfterSwapPreservesVisualPositionWithZeroJump() {
        // Card originally at slot (0, 0), dragged by (+110, +20) -> visual at (110, 20)
        // Swaps into slot (100, 0) -> new dragOffset must be (+10, +20) so 100 + 10 = 110 (zero jump)
        val (newX, newY) = ClipReorderLogic.computeDragOffsetAfterSwap(
            currentDragOffsetX = 110f,
            currentDragOffsetY = 20f,
            fromSlotX = 0,
            fromSlotY = 0,
            toSlotX = 100,
            toSlotY = 0
        )
        assertEquals(10f, newX, 0.0001f)
        assertEquals(20f, newY, 0.0001f)
        assertEquals(110f, 100f + newX, 0.0001f)
    }

    @Test
    fun formatClipDurationAndImageExtensionDetection() {
        assertEquals("0.0s", ClipReorderLogic.formatClipDurationMs(0L))
        assertEquals("3.2s", ClipReorderLogic.formatClipDurationMs(3250L))
        assertEquals("1:05", ClipReorderLogic.formatClipDurationMs(65_000L))

        assertTrue(ClipReorderLogic.isImagePath("/storage/photo.JPG"))
        assertTrue(ClipReorderLogic.isImagePath("/storage/frame.webp"))
        assertFalse(ClipReorderLogic.isImagePath("/storage/clip.mp4"))
    }
}
