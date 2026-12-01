package com.flowcut.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class EditorExitDecision {
    SHOW_CONFIRMATION,
    DISMISS_DIALOG
}

/**
 * Copy and decision policy for the Editor Screen exit confirmation dialog.
 */
object EditorExitBackPolicy {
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
 * Confirmation Dialog overlay shown when exiting EditorScreen via Back.
 * Displays "Do you want to exit and save to drafts?" with Cancel (stay in editor)
 * and Save (persist project to drafts and exit to Home) actions.
 */
@Composable
fun EditorExitConfirmationOverlay(
    state: EditorExitGuardState,
    onCancelClick: () -> Unit,
    onSaveClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = state.isDialogVisible,
        enter = fadeIn(animationSpec = tween(140)),
        exit = fadeOut(animationSpec = tween(140)),
        modifier = modifier.fillMaxSize()
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onCancelClick
                ),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = DARK_SHEET_BG,
                border = BorderStroke(1.dp, DARK_SURFACE_BORDER),
                shadowElevation = 16.dp,
                modifier = Modifier
                    .padding(horizontal = 28.dp)
                    .widthIn(max = 320.dp)
                    .fillMaxWidth()
                    .animateEnterExit(
                        enter = scaleIn(initialScale = 0.94f, animationSpec = tween(150)),
                        exit = scaleOut(targetScale = 0.94f, animationSpec = tween(120))
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { /* Consume taps inside card without dismissing */ }
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(PINK_RED_ACCENT.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                            contentDescription = null,
                            tint = PINK_RED_ACCENT,
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = EditorExitBackPolicy.DIALOG_MESSAGE,
                        color = Color.White,
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            onClick = onCancelClick,
                            shape = RoundedCornerShape(10.dp),
                            color = DARK_CARD_BG,
                            border = BorderStroke(0.75.dp, DARK_SURFACE_BORDER),
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = EditorExitBackPolicy.CANCEL_BUTTON_LABEL,
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        Surface(
                            onClick = onSaveClick,
                            shape = RoundedCornerShape(10.dp),
                            color = PINK_RED_ACCENT,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = EditorExitBackPolicy.SAVE_BUTTON_LABEL,
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
