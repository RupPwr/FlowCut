package com.flowcut.app.ui.timeline

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import com.flowcut.app.audio.WaveformService
import com.flowcut.app.audio.WaveformData
import com.flowcut.app.ui.media.ThumbnailService
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.edit.SetTimeMapCommand
import com.flowcut.app.core.feature.LanePainter
import com.flowcut.app.core.feature.PainterCtx
import com.flowcut.app.core.model.TransitionType
import com.flowcut.app.core.model.map
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlaybackController
import com.flowcut.app.core.playback.PlayheadReader
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.LayerTrackGroup
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.trackGroup
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.perf.QualityGovernor
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.editor.KeyframeOps
import com.flowcut.app.ui.FlowCutAccentEnd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * LRU cache for formatted ruler time strings to ensure zero allocations inside onDraw (Rule R10).
 */
private class TimeStringCache(private val maxEntries: Int = 200) {
    private val map = LinkedHashMap<Long, String>(maxEntries, 0.75f, true)

    fun get(second: Long): String {
        val cached = map[second]
        if (cached != null) return cached
        val m = second / 60
        val s = second % 60
        val str = "%d:%02d".format(m, s)
        if (map.size >= maxEntries) {
            val oldest = map.keys.firstOrNull()
            if (oldest != null) map.remove(oldest)
        }
        map[second] = str
        return str
    }
}

/**
 * Pre-allocated clip title cache ("Clip 1", "Clip 2"...) for zero allocations inside onDraw (Rule R10).
 */
private class ClipTitleCache(private val maxClips: Int = 100) {
    private val array = Array(maxClips) { "Clip ${it + 1}" }
    fun get(index: Int): String {
        return if (index in 0 until maxClips) array[index] else "Clip ${index + 1}"
    }
}

/**
 * Pre-allocated duration badge cache ("0:04.0", "0:22.1"...) for zero allocations inside onDraw (Rule R10).
 */
private class DurationBadgeCache(private val maxEntries: Int = 300) {
    private val map = LinkedHashMap<Long, String>(maxEntries, 0.75f, true)

    fun get(durationUs: Long): String {
        val tenths = (durationUs / 100_000L).coerceAtLeast(0L)
        val cached = map[tenths]
        if (cached != null) return cached
        val totalSec = tenths / 10L
        val d = tenths % 10L
        val m = totalSec / 60L
        val s = totalSec % 60L
        val str = "%d:%02d.%d".format(m, s, d)
        if (map.size >= maxEntries) {
            val oldest = map.keys.firstOrNull()
            if (oldest != null) map.remove(oldest)
        }
        map[tenths] = str
        return str
    }
}

/**
 * Constructs a rounded/flat rectangle path in-place for contiguous clip rendering (Section 8 & Rule R10).
 */
private fun buildClipCornerPath(
    path: Path,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    roundLeft: Boolean,
    roundRight: Boolean,
    radius: Float
) {
    path.reset()
    val width = right - left
    val height = bottom - top
    if (width <= 0f || height <= 0f) return
    val r = minOf(radius, width / 2f, height / 2f).coerceAtLeast(0f)
    val startX = if (roundLeft) left + r else left
    path.moveTo(startX, top)
    val endTopX = if (roundRight) right - r else right
    path.lineTo(endTopX, top)
    if (roundRight) {
        path.quadraticTo(right, top, right, top + r)
    }
    val endRightY = if (roundRight) bottom - r else bottom
    path.lineTo(right, endRightY)
    if (roundRight) {
        path.quadraticTo(right, bottom, right - r, bottom)
    }
    val endBottomX = if (roundLeft) left + r else left
    path.lineTo(endBottomX, bottom)
    if (roundLeft) {
        path.quadraticTo(left, bottom, left, bottom - r)
    }
    val endLeftY = if (roundLeft) top + r else top
    path.lineTo(left, endLeftY)
    if (roundLeft) {
        path.quadraticTo(left, top, left + r, top)
    }
    path.close()
}

/**
 * Builds a pentagonal/shield pin marker in-place pointing downward (Rule R10).
 * Total height = bodyHeight (26.dp) + tipHeight (5.dp) = 31.dp
 */
private fun buildPinPath(
    path: Path,
    anchorX: Float,
    top: Float,
    width: Float,
    bodyHeight: Float,
    tipHeight: Float,
    cornerRadius: Float
) {
    path.reset()
    val halfW = width / 2f
    val left = anchorX - halfW
    val right = anchorX + halfW
    val bodyBottom = top + bodyHeight
    val tipY = bodyBottom + tipHeight

    val r = cornerRadius.coerceAtMost(halfW)
    path.moveTo(left + r, top)
    path.lineTo(right - r, top)
    path.quadraticTo(right, top, right, top + r)
    path.lineTo(right, bodyBottom)
    path.lineTo(anchorX, tipY) // downward pointer tip
    path.lineTo(left, bodyBottom)
    path.lineTo(left, top + r)
    path.quadraticTo(left, top, left + r, top)
    path.close()
}

/**
 * Builds a rounded top cap for stacked multi-pins peeking vertically above the front pin (Rule R10).
 */
private fun buildStackedCapPath(
    path: Path,
    anchorX: Float,
    top: Float,
    height: Float,
    width: Float,
    cornerRadius: Float
) {
    path.reset()
    val halfW = width / 2f
    val left = anchorX - halfW
    val right = anchorX + halfW
    val bottom = top + height
    val r = cornerRadius.coerceAtMost(halfW)

    path.moveTo(left + r, top)
    path.lineTo(right - r, top)
    path.quadraticTo(right, top, right, top + r)
    path.lineTo(right, bottom)
    path.lineTo(left, bottom)
    path.lineTo(left, top + r)
    path.quadraticTo(left, top, left + r, top)
    path.close()
}


private inline fun DrawScope.clipRectOrPath(
    useRectClip: Boolean,
    rectLeft: Float,
    rectTop: Float,
    rectRight: Float,
    rectBottom: Float,
    path: Path,
    crossinline block: DrawScope.() -> Unit
) {
    if (useRectClip) {
        clipRect(left = rectLeft, top = rectTop, right = rectRight, bottom = rectBottom) {
            block()
        }
    } else {
        clipPath(path = path) {
            block()
        }
    }
}

/**
 * Draws a crisp inner rounded-rect border strictly inside `[left, top, right, bottom]` without
 * requiring a GPU `clipPath` stencil pass (Rule R10 zero allocation).
 */
private fun DrawScope.drawInsetRoundRectBorder(
    color: Color,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    cornerRadiusPx: Float,
    visibleStrokeWidthPx: Float,
    visibleStroke: Stroke
) {
    val w = right - left
    val h = bottom - top
    if (w <= 0.5f || h <= 0.5f) return
    if (w >= visibleStrokeWidthPx && h >= visibleStrokeWidthPx) {
        val halfInset = visibleStrokeWidthPx * 0.5f
        val innerR = (cornerRadiusPx - halfInset).coerceAtLeast(0f)
        drawRoundRect(
            color = color,
            topLeft = Offset(left + halfInset, top + halfInset),
            size = Size(w - visibleStrokeWidthPx, h - visibleStrokeWidthPx),
            cornerRadius = CornerRadius(innerR, innerR),
            style = visibleStroke
        )
    } else {
        drawRoundRect(
            color = color,
            topLeft = Offset(left, top),
            size = Size(w, h),
            cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
        )
    }
}

/**
 * Safely renders text on Canvas with softWrap and maxLines support (Bug 5).
 */
private fun DrawScope.drawTextSafeImpl(
    textMeasurer: TextMeasurer,
    text: String,
    x: Float,
    y: Float,
    style: TextStyle,
    maxLines: Int = 1,
    cache: TimelineTextLayoutCache? = null
) {
    if (size.width <= 4f || size.height <= 4f) return
    if (x >= size.width - 4f || y >= size.height - 4f) return
    if (x < -200f || y < -50f) return

    val textLayoutResult = if (cache != null) {
        cache.getOrMeasure(textMeasurer, text, style, maxLines)
    } else {
        textMeasurer.measure(
            text = text,
            style = style,
            constraints = Constraints(maxWidth = 1000),
            softWrap = (maxLines > 1),
            maxLines = maxLines
        )
    }
    if (x < 0f || y < 0f) {
        val shiftX = if (x < 0f) x else 0f
        val shiftY = if (y < 0f) y else 0f
        val posX = if (x < 0f) 0f else x
        val posY = if (y < 0f) 0f else y
        if (posX >= size.width - 4f || posY >= size.height - 4f) return
        translate(left = shiftX, top = shiftY) {
            drawText(
                textLayoutResult = textLayoutResult,
                topLeft = Offset(posX, posY)
            )
        }
    } else {
        drawText(
            textLayoutResult = textLayoutResult,
            topLeft = Offset(x, y)
        )
    }
}

private class ReusablePainterCtx(
    private val zoomState: TimelineZoomState,
    private val textMeasurer: TextMeasurer,
    private val textLayoutCache: TimelineTextLayoutCache
) : PainterCtx {
    override var snapshot: TimelineSnapshot = TimelineSnapshot.EMPTY
    override var halfWidthPx: Float = 0f
    override var offsetPx: Long = 0L
    override var pxPerUs: Double = 0.0
    override var leftMs: Long = 0L
    override var rightMs: Long = 0L
    override var density: Float = 1f
    var halfWidthInt: Int = 0
    var lanesTop: Float = 0f
    var drawScope: DrawScope? = null

    override fun timeMsToX(timeMs: Long): Float =
        zoomState.timeUsToX(msToUs(timeMs), offsetPx, halfWidthInt, pxPerUs)

    override fun timeUsToX(timeUs: Long): Float =
        zoomState.timeUsToX(timeUs, offsetPx, halfWidthInt, pxPerUs)

    override fun drawRect(x: Float, y: Float, width: Float, height: Float, colorArgb: Int) {
        drawScope?.drawRect(
            color = Color(colorArgb),
            topLeft = Offset(x, lanesTop + y),
            size = Size(width, height)
        )
    }

    override fun drawText(text: String, x: Float, y: Float, colorArgb: Int, fontSizeSp: Float) {
        val ds = drawScope ?: return
        val textY = lanesTop + y
        ds.drawTextSafeImpl(
            textMeasurer = textMeasurer,
            text = text,
            x = x,
            y = textY,
            style = textLayoutCache.getDynamicStyle(fontSizeSp, colorArgb),
            cache = textLayoutCache
        )
    }
}

private object TimelineCanvasPalette {
    val bgColor = Color(0xFF141414)
    val rulerMajorTickColor = Color(0xFF8E8E93)
    val rulerMidTickColor = Color(0xFF555558)
    val rulerMinorTickColor = Color(0xFF38383A)
    val clipBgColor = Color(0xFF2C3E50)
    val clipBorderColor = Color(0xFF34495E)
    val thumbPlaceholderBgColor = Color(0xFF1F242D)
    val thumbPlaceholderHighlightColor = Color(0x14FFFFFF)
    val thumbPlaceholderDividerColor = Color(0x18000000)
    val junctionBgColor = Color(0xFF297CE8)
    val junctionNoneColor = Color(0xFF1E1F26)
    val junctionSelectedColor = Color(0xFF297CE8)
    val junctionCharcoalBg = Color(0xFF1E1F26)
    val junctionActivePinkBg = Color(0xFF297CE8)
    val junctionDisabledBg = Color(0xFF141519)
    val junctionDisabledBorderColor = Color(0x38FFFFFF)
    val junctionDisabledIconColor = Color(0x45FFFFFF)
    val playheadColor = Color(0xFF297CE8)
    val whiteColor = Color.White
    val chevronColor = Color(0xFF141414)
    val junctionBoxBorderColor = Color(0x33000000)
    val slashColor = Color(0xFF141414)

    val colorTextWarmOrange = Color(0xFFF59E0B)
    val colorFilterCyan = Color(0xFF06B6D4)
    val colorEffectPurple = Color(0xFFA855F7)
    val colorMosaicAmber = Color(0xFFD97706)
    val colorStickerTeal = Color(0xFF2DD4BF)
    val colorStickerGreen = Color(0xFF4ADE80)
    val stackedCapBorderColor = Color(0x66000000)
    val rowBDividerColor = Color(0xCCFFFFFF)
    val colorPipAmberGold = Color(0xFFC8B84A)
    val colorPipExpandedBg = Color(0xFF1E232A)
    val colorYellowHandle = Color(0xFFEAB308)
    val pipGripColor = Color(0xFF141414)
    val colorPinkAddBtn = Color(0xFF297CE8)
    val colorCoverCardBg = Color(0xFF1E1E24)
    val colorSoundBarBg = Color(0xFF1F1F24)
    val rowBBadgeColor = Color(0xCC3E2723)

    val timeTextStyle = TextStyle(fontSize = 9.sp, color = Color(0xFF8E8E93))
    val clipLabelStyle = TextStyle(fontSize = 9.sp, color = Color(0x99FFFFFF))
    val revBadgeBgColor = Color(0xD91E88E5)
    val revBadgeTextStyle = TextStyle(fontSize = 8.sp, color = Color.White, fontWeight = FontWeight.Bold)
    val durationBadgeStyle = TextStyle(fontSize = 10.sp, color = Color.White, fontWeight = FontWeight.Bold)
    val rowBTextStyle = TextStyle(fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.SemiBold)
    val coverLabelStyle = TextStyle(fontSize = 9.5.sp, color = Color(0xCCFFFFFF), fontWeight = FontWeight.Medium)
    val soundLabelStyle = TextStyle(fontSize = 12.sp, color = Color(0xAAFFFFFF), fontWeight = FontWeight.Medium)
    val whiteColorFilter = ColorFilter.tint(Color.White)
    val mutedColorFilter = ColorFilter.tint(Color(0xFF8E8E93))
    val muteLabelStyle = TextStyle(
        fontSize = 7.8.sp,
        color = Color(0xCCFFFFFF),
        fontWeight = FontWeight.Normal,
        lineHeight = 9.2.sp,
        textAlign = TextAlign.Center
    )
    val muteBtnCardBg = Color(0xFF1C1D24)
    val muteBtnBorderColor = Color(0x33FFFFFF)

    val colorAudioCardBg = Color(0xFF8AB4F8)
    val colorAudioCardSelectedBg = Color(0xFF93C5FD)
    val colorAudioHandle = Color.White
    val colorAudioTrackBg = Color(0x14FFFFFF)
    val colorSoundWaveformTick = Color(0x66FFFFFF)
    val audioLabelStyle = TextStyle(fontSize = 11.sp, color = Color(0xFF0F172A), fontWeight = FontWeight.Bold)

    val keyframeInactiveFillColor = Color.White
    val keyframeInactiveStrokeColor = Color(0xCC0F172A)
    val keyframeActiveFillColor = FlowCutAccentEnd
    val keyframeActiveStrokeColor = Color.White
    val volumeKeyframeFillColor = Color(0xFF34D399)
    val volumeKeyframeActiveFillColor = Color(0xFFFBBF24)
    val snapGuideColor = Color(0xCCFFFFFF)
}

@Stable
private class TimelineCanvasStyle(
    density: Float,
    textMeasurer: TextMeasurer,
    val volumeUpPainter: VectorPainter,
    val volumeOffPainter: VectorPainter,
    val editPencilPainter: VectorPainter
) {
    val draggedGlowStroke = Stroke(width = 2.5f * density)

    val rulerHeightPx = TimelineHitTester.RULER_TOP_HEIGHT_DP * density
    val rowAPinsHeightPx = TimelineHitTester.ROW_A_PINS_HEIGHT_DP * density
    val rowATopPx = TimelineHitTester.ROW_A_TOP_DP * density
    val rowABottomPx = TimelineHitTester.ROW_A_BOTTOM_DP * density
    val rowABottomClosedPx = rowABottomPx
    val rowABottomOpenPx = rowABottomPx
    val pinHeightClosedPx = TimelineHitTester.PIN_HEIGHT_CLOSED_DP * density
    val pinHeightOpenPx = TimelineHitTester.PIN_HEIGHT_OPEN_DP * density

    val rowBTopPx = TimelineHitTester.ROW_B_TOP_DP * density
    val rowBBarHeightPx = TimelineHitTester.ROW_B_BAR_HEIGHT_DP * density
    val rowBBottomPx = TimelineHitTester.ROW_B_BOTTOM_DP * density

    val rowCTopPx = TimelineHitTester.ROW_C_TOP_DP * density
    val mainTrackHeightPx = TimelineHitTester.MAIN_TRACK_HEIGHT_DP * density
    val rowCBottomPx = TimelineHitTester.ROW_C_BOTTOM_DP * density

    val rowDTopPx = TimelineHitTester.ROW_D_TOP_DP * density
    val lowerRowHeightPx = TimelineHitTester.LOWER_ROW_HEIGHT_DP * density
    val lowerRowStepPx = TimelineHitTester.LOWER_ROW_STEP_DP * density
    val lower4RowsBottomPx = TimelineHitTester.LOWER_ZONE_BOTTOM_DP * density
    val pipCollapsedLineHeightPx = TimelineHitTester.ROW_D_PIP_COLLAPSED_LINE_HEIGHT_DP * density
    val pipCollapsedStepPx = TimelineHitTester.ROW_D_PIP_COLLAPSED_STEP_DP * density
    val pipExpandedLaneHeightPx = lowerRowHeightPx
    val pipExpandedLaneStepPx = lowerRowStepPx
    val pipExpandedTotalHeightPx = TimelineHitTester.ROW_D_PIP_EXPANDED_TOTAL_HEIGHT_DP * density
    val soundBarHeightPx = TimelineHitTester.ROW_E_SOUND_BAR_HEIGHT_DP * density

    val pinWidthPx = TimelineHitTester.PIN_WIDTH_DP * density
    val pinBodyHeightPx = 28.5f * density
    val pinTipHeightPx = 5.5f * density
    val pinHeightPx = TimelineHitTester.PIN_HEIGHT_DP * density
    val pinCornerRadiusPx = com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density
    val pinUnderlineStrokePx = 2.5f * density
    val connectorTickStroke = Stroke(width = 1.5f * density, cap = StrokeCap.Round)
    val pinIconStroke = Stroke(width = 1.8f * density, cap = StrokeCap.Round)
    val pinMosaicStroke = Stroke(width = 1.6f * density, cap = StrokeCap.Round)

    val cornerRadiusPx = com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density
    val selectionStroke = Stroke(width = 2.5f * density)
    val unselectedInnerStroke = Stroke(width = 2f * density)
    val unselectedVisibleBorderWidthPx = 1f * density
    val unselectedVisibleBorderStroke = Stroke(width = 1f * density)
    val pinSelectionInnerStroke = Stroke(width = 3f * density)
    val mainSelectionInnerStroke = Stroke(width = 4f * density)
    val mainSelVisibleBorderWidthPx = 2f * density
    val mainSelVisibleBorderStroke = Stroke(width = 2f * density)
    val pipSelectionInnerStroke = Stroke(width = 3f * density)
    val pipSelVisibleBorderWidthPx = 1.5f * density
    val pipSelVisibleBorderStroke = Stroke(width = 1.5f * density)
    val audioSelectionInnerStroke = Stroke(width = 4f * density)
    val audioSelVisibleBorderWidthPx = 2f * density
    val audioSelVisibleBorderStroke = Stroke(width = 2f * density)
    val mainClipWaveStroke = Stroke(width = 1.2f * density, cap = StrokeCap.Round)
    val collapsedWaveStroke = Stroke(width = 1.5f * density, cap = StrokeCap.Round)
    val pipLineCornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
    val soundBarCornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
    val playheadStrokeWidth = 2.5f * density

    val junctionBadgeSizePx = TimelineHitTester.JUNCTION_BOX_SIZE_DP * density
    val junctionHalfBoxPx = junctionBadgeSizePx / 2f
    val junctionHandleClearancePx = TimelineHitTester.JUNCTION_HANDLE_CLEARANCE_DP * density
    val junctionMinSpacingPx = junctionBadgeSizePx + (TimelineHitTester.JUNCTION_MIN_GAP_DP * density)
    val junctionCornerRadius = CornerRadius(
        com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density,
        com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density
    )
    val junctionBoxSize = Size(junctionBadgeSizePx, junctionBadgeSizePx)
    val junctionBoxBorderStroke = Stroke(width = 1f * density)
    val junctionSelectedBorderStroke = Stroke(width = 2f * density)
    val slashStrokeWidthPx = 1.6f * density
    val slashInsetPx = 5f * density

    val chevronStroke = Stroke(width = 2f * density, cap = StrokeCap.Round)
    val handleCornerRadiusPx = com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density
    val handleWidthPx = TimelineHitTester.TRIM_HANDLE_WIDTH_DP * density
    val handleHeightPx = TimelineHitTester.TRIM_HANDLE_HEIGHT_DP * density
    val chevronHalfWPx = 2.5f * density
    val chevronHalfHPx = 6f * density

    val pinStickerBorderStroke = Stroke(width = 1.4f * density)
    val pinSmileStroke = Stroke(width = 1.4f * density, cap = StrokeCap.Round)
    val pipHandleWidthPx = TimelineHitTester.PIP_HANDLE_WIDTH_DP * density
    val pipGripStroke = Stroke(width = 1.5f * density, cap = StrokeCap.Round)

    val rulerLabelWidth5Px = textMeasurer.measure(
        text = "88:88",
        style = TimelineCanvasPalette.timeTextStyle,
        constraints = Constraints(maxWidth = 1000),
        maxLines = 1
    ).size.width.toFloat()
    val rulerLabelWidth6Px = textMeasurer.measure(
        text = "888:88",
        style = TimelineCanvasPalette.timeTextStyle,
        constraints = Constraints(maxWidth = 1000),
        maxLines = 1
    ).size.width.toFloat()
    val rulerMinMinorTickSpacingPx = TimeRulerMath.MIN_MINOR_TICK_SPACING_DP * density
    val rowBChevronStroke = Stroke(width = 1.5f * density, cap = StrokeCap.Round)
    val muteIconSize = Size(18f * density, 18f * density)
    val editPencilIconSize = Size(10f * density, 10f * density)
    val addBtnRadiusPx = 6f * density
    val addPlusStroke = Stroke(width = 2.2f * density, cap = StrokeCap.Round)
    val keyframeDiamondStroke = Stroke(width = 1.2f * density)
    val keyframeGlowStroke = Stroke(width = 2.0f * density)
    val snapGuideStrokeWidth = 1.2f * density
    val snapGuideDash = PathEffect.dashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    val badgeCornerRadius3dp = CornerRadius(3f * density, 3f * density)
    val pencilBadgeCornerRadius = CornerRadius(3.5f * density, 3.5f * density)
}

@Stable
private class TimelineCanvasPaths(
    zoomState: TimelineZoomState,
    textMeasurer: TextMeasurer
) {
    val textLayoutCache = TimelineTextLayoutCache(maxEntriesPerStyle = 96)
    val clipMapCache = TimelineClipMapCache()
    val clipNaturalDurationCache = mutableMapOf<String, Long>()
    val pinScratchIndices = IntArray(256)
    val pinScratchAnchors = FloatArray(256)
    val reusablePainterCtx = ReusablePainterCtx(zoomState, textMeasurer, textLayoutCache)
    val timeStringCache = TimeStringCache(maxEntries = 200)
    val clipTitleCache = ClipTitleCache(maxClips = 100)
    val durationBadgeCache = DurationBadgeCache(maxEntries = 300)

    val junctionBowtiePath = Path()
    val clipPath = Path()
    val selectionPath = Path()
    val leftHandlePath = Path()
    val rightHandlePath = Path()
    val leftChevronPath = Path()
    val rightChevronPath = Path()
    val muteBtnCardPath = Path()

    val pinPath = Path()
    val pinOutlinePath = Path()
    val stackedCapPath = Path()
    val connectorTickPath = Path()
    val pinSmilePath = Path()
    val pinTPath = Path()

    val rowBBarPath = Path()
    val rowBLeftHandlePath = Path()
    val rowBRightHandlePath = Path()
    val rowBLeftChevronPath = Path()
    val rowBRightChevronPath = Path()
    val rowBBadgePath = Path()

    val coverCardPath = Path()
    val coverLandscapePath = Path()
    val addBtnPath = Path()
    val addPlusPath = Path()

    val pipThinLinePath = Path()
    val pipLaneCardPath = Path()
    val pipSelectionPath = Path()
    val pipLeftHandlePath = Path()
    val pipRightHandlePath = Path()
    val pipBadgePath = Path()

    val audioCardPath = Path()
    val audioFadePath = Path()
    val audioLeftHandlePath = Path()
    val audioRightHandlePath = Path()

    val soundBarPath = Path()
    val waveformScratchPath = Path()
    val rulerMajorDotAndroidPath = android.graphics.Path()
    val rulerMajorDotComposePath = rulerMajorDotAndroidPath.asComposePath()
    val rulerMidDotAndroidPath = android.graphics.Path()
    val rulerMidDotComposePath = rulerMidDotAndroidPath.asComposePath()
    val rulerMinorDotAndroidPath = android.graphics.Path()
    val rulerMinorDotComposePath = rulerMinorDotAndroidPath.asComposePath()
    val activeAudioWaveScratch = arrayOfNulls<WaveformData>(40)
    val activeAudioStartUsScratch = LongArray(40)
    val activeAudioEndUsScratch = LongArray(40)
    val activeAudioSourceInScratch = LongArray(40)
    val activeAudioSpeedScratch = DoubleArray(40)
    val keyframeDiamondPath = Path()

    fun DrawScope.drawTextSafe(
        textMeasurer: TextMeasurer,
        text: String,
        x: Float,
        y: Float,
        style: TextStyle,
        maxLines: Int = 1
    ) {
        drawTextSafeImpl(
            textMeasurer = textMeasurer,
            text = text,
            x = x,
            y = y,
            style = style,
            maxLines = maxLines,
            cache = textLayoutCache
        )
    }
}

@Stable
private class TimelineLiveDragState {
    val draggedOverlayId = mutableStateOf<String?>(null)
    val draggedKeyframeItemId = mutableStateOf<String?>(null)
    val draggedKeyframeIndex = mutableIntStateOf(-1)
    val draggedKeyframeOffsetUs = mutableStateOf<Long?>(null)
    val activeTrimPlayheadUs = mutableLongStateOf(Long.MIN_VALUE)
    val liveTrimOverlayId = mutableStateOf<String?>(null)
    val liveTrimOverlayStartUs = mutableLongStateOf(0L)
    val liveTrimOverlayEndUs = mutableLongStateOf(0L)
    val liveMoveOverlayId = mutableStateOf<String?>(null)
    val liveMoveOverlayStartUs = mutableLongStateOf(0L)
    val liveMoveOverlayEndUs = mutableLongStateOf(0L)
    val liveMoveOverlayLaneIndex = mutableIntStateOf(0)
    val isOverlayTrimPanning = mutableStateOf(false)
    val activeSnapGuideUs = mutableLongStateOf(Long.MIN_VALUE)
}

private fun DrawScope.drawKeyframeDiamonds(
    item: OverlayItem,
    barCenterY: Float,
    alpha: Float,
    offsetPx: Long,
    halfWidthInt: Int,
    pxPerUs: Double,
    tUs: Long,
    canvasWidth: Float,
    zoomState: TimelineZoomState,
    density: Float,
    style: TimelineCanvasStyle,
    paths: TimelineCanvasPaths,
    dragState: TimelineLiveDragState,
    itemStartUs: Long = item.startUs,
    itemEndUs: Long = item.endUs,
    playheadUs: Long = tUs
) {
    val kfList = item.keyframes
    if (kfList.isEmpty()) return

    val draggedItemId = dragState.draggedKeyframeItemId.value
    val draggedIdx = dragState.draggedKeyframeIndex.intValue
    val draggedOffUs = dragState.draggedKeyframeOffsetUs.value
    val activeIdx = if (draggedItemId == item.id && draggedOffUs != null) {
        if (draggedIdx in kfList.indices) draggedIdx
        else KeyframeOps.findClosestIndex(kfList, draggedOffUs, toleranceUs = Long.MAX_VALUE)
    } else {
        KeyframeOps.findClosestIndex(kfList, playheadUs - itemStartUs, EditorViewModel.KEYFRAME_MATCH_TOLERANCE_US)
    }

    for (k in kfList.indices) {
        val effectiveOffsetUs = if (draggedItemId == item.id && draggedOffUs != null && k == activeIdx) {
            draggedOffUs
        } else {
            kfList[k].offsetUs
        }
        val kfTimeUs = itemStartUs + effectiveOffsetUs
        if (kfTimeUs < itemStartUs || kfTimeUs > itemEndUs) continue
        val kfX = zoomState.timeUsToX(kfTimeUs, offsetPx, halfWidthInt, pxPerUs)
        if (kfX >= -20f && kfX <= canvasWidth + 20f) {
            val isActive = (k == activeIdx)
            val diamondRadius = (if (isActive) 5.0f else 3.8f) * density
            paths.keyframeDiamondPath.reset()
            paths.keyframeDiamondPath.moveTo(kfX, barCenterY - diamondRadius)
            paths.keyframeDiamondPath.lineTo(kfX + diamondRadius, barCenterY)
            paths.keyframeDiamondPath.lineTo(kfX, barCenterY + diamondRadius)
            paths.keyframeDiamondPath.lineTo(kfX - diamondRadius, barCenterY)
            paths.keyframeDiamondPath.close()

            val baseFill = if (isActive) TimelineCanvasPalette.keyframeActiveFillColor else TimelineCanvasPalette.keyframeInactiveFillColor
            val baseStroke = if (isActive) TimelineCanvasPalette.keyframeActiveStrokeColor else TimelineCanvasPalette.keyframeInactiveStrokeColor
            val fill = if (alpha < 1f) baseFill.copy(alpha = alpha) else baseFill
            val stroke = if (alpha < 1f) baseStroke.copy(alpha = alpha) else baseStroke

            drawPath(path = paths.keyframeDiamondPath, color = fill)
            drawPath(
                path = paths.keyframeDiamondPath,
                color = stroke,
                style = if (isActive) style.keyframeGlowStroke else style.keyframeDiamondStroke
            )
        }
    }
}

/**
 * TimelineCanvas Composable — VideoGuru / CapCut Reference Architecture:
 * - Row A: Top Pins Row for Text & Stickers
 * - Row B: Dynamic Selected Text / Sticker Bar
 * - Row C: Main Video Track with Left Cover Box & Right Pink "+" Button
 * - Row D: 4-Lane PIP Area (Thin Lines in S0/S3/S4 vs Expanded 4 Thumbnail Lanes in S1/S2)
 * - Row E: Sound collection bar
 *
 * Strictly Enforces Rule R10: Zero heap allocations inside onDraw.
 */
@Composable
fun TimelineCanvas(
    holder: SnapshotHolder,
    playhead: PlayheadReader,
    controller: PlaybackController,
    zoomState: TimelineZoomState,
    frameTick: MutableLongState,
    selection: TimelineSelection = TimelineSelection.None,
    focusMode: TimelineFocusState = TimelineFocusState.S0_NONE,
    overlayItems: List<OverlayItem> = emptyList(),
    lanePainters: Map<String, LanePainter> = emptyMap(),
    isLoaderActive: Boolean = false,
    onSelect: (TimelineSelection) -> Unit = {},
    onLongPress: (TimelineSelection) -> Unit = {},
    onWakeFrameDriver: () -> Unit = {},
    onCommitTrim: (clipIndex: Int, newInUs: Long, newOutUs: Long, newDurationMs: Long) -> Unit = { _, _, _, _ -> },
    onCommitOverlayTrim: (itemId: String, newStartUs: Long, newEndUs: Long) -> Unit = { _, _, _ -> },
    onLiveOverlayTrim: (itemId: String, newStartUs: Long, newEndUs: Long) -> Unit = { _, _, _ -> },
    onCancelOverlayTrim: () -> Unit = {},
    onOverlayTrimHandleTap: (overlayId: String, isRightHandle: Boolean, tapOffset: Offset) -> Unit = { _, _, _ -> },
    onCommitOverlayMove: (itemId: String, newLaneIndex: Int, newStartUs: Long, newEndUs: Long) -> Unit = { _, _, _, _ -> },
    onLiveOverlayMove: (itemId: String, newLaneIndex: Int, newStartUs: Long, newEndUs: Long) -> Unit = { _, _, _, _ -> },
    onLiveMoveKeyframe: (itemId: String, keyframeIndex: Int, newOffsetUs: Long) -> Unit = { _, _, _ -> },
    onCommitMoveKeyframe: (itemId: String, keyframeIndex: Int, newOffsetUs: Long) -> Unit = { _, _, _ -> },
    onKeyframeSeek: (timeUs: Long) -> Unit = {},
    onTrimPreview: (trimPreviewTimeUs: Long) -> Unit = {},
    getClipNaturalDurationUs: (clipIndex: Int) -> Long = { index ->
        val c = holder.current.project.clips.getOrNull(index)
        c?.timeMap?.outUs ?: c?.durationMs?.let { msToUs(it) } ?: 0L
    },
    isMainTrackMuted: Boolean = false,
    onToggleTrackMute: () -> Unit = {},
    onToast: (String) -> Unit = {},
    customCoverBitmap: ImageBitmap? = null,
    onScrollingStateChanged: (Boolean) -> Unit = {},
    onThumbnailGeneratingChanged: (Boolean) -> Unit = {},
    onWaveformGeneratingChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current.density
    val fontScale = LocalDensity.current.fontScale
    val textMeasurer = rememberTextMeasurer(cacheSize = 200)
    val volumeUpPainter = rememberVectorPainter(Icons.AutoMirrored.Filled.VolumeUp)
    val volumeOffPainter = rememberVectorPainter(Icons.AutoMirrored.Filled.VolumeOff)
    val editPencilPainter = rememberVectorPainter(Icons.Default.Edit)
    val style = remember(density, fontScale, textMeasurer, volumeUpPainter, volumeOffPainter, editPencilPainter) {
        TimelineCanvasStyle(
            density = density,
            textMeasurer = textMeasurer,
            volumeUpPainter = volumeUpPainter,
            volumeOffPainter = volumeOffPainter,
            editPencilPainter = editPencilPainter
        )
    }
    val paths = remember(zoomState, textMeasurer) { TimelineCanvasPaths(zoomState, textMeasurer) }
    val dragState = remember { TimelineLiveDragState() }
    val coroutineScope = rememberCoroutineScope()
    val hapticFeedback = LocalHapticFeedback.current

    val currentSelection by rememberUpdatedState(selection)
    val currentFocusMode by rememberUpdatedState(focusMode)
    val currentOverlayItems by rememberUpdatedState(overlayItems)
    val overlayIndex by remember(overlayItems) {
        derivedStateOf { TimelineOverlayIndex.build(overlayItems) }
    }
    val currentOverlayIndex by rememberUpdatedState(overlayIndex)

    val isUpperPinTarget = TimelineHitTester.isUpperPinLayerSelected(focusMode)

    val rowCPushProgress by animateFloatAsState(
        targetValue = if (isUpperPinTarget) 1f else 0f,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "rowCPushProgress"
    )
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val currentOnCommitTrim by rememberUpdatedState(onCommitTrim)
    val currentOnCommitOverlayTrim by rememberUpdatedState(onCommitOverlayTrim)
    val currentOnLiveOverlayTrim by rememberUpdatedState(onLiveOverlayTrim)
    val currentOnCancelOverlayTrim by rememberUpdatedState(onCancelOverlayTrim)
    val currentOnOverlayTrimHandleTap by rememberUpdatedState(onOverlayTrimHandleTap)
    val currentOnCommitOverlayMove by rememberUpdatedState(onCommitOverlayMove)
    val currentOnLiveOverlayMove by rememberUpdatedState(onLiveOverlayMove)
    val currentOnLiveMoveKeyframe by rememberUpdatedState(onLiveMoveKeyframe)
    val currentOnCommitMoveKeyframe by rememberUpdatedState(onCommitMoveKeyframe)
    val currentOnKeyframeSeek by rememberUpdatedState(onKeyframeSeek)
    val currentOnTrimPreview by rememberUpdatedState(onTrimPreview)
    val currentGetClipNaturalDurationUs by rememberUpdatedState(getClipNaturalDurationUs)
    val currentOnWakeFrameDriver by rememberUpdatedState(onWakeFrameDriver)
    val currentIsMainTrackMuted by rememberUpdatedState(isMainTrackMuted)
    val currentOnToggleTrackMute by rememberUpdatedState(onToggleTrackMute)
    val currentOnToast by rememberUpdatedState(onToast)
    val currentCustomCoverBitmap by rememberUpdatedState(customCoverBitmap)
    val currentIsLoaderActive by rememberUpdatedState(isLoaderActive)
    val currentOnScrollingStateChanged by rememberUpdatedState(onScrollingStateChanged)
    val currentOnThumbnailGeneratingChanged by rememberUpdatedState(onThumbnailGeneratingChanged)
    val currentOnWaveformGeneratingChanged by rememberUpdatedState(onWaveformGeneratingChanged)

    // Unified Main-Track ThumbnailService Plan for PIP Layers (max 3 for largest PIP, 1–2 for smaller PIPs,
    // 1 for IMAGE PIPs). Uses pre-bucketed overlayIndex.pipItems so unrelated text/effect/sticker mutations are O(1).
    val pipThumbnailPlan by remember(overlayItems) {
        derivedStateOf {
            val sourcePipItems = overlayIndex.pipItems
            if (sourcePipItems.isEmpty()) {
                emptyList<ThumbnailService.TileRequest>()
            } else {
                var maxPipDurUs = 0L
                val pipItems = ArrayList<OverlayItem>(sourcePipItems.size)
                for (i in sourcePipItems.indices) {
                    val item = sourcePipItems[i]
                    if (item.mediaPath.isNotEmpty()) {
                        pipItems.add(item)
                        val durUs = (item.endUs - item.startUs).coerceAtLeast(0L)
                        if (durUs > maxPipDurUs) maxPipDurUs = durUs
                    }
                }
                if (pipItems.isEmpty()) {
                    emptyList()
                } else {
                    // Prioritize longest PIP layers first; enqueue slot 0 of every PIP first so each bar gets
                    // an immediate crisp thumbnail before filling secondary keyframes (slots 1..2).
                    pipItems.sortByDescending { (it.endUs - it.startUs).coerceAtLeast(0L) }
                    val perItemTimestamps = ArrayList<LongArray>(pipItems.size)
                    for (i in pipItems.indices) {
                        val item = pipItems[i]
                        perItemTimestamps.add(
                            com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.planPipThumbnailTimestampsUs(
                                pipDurationUs = (item.endUs - item.startUs).coerceAtLeast(0L),
                                maxPipDurationUs = maxPipDurUs,
                                sourceInUs = item.sourceInUs,
                                naturalDurationUs = item.naturalDurationUs,
                                speed = item.speed,
                                isImage = (item.type == LayerType.IMAGE)
                            )
                        )
                    }
                    val planned = ArrayList<ThumbnailService.TileRequest>(pipItems.size * 2)
                    val seenPipKeys = HashSet<String>(pipItems.size * 4)
                    for (slotIdx in 0 until com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.MAX_PIP_THUMBNAILS) {
                        for (i in pipItems.indices) {
                            val tsArr = perItemTimestamps[i]
                            if (slotIdx >= tsArr.size) continue
                            val req = ThumbnailService.TileRequest.exact(pipItems[i].mediaPath, tsArr[slotIdx])
                            if (seenPipKeys.add(req.key)) {
                                planned.add(req)
                            }
                        }
                    }
                    planned
                }
            }
        }
    }
    val currentPipThumbnailPlan by rememberUpdatedState(pipThumbnailPlan)

    val context = LocalContext.current
    val scrollSpeedPxPerSecRef = remember { FloatArray(1) }
    val thumbnailService = remember(context, coroutineScope) {
        ThumbnailService.getOrCreateShared(context, coroutineScope)
    }
    val waveformService = remember(context, coroutineScope) { WaveformService(context, coroutineScope) }

    val viewportWidthRef = remember { FloatArray(1) }
    // Draw-phase-only invalidation tick for timeline filmstrip, PIP thumbnails, and waveforms.
    // Invalidates ONLY the Timeline Canvas draw phase without waking PreviewRenderer's OpenGL loop.
    val thumbDrawTick = remember { mutableLongStateOf(0L) }

    DisposableEffect(thumbnailService, waveformService) {
        val prevThrottle = thumbnailService.throttleMode
        thumbnailService.throttleMode = {
            val m1 = playhead.mode
            val m2 = controller.playhead.mode
            com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.resolveThrottleMode(
                isFlinging = (m1 == PlayMode.FLINGING || m2 == PlayMode.FLINGING),
                isScrubbing = (m1 == PlayMode.SCRUBBING || m2 == PlayMode.SCRUBBING),
                isPlaying = (m1 == PlayMode.PLAYING || m2 == PlayMode.PLAYING),
                scrollSpeedPxPerSec = scrollSpeedPxPerSecRef[0],
                backgroundWorkDeferred = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork(),
                profile = ThumbnailService.activeProfile,
                isExplicitlyPaused = thumbnailService.isProcessingPaused(),
                hasActiveVideoOverlays = currentOverlayIndex.hasVideoPipItems
            )
        }
        thumbnailService.onVisualChanged = {
            thumbDrawTick.longValue++
        }
        thumbnailService.onGeneratingChanged = { isGen ->
            currentOnThumbnailGeneratingChanged(isGen)
        }
        waveformService.onGeneratingChanged = { isGen ->
            currentOnWaveformGeneratingChanged(isGen)
        }
        thumbnailService.notifyThrottleStateChanged()
        onDispose {
            thumbnailService.throttleMode = prevThrottle
            thumbnailService.onVisualChanged = null
            thumbnailService.onGeneratingChanged = null
            waveformService.onGeneratingChanged = null
        }
    }

    // Waveform collection for all media paths (Clips + Audio Overlays + Video Overlays)
    val allWaveformPaths by remember(holder.current.project.clips, overlayItems) {
        derivedStateOf {
            val paths = mutableListOf<String>()
            for (c in holder.current.project.clips) {
                if (c.path.isNotEmpty()) paths.add(c.path)
            }
            for (a in overlayIndex.audioItems) {
                if (a.mediaPath.isNotEmpty()) paths.add(a.mediaPath)
            }
            for (p in overlayIndex.pipItems) {
                if (p.type == LayerType.VIDEO && p.mediaPath.isNotEmpty()) paths.add(p.mediaPath)
            }
            paths.distinct()
        }
    }

    LaunchedEffect(allWaveformPaths) {
        waveformService.ensure(allWaveformPaths) {
            thumbDrawTick.longValue++
        }
    }

    // Main-Track 10-Second Segment Filmstrip Scheduler (Rule R3 & R10 compliant: zero recompositions,
    // strict 10-second cadence without zoom-driven duplicates, visible/playhead-first priority,
    // and background batch generation across all remaining clip segments)
    LaunchedEffect(thumbnailService, holder, density) {
        withContext(Dispatchers.Default) {
        var lastSnapVersion = Long.MIN_VALUE
        var lastPlayheadBucket = Long.MIN_VALUE
        var lastWidthBucket = -1
        var lastZoomBucket = Int.MIN_VALUE
        var lastPipExpanded = false
        var lastPipPlan: List<ThumbnailService.TileRequest>? = null
        var lastDeferred = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()
        var lastMode = playhead.mode
        var lastSampleTimeMs = android.os.SystemClock.uptimeMillis()
        var lastSampleTUs = playhead.timeUs
        var scrollDir = 0
        var idleCycles = 0
        var lastRequestBatchMs = 0L
        val msPerSecond = java.util.concurrent.TimeUnit.SECONDS.toMillis(1L).toDouble()
        val segmentStepUs = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.SEGMENT_DURATION_US

        class PrioritizedReq(val sortKey: Long, val req: ThumbnailService.TileRequest)
        val visibleBand = ArrayList<PrioritizedReq>(32)
        val nearBand = ArrayList<PrioritizedReq>(32)
        val backgroundBand = ArrayList<PrioritizedReq>(96)
        val seenKeys = HashSet<String>(128)
        val activeClipPaths = HashSet<String>(16)

        while (isActive) {
            val mode = playhead.mode
            val deferredNow = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()
            if (mode != lastMode || (lastDeferred && !deferredNow)) {
                thumbnailService.notifyThrottleStateChanged()
            }
            lastDeferred = deferredNow
            if (lastMode == PlayMode.FLINGING && mode != PlayMode.FLINGING) {
                withContext(Dispatchers.Main) {
                    currentOnScrollingStateChanged(false)
                }
            }

            val snap = holder.current
            val tUs = playhead.timeUs
            val pxPerUs = zoomState.pxPerUs(density)

            // Measure live scroll velocity & direction for adaptive throttling and directional lookahead
            val nowMs = android.os.SystemClock.uptimeMillis()
            val dtSec = ((nowMs - lastSampleTimeMs).coerceAtLeast(1L)).toDouble() / msPerSecond
            val deltaTUs = tUs - lastSampleTUs
            if (mode == PlayMode.PAUSED) {
                scrollSpeedPxPerSecRef[0] = 0f
                scrollDir = 0
            } else {
                val instSpeed = ((abs(deltaTUs).toDouble() * pxPerUs) / dtSec).toFloat()
                scrollSpeedPxPerSecRef[0] = (scrollSpeedPxPerSecRef[0] * 0.45f) + (instSpeed * 0.55f)
                if (deltaTUs > 0L) {
                    scrollDir = 1
                } else if (deltaTUs < 0L) {
                    scrollDir = -1
                }
            }
            lastSampleTimeMs = nowMs
            lastSampleTUs = tUs

            val widthPx = viewportWidthRef[0]
            val widthBucket = (widthPx / 32f).toInt()
            val zoomBucket = (kotlin.math.ln(zoomState.dpPerSecond.coerceAtLeast(0.1)) * 16.0).toInt()
            val playheadBucket = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computePlayheadScrollBucket(
                playheadUs = tUs,
                cellStepUs = segmentStepUs
            )

            val focusNow = currentFocusMode
            val pipExpandedNow = focusNow is TimelineFocusState.S1_PIP_GROUP || focusNow is TimelineFocusState.S2_PIP_ITEM
            val pipPlanNow = currentPipThumbnailPlan
            val isActivelyMoving = (mode == PlayMode.SCRUBBING || mode == PlayMode.FLINGING || mode == PlayMode.PLAYING)
            val justSettled = (lastMode == PlayMode.SCRUBBING || lastMode == PlayMode.FLINGING || lastMode == PlayMode.PLAYING) &&
                mode == PlayMode.PAUSED
            val stateChanged = snap.version != lastSnapVersion ||
                playheadBucket != lastPlayheadBucket ||
                widthBucket != lastWidthBucket ||
                zoomBucket != lastZoomBucket ||
                pipExpandedNow != lastPipExpanded ||
                pipPlanNow !== lastPipPlan
            val isFastFling = scrollSpeedPxPerSecRef[0] >= TimelineAdaptivePolicy.FAST_FLING_PX_PER_SEC
            val reqDebounceMs = TimelineAdaptivePolicy.thumbnailRequestDebounceMs(
                tier = com.flowcut.app.ui.media.ThumbnailService.activeProfile.tier,
                governorLevel = QualityGovernor.latestLevel,
                playMode = mode,
                isFastFling = isFastFling
            )
            val snapshotChangedNow = (snap.version != lastSnapVersion)
            val debounceElapsed = reqDebounceMs <= 0L ||
                snapshotChangedNow ||
                justSettled ||
                !isActivelyMoving ||
                (nowMs - lastRequestBatchMs >= reqDebounceMs)

            if ((stateChanged || justSettled) && debounceElapsed) {
                lastRequestBatchMs = nowMs
                val snapshotChanged = (snap.version != lastSnapVersion)
                lastSnapVersion = snap.version
                lastPlayheadBucket = playheadBucket
                lastWidthBucket = widthBucket
                lastZoomBucket = zoomBucket
                lastPipExpanded = pipExpandedNow
                lastPipPlan = pipPlanNow

                val nClips = snap.main.n
                if (nClips > 0) {
                    val effectiveWidthPx = if (widthPx > 10f) widthPx else (440f * density)
                    val effectiveHalfW = effectiveWidthPx / 2f
                    val effectiveHalfWInt = effectiveHalfW.toInt()
                    val offsetPx = (tUs * pxPerUs).roundToLong()
                    val fixedTileW = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeFixedTileWidthPx(
                        TimelineHitTester.MAIN_CLIP_HEIGHT_DP * density
                    )
                    val nearLeftPx = if (scrollDir < 0) -effectiveWidthPx * 1.5f else -effectiveWidthPx * 0.75f
                    val nearRightPx = if (scrollDir >= 0) effectiveWidthPx * 2.5f else effectiveWidthPx * 1.75f

                    val isActivelyTrimming = dragState.activeTrimPlayheadUs.longValue != Long.MIN_VALUE || dragState.liveTrimOverlayId.value != null
                    val includeBackgroundBatches = !isActivelyTrimming && (mode == PlayMode.PAUSED || snapshotChanged || justSettled)

                    visibleBand.clear()
                    nearBand.clear()
                    backgroundBand.clear()
                    seenKeys.clear()
                    activeClipPaths.clear()

                    for (k in 0 until nClips) {
                        val clipStartUs = msToUs(snap.main.startMs[k])
                        val clipEndUs = msToUs(snap.main.endMs[k])
                        val clipDurationUs = (clipEndUs - clipStartUs).coerceAtLeast(0L)
                        if (clipDurationUs <= 0L) continue

                        val clipObj = snap.project.clips.getOrNull(k) ?: continue
                        if (clipObj.path.isEmpty()) continue
                        activeClipPaths.add(clipObj.path)
                        val clipMap = clipObj.map()
                        val safeClipOutUs = if (clipMap.outUs > clipMap.inUs) {
                            clipMap.outUs
                        } else {
                            clipMap.inUs + clipDurationUs
                        }
                        val segCount = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentCount(
                            clipInUs = clipMap.inUs,
                            clipOutUs = safeClipOutUs,
                            isStill = clipObj.isStill,
                            speedNum = clipMap.speedNum
                        )
                        if (segCount <= 0) continue

                        val clipLeftX = zoomState.timeUsToX(clipStartUs, offsetPx, effectiveHalfWInt, pxPerUs)
                        val clipRightX = zoomState.timeUsToX(clipEndUs, offsetPx, effectiveHalfWInt, pxPerUs)
                        val safeSpeedNum = clipMap.speedNum.coerceAtLeast(1).toLong()
                        val safeSpeedDen = clipMap.speedDen.coerceAtLeast(1).toLong()

                        // 1. Exact fixed-size tile slots visible across the ENTIRE viewport (source-anchored 10s grid
                        //    so Split / Left-Trim reuses 100% of already-cached thumbnails without regenerating)
                        if (clipRightX > 0f && clipLeftX < effectiveWidthPx) {
                            val visSlot0 = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotStart(
                                clipLeftX = clipLeftX,
                                viewportLeftX = 0f,
                                tileWidthPx = fixedTileW
                            )
                            val visSlot1 = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotEnd(
                                clipLeftX = clipLeftX,
                                clipRightX = clipRightX,
                                viewportRightX = effectiveWidthPx,
                                tileWidthPx = fixedTileW
                            )
                            for (slotIdx in visSlot0..visSlot1) {
                                val sampleUs = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeSourceAnchoredSlotSampleUs(
                                    slotIndex = slotIdx,
                                    tileWidthPx = fixedTileW,
                                    pxPerUs = pxPerUs,
                                    clipInUs = clipMap.inUs,
                                    clipOutUs = safeClipOutUs,
                                    speedNum = clipMap.speedNum,
                                    speedDen = clipMap.speedDen,
                                    isStill = clipObj.isStill
                                )
                                val req = ThumbnailService.TileRequest.exact(clipObj.path, sampleUs)
                                if (!seenKeys.add(req.key)) continue

                                val slotLocalUs = ((slotIdx.toDouble() * fixedTileW.toDouble()) / pxPerUs).toLong().coerceAtLeast(0L)
                                val distToPlayheadUs = abs((clipStartUs + slotLocalUs) - tUs)
                                visibleBand.add(PrioritizedReq(distToPlayheadUs, req))
                            }
                        }

                        val isFastScrollNow = (mode == PlayMode.FLINGING || isFastFling)

                        // 2. Near-viewport directional lookahead (skipped during rapid fling so only visible slots queue)
                        if (!isFastScrollNow && clipRightX > nearLeftPx && clipLeftX < nearRightPx) {
                            val nearSlot0 = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotStart(
                                clipLeftX = clipLeftX,
                                viewportLeftX = nearLeftPx,
                                tileWidthPx = fixedTileW
                            )
                            val nearSlot1 = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotEnd(
                                clipLeftX = clipLeftX,
                                clipRightX = clipRightX,
                                viewportRightX = nearRightPx,
                                tileWidthPx = fixedTileW
                            )
                            for (slotIdx in nearSlot0..nearSlot1) {
                                val sampleUs = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeSourceAnchoredSlotSampleUs(
                                    slotIndex = slotIdx,
                                    tileWidthPx = fixedTileW,
                                    pxPerUs = pxPerUs,
                                    clipInUs = clipMap.inUs,
                                    clipOutUs = safeClipOutUs,
                                    speedNum = clipMap.speedNum,
                                    speedDen = clipMap.speedDen,
                                    isStill = clipObj.isStill
                                )
                                val req = ThumbnailService.TileRequest.exact(clipObj.path, sampleUs)
                                if (!seenKeys.add(req.key)) continue

                                val slotLocalUs = ((slotIdx.toDouble() * fixedTileW.toDouble()) / pxPerUs).toLong().coerceAtLeast(0L)
                                val segMidUs = clipStartUs + slotLocalUs
                                val distToPlayheadUs = abs(segMidUs - tUs)
                                val inDir = (scrollDir >= 0 && segMidUs >= tUs) || (scrollDir < 0 && segMidUs <= tUs)
                                val key = if (inDir) distToPlayheadUs else distToPlayheadUs + 60_000_000L
                                nearBand.add(PrioritizedReq(key, req))
                            }
                        }

                        // 3. Remaining uncached source-anchored 10-second segments in background batches
                        if (includeBackgroundBatches) {
                            for (segIdx in 0 until segCount) {
                                val sampleUs = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentSampleUs(
                                    segmentIndex = segIdx,
                                    clipInUs = clipMap.inUs,
                                    clipOutUs = safeClipOutUs,
                                    isStill = clipObj.isStill,
                                    speedNum = clipMap.speedNum
                                )
                                val req = ThumbnailService.TileRequest.exact(clipObj.path, sampleUs)
                                if (!seenKeys.add(req.key)) continue

                                val localOffsetUs = ((sampleUs - clipMap.inUs).coerceAtLeast(0L) * safeSpeedDen) / safeSpeedNum
                                val segMidUs = clipStartUs + localOffsetUs + (segmentStepUs / 2L)
                                backgroundBand.add(PrioritizedReq(abs(segMidUs - tUs), req))
                            }
                        }
                    }

                    // Protect active PIP layer media paths from Tier-1 LRU eviction and ensure any
                    // RAM-evicted PIP tiles hydrate cleanly from the shared WebP disk cache.
                    // Uses immutable pipPlanNow snapshot (never iterates mutable SnapshotStateList off-thread).
                    for (pIdx in pipPlanNow.indices) {
                        val pipReq = pipPlanNow[pIdx]
                        if (pipReq.path.isNotEmpty()) {
                            activeClipPaths.add(pipReq.path)
                        }
                        if (seenKeys.add(pipReq.key)) {
                            if (pipExpandedNow) {
                                // Keep expanded PIP thumbnails inside activeVisibleKeys so main-track
                                // background batches never evict visible PIP tiles on low-RAM devices.
                                visibleBand.add(PrioritizedReq(pIdx.toLong(), pipReq))
                            } else if (!thumbnailService.hasExactInMemory(pipReq.key)) {
                                nearBand.add(PrioritizedReq(pIdx.toLong(), pipReq))
                            }
                        }
                    }

                    visibleBand.sortBy { it.sortKey }
                    nearBand.sortBy { it.sortKey }
                    backgroundBand.sortBy { it.sortKey }

                    val visibleCap = ThumbnailService.activeProfile.maxMemEntries.coerceAtLeast(12)
                    val visCount = minOf(visibleBand.size, visibleCap)
                    val visReqs = ArrayList<ThumbnailService.TileRequest>(visCount)
                    for (i in 0 until visCount) visReqs.add(visibleBand[i].req)

                    val nearReqs = ArrayList<ThumbnailService.TileRequest>(nearBand.size)
                    for (i in nearBand.indices) nearReqs.add(nearBand[i].req)

                    val overflowCount = (visibleBand.size - visCount).coerceAtLeast(0)
                    val bgReqs = ArrayList<ThumbnailService.TileRequest>(backgroundBand.size + overflowCount)
                    for (i in visCount until visibleBand.size) bgReqs.add(visibleBand[i].req)
                    for (i in backgroundBand.indices) bgReqs.add(backgroundBand[i].req)

                    thumbnailService.updateViewportAndBackgroundBatches(
                        visibleRequests = visReqs,
                        playheadNearRequests = nearReqs,
                        backgroundBatchRequests = bgReqs,
                        activeClipPaths = HashSet(activeClipPaths),
                        isFastScrolling = (mode == PlayMode.FLINGING || isFastFling)
                    ) {
                        thumbDrawTick.longValue++
                    }
                } else {
                    thumbnailService.cancelStaleRequests(emptySet())
                }
            }

            if (isActivelyMoving || stateChanged || justSettled) {
                idleCycles = 0
            } else {
                idleCycles = (idleCycles + 1).coerceAtMost(20)
            }
            lastMode = mode
            val pollDelayMs = when {
                mode == PlayMode.FLINGING -> maxOf(reqDebounceMs, 96L)
                mode == PlayMode.PLAYING -> 120L
                mode == PlayMode.SCRUBBING -> maxOf(reqDebounceMs, 48L)
                idleCycles < 4 -> 100L
                idleCycles < 10 -> 250L
                else -> 500L
            }
            delay(pollDelayMs)
        }
        }
    }

    // Immediate non-destructive scheduling whenever PIP layers are added, trimmed, split, or loaded.
    // Reuses existing RAM & WebP disk cache entries and never regenerates on zoom/scroll.
    LaunchedEffect(thumbnailService, pipThumbnailPlan) {
        if (pipThumbnailPlan.isEmpty()) return@LaunchedEffect
        withContext(Dispatchers.Default) {
            val missing = ArrayList<ThumbnailService.TileRequest>(pipThumbnailPlan.size)
            for (i in pipThumbnailPlan.indices) {
                val req = pipThumbnailPlan[i]
                if (!thumbnailService.hasExactInMemory(req.key)) {
                    missing.add(req)
                }
            }
            if (missing.isNotEmpty()) {
                thumbnailService.requestSupplementTiles(missing) {
                    thumbDrawTick.longValue++
                }
            }
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                with(style) {
                with(paths) {
                with(dragState) {
                awaitEachGesture {
                    var velocityTracker = VelocityTracker()
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                    velocityTracker.addPointerInputChange(down)
                    var activePointerId = down.id
                    var lastUptimeMillis = down.uptimeMillis
                    var lastDragMoveUptimeMs = down.uptimeMillis
                    var lastPointerUpUptimeMs = down.uptimeMillis

                    val wasMovingOnDown = playhead.mode == PlayMode.FLINGING || playhead.mode == PlayMode.PLAYING
                    val currentSel = currentSelection
                    val focus = currentFocusMode
                    val selectedClipIndex = (currentSel as? TimelineSelection.ClipSelected)?.index ?: -1
                    val selectedOverlayId = (currentSel as? TimelineSelection.OverlaySelected)?.itemId ?: focus.currentSelectedItemId
                    val snapshotOnDown = holder.current
                    val halfWidthPxOnDown = size.width / 2f

                    val isUpperPinSelOnDown = TimelineHitTester.isUpperPinLayerSelected(focus)
                    val rowCTopDpOnDown = TimelineHitTester.rowCTopDp(isUpperPinSelOnDown)
                    val rowCTopPxOnDown = rowCTopDpOnDown * density
                    val mainTrackHeightPxOnDown = TimelineHitTester.MAIN_TRACK_HEIGHT_DP * density
                    val isReservedRowCControl = !currentIsLoaderActive && (
                        TimelineHitTester.hitTestAddClipButton(
                            tapX = down.position.x,
                            tapY = down.position.y,
                            canvasWidthPx = size.width.toFloat(),
                            density = density,
                            rowCTopPx = rowCTopPxOnDown,
                            mainTrackHeightPx = mainTrackHeightPxOnDown
                        ) || TimelineHitTester.hitTestTrackMuteButton(
                            tapX = down.position.x,
                            tapY = down.position.y,
                            playheadUs = playhead.timeUs,
                            halfWidthPx = halfWidthPxOnDown,
                            density = density,
                            zoomState = zoomState,
                            rowCTopPx = rowCTopPxOnDown,
                            mainTrackHeightPx = mainTrackHeightPxOnDown
                        ) || TimelineHitTester.hitTestCoverButton(
                            tapX = down.position.x,
                            tapY = down.position.y,
                            playheadUs = playhead.timeUs,
                            halfWidthPx = halfWidthPxOnDown,
                            density = density,
                            zoomState = zoomState,
                            rowCTopPx = rowCTopPxOnDown,
                            mainTrackHeightPx = mainTrackHeightPxOnDown
                        )
                    )

                    val trimHandleHit = if (!currentIsLoaderActive && !isReservedRowCControl && selectedClipIndex in 0 until snapshotOnDown.main.n) {
                        TimelineHitTester.hitTestTrimHandle(
                            tapX = down.position.x,
                            tapY = down.position.y,
                            selectedClipIndex = selectedClipIndex,
                            playheadUs = playhead.timeUs,
                            halfWidthPx = halfWidthPxOnDown,
                            density = density,
                            snapshot = snapshotOnDown,
                            zoomState = zoomState,
                            rowCTopDp = rowCTopDpOnDown,
                            mainTrackHeightDp = TimelineHitTester.MAIN_TRACK_HEIGHT_DP
                        )
                    } else {
                        TimelineHitTester.TrimHandleType.NONE
                    }

                    val isTrimCandidate = trimHandleHit != TimelineHitTester.TrimHandleType.NONE
                    val isLeftHandle = trimHandleHit == TimelineHitTester.TrimHandleType.LEFT

                    val keyframeHitOnDown = if (!currentIsLoaderActive && !isReservedRowCControl && !isTrimCandidate && selectedOverlayId != null) {
                        TimelineHitTester.hitTestOverlayKeyframe(
                            tapX = down.position.x,
                            tapY = down.position.y,
                            selectedOverlayId = selectedOverlayId,
                            overlayItems = currentOverlayItems,
                            playheadUs = playhead.timeUs,
                            halfWidthPx = halfWidthPxOnDown,
                            density = density,
                            zoomState = zoomState,
                            focusMode = focus
                        )
                    } else null

                    val overlayTrimHitRaw = if (!currentIsLoaderActive && !isReservedRowCControl && !isTrimCandidate && selectedOverlayId != null) {
                        TimelineHitTester.hitTestOverlayTrimHandle(
                            tapX = down.position.x,
                            tapY = down.position.y,
                            selectedOverlayId = selectedOverlayId,
                            overlayItems = currentOverlayItems,
                            playheadUs = playhead.timeUs,
                            halfWidthPx = halfWidthPxOnDown,
                            density = density,
                            zoomState = zoomState,
                            focusMode = focus
                        )
                    } else {
                        TimelineHitTester.OverlayTrimEdge.NONE
                    }

                    val curIndexOnDown = currentOverlayIndex
                    val curKfItem = keyframeHitOnDown?.let { hit ->
                        curIndexOnDown.findById(hit.itemId)
                    }
                    val preferKeyframeOverTrim = keyframeHitOnDown != null && curKfItem != null &&
                        TimelineHitTester.isKeyframePreferredOverTrim(
                            tapX = down.position.x,
                            keyframeHit = keyframeHitOnDown,
                            overlayTrimEdge = overlayTrimHitRaw,
                            item = curKfItem,
                            playheadUs = playhead.timeUs,
                            halfWidthPx = halfWidthPxOnDown,
                            density = density,
                            zoomState = zoomState
                        )
                    val isKeyframeCandidate = (keyframeHitOnDown != null && curKfItem != null && preferKeyframeOverTrim)
                    val initialKfOffsetUs = keyframeHitOnDown?.offsetUs ?: 0L
                    val kfMaxOffsetUs = curKfItem?.durationUs ?: 0L
                    var currentKfOffsetUs = initialKfOffsetUs
                    var isKeyframeDragging = false

                    val overlayTrimHit = if (isKeyframeCandidate) {
                        TimelineHitTester.OverlayTrimEdge.NONE
                    } else {
                        overlayTrimHitRaw
                    }
                    val isOverlayTrimCandidate = overlayTrimHit != TimelineHitTester.OverlayTrimEdge.NONE
                    val isOverlayLeftHandle = overlayTrimHit == TimelineHitTester.OverlayTrimEdge.LEFT

                    // Mode A: Direct Drag candidate on Row A pins
                    val rowATopPxOnDown = rowATopPx
                    val rowABottomPxOnDown = rowABottomPx
                    val pinHitOnDown = if (!currentIsLoaderActive && !isTrimCandidate && !isOverlayTrimCandidate && !isKeyframeCandidate) {
                        TimelineHitTester.hitTestRowAPins(
                            tapX = down.position.x,
                            tapY = down.position.y,
                            overlayItems = currentOverlayItems,
                            playheadUs = playhead.timeUs,
                            halfWidthPx = halfWidthPxOnDown,
                            density = density,
                            zoomState = zoomState,
                            rowATopPx = rowATopPxOnDown,
                            rowABottomPx = rowABottomPxOnDown,
                            selectedOverlayId = selectedOverlayId,
                            overlayIndex = curIndexOnDown
                        )
                    } else null

                    val isPinCandidate = pinHitOnDown != null
                    val curPinItem = when (pinHitOnDown) {
                        is TimelineSelection.OverlaySelected -> curIndexOnDown.findById(pinHitOnDown.itemId)
                        is TimelineSelection.OverlappingPinsClicked -> {
                            val inCluster = if (selectedOverlayId != null && selectedOverlayId in pinHitOnDown.itemIds) {
                                curIndexOnDown.findById(selectedOverlayId)
                            } else null
                            inCluster ?: curIndexOnDown.findById(pinHitOnDown.itemIds.firstOrNull())
                        }
                        else -> null
                    }
                    val initialPinStartUs = curPinItem?.startUs ?: 0L
                    val initialPinEndUs = curPinItem?.endUs ?: 0L
                    val initialPinLane = curPinItem?.laneIndex ?: 0
                    val pinDurationUs = curPinItem?.durationUs ?: 0L
                    val totalTimelineUsOnDown = msToUs(snapshotOnDown.totalMs)
                    val pinMinStartUs = 0L
                    val pinMaxStartUs = (totalTimelineUsOnDown - pinDurationUs).coerceAtLeast(0L)
                    var currentPinStartUs = initialPinStartUs
                    var currentPinEndUs = initialPinEndUs
                    var isPinDragging = false

                    // Mode B: Long-Press Drag-and-Drop candidate on PIP / Audio bars
                    val isPipGroup = focus is TimelineFocusState.S1_PIP_GROUP || focus is TimelineFocusState.S2_PIP_ITEM
                    val isAudioGroup = focus is TimelineFocusState.S5_AUDIO_GROUP || focus is TimelineFocusState.S6_AUDIO_ITEM
                    val barCandidateItem: OverlayItem? = if (!currentIsLoaderActive && !isTrimCandidate && !isOverlayTrimCandidate && !isKeyframeCandidate && !isPinCandidate &&
                        (isPipGroup || isAudioGroup) && down.position.y in rowDTopPx..lower4RowsBottomPx) {
                        val lane = ((down.position.y - rowDTopPx) / lowerRowStepPx).toInt().coerceIn(0, 3)
                        val downTimeUs = zoomState.xToTimeUs(down.position.x, playhead.timeUs, halfWidthPxOnDown, density)
                        val candidateList = if (isPipGroup) curIndexOnDown.pipLaneItems(lane) else curIndexOnDown.audioItems
                        var foundBar: OverlayItem? = null
                        for (idx in candidateList.indices) {
                            val item = candidateList[idx]
                            if (item.laneIndex.coerceIn(0, 3) == lane && downTimeUs in item.startUs..item.endUs) {
                                foundBar = item
                                break
                            }
                        }
                        foundBar
                    } else null

                    val isBarCandidate = barCandidateItem != null
                    val initialBarStartUs = barCandidateItem?.startUs ?: 0L
                    val initialBarEndUs = barCandidateItem?.endUs ?: 0L
                    val initialBarLane = barCandidateItem?.laneIndex?.coerceIn(0, 3) ?: 0
                    val barDurationUs = barCandidateItem?.durationUs ?: 0L
                    var currentBarStartUs = initialBarStartUs
                    var currentBarEndUs = initialBarEndUs
                    var currentBarLane = initialBarLane
                    var isBarDragging = false

                    if (wasMovingOnDown) {
                        if (isTrimCandidate || isOverlayTrimCandidate || isKeyframeCandidate) {
                            controller.pause()
                        } else {
                            controller.beginScrub()
                        }
                        currentOnWakeFrameDriver()
                    }

                    var isDragging = false
                    var isZooming = false
                    var isTrimming = false
                    var wasLongPressed = false
                    val startTouchX = down.position.x
                    var startPos = down.position
                    val dragSlop = 4.dp.value * density
                    var lastDragX = down.position.x
                    var remainderUs = 0.0

                    val initialPlayheadUs = playhead.timeUs
                    val curClip = if (isTrimCandidate) snapshotOnDown.project.clips.getOrNull(selectedClipIndex) else null
                    val curOverlayItem = if (isOverlayTrimCandidate && selectedOverlayId != null) {
                        curIndexOnDown.findById(selectedOverlayId)
                    } else null
                    val initialMap = curClip?.map() ?: TimeMap(0L, 0L)
                    val initialInUs = initialMap.inUs
                    val initialOutUs = initialMap.outUs
                    val pxPerUsAtStart = zoomState.pxPerUs(density)

                    val initialOverlayStartUs = curOverlayItem?.startUs ?: 0L
                    val initialOverlayEndUs = curOverlayItem?.endUs ?: 0L
                    var currentOverlayStartUs = initialOverlayStartUs
                    var currentOverlayEndUs = initialOverlayEndUs

                    val initialClipDurationMs = curClip?.durationMs ?: 0L
                    val otherClipsDurationUs = if (isTrimCandidate && curClip != null) {
                        msToUs(
                            snapshotOnDown.project.clips
                                .filterIndexed { idx, _ -> idx != selectedClipIndex }
                                .sumOf { it.durationMs }
                        )
                    } else 0L

                    val reportedNaturalUs = if (isTrimCandidate && curClip != null && !curClip.isStill) {
                        val reported = currentGetClipNaturalDurationUs(selectedClipIndex)
                        val resolvedNatural = if (reported > 0L) {
                            clipNaturalDurationCache[curClip.path] = reported
                            reported
                        } else {
                            clipNaturalDurationCache[curClip.path] ?: 0L
                        }
                        resolvedNatural
                    } else 0L

                    val trimBounds = if (isTrimCandidate && curClip != null) {
                        TimelineTrimMath.resolveClipTrimBounds(
                            initialMap = initialMap,
                            reportedNaturalUs = reportedNaturalUs,
                            clipDurationMs = initialClipDurationMs,
                            otherClipsDurationUs = otherClipsDurationUs,
                            isStill = curClip.isStill
                        )
                    } else null

                    val overlayTrimBounds = if (isOverlayTrimCandidate && curOverlayItem != null) {
                        TimelineTrimMath.resolveOverlayTrimBounds(
                            items = currentOverlayItems,
                            itemId = curOverlayItem.id,
                            totalProjectDurationUs = totalTimelineUsOnDown
                        )
                    } else null

                    var currentInUs = initialInUs
                    var currentOutUs = initialOutUs
                    var currentFreezeDurationMs = initialClipDurationMs
                    var clipTrimOriginX = startTouchX
                    var didStartTrimPreview = false
                    var lastTrimPreviewUs = Long.MIN_VALUE
                    var lastVirtualPlayheadUs = Long.MIN_VALUE
                    var didStartOverlayTrim = false
                    var didAbortOverlayTrim = false
                    var overlayTrimFinishedNormally = false
                    var overlayTrimOriginX = startTouchX
                    var lastOverlayViewportUs = Long.MIN_VALUE
                    var currentFingerX = down.position.x
                    var currentFingerY = down.position.y
                    var accumulatedAutoScrollUs = 0L
                    var autoScrollJob: Job? = null
                    val maxScrollSpeedPxPerSec = 720f * density
                    val edgeZonePx = 72f * density
                    val edgeSaturationMarginPx = 10f * density
                    var scrollRemainderUs = 0.0
                    var hasShownDurationToast = false

                    val snapEnterThresholdUs = TimelineSnapMath.computeThresholdUs(
                        pxPerUs = pxPerUsAtStart,
                        density = density,
                        thresholdDp = TimelineSnapMath.LIVE_SNAP_ENTER_THRESHOLD_DP
                    )
                    val activeDragSnapTargets: LongArray = when {
                        isTrimCandidate -> TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = null,
                            excludeMainClipEdgeIndex = selectedClipIndex,
                            excludeMainClipIsLeft = isLeftHandle,
                            includePlayhead = !isLeftHandle
                        )
                        isOverlayTrimCandidate && curOverlayItem != null -> TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = curOverlayItem.id,
                            includePlayhead = true
                        )
                        isPinCandidate && curPinItem != null -> TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = curPinItem.id,
                            includePlayhead = true
                        )
                        isBarCandidate -> TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = barCandidateItem.id,
                            includePlayhead = true
                        )
                        isKeyframeCandidate -> TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = curKfItem.id,
                            includePlayhead = true
                        )
                        else -> LongArray(0)
                    }

                    fun updateSnapGuide(newGuideUs: Long) {
                        val prev = activeSnapGuideUs.longValue
                        if (newGuideUs != prev) {
                            activeSnapGuideUs.longValue = newGuideUs
                            if (newGuideUs != Long.MIN_VALUE) {
                                try {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                } catch (_: Throwable) {}
                            }
                        }
                    }

                    fun updateTrim(fingerX: Float) {
                        val bounds = trimBounds ?: return
                        if (pxPerUsAtStart <= 0.0) return
                        val totalDxPx = fingerX - clipTrimOriginX
                        val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong()
                        val effectiveDeltaUs = dragDeltaUs + accumulatedAutoScrollUs

                        val rawStep = TimelineTrimMath.evaluateClipTrimDrag(
                            initialMap = initialMap,
                            initialClipDurationMs = initialClipDurationMs,
                            bounds = bounds,
                            isLeftHandle = isLeftHandle,
                            effectiveTimelineDeltaUs = effectiveDeltaUs
                        )

                        var step = rawStep
                        if (!rawStep.hitBoundary && selectedClipIndex in 0 until snapshotOnDown.main.n) {
                            val clipStartUs = msToUs(snapshotOnDown.main.startMs[selectedClipIndex])
                            if (!isLeftHandle) {
                                val rawDurUs = if (bounds.isFreeze) {
                                    msToUs(rawStep.freezeDurationMs)
                                } else {
                                    TimelineTrimMath.timelineDurationUsForRange(
                                        inUs = rawStep.inUs,
                                        outUs = rawStep.outUs,
                                        speedNum = initialMap.speedNum,
                                        speedDen = initialMap.speedDen
                                    )
                                }
                                val minDurUs = if (bounds.isFreeze) {
                                    msToUs(bounds.minFreezeDurationMs)
                                } else {
                                    TimelineTrimMath.timelineDurationUsForRange(
                                        inUs = initialMap.inUs,
                                        outUs = bounds.minAllowedOutUs,
                                        speedNum = initialMap.speedNum,
                                        speedDen = initialMap.speedDen
                                    )
                                }
                                val maxDurUs = if (bounds.isFreeze) {
                                    msToUs(bounds.maxFreezeDurationMs)
                                } else {
                                    TimelineTrimMath.timelineDurationUsForRange(
                                        inUs = initialMap.inUs,
                                        outUs = bounds.maxAllowedOutUs,
                                        speedNum = initialMap.speedNum,
                                        speedDen = initialMap.speedDen
                                    )
                                }
                                val snap = TimelineSnapMath.snapEdgeWithHysteresis(
                                    candidateUs = clipStartUs + rawDurUs,
                                    targets = activeDragSnapTargets,
                                    enterThresholdUs = snapEnterThresholdUs,
                                    previousGuideUs = activeSnapGuideUs.longValue,
                                    minUs = clipStartUs + minDurUs,
                                    maxUs = clipStartUs + maxDurUs
                                )
                                if (snap.snapped) {
                                    val snappedDeltaUs = (snap.timeUs - clipStartUs) - msToUs(initialClipDurationMs)
                                    val snappedStep = TimelineTrimMath.evaluateClipTrimDrag(
                                        initialMap = initialMap,
                                        initialClipDurationMs = initialClipDurationMs,
                                        bounds = bounds,
                                        isLeftHandle = false,
                                        effectiveTimelineDeltaUs = snappedDeltaUs
                                    )
                                    if (!snappedStep.hitBoundary) {
                                        step = snappedStep
                                        updateSnapGuide(snap.guideUs)
                                    } else {
                                        updateSnapGuide(Long.MIN_VALUE)
                                    }
                                } else {
                                    updateSnapGuide(Long.MIN_VALUE)
                                }
                            } else {
                                val rawVirtualPlayheadUs = TimelineTrimMath.computeVirtualPlayheadUs(
                                    initialPlayheadUs = initialPlayheadUs,
                                    initialMap = initialMap,
                                    initialClipDurationMs = initialClipDurationMs,
                                    currentInUs = rawStep.inUs,
                                    currentFreezeDurationMs = rawStep.freezeDurationMs,
                                    isLeftHandle = true,
                                    accumulatedAutoScrollUs = accumulatedAutoScrollUs,
                                    isStill = curClip?.isStill == true
                                )
                                val snap = TimelineSnapMath.snapEdgeWithHysteresis(
                                    candidateUs = rawVirtualPlayheadUs,
                                    targets = longArrayOf(clipStartUs),
                                    enterThresholdUs = snapEnterThresholdUs,
                                    previousGuideUs = activeSnapGuideUs.longValue
                                )
                                if (snap.snapped) {
                                    val snappedShiftUs = initialPlayheadUs + accumulatedAutoScrollUs - snap.timeUs
                                    val snappedStep = TimelineTrimMath.evaluateClipTrimDrag(
                                        initialMap = initialMap,
                                        initialClipDurationMs = initialClipDurationMs,
                                        bounds = bounds,
                                        isLeftHandle = true,
                                        effectiveTimelineDeltaUs = snappedShiftUs
                                    )
                                    if (!snappedStep.hitBoundary) {
                                        step = snappedStep
                                        updateSnapGuide(snap.guideUs)
                                    } else {
                                        updateSnapGuide(Long.MIN_VALUE)
                                    }
                                } else {
                                    updateSnapGuide(Long.MIN_VALUE)
                                }
                            }
                        } else {
                            updateSnapGuide(Long.MIN_VALUE)
                        }

                        val stateChanged = step.inUs != currentInUs ||
                            step.outUs != currentOutUs ||
                            step.freezeDurationMs != currentFreezeDurationMs

                        if (stateChanged) {
                            currentInUs = step.inUs
                            currentOutUs = step.outUs
                            currentFreezeDurationMs = step.freezeDurationMs

                            val newProject = if (bounds.isFreeze) {
                                val oldProject = holder.current.project
                                if (selectedClipIndex in oldProject.clips.indices) {
                                    val newClips = oldProject.clips.toMutableList()
                                    val targetClip = newClips[selectedClipIndex]
                                    newClips[selectedClipIndex] = targetClip.copy(
                                        durationMs = currentFreezeDurationMs,
                                        timeMap = TimeMap(
                                            inUs = currentInUs,
                                            outUs = currentOutUs,
                                            speedNum = 0,
                                            speedDen = initialMap.speedDen
                                        )
                                    )
                                    val newTransitions = oldProject.transitions.toMutableList()
                                    for (j in maxOf(0, selectedClipIndex - 1)..minOf(newTransitions.size - 1, selectedClipIndex)) {
                                        val maxAllowed = minOf(newClips[j].durationMs, newClips[j + 1].durationMs) / 2L
                                        if (newTransitions[j].durationMs > maxAllowed) {
                                            newTransitions[j] = newTransitions[j].copy(durationMs = maxAllowed)
                                        }
                                    }
                                    oldProject.copy(clips = newClips, transitions = newTransitions)
                                } else oldProject
                            } else {
                                val newMap = TimeMap(
                                    inUs = currentInUs,
                                    outUs = currentOutUs,
                                    speedNum = initialMap.speedNum,
                                    speedDen = initialMap.speedDen
                                )
                                SetTimeMapCommand(
                                    clipIndex = selectedClipIndex,
                                    timeMap = newMap
                                ).apply(holder.current.project)
                            }
                            holder.current = TimelineSnapshot(System.nanoTime(), newProject)
                        }

                        val virtualPlayheadUs = TimelineTrimMath.computeVirtualPlayheadUs(
                            initialPlayheadUs = initialPlayheadUs,
                            initialMap = initialMap,
                            initialClipDurationMs = initialClipDurationMs,
                            currentInUs = currentInUs,
                            currentFreezeDurationMs = currentFreezeDurationMs,
                            isLeftHandle = isLeftHandle,
                            accumulatedAutoScrollUs = accumulatedAutoScrollUs,
                            isStill = curClip?.isStill == true
                        )

                        val trimmedEdgeUs = if (isLeftHandle) {
                            msToUs(holder.current.main.startMs[selectedClipIndex])
                        } else {
                            val endMs = holder.current.main.endMs[selectedClipIndex]
                            val startMs = holder.current.main.startMs[selectedClipIndex]
                            maxOf(msToUs(startMs), msToUs(endMs) - 1_000L)
                        }

                        // When the trim handle is clamped against a clip boundary (0 or maxSourceUs)
                        // and neither the clip bounds nor playhead/preview edge changed, do not spam
                        // redundant seek/render wakes while the user holds the handle.
                        if (didStartTrimPreview && !stateChanged &&
                            virtualPlayheadUs == lastVirtualPlayheadUs &&
                            trimmedEdgeUs == lastTrimPreviewUs
                        ) {
                            return
                        }

                        lastVirtualPlayheadUs = virtualPlayheadUs
                        activeTrimPlayheadUs.longValue = virtualPlayheadUs

                        val totalTimelineUs = msToUs(holder.current.totalMs)
                        val clampedPlayheadUs = virtualPlayheadUs.coerceIn(0L, maxOf(0L, totalTimelineUs))

                        if ((isLeftHandle || accumulatedAutoScrollUs != 0L) && clampedPlayheadUs != playhead.timeUs) {
                            controller.seekTo(clampedPlayheadUs)
                        }

                        if (!didStartTrimPreview || trimmedEdgeUs != lastTrimPreviewUs) {
                            didStartTrimPreview = true
                            lastTrimPreviewUs = trimmedEdgeUs
                            currentOnTrimPreview(trimmedEdgeUs)
                        }
                        currentOnWakeFrameDriver()
                    }

                    fun updateOverlayTrim(fingerX: Float) {
                        val bounds = overlayTrimBounds ?: return
                        if (pxPerUsAtStart <= 0.0 || curOverlayItem == null) return
                        val totalDxPx = fingerX - overlayTrimOriginX
                        val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong()
                        val effectiveDeltaUs = dragDeltaUs + accumulatedAutoScrollUs

                        val rawStep = TimelineTrimMath.evaluateOverlayTrimDrag(
                            bounds = bounds,
                            isLeftHandle = isOverlayLeftHandle,
                            effectiveTimelineDeltaUs = effectiveDeltaUs
                        )

                        val finalStartUs: Long
                        val finalEndUs: Long
                        if (!rawStep.hitBoundary) {
                            val rawEdgeUs = if (isOverlayLeftHandle) rawStep.startUs else rawStep.endUs
                            val minEdgeUs = if (isOverlayLeftHandle) bounds.minAllowedStartUs else bounds.minAllowedEndUs
                            val maxEdgeUs = if (isOverlayLeftHandle) bounds.maxAllowedStartUs else bounds.maxAllowedEndUs
                            val snap = TimelineSnapMath.snapEdgeWithHysteresis(
                                candidateUs = rawEdgeUs,
                                targets = activeDragSnapTargets,
                                enterThresholdUs = snapEnterThresholdUs,
                                previousGuideUs = activeSnapGuideUs.longValue,
                                minUs = minEdgeUs,
                                maxUs = maxEdgeUs
                            )
                            updateSnapGuide(snap.guideUs)
                            if (isOverlayLeftHandle) {
                                finalStartUs = snap.timeUs
                                finalEndUs = rawStep.endUs
                            } else {
                                finalStartUs = rawStep.startUs
                                finalEndUs = snap.timeUs
                            }
                        } else {
                            updateSnapGuide(Long.MIN_VALUE)
                            finalStartUs = rawStep.startUs
                            finalEndUs = rawStep.endUs
                        }

                        if (!hasShownDurationToast) {
                            when {
                                rawStep.hitMediaStartLimit -> {
                                    hasShownDurationToast = true
                                    currentOnToast("Cannot exceed media start")
                                }
                                rawStep.hitMediaEndLimit -> {
                                    hasShownDurationToast = true
                                    currentOnToast("Cannot exceed media duration")
                                }
                                rawStep.hitProjectEndLimit -> {
                                    hasShownDurationToast = true
                                    currentOnToast("Cannot exceed video duration")
                                }
                            }
                        }

                        val nextViewportUs = if (accumulatedAutoScrollUs != 0L) {
                            (initialPlayheadUs + accumulatedAutoScrollUs).coerceIn(
                                0L,
                                maxOf(0L, msToUs(holder.current.totalMs))
                            )
                        } else {
                            Long.MIN_VALUE
                        }

                        val overlayChanged = finalStartUs != currentOverlayStartUs || finalEndUs != currentOverlayEndUs
                        val viewportChanged = nextViewportUs != lastOverlayViewportUs
                        if (didStartOverlayTrim && !overlayChanged && !viewportChanged) {
                            return
                        }

                        didStartOverlayTrim = true
                        if (overlayChanged || liveTrimOverlayId.value != curOverlayItem.id) {
                            currentOverlayStartUs = finalStartUs
                            currentOverlayEndUs = finalEndUs
                            liveTrimOverlayId.value = curOverlayItem.id
                            liveTrimOverlayStartUs.longValue = finalStartUs
                            liveTrimOverlayEndUs.longValue = finalEndUs
                            if (overlayChanged) {
                                currentOnLiveOverlayTrim(curOverlayItem.id, finalStartUs, finalEndUs)
                            }
                        }

                        if (viewportChanged) {
                            lastOverlayViewportUs = nextViewportUs
                            activeTrimPlayheadUs.longValue = nextViewportUs
                            isOverlayTrimPanning.value = (nextViewportUs != Long.MIN_VALUE)
                        }

                        // Playhead stays completely stationary and independent of overlay trim handles.
                        currentOnWakeFrameDriver()
                    }

                    fun updateTimelineEdgeAutoScroll(onAutoScrolled: (Long) -> Unit) {
                        val canvasW = size.width.toFloat()
                        val initialSpeedFactor = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
                            fingerX = currentFingerX,
                            startTouchX = startTouchX,
                            canvasWidth = canvasW,
                            edgeZonePx = edgeZonePx,
                            dragSlopPx = dragSlop,
                            edgeSaturationMarginPx = edgeSaturationMarginPx
                        )
                        if (initialSpeedFactor != 0f && autoScrollJob == null) {
                            scrollRemainderUs = 0.0
                            autoScrollJob = coroutineScope.launch {
                                var lastFrameNanos = 0L
                                var smoothedSpeedPxPerSec = 0f
                                while (isActive) {
                                    val frameNanos = withFrameNanos { it }
                                    val dtSec = if (lastFrameNanos == 0L) {
                                        0.016
                                    } else {
                                        ((frameNanos - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.001, 0.050)
                                    }
                                    lastFrameNanos = frameNanos

                                    val w = size.width.toFloat()
                                    val fX = currentFingerX
                                    val speedFactor = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
                                        fingerX = fX,
                                        startTouchX = startTouchX,
                                        canvasWidth = w,
                                        edgeZonePx = edgeZonePx,
                                        dragSlopPx = dragSlop,
                                        edgeSaturationMarginPx = edgeSaturationMarginPx
                                    )
                                    if (speedFactor == 0f) break

                                    val targetSpeedPxPerSec = speedFactor * maxScrollSpeedPxPerSec
                                    smoothedSpeedPxPerSec = TimelineTrimMath.smoothEdgeScrollVelocity(
                                        currentSpeedPxPerSec = smoothedSpeedPxPerSec,
                                        targetSpeedPxPerSec = targetSpeedPxPerSec,
                                        dtSec = dtSec.toFloat()
                                    )
                                    val deltaPx = smoothedSpeedPxPerSec * dtSec
                                    if (pxPerUsAtStart > 0.0) {
                                        val rawDeltaUs = (deltaPx / pxPerUsAtStart) + scrollRemainderUs
                                        val deltaUs = rawDeltaUs.roundToLong()
                                        scrollRemainderUs = rawDeltaUs - deltaUs
                                        if (deltaUs != 0L) {
                                            val totalTimelineUs = msToUs(holder.current.totalMs)
                                            val prevPlayhead = playhead.timeUs
                                            val nextPlayhead = (prevPlayhead + deltaUs).coerceIn(0L, maxOf(0L, totalTimelineUs))
                                            val actualScrollDeltaUs = nextPlayhead - prevPlayhead
                                            if (actualScrollDeltaUs != 0L) {
                                                controller.seekTo(nextPlayhead)
                                                accumulatedAutoScrollUs += actualScrollDeltaUs
                                                onAutoScrolled(accumulatedAutoScrollUs)
                                                currentOnWakeFrameDriver()
                                            }
                                        }
                                    }
                                }
                                scrollRemainderUs = 0.0
                                autoScrollJob = null
                            }
                        } else if (initialSpeedFactor == 0f) {
                            autoScrollJob?.cancel()
                            autoScrollJob = null
                            scrollRemainderUs = 0.0
                        }
                    }

                    val longPressJob = if (!currentIsLoaderActive && barCandidateItem != null) {
                        coroutineScope.launch {
                            delay(250L) // 250ms press hold for PIP / Audio bar drag
                            if (!isDragging && !isZooming && !wasMovingOnDown) {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                isBarDragging = true
                                wasLongPressed = true
                                draggedOverlayId.value = barCandidateItem.id
                                currentOnSelect(TimelineSelection.OverlaySelected(barCandidateItem.id))
                                currentOnWakeFrameDriver()
                            }
                        }
                    } else if (!currentIsLoaderActive && !wasMovingOnDown && !isTrimCandidate && !isOverlayTrimCandidate && !isKeyframeCandidate && !isPinCandidate) {
                        coroutineScope.launch {
                            delay(viewConfiguration.longPressTimeoutMillis)
                            if (!isDragging && !isZooming && !wasMovingOnDown) {
                                wasLongPressed = true
                                val halfWidthPx = size.width / 2f
                                val hit = TimelineHitTester.hitTest(
                                    tapX = startPos.x,
                                    tapY = startPos.y,
                                    playheadUs = playhead.timeUs,
                                    halfWidthPx = halfWidthPx,
                                    density = density,
                                    snapshot = holder.current,
                                    zoomState = zoomState,
                                    selectedClipIndex = selectedClipIndex,
                                    selectedOverlayId = selectedOverlayId,
                                    overlayItems = currentOverlayItems,
                                    focusMode = focus,
                                    selection = currentSel,
                                    overlayIndex = currentOverlayIndex
                                )
                                currentOnLongPress(hit)
                            }
                        }
                    } else null

                    try {
                        while (true) {
                            val event = awaitPointerEvent(pass = PointerEventPass.Main)

                            var pressedCount = 0
                            var activeChange: PointerInputChange? = null
                            for (i in event.changes.indices) {
                                val ch = event.changes[i]
                                if (ch.pressed) {
                                    pressedCount++
                                    if (ch.id == activePointerId) {
                                        activeChange = ch
                                    }
                                }
                            }
                            if (activeChange == null && pressedCount > 0) {
                                for (i in event.changes.indices) {
                                    val ch = event.changes[i]
                                    if (ch.pressed) {
                                        activeChange = ch
                                        activePointerId = ch.id
                                        lastDragX = ch.position.x
                                        lastUptimeMillis = ch.uptimeMillis
                                        break
                                    }
                                }
                            }

                            if (pressedCount >= 2) {
                                longPressJob?.cancel()
                                autoScrollJob?.cancel()
                                autoScrollJob = null
                                activeTrimPlayheadUs.longValue = Long.MIN_VALUE
                                activeSnapGuideUs.longValue = Long.MIN_VALUE
                                isOverlayTrimPanning.value = false
                                liveTrimOverlayId.value = null
                                if (didStartOverlayTrim) {
                                    didStartOverlayTrim = false
                                    didAbortOverlayTrim = true
                                    isTrimming = false
                                    currentOnCancelOverlayTrim()
                                }
                                if (didStartTrimPreview) {
                                    didStartTrimPreview = false
                                    currentOnTrimPreview(-1L)
                                }
                                isZooming = true
                                val zoomFactor = event.calculateZoom()
                                if (!currentIsLoaderActive && zoomFactor != 1f) {
                                    zoomState.updateZoom(zoomFactor)
                                    currentOnWakeFrameDriver()
                                }
                                event.changes.forEach { it.consume() }
                            } else if (pressedCount == 1) {
                                val change = activeChange ?: event.changes.first { it.pressed }
                                if (isZooming) {
                                    isZooming = false
                                    lastDragX = change.position.x
                                    startPos = change.position
                                    activePointerId = change.id
                                    remainderUs = 0.0
                                    velocityTracker = VelocityTracker()
                                    velocityTracker.addPointerInputChange(change)
                                    lastUptimeMillis = change.uptimeMillis
                                    change.consume()
                                } else if (isTrimCandidate) {
                                    val totalDxPx = change.position.x - startTouchX
                                    val dragDist = abs(totalDxPx)
                                    if (!isTrimming && dragDist > dragSlop) {
                                        isTrimming = true
                                        clipTrimOriginX = TimelineTrimMath.computeSlopCompensatedOriginX(
                                            startTouchX = startTouchX,
                                            currentFingerX = change.position.x,
                                            dragSlopPx = dragSlop
                                        )
                                        try {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        } catch (_: Throwable) {}
                                    }
                                    if (isTrimming) {
                                        currentFingerX = change.position.x
                                        updateTrim(currentFingerX)

                                        val canvasW = size.width.toFloat()
                                        val edgeSpeedFactor = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
                                            fingerX = currentFingerX,
                                            startTouchX = startTouchX,
                                            canvasWidth = canvasW,
                                            edgeZonePx = edgeZonePx,
                                            dragSlopPx = dragSlop,
                                            edgeSaturationMarginPx = edgeSaturationMarginPx
                                        )

                                        if (edgeSpeedFactor != 0f && autoScrollJob == null) {
                                            scrollRemainderUs = 0.0
                                            autoScrollJob = coroutineScope.launch {
                                                var lastFrameNanos = 0L
                                                var smoothedSpeedPxPerSec = 0f
                                                while (isActive) {
                                                    val frameNanos = withFrameNanos { it }
                                                    val dtSec = if (lastFrameNanos == 0L) {
                                                        0.016
                                                    } else {
                                                        ((frameNanos - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.001, 0.050)
                                                    }
                                                    lastFrameNanos = frameNanos

                                                    val w = size.width.toFloat()
                                                    val fX = currentFingerX
                                                    val speedFactor = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
                                                        fingerX = fX,
                                                        startTouchX = startTouchX,
                                                        canvasWidth = w,
                                                        edgeZonePx = edgeZonePx,
                                                        dragSlopPx = dragSlop,
                                                        edgeSaturationMarginPx = edgeSaturationMarginPx
                                                    )

                                                    if (speedFactor == 0f) break

                                                    val targetSpeedPxPerSec = speedFactor * maxScrollSpeedPxPerSec
                                                    smoothedSpeedPxPerSec = TimelineTrimMath.smoothEdgeScrollVelocity(
                                                        currentSpeedPxPerSec = smoothedSpeedPxPerSec,
                                                        targetSpeedPxPerSec = targetSpeedPxPerSec,
                                                        dtSec = dtSec.toFloat()
                                                    )
                                                    val deltaPx = smoothedSpeedPxPerSec * dtSec
                                                    if (pxPerUsAtStart > 0.0) {
                                                        val rawDeltaUs = (deltaPx / pxPerUsAtStart) + scrollRemainderUs
                                                        val deltaUs = rawDeltaUs.roundToLong()
                                                        scrollRemainderUs = rawDeltaUs - deltaUs

                                                        if (deltaUs != 0L && trimBounds != null) {
                                                            val dragDeltaUs = ((fX - clipTrimOriginX) / pxPerUsAtStart).roundToLong()
                                                            val clampedStepUs = TimelineTrimMath.clampAutoScrollStepUs(
                                                                initialMap = initialMap,
                                                                initialClipDurationMs = initialClipDurationMs,
                                                                bounds = trimBounds,
                                                                isLeftHandle = isLeftHandle,
                                                                dragDeltaUs = dragDeltaUs,
                                                                accumulatedAutoScrollUs = accumulatedAutoScrollUs,
                                                                candidateStepDeltaUs = deltaUs
                                                            )

                                                            if (clampedStepUs != 0L) {
                                                                accumulatedAutoScrollUs += clampedStepUs
                                                                updateTrim(currentFingerX)
                                                            }
                                                        }
                                                    }
                                                }
                                                scrollRemainderUs = 0.0
                                                autoScrollJob = null
                                            }
                                        } else if (edgeSpeedFactor == 0f) {
                                            autoScrollJob?.cancel()
                                            autoScrollJob = null
                                            scrollRemainderUs = 0.0
                                        }
                                    }
                                    change.consume()
                                } else if (isOverlayTrimCandidate) {
                                    val totalDxPx = change.position.x - startTouchX
                                    val dragDist = abs(totalDxPx)
                                    if (!isTrimming && dragDist > dragSlop) {
                                        isTrimming = true
                                        overlayTrimOriginX = TimelineTrimMath.computeSlopCompensatedOriginX(
                                            startTouchX = startTouchX,
                                            currentFingerX = change.position.x,
                                            dragSlopPx = dragSlop
                                        )
                                        try {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        } catch (_: Throwable) {}
                                    }
                                    if (isTrimming) {
                                        currentFingerX = change.position.x
                                        updateOverlayTrim(currentFingerX)

                                        val canvasW = size.width.toFloat()
                                        val edgeSpeedFactor = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
                                            fingerX = currentFingerX,
                                            startTouchX = startTouchX,
                                            canvasWidth = canvasW,
                                            edgeZonePx = edgeZonePx,
                                            dragSlopPx = dragSlop,
                                            edgeSaturationMarginPx = edgeSaturationMarginPx
                                        )

                                        if (edgeSpeedFactor != 0f && autoScrollJob == null) {
                                            scrollRemainderUs = 0.0
                                            autoScrollJob = coroutineScope.launch {
                                                var lastFrameNanos = 0L
                                                var smoothedSpeedPxPerSec = 0f
                                                while (isActive) {
                                                    val frameNanos = withFrameNanos { it }
                                                    val dtSec = if (lastFrameNanos == 0L) {
                                                        0.016
                                                    } else {
                                                        ((frameNanos - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.001, 0.050)
                                                    }
                                                    lastFrameNanos = frameNanos

                                                    val w = size.width.toFloat()
                                                    val fX = currentFingerX
                                                    val speedFactor = TimelineTrimMath.computeEdgeAutoScrollSpeedFactor(
                                                        fingerX = fX,
                                                        startTouchX = startTouchX,
                                                        canvasWidth = w,
                                                        edgeZonePx = edgeZonePx,
                                                        dragSlopPx = dragSlop,
                                                        edgeSaturationMarginPx = edgeSaturationMarginPx
                                                    )

                                                    if (speedFactor == 0f) break

                                                    val targetSpeedPxPerSec = speedFactor * maxScrollSpeedPxPerSec
                                                    smoothedSpeedPxPerSec = TimelineTrimMath.smoothEdgeScrollVelocity(
                                                        currentSpeedPxPerSec = smoothedSpeedPxPerSec,
                                                        targetSpeedPxPerSec = targetSpeedPxPerSec,
                                                        dtSec = dtSec.toFloat()
                                                    )
                                                    val deltaPx = smoothedSpeedPxPerSec * dtSec
                                                    val bounds = overlayTrimBounds
                                                    if (pxPerUsAtStart > 0.0 && bounds != null) {
                                                        val rawDeltaUs = (deltaPx / pxPerUsAtStart) + scrollRemainderUs
                                                        val deltaUs = rawDeltaUs.roundToLong()
                                                        scrollRemainderUs = rawDeltaUs - deltaUs

                                                        if (deltaUs != 0L) {
                                                            val dragDeltaUs = ((fX - overlayTrimOriginX) / pxPerUsAtStart).roundToLong()
                                                            val clampedStepUs = TimelineTrimMath.clampOverlayAutoScrollStepUs(
                                                                bounds = bounds,
                                                                isLeftHandle = isOverlayLeftHandle,
                                                                dragDeltaUs = dragDeltaUs,
                                                                accumulatedAutoScrollUs = accumulatedAutoScrollUs,
                                                                candidateStepDeltaUs = deltaUs
                                                            )
                                                            if (clampedStepUs != 0L) {
                                                                accumulatedAutoScrollUs += clampedStepUs
                                                                updateOverlayTrim(currentFingerX)
                                                            }
                                                        }
                                                    }
                                                }
                                                scrollRemainderUs = 0.0
                                                autoScrollJob = null
                                            }
                                        } else if (edgeSpeedFactor == 0f) {
                                            autoScrollJob?.cancel()
                                            autoScrollJob = null
                                            scrollRemainderUs = 0.0
                                        }
                                    }
                                    change.consume()
                                } else if (isKeyframeCandidate) {
                                    val totalDxPx = change.position.x - startTouchX
                                    val dragDist = abs(totalDxPx)
                                    if (!isKeyframeDragging && dragDist > dragSlop) {
                                        isKeyframeDragging = true
                                        longPressJob?.cancel()
                                        draggedKeyframeItemId.value = curKfItem.id
                                        draggedKeyframeIndex.intValue = keyframeHitOnDown.keyframeIndex
                                        draggedKeyframeOffsetUs.value = initialKfOffsetUs
                                        try {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        } catch (_: Throwable) {}
                                    }
                                    if (isKeyframeDragging) {
                                        currentFingerX = change.position.x
                                        currentFingerY = change.position.y
                                        fun updateKeyframeDragWithSnap(fingerX: Float, accUs: Long) {
                                            if (pxPerUsAtStart <= 0.0) return
                                            val dragDeltaUs = ((fingerX - startTouchX) / pxPerUsAtStart).roundToLong() + accUs
                                            val rawOffsetUs = (initialKfOffsetUs + dragDeltaUs).coerceIn(0L, kfMaxOffsetUs)
                                            val snap = TimelineSnapMath.snapEdgeWithHysteresis(
                                                candidateUs = curKfItem.startUs + rawOffsetUs,
                                                targets = activeDragSnapTargets,
                                                enterThresholdUs = snapEnterThresholdUs,
                                                previousGuideUs = activeSnapGuideUs.longValue,
                                                minUs = curKfItem.startUs,
                                                maxUs = curKfItem.startUs + kfMaxOffsetUs
                                            )
                                            updateSnapGuide(snap.guideUs)
                                            val newOffsetUs = (snap.timeUs - curKfItem.startUs).coerceIn(0L, kfMaxOffsetUs)
                                            if (newOffsetUs != currentKfOffsetUs) {
                                                currentKfOffsetUs = newOffsetUs
                                                draggedKeyframeIndex.intValue = keyframeHitOnDown.keyframeIndex
                                                draggedKeyframeOffsetUs.value = newOffsetUs
                                                currentOnLiveMoveKeyframe(curKfItem.id, keyframeHitOnDown.keyframeIndex, newOffsetUs)
                                                currentOnWakeFrameDriver()
                                            }
                                        }
                                        updateKeyframeDragWithSnap(currentFingerX, accumulatedAutoScrollUs)
                                        updateTimelineEdgeAutoScroll { accUs ->
                                            updateKeyframeDragWithSnap(currentFingerX, accUs)
                                        }
                                    }
                                    change.consume()
                                } else if (isPinCandidate && curPinItem != null) {
                                    val totalDxPx = change.position.x - startTouchX
                                    val dragDist = abs(totalDxPx)
                                    if (!isPinDragging && dragDist > dragSlop) {
                                        isPinDragging = true
                                        longPressJob?.cancel()
                                        currentOnSelect(TimelineSelection.OverlaySelected(curPinItem.id))
                                    }
                                    if (isPinDragging) {
                                        currentFingerX = change.position.x
                                        currentFingerY = change.position.y
                                        fun updatePinDragWithSnap(fingerX: Float, accUs: Long) {
                                            if (pxPerUsAtStart <= 0.0) return
                                            val dragDeltaUs = ((fingerX - startTouchX) / pxPerUsAtStart).roundToLong() + accUs
                                            val rawStartUs = (initialPinStartUs + dragDeltaUs).coerceIn(pinMinStartUs, pinMaxStartUs)
                                            val snap = TimelineSnapMath.snapSpanWithHysteresis(
                                                candidateStartUs = rawStartUs,
                                                durationUs = pinDurationUs,
                                                minStartUs = pinMinStartUs,
                                                maxStartUs = pinMaxStartUs,
                                                targets = activeDragSnapTargets,
                                                enterThresholdUs = snapEnterThresholdUs,
                                                previousGuideUs = activeSnapGuideUs.longValue
                                            )
                                            updateSnapGuide(snap.guideUs)
                                            if (snap.startUs != currentPinStartUs) {
                                                currentPinStartUs = snap.startUs
                                                currentPinEndUs = snap.endUs
                                                liveMoveOverlayId.value = curPinItem.id
                                                liveMoveOverlayStartUs.longValue = snap.startUs
                                                liveMoveOverlayEndUs.longValue = snap.endUs
                                                liveMoveOverlayLaneIndex.intValue = initialPinLane
                                                currentOnLiveOverlayMove(curPinItem.id, initialPinLane, snap.startUs, snap.endUs)
                                                currentOnWakeFrameDriver()
                                            }
                                        }
                                        updatePinDragWithSnap(currentFingerX, accumulatedAutoScrollUs)
                                        updateTimelineEdgeAutoScroll { accUs ->
                                            updatePinDragWithSnap(currentFingerX, accUs)
                                        }
                                    }
                                    change.consume()
                                } else if (isBarDragging && barCandidateItem != null) {
                                    longPressJob?.cancel()
                                    currentFingerX = change.position.x
                                    currentFingerY = change.position.y
                                    fun updateBarDragWithSnap(fingerX: Float, fingerY: Float, accUs: Long) {
                                        if (pxPerUsAtStart <= 0.0) return
                                        val totalTimelineUs = msToUs(holder.current.totalMs)
                                        val maxBarStartUs = (totalTimelineUs - barDurationUs).coerceAtLeast(0L)
                                        val dragDeltaUs = ((fingerX - startTouchX) / pxPerUsAtStart).roundToLong() + accUs
                                        val rawStartUs = (initialBarStartUs + dragDeltaUs).coerceIn(0L, maxBarStartUs)
                                        val snap = TimelineSnapMath.snapSpanWithHysteresis(
                                            candidateStartUs = rawStartUs,
                                            durationUs = barDurationUs,
                                            minStartUs = 0L,
                                            maxStartUs = maxBarStartUs,
                                            targets = activeDragSnapTargets,
                                            enterThresholdUs = snapEnterThresholdUs,
                                            previousGuideUs = activeSnapGuideUs.longValue
                                        )
                                        val targetLane = ((fingerY - rowDTopPx) / lowerRowStepPx).toInt().coerceIn(0, 3)
                                        val validPos = com.flowcut.app.engine.findValidDropPositionOnRows(
                                            items = currentOverlayItems,
                                            itemId = barCandidateItem.id,
                                            targetLaneIndex = targetLane,
                                            desiredStartUs = snap.startUs,
                                            totalProjectDurationUs = totalTimelineUs
                                        )
                                        updateSnapGuide(
                                            if (snap.snapped && validPos != null && validPos.startUs == snap.startUs) {
                                                snap.guideUs
                                            } else {
                                                Long.MIN_VALUE
                                            }
                                        )
                                        if (validPos != null && (validPos.startUs != currentBarStartUs || validPos.laneIndex != currentBarLane)) {
                                            currentBarStartUs = validPos.startUs
                                            currentBarEndUs = validPos.endUs
                                            currentBarLane = validPos.laneIndex
                                            liveMoveOverlayId.value = barCandidateItem.id
                                            liveMoveOverlayStartUs.longValue = validPos.startUs
                                            liveMoveOverlayEndUs.longValue = validPos.endUs
                                            liveMoveOverlayLaneIndex.intValue = validPos.laneIndex
                                            currentOnLiveOverlayMove(barCandidateItem.id, validPos.laneIndex, validPos.startUs, validPos.endUs)
                                            currentOnWakeFrameDriver()
                                        }
                                    }
                                    updateBarDragWithSnap(currentFingerX, currentFingerY, accumulatedAutoScrollUs)
                                    updateTimelineEdgeAutoScroll { accUs ->
                                        updateBarDragWithSnap(currentFingerX, currentFingerY, accUs)
                                    }
                                    change.consume()
                                } else {
                                    val totalDx = abs(change.position.x - startPos.x)
                                    val totalDy = abs(change.position.y - startPos.y)

                                    if (!isDragging && totalDx > dragSlop && totalDx > totalDy) {
                                        isDragging = true
                                        longPressJob?.cancel()
                                        controller.beginScrub()
                                        currentOnScrollingStateChanged(true)
                                        currentOnWakeFrameDriver()
                                    }

                                    if (isDragging) {
                                        val dx = change.position.x - lastDragX
                                        lastDragX = change.position.x
                                        lastUptimeMillis = change.uptimeMillis
                                        if (abs(dx) >= 0.5f) {
                                            lastDragMoveUptimeMs = change.uptimeMillis
                                        }

                                        val currentPxPerUs = zoomState.pxPerUs(density)
                                        if (currentPxPerUs > 0.0) {
                                            val exactDeltaUs = (-dx / currentPxPerUs) + remainderUs
                                            val deltaUsLong = exactDeltaUs.roundToLong()
                                            remainderUs = exactDeltaUs - deltaUsLong

                                            if (deltaUsLong != 0L) {
                                                controller.scrubBy(deltaUsLong)
                                                currentOnWakeFrameDriver()
                                            }
                                        }
                                        velocityTracker.addPointerInputChange(change)
                                        change.consume()
                                    }
                                }
                            } else {
                                overlayTrimFinishedNormally = true
                                lastPointerUpUptimeMs = event.changes.firstOrNull()?.uptimeMillis ?: lastUptimeMillis
                                break
                            }
                        }
                    } finally {
                        longPressJob?.cancel()
                        autoScrollJob?.cancel()
                        activeTrimPlayheadUs.longValue = Long.MIN_VALUE
                        activeSnapGuideUs.longValue = Long.MIN_VALUE
                        isOverlayTrimPanning.value = false
                        liveTrimOverlayId.value = null
                        liveMoveOverlayId.value = null
                        draggedOverlayId.value = null
                        draggedKeyframeItemId.value = null
                        draggedKeyframeIndex.intValue = -1
                        draggedKeyframeOffsetUs.value = null
                        if (didStartOverlayTrim && !overlayTrimFinishedNormally && !didAbortOverlayTrim) {
                            didStartOverlayTrim = false
                            currentOnCancelOverlayTrim()
                        }
                        if (didStartTrimPreview) {
                            didStartTrimPreview = false
                            currentOnTrimPreview(-1L)
                        }
                        if (isDragging && playhead.mode != PlayMode.FLINGING) {
                            currentOnScrollingStateChanged(false)
                        }
                    }

                    if (isKeyframeCandidate && isKeyframeDragging) {
                        currentOnCommitMoveKeyframe(curKfItem.id, keyframeHitOnDown.keyframeIndex, currentKfOffsetUs)
                        val targetSeekUs = KeyframeOps.computeVisibleSeekUs(curKfItem, currentKfOffsetUs)
                        controller.seekTo(targetSeekUs)
                        currentOnKeyframeSeek(targetSeekUs)
                        currentOnWakeFrameDriver()
                    } else if (isPinCandidate && isPinDragging && curPinItem != null) {
                        currentOnCommitOverlayMove(curPinItem.id, initialPinLane, currentPinStartUs, currentPinEndUs)
                        currentOnWakeFrameDriver()
                    } else if (isBarDragging && barCandidateItem != null) {
                        currentOnCommitOverlayMove(barCandidateItem.id, currentBarLane, currentBarStartUs, currentBarEndUs)
                        currentOnWakeFrameDriver()
                    } else if (isTrimCandidate && isTrimming) {
                        val finalDurMs = if (trimBounds?.isFreeze == true) {
                            currentFreezeDurationMs
                        } else {
                            usToMs(
                                TimelineTrimMath.timelineDurationUsForRange(
                                    inUs = currentInUs,
                                    outUs = currentOutUs,
                                    speedNum = initialMap.speedNum,
                                    speedDen = initialMap.speedDen
                                )
                            )
                        }
                        currentOnCommitTrim(selectedClipIndex, currentInUs, currentOutUs, finalDurMs)
                        currentOnWakeFrameDriver()
                    } else if (isOverlayTrimCandidate && isTrimming && !didAbortOverlayTrim && curOverlayItem != null) {
                        currentOnCommitOverlayTrim(curOverlayItem.id, currentOverlayStartUs, currentOverlayEndUs)
                        currentOnWakeFrameDriver()
                    } else if (isDragging) {
                        val heldStillBeforeLift = (lastPointerUpUptimeMs - lastDragMoveUptimeMs) > 90L
                        val rawVelocityPxPerSec = if (heldStillBeforeLift) 0f else velocityTracker.calculateVelocity().x
                        val maxFlingPxPerSec = 4200f * density
                        val velocityPxPerSec = rawVelocityPxPerSec.coerceIn(-maxFlingPxPerSec, maxFlingPxPerSec)
                        val pxPerUsAtEnd = zoomState.pxPerUs(density)
                        val velocityUsPerSec = if (pxPerUsAtEnd > 0.0) -velocityPxPerSec / pxPerUsAtEnd else 0.0
                        controller.endScrub(velocityUsPerSec, pxPerUsAtEnd)
                        currentOnScrollingStateChanged(playhead.mode == PlayMode.FLINGING)
                        currentOnWakeFrameDriver()
                    } else if (!currentIsLoaderActive && !wasLongPressed && !isZooming && !isTrimming && !isPinDragging && !isBarDragging && !isKeyframeDragging) {
                        if (isKeyframeCandidate) {
                            if (wasMovingOnDown) {
                                controller.pause()
                                currentOnScrollingStateChanged(false)
                            }
                            try {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            } catch (_: Throwable) {}
                            val targetSeekUs = KeyframeOps.computeVisibleSeekUs(curKfItem, initialKfOffsetUs)
                            controller.seekTo(targetSeekUs)
                            currentOnSelect(TimelineSelection.OverlaySelected(curKfItem.id))
                            currentOnKeyframeSeek(targetSeekUs)
                            currentOnWakeFrameDriver()
                        } else if (wasMovingOnDown) {
                            controller.pause()
                            currentOnScrollingStateChanged(false)
                            currentOnWakeFrameDriver()
                        } else if (isOverlayTrimCandidate && curOverlayItem != null) {
                            try {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            } catch (_: Throwable) {}
                            val isRightHandle = !isOverlayLeftHandle
                            currentOnOverlayTrimHandleTap(curOverlayItem.id, isRightHandle, startPos)
                            currentOnWakeFrameDriver()
                        } else {
                            val halfWidthPx = size.width / 2f
                            val hit = TimelineHitTester.hitTest(
                                tapX = startPos.x,
                                tapY = startPos.y,
                                playheadUs = playhead.timeUs,
                                halfWidthPx = halfWidthPx,
                                density = density,
                                snapshot = holder.current,
                                zoomState = zoomState,
                                selectedClipIndex = selectedClipIndex,
                                selectedOverlayId = selectedOverlayId,
                                overlayItems = currentOverlayItems,
                                focusMode = focus,
                                selection = currentSel,
                                overlayIndex = currentOverlayIndex
                            )
                            currentOnSelect(hit)
                            currentOnWakeFrameDriver()
                        }
                    }
                }
                }
                }
                }
            }
    ) {
        val canvasDrawScope = this
        with(TimelineCanvasPalette) {
        with(style) {
        with(paths) {
        with(dragState) {
        // Enforce Rule R3: Read frameTick, thumbDrawTick, playhead.timeUs, holder.current inside onDraw ONLY
        @Suppress("UNUSED_VARIABLE")
        val tick = frameTick.longValue
        @Suppress("UNUSED_VARIABLE")
        val thumbTick = thumbDrawTick.longValue
        val snapshot = holder.current

        val actualPlayheadUs = playhead.timeUs
        val activeTrimUs = activeTrimPlayheadUs.longValue
        val tUs = if (activeTrimUs != Long.MIN_VALUE) activeTrimUs else actualPlayheadUs
        val activeTrimOvlId = liveTrimOverlayId.value
        val activeTrimOvlStartUs = liveTrimOverlayStartUs.longValue
        val activeTrimOvlEndUs = liveTrimOverlayEndUs.longValue
        val activeMoveOvlId = liveMoveOverlayId.value
        val activeMoveOvlStartUs = liveMoveOverlayStartUs.longValue
        val activeMoveOvlEndUs = liveMoveOverlayEndUs.longValue
        val activeMoveOvlLane = liveMoveOverlayLaneIndex.intValue
        val ovlIndex = overlayIndex
        val nowPlayMode = playhead.mode
        val isFastFlingNow = scrollSpeedPxPerSecRef[0] >= TimelineAdaptivePolicy.FAST_FLING_PX_PER_SEC
        val currentGovLevel = QualityGovernor.latestLevel
        val currentThumbTier = com.flowcut.app.ui.media.ThumbnailService.activeProfile.tier
        val adaptiveWaveStepPx = TimelineAdaptivePolicy.waveformStepDp(
            tier = currentThumbTier,
            governorLevel = currentGovLevel,
            playMode = nowPlayMode,
            isFastFling = isFastFlingNow
        ) * density
        val isOvlTrimPanning = isOverlayTrimPanning.value

        if (viewportWidthRef[0] != size.width) {
            viewportWidthRef[0] = size.width
        }
        val halfWidthPx = size.width / 2f
        val halfWidthInt = halfWidthPx.toInt()
        val pxPerUs = zoomState.pxPerUs(density)
        val offsetPx = (tUs * pxPerUs).roundToLong()
        val pxPerSec = pxPerUs * 1_000_000.0

        val spanUs = if (pxPerUs > 0.0) ((halfWidthPx + 100f) / pxPerUs).toLong() else 10_000_000L
        val leftUs = maxOf(0L, tUs - spanUs)
        val rightUs = tUs + spanUs
        val leftMs = usToMs(leftUs)
        val rightMs = usToMs(rightUs)

        val focus = currentFocusMode
        val isUpperPinSel = TimelineHitTester.isUpperPinLayerSelected(focus)
        val isPipExpanded = focus is TimelineFocusState.S1_PIP_GROUP || focus is TimelineFocusState.S2_PIP_ITEM
        val isAudioExpanded = focus is TimelineFocusState.S5_AUDIO_GROUP || focus is TimelineFocusState.S6_AUDIO_ITEM

        // Read precomputed activePipLaneCount & hasAudioItems in O(1) without 280-item scan (Rule R10)
        val movedOvlItem = if (activeMoveOvlId != null) ovlIndex.findById(activeMoveOvlId) else null
        val activePipLaneCount = if (movedOvlItem != null && (movedOvlItem.type == LayerType.VIDEO || movedOvlItem.type == LayerType.IMAGE)) {
            maxOf(ovlIndex.activePipLaneCount, activeMoveOvlLane.coerceIn(0, 3) + 1)
        } else {
            ovlIndex.activePipLaneCount
        }
        val hasAudioItems = ovlIndex.hasAudioItems

        // Vertical layout coordinates synchronized with TimelineHitTester
        val rowATop = rowATopPx
        val rowABottom = rowABottomPx
        val pinHeight = pinHeightClosedPx

        val currentPush = rowCPushProgress
        val isRowBOpen = currentPush > 0.001f

        val rowBTop = rowBTopPx
        val currentBarH = rowBBarHeightPx * currentPush
        val currentBarTop = rowBTop
        val currentBarBottom = currentBarTop + currentBarH
        val rowBBottom = currentBarBottom

        val rowCTop = (TimelineHitTester.ROW_C_TOP_STATE_A_DP + TimelineHitTester.ROW_C_PUSH_DELTA_DP * currentPush) * density
        val rowCBottom = rowCTop + (TimelineHitTester.MAIN_TRACK_HEIGHT_DP * density)

        val rowDTop = (TimelineHitTester.ROW_D_TOP_STATE_A_DP + TimelineHitTester.ROW_C_PUSH_DELTA_DP * currentPush) * density

        val thinLinesBottomPx = if (activePipLaneCount > 0) {
            rowDTop + ((activePipLaneCount - 1) * pipCollapsedStepPx + pipCollapsedLineHeightPx)
        } else {
            rowDTop
        }

        val targetSoundBarTopB = TimelineHitTester.ROW_E_TOP_STATE_B_DP * density
        val targetSoundBarBottomB = TimelineHitTester.ROW_E_BOTTOM_STATE_B_DP * density
        val normalSoundBarTop = if (activePipLaneCount > 0) thinLinesBottomPx + (8f * density) else rowDTop + (4f * density)
        val normalSoundBarBottom = normalSoundBarTop + soundBarHeightPx
        val soundBarTop = normalSoundBarTop + (targetSoundBarTopB - normalSoundBarTop) * currentPush
        val soundBarBottom = normalSoundBarBottom + (targetSoundBarBottomB - normalSoundBarBottom) * currentPush

        val selectedOverlayId = (currentSelection as? TimelineSelection.OverlaySelected)?.itemId ?: focus.currentSelectedItemId

        // 1. Draw Background
        drawRect(color = bgColor, topLeft = Offset.Zero, size = size)

        // 2. Draw Time Ruler (Section 8)
        val leftSec = java.util.concurrent.TimeUnit.MILLISECONDS.toSeconds(leftMs)
        val rightSec = java.util.concurrent.TimeUnit.MILLISECONDS.toSeconds(rightMs) + 1L

        val sampleLabelWidthPx = if (rightSec >= 6000L) rulerLabelWidth6Px else rulerLabelWidth5Px
        val minLabelSpacingPx = TimeRulerMath.minLabelSpacingPx(density, sampleLabelWidthPx)
        val labelStepSec = TimeRulerMath.computeMajorStepSec(pxPerSec, minLabelSpacingPx)
        val subDivisions = TimeRulerMath.computeSubDivisions(
            majorStepSec = labelStepSec,
            pxPerSec = pxPerSec,
            minTickSpacingPx = rulerMinMinorTickSpacingPx
        )
        val majorStepUs = java.util.concurrent.TimeUnit.SECONDS.toMicros(labelStepSec)
        val subStepUs = if (subDivisions > 1) majorStepUs / subDivisions else majorStepUs

        val dotY = rulerHeightPx - 2.5f * density
        val dotRadius = 1.5f * density
        val subDotRadius = 1.0f * density
        val labelCullLeftPx = -(sampleLabelWidthPx + 16f * density)
        val labelCullRightPx = size.width + 16f * density
        val textOffsetXPx = 3f * density
        val textY = 2f * density

        rulerMajorDotAndroidPath.rewind()
        rulerMidDotAndroidPath.rewind()
        rulerMinorDotAndroidPath.rewind()
        val midDotRadius = dotRadius * 0.85f
        val minorDotRadius = subDotRadius * 0.75f

        var majorSec = TimeRulerMath.firstMajorSec(leftSec, labelStepSec)
        while (majorSec <= rightSec) {
            val majorUs = java.util.concurrent.TimeUnit.SECONDS.toMicros(majorSec)
            val majorX = zoomState.timeUsToX(majorUs, offsetPx, halfWidthInt, pxPerUs)

            if (majorX >= labelCullLeftPx && majorX <= labelCullRightPx) {
                val label = timeStringCache.get(majorSec)
                drawTextSafe(
                    textMeasurer = textMeasurer,
                    text = label,
                    x = majorX + textOffsetXPx,
                    y = textY,
                    style = timeTextStyle
                )
            }
            if (majorX >= -dotRadius && majorX <= size.width + dotRadius) {
                rulerMajorDotAndroidPath.addCircle(majorX, dotY, dotRadius, android.graphics.Path.Direction.CW)
            }

            if (subDivisions > 1) {
                val hasMidTick = (subDivisions % 2 == 0)
                val midSubIndex = subDivisions / 2
                for (sub in 1 until subDivisions) {
                    val subUs = majorUs + sub * subStepUs
                    val subX = zoomState.timeUsToX(subUs, offsetPx, halfWidthInt, pxPerUs)
                    if (subX >= 0f && subX <= size.width) {
                        if (hasMidTick && sub == midSubIndex) {
                            rulerMidDotAndroidPath.addCircle(subX, dotY, midDotRadius, android.graphics.Path.Direction.CW)
                        } else {
                            rulerMinorDotAndroidPath.addCircle(subX, dotY, minorDotRadius, android.graphics.Path.Direction.CW)
                        }
                    }
                }
            }

            if (majorSec > Long.MAX_VALUE - labelStepSec) break
            majorSec += labelStepSec
        }
        if (!rulerMinorDotAndroidPath.isEmpty) {
            drawPath(path = rulerMinorDotComposePath, color = rulerMinorTickColor)
        }
        if (!rulerMidDotAndroidPath.isEmpty) {
            drawPath(path = rulerMidDotComposePath, color = rulerMidTickColor)
        }
        if (!rulerMajorDotAndroidPath.isEmpty) {
            drawPath(path = rulerMajorDotComposePath, color = rulerMajorTickColor)
        }

        // =========================================================================================
        // ROW A: Top Pins Row for Text, Stickers, Filters, Effects, Mosaic (O(N) zero-alloc clustering)
        // =========================================================================================
        val stackDistPx = TimelineHitTester.PIN_STACK_CLUSTER_DP * density
        var visiblePinCount = 0
        val rowAPins = ovlIndex.rowAPins
        val ovlCullPadUs = if (pxPerUs > 0.0) (60f * density / pxPerUs).toLong() + 100_000L else 1_000_000L
        val pinCullLeftUs = leftUs - ovlCullPadUs
        val pinCullRightUs = rightUs + ovlCullPadUs

        for (idx in rowAPins.indices) {
            val item = rowAPins[idx]
            val itemStartUs = when (item.id) {
                activeTrimOvlId -> activeTrimOvlStartUs
                activeMoveOvlId -> activeMoveOvlStartUs
                else -> item.startUs
            }
            val itemEndUs = when (item.id) {
                activeTrimOvlId -> activeTrimOvlEndUs
                activeMoveOvlId -> activeMoveOvlEndUs
                else -> item.endUs
            }
            if (itemEndUs < pinCullLeftUs || itemStartUs > pinCullRightUs) continue

            val startX = zoomState.timeUsToX(itemStartUs, offsetPx, halfWidthInt, pxPerUs)
            val endX = zoomState.timeUsToX(itemEndUs, offsetPx, halfWidthInt, pxPerUs)

            val pinColor = when (item.type) {
                LayerType.TEXT -> colorTextWarmOrange
                LayerType.FILTER -> colorFilterCyan
                LayerType.EFFECT -> colorEffectPurple
                LayerType.MOSAIC -> colorMosaicAmber
                LayerType.STICKER -> if (item.mediaPath.isNotEmpty()) colorStickerGreen else colorStickerTeal
                else -> colorStickerTeal
            }

            // Duration underline along bottom of Row A
            if (endX > startX && endX >= -50f && startX <= size.width + 50f) {
                drawLine(
                    color = pinColor,
                    start = Offset(startX, rowABottom - (pinUnderlineStrokePx / 2f)),
                    end = Offset(endX, rowABottom - (pinUnderlineStrokePx / 2f)),
                    strokeWidth = pinUnderlineStrokePx,
                    cap = StrokeCap.Round
                )
            }

            if (visiblePinCount < pinScratchIndices.size &&
                TimelineHitTester.isOverlayPinVisible(startX, endX, 0f, size.width)
            ) {
                pinScratchIndices[visiblePinCount] = idx
                pinScratchAnchors[visiblePinCount] = TimelineHitTester.calculateStickyPinX(startX, endX, 0f, size.width, density)
                visiblePinCount++
            }
        }

        // Insertion sort visible Row A pins by anchor X ascending (O(N) nearly-sorted, zero heap allocation)
        for (i in 1 until visiblePinCount) {
            val keyIdx = pinScratchIndices[i]
            val keyAnchor = pinScratchAnchors[i]
            var j = i - 1
            while (j >= 0 && pinScratchAnchors[j] > keyAnchor) {
                pinScratchIndices[j + 1] = pinScratchIndices[j]
                pinScratchAnchors[j + 1] = pinScratchAnchors[j]
                j--
            }
            pinScratchIndices[j + 1] = keyIdx
            pinScratchAnchors[j + 1] = keyAnchor
        }

        // Walk connected clusters (adjacent sorted anchors within stackDistPx == 8.dp)
        var cStart = 0
        while (cStart < visiblePinCount) {
            var cEnd = cStart + 1
            while (cEnd < visiblePinCount && (pinScratchAnchors[cEnd] - pinScratchAnchors[cEnd - 1]) <= stackDistPx) {
                cEnd++
            }

            // Pick frontmost pin in cluster: selected pin wins, else highest zIndex (tie-break highest overlayItems index)
            var frontPos = cStart
            var frontItem = rowAPins[pinScratchIndices[cStart]]
            var frontIsSelected = (frontItem.id == selectedOverlayId)
            for (p in (cStart + 1) until cEnd) {
                val cand = rowAPins[pinScratchIndices[p]]
                val candSelected = (cand.id == selectedOverlayId)
                if (candSelected) {
                    frontPos = p
                    frontItem = cand
                    frontIsSelected = true
                } else if (!frontIsSelected) {
                    if (cand.zIndex > frontItem.zIndex ||
                        (cand.zIndex == frontItem.zIndex && pinScratchIndices[p] > pinScratchIndices[frontPos])
                    ) {
                        frontPos = p
                        frontItem = cand
                    }
                }
            }

            val pinAnchorX = pinScratchAnchors[frontPos]
            val elevationY = if (frontIsSelected) -2f * density else 0f
            val pinTopY = rowATop + (2f * density) + elevationY
            val pinColor = when (frontItem.type) {
                LayerType.TEXT -> colorTextWarmOrange
                LayerType.FILTER -> colorFilterCyan
                LayerType.EFFECT -> colorEffectPurple
                LayerType.MOSAIC -> colorMosaicAmber
                LayerType.STICKER -> if (frontItem.mediaPath.isNotEmpty()) colorStickerGreen else colorStickerTeal
                else -> colorStickerTeal
            }

            // Draw up to 3 stacked rounded cap layers using each underlying pin's actual color,
            // clamped strictly to >= rowATop so caps never bleed upward into the Time Ruler.
            val clusterSize = cEnd - cStart
            val extraLayers = minOf(clusterSize - 1, 3)
            if (extraLayers > 0) {
                val stepUpPx = 2.5f * density
                val capHeightPx = 5f * density
                var capSlot = extraLayers
                for (p in cStart until cEnd) {
                    if (p == frontPos) continue
                    if (capSlot <= 0) break
                    val underItem = rowAPins[pinScratchIndices[p]]
                    val underColor = when (underItem.type) {
                        LayerType.TEXT -> colorTextWarmOrange
                        LayerType.FILTER -> colorFilterCyan
                        LayerType.EFFECT -> colorEffectPurple
                        LayerType.MOSAIC -> colorMosaicAmber
                        LayerType.STICKER -> if (underItem.mediaPath.isNotEmpty()) colorStickerGreen else colorStickerTeal
                        else -> colorStickerTeal
                    }
                    val capTop = maxOf(rowATop, pinTopY - (capSlot * stepUpPx))
                    buildStackedCapPath(
                        path = stackedCapPath,
                        anchorX = pinAnchorX,
                        top = capTop,
                        height = capHeightPx,
                        width = pinWidthPx,
                        cornerRadius = pinCornerRadiusPx
                    )
                    drawPath(path = stackedCapPath, color = underColor)
                    clipPath(path = stackedCapPath) {
                        drawPath(path = stackedCapPath, color = stackedCapBorderColor, style = unselectedInnerStroke)
                    }
                    capSlot--
                }
            }

            buildPinPath(
                path = pinPath,
                anchorX = pinAnchorX,
                top = pinTopY,
                width = pinWidthPx,
                bodyHeight = pinBodyHeightPx,
                tipHeight = pinTipHeightPx,
                cornerRadius = pinCornerRadiusPx
            )

            // Fill pin body
            drawPath(path = pinPath, color = pinColor)

            val pinCenterY = pinTopY + pinBodyHeightPx / 2f

            // Pin inner icon: crisp white "T" for TEXT, "F" for FILTER, "E" for EFFECT, "M" for MOSAIC, smiley for STICKER
            if (frontItem.type == LayerType.TEXT) {
                val tTop = pinCenterY - (4.5f * density)
                val tStemBottom = pinCenterY + (4.5f * density)
                val tHalfBar = 4.5f * density
                pinTPath.reset()
                pinTPath.moveTo(pinAnchorX - tHalfBar, tTop)
                pinTPath.lineTo(pinAnchorX + tHalfBar, tTop)
                pinTPath.moveTo(pinAnchorX, tTop)
                pinTPath.lineTo(pinAnchorX, tStemBottom)
                drawPath(path = pinTPath, color = whiteColor, style = pinIconStroke)
            } else if (frontItem.type == LayerType.FILTER) {
                val fTop = pinCenterY - (4.5f * density)
                val fStemBottom = pinCenterY + (4.5f * density)
                val fStemX = pinAnchorX - (3f * density)
                pinTPath.reset()
                pinTPath.moveTo(fStemX, fTop)
                pinTPath.lineTo(fStemX, fStemBottom)
                pinTPath.moveTo(fStemX, fTop)
                pinTPath.lineTo(pinAnchorX + (3.5f * density), fTop)
                pinTPath.moveTo(fStemX, pinCenterY)
                pinTPath.lineTo(pinAnchorX + (2f * density), pinCenterY)
                drawPath(path = pinTPath, color = whiteColor, style = pinIconStroke)
            } else if (frontItem.type == LayerType.EFFECT) {
                val eTop = pinCenterY - (4.5f * density)
                val eStemBottom = pinCenterY + (4.5f * density)
                val eStemX = pinAnchorX - (3f * density)
                pinTPath.reset()
                pinTPath.moveTo(eStemX, eTop)
                pinTPath.lineTo(eStemX, eStemBottom)
                pinTPath.moveTo(eStemX, eTop)
                pinTPath.lineTo(pinAnchorX + (3.5f * density), eTop)
                pinTPath.moveTo(eStemX, pinCenterY)
                pinTPath.lineTo(pinAnchorX + (2f * density), pinCenterY)
                pinTPath.moveTo(eStemX, eStemBottom)
                pinTPath.lineTo(pinAnchorX + (3.5f * density), eStemBottom)
                drawPath(path = pinTPath, color = whiteColor, style = pinIconStroke)
            } else if (frontItem.type == LayerType.MOSAIC) {
                val mTop = pinCenterY - (4.5f * density)
                val mBottom = pinCenterY + (4.5f * density)
                val mLeft = pinAnchorX - (4f * density)
                val mRight = pinAnchorX + (4f * density)
                val mMidY = pinCenterY + (0.8f * density)
                pinTPath.reset()
                pinTPath.moveTo(mLeft, mBottom)
                pinTPath.lineTo(mLeft, mTop)
                pinTPath.lineTo(pinAnchorX, mMidY)
                pinTPath.lineTo(mRight, mTop)
                pinTPath.lineTo(mRight, mBottom)
                drawPath(path = pinTPath, color = whiteColor, style = pinMosaicStroke)
            } else {
                if (frontItem.mediaPath.isNotEmpty()) {
                    drawRect(
                        color = whiteColor,
                        topLeft = Offset(pinAnchorX - (4.5f * density), pinCenterY - (4f * density)),
                        size = Size(9f * density, 8f * density),
                        style = pinStickerBorderStroke
                    )
                } else {
                    val eyeY = pinCenterY - (2.5f * density)
                    drawCircle(color = whiteColor, radius = 1.1f * density, center = Offset(pinAnchorX - (3.2f * density), eyeY))
                    drawCircle(color = whiteColor, radius = 1.1f * density, center = Offset(pinAnchorX + (3.2f * density), eyeY))

                    pinSmilePath.reset()
                    pinSmilePath.moveTo(pinAnchorX - (4f * density), pinCenterY + (1.5f * density))
                    pinSmilePath.quadraticTo(pinAnchorX, pinCenterY + (4f * density), pinAnchorX + (4f * density), pinCenterY + (1.5f * density))
                    drawPath(path = pinSmilePath, color = whiteColor, style = pinSmileStroke)
                }
            }

            // If selected: 1.5.dp crisp inner white outline stroke and vertical white connector tick pointing down toward Row B
            if (frontIsSelected) {
                clipPath(path = pinPath) {
                    drawPath(path = pinPath, color = whiteColor, style = pinSelectionInnerStroke)
                }

                val pinTipY = pinTopY + pinBodyHeightPx + pinTipHeightPx
                connectorTickPath.reset()
                connectorTickPath.moveTo(pinAnchorX, pinTipY)
                connectorTickPath.lineTo(pinAnchorX, rowBTop)
                drawPath(path = connectorTickPath, color = whiteColor, style = connectorTickStroke)
            }

            cStart = cEnd
        }

        // =========================================================================================
        // ROW B: Dynamic Selected Text / Sticker Bar Above Main Track (Only in S3 or S4)
        // =========================================================================================
        if (isRowBOpen && selectedOverlayId != null) {
            val selItem = ovlIndex.findById(selectedOverlayId)
            if (selItem != null) {
                val selStartUs = when (selItem.id) {
                    activeTrimOvlId -> activeTrimOvlStartUs
                    activeMoveOvlId -> activeMoveOvlStartUs
                    else -> selItem.startUs
                }
                val selEndUs = when (selItem.id) {
                    activeTrimOvlId -> activeTrimOvlEndUs
                    activeMoveOvlId -> activeMoveOvlEndUs
                    else -> selItem.endUs
                }
                val startX = zoomState.timeUsToX(selStartUs, offsetPx, halfWidthInt, pxPerUs)
                val endX = zoomState.timeUsToX(selEndUs, offsetPx, halfWidthInt, pxPerUs)
                val barW = endX - startX

                if (barW > 0f && (endX + handleWidthPx) >= -50f && (startX - handleWidthPx) <= size.width + 50f) {
                    val alpha = currentPush.coerceIn(0f, 1f)
                    val barH = rowBBarHeightPx * currentPush
                    val barTop = rowBTop
                    val barBottom = barTop + barH
                    val barR = cornerRadiusPx

                    val rawFillColor = when (selItem.type) {
                        LayerType.TEXT -> colorTextWarmOrange
                        LayerType.FILTER -> colorFilterCyan
                        LayerType.EFFECT -> colorEffectPurple
                        LayerType.MOSAIC -> colorMosaicAmber
                        LayerType.STICKER -> if (selItem.mediaPath.isNotEmpty()) colorStickerGreen else colorStickerTeal
                        else -> colorStickerTeal
                    }
                    val fillColor = if (alpha < 1f) rawFillColor.copy(alpha = rawFillColor.alpha * alpha) else rawFillColor
                    val currentWhite = if (alpha < 1f) whiteColor.copy(alpha = alpha) else whiteColor
                    val dividerColor = if (alpha < 1f) rowBDividerColor.copy(alpha = alpha) else rowBDividerColor

                    // 1. Solid Orange or Layer-colored main body strictly spanning exact duration [startX, endX] (flat inner edges)
                    buildClipCornerPath(
                        path = rowBBarPath,
                        left = startX,
                        top = barTop,
                        right = endX,
                        bottom = barBottom,
                        roundLeft = false,
                        roundRight = false,
                        radius = 0f
                    )
                    drawPath(path = rowBBarPath, color = fillColor)

                    // 2. Left Handle (<) attached outside the left edge: [startX - handleWidthPx, startX]
                    buildClipCornerPath(
                        path = rowBLeftHandlePath,
                        left = startX - handleWidthPx,
                        top = barTop,
                        right = startX,
                        bottom = barBottom,
                        roundLeft = true,
                        roundRight = false,
                        radius = barR
                    )
                    drawPath(path = rowBLeftHandlePath, color = fillColor)

                    // 3. Right Handle (>) attached outside the right edge: [endX, endX + handleWidthPx]
                    buildClipCornerPath(
                        path = rowBRightHandlePath,
                        left = endX,
                        top = barTop,
                        right = endX + handleWidthPx,
                        bottom = barBottom,
                        roundLeft = false,
                        roundRight = true,
                        radius = barR
                    )
                    drawPath(path = rowBRightHandlePath, color = fillColor)

                    // Crisp vertical inner edge | at startX forming < |
                    drawLine(
                        color = dividerColor,
                        start = Offset(startX, barTop),
                        end = Offset(startX, barBottom),
                        strokeWidth = 1f * density
                    )

                    // Crisp vertical inner edge | at endX forming | >
                    drawLine(
                        color = dividerColor,
                        start = Offset(endX, barTop),
                        end = Offset(endX, barBottom),
                        strokeWidth = 1f * density
                    )

                    // Crisp white < chevron centered inside left handle tab
                    val leftCenterX = startX - (handleWidthPx / 2f)
                    val barCenterY = barTop + barH / 2f
                    val chevHalfW = 2.4f * density
                    val chevHalfH = minOf(5f * density, barH * 0.25f)
                    rowBLeftChevronPath.reset()
                    rowBLeftChevronPath.moveTo(leftCenterX + chevHalfW, barCenterY - chevHalfH)
                    rowBLeftChevronPath.lineTo(leftCenterX - chevHalfW, barCenterY)
                    rowBLeftChevronPath.lineTo(leftCenterX + chevHalfW, barCenterY + chevHalfH)
                    drawPath(path = rowBLeftChevronPath, color = currentWhite, style = rowBChevronStroke)

                    // Crisp white > chevron centered inside right handle tab
                    val rightCenterX = endX + (handleWidthPx / 2f)
                    rowBRightChevronPath.reset()
                    rowBRightChevronPath.moveTo(rightCenterX - chevHalfW, barCenterY - chevHalfH)
                    rowBRightChevronPath.lineTo(rightCenterX + chevHalfW, barCenterY)
                    rowBRightChevronPath.lineTo(rightCenterX - chevHalfW, barCenterY + chevHalfH)
                    drawPath(path = rowBRightChevronPath, color = currentWhite, style = rowBChevronStroke)

                    // 4. Compact dark-brown/charcoal rounded pill (Color(0xCC3E2723), 3.dp radius) at top-right (endX - badgeWidth - 4.dp)
                    val durStr = durationBadgeCache.get((selEndUs - selStartUs).coerceAtLeast(0L))
                    val badgeW = 40f * density
                    val badgeH = 15f * density
                    val badgeLeft = endX - badgeW - (5f * density)
                    val badgeTop = barTop + (barH - badgeH) / 2f
                    val showDurationBadge = barH >= 16f * density && badgeLeft > startX + (12f * density)
                    if (showDurationBadge) {
                        clipRect(left = startX, top = barTop, right = endX, bottom = barBottom) {
                            drawRoundRect(
                                color = rowBBadgeColor,
                                topLeft = Offset(badgeLeft, badgeTop),
                                size = Size(badgeW, badgeH),
                                cornerRadius = badgeCornerRadius3dp
                            )
                            drawTextSafe(
                                textMeasurer = textMeasurer,
                                text = durStr,
                                x = badgeLeft + (4f * density),
                                y = badgeTop + (1.5f * density),
                                style = durationBadgeStyle
                            )
                        }
                    }

                    // 5. Text snippet centered vertically on left (startX + 7.dp), strictly clipped inside Pin Bar [startX, snippetClipRight]
                    val previewSnippet = when (selItem.type) {
                        LayerType.FILTER -> filterPresetName(selItem.filterPresetId)
                        LayerType.EFFECT -> effectPresetName(selItem.effectPresetId)
                        LayerType.TEXT -> {
                            val single = ovlIndex.getSingleLineText(selItem)
                            if (single.isNotBlank()) single else "Your Text"
                        }
                        LayerType.MOSAIC -> "Mosaic"
                        LayerType.STICKER -> {
                            val single = ovlIndex.getSingleLineText(selItem)
                            if (single.isNotBlank()) single else "Sticker"
                        }
                        else -> ""
                    }
                    if (barH >= 16f * density && previewSnippet.isNotEmpty()) {
                        val snippetX = startX + (7f * density)
                        val snippetClipRight = TimelineHitTester.computePinBarSnippetClipRight(
                            startX = startX,
                            endX = endX,
                            badgeLeft = badgeLeft,
                            showDurationBadge = showDurationBadge,
                            gapPx = 4f * density
                        )
                        if (snippetClipRight > snippetX + (2f * density)) {
                            clipRect(left = startX, top = barTop, right = snippetClipRight, bottom = barBottom) {
                                drawTextSafe(
                                    textMeasurer = textMeasurer,
                                    text = previewSnippet,
                                    x = snippetX,
                                    y = barTop + (barH - (14f * density)) / 2f,
                                    style = rowBTextStyle
                                )
                            }
                        }
                    }

                    // 5. Keyframe Diamonds (◆) centered vertically inside Row B bar
                    drawKeyframeDiamonds(
                        item = selItem,
                        barCenterY = barTop + barH / 2f,
                        alpha = alpha,
                        offsetPx = offsetPx,
                        halfWidthInt = halfWidthInt,
                        pxPerUs = pxPerUs,
                        tUs = tUs,
                        canvasWidth = size.width,
                        zoomState = zoomState,
                        density = density,
                        style = style,
                        paths = paths,
                        dragState = dragState,
                        itemStartUs = selStartUs,
                        itemEndUs = selEndUs,
                        playheadUs = actualPlayheadUs
                    )
                }
            }
        }

        // =========================================================================================
        // ROW C: Main Video Track, Cover Box & Mute Clip Audio (Unified equal height: 42.dp)
        // =========================================================================================
        val mainClipInsetPx = TimelineHitTester.MAIN_CLIP_VERTICAL_INSET_DP * density
        val mainClipTop = rowCTop + mainClipInsetPx
        val mainClipBottom = rowCBottom - mainClipInsetPx
        val mainClipHeight = mainClipBottom - mainClipTop
        val n = snapshot.main.n

        // Left of 0:00: Cover Box and Track Audio Mute (Requirement 2: >= 22.dp gap from clip 0)
        val clip0LeftX = zoomState.timeUsToX(0L, offsetPx, halfWidthInt, pxPerUs)
        val coverW = TimelineHitTester.COVER_BOX_WIDTH_DP * density
        val coverH = TimelineHitTester.COVER_BOX_HEIGHT_DP * density
        val coverRight = clip0LeftX - (TimelineHitTester.COVER_GAP_TO_CLIP0_DP * density)
        val coverLeft = coverRight - coverW
        val coverTop = rowCTop + (mainTrackHeightPx - coverH) / 2f
        val coverBottom = coverTop + coverH

        if (coverRight >= -100f && coverLeft <= size.width + 100f) {
            // Draw Cover card
            buildClipCornerPath(
                path = coverCardPath,
                left = coverLeft,
                top = coverTop,
                right = coverRight,
                bottom = coverBottom,
                roundLeft = true,
                roundRight = true,
                radius = cornerRadiusPx
            )

            val customCover = currentCustomCoverBitmap
            if (customCover != null) {
                clipPath(coverCardPath) {
                    drawImage(
                        image = customCover,
                        dstOffset = IntOffset(coverLeft.toInt(), coverTop.toInt()),
                        dstSize = IntSize(coverW.toInt(), coverH.toInt())
                    )
                }
                drawInsetRoundRectBorder(
                    color = Color(0x44FFFFFF),
                    left = coverLeft,
                    top = coverTop,
                    right = coverRight,
                    bottom = coverBottom,
                    cornerRadiusPx = cornerRadiusPx,
                    visibleStrokeWidthPx = unselectedVisibleBorderWidthPx,
                    visibleStroke = unselectedVisibleBorderStroke
                )
            } else {
                drawRoundRect(
                    color = colorCoverCardBg,
                    topLeft = Offset(coverLeft, coverTop),
                    size = Size(coverW, coverH),
                    cornerRadius = pipLineCornerRadius
                )
                drawInsetRoundRectBorder(
                    color = Color(0x33FFFFFF),
                    left = coverLeft,
                    top = coverTop,
                    right = coverRight,
                    bottom = coverBottom,
                    cornerRadiusPx = cornerRadiusPx,
                    visibleStrokeWidthPx = unselectedVisibleBorderWidthPx,
                    visibleStroke = unselectedVisibleBorderStroke
                )

                // Vector landscape icon: Sun + Mountains (scaled proportionally to coverW x coverH)
                drawCircle(
                    color = Color(0xCCFFFFFF),
                    radius = coverW * 0.055f,
                    center = Offset(coverLeft + coverW * 0.31f, coverTop + coverH * 0.27f)
                )

                coverLandscapePath.reset()
                coverLandscapePath.moveTo(coverLeft + coverW * 0.19f, coverTop + coverH * 0.56f)
                coverLandscapePath.lineTo(coverLeft + coverW * 0.39f, coverTop + coverH * 0.35f)
                coverLandscapePath.lineTo(coverLeft + coverW * 0.55f, coverTop + coverH * 0.49f)
                coverLandscapePath.lineTo(coverLeft + coverW * 0.68f, coverTop + coverH * 0.37f)
                coverLandscapePath.lineTo(coverLeft + coverW * 0.81f, coverTop + coverH * 0.56f)
                coverLandscapePath.close()
                drawPath(path = coverLandscapePath, color = Color(0x99FFFFFF))
            }

            // Cover Edit Pencil Badge: rememberVectorPainter(Icons.Default.Edit) inside dark bottom-right corner badge of Cover box
            val pencilBadgeW = 15f * density
            val pencilBadgeH = 15f * density
            val pencilBadgeLeft = coverRight - pencilBadgeW - (2.5f * density)
            val pencilBadgeTop = coverBottom - pencilBadgeH - (2.5f * density)
            drawRoundRect(
                color = Color(0xCC121216),
                topLeft = Offset(pencilBadgeLeft, pencilBadgeTop),
                size = Size(pencilBadgeW, pencilBadgeH),
                cornerRadius = pencilBadgeCornerRadius
            )

            val pIconX = pencilBadgeLeft + (pencilBadgeW - editPencilIconSize.width) / 2f
            val pIconY = pencilBadgeTop + (pencilBadgeH - editPencilIconSize.height) / 2f
            translate(left = pIconX, top = pIconY) {
                with(editPencilPainter) {
                    draw(size = editPencilIconSize, colorFilter = whiteColorFilter)
                }
            }

            // "Cover" text label at bottom-left
            drawTextSafe(
                textMeasurer = textMeasurer,
                text = "Cover",
                x = coverLeft + (4.5f * density),
                y = coverBottom - (14f * density),
                style = coverLabelStyle
            )

            // Track Audio Mute Button (placed to the left of Cover card with 10.dp gap, unified Row C height)
            val muteBtnW = TimelineHitTester.MUTE_BTN_SIZE_DP * density
            val muteBtnH = TimelineHitTester.MUTE_BTN_SIZE_DP * density
            val muteBtnRight = coverLeft - (TimelineHitTester.MUTE_TO_COVER_GAP_DP * density)
            val muteBtnLeft = muteBtnRight - muteBtnW
            val muteBtnTop = rowCTop + (mainTrackHeightPx - muteBtnH) / 2f
            val muteBtnBottom = muteBtnTop + muteBtnH
            val isMuted = currentIsMainTrackMuted

            drawRoundRect(
                color = muteBtnCardBg,
                topLeft = Offset(muteBtnLeft, muteBtnTop),
                size = Size(muteBtnW, muteBtnH),
                cornerRadius = pipLineCornerRadius
            )
            drawInsetRoundRectBorder(
                color = if (isMuted) Color(0x66FF453A) else muteBtnBorderColor,
                left = muteBtnLeft,
                top = muteBtnTop,
                right = muteBtnRight,
                bottom = muteBtnBottom,
                cornerRadiusPx = cornerRadiusPx,
                visibleStrokeWidthPx = unselectedVisibleBorderWidthPx,
                visibleStroke = unselectedVisibleBorderStroke
            )

            // Official Google Material Icons for Mute/Unmute centered cleanly inside Mute card
            val iconX = muteBtnLeft + (muteBtnW - muteIconSize.width) / 2f
            val iconY = muteBtnTop + (7f * density)
            val activePainter = if (isMuted) volumeOffPainter else volumeUpPainter
            val activeFilter = if (isMuted) mutedColorFilter else whiteColorFilter

            translate(left = iconX, top = iconY) {
                with(activePainter) {
                    draw(size = muteIconSize, colorFilter = activeFilter)
                }
            }

            val muteLabelText = if (isMuted) "Unmute clip\naudio" else "Mute clip\naudio"
            val muteLabelLayout = textLayoutCache.getOrMeasure(textMeasurer, muteLabelText, muteLabelStyle, 2)
            val muteLabelX = muteBtnLeft + ((muteBtnW - muteLabelLayout.size.width) / 2f).coerceAtLeast(1f * density)
            drawTextSafe(
                textMeasurer = textMeasurer,
                text = muteLabelText,
                x = muteLabelX,
                y = iconY + muteIconSize.height + (3f * density),
                style = muteLabelStyle,
                maxLines = 2
            )
        }

        // Draw Main Clips
        if (n > 0) {
            val k0 = maxOf(0, snapshot.main.lastStartAtOrBefore(leftMs) - 1)
            val k1 = minOf(n - 1, snapshot.main.lastStartAtOrBefore(rightMs) + 1)

            val nowRevealUptimeMs = android.os.SystemClock.uptimeMillis()
            val clipMaps = clipMapCache.getMaps(snapshot.project.clips)
            val canvasW = size.width
            val showPlaceholderHighlight = !isFastFlingNow &&
                currentThumbTier > com.flowcut.app.ui.media.ThumbnailTier.LOW

            val selectedK = (currentSelection as? TimelineSelection.ClipSelected)?.index ?: -1
            for (k in k0..k1) {
                val clipStartMs = snapshot.main.startMs[k]
                val clipEndMs = snapshot.main.endMs[k]
                val clipStartUs = msToUs(clipStartMs)
                val clipEndUs = msToUs(clipEndMs)
                val leftX = zoomState.timeUsToX(clipStartUs, offsetPx, halfWidthInt, pxPerUs)
                val rightX = zoomState.timeUsToX(clipEndUs, offsetPx, halfWidthInt, pxPerUs)
                val clipWidth = rightX - leftX
                if (clipWidth <= 0f) continue

                val clipObj = snapshot.project.clips.getOrNull(k)
                val clipMediaPath = clipObj?.path.orEmpty()
                val activeClipMap = if (k < clipMaps.size) clipMaps[k] else null
                val clipDurationUs = (clipEndUs - clipStartUs).coerceAtLeast(0L)
                val isStillClip = clipObj?.isStill == true
                val speedNum = activeClipMap?.speedNum ?: 100
                val speedDen = activeClipMap?.speedDen ?: 100
                val clipInUs = activeClipMap?.inUs ?: 0L
                val rawClipOutUs = activeClipMap?.outUs ?: clipDurationUs
                val clipOutUs = if (rawClipOutUs > clipInUs) rawClipOutUs else clipInUs + clipDurationUs
                val segCount = if (clipMediaPath.isNotEmpty()) {
                    com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeSourceAnchoredSegmentCount(
                        clipInUs = clipInUs,
                        clipOutUs = clipOutUs,
                        isStill = isStillClip,
                        speedNum = speedNum
                    )
                } else 0

                val useRectClip = (leftX < -cornerRadiusPx && rightX > canvasW + cornerRadiusPx)
                if (!useRectClip) {
                    buildClipCornerPath(
                        path = clipPath,
                        left = leftX,
                        top = mainClipTop,
                        right = rightX,
                        bottom = mainClipBottom,
                        roundLeft = true,
                        roundRight = true,
                        radius = cornerRadiusPx
                    )
                }

                if (clipMediaPath.isEmpty() || segCount <= 0) {
                    drawRoundRect(
                        color = clipBgColor,
                        topLeft = Offset(leftX, mainClipTop),
                        size = Size(clipWidth, mainClipHeight),
                        cornerRadius = pipLineCornerRadius
                    )
                }

                clipRectOrPath(
                    useRectClip = useRectClip,
                    rectLeft = 0f,
                    rectTop = mainClipTop,
                    rectRight = canvasW,
                    rectBottom = mainClipBottom,
                    path = clipPath
                ) {
                    // Fixed-Size, Zoom-Adaptive Filmstrip Thumbnails (Rule R10 zero-allocation).
                    if (clipMediaPath.isNotEmpty() && segCount > 0) {
                        val cellHInt = maxOf(1, kotlin.math.ceil(mainClipHeight.toDouble()).toInt() + 1)
                        val cellTopInt = mainClipTop.toInt()
                        val fixedTileW = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeFixedTileWidthPx(
                            mainClipHeight
                        )
                        val tileWInt = maxOf(1, fixedTileW.toInt())

                        val slot0 = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotStart(
                            clipLeftX = leftX,
                            viewportLeftX = 0f,
                            tileWidthPx = fixedTileW
                        )
                        val slot1 = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotEnd(
                            clipLeftX = leftX,
                            clipRightX = rightX,
                            viewportRightX = canvasW,
                            tileWidthPx = fixedTileW
                        )

                        for (slotIdx in slot0..slot1) {
                            val tileLeftX = leftX + slotIdx * fixedTileW
                            val tileRightX = tileLeftX + fixedTileW
                            if (tileLeftX >= rightX || tileRightX <= 0f || tileLeftX >= canvasW) continue

                            val sampleUs = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeSourceAnchoredSlotSampleUs(
                                slotIndex = slotIdx,
                                tileWidthPx = fixedTileW,
                                pxPerUs = pxPerUs,
                                clipInUs = clipInUs,
                                clipOutUs = clipOutUs,
                                speedNum = speedNum,
                                speedDen = speedDen,
                                isStill = isStillClip
                            )
                            val thumb = thumbnailService.peekExact(clipMediaPath, sampleUs)
                            val revealAlpha = if (thumb != null) {
                                thumbnailService.peekRevealAlpha(clipMediaPath, sampleUs, nowRevealUptimeMs)
                            } else {
                                0f
                            }

                            // Show lightweight uniform placeholder while loading or fading in
                            if (thumb == null || revealAlpha < 1f) {
                                val phLeft = maxOf(tileLeftX, 0f)
                                val phRight = minOf(minOf(tileRightX, rightX), canvasW)
                                val phW = phRight - phLeft
                                if (phW > 0f) {
                                    drawRect(
                                        color = thumbPlaceholderBgColor,
                                        topLeft = Offset(phLeft, mainClipTop),
                                        size = Size(phW, mainClipHeight)
                                    )
                                    if (showPlaceholderHighlight) {
                                        drawRect(
                                            color = thumbPlaceholderHighlightColor,
                                            topLeft = Offset(phLeft, mainClipTop),
                                            size = Size(phW, mainClipHeight * 0.38f)
                                        )
                                    }
                                    if (tileLeftX >= 0f && tileLeftX <= canvasW) {
                                        drawLine(
                                            color = thumbPlaceholderDividerColor,
                                            start = Offset(tileLeftX, mainClipTop),
                                            end = Offset(tileLeftX, mainClipBottom),
                                            strokeWidth = 1f
                                        )
                                    }
                                }
                            }

                            if (thumb != null && revealAlpha > 0.01f) {
                                val imgW = thumb.width
                                val imgH = thumb.height
                                if (imgW > 0 && imgH > 0) {
                                    val srcW: Int
                                    val srcH: Int
                                    val srcX: Int
                                    val srcY: Int
                                    if (imgW.toLong() * cellHInt > imgH.toLong() * tileWInt) {
                                        srcH = imgH
                                        srcW = ((imgH.toLong() * tileWInt) / cellHInt).toInt().coerceIn(1, imgW)
                                        srcX = (imgW - srcW) / 2
                                        srcY = 0
                                    } else {
                                        srcW = imgW
                                        srcH = ((imgW.toLong() * cellHInt) / tileWInt).toInt().coerceIn(1, imgH)
                                        srcX = 0
                                        srcY = (imgH - srcH) / 2
                                    }
                                    drawImage(
                                        image = thumb,
                                        srcOffset = IntOffset(srcX, srcY),
                                        srcSize = IntSize(srcW, srcH),
                                        dstOffset = IntOffset(tileLeftX.toInt(), cellTopInt),
                                        dstSize = IntSize(tileWInt + 1, cellHInt),
                                        alpha = revealAlpha
                                    )
                                }
                            }
                        }
                    }

                    val clipTitleLeft = leftX + 8f * density
                    if (clipTitleLeft < rightX - 16f * density && clipTitleLeft > -64f * density && clipTitleLeft < canvasW) {
                        val title = clipTitleCache.get(k)
                        drawTextSafe(
                            textMeasurer = textMeasurer,
                            text = title,
                            x = clipTitleLeft,
                            y = mainClipTop + 4f * density,
                            style = clipLabelStyle
                        )
                    }

                    // Lightweight zero-allocation "REV" badge on reversed clips
                    if (clipObj?.isReversed == true) {
                        val revW = 24f * density
                        val revH = 12.5f * density
                        val revLeft = rightX - revW - (5f * density)
                        val revTop = mainClipTop + (3.5f * density)
                        if (revLeft > leftX + (4f * density) && revLeft < canvasW && (revLeft + revW) > 0f) {
                            drawRoundRect(
                                color = revBadgeBgColor,
                                topLeft = Offset(revLeft, revTop),
                                size = Size(revW, revH),
                                cornerRadius = pipLineCornerRadius
                            )
                            drawTextSafe(
                                textMeasurer = textMeasurer,
                                text = "REV",
                                x = revLeft + (3.5f * density),
                                y = revTop + (1f * density),
                                style = revBadgeTextStyle
                            )
                        }
                    }

                    // Audio Waveform overlay on Main Clip (Batched single Path, linear time stepping, ZERO TimeMap alloc)
                    if (clipMediaPath.isNotEmpty() && pxPerUs > 0.0) {
                        val clipWave = waveformService.peek(clipMediaPath)
                        if (clipWave != null && clipWave.peaks.isNotEmpty()) {
                            val waveBaseY = mainClipBottom - (2.5f * density)
                            val maxWaveH = 18f * density
                            val waveStepPx = adaptiveWaveStepPx
                            val waveOriginX = leftX + (2f * density)
                            val waveEndX = minOf(rightX - (2f * density), canvasW + waveStepPx)
                            val minVisX = maxOf(waveOriginX, -waveStepPx)
                            val firstStepIdx = if (minVisX > waveOriginX) {
                                kotlin.math.ceil(((minVisX - waveOriginX) / waveStepPx).toDouble()).toInt()
                            } else 0
                            var waveX = waveOriginX + firstStepIdx * waveStepPx
                            if (waveX <= waveEndX) {
                                waveformScratchPath.rewind()
                                var waveTimeAcc = zoomState.xToTimeUs(waveX, offsetPx, halfWidthInt, pxPerUs).toDouble()
                                val waveDtUs = waveStepPx.toDouble() / pxPerUs
                                val samplesPerSec = clipWave.samplesPerSec
                                val peaks = clipWave.peaks
                                val maxPeakIdx = peaks.lastIndex
                                val minBarH = 1.5f * density
                                while (waveX <= waveEndX) {
                                    val localUs = (waveTimeAcc.roundToLong() - clipStartUs).coerceAtLeast(0L)
                                    val sourceUs = activeClipMap?.sourceUs(localUs) ?: localUs
                                    val peakIdx = ((sourceUs * samplesPerSec) / 1_000_000L).toInt().coerceIn(0, maxPeakIdx)
                                    val peakVal = peaks[peakIdx]
                                    val barH = maxOf(minBarH, peakVal * maxWaveH)
                                    waveformScratchPath.moveTo(waveX, waveBaseY - barH)
                                    waveformScratchPath.lineTo(waveX, waveBaseY)
                                    waveX += waveStepPx
                                    waveTimeAcc += waveDtUs
                                }
                                drawPath(
                                    path = waveformScratchPath,
                                    color = colorSoundWaveformTick,
                                    style = mainClipWaveStroke
                                )
                            }
                        }
                    }
                }

                if (selectedK != k) {
                    drawInsetRoundRectBorder(
                        color = clipBorderColor,
                        left = leftX,
                        top = mainClipTop,
                        right = rightX,
                        bottom = mainClipBottom,
                        cornerRadiusPx = cornerRadiusPx,
                        visibleStrokeWidthPx = unselectedVisibleBorderWidthPx,
                        visibleStroke = unselectedVisibleBorderStroke
                    )
                }
            }

            // Dedicated Pass: Selected Clip Crisp White Border & External Trim Handles
            if (selectedK in 0 until n) {
                val selClipStartUs = msToUs(snapshot.main.startMs[selectedK])
                val selClipEndUs = msToUs(snapshot.main.endMs[selectedK])
                val sLeftX = zoomState.timeUsToX(selClipStartUs, offsetPx, halfWidthInt, pxPerUs)
                val sRightX = zoomState.timeUsToX(selClipEndUs, offsetPx, halfWidthInt, pxPerUs)
                val sClipWidth = sRightX - sLeftX

                if (sClipWidth > 0f && sRightX >= -handleWidthPx && sLeftX <= canvasW + handleWidthPx) {
                    drawInsetRoundRectBorder(
                        color = whiteColor,
                        left = sLeftX,
                        top = mainClipTop,
                        right = sRightX,
                        bottom = mainClipBottom,
                        cornerRadiusPx = cornerRadiusPx,
                        visibleStrokeWidthPx = mainSelVisibleBorderWidthPx,
                        visibleStroke = mainSelVisibleBorderStroke
                    )

                    val clipCenterY = (mainClipTop + mainClipBottom) / 2f
                    val handleTop = clipCenterY - handleHeightPx / 2f
                    val handleBottom = clipCenterY + handleHeightPx / 2f
                    val r = minOf(handleCornerRadiusPx, handleWidthPx / 2f, (handleBottom - handleTop) / 2f)

                    // Left Handle Tab (<)
                    val leftHandleLeft = sLeftX - handleWidthPx
                    val leftHandleRight = sLeftX + 1f
                    leftHandlePath.reset()
                    leftHandlePath.moveTo(leftHandleRight, handleTop)
                    leftHandlePath.lineTo(leftHandleLeft + r, handleTop)
                    leftHandlePath.quadraticTo(leftHandleLeft, handleTop, leftHandleLeft, handleTop + r)
                    leftHandlePath.lineTo(leftHandleLeft, handleBottom - r)
                    leftHandlePath.quadraticTo(leftHandleLeft, handleBottom, leftHandleLeft + r, handleBottom)
                    leftHandlePath.lineTo(leftHandleRight, handleBottom)
                    leftHandlePath.close()
                    drawPath(path = leftHandlePath, color = whiteColor)

                    // Right Handle Tab (>)
                    val rightHandleLeft = sRightX - 1f
                    val rightHandleRight = sRightX + handleWidthPx
                    rightHandlePath.reset()
                    rightHandlePath.moveTo(rightHandleLeft, handleTop)
                    rightHandlePath.lineTo(rightHandleRight - r, handleTop)
                    rightHandlePath.quadraticTo(rightHandleRight, handleTop, rightHandleRight, handleTop + r)
                    rightHandlePath.lineTo(rightHandleRight, handleBottom - r)
                    rightHandlePath.quadraticTo(rightHandleRight, handleBottom, rightHandleRight - r, handleBottom)
                    rightHandlePath.lineTo(rightHandleLeft, handleBottom)
                    rightHandlePath.close()
                    drawPath(path = rightHandlePath, color = whiteColor)

                    val leftCenterX = sLeftX - (handleWidthPx / 2f)
                    leftChevronPath.reset()
                    leftChevronPath.moveTo(leftCenterX + chevronHalfWPx, clipCenterY - chevronHalfHPx)
                    leftChevronPath.lineTo(leftCenterX - chevronHalfWPx, clipCenterY)
                    leftChevronPath.lineTo(leftCenterX + chevronHalfWPx, clipCenterY + chevronHalfHPx)
                    drawPath(path = leftChevronPath, color = chevronColor, style = chevronStroke)

                    val rightCenterX = sRightX + (handleWidthPx / 2f)
                    rightChevronPath.reset()
                    rightChevronPath.moveTo(rightCenterX - chevronHalfWPx, clipCenterY - chevronHalfHPx)
                    rightChevronPath.lineTo(rightCenterX + chevronHalfWPx, clipCenterY)
                    rightChevronPath.lineTo(rightCenterX - chevronHalfWPx, clipCenterY + chevronHalfHPx)
                    drawPath(path = rightChevronPath, color = chevronColor, style = chevronStroke)

                    // Subtle Main-Clip Keyframe Diamond Markers on the selected clip (zero heap allocations)
                    val selClipId = snapshot.project.clips.getOrNull(selectedK)?.id
                    val mainKfs = if (selClipId != null) {
                        com.flowcut.app.engine.RenderStateStore.clipKeyframes[selClipId]
                    } else null
                    if (mainKfs != null && mainKfs.isNotEmpty()) {
                        val activeMainKfIdx = KeyframeOps.findClosestIndex(
                            mainKfs,
                            tUs - selClipStartUs,
                            EditorViewModel.KEYFRAME_MATCH_TOLERANCE_US
                        )
                        val markerY = mainClipBottom - (9f * density)
                        for (mk in mainKfs.indices) {
                            val kfTimeUs = selClipStartUs + mainKfs[mk].offsetUs
                            if (kfTimeUs < selClipStartUs || kfTimeUs > selClipEndUs) continue
                            val kfX = zoomState.timeUsToX(kfTimeUs, offsetPx, halfWidthInt, pxPerUs)
                            if (kfX >= -20f && kfX <= canvasW + 20f) {
                                val isActiveKf = (mk == activeMainKfIdx)
                                val dRadius = (if (isActiveKf) 5.0f else 3.8f) * density
                                paths.keyframeDiamondPath.reset()
                                paths.keyframeDiamondPath.moveTo(kfX, markerY - dRadius)
                                paths.keyframeDiamondPath.lineTo(kfX + dRadius, markerY)
                                paths.keyframeDiamondPath.lineTo(kfX, markerY + dRadius)
                                paths.keyframeDiamondPath.lineTo(kfX - dRadius, markerY)
                                paths.keyframeDiamondPath.close()

                                drawPath(
                                    path = paths.keyframeDiamondPath,
                                    color = if (isActiveKf) TimelineCanvasPalette.keyframeActiveFillColor else TimelineCanvasPalette.keyframeInactiveFillColor
                                )
                                drawPath(
                                    path = paths.keyframeDiamondPath,
                                    color = if (isActiveKf) TimelineCanvasPalette.keyframeActiveStrokeColor else TimelineCanvasPalette.keyframeInactiveStrokeColor,
                                    style = if (isActiveKf) style.keyframeGlowStroke else style.keyframeDiamondStroke
                                )
                            }
                        }
                    }

                    // Zero-allocation Main-Clip Volume Keyframe Diamond Markers
                    val mainVolKfs = if (selClipId != null) {
                        com.flowcut.app.engine.RenderStateStore.clipVolumeKeyframes[selClipId]
                    } else null
                    if (mainVolKfs != null && mainVolKfs.isNotEmpty()) {
                        val localMs = usToMs((tUs - selClipStartUs).coerceAtLeast(0L))
                        val activeVolKfIdx = com.flowcut.app.engine.AudioVolumeKeyframeMath.findKeyframeIndexNear(
                            mainVolKfs,
                            localMs
                        )
                        val volMarkerY = if (mainKfs != null && mainKfs.isNotEmpty()) {
                            mainClipBottom - (19f * density)
                        } else {
                            mainClipBottom - (9f * density)
                        }
                        for (vk in mainVolKfs.indices) {
                            val kfTimeUs = selClipStartUs + msToUs(mainVolKfs[vk].localTimeMs)
                            if (kfTimeUs < selClipStartUs || kfTimeUs > selClipEndUs) continue
                            val kfX = zoomState.timeUsToX(kfTimeUs, offsetPx, halfWidthInt, pxPerUs)
                            if (kfX >= -20f && kfX <= canvasW + 20f) {
                                val isActiveVk = (vk == activeVolKfIdx)
                                val dRadius = (if (isActiveVk) 4.8f else 3.6f) * density
                                paths.keyframeDiamondPath.reset()
                                paths.keyframeDiamondPath.moveTo(kfX, volMarkerY - dRadius)
                                paths.keyframeDiamondPath.lineTo(kfX + dRadius, volMarkerY)
                                paths.keyframeDiamondPath.lineTo(kfX, volMarkerY + dRadius)
                                paths.keyframeDiamondPath.lineTo(kfX - dRadius, volMarkerY)
                                paths.keyframeDiamondPath.close()

                                drawPath(
                                    path = paths.keyframeDiamondPath,
                                    color = if (isActiveVk) TimelineCanvasPalette.volumeKeyframeActiveFillColor else TimelineCanvasPalette.volumeKeyframeFillColor
                                )
                                drawPath(
                                    path = paths.keyframeDiamondPath,
                                    color = if (isActiveVk) TimelineCanvasPalette.keyframeActiveStrokeColor else TimelineCanvasPalette.keyframeInactiveStrokeColor,
                                    style = if (isActiveVk) style.keyframeGlowStroke else style.keyframeDiamondStroke
                                )
                            }
                        }
                    }
                }
            }

            // Dedicated Pass: Transition Junction Badges (Row C, 20.dp x 20.dp, 4.dp corner radius)
            // Zero-alloc collision suppression (Rule R10): hides any badge colliding with the selected
            // clip's left/right trim handles OR crowding another visible transition button.
            if (n > 1) {
                val junctionCenterY = rowCTop + (mainTrackHeightPx / 2f)
                val selectedJunctionIdx = (currentSelection as? TimelineSelection.JunctionSelected)?.index
                    ?: (currentSelection as? TimelineSelection.TransitionClicked)?.junctionIndex ?: -1
                val hasSelectedClip = selectedK in 0 until n
                val selLeftX = if (hasSelectedClip) {
                    zoomState.timeUsToX(msToUs(snapshot.main.startMs[selectedK]), offsetPx, halfWidthInt, pxPerUs)
                } else 0f
                val selRightX = if (hasSelectedClip) {
                    zoomState.timeUsToX(msToUs(snapshot.main.endMs[selectedK]), offsetPx, halfWidthInt, pxPerUs)
                } else 0f

                var selectedJunctionVisible = false
                var selectedJunctionX = Float.NaN
                if (selectedJunctionIdx in 0 until (n - 1)) {
                    val blockedBySelectedClip = hasSelectedClip &&
                        (selectedJunctionIdx == selectedK - 1 || selectedJunctionIdx == selectedK)
                    if (!blockedBySelectedClip) {
                        val selCenterMs = (snapshot.main.startMs[selectedJunctionIdx + 1] + snapshot.main.endMs[selectedJunctionIdx]) / 2L
                        val selJx = zoomState.timeUsToX(msToUs(selCenterMs), offsetPx, halfWidthInt, pxPerUs)
                        if (!hasSelectedClip || !TimelineHitTester.collidesWithSelectedClipHandles(
                                junctionX = selJx,
                                selectedLeftX = selLeftX,
                                selectedRightX = selRightX,
                                handleWidthPx = handleWidthPx,
                                junctionHalfBoxPx = junctionHalfBoxPx,
                                clearancePx = junctionHandleClearancePx
                            )
                        ) {
                            selectedJunctionVisible = true
                            selectedJunctionX = selJx
                        }
                    }
                }

                // Strict viewport virtualization: only evaluate junctions bordering visible clips [k0..k1]
                val jStart = maxOf(0, k0 - 1)
                val jEnd = minOf(n - 2, k1)
                var lastVisibleJx = Float.NEGATIVE_INFINITY
                for (j in jStart..jEnd) {
                    if (hasSelectedClip && (j == selectedK - 1 || j == selectedK)) {
                        continue
                    }
                    val centerMs = (snapshot.main.startMs[j + 1] + snapshot.main.endMs[j]) / 2L
                    val jx = zoomState.timeUsToX(msToUs(centerMs), offsetPx, halfWidthInt, pxPerUs)
                    if (jx < -50f || jx > size.width + 50f) {
                        continue
                    }
                    if (hasSelectedClip && TimelineHitTester.collidesWithSelectedClipHandles(
                            junctionX = jx,
                            selectedLeftX = selLeftX,
                            selectedRightX = selRightX,
                            handleWidthPx = handleWidthPx,
                            junctionHalfBoxPx = junctionHalfBoxPx,
                            clearancePx = junctionHandleClearancePx
                        )
                    ) {
                        continue
                    }
                    if (j != selectedJunctionIdx && selectedJunctionVisible && abs(jx - selectedJunctionX) < junctionMinSpacingPx) {
                        continue
                    }
                    if (jx - lastVisibleJx < junctionMinSpacingPx) {
                        continue
                    }
                    lastVisibleJx = jx

                    if (jx in -50f..size.width + 50f) {
                        val isEligible = snapshot.main.isTransitionEligible(j)
                        val jType = if (isEligible) (snapshot.main.types.getOrNull(j) ?: TransitionType.NONE) else TransitionType.NONE
                        val isJunctionSelected = isEligible && selectedJunctionIdx == j
                        val hasTransition = isEligible && jType != TransitionType.NONE
                        val jBg = when {
                            !isEligible -> junctionDisabledBg
                            hasTransition -> junctionActivePinkBg
                            else -> junctionCharcoalBg
                        }
                        val jBorderColor = if (isEligible) whiteColor else junctionDisabledBorderColor
                        val jIconColor = if (isEligible) whiteColor else junctionDisabledIconColor

                        val boxTopLeft = Offset(jx - junctionHalfBoxPx, junctionCenterY - junctionHalfBoxPx)
                        drawRoundRect(
                            color = jBg,
                            topLeft = boxTopLeft,
                            size = junctionBoxSize,
                            cornerRadius = junctionCornerRadius
                        )
                        drawRoundRect(
                            color = jBorderColor,
                            topLeft = boxTopLeft,
                            size = junctionBoxSize,
                            cornerRadius = junctionCornerRadius,
                            style = if (isJunctionSelected) junctionSelectedBorderStroke else junctionBoxBorderStroke
                        )

                        if (hasTransition) {
                            // Crisp white bowtie / transition icon
                            val leftX = jx - junctionHalfBoxPx + slashInsetPx
                            val rightX = jx + junctionHalfBoxPx - slashInsetPx
                            val topY = junctionCenterY - junctionHalfBoxPx + slashInsetPx
                            val bottomY = junctionCenterY + junctionHalfBoxPx - slashInsetPx
                            junctionBowtiePath.reset()
                            junctionBowtiePath.moveTo(leftX, topY)
                            junctionBowtiePath.lineTo(rightX, bottomY)
                            junctionBowtiePath.lineTo(leftX, bottomY)
                            junctionBowtiePath.lineTo(rightX, topY)
                            junctionBowtiePath.close()
                            drawPath(junctionBowtiePath, color = jIconColor)
                        } else {
                            // Crisp white diagonal slash (dimmed when disabled)
                            drawLine(
                                color = jIconColor,
                                start = Offset(jx + junctionHalfBoxPx - slashInsetPx, junctionCenterY - junctionHalfBoxPx + slashInsetPx),
                                end = Offset(jx - junctionHalfBoxPx + slashInsetPx, junctionCenterY + junctionHalfBoxPx - slashInsetPx),
                                strokeWidth = slashStrokeWidthPx,
                                cap = StrokeCap.Round
                            )
                        }
                    }
                }
            }
        }

        // =========================================================================================
        // ROW D: Fixed 4-Row Area Below Main Track (PIP / Audio / Collapsed)
        // =========================================================================================
        if (isPipExpanded) {
            // Expanded 4 PIP Rows — Single-pass over overlayItems (P7) + Aspect-preserving cached tiles (Rule R10)
            var selPipItem: OverlayItem? = null
            var selPipSX = 0f
            var selPipEX = 0f
            var selPipStartUs = 0L
            var selPipEndUs = 0L
            var selPipLaneTop = rowDTop
            val draggedId = draggedOverlayId.value
            val pipNowRevealUptimeMs = android.os.SystemClock.uptimeMillis()
            val pipRowHInt = maxOf(1, kotlin.math.ceil(lowerRowHeightPx.toDouble()).toInt())
            val pipCanvasW = size.width
            val pipShowPlaceholderHighlight = !isFastFlingNow &&
                currentThumbTier > com.flowcut.app.ui.media.ThumbnailTier.LOW
            val maxPipDurationUs = ovlIndex.maxPipDurationUs
            val pipItems = ovlIndex.pipItems

            // PASS 1: Draw all visible PIP bars across lanes 0..3 in a single pass
            for (itemIdx in pipItems.indices) {
                val item = pipItems[itemIdx]
                val lane = (if (item.id == activeMoveOvlId) activeMoveOvlLane else item.laneIndex).coerceIn(0, 3)
                val laneTop = rowDTop + (lane * lowerRowStepPx)
                val laneBottom = laneTop + lowerRowHeightPx

                val itemStartUs = when (item.id) {
                    activeTrimOvlId -> activeTrimOvlStartUs
                    activeMoveOvlId -> activeMoveOvlStartUs
                    else -> item.startUs
                }
                val itemEndUs = when (item.id) {
                    activeTrimOvlId -> activeTrimOvlEndUs
                    activeMoveOvlId -> activeMoveOvlEndUs
                    else -> item.endUs
                }
                if (itemEndUs < pinCullLeftUs || itemStartUs > pinCullRightUs) continue

                val sX = zoomState.timeUsToX(itemStartUs, offsetPx, halfWidthInt, pxPerUs)
                val eX = zoomState.timeUsToX(itemEndUs, offsetPx, halfWidthInt, pxPerUs)
                val itemW = eX - sX
                if (itemW <= 0f || eX < -handleWidthPx || sX > pipCanvasW + handleWidthPx) continue

                val isSelectedPip = (focus is TimelineFocusState.S2_PIP_ITEM && focus.itemId == item.id)
                if (isSelectedPip) {
                    selPipItem = item
                    selPipSX = sX
                    selPipEX = eX
                    selPipStartUs = itemStartUs
                    selPipEndUs = itemEndUs
                    selPipLaneTop = laneTop
                }

                if (item.id == draggedId) {
                    drawRoundRect(
                        color = whiteColor,
                        topLeft = Offset(sX - 1.5f * density, laneTop - 1.5f * density),
                        size = Size(itemW + 3f * density, (laneBottom - laneTop) + 3f * density),
                        cornerRadius = pipLineCornerRadius,
                        style = draggedGlowStroke
                    )
                }

                val isTimelineInMotion = playhead.mode == PlayMode.PLAYING ||
                    playhead.mode == PlayMode.SCRUBBING ||
                    playhead.mode == PlayMode.FLINGING
                val pipUseRectClip = isTimelineInMotion || (sX < -cornerRadiusPx && eX > pipCanvasW + cornerRadiusPx)
                if (!pipUseRectClip) {
                    buildClipCornerPath(
                        path = pipLaneCardPath,
                        left = sX,
                        top = laneTop,
                        right = eX,
                        bottom = laneBottom,
                        roundLeft = true,
                        roundRight = true,
                        radius = cornerRadiusPx
                    )
                }

                if (item.mediaPath.isEmpty()) {
                    drawRoundRect(
                        color = colorPipExpandedBg,
                        topLeft = Offset(sX, laneTop),
                        size = Size(itemW, lowerRowHeightPx),
                        cornerRadius = pipLineCornerRadius
                    )
                }

                clipRectOrPath(
                    useRectClip = pipUseRectClip,
                    rectLeft = maxOf(sX, 0f),
                    rectTop = laneTop,
                    rectRight = minOf(eX, pipCanvasW),
                    rectBottom = laneBottom,
                    path = pipLaneCardPath
                ) {

                    if (item.mediaPath.isNotEmpty()) {
                        // Use committed duration for cache-key lookup so live edge dragging reuses
                        // the exact already-generated 1..3 thumbnails without triggering new decodes.
                        val stableDurationUs = (item.endUs - item.startUs).coerceAtLeast(0L)
                        val isImagePip = (item.type == LayerType.IMAGE)
                        val generatedCount = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computePipGeneratedThumbnailCount(
                            pipDurationUs = stableDurationUs,
                            maxPipDurationUs = maxPipDurationUs,
                            isImage = isImagePip
                        )
                        val sample0Us = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computePipThumbnailTimestampUs(
                            slotIndex = 0,
                            totalCount = generatedCount,
                            pipDurationUs = stableDurationUs,
                            sourceInUs = item.sourceInUs,
                            naturalDurationUs = item.naturalDurationUs,
                            speed = item.speed,
                            isImage = isImagePip
                        )
                        val thumb0 = thumbnailService.peekExact(item.mediaPath, sample0Us)
                        val aspectW = when {
                            thumb0 != null && thumb0.width > 0 && thumb0.height > 0 -> thumb0.width
                            item.intrinsicWidth > 0 && item.intrinsicHeight > 0 -> item.intrinsicWidth
                            else -> 16
                        }
                        val aspectH = when {
                            thumb0 != null && thumb0.width > 0 && thumb0.height > 0 -> thumb0.height
                            item.intrinsicWidth > 0 && item.intrinsicHeight > 0 -> item.intrinsicHeight
                            else -> 9
                        }
                        val pipTileW = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeAspectPreservingTileWidthPx(
                            rowHeightPx = lowerRowHeightPx,
                            imgWidth = aspectW,
                            imgHeight = aspectH
                        )
                        val pipTileWInt = maxOf(1, kotlin.math.ceil(pipTileW.toDouble()).toInt())
                        val pipLaneTopInt = laneTop.toInt()
                        val totalDisplaySlots = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computePipDisplaySlotCount(
                            itemWidthPx = itemW,
                            tileWidthPx = pipTileW
                        )
                        val visSlot0 = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotStart(
                            clipLeftX = sX,
                            viewportLeftX = 0f,
                            tileWidthPx = pipTileW
                        )
                        val visSlot1 = minOf(
                            totalDisplaySlots - 1,
                            com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeVisibleSlotEnd(
                                clipLeftX = sX,
                                clipRightX = eX,
                                viewportRightX = pipCanvasW,
                                tileWidthPx = pipTileW
                            )
                        )
                        for (slotIdx in visSlot0..visSlot1) {
                            val tileLeftX = sX + slotIdx * pipTileW
                            val tileRightX = tileLeftX + pipTileW
                            if (tileLeftX >= eX || tileRightX <= 0f || tileLeftX >= pipCanvasW) continue

                            val genIdx = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computePipDisplaySlotGenIndex(
                                slotIndex = slotIdx,
                                totalDisplaySlots = totalDisplaySlots,
                                generatedCount = generatedCount
                            )
                            val sampleUs = if (genIdx == 0) {
                                sample0Us
                            } else {
                                com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computePipThumbnailTimestampUs(
                                    slotIndex = genIdx,
                                    totalCount = generatedCount,
                                    pipDurationUs = stableDurationUs,
                                    sourceInUs = item.sourceInUs,
                                    naturalDurationUs = item.naturalDurationUs,
                                    speed = item.speed,
                                    isImage = isImagePip
                                )
                            }
                            val exactThumb = if (genIdx == 0) thumb0 else thumbnailService.peekExact(item.mediaPath, sampleUs)
                            // Reuse already-decoded slot-0 thumbnail as instant zero-decode fallback while
                            // secondary slots (1..2) finish loading so PIP bars never show blank gaps.
                            val thumb = exactThumb ?: thumb0
                            val revealSampleUs = if (exactThumb != null) sampleUs else sample0Us
                            val revealAlpha = if (thumb != null) {
                                thumbnailService.peekRevealAlpha(item.mediaPath, revealSampleUs, pipNowRevealUptimeMs)
                            } else {
                                0f
                            }

                            if (thumb == null || revealAlpha < 1f) {
                                val phLeft = maxOf(tileLeftX, 0f)
                                val phRight = minOf(minOf(tileRightX, eX), pipCanvasW)
                                val phW = phRight - phLeft
                                if (phW > 0f) {
                                    drawRect(
                                        color = thumbPlaceholderBgColor,
                                        topLeft = Offset(phLeft, laneTop),
                                        size = Size(phW, lowerRowHeightPx)
                                    )
                                    if (pipShowPlaceholderHighlight) {
                                        drawRect(
                                            color = thumbPlaceholderHighlightColor,
                                            topLeft = Offset(phLeft, laneTop),
                                            size = Size(phW, lowerRowHeightPx * 0.38f)
                                        )
                                    }
                                    if (tileLeftX >= 0f && tileLeftX <= pipCanvasW) {
                                        drawLine(
                                            color = thumbPlaceholderDividerColor,
                                            start = Offset(tileLeftX, laneTop),
                                            end = Offset(tileLeftX, laneBottom),
                                            strokeWidth = 1f
                                        )
                                    }
                                }
                            }

                            if (thumb != null && revealAlpha > 0.01f) {
                                val imgW = thumb.width
                                val imgH = thumb.height
                                if (imgW > 0 && imgH > 0) {
                                    // Preserve true aspect ratio with zero stretch/squeeze (center-crop only if
                                    // an extreme panoramic/narrow ratio hit the 0.45x..2.4x safety clamp).
                                    val srcW: Int
                                    val srcH: Int
                                    val srcX: Int
                                    val srcY: Int
                                    if (imgW.toLong() * pipRowHInt > imgH.toLong() * pipTileWInt) {
                                        srcH = imgH
                                        srcW = ((imgH.toLong() * pipTileWInt) / pipRowHInt).toInt().coerceIn(1, imgW)
                                        srcX = (imgW - srcW) / 2
                                        srcY = 0
                                    } else {
                                        srcW = imgW
                                        srcH = ((imgW.toLong() * pipRowHInt) / pipTileWInt).toInt().coerceIn(1, imgH)
                                        srcX = 0
                                        srcY = (imgH - srcH) / 2
                                    }
                                    drawImage(
                                        image = thumb,
                                        srcOffset = IntOffset(srcX, srcY),
                                        srcSize = IntSize(srcW, srcH),
                                        dstOffset = IntOffset(tileLeftX.toInt(), pipLaneTopInt),
                                        dstSize = IntSize(pipTileWInt + 1, pipRowHInt),
                                        alpha = revealAlpha
                                    )
                                }
                            }
                        }
                    }
                }

                // Draw border with exact cornerRadiusPx rounding aligned inside the card bounds (zero clipPath)
                drawInsetRoundRectBorder(
                    color = muteBtnBorderColor,
                    left = sX,
                    top = laneTop,
                    right = eX,
                    bottom = laneBottom,
                    cornerRadiusPx = cornerRadiusPx,
                    visibleStrokeWidthPx = unselectedVisibleBorderWidthPx,
                    visibleStroke = unselectedVisibleBorderStroke
                )
            }

            // PASS 2: Draw the selected PIP item's Yellow Handle, selection border, and badges LAST on top of all bars
            if (selPipItem != null) {
                val sX = selPipSX
                val eX = selPipEX
                val laneTop = selPipLaneTop
                val laneBottom = laneTop + lowerRowHeightPx
                drawInsetRoundRectBorder(
                    color = colorYellowHandle,
                    left = sX,
                    top = laneTop,
                    right = eX,
                    bottom = laneBottom,
                    cornerRadiusPx = cornerRadiusPx,
                    visibleStrokeWidthPx = pipSelVisibleBorderWidthPx,
                    visibleStroke = pipSelVisibleBorderStroke
                )

                // Duration badge on right
                val durBadgeStr = durationBadgeCache.get((selPipEndUs - selPipStartUs).coerceAtLeast(0L))
                val badgeW = 42f * density
                val badgeH = 15f * density
                val badgeLeft = eX - badgeW - (6f * density)
                val badgeTop = laneTop + (lowerRowHeightPx - badgeH) / 2f
                val minBadgeLeft = sX + (6f * density)
                if (badgeLeft > minBadgeLeft) {
                    drawRoundRect(
                        color = Color(0x99000000),
                        topLeft = Offset(badgeLeft, badgeTop),
                        size = Size(badgeW, badgeH),
                        cornerRadius = badgeCornerRadius3dp
                    )
                    drawTextSafe(
                        textMeasurer = textMeasurer,
                        text = durBadgeStr,
                        x = badgeLeft + (4f * density),
                        y = badgeTop + (1.5f * density),
                        style = durationBadgeStyle
                    )
                }

                val r = minOf(cornerRadiusPx, pipHandleWidthPx / 2f, lowerRowHeightPx / 2f)
                val leftHandleLeft = sX - pipHandleWidthPx
                val leftHandleRight = sX
                pipLeftHandlePath.reset()
                pipLeftHandlePath.moveTo(leftHandleRight, laneTop)
                pipLeftHandlePath.lineTo(leftHandleLeft + r, laneTop)
                pipLeftHandlePath.quadraticTo(leftHandleLeft, laneTop, leftHandleLeft, laneTop + r)
                pipLeftHandlePath.lineTo(leftHandleLeft, laneBottom - r)
                pipLeftHandlePath.quadraticTo(leftHandleLeft, laneBottom, leftHandleLeft + r, laneBottom)
                pipLeftHandlePath.lineTo(leftHandleRight, laneBottom)
                pipLeftHandlePath.close()
                drawPath(path = pipLeftHandlePath, color = colorYellowHandle)

                val leftGripX = sX - (pipHandleWidthPx / 2f)
                drawLine(
                    color = pipGripColor,
                    start = Offset(leftGripX, laneTop + 5f * density),
                    end = Offset(leftGripX, laneBottom - 5f * density),
                    strokeWidth = 1.5f * density,
                    cap = StrokeCap.Round
                )

                val rightHandleLeft = eX
                val rightHandleRight = eX + pipHandleWidthPx
                pipRightHandlePath.reset()
                pipRightHandlePath.moveTo(rightHandleLeft, laneTop)
                pipRightHandlePath.lineTo(rightHandleRight - r, laneTop)
                pipRightHandlePath.quadraticTo(rightHandleRight, laneTop, rightHandleRight, laneTop + r)
                pipRightHandlePath.lineTo(rightHandleRight, laneBottom - r)
                pipRightHandlePath.quadraticTo(rightHandleRight, laneBottom, rightHandleRight - r, laneBottom)
                pipRightHandlePath.lineTo(rightHandleLeft, laneBottom)
                pipRightHandlePath.close()
                drawPath(path = pipRightHandlePath, color = colorYellowHandle)

                val rightGripX = eX + (pipHandleWidthPx / 2f)
                drawLine(
                    color = pipGripColor,
                    start = Offset(rightGripX, laneTop + 5f * density),
                    end = Offset(rightGripX, laneBottom - 5f * density),
                    strokeWidth = 1.5f * density,
                    cap = StrokeCap.Round
                )

                // Keyframe Diamonds (◆) centered vertically inside PIP bar
                drawKeyframeDiamonds(
                    item = selPipItem,
                    barCenterY = laneTop + lowerRowHeightPx / 2f,
                    alpha = 1f,
                    offsetPx = offsetPx,
                    halfWidthInt = halfWidthInt,
                    pxPerUs = pxPerUs,
                    tUs = tUs,
                    canvasWidth = size.width,
                    zoomState = zoomState,
                    density = density,
                    style = style,
                    paths = paths,
                    dragState = dragState,
                    itemStartUs = selPipStartUs,
                    itemEndUs = selPipEndUs,
                    playheadUs = actualPlayheadUs
                )
            }
        } else if (isAudioExpanded) {
            // Expanded 4 Audio Rows — Single-pass over overlayItems (P7)
            val audioRowsTop = rowDTop
            var selAudioItem: OverlayItem? = null
            var selAudioSX = 0f
            var selAudioEX = 0f
            var selAudioStartUs = 0L
            var selAudioEndUs = 0L
            var selAudioLaneTop = audioRowsTop
            val draggedId = draggedOverlayId.value

            // PASS 1: Draw all visible Audio bars across lanes 0..3 from pre-bucketed audioItems
            val audioItems = ovlIndex.audioItems
            for (itemIdx in audioItems.indices) {
                val item = audioItems[itemIdx]
                val lane = (if (item.id == activeMoveOvlId) activeMoveOvlLane else item.laneIndex).coerceIn(0, 3)
                val laneTop = audioRowsTop + (lane * lowerRowStepPx)
                val laneBottom = laneTop + lowerRowHeightPx

                val itemStartUs = when (item.id) {
                    activeTrimOvlId -> activeTrimOvlStartUs
                    activeMoveOvlId -> activeMoveOvlStartUs
                    else -> item.startUs
                }
                val itemEndUs = when (item.id) {
                    activeTrimOvlId -> activeTrimOvlEndUs
                    activeMoveOvlId -> activeMoveOvlEndUs
                    else -> item.endUs
                }
                if (itemEndUs < pinCullLeftUs || itemStartUs > pinCullRightUs) continue

                val sX = zoomState.timeUsToX(itemStartUs, offsetPx, halfWidthInt, pxPerUs)
                val eX = zoomState.timeUsToX(itemEndUs, offsetPx, halfWidthInt, pxPerUs)
                val itemW = eX - sX
                if (itemW <= 0f || eX < -handleWidthPx || sX > size.width + handleWidthPx) continue

                val isSelectedAudio = (focus is TimelineFocusState.S6_AUDIO_ITEM && focus.itemId == item.id)
                if (isSelectedAudio) {
                    selAudioItem = item
                    selAudioSX = sX
                    selAudioEX = eX
                    selAudioStartUs = itemStartUs
                    selAudioEndUs = itemEndUs
                    selAudioLaneTop = laneTop
                }

                if (item.id == draggedId) {
                    drawRoundRect(
                        color = whiteColor,
                        topLeft = Offset(sX - 1.5f * density, laneTop - 1.5f * density),
                        size = Size(itemW + 3f * density, (laneBottom - laneTop) + 3f * density),
                        cornerRadius = pipLineCornerRadius,
                        style = draggedGlowStroke
                    )
                }

                val cardBgColor = if (isSelectedAudio) colorAudioCardSelectedBg else colorAudioCardBg
                drawRoundRect(
                    color = cardBgColor,
                    topLeft = Offset(sX, laneTop),
                    size = Size(itemW, lowerRowHeightPx),
                    cornerRadius = pipLineCornerRadius
                )

                // Diagonal fade curve / shading if fadeInUs > 0 or fadeOutUs > 0
                val durUs = (itemEndUs - itemStartUs).coerceAtLeast(1L)
                if (item.fadeInUs > 0L) {
                    val fadeRatio = (item.fadeInUs.toFloat() / durUs).coerceIn(0f, 0.5f)
                    val fadeWidthPx = itemW * fadeRatio
                    if (fadeWidthPx > 2f) {
                        audioFadePath.reset()
                        audioFadePath.moveTo(sX, laneBottom)
                        audioFadePath.lineTo(sX + fadeWidthPx, laneTop)
                        audioFadePath.lineTo(sX, laneTop)
                        audioFadePath.close()
                        drawPath(path = audioFadePath, color = junctionBoxBorderColor)
                    }
                }
                if (item.fadeOutUs > 0L) {
                    val fadeRatio = (item.fadeOutUs.toFloat() / durUs).coerceIn(0f, 0.5f)
                    val fadeWidthPx = itemW * fadeRatio
                    if (fadeWidthPx > 2f) {
                        audioFadePath.reset()
                        audioFadePath.moveTo(eX, laneBottom)
                        audioFadePath.lineTo(eX - fadeWidthPx, laneTop)
                        audioFadePath.lineTo(eX, laneTop)
                        audioFadePath.close()
                        drawPath(path = audioFadePath, color = junctionBoxBorderColor)
                    }
                }

                // Inside bar: clipped strictly to [sX, eX] using precomputed zero-alloc audio label
                clipRect(left = sX, top = laneTop, right = eX, bottom = laneBottom) {
                    val label = ovlIndex.getAudioDisplayLabel(item)
                    drawTextSafe(
                        textMeasurer = textMeasurer,
                        text = label,
                        x = sX + (8f * density),
                        y = laneTop + (lowerRowHeightPx - (14f * density)) / 2f,
                        style = audioLabelStyle
                    )
                }

                // Crisp divider stroke at clip boundaries aligned identically to selection border (zero clipPath)
                drawInsetRoundRectBorder(
                    color = junctionBoxBorderColor,
                    left = sX,
                    top = laneTop,
                    right = eX,
                    bottom = laneBottom,
                    cornerRadiusPx = cornerRadiusPx,
                    visibleStrokeWidthPx = unselectedVisibleBorderWidthPx,
                    visibleStroke = unselectedVisibleBorderStroke
                )

                // Zero-allocation Audio Volume Keyframe Diamond Markers
                val audioVolKfs = item.volumeKeyframes
                if (audioVolKfs.isNotEmpty()) {
                    val localMs = usToMs((tUs - itemStartUs).coerceAtLeast(0L))
                    val activeAudioVkIdx = if (isSelectedAudio) {
                        com.flowcut.app.engine.AudioVolumeKeyframeMath.findKeyframeIndexNear(audioVolKfs, localMs)
                    } else -1
                    val vkY = laneBottom - (7.5f * density)
                    for (vk in audioVolKfs.indices) {
                        val kfTimeUs = itemStartUs + msToUs(audioVolKfs[vk].localTimeMs)
                        if (kfTimeUs < itemStartUs || kfTimeUs > itemEndUs) continue
                        val kfX = zoomState.timeUsToX(kfTimeUs, offsetPx, halfWidthInt, pxPerUs)
                        if (kfX >= -20f && kfX <= size.width + 20f) {
                            val isActiveVk = (vk == activeAudioVkIdx)
                            val dRadius = (if (isActiveVk) 4.6f else 3.4f) * density
                            paths.keyframeDiamondPath.reset()
                            paths.keyframeDiamondPath.moveTo(kfX, vkY - dRadius)
                            paths.keyframeDiamondPath.lineTo(kfX + dRadius, vkY)
                            paths.keyframeDiamondPath.lineTo(kfX, vkY + dRadius)
                            paths.keyframeDiamondPath.lineTo(kfX - dRadius, vkY)
                            paths.keyframeDiamondPath.close()

                            drawPath(
                                path = paths.keyframeDiamondPath,
                                color = if (isActiveVk) TimelineCanvasPalette.volumeKeyframeActiveFillColor else TimelineCanvasPalette.volumeKeyframeFillColor
                            )
                            drawPath(
                                path = paths.keyframeDiamondPath,
                                color = if (isActiveVk) TimelineCanvasPalette.keyframeActiveStrokeColor else TimelineCanvasPalette.keyframeInactiveStrokeColor,
                                style = if (isActiveVk) style.keyframeGlowStroke else style.keyframeDiamondStroke
                            )
                        }
                    }
                }
            }

            // PASS 2: Draw the selected audio item's border, duration badge, and trim handles LAST on top of all bars
            if (selAudioItem != null) {
                val sX = selAudioSX
                val eX = selAudioEX
                val laneTop = selAudioLaneTop
                val laneBottom = laneTop + lowerRowHeightPx
                drawInsetRoundRectBorder(
                    color = whiteColor,
                    left = sX,
                    top = laneTop,
                    right = eX,
                    bottom = laneBottom,
                    cornerRadiusPx = cornerRadiusPx,
                    visibleStrokeWidthPx = audioSelVisibleBorderWidthPx,
                    visibleStroke = audioSelVisibleBorderStroke
                )

                val r = minOf(handleCornerRadiusPx, handleWidthPx / 2f, lowerRowHeightPx / 2f)
                val leftHandleLeft = sX - handleWidthPx
                val leftHandleRight = sX
                audioLeftHandlePath.reset()
                audioLeftHandlePath.moveTo(leftHandleRight, laneTop)
                audioLeftHandlePath.lineTo(leftHandleLeft + r, laneTop)
                audioLeftHandlePath.quadraticTo(leftHandleLeft, laneTop, leftHandleLeft, laneTop + r)
                audioLeftHandlePath.lineTo(leftHandleLeft, laneBottom - r)
                audioLeftHandlePath.quadraticTo(leftHandleLeft, laneBottom, leftHandleLeft + r, laneBottom)
                audioLeftHandlePath.lineTo(leftHandleRight, laneBottom)
                audioLeftHandlePath.close()
                drawPath(path = audioLeftHandlePath, color = colorAudioHandle)

                val rightHandleLeft = eX
                val rightHandleRight = eX + handleWidthPx
                audioRightHandlePath.reset()
                audioRightHandlePath.moveTo(rightHandleLeft, laneTop)
                audioRightHandlePath.lineTo(rightHandleRight - r, laneTop)
                audioRightHandlePath.quadraticTo(rightHandleRight, laneTop, rightHandleRight, laneTop + r)
                audioRightHandlePath.lineTo(rightHandleRight, laneBottom - r)
                audioRightHandlePath.quadraticTo(rightHandleRight, laneBottom, rightHandleRight - r, laneBottom)
                audioRightHandlePath.lineTo(rightHandleLeft, laneBottom)
                audioRightHandlePath.close()
                drawPath(path = audioRightHandlePath, color = colorAudioHandle)

                val centerY = (laneTop + laneBottom) / 2f
                val leftCenterX = sX - (handleWidthPx / 2f)
                leftChevronPath.reset()
                leftChevronPath.moveTo(leftCenterX + chevronHalfWPx, centerY - chevronHalfHPx)
                leftChevronPath.lineTo(leftCenterX - chevronHalfWPx, centerY)
                leftChevronPath.lineTo(leftCenterX + chevronHalfWPx, centerY + chevronHalfHPx)
                drawPath(path = leftChevronPath, color = chevronColor, style = chevronStroke)

                val rightCenterX = eX + (handleWidthPx / 2f)
                rightChevronPath.reset()
                rightChevronPath.moveTo(rightCenterX - chevronHalfWPx, centerY - chevronHalfHPx)
                rightChevronPath.lineTo(rightCenterX + chevronHalfWPx, centerY)
                rightChevronPath.lineTo(rightCenterX - chevronHalfWPx, centerY + chevronHalfHPx)
                drawPath(path = rightChevronPath, color = chevronColor, style = chevronStroke)

                val durBadgeStr = durationBadgeCache.get((selAudioEndUs - selAudioStartUs).coerceAtLeast(0L))
                val badgeW = 42f * density
                val badgeH = 15f * density
                val badgeLeft = eX - badgeW - (6f * density)
                val badgeTop = laneTop + (lowerRowHeightPx - badgeH) / 2f
                if (badgeLeft > sX + (60f * density)) {
                    drawRoundRect(
                        color = Color(0xCC000000),
                        topLeft = Offset(badgeLeft, badgeTop),
                        size = Size(badgeW, badgeH),
                        cornerRadius = badgeCornerRadius3dp
                    )
                    drawTextSafe(
                        textMeasurer = textMeasurer,
                        text = durBadgeStr,
                        x = badgeLeft + (4f * density),
                        y = badgeTop + (1.5f * density),
                        style = durationBadgeStyle
                    )
                }
            }
        } else {
            // Collapsed states (S0, S3, S4, S7):
            // 1. Yellow/gold PIP indicator bars (single pass over pre-bucketed pipItems)
            val pipItemsCollapsed = ovlIndex.pipItems
            for (itemIdx in pipItemsCollapsed.indices) {
                val item = pipItemsCollapsed[itemIdx]
                val itemStartUs = when (item.id) {
                    activeTrimOvlId -> activeTrimOvlStartUs
                    activeMoveOvlId -> activeMoveOvlStartUs
                    else -> item.startUs
                }
                val itemEndUs = when (item.id) {
                    activeTrimOvlId -> activeTrimOvlEndUs
                    activeMoveOvlId -> activeMoveOvlEndUs
                    else -> item.endUs
                }
                if (itemEndUs < pinCullLeftUs || itemStartUs > pinCullRightUs) continue
                val lane = (if (item.id == activeMoveOvlId) activeMoveOvlLane else item.laneIndex).coerceIn(0, 3)
                val lineY = rowDTop + (lane * pipCollapsedStepPx)
                val sX = zoomState.timeUsToX(itemStartUs, offsetPx, halfWidthInt, pxPerUs)
                val eX = zoomState.timeUsToX(itemEndUs, offsetPx, halfWidthInt, pxPerUs)
                if (eX > sX && eX >= -50f && sX <= size.width + 50f) {
                    drawRoundRect(
                        color = colorPipAmberGold,
                        topLeft = Offset(sX, lineY),
                        size = Size(eX - sX, pipCollapsedLineHeightPx),
                        cornerRadius = pipLineCornerRadius
                    )
                }
            }

            // 2. "♪ Sound collection" Bar anchored strictly to [0L..totalUsForSound]
            val totalUsForSound = msToUs(snapshot.totalMs)
            val soundBarLeft = zoomState.timeUsToX(0L, offsetPx, halfWidthInt, pxPerUs)
            val soundBarRight = if (totalUsForSound > 0L) {
                zoomState.timeUsToX(totalUsForSound, offsetPx, halfWidthInt, pxPerUs)
            } else {
                soundBarLeft + (120f * density)
            }
            val soundBarW = soundBarRight - soundBarLeft
            val soundBarH = soundBarBottom - soundBarTop

            if (soundBarW > 0f && soundBarRight >= -50f && soundBarLeft <= size.width + 50f) {
                drawRoundRect(
                    color = colorSoundBarBg,
                    topLeft = Offset(soundBarLeft, soundBarTop),
                    size = Size(soundBarW, soundBarH),
                    cornerRadius = soundBarCornerRadius
                )
                drawInsetRoundRectBorder(
                    color = Color(0x26FFFFFF),
                    left = soundBarLeft,
                    top = soundBarTop,
                    right = soundBarRight,
                    bottom = soundBarBottom,
                    cornerRadiusPx = cornerRadiusPx,
                    visibleStrokeWidthPx = unselectedVisibleBorderWidthPx,
                    visibleStroke = unselectedVisibleBorderStroke
                )

                val barClipLeft = maxOf(soundBarLeft + (2f * density), 0f)
                val barClipRight = minOf(soundBarRight - (2f * density), size.width)
                if (barClipRight > barClipLeft) {
                    clipRect(left = barClipLeft, top = soundBarTop, right = barClipRight, bottom = soundBarBottom) {
                        // When NO audio items exist: show "♪ Sound collection" placeholder label centered vertically
                        if (!hasAudioItems) {
                            val visibleTextX = maxOf(soundBarLeft + (10f * density), 16f * density)
                            if (visibleTextX < soundBarRight - (40f * density)) {
                                drawTextSafe(
                                    textMeasurer = textMeasurer,
                                    text = "♪ Sound collection",
                                    x = visibleTextX,
                                    y = soundBarTop + (soundBarH - (16f * density)) / 2f,
                                    style = soundLabelStyle
                                )
                            }
                        } else if (pxPerUs > 0.0) {
                            // Merge visible audio tracks into a single batched Path peak envelope (avoids 40x overdraw)
                            val soundCenterY = soundBarTop + soundBarH / 2f
                            val maxBarH = soundBarH * 0.7f
                            val minBarH = 2f * density
                            val tickStepPx = maxOf(3.5f * density, adaptiveWaveStepPx)
                            val maxTracksSampled = TimelineAdaptivePolicy.maxCollapsedSoundTracksToSample(
                                tier = currentThumbTier,
                                governorLevel = currentGovLevel
                            )
                            val audioList = ovlIndex.audioItems
                            var activeCount = 0
                            var visAudioStartUs = Long.MAX_VALUE
                            var visAudioEndUs = Long.MIN_VALUE
                            val cullAudioLeftUs = maxOf(0L, leftUs - ovlCullPadUs)
                            val cullAudioRightUs = minOf(totalUsForSound, rightUs + ovlCullPadUs)
                            for (aIdx in audioList.indices) {
                                val aItem = audioList[aIdx]
                                val aStartUs = when (aItem.id) {
                                    activeTrimOvlId -> activeTrimOvlStartUs
                                    activeMoveOvlId -> activeMoveOvlStartUs
                                    else -> aItem.startUs
                                }.coerceAtLeast(0L)
                                val aEndUs = when (aItem.id) {
                                    activeTrimOvlId -> activeTrimOvlEndUs
                                    activeMoveOvlId -> activeMoveOvlEndUs
                                    else -> aItem.endUs
                                }.coerceAtMost(totalUsForSound)
                                if (aEndUs <= aStartUs) continue
                                if (aEndUs < cullAudioLeftUs || aStartUs > cullAudioRightUs) continue
                                if (aStartUs < visAudioStartUs) visAudioStartUs = aStartUs
                                if (aEndUs > visAudioEndUs) visAudioEndUs = aEndUs
                                if (activeCount < activeAudioWaveScratch.size) {
                                    activeAudioWaveScratch[activeCount] = if (aItem.mediaPath.isNotEmpty()) {
                                        waveformService.peek(aItem.mediaPath)
                                    } else null
                                    activeAudioStartUsScratch[activeCount] = aStartUs
                                    activeAudioEndUsScratch[activeCount] = aEndUs
                                    activeAudioSourceInScratch[activeCount] = aItem.sourceInUs
                                    activeAudioSpeedScratch[activeCount] = if (aItem.speed > 0f) aItem.speed.toDouble() else 1.0
                                    activeCount++
                                }
                            }
                            if (activeCount > 0 && visAudioEndUs > visAudioStartUs) {
                                val audioSpanLeftX = maxOf(
                                    zoomState.timeUsToX(visAudioStartUs, offsetPx, halfWidthInt, pxPerUs),
                                    barClipLeft
                                )
                                val audioSpanRightX = minOf(
                                    zoomState.timeUsToX(visAudioEndUs, offsetPx, halfWidthInt, pxPerUs),
                                    barClipRight
                                )
                                if (audioSpanRightX > audioSpanLeftX) {
                                    waveformScratchPath.rewind()
                                    val originX = soundBarLeft + (2f * density)
                                    val firstTickIdx = kotlin.math.ceil(((audioSpanLeftX - originX) / tickStepPx).toDouble()).toInt().coerceAtLeast(0)
                                    var tickIdx = firstTickIdx
                                    var tickX = originX + firstTickIdx * tickStepPx
                                    var tickTimeAcc = zoomState.xToTimeUs(tickX, offsetPx, halfWidthInt, pxPerUs).toDouble()
                                    val tickDtUs = tickStepPx.toDouble() / pxPerUs
                                    while (tickX <= audioSpanRightX) {
                                        val tickTimelineUs = tickTimeAcc.roundToLong()
                                        var coveredAny = false
                                        var sampledWaves = 0
                                        var bestH = 0f
                                        for (tIdx in 0 until activeCount) {
                                            val aS = activeAudioStartUsScratch[tIdx]
                                            val aE = activeAudioEndUsScratch[tIdx]
                                            if (tickTimelineUs in aS..aE) {
                                                coveredAny = true
                                                val wave = activeAudioWaveScratch[tIdx]
                                                if (wave != null && wave.peaks.isNotEmpty()) {
                                                    val localUs = (tickTimelineUs - aS).coerceAtLeast(0L)
                                                    val sourceUs = activeAudioSourceInScratch[tIdx] +
                                                        (localUs.toDouble() * activeAudioSpeedScratch[tIdx]).toLong()
                                                    val pIdx = ((sourceUs * wave.samplesPerSec) / 1_000_000L).toInt()
                                                        .coerceIn(0, wave.peaks.lastIndex)
                                                    val candidateH = maxOf(minBarH, wave.peaks[pIdx] * maxBarH)
                                                    if (candidateH > bestH) bestH = candidateH
                                                    sampledWaves++
                                                    if (sampledWaves >= maxTracksSampled) break
                                                }
                                            }
                                        }
                                        if (coveredAny) {
                                            val finalH = if (bestH > 0f) bestH else when (tickIdx % 5) {
                                                0 -> maxBarH * 0.62f
                                                1 -> maxBarH * 0.36f
                                                2 -> maxBarH * 0.85f
                                                3 -> maxBarH * 0.44f
                                                else -> maxBarH * 0.70f
                                            }
                                            val halfH = finalH / 2f
                                            waveformScratchPath.moveTo(tickX, soundCenterY - halfH)
                                            waveformScratchPath.lineTo(tickX, soundCenterY + halfH)
                                        }
                                        tickX += tickStepPx
                                        tickTimeAcc += tickDtUs
                                        tickIdx++
                                    }
                                    drawPath(
                                        path = waveformScratchPath,
                                        color = colorSoundWaveformTick,
                                        style = collapsedWaveStroke
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Feature Lanes (shifted below Row E, zero-allocation ReusablePainterCtx — P2 / Rule R10)
        val lanesTop = soundBarBottom + (8f * density)
        if (snapshot.lanes.isNotEmpty()) {
            reusablePainterCtx.snapshot = snapshot
            reusablePainterCtx.halfWidthPx = halfWidthPx
            reusablePainterCtx.halfWidthInt = halfWidthInt
            reusablePainterCtx.offsetPx = offsetPx
            reusablePainterCtx.pxPerUs = pxPerUs
            reusablePainterCtx.leftMs = leftMs
            reusablePainterCtx.rightMs = rightMs
            reusablePainterCtx.density = density
            reusablePainterCtx.lanesTop = lanesTop
            reusablePainterCtx.drawScope = canvasDrawScope
            for (laneIdx in snapshot.lanes.indices) {
                val lane = snapshot.lanes[laneIdx]
                val kind = snapshot.project.lanes.getOrNull(laneIdx)?.kind ?: continue
                val painter = lanePainters[kind] ?: continue

                val from = lane.firstEndingAfter(leftMs)
                val to = lane.lastStartingBefore(rightMs)
                if (from >= 0 && to >= from) {
                    painter.draw(reusablePainterCtx, laneIdx, from, to)
                }
            }
            reusablePainterCtx.drawScope = null
        }

        // Fixed Screen-Right Pink "+" Add Clip Button (Overlay pass so scrolling clips pass underneath)
        val addBtnW = TimelineHitTester.ADD_BTN_WIDTH_DP * density
        val addBtnH = TimelineHitTester.ADD_BTN_HEIGHT_DP * density
        val addBtnRight = size.width - (12f * density)
        val addBtnLeft = addBtnRight - addBtnW
        val addBtnTop = rowCTop + (mainTrackHeightPx - addBtnH) / 2f
        val addBtnBottom = addBtnTop + addBtnH

        buildClipCornerPath(
            path = addBtnPath,
            left = addBtnLeft,
            top = addBtnTop,
            right = addBtnRight,
            bottom = addBtnBottom,
            roundLeft = true,
            roundRight = true,
            radius = addBtnRadiusPx
        )
        drawPath(path = addBtnPath, color = colorPinkAddBtn)

        val plusCenterX = (addBtnLeft + addBtnRight) / 2f
        val plusCenterY = (addBtnTop + addBtnBottom) / 2f
        val plusHalfSize = 6f * density
        addPlusPath.reset()
        addPlusPath.moveTo(plusCenterX - plusHalfSize, plusCenterY)
        addPlusPath.lineTo(plusCenterX + plusHalfSize, plusCenterY)
        addPlusPath.moveTo(plusCenterX, plusCenterY - plusHalfSize)
        addPlusPath.lineTo(plusCenterX, plusCenterY + plusHalfSize)
        drawPath(path = addPlusPath, color = whiteColor, style = addPlusStroke)

        // Magnetic Alignment Guide Line (shown gently across all tracks when snapped)
        val snapGuideUsNow = activeSnapGuideUs.longValue
        if (snapGuideUsNow != Long.MIN_VALUE) {
            val guideX = zoomState.timeUsToX(snapGuideUsNow, offsetPx, halfWidthInt, pxPerUs)
            if (guideX in -4f..(size.width + 4f)) {
                drawLine(
                    color = snapGuideColor,
                    start = Offset(guideX, rulerHeightPx),
                    end = Offset(guideX, size.height - 4f * density),
                    strokeWidth = snapGuideStrokeWidth,
                    pathEffect = snapGuideDash
                )
            }
        }

        // Playhead Line (stationary at actualPlayheadUs even if overlay trim edge-pans the viewport)
        val playheadLineX = if (isOvlTrimPanning) {
            zoomState.timeUsToX(actualPlayheadUs, offsetPx, halfWidthInt, pxPerUs)
        } else {
            halfWidthPx
        }
        if (playheadLineX in -4f..(size.width + 4f)) {
            drawLine(
                color = playheadColor,
                start = Offset(playheadLineX, rulerHeightPx),
                end = Offset(playheadLineX, size.height - 4f * density),
                strokeWidth = playheadStrokeWidth,
                cap = StrokeCap.Round
            )
        }
        }
        }
        }
        }
    }
}

private fun filterPresetName(id: Int): String = when (id) {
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
    else -> "Filter"
}

private fun effectPresetName(id: Int): String = when (id) {
    1 -> "RGB Split"
    2 -> "Vignette"
    3 -> "VHS"
    4 -> "Pulse"
    5 -> "Shake"
    6 -> "Flash"
    7 -> "Glow"
    8 -> "Pixelate"
    else -> "Effect"
}
