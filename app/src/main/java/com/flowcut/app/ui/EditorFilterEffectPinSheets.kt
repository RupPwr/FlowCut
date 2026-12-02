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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.Dehaze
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
 * Pure layout constants and deterministic helpers for the Filter picker & Filter adjustment sheets.
 */
object FilterSheetUiSpec {
    const val GRID_COLUMNS = 4
    const val DEFAULT_INTENSITY = 0.80f
    const val DEFAULT_EFFECT_INTENSITY = 0.70f
    const val DEFAULT_MOSAIC_INTENSITY = 0.50f
    const val MIN_MOSAIC_INTENSITY = 0.10f
    const val DEFAULT_MOSAIC_FEATHER = 0.05f
    const val MAX_MOSAIC_FEATHER = 0.30f
    val INTENSITY_QUICK_STEPS: List<Float> = listOf(0.25f, 0.50f, 0.75f, 1.00f)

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

data class MosaicPresetInfo(
    val id: Int,
    val name: String,
    val icon: ImageVector,
    val gradient: Brush,
    val iconTint: Color = Color.White
)

val MOSAIC_PRESETS = listOf(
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
 * Uniform 1:1 square Filter card used across the 4-column Filter grid.
 */
@Composable
internal fun FilterSquareGridCard(
    preset: FilterPresetInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .background(preset.gradient)
            .border(
                BorderStroke(
                    width = if (isSelected) 2.dp else 0.75.dp,
                    color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                ),
                shape = shape
            )
            .clickable(onClick = onClick)
    ) {
        if (preset.id == 0) {
            Icon(
                imageVector = Icons.Default.Block,
                contentDescription = "None",
                tint = Color(0xFFA1A1AA),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 12.dp)
                    .size(22.dp)
            )
        }

        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(16.dp)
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

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xCC0D0E12))
                    )
                )
                .padding(horizontal = 4.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = preset.name,
                color = if (isSelected) PINK_RED_ACCENT else Color.White,
                fontSize = 10.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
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

    val activePresetName = FilterSheetUiSpec.resolveFilterPresetName(selectedPresetId)

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp)
        ) {
            // Compact Top Header Row (Cancel, Title, Done)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Filters",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $activePresetName",
                        color = if (selectedPresetId > 0) PINK_RED_ACCENT else Color(0xFF8E8E93),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = handleDone,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 4-Column Grid of Uniform Square Filter Boxes (Intensity slider moved to Filter Adjust sheet)
            LazyVerticalGrid(
                columns = GridCells.Fixed(FilterSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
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

    val percent = FilterSheetUiSpec.intensityPercent(currentIntensity)
    val isModifiedFromDefault = abs(currentIntensity - FilterSheetUiSpec.DEFAULT_INTENSITY) > 0.005f

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 12.dp, start = 14.dp, end = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Header Row: Close, Title + Active Filter Name, Reset, Done
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Filter Adjust",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $presetName",
                        color = if (safePresetId > 0) PINK_RED_ACCENT else Color(0xFF8E8E93),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TextButton(
                        onClick = { applyLiveIntensity(FilterSheetUiSpec.DEFAULT_INTENSITY) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Reset",
                            color = if (isModifiedFromDefault) PINK_RED_ACCENT else Color(0xFF8E8E93),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    IconButton(
                        onClick = handleDone,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Done",
                            tint = PINK_RED_ACCENT,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            // Intensity Slider Section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Filter Intensity",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "$percent%",
                        color = PINK_RED_ACCENT,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "0%",
                        color = Color(0xFF8E8E93),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    FlowCutSlider(
                        value = currentIntensity,
                        onValueChange = { newVal -> applyLiveIntensity(newVal) },
                        valueRange = 0f..1f,
                        valueLabel = "$percent",
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "100%",
                        color = Color(0xFF8E8E93),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (safePresetId == 0) {
                    Text(
                        text = "Select a filter preset to preview intensity changes",
                        color = Color(0xFF8E8E93),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Quick Precision Intensity Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (step in FilterSheetUiSpec.INTENSITY_QUICK_STEPS) {
                    val stepPercent = FilterSheetUiSpec.intensityPercent(step)
                    val isActive = abs(currentIntensity - step) < 0.02f
                    Surface(
                        onClick = { applyLiveIntensity(step) },
                        shape = RoundedCornerShape(8.dp),
                        color = if (isActive) PINK_RED_ACCENT.copy(alpha = 0.20f) else DARK_CARD_BG,
                        border = BorderStroke(
                            width = if (isActive) 1.dp else 0.5.dp,
                            color = if (isActive) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "$stepPercent%",
                                color = if (isActive) PINK_RED_ACCENT else Color.White,
                                fontSize = 11.sp,
                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Uniform 1:1 square Effect card used across the 4-column Effect grid.
 */
@Composable
internal fun EffectSquareGridCard(
    preset: EffectPresetInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .background(preset.gradient)
            .border(
                BorderStroke(
                    width = if (isSelected) 2.dp else 0.75.dp,
                    color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                ),
                shape = shape
            )
            .clickable(onClick = onClick)
    ) {
        Icon(
            imageVector = preset.icon,
            contentDescription = preset.name,
            tint = preset.iconTint,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 14.dp)
                .size(26.dp)
        )

        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(16.dp)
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

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xCC0D0E12))
                    )
                )
                .padding(horizontal = 4.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = preset.name,
                color = if (isSelected) PINK_RED_ACCENT else Color.White,
                fontSize = 10.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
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

    val activePresetName = FilterSheetUiSpec.resolveEffectPresetName(selectedPresetId)

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp)
        ) {
            // Compact Top Header Row (Cancel, Title + Active Effect, Done)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Effects",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $activePresetName",
                        color = if (selectedPresetId > 0) PINK_RED_ACCENT else Color(0xFF8E8E93),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = handleDone,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 4-Column Grid of Uniform Square Effect Boxes (Intensity slider moved to Effect Adjust sheet)
            LazyVerticalGrid(
                columns = GridCells.Fixed(FilterSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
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

    val percent = FilterSheetUiSpec.intensityPercent(currentIntensity)
    val isModifiedFromDefault = abs(currentIntensity - FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY) > 0.005f

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 12.dp, start = 14.dp, end = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Header Row: Close, Title + Active Effect Name, Reset, Done
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Effect Adjust",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $presetName",
                        color = if (safePresetId > 0) PINK_RED_ACCENT else Color(0xFF8E8E93),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TextButton(
                        onClick = { applyLiveIntensity(FilterSheetUiSpec.DEFAULT_EFFECT_INTENSITY) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Reset",
                            color = if (isModifiedFromDefault) PINK_RED_ACCENT else Color(0xFF8E8E93),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    IconButton(
                        onClick = handleDone,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Done",
                            tint = PINK_RED_ACCENT,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            // Intensity Slider Section
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Effect Intensity",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "$percent%",
                        color = PINK_RED_ACCENT,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "0%",
                        color = Color(0xFF8E8E93),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    FlowCutSlider(
                        value = currentIntensity,
                        onValueChange = { newVal -> applyLiveIntensity(newVal) },
                        valueRange = 0f..1f,
                        valueLabel = "$percent",
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "100%",
                        color = Color(0xFF8E8E93),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (safePresetId == 0) {
                    Text(
                        text = "Select an effect preset to preview intensity changes",
                        color = Color(0xFF8E8E93),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Quick Precision Intensity Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (step in FilterSheetUiSpec.INTENSITY_QUICK_STEPS) {
                    val stepPercent = FilterSheetUiSpec.intensityPercent(step)
                    val isActive = abs(currentIntensity - step) < 0.02f
                    Surface(
                        onClick = { applyLiveIntensity(step) },
                        shape = RoundedCornerShape(8.dp),
                        color = if (isActive) PINK_RED_ACCENT.copy(alpha = 0.20f) else DARK_CARD_BG,
                        border = BorderStroke(
                            width = if (isActive) 1.dp else 0.5.dp,
                            color = if (isActive) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "$stepPercent%",
                                color = if (isActive) PINK_RED_ACCENT else Color.White,
                                fontSize = 11.sp,
                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Uniform 1:1 square Mosaic card used across the 4-column Mosaic grid.
 */
@Composable
internal fun MosaicSquareGridCard(
    preset: MosaicPresetInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .background(preset.gradient)
            .border(
                BorderStroke(
                    width = if (isSelected) 2.dp else 0.75.dp,
                    color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                ),
                shape = shape
            )
            .clickable(onClick = onClick)
    ) {
        Icon(
            imageVector = preset.icon,
            contentDescription = preset.name,
            tint = preset.iconTint,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 14.dp)
                .size(26.dp)
        )

        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(16.dp)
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

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xCC0D0E12))
                    )
                )
                .padding(horizontal = 4.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = preset.name,
                color = if (isSelected) PINK_RED_ACCENT else Color.White,
                fontSize = 10.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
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
    var selectedStyle by remember { mutableIntStateOf(if (initialStyle in 0..7) initialStyle else 0) }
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

    val activeStyleName = FilterSheetUiSpec.resolveMosaicStyleName(selectedStyle)

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp)
        ) {
            // Compact Top Header Row (Cancel, Title + Active Mosaic Style, Done)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Mosaic",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $activeStyleName",
                        color = PINK_RED_ACCENT,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = handleDone,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 4-Column Grid of Uniform Square Mosaic Boxes (Intensity slider moved to Mosaic Adjust sheet)
            LazyVerticalGrid(
                columns = GridCells.Fixed(FilterSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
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
    val safeStyleId = if (styleId in 0..7) styleId else 0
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
        size = EditorSheetSize.SMALL,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 10.dp, start = 14.dp, end = 14.dp)
        ) {
            // Header Row: Close, Title + Active Mosaic Style, Reset, Done
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Mosaic Adjust",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $styleName",
                        color = PINK_RED_ACCENT,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TextButton(
                        onClick = {
                            applyLive(
                                FilterSheetUiSpec.DEFAULT_MOSAIC_INTENSITY,
                                FilterSheetUiSpec.DEFAULT_MOSAIC_FEATHER
                            )
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Reset",
                            color = if (isModifiedFromDefault) PINK_RED_ACCENT else Color(0xFF8E8E93),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    IconButton(
                        onClick = handleDone,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Done",
                            tint = PINK_RED_ACCENT,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Mosaic Intensity Slider Section (10%..100%)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Mosaic Intensity",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "$intensityPercent%",
                        color = PINK_RED_ACCENT,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "10%",
                        color = Color(0xFF8E8E93),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                    FlowCutSlider(
                        value = currentIntensity,
                        onValueChange = { newVal -> applyLive(newVal, currentFeather) },
                        valueRange = FilterSheetUiSpec.MIN_MOSAIC_INTENSITY..1f,
                        valueLabel = "$intensityPercent",
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "100%",
                        color = Color(0xFF8E8E93),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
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
                        Surface(
                            onClick = { applyLive(step, currentFeather) },
                            shape = RoundedCornerShape(8.dp),
                            color = if (isActive) PINK_RED_ACCENT.copy(alpha = 0.20f) else DARK_CARD_BG,
                            border = BorderStroke(
                                width = if (isActive) 1.dp else 0.5.dp,
                                color = if (isActive) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(26.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "$stepPercent%",
                                    color = if (isActive) PINK_RED_ACCENT else Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                // Compact Feather / Edge Softness Slider (0%..100%)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Feather",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "$featherPercent%",
                        color = PINK_RED_ACCENT,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "0%",
                        color = Color(0xFF8E8E93),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                    FlowCutSlider(
                        value = currentFeather,
                        onValueChange = { newVal -> applyLive(currentIntensity, newVal) },
                        valueRange = 0f..FilterSheetUiSpec.MAX_MOSAIC_FEATHER,
                        valueLabel = "$featherPercent",
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "100%",
                        color = Color(0xFF8E8E93),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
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
