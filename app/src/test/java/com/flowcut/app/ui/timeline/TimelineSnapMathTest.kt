package com.flowcut.app.ui.timeline

import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.Project
import com.flowcut.app.core.model.Transition
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineSnapMathTest {

    private fun sampleSnapshot(): TimelineSnapshot {
        val project = Project(
            clips = listOf(
                Clip(id = "c1", path = "/tmp/1.mp4", durationMs = 4_000L, width = 1080, height = 1920, rotation = 0),
                Clip(id = "c2", path = "/tmp/2.mp4", durationMs = 6_000L, width = 1080, height = 1920, rotation = 0)
            ),
            transitions = listOf(Transition())
        )
        return TimelineSnapshot(1L, project)
    }

    @Test
    fun collectSnapTargetsIncludesClipsPlayheadAndOtherOverlaysExcludingSelf() {
        val snap = sampleSnapshot()
        val overlays = listOf(
            OverlayItem(id = "pip1", type = LayerType.VIDEO, laneIndex = 0, zIndex = 0, startUs = 1_500_000L, endUs = 3_500_000L),
            OverlayItem(id = "txt1", type = LayerType.TEXT, laneIndex = 1, zIndex = 1, startUs = 5_000_000L, endUs = 7_000_000L),
            OverlayItem(id = "stk1", type = LayerType.STICKER, laneIndex = 2, zIndex = 2, startUs = 2_000_000L, endUs = 4_500_000L),
            OverlayItem(id = "aud1", type = LayerType.AUDIO, laneIndex = 3, zIndex = 3, startUs = 6_000_000L, endUs = 9_000_000L)
        )
        val targets = TimelineSnapMath.collectSnapTargets(
            snapshot = snap,
            overlayItems = overlays,
            playheadUs = 2_500_000L,
            excludeOverlayId = "pip1"
        )
        val set = targets.toSet()

        // Boundaries & clips
        assertTrue(0L in set)
        assertTrue(4_000_000L in set)
        assertTrue(10_000_000L in set)
        // Playhead
        assertTrue(2_500_000L in set)
        // Other overlays
        assertTrue(5_000_000L in set)
        assertTrue(7_000_000L in set)
        assertTrue(2_000_000L in set)
        assertTrue(4_500_000L in set)
        assertTrue(6_000_000L in set)
        assertTrue(9_000_000L in set)
        // Excluded self
        assertFalse(1_500_000L in set)
        assertFalse(3_500_000L in set)
    }

    @Test
    fun snapEdgeLocksLightlyWithinThresholdAndReleasesOutside() {
        val targets = longArrayOf(0L, 2_500_000L, 4_000_000L)
        val threshold = 100_000L

        val snapped = TimelineSnapMath.snapEdge(
            candidateUs = 2_560_000L,
            targets = targets,
            thresholdUs = threshold
        )
        assertTrue(snapped.snapped)
        assertEquals(2_500_000L, snapped.timeUs)
        assertEquals(2_500_000L, snapped.guideUs)

        val free = TimelineSnapMath.snapEdge(
            candidateUs = 2_700_000L,
            targets = targets,
            thresholdUs = threshold
        )
        assertFalse(free.snapped)
        assertEquals(2_700_000L, free.timeUs)
        assertEquals(Long.MIN_VALUE, free.guideUs)
    }

    @Test
    fun snapSpanAlignsBothStartAndEndEdgesSmoothly() {
        val targets = longArrayOf(0L, 4_000_000L, 8_000_000L)
        val threshold = 100_000L
        val dur = 2_000_000L

        // Start edge near 4s -> snaps start to 4s
        val startSnap = TimelineSnapMath.snapSpan(
            candidateStartUs = 4_070_000L,
            durationUs = dur,
            minStartUs = 0L,
            maxStartUs = 8_000_000L,
            targets = targets,
            thresholdUs = threshold
        )
        assertTrue(startSnap.snapped)
        assertEquals(4_000_000L, startSnap.startUs)
        assertEquals(6_000_000L, startSnap.endUs)
        assertEquals(4_000_000L, startSnap.guideUs)

        // End edge near 8s (start ~5.95s, end ~7.95s) -> snaps end to 8s
        val endSnap = TimelineSnapMath.snapSpan(
            candidateStartUs = 5_950_000L,
            durationUs = dur,
            minStartUs = 0L,
            maxStartUs = 8_000_000L,
            targets = targets,
            thresholdUs = threshold
        )
        assertTrue(endSnap.snapped)
        assertEquals(6_000_000L, endSnap.startUs)
        assertEquals(8_000_000L, endSnap.endUs)
        assertEquals(8_000_000L, endSnap.guideUs)
    }

    @Test
    fun computeThresholdUsBoundsMagneticWindowCleanlyAcrossZoomLevels() {
        val zoomedOut = TimelineSnapMath.computeThresholdUs(pxPerUs = 0.00001, density = 3f)
        val zoomedIn = TimelineSnapMath.computeThresholdUs(pxPerUs = 0.01, density = 3f)
        assertEquals(TimelineSnapMath.MAX_SNAP_THRESHOLD_US, zoomedOut)
        assertEquals(TimelineSnapMath.MIN_SNAP_THRESHOLD_US, zoomedIn)
    }

    @Test
    fun snapEdgeWithHysteresisPreventsBoundaryJitterAndDetachesSmoothly() {
        val targets = longArrayOf(0L, 4_000_000L, 8_000_000L)
        val enterThreshold = 100_000L // exit threshold = 145_000L

        // Enter within 100ms -> locks to 4s
        val entered = TimelineSnapMath.snapEdgeWithHysteresis(
            candidateUs = 4_090_000L,
            targets = targets,
            enterThresholdUs = enterThreshold,
            previousGuideUs = Long.MIN_VALUE
        )
        assertTrue(entered.snapped)
        assertEquals(4_000_000L, entered.timeUs)

        // Finger trembles slightly past enter radius (115ms) while locked -> holds without flicker
        val held = TimelineSnapMath.snapEdgeWithHysteresis(
            candidateUs = 4_115_000L,
            targets = targets,
            enterThresholdUs = enterThreshold,
            previousGuideUs = entered.guideUs
        )
        assertTrue(held.snapped)
        assertEquals(4_000_000L, held.timeUs)

        // Finger drags beyond exit radius (160ms) -> breaks free smoothly
        val released = TimelineSnapMath.snapEdgeWithHysteresis(
            candidateUs = 4_160_000L,
            targets = targets,
            enterThresholdUs = enterThreshold,
            previousGuideUs = held.guideUs
        )
        assertFalse(released.snapped)
        assertEquals(4_160_000L, released.timeUs)
        assertEquals(Long.MIN_VALUE, released.guideUs)
    }

    @Test
    fun snapSpanWithHysteresisAlignsEitherEdgeAndBreaksAwayCleanly() {
        val targets = longArrayOf(0L, 3_000_000L, 7_000_000L)
        val enterThreshold = 100_000L
        val dur = 2_000_000L

        // End edge near 7s (start ~4.93s -> end ~6.93s) locks to 7s
        val entered = TimelineSnapMath.snapSpanWithHysteresis(
            candidateStartUs = 4_930_000L,
            durationUs = dur,
            minStartUs = 0L,
            maxStartUs = 8_000_000L,
            targets = targets,
            enterThresholdUs = enterThreshold,
            previousGuideUs = Long.MIN_VALUE
        )
        assertTrue(entered.snapped)
        assertEquals(5_000_000L, entered.startUs)
        assertEquals(7_000_000L, entered.endUs)
        assertEquals(7_000_000L, entered.guideUs)

        // Small pull inside exit hysteresis (4.87s -> -130ms) remains smoothly aligned
        val held = TimelineSnapMath.snapSpanWithHysteresis(
            candidateStartUs = 4_870_000L,
            durationUs = dur,
            minStartUs = 0L,
            maxStartUs = 8_000_000L,
            targets = targets,
            enterThresholdUs = enterThreshold,
            previousGuideUs = entered.guideUs
        )
        assertTrue(held.snapped)
        assertEquals(5_000_000L, held.startUs)

        // Continuing past exit radius (4.82s -> -180ms) releases cleanly
        val released = TimelineSnapMath.snapSpanWithHysteresis(
            candidateStartUs = 4_820_000L,
            durationUs = dur,
            minStartUs = 0L,
            maxStartUs = 8_000_000L,
            targets = targets,
            enterThresholdUs = enterThreshold,
            previousGuideUs = held.guideUs
        )
        assertFalse(released.snapped)
        assertEquals(4_820_000L, released.startUs)
        assertEquals(Long.MIN_VALUE, released.guideUs)
    }
}
