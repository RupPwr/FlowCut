package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorBottomSheetMathTest {

    @Test
    fun computeLargeSheetHeightDp_alignsExactlyToControlBarBottom() {
        // Example phone: 2400px height (800dp @ 3x), Control Bar bottom at 1440px (480dp), nav bar 48px (16dp)
        // Expected content height = (2400 - 1440 - 48) / 3 = 304dp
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
    fun resolveSheetHeightDp_keepsSmallUniformAndStrictlyShorterThanLarge() {
        val largeStandard = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 304f)
        val smallStandard = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.SMALL, 304f)

        assertEquals(304f, largeStandard, 0.01f)
        assertEquals(EditorBottomSheetTokens.SmallHeightDp, smallStandard, 0.01f)
        assertTrue(smallStandard < largeStandard)

        // Small height remains identical even when Large grows on taller displays
        val smallTall = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.SMALL, 360f)
        assertEquals(smallStandard, smallTall, 0.01f)

        // On compact devices where large is at minimum, small still maintains clear separation
        val largeCompact = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 264f)
        val smallCompact = EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.SMALL, 264f)
        assertTrue(largeCompact - smallCompact >= EditorBottomSheetTokens.MinSmallLargeGapDp - 0.01f)
    }

    @Test
    fun computeControlBarSheetHeightDp_alignsExactlyToControlBarTop() {
        // Control Bar is 34dp (102px @ 3x) tall: top at 1338px, bottom at 1440px, root bottom 2400px, nav bar 48px
        // Expected content height = (2400 - 1338 - 48) / 3 = 338dp (304dp + 34dp)
        val heightDp = EditorBottomSheetMath.computeControlBarSheetHeightDp(
            editorRootBottomPx = 2400f,
            controlBarTopPx = 1338f,
            navBarBottomPx = 48f,
            density = 3f
        )
        assertEquals(338f, heightDp, 0.01f)
    }

    @Test
    fun computeControlBarSheetHeightDp_fallsBackAndClampsSafely() {
        assertEquals(
            EditorBottomSheetTokens.DefaultControlBarHeightDp,
            EditorBottomSheetMath.computeControlBarSheetHeightDp(0f, 0f, 0f, 3f),
            0.01f
        )
        val tooSmall = EditorBottomSheetMath.computeControlBarSheetHeightDp(
            editorRootBottomPx = 1000f,
            controlBarTopPx = 900f,
            navBarBottomPx = 0f,
            density = 2f
        )
        assertEquals(EditorBottomSheetTokens.MinControlBarHeightDp, tooSmall, 0.01f)

        val tooLarge = EditorBottomSheetMath.computeControlBarSheetHeightDp(
            editorRootBottomPx = 4000f,
            controlBarTopPx = 200f,
            navBarBottomPx = 0f,
            density = 2f
        )
        assertEquals(EditorBottomSheetTokens.MaxLargeHeightDp, tooLarge, 0.01f)
    }

    @Test
    fun resolveSheetHeightDp_controlBarStrictlyTallerThanLarge() {
        val large = EditorBottomSheetMath.resolveSheetHeightDp(
            size = EditorSheetSize.LARGE,
            measuredLargeHeightDp = 323.5f,
            measuredControlBarHeightDp = 357.5f
        )
        val controlBar = EditorBottomSheetMath.resolveSheetHeightDp(
            size = EditorSheetSize.CONTROL_BAR,
            measuredLargeHeightDp = 323.5f,
            measuredControlBarHeightDp = 357.5f
        )
        assertEquals(323.5f, large, 0.01f)
        assertEquals(357.5f, controlBar, 0.01f)
        assertTrue(controlBar > large)
    }

    @Test
    fun computeImeAdjustedHeightDp_preservesFullHeightWithoutImeAndClampsWithIme() {
        assertEquals(
            357.5f,
            EditorBottomSheetMath.computeImeAdjustedHeightDp(
                baseContentHeightDp = 357.5f,
                navBarBottomDp = 48f,
                imeBottomDp = 0f,
                minImeContentHeightDp = 176f
            ),
            0.01f
        )
        // With 280dp keyboard: total span 405.5 - 280 = 125.5dp -> clamped up to safe min 176dp
        assertEquals(
            176f,
            EditorBottomSheetMath.computeImeAdjustedHeightDp(
                baseContentHeightDp = 357.5f,
                navBarBottomDp = 48f,
                imeBottomDp = 280f,
                minImeContentHeightDp = 176f
            ),
            0.01f
        )
        // With compact 150dp keyboard: total span 405.5 - 150 = 255.5dp -> aligns right to Control Bar top
        assertEquals(
            255.5f,
            EditorBottomSheetMath.computeImeAdjustedHeightDp(
                baseContentHeightDp = 357.5f,
                navBarBottomDp = 48f,
                imeBottomDp = 150f,
                minImeContentHeightDp = 176f
            ),
            0.01f
        )
    }

    @Test
    fun clampHeightAboveImeDp_keepsSheetFlushAboveKeyboardWithoutOverflowingStatusBar() {
        // When IME is closed, preserve desired height unchanged
        assertEquals(
            338f,
            EditorBottomSheetMath.clampHeightAboveImeDp(
                desiredHeightDp = 338f,
                containerHeightPx = 2400f,
                imeBottomPx = 0f,
                statusBarTopPx = 96f,
                density = 3f
            ),
            0.01f
        )

        // Standard phone (2400px @ 3x = 800dp), 280dp IME (840px), 32dp status bar (96px):
        // Available above IME = (2400 - 840 - 96) / 3 - 8 = 480dp > 338dp -> preserves 338dp
        assertEquals(
            338f,
            EditorBottomSheetMath.clampHeightAboveImeDp(
                desiredHeightDp = 338f,
                containerHeightPx = 2400f,
                imeBottomPx = 840f,
                statusBarTopPx = 96f,
                density = 3f
            ),
            0.01f
        )

        // Compact display (1600px @ 3x = 533.3dp), 280dp IME (840px), 24dp status bar (72px):
        // Available above IME = (1600 - 840 - 72) / 3 - 8 = 221.33dp < 338dp -> clamps safely below status bar
        assertEquals(
            221.33f,
            EditorBottomSheetMath.clampHeightAboveImeDp(
                desiredHeightDp = 338f,
                containerHeightPx = 1600f,
                imeBottomPx = 840f,
                statusBarTopPx = 72f,
                density = 3f
            ),
            0.05f
        )
    }
}
