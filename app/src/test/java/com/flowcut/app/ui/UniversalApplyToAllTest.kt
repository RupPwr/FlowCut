package com.flowcut.app.ui

import com.flowcut.app.engine.ClipColorAdjust
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalApplyToAllTest {

    @Test
    fun autoHideDelayIsThreeSeconds() {
        assertEquals(3_000L, UniversalApplyToAllPolicy.AUTO_HIDE_DELAY_MS)
    }

    @Test
    fun settingChangedAcrossAllSupportedToolsShowsButtonAndRestartsTimer() {
        var state = UniversalApplyToAllState()
        var expectedGen = 0L

        for (op in ApplyToAllOperation.values()) {
            val req = if (op == ApplyToAllOperation.TRANSITION) {
                ApplyToAllRequest(
                    operation = op,
                    sourceJunctionIndex = 0,
                    transitionModeOverride = 1,
                    transitionDurationMsOverride = 500L
                )
            } else {
                ApplyToAllRequest(
                    operation = op,
                    sourceClipId = "clip-1",
                    sourceClipIndex = 0
                )
            }

            state = UniversalApplyToAllPolicy.onSettingChanged(state, req)
            expectedGen += 1L

            assertTrue("Expected button visible for $op", state.isVisible)
            assertFalse("Expected applied=false on fresh change for $op", state.isApplied)
            assertEquals(op, state.activeRequest?.operation)
            assertEquals(expectedGen, state.timerGeneration)
            assertNull(state.preApplySnapshot)
        }
    }

    @Test
    fun subsequentChangeResetsTimerAndIgnoresStaleExpiration() {
        val initial = UniversalApplyToAllState()

        // First change (e.g., Volume slider moved to 150%)
        val afterFirst = UniversalApplyToAllPolicy.onSettingChanged(
            initial,
            ApplyToAllRequest(
                operation = ApplyToAllOperation.VOLUME,
                sourceClipId = "clip-1",
                sourceClipIndex = 0,
                volumeOverride = 1.5f
            )
        )
        assertTrue(afterFirst.isVisible)
        val firstGen = afterFirst.timerGeneration

        // Second change before 3 seconds elapse (Volume moved to 180%)
        val afterSecond = UniversalApplyToAllPolicy.onSettingChanged(
            afterFirst,
            ApplyToAllRequest(
                operation = ApplyToAllOperation.VOLUME,
                sourceClipId = "clip-1",
                sourceClipIndex = 0,
                volumeOverride = 1.8f
            )
        )
        assertTrue(afterSecond.isVisible)
        assertEquals(firstGen + 1L, afterSecond.timerGeneration)
        assertEquals(1.8f, afterSecond.activeRequest?.volumeOverride ?: 0f, 0.0001f)

        // Stale timer firing for firstGen MUST NOT hide the button
        val afterStaleTimer = UniversalApplyToAllPolicy.onAutoHideElapsed(afterSecond, firstGen)
        assertTrue("Stale timer generation must not hide the active button", afterStaleTimer.isVisible)
        assertEquals(afterSecond.timerGeneration, afterStaleTimer.timerGeneration)

        // Current timer firing for second generation MUST hide the button cleanly
        val afterCurrentTimer = UniversalApplyToAllPolicy.onAutoHideElapsed(afterSecond, afterSecond.timerGeneration)
        assertFalse(afterCurrentTimer.isVisible)
        assertFalse(afterCurrentTimer.isApplied)
        assertNull(afterCurrentTimer.activeRequest)
        assertNull(afterCurrentTimer.preApplySnapshot)
    }

    @Test
    fun toggleApplyAndRestoreStoresSnapshotAndRestartsTimer() {
        val changed = UniversalApplyToAllPolicy.onSettingChanged(
            UniversalApplyToAllState(),
            ApplyToAllRequest(
                operation = ApplyToAllOperation.ADJUST,
                sourceClipId = "clip-1",
                sourceClipIndex = 0,
                adjustOverride = ClipColorAdjust(brightness = 0.25f)
            )
        )
        val genBeforeApply = changed.timerGeneration
        val snap = UniversalApplyToAllSnapshot.ColorAdjusts(
            sourceClipId = "clip-1",
            previousAdjusts = mapOf(
                "clip-1" to ClipColorAdjust.DEFAULT,
                "clip-2" to ClipColorAdjust(contrast = 0.1f)
            )
        )

        val applied = UniversalApplyToAllPolicy.onAppliedFromPreview(changed, snap)
        assertTrue(applied.isVisible)
        assertTrue(applied.isApplied)
        assertNotNull(applied.preApplySnapshot)
        assertEquals(genBeforeApply + 1L, applied.timerGeneration)

        // Tapping again restores other clips and restarts 3-second timer
        val restored = UniversalApplyToAllPolicy.onRestoredFromPreview(applied)
        assertTrue(restored.isVisible)
        assertFalse(restored.isApplied)
        assertNull(restored.preApplySnapshot)
        assertEquals(applied.timerGeneration + 1L, restored.timerGeneration)
    }

    @Test
    fun selectionChangeClearsStaleClipPillButKeepsPostCommitTransitionPill() {
        // Clip tool pill hides when user switches to another clip
        val speedState = UniversalApplyToAllPolicy.onSettingChanged(
            UniversalApplyToAllState(),
            ApplyToAllRequest(
                operation = ApplyToAllOperation.SPEED,
                sourceClipId = "clip-1",
                sourceClipIndex = 0,
                speedOverride = 2.0f
            )
        )
        val stillSameClip = UniversalApplyToAllPolicy.onSelectionChanged(
            current = speedState,
            selectedClipIndex = 0,
            selectedJunctionIndex = null
        )
        assertTrue(stillSameClip.isVisible)

        val switchedClip = UniversalApplyToAllPolicy.onSelectionChanged(
            current = speedState,
            selectedClipIndex = 1,
            selectedJunctionIndex = null
        )
        assertFalse(switchedClip.isVisible)

        // Transition pill stays visible when junction deselects right after Done
        val transitionState = UniversalApplyToAllPolicy.onSettingChanged(
            UniversalApplyToAllState(),
            ApplyToAllRequest(
                operation = ApplyToAllOperation.TRANSITION,
                sourceJunctionIndex = 0,
                transitionModeOverride = 2,
                transitionDurationMsOverride = 600L
            )
        )
        val afterJunctionDeselect = UniversalApplyToAllPolicy.onSelectionChanged(
            current = transitionState,
            selectedClipIndex = null,
            selectedJunctionIndex = null
        )
        assertTrue("Transition Apply to All should remain visible for 3s after Done", afterJunctionDeselect.isVisible)

        // Selecting a clip dismisses the transition pill
        val afterClipSelect = UniversalApplyToAllPolicy.onSelectionChanged(
            current = afterJunctionDeselect,
            selectedClipIndex = 0,
            selectedJunctionIndex = null
        )
        assertFalse(afterClipSelect.isVisible)
    }

    @Test
    fun cancelOnlyClearsMatchingOperation() {
        val volumeState = UniversalApplyToAllPolicy.onSettingChanged(
            UniversalApplyToAllState(),
            ApplyToAllRequest(
                operation = ApplyToAllOperation.VOLUME,
                sourceClipId = "clip-1",
                sourceClipIndex = 0,
                volumeOverride = 0.5f
            )
        )

        val afterWrongCancel = UniversalApplyToAllPolicy.onCancelled(volumeState, ApplyToAllOperation.SPEED)
        assertTrue(afterWrongCancel.isVisible)

        val afterMatchingCancel = UniversalApplyToAllPolicy.onCancelled(volumeState, ApplyToAllOperation.VOLUME)
        assertFalse(afterMatchingCancel.isVisible)
        assertNull(afterMatchingCancel.activeRequest)
    }

    @Test
    fun previewButtonVisibilityGateRespectsCropChromaAndTransitionRules() {
        val cropState = UniversalApplyToAllPolicy.onSettingChanged(
            UniversalApplyToAllState(),
            ApplyToAllRequest(
                operation = ApplyToAllOperation.CROP,
                sourceClipId = "clip-1",
                sourceClipIndex = 0
            )
        )

        // Hidden while Crop sheet or Chroma Key overlay is actively on preview
        assertFalse(
            UniversalApplyToAllPolicy.shouldShowPreviewButton(
                state = cropState,
                clipCount = 3,
                selectedClipIndex = 0,
                isCropSheetVisible = true,
                isChromaKeyVisible = false
            )
        )
        assertFalse(
            UniversalApplyToAllPolicy.shouldShowPreviewButton(
                state = cropState,
                clipCount = 3,
                selectedClipIndex = 0,
                isCropSheetVisible = false,
                isChromaKeyVisible = true
            )
        )
        // Visible immediately after Crop commits and sheet closes
        assertTrue(
            UniversalApplyToAllPolicy.shouldShowPreviewButton(
                state = cropState,
                clipCount = 3,
                selectedClipIndex = 0,
                isCropSheetVisible = false,
                isChromaKeyVisible = false
            )
        )

        // Transition button requires >= 2 clips and does not require a selected clip
        val transitionState = UniversalApplyToAllPolicy.onSettingChanged(
            UniversalApplyToAllState(),
            ApplyToAllRequest(
                operation = ApplyToAllOperation.TRANSITION,
                sourceJunctionIndex = 0,
                transitionModeOverride = 1,
                transitionDurationMsOverride = 500L
            )
        )
        assertFalse(
            UniversalApplyToAllPolicy.shouldShowPreviewButton(
                state = transitionState,
                clipCount = 1,
                selectedClipIndex = null,
                isCropSheetVisible = false,
                isChromaKeyVisible = false
            )
        )
        assertTrue(
            UniversalApplyToAllPolicy.shouldShowPreviewButton(
                state = transitionState,
                clipCount = 2,
                selectedClipIndex = null,
                isCropSheetVisible = false,
                isChromaKeyVisible = false
            )
        )
    }
}
