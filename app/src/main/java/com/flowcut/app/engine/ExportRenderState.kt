package com.flowcut.app.engine

import kotlin.math.ceil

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
    val liveFilterOverrides: Map<String, ClipFilterState> = emptyMap(),
    val junctionTransitionTypes: Map<Int, Int> = emptyMap(),
    val clipVolumes: Map<String, Float> = emptyMap(),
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

    fun getLiveFilterOverride(clipId: String?): ClipFilterState? {
        if (clipId == null || liveFilterOverrides.isEmpty()) return null
        return liveFilterOverrides[clipId]
    }

    fun getJunctionTransitionType(junctionIndex: Int): Int =
        junctionTransitionTypes[junctionIndex] ?: -1

    fun getClipVolume(clipId: String): Float =
        clipVolumes[clipId] ?: 1.0f

    companion object {
        val EMPTY = ExportRenderState()

        /**
         * Captures an immutable defensive copy of all current maps and layer plans from [RenderStateStore].
         * Used as a backward-compatible default when callers do not supply an explicit state snapshot.
         */
        fun captureFromRenderStateStore(): ExportRenderState {
            val plan = RenderStateStore.currentLayerPlan
            val overlaysFromPlan = plan.items.filter {
                it.type == LayerType.AUDIO || (it.type == LayerType.VIDEO && it.volume > 0.001f)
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
                liveFilterOverrides = HashMap(RenderStateStore.liveFilterOverrides),
                junctionTransitionTypes = HashMap(RenderStateStore.junctionTransitionTypes),
                clipVolumes = HashMap(RenderStateStore.clipVolumes),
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
            layerItems: List<OverlayItem>
        ): ExportRenderState {
            val itemsCopy = ArrayList(layerItems)
            val plan = CompiledLayerPlan.compile(itemsCopy)
            val audioOverlays = itemsCopy.filter {
                it.type == LayerType.AUDIO || (it.type == LayerType.VIDEO && it.volume > 0.001f)
            }
            return ExportRenderState(
                clipTransforms = HashMap(transforms),
                clipColorAdjusts = HashMap(colorAdjusts),
                clipBackgrounds = HashMap(backgrounds),
                liveFilterOverrides = HashMap(liveFilterOverrides),
                junctionTransitionTypes = HashMap(junctionTransitions),
                clipVolumes = HashMap(volumes),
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

    /**
     * Computes a quantized high-resolution bake scale for TEXT overlays so corners, strokes,
     * and glyphs stay razor-sharp even at maximum zoom in Preview without per-frame re-baking.
     */
    fun resolveTextZoomBakeScale(
        baseBakeScale: Float,
        displayScale: Float
    ): Float {
        val safeBase = baseBakeScale.coerceIn(1.0f, 6.0f)
        val clampedZoom = displayScale.coerceIn(0.1f, 10.0f)
        val zoomTier = when {
            clampedZoom <= 1.0f -> 2.0f
            clampedZoom <= 1.75f -> 3.0f
            clampedZoom <= 2.75f -> 4.0f
            clampedZoom <= 4.0f -> 5.0f
            else -> 6.0f
        }
        return maxOf(safeBase, zoomTier).coerceIn(1.0f, 6.0f)
    }

    /**
     * Computes a safe effective bake scale for text textures so that high-resolution exports
     * and max-zoom text previews NEVER clamp bmpW or bmpH asymmetrically against
     * [maxTexDim], guaranteeing identical line wrapping and aspect ratio between Preview and Export.
     */
    fun resolveSafeTextBakeScale(
        requestedBakeScale: Float,
        unscaledBmpW: Int,
        unscaledBmpH: Int,
        maxTexDim: Int
    ): Float {
        val clampedReq = requestedBakeScale.coerceIn(1.0f, 6.0f)
        if (clampedReq <= 1.0f || maxTexDim <= 0) return 1.0f
        val safeMaxDim = (maxTexDim - 4).coerceAtLeast(256).toFloat()
        val maxUnscaledDim = maxOf(unscaledBmpW, unscaledBmpH).coerceAtLeast(1).toFloat()
        val maxSafeScale = safeMaxDim / maxUnscaledDim
        return if (clampedReq <= maxSafeScale) {
            clampedReq
        } else {
            maxSafeScale.coerceIn(1.0f, clampedReq)
        }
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
