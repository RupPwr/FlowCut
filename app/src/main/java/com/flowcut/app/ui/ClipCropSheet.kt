package com.flowcut.app.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.model.ProgramTimeline
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure, deterministic math for the Main Clip Crop & Rotation Ruler tool.
 * Kept strictly independent of Android/Compose runtime so it is directly unit-testable.
 */
object ClipCropMath {
    const val MIN_ANGLE_DEG: Float = -180f
    const val MAX_ANGLE_DEG: Float = 180f
    const val CARDINAL_SNAP_THRESHOLD_DEG: Float = 0.55f
    const val FLING_VELOCITY_THRESHOLD_PX_PER_SEC: Float = 240f

    private val CARDINAL_ANGLES = floatArrayOf(-180f, -90f, 0f, 90f, 180f)
    internal val MAJOR_DEGREE_LABELS: Map<Int, String> = (-180..180 step 15).associateWith { deg ->
        if (deg == 0) "0°" else "${deg}°"
    }

    /**
     * Normalizes any continuous float angle into [-180f, 180f] without changing visual orientation.
     * Example: 270f -> -90f, 360f -> 0f, -270f -> 90f, 180f -> 180f, -180f -> -180f.
     */
    fun normalizeAngleDeg(rawDeg: Float): Float {
        if (!rawDeg.isFinite()) return 0f
        var angle = rawDeg % 360f
        if (angle > 180f) {
            angle -= 360f
        } else if (angle < -180f) {
            angle += 360f
        }
        return if (abs(angle) < 0.0001f) 0f else angle
    }

    /**
     * Converts a horizontal ruler drag delta (in pixels) into the next unclamped-snapped raw angle.
     * Dragging left (negative dx) slides the ruler left beneath the fixed center needle, advancing
     * to higher positive degrees (+°, clockwise). Dragging right moves toward negative degrees (-°).
     */
    fun applyDragDelta(
        rawAngleDeg: Float,
        dragDeltaPx: Float,
        pxPerDegree: Float
    ): Float {
        if (!rawAngleDeg.isFinite() || !dragDeltaPx.isFinite()) return 0f
        val safePxPerDeg = pxPerDegree.coerceAtLeast(1f)
        val deltaDeg = -dragDeltaPx / safePxPerDeg
        val next = (rawAngleDeg + deltaDeg).coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
        return if (abs(next) < 0.0001f) 0f else next
    }

    /**
     * Evaluates a smooth continuous drag angle with gentle magnetic cardinal snapping (0°, ±90°, ±180°)
     * without stair-step quantization, for silky 60/120fps ruler & OpenGL preview tracking.
     * Returns (effectiveAngleDeg, didSnapCardinal).
     */
    fun applySmoothCardinalSnap(
        rawAngleDeg: Float,
        enableCardinalSnap: Boolean = true
    ): Pair<Float, Boolean> {
        val clamped = if (rawAngleDeg.isFinite()) {
            rawAngleDeg.coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
        } else {
            0f
        }
        if (enableCardinalSnap) {
            for (cardinal in CARDINAL_ANGLES) {
                if (abs(clamped - cardinal) <= CARDINAL_SNAP_THRESHOLD_DEG) {
                    val cleanCardinal = if (abs(cardinal) < 0.0001f) 0f else cardinal
                    return cleanCardinal to true
                }
            }
        }
        val clean = if (abs(clamped) < 0.0001f) 0f else clamped
        return clean to false
    }

    /**
     * Clamps to [-180f, 180f], applies gentle magnetic cardinal snapping (0°, ±90°, ±180°)
     * when enabled, and rounds non-snapped values to 0.1° precision.
     * Returns (effectiveAngleDeg, didSnapCardinal).
     */
    fun snapAndRoundAngle(
        rawAngleDeg: Float,
        enableCardinalSnap: Boolean = true
    ): Pair<Float, Boolean> {
        val clamped = if (rawAngleDeg.isFinite()) {
            rawAngleDeg.coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
        } else {
            0f
        }
        if (enableCardinalSnap) {
            for (cardinal in CARDINAL_ANGLES) {
                if (abs(clamped - cardinal) <= CARDINAL_SNAP_THRESHOLD_DEG) {
                    val cleanCardinal = if (abs(cardinal) < 0.0001f) 0f else cardinal
                    return cleanCardinal to true
                }
            }
        }
        val rounded = (clamped * 10f).roundToInt() / 10f
        val clean = if (abs(rounded) < 0.05f) 0f else rounded
        return clean to false
    }

    /**
     * Precision button nudge (e.g. -1° or +1°), clamped to [-180f, 180f] and rounded to 0.1°.
     */
    fun nudgeAngle(currentAngleDeg: Float, deltaDeg: Float): Float {
        val base = if (currentAngleDeg.isFinite()) currentAngleDeg else 0f
        val step = if (deltaDeg.isFinite()) deltaDeg else 0f
        val next = (base + step).coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
        val rounded = (next * 10f).roundToInt() / 10f
        return if (abs(rounded) < 0.05f) 0f else rounded
    }

    /**
     * Formats rotation angle cleanly for tabular monospace readout (e.g. "0.0°", "+12.5°", "-8.0°").
     */
    fun formatAngle(angleDeg: Float): String {
        val safe = if (angleDeg.isFinite()) angleDeg.coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG) else 0f
        val rounded = (safe * 10f).roundToInt() / 10f
        return when {
            abs(rounded) < 0.05f -> "0.0°"
            rounded > 0f -> String.format(Locale.US, "+%.1f°", rounded)
            else -> String.format(Locale.US, "%.1f°", rounded)
        }
    }

    /**
     * Computes centered (cropW, cropH) normalized UV fractions in (0, 1] for cropping a clip of
     * [displayWidth] x [displayHeight] into [mode] without altering source video dimensions.
     */
    fun computeCenteredCropFraction(
        displayWidth: Int,
        displayHeight: Int,
        mode: AspectRatioMode
    ): Pair<Float, Float> {
        val out = FloatArray(2)
        PreviewRenderer.computeCenteredCropUvFraction(displayWidth, displayHeight, mode, out)
        return out[0] to out[1]
    }

    /**
     * Human-readable format subtitle for each supported AspectRatioMode.
     */
    fun subtitleForAspectRatio(mode: AspectRatioMode): String = when (mode) {
        AspectRatioMode.ORIGINAL -> "Source"
        AspectRatioMode.RATIO_9_16 -> "Reels/Shorts"
        AspectRatioMode.RATIO_16_9 -> "YouTube"
        AspectRatioMode.RATIO_1_1 -> "Square"
        AspectRatioMode.RATIO_4_5 -> "Portrait"
        AspectRatioMode.RATIO_4_3 -> "Classic"
        AspectRatioMode.RATIO_3_4 -> "Photo"
        AspectRatioMode.RATIO_5_4 -> "Monitor"
        AspectRatioMode.RATIO_3_2 -> "Standard"
        AspectRatioMode.RATIO_2_3 -> "Vertical"
        AspectRatioMode.RATIO_2_1 -> "Cinema"
        AspectRatioMode.RATIO_1_2 -> "Tall"
        AspectRatioMode.RATIO_21_9 -> "Ultrawide"
    }

    /**
     * Proportional aspect ratio used to render each preset card's frame icon.
     */
    fun frameAspectForIcon(mode: AspectRatioMode): Float = when (mode) {
        AspectRatioMode.ORIGINAL -> 9f / 16f
        else -> when {
            mode.aspect > 0f -> mode.aspect
            mode.ratioWidth > 0 && mode.ratioHeight > 0 -> mode.ratioWidth.toFloat() / mode.ratioHeight.toFloat()
            else -> 9f / 16f
        }
    }

    /**
     * True if either the crop aspect ratio or rotation differs from its default uncropped/unrotated state.
     */
    fun isModified(selectedMode: AspectRatioMode, rotationDeg: Float): Boolean {
        return selectedMode != AspectRatioMode.ORIGINAL || abs(rotationDeg) >= 0.05f
    }

    const val MIN_CUSTOM_CROP_SPAN: Float = 0.15f

    data class CustomCropRect(
        val left: Float = 0.0f,
        val top: Float = 0.0f,
        val right: Float = 1.0f,
        val bottom: Float = 1.0f
    ) {
        val width: Float get() = (right - left).coerceIn(0f, 1f)
        val height: Float get() = (bottom - top).coerceIn(0f, 1f)
        val isFull: Boolean
            get() = left <= 0.0005f && top <= 0.0005f && right >= 0.9995f && bottom >= 0.9995f

        companion object {
            val FULL = CustomCropRect(0f, 0f, 1f, 1f)
        }
    }

    enum class CustomCropHandle {
        NONE,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT,
        LEFT,
        TOP,
        RIGHT,
        BOTTOM,
        MOVE
    }

    fun clampCustomCropRect(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        minSpan: Float = MIN_CUSTOM_CROP_SPAN
    ): CustomCropRect {
        val safeMin = minSpan.coerceIn(0.05f, 0.9f)
        val rawL = if (left.isFinite()) left.coerceIn(0f, 1f - safeMin) else 0f
        val rawT = if (top.isFinite()) top.coerceIn(0f, 1f - safeMin) else 0f
        val rawR = if (right.isFinite()) right.coerceIn(rawL + safeMin, 1f) else 1f
        val rawB = if (bottom.isFinite()) bottom.coerceIn(rawT + safeMin, 1f) else 1f
        return CustomCropRect(rawL, rawT, rawR, rawB)
    }

    fun initialCustomCropRectForMode(
        displayWidth: Int,
        displayHeight: Int,
        mode: AspectRatioMode
    ): CustomCropRect {
        if (mode == AspectRatioMode.ORIGINAL) return CustomCropRect.FULL
        val (cw, ch) = computeCenteredCropFraction(displayWidth, displayHeight, mode)
        val left = ((1f - cw) * 0.5f).coerceIn(0f, 0.85f)
        val top = ((1f - ch) * 0.5f).coerceIn(0f, 0.85f)
        return clampCustomCropRect(left, top, left + cw, top + ch)
    }

    fun hitTestCustomCropHandle(
        normX: Float,
        normY: Float,
        rect: CustomCropRect,
        cornerHitRadius: Float = 0.14f,
        edgeHitRadius: Float = 0.09f
    ): CustomCropHandle {
        if (!normX.isFinite() || !normY.isFinite()) return CustomCropHandle.NONE
        val corners = arrayOf(
            CustomCropHandle.TOP_LEFT to (rect.left to rect.top),
            CustomCropHandle.TOP_RIGHT to (rect.right to rect.top),
            CustomCropHandle.BOTTOM_LEFT to (rect.left to rect.bottom),
            CustomCropHandle.BOTTOM_RIGHT to (rect.right to rect.bottom)
        )
        var bestCorner = CustomCropHandle.NONE
        var bestCornerDist = Float.MAX_VALUE
        for ((handle, pos) in corners) {
            val dx = normX - pos.first
            val dy = normY - pos.second
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist <= cornerHitRadius && dist < bestCornerDist) {
                bestCornerDist = dist
                bestCorner = handle
            }
        }
        if (bestCorner != CustomCropHandle.NONE) return bestCorner

        val withinY = normY >= rect.top - edgeHitRadius && normY <= rect.bottom + edgeHitRadius
        val withinX = normX >= rect.left - edgeHitRadius && normX <= rect.right + edgeHitRadius
        val dLeft = abs(normX - rect.left)
        val dRight = abs(normX - rect.right)
        val dTop = abs(normY - rect.top)
        val dBottom = abs(normY - rect.bottom)

        var bestEdge = CustomCropHandle.NONE
        var bestEdgeDist = edgeHitRadius
        if (withinY && dLeft <= bestEdgeDist) {
            bestEdgeDist = dLeft
            bestEdge = CustomCropHandle.LEFT
        }
        if (withinY && dRight <= bestEdgeDist) {
            bestEdgeDist = dRight
            bestEdge = CustomCropHandle.RIGHT
        }
        if (withinX && dTop <= bestEdgeDist) {
            bestEdgeDist = dTop
            bestEdge = CustomCropHandle.TOP
        }
        if (withinX && dBottom <= bestEdgeDist) {
            bestEdgeDist = dBottom
            bestEdge = CustomCropHandle.BOTTOM
        }
        if (bestEdge != CustomCropHandle.NONE) return bestEdge

        if (normX in rect.left..rect.right && normY in rect.top..rect.bottom) {
            return CustomCropHandle.MOVE
        }
        return CustomCropHandle.NONE
    }

    fun dragCustomCropHandle(
        rect: CustomCropRect,
        handle: CustomCropHandle,
        deltaNormX: Float,
        deltaNormY: Float,
        minSpan: Float = MIN_CUSTOM_CROP_SPAN
    ): CustomCropRect {
        if (!deltaNormX.isFinite() || !deltaNormY.isFinite()) return rect
        val safeMin = minSpan.coerceIn(0.05f, 0.9f)
        var l = rect.left
        var t = rect.top
        var r = rect.right
        var b = rect.bottom
        when (handle) {
            CustomCropHandle.NONE -> return rect
            CustomCropHandle.TOP_LEFT -> {
                l = (l + deltaNormX).coerceIn(0f, r - safeMin)
                t = (t + deltaNormY).coerceIn(0f, b - safeMin)
            }
            CustomCropHandle.TOP_RIGHT -> {
                r = (r + deltaNormX).coerceIn(l + safeMin, 1f)
                t = (t + deltaNormY).coerceIn(0f, b - safeMin)
            }
            CustomCropHandle.BOTTOM_LEFT -> {
                l = (l + deltaNormX).coerceIn(0f, r - safeMin)
                b = (b + deltaNormY).coerceIn(t + safeMin, 1f)
            }
            CustomCropHandle.BOTTOM_RIGHT -> {
                r = (r + deltaNormX).coerceIn(l + safeMin, 1f)
                b = (b + deltaNormY).coerceIn(t + safeMin, 1f)
            }
            CustomCropHandle.LEFT -> {
                l = (l + deltaNormX).coerceIn(0f, r - safeMin)
            }
            CustomCropHandle.RIGHT -> {
                r = (r + deltaNormX).coerceIn(l + safeMin, 1f)
            }
            CustomCropHandle.TOP -> {
                t = (t + deltaNormY).coerceIn(0f, b - safeMin)
            }
            CustomCropHandle.BOTTOM -> {
                b = (b + deltaNormY).coerceIn(t + safeMin, 1f)
            }
            CustomCropHandle.MOVE -> {
                val w = (r - l).coerceIn(safeMin, 1f)
                val h = (b - t).coerceIn(safeMin, 1f)
                val newL = (l + deltaNormX).coerceIn(0f, 1f - w)
                val newT = (t + deltaNormY).coerceIn(0f, 1f - h)
                l = newL
                t = newT
                r = newL + w
                b = newT + h
            }
        }
        return clampCustomCropRect(l, t, r, b, safeMin)
    }

    fun formatCustomCropReadout(rect: CustomCropRect): String {
        val wPct = (rect.width * 100f).roundToInt().coerceIn(1, 100)
        val hPct = (rect.height * 100f).roundToInt().coerceIn(1, 100)
        return "${wPct}% × ${hPct}%"
    }

    fun isCustomCropModified(rect: CustomCropRect): Boolean = !rect.isFull

    fun isModified(
        selectedMode: AspectRatioMode,
        rotationDeg: Float,
        customCropEnabled: Boolean,
        customRect: CustomCropRect
    ): Boolean {
        return (customCropEnabled && !customRect.isFull) ||
            (!customCropEnabled && selectedMode != AspectRatioMode.ORIGINAL) ||
            abs(rotationDeg) >= 0.05f
    }
}

/**
 * Dedicated Main Clip Crop & Rotation BottomSheet.
 *
 * - Opens for a specific selected clip and adjusts ONLY that clip's crop area & rotation
 *   without altering the original video's source dimensions or project canvas aspect ratio.
 * - Provides all 13 supported [AspectRatioMode] crop formats with proportional frame icons.
 * - Includes an immediate-response, silky-smooth horizontal [RotationRuler] (-180°..+180°).
 * - Supports Cancel (full live rollback) and Done (atomic commit).
 */
@Composable
fun ClipCropSheet(
    clipIndex: Int,
    initialCropRatio: AspectRatioMode,
    initialTransform: ClipTransform,
    clipDisplayWidth: Int = 1080,
    clipDisplayHeight: Int = 1920,
    onLiveChange: (AspectRatioMode, Float, Boolean, ClipCropMath.CustomCropRect) -> Unit,
    onDone: (AspectRatioMode, Float, Boolean, ClipCropMath.CustomCropRect) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val haptic = LocalHapticFeedback.current
    val otherRatios = remember { AspectRatioMode.entries.filter { it != AspectRatioMode.ORIGINAL } }

    val initialAngle = remember(clipIndex, initialTransform.rotationDeg) {
        ClipCropMath.normalizeAngleDeg(initialTransform.rotationDeg)
    }
    val initialCustomEnabled = remember(clipIndex, initialTransform.customCropEnabled) {
        initialTransform.customCropEnabled
    }
    val initialCustomRect = remember(
        clipIndex,
        initialTransform.customCropEnabled,
        initialTransform.cropLeft,
        initialTransform.cropTop,
        initialTransform.cropRight,
        initialTransform.cropBottom
    ) {
        if (initialTransform.customCropEnabled) {
            ClipCropMath.clampCustomCropRect(
                initialTransform.cropLeft,
                initialTransform.cropTop,
                initialTransform.cropRight,
                initialTransform.cropBottom
            )
        } else {
            ClipCropMath.CustomCropRect.FULL
        }
    }

    var selectedRatio by remember(clipIndex, initialCropRatio) { mutableStateOf(initialCropRatio) }
    var isCustomCrop by remember(clipIndex, initialCustomEnabled) { mutableStateOf(initialCustomEnabled) }
    var customCropRect by remember(clipIndex, initialCustomRect) { mutableStateOf(initialCustomRect) }
    var showRotateInCustom by remember(clipIndex) { mutableStateOf(false) }
    val rotationAngleState = remember(clipIndex, initialAngle) { mutableFloatStateOf(initialAngle) }
    var isCommitted by remember(clipIndex) { mutableStateOf(false) }

    val latestOnCancel by rememberUpdatedState(onCancel)
    val latestOnLiveChange by rememberUpdatedState(onLiveChange)
    val latestSelectedRatio by rememberUpdatedState(selectedRatio)
    val latestIsCustomCrop by rememberUpdatedState(isCustomCrop)
    val latestCustomCropRect by rememberUpdatedState(customCropRect)

    val handleCancel = {
        if (!isCommitted) {
            isCommitted = true
            latestOnCancel()
        }
    }

    val handleDone = {
        if (!isCommitted) {
            isCommitted = true
            val (finalAngle, _) = ClipCropMath.snapAndRoundAngle(
                rawAngleDeg = rotationAngleState.floatValue,
                enableCardinalSnap = true
            )
            onDone(selectedRatio, finalAngle, isCustomCrop, customCropRect)
        }
    }

    BackHandler { handleCancel() }

    DisposableEffect(clipIndex) {
        onDispose {
            if (!isCommitted) {
                latestOnCancel()
            }
        }
    }

    val ratioListState = rememberLazyListState()
    LaunchedEffect(clipIndex) {
        if (!isCustomCrop && selectedRatio != AspectRatioMode.ORIGINAL) {
            val idx = otherRatios.indexOf(selectedRatio)
            if (idx >= 0) {
                // +2 accounts for Original (0) and Custom (1)
                ratioListState.scrollToItem((idx + 1).coerceAtLeast(0))
            }
        }
    }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = handleCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 8.dp)
        ) {
            // Header: [✕]   CROP   [✓]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleCancel,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = "CROP",
                    color = colors.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )

                IconButton(
                    onClick = handleDone,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = colors.accent,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(colors.border)
            )

            // Section 1: Per-Clip Crop Options (Original + Dedicated Custom Box + All Preset Ratios)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Crop Format",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (isCustomCrop) {
                            "Custom  ·  ${ClipCropMath.formatCustomCropReadout(customCropRect)}"
                        } else {
                            "${selectedRatio.label}  ·  ${ClipCropMath.subtitleForAspectRatio(selectedRatio)}"
                        },
                        color = if (isCustomCrop) colors.accent else colors.textMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                LazyRow(
                    state = ratioListState,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 1. Original
                    item(key = AspectRatioMode.ORIGINAL.name) {
                        val isSelected = !isCustomCrop && selectedRatio == AspectRatioMode.ORIGINAL
                        CropAspectRatioCard(
                            mode = AspectRatioMode.ORIGINAL,
                            isSelected = isSelected,
                            onClick = {
                                if (isCustomCrop || selectedRatio != AspectRatioMode.ORIGINAL) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    isCustomCrop = false
                                    showRotateInCustom = false
                                    selectedRatio = AspectRatioMode.ORIGINAL
                                    latestOnLiveChange(
                                        AspectRatioMode.ORIGINAL,
                                        rotationAngleState.floatValue,
                                        false,
                                        ClipCropMath.CustomCropRect.FULL
                                    )
                                }
                            }
                        )
                    }

                    // 2. Dedicated Custom Crop Box option
                    item(key = "CUSTOM_CROP_BOX") {
                        CustomCropOptionCard(
                            isSelected = isCustomCrop,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (!isCustomCrop) {
                                    val seedRect = if (selectedRatio != AspectRatioMode.ORIGINAL) {
                                        ClipCropMath.initialCustomCropRectForMode(
                                            clipDisplayWidth,
                                            clipDisplayHeight,
                                            selectedRatio
                                        )
                                    } else {
                                        customCropRect
                                    }
                                    isCustomCrop = true
                                    showRotateInCustom = false
                                    customCropRect = seedRect
                                    latestOnLiveChange(
                                        AspectRatioMode.ORIGINAL,
                                        rotationAngleState.floatValue,
                                        true,
                                        seedRect
                                    )
                                } else {
                                    showRotateInCustom = false
                                }
                            }
                        )
                    }

                    // 3. All remaining aspect ratio presets
                    items(otherRatios, key = { it.name }) { mode ->
                        val isSelected = !isCustomCrop && selectedRatio == mode
                        CropAspectRatioCard(
                            mode = mode,
                            isSelected = isSelected,
                            onClick = {
                                if (isCustomCrop || selectedRatio != mode) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    isCustomCrop = false
                                    showRotateInCustom = false
                                    selectedRatio = mode
                                    latestOnLiveChange(
                                        mode,
                                        rotationAngleState.floatValue,
                                        false,
                                        ClipCropMath.CustomCropRect.FULL
                                    )
                                }
                            }
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(colors.border)
            )

            // Section 2: Interactive Custom Crop Box (when Custom is active) OR Precision Rotation Ruler
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(top = 8.dp),
                verticalArrangement = Arrangement.Center
            ) {
                if (isCustomCrop) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CustomSubModeTab(
                                label = "Custom Box",
                                isSelected = !showRotateInCustom,
                                onClick = { showRotateInCustom = false }
                            )
                            CustomSubModeTab(
                                label = "Rotate",
                                isSelected = showRotateInCustom,
                                onClick = { showRotateInCustom = true }
                            )
                        }

                        if (!showRotateInCustom) {
                            val canReset = ClipCropMath.isCustomCropModified(customCropRect)
                            Box(
                                modifier = Modifier
                                    .height(26.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (canReset) colors.surface2 else Color.Transparent)
                                    .border(
                                        width = 0.75.dp,
                                        color = if (canReset) colors.border else Color.Transparent,
                                        shape = RoundedCornerShape(6.dp)
                                    )
                                    .clickable(enabled = canReset, role = Role.Button) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        customCropRect = ClipCropMath.CustomCropRect.FULL
                                        latestOnLiveChange(
                                            AspectRatioMode.ORIGINAL,
                                            rotationAngleState.floatValue,
                                            true,
                                            ClipCropMath.CustomCropRect.FULL
                                        )
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Reset",
                                    color = if (canReset) colors.textPrimary else colors.textMuted.copy(alpha = 0.5f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else {
                            Text(
                                text = ClipCropMath.formatAngle(rotationAngleState.floatValue),
                                color = if (abs(rotationAngleState.floatValue) >= 0.05f) colors.accent else colors.textPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    if (!showRotateInCustom) {
                        CustomCropBoxPad(
                            cropRect = customCropRect,
                            clipDisplayWidth = clipDisplayWidth,
                            clipDisplayHeight = clipDisplayHeight,
                            onCropChange = { nextRect ->
                                customCropRect = nextRect
                                latestOnLiveChange(
                                    AspectRatioMode.ORIGINAL,
                                    rotationAngleState.floatValue,
                                    true,
                                    nextRect
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 16.dp, vertical = 2.dp)
                        )
                    } else {
                        RotationRuler(
                            angleState = rotationAngleState,
                            surfaceColor = colors.surface1,
                            onAngleChange = { nextAngle ->
                                latestOnLiveChange(
                                    latestSelectedRatio,
                                    nextAngle,
                                    latestIsCustomCrop,
                                    latestCustomCropRect
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(60.dp)
                                .padding(horizontal = 12.dp)
                        )
                    }
                } else {
                    RotationControlRow(
                        angleState = rotationAngleState,
                        onNudge = { deltaDeg ->
                            val next = ClipCropMath.nudgeAngle(rotationAngleState.floatValue, deltaDeg)
                            rotationAngleState.floatValue = next
                            latestOnLiveChange(latestSelectedRatio, next, false, ClipCropMath.CustomCropRect.FULL)
                        }
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    RotationRuler(
                        angleState = rotationAngleState,
                        surfaceColor = colors.surface1,
                        onAngleChange = { nextAngle ->
                            latestOnLiveChange(latestSelectedRatio, nextAngle, false, ClipCropMath.CustomCropRect.FULL)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                            .padding(horizontal = 12.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomSubModeTab(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .height(26.dp)
            .clip(shape)
            .background(if (isSelected) colors.bgAccent else colors.surface2)
            .border(
                width = if (isSelected) 1.dp else 0.75.dp,
                color = if (isSelected) colors.accent else colors.border,
                shape = shape
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (isSelected) colors.accent else colors.textSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun CustomCropOptionCard(
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val cardShape = FlowCutShapes.Control
    val iconColor = if (isSelected) colors.accent else colors.textPrimary.copy(alpha = 0.80f)

    Column(
        modifier = Modifier
            .width(74.dp)
            .height(80.dp)
            .clip(cardShape)
            .background(if (isSelected) colors.bgAccent else colors.surface2)
            .border(
                width = if (isSelected) 1.75.dp else 1.dp,
                color = if (isSelected) colors.accent else colors.border,
                shape = cardShape
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Box(
            modifier = Modifier.size(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(20.dp)) {
                val stroke = 2.dp.toPx()
                val arm = 6.dp.toPx()
                val pad = 1.5.dp.toPx()
                val l = pad
                val t = pad
                val r = size.width - pad
                val b = size.height - pad

                // Subtle dashed inner fill when selected
                if (isSelected) {
                    drawRect(
                        color = iconColor.copy(alpha = 0.22f),
                        topLeft = Offset(l, t),
                        size = androidx.compose.ui.geometry.Size(r - l, b - t)
                    )
                }

                // 4 corner crop brackets
                drawLine(iconColor, Offset(l, t), Offset(l + arm, t), stroke, cap = StrokeCap.Round)
                drawLine(iconColor, Offset(l, t), Offset(l, t + arm), stroke, cap = StrokeCap.Round)

                drawLine(iconColor, Offset(r - arm, t), Offset(r, t), stroke, cap = StrokeCap.Round)
                drawLine(iconColor, Offset(r, t), Offset(r, t + arm), stroke, cap = StrokeCap.Round)

                drawLine(iconColor, Offset(l, b - arm), Offset(l, b), stroke, cap = StrokeCap.Round)
                drawLine(iconColor, Offset(l, b), Offset(l + arm, b), stroke, cap = StrokeCap.Round)

                drawLine(iconColor, Offset(r - arm, b), Offset(r, b), stroke, cap = StrokeCap.Round)
                drawLine(iconColor, Offset(r, b - arm), Offset(r, b), stroke, cap = StrokeCap.Round)
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "Custom",
                color = if (isSelected) colors.accent else colors.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(1.dp))
            Text(
                text = "Free Box",
                color = if (isSelected) colors.textPrimary.copy(alpha = 0.85f) else colors.textMuted,
                fontSize = 9.sp,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CustomCropBoxPad(
    cropRect: ClipCropMath.CustomCropRect,
    clipDisplayWidth: Int,
    clipDisplayHeight: Int,
    onCropChange: (ClipCropMath.CustomCropRect) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val latestCropRect by rememberUpdatedState(cropRect)
    val latestOnCropChange by rememberUpdatedState(onCropChange)
    val srcAspect = remember(clipDisplayWidth, clipDisplayHeight) {
        val w = if (clipDisplayWidth > 0) clipDisplayWidth.toFloat() else 1080f
        val h = if (clipDisplayHeight > 0) clipDisplayHeight.toFloat() else 1920f
        (w / h).coerceIn(0.45f, 2.35f)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surface2)
            .border(0.75.dp, colors.border, RoundedCornerShape(8.dp))
            .pointerInput(srcAspect) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    val padPx = 10.dp.toPx()
                    val availW = (w - padPx * 2f).coerceAtLeast(24f)
                    val availH = (h - padPx * 2f).coerceAtLeast(24f)
                    val boxW: Float
                    val boxH: Float
                    if (availW / availH > srcAspect) {
                        boxH = availH
                        boxW = (availH * srcAspect).coerceAtMost(availW)
                    } else {
                        boxW = availW
                        boxH = (availW / srcAspect).coerceAtMost(availH)
                    }
                    val boxLeft = (w - boxW) * 0.5f
                    val boxTop = (h - boxH) * 0.5f

                    val startNormX = ((down.position.x - boxLeft) / boxW).coerceIn(-0.15f, 1.15f)
                    val startNormY = ((down.position.y - boxTop) / boxH).coerceIn(-0.15f, 1.15f)
                    var workingRect = latestCropRect
                    val handle = ClipCropMath.hitTestCustomCropHandle(startNormX, startNormY, workingRect)
                    if (handle == ClipCropMath.CustomCropHandle.NONE) return@awaitEachGesture

                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val dxPx = change.position.x - change.previousPosition.x
                        val dyPx = change.position.y - change.previousPosition.y
                        if (abs(dxPx) > 0.05f || abs(dyPx) > 0.05f) {
                            change.consume()
                            val next = ClipCropMath.dragCustomCropHandle(
                                rect = workingRect,
                                handle = handle,
                                deltaNormX = dxPx / boxW,
                                deltaNormY = dyPx / boxH
                            )
                            if (next != workingRect) {
                                workingRect = next
                                latestOnCropChange(next)
                            }
                        }
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val padPx = 10.dp.toPx()
            val availW = (w - padPx * 2f).coerceAtLeast(24f)
            val availH = (h - padPx * 2f).coerceAtLeast(24f)
            val boxW: Float
            val boxH: Float
            if (availW / availH > srcAspect) {
                boxH = availH
                boxW = (availH * srcAspect).coerceAtMost(availW)
            } else {
                boxW = availW
                boxH = (availW / srcAspect).coerceAtMost(availH)
            }
            val boxLeft = (w - boxW) * 0.5f
            val boxTop = (h - boxH) * 0.5f

            // Source frame background
            drawRect(
                color = Color(0xFF1A1D24),
                topLeft = Offset(boxLeft, boxTop),
                size = androidx.compose.ui.geometry.Size(boxW, boxH)
            )

            val cl = boxLeft + cropRect.left * boxW
            val ct = boxTop + cropRect.top * boxH
            val cr = boxLeft + cropRect.right * boxW
            val cb = boxTop + cropRect.bottom * boxH
            val cw = (cr - cl).coerceAtLeast(1f)
            val ch = (cb - ct).coerceAtLeast(1f)

            // Dimmed regions outside active crop box
            val veil = Color.Black.copy(alpha = 0.62f)
            if (ct > boxTop) {
                drawRect(veil, Offset(boxLeft, boxTop), androidx.compose.ui.geometry.Size(boxW, ct - boxTop))
            }
            if (cb < boxTop + boxH) {
                drawRect(veil, Offset(boxLeft, cb), androidx.compose.ui.geometry.Size(boxW, (boxTop + boxH) - cb))
            }
            if (cl > boxLeft) {
                drawRect(veil, Offset(boxLeft, ct), androidx.compose.ui.geometry.Size(cl - boxLeft, ch))
            }
            if (cr < boxLeft + boxW) {
                drawRect(veil, Offset(cr, ct), androidx.compose.ui.geometry.Size((boxLeft + boxW) - cr, ch))
            }

            // Active crop window interior tint + rule-of-thirds grid
            drawRect(
                color = colors.accent.copy(alpha = 0.08f),
                topLeft = Offset(cl, ct),
                size = androidx.compose.ui.geometry.Size(cw, ch)
            )
            val gridColor = Color.White.copy(alpha = 0.28f)
            val gridStroke = 0.75.dp.toPx()
            drawLine(gridColor, Offset(cl + cw / 3f, ct), Offset(cl + cw / 3f, cb), gridStroke)
            drawLine(gridColor, Offset(cl + 2f * cw / 3f, ct), Offset(cl + 2f * cw / 3f, cb), gridStroke)
            drawLine(gridColor, Offset(cl, ct + ch / 3f), Offset(cr, ct + ch / 3f), gridStroke)
            drawLine(gridColor, Offset(cl, ct + 2f * ch / 3f), Offset(cr, ct + 2f * ch / 3f), gridStroke)

            // Outer frame hairline + crop border
            drawRect(
                color = colors.border,
                topLeft = Offset(boxLeft, boxTop),
                size = androidx.compose.ui.geometry.Size(boxW, boxH),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx())
            )
            drawRect(
                color = Color.White.copy(alpha = 0.92f),
                topLeft = Offset(cl, ct),
                size = androidx.compose.ui.geometry.Size(cw, ch),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.25.dp.toPx())
            )

            // Crisp corner L-brackets and midpoint edge bars
            val bracketStroke = 2.6.dp.toPx()
            val arm = 10.dp.toPx().coerceAtMost(minOf(cw, ch) * 0.35f)
            val accent = colors.accent

            // Top-left
            drawLine(accent, Offset(cl, ct), Offset(cl + arm, ct), bracketStroke, cap = StrokeCap.Round)
            drawLine(accent, Offset(cl, ct), Offset(cl, ct + arm), bracketStroke, cap = StrokeCap.Round)
            // Top-right
            drawLine(accent, Offset(cr - arm, ct), Offset(cr, ct), bracketStroke, cap = StrokeCap.Round)
            drawLine(accent, Offset(cr, ct), Offset(cr, ct + arm), bracketStroke, cap = StrokeCap.Round)
            // Bottom-left
            drawLine(accent, Offset(cl, cb - arm), Offset(cl, cb), bracketStroke, cap = StrokeCap.Round)
            drawLine(accent, Offset(cl, cb), Offset(cl + arm, cb), bracketStroke, cap = StrokeCap.Round)
            // Bottom-right
            drawLine(accent, Offset(cr - arm, cb), Offset(cr, cb), bracketStroke, cap = StrokeCap.Round)
            drawLine(accent, Offset(cr, cb - arm), Offset(cr, cb), bracketStroke, cap = StrokeCap.Round)

            // Midpoint edge handles
            val edgeHalf = 6.dp.toPx().coerceAtMost(minOf(cw, ch) * 0.2f)
            val midX = (cl + cr) * 0.5f
            val midY = (ct + cb) * 0.5f
            drawLine(accent, Offset(midX - edgeHalf, ct), Offset(midX + edgeHalf, ct), bracketStroke, cap = StrokeCap.Round)
            drawLine(accent, Offset(midX - edgeHalf, cb), Offset(midX + edgeHalf, cb), bracketStroke, cap = StrokeCap.Round)
            drawLine(accent, Offset(cl, midY - edgeHalf), Offset(cl, midY + edgeHalf), bracketStroke, cap = StrokeCap.Round)
            drawLine(accent, Offset(cr, midY - edgeHalf), Offset(cr, midY + edgeHalf), bracketStroke, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun RotationControlRow(
    angleState: MutableFloatState,
    onNudge: (Float) -> Unit
) {
    val colors = FlowCutTheme.colors
    val haptic = LocalHapticFeedback.current
    val currentAngle = angleState.floatValue
    val isNonZero = abs(currentAngle) >= 0.05f

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "Rotation",
            color = colors.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AngleNudgeButton(
                label = "-1°",
                enabled = currentAngle > ClipCropMath.MIN_ANGLE_DEG,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onNudge(-1f)
                }
            )

            Box(
                modifier = Modifier
                    .widthIn(min = 64.dp)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = ClipCropMath.formatAngle(currentAngle),
                    color = if (isNonZero) colors.accent else colors.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center
                )
            }

            AngleNudgeButton(
                label = "+1°",
                enabled = currentAngle < ClipCropMath.MAX_ANGLE_DEG,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onNudge(1f)
                }
            )
        }
    }
}

@Composable
private fun CropAspectRatioCard(
    mode: AspectRatioMode,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val cardShape = FlowCutShapes.Control

    Column(
        modifier = Modifier
            .width(74.dp)
            .height(80.dp)
            .clip(cardShape)
            .background(if (isSelected) colors.bgAccent else colors.surface2)
            .border(
                width = if (isSelected) 1.75.dp else 1.dp,
                color = if (isSelected) colors.accent else colors.border,
                shape = cardShape
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Box(
            modifier = Modifier.size(24.dp),
            contentAlignment = Alignment.Center
        ) {
            val frameAspect = ClipCropMath.frameAspectForIcon(mode)
            val maxDim = 20.dp
            val (mW, mH) = if (frameAspect >= 1f) {
                maxDim to (maxDim / frameAspect).coerceAtLeast(6.dp)
            } else {
                (maxDim * frameAspect).coerceAtLeast(6.dp) to maxDim
            }
            Box(
                modifier = Modifier
                    .size(mW, mH)
                    .border(
                        width = 1.5.dp,
                        color = if (isSelected) colors.accent else colors.textPrimary.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(2.dp)
                    )
                    .background(if (isSelected) colors.accent.copy(alpha = 0.22f) else Color.Transparent)
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = mode.label,
                color = if (isSelected) colors.accent else colors.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(1.dp))
            Text(
                text = ClipCropMath.subtitleForAspectRatio(mode),
                color = if (isSelected) colors.textPrimary.copy(alpha = 0.85f) else colors.textMuted,
                fontSize = 9.sp,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun AngleNudgeButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .height(28.dp)
            .widthIn(min = 38.dp)
            .clip(shape)
            .background(colors.surface2)
            .border(0.75.dp, colors.border, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (enabled) colors.textPrimary else colors.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

/**
 * High-precision horizontal Rotation Ruler drawn on a single Compose [Canvas].
 *
 * - Range: -180.0° to +180.0° with 1° minor ticks, 5° medium ticks, and 15° labeled major ticks.
 * - Zero touch-slop deadzone: responds immediately on the very first pixel of drag with
 *   continuous float tracking in the Canvas draw phase (no per-frame sheet recomposition).
 * - Gentle inertia decay on fast flicks, immediate crisp stop on slow precision adjustments,
 *   and subtle magnetic cardinal snapping at 0°, ±90°, ±180°.
 * - Zero per-frame object allocations inside [Canvas] draw phase.
 */
@Composable
fun RotationRuler(
    angleState: MutableFloatState,
    surfaceColor: Color,
    onAngleChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()

    val pxPerDegree = with(density) { 6.5.dp.toPx() }
    val latestOnAngleChange by rememberUpdatedState(onAngleChange)

    var flingJob by remember { mutableStateOf<Job?>(null) }
    var lastHapticWholeDeg by remember { mutableIntStateOf(angleState.floatValue.roundToInt()) }
    var wasCardinalSnapped by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { flingJob?.cancel() }
    }

    // Pre-allocated native Paint & Path so Canvas onDraw allocates zero objects per frame
    val labelTextSizePx = with(density) { 9.5.sp.toPx() }
    val labelColorArgb = colors.textMuted.toArgb()
    val zeroLabelColorArgb = colors.accent.toArgb()
    val labelPaint = remember(labelTextSizePx, labelColorArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = labelColorArgb
            textSize = labelTextSizePx
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
        }
    }
    val zeroLabelPaint = remember(labelTextSizePx, zeroLabelColorArgb) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = zeroLabelColorArgb
            textSize = labelTextSizePx
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }
    val pointerPath = remember { Path() }

    val fadeWidthPx = with(density) { 36.dp.toPx() }
    val edgeFadeLeft = remember(surfaceColor, fadeWidthPx) {
        Brush.horizontalGradient(
            colors = listOf(surfaceColor, surfaceColor.copy(alpha = 0f)),
            startX = 0f,
            endX = fadeWidthPx
        )
    }
    val rightFadeCache = remember(surfaceColor, fadeWidthPx) {
        object {
            var width: Float = -1f
            var brush: Brush? = null
        }
    }

    fun emitAngleWithHaptics(candidateDeg: Float, isCardinal: Boolean) {
        val wholeDeg = candidateDeg.roundToInt()
        if (isCardinal && !wasCardinalSnapped) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            wasCardinalSnapped = true
            lastHapticWholeDeg = wholeDeg
        } else {
            if (!isCardinal) {
                wasCardinalSnapped = false
            }
            if (wholeDeg != lastHapticWholeDeg) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                lastHapticWholeDeg = wholeDeg
            }
        }
        if (abs(candidateDeg - angleState.floatValue) >= 0.002f) {
            angleState.floatValue = candidateDeg
            latestOnAngleChange(candidateDeg)
        }
    }

    Box(
        modifier = modifier
            .pointerInput(pxPerDegree, angleState) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    flingJob?.cancel()
                    flingJob = null

                    val velocityTracker = VelocityTracker()
                    velocityTracker.addPosition(down.uptimeMillis, down.position)

                    var rawDragAngle = angleState.floatValue
                    lastHapticWholeDeg = rawDragAngle.roundToInt()
                    wasCardinalSnapped = false
                    var movedHorizontally = false

                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val dx = change.position.x - change.previousPosition.x
                        if (abs(dx) > 0.01f) {
                            movedHorizontally = true
                            change.consume()
                            velocityTracker.addPosition(change.uptimeMillis, change.position)

                            rawDragAngle = ClipCropMath.applyDragDelta(
                                rawAngleDeg = rawDragAngle,
                                dragDeltaPx = dx,
                                pxPerDegree = pxPerDegree
                            )
                            val (smoothDeg, isCardinal) = ClipCropMath.applySmoothCardinalSnap(
                                rawAngleDeg = rawDragAngle,
                                enableCardinalSnap = true
                            )
                            emitAngleWithHaptics(smoothDeg, isCardinal)
                        }
                    }

                    if (movedHorizontally) {
                        val vxPxPerSec = velocityTracker.calculateVelocity().x
                        if (abs(vxPxPerSec) > ClipCropMath.FLING_VELOCITY_THRESHOLD_PX_PER_SEC) {
                            val degPerSec = (-vxPxPerSec / pxPerDegree).coerceIn(-240f, 240f)
                            val startDeg = angleState.floatValue
                            flingJob = coroutineScope.launch {
                                val anim = Animatable(startDeg)
                                anim.updateBounds(
                                    lowerBound = ClipCropMath.MIN_ANGLE_DEG,
                                    upperBound = ClipCropMath.MAX_ANGLE_DEG
                                )
                                anim.animateDecay(
                                    initialVelocity = degPerSec,
                                    animationSpec = exponentialDecay(frictionMultiplier = 3.4f)
                                ) {
                                    val (smoothDeg, isCardinal) = ClipCropMath.applySmoothCardinalSnap(
                                        rawAngleDeg = value,
                                        enableCardinalSnap = true
                                    )
                                    emitAngleWithHaptics(smoothDeg, isCardinal)
                                }
                                val (settled, isCardinal) = ClipCropMath.snapAndRoundAngle(
                                    rawAngleDeg = anim.value,
                                    enableCardinalSnap = true
                                )
                                emitAngleWithHaptics(settled, isCardinal)
                            }
                        } else {
                            val (settled, isCardinal) = ClipCropMath.snapAndRoundAngle(
                                rawAngleDeg = rawDragAngle,
                                enableCardinalSnap = true
                            )
                            angleState.floatValue = settled
                            latestOnAngleChange(settled)
                            if (isCardinal && !wasCardinalSnapped) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                        }
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Read angle inside draw phase so drags never trigger Compose recomposition
            val angleDeg = angleState.floatValue
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val centerX = w * 0.5f
            val baselineY = h - 8.dp.toPx()
            val minorTickH = 8.dp.toPx()
            val mediumTickH = 13.dp.toPx()
            val majorTickH = 19.dp.toPx()
            val labelY = baselineY - majorTickH - 5.dp.toPx()

            val minorStroke = 1.dp.toPx()
            val mediumStroke = 1.25.dp.toPx()
            val majorStroke = 1.5.dp.toPx()

            val minorColor = colors.textMuted.copy(alpha = 0.36f)
            val mediumColor = colors.textSecondary.copy(alpha = 0.65f)
            val majorColor = colors.textPrimary.copy(alpha = 0.85f)
            val accentColor = colors.accent

            // Subtle baseline guide
            drawLine(
                color = colors.border,
                start = Offset(0f, baselineY),
                end = Offset(w, baselineY),
                strokeWidth = 1.dp.toPx()
            )

            // Active span indicator from 0° to current angle along the baseline
            val zeroX = centerX + (0f - angleDeg) * pxPerDegree
            val clampedZeroX = zeroX.coerceIn(0f, w)
            if (abs(angleDeg) >= 0.05f) {
                drawLine(
                    color = accentColor.copy(alpha = 0.72f),
                    start = Offset(clampedZeroX, baselineY),
                    end = Offset(centerX, baselineY),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Visible integer degree window
            val halfSpanDeg = (w * 0.5f) / pxPerDegree + 2f
            val minVisibleDeg = ceil((angleDeg - halfSpanDeg).toDouble()).toInt()
                .coerceAtLeast(ClipCropMath.MIN_ANGLE_DEG.toInt())
            val maxVisibleDeg = floor((angleDeg + halfSpanDeg).toDouble()).toInt()
                .coerceAtMost(ClipCropMath.MAX_ANGLE_DEG.toInt())

            for (deg in minVisibleDeg..maxVisibleDeg) {
                val x = centerX + (deg - angleDeg) * pxPerDegree
                if (x < -12f || x > w + 12f) continue

                val isZero = deg == 0
                val isMajor = deg % 15 == 0
                val isMedium = deg % 5 == 0

                val tickH = when {
                    isMajor -> majorTickH
                    isMedium -> mediumTickH
                    else -> minorTickH
                }
                val tickStroke = when {
                    isMajor -> majorStroke
                    isMedium -> mediumStroke
                    else -> minorStroke
                }
                val tickColor = when {
                    isZero -> accentColor
                    isMajor -> majorColor
                    isMedium -> mediumColor
                    else -> minorColor
                }

                drawLine(
                    color = tickColor,
                    start = Offset(x, baselineY),
                    end = Offset(x, baselineY - tickH),
                    strokeWidth = tickStroke,
                    cap = StrokeCap.Round
                )

                if (isZero) {
                    drawCircle(
                        color = accentColor,
                        radius = 2.2.dp.toPx(),
                        center = Offset(x, baselineY + 4.5.dp.toPx())
                    )
                }

                if (isMajor) {
                    val label = ClipCropMath.MAJOR_DEGREE_LABELS[deg] ?: "0°"
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.drawText(
                            label,
                            x,
                            labelY,
                            if (isZero) zeroLabelPaint else labelPaint
                        )
                    }
                }
            }

            // Soft edge fades so ticks glide naturally into both sides
            val fadeWidth = fadeWidthPx.coerceAtMost(w * 0.25f)
            drawRect(
                brush = edgeFadeLeft,
                topLeft = Offset.Zero,
                size = androidx.compose.ui.geometry.Size(fadeWidth, h)
            )
            val rightBrush = rightFadeCache.brush?.takeIf { rightFadeCache.width == w }
                ?: Brush.horizontalGradient(
                    colors = listOf(surfaceColor.copy(alpha = 0f), surfaceColor),
                    startX = w - fadeWidth,
                    endX = w
                ).also {
                    rightFadeCache.width = w
                    rightFadeCache.brush = it
                }
            drawRect(
                brush = rightBrush,
                topLeft = Offset(w - fadeWidth, 0f),
                size = androidx.compose.ui.geometry.Size(fadeWidth, h)
            )

            // Fixed center indicator needle + crisp pointer head
            val needleTopY = baselineY - majorTickH - 1.dp.toPx()
            drawLine(
                color = accentColor,
                start = Offset(centerX, baselineY + 2.dp.toPx()),
                end = Offset(centerX, needleTopY),
                strokeWidth = 2.2.dp.toPx(),
                cap = StrokeCap.Round
            )

            val triHalfW = 4.dp.toPx()
            val triHeight = 4.5.dp.toPx()
            val triTopY = (needleTopY - triHeight - 2.dp.toPx()).coerceAtLeast(1.dp.toPx())
            pointerPath.reset()
            pointerPath.moveTo(centerX - triHalfW, triTopY)
            pointerPath.lineTo(centerX + triHalfW, triTopY)
            pointerPath.lineTo(centerX, triTopY + triHeight)
            pointerPath.close()
            drawPath(path = pointerPath, color = accentColor)
        }
    }
}

/**
 * Lightweight Compose state holder for [ClipCropSheetHost], keeping EditorScreen's method bytecode compact.
 */
class ClipCropSheetState {
    var isVisible by mutableStateOf(false)
        private set

    fun open() {
        isVisible = true
    }

    fun dismiss() {
        isVisible = false
    }
}

/**
 * Host composable that connects [ClipCropSheet] to [EditorViewModel], [PreviewRenderer], and [SnapshotHolder].
 * Adjusts ONLY the selected clip's crop area & rotation without modifying the project canvas aspect ratio.
 */
@Composable
fun ClipCropSheetHost(
    state: ClipCropSheetState,
    selectedClipIndex: Int?,
    timeline: ProgramTimeline,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer,
    snapshotHolder: SnapshotHolder,
    useNewCore: Boolean,
    onWakeFrameDriver: () -> Unit,
    onCropCommitted: () -> Unit = {}
) {
    if (!state.isVisible) return
    val clipIndex = selectedClipIndex ?: run {
        state.dismiss()
        return
    }
    val targetClip = timeline.project.clips.getOrNull(clipIndex) ?: run {
        state.dismiss()
        return
    }

    val originalTransform = remember(targetClip.id) {
        (resolvedViewModel?.getClipTransform(targetClip.id)
            ?: PreviewRenderer.getClipTransform(targetClip.id)).copy()
    }

    val clipDisplayW = if (targetClip.rotation == 90 || targetClip.rotation == 270) targetClip.height else targetClip.width
    val clipDisplayH = if (targetClip.rotation == 90 || targetClip.rotation == 270) targetClip.width else targetClip.height

    ClipCropSheet(
        clipIndex = clipIndex,
        initialCropRatio = originalTransform.cropAspectMode,
        initialTransform = originalTransform,
        clipDisplayWidth = clipDisplayW,
        clipDisplayHeight = clipDisplayH,
        onLiveChange = { mode, deg, customEnabled, customRect ->
            val liveTransform = originalTransform.copy(
                cropAspectMode = if (customEnabled) AspectRatioMode.ORIGINAL else mode,
                rotationDeg = deg,
                customCropEnabled = customEnabled,
                cropLeft = if (customEnabled) customRect.left else 0.0f,
                cropTop = if (customEnabled) customRect.top else 0.0f,
                cropRight = if (customEnabled) customRect.right else 1.0f,
                cropBottom = if (customEnabled) customRect.bottom else 1.0f
            )
            PreviewRenderer.setClipTransform(targetClip.id, liveTransform)
            previewRenderer.requestRender()
            onWakeFrameDriver()
        },
        onDone = { mode, deg, customEnabled, customRect ->
            val changed = resolvedViewModel?.commitClipCropAndRotation(
                clipIndex = clipIndex,
                mode = mode,
                rotationDeg = deg,
                customCropEnabled = customEnabled,
                cropLeft = customRect.left,
                cropTop = customRect.top,
                cropRight = customRect.right,
                cropBottom = customRect.bottom
            ) ?: false
            if (useNewCore) {
                resolvedViewModel?.let { vm ->
                    snapshotHolder.current = vm.getSnapshot()
                }
            }
            previewRenderer.requestRender()
            onWakeFrameDriver()
            state.dismiss()
            if (changed) {
                onCropCommitted()
            }
        },
        onCancel = {
            PreviewRenderer.setClipTransform(targetClip.id, originalTransform)
            previewRenderer.requestRender()
            onWakeFrameDriver()
            state.dismiss()
        }
    )
}
