package com.flowcut.app.engine

import com.flowcut.app.core.model.Clip as CoreClip
import com.flowcut.app.core.model.Project as CoreProject
import com.flowcut.app.core.model.Transition as CoreTransition
import com.flowcut.app.core.model.TransitionConstraints
import com.flowcut.app.core.model.TransitionType as CoreTransitionType
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.MainIndex
import com.flowcut.app.editor.clampAdjacentTransitionDurations
import com.flowcut.app.editor.sanitizeTransitionsForClipDurations
import com.flowcut.app.editor.toCoreProject
import com.flowcut.app.model.Clip
import com.flowcut.app.model.ProgramTimeline
import com.flowcut.app.model.Project
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionSystemAuditTest {

    private fun clip(id: String, durationMs: Long, path: String = "/tmp/$id.mp4"): Clip = Clip(
        id = id,
        path = path,
        durationMs = durationMs,
        width = 1080,
        height = 1920,
        rotation = 0,
        frameRate = 60
    )

    private fun coreClip(id: String, durationMs: Long, path: String = "/tmp/$id.mp4"): CoreClip = CoreClip(
        id = id,
        path = path,
        durationMs = durationMs,
        width = 1080,
        height = 1920,
        rotation = 0,
        frameRate = 60
    )

    @Test
    fun transitionConstraintsEnforceHalfMinDurationAndGlobalCap() {
        // Ineligible clips (< 1400ms) -> maxDurationMs = 0, clampDurationMs = 0
        assertEquals(0L, TransitionConstraints.maxDurationMs(1399L, 5000L))
        assertEquals(0L, TransitionConstraints.maxDurationMs(5000L, 1399L))
        assertEquals(0L, TransitionConstraints.clampDurationMs(500L, 1200L, 5000L))

        // Exact eligibility boundary: 1400ms & 1400ms -> 700ms max
        assertEquals(700L, TransitionConstraints.maxDurationMs(1400L, 1400L))
        assertEquals(700L, TransitionConstraints.clampDurationMs(1200L, 1400L, 1400L))
        assertEquals(100L, TransitionConstraints.clampDurationMs(10L, 1400L, 1400L))

        // Asymmetric eligible clips: min(2000, 8000) / 2 = 1000ms
        assertEquals(1000L, TransitionConstraints.maxDurationMs(2000L, 8000L))
        assertEquals(1000L, TransitionConstraints.clampDurationMs(2500L, 2000L, 8000L))

        // Global 3000ms cap for long clips
        assertEquals(3000L, TransitionConstraints.maxDurationMs(10_000L, 12_000L))
        assertEquals(3000L, TransitionConstraints.clampDurationMs(4500L, 10_000L, 12_000L))
    }

    @Test
    fun mainIndexPreventsThreeWayOverlapAndKeepsMonotonic60FpsProgress() {
        // 3 consecutive clips where middle clip is 1600ms; both junctions request 1400ms (which would overlap 3-way!)
        val project = CoreProject(
            clips = listOf(
                coreClip("c0", 3000L),
                coreClip("c1", 1600L),
                coreClip("c2", 3000L)
            ),
            transitions = listOf(
                CoreTransition(CoreTransitionType.SLIDE, 1400L),
                CoreTransition(CoreTransitionType.ZOOM, 1400L)
            )
        )
        val index = MainIndex(project)

        // Both junctions must be clamped to 1600 / 2 = 800ms so d[0] + d[1] == 1600 <= dur[1]
        assertEquals(800L, index.dMs[0])
        assertEquals(800L, index.dMs[1])
        assertEquals(0L, index.startMs[0])
        assertEquals(3000L, index.endMs[0])
        assertEquals(2200L, index.startMs[1])
        assertEquals(3800L, index.endMs[1])
        assertEquals(3000L, index.startMs[2]) // Never overlaps clip 0 (endMs[0] == 3000L)!
        assertEquals(6000L, index.totalMs)

        // Sweep 60fps across junction 0 [2200ms .. 3000ms) and verify monotonic linearP in [0, 1]
        val active = ActiveSet(laneCount = 0)
        var prevP = -1f
        val frameStepUs = 16_667L
        var tUs = 2_200_000L
        while (tUs < 3_000_000L) {
            index.resolve(tUs, active)
            assertEquals(0, active.aIndex)
            assertEquals(1, active.bIndex)
            assertEquals(CoreTransitionType.SLIDE, active.type)
            assertTrue("Expected monotonic linearP at tUs=$tUs", active.linearP >= prevP)
            assertTrue(active.linearP in 0f..1f)
            assertEquals(tUs - 0L, active.aLocalUs)
            assertEquals(tUs - 2_200_000L, active.bLocalUs)
            prevP = active.linearP
            tUs += frameStepUs
        }

        // At exactly 3000ms, transition 1 (clips 1 -> 2) begins cleanly with no 3-way overlap
        index.resolve(3_000_000L, active)
        assertEquals(1, active.aIndex)
        assertEquals(2, active.bIndex)
        assertEquals(CoreTransitionType.ZOOM, active.type)
        assertEquals(0f, active.linearP, 0.0001f)
    }

    @Test
    fun editorTimelineMathAndProgramTimelineMatchMainIndexExactly() {
        val clips = listOf(
            clip("c0", 3000L),
            clip("c1", 2000L),
            clip("c2", 4000L)
        )
        val rawTransitions = mutableListOf(
            Transition(TransitionType.FADE, 1800L),  // exceeds max 1000ms
            Transition(TransitionType.SLIDE, 1900L)  // exceeds max 1000ms
        )
        val project = Project(clips = clips, transitions = rawTransitions.toList())

        val programTimeline = ProgramTimeline(project)
        val coreProject = toCoreProject(project, emptyMap())
        val mainIndex = MainIndex(coreProject)

        // ProgramTimeline, toCoreProject, and MainIndex must agree 1:1 on durations and totalMs
        assertEquals(1000L, programTimeline.d[0])
        assertEquals(1000L, programTimeline.d[1])
        assertEquals(programTimeline.d[0], coreProject.transitions[0].durationMs)
        assertEquals(programTimeline.d[1], coreProject.transitions[1].durationMs)
        assertEquals(programTimeline.d[0], mainIndex.dMs[0])
        assertEquals(programTimeline.d[1], mainIndex.dMs[1])
        assertEquals(programTimeline.total, mainIndex.totalMs)

        // sanitizeTransitionsForClipDurations and clampAdjacentTransitionDurations must agree too
        val sanitized = rawTransitions.toMutableList()
        assertTrue(sanitizeTransitionsForClipDurations(clips, sanitized))
        assertEquals(1000L, sanitized[0].durationMs)
        assertEquals(1000L, sanitized[1].durationMs)

        val clamped = rawTransitions.toMutableList()
        clampAdjacentTransitionDurations(clips, clamped)
        assertEquals(1000L, clamped[0].durationMs)
        assertEquals(1000L, clamped[1].durationMs)
    }

    @Test
    fun standbyPrewarmPolicyHandlesSameFileSplitsPausedAndScrubbing() {
        val samePath = "/storage/emulated/0/Movies/split_source.mp4"
        val otherPath = "/storage/emulated/0/Movies/second_clip.mp4"

        // 1. Same-file continuous split WITHOUT transition -> skip standby decoder (reuse active decoder)
        assertFalse(
            TransitionSyncPolicy.shouldPrewarmStandbyClip(
                nextClipPath = samePath,
                currentClipPath = samePath,
                nextClipInUs = 5_000_000L,
                currentClipOutUs = 5_000_000L,
                hasActiveTransition = false,
                isPlaying = true,
                isPaused = false,
                isScrubbing = false,
                timeUntilTransitionUs = 1_500_000L
            )
        )

        // 2. Same-file continuous split WITH active transition -> MUST prewarm standby decoder!
        assertTrue(
            TransitionSyncPolicy.shouldPrewarmStandbyClip(
                nextClipPath = samePath,
                currentClipPath = samePath,
                nextClipInUs = 5_000_000L,
                currentClipOutUs = 5_000_000L,
                hasActiveTransition = true,
                isPlaying = true,
                isPaused = false,
                isScrubbing = false,
                timeUntilTransitionUs = 1_500_000L
            )
        )

        // 3. Paused right before an active transition (e.g. TransitionSheet auto-preview settle) -> MUST prewarm!
        assertTrue(
            TransitionSyncPolicy.shouldPrewarmStandbyClip(
                nextClipPath = otherPath,
                currentClipPath = samePath,
                nextClipInUs = 0L,
                currentClipOutUs = 5_000_000L,
                hasActiveTransition = true,
                isPlaying = false,
                isPaused = true,
                isScrubbing = false,
                timeUntilTransitionUs = 800_000L
            )
        )

        // 4. Paused before a hard cut (no transition) -> do not waste decoder resources
        assertFalse(
            TransitionSyncPolicy.shouldPrewarmStandbyClip(
                nextClipPath = otherPath,
                currentClipPath = samePath,
                nextClipInUs = 0L,
                currentClipOutUs = 5_000_000L,
                hasActiveTransition = false,
                isPlaying = false,
                isPaused = true,
                isScrubbing = false,
                timeUntilTransitionUs = 800_000L
            )
        )

        // 5. Never prewarm during active scrubbing
        assertFalse(
            TransitionSyncPolicy.shouldPrewarmStandbyClip(
                nextClipPath = otherPath,
                currentClipPath = samePath,
                nextClipInUs = 0L,
                currentClipOutUs = 5_000_000L,
                hasActiveTransition = true,
                isPlaying = false,
                isPaused = true,
                isScrubbing = true,
                timeUntilTransitionUs = 500_000L
            )
        )

        // 6. Outside prewarm lookahead window (> 4s for transitions) -> wait
        assertFalse(
            TransitionSyncPolicy.shouldPrewarmStandbyClip(
                nextClipPath = otherPath,
                currentClipPath = samePath,
                nextClipInUs = 0L,
                currentClipOutUs = 5_000_000L,
                hasActiveTransition = true,
                isPlaying = true,
                isPaused = false,
                isScrubbing = false,
                timeUntilTransitionUs = 4_500_000L
            )
        )
    }

    @Test
    fun effectiveTransitionProgressLocksToClockAndGuardsUnlatchedTextures() {
        // Both slots latched -> exact clock-locked progress (no backward flash on mid-transition Play!)
        assertEquals(
            0.52f,
            TransitionSyncPolicy.resolveEffectiveTransitionProgress(0.52f, outgoingLatched = true, incomingLatched = true),
            0.0001f
        )

        // Outgoing latched, incoming NOT latched -> hold cleanly at 0f (no black/stale blend)
        assertEquals(
            0.0f,
            TransitionSyncPolicy.resolveEffectiveTransitionProgress(0.35f, outgoingLatched = true, incomingLatched = false),
            0.0001f
        )

        // Outgoing NOT latched, incoming latched -> hold cleanly at 1f
        assertEquals(
            1.0f,
            TransitionSyncPolicy.resolveEffectiveTransitionProgress(0.75f, outgoingLatched = false, incomingLatched = true),
            0.0001f
        )

        // Clamping out-of-range inputs
        assertEquals(
            0.0f,
            TransitionSyncPolicy.resolveEffectiveTransitionProgress(-0.2f, outgoingLatched = true, incomingLatched = true),
            0.0001f
        )
        assertEquals(
            1.0f,
            TransitionSyncPolicy.resolveEffectiveTransitionProgress(1.5f, outgoingLatched = true, incomingLatched = true),
            0.0001f
        )
    }

    @Test
    fun slotSourceTimestampMappingHandlesPingPongSwaps() {
        val clipASrcUs = 2_400_000L
        val clipBSrcUs = 150_000L

        // Normal orientation: Outgoing on Slot 0 (A), Incoming on Slot 1 (B)
        assertEquals(clipASrcUs, TransitionSyncPolicy.slot0TargetSourceUs(false, clipASrcUs, clipBSrcUs))
        assertEquals(clipBSrcUs, TransitionSyncPolicy.slot1TargetSourceUs(false, clipASrcUs, clipBSrcUs))

        // Ping-pong swapped orientation (odd transitions): Outgoing on Slot 1 (B), Incoming on Slot 0 (A)
        assertEquals(clipBSrcUs, TransitionSyncPolicy.slot0TargetSourceUs(true, clipASrcUs, clipBSrcUs))
        assertEquals(clipASrcUs, TransitionSyncPolicy.slot1TargetSourceUs(true, clipASrcUs, clipBSrcUs))
    }

    @Test
    fun equalPowerGainAndStereoRampPreserveConstantPowerAndSmoothEdges() {
        // Equal-power law: gainA(p)^2 + gainB(p)^2 == 1.0 across entire [0..1]
        for (step in 0..20) {
            val p = step / 20f
            val gA = TransitionSyncPolicy.equalPowerGainA(p)
            val gB = TransitionSyncPolicy.equalPowerGainB(p)
            assertEquals("Equal power sum failed at p=$p", 1.0f, gA * gA + gB * gB, 0.0005f)
        }
        assertEquals(1.0f, TransitionSyncPolicy.equalPowerGainA(0f), 0.0001f)
        assertEquals(0.0f, TransitionSyncPolicy.equalPowerGainB(0f), 0.0001f)
        assertEquals(0.0f, TransitionSyncPolicy.equalPowerGainA(1f), 0.0001f)
        assertEquals(1.0f, TransitionSyncPolicy.equalPowerGainB(1f), 0.0001f)

        // Stereo ramp across 480 frames (10ms @ 48kHz)
        val frames = 480
        val buf = FloatArray(frames * 2) { 1.0f }
        TransitionSyncPolicy.applyStereoGainRamp(buf, frames, startGain = 0.2f, endGain = 0.8f)
        assertEquals(0.2f, buf[0], 0.0001f)
        assertEquals(0.2f, buf[1], 0.0001f)
        assertEquals(0.5f, buf[(frames / 2) * 2], 0.002f)
        assertEquals(0.8f, buf[(frames - 1) * 2], 0.0005f)
        assertEquals(0.8f, buf[(frames - 1) * 2 + 1], 0.0005f)

        // Edge cases: 0 frames (no-op) and 1 frame (midpoint gain)
        val single = floatArrayOf(2.0f, -2.0f)
        TransitionSyncPolicy.applyStereoGainRamp(single, 0, 0.1f, 0.9f)
        assertEquals(2.0f, single[0], 0.0001f)
        TransitionSyncPolicy.applyStereoGainRamp(single, 1, 0.2f, 0.8f)
        assertEquals(1.0f, single[0], 0.0001f)
        assertEquals(-1.0f, single[1], 0.0001f)
    }
}
