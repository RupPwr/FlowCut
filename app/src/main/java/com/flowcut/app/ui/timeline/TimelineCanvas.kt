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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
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
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.editor.KeyframeOps
import com.flowcut.app.ui.FlowCutAccentEnd
import com.flowcut.app.ui.media.PipThumbLoader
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
 * Pre-allocated second offset cache ("+1s", "+2s"...) for zero allocations inside onDraw (Rule R10).
 */
private class SecondOffsetCache(private val maxSec: Int = 600) {
    private val array = Array(maxSec + 1) { "+${it}s" }
    fun get(sec: Long): String {
        val s = sec.toInt()
        return if (s in 0..maxSec) array[s] else "+${sec}s"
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
    if (width <= 0f) return
    val r = if (radius * 2f > width) width / 2f else radius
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
    val textMeasurer = rememberTextMeasurer(cacheSize = 200)
    val textLayoutCache = remember(textMeasurer) { TimelineTextLayoutCache(maxEntriesPerStyle = 96) }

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
    val coroutineScope = rememberCoroutineScope()
    val hapticFeedback = LocalHapticFeedback.current

    val currentSelection by rememberUpdatedState(selection)
    val currentFocusMode by rememberUpdatedState(focusMode)
    val currentOverlayItems by rememberUpdatedState(overlayItems)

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

    val clipNaturalDurationCache = remember { mutableMapOf<String, Long>() }
    val draggedOverlayId = remember { mutableStateOf<String?>(null) }
    val draggedKeyframeItemId = remember { mutableStateOf<String?>(null) }
    val draggedKeyframeOffsetUs = remember { mutableStateOf<Long?>(null) }
    val activeSnapGuideUs = remember { mutableLongStateOf(Long.MIN_VALUE) }
    val dragDimScrimColor = remember { Color(0x99141414) }
    val dragMainTrackDimScrimColor = remember { Color(0x8A141414) }
    val dragHighlightSheenColor = remember { Color(0x28FFFFFF) }
    val snapGuideColor = remember { Color(0xB8FFFFFF) }
    val snapGuideStrokeWidth = remember(density) { 1f * density }
    val pipDragDimAlpha = 0.36f

    // Pre-allocated styling constants (Rule R10)
    val rulerHeightPx = remember(density) { TimelineHitTester.RULER_TOP_HEIGHT_DP * density }
    val rowAPinsHeightPx = remember(density) { TimelineHitTester.ROW_A_PINS_HEIGHT_DP * density }
    val rowATopPx = remember(density) { TimelineHitTester.ROW_A_TOP_DP * density }
    val rowABottomPx = remember(density) { TimelineHitTester.ROW_A_BOTTOM_DP * density }
    val rowABottomClosedPx = rowABottomPx
    val rowABottomOpenPx = rowABottomPx
    val pinHeightClosedPx = remember(density) { TimelineHitTester.PIN_HEIGHT_CLOSED_DP * density }
    val pinHeightOpenPx = remember(density) { TimelineHitTester.PIN_HEIGHT_OPEN_DP * density }

    val rowBTopPx = remember(density) { TimelineHitTester.ROW_B_TOP_DP * density }
    val rowBBarHeightPx = remember(density) { TimelineHitTester.ROW_B_BAR_HEIGHT_DP * density }
    val rowBBottomPx = remember(density) { TimelineHitTester.ROW_B_BOTTOM_DP * density }

    val rowCTopPx = remember(density) { TimelineHitTester.ROW_C_TOP_DP * density }
    val mainTrackHeightPx = remember(density) { TimelineHitTester.MAIN_TRACK_HEIGHT_DP * density }
    val rowCBottomPx = remember(density) { TimelineHitTester.ROW_C_BOTTOM_DP * density }

    val rowDTopPx = remember(density) { TimelineHitTester.ROW_D_TOP_DP * density }
    val lowerRowHeightPx = remember(density) { TimelineHitTester.LOWER_ROW_HEIGHT_DP * density }
    val lowerRowStepPx = remember(density) { TimelineHitTester.LOWER_ROW_STEP_DP * density }
    val lower4RowsBottomPx = remember(density) { TimelineHitTester.LOWER_ZONE_BOTTOM_DP * density }
    val pipCollapsedLineHeightPx = remember(density) { TimelineHitTester.ROW_D_PIP_COLLAPSED_LINE_HEIGHT_DP * density }
    val pipCollapsedStepPx = remember(density) { TimelineHitTester.ROW_D_PIP_COLLAPSED_STEP_DP * density }
    val pipExpandedLaneHeightPx = lowerRowHeightPx
    val pipExpandedLaneStepPx = lowerRowStepPx
    val pipExpandedTotalHeightPx = remember(density) { TimelineHitTester.ROW_D_PIP_EXPANDED_TOTAL_HEIGHT_DP * density }
    val soundBarHeightPx = remember(density) { TimelineHitTester.ROW_E_SOUND_BAR_HEIGHT_DP * density }

    val pinWidthPx = remember(density) { TimelineHitTester.PIN_WIDTH_DP * density }
    val pinBodyHeightPx = remember(density) { 28.5f * density }
    val pinTipHeightPx = remember(density) { 5.5f * density }
    val pinHeightPx = remember(density) { TimelineHitTester.PIN_HEIGHT_DP * density }
    val pinCornerRadiusPx = remember(density) { com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density }
    val pinUnderlineStrokePx = remember(density) { 2.5f * density }
    val whitePinSelectionStroke = remember(density) { Stroke(width = 1.5f * density) }
    val connectorTickStroke = remember(density) { Stroke(width = 1.5f * density, cap = StrokeCap.Round) }
    val stackedCapStroke = remember(density) { Stroke(width = 1f * density) }
    val pinIconStroke = remember(density) { Stroke(width = 1.8f * density, cap = StrokeCap.Round) }
    val pinMosaicStroke = remember(density) { Stroke(width = 1.6f * density, cap = StrokeCap.Round) }

    val cornerRadiusPx = remember(density) { com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density }
    val selectionStroke = remember(density) { Stroke(width = 2.5f * density) }
    val unselectedStroke = remember(density) { Stroke(width = 1f * density) }
    val playheadStrokeWidth = remember(density) { 2.5f * density }

    val junctionBadgeSizePx = remember(density) { TimelineHitTester.JUNCTION_BOX_SIZE_DP * density }
    val junctionHalfBoxPx = remember(density) { junctionBadgeSizePx / 2f }
    val junctionCornerRadius = remember(density) { CornerRadius(com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density, com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density) }
    val junctionBoxSize = remember(density) { Size(junctionBadgeSizePx, junctionBadgeSizePx) }
    val junctionBoxBorderStroke = remember(density) { Stroke(width = 1f * density) }
    val junctionSelectedBorderStroke = remember(density) { Stroke(width = 2f * density) }
    val slashStrokeWidthPx = remember(density) { 1.6f * density }
    val slashInsetPx = remember(density) { 5f * density }
    val junctionBowtiePath = remember { androidx.compose.ui.graphics.Path() }

    val whiteSelectionStroke = remember(density) { Stroke(width = 2f * density) }
    val chevronStroke = remember(density) { Stroke(width = 2f * density, cap = StrokeCap.Round) }
    val handleCornerRadiusPx = remember(density) { com.flowcut.app.ui.FlowCutCorners.TimelineLayer.value * density }
    val handleWidthPx = remember(density) { 15f * density }
    val handleHeightPx = remember(density) { TimelineHitTester.TRIM_HANDLE_HEIGHT_DP * density }
    val chevronHalfWPx = remember(density) { 2.5f * density }
    val chevronHalfHPx = remember(density) { 6f * density }

    // Pre-allocated colors
    val bgColor = remember { Color(0xFF141414) }
    val rulerMajorTickColor = remember { Color(0xFF8E8E93) }
    val rulerMidTickColor = remember { Color(0xFF555558) }
    val rulerMinorTickColor = remember { Color(0xFF38383A) }
    val clipBgColor = remember { Color(0xFF2C3E50) }
    val clipAltCellColor = remember { Color(0x18FFFFFF) }
    val clipCellDividerColor = remember { Color(0x2EFFFFFF) }
    val clipSprocketColor = remember { Color(0x55FFFFFF) }
    val clipBorderColor = remember { Color(0xFF34495E) }
    val junctionBgColor = remember { Color(0xFF297CE8) }
    val junctionNoneColor = remember { Color(0xFF1E1F26) }
    val junctionSelectedColor = remember { Color(0xFF297CE8) }
    val junctionCharcoalBg = remember { Color(0xFF1E1F26) }
    val junctionActivePinkBg = remember { Color(0xFF297CE8) }
    val junctionDisabledBg = remember { Color(0xFF141519) }
    val junctionDisabledBorderColor = remember { Color(0x38FFFFFF) }
    val junctionDisabledIconColor = remember { Color(0x45FFFFFF) }
    val playheadColor = remember { Color(0xFF297CE8) }
    val whiteColor = remember { Color.White }
    val chevronColor = remember { Color(0xFF141414) }
    val junctionBoxBorderColor = remember { Color(0x33000000) }
    val slashColor = remember { Color(0xFF141414) }

    // VideoGuru Pin Colors (Rule R10 pre-allocated)
    val colorTextWarmOrange = remember { Color(0xFFF59E0B) }
    val colorFilterCyan = remember { Color(0xFF06B6D4) }
    val colorEffectPurple = remember { Color(0xFFA855F7) }
    val colorMosaicAmber = remember { Color(0xFFD97706) }
    val colorStickerTeal = remember { Color(0xFF2DD4BF) }
    val colorStickerGreen = remember { Color(0xFF4ADE80) }
    val stackedCapBorderColor = remember { Color(0x66000000) }
    val rowBDividerColor = remember { Color(0xCCFFFFFF) }
    val pinStickerBorderStroke = remember(density) { Stroke(width = 1.4f * density) }
    val pinSmileStroke = remember(density) { Stroke(width = 1.4f * density, cap = StrokeCap.Round) }
    val colorPipAmberGold = remember { Color(0xFFC8B84A) }
    val colorPipExpandedBg = remember { Color(0xFF1E232A) }
    val colorYellowHandle = remember { Color(0xFFEAB308) }
    val pipSelectionStroke = remember(density) { Stroke(width = 1.5f * density) }
    val pipHandleWidthPx = remember(density) { 10f * density }
    val pipTileWidthPx = pipExpandedLaneHeightPx
    val pipTileDstSize = remember(pipExpandedLaneHeightPx) { IntSize(pipExpandedLaneHeightPx.toInt(), pipExpandedLaneHeightPx.toInt()) }
    val pipGripStroke = remember(density) { Stroke(width = 1.5f * density, cap = StrokeCap.Round) }
    val pipGripColor = remember { Color(0xFF141414) }
    val colorPinkAddBtn = remember { Color(0xFF297CE8) }
    val colorCoverCardBg = remember { Color(0xFF1E1E24) }
    val colorSoundBarBg = remember { Color(0xFF1F1F24) }
    val pipVolumeBadgeLabels = remember { Array(201) { pct -> if (pct == 0) "🔇" else "🔊 $pct%" } }
    val pinScratchIndices = remember { IntArray(256) }
    val pinScratchAnchors = remember { FloatArray(256) }
    val reusablePainterCtx = remember(zoomState, textMeasurer, textLayoutCache) {
        ReusablePainterCtx(zoomState, textMeasurer, textLayoutCache)
    }

    val fontScale = LocalDensity.current.fontScale
    val timeTextStyle = remember { TextStyle(fontSize = 9.sp, color = Color(0xFF8E8E93)) }
    val rulerLabelWidth5Px = remember(density, fontScale, textMeasurer, timeTextStyle) {
        textMeasurer.measure(
            text = "88:88",
            style = timeTextStyle,
            constraints = Constraints(maxWidth = 1000),
            maxLines = 1
        ).size.width.toFloat()
    }
    val rulerLabelWidth6Px = remember(density, fontScale, textMeasurer, timeTextStyle) {
        textMeasurer.measure(
            text = "888:88",
            style = timeTextStyle,
            constraints = Constraints(maxWidth = 1000),
            maxLines = 1
        ).size.width.toFloat()
    }
    val rulerMinMinorTickSpacingPx = remember(density) {
        TimeRulerMath.MIN_MINOR_TICK_SPACING_DP * density
    }
    val clipLabelStyle = remember { TextStyle(fontSize = 9.sp, color = Color(0x99FFFFFF)) }
    val durationBadgeStyle = remember { TextStyle(fontSize = 10.sp, color = Color.White, fontWeight = FontWeight.Bold) }
    val rowBTextStyle = remember { TextStyle(fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.SemiBold) }
    val rowBBadgeColor = remember { Color(0xCC3E2723) }
    val rowBChevronStroke = remember(density) { Stroke(width = 1.5f * density, cap = StrokeCap.Round) }
    val coverLabelStyle = remember { TextStyle(fontSize = 9.5.sp, color = Color(0xCCFFFFFF), fontWeight = FontWeight.Medium) }
    val soundLabelStyle = remember { TextStyle(fontSize = 12.sp, color = Color(0xAAFFFFFF), fontWeight = FontWeight.Medium) }
    val pipVolStyle = remember { TextStyle(fontSize = 9.5.sp, color = Color.White, fontWeight = FontWeight.Bold) }

    val timeStringCache = remember { TimeStringCache(maxEntries = 200) }
    val secondOffsetCache = remember { SecondOffsetCache(maxSec = 600) }
    val clipTitleCache = remember { ClipTitleCache(maxClips = 100) }
    val durationBadgeCache = remember { DurationBadgeCache(maxEntries = 300) }

    // Official Google Material Icons (Rule R10 pre-allocation)
    val volumeUpPainter = rememberVectorPainter(Icons.AutoMirrored.Filled.VolumeUp)
    val volumeOffPainter = rememberVectorPainter(Icons.AutoMirrored.Filled.VolumeOff)
    val editPencilPainter = rememberVectorPainter(Icons.Default.Edit)
    val whiteColorFilter = remember { ColorFilter.tint(Color.White) }
    val mutedColorFilter = remember { ColorFilter.tint(Color(0xFF8E8E93)) }
    val muteIconSize = remember(density) { Size(18f * density, 18f * density) }
    val editPencilIconSize = remember(density) { Size(10f * density, 10f * density) }
    val muteLabelStyle = remember {
        TextStyle(
            fontSize = 7.8.sp,
            color = Color(0xCCFFFFFF),
            fontWeight = FontWeight.Normal,
            lineHeight = 9.2.sp,
            textAlign = TextAlign.Center
        )
    }

    // Track Mute/Unmute constants
    val muteBtnBorderStroke = remember(density) { Stroke(width = 1f * density) }
    val muteBtnCardBg = remember { Color(0xFF1C1D24) }
    val muteBtnBorderColor = remember { Color(0x33FFFFFF) }

    // Reusable paths (Rule R10: zero allocation in onDraw)
    val clipPath = remember { Path() }
    val selectionPath = remember { Path() }
    val leftHandlePath = remember { Path() }
    val rightHandlePath = remember { Path() }
    val leftChevronPath = remember { Path() }
    val rightChevronPath = remember { Path() }
    val muteBtnCardPath = remember { Path() }

    val pinPath = remember { Path() }
    val pinOutlinePath = remember { Path() }
    val stackedCapPath = remember { Path() }
    val connectorTickPath = remember { Path() }
    val pinSmilePath = remember { Path() }
    val pinTPath = remember { Path() }

    val rowBBarPath = remember { Path() }
    val rowBLeftHandlePath = remember { Path() }
    val rowBRightHandlePath = remember { Path() }
    val rowBLeftChevronPath = remember { Path() }
    val rowBRightChevronPath = remember { Path() }
    val rowBBadgePath = remember { Path() }

    val coverCardPath = remember { Path() }
    val coverLandscapePath = remember { Path() }
    val addBtnPath = remember { Path() }
    val addPlusPath = remember { Path() }
    val addBtnRadiusPx = remember(density) { 6f * density }
    val addPlusStroke = remember(density) { Stroke(width = 2.2f * density, cap = StrokeCap.Round) }

    val pipThinLinePath = remember { Path() }
    val pipLaneCardPath = remember { Path() }
    val pipSelectionPath = remember { Path() }
    val pipLeftHandlePath = remember { Path() }
    val pipRightHandlePath = remember { Path() }
    val pipBadgePath = remember { Path() }

    // Audio Row Resources
    val colorAudioCardBg = remember { Color(0xFF8AB4F8) }
    val colorAudioCardSelectedBg = remember { Color(0xFF93C5FD) }
    val colorAudioHandle = remember { Color.White }
    val colorAudioTrackBg = remember { Color(0x14FFFFFF) }
    val colorSoundWaveformTick = remember { Color(0x66FFFFFF) }
    val audioWhiteSelectionStroke = remember { Stroke(width = 2f * density) }
    val audioLabelStyle = remember { TextStyle(fontSize = 11.sp, color = Color(0xFF0F172A), fontWeight = FontWeight.Bold) }
    val audioCardPath = remember { Path() }
    val audioFadePath = remember { Path() }
    val audioLeftHandlePath = remember { Path() }
    val audioRightHandlePath = remember { Path() }

    val soundBarPath = remember { Path() }

    val keyframeDiamondPath = remember { Path() }
    val keyframeInactiveFillColor = remember { Color.White }
    val keyframeInactiveStrokeColor = remember { Color(0xCC0F172A) }
    val keyframeActiveFillColor = FlowCutAccentEnd
    val keyframeActiveStrokeColor = remember { Color.White }
    val keyframeDiamondStroke = remember(density) { Stroke(width = 1.2f * density) }
    val keyframeGlowStroke = remember(density) { Stroke(width = 2.0f * density) }

    fun DrawScope.drawKeyframeDiamonds(
        item: OverlayItem,
        barCenterY: Float,
        alpha: Float,
        offsetPx: Long,
        halfWidthInt: Int,
        pxPerUs: Double,
        tUs: Long,
        canvasWidth: Float
    ) {
        val kfList = item.keyframes
        if (kfList.isEmpty()) return

        // Highlight only the actively dragged keyframe or the single closest match within 50ms.
        val draggedItemId = draggedKeyframeItemId.value
        val draggedOffUs = draggedKeyframeOffsetUs.value
        val activeIdx = if (draggedItemId == item.id && draggedOffUs != null) {
            KeyframeOps.findClosestIndex(kfList, draggedOffUs, toleranceUs = Long.MAX_VALUE)
        } else {
            KeyframeOps.findClosestIndex(kfList, tUs - item.startUs, EditorViewModel.KEYFRAME_MATCH_TOLERANCE_US)
        }

        for (k in kfList.indices) {
            val kfTimeUs = item.startUs + kfList[k].offsetUs
            val kfX = zoomState.timeUsToX(kfTimeUs, offsetPx, halfWidthInt, pxPerUs)
            if (kfX >= -20f && kfX <= canvasWidth + 20f) {
                val isActive = (k == activeIdx)
                val diamondRadius = (if (isActive) 5.0f else 3.8f) * density
                keyframeDiamondPath.reset()
                keyframeDiamondPath.moveTo(kfX, barCenterY - diamondRadius)
                keyframeDiamondPath.lineTo(kfX + diamondRadius, barCenterY)
                keyframeDiamondPath.lineTo(kfX, barCenterY + diamondRadius)
                keyframeDiamondPath.lineTo(kfX - diamondRadius, barCenterY)
                keyframeDiamondPath.close()

                val baseFill = if (isActive) keyframeActiveFillColor else keyframeInactiveFillColor
                val baseStroke = if (isActive) keyframeActiveStrokeColor else keyframeInactiveStrokeColor
                val fill = if (alpha < 1f) baseFill.copy(alpha = alpha) else baseFill
                val stroke = if (alpha < 1f) baseStroke.copy(alpha = alpha) else baseStroke

                drawPath(path = keyframeDiamondPath, color = fill)
                drawPath(
                    path = keyframeDiamondPath,
                    color = stroke,
                    style = if (isActive) keyframeGlowStroke else keyframeDiamondStroke
                )
            }
        }
    }

    val activeTrimPlayheadUs = remember { mutableLongStateOf(Long.MIN_VALUE) }

    // Asynchronous Filmstrip Thumbnail Cache for PIP Rows (Task T1.4 & Rule R10)
    val pipMediaPaths = remember(overlayItems) {
        overlayItems.filter { it.type == LayerType.IMAGE || it.type == LayerType.VIDEO }
            .map { it.mediaPath }
            .filter { it.isNotEmpty() }
            .distinct()
    }
    val pipThumbLoader = remember(coroutineScope) {
        PipThumbLoader(coroutineScope, maxEntries = ThumbnailService.activeProfile.pipThumbMaxEntries)
    }

    val context = LocalContext.current
    val scrollSpeedPxPerSecRef = remember { FloatArray(1) }
    val thumbnailService = remember(context, coroutineScope) {
        ThumbnailService(context, coroutineScope).apply {
            throttleMode = {
                val m1 = playhead.mode
                val m2 = controller.playhead.mode
                com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.resolveThrottleMode(
                    isFlinging = (m1 == PlayMode.FLINGING || m2 == PlayMode.FLINGING),
                    isScrubbing = (m1 == PlayMode.SCRUBBING || m2 == PlayMode.SCRUBBING),
                    isPlaying = (m1 == PlayMode.PLAYING || m2 == PlayMode.PLAYING),
                    scrollSpeedPxPerSec = scrollSpeedPxPerSecRef[0],
                    backgroundWorkDeferred = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork(),
                    profile = ThumbnailService.activeProfile
                )
            }
        }
    }
    val waveformService = remember(context, coroutineScope) { WaveformService(context, coroutineScope) }

    val viewportWidthRef = remember { FloatArray(1) }

    DisposableEffect(thumbnailService, waveformService, pipThumbLoader) {
        thumbnailService.onGeneratingChanged = { isGen ->
            currentOnThumbnailGeneratingChanged(isGen)
        }
        waveformService.onGeneratingChanged = { isGen ->
            currentOnWaveformGeneratingChanged(isGen)
        }
        onDispose {
            thumbnailService.onGeneratingChanged = null
            waveformService.onGeneratingChanged = null
            thumbnailService.clearMemory()
            pipThumbLoader.clearMemory()
        }
    }

    // Waveform collection for all media paths (Clips + Audio Overlays + Video Overlays)
    val allWaveformPaths = remember(holder.current.project.clips, overlayItems) {
        val paths = mutableListOf<String>()
        for (c in holder.current.project.clips) {
            if (c.path.isNotEmpty()) paths.add(c.path)
        }
        for (o in overlayItems) {
            if ((o.type == LayerType.AUDIO || o.type == LayerType.VIDEO) && o.mediaPath.isNotEmpty()) {
                paths.add(o.mediaPath)
            }
        }
        paths.distinct()
    }

    LaunchedEffect(allWaveformPaths) {
        waveformService.ensure(allWaveformPaths) {
            currentOnWakeFrameDriver()
        }
    }

    // Main-Track Filmstrip Thumbnail Scheduler (Rule R3 & R10 compliant: zero recompositions,
    // real-time streaming during scroll/play, velocity-adaptive throttling, directional lookahead,
    // and automatic coarse clip anchor prewarming)
    LaunchedEffect(thumbnailService, holder, density) {
        withContext(Dispatchers.Default) {
        var lastSnapVersion = Long.MIN_VALUE
        var lastAnchorSnapVersion = Long.MIN_VALUE
        var lastZoomKey = Long.MIN_VALUE
        var lastPlayheadBucket = Long.MIN_VALUE
        var lastWidthBucket = -1
        var lastMode = playhead.mode
        var lastSampleTimeMs = android.os.SystemClock.uptimeMillis()
        var lastSampleTUs = playhead.timeUs
        var scrollDir = 0
        var idleCycles = 0
        val msPerSecond = java.util.concurrent.TimeUnit.SECONDS.toMillis(1L).toDouble()

        class PrioritizedReq(val sortKey: Long, val req: ThumbnailService.TileRequest)

        while (isActive) {
            val mode = playhead.mode
            if (lastMode == PlayMode.FLINGING && mode != PlayMode.FLINGING) {
                withContext(Dispatchers.Main) {
                    currentOnScrollingStateChanged(false)
                }
            }

            val snap = holder.current
            val tUs = playhead.timeUs
            val dpPerSec = zoomState.dpPerSecond
            val pxPerSec = dpPerSec * density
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

            // Schedule coarse clip anchor prewarm whenever clip list/trim changes
            if (snap.version != lastAnchorSnapVersion) {
                lastAnchorSnapVersion = snap.version
                val clips = snap.project.clips
                if (clips.isNotEmpty()) {
                    val anchors = ArrayList<ThumbnailService.ClipAnchorSpec>(clips.size)
                    for (c in clips) {
                        if (c.path.isNotEmpty()) {
                            val m = c.map()
                            anchors.add(ThumbnailService.ClipAnchorSpec(c.path, m.inUs, m.outUs))
                        }
                    }
                    thumbnailService.prewarmClipAnchors(anchors) {
                        currentOnWakeFrameDriver()
                    }
                }
            }

            val cellStepUs = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeTimelineCellStepUs(
                pxPerSec = pxPerSec,
                dpPerSec = dpPerSec
            )

            val widthPx = viewportWidthRef[0]
            val widthBucket = (widthPx / 32f).toInt()
            val zoomKey = (dpPerSec * 4.0).roundToLong()
            val playheadBucket = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computePlayheadScrollBucket(
                playheadUs = tUs,
                cellStepUs = cellStepUs
            )

            val isActivelyMoving = (mode == PlayMode.SCRUBBING || mode == PlayMode.FLINGING || mode == PlayMode.PLAYING)
            val justSettled = (lastMode == PlayMode.SCRUBBING || lastMode == PlayMode.FLINGING || lastMode == PlayMode.PLAYING) &&
                mode == PlayMode.PAUSED
            val stateChanged = snap.version != lastSnapVersion ||
                zoomKey != lastZoomKey ||
                playheadBucket != lastPlayheadBucket ||
                widthBucket != lastWidthBucket

            if (stateChanged || justSettled) {
                lastSnapVersion = snap.version
                lastZoomKey = zoomKey
                lastPlayheadBucket = playheadBucket
                lastWidthBucket = widthBucket

                val nClips = snap.main.n
                if (nClips > 0) {
                    val effectiveHalfW = if (widthPx > 10f) widthPx / 2f else (220f * density)
                    val visibleHalfUs = if (pxPerUs > 0.0) {
                        (effectiveHalfW / pxPerUs).toLong().coerceIn(1_500_000L, 90_000_000L)
                    } else {
                        8_000_000L
                    }

                    // Directional lookahead: bias prefetch ahead in scroll direction so tiles arrive before entering screen
                    val leftSpanUs: Long
                    val rightSpanUs: Long
                    when {
                        scrollDir > 0 -> {
                            leftSpanUs = (visibleHalfUs * 1.15).toLong()
                            rightSpanUs = (visibleHalfUs * 2.25).toLong()
                        }
                        scrollDir < 0 -> {
                            leftSpanUs = (visibleHalfUs * 2.25).toLong()
                            rightSpanUs = (visibleHalfUs * 1.15).toLong()
                        }
                        else -> {
                            leftSpanUs = (visibleHalfUs * 1.6).toLong()
                            rightSpanUs = (visibleHalfUs * 1.6).toLong()
                        }
                    }

                    val minVisibleUs = (tUs - leftSpanUs).coerceAtLeast(0L)
                    val maxVisibleUs = tUs + rightSpanUs

                    val prioritized = ArrayList<PrioritizedReq>(40)
                    for (k in 0 until nClips) {
                        val clipStartUs = msToUs(snap.main.startMs[k])
                        val clipEndUs = msToUs(snap.main.endMs[k])
                        if (clipEndUs < minVisibleUs || clipStartUs > maxVisibleUs) continue

                        val clipObj = snap.project.clips.getOrNull(k) ?: continue
                        if (clipObj.path.isEmpty()) continue

                        // Exact same cell alignment as Canvas onDraw
                        val visibleStartUs = maxOf(clipStartUs, minVisibleUs)
                        val visibleEndUs = minOf(clipEndUs, maxVisibleUs)
                        val cell0 = maxOf(0L, (visibleStartUs - clipStartUs) / cellStepUs)
                        val cell1 = minOf(
                            (clipEndUs - clipStartUs) / cellStepUs,
                            (visibleEndUs - clipStartUs) / cellStepUs
                        )

                        for (cellIdx in cell0..cell1) {
                            val cellTimeUs = clipStartUs + cellIdx * cellStepUs
                            if (cellTimeUs >= clipEndUs) break
                            val localUs = (cellTimeUs - clipStartUs).coerceAtLeast(0L)
                            val sourceUs = clipObj.map().sourceUs(localUs)
                            val rawDistUs = abs(cellTimeUs - tUs)
                            val isOnScreen = rawDistUs <= visibleHalfUs
                            val isInScrollDir = (scrollDir > 0 && cellTimeUs >= tUs) || (scrollDir < 0 && cellTimeUs <= tUs)
                            val sortKey = when {
                                isOnScreen -> rawDistUs
                                isInScrollDir -> visibleHalfUs + (rawDistUs - visibleHalfUs)
                                else -> (visibleHalfUs * 4L) + rawDistUs
                            }
                            prioritized.add(
                                PrioritizedReq(
                                    sortKey = sortKey,
                                    req = ThumbnailService.TileRequest(clipObj.path, sourceUs)
                                )
                            )
                        }
                    }

                    // Order: On-screen center-outward -> Directional lookahead -> Trailing margin
                    prioritized.sortBy { it.sortKey }
                    val requests = ArrayList<ThumbnailService.TileRequest>(prioritized.size)
                    for (i in prioritized.indices) {
                        requests.add(prioritized[i].req)
                    }
                    thumbnailService.requestTiles(requests) {
                        currentOnWakeFrameDriver()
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
                isActivelyMoving -> 60L
                idleCycles < 4 -> 100L
                idleCycles < 10 -> 250L
                else -> 500L
            }
            delay(pollDelayMs)
        }
        }
    }

    LaunchedEffect(pipMediaPaths) {
        pipThumbLoader.ensure(pipMediaPaths) {
            currentOnWakeFrameDriver()
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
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

                    val trimHandleHit = if (!currentIsLoaderActive && selectedClipIndex in 0 until snapshotOnDown.main.n) {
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

                    val keyframeHitOnDown = if (!currentIsLoaderActive && !isTrimCandidate && selectedOverlayId != null) {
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

                    val overlayTrimHitRaw = if (!currentIsLoaderActive && !isTrimCandidate && selectedOverlayId != null) {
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

                    val curKfItem = keyframeHitOnDown?.let { hit ->
                        currentOverlayItems.firstOrNull { it.id == hit.itemId }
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
                            selectedOverlayId = selectedOverlayId
                        )
                    } else null

                    val isPinCandidate = pinHitOnDown != null
                    val curPinItem = when (pinHitOnDown) {
                        is TimelineSelection.OverlaySelected -> currentOverlayItems.firstOrNull { it.id == pinHitOnDown.itemId }
                        is TimelineSelection.OverlappingPinsClicked -> {
                            val inCluster = currentOverlayItems.firstOrNull { it.id == selectedOverlayId && it.id in pinHitOnDown.itemIds }
                            inCluster ?: currentOverlayItems.firstOrNull { it.id == pinHitOnDown.itemIds.firstOrNull() }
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

                    // Mode B: Long-Press Drag-and-Drop candidate on PIP / Audio bars (Row D) or active upper overlay bar (Row B)
                    val isPipGroup = focus is TimelineFocusState.S1_PIP_GROUP || focus is TimelineFocusState.S2_PIP_ITEM
                    val isAudioGroup = focus is TimelineFocusState.S5_AUDIO_GROUP || focus is TimelineFocusState.S6_AUDIO_ITEM
                    val rowBBarCandidateItem: OverlayItem? = if (!currentIsLoaderActive && !isTrimCandidate && !isOverlayTrimCandidate && !isKeyframeCandidate && !isPinCandidate &&
                        isUpperPinSelOnDown && selectedOverlayId != null && down.position.y in rowBTopPx..rowBBottomPx) {
                        val selItem = currentOverlayItems.firstOrNull { it.id == selectedOverlayId }
                        if (selItem != null) {
                            val downTimeUs = zoomState.xToTimeUs(down.position.x, playhead.timeUs, halfWidthPxOnDown, density)
                            if (downTimeUs in selItem.startUs..selItem.endUs) selItem else null
                        } else null
                    } else null
                    val barCandidateItem: OverlayItem? = if (!currentIsLoaderActive && !isTrimCandidate && !isOverlayTrimCandidate && !isKeyframeCandidate && !isPinCandidate &&
                        rowBBarCandidateItem == null &&
                        (isPipGroup || isAudioGroup) && down.position.y in rowDTopPx..lower4RowsBottomPx) {
                        val lane = ((down.position.y - rowDTopPx) / lowerRowStepPx).toInt().coerceIn(0, 3)
                        val downTimeUs = zoomState.xToTimeUs(down.position.x, playhead.timeUs, halfWidthPxOnDown, density)
                        val groupType = if (isPipGroup) LayerTrackGroup.PIP else LayerTrackGroup.AUDIO
                        currentOverlayItems.firstOrNull {
                            it.trackGroup() == groupType && it.laneIndex.coerceIn(0, 3) == lane && downTimeUs in it.startUs..it.endUs
                        }
                    } else null

                    val isRowBBarCandidate = rowBBarCandidateItem != null
                    val initialRowBStartUs = rowBBarCandidateItem?.startUs ?: 0L
                    val initialRowBEndUs = rowBBarCandidateItem?.endUs ?: 0L
                    val initialRowBLane = rowBBarCandidateItem?.laneIndex ?: 0
                    val rowBDurationUs = rowBBarCandidateItem?.durationUs ?: 0L
                    val rowBMaxStartUs = (totalTimelineUsOnDown - rowBDurationUs).coerceAtLeast(0L)
                    var currentRowBStartUs = initialRowBStartUs
                    var currentRowBEndUs = initialRowBEndUs
                    var isRowBBarDragging = false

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
                        currentOverlayItems.firstOrNull { it.id == selectedOverlayId }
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

                    val reportedNaturalUs = if (isTrimCandidate && curClip != null) {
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
                            otherClipsDurationUs = otherClipsDurationUs
                        )
                    } else null

                    var currentInUs = initialInUs
                    var currentOutUs = initialOutUs
                    var currentFreezeDurationMs = initialClipDurationMs
                    var didStartTrimPreview = false
                    var lastTrimPreviewUs = Long.MIN_VALUE
                    var lastVirtualPlayheadUs = Long.MIN_VALUE
                    var didStartOverlayTrim = false
                    var lastOverlaySeekUs = Long.MIN_VALUE
                    var currentFingerX = down.position.x
                    var currentFingerY = down.position.y
                    var accumulatedAutoScrollUs = 0L
                    var autoScrollJob: Job? = null
                    val maxScrollSpeedPxPerSec = 300f * density
                    val edgeZonePx = 48f * density
                    var scrollRemainderUs = 0.0
                    var hasShownDurationToast = false

                    val snapThresholdUs = TimelineSnapMath.computeThresholdUs(pxPerUsAtStart, density)
                    val initialMainClipStartUs = if (isTrimCandidate && selectedClipIndex in 0 until snapshotOnDown.main.n) {
                        msToUs(snapshotOnDown.main.startMs[selectedClipIndex])
                    } else 0L
                    val initialMainClipEndUs = if (isTrimCandidate && selectedClipIndex in 0 until snapshotOnDown.main.n) {
                        msToUs(snapshotOnDown.main.endMs[selectedClipIndex])
                    } else 0L
                    val mainTrimSnapTargets = if (isTrimCandidate) {
                        TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeMainClipEdgeIndex = selectedClipIndex,
                            excludeMainClipIsLeft = isLeftHandle,
                            includePlayhead = true
                        )
                    } else LongArray(0)
                    val overlayTrimSnapTargets = if (isOverlayTrimCandidate && curOverlayItem != null) {
                        TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = curOverlayItem.id,
                            includePlayhead = true
                        )
                    } else LongArray(0)
                    val keyframeSnapTargets = if (isKeyframeCandidate && curKfItem != null) {
                        TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = curKfItem.id,
                            includePlayhead = true
                        )
                    } else LongArray(0)
                    val pinSnapTargets = if (isPinCandidate && curPinItem != null) {
                        TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = curPinItem.id,
                            includePlayhead = true
                        )
                    } else LongArray(0)
                    val rowBSnapTargets = if (isRowBBarCandidate && rowBBarCandidateItem != null) {
                        TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = rowBBarCandidateItem.id,
                            includePlayhead = true
                        )
                    } else LongArray(0)
                    val barSnapTargets = if (isBarCandidate && barCandidateItem != null) {
                        TimelineSnapMath.collectSnapTargets(
                            snapshot = snapshotOnDown,
                            overlayItems = currentOverlayItems,
                            playheadUs = initialPlayheadUs,
                            excludeOverlayId = barCandidateItem.id,
                            includePlayhead = true
                        )
                    } else LongArray(0)
                    var lastSnapGuideUs = Long.MIN_VALUE
                    fun updateSnapGuide(guideUs: Long) {
                        if (guideUs != Long.MIN_VALUE && guideUs != lastSnapGuideUs) {
                            try {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            } catch (_: Throwable) {}
                        }
                        lastSnapGuideUs = guideUs
                        activeSnapGuideUs.longValue = guideUs
                    }

                    fun updateTrim(fingerX: Float) {
                        val bounds = trimBounds ?: return
                        if (pxPerUsAtStart <= 0.0) return
                        val totalDxPx = fingerX - startTouchX
                        val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong()
                        val rawEffectiveDeltaUs = dragDeltaUs + accumulatedAutoScrollUs

                        val anchorEdgeUs = if (isLeftHandle) initialMainClipStartUs else initialMainClipEndUs
                        val candidateEdgeUs = anchorEdgeUs + rawEffectiveDeltaUs
                        val snapRes = TimelineSnapMath.snapEdge(
                            candidateUs = candidateEdgeUs,
                            targets = mainTrimSnapTargets,
                            thresholdUs = snapThresholdUs
                        )
                        val effectiveDeltaUs = if (snapRes.snapped) {
                            snapRes.timeUs - anchorEdgeUs
                        } else {
                            rawEffectiveDeltaUs
                        }
                        updateSnapGuide(snapRes.guideUs)

                        val step = TimelineTrimMath.evaluateClipTrimDrag(
                            initialMap = initialMap,
                            initialClipDurationMs = initialClipDurationMs,
                            bounds = bounds,
                            isLeftHandle = isLeftHandle,
                            effectiveTimelineDeltaUs = effectiveDeltaUs
                        )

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
                                            inUs = initialMap.inUs,
                                            outUs = initialMap.inUs,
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
                            accumulatedAutoScrollUs = accumulatedAutoScrollUs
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
                        if (pxPerUsAtStart <= 0.0 || curOverlayItem == null) return
                        val totalDxPx = fingerX - startTouchX
                        val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong()
                        val effectiveDeltaUs = dragDeltaUs + accumulatedAutoScrollUs
                        val totalTimelineUs = msToUs(holder.current.totalMs)

                        val rawStartUs: Long
                        val rawEndUs: Long
                        if (isOverlayLeftHandle) {
                            val unsnappedStart = initialOverlayStartUs + effectiveDeltaUs
                            val snapRes = TimelineSnapMath.snapEdge(
                                candidateUs = unsnappedStart,
                                targets = overlayTrimSnapTargets,
                                thresholdUs = snapThresholdUs,
                                minUs = 0L,
                                maxUs = initialOverlayEndUs
                            )
                            rawStartUs = if (snapRes.snapped) snapRes.timeUs else unsnappedStart
                            rawEndUs = initialOverlayEndUs
                            updateSnapGuide(snapRes.guideUs)
                            if (curOverlayItem.naturalDurationUs > 0L) {
                                val speedVal = if (curOverlayItem.speed > 0f) curOverlayItem.speed.toDouble() else 1.0
                                val minAllowedStartUs = initialOverlayStartUs - (curOverlayItem.sourceInUs.toDouble() / speedVal).toLong()
                                if (rawStartUs < minAllowedStartUs && !hasShownDurationToast) {
                                    hasShownDurationToast = true
                                    currentOnToast("Cannot exceed media start")
                                }
                            }
                        } else {
                            val unsnappedEnd = initialOverlayEndUs + effectiveDeltaUs
                            val snapRes = TimelineSnapMath.snapEdge(
                                candidateUs = unsnappedEnd,
                                targets = overlayTrimSnapTargets,
                                thresholdUs = snapThresholdUs,
                                minUs = initialOverlayStartUs,
                                maxUs = totalTimelineUs.coerceAtLeast(initialOverlayStartUs)
                            )
                            rawStartUs = initialOverlayStartUs
                            rawEndUs = if (snapRes.snapped) snapRes.timeUs else unsnappedEnd
                            updateSnapGuide(snapRes.guideUs)
                            if (curOverlayItem.naturalDurationUs > 0L) {
                                val speedVal = if (curOverlayItem.speed > 0f) curOverlayItem.speed.toDouble() else 1.0
                                val remainingMediaUs = (curOverlayItem.naturalDurationUs - curOverlayItem.sourceInUs).coerceAtLeast(0L)
                                val maxTimelineSpanUs = (remainingMediaUs.toDouble() / speedVal).toLong()
                                val maxAllowedEndUs = initialOverlayStartUs + maxTimelineSpanUs
                                if (rawEndUs > maxAllowedEndUs && !hasShownDurationToast) {
                                    hasShownDurationToast = true
                                    currentOnToast("Cannot exceed media duration")
                                }
                            } else if (rawEndUs > totalTimelineUs && !hasShownDurationToast) {
                                hasShownDurationToast = true
                                currentOnToast("Cannot exceed video duration")
                            }
                        }

                        val (newStartUs, newEndUs) = com.flowcut.app.engine.clampItemTrimBoundsOnRow(
                            items = currentOverlayItems,
                            itemId = curOverlayItem.id,
                            candidateStartUs = rawStartUs,
                            candidateEndUs = rawEndUs,
                            totalProjectDurationUs = totalTimelineUs
                        )

                        val overlayChanged = newStartUs != currentOverlayStartUs || newEndUs != currentOverlayEndUs
                        if (overlayChanged) {
                            currentOverlayStartUs = newStartUs
                            currentOverlayEndUs = newEndUs
                            currentOnLiveOverlayTrim(curOverlayItem.id, newStartUs, newEndUs)
                        }

                        val seekUs = if (isOverlayLeftHandle) newStartUs else newEndUs
                        if (didStartOverlayTrim && !overlayChanged && seekUs == lastOverlaySeekUs) {
                            return
                        }
                        didStartOverlayTrim = true
                        lastOverlaySeekUs = seekUs
                        if (seekUs != playhead.timeUs) {
                            controller.seekTo(seekUs)
                        }
                        currentOnWakeFrameDriver()
                    }

                    fun updateTimelineEdgeAutoScroll(onAutoScrolled: (Long) -> Unit) {
                        val canvasW = size.width.toFloat()
                        val inLeftZone = currentFingerX < edgeZonePx
                        val inRightZone = currentFingerX > canvasW - edgeZonePx
                        if ((inLeftZone || inRightZone) && autoScrollJob == null) {
                            autoScrollJob = coroutineScope.launch {
                                var lastNanos = System.nanoTime()
                                while (isActive) {
                                    delay(16L)
                                    val nowNanos = System.nanoTime()
                                    val dtSec = ((nowNanos - lastNanos) / 1_000_000_000.0).coerceIn(0.001, 0.050)
                                    lastNanos = nowNanos

                                    val w = size.width.toFloat()
                                    val fX = currentFingerX
                                    val speedFactor = when {
                                        fX < edgeZonePx -> -((edgeZonePx - fX) / edgeZonePx).coerceIn(0f, 1f)
                                        fX > w - edgeZonePx -> ((fX - (w - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                                        else -> 0f
                                    }
                                    if (speedFactor == 0f) break

                                    val deltaPx = speedFactor * maxScrollSpeedPxPerSec * dtSec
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
                                autoScrollJob = null
                            }
                        } else if (!inLeftZone && !inRightZone) {
                            autoScrollJob?.cancel()
                            autoScrollJob = null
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
                    } else if (!currentIsLoaderActive && rowBBarCandidateItem != null) {
                        coroutineScope.launch {
                            delay(250L) // 250ms press hold for Row B (Text / Sticker / Filter / Effect / Mosaic) bar drag
                            if (!isDragging && !isZooming && !wasMovingOnDown) {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                isRowBBarDragging = true
                                wasLongPressed = true
                                draggedOverlayId.value = rowBBarCandidateItem.id
                                currentOnSelect(TimelineSelection.OverlaySelected(rowBBarCandidateItem.id))
                                currentOnWakeFrameDriver()
                            }
                        }
                    } else if (!currentIsLoaderActive && isPinCandidate && curPinItem != null) {
                        coroutineScope.launch {
                            delay(220L) // Hold Row A pin to highlight it & dim other timeline elements immediately
                            if (!isDragging && !isZooming && !wasMovingOnDown && !isPinDragging) {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                isPinDragging = true
                                wasLongPressed = true
                                draggedOverlayId.value = curPinItem.id
                                currentOnSelect(TimelineSelection.OverlaySelected(curPinItem.id))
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
                                    selection = currentSel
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
                                    }
                                    if (isTrimming) {
                                        currentFingerX = change.position.x
                                        updateTrim(currentFingerX)

                                        val canvasW = size.width.toFloat()
                                        val inLeftZone = currentFingerX < edgeZonePx
                                        val inRightZone = currentFingerX > canvasW - edgeZonePx

                                        if ((inLeftZone || inRightZone) && autoScrollJob == null) {
                                            autoScrollJob = coroutineScope.launch {
                                                var lastNanos = System.nanoTime()
                                                while (isActive) {
                                                    delay(16L)
                                                    val nowNanos = System.nanoTime()
                                                    val dtSec = ((nowNanos - lastNanos) / 1_000_000_000.0).coerceIn(0.001, 0.050)
                                                    lastNanos = nowNanos

                                                    val w = size.width.toFloat()
                                                    val fX = currentFingerX
                                                    val speedFactor = when {
                                                        fX < edgeZonePx -> -((edgeZonePx - fX) / edgeZonePx).coerceIn(0f, 1f)
                                                        fX > w - edgeZonePx -> ((fX - (w - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                                                        else -> 0f
                                                    }

                                                    if (speedFactor == 0f) break

                                                    val deltaPx = speedFactor * maxScrollSpeedPxPerSec * dtSec
                                                    if (pxPerUsAtStart > 0.0) {
                                                        val rawDeltaUs = (deltaPx / pxPerUsAtStart) + scrollRemainderUs
                                                        val deltaUs = rawDeltaUs.roundToLong()
                                                        scrollRemainderUs = rawDeltaUs - deltaUs

                                                        if (deltaUs != 0L && trimBounds != null) {
                                                            val dragDeltaUs = ((fX - startTouchX) / pxPerUsAtStart).roundToLong()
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
                                                autoScrollJob = null
                                            }
                                        } else if (!inLeftZone && !inRightZone) {
                                            autoScrollJob?.cancel()
                                            autoScrollJob = null
                                        }
                                    }
                                    change.consume()
                                } else if (isOverlayTrimCandidate) {
                                    val totalDxPx = change.position.x - startTouchX
                                    val dragDist = abs(totalDxPx)
                                    if (!isTrimming && dragDist > dragSlop) {
                                        isTrimming = true
                                    }
                                    if (isTrimming) {
                                        currentFingerX = change.position.x
                                        updateOverlayTrim(currentFingerX)

                                        val canvasW = size.width.toFloat()
                                        val inLeftZone = currentFingerX < edgeZonePx
                                        val inRightZone = currentFingerX > canvasW - edgeZonePx

                                        if ((inLeftZone || inRightZone) && autoScrollJob == null) {
                                            autoScrollJob = coroutineScope.launch {
                                                var lastNanos = System.nanoTime()
                                                while (isActive) {
                                                    delay(16L)
                                                    val nowNanos = System.nanoTime()
                                                    val dtSec = ((nowNanos - lastNanos) / 1_000_000_000.0).coerceIn(0.001, 0.050)
                                                    lastNanos = nowNanos

                                                    val w = size.width.toFloat()
                                                    val fX = currentFingerX
                                                    val speedFactor = when {
                                                        fX < edgeZonePx -> -((edgeZonePx - fX) / edgeZonePx).coerceIn(0f, 1f)
                                                        fX > w - edgeZonePx -> ((fX - (w - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                                                        else -> 0f
                                                    }

                                                    if (speedFactor == 0f) break

                                                    val deltaPx = speedFactor * maxScrollSpeedPxPerSec * dtSec
                                                    if (pxPerUsAtStart > 0.0) {
                                                        val rawDeltaUs = (deltaPx / pxPerUsAtStart) + scrollRemainderUs
                                                        val deltaUs = rawDeltaUs.roundToLong()
                                                        scrollRemainderUs = rawDeltaUs - deltaUs

                                                        if (deltaUs != 0L && curOverlayItem != null) {
                                                            val dragDeltaUs = ((fX - startTouchX) / pxPerUsAtStart).roundToLong()
                                                            val candidateEffectiveUs = dragDeltaUs + accumulatedAutoScrollUs + deltaUs
                                                            val candStartUs = if (isOverlayLeftHandle) initialOverlayStartUs + candidateEffectiveUs else initialOverlayStartUs
                                                            val candEndUs = if (isOverlayLeftHandle) initialOverlayEndUs else initialOverlayEndUs + candidateEffectiveUs
                                                            val totalTimelineUs = msToUs(holder.current.totalMs)
                                                            val (clampedStart, clampedEnd) = com.flowcut.app.engine.clampItemTrimBoundsOnRow(
                                                                items = currentOverlayItems,
                                                                itemId = curOverlayItem.id,
                                                                candidateStartUs = candStartUs,
                                                                candidateEndUs = candEndUs,
                                                                totalProjectDurationUs = totalTimelineUs
                                                            )
                                                            if (clampedStart != currentOverlayStartUs || clampedEnd != currentOverlayEndUs) {
                                                                val actualStepUs = if (isOverlayLeftHandle) {
                                                                    clampedStart - currentOverlayStartUs
                                                                } else {
                                                                    clampedEnd - currentOverlayEndUs
                                                                }
                                                                val boundedStepUs = if (deltaUs > 0L) {
                                                                    actualStepUs.coerceIn(0L, deltaUs)
                                                                } else {
                                                                    actualStepUs.coerceIn(deltaUs, 0L)
                                                                }
                                                                if (boundedStepUs != 0L) {
                                                                    accumulatedAutoScrollUs += boundedStepUs
                                                                    updateOverlayTrim(currentFingerX)
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                autoScrollJob = null
                                            }
                                        } else if (!inLeftZone && !inRightZone) {
                                            autoScrollJob?.cancel()
                                            autoScrollJob = null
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
                                        draggedKeyframeOffsetUs.value = initialKfOffsetUs
                                        try {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        } catch (_: Throwable) {}
                                    }
                                    if (isKeyframeDragging) {
                                        currentFingerX = change.position.x
                                        currentFingerY = change.position.y
                                        if (pxPerUsAtStart > 0.0) {
                                            val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong() + accumulatedAutoScrollUs
                                            val rawAbsUs = curKfItem.startUs + (initialKfOffsetUs + dragDeltaUs).coerceIn(0L, kfMaxOffsetUs)
                                            val snapRes = TimelineSnapMath.snapEdge(
                                                candidateUs = rawAbsUs,
                                                targets = keyframeSnapTargets,
                                                thresholdUs = snapThresholdUs,
                                                minUs = curKfItem.startUs,
                                                maxUs = curKfItem.startUs + kfMaxOffsetUs
                                            )
                                            updateSnapGuide(snapRes.guideUs)
                                            val newOffsetUs = (snapRes.timeUs - curKfItem.startUs).coerceIn(0L, kfMaxOffsetUs)
                                            if (newOffsetUs != currentKfOffsetUs) {
                                                currentKfOffsetUs = newOffsetUs
                                                draggedKeyframeOffsetUs.value = newOffsetUs
                                                currentOnLiveMoveKeyframe(curKfItem.id, keyframeHitOnDown.keyframeIndex, newOffsetUs)
                                                currentOnWakeFrameDriver()
                                            }
                                        }
                                        updateTimelineEdgeAutoScroll { accUs ->
                                            val totalDx = currentFingerX - startTouchX
                                            val dragDeltaUs = (totalDx / pxPerUsAtStart).roundToLong() + accUs
                                            val rawAbsUs = curKfItem.startUs + (initialKfOffsetUs + dragDeltaUs).coerceIn(0L, kfMaxOffsetUs)
                                            val snapRes = TimelineSnapMath.snapEdge(
                                                candidateUs = rawAbsUs,
                                                targets = keyframeSnapTargets,
                                                thresholdUs = snapThresholdUs,
                                                minUs = curKfItem.startUs,
                                                maxUs = curKfItem.startUs + kfMaxOffsetUs
                                            )
                                            updateSnapGuide(snapRes.guideUs)
                                            val nOffsetUs = (snapRes.timeUs - curKfItem.startUs).coerceIn(0L, kfMaxOffsetUs)
                                            if (nOffsetUs != currentKfOffsetUs) {
                                                currentKfOffsetUs = nOffsetUs
                                                draggedKeyframeOffsetUs.value = nOffsetUs
                                                currentOnLiveMoveKeyframe(curKfItem.id, keyframeHitOnDown.keyframeIndex, nOffsetUs)
                                            }
                                        }
                                    }
                                    change.consume()
                                } else if (isPinCandidate && curPinItem != null) {
                                    val totalDxPx = change.position.x - startTouchX
                                    val dragDist = abs(totalDxPx)
                                    if (!isPinDragging && dragDist > dragSlop) {
                                        isPinDragging = true
                                        longPressJob?.cancel()
                                        draggedOverlayId.value = curPinItem.id
                                        currentOnSelect(TimelineSelection.OverlaySelected(curPinItem.id))
                                        currentOnWakeFrameDriver()
                                    }
                                    if (isPinDragging) {
                                        currentFingerX = change.position.x
                                        currentFingerY = change.position.y
                                        if (pxPerUsAtStart > 0.0) {
                                            val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong() + accumulatedAutoScrollUs
                                            val snapRes = TimelineSnapMath.snapSpan(
                                                candidateStartUs = initialPinStartUs + dragDeltaUs,
                                                durationUs = pinDurationUs,
                                                minStartUs = pinMinStartUs,
                                                maxStartUs = pinMaxStartUs,
                                                targets = pinSnapTargets,
                                                thresholdUs = snapThresholdUs
                                            )
                                            updateSnapGuide(snapRes.guideUs)
                                            if (snapRes.startUs != currentPinStartUs) {
                                                currentPinStartUs = snapRes.startUs
                                                currentPinEndUs = snapRes.endUs
                                                currentOnLiveOverlayMove(curPinItem.id, initialPinLane, snapRes.startUs, snapRes.endUs)
                                                currentOnWakeFrameDriver()
                                            }
                                        }
                                        updateTimelineEdgeAutoScroll { accUs ->
                                            val totalDx = currentFingerX - startTouchX
                                            val dragDeltaUs = (totalDx / pxPerUsAtStart).roundToLong() + accUs
                                            val snapRes = TimelineSnapMath.snapSpan(
                                                candidateStartUs = initialPinStartUs + dragDeltaUs,
                                                durationUs = pinDurationUs,
                                                minStartUs = pinMinStartUs,
                                                maxStartUs = pinMaxStartUs,
                                                targets = pinSnapTargets,
                                                thresholdUs = snapThresholdUs
                                            )
                                            updateSnapGuide(snapRes.guideUs)
                                            if (snapRes.startUs != currentPinStartUs) {
                                                currentPinStartUs = snapRes.startUs
                                                currentPinEndUs = snapRes.endUs
                                                currentOnLiveOverlayMove(curPinItem.id, initialPinLane, snapRes.startUs, snapRes.endUs)
                                            }
                                        }
                                    }
                                    change.consume()
                                } else if (isRowBBarDragging && rowBBarCandidateItem != null) {
                                    longPressJob?.cancel()
                                    currentFingerX = change.position.x
                                    currentFingerY = change.position.y
                                    val totalDxPx = change.position.x - startTouchX
                                    if (pxPerUsAtStart > 0.0) {
                                        val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong() + accumulatedAutoScrollUs
                                        val snapRes = TimelineSnapMath.snapSpan(
                                            candidateStartUs = initialRowBStartUs + dragDeltaUs,
                                            durationUs = rowBDurationUs,
                                            minStartUs = 0L,
                                            maxStartUs = rowBMaxStartUs,
                                            targets = rowBSnapTargets,
                                            thresholdUs = snapThresholdUs
                                        )
                                        updateSnapGuide(snapRes.guideUs)
                                        if (snapRes.startUs != currentRowBStartUs) {
                                            currentRowBStartUs = snapRes.startUs
                                            currentRowBEndUs = snapRes.endUs
                                            currentOnLiveOverlayMove(rowBBarCandidateItem.id, initialRowBLane, snapRes.startUs, snapRes.endUs)
                                            currentOnWakeFrameDriver()
                                        }
                                    }
                                    updateTimelineEdgeAutoScroll { accUs ->
                                        val totalDx = currentFingerX - startTouchX
                                        val dragDeltaUs = (totalDx / pxPerUsAtStart).roundToLong() + accUs
                                        val snapRes = TimelineSnapMath.snapSpan(
                                            candidateStartUs = initialRowBStartUs + dragDeltaUs,
                                            durationUs = rowBDurationUs,
                                            minStartUs = 0L,
                                            maxStartUs = rowBMaxStartUs,
                                            targets = rowBSnapTargets,
                                            thresholdUs = snapThresholdUs
                                        )
                                        updateSnapGuide(snapRes.guideUs)
                                        if (snapRes.startUs != currentRowBStartUs) {
                                            currentRowBStartUs = snapRes.startUs
                                            currentRowBEndUs = snapRes.endUs
                                            currentOnLiveOverlayMove(rowBBarCandidateItem.id, initialRowBLane, snapRes.startUs, snapRes.endUs)
                                        }
                                    }
                                    change.consume()
                                } else if (isBarDragging && barCandidateItem != null) {
                                    longPressJob?.cancel()
                                    currentFingerX = change.position.x
                                    currentFingerY = change.position.y
                                    val totalDxPx = change.position.x - startTouchX
                                    if (pxPerUsAtStart > 0.0) {
                                        val dragDeltaUs = (totalDxPx / pxPerUsAtStart).roundToLong() + accumulatedAutoScrollUs
                                        val totalTimelineUs = msToUs(holder.current.totalMs)
                                        val barMaxStartUs = (totalTimelineUs - barDurationUs).coerceAtLeast(0L)
                                        val snapRes = TimelineSnapMath.snapSpan(
                                            candidateStartUs = initialBarStartUs + dragDeltaUs,
                                            durationUs = barDurationUs,
                                            minStartUs = 0L,
                                            maxStartUs = barMaxStartUs,
                                            targets = barSnapTargets,
                                            thresholdUs = snapThresholdUs
                                        )
                                        val desiredStartUs = snapRes.startUs
                                        val targetLane = ((currentFingerY - rowDTopPx) / lowerRowStepPx).toInt().coerceIn(0, 3)
                                        val validPos = com.flowcut.app.engine.findValidDropPositionOnRows(
                                            items = currentOverlayItems,
                                            itemId = barCandidateItem.id,
                                            targetLaneIndex = targetLane,
                                            desiredStartUs = desiredStartUs,
                                            totalProjectDurationUs = totalTimelineUs
                                        )
                                        if (validPos != null) {
                                            val snappedMatched = snapRes.snapped && validPos.startUs == snapRes.startUs
                                            updateSnapGuide(if (snappedMatched) snapRes.guideUs else Long.MIN_VALUE)
                                            if (validPos.startUs != currentBarStartUs || validPos.laneIndex != currentBarLane) {
                                                currentBarStartUs = validPos.startUs
                                                currentBarEndUs = validPos.endUs
                                                currentBarLane = validPos.laneIndex
                                                currentOnLiveOverlayMove(barCandidateItem.id, validPos.laneIndex, validPos.startUs, validPos.endUs)
                                                currentOnWakeFrameDriver()
                                            }
                                        } else {
                                            updateSnapGuide(Long.MIN_VALUE)
                                        }
                                    }

                                    val canvasW = size.width.toFloat()
                                    val inLeftZone = currentFingerX < edgeZonePx
                                    val inRightZone = currentFingerX > canvasW - edgeZonePx

                                    if ((inLeftZone || inRightZone) && autoScrollJob == null) {
                                        autoScrollJob = coroutineScope.launch {
                                            var lastNanos = System.nanoTime()
                                            while (isActive) {
                                                delay(16L)
                                                val nowNanos = System.nanoTime()
                                                val dtSec = ((nowNanos - lastNanos) / 1_000_000_000.0).coerceIn(0.001, 0.050)
                                                lastNanos = nowNanos

                                                val w = size.width.toFloat()
                                                val fX = currentFingerX
                                                val speedFactor = when {
                                                    fX < edgeZonePx -> -((edgeZonePx - fX) / edgeZonePx).coerceIn(0f, 1f)
                                                    fX > w - edgeZonePx -> ((fX - (w - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                                                    else -> 0f
                                                }

                                                if (speedFactor == 0f) break

                                                val deltaPx = speedFactor * maxScrollSpeedPxPerSec * dtSec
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
                                                            val totalDx = currentFingerX - startTouchX
                                                            val dragDeltaUs = (totalDx / pxPerUsAtStart).roundToLong() + accumulatedAutoScrollUs
                                                            val barMaxStartUs = (totalTimelineUs - barDurationUs).coerceAtLeast(0L)
                                                            val snapRes = TimelineSnapMath.snapSpan(
                                                                candidateStartUs = initialBarStartUs + dragDeltaUs,
                                                                durationUs = barDurationUs,
                                                                minStartUs = 0L,
                                                                maxStartUs = barMaxStartUs,
                                                                targets = barSnapTargets,
                                                                thresholdUs = snapThresholdUs
                                                            )
                                                            val desiredStart = snapRes.startUs
                                                            val targetL = ((currentFingerY - rowDTopPx) / lowerRowStepPx).toInt().coerceIn(0, 3)
                                                            val validPos = com.flowcut.app.engine.findValidDropPositionOnRows(
                                                                items = currentOverlayItems,
                                                                itemId = barCandidateItem.id,
                                                                targetLaneIndex = targetL,
                                                                desiredStartUs = desiredStart,
                                                                totalProjectDurationUs = totalTimelineUs
                                                            )
                                                            if (validPos != null) {
                                                                val snappedMatched = snapRes.snapped && validPos.startUs == snapRes.startUs
                                                                updateSnapGuide(if (snappedMatched) snapRes.guideUs else Long.MIN_VALUE)
                                                                if (validPos.startUs != currentBarStartUs || validPos.laneIndex != currentBarLane) {
                                                                    currentBarStartUs = validPos.startUs
                                                                    currentBarEndUs = validPos.endUs
                                                                    currentBarLane = validPos.laneIndex
                                                                    currentOnLiveOverlayMove(barCandidateItem.id, validPos.laneIndex, validPos.startUs, validPos.endUs)
                                                                }
                                                            }
                                                            currentOnWakeFrameDriver()
                                                        }
                                                    }
                                                }
                                            }
                                            autoScrollJob = null
                                        }
                                    } else if (!inLeftZone && !inRightZone) {
                                        autoScrollJob?.cancel()
                                        autoScrollJob = null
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
                                lastPointerUpUptimeMs = event.changes.firstOrNull()?.uptimeMillis ?: lastUptimeMillis
                                break
                            }
                        }
                    } finally {
                        longPressJob?.cancel()
                        autoScrollJob?.cancel()
                        activeTrimPlayheadUs.longValue = Long.MIN_VALUE
                        activeSnapGuideUs.longValue = Long.MIN_VALUE
                        draggedOverlayId.value = null
                        draggedKeyframeItemId.value = null
                        draggedKeyframeOffsetUs.value = null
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
                        if (currentPinStartUs != initialPinStartUs || currentPinEndUs != initialPinEndUs) {
                            currentOnCommitOverlayMove(curPinItem.id, initialPinLane, currentPinStartUs, currentPinEndUs)
                        }
                        currentOnWakeFrameDriver()
                    } else if (isRowBBarDragging && rowBBarCandidateItem != null) {
                        if (currentRowBStartUs != initialRowBStartUs || currentRowBEndUs != initialRowBEndUs) {
                            currentOnCommitOverlayMove(rowBBarCandidateItem.id, initialRowBLane, currentRowBStartUs, currentRowBEndUs)
                        }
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
                    } else if (isOverlayTrimCandidate && isTrimming && curOverlayItem != null) {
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
                    } else if (!currentIsLoaderActive && !wasLongPressed && !isZooming && !isTrimming && !isPinDragging && !isRowBBarDragging && !isBarDragging && !isKeyframeDragging) {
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
                                selection = currentSel
                            )
                            currentOnSelect(hit)
                            currentOnWakeFrameDriver()
                        }
                    }
                }
            }
    ) {
        // Enforce Rule R3: Read frameTick, playhead.timeUs, holder.current inside onDraw ONLY
        @Suppress("UNUSED_VARIABLE")
        val tick = frameTick.longValue
        val snapshot = holder.current

        val activeTrimUs = activeTrimPlayheadUs.longValue
        val tUs = if (activeTrimUs != Long.MIN_VALUE) activeTrimUs else playhead.timeUs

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

        // Calculate activePipLaneCount & hasAudioItems without allocations (Rule R10)
        var activePipLaneCount = 0
        var hasAudioItems = false
        for (i in overlayItems.indices) {
            val item = overlayItems[i]
            if (item.type == LayerType.VIDEO || item.type == LayerType.IMAGE) {
                val lane = item.laneIndex.coerceIn(0, 3)
                if (lane + 1 > activePipLaneCount) {
                    activePipLaneCount = lane + 1
                }
            } else if (item.type == LayerType.AUDIO) {
                hasAudioItems = true
            }
        }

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
        val lowerRowHeightPx = lowerRowHeightPx
        val lowerRowStepPx = lowerRowStepPx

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
        val activeDraggedId = draggedOverlayId.value
        val isElementDragActive = activeDraggedId != null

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
                drawCircle(
                    color = rulerMajorTickColor,
                    radius = dotRadius,
                    center = Offset(majorX, dotY)
                )
            }

            if (subDivisions > 1) {
                val hasMidTick = (subDivisions % 2 == 0)
                val midSubIndex = subDivisions / 2
                for (sub in 1 until subDivisions) {
                    val subUs = majorUs + sub * subStepUs
                    val subX = zoomState.timeUsToX(subUs, offsetPx, halfWidthInt, pxPerUs)
                    if (subX >= 0f && subX <= size.width) {
                        val isMid = hasMidTick && (sub == midSubIndex)
                        val r = if (isMid) dotRadius * 0.85f else subDotRadius * 0.75f
                        val color = if (isMid) rulerMidTickColor else rulerMinorTickColor
                        drawCircle(
                            color = color,
                            radius = r,
                            center = Offset(subX, dotY)
                        )
                    }
                }
            }

            if (majorSec > Long.MAX_VALUE - labelStepSec) break
            majorSec += labelStepSec
        }

        // =========================================================================================
        // ROW A: Top Pins Row for Text, Stickers, Filters, Effects, Mosaic (O(N) zero-alloc clustering)
        // =========================================================================================
        val stackDistPx = TimelineHitTester.PIN_STACK_CLUSTER_DP * density
        var visiblePinCount = 0

        for (idx in overlayItems.indices) {
            val item = overlayItems[idx]
            if (item.type != LayerType.TEXT && item.type != LayerType.STICKER &&
                item.type != LayerType.FILTER && item.type != LayerType.EFFECT &&
                item.type != LayerType.MOSAIC) continue

            val startX = zoomState.timeUsToX(item.startUs, offsetPx, halfWidthInt, pxPerUs)
            val endX = zoomState.timeUsToX(item.endUs, offsetPx, halfWidthInt, pxPerUs)

            val pinColor = when (item.type) {
                LayerType.TEXT -> colorTextWarmOrange
                LayerType.FILTER -> colorFilterCyan
                LayerType.EFFECT -> colorEffectPurple
                LayerType.MOSAIC -> colorMosaicAmber
                LayerType.STICKER -> if (item.mediaPath.isNotEmpty()) colorStickerGreen else colorStickerTeal
                else -> colorStickerTeal
            }

            // Duration underline along bottom of Row A (dimmed when another element is held)
            if (endX > startX && endX >= -50f && startX <= size.width + 50f) {
                val underlineColor = if (isElementDragActive && item.id != activeDraggedId) {
                    pinColor.copy(alpha = pipDragDimAlpha)
                } else {
                    pinColor
                }
                drawLine(
                    color = underlineColor,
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
            var frontItem = overlayItems[pinScratchIndices[cStart]]
            var frontIsSelected = (frontItem.id == selectedOverlayId)
            for (p in (cStart + 1) until cEnd) {
                val cand = overlayItems[pinScratchIndices[p]]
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
            val frontIsDragged = (activeDraggedId != null && frontItem.id == activeDraggedId)
            val isPinDimmed = isElementDragActive && !frontIsDragged
            val elevationY = when {
                frontIsDragged -> -2.5f * density
                frontIsSelected -> -2f * density
                else -> 0f
            }
            val pinTopY = rowATop + (2f * density) + elevationY
            val rawPinColor = when (frontItem.type) {
                LayerType.TEXT -> colorTextWarmOrange
                LayerType.FILTER -> colorFilterCyan
                LayerType.EFFECT -> colorEffectPurple
                LayerType.MOSAIC -> colorMosaicAmber
                LayerType.STICKER -> if (frontItem.mediaPath.isNotEmpty()) colorStickerGreen else colorStickerTeal
                else -> colorStickerTeal
            }
            val pinColor = if (isPinDimmed) rawPinColor.copy(alpha = pipDragDimAlpha) else rawPinColor
            val pinIconColor = if (isPinDimmed) whiteColor.copy(alpha = pipDragDimAlpha) else whiteColor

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
                    val underItem = overlayItems[pinScratchIndices[p]]
                    val rawUnderColor = when (underItem.type) {
                        LayerType.TEXT -> colorTextWarmOrange
                        LayerType.FILTER -> colorFilterCyan
                        LayerType.EFFECT -> colorEffectPurple
                        LayerType.MOSAIC -> colorMosaicAmber
                        LayerType.STICKER -> if (underItem.mediaPath.isNotEmpty()) colorStickerGreen else colorStickerTeal
                        else -> colorStickerTeal
                    }
                    val underColor = if (isElementDragActive) rawUnderColor.copy(alpha = pipDragDimAlpha) else rawUnderColor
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
                    drawPath(path = stackedCapPath, color = stackedCapBorderColor, style = stackedCapStroke)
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

            // Fill pin body (with clean luminous inner sheen when held — zero outer outline)
            drawPath(path = pinPath, color = pinColor)
            if (frontIsDragged) {
                drawPath(path = pinPath, color = dragHighlightSheenColor)
            }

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
                drawPath(path = pinTPath, color = pinIconColor, style = pinIconStroke)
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
                drawPath(path = pinTPath, color = pinIconColor, style = pinIconStroke)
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
                drawPath(path = pinTPath, color = pinIconColor, style = pinIconStroke)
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
                drawPath(path = pinTPath, color = pinIconColor, style = pinMosaicStroke)
            } else {
                if (frontItem.mediaPath.isNotEmpty()) {
                    drawRect(
                        color = pinIconColor,
                        topLeft = Offset(pinAnchorX - (4.5f * density), pinCenterY - (4f * density)),
                        size = Size(9f * density, 8f * density),
                        style = pinStickerBorderStroke
                    )
                } else {
                    val eyeY = pinCenterY - (2.5f * density)
                    drawCircle(color = pinIconColor, radius = 1.1f * density, center = Offset(pinAnchorX - (3.2f * density), eyeY))
                    drawCircle(color = pinIconColor, radius = 1.1f * density, center = Offset(pinAnchorX + (3.2f * density), eyeY))

                    pinSmilePath.reset()
                    pinSmilePath.moveTo(pinAnchorX - (4f * density), pinCenterY + (1.5f * density))
                    pinSmilePath.quadraticTo(pinAnchorX, pinCenterY + (4f * density), pinAnchorX + (4f * density), pinCenterY + (1.5f * density))
                    drawPath(path = pinSmilePath, color = pinIconColor, style = pinSmileStroke)
                }
            }

            // Clean connector tick pointing down toward Row B when selected (no extra outer outline around pin)
            if (frontIsSelected && isRowBOpen && !isPinDimmed) {
                val pinTipY = pinTopY + pinBodyHeightPx + pinTipHeightPx
                connectorTickPath.reset()
                connectorTickPath.moveTo(pinAnchorX, pinTipY)
                connectorTickPath.lineTo(pinAnchorX, rowBTop)
                drawPath(path = connectorTickPath, color = pinIconColor, style = connectorTickStroke)
            }

            cStart = cEnd
        }

        // =========================================================================================
        // ROW B: Dynamic Selected Text / Sticker Bar Above Main Track (Only in S3 or S4)
        // =========================================================================================
        if (isRowBOpen && selectedOverlayId != null) {
            val selItem = overlayItems.firstOrNull { it.id == selectedOverlayId }
            if (selItem != null) {
                val startX = zoomState.timeUsToX(selItem.startUs, offsetPx, halfWidthInt, pxPerUs)
                val endX = zoomState.timeUsToX(selItem.endUs, offsetPx, halfWidthInt, pxPerUs)
                val barW = endX - startX

                if (barW > 0f && (endX + handleWidthPx) >= -50f && (startX - handleWidthPx) <= size.width + 50f) {
                    val isRowBDragged = (activeDraggedId != null && selItem.id == activeDraggedId)
                    val isRowBDimmed = isElementDragActive && !isRowBDragged
                    val alpha = (currentPush.coerceIn(0f, 1f)) * (if (isRowBDimmed) pipDragDimAlpha else 1f)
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
                    if (isRowBDragged) {
                        drawPath(path = rowBBarPath, color = dragHighlightSheenColor)
                    }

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
                    val durStr = durationBadgeCache.get(selItem.durationUs)
                    val badgeW = 40f * density
                    val badgeH = 15f * density
                    val badgeLeft = endX - badgeW - (5f * density)
                    val badgeTop = barTop + (barH - badgeH) / 2f
                    if (barH >= 16f * density && badgeLeft > startX + (12f * density)) {
                        drawRoundRect(
                            color = rowBBadgeColor,
                            topLeft = Offset(badgeLeft, badgeTop),
                            size = Size(badgeW, badgeH),
                            cornerRadius = CornerRadius(3f * density, 3f * density)
                        )
                        drawTextSafe(
                            textMeasurer = textMeasurer,
                            text = durStr,
                            x = badgeLeft + (4f * density),
                            y = badgeTop + (1.5f * density),
                            style = durationBadgeStyle
                        )
                    }

                    // 5. Text snippet centered vertically on left (startX + 7.dp) in clean 11.sp white text
                    val previewSnippet = when (selItem.type) {
                        LayerType.FILTER -> filterPresetName(selItem.filterPresetId)
                        LayerType.EFFECT -> effectPresetName(selItem.effectPresetId)
                        LayerType.TEXT -> if (selItem.text.isNotBlank()) selItem.text else "Your Text"
                        LayerType.MOSAIC -> "Mosaic"
                        LayerType.STICKER -> if (selItem.text.isNotBlank()) selItem.text else "Sticker"
                        else -> ""
                    }
                    if (barH >= 16f * density) {
                        val snippetX = startX + (7f * density)
                        drawTextSafe(
                            textMeasurer = textMeasurer,
                            text = previewSnippet,
                            x = snippetX,
                            y = barTop + (barH - (14f * density)) / 2f,
                            style = rowBTextStyle
                        )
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
                        canvasWidth = size.width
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
                radius = 6f * density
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
                drawPath(path = coverCardPath, color = Color(0x44FFFFFF), style = unselectedStroke)
            } else {
                drawPath(path = coverCardPath, color = colorCoverCardBg)
                drawPath(path = coverCardPath, color = Color(0x33FFFFFF), style = unselectedStroke)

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
                cornerRadius = CornerRadius(3.5f * density, 3.5f * density)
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

            buildClipCornerPath(
                path = muteBtnCardPath,
                left = muteBtnLeft,
                top = muteBtnTop,
                right = muteBtnRight,
                bottom = muteBtnBottom,
                roundLeft = true,
                roundRight = true,
                radius = 6f * density
            )
            drawPath(path = muteBtnCardPath, color = muteBtnCardBg)
            drawPath(
                path = muteBtnCardPath,
                color = if (isMuted) Color(0x66FF453A) else muteBtnBorderColor,
                style = muteBtnBorderStroke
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

            val cellStepUs = com.flowcut.app.ui.media.ThumbnailCapabilityPolicy.computeTimelineCellStepUs(
                pxPerSec = pxPerSec,
                dpPerSec = zoomState.dpPerSecond.toDouble()
            )

            val selectedK = (selection as? TimelineSelection.ClipSelected)?.index ?: -1
            for (k in k0..k1) {
                val clipStartMs = snapshot.main.startMs[k]
                val clipEndMs = snapshot.main.endMs[k]
                val clipStartUs = msToUs(clipStartMs)
                val clipEndUs = msToUs(clipEndMs)
                val leftX = zoomState.timeUsToX(clipStartUs, offsetPx, halfWidthInt, pxPerUs)
                val rightX = zoomState.timeUsToX(clipEndUs, offsetPx, halfWidthInt, pxPerUs)
                val clipWidth = rightX - leftX
                if (clipWidth <= 0f) continue

                val roundLeft = (k == 0) || (snapshot.main.types.getOrNull(k - 1) != null && snapshot.main.types[k - 1] != TransitionType.NONE)
                val roundRight = (k == n - 1) || (snapshot.main.types.getOrNull(k) != null && snapshot.main.types[k] != TransitionType.NONE)

                buildClipCornerPath(
                    path = clipPath,
                    left = leftX,
                    top = mainClipTop,
                    right = rightX,
                    bottom = mainClipBottom,
                    roundLeft = roundLeft,
                    roundRight = roundRight,
                    radius = cornerRadiusPx
                )

                drawPath(path = clipPath, color = clipBgColor)

                clipPath(path = clipPath) {
                    val clipObj = snapshot.project.clips.getOrNull(k)
                    val clipMediaPath = clipObj?.path.orEmpty()

                    // Internal Filmstrip Thumbnails (Task T4.2 & Rule R10)
                    val visibleStartUs = maxOf(clipStartUs, tUs - spanUs)
                    val visibleEndUs = minOf(clipEndUs, tUs + spanUs)
                    val cell0 = maxOf(0L, (visibleStartUs - clipStartUs) / cellStepUs)
                    val cell1 = minOf((clipEndUs - clipStartUs) / cellStepUs + 1L, ((visibleEndUs - clipStartUs) / cellStepUs) + 1L)

                    for (cellIdx in cell0..cell1) {
                        val cellTimeUs = clipStartUs + cellIdx * cellStepUs
                        if (cellTimeUs >= clipEndUs) break

                        val cellX = zoomState.timeUsToX(cellTimeUs, offsetPx, halfWidthInt, pxPerUs)
                        val nextCellTimeUs = minOf(clipEndUs, cellTimeUs + cellStepUs)
                        val nextCellX = zoomState.timeUsToX(nextCellTimeUs, offsetPx, halfWidthInt, pxPerUs)

                        val localTimelineUs = (cellTimeUs - clipStartUs).coerceAtLeast(0L)
                        val sourceUs = clipObj?.map()?.sourceUs(localTimelineUs) ?: localTimelineUs
                        val thumb = if (clipMediaPath.isNotEmpty()) {
                            thumbnailService.peek(clipMediaPath, sourceUs)
                        } else null

                        if (thumb != null) {
                            val dstLeft = cellX.toInt()
                            val dstRight = nextCellX.toInt()
                            val cellW = maxOf(1, dstRight - dstLeft)
                            val cellH = maxOf(1, mainClipHeight.toInt())
                            val imgW = thumb.width
                            val imgH = thumb.height
                            val srcW: Int
                            val srcH: Int
                            val srcX: Int
                            val srcY: Int
                            if (imgW.toLong() * cellH > imgH.toLong() * cellW) {
                                srcH = imgH
                                srcW = ((imgH.toLong() * cellW) / cellH).toInt().coerceIn(1, imgW)
                                srcX = (imgW - srcW) / 2
                                srcY = 0
                            } else {
                                srcW = imgW
                                srcH = ((imgW.toLong() * cellH) / cellW).toInt().coerceIn(1, imgH)
                                srcX = 0
                                srcY = (imgH - srcH) / 2
                            }
                            drawImage(
                                image = thumb,
                                srcOffset = IntOffset(srcX, srcY),
                                srcSize = IntSize(srcW, srcH),
                                dstOffset = IntOffset(dstLeft, mainClipTop.toInt()),
                                dstSize = IntSize(cellW, cellH)
                            )
                        } else if (cellIdx % 2L == 1L) {
                            val stripLeft = maxOf(leftX, cellX)
                            val stripRight = minOf(rightX, nextCellX)
                            if (stripRight > stripLeft) {
                                drawRect(
                                    color = clipAltCellColor,
                                    topLeft = Offset(stripLeft, mainClipTop),
                                    size = Size(stripRight - stripLeft, mainClipHeight)
                                )
                            }
                        }

                        if (cellX > leftX + 2f && cellX < rightX - 2f) {
                            drawLine(
                                color = clipCellDividerColor,
                                start = Offset(cellX, mainClipTop),
                                end = Offset(cellX, mainClipBottom),
                                strokeWidth = 1f * density
                            )
                        }

                        if (cellIdx == 0L) {
                            val textLeft = leftX + 8f * density
                            val textTop = mainClipTop + 4f * density
                            if (textLeft < rightX - 16f * density) {
                                val title = clipTitleCache.get(k)
                                drawTextSafe(
                                    textMeasurer = textMeasurer,
                                    text = title,
                                    x = textLeft,
                                    y = textTop,
                                    style = clipLabelStyle
                                )
                            }
                        } else {
                            val textLeft = cellX + 4f * density
                            val textTop = mainClipTop + 4f * density
                            if (textLeft < rightX - 12f * density) {
                                val secOffset = (cellTimeUs - clipStartUs) / 1_000_000L
                                val marker = secondOffsetCache.get(secOffset)
                                drawTextSafe(
                                    textMeasurer = textMeasurer,
                                    text = marker,
                                    x = textLeft,
                                    y = textTop,
                                    style = clipLabelStyle
                                )
                            }
                        }
                    }

                    // Audio Waveform overlay on Main Clip (Viewport-clamped O(visible) — P3 / Rule R10)
                    if (clipMediaPath.isNotEmpty()) {
                        val clipWave = waveformService.peek(clipMediaPath)
                        if (clipWave != null && clipWave.peaks.isNotEmpty()) {
                            val waveBaseY = mainClipBottom - (2.5f * density)
                            val maxWaveH = 18f * density
                            val waveStepPx = 3f * density
                            val waveOriginX = leftX + (2f * density)
                            val waveEndX = minOf(rightX - (2f * density), size.width + waveStepPx)
                            val minVisX = maxOf(waveOriginX, -waveStepPx)
                            val firstStepIdx = if (minVisX > waveOriginX) {
                                kotlin.math.ceil(((minVisX - waveOriginX) / waveStepPx).toDouble()).toInt()
                            } else 0
                            var waveX = waveOriginX + firstStepIdx * waveStepPx
                            while (waveX <= waveEndX) {
                                val tickTimelineUs = zoomState.xToTimeUs(waveX, offsetPx, halfWidthInt, pxPerUs)
                                val localUs = (tickTimelineUs - clipStartUs).coerceAtLeast(0L)
                                val sourceUs = clipObj?.map()?.sourceUs(localUs) ?: localUs
                                val peakIdx = ((sourceUs * clipWave.samplesPerSec) / 1_000_000L).toInt().coerceIn(0, clipWave.peaks.lastIndex)
                                val peakVal = clipWave.peaks[peakIdx]
                                val barH = maxOf(1.5f * density, peakVal * maxWaveH)
                                drawLine(
                                    color = colorSoundWaveformTick,
                                    start = Offset(waveX, waveBaseY - barH),
                                    end = Offset(waveX, waveBaseY),
                                    strokeWidth = 1.2f * density,
                                    cap = StrokeCap.Round
                                )
                                waveX += waveStepPx
                            }
                        }
                    }
                }

                if (selectedK != k) {
                    drawPath(
                        path = clipPath,
                        color = clipBorderColor,
                        style = unselectedStroke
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

                if (sClipWidth > 0f && sRightX >= -handleWidthPx && sLeftX <= size.width + handleWidthPx) {
                    val halfStroke = whiteSelectionStroke.width / 2f
                    buildClipCornerPath(
                        path = selectionPath,
                        left = sLeftX + halfStroke,
                        top = mainClipTop + halfStroke,
                        right = maxOf(sLeftX + halfStroke, sRightX - halfStroke),
                        bottom = mainClipBottom - halfStroke,
                        roundLeft = true,
                        roundRight = true,
                        radius = maxOf(0f, cornerRadiusPx - halfStroke)
                    )
                    drawPath(path = selectionPath, color = whiteColor, style = whiteSelectionStroke)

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
                }
            }

            // Dedicated Pass: Transition Junction Badges (Row C, 18.dp x 18.dp, 4.dp corner radius)
            // Hidden only at the selected clip's left and right handles (selectedK - 1 and selectedK)
            if (n > 1) {
                val junctionCenterY = rowCTop + (mainTrackHeightPx / 2f)
                val selectedJunctionIdx = (selection as? TimelineSelection.JunctionSelected)?.index
                    ?: (selection as? TimelineSelection.TransitionClicked)?.junctionIndex ?: -1
                for (j in 0 until (n - 1)) {
                    if (selectedK in 0 until n && (j == selectedK - 1 || j == selectedK)) {
                        continue
                    }
                    val centerMs = (snapshot.main.startMs[j + 1] + snapshot.main.endMs[j]) / 2L
                    val jx = zoomState.timeUsToX(msToUs(centerMs), offsetPx, halfWidthInt, pxPerUs)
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

        // Dim Main Track subtly while any non-main-clip element (PIP, Text, Sticker, Audio, etc.) is held/dragged
        if (isElementDragActive) {
            drawRect(
                color = dragMainTrackDimScrimColor,
                topLeft = Offset(0f, rowCTop - (2f * density)),
                size = Size(size.width, mainTrackHeightPx + (4f * density))
            )
        }

        // =========================================================================================
        // ROW D: Fixed 4-Row Area Below Main Track (PIP / Audio / Collapsed)
        // =========================================================================================
        if (isPipExpanded) {
            // Expanded 4 PIP Rows — Single-pass over overlayItems (P7) + Viewport-clamped tiles (P3)
            var selPipItem: OverlayItem? = null
            var selPipSX = 0f
            var selPipEX = 0f
            var selPipLaneTop = rowDTop
            val draggedId = activeDraggedId

            // PASS 1: Draw all visible PIP bars across lanes 0..3 in a single pass
            for (itemIdx in overlayItems.indices) {
                val item = overlayItems[itemIdx]
                if (item.type != LayerType.VIDEO && item.type != LayerType.IMAGE) continue
                val lane = item.laneIndex.coerceIn(0, 3)
                val laneTop = rowDTop + (lane * lowerRowStepPx)
                val laneBottom = laneTop + lowerRowHeightPx

                val sX = zoomState.timeUsToX(item.startUs, offsetPx, halfWidthInt, pxPerUs)
                val eX = zoomState.timeUsToX(item.endUs, offsetPx, halfWidthInt, pxPerUs)
                val itemW = eX - sX
                if (itemW <= 0f || eX < -handleWidthPx || sX > size.width + handleWidthPx) continue

                val isSelectedPip = (focus is TimelineFocusState.S2_PIP_ITEM && focus.itemId == item.id)
                val isDraggedPip = (draggedId != null && item.id == draggedId)
                val isDimmedPip = isElementDragActive && !isDraggedPip
                if (isSelectedPip) {
                    selPipItem = item
                    selPipSX = sX
                    selPipEX = eX
                    selPipLaneTop = laneTop
                }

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

                clipPath(path = pipLaneCardPath) {
                    drawPath(path = pipLaneCardPath, color = colorPipExpandedBg)

                    val thumb = if (item.mediaPath.isNotEmpty()) pipThumbLoader.peek(item.mediaPath) else null
                    val cellWidthPx = pipTileWidthPx.coerceAtLeast(1f)
                    val firstTileIdx = if (sX < -cellWidthPx) {
                        ((-cellWidthPx - sX) / cellWidthPx).toInt().coerceAtLeast(0)
                    } else 0
                    val maxTileX = minOf(eX, size.width + cellWidthPx)
                    if (thumb != null) {
                        var tileX = sX + firstTileIdx * cellWidthPx
                        while (tileX < maxTileX) {
                            drawImage(
                                image = thumb,
                                dstOffset = IntOffset(tileX.toInt(), laneTop.toInt()),
                                dstSize = pipTileDstSize
                            )
                            drawLine(
                                color = stackedCapBorderColor,
                                start = Offset(tileX + cellWidthPx, laneTop),
                                end = Offset(tileX + cellWidthPx, laneBottom),
                                strokeWidth = 1f * density
                            )
                            tileX += cellWidthPx
                        }
                    } else {
                        var tileX = sX + firstTileIdx * cellWidthPx
                        var alt = (firstTileIdx and 1) != 0
                        while (tileX < maxTileX) {
                            if (alt) {
                                drawRect(
                                    color = clipAltCellColor,
                                    topLeft = Offset(tileX, laneTop),
                                    size = Size(minOf(cellWidthPx, eX - tileX), lowerRowHeightPx)
                                )
                            }
                            drawLine(
                                color = clipCellDividerColor,
                                start = Offset(tileX + cellWidthPx, laneTop),
                                end = Offset(tileX + cellWidthPx, laneBottom),
                                strokeWidth = 1f * density
                            )
                            tileX += cellWidthPx
                            alt = !alt
                        }
                    }

                    // Dim non-held PIP layers cleanly; subtly highlight held PIP layer without any extra outline
                    if (isDimmedPip) {
                        drawPath(path = pipLaneCardPath, color = dragDimScrimColor)
                    } else if (isDraggedPip) {
                        drawPath(path = pipLaneCardPath, color = dragHighlightSheenColor)
                    }
                }

                // Draw subtle divider stroke ONLY on unselected, non-dragged PIP items (no stacking borders)
                if (!isSelectedPip && !isDraggedPip) {
                    drawPath(path = pipLaneCardPath, color = muteBtnBorderColor, style = unselectedStroke)
                }
            }

            // PASS 2: Draw the selected PIP item's Main-Clip-style White Trim Handles & badges LAST on top of all bars
            if (selPipItem != null) {
                val sX = selPipSX
                val eX = selPipEX
                val laneTop = selPipLaneTop
                val laneBottom = laneTop + lowerRowHeightPx
                val isSelPipDragged = (draggedId != null && selPipItem.id == draggedId)
                val isSelPipDimmed = isElementDragActive && !isSelPipDragged

                if (!isSelPipDragged && !isSelPipDimmed) {
                    val halfStroke = whiteSelectionStroke.width / 2f
                    buildClipCornerPath(
                        path = pipSelectionPath,
                        left = sX + halfStroke,
                        top = laneTop + halfStroke,
                        right = maxOf(sX + halfStroke, eX - halfStroke),
                        bottom = laneBottom - halfStroke,
                        roundLeft = true,
                        roundRight = true,
                        radius = maxOf(0f, cornerRadiusPx - halfStroke)
                    )
                    drawPath(path = pipSelectionPath, color = whiteColor, style = whiteSelectionStroke)

                    val pipCenterY = (laneTop + laneBottom) / 2f
                    val r = minOf(handleCornerRadiusPx, handleWidthPx / 2f, lowerRowHeightPx / 2f)
                    val pipChevHalfH = minOf(chevronHalfHPx, lowerRowHeightPx * 0.24f)

                    // Left White Handle Tab (<) matching Main Clip Layer
                    val leftHandleLeft = sX - handleWidthPx
                    val leftHandleRight = sX + 1f
                    pipLeftHandlePath.reset()
                    pipLeftHandlePath.moveTo(leftHandleRight, laneTop)
                    pipLeftHandlePath.lineTo(leftHandleLeft + r, laneTop)
                    pipLeftHandlePath.quadraticTo(leftHandleLeft, laneTop, leftHandleLeft, laneTop + r)
                    pipLeftHandlePath.lineTo(leftHandleLeft, laneBottom - r)
                    pipLeftHandlePath.quadraticTo(leftHandleLeft, laneBottom, leftHandleLeft + r, laneBottom)
                    pipLeftHandlePath.lineTo(leftHandleRight, laneBottom)
                    pipLeftHandlePath.close()
                    drawPath(path = pipLeftHandlePath, color = whiteColor)

                    // Right White Handle Tab (>) matching Main Clip Layer
                    val rightHandleLeft = eX - 1f
                    val rightHandleRight = eX + handleWidthPx
                    pipRightHandlePath.reset()
                    pipRightHandlePath.moveTo(rightHandleLeft, laneTop)
                    pipRightHandlePath.lineTo(rightHandleRight - r, laneTop)
                    pipRightHandlePath.quadraticTo(rightHandleRight, laneTop, rightHandleRight, laneTop + r)
                    pipRightHandlePath.lineTo(rightHandleRight, laneBottom - r)
                    pipRightHandlePath.quadraticTo(rightHandleRight, laneBottom, rightHandleRight - r, laneBottom)
                    pipRightHandlePath.lineTo(rightHandleLeft, laneBottom)
                    pipRightHandlePath.close()
                    drawPath(path = pipRightHandlePath, color = whiteColor)

                    val leftCenterX = sX - (handleWidthPx / 2f)
                    leftChevronPath.reset()
                    leftChevronPath.moveTo(leftCenterX + chevronHalfWPx, pipCenterY - pipChevHalfH)
                    leftChevronPath.lineTo(leftCenterX - chevronHalfWPx, pipCenterY)
                    leftChevronPath.lineTo(leftCenterX + chevronHalfWPx, pipCenterY + pipChevHalfH)
                    drawPath(path = leftChevronPath, color = chevronColor, style = chevronStroke)

                    val rightCenterX = eX + (handleWidthPx / 2f)
                    rightChevronPath.reset()
                    rightChevronPath.moveTo(rightCenterX - chevronHalfWPx, pipCenterY - pipChevHalfH)
                    rightChevronPath.lineTo(rightCenterX + chevronHalfWPx, pipCenterY)
                    rightChevronPath.lineTo(rightCenterX - chevronHalfWPx, pipCenterY + pipChevHalfH)
                    drawPath(path = rightChevronPath, color = chevronColor, style = chevronStroke)
                }

                // Volume badge: VIDEO PIP only (hidden for IMAGE PIP), reflecting live volume/mute state (M4, Rule R10)
                val showVolBadge = !isSelPipDimmed && selPipItem.type == LayerType.VIDEO && (eX - sX > 56f * density)
                if (showVolBadge) {
                    val volPct = (selPipItem.volume * 100f).let { kotlin.math.round(it).toInt() }.coerceIn(0, 200)
                    val volLabel = pipVolumeBadgeLabels[volPct]
                    val volW = if (volPct == 0) 26f * density else 54f * density
                    val volH = 15f * density
                    val volLeft = sX + (6f * density)
                    val volTop = laneTop + (lowerRowHeightPx - volH) / 2f
                    drawRoundRect(
                        color = Color(0x99000000),
                        topLeft = Offset(volLeft, volTop),
                        size = Size(volW, volH),
                        cornerRadius = CornerRadius(3f * density, 3f * density)
                    )
                    drawTextSafe(
                        textMeasurer = textMeasurer,
                        text = volLabel,
                        x = volLeft + (3f * density),
                        y = volTop + (1.5f * density),
                        style = pipVolStyle
                    )
                }

                // Duration badge on right
                if (!isSelPipDimmed) {
                    val durBadgeStr = durationBadgeCache.get(selPipItem.durationUs)
                    val badgeW = 42f * density
                    val badgeH = 15f * density
                    val badgeLeft = eX - badgeW - (6f * density)
                    val badgeTop = laneTop + (lowerRowHeightPx - badgeH) / 2f
                    val minBadgeLeft = sX + (if (showVolBadge) 66f else 6f) * density
                    if (badgeLeft > minBadgeLeft) {
                        drawRoundRect(
                            color = Color(0x99000000),
                            topLeft = Offset(badgeLeft, badgeTop),
                            size = Size(badgeW, badgeH),
                            cornerRadius = CornerRadius(3f * density, 3f * density)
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

                // Keyframe Diamonds (◆) centered vertically inside PIP bar
                drawKeyframeDiamonds(
                    item = selPipItem,
                    barCenterY = laneTop + lowerRowHeightPx / 2f,
                    alpha = if (isSelPipDimmed) pipDragDimAlpha else 1f,
                    offsetPx = offsetPx,
                    halfWidthInt = halfWidthInt,
                    pxPerUs = pxPerUs,
                    tUs = tUs,
                    canvasWidth = size.width
                )
            }
        } else if (isAudioExpanded) {
            // Expanded 4 Audio Rows — Single-pass over overlayItems (P7)
            val audioRowsTop = rowDTop
            var selAudioItem: OverlayItem? = null
            var selAudioSX = 0f
            var selAudioEX = 0f
            var selAudioLaneTop = audioRowsTop
            val draggedId = activeDraggedId

            // PASS 1: Draw all visible Audio bars across lanes 0..3 in a single pass
            for (itemIdx in overlayItems.indices) {
                val item = overlayItems[itemIdx]
                if (item.type != LayerType.AUDIO) continue
                val lane = item.laneIndex.coerceIn(0, 3)
                val laneTop = audioRowsTop + (lane * lowerRowStepPx)
                val laneBottom = laneTop + lowerRowHeightPx

                val sX = zoomState.timeUsToX(item.startUs, offsetPx, halfWidthInt, pxPerUs)
                val eX = zoomState.timeUsToX(item.endUs, offsetPx, halfWidthInt, pxPerUs)
                val itemW = eX - sX
                if (itemW <= 0f || eX < -handleWidthPx || sX > size.width + handleWidthPx) continue

                val isSelectedAudio = (focus is TimelineFocusState.S6_AUDIO_ITEM && focus.itemId == item.id)
                val isDraggedAudio = (draggedId != null && item.id == draggedId)
                val isDimmedAudio = isElementDragActive && !isDraggedAudio
                if (isSelectedAudio) {
                    selAudioItem = item
                    selAudioSX = sX
                    selAudioEX = eX
                    selAudioLaneTop = laneTop
                }

                buildClipCornerPath(
                    path = audioCardPath,
                    left = sX,
                    top = laneTop,
                    right = eX,
                    bottom = laneBottom,
                    roundLeft = true,
                    roundRight = true,
                    radius = cornerRadiusPx
                )

                val rawCardBgColor = if (isSelectedAudio || isDraggedAudio) colorAudioCardSelectedBg else colorAudioCardBg
                val cardBgColor = if (isDimmedAudio) rawCardBgColor.copy(alpha = pipDragDimAlpha) else rawCardBgColor
                drawPath(path = audioCardPath, color = cardBgColor)
                if (isDraggedAudio) {
                    drawPath(path = audioCardPath, color = dragHighlightSheenColor)
                }

                // Diagonal fade curve / shading if fadeInUs > 0 or fadeOutUs > 0
                val durUs = (item.endUs - item.startUs).coerceAtLeast(1L)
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

                // Inside bar: clipped strictly to [sX, eX]
                clipRect(left = sX, top = laneTop, right = eX, bottom = laneBottom) {
                    val label = if (item.audioSubType == 1) {
                        "🎤 ${if (item.text.isNotEmpty()) item.text else "1"}"
                    } else {
                        "♪ ${if (item.text.isNotEmpty()) item.text else "Sound"}"
                    }
                    drawTextSafe(
                        textMeasurer = textMeasurer,
                        text = label,
                        x = sX + (8f * density),
                        y = laneTop + (lowerRowHeightPx - (14f * density)) / 2f,
                        style = audioLabelStyle
                    )
                }

                if (isDimmedAudio) {
                    drawPath(path = audioCardPath, color = dragDimScrimColor)
                } else if (!isSelectedAudio && !isDraggedAudio) {
                    // Crisp dark divider stroke ONLY on unselected, non-dragged clip boundaries
                    drawPath(path = audioCardPath, color = junctionBoxBorderColor, style = unselectedStroke)
                }
            }

            // PASS 2: Draw the selected audio item's border, duration badge, and trim handles LAST on top of all bars
            if (selAudioItem != null) {
                val sX = selAudioSX
                val eX = selAudioEX
                val laneTop = selAudioLaneTop
                val laneBottom = laneTop + lowerRowHeightPx
                val isSelAudioDragged = (draggedId != null && selAudioItem.id == draggedId)
                val isSelAudioDimmed = isElementDragActive && !isSelAudioDragged

                if (!isSelAudioDragged && !isSelAudioDimmed) {
                    val halfStroke = audioWhiteSelectionStroke.width / 2f
                    buildClipCornerPath(
                        path = audioCardPath,
                        left = sX + halfStroke,
                        top = laneTop + halfStroke,
                        right = maxOf(sX + halfStroke, eX - halfStroke),
                        bottom = laneBottom - halfStroke,
                        roundLeft = true,
                        roundRight = true,
                        radius = maxOf(0f, cornerRadiusPx - halfStroke)
                    )

                    drawPath(path = audioCardPath, color = whiteColor, style = audioWhiteSelectionStroke)

                    val r = minOf(handleCornerRadiusPx, handleWidthPx / 2f, lowerRowHeightPx / 2f)
                    val leftHandleLeft = sX - handleWidthPx
                    val leftHandleRight = sX + 1f
                    audioLeftHandlePath.reset()
                    audioLeftHandlePath.moveTo(leftHandleRight, laneTop)
                    audioLeftHandlePath.lineTo(leftHandleLeft + r, laneTop)
                    audioLeftHandlePath.quadraticTo(leftHandleLeft, laneTop, leftHandleLeft, laneTop + r)
                    audioLeftHandlePath.lineTo(leftHandleLeft, laneBottom - r)
                    audioLeftHandlePath.quadraticTo(leftHandleLeft, laneBottom, leftHandleLeft + r, laneBottom)
                    audioLeftHandlePath.lineTo(leftHandleRight, laneBottom)
                    audioLeftHandlePath.close()
                    drawPath(path = audioLeftHandlePath, color = colorAudioHandle)

                    val rightHandleLeft = eX - 1f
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
                }

                if (!isSelAudioDimmed) {
                    val durBadgeStr = durationBadgeCache.get(selAudioItem.durationUs)
                    val badgeW = 42f * density
                    val badgeH = 15f * density
                    val badgeLeft = eX - badgeW - (6f * density)
                    val badgeTop = laneTop + (lowerRowHeightPx - badgeH) / 2f
                    if (badgeLeft > sX + (60f * density)) {
                        drawRoundRect(
                            color = Color(0xCC000000),
                            topLeft = Offset(badgeLeft, badgeTop),
                            size = Size(badgeW, badgeH),
                            cornerRadius = CornerRadius(3f * density, 3f * density)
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
            }
        } else {
            // Collapsed states (S0, S3, S4, S7):
            // 1. Yellow/gold PIP indicator bars (ROW_D_PIP_COLLAPSED_LINE_HEIGHT_DP tall, ROW_D_PIP_COLLAPSED_STEP_DP step)
            val pipLineRadiusPx = pipCollapsedLineHeightPx / 2f
            for (lane in 0 until activePipLaneCount) {
                val lineY = rowDTop + (lane * pipCollapsedStepPx)
                for (itemIdx in overlayItems.indices) {
                    val item = overlayItems[itemIdx]
                    if (item.type != LayerType.VIDEO && item.type != LayerType.IMAGE) continue
                    if (item.laneIndex.coerceIn(0, 3) != lane) continue
                    val sX = zoomState.timeUsToX(item.startUs, offsetPx, halfWidthInt, pxPerUs)
                    val eX = zoomState.timeUsToX(item.endUs, offsetPx, halfWidthInt, pxPerUs)
                    if (eX > sX && eX >= -50f && sX <= size.width + 50f) {
                        buildClipCornerPath(
                            path = pipThinLinePath,
                            left = sX,
                            top = lineY,
                            right = eX,
                            bottom = lineY + pipCollapsedLineHeightPx,
                            roundLeft = true,
                            roundRight = true,
                            radius = pipLineRadiusPx
                        )
                        drawPath(
                            path = pipThinLinePath,
                            color = if (isElementDragActive) colorPipAmberGold.copy(alpha = pipDragDimAlpha) else colorPipAmberGold
                        )
                    }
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

            if (soundBarW > 0f && soundBarRight >= -50f && soundBarLeft <= size.width + 50f) {
                buildClipCornerPath(
                    path = soundBarPath,
                    left = soundBarLeft,
                    top = soundBarTop,
                    right = soundBarRight,
                    bottom = soundBarBottom,
                    roundLeft = true,
                    roundRight = true,
                    radius = cornerRadiusPx
                )
                clipPath(path = soundBarPath) {
                    drawPath(path = soundBarPath, color = colorSoundBarBg)
                    drawPath(path = soundBarPath, color = Color(0x26FFFFFF), style = unselectedStroke)

                    // When NO audio items exist: show "♪ Sound collection" placeholder label centered vertically
                    if (!hasAudioItems) {
                        val visibleTextX = maxOf(soundBarLeft + (10f * density), 16f * density)
                        if (visibleTextX < soundBarRight - (40f * density)) {
                            val soundBarH = soundBarBottom - soundBarTop
                            drawTextSafe(
                                textMeasurer = textMeasurer,
                                text = "♪ Sound collection",
                                x = visibleTextX,
                                y = soundBarTop + (soundBarH - (16f * density)) / 2f,
                                style = soundLabelStyle
                            )
                        }
                    } else {
                        // When audio exists: HIDE the text label completely and show ONLY beat waveform bars
                        val soundCenterY = soundBarTop + (soundBarBottom - soundBarTop) / 2f
                        val maxBarH = (soundBarBottom - soundBarTop) * 0.7f
                        val minBarH = 2f * density
                        val tickStepPx = 3.5f * density
                        for (itemIdx in overlayItems.indices) {
                            val aItem = overlayItems[itemIdx]
                            if (aItem.type != LayerType.AUDIO) continue
                            val aSX = zoomState.timeUsToX(aItem.startUs, offsetPx, halfWidthInt, pxPerUs)
                            val aEX = zoomState.timeUsToX(aItem.endUs, offsetPx, halfWidthInt, pxPerUs)
                            val itemBarStart = maxOf(aSX, soundBarLeft)
                            val itemBarEnd = minOf(aEX, soundBarRight)
                            val visStart = maxOf(itemBarStart, -tickStepPx)
                            val visEnd = minOf(itemBarEnd, size.width + tickStepPx)
                            if (visEnd > visStart + 2f * density) {
                                val wave = if (aItem.mediaPath.isNotEmpty()) waveformService.peek(aItem.mediaPath) else null
                                val originX = itemBarStart + (2f * density)
                                val firstTickIdx = if (visStart > originX) {
                                    kotlin.math.ceil(((visStart - originX) / tickStepPx).toDouble()).toInt()
                                } else 0
                                var tickIdx = firstTickIdx
                                var tickX = originX + firstTickIdx * tickStepPx
                                val endLimit = visEnd - (2f * density)
                                while (tickX <= endLimit) {
                                    val tickH: Float
                                    if (wave != null && wave.peaks.isNotEmpty()) {
                                        val tickTimelineUs = zoomState.xToTimeUs(tickX, offsetPx, halfWidthInt, pxPerUs)
                                        val localUs = (tickTimelineUs - aItem.startUs).coerceAtLeast(0L)
                                        val speedVal = if (aItem.speed > 0f) aItem.speed.toDouble() else 1.0
                                        val sourceUs = aItem.sourceInUs + (localUs.toDouble() * speedVal).toLong()
                                        val pIdx = ((sourceUs * wave.samplesPerSec) / 1_000_000L).toInt().coerceIn(0, wave.peaks.lastIndex)
                                        val peakVal = wave.peaks[pIdx]
                                        tickH = maxOf(minBarH, peakVal * maxBarH)
                                    } else {
                                        tickH = when (tickIdx % 5) {
                                            0 -> maxBarH * 0.62f
                                            1 -> maxBarH * 0.36f
                                            2 -> maxBarH * 0.85f
                                            3 -> maxBarH * 0.44f
                                            else -> maxBarH * 0.70f
                                        }
                                    }
                                    drawLine(
                                        color = colorSoundWaveformTick,
                                        start = Offset(tickX, soundCenterY - tickH / 2f),
                                        end = Offset(tickX, soundCenterY + tickH / 2f),
                                        strokeWidth = 1.5f * density,
                                        cap = StrokeCap.Round
                                    )
                                    tickX += tickStepPx
                                    tickIdx++
                                }
                            }
                        }
                    }
                    if (isElementDragActive) {
                        drawPath(path = soundBarPath, color = dragDimScrimColor)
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
            reusablePainterCtx.drawScope = this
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

        // Subtle Magnetic Snap Alignment Hairline (shown only while actively snapped during drag/trim)
        val snapUs = activeSnapGuideUs.longValue
        if (snapUs != Long.MIN_VALUE) {
            val snapX = zoomState.timeUsToX(snapUs, offsetPx, halfWidthInt, pxPerUs)
            if (snapX in 0f..size.width) {
                drawLine(
                    color = snapGuideColor,
                    start = Offset(snapX, rulerHeightPx),
                    end = Offset(snapX, size.height - 4f * density),
                    strokeWidth = snapGuideStrokeWidth,
                    cap = StrokeCap.Round
                )
            }
        }

        // Center Fixed Playhead Line (Rule R2: Always at size.width / 2)
        drawLine(
            color = playheadColor,
            start = Offset(halfWidthPx, rulerHeightPx),
            end = Offset(halfWidthPx, size.height - 4f * density),
            strokeWidth = playheadStrokeWidth,
            cap = StrokeCap.Round
        )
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
