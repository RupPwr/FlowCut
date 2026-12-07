package com.flowcut.app.ui.timeline

import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.Project
import com.flowcut.app.core.model.Transition
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineHitTesterJunctionCollisionTest {

    private fun makeSnapshot(durationsMs: List<Long>): TimelineSnapshot {
        val clips = durationsMs.mapIndexed { idx, durMs ->
            Clip(
                id = "clip_$idx",
                path = "/tmp/clip_$idx.mp4",
                durationMs = durMs,
                width = 1920,
                height = 1080,
                rotation = 0
            )
        }
        val transitions = if (clips.size > 1) List(clips.size - 1) { Transition() } else emptyList()
        return TimelineSnapshot(version = 1L, project = Project(clips = clips, transitions = transitions))
    }

    @Test
    fun detectsCollisionWithSelectedClipLeftAndRightTrimHandles() {
        val handleW = 15f
        val halfBox = 10f
        val clearance = 4f
        val selLeft = 200f
        val selRight = 210f // Very narrow selected clip (10px wide)

        // Exclusion zone is (200 - 15 - 10 - 4, 210 + 15 + 10 + 4) = (171, 239)
        assertTrue(TimelineHitTester.collidesWithSelectedClipHandles(172f, selLeft, selRight, handleW, halfBox, clearance))
        assertTrue(TimelineHitTester.collidesWithSelectedClipHandles(185f, selLeft, selRight, handleW, halfBox, clearance))
        assertTrue(TimelineHitTester.collidesWithSelectedClipHandles(205f, selLeft, selRight, handleW, halfBox, clearance))
        assertTrue(TimelineHitTester.collidesWithSelectedClipHandles(225f, selLeft, selRight, handleW, halfBox, clearance))
        assertTrue(TimelineHitTester.collidesWithSelectedClipHandles(238f, selLeft, selRight, handleW, halfBox, clearance))

        // Outside exclusion zone with full clearance -> safe
        assertFalse(TimelineHitTester.collidesWithSelectedClipHandles(170f, selLeft, selRight, handleW, halfBox, clearance))
        assertFalse(TimelineHitTester.collidesWithSelectedClipHandles(240f, selLeft, selRight, handleW, halfBox, clearance))
    }

    @Test
    fun hidesTransitionButtonsNearSelectedClipHandlesWhenClipsAreSmall() {
        // 5 clips: [0: 5s][1: 0.4s][2: 0.3s (SELECTED)][3: 0.4s][4: 5s]
        // At 20 dp/s (density=1f), clip 1 is 8px wide and clip 3 is 8px wide.
        // Junctions 1 & 2 are directly on selected clip 2; junctions 0 & 3 are only 8px outside
        // clip 2's edges, so they collide with clip 2's 15dp external trim handles + clearance!
        val snapshot = makeSnapshot(listOf(5000L, 400L, 300L, 400L, 5000L))
        val zoom = TimelineZoomState(initialDpPerSecond = 20.0)
        val playheadUs = 5_550_000L
        val halfWidthPx = 400f
        val density = 1f

        for (j in 0..3) {
            assertFalse(
                "Junction $j should be hidden because it touches or collides with selected clip 2's trim handles",
                TimelineHitTester.isJunctionButtonVisible(
                    targetJunction = j,
                    snapshot = snapshot,
                    activeClipIndex = 2,
                    selectedJunctionIndex = -1,
                    playheadUs = playheadUs,
                    halfWidthPx = halfWidthPx,
                    density = density,
                    zoomState = zoom
                )
            )
        }

        // When zoomed in far enough (120 dp/s -> 0.4s = 48dp > 15dp handle + 10dp halfBox + 4dp clearance = 29dp),
        // outer junctions 0 and 3 clear the handles and become visible again, while direct junctions 1 & 2 remain hidden.
        val zoomedIn = TimelineZoomState(initialDpPerSecond = 120.0)
        assertTrue(
            TimelineHitTester.isJunctionButtonVisible(0, snapshot, 2, -1, playheadUs, halfWidthPx, density, zoomedIn)
        )
        assertFalse(
            TimelineHitTester.isJunctionButtonVisible(1, snapshot, 2, -1, playheadUs, halfWidthPx, density, zoomedIn)
        )
        assertFalse(
            TimelineHitTester.isJunctionButtonVisible(2, snapshot, 2, -1, playheadUs, halfWidthPx, density, zoomedIn)
        )
        assertTrue(
            TimelineHitTester.isJunctionButtonVisible(3, snapshot, 2, -1, playheadUs, halfWidthPx, density, zoomedIn)
        )
    }

    @Test
    fun preventsAdjacentTransitionButtonsFromOverlappingEachOtherOnNarrowClips() {
        // 4 clips where middle clips are 1.5s each (all transition-eligible >= 1.4s).
        // At 10 dp/s (density=1f), each 1.5s clip is 15dp wide (< 20dp button + 4dp gap = 24dp min spacing).
        val snapshot = makeSnapshot(listOf(4000L, 1500L, 1500L, 4000L))
        val tightZoom = TimelineZoomState(initialDpPerSecond = 10.0)
        val playheadUs = 5_500_000L
        val halfWidthPx = 400f
        val density = 1f

        val j0Visible = TimelineHitTester.isJunctionButtonVisible(0, snapshot, -1, -1, playheadUs, halfWidthPx, density, tightZoom)
        val j1Visible = TimelineHitTester.isJunctionButtonVisible(1, snapshot, -1, -1, playheadUs, halfWidthPx, density, tightZoom)
        val j2Visible = TimelineHitTester.isJunctionButtonVisible(2, snapshot, -1, -1, playheadUs, halfWidthPx, density, tightZoom)

        // Junction 0 is shown; junction 1 is only 15dp away -> suppressed; junction 2 is 30dp away (>= 24dp) -> shown!
        assertTrue(j0Visible)
        assertFalse("Junction 1 must be suppressed to avoid colliding with junction 0", j1Visible)
        assertTrue("Junction 2 is 30dp from junction 0 and should remain visible", j2Visible)

        // When zoomed in to 30 dp/s (each 1.5s clip = 45dp >= 24dp), all 3 buttons are cleanly visible
        val roomyZoom = TimelineZoomState(initialDpPerSecond = 30.0)
        assertTrue(TimelineHitTester.isJunctionButtonVisible(0, snapshot, -1, -1, playheadUs, halfWidthPx, density, roomyZoom))
        assertTrue(TimelineHitTester.isJunctionButtonVisible(1, snapshot, -1, -1, playheadUs, halfWidthPx, density, roomyZoom))
        assertTrue(TimelineHitTester.isJunctionButtonVisible(2, snapshot, -1, -1, playheadUs, halfWidthPx, density, roomyZoom))
    }

    @Test
    fun hitTestDoesNotTriggerSuppressedTransitionNearSelectedClipHandle() {
        // All clips >= 1.5s so every junction is transition-eligible, zoomed out so clip 1 & clip 2 are narrow.
        // At 10 dp/s (density=1f), clip 1 (1.5s) is 15px wide; selecting clip 2 puts junction 0 at 15px left
        // of clip 2's left edge — directly on top of clip 2's 15dp left trim handle!
        val snapshot = makeSnapshot(listOf(4000L, 1500L, 1500L, 4000L))
        val zoom = TimelineZoomState(initialDpPerSecond = 10.0)
        val playheadUs = 5_500_000L
        val halfWidthPx = 400f
        val density = 1f
        val rowCCenterY = ((TimelineHitTester.ROW_C_TOP_STATE_A_DP + TimelineHitTester.ROW_C_BOTTOM_STATE_A_DP) / 2f) * density

        val j0CenterX = zoom.timeUsToX(4_000_000L, playheadUs, halfWidthPx, density)

        val resultWhenClip2Selected = TimelineHitTester.hitTest(
            tapX = j0CenterX,
            tapY = rowCCenterY,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            snapshot = snapshot,
            zoomState = zoom,
            selectedClipIndex = 2,
            selection = TimelineSelection.ClipSelected(2)
        )
        assertNotEquals(
            "Suppressed junction 0 colliding with clip 2's left handle must not steal taps",
            TimelineSelection.TransitionClicked(0),
            resultWhenClip2Selected
        )

        // When no clip is selected, junction 0 IS visible and tapping it selects TransitionClicked(0)
        val resultWhenNoneSelected = TimelineHitTester.hitTest(
            tapX = j0CenterX,
            tapY = rowCCenterY,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            snapshot = snapshot,
            zoomState = zoom,
            selectedClipIndex = -1,
            selection = TimelineSelection.None
        )
        assertEquals(TimelineSelection.TransitionClicked(0), resultWhenNoneSelected)
    }

    @Test
    fun pipTrimHandleUsesExpandedInvisibleTouchTargetWithoutCollidingRowCOrCenter() {
        val pipId = "pip_1"
        val pipItem = OverlayItem(
            id = pipId,
            type = LayerType.VIDEO,
            startUs = 2_000_000L,
            endUs = 6_000_000L,
            laneIndex = 0,
            zIndex = 1
        )
        val zoom = TimelineZoomState(initialDpPerSecond = 20.0) // 4s = 80px wide at density 1f
        val playheadUs = 4_000_000L
        val halfWidthPx = 400f
        val density = 1f
        val focus = TimelineFocusState.S2_PIP_ITEM(pipId)

        val leftX = zoom.timeUsToX(pipItem.startUs, playheadUs, halfWidthPx, density)
        val rightX = zoom.timeUsToX(pipItem.endUs, playheadUs, halfWidthPx, density)
        val lane0Top = TimelineHitTester.rowDTopDp(false)
        val lane0CenterY = lane0Top + TimelineHitTester.LOWER_ROW_HEIGHT_DP / 2f

        // Outer extended touch area: 10dp handle + 16dp extra slop -> hits cleanly!
        assertEquals(
            TimelineHitTester.OverlayTrimEdge.LEFT,
            TimelineHitTester.hitTestOverlayTrimHandle(
                tapX = leftX - 24f,
                tapY = lane0CenterY,
                selectedOverlayId = pipId,
                overlayItems = listOf(pipItem),
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoom,
                focusMode = focus
            )
        )
        assertEquals(
            TimelineHitTester.OverlayTrimEdge.RIGHT,
            TimelineHitTester.hitTestOverlayTrimHandle(
                tapX = rightX + 24f,
                tapY = lane0CenterY,
                selectedOverlayId = pipId,
                overlayItems = listOf(pipItem),
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoom,
                focusMode = focus
            )
        )

        // Slight inner edge offset (10dp inside) also hits handle cleanly
        assertEquals(
            TimelineHitTester.OverlayTrimEdge.LEFT,
            TimelineHitTester.hitTestOverlayTrimHandle(
                tapX = leftX + 10f,
                tapY = lane0CenterY,
                selectedOverlayId = pipId,
                overlayItems = listOf(pipItem),
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoom,
                focusMode = focus
            )
        )

        // Middle of bar stays free for tap / long-press drag
        assertEquals(
            TimelineHitTester.OverlayTrimEdge.NONE,
            TimelineHitTester.hitTestOverlayTrimHandle(
                tapX = (leftX + rightX) / 2f,
                tapY = lane0CenterY,
                selectedOverlayId = pipId,
                overlayItems = listOf(pipItem),
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoom,
                focusMode = focus
            )
        )

        // Slightly below lane 0 still catches handle; inside Row C Main Track above does NOT collide!
        assertEquals(
            TimelineHitTester.OverlayTrimEdge.LEFT,
            TimelineHitTester.hitTestOverlayTrimHandle(
                tapX = leftX - 12f,
                tapY = lane0Top + TimelineHitTester.LOWER_ROW_HEIGHT_DP + 6f,
                selectedOverlayId = pipId,
                overlayItems = listOf(pipItem),
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoom,
                focusMode = focus
            )
        )
        assertEquals(
            TimelineHitTester.OverlayTrimEdge.NONE,
            TimelineHitTester.hitTestOverlayTrimHandle(
                tapX = leftX - 12f,
                tapY = TimelineHitTester.ROW_C_BOTTOM_STATE_A_DP - 1f,
                selectedOverlayId = pipId,
                overlayItems = listOf(pipItem),
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoom,
                focusMode = focus
            )
        )
    }
}
