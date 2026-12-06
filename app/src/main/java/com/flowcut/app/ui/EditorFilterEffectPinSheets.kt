package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.Dehaze
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.PreviewRenderer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure layout constants and deterministic helpers for the unified Filter, Effect, and Mosaic sheets.
 */
object FilterSheetUiSpec {
    const val GRID_COLUMNS = EditorBottomSheetTokens.GridColumns
    val GRID_SPACING = EditorBottomSheetTokens.GridSpacing
    val SHEET_HORIZONTAL_PADDING = EditorBottomSheetTokens.CompactHorizontalPadding
    val SHEET_TOP_PADDING = EditorBottomSheetTokens.TopPadding
    val SHEET_BOTTOM_PADDING = EditorBottomSheetTokens.BottomPadding
    val SECTION_SPACING = EditorBottomSheetTokens.SectionSpacing
    val TILE_CORNER_RADIUS = FlowCutCorners.Control
    val TILE_ICON_SIZE = 20.dp
    val TILE_ICON_BOTTOM_OFFSET = 12.dp
    val TILE_SELECTION_BADGE_SIZE = EditorBottomSheetTokens.SelectionBadgeSize
    val TILE_SELECTION_CHECK_SIZE = 10.dp
    val ACTION_ICON_BUTTON_SIZE = EditorBottomSheetTokens.ActionIconButtonSize
    val ACTION_ICON_SIZE = EditorBottomSheetTokens.ActionIconSize
    val CONFIRM_ICON_SIZE = EditorBottomSheetTokens.ConfirmIconSize
    val ACTION_ICON_GAP = 4.dp
    val ACTION_ICON_CORNER_RADIUS = FlowCutCorners.Control

    const val DEFAULT_INTENSITY = 0.80f
    const val DEFAULT_EFFECT_INTENSITY = 0.70f
    const val DEFAULT_MOSAIC_INTENSITY = 0.50f
    const val MIN_MOSAIC_INTENSITY = 0.10f
    const val DEFAULT_MOSAIC_FEATHER = 0.05f
    const val MAX_MOSAIC_FEATHER = 0.30f
    val INTENSITY_QUICK_STEPS: List<Float> = listOf(0.25f, 0.50f, 0.75f, 1.00f)

    fun computeSquareTileSizeDp(
        sheetWidthDp: Float,
        columns: Int = GRID_COLUMNS,
        horizontalPaddingDp: Float = SHEET_HORIZONTAL_PADDING.value,
        gridSpacingDp: Float = GRID_SPACING.value
    ): Float {
        if (sheetWidthDp <= 0f || columns <= 0) return 0f
        val totalPadding = horizontalPaddingDp.coerceAtLeast(0f) * 2f
        val totalSpacing = gridSpacingDp.coerceAtLeast(0f) * (columns - 1)
        return ((sheetWidthDp - totalPadding - totalSpacing) / columns.toFloat()).coerceAtLeast(0f)
    }

    fun computeGridRowCount(itemCount: Int, columns: Int = GRID_COLUMNS): Int {
        if (itemCount <= 0 || columns <= 0) return 0
        return (itemCount + columns - 1) / columns
    }

    fun computeGridContentHeightDp(
        itemCount: Int,
        sheetWidthDp: Float,
        columns: Int = GRID_COLUMNS,
        horizontalPaddingDp: Float = SHEET_HORIZONTAL_PADDING.value,
        gridSpacingDp: Float = GRID_SPACING.value
    ): Float {
        val rows = computeGridRowCount(itemCount, columns)
        if (rows <= 0) return 0f
        val tileSize = computeSquareTileSizeDp(sheetWidthDp, columns, horizontalPaddingDp, gridSpacingDp)
        if (tileSize <= 0f) return 0f
        return (rows * tileSize) + ((rows - 1) * gridSpacingDp.coerceAtLeast(0f))
    }

    fun sanitizeFilterIntensity(value: Float, defaultValue: Float = DEFAULT_INTENSITY): Float {
        if (!value.isFinite()) return defaultValue
        return value.coerceIn(0f, 1f)
    }

    fun sanitizeMosaicIntensity(value: Float, defaultValue: Float = DEFAULT_MOSAIC_INTENSITY): Float {
        if (!value.isFinite()) return defaultValue
        return value.coerceIn(MIN_MOSAIC_INTENSITY, 1f)
    }

    fun sanitizeMosaicFeather(value: Float, defaultValue: Float = DEFAULT_MOSAIC_FEATHER): Float {
        if (!value.isFinite()) return defaultValue
        return value.coerceIn(0f, MAX_MOSAIC_FEATHER)
    }

    fun intensityPercent(intensity: Float): Int {
        return (sanitizeFilterIntensity(intensity) * 100f).roundToInt().coerceIn(0, 100)
    }

    fun mosaicFeatherPercent(feather: Float): Int {
        val safeFeather = sanitizeMosaicFeather(feather)
        return ((safeFeather / MAX_MOSAIC_FEATHER) * 100f).roundToInt().coerceIn(0, 100)
    }

    fun resolveFilterPresetName(presetId: Int): String {
        return when (presetId) {
            0 -> "None"
            1 -> "Vivid"
            2 -> "Warm"
            3 -> "Cool"
            4 -> "Teal & Orange"
            5 -> "Vintage"
            6 -> "Noir B&W"
            7 -> "Matte Fade"
            8 -> "Cyberpunk"
            9 -> "Golden Hour"
            10 -> "Dramatic"
            11 -> "Pastel"
            else -> "None"
        }
    }

    fun resolveEffectPresetName(presetId: Int): String {
        return when (presetId) {
            0 -> "None"
            1 -> "RGB Split"
            2 -> "Vignette"
            3 -> "VHS"
            4 -> "Pulse"
            5 -> "Shake"
            6 -> "Flash"
            7 -> "Glow"
            8 -> "Pixelate"
            else -> "None"
        }
    }

    fun resolveMosaicStyleName(styleId: Int): String {
        return when (styleId) {
            MosaicSheetUiSpec.NO_MOSAIC_STYLE_ID -> "No Mosaic"
            0 -> "Pixelate"
            1 -> "Blur"
            2 -> "Dot Matrix"
            3 -> "Blackout"
            4 -> "Crystallize"
            5 -> "Frosted"
            6 -> "Scanlines"
            7 -> "Whiteout"
            else -> "Pixelate"
        }
    }
}

/**
 * Pure UI specification for the Mosaic Main Bottom Sheet.
 * Arranges "No Mosaic" + all 8 mosaic effects in a uniform 5-column 1:1 square grid
 * inside the Main Bottom Sheet ceiling (flush below the Control Bar) with zero wasted space.
 */
object MosaicSheetUiSpec {
    const val GRID_COLUMNS = 5
    const val NO_MOSAIC_STYLE_ID = -1
    const val SHOW_UNSELECTED_NO_MOSAIC_BACKGROUND = false
    val SHEET_SIZE = EditorSheetSize.LARGE
    const val WRAP_CONTENT_HEIGHT = false
    val GRID_SPACING = FilterSheetUiSpec.GRID_SPACING
    val SHEET_HORIZONTAL_PADDING = FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING
    val SHEET_TOP_PADDING = FilterSheetUiSpec.SHEET_TOP_PADDING
    val SHEET_BOTTOM_PADDING = FilterSheetUiSpec.SHEET_BOTTOM_PADDING
    val SECTION_SPACING = FilterSheetUiSpec.SECTION_SPACING

    fun isNoMosaic(styleId: Int): Boolean = styleId == NO_MOSAIC_STYLE_ID

    fun sanitizeStyleId(styleId: Int, fallback: Int = 0): Int = when {
        styleId == NO_MOSAIC_STYLE_ID -> NO_MOSAIC_STYLE_ID
        styleId in 0..7 -> styleId
        else -> fallback
    }
}

data class MosaicPresetInfo(
    val id: Int,
    val name: String,
    val icon: ImageVector,
    val gradient: Brush,
    val iconTint: Color = Color.White
)

val MOSAIC_PRESETS = listOf(
    MosaicPresetInfo(
        id = MosaicSheetUiSpec.NO_MOSAIC_STYLE_ID,
        name = "No Mosaic",
        icon = Icons.Default.Block,
        gradient = Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
    ),
    MosaicPresetInfo(
        id = 0,
        name = "Pixelate",
        icon = Icons.Default.GridOn,
        gradient = Brush.verticalGradient(listOf(Color(0xFF06D6A0), Color(0xFF118AB2)))
    ),
    MosaicPresetInfo(
        id = 1,
        name = "Blur",
        icon = Icons.Default.BlurOn,
        gradient = Brush.verticalGradient(listOf(Color(0xFF3A86FF), Color(0xFF2B2D42)))
    ),
    MosaicPresetInfo(
        id = 2,
        name = "Dot Matrix",
        icon = Icons.Default.Grain,
        gradient = Brush.verticalGradient(listOf(Color(0xFF7209B7), Color(0xFF3A0CA3)))
    ),
    MosaicPresetInfo(
        id = 3,
        name = "Blackout",
        icon = Icons.Default.Shield,
        gradient = Brush.verticalGradient(listOf(Color(0xFF2B2B30), Color(0xFF101014)))
    ),
    MosaicPresetInfo(
        id = 4,
        name = "Crystallize",
        icon = Icons.Default.AutoFixHigh,
        gradient = Brush.verticalGradient(listOf(Color(0xFFFF006E), Color(0xFF8338EC)))
    ),
    MosaicPresetInfo(
        id = 5,
        name = "Frosted",
        icon = Icons.Default.AcUnit,
        gradient = Brush.verticalGradient(listOf(Color(0xFF64DFDF), Color(0xFF48BFE3)))
    ),
    MosaicPresetInfo(
        id = 6,
        name = "Scanlines",
        icon = Icons.Default.Dehaze,
        gradient = Brush.verticalGradient(listOf(Color(0xFFFF9F1C), Color(0xFFE71D36)))
    ),
    MosaicPresetInfo(
        id = 7,
        name = "Whiteout",
        icon = Icons.Default.CropSquare,
        gradient = Brush.verticalGradient(listOf(Color(0xFFE9ECEF), Color(0xFFCED4DA))),
        iconTint = Color(0xFF1C1C1E)
    )
)

/**
 * Shared 1:1 square tile used across Filter, Effect, and Mosaic 5-column grids.
 * Draws the preset gradient directly as the tile surface (no redundant nested background boxes)
 * with consistent border, top-right check badge, icon alignment, and bottom label scrim.
 */
@Composable
internal fun ToolPresetSquareTile(
    name: String,
    gradient: Brush,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    iconTint: Color = Color.White
) {
    val colors = FlowCutTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(FlowCutShapes.Control)
            .background(gradient)
            .border(
                BorderStroke(
                    width = if (isSelected) EditorBottomSheetTokens.SelectionBorderWidth else EditorBottomSheetTokens.UnselectedBorderWidth,
                    color = if (isSelected) colors.accent else colors.border
                ),
                shape = FlowCutShapes.Control
            )
            .clickable(onClick = onClick)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = name,
                tint = iconTint,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = FilterSheetUiSpec.TILE_ICON_BOTTOM_OFFSET)
                    .size(FilterSheetUiSpec.TILE_ICON_SIZE)
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xBF0B0C10))
                    )
                )
                .padding(horizontal = 3.dp, vertical = 3.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = name,
                color = if (isSelected) colors.accent else Color.White,
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }

        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(FilterSheetUiSpec.TILE_SELECTION_BADGE_SIZE)
                    .clip(FlowCutShapes.Micro)
                    .background(colors.accent),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
                    tint = colors.onAccent,
                    modifier = Modifier.size(FilterSheetUiSpec.TILE_SELECTION_CHECK_SIZE)
                )
            }
        }
    }
}

/**
 * Clean borderless icon action used identically across Filter, Effect, and Mosaic sheets
 * for Close, Add, Delete, and Confirm controls without unnecessary background boxes.
 */
@Composable
private fun ToolSheetIconAction(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
    enabled: Boolean = true,
    iconSize: androidx.compose.ui.unit.Dp = FilterSheetUiSpec.ACTION_ICON_SIZE
) {
    Box(
        modifier = Modifier
            .size(FilterSheetUiSpec.ACTION_ICON_BUTTON_SIZE)
            .clip(FlowCutShapes.Control)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else tint.copy(alpha = 0.35f),
            modifier = Modifier.size(iconSize)
        )
    }
}

/**
 * Uniform action bar shared by Filter, Effect, and Mosaic bottom sheets:
 * `[Close ✕] [Add +]` — `[Tool Title]` — `[Delete 🗑] [Apply ✓]`
 * Guarantees identical Add and Delete icon design, shape, size, color, and placement across all 3 tools.
 */
@Composable
internal fun ToolGridSheetActionBar(
    title: String,
    onCloseClick: () -> Unit,
    onAddClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onConfirmClick: () -> Unit,
    modifier: Modifier = Modifier,
    addEnabled: Boolean = true,
    deleteEnabled: Boolean = true
) {
    val colors = FlowCutTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(EditorBottomSheetTokens.ActionBarHeight)
    ) {
        Row(
            modifier = Modifier.align(Alignment.CenterStart),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FilterSheetUiSpec.ACTION_ICON_GAP)
        ) {
            ToolSheetIconAction(
                icon = Icons.Default.Close,
                contentDescription = "Cancel",
                tint = colors.textPrimary,
                onClick = onCloseClick
            )
            ToolSheetIconAction(
                icon = Icons.Default.Add,
                contentDescription = "Add $title",
                tint = colors.accent,
                enabled = addEnabled,
                onClick = onAddClick
            )
        }

        Text(
            text = title,
            color = colors.textPrimary.copy(alpha = 0.9f),
            fontSize = EditorBottomSheetTokens.TitleFontSize,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 8.dp)
        )

        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FilterSheetUiSpec.ACTION_ICON_GAP)
        ) {
            ToolSheetIconAction(
                icon = Icons.Default.Delete,
                contentDescription = "Delete $title",
                tint = colors.danger,
                enabled = deleteEnabled,
                onClick = onDeleteClick
            )
            ToolSheetIconAction(
                icon = Icons.Default.Check,
                contentDescription = "Apply",
                tint = colors.accent,
                onClick = onConfirmClick,
                iconSize = FilterSheetUiSpec.CONFIRM_ICON_SIZE
            )
        }
    }
}

/**
 * Shared 4-column square-grid Main Bottom Sheet scaffold for Filter, Effect, and Mosaic tools.
 * Opens adaptively up to the Control Bar ceiling so smaller grids (like Mosaic) leave zero empty space
 * while larger grids scroll smoothly right beneath the Control Bar.
 */
@Composable
internal fun PresetGridBottomSheet(
    title: String,
    onDismiss: () -> Unit,
    onAddClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onConfirmClick: () -> Unit,
    modifier: Modifier = Modifier,
    columns: Int = FilterSheetUiSpec.GRID_COLUMNS,
    wrapContentHeight: Boolean = true,
    addEnabled: Boolean = true,
    deleteEnabled: Boolean = true,
    gridContent: LazyGridScope.() -> Unit
) {
    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onDismiss,
        wrapContentHeight = wrapContentHeight,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (wrapContentHeight) Modifier else Modifier.fillMaxSize())
                .padding(
                    start = FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    end = FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    top = FilterSheetUiSpec.SHEET_TOP_PADDING,
                    bottom = FilterSheetUiSpec.SHEET_BOTTOM_PADDING
                ),
            verticalArrangement = Arrangement.spacedBy(FilterSheetUiSpec.SECTION_SPACING)
        ) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = !wrapContentHeight),
                contentPadding = PaddingValues(0.dp),
                horizontalArrangement = Arrangement.spacedBy(FilterSheetUiSpec.GRID_SPACING),
                verticalArrangement = Arrangement.spacedBy(FilterSheetUiSpec.GRID_SPACING),
                content = gridContent
            )

            ToolGridSheetActionBar(
                title = title,
                onCloseClick = onDismiss,
                onAddClick = onAddClick,
                addEnabled = addEnabled,
                onDeleteClick = onDeleteClick,
                deleteEnabled = deleteEnabled,
                onConfirmClick = onConfirmClick
            )
        }
    }
}

/**
 * Uniform 1:1 square Filter card used across the 5-column Filter grid.
 */
@Composable
internal fun FilterSquareGridCard(
    preset: FilterPresetInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    ToolPresetSquareTile(
        name = preset.name,
        gradient = preset.gradient,
        isSelected = isSelected,
        onClick = onClick,
        modifier = modifier,
        icon = if (preset.id == 0) Icons.Default.Block else null,
        iconTint = colors.textSecondary
    )
}

@Composable
internal fun FilterPinLayerSheet(
    targetOverlayId: String?,
    initialPresetId: Int,
    initialIntensity: Float,
    isNewItem: Boolean,
    playheadUs: Long,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var activeId by remember { mutableStateOf(targetOverlayId) }
    var isCurrentItemNew by remember { mutableStateOf(isNewItem) }
    var selectedPresetId by remember { mutableIntStateOf(if (initialPresetId in 0..11) initialPresetId else 1) }
    val preservedIntensity = remember(targetOverlayId, initialIntensity) {
        if (initialIntensity in 0.01f..1.0f) initialIntensity else FilterSheetUiSpec.DEFAULT_INTENSITY
    }
    var isCommitted by remember { mutableStateOf(false) }

    LaunchedEffect(targetOverlayId, isNewItem) {
        if (resolvedViewModel != null) {
            if (!isNewItem && activeId != null && resolvedViewModel.uiState.value.selectedOverlayId != activeId) {
                resolvedViewModel.selectOverlay(activeId)
            }
            resolvedViewModel.beginOverlayEditSession()
            if (isNewItem && activeId == null) {
                val created = resolvedViewModel.addFilterLayer(
                    presetId = selectedPresetId,
                    intensity = preservedIntensity,
                    startUs = playheadUs,
                    durationUs = 3_000_000L,
                    recordUndo = false
                )
                activeId = created?.id
                isCurrentItemNew = true
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    fun applyLive(presetId: Int) {
        val vm = resolvedViewModel
        if (vm != null) {
            val id = activeId
            if (id != null && vm.uiState.value.selectedOverlayId != id) {
                vm.selectOverlay(id)
            }
            vm.updateSelectedFilterLayer(presetId, preservedIntensity)
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel?.cancelOverlayEditSession()
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        if (!isCommitted) {
            isCommitted = true
            val vm = resolvedViewModel
            if (vm != null) {
                val id = activeId
                if (id != null && vm.uiState.value.selectedOverlayId != id) {
                    vm.selectOverlay(id)
                }
                vm.commitSelectedFilterLayer(selectedPresetId, preservedIntensity)
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleAdd = {
        val vm = resolvedViewModel
        if (vm != null && !isCommitted) {
            val currentId = activeId
            if (currentId != null) {
                if (vm.uiState.value.selectedOverlayId != currentId) {
                    vm.selectOverlay(currentId)
                }
                vm.commitSelectedFilterLayer(selectedPresetId, preservedIntensity)
            }
            val nextStartUs = currentId?.let { vm.getOverlayItem(it)?.endUs } ?: playheadUs
            val presetForNew = if (selectedPresetId > 0) selectedPresetId else 1
            vm.beginOverlayEditSession()
            val created = vm.addFilterLayer(
                presetId = presetForNew,
                intensity = preservedIntensity,
                startUs = nextStartUs,
                durationUs = 3_000_000L,
                recordUndo = false
            )
            if (created != null) {
                activeId = created.id
                selectedPresetId = created.filterPresetId
                isCurrentItemNew = true
            } else {
                vm.cancelOverlayEditSession()
                isCurrentItemNew = false
                vm.beginOverlayEditSession()
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
    }

    val handleDelete = {
        if (!isCommitted) {
            val vm = resolvedViewModel
            val id = activeId
            isCommitted = true
            if (vm != null) {
                if (isCurrentItemNew) {
                    vm.cancelOverlayEditSession()
                } else if (id != null) {
                    vm.cancelOverlayEditSession()
                    if (vm.uiState.value.selectedOverlayId != id) {
                        vm.selectOverlay(id)
                    }
                    vm.deleteSelectedOverlay()
                } else {
                    vm.cancelOverlayEditSession()
                }
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                isCommitted = true
                resolvedViewModel?.cancelOverlayEditSession()
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    PresetGridBottomSheet(
        title = "Filter",
        onDismiss = handleClose,
        onAddClick = handleAdd,
        onDeleteClick = handleDelete,
        deleteEnabled = activeId != null,
        onConfirmClick = handleDone,
        modifier = modifier
    ) {
        items(
            items = FILTER_PRESETS,
            key = { it.id }
        ) { preset ->
            FilterSquareGridCard(
                preset = preset,
                isSelected = preset.id == selectedPresetId,
                onClick = {
                    selectedPresetId = preset.id
                    applyLive(preset.id)
                }
            )
        }
    }
}

/**
 * Dedicated Filter Adjustment Interface opened from the Filter Tools "ADJUST" button.
 * Provides live Filter Intensity adjustment (0%–100%), quick intensity steps, Reset, and Cancel/Done undo support.
 */
@Composable
internal fun FilterIntensityAdjustSheet(
    targetOverlayId: String?,
    presetId: Int,
    initialIntensity: Float,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val safePresetId = if (presetId in 0..11) presetId else 0
    val presetName = FilterSheetUiSpec.resolveFilterPresetName(safePresetId)

    var currentIntensity by remember(targetOverlayId) {
        mutableFloatStateOf(FilterSheetUiSpec.sanitizeFilterIntensity(initialIntensity))
    }
    var isCommitted by remember { mutableStateOf(false) }

    LaunchedEffect(targetOverlayId) {
        if (resolvedViewModel != null) {
            if (targetOverlayId != null && resolvedViewModel.uiState.value.selectedOverlayId != targetOverlayId) {
                resolvedViewModel.selectOverlay(targetOverlayId)
            }
            resolvedViewModel.beginOverlayEditSession()
        }
    }

    fun applyLiveIntensity(newIntensity: Float) {
        val clamped = FilterSheetUiSpec.sanitizeFilterIntensity(newIntensity)
        currentIntensity = clamped
        val vm = resolvedViewModel
        if (vm != null) {
            if (targetOverlayId != null && vm.uiState.value.selectedOverlayId != targetOverlayId) {
                vm.selectOverlay(targetOverlayId)
            }
            vm.updateSelectedFilterLayer(safePresetId, clamped)
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel?.cancelOverlayEditSession()
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        if (!isCommitted) {
            isCommitted = true
            val vm = resolvedViewModel
            if (vm != null) {
                if (targetOverlayId != null && vm.uiState.value.selectedOverlayId != targetOverlayId) {
                    vm.selectOverlay(targetOverlayId)
                }
                vm.commitSelectedFilterLayer(safePresetId, currentIntensity)
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                isCommitted = true
                resolvedViewModel?.cancelOverlayEditSession()
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    val colors = FlowCutTheme.colors
    val percent = FilterSheetUiSpec.intensityPercent(currentIntensity)
    val isModifiedFromDefault = abs(currentIntensity - FilterSheetUiSpec.DEFAULT_INTENSITY) > 0.005f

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
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SectionSpacing)
        ) {
            EditorSheetSliderRow(
                label = "Intensity",
                value = currentIntensity,
                onValueChange = { newVal -> applyLiveIntensity(newVal) },
                valueRange = 0f..1f,
                valueText = "$percent%",
                accentValueText = true
            )

            if (safePresetId == 0) {
                Text(
                    text = "Select a filter preset to preview intensity changes",
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Quick Precision Intensity Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (step in FilterSheetUiSpec.INTENSITY_QUICK_STEPS) {
                    val stepPercent = FilterSheetUiSpec.intensityPercent(step)
                    val isActive = abs(currentIntensity - step) < 0.02f
                    EditorSheetToggleChip(
                        label = "$stepPercent%",
                        selected = isActive,
                        onClick = { applyLiveIntensity(step) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            EditorSheetBottomBar(
                title = "Filter",
                badgeText = presetName,
                onLeadingClick = handleClose,
                onConfirm = handleDone,
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "Reset",
                        selected = false,
                        enabled = isModifiedFromDefault,
                        onClick = { applyLiveIntensity(FilterSheetUiSpec.DEFAULT_INTENSITY) }
                    )
                }
            )
        }
    }
}

/**
 * Uniform 1:1 square Effect card used across the 5-column Effect grid.
 */
@Composable
internal fun EffectSquareGridCard(
    preset: EffectPresetInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    ToolPresetSquareTile(
        name = preset.name,
        gradient = preset.gradient,
        isSelected = isSelected,
        onClick = onClick,
        modifier = modifier,
        icon = preset.icon,
        iconTint = preset.iconTint
    )
}

@Composable
internal fun EffectPinLayerSheet(
    targetOverlayId: String?,
    initialPresetId: Int,
    initialIntensity: Float,
    isNewItem: Boolean,
    playheadUs: Long,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var activeId by remember { mutableStateOf(targetOverlayId) }
    var isCurrentItemNew by remember { mutableStateOf(isNewItem) }
    var selectedPresetId by remember { mutableIntStateOf(if (initialPresetId in 0..8) initialPresetId else 1) }
    val preservedIntensity = remember(targetOverlayId, initialIntensity) {
        if (initialIntensity in 0.01f..1.0f) initialIntensity else FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY
    }
    var isCommitted by remember { mutableStateOf(false) }

    LaunchedEffect(targetOverlayId, isNewItem) {
        if (resolvedViewModel != null) {
            if (!isNewItem && activeId != null && resolvedViewModel.uiState.value.selectedOverlayId != activeId) {
                resolvedViewModel.selectOverlay(activeId)
            }
            resolvedViewModel.beginOverlayEditSession()
            if (isNewItem && activeId == null) {
                val created = resolvedViewModel.addEffectLayer(
                    presetId = selectedPresetId,
                    intensity = preservedIntensity,
                    startUs = playheadUs,
                    durationUs = 3_000_000L,
                    recordUndo = false
                )
                activeId = created?.id
                isCurrentItemNew = true
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    fun applyLive(presetId: Int) {
        val vm = resolvedViewModel
        if (vm != null) {
            val id = activeId
            if (id != null && vm.uiState.value.selectedOverlayId != id) {
                vm.selectOverlay(id)
            }
            vm.updateSelectedEffectLayer(presetId, preservedIntensity)
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel?.cancelOverlayEditSession()
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        if (!isCommitted) {
            isCommitted = true
            val vm = resolvedViewModel
            if (vm != null) {
                val id = activeId
                if (id != null && vm.uiState.value.selectedOverlayId != id) {
                    vm.selectOverlay(id)
                }
                vm.commitSelectedEffectLayer(selectedPresetId, preservedIntensity)
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleAdd = {
        val vm = resolvedViewModel
        if (vm != null && !isCommitted) {
            val currentId = activeId
            if (currentId != null) {
                if (vm.uiState.value.selectedOverlayId != currentId) {
                    vm.selectOverlay(currentId)
                }
                vm.commitSelectedEffectLayer(selectedPresetId, preservedIntensity)
            }
            val nextStartUs = currentId?.let { vm.getOverlayItem(it)?.endUs } ?: playheadUs
            val presetForNew = if (selectedPresetId > 0) selectedPresetId else 1
            vm.beginOverlayEditSession()
            val created = vm.addEffectLayer(
                presetId = presetForNew,
                intensity = preservedIntensity,
                startUs = nextStartUs,
                durationUs = 3_000_000L,
                recordUndo = false
            )
            if (created != null) {
                activeId = created.id
                selectedPresetId = created.effectPresetId
                isCurrentItemNew = true
            } else {
                vm.cancelOverlayEditSession()
                isCurrentItemNew = false
                vm.beginOverlayEditSession()
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
    }

    val handleDelete = {
        if (!isCommitted) {
            val vm = resolvedViewModel
            val id = activeId
            isCommitted = true
            if (vm != null) {
                if (isCurrentItemNew) {
                    vm.cancelOverlayEditSession()
                } else if (id != null) {
                    vm.cancelOverlayEditSession()
                    if (vm.uiState.value.selectedOverlayId != id) {
                        vm.selectOverlay(id)
                    }
                    vm.deleteSelectedOverlay()
                } else {
                    vm.cancelOverlayEditSession()
                }
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                isCommitted = true
                resolvedViewModel?.cancelOverlayEditSession()
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    PresetGridBottomSheet(
        title = "Effect",
        onDismiss = handleClose,
        onAddClick = handleAdd,
        onDeleteClick = handleDelete,
        deleteEnabled = activeId != null,
        onConfirmClick = handleDone,
        modifier = modifier
    ) {
        items(
            items = EFFECT_PRESETS,
            key = { it.id }
        ) { preset ->
            EffectSquareGridCard(
                preset = preset,
                isSelected = preset.id == selectedPresetId,
                onClick = {
                    selectedPresetId = preset.id
                    applyLive(preset.id)
                }
            )
        }
    }
}

/**
 * Dedicated Effect Adjustment Interface opened from the Effect Tools "ADJUST" button.
 * Provides live Effect Intensity adjustment (0%–100%), quick intensity steps, Reset, and Cancel/Done undo support.
 */
@Composable
internal fun EffectIntensityAdjustSheet(
    targetOverlayId: String?,
    presetId: Int,
    initialIntensity: Float,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val safePresetId = if (presetId in 0..8) presetId else 0
    val presetName = FilterSheetUiSpec.resolveEffectPresetName(safePresetId)

    var currentIntensity by remember(targetOverlayId) {
        mutableFloatStateOf(
            FilterSheetUiSpec.sanitizeFilterIntensity(
                initialIntensity,
                defaultValue = FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY
            )
        )
    }
    var isCommitted by remember { mutableStateOf(false) }

    LaunchedEffect(targetOverlayId) {
        if (resolvedViewModel != null) {
            if (targetOverlayId != null && resolvedViewModel.uiState.value.selectedOverlayId != targetOverlayId) {
                resolvedViewModel.selectOverlay(targetOverlayId)
            }
            resolvedViewModel.beginOverlayEditSession()
        }
    }

    fun applyLiveIntensity(newIntensity: Float) {
        val clamped = FilterSheetUiSpec.sanitizeFilterIntensity(
            newIntensity,
            defaultValue = FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY
        )
        currentIntensity = clamped
        val vm = resolvedViewModel
        if (vm != null) {
            if (targetOverlayId != null && vm.uiState.value.selectedOverlayId != targetOverlayId) {
                vm.selectOverlay(targetOverlayId)
            }
            vm.updateSelectedEffectLayer(safePresetId, clamped)
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel?.cancelOverlayEditSession()
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        if (!isCommitted) {
            isCommitted = true
            val vm = resolvedViewModel
            if (vm != null) {
                if (targetOverlayId != null && vm.uiState.value.selectedOverlayId != targetOverlayId) {
                    vm.selectOverlay(targetOverlayId)
                }
                vm.commitSelectedEffectLayer(safePresetId, currentIntensity)
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                isCommitted = true
                resolvedViewModel?.cancelOverlayEditSession()
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    val colors = FlowCutTheme.colors
    val percent = FilterSheetUiSpec.intensityPercent(currentIntensity)
    val isModifiedFromDefault = abs(currentIntensity - FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY) > 0.005f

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
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SectionSpacing)
        ) {
            EditorSheetSliderRow(
                label = "Intensity",
                value = currentIntensity,
                onValueChange = { newVal -> applyLiveIntensity(newVal) },
                valueRange = 0f..1f,
                valueText = "$percent%",
                accentValueText = true
            )

            if (safePresetId == 0) {
                Text(
                    text = "Select an effect preset to preview intensity changes",
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Quick Precision Intensity Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (step in FilterSheetUiSpec.INTENSITY_QUICK_STEPS) {
                    val stepPercent = FilterSheetUiSpec.intensityPercent(step)
                    val isActive = abs(currentIntensity - step) < 0.02f
                    EditorSheetToggleChip(
                        label = "$stepPercent%",
                        selected = isActive,
                        onClick = { applyLiveIntensity(step) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            EditorSheetBottomBar(
                title = "Effect",
                badgeText = presetName,
                onLeadingClick = handleClose,
                onConfirm = handleDone,
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "Reset",
                        selected = false,
                        enabled = isModifiedFromDefault,
                        onClick = { applyLiveIntensity(FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY) }
                    )
                }
            )
        }
    }
}

/**
 * Uniform 1:1 square Mosaic card used across the 5-column Mosaic grid.
 * Renders "No Mosaic" cleanly without an unnecessary background box when unselected
 * while preserving identical square dimensions, spacing, and accent selection border.
 */
@Composable
internal fun MosaicSquareGridCard(
    preset: MosaicPresetInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (MosaicSheetUiSpec.isNoMosaic(preset.id)) {
        val colors = FlowCutTheme.colors
        EditorSheetSquareTile(
            isSelected = isSelected,
            onClick = onClick,
            modifier = modifier
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = preset.icon,
                    contentDescription = preset.name,
                    tint = if (isSelected) colors.accent else colors.textSecondary,
                    modifier = Modifier.size(FilterSheetUiSpec.TILE_ICON_SIZE)
                )
                Text(
                    text = preset.name,
                    color = if (isSelected) colors.accent else colors.textPrimary.copy(alpha = 0.88f),
                    fontSize = 9.5.sp,
                    lineHeight = 11.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    } else {
        ToolPresetSquareTile(
            name = preset.name,
            gradient = preset.gradient,
            isSelected = isSelected,
            onClick = onClick,
            modifier = modifier,
            icon = preset.icon,
            iconTint = preset.iconTint
        )
    }
}

@Composable
internal fun MosaicPinLayerSheet(
    targetOverlayId: String?,
    initialStyle: Int,
    initialIntensity: Float,
    initialFeather: Float,
    isNewItem: Boolean,
    playheadUs: Long,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var activeId by remember { mutableStateOf(targetOverlayId) }
    var isCurrentItemNew by remember { mutableStateOf(isNewItem) }
    var selectedStyle by remember {
        mutableIntStateOf(MosaicSheetUiSpec.sanitizeStyleId(initialStyle, fallback = 0))
    }
    val preservedIntensity = remember(targetOverlayId, initialIntensity) {
        FilterSheetUiSpec.sanitizeMosaicIntensity(initialIntensity)
    }
    val preservedFeather = remember(targetOverlayId, initialFeather) {
        FilterSheetUiSpec.sanitizeMosaicFeather(initialFeather)
    }
    var isCommitted by remember { mutableStateOf(false) }

    LaunchedEffect(targetOverlayId, isNewItem) {
        if (resolvedViewModel != null) {
            if (!isNewItem && activeId != null && resolvedViewModel.uiState.value.selectedOverlayId != activeId) {
                resolvedViewModel.selectOverlay(activeId)
            }
            resolvedViewModel.beginOverlayEditSession()
            if (isNewItem && activeId == null) {
                val created = resolvedViewModel.addMosaicLayer(
                    style = selectedStyle,
                    intensity = preservedIntensity,
                    feather = preservedFeather,
                    startUs = playheadUs,
                    durationUs = 3_000_000L,
                    recordUndo = false
                )
                activeId = created?.id
                isCurrentItemNew = true
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    fun applyLive(style: Int) {
        val vm = resolvedViewModel
        if (vm != null) {
            val id = activeId
            if (id != null && vm.uiState.value.selectedOverlayId != id) {
                vm.selectOverlay(id)
            }
            vm.updateSelectedMosaicLayer(style, preservedIntensity, preservedFeather)
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel?.cancelOverlayEditSession()
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        if (!isCommitted) {
            isCommitted = true
            val vm = resolvedViewModel
            if (vm != null) {
                val id = activeId
                if (id != null && vm.uiState.value.selectedOverlayId != id) {
                    vm.selectOverlay(id)
                }
                vm.commitSelectedMosaicLayer(selectedStyle, preservedIntensity, preservedFeather)
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleAdd = {
        val vm = resolvedViewModel
        if (vm != null && !isCommitted) {
            val currentId = activeId
            if (currentId != null) {
                if (vm.uiState.value.selectedOverlayId != currentId) {
                    vm.selectOverlay(currentId)
                }
                vm.commitSelectedMosaicLayer(selectedStyle, preservedIntensity, preservedFeather)
            }
            vm.beginOverlayEditSession()
            val styleForNew = if (MosaicSheetUiSpec.isNoMosaic(selectedStyle)) 0 else selectedStyle
            val created = vm.addMosaicLayer(
                style = styleForNew,
                intensity = preservedIntensity,
                feather = preservedFeather,
                startUs = playheadUs,
                durationUs = 3_000_000L,
                recordUndo = false
            )
            if (created != null) {
                activeId = created.id
                selectedStyle = created.mosaicStyle
                isCurrentItemNew = true
            } else {
                vm.cancelOverlayEditSession()
                isCurrentItemNew = false
                vm.beginOverlayEditSession()
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
    }

    val handleDelete = {
        if (!isCommitted) {
            val vm = resolvedViewModel
            val id = activeId
            isCommitted = true
            if (vm != null) {
                if (isCurrentItemNew) {
                    vm.cancelOverlayEditSession()
                } else if (id != null) {
                    vm.cancelOverlayEditSession()
                    if (vm.uiState.value.selectedOverlayId != id) {
                        vm.selectOverlay(id)
                    }
                    vm.deleteSelectedOverlay()
                } else {
                    vm.cancelOverlayEditSession()
                }
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                isCommitted = true
                resolvedViewModel?.cancelOverlayEditSession()
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    PresetGridBottomSheet(
        title = "Mosaic",
        columns = MosaicSheetUiSpec.GRID_COLUMNS,
        wrapContentHeight = MosaicSheetUiSpec.WRAP_CONTENT_HEIGHT,
        onDismiss = handleClose,
        onAddClick = handleAdd,
        onDeleteClick = handleDelete,
        deleteEnabled = activeId != null,
        onConfirmClick = handleDone,
        modifier = modifier
    ) {
        items(
            items = MOSAIC_PRESETS,
            key = { it.id }
        ) { preset ->
            MosaicSquareGridCard(
                preset = preset,
                isSelected = preset.id == selectedStyle,
                onClick = {
                    selectedStyle = preset.id
                    applyLive(preset.id)
                }
            )
        }
    }
}

/**
 * Dedicated Mosaic Adjustment Interface opened from the Mosaic Tools "ADJUST" button.
 * Provides live Mosaic Intensity adjustment (10%–100%), quick intensity steps, Edge Softness (Feather),
 * Reset, and Cancel/Done undo support.
 */
@Composable
internal fun MosaicIntensityAdjustSheet(
    targetOverlayId: String?,
    styleId: Int,
    initialIntensity: Float,
    initialFeather: Float,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val safeStyleId = MosaicSheetUiSpec.sanitizeStyleId(styleId, fallback = 0)
    val styleName = FilterSheetUiSpec.resolveMosaicStyleName(safeStyleId)

    var currentIntensity by remember(targetOverlayId) {
        mutableFloatStateOf(FilterSheetUiSpec.sanitizeMosaicIntensity(initialIntensity))
    }
    var currentFeather by remember(targetOverlayId) {
        mutableFloatStateOf(FilterSheetUiSpec.sanitizeMosaicFeather(initialFeather))
    }
    var isCommitted by remember { mutableStateOf(false) }

    LaunchedEffect(targetOverlayId) {
        if (resolvedViewModel != null) {
            if (targetOverlayId != null && resolvedViewModel.uiState.value.selectedOverlayId != targetOverlayId) {
                resolvedViewModel.selectOverlay(targetOverlayId)
            }
            resolvedViewModel.beginOverlayEditSession()
        }
    }

    fun applyLive(newIntensity: Float, newFeather: Float) {
        val clampedIntensity = FilterSheetUiSpec.sanitizeMosaicIntensity(newIntensity)
        val clampedFeather = FilterSheetUiSpec.sanitizeMosaicFeather(newFeather)
        currentIntensity = clampedIntensity
        currentFeather = clampedFeather
        val vm = resolvedViewModel
        if (vm != null) {
            if (targetOverlayId != null && vm.uiState.value.selectedOverlayId != targetOverlayId) {
                vm.selectOverlay(targetOverlayId)
            }
            vm.updateSelectedMosaicLayer(safeStyleId, clampedIntensity, clampedFeather)
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel?.cancelOverlayEditSession()
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        if (!isCommitted) {
            isCommitted = true
            val vm = resolvedViewModel
            if (vm != null) {
                if (targetOverlayId != null && vm.uiState.value.selectedOverlayId != targetOverlayId) {
                    vm.selectOverlay(targetOverlayId)
                }
                vm.commitSelectedMosaicLayer(safeStyleId, currentIntensity, currentFeather)
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                isCommitted = true
                resolvedViewModel?.cancelOverlayEditSession()
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    val intensityPercent = FilterSheetUiSpec.intensityPercent(currentIntensity)
    val featherPercent = FilterSheetUiSpec.mosaicFeatherPercent(currentFeather)
    val isModifiedFromDefault =
        abs(currentIntensity - FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY) > 0.005f ||
            abs(currentFeather - FilterSheetUiSpec.DEFAULT_MOSAIC_FEATHER) > 0.005f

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
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SectionSpacing)
        ) {
            EditorSheetSliderRow(
                label = "Intensity",
                value = currentIntensity,
                onValueChange = { newVal -> applyLive(newVal, currentFeather) },
                valueRange = FilterSheetUiSpec.MIN_MOSAIC_INTENSITY..1f,
                valueText = "$intensityPercent%",
                accentValueText = true
            )

            EditorSheetSliderRow(
                label = "Feather",
                value = currentFeather,
                onValueChange = { newVal -> applyLive(currentIntensity, newVal) },
                valueRange = 0f..FilterSheetUiSpec.MAX_MOSAIC_FEATHER,
                valueText = "$featherPercent%",
                accentValueText = true
            )

            // Quick Precision Intensity Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (step in FilterSheetUiSpec.INTENSITY_QUICK_STEPS) {
                    val stepPercent = FilterSheetUiSpec.intensityPercent(step)
                    val isActive = abs(currentIntensity - step) < 0.02f
                    EditorSheetToggleChip(
                        label = "$stepPercent%",
                        selected = isActive,
                        onClick = { applyLive(step, currentFeather) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            EditorSheetBottomBar(
                title = "Mosaic",
                badgeText = styleName,
                onLeadingClick = handleClose,
                onConfirm = handleDone,
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "Reset",
                        selected = false,
                        enabled = isModifiedFromDefault,
                        onClick = {
                            applyLive(
                                FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY,
                                FilterSheetUiSpec.DEFAULT_MOSAIC_FEATHER
                            )
                        }
                    )
                }
            )
        }
    }
}

/**
 * Consolidated UI state holder for Filter, Effect, and Mosaic picker & adjustment sheets.
 * Keeps EditorScreen() bytecode well below the JVM 64KB method limit by replacing
 * individual remember/mutableStateOf slots and inline handlers with one object.
 */
internal class FilterEffectSheetState {
    var isFilterSheetVisible by mutableStateOf(false)
    var isFilterAdjustSheetVisible by mutableStateOf(false)
    var isEffectSheetVisible by mutableStateOf(false)
    var isEffectAdjustSheetVisible by mutableStateOf(false)
    var isMosaicSheetVisible by mutableStateOf(false)
    var isMosaicAdjustSheetVisible by mutableStateOf(false)

    var filterTargetOverlayId by mutableStateOf<String?>(null)
    var filterInitialPresetId by mutableIntStateOf(1)
    var filterInitialIntensity by mutableFloatStateOf(FilterSheetUiSpec.DEFAULT_INTENSITY)
    var filterIsNewItem by mutableStateOf(false)

    var effectTargetOverlayId by mutableStateOf<String?>(null)
    var effectInitialPresetId by mutableIntStateOf(1)
    var effectInitialIntensity by mutableFloatStateOf(FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY)
    var effectIsNewItem by mutableStateOf(false)

    var mosaicTargetOverlayId by mutableStateOf<String?>(null)
    var mosaicInitialStyle by mutableIntStateOf(0)
    var mosaicInitialIntensity by mutableFloatStateOf(FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY)
    var mosaicInitialFeather by mutableFloatStateOf(FilterSheetUiSpec.DEFAULT_MOSAIC_FEATHER)
    var mosaicIsNewItem by mutableStateOf(false)

    fun dismissAll() {
        isFilterSheetVisible = false
        isFilterAdjustSheetVisible = false
        isEffectSheetVisible = false
        isEffectAdjustSheetVisible = false
        isMosaicSheetVisible = false
        isMosaicAdjustSheetVisible = false
    }

    fun openFilterEdit(item: com.flowcut.app.engine.OverlayItem) {
        filterTargetOverlayId = item.id
        filterInitialPresetId = item.filterPresetId
        filterInitialIntensity = item.filterIntensity
        filterIsNewItem = false
        dismissAll()
        isFilterSheetVisible = true
    }

    fun openFilterAdjust(item: com.flowcut.app.engine.OverlayItem) {
        filterTargetOverlayId = item.id
        filterInitialPresetId = item.filterPresetId
        filterInitialIntensity = item.filterIntensity
        filterIsNewItem = false
        dismissAll()
        isFilterAdjustSheetVisible = true
    }

    fun openEffectEdit(item: com.flowcut.app.engine.OverlayItem) {
        effectTargetOverlayId = item.id
        effectInitialPresetId = item.effectPresetId
        effectInitialIntensity = item.effectIntensity
        effectIsNewItem = false
        dismissAll()
        isEffectSheetVisible = true
    }

    fun openEffectAdjust(item: com.flowcut.app.engine.OverlayItem) {
        effectTargetOverlayId = item.id
        effectInitialPresetId = item.effectPresetId
        effectInitialIntensity = item.effectIntensity
        effectIsNewItem = false
        dismissAll()
        isEffectAdjustSheetVisible = true
    }

    fun openMosaicEdit(item: com.flowcut.app.engine.OverlayItem) {
        mosaicTargetOverlayId = item.id
        mosaicInitialStyle = item.mosaicStyle
        mosaicInitialIntensity = item.mosaicIntensity
        mosaicInitialFeather = item.mosaicFeather
        mosaicIsNewItem = false
        dismissAll()
        isMosaicSheetVisible = true
    }

    fun openMosaicAdjust(item: com.flowcut.app.engine.OverlayItem) {
        mosaicTargetOverlayId = item.id
        mosaicInitialStyle = item.mosaicStyle
        mosaicInitialIntensity = item.mosaicIntensity
        mosaicInitialFeather = item.mosaicFeather
        mosaicIsNewItem = false
        dismissAll()
        isMosaicAdjustSheetVisible = true
    }

    fun openFilterForTarget(targetItem: com.flowcut.app.engine.OverlayItem?) {
        if (targetItem != null) {
            filterTargetOverlayId = targetItem.id
            filterInitialPresetId = targetItem.filterPresetId
            filterInitialIntensity = targetItem.filterIntensity
            filterIsNewItem = false
        } else {
            filterTargetOverlayId = null
            filterInitialPresetId = 1
            filterInitialIntensity = FilterSheetUiSpec.DEFAULT_INTENSITY
            filterIsNewItem = true
        }
        dismissAll()
        isFilterSheetVisible = true
    }

    fun openEffectForTarget(targetItem: com.flowcut.app.engine.OverlayItem?) {
        if (targetItem != null) {
            effectTargetOverlayId = targetItem.id
            effectInitialPresetId = targetItem.effectPresetId
            effectInitialIntensity = targetItem.effectIntensity
            effectIsNewItem = false
        } else {
            effectTargetOverlayId = null
            effectInitialPresetId = 1
            effectInitialIntensity = FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY
            effectIsNewItem = true
        }
        dismissAll()
        isEffectSheetVisible = true
    }

    fun openMosaicForTarget(targetItem: com.flowcut.app.engine.OverlayItem?) {
        if (targetItem != null) {
            mosaicTargetOverlayId = targetItem.id
            mosaicInitialStyle = targetItem.mosaicStyle
            mosaicInitialIntensity = targetItem.mosaicIntensity
            mosaicInitialFeather = targetItem.mosaicFeather
            mosaicIsNewItem = false
        } else {
            mosaicTargetOverlayId = null
            mosaicInitialStyle = 0
            mosaicInitialIntensity = FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY
            mosaicInitialFeather = FilterSheetUiSpec.DEFAULT_MOSAIC_FEATHER
            mosaicIsNewItem = true
        }
        dismissAll()
        isMosaicSheetVisible = true
    }

    fun openNewMosaic() {
        openMosaicForTarget(null)
    }
}

internal fun openFilterFromToolbar(
    state: FilterEffectSheetState,
    resolvedViewModel: EditorViewModel?,
    selectedOverlayId: String?,
    playheadUs: Long,
    forceNewAtPlayhead: Boolean,
    onCapReached: (String) -> Unit
): Boolean {
    val curLayers = resolvedViewModel?.layerItems ?: emptyList()
    val selItem = curLayers.firstOrNull { it.id == selectedOverlayId }
    val itemAtPlayhead = curLayers.firstOrNull {
        it.type == com.flowcut.app.engine.LayerType.FILTER && playheadUs in it.startUs until it.endUs
    }
    val targetItem = if (forceNewAtPlayhead) {
        itemAtPlayhead
    } else if (selItem?.type == com.flowcut.app.engine.LayerType.FILTER && playheadUs in selItem.startUs..selItem.endUs) {
        selItem
    } else {
        itemAtPlayhead
    }
    if (targetItem != null) {
        resolvedViewModel?.selectOverlay(targetItem.id)
        state.openFilterForTarget(targetItem)
        return true
    }
    if (resolvedViewModel != null && !com.flowcut.app.engine.canAddLayerItem(curLayers, com.flowcut.app.engine.LayerType.FILTER)) {
        onCapReached(com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.FILTER))
        return false
    }
    state.openFilterForTarget(null)
    return true
}

internal fun openEffectFromToolbar(
    state: FilterEffectSheetState,
    resolvedViewModel: EditorViewModel?,
    selectedOverlayId: String?,
    playheadUs: Long,
    forceNewAtPlayhead: Boolean,
    onCapReached: (String) -> Unit
): Boolean {
    val curLayers = resolvedViewModel?.layerItems ?: emptyList()
    val selItem = curLayers.firstOrNull { it.id == selectedOverlayId }
    val itemAtPlayhead = curLayers.firstOrNull {
        it.type == com.flowcut.app.engine.LayerType.EFFECT && playheadUs in it.startUs until it.endUs
    }
    val targetItem = if (forceNewAtPlayhead) {
        itemAtPlayhead
    } else if (selItem?.type == com.flowcut.app.engine.LayerType.EFFECT && playheadUs in selItem.startUs..selItem.endUs) {
        selItem
    } else {
        itemAtPlayhead
    }
    if (targetItem != null) {
        resolvedViewModel?.selectOverlay(targetItem.id)
        state.openEffectForTarget(targetItem)
        return true
    }
    if (resolvedViewModel != null && !com.flowcut.app.engine.canAddLayerItem(curLayers, com.flowcut.app.engine.LayerType.EFFECT)) {
        onCapReached(com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.EFFECT))
        return false
    }
    state.openEffectForTarget(null)
    return true
}

internal fun openMosaicFromToolbar(
    state: FilterEffectSheetState,
    resolvedViewModel: EditorViewModel?,
    selectedOverlayId: String?,
    playheadUs: Long,
    forceNew: Boolean,
    onCapReached: (String) -> Unit
): Boolean {
    val curLayers = resolvedViewModel?.layerItems ?: emptyList()
    val selItem = curLayers.firstOrNull { it.id == selectedOverlayId }
    val targetItem = if (forceNew) {
        null
    } else if (selItem?.type == com.flowcut.app.engine.LayerType.MOSAIC) {
        selItem
    } else {
        curLayers.firstOrNull {
            it.type == com.flowcut.app.engine.LayerType.MOSAIC && playheadUs in it.startUs..it.endUs
        }
    }
    if (targetItem != null) {
        resolvedViewModel?.selectOverlay(targetItem.id)
        state.openMosaicForTarget(targetItem)
        return true
    }
    if (resolvedViewModel != null && !com.flowcut.app.engine.canAddLayerItem(curLayers, com.flowcut.app.engine.LayerType.MOSAIC)) {
        onCapReached(com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.MOSAIC))
        return false
    }
    state.openNewMosaic()
    return true
}

/**
 * Isolated sheet host for Filter, Effect, and Mosaic picker & intensity adjustment sheets.
 * Keeps EditorScreen method bytecode safely under the JVM 64KB limit.
 */
@Composable
internal fun FilterAndEffectSheetsHost(
    state: FilterEffectSheetState,
    playheadUs: Long,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit
) {
    if (state.isFilterSheetVisible) {
        FilterPinLayerSheet(
            targetOverlayId = state.filterTargetOverlayId,
            initialPresetId = state.filterInitialPresetId,
            initialIntensity = state.filterInitialIntensity,
            isNewItem = state.filterIsNewItem,
            playheadUs = playheadUs,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = onWakeFrameDriver,
            onDismiss = { state.isFilterSheetVisible = false }
        )
    }

    if (state.isFilterAdjustSheetVisible) {
        FilterIntensityAdjustSheet(
            targetOverlayId = state.filterTargetOverlayId,
            presetId = state.filterInitialPresetId,
            initialIntensity = state.filterInitialIntensity,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = onWakeFrameDriver,
            onDismiss = { state.isFilterAdjustSheetVisible = false }
        )
    }

    if (state.isEffectSheetVisible) {
        EffectPinLayerSheet(
            targetOverlayId = state.effectTargetOverlayId,
            initialPresetId = state.effectInitialPresetId,
            initialIntensity = state.effectInitialIntensity,
            isNewItem = state.effectIsNewItem,
            playheadUs = playheadUs,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = onWakeFrameDriver,
            onDismiss = { state.isEffectSheetVisible = false }
        )
    }

    if (state.isEffectAdjustSheetVisible) {
        EffectIntensityAdjustSheet(
            targetOverlayId = state.effectTargetOverlayId,
            presetId = state.effectInitialPresetId,
            initialIntensity = state.effectInitialIntensity,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = onWakeFrameDriver,
            onDismiss = { state.isEffectAdjustSheetVisible = false }
        )
    }

    if (state.isMosaicSheetVisible) {
        MosaicPinLayerSheet(
            targetOverlayId = state.mosaicTargetOverlayId,
            initialStyle = state.mosaicInitialStyle,
            initialIntensity = state.mosaicInitialIntensity,
            initialFeather = state.mosaicInitialFeather,
            isNewItem = state.mosaicIsNewItem,
            playheadUs = playheadUs,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = onWakeFrameDriver,
            onDismiss = { state.isMosaicSheetVisible = false }
        )
    }

    if (state.isMosaicAdjustSheetVisible) {
        MosaicIntensityAdjustSheet(
            targetOverlayId = state.mosaicTargetOverlayId,
            styleId = state.mosaicInitialStyle,
            initialIntensity = state.mosaicInitialIntensity,
            initialFeather = state.mosaicInitialFeather,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = onWakeFrameDriver,
            onDismiss = { state.isMosaicAdjustSheetVisible = false }
        )
    }
}
