package com.flowcut.app.ui

import com.flowcut.app.engine.ActiveLayerSet
import com.flowcut.app.engine.CompiledLayerPlan
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.RenderStateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolbarOrderingSpecTest {

    @Test
    fun mainToolbarOrderMatchesExactSpec() {
        assertEquals(
            listOf("Trim", "Audio", "Text", "Caption", "Sticker", "Overlay", "Filter", "Effect", "Mosaic"),
            ToolbarOrderingSpec.MAIN_TOOLS
        )
    }

    @Test
    fun mainClipToolOptionsMatchExactSpec() {
        assertEquals(
            listOf("Trim", "Split", "Volume", "Speed", "Delete", "Crop", "Adjust"),
            ToolbarOrderingSpec.MAIN_CLIP_OPTIONS.take(7)
        )
        assertTrue(
            ToolbarOrderingSpec.MAIN_CLIP_OPTIONS.containsAll(
                listOf("Filter", "Effect", "Background", "Chroma Key", "Mask", "Audio FX", "Rotate", "Flip", "Opacity", "Copy", "Replace", "Freeze", "Reverse")
            )
        )
    }

    @Test
    fun previewApplyToAllStyleIsCompactAndThemeAligned() {
        assertEquals(FlowCutCorners.Control, PreviewApplyToAllStyle.CornerRadius)
        assertEquals(FlowCutShapes.Control, PreviewApplyToAllStyle.Shape)
        assertTrue(PreviewApplyToAllStyle.HorizontalPadding.value <= 8f)
        assertTrue(PreviewApplyToAllStyle.VerticalPadding.value <= 6f)
    }

    @Test
    fun textToolOptionsMatchExactSpec() {
        assertEquals(
            listOf("Add Text", "Split", "Edit", "Font", "Delete", "Color", "Animation", "Adjust", "Blend", "Copy"),
            ToolbarOrderingSpec.TEXT_OPTIONS
        )
    }

    @Test
    fun stickerToolOptionsMatchExactSpec() {
        assertEquals(
            listOf("Add", "Split", "Animation", "Adjust", "Blend", "Delete", "Replace", "Copy"),
            ToolbarOrderingSpec.STICKER_OPTIONS
        )
    }

    @Test
    fun pipOverlayToolOptionsStartWithExactOrderedPrimaryControls() {
        assertEquals(
            listOf("Add", "Split", "Speed", "Volume", "Delete", "Crop", "Animation", "Adjust", "Copy"),
            ToolbarOrderingSpec.PIP_OPTIONS.take(9)
        )
        assertTrue(ToolbarOrderingSpec.PIP_OPTIONS.containsAll(listOf("Mask", "Cutout", "Opacity", "Blend", "Audio FX", "Rotate", "Flip")))
    }

    @Test
    fun audioToolOptionsMatchExactSpec() {
        assertEquals(
            listOf("Add", "Split", "Speed", "Volume", "Delete", "Fade", "Audio FX", "Animation", "Copy"),
            ToolbarOrderingSpec.AUDIO_ITEM_OPTIONS
        )
        assertEquals(
            listOf("Local", "Effects", "Extract", "Record"),
            ToolbarOrderingSpec.AUDIO_GROUP_OPTIONS
        )
        assertFalse(ToolbarOrderingSpec.AUDIO_ITEM_OPTIONS.contains("Caption"))
        assertFalse(ToolbarOrderingSpec.AUDIO_GROUP_OPTIONS.contains("Caption"))
        assertFalse(ToolbarOrderingSpec.AUDIO_GROUP_OPTIONS.contains("Sounds"))
    }

    @Test
    fun mainToolbarTextClickDirectlyActivatesEditTextWhenNoTextLayerAtPlayhead() {
        val stickerUnderPlayhead = OverlayItem(
            id = "stk_1",
            type = LayerType.STICKER,
            laneIndex = 0,
            zIndex = 2,
            startUs = 0L,
            endUs = 4_000_000L
        )
        val textLow = OverlayItem(
            id = "txt_1",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 1,
            startUs = 1_000_000L,
            endUs = 3_000_000L,
            text = "Hello"
        )
        val textHigh = OverlayItem(
            id = "txt_2",
            type = LayerType.TEXT,
            laneIndex = 1,
            zIndex = 5,
            startUs = 1_500_000L,
            endUs = 3_000_000L,
            text = "Top"
        )

        // No text layers at all -> activate Edit Text directly
        assertTrue(shouldActivateEditTextOnMainTextClick(emptyList(), 0L))
        assertTrue(shouldActivateEditTextOnMainTextClick(listOf(stickerUnderPlayhead), 1_000_000L))

        val layers = listOf(stickerUnderPlayhead, textLow, textHigh)

        // Playhead before text range -> activate Edit Text directly
        assertTrue(shouldActivateEditTextOnMainTextClick(layers, 500_000L))
        assertNull(findTextOverlayAtPlayhead(layers, 500_000L))

        // Playhead inside single text range -> select that text layer (do not open new Edit Text)
        assertFalse(shouldActivateEditTextOnMainTextClick(layers, 1_200_000L))
        assertEquals("txt_1", findTextOverlayAtPlayhead(layers, 1_200_000L)?.id)

        // Playhead inside overlapping text ranges -> pick highest zIndex text layer
        assertFalse(shouldActivateEditTextOnMainTextClick(layers, 2_000_000L))
        assertEquals("txt_2", findTextOverlayAtPlayhead(layers, 2_000_000L)?.id)

        // Playhead at or past exact endUs -> no active text under playhead -> activate Edit Text directly
        assertTrue(shouldActivateEditTextOnMainTextClick(layers, 3_000_000L))
        assertTrue(shouldActivateEditTextOnMainTextClick(layers, 5_000_000L))
    }

    @Test
    fun filterEffectSheetStateTransitionsAreMutuallyExclusiveAndPreserveItemValues() {
        val state = FilterEffectSheetState()
        val filterItem = OverlayItem(
            id = "flt_1",
            type = LayerType.FILTER,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 4_000_000L,
            filterPresetId = 4,
            filterIntensity = 0.65f
        )
        val effectItem = OverlayItem(
            id = "eff_1",
            type = LayerType.EFFECT,
            laneIndex = 1,
            zIndex = 1,
            startUs = 0L,
            endUs = 4_000_000L,
            effectPresetId = 3,
            effectIntensity = 0.72f
        )
        val mosaicItem = OverlayItem(
            id = "mos_1",
            type = LayerType.MOSAIC,
            laneIndex = 2,
            zIndex = 2,
            startUs = 0L,
            endUs = 4_000_000L,
            mosaicStyle = 5,
            mosaicIntensity = 0.8f,
            mosaicFeather = 0.12f
        )

        // Filter new -> Filter adjust
        state.openFilterForTarget(null)
        assertTrue(state.isFilterSheetVisible)
        assertTrue(state.filterIsNewItem)
        assertNull(state.filterTargetOverlayId)

        state.openFilterAdjust(filterItem)
        assertFalse(state.isFilterSheetVisible)
        assertTrue(state.isFilterAdjustSheetVisible)
        assertEquals("flt_1", state.filterTargetOverlayId)
        assertEquals(4, state.filterInitialPresetId)
        assertEquals(0.65f, state.filterInitialIntensity, 0.0001f)

        // Effect edit & adjust dismisses filter adjust
        state.openEffectEdit(effectItem)
        assertFalse(state.isFilterAdjustSheetVisible)
        assertTrue(state.isEffectSheetVisible)
        assertEquals("eff_1", state.effectTargetOverlayId)
        assertEquals(3, state.effectInitialPresetId)

        state.openEffectAdjust(effectItem)
        assertFalse(state.isEffectSheetVisible)
        assertTrue(state.isEffectAdjustSheetVisible)
        assertEquals(0.72f, state.effectInitialIntensity, 0.0001f)

        // Mosaic edit & adjust dismisses effect adjust
        state.openMosaicEdit(mosaicItem)
        assertFalse(state.isEffectAdjustSheetVisible)
        assertTrue(state.isMosaicSheetVisible)
        assertEquals("mos_1", state.mosaicTargetOverlayId)
        assertEquals(5, state.mosaicInitialStyle)

        state.openMosaicAdjust(mosaicItem)
        assertFalse(state.isMosaicSheetVisible)
        assertTrue(state.isMosaicAdjustSheetVisible)
        assertEquals(0.8f, state.mosaicInitialIntensity, 0.0001f)
        assertEquals(0.12f, state.mosaicInitialFeather, 0.0001f)
    }

    @Test
    fun previewAndExportFilterEffectStateResolvesActivePresetsAcrossTimeline() {
        val layers = listOf(
            OverlayItem(
                id = "flt_a",
                type = LayerType.FILTER,
                laneIndex = 0,
                zIndex = 0,
                startUs = 1_000_000L,
                endUs = 5_000_000L,
                filterPresetId = 2,
                filterIntensity = 0.85f
            ),
            OverlayItem(
                id = "eff_a",
                type = LayerType.EFFECT,
                laneIndex = 1,
                zIndex = 1,
                startUs = 2_000_000L,
                endUs = 5_000_000L,
                effectPresetId = 7,
                effectIntensity = 0.55f
            )
        )
        val plan = CompiledLayerPlan.compile(layers)
        val activeSet = ActiveLayerSet()

        val before = RenderStateStore.resolveFilterAndEffectState(
            clip = null,
            liveOverride = null,
            plan = plan,
            tUs = 500_000L,
            activeLayerSet = activeSet
        )
        assertEquals(0, before.filterPresetId)
        assertEquals(0, before.effectPresetId)

        val mid = RenderStateStore.resolveFilterAndEffectState(
            clip = null,
            liveOverride = null,
            plan = plan,
            tUs = 3_000_000L,
            activeLayerSet = activeSet
        )
        assertEquals(2, mid.filterPresetId)
        assertEquals(0.85f, mid.filterIntensity, 0.0001f)
        assertEquals(7, mid.effectPresetId)
        assertEquals(0.55f, mid.effectIntensity, 0.0001f)

        // Clamped end-of-timeline frame (totalUs - 1L) still resolves active filter & effect
        val finalFrameClamped = RenderStateStore.resolveFilterAndEffectState(
            clip = null,
            liveOverride = null,
            plan = plan,
            tUs = 4_999_999L,
            activeLayerSet = activeSet
        )
        assertEquals(2, finalFrameClamped.filterPresetId)
        assertEquals(7, finalFrameClamped.effectPresetId)
    }

    @Test
    fun adaptiveToolbarLayoutCentersFewItemsEvenlyAndScrollsOverflow() {
        // 1 item (e.g. Cutout -> Chroma Key) sits centered without scrolling
        val single = AdaptiveToolbarLayoutMath.computePlacements(
            viewportWidthPx = 300,
            itemWidthsPx = listOf(64),
            edgePaddingPx = 8,
            minSpacingPx = 10,
            maxItemGapPx = 56
        )
        assertFalse(single.needsScroll)
        assertEquals(300, single.contentWidthPx)
        assertEquals(listOf(118), single.xPositionsPx)

        // 2 items sit symmetrically centered with balanced gap
        val pair = AdaptiveToolbarLayoutMath.computePlacements(
            viewportWidthPx = 300,
            itemWidthsPx = listOf(52, 52),
            edgePaddingPx = 8,
            minSpacingPx = 10,
            maxItemGapPx = 56
        )
        assertFalse(pair.needsScroll)
        val pairGap = pair.xPositionsPx[1] - (pair.xPositionsPx[0] + 52)
        val pairRightMargin = 300 - (pair.xPositionsPx[1] + 52)
        assertEquals(56, pairGap)
        assertTrue(kotlin.math.abs(pair.xPositionsPx[0] - pairRightMargin) <= 1)

        // 3 items get equal even spacing across the center
        val trio = AdaptiveToolbarLayoutMath.computePlacements(
            viewportWidthPx = 316,
            itemWidthsPx = listOf(52, 52, 52),
            edgePaddingPx = 8,
            minSpacingPx = 10,
            maxItemGapPx = 56
        )
        assertFalse(trio.needsScroll)
        val gap1 = trio.xPositionsPx[1] - (trio.xPositionsPx[0] + 52)
        val gap2 = trio.xPositionsPx[2] - (trio.xPositionsPx[1] + 52)
        assertEquals(40, gap1)
        assertEquals(gap1, gap2)

        // Overflowing items switch cleanly to horizontal scroll with minSpacing
        val many = AdaptiveToolbarLayoutMath.computePlacements(
            viewportWidthPx = 300,
            itemWidthsPx = List(8) { 52 },
            edgePaddingPx = 8,
            minSpacingPx = 10,
            maxItemGapPx = 56
        )
        assertTrue(many.needsScroll)
        assertEquals(8, many.xPositionsPx.first())
        assertTrue(many.contentWidthPx > 300)
    }
}
