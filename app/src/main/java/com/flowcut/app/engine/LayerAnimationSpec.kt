package com.flowcut.app.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Single source of truth for per-clip animation parameters on Main Video Clips.
 * Mirrors OverlayItem's (animInType, animInDurationUs, animOutType, animOutDurationUs, animLoopType, animLoopDurationUs)
 * so Main Video, Pin/Text, Sticker, PIP, Mosaic, Filter/Effect, and Music/Audio all share identical timing & semantics.
 */
data class ClipAnimation(
    val inType: Int = 0,
    val inDurationUs: Long = DEFAULT_IN_OUT_DURATION_US,
    val outType: Int = 0,
    val outDurationUs: Long = DEFAULT_IN_OUT_DURATION_US,
    val loopType: Int = 0,
    val loopDurationUs: Long = DEFAULT_LOOP_DURATION_US
) {
    val isActive: Boolean
        get() = inType > 0 || outType > 0 || loopType > 0

    companion object {
        const val MIN_IN_OUT_DURATION_US: Long = 100_000L
        const val MAX_IN_OUT_DURATION_US: Long = 5_000_000L
        const val DEFAULT_IN_OUT_DURATION_US: Long = 500_000L

        const val MIN_LOOP_DURATION_US: Long = 250_000L
        const val MAX_LOOP_DURATION_US: Long = 4_000_000L
        const val DEFAULT_LOOP_DURATION_US: Long = 1_500_000L

        val DEFAULT = ClipAnimation()
    }
}

/**
 * Preset definition shared across UI grids and engine evaluators so IDs can never drift out of sync.
 */
data class LayerAnimPreset(
    val id: Int,
    val name: String
)

/**
 * Canonical preset tables for Visual layers (Main Clip, Text, Sticker, PIP, Mosaic),
 * Filter/Effect intensity layers, and Audio/Music gain layers.
 */
object LayerAnimationPresets {
    val VISUAL_IN: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Fade In"),
        LayerAnimPreset(2, "Zoom In"),
        LayerAnimPreset(3, "Zoom Out"),
        LayerAnimPreset(4, "Slide Left"),
        LayerAnimPreset(5, "Slide Right"),
        LayerAnimPreset(6, "Slide Up"),
        LayerAnimPreset(7, "Slide Down"),
        LayerAnimPreset(8, "Spin In"),
        LayerAnimPreset(9, "Pop Bounce")
    )

    val VISUAL_OUT: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Fade Out"),
        LayerAnimPreset(2, "Zoom In"),
        LayerAnimPreset(3, "Zoom Out"),
        LayerAnimPreset(4, "Slide Left"),
        LayerAnimPreset(5, "Slide Right"),
        LayerAnimPreset(6, "Slide Up"),
        LayerAnimPreset(7, "Slide Down"),
        LayerAnimPreset(8, "Spin Out")
    )

    val VISUAL_LOOP: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Pulse"),
        LayerAnimPreset(2, "Float"),
        LayerAnimPreset(3, "Pendulum"),
        LayerAnimPreset(4, "Spin"),
        LayerAnimPreset(5, "Flash"),
        LayerAnimPreset(6, "Wiggle")
    )

    val FILTER_IN: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Fade In"),
        LayerAnimPreset(2, "Smooth Rise"),
        LayerAnimPreset(3, "Pop Flash"),
        LayerAnimPreset(4, "Pulse In")
    )

    val FILTER_OUT: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Fade Out"),
        LayerAnimPreset(2, "Smooth Tail"),
        LayerAnimPreset(3, "Quick Drop"),
        LayerAnimPreset(4, "Pulse Out")
    )

    val FILTER_LOOP: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Pulse"),
        LayerAnimPreset(2, "Breathe"),
        LayerAnimPreset(3, "Flash"),
        LayerAnimPreset(4, "Wave")
    )

    val AUDIO_IN: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Fade In"),
        LayerAnimPreset(2, "Smooth Swell"),
        LayerAnimPreset(3, "Fast Rise"),
        LayerAnimPreset(4, "Pulse Rise")
    )

    val AUDIO_OUT: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Fade Out"),
        LayerAnimPreset(2, "Smooth Tail"),
        LayerAnimPreset(3, "Quick Drop"),
        LayerAnimPreset(4, "Pulse Fade")
    )

    val AUDIO_LOOP: List<LayerAnimPreset> = listOf(
        LayerAnimPreset(0, "None"),
        LayerAnimPreset(1, "Pulse Beat"),
        LayerAnimPreset(2, "Breathe Wave"),
        LayerAnimPreset(3, "Tremolo"),
        LayerAnimPreset(4, "Heartbeat")
    )
}

/**
 * Pure-Kotlin, zero-allocation animation evaluators shared by PreviewRenderer, ExportEngine,
 * AnimatedTransformEvaluator, and ClipAudioContributor (Rule R10).
 */
object LayerAnimationEvaluator {

    private const val TWO_PI_F = (2.0 * PI).toFloat()

    /**
     * Resolves effective IN duration without allowing IN + OUT to overlap awkwardly on short clips.
     */
    fun resolveEffectiveInDurationUs(
        layerDurationUs: Long,
        inType: Int,
        inDurationUs: Long,
        outType: Int,
        outDurationUs: Long
    ): Long {
        if (inType <= 0 || layerDurationUs <= 0L) return 0L
        val clampedIn = inDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, layerDurationUs)
        if (outType <= 0) return clampedIn
        val clampedOut = outDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, layerDurationUs)
        val combined = clampedIn + clampedOut
        return if (combined <= layerDurationUs) {
            clampedIn
        } else {
            ((clampedIn.toDouble() / combined.toDouble()) * layerDurationUs.toDouble()).toLong().coerceAtLeast(1L)
        }
    }

    /**
     * Resolves effective OUT duration without allowing IN + OUT to overlap awkwardly on short clips.
     */
    fun resolveEffectiveOutDurationUs(
        layerDurationUs: Long,
        inType: Int,
        inDurationUs: Long,
        outType: Int,
        outDurationUs: Long
    ): Long {
        if (outType <= 0 || layerDurationUs <= 0L) return 0L
        val clampedOut = outDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, layerDurationUs)
        if (inType <= 0) return clampedOut
        val clampedIn = inDurationUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, layerDurationUs)
        val combined = clampedIn + clampedOut
        return if (combined <= layerDurationUs) {
            clampedOut
        } else {
            ((clampedOut.toDouble() / combined.toDouble()) * layerDurationUs.toDouble()).toLong().coerceAtLeast(1L)
        }
    }

    /**
     * Evaluates IN, OUT, and LOOP visual animations into [outTransform] with ZERO heap allocations.
     * Works identically for Main Video Clips and all visual OverlayItems (Text, Sticker, PIP, Mosaic).
     */
    fun applyVisualAnimationToTransform(
        baseScale: Float,
        basePanX: Float,
        basePanY: Float,
        baseRotationDeg: Float,
        baseIsFlippedH: Boolean,
        baseOpacity: Float,
        baseCropLeft: Float,
        baseCropTop: Float,
        baseCropRight: Float,
        baseCropBottom: Float,
        inType: Int,
        inDurationUs: Long,
        outType: Int,
        outDurationUs: Long,
        loopType: Int,
        loopDurationUs: Long,
        localUs: Long,
        layerDurationUs: Long,
        outTransform: ClipTransform
    ): ClipTransform {
        var scale = baseScale
        var panX = basePanX
        var panY = basePanY
        var rotationDeg = baseRotationDeg
        var opacity = baseOpacity

        val safeDurUs = layerDurationUs.coerceAtLeast(1L)
        val clampedLocalUs = localUs.coerceIn(0L, safeDurUs)
        val remainingUs = (safeDurUs - clampedLocalUs).coerceAtLeast(0L)

        val effInDurUs = resolveEffectiveInDurationUs(safeDurUs, inType, inDurationUs, outType, outDurationUs)
        val effOutDurUs = resolveEffectiveOutDurationUs(safeDurUs, inType, inDurationUs, outType, outDurationUs)

        // 1. IN Animation
        if (inType > 0 && effInDurUs > 0L && clampedLocalUs < effInDurUs) {
            val progress = (clampedLocalUs.toFloat() / effInDurUs.toFloat()).coerceIn(0f, 1f)
            val inv = 1.0f - progress
            val easeOutCubic = 1.0f - inv * inv * inv
            when (inType) {
                1 -> { // Fade In
                    opacity *= easeOutCubic
                }
                2 -> { // Zoom In (grow from small)
                    scale *= (0.08f + 0.92f * easeOutCubic)
                    opacity *= easeOutCubic
                }
                3 -> { // Zoom Out (settle from large)
                    scale *= (1.0f + 1.25f * (1.0f - easeOutCubic))
                    opacity *= easeOutCubic
                }
                4 -> { // Slide Left (enter from right)
                    panX += (1.0f - easeOutCubic) * 0.75f
                    opacity *= (0.2f + 0.8f * easeOutCubic)
                }
                5 -> { // Slide Right (enter from left)
                    panX -= (1.0f - easeOutCubic) * 0.75f
                    opacity *= (0.2f + 0.8f * easeOutCubic)
                }
                6 -> { // Slide Up (enter from bottom)
                    panY -= (1.0f - easeOutCubic) * 0.75f
                    opacity *= (0.2f + 0.8f * easeOutCubic)
                }
                7 -> { // Slide Down (enter from top)
                    panY += (1.0f - easeOutCubic) * 0.75f
                    opacity *= (0.2f + 0.8f * easeOutCubic)
                }
                8 -> { // Spin In
                    rotationDeg += (1.0f - easeOutCubic) * 360f
                    scale *= (0.12f + 0.88f * easeOutCubic)
                    opacity *= easeOutCubic
                }
                9 -> { // Pop Bounce
                    val overshoot = if (progress < 0.6f) {
                        (progress / 0.6f) * 1.35f
                    } else if (progress < 0.85f) {
                        1.35f - ((progress - 0.6f) / 0.25f) * 0.45f
                    } else {
                        0.90f + ((progress - 0.85f) / 0.15f) * 0.10f
                    }
                    scale *= overshoot.coerceAtLeast(0.05f)
                    opacity *= (progress * 1.5f).coerceIn(0f, 1f)
                }
            }
        }

        // 2. OUT Animation
        if (outType > 0 && effOutDurUs > 0L && remainingUs < effOutDurUs) {
            val progress = (remainingUs.toFloat() / effOutDurUs.toFloat()).coerceIn(0f, 1f)
            val inv = 1.0f - progress
            val easeInCubic = inv * inv * inv
            when (outType) {
                1 -> { // Fade Out
                    opacity *= progress
                }
                2 -> { // Zoom In (grow away)
                    scale *= (1.0f + 1.25f * easeInCubic)
                    opacity *= progress
                }
                3 -> { // Zoom Out (shrink away)
                    scale *= (progress * progress).coerceAtLeast(0.02f)
                    opacity *= progress
                }
                4 -> { // Slide Left (exit left)
                    panX -= easeInCubic * 0.75f
                    opacity *= progress
                }
                5 -> { // Slide Right (exit right)
                    panX += easeInCubic * 0.75f
                    opacity *= progress
                }
                6 -> { // Slide Up (exit top)
                    panY += easeInCubic * 0.75f
                    opacity *= progress
                }
                7 -> { // Slide Down (exit bottom)
                    panY -= easeInCubic * 0.75f
                    opacity *= progress
                }
                8 -> { // Spin Out
                    rotationDeg -= easeInCubic * 360f
                    scale *= (0.12f + 0.88f * progress)
                    opacity *= progress
                }
            }
        }

        // 3. LOOP Animation (repeats seamlessly across layer duration with configurable period)
        if (loopType > 0) {
            val periodUs = loopDurationUs.coerceIn(
                ClipAnimation.MIN_LOOP_DURATION_US,
                ClipAnimation.MAX_LOOP_DURATION_US
            )
            val cycleFrac = (clampedLocalUs % periodUs).toFloat() / periodUs.toFloat()
            val loopPhase = cycleFrac * TWO_PI_F
            val sinVal = sin(loopPhase)
            val cosVal = cos(loopPhase)

            when (loopType) {
                1 -> { // Pulse
                    scale *= (1.0f + 0.16f * sinVal)
                }
                2 -> { // Float
                    panY += 0.06f * sinVal
                }
                3 -> { // Pendulum
                    rotationDeg += 16f * sinVal
                }
                4 -> { // Spin
                    rotationDeg += cycleFrac * 360f
                }
                5 -> { // Flash
                    val flash = 0.25f + 0.75f * (0.5f + 0.5f * cosVal)
                    opacity *= flash
                }
                6 -> { // Wiggle
                    val quickSin = sin(loopPhase * 3f)
                    rotationDeg += 12f * quickSin
                    panX += 0.035f * cosVal
                }
            }
        }

        outTransform.scale = scale.coerceAtLeast(0.01f)
        outTransform.panX = panX
        outTransform.panY = panY
        outTransform.rotationDeg = rotationDeg
        outTransform.isFlippedH = baseIsFlippedH
        outTransform.opacity = opacity.coerceIn(0f, 1f)
        outTransform.cropLeft = baseCropLeft
        outTransform.cropTop = baseCropTop
        outTransform.cropRight = baseCropRight
        outTransform.cropBottom = baseCropBottom
        return outTransform
    }

    /**
     * Evaluates IN, OUT, and LOOP animation on a Main Video Clip into [outTransform] without allocation.
     */
    fun applyClipAnimation(
        base: ClipTransform,
        anim: ClipAnimation,
        localUs: Long,
        clipDurationUs: Long,
        outTransform: ClipTransform
    ): ClipTransform {
        if (!anim.isActive) return base
        return applyVisualAnimationToTransform(
            baseScale = base.scale,
            basePanX = base.panX,
            basePanY = base.panY,
            baseRotationDeg = base.rotationDeg,
            baseIsFlippedH = base.isFlippedH,
            baseOpacity = base.opacity,
            baseCropLeft = base.cropLeft,
            baseCropTop = base.cropTop,
            baseCropRight = base.cropRight,
            baseCropBottom = base.cropBottom,
            inType = anim.inType,
            inDurationUs = anim.inDurationUs,
            outType = anim.outType,
            outDurationUs = anim.outDurationUs,
            loopType = anim.loopType,
            loopDurationUs = anim.loopDurationUs,
            localUs = localUs,
            layerDurationUs = clipDurationUs,
            outTransform = outTransform
        )
    }

    /**
     * Evaluates an intensity multiplier [0f..1f] for Filter and Effect layers.
     */
    fun evaluateFilterEffectIntensityMultiplier(
        inType: Int,
        inDurationUs: Long,
        outType: Int,
        outDurationUs: Long,
        loopType: Int,
        loopDurationUs: Long,
        localUs: Long,
        layerDurationUs: Long
    ): Float {
        if (inType == 0 && outType == 0 && loopType == 0) return 1.0f
        val safeDurUs = layerDurationUs.coerceAtLeast(1L)
        val clampedLocalUs = localUs.coerceIn(0L, safeDurUs)
        val remainingUs = (safeDurUs - clampedLocalUs).coerceAtLeast(0L)
        val effInDurUs = resolveEffectiveInDurationUs(safeDurUs, inType, inDurationUs, outType, outDurationUs)
        val effOutDurUs = resolveEffectiveOutDurationUs(safeDurUs, inType, inDurationUs, outType, outDurationUs)

        var mult = 1.0f

        if (inType > 0 && effInDurUs > 0L && clampedLocalUs < effInDurUs) {
            val p = (clampedLocalUs.toFloat() / effInDurUs.toFloat()).coerceIn(0f, 1f)
            val smooth = p * p * (3f - 2f * p)
            val inv = 1f - p
            mult *= when (inType) {
                1 -> p
                2 -> smooth
                3 -> (1f - inv * inv * inv)
                4 -> (p * (0.65f + 0.35f * abs(sin(p * 3f * PI.toFloat())))).coerceIn(0f, 1f)
                else -> 1f
            }
        }

        if (outType > 0 && effOutDurUs > 0L && remainingUs < effOutDurUs) {
            val p = (remainingUs.toFloat() / effOutDurUs.toFloat()).coerceIn(0f, 1f)
            val smooth = p * p * (3f - 2f * p)
            mult *= when (outType) {
                1 -> p
                2 -> smooth
                3 -> (p * p)
                4 -> (p * (0.65f + 0.35f * abs(sin(p * 3f * PI.toFloat())))).coerceIn(0f, 1f)
                else -> 1f
            }
        }

        if (loopType > 0) {
            val periodUs = loopDurationUs.coerceIn(
                ClipAnimation.MIN_LOOP_DURATION_US,
                ClipAnimation.MAX_LOOP_DURATION_US
            )
            val cycleFrac = (clampedLocalUs % periodUs).toFloat() / periodUs.toFloat()
            val phase = cycleFrac * TWO_PI_F
            val wave = 0.5f + 0.5f * sin(phase)
            mult *= when (loopType) {
                1 -> 0.45f + 0.55f * wave
                2 -> 0.25f + 0.75f * (0.5f - 0.5f * cos(phase))
                3 -> if (sin(phase) >= 0f) 1.0f else 0.2f
                4 -> 0.35f + 0.65f * abs(sin(phase))
                else -> 1f
            }
        }

        return mult.coerceIn(0f, 1f)
    }

    /**
     * Evaluates an amplitude/gain envelope multiplier [0f..1f] for Music & Audio layers.
     */
    fun evaluateAudioAnimationGain(
        inType: Int,
        inDurationUs: Long,
        outType: Int,
        outDurationUs: Long,
        loopType: Int,
        loopDurationUs: Long,
        localUs: Long,
        layerDurationUs: Long
    ): Float {
        if (inType == 0 && outType == 0 && loopType == 0) return 1.0f
        val safeDurUs = layerDurationUs.coerceAtLeast(1L)
        val clampedLocalUs = localUs.coerceIn(0L, safeDurUs)
        val remainingUs = (safeDurUs - clampedLocalUs).coerceAtLeast(0L)
        val effInDurUs = resolveEffectiveInDurationUs(safeDurUs, inType, inDurationUs, outType, outDurationUs)
        val effOutDurUs = resolveEffectiveOutDurationUs(safeDurUs, inType, inDurationUs, outType, outDurationUs)

        var gain = 1.0f

        if (inType > 0 && effInDurUs > 0L && clampedLocalUs < effInDurUs) {
            val p = (clampedLocalUs.toFloat() / effInDurUs.toFloat()).coerceIn(0f, 1f)
            val smooth = p * p * (3f - 2f * p)
            val inv = 1f - p
            gain *= when (inType) {
                1 -> p // Linear Fade In
                2 -> smooth // Smooth S-Curve Swell
                3 -> 1f - inv * inv * inv // Fast Rise
                4 -> (p * (0.6f + 0.4f * abs(sin(p * 3f * PI.toFloat())))).coerceIn(0f, 1f) // Pulse Rise
                else -> 1f
            }
        }

        if (outType > 0 && effOutDurUs > 0L && remainingUs < effOutDurUs) {
            val p = (remainingUs.toFloat() / effOutDurUs.toFloat()).coerceIn(0f, 1f)
            val smooth = p * p * (3f - 2f * p)
            gain *= when (outType) {
                1 -> p // Linear Fade Out
                2 -> smooth // Smooth Tail
                3 -> p * p // Quick Drop
                4 -> (p * (0.6f + 0.4f * abs(sin(p * 3f * PI.toFloat())))).coerceIn(0f, 1f) // Pulse Fade
                else -> 1f
            }
        }

        if (loopType > 0) {
            val periodUs = loopDurationUs.coerceIn(
                ClipAnimation.MIN_LOOP_DURATION_US,
                ClipAnimation.MAX_LOOP_DURATION_US
            )
            val cycleFrac = (clampedLocalUs % periodUs).toFloat() / periodUs.toFloat()
            val phase = cycleFrac * TWO_PI_F
            gain *= when (loopType) {
                1 -> 0.45f + 0.55f * (0.5f + 0.5f * cos(phase)) // Pulse Beat
                2 -> 0.35f + 0.65f * (0.5f - 0.5f * cos(phase)) // Breathe Wave
                3 -> 0.50f + 0.50f * (0.5f + 0.5f * sin(phase * 3f)) // Tremolo
                4 -> { // Heartbeat double-thump
                    val beat = when {
                        cycleFrac < 0.18f -> 0.5f + 0.5f * sin((cycleFrac / 0.18f) * PI.toFloat())
                        cycleFrac in 0.24f..0.40f -> 0.45f + 0.45f * sin(((cycleFrac - 0.24f) / 0.16f) * PI.toFloat())
                        else -> 0.45f
                    }
                    beat.coerceIn(0.35f, 1.0f)
                }
                else -> 1f
            }
        }

        return gain.coerceIn(0f, 1f)
    }
}
