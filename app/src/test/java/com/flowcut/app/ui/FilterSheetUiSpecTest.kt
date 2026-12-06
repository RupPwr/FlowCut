package com.flowcut.app.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterSheetUiSpecTest {

    @Test
    fun gridColumnsIsFixedAtFourWithUnifiedTokens() {
        assertEquals(4, FilterSheetUiSpec.GRID_COLUMNS)
        assertEquals(EditorBottomSheetTokens.GridColumns, FilterSheetUiSpec.GRID_COLUMNS)
        assertEquals(EditorBottomSheetTokens.GridSpacing, FilterSheetUiSpec.GRID_SPACING)
        assertEquals(EditorBottomSheetTokens.CompactHorizontalPadding, FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING)
        assertEquals(EditorBottomSheetTokens.TopPadding, FilterSheetUiSpec.SHEET_TOP_PADDING)
        assertEquals(EditorBottomSheetTokens.BottomPadding, FilterSheetUiSpec.SHEET_BOTTOM_PADDING)
        assertEquals(EditorBottomSheetTokens.SectionSpacing, FilterSheetUiSpec.SECTION_SPACING)
        assertEquals(FlowCutCorners.Control, FilterSheetUiSpec.TILE_CORNER_RADIUS)
        assertEquals(20.dp, FilterSheetUiSpec.TILE_ICON_SIZE)
        assertEquals(EditorBottomSheetTokens.SelectionBadgeSize, FilterSheetUiSpec.TILE_SELECTION_BADGE_SIZE)
        assertEquals(10.dp, FilterSheetUiSpec.TILE_SELECTION_CHECK_SIZE)
        assertEquals(EditorBottomSheetTokens.ActionIconButtonSize, FilterSheetUiSpec.ACTION_ICON_BUTTON_SIZE)
        assertEquals(EditorBottomSheetTokens.ActionIconSize, FilterSheetUiSpec.ACTION_ICON_SIZE)
        assertEquals(EditorBottomSheetTokens.ConfirmIconSize, FilterSheetUiSpec.CONFIRM_ICON_SIZE)
        assertEquals(4.dp, FilterSheetUiSpec.ACTION_ICON_GAP)
        assertEquals(FlowCutCorners.Control, FilterSheetUiSpec.ACTION_ICON_CORNER_RADIUS)
    }

    @Test
    fun fourColumnGridMathProducesBalancedSquareTilesAndZeroWastedRows() {
        // 360dp phone: (360 - 28 - 24) / 4 = 77.0dp per square box
        assertEquals(77.0f, FilterSheetUiSpec.computeSquareTileSizeDp(360f), 0.01f)
        // 412dp phone: (412 - 28 - 24) / 4 = 90.0dp per square box
        assertEquals(90.0f, FilterSheetUiSpec.computeSquareTileSizeDp(412f), 0.01f)
        // Narrow 320dp phone still keeps readable >= 65dp square boxes
        assertTrue(FilterSheetUiSpec.computeSquareTileSizeDp(320f) >= 65f)
        assertEquals(0f, FilterSheetUiSpec.computeSquareTileSizeDp(0f), 0.001f)

        // Exact row counts in 4-column layout: Filter (12 -> 3), Effect (9 -> 3)
        assertEquals(3, FilterSheetUiSpec.computeGridRowCount(FILTER_PRESETS.size))
        assertEquals(3, FilterSheetUiSpec.computeGridRowCount(EFFECT_PRESETS.size))
        assertEquals(0, FilterSheetUiSpec.computeGridRowCount(0))

        val effectHeight = FilterSheetUiSpec.computeGridContentHeightDp(EFFECT_PRESETS.size, 360f)
        val filterHeight = FilterSheetUiSpec.computeGridContentHeightDp(FILTER_PRESETS.size, 360f)
        assertEquals(filterHeight, effectHeight, 0.001f)
        assertEquals((3 * 77.0f) + 16f, filterHeight, 0.01f)
    }

    @Test
    fun mosaicMainBottomSheetUsesFiveColumnSquareGridWithNoMosaicFirst() {
        assertEquals(5, MosaicSheetUiSpec.GRID_COLUMNS)
        assertEquals(-1, MosaicSheetUiSpec.NO_MOSAIC_STYLE_ID)
        assertEquals(EditorSheetSize.LARGE, MosaicSheetUiSpec.SHEET_SIZE)
        assertFalse(MosaicSheetUiSpec.WRAP_CONTENT_HEIGHT)
        assertTrue(
            EditorBottomSheetMath.isFixedHeight(
                MosaicSheetUiSpec.SHEET_SIZE,
                MosaicSheetUiSpec.WRAP_CONTENT_HEIGHT
            )
        )
        assertFalse(MosaicSheetUiSpec.SHOW_UNSELECTED_NO_MOSAIC_BACKGROUND)
        assertFalse(MosaicSheetUiSpec.SHOW_ADD_BUTTON)
        assertFalse(MosaicSheetUiSpec.SHOW_DELETE_BUTTON)
        assertEquals(EditorBottomSheetTokens.GridSpacing, MosaicSheetUiSpec.GRID_SPACING)
        assertEquals(EditorBottomSheetTokens.CompactHorizontalPadding, MosaicSheetUiSpec.SHEET_HORIZONTAL_PADDING)

        // First tile is dedicated "No Mosaic" square box, followed by all 8 mosaic styles (9 total)
        assertEquals(9, MOSAIC_PRESETS.size)
        assertEquals(MosaicSheetUiSpec.NO_MOSAIC_STYLE_ID, MOSAIC_PRESETS.first().id)
        assertEquals("No Mosaic", MOSAIC_PRESETS.first().name)
        assertEquals(listOf(-1, 0, 1, 2, 3, 4, 5, 6, 7), MOSAIC_PRESETS.map { it.id })

        // 360dp phone: (360 - 28 - 32) / 5 = 60.0dp per square box; 9 items -> 2 rows
        val tileSize = FilterSheetUiSpec.computeSquareTileSizeDp(360f, columns = MosaicSheetUiSpec.GRID_COLUMNS)
        assertEquals(60.0f, tileSize, 0.01f)
        assertEquals(2, FilterSheetUiSpec.computeGridRowCount(MOSAIC_PRESETS.size, columns = MosaicSheetUiSpec.GRID_COLUMNS))
        val mosaicHeight = FilterSheetUiSpec.computeGridContentHeightDp(
            MOSAIC_PRESETS.size,
            360f,
            columns = MosaicSheetUiSpec.GRID_COLUMNS
        )
        assertEquals((2 * 60.0f) + 8f, mosaicHeight, 0.01f)

        // Helper sanitation and No Mosaic checks
        assertTrue(MosaicSheetUiSpec.isNoMosaic(MosaicSheetUiSpec.NO_MOSAIC_STYLE_ID))
        assertFalse(MosaicSheetUiSpec.isNoMosaic(0))
        assertEquals(-1, MosaicSheetUiSpec.sanitizeStyleId(-1))
        assertEquals(0, MosaicSheetUiSpec.sanitizeStyleId(0))
        assertEquals(7, MosaicSheetUiSpec.sanitizeStyleId(7))
        assertEquals(0, MosaicSheetUiSpec.sanitizeStyleId(99))
        assertEquals(0, MosaicSheetUiSpec.sanitizeStyleId(-5))
    }

    @Test
    fun sanitizeFilterIntensityClampsRangeAndHandlesNonFinite() {
        assertEquals(0f, FilterSheetUiSpec.sanitizeFilterIntensity(-0.5f), 0.0001f)
        assertEquals(1f, FilterSheetUiSpec.sanitizeFilterIntensity(1.8f), 0.0001f)
        assertEquals(0.45f, FilterSheetUiSpec.sanitizeFilterIntensity(0.45f), 0.0001f)
        assertEquals(FilterSheetUiSpec.DEFAULT_INTENSITY, FilterSheetUiSpec.sanitizeFilterIntensity(Float.NaN), 0.0001f)
        assertEquals(FilterSheetUiSpec.DEFAULT_INTENSITY, FilterSheetUiSpec.sanitizeFilterIntensity(Float.POSITIVE_INFINITY), 0.0001f)
    }

    @Test
    fun intensityPercentRoundsAccuratelyWithinZeroToHundred() {
        assertEquals(0, FilterSheetUiSpec.intensityPercent(0f))
        assertEquals(25, FilterSheetUiSpec.intensityPercent(0.25f))
        assertEquals(80, FilterSheetUiSpec.intensityPercent(0.80f))
        assertEquals(100, FilterSheetUiSpec.intensityPercent(1.0f))
        assertEquals(0, FilterSheetUiSpec.intensityPercent(-2f))
        assertEquals(100, FilterSheetUiSpec.intensityPercent(5f))
    }

    @Test
    fun resolveFilterPresetNameMatchesAllTwelvePresetsAndFallbacksCleanly() {
        assertEquals("None", FilterSheetUiSpec.resolveFilterPresetName(0))
        assertEquals("Vivid", FilterSheetUiSpec.resolveFilterPresetName(1))
        assertEquals("Warm", FilterSheetUiSpec.resolveFilterPresetName(2))
        assertEquals("Cool", FilterSheetUiSpec.resolveFilterPresetName(3))
        assertEquals("Teal & Orange", FilterSheetUiSpec.resolveFilterPresetName(4))
        assertEquals("Vintage", FilterSheetUiSpec.resolveFilterPresetName(5))
        assertEquals("Noir B&W", FilterSheetUiSpec.resolveFilterPresetName(6))
        assertEquals("Matte Fade", FilterSheetUiSpec.resolveFilterPresetName(7))
        assertEquals("Cyberpunk", FilterSheetUiSpec.resolveFilterPresetName(8))
        assertEquals("Golden Hour", FilterSheetUiSpec.resolveFilterPresetName(9))
        assertEquals("Dramatic", FilterSheetUiSpec.resolveFilterPresetName(10))
        assertEquals("Pastel", FilterSheetUiSpec.resolveFilterPresetName(11))
        assertEquals("None", FilterSheetUiSpec.resolveFilterPresetName(99))
        assertEquals("None", FilterSheetUiSpec.resolveFilterPresetName(-1))
    }

    @Test
    fun resolveEffectPresetNameMatchesAllNinePresetsAndDefaultIntensity() {
        assertEquals(0.70f, FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY, 0.0001f)
        assertEquals(
            FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY,
            FilterSheetUiSpec.sanitizeFilterIntensity(Float.NaN, FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY),
            0.0001f
        )
        assertEquals("None", FilterSheetUiSpec.resolveEffectPresetName(0))
        assertEquals("RGB Split", FilterSheetUiSpec.resolveEffectPresetName(1))
        assertEquals("Vignette", FilterSheetUiSpec.resolveEffectPresetName(2))
        assertEquals("VHS", FilterSheetUiSpec.resolveEffectPresetName(3))
        assertEquals("Pulse", FilterSheetUiSpec.resolveEffectPresetName(4))
        assertEquals("Shake", FilterSheetUiSpec.resolveEffectPresetName(5))
        assertEquals("Flash", FilterSheetUiSpec.resolveEffectPresetName(6))
        assertEquals("Glow", FilterSheetUiSpec.resolveEffectPresetName(7))
        assertEquals("Pixelate", FilterSheetUiSpec.resolveEffectPresetName(8))
        assertEquals("None", FilterSheetUiSpec.resolveEffectPresetName(99))
        assertEquals("None", FilterSheetUiSpec.resolveEffectPresetName(-1))
    }

    @Test
    fun sanitizeMosaicIntensityClampsToMinAndMaxAndHandlesNonFinite() {
        assertEquals(0.50f, FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY, 0.0001f)
        assertEquals(0.10f, FilterSheetUiSpec.sanitizeMosaicIntensity(0f), 0.0001f)
        assertEquals(0.10f, FilterSheetUiSpec.sanitizeMosaicIntensity(-1f), 0.0001f)
        assertEquals(1.0f, FilterSheetUiSpec.sanitizeMosaicIntensity(2.5f), 0.0001f)
        assertEquals(0.65f, FilterSheetUiSpec.sanitizeMosaicIntensity(0.65f), 0.0001f)
        assertEquals(
            FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY,
            FilterSheetUiSpec.sanitizeMosaicIntensity(Float.NaN),
            0.0001f
        )
        assertEquals(
            FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY,
            FilterSheetUiSpec.sanitizeMosaicIntensity(Float.NEGATIVE_INFINITY),
            0.0001f
        )
    }

    @Test
    fun sanitizeMosaicFeatherAndPercentClampAccurately() {
        assertEquals(0f, FilterSheetUiSpec.sanitizeMosaicFeather(-0.2f), 0.0001f)
        assertEquals(0.30f, FilterSheetUiSpec.sanitizeMosaicFeather(0.9f), 0.0001f)
        assertEquals(0.15f, FilterSheetUiSpec.sanitizeMosaicFeather(0.15f), 0.0001f)
        assertEquals(
            FilterSheetUiSpec.DEFAULT_MOSAIC_FEATHER,
            FilterSheetUiSpec.sanitizeMosaicFeather(Float.NaN),
            0.0001f
        )
        assertEquals(0, FilterSheetUiSpec.mosaicFeatherPercent(0f))
        assertEquals(50, FilterSheetUiSpec.mosaicFeatherPercent(0.15f))
        assertEquals(100, FilterSheetUiSpec.mosaicFeatherPercent(0.30f))
        assertEquals(100, FilterSheetUiSpec.mosaicFeatherPercent(1.5f))
    }

    @Test
    fun resolveMosaicStyleNameMatchesNoMosaicAndAllEightStylesAndFallbacksCleanly() {
        assertEquals(9, MOSAIC_PRESETS.size)
        assertEquals("No Mosaic", FilterSheetUiSpec.resolveMosaicStyleName(MosaicSheetUiSpec.NO_MOSAIC_STYLE_ID))
        assertEquals("Pixelate", FilterSheetUiSpec.resolveMosaicStyleName(0))
        assertEquals("Blur", FilterSheetUiSpec.resolveMosaicStyleName(1))
        assertEquals("Dot Matrix", FilterSheetUiSpec.resolveMosaicStyleName(2))
        assertEquals("Blackout", FilterSheetUiSpec.resolveMosaicStyleName(3))
        assertEquals("Crystallize", FilterSheetUiSpec.resolveMosaicStyleName(4))
        assertEquals("Frosted", FilterSheetUiSpec.resolveMosaicStyleName(5))
        assertEquals("Scanlines", FilterSheetUiSpec.resolveMosaicStyleName(6))
        assertEquals("Whiteout", FilterSheetUiSpec.resolveMosaicStyleName(7))
        assertEquals("Pixelate", FilterSheetUiSpec.resolveMosaicStyleName(99))
        assertEquals("Pixelate", FilterSheetUiSpec.resolveMosaicStyleName(-99))
        for (preset in MOSAIC_PRESETS) {
            assertEquals(preset.name, FilterSheetUiSpec.resolveMosaicStyleName(preset.id))
        }
    }
}
