package com.flowcut.app.editor

import com.flowcut.app.engine.AnimatedTransformEvaluator
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.ui.timeline.TimelineFocusState
import kotlin.math.abs

/**
 * Pure, deterministic keyframe operations shared by EditorViewModel, EditorScreen, and TimelineCanvas.
 */
object KeyframeOps {
    const val MATCH_TOLERANCE_US: Long = 50_000L

    private fun isVisualKeyframeable(type: LayerType): Boolean =
        type == LayerType.VIDEO ||
            type == LayerType.IMAGE ||
            type == LayerType.TEXT ||
            type == LayerType.STICKER ||
            type == LayerType.MOSAIC

    fun findClosestIndex(
        keyframes: List<OverlayKeyframe>,
        localOffsetUs: Long,
        toleranceUs: Long = MATCH_TOLERANCE_US
    ): Int {
        if (keyframes.isEmpty()) return -1
        var bestIdx = -1
        var bestDist = Long.MAX_VALUE
        for (i in keyframes.indices) {
            val dist = abs(keyframes[i].offsetUs - localOffsetUs)
            if (dist <= toleranceUs && dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    fun computeVisibleSeekUs(item: OverlayItem, localOffsetUs: Long): Long {
        val clampedOff = localOffsetUs.coerceIn(0L, item.durationUs)
        val rawUs = item.startUs + clampedOff
        val maxVisibleUs = (item.endUs - 1_000L).coerceAtLeast(item.startUs)
        return rawUs.coerceIn(item.startUs, maxVisibleUs)
    }

    fun resolveTargetOverlayIndex(
        items: List<OverlayItem>,
        explicitId: String?,
        playheadUs: Long
    ): Int {
        if (explicitId != null) {
            val idx = items.indexOfFirst { it.id == explicitId && isVisualKeyframeable(it.type) }
            if (idx >= 0) return idx
        }
        var bestIdx = -1
        var bestZ = Int.MIN_VALUE
        for (i in items.indices) {
            val it = items[i]
            if (isVisualKeyframeable(it.type) && playheadUs in it.startUs..it.endUs && it.zIndex >= bestZ) {
                bestZ = it.zIndex
                bestIdx = i
            }
        }
        return bestIdx
    }

    fun focusModeForVisualOverlay(
        item: OverlayItem,
        fallback: TimelineFocusState
    ): TimelineFocusState = when (item.type) {
        LayerType.VIDEO, LayerType.IMAGE -> TimelineFocusState.S2_PIP_ITEM(item.id)
        LayerType.STICKER, LayerType.MOSAIC -> TimelineFocusState.S3_STICKER_ITEM(item.id)
        LayerType.TEXT -> TimelineFocusState.S4_TEXT_ITEM(item.id)
        else -> fallback
    }

    fun evaluateWithoutTransientAnimations(
        animEvaluator: AnimatedTransformEvaluator,
        item: OverlayItem,
        timeUs: Long
    ): ClipTransform {
        val stripped = if (item.animInType == 0 && item.animOutType == 0 && item.animLoopType == 0) {
            item
        } else {
            item.copy(animInType = 0, animOutType = 0, animLoopType = 0)
        }
        return animEvaluator.evaluate(stripped, timeUs).copy()
    }

    fun addOrUpdateAtPlayhead(
        item: OverlayItem,
        playheadUs: Long,
        animEvaluator: AnimatedTransformEvaluator
    ): OverlayItem {
        val localUs = (playheadUs - item.startUs).coerceIn(0L, item.durationUs)
        val evaluated = evaluateWithoutTransientAnimations(animEvaluator, item, item.startUs + localUs)
        val newKf = OverlayKeyframe(
            offsetUs = localUs,
            panX = evaluated.panX,
            panY = evaluated.panY,
            scale = evaluated.scale,
            rotationDeg = evaluated.rotationDeg,
            opacity = evaluated.opacity
        )
        val list = item.keyframes.toMutableList()
        val matchIdx = findClosestIndex(list, localUs)
        if (matchIdx >= 0) {
            list[matchIdx] = newKf
        } else {
            list.add(newKf)
        }
        list.sortBy { it.offsetUs }
        return item.copy(keyframes = list)
    }

    fun removeAtPlayhead(item: OverlayItem, playheadUs: Long): OverlayItem? {
        if (item.keyframes.isEmpty()) return null
        val localUs = (playheadUs - item.startUs).coerceIn(0L, item.durationUs)
        val matchIdx = findClosestIndex(item.keyframes, localUs)
        if (matchIdx < 0) return null
        val next = item.keyframes.toMutableList().apply { removeAt(matchIdx) }
        return item.copy(keyframes = next)
    }

    fun buildMovedList(
        anchorList: List<OverlayKeyframe>,
        anchorIndex: Int,
        newOffsetUs: Long,
        durationUs: Long
    ): List<OverlayKeyframe> {
        if (anchorIndex !in anchorList.indices) return anchorList
        val clamped = newOffsetUs.coerceIn(0L, durationUs.coerceAtLeast(0L))
        val updated = anchorList.toMutableList()
        updated[anchorIndex] = updated[anchorIndex].copy(offsetUs = clamped)
        updated.sortBy { it.offsetUs }
        return updated
    }

    fun applyTransformForEdit(
        item: OverlayItem,
        transform: ClipTransform,
        playheadUs: Long?
    ): OverlayItem {
        if (item.keyframes.isEmpty() || playheadUs == null) {
            return item.copy(transform = transform)
        }
        val localUs = (playheadUs - item.startUs).coerceIn(0L, item.durationUs)
        val updatedKf = OverlayKeyframe(
            offsetUs = localUs,
            panX = transform.panX,
            panY = transform.panY,
            scale = transform.scale,
            rotationDeg = transform.rotationDeg,
            opacity = transform.opacity
        )
        val list = item.keyframes.toMutableList()
        val matchIdx = findClosestIndex(list, localUs)
        if (matchIdx >= 0) {
            list[matchIdx] = updatedKf.copy(offsetUs = list[matchIdx].offsetUs)
        } else {
            list.add(updatedKf)
            list.sortBy { it.offsetUs }
        }
        return item.copy(
            transform = item.transform.copy(
                isFlippedH = transform.isFlippedH,
                cropAspectMode = transform.cropAspectMode,
                customCropEnabled = transform.customCropEnabled,
                cropLeft = transform.cropLeft,
                cropTop = transform.cropTop,
                cropRight = transform.cropRight,
                cropBottom = transform.cropBottom
            ),
            keyframes = list
        )
    }

    fun withUpdatedOpacity(
        item: OverlayItem,
        opacity: Float,
        playheadUs: Long?,
        animEvaluator: AnimatedTransformEvaluator
    ): OverlayItem {
        val clamped = opacity.coerceIn(0f, 1f)
        if (item.keyframes.isEmpty() || playheadUs == null) {
            return item.copy(transform = item.transform.copy(opacity = clamped))
        }
        val localUs = (playheadUs - item.startUs).coerceIn(0L, item.durationUs)
        val eval = evaluateWithoutTransientAnimations(animEvaluator, item, item.startUs + localUs)
        return applyTransformForEdit(item, eval.copy(opacity = clamped), playheadUs)
    }

    fun computeNextRotation(
        item: OverlayItem,
        playheadUs: Long?,
        animEvaluator: AnimatedTransformEvaluator
    ): Pair<OverlayItem, ClipTransform> {
        val hasKeyframes = item.keyframes.isNotEmpty() && playheadUs != null
        val currentTransform = if (hasKeyframes) {
            val clampedUs = playheadUs!!.coerceIn(item.startUs, item.endUs)
            evaluateWithoutTransientAnimations(animEvaluator, item, clampedUs)
        } else {
            item.transform
        }
        val nextDeg = if (hasKeyframes) {
            (Math.round(currentTransform.rotationDeg / 90.0) * 90 + 90).toFloat()
        } else {
            (((Math.round(currentTransform.rotationDeg / 90.0) * 90 + 90) % 360 + 360) % 360).toFloat()
        }
        val nextTransform = currentTransform.copy(rotationDeg = nextDeg)
        val updatedItem = applyTransformForEdit(item, nextTransform, playheadUs)
        return updatedItem to nextTransform
    }

    fun shiftForTrim(
        baseKeyframes: List<OverlayKeyframe>,
        deltaStartUs: Long,
        newDurationUs: Long,
        animEvaluator: AnimatedTransformEvaluator
    ): List<OverlayKeyframe> {
        if (baseKeyframes.isEmpty()) return emptyList()
        val safeDur = newDurationUs.coerceAtLeast(0L)
        val endSourceUs = deltaStartUs + safeDur
        val sortedBase = baseKeyframes.sortedBy { it.offsetUs }
        val kept = sortedBase
            .map { kf -> kf.copy(offsetUs = kf.offsetUs - deltaStartUs) }
            .filter { it.offsetUs in 0L..safeDur }
            .toMutableList()

        val spanEndUs = maxOf(sortedBase.last().offsetUs, endSourceUs, 1L)
        val synthetic = OverlayItem(
            id = "",
            type = LayerType.TEXT,
            startUs = 0L,
            endUs = spanEndUs,
            laneIndex = 0,
            zIndex = 0,
            keyframes = sortedBase
        )

        val straddlesStart = sortedBase.first().offsetUs < deltaStartUs && sortedBase.last().offsetUs > deltaStartUs
        if (straddlesStart && findClosestIndex(kept, 0L, 1_000L) < 0) {
            val evalStart = evaluateWithoutTransientAnimations(animEvaluator, synthetic, deltaStartUs)
            kept.add(
                OverlayKeyframe(
                    offsetUs = 0L,
                    panX = evalStart.panX,
                    panY = evalStart.panY,
                    scale = evalStart.scale,
                    rotationDeg = evalStart.rotationDeg,
                    opacity = evalStart.opacity
                )
            )
        }

        val straddlesEnd = sortedBase.first().offsetUs < endSourceUs && sortedBase.last().offsetUs > endSourceUs
        if (straddlesEnd && findClosestIndex(kept, safeDur, 1_000L) < 0) {
            val evalEnd = evaluateWithoutTransientAnimations(animEvaluator, synthetic, endSourceUs)
            kept.add(
                OverlayKeyframe(
                    offsetUs = safeDur,
                    panX = evalEnd.panX,
                    panY = evalEnd.panY,
                    scale = evalEnd.scale,
                    rotationDeg = evalEnd.rotationDeg,
                    opacity = evalEnd.opacity
                )
            )
        }

        kept.sortBy { it.offsetUs }
        return kept
    }

    fun splitKeyframes(
        item: OverlayItem,
        splitOffsetUs: Long,
        playheadUs: Long,
        animEvaluator: AnimatedTransformEvaluator
    ): Pair<List<OverlayKeyframe>, List<OverlayKeyframe>> {
        if (item.keyframes.isEmpty()) return emptyList<OverlayKeyframe>() to emptyList()
        val splitEval = evaluateWithoutTransientAnimations(animEvaluator, item, playheadUs)
        val left = item.keyframes
            .filter { it.offsetUs <= splitOffsetUs }
            .toMutableList()
        val right = item.keyframes
            .filter { it.offsetUs >= splitOffsetUs }
            .map { it.copy(offsetUs = (it.offsetUs - splitOffsetUs).coerceAtLeast(0L)) }
            .toMutableList()

        if (left.isNotEmpty() && findClosestIndex(left, splitOffsetUs, 1_000L) < 0) {
            left.add(
                OverlayKeyframe(
                    offsetUs = splitOffsetUs,
                    panX = splitEval.panX,
                    panY = splitEval.panY,
                    scale = splitEval.scale,
                    rotationDeg = splitEval.rotationDeg,
                    opacity = splitEval.opacity
                )
            )
            left.sortBy { it.offsetUs }
        }
        if (right.isNotEmpty() && findClosestIndex(right, 0L, 1_000L) < 0) {
            right.add(
                0,
                OverlayKeyframe(
                    offsetUs = 0L,
                    panX = splitEval.panX,
                    panY = splitEval.panY,
                    scale = splitEval.scale,
                    rotationDeg = splitEval.rotationDeg,
                    opacity = splitEval.opacity
                )
            )
        }
        return left to right
    }

    // ---- Main-Clip Keyframe Operations (Feature Batch 1) ----

    /**
     * Evaluates a main clip's effective [ClipTransform] at [localUs] given its base transform and
     * sorted [keyframes] (using the exact same linear interpolation as C++ `NativeKeyframeEvaluator`).
     */
    fun evaluateMainClipTransform(
        baseTransform: ClipTransform,
        keyframes: List<OverlayKeyframe>,
        localUs: Long,
        clipDurationUs: Long,
        animEvaluator: AnimatedTransformEvaluator
    ): ClipTransform {
        if (keyframes.isEmpty()) return baseTransform.copy()
        val safeDur = clipDurationUs.coerceAtLeast(1L)
        val clampedLocal = localUs.coerceIn(0L, safeDur)
        val synthetic = OverlayItem(
            id = "",
            type = LayerType.VIDEO,
            startUs = 0L,
            endUs = safeDur,
            laneIndex = 0,
            zIndex = 0,
            transform = baseTransform,
            keyframes = keyframes
        )
        return evaluateWithoutTransientAnimations(animEvaluator, synthetic, clampedLocal)
    }

    /**
     * Adds or updates a main-clip keyframe at [localUs] within `[0, clipDurationUs]`, sampling the
     * currently evaluated transform when creating a new keyframe so playback stays seamless.
     */
    fun addOrUpdateMainClipKeyframe(
        baseTransform: ClipTransform,
        keyframes: List<OverlayKeyframe>,
        localUs: Long,
        clipDurationUs: Long,
        animEvaluator: AnimatedTransformEvaluator
    ): List<OverlayKeyframe> {
        val safeDur = clipDurationUs.coerceAtLeast(1L)
        val clampedLocal = localUs.coerceIn(0L, safeDur)
        val evaluated = evaluateMainClipTransform(baseTransform, keyframes, clampedLocal, safeDur, animEvaluator)
        val newKf = OverlayKeyframe(
            offsetUs = clampedLocal,
            panX = evaluated.panX,
            panY = evaluated.panY,
            scale = evaluated.scale,
            rotationDeg = evaluated.rotationDeg,
            opacity = evaluated.opacity
        )
        val list = keyframes.toMutableList()
        val matchIdx = findClosestIndex(list, clampedLocal)
        if (matchIdx >= 0) {
            list[matchIdx] = newKf
        } else {
            list.add(newKf)
        }
        list.sortBy { it.offsetUs }
        return list
    }

    /**
     * Removes the main-clip keyframe within [MATCH_TOLERANCE_US] of [localUs], or returns null if none matches.
     */
    fun removeMainClipKeyframe(
        keyframes: List<OverlayKeyframe>,
        localUs: Long,
        clipDurationUs: Long
    ): List<OverlayKeyframe>? {
        if (keyframes.isEmpty()) return null
        val clampedLocal = localUs.coerceIn(0L, clipDurationUs.coerceAtLeast(0L))
        val matchIdx = findClosestIndex(keyframes, clampedLocal)
        if (matchIdx < 0) return null
        return keyframes.toMutableList().apply { removeAt(matchIdx) }
    }

    /**
     * Applies a transform edit to a main clip: when [keyframes] is non-empty and [localUs] is provided,
     * auto-updates or inserts a keyframe at [localUs] while preserving non-keyframed base fields
     * (flip, crop) on the returned base [ClipTransform].
     */
    fun applyMainClipTransformForEdit(
        baseTransform: ClipTransform,
        keyframes: List<OverlayKeyframe>,
        editedTransform: ClipTransform,
        localUs: Long?,
        clipDurationUs: Long
    ): Pair<ClipTransform, List<OverlayKeyframe>> {
        if (keyframes.isEmpty() || localUs == null) {
            return editedTransform to keyframes
        }
        val clampedLocal = localUs.coerceIn(0L, clipDurationUs.coerceAtLeast(0L))
        val updatedKf = OverlayKeyframe(
            offsetUs = clampedLocal,
            panX = editedTransform.panX,
            panY = editedTransform.panY,
            scale = editedTransform.scale,
            rotationDeg = editedTransform.rotationDeg,
            opacity = editedTransform.opacity
        )
        val list = keyframes.toMutableList()
        val matchIdx = findClosestIndex(list, clampedLocal)
        if (matchIdx >= 0) {
            list[matchIdx] = updatedKf.copy(offsetUs = list[matchIdx].offsetUs)
        } else {
            list.add(updatedKf)
            list.sortBy { it.offsetUs }
        }
        val updatedBase = baseTransform.copy(
            isFlippedH = editedTransform.isFlippedH,
            cropAspectMode = editedTransform.cropAspectMode,
            customCropEnabled = editedTransform.customCropEnabled,
            cropLeft = editedTransform.cropLeft,
            cropTop = editedTransform.cropTop,
            cropRight = editedTransform.cropRight,
            cropBottom = editedTransform.cropBottom
        )
        return updatedBase to list
    }

    /**
     * Splits main-clip keyframes cleanly at [splitOffsetUs] into left and right keyframe lists
     * with exact evaluated boundary keyframes so motion continuity across the cut is preserved.
     */
    fun splitMainClipKeyframes(
        baseTransform: ClipTransform,
        keyframes: List<OverlayKeyframe>,
        splitOffsetUs: Long,
        clipDurationUs: Long,
        animEvaluator: AnimatedTransformEvaluator
    ): Pair<List<OverlayKeyframe>, List<OverlayKeyframe>> {
        if (keyframes.isEmpty()) return emptyList<OverlayKeyframe>() to emptyList()
        val safeDur = clipDurationUs.coerceAtLeast(1L)
        val clampedSplit = splitOffsetUs.coerceIn(0L, safeDur)
        val synthetic = OverlayItem(
            id = "",
            type = LayerType.VIDEO,
            startUs = 0L,
            endUs = safeDur,
            laneIndex = 0,
            zIndex = 0,
            transform = baseTransform,
            keyframes = keyframes
        )
        return splitKeyframes(synthetic, clampedSplit, clampedSplit, animEvaluator)
    }

    /**
     * Finds the previous keyframe offset strictly before `localUs - toleranceUs`, or null if none.
     */
    fun findPrevKeyframeOffsetUs(
        keyframes: List<OverlayKeyframe>,
        localUs: Long,
        toleranceUs: Long = 10_000L
    ): Long? {
        var best: Long? = null
        for (kf in keyframes) {
            if (kf.offsetUs < localUs - toleranceUs) {
                if (best == null || kf.offsetUs > best) {
                    best = kf.offsetUs
                }
            }
        }
        return best
    }

    /**
     * Finds the next keyframe offset strictly after `localUs + toleranceUs`, or null if none.
     */
    fun findNextKeyframeOffsetUs(
        keyframes: List<OverlayKeyframe>,
        localUs: Long,
        toleranceUs: Long = 10_000L
    ): Long? {
        var best: Long? = null
        for (kf in keyframes) {
            if (kf.offsetUs > localUs + toleranceUs) {
                if (best == null || kf.offsetUs < best) {
                    best = kf.offsetUs
                }
            }
        }
        return best
    }
}
