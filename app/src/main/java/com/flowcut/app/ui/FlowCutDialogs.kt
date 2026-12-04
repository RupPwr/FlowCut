package com.flowcut.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Semantic styling roles for dialog action buttons so every dialog shares the exact
 * "Cancel Export" visual system while exposing context-appropriate actions.
 */
enum class FlowCutDialogActionRole {
    PRIMARY,
    DESTRUCTIVE,
    NEUTRAL
}

/**
 * Declarative action descriptor for [FlowCutDialog] and [FlowCutCustomDialog].
 */
data class FlowCutDialogAction(
    val label: String,
    val role: FlowCutDialogActionRole = FlowCutDialogActionRole.PRIMARY,
    val enabled: Boolean = true,
    val onClick: () -> Unit
)

/**
 * Standard message / confirmation / info dialog matching the Export Screen's
 * "Cancel Export" reference design (6.dp corners, #141720 container, clean typography,
 * adaptive TextButton actions).
 */
@Composable
fun FlowCutDialog(
    onDismissRequest: () -> Unit,
    title: String,
    message: String,
    confirmAction: FlowCutDialogAction,
    dismissAction: FlowCutDialogAction? = null,
    properties: DialogProperties = DialogProperties()
) {
    FlowCutCustomDialog(
        onDismissRequest = onDismissRequest,
        title = title,
        confirmAction = confirmAction,
        dismissAction = dismissAction,
        properties = properties
    ) {
        Text(
            text = message,
            color = FlowCutDialogTokens.BodyColor,
            fontSize = FlowCutDialogTokens.BodyFontSize,
            lineHeight = FlowCutDialogTokens.BodyLineHeight
        )
    }
}

/**
 * Unified FlowCut dialog supporting custom body content (text fields, key-value info,
 * layer pickers, etc.) with the exact same visual shell as the "Cancel Export" reference dialog.
 */
@Composable
fun FlowCutCustomDialog(
    onDismissRequest: () -> Unit,
    title: String,
    confirmAction: FlowCutDialogAction,
    dismissAction: FlowCutDialogAction? = null,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        shape = FlowCutDialogTokens.Shape,
        containerColor = FlowCutDialogTokens.ContainerColor,
        titleContentColor = FlowCutDialogTokens.TitleColor,
        textContentColor = FlowCutDialogTokens.BodyColor,
        properties = properties,
        title = {
            Text(
                text = title,
                color = FlowCutDialogTokens.TitleColor,
                fontSize = FlowCutDialogTokens.TitleFontSize,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = content,
        confirmButton = {
            FlowCutDialogActionButton(action = confirmAction)
        },
        dismissButton = dismissAction?.let { action ->
            { FlowCutDialogActionButton(action = action) }
        }
    )
}

/**
 * Unified blocking progress dialog (e.g., media importing) styled with the exact same
 * 6.dp obsidian container and typography tokens as [FlowCutDialog].
 */
@Composable
fun FlowCutProgressDialog(
    title: String,
    subtitle: String? = null,
    progress: Float? = null,
    onCancel: (() -> Unit)? = null,
    onDismissRequest: () -> Unit = {},
    properties: DialogProperties = DialogProperties(
        dismissOnBackPress = false,
        dismissOnClickOutside = false
    )
) {
    val colors = FlowCutTheme.colors
    val clampedProgress = progress?.coerceIn(0f, 1f)
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = properties
    ) {
        val resolvedSubtitle = when {
            !subtitle.isNullOrBlank() -> subtitle
            clampedProgress != null -> "${(clampedProgress * 100f).toInt().coerceIn(0, 100)}%"
            else -> null
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(FlowCutDialogTokens.Shape)
                .background(FlowCutDialogTokens.ContainerColor, FlowCutDialogTokens.Shape)
                .padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = title,
                color = FlowCutDialogTokens.TitleColor,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            if (onCancel != null && !resolvedSubtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = resolvedSubtitle,
                    color = FlowCutDialogTokens.BodyColor,
                    fontSize = 12.5.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            if (clampedProgress == null) {
                CircularProgressIndicator(
                    color = colors.accent,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(30.dp)
                )
            } else {
                LinearProgressIndicator(
                    progress = { clampedProgress },
                    color = colors.accent,
                    trackColor = FlowCutDialogTokens.InputBorderColor,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(FlowCutShapes.Control)
                )
            }
            if (onCancel == null && !resolvedSubtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = resolvedSubtitle,
                    color = FlowCutDialogTokens.BodyColor,
                    fontSize = 12.5.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
            if (onCancel != null) {
                Spacer(modifier = Modifier.height(10.dp))
                TextButton(
                    onClick = onCancel,
                    shape = FlowCutShapes.Control
                ) {
                    Text(
                        text = "Cancel",
                        color = FlowCutDialogTokens.DismissTextColor,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

/**
 * Shared text input styled for use inside [FlowCutCustomDialog] (6.dp corners, obsidian input surface).
 */
@Composable
fun FlowCutDialogTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    singleLine: Boolean = true
) {
    val colors = FlowCutTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        placeholder = placeholder?.let { hint ->
            {
                Text(
                    text = hint,
                    color = FlowCutDialogTokens.MutedColor,
                    fontSize = 13.5.sp
                )
            }
        },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = FlowCutDialogTokens.InputContainerColor,
            unfocusedContainerColor = FlowCutDialogTokens.InputContainerColor,
            focusedTextColor = FlowCutDialogTokens.TitleColor,
            unfocusedTextColor = FlowCutDialogTokens.TitleColor,
            focusedIndicatorColor = colors.accent,
            unfocusedIndicatorColor = FlowCutDialogTokens.InputBorderColor,
            cursorColor = colors.accent
        ),
        shape = FlowCutShapes.Control,
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun FlowCutDialogActionButton(action: FlowCutDialogAction) {
    val colors = FlowCutTheme.colors
    val textColor: Color = when (action.role) {
        FlowCutDialogActionRole.DESTRUCTIVE -> FlowCutDialogTokens.DestructiveTextColor
        FlowCutDialogActionRole.PRIMARY -> colors.accent
        FlowCutDialogActionRole.NEUTRAL -> FlowCutDialogTokens.DismissTextColor
    }
    val fontWeight = when (action.role) {
        FlowCutDialogActionRole.NEUTRAL -> FontWeight.Medium
        FlowCutDialogActionRole.PRIMARY,
        FlowCutDialogActionRole.DESTRUCTIVE -> FontWeight.SemiBold
    }

    TextButton(
        onClick = action.onClick,
        enabled = action.enabled,
        shape = FlowCutShapes.Control
    ) {
        Text(
            text = action.label,
            color = if (action.enabled) textColor else textColor.copy(alpha = 0.4f),
            fontWeight = fontWeight
        )
    }
}
