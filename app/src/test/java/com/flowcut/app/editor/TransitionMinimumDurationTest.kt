package com.flowcut.app.editor

import com.flowcut.app.core.edit.ValidationResult
import com.flowcut.app.core.edit.Validator
import com.flowcut.app.core.model.TransitionConstraints
import com.flowcut.app.core.timeline.MainIndex
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.model.Clip
import com.flowcut.app.model.ProgramTimeline
import com.flowcut.app.model.Project
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import com.flowcut.app.ui.timeline.TimelineFocusState
import com.flowcut.app.ui.timeline.TimelineHitTester
import com.flowcut.app.ui.timeline.TimelineSelection
import com.flowcut.app.ui.timeline.TimelineZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionMinimumDurationTest {

    private fun clip(id: String, durationMs: Long): Clip = Clip(
        id = id,
        path = "/tmp/$id.mp4",
        durationMs = durationMs,
        width = 1080,
        height = 1920,
        rotation = 0,
        frameRate = 30
    )

    private fun coreClip(id: String, durationMs: Long): com.flowcut.app.core.model.Clip =
        com.flowcut.app.core.model.Clip(
            id = id,
            path = "/tmp/$id.mp4",
            durationMs = durationMs,
            width = 1080,
            height = 1920,
            rotation = 0,
            frameRate = 30
        )

    @Test
    fun eligibilityRequiresBothAdjacentClipsAtLeast1400Ms() {
        assertEquals(1400L, TransitionConstraints.MIN_CLIP_DURATION_MS)

        // Exact boundary: 1.40s and 1.40s -> enabled
        assertTrue(TransitionConstraints.isEligible(1400L, 1400L))
        assertTrue(TransitionConstraints.isEligible(3000L, 1400L))
        assertTrue(TransitionConstraints.isEligible(1400L, 5000L))

        // Left clip below 1.40s -> disabled
        assertFalse(TransitionConstraints.isEligible(1399L, 5000L))
        assertFalse(TransitionConstraints.isEligible(1399L, 1400L))

        // Right clip below 1.40s -> disabled
        assertFalse(TransitionConstraints.isEligible(5000L, 1399L))
        assertFalse(TransitionConstraints.isEligible(1400L, 1399L))

        // Both clips below 1.40s -> disabled
        assertFalse(TransitionConstraints.isEligible(1000L, 900L))

        // Junction index checks across a 4-clip timeline: [2000, 1200, 1400, 1500]
        val clips = listOf(
            clip("c0", 2000L),
            clip("c1", 1200L),
            clip("c2", 1400L),
            clip("c3", 1500L)
        )
        assertFalse(isJunctionTransitionEligible(clips, -1))
        assertFalse(isJunctionTransitionEligible(clips, 0)) // 2000 & 1200 -> disabled
        assertFalse(isJunctionTransitionEligible(clips, 1)) // 1200 & 1400 -> disabled
        assertTrue(isJunctionTransitionEligible(clips, 2))  // 1400 & 1500 -> enabled
        assertFalse(isJunctionTransitionEligible(clips, 3)) // out of bounds
    }

    @Test
    fun dynamicDurationChangesClearInvalidTransitionsAndReEnableWhenExtended() {
        // Initial timeline: 3 eligible clips with transitions on both junctions
        val initialClips = listOf(
            clip("c0", 2500L),
            clip("c1", 2000L),
            clip("c2", 2500L)
        )
        val transitions = mutableListOf(
            Transition(TransitionType.FADE, 600L),
            Transition(TransitionType.SLIDE, 700L)
        )
        val modes = mutableMapOf(0 to 1, 1 to 4)

        assertFalse(sanitizeTransitionsForClipDurations(initialClips, transitions, modes))
        assertEquals(TransitionType.FADE, transitions[0].type)
        assertEquals(TransitionType.SLIDE, transitions[1].type)

        // User trims middle clip c1 down to 1350ms (< 1.40s) -> BOTH adjacent transitions must clear immediately
        val trimmedClips = listOf(
            clip("c0", 2500L),
            clip("c1", 1350L),
            clip("c2", 2500L)
        )
        val changedOnTrim = sanitizeTransitionsForClipDurations(trimmedClips, transitions, modes)
        assertTrue(changedOnTrim)
        assertEquals(TransitionType.NONE, transitions[0].type)
        assertEquals(0L, transitions[0].durationMs)
        assertEquals(TransitionType.NONE, transitions[1].type)
        assertEquals(0L, transitions[1].durationMs)
        assertTrue(modes.isEmpty())
        assertFalse(isJunctionTransitionEligible(trimmedClips, 0))
        assertFalse(isJunctionTransitionEligible(trimmedClips, 1))

        // User extends/slows middle clip c1 back to 1400ms -> both junctions become eligible again
        val extendedClips = listOf(
            clip("c0", 2500L),
            clip("c1", 1400L),
            clip("c2", 2500L)
        )
        assertTrue(isJunctionTransitionEligible(extendedClips, 0))
        assertTrue(isJunctionTransitionEligible(extendedClips, 1))
    }

    @Test
    fun coreMainIndexProgramTimelineAndValidatorRejectInvalidTransitionsUnder1400Ms() {
        // Project with one short clip (1200ms) and one long clip (3000ms) carrying a stale transition
        val legacyProject = Project(
            clips = listOf(clip("a", 1200L), clip("b", 3000L)),
            transitions = listOf(Transition(TransitionType.ZOOM, 500L))
        )

        // ProgramTimeline must suppress overlap, return 0 maxDuration, and report ineligible
        val programTimeline = ProgramTimeline(legacyProject)
        assertFalse(programTimeline.isTransitionEligible(0))
        assertEquals(0L, programTimeline.d[0])
        assertEquals(0L, programTimeline.maxDuration(0))
        assertEquals(4200L, programTimeline.total)
        assertEquals(TransitionType.NONE, programTimeline.getJunctionLayout(0).type)
        assertEquals(0L, programTimeline.getJunctionLayout(0).durationMs)

        // toCoreProject must sanitize the ineligible transition to NONE
        val coreProjectFromEditor = toCoreProject(legacyProject, emptyMap())
        assertEquals(com.flowcut.app.core.model.TransitionType.NONE, coreProjectFromEditor.transitions[0].type)
        assertEquals(0L, coreProjectFromEditor.transitions[0].durationMs)

        // Even if a raw core Project is manually constructed with an invalid transition:
        val rawInvalidCoreProject = com.flowcut.app.core.model.Project(
            clips = listOf(coreClip("a", 1200L), coreClip("b", 3000L)),
            transitions = listOf(
                com.flowcut.app.core.model.Transition(
                    com.flowcut.app.core.model.TransitionType.FADE,
                    durationMs = 400L
                )
            )
        )
        // MainIndex must suppress it cleanly so preview/export never render it
        val mainIndex = MainIndex(rawInvalidCoreProject)
        assertFalse(mainIndex.isTransitionEligible(0))
        assertEquals(com.flowcut.app.core.model.TransitionType.NONE, mainIndex.types[0])
        assertEquals(0L, mainIndex.dMs[0])
        assertEquals(4200L, mainIndex.totalMs)

        // Validator must report Invalid for an active transition on < 1400ms clip
        assertTrue(Validator.validate(rawInvalidCoreProject) is ValidationResult.Invalid)

        // Validator must report Valid for NONE transition on < 1400ms clip
        val validShortProject = rawInvalidCoreProject.copy(
            transitions = listOf(
                com.flowcut.app.core.model.Transition(
                    com.flowcut.app.core.model.TransitionType.NONE,
                    durationMs = 0L
                )
            )
        )
        assertEquals(ValidationResult.Valid, Validator.validate(validShortProject))

        // Validator must report Valid for active transition when both clips >= 1400ms
        val validEligibleProject = com.flowcut.app.core.model.Project(
            clips = listOf(coreClip("a", 1400L), coreClip("b", 1400L)),
            transitions = listOf(
                com.flowcut.app.core.model.Transition(
                    com.flowcut.app.core.model.TransitionType.FADE,
                    durationMs = 500L
                )
            )
        )
        assertEquals(ValidationResult.Valid, Validator.validate(validEligibleProject))
    }

    @Test
    fun timelineHitTesterBlocksDisabledJunctionAndAllowsEnabledJunction() {
        val density = 2f
        val halfWidthPx = 500f
        val zoomState = TimelineZoomState(initialDpPerSecond = 100.0)
        val tapY = ((TimelineHitTester.ROW_C_TOP_STATE_A_DP + TimelineHitTester.ROW_C_BOTTOM_STATE_A_DP) / 2f) * density

        // Case 1: Left clip 1399ms (< 1.40s), right clip 3000ms -> junction 0 MUST be disabled
        val disabledSnapshot = TimelineSnapshot(
            version = 1L,
            project = com.flowcut.app.core.model.Project(
                clips = listOf(coreClip("a", 1399L), coreClip("b", 3000L)),
                transitions = listOf(com.flowcut.app.core.model.Transition())
            )
        )
        val disabledCenterMs = (disabledSnapshot.main.startMs[1] + disabledSnapshot.main.endMs[0]) / 2L
        val disabledTapX = zoomState.timeUsToX(disabledCenterMs * 1000L, 0L, halfWidthPx, density)
        val disabledHit = TimelineHitTester.hitTest(
            tapX = disabledTapX,
            tapY = tapY,
            playheadUs = 0L,
            halfWidthPx = halfWidthPx,
            density = density,
            snapshot = disabledSnapshot,
            zoomState = zoomState,
            selectedClipIndex = -1,
            selectedOverlayId = null,
            overlayItems = emptyList(),
            focusMode = TimelineFocusState.S0_NONE
        )
        assertNotEquals(TimelineSelection.TransitionClicked(0), disabledHit)
        assertNotEquals(TimelineSelection.JunctionSelected(0), disabledHit)

        // Case 2: Both clips 1400ms (>= 1.40s) -> junction 0 MUST be enabled and hit-testable
        val enabledSnapshot = TimelineSnapshot(
            version = 2L,
            project = com.flowcut.app.core.model.Project(
                clips = listOf(coreClip("a", 1400L), coreClip("b", 1400L)),
                transitions = listOf(com.flowcut.app.core.model.Transition())
            )
        )
        val enabledCenterMs = (enabledSnapshot.main.startMs[1] + enabledSnapshot.main.endMs[0]) / 2L
        val enabledTapX = zoomState.timeUsToX(enabledCenterMs * 1000L, 0L, halfWidthPx, density)
        val enabledHit = TimelineHitTester.hitTest(
            tapX = enabledTapX,
            tapY = tapY,
            playheadUs = 0L,
            halfWidthPx = halfWidthPx,
            density = density,
            snapshot = enabledSnapshot,
            zoomState = zoomState,
            selectedClipIndex = -1,
            selectedOverlayId = null,
            overlayItems = emptyList(),
            focusMode = TimelineFocusState.S0_NONE
        )
        assertEquals(TimelineSelection.TransitionClicked(0), enabledHit)
    }
}
