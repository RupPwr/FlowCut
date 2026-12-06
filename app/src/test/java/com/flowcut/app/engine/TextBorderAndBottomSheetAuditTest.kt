package com.flowcut.app.engine

import androidx.compose.ui.unit.dp
import com.flowcut.app.storage.OverlayItemDraft
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import com.flowcut.app.ui.EditorBottomSheetMath
import com.flowcut.app.ui.EditorBottomSheetTokens
import com.flowcut.app.ui.EditorSheetSize
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying:
 * 1. Text Border 0% Opacity bug fix (strictly invisible at 0%, zero fallback outline).
 * 2. Independent Text Border Color, Thickness, and Opacity controls & persistence.
 * 3. Edge-to-Edge Bottom Sheet tokens (zero side borders/margins while preserving vertical layout).
 */
class TextBorderAndBottomSheetAuditTest {

    @Test
    fun textBorder_zeroOpacity_isStrictlyInvisibleEvenWithFullThickness() {
        assertFalse(TextBorderMath.isBorderVisible(borderAlpha = 0f, borderThickness = 1f))
        assertFalse(TextBorderMath.isBorderVisible(borderAlpha = 0.004f, borderThickness = 1f))
        assertFalse(TextBorderMath.isBorderVisible(borderAlpha = -0.2f, borderThickness = 0.8f))
        assertFalse(TextBorderMath.isBorderVisible(borderAlpha = Float.NaN, borderThickness = 0.8f))
        assertEquals(0, TextBorderMath.resolveBorderAlphaByte(0f))
        assertEquals(0, TextBorderMath.resolveBorderAlphaByte(0.004f))
        assertEquals(
            0f,
            TextBorderMath.resolveBorderStrokeWidthPx(
                borderThickness = 1f,
                borderAlpha = 0f,
                effScale = 2f
            ),
            0.0001f
        )
        assertEquals(
            16f,
            TextBorderMath.resolveBorderPaddingPx(borderThickness = 1f, borderAlpha = 0f),
            0.0001f
        )
    }

    @Test
    fun textBorder_zeroThickness_isStrictlyInvisibleEvenWithFullOpacity() {
        assertFalse(TextBorderMath.isBorderVisible(borderAlpha = 1f, borderThickness = 0f))
        assertFalse(TextBorderMath.isBorderVisible(borderAlpha = 1f, borderThickness = 0.004f))
        assertEquals(
            0f,
            TextBorderMath.resolveBorderStrokeWidthPx(
                borderThickness = 0f,
                borderAlpha = 1f,
                effScale = 2f
            ),
            0.0001f
        )
        assertEquals(
            16f,
            TextBorderMath.resolveBorderPaddingPx(borderThickness = 0f, borderAlpha = 1f),
            0.0001f
        )
    }

    @Test
    fun textBorder_thicknessIsIndependentFromOpacity() {
        val strokeAt25Opacity = TextBorderMath.resolveBorderStrokeWidthPx(
            borderThickness = 0.6f,
            borderAlpha = 0.25f,
            effScale = 1.5f
        )
        val strokeAt100Opacity = TextBorderMath.resolveBorderStrokeWidthPx(
            borderThickness = 0.6f,
            borderAlpha = 1.0f,
            effScale = 1.5f
        )
        assertTrue(strokeAt25Opacity > 0f)
        assertEquals(strokeAt25Opacity, strokeAt100Opacity, 0.0001f)

        val thin = TextBorderMath.resolveBorderStrokeWidthPx(0.2f, 1.0f, 1.0f)
        val medium = TextBorderMath.resolveBorderStrokeWidthPx(0.5f, 1.0f, 1.0f)
        val thick = TextBorderMath.resolveBorderStrokeWidthPx(1.0f, 1.0f, 1.0f)
        assertTrue(thin < medium)
        assertTrue(medium < thick)
        assertEquals(TextBorderMath.MAX_BORDER_STROKE_PX, thick, 0.001f)
    }

    @Test
    fun textBorder_colorAndAlphaResolutionPreservesRgbChannels() {
        val red = 0xFFFF2244.toInt()
        val transparentRed = TextBorderMath.resolveBorderColorArgb(red, 0f)
        assertEquals(0x00FF2244, transparentRed)

        val halfRed = TextBorderMath.resolveBorderColorArgb(red, 0.5f)
        assertEquals(0x80FF2244.toInt(), halfRed)

        val solidRed = TextBorderMath.resolveBorderColorArgb(red, 1.0f)
        assertEquals(0xFFFF2244.toInt(), solidRed)
    }

    @Test
    fun textBorder_controlInteractionsAreConsistentAndRespectExplicitZeroOpacity() {
        // Picking a color on BORDER tab enables visible border if opacity or thickness was 0
        val (pickedAlpha, pickedThickness) = TextBorderMath.resolveOnBorderColorPick(0f, 0f)
        assertEquals(1.0f, pickedAlpha, 0.0001f)
        assertEquals(TextBorderMath.DEFAULT_BORDER_THICKNESS, pickedThickness, 0.0001f)

        // Raising opacity from 0 when thickness was 0 restores default visible thickness
        assertEquals(
            TextBorderMath.DEFAULT_BORDER_THICKNESS,
            TextBorderMath.resolveThicknessOnOpacityChange(currentThickness = 0f, newAlpha = 0.8f),
            0.0001f
        )

        // Adjusting thickness on untouched fresh text (not explicitly zeroed) reveals border at 100%
        assertEquals(
            1.0f,
            TextBorderMath.resolveAlphaOnThicknessChange(
                currentAlpha = 0f,
                newThickness = 0.7f,
                userZeroedOpacity = false
            ),
            0.0001f
        )

        // If user explicitly dragged Opacity to 0%, adjusting thickness keeps opacity strictly 0%
        assertEquals(
            0f,
            TextBorderMath.resolveAlphaOnThicknessChange(
                currentAlpha = 0f,
                newThickness = 0.7f,
                userZeroedOpacity = true
            ),
            0.0001f
        )
    }

    @Test
    fun overlayTextureCache_contentHashTracksBorderThicknessAlphaAndColor() {
        val cache = OverlayTextureCache()
        val base = OverlayItem(
            id = "txt-1",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 10,
            startUs = 0L,
            endUs = 2_000_000L,
            text = "FlowCut",
            borderColorArgb = 0xFFFF0000.toInt(),
            borderAlpha = 0.8f,
            borderThickness = 0.4f
        )
        val thicker = base.copy(borderThickness = 0.9f)
        val zeroAlpha = base.copy(borderAlpha = 0.0f)
        val blueColor = base.copy(borderColorArgb = 0xFF0000FF.toInt())

        val hBase = cache.computeContentHash(base)
        assertNotEquals(hBase, cache.computeContentHash(thicker))
        assertNotEquals(hBase, cache.computeContentHash(zeroAlpha))
        assertNotEquals(hBase, cache.computeContentHash(blueColor))
    }

    @Test
    fun projectStore_roundTripsBorderThicknessAndDefaultsLegacyDrafts() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val item = OverlayItem(
            id = "txt-border-save",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 5,
            startUs = 0L,
            endUs = 3_000_000L,
            text = "Outline",
            borderColorArgb = 0xFF00FFAA.toInt(),
            borderAlpha = 0.75f,
            borderThickness = 0.85f
        )
        val encoded = json.encodeToString(item.toDraft())
        val restored = json.decodeFromString<OverlayItemDraft>(encoded).toDomain()
        assertEquals(0xFF00FFAA.toInt(), restored.borderColorArgb)
        assertEquals(0.75f, restored.borderAlpha, 0.0001f)
        assertEquals(0.85f, restored.borderThickness, 0.0001f)

        // Legacy JSON missing borderThickness defaults cleanly to DEFAULT_BORDER_THICKNESS
        val legacyJson = """{"id":"legacy-1","type":"TEXT","laneIndex":0,"zIndex":1,"startUs":0,"endUs":1000000,"borderAlpha":0.0}"""
        val legacyRestored = json.decodeFromString<OverlayItemDraft>(legacyJson).toDomain()
        assertEquals(0f, legacyRestored.borderAlpha, 0.0001f)
        assertEquals(TextBorderMath.DEFAULT_BORDER_THICKNESS, legacyRestored.borderThickness, 0.0001f)
    }

    @Test
    fun bottomSheetTokens_areEdgeToEdgeWithZeroSideBordersAndIntactVerticalSizing() {
        assertEquals(0.dp, EditorBottomSheetTokens.SideBorderWidth)
        assertEquals(0.dp, EditorBottomSheetTokens.HorizontalMargin)
        assertFalse(EditorBottomSheetTokens.DrawSideBorders)
        assertTrue(EditorBottomSheetTokens.BorderWidth > 0.dp)

        // Vertical positioning math remains completely unchanged
        assertEquals(
            EditorBottomSheetTokens.SmallHeightDp,
            EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.SMALL, 304f),
            0.01f
        )
        assertEquals(
            304f,
            EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.LARGE, 304f),
            0.01f
        )
        assertEquals(
            338f,
            EditorBottomSheetMath.resolveSheetHeightDp(EditorSheetSize.CONTROL_BAR, 304f, 338f),
            0.01f
        )
    }
}
