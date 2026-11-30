package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorExitBackPolicyTest {

    @Test
    fun firstBackPressAlwaysShowsConfirmation() {
        assertEquals(
            EditorExitDecision.SHOW_CONFIRMATION,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = null, nowMs = 10_000L)
        )
    }

    @Test
    fun accidentalBounceBelowMinimumIntervalIsIgnored() {
        assertEquals(
            EditorExitDecision.IGNORED_TOO_SOON,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 10_000L)
        )
        assertEquals(
            EditorExitDecision.IGNORED_TOO_SOON,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 10_249L)
        )
    }

    @Test
    fun secondBackPressWithinValidIntervalExitsEditor() {
        assertEquals(
            EditorExitDecision.EXIT_EDITOR,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 10_250L)
        )
        assertEquals(
            EditorExitDecision.EXIT_EDITOR,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 11_400L)
        )
        assertEquals(
            EditorExitDecision.EXIT_EDITOR,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 12_500L)
        )
    }

    @Test
    fun backPressAfterWindowExpiresStartsFreshConfirmation() {
        assertEquals(
            EditorExitDecision.SHOW_CONFIRMATION,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 12_501L)
        )
        assertEquals(
            EditorExitDecision.SHOW_CONFIRMATION,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 20_000L)
        )
        // Negative clock delta also safely restarts confirmation
        assertEquals(
            EditorExitDecision.SHOW_CONFIRMATION,
            EditorExitBackPolicy.evaluateBackPress(firstPressAtMs = 10_000L, nowMs = 9_500L)
        )
    }

    @Test
    fun remainingWindowMsClampsCleanly() {
        assertEquals(0L, EditorExitBackPolicy.remainingWindowMs(null, 10_000L))
        assertEquals(2500L, EditorExitBackPolicy.remainingWindowMs(10_000L, 10_000L))
        assertEquals(1500L, EditorExitBackPolicy.remainingWindowMs(10_000L, 11_000L))
        assertEquals(0L, EditorExitBackPolicy.remainingWindowMs(10_000L, 13_000L))
    }

    @Test
    fun guardStateEnforcesFullDoublePressLifecycleAndReset() {
        val guard = EditorExitGuardState()
        assertFalse(guard.isDialogVisible)
        assertNull(guard.firstPressAtMs)

        // 1st press -> shows confirmation dialog
        assertEquals(EditorExitDecision.SHOW_CONFIRMATION, guard.onBackPressed(5_000L))
        assertTrue(guard.isDialogVisible)
        assertEquals(5_000L, guard.firstPressAtMs)
        val tokenAfterFirst = guard.confirmationToken

        // Instant accidental bounce -> ignored, keeps dialog visible and timestamp unchanged
        assertEquals(EditorExitDecision.IGNORED_TOO_SOON, guard.onBackPressed(5_100L))
        assertTrue(guard.isDialogVisible)
        assertEquals(5_000L, guard.firstPressAtMs)
        assertEquals(tokenAfterFirst, guard.confirmationToken)

        // Intentional 2nd press within window -> exits and resets state
        assertEquals(EditorExitDecision.EXIT_EDITOR, guard.onBackPressed(5_900L))
        assertFalse(guard.isDialogVisible)
        assertNull(guard.firstPressAtMs)

        // Manual stay/reset clears confirmation cleanly
        assertEquals(EditorExitDecision.SHOW_CONFIRMATION, guard.onBackPressed(8_000L))
        assertTrue(guard.isDialogVisible)
        guard.reset()
        assertFalse(guard.isDialogVisible)
        assertNull(guard.firstPressAtMs)
    }
}
