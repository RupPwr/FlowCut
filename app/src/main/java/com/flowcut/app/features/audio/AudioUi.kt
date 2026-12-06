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
