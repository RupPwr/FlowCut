package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.model.TransitionType
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun DurationSheet(
    transitionType: TransitionType,
    currentDurationMs: Long,
    maxDurationMs: Long,
    onDurationChange: (Long) -> Unit,
    onDurationChangeFinished: (Long) -> Unit,
    onRemoveTransition: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = FlowCutTheme.colors

    val minSec = 0.3f
    val maxSec = maxOf(minSec, maxDurationMs / 1000f)
    val initialSec = (currentDurationMs / 1000f).coerceIn(minSec, maxSec)

    var sliderValue by remember(currentDurationMs) { mutableFloatStateOf(initialSec) }

    BackHandler { onDismiss() }

    val formattedSec = String.format(Locale.US, "%.1f", sliderValue)
    val steps = ((maxSec - minSec) / 0.1f).roundToInt() - 1

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = onDismiss,
        wrapContentHeight = true,
        scrollContent = true,
        allowBackgroundInteraction = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.ControlSpacing)
        ) {
            EditorSheetSliderRow(
                label = "Duration",
                value = sliderValue,
                onValueChange = { newVal ->
                    val rounded = (newVal * 10f).roundToInt() / 10f
                    sliderValue = rounded
                    onDurationChange((rounded * 1000).toLong())
                },
                onValueChangeFinished = {
                    val finalMs = (sliderValue * 1000).toLong()
                    onDurationChangeFinished(finalMs)
                },
                valueRange = minSec..maxSec,
                steps = if (steps > 0) steps else 0,
                valueText = "${formattedSec}s",
                accentValueText = true
            )

            EditorSheetToggleChip(
                label = "Remove transition",
                selected = false,
                isDanger = true,
                onClick = {
                    onRemoveTransition()
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth()
            )

            EditorSheetBottomBar(
                title = transitionType.displayName,
                onLeadingClick = onDismiss,
                onConfirm = onDismiss
            )
        }
    }
}

