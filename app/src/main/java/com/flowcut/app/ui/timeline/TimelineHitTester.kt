package com.flowcut.app.ui.timeline

import androidx.compose.runtime.Immutable
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import kotlin.math.abs

/**
 * Unified Focus & Selection State Machine (VideoGuru / CapCut Reference Architecture).
 * Single source of truth driving vertical layout, toolbar, and preview gizmo.
 */
@Immutable
sealed interface TimelineFocusState {
    data object S0_NONE : TimelineFocusState
    data object S1_PIP_GROUP : TimelineFocusState
    data class S2_PIP_ITEM(val itemId: String) : TimelineFocusState
    data class S3_STICKER_ITEM(val itemId: String) : TimelineFocusState
    data class S4_TEXT_ITEM(val itemId: String) : TimelineFocusState
    data object S5_AUDIO_GROUP : TimelineFocusState
    data class S6_AUDIO_ITEM(val itemId: String) : TimelineFocusState
    data class S7_FILTER_EFFECT_ITEM(val itemId: String) : TimelineFocusState

    val currentSelectedItemId: String?
        get() = when (this) {
            is S2_PIP_ITEM -> itemId
            is S3_STICKER_ITEM -> itemId
            is S4_TEXT_ITEM -> itemId
            is S6_AUDIO_ITEM -> itemId
            is S7_FILTER_EFFECT_ITEM -> itemId
            else -> null
        }
}

/**
 * Result of a timeline hit-test (Section 8).
 */
@Immutable
sealed interface TimelineSelection {
    data object None : TimelineSelection
    data class ClipSelected(val index: Int) : TimelineSelection
    data class JunctionSelected(val index: Int) : TimelineSelection
    data class TransitionClicked(val junctionIndex: Int) : TimelineSelection
    data class LaneItemSelected(val laneIndex: Int, val itemIndex: Int) : TimelineSelection
    data class TrimHandleLeft(val index: Int) : TimelineSelection
    data class TrimHandleRight(val index: Int) : TimelineSelection
    data object TrackMuteClicked : TimelineSelection
    data object CoverClicked : TimelineSelection
    data object AddClipClicked : TimelineSelection
    data object PipGroupClicked : TimelineSelection
    data class OverlaySelected(val itemId: String) : TimelineSelection
    data class OverlappingPinsClicked(val itemIds: List<String>) : TimelineSelection
    data object AudioGroupClicked : TimelineSelection
}

/**
 * Pure O(log n) hit-tester for TimelineCanvas (Section 8 & VideoGuru Timeline System).
 */
object TimelineHitTester {

    const val TIMELINE_TOTAL_HEIGHT_DP = 260f
    const val JUNCTION_BOX_SIZE_DP = 20f
    const val JUNCTION_TOUCH_TARGET_DP = 22f
    const val JUNCTION_HANDLE_CLEARANCE_DP = 4f
    const val JUNCTION_MIN_GAP_DP = 4f
    const val RULER_HEIGHT_DP = 20f
    const val RULER_TOP_HEIGHT_DP = 18f

    // Row A: Pins Band + duration underlines: 20.dp .. 60.dp (Pins occupy 20..56dp, duration lines at 57.5..60dp)
    const val ROW_A_TOP_DP = 20f
    const val ROW_A_BOTTOM_DP = 60f
    const val ROW_A_PINS_HEIGHT_DP = 40f
    const val ROW_A_BOTTOM_CLOSED_DP = 60f
    const val ROW_A_BOTTOM_OPEN_DP = 60f
    const val ROW_A_PIN_BOTTOM_DP = 56f
    const val ROW_A_UNDERLINE_TOP_DP = 57.5f
    const val ROW_A_UNDERLINE_BOTTOM_DP = 60f

    // Row B: Selected Active Pin Bar with < > handles: 66.dp .. 96.dp (30.dp tall)
    const val ROW_B_TOP_DP = 66f
    const val ROW_B_BAR_HEIGHT_DP = 30f
    const val ROW_B_BOTTOM_DP = 96f

    // Row C: Main Video Track (52.dp tall)
    // Symmetrical 6.dp vertical rhythm above and below Row C:
    // State A (No Upper Pin Selected): Row A (20..60) -> 6.dp gap -> Row C (66..118) -> 6.dp gap -> Row D (124..260)
    // State B (Upper Pin Selected):    Row A (20..60) -> 6.dp gap -> Row B (66..96) -> 6.dp gap -> Row C (102..154) -> 6.dp gap -> Row D (160..)
    const val MAIN_TRACK_HEIGHT_DP = 52f
    const val ROW_INTER_TRACK_GAP_DP = 6f
    const val ROW_C_TOP_STATE_A_DP = ROW_A_BOTTOM_DP + ROW_INTER_TRACK_GAP_DP // 66f
    const val ROW_C_BOTTOM_STATE_A_DP = ROW_C_TOP_STATE_A_DP + MAIN_TRACK_HEIGHT_DP // 118f
    const val ROW_C_TOP_STATE_B_DP = ROW_B_BOTTOM_DP + ROW_INTER_TRACK_GAP_DP // 102f
    const val ROW_C_BOTTOM_STATE_B_DP = ROW_C_TOP_STATE_B_DP + MAIN_TRACK_HEIGHT_DP // 154f
    const val ROW_C_PUSH_DELTA_DP = ROW_C_TOP_STATE_B_DP - ROW_C_TOP_STATE_A_DP // 36f

    // Backwards-compatible constants
    const val ROW_C_TOP_DP = ROW_C_TOP_STATE_A_DP
    const val ROW_C_BOTTOM_DP = ROW_C_BOTTOM_STATE_A_DP
    const val ROW_GAP_DP = 2f
    const val ROW_C_GAP_DP = ROW_GAP_DP

    fun isUpperPinLayerSelected(focusMode: TimelineFocusState): Boolean =
        focusMode is TimelineFocusState.S3_STICKER_ITEM ||
        focusMode is TimelineFocusState.S4_TEXT_ITEM ||
        focusMode is TimelineFocusState.S7_FILTER_EFFECT_ITEM

    fun rowCTopDp(isUpperPinLayerSelected: Boolean): Float =
        if (isUpperPinLayerSelected) ROW_C_TOP_STATE_B_DP else ROW_C_TOP_STATE_A_DP

    fun rowCBottomDp(isUpperPinLayerSelected: Boolean): Float =
        if (isUpperPinLayerSelected) ROW_C_BOTTOM_STATE_B_DP else ROW_C_BOTTOM_STATE_A_DP

    /**
     * Returns true when a transition junction button centered at [junctionX] would overlap or crowd
     * the selected clip's body or its external left/right trim handles (`[selectedLeftX - handleWidthPx,
     * selectedRightX + handleWidthPx]`) plus [clearancePx] visual breathing space.
     * Zero allocations (Rule R10).
     */
    fun collidesWithSelectedClipHandles(
        junctionX: Float,
        selectedLeftX: Float,
        selectedRightX: Float,
        handleWidthPx: Float,
        junctionHalfBoxPx: Float,
        clearancePx: Float
    ): Boolean {
        val minBlockedX = selectedLeftX - handleWidthPx - junctionHalfBoxPx - clearancePx
        val maxBlockedX = selectedRightX + handleWidthPx + junctionHalfBoxPx + clearancePx
        return junctionX > minBlockedX && junctionX < maxBlockedX
    }

    /**
     * Deterministic visibility check for transition junction [targetJunction] matching `TimelineCanvas`
     * rendering 1:1: hides junctions directly adjacent to or colliding with the selected clip's trim
     * handles, as well as junctions that would collide horizontally with a neighboring visible button.
     */
    fun isJunctionButtonVisible(
        targetJunction: Int,
        snapshot: TimelineSnapshot,
        activeClipIndex: Int,
        selectedJunctionIndex: Int,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState
    ): Boolean {
        val n = snapshot.main.n
        if (n <= 1 || targetJunction !in 0 until (n - 1)) return false
        val hasSelectedClip = activeClipIndex in 0 until n
        if (hasSelectedClip && (targetJunction == activeClipIndex - 1 || targetJunction == activeClipIndex)) {
            return false
        }

        val handleWidthPx = TRIM_HANDLE_WIDTH_DP * density
        val junctionBoxPx = JUNCTION_BOX_SIZE_DP * density
        val junctionHalfBoxPx = junctionBoxPx / 2f
        val handleClearancePx = JUNCTION_HANDLE_CLEARANCE_DP * density
        val minSpacingPx = junctionBoxPx + (JUNCTION_MIN_GAP_DP * density)

        val selLeftX = if (hasSelectedClip) {
            zoomState.timeUsToX(msToUs(snapshot.main.startMs[activeClipIndex]), playheadUs, halfWidthPx, density)
        } else 0f
        val selRightX = if (hasSelectedClip) {
            zoomState.timeUsToX(msToUs(snapshot.main.endMs[activeClipIndex]), playheadUs, halfWidthPx, density)
        } else 0f

        var selectedJunctionVisible = false
        var selectedJunctionX = Float.NaN
        if (selectedJunctionIndex in 0 until (n - 1)) {
            val isSelBlockedByClip = hasSelectedClip &&
                (selectedJunctionIndex == activeClipIndex - 1 || selectedJunctionIndex == activeClipIndex)
            if (!isSelBlockedByClip) {
                val selCenterMs = (snapshot.main.startMs[selectedJunctionIndex + 1] + snapshot.main.endMs[selectedJunctionIndex]) / 2L
                val selJx = zoomState.timeUsToX(msToUs(selCenterMs), playheadUs, halfWidthPx, density)
                if (!hasSelectedClip || !collidesWithSelectedClipHandles(selJx, selLeftX, selRightX, handleWidthPx, junctionHalfBoxPx, handleClearancePx)) {
                    selectedJunctionVisible = true
                    selectedJunctionX = selJx
                }
            }
        }

        var lastVisibleJx = Float.NEGATIVE_INFINITY
        for (j in 0..targetJunction) {
            if (hasSelectedClip && (j == activeClipIndex - 1 || j == activeClipIndex)) {
                if (j == targetJunction) return false
                continue
            }
            val centerMs = (snapshot.main.startMs[j + 1] + snapshot.main.endMs[j]) / 2L
            val jx = zoomState.timeUsToX(msToUs(centerMs), playheadUs, halfWidthPx, density)
            if (hasSelectedClip && collidesWithSelectedClipHandles(jx, selLeftX, selRightX, handleWidthPx, junctionHalfBoxPx, handleClearancePx)) {
                if (j == targetJunction) return false
                continue
            }
            if (j != selectedJunctionIndex && selectedJunctionVisible && abs(jx - selectedJunctionX) < minSpacingPx) {
                if (j == targetJunction) return false
                continue
            }
            if (jx - lastVisibleJx < minSpacingPx) {
                if (j == targetJunction) return false
                continue
            }
            lastVisibleJx = jx
            if (j == targetJunction) return true
        }
        return false
    }

    // Lower Zone / Row D (PIP & Audio Zone — 4 rows filling 124..255.dp inside 260.dp timeline)
    // State A: 124.dp .. 260.dp (4 rows of 29.dp + 5.dp gaps -> last row bottom at 255.dp, 5.dp bottom margin)
    // State B: 160.dp .. 203.dp (4 collapsed PIP bars: 7.dp tall, 12.dp step)
    const val ROW_D_TOP_STATE_A_DP = ROW_C_BOTTOM_STATE_A_DP + ROW_INTER_TRACK_GAP_DP // 124f
    const val ROW_D_TOP_STATE_B_DP = ROW_C_BOTTOM_STATE_B_DP + ROW_INTER_TRACK_GAP_DP // 160f
    const val ROW_D_TOP_DP = ROW_D_TOP_STATE_A_DP
    const val ROW_D_TOP_MARGIN_DP = 4f

    fun rowDTopDp(isUpperPinLayerSelected: Boolean): Float =
        if (isUpperPinLayerSelected) ROW_D_TOP_STATE_B_DP else ROW_D_TOP_STATE_A_DP

    const val LOWER_ROW_HEIGHT_DP = 29f
    const val LOWER_ROW_GAP_DP = 5f
    const val LOWER_ROW_STEP_DP = 34f // 29f + 5f
    const val LOWER_4_ROWS_TOTAL_HEIGHT_DP = 136f // 4 * 34f (131.dp rows + 5.dp bottom margin)
    const val LOWER_ZONE_BOTTOM_DP = ROW_D_TOP_STATE_A_DP + LOWER_4_ROWS_TOTAL_HEIGHT_DP // 260f
    const val ROW_D_PIP_EXPANDED_LANE_HEIGHT_DP = LOWER_ROW_HEIGHT_DP
    const val ROW_D_PIP_EXPANDED_LANE_STEP_DP = LOWER_ROW_STEP_DP
    const val ROW_D_PIP_EXPANDED_TOTAL_HEIGHT_DP = LOWER_4_ROWS_TOTAL_HEIGHT_DP
    const val ROW_D_PIP_COLLAPSED_LINE_HEIGHT_DP = 7f
    const val ROW_D_PIP_COLLAPSED_STEP_DP = 12f

    // Row E: Sound collection bar
    // State B: 211.dp .. 251.dp (40.dp tall, preserving 51.dp clearance below Row D: 43.dp for 4 collapsed PIP bars + 8.dp gap)
    const val ROW_E_SOUND_BAR_HEIGHT_DP = 40f
    const val ROW_E_TOP_STATE_B_DP = ROW_D_TOP_STATE_B_DP + 51f // 211f
    const val ROW_E_BOTTOM_STATE_B_DP = ROW_E_TOP_STATE_B_DP + ROW_E_SOUND_BAR_HEIGHT_DP // 251f
    // Row C unified heights: Main Video Clip, Mute Clip button, and Cover card all match MAIN_TRACK_HEIGHT_DP (52.dp)
    const val MAIN_CLIP_VERTICAL_INSET_DP = 0f
    const val MAIN_CLIP_HEIGHT_DP = MAIN_TRACK_HEIGHT_DP - (MAIN_CLIP_VERTICAL_INSET_DP * 2f)
    const val COVER_BOX_WIDTH_DP = MAIN_TRACK_HEIGHT_DP
    const val COVER_BOX_HEIGHT_DP = MAIN_TRACK_HEIGHT_DP
    const val MUTE_BTN_SIZE_DP = MAIN_TRACK_HEIGHT_DP
    const val MUTE_TO_COVER_GAP_DP = 10f
    const val COVER_GAP_TO_CLIP0_DP = 22f
    const val ADD_BTN_WIDTH_DP = 30f
    const val ADD_BTN_HEIGHT_DP = 30f
    const val PIN_WIDTH_DP = 24f
    const val PIN_HEIGHT_CLOSED_DP = 34f
    const val PIN_HEIGHT_OPEN_DP = 34f
    const val PIN_HEIGHT_DP = 34f
    const val PIN_STICKY_HALF_W_DP = 16f
    const val PIN_STACK_CLUSTER_DP = 8f
    const val TRIM_HANDLE_WIDTH_DP = 15f
    const val TRIM_HANDLE_HEIGHT_DP = 42f
    const val TRIM_HANDLE_TOUCH_TARGET_DP = 28f
    const val PIP_HANDLE_WIDTH_DP = 10f
    const val PIP_HANDLE_OUTER_SLOP_DP = 18f
    const val PIP_HANDLE_INNER_SLOP_DP = 12f
    const val PIP_HANDLE_VERT_TOP_SLOP_LANE0_DP = 5.5f
    const val PIP_HANDLE_VERT_TOP_SLOP_DP = 8f
    const val PIP_HANDLE_VERT_BOTTOM_SLOP_DP = 8f
    const val LANE_HEIGHT_DP = 40f
    const val LANES_PADDING_TOP_DP = 8f

    enum class TrimHandleType {
        NONE,
        LEFT,
        RIGHT
    }

    enum class OverlayTrimEdge {
        NONE,
        LEFT,
        RIGHT
    }

    /**
     * Hit-tests Left or Right trim handle of a currently selected clip in Row C.
     */
    fun hitTestTrimHandle(
        tapX: Float,
        tapY: Float,
        selectedClipIndex: Int,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        snapshot: TimelineSnapshot,
        zoomState: TimelineZoomState,
        rowCTopDp: Float = ROW_C_TOP_DP,
        mainTrackHeightDp: Float = MAIN_TRACK_HEIGHT_DP,
        handleWidthDp: Float = TRIM_HANDLE_WIDTH_DP
    ): TrimHandleType {
        val n = snapshot.main.n
        if (selectedClipIndex !in 0 until n) return TrimHandleType.NONE

        val rowCTopPx = rowCTopDp * density
        val mainTrackHeightPx = mainTrackHeightDp * density
        val rowCBottomPx = rowCTopPx + mainTrackHeightPx

        val vertMarginPx = 4f * density
        if (tapY < rowCTopPx - vertMarginPx || tapY > rowCBottomPx + vertMarginPx) {
            return TrimHandleType.NONE
        }

        val clipStartUs = msToUs(snapshot.main.startMs[selectedClipIndex])
        val clipEndUs = msToUs(snapshot.main.endMs[selectedClipIndex])
        val leftX = zoomState.timeUsToX(clipStartUs, playheadUs, halfWidthPx, density)
        val rightX = zoomState.timeUsToX(clipEndUs, playheadUs, halfWidthPx, density)

        val handleWidthPx = handleWidthDp * density

        val leftHitMin = leftX - handleWidthPx - (16f * density)
        val leftHitMax = leftX + (12f * density)
        val rightHitMin = rightX - (12f * density)
        val rightHitMax = rightX + handleWidthPx + (16f * density)

        val hitLeft = tapX in leftHitMin..leftHitMax
        val hitRight = tapX in rightHitMin..rightHitMax

        return when {
            hitLeft && hitRight -> {
                val leftHandleCenterX = leftX - (handleWidthPx / 2f)
                val rightHandleCenterX = rightX + (handleWidthPx / 2f)
                if (abs(tapX - leftHandleCenterX) <= abs(tapX - rightHandleCenterX)) {
                    TrimHandleType.LEFT
                } else {
                    TrimHandleType.RIGHT
                }
            }
            hitLeft -> TrimHandleType.LEFT
            hitRight -> TrimHandleType.RIGHT
            else -> TrimHandleType.NONE
        }
    }

    /**
     * Hit-tests Left or Right chevron trim handle of a currently selected OverlayItem
     * in Row B (for Text/Sticker) or Row D (for PIP Video/Image).
     */
    fun hitTestOverlayTrimHandle(
        tapX: Float,
        tapY: Float,
        selectedOverlayId: String?,
        overlayItems: List<OverlayItem>,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState,
        focusMode: TimelineFocusState = TimelineFocusState.S0_NONE,
        handleWidthDp: Float = TRIM_HANDLE_WIDTH_DP
    ): OverlayTrimEdge {
        if (selectedOverlayId == null) return OverlayTrimEdge.NONE
        val item = overlayItems.firstOrNull { it.id == selectedOverlayId } ?: return OverlayTrimEdge.NONE

        val isUpperPin = item.type == LayerType.TEXT || item.type == LayerType.STICKER ||
                item.type == LayerType.FILTER || item.type == LayerType.EFFECT ||
                item.type == LayerType.MOSAIC
        val itemTopPx: Float
        val itemBottomPx: Float

        val isUpperPinSel = isUpperPinLayerSelected(focusMode)
        val rowBTopDp = ROW_B_TOP_DP
        val rowBBottomDp = ROW_B_BOTTOM_DP
        val rowDTopDp = rowDTopDp(isUpperPinSel)

        var pipLaneIndex = 0
        if (isUpperPin) {
            if (!isUpperPinSel) return OverlayTrimEdge.NONE
            // Row B bounds: 60..84.dp when open
            itemTopPx = rowBTopDp * density
            itemBottomPx = rowBBottomDp * density
        } else {
            val isPipTrack = item.type == LayerType.IMAGE || item.type == LayerType.VIDEO
            val isAudioTrack = item.type == LayerType.AUDIO
            val isPipExpanded = focusMode is TimelineFocusState.S1_PIP_GROUP || focusMode is TimelineFocusState.S2_PIP_ITEM
            val isAudioExpanded = focusMode is TimelineFocusState.S5_AUDIO_GROUP || focusMode is TimelineFocusState.S6_AUDIO_ITEM
            if (isPipTrack && !isPipExpanded) return OverlayTrimEdge.NONE
            if (isAudioTrack && !isAudioExpanded) return OverlayTrimEdge.NONE
            // Lower 4-Row Area (Row D PIP or Audio): 106..218.dp
            pipLaneIndex = item.laneIndex.coerceIn(0, 3)
            val laneTopDp = rowDTopDp + (pipLaneIndex * LOWER_ROW_STEP_DP)
            itemTopPx = laneTopDp * density
            itemBottomPx = itemTopPx + (LOWER_ROW_HEIGHT_DP * density)
        }

        val isPip = item.type == LayerType.IMAGE || item.type == LayerType.VIDEO
        val vertTopMarginPx = if (isPip) {
            (if (pipLaneIndex == 0) PIP_HANDLE_VERT_TOP_SLOP_LANE0_DP else PIP_HANDLE_VERT_TOP_SLOP_DP) * density
        } else {
            4f * density
        }
        val vertBottomMarginPx = if (isPip) {
            PIP_HANDLE_VERT_BOTTOM_SLOP_DP * density
        } else {
            4f * density
        }
        if (tapY < itemTopPx - vertTopMarginPx || tapY > itemBottomPx + vertBottomMarginPx) {
            return OverlayTrimEdge.NONE
        }

        val leftX = zoomState.timeUsToX(item.startUs, playheadUs, halfWidthPx, density)
        val rightX = zoomState.timeUsToX(item.endUs, playheadUs, halfWidthPx, density)
        val effectiveHandleWidthPx = (if (isPip) PIP_HANDLE_WIDTH_DP else handleWidthDp) * density

        val outerSlopPx = if (isPip) PIP_HANDLE_OUTER_SLOP_DP * density else 10f * density
        val innerSlopPx = if (isPip) {
            minOf(PIP_HANDLE_INNER_SLOP_DP * density, (rightX - leftX) * 0.35f).coerceAtLeast(0f)
        } else {
            minOf(4f * density, (rightX - leftX) / 3f).coerceAtLeast(0f)
        }
        val leftHitMin = leftX - effectiveHandleWidthPx - outerSlopPx
        val leftHitMax = leftX + innerSlopPx
        val rightHitMin = rightX - innerSlopPx
        val rightHitMax = rightX + effectiveHandleWidthPx + outerSlopPx

        val hitLeft = tapX in leftHitMin..leftHitMax
        val hitRight = tapX in rightHitMin..rightHitMax

        return when {
            hitLeft && hitRight -> {
                val leftHandleCenterX = leftX - (effectiveHandleWidthPx / 2f)
                val rightHandleCenterX = rightX + (effectiveHandleWidthPx / 2f)
                if (abs(tapX - leftHandleCenterX) <= abs(tapX - rightHandleCenterX)) {
                    OverlayTrimEdge.LEFT
                } else {
                    OverlayTrimEdge.RIGHT
                }
            }
            hitLeft -> OverlayTrimEdge.LEFT
            hitRight -> OverlayTrimEdge.RIGHT
            else -> OverlayTrimEdge.NONE
        }
    }

    data class KeyframeHit(
        val itemId: String,
        val keyframeIndex: Int,
        val offsetUs: Long
    )

    /**
     * Hit-tests keyframe diamonds on the currently selected visual overlay item
     * in Row B (TEXT / STICKER / MOSAIC) or expanded Row D PIP (IMAGE / VIDEO).
     * Picks the single closest diamond within [hitRadiusDp] horizontally when [tapY] is within the bar.
     */
    fun hitTestOverlayKeyframe(
        tapX: Float,
        tapY: Float,
        selectedOverlayId: String?,
        overlayItems: List<OverlayItem>,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState,
        focusMode: TimelineFocusState = TimelineFocusState.S0_NONE,
        hitRadiusDp: Float = 14f
    ): KeyframeHit? {
        if (selectedOverlayId == null) return null
        val item = overlayItems.firstOrNull { it.id == selectedOverlayId } ?: return null
        if (item.keyframes.isEmpty()) return null

        val isUpperVisual = item.type == LayerType.TEXT ||
            item.type == LayerType.STICKER ||
            item.type == LayerType.MOSAIC
        val isPip = item.type == LayerType.IMAGE || item.type == LayerType.VIDEO
        if (!isUpperVisual && !isPip) return null

        val isUpperPinSel = isUpperPinLayerSelected(focusMode)
        val rowDTopDp = rowDTopDp(isUpperPinSel)

        val itemTopPx: Float
        val itemBottomPx: Float
        if (isUpperVisual) {
            if (!isUpperPinSel) return null
            itemTopPx = ROW_B_TOP_DP * density
            itemBottomPx = ROW_B_BOTTOM_DP * density
        } else {
            val isPipExpanded = focusMode is TimelineFocusState.S1_PIP_GROUP || focusMode is TimelineFocusState.S2_PIP_ITEM
            if (!isPipExpanded) return null
            val lane = item.laneIndex.coerceIn(0, 3)
            itemTopPx = (rowDTopDp + (lane * LOWER_ROW_STEP_DP)) * density
            itemBottomPx = itemTopPx + (LOWER_ROW_HEIGHT_DP * density)
        }

        val vertMarginPx = 6f * density
        if (tapY < itemTopPx - vertMarginPx || tapY > itemBottomPx + vertMarginPx) {
            return null
        }

        val maxRadiusPx = hitRadiusDp * density
        var bestIdx = -1
        var bestDist = Float.MAX_VALUE
        for (i in item.keyframes.indices) {
            val kfTimeUs = item.startUs + item.keyframes[i].offsetUs
            val kfX = zoomState.timeUsToX(kfTimeUs, playheadUs, halfWidthPx, density)
            val dist = abs(tapX - kfX)
            if (dist <= maxRadiusPx && dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        if (bestIdx < 0) return null
        return KeyframeHit(
            itemId = item.id,
            keyframeIndex = bestIdx,
            offsetUs = item.keyframes[bestIdx].offsetUs
        )
    }

    /**
     * Resolves edge touch ambiguity when both a keyframe diamond and an overlay trim handle match:
     * touching closer to the diamond center than to the outer trim handle center prefers keyframe.
     */
    fun isKeyframePreferredOverTrim(
        tapX: Float,
        keyframeHit: KeyframeHit,
        overlayTrimEdge: OverlayTrimEdge,
        item: OverlayItem,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState,
        handleWidthDp: Float = TRIM_HANDLE_WIDTH_DP
    ): Boolean {
        if (overlayTrimEdge == OverlayTrimEdge.NONE) return true
        val leftX = zoomState.timeUsToX(item.startUs, playheadUs, halfWidthPx, density)
        val rightX = zoomState.timeUsToX(item.endUs, playheadUs, halfWidthPx, density)
        val kfX = zoomState.timeUsToX(item.startUs + keyframeHit.offsetUs, playheadUs, halfWidthPx, density)
        val isPip = item.type == LayerType.IMAGE || item.type == LayerType.VIDEO
        val effectiveHandleWidthPx = (if (isPip) PIP_HANDLE_WIDTH_DP else handleWidthDp) * density
        val handleCenterX = when (overlayTrimEdge) {
            OverlayTrimEdge.LEFT -> leftX - (effectiveHandleWidthPx / 2f)
            OverlayTrimEdge.RIGHT -> rightX + (effectiveHandleWidthPx / 2f)
            OverlayTrimEdge.NONE -> return true
        }
        return abs(tapX - kfX) <= abs(tapX - handleCenterX)
    }

    fun hitTestTrackMuteButton(
        tapX: Float,
        tapY: Float,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState,
        rowCTopPx: Float,
        mainTrackHeightPx: Float
    ): Boolean {
        val clip0LeftX = zoomState.timeUsToX(0L, playheadUs, halfWidthPx, density)
        val coverRight = clip0LeftX - (COVER_GAP_TO_CLIP0_DP * density)
        val coverLeft = coverRight - (COVER_BOX_WIDTH_DP * density)
        val muteBtnRight = coverLeft - (MUTE_TO_COVER_GAP_DP * density)
        val muteBtnLeft = muteBtnRight - (MUTE_BTN_SIZE_DP * density)
        val muteBtnTop = rowCTopPx + (mainTrackHeightPx - (MUTE_BTN_SIZE_DP * density)) / 2f
        val muteBtnBottom = muteBtnTop + (MUTE_BTN_SIZE_DP * density)
        val margin = 5f * density

        return tapX in (muteBtnLeft - margin)..(muteBtnRight + margin) &&
                tapY in (muteBtnTop - margin)..(muteBtnBottom + margin)
    }

    fun hitTestCoverButton(
        tapX: Float,
        tapY: Float,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState,
        rowCTopPx: Float,
        mainTrackHeightPx: Float
    ): Boolean {
        val clip0LeftX = zoomState.timeUsToX(0L, playheadUs, halfWidthPx, density)
        val coverRight = clip0LeftX - (COVER_GAP_TO_CLIP0_DP * density)
        val coverLeft = coverRight - (COVER_BOX_WIDTH_DP * density)
        val coverTop = rowCTopPx + (mainTrackHeightPx - (COVER_BOX_HEIGHT_DP * density)) / 2f
        val coverBottom = coverTop + (COVER_BOX_HEIGHT_DP * density)
        val margin = 5f * density

        return tapX in (coverLeft - margin)..(coverRight + margin) &&
                tapY in (coverTop - margin)..(coverBottom + margin)
    }

    fun hitTestAddClipButton(
        tapX: Float,
        tapY: Float,
        canvasWidthPx: Float,
        density: Float,
        rowCTopPx: Float,
        mainTrackHeightPx: Float
    ): Boolean {
        val addBtnRight = canvasWidthPx - (12f * density)
        val addBtnLeft = addBtnRight - (ADD_BTN_WIDTH_DP * density)
        val addBtnTop = rowCTopPx + (mainTrackHeightPx - (ADD_BTN_HEIGHT_DP * density)) / 2f
        val addBtnBottom = addBtnTop + (ADD_BTN_HEIGHT_DP * density)
        val margin = 8f * density

        return tapX in (addBtnLeft - margin)..(addBtnRight + margin) &&
                tapY in (addBtnTop - margin)..(addBtnBottom + margin)
    }

    fun hitTestAddClipButton(
        tapX: Float,
        tapY: Float,
        totalUs: Long,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState,
        rowCTopPx: Float,
        mainTrackHeightPx: Float
    ): Boolean {
        return hitTestAddClipButton(tapX, tapY, halfWidthPx * 2f, density, rowCTopPx, mainTrackHeightPx)
    }

    /**
     * Determines whether an overlay pin is visible within the timeline viewport.
     */
    fun isOverlayPinVisible(startX: Float, endX: Float, visibleLeftX: Float, visibleRightX: Float): Boolean =
        endX > visibleLeftX && startX < visibleRightX

    /**
     * Calculates the horizontal center X for a sticky overlay pin.
     * Keeps the pin clamped within the visible timeline viewport AND within the layer's own duration span.
     */
    fun calculateStickyPinX(
        startX: Float,
        endX: Float,
        visibleLeftX: Float,
        visibleRightX: Float,
        density: Float,
        pinHalfWDp: Float = PIN_STICKY_HALF_W_DP
    ): Float {
        val pinHalfW = pinHalfWDp * density
        val safeMaxLeft = (visibleRightX - pinHalfW).coerceAtLeast(visibleLeftX + pinHalfW)
        if (endX - startX < pinHalfW * 2f) {
            return ((startX + endX) / 2f).coerceIn(visibleLeftX + pinHalfW, safeMaxLeft)
        }
        val minPinX = (visibleLeftX + pinHalfW).coerceAtMost(endX - pinHalfW)
        val maxPinX = safeMaxLeft.coerceAtLeast(startX + pinHalfW)
        return startX.coerceIn(minPinX, maxPinX)
    }

    /**
     * Resolves the visually front-most pin in an overlapping Row A pin cluster.
     * Matches TimelineCanvas rendering order: highest zIndex wins, tie-broken by
     * highest original index in overlayItems (later entry in [clusterInOverlayOrder]).
     */
    fun resolveFrontPinInCluster(clusterInOverlayOrder: List<OverlayItem>): OverlayItem {
        var front = clusterInOverlayOrder[0]
        for (i in 1 until clusterInOverlayOrder.size) {
            val cand = clusterInOverlayOrder[i]
            if (cand.zIndex >= front.zIndex) {
                front = cand
            }
        }
        return front
    }

    /**
     * Hit-tests Row A (Pins Row): Pin markers (22.dp x 31.dp) and duration underlines.
     * For stacked/overlapping pin clusters (size >= 2 within PIN_STACK_CLUSTER_DP):
     * 1. First tap (no pin in the cluster is currently selected): selects ONLY the visually
     *    front-most pin ([TimelineSelection.OverlaySelected]).
     * 2. Second tap (a pin in this cluster is already selected): opens the overlapping pins
     *    selection box ([TimelineSelection.OverlappingPinsClicked]).
     */
    private fun isRowAPinType(type: LayerType): Boolean =
        type == LayerType.TEXT || type == LayerType.STICKER ||
            type == LayerType.FILTER || type == LayerType.EFFECT ||
            type == LayerType.MOSAIC

    fun hitTestRowAPins(
        tapX: Float,
        tapY: Float,
        overlayItems: List<OverlayItem>,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        zoomState: TimelineZoomState,
        rowATopPx: Float,
        rowABottomPx: Float,
        selectedOverlayId: String? = null,
        overlayIndex: TimelineOverlayIndex? = null
    ): TimelineSelection? {
        val margin = 4f * density
        if (tapY < rowATopPx - margin || tapY > rowABottomPx + margin) return null

        val stackClusterPx = PIN_STACK_CLUSTER_DP * density
        val pinTouchRadiusPx = 18f * density

        val sourcePins = overlayIndex?.rowAPins ?: overlayItems
        if (sourcePins.isEmpty()) return null

        val visibleLeftX = 0f
        val visibleRightX = halfWidthPx * 2f

        // Pre-compute visible pin anchors once (O(N)) without intermediate filtered lists
        val visiblePins = ArrayList<OverlayItem>(minOf(sourcePins.size, 32))
        val visibleAnchors = FloatArray(sourcePins.size)
        var visibleCount = 0
        for (idx in sourcePins.indices) {
            val item = sourcePins[idx]
            if (overlayIndex == null && !isRowAPinType(item.type)) continue
            val startX = zoomState.timeUsToX(item.startUs, playheadUs, halfWidthPx, density)
            val endX = zoomState.timeUsToX(item.endUs, playheadUs, halfWidthPx, density)
            if (isOverlayPinVisible(startX, endX, visibleLeftX, visibleRightX)) {
                visiblePins.add(item)
                visibleAnchors[visibleCount] = calculateStickyPinX(startX, endX, visibleLeftX, visibleRightX, density)
                visibleCount++
            }
        }

        // 1. Find the single closest visible pin marker within pinTouchRadiusPx (tie-break by highest zIndex)
        var closestIdx = -1
        var closestDist = Float.MAX_VALUE
        for (i in 0 until visibleCount) {
            val dist = abs(tapX - visibleAnchors[i])
            if (dist <= pinTouchRadiusPx) {
                if (closestIdx < 0 || dist < closestDist - 0.5f ||
                    (abs(dist - closestDist) <= 0.5f && visiblePins[i].zIndex > visiblePins[closestIdx].zIndex)
                ) {
                    closestIdx = i
                    closestDist = dist
                }
            }
        }

        // 2. Seed cluster ONLY with the single closest pin and expand connected stack (<= PIN_STACK_CLUSTER_DP)
        // This guarantees visual stack clusters and tap conflict popups match 100% without false triggers between separate pins.
        if (closestIdx >= 0) {
            val inCluster = BooleanArray(visibleCount)
            inCluster[closestIdx] = true
            var expanded = true
            while (expanded) {
                expanded = false
                for (i in 0 until visibleCount) {
                    if (inCluster[i]) continue
                    val candX = visibleAnchors[i]
                    for (j in 0 until visibleCount) {
                        if (inCluster[j] && abs(candX - visibleAnchors[j]) <= stackClusterPx) {
                            inCluster[i] = true
                            expanded = true
                            break
                        }
                    }
                }
            }

            val cluster = ArrayList<OverlayItem>(4)
            for (i in 0 until visibleCount) {
                if (inCluster[i]) cluster.add(visiblePins[i])
            }
            if (cluster.size >= 2) {
                val isClusterPinAlreadySelected = selectedOverlayId != null && cluster.any { it.id == selectedOverlayId }
                if (isClusterPinAlreadySelected) {
                    val sortedCluster = cluster.sortedWith(compareBy({ it.startUs }, { it.zIndex }))
                    return TimelineSelection.OverlappingPinsClicked(sortedCluster.map { it.id })
                }
                val frontPin = resolveFrontPinInCluster(cluster)
                return TimelineSelection.OverlaySelected(frontPin.id)
            }
            return TimelineSelection.OverlaySelected(cluster[0].id)
        }

        // 3. Fallback: Check duration underline hit (startX .. endX), picking frontmost (highest zIndex) match
        var bestUnderlineItem: OverlayItem? = null
        for (idx in sourcePins.indices) {
            val item = sourcePins[idx]
            if (overlayIndex == null && !isRowAPinType(item.type)) continue
            val startX = zoomState.timeUsToX(item.startUs, playheadUs, halfWidthPx, density)
            val endX = zoomState.timeUsToX(item.endUs, playheadUs, halfWidthPx, density)
            if (tapX in (startX - 8f * density)..(endX + 8f * density)) {
                if (bestUnderlineItem == null || item.zIndex >= bestUnderlineItem.zIndex) {
                    bestUnderlineItem = item
                }
            }
        }
        if (bestUnderlineItem != null) {
            return TimelineSelection.OverlaySelected(bestUnderlineItem.id)
        }
        return null
    }

    /**
     * Master hit test evaluating priorities across all rows:
     * - Row A: Pins Row
     * - Row B: Dynamic Selected Text/Sticker Bar
     * - Row C: Main Track (Track Mute, Cover, Clips, Junctions, Add "+")
     * - Row D: PIP Area (Thin Lines in S0/S3/S4 vs Expanded 4 lanes in S1/S2)
     * - Row E: Sound collection bar
     */
    fun hitTest(
        tapX: Float,
        tapY: Float,
        playheadUs: Long,
        halfWidthPx: Float,
        density: Float,
        snapshot: TimelineSnapshot,
        zoomState: TimelineZoomState,
        rulerHeightDp: Float = RULER_TOP_HEIGHT_DP,
        mainTrackHeightDp: Float = MAIN_TRACK_HEIGHT_DP,
        laneHeightDp: Float = LANE_HEIGHT_DP,
        selectedClipIndex: Int = -1,
        selectedOverlayId: String? = null,
        overlayItems: List<OverlayItem> = emptyList(),
        focusMode: TimelineFocusState = TimelineFocusState.S0_NONE,
        selection: TimelineSelection = if (selectedClipIndex >= 0) TimelineSelection.ClipSelected(selectedClipIndex) else TimelineSelection.None,
        overlayIndex: TimelineOverlayIndex? = null
    ): TimelineSelection {
        val n = snapshot.main.n
        val totalUs = msToUs(snapshot.totalMs)

        // Calculate dynamic vertical row coordinates based on isUpperPinLayerSelected
        val rulerHeightPx = rulerHeightDp * density
        val isUpperPinSel = isUpperPinLayerSelected(focusMode)
        val isRowBOpen = isUpperPinSel

        val rowATopPx = ROW_A_TOP_DP * density
        val rowABottomPx = ROW_A_BOTTOM_DP * density

        val rowBTopPx = ROW_B_TOP_DP * density
        val rowBBottomPx = ROW_B_BOTTOM_DP * density

        val rowCTopPx = rowCTopDp(isUpperPinSel) * density
        val mainTrackHeightPx = mainTrackHeightDp * density
        val rowCBottomPx = rowCBottomDp(isUpperPinSel) * density

        val rowDTopPx = rowDTopDp(isUpperPinSel) * density
        val lowerRowHeightPx = LOWER_ROW_HEIGHT_DP * density
        val lowerRowStepPx = LOWER_ROW_STEP_DP * density
        val lower4RowsBottomPx = (rowDTopDp(isUpperPinSel) + LOWER_4_ROWS_TOTAL_HEIGHT_DP) * density

        val activePipLaneCount = if (overlayIndex != null) {
            overlayIndex.activePipLaneCount
        } else {
            var maxLane = -1
            for (i in overlayItems.indices) {
                val item = overlayItems[i]
                if (item.type == LayerType.VIDEO || item.type == LayerType.IMAGE) {
                    val lane = item.laneIndex.coerceIn(0, 3)
                    if (lane > maxLane) maxLane = lane
                }
            }
            if (maxLane >= 0) maxLane + 1 else 0
        }

        val isPipExpanded = focusMode is TimelineFocusState.S1_PIP_GROUP || focusMode is TimelineFocusState.S2_PIP_ITEM
        val isAudioExpanded = focusMode is TimelineFocusState.S5_AUDIO_GROUP || focusMode is TimelineFocusState.S6_AUDIO_ITEM

        val thinLinesBottomPx = if (activePipLaneCount > 0) {
            rowDTopPx + (((activePipLaneCount - 1) * ROW_D_PIP_COLLAPSED_STEP_DP + ROW_D_PIP_COLLAPSED_LINE_HEIGHT_DP) * density)
        } else {
            rowDTopPx
        }

        val soundBarTopPx: Float
        val soundBarBottomPx: Float
        if (isUpperPinSel) {
            soundBarTopPx = ROW_E_TOP_STATE_B_DP * density
            soundBarBottomPx = ROW_E_BOTTOM_STATE_B_DP * density
        } else {
            if (activePipLaneCount > 0) {
                soundBarTopPx = thinLinesBottomPx + (8f * density)
            } else {
                soundBarTopPx = rowDTopPx + (4f * density)
            }
            soundBarBottomPx = soundBarTopPx + (ROW_E_SOUND_BAR_HEIGHT_DP * density)
        }
        val rowEBottomPx = soundBarBottomPx

        val canvasWidthPx = halfWidthPx * 2f

        // -----------------------------------------------------------------------------------------
        // PRIORITY -2: Append Media Pink "+" Button (Permanently fixed at right edge of screen)
        // -----------------------------------------------------------------------------------------
        if (hitTestAddClipButton(tapX, tapY, canvasWidthPx, density, rowCTopPx, mainTrackHeightPx)) {
            return TimelineSelection.AddClipClicked
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY -1: Track Audio Mute/Unmute Button (Anchored left of clip 0 in Row C)
        // -----------------------------------------------------------------------------------------
        if (hitTestTrackMuteButton(tapX, tapY, playheadUs, halfWidthPx, density, zoomState, rowCTopPx, mainTrackHeightPx)) {
            return TimelineSelection.TrackMuteClicked
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY -0.5: Cover Box (Anchored left of clip 0 in Row C)
        // -----------------------------------------------------------------------------------------
        if (hitTestCoverButton(tapX, tapY, playheadUs, halfWidthPx, density, zoomState, rowCTopPx, mainTrackHeightPx)) {
            return TimelineSelection.CoverClicked
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY 0: Trim Handles of Currently Selected Main Clip (~28 dp touch target)
        // -----------------------------------------------------------------------------------------
        val activeClipIndex = (selection as? TimelineSelection.ClipSelected)?.index ?: selectedClipIndex
        if (activeClipIndex in 0 until n) {
            val handleHit = hitTestTrimHandle(
                tapX = tapX,
                tapY = tapY,
                selectedClipIndex = activeClipIndex,
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                snapshot = snapshot,
                zoomState = zoomState,
                rowCTopDp = (rowCTopPx / density),
                mainTrackHeightDp = mainTrackHeightDp
            )
            when (handleHit) {
                TrimHandleType.LEFT -> return TimelineSelection.TrimHandleLeft(activeClipIndex)
                TrimHandleType.RIGHT -> return TimelineSelection.TrimHandleRight(activeClipIndex)
                TrimHandleType.NONE -> { /* fall through */ }
            }
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY 0.5: Trim Handles of Currently Selected Overlay Item (Row B or Row D)
        // -----------------------------------------------------------------------------------------
        if (selectedOverlayId != null) {
            val keyframeHit = hitTestOverlayKeyframe(
                tapX = tapX,
                tapY = tapY,
                selectedOverlayId = selectedOverlayId,
                overlayItems = overlayItems,
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoomState,
                focusMode = focusMode
            )
            if (keyframeHit != null) {
                return TimelineSelection.OverlaySelected(selectedOverlayId)
            }
            val overlayTrimHit = hitTestOverlayTrimHandle(
                tapX = tapX,
                tapY = tapY,
                selectedOverlayId = selectedOverlayId,
                overlayItems = overlayItems,
                playheadUs = playheadUs,
                halfWidthPx = halfWidthPx,
                density = density,
                zoomState = zoomState,
                focusMode = focusMode
            )
            if (overlayTrimHit != OverlayTrimEdge.NONE) {
                return TimelineSelection.OverlaySelected(selectedOverlayId)
            }
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY 1: Row A — Top Pins Row for Text, Stickers, Filters, Effects & Mosaic
        // -----------------------------------------------------------------------------------------
        val effectiveSelectedOverlayId = selectedOverlayId
            ?: (selection as? TimelineSelection.OverlaySelected)?.itemId
            ?: focusMode.currentSelectedItemId
        val pinHitResult = hitTestRowAPins(
            tapX = tapX,
            tapY = tapY,
            overlayItems = overlayItems,
            playheadUs = playheadUs,
            halfWidthPx = halfWidthPx,
            density = density,
            zoomState = zoomState,
            rowATopPx = rowATopPx,
            rowABottomPx = rowABottomPx,
            selectedOverlayId = effectiveSelectedOverlayId,
            overlayIndex = overlayIndex
        )
        if (pinHitResult != null) {
            return pinHitResult
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY 1.5: Row B — Dynamic Selected Text / Sticker Bar
        // -----------------------------------------------------------------------------------------
        if (isRowBOpen && selectedOverlayId != null && tapY in rowBTopPx..rowBBottomPx) {
            val selItem = overlayIndex?.findById(selectedOverlayId) ?: overlayItems.firstOrNull { it.id == selectedOverlayId }
            if (selItem != null) {
                val leftX = zoomState.timeUsToX(selItem.startUs, playheadUs, halfWidthPx, density)
                val rightX = zoomState.timeUsToX(selItem.endUs, playheadUs, halfWidthPx, density)
                if (tapX in leftX..rightX) {
                    return TimelineSelection.OverlaySelected(selItem.id)
                }
            }
        }

        val tapTimeUs = zoomState.xToTimeUs(tapX, playheadUs, halfWidthPx, density)
        val tapTimeMs = usToMs(tapTimeUs)

        // -----------------------------------------------------------------------------------------
        // PRIORITY 2: Transition Junction Badges in Row C (±12.dp touch target, high priority)
        // Strictly honors collision suppression against selected clip trim handles & sibling badges
        // -----------------------------------------------------------------------------------------
        val selectedJunctionIdx = (selection as? TimelineSelection.JunctionSelected)?.index
            ?: (selection as? TimelineSelection.TransitionClicked)?.junctionIndex ?: -1
        val junctionTouchHalfXPx = 12f * density
        if (n > 1 && tapY in rowCTopPx..rowCBottomPx) {
            val k = snapshot.main.lastStartAtOrBefore(tapTimeMs)
            val minJ = maxOf(0, k - 1)
            val maxJ = minOf(n - 2, k + 1)
            for (j in minJ..maxJ) {
                if (!snapshot.main.isTransitionEligible(j)) {
                    continue
                }
                if (!isJunctionButtonVisible(
                        targetJunction = j,
                        snapshot = snapshot,
                        activeClipIndex = activeClipIndex,
                        selectedJunctionIndex = selectedJunctionIdx,
                        playheadUs = playheadUs,
                        halfWidthPx = halfWidthPx,
                        density = density,
                        zoomState = zoomState
                    )
                ) {
                    continue
                }
                val centerMs = (snapshot.main.startMs[j + 1] + snapshot.main.endMs[j]) / 2L
                val junctionCenterPx = zoomState.timeUsToX(msToUs(centerMs), playheadUs, halfWidthPx, density)
                val dx = abs(tapX - junctionCenterPx)

                if (dx <= junctionTouchHalfXPx) {
                    return TimelineSelection.TransitionClicked(j)
                }
            }
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY 3: Main Track Clips in Row C
        // -----------------------------------------------------------------------------------------
        if (n > 0 && tapY in rowCTopPx..rowCBottomPx) {
            val k = snapshot.main.lastStartAtOrBefore(tapTimeMs)
            if (k in 0 until n) {
                if (k + 1 < n && tapTimeMs >= snapshot.main.startMs[k + 1] && tapTimeMs <= snapshot.main.endMs[k]) {
                    val centerK = (snapshot.main.startMs[k] + snapshot.main.endMs[k]) / 2L
                    val centerNext = (snapshot.main.startMs[k + 1] + snapshot.main.endMs[k + 1]) / 2L
                    return if (abs(tapTimeMs - centerNext) < abs(tapTimeMs - centerK)) {
                        TimelineSelection.ClipSelected(k + 1)
                    } else {
                        TimelineSelection.ClipSelected(k)
                    }
                }
                if (tapTimeMs in snapshot.main.startMs[k]..snapshot.main.endMs[k]) {
                    return TimelineSelection.ClipSelected(k)
                }
            }
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY 4: Row D — Fixed 4-Row Area Below Main Track (PIP / Audio / Collapsed)
        // -----------------------------------------------------------------------------------------
        if (isPipExpanded) {
            if (tapY in rowDTopPx..lower4RowsBottomPx) {
                val relativeY = tapY - rowDTopPx
                val laneIndex = (relativeY / lowerRowStepPx).toInt().coerceIn(0, 3)
                val pipSource = overlayIndex?.pipLaneItems(laneIndex) ?: overlayItems
                var candidateItem: OverlayItem? = null
                for (i in pipSource.indices) {
                    val item = pipSource[i]
                    if ((overlayIndex != null || (item.type == LayerType.VIDEO || item.type == LayerType.IMAGE)) &&
                        item.laneIndex.coerceIn(0, 3) == laneIndex &&
                        tapTimeUs in item.startUs..item.endUs
                    ) {
                        candidateItem = item
                        break
                    }
                }
                if (candidateItem != null) {
                    return TimelineSelection.OverlaySelected(candidateItem.id)
                }
                // Tapping empty space in S1 or S2 returns None (returns to S0_NONE)
                return TimelineSelection.None
            }
        } else if (isAudioExpanded) {
            val audioRowsTopPx = rowDTopPx
            val audio4RowsBottomPx = lower4RowsBottomPx
            if (tapY in audioRowsTopPx..audio4RowsBottomPx) {
                val relativeY = tapY - audioRowsTopPx
                val laneIndex = (relativeY / lowerRowStepPx).toInt().coerceIn(0, 3)
                val audioSource = overlayIndex?.audioItems ?: overlayItems
                var candidateItem: OverlayItem? = null
                for (i in audioSource.indices) {
                    val item = audioSource[i]
                    if ((overlayIndex != null || item.type == LayerType.AUDIO) &&
                        item.laneIndex.coerceIn(0, 3) == laneIndex &&
                        tapTimeUs in item.startUs..item.endUs
                    ) {
                        candidateItem = item
                        break
                    }
                }
                if (candidateItem != null) {
                    return TimelineSelection.OverlaySelected(candidateItem.id)
                }
                return TimelineSelection.None
            }
        } else {
            // Collapsed states (S0, S3, S4):
            // Check thin PIP lines first
            if (activePipLaneCount > 0 && tapY >= rowDTopPx - (4f * density) && tapY <= thinLinesBottomPx + (4f * density)) {
                val laneHalfBandPx = (ROW_D_PIP_COLLAPSED_STEP_DP / 2f) * density
                for (lane in 0 until activePipLaneCount) {
                    val lineY = rowDTopPx + (lane * ROW_D_PIP_COLLAPSED_STEP_DP * density)
                    if (abs(tapY - (lineY + (ROW_D_PIP_COLLAPSED_LINE_HEIGHT_DP * density / 2f))) <= laneHalfBandPx) {
                        val pipSource = overlayIndex?.pipLaneItems(lane) ?: overlayItems
                        var hitItem: OverlayItem? = null
                        for (i in pipSource.indices) {
                            val item = pipSource[i]
                            if ((overlayIndex != null || (item.type == LayerType.VIDEO || item.type == LayerType.IMAGE)) &&
                                item.laneIndex.coerceIn(0, 3) == lane &&
                                tapTimeUs in item.startUs..item.endUs
                            ) {
                                hitItem = item
                                break
                            }
                        }
                        if (hitItem != null) {
                            return TimelineSelection.OverlaySelected(hitItem.id)
                        }
                    }
                }
                return TimelineSelection.PipGroupClicked
            }

            // Check Sound collection bar: anchored strictly to [0L..totalUs]
            val soundBarLeftPx = zoomState.timeUsToX(0L, playheadUs, halfWidthPx, density)
            val soundBarRightPx = if (totalUs > 0L) {
                zoomState.timeUsToX(totalUs, playheadUs, halfWidthPx, density)
            } else {
                soundBarLeftPx + (120f * density)
            }
            if (tapY in soundBarTopPx..soundBarBottomPx && tapX in soundBarLeftPx..soundBarRightPx) {
                return TimelineSelection.AudioGroupClicked
            }
        }

        // -----------------------------------------------------------------------------------------
        // PRIORITY 6: Feature Lanes (below Row E)
        // -----------------------------------------------------------------------------------------
        val lanesTopPx = rowEBottomPx + (LANES_PADDING_TOP_DP * density)
        val laneHeightPx = laneHeightDp * density
        if (tapY >= lanesTopPx && snapshot.lanes.isNotEmpty()) {
            val relativeY = tapY - lanesTopPx
            val laneIndex = (relativeY / laneHeightPx).toInt()
            if (laneIndex in snapshot.lanes.indices) {
                val itemIndex = snapshot.lanes[laneIndex].indexAt(tapTimeMs)
                if (itemIndex >= 0) {
                    return TimelineSelection.LaneItemSelected(laneIndex, itemIndex)
                }
            }
        }

        return TimelineSelection.None
    }

    /**
     * Computes the exact right clip boundary for the Row B Pin Bar text snippet so text never
     * overflows past the Pin Layer's [startX, endX] range or collides with its duration badge.
     */
    fun computePinBarSnippetClipRight(
        startX: Float,
        endX: Float,
        badgeLeft: Float,
        showDurationBadge: Boolean,
        gapPx: Float
    ): Float {
        val safeEnd = endX.coerceAtLeast(startX)
        val maxRight = if (showDurationBadge) (badgeLeft - gapPx) else (safeEnd - gapPx)
        return maxRight.coerceIn(startX, safeEnd)
    }
}

