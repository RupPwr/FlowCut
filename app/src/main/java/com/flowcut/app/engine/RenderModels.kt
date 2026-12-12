package com.flowcut.app.engine

import android.opengl.Matrix
import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.core.model.TransitionType
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlayheadReader
import com.flowcut.app.core.time.usToMs
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Default preview canvas dimensions (720x1280, 9:16 portrait).
 * Export stays at full user-selected output resolution.
 */
const val PREVIEW_W: Int = 720
const val PREVIEW_H: Int = 1280

/** Active core architecture flag (always true). */
const val USE_NEW_CORE: Boolean = true

typealias ClipFilterState = ClipFilterParams

/**
 * Minimal [PlayheadReader] implementation for testing or standalone playback.
 */
class DefaultPlayheadReader(
    @Volatile override var timeUs: Long = 0L,
    @Volatile override var mode: PlayMode = PlayMode.PAUSED,
    @Volatile override var generation: Int = 0
) : PlayheadReader

/**
 * Zero-allocation container holding resolved frame metadata.
 */
class ResolvedFrame {
    var clipAIndex: Int = -1
    var clipAId: String? = null
    var clipAPath: String? = null
    var clipASourceUs: Long = 0L

    var isTransition: Boolean = false
    var clipBIndex: Int = -1
    var clipBId: String? = null
    var clipBPath: String? = null
    var clipBSourceUs: Long = 0L

    var transitionType: TransitionType = TransitionType.NONE
    var linearP: Float = 0f
    var generation: Int = 0
    var tUs: Long = 0L

    fun reset() {
        clipAIndex = -1
        clipAId = null
        clipAPath = null
        clipASourceUs = 0L
        isTransition = false
        clipBIndex = -1
        clipBId = null
        clipBPath = null
        clipBSourceUs = 0L
        transitionType = TransitionType.NONE
        linearP = 0f
        generation = 0
        tUs = 0L
    }
}

/**
 * Reusable zero-allocation holder for resolved filter/effect preset and intensity state.
 */
class MutableFilterEffectOut {
    var filterPresetId: Int = 0
    var filterIntensity: Float = 1.0f
    var effectPresetId: Int = 0
    var effectIntensity: Float = 1.0f
}

/**
 * Per-clip transform state: rotation in degrees (continuous Float),
 * horizontal mirror, scale, pan, opacity, and crop rect / aspect mode.
 */
data class ClipTransform(
    var rotationDeg: Float = 0f,
    var isFlippedH: Boolean = false,
    var scale: Float = 1.0f, // 0.25f to 5.0f
    var panX: Float = 0.0f,  // normalized screen offset
    var panY: Float = 0.0f,  // normalized screen offset
    var opacity: Float = 1.0f, // 0.0f to 1.0f, default 1.0f = 100%
    var cropAspectMode: AspectRatioMode = AspectRatioMode.ORIGINAL,
    var customCropEnabled: Boolean = false,
    var cropLeft: Float = 0.0f,
    var cropTop: Float = 0.0f,
    var cropRight: Float = 1.0f,
    var cropBottom: Float = 1.0f
) {
    val hasActiveCustomCrop: Boolean
        get() = customCropEnabled && (
            cropLeft > 0.001f ||
            cropTop > 0.001f ||
            cropRight < 0.999f ||
            cropBottom < 0.999f
        )

    companion object {
        val DEFAULT = ClipTransform(0f, false, 1.0f, 0.0f, 0.0f, 1.0f, AspectRatioMode.ORIGINAL)
    }
}

/**
 * Per-clip color adjustment state:
 * Normalized values in -1.0f..1.0f (sharpness & sharpPlus in 0.0f..1.0f), all defaulting to 0.0f.
 */
data class ClipColorAdjust(
    val brightness: Float = 0f,  // -1f..1f (UI: -50 to +50)
    val contrast: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val saturation: Float = 0f,  // -1f..1f (UI: -50 to +50, -1f = grayscale)
    val exposure: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val warmth: Float = 0f,      // -1f..1f (UI: -50 to +50, cool to warm)
    val tint: Float = 0f,        // -1f..1f (UI: -50 to +50, green to magenta)
    val highlights: Float = 0f,  // -1f..1f (UI: -50 to +50)
    val shadows: Float = 0f,     // -1f..1f (UI: -50 to +50)
    val sharpness: Float = 0f,   //  0f..1f (UI:  0 to 100)
    val vignette: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val clarity: Float = 0f,     // -1f..1f (UI: -50 to +50)
    val sharpPlus: Float = 0f    //  0f..1f (UI:  0 to 100)
) {
    val isIdentity: Boolean get() =
        brightness == 0f && contrast == 0f && saturation == 0f &&
        exposure == 0f && warmth == 0f && tint == 0f &&
        highlights == 0f && shadows == 0f && sharpness == 0f && vignette == 0f &&
        clarity == 0f && sharpPlus == 0f

    companion object {
        val DEFAULT = ClipColorAdjust()
    }
}

/**
 * Per-clip canvas background state:
 * NONE (black padding), COLOR (solid ARGB color), BLUR (Gaussian blur of the clip), or gradient index.
 */
enum class BackgroundType { NONE, COLOR, BLUR }

data class ClipBackground(
    val type: BackgroundType = BackgroundType.NONE,
    val colorArgb: Int = 0xFF000000.toInt(), // Used when type == COLOR
    val blurLevel: Float = 0.5f,             // 0.1f..1.0f (presets: 0.25f, 0.5f, 0.75f, 1.0f)
    val gradientIndex: Int = -1              // -1 = none, 0..5 = smooth 2-color vertical gradients
) {
    companion object {
        val DEFAULT = ClipBackground()
    }
}

/**
 * GPU layer blend modes for Video PiP, Image, Sticker, and Text overlays.
 * IDs match the C++ snapshot wire format and GLES 3.0 shader `uBlendMode` constants 1:1.
 * NORMAL (0) preserves the zero-extra-FBO hardware alpha-blending fast path.
 */
enum class BlendMode(val id: Int, val label: String) {
    NORMAL(0, "Normal"),
    MULTIPLY(1, "Multiply"),
    SCREEN(2, "Screen"),
    OVERLAY(3, "Overlay"),
    ADD(4, "Add"),
    DARKEN(5, "Darken"),
    LIGHTEN(6, "Lighten"),
    SOFT_LIGHT(7, "Soft Light");

    companion object {
        fun fromId(id: Int): BlendMode = entries.firstOrNull { it.id == id } ?: NORMAL
    }
}

/**
 * Per-clip shape mask specification with smooth anti-aliased feathering, invert, and
 * normalized mask geometry. Uses FlowCut's canonical mask shape IDs (0..6) for 1:1 parity
 * between main-track clips and overlays across live preview and offline export.
 */
data class ClipMask(
    val type: Int = TYPE_NONE,
    val feather: Float = DEFAULT_FEATHER,    // 0.0f (crisp 1-2px AA) .. 1.0f (wide smooth gradient)
    val invert: Boolean = false,
    val centerX: Float = 0.5f,               // Normalized [0.0f..1.0f]
    val centerY: Float = 0.5f,               // Normalized [0.0f..1.0f]
    val width: Float = 1.0f,                 // Relative scale [0.1f..2.0f]
    val height: Float = 1.0f,                // Relative scale [0.1f..2.0f]
    val rotationDeg: Float = 0.0f,           // Degrees [-180f..180f]
    val cornerRadius: Float = 0.15f          // Normalized [0.0f..0.5f] for Rounded Rect
) {
    val isActive: Boolean
        get() = type in TYPE_CIRCLE..TYPE_MIRROR

    fun sanitized(): ClipMask = copy(
        type = if (type in TYPE_NONE..TYPE_MIRROR) type else TYPE_NONE,
        feather = if (feather.isFinite()) feather.coerceIn(0.0f, 1.0f) else DEFAULT_FEATHER,
        centerX = if (centerX.isFinite()) centerX.coerceIn(0.0f, 1.0f) else 0.5f,
        centerY = if (centerY.isFinite()) centerY.coerceIn(0.0f, 1.0f) else 0.5f,
        width = if (width.isFinite()) width.coerceIn(0.1f, 2.0f) else 1.0f,
        height = if (height.isFinite()) height.coerceIn(0.1f, 2.0f) else 1.0f,
        rotationDeg = if (rotationDeg.isFinite()) rotationDeg.coerceIn(-180.0f, 180.0f) else 0.0f,
        cornerRadius = if (cornerRadius.isFinite()) cornerRadius.coerceIn(0.0f, 0.5f) else 0.15f
    )

    companion object {
        const val TYPE_NONE: Int = 0
        const val TYPE_CIRCLE: Int = 1
        const val TYPE_RECT: Int = 2
        const val TYPE_HEART: Int = 3
        const val TYPE_STAR: Int = 4
        const val TYPE_LINEAR: Int = 5
        const val TYPE_MIRROR: Int = 6
        const val DEFAULT_FEATHER: Float = 0.05f

        val DEFAULT = ClipMask()
    }
}

/**
 * 5-band parametric EQ presets (60 Hz Low-Shelf, 230 / 910 / 3600 Hz Peak, 12 kHz High-Shelf).
 * Band gains are in dB within [-12.0f..+12.0f].
 */
enum class AudioEqPreset(val label: String, val bandsDb: List<Float>) {
    FLAT("Flat", listOf(0.0f, 0.0f, 0.0f, 0.0f, 0.0f)),
    BASS_BOOST("Bass Boost", listOf(6.0f, 3.0f, 0.0f, -1.0f, 1.0f)),
    VOCAL_CLARITY("Vocal Clarity", listOf(-3.0f, -1.0f, 3.5f, 4.5f, 2.0f)),
    TREBLE_BOOST("Treble Boost", listOf(0.0f, 0.0f, 1.0f, 4.0f, 6.0f)),
    PODCAST("Podcast", listOf(-4.0f, 1.0f, 3.0f, 4.0f, 1.5f)),
    WARM("Warm", listOf(3.5f, 2.5f, 0.0f, -1.5f, -2.5f)),
    CUSTOM("Custom", listOf(0.0f, 0.0f, 0.0f, 0.0f, 0.0f));

    companion object {
        fun fromNameOrFlat(name: String): AudioEqPreset =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: FLAT

        fun matchPresetOrCustom(bands: List<Float>): AudioEqPreset {
            if (bands.size != AudioDspConfig.BAND_COUNT) return CUSTOM
            for (preset in entries) {
                if (preset == CUSTOM) continue
                var matches = true
                for (i in 0 until AudioDspConfig.BAND_COUNT) {
                    if (abs(bands[i] - preset.bandsDb[i]) > 0.05f) {
                        matches = false
                        break
                    }
                }
                if (matches) return preset
            }
            return CUSTOM
        }
    }
}

/**
 * Deterministic duration-preserving Voice FX modes.
 * IDs match C++ `NativeVoiceEffect` (`NativeAudioDsp.h`) 1:1.
 */
enum class VoiceEffect(val id: Int, val label: String) {
    NONE(0, "None"),
    CHIPMUNK(1, "Chipmunk"),
    DEEP(2, "Deep"),
    ROBOT(3, "Robot"),
    ECHO(4, "Echo"),
    RADIO(5, "Radio"),
    HALL(6, "Hall");

    companion object {
        fun fromId(id: Int): VoiceEffect = entries.firstOrNull { it.id == id } ?: NONE
    }
}

/**
 * Per-track C++20 Audio DSP configuration (5-Band EQ, Voice FX, Non-AI Denoise, Sidechain Auto-Ducking).
 * Mirrors `NativeAudioDspConfig` in `NativeAudioDsp.h` for 1:1 live preview & offline export parity.
 */
data class AudioDspConfig(
    val eqPreset: AudioEqPreset = AudioEqPreset.FLAT,
    val eqBandsDb: List<Float> = AudioEqPreset.FLAT.bandsDb,
    val voiceEffect: VoiceEffect = VoiceEffect.NONE,
    val noiseReduction: Float = 0.0f,
    val autoDuck: Boolean = false,
    val duckAmount: Float = DEFAULT_DUCK_AMOUNT
) {
    val isEqFlat: Boolean
        get() {
            if (eqBandsDb.size != BAND_COUNT) return eqBandsDb.all { !it.isFinite() || abs(it) <= 0.05f }
            for (i in 0 until BAND_COUNT) {
                val v = eqBandsDb[i]
                if (v.isFinite() && abs(v) > 0.05f) return false
            }
            return true
        }

    /** True when per-track EQ, Voice FX, and Denoise are all disabled (zero-cost bypass). */
    val isTrackDspBypassed: Boolean
        get() = isEqFlat && voiceEffect == VoiceEffect.NONE && (!noiseReduction.isFinite() || noiseReduction <= 0.001f)

    /** True when all DSP features including auto-ducking are at their default off state. */
    val isDefault: Boolean
        get() = isTrackDspBypassed && !autoDuck

    fun sanitized(): AudioDspConfig {
        val cleanBands = List(BAND_COUNT) { idx ->
            val raw = eqBandsDb.getOrElse(idx) { 0.0f }
            if (raw.isFinite()) raw.coerceIn(MIN_EQ_DB, MAX_EQ_DB) else 0.0f
        }
        val cleanPreset = if (eqPreset == AudioEqPreset.CUSTOM) {
            AudioEqPreset.matchPresetOrCustom(cleanBands)
        } else {
            AudioEqPreset.matchPresetOrCustom(cleanBands).let { matched ->
                if (matched == eqPreset) eqPreset else AudioEqPreset.CUSTOM
            }
        }
        val cleanNr = if (noiseReduction.isFinite()) noiseReduction.coerceIn(0.0f, 1.0f) else 0.0f
        val cleanDuck = if (duckAmount.isFinite()) duckAmount.coerceIn(0.0f, MAX_DUCK_AMOUNT) else DEFAULT_DUCK_AMOUNT
        return AudioDspConfig(
            eqPreset = cleanPreset,
            eqBandsDb = cleanBands,
            voiceEffect = voiceEffect,
            noiseReduction = cleanNr,
            autoDuck = autoDuck,
            duckAmount = cleanDuck
        )
    }

    fun withEqPreset(preset: AudioEqPreset): AudioDspConfig {
        if (preset == AudioEqPreset.CUSTOM) return copy(eqPreset = AudioEqPreset.CUSTOM).sanitized()
        return copy(eqPreset = preset, eqBandsDb = preset.bandsDb).sanitized()
    }

    fun withBandDb(bandIndex: Int, db: Float): AudioDspConfig {
        if (bandIndex !in 0 until BAND_COUNT) return sanitized()
        val base = sanitized()
        val updated = base.eqBandsDb.toMutableList()
        val cleanDb = if (db.isFinite()) db.coerceIn(MIN_EQ_DB, MAX_EQ_DB) else 0.0f
        updated[bandIndex] = cleanDb
        return base.copy(
            eqPreset = AudioEqPreset.matchPresetOrCustom(updated),
            eqBandsDb = updated
        ).sanitized()
    }

    companion object {
        const val BAND_COUNT: Int = 5
        const val MIN_EQ_DB: Float = -12.0f
        const val MAX_EQ_DB: Float = 12.0f
        const val MAX_DUCK_AMOUNT: Float = 0.90f
        const val DEFAULT_DUCK_AMOUNT: Float = 0.72f
        val BAND_LABELS: List<String> = listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "12kHz")
        val DEFAULT: AudioDspConfig = AudioDspConfig()
    }
}

/**
 * Per-track volume automation keyframe anchored to clip-local / overlay-local time in milliseconds.
 */
data class AudioVolumeKeyframe(
    val localTimeMs: Long,
    val volume: Float
) {
    fun sanitized(): AudioVolumeKeyframe = AudioVolumeKeyframe(
        localTimeMs = localTimeMs.coerceAtLeast(0L),
        volume = if (volume.isFinite()) volume.coerceIn(AudioVolumeKeyframeMath.MIN_VOLUME, AudioVolumeKeyframeMath.MAX_VOLUME) else 1.0f
    )
}

/**
 * Pure deterministic volume-keyframe evaluator & timeline edit math.
 * Matches C++ `evaluateAudioVolumeKeyframes()` in `NativeAudioDsp.cpp` 1:1.
 */
object AudioVolumeKeyframeMath {
    const val MIN_VOLUME: Float = 0.0f
    const val MAX_VOLUME: Float = 2.0f
    const val MATCH_TOLERANCE_MS: Long = 50L

    fun sanitizeList(
        keyframes: List<AudioVolumeKeyframe>,
        maxDurationMs: Long = Long.MAX_VALUE
    ): List<AudioVolumeKeyframe> {
        if (keyframes.isEmpty()) return emptyList()
        val upper = maxDurationMs.coerceAtLeast(0L)
        val sorted = keyframes
            .map {
                val clean = it.sanitized()
                clean.copy(localTimeMs = clean.localTimeMs.coerceIn(0L, upper))
            }
            .sortedBy { it.localTimeMs }
        val deduped = ArrayList<AudioVolumeKeyframe>(sorted.size)
        for (kf in sorted) {
            if (deduped.isNotEmpty() && deduped.last().localTimeMs == kf.localTimeMs) {
                deduped[deduped.lastIndex] = kf
            } else {
                deduped.add(kf)
            }
        }
        return deduped
    }

    fun evaluateVolume(
        keyframes: List<AudioVolumeKeyframe>,
        localTimeUs: Long,
        fallbackVolume: Float
    ): Float {
        val safeFallback = if (fallbackVolume.isFinite()) fallbackVolume.coerceIn(MIN_VOLUME, MAX_VOLUME) else 1.0f
        if (keyframes.isEmpty()) return safeFallback
        val tMs = localTimeUs.coerceAtLeast(0L).toDouble() / 1000.0
        val first = keyframes.first()
        if (keyframes.size == 1 || tMs <= first.localTimeMs.toDouble()) {
            return first.volume.coerceIn(MIN_VOLUME, MAX_VOLUME)
        }
        val last = keyframes.last()
        if (tMs >= last.localTimeMs.toDouble()) {
            return last.volume.coerceIn(MIN_VOLUME, MAX_VOLUME)
        }
        for (i in 0 until keyframes.size - 1) {
            val a = keyframes[i]
            val b = keyframes[i + 1]
            if (tMs >= a.localTimeMs.toDouble() && tMs <= b.localTimeMs.toDouble()) {
                val span = (b.localTimeMs - a.localTimeMs).toDouble()
                if (span <= 0.0001) return b.volume.coerceIn(MIN_VOLUME, MAX_VOLUME)
                val frac = ((tMs - a.localTimeMs.toDouble()) / span).coerceIn(0.0, 1.0)
                val v = a.volume.toDouble() + (b.volume.toDouble() - a.volume.toDouble()) * frac
                return v.toFloat().coerceIn(MIN_VOLUME, MAX_VOLUME)
            }
        }
        return last.volume.coerceIn(MIN_VOLUME, MAX_VOLUME)
    }

    fun findKeyframeIndexNear(
        keyframes: List<AudioVolumeKeyframe>,
        localTimeMs: Long,
        toleranceMs: Long = MATCH_TOLERANCE_MS
    ): Int {
        var bestIdx = -1
        var bestDist = Long.MAX_VALUE
        for (i in keyframes.indices) {
            val dist = abs(keyframes[i].localTimeMs - localTimeMs)
            if (dist <= toleranceMs && dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    fun upsertKeyframe(
        keyframes: List<AudioVolumeKeyframe>,
        localTimeMs: Long,
        volume: Float,
        toleranceMs: Long = MATCH_TOLERANCE_MS,
        maxDurationMs: Long = Long.MAX_VALUE
    ): List<AudioVolumeKeyframe> {
        val clampedTime = localTimeMs.coerceIn(0L, maxDurationMs.coerceAtLeast(0L))
        val clampedVol = if (volume.isFinite()) volume.coerceIn(MIN_VOLUME, MAX_VOLUME) else 1.0f
        val list = sanitizeList(keyframes, maxDurationMs).toMutableList()
        val nearIdx = findKeyframeIndexNear(list, clampedTime, toleranceMs)
        if (nearIdx >= 0) {
            list[nearIdx] = AudioVolumeKeyframe(list[nearIdx].localTimeMs, clampedVol)
        } else {
            list.add(AudioVolumeKeyframe(clampedTime, clampedVol))
        }
        return sanitizeList(list, maxDurationMs)
    }

    fun removeKeyframeNear(
        keyframes: List<AudioVolumeKeyframe>,
        localTimeMs: Long,
        toleranceMs: Long = MATCH_TOLERANCE_MS
    ): List<AudioVolumeKeyframe> {
        val idx = findKeyframeIndexNear(keyframes, localTimeMs, toleranceMs)
        if (idx < 0) return keyframes
        val list = keyframes.toMutableList()
        list.removeAt(idx)
        return list
    }

    fun splitKeyframes(
        keyframes: List<AudioVolumeKeyframe>,
        splitLocalMs: Long,
        totalDurationMs: Long,
        fallbackVolume: Float = 1.0f
    ): Pair<List<AudioVolumeKeyframe>, List<AudioVolumeKeyframe>> {
        if (keyframes.isEmpty()) return emptyList<AudioVolumeKeyframe>() to emptyList()
        val clean = sanitizeList(keyframes, totalDurationMs.coerceAtLeast(splitLocalMs))
        val clampedSplit = splitLocalMs.coerceAtLeast(0L)
        val rightDuration = (totalDurationMs - clampedSplit).coerceAtLeast(0L)
        val volAtSplit = evaluateVolume(clean, clampedSplit * 1000L, fallbackVolume)

        val left = clean.filter { it.localTimeMs <= clampedSplit }.toMutableList()
        val hasRightPoints = clean.any { it.localTimeMs > clampedSplit }
        if (hasRightPoints && left.none { it.localTimeMs == clampedSplit }) {
            left.add(AudioVolumeKeyframe(clampedSplit, volAtSplit))
        } else if (left.isEmpty()) {
            left.add(AudioVolumeKeyframe(0L, volAtSplit))
        }

        val right = clean
            .filter { it.localTimeMs >= clampedSplit }
            .map { AudioVolumeKeyframe((it.localTimeMs - clampedSplit).coerceIn(0L, rightDuration), it.volume) }
            .toMutableList()
        val hasLeftPoints = clean.any { it.localTimeMs < clampedSplit }
        if (hasLeftPoints && right.none { it.localTimeMs == 0L }) {
            right.add(0, AudioVolumeKeyframe(0L, volAtSplit))
        } else if (right.isEmpty()) {
            right.add(AudioVolumeKeyframe(0L, volAtSplit))
        }

        return sanitizeList(left, clampedSplit) to sanitizeList(right, rightDuration)
    }

    fun remapOnTrim(
        keyframes: List<AudioVolumeKeyframe>,
        deltaStartMs: Long,
        newDurationMs: Long,
        fallbackVolume: Float = 1.0f
    ): List<AudioVolumeKeyframe> {
        if (keyframes.isEmpty()) return emptyList()
        val safeDur = newDurationMs.coerceAtLeast(0L)
        val clean = sanitizeList(keyframes)
        val oldEndMs = deltaStartMs + safeDur
        val kept = ArrayList<AudioVolumeKeyframe>(clean.size + 2)

        val trimmedLeft = clean.any { it.localTimeMs < deltaStartMs }
        val trimmedRight = clean.any { it.localTimeMs > oldEndMs }

        for (kf in clean) {
            val shifted = kf.localTimeMs - deltaStartMs
            if (shifted in 0L..safeDur) {
                kept.add(AudioVolumeKeyframe(shifted, kf.volume))
            }
        }

        if (trimmedLeft && kept.none { it.localTimeMs == 0L }) {
            val startVol = evaluateVolume(clean, deltaStartMs.coerceAtLeast(0L) * 1000L, fallbackVolume)
            kept.add(AudioVolumeKeyframe(0L, startVol))
        }
        if (trimmedRight && kept.none { it.localTimeMs == safeDur }) {
            val endVol = evaluateVolume(clean, oldEndMs.coerceAtLeast(0L) * 1000L, fallbackVolume)
            kept.add(AudioVolumeKeyframe(safeDur, endVol))
        }
        if (kept.isEmpty()) {
            val midVol = evaluateVolume(clean, deltaStartMs.coerceAtLeast(0L) * 1000L, fallbackVolume)
            kept.add(AudioVolumeKeyframe(0L, midVol))
        }
        return sanitizeList(kept, safeDur)
    }
}

/**
 * 12 Pro aspect ratios supported across Preview and Export.
 * All export dimensions are even integers divisible by 2 for MediaCodec H.264/HEVC compatibility.
 */
enum class AspectRatioMode(
    val id: Int,
    val label: String,
    val aspect: Float,
    val exportWidth: Int,
    val exportHeight: Int,
    val ratioWidth: Int = 9,
    val ratioHeight: Int = 16
) {
    ORIGINAL(-1, "Original", 0f, 0, 0, 0, 0),
    RATIO_9_16(0, "9:16", 9f / 16f, 1080, 1920, 9, 16),
    RATIO_16_9(1, "16:9", 16f / 9f, 1920, 1080, 16, 9),
    RATIO_1_1(2, "1:1", 1f / 1f, 1080, 1080, 1, 1),
    RATIO_4_5(3, "4:5", 4f / 5f, 1080, 1350, 4, 5),
    RATIO_4_3(4, "4:3", 4f / 3f, 1440, 1080, 4, 3),
    RATIO_3_4(5, "3:4", 3f / 4f, 1080, 1440, 3, 4),
    RATIO_5_4(6, "5:4", 5f / 4f, 1350, 1080, 5, 4),
    RATIO_3_2(7, "3:2", 3f / 2f, 1620, 1080, 3, 2),
    RATIO_2_3(8, "2:3", 2f / 3f, 1080, 1620, 2, 3),
    RATIO_2_1(9, "2:1", 2f / 1f, 1920, 960, 2, 1),
    RATIO_1_2(10, "1:2", 1f / 2f, 960, 1920, 1, 2),
    RATIO_21_9(11, "21:9", 21f / 9f, 1920, 822, 21, 9);

    val width: Int get() = exportWidth
    val height: Int get() = exportHeight

    companion object {
        fun fromIndex(index: Int): AspectRatioMode =
            entries.firstOrNull { it.id == index } ?: entries.getOrNull(index) ?: RATIO_9_16

        fun fromLabel(label: String): AspectRatioMode =
            entries.firstOrNull { it.label.equals(label, ignoreCase = true) } ?: RATIO_9_16
    }
}

/**
 * Pure geometry, crop, background-packing, color-packing, and overlay projection math
 * shared across UI sheets, [NativeTimelineSnapshotMapper], and unit tests.
 */
object ClipRenderMath {

    fun packBackground(bg: ClipBackground, outParams: FloatArray): Int {
        if (bg.gradientIndex in 0..5) {
            outParams[0] = bg.gradientIndex.toFloat()
            outParams[1] = 0f
            outParams[2] = 0f
            outParams[3] = 0f
            return 3
        }
        return when (bg.type) {
            BackgroundType.NONE -> {
                outParams[0] = 0f
                outParams[1] = 0f
                outParams[2] = 0f
                outParams[3] = 0f
                0
            }
            BackgroundType.COLOR -> {
                val r = ((bg.colorArgb ushr 16) and 0xFF) / 255f
                val g = ((bg.colorArgb ushr 8) and 0xFF) / 255f
                val b = (bg.colorArgb and 0xFF) / 255f
                val a = ((bg.colorArgb ushr 24) and 0xFF) / 255f
                outParams[0] = r
                outParams[1] = g
                outParams[2] = b
                outParams[3] = a
                1
            }
            BackgroundType.BLUR -> {
                outParams[0] = 0f
                outParams[1] = 0f
                outParams[2] = 0f
                outParams[3] = bg.blurLevel.coerceIn(0.01f, 1.0f)
                2
            }
        }
    }

    fun resolveTargetCropAspect(mode: AspectRatioMode): Float = when {
        mode == AspectRatioMode.ORIGINAL -> 0f
        mode.aspect > 0f -> mode.aspect
        mode.ratioWidth > 0 && mode.ratioHeight > 0 -> mode.ratioWidth.toFloat() / mode.ratioHeight.toFloat()
        else -> 0f
    }

    fun computeCenteredCropUvFraction(
        displayWidth: Int,
        displayHeight: Int,
        mode: AspectRatioMode,
        outWh: FloatArray
    ) {
        if (mode == AspectRatioMode.ORIGINAL) {
            outWh[0] = 1.0f
            outWh[1] = 1.0f
            return
        }
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
        val targetAspect = resolveTargetCropAspect(mode)
        if (targetAspect <= 0f) {
            outWh[0] = 1.0f
            outWh[1] = 1.0f
            return
        }
        if (srcAspect > targetAspect) {
            outWh[0] = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
            outWh[1] = 1.0f
        } else {
            outWh[0] = 1.0f
            outWh[1] = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
        }
    }

    fun applyClipCropToTexMatrix(
        rawMat: FloatArray,
        outMat: FloatArray,
        displayWidth: Int,
        displayHeight: Int,
        transform: ClipTransform,
        scratchCropMat: FloatArray
    ) {
        if (transform.customCropEnabled) {
            val left = transform.cropLeft.coerceIn(0f, 0.9f)
            val top = transform.cropTop.coerceIn(0f, 0.9f)
            val right = transform.cropRight.coerceIn(left + 0.1f, 1f)
            val bottom = transform.cropBottom.coerceIn(top + 0.1f, 1f)
            val cw = (right - left).coerceIn(0.05f, 1.0f)
            val ch = (bottom - top).coerceIn(0.05f, 1.0f)
            if (abs(cw - 1.0f) < 0.0001f && abs(ch - 1.0f) < 0.0001f) {
                System.arraycopy(rawMat, 0, outMat, 0, 16)
                return
            }
            for (i in 0 until 16) scratchCropMat[i] = 0f
            scratchCropMat[0] = cw
            scratchCropMat[5] = ch
            scratchCropMat[10] = 1.0f
            scratchCropMat[12] = left
            scratchCropMat[13] = 1.0f - bottom
            scratchCropMat[15] = 1.0f
            Matrix.multiplyMM(outMat, 0, rawMat, 0, scratchCropMat, 0)
            return
        }
        val mode = transform.cropAspectMode
        if (mode == AspectRatioMode.ORIGINAL) {
            System.arraycopy(rawMat, 0, outMat, 0, 16)
            return
        }
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
        val targetAspect = resolveTargetCropAspect(mode)
        if (targetAspect <= 0f) {
            System.arraycopy(rawMat, 0, outMat, 0, 16)
            return
        }
        val cw: Float
        val ch: Float
        if (srcAspect > targetAspect) {
            cw = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
            ch = 1.0f
        } else {
            cw = 1.0f
            ch = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
        }
        if (abs(cw - 1.0f) < 0.0001f && abs(ch - 1.0f) < 0.0001f) {
            System.arraycopy(rawMat, 0, outMat, 0, 16)
            return
        }
        for (i in 0 until 16) scratchCropMat[i] = 0f
        scratchCropMat[0] = cw
        scratchCropMat[5] = ch
        scratchCropMat[10] = 1.0f
        scratchCropMat[12] = 0.5f * (1.0f - cw)
        scratchCropMat[13] = 0.5f * (1.0f - ch)
        scratchCropMat[15] = 1.0f
        Matrix.multiplyMM(outMat, 0, rawMat, 0, scratchCropMat, 0)
    }

    fun computeVideoAspect(
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        transform: ClipTransform = ClipTransform.DEFAULT,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ): Float {
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        var cropW = (cropRight - cropLeft).coerceIn(0.05f, 1.0f)
        var cropH = (cropBottom - cropTop).coerceIn(0.05f, 1.0f)
        if (transform.customCropEnabled &&
            cropLeft == 0.0f && cropTop == 0.0f && cropRight == 1.0f && cropBottom == 1.0f
        ) {
            val left = transform.cropLeft.coerceIn(0f, 0.9f)
            val top = transform.cropTop.coerceIn(0f, 0.9f)
            val right = transform.cropRight.coerceIn(left + 0.1f, 1f)
            val bottom = transform.cropBottom.coerceIn(top + 0.1f, 1f)
            cropW = (right - left).coerceIn(0.05f, 1.0f)
            cropH = (bottom - top).coerceIn(0.05f, 1.0f)
        } else if (transform.cropAspectMode != AspectRatioMode.ORIGINAL &&
            cropLeft == 0.0f && cropTop == 0.0f && cropRight == 1.0f && cropBottom == 1.0f
        ) {
            val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
            val targetAspect = resolveTargetCropAspect(transform.cropAspectMode)
            if (targetAspect > 0f) {
                if (srcAspect > targetAspect) {
                    cropW = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
                    cropH = 1.0f
                } else {
                    cropW = 1.0f
                    cropH = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
                }
            }
        }
        return ((rawW * cropW) / (rawH * cropH)).coerceIn(0.01f, 100f)
    }

    fun shouldUseAutoBlurBackground(
        bgMode: Int,
        transform: ClipTransform,
        videoAspect: Float,
        canvasAspect: Float
    ): Boolean {
        if (bgMode != 0) return false
        if (transform.hasActiveCustomCrop || transform.cropAspectMode != AspectRatioMode.ORIGINAL) return false
        if (transform.scale < 0.999f) return true
        if (PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, canvasAspect, transform.rotationDeg)) {
            return false
        }
        return abs(videoAspect - canvasAspect) > 0.01f
    }

    fun isForegroundCoveringCanvas(
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ): Boolean {
        val normRot = ((transform.rotationDeg % 360f) + 360f) % 360f
        val nearestCardinal = ((normRot / 90.0).roundToInt() * 90) % 360
        if (abs(normRot - nearestCardinal) > 0.05f) {
            return false
        }
        val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform)

        val rad = Math.toRadians(normRot.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val maxBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val maxBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
        val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

        val wV = baseSize * videoAspect
        val hV = baseSize

        val scale = transform.scale.coerceIn(0.1f, 10.0f)
        val hw = ((wV * cosA + hV * sinA) / aScreen) * scale
        val hh = (wV * sinA + hV * cosA) * scale
        val eps = 1e-4f

        return (transform.panX - hw <= -0.5f + eps) &&
            (transform.panX + hw >= 0.5f - eps) &&
            (transform.panY - hh <= -0.5f + eps) &&
            (transform.panY + hh >= 0.5f - eps)
    }

    fun computeFgNormMatrix(
        outMat: FloatArray,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ) {
        Matrix.setIdentityM(outMat, 0)
        val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform, cropLeft, cropTop, cropRight, cropBottom)

        val rad = Math.toRadians(transform.rotationDeg.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val maxBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val maxBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
        val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

        val wV = baseSize * videoAspect
        val hV = baseSize

        val scaleVidX = 0.5f / wV
        val scaleVidY = 0.5f / hV

        Matrix.translateM(outMat, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(outMat, 0, scaleVidX, scaleVidY, 1f)
        val sInv = 1.0f / transform.scale.coerceIn(0.1f, 10.0f)
        Matrix.scaleM(outMat, 0, sInv, sInv, 1f)
        if (transform.rotationDeg != 0f) {
            Matrix.rotateM(outMat, 0, transform.rotationDeg, 0f, 0f, 1f)
        }
        if (transform.isFlippedH) {
            Matrix.scaleM(outMat, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(outMat, 0, aScreen, 1.0f, 1f)
        Matrix.translateM(outMat, 0, -0.5f - transform.panX, -0.5f - transform.panY, 0f)
    }

    fun computeBgNormMatrix(
        outMat: FloatArray,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ) {
        Matrix.setIdentityM(outMat, 0)
        val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val rot = (((Math.round(transform.rotationDeg / 90.0).toInt() * 90) % 360 + 360) % 360)
        val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
        val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
        val videoAspect = (rawW / rawH).coerceIn(0.01f, 100f)

        val rad = Math.toRadians(rot.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val minBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val minBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val bgBaseSize = maxOf(minBaseW, minBaseH)

        val bgWV = bgBaseSize * videoAspect
        val bgHV = bgBaseSize

        val scaleBgX = 0.5f / bgWV
        val scaleBgY = 0.5f / bgHV

        Matrix.translateM(outMat, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(outMat, 0, scaleBgX, scaleBgY, 1f)
        if (rot != 0) {
            Matrix.rotateM(outMat, 0, rot.toFloat(), 0f, 0f, 1f)
        }
        if (transform.isFlippedH) {
            Matrix.scaleM(outMat, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(outMat, 0, aScreen, 1.0f, 1f)
        Matrix.translateM(outMat, 0, -0.5f, -0.5f, 0f)
    }

    fun packAdjust(adjust: ClipColorAdjust, out0: FloatArray, out1: FloatArray, out2: FloatArray) {
        out0[0] = adjust.brightness
        out0[1] = adjust.contrast
        out0[2] = adjust.saturation
        out0[3] = adjust.exposure
        out1[0] = adjust.warmth
        out1[1] = adjust.tint
        out1[2] = adjust.highlights
        out1[3] = adjust.shadows
        out2[0] = adjust.sharpness
        out2[1] = adjust.vignette
        out2[2] = adjust.clarity
        out2[3] = adjust.sharpPlus
    }

    fun calculateClipCrop(
        displayWidth: Int,
        displayHeight: Int,
        transform: ClipTransform,
        out: FloatArray,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ) {
        val cropW = (cropRight - cropLeft).coerceIn(0.01f, 1.0f)
        val cropH = (cropBottom - cropTop).coerceIn(0.01f, 1.0f)
        out[0] = cropW
        out[1] = cropH
    }

    fun calculateCropInto(displayWidth: Int, displayHeight: Int, out: FloatArray) {
        val aspect = displayWidth.toFloat() / displayHeight.toFloat()
        val target = if (RenderStateStore.canvasAspectRatio > 0f) RenderStateStore.canvasAspectRatio else (9f / 16f)
        if (aspect > target) {
            out[0] = target / aspect
            out[1] = 1.0f
        } else {
            out[0] = 1.0f
            out[1] = aspect / target
        }
    }

    fun calculateCrop(clip: com.flowcut.app.model.Clip, canvasAspectRatio: Float = RenderStateStore.canvasAspectRatio): FloatArray {
        if (clip.displayWidth <= 0 || clip.displayHeight <= 0) {
            return floatArrayOf(1.0f, 1.0f)
        }
        val aspect = clip.displayWidth.toFloat() / clip.displayHeight.toFloat()
        val target = if (canvasAspectRatio > 0f) canvasAspectRatio else (9f / 16f)
        return if (aspect > target) {
            floatArrayOf(target / aspect, 1.0f)
        } else {
            floatArrayOf(1.0f, aspect / target)
        }
    }

    fun applyTransformMatrix(
        mat: FloatArray,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ) {
        computeFgNormMatrix(mat, transform, displayWidth, displayHeight, canvasAspect, cropLeft, cropTop, cropRight, cropBottom)
    }

    fun computeScissorRect(
        width: Int,
        height: Int,
        transform: ClipTransform,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        out: IntArray,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ): Boolean {
        val aScreen = if (canvasAspect > 0f) canvasAspect else if (height > 0) width.toFloat() / height.toFloat() else (9.0f / 16.0f)
        val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform)

        val rad = Math.toRadians(transform.rotationDeg.toDouble())
        val cosA = abs(cos(rad)).toFloat()
        val sinA = abs(sin(rad)).toFloat()

        val maxBaseW = (0.5f * aScreen) / (videoAspect * cosA + sinA).coerceAtLeast(0.0001f)
        val maxBaseH = 0.5f / (videoAspect * sinA + cosA).coerceAtLeast(0.0001f)
        val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
        val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

        val wV = baseSize * videoAspect
        val hV = baseSize

        val scale = transform.scale.coerceIn(0.1f, 10.0f)
        val rx = ((wV * cosA + hV * sinA) / aScreen) * scale
        val ry = (wV * sinA + hV * cosA) * scale

        val leftNorm = 0.5f + transform.panX - rx
        val rightNorm = 0.5f + transform.panX + rx
        val bottomNorm = 0.5f + transform.panY - ry
        val topNorm = 0.5f + transform.panY + ry
        val eps = 1e-4f

        if (leftNorm <= eps && rightNorm >= 1f - eps && bottomNorm <= eps && topNorm >= 1f - eps) {
            out[0] = 0
            out[1] = 0
            out[2] = width
            out[3] = height
            return false
        }

        val xMin = floor((leftNorm * width).toDouble()).toInt().coerceIn(0, width)
        val xMax = ceil((rightNorm * width).toDouble()).toInt().coerceIn(0, width)
        val yMin = floor((bottomNorm * height).toDouble()).toInt().coerceIn(0, height)
        val yMax = ceil((topNorm * height).toDouble()).toInt().coerceIn(0, height)

        out[0] = xMin
        out[1] = yMin
        out[2] = (xMax - xMin).coerceAtLeast(0)
        out[3] = (yMax - yMin).coerceAtLeast(0)
        return true
    }

    fun isOverlayOffScreen(
        transform: ClipTransform,
        texWidth: Int = 1,
        texHeight: Int = 1,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ): Boolean {
        val aScreen = if (displayHeight > 0) displayWidth.toFloat() / displayHeight.toFloat()
        else if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val tw = if (texWidth > 0) texWidth.toFloat() else 1f
        val th = if (texHeight > 0) texHeight.toFloat() else 1f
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

        val scale = transform.scale.coerceIn(0.01f, 10.0f)
        val diag = sqrt(hw * hw + hh * hh) * scale
        val rx = diag
        val ry = diag * aScreen

        val cx = transform.panX * 2.0f
        val cy = transform.panY * 2.0f

        val left = cx - rx
        val right = cx + rx
        val bottom = cy - ry
        val top = cy + ry

        return right < -1.0f || left > 1.0f || top < -1.0f || bottom > 1.0f
    }

    fun computeOverlayMvp(
        outMvp: FloatArray,
        transform: ClipTransform,
        texWidth: Int = 1,
        texHeight: Int = 1,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f,
        canvasAspect: Float = RenderStateStore.canvasAspectRatio
    ) {
        val aScreen = if (displayHeight > 0) displayWidth.toFloat() / displayHeight.toFloat()
        else if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
        val tw = if (texWidth > 0) texWidth.toFloat() else 1f
        val th = if (texHeight > 0) texHeight.toFloat() else 1f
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

        val scale = transform.scale.coerceIn(0.01f, 10.0f)

        Matrix.setIdentityM(outMvp, 0)
        Matrix.translateM(outMvp, 0, transform.panX * 2.0f, transform.panY * 2.0f, 0f)
        Matrix.scaleM(outMvp, 0, 1.0f, aScreen, 1.0f)
        if (transform.rotationDeg != 0f) {
            Matrix.rotateM(outMvp, 0, -transform.rotationDeg, 0f, 0f, 1f)
        }
        if (transform.isFlippedH) {
            Matrix.scaleM(outMvp, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(outMvp, 0, hw * scale, hh * scale, 1f)
    }

    fun toLegacyClip(clip: Clip): com.flowcut.app.model.Clip {
        val tm = clip.timeMap
        val effDurMs = if (tm != null && tm.speedNum > 0 && tm.outUs > 0L) {
            usToMs(tm.outUs)
        } else {
            maxOf(clip.durationMs, usToMs(tm?.outUs ?: 0L))
        }
        return com.flowcut.app.model.Clip(
            id = clip.id,
            path = clip.path,
            durationMs = effDurMs,
            width = clip.width,
            height = clip.height,
            rotation = clip.rotation,
            frameRate = clip.frameRate,
            renderParams = clip.renderParams,
            isStill = clip.isStill,
            isReversed = clip.isReversed,
            originalUri = clip.originalUri,
            reversedUri = clip.reversedUri
        )
    }
}
