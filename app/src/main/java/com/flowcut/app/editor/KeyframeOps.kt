package com.flowcut.app.editor

import com.flowcut.app.engine.AnimatedTransformEvaluator
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.ui.timeline.TimelineFocusState
import kotlin.math.abs

/**
 * Pure, side-effect-free keyframe operations shared by [EditorViewModel], UI widgets, and unit tests.
 */
internal object KeyframeOps {

    const val MATCH_TOLERANCE_US: Long = 50_000L

    fun isVisualOverlayType(type: LayerType): Boolean =
        type == LayerType.TEXT ||
            type == LayerType.STICKER ||
            type == LayerType.MOSAIC ||
            type == LayerType.IMAGE ||
            type == LayerType.VIDEO

    fun focusModeForVisualOverlay(item: OverlayItem, fallback: TimelineFocusState): TimelineFocusState =
        when (item.type) {
            LayerType.VIDEO, LayerType.IMAGE -> TimelineFocusState.S2_PIP_ITEM(item.id)
            LayerType.TEXT -> TimelineFocusState.S4_TEXT_ITEM(item.id)
            LayerType.STICKER, LayerType.MOSAIC -> TimelineFocusState.S3_STICKER_ITEM(item.id)
            else -> fallback
        }

    fun evaluateWithoutTransientAnimations(
        evaluator: AnimatedTransformEvaluator,
        item: OverlayItem,
        playheadUs: Long
    ): ClipTransform = evaluator.evaluate(
        item.copy(animInType = 0, animOutType = 0, animLoopType = 0),
        playheadUs
    ).copy()

    /**
     * Returns the index of the single closest keyframe within [toleranceUs] of [localUs], or -1.
     */
    fun findClosestIndex(
        keyframes: List<OverlayKeyframe>,
        localUs: Long,
        toleranceUs: Long = MATCH_TOLERANCE_US
    ): Int {
        var bestIdx = -1
        var bestDist = Long.MAX_VALUE
        for (i in keyframes.indices) {
            val dist = abs(keyframes[i].offsetUs - localUs)
            if (dist <= toleranceUs && dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    /**
     * Updates the single closest keyframe within [MATCH_TOLERANCE_US] (preserving its timestamp),
     * or inserts a new keyframe at [localUs] and returns a sorted list.
     */
    fun upsertTransform(
        item: OverlayItem,
        localUs: Long,
        transform: ClipTransform
    ): List<OverlayKeyframe> {
        val clampedLocalUs = localUs.coerceIn(0L, item.durationUs)
        val matchIdx = findClosestIndex(item.keyframes, clampedLocalUs)
        val updated = item.keyframes.toMutableList()
        if (matchIdx >= 0) {
            val matched = updated[matchIdx]
            updated[matchIdx] = OverlayKeyframe(
                offsetUs = matched.offsetUs,
                panX = transform.panX,
                panY = transform.panY,
                scale = transform.scale,
                rotationDeg = transform.rotationDeg,
                opacity = transform.opacity
            )
        } else {
            updated.add(
                OverlayKeyframe(
                    offsetUs = clampedLocalUs,
                    panX = transform.panX,
                    panY = transform.panY,
                    scale = transform.scale,
                    rotationDeg = transform.rotationDeg,
                    opacity = transform.opacity
                )
            )
            updated.sortBy { it.offsetUs }
        }
        return updated
    }

    fun resolveTargetOverlayIndex(
        items: List<OverlayItem>,
        explicitId: String?,
        playheadUs: Long
    ): Int {
        if (explicitId != null) {
            for (i in items.indices) {
                val item = items[i]
                if (item.id == explicitId && isVisualOverlayType(item.type)) {
                    return i
                }
            }
        }
        var topIdx = -1
        var topZ = Int.MIN_VALUE
        for (i in items.indices) {
            val item = items[i]
            if (isVisualOverlayType(item.type) && playheadUs in item.startUs..item.endUs) {
                if (topIdx < 0 || item.zIndex >= topZ) {
                    topIdx = i
                    topZ = item.zIndex
                }
            }
        }
        return topIdx
    }

    fun addOrUpdateAtPlayhead(
        item: OverlayItem,
        playheadUs: Long,
        evaluator: AnimatedTransformEvaluator
    ): OverlayItem {
        val effectivePlayheadUs = playheadUs.coerceIn(item.startUs, item.endUs)
        val localUs = (effectivePlayheadUs - item.startUs).coerceIn(0L, item.durationUs)
        val effTransform = evaluateWithoutTransientAnimations(evaluator, item, effectivePlayheadUs)
        return item.copy(keyframes = upsertTransform(item, localUs, effTransform))
    }

    fun removeAtPlayhead(item: OverlayItem, playheadUs: Long): OverlayItem? {
        if (item.keyframes.isEmpty()) return null
        val effectivePlayheadUs = playheadUs.coerceIn(item.startUs, item.endUs)
        val localUs = (effectivePlayheadUs - item.startUs).coerceIn(0L, item.durationUs)
        val matchIdx = findClosestIndex(item.keyframes, localUs)
        if (matchIdx < 0) return null
        val updated = item.keyframes.toMutableList().apply { removeAt(matchIdx) }
        return item.copy(keyframes = updated)
    }

    fun applyTransformForEdit(
        item: OverlayItem,
        transform: ClipTransform,
        playheadUs: Long?
    ): OverlayItem {
        if (item.keyframes.isNotEmpty() && playheadUs != null && playheadUs in item.startUs..item.endUs) {
            return item.copy(keyframes = upsertTransform(item, playheadUs - item.startUs, transform))
        }
        return item.copy(transform = transform)
    }

    fun withUpdatedOpacity(
        item: OverlayItem,
        opacity: Float,
        playheadUs: Long?,
        evaluator: AnimatedTransformEvaluator
    ): OverlayItem {
        val clamped = opacity.coerceIn(0f, 1f)
        if (item.keyframes.isNotEmpty() && playheadUs != null && playheadUs in item.startUs..item.endUs) {
            val currentTf = evaluateWithoutTransientAnimations(evaluator, item, playheadUs)
            val updatedKfs = upsertTransform(item, playheadUs - item.startUs, currentTf.copy(opacity = clamped))
            return item.copy(keyframes = updatedKfs)
        }
        return item.copy(transform = item.transform.copy(opacity = clamped))
    }

    fun computeNextRotation(
        item: OverlayItem,
        playheadUs: Long?,
        evaluator: AnimatedTransformEvaluator
    ): Pair<OverlayItem, ClipTransform> {
        val hasActiveKf = item.keyframes.isNotEmpty() && playheadUs != null && playheadUs in item.startUs..item.endUs
        val current = if (hasActiveKf) {
            evaluateWithoutTransientAnimations(evaluator, item, playheadUs!!)
        } else {
            item.transform
        }
        val rawNextDeg = Math.round(current.rotationDeg / 90.0) * 90 + 90
        val nextDeg = if (hasActiveKf) rawNextDeg.toFloat() else ((rawNextDeg % 360 + 360) % 360).toFloat()
        val newTransform = current.copy(rotationDeg = nextDeg)
        return applyTransformForEdit(item, newTransform, playheadUs) to newTransform
    }

    fun buildMovedList(
        anchorList: List<OverlayKeyframe>,
        anchorIndex: Int,
        newOffsetUs: Long,
        durationUs: Long
    ): List<OverlayKeyframe> {
        if (anchorIndex !in anchorList.indices) return anchorList
        val clampedOffset = newOffsetUs.coerceIn(0L, durationUs)
        val updated = anchorList.toMutableList()
        updated[anchorIndex] = updated[anchorIndex].copy(offsetUs = clampedOffset)
        updated.sortBy { it.offsetUs }
        return updated
    }

    fun shiftForTrim(
        baseKeyframes: List<OverlayKeyframe>,
        deltaStartUs: Long,
        newDurationUs: Long,
        evaluator: AnimatedTransformEvaluator
    ): List<OverlayKeyframe> {
        if (baseKeyframes.isEmpty()) return baseKeyframes
        val sortedBase = baseKeyframes.sortedBy { it.offsetUs }
        val result = sortedBase.mapNotNull { kf ->
            val newOffset = kf.offsetUs - deltaStartUs
            if (newOffset in 0L..newDurationUs) kf.copy(offsetUs = newOffset) else null
        }.toMutableList()

        // Interpolate boundary keyframes when trimming inward across spanning keyframes
        // so the trimmed edge retains the intermediate transform/opacity at that cut.
        if (sortedBase.size >= 2 && newDurationUs > 0L) {
            val cutLeftUs = deltaStartUs
            val cutRightUs = deltaStartUs + newDurationUs
            val evalEndUs = sortedBase.last().offsetUs.coerceAtLeast(cutRightUs).coerceAtLeast(1L)
            val evalItem = OverlayItem(
                id = "_trim_eval_",
                type = LayerType.TEXT,
                laneIndex = 0,
                zIndex = 0,
                startUs = 0L,
                endUs = evalEndUs,
                keyframes = sortedBase
            )
            if (sortedBase.first().offsetUs < cutLeftUs && sortedBase.last().offsetUs > cutLeftUs &&
                result.none { abs(it.offsetUs - 0L) <= 1_000L }
            ) {
                val leftTf = evaluateWithoutTransientAnimations(evaluator, evalItem, cutLeftUs)
                result.add(
                    OverlayKeyframe(
                        offsetUs = 0L,
                        panX = leftTf.panX,
                        panY = leftTf.panY,
                        scale = leftTf.scale,
                        rotationDeg = leftTf.rotationDeg,
                        opacity = leftTf.opacity
                    )
                )
            }
            if (sortedBase.first().offsetUs < cutRightUs && sortedBase.last().offsetUs > cutRightUs &&
                result.none { abs(it.offsetUs - newDurationUs) <= 1_000L }
            ) {
                val rightTf = evaluateWithoutTransientAnimations(evaluator, evalItem, cutRightUs)
                result.add(
                    OverlayKeyframe(
                        offsetUs = newDurationUs,
                        panX = rightTf.panX,
                        panY = rightTf.panY,
                        scale = rightTf.scale,
                        rotationDeg = rightTf.rotationDeg,
                        opacity = rightTf.opacity
                    )
                )
            }
            result.sortBy { it.offsetUs }
        }
        return result
    }

    fun splitKeyframes(
        item: OverlayItem,
        splitOffsetUs: Long,
        playheadUs: Long,
        evaluator: AnimatedTransformEvaluator
    ): Pair<List<OverlayKeyframe>, List<OverlayKeyframe>> {
        val sortedKeyframes = item.keyframes.sortedBy { it.offsetUs }
        val leftKeyframes = sortedKeyframes.filter { it.offsetUs <= splitOffsetUs }.toMutableList()
        val rightKeyframes = sortedKeyframes.filter { it.offsetUs >= splitOffsetUs }.map {
            it.copy(offsetUs = (it.offsetUs - splitOffsetUs).coerceAtLeast(0L))
        }.toMutableList()

        if (sortedKeyframes.size >= 2) {
            val firstKf = sortedKeyframes.first()
            val lastKf = sortedKeyframes.last()
            if (splitOffsetUs > firstKf.offsetUs && splitOffsetUs < lastKf.offsetUs) {
                val eff = evaluateWithoutTransientAnimations(evaluator, item, playheadUs)
                if (leftKeyframes.none { abs(it.offsetUs - splitOffsetUs) <= 1_000L }) {
                    leftKeyframes.add(
                        OverlayKeyframe(
                            offsetUs = splitOffsetUs,
                            panX = eff.panX,
                            panY = eff.panY,
                            scale = eff.scale,
                            rotationDeg = eff.rotationDeg,
                            opacity = eff.opacity
                        )
                    )
                }
                if (rightKeyframes.none { it.offsetUs <= 1_000L }) {
                    rightKeyframes.add(
                        0,
                        OverlayKeyframe(
                            offsetUs = 0L,
                            panX = eff.panX,
                            panY = eff.panY,
                            scale = eff.scale,
                            rotationDeg = eff.rotationDeg,
                            opacity = eff.opacity
                        )
                    )
                }
            }
        }
        leftKeyframes.sortBy { it.offsetUs }
        rightKeyframes.sortBy { it.offsetUs }
        return leftKeyframes to rightKeyframes
    }

    /**
     * Clamps a keyframe timestamp to the visible half-open [startUs, endUs) interval so Preview renders the layer.
     */
    fun computeVisibleSeekUs(item: OverlayItem, targetOffsetUs: Long): Long {
        val visibleMaxUs = (item.endUs - 1_000L).coerceAtLeast(item.startUs)
        return (item.startUs + targetOffsetUs).coerceIn(item.startUs, visibleMaxUs)
    }
}
