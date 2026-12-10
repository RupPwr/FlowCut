package com.flowcut.app.engine

import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.core.model.ClipRenderParams
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import com.flowcut.app.engine.perf.TierPolicy
import com.flowcut.app.ui.timeline.TimelineFocusState
import com.flowcut.app.ui.timeline.TimelineHitTester
import com.flowcut.app.ui.timeline.TimelineSelection
import com.flowcut.app.ui.timeline.TimelineZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiLayerPhasesTest {

    @Test
    fun c1_activeLayerSetResolvesLargeMultiLayerCountAndClampsSmallCapacity() {
        val items = mutableListOf<OverlayItem>()
        for (i in 0 until 100) {
            items.add(
                OverlayItem(
                    id = "txt_$i",
                    type = LayerType.TEXT,
                    laneIndex = 0,
                    startUs = 0L,
                    endUs = 10_000_000L,
                    zIndex = i,
                    text = "T$i"
                )
            )
        }
        for (i in 0 until 20) {
            items.add(
                OverlayItem(
                    id = "flt_$i",
                    type = LayerType.FILTER,
                    laneIndex = 0,
                    startUs = 0L,
                    endUs = 10_000_000L,
                    zIndex = 200 + i,
                    filterPresetId = (i % 5) + 1
                )
            )
        }

        val plan = CompiledLayerPlan.compile(items)

        // Default ActiveLayerSet handles 100 visuals and 20 filters without truncation or crash
        val defaultSet = ActiveLayerSet()
        assertTrue(plan.resolveAt(5_000_000L, defaultSet))
        assertEquals(100, defaultSet.visualCount)
        assertEquals(20, defaultSet.filterCount)

        // Small custom ActiveLayerSet clamps counts safely to backing array sizes
        val smallSet = ActiveLayerSet(maxVisuals = 4, maxFilters = 2)
        assertTrue(plan.resolveAt(5_000_000L, smallSet))
        assertEquals(4, smallSet.visualCount)
        assertEquals(2, smallSet.filterCount)
    }

    @Test
    fun c2_findValidDropPositionOption3RejectsInteriorOverlap() {
        val blocker = OverlayItem(
            id = "b1",
            type = LayerType.AUDIO,
            laneIndex = 0,
            startUs = 2_000_000L,
            endUs = 4_000_000L,
            zIndex = 0
        )
        val dragged = OverlayItem(
            id = "d1",
            type = LayerType.AUDIO,
            laneIndex = 0,
            startUs = 5_000_000L,
            endUs = 10_000_000L,
            zIndex = 1
        )
        val result = findValidDropPositionOnRows(
            items = listOf(blocker, dragged),
            itemId = "d1",
            targetLaneIndex = 0,
            desiredStartUs = 0L,
            totalProjectDurationUs = 10_000_000L
        )
        assertNotNull(result)
        val pos = result!!
        val overlapsBlocker = (pos.laneIndex == 0) && (blocker.startUs < pos.endUs && blocker.endUs > pos.startUs)
        assertTrue("Drop result $pos must not overlap interior blocker", !overlapsBlocker)
    }

    @Test
    fun h3_rowAPinHitTestUsesUnified8DpClusteringWithoutFalseConflicts() {
        val zoom = TimelineZoomState().apply { dpPerSecond = 50.0 }
        val density = 1f
        val halfWidthPx = 200f
        val playheadUs = 0L
        val rowATopPx = TimelineHitTester.ROW_A_TOP_DP * density
        val rowABottomPx = TimelineHitTester.ROW_A_BOTTOM_DP * density
        val tapY = (rowATopPx + rowABottomPx) / 2f

        // Two separate pins 24dp apart (0.48s at 50dp/s): tapping closer to p1
        // is inside 18dp touch radius of BOTH, yet they are NOT stacked (> 8dp apart).
        val p1 = OverlayItem(id = "p1", type = LayerType.TEXT, laneIndex = 0, startUs = 1_000_000L, endUs = 2_000_000L, zIndex = 1)
        val p2 = OverlayItem(id = "p2", type = LayerType.TEXT, laneIndex = 0, startUs = 1_480_000L, endUs = 2_480_000L, zIndex = 2)
        val x1 = zoom.timeUsToX(p1.startUs, playheadUs, halfWidthPx, density)
        val nearP1TapX = x1 + 10f // 10dp from p1, 14dp from p2

        val separateHit = TimelineHitTester.hitTestRowAPins(
            tapX = nearP1TapX,
            tapY = tapY,
            overlayItems = listOf(p1, p2),
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx
        )
        assertEquals(TimelineSelection.OverlaySelected("p1"), separateHit)

        // Two genuinely stacked pins 5dp apart (<= 8dp):
        // 1st tap (none selected) must select ONLY the front-most pin (p3, highest zIndex)
        val p3 = OverlayItem(id = "p3", type = LayerType.STICKER, laneIndex = 0, startUs = 1_100_000L, endUs = 2_100_000L, zIndex = 3)
        val firstTapHit = TimelineHitTester.hitTestRowAPins(
            tapX = x1,
            tapY = tapY,
            overlayItems = listOf(p1, p3),
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx,
            selectedOverlayId = null
        )
        assertEquals(TimelineSelection.OverlaySelected("p3"), firstTapHit)

        // Tapping while an unrelated pin outside the cluster is selected must still select front-most pin first
        val unrelatedSelectedHit = TimelineHitTester.hitTestRowAPins(
            tapX = x1,
            tapY = tapY,
            overlayItems = listOf(p1, p3, p2),
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx,
            selectedOverlayId = "p2"
        )
        assertEquals(TimelineSelection.OverlaySelected("p3"), unrelatedSelectedHit)

        // 2nd tap on the already-selected front pin box must open OverlappingPinsClicked
        val secondTapHit = TimelineHitTester.hitTestRowAPins(
            tapX = x1,
            tapY = tapY,
            overlayItems = listOf(p1, p3),
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx,
            selectedOverlayId = "p3"
        )
        assertTrue(secondTapHit is TimelineSelection.OverlappingPinsClicked)
        assertEquals(listOf("p1", "p3"), (secondTapHit as TimelineSelection.OverlappingPinsClicked).itemIds)

        // Tapping again after selecting the underlying pin (p1) via the selection box must also reopen OverlappingPinsClicked
        val underlyingSelectedTapHit = TimelineHitTester.hitTestRowAPins(
            tapX = x1,
            tapY = tapY,
            overlayItems = listOf(p1, p3),
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx,
            selectedOverlayId = "p1"
        )
        assertTrue(underlyingSelectedTapHit is TimelineSelection.OverlappingPinsClicked)
        assertEquals(listOf("p1", "p3"), (underlyingSelectedTapHit as TimelineSelection.OverlappingPinsClicked).itemIds)

        // Equal zIndex tie-break must pick the later overlay item (matching TimelineCanvas visual front)
        val sameZ1 = OverlayItem(id = "sz1", type = LayerType.TEXT, laneIndex = 0, startUs = 1_000_000L, endUs = 2_000_000L, zIndex = 5)
        val sameZ2 = OverlayItem(id = "sz2", type = LayerType.FILTER, laneIndex = 0, startUs = 1_050_000L, endUs = 2_050_000L, zIndex = 5)
        val tieBreakFirstTap = TimelineHitTester.hitTestRowAPins(
            tapX = x1,
            tapY = tapY,
            overlayItems = listOf(sameZ1, sameZ2),
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx,
            selectedOverlayId = null
        )
        assertEquals(TimelineSelection.OverlaySelected("sz2"), tieBreakFirstTap)

        // Single non-overlapping pin tapped a 2nd time while selected must remain OverlaySelected (never open selection box)
        val singleSelectedSecondTap = TimelineHitTester.hitTestRowAPins(
            tapX = x1,
            tapY = tapY,
            overlayItems = listOf(p1),
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx,
            selectedOverlayId = "p1"
        )
        assertEquals(TimelineSelection.OverlaySelected("p1"), singleSelectedSecondTap)
    }

    @Test
    fun h8_collapsedTracksIgnoreOverlayTrimHandleHits() {
        val zoom = TimelineZoomState().apply { dpPerSecond = 50.0 }
        val density = 1f
        val halfWidthPx = 200f
        val pipItem = OverlayItem(id = "pip1", type = LayerType.VIDEO, laneIndex = 0, startUs = 0L, endUs = 3_000_000L, zIndex = 1)
        val leftX = zoom.timeUsToX(0L, 0L, halfWidthPx, density)
        val lane0CenterY = (TimelineHitTester.ROW_D_TOP_STATE_A_DP + TimelineHitTester.LOWER_ROW_HEIGHT_DP / 2f) * density

        // Collapsed focus (S0_NONE): must NOT hit invisible PIP trim handle
        val collapsedEdge = TimelineHitTester.hitTestOverlayTrimHandle(
            tapX = leftX - 4f,
            tapY = lane0CenterY,
            selectedOverlayId = pipItem.id,
            overlayItems = listOf(pipItem),
            playheadUs = 0L,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            focusMode = TimelineFocusState.S0_NONE
        )
        assertEquals(TimelineHitTester.OverlayTrimEdge.NONE, collapsedEdge)

        // Expanded PIP focus (S2_PIP_ITEM): MUST hit left trim handle
        val expandedEdge = TimelineHitTester.hitTestOverlayTrimHandle(
            tapX = leftX - 4f,
            tapY = lane0CenterY,
            selectedOverlayId = pipItem.id,
            overlayItems = listOf(pipItem),
            playheadUs = 0L,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoom,
            focusMode = TimelineFocusState.S2_PIP_ITEM(pipItem.id)
        )
        assertEquals(TimelineHitTester.OverlayTrimEdge.LEFT, expandedEdge)
    }

    @Test
    fun h11_filterAndEffectOriginalZeroPinOverridesClipFilter() {
        val clip = Clip(
            id = "c1",
            path = "/tmp/a.mp4",
            durationMs = 5000L,
            width = 1080,
            height = 1920,
            rotation = 0,
            renderParams = ClipRenderParams(
                filter = ClipFilterParams(
                    filterPresetId = 4,
                    filterIntensity = 0.8f,
                    effectPresetId = 2,
                    effectIntensity = 0.9f
                )
            )
        )
        val originalFilterPin = OverlayItem(
            id = "f_orig",
            type = LayerType.FILTER,
            laneIndex = 0,
            startUs = 1_000_000L,
            endUs = 3_000_000L,
            zIndex = 1,
            filterPresetId = 0,
            filterIntensity = 1.0f
        )
        val originalEffectPin = OverlayItem(
            id = "e_orig",
            type = LayerType.EFFECT,
            laneIndex = 0,
            startUs = 1_000_000L,
            endUs = 3_000_000L,
            zIndex = 2,
            effectPresetId = 0,
            effectIntensity = 1.0f
        )
        val plan = CompiledLayerPlan.compile(listOf(originalFilterPin, originalEffectPin))
        val activeSet = ActiveLayerSet()

        // Outside pin range: clip's own filter/effect applies
        val before = RenderStateStore.resolveFilterAndEffectState(clip, null, plan, 500_000L, activeSet)
        assertEquals(4, before.filterPresetId)
        assertEquals(2, before.effectPresetId)

        // Inside "Original (0)" pin range: explicitly overrides back to 0 (None)
        val inside = RenderStateStore.resolveFilterAndEffectState(clip, null, plan, 2_000_000L, activeSet)
        assertEquals(0, inside.filterPresetId)
        assertEquals(0f, inside.filterIntensity, 0.001f)
        assertEquals(0, inside.effectPresetId)
        assertEquals(0f, inside.effectIntensity, 0.001f)
    }

    @Test
    fun android11HardwareTierBudgetsScaleSafely() {
        val lowBudget = TierPolicy.budget(
            DeviceProfile(
                sdk = 30,
                totalRamMb = 2800,
                isLowRam = true,
                mediaPerfClass = 0,
                hwAvcEnc1080p60 = false,
                hwAvcDecInstances = 2
            )
        )
        assertEquals(Tier.LOW, lowBudget.tier)
        assertEquals(4, lowBudget.maxAudioOverlayDecoders)
        assertEquals(720, lowBudget.exportPipMaxDim)

        val midBudget = TierPolicy.budget(
            DeviceProfile(
                sdk = 31,
                totalRamMb = 4096,
                isLowRam = false,
                mediaPerfClass = 31,
                hwAvcEnc1080p60 = true,
                hwAvcDecInstances = 8
            )
        )
        assertEquals(Tier.MID, midBudget.tier)
        assertEquals(6, midBudget.maxAudioOverlayDecoders)
        assertEquals(1080, midBudget.exportPipMaxDim)

        val highBudget = TierPolicy.budget(
            DeviceProfile(
                sdk = 35,
                totalRamMb = 12288,
                isLowRam = false,
                mediaPerfClass = 34,
                hwAvcEnc1080p60 = true,
                hwAvcDecInstances = 16
            )
        )
        assertEquals(Tier.HIGH, highBudget.tier)
        assertEquals(8, highBudget.maxAudioOverlayDecoders)
        assertEquals(1080, highBudget.exportPipMaxDim)
    }
}
