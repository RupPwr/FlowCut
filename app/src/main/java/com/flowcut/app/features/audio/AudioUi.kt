/**
 * Feature:     audio
 * File role:   ui
 * Responsible: Bottom sheet UI for volume adjustments, mute toggles, and apply-to-all
 * Depends on:  core/timeline, shared, features/audio/AudioLogic
 * Used by:     Index, ui
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.audio

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.AudioVolumeKeyframeMath
import com.flowcut.app.ui.EditorBottomSheet
import com.flowcut.app.ui.EditorSheetSize
import com.flowcut.app.ui.FlowCutShapes
import com.flowcut.app.ui.FlowCutSlider
import com.flowcut.app.ui.FlowCutTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VolumeSheetUi(
    clipIndex: Int,
    snapshotHolder: SnapshotHolder,
    getClipVolume: (clipId: String) -> Float,
    getPreMuteVolume: (clipId: String) -> Float = { 1.0f },
    onSetLiveVolume: (clipId: String, volume: Float) -> Unit,
    onCommitSingleVolume: (clipIndex: Int, volume: Float) -> Unit,
    onCommitApplyAllVolume: (volume: Float) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    volumeKeyframes: List<AudioVolumeKeyframe> = emptyList(),
    currentLocalMs: Long = 0L,
    onSetLiveVolumeAt: ((volume: Float, localMs: Long?) -> Unit)? = null,
    onToggleVolumeKeyframe: ((localMs: Long) -> Boolean)? = null,
    onJumpToLocalMs: ((localMs: Long) -> Unit)? = null,
    onCommitVolumeSession: ((finalVolume: Float) -> Unit)? = null,
    onCancelVolumeSession: ((originalVolume: Float, originalKeyframes: List<AudioVolumeKeyframe>) -> Unit)? = null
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

    val originalClipVolume = remember(clip.id) { getClipVolume(clip.id) }
    val originalKeyframes = remember(clip.id) { volumeKeyframes.toList() }
    val originalAllVolumes = remember {
        currentSnapshot.project.clips.associate { it.id to getClipVolume(it.id) }
    }
    val initialPreMuteVolume = remember(clip.id) {
        if (originalClipVolume > 0.0001f) originalClipVolume else getPreMuteVolume(clip.id).takeIf { it > 0.0001f } ?: 1.0f
    }

    val evaluatedVolume = remember(clip.id, volumeKeyframes, currentLocalMs) {
        if (volumeKeyframes.isNotEmpty()) {
            AudioVolumeKeyframeMath.evaluateVolume(volumeKeyframes, currentLocalMs * 1000L, getClipVolume(clip.id))
        } else {
            getClipVolume(clip.id)
        }
    }

    var sliderVolume by remember(clip.id) { mutableFloatStateOf(evaluatedVolume) }
    LaunchedEffect(evaluatedVolume, volumeKeyframes.size, currentLocalMs) {
        if (volumeKeyframes.isNotEmpty()) {
            sliderVolume = evaluatedVolume
        }
    }
    var lastNonZeroVolume by remember(clip.id) { mutableFloatStateOf(initialPreMuteVolume) }
    var isApplyToAll by remember { mutableStateOf(false) }
    var isCommitted by remember { mutableStateOf(false) }

    fun applyLive(vol: Float, toAll: Boolean) {
        if (toAll) {
            for (c in snapshotHolder.current.project.clips) {
                onSetLiveVolume(c.id, vol)
            }
            com.flowcut.app.engine.RenderStateStore.isMainTrackMuted = (vol <= 0.0001f)
        } else if (onSetLiveVolumeAt != null && volumeKeyframes.isNotEmpty()) {
            onSetLiveVolumeAt(vol, currentLocalMs)
        } else {
            for ((id, origVol) in originalAllVolumes) {
                if (id == clip.id) onSetLiveVolume(id, vol) else onSetLiveVolume(id, origVol)
            }
            val anyUnmuted = vol > 0.0001f || originalAllVolumes.any { it.key != clip.id && it.value > 0.0001f }
            com.flowcut.app.engine.RenderStateStore.isMainTrackMuted = !anyUnmuted
        }
    }

    fun restoreAllOnCancel() {
        for ((id, origVol) in originalAllVolumes) {
            onSetLiveVolume(id, origVol)
        }
        onCancelVolumeSession?.invoke(originalClipVolume, originalKeyframes)
        val origAllMuted = originalAllVolumes.isNotEmpty() &&
            originalAllVolumes.values.all { it <= 0.0001f } &&
            originalKeyframes.none { it.volume > 0.0001f }
        com.flowcut.app.engine.RenderStateStore.isMainTrackMuted = origAllMuted
    }

    val handleClose = {
        if (!isCommitted) {
            restoreAllOnCancel()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        if (isApplyToAll) {
            onCommitApplyAllVolume(sliderVolume)
        } else if (onCommitVolumeSession != null && (volumeKeyframes.isNotEmpty() || originalKeyframes.isNotEmpty())) {
            onCommitVolumeSession(sliderVolume)
        } else {
            onCommitSingleVolume(clipIndex, sliderVolume)
        }
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                restoreAllOnCancel()
            }
        }
    }

    val percentageInt = AudioLogic.volumeToPercentage(sliderVolume)
    val isClipMuted = sliderVolume <= 0.0001f
    val activeKfIdx = AudioVolumeKeyframeMath.findKeyframeIndexNear(volumeKeyframes, currentLocalMs)
    val prevKf = volumeKeyframes.lastOrNull { it.localTimeMs < currentLocalMs - AudioVolumeKeyframeMath.MATCH_TOLERANCE_MS }
    val nextKf = volumeKeyframes.firstOrNull { it.localTimeMs > currentLocalMs + AudioVolumeKeyframeMath.MATCH_TOLERANCE_MS }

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
            com.flowcut.app.ui.EditorSheetSliderRow(
                label = "Volume",
                value = sliderVolume,
                onValueChange = { newVal ->
                    sliderVolume = newVal
                    if (newVal > 0.0001f) lastNonZeroVolume = newVal
                    applyLive(newVal, isApplyToAll)
                },
                valueRange = 0f..2.0f,
                valueText = "$percentageInt%",
                valueWidth = 46.dp,
                accentValueText = true
            )

            if (onToggleVolumeKeyframe != null && !isApplyToAll) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(FlowCutShapes.Control)
                        .background(colors.surface2)
                        .border(0.75.dp, colors.border, FlowCutShapes.Control)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (volumeKeyframes.isNotEmpty()) {
                            "Keyframes (${volumeKeyframes.size})"
                        } else {
                            "Volume Keyframes"
                        },
                        color = colors.textSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(FlowCutShapes.Control)
                                .background(if (prevKf != null) colors.surface1 else Color.Transparent)
                                .clickable(enabled = prevKf != null) {
                                    prevKf?.let { onJumpToLocalMs?.invoke(it.localTimeMs) }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronLeft,
                                contentDescription = "Previous volume keyframe",
                                tint = if (prevKf != null) colors.textPrimary else colors.textSecondary.copy(alpha = 0.35f),
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        val isAtKf = activeKfIdx >= 0
                        Row(
                            modifier = Modifier
                                .clip(FlowCutShapes.Control)
                                .background(if (isAtKf) colors.accent.copy(alpha = 0.18f) else colors.surface1)
                                .border(
                                    width = 1.dp,
                                    color = if (isAtKf) colors.accent else colors.border,
                                    shape = FlowCutShapes.Control
                                )
                                .clickable { onToggleVolumeKeyframe(currentLocalMs) }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text(
                                text = if (isAtKf) "◆" else "◇",
                                color = if (isAtKf) colors.accent else colors.textPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (isAtKf) "Remove" else "Add",
                                color = if (isAtKf) colors.accent else colors.textPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(FlowCutShapes.Control)
                                .background(if (nextKf != null) colors.surface1 else Color.Transparent)
                                .clickable(enabled = nextKf != null) {
                                    nextKf?.let { onJumpToLocalMs?.invoke(it.localTimeMs) }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronRight,
                                contentDescription = "Next volume keyframe",
                                tint = if (nextKf != null) colors.textPrimary else colors.textSecondary.copy(alpha = 0.35f),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                com.flowcut.app.ui.EditorSheetToggleChip(
                    label = if (isClipMuted) "Unmute" else "Mute",
                    icon = if (isClipMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    selected = isClipMuted,
                    isDanger = isClipMuted,
                    onClick = {
                        if (isClipMuted) {
                            val restored = if (lastNonZeroVolume > 0.0001f) lastNonZeroVolume else 1.0f
                            sliderVolume = restored
                            applyLive(restored, isApplyToAll)
                        } else {
                            lastNonZeroVolume = sliderVolume
                            sliderVolume = 0f
                            applyLive(0f, isApplyToAll)
                        }
                    },
                    modifier = Modifier.weight(1f)
                )

                com.flowcut.app.ui.EditorSheetToggleChip(
                    label = "Apply to All",
                    icon = Icons.Default.DoneAll,
                    selected = isApplyToAll,
                    onClick = {
                        isApplyToAll = !isApplyToAll
                        applyLive(sliderVolume, isApplyToAll)
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            com.flowcut.app.ui.EditorSheetBottomBar(
                title = "Volume",
                onLeadingClick = handleClose,
                leadingContentDescription = "Discard volume and close",
                onConfirm = handleDone,
                confirmContentDescription = "Commit volume"
            )
        }
    }
}
