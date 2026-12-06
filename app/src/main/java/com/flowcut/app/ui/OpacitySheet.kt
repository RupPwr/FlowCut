package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.timeline.SnapshotHolder
import kotlin.math.roundToInt

/**
 * Dedicated Opacity BottomSheet (0% to 100%) for the selected clip.
 * Anchored at Alignment.BottomCenter, matching VolumeSheet / BackgroundSheet.
 *
 * Provides real-time 60fps opacity adjustments, reset to 100%, and Apply-to-All toggle.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OpacitySheet(
    clipIndex: Int,
    snapshotHolder: SnapshotHolder,
    getClipOpacity: (clipId: String) -> Float,
    onSetLiveOpacity: (clipId: String, opacity: Float) -> Unit,
    onCommitSingleOpacity: (clipIndex: Int, opacity: Float) -> Unit,
    onCommitApplyAllOpacity: (opacity: Float) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors

    val currentSnapshot = snapshotHolder.current
    val clip = currentSnapshot.project.clips.getOrNull(clipIndex)
    if (clip == null) {
        LaunchedEffect(clipIndex) {
            onDismiss()
        }
        return
    }

    // Capture initial opacities for clean cancellation rollback
    val originalClipOpacity = remember(clip.id) { getClipOpacity(clip.id) }
    val originalAllOpacities = remember {
        currentSnapshot.project.clips.associate { it.id to getClipOpacity(it.id) }
    }

    var sliderOpacity by remember(clip.id) { mutableFloatStateOf(originalClipOpacity) }
    var isApplyToAll by remember { mutableStateOf(false) }
    var isCommitted by remember { mutableStateOf(false) }

    fun applyLive(opacity: Float, toAll: Boolean) {
        if (toAll) {
            for (c in snapshotHolder.current.project.clips) {
                onSetLiveOpacity(c.id, opacity)
            }
        } else {
            for ((id, origOp) in originalAllOpacities) {
                if (id == clip.id) {
                    onSetLiveOpacity(id, opacity)
                } else {
                    onSetLiveOpacity(id, origOp)
                }
            }
        }
    }

    val handleClose = {
        if (!isCommitted) {
            for ((id, origOp) in originalAllOpacities) {
                onSetLiveOpacity(id, origOp)
            }
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        if (isApplyToAll) {
            onCommitApplyAllOpacity(sliderOpacity)
        } else {
            onCommitSingleOpacity(clipIndex, sliderOpacity)
        }
        onDismiss()
    }

    BackHandler {
        handleClose()
    }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                for ((id, origOp) in originalAllOpacities) {
                    onSetLiveOpacity(id, origOp)
                }
            }
        }
    }

    val percentageInt = (sliderOpacity * 100f).roundToInt().coerceIn(0, 100)

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = handleClose,
        wrapContentHeight = true,
        scrollContent = true,
        allowBackgroundInteraction = true,
        modifier = modifier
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
                label = "Opacity",
                value = sliderOpacity,
                onValueChange = { newVal ->
                    sliderOpacity = newVal
                    applyLive(newVal, isApplyToAll)
                },
                valueRange = 0.0f..1.0f,
                valueText = "$percentageInt%",
                accentValueText = true
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                EditorSheetToggleChip(
                    label = "Reset",
                    selected = false,
                    enabled = sliderOpacity < 0.999f,
                    onClick = {
                        sliderOpacity = 1.0f
                        applyLive(1.0f, isApplyToAll)
                    },
                    modifier = Modifier.weight(1f)
                )
                EditorSheetToggleChip(
                    label = "Apply to All",
                    icon = Icons.Default.DoneAll,
                    selected = isApplyToAll,
                    onClick = {
                        isApplyToAll = !isApplyToAll
                        applyLive(sliderOpacity, isApplyToAll)
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            EditorSheetBottomBar(
                title = "Opacity",
                onLeadingClick = handleClose,
                onConfirm = handleDone
            )
        }
    }
}

