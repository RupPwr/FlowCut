package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorExitBackPolicyTest {

    @Test
    fun exitDialogCopyMatchesExactSpecification() {
        assertEquals(
            "Do you want to exit and save to drafts?",
            EditorExitBackPolicy.DIALOG_MESSAGE
        )
        assertEquals("Cancel", EditorExitBackPolicy.CANCEL_BUTTON_LABEL)
        assertEquals("Save", EditorExitBackPolicy.SAVE_BUTTON_LABEL)
    }

    @Test
    fun backPressTogglesConfirmationDialogWithoutUnexpectedExit() {
        val guard = EditorExitGuardState()
        assertFalse(guard.isDialogVisible)

        // Back from Editor opens confirmation dialog
        assertEquals(EditorExitDecision.SHOW_CONFIRMATION, guard.onBackPressed())
        assertTrue(guard.isDialogVisible)

        // System Back while dialog is open dismisses dialog and keeps user in Editor
        assertEquals(EditorExitDecision.DISMISS_DIALOG, guard.onBackPressed())
        assertFalse(guard.isDialogVisible)
    }

    @Test
    fun cancelDismissesDialogAndStaysInEditor() {
        val guard = EditorExitGuardState()
        guard.onBackPressed()
        assertTrue(guard.isDialogVisible)

        guard.onCancel()
        assertFalse(guard.isDialogVisible)
        // Confirming save after Cancel must be a no-op
        assertFalse(guard.onConfirmSaveAndExit())
    }

    @Test
    fun saveConfirmsOnceAndPreventsDuplicateExitTriggers() {
        val guard = EditorExitGuardState()
        guard.onBackPressed()
        assertTrue(guard.isDialogVisible)

        // First tap on Save returns true and closes dialog
        assertTrue(guard.onConfirmSaveAndExit())
        assertFalse(guard.isDialogVisible)

        // Duplicate tap on Save is safely ignored
        assertFalse(guard.onConfirmSaveAndExit())
    }
}
