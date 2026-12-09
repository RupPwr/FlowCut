/**
 * Feature:     filter
 * File role:   ui
 * Responsible: Bottom sheet UI for video color grading, sliders, parameter strip, and live preview
 * Depends on:  core/timeline, engine/ClipColorAdjust, engine/PreviewRenderer, shared, features/filter/FilterLogic
 * Used by:     Index, ui
 * Never touches: Player directly, other features
 */
package com.flowcut.app.features.filter

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.ui.EditorBottomSheet
import com.flowcut.app.ui.EditorSheetSize
import com.flowcut.app.ui.FlowCutSlider
import com.flowcut.app.ui.FlowCutTheme
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdjustSheetUi(
    clipIndex: Int,
    snapshotHolder: SnapshotHolder,
    previewRenderer: PreviewRenderer?,
    onWakeFrameDriver: () -> Unit = {},
    getClipColorAdjust: (clipId: String) -> ClipColorAdjust,
    onCommitSingleAdjust: (clipIndex: Int, adjust: ClipColorAdjust) -> Unit,
    onCommitApplyAllAdjust: (adjust: ClipColorAdjust) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val hapticFeedback = LocalHapticFeedback.current

    val currentSnapshot = snapshotHolder.current
    val clip = currentSnapshot.project.clips.getOrNull(clipIndex)
    if (clip == null) {
        LaunchedEffect(clipIndex) {
            onDismiss()
        }
        return
    }

    val originalClipAdjust = remember(clip.id) { getClipColorAdjust(clip.id) }
    val originalAllAdjusts = remember {
        currentSnapshot.project.clips.associate { it.id to getClipColorAdjust(it.id) }
    }

    fun applyLive(adjust: ClipColorAdjust, toAll: Boolean) {
        if (toAll) {
            for (c in snapshotHolder.current.project.clips) {
                PreviewRenderer.setClipColorAdjust(c.id, adjust)
            }
        } else {
            for ((id, origAdj) in originalAllAdjusts) {
                if (id == clip.id) PreviewRenderer.setClipColorAdjust(id, adjust) else PreviewRenderer.setClipColorAdjust(id, origAdj)
            }
        }
        previewRenderer?.requestRender()
        onWakeFrameDriver()
    }

    fun restoreAll() {
        for ((id, origAdj) in originalAllAdjusts) {
            PreviewRenderer.setClipColorAdjust(id, origAdj)
        }
        previewRenderer?.requestRender()
        onWakeFrameDriver()
    }

    ColorAdjustBottomSheetContent(
        initialAdjust = originalClipAdjust,
        onApplyLive = { adjust, toAll -> applyLive(adjust, toAll) },
        onRevertUncommitted = { restoreAll() },
        onConfirm = { adjust, toAll ->
            if (toAll) onCommitApplyAllAdjust(adjust) else onCommitSingleAdjust(clipIndex, adjust)
            onDismiss()
        },
        onDismiss = onDismiss,
        modifier = modifier
    )
}

/**
 * Shared Color Adjust Bottom Sheet UI used identically by both Main Clip Adjust and PIP Adjust.
 */
@Composable
internal fun ColorAdjustBottomSheetContent(
    initialAdjust: ClipColorAdjust,
    onApplyLive: (adjust: ClipColorAdjust, applyToAll: Boolean) -> Unit,
    onRevertUncommitted: () -> Unit,
    onConfirm: (adjust: ClipColorAdjust, applyToAll: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val hapticFeedback = LocalHapticFeedback.current

    var currentAdjust by remember(initialAdjust) { mutableStateOf(initialAdjust) }
    var selectedTool by remember { mutableStateOf(AdjustTool.BRIGHTNESS) }
    var isApplyToAll by remember { mutableStateOf(false) }
    var isCommitted by remember { mutableStateOf(false) }

    val handleClose = {
        if (!isCommitted) {
            onRevertUncommitted()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        onConfirm(currentAdjust, isApplyToAll)
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                onRevertUncommitted()
            }
        }
    }

    val currentNormalized = FilterLogic.getToolValue(currentAdjust, selectedTool)
    val currentUiValue = if (selectedTool.isBipolar) {
        (currentNormalized * 50f).roundToInt().coerceIn(-50, 50)
    } else {
        (currentNormalized * 100f).roundToInt().coerceIn(0, 100)
    }

    val valueReadout = if (selectedTool.isBipolar && currentUiValue > 0) "+$currentUiValue" else "$currentUiValue"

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
                    start = com.flowcut.app.ui.EditorBottomSheetTokens.HorizontalPadding,
                    end = com.flowcut.app.ui.EditorBottomSheetTokens.HorizontalPadding,
                    top = com.flowcut.app.ui.EditorBottomSheetTokens.TopPadding,
                    bottom = com.flowcut.app.ui.EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(com.flowcut.app.ui.EditorBottomSheetTokens.SectionSpacing)
        ) {
            var lastSnappedZero by remember(selectedTool) { mutableStateOf(false) }

            com.flowcut.app.ui.EditorSheetSliderRow(
                label = selectedTool.title,
                value = currentUiValue.toFloat(),
                onValueChange = { newVal ->
                    val snappedVal = if (selectedTool.isBipolar) {
                        if (kotlin.math.abs(newVal) < 2.0f) 0f else newVal
                    } else {
                        if (newVal < 2.0f) 0f else newVal
                    }

                    if (snappedVal == 0f && !lastSnappedZero) {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        lastSnappedZero = true
                    } else if (snappedVal != 0f) {
                        lastSnappedZero = false
                    }

                    val newNormalized = if (selectedTool.isBipolar) {
                        (snappedVal / 50f).coerceIn(-1.0f, 1.0f)
                    } else {
                        (snappedVal / 100f).coerceIn(0.0f, 1.0f)
                    }

                    val newAdjust = FilterLogic.withToolValue(currentAdjust, selectedTool, newNormalized)
                    currentAdjust = newAdjust
                    onApplyLive(newAdjust, isApplyToAll)
                },
                valueRange = if (selectedTool.isBipolar) -50f..50f else 0f..100f,
                valueText = valueReadout,
                labelWidth = 78.dp,
                valueWidth = 38.dp,
                accentValueText = true
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (tool in AdjustTool.values()) {
                    val isSelected = tool == selectedTool
                    val toolVal = FilterLogic.getToolValue(currentAdjust, tool)
                    val isActive = kotlin.math.abs(toolVal) > 0.01f

                    Column(
                        modifier = Modifier
                            .width(62.dp)
                            .clip(com.flowcut.app.ui.FlowCutShapes.Control)
                            .clickable { selectedTool = tool }
                            .background(if (isSelected) colors.bgAccent else Color.Transparent)
                            .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = tool.icon,
                            contentDescription = tool.title,
                            tint = if (isSelected) colors.accent else if (isActive) colors.textPrimary else colors.textSecondary,
                            modifier = Modifier.size(21.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = tool.title,
                            color = if (isSelected) colors.accent else if (isActive) colors.textPrimary else colors.textSecondary,
                            fontSize = 10.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Box(
                            modifier = Modifier
                                .size(4.dp)
                                .background(if (isActive) colors.accent else Color.Transparent, shape = CircleShape)
                        )
                    }
                }
            }

            com.flowcut.app.ui.EditorSheetBottomBar(
                title = "Adjust",
                onLeadingClick = handleClose,
                onConfirm = handleDone,
                leadingExtra = {
                    com.flowcut.app.ui.EditorSheetToggleChip(
                        label = "Reset",
                        selected = false,
                        onClick = {
                            val currentVal = FilterLogic.getToolValue(currentAdjust, selectedTool)
                            val newAdjust = if (kotlin.math.abs(currentVal) > 0.001f) {
                                FilterLogic.withToolValue(currentAdjust, selectedTool, 0f)
                            } else ClipColorAdjust.DEFAULT
                            currentAdjust = newAdjust
                            onApplyLive(newAdjust, isApplyToAll)
                        }
                    )
                },
                trailingExtra = {
                    com.flowcut.app.ui.EditorSheetToggleChip(
                        label = "All",
                        icon = Icons.Default.DoneAll,
                        selected = isApplyToAll,
                        onClick = {
                            isApplyToAll = !isApplyToAll
                            onApplyLive(currentAdjust, isApplyToAll)
                        }
                    )
                }
            )
        }
    }
}
