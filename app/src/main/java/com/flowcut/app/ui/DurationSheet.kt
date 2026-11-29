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

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = onDismiss
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Title: "{Type name} · {d} s" (16 sp medium)
            val formattedSec = String.format(Locale.US, "%.1f", sliderValue)
            Text(
                text = "${transitionType.displayName} · $formattedSec s",
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = colors.textPrimary
            )

            // Slider: min 0.3, max = maxDuration, step 0.1 s
            val steps = ((maxSec - minSec) / 0.1f).roundToInt() - 1
            FlowCutSlider(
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
                valueLabel = "${formattedSec}s"
            )

            // Buttons: left "Remove transition" (danger text button), right "Done" (gradient filled button)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        onRemoveTransition()
                        onDismiss()
                    }
                ) {
                    Text(
                        text = "Remove transition",
                        color = colors.danger,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                FlowCutGradientButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Text(
                        text = "Done",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

