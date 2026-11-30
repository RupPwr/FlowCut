package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FilterSheetUiSpecTest {

    @Test
    fun gridColumnsIsFixedAtFour() {
        assertEquals(4, FilterSheetUiSpec.GRID_COLUMNS)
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
    fun resolveMosaicStyleNameMatchesAllEightStylesAndFallbacksCleanly() {
        assertEquals(8, MOSAIC_PRESETS.size)
        assertEquals("Pixelate", FilterSheetUiSpec.resolveMosaicStyleName(0))
        assertEquals("Blur", FilterSheetUiSpec.resolveMosaicStyleName(1))
        assertEquals("Dot Matrix", FilterSheetUiSpec.resolveMosaicStyleName(2))
        assertEquals("Blackout", FilterSheetUiSpec.resolveMosaicStyleName(3))
        assertEquals("Crystallize", FilterSheetUiSpec.resolveMosaicStyleName(4))
        assertEquals("Frosted", FilterSheetUiSpec.resolveMosaicStyleName(5))
        assertEquals("Scanlines", FilterSheetUiSpec.resolveMosaicStyleName(6))
        assertEquals("Whiteout", FilterSheetUiSpec.resolveMosaicStyleName(7))
        assertEquals("Pixelate", FilterSheetUiSpec.resolveMosaicStyleName(99))
        assertEquals("Pixelate", FilterSheetUiSpec.resolveMosaicStyleName(-1))
        for (preset in MOSAIC_PRESETS) {
            assertEquals(preset.name, FilterSheetUiSpec.resolveMosaicStyleName(preset.id))
        }
    }
}
