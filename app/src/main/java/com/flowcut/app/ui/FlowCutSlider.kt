package com.flowcut.app.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Computed window placement for the floating value-bubble overlay [Popup].
 *
 * @property originX Left coordinate of the Popup window in screen/window space (clamped >= 0).
 * @property originY Top coordinate of the Popup window in screen/window space (clamped >= 0).
 * @property anchorOffsetInPopupX Horizontal offset of the slider's left edge inside the Popup
 * coordinates, compensating cleanly when [anchorLeft] is closer than [shadowPadPx] to screen left.
 */
@Immutable
data class SliderPopupPlacement(
    val originX: Int,
    val originY: Int,
    val anchorOffsetInPopupX: Int
)

/**
 * Pure, deterministic math helpers for [FlowCutSlider].
 * Decoupled for unit testing and zero-jitter high-FPS gesture tracking.
 */
object FlowCutSliderMath {

    private const val CONTINUOUS_EMIT_EPSILON_RATIO = 0.0005f

    fun valueToFraction(
        value: Float,
        valueRange: ClosedFloatingPointRange<Float>
    ): Float {
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f || value.isNaN()) return 0f
        return ((value - valueRange.start) / span).coerceIn(0f, 1f)
    }

    fun snapFraction(
        fraction: Float,
        steps: Int = 0
    ): Float {
        val clamped = fraction.coerceIn(0f, 1f)
        return if (steps > 0) {
            val segments = steps + 1
            (clamped * segments).roundToInt().toFloat() / segments.toFloat()
        } else {
            clamped
        }
    }

    fun fractionToValue(
        fraction: Float,
        valueRange: ClosedFloatingPointRange<Float>,
        steps: Int = 0
    ): Float {
        val snappedFraction = snapFraction(fraction, steps)
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f) return valueRange.start
        return (valueRange.start + snappedFraction * span)
            .coerceIn(valueRange.start, valueRange.endInclusive)
    }

    fun positionToFraction(
        touchX: Float,
        trackStartPx: Float,
        trackEndPx: Float,
        steps: Int = 0
    ): Float {
        val trackWidth = trackEndPx - trackStartPx
        if (trackWidth <= 0f) return 0f
        val rawFraction = ((touchX - trackStartPx) / trackWidth).coerceIn(0f, 1f)
        return snapFraction(rawFraction, steps)
    }

    fun positionToValue(
        touchX: Float,
        trackStartPx: Float,
        trackEndPx: Float,
        valueRange: ClosedFloatingPointRange<Float>,
        steps: Int = 0
    ): Float {
        val fraction = positionToFraction(touchX, trackStartPx, trackEndPx, steps)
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

    /**
     * Computes a stationary overlay [Popup] window origin positioned directly above the slider
     * anchor with generous padding for the bubble drop shadow and zero clipping at screen edges.
     */
    fun computePopupOrigin(
        anchorLeft: Int,
        anchorTop: Int,
        popupHeightPx: Int,
        shadowPadPx: Int,
        gapPx: Int
    ): SliderPopupPlacement {
        val safeShadowPad = shadowPadPx.coerceAtLeast(0)
        val originX = (anchorLeft - safeShadowPad).coerceAtLeast(0)
        val anchorOffsetInPopupX = (anchorLeft - originX).coerceAtLeast(0)
        val originY = (anchorTop - gapPx - popupHeightPx + safeShadowPad).coerceAtLeast(0)
        return SliderPopupPlacement(
            originX = originX,
            originY = originY,
            anchorOffsetInPopupX = anchorOffsetInPopupX
        )
    }

    /**
     * Filters sub-pixel touch digitizer jitter while preserving exact endpoint reachability
     * and crisp step transitions.
     */
    fun shouldEmitValue(
        candidate: Float,
        lastEmitted: Float,
        valueRange: ClosedFloatingPointRange<Float>,
        steps: Int = 0
    ): Boolean {
        if (candidate.isNaN()) return false
        if (lastEmitted.isNaN()) return true
        if (candidate == lastEmitted) return false
        if (steps > 0) return true
        if (candidate == valueRange.start || candidate == valueRange.endInclusive) return true
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f) return false
        return abs(candidate - lastEmitted) >= span * CONTINUOUS_EMIT_EPSILON_RATIO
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
 * Canonical geometry tokens for the unified FlowCut slider (anchored to the Chroma Key reference).
 */
object FlowCutSliderTokens {
    val RowHeight = 30.dp
    val TrackHeight = 2.8.dp
    val ThumbRadius = 7.dp
    val PressedHaloRadius = 12.dp
    val BubbleHeight = 28.dp
    val BubbleMinWidth = 40.dp
    val BubbleShadowPad = 8.dp
    val BubbleGapAboveSlider = 4.dp
}

// Pre-allocated immutable visual constants to prevent per-frame object churn during 60/90/120fps drags
private val ActiveTrackGradientColors = listOf(FlowCutAccentStart, FlowCutAccentEnd)
private val ThumbDropShadowColor = Color(0x33000000)
private val BubbleShape = RoundedCornerShape(50)
private val BubbleAmbientShadowColor = Color(0x4D000000)
private val BubbleSpotShadowColor = Color(0x66000000)

private val SliderTrackRowHeightDp = FlowCutSliderTokens.RowHeight
private val BubbleHeightDp = FlowCutSliderTokens.BubbleHeight
private val BubbleMinWidthDp = FlowCutSliderTokens.BubbleMinWidth
private val BubbleShadowPadDp = FlowCutSliderTokens.BubbleShadowPad
private val BubbleGapAboveSliderDp = FlowCutSliderTokens.BubbleGapAboveSlider
private val ThumbRadiusDp = FlowCutSliderTokens.ThumbRadius
private val TrackHeightDp = FlowCutSliderTokens.TrackHeight

private val OverlayBubblePopupProperties = PopupProperties(
    focusable = false,
    dismissOnBackPress = false,
    dismissOnClickOutside = false,
    clippingEnabled = false
)

/**
 * Lightweight mutable scratchpad for coalescing high-rate touch samples (120Hz-360Hz digitizers)
 * into clean once-per-VSYNC callback emissions without allocating objects per pointer event.
 */
private class SliderDragCoalescer {
    var hasPendingEmit: Boolean = false
    var pendingValue: Float = 0f
    var lastEmittedValue: Float = Float.NaN
}

private class SliderBubblePopupPositionProvider(
    private val popupHeightPx: Int,
    private val shadowPadPx: Int,
    private val gapPx: Int,
    private val onAnchorOffsetComputed: (Int) -> Unit
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val placement = FlowCutSliderMath.computePopupOrigin(
            anchorLeft = anchorBounds.left,
            anchorTop = anchorBounds.top,
            popupHeightPx = popupHeightPx.coerceAtLeast(popupContentSize.height),
            shadowPadPx = shadowPadPx,
            gapPx = gapPx
        )
        onAnchorOffsetComputed(placement.anchorOffsetInPopupX)
        return IntOffset(placement.originX, placement.originY)
    }
}

/**
 * Unified high-FPS FlowCut Slider modeled after the Chroma Key reference design and styled
 * exclusively with the FlowCut app theme:
 * - Sleek thin rounded track (2.8dp) with theme-adaptive inactive track and active FlowCut Blue
 *   Accent Gradient (#0251C0 -> #297CE8)
 * - Clean solid circular accent thumb (7dp radius) with responsive press scale & subtle accent halo
 * - Optional zero-layout-space overlay value popup shown while dragging
 * - Draw-phase thumb tracking + GPU-accelerated bubble translation + VSYNC-coalesced value updates
 *   for smooth 60/90/120fps responsiveness across Android 11+ devices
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
    inactiveTrackColor: Color = Color.Unspecified
) {
    val colors = FlowCutTheme.colors
    val density = LocalDensity.current
    val coercedValue = value.coerceIn(valueRange.start, valueRange.endInclusive)
    val externalFraction = FlowCutSliderMath.valueToFraction(coercedValue, valueRange)

    val resolvedInactiveTrackColor = if (inactiveTrackColor != Color.Unspecified) {
        inactiveTrackColor
    } else {
        colors.borderStrong
    }
    val thumbFillColor = colors.accent
    val thumbHaloColor = colors.accent.copy(alpha = 0.24f)

    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val latestRange by rememberUpdatedState(valueRange)
    val latestSteps by rememberUpdatedState(steps)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestShowTrack by rememberUpdatedState(showTrack)
    val latestInactiveTrackColor by rememberUpdatedState(resolvedInactiveTrackColor)
    val latestThumbFillColor by rememberUpdatedState(thumbFillColor)
    val latestThumbHaloColor by rememberUpdatedState(thumbHaloColor)
    val latestValueLabelState = rememberUpdatedState(valueLabel)

    val externalFractionState = remember { mutableFloatStateOf(externalFraction) }
    val internalFractionState = remember { mutableFloatStateOf(externalFraction) }
    val isDraggingState = remember { mutableStateOf(false) }
    val sliderWidthPxState = remember { mutableIntStateOf(0) }
    val dragCoalescer = remember { SliderDragCoalescer() }

    SideEffect {
        externalFractionState.floatValue = externalFraction
        if (!isDraggingState.value) {
            internalFractionState.floatValue = externalFraction
        }
    }

    // Keep State<Float> reference (not delegated) so thumb scale animation ONLY invalidates draw phase
    val thumbScaleState = animateFloatAsState(
        targetValue = if (isDraggingState.value) 1.14f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "sliderThumbScale"
    )

    // VSYNC-aligned callback dispatcher: emits at most once per display refresh frame during drag
    val isDragging = isDraggingState.value
    LaunchedEffect(isDragging) {
        if (!isDragging) return@LaunchedEffect
        while (isDraggingState.value) {
            withFrameNanos {
                if (dragCoalescer.hasPendingEmit) {
                    val valueToEmit = dragCoalescer.pendingValue
                    dragCoalescer.hasPendingEmit = false
                    if (FlowCutSliderMath.shouldEmitValue(
                            candidate = valueToEmit,
                            lastEmitted = dragCoalescer.lastEmittedValue,
                            valueRange = latestRange,
                            steps = latestSteps
                        )
                    ) {
                        dragCoalescer.lastEmittedValue = valueToEmit
                        latestOnValueChange(valueToEmit)
                    }
                }
            }
        }
    }

    val thumbRadiusPx = with(density) { ThumbRadiusDp.toPx() }

    // Compact root container — reserves ZERO layout space for the overlay value bubble
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(SliderTrackRowHeightDp)
            .alpha(if (enabled) 1f else 0.42f)
            .onSizeChanged { intSize ->
                if (sliderWidthPxState.intValue != intSize.width) {
                    sliderWidthPxState.intValue = intSize.width
                }
            }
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
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!latestEnabled) return@awaitEachGesture

                    val widthPx = size.width.toFloat()
                    if (widthPx <= 0f) return@awaitEachGesture

                    val radiusPx = ThumbRadiusDp.toPx()
                    val startPx = radiusPx
                    val endPx = (widthPx - radiusPx).coerceAtLeast(startPx)

                    val downFraction = FlowCutSliderMath.positionToFraction(
                        touchX = down.position.x,
                        trackStartPx = startPx,
                        trackEndPx = endPx,
                        steps = latestSteps
                    )
                    val downValue = FlowCutSliderMath.fractionToValue(
                        fraction = downFraction,
                        valueRange = latestRange,
                        steps = latestSteps
                    )

                    internalFractionState.floatValue = downFraction
                    dragCoalescer.pendingValue = downValue
                    dragCoalescer.hasPendingEmit = false
                    dragCoalescer.lastEmittedValue = downValue
                    isDraggingState.value = true
                    latestOnValueChange(downValue)
                    down.consume()

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break

                            if (!change.pressed) {
                                break
                            }

                            val currentWidthPx = size.width.toFloat()
                            val currentEndPx = (currentWidthPx - radiusPx).coerceAtLeast(startPx)
                            val draggedFraction = FlowCutSliderMath.positionToFraction(
                                touchX = change.position.x,
                                trackStartPx = startPx,
                                trackEndPx = currentEndPx,
                                steps = latestSteps
                            )
                            val draggedValue = FlowCutSliderMath.fractionToValue(
                                fraction = draggedFraction,
                                valueRange = latestRange,
                                steps = latestSteps
                            )

                            // Instant visual tracking in draw/layer phase (no recomposition)
                            if (internalFractionState.floatValue != draggedFraction) {
                                internalFractionState.floatValue = draggedFraction
                            }

                            // Coalesce value callback to next VSYNC frame
                            if (FlowCutSliderMath.shouldEmitValue(
                                    candidate = draggedValue,
                                    lastEmitted = dragCoalescer.lastEmittedValue,
                                    valueRange = latestRange,
                                    steps = latestSteps
                                )
                            ) {
                                dragCoalescer.pendingValue = draggedValue
                                dragCoalescer.hasPendingEmit = true
                            }
                            change.consume()
                        }
                    } finally {
                        // Flush final exact resting value if a sub-frame drag sample is still pending
                        if (dragCoalescer.hasPendingEmit) {
                            val finalValue = dragCoalescer.pendingValue
                            dragCoalescer.hasPendingEmit = false
                            if (finalValue != dragCoalescer.lastEmittedValue) {
                                dragCoalescer.lastEmittedValue = finalValue
                                latestOnValueChange(finalValue)
                            }
                        }
                        // Immediately hide the overlay value box on release or gesture cancellation
                        isDraggingState.value = false
                        dragCoalescer.lastEmittedValue = Float.NaN
                        latestOnValueChangeFinished?.invoke()
                    }
                }
            }
            .drawWithCache {
                val cachedThumbRadiusPx = ThumbRadiusDp.toPx()
                val cachedHaloRadiusPx = FlowCutSliderTokens.PressedHaloRadius.toPx()
                val cachedTrackHeightPx = TrackHeightDp.toPx()
                val halfTrackHeightPx = cachedTrackHeightPx * 0.5f
                val corner = CornerRadius(halfTrackHeightPx, halfTrackHeightPx)
                val trackStartPx = cachedThumbRadiusPx
                val trackEndPx = (size.width - cachedThumbRadiusPx).coerceAtLeast(trackStartPx)
                val trackSpanPx = trackEndPx - trackStartPx
                val centerY = size.height * 0.5f
                val trackTopY = centerY - halfTrackHeightPx
                val shadowOffset = Offset(0f, 1.dp.toPx())
                val shadowRadius = cachedThumbRadiusPx + 0.8.dp.toPx()
                val customTrackRingStroke = Stroke(width = 1.8.dp.toPx())

                onDrawBehind {
                    val activeFraction = if (isDraggingState.value) {
                        internalFractionState.floatValue
                    } else {
                        externalFractionState.floatValue
                    }
                    val thumbCenterX = trackStartPx + activeFraction * trackSpanPx

                    if (latestShowTrack && trackSpanPx > 0f) {
                        // Inactive sleek thin rounded track
                        drawRoundRect(
                            color = latestInactiveTrackColor,
                            topLeft = Offset(trackStartPx, trackTopY),
                            size = Size(trackSpanPx, cachedTrackHeightPx),
                            cornerRadius = corner
                        )

                        // Active thin rounded track with FlowCut Theme Blue Gradient (#0251C0 -> #297CE8)
                        val activeWidth = (thumbCenterX - trackStartPx).coerceIn(0f, trackSpanPx)
                        if (activeWidth > 0.5f) {
                            val activeBrush = Brush.horizontalGradient(
                                colors = ActiveTrackGradientColors,
                                startX = trackStartPx,
                                endX = (trackStartPx + activeWidth).coerceAtLeast(trackStartPx + 1f)
                            )
                            drawRoundRect(
                                brush = activeBrush,
                                topLeft = Offset(trackStartPx, trackTopY),
                                size = Size(activeWidth, cachedTrackHeightPx),
                                cornerRadius = corner
                            )
                        }
                    }

                    // Clean Chroma-reference circular accent thumb with subtle press halo
                    val scaleFactor = thumbScaleState.value
                    withTransform({
                        translate(left = thumbCenterX, top = centerY)
                        if (scaleFactor != 1f) {
                            scale(scaleX = scaleFactor, scaleY = scaleFactor, pivot = Offset.Zero)
                        }
                    }) {
                        if (isDraggingState.value) {
                            drawCircle(
                                color = latestThumbHaloColor,
                                radius = cachedHaloRadiusPx,
                                center = Offset.Zero
                            )
                        }
                        drawCircle(
                            color = ThumbDropShadowColor,
                            radius = shadowRadius,
                            center = shadowOffset
                        )
                        drawCircle(
                            color = latestThumbFillColor,
                            radius = cachedThumbRadiusPx,
                            center = Offset.Zero
                        )
                        // High-contrast crisp white rim when riding over colorful RGB gradient tracks
                        if (!latestShowTrack) {
                            drawCircle(
                                color = Color.White,
                                radius = cachedThumbRadiusPx,
                                center = Offset.Zero,
                                style = customTrackRingStroke
                            )
                        }
                    }
                }
            }
    ) {
        // Floating Overlay Value Box: mounted ONLY while user is dragging, renders above all UI
        val measuredWidthPx = sliderWidthPxState.intValue
        if (showValueBubble && isDragging && measuredWidthPx > 0) {
            val bubbleTextState = remember(latestRange, latestSteps) {
                derivedStateOf {
                    val customLabel = latestValueLabelState.value
                    if (customLabel != null) {
                        customLabel
                    } else {
                        val liveValue = FlowCutSliderMath.fractionToValue(
                            fraction = internalFractionState.floatValue,
                            valueRange = latestRange,
                            steps = latestSteps
                        )
                        FlowCutSliderMath.defaultFormatValue(liveValue, latestRange)
                    }
                }
            }
            val fractionProvider = remember { { internalFractionState.floatValue } }
            val textProvider = remember(bubbleTextState) { { bubbleTextState.value } }
            FlowCutSliderValuePopup(
                sliderWidthPx = measuredWidthPx,
                thumbRadiusPx = thumbRadiusPx,
                fractionProvider = fractionProvider,
                textProvider = textProvider
            )
        }
    }
}

/**
 * Isolated floating overlay Popup for the active slider value pill.
 *
 * Uses a stationary fixed-bounds Popup window (0 WindowManager.updateViewLayout calls during drag)
 * and translates the white rounded pill horizontally on the GPU via [graphicsLayer], ensuring
 * crisp 60/90/120fps motion above all sibling controls, scroll containers, and bottom sheet chrome.
 */
@Composable
private fun FlowCutSliderValuePopup(
    sliderWidthPx: Int,
    thumbRadiusPx: Float,
    fractionProvider: () -> Float,
    textProvider: () -> String
) {
    val colors = FlowCutTheme.colors
    val density = LocalDensity.current
    val shadowPadPx = with(density) { BubbleShadowPadDp.roundToPx() }
    val gapPx = with(density) { BubbleGapAboveSliderDp.roundToPx() }
    val bubbleHeightPx = with(density) { BubbleHeightDp.roundToPx() }
    val defaultBubbleWidthPx = with(density) { BubbleMinWidthDp.roundToPx() }
    val popupHeightPx = bubbleHeightPx + shadowPadPx * 2
    val popupWidthDp = with(density) { (sliderWidthPx + shadowPadPx * 2).toDp() }
    val popupHeightDp = with(density) { popupHeightPx.toDp() }

    val anchorOffsetInPopupX = remember(shadowPadPx) { mutableIntStateOf(shadowPadPx) }
    val measuredBubbleWidthPx = remember(defaultBubbleWidthPx) { mutableIntStateOf(defaultBubbleWidthPx) }

    val positionProvider = remember(popupHeightPx, shadowPadPx, gapPx) {
        SliderBubblePopupPositionProvider(
            popupHeightPx = popupHeightPx,
            shadowPadPx = shadowPadPx,
            gapPx = gapPx,
            onAnchorOffsetComputed = { offset ->
                if (anchorOffsetInPopupX.intValue != offset) {
                    anchorOffsetInPopupX.intValue = offset
                }
            }
        )
    }

    Popup(
        popupPositionProvider = positionProvider,
        properties = OverlayBubblePopupProperties
    ) {
        Box(
            modifier = Modifier
                .width(popupWidthDp)
                .height(popupHeightDp)
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .onSizeChanged { size ->
                        if (size.width > 0 && measuredBubbleWidthPx.intValue != size.width) {
                            measuredBubbleWidthPx.intValue = size.width
                        }
                    }
                    .graphicsLayer {
                        val fraction = fractionProvider()
                        val trackStart = thumbRadiusPx
                        val trackEnd = (sliderWidthPx.toFloat() - thumbRadiusPx).coerceAtLeast(trackStart)
                        val thumbCenterX = trackStart + fraction * (trackEnd - trackStart)
                        val localBubbleX = FlowCutSliderMath.bubbleOffsetX(
                            thumbCenterX = thumbCenterX,
                            bubbleWidthPx = measuredBubbleWidthPx.intValue.toFloat(),
                            containerWidthPx = sliderWidthPx.toFloat()
                        )
                        translationX = anchorOffsetInPopupX.intValue + localBubbleX
                        translationY = shadowPadPx.toFloat()
                    }
                    .shadow(
                        elevation = 4.dp,
                        shape = BubbleShape,
                        ambientColor = BubbleAmbientShadowColor,
                        spotColor = BubbleSpotShadowColor
                    )
                    .background(colors.accent, BubbleShape)
                    .widthIn(min = BubbleMinWidthDp)
                    .height(BubbleHeightDp)
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                FlowCutSliderBubbleText(
                    textProvider = textProvider,
                    textColor = colors.onAccent
                )
            }
        }
    }
}

@Composable
private fun FlowCutSliderBubbleText(
    textProvider: () -> String,
    textColor: Color
) {
    Text(
        text = textProvider(),
        color = textColor,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        softWrap = false
    )
}
