package com.flowcut.app.engine.nativeengine

import com.flowcut.app.core.model.TransitionConstraints
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.BackgroundType
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipChromaKey
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipFilterState
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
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
 * Timeline overlay-lane Filter (`LayerType.FILTER`) or Visual Effect (`LayerType.EFFECT`) item.
 */
data class NativeSnapshotOverlayEffectItem(
    val itemId: Int,
    val stableKey: String,
    val isEffect: Boolean,
    val zIndex: Int,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val presetId: Int,
    val intensity: Float
)

/**
 * Pure Kotlin representation of a single video item inside an immutable versioned snapshot
 * pushed to C++ `NativeTimelineGraph` (wire format v3).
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
    val chromaKey: NativeSnapshotChromaKey = NativeSnapshotChromaKey()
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
            chromaKey == other.chromaKey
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
    val trackKind: Int = NativeAudioTrackSpec.TRACK_KIND_MAIN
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
    val overlayEffects: List<NativeSnapshotOverlayEffectItem> = emptyList()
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
    const val WIRE_FORMAT_VERSION: Int = 3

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
        isMainTrackMuted: Boolean = RenderStateStore.isMainTrackMuted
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
            val filterState = liveFilterOverrides[clip.id] ?: clip.renderParams.filter
            val clipVol = (clipVolumes[clip.id] ?: 1.0f).coerceIn(
                NativeAudioTrackSpec.MIN_VOLUME,
                NativeAudioTrackSpec.MAX_VOLUME
            )
            val clipMuted = isMainTrackMuted || clipVol <= 0.0001f

            val cropL = if (clipTr.customCropEnabled) clipTr.cropLeft.coerceIn(0f, 0.9f) else 0f
            val cropT = if (clipTr.customCropEnabled) clipTr.cropTop.coerceIn(0f, 0.9f) else 0f
            val cropR = if (clipTr.customCropEnabled) clipTr.cropRight.coerceIn(cropL + 0.1f, 1f) else 1f
            val cropB = if (clipTr.customCropEnabled) clipTr.cropBottom.coerceIn(cropT + 0.1f, 1f) else 1f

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
                        opacity = 1.0f,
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
                    )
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
                        trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN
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

        // PiP video overlays (up to 4 simultaneous visible PiPs)
        val videoOverlays = overlays.asSequence()
            .filter { it.type == LayerType.VIDEO && it.mediaPath.isNotBlank() && it.isValid() }
            .sortedBy { it.zIndex }
            .take(NativeVideoLayerSpec.MAX_ACTIVE_PIP)
            .toList()

        val overlayItems = ArrayList<NativeSnapshotVideoItem>(videoOverlays.size)
        for (ov in videoOverlays) {
            val itemId = stableItemId(isMain = false, stableKey = ov.id)
            val safeSpeed = if (ov.speed.isFinite() && ov.speed > 0.01f) ov.speed.coerceIn(0.1f, 8.0f) else 1.0f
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
                    )
                )
            )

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
                    muted = ov.volume <= 0.001f,
                    fadeInUs = ov.fadeInUs.coerceAtLeast(0L),
                    fadeOutUs = ov.fadeOutUs.coerceAtLeast(0L),
                    trackKind = NativeAudioTrackSpec.TRACK_KIND_PIP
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
                    muted = aud.volume <= 0.001f,
                    fadeInUs = aud.fadeInUs.coerceAtLeast(0L),
                    fadeOutUs = aud.fadeOutUs.coerceAtLeast(0L),
                    trackKind = NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY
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
                    intensity = intensity.coerceIn(0f, 1f)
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
            overlayEffects = overlayEffects
        )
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

        // Header (56 bytes for v3)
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
        }

        val written = buf.position()
        buf.flip()
        return buf to written
    }

    /**
     * Pure Kotlin binary deserializer mirroring C++ `NativeTimelineSnapshot::deserialize`
     * (supports wire formats v1, v2, and v3) for deterministic JVM round-trip verification.
     */
    fun deserializeFromBuffer(buffer: ByteBuffer): NativeTimelineSnapshotData? {
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        if (dup.remaining() < 32) return null

        val magic = dup.int
        if (magic != WIRE_MAGIC) return null
        val formatVer = dup.int
        if (formatVer != WIRE_FORMAT_VERSION_V1 &&
            formatVer != WIRE_FORMAT_VERSION_V2 &&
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
        val overlayEffectCount = if (formatVer >= WIRE_FORMAT_VERSION) dup.int else 0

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
            for (s in 0 until segCount) {
                dup.long // localStart
                dup.long // localEnd
                val ss = dup.long
                val se = dup.long
                val sn = dup.int
                val sd = dup.int
                val fr = dup.get().toInt() != 0
                if (s == 0) {
                    srcStart = ss
                    srcEnd = se
                    speedNum = sn
                    speedDen = sd
                    isFreeze = fr
                }
            }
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

            if (formatVer >= WIRE_FORMAT_VERSION) {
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
                    chromaKey = chroma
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
            for (s in 0 until segCount) {
                dup.long; dup.long
                val ss = dup.long; val se = dup.long
                val sn = dup.int; val sd = dup.int
                val fr = dup.get().toInt() != 0
                if (s == 0) {
                    srcStart = ss; srcEnd = se; speedNum = sn; speedDen = sd; isFreeze = fr
                }
            }
            val volume = dup.float
            val muted = dup.get().toInt() != 0
            val fadeInUs = dup.long
            val fadeOutUs = dup.long
            val trackKind = if (formatVer >= WIRE_FORMAT_VERSION_V2) dup.int else NativeAudioTrackSpec.TRACK_KIND_MAIN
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
                trackKind = trackKind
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
            NativeSnapshotOverlayEffectItem(
                itemId = dup.int,
                stableKey = readStr(),
                isEffect = dup.get().toInt() != 0,
                zIndex = dup.int,
                timelineStartUs = dup.long,
                timelineEndUs = dup.long,
                presetId = dup.int,
                intensity = dup.float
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
            overlayEffects = overlayEffects
        )
    }

    private fun estimateSizeBytes(s: NativeTimelineSnapshotData): Int {
        var total = 80
        fun videoSize(v: NativeSnapshotVideoItem): Int =
            360 + v.stableKey.length * 3 + v.mediaUri.length * 3
        fun audioSize(a: NativeSnapshotAudioItem): Int =
            160 + a.stableKey.length * 3 + a.mediaUri.length * 3
        fun fxSize(fx: NativeSnapshotOverlayEffectItem): Int =
            64 + fx.stableKey.length * 3
        s.mainClips.forEach { total += videoSize(it) }
        s.overlayClips.forEach { total += videoSize(it) }
        s.audioItems.forEach { total += audioSize(it) }
        total += s.transitions.size * 36
        s.overlayEffects.forEach { total += fxSize(it) }
        return total
    }

    private fun writeString(buf: ByteBuffer, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        buf.putInt(bytes.size)
        buf.put(bytes)
    }

    private fun writeSingleSegmentTimeMap(
        buf: ByteBuffer,
        timelineDurUs: Long,
        srcStartUs: Long,
        srcEndUs: Long,
        speedNum: Int,
        speedDen: Int,
        isFreeze: Boolean
    ) {
        buf.putInt(1)
        buf.putLong(0L)
        buf.putLong(timelineDurUs.coerceAtLeast(0L))
        buf.putLong(srcStartUs.coerceAtLeast(0L))
        buf.putLong(srcEndUs.coerceAtLeast(srcStartUs.coerceAtLeast(0L)))
        buf.putInt(if (isFreeze) 0 else speedNum.coerceAtLeast(0))
        buf.putInt(speedDen.coerceAtLeast(1))
        buf.put(if (isFreeze) 1.toByte() else 0.toByte())
    }

    private fun writeVideoItem(buf: ByteBuffer, item: NativeSnapshotVideoItem) {
        buf.putInt(item.itemId)
        writeString(buf, item.stableKey)
        writeString(buf, item.mediaUri)
        buf.put(if (item.isMain) 1.toByte() else 0.toByte())
        buf.putInt(item.zOrder)
        buf.putLong(item.timelineStartUs)
        buf.putLong(item.timelineEndUs)
        writeSingleSegmentTimeMap(
            buf = buf,
            timelineDurUs = item.timelineEndUs - item.timelineStartUs,
            srcStartUs = item.sourceStartUs,
            srcEndUs = item.sourceEndUs,
            speedNum = item.speedNum,
            speedDen = item.speedDen,
            isFreeze = item.isFreeze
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
    }

    private fun writeAudioItem(buf: ByteBuffer, item: NativeSnapshotAudioItem) {
        buf.putInt(item.itemId)
        writeString(buf, item.stableKey)
        writeString(buf, item.mediaUri)
        buf.putLong(item.timelineStartUs)
        buf.putLong(item.timelineEndUs)
        writeSingleSegmentTimeMap(
            buf = buf,
            timelineDurUs = item.timelineEndUs - item.timelineStartUs,
            srcStartUs = item.sourceStartUs,
            srcEndUs = item.sourceEndUs,
            speedNum = item.speedNum,
            speedDen = item.speedDen,
            isFreeze = item.isFreeze
        )
        buf.putFloat(item.volume)
        buf.put(if (item.muted) 1.toByte() else 0.toByte())
        buf.putLong(item.fadeInUs)
        buf.putLong(item.fadeOutUs)
        buf.putInt(item.trackKind)
    }
}
