/**
 * Feature:     trim
 * File role:   ui
 * Responsible: Canvas rendering for trim filmstrip track and drag handle interactions
 * Depends on:  shared
 * Used by:     TrimUi
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.trim

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.flowcut.app.shared.SharedConstants
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
fun TrimTrackCanvas(
    tempInUs: Long,
    tempOutUs: Long,
    maxSourceUs: Long,
    isGlobal: Boolean,
    junctionTicksUs: List<Long>,
    onTrimChange: (newInUs: Long, newOutUs: Long, isLeft: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    trackMarginDp: Dp = 28.dp,
    trackHeightDp: Dp = 54.dp,
    minDurationUs: Long = SharedConstants.MIN_TRIM_DURATION_US,
    maxSpanUs: Long = maxSourceUs,
    lockLeftHandle: Boolean = false,
    onDragEnd: () -> Unit = {},
    onScrubStart: (trackUs: Long) -> Unit = {},
    onScrubChange: (trackUs: Long) -> Unit = {},
    onScrubEnd: (trackUs: Long) -> Unit = {},
    filmstripSlots: List<FilmstripSlot> = emptyList(),
    thumbnailVersion: Int = 0,
    resolveThumbnail: (path: String, timeUs: Long) -> ImageBitmap? = { _, _ -> null },
    previewPlayheadUs: Long? = null,
    previewPlayheadUsProvider: () -> Long? = { previewPlayheadUs }
) {
    val density = LocalDensity.current.density

    val currentTempInUs by rememberUpdatedState(tempInUs)
    val currentTempOutUs by rememberUpdatedState(tempOutUs)
    val currentMaxSourceUs by rememberUpdatedState(maxSourceUs)
    val currentMinDurationUs by rememberUpdatedState(minDurationUs)
    val currentMaxSpanUs by rememberUpdatedState(maxSpanUs)
    val currentLockLeftHandle by rememberUpdatedState(lockLeftHandle)
    val currentOnTrimChange by rememberUpdatedState(onTrimChange)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)
    val currentOnScrubStart by rememberUpdatedState(onScrubStart)
    val currentOnScrubChange by rememberUpdatedState(onScrubChange)
    val currentOnScrubEnd by rememberUpdatedState(onScrubEnd)
    val currentTrackMarginDp by rememberUpdatedState(trackMarginDp)

    // -1 = left handle active, 1 = right handle active, 0 = idle
    var activeHandle by remember { mutableIntStateOf(0) }

    val whiteSelectionStroke = remember(density) { Stroke(width = 2.5f * density) }
    val chevronStroke = remember(density) { Stroke(width = 2f * density, cap = StrokeCap.Round) }
    val handleCornerRadiusPx = remember(density) { 5f * density }
    val handleWidthPx = remember(density) { 15f * density }
    val handleHeightPx = remember(density) { 38f * density }
    val chevronHalfWPx = remember(density) { 2.5f * density }
    val chevronHalfHPx = remember(density) { 5.5f * density }
    val cornerRadiusPx = remember(density) { 6f * density }
    val handleHitRadiusPx = remember(density) { 36f * density }
    val handleInnerHitMarginPx = remember(density) { 6f * density }

    val trackOutlinePath = remember { Path() }
    val leftHandlePath = remember { Path() }
    val rightHandlePath = remember { Path() }
    val leftChevronPath = remember { Path() }
    val rightChevronPath = remember { Path() }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp)
            .systemGestureExclusion()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val safeMaxUs = maxOf(1L, currentMaxSourceUs)
                    val trackMarginPx = currentTrackMarginDp.toPx()
                    val trackW = maxOf(1f, size.width - 2f * trackMarginPx)

                    val startInUs = currentTempInUs
                    val startOutUs = currentTempOutUs
                    val sLeftX = trackMarginPx + ((startInUs.toDouble() / safeMaxUs) * trackW).toFloat()
                    val sRightX = trackMarginPx + ((startOutUs.toDouble() / safeMaxUs) * trackW).toFloat()
                    val downX = down.position.x

                    val touchTarget = TrimLogic.resolveTrackTouchTarget(
                        touchX = downX,
                        selectionLeftX = sLeftX,
                        selectionRightX = sRightX,
                        handleWidthPx = handleWidthPx,
                        handleOuterHitRadiusPx = handleHitRadiusPx,
                        handleInnerHitMarginPx = handleInnerHitMarginPx,
                        lockLeftHandle = currentLockLeftHandle
                    )

                    if (touchTarget == TrimTrackTouchTarget.NONE) {
                        return@awaitEachGesture
                    }

                    if (touchTarget == TrimTrackTouchTarget.CLIP_SCRUB) {
                        down.consume()
                        var lastScrubUs = TrimLogic.resolveScrubTrackUs(
                            touchX = downX,
                            trackLeftPx = trackMarginPx,
                            trackWidthPx = trackW,
                            maxSourceUs = safeMaxUs,
                            minTrackUs = startInUs,
                            maxTrackUs = startOutUs
                        )
                        currentOnScrubStart(lastScrubUs)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    // Preserve lastScrubUs from final pressed position to prevent lift-off jump
                                    change.consume()
                                    break
                                }

                                val scrubMaxUs = maxOf(1L, currentMaxSourceUs)
                                val scrubInUs = currentTempInUs
                                val scrubOutUs = currentTempOutUs
                                val newScrubUs = TrimLogic.resolveScrubTrackUs(
                                    touchX = change.position.x,
                                    trackLeftPx = trackMarginPx,
                                    trackWidthPx = trackW,
                                    maxSourceUs = scrubMaxUs,
                                    minTrackUs = scrubInUs,
                                    maxTrackUs = scrubOutUs
                                )
                                if (newScrubUs != lastScrubUs) {
                                    lastScrubUs = newScrubUs
                                    currentOnScrubChange(newScrubUs)
                                }
                                change.consume()
                            }
                        } finally {
                            currentOnScrubEnd(lastScrubUs)
                        }
                        return@awaitEachGesture
                    }

                    val isLeftHandle = touchTarget == TrimTrackTouchTarget.LEFT_HANDLE
                    val startTouchX = downX
                    val touchSlopPx = viewConfiguration.touchSlop
                    var didExceedSlop = false
                    var lastInUs = startInUs
                    var lastOutUs = startOutUs
                    activeHandle = if (isLeftHandle) -1 else 1

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }

                            val dx = change.position.x - startTouchX
                            if (!didExceedSlop) {
                                if (abs(dx) < touchSlopPx) {
                                    continue
                                }
                                didExceedSlop = true
                            }

                            val dragMaxUs = maxOf(1L, currentMaxSourceUs)
                            val minDurUs = currentMinDurationUs.coerceIn(0L, dragMaxUs)
                            val maxSpan = currentMaxSpanUs.coerceIn(minDurUs, dragMaxUs)
                            val deltaUs = ((dx / trackW).toDouble() * dragMaxUs).roundToLong()

                            if (isLeftHandle) {
                                val minAllowedIn = maxOf(0L, startOutUs - maxSpan)
                                val maxAllowedIn = maxOf(minAllowedIn, startOutUs - minDurUs)
                                val newIn = (startInUs + deltaUs).coerceIn(minAllowedIn, maxAllowedIn)
                                if (newIn != lastInUs) {
                                    lastInUs = newIn
                                    currentOnTrimChange(newIn, startOutUs, true)
                                }
                            } else {
                                val minAllowedOut = minOf(dragMaxUs, startInUs + minDurUs)
                                val maxAllowedOut = minOf(dragMaxUs, startInUs + maxSpan)
                                val newOut = (startOutUs + deltaUs).coerceIn(minAllowedOut, maxOf(minAllowedOut, maxAllowedOut))
                                if (newOut != lastOutUs) {
                                    lastOutUs = newOut
                                    currentOnTrimChange(startInUs, newOut, false)
                                }
                            }
                            change.consume()
                        }
                    } finally {
                        activeHandle = 0
                        if (didExceedSlop) {
                            currentOnDragEnd()
                        }
                    }
                }
            }
    ) {
        // Read thumbnailVersion inside draw scope so newly decoded tiles invalidate Canvas cleanly
        val _thumbRev = thumbnailVersion
        val safeMaxUs = maxOf(1L, maxSourceUs)
        val trackMarginPx = trackMarginDp.toPx()
        val trackW = maxOf(1f, size.width - 2f * trackMarginPx)
        val trackH = trackHeightDp.toPx()
        val trackTop = (size.height - trackH) / 2f
        val trackBottom = trackTop + trackH
        val trackLeft = trackMarginPx
        val trackRight = trackLeft + trackW

        val sLeftX = trackLeft + ((tempInUs.toDouble() / safeMaxUs) * trackW).toFloat().coerceIn(0f, trackW)
        val sRightX = trackLeft + ((tempOutUs.toDouble() / safeMaxUs) * trackW).toFloat().coerceIn(0f, trackW)

        trackOutlinePath.reset()
        trackOutlinePath.addRoundRect(
            androidx.compose.ui.geometry.RoundRect(
                left = trackLeft,
                top = trackTop,
                right = trackRight,
                bottom = trackBottom,
                cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
            )
        )

        clipPath(trackOutlinePath) {
            drawRect(
                color = Color(0xFF1F2937),
                topLeft = Offset(trackLeft, trackTop),
                size = Size(trackW, trackH)
            )

            var drewAnyThumbnail = false
            if (filmstripSlots.isNotEmpty() && _thumbRev >= 0) {
                val count = filmstripSlots.size
                val tileW = trackW / count.toFloat()
                val dstTopInt = trackTop.roundToInt()
                val dstHeightInt = maxOf(1, ceil(trackH.toDouble()).toInt())
                for (i in 0 until count) {
                    val slot = filmstripSlots[i]
                    val bmp = resolveThumbnail(slot.path, slot.sourceTimeUs)
                    val dstLeft = trackLeft + i * tileW
                    val dstLeftInt = dstLeft.roundToInt()
                    val dstRightInt = (trackLeft + (i + 1) * tileW).roundToInt()
                    val dstWidthInt = maxOf(1, dstRightInt - dstLeftInt)

                    if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                        drewAnyThumbnail = true
                        val bmpW = bmp.width
                        val bmpH = bmp.height
                        val dstAspect = dstWidthInt.toFloat() / dstHeightInt.toFloat()
                        val bmpAspect = bmpW.toFloat() / bmpH.toFloat()
                        val srcW: Int
                        val srcH: Int
                        val srcX: Int
                        val srcY: Int
                        if (bmpAspect > dstAspect) {
                            srcH = bmpH
                            srcW = (bmpH * dstAspect).roundToInt().coerceIn(1, bmpW)
                            srcX = ((bmpW - srcW) / 2).coerceAtLeast(0)
                            srcY = 0
                        } else {
                            srcW = bmpW
                            srcH = (bmpW / dstAspect).roundToInt().coerceIn(1, bmpH)
                            srcX = 0
                            srcY = ((bmpH - srcH) / 2).coerceAtLeast(0)
                        }
                        drawImage(
                            image = bmp,
                            srcOffset = IntOffset(srcX, srcY),
                            srcSize = IntSize(srcW, srcH),
                            dstOffset = IntOffset(dstLeftInt, dstTopInt),
                            dstSize = IntSize(dstWidthInt, dstHeightInt)
                        )
                    } else {
                        drawRect(
                            color = if (i % 2 == 0) Color(0xFF283546) else Color(0xFF222E3D),
                            topLeft = Offset(dstLeft, trackTop),
                            size = Size(tileW + 0.5f, trackH)
                        )
                    }
                }
            }

            if (!drewAnyThumbnail) {
                val cellW = 44f * density
                var cx = trackLeft + cellW
                while (cx < trackRight) {
                    drawLine(
                        color = Color(0x2EFFFFFF),
                        start = Offset(cx, trackTop),
                        end = Offset(cx, trackBottom),
                        strokeWidth = 1f * density
                    )
                    cx += cellW
                }
            }

            if (isGlobal && junctionTicksUs.isNotEmpty()) {
                for (tickUs in junctionTicksUs) {
                    val tickX = trackLeft + ((tickUs.toDouble() / safeMaxUs) * (trackRight - trackLeft)).toFloat()
                    drawLine(
                        color = Color(0xAAFFFFFF),
                        start = Offset(tickX, trackTop + 4f * density),
                        end = Offset(tickX, trackBottom - 4f * density),
                        strokeWidth = 1.5f * density
                    )
                }
            }

            if (sLeftX > trackLeft) {
                drawRect(
                    color = Color(0xB3000000),
                    topLeft = Offset(trackLeft, trackTop),
                    size = Size(sLeftX - trackLeft, trackH)
                )
            }

            if (sRightX < trackRight) {
                drawRect(
                    color = Color(0xB3000000),
                    topLeft = Offset(sRightX, trackTop),
                    size = Size(trackRight - sRightX, trackH)
                )
            }
        }

        val halfStroke = whiteSelectionStroke.width / 2f
        val bLeft = sLeftX + halfStroke
        val bRight = maxOf(bLeft, sRightX - halfStroke)
        val bTop = trackTop + halfStroke
        val bBottom = trackBottom - halfStroke
        val bRadius = maxOf(0f, cornerRadiusPx - halfStroke)

        drawRoundRect(
            color = Color.White,
            topLeft = Offset(bLeft, bTop),
            size = Size(bRight - bLeft, bBottom - bTop),
            cornerRadius = CornerRadius(bRadius, bRadius),
            style = whiteSelectionStroke
        )

        val activePlayheadUs = previewPlayheadUsProvider()
        if (activePlayheadUs != null) {
            val playX = (trackLeft + ((activePlayheadUs.toDouble() / safeMaxUs) * trackW).toFloat())
                .coerceIn(sLeftX, maxOf(sLeftX, sRightX))
            val playTop = maxOf(2f * density, trackTop - 3f * density)
            val playBottom = minOf(size.height - 2f * density, trackBottom + 3f * density)
            drawLine(
                color = Color(0x99000000),
                start = Offset(playX, playTop),
                end = Offset(playX, playBottom),
                strokeWidth = 4f * density,
                cap = StrokeCap.Round
            )
            drawLine(
                color = Color.White,
                start = Offset(playX, playTop),
                end = Offset(playX, playBottom),
                strokeWidth = 2f * density,
                cap = StrokeCap.Round
            )
        }

        val clipCenterY = (trackTop + trackBottom) / 2f
        val handleTop = clipCenterY - handleHeightPx / 2f
        val handleBottom = clipCenterY + handleHeightPx / 2f
        val r = minOf(handleCornerRadiusPx, handleWidthPx / 2f, (handleBottom - handleTop) / 2f)

        val leftHandleColor = if (lockLeftHandle) Color(0x99FFFFFF) else Color.White
        val rightHandleColor = Color.White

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
        drawPath(path = leftHandlePath, color = leftHandleColor)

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
        drawPath(path = rightHandlePath, color = rightHandleColor)

        val leftChevronColor = Color(0xFF141414)
        val rightChevronColor = Color(0xFF141414)

        val leftHandleCenterX = sLeftX - (handleWidthPx / 2f)
        leftChevronPath.reset()
        leftChevronPath.moveTo(leftHandleCenterX + chevronHalfWPx, clipCenterY - chevronHalfHPx)
        leftChevronPath.lineTo(leftHandleCenterX - chevronHalfWPx, clipCenterY)
        leftChevronPath.lineTo(leftHandleCenterX + chevronHalfWPx, clipCenterY + chevronHalfHPx)
        drawPath(path = leftChevronPath, color = leftChevronColor, style = chevronStroke)

        val rightHandleCenterX = sRightX + (handleWidthPx / 2f)
        rightChevronPath.reset()
        rightChevronPath.moveTo(rightHandleCenterX - chevronHalfWPx, clipCenterY - chevronHalfHPx)
        rightChevronPath.lineTo(rightHandleCenterX + chevronHalfWPx, clipCenterY)
        rightChevronPath.lineTo(rightHandleCenterX - chevronHalfWPx, clipCenterY + chevronHalfHPx)
        drawPath(path = rightChevronPath, color = rightChevronColor, style = chevronStroke)
    }
}
