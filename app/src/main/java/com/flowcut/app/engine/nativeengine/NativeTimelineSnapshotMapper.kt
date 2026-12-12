package com.flowcut.app.engine.nativeengine

import com.flowcut.app.core.model.TransitionConstraints
import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.AudioVolumeKeyframeMath
import com.flowcut.app.engine.BackgroundType
import com.flowcut.app.engine.ClipAnimation
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipChromaKey
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipFilterState
import com.flowcut.app.engine.ClipMask
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full 12-parameter Color Adjustments matching `ClipColorAdjust` (neutral = 0f).
 */
data class NativeSnapshotColorAdjust(
    val brightness: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val exposure: Float = 0f,
    val warmth: Float = 0f,
    val tint: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val sharpness: Float = 0f,
    val vignette: Float = 0f,
    val clarity: Float = 0f,
    val uhd: Float = 0f
)

/**
 * Canvas background config matching `ClipBackground` & `PreviewRenderer.packBackground`.
 * mode: 0 = Black, 1 = Solid Color, 2 = Blurred Video, 3 = Vertical Gradient (0..5).
 */
data class NativeSnapshotBackground(
    val mode: Int = 0,
    val colorArgb: Int = 0xFF000000.toInt(),
    val blurLevel: Float = 0.5f,
    val gradientIndex: Int = -1
)

/**
 * Chroma key config matching `ClipChromaKey`.
 */
data class NativeSnapshotChromaKey(
    val enabled: Boolean = false,
    val keyColorArgb: Int = 0xFF00FF00.toInt(),
    val threshold: Float = 0.35f,
    val shadow: Float = 0.2f
)

/**
 * Unified clip & overlay mask config (0=None, 1=Circle, 2=RoundedRect,
 * 3=Heart, 4=Star5, 5=LinearSplit, 6=MirrorBand) with smooth AA feather, invert,
 * and normalized mask geometry (wire format v6).
 */
data class NativeSnapshotMask(
    val type: Int = 0,
    val feather: Float = 0.05f,
    val invert: Boolean = false,
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    val width: Float = 1.0f,
    val height: Float = 1.0f,
    val rotationDeg: Float = 0.0f,
    val cornerRadius: Float = 0.15f
)

/**
 * Mosaic / Privacy Blur config matching `OverlayItem.mosaicStyle/mosaicIntensity/mosaicFeather` (styles 0..7).
 */
data class NativeSnapshotMosaic(
    val style: Int = 0,
    val intensity: Float = 0.5f,
    val feather: Float = 0.05f
)

/**
 * Overlay IN / OUT / LOOP animation config matching `LayerAnimationEvaluator`.
 */
data class NativeSnapshotAnimation(
    val inType: Int = 0,
    val inDurationUs: Long = 500_000L,
    val outType: Int = 0,
    val outDurationUs: Long = 500_000L,
    val loopType: Int = 0,
    val loopDurationUs: Long = 1_000_000L
)

/**
 * Single overlay keyframe matching `OverlayKeyframe` (offset relative to overlay startUs).
 */
data class NativeSnapshotKeyframe(
    val offsetUs: Long,
    val panX: Float,
    val panY: Float,
    val scale: Float,
    val rotationDeg: Float,
    val opacity: Float = 1.0f
)

/**
 * Single piecewise-constant speed or freeze segment within a clip or audio track's local timeline.
 * Mirrors C++ `NativeTimeSegment` (`NativeTimeMap.h`) 1-to-1.
 */
data class NativeSnapshotTimeSegment(
    val localTimelineStartUs: Long,
    val localTimelineEndUs: Long,
    val sourceStartUs: Long,
    val sourceEndUs: Long,
    val speedNum: Int = 1,
    val speedDen: Int = 1,
    val isFreeze: Boolean = false
) {
    val effectiveSpeed: Float
        get() = if (isFreeze || speedNum <= 0 || speedDen <= 0) 0f else speedNum.toFloat() / speedDen.toFloat()
}

/**
 * Timeline overlay-lane Filter (`LayerType.FILTER`) or Visual Effect (`LayerType.EFFECT`) item.
 * Wire format v5 appends `animation` (IN / OUT / LOOP intensity animation).
 */
data class NativeSnapshotOverlayEffectItem(
    val itemId: Int,
    val stableKey: String,
    val isEffect: Boolean,
    val zIndex: Int,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val presetId: Int,
    val intensity: Float,
    val animation: NativeSnapshotAnimation = NativeSnapshotAnimation()
)

/**
 * Non-video graphic overlay item (`TEXT`, `STICKER`, `IMAGE`, or `MOSAIC`) composited in C++
 * back-to-front by `zOrder` alongside Video PiP layers.
 * Wire format v4 matches `NativeGraphicOverlayItem` in `NativeTimelineSnapshot.cpp` byte-for-byte.
 */
data class NativeSnapshotGraphicOverlayItem(
    val itemId: Int,
    val stableKey: String,
    val layerKind: Int,
    val contentHash: Long,
    val zOrder: Int,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val intrinsicWidth: Int,
    val intrinsicHeight: Int,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val userScale: Float = 1f,
    val rotationDeg: Float = 0f,
    val opacity: Float = 1f,
    val visible: Boolean = true,
    val isFlippedH: Boolean = false,
    val isFlippedV: Boolean = false,
    val cropL: Float = 0f,
    val cropT: Float = 0f,
    val cropR: Float = 1f,
    val cropB: Float = 1f,
    val mask: NativeSnapshotMask = NativeSnapshotMask(),
    val chromaKey: NativeSnapshotChromaKey = NativeSnapshotChromaKey(),
    val colorAdjust: NativeSnapshotColorAdjust = NativeSnapshotColorAdjust(),
    val mosaic: NativeSnapshotMosaic = NativeSnapshotMosaic(),
    val animation: NativeSnapshotAnimation = NativeSnapshotAnimation(),
    val keyframes: List<NativeSnapshotKeyframe> = emptyList(),
    // Feature Batch 2 (v6): Layer blend mode (0=Normal .. 7=SoftLight)
    val blendMode: Int = 0
) {
    companion object {
        const val KIND_TEXT: Int = 0
        const val KIND_STICKER: Int = 1
        const val KIND_IMAGE: Int = 2
        const val KIND_MOSAIC: Int = 3
    }
}

/**
 * Pure Kotlin representation of a single video item inside an immutable versioned snapshot
 * pushed to C++ `NativeTimelineGraph` (wire format v4).
 */
data class NativeSnapshotVideoItem(
    val itemId: Int,
    val stableKey: String,
    val mediaUri: String,
    val isMain: Boolean,
    val zOrder: Int,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val sourceStartUs: Long,
    val sourceEndUs: Long,
    val speedNum: Int,
    val speedDen: Int,
    val isFreeze: Boolean,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotation: Int,
    val frameRate: Int,
    val isStill: Boolean,
    val transform: NativeSlotTransform,
    val filterPresetId: Int = 0,
    val filterIntensity: Float = 0.8f,
    val effectPresetId: Int = 0,
    val effectIntensity: Float = 0.7f,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    // Phase 3A (v3) full parity fields
    val panX: Float = 0f,
    val panY: Float = 0f,
    val userScale: Float = 1f,
    val rotationDeg: Float = 0f,
    val isFlippedH: Boolean = false,
    val isFlippedV: Boolean = false,
    val customCropEnabled: Boolean = false,
    val targetCropAspect: Float = 0f,
    val colorAdjust: NativeSnapshotColorAdjust = NativeSnapshotColorAdjust(),
    val background: NativeSnapshotBackground = NativeSnapshotBackground(),
    val chromaKey: NativeSnapshotChromaKey = NativeSnapshotChromaKey(),
    // Phase 3B (v4) mask, animation & keyframes
    val mask: NativeSnapshotMask = NativeSnapshotMask(),
    val animation: NativeSnapshotAnimation = NativeSnapshotAnimation(),
    val keyframes: List<NativeSnapshotKeyframe> = emptyList(),
    // Wave 2 (v5) optional piecewise multi-segment speed/freeze TimeMap
    val timeSegments: List<NativeSnapshotTimeSegment> = emptyList(),
    // Feature Batch 2 (v6) layer blend mode (0=Normal .. 7=SoftLight)
    val blendMode: Int = 0
) {
    val playbackRate: Float
        get() = if (isFreeze || speedNum <= 0 || speedDen <= 0) 0f else speedNum.toFloat() / speedDen.toFloat()

    val usesStaticTextureCache: Boolean
        get() = isStill || isFreeze

    fun hasSameMediaIdentity(other: NativeSnapshotVideoItem): Boolean =
        isMain == other.isMain &&
            isStill == other.isStill &&
            isFreeze == other.isFreeze &&
            mediaUri == other.mediaUri

    fun hasSameTimingOrParams(other: NativeSnapshotVideoItem): Boolean =
        zOrder == other.zOrder &&
            timelineStartUs == other.timelineStartUs &&
            timelineEndUs == other.timelineEndUs &&
            sourceStartUs == other.sourceStartUs &&
            sourceEndUs == other.sourceEndUs &&
            speedNum == other.speedNum &&
            speedDen == other.speedDen &&
            isFreeze == other.isFreeze &&
            displayWidth == other.displayWidth &&
            displayHeight == other.displayHeight &&
            rotation == other.rotation &&
            frameRate == other.frameRate &&
            transform == other.transform &&
            filterPresetId == other.filterPresetId &&
            filterIntensity == other.filterIntensity &&
            effectPresetId == other.effectPresetId &&
            effectIntensity == other.effectIntensity &&
            brightness == other.brightness &&
            contrast == other.contrast &&
            saturation == other.saturation &&
            panX == other.panX &&
            panY == other.panY &&
            userScale == other.userScale &&
            rotationDeg == other.rotationDeg &&
            isFlippedH == other.isFlippedH &&
            isFlippedV == other.isFlippedV &&
            customCropEnabled == other.customCropEnabled &&
            targetCropAspect == other.targetCropAspect &&
            colorAdjust == other.colorAdjust &&
            background == other.background &&
            chromaKey == other.chromaKey &&
            mask == other.mask &&
            animation == other.animation &&
            keyframes == other.keyframes &&
            timeSegments == other.timeSegments &&
            blendMode == other.blendMode
}

data class NativeSnapshotAudioItem(
    val itemId: Int,
    val stableKey: String,
    val mediaUri: String,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val sourceStartUs: Long,
    val sourceEndUs: Long,
    val speedNum: Int,
    val speedDen: Int,
    val isFreeze: Boolean,
    val volume: Float,
    val muted: Boolean,
    val fadeInUs: Long,
    val fadeOutUs: Long,
    val trackKind: Int = NativeAudioTrackSpec.TRACK_KIND_MAIN,
    val animation: NativeSnapshotAnimation = NativeSnapshotAnimation(),
    val timeSegments: List<NativeSnapshotTimeSegment> = emptyList(),
    val audioDsp: AudioDspConfig = AudioDspConfig.DEFAULT,
    val volumeKeyframes: List<AudioVolumeKeyframe> = emptyList()
) {
    val speed: Float
        get() = if (isFreeze || speedNum <= 0 || speedDen <= 0) 1.0f else speedNum.toFloat() / speedDen.toFloat()
}

data class NativeSnapshotTransitionItem(
    val junctionIndex: Int,
    val typeGlId: Int,
    val durationUs: Long,
    val timelineStartUs: Long,
    val timelineEndUs: Long
)

data class NativeTimelineSnapshotData(
    val version: Long,
    val totalDurationUs: Long,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val canvasFps: Float,
    val mainClips: List<NativeSnapshotVideoItem>,
    val overlayClips: List<NativeSnapshotVideoItem>,
    val audioItems: List<NativeSnapshotAudioItem>,
    val transitions: List<NativeSnapshotTransitionItem>,
    val overlayEffects: List<NativeSnapshotOverlayEffectItem> = emptyList(),
    val graphicOverlays: List<NativeSnapshotGraphicOverlayItem> = emptyList()
)

enum class IncrementalVideoDiffKind {
    ADDED,
    REMOVED,
    MEDIA_CHANGED,
    TRANSFORM_OR_PARAMS_ONLY
}

data class IncrementalVideoDiffEntry(
    val itemId: Int,
    val stableKey: String,
    val isMain: Boolean,
    val kind: IncrementalVideoDiffKind,
    val item: NativeSnapshotVideoItem?
)

/**
 * Compact Kotlin -> C++ snapshot mapper & little-endian direct `ByteBuffer` serializer.
 *
 * Matches `app/src/main/cpp/core/NativeTimelineSnapshot.cpp` (magic `'FCSN'`, format v3; backward
 * compatible with v1 and v2) byte-for-byte, mirrors `com.flowcut.app.core.timeline.MainIndex` &
 * `TimeMap` microsecond-for-microsecond, and carries full Phase 3A visual parity state:
 *  - All 12 color adjustments (`ClipColorAdjust`)
 *  - Canvas background modes (`NONE`, `COLOR`, `BLUR`, 6 vertical gradients)
 *  - Full clip transform (pan, scale, rotationDeg, flipH/V, custom crop & cropAspectMode)
 *  - Per-clip & overlay-lane `FILTER` / `EFFECT` items (`LayerType.FILTER` / `LayerType.EFFECT`)
 *  - Resolved GLSL transition types (`0..8`) matching `RenderStateStore.junctionTransitionTypes`
 */
object NativeTimelineSnapshotMapper {

    const val WIRE_MAGIC: Int = 0x4E534346 // 'FCSN' little-endian
    const val WIRE_FORMAT_VERSION_V1: Int = 1
    const val WIRE_FORMAT_VERSION_V2: Int = 2
    const val WIRE_FORMAT_VERSION_V3: Int = 3
    const val WIRE_FORMAT_VERSION_V4: Int = 4
    const val WIRE_FORMAT_VERSION_V5: Int = 5
    const val WIRE_FORMAT_VERSION: Int = 6

    /**
     * Deterministic 64-bit FNV-1a content hash for rasterized graphic overlays (`TEXT`, `STICKER`, `IMAGE`).
     *
     * CRITICAL INVARIANT:
     *   Strictly EXCLUDES `transform`, `keyframes`, `anim*`, `mask*`, `chroma*`, `colorAdjust`,
     *   `adjust*`, `mosaic*`, `startUs`, `endUs`, `zIndex`, and `laneIndex` so dragging, keyframing,
     *   masking, chroma keying, or animating NEVER triggers a Bitmap re-bake or GL texture upload.
     */
    fun computeOverlayContentHash(item: OverlayItem): Long {
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis (0xcbf29ce484222325)
        fun mixLong(v: Long) {
            h = (h xor v) * 1099511628211L
        }
        fun mixInt(v: Int) = mixLong(v.toLong() and 0xFFFFFFFFL)
        fun mixFloat(v: Float) = mixInt(java.lang.Float.floatToRawIntBits(if (v.isFinite()) v else 0f))
        fun mixBool(v: Boolean) = mixInt(if (v) 1 else 0)
        fun mixString(s: String) {
            mixInt(s.length)
            for (i in 0 until s.length) {
                mixInt(s[i].code)
            }
        }

        mixInt(item.type.ordinal)
        when (item.type) {
            LayerType.TEXT -> {
                mixString(item.text)
                mixInt(item.textColorArgb)
                mixInt(item.bgStyle)
                mixInt(item.fontIndex)
                mixFloat(item.textAlpha)
                mixInt(item.labelColorArgb)
                mixFloat(item.labelAlpha)
                mixInt(item.borderColorArgb)
                mixFloat(item.borderAlpha)
                mixFloat(item.borderThickness)
                mixInt(item.shadowColorArgb)
                mixFloat(item.shadowAlpha)
                mixString(item.fontName)
                mixString(item.customFontPath)
                mixInt(item.textAlign)
                mixFloat(item.letterSpacing)
                mixFloat(item.lineSpacing)
                mixBool(item.isBold)
                mixBool(item.isItalic)
                mixBool(item.isUnderline)
                mixBool(item.isUppercase)
                mixInt(item.intrinsicWidth) // wrap width affects line breaks
            }
            LayerType.STICKER -> {
                mixString(item.mediaPath)
                mixString(item.text)
            }
            LayerType.IMAGE -> {
                mixString(item.mediaPath)
            }
            else -> return 0L
        }
        return if (h == 0L) 1L else h
    }

    /** Deterministic positive 31-bit layer ID from stable clip/overlay string key. */
    fun stableItemId(isMain: Boolean, stableKey: String): Int {
        var hash = if (isMain) 0x1A2B3C4D else 0x5E6F7A8B
        for (ch in stableKey) {
            hash = (hash * 31) xor ch.code
        }
        val positive = hash and 0x7FFFFFFF
        return if (positive == 0) 1 else positive
    }

    /** Resolves exact GL transition shader `uType` (0..8) matching `TransitionRenderer.kt`. */
    fun resolveTransitionGlType(
        transitionType: TransitionType,
        junctionOverrideType: Int
    ): Int {
        if (junctionOverrideType in 1..8) return junctionOverrideType
        return when (transitionType) {
            TransitionType.NONE -> 0
            TransitionType.FADE -> 1
            TransitionType.SLIDE -> 4
            TransitionType.ZOOM -> 6
            TransitionType.CIRCLE -> 8
        }
    }

    /** Quadratic ease-in-out matching `ProgramTimeline.ease` & C++ `NativeGlCompositor`. */
    fun easeTransitionProgress(linearP: Float): Float {
        val p = linearP.coerceIn(0f, 1f)
        return if (p < 0.5f) {
            2f * p * p
        } else {
            val f = -2f * p + 2f
            1f - (f * f) / 2f
        }
    }

    /** Equal-power crossfade gains `(outgoingA, incomingB)` matching `TransitionSyncPolicy` & C++ audio mixer. */
    fun computeEqualPowerCrossfadeGains(linearP: Float): Pair<Float, Float> {
        val p = linearP.coerceIn(0f, 1f).toDouble()
        val angle = p * (PI * 0.5)
        return cos(angle).toFloat() to sin(angle).toFloat()
    }

    /** Resolves target crop aspect matching `PreviewRenderer.resolveTargetCropAspect`. */
    fun resolveTargetCropAspect(mode: AspectRatioMode): Float = when {
        mode == AspectRatioMode.ORIGINAL -> 0f
        mode.aspect > 0f -> mode.aspect
        mode.ratioWidth > 0 && mode.ratioHeight > 0 -> mode.ratioWidth.toFloat() / mode.ratioHeight.toFloat()
        else -> 0f
    }

    /** Converts `ClipBackground` to wire representation matching `PreviewRenderer.packBackground`. */
    fun mapBackground(bg: ClipBackground): NativeSnapshotBackground {
        if (bg.gradientIndex in 0..5) {
            return NativeSnapshotBackground(
                mode = 3,
                colorArgb = bg.colorArgb,
                blurLevel = bg.blurLevel.coerceIn(0.01f, 1.0f),
                gradientIndex = bg.gradientIndex
            )
        }
        val mode = when (bg.type) {
            BackgroundType.NONE -> 0
            BackgroundType.COLOR -> 1
            BackgroundType.BLUR -> 2
        }
        return NativeSnapshotBackground(
            mode = mode,
            colorArgb = bg.colorArgb,
            blurLevel = bg.blurLevel.coerceIn(0.01f, 1.0f),
            gradientIndex = -1
        )
    }

    /**
     * Converts per-clip [SpeedCurve] definitions into monotonic [NativeSnapshotTimeSegment] lists
     * ready for Snapshot v5 serialization across both live preview and offline export.
     */
    fun buildClipTimeSegments(
        clips: List<Clip>,
        clipTimeMaps: Map<String, TimeMap>,
        clipSpeedCurves: Map<String, SpeedCurve>
    ): Map<String, List<NativeSnapshotTimeSegment>> {
        if (clipSpeedCurves.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, List<NativeSnapshotTimeSegment>>(clipSpeedCurves.size)
        for (clip in clips) {
            if (clip.isStill) continue
            val curve = clipSpeedCurves[clip.id] ?: continue
            if (!curve.isNonTrivial()) continue
            val tm = clipTimeMaps[clip.id]
            if (tm != null && tm.speedNum == 0) continue // Preserve freeze-frames untouched
            val srcIn = tm?.inUs ?: 0L
            val srcOut = tm?.outUs ?: msToUs(clip.durationMs)
            if (srcOut <= srcIn) continue
            val segs = curve.sampleToSegments(srcIn, srcOut)
            if (segs.isNotEmpty()) {
                out[clip.id] = segs.map { s ->
                    NativeSnapshotTimeSegment(
                        localTimelineStartUs = s.localTimelineStartUs,
                        localTimelineEndUs = s.localTimelineEndUs,
                        sourceStartUs = s.sourceStartUs,
                        sourceEndUs = s.sourceEndUs,
                        speedNum = s.speedNum,
                        speedDen = s.speedDen,
                        isFreeze = s.isFreeze
                    )
                }
            }
        }
        return out
    }

    /**
     * Maps current Kotlin editor state into an immutable versioned [NativeTimelineSnapshotData].
     * Defaults pull live visual/audio render state from [RenderStateStore] while allowing explicit
     * map injection for pure deterministic JVM unit tests.
     */
    fun buildSnapshot(
        version: Long,
        clips: List<Clip>,
        overlays: List<OverlayItem>,
        aspectRatio: Float,
        clipTimeMaps: Map<String, TimeMap> = emptyMap(),
        transitions: List<Transition> = emptyList(),
        canvasFps: Float = 30f,
        clipTransforms: Map<String, ClipTransform> = RenderStateStore.clipTransforms,
        clipColorAdjusts: Map<String, ClipColorAdjust> = RenderStateStore.clipColorAdjusts,
        clipBackgrounds: Map<String, ClipBackground> = RenderStateStore.clipBackgrounds,
        clipChromaKeys: Map<String, ClipChromaKey> = RenderStateStore.clipChromaKeys,
        liveFilterOverrides: Map<String, ClipFilterState> = RenderStateStore.liveFilterOverrides,
        junctionTransitionTypes: Map<Int, Int> = RenderStateStore.junctionTransitionTypes,
        clipVolumes: Map<String, Float> = RenderStateStore.clipVolumes,
        isMainTrackMuted: Boolean = RenderStateStore.isMainTrackMuted,
        clipAnimations: Map<String, ClipAnimation> = RenderStateStore.clipAnimations,
        clipKeyframes: Map<String, List<OverlayKeyframe>> = RenderStateStore.clipKeyframes,
        clipTimeSegments: Map<String, List<NativeSnapshotTimeSegment>> = buildClipTimeSegments(
            clips = clips,
            clipTimeMaps = clipTimeMaps,
            clipSpeedCurves = RenderStateStore.clipSpeedCurves
        ),
        clipMasks: Map<String, ClipMask> = RenderStateStore.clipMasks,
        clipAudioDsp: Map<String, AudioDspConfig> = RenderStateStore.clipAudioDsp,
        clipVolumeKeyframes: Map<String, List<AudioVolumeKeyframe>> = RenderStateStore.clipVolumeKeyframes
    ): NativeTimelineSnapshotData {
        val safeAspect = if (aspectRatio.isFinite() && aspectRatio > 0.05f) aspectRatio else 16f / 9f
        val (canvasW, canvasH) = NativePreviewLayoutMath.computePreviewFboDimensions(
            safeAspect,
            NativePreviewLayoutMath.CAP_HIGH_SHORT_SIDE_PX
        )

        val n = clips.size
        val durMs = LongArray(n) { clips[it].durationMs.coerceAtLeast(1L) }
        val overlapMs = LongArray(maxOf(0, n - 1)) { j ->
            val raw = transitions.getOrNull(j)
            val overrideType = junctionTransitionTypes[j] ?: -1
            val hasTransition = raw != null &&
                (raw.type != TransitionType.NONE || overrideType in 1..8) &&
                raw.durationMs > 0L &&
                TransitionConstraints.isEligible(durMs[j], durMs[j + 1])
            if (hasTransition) {
                TransitionConstraints.clampDurationMs(raw!!.durationMs, durMs[j], durMs[j + 1])
            } else {
                0L
            }
        }

        val mainItems = ArrayList<NativeSnapshotVideoItem>(n)
        val transitionItems = ArrayList<NativeSnapshotTransitionItem>(maxOf(0, n - 1))
        val audioItems = ArrayList<NativeSnapshotAudioItem>(n + overlays.size)

        var cursorMs = 0L
        for (i in 0 until n) {
            val clip = clips[i]
            val startUs = msToUs(cursorMs)
            val endMs = cursorMs + durMs[i]
            val endUs = msToUs(endMs)
            val tm = clipTimeMaps[clip.id]
            val isFreeze = clip.isStill || (tm != null && tm.speedNum == 0)
            val srcStartUs = tm?.inUs ?: 0L
            val srcEndUs = tm?.outUs ?: if (clip.isStill) 0L else msToUs(durMs[i])
            val speedNum = tm?.speedNum ?: if (clip.isStill) 0 else 1
            val speedDen = tm?.speedDen ?: if (clip.isStill) 100 else 1

            val mediaAspect = if (clip.displayWidth > 0 && clip.displayHeight > 0) {
                clip.displayWidth.toFloat() / clip.displayHeight.toFloat()
            } else {
                safeAspect
            }
            val (fitX, fitY) = NativePreviewLayoutMath.computeAspectFitScale(mediaAspect, safeAspect)
            val itemId = stableItemId(isMain = true, stableKey = clip.id)

            val clipTr = clipTransforms[clip.id] ?: ClipTransform.DEFAULT
            val clipAdj = clipColorAdjusts[clip.id] ?: ClipColorAdjust.DEFAULT
            val clipBg = clipBackgrounds[clip.id] ?: ClipBackground.DEFAULT
            val clipChroma = clipChromaKeys[clip.id] ?: ClipChromaKey.DEFAULT
            val clipMask = (clipMasks[clip.id] ?: ClipMask.DEFAULT).sanitized()
            val filterState = liveFilterOverrides[clip.id] ?: clip.renderParams.filter
            val clipVol = (clipVolumes[clip.id] ?: 1.0f).coerceIn(
                NativeAudioTrackSpec.MIN_VOLUME,
                NativeAudioTrackSpec.MAX_VOLUME
            )
            val clipDsp = (clipAudioDsp[clip.id] ?: AudioDspConfig.DEFAULT).sanitized()
            val clipVolKfs = AudioVolumeKeyframeMath.sanitizeList(clipVolumeKeyframes[clip.id].orEmpty())
            val clipMuted = isMainTrackMuted || (clipVol <= 0.0001f && clipVolKfs.none { it.volume > 0.0001f })

            val cropL = if (clipTr.customCropEnabled) clipTr.cropLeft.coerceIn(0f, 0.9f) else 0f
            val cropT = if (clipTr.customCropEnabled) clipTr.cropTop.coerceIn(0f, 0.9f) else 0f
            val cropR = if (clipTr.customCropEnabled) clipTr.cropRight.coerceIn(cropL + 0.1f, 1f) else 1f
            val cropB = if (clipTr.customCropEnabled) clipTr.cropBottom.coerceIn(cropT + 0.1f, 1f) else 1f

            val clipAnim = clipAnimations[clip.id] ?: ClipAnimation.DEFAULT
            val mainAnim = NativeSnapshotAnimation(
                inType = clipAnim.inType,
                inDurationUs = clipAnim.inDurationUs.coerceAtLeast(0L),
                outType = clipAnim.outType,
                outDurationUs = clipAnim.outDurationUs.coerceAtLeast(0L),
                loopType = clipAnim.loopType,
                loopDurationUs = clipAnim.loopDurationUs.coerceAtLeast(0L)
            )
            val mainKeyframes = mapKeyframes(clipKeyframes[clip.id].orEmpty())
            val mainTimeSegs = clipTimeSegments[clip.id].orEmpty()
            val mainMask = NativeSnapshotMask(
                type = clipMask.type,
                feather = clipMask.feather,
                invert = clipMask.invert,
                centerX = clipMask.centerX,
                centerY = clipMask.centerY,
                width = clipMask.width,
                height = clipMask.height,
                rotationDeg = clipMask.rotationDeg,
                cornerRadius = clipMask.cornerRadius
            )

            mainItems.add(
                NativeSnapshotVideoItem(
                    itemId = itemId,
                    stableKey = clip.id,
                    mediaUri = clip.path,
                    isMain = true,
                    zOrder = 0,
                    timelineStartUs = startUs,
                    timelineEndUs = endUs,
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = isFreeze,
                    displayWidth = clip.displayWidth,
                    displayHeight = clip.displayHeight,
                    rotation = clip.rotation,
                    frameRate = clip.frameRate.coerceIn(15, 60),
                    isStill = clip.isStill,
                    transform = NativeSlotTransform(
                        centerX = 0.5f + clipTr.panX,
                        centerY = 0.5f + clipTr.panY,
                        scaleX = fitX * clipTr.scale,
                        scaleY = fitY * clipTr.scale,
                        rotationRad = Math.toRadians(clipTr.rotationDeg.toDouble()).toFloat(),
                        cropL = cropL,
                        cropT = cropT,
                        cropR = cropR,
                        cropB = cropB,
                        opacity = clipTr.opacity.coerceIn(0f, 1f),
                        visible = true
                    ),
                    filterPresetId = filterState.filterPresetId,
                    filterIntensity = filterState.filterIntensity,
                    effectPresetId = filterState.effectPresetId,
                    effectIntensity = filterState.effectIntensity,
                    brightness = clipAdj.brightness,
                    contrast = 1.0f + clipAdj.contrast,
                    saturation = 1.0f + clipAdj.saturation,
                    panX = clipTr.panX,
                    panY = clipTr.panY,
                    userScale = clipTr.scale.coerceIn(0.1f, 10.0f),
                    rotationDeg = clipTr.rotationDeg,
                    isFlippedH = clipTr.isFlippedH,
                    isFlippedV = false,
                    customCropEnabled = clipTr.customCropEnabled,
                    targetCropAspect = resolveTargetCropAspect(clipTr.cropAspectMode),
                    colorAdjust = NativeSnapshotColorAdjust(
                        brightness = clipAdj.brightness,
                        contrast = clipAdj.contrast,
                        saturation = clipAdj.saturation,
                        exposure = clipAdj.exposure,
                        warmth = clipAdj.warmth,
                        tint = clipAdj.tint,
                        highlights = clipAdj.highlights,
                        shadows = clipAdj.shadows,
                        sharpness = clipAdj.sharpness,
                        vignette = clipAdj.vignette,
                        clarity = clipAdj.clarity,
                        uhd = clipAdj.sharpPlus
                    ),
                    background = mapBackground(clipBg),
                    chromaKey = NativeSnapshotChromaKey(
                        enabled = clipChroma.enabled,
                        keyColorArgb = clipChroma.colorArgb,
                        threshold = clipChroma.threshold,
                        shadow = clipChroma.shadow
                    ),
                    mask = mainMask,
                    animation = mainAnim,
                    keyframes = mainKeyframes,
                    timeSegments = mainTimeSegs,
                    blendMode = 0
                )
            )

            if (!clip.isStill && !isFreeze && clip.path.isNotBlank()) {
                audioItems.add(
                    NativeSnapshotAudioItem(
                        itemId = itemId,
                        stableKey = clip.id,
                        mediaUri = clip.path,
                        timelineStartUs = startUs,
                        timelineEndUs = endUs,
                        sourceStartUs = srcStartUs,
                        sourceEndUs = srcEndUs,
                        speedNum = speedNum,
                        speedDen = speedDen,
                        isFreeze = isFreeze,
                        volume = clipVol,
                        muted = clipMuted,
                        fadeInUs = 0L,
                        fadeOutUs = 0L,
                        trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN,
                        timeSegments = mainTimeSegs,
                        audioDsp = clipDsp,
                        volumeKeyframes = clipVolKfs
                    )
                )
            }

            if (i < n - 1) {
                val dMs = overlapMs[i]
                if (dMs > 0L) {
                    val transStartUs = msToUs(endMs - dMs)
                    val transEndUs = endUs
                    val resolvedGlType = resolveTransitionGlType(
                        transitionType = transitions[i].type,
                        junctionOverrideType = junctionTransitionTypes[i] ?: -1
                    )
                    if (resolvedGlType > 0) {
                        transitionItems.add(
                            NativeSnapshotTransitionItem(
                                junctionIndex = i,
                                typeGlId = resolvedGlType,
                                durationUs = msToUs(dMs),
                                timelineStartUs = transStartUs,
                                timelineEndUs = transEndUs
                            )
                        )
                    }
                }
                cursorMs = endMs - dMs
            } else {
                cursorMs = endMs
            }
        }

        val totalDurationUs = if (n == 0) 0L else msToUs(cursorMs)

        // Preserve ALL valid PiP video overlays in Snapshot v5 so long timelines with 5+ sequential PiPs
        // are dynamically windowed across surface slots 1..4 in preview and decoded cleanly in export.
        val videoOverlays = overlays.asSequence()
            .filter { it.type == LayerType.VIDEO && it.mediaPath.isNotBlank() && it.isValid() }
            .sortedBy { it.zIndex }
            .toList()

        val overlayItems = ArrayList<NativeSnapshotVideoItem>(videoOverlays.size)
        for (ov in videoOverlays) {
            val itemId = stableItemId(isMain = false, stableKey = ov.id)
            val safeSpeed = if (ov.speed.isFinite() && ov.speed > 0.01f) {
                ov.speed.coerceIn(NativeAudioTrackSpec.MIN_SPEED, NativeAudioTrackSpec.MAX_SPEED)
            } else {
                1.0f
            }
            val speedNum = (safeSpeed * 1000f).roundToInt().coerceAtLeast(1)
            val speedDen = 1000
            val durUs = (ov.endUs - ov.startUs).coerceAtLeast(1L)
            val srcStartUs = ov.sourceInUs.coerceAtLeast(0L)
            val srcEndUs = srcStartUs + (durUs * speedNum / speedDen)
            val tr = ov.transform

            overlayItems.add(
                NativeSnapshotVideoItem(
                    itemId = itemId,
                    stableKey = ov.id,
                    mediaUri = ov.mediaPath,
                    isMain = false,
                    zOrder = ov.zIndex,
                    timelineStartUs = ov.startUs.coerceAtLeast(0L),
                    timelineEndUs = ov.endUs.coerceAtLeast(ov.startUs + 1L),
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = false,
                    displayWidth = ov.intrinsicWidth,
                    displayHeight = ov.intrinsicHeight,
                    rotation = 0,
                    frameRate = 30,
                    isStill = false,
                    transform = NativeSlotTransform(
                        centerX = 0.5f + tr.panX,
                        centerY = 0.5f + tr.panY,
                        scaleX = tr.scale,
                        scaleY = tr.scale,
                        rotationRad = Math.toRadians(tr.rotationDeg.toDouble()).toFloat(),
                        cropL = ov.cropLeft,
                        cropT = ov.cropTop,
                        cropR = ov.cropRight,
                        cropB = ov.cropBottom,
                        opacity = tr.opacity,
                        visible = true
                    ),
                    filterPresetId = ov.filterPresetId,
                    filterIntensity = ov.filterIntensity,
                    effectPresetId = ov.effectPresetId,
                    effectIntensity = ov.effectIntensity,
                    brightness = ov.adjustBrightness + ov.colorAdjust.brightness,
                    contrast = ov.adjustContrast + ov.colorAdjust.contrast,
                    saturation = ov.adjustSaturation + ov.colorAdjust.saturation,
                    panX = tr.panX,
                    panY = tr.panY,
                    userScale = tr.scale,
                    rotationDeg = tr.rotationDeg,
                    isFlippedH = tr.isFlippedH,
                    colorAdjust = NativeSnapshotColorAdjust(
                        brightness = ov.adjustBrightness + ov.colorAdjust.brightness,
                        contrast = (ov.adjustContrast - 1.0f) + ov.colorAdjust.contrast,
                        saturation = (ov.adjustSaturation - 1.0f) + ov.colorAdjust.saturation,
                        exposure = ov.colorAdjust.exposure,
                        warmth = ov.colorAdjust.warmth,
                        tint = ov.colorAdjust.tint,
                        highlights = ov.colorAdjust.highlights,
                        shadows = ov.colorAdjust.shadows,
                        sharpness = ov.colorAdjust.sharpness,
                        vignette = ov.colorAdjust.vignette,
                        clarity = ov.adjustClarity + ov.colorAdjust.clarity,
                        uhd = ov.adjustUhd + ov.colorAdjust.sharpPlus
                    ),
                    chromaKey = NativeSnapshotChromaKey(
                        enabled = ov.chromaEnabled,
                        keyColorArgb = ov.chromaColorArgb,
                        threshold = ov.chromaThreshold,
                        shadow = ov.chromaBlend
                    ),
                    mask = NativeSnapshotMask(
                        type = ov.maskType,
                        feather = ov.maskFeather.coerceIn(0f, 1f),
                        invert = ov.maskInvert,
                        centerX = ov.maskCenterX.coerceIn(0f, 1f),
                        centerY = ov.maskCenterY.coerceIn(0f, 1f),
                        width = ov.maskWidth.coerceIn(0.1f, 2f),
                        height = ov.maskHeight.coerceIn(0.1f, 2f),
                        rotationDeg = ov.maskRotationDeg.coerceIn(-180f, 180f),
                        cornerRadius = ov.maskCornerRadius.coerceIn(0f, 0.5f)
                    ),
                    animation = NativeSnapshotAnimation(
                        inType = ov.animInType,
                        inDurationUs = ov.animInDurationUs.coerceAtLeast(0L),
                        outType = ov.animOutType,
                        outDurationUs = ov.animOutDurationUs.coerceAtLeast(0L),
                        loopType = ov.animLoopType,
                        loopDurationUs = ov.animLoopDurationUs.coerceAtLeast(0L)
                    ),
                    keyframes = mapKeyframes(ov.keyframes),
                    blendMode = ov.blendMode.id
                )
            )

            val pipVolKfs = AudioVolumeKeyframeMath.sanitizeList(ov.volumeKeyframes)
            audioItems.add(
                NativeSnapshotAudioItem(
                    itemId = itemId,
                    stableKey = ov.id,
                    mediaUri = ov.mediaPath,
                    timelineStartUs = ov.startUs.coerceAtLeast(0L),
                    timelineEndUs = ov.endUs.coerceAtLeast(ov.startUs + 1L),
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = false,
                    volume = ov.volume,
                    muted = ov.volume <= 0.001f && pipVolKfs.none { it.volume > 0.001f },
                    fadeInUs = ov.fadeInUs.coerceAtLeast(0L),
                    fadeOutUs = ov.fadeOutUs.coerceAtLeast(0L),
                    trackKind = NativeAudioTrackSpec.TRACK_KIND_PIP,
                    audioDsp = ov.audioDsp.sanitized(),
                    volumeKeyframes = pipVolKfs
                )
            )
        }

        // Dedicated LayerType.AUDIO tracks (unlimited — voiceovers, BGM, SFX)
        val audioOverlays = overlays.asSequence()
            .filter { it.type == LayerType.AUDIO && it.mediaPath.isNotBlank() && it.isValid() }
            .sortedWith(compareBy<OverlayItem> { it.laneIndex }.thenBy { it.startUs }.thenBy { it.id })
            .toList()

        for (aud in audioOverlays) {
            val itemId = stableItemId(isMain = false, stableKey = "audio:${aud.id}")
            val safeSpeed = if (aud.speed.isFinite() && aud.speed > 0.01f) {
                aud.speed.coerceIn(NativeAudioTrackSpec.MIN_SPEED, NativeAudioTrackSpec.MAX_SPEED)
            } else {
                1.0f
            }
            val speedNum = (safeSpeed * 1000f).roundToInt().coerceAtLeast(1)
            val speedDen = 1000
            val durUs = (aud.endUs - aud.startUs).coerceAtLeast(1L)
            val srcStartUs = aud.sourceInUs.coerceAtLeast(0L)
            val srcEndUs = srcStartUs + (durUs * speedNum / speedDen)

            val audVolKfs = AudioVolumeKeyframeMath.sanitizeList(aud.volumeKeyframes)
            audioItems.add(
                NativeSnapshotAudioItem(
                    itemId = itemId,
                    stableKey = aud.id,
                    mediaUri = aud.mediaPath,
                    timelineStartUs = aud.startUs.coerceAtLeast(0L),
                    timelineEndUs = aud.endUs.coerceAtLeast(aud.startUs + 1L),
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = false,
                    volume = aud.volume.coerceIn(NativeAudioTrackSpec.MIN_VOLUME, NativeAudioTrackSpec.MAX_VOLUME),
                    muted = aud.volume <= 0.001f && audVolKfs.none { it.volume > 0.001f },
                    fadeInUs = aud.fadeInUs.coerceAtLeast(0L),
                    fadeOutUs = aud.fadeOutUs.coerceAtLeast(0L),
                    trackKind = NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
                    animation = NativeSnapshotAnimation(
                        inType = aud.animInType,
                        inDurationUs = aud.animInDurationUs.coerceAtLeast(0L),
                        outType = aud.animOutType,
                        outDurationUs = aud.animOutDurationUs.coerceAtLeast(0L),
                        loopType = aud.animLoopType,
                        loopDurationUs = aud.animLoopDurationUs.coerceAtLeast(0L)
                    ),
                    audioDsp = aud.audioDsp.sanitized(),
                    volumeKeyframes = audVolKfs
                )
            )
        }

        // Overlay-lane Filter & Visual Effect tracks (LayerType.FILTER / LayerType.EFFECT)
        val overlayEffects = overlays.asSequence()
            .filter { (it.type == LayerType.FILTER || it.type == LayerType.EFFECT) && it.isValid() }
            .sortedWith(compareBy<OverlayItem> { it.zIndex }.thenBy { it.startUs }.thenBy { it.id })
            .map { item ->
                val isEffect = item.type == LayerType.EFFECT
                val presetId = if (isEffect) item.effectPresetId else item.filterPresetId
                val intensity = if (isEffect) {
                    if (item.effectPresetId == 0) 0f else item.effectIntensity
                } else {
                    if (item.filterPresetId == 0) 0f else item.filterIntensity
                }
                NativeSnapshotOverlayEffectItem(
                    itemId = stableItemId(isMain = false, stableKey = "fx:${item.id}"),
                    stableKey = item.id,
                    isEffect = isEffect,
                    zIndex = item.zIndex,
                    timelineStartUs = item.startUs.coerceAtLeast(0L),
                    timelineEndUs = item.endUs.coerceAtLeast(item.startUs + 1L),
                    presetId = presetId,
                    intensity = intensity.coerceIn(0f, 1f),
                    animation = NativeSnapshotAnimation(
                        inType = item.animInType,
                        inDurationUs = item.animInDurationUs.coerceAtLeast(0L),
                        outType = item.animOutType,
                        outDurationUs = item.animOutDurationUs.coerceAtLeast(0L),
                        loopType = item.animLoopType,
                        loopDurationUs = item.animLoopDurationUs.coerceAtLeast(0L)
                    )
                )
            }
            .toList()

        // Graphic & Mosaic overlays (TEXT, STICKER, IMAGE, MOSAIC) sorted back-to-front by zIndex
        val graphicOverlays = overlays.asSequence()
            .filter {
                (it.type == LayerType.TEXT ||
                    it.type == LayerType.STICKER ||
                    it.type == LayerType.IMAGE ||
                    it.type == LayerType.MOSAIC) && it.isValid()
            }
            .sortedWith(compareBy<OverlayItem> { it.zIndex }.thenBy { it.startUs }.thenBy { it.id })
            .map { ov ->
                val kind = when (ov.type) {
                    LayerType.TEXT -> NativeSnapshotGraphicOverlayItem.KIND_TEXT
                    LayerType.STICKER -> NativeSnapshotGraphicOverlayItem.KIND_STICKER
                    LayerType.IMAGE -> NativeSnapshotGraphicOverlayItem.KIND_IMAGE
                    else -> NativeSnapshotGraphicOverlayItem.KIND_MOSAIC
                }
                val tr = ov.transform
                NativeSnapshotGraphicOverlayItem(
                    itemId = stableItemId(isMain = false, stableKey = "gfx:${ov.id}"),
                    stableKey = ov.id,
                    layerKind = kind,
                    contentHash = computeOverlayContentHash(ov),
                    zOrder = ov.zIndex,
                    timelineStartUs = ov.startUs.coerceAtLeast(0L),
                    timelineEndUs = ov.endUs.coerceAtLeast(ov.startUs + 1L),
                    intrinsicWidth = ov.intrinsicWidth.coerceAtLeast(0),
                    intrinsicHeight = ov.intrinsicHeight.coerceAtLeast(0),
                    panX = tr.panX,
                    panY = tr.panY,
                    userScale = tr.scale,
                    rotationDeg = tr.rotationDeg,
                    opacity = tr.opacity.coerceIn(0f, 1f),
                    visible = true,
                    isFlippedH = tr.isFlippedH,
                    isFlippedV = false,
                    cropL = ov.cropLeft,
                    cropT = ov.cropTop,
                    cropR = ov.cropRight,
                    cropB = ov.cropBottom,
                    mask = NativeSnapshotMask(
                        type = ov.maskType,
                        feather = ov.maskFeather.coerceIn(0f, 1f),
                        invert = ov.maskInvert,
                        centerX = ov.maskCenterX.coerceIn(0f, 1f),
                        centerY = ov.maskCenterY.coerceIn(0f, 1f),
                        width = ov.maskWidth.coerceIn(0.1f, 2f),
                        height = ov.maskHeight.coerceIn(0.1f, 2f),
                        rotationDeg = ov.maskRotationDeg.coerceIn(-180f, 180f),
                        cornerRadius = ov.maskCornerRadius.coerceIn(0f, 0.5f)
                    ),
                    chromaKey = NativeSnapshotChromaKey(
                        enabled = ov.chromaEnabled,
                        keyColorArgb = ov.chromaColorArgb,
                        threshold = ov.chromaThreshold,
                        shadow = ov.chromaBlend
                    ),
                    colorAdjust = NativeSnapshotColorAdjust(
                        brightness = ov.adjustBrightness + ov.colorAdjust.brightness,
                        contrast = (ov.adjustContrast - 1.0f) + ov.colorAdjust.contrast,
                        saturation = (ov.adjustSaturation - 1.0f) + ov.colorAdjust.saturation,
                        exposure = ov.colorAdjust.exposure,
                        warmth = ov.colorAdjust.warmth,
                        tint = ov.colorAdjust.tint,
                        highlights = ov.colorAdjust.highlights,
                        shadows = ov.colorAdjust.shadows,
                        sharpness = ov.colorAdjust.sharpness,
                        vignette = ov.colorAdjust.vignette,
                        clarity = ov.adjustClarity + ov.colorAdjust.clarity,
                        uhd = ov.adjustUhd + ov.colorAdjust.sharpPlus
                    ),
                    mosaic = NativeSnapshotMosaic(
                        style = ov.mosaicStyle,
                        intensity = ov.mosaicIntensity,
                        feather = ov.mosaicFeather
                    ),
                    animation = NativeSnapshotAnimation(
                        inType = ov.animInType,
                        inDurationUs = ov.animInDurationUs.coerceAtLeast(0L),
                        outType = ov.animOutType,
                        outDurationUs = ov.animOutDurationUs.coerceAtLeast(0L),
                        loopType = ov.animLoopType,
                        loopDurationUs = ov.animLoopDurationUs.coerceAtLeast(0L)
                    ),
                    keyframes = mapKeyframes(ov.keyframes),
                    blendMode = ov.blendMode.id
                )
            }
            .toList()

        return NativeTimelineSnapshotData(
            version = version,
            totalDurationUs = totalDurationUs,
            canvasWidth = canvasW,
            canvasHeight = canvasH,
            canvasFps = canvasFps,
            mainClips = mainItems,
            overlayClips = overlayItems,
            audioItems = audioItems,
            transitions = transitionItems,
            overlayEffects = overlayEffects,
            graphicOverlays = graphicOverlays
        )
    }

    private fun mapKeyframes(keyframes: List<OverlayKeyframe>): List<NativeSnapshotKeyframe> {
        if (keyframes.isEmpty()) return emptyList()
        return keyframes.map { kf ->
            NativeSnapshotKeyframe(
                offsetUs = kf.offsetUs.coerceAtLeast(0L),
                panX = kf.panX,
                panY = kf.panY,
                scale = kf.scale,
                rotationDeg = kf.rotationDeg,
                opacity = kf.opacity.coerceIn(0f, 1f)
            )
        }
    }

    /**
     * Pure Kotlin mirror of `NativeTimelineGraph::computeDiff` so `NativePreviewController`
     * attaches/detaches ONLY `Added`, `Removed`, or `MediaChanged` video layers without ever
     * tearing down decoders on trim/speed/transform/color/filter/effect/background/transition edits.
     */
    fun computeIncrementalVideoDiff(
        prev: NativeTimelineSnapshotData?,
        next: NativeTimelineSnapshotData
    ): List<IncrementalVideoDiffEntry> {
        fun keyOf(item: NativeSnapshotVideoItem): String =
            (if (item.isMain) "M:" else "O:") + item.stableKey

        val prevMap = LinkedHashMap<String, NativeSnapshotVideoItem>()
        if (prev != null) {
            prev.mainClips.forEach { prevMap.putIfAbsent(keyOf(it), it) }
            prev.overlayClips.forEach { prevMap.putIfAbsent(keyOf(it), it) }
        }

        val nextMap = LinkedHashMap<String, NativeSnapshotVideoItem>()
        next.mainClips.forEach { nextMap.putIfAbsent(keyOf(it), it) }
        next.overlayClips.forEach { nextMap.putIfAbsent(keyOf(it), it) }

        val changes = ArrayList<IncrementalVideoDiffEntry>()

        for ((key, prevItem) in prevMap) {
            if (!nextMap.containsKey(key)) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = prevItem.itemId,
                        stableKey = prevItem.stableKey,
                        isMain = prevItem.isMain,
                        kind = IncrementalVideoDiffKind.REMOVED,
                        item = null
                    )
                )
            }
        }

        for ((key, nextItem) in nextMap) {
            val prevItem = prevMap[key]
            if (prevItem == null) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = nextItem.itemId,
                        stableKey = nextItem.stableKey,
                        isMain = nextItem.isMain,
                        kind = IncrementalVideoDiffKind.ADDED,
                        item = nextItem
                    )
                )
            } else if (!prevItem.hasSameMediaIdentity(nextItem)) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = nextItem.itemId,
                        stableKey = nextItem.stableKey,
                        isMain = nextItem.isMain,
                        kind = IncrementalVideoDiffKind.MEDIA_CHANGED,
                        item = nextItem
                    )
                )
            } else if (!prevItem.hasSameTimingOrParams(nextItem)) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = nextItem.itemId,
                        stableKey = nextItem.stableKey,
                        isMain = nextItem.isMain,
                        kind = IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY,
                        item = nextItem
                    )
                )
            }
        }
        return changes
    }

    /**
     * Serializes [snapshot] into a little-endian direct [ByteBuffer] matching
     * `NativeTimelineSnapshot::deserialize` (wire format v3).
     */
    fun serializeToDirectBuffer(
        snapshot: NativeTimelineSnapshotData,
        reuseBuffer: ByteBuffer? = null
    ): Pair<ByteBuffer, Int> {
        val neededBytes = estimateSizeBytes(snapshot)
        val buf = if (reuseBuffer != null && reuseBuffer.isDirect && reuseBuffer.capacity() >= neededBytes) {
            reuseBuffer.clear()
            reuseBuffer.order(ByteOrder.LITTLE_ENDIAN)
            reuseBuffer
        } else {
            ByteBuffer.allocateDirect(maxOf(neededBytes, 4096)).order(ByteOrder.LITTLE_ENDIAN)
        }

        // Header (60 bytes for v4)
        buf.putInt(WIRE_MAGIC)
        buf.putInt(WIRE_FORMAT_VERSION)
        buf.putLong(snapshot.version)
        buf.putLong(snapshot.totalDurationUs)
        buf.putInt(snapshot.canvasWidth)
        buf.putInt(snapshot.canvasHeight)
        buf.putFloat(snapshot.canvasFps)
        buf.putInt(snapshot.mainClips.size)
        buf.putInt(snapshot.overlayClips.size)
        buf.putInt(snapshot.audioItems.size)
        buf.putInt(snapshot.transitions.size)
        buf.putInt(snapshot.overlayEffects.size)
        buf.putInt(snapshot.graphicOverlays.size)

        for (item in snapshot.mainClips) {
            writeVideoItem(buf, item)
        }
        for (item in snapshot.overlayClips) {
            writeVideoItem(buf, item)
        }
        for (item in snapshot.audioItems) {
            writeAudioItem(buf, item)
        }
        for (tr in snapshot.transitions) {
            buf.putInt(tr.junctionIndex)
            buf.putInt(tr.typeGlId)
            buf.putLong(tr.durationUs)
            buf.putLong(tr.timelineStartUs)
            buf.putLong(tr.timelineEndUs)
        }
        for (fx in snapshot.overlayEffects) {
            buf.putInt(fx.itemId)
            writeString(buf, fx.stableKey)
            buf.put(if (fx.isEffect) 1.toByte() else 0.toByte())
            buf.putInt(fx.zIndex)
            buf.putLong(fx.timelineStartUs)
            buf.putLong(fx.timelineEndUs)
            buf.putInt(fx.presetId)
            buf.putFloat(fx.intensity)
            writeAnimationSpec(buf, fx.animation)
        }
        for (gfx in snapshot.graphicOverlays) {
            writeGraphicOverlayItem(buf, gfx)
        }

        val written = buf.position()
        buf.flip()
        return buf to written
    }

    /**
     * Pure Kotlin binary deserializer mirroring C++ `NativeTimelineSnapshot::deserialize`
     * (supports wire formats v1, v2, v3, v4, and v5) for deterministic JVM round-trip verification.
     */
    fun deserializeFromBuffer(buffer: ByteBuffer): NativeTimelineSnapshotData? {
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        if (dup.remaining() < 32) return null

        val magic = dup.int
        if (magic != WIRE_MAGIC) return null
        val formatVer = dup.int
        if (formatVer != WIRE_FORMAT_VERSION_V1 &&
            formatVer != WIRE_FORMAT_VERSION_V2 &&
            formatVer != WIRE_FORMAT_VERSION_V3 &&
            formatVer != WIRE_FORMAT_VERSION_V4 &&
            formatVer != WIRE_FORMAT_VERSION_V5 &&
            formatVer != WIRE_FORMAT_VERSION
        ) {
            return null
        }

        val version = dup.long
        val totalDurationUs = dup.long
        val canvasWidth = dup.int
        val canvasHeight = dup.int
        val canvasFps = dup.float
        val mainCount = dup.int
        val overlayCount = dup.int
        val audioCount = dup.int
        val transitionCount = dup.int
        val overlayEffectCount = if (formatVer >= WIRE_FORMAT_VERSION_V3) dup.int else 0
        val graphicOverlayCount = if (formatVer >= WIRE_FORMAT_VERSION_V4) dup.int else 0

        fun readStr(): String {
            val len = dup.int
            val bytes = ByteArray(len)
            dup.get(bytes)
            return String(bytes, StandardCharsets.UTF_8)
        }

        fun readVideo(): NativeSnapshotVideoItem {
            val itemId = dup.int
            val stableKey = readStr()
            val mediaUri = readStr()
            val isMain = dup.get().toInt() != 0
            val zOrder = dup.int
            val timelineStartUs = dup.long
            val timelineEndUs = dup.long
            val segCount = dup.int
            var srcStart = 0L
            var srcEnd = 0L
            var speedNum = 1
            var speedDen = 1
            var isFreeze = false
            val parsedSegments = ArrayList<NativeSnapshotTimeSegment>(segCount.coerceAtLeast(0))
            for (s in 0 until segCount) {
                val ls = dup.long
                val le = dup.long
                val ss = dup.long
                val se = dup.long
                val sn = dup.int
                val sd = dup.int
                val fr = dup.get().toInt() != 0
                parsedSegments.add(
                    NativeSnapshotTimeSegment(
                        localTimelineStartUs = ls,
                        localTimelineEndUs = le,
                        sourceStartUs = ss,
                        sourceEndUs = se,
                        speedNum = sn,
                        speedDen = sd,
                        isFreeze = fr
                    )
                )
                if (s == 0) {
                    srcStart = ss
                    srcEnd = se
                    speedNum = sn
                    speedDen = sd
                    isFreeze = fr
                }
            }
            val timeSegments = if (parsedSegments.size > 1) parsedSegments else emptyList()
            val displayWidth = dup.int
            val displayHeight = dup.int
            val rotation = dup.int
            val frameRate = dup.int
            val isStill = dup.get().toInt() != 0
            val tr = NativeSlotTransform(
                centerX = dup.float,
                centerY = dup.float,
                scaleX = dup.float,
                scaleY = dup.float,
                rotationRad = dup.float,
                cropL = dup.float,
                cropT = dup.float,
                cropR = dup.float,
                cropB = dup.float,
                opacity = dup.float,
                visible = dup.get().toInt() != 0
            )
            val filterPresetId = dup.int
            val filterIntensity = dup.float
            val effectPresetId = dup.int
            val effectIntensity = dup.float
            val brightness = dup.float
            val contrast = dup.float
            val saturation = dup.float

            fun readMask(): NativeSnapshotMask = NativeSnapshotMask(
                type = dup.int,
                feather = dup.float,
                invert = dup.get().toInt() != 0
            )

            fun readAnimation(): NativeSnapshotAnimation = NativeSnapshotAnimation(
                inType = dup.int,
                inDurationUs = dup.long,
                outType = dup.int,
                outDurationUs = dup.long,
                loopType = dup.int,
                loopDurationUs = dup.long
            )

            fun readKeyframes(): List<NativeSnapshotKeyframe> {
                val count = dup.int
                return List(count) {
                    NativeSnapshotKeyframe(
                        offsetUs = dup.long,
                        panX = dup.float,
                        panY = dup.float,
                        scale = dup.float,
                        rotationDeg = dup.float,
                        opacity = dup.float
                    )
                }
            }

            if (formatVer >= WIRE_FORMAT_VERSION_V3) {
                val panX = dup.float
                val panY = dup.float
                val userScale = dup.float
                val rotationDeg = dup.float
                val isFlippedH = dup.get().toInt() != 0
                val isFlippedV = dup.get().toInt() != 0
                val customCropEnabled = dup.get().toInt() != 0
                val targetCropAspect = dup.float
                val colorAdjust = NativeSnapshotColorAdjust(
                    brightness = dup.float,
                    contrast = dup.float,
                    saturation = dup.float,
                    exposure = dup.float,
                    warmth = dup.float,
                    tint = dup.float,
                    highlights = dup.float,
                    shadows = dup.float,
                    sharpness = dup.float,
                    vignette = dup.float,
                    clarity = dup.float,
                    uhd = dup.float
                )
                val bg = NativeSnapshotBackground(
                    mode = dup.int,
                    colorArgb = dup.int,
                    blurLevel = dup.float,
                    gradientIndex = dup.int
                )
                val chroma = NativeSnapshotChromaKey(
                    enabled = dup.get().toInt() != 0,
                    keyColorArgb = dup.int,
                    threshold = dup.float,
                    shadow = dup.float
                )
                val baseMask = if (formatVer >= WIRE_FORMAT_VERSION_V4) readMask() else NativeSnapshotMask()
                val animation = if (formatVer >= WIRE_FORMAT_VERSION_V4) readAnimation() else NativeSnapshotAnimation()
                val keyframes = if (formatVer >= WIRE_FORMAT_VERSION_V4) readKeyframes() else emptyList()
                val blendMode = if (formatVer >= WIRE_FORMAT_VERSION) dup.int else 0
                val mask = if (formatVer >= WIRE_FORMAT_VERSION) {
                    baseMask.copy(
                        centerX = dup.float,
                        centerY = dup.float,
                        width = dup.float,
                        height = dup.float,
                        rotationDeg = dup.float,
                        cornerRadius = dup.float
                    )
                } else {
                    baseMask
                }
                return NativeSnapshotVideoItem(
                    itemId = itemId,
                    stableKey = stableKey,
                    mediaUri = mediaUri,
                    isMain = isMain,
                    zOrder = zOrder,
                    timelineStartUs = timelineStartUs,
                    timelineEndUs = timelineEndUs,
                    sourceStartUs = srcStart,
                    sourceEndUs = srcEnd,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = isFreeze,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    rotation = rotation,
                    frameRate = frameRate,
                    isStill = isStill,
                    transform = tr,
                    filterPresetId = filterPresetId,
                    filterIntensity = filterIntensity,
                    effectPresetId = effectPresetId,
                    effectIntensity = effectIntensity,
                    brightness = brightness,
                    contrast = contrast,
                    saturation = saturation,
                    panX = panX,
                    panY = panY,
                    userScale = userScale,
                    rotationDeg = rotationDeg,
                    isFlippedH = isFlippedH,
                    isFlippedV = isFlippedV,
                    customCropEnabled = customCropEnabled,
                    targetCropAspect = targetCropAspect,
                    colorAdjust = colorAdjust,
                    background = bg,
                    chromaKey = chroma,
                    mask = mask,
                    animation = animation,
                    keyframes = keyframes,
                    timeSegments = timeSegments,
                    blendMode = blendMode
                )
            }

            return NativeSnapshotVideoItem(
                itemId = itemId,
                stableKey = stableKey,
                mediaUri = mediaUri,
                isMain = isMain,
                zOrder = zOrder,
                timelineStartUs = timelineStartUs,
                timelineEndUs = timelineEndUs,
                sourceStartUs = srcStart,
                sourceEndUs = srcEnd,
                speedNum = speedNum,
                speedDen = speedDen,
                isFreeze = isFreeze,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                rotation = rotation,
                frameRate = frameRate,
                isStill = isStill,
                transform = tr,
                filterPresetId = filterPresetId,
                filterIntensity = filterIntensity,
                effectPresetId = effectPresetId,
                effectIntensity = effectIntensity,
                brightness = brightness,
                contrast = contrast,
                saturation = saturation,
                colorAdjust = NativeSnapshotColorAdjust(
                    brightness = brightness,
                    contrast = contrast - 1.0f,
                    saturation = saturation - 1.0f
                )
            )
        }

        val mainClips = List(mainCount) { readVideo() }
        val overlayClips = List(overlayCount) { readVideo() }
        fun readAnimationShared(): NativeSnapshotAnimation = NativeSnapshotAnimation(
            inType = dup.int,
            inDurationUs = dup.long,
            outType = dup.int,
            outDurationUs = dup.long,
            loopType = dup.int,
            loopDurationUs = dup.long
        )

        val audioItems = List(audioCount) {
            val itemId = dup.int
            val stableKey = readStr()
            val mediaUri = readStr()
            val startUs = dup.long
            val endUs = dup.long
            val segCount = dup.int
            var srcStart = 0L
            var srcEnd = 0L
            var speedNum = 1
            var speedDen = 1
            var isFreeze = false
            val parsedSegments = ArrayList<NativeSnapshotTimeSegment>(segCount.coerceAtLeast(0))
            for (s in 0 until segCount) {
                val ls = dup.long
                val le = dup.long
                val ss = dup.long
                val se = dup.long
                val sn = dup.int
                val sd = dup.int
                val fr = dup.get().toInt() != 0
                parsedSegments.add(
                    NativeSnapshotTimeSegment(
                        localTimelineStartUs = ls,
                        localTimelineEndUs = le,
                        sourceStartUs = ss,
                        sourceEndUs = se,
                        speedNum = sn,
                        speedDen = sd,
                        isFreeze = fr
                    )
                )
                if (s == 0) {
                    srcStart = ss; srcEnd = se; speedNum = sn; speedDen = sd; isFreeze = fr
                }
            }
            val volume = dup.float
            val muted = dup.get().toInt() != 0
            val fadeInUs = dup.long
            val fadeOutUs = dup.long
            val trackKind = if (formatVer >= WIRE_FORMAT_VERSION_V2) dup.int else NativeAudioTrackSpec.TRACK_KIND_MAIN
            val animation = if (formatVer >= WIRE_FORMAT_VERSION_V5) readAnimationShared() else NativeSnapshotAnimation()
            NativeSnapshotAudioItem(
                itemId = itemId,
                stableKey = stableKey,
                mediaUri = mediaUri,
                timelineStartUs = startUs,
                timelineEndUs = endUs,
                sourceStartUs = srcStart,
                sourceEndUs = srcEnd,
                speedNum = speedNum,
                speedDen = speedDen,
                isFreeze = isFreeze,
                volume = volume,
                muted = muted,
                fadeInUs = fadeInUs,
                fadeOutUs = fadeOutUs,
                trackKind = trackKind,
                animation = animation,
                timeSegments = if (parsedSegments.size > 1) parsedSegments else emptyList()
            )
        }
        val transitions = List(transitionCount) {
            NativeSnapshotTransitionItem(
                junctionIndex = dup.int,
                typeGlId = dup.int,
                durationUs = dup.long,
                timelineStartUs = dup.long,
                timelineEndUs = dup.long
            )
        }
        val overlayEffects = List(overlayEffectCount) {
            val itemId = dup.int
            val stableKey = readStr()
            val isEffect = dup.get().toInt() != 0
            val zIndex = dup.int
            val timelineStartUs = dup.long
            val timelineEndUs = dup.long
            val presetId = dup.int
            val intensity = dup.float
            val animation = if (formatVer >= WIRE_FORMAT_VERSION_V5) readAnimationShared() else NativeSnapshotAnimation()
            NativeSnapshotOverlayEffectItem(
                itemId = itemId,
                stableKey = stableKey,
                isEffect = isEffect,
                zIndex = zIndex,
                timelineStartUs = timelineStartUs,
                timelineEndUs = timelineEndUs,
                presetId = presetId,
                intensity = intensity,
                animation = animation
            )
        }
        val graphicOverlays = List(graphicOverlayCount) {
            val itemId = dup.int
            val stableKey = readStr()
            val layerKind = dup.int
            val contentHash = dup.long
            val zOrder = dup.int
            val startUs = dup.long
            val endUs = dup.long
            val intrinsicW = dup.int
            val intrinsicH = dup.int
            val panX = dup.float
            val panY = dup.float
            val userScale = dup.float
            val rotationDeg = dup.float
            val opacity = dup.float
            val visible = dup.get().toInt() != 0
            val isFlippedH = dup.get().toInt() != 0
            val isFlippedV = dup.get().toInt() != 0
            val cropL = dup.float
            val cropT = dup.float
            val cropR = dup.float
            val cropB = dup.float
            val baseMask = NativeSnapshotMask(
                type = dup.int,
                feather = dup.float,
                invert = dup.get().toInt() != 0
            )
            val chroma = NativeSnapshotChromaKey(
                enabled = dup.get().toInt() != 0,
                keyColorArgb = dup.int,
                threshold = dup.float,
                shadow = dup.float
            )
            val colorAdjust = NativeSnapshotColorAdjust(
                brightness = dup.float,
                contrast = dup.float,
                saturation = dup.float,
                exposure = dup.float,
                warmth = dup.float,
                tint = dup.float,
                highlights = dup.float,
                shadows = dup.float,
                sharpness = dup.float,
                vignette = dup.float,
                clarity = dup.float,
                uhd = dup.float
            )
            val mosaic = NativeSnapshotMosaic(
                style = dup.int,
                intensity = dup.float,
                feather = dup.float
            )
            val anim = NativeSnapshotAnimation(
                inType = dup.int,
                inDurationUs = dup.long,
                outType = dup.int,
                outDurationUs = dup.long,
                loopType = dup.int,
                loopDurationUs = dup.long
            )
            val kfCount = dup.int
            val kfs = List(kfCount) {
                NativeSnapshotKeyframe(
                    offsetUs = dup.long,
                    panX = dup.float,
                    panY = dup.float,
                    scale = dup.float,
                    rotationDeg = dup.float,
                    opacity = dup.float
                )
            }
            val blendMode = if (formatVer >= WIRE_FORMAT_VERSION) dup.int else 0
            val mask = if (formatVer >= WIRE_FORMAT_VERSION) {
                baseMask.copy(
                    centerX = dup.float,
                    centerY = dup.float,
                    width = dup.float,
                    height = dup.float,
                    rotationDeg = dup.float,
                    cornerRadius = dup.float
                )
            } else {
                baseMask
            }
            NativeSnapshotGraphicOverlayItem(
                itemId = itemId,
                stableKey = stableKey,
                layerKind = layerKind,
                contentHash = contentHash,
                zOrder = zOrder,
                timelineStartUs = startUs,
                timelineEndUs = endUs,
                intrinsicWidth = intrinsicW,
                intrinsicHeight = intrinsicH,
                panX = panX,
                panY = panY,
                userScale = userScale,
                rotationDeg = rotationDeg,
                opacity = opacity,
                visible = visible,
                isFlippedH = isFlippedH,
                isFlippedV = isFlippedV,
                cropL = cropL,
                cropT = cropT,
                cropR = cropR,
                cropB = cropB,
                mask = mask,
                chromaKey = chroma,
                colorAdjust = colorAdjust,
                mosaic = mosaic,
                animation = anim,
                keyframes = kfs,
                blendMode = blendMode
            )
        }
        return NativeTimelineSnapshotData(
            version = version,
            totalDurationUs = totalDurationUs,
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            canvasFps = canvasFps,
            mainClips = mainClips,
            overlayClips = overlayClips,
            audioItems = audioItems,
            transitions = transitions,
            overlayEffects = overlayEffects,
            graphicOverlays = graphicOverlays
        )
    }

    private fun estimateSizeBytes(s: NativeTimelineSnapshotData): Int {
        var total = 96
        fun videoSize(v: NativeSnapshotVideoItem): Int =
            476 + v.stableKey.length * 3 + v.mediaUri.length * 3 +
                v.keyframes.size * 32 + maxOf(1, v.timeSegments.size) * 44
        fun audioSize(a: NativeSnapshotAudioItem): Int =
            200 + a.stableKey.length * 3 + a.mediaUri.length * 3 +
                maxOf(1, a.timeSegments.size) * 44
        fun fxSize(fx: NativeSnapshotOverlayEffectItem): Int =
            104 + fx.stableKey.length * 3
        fun gfxSize(g: NativeSnapshotGraphicOverlayItem): Int =
            296 + g.stableKey.length * 3 + g.keyframes.size * 32
        s.mainClips.forEach { total += videoSize(it) }
        s.overlayClips.forEach { total += videoSize(it) }
        s.audioItems.forEach { total += audioSize(it) }
        total += s.transitions.size * 36
        s.overlayEffects.forEach { total += fxSize(it) }
        s.graphicOverlays.forEach { total += gfxSize(it) }
        return total
    }

    private fun writeString(buf: ByteBuffer, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        buf.putInt(bytes.size)
        buf.put(bytes)
    }

    private fun writeTimeMapSegments(
        buf: ByteBuffer,
        segments: List<NativeSnapshotTimeSegment>,
        fallbackTimelineDurUs: Long,
        fallbackSrcStartUs: Long,
        fallbackSrcEndUs: Long,
        fallbackSpeedNum: Int,
        fallbackSpeedDen: Int,
        fallbackIsFreeze: Boolean
    ) {
        if (segments.isNotEmpty()) {
            buf.putInt(segments.size)
            for (seg in segments) {
                buf.putLong(seg.localTimelineStartUs.coerceAtLeast(0L))
                buf.putLong(seg.localTimelineEndUs.coerceAtLeast(seg.localTimelineStartUs.coerceAtLeast(0L)))
                buf.putLong(seg.sourceStartUs.coerceAtLeast(0L))
                buf.putLong(seg.sourceEndUs.coerceAtLeast(seg.sourceStartUs.coerceAtLeast(0L)))
                buf.putInt(if (seg.isFreeze) 0 else seg.speedNum.coerceAtLeast(0))
                buf.putInt(seg.speedDen.coerceAtLeast(1))
                buf.put(if (seg.isFreeze) 1.toByte() else 0.toByte())
            }
            return
        }
        buf.putInt(1)
        buf.putLong(0L)
        buf.putLong(fallbackTimelineDurUs.coerceAtLeast(0L))
        buf.putLong(fallbackSrcStartUs.coerceAtLeast(0L))
        buf.putLong(fallbackSrcEndUs.coerceAtLeast(fallbackSrcStartUs.coerceAtLeast(0L)))
        buf.putInt(if (fallbackIsFreeze) 0 else fallbackSpeedNum.coerceAtLeast(0))
        buf.putInt(fallbackSpeedDen.coerceAtLeast(1))
        buf.put(if (fallbackIsFreeze) 1.toByte() else 0.toByte())
    }

    private fun writeVideoItem(buf: ByteBuffer, item: NativeSnapshotVideoItem) {
        buf.putInt(item.itemId)
        writeString(buf, item.stableKey)
        writeString(buf, item.mediaUri)
        buf.put(if (item.isMain) 1.toByte() else 0.toByte())
        buf.putInt(item.zOrder)
        buf.putLong(item.timelineStartUs)
        buf.putLong(item.timelineEndUs)
        writeTimeMapSegments(
            buf = buf,
            segments = item.timeSegments,
            fallbackTimelineDurUs = item.timelineEndUs - item.timelineStartUs,
            fallbackSrcStartUs = item.sourceStartUs,
            fallbackSrcEndUs = item.sourceEndUs,
            fallbackSpeedNum = item.speedNum,
            fallbackSpeedDen = item.speedDen,
            fallbackIsFreeze = item.isFreeze
        )
        buf.putInt(item.displayWidth)
        buf.putInt(item.displayHeight)
        buf.putInt(item.rotation)
        buf.putInt(item.frameRate)
        buf.put(if (item.isStill) 1.toByte() else 0.toByte())
        buf.putFloat(item.transform.centerX)
        buf.putFloat(item.transform.centerY)
        buf.putFloat(item.transform.scaleX)
        buf.putFloat(item.transform.scaleY)
        buf.putFloat(item.transform.rotationRad)
        buf.putFloat(item.transform.cropL)
        buf.putFloat(item.transform.cropT)
        buf.putFloat(item.transform.cropR)
        buf.putFloat(item.transform.cropB)
        buf.putFloat(item.transform.opacity)
        buf.put(if (item.transform.visible) 1.toByte() else 0.toByte())
        buf.putInt(item.filterPresetId)
        buf.putFloat(item.filterIntensity)
        buf.putInt(item.effectPresetId)
        buf.putFloat(item.effectIntensity)
        buf.putFloat(item.brightness)
        buf.putFloat(item.contrast)
        buf.putFloat(item.saturation)

        // Wire format v3 suffix: full ClipTransform + 12 ColorAdjust + Background + ChromaKey
        buf.putFloat(item.panX)
        buf.putFloat(item.panY)
        buf.putFloat(item.userScale)
        buf.putFloat(item.rotationDeg)
        buf.put(if (item.isFlippedH) 1.toByte() else 0.toByte())
        buf.put(if (item.isFlippedV) 1.toByte() else 0.toByte())
        buf.put(if (item.customCropEnabled) 1.toByte() else 0.toByte())
        buf.putFloat(item.targetCropAspect)

        val adj = item.colorAdjust
        buf.putFloat(adj.brightness)
        buf.putFloat(adj.contrast)
        buf.putFloat(adj.saturation)
        buf.putFloat(adj.exposure)
        buf.putFloat(adj.warmth)
        buf.putFloat(adj.tint)
        buf.putFloat(adj.highlights)
        buf.putFloat(adj.shadows)
        buf.putFloat(adj.sharpness)
        buf.putFloat(adj.vignette)
        buf.putFloat(adj.clarity)
        buf.putFloat(adj.uhd)

        val bg = item.background
        buf.putInt(bg.mode)
        buf.putInt(bg.colorArgb)
        buf.putFloat(bg.blurLevel)
        buf.putInt(bg.gradientIndex)

        val ch = item.chromaKey
        buf.put(if (ch.enabled) 1.toByte() else 0.toByte())
        buf.putInt(ch.keyColorArgb)
        buf.putFloat(ch.threshold)
        buf.putFloat(ch.shadow)

        // Wire format v4 suffix: Mask + Animation + Keyframes
        writeMaskSpec(buf, item.mask)
        writeAnimationSpec(buf, item.animation)
        writeKeyframes(buf, item.keyframes)

        // Wire format v6 suffix: BlendMode + extended mask geometry
        buf.putInt(item.blendMode)
        writeMaskGeomV6(buf, item.mask)
    }

    private fun writeMaskSpec(buf: ByteBuffer, mask: NativeSnapshotMask) {
        buf.putInt(mask.type)
        buf.putFloat(mask.feather)
        buf.put(if (mask.invert) 1.toByte() else 0.toByte())
    }

    private fun writeMaskGeomV6(buf: ByteBuffer, mask: NativeSnapshotMask) {
        buf.putFloat(mask.centerX)
        buf.putFloat(mask.centerY)
        buf.putFloat(mask.width)
        buf.putFloat(mask.height)
        buf.putFloat(mask.rotationDeg)
        buf.putFloat(mask.cornerRadius)
    }

    private fun writeAnimationSpec(buf: ByteBuffer, anim: NativeSnapshotAnimation) {
        buf.putInt(anim.inType)
        buf.putLong(anim.inDurationUs)
        buf.putInt(anim.outType)
        buf.putLong(anim.outDurationUs)
        buf.putInt(anim.loopType)
        buf.putLong(anim.loopDurationUs)
    }

    private fun writeKeyframes(buf: ByteBuffer, keyframes: List<NativeSnapshotKeyframe>) {
        buf.putInt(keyframes.size)
        for (kf in keyframes) {
            buf.putLong(kf.offsetUs)
            buf.putFloat(kf.panX)
            buf.putFloat(kf.panY)
            buf.putFloat(kf.scale)
            buf.putFloat(kf.rotationDeg)
            buf.putFloat(kf.opacity)
        }
    }

    private fun writeGraphicOverlayItem(buf: ByteBuffer, item: NativeSnapshotGraphicOverlayItem) {
        buf.putInt(item.itemId)
        writeString(buf, item.stableKey)
        buf.putInt(item.layerKind)
        buf.putLong(item.contentHash)
        buf.putInt(item.zOrder)
        buf.putLong(item.timelineStartUs)
        buf.putLong(item.timelineEndUs)
        buf.putInt(item.intrinsicWidth)
        buf.putInt(item.intrinsicHeight)
        buf.putFloat(item.panX)
        buf.putFloat(item.panY)
        buf.putFloat(item.userScale)
        buf.putFloat(item.rotationDeg)
        buf.putFloat(item.opacity)
        buf.put(if (item.visible) 1.toByte() else 0.toByte())
        buf.put(if (item.isFlippedH) 1.toByte() else 0.toByte())
        buf.put(if (item.isFlippedV) 1.toByte() else 0.toByte())
        buf.putFloat(item.cropL)
        buf.putFloat(item.cropT)
        buf.putFloat(item.cropR)
        buf.putFloat(item.cropB)
        writeMaskSpec(buf, item.mask)
        val ch = item.chromaKey
        buf.put(if (ch.enabled) 1.toByte() else 0.toByte())
        buf.putInt(ch.keyColorArgb)
        buf.putFloat(ch.threshold)
        buf.putFloat(ch.shadow)
        val adj = item.colorAdjust
        buf.putFloat(adj.brightness)
        buf.putFloat(adj.contrast)
        buf.putFloat(adj.saturation)
        buf.putFloat(adj.exposure)
        buf.putFloat(adj.warmth)
        buf.putFloat(adj.tint)
        buf.putFloat(adj.highlights)
        buf.putFloat(adj.shadows)
        buf.putFloat(adj.sharpness)
        buf.putFloat(adj.vignette)
        buf.putFloat(adj.clarity)
        buf.putFloat(adj.uhd)
        val mos = item.mosaic
        buf.putInt(mos.style)
        buf.putFloat(mos.intensity)
        buf.putFloat(mos.feather)
        writeAnimationSpec(buf, item.animation)
        writeKeyframes(buf, item.keyframes)
        // Wire format v6 suffix: BlendMode + extended mask geometry
        buf.putInt(item.blendMode)
        writeMaskGeomV6(buf, item.mask)
    }

    private fun writeAudioItem(buf: ByteBuffer, item: NativeSnapshotAudioItem) {
        buf.putInt(item.itemId)
        writeString(buf, item.stableKey)
        writeString(buf, item.mediaUri)
        buf.putLong(item.timelineStartUs)
        buf.putLong(item.timelineEndUs)
        writeTimeMapSegments(
            buf = buf,
            segments = item.timeSegments,
            fallbackTimelineDurUs = item.timelineEndUs - item.timelineStartUs,
            fallbackSrcStartUs = item.sourceStartUs,
            fallbackSrcEndUs = item.sourceEndUs,
            fallbackSpeedNum = item.speedNum,
            fallbackSpeedDen = item.speedDen,
            fallbackIsFreeze = item.isFreeze
        )
        buf.putFloat(item.volume)
        buf.put(if (item.muted) 1.toByte() else 0.toByte())
        buf.putLong(item.fadeInUs)
        buf.putLong(item.fadeOutUs)
        buf.putInt(item.trackKind)
        writeAnimationSpec(buf, item.animation)
    }
}

/**
 * Pure Kotlin 1-to-1 mirror of C++ `NativeDeviceQuirkRegistry` + `NativePerformanceGovernor`
 * enabling deterministic multi-device JVM testing (2GB Unisoc, MT6833P single-VPU, Exynos HDR/10-bit,
 * and 12GB Snapdragon flagship) alongside runtime EMA frame-time step-down & export full-res bypass.
 */
object NativePerformanceGovernorPolicy {

    const val SLOW_FRAME_STREAK_THRESHOLD: Int = 20
    const val SLOW_FRAME_BUDGET_MULTIPLIER: Float = 1.4f
    const val PREVIEW_FLOOR_SHORT_SIDE_PX: Int = 480

    enum class Tier { LOW, MID, HIGH }

    data class DeviceProfileInput(
        val manufacturer: String = "",
        val brand: String = "",
        val hardware: String = "",
        val boardPlatform: String = "",
        val socModel: String = "",
        val glRenderer: String = "",
        val sdkInt: Int = 31,
        val totalRamMb: Long = 6144L,
        val is64Bit: Boolean = true
    )

    data class EvaluatedDevicePolicy(
        val tier: Tier,
        val initialPreviewCapPx: Int,
        val reducedBlurTaps: Boolean,
        val overlayCacheBudgetMb: Int,
        val maxOverlayBitmapDimPx: Int,
        val isSingleVpuChipset: Boolean,
        val maxConcurrentHwDecoders: Int,
        val preferSoftwarePipDecode: Boolean,
        val targetPreviewFps: Float = if (tier == Tier.LOW) 30f else 60f,
        val minAdaptivePreviewFps: Float = if (tier == Tier.HIGH) 60f else 30f,
        val maxBlurTaps: Int = if (reducedBlurTaps || tier == Tier.LOW) 5 else 13,
        val maxHwPipSlots: Int = when (tier) {
            Tier.LOW -> 1
            Tier.MID -> 2
            Tier.HIGH -> 3
        },
        val fboPoolMaxEntries: Int = when (tier) {
            Tier.LOW -> 10
            Tier.MID -> 14
            Tier.HIGH -> 18
        },
        val imageCacheMaxTextures: Int = when (tier) {
            Tier.LOW -> 8
            Tier.MID -> 12
            Tier.HIGH -> 16
        }
    )

    private val mtkHelioEntryRx = Regex("""\b(mt67\d{2}\w*|mt65\d{2}\w*|helio\s*[gpa]\d{2}\w*)\b""")
    private val mtk6833Rx = Regex("""\bmt6833\w*\b""")
    private val unisocRx = Regex("""\b(unisoc|sprd|spreadtrum|ums\d{3,4}\w*|sc98\d{2}\w*|sp98\d{2}\w*|tiger\s*t[67]\d{2}\w*|t6\d{2}|t7\d{2})\b""")
    private val qcomLowRx = Regex("""\b(sdm4\d{2}|sm4\d{3}|msm89\d{2}|qm215|sdm632|sdm660|sdm665|sm6115|sm6125|sm6225|sm6375|bengal|trinket|khaje|holi|blair|snapdragon\s*4\d{2}|snapdragon\s*6(1\d|2\d|3\d|6[025]|8[05]))\b""")
    private val qcom1080pCapRx = Regex("""\b(sdm4\d{2}|sm4\d{3}|msm89\d{2}|qm215|sdm632|sdm660|sdm665|sm6115|sm6125|sm6225|bengal|trinket|khaje|snapdragon\s*4\d{2}|snapdragon\s*6(1\d|2\d|32|6[025]|8[05]))\b""")
    private val exynosEntryRx = Regex("""\b(exynos\s*(850|7870|7884|7885|7904|9610|9611|1280|1330)|s5e3830|s5e8535|universal3830|universal7885|universal9611)\b""")
    private val exynos1080pCapRx = Regex("""\b(exynos\s*(850|7870|7884|7885|7904)|s5e3830|universal3830|universal7885)\b""")
    private val lowGpuRx = Regex("""(powervr(\s*rogue)?\s*(ge8\d{3}|gm9\d{3}|ge|gm|rogue)?|imgtec|mali-g31|mali-g52(\s*mc1)?|mali-g57\s*mc1|mali-t[78]\d{2}|adreno.*(50[45689]|51\d|53\d|61[02]))""")

    private val lowTierSocRx = Regex("""(unisoc|sprd|spreadtrum|ums\d{3,4}|sc98\d{2}|sp98\d{2}|tiger\s*t[67]\d{2})""")
    private val midTierSocOrGpuRx = Regex("""(mt68\d{2}|mt67\d{2}|dimensity|helio|mali-g57|mali-g68|adreno.*(61[89]|62\d|63\d|64\d|650)|exynos\s*(850|961\d|1280|1330|1380))""")
    private val flagshipSocOrGpuRx = Regex("""(sm8\d{3}|kalama|pineapple|sun|taro|lahaina|kona|snapdragon\s*8|adreno.*(7[2345]\d|8\d{2})|immortalis|mali-g715|mali-g720|xclipse|exynos\s*(2100|2200|2400)|dimensity\s*9\d{3}|mt69\d{2})""")

    /** Mirrors C++ `NativePerformanceGovernor::isLowTierGpuRenderer`. */
    fun isLowTierGpuRenderer(glRenderer: String): Boolean {
        if (glRenderer.isBlank()) return false
        return lowGpuRx.containsMatchIn(glRenderer.lowercase())
    }

    fun evaluate(input: DeviceProfileInput): EvaluatedDevicePolicy {
        val tokens = "${input.hardware} ${input.boardPlatform} ${input.socModel}".lowercase()
        val gl = input.glRenderer.lowercase()

        val isMtkHelioEntry = mtkHelioEntryRx.containsMatchIn(tokens)
        val isMtk6833 = mtk6833Rx.containsMatchIn(tokens)
        val isUnisoc = unisocRx.containsMatchIn(tokens)
        val isQcomLow = qcomLowRx.containsMatchIn(tokens)
        val isQcom1080pCap = qcom1080pCapRx.containsMatchIn(tokens)
        val isExynosEntry = exynosEntryRx.containsMatchIn(tokens)
        val isExynos1080pCap = exynos1080pCapRx.containsMatchIn(tokens)
        val isLowGpu = isLowTierGpuRenderer(gl)
        val isPowerVr = gl.contains("powervr") || gl.contains("imgtec")

        val isSingleVpu = isMtkHelioEntry || isMtk6833 || isUnisoc || isQcomLow || isExynosEntry || isLowGpu
        val maxHwDec = when {
            isUnisoc || isPowerVr || (!input.is64Bit && input.totalRamMb in 1..3072) -> 1
            isMtkHelioEntry || isExynos1080pCap -> 2
            isSingleVpu -> 2
            else -> 4
        }
        val preferSwPip = isUnisoc ||
            (isMtkHelioEntry && input.sdkInt <= 32) ||
            isPowerVr ||
            (isQcom1080pCap && input.sdkInt <= 31) ||
            isExynos1080pCap ||
            isSingleVpu ||
            (maxHwDec <= 2)

        val lowRam = input.totalRamMb in 1..4096
        val midRam = input.totalRamMb in 4097..6656
        val highRam = input.totalRamMb > 6656
        val isLowSocGpu = lowTierSocRx.containsMatchIn(tokens) || isLowGpu
        val isMidSocGpu = midTierSocOrGpuRx.containsMatchIn(tokens) || midTierSocOrGpuRx.containsMatchIn(gl)
        val isFlagshipSocGpu = flagshipSocOrGpuRx.containsMatchIn(tokens) || flagshipSocOrGpuRx.containsMatchIn(gl)

        val tier = when {
            lowRam || !input.is64Bit || maxHwDec <= 1 || isLowSocGpu -> Tier.LOW
            highRam && !isSingleVpu && (isFlagshipSocGpu || !isMidSocGpu) -> Tier.HIGH
            midRam || isSingleVpu || isMidSocGpu || input.totalRamMb == 0L -> Tier.MID
            else -> Tier.HIGH
        }

        return when (tier) {
            Tier.LOW -> EvaluatedDevicePolicy(
                tier = Tier.LOW,
                initialPreviewCapPx = 540,
                reducedBlurTaps = true,
                overlayCacheBudgetMb = 64,
                maxOverlayBitmapDimPx = 1024,
                isSingleVpuChipset = isSingleVpu,
                maxConcurrentHwDecoders = maxHwDec,
                preferSoftwarePipDecode = preferSwPip,
                targetPreviewFps = 30f,
                minAdaptivePreviewFps = 30f,
                maxBlurTaps = PreviewSmoothnessPolicy.LOW_TIER_MAX_BLUR_TAPS,
                maxHwPipSlots = 1,
                fboPoolMaxEntries = 10,
                imageCacheMaxTextures = 8
            )
            Tier.MID -> EvaluatedDevicePolicy(
                tier = Tier.MID,
                initialPreviewCapPx = 720,
                reducedBlurTaps = false,
                overlayCacheBudgetMb = 128,
                maxOverlayBitmapDimPx = 1536,
                isSingleVpuChipset = isSingleVpu,
                maxConcurrentHwDecoders = maxHwDec,
                preferSoftwarePipDecode = preferSwPip,
                targetPreviewFps = 60f,
                minAdaptivePreviewFps = 30f,
                maxBlurTaps = PreviewSmoothnessPolicy.FULL_QUALITY_BLUR_TAPS,
                maxHwPipSlots = 2,
                fboPoolMaxEntries = 14,
                imageCacheMaxTextures = 12
            )
            Tier.HIGH -> EvaluatedDevicePolicy(
                tier = Tier.HIGH,
                initialPreviewCapPx = 1080,
                reducedBlurTaps = false,
                overlayCacheBudgetMb = 256,
                maxOverlayBitmapDimPx = 2048,
                isSingleVpuChipset = isSingleVpu,
                maxConcurrentHwDecoders = maxHwDec,
                preferSoftwarePipDecode = preferSwPip,
                targetPreviewFps = 60f,
                minAdaptivePreviewFps = 60f,
                maxBlurTaps = PreviewSmoothnessPolicy.FULL_QUALITY_BLUR_TAPS,
                maxHwPipSlots = 3,
                fboPoolMaxEntries = 18,
                imageCacheMaxTextures = 16
            )
        }
    }

    /** Mirrors `NativeDeviceQuirkRegistry::shouldRoutePipToSoftware`. */
    fun shouldRoutePipToSoftware(
        policy: EvaluatedDevicePolicy,
        activeMainHwDecoders: Int,
        activeTotalHwDecoders: Int
    ): Boolean {
        if (policy.preferSoftwarePipDecode) return true
        if (policy.isSingleVpuChipset) return true
        if (policy.maxConcurrentHwDecoders <= 2) return true
        val reservedForMain = maxOf(activeMainHwDecoders, 2)
        return (activeTotalHwDecoders >= policy.maxConcurrentHwDecoders) ||
            (reservedForMain >= policy.maxConcurrentHwDecoders)
    }

    /** Mirrors 10-bit / HDR software-fallback protection in `NativeDeviceQuirkRegistry::decideDecodeRoute`. */
    fun shouldRouteStreamToSoftwareForColorOrDepth(
        bitsPerComponent: Int,
        isHdrTransfer: Boolean,
        isBt2020Primaries: Boolean
    ): Boolean = bitsPerComponent > 8 || isHdrTransfer || isBt2020Primaries

    fun nextLowerPreviewCapPx(currentCapPx: Int): Int = when {
        currentCapPx > 720 -> 720
        currentCapPx > 540 -> 540
        else -> PREVIEW_FLOOR_SHORT_SIDE_PX
    }

    fun resolveRenderDimensions(
        surfaceW: Int,
        surfaceH: Int,
        activePreviewCapPx: Int,
        isExport: Boolean
    ): Pair<Int, Int> {
        val safeW = surfaceW.coerceAtLeast(2)
        val safeH = surfaceH.coerceAtLeast(2)
        if (isExport) return safeW to safeH
        val capShort = activePreviewCapPx.coerceAtLeast(PREVIEW_FLOOR_SHORT_SIDE_PX)
        val shortSide = minOf(safeW, safeH)
        if (shortSide <= capShort) return safeW to safeH
        val scale = capShort.toFloat() / shortSide.toFloat()
        val outW = ((safeW * scale).roundToInt().coerceAtLeast(2)) and 1.inv()
        val outH = ((safeH * scale).roundToInt().coerceAtLeast(2)) and 1.inv()
        return outW to outH
    }

    /** Stateful EMA governor mirror matching `NativePerformanceGovernor::recordPreviewFrameTimeMs`. */
    class RuntimeEmaGovernor(initialCapPx: Int) {
        var activePreviewCapPx: Int = initialCapPx.coerceAtLeast(PREVIEW_FLOOR_SHORT_SIDE_PX)
            private set
        var reducedBlurTaps: Boolean = initialCapPx <= 540
            private set
        var emaFrameTimeMs: Float = 0f
            private set
        var stepDownCount: Int = 0
            private set
        private var consecutiveSlowFrames: Int = 0

        fun recordFrameTimeMs(frameTimeMs: Float, vsyncBudgetMs: Float = 16.67f): Boolean {
            if (!frameTimeMs.isFinite() || frameTimeMs <= 0f) return false
            emaFrameTimeMs = if (emaFrameTimeMs <= 0.001f) {
                frameTimeMs
            } else {
                0.80f * emaFrameTimeMs + 0.20f * frameTimeMs
            }
            val threshold = vsyncBudgetMs * SLOW_FRAME_BUDGET_MULTIPLIER
            if (emaFrameTimeMs > threshold) {
                consecutiveSlowFrames++
                if (consecutiveSlowFrames >= SLOW_FRAME_STREAK_THRESHOLD) {
                    consecutiveSlowFrames = 0
                    val nextCap = nextLowerPreviewCapPx(activePreviewCapPx)
                    if (nextCap < activePreviewCapPx) {
                        activePreviewCapPx = nextCap
                        if (nextCap <= 540) reducedBlurTaps = true
                        stepDownCount++
                        return true
                    }
                }
            } else {
                consecutiveSlowFrames = 0
            }
            return false
        }
    }
}
