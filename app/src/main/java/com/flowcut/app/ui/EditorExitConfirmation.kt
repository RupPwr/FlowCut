package com.flowcut.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

enum class EditorExitDecision {
    SHOW_CONFIRMATION,
    DISMISS_DIALOG
}

/**
 * Copy and decision policy for the Editor Screen exit confirmation dialog.
 */
object EditorExitBackPolicy {
    const val DIALOG_TITLE: String = "Save to Drafts?"
    const val DIALOG_MESSAGE: String = "Do you want to exit and save to drafts?"
    const val CANCEL_BUTTON_LABEL: String = "Cancel"
    const val SAVE_BUTTON_LABEL: String = "Save"

    fun evaluateBackPress(isDialogCurrentlyVisible: Boolean): EditorExitDecision {
        return if (isDialogCurrentlyVisible) {
            EditorExitDecision.DISMISS_DIALOG
        } else {
            EditorExitDecision.SHOW_CONFIRMATION
        }
    }
}

/**
 * Observable state holder coordinating the Editor exit confirmation dialog across both
 * system/gesture Back and Top Bar Back presses on EditorScreen.
 */
class EditorExitGuardState {
    var isDialogVisible by mutableStateOf(false)
        private set

    fun onBackPressed(): EditorExitDecision {
        val decision = EditorExitBackPolicy.evaluateBackPress(isDialogVisible)
        isDialogVisible = (decision == EditorExitDecision.SHOW_CONFIRMATION)
        return decision
    }

    fun onCancel() {
        isDialogVisible = false
    }

    /**
     * Marks the dialog confirmed and dismisses it. Returns true only when transitioning from
     * visible -> dismissed so rapid double taps on Save cannot trigger duplicate exit actions.
     */
    fun onConfirmSaveAndExit(): Boolean {
        if (!isDialogVisible) return false
        isDialogVisible = false
        return true
    }

    fun reset() {
        isDialogVisible = false
    }
}

/**
 * Confirmation Dialog shown when exiting EditorScreen via Back.
 * Follows the unified FlowCut dialog design system ("Cancel Export" reference)
 * while keeping context-appropriate Cancel and Save actions.
 */
@Composable
fun EditorExitConfirmationOverlay(
    state: EditorExitGuardState,
    onCancelClick: () -> Unit,
    onSaveClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!state.isDialogVisible) return

    FlowCutDialog(
        onDismissRequest = onCancelClick,
        title = EditorExitBackPolicy.DIALOG_TITLE,
        message = EditorExitBackPolicy.DIALOG_MESSAGE,
        confirmAction = FlowCutDialogAction(
            label = EditorExitBackPolicy.SAVE_BUTTON_LABEL,
            role = FlowCutDialogActionRole.PRIMARY,
            onClick = onSaveClick
        ),
        dismissAction = FlowCutDialogAction(
            label = EditorExitBackPolicy.CANCEL_BUTTON_LABEL,
            role = FlowCutDialogActionRole.NEUTRAL,
            onClick = onCancelClick
        )
    )
}
