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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.ui.EditorBottomSheet
import com.flowcut.app.ui.EditorSheetSize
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

    val originalClipVolume = remember(clip.id) { getClipVolume(clip.id) }
    val originalAllVolumes = remember {
        currentSnapshot.project.clips.associate { it.id to getClipVolume(it.id) }
    }
    val initialPreMuteVolume = remember(clip.id) {
        if (originalClipVolume > 0.0001f) originalClipVolume else getPreMuteVolume(clip.id).takeIf { it > 0.0001f } ?: 1.0f
    }

    var sliderVolume by remember(clip.id) { mutableFloatStateOf(originalClipVolume) }
    var lastNonZeroVolume by remember(clip.id) { mutableFloatStateOf(initialPreMuteVolume) }
    var isApplyToAll by remember { mutableStateOf(false) }
    var isCommitted by remember { mutableStateOf(false) }

    fun applyLive(vol: Float, toAll: Boolean) {
        if (toAll) {
            for (c in snapshotHolder.current.project.clips) {
                onSetLiveVolume(c.id, vol)
            }
            com.flowcut.app.audio.ClipAudioContributor.isMainTrackMuted = (vol <= 0.0001f)
        } else {
            for ((id, origVol) in originalAllVolumes) {
                if (id == clip.id) onSetLiveVolume(id, vol) else onSetLiveVolume(id, origVol)
            }
            val anyUnmuted = vol > 0.0001f || originalAllVolumes.any { it.key != clip.id && it.value > 0.0001f }
            com.flowcut.app.audio.ClipAudioContributor.isMainTrackMuted = !anyUnmuted
        }
    }

    val handleClose = {
        if (!isCommitted) {
            for ((id, origVol) in originalAllVolumes) {
                onSetLiveVolume(id, origVol)
            }
            val origAllMuted = originalAllVolumes.isNotEmpty() && originalAllVolumes.values.all { it <= 0.0001f }
            com.flowcut.app.audio.ClipAudioContributor.isMainTrackMuted = origAllMuted
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        if (isApplyToAll) onCommitApplyAllVolume(sliderVolume) else onCommitSingleVolume(clipIndex, sliderVolume)
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                for ((id, origVol) in originalAllVolumes) {
                    onSetLiveVolume(id, origVol)
                }
                val origAllMuted = originalAllVolumes.isNotEmpty() && originalAllVolumes.values.all { it <= 0.0001f }
                com.flowcut.app.audio.ClipAudioContributor.isMainTrackMuted = origAllMuted
            }
        }
    }

    val percentageInt = AudioLogic.volumeToPercentage(sliderVolume)
    val isClipMuted = sliderVolume <= 0.0001f

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(top = 8.dp, bottom = 12.dp, start = 16.dp, end = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(44.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(onClick = handleClose, modifier = Modifier.size(36.dp)) {
                    Icon(imageVector = Icons.Default.Close, contentDescription = "Discard volume and close", tint = colors.textPrimary, modifier = Modifier.size(22.dp))
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = "Volume", color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(text = "$percentageInt%", color = colors.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }

                IconButton(onClick = handleDone, modifier = Modifier.size(36.dp)) {
                    Icon(imageVector = Icons.Default.Check, contentDescription = "Commit volume", tint = colors.accent, modifier = Modifier.size(22.dp))
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center
            ) {
                FlowCutSlider(
                    value = sliderVolume,
                    onValueChange = { newVal ->
                        sliderVolume = newVal
                        if (newVal > 0.0001f) lastNonZeroVolume = newVal
                        applyLive(newVal, isApplyToAll)
                    },
                    valueRange = 0f..2.0f,
                    valueLabel = "$percentageInt%",
                    modifier = Modifier.fillMaxWidth()
                )

                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(text = "0%", color = colors.textSecondary, fontSize = 11.sp)
                    Text(text = "100%", color = if (percentageInt == 100) colors.accent else colors.textSecondary, fontSize = 11.sp, fontWeight = if (percentageInt == 100) FontWeight.Bold else FontWeight.Normal)
                    Text(text = "200%", color = colors.textSecondary, fontSize = 11.sp)
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        modifier = Modifier
                            .weight(1f).height(40.dp).clip(com.flowcut.app.ui.FlowCutShapes.Control)
                            .background(if (isClipMuted) colors.surface2 else colors.surface0)
                            .border(width = 1.dp, color = if (isClipMuted) colors.danger else colors.border, shape = com.flowcut.app.ui.FlowCutShapes.Control)
                            .clickable {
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
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                            Icon(imageVector = if (isClipMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp, contentDescription = if (isClipMuted) "Unmute" else "Mute", tint = if (isClipMuted) colors.danger else colors.textPrimary, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = if (isClipMuted) "Unmute" else "Mute", color = if (isClipMuted) colors.danger else colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f).height(40.dp).clip(com.flowcut.app.ui.FlowCutShapes.Control)
                            .background(if (isApplyToAll) colors.accent.copy(alpha = 0.15f) else colors.surface0)
                            .border(width = 1.dp, color = if (isApplyToAll) colors.accent else colors.border, shape = com.flowcut.app.ui.FlowCutShapes.Control)
                            .clickable {
                                isApplyToAll = !isApplyToAll
                                applyLive(sliderVolume, isApplyToAll)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                            Icon(imageVector = Icons.Default.DoneAll, contentDescription = "Apply to All", tint = if (isApplyToAll) colors.accent else colors.textPrimary, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = "Apply to All", color = if (isApplyToAll) colors.accent else colors.textPrimary, fontSize = 13.sp, fontWeight = if (isApplyToAll) FontWeight.SemiBold else FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }
}
