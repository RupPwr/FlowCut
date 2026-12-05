/**
 * Feature:     speed
 * File role:   ui
 * Responsible: Bottom sheet UI for speed adjustments, presets, and continuous slider
 * Depends on:  core/timeline, core/model, engine/preview, shared, features/speed/SpeedLogic
 * Used by:     Index, ui
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.speed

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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.model.Project
import com.flowcut.app.shared.TimeFormatters
import com.flowcut.app.ui.EditorBottomSheet
import com.flowcut.app.ui.EditorSheetSize
import com.flowcut.app.ui.FlowCutSlider
import com.flowcut.app.ui.FlowCutTheme
import kotlin.math.abs

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeedSheetUi(
    clipIndex: Int,
    snapshotHolder: SnapshotHolder,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    getClipSpeed: (clipId: String) -> Float,
    getMaxSpeedForClip: (clipIndex: Int) -> Float,
    onSetLiveSpeed: (clipIndex: Int, speed: Float) -> Unit,
    onCommitSingleSpeed: (clipIndex: Int, speed: Float, initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    onCommitApplyAllSpeed: (speed: Float, initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    onRevertSpeed: (initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    initialProject: Project,
    initialTimeMaps: Map<String, TimeMap>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val hapticFeedback = LocalHapticFeedback.current

    val legacyClip = initialProject.clips.getOrNull(clipIndex)
    val coreClip = if (legacyClip == null) snapshotHolder.current.project.clips.getOrNull(clipIndex) else null
    val clipId = legacyClip?.id ?: coreClip?.id
    if (clipId == null) {
        LaunchedEffect(clipIndex) {
            onDismiss()
        }
        return
    }
    val initialClipDurationMs = legacyClip?.durationMs ?: coreClip?.durationMs ?: 0L

    val initialMap = remember(clipId, initialTimeMaps) { initialTimeMaps[clipId] }
    val isStillClip = legacyClip?.isStill == true || coreClip?.isStill == true
    val isFreezeClip = remember(clipId, initialMap, isStillClip) { isStillClip || SpeedLogic.isFreezeTimeMap(initialMap) }
    val sourceSpanUs = remember(clipId, initialMap) {
        val m = initialMap
        if (m != null && m.outUs > m.inUs) {
            m.outUs - m.inUs
        } else {
            initialClipDurationMs * 1000L
        }
    }
    val originalSpeed = remember(clipId) { getClipSpeed(clipId) }
    val maxSpeed = remember(clipId) { getMaxSpeedForClip(clipIndex) }

    var currentSpeed by remember(clipId) { mutableFloatStateOf(originalSpeed) }
    var isApplyToAll by remember { mutableStateOf(false) }
    var isCommitted by remember { mutableStateOf(false) }

    // Reactive resulting duration computed deterministically from sourceSpanUs + currentSpeed
    val resultingDurationMs = if (isFreezeClip) {
        initialClipDurationMs
    } else {
        SpeedLogic.computeResultingDurationMs(sourceSpanUs, currentSpeed)
    }

    fun applyLiveSpeed(targetSpeed: Float) {
        if (isFreezeClip) return
        val clamped = targetSpeed.coerceIn(SpeedLogic.MIN_SPEED, maxSpeed)
        if (abs(clamped - currentSpeed) < 0.004f) return
        currentSpeed = clamped
        onSetLiveSpeed(clipIndex, clamped)
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            onRevertSpeed(initialProject, initialTimeMaps)
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        if (!isFreezeClip || isApplyToAll) {
            if (isApplyToAll) {
                onCommitApplyAllSpeed(currentSpeed, initialProject, initialTimeMaps)
            } else {
                onCommitSingleSpeed(clipIndex, currentSpeed, initialProject, initialTimeMaps)
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    BackHandler(enabled = true) { handleClose() }

    DisposableEffect(clipId) {
        onDispose {
            if (!isCommitted) {
                onRevertSpeed(initialProject, initialTimeMaps)
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp, bottom = 10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = handleClose, modifier = Modifier.size(36.dp)) {
                        Icon(imageVector = Icons.Default.Close, contentDescription = "Cancel", tint = colors.textPrimary, modifier = Modifier.size(20.dp))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "Speed", color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Surface(shape = RoundedCornerShape(6.dp), color = colors.accent.copy(alpha = 0.15f)) {
                            Text(
                                text = when {
                                    isStillClip -> "Still"
                                    isFreezeClip -> "Freeze"
                                    else -> "${TimeFormatters.formatSpeed(currentSpeed)}x"
                                },
                                color = colors.accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        Text(
                            text = "(${TimeFormatters.formatDurationMs(resultingDurationMs)})",
                            color = colors.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(
                            enabled = !isFreezeClip,
                            onClick = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                applyLiveSpeed(1.0f.coerceAtMost(maxSpeed))
                            },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.RestartAlt,
                                contentDescription = "Reset to 1.0x",
                                tint = if (!isFreezeClip) colors.textSecondary else colors.textSecondary.copy(alpha = 0.35f),
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        Box(
                            modifier = Modifier
                                .clip(com.flowcut.app.ui.FlowCutShapes.Control)
                                .background(if (isApplyToAll) colors.accent.copy(alpha = 0.2f) else colors.surface2)
                                .clickable {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                    isApplyToAll = !isApplyToAll
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                Icon(imageVector = Icons.Default.DoneAll, contentDescription = "Apply to All", tint = if (isApplyToAll) colors.accent else colors.textSecondary, modifier = Modifier.size(14.dp))
                                Text(text = "All", color = if (isApplyToAll) colors.accent else colors.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        IconButton(onClick = handleDone, modifier = Modifier.size(36.dp)) {
                            Icon(imageVector = Icons.Default.Check, contentDescription = "Done", tint = colors.accent, modifier = Modifier.size(20.dp))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                if (isFreezeClip && !isApplyToAll) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = 20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isStillClip) {
                                "Still photo and color clips use trim handles to adjust duration. Tap All to adjust video clips."
                            } else {
                                "Freeze frame clip duration is fixed. Select a normal video clip or tap All to adjust other clips."
                            },
                            color = colors.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SpeedLogic.PRESET_SPEEDS.forEach { preset ->
                            val isSelected = abs(currentSpeed - preset) < 0.025f
                            val isEnabled = preset <= maxSpeed + 0.02f
                            val label = if (preset == preset.toInt().toFloat()) "${preset.toInt()}x" else "${preset}x"

                            Box(
                                modifier = Modifier
                                    .clip(com.flowcut.app.ui.FlowCutShapes.Control)
                                    .then(
                                        if (isSelected) {
                                            Modifier.background(colors.accentGradient)
                                        } else {
                                            Modifier.background(
                                                if (isEnabled) colors.surface2 else colors.surface2.copy(alpha = 0.4f)
                                            )
                                        }
                                    )
                                    .clickable(enabled = isEnabled) {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                        val targetSpeed = preset.coerceAtMost(maxSpeed)
                                        if (isFreezeClip) {
                                            currentSpeed = targetSpeed
                                        } else {
                                            applyLiveSpeed(targetSpeed)
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    color = when {
                                        isSelected -> Color.White
                                        isEnabled -> colors.textPrimary
                                        else -> colors.textSecondary.copy(alpha = 0.5f)
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SpeedNudgeButton(
                                symbol = "−",
                                enabled = currentSpeed > SpeedLogic.MIN_SPEED + 0.005f,
                                onClick = {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val next = SpeedLogic.nudgeSpeed(currentSpeed, -1, maxSpeed)
                                    if (isFreezeClip) currentSpeed = next else applyLiveSpeed(next)
                                }
                            )

                            FlowCutSlider(
                                value = SpeedLogic.speedToSlider(currentSpeed),
                                onValueChange = { sliderPos ->
                                    val newSpeed = SpeedLogic.sliderToSpeed(sliderPos, maxSpeed)
                                    if (abs(newSpeed - currentSpeed) >= 0.005f) {
                                        if (abs(newSpeed - 1.0f) < 0.005f) {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                        } else {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                        if (isFreezeClip) {
                                            currentSpeed = newSpeed
                                        } else {
                                            applyLiveSpeed(newSpeed)
                                        }
                                    }
                                },
                                valueRange = 0.0f..1.0f,
                                valueLabel = "${TimeFormatters.formatSpeed(currentSpeed)}x",
                                modifier = Modifier.weight(1f)
                            )

                            SpeedNudgeButton(
                                symbol = "+",
                                enabled = currentSpeed < maxSpeed - 0.005f,
                                onClick = {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val next = SpeedLogic.nudgeSpeed(currentSpeed, +1, maxSpeed)
                                    if (isFreezeClip) currentSpeed = next else applyLiveSpeed(next)
                                }
                            )
                        }

                        // Accurately positioned tick labels matching SpeedLogic.speedToSlider curve
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 36.dp)
                                .height(16.dp)
                        ) {
                            val trackW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                            SpeedLogic.SLIDER_TICK_MARKS.forEach { (tickSpeed, label) ->
                                val frac = SpeedLogic.speedToSlider(tickSpeed)
                                val isNearTick = abs(currentSpeed - tickSpeed) < 0.06f
                                val approxLabelHalfPx = when {
                                    frac <= 0.02f -> 0
                                    frac >= 0.98f -> 26
                                    else -> 12
                                }
                                val xPx = (frac * trackW).roundToInt() - approxLabelHalfPx
                                Text(
                                    text = label,
                                    fontSize = 10.sp,
                                    color = if (isNearTick) colors.accent else colors.textSecondary,
                                    fontWeight = if (isNearTick) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier.offset {
                                        IntOffset(xPx.coerceIn(0, (trackW.toInt() - 24).coerceAtLeast(0)), 0)
                                    }
                                )
                            }
                        }
                    }
                }
        }
    }
}

@Composable
private fun SpeedNudgeButton(
    symbol: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(shape)
            .background(if (enabled) colors.surface2 else colors.surface2.copy(alpha = 0.4f))
            .border(0.75.dp, colors.border, shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = symbol,
            color = if (enabled) colors.textPrimary else colors.textSecondary.copy(alpha = 0.4f),
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
