package com.flowcut.app.ui

import androidx.compose.ui.geometry.Offset
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure, deterministic geometry, hit-testing, handle interaction, and snapping math
 * for the Preview Adjustment Box around spatial overlays (Text, Sticker, PIP, Mosaic).
 *
 * Keeps the Compose selection frame, handle hit targets, drag math, and snap guides
 * mathematically synchronized 1:1 with OpenGL's TransitionRenderer.computeOverlayMvp.
 */
object PreviewOverlayBoxMath {

    const val MIN_OVERLAY_SCALE: Float = 0.2f
    const val MAX_OVERLAY_SCALE: Float = 6.0f
    const val MIN_WRAP_COMPENSATED_SCALE: Float = 0.05f
    const val MAX_WRAP_COMPENSATED_SCALE: Float = 8.0f
    const val WRAP_WIDTH_QUANT_STEP_PX: Int = 4

    const val HANDLE_BODY: Int = 0
    const val HANDLE_DELETE: Int = 1       // Top-Left (✕)
    const val HANDLE_EDIT_TEXT: Int = 2    // Top-Right (✎, Text only)
    const val HANDLE_DUPLICATE: Int = 3    // Bottom-Left (❐)
    const val HANDLE_SCALE_ROTATE: Int = 4 // Bottom-Right (⤡)
    const val HANDLE_RIGHT_SCALE: Int = 5  // Right Midpoint (● — Text wrap width / Non-text scale)

    const val ROTATION_SNAP_THRESHOLD_DEG: Float = 3.0f
    const val SCALE_100_SNAP_THRESHOLD: Float = 0.04f
    const val PAN_SNAP_THRESHOLD: Float = 0.03f

    data class PreviewViewportRect(
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float
    )

    data class OverlayQuadMetrics(
        val baseHw: Float,
        val baseHh: Float,
        val rawQuadW: Float,
        val rawQuadH: Float,
        val boxW: Float,
        val boxH: Float,
        val handleBoxW: Float,
        val handleBoxH: Float,
        val centerX: Float,
        val centerY: Float
    )

    data class OverlayHandlePositions(
        val topLeft: Offset,
        val topRight: Offset,
        val bottomLeft: Offset,
        val bottomRight: Offset,
        val rightMid: Offset
    )

    data class OverlaySnapResult(
        val panX: Float,
        val panY: Float,
        val scale: Float,
        val rotationDeg: Float,
        val snapCenterX: Boolean,
        val snapCenterY: Boolean,
        val snapEdgeLeft: Boolean,
        val snapEdgeRight: Boolean,
        val snapEdgeTop: Boolean,
        val snapEdgeBottom: Boolean,
        val snapScale100: Boolean,
        val snapRotationCardinal: Boolean
    )

    /**
     * Computes the exact centered aspect-locked preview viewport rect inside an outer container,
     * matching PreviewBox's BoxWithConstraints layout for all aspect ratios (9:16, 16:9, 1:1, 4:3, etc.).
     */
    fun computePreviewViewport(
        outerW: Float,
        outerH: Float,
        canvasAspect: Float
    ): PreviewViewportRect {
        val safeOuterW = outerW.coerceAtLeast(1f)
        val safeOuterH = outerH.coerceAtLeast(1f)
        val safeAspect = if (canvasAspect > 0.01f) canvasAspect else (9f / 16f)
        val containerAspect = safeOuterW / safeOuterH
        val previewW: Float
        val previewH: Float
        if (safeAspect > containerAspect) {
            previewW = safeOuterW
            previewH = (safeOuterW / safeAspect).coerceAtMost(safeOuterH).coerceAtLeast(1f)
        } else {
            previewH = safeOuterH
            previewW = (safeOuterH * safeAspect).coerceAtMost(safeOuterW).coerceAtLeast(1f)
        }
        val left = (safeOuterW - previewW) / 2f
        val top = (safeOuterH - previewH) / 2f
        return PreviewViewportRect(left = left, top = top, width = previewW, height = previewH)
    }

    /**
     * Computes exact base half-width / half-height in the same normalized space as
     * TransitionRenderer.computeOverlayMvp so preview selection boxes match rendered GL quads 1:1.
     */
    fun computeBaseHalfExtents(textureAspect: Float, canvasAspect: Float): Pair<Float, Float> {
        val safeTexAspect = textureAspect.coerceIn(0.01f, 100f)
        val safeScreenAspect = if (canvasAspect > 0.01f) canvasAspect else (9f / 16f)
        var hw = 0.6f
        var hh = hw / safeTexAspect
        if (hh * safeScreenAspect > 0.6f) {
            val factor = 0.6f / (hh * safeScreenAspect)
            hw *= factor
            hh *= factor
        }
        return hw to hh
    }

    /**
     * Resolves an overlay item's texture aspect ratio, preferring the live baked GPU texture aspect
     * when available (exact pixel match for any font, spacing, border, label, multiline text).
     */
    fun resolveOverlayTextureAspect(
        item: OverlayItem,
        bakedAspectProvider: ((OverlayItem) -> Float?)? = null
    ): Float {
        if (item.type == LayerType.TEXT) {
            val baked = bakedAspectProvider?.invoke(item)
            if (baked != null && baked.isFinite() && baked > 0.01f) {
                return baked.coerceIn(0.05f, 20f)
            }
            val displayText = if (item.text.isBlank()) "Your Text" else item.text
            val lines = displayText.split("\n")
            val maxLen = lines.maxOfOrNull { it.length } ?: 6
            val lineCount = lines.size.coerceAtLeast(1)
            val letterFactor = 1f + item.letterSpacing.coerceIn(-0.08f, 1.40f) * 0.9f
            val lineFactor = item.lineSpacing.coerceIn(0.55f, 2.80f)
            return ((maxLen.toFloat() * 0.52f * letterFactor) / (lineCount.toFloat() * lineFactor))
                .coerceIn(0.4f, 12.0f)
        }
        return when (item.type) {
            LayerType.STICKER -> 1.0f
            LayerType.IMAGE, LayerType.VIDEO -> {
                val tw = if (item.intrinsicWidth > 0) item.intrinsicWidth.toFloat() else 1f
                val th = if (item.intrinsicHeight > 0) item.intrinsicHeight.toFloat() else 1f
                val cropW = (item.cropRight - item.cropLeft).coerceIn(0.01f, 1.0f)
                val cropH = (item.cropBottom - item.cropTop).coerceIn(0.01f, 1.0f)
                ((tw * cropW) / (th * cropH)).coerceIn(0.01f, 100f)
            }
            else -> 1.0f
        }
    }

    /**
     * Computes overlay quad and adjustment box dimensions + center in the target coordinate space.
     * Pass [viewport] = (0, 0, canvasW, canvasH) for the aspect-locked Canvas, or the full
     * [computePreviewViewport] result for the outer gesture container.
     */
    fun computeQuadMetrics(
        itemType: LayerType,
        transform: ClipTransform,
        textureAspect: Float,
        canvasAspect: Float,
        viewport: PreviewViewportRect,
        textPadPx: Float,
        minBoxWPx: Float,
        minBoxHPx: Float,
        minHandleSeparationPx: Float
    ): OverlayQuadMetrics {
        val (hw, hh) = computeBaseHalfExtents(textureAspect, canvasAspect)
        val clampedScale = transform.scale.coerceIn(0.01f, 10.0f)
        val rawQuadW = hw * clampedScale * viewport.width
        val rawQuadH = hh * clampedScale * viewport.width
        val isMedia = itemType == LayerType.IMAGE || itemType == LayerType.VIDEO
        val padPx = if (isMedia) 0f else textPadPx
        val boxW = if (isMedia) rawQuadW else (rawQuadW + 2f * padPx).coerceAtLeast(minBoxWPx)
        val boxH = if (isMedia) rawQuadH else (rawQuadH + 2f * padPx).coerceAtLeast(minBoxHPx)
        val handleBoxW = boxW.coerceAtLeast(minHandleSeparationPx)
        val handleBoxH = boxH.coerceAtLeast(minHandleSeparationPx)
        val cx = viewport.left + viewport.width / 2f + transform.panX * viewport.width
        val cy = viewport.top + viewport.height / 2f - transform.panY * viewport.height

        return OverlayQuadMetrics(
            baseHw = hw,
            baseHh = hh,
            rawQuadW = rawQuadW,
            rawQuadH = rawQuadH,
            boxW = boxW,
            boxH = boxH,
            handleBoxW = handleBoxW,
            handleBoxH = handleBoxH,
            centerX = cx,
            centerY = cy
        )
    }

    /**
     * Computes the rotated positions of all 5 Adjustment Box handles around (centerX, centerY).
     */
    fun computeHandlePositions(
        metrics: OverlayQuadMetrics,
        rotationDeg: Float
    ): OverlayHandlePositions {
        val rad = rotationDeg.toDouble() * PI / 180.0
        val cosR = cos(rad).toFloat()
        val sinR = sin(rad).toFloat()

        fun toPos(dx: Float, dy: Float): Offset {
            val rx = dx * cosR - dy * sinR
            val ry = dx * sinR + dy * cosR
            return Offset(metrics.centerX + rx, metrics.centerY + ry)
        }

        val halfW = metrics.handleBoxW / 2f
        val halfH = metrics.handleBoxH / 2f
        return OverlayHandlePositions(
            topLeft = toPos(-halfW, -halfH),
            topRight = toPos(halfW, -halfH),
            bottomLeft = toPos(-halfW, halfH),
            bottomRight = toPos(halfW, halfH),
            rightMid = toPos(halfW, 0f)
        )
    }

    /**
     * Picks the NEAREST active Adjustment Box handle within [hitRadiusPx].
     * Selecting by minimum Euclidean distance guarantees that on compact or rotated boxes,
     * overlapping touch zones never let Top-Left (Delete) or Top-Right (Edit) steal touches
     * intended for Bottom-Left (Duplicate), Bottom-Right (Scale/Rotate), or Right-Mid (Scale).
     */
    fun hitTestHandle(
        tapPos: Offset,
        handles: OverlayHandlePositions,
        itemType: LayerType,
        hitRadiusPx: Float
    ): Int {
        var bestHandle = HANDLE_BODY
        var bestDist = hitRadiusPx

        fun consider(handleId: Int, center: Offset) {
            val d = (tapPos - center).getDistance()
            if (d <= bestDist) {
                bestDist = d
                bestHandle = handleId
            }
        }

        consider(HANDLE_DELETE, handles.topLeft)
        if (itemType == LayerType.TEXT) {
            consider(HANDLE_EDIT_TEXT, handles.topRight)
        }
        consider(HANDLE_DUPLICATE, handles.bottomLeft)
        consider(HANDLE_SCALE_ROTATE, handles.bottomRight)
        consider(HANDLE_RIGHT_SCALE, handles.rightMid)

        return bestHandle
    }

    /**
     * Checks whether [point] lies inside the rotated overlay bounding box.
     */
    fun isPointInsideBox(
        point: Offset,
        metrics: OverlayQuadMetrics,
        rotationDeg: Float,
        extraTolerancePx: Float = 0f
    ): Boolean {
        val dx = point.x - metrics.centerX
        val dy = point.y - metrics.centerY
        val rad = (-rotationDeg).toDouble() * PI / 180.0
        val cosR = cos(rad).toFloat()
        val sinR = sin(rad).toFloat()
        val localX = dx * cosR - dy * sinR
        val localY = dx * sinR + dy * cosR
        return abs(localX) <= (metrics.boxW / 2f + extraTolerancePx) &&
            abs(localY) <= (metrics.boxH / 2f + extraTolerancePx)
    }

    /**
     * Anchor-based radial scaling for the Bottom-Right (⤡) handle:
     * preserves 1:1 tracking with zero frame-to-frame floating-point drift.
     */
    fun computeBottomRightHandleScale(
        initialScale: Float,
        center: Offset,
        downPos: Offset,
        currPos: Offset,
        minAnchorDistPx: Float
    ): Float {
        val startDist = (downPos - center).getDistance().coerceAtLeast(minAnchorDistPx)
        val currDist = (currPos - center).getDistance().coerceAtLeast(minAnchorDistPx * 0.25f)
        val minBound = minOf(MIN_OVERLAY_SCALE, initialScale.coerceAtLeast(MIN_WRAP_COMPENSATED_SCALE))
        val maxBound = maxOf(MAX_OVERLAY_SCALE, initialScale.coerceAtMost(MAX_WRAP_COMPENSATED_SCALE))
        return (initialScale * (currDist / startDist)).coerceIn(minBound, maxBound)
    }

    /**
     * Computes shortest-arc clockwise rotation delta in degrees between two pointer positions
     * around [center], returning 0f if either point is too close to the pivot (preventing 180° flips).
     */
    fun computeRotationDeltaDeg(
        center: Offset,
        prevPos: Offset,
        currPos: Offset,
        minRadiusPx: Float
    ): Float {
        val prevDist = (prevPos - center).getDistance()
        val currDist = (currPos - center).getDistance()
        if (prevDist < minRadiusPx || currDist < minRadiusPx) return 0f

        val prevAngle = atan2((prevPos.y - center.y).toDouble(), (prevPos.x - center.x).toDouble()) * 180.0 / PI
        val currAngle = atan2((currPos.y - center.y).toDouble(), (currPos.x - center.x).toDouble()) * 180.0 / PI
        var delta = (currAngle - prevAngle).toFloat()
        while (delta > 180f) delta -= 360f
        while (delta < -180f) delta += 360f
        return delta
    }

    /**
     * Directional axis-projected scaling for the Right-Midpoint (●) handle:
     * projects pointer offset onto the overlay's rotated local +X axis so perpendicular finger
     * wobble never perturbs scale and rotated text scales cleanly along its right edge.
     */
    fun computeRightMidHandleScale(
        initialScale: Float,
        center: Offset,
        downPos: Offset,
        currPos: Offset,
        rotationDeg: Float,
        minAnchorProjPx: Float
    ): Float {
        val rad = rotationDeg.toDouble() * PI / 180.0
        val axisX = cos(rad).toFloat()
        val axisY = sin(rad).toFloat()
        val startProj = ((downPos.x - center.x) * axisX + (downPos.y - center.y) * axisY)
            .coerceAtLeast(minAnchorProjPx)
        val currProj = ((currPos.x - center.x) * axisX + (currPos.y - center.y) * axisY)
            .coerceAtLeast(minAnchorProjPx * 0.2f)
        return (initialScale * (currProj / startProj)).coerceIn(MIN_OVERLAY_SCALE, MAX_OVERLAY_SCALE)
    }

    /**
     * Computes snapping independently per active transform axis:
     * - Rotation snap only runs when [allowRotationSnap] is true.
     * - Scale snap only runs when [allowScaleSnap] is true.
     * - Center & true rotated-AABB screen-edge snap only runs when [allowPanSnap] is true.
     */
    fun computeOverlaySnap(
        rawPanX: Float,
        rawPanY: Float,
        rawScale: Float,
        rawRotationDeg: Float,
        baseHw: Float,
        baseHh: Float,
        canvasAspect: Float,
        allowPanSnap: Boolean,
        allowScaleSnap: Boolean,
        allowRotationSnap: Boolean
    ): OverlaySnapResult {
        // 1. Rotation snap (cardinal multiples of 90°, preserving sign/turns for keyframe interpolation)
        var snapRotationCardinal = false
        var snappedRotationDeg = rawRotationDeg
        if (allowRotationSnap) {
            val nearestCardinal = (Math.round(rawRotationDeg / 90f) * 90f).toFloat()
            val diffRot = abs(rawRotationDeg - nearestCardinal)
            if (diffRot <= ROTATION_SNAP_THRESHOLD_DEG) {
                snapRotationCardinal = true
                snappedRotationDeg = if (nearestCardinal == 0f) 0f else nearestCardinal
            }
        }

        // 2. Scale snap (100%)
        var snapScale100 = false
        var snappedScale = rawScale
        if (allowScaleSnap && abs(rawScale - 1.0f) < SCALE_100_SNAP_THRESHOLD) {
            snapScale100 = true
            snappedScale = 1.0f
        }

        // 3. Center & rotated-AABB screen-edge snap (exact match to GL overlay quad)
        var snappedPanX = rawPanX
        var snappedPanY = rawPanY
        var snapCenterX = false
        var snapCenterY = false
        var snapEdgeLeft = false
        var snapEdgeRight = false
        var snapEdgeTop = false
        var snapEdgeBottom = false

        if (allowPanSnap) {
            val safeAspect = if (canvasAspect > 0.01f) canvasAspect else (9f / 16f)
            // In preview pixel units normalized by previewW (so previewW = 1, previewH = 1 / safeAspect):
            // Quad half-width in normalized-width units = (baseHw * scale) / 2
            // Quad half-height in normalized-width units = (baseHh * scale) / 2
            val halfWInW = (baseHw * snappedScale) * 0.5f
            val halfHInW = (baseHh * snappedScale) * 0.5f
            val rotRad = snappedRotationDeg.toDouble() * PI / 180.0
            val absCos = abs(cos(rotRad)).toFloat()
            val absSin = abs(sin(rotRad)).toFloat()

            val aabbHalfWFrac = halfWInW * absCos + halfHInW * absSin
            val aabbHalfHFrac = (halfWInW * absSin + halfHInW * absCos) * safeAspect

            val targetPanXLeft = -0.5f + aabbHalfWFrac
            val targetPanXRight = 0.5f - aabbHalfWFrac
            val targetPanYBottom = -0.5f + aabbHalfHFrac
            val targetPanYTop = 0.5f - aabbHalfHFrac

            when {
                abs(rawPanX) < PAN_SNAP_THRESHOLD -> {
                    snappedPanX = 0f
                    snapCenterX = true
                }
                abs(rawPanX - targetPanXLeft) < PAN_SNAP_THRESHOLD -> {
                    snappedPanX = targetPanXLeft
                    snapEdgeLeft = true
                }
                abs(rawPanX - targetPanXRight) < PAN_SNAP_THRESHOLD -> {
                    snappedPanX = targetPanXRight
                    snapEdgeRight = true
                }
            }

            when {
                abs(rawPanY) < PAN_SNAP_THRESHOLD -> {
                    snappedPanY = 0f
                    snapCenterY = true
                }
                abs(rawPanY - targetPanYBottom) < PAN_SNAP_THRESHOLD -> {
                    snappedPanY = targetPanYBottom
                    snapEdgeBottom = true
                }
                abs(rawPanY - targetPanYTop) < PAN_SNAP_THRESHOLD -> {
                    snappedPanY = targetPanYTop
                    snapEdgeTop = true
                }
            }
        }

        return OverlaySnapResult(
            panX = snappedPanX,
            panY = snappedPanY,
            scale = snappedScale,
            rotationDeg = snappedRotationDeg,
            snapCenterX = snapCenterX,
            snapCenterY = snapCenterY,
            snapEdgeLeft = snapEdgeLeft,
            snapEdgeRight = snapEdgeRight,
            snapEdgeTop = snapEdgeTop,
            snapEdgeBottom = snapEdgeBottom,
            snapScale100 = snapScale100,
            snapRotationCardinal = snapRotationCardinal
        )
    }

    /**
     * Formats the live transform HUD badge text cleanly during scale/rotate interactions.
     */
    fun formatTransformBadge(
        activeHandle: Int,
        pointerCount: Int,
        initialTransform: ClipTransform,
        snap: OverlaySnapResult
    ): String? {
        val rotChanged = abs(snap.rotationDeg - initialTransform.rotationDeg) > 1.0f
        val scaleChanged = abs(snap.scale - initialTransform.scale) > 0.02f
        val normDeg = (((snap.rotationDeg.roundToInt() % 360) + 360) % 360)
        val scalePct = (snap.scale * 100f).roundToInt()

        return when {
            activeHandle == HANDLE_RIGHT_SCALE -> "${scalePct}%"
            activeHandle == HANDLE_SCALE_ROTATE || pointerCount >= 2 -> when {
                snap.snapRotationCardinal && snap.snapScale100 -> "${normDeg}° • 100%"
                snap.snapRotationCardinal -> "${normDeg}°"
                snap.snapScale100 -> "100%"
                rotChanged && scaleChanged -> "${normDeg}° • ${scalePct}%"
                rotChanged -> "${normDeg}°"
                scaleChanged -> "${scalePct}%"
                else -> null
            }
            else -> null
        }
    }

    /**
     * Projects a Right-Mid Circular Button drag onto the text overlay's rotated local +X axis
     * and converts the symmetric horizontal drag delta directly into the target unscaled text
     * wrap width (in effScale=1 bake pixels), clamped to [minWrapWidthPx..maxWrapWidthPx].
     *
     * Returns 0 when widened back to the full natural unwrapped width so future edits expand cleanly.
     */
    fun computeDesiredTextWrapWidthPx(
        downPos: Offset,
        currPos: Offset,
        rotationDeg: Float,
        initialQuadWidthPx: Float,
        initialBmpWidthPx: Int,
        initialPadXPx: Int,
        effScale: Float,
        minWrapWidthPx: Int,
        maxWrapWidthPx: Int
    ): Int {
        if (maxWrapWidthPx <= minWrapWidthPx) return 0
        val safeEffScale = effScale.coerceIn(1.0f, 2.5f)
        val safeBmpW = initialBmpWidthPx.coerceAtLeast(1).toFloat()
        val safeQuadW = initialQuadWidthPx.coerceAtLeast(1f)
        val pxPerScaledBakePx = safeQuadW / safeBmpW

        val rad = rotationDeg.toDouble() * PI / 180.0
        val axisX = cos(rad).toFloat()
        val axisY = sin(rad).toFloat()
        val deltaProjPx = (currPos.x - downPos.x) * axisX + (currPos.y - downPos.y) * axisY

        val desiredQuadW = safeQuadW + 2f * deltaProjPx
        val desiredBmpW = desiredQuadW / pxPerScaledBakePx
        val desiredScaledTextW = desiredBmpW - 2f * initialPadXPx
        val desiredUnscaledW = (desiredScaledTextW / safeEffScale).roundToInt()
        val clamped = desiredUnscaledW.coerceIn(minWrapWidthPx, maxWrapWidthPx)

        if (clamped >= maxWrapWidthPx - 2) return 0
        if (clamped <= minWrapWidthPx + 2) return minWrapWidthPx
        val quantized = ((clamped + WRAP_WIDTH_QUANT_STEP_PX / 2) / WRAP_WIDTH_QUANT_STEP_PX) * WRAP_WIDTH_QUANT_STEP_PX
        return quantized.coerceIn(minWrapWidthPx, maxWrapWidthPx)
    }

    /**
     * Computes the exact ClipTransform.scale needed after re-wrapping text from
     * (initialBmpW, initialBmpH) to (newBmpW, newBmpH) so the rendered visual font size
     * (screen pixels per baked glyph pixel) stays 100% constant in both Preview and Export.
     */
    fun computeConstantFontScale(
        initialScale: Float,
        initialBmpW: Int,
        initialBmpH: Int,
        newBmpW: Int,
        newBmpH: Int,
        canvasAspect: Float
    ): Float {
        val safeInitW = initialBmpW.coerceAtLeast(1).toFloat()
        val safeInitH = initialBmpH.coerceAtLeast(1).toFloat()
        val safeNewW = newBmpW.coerceAtLeast(1).toFloat()
        val safeNewH = newBmpH.coerceAtLeast(1).toFloat()

        val (baseHw0, _) = computeBaseHalfExtents(safeInitW / safeInitH, canvasAspect)
        val (baseHw1, _) = computeBaseHalfExtents(safeNewW / safeNewH, canvasAspect)
        val widthRatio = safeNewW / safeInitW
        val baseHwRatio = if (baseHw1 > 0.0001f) baseHw0 / baseHw1 else 1f
        return (initialScale * widthRatio * baseHwRatio)
            .coerceIn(MIN_WRAP_COMPENSATED_SCALE, MAX_WRAP_COMPENSATED_SCALE)
    }

    /**
     * Formats the live HUD badge while dragging the Text Right-Mid Circular Button.
     */
    fun formatTextWrapBadge(lineCount: Int): String {
        val safeLines = lineCount.coerceAtLeast(1)
        return if (safeLines == 1) "1 line" else "$safeLines lines"
    }

    /**
     * Computes a clean in-place duplicate offset (panX, panY) so a duplicated overlay
     * stays immediately visible on screen and clearly offset from the original.
     */
    fun computeDuplicateOffset(panX: Float, panY: Float): Pair<Float, Float> {
        val stepX = if (panX > 0.30f) -0.06f else 0.06f
        val stepY = if (panY < -0.30f) 0.06f else -0.06f
        return (panX + stepX).coerceIn(-0.45f, 0.45f) to (panY + stepY).coerceIn(-0.45f, 0.45f)
    }
}
