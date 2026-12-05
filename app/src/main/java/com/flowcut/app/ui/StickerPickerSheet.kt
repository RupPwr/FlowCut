package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
 * Full Control-Bar-extended Sticker Tool BottomSheet starting right below the Video Preview.
 *
 * Features:
 * 1. Icon-based top category strip across Custom, Recent, and all 9 standard Unicode categories.
 * 2. Single-tap instant temporary live preview in the video Preview viewport.
 * 3. Permanent Timeline/Project commit ONLY on tapping Done; full rollback on Cancel/Dismiss.
 * 4. Custom Stickers tab supporting user-added keyboard emojis and gallery-imported PNG/JPG/WebP stickers.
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
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = onDismiss,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp, start = 10.dp, end = 10.dp)
        ) {
            // 1. Compact Header Row (Close ✕ | Title | Simple Done ✓)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = if (isReplaceMode) "Replace Sticker" else "Stickers",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.Center)
                )

                val activeSelection = selectedSticker
                val canApply = activeSelection != null
                IconButton(
                    onClick = {
                        if (activeSelection != null) {
                            applySelected(activeSelection)
                        } else {
                            onDismiss()
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = if (canApply) PINK_RED_ACCENT else Color.White.copy(alpha = 0.5f),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // 2. Scrollable Icon-Only Category Strip (Custom | Recent | 9 Standard Emoji Categories)
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(visibleCategories, key = { it.name }) { category ->
                    val isSelectedTab = activeCategory == category
                    Surface(
                        modifier = Modifier
                            .width(40.dp)
                            .height(34.dp)
                            .clickable { activeCategory = category },
                        shape = FlowCutShapes.Control,
                        color = if (isSelectedTab) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
                        border = BorderStroke(
                            width = if (isSelectedTab) 1.5.dp else 0.75.dp,
                            color = if (isSelectedTab) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        )
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = stickerCategoryIcon(category),
                                contentDescription = category.label,
                                tint = if (isSelectedTab) PINK_RED_ACCENT else Color.White.copy(alpha = 0.78f),
                                modifier = Modifier.size(if (isSelectedTab) 20.dp else 18.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // 3. Main Content Grid filling 100% of remaining Control-Bar height
            if (activeCategory == StickerCategory.CUSTOM) {
                // Compact management bar for Custom Stickers
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (totalCustomCount > 0) {
                            if (isManageMode) "Tap ✕ on any custom sticker to remove"
                            else "Tap a sticker to preview, then tap Done to apply"
                        } else {
                            "Import PNG/JPG stickers or add keyboard emojis"
                        },
                        color = Color.White.copy(alpha = 0.62f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (totalCustomCount > 0) {
                        Surface(
                            modifier = Modifier
                                .height(24.dp)
                                .clickable { isManageMode = !isManageMode },
                            shape = RoundedCornerShape(6.dp),
                            color = if (isManageMode) PINK_RED_ACCENT.copy(alpha = 0.18f) else DARK_CARD_BG,
                            border = BorderStroke(
                                0.75.dp,
                                if (isManageMode) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = if (isManageMode) Icons.Default.Check else Icons.Default.DeleteOutline,
                                    contentDescription = if (isManageMode) "Done Managing" else "Manage Custom Stickers",
                                    tint = if (isManageMode) PINK_RED_ACCENT else Color.White.copy(alpha = 0.78f),
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = if (isManageMode) "Done" else "Manage",
                                    color = if (isManageMode) PINK_RED_ACCENT else Color.White.copy(alpha = 0.82f),
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    state = customGridState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Action Tile 1: Import from Gallery
                    item(key = "action_import_gallery") {
                        CustomStickerActionTile(
                            icon = Icons.Default.AddPhotoAlternate,
                            label = "Gallery",
                            subLabel = "PNG / JPG",
                            onClick = onAddImageClick
                        )
                    }

                    // Action Tile 2: Add Custom Keyboard Emoji
                    item(key = "action_add_keyboard_emoji") {
                        CustomStickerActionTile(
                            icon = Icons.Default.EmojiEmotions,
                            label = "Keyboard",
                            subLabel = "Any Emoji",
                            onClick = { showAddKeyboardEmojiDialog = true }
                        )
                    }

                    // User's imported Gallery Custom Image Stickers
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

                    // User's saved Custom Keyboard Emoji Stickers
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
                // Real Standard Keyboard Emojis Grid (7 columns, clean borderless Gboard-style layout with zero background cards)
                val emojis = remember(activeCategory, recentEmojiStickers) {
                    StickerCatalogLogic.resolveEmojisForCategory(activeCategory, recentEmojiStickers)
                }

                LazyVerticalGrid(
                    columns = GridCells.Fixed(7),
                    state = emojiGridState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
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
                                .clip(CircleShape)
                                .clickable {
                                    selectAndPreview(itemSelection)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = glyph,
                                fontSize = if (isItemSelected) 30.sp else 27.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false
                            )
                            if (isItemSelected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 2.dp)
                                        .width(16.dp)
                                        .height(2.5.dp)
                                        .clip(CircleShape)
                                        .background(PINK_RED_ACCENT)
                                )
                            }
                        }
                    }
                }
            }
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
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clickable(onClick = onClick),
        shape = FlowCutShapes.Control,
        color = PINK_RED_ACCENT.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, PINK_RED_ACCENT.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = PINK_RED_ACCENT,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = label,
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subLabel,
                color = Color.White.copy(alpha = 0.62f),
                fontSize = 9.sp,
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
            .clickable(onClick = onClick)
            .padding(4.dp),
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
                tint = Color.White.copy(alpha = 0.35f),
                modifier = Modifier.size(24.dp)
            )
        }

        if (isManageMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFE53935))
                    .clickable(onClick = onDeleteClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Remove Custom Sticker",
                    tint = Color.White,
                    modifier = Modifier.size(12.dp)
                )
            }
        } else if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(PINK_RED_ACCENT),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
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
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = glyph,
            fontSize = if (glyph.length > 4) 22.sp else 32.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip
        )

        if (isManageMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFE53935))
                    .clickable(onClick = onDeleteClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Remove Custom Emoji",
                    tint = Color.White,
                    modifier = Modifier.size(12.dp)
                )
            }
        } else if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(PINK_RED_ACCENT),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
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
