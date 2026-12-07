package com.flowcut.app.ui

/**
 * Pure layout and scroll math for the compact fixed-dimension, upward-shifting multiline text
 * input box used in [TextEditorSheet].
 *
 * The box preserves compact 2-line dimensions (width, height, padding, border, corner radius)
 * regardless of how many lines the user types. New lines push existing text upward from the
 * bottom edge of the inner viewport instead of expanding the box downward.
 */
object TextBoxUpwardShiftMath {
    const val DEFAULT_VISIBLE_LINES: Int = 2
    const val TEXT_FONT_SIZE_SP: Float = 14.5f
    const val TEXT_LINE_HEIGHT_SP: Float = 20f
    const val CONTENT_PADDING_HORIZONTAL_DP: Float = 12f
    const val CONTENT_PADDING_VERTICAL_DP: Float = 10f
    const val CORNER_RADIUS_DP: Float = 8f
    const val FOCUSED_BORDER_WIDTH_DP: Float = 1.5f
    const val UNFOCUSED_BORDER_WIDTH_DP: Float = 1f
    const val MIN_BOX_HEIGHT_DP: Float = 48f
    const val WRAP_CONTENT_HEIGHT: Boolean = true
    const val FIT_CONTENT: Boolean = true
    const val IME_COMPACT_MIN_HEIGHT_DP: Float = 132f

    /**
     * Computes the invariant height of the text box in dp.
     *
     * Intentionally independent of current text line count so typing additional lines never
     * changes the box's height or dimensions.
     */
    fun computeFixedBoxHeightDp(
        lineHeightDp: Float = TEXT_LINE_HEIGHT_SP,
        visibleLines: Int = DEFAULT_VISIBLE_LINES,
        verticalPaddingDp: Float = CONTENT_PADDING_VERTICAL_DP,
        maxAvailableHeightDp: Float = Float.POSITIVE_INFINITY
    ): Float {
        val safeLineHeight = lineHeightDp.coerceAtLeast(1f)
        val safeVisibleLines = visibleLines.coerceAtLeast(1)
        val safeVerticalPadding = verticalPaddingDp.coerceAtLeast(0f)
        val idealHeight = safeLineHeight * safeVisibleLines + safeVerticalPadding * 2f
        if (!maxAvailableHeightDp.isFinite() || maxAvailableHeightDp <= 0f) {
            return idealHeight
        }
        val minBound = MIN_BOX_HEIGHT_DP.coerceAtMost(maxAvailableHeightDp)
        return idealHeight.coerceIn(minBound, maxAvailableHeightDp)
    }

    /**
     * Computes the vertical top offset (in px relative to the inner viewport top) of the first
     * line of text under bottom-anchored upward shifting with reverse vertical scrolling.
     *
     * - While [textContentHeightPx] <= [viewportHeightPx]: text sits anchored to the bottom of the
     *   viewport (`viewportHeightPx - textContentHeightPx`), so each added line shifts earlier
     *   lines upward by one line height.
     * - Once [textContentHeightPx] > [viewportHeightPx]: when [reverseScrollOffsetPx] == 0 (the
     *   default bottom anchor), earlier lines continue shifting upward past `0f` (negative top
     *   offset) while the latest line remains visible at the bottom of the viewport.
     */
    fun computeTextTopOffsetPx(
        viewportHeightPx: Float,
        textContentHeightPx: Float,
        reverseScrollOffsetPx: Float = 0f
    ): Float {
        val safeViewport = viewportHeightPx.coerceAtLeast(0f)
        val safeContent = textContentHeightPx.coerceAtLeast(0f)
        val maxScroll = (safeContent - safeViewport).coerceAtLeast(0f)
        val clampedScroll = reverseScrollOffsetPx.coerceIn(0f, maxScroll)
        return (safeViewport - safeContent) + clampedScroll
    }

    /**
     * Decides whether a reverse-scrolled text box (where scroll value 0 = bottom anchor) should
     * snap back to 0 after a text edit.
     *
     * Snaps only when text actually changed and the cursor is on the last visual line (or at the
     * end of text before layout completes), so manual scrolling and edits on earlier lines are
     * never disrupted.
     */
    fun shouldSnapScrollToBottom(
        previousText: String,
        currentText: String,
        selectionEnd: Int,
        cursorVisualLine: Int?,
        totalVisualLines: Int?
    ): Boolean {
        if (currentText == previousText) return false
        if (cursorVisualLine != null && totalVisualLines != null && totalVisualLines > 0) {
            return cursorVisualLine >= totalVisualLines - 1
        }
        val clampedEnd = selectionEnd.coerceIn(0, currentText.length)
        return clampedEnd == currentText.length
    }
}
