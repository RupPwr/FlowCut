package com.flowcut.app.storage

import android.content.Context
import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioEqPreset
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.AudioVolumeKeyframeMath
import com.flowcut.app.engine.BackgroundType
import com.flowcut.app.engine.BlendMode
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
import com.flowcut.app.engine.VoiceEffect
import com.flowcut.app.model.CURRENT_PROJECT_SCHEMA
import com.flowcut.app.model.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

class NewerProjectException(val found: Int) : Exception("Project schema $found > $CURRENT_PROJECT_SCHEMA")

val projectJson: Json = Json {
    ignoreUnknownKeys = true
    prettyPrint = false
    encodeDefaults = true
}

fun decodeProject(text: String): Project {
    val p = projectJson.decodeFromString<Project>(text)
    if (p.schemaVersion > CURRENT_PROJECT_SCHEMA) {
        throw NewerProjectException(p.schemaVersion)
    }
    return p
}

fun decodeFullDraft(text: String): FullProjectDraft {
    val isDraft = text.contains("\"project\"")
    val draft = if (isDraft) {
        try {
            projectJson.decodeFromString<FullProjectDraft>(text)
        } catch (e: Exception) {
            if (e is NewerProjectException) throw e
            val legacyProject = decodeProject(text)
            FullProjectDraft(project = legacyProject)
        }
    } else {
        val legacyProject = decodeProject(text)
        FullProjectDraft(project = legacyProject)
    }

    if (draft.schemaVersion > CURRENT_DRAFT_SCHEMA_VERSION) {
        throw NewerProjectException(draft.schemaVersion)
    }
    if (draft.project.schemaVersion > CURRENT_PROJECT_SCHEMA) {
        throw NewerProjectException(draft.project.schemaVersion)
    }
    return draft
}

@Serializable
data class TimeMapDraft(
    val inUs: Long = 0L,
    val outUs: Long = 0L,
    val speedNum: Int = 1,
    val speedDen: Int = 1
)

@Serializable
data class ClipTransformDraft(
    val rotationDeg: Float = 0f,
    val isFlippedH: Boolean = false,
    val scale: Float = 1.0f,
    val panX: Float = 0.0f,
    val panY: Float = 0.0f,
    val opacity: Float = 1.0f,
    val cropAspectMode: String = AspectRatioMode.ORIGINAL.name,
    val customCropEnabled: Boolean = false,
    val cropLeft: Float = 0.0f,
    val cropTop: Float = 0.0f,
    val cropRight: Float = 1.0f,
    val cropBottom: Float = 1.0f
)

@Serializable
data class ClipColorAdjustDraft(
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
    val sharpPlus: Float = 0f
)

@Serializable
data class ClipBackgroundDraft(
    val type: String = "NONE",
    val colorArgb: Int = 0xFF000000.toInt(),
    val blurLevel: Float = 0.5f,
    val gradientIndex: Int = -1
)

@Serializable
data class ClipChromaKeyDraft(
    val enabled: Boolean = false,
    val colorArgb: Int = ClipChromaKey.DEFAULT_KEY_COLOR_ARGB,
    val threshold: Float = 0.0f,
    val shadow: Float = 0.0f
)

@Serializable
data class ClipMaskDraft(
    val type: Int = ClipMask.TYPE_NONE,
    val feather: Float = ClipMask.DEFAULT_FEATHER,
    val invert: Boolean = false,
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    val width: Float = 1.0f,
    val height: Float = 1.0f,
    val rotationDeg: Float = 0.0f,
    val cornerRadius: Float = 0.15f
)

@Serializable
data class ClipAnimationDraft(
    val inType: Int = 0,
    val inDurationUs: Long = ClipAnimation.DEFAULT_IN_OUT_DURATION_US,
    val outType: Int = 0,
    val outDurationUs: Long = ClipAnimation.DEFAULT_IN_OUT_DURATION_US,
    val loopType: Int = 0,
    val loopDurationUs: Long = ClipAnimation.DEFAULT_LOOP_DURATION_US
)

@Serializable
data class ClipFilterStateDraft(
    val filterPresetId: Int = 0,
    val filterIntensity: Float = 0.8f,
    val effectPresetId: Int = 0,
    val effectIntensity: Float = 0.7f
)

@Serializable
data class JunctionTransitionDraft(
    val styleMode: Int = 0,
    val durationMs: Long = 0L
)

@Serializable
data class OverlayKeyframeDraft(
    val offsetUs: Long,
    val panX: Float,
    val panY: Float,
    val scale: Float,
    val rotationDeg: Float,
    val opacity: Float = 1.0f
)

@Serializable
data class AudioDspDraft(
    val eqPreset: String = AudioEqPreset.FLAT.name,
    val eqBandsDb: List<Float> = AudioEqPreset.FLAT.bandsDb,
    val voiceEffectId: Int = VoiceEffect.NONE.id,
    val noiseReduction: Float = 0.0f,
    val autoDuck: Boolean = false,
    val duckAmount: Float = AudioDspConfig.DEFAULT_DUCK_AMOUNT
)

@Serializable
data class AudioVolumeKeyframeDraft(
    val localTimeMs: Long = 0L,
    val volume: Float = 1.0f
)

@Serializable
data class OverlayItemDraft(
    val id: String,
    val type: String,
    val laneIndex: Int,
    val zIndex: Int,
    val startUs: Long,
    val endUs: Long,
    val transform: ClipTransformDraft = ClipTransformDraft(),
    val colorAdjust: ClipColorAdjustDraft = ClipColorAdjustDraft(),
    val text: String = "",
    val textColorArgb: Int = 0xFFFFFFFF.toInt(),
    val bgStyle: Int = 0,
    val fontIndex: Int = 0,
    val textAlpha: Float = 1.0f,
    val labelColorArgb: Int = 0,
    val labelAlpha: Float = 0.0f,
    val borderColorArgb: Int = 0xFF000000.toInt(),
    val borderAlpha: Float = 0.0f,
    val borderThickness: Float = com.flowcut.app.engine.TextBorderMath.DEFAULT_BORDER_THICKNESS,
    val shadowColorArgb: Int = 0xFF000000.toInt(),
    val shadowAlpha: Float = 0.6f,
    val fontName: String = "Roboto-Medium",
    val customFontPath: String = "",
    val textAlign: Int = 1,
    val letterSpacing: Float = 0.0f,
    val lineSpacing: Float = 1.0f,
    val isBold: Boolean = false,
    val isItalic: Boolean = false,
    val isUnderline: Boolean = false,
    val isUppercase: Boolean = false,
    val animInType: Int = 0,
    val animInDurationUs: Long = 500_000L,
    val animOutType: Int = 0,
    val animOutDurationUs: Long = 500_000L,
    val animLoopType: Int = 0,
    val animLoopDurationUs: Long = ClipAnimation.DEFAULT_LOOP_DURATION_US,
    val mediaPath: String = "",
    val intrinsicWidth: Int = 0,
    val intrinsicHeight: Int = 0,
    val filterPresetId: Int = 0,
    val filterIntensity: Float = 1.0f,
    val effectPresetId: Int = 0,
    val effectIntensity: Float = 1.0f,
    val audioSubType: Int = 0,
    val volume: Float = 1.0f,
    val fadeInUs: Long = 0L,
    val fadeOutUs: Long = 0L,
    val speed: Float = 1.0f,
    val sourceInUs: Long = 0L,
    val naturalDurationUs: Long = 0L,
    val keyframes: List<OverlayKeyframeDraft> = emptyList(),
    val maskType: Int = 0,
    val maskFeather: Float = 0.05f,
    val maskInvert: Boolean = false,
    val maskCenterX: Float = 0.5f,
    val maskCenterY: Float = 0.5f,
    val maskWidth: Float = 1.0f,
    val maskHeight: Float = 1.0f,
    val maskRotationDeg: Float = 0.0f,
    val maskCornerRadius: Float = 0.15f,
    val blendMode: Int = 0,
    val cropLeft: Float = 0.0f,
    val cropTop: Float = 0.0f,
    val cropRight: Float = 1.0f,
    val cropBottom: Float = 1.0f,
    val chromaEnabled: Boolean = false,
    val chromaColorArgb: Int = 0xFF00FF00.toInt(),
    val chromaThreshold: Float = 0.25f,
    val chromaBlend: Float = 0.10f,
    val adjustBrightness: Float = 0.0f,
    val adjustContrast: Float = 1.0f,
    val adjustSaturation: Float = 1.0f,
    val adjustClarity: Float = 0.0f,
    val adjustUhd: Float = 0.0f,
    val mosaicStyle: Int = 0,
    val mosaicIntensity: Float = 0.5f,
    val mosaicFeather: Float = 0.05f,
    val audioDsp: AudioDspDraft = AudioDspDraft(),
    val volumeKeyframes: List<AudioVolumeKeyframeDraft> = emptyList(),
    val assetId: String? = null
)

@Serializable
data class FullProjectDraft(
    val schemaVersion: Int = CURRENT_DRAFT_SCHEMA_VERSION,
    val version: Int = 2,
    val draftId: String = "",
    val title: String = "",
    val updatedAtMs: Long = 0L,
    val project: Project = Project(),
    val assets: List<MediaAssetDraft> = emptyList(),
    val aspectRatioModeName: String = "RATIO_9_16",
    val isMainTrackMuted: Boolean = false,
    val coverTimeUs: Long = 0L,
    val customCoverPath: String? = null,
    val canvasBgMode: Int = 0,
    val canvasBlurLevel: Float = 0.5f,
    val canvasColorArgb: Int = 0xFF000000.toInt(),
    val canvasGradientId: Int = -1,
    val clipTimeMaps: Map<String, TimeMapDraft> = emptyMap(),
    val clipSpeedCurves: Map<String, SpeedCurve> = emptyMap(),
    val clipVolumes: Map<String, Float> = emptyMap(),
    val clipAudioDsp: Map<String, AudioDspDraft> = emptyMap(),
    val clipVolumeKeyframes: Map<String, List<AudioVolumeKeyframeDraft>> = emptyMap(),
    val savedPreMuteVolumes: Map<String, Float> = emptyMap(),
    val clipTransforms: Map<String, ClipTransformDraft> = emptyMap(),
    val clipColorAdjusts: Map<String, ClipColorAdjustDraft> = emptyMap(),
    val clipBackgrounds: Map<String, ClipBackgroundDraft> = emptyMap(),
    val clipChromaKeys: Map<String, ClipChromaKeyDraft> = emptyMap(),
    val clipMasks: Map<String, ClipMaskDraft> = emptyMap(),
    val clipAnimations: Map<String, ClipAnimationDraft> = emptyMap(),
    val clipKeyframes: Map<String, List<OverlayKeyframeDraft>> = emptyMap(),
    val clipFilterStates: Map<String, ClipFilterStateDraft> = emptyMap(),
    val junctionTransitions: Map<Int, JunctionTransitionDraft> = emptyMap(),
    val layerItems: List<OverlayItemDraft> = emptyList()
)

@Serializable
data class ProjectDraftSummary(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
    val clipCount: Int,
    val totalDurationMs: Long,
    val aspectRatioLabel: String,
    val coverPath: String? = null,
    val coverTimeUs: Long = 0L,
    val schemaVersion: Int = CURRENT_DRAFT_SCHEMA_VERSION,
    val hasMissingMedia: Boolean = false
)

@Serializable
data class ProjectDraftIndex(
    val activeDraftId: String? = null,
    val drafts: List<ProjectDraftSummary> = emptyList()
)

/**
 * Pure-Kotlin multi-draft library utilities (zero android.* dependencies for JVM testing).
 */
object DraftLibraryUtils {

    fun summarizeDraft(
        draft: FullProjectDraft,
        id: String,
        fallbackTitle: String,
        nowMs: Long,
        overrideCoverPath: String? = null,
        hasMissingMedia: Boolean = false
    ): ProjectDraftSummary {
        val resolvedTitle = draft.title.trim().ifEmpty { fallbackTitle }
        val aspectLabel = AspectRatioMode.entries
            .firstOrNull { it.name == draft.aspectRatioModeName }
            ?.label ?: "9:16"
        val coverPath = overrideCoverPath?.takeIf { it.isNotBlank() }
            ?: draft.customCoverPath?.takeIf { it.isNotBlank() }
            ?: draft.project.clips.firstOrNull()?.path
        val totalDurationMs = draft.project.clips.sumOf { it.durationMs.coerceAtLeast(0L) }
        val updatedAt = if (draft.updatedAtMs > 0L) draft.updatedAtMs else nowMs
        return ProjectDraftSummary(
            id = id,
            title = resolvedTitle,
            updatedAtMs = updatedAt,
            clipCount = draft.project.clips.size,
            totalDurationMs = totalDurationMs,
            aspectRatioLabel = aspectLabel,
            coverPath = coverPath,
            coverTimeUs = draft.coverTimeUs,
            schemaVersion = draft.schemaVersion,
            hasMissingMedia = hasMissingMedia
        )
    }

    fun upsertSummary(
        existing: List<ProjectDraftSummary>,
        updated: ProjectDraftSummary
    ): List<ProjectDraftSummary> {
        val filtered = existing.filterNot { it.id == updated.id }
        return (filtered + updated).sortedByDescending { it.updatedAtMs }
    }

    fun generateUniqueTitle(
        baseTitle: String,
        existingTitles: Collection<String>
    ): String {
        val normalized = existingTitles.map { it.trim().lowercase() }.toSet()
        val cleanBase = baseTitle.trim().ifEmpty { "Project" }
        if (cleanBase.lowercase() !in normalized) return cleanBase
        var n = 2
        while (true) {
            val candidate = "$cleanBase $n"
            if (candidate.lowercase() !in normalized) return candidate
            n++
        }
    }

    fun generateNextDefaultTitle(existingTitles: Collection<String>): String {
        val normalized = existingTitles.map { it.trim().lowercase() }.toSet()
        var n = 1
        while (true) {
            val candidate = "Project $n"
            if (candidate.lowercase() !in normalized) return candidate
            n++
        }
    }

    fun collectReferencedMediaPaths(drafts: Collection<FullProjectDraft>): Set<String> {
        val paths = HashSet<String>()
        for (draft in drafts) {
            for (clip in draft.project.clips) {
                if (clip.path.isNotBlank()) paths.add(clip.path)
                clip.originalUri?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                clip.reversedUri?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
            }
            draft.customCoverPath?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
            for (item in draft.layerItems) {
                if (item.mediaPath.isNotBlank()) paths.add(item.mediaPath)
                if (item.customFontPath.isNotBlank()) paths.add(item.customFontPath)
            }
            for (asset in draft.assets) {
                if (asset.uri.isNotBlank()) paths.add(asset.uri)
            }
        }
        return paths
    }

    fun formatRelativeTime(updatedAtMs: Long, nowMs: Long): String {
        if (updatedAtMs <= 0L) return "Recently"
        val deltaSec = ((nowMs - updatedAtMs).coerceAtLeast(0L)) / 1000L
        return when {
            deltaSec < 60L -> "Just now"
            deltaSec < 3600L -> "${deltaSec / 60L}m ago"
            deltaSec < 86_400L -> "${deltaSec / 3600L}h ago"
            deltaSec < 604_800L -> "${deltaSec / 86_400L}d ago"
            else -> "${deltaSec / 604_800L}w ago"
        }
    }
}

// Converter functions
fun TimeMapDraft.toDomain(): TimeMap = TimeMap(
    inUs = inUs,
    outUs = outUs,
    speedNum = speedNum,
    speedDen = speedDen
)

fun TimeMap.toDraft(): TimeMapDraft = TimeMapDraft(
    inUs = inUs,
    outUs = outUs,
    speedNum = speedNum,
    speedDen = speedDen
)

fun ClipTransformDraft.toDomain(): ClipTransform = ClipTransform(
    rotationDeg = rotationDeg,
    isFlippedH = isFlippedH,
    scale = scale,
    panX = panX,
    panY = panY,
    opacity = opacity,
    cropAspectMode = AspectRatioMode.entries.firstOrNull { it.name == cropAspectMode } ?: AspectRatioMode.ORIGINAL,
    customCropEnabled = customCropEnabled,
    cropLeft = cropLeft.coerceIn(0f, 0.9f),
    cropTop = cropTop.coerceIn(0f, 0.9f),
    cropRight = cropRight.coerceIn(0.1f, 1f),
    cropBottom = cropBottom.coerceIn(0.1f, 1f)
)

fun ClipTransform.toDraft(): ClipTransformDraft = ClipTransformDraft(
    rotationDeg = rotationDeg,
    isFlippedH = isFlippedH,
    scale = scale,
    panX = panX,
    panY = panY,
    opacity = opacity,
    cropAspectMode = cropAspectMode.name,
    customCropEnabled = customCropEnabled,
    cropLeft = cropLeft,
    cropTop = cropTop,
    cropRight = cropRight,
    cropBottom = cropBottom
)

fun ClipColorAdjustDraft.toDomain(): ClipColorAdjust = ClipColorAdjust(
    brightness = brightness,
    contrast = contrast,
    saturation = saturation,
    exposure = exposure,
    warmth = warmth,
    tint = tint,
    highlights = highlights,
    shadows = shadows,
    sharpness = sharpness,
    vignette = vignette,
    clarity = clarity,
    sharpPlus = sharpPlus
)

fun ClipColorAdjust.toDraft(): ClipColorAdjustDraft = ClipColorAdjustDraft(
    brightness = brightness,
    contrast = contrast,
    saturation = saturation,
    exposure = exposure,
    warmth = warmth,
    tint = tint,
    highlights = highlights,
    shadows = shadows,
    sharpness = sharpness,
    vignette = vignette,
    clarity = clarity,
    sharpPlus = sharpPlus
)

fun ClipBackgroundDraft.toDomain(): ClipBackground = ClipBackground(
    type = BackgroundType.entries.firstOrNull { it.name == this.type } ?: BackgroundType.NONE,
    colorArgb = colorArgb,
    blurLevel = blurLevel,
    gradientIndex = gradientIndex
)

fun ClipBackground.toDraft(): ClipBackgroundDraft = ClipBackgroundDraft(
    type = type.name,
    colorArgb = colorArgb,
    blurLevel = blurLevel,
    gradientIndex = gradientIndex
)

fun ClipChromaKeyDraft.toDomain(): ClipChromaKey = ClipChromaKey(
    enabled = enabled,
    colorArgb = colorArgb,
    threshold = threshold.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD),
    shadow = shadow.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
)

fun ClipChromaKey.toDraft(): ClipChromaKeyDraft = ClipChromaKeyDraft(
    enabled = enabled,
    colorArgb = colorArgb,
    threshold = threshold.coerceIn(0f, ClipChromaKey.MAX_THRESHOLD),
    shadow = shadow.coerceIn(0f, ClipChromaKey.MAX_SHADOW)
)

fun ClipMaskDraft.toDomain(): ClipMask = ClipMask(
    type = type,
    feather = feather,
    invert = invert,
    centerX = centerX,
    centerY = centerY,
    width = width,
    height = height,
    rotationDeg = rotationDeg,
    cornerRadius = cornerRadius
).sanitized()

fun ClipMask.toDraft(): ClipMaskDraft {
    val clean = sanitized()
    return ClipMaskDraft(
        type = clean.type,
        feather = clean.feather,
        invert = clean.invert,
        centerX = clean.centerX,
        centerY = clean.centerY,
        width = clean.width,
        height = clean.height,
        rotationDeg = clean.rotationDeg,
        cornerRadius = clean.cornerRadius
    )
}

fun ClipAnimationDraft.toDomain(): ClipAnimation = ClipAnimation(
    inType = inType.coerceAtLeast(0),
    inDurationUs = inDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
    outType = outType.coerceAtLeast(0),
    outDurationUs = outDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
    loopType = loopType.coerceAtLeast(0),
    loopDurationUs = loopDurationUs.coerceIn(ClipAnimation.MIN_LOOP_DURATION_US, ClipAnimation.MAX_LOOP_DURATION_US)
)

fun ClipAnimation.toDraft(): ClipAnimationDraft = ClipAnimationDraft(
    inType = inType.coerceAtLeast(0),
    inDurationUs = inDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
    outType = outType.coerceAtLeast(0),
    outDurationUs = outDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
    loopType = loopType.coerceAtLeast(0),
    loopDurationUs = loopDurationUs.coerceIn(ClipAnimation.MIN_LOOP_DURATION_US, ClipAnimation.MAX_LOOP_DURATION_US)
)

fun ClipFilterStateDraft.toDomain(): ClipFilterState = ClipFilterState(
    filterPresetId = filterPresetId,
    filterIntensity = filterIntensity,
    effectPresetId = effectPresetId,
    effectIntensity = effectIntensity
)

fun ClipFilterState.toDraft(): ClipFilterStateDraft = ClipFilterStateDraft(
    filterPresetId = filterPresetId,
    filterIntensity = filterIntensity,
    effectPresetId = effectPresetId,
    effectIntensity = effectIntensity
)

fun OverlayKeyframeDraft.toDomain(): OverlayKeyframe = OverlayKeyframe(
    offsetUs = offsetUs,
    panX = panX,
    panY = panY,
    scale = scale,
    rotationDeg = rotationDeg,
    opacity = opacity
)

fun OverlayKeyframe.toDraft(): OverlayKeyframeDraft = OverlayKeyframeDraft(
    offsetUs = offsetUs,
    panX = panX,
    panY = panY,
    scale = scale,
    rotationDeg = rotationDeg,
    opacity = opacity
)

fun AudioDspDraft.toDomain(): AudioDspConfig = AudioDspConfig(
    eqPreset = AudioEqPreset.fromNameOrFlat(eqPreset),
    eqBandsDb = eqBandsDb,
    voiceEffect = VoiceEffect.fromId(voiceEffectId),
    noiseReduction = noiseReduction,
    autoDuck = autoDuck,
    duckAmount = duckAmount
).sanitized()

fun AudioDspConfig.toDraft(): AudioDspDraft {
    val clean = sanitized()
    return AudioDspDraft(
        eqPreset = clean.eqPreset.name,
        eqBandsDb = clean.eqBandsDb,
        voiceEffectId = clean.voiceEffect.id,
        noiseReduction = clean.noiseReduction,
        autoDuck = clean.autoDuck,
        duckAmount = clean.duckAmount
    )
}

fun AudioVolumeKeyframeDraft.toDomain(): AudioVolumeKeyframe =
    AudioVolumeKeyframe(localTimeMs = localTimeMs, volume = volume).sanitized()

fun AudioVolumeKeyframe.toDraft(): AudioVolumeKeyframeDraft {
    val clean = sanitized()
    return AudioVolumeKeyframeDraft(localTimeMs = clean.localTimeMs, volume = clean.volume)
}

fun OverlayItemDraft.toDomain(): OverlayItem {
    val resolvedType = LayerType.entries.firstOrNull { it.name == this.type } ?: LayerType.TEXT
    return OverlayItem(
        id = id,
        type = resolvedType,
        laneIndex = laneIndex,
        zIndex = zIndex,
        startUs = startUs,
        endUs = endUs,
        transform = transform.toDomain(),
        colorAdjust = colorAdjust.toDomain(),
        text = text,
        textColorArgb = textColorArgb,
        bgStyle = bgStyle,
        fontIndex = fontIndex,
        textAlpha = textAlpha,
        labelColorArgb = labelColorArgb,
        labelAlpha = labelAlpha,
        borderColorArgb = borderColorArgb,
        borderAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(borderAlpha),
        borderThickness = com.flowcut.app.engine.TextBorderMath.normalizeFraction(borderThickness),
        shadowColorArgb = shadowColorArgb,
        shadowAlpha = shadowAlpha,
        fontName = fontName,
        customFontPath = customFontPath,
        textAlign = textAlign,
        letterSpacing = letterSpacing,
        lineSpacing = lineSpacing,
        isBold = isBold,
        isItalic = isItalic,
        isUnderline = isUnderline,
        isUppercase = isUppercase,
        animInType = animInType,
        animInDurationUs = animInDurationUs,
        animOutType = animOutType,
        animOutDurationUs = animOutDurationUs,
        animLoopType = animLoopType,
        animLoopDurationUs = animLoopDurationUs.coerceIn(ClipAnimation.MIN_LOOP_DURATION_US, ClipAnimation.MAX_LOOP_DURATION_US),
        mediaPath = mediaPath,
        intrinsicWidth = intrinsicWidth,
        intrinsicHeight = intrinsicHeight,
        filterPresetId = filterPresetId,
        filterIntensity = filterIntensity,
        effectPresetId = effectPresetId,
        effectIntensity = effectIntensity,
        audioSubType = audioSubType,
        volume = volume,
        fadeInUs = fadeInUs,
        fadeOutUs = fadeOutUs,
        speed = speed,
        sourceInUs = sourceInUs,
        naturalDurationUs = naturalDurationUs,
        keyframes = keyframes.map { it.toDomain() }.sortedBy { it.offsetUs },
        maskType = maskType.coerceIn(ClipMask.TYPE_NONE, ClipMask.TYPE_MIRROR),
        maskFeather = maskFeather.coerceIn(0.0f, 1.0f),
        maskInvert = maskInvert,
        maskCenterX = maskCenterX.coerceIn(0.0f, 1.0f),
        maskCenterY = maskCenterY.coerceIn(0.0f, 1.0f),
        maskWidth = maskWidth.coerceIn(0.1f, 2.0f),
        maskHeight = maskHeight.coerceIn(0.1f, 2.0f),
        maskRotationDeg = maskRotationDeg.coerceIn(-180.0f, 180.0f),
        maskCornerRadius = maskCornerRadius.coerceIn(0.0f, 0.5f),
        blendMode = BlendMode.fromId(blendMode),
        cropLeft = cropLeft,
        cropTop = cropTop,
        cropRight = cropRight,
        cropBottom = cropBottom,
        chromaEnabled = chromaEnabled,
        chromaColorArgb = chromaColorArgb,
        chromaThreshold = chromaThreshold,
        chromaBlend = chromaBlend,
        adjustBrightness = adjustBrightness,
        adjustContrast = adjustContrast,
        adjustSaturation = adjustSaturation,
        adjustClarity = adjustClarity.coerceIn(-1.0f, 1.0f),
        adjustUhd = adjustUhd.coerceIn(0.0f, 1.0f),
        mosaicStyle = mosaicStyle,
        mosaicIntensity = mosaicIntensity,
        mosaicFeather = mosaicFeather,
        audioDsp = audioDsp.toDomain(),
        volumeKeyframes = AudioVolumeKeyframeMath.sanitizeList(volumeKeyframes.map { it.toDomain() })
    )
}

fun OverlayItem.toDraft(): OverlayItemDraft = OverlayItemDraft(
    id = id,
    type = type.name,
    laneIndex = laneIndex,
    zIndex = zIndex,
    startUs = startUs,
    endUs = endUs,
    transform = transform.toDraft(),
    colorAdjust = colorAdjust.toDraft(),
    text = text,
    textColorArgb = textColorArgb,
    bgStyle = bgStyle,
    fontIndex = fontIndex,
    textAlpha = textAlpha,
    labelColorArgb = labelColorArgb,
    labelAlpha = labelAlpha,
    borderColorArgb = borderColorArgb,
    borderAlpha = borderAlpha,
    borderThickness = borderThickness,
    shadowColorArgb = shadowColorArgb,
    shadowAlpha = shadowAlpha,
    fontName = fontName,
    customFontPath = customFontPath,
    textAlign = textAlign,
    letterSpacing = letterSpacing,
    lineSpacing = lineSpacing,
    isBold = isBold,
    isItalic = isItalic,
    isUnderline = isUnderline,
    isUppercase = isUppercase,
    animInType = animInType,
    animInDurationUs = animInDurationUs,
    animOutType = animOutType,
    animOutDurationUs = animOutDurationUs,
    animLoopType = animLoopType,
    animLoopDurationUs = animLoopDurationUs.coerceIn(ClipAnimation.MIN_LOOP_DURATION_US, ClipAnimation.MAX_LOOP_DURATION_US),
    mediaPath = mediaPath,
    intrinsicWidth = intrinsicWidth,
    intrinsicHeight = intrinsicHeight,
    filterPresetId = filterPresetId,
    filterIntensity = filterIntensity,
    effectPresetId = effectPresetId,
    effectIntensity = effectIntensity,
    audioSubType = audioSubType,
    volume = volume,
    fadeInUs = fadeInUs,
    fadeOutUs = fadeOutUs,
    speed = speed,
    sourceInUs = sourceInUs,
    naturalDurationUs = naturalDurationUs,
    keyframes = keyframes.map { it.toDraft() },
    maskType = maskType,
    maskFeather = maskFeather,
    maskInvert = maskInvert,
    maskCenterX = maskCenterX,
    maskCenterY = maskCenterY,
    maskWidth = maskWidth,
    maskHeight = maskHeight,
    maskRotationDeg = maskRotationDeg,
    maskCornerRadius = maskCornerRadius,
    blendMode = blendMode.id,
    cropLeft = cropLeft,
    cropTop = cropTop,
    cropRight = cropRight,
    cropBottom = cropBottom,
    chromaEnabled = chromaEnabled,
    chromaColorArgb = chromaColorArgb,
    chromaThreshold = chromaThreshold,
    chromaBlend = chromaBlend,
    adjustBrightness = adjustBrightness,
    adjustContrast = adjustContrast,
    adjustSaturation = adjustSaturation,
    adjustClarity = adjustClarity,
    adjustUhd = adjustUhd,
    mosaicStyle = mosaicStyle,
    mosaicIntensity = mosaicIntensity,
    mosaicFeather = mosaicFeather,
    audioDsp = audioDsp.toDraft(),
    volumeKeyframes = AudioVolumeKeyframeMath.sanitizeList(volumeKeyframes).map { it.toDraft() }
)

/**
 * Pure-filesystem + [DraftIndexStore] engine backing [ProjectStore].
 *
 * Implements FlowCut Draft System v2:
 * - Fast SQLite summary index ([DraftIndexDatabase]) for instant "My Drafts" loading without
 *   parsing every `project.json` file on disk, plus automatic self-healing rebuild if the DB is
 *   missing or corrupted.
 * - Isolated per-project folders (`filesDir/drafts/{projectId}/`) containing:
 *   - `project.json` (atomic temp + flush + fsync + rename)
 *   - `project.json.bak` (mirror backup for crash/corruption recovery)
 *   - `cover.jpg` (lightweight pre-rendered cover thumbnail)
 *   - `cache/` (`reversed_clips/`, `thumbnails/`, `waveforms/`)
 * - Normalized `schemaVersion = 2` [MediaAssetDraft] pool deduplicating shared source URIs.
 * - 100% lossless auto-migration from legacy `schemaVersion = 1` flat drafts (`drafts/{id}.json`,
 *   `drafts/index.json`, and root `project.json`).
 *
 * Kept Android-free via injected callbacks so every lifecycle path can be exhaustively tested
 * on the JVM.
 */
internal class ProjectStoreEngine(
    private val filesDir: File,
    private val cacheDir: File,
    private val indexStore: DraftIndexStore,
    private val isMediaAvailable: (String) -> Boolean = { true },
    private val coverGenerator: (FullProjectDraft, File) -> Boolean = { _, _ -> false },
    private val displayNameResolver: (String) -> String = { ZeroCopyImportPolicy.inferDisplayName(it) },
    private val fileSizeResolver: (String) -> Long = { defaultFileSize(it) },
    private val logger: (String, Throwable?) -> Unit = { _, _ -> }
) {
    private val legacyRootProjectFile: File
        get() = File(filesDir, "project.json")

    private val draftsDir: File
        get() = DraftDirectoryLayout.draftsRoot(filesDir).apply { if (!exists()) mkdirs() }

    private val legacyIndexFile: File
        get() = File(draftsDir, DraftDirectoryLayout.LEGACY_INDEX_FILE_NAME)

    private val clipsDir: File
        get() = File(filesDir, "clips").apply { if (!exists()) mkdirs() }

    private val mediaDir: File
        get() = File(filesDir, "media").apply { if (!exists()) mkdirs() }

    private val legacyReversedClipsDir: File
        get() = File(cacheDir, "reversed_clips")

    private val internalRoots: Set<String> by lazy {
        setOf(
            File(filesDir, "clips").absolutePath,
            File(filesDir, "media").absolutePath,
            DraftDirectoryLayout.draftsRoot(filesDir).absolutePath,
            File(cacheDir, "reversed_clips").absolutePath
        )
    }

    @Volatile
    private var migrationChecked = false

    fun projectDirFor(draftId: String): File =
        DraftDirectoryLayout.projectDir(filesDir, draftId)

    fun projectJsonFor(draftId: String): File =
        DraftDirectoryLayout.projectJsonFile(filesDir, draftId)

    fun projectBackupFor(draftId: String): File =
        DraftDirectoryLayout.projectJsonBackupFile(filesDir, draftId)

    fun coverFileFor(draftId: String): File =
        DraftDirectoryLayout.coverFile(filesDir, draftId)

    fun cacheDirFor(draftId: String): File =
        DraftDirectoryLayout.cacheDir(filesDir, draftId).apply { if (!exists()) mkdirs() }

    fun reversedClipsDirFor(draftId: String): File =
        DraftDirectoryLayout.reversedClipsDir(filesDir, draftId).apply { if (!exists()) mkdirs() }

    private fun readDraftFileWithBackup(draftId: String): FullProjectDraft? {
        val primary = projectJsonFor(draftId)
        val backup = projectBackupFor(draftId)
        if (primary.exists() && primary.isFile) {
            try {
                return decodeFullDraft(primary.readText())
            } catch (e: NewerProjectException) {
                throw e
            } catch (err: Exception) {
                logger("Primary project.json corrupted for $draftId, attempting .bak recovery", err)
            }
        }
        if (backup.exists() && backup.isFile) {
            try {
                val recovered = decodeFullDraft(backup.readText())
                // Self-heal primary project.json from valid backup
                try {
                    ProjectStore.atomicWriteTextSafely(
                        target = primary,
                        content = projectJson.encodeToString(recovered),
                        onFailureLog = { msg, e -> logger(msg, e) }
                    )
                } catch (_: Throwable) {
                }
                return recovered
            } catch (e: NewerProjectException) {
                throw e
            } catch (err: Exception) {
                logger("Backup project.json.bak also unreadable for $draftId", err)
            }
        }
        return null
    }

    private fun writeDraftBlueprintAtomic(draftId: String, draft: FullProjectDraft): String {
        val dir = projectDirFor(draftId)
        if (!dir.exists()) dir.mkdirs()
        val encoded = projectJson.encodeToString(draft)
        val result = ProjectStore.atomicWriteWithBackupSafely(
            target = projectJsonFor(draftId),
            backup = projectBackupFor(draftId),
            content = encoded,
            onFailureLog = { msg, err -> logger(msg, err) }
        )
        result.exceptionOrNull()?.let { throw it }
        return encoded
    }

    private fun resolveCoverPathForSummary(draftId: String, draft: FullProjectDraft): String? {
        val localCover = coverFileFor(draftId)
        if (localCover.exists() && localCover.length() > 0L) {
            return localCover.absolutePath
        }
        return draft.customCoverPath?.takeIf { it.isNotBlank() }
            ?: draft.project.clips.firstOrNull()?.path
    }

    private fun hasAnyV2DraftFolderOnDisk(): Boolean {
        val root = DraftDirectoryLayout.draftsRoot(filesDir)
        if (!root.exists() || !root.isDirectory) return false
        return root.listFiles()?.any { child ->
            child.isDirectory &&
                (File(child, DraftDirectoryLayout.PROJECT_JSON_NAME).exists() ||
                    File(child, DraftDirectoryLayout.PROJECT_JSON_BACKUP_NAME).exists())
        } == true
    }

    private fun hasAnyLegacyFlatFiles(): Boolean {
        val root = DraftDirectoryLayout.draftsRoot(filesDir)
        if (root.exists() && root.isDirectory) {
            val hasFlat = root.listFiles()?.any { f ->
                f.isFile && f.extension.equals("json", ignoreCase = true)
            } == true
            if (hasFlat) return true
        }
        return legacyRootProjectFile.exists() && legacyRootProjectFile.isFile
    }

    private fun normalizeBlueprint(draft: FullProjectDraft): FullProjectDraft =
        DraftAssetPoolNormalizer.normalize(
            draft = draft,
            internalRootPaths = internalRoots,
            fileSizeResolver = fileSizeResolver,
            displayNameResolver = displayNameResolver
        )

    /**
     * Auto-migrates all legacy `schemaVersion = 1` flat drafts (`filesDir/drafts/{id}.json`,
     * `filesDir/drafts/index.json`, and root `filesDir/project.json`) into isolated
     * `filesDir/drafts/{projectId}/project.json` folders + SQLite summary index with zero data loss.
     */
    fun ensureMigratedLocked() {
        if (migrationChecked && !hasAnyLegacyFlatFiles()) return

        val root = draftsDir
        val legacyIndex: ProjectDraftIndex? = if (legacyIndexFile.exists()) {
            try {
                projectJson.decodeFromString<ProjectDraftIndex>(legacyIndexFile.readText())
            } catch (_: Exception) {
                null
            }
        } else null

        val legacySummaryById = legacyIndex?.drafts?.associateBy { it.id }.orEmpty()
        val flatFiles = root.listFiles()?.filter { f ->
            f.isFile &&
                f.extension.equals("json", ignoreCase = true) &&
                !f.name.equals(DraftDirectoryLayout.LEGACY_INDEX_FILE_NAME, ignoreCase = true)
        }.orEmpty()

        var migratedAny = false
        val now = System.currentTimeMillis()
        var preferredActiveId = legacyIndex?.activeDraftId

        // 1. Migrate legacy flat multi-draft files (`filesDir/drafts/{id}.json`)
        for (flatFile in flatFiles) {
            try {
                val decoded = decodeFullDraft(flatFile.readText())
                val rawId = decoded.draftId.ifBlank { flatFile.nameWithoutExtension }
                val safeId = DraftDirectoryLayout.sanitizeProjectId(rawId)
                val legacySummary = legacySummaryById[rawId] ?: legacySummaryById[safeId]
                val resolvedTitle = decoded.title.trim()
                    .ifEmpty { legacySummary?.title?.trim().orEmpty() }
                    .ifEmpty { "Project 1" }
                val resolvedUpdated = when {
                    decoded.updatedAtMs > 0L -> decoded.updatedAtMs
                    (legacySummary?.updatedAtMs ?: 0L) > 0L -> legacySummary!!.updatedAtMs
                    flatFile.lastModified() > 0L -> flatFile.lastModified()
                    else -> now
                }
                val upgraded = normalizeBlueprint(
                    decoded.copy(
                        schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
                        draftId = safeId,
                        title = resolvedTitle,
                        updatedAtMs = resolvedUpdated,
                        project = decoded.project.copy(schemaVersion = CURRENT_PROJECT_SCHEMA)
                    )
                )
                // Only overwrite if v2 folder doesn't already have a newer blueprint
                val targetJson = projectJsonFor(safeId)
                if (!targetJson.exists()) {
                    writeDraftBlueprintAtomic(safeId, upgraded)
                    try {
                        coverGenerator(upgraded, coverFileFor(safeId))
                    } catch (_: Throwable) {
                    }
                }
                val finalDraft = readDraftFileWithBackup(safeId) ?: upgraded
                val health = DraftMediaHealthChecker.inspectDraft(finalDraft, isMediaAvailable)
                val summary = DraftLibraryUtils.summarizeDraft(
                    draft = finalDraft,
                    id = safeId,
                    fallbackTitle = resolvedTitle,
                    nowMs = now,
                    overrideCoverPath = resolveCoverPathForSummary(safeId, finalDraft),
                    hasMissingMedia = health.hasMissingMedia
                )
                safeUpsertSummary(summary)
                if (preferredActiveId == rawId) {
                    preferredActiveId = safeId
                }
                // Delete legacy flat file ONLY after v2 folder and index are persisted
                try {
                    flatFile.delete()
                } catch (_: Throwable) {
                }
                migratedAny = true
            } catch (e: NewerProjectException) {
                throw e
            } catch (err: Exception) {
                logger("Failed migrating legacy flat draft ${flatFile.name}", err)
            }
        }

        // Remove legacy index.json once no legacy flat draft files remain
        if (legacyIndexFile.exists()) {
            val remainingFlat = root.listFiles()?.any { f ->
                f.isFile &&
                    f.extension.equals("json", ignoreCase = true) &&
                    !f.name.equals(DraftDirectoryLayout.LEGACY_INDEX_FILE_NAME, ignoreCase = true)
            } == true
            if (!remainingFlat) {
                try {
                    legacyIndexFile.delete()
                } catch (_: Throwable) {
                }
            }
        }

        // 2. Migrate legacy root `filesDir/project.json` when no v2 drafts exist yet
        if (legacyRootProjectFile.exists() && legacyRootProjectFile.isFile) {
            val hasV2Already = hasAnyV2DraftFolderOnDisk()
            if (!hasV2Already) {
                try {
                    val legacy = decodeFullDraft(legacyRootProjectFile.readText())
                    if (legacy.project.clips.isNotEmpty()) {
                        val safeId = DraftDirectoryLayout.sanitizeProjectId(
                            legacy.draftId.ifBlank { UUID.randomUUID().toString() }
                        )
                        val title = legacy.title.trim().ifEmpty { "Project 1" }
                        val updatedAt = if (legacy.updatedAtMs > 0L) legacy.updatedAtMs else now
                        val upgraded = normalizeBlueprint(
                            legacy.copy(
                                schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
                                draftId = safeId,
                                title = title,
                                updatedAtMs = updatedAt,
                                project = legacy.project.copy(schemaVersion = CURRENT_PROJECT_SCHEMA)
                            )
                        )
                        writeDraftBlueprintAtomic(safeId, upgraded)
                        try {
                            coverGenerator(upgraded, coverFileFor(safeId))
                        } catch (_: Throwable) {
                        }
                        val health = DraftMediaHealthChecker.inspectDraft(upgraded, isMediaAvailable)
                        val summary = DraftLibraryUtils.summarizeDraft(
                            draft = upgraded,
                            id = safeId,
                            fallbackTitle = title,
                            nowMs = now,
                            overrideCoverPath = resolveCoverPathForSummary(safeId, upgraded),
                            hasMissingMedia = health.hasMissingMedia
                        )
                        safeUpsertSummary(summary)
                        if (preferredActiveId.isNullOrBlank()) {
                            preferredActiveId = safeId
                        }
                        migratedAny = true
                    }
                } catch (e: NewerProjectException) {
                    throw e
                } catch (err: Exception) {
                    logger("Failed migrating legacy root project.json", err)
                }
            }
            // Remove legacy root mirror once safely migrated into isolated v2 folders
            if (migratedAny || hasV2Already) {
                try {
                    legacyRootProjectFile.delete()
                } catch (_: Throwable) {
                }
            }
        }

        if (!preferredActiveId.isNullOrBlank()) {
            try {
                if (indexStore.getActiveDraftId().isNullOrBlank()) {
                    indexStore.setActiveDraftId(preferredActiveId)
                }
            } catch (_: Throwable) {
            }
        }

        migrationChecked = true
    }

    /**
     * Self-healing rebuild of the SQLite Draft Summary Index from isolated
     * `filesDir/drafts/{projectId}/project.json` (falling back to `project.json.bak`).
     */
    fun rebuildIndexFromDiskLocked(): List<ProjectDraftSummary> {
        val root = draftsDir
        val now = System.currentTimeMillis()
        val rebuilt = ArrayList<ProjectDraftSummary>()
        val existingActiveId = try {
            indexStore.getActiveDraftId()
        } catch (_: Throwable) {
            null
        }

        root.listFiles()?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            val folderId = dir.name
            val primary = File(dir, DraftDirectoryLayout.PROJECT_JSON_NAME)
            val backup = File(dir, DraftDirectoryLayout.PROJECT_JSON_BACKUP_NAME)
            if (!primary.exists() && !backup.exists()) return@forEach
            try {
                val draft = readDraftFileWithBackup(folderId) ?: return@forEach
                val resolvedId = draft.draftId.ifBlank { folderId }
                val health = DraftMediaHealthChecker.inspectDraft(draft, isMediaAvailable)
                val summary = DraftLibraryUtils.summarizeDraft(
                    draft = draft,
                    id = resolvedId,
                    fallbackTitle = "Project ${rebuilt.size + 1}",
                    nowMs = if (draft.updatedAtMs > 0L) draft.updatedAtMs else primary.lastModified().takeIf { it > 0L } ?: now,
                    overrideCoverPath = resolveCoverPathForSummary(resolvedId, draft),
                    hasMissingMedia = health.hasMissingMedia
                )
                rebuilt.add(summary)
            } catch (_: NewerProjectException) {
                // Skip drafts created by a newer app version during index scan
            } catch (err: Exception) {
                logger("Skipping unreadable draft folder $folderId during index rebuild", err)
            }
        }

        val sorted = rebuilt.sortedByDescending { it.updatedAtMs }
        val resolvedActive = existingActiveId?.takeIf { id -> sorted.any { it.id == id } }
            ?: sorted.firstOrNull()?.id
        try {
            indexStore.replaceAll(sorted, resolvedActive)
        } catch (err: Throwable) {
            logger("Failed persisting rebuilt draft index", err)
        }
        return sorted
    }

    private fun safeUpsertSummary(summary: ProjectDraftSummary) {
        try {
            indexStore.upsertSummary(summary)
        } catch (err: Throwable) {
            logger("Index upsert failed, rebuilding index from disk", err)
            rebuildIndexFromDiskLocked()
        }
    }

    fun listDraftsLocked(): List<ProjectDraftSummary> {
        ensureMigratedLocked()
        val indexed = try {
            indexStore.listSummaries()
        } catch (err: Throwable) {
            logger("Draft index query failed, triggering self-healing rebuild", err)
            return rebuildIndexFromDiskLocked()
        }

        // Self-heal if DB is empty while isolated project folders exist on disk
        if (indexed.isEmpty() && hasAnyV2DraftFolderOnDisk()) {
            return rebuildIndexFromDiskLocked()
        }

        // Fast stat-only validation (zero JSON parsing) to drop rows whose folder was removed externally
        val valid = ArrayList<ProjectDraftSummary>(indexed.size)
        val staleIds = ArrayList<String>()
        for (summary in indexed) {
            if (projectJsonFor(summary.id).exists() || projectBackupFor(summary.id).exists()) {
                valid.add(summary)
            } else {
                staleIds.add(summary.id)
            }
        }
        if (staleIds.isNotEmpty()) {
            try {
                indexStore.deleteSummaries(staleIds)
            } catch (_: Throwable) {
            }
        }
        return valid.sortedByDescending { it.updatedAtMs }
    }

    fun saveDraftLocked(draft: FullProjectDraft): ProjectDraftSummary {
        ensureMigratedLocked()
        val existingSummaries = listDraftsLocked()
        val now = System.currentTimeMillis()
        val id = DraftDirectoryLayout.sanitizeProjectId(
            draft.draftId.ifBlank { UUID.randomUUID().toString() }
        )
        val existingSummary = existingSummaries.firstOrNull { it.id == id }
        val resolvedTitle = draft.title.trim()
            .ifEmpty {
                existingSummary?.title
                    ?: DraftLibraryUtils.generateNextDefaultTitle(existingSummaries.map { it.title })
            }

        val normalizedDraft = normalizeBlueprint(
            draft.copy(
                schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
                draftId = id,
                title = resolvedTitle,
                updatedAtMs = now,
                project = draft.project.copy(schemaVersion = CURRENT_PROJECT_SCHEMA)
            )
        )

        writeDraftBlueprintAtomic(id, normalizedDraft)

        // Generate/refresh lightweight isolated cover.jpg inside filesDir/drafts/{projectId}/cover.jpg
        val coverFile = coverFileFor(id)
        try {
            coverGenerator(normalizedDraft, coverFile)
        } catch (_: Throwable) {
        }

        val health = DraftMediaHealthChecker.inspectDraft(normalizedDraft, isMediaAvailable)
        val summary = DraftLibraryUtils.summarizeDraft(
            draft = normalizedDraft,
            id = id,
            fallbackTitle = resolvedTitle,
            nowMs = now,
            overrideCoverPath = resolveCoverPathForSummary(id, normalizedDraft),
            hasMissingMedia = health.hasMissingMedia
        )
        safeUpsertSummary(summary)
        try {
            indexStore.setActiveDraftId(id)
        } catch (_: Throwable) {
        }
        return summary
    }

    fun loadDraftLocked(draftId: String): FullProjectDraft? {
        ensureMigratedLocked()
        val safeId = DraftDirectoryLayout.sanitizeProjectId(draftId)
        val loaded = readDraftFileWithBackup(safeId) ?: return null
        val stamped = if (loaded.draftId.isBlank()) loaded.copy(draftId = safeId) else loaded
        try {
            indexStore.setActiveDraftId(safeId)
        } catch (_: Throwable) {
        }
        return stamped
    }

    fun updateDraftMissingMediaLocked(draftId: String, hasMissingMedia: Boolean): List<ProjectDraftSummary> {
        ensureMigratedLocked()
        val safeId = DraftDirectoryLayout.sanitizeProjectId(draftId)
        try {
            indexStore.updateMissingMedia(safeId, hasMissingMedia)
        } catch (_: Throwable) {
        }
        return listDraftsLocked()
    }

    fun saveFullLocked(draft: FullProjectDraft) {
        if (draft.project.clips.isNotEmpty() || draft.draftId.isNotBlank()) {
            saveDraftLocked(draft)
        } else {
            val stamped = draft.copy(
                schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
                project = draft.project.copy(schemaVersion = CURRENT_PROJECT_SCHEMA)
            )
            ProjectStore.atomicWriteTextSafely(
                target = legacyRootProjectFile,
                content = projectJson.encodeToString(stamped),
                onFailureLog = { msg, err -> logger(msg, err) }
            )
        }
    }

    fun loadFullLocked(): FullProjectDraft {
        ensureMigratedLocked()
        val summaries = listDraftsLocked()
        val activeId = try {
            indexStore.getActiveDraftId()
        } catch (_: Throwable) {
            null
        } ?: summaries.firstOrNull()?.id

        if (activeId != null) {
            val loaded = loadDraftLocked(activeId)
            if (loaded != null) return loaded
        }
        for (summary in summaries) {
            val loaded = loadDraftLocked(summary.id)
            if (loaded != null) return loaded
        }
        if (legacyRootProjectFile.exists()) {
            return try {
                decodeFullDraft(legacyRootProjectFile.readText())
            } catch (e: NewerProjectException) {
                throw e
            } catch (_: Exception) {
                FullProjectDraft()
            }
        }
        return FullProjectDraft()
    }

    fun renameDraftLocked(draftId: String, newTitle: String): List<ProjectDraftSummary> {
        ensureMigratedLocked()
        val cleanTitle = newTitle.trim()
        if (cleanTitle.isEmpty()) return listDraftsLocked()
        val safeId = DraftDirectoryLayout.sanitizeProjectId(draftId)
        val existing = readDraftFileWithBackup(safeId)
        if (existing != null) {
            val updated = existing.copy(title = cleanTitle)
            try {
                writeDraftBlueprintAtomic(safeId, updated)
            } catch (err: Throwable) {
                logger("Failed writing renamed draft $safeId", err)
            }
        }
        try {
            indexStore.updateTitle(safeId, cleanTitle)
        } catch (_: Throwable) {
            return rebuildIndexFromDiskLocked()
        }
        return listDraftsLocked()
    }

    fun duplicateDraftLocked(draftId: String): Pair<ProjectDraftSummary, List<ProjectDraftSummary>>? {
        ensureMigratedLocked()
        val srcId = DraftDirectoryLayout.sanitizeProjectId(draftId)
        val source = readDraftFileWithBackup(srcId) ?: return null
        val existingSummaries = listDraftsLocked()
        val now = System.currentTimeMillis()
        val newId = DraftDirectoryLayout.sanitizeProjectId(UUID.randomUUID().toString())
        val baseTitle = source.title.trim().ifEmpty { "Project" }
        val newTitle = DraftLibraryUtils.generateUniqueTitle("$baseTitle Copy", existingSummaries.map { it.title })

        val srcDir = projectDirFor(srcId)
        val dstDir = projectDirFor(newId).apply { mkdirs() }

        // Copy project-scoped cover.jpg & cache/ (reversed clips, etc.) and remap internal paths
        val remappedPaths = HashMap<String, String>()
        val srcCover = coverFileFor(srcId)
        val dstCover = coverFileFor(newId)
        if (srcCover.exists() && srcCover.isFile) {
            try {
                srcCover.copyTo(dstCover, overwrite = true)
                remappedPaths[srcCover.absolutePath] = dstCover.absolutePath
            } catch (_: Throwable) {
            }
        }
        val srcCacheDir = DraftDirectoryLayout.cacheDir(filesDir, srcId)
        val dstCacheDir = DraftDirectoryLayout.cacheDir(filesDir, newId)
        if (srcCacheDir.exists() && srcCacheDir.isDirectory) {
            srcCacheDir.walkTopDown().forEach { srcFile ->
                if (srcFile.isFile) {
                    val rel = srcFile.relativeTo(srcCacheDir).path
                    val dstFile = File(dstCacheDir, rel)
                    try {
                        dstFile.parentFile?.mkdirs()
                        srcFile.copyTo(dstFile, overwrite = true)
                        remappedPaths[srcFile.absolutePath] = dstFile.absolutePath
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        fun remap(path: String?): String? {
            if (path.isNullOrBlank()) return path
            return remappedPaths[path] ?: if (path.startsWith(srcDir.absolutePath + File.separator)) {
                dstDir.absolutePath + path.removePrefix(srcDir.absolutePath)
            } else {
                path
            }
        }

        val remappedClips = source.project.clips.map { clip ->
            clip.copy(
                path = remap(clip.path) ?: clip.path,
                originalUri = remap(clip.originalUri),
                reversedUri = remap(clip.reversedUri)
            )
        }
        val remappedLayers = source.layerItems.map { item ->
            item.copy(mediaPath = remap(item.mediaPath) ?: item.mediaPath)
        }
        val remappedAssets = source.assets.map { asset ->
            asset.copy(uri = remap(asset.uri) ?: asset.uri)
        }

        val duplicated = normalizeBlueprint(
            source.copy(
                schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
                draftId = newId,
                title = newTitle,
                updatedAtMs = now,
                customCoverPath = remap(source.customCoverPath),
                project = source.project.copy(
                    clips = remappedClips,
                    schemaVersion = CURRENT_PROJECT_SCHEMA
                ),
                layerItems = remappedLayers,
                assets = remappedAssets
            )
        )

        writeDraftBlueprintAtomic(newId, duplicated)
        if (!dstCover.exists()) {
            try {
                coverGenerator(duplicated, dstCover)
            } catch (_: Throwable) {
            }
        }
        val health = DraftMediaHealthChecker.inspectDraft(duplicated, isMediaAvailable)
        val summary = DraftLibraryUtils.summarizeDraft(
            draft = duplicated,
            id = newId,
            fallbackTitle = newTitle,
            nowMs = now,
            overrideCoverPath = resolveCoverPathForSummary(newId, duplicated),
            hasMissingMedia = health.hasMissingMedia
        )
        safeUpsertSummary(summary)
        return Pair(summary, listDraftsLocked())
    }

    fun deleteDraftsLocked(draftIds: Collection<String>): List<ProjectDraftSummary> {
        ensureMigratedLocked()
        val idsToDelete = draftIds
            .filter { it.isNotBlank() }
            .map { DraftDirectoryLayout.sanitizeProjectId(it) }
            .toSet()
        if (idsToDelete.isEmpty()) return listDraftsLocked()

        val prevActive = try {
            indexStore.getActiveDraftId()
        } catch (_: Throwable) {
            null
        }

        // Delete each isolated per-project directory recursively (zero orphaned cache files!)
        for (safeId in idsToDelete) {
            val dir = projectDirFor(safeId)
            if (dir.exists()) {
                try {
                    dir.deleteRecursively()
                } catch (err: Throwable) {
                    logger("Failed deleting isolated draft folder $safeId", err)
                }
            }
            // Also remove any lingering legacy flat file if present
            val legacyFlat = DraftDirectoryLayout.legacyFlatDraftFile(filesDir, safeId)
            if (legacyFlat.exists()) {
                try {
                    legacyFlat.delete()
                } catch (_: Throwable) {
                }
            }
        }

        try {
            indexStore.deleteSummaries(idsToDelete)
        } catch (_: Throwable) {
            rebuildIndexFromDiskLocked()
        }

        val remaining = listDraftsLocked()
        if (prevActive in idsToDelete) {
            try {
                indexStore.setActiveDraftId(remaining.firstOrNull()?.id)
            } catch (_: Throwable) {
            }
        }
        if (remaining.isEmpty() && legacyRootProjectFile.exists()) {
            try {
                legacyRootProjectFile.delete()
            } catch (_: Throwable) {
            }
        }
        cleanupOrphanClipsLocked(extraActiveProject = null, extraActiveDraft = null)
        return remaining
    }

    fun cleanupOrphanClipsLocked(
        extraActiveProject: Project? = null,
        extraActiveDraft: FullProjectDraft? = null
    ) {
        ensureMigratedLocked()
        val summaries = listDraftsLocked()
        val loadedDrafts = ArrayList<FullProjectDraft>(summaries.size + 2)
        for (summary in summaries) {
            try {
                readDraftFileWithBackup(summary.id)?.let { loadedDrafts.add(it) }
            } catch (_: Exception) {
            }
        }
        if (extraActiveDraft != null) {
            loadedDrafts.add(extraActiveDraft)
        } else if (extraActiveProject != null) {
            loadedDrafts.add(FullProjectDraft(project = extraActiveProject))
        }
        val activePaths = DraftLibraryUtils.collectReferencedMediaPaths(loadedDrafts)

        // Clean legacy shared clipsDir / mediaDir / cacheDir/reversed_clips
        clipsDir.listFiles()?.forEach { file ->
            if (file.isFile && !activePaths.contains(file.absolutePath)) {
                if (!ProjectStore.isSidecarForActivePath(file.absolutePath, activePaths)) {
                    file.delete()
                }
            }
        }
        mediaDir.listFiles()?.forEach { file ->
            if (file.isFile && !activePaths.contains(file.absolutePath)) {
                file.delete()
            }
        }
        if (legacyReversedClipsDir.exists() && legacyReversedClipsDir.isDirectory) {
            legacyReversedClipsDir.listFiles()?.forEach { file ->
                if (file.isFile && !activePaths.contains(file.absolutePath)) {
                    file.delete()
                }
            }
        }
        // Clean unreferenced reversed clips inside each active project's isolated cache/reversed_clips/
        for (summary in summaries) {
            val projRevDir = DraftDirectoryLayout.reversedClipsDir(filesDir, summary.id)
            if (projRevDir.exists() && projRevDir.isDirectory) {
                projRevDir.listFiles()?.forEach { file ->
                    if (file.isFile && !activePaths.contains(file.absolutePath)) {
                        file.delete()
                    }
                }
            }
        }
    }

    fun clearAllLocked() {
        if (legacyRootProjectFile.exists()) legacyRootProjectFile.delete()
        val rootTmp = File(filesDir, "project.json.tmp")
        if (rootTmp.exists()) rootTmp.delete()
        draftsDir.listFiles()?.forEach { entry ->
            try {
                if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
            } catch (_: Throwable) {
            }
        }
        clipsDir.listFiles()?.forEach { if (it.isFile) it.delete() }
        mediaDir.listFiles()?.forEach { if (it.isFile) it.delete() }
        if (legacyReversedClipsDir.exists() && legacyReversedClipsDir.isDirectory) {
            legacyReversedClipsDir.listFiles()?.forEach { if (it.isFile) it.delete() }
        }
        try {
            indexStore.clearAll()
        } catch (_: Throwable) {
        }
        migrationChecked = true
    }

    companion object {
        private fun defaultFileSize(uriOrPath: String): Long {
            if (uriOrPath.isBlank() || ZeroCopyImportPolicy.isContentUri(uriOrPath)) return -1L
            return try {
                val resolved = if (ZeroCopyImportPolicy.isFileUri(uriOrPath)) {
                    uriOrPath.removePrefix("file://")
                } else {
                    uriOrPath
                }
                val f = File(resolved)
                if (f.exists() && f.isFile) f.length() else -1L
            } catch (_: Throwable) {
                -1L
            }
        }
    }
}

class ProjectStore(private val context: Context) {
    private val ioMutex = Mutex()
    private val indexDb = DraftIndexDatabase(context.applicationContext)

    private val engine: ProjectStoreEngine by lazy {
        ProjectStoreEngine(
            filesDir = context.filesDir,
            cacheDir = context.cacheDir,
            indexStore = indexDb,
            isMediaAvailable = { uri -> DraftMediaHealthChecker.isMediaUriAvailable(context, uri) },
            coverGenerator = { draft, outFile -> generateProjectCoverJpg(context, draft, outFile) },
            displayNameResolver = { uri -> ZeroCopyImportPolicy.queryDisplayNameOrFallback(context, uri) },
            fileSizeResolver = { uri -> resolveFileSizeBytes(context, uri) },
            logger = { msg, err ->
                try {
                    if (err != null) android.util.Log.w("ProjectStore", msg, err)
                    else android.util.Log.w("ProjectStore", msg)
                } catch (_: Throwable) {
                    System.err.println("ProjectStore: $msg")
                }
            }
        )
    }

    fun projectDirFor(draftId: String): File = engine.projectDirFor(draftId)

    fun cacheDirFor(draftId: String): File = engine.cacheDirFor(draftId)

    fun reversedClipsDirFor(draftId: String): File = engine.reversedClipsDirFor(draftId)

    fun coverFileFor(draftId: String): File = engine.coverFileFor(draftId)

    suspend fun listDrafts(): List<ProjectDraftSummary> = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.listDraftsLocked() }
    }

    suspend fun saveDraft(draft: FullProjectDraft): ProjectDraftSummary = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.saveDraftLocked(draft) }
    }

    /**
     * Non-throwing auto-save wrapper catching disk-full (`ENOSPC` / `IOException`) and logging cleanly
     * without crashing background coroutines while propagating coroutine cancellation normally.
     */
    suspend fun saveDraftSafely(draft: FullProjectDraft): Result<ProjectDraftSummary> = withContext(Dispatchers.IO) {
        try {
            Result.success(ioMutex.withLock { engine.saveDraftLocked(draft) })
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            try {
                android.util.Log.w("ProjectStore", "Auto-save draft failed: ${t.message}", t)
            } catch (_: Throwable) {
                System.err.println("ProjectStore: Auto-save draft failed: ${t.message}")
            }
            Result.failure(t)
        }
    }

    suspend fun loadDraft(draftId: String): FullProjectDraft? = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.loadDraftLocked(draftId) }
    }

    suspend fun updateDraftMissingMedia(
        draftId: String,
        hasMissingMedia: Boolean
    ): List<ProjectDraftSummary> = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.updateDraftMissingMediaLocked(draftId, hasMissingMedia) }
    }

    suspend fun renameDraft(draftId: String, newTitle: String): List<ProjectDraftSummary> = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.renameDraftLocked(draftId, newTitle) }
    }

    suspend fun duplicateDraft(draftId: String): Pair<ProjectDraftSummary, List<ProjectDraftSummary>>? = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.duplicateDraftLocked(draftId) }
    }

    suspend fun deleteDraft(draftId: String): List<ProjectDraftSummary> =
        deleteDrafts(listOf(draftId))

    suspend fun deleteDrafts(draftIds: Collection<String>): List<ProjectDraftSummary> = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.deleteDraftsLocked(draftIds) }
    }

    suspend fun saveFull(draft: FullProjectDraft): Unit = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.saveFullLocked(draft) }
    }

    suspend fun save(project: Project): Unit = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val stamped = project.copy(schemaVersion = CURRENT_PROJECT_SCHEMA)
            val existing = engine.loadFullLocked()
            engine.saveFullLocked(existing.copy(project = stamped))
        }
    }

    suspend fun loadFull(): FullProjectDraft = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.loadFullLocked() }
    }

    suspend fun load(): Project = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.loadFullLocked().project }
    }

    suspend fun cleanupOrphanClipsAcrossAllDrafts(
        extraActiveProject: Project? = null,
        extraActiveDraft: FullProjectDraft? = null
    ): Unit = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.cleanupOrphanClipsLocked(extraActiveProject, extraActiveDraft) }
    }

    suspend fun cleanupOrphanClips(activeProject: Project): Unit =
        cleanupOrphanClipsAcrossAllDrafts(extraActiveProject = activeProject)

    suspend fun clearAll(): Unit = withContext(Dispatchers.IO) {
        ioMutex.withLock { engine.clearAllLocked() }
    }

    companion object {
        private const val COVER_MAX_EDGE_PX = 384
        private const val COVER_JPEG_QUALITY = 82

        /**
         * Atomically writes [content] to [target] via `.tmp` + `flush()` + `fd.sync()` + `rename`,
         * mirroring any existing valid [target] to [backup] (`project.json.bak`) beforehand so
         * sudden power loss or disk-full errors can always recover the last known good blueprint.
         */
        internal fun atomicWriteWithBackupSafely(
            target: File,
            backup: File,
            content: String,
            onFailureLog: (String, Throwable) -> Unit = { _, _ -> },
            tempWriter: (File, ByteArray) -> Unit = defaultDurableWriter()
        ): Result<Unit> {
            // Mirror existing valid target into backup before replacing target
            if (target.exists() && target.isFile && target.length() > 0L) {
                try {
                    val prevText = target.readText(Charsets.UTF_8)
                    if (prevText.isNotBlank()) {
                        atomicWriteTextSafely(
                            target = backup,
                            content = prevText,
                            onFailureLog = { _, _ -> },
                            tempWriter = tempWriter
                        )
                    }
                } catch (_: Throwable) {
                    // Best-effort backup mirror; do not block primary write
                }
            }
            return atomicWriteTextSafely(
                target = target,
                content = content,
                onFailureLog = onFailureLog,
                tempWriter = tempWriter
            )
        }

        private fun defaultDurableWriter(): (File, ByteArray) -> Unit = { file, data ->
            java.io.FileOutputStream(file).use { fos ->
                fos.write(data)
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: Throwable) {
                    // Best-effort durability sync (some virtual/test FS may not support fsync)
                }
            }
        }

        internal fun atomicWriteTextSafely(
            target: File,
            content: String,
            onFailureLog: (String, Throwable) -> Unit = { _, _ -> },
            tempWriter: (File, ByteArray) -> Unit = defaultDurableWriter()
        ): Result<Unit> {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tempFile = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
            val bytes = content.toByteArray(Charsets.UTF_8)
            return runCatching {
                tempWriter(tempFile, bytes)
                if (tempFile.exists() && !tempFile.renameTo(target)) {
                    tempWriter(target, bytes)
                    tempFile.delete()
                }
            }.onFailure { err ->
                onFailureLog("atomicWriteText failed for ${target.name}: ${err.message}", err)
            }.also {
                if (tempFile.exists()) {
                    try { tempFile.delete() } catch (_: Exception) {}
                }
            }
        }

        internal fun isSidecarForActivePath(filePath: String, activePaths: Set<String>): Boolean {
            if (!filePath.endsWith(".idx", ignoreCase = true)) return false
            val stem = filePath.dropLast(4)
            if (stem.isEmpty()) return false
            if (activePaths.contains(stem)) return true
            val stemDot = "$stem."
            for (active in activePaths) {
                if (active.startsWith(stemDot) && active.indexOf('/', stemDot.length) < 0) {
                    return true
                }
            }
            return false
        }

        private fun resolveFileSizeBytes(context: Context, uriOrPath: String): Long {
            if (uriOrPath.isBlank()) return -1L
            return try {
                if (ZeroCopyImportPolicy.isContentUri(uriOrPath)) {
                    context.contentResolver.openFileDescriptor(android.net.Uri.parse(uriOrPath), "r")
                        ?.use { it.statSize } ?: -1L
                } else {
                    val resolved = if (ZeroCopyImportPolicy.isFileUri(uriOrPath)) {
                        android.net.Uri.parse(uriOrPath).path ?: uriOrPath.removePrefix("file://")
                    } else {
                        uriOrPath
                    }
                    val f = File(resolved)
                    if (f.exists() && f.isFile) f.length() else -1L
                }
            } catch (_: Throwable) {
                -1L
            }
        }

        private fun generateProjectCoverJpg(
            context: Context,
            draft: FullProjectDraft,
            coverFile: File
        ): Boolean {
            val sourcePath = draft.customCoverPath?.takeIf { it.isNotBlank() }
                ?: draft.project.clips.firstOrNull()?.path?.takeIf { it.isNotBlank() }
                ?: return false

            val bmp = try {
                when {
                    StillClipMediaDecoder.isDirectStillClipPath(sourcePath) -> {
                        StillClipMediaDecoder.decodePreviewBitmap(
                            path = sourcePath,
                            maxW = COVER_MAX_EDGE_PX,
                            maxH = COVER_MAX_EDGE_PX,
                            preferredConfig = android.graphics.Bitmap.Config.RGB_565
                        )
                    }
                    ZeroCopyImportPolicy.isContentUri(sourcePath) -> {
                        val uri = android.net.Uri.parse(sourcePath)
                        val mime = try { context.contentResolver.getType(uri).orEmpty() } catch (_: Throwable) { "" }
                        if (mime.startsWith("image/")) {
                            StillClipMediaDecoder.decodePreviewBitmapFromUri(
                                context = context,
                                uri = uri,
                                maxW = COVER_MAX_EDGE_PX,
                                maxH = COVER_MAX_EDGE_PX,
                                preferredConfig = android.graphics.Bitmap.Config.RGB_565
                            )
                        } else {
                            com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmapFromUri(
                                context = context,
                                uri = uri,
                                timeUs = draft.coverTimeUs.coerceAtLeast(0L),
                                maxEdgePx = COVER_MAX_EDGE_PX,
                                fastKeyframe = true,
                                preferredConfig = android.graphics.Bitmap.Config.RGB_565
                            )
                        }
                    }
                    else -> {
                        com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmap(
                            filePath = sourcePath,
                            timeUs = draft.coverTimeUs.coerceAtLeast(0L),
                            maxEdgePx = COVER_MAX_EDGE_PX,
                            fastKeyframe = true,
                            preferredConfig = android.graphics.Bitmap.Config.RGB_565
                        )
                    }
                }
            } catch (_: Throwable) {
                null
            } ?: return false

            return try {
                coverFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
                val tmp = File(coverFile.parentFile, "${coverFile.name}.${UUID.randomUUID()}.tmp")
                java.io.FileOutputStream(tmp).use { fos ->
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, COVER_JPEG_QUALITY, fos)
                    fos.flush()
                }
                if (!tmp.renameTo(coverFile)) {
                    tmp.copyTo(coverFile, overwrite = true)
                    tmp.delete()
                }
                true
            } catch (_: Throwable) {
                false
            } finally {
                try { bmp.recycle() } catch (_: Throwable) {}
            }
        }
    }
}
