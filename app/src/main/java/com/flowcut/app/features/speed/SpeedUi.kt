/**
 * Feature:     speed
 * File role:   ui
 * Responsible: Bottom sheet UI for linear speed adjustments and Curve Speed (Speed Ramps)
 * Depends on:  core/timeline, core/model, core/time, shared, features/speed/SpeedLogic
 * Used by:     Index, ui
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.speed

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.SpeedCurvePoint
import com.flowcut.app.core.time.SpeedCurvePreset
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.model.Project
import com.flowcut.app.shared.TimeFormatters
import com.flowcut.app.ui.EditorBottomSheet
import com.flowcut.app.ui.EditorSheetSize
import com.flowcut.app.ui.FlowCutSlider
import com.flowcut.app.ui.FlowCutTheme
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

private enum class SpeedSheetTab {
    NORMAL,
    CURVE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeedSheetUi(
    clipIndex: Int,
    snapshotHolder: SnapshotHolder,
    onWakePreview: () -> Unit = {},
    getClipSpeed: (clipId: String) -> Float,
    getMaxSpeedForClip: (clipIndex: Int) -> Float,
    onSetLiveSpeed: (clipIndex: Int, speed: Float) -> Unit,
    onCommitSingleSpeed: (clipIndex: Int, speed: Float, initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    onCommitApplyAllSpeed: (speed: Float, initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    onRevertSpeed: (initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    initialProject: Project,
    initialTimeMaps: Map<String, TimeMap>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    getClipSpeedCurve: (clipId: String) -> SpeedCurve? = { null },
    onSetLiveSpeedCurve: (clipIndex: Int, curve: SpeedCurve?) -> Unit = { _, _ -> },
    onCommitSpeedCurve: (
        clipIndex: Int,
        curve: SpeedCurve?,
        initialProject: Project,
        initialTimeMaps: Map<String, TimeMap>,
        initialSpeedCurves: Map<String, SpeedCurve>
    ) -> Unit = { _, _, _, _, _ -> },
    initialSpeedCurves: Map<String, SpeedCurve> = emptyMap()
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
    val sourceInUs = remember(clipId, initialMap) { initialMap?.inUs ?: 0L }
    val sourceOutUs = remember(clipId, initialMap) {
        val m = initialMap
        if (m != null && m.outUs > m.inUs) m.outUs else sourceInUs + (initialClipDurationMs * 1000L)
    }
    val sourceSpanUs = remember(sourceInUs, sourceOutUs) { (sourceOutUs - sourceInUs).coerceAtLeast(1L) }

    val originalSpeed = remember(clipId) { getClipSpeed(clipId) }
    val originalCurve = remember(clipId) { getClipSpeedCurve(clipId)?.takeIf { it.isNonTrivial() } }
    val maxSpeed = remember(clipId) { getMaxSpeedForClip(clipIndex) }

    var activeTab by remember(clipId) {
        mutableStateOf(if (originalCurve != null && !isFreezeClip) SpeedSheetTab.CURVE else SpeedSheetTab.NORMAL)
    }
    var currentSpeed by remember(clipId) { mutableFloatStateOf(originalSpeed) }
    var currentCurve by remember(clipId) {
        mutableStateOf(originalCurve ?: SpeedCurvePreset.NONE.toCurve())
    }
    var selectedPointIndex by remember(clipId) { mutableIntStateOf(0) }
    var isApplyToAll by remember { mutableStateOf(false) }
    var isCommitted by remember { mutableStateOf(false) }

    // Reactive resulting duration computed deterministically from either normal speed or curve integral
    val resultingDurationMs = when {
        isFreezeClip -> initialClipDurationMs
        activeTab == SpeedSheetTab.CURVE && currentCurve.isNonTrivial() -> {
            maxOf(200L, usToMs(currentCurve.computeTimelineDurationUs(sourceInUs, sourceOutUs)))
        }
        activeTab == SpeedSheetTab.CURVE -> {
            maxOf(200L, usToMs(sourceSpanUs))
        }
        else -> SpeedLogic.computeResultingDurationMs(sourceSpanUs, currentSpeed)
    }

    fun applyLiveSpeed(targetSpeed: Float) {
        if (isFreezeClip) return
        val clamped = targetSpeed.coerceIn(SpeedLogic.MIN_SPEED, maxSpeed)
        if (abs(clamped - currentSpeed) < 0.004f && !currentCurve.isNonTrivial()) return
        currentSpeed = clamped
        currentCurve = SpeedCurvePreset.NONE.toCurve()
        onSetLiveSpeed(clipIndex, clamped)
        onWakePreview()
    }

    fun applyLiveCurve(nextCurve: SpeedCurve) {
        if (isFreezeClip) return
        val normalized = nextCurve.copy(points = nextCurve.normalizedPoints())
        currentCurve = normalized
        if (normalized.isNonTrivial()) {
            onSetLiveSpeedCurve(clipIndex, normalized)
        } else {
            currentSpeed = 1.0f
            onSetLiveSpeedCurve(clipIndex, null)
        }
        onWakePreview()
    }

    val handleClose = {
        if (!isCommitted) {
            onRevertSpeed(initialProject, initialTimeMaps)
            onWakePreview()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        if (!isFreezeClip || isApplyToAll) {
            if (activeTab == SpeedSheetTab.CURVE && !isFreezeClip) {
                val commitCurve = currentCurve.takeIf { it.isNonTrivial() }
                onCommitSpeedCurve(clipIndex, commitCurve, initialProject, initialTimeMaps, initialSpeedCurves)
            } else if (isApplyToAll) {
                onCommitApplyAllSpeed(currentSpeed, initialProject, initialTimeMaps)
            } else {
                onCommitSingleSpeed(clipIndex, currentSpeed, initialProject, initialTimeMaps)
            }
            onWakePreview()
        }
        onDismiss()
    }

    BackHandler(enabled = true) { handleClose() }

    DisposableEffect(clipId) {
        onDispose {
            if (!isCommitted) {
                onRevertSpeed(initialProject, initialTimeMaps)
                onWakePreview()
            }
        }
    }

    val speedBadge = when {
        isStillClip -> "Still"
        isFreezeClip -> "Freeze"
        activeTab == SpeedSheetTab.CURVE -> {
            val presetLabel = SpeedCurvePreset.fromId(currentCurve.presetId).displayName
            "$presetLabel · ${TimeFormatters.formatDurationMs(resultingDurationMs)}"
        }
        else -> "${TimeFormatters.formatSpeed(currentSpeed)}x · ${TimeFormatters.formatDurationMs(resultingDurationMs)}"
    }

    EditorBottomSheet(
        size = if (activeTab == SpeedSheetTab.CURVE) EditorSheetSize.LARGE else EditorSheetSize.COMPACT,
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
            // Segmented Normal | Curve Tab Toggle (shown for video clips)
            if (!isFreezeClip) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.surface2)
                        .border(0.75.dp, colors.border, RoundedCornerShape(10.dp))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    SpeedModeTabChip(
                        label = "Normal",
                        selected = activeTab == SpeedSheetTab.NORMAL,
                        onClick = {
                            if (activeTab != SpeedSheetTab.NORMAL) {
                                activeTab = SpeedSheetTab.NORMAL
                                applyLiveSpeed(currentSpeed)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    SpeedModeTabChip(
                        label = "Curve",
                        selected = activeTab == SpeedSheetTab.CURVE,
                        onClick = {
                            if (activeTab != SpeedSheetTab.CURVE) {
                                isApplyToAll = false
                                activeTab = SpeedSheetTab.CURVE
                                if (currentCurve.isNonTrivial()) {
                                    applyLiveCurve(currentCurve)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (isFreezeClip && !isApplyToAll) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isStillClip) {
                            "Still photo and color clips use trim handles to adjust duration. Tap All to adjust video clips."
                        } else {
                            "Freeze frame clip duration is fixed. Select a normal video clip or tap All to adjust other clips."
                        },
                        color = colors.textSecondary,
                        fontSize = 12.5.sp
                    )
                }
            } else if (activeTab == SpeedSheetTab.CURVE) {
                // Curve Speed Presets Row: None + 6 Pro Ramps + Custom
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val presets = listOf(
                        SpeedCurvePreset.NONE,
                        SpeedCurvePreset.MONTAGE,
                        SpeedCurvePreset.HERO,
                        SpeedCurvePreset.BULLET,
                        SpeedCurvePreset.JUMP_CUT,
                        SpeedCurvePreset.FLASH_IN,
                        SpeedCurvePreset.FLASH_OUT,
                        SpeedCurvePreset.CUSTOM
                    )
                    presets.forEach { preset ->
                        val isSelected = currentCurve.presetId == preset.id
                        Box(
                            modifier = Modifier
                                .height(30.dp)
                                .clip(com.flowcut.app.ui.FlowCutShapes.Control)
                                .then(
                                    if (isSelected) {
                                        Modifier.background(colors.accentGradient)
                                    } else {
                                        Modifier.background(colors.surface2)
                                    }
                                )
                                .border(
                                    0.75.dp,
                                    if (isSelected) colors.accent else colors.border,
                                    com.flowcut.app.ui.FlowCutShapes.Control
                                )
                                .clickable {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val next = if (preset == SpeedCurvePreset.CUSTOM && currentCurve.isNonTrivial()) {
                                        currentCurve.copy(presetId = SpeedCurvePreset.CUSTOM.id)
                                    } else {
                                        preset.toCurve()
                                    }
                                    selectedPointIndex = (next.points.size / 2).coerceIn(0, next.points.lastIndex)
                                    applyLiveCurve(next)
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = preset.displayName,
                                color = if (isSelected) colors.onAccent else colors.textPrimary,
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }

                // Interactive Draggable Speed Ramp Graph (0.1x to 8.0x)
                val normalizedPts = remember(currentCurve) { currentCurve.normalizedPoints() }
                val safeSelIdx = selectedPointIndex.coerceIn(0, (normalizedPts.size - 1).coerceAtLeast(0))
                val selectedPoint = normalizedPts.getOrNull(safeSelIdx)

                SpeedCurveGraphCanvas(
                    curve = currentCurve,
                    selectedPointIndex = safeSelIdx,
                    onSelectPoint = { idx -> selectedPointIndex = idx },
                    onUpdateCurve = { updatedCurve, newIdx ->
                        selectedPointIndex = newIdx
                        applyLiveCurve(updatedCurve)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(148.dp)
                )

                // Point Info + Add / Delete Point Controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val ptLabel = if (selectedPoint != null) {
                        val pct = (selectedPoint.normPos * 100f).roundToInt()
                        "Point ${safeSelIdx + 1}/${normalizedPts.size} · ${TimeFormatters.formatSpeed(selectedPoint.speed)}x @ $pct%"
                    } else {
                        "Drag points to shape speed ramp"
                    }
                    Text(
                        text = ptLabel,
                        color = colors.textSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val canAddPoint = normalizedPts.size < 9
                        Box(
                            modifier = Modifier
                                .height(26.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (canAddPoint) colors.surface2 else colors.surface2.copy(alpha = 0.4f))
                                .border(0.75.dp, colors.border, RoundedCornerShape(6.dp))
                                .clickable(enabled = canAddPoint) {
                                    // Insert midpoint between selected point and its right (or left) neighbor
                                    val idxA = if (safeSelIdx < normalizedPts.lastIndex) safeSelIdx else safeSelIdx - 1
                                    val idxB = idxA + 1
                                    if (idxA in normalizedPts.indices && idxB in normalizedPts.indices) {
                                        val midU = (normalizedPts[idxA].normPos + normalizedPts[idxB].normPos) * 0.5f
                                        val midSpd = currentCurve.evaluateSpeedAt(midU)
                                        val nextList = normalizedPts.toMutableList()
                                        nextList.add(idxB, SpeedCurvePoint(midU, midSpd))
                                        selectedPointIndex = idxB
                                        applyLiveCurve(SpeedCurve(SpeedCurvePreset.CUSTOM.id, nextList))
                                    }
                                }
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Add,
                                    contentDescription = "Add Point",
                                    tint = if (canAddPoint) colors.textPrimary else colors.textSecondary.copy(alpha = 0.4f),
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "Point",
                                    color = if (canAddPoint) colors.textPrimary else colors.textSecondary.copy(alpha = 0.4f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }

                        val canDeletePoint = normalizedPts.size > 2 && safeSelIdx > 0 && safeSelIdx < normalizedPts.lastIndex
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (canDeletePoint) colors.surface2 else colors.surface2.copy(alpha = 0.4f))
                                .border(0.75.dp, colors.border, RoundedCornerShape(6.dp))
                                .clickable(enabled = canDeletePoint) {
                                    val nextList = normalizedPts.toMutableList()
                                    nextList.removeAt(safeSelIdx)
                                    selectedPointIndex = (safeSelIdx - 1).coerceAtLeast(0)
                                    applyLiveCurve(SpeedCurve(SpeedCurvePreset.CUSTOM.id, nextList))
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Remove Point",
                                tint = if (canDeletePoint) colors.textPrimary else colors.textSecondary.copy(alpha = 0.35f),
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            } else {
                // Normal Linear Speed Presets + Slider
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SpeedLogic.PRESET_SPEEDS.forEach { preset ->
                        val isSelected = abs(currentSpeed - preset) < 0.025f
                        val isEnabled = preset <= maxSpeed + 0.02f
                        val label = if (preset == preset.toInt().toFloat()) "${preset.toInt()}x" else "${preset}x"

                        Box(
                            modifier = Modifier
                                .height(30.dp)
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
                                .border(
                                    0.75.dp,
                                    if (isSelected) colors.accent else colors.border,
                                    com.flowcut.app.ui.FlowCutShapes.Control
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
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = when {
                                    isSelected -> colors.onAccent
                                    isEnabled -> colors.textPrimary
                                    else -> colors.textSecondary.copy(alpha = 0.5f)
                                },
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }

                Column(modifier = Modifier.fillMaxWidth()) {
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

            // Bottom Action Bar (Close ✕ + Reset | Speed [badge] | All (Normal) + Done ✓)
            com.flowcut.app.ui.EditorSheetBottomBar(
                title = if (activeTab == SpeedSheetTab.CURVE) "Curve Speed" else "Speed",
                badgeText = speedBadge,
                onLeadingClick = handleClose,
                onConfirm = handleDone,
                leadingExtra = {
                    IconButton(
                        enabled = !isFreezeClip,
                        onClick = {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (activeTab == SpeedSheetTab.CURVE) {
                                selectedPointIndex = 0
                                applyLiveCurve(SpeedCurvePreset.NONE.toCurve())
                            } else {
                                applyLiveSpeed(1.0f.coerceAtMost(maxSpeed))
                            }
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.RestartAlt,
                            contentDescription = "Reset to 1.0x",
                            tint = if (!isFreezeClip) colors.textSecondary else colors.textSecondary.copy(alpha = 0.35f),
                            modifier = Modifier.size(19.dp)
                        )
                    }
                },
                trailingExtra = {
                    if (activeTab == SpeedSheetTab.NORMAL) {
                        com.flowcut.app.ui.EditorSheetToggleChip(
                            label = "All",
                            icon = Icons.Default.DoneAll,
                            selected = isApplyToAll,
                            onClick = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                isApplyToAll = !isApplyToAll
                            }
                        )
                    }
                }
            )
        }
    }
}

@Composable
private fun SpeedModeTabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    Box(
        modifier = modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(7.dp))
            .then(
                if (selected) Modifier.background(colors.accentGradient)
                else Modifier.background(Color.Transparent)
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) colors.onAccent else colors.textSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
    }
}

/**
 * Logarithmic Y mapping so slow-motion (`0.1x..1.0x`) and fast-motion (`1.0x..8.0x`)
 * both get generous vertical dragging precision with `1.0x` cleanly centered.
 */
private fun speedToGraphFraction(speed: Float): Float {
    val s = speed.coerceIn(SpeedCurvePoint.MIN_CURVE_SPEED, SpeedCurvePoint.MAX_CURVE_SPEED)
    return if (s <= 1.0f) {
        // Map 0.1x..1.0x -> 0.0..0.46 (log scale)
        val norm = (ln(s.toDouble() / 0.1) / ln(10.0)).toFloat().coerceIn(0f, 1f)
        norm * 0.46f
    } else {
        // Map 1.0x..8.0x -> 0.46..1.0 (log scale)
        val norm = (ln(s.toDouble()) / ln(8.0)).toFloat().coerceIn(0f, 1f)
        0.46f + norm * 0.54f
    }
}

private fun graphFractionToSpeed(frac: Float): Float {
    val f = frac.coerceIn(0f, 1f)
    val raw = if (f <= 0.46f) {
        val norm = (f / 0.46f).toDouble()
        (0.1 * 10.0.pow(norm)).toFloat()
    } else {
        val norm = ((f - 0.46f) / 0.54f).toDouble()
        (8.0.pow(norm)).toFloat()
    }
    // Soft magnetic snap near 1.0x
    val snapped = if (abs(raw - 1.0f) < 0.06f) 1.0f else raw
    return ((snapped * 20f).roundToInt() / 20f).coerceIn(
        SpeedCurvePoint.MIN_CURVE_SPEED,
        SpeedCurvePoint.MAX_CURVE_SPEED
    )
}

@Composable
private fun SpeedCurveGraphCanvas(
    curve: SpeedCurve,
    selectedPointIndex: Int,
    onSelectPoint: (Int) -> Unit,
    onUpdateCurve: (SpeedCurve, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val currentCurve by rememberUpdatedState(curve)
    val currentOnSelect by rememberUpdatedState(onSelectPoint)
    val currentOnUpdate by rememberUpdatedState(onUpdateCurve)
    val strokePath = remember { Path() }
    val fillPath = remember { Path() }
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surface2)
            .border(0.75.dp, colors.border, RoundedCornerShape(10.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    val padH = 18.dp.toPx()
                    val padV = 14.dp.toPx()
                    val hitRadius = 30.dp.toPx()

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        val plotW = (w - padH * 2f).coerceAtLeast(1f)
                        val plotH = (h - padV * 2f).coerceAtLeast(1f)

                        val pts = currentCurve.normalizedPoints()
                        var activeIdx = -1
                        var bestDist = Float.MAX_VALUE
                        for (i in pts.indices) {
                            val px = padH + pts[i].normPos * plotW
                            val py = padV + (1f - speedToGraphFraction(pts[i].speed)) * plotH
                            val d = sqrt((down.position.x - px) * (down.position.x - px) + (down.position.y - py) * (down.position.y - py))
                            if (d <= hitRadius && d < bestDist) {
                                bestDist = d
                                activeIdx = i
                            }
                        }

                        if (activeIdx < 0) return@awaitEachGesture
                        down.consume()
                        currentOnSelect(activeIdx)

                        var workingPts = pts.toMutableList()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()

                            val normY = (1f - ((change.position.y - padV) / plotH)).coerceIn(0f, 1f)
                            val newSpeed = graphFractionToSpeed(normY)

                            val newNormX = when {
                                activeIdx == 0 -> 0f
                                activeIdx == workingPts.lastIndex -> 1f
                                else -> {
                                    val minX = (workingPts[activeIdx - 1].normPos + 0.05f).coerceAtMost(0.95f)
                                    val maxX = (workingPts[activeIdx + 1].normPos - 0.05f).coerceAtLeast(minX)
                                    (((change.position.x - padH) / plotW).coerceIn(minX, maxX))
                                }
                            }

                            workingPts[activeIdx] = SpeedCurvePoint(newNormX, newSpeed)
                            currentOnUpdate(
                                SpeedCurve(
                                    presetId = SpeedCurvePreset.CUSTOM.id,
                                    points = workingPts.toList()
                                ),
                                activeIdx
                            )
                        }
                    }
                }
        ) {
            val padH = 18.dp.toPx()
            val padV = 14.dp.toPx()
            val plotW = (size.width - padH * 2f).coerceAtLeast(1f)
            val plotH = (size.height - padV * 2f).coerceAtLeast(1f)

            // Reference horizontal grid lines (8x, 4x, 1x baseline, 0.5x, 0.1x)
            val refSpeeds = floatArrayOf(8.0f, 4.0f, 1.0f, 0.5f, 0.1f)
            for (spd in refSpeeds) {
                val y = padV + (1f - speedToGraphFraction(spd)) * plotH
                val isBase = abs(spd - 1.0f) < 0.01f
                drawLine(
                    color = if (isBase) Color.White.copy(alpha = 0.42f) else colors.border.copy(alpha = 0.55f),
                    start = Offset(padH, y),
                    end = Offset(size.width - padH, y),
                    strokeWidth = if (isBase) 1.2.dp.toPx() else 0.7.dp.toPx(),
                    pathEffect = if (isBase) dashEffect else null
                )
            }

            // Sample smooth evaluated curve across 64 pixels
            val samples = 64
            strokePath.rewind()
            fillPath.rewind()
            val baseY = padV + (1f - speedToGraphFraction(1.0f)) * plotH
            for (i in 0..samples) {
                val u = i.toFloat() / samples.toFloat()
                val spd = curve.evaluateSpeedAt(u)
                val x = padH + u * plotW
                val y = padV + (1f - speedToGraphFraction(spd)) * plotH
                if (i == 0) {
                    strokePath.moveTo(x, y)
                    fillPath.moveTo(x, baseY)
                    fillPath.lineTo(x, y)
                } else {
                    strokePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(padH + plotW, baseY)
            fillPath.close()

            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        colors.accent.copy(alpha = 0.28f),
                        colors.accent.copy(alpha = 0.04f)
                    ),
                    startY = padV,
                    endY = padV + plotH
                )
            )
            drawPath(
                path = strokePath,
                color = colors.accent,
                style = Stroke(
                    width = 2.4.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )

            // Draw draggable control points
            val pts = curve.normalizedPoints()
            for (i in pts.indices) {
                val pt = pts[i]
                val cx = padH + pt.normPos * plotW
                val cy = padV + (1f - speedToGraphFraction(pt.speed)) * plotH
                val isSel = i == selectedPointIndex
                val outerR = if (isSel) 8.5.dp.toPx() else 6.dp.toPx()
                val innerR = if (isSel) 5.dp.toPx() else 3.5.dp.toPx()

                if (isSel) {
                    drawCircle(
                        color = colors.accent.copy(alpha = 0.28f),
                        radius = outerR * 1.45f,
                        center = Offset(cx, cy)
                    )
                }
                drawCircle(
                    color = Color.White,
                    radius = outerR,
                    center = Offset(cx, cy)
                )
                drawCircle(
                    color = if (isSel) colors.accent else colors.surface1,
                    radius = innerR,
                    center = Offset(cx, cy)
                )
            }
        }

        // Subtle speed axis labels on the left margin
        Text(
            text = "8x",
            color = colors.textSecondary.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 4.dp, top = 4.dp)
        )
        Text(
            text = "1x",
            color = Color.White.copy(alpha = 0.75f),
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 4.dp)
        )
        Text(
            text = "0.1x",
            color = colors.textSecondary.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 4.dp, bottom = 4.dp)
        )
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
