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

    @Test
    fun selectiveHighlightingAndTwoTierAdaptiveBottomSheetPolicyAreLocked() {
        // App-wide bottom sheet selective highlighting policy
        assertFalse(EditorBottomSheetTokens.DrawUnselectedControlBox)
        assertFalse(EditorBottomSheetTokens.DrawUnselectedTileBox)
        assertFalse(EditorBottomSheetMath.shouldShowControlBackground(isSelected = false))
        assertTrue(EditorBottomSheetMath.shouldShowControlBackground(isSelected = true))
        assertTrue(EditorBottomSheetMath.shouldShowControlBackground(isSelected = false, hasExplicitSurface = true))

        // Text Adjust bottom sheet contract: no unnecessary inactive boxes, flush up to Control Bar ceiling
        assertFalse(TextAdjustSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertFalse(TextAdjustSheetUiSpec.SHOW_UNSELECTED_ALIGNMENT_BOX)
        assertFalse(TextAdjustSheetUiSpec.SHOW_UNSELECTED_FORMAT_BOX)
        assertEquals(46.dp, TextAdjustSheetUiSpec.FORMAT_TOGGLE_HEIGHT)
        assertEquals(8.dp, TextAdjustSheetUiSpec.HORIZONTAL_GAP)

        // Strict two-tier bottom sheet sizing policy:
        // 1. COMPACT is ALWAYS adaptive and strictly capped at (Main Toolbar + Timeline) / 2
        assertTrue(EditorBottomSheetMath.isStrictMaxHeight(EditorSheetSize.COMPACT))
        assertFalse(EditorBottomSheetMath.isMainSheet(EditorSheetSize.COMPACT))
        assertFalse(EditorBottomSheetMath.isFixedHeight(EditorSheetSize.COMPACT, wrapContentHeight = false))
        assertTrue(EditorBottomSheetMath.usesAdaptiveHeight(EditorSheetSize.COMPACT, wrapContentHeight = false))
        assertTrue(EditorBottomSheetMath.usesAdaptiveHeight(EditorSheetSize.COMPACT, wrapContentHeight = true))

        // 2. LARGE (Main Bottom Sheet) ceiling sits flush below Control Bar and adapts cleanly when content is smaller
        assertTrue(EditorBottomSheetMath.isMainSheet(EditorSheetSize.LARGE))
        assertFalse(EditorBottomSheetMath.isStrictMaxHeight(EditorSheetSize.LARGE))
        assertTrue(EditorBottomSheetMath.usesAdaptiveHeight(EditorSheetSize.LARGE, wrapContentHeight = true))
        assertFalse(EditorBottomSheetMath.isFixedHeight(EditorSheetSize.LARGE, wrapContentHeight = true))
        assertTrue(EditorBottomSheetMath.isFixedHeight(EditorSheetSize.LARGE, wrapContentHeight = false))
    }

    @Test
    fun textToolbarFontIconsAndColorSheetUiSpecsAreConsistent() {
        // 1. Font section uses universal 4-column square grid in adaptive Main Bottom Sheet
        assertEquals(4, TextFontSheetUiSpec.GRID_COLUMNS)
        assertEquals(EditorBottomSheetTokens.GridColumns, TextFontSheetUiSpec.GRID_COLUMNS)
        assertTrue(TextFontSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertEquals(EditorBottomSheetTokens.GridSpacing, TextFontSheetUiSpec.GRID_SPACING)
        assertEquals(FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING, TextFontSheetUiSpec.SHEET_HORIZONTAL_PADDING)
        assertEquals(FilterSheetUiSpec.SHEET_TOP_PADDING, TextFontSheetUiSpec.SHEET_TOP_PADDING)
        assertEquals(FilterSheetUiSpec.SHEET_BOTTOM_PADDING, TextFontSheetUiSpec.SHEET_BOTTOM_PADDING)
        assertEquals(FilterSheetUiSpec.SECTION_SPACING, TextFontSheetUiSpec.SECTION_SPACING)

        // 2. Text Toolbar Add Text, Edit, and Delete icons share uniform white styling
        assertTrue(ToolbarOrderingSpec.TEXT_TOOLBAR_UNIFORM_WHITE_ICONS)
        assertTrue(ToolbarOrderingSpec.TEXT_OPTIONS.containsAll(listOf("Add Text", "Edit", "Delete")))

        // 3. Color Bottom Sheet eliminates unnecessary background boxes while preserving dimensions
        assertFalse(FlowCutColorControlUiSpec.SHOW_PREVIEW_OUTER_CARD)
        assertFalse(FlowCutColorControlUiSpec.SHOW_CHANNEL_LABEL_BOX)
        assertFalse(FlowCutColorControlUiSpec.SHOW_UNFOCUSED_VALUE_BOX)
        assertEquals(32.dp, FlowCutColorControlUiSpec.PREVIEW_ROW_HEIGHT)
        assertEquals(32.dp, FlowCutColorControlUiSpec.CHANNEL_ROW_HEIGHT)
        assertEquals(24.dp, FlowCutColorControlUiSpec.CHANNEL_LABEL_WIDTH)
        assertEquals(44.dp, FlowCutColorControlUiSpec.VALUE_FIELD_WIDTH)
        assertEquals(28.dp, FlowCutColorControlUiSpec.VALUE_FIELD_HEIGHT)

        // 4. Custom Color Picker opens inside the Main Bottom Sheet (Control Bar ceiling) with adaptive spectrum height
        assertEquals(EditorSheetSize.LARGE, FlowCutColorControlUiSpec.CUSTOM_PICKER_SHEET_SIZE)
        assertTrue(FlowCutColorControlUiSpec.CUSTOM_PICKER_USES_MAIN_SHEET_CEILING)

        val compactPhoneSpectrum = FlowCutColorMath.computeCustomPickerSpectrumHeightDp(270f)
        val standardPhoneSpectrum = FlowCutColorMath.computeCustomPickerSpectrumHeightDp(304f)
        val tallTabletSpectrum = FlowCutColorMath.computeCustomPickerSpectrumHeightDp(440f)
        assertTrue(
            "On 270dp Main Sheet ceiling, spectrum + chrome must fit cleanly below Control Bar",
            compactPhoneSpectrum + FlowCutColorControlUiSpec.CUSTOM_PICKER_CHROME_HEIGHT_DP <= 270.1f
        )
        assertTrue(
            "On 304dp Main Sheet ceiling, spectrum gets generous space without overlapping Control Bar",
            standardPhoneSpectrum in 120f..130f
        )
        assertEquals(
            "On tall screens, spectrum caps at preferred height so zero dead space appears",
            FlowCutColorControlUiSpec.CUSTOM_PICKER_SPECTRUM_PREFERRED_HEIGHT.value,
            tallTabletSpectrum,
            0.01f
        )
    }

    @Test
    fun stickerPickerAdaptiveKeyboardLayoutAndConsistentSubTools() {
        // 1. Adaptive keyboard emoji layout (NOT restricted to fixed columns) with zero unnecessary boxes
        assertTrue(StickerPickerUiSpec.USE_ADAPTIVE_KEYBOARD_LAYOUT)
        assertFalse(StickerPickerUiSpec.SHOW_UNSELECTED_STICKER_BACKGROUND)
        assertFalse(StickerPickerUiSpec.SHOW_CUSTOM_ACTION_BACKGROUND)

        val cols320 = StickerPickerUiSpec.computeAdaptiveColumns(320f)
        val cols360 = StickerPickerUiSpec.computeAdaptiveColumns(360f)
        val cols412 = StickerPickerUiSpec.computeAdaptiveColumns(412f)
        val cols600 = StickerPickerUiSpec.computeAdaptiveColumns(600f)
        assertTrue("320dp phone should naturally fit >= 6 keyboard emoji columns", cols320 >= 6)
        assertTrue("360dp phone should naturally fit >= 7 keyboard emoji columns", cols360 >= 7)
        assertTrue("412dp phone should naturally fit >= 8 keyboard emoji columns", cols412 >= 8)
        assertTrue("Wider screens should scale columns naturally", cols600 > cols412)

        // 2. Sticker Toolbar Add and Delete icons use uniform white styling
        assertTrue(ToolbarOrderingSpec.STICKER_TOOLBAR_UNIFORM_WHITE_ICONS)
        assertTrue(ToolbarOrderingSpec.STICKER_OPTIONS.containsAll(listOf("Add", "Animation", "Adjust", "Delete")))

        // 3. Sticker / Overlay Adjust sub-tool fills up to Control Bar ceiling with uniform control spacing
        assertFalse(OverlayAdjustSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertEquals(EditorBottomSheetTokens.ControlSpacing, OverlayAdjustSheetUiSpec.CONTROL_SPACING)
    }

    @Test
    fun pipRatioCropMaskAndAdjustSheetContractsAreConsistent() {
        // 1. PIP Toolbar Add and Delete icons match uniform white toolbar icon styling
        assertTrue(ToolbarOrderingSpec.PIP_TOOLBAR_UNIFORM_WHITE_ICONS)
        assertTrue(
            ToolbarOrderingSpec.PIP_OPTIONS.containsAll(
                listOf("Add", "Delete", "Crop", "Animation", "Adjust", "Mask")
            )
        )

        // 2. Ratio Bottom Sheet uses universal 4-column square grid in adaptive Main Bottom Sheet
        assertEquals(4, RatioSheetUiSpec.GRID_COLUMNS)
        assertEquals(EditorBottomSheetTokens.GridColumns, RatioSheetUiSpec.GRID_COLUMNS)
        assertTrue(RatioSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertFalse(RatioSheetUiSpec.SHOW_UNSELECTED_ITEM_BACKGROUND)
        assertEquals(EditorBottomSheetTokens.GridSpacing, RatioSheetUiSpec.GRID_SPACING)
        assertEquals(FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING, RatioSheetUiSpec.SHEET_HORIZONTAL_PADDING)
        assertEquals(FilterSheetUiSpec.SHEET_TOP_PADDING, RatioSheetUiSpec.SHEET_TOP_PADDING)
        assertEquals(FilterSheetUiSpec.SHEET_BOTTOM_PADDING, RatioSheetUiSpec.SHEET_BOTTOM_PADDING)
        assertEquals(FilterSheetUiSpec.SECTION_SPACING, RatioSheetUiSpec.SECTION_SPACING)

        // 3. Crop Bottom Sheet matches Ratio Bottom Sheet layout & design (without Custom Crop)
        assertEquals(RatioSheetUiSpec.GRID_COLUMNS, CropSheetUiSpec.GRID_COLUMNS)
        assertFalse(CropSheetUiSpec.INCLUDES_CUSTOM_CROP_OPTION)
        assertEquals(RatioSheetUiSpec.WRAP_CONTENT_HEIGHT, CropSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertFalse(CropSheetUiSpec.SHOW_UNSELECTED_ITEM_BACKGROUND)
        assertFalse(CropSheetUiSpec.SHOW_ANGLE_NUDGE_BACKGROUND)
        assertEquals(RatioSheetUiSpec.GRID_SPACING, CropSheetUiSpec.GRID_SPACING)
        assertEquals(RatioSheetUiSpec.SHEET_HORIZONTAL_PADDING, CropSheetUiSpec.SHEET_HORIZONTAL_PADDING)
        assertEquals(RatioSheetUiSpec.SECTION_SPACING, CropSheetUiSpec.SECTION_SPACING)

        // 4. Mask uses 5-column Animation-style fixed LARGE layout; Animation & Adjust share universal design
        assertEquals(5, MaskSheetUiSpec.GRID_COLUMNS)
        assertFalse(MaskSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertFalse(MaskSheetUiSpec.SHOW_UNSELECTED_ITEM_BACKGROUND)
        assertEquals(EditorBottomSheetTokens.GridSpacing, MaskSheetUiSpec.GRID_SPACING)
        assertEquals(FilterSheetUiSpec.SECTION_SPACING, MaskSheetUiSpec.SECTION_SPACING)

        assertEquals(4, LayerAnimationSheetUiSpec.GRID_COLUMNS)
        assertFalse(LayerAnimationSheetUiSpec.SHOW_UNSELECTED_ITEM_BACKGROUND)
        assertFalse(LayerAnimationSheetUiSpec.SHOW_BOTTOM_PLAY_PAUSE_BUTTON)
        assertFalse(OverlayAdjustSheetUiSpec.WRAP_CONTENT_HEIGHT)

        // 5. Caption Bottom Sheet extends flush up to Control Bar without outer scrolling or unnecessary boxes
        assertEquals(EditorSheetSize.LARGE, CaptionSheetUiSpec.SHEET_SIZE)
        assertFalse(CaptionSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertFalse(CaptionSheetUiSpec.ENABLE_OUTER_SCROLL)
        assertFalse(CaptionSheetUiSpec.SHOW_UNNECESSARY_BACKGROUND_BOXES)
    }
}
