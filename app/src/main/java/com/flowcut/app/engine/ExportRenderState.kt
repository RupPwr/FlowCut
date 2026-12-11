package com.flowcut.app.engine

import com.flowcut.app.core.time.SpeedCurve
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Immutable point-in-time snapshot of all Editor visual & audio render state captured atomically
 * when starting an export.
 *
 * Eliminates split-brain desynchronization and background-thread races between live Editor state
 * (RenderStateStore / PreviewRenderer / EditorViewModel) and offline ExportEngine / ClipAudioContributor.
 */
data class ExportRenderState(
    val clipTransforms: Map<String, ClipTransform> = emptyMap(),
    val clipColorAdjusts: Map<String, ClipColorAdjust> = emptyMap(),
    val clipBackgrounds: Map<String, ClipBackground> = emptyMap(),
    val clipChromaKeys: Map<String, ClipChromaKey> = emptyMap(),
    val clipMasks: Map<String, ClipMask> = emptyMap(),
    val clipAnimations: Map<String, ClipAnimation> = emptyMap(),
    val clipSpeedCurves: Map<String, SpeedCurve> = emptyMap(),
    val clipKeyframes: Map<String, List<OverlayKeyframe>> = emptyMap(),
    val liveFilterOverrides: Map<String, ClipFilterState> = emptyMap(),
    val junctionTransitionTypes: Map<Int, Int> = emptyMap(),
    val clipVolumes: Map<String, Float> = emptyMap(),
    val clipAudioDsp: Map<String, AudioDspConfig> = emptyMap(),
    val clipVolumeKeyframes: Map<String, List<AudioVolumeKeyframe>> = emptyMap(),
    val isMainTrackMuted: Boolean = false,
    val layerPlan: CompiledLayerPlan = CompiledLayerPlan.EMPTY,
    val audioOverlays: List<OverlayItem> = emptyList()
) {
    fun getClipTransform(clipId: String?): ClipTransform {
        if (clipId == null) return ClipTransform.DEFAULT
        return clipTransforms[clipId] ?: ClipTransform.DEFAULT
    }

    fun getClipColorAdjust(clipId: String?): ClipColorAdjust {
        if (clipId == null) return ClipColorAdjust.DEFAULT
        return clipColorAdjusts[clipId] ?: ClipColorAdjust.DEFAULT
    }

    fun getClipBackground(clipId: String?): ClipBackground {
        if (clipId == null) return ClipBackground.DEFAULT
        return clipBackgrounds[clipId] ?: ClipBackground.DEFAULT
    }

    fun getClipChromaKey(clipId: String?): ClipChromaKey {
        if (clipId == null) return ClipChromaKey.DEFAULT
        return clipChromaKeys[clipId] ?: ClipChromaKey.DEFAULT
    }

    fun getClipMask(clipId: String?): ClipMask {
        if (clipId == null) return ClipMask.DEFAULT
        return clipMasks[clipId] ?: ClipMask.DEFAULT
    }

    fun getClipAnimation(clipId: String?): ClipAnimation {
        if (clipId == null) return ClipAnimation.DEFAULT
        return clipAnimations[clipId] ?: ClipAnimation.DEFAULT
    }

    fun getLiveFilterOverride(clipId: String?): ClipFilterState? {
        if (clipId == null || liveFilterOverrides.isEmpty()) return null
        return liveFilterOverrides[clipId]
    }

    fun getJunctionTransitionType(junctionIndex: Int): Int =
        junctionTransitionTypes[junctionIndex] ?: -1

    fun getClipVolume(clipId: String): Float =
        clipVolumes[clipId] ?: 1.0f

    fun getClipAudioDsp(clipId: String?): AudioDspConfig =
        if (clipId == null) AudioDspConfig.DEFAULT else clipAudioDsp[clipId] ?: AudioDspConfig.DEFAULT

    fun getClipVolumeKeyframes(clipId: String?): List<AudioVolumeKeyframe> =
        if (clipId == null) emptyList() else clipVolumeKeyframes[clipId] ?: emptyList()

    companion object {
        val EMPTY = ExportRenderState()

        /**
         * Captures an immutable defensive copy of all current maps and layer plans from [RenderStateStore].
         * Used as a backward-compatible default when callers do not supply an explicit state snapshot.
         */
        fun captureFromRenderStateStore(): ExportRenderState {
            val plan = RenderStateStore.currentLayerPlan
            val overlaysFromPlan = plan.items.filter {
                it.type == LayerType.AUDIO || (it.type == LayerType.VIDEO && (it.volume > 0.001f || it.volumeKeyframes.any { kf -> kf.volume > 0.001f }))
            }
            val audioOverlays = if (overlaysFromPlan.isNotEmpty()) {
                overlaysFromPlan
            } else {
                RenderStateStore.activeAudioOverlays.toList()
            }
            return ExportRenderState(
                clipTransforms = HashMap(RenderStateStore.clipTransforms),
                clipColorAdjusts = HashMap(RenderStateStore.clipColorAdjusts),
                clipBackgrounds = HashMap(RenderStateStore.clipBackgrounds),
                clipChromaKeys = HashMap(RenderStateStore.clipChromaKeys),
                clipMasks = HashMap(RenderStateStore.clipMasks),
                clipAnimations = HashMap(RenderStateStore.clipAnimations),
                clipSpeedCurves = HashMap(RenderStateStore.clipSpeedCurves),
                clipKeyframes = RenderStateStore.clipKeyframes.mapValuesTo(HashMap()) { (_, v) -> ArrayList(v) },
                liveFilterOverrides = HashMap(RenderStateStore.liveFilterOverrides),
                junctionTransitionTypes = HashMap(RenderStateStore.junctionTransitionTypes),
                clipVolumes = HashMap(RenderStateStore.clipVolumes),
                clipAudioDsp = HashMap(RenderStateStore.clipAudioDsp),
                clipVolumeKeyframes = RenderStateStore.clipVolumeKeyframes.mapValuesTo(HashMap()) { (_, v) -> ArrayList(v) },
                isMainTrackMuted = RenderStateStore.isMainTrackMuted,
                layerPlan = plan,
                audioOverlays = audioOverlays
            )
        }

        /**
         * Builds an immutable snapshot directly from authoritative EditorViewModel maps and layer items.
         */
        fun captureFromEditor(
            transforms: Map<String, ClipTransform>,
            colorAdjusts: Map<String, ClipColorAdjust>,
            backgrounds: Map<String, ClipBackground>,
            liveFilterOverrides: Map<String, ClipFilterState>,
            junctionTransitions: Map<Int, Int>,
            volumes: Map<String, Float>,
            isMainTrackMuted: Boolean,
            layerItems: List<OverlayItem>,
            chromaKeys: Map<String, ClipChromaKey> = emptyMap(),
            animations: Map<String, ClipAnimation> = emptyMap(),
            speedCurves: Map<String, SpeedCurve> = emptyMap(),
            clipKeyframes: Map<String, List<OverlayKeyframe>> = emptyMap(),
            masks: Map<String, ClipMask> = emptyMap(),
            audioDsp: Map<String, AudioDspConfig> = emptyMap(),
            volumeKeyframes: Map<String, List<AudioVolumeKeyframe>> = emptyMap()
        ): ExportRenderState {
            val itemsCopy = ArrayList(layerItems)
            val plan = CompiledLayerPlan.compile(itemsCopy)
            val audioOverlays = itemsCopy.filter {
                it.type == LayerType.AUDIO || (it.type == LayerType.VIDEO && (it.volume > 0.001f || it.volumeKeyframes.any { kf -> kf.volume > 0.001f }))
            }
            return ExportRenderState(
                clipTransforms = HashMap(transforms),
                clipColorAdjusts = HashMap(colorAdjusts),
                clipBackgrounds = HashMap(backgrounds),
                clipChromaKeys = HashMap(chromaKeys),
                clipMasks = HashMap(masks),
                clipAnimations = HashMap(animations),
                clipSpeedCurves = HashMap(speedCurves),
                clipKeyframes = clipKeyframes.mapValuesTo(HashMap()) { (_, v) -> ArrayList(v) },
                liveFilterOverrides = HashMap(liveFilterOverrides),
                junctionTransitionTypes = HashMap(junctionTransitions),
                clipVolumes = HashMap(volumes),
                clipAudioDsp = HashMap(audioDsp),
                clipVolumeKeyframes = volumeKeyframes.mapValuesTo(HashMap()) { (_, v) -> ArrayList(v) },
                isMainTrackMuted = isMainTrackMuted,
                layerPlan = plan,
                audioOverlays = audioOverlays
            )
        }
    }
}

/**
 * Pure-Kotlin frame-accurate offline export decode & texture-scaling policy.
 * Decoupled from MediaCodec / OpenGL so every timing and scaling invariant can be unit-tested.
 */
object ExportDecodePolicy {

    /**
     * Maximum early-latch tolerance during export preroll/decode.
     * Adapts to both source frame duration and target export FPS so 60 FPS exports never
     * latch 1.5 frames early or skip frames.
     */
    fun prerollToleranceUs(frameDurationUs: Long, exportFps: Int): Long {
        val safeSrcUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
        val safeExportUs = 1_000_000L / exportFps.coerceIn(15, 120).toLong()
        val halfStep = minOf(safeSrcUs, safeExportUs) / 2L
        return halfStep.coerceIn(4_000L, 16_000L)
    }

    /**
     * Returns true when the currently latched export SurfaceTexture frame is already the
     * optimal frame for [localUs] and should be reused without decoding another frame.
     */
    fun shouldReuseLatchedFrame(
        localUs: Long,
        lastRenderedPtsUs: Long,
        lastRenderedLocalUs: Long,
        frameDurationUs: Long,
        exportFps: Int,
        outputEos: Boolean
    ): Boolean {
        if (lastRenderedPtsUs < 0L) return false
        if (localUs == lastRenderedLocalUs) return true

        val safeSrcUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
        val tolUs = prerollToleranceUs(safeSrcUs, exportFps)

        // At confirmed EOS, hold the final decoded video frame for any target at or after it.
        if (outputEos && localUs >= lastRenderedPtsUs - tolUs) {
            return true
        }

        // Exact or sub-tolerance match to already-latched frame.
        if (kotlin.math.abs(localUs - lastRenderedPtsUs) <= tolUs) {
            return true
        }

        // Source clip is lower FPS than export FPS (e.g., 24/30fps clip exported at 60fps)
        // or slow-motion (< 1.0x): hold the current source frame until the next source frame is due.
        val nextFrameDueUs = lastRenderedPtsUs + safeSrcUs - tolUs
        if (localUs > lastRenderedPtsUs && localUs < nextFrameDueUs) {
            return true
        }

        // Monotonically advancing target where decoder landed slightly ahead of localUs
        // (common with B-frame / VFR streams): hold until playhead catches up.
        if (lastRenderedLocalUs >= 0L && localUs >= lastRenderedLocalUs && lastRenderedPtsUs > localUs) {
            val aheadUs = lastRenderedPtsUs - localUs
            val maxHoldAheadUs = maxOf(safeSrcUs, 1_000_000L / exportFps.coerceIn(15, 120).toLong())
            if (aheadUs <= maxHoldAheadUs) {
                return true
            }
        }

        return false
    }

    /**
     * Returns true when [frameAtExport] must flush and seek to [localUs] instead of decoding forward.
     */
    fun shouldSeekBeforeForwardDecode(
        localUs: Long,
        lastRenderedPtsUs: Long,
        currentPtsUs: Long,
        frameDurationUs: Long,
        exportFps: Int,
        outputEos: Boolean
    ): Boolean {
        if (currentPtsUs < 0L) return true
        val safeSrcUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
        val tolUs = prerollToleranceUs(safeSrcUs, exportFps)

        // Backward jump past tolerance (including small 30ms-200ms overshoots) must flush & seek.
        if (localUs < currentPtsUs - tolUs) {
            // Unless we're just holding a valid slightly-ahead frame handled by shouldReuseLatchedFrame
            return true
        }

        // If decoder previously hit EOS and target moved meaningfully backward, flush & seek.
        if (outputEos && lastRenderedPtsUs >= 0L && localUs < lastRenderedPtsUs - tolUs) {
            return true
        }

        // Large forward jump (> 1.5s): faster and safer to seek to nearest previous keyframe.
        if (localUs > currentPtsUs + 1_500_000L) {
            return true
        }

        return false
    }

    const val MAX_TEXT_BAKE_SCALE: Float = 12.0f
    const val DEFAULT_MAX_TEXT_TEX_PIXELS: Long = 4_194_304L // 2048x2048 (16 MB ARGB_8888)

    /**
     * Computes a safe effective bake scale for text textures so that high-resolution exports
     * or zoomed preview text NEVER clamp bmpW or bmpH asymmetrically against [maxTexDim]
     * (preserving identical line wrapping and aspect ratio) and NEVER exceed [maxTexPixels]
     * when a pixel-area memory budget is supplied.
     */
    fun resolveSafeTextBakeScale(
        requestedBakeScale: Float,
        unscaledBmpW: Int,
        unscaledBmpH: Int,
        maxTexDim: Int,
        maxTexPixels: Long = 0L
    ): Float {
        val clampedReq = requestedBakeScale.coerceIn(1.0f, MAX_TEXT_BAKE_SCALE)
        if (clampedReq <= 1.0f || maxTexDim <= 0) return 1.0f
        val safeMaxDim = (maxTexDim - 4).coerceAtLeast(256).toFloat()
        val maxUnscaledDim = maxOf(unscaledBmpW, unscaledBmpH).coerceAtLeast(1).toFloat()
        var maxSafeScale = safeMaxDim / maxUnscaledDim
        if (maxTexPixels > 0L) {
            val unscaledArea = unscaledBmpW.coerceAtLeast(1).toLong() * unscaledBmpH.coerceAtLeast(1).toLong()
            val areaScale = sqrt(maxTexPixels.toDouble() / unscaledArea.toDouble()).toFloat()
            if (areaScale < maxSafeScale) {
                maxSafeScale = areaScale
            }
        }
        return if (clampedReq <= maxSafeScale) {
            clampedReq
        } else {
            maxSafeScale.coerceIn(1.0f, clampedReq)
        }
    }

    /**
     * Computes the resolution-independent rasterization scale required so a TEXT overlay renders
     * crisply at native (or lightly supersampled) screen pixel density at any zoom level on a
     * [displayWidth] x [displayHeight] viewport, matching TransitionRenderer.computeOverlayMvp 1:1.
     */
    fun computeDynamicTextBakeScale(
        unscaledBmpW: Int,
        unscaledBmpH: Int,
        overlayScale: Float,
        displayWidth: Int,
        displayHeight: Int,
        cropLeft: Float = 0f,
        cropTop: Float = 0f,
        cropRight: Float = 1f,
        cropBottom: Float = 1f,
        baseBakeScale: Float = 1.0f,
        supersampleFactor: Float = 1.25f,
        maxTexDim: Int = 2048,
        maxTexPixels: Long = DEFAULT_MAX_TEXT_TEX_PIXELS
    ): Float {
        val safeBase = baseBakeScale.coerceIn(1.0f, MAX_TEXT_BAKE_SCALE)
        if (displayWidth <= 0 || displayHeight <= 0 || unscaledBmpW <= 0 || unscaledBmpH <= 0) {
            return resolveSafeTextBakeScale(safeBase, unscaledBmpW, unscaledBmpH, maxTexDim, maxTexPixels)
        }
        val aScreen = displayWidth.toFloat() / displayHeight.toFloat()
        val tw = unscaledBmpW.toFloat()
        val th = unscaledBmpH.toFloat()
        val cropW = (cropRight - cropLeft).coerceIn(0.01f, 1.0f)
        val cropH = (cropBottom - cropTop).coerceIn(0.01f, 1.0f)
        val aTex = ((tw * cropW) / (th * cropH)).coerceIn(0.01f, 100f)

        var hw = 0.6f
        var hh = hw / aTex
        if (hh * aScreen > 0.6f) {
            val factor = 0.6f / (hh * aScreen)
            hw *= factor
            hh *= factor
        }

        val effZoom = overlayScale.coerceIn(0.01f, 10.0f)
        val renderedWidthPx = hw * effZoom * displayWidth.toFloat()
        val renderedHeightPx = hh * effZoom * displayWidth.toFloat()
        val ratioX = renderedWidthPx / (tw * cropW)
        val ratioY = renderedHeightPx / (th * cropH)
        val supersample = supersampleFactor.coerceIn(1.0f, 1.5f)
        val desired = maxOf(1.0f, safeBase, maxOf(ratioX, ratioY) * supersample)

        return resolveSafeTextBakeScale(
            requestedBakeScale = desired,
            unscaledBmpW = unscaledBmpW,
            unscaledBmpH = unscaledBmpH,
            maxTexDim = maxTexDim,
            maxTexPixels = maxTexPixels
        )
    }

    /**
     * Quantizes a dynamic text bake scale into logarithmic buckets with hysteresis so continuous
     * pinch-zoom gestures and scale keyframe animations never re-bake on every frame, while
     * immediately upgrading resolution whenever zoom crosses above sharp native density.
     */
    fun selectQuantizedTextBakeScale(
        desiredScale: Float,
        currentBakedScale: Float,
        maxSafeScale: Float,
        stepRatio: Float = 1.35f
    ): Float {
        val safeMax = maxSafeScale.coerceIn(1.0f, MAX_TEXT_BAKE_SCALE)
        val clampedDesired = desiredScale.coerceIn(1.0f, safeMax)
        val safeStep = stepRatio.coerceIn(1.15f, 2.0f)

        fun bucketUp(scale: Float): Float {
            if (scale <= 1.01f) return 1.0f
            val expSteps = ceil(ln(scale.toDouble()) / ln(safeStep.toDouble())).toInt().coerceAtLeast(0)
            return safeStep.toDouble().pow(expSteps).toFloat().coerceIn(1.0f, safeMax)
        }

        if (currentBakedScale <= 0f) {
            return bucketUp(clampedDesired)
        }
        val clampedCurrent = currentBakedScale.coerceIn(1.0f, safeMax)
        if (clampedDesired > clampedCurrent) {
            if (clampedCurrent >= safeMax * 0.98f) return clampedCurrent
            if (clampedDesired <= clampedCurrent * 1.15f) return clampedCurrent
            return bucketUp(clampedDesired)
        }
        if (clampedDesired < clampedCurrent) {
            // Keep high-res texture while zooming out (trilinear mipmaps stay crisp) until >2.2x smaller
            if (clampedDesired >= clampedCurrent * 0.45f) return clampedCurrent
            return bucketUp(clampedDesired)
        }
        return clampedCurrent
    }

    /**
     * Computes how many microseconds of source media are spanned per single export frame at [speed].
     */
    fun exportMaxDecodeAttempts(frameDurationUs: Long, exportFps: Int): Int {
        val safeSrcUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
        val maxJumpUs = 1_500_000L
        val estimatedFrames = ceil(maxJumpUs.toDouble() / safeSrcUs.toDouble()).toInt()
        return maxOf(400, estimatedFrames * 4)
    }
}
