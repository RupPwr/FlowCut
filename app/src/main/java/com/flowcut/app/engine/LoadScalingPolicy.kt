package com.flowcut.app.engine

import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import kotlin.math.abs

/**
 * Adaptive preview resource profile computed from device hardware tier, runtime [QualityGovernor]
 * thermal/frame-drop pressure, and the current frame's simultaneous multi-layer density
 * (up to Main Clip + 4 PIP Videos + 40 Text/Sticker Layers + 4 Audio Tracks + Effect + Filter).
 *
 * Strictly governs LIVE PREVIEW allocation and texture bandwidth — NEVER hides layers,
 * NEVER mutes audio, and NEVER affects offline Final Export quality.
 */
data class HeavyLoadProfile(
    val maxTextTexPixels: Long,
    val previewStickerMaxDim: Int,
    val previewImageMaxDim: Int,
    val pipDimScaleFactor: Float,
    val audioDecodeThreads: Int,
    val audioPrewarmThreads: Int
)

/**
 * Pure-Kotlin, zero-Android-dependency policy governing adaptive multi-layer preview performance
 * across Android 11+ Low-End to High-End devices.
 */
object LoadScalingPolicy {
    const val MODERATE_VISUAL_LOAD_THRESHOLD = 16
    const val HEAVY_VISUAL_LOAD_THRESHOLD = 28
    const val MAX_EXPECTED_VISUAL_LAYERS = 44 // 40 Text/Stickers + 4 PIPs

    const val DEFAULT_PREVIEW_TEXT_TEX_PIXELS = 4_194_304L // 2048x2048
    const val MODERATE_LOAD_TEXT_TEX_PIXELS = 1_048_576L   // 1024x1024
    const val HEAVY_LOAD_TEXT_TEX_PIXELS = 524_288L        // ~724x724
    const val LOW_TIER_HEAVY_TEXT_TEX_PIXELS = 262_144L    // 512x512

    const val DEFAULT_PREVIEW_STICKER_DIM = 256
    const val MODERATE_LOAD_STICKER_DIM = 192
    const val HEAVY_LOAD_STICKER_DIM = 160
    const val LOW_TIER_HEAVY_STICKER_DIM = 128

    const val DEFAULT_PREVIEW_IMAGE_DIM = 1024
    const val MODERATE_LOAD_IMAGE_DIM = 768
    const val HEAVY_LOAD_IMAGE_DIM = 512

    private const val EPSILON = 0.001f

    /**
     * Resolves an adaptive preview [HeavyLoadProfile] directly from the unified [DeviceCapabilityMatrix].
     */
    fun resolve(
        matrix: DeviceCapabilityMatrix,
        governorLevel: Level,
        activeVisualCount: Int,
        activePipCount: Int
    ): HeavyLoadProfile = resolve(
        tier = matrix.tier,
        governorLevel = governorLevel,
        activeVisualCount = activeVisualCount,
        activePipCount = activePipCount,
        cpuCores = matrix.profile.cpuCores
    )

    /**
     * Resolves an adaptive preview [HeavyLoadProfile] from hardware tier, runtime governor state,
     * and simultaneous active layer density.
     */
    fun resolve(
        tier: Tier,
        governorLevel: Level,
        activeVisualCount: Int,
        activePipCount: Int,
        cpuCores: Int
    ): HeavyLoadProfile {
        val visuals = activeVisualCount.coerceAtLeast(0)
        val pips = activePipCount.coerceAtLeast(0)
        val isHeavyVisual = visuals >= HEAVY_VISUAL_LOAD_THRESHOLD
        val isModerateVisual = visuals >= MODERATE_VISUAL_LOAD_THRESHOLD

        val textTexPixels = when {
            isHeavyVisual && (tier == Tier.LOW || governorLevel == Level.MINIMAL) ->
                LOW_TIER_HEAVY_TEXT_TEX_PIXELS
            isHeavyVisual ->
                HEAVY_LOAD_TEXT_TEX_PIXELS
            isModerateVisual && (tier == Tier.LOW || governorLevel != Level.FULL) ->
                HEAVY_LOAD_TEXT_TEX_PIXELS
            isModerateVisual ->
                MODERATE_LOAD_TEXT_TEX_PIXELS
            tier == Tier.LOW && governorLevel == Level.MINIMAL ->
                MODERATE_LOAD_TEXT_TEX_PIXELS
            else ->
                DEFAULT_PREVIEW_TEXT_TEX_PIXELS
        }

        val stickerDim = when {
            isHeavyVisual && (tier == Tier.LOW || governorLevel == Level.MINIMAL) ->
                LOW_TIER_HEAVY_STICKER_DIM
            isHeavyVisual && (tier == Tier.MID || governorLevel == Level.REDUCED) ->
                HEAVY_LOAD_STICKER_DIM
            isHeavyVisual ->
                MODERATE_LOAD_STICKER_DIM
            isModerateVisual && (tier == Tier.LOW || governorLevel != Level.FULL) ->
                HEAVY_LOAD_STICKER_DIM
            isModerateVisual ->
                MODERATE_LOAD_STICKER_DIM
            else ->
                DEFAULT_PREVIEW_STICKER_DIM
        }

        val imageDim = when {
            isHeavyVisual && (tier == Tier.LOW || governorLevel == Level.MINIMAL) ->
                HEAVY_LOAD_IMAGE_DIM
            isHeavyVisual || (isModerateVisual && tier == Tier.LOW) ->
                MODERATE_LOAD_IMAGE_DIM
            else ->
                DEFAULT_PREVIEW_IMAGE_DIM
        }

        val pipScale = when {
            isHeavyVisual && pips >= 3 && (tier == Tier.LOW || governorLevel == Level.MINIMAL) -> 0.72f
            isHeavyVisual && pips >= 3 && (tier == Tier.MID || governorLevel == Level.REDUCED) -> 0.82f
            isHeavyVisual && pips >= 3 -> 0.90f
            isModerateVisual && pips >= 3 && (tier == Tier.LOW || governorLevel == Level.MINIMAL) -> 0.82f
            else -> 1.0f
        }

        val poolThreads = computeAudioPoolThreads(cpuCores)
        return HeavyLoadProfile(
            maxTextTexPixels = textTexPixels,
            previewStickerMaxDim = stickerDim,
            previewImageMaxDim = imageDim,
            pipDimScaleFactor = pipScale,
            audioDecodeThreads = poolThreads,
            audioPrewarmThreads = poolThreads
        )
    }

    /**
     * Thread pool sizing for parallel compressed audio decoding and prewarming across
     * Main Clip + 4 PIP Video Clips + 4 Audio Tracks (up to 9 concurrent audio streams).
     */
    fun computeAudioPoolThreads(cpuCores: Int): Int {
        return cpuCores.coerceIn(4, 6)
    }

    /**
     * Returns true when live preview should reuse an already-baked matching text texture rather
     * than running synchronous CPU StaticLayout + Bitmap + glGenerateMipmap re-rasterization
     * mid-playback or during fast scrubbing (e.g. during Zoom/Bounce/Keyframe scale animations).
     *
     * Never freezes during offline export ([isExport] = true), paused edits, or first-time bakes.
     */
    fun shouldFreezeDynamicTextRebake(
        isPlaying: Boolean,
        isScrubOrFling: Boolean,
        isExport: Boolean,
        hasExistingMatchingTex: Boolean
    ): Boolean {
        if (isExport || !hasExistingMatchingTex) return false
        return isPlaying || isScrubOrFling
    }

    /**
     * Returns true when an overlay quad uses standard alpha-blended compositing with no active
     * mask, chroma key, clip color grading, or legacy image adjustments — allowing GPU dispatch
     * through the ultra-lightweight 4-uniform `OverlayFast` shader instead of the full uber-shader.
     *
     * Covers >95% of Text, Sticker, and ungraded PIP quads on maximum-load timelines.
     */
    fun isFastOverlayQuadEligible(
        maskType: Int,
        chromaEnabled: Boolean,
        colorAdjustIsIdentity: Boolean,
        legacyBrightness: Float,
        legacyContrast: Float,
        legacySaturation: Float,
        legacyClarity: Float,
        legacyUhd: Float
    ): Boolean {
        if (maskType != 0) return false
        if (chromaEnabled) return false
        if (!colorAdjustIsIdentity) return false
        if (abs(legacyBrightness) > EPSILON) return false
        if (abs(legacyContrast - 1.0f) > EPSILON) return false
        if (abs(legacySaturation - 1.0f) > EPSILON) return false
        if (abs(legacyClarity) > EPSILON) return false
        if (legacyUhd > EPSILON) return false
        return true
    }

    /**
     * Applies [pipDimScaleFactor] to a baseline PIP preview max dimension while preserving
     * even alignment and a crisp minimum floor so all 4 PIP layers remain clearly visible.
     */
    fun scalePipPreviewDim(baseMaxDim: Int, pipDimScaleFactor: Float): Int {
        if (pipDimScaleFactor >= 0.999f) return baseMaxDim
        val scaled = (baseMaxDim * pipDimScaleFactor.coerceIn(0.6f, 1.0f)).toInt()
        val aligned = (scaled / 16) * 16
        return aligned.coerceIn(224, baseMaxDim)
    }
}
