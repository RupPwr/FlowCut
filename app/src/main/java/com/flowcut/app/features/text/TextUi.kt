/**
 * Feature:     text
 * File role:   ui
 * Responsible: Text input and styling dialog / bottom sheet
 * Depends on:  shared, features/text/TextLogic
 * Used by:     Index, ui
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.text

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.ui.EditorBottomSheet
import com.flowcut.app.ui.EditorBottomSheetTokens
import com.flowcut.app.ui.EditorSheetBottomBar
import com.flowcut.app.ui.EditorSheetSize
import com.flowcut.app.ui.FlowCutRgbColorControl
import com.flowcut.app.ui.FlowCutTheme

@Composable
fun TextEditorUi(
    initialText: String,
    initialStyle: TextStyleSpec = TextStyleSpec(),
    onCommit: (newText: String, style: TextStyleSpec) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    var currentText by remember { mutableStateOf(initialText) }
    var currentStyle by remember { mutableStateOf(initialStyle) }

    BackHandler { onDismiss() }

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = onDismiss,
        modifier = modifier,
        applyImePadding = true,
        imeCompactMinHeight = 196.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = EditorBottomSheetTokens.HorizontalPadding)
            ) {
                OutlinedTextField(
                    value = currentText,
                    onValueChange = { currentText = it },
                    label = { Text("Text content", color = colors.textSecondary) },
                    minLines = 2,
                    maxLines = 3,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary,
                        focusedBorderColor = colors.accent,
                        unfocusedBorderColor = colors.border
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(EditorBottomSheetTokens.SectionSpacing))

                FlowCutRgbColorControl(
                    colorArgb = currentStyle.color.toArgb(),
                    onColorChange = { nextArgb ->
                        currentStyle = currentStyle.copy(color = Color(nextArgb))
                    },
                    verticalSpacing = 10.dp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            EditorSheetBottomBar(
                title = "Edit Text",
                onLeadingClick = onDismiss,
                onConfirm = {
                    onCommit(currentText, currentStyle)
                    onDismiss()
                },
                modifier = Modifier.padding(horizontal = EditorBottomSheetTokens.CompactHorizontalPadding)
            )
        }
    }
}
