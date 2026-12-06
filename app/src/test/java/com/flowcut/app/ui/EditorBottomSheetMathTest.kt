package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorBottomSheetMathTest {

    @Test
    fun editorSheetSizeContainsExactlyTwoTiers() {
        assertEquals(
            listOf(EditorSheetSize.COMPACT, EditorSheetSize.LARGE),
            EditorSheetSize.values().toList()
        )
    }

    @Test
    fun computeLargeSheetHeightDp_alignsExactlyToControlBarBottom() {
        // Example phone: 2400px height (800dp @ 3x), Control Bar bottom at 1440px (480dp), nav bar 48px (16dp)
        // Expected content height = (2400 - 1440 - 48) / 3 = 304dp (Main Toolbar + Timeline Area)
        val heightDp = EditorBottomSheetMath.computeLargeSheetHeightDp(
            editorRootBottomPx = 2400f,
            controlBarBottomPx = 1440f,
            navBarBottomPx = 48f,
            density = 3f
        )
        assertEquals(304f, heightDp, 0.01f)
    }

    @Test
    fun computeLargeSheetHeightDp_fallsBackWhenUnmeasured() {
        assertEquals(
            EditorBottomSheetTokens.DefaultLargeHeightDp,
            EditorBottomSheetMath.computeLargeSheetHeightDp(0f, 0f, 0f, 3f),
            0.01f
        )
        assertEquals(
            EditorBottomSheetTokens.DefaultLargeHeightDp,
            EditorBottomSheetMath.computeLargeSheetHeightDp(2400f, 0f, 48f, 3f),
            0.01f
        )
    }

    @Test
    fun computeLargeSheetHeightDp_clampsWithinSafeBounds() {
        val tooSmall = EditorBottomSheetMath.computeLargeSheetHeightDp(
            editorRootBottomPx = 1000f,
            controlBarBottomPx = 900f,
            navBarBottomPx = 0f,
            density = 2f
        )
        assertEquals(EditorBottomSheetTokens.MinLargeHeightDp, tooSmall, 0.01f)

        val tooLarge = EditorBottomSheetMath.computeLargeSheetHeightDp(
            editorRootBottomPx = 4000f,
            controlBarBottomPx = 200f,
            navBarBottomPx = 0f,
            density = 2f
        )
        assertEquals(EditorBottomSheetTokens.MaxLargeHeightDp, tooLarge, 0.01f)
    }

    @Test
    fun resolveSheetHeightDp_compactIsExactHalfOfLargeAndAlwaysStrictlyShorter() {
        // Specification example: Timeline + Main Toolbar = 270dp -> Compact max = 135dp
        val largeExample = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 270f)
        val compactExample = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.COMPACT, 270f)
        assertEquals(270f, largeExample, 0.01f)
        assertEquals(135f, compactExample, 0.01f)
        assertEquals(135f, EditorBottomSheetMath.computeCompactMaxHeightDp(270f), 0.01f)
        assertTrue(compactExample < largeExample)

        // Standard display: Timeline + Main Toolbar = 304dp -> Compact max = 152dp
        val largeStandard = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 304f)
        val compactStandard = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.COMPACT, 304f)
        assertEquals(304f, largeStandard, 0.01f)
        assertEquals(152f, compactStandard, 0.01f)
        assertTrue(compactStandard < largeStandard)

        // Tall display: Timeline + Main Toolbar = 360dp -> Compact max = 180dp
        val largeTall = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 360f)
        val compactTall = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.COMPACT, 360f)
        assertEquals(360f, largeTall, 0.01f)
        assertEquals(180f, compactTall, 0.01f)
        assertTrue(compactTall < largeTall)

        // Compact display: Timeline + Main Toolbar = 240dp -> Compact max = 120dp
        val largeCompact = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 240f)
        val compactMin = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.COMPACT, 240f)
        assertEquals(240f, largeCompact, 0.01f)
        assertEquals(120f, compactMin, 0.01f)
        assertTrue(compactMin < largeCompact)

        // Small display: Timeline + Main Toolbar = 200dp -> Compact max = 100dp (no artificial floor)
        val largeSmall = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 200f)
        val compactSmall = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.COMPACT, 200f)
        assertEquals(200f, largeSmall, 0.01f)
        assertEquals(100f, compactSmall, 0.01f)
        assertTrue(compactSmall < largeSmall)
    }

    @Test
    fun computeImeAdjustedHeightDp_preservesFullHeightWithoutImeAndClampsWithIme() {
        assertEquals(
            304f,
            EditorBottomSheetMath.computeImeAdjustedHeightDp(
                baseContentHeightDp = 304f,
                navBarBottomDp = 48f,
                imeBottomDp = 0f,
                minImeContentHeightDp = 176f
            ),
            0.01f
        )
        // With 280dp keyboard: total span 352 - 280 = 72dp -> clamped up to safe min 176dp
        assertEquals(
            176f,
            EditorBottomSheetMath.computeImeAdjustedHeightDp(
                baseContentHeightDp = 304f,
                navBarBottomDp = 48f,
                imeBottomDp = 280f,
                minImeContentHeightDp = 176f
            ),
            0.01f
        )
        // With compact 120dp keyboard: total span 352 - 120 = 232dp -> aligns cleanly
        assertEquals(
            232f,
            EditorBottomSheetMath.computeImeAdjustedHeightDp(
                baseContentHeightDp = 304f,
                navBarBottomDp = 48f,
                imeBottomDp = 120f,
                minImeContentHeightDp = 176f
            ),
            0.01f
        )
    }

    @Test
    fun clampHeightAboveImeDp_keepsSheetFlushAboveKeyboardWithoutOverflowingStatusBar() {
        // When IME is closed, preserve desired height unchanged
        assertEquals(
            304f,
            EditorBottomSheetMath.clampHeightAboveImeDp(
                desiredHeightDp = 304f,
                containerHeightPx = 2400f,
                imeBottomPx = 0f,
                statusBarTopPx = 96f,
                density = 3f
            ),
            0.01f
        )

        // Standard phone (2400px @ 3x = 800dp), 280dp IME (840px), 32dp status bar (96px):
        // Available above IME = (2400 - 840 - 96) / 3 - 8 = 480dp > 304dp -> preserves 304dp
        assertEquals(
            304f,
            EditorBottomSheetMath.clampHeightAboveImeDp(
                desiredHeightDp = 304f,
                containerHeightPx = 2400f,
                imeBottomPx = 840f,
                statusBarTopPx = 96f,
                density = 3f
            ),
            0.01f
        )

        // Compact display (1600px @ 3x = 533.3dp), 280dp IME (840px), 24dp status bar (72px):
        // Available above IME = (1600 - 840 - 72) / 3 - 8 = 221.33dp < 304dp -> clamps safely below status bar
        assertEquals(
            221.33f,
            EditorBottomSheetMath.clampHeightAboveImeDp(
                desiredHeightDp = 304f,
                containerHeightPx = 1600f,
                imeBottomPx = 840f,
                statusBarTopPx = 72f,
                density = 3f
            ),
            0.05f
        )
    }
}
