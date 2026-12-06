package com.flowcut.app.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalBottomSheetDesignTest {

    @Test
    fun edgeToEdgeAndStrictUniformCompactTokensAreLocked() {
        assertEquals(0.dp, EditorBottomSheetTokens.SideBorderWidth)
        assertEquals(0.dp, EditorBottomSheetTokens.HorizontalMargin)
        assertFalse(EditorBottomSheetTokens.DrawSideBorders)
        assertEquals(16.dp, EditorBottomSheetTokens.HorizontalPadding)
        assertEquals(10.dp, EditorBottomSheetTokens.TopPadding)
        assertEquals(6.dp, EditorBottomSheetTokens.BottomPadding)
        assertEquals(8.dp, EditorBottomSheetTokens.ControlSpacing)
        assertEquals(8.dp, EditorBottomSheetTokens.SectionSpacing)
        assertEquals(14.dp, EditorBottomSheetTokens.SideBySideSliderGap)
        assertEquals(38.dp, EditorBottomSheetTokens.ActionBarHeight)
        assertEquals(36.dp, EditorBottomSheetTokens.ActionIconButtonSize)
        assertEquals(20.dp, EditorBottomSheetTokens.ActionIconSize)
        assertEquals(22.dp, EditorBottomSheetTokens.ConfirmIconSize)

        // Chroma-reference uniform compact slider geometry tokens
        assertEquals(28.dp, FlowCutSliderTokens.RowHeight)
        assertEquals(2.8.dp, FlowCutSliderTokens.TrackHeight)
        assertEquals(7.dp, FlowCutSliderTokens.ThumbRadius)
        assertEquals(12.dp, FlowCutSliderTokens.PressedHaloRadius)

        // Universal 4-column square grid & selection highlight tokens
        assertEquals(4, EditorBottomSheetTokens.GridColumns)
        assertEquals(8.dp, EditorBottomSheetTokens.GridSpacing)
        assertEquals(1.5.dp, EditorBottomSheetTokens.SelectionBorderWidth)
        assertEquals(0.75.dp, EditorBottomSheetTokens.UnselectedBorderWidth)
        assertEquals(15.dp, EditorBottomSheetTokens.SelectionBadgeSize)
        assertEquals(0.5f, EditorBottomSheetTokens.CompactMaxRatioOfLarge, 0.0001f)
    }

    @Test
    fun sideBySideSliderWidthGivesComfortableTrackOnAllPhoneWidths() {
        // 320dp narrow phone: (320 - 32 - 14) / 2 = 137dp per slider
        val narrow = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 320f)
        assertEquals(137f, narrow, 0.01f)
        assertTrue("Narrow phone slider must have comfortable track width", narrow >= 130f)

        // 360dp compact phone: (360 - 32 - 14) / 2 = 157dp per slider
        val compact = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 360f)
        assertEquals(157f, compact, 0.01f)
        assertTrue("360dp phone side-by-side slider must be >= 150dp", compact >= 150f)

        // 412dp standard phone: (412 - 32 - 14) / 2 = 183dp per slider
        val standard = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 412f)
        assertEquals(183f, standard, 0.01f)

        // 600dp tablet: (600 - 32 - 14) / 2 = 277dp per slider
        val tablet = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 600f)
        assertEquals(277f, tablet, 0.01f)

        // Invalid / zero widths clamp cleanly to 0f without negative widths
        assertEquals(0f, EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 0f), 0.001f)
        assertEquals(0f, EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = -50f), 0.001f)
        assertEquals(0f, EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 30f), 0.001f)
    }

    @Test
    fun compactAdaptiveSheetNeverExceedsHalfOfTimelinePlusToolbarAndLargeNeverExceedsControlBar() {
        val density = 3f
        val statusBarPx = 28f * density
        val navBarPx = 24f * density

        // Standard phone (800dp tall, Timeline + Main Toolbar = 320dp -> Compact max = 160dp)
        val largeResolved = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 320f)
        val compactResolved = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.COMPACT, 320f)
        val largeCap = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.LARGE,
            resolvedTierHeightDp = largeResolved,
            containerHeightPx = 800f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        val compactCap = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.COMPACT,
            resolvedTierHeightDp = compactResolved,
            containerHeightPx = 800f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )

        assertEquals(320f, largeCap, 0.01f)
        assertEquals(160f, compactCap, 0.01f)
        assertTrue("COMPACT max height must always be strictly less than LARGE", compactCap < largeCap)
        assertEquals(largeCap * 0.5f, compactCap, 0.01f)

        // Specification example (Timeline + Main Toolbar = 270dp -> Large fixed = 270dp, Compact max = 135dp)
        val exampleLargeCap = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.LARGE,
            resolvedTierHeightDp = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 270f),
            containerHeightPx = 800f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        val exampleCompactCap = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.COMPACT,
            resolvedTierHeightDp = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.COMPACT, 270f),
            containerHeightPx = 800f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        assertEquals(270f, exampleLargeCap, 0.01f)
        assertEquals(135f, exampleCompactCap, 0.01f)

        // Split-screen / tiny viewport (320dp tall): bounded safely below viewport without crashing
        val splitLarge = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.LARGE,
            resolvedTierHeightDp = 320f,
            containerHeightPx = 320f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        assertTrue(splitLarge <= 320f - 28f - 24f)
        assertTrue(
            splitLarge >= EditorBottomSheetTokens.MinLargeHeightDp * EditorBottomSheetTokens.CompactMaxRatioOfLarge
        )
    }

    @Test
    fun adaptiveMaxHeightRespectsOpenImeKeyboardWithoutCollidingStatusBar() {
        val density = 3f
        val statusBarPx = 28f * density
        val navBarPx = 24f * density
        val imePx = 340f * density

        val withIme = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.LARGE,
            resolvedTierHeightDp = 320f,
            containerHeightPx = 640f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = imePx,
            density = density
        )
        // Available above IME = 640 - 28 - 340 - 8 = 264dp < 320dp -> capped safely at 264dp
        assertEquals(264f, withIme, 0.5f)
        assertTrue(withIme < 640f - 28f - 340f)
    }
}
