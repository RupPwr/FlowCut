package com.flowcut.app.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalBottomSheetDesignTest {

    @Test
    fun edgeToEdgeAndChromaReferenceTokensAreLocked() {
        assertEquals(0.dp, EditorBottomSheetTokens.SideBorderWidth)
        assertEquals(0.dp, EditorBottomSheetTokens.HorizontalMargin)
        assertFalse(EditorBottomSheetTokens.DrawSideBorders)
        assertEquals(20.dp, EditorBottomSheetTokens.HorizontalPadding)
        assertEquals(14.dp, EditorBottomSheetTokens.SideBySideSliderGap)
        assertEquals(42.dp, EditorBottomSheetTokens.ActionBarHeight)
        assertEquals(40.dp, EditorBottomSheetTokens.ActionIconButtonSize)
        assertEquals(22.dp, EditorBottomSheetTokens.ActionIconSize)
        assertEquals(24.dp, EditorBottomSheetTokens.ConfirmIconSize)

        // Chroma-reference slider geometry tokens
        assertEquals(30.dp, FlowCutSliderTokens.RowHeight)
        assertEquals(2.8.dp, FlowCutSliderTokens.TrackHeight)
        assertEquals(7.dp, FlowCutSliderTokens.ThumbRadius)
        assertEquals(12.dp, FlowCutSliderTokens.PressedHaloRadius)
    }

    @Test
    fun sideBySideSliderWidthGivesComfortableTrackOnAllPhoneWidths() {
        // 320dp narrow phone: (320 - 40 - 14) / 2 = 133dp per slider
        val narrow = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 320f)
        assertEquals(133f, narrow, 0.01f)
        assertTrue("Narrow phone slider must have comfortable track width", narrow >= 120f)

        // 360dp compact phone: (360 - 40 - 14) / 2 = 153dp per slider
        val compact = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 360f)
        assertEquals(153f, compact, 0.01f)
        assertTrue("360dp phone side-by-side slider must be >= 150dp", compact >= 150f)

        // 412dp standard phone: (412 - 40 - 14) / 2 = 179dp per slider
        val standard = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 412f)
        assertEquals(179f, standard, 0.01f)

        // 600dp tablet: (600 - 40 - 14) / 2 = 273dp per slider
        val tablet = EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 600f)
        assertEquals(273f, tablet, 0.01f)

        // Invalid / zero widths clamp cleanly to 0f without negative widths
        assertEquals(0f, EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 0f), 0.001f)
        assertEquals(0f, EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = -50f), 0.001f)
        assertEquals(0f, EditorBottomSheetMath.computeSideBySideSliderWidthDp(sheetWidthDp = 30f), 0.001f)
    }

    @Test
    fun adaptiveMaxHeightScalesAcrossCompactStandardTallAndSplitScreenDevices() {
        val density = 3f
        val statusBarPx = 28f * density
        val navBarPx = 24f * density

        // Compact phone (640dp tall): small stays compact, large & control-bar grow cleanly without overflow
        val compactSmall = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.SMALL,
            resolvedTierHeightDp = 232f,
            containerHeightPx = 640f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        val compactLarge = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.LARGE,
            resolvedTierHeightDp = 304f,
            containerHeightPx = 640f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        val compactControlBar = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.CONTROL_BAR,
            resolvedTierHeightDp = 338f,
            containerHeightPx = 640f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        assertTrue(compactSmall < compactLarge)
        assertTrue(compactLarge <= compactControlBar)
        assertTrue(compactControlBar < 640f - 28f - 24f)

        // Standard phone (800dp tall)
        val standardSmall = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.SMALL,
            resolvedTierHeightDp = 232f,
            containerHeightPx = 800f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        assertEquals(280f, standardSmall, 0.01f)

        // Split-screen / landscape (360dp tall): bounded safely below viewport height
        val splitSmall = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.SMALL,
            resolvedTierHeightDp = 232f,
            containerHeightPx = 360f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = 0f,
            density = density
        )
        assertTrue("Split-screen sheet must stay <= available viewport", splitSmall <= 360f - 28f - 24f)
        assertTrue("Split-screen sheet must stay usable >= 140dp", splitSmall >= 140f)
    }

    @Test
    fun adaptiveMaxHeightRespectsOpenImeKeyboardWithoutCollidingStatusBar() {
        val density = 3f
        val statusBarPx = 28f * density
        val navBarPx = 24f * density
        val imePx = 300f * density

        val withIme = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = EditorSheetSize.LARGE,
            resolvedTierHeightDp = 340f,
            containerHeightPx = 720f * density,
            statusBarTopPx = statusBarPx,
            navBarBottomPx = navBarPx,
            imeBottomPx = imePx,
            density = density
        )
        // Available above IME = 720 - 28 - 300 - 16 = 376dp; tierPreferredMax = 380dp -> capped at 376dp
        assertEquals(376f, withIme, 0.5f)
        assertTrue(withIme < 720f - 28f - 300f)
    }
}
