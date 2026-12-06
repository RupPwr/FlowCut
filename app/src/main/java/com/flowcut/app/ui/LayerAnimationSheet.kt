package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlaybackController
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.ClipAnimation
import com.flowcut.app.engine.LayerAnimPreset
import com.flowcut.app.engine.LayerAnimationEvaluator
import com.flowcut.app.engine.LayerAnimationPresets
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.PreviewRenderer
import kotlinx.coroutines.delay
import java.util.Locale

enum class LayerAnimationTargetType {
    MAIN_CLIP,
    VISUAL_OVERLAY,
    FILTER_EFFECT,
    AUDIO
}

/**
 * Pure helper mapping (targetType, tabIndex) -> canonical preset list.
 * Tab 0 = In, Tab 1 = Out, Tab 2 = Loop.
 */
internal fun animationPresetsForTarget(
    targetType: LayerAnimationTargetType,
    activeTab: Int
): List<LayerAnimPreset> = when (targetType) {
    LayerAnimationTargetType.MAIN_CLIP,
    LayerAnimationTargetType.VISUAL_OVERLAY -> when (activeTab) {
        0 -> LayerAnimationPresets.VISUAL_IN
        1 -> LayerAnimationPresets.VISUAL_OUT
        else -> LayerAnimationPresets.VISUAL_LOOP
    }
    LayerAnimationTargetType.FILTER_EFFECT -> when (activeTab) {
        0 -> LayerAnimationPresets.FILTER_IN
        1 -> LayerAnimationPresets.FILTER_OUT
        else -> LayerAnimationPresets.FILTER_LOOP
    }
    LayerAnimationTargetType.AUDIO -> when (activeTab) {
        0 -> LayerAnimationPresets.AUDIO_IN
        1 -> LayerAnimationPresets.AUDIO_OUT
        else -> LayerAnimationPresets.AUDIO_LOOP
    }
}

/**
 * Computes the ideal preview seek timestamp (in timeline microseconds) when previewing
 * an In (0), Out (1), or Loop (2) animation on a layer spanning [layerStartUs, layerStartUs + layerDurationUs).
 */
internal fun computeAnimationPreviewSeekUs(
    activeTab: Int,
    layerStartUs: Long,
    layerDurationUs: Long,
    inDurationUs: Long,
    outDurationUs: Long,
    inType: Int = 1,
    outType: Int = 1
): Long {
    val safeStart = layerStartUs.coerceAtLeast(0L)
    val safeDur = layerDurationUs.coerceAtLeast(1L)
    val layerEnd = safeStart + safeDur
    return when (activeTab) {
        0 -> safeStart
        1 -> {
            val effOut = LayerAnimationEvaluator.resolveEffectiveOutDurationUs(
                layerDurationUs = safeDur,
                inType = inType,
                inDurationUs = inDurationUs,
                outType = outType,
                outDurationUs = outDurationUs
            ).coerceAtLeast(ClipAnimation.MIN_IN_OUT_DURATION_US.coerceAtMost(safeDur))
            val leadInUs = 150_000L.coerceAtMost(safeDur / 4L)
            (layerEnd - effOut - leadInUs).coerceIn(safeStart, (layerEnd - 1L).coerceAtLeast(safeStart))
        }
        else -> safeStart
    }
}

/**
 * Unified state holder for the Animation tool across ALL layers:
 * Main Video Clip, Pin/Text, Sticker, PIP (Image/Video), Mosaic, Filter, Effect, and Music/Audio.
 */
@Stable
class LayerAnimationSessionState {
    var isVisible by mutableStateOf(false)
    var targetType by mutableStateOf(LayerAnimationTargetType.MAIN_CLIP)
    var targetLabel by mutableStateOf("Video")
    var clipIndex by mutableStateOf<Int?>(null)
    var clipId by mutableStateOf<String?>(null)
    var overlayId by mutableStateOf<String?>(null)
    var layerStartUs by mutableLongStateOf(0L)
    var layerDurationUs by mutableLongStateOf(1_000_000L)

    /** 0 = In, 1 = Out, 2 = Loop */
    var activeTab by mutableIntStateOf(0)

    var inType by mutableIntStateOf(0)
    var inDurationUs by mutableLongStateOf(ClipAnimation.DEFAULT_IN_OUT_DURATION_US)
    var outType by mutableIntStateOf(0)
    var outDurationUs by mutableLongStateOf(ClipAnimation.DEFAULT_IN_OUT_DURATION_US)
    var loopType by mutableIntStateOf(0)
    var loopDurationUs by mutableLongStateOf(ClipAnimation.DEFAULT_LOOP_DURATION_US)

    var origInType: Int = 0
        private set
    var origInDurationUs: Long = ClipAnimation.DEFAULT_IN_OUT_DURATION_US
        private set
    var origOutType: Int = 0
        private set
    var origOutDurationUs: Long = ClipAnimation.DEFAULT_IN_OUT_DURATION_US
        private set
    var origLoopType: Int = 0
        private set
    var origLoopDurationUs: Long = ClipAnimation.DEFAULT_LOOP_DURATION_US
        private set

    fun openForMainClip(
        index: Int,
        id: String,
        clipStartUs: Long,
        clipDurationUs: Long,
        current: ClipAnimation
    ) {
        targetType = LayerAnimationTargetType.MAIN_CLIP
        targetLabel = "Video"
        clipIndex = index
        clipId = id
        overlayId = null
        layerStartUs = clipStartUs.coerceAtLeast(0L)
        layerDurationUs = clipDurationUs.coerceAtLeast(ClipAnimation.MIN_IN_OUT_DURATION_US)
        loadInitialValues(
            inT = current.inType,
            inD = current.inDurationUs,
            outT = current.outType,
            outD = current.outDurationUs,
            loopT = current.loopType,
            loopD = current.loopDurationUs
        )
        isVisible = true
    }

    fun openForOverlay(item: OverlayItem) {
        targetType = when (item.type) {
            LayerType.AUDIO -> LayerAnimationTargetType.AUDIO
            LayerType.FILTER, LayerType.EFFECT -> LayerAnimationTargetType.FILTER_EFFECT
            LayerType.TEXT, LayerType.STICKER, LayerType.IMAGE, LayerType.VIDEO, LayerType.MOSAIC ->
                LayerAnimationTargetType.VISUAL_OVERLAY
        }
        targetLabel = when (item.type) {
            LayerType.TEXT -> "Text"
            LayerType.STICKER -> "Sticker"
            LayerType.IMAGE, LayerType.VIDEO -> "PIP"
            LayerType.MOSAIC -> "Mosaic"
            LayerType.FILTER -> "Filter"
            LayerType.EFFECT -> "Effect"
            LayerType.AUDIO -> "Audio"
        }
        clipIndex = null
        clipId = null
        overlayId = item.id
        layerStartUs = item.startUs.coerceAtLeast(0L)
        layerDurationUs = (item.endUs - item.startUs).coerceAtLeast(ClipAnimation.MIN_IN_OUT_DURATION_US)
        loadInitialValues(
            inT = item.animInType,
            inD = item.animInDurationUs,
            outT = item.animOutType,
            outD = item.animOutDurationUs,
            loopT = item.animLoopType,
            loopD = item.animLoopDurationUs
        )
        isVisible = true
    }

    private fun loadInitialValues(
        inT: Int,
        inD: Long,
        outT: Int,
        outD: Long,
        loopT: Int,
        loopD: Long
    ) {
        origInType = inT
        origInDurationUs = inD.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US)
        origOutType = outT
        origOutDurationUs = outD.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US)
        origLoopType = loopT
        origLoopDurationUs = loopD.coerceIn(ClipAnimation.MIN_LOOP_DURATION_US, ClipAnimation.MAX_LOOP_DURATION_US)

        inType = origInType
        inDurationUs = origInDurationUs
        outType = origOutType
        outDurationUs = origOutDurationUs
        loopType = origLoopType
        loopDurationUs = origLoopDurationUs

        activeTab = when {
            inType > 0 -> 0
            outType > 0 -> 1
            loopType > 0 -> 2
            else -> 0
        }
    }

    fun resetAll() {
        inType = 0
        inDurationUs = ClipAnimation.DEFAULT_IN_OUT_DURATION_US
        outType = 0
        outDurationUs = ClipAnimation.DEFAULT_IN_OUT_DURATION_US
        loopType = 0
        loopDurationUs = ClipAnimation.DEFAULT_LOOP_DURATION_US
    }

    fun dismiss() {
        isVisible = false
    }
}

/**
 * Isolated composable host for the unified Animation BottomSheet.
 * Handles live preview updates, animated playback preview (including seamless Loop preview),
 * Reset, Cancel rollback, and Done undo-safe commit.
 */
@Composable
fun LayerAnimationSheetHost(
    state: LayerAnimationSessionState,
    isPlaying: Boolean,
    playbackController: PlaybackController,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit,
    onPlaybackStateChange: (Boolean) -> Unit,
    onPlayheadUpdate: (Long) -> Unit
) {
    if (!state.isVisible) return

    // Keep playback bounded to the active layer during animation preview.
    // On the Loop tab (when a Loop preset is active), seamlessly wrap back to layerStartUs so the
    // user can watch the continuous loop until they pause or commit.
    LaunchedEffect(
        state.isVisible,
        isPlaying,
        state.activeTab,
        state.loopType,
        state.layerStartUs,
        state.layerDurationUs
    ) {
        if (!state.isVisible || !isPlaying) return@LaunchedEffect
        val layerStart = state.layerStartUs
        val layerEnd = layerStart + state.layerDurationUs
        while (state.isVisible && playbackController.playhead.mode == PlayMode.PLAYING) {
            val nowUs = playbackController.playhead.timeUs
            if (nowUs >= layerEnd - 16_000L) {
                if (state.activeTab == 2 && state.loopType > 0) {
                    playbackController.seekTo(layerStart)
                    onPlayheadUpdate(usToMs(layerStart))
                    playbackController.play()
                    previewRenderer.requestRender()
                    onWakeFrameDriver()
                } else {
                    playbackController.pause()
                    onPlaybackStateChange(false)
                    onWakeFrameDriver()
                    break
                }
            }
            delay(32L)
        }
    }

    fun pauseIfPlaying() {
        if (playbackController.playhead.mode == PlayMode.PLAYING) {
            playbackController.pause()
            onPlaybackStateChange(false)
            onWakeFrameDriver()
        }
    }

    fun pushLive(
        inT: Int,
        inD: Long,
        outT: Int,
        outD: Long,
        loopT: Int,
        loopD: Long
    ) {
        when (state.targetType) {
            LayerAnimationTargetType.MAIN_CLIP -> {
                val idx = state.clipIndex ?: return
                resolvedViewModel?.setClipAnimationLive(
                    clipIndex = idx,
                    animation = ClipAnimation(
                        inType = inT,
                        inDurationUs = inD,
                        outType = outT,
                        outDurationUs = outD,
                        loopType = loopT,
                        loopDurationUs = loopD
                    )
                )
            }
            LayerAnimationTargetType.VISUAL_OVERLAY,
            LayerAnimationTargetType.FILTER_EFFECT,
            LayerAnimationTargetType.AUDIO -> {
                val id = state.overlayId ?: return
                resolvedViewModel?.liveUpdateTextAnimation(
                    itemId = id,
                    inType = inT,
                    inDurUs = inD,
                    outType = outT,
                    outDurUs = outD,
                    loopType = loopT,
                    loopDurUs = loopD
                )
            }
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    fun startAnimationPreview(tab: Int) {
        val seekUs = computeAnimationPreviewSeekUs(
            activeTab = tab,
            layerStartUs = state.layerStartUs,
            layerDurationUs = state.layerDurationUs,
            inDurationUs = state.inDurationUs,
            outDurationUs = state.outDurationUs,
            inType = state.inType,
            outType = state.outType
        )
        playbackController.seekTo(seekUs)
        onPlayheadUpdate(usToMs(seekUs))
        playbackController.play()
        onPlaybackStateChange(true)
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    fun commitAndClose() {
        pauseIfPlaying()
        when (state.targetType) {
            LayerAnimationTargetType.MAIN_CLIP -> {
                val idx = state.clipIndex
                if (idx != null) {
                    resolvedViewModel?.commitClipAnimation(
                        clipIndex = idx,
                        animation = ClipAnimation(
                            inType = state.inType,
                            inDurationUs = state.inDurationUs,
                            outType = state.outType,
                            outDurationUs = state.outDurationUs,
                            loopType = state.loopType,
                            loopDurationUs = state.loopDurationUs
                        )
                    )
                }
            }
            LayerAnimationTargetType.VISUAL_OVERLAY,
            LayerAnimationTargetType.FILTER_EFFECT,
            LayerAnimationTargetType.AUDIO -> {
                val id = state.overlayId
                if (id != null) {
                    resolvedViewModel?.updateTextAnimation(
                        itemId = id,
                        inType = state.inType,
                        inDurUs = state.inDurationUs,
                        outType = state.outType,
                        outDurUs = state.outDurationUs,
                        loopType = state.loopType,
                        loopDurUs = state.loopDurationUs
                    )
                }
            }
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
        state.dismiss()
    }

    fun cancelAndRestore() {
        pauseIfPlaying()
        pushLive(
            state.origInType,
            state.origInDurationUs,
            state.origOutType,
            state.origOutDurationUs,
            state.origLoopType,
            state.origLoopDurationUs
        )
        when (state.targetType) {
            LayerAnimationTargetType.MAIN_CLIP -> resolvedViewModel?.discardPendingAnimationUndo()
            LayerAnimationTargetType.VISUAL_OVERLAY,
            LayerAnimationTargetType.FILTER_EFFECT,
            LayerAnimationTargetType.AUDIO -> resolvedViewModel?.discardPendingOverlayUndo()
        }
        state.dismiss()
    }

    LayerAnimationSheet(
        targetType = state.targetType,
        targetLabel = state.targetLabel,
        layerDurationUs = state.layerDurationUs,
        activeTab = state.activeTab,
        inType = state.inType,
        inDurationUs = state.inDurationUs,
        outType = state.outType,
        outDurationUs = state.outDurationUs,
        loopType = state.loopType,
        loopDurationUs = state.loopDurationUs,
        isPlaying = isPlaying,
        onTabSelected = { tab ->
            state.activeTab = tab
        },
        onPresetSelected = { tab, presetId ->
            when (tab) {
                0 -> state.inType = presetId
                1 -> state.outType = presetId
                else -> state.loopType = presetId
            }
            pushLive(
                state.inType,
                state.inDurationUs,
                state.outType,
                state.outDurationUs,
                state.loopType,
                state.loopDurationUs
            )
            if (presetId > 0) {
                startAnimationPreview(tab)
            } else {
                pauseIfPlaying()
                val midUs = state.layerStartUs + (state.layerDurationUs / 2L)
                playbackController.seekTo(midUs)
                onPlayheadUpdate(usToMs(midUs))
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        },
        onDurationChanged = { tab, durUs ->
            pauseIfPlaying()
            when (tab) {
                0 -> state.inDurationUs = durUs
                1 -> state.outDurationUs = durUs
                else -> state.loopDurationUs = durUs
            }
            pushLive(
                state.inType,
                state.inDurationUs,
                state.outType,
                state.outDurationUs,
                state.loopType,
                state.loopDurationUs
            )
        },
        onDurationChangeFinished = { tab ->
            val hasActiveInTab = when (tab) {
                0 -> state.inType > 0
                1 -> state.outType > 0
                else -> state.loopType > 0
            }
            if (hasActiveInTab) {
                startAnimationPreview(tab)
            }
        },
        onTogglePlayPreview = {
            if (isPlaying) {
                pauseIfPlaying()
            } else {
                startAnimationPreview(state.activeTab)
            }
        },
        onReset = {
            pauseIfPlaying()
            state.resetAll()
            pushLive(
                state.inType,
                state.inDurationUs,
                state.outType,
                state.outDurationUs,
                state.loopType,
                state.loopDurationUs
            )
        },
        onDone = { commitAndClose() },
        onCancel = { cancelAndRestore() }
    )
}

@Composable
fun LayerAnimationSheet(
    targetType: LayerAnimationTargetType,
    targetLabel: String,
    layerDurationUs: Long,
    activeTab: Int,
    inType: Int,
    inDurationUs: Long,
    outType: Int,
    outDurationUs: Long,
    loopType: Int,
    loopDurationUs: Long,
    isPlaying: Boolean,
    onTabSelected: (Int) -> Unit,
    onPresetSelected: (tab: Int, presetId: Int) -> Unit,
    onDurationChanged: (tab: Int, durationUs: Long) -> Unit,
    onDurationChangeFinished: (tab: Int) -> Unit,
    onTogglePlayPreview: () -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val presets = animationPresetsForTarget(targetType, activeTab)
    val selectedPresetId = when (activeTab) {
        0 -> inType
        1 -> outType
        else -> loopType
    }

    val maxInOutSec = (layerDurationUs / 1_000_000f)
        .coerceIn(0.2f, ClipAnimation.MAX_IN_OUT_DURATION_US / 1_000_000f)
    val minInOutSec = (ClipAnimation.MIN_IN_OUT_DURATION_US / 1_000_000f).coerceAtMost(maxInOutSec)
    val minLoopSec = ClipAnimation.MIN_LOOP_DURATION_US / 1_000_000f
    val maxLoopSec = ClipAnimation.MAX_LOOP_DURATION_US / 1_000_000f

    val sliderEnabled = selectedPresetId > 0
    val sliderLabel = when (activeTab) {
        0 -> "In Duration"
        1 -> "Out Duration"
        else -> "Loop Cycle"
    }
    val sliderRange = if (activeTab == 2) minLoopSec..maxLoopSec else minInOutSec..maxInOutSec
    val currentDurSec = when (activeTab) {
        0 -> (inDurationUs / 1_000_000f).coerceIn(sliderRange.start, sliderRange.endInclusive)
        1 -> (outDurationUs / 1_000_000f).coerceIn(sliderRange.start, sliderRange.endInclusive)
        else -> (loopDurationUs / 1_000_000f).coerceIn(sliderRange.start, sliderRange.endInclusive)
    }

    BackHandler { onCancel() }

    val tabBadgeText = when (activeTab) {
        0 -> "IN"
        1 -> "OUT"
        else -> "LOOP"
    }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = EditorBottomSheetTokens.CompactHorizontalPadding,
                    end = EditorBottomSheetTokens.CompactHorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SectionSpacing)
        ) {
            // 3 Tabs: In | Out | Loop (uniform EditorSheetCategoryTab)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val tabs = listOf(
                    Triple(0, "IN", inType > 0),
                    Triple(1, "OUT", outType > 0),
                    Triple(2, "LOOP", loopType > 0)
                )
                tabs.forEach { (idx, label, hasValue) ->
                    EditorSheetCategoryTab(
                        selected = activeTab == idx,
                        label = label,
                        showActiveDot = hasValue,
                        onClick = { onTabSelected(idx) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Preset grid (uniform 4-column square boxes)
            LazyVerticalGrid(
                columns = GridCells.Fixed(EditorBottomSheetTokens.GridColumns),
                contentPadding = PaddingValues(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.GridSpacing),
                verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.GridSpacing),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                items(presets, key = { "${targetType.name}_${activeTab}_${it.id}" }) { preset ->
                    val isSelected = selectedPresetId == preset.id
                    EditorSheetSquareTile(
                        isSelected = isSelected,
                        onClick = { onPresetSelected(activeTab, preset.id) }
                    ) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            if (preset.id == 0) {
                                Icon(
                                    imageVector = Icons.Default.Block,
                                    contentDescription = "None",
                                    tint = if (isSelected) colors.accent else colors.textSecondary,
                                    modifier = Modifier.size(22.dp)
                                )
                            } else {
                                Surface(
                                    shape = FlowCutShapes.Control,
                                    color = if (isSelected) colors.accent.copy(alpha = 0.22f) else colors.surface1
                                ) {
                                    Text(
                                        text = tabBadgeText,
                                        color = if (isSelected) colors.accent else colors.textPrimary,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = preset.name,
                                color = if (isSelected) colors.accent else colors.textPrimary.copy(alpha = 0.88f),
                                fontSize = 10.sp,
                                lineHeight = 12.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Duration / Cycle Speed Slider (unified Chroma-reference FlowCutSlider)
            EditorSheetSliderRow(
                label = sliderLabel,
                value = currentDurSec,
                onValueChange = { sec ->
                    val us = (sec * 1_000_000f).toLong()
                    onDurationChanged(activeTab, us)
                },
                onValueChangeFinished = {
                    onDurationChangeFinished(activeTab)
                },
                valueRange = sliderRange,
                enabled = sliderEnabled,
                valueText = String.format(Locale.US, "%.2fs", currentDurSec),
                labelWidth = 82.dp,
                valueWidth = 46.dp,
                accentValueText = true
            )

            // Chroma-reference Bottom Action Bar (Close ✕ + Reset | Animation [Layer] | Play/Pause + Check ✓)
            EditorSheetBottomBar(
                title = "Animation",
                badgeText = targetLabel,
                onLeadingClick = onCancel,
                leadingContentDescription = "Cancel Animation",
                onConfirm = onDone,
                confirmContentDescription = "Apply Animation",
                leadingExtra = {
                    IconButton(
                        onClick = onReset,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reset Animation",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                },
                trailingExtra = {
                    IconButton(
                        onClick = onTogglePlayPreview,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause Preview" else "Play Preview",
                            tint = colors.accent,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            )
        }
    }
}
