package com.flowcut.app.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure, deterministic math helpers for [FlowCutSlider].
 * Decoupled for unit testing and zero-jitter gesture tracking.
 */
object FlowCutSliderMath {

    fun valueToFraction(
        value: Float,
        valueRange: ClosedFloatingPointRange<Float>
    ): Float {
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f || value.isNaN()) return 0f
        return ((value - valueRange.start) / span).coerceIn(0f, 1f)
    }

    fun fractionToValue(
        fraction: Float,
        valueRange: ClosedFloatingPointRange<Float>,
        steps: Int = 0
    ): Float {
        val clampedFraction = fraction.coerceIn(0f, 1f)
        val snappedFraction = if (steps > 0) {
            val segments = steps + 1
            (clampedFraction * segments).roundToInt().toFloat() / segments.toFloat()
        } else {
            clampedFraction
        }
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f) return valueRange.start
        return (valueRange.start + snappedFraction * span)
            .coerceIn(valueRange.start, valueRange.endInclusive)
    }

    fun positionToValue(
        touchX: Float,
        trackStartPx: Float,
        trackEndPx: Float,
        valueRange: ClosedFloatingPointRange<Float>,
        steps: Int = 0
    ): Float {
        val trackWidth = trackEndPx - trackStartPx
        if (trackWidth <= 0f) return valueRange.start
        val fraction = ((touchX - trackStartPx) / trackWidth).coerceIn(0f, 1f)
        return fractionToValue(fraction, valueRange, steps)
    }

    fun bubbleOffsetX(
        thumbCenterX: Float,
        bubbleWidthPx: Float,
        containerWidthPx: Float
    ): Float {
        if (containerWidthPx <= bubbleWidthPx) return 0f
        val idealLeft = thumbCenterX - bubbleWidthPx * 0.5f
        return idealLeft.coerceIn(0f, containerWidthPx - bubbleWidthPx)
    }

    fun defaultFormatValue(
        value: Float,
        valueRange: ClosedFloatingPointRange<Float>
    ): String {
        val coerced = value.coerceIn(valueRange.start, valueRange.endInclusive)
        val span = valueRange.endInclusive - valueRange.start
        return when {
            valueRange.start == 0f && abs(valueRange.endInclusive - 1f) < 0.0001f -> {
                (coerced * 100f).roundToInt().toString()
            }
            span >= 10f -> {
                coerced.roundToInt().toString()
            }
            else -> {
                val formatted = String.format(Locale.US, "%.1f", coerced)
                if (formatted.endsWith(".0")) formatted.dropLast(2) else formatted
            }
        }
    }
}

/**
 * Custom FlowCut Slider matching the studio reference design:
 * - Thin, fully rounded track with inactive dark bar and active Left-to-Right Blue Gradient (#0251C0 -> #297CE8)
 * - Circular metallic silver/white gradient thumb with subtle outer highlight bevel and drop shadow
 * - Crisp white rounded value bubble directly above the thumb tracking the active value
 * - Responsive tap-and-drag gestures, discrete steps support, and Android 11+ compatibility
 */
@Composable
fun FlowCutSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    valueLabel: String? = null,
    showTrack: Boolean = true,
    showValueBubble: Boolean = true,
    inactiveTrackColor: Color = Color(0xFF2D2D30)
) {
    val density = LocalDensity.current
    val coercedValue = value.coerceIn(valueRange.start, valueRange.endInclusive)
    val fraction = FlowCutSliderMath.valueToFraction(coercedValue, valueRange)

    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val latestRange by rememberUpdatedState(valueRange)
    val latestSteps by rememberUpdatedState(steps)
    val latestEnabled by rememberUpdatedState(enabled)

    var isDragging by remember { mutableStateOf(false) }

    val thumbScale by animateFloatAsState(
        targetValue = if (isDragging) 1.07f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "sliderThumbScale"
    )
    val bubbleScale by animateFloatAsState(
        targetValue = if (isDragging) 1.05f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "sliderBubbleScale"
    )

    val displayText = valueLabel ?: FlowCutSliderMath.defaultFormatValue(coercedValue, valueRange)

    val bubbleHeightDp = 30.dp
    val bubbleGapDp = 6.dp
    val trackRowHeightDp = 32.dp
    val totalHeightDp = if (showValueBubble) bubbleHeightDp + bubbleGapDp + trackRowHeightDp else trackRowHeightDp

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeightDp)
            .alpha(if (enabled) 1f else 0.45f)
            .semantics(mergeDescendants = true) {
                progressBarRangeInfo = ProgressBarRangeInfo(coercedValue, valueRange, steps)
                if (enabled) {
                    setProgress { targetValue ->
                        val clamped = targetValue.coerceIn(valueRange.start, valueRange.endInclusive)
                        val snapped = FlowCutSliderMath.fractionToValue(
                            FlowCutSliderMath.valueToFraction(clamped, valueRange),
                            valueRange,
                            steps
                        )
                        latestOnValueChange(snapped)
                        latestOnValueChangeFinished?.invoke()
                        true
                    }
                }
            }
    ) {
        val containerWidthPx = with(density) { maxWidth.toPx() }
        val thumbRadiusPx = with(density) { 12.5.dp.toPx() }
        val trackHeightPx = with(density) { 7.dp.toPx() }
        val trackStartPx = thumbRadiusPx
        val trackEndPx = (containerWidthPx - thumbRadiusPx).coerceAtLeast(trackStartPx)
        val thumbCenterX = trackStartPx + fraction * (trackEndPx - trackStartPx)

        // 1. White Rounded Value Bubble positioned directly above the thumb (exact single-pass layout)
        if (showValueBubble) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints.copy(minWidth = 0))
                        val bubbleX = FlowCutSliderMath.bubbleOffsetX(
                            thumbCenterX = thumbCenterX,
                            bubbleWidthPx = placeable.width.toFloat(),
                            containerWidthPx = containerWidthPx
                        ).roundToInt()
                        layout(placeable.width, placeable.height) {
                            placeable.placeRelative(bubbleX, 0)
                        }
                    }
                    .scale(bubbleScale)
                    .shadow(
                        elevation = 4.dp,
                        shape = RoundedCornerShape(50),
                        ambientColor = Color.Black.copy(alpha = 0.35f),
                        spotColor = Color.Black.copy(alpha = 0.45f)
                    )
                    .background(Color.White, RoundedCornerShape(50))
                    .widthIn(min = 42.dp)
                    .height(bubbleHeightDp)
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = displayText,
                    color = Color(0xFF111114),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        // 2. Thin Rounded Gradient Track + Circular Silver/White Gradient Thumb with Shadow
        Canvas(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(trackRowHeightDp)
                .pointerInput(trackStartPx, trackEndPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!latestEnabled) return@awaitEachGesture

                        isDragging = true
                        var lastEmitted = FlowCutSliderMath.positionToValue(
                            touchX = down.position.x,
                            trackStartPx = trackStartPx,
                            trackEndPx = trackEndPx,
                            valueRange = latestRange,
                            steps = latestSteps
                        )
                        latestOnValueChange(lastEmitted)
                        down.consume()

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break

                            if (!change.pressed) {
                                break
                            }

                            val draggedVal = FlowCutSliderMath.positionToValue(
                                touchX = change.position.x,
                                trackStartPx = trackStartPx,
                                trackEndPx = trackEndPx,
                                valueRange = latestRange,
                                steps = latestSteps
                            )
                            if (draggedVal != lastEmitted) {
                                lastEmitted = draggedVal
                                latestOnValueChange(draggedVal)
                            }
                            change.consume()
                        }

                        isDragging = false
                        latestOnValueChangeFinished?.invoke()
                    }
                }
        ) {
            val centerY = size.height * 0.5f
            val corner = CornerRadius(trackHeightPx * 0.5f, trackHeightPx * 0.5f)
            val visualTrackLeft = (trackStartPx - thumbRadiusPx * 0.72f).coerceAtLeast(0f)
            val visualTrackRight = (trackEndPx + thumbRadiusPx * 0.72f).coerceAtMost(size.width)
            val visualTrackWidth = (visualTrackRight - visualTrackLeft).coerceAtLeast(0f)

            if (showTrack && visualTrackWidth > 0f) {
                // Inactive thin rounded track
                drawRoundRect(
                    color = inactiveTrackColor,
                    topLeft = Offset(visualTrackLeft, centerY - trackHeightPx * 0.5f),
                    size = Size(visualTrackWidth, trackHeightPx),
                    cornerRadius = corner
                )

                // Active thin rounded track with smooth Left-to-Right Blue Gradient (#0251C0 -> #297CE8)
                val activeWidth = (thumbCenterX - visualTrackLeft).coerceIn(0f, visualTrackWidth)
                if (activeWidth > 0.5f) {
                    val activeBrush = Brush.horizontalGradient(
                        colors = listOf(FlowCutAccentStart, FlowCutAccentEnd),
                        startX = visualTrackLeft,
                        endX = (visualTrackLeft + activeWidth).coerceAtLeast(visualTrackLeft + 1f)
                    )
                    drawRoundRect(
                        brush = activeBrush,
                        topLeft = Offset(visualTrackLeft, centerY - trackHeightPx * 0.5f),
                        size = Size(activeWidth, trackHeightPx),
                        cornerRadius = corner
                    )
                }
            }

            // Thumb geometry
            val scaledRadius = thumbRadiusPx * thumbScale
            val thumbCenter = Offset(thumbCenterX, centerY)

            // Layered subtle drop shadow for crisp depth across Android 11+
            drawCircle(
                color = Color.Black.copy(alpha = 0.14f),
                radius = scaledRadius + 2.5.dp.toPx(),
                center = Offset(thumbCenter.x, thumbCenter.y + 2.2.dp.toPx())
            )
            drawCircle(
                color = Color.Black.copy(alpha = 0.24f),
                radius = scaledRadius + 1.2.dp.toPx(),
                center = Offset(thumbCenter.x, thumbCenter.y + 1.4.dp.toPx())
            )
            drawCircle(
                color = Color.Black.copy(alpha = 0.30f),
                radius = scaledRadius,
                center = Offset(thumbCenter.x, thumbCenter.y + 0.8.dp.toPx())
            )

            // Outer pearlescent white/silver bevel rim
            val outerRimBrush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFFFFFFFF),
                    Color(0xFFE6E8EC),
                    Color(0xFFBFC3CA)
                ),
                startY = thumbCenter.y - scaledRadius,
                endY = thumbCenter.y + scaledRadius
            )
            drawCircle(
                brush = outerRimBrush,
                radius = scaledRadius,
                center = thumbCenter
            )

            // Inner metallic silver-to-white vertical gradient matching reference thumb
            val innerRadius = (scaledRadius - 2.3.dp.toPx()).coerceAtLeast(scaledRadius * 0.72f)
            val innerSilverBrush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF9DA1A9),
                    Color(0xFFC7CBD1),
                    Color(0xFFF3F5F8)
                ),
                startY = thumbCenter.y - innerRadius,
                endY = thumbCenter.y + innerRadius
            )
            drawCircle(
                brush = innerSilverBrush,
                radius = innerRadius,
                center = thumbCenter
            )

            // Crisp hairline outer rim stroke
            drawCircle(
                color = Color(0x40000000),
                radius = scaledRadius,
                center = thumbCenter,
                style = Stroke(width = 0.75.dp.toPx())
            )
        }
    }
}
