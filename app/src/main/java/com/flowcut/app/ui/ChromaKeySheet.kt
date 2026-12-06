package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Colorize
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.ChromaKeyMath
import com.flowcut.app.engine.ClipChromaKey
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.PreviewAspectFitMath
import com.flowcut.app.engine.PreviewRenderer
import kotlin.math.roundToInt

enum class ChromaKeyTargetType {
    MAIN_CLIP,
    PIP_OVERLAY
}

/**
 * Shared state holder connecting [ChromaKeySheetHost] and [PreviewChromaColorPickerOverlay]
 * for both Main Clip Layer and PIP Layer Chroma Key editing.
 */
@Stable
class ChromaKeySessionState {
    var isVisible by mutableStateOf(false)
    var targetType by mutableStateOf(ChromaKeyTargetType.MAIN_CLIP)
    var clipIndex by mutableStateOf<Int?>(null)
    var clipId by mutableStateOf<String?>(null)
    var overlayId by mutableStateOf<String?>(null)

    var chromaEnabled by mutableStateOf(false)
    var pickedColorArgb by mutableIntStateOf(ClipChromaKey.DEFAULT_KEY_COLOR_ARGB)
    var threshold by mutableFloatStateOf(0.0f)
    var shadow by mutableFloatStateOf(0.0f)

    var isColorPickerActive by mutableStateOf(true)
    var pickerNormX by mutableFloatStateOf(0.5f)
    var pickerNormY by mutableFloatStateOf(0.5f)

    var origEnabled: Boolean = false
        private set
    var origColorArgb: Int = ClipChromaKey.DEFAULT_KEY_COLOR_ARGB
        private set
    var origThreshold: Float = 0.0f
        private set
    var origShadow: Float = 0.0f
        private set

    fun openForMainClip(index: Int, id: String, current: ClipChromaKey) {
        targetType = ChromaKeyTargetType.MAIN_CLIP
        clipIndex = index
        clipId = id
        overlayId = null
        origEnabled = current.enabled
        origColorArgb = current.colorArgb
        origThreshold = current.threshold.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD)
        origShadow = current.shadow.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
        chromaEnabled = origEnabled
        pickedColorArgb = origColorArgb
        threshold = origThreshold
        shadow = origShadow
        pickerNormX = 0.5f
        pickerNormY = 0.5f
        isColorPickerActive = true
        isVisible = true
    }

    fun openForPip(item: OverlayItem) {
        targetType = ChromaKeyTargetType.PIP_OVERLAY
        clipIndex = null
        clipId = null
        overlayId = item.id
        origEnabled = item.chromaEnabled
        origColorArgb = item.chromaColorArgb
        origThreshold = if (item.chromaEnabled) {
            item.chromaThreshold.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD)
        } else {
            0.0f
        }
        origShadow = if (item.chromaEnabled) {
            item.chromaBlend.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
        } else {
            0.0f
        }
        chromaEnabled = origEnabled
        pickedColorArgb = origColorArgb
        threshold = origThreshold
        shadow = origShadow
        pickerNormX = 0.5f
        pickerNormY = 0.5f
        isColorPickerActive = true
        isVisible = true
    }

    fun applySampledColor(argb: Int) {
        pickedColorArgb = argb
        if (!chromaEnabled || threshold <= ClipChromaKey.MIN_ACTIVE_THRESHOLD) {
            threshold = ChromaKeyMath.strengthPercentToThreshold(ChromaKeyMath.INITIAL_PICK_STRENGTH_PERCENT)
            if (shadow <= 0.001f) {
                shadow = ChromaKeyMath.shadowPercentToBlend(ChromaKeyMath.INITIAL_PICK_SHADOW_PERCENT)
            }
            chromaEnabled = true
        }
    }

    fun resetValues() {
        chromaEnabled = false
        threshold = 0.0f
        shadow = 0.0f
    }

    fun dismiss() {
        isVisible = false
    }
}

/**
 * Unified host for Chroma Key editing on BOTH Main Clip Layer and PIP Layer.
 * Isolated from EditorScreen to keep composition lean and behavior 100% consistent.
 */
@Composable
fun ChromaKeySheetHost(
    state: ChromaKeySessionState,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit
) {
    if (!state.isVisible) return

    fun pushLive(enabled: Boolean, colorArgb: Int, thresholdVal: Float, shadowVal: Float) {
        when (state.targetType) {
            ChromaKeyTargetType.MAIN_CLIP -> {
                val idx = state.clipIndex ?: return
                resolvedViewModel?.setClipChromaKeyLive(
                    clipIndex = idx,
                    chromaKey = ClipChromaKey(
                        enabled = enabled,
                        colorArgb = colorArgb,
                        threshold = thresholdVal.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD),
                        shadow = shadowVal.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
                    )
                )
            }
            ChromaKeyTargetType.PIP_OVERLAY -> {
                val id = state.overlayId ?: return
                resolvedViewModel?.liveUpdatePipCutout(
                    itemId = id,
                    chromaEnabled = enabled,
                    chromaColorArgb = colorArgb,
                    chromaThreshold = thresholdVal.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD),
                    chromaBlend = shadowVal.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
                )
            }
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    fun commitAndClose() {
        when (state.targetType) {
            ChromaKeyTargetType.MAIN_CLIP -> {
                val idx = state.clipIndex
                if (idx != null) {
                    resolvedViewModel?.commitClipChromaKey(
                        clipIndex = idx,
                        chromaKey = ClipChromaKey(
                            enabled = state.chromaEnabled,
                            colorArgb = state.pickedColorArgb,
                            threshold = state.threshold.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD),
                            shadow = state.shadow.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
                        )
                    )
                }
            }
            ChromaKeyTargetType.PIP_OVERLAY -> {
                val id = state.overlayId
                if (id != null) {
                    resolvedViewModel?.updatePipCutout(
                        itemId = id,
                        chromaEnabled = state.chromaEnabled,
                        chromaColorArgb = state.pickedColorArgb,
                        chromaThreshold = state.threshold.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD),
                        chromaBlend = state.shadow.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
                    )
                }
            }
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
        state.dismiss()
    }

    fun cancelAndRestore() {
        pushLive(state.origEnabled, state.origColorArgb, state.origThreshold, state.origShadow)
        when (state.targetType) {
            ChromaKeyTargetType.MAIN_CLIP -> resolvedViewModel?.discardPendingChromaKeyUndo()
            ChromaKeyTargetType.PIP_OVERLAY -> resolvedViewModel?.discardPendingOverlayUndo()
        }
        state.dismiss()
    }

    ChromaKeySheet(
        chromaEnabled = state.chromaEnabled,
        pickedColorArgb = state.pickedColorArgb,
        threshold = state.threshold,
        shadow = state.shadow,
        isColorPickerActive = state.isColorPickerActive,
        onToggleColorPicker = {
            state.isColorPickerActive = !state.isColorPickerActive
        },
        onStrengthChange = { nextThreshold, nextEnabled ->
            state.threshold = nextThreshold
            state.chromaEnabled = nextEnabled
            pushLive(state.chromaEnabled, state.pickedColorArgb, state.threshold, state.shadow)
        },
        onShadowChange = { nextShadow, nextEnabled ->
            state.shadow = nextShadow
            state.chromaEnabled = nextEnabled
            pushLive(state.chromaEnabled, state.pickedColorArgb, state.threshold, state.shadow)
        },
        onReset = {
            state.resetValues()
            pushLive(state.chromaEnabled, state.pickedColorArgb, state.threshold, state.shadow)
        },
        onDone = { commitAndClose() },
        onCancel = { cancelAndRestore() }
    )
}

/**
 * Preview overlay host for the interactive Chroma Key color picker loupe.
 * Connects pointer sampling on the Preview surface directly to [PreviewRenderer.requestPreviewColorSample]
 * and pushes live updates to either Main Clip or PIP Overlay.
 */
@Composable
fun PreviewChromaColorPickerHost(
    hasClips: Boolean,
    state: ChromaKeySessionState,
    targetCanvasAspect: Float,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!hasClips || !state.isVisible || !state.isColorPickerActive) return

    PreviewChromaColorPickerOverlay(
        pickedColorArgb = state.pickedColorArgb,
        normX = state.pickerNormX,
        normY = state.pickerNormY,
        targetCanvasAspect = targetCanvasAspect,
        onPositionChange = { nx, ny ->
            state.pickerNormX = nx
            state.pickerNormY = ny
            val includeOverlays = state.targetType == ChromaKeyTargetType.PIP_OVERLAY
            previewRenderer.requestPreviewColorSample(
                normX = nx,
                normY = ny,
                includeOverlays = includeOverlays
            ) { sampledArgb ->
                if (!state.isVisible) return@requestPreviewColorSample
                state.applySampledColor(sampledArgb)
                when (state.targetType) {
                    ChromaKeyTargetType.MAIN_CLIP -> {
                        val idx = state.clipIndex
                        if (idx != null) {
                            resolvedViewModel?.setClipChromaKeyLive(
                                clipIndex = idx,
                                chromaKey = ClipChromaKey(
                                    enabled = state.chromaEnabled,
                                    colorArgb = state.pickedColorArgb,
                                    threshold = state.threshold,
                                    shadow = state.shadow
                                )
                            )
                        }
                    }
                    ChromaKeyTargetType.PIP_OVERLAY -> {
                        val oid = state.overlayId
                        if (oid != null) {
                            resolvedViewModel?.liveUpdatePipCutout(
                                itemId = oid,
                                chromaEnabled = state.chromaEnabled,
                                chromaColorArgb = state.pickedColorArgb,
                                chromaThreshold = state.threshold,
                                chromaBlend = state.shadow
                            )
                        }
                    }
                }
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        },
        modifier = modifier
    )
}

/**
 * Unified Chroma Key bottom sheet shared identically by both PIP Layer (Cutout -> Chroma Key)
 * and Main Clip Layer (Background -> Chroma Key).
 *
 * Layout:
 * - Row 1: "Pick color" + circular sampled-color eyedropper button (toggles on-preview reticle)
 * - Row 2: "Strength" + sleek pink-red slider + 0..100 readout
 * - Row 3: "Shadow" + sleek pink-red slider + 0..100 readout
 * - Row 4: Left Reset icon, Center "Chroma (?)", Right Checkmark commit icon
 *
 * Uses [allowBackgroundInteraction] = true and compact height so the video preview above
 * stays completely visible and interactive while dragging the on-preview color picker ring.
 */
@Composable
fun ChromaKeySheet(
    chromaEnabled: Boolean,
    pickedColorArgb: Int,
    threshold: Float,
    shadow: Float,
    isColorPickerActive: Boolean,
    onToggleColorPicker: () -> Unit,
    onStrengthChange: (threshold: Float, enabled: Boolean) -> Unit,
    onShadowChange: (shadow: Float, enabled: Boolean) -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val strengthPercent = ChromaKeyMath.thresholdToStrengthPercent(threshold)
    val shadowPercent = ChromaKeyMath.blendToShadowPercent(shadow)
    var showHelpDialog by remember { mutableStateOf(false) }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = onCancel,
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
                )
        ) {
            // Row 1: Pick color + circular color-filled eyedropper button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Pick color",
                    color = colors.textPrimary.copy(alpha = 0.9f),
                    fontSize = EditorBottomSheetTokens.LabelFontSize,
                    fontWeight = FontWeight.Normal,
                    modifier = Modifier.width(86.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(pickedColorArgb))
                        .border(
                            width = if (isColorPickerActive) 2.dp else 1.5.dp,
                            color = if (isColorPickerActive) colors.accent else colors.textPrimary,
                            shape = CircleShape
                        )
                        .clickable { onToggleColorPicker() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Colorize,
                        contentDescription = "Pick color",
                        tint = Color.White,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Row 2: Strength slider (0..100) using unified themed FlowCutSlider
            EditorSheetSliderRow(
                label = "Strength",
                value = strengthPercent.toFloat(),
                onValueChange = { raw ->
                    val pct = raw.roundToInt().coerceIn(0, 100)
                    val nextThreshold = ChromaKeyMath.strengthPercentToThreshold(pct)
                    val nextEnabled = pct > 0
                    onStrengthChange(nextThreshold, nextEnabled)
                },
                valueRange = 0f..100f,
                valueText = strengthPercent.toString(),
                valueWidth = 34.dp,
                showValueBubble = false
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Row 3: Shadow slider (0..100) using unified themed FlowCutSlider
            EditorSheetSliderRow(
                label = "Shadow",
                value = shadowPercent.toFloat(),
                onValueChange = { raw ->
                    val pct = raw.roundToInt().coerceIn(0, 100)
                    val nextShadow = ChromaKeyMath.shadowPercentToBlend(pct)
                    val nextEnabled = chromaEnabled || strengthPercent > 0
                    onShadowChange(nextShadow, nextEnabled)
                },
                valueRange = 0f..100f,
                valueText = shadowPercent.toString(),
                valueWidth = 34.dp,
                showValueBubble = false
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Row 4: Unified Chroma-reference bottom action bar (Reset | Chroma ? | Checkmark)
            EditorSheetBottomBar(
                title = "Chroma",
                onLeadingClick = onReset,
                leadingIcon = Icons.Default.Refresh,
                leadingContentDescription = "Reset Chroma Key",
                onConfirm = onDone,
                confirmContentDescription = "Apply Chroma Key",
                onHelpClick = { showHelpDialog = true }
            )
        }
    }

    if (showHelpDialog) {
        AlertDialog(
            onDismissRequest = { showHelpDialog = false },
            containerColor = colors.surface1,
            titleContentColor = colors.textPrimary,
            textContentColor = colors.textSecondary,
            title = {
                Text(
                    text = "Chroma Key",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = "Drag the color picker ring over the color you want to remove in the preview, then adjust Strength and Shadow to refine the cutout edges.",
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            },
            confirmButton = {
                TextButton(onClick = { showHelpDialog = false }) {
                    Text("Got it", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

/**
 * Interactive on-preview circular Chroma Key color picker reticle (loupe) aligned 1:1 with the
 * rendered aspect-locked OpenGL preview canvas via [PreviewAspectFitMath.computeCanvasBoxSize].
 *
 * Visual design: thick outer ring filled with the currently picked color, crisp thin white
 * inner and outer borders, transparent interior, and a small white rounded square sampling reticle
 * dead center.
 */
@Composable
fun PreviewChromaColorPickerOverlay(
    pickedColorArgb: Int,
    normX: Float,
    normY: Float,
    targetCanvasAspect: Float,
    onPositionChange: (normX: Float, normY: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnPositionChange by rememberUpdatedState(onPositionChange)
    val latestNormX by rememberUpdatedState(normX)
    val latestNormY by rememberUpdatedState(normY)

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val canvasBox = PreviewAspectFitMath.computeCanvasBoxSize(
            containerWidth = maxWidth.value,
            containerHeight = maxHeight.value,
            targetAspect = targetCanvasAspect
        )

        BoxWithConstraints(
            modifier = Modifier.size(canvasBox.width.dp, canvasBox.height.dp)
        ) {
            val widthPx = constraints.maxWidth.coerceAtLeast(1).toFloat()
            val heightPx = constraints.maxHeight.coerceAtLeast(1).toFloat()

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(widthPx, heightPx) {
                        detectTapGestures { pos ->
                            val nx = ChromaKeyMath.clampSampleNormCoord(pos.x / widthPx)
                            val ny = ChromaKeyMath.clampSampleNormCoord(pos.y / heightPx)
                            latestOnPositionChange(nx, ny)
                        }
                    }
                    .pointerInput(widthPx, heightPx) {
                        var dragX = 0f
                        var dragY = 0f
                        detectDragGestures(
                            onDragStart = { startOffset ->
                                val curCx = latestNormX * widthPx
                                val curCy = latestNormY * heightPx
                                val distSq = (startOffset.x - curCx) * (startOffset.x - curCx) +
                                    (startOffset.y - curCy) * (startOffset.y - curCy)
                                val grabRadiusPx = 44.dp.toPx()
                                if (distSq <= grabRadiusPx * grabRadiusPx) {
                                    dragX = curCx
                                    dragY = curCy
                                } else {
                                    dragX = startOffset.x
                                    dragY = startOffset.y
                                    val nx = ChromaKeyMath.clampSampleNormCoord(dragX / widthPx)
                                    val ny = ChromaKeyMath.clampSampleNormCoord(dragY / heightPx)
                                    latestOnPositionChange(nx, ny)
                                }
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragX = (dragX + dragAmount.x).coerceIn(0f, widthPx)
                                dragY = (dragY + dragAmount.y).coerceIn(0f, heightPx)
                                val nx = ChromaKeyMath.clampSampleNormCoord(dragX / widthPx)
                                val ny = ChromaKeyMath.clampSampleNormCoord(dragY / heightPx)
                                latestOnPositionChange(nx, ny)
                            }
                        )
                    }
            ) {
                val cx = ChromaKeyMath.clampSampleNormCoord(normX) * size.width
                val cy = ChromaKeyMath.clampSampleNormCoord(normY) * size.height
                val center = Offset(cx, cy)

                val outerRadius = 31.dp.toPx()
                val ringThickness = 8.dp.toPx()
                val ringCenterRadius = outerRadius - ringThickness / 2f
                val innerRadius = outerRadius - ringThickness
                val borderStroke = 1.4.dp.toPx()

                // Subtle outer shadow so white border stays legible on pure white video frames
                drawCircle(
                    color = Color.Black.copy(alpha = 0.35f),
                    radius = outerRadius + 1.5.dp.toPx(),
                    center = center,
                    style = Stroke(width = 2.dp.toPx())
                )

                // Thick colored ring filled with the currently picked color
                drawCircle(
                    color = Color(pickedColorArgb),
                    radius = ringCenterRadius,
                    center = center,
                    style = Stroke(width = ringThickness)
                )

                // Crisp thin white outer border
                drawCircle(
                    color = Color.White,
                    radius = outerRadius,
                    center = center,
                    style = Stroke(width = borderStroke)
                )

                // Crisp thin white inner border
                drawCircle(
                    color = Color.White,
                    radius = innerRadius,
                    center = center,
                    style = Stroke(width = borderStroke)
                )

                // Small crisp white rounded square reticle dead-center showing exact sample pixel
                val sqSize = 8.dp.toPx()
                val sqCorner = 1.5.dp.toPx()
                val sqTopLeft = Offset(cx - sqSize / 2f, cy - sqSize / 2f)
                drawRoundRect(
                    color = Color.Black.copy(alpha = 0.45f),
                    topLeft = sqTopLeft,
                    size = Size(sqSize, sqSize),
                    cornerRadius = CornerRadius(sqCorner, sqCorner),
                    style = Stroke(width = 2.4.dp.toPx())
                )
                drawRoundRect(
                    color = Color.White,
                    topLeft = sqTopLeft,
                    size = Size(sqSize, sqSize),
                    cornerRadius = CornerRadius(sqCorner, sqCorner),
                    style = Stroke(width = 1.3.dp.toPx())
                )
            }
        }
    }
}
