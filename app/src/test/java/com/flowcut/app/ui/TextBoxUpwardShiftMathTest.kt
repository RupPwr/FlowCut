package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextBoxUpwardShiftMathTest {

    @Test
    fun fixedBoxHeight_matchesCompactTwoLineFieldAndRemainsInvariant() {
        val defaultHeight = TextBoxUpwardShiftMath.computeFixedBoxHeightDp(
            lineHeightDp = 20f,
            maxAvailableHeightDp = 260f
        )
        val imeCompactHeight = TextBoxUpwardShiftMath.computeFixedBoxHeightDp(
            lineHeightDp = 20f,
            maxAvailableHeightDp = 80f
        )
        // 2 lines * 20dp + 2 * 10dp vertical padding = 60dp
        assertEquals(60f, defaultHeight, 0.001f)
        assertEquals(60f, imeCompactHeight, 0.001f)
    }

    @Test
    fun fixedBoxHeight_clampsSafelyOnVeryLargeFontScaleInsideCompactSheet() {
        // E.g. 1.8x font scale -> lineHeight = 36dp, ideal = 2*36 + 20 = 92dp, but IME slot is 72dp
        val clamped = TextBoxUpwardShiftMath.computeFixedBoxHeightDp(
            lineHeightDp = 36f,
            maxAvailableHeightDp = 72f
        )
        assertEquals(72f, clamped, 0.001f)
    }

    @Test
    fun textTopOffset_shiftsUpwardByOneLineHeightForEachAddedLine() {
        val viewportPx = 72f // 3 visible lines of 24px
        val linePx = 24f

        val offset1Line = TextBoxUpwardShiftMath.computeTextTopOffsetPx(viewportPx, 1 * linePx)
        val offset2Lines = TextBoxUpwardShiftMath.computeTextTopOffsetPx(viewportPx, 2 * linePx)
        val offset3Lines = TextBoxUpwardShiftMath.computeTextTopOffsetPx(viewportPx, 3 * linePx)
        val offset4Lines = TextBoxUpwardShiftMath.computeTextTopOffsetPx(viewportPx, 4 * linePx)
        val offset5Lines = TextBoxUpwardShiftMath.computeTextTopOffsetPx(viewportPx, 5 * linePx)

        // Line 1 anchored at bottom of viewport
        assertEquals(48f, offset1Line, 0.001f)
        // Line 2 shifts line 1 upward by 24px
        assertEquals(24f, offset2Lines, 0.001f)
        // Line 3 shifts lines 1..2 upward so line 1 hits top of viewport
        assertEquals(0f, offset3Lines, 0.001f)
        // Line 4 shifts earlier lines upward past top edge (-24px) while keeping bottom line at 72px
        assertEquals(-24f, offset4Lines, 0.001f)
        assertEquals(viewportPx, offset4Lines + 4 * linePx, 0.001f)
        // Line 5 shifts upward again (-48px), bottom line stays anchored at 72px
        assertEquals(-48f, offset5Lines, 0.001f)
        assertEquals(viewportPx, offset5Lines + 5 * linePx, 0.001f)
    }

    @Test
    fun textTopOffset_allowsManualScrollUpToInspectEarlierLines() {
        val viewportPx = 72f
        val contentPx = 120f // 5 lines, maxScroll = 48px

        // Reverse scroll at maxScroll brings line 1 back to top (0f)
        val scrolledToTop = TextBoxUpwardShiftMath.computeTextTopOffsetPx(
            viewportHeightPx = viewportPx,
            textContentHeightPx = contentPx,
            reverseScrollOffsetPx = 48f
        )
        assertEquals(0f, scrolledToTop, 0.001f)

        // Overscrolling beyond maxScroll is safely clamped
        val overscrolled = TextBoxUpwardShiftMath.computeTextTopOffsetPx(
            viewportHeightPx = viewportPx,
            textContentHeightPx = contentPx,
            reverseScrollOffsetPx = 999f
        )
        assertEquals(0f, overscrolled, 0.001f)
    }

    @Test
    fun shouldSnapScrollToBottom_snapsOnLastLineEditButNeverOnEarlierLineOrNoEdit() {
        // No text change -> do not fight user scroll
        assertFalse(
            TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = "a\nb\nc\nd",
                currentText = "a\nb\nc\nd",
                selectionEnd = 7,
                cursorVisualLine = 3,
                totalVisualLines = 4
            )
        )

        // Typing a new line at bottom -> snap to bottom
        assertTrue(
            TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = "a\nb\nc\nd",
                currentText = "a\nb\nc\nd\n",
                selectionEnd = 8,
                cursorVisualLine = 4,
                totalVisualLines = 5
            )
        )

        // Editing middle of last visual line -> snap to bottom
        assertTrue(
            TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = "a\nb\nc\nhello",
                currentText = "a\nb\nc\nheXllo",
                selectionEnd = 9,
                cursorVisualLine = 3,
                totalVisualLines = 4
            )
        )

        // Editing an earlier line (line 0 of 4) -> do NOT yank scroll to bottom
        assertFalse(
            TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = "a\nb\nc\nd",
                currentText = "aX\nb\nc\nd",
                selectionEnd = 2,
                cursorVisualLine = 0,
                totalVisualLines = 4
            )
        )

        // Editing start of soft-wrapped paragraph (no newlines) -> uses visual line to stay on line 0
        assertFalse(
            TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = "long wrapped paragraph",
                currentText = "Xlong wrapped paragraph",
                selectionEnd = 1,
                cursorVisualLine = 0,
                totalVisualLines = 4
            )
        )

        // Fallback before first layout: snaps only when cursor is at text end
        assertTrue(
            TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = "a\nb",
                currentText = "a\nb\n",
                selectionEnd = 4,
                cursorVisualLine = null,
                totalVisualLines = null
            )
        )
        assertFalse(
            TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = "a\nb",
                currentText = "aX\nb",
                selectionEnd = 2,
                cursorVisualLine = null,
                totalVisualLines = null
            )
        )
    }

    @Test
    fun textEditorSheetUsesAdaptiveWrapHeightWithConsistentChromeSpacing() {
        assertTrue(TextBoxUpwardShiftMath.WRAP_CONTENT_HEIGHT)
        assertTrue(TextBoxUpwardShiftMath.FIT_CONTENT)
        assertEquals(132f, TextBoxUpwardShiftMath.IME_COMPACT_MIN_HEIGHT_DP, 0.001f)
        assertTrue(
            EditorBottomSheetMath.usesAdaptiveHeight(
                size = EditorSheetSize.LARGE,
                wrapContentHeight = TextBoxUpwardShiftMath.WRAP_CONTENT_HEIGHT
            )
        )
        assertFalse(
            EditorBottomSheetMath.isFixedHeight(
                size = EditorSheetSize.LARGE,
                wrapContentHeight = TextBoxUpwardShiftMath.WRAP_CONTENT_HEIGHT
            )
        )
    }
}
