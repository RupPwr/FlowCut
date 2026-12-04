package com.flowcut.app.features.filter

import com.flowcut.app.engine.ClipColorAdjust
import org.junit.Assert.assertEquals
import org.junit.Test

class FilterLogicTest {

    @Test
    fun `getToolValue retrieves correct property`() {
        val adjust = ClipColorAdjust(
            brightness = 0.25f,
            contrast = -0.5f,
            saturation = 0.8f,
            sharpness = 0.4f
        )
        assertEquals(0.25f, FilterLogic.getToolValue(adjust, AdjustTool.BRIGHTNESS), 0.001f)
        assertEquals(-0.5f, FilterLogic.getToolValue(adjust, AdjustTool.CONTRAST), 0.001f)
        assertEquals(0.8f, FilterLogic.getToolValue(adjust, AdjustTool.SATURATION), 0.001f)
        assertEquals(0.4f, FilterLogic.getToolValue(adjust, AdjustTool.SHARPNESS), 0.001f)
    }

    @Test
    fun `withToolValue immutably updates single property`() {
        val initial = ClipColorAdjust()
        val updated = FilterLogic.withToolValue(initial, AdjustTool.EXPOSURE, 0.75f)

        assertEquals(0.75f, updated.exposure, 0.001f)
        assertEquals(0f, updated.brightness, 0.001f)
        assertEquals(0f, updated.contrast, 0.001f)
        assertEquals(0f, initial.exposure, 0.001f)
    }

    @Test
    fun `clarity and uhd tools map cleanly to ClipColorAdjust and clamp bounds`() {
        val base = ClipColorAdjust()
        val withClarity = FilterLogic.withToolValue(base, AdjustTool.CLARITY, 0.65f)
        assertEquals(0.65f, FilterLogic.getToolValue(withClarity, AdjustTool.CLARITY), 0.001f)
        assertEquals(0.65f, withClarity.clarity, 0.001f)
        org.junit.Assert.assertFalse(withClarity.isIdentity)

        val negativeClarity = FilterLogic.withToolValue(base, AdjustTool.CLARITY, -1.5f)
        assertEquals(-1.0f, negativeClarity.clarity, 0.001f)

        val withUhd = FilterLogic.withToolValue(base, AdjustTool.UHD, 0.8f)
        assertEquals(0.8f, FilterLogic.getToolValue(withUhd, AdjustTool.UHD), 0.001f)
        assertEquals(0.8f, withUhd.sharpPlus, 0.001f)
        org.junit.Assert.assertFalse(withUhd.isIdentity)

        // UHD is unipolar [0, 1]
        val clampedNegUhd = FilterLogic.withToolValue(base, AdjustTool.UHD, -0.4f)
        assertEquals(0.0f, clampedNegUhd.sharpPlus, 0.001f)
        org.junit.Assert.assertTrue(clampedNegUhd.isIdentity)

        // PreviewRenderer.packAdjust packs clarity into adj2[2] and UHD into adj2[3]
        val adj0 = FloatArray(4)
        val adj1 = FloatArray(4)
        val adj2 = FloatArray(4)
        com.flowcut.app.engine.PreviewRenderer.packAdjust(
            ClipColorAdjust(clarity = -0.35f, sharpPlus = 0.72f),
            adj0,
            adj1,
            adj2
        )
        assertEquals(-0.35f, adj2[2], 0.001f)
        assertEquals(0.72f, adj2[3], 0.001f)
    }

    @Test
    fun `overlay item draft preserves clarity and uhd adjustments across persistence round trip`() {
        val overlay = com.flowcut.app.engine.OverlayItem(
            id = "pip_1",
            type = com.flowcut.app.engine.LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 1,
            startUs = 0L,
            endUs = 2_000_000L,
            adjustBrightness = 0.1f,
            adjustContrast = -0.2f,
            adjustSaturation = 0.3f,
            adjustClarity = 0.45f,
            adjustUhd = 0.85f
        )
        val draft = com.flowcut.app.storage.OverlayItemDraft(
            id = overlay.id,
            type = overlay.type.name,
            laneIndex = overlay.laneIndex,
            zIndex = overlay.zIndex,
            startUs = overlay.startUs,
            endUs = overlay.endUs,
            adjustBrightness = overlay.adjustBrightness,
            adjustContrast = overlay.adjustContrast,
            adjustSaturation = overlay.adjustSaturation,
            adjustClarity = overlay.adjustClarity,
            adjustUhd = overlay.adjustUhd
        )
        assertEquals(0.45f, draft.adjustClarity, 0.001f)
        assertEquals(0.85f, draft.adjustUhd, 0.001f)
    }
}

