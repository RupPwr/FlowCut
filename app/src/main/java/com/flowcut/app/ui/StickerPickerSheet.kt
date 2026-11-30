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
import androidx.compose.runtime.produceState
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Full Control-Bar-extended Sticker Tool BottomSheet starting right below the Video Preview.
 *
 * Features:
 * 1. Real Standard Keyboard Emojis across all 8 Unicode categories + Recent history.
 * 2. Custom Stickers tab supporting user-added keyboard emojis and gallery-imported PNG/JPG/WebP stickers.
 * 3. One-tap Gallery Import available from every tab.
 * 4. Organized Browse, Select, Apply, and Manage (delete custom stickers) workflow.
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

    // When user imports a new sticker image from Gallery, jump to Custom tab and auto-select it
    LaunchedEffect(newlyImportedStickerPath) {
        if (!newlyImportedStickerPath.isNullOrBlank()) {
            activeCategory = StickerCategory.CUSTOM
            selectedSticker = SelectedSticker.ImageFile(newlyImportedStickerPath)
            isManageMode = false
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
            add(StickerCategory.ACTIVITY)
            add(StickerCategory.OBJECTS)
            add(StickerCategory.SYMBOLS)
            add(StickerCategory.FLAGS)
        }
    }

    fun applySelected(target: SelectedSticker) {
        when (target) {
            is SelectedSticker.Emoji -> onSelectSticker(target.glyph)
            is SelectedSticker.ImageFile -> onSelectImageSticker(target.path)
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
            // 1. Compact Header Row (Close ✕ | Title | + Import & Apply ✓)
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

                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Always-accessible Gallery Import action
                    Surface(
                        modifier = Modifier
                            .height(28.dp)
                            .clickable { onAddImageClick() },
                        shape = RoundedCornerShape(7.dp),
                        color = DARK_CARD_BG,
                        border = BorderStroke(0.75.dp, DARK_SURFACE_BORDER)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AddPhotoAlternate,
                                contentDescription = "Import from Gallery",
                                tint = PINK_RED_ACCENT,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "Import",
                                color = Color.White.copy(alpha = 0.92f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    // Apply selected sticker button
                    val activeSelection = selectedSticker
                    val canApply = activeSelection != null
                    Surface(
                        modifier = Modifier
                            .height(28.dp)
                            .then(
                                if (canApply) {
                                    Modifier.clickable { applySelected(activeSelection!!) }
                                } else {
                                    Modifier
                                }
                            ),
                        shape = RoundedCornerShape(7.dp),
                        color = if (canApply) PINK_RED_ACCENT else DARK_CARD_BG,
                        border = BorderStroke(
                            width = 0.75.dp,
                            color = if (canApply) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = "Apply Sticker",
                                tint = if (canApply) Color.White else Color.White.copy(alpha = 0.35f),
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "Apply",
                                color = if (canApply) Color.White else Color.White.copy(alpha = 0.38f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // 2. Scrollable Standard Category Strip (Custom | Recent | 8 Standard Emoji Categories)
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(visibleCategories, key = { it.name }) { category ->
                    val isSelectedTab = activeCategory == category
                    val tabLabel = if (category == StickerCategory.CUSTOM && totalCustomCount > 0) {
                        "${category.label} ($totalCustomCount)"
                    } else {
                        category.label
                    }
                    Surface(
                        modifier = Modifier
                            .height(32.dp)
                            .clickable { activeCategory = category },
                        shape = RoundedCornerShape(7.dp),
                        color = if (isSelectedTab) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
                        border = BorderStroke(
                            width = if (isSelectedTab) 1.5.dp else 0.75.dp,
                            color = if (isSelectedTab) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = category.iconGlyph,
                                fontSize = 13.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                            Text(
                                text = tabLabel,
                                color = if (isSelectedTab) PINK_RED_ACCENT else Color.White.copy(alpha = 0.78f),
                                fontSize = 11.sp,
                                fontWeight = if (isSelectedTab) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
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
                            else "Tap to select, tap again or Apply to add"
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
                                    if (isItemSelected) selectedSticker = null
                                    onDeleteCustomImageSticker(path)
                                } else if (isItemSelected) {
                                    applySelected(itemSelection)
                                } else {
                                    selectedSticker = itemSelection
                                }
                            },
                            onDeleteClick = {
                                if (isItemSelected) selectedSticker = null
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
                                    if (isItemSelected) selectedSticker = null
                                    onDeleteCustomEmoji(glyph)
                                } else if (isItemSelected) {
                                    applySelected(itemSelection)
                                } else {
                                    selectedSticker = itemSelection
                                }
                            },
                            onDeleteClick = {
                                if (isItemSelected) selectedSticker = null
                                onDeleteCustomEmoji(glyph)
                            }
                        )
                    }
                }
            } else {
                // Real Standard Keyboard Emojis Grid (7 columns, zero custom-drawn icons)
                val emojis = remember(activeCategory, recentEmojiStickers) {
                    StickerCatalogLogic.resolveEmojisForCategory(activeCategory, recentEmojiStickers)
                }

                LazyVerticalGrid(
                    columns = GridCells.Fixed(7),
                    state = emojiGridState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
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
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (isItemSelected) PINK_RED_ACCENT.copy(alpha = 0.20f) else DARK_CARD_BG
                                )
                                .border(
                                    width = if (isItemSelected) 1.5.dp else 0.5.dp,
                                    color = if (isItemSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER,
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .clickable {
                                    if (isItemSelected) {
                                        applySelected(itemSelection)
                                    } else {
                                        selectedSticker = itemSelection
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = glyph,
                                fontSize = 24.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false
                            )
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
                    selectedSticker = SelectedSticker.Emoji(sanitized)
                    activeCategory = StickerCategory.CUSTOM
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
        shape = RoundedCornerShape(10.dp),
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
    val thumbnail by produceState<ImageBitmap?>(initialValue = null, key1 = filePath) {
        value = withContext(Dispatchers.IO) {
            CustomStickerStorage.decodeStickerThumbnailBitmap(filePath, maxDimPx = 192)?.asImageBitmap()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 0.75.dp,
            color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(6.dp),
            contentAlignment = Alignment.Center
        ) {
            val bmp = thumbnail
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Custom Sticker",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(6.dp))
                )
            } else {
                Icon(
                    imageVector = Icons.Default.AddPhotoAlternate,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.35f),
                    modifier = Modifier.size(22.dp)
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
}

@Composable
private fun CustomEmojiStickerTile(
    glyph: String,
    isSelected: Boolean,
    isManageMode: Boolean,
    onClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 0.75.dp,
            color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = glyph,
                fontSize = if (glyph.length > 4) 20.sp else 28.sp,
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
}

@Composable
private fun AddKeyboardEmojiDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var emojiInput by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DARK_SHEET_BG,
        titleContentColor = Color.White,
        textContentColor = Color.White.copy(alpha = 0.85f),
        title = {
            Text(
                text = "Add Keyboard Emoji",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Pick any emoji from your phone's emoji keyboard to save as a Custom Sticker:",
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 12.sp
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
                        Text("😀 🔥 ✨", color = Color.White.copy(alpha = 0.35f))
                    },
                    textStyle = TextStyle(
                        color = Color.White,
                        fontSize = 22.sp,
                        textAlign = TextAlign.Center
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PINK_RED_ACCENT,
                        unfocusedBorderColor = DARK_SURFACE_BORDER,
                        cursorColor = PINK_RED_ACCENT
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                )
            }
        },
        confirmButton = {
            val valid = StickerCatalogLogic.sanitizeKeyboardEmojiInput(emojiInput).isNotEmpty()
            TextButton(
                onClick = { onConfirm(emojiInput) },
                enabled = valid
            ) {
                Text(
                    text = "Save",
                    color = if (valid) PINK_RED_ACCENT else Color.White.copy(alpha = 0.35f),
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = "Cancel", color = Color.White.copy(alpha = 0.75f))
            }
        }
    )
}
