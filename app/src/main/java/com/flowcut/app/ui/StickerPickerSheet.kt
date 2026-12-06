package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.rounded.Celebration
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.EmojiFlags
import androidx.compose.material.icons.rounded.EmojiFoodBeverage
import androidx.compose.material.icons.rounded.EmojiNature
import androidx.compose.material.icons.rounded.EmojiObjects
import androidx.compose.material.icons.rounded.EmojiPeople
import androidx.compose.material.icons.rounded.EmojiSymbols
import androidx.compose.material.icons.rounded.EmojiTransportation
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val customStickerThumbCache = LruCache<String, ImageBitmap>(24)

/**
 * Pure UI specification for [StickerPickerSheet].
 * Uses a natural adaptive Android keyboard emoji layout (never restricted to fixed columns)
 * with zero unnecessary background boxes behind unselected stickers or action items.
 */
object StickerPickerUiSpec {
    const val USE_ADAPTIVE_KEYBOARD_LAYOUT = true
    const val SHOW_UNSELECTED_STICKER_BACKGROUND = false
    const val SHOW_CUSTOM_ACTION_BACKGROUND = false

    val EMOJI_CELL_MIN_SIZE = 46.dp
    val CUSTOM_CELL_MIN_SIZE = 62.dp
    val EMOJI_HORIZONTAL_SPACING = 2.dp
    val EMOJI_VERTICAL_SPACING = 4.dp
    val CUSTOM_GRID_SPACING = 6.dp
    val CATEGORY_TAB_SPACING = 4.dp
    val SHEET_HORIZONTAL_PADDING = 10.dp
    val SHEET_TOP_PADDING = 8.dp
    val SHEET_BOTTOM_PADDING = 4.dp
    val SECTION_SPACING = 6.dp

    /**
     * Computes how many adaptive sticker columns fit naturally in [availableWidthDp]
     * without locking to a fixed column count.
     */
    fun computeAdaptiveColumns(
        availableWidthDp: Float,
        minCellSizeDp: Float = EMOJI_CELL_MIN_SIZE.value,
        spacingDp: Float = EMOJI_HORIZONTAL_SPACING.value
    ): Int {
        val usable = availableWidthDp - (SHEET_HORIZONTAL_PADDING.value * 2f)
        if (usable <= 0f || minCellSizeDp <= 0f) return 1
        return ((usable + spacingDp) / (minCellSizeDp + spacingDp)).toInt().coerceAtLeast(1)
    }
}

internal fun stickerCategoryIcon(category: StickerCategory): androidx.compose.ui.graphics.vector.ImageVector {
    return when (category) {
        StickerCategory.CUSTOM -> Icons.Rounded.Star
        StickerCategory.RECENT -> Icons.Rounded.Schedule
        StickerCategory.SMILEYS -> Icons.Rounded.EmojiEmotions
        StickerCategory.PEOPLE -> Icons.Rounded.EmojiPeople
        StickerCategory.NATURE -> Icons.Rounded.EmojiNature
        StickerCategory.FOOD -> Icons.Rounded.EmojiFoodBeverage
        StickerCategory.TRAVEL -> Icons.Rounded.EmojiTransportation
        StickerCategory.ACTIVITY -> Icons.Rounded.Celebration
        StickerCategory.OBJECTS -> Icons.Rounded.EmojiObjects
        StickerCategory.SYMBOLS -> Icons.Rounded.EmojiSymbols
        StickerCategory.FLAGS -> Icons.Rounded.EmojiFlags
    }
}

/**
 * Clean Sticker Picker Bottom Sheet arranged like a native Android Keyboard Emoji picker:
 * 1. Compact icon-only category strip across Custom, Recent, and all 9 standard Unicode categories.
 * 2. Natural adaptive width-filling emoji layout with zero unnecessary background boxes.
 * 3. Single-tap instant live preview; permanent commit ONLY on tapping Done, rollback on Cancel.
 */
@Composable
fun StickerPickerSheet(
    onSelectSticker: (stickerGlyph: String) -> Unit,
    onAddImageClick: () -> Unit,
    onDismiss: () -> Unit,
    isReplaceMode: Boolean = false,
    customImageStickers: List<String> = emptyList(),
    customEmojiStickers: List<String> = emptyList(),
    recentEmojiStickers: List<String> = emptyList(),
    newlyImportedStickerPath: String? = null,
    onConsumeNewlyImportedSticker: () -> Unit = {},
    onSelectImageSticker: (filePath: String) -> Unit = {},
    onPreviewSticker: (stickerGlyph: String) -> Unit = {},
    onPreviewImageSticker: (filePath: String) -> Unit = {},
    onClearPreview: () -> Unit = {},
    onAddCustomEmoji: (rawInput: String) -> Unit = {},
    onDeleteCustomImageSticker: (filePath: String) -> Unit = {},
    onDeleteCustomEmoji: (glyph: String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors

    var activeCategory by remember { mutableStateOf(StickerCategory.SMILEYS) }
    var selectedSticker by remember { mutableStateOf<SelectedSticker?>(null) }
    var isManageMode by remember { mutableStateOf(false) }
    var showAddKeyboardEmojiDialog by remember { mutableStateOf(false) }

    val emojiGridState = rememberLazyGridState()
    val customGridState = rememberLazyGridState()

    fun selectAndPreview(target: SelectedSticker) {
        selectedSticker = target
        when (target) {
            is SelectedSticker.Emoji -> onPreviewSticker(target.glyph)
            is SelectedSticker.ImageFile -> onPreviewImageSticker(target.path)
        }
    }

    fun applySelected(target: SelectedSticker) {
        when (target) {
            is SelectedSticker.Emoji -> onSelectSticker(target.glyph)
            is SelectedSticker.ImageFile -> onSelectImageSticker(target.path)
        }
    }

    // When user imports a new sticker image from Gallery, jump to Custom tab and preview it immediately
    LaunchedEffect(newlyImportedStickerPath) {
        if (!newlyImportedStickerPath.isNullOrBlank()) {
            activeCategory = StickerCategory.CUSTOM
            isManageMode = false
            selectAndPreview(SelectedSticker.ImageFile(newlyImportedStickerPath))
            onConsumeNewlyImportedSticker()
        }
    }

    // Reset emoji scroll position when switching emoji category tabs
    LaunchedEffect(activeCategory) {
        if (activeCategory != StickerCategory.CUSTOM) {
            isManageMode = false
            emojiGridState.scrollToItem(0)
        }
    }

    val totalCustomCount = customImageStickers.size + customEmojiStickers.size
    LaunchedEffect(totalCustomCount) {
        if (totalCustomCount == 0 && isManageMode) {
            isManageMode = false
        }
    }

    val visibleCategories = remember(recentEmojiStickers.isNotEmpty()) {
        buildList {
            add(StickerCategory.CUSTOM)
            if (recentEmojiStickers.isNotEmpty()) {
                add(StickerCategory.RECENT)
            }
            add(StickerCategory.SMILEYS)
            add(StickerCategory.PEOPLE)
            add(StickerCategory.NATURE)
            add(StickerCategory.FOOD)
            add(StickerCategory.TRAVEL)
            add(StickerCategory.ACTIVITY)
            add(StickerCategory.OBJECTS)
            add(StickerCategory.SYMBOLS)
            add(StickerCategory.FLAGS)
        }
    }

    BackHandler {
        if (showAddKeyboardEmojiDialog) {
            showAddKeyboardEmojiDialog = false
        } else if (isManageMode) {
            isManageMode = false
        } else {
            onDismiss()
        }
    }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onDismiss,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = StickerPickerUiSpec.SHEET_HORIZONTAL_PADDING,
                    end = StickerPickerUiSpec.SHEET_HORIZONTAL_PADDING,
                    top = StickerPickerUiSpec.SHEET_TOP_PADDING,
                    bottom = StickerPickerUiSpec.SHEET_BOTTOM_PADDING
                ),
            verticalArrangement = Arrangement.spacedBy(StickerPickerUiSpec.SECTION_SPACING)
        ) {
            // 1. Scrollable Icon-Only Category Strip (Custom | Recent | 9 Standard Emoji Categories)
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EditorBottomSheetTokens.TabHeight),
                horizontalArrangement = Arrangement.spacedBy(StickerPickerUiSpec.CATEGORY_TAB_SPACING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(visibleCategories, key = { it.name }) { category ->
                    val isSelectedTab = activeCategory == category
                    EditorSheetCategoryTab(
                        selected = isSelectedTab,
                        onClick = { activeCategory = category },
                        icon = stickerCategoryIcon(category),
                        contentDescription = category.label,
                        modifier = Modifier.width(38.dp)
                    )
                }
            }

            // 2. Adaptive Sticker Content Area filling available space cleanly with zero wasted gaps
            if (activeCategory == StickerCategory.CUSTOM) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = StickerPickerUiSpec.CUSTOM_CELL_MIN_SIZE),
                    state = customGridState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(0.dp),
                    horizontalArrangement = Arrangement.spacedBy(StickerPickerUiSpec.CUSTOM_GRID_SPACING),
                    verticalArrangement = Arrangement.spacedBy(StickerPickerUiSpec.CUSTOM_GRID_SPACING)
                ) {
                    item(key = "action_import_gallery") {
                        CustomStickerActionTile(
                            icon = Icons.Default.AddPhotoAlternate,
                            label = "Gallery",
                            subLabel = "PNG / JPG",
                            onClick = onAddImageClick
                        )
                    }

                    item(key = "action_add_keyboard_emoji") {
                        CustomStickerActionTile(
                            icon = Icons.Default.EmojiEmotions,
                            label = "Keyboard",
                            subLabel = "Any Emoji",
                            onClick = { showAddKeyboardEmojiDialog = true }
                        )
                    }

                    items(
                        items = customImageStickers,
                        key = { path -> "custom_img:$path" }
                    ) { path ->
                        val itemSelection = SelectedSticker.ImageFile(path)
                        val isItemSelected = selectedSticker == itemSelection
                        CustomImageStickerTile(
                            filePath = path,
                            isSelected = isItemSelected,
                            isManageMode = isManageMode,
                            onClick = {
                                if (isManageMode) {
                                    if (isItemSelected) {
                                        selectedSticker = null
                                        onClearPreview()
                                    }
                                    customStickerThumbCache.remove(path)
                                    onDeleteCustomImageSticker(path)
                                } else {
                                    selectAndPreview(itemSelection)
                                }
                            },
                            onDeleteClick = {
                                if (isItemSelected) {
                                    selectedSticker = null
                                    onClearPreview()
                                }
                                customStickerThumbCache.remove(path)
                                onDeleteCustomImageSticker(path)
                            }
                        )
                    }

                    items(
                        items = customEmojiStickers,
                        key = { glyph -> "custom_emoji:$glyph" }
                    ) { glyph ->
                        val itemSelection = SelectedSticker.Emoji(glyph)
                        val isItemSelected = selectedSticker == itemSelection
                        CustomEmojiStickerTile(
                            glyph = glyph,
                            isSelected = isItemSelected,
                            isManageMode = isManageMode,
                            onClick = {
                                if (isManageMode) {
                                    if (isItemSelected) {
                                        selectedSticker = null
                                        onClearPreview()
                                    }
                                    onDeleteCustomEmoji(glyph)
                                } else {
                                    selectAndPreview(itemSelection)
                                }
                            },
                            onDeleteClick = {
                                if (isItemSelected) {
                                    selectedSticker = null
                                    onClearPreview()
                                }
                                onDeleteCustomEmoji(glyph)
                            }
                        )
                    }
                }
            } else {
                val emojis = remember(activeCategory, recentEmojiStickers) {
                    StickerCatalogLogic.resolveEmojisForCategory(activeCategory, recentEmojiStickers)
                }

                // Natural Adaptive Keyboard Emoji Layout — fills available width naturally without fixed columns
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = StickerPickerUiSpec.EMOJI_CELL_MIN_SIZE),
                    state = emojiGridState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(0.dp),
                    horizontalArrangement = Arrangement.spacedBy(StickerPickerUiSpec.EMOJI_HORIZONTAL_SPACING),
                    verticalArrangement = Arrangement.spacedBy(StickerPickerUiSpec.EMOJI_VERTICAL_SPACING)
                ) {
                    items(
                        items = emojis,
                        key = { glyph -> "${activeCategory.name}:$glyph" }
                    ) { glyph ->
                        val itemSelection = SelectedSticker.Emoji(glyph)
                        val isItemSelected = selectedSticker == itemSelection
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(1f)
                                .clip(FlowCutShapes.Control)
                                .then(
                                    if (isItemSelected) {
                                        Modifier
                                            .background(colors.bgAccent)
                                            .border(
                                                BorderStroke(
                                                    width = EditorBottomSheetTokens.SelectionBorderWidth,
                                                    color = colors.accent
                                                ),
                                                shape = FlowCutShapes.Control
                                            )
                                    } else {
                                        Modifier
                                    }
                                )
                                .clickable { selectAndPreview(itemSelection) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = glyph,
                                fontSize = if (isItemSelected) 29.sp else 27.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            // 3. Clean Bottom Action Bar (Cancel ✕ | Stickers | Optional Manage + Done ✓)
            val activeSelection = selectedSticker
            EditorSheetBottomBar(
                title = if (isReplaceMode) "Replace Sticker" else "Stickers",
                onLeadingClick = onDismiss,
                onConfirm = {
                    if (activeSelection != null) {
                        applySelected(activeSelection)
                    } else {
                        onDismiss()
                    }
                },
                trailingExtra = if (activeCategory == StickerCategory.CUSTOM && totalCustomCount > 0) {
                    {
                        EditorSheetToggleChip(
                            label = if (isManageMode) "Done" else "Manage",
                            selected = isManageMode,
                            icon = if (isManageMode) Icons.Default.Check else Icons.Default.DeleteOutline,
                            onClick = { isManageMode = !isManageMode }
                        )
                    }
                } else {
                    null
                }
            )
        }
    }

    // Lightweight Dialog to enter ANY real emoji directly from the device keyboard into Custom Stickers
    if (showAddKeyboardEmojiDialog) {
        AddKeyboardEmojiDialog(
            onConfirm = { input ->
                val sanitized = StickerCatalogLogic.sanitizeKeyboardEmojiInput(input)
                if (sanitized.isNotEmpty()) {
                    onAddCustomEmoji(sanitized)
                    activeCategory = StickerCategory.CUSTOM
                    selectAndPreview(SelectedSticker.Emoji(sanitized))
                }
                showAddKeyboardEmojiDialog = false
            },
            onDismiss = { showAddKeyboardEmojiDialog = false }
        )
    }
}

@Composable
private fun CustomStickerActionTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    subLabel: String,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(FlowCutShapes.Control)
            .clickable(onClick = onClick)
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = colors.textPrimary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = label,
                color = colors.textPrimary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subLabel,
                color = colors.textSecondary,
                fontSize = 8.5.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CustomImageStickerTile(
    filePath: String,
    isSelected: Boolean,
    isManageMode: Boolean,
    onClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    var thumbnail by remember(filePath) { mutableStateOf(customStickerThumbCache.get(filePath)) }
    LaunchedEffect(filePath) {
        if (thumbnail == null) {
            val decoded = withContext(Dispatchers.IO) {
                CustomStickerStorage.decodeStickerThumbnailBitmap(filePath, maxDimPx = 192)?.asImageBitmap()
            }
            if (decoded != null) {
                customStickerThumbCache.put(filePath, decoded)
                thumbnail = decoded
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(FlowCutShapes.Control)
            .then(
                if (isSelected) {
                    Modifier
                        .background(colors.bgAccent)
                        .border(
                            BorderStroke(
                                width = EditorBottomSheetTokens.SelectionBorderWidth,
                                color = colors.accent
                            ),
                            shape = FlowCutShapes.Control
                        )
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(5.dp),
            contentAlignment = Alignment.Center
        ) {
            val bmp = thumbnail
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Custom Sticker",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Default.AddPhotoAlternate,
                    contentDescription = null,
                    tint = colors.textMuted,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        if (isManageMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(18.dp)
                    .clip(FlowCutShapes.Control)
                    .background(colors.danger)
                    .clickable(onClick = onDeleteClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Remove Custom Sticker",
                    tint = Color.White,
                    modifier = Modifier.size(11.dp)
                )
            }
        }
    }
}

@Composable
private fun CustomEmojiStickerTile(
    glyph: String,
    isSelected: Boolean,
    isManageMode: Boolean,
    onClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(FlowCutShapes.Control)
            .then(
                if (isSelected) {
                    Modifier
                        .background(colors.bgAccent)
                        .border(
                            BorderStroke(
                                width = EditorBottomSheetTokens.SelectionBorderWidth,
                                color = colors.accent
                            ),
                            shape = FlowCutShapes.Control
                        )
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
    ) {
        Text(
            text = glyph,
            fontSize = if (glyph.length > 4) 20.sp else 28.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            modifier = Modifier.align(Alignment.Center)
        )

        if (isManageMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(18.dp)
                    .clip(FlowCutShapes.Control)
                    .background(colors.danger)
                    .clickable(onClick = onDeleteClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Remove Custom Emoji",
                    tint = Color.White,
                    modifier = Modifier.size(11.dp)
                )
            }
        }
    }
}

@Composable
private fun AddKeyboardEmojiDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var emojiInput by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        try {
            focusRequester.requestFocus()
        } catch (_: Throwable) {}
    }

    val isValid = StickerCatalogLogic.sanitizeKeyboardEmojiInput(emojiInput).isNotEmpty()
    FlowCutCustomDialog(
        onDismissRequest = onDismiss,
        title = "Add Keyboard Emoji",
        confirmAction = FlowCutDialogAction(
            label = "Save",
            role = FlowCutDialogActionRole.PRIMARY,
            enabled = isValid,
            onClick = { onConfirm(emojiInput) }
        ),
        dismissAction = FlowCutDialogAction(
            label = "Cancel",
            role = FlowCutDialogActionRole.NEUTRAL,
            onClick = onDismiss
        )
    ) {
        val colors = FlowCutTheme.colors
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Pick any emoji from your phone's emoji keyboard to save as a Custom Sticker:",
                color = FlowCutDialogTokens.BodyColor,
                fontSize = FlowCutDialogTokens.BodyFontSize,
                lineHeight = FlowCutDialogTokens.BodyLineHeight
            )
            OutlinedTextField(
                value = emojiInput,
                onValueChange = { next ->
                    if (next.length <= StickerCatalogLogic.MAX_CUSTOM_EMOJI_CHARS) {
                        emojiInput = next
                    }
                },
                singleLine = true,
                placeholder = {
                    Text("😀 🔥 ✨", color = FlowCutDialogTokens.MutedColor)
                },
                textStyle = TextStyle(
                    color = FlowCutDialogTokens.TitleColor,
                    fontSize = 22.sp,
                    textAlign = TextAlign.Center
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = FlowCutDialogTokens.InputContainerColor,
                    unfocusedContainerColor = FlowCutDialogTokens.InputContainerColor,
                    focusedBorderColor = colors.accent,
                    unfocusedBorderColor = FlowCutDialogTokens.InputBorderColor,
                    cursorColor = colors.accent
                ),
                shape = FlowCutShapes.Control,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
            )
        }
    }
}
