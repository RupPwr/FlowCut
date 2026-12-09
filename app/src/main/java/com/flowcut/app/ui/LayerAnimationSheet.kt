package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.Animation
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
 * Pure layout constants for the unified Animation Bottom Sheet.
 * Mirrors the universal 4-column square-grid density and clean surface discipline across all scrolling tools.
 */
object LayerAnimationSheetUiSpec {
    const val GRID_COLUMNS = EditorBottomSheetTokens.GridColumns
    val GRID_SPACING = FilterSheetUiSpec.GRID_SPACING
    val SHEET_HORIZONTAL_PADDING = FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING
    val SHEET_TOP_PADDING = FilterSheetUiSpec.SHEET_TOP_PADDING
    val SHEET_BOTTOM_PADDING = FilterSheetUiSpec.SHEET_BOTTOM_PADDING
    val SECTION_SPACING = FilterSheetUiSpec.SECTION_SPACING
    val TAB_SPACING = EditorBottomSheetTokens.GridSpacing
    const val SHOW_UNSELECTED_ITEM_BACKGROUND = false
    const val SHOW_BOTTOM_PLAY_PAUSE_BUTTON = false
}

internal fun filterAnimationPresets(
    presets: List<LayerAnimPreset>,
    showBookmarkedOnly: Boolean,
    bookmarkedIds: Set<Int>
): List<LayerAnimPreset> {
    if (!showBookmarkedOnly) return presets
    val nonePreset = presets.firstOrNull { it.id == 0 }
    val bookmarked = presets.filter { it.id != 0 && it.id in bookmarkedIds }
    return if (nonePreset != null) listOf(nonePreset) + bookmarked else bookmarked
}

private fun animationPresetVisualSpec(name: String, activeTab: Int): Pair<ImageVector, List<Color>> {
    val lower = name.lowercase(Locale.US)
    val icon = when {
        lower.contains("fade") || lower.contains("breathe") -> Icons.Default.BlurOn
        lower.contains("zoom in") || lower.contains("rise") || lower.contains("swell") -> Icons.Default.ZoomIn
        lower.contains("zoom out") || lower.contains("drop") -> Icons.Default.ZoomOut
        lower.contains("slide left") -> Icons.AutoMirrored.Filled.ArrowBack
        lower.contains("slide right") -> Icons.AutoMirrored.Filled.ArrowForward
        lower.contains("slide up") -> Icons.Default.ArrowUpward
        lower.contains("slide down") -> Icons.Default.ArrowDownward
        lower.contains("spin") -> Icons.AutoMirrored.Filled.RotateRight
        lower.contains("pendulum") -> Icons.Default.Animation
        lower.contains("float") -> Icons.Default.OpenWith
        lower.contains("flash") -> Icons.Default.FlashOn
        lower.contains("wiggle") || lower.contains("shake") || lower.contains("tremolo") -> Icons.Default.Vibration
        lower.contains("pulse") || lower.contains("pop") -> Icons.Default.Bolt
        lower.contains("heartbeat") -> Icons.Default.Favorite
        lower.contains("wave") -> Icons.Default.Waves
        lower.contains("beat") -> Icons.Default.GraphicEq
        else -> Icons.Default.AutoAwesome
    }
    val gradientColors = when (activeTab) {
        0 -> listOf(Color(0xFF283044), Color(0xFF1A1F2C))
        1 -> listOf(Color(0xFF33293A), Color(0xFF1D1824))
        else -> listOf(Color(0xFF24343B), Color(0xFF172127))
    }
    return icon to gradientColors
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AnimationPresetSquareItem(
    name: String,
    emblemText: String,
    isNone: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    activeTab: Int = 0,
    isBookmarked: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    customIcon: ImageVector? = null
) {
    val colors = FlowCutTheme.colors
    val isDarkSurface = colors.surface1.red < 0.5f
    val selectionBorderColor = if (isDarkSurface) Color.White else colors.textPrimary
    val noneContainerColor = if (isDarkSurface) Color(0xFF3A3A3F) else colors.surface2
    val (presetIcon, previewGradient) = remember(name, activeTab) {
        animationPresetVisualSpec(name, activeTab)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onLongClick != null && !isNone) {
                    Modifier.combinedClickable(
                        onClick = onClick,
                        onLongClick = onLongClick
                    )
                } else {
                    Modifier.clickable(onClick = onClick)
                }
            ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .then(
                    if (isSelected) {
                        Modifier
                            .border(
                                BorderStroke(1.8.dp, selectionBorderColor),
                                shape = RoundedCornerShape(8.dp)
                            )
                            .padding(2.dp)
                    } else {
                        Modifier
                    }
                )
                .clip(RoundedCornerShape(6.dp))
                .then(
                    if (isNone) {
                        Modifier.background(noneContainerColor)
                    } else {
                        Modifier.background(Brush.verticalGradient(previewGradient))
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            if (isNone) {
                Icon(
                    imageVector = Icons.Default.Block,
                    contentDescription = name,
                    tint = colors.textPrimary.copy(alpha = 0.88f),
                    modifier = Modifier.size(24.dp)
                )
            } else {
                Icon(
                    imageVector = customIcon ?: presetIcon,
                    contentDescription = name,
                    tint = Color.White.copy(alpha = 0.92f),
                    modifier = Modifier.size(24.dp)
                )
                if (isBookmarked) {
                    Icon(
                        imageVector = Icons.Default.Bookmark,
                        contentDescription = "Bookmarked",
                        tint = colors.accent,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                            .size(12.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = name,
            color = if (isSelected) colors.textPrimary else colors.textSecondary,
            fontSize = 10.5.sp,
            lineHeight = 12.sp,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
internal fun AnimationSheetHeader(
    activeTab: Int,
    hasIn: Boolean,
    hasOut: Boolean,
    hasCombo: Boolean,
    showBookmarkedOnly: Boolean,
    onBookmarkToggle: () -> Unit,
    onTabSelected: (Int) -> Unit,
    onDone: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(EditorBottomSheetTokens.ActionBarHeight)
            .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(FlowCutShapes.Control)
                .clickable(onClick = onBookmarkToggle),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (showBookmarkedOnly) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                contentDescription = "Bookmarked Animations",
                tint = if (showBookmarkedOnly) colors.accent else colors.textSecondary,
                modifier = Modifier.size(19.dp)
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(16.dp)
                .background(colors.border)
        )
        Spacer(modifier = Modifier.width(10.dp))

        val tabs = listOf(
            Triple(0, "In", hasIn),
            Triple(1, "Out", hasOut),
            Triple(2, "Combo", hasCombo)
        )
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            tabs.forEach { (idx, label, hasValue) ->
                val selected = activeTab == idx
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clickable { onTabSelected(idx) }
                        .padding(horizontal = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = label,
                            color = if (selected) colors.textPrimary else colors.textSecondary,
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                        if (hasValue) {
                            Spacer(modifier = Modifier.width(4.dp))
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.accent)
                            )
                        }
                    }
                    if (selected) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .width(24.dp)
                                .height(2.5.dp)
                                .clip(RoundedCornerShape(1.5.dp))
                                .background(colors.accent)
                        )
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(FlowCutShapes.Control)
                .clickable(onClick = onDone),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "Apply Animation",
                tint = colors.textPrimary,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
internal fun AnimationDurationSliderBar(
    valueSec: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (() -> Unit)? = null
) {
    val colors = FlowCutTheme.colors
    val formatted = String.format(Locale.US, "%.1fs", valueSec)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING)
            .alpha(if (enabled) 1f else 0.42f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = formatted,
            color = colors.textPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(38.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        FlowCutSlider(
            value = valueSec,
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled,
            onValueChangeFinished = onValueChangeFinished,
            valueLabel = formatted,
            showValueBubble = true,
            modifier = Modifier.weight(1f)
        )
    }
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
    previewRenderer: PreviewRenderer?,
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
                    previewRenderer?.requestRender()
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
        previewRenderer?.requestRender()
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
        previewRenderer?.requestRender()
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
        previewRenderer?.requestRender()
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
                previewRenderer?.requestRender()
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
    isPlaying: Boolean = false,
    onTabSelected: (Int) -> Unit,
    onPresetSelected: (tab: Int, presetId: Int) -> Unit,
    onDurationChanged: (tab: Int, durationUs: Long) -> Unit,
    onDurationChangeFinished: (tab: Int) -> Unit,
    onTogglePlayPreview: () -> Unit = {},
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

    var showBookmarkedOnly by remember { mutableStateOf(false) }
    var bookmarkedKeys by remember { mutableStateOf(setOf<String>()) }

    val activeBookmarkedIds = remember(bookmarkedKeys, targetType, activeTab) {
        val prefix = "${targetType.name}_${activeTab}_"
        bookmarkedKeys.mapNotNull { key ->
            if (key.startsWith(prefix)) key.removePrefix(prefix).toIntOrNull() else null
        }.toSet()
    }

    val displayedPresets = remember(presets, showBookmarkedOnly, activeBookmarkedIds) {
        filterAnimationPresets(
            presets = presets,
            showBookmarkedOnly = showBookmarkedOnly,
            bookmarkedIds = activeBookmarkedIds
        )
    }

    val maxInOutSec = (layerDurationUs / 1_000_000f)
        .coerceIn(0.2f, ClipAnimation.MAX_IN_OUT_DURATION_US / 1_000_000f)
    val minInOutSec = (ClipAnimation.MIN_IN_OUT_DURATION_US / 1_000_000f).coerceAtMost(maxInOutSec)
    val minLoopSec = ClipAnimation.MIN_LOOP_DURATION_US / 1_000_000f
    val maxLoopSec = ClipAnimation.MAX_LOOP_DURATION_US / 1_000_000f

    val sliderEnabled = selectedPresetId > 0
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
        else -> "COMBO"
    }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = false,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = 4.dp,
                    bottom = LayerAnimationSheetUiSpec.SHEET_BOTTOM_PADDING
                )
        ) {
            AnimationSheetHeader(
                activeTab = activeTab,
                hasIn = inType > 0,
                hasOut = outType > 0,
                hasCombo = loopType > 0,
                showBookmarkedOnly = showBookmarkedOnly,
                onBookmarkToggle = { showBookmarkedOnly = !showBookmarkedOnly },
                onTabSelected = onTabSelected,
                onDone = onDone
            )

            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.border
            )

            Spacer(modifier = Modifier.height(8.dp))

            // 4-Column Square Grid with uniform preview boxes, names below, and crisp white selection border
            LazyVerticalGrid(
                columns = GridCells.Fixed(LayerAnimationSheetUiSpec.GRID_COLUMNS),
                contentPadding = PaddingValues(
                    horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    vertical = 0.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(LayerAnimationSheetUiSpec.GRID_SPACING),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                items(displayedPresets, key = { "${targetType.name}_${activeTab}_${it.id}" }) { preset ->
                    val bookmarkKey = "${targetType.name}_${activeTab}_${preset.id}"
                    AnimationPresetSquareItem(
                        name = preset.name,
                        emblemText = tabBadgeText,
                        isNone = preset.id == 0,
                        isSelected = selectedPresetId == preset.id,
                        activeTab = activeTab,
                        isBookmarked = bookmarkKey in bookmarkedKeys,
                        onLongClick = {
                            bookmarkedKeys = if (bookmarkKey in bookmarkedKeys) {
                                bookmarkedKeys - bookmarkKey
                            } else {
                                bookmarkedKeys + bookmarkKey
                            }
                        },
                        onClick = { onPresetSelected(activeTab, preset.id) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(LayerAnimationSheetUiSpec.SECTION_SPACING))

            // Bottom Duration Control
            AnimationDurationSliderBar(
                valueSec = currentDurSec,
                valueRange = sliderRange,
                enabled = sliderEnabled,
                onValueChange = { sec ->
                    val us = (sec * 1_000_000f).toLong()
                    onDurationChanged(activeTab, us)
                },
                onValueChangeFinished = {
                    onDurationChangeFinished(activeTab)
                }
            )
        }
    }
}
