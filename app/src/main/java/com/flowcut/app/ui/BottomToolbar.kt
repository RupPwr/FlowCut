package com.flowcut.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.filled.Cached
import androidx.compose.material.icons.filled.SentimentSatisfiedAlt
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.ui.graphics.Color

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Animation
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Colorize
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.CropOriginal
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.LinearScale
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Opacity
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object ToolbarOrderingSpec {
    val MAIN_TOOLS: List<String> = listOf(
        "Trim",
        "Audio",
        "Text",
        "Caption",
        "Sticker",
        "Overlay",
        "Filter",
        "Effect",
        "Mosaic"
    )

    val MAIN_CLIP_OPTIONS: List<String> = listOf(
        "Trim",
        "Split",
        "Volume",
        "Speed",
        "Delete",
        "Crop",
        "Adjust",
        "Filter",
        "Effect",
        "Background",
        "Chroma Key",
        "Mask",
        "Audio FX",
        "Animation",
        "Rotate",
        "Flip",
        "Opacity",
        "Copy",
        "Replace",
        "Freeze",
        "Reverse"
    )

    val PIP_CUTOUT_OPTIONS: List<String> = listOf(
        "Chroma Key"
    )

    const val TEXT_TOOLBAR_UNIFORM_WHITE_ICONS = true

    val TEXT_OPTIONS: List<String> = listOf(
        "Add Text",
        "Split",
        "Edit",
        "Font",
        "Delete",
        "Color",
        "Animation",
        "Adjust",
        "Blend",
        "Copy"
    )

    const val STICKER_TOOLBAR_UNIFORM_WHITE_ICONS = true

    val STICKER_OPTIONS: List<String> = listOf(
        "Add",
        "Split",
        "Animation",
        "Adjust",
        "Blend",
        "Delete",
        "Replace",
        "Copy"
    )

    const val PIP_TOOLBAR_UNIFORM_WHITE_ICONS = true

    val PIP_OPTIONS: List<String> = listOf(
        "Add",
        "Split",
        "Speed",
        "Volume",
        "Delete",
        "Crop",
        "Animation",
        "Adjust",
        "Copy",
        "Mask",
        "Cutout",
        "Opacity",
        "Blend",
        "Audio FX",
        "Rotate",
        "Flip"
    )

    val AUDIO_ITEM_OPTIONS: List<String> = listOf(
        "Add",
        "Split",
        "Speed",
        "Volume",
        "Delete",
        "Fade",
        "Audio FX",
        "Animation",
        "Copy"
    )

    val AUDIO_GROUP_OPTIONS: List<String> = listOf(
        "Local",
        "Effects",
        "Extract",
        "Record"
    )
}

enum class ToolbarMode {
    S0_MAIN,
    S1_S2_PIP,
    S2_PIP_CUTOUT,
    S3_STICKER,
    S4_TEXT,
    S5_AUDIO_GROUP,
    S6_AUDIO_ITEM,
    S7_FILTER_EFFECT,
    S8_MOSAIC,
    MAIN_CLIP,
    SELECTED_OVERLAY
}

internal data class AdaptiveToolbarPlacement(
    val contentWidthPx: Int,
    val xPositionsPx: List<Int>,
    val needsScroll: Boolean
)

/**
 * Computes responsive horizontal placement for nested & main toolbar items:
 * - 1 item: centered cleanly within the available action track.
 * - 2+ fitting items: balanced equal spacing (SpaceEvenly up to [maxItemGapPx], then centered).
 * - Overflowing items: left-to-right [minSpacingPx] layout inside horizontal scroll.
 */
internal object AdaptiveToolbarLayoutMath {
    fun computePlacements(
        viewportWidthPx: Int,
        itemWidthsPx: List<Int>,
        edgePaddingPx: Int,
        minSpacingPx: Int,
        maxItemGapPx: Int
    ): AdaptiveToolbarPlacement {
        val count = itemWidthsPx.size
        if (count == 0) {
            return AdaptiveToolbarPlacement(
                contentWidthPx = viewportWidthPx.coerceAtLeast(0),
                xPositionsPx = emptyList(),
                needsScroll = false
            )
        }
        val safeViewport = viewportWidthPx.coerceAtLeast(0)
        val safeEdge = edgePaddingPx.coerceAtLeast(0)
        val safeMinSpacing = minSpacingPx.coerceAtLeast(0)
        val safeMaxGap = maxItemGapPx.coerceAtLeast(safeMinSpacing)
        val sumWidths = itemWidthsPx.sumOf { it.coerceAtLeast(0) }
        val minRequiredWidth = sumWidths + safeEdge * 2 + safeMinSpacing * (count - 1)

        if (safeViewport <= 0 || minRequiredWidth > safeViewport) {
            val xs = ArrayList<Int>(count)
            var x = safeEdge
            for (w in itemWidthsPx) {
                val safeW = w.coerceAtLeast(0)
                xs.add(x)
                x += safeW + safeMinSpacing
            }
            val totalWidth = (sumWidths + safeEdge * 2 + safeMinSpacing * (count - 1)).coerceAtLeast(safeViewport)
            return AdaptiveToolbarPlacement(
                contentWidthPx = totalWidth,
                xPositionsPx = xs,
                needsScroll = minRequiredWidth > safeViewport && safeViewport > 0
            )
        }

        if (count == 1) {
            val w = itemWidthsPx[0].coerceAtLeast(0)
            val centeredX = ((safeViewport - w) / 2).coerceAtLeast(safeEdge)
            return AdaptiveToolbarPlacement(
                contentWidthPx = safeViewport,
                xPositionsPx = listOf(centeredX),
                needsScroll = false
            )
        }

        val rawEvenGap = (safeViewport - sumWidths) / (count + 1)
        val gap = rawEvenGap.coerceIn(safeMinSpacing, safeMaxGap)
        val groupWidth = sumWidths + gap * (count - 1)
        var x = ((safeViewport - groupWidth) / 2).coerceAtLeast(safeEdge)
        val xs = ArrayList<Int>(count)
        for (w in itemWidthsPx) {
            val safeW = w.coerceAtLeast(0)
            xs.add(x)
            x += safeW + gap
        }
        return AdaptiveToolbarPlacement(
            contentWidthPx = safeViewport,
            xPositionsPx = xs,
            needsScroll = false
        )
    }
}

@Composable
private fun AdaptiveToolbarActionRow(
    modifier: Modifier = Modifier,
    edgePadding: Dp = 8.dp,
    minSpacing: Dp = 10.dp,
    maxItemGap: Dp = 56.dp,
    content: @Composable () -> Unit
) {
    BoxWithConstraints(modifier = modifier.fillMaxHeight()) {
        val density = LocalDensity.current
        val viewportWidthPx = with(density) { maxWidth.roundToPx() }
        val edgePaddingPx = with(density) { edgePadding.roundToPx() }
        val minSpacingPx = with(density) { minSpacing.roundToPx() }
        val maxItemGapPx = with(density) { maxItemGap.roundToPx() }
        val fallbackHeightPx = with(density) { 56.dp.roundToPx() }
        val scrollState = rememberScrollState()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .horizontalScroll(scrollState)
        ) {
            Layout(
                modifier = Modifier.fillMaxHeight(),
                content = content
            ) { measurables, constraints ->
                val layoutHeight = if (constraints.hasBoundedHeight) {
                    constraints.maxHeight
                } else {
                    fallbackHeightPx
                }
                val childConstraints = constraints.copy(
                    minWidth = 0,
                    maxWidth = Constraints.Infinity,
                    minHeight = layoutHeight,
                    maxHeight = layoutHeight
                )
                val placeables = measurables.map { it.measure(childConstraints) }
                val placement = AdaptiveToolbarLayoutMath.computePlacements(
                    viewportWidthPx = viewportWidthPx,
                    itemWidthsPx = placeables.map { it.width },
                    edgePaddingPx = edgePaddingPx,
                    minSpacingPx = minSpacingPx,
                    maxItemGapPx = maxItemGapPx
                )
                layout(placement.contentWidthPx, layoutHeight) {
                    placeables.forEachIndexed { index, placeable ->
                        val x = placement.xPositionsPx.getOrElse(index) { 0 }
                        placeable.placeRelative(x = x, y = 0)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolbarActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    labelColor: Color = tint,
    enabled: Boolean = true,
    minWidth: androidx.compose.ui.unit.Dp = 52.dp,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .widthIn(min = minWidth)
            .fillMaxHeight()
            .alpha(if (enabled) 1.0f else 0.35f)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = label,
            color = labelColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun BottomToolbar(
    isClipSelected: Boolean = false,
    isOverlaySelected: Boolean = false,
    isPipOverlaySelected: Boolean = false,
    isPipActive: Boolean = false,
    isPipItemSelected: Boolean = false,
    isPipCutoutMenuActive: Boolean = false,
    isPipVideo: Boolean = false,
    canSplitPip: Boolean = true,
    isAudioActive: Boolean = false,
    isAudioItemSelected: Boolean = false,
    canSplitAudio: Boolean = true,
    isTextOverlaySelected: Boolean = false,
    isTextToolbarActive: Boolean = false,
    hasTextOverlay: Boolean = false,
    isFilterOverlaySelected: Boolean = false,
    isEffectOverlaySelected: Boolean = false,
    isMosaicSelected: Boolean = false,
    isStickerSelected: Boolean = false,
    canSplitSticker: Boolean = true,
    onMosaicClick: () -> Unit = {},
    onAddMosaicClick: () -> Unit = {},
    onEditMosaicClick: () -> Unit = {},
    onAdjustMosaicClick: () -> Unit = {},
    onAddStickerClick: () -> Unit = {},
    onStickerAnimationClick: () -> Unit = {},
    onStickerAdjustClick: () -> Unit = {},
    onStickerReplaceClick: () -> Unit = {},
    onCaptionsClick: () -> Unit = {},
    onPipAdjustClick: () -> Unit = {},
    onAddFilterOverlayClick: (() -> Unit)? = null,
    onEditFilterOverlayClick: () -> Unit = {},
    onAdjustFilterOverlayClick: () -> Unit = {},
    onAddEffectOverlayClick: (() -> Unit)? = null,
    onEditEffectOverlayClick: () -> Unit = {},
    onAdjustEffectOverlayClick: () -> Unit = {},
    onAddOverlayClick: () -> Unit = {},
    onSplitClick: () -> Unit = {},
    onTrimClick: () -> Unit = {},
    onCropClick: () -> Unit = {},
    onVolumeClick: () -> Unit = {},
    onSpeedClick: () -> Unit = {},
    onAdjustClick: () -> Unit = {},
    onBackgroundClick: () -> Unit = {},
    onChromaKeyClick: () -> Unit = {},
    onMainMaskClick: () -> Unit = {},
    onMainAudioFxClick: () -> Unit = {},
    onClipAnimationClick: () -> Unit = {},
    onRotateClick: () -> Unit = {},
    onFlipClick: () -> Unit = {},
    onOpacityClick: () -> Unit = {},
    onOverlayBlendClick: () -> Unit = {},
    onPipAudioFxClick: () -> Unit = {},
    onCopyClick: () -> Unit = {},
    onReplaceClick: () -> Unit = {},
    onFreezeClick: () -> Unit = {},
    isSelectedClipReversed: Boolean = false,
    onReverseClick: () -> Unit = {},
    onDeleteClipClick: (() -> Unit)? = null,
    onClearSelection: () -> Unit = {},
    onLockedItemClick: () -> Unit = {},
    onAudioClick: () -> Unit = {},
    onBackToAudioGroup: () -> Unit = {},
    onAudioSoundsClick: () -> Unit = {},
    onAudioLocalClick: () -> Unit = {},
    onAudioEffectsClick: () -> Unit = {},
    onAudioExtractClick: () -> Unit = {},
    onAudioRecordClick: () -> Unit = {},
    onAudioFadeClick: () -> Unit = {},
    onAudioFxClick: () -> Unit = {},
    onAudioAnimationClick: () -> Unit = {},
    onDeleteAudioClick: () -> Unit = {},
    onTextClick: () -> Unit = {},
    onStickerClick: () -> Unit = {},
    onImageClick: () -> Unit = {},
    onOverlayClick: () -> Unit = onImageClick,
    onEditTextOverlayClick: () -> Unit = {},
    onAddTextClick: () -> Unit = onTextClick,
    onFontClick: () -> Unit = {},
    onColorClick: () -> Unit = {},
    onAnimationClick: () -> Unit = {},
    onFilterEffectAnimationClick: () -> Unit = {},
    onMosaicAnimationClick: () -> Unit = {},
    onPipCutoutClick: () -> Unit = {},
    onClosePipCutoutMenu: () -> Unit = {},
    onPipChromaKeyClick: () -> Unit = {},
    onPipMaskClick: () -> Unit = {},
    onPipCropClick: () -> Unit = {},
    onFilterClick: () -> Unit = {},
    onEffectClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors

    val currentMode = when {
        isClipSelected -> ToolbarMode.MAIN_CLIP
        isTextToolbarActive || (isOverlaySelected && isTextOverlaySelected) -> ToolbarMode.S4_TEXT
        isMosaicSelected -> ToolbarMode.S8_MOSAIC
        isStickerSelected -> ToolbarMode.S3_STICKER
        isOverlaySelected && (isFilterOverlaySelected || isEffectOverlaySelected) -> ToolbarMode.S7_FILTER_EFFECT
        isPipActive && isPipItemSelected && isPipCutoutMenuActive -> ToolbarMode.S2_PIP_CUTOUT
        isPipActive -> ToolbarMode.S1_S2_PIP
        isAudioActive -> if (isAudioItemSelected) ToolbarMode.S6_AUDIO_ITEM else ToolbarMode.S5_AUDIO_GROUP
        isOverlaySelected -> ToolbarMode.SELECTED_OVERLAY
        else -> ToolbarMode.S0_MAIN
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Top 0.5 dp divider
        HorizontalDivider(
            thickness = 0.5.dp,
            color = colors.border
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
        ) {
            AnimatedContent(
                targetState = currentMode,
                transitionSpec = {
                    (slideInHorizontally(
                        animationSpec = tween(200, easing = FastOutSlowInEasing),
                        initialOffsetX = { fullWidth -> (fullWidth * 0.15f).toInt() }
                    ) + fadeIn(animationSpec = tween(200, easing = FastOutSlowInEasing)))
                        .togetherWith(
                            slideOutHorizontally(
                                animationSpec = tween(200, easing = FastOutSlowInEasing),
                                targetOffsetX = { fullWidth -> (-fullWidth * 0.15f).toInt() }
                            ) + fadeOut(animationSpec = tween(200, easing = FastOutSlowInEasing))
                        )
                },
                label = "BottomToolbarAnimatedTransition",
                modifier = Modifier.fillMaxSize()
            ) { mode ->
                when (mode) {
                    ToolbarMode.MAIN_CLIP -> {
                        SelectedClipToolbar(
                            onClearSelection = onClearSelection,
                            onSplitClick = onSplitClick,
                            onTrimClick = onTrimClick,
                            onCropClick = onCropClick,
                            onVolumeClick = onVolumeClick,
                            onSpeedClick = onSpeedClick,
                            onAdjustClick = onAdjustClick,
                            onFilterClick = onFilterClick,
                            onEffectClick = onEffectClick,
                            onBackgroundClick = onBackgroundClick,
                            onChromaKeyClick = onChromaKeyClick,
                            onMaskClick = onMainMaskClick,
                            onAudioFxClick = onMainAudioFxClick,
                            onAnimationClick = onClipAnimationClick,
                            onRotateClick = onRotateClick,
                            onFlipClick = onFlipClick,
                            onOpacityClick = onOpacityClick,
                            onCopyClick = onCopyClick,
                            onReplaceClick = onReplaceClick,
                            onFreezeClick = onFreezeClick,
                            isReversed = isSelectedClipReversed,
                            onReverseClick = onReverseClick,
                            onDeleteClipClick = onDeleteClipClick
                        )
                    }
                    ToolbarMode.S4_TEXT -> {
                        TextToolbarContent(
                            onClearSelection = onClearSelection,
                            onAddTextClick = onAddTextClick,
                            onEditTextOverlayClick = onEditTextOverlayClick,
                            onFontClick = onFontClick,
                            onColorClick = onColorClick,
                            onAnimationClick = onAnimationClick,
                            onSplitClick = onSplitClick,
                            onDeleteClipClick = onDeleteClipClick,
                            onAdjustClick = onAdjustClick,
                            onBlendClick = onOverlayBlendClick,
                            onCopyClick = onCopyClick
                        )
                    }
                    ToolbarMode.S3_STICKER -> {
                        StickerToolbarContent(
                            canSplitSticker = canSplitSticker,
                            onClearSelection = onClearSelection,
                            onAddStickerClick = onAddStickerClick,
                            onAnimationClick = onStickerAnimationClick,
                            onAdjustClick = onStickerAdjustClick,
                            onBlendClick = onOverlayBlendClick,
                            onSplitClick = onSplitClick,
                            onDeleteClipClick = onDeleteClipClick,
                            onReplaceClick = onStickerReplaceClick,
                            onCopyClick = onCopyClick
                        )
                    }
                    ToolbarMode.S8_MOSAIC -> {
                        MosaicToolbarContent(
                            onClearSelection = onClearSelection,
                            onAddClick = onAddMosaicClick,
                            onEditClick = onEditMosaicClick,
                            onAdjustClick = onAdjustMosaicClick,
                            onAnimationClick = onMosaicAnimationClick,
                            onSplitClick = onSplitClick,
                            onCopyClick = onCopyClick,
                            onDeleteOverlayClick = { onDeleteClipClick?.invoke() }
                        )
                    }
                    ToolbarMode.S7_FILTER_EFFECT -> {
                        FilterEffectToolbarContent(
                            isFilter = isFilterOverlaySelected,
                            onClearSelection = onClearSelection,
                            onAddClick = if (isFilterOverlaySelected) {
                                onAddFilterOverlayClick ?: onFilterClick
                            } else {
                                onAddEffectOverlayClick ?: onEffectClick
                            },
                            onEditClick = if (isFilterOverlaySelected) onEditFilterOverlayClick else onEditEffectOverlayClick,
                            onAdjustClick = if (isFilterOverlaySelected) onAdjustFilterOverlayClick else onAdjustEffectOverlayClick,
                            onAnimationClick = onFilterEffectAnimationClick,
                            onSplitClick = onSplitClick,
                            onCopyClick = onCopyClick,
                            onDeleteOverlayClick = { onDeleteClipClick?.invoke() }
                        )
                    }
                    ToolbarMode.S1_S2_PIP -> {
                        PipToolbarContent(
                            isPipItemSelected = isPipItemSelected,
                            isPipVideo = isPipVideo,
                            canSplitPip = canSplitPip,
                            onClearSelection = onClearSelection,
                            onAddOverlayClick = onAddOverlayClick,
                            onSplitClick = onSplitClick,
                            onAnimationClick = onAnimationClick,
                            onDeleteClipClick = onDeleteClipClick,
                            onOpacityClick = onOpacityClick,
                            onBlendClick = onOverlayBlendClick,
                            onAudioFxClick = onPipAudioFxClick,
                            onVolumeClick = onVolumeClick,
                            onSpeedClick = onSpeedClick,
                            onCopyClick = onCopyClick,
                            onRotateClick = onRotateClick,
                            onFlipClick = onFlipClick,
                            onCutoutClick = onPipCutoutClick,
                            onMaskClick = onPipMaskClick,
                            onCropClick = onPipCropClick,
                            onAdjustClick = onPipAdjustClick
                        )
                    }
                    ToolbarMode.S2_PIP_CUTOUT -> {
                        PipCutoutToolbarContent(
                            onBackClick = onClosePipCutoutMenu,
                            onChromaKeyClick = onPipChromaKeyClick
                        )
                    }
                    ToolbarMode.S5_AUDIO_GROUP, ToolbarMode.S6_AUDIO_ITEM -> {
                        AudioToolbarContent(
                            isAudioItemSelected = isAudioItemSelected,
                            canSplitAudio = canSplitAudio,
                            onBackToAudioGroup = onBackToAudioGroup,
                            onClearSelection = onClearSelection,
                            onVolumeClick = onVolumeClick,
                            onAudioFadeClick = onAudioFadeClick,
                            onAudioFxClick = onAudioFxClick,
                            onAnimationClick = onAudioAnimationClick,
                            onSpeedClick = onSpeedClick,
                            onSplitClick = onSplitClick,
                            onCopyClick = onCopyClick,
                            onDeleteAudioClick = onDeleteAudioClick,
                            onAudioSoundsClick = onAudioSoundsClick,
                            onAudioLocalClick = onAudioLocalClick,
                            onAudioEffectsClick = onAudioEffectsClick,
                            onAudioExtractClick = onAudioExtractClick,
                            onAudioRecordClick = onAudioRecordClick
                        )
                    }
                    ToolbarMode.SELECTED_OVERLAY -> {
                        SelectedOverlayToolbar(
                            isPipOverlaySelected = isPipOverlaySelected,
                            isTextOverlaySelected = isTextOverlaySelected,
                            onClearSelection = onClearSelection,
                            onAddOverlayClick = onAddOverlayClick,
                            onEditTextOverlayClick = onEditTextOverlayClick,
                            onAnimationClick = onAnimationClick,
                            onSplitClick = onSplitClick,
                            onCopyClick = onCopyClick,
                            onOpacityClick = onOpacityClick,
                            onRotateClick = onRotateClick,
                            onFlipClick = onFlipClick,
                            onDeleteClipClick = onDeleteClipClick
                        )
                    }
                    ToolbarMode.S0_MAIN -> {
                        MainToolbarContent(
                            hasTextOverlay = hasTextOverlay,
                            onTrimClick = onTrimClick,
                            onTextClick = onTextClick,
                            onAddTextClick = onAddTextClick,
                            onCaptionsClick = onCaptionsClick,
                            onStickerClick = onStickerClick,
                            onMosaicClick = onMosaicClick,
                            onOverlayClick = onOverlayClick,
                            onAudioClick = onAudioClick,
                            onFilterClick = onFilterClick,
                            onEffectClick = onEffectClick,
                            onLockedItemClick = onLockedItemClick
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectedClipToolbar(
    onClearSelection: () -> Unit,
    onSplitClick: () -> Unit,
    onTrimClick: () -> Unit,
    onCropClick: () -> Unit,
    onVolumeClick: () -> Unit,
    onSpeedClick: () -> Unit,
    onAdjustClick: () -> Unit,
    onFilterClick: () -> Unit,
    onEffectClick: () -> Unit,
    onBackgroundClick: () -> Unit,
    onChromaKeyClick: () -> Unit,
    onMaskClick: () -> Unit = {},
    onAudioFxClick: () -> Unit = {},
    onAnimationClick: () -> Unit,
    onRotateClick: () -> Unit,
    onFlipClick: () -> Unit,
    onOpacityClick: () -> Unit,
    onCopyClick: () -> Unit,
    onReplaceClick: () -> Unit,
    onFreezeClick: () -> Unit,
    isReversed: Boolean = false,
    onReverseClick: () -> Unit = {},
    onDeleteClipClick: (() -> Unit)?
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Back / Dismiss button on the far left
        Box(
            modifier = Modifier
                .width(48.dp)
                .fillMaxHeight()
                .clickable { onClearSelection() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = "Dismiss",
                tint = colors.textPrimary,
                modifier = Modifier.size(24.dp)
            )
        }

        // Vertical separator
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(24.dp)
                .background(colors.border)
        )

        // Ordered Main Clip Tools:
        // Trim, Split, Volume, Speed, Delete, Crop, Adjust, followed by other Main Clip tools
        AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
            // 1. Trim
            ToolbarActionButton(
                icon = Icons.Default.ContentCut,
                label = "Trim",
                tint = colors.textPrimary,
                onClick = onTrimClick
            )
            // 2. Split
            ToolbarActionButton(
                icon = Icons.AutoMirrored.Filled.CallSplit,
                label = "Split",
                tint = colors.textPrimary,
                onClick = onSplitClick
            )
            // 3. Volume
            ToolbarActionButton(
                icon = Icons.AutoMirrored.Filled.VolumeUp,
                label = "Volume",
                tint = colors.textPrimary,
                onClick = onVolumeClick
            )
            // 4. Speed
            ToolbarActionButton(
                icon = Icons.Default.Speed,
                label = "Speed",
                tint = colors.textPrimary,
                onClick = onSpeedClick
            )
            // 5. Delete
            ToolbarActionButton(
                icon = Icons.Default.Delete,
                label = "Delete",
                tint = colors.danger,
                onClick = { onDeleteClipClick?.invoke() }
            )
            // 6. Crop
            ToolbarActionButton(
                icon = Icons.Default.Crop,
                label = "Crop",
                tint = colors.textPrimary,
                onClick = onCropClick
            )
            // 7. Adjust
            ToolbarActionButton(
                icon = Icons.Default.Tune,
                label = "Adjust",
                tint = colors.textPrimary,
                onClick = onAdjustClick
            )
            // 8. Filter
            ToolbarActionButton(
                icon = Icons.Default.Palette,
                label = "Filter",
                tint = colors.textPrimary,
                onClick = onFilterClick
            )
            // 9. Effect
            ToolbarActionButton(
                icon = Icons.Default.AutoAwesome,
                label = "Effect",
                tint = colors.textPrimary,
                onClick = onEffectClick
            )
            // 10. Background
            ToolbarActionButton(
                icon = Icons.Default.Wallpaper,
                label = "Background",
                tint = colors.textPrimary,
                minWidth = 58.dp,
                onClick = onBackgroundClick
            )
            // 11. Chroma Key (immediately after Background)
            ToolbarActionButton(
                icon = Icons.Default.Colorize,
                label = "Chroma Key",
                tint = colors.textPrimary,
                minWidth = 64.dp,
                onClick = onChromaKeyClick
            )
            // 12. Mask (main-clip masking + soft feather + invert)
            ToolbarActionButton(
                icon = Icons.Default.CropOriginal,
                label = "Mask",
                tint = colors.textPrimary,
                onClick = onMaskClick
            )
            // 13. Audio FX (5-Band EQ, Voice FX, Denoise, Auto-Duck)
            ToolbarActionButton(
                icon = Icons.Default.GraphicEq,
                label = "Audio FX",
                tint = colors.textPrimary,
                minWidth = 56.dp,
                onClick = onAudioFxClick
            )
            // 14. Animation (In / Out / Loop)
            ToolbarActionButton(
                icon = Icons.Default.Animation,
                label = "Animation",
                tint = colors.textPrimary,
                minWidth = 56.dp,
                onClick = onAnimationClick
            )
            // 13. Rotate
            ToolbarActionButton(
                icon = Icons.AutoMirrored.Filled.RotateRight,
                label = "Rotate",
                tint = colors.textPrimary,
                onClick = onRotateClick
            )
            // 12. Flip
            ToolbarActionButton(
                icon = Icons.Default.Flip,
                label = "Flip",
                tint = colors.textPrimary,
                onClick = onFlipClick
            )
            // 13. Opacity
            ToolbarActionButton(
                icon = Icons.Default.Opacity,
                label = "Opacity",
                tint = colors.textPrimary,
                onClick = onOpacityClick
            )
            // 14. Copy
            ToolbarActionButton(
                icon = Icons.Default.ContentCopy,
                label = "Copy",
                tint = colors.textPrimary,
                onClick = onCopyClick
            )
            // 15. Replace
            ToolbarActionButton(
                icon = Icons.Default.SwapHoriz,
                label = "Replace",
                tint = colors.textPrimary,
                onClick = onReplaceClick
            )
            // 16. Freeze
            ToolbarActionButton(
                icon = Icons.Default.AcUnit,
                label = "Freeze",
                tint = colors.textPrimary,
                onClick = onFreezeClick
            )
            // 17. Reverse (non-destructive toggle; highlighted when reversed)
            ToolbarActionButton(
                icon = Icons.Default.FastRewind,
                label = "Reverse",
                tint = if (isReversed) colors.accent else colors.textPrimary,
                onClick = onReverseClick
            )
        }
    }
}

@Composable
private fun StickerToolbarContent(
    canSplitSticker: Boolean,
    onClearSelection: () -> Unit,
    onAddStickerClick: () -> Unit,
    onAnimationClick: () -> Unit,
    onAdjustClick: () -> Unit,
    onBlendClick: () -> Unit = {},
    onSplitClick: () -> Unit,
    onDeleteClipClick: (() -> Unit)?,
    onReplaceClick: () -> Unit,
    onCopyClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 1. Left ⌄ collapse chevron (returns to S0_NONE)
        Box(
            modifier = Modifier
                .width(48.dp)
                .fillMaxHeight()
                .clickable { onClearSelection() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = "Collapse Sticker",
                tint = colors.textPrimary,
                modifier = Modifier.size(24.dp)
            )
        }

        // Vertical separator
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(24.dp)
                .background(colors.border)
        )

        // Ordered Sticker Tool Actions: Add, Split, Animation, Adjust, Delete, Replace, Copy
        AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
            // 1. Add
            ToolbarActionButton(
                icon = Icons.Default.SentimentSatisfiedAlt,
                label = "Add",
                tint = colors.textPrimary,
                labelColor = colors.textPrimary,
                onClick = onAddStickerClick
            )
            // 2. Split
            ToolbarActionButton(
                icon = Icons.AutoMirrored.Filled.CallSplit,
                label = "Split",
                tint = colors.textPrimary,
                enabled = canSplitSticker,
                onClick = onSplitClick
            )
            // 3. Animation
            ToolbarActionButton(
                icon = Icons.Default.Animation,
                label = "Animation",
                tint = colors.textPrimary,
                minWidth = 56.dp,
                onClick = onAnimationClick
            )
            // 4. Adjust
            ToolbarActionButton(
                icon = Icons.Default.Tune,
                label = "Adjust",
                tint = colors.textPrimary,
                onClick = onAdjustClick
            )
            // 5. Blend
            ToolbarActionButton(
                icon = Icons.Default.Layers,
                label = "Blend",
                tint = colors.textPrimary,
                onClick = onBlendClick
            )
            // 6. Delete
            ToolbarActionButton(
                icon = Icons.Default.Delete,
                label = "Delete",
                tint = colors.textPrimary,
                onClick = { onDeleteClipClick?.invoke() }
            )
            // 6. Replace
            ToolbarActionButton(
                icon = Icons.Default.Cached,
                label = "Replace",
                tint = colors.textPrimary,
                onClick = onReplaceClick
            )
            // 7. Copy
            ToolbarActionButton(
                icon = Icons.Default.ContentCopy,
                label = "Copy",
                tint = colors.textPrimary,
                onClick = onCopyClick
            )
        }
    }
}

@Composable
private fun TextToolbarContent(
    onClearSelection: () -> Unit,
    onAddTextClick: () -> Unit,
    onEditTextOverlayClick: () -> Unit,
    onFontClick: () -> Unit,
    onColorClick: () -> Unit,
    onAnimationClick: () -> Unit,
    onSplitClick: () -> Unit,
    onDeleteClipClick: (() -> Unit)?,
    onAdjustClick: () -> Unit,
    onBlendClick: () -> Unit = {},
    onCopyClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Back / Dismiss button on the far left
        Box(
            modifier = Modifier
                .width(48.dp)
                .fillMaxHeight()
                .clickable { onClearSelection() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = "Dismiss",
                tint = colors.textPrimary,
                modifier = Modifier.size(24.dp)
            )
        }

        // Vertical separator
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(24.dp)
                .background(colors.border)
        )

        // Ordered Text Tool Actions: Add Text, Split, Edit, Font, Delete, Color, Animation, Adjust, Copy
        AdaptiveToolbarActionRow(
            modifier = Modifier.weight(1f),
            edgePadding = 10.dp,
            minSpacing = 12.dp
        ) {
            // 1. Add Text
            ToolbarActionButton(
                icon = Icons.Default.Add,
                label = "Add Text",
                tint = colors.textPrimary,
                labelColor = colors.textPrimary,
                minWidth = 54.dp,
                onClick = onAddTextClick
            )
            // 2. Split
            ToolbarActionButton(
                icon = Icons.AutoMirrored.Filled.CallSplit,
                label = "Split",
                tint = colors.textPrimary,
                onClick = onSplitClick
            )
            // 3. Edit
            ToolbarActionButton(
                icon = Icons.Default.Edit,
                label = "Edit",
                tint = colors.textPrimary,
                onClick = onEditTextOverlayClick
            )
            // 4. Font
            ToolbarActionButton(
                icon = Icons.Default.TextFields,
                label = "Font",
                tint = colors.textPrimary,
                onClick = onFontClick
            )
            // 5. Delete
            ToolbarActionButton(
                icon = Icons.Default.Delete,
                label = "Delete",
                tint = colors.textPrimary,
                onClick = { onDeleteClipClick?.invoke() }
            )
            // 6. Color
            ToolbarActionButton(
                icon = Icons.Default.Palette,
                label = "Color",
                tint = colors.textPrimary,
                onClick = onColorClick
            )
            // 7. Animation
            ToolbarActionButton(
                icon = Icons.Default.Animation,
                label = "Animation",
                tint = colors.textPrimary,
                minWidth = 56.dp,
                onClick = onAnimationClick
            )
            // 8. Adjust
            ToolbarActionButton(
                icon = Icons.Default.Tune,
                label = "Adjust",
                tint = colors.textPrimary,
                onClick = onAdjustClick
            )
            // 9. Blend
            ToolbarActionButton(
                icon = Icons.Default.Layers,
                label = "Blend",
                tint = colors.textPrimary,
                onClick = onBlendClick
            )
            // 10. Copy
            ToolbarActionButton(
                icon = Icons.Default.ContentCopy,
                label = "Copy",
                tint = colors.textPrimary,
                onClick = onCopyClick
            )
        }
    }
}

@Composable
private fun FilterEffectToolbarContent(
    isFilter: Boolean,
    onClearSelection: () -> Unit,
    onAddClick: () -> Unit,
    onEditClick: () -> Unit,
    onAdjustClick: () -> Unit = {},
    onAnimationClick: () -> Unit = {},
    onSplitClick: () -> Unit,
    onCopyClick: () -> Unit,
    onDeleteOverlayClick: () -> Unit
) {
    val colors = FlowCutTheme.colors

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 1. Back / Dismiss button on the far left
        Box(
            modifier = Modifier
                .width(48.dp)
                .fillMaxHeight()
                .clickable { onClearSelection() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = "Dismiss",
                tint = colors.textPrimary,
                modifier = Modifier.size(24.dp)
            )
        }

        // Vertical separator
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(24.dp)
                .background(colors.border)
        )

        AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
            ToolbarActionButton(
                icon = Icons.Default.Add,
                label = "Add",
                tint = colors.textPrimary,
                onClick = onAddClick
            )
            ToolbarActionButton(
                icon = if (isFilter) Icons.Default.Palette else Icons.Default.AutoAwesome,
                label = "Edit",
                tint = colors.textPrimary,
                onClick = onEditClick
            )
            ToolbarActionButton(
                icon = Icons.Default.Tune,
                label = "Adjust",
                tint = colors.textPrimary,
                onClick = onAdjustClick
            )
            ToolbarActionButton(
                icon = Icons.Default.Animation,
                label = "Animation",
                tint = colors.textPrimary,
                minWidth = 56.dp,
                onClick = onAnimationClick
            )
            ToolbarActionButton(
                icon = Icons.AutoMirrored.Filled.CallSplit,
                label = "Split",
                tint = colors.textPrimary,
                onClick = onSplitClick
            )
            ToolbarActionButton(
                icon = Icons.Default.ContentCopy,
                label = "Copy",
                tint = colors.textPrimary,
                onClick = onCopyClick
            )
            ToolbarActionButton(
                icon = Icons.Default.Delete,
                label = "Delete",
                tint = colors.textPrimary,
                onClick = onDeleteOverlayClick
            )
        }
    }
}

@Composable
private fun MosaicToolbarContent(
    onClearSelection: () -> Unit,
    onAddClick: () -> Unit,
    onEditClick: () -> Unit,
    onAdjustClick: () -> Unit = {},
    onAnimationClick: () -> Unit = {},
    onSplitClick: () -> Unit,
    onCopyClick: () -> Unit,
    onDeleteOverlayClick: () -> Unit
) {
    val colors = FlowCutTheme.colors

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 1. Back / Dismiss button on the far left (⌄)
        Box(
            modifier = Modifier
                .width(48.dp)
                .fillMaxHeight()
                .clickable { onClearSelection() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = "Dismiss",
                tint = colors.textPrimary,
                modifier = Modifier.size(24.dp)
            )
        }

        // Vertical separator
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(24.dp)
                .background(colors.border)
        )

        AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
            ToolbarActionButton(
                icon = Icons.Default.Add,
                label = "Add",
                tint = colors.textPrimary,
                onClick = onAddClick
            )
            ToolbarActionButton(
                icon = Icons.Filled.GridOn,
                label = "Style",
                tint = colors.textPrimary,
                onClick = onEditClick
            )
            ToolbarActionButton(
                icon = Icons.Default.Tune,
                label = "Adjust",
                tint = colors.textPrimary,
                onClick = onAdjustClick
            )
            ToolbarActionButton(
                icon = Icons.Default.Animation,
                label = "Animation",
                tint = colors.textPrimary,
                minWidth = 56.dp,
                onClick = onAnimationClick
            )
            ToolbarActionButton(
                icon = Icons.AutoMirrored.Filled.CallSplit,
                label = "Split",
                tint = colors.textPrimary,
                onClick = onSplitClick
            )
            ToolbarActionButton(
                icon = Icons.Default.ContentCopy,
                label = "Copy",
                tint = colors.textPrimary,
                onClick = onCopyClick
            )
            ToolbarActionButton(
                icon = Icons.Default.Delete,
                label = "Delete",
                tint = colors.textPrimary,
                onClick = onDeleteOverlayClick
            )
        }
    }
}

@Composable
private fun PipCutoutToolbarContent(
    onBackClick: () -> Unit,
    onChromaKeyClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Back chevron returning to the PIP toolbar
        Box(
            modifier = Modifier
                .width(48.dp)
                .fillMaxHeight()
                .clickable { onBackClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back to PIP Tools",
                tint = colors.textPrimary,
                modifier = Modifier.size(22.dp)
            )
        }

        // Vertical separator
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(24.dp)
                .background(colors.border)
        )

        // Cutout tool menu (adapts cleanly for 1, 2, 3, or more options)
        AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
            ToolbarActionButton(
                icon = Icons.Default.Colorize,
                label = "Chroma Key",
                tint = colors.textPrimary,
                minWidth = 64.dp,
                onClick = onChromaKeyClick
            )
        }
    }
}

@Composable
private fun PipToolbarContent(
    isPipItemSelected: Boolean,
    isPipVideo: Boolean,
    canSplitPip: Boolean,
    onClearSelection: () -> Unit,
    onAddOverlayClick: () -> Unit,
    onSplitClick: () -> Unit,
    onAnimationClick: () -> Unit,
    onDeleteClipClick: (() -> Unit)?,
    onOpacityClick: () -> Unit,
    onBlendClick: () -> Unit = {},
    onAudioFxClick: () -> Unit = {},
    onVolumeClick: () -> Unit,
    onSpeedClick: () -> Unit,
    onCopyClick: () -> Unit,
    onRotateClick: () -> Unit,
    onFlipClick: () -> Unit,
    onCutoutClick: () -> Unit = {},
    onMaskClick: () -> Unit = {},
    onCropClick: () -> Unit = {},
    onAdjustClick: () -> Unit = {}
) {
    val colors = FlowCutTheme.colors
    val itemToolsEnabled = isPipItemSelected
    val volumeSpeedEnabled = isPipItemSelected && isPipVideo
    val splitEnabled = isPipItemSelected && canSplitPip
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
                // 1. Left ⌄ collapse chevron (returns to S0_NONE)
                Box(
                    modifier = Modifier
                        .width(48.dp)
                        .fillMaxHeight()
                        .clickable { onClearSelection() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Collapse PIP",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }

                // Vertical separator
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(24.dp)
                        .background(colors.border)
                )

                // Ordered PIP / Overlay Tool Actions:
                // Add, Split, Speed, Volume, Delete, Crop, Animation, Adjust, Copy, Mask, Cutout, Opacity, Rotate, Flip
                AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
                    // 1. Add (ALWAYS enabled in both S1 and S2)
                    ToolbarActionButton(
                        icon = Icons.Default.AddPhotoAlternate,
                        label = "Add",
                        tint = colors.textPrimary,
                        onClick = onAddOverlayClick
                    )
                    // 2. Split
                    ToolbarActionButton(
                        icon = Icons.AutoMirrored.Filled.CallSplit,
                        label = "Split",
                        tint = colors.textPrimary,
                        enabled = splitEnabled,
                        onClick = onSplitClick
                    )
                    // 3. Speed
                    ToolbarActionButton(
                        icon = Icons.Default.Speed,
                        label = "Speed",
                        tint = colors.textPrimary,
                        enabled = volumeSpeedEnabled,
                        onClick = onSpeedClick
                    )
                    // 4. Volume
                    ToolbarActionButton(
                        icon = Icons.AutoMirrored.Filled.VolumeUp,
                        label = "Volume",
                        tint = colors.textPrimary,
                        enabled = volumeSpeedEnabled,
                        onClick = onVolumeClick
                    )
                    // 5. Delete
                    ToolbarActionButton(
                        icon = Icons.Default.Delete,
                        label = "Delete",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = { onDeleteClipClick?.invoke() }
                    )
                    // 6. Crop
                    ToolbarActionButton(
                        icon = Icons.Default.Crop,
                        label = "Crop",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onCropClick
                    )
                    // 7. Animation
                    ToolbarActionButton(
                        icon = Icons.Default.Animation,
                        label = "Animation",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        minWidth = 56.dp,
                        onClick = onAnimationClick
                    )
                    // 8. Adjust
                    ToolbarActionButton(
                        icon = Icons.Default.Tune,
                        label = "Adjust",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onAdjustClick
                    )
                    // 9. Copy
                    ToolbarActionButton(
                        icon = Icons.Default.ContentCopy,
                        label = "Copy",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onCopyClick
                    )
                    // 10. Mask
                    ToolbarActionButton(
                        icon = Icons.Default.CropOriginal,
                        label = "Mask",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onMaskClick
                    )
                    // 11. Cutout
                    ToolbarActionButton(
                        icon = Icons.Default.AutoFixHigh,
                        label = "Cutout",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onCutoutClick
                    )
                    // 12. Opacity
                    ToolbarActionButton(
                        icon = Icons.Default.Opacity,
                        label = "Opacity",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onOpacityClick
                    )
                    // 13. Blend
                    ToolbarActionButton(
                        icon = Icons.Default.Layers,
                        label = "Blend",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onBlendClick
                    )
                    // 14. Audio FX (Video PiP EQ / Voice FX / Denoise / Auto-Duck)
                    ToolbarActionButton(
                        icon = Icons.Default.GraphicEq,
                        label = "Audio FX",
                        tint = colors.textPrimary,
                        enabled = volumeSpeedEnabled,
                        minWidth = 56.dp,
                        onClick = onAudioFxClick
                    )
                    // 15. Rotate
                    ToolbarActionButton(
                        icon = Icons.AutoMirrored.Filled.RotateRight,
                        label = "Rotate",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onRotateClick
                    )
                    // 14. Flip
                    ToolbarActionButton(
                        icon = Icons.Default.Flip,
                        label = "Flip",
                        tint = colors.textPrimary,
                        enabled = itemToolsEnabled,
                        onClick = onFlipClick
                    )
                }
            }
}

@Composable
private fun AudioToolbarContent(
    isAudioItemSelected: Boolean,
    canSplitAudio: Boolean,
    onBackToAudioGroup: () -> Unit,
    onClearSelection: () -> Unit,
    onVolumeClick: () -> Unit,
    onAudioFadeClick: () -> Unit,
    onAudioFxClick: () -> Unit = {},
    onAnimationClick: () -> Unit = {},
    onSpeedClick: () -> Unit,
    onSplitClick: () -> Unit,
    onCopyClick: () -> Unit,
    onDeleteAudioClick: () -> Unit,
    onAudioSoundsClick: () -> Unit,
    onAudioLocalClick: () -> Unit,
    onAudioEffectsClick: () -> Unit,
    onAudioExtractClick: () -> Unit,
    onAudioRecordClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    if (isAudioItemSelected) {
        // S6 Selected Audio Item Toolbar: Add, Split, Speed, Volume, Delete, Fade, Animation, Copy
        val splitEnabled = canSplitAudio
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left ⌄ chevron (steps back to S5_AUDIO_GROUP)
            Box(
                modifier = Modifier
                    .width(48.dp)
                    .fillMaxHeight()
                    .clickable { onBackToAudioGroup() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "Back to Audio",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(24.dp)
                )
            }

            // Vertical separator
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(24.dp)
                    .background(colors.border)
            )

            AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
                // 1. Add (switches to S5_AUDIO_GROUP to add Sounds/Local/Effects/Extract/Record)
                ToolbarActionButton(
                    icon = Icons.Default.Add,
                    label = "Add",
                    tint = colors.accent,
                    onClick = onBackToAudioGroup
                )
                // 2. Split
                ToolbarActionButton(
                    icon = Icons.AutoMirrored.Filled.CallSplit,
                    label = "Split",
                    tint = colors.textPrimary,
                    enabled = splitEnabled,
                    onClick = onSplitClick
                )
                // 3. Speed
                ToolbarActionButton(
                    icon = Icons.Default.Speed,
                    label = "Speed",
                    tint = colors.textPrimary,
                    onClick = onSpeedClick
                )
                // 4. Volume
                ToolbarActionButton(
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    label = "Volume",
                    tint = colors.textPrimary,
                    onClick = onVolumeClick
                )
                // 5. Delete
                ToolbarActionButton(
                    icon = Icons.Default.Delete,
                    label = "Delete",
                    tint = colors.danger,
                    onClick = onDeleteAudioClick
                )
                // 6. Fade
                ToolbarActionButton(
                    icon = Icons.Default.LinearScale,
                    label = "Fade",
                    tint = colors.textPrimary,
                    onClick = onAudioFadeClick
                )
                // 7. Audio FX (5-Band EQ, Voice FX, Denoise, Auto-Duck)
                ToolbarActionButton(
                    icon = Icons.Default.GraphicEq,
                    label = "Audio FX",
                    tint = colors.textPrimary,
                    minWidth = 56.dp,
                    onClick = onAudioFxClick
                )
                // 8. Animation (In / Out / Loop audio envelope)
                ToolbarActionButton(
                    icon = Icons.Default.Animation,
                    label = "Animation",
                    tint = colors.textPrimary,
                    minWidth = 56.dp,
                    onClick = onAnimationClick
                )
                // 8. Copy
                ToolbarActionButton(
                    icon = Icons.Default.ContentCopy,
                    label = "Copy",
                    tint = colors.textPrimary,
                    onClick = onCopyClick
                )
            }
        }
    } else {
        // S5 Audio Group Toolbar: Local, Effects, Extract, Record
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left ⌄ dismiss chevron (returns to S0_NONE)
            Box(
                modifier = Modifier
                    .width(48.dp)
                    .fillMaxHeight()
                    .clickable { onClearSelection() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "Collapse Audio",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(24.dp)
                )
            }

            // Vertical separator
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(24.dp)
                    .background(colors.border)
            )

            AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
                // 1. Local
                ToolbarActionButton(
                    icon = Icons.Default.FolderOpen,
                    label = "Local",
                    tint = colors.textPrimary,
                    onClick = onAudioLocalClick
                )
                // 3. Effects
                ToolbarActionButton(
                    icon = Icons.Default.GraphicEq,
                    label = "Effects",
                    tint = colors.textPrimary,
                    onClick = onAudioEffectsClick
                )
                // 4. Extract
                ToolbarActionButton(
                    icon = Icons.Default.VideoFile,
                    label = "Extract",
                    tint = colors.textPrimary,
                    onClick = onAudioExtractClick
                )
                // 4. Record
                ToolbarActionButton(
                    icon = Icons.Default.Mic,
                    label = "Record",
                    tint = colors.accent,
                    onClick = onAudioRecordClick
                )
            }
        }
    }
}

@Composable
private fun SelectedOverlayToolbar(
    isPipOverlaySelected: Boolean,
    isTextOverlaySelected: Boolean,
    onClearSelection: () -> Unit,
    onAddOverlayClick: () -> Unit,
    onEditTextOverlayClick: () -> Unit,
    onAnimationClick: () -> Unit = {},
    onSplitClick: () -> Unit,
    onCopyClick: () -> Unit,
    onOpacityClick: () -> Unit,
    onRotateClick: () -> Unit,
    onFlipClick: () -> Unit,
    onDeleteClipClick: (() -> Unit)?
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
                // 1. Back / Dismiss button on the far left
                Box(
                    modifier = Modifier
                        .width(48.dp)
                        .fillMaxHeight()
                        .clickable { onClearSelection() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Dismiss",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }

                // Vertical separator
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(24.dp)
                        .background(colors.border)
                )

                // Actions: ADD (for PIP), EDIT (for text), SPLIT, COPY, OPACITY, ROTATE, FLIP, DELETE
                AdaptiveToolbarActionRow(modifier = Modifier.weight(1f)) {
                    // Add Action (for PIP overlays)
                    if (isPipOverlaySelected || !isTextOverlaySelected) {
                        Column(
                            modifier = Modifier
                                .widthIn(min = 52.dp)
                                .fillMaxHeight()
                                .clickable { onAddOverlayClick() }
                                .padding(horizontal = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.AddPhotoAlternate,
                                contentDescription = "ADD",
                                tint = colors.accent,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "ADD",
                                color = colors.accent,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    // Edit Action (when Text overlay is selected)
                    if (isTextOverlaySelected) {
                        Column(
                            modifier = Modifier
                                .widthIn(min = 52.dp)
                                .fillMaxHeight()
                                .clickable { onEditTextOverlayClick() }
                                .padding(horizontal = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = "EDIT",
                                tint = colors.accent,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "EDIT",
                                color = colors.accent,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    // Animation Action
                    ToolbarActionButton(
                        icon = Icons.Default.Animation,
                        label = "Animation",
                        tint = colors.textPrimary,
                        minWidth = 56.dp,
                        onClick = onAnimationClick
                    )

                    // Split Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onSplitClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.CallSplit,
                            contentDescription = "SPLIT",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "SPLIT",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Copy Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onCopyClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "COPY",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "COPY",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Opacity Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onOpacityClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Opacity,
                            contentDescription = "OPACITY",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "OPACITY",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Rotate Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onRotateClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.RotateRight,
                            contentDescription = "ROTATE",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "ROTATE",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Flip Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onFlipClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Flip,
                            contentDescription = "FLIP",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "FLIP",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Delete Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onDeleteClipClick?.invoke() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "DELETE",
                            tint = colors.danger,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "DELETE",
                            color = colors.danger,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

}

@Composable
private fun MainToolbarContent(
    hasTextOverlay: Boolean = false,
    onTrimClick: () -> Unit,
    onTextClick: () -> Unit,
    onAddTextClick: () -> Unit = onTextClick,
    onCaptionsClick: () -> Unit = {},
    onStickerClick: () -> Unit,
    onMosaicClick: () -> Unit,
    onOverlayClick: () -> Unit,
    onAudioClick: () -> Unit,
    onFilterClick: () -> Unit,
    onEffectClick: () -> Unit,
    onLockedItemClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    // Ordered Main Toolbar: Trim, Audio, Text, Caption, Sticker, Overlay, Filter, Effect, Mosaic
    AdaptiveToolbarActionRow(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
    ) {
        // 1. Trim
        ToolbarActionButton(
            icon = Icons.Default.ContentCut,
            label = "Trim",
            tint = colors.textPrimary,
            onClick = onTrimClick
        )
        // 2. Audio
        ToolbarActionButton(
            icon = Icons.Default.MusicNote,
            label = "Audio",
            tint = colors.textPrimary,
            onClick = onAudioClick
        )
        // 3. Text
        ToolbarActionButton(
            icon = Icons.Default.TextFields,
            label = "Text",
            tint = colors.textPrimary,
            onClick = onTextClick
        )
        // 4. Caption
        ToolbarActionButton(
            icon = Icons.Default.Subtitles,
            label = "Caption",
            tint = colors.textPrimary,
            onClick = onCaptionsClick
        )
        // 5. Sticker
        ToolbarActionButton(
            icon = Icons.Default.EmojiEmotions,
            label = "Sticker",
            tint = colors.textPrimary,
            onClick = onStickerClick
        )
        // 5. Overlay
        ToolbarActionButton(
            icon = Icons.Default.Layers,
            label = "Overlay",
            tint = colors.textPrimary,
            onClick = onOverlayClick
        )
        // 6. Filter
        ToolbarActionButton(
            icon = Icons.Default.Palette,
            label = "Filter",
            tint = colors.textPrimary,
            onClick = onFilterClick
        )
        // 7. Effect
        ToolbarActionButton(
            icon = Icons.Default.AutoAwesome,
            label = "Effect",
            tint = colors.textPrimary,
            onClick = onEffectClick
        )
        // 8. Mosaic
        ToolbarActionButton(
            icon = Icons.Filled.GridOn,
            label = "Mosaic",
            tint = colors.textPrimary,
            onClick = onMosaicClick
        )
    }
}
