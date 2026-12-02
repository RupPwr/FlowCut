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
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Animation
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.CropOriginal
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.EmojiEmotions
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object ToolbarOrderingSpec {
    val MAIN_TOOLS: List<String> = listOf(
        "Trim",
        "Audio",
        "Text",
        "Sticker",
        "Overlay",
        "Filter",
        "Effect",
        "Mosaic"
    )

    val TEXT_OPTIONS: List<String> = listOf(
        "Add Text",
        "Split",
        "Edit",
        "Font",
        "Delete",
        "Color",
        "Animation",
        "Adjust",
        "Copy"
    )

    val STICKER_OPTIONS: List<String> = listOf(
        "Add",
        "Split",
        "Animation",
        "Adjust",
        "Delete",
        "Replace",
        "Copy"
    )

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
        "Copy",
        "Caption"
    )

    val AUDIO_GROUP_OPTIONS: List<String> = listOf(
        "Sounds",
        "Local",
        "Effects",
        "Extract",
        "Record",
        "Caption"
    )
}

enum class ToolbarMode {
    S0_MAIN,
    S1_S2_PIP,
    S3_STICKER,
    S4_TEXT,
    S5_AUDIO_GROUP,
    S6_AUDIO_ITEM,
    S7_FILTER_EFFECT,
    S8_MOSAIC,
    MAIN_CLIP,
    SELECTED_OVERLAY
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
    onRotateClick: () -> Unit = {},
    onFlipClick: () -> Unit = {},
    onOpacityClick: () -> Unit = {},
    onCopyClick: () -> Unit = {},
    onReplaceClick: () -> Unit = {},
    onFreezeClick: () -> Unit = {},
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
    onPipCutoutClick: () -> Unit = {},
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
                            onRotateClick = onRotateClick,
                            onFlipClick = onFlipClick,
                            onOpacityClick = onOpacityClick,
                            onCopyClick = onCopyClick,
                            onReplaceClick = onReplaceClick,
                            onFreezeClick = onFreezeClick,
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
                    ToolbarMode.S5_AUDIO_GROUP, ToolbarMode.S6_AUDIO_ITEM -> {
                        AudioToolbarContent(
                            isAudioItemSelected = isAudioItemSelected,
                            canSplitAudio = canSplitAudio,
                            onBackToAudioGroup = onBackToAudioGroup,
                            onClearSelection = onClearSelection,
                            onVolumeClick = onVolumeClick,
                            onAudioFadeClick = onAudioFadeClick,
                            onSpeedClick = onSpeedClick,
                            onSplitClick = onSplitClick,
                            onCopyClick = onCopyClick,
                            onDeleteAudioClick = onDeleteAudioClick,
                            onAudioSoundsClick = onAudioSoundsClick,
                            onAudioLocalClick = onAudioLocalClick,
                            onAudioEffectsClick = onAudioEffectsClick,
                            onAudioExtractClick = onAudioExtractClick,
                            onAudioRecordClick = onAudioRecordClick,
                            onCaptionsClick = onCaptionsClick
                        )
                    }
                    ToolbarMode.SELECTED_OVERLAY -> {
                        SelectedOverlayToolbar(
                            isPipOverlaySelected = isPipOverlaySelected,
                            isTextOverlaySelected = isTextOverlaySelected,
                            onClearSelection = onClearSelection,
                            onAddOverlayClick = onAddOverlayClick,
                            onEditTextOverlayClick = onEditTextOverlayClick,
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
    onRotateClick: () -> Unit,
    onFlipClick: () -> Unit,
    onOpacityClick: () -> Unit,
    onCopyClick: () -> Unit,
    onReplaceClick: () -> Unit,
    onFreezeClick: () -> Unit,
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

                // Actions: SPLIT, TRIM, VOLUME, ROTATE, FLIP, and DELETE
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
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

                    // Trim Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onTrimClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCut,
                            contentDescription = "TRIM",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "TRIM",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Crop Action (Aspect Ratio + Real-Time Rotation Ruler)
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onCropClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Crop,
                            contentDescription = "CROP",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "CROP",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Volume Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onVolumeClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = "VOLUME",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "VOLUME",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Speed Action (0.2x to 10.0x)
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onSpeedClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Speed,
                            contentDescription = "SPEED",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "SPEED",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Adjust Action (Color Adjust: Brightness, Contrast, Saturation, etc.)
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onAdjustClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "ADJUST",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "ADJUST",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Filter Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onFilterClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Palette,
                            contentDescription = "FILTER",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "FILTER",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Effect Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onEffectClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = "EFFECT",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "EFFECT",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Background Action (Blur / Solid Color Canvas Background)
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onBackgroundClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Wallpaper,
                            contentDescription = "BG",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "BG",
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

                    // Opacity Action (0% to 100%)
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

                    // Copy (Duplicate) Action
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

                    // Replace Action
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onReplaceClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.SwapHoriz,
                            contentDescription = "REPLACE",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "REPLACE",
                            color = colors.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Freeze Action (3.0s Still Frame)
                    Column(
                        modifier = Modifier
                            .widthIn(min = 52.dp)
                            .fillMaxHeight()
                            .clickable { onFreezeClick() }
                            .padding(horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AcUnit,
                            contentDescription = "FREEZE",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "FREEZE",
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
private fun StickerToolbarContent(
    canSplitSticker: Boolean,
    onClearSelection: () -> Unit,
    onAddStickerClick: () -> Unit,
    onAnimationClick: () -> Unit,
    onAdjustClick: () -> Unit,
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
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 1. Add
            ToolbarActionButton(
                icon = Icons.Default.SentimentSatisfiedAlt,
                label = "Add",
                tint = colors.accent,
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
            // 5. Delete
            ToolbarActionButton(
                icon = Icons.Default.Delete,
                label = "Delete",
                tint = colors.danger,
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
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 1. Add Text
            ToolbarActionButton(
                icon = Icons.Default.Add,
                label = "Add Text",
                tint = colors.accent,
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
                tint = colors.accent,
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
                tint = colors.danger,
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
            // 9. Copy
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
    onSplitClick: () -> Unit,
    onCopyClick: () -> Unit,
    onDeleteOverlayClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val accentColor = if (isFilter) Color(0xFF06B6D4) else Color(0xFFA855F7)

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

        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ToolbarActionButton(
                icon = Icons.Default.Add,
                label = "Add",
                tint = accentColor,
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
                tint = colors.danger,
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
    onSplitClick: () -> Unit,
    onCopyClick: () -> Unit,
    onDeleteOverlayClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val accentColor = colors.accent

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

        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ToolbarActionButton(
                icon = Icons.Default.Add,
                label = "Add",
                tint = accentColor,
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
                tint = colors.danger,
                onClick = onDeleteOverlayClick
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
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 1. Add (ALWAYS enabled in both S1 and S2)
                    ToolbarActionButton(
                        icon = Icons.Default.AddPhotoAlternate,
                        label = "Add",
                        tint = colors.accent,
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
                        tint = colors.danger,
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
                    // 13. Rotate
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
    onSpeedClick: () -> Unit,
    onSplitClick: () -> Unit,
    onCopyClick: () -> Unit,
    onDeleteAudioClick: () -> Unit,
    onAudioSoundsClick: () -> Unit,
    onAudioLocalClick: () -> Unit,
    onAudioEffectsClick: () -> Unit,
    onAudioExtractClick: () -> Unit,
    onAudioRecordClick: () -> Unit,
    onCaptionsClick: () -> Unit = {}
) {
    val colors = FlowCutTheme.colors
    if (isAudioItemSelected) {
        // S6 Selected Audio Item Toolbar: Add, Split, Speed, Volume, Delete, Fade, Copy, Caption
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

            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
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
                // 7. Copy
                ToolbarActionButton(
                    icon = Icons.Default.ContentCopy,
                    label = "Copy",
                    tint = colors.textPrimary,
                    onClick = onCopyClick
                )
                // 8. Caption
                ToolbarActionButton(
                    icon = Icons.Default.Subtitles,
                    label = "Caption",
                    tint = colors.textPrimary,
                    onClick = onCaptionsClick
                )
            }
        }
    } else {
        // S5 Audio Group Toolbar: Sounds, Local, Effects, Extract, Record, Caption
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

            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 1. Sounds
                ToolbarActionButton(
                    icon = Icons.Default.LibraryMusic,
                    label = "Sounds",
                    tint = colors.accent,
                    onClick = onAudioSoundsClick
                )
                // 2. Local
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
                // 5. Record
                ToolbarActionButton(
                    icon = Icons.Default.Mic,
                    label = "Record",
                    tint = colors.accent,
                    onClick = onAudioRecordClick
                )
                // 6. Caption
                ToolbarActionButton(
                    icon = Icons.Default.Subtitles,
                    label = "Caption",
                    tint = colors.textPrimary,
                    onClick = onCaptionsClick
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
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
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
    onStickerClick: () -> Unit,
    onMosaicClick: () -> Unit,
    onOverlayClick: () -> Unit,
    onAudioClick: () -> Unit,
    onFilterClick: () -> Unit,
    onEffectClick: () -> Unit,
    onLockedItemClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    // Ordered Main Toolbar: Trim, Audio, Text, Sticker, Overlay, Filter, Effect, Mosaic
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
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
            onClick = {
                if (!hasTextOverlay) {
                    onAddTextClick()
                } else {
                    onTextClick()
                }
            }
        )
        // 4. Sticker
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
