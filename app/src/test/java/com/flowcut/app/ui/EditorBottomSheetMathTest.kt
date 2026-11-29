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
}
