package com.flowcut.app.ui.timeline

import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.UiPerfMonitor
import com.flowcut.app.ui.media.ThumbnailTier

/**
 * Device- and pressure-adaptive policy for TimelineCanvas rendering, waveform density,
 * thumbnail hydration throttling, and scrub/fling preview pacing across Android 11+ tiers.
 *
 * Pure Kotlin (zero android.* imports) for deterministic JVM unit testing.
 * Live playback ([PlayMode.PLAYING]) is never throttled here.
 */
object TimelineAdaptivePolicy {

    const val FAST_FLING_PX_PER_SEC: Float = 1800f

    fun waveformStepDp(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        isFastFling: Boolean,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Float {
        val baseDp = when (tier) {
            ThumbnailTier.FLAGSHIP -> 3.0f
            ThumbnailTier.HIGH -> 3.0f
            ThumbnailTier.MID -> 3.5f
            ThumbnailTier.LOW -> 4.0f
            ThumbnailTier.ULTRA_LOW -> 4.5f
        }
        val govDelta = when (governorLevel) {
            Level.FULL -> 0f
            Level.REDUCED -> 0.5f
            Level.MINIMAL -> 1.0f
        }
        val motionDelta = when {
            isFastFling -> 1.0f
            playMode == PlayMode.FLINGING || playMode == PlayMode.SCRUBBING -> 0.5f
            else -> 0f
        }
        val pressureDelta = if (transientUiPressure) 0.5f else 0f
        return (baseDp + govDelta + motionDelta + pressureDelta).coerceIn(3.0f, 7.0f)
    }

    fun maxCollapsedSoundTracksToSample(
        tier: ThumbnailTier,
        governorLevel: Level,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Int {
        val base = when (tier) {
            ThumbnailTier.FLAGSHIP, ThumbnailTier.HIGH -> 4
            ThumbnailTier.MID -> 3
            ThumbnailTier.LOW, ThumbnailTier.ULTRA_LOW -> 2
        }
        val govCap = when (governorLevel) {
            Level.FULL -> 4
            Level.REDUCED -> 3
            Level.MINIMAL -> 2
        }
        val pressureCap = if (transientUiPressure) 2 else 4
        return minOf(base, govCap, pressureCap).coerceAtLeast(1)
    }

    fun allowThumbnailRevealAnimation(
        tier: ThumbnailTier,
        governorLevel: Level,
        isHeavyWorkDeferred: Boolean,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Boolean {
        if (isHeavyWorkDeferred || transientUiPressure) return false
        if (governorLevel != Level.FULL) return false
        return when (tier) {
            ThumbnailTier.ULTRA_LOW, ThumbnailTier.LOW -> false
            ThumbnailTier.MID, ThumbnailTier.HIGH, ThumbnailTier.FLAGSHIP -> true
        }
    }

    fun diskWorkerInteractiveYieldMs(
        tier: ThumbnailTier,
        governorLevel: Level,
        isHeavyWorkDeferred: Boolean,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Long {
        if (!isHeavyWorkDeferred) return 0L
        val baseMs = when (tier) {
            ThumbnailTier.FLAGSHIP -> 8L
            ThumbnailTier.HIGH -> 12L
            ThumbnailTier.MID -> 20L
            ThumbnailTier.LOW -> 32L
            ThumbnailTier.ULTRA_LOW -> 44L
        }
        val govBonus = when (governorLevel) {
            Level.FULL -> 0L
            Level.REDUCED -> 12L
            Level.MINIMAL -> 24L
        }
        val pressureBonus = if (transientUiPressure) 12L else 0L
        return (baseMs + govBonus + pressureBonus).coerceAtMost(96L)
    }

    fun thumbnailRequestDebounceMs(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        isFastFling: Boolean,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Long {
        if (playMode != PlayMode.SCRUBBING && playMode != PlayMode.FLINGING) return 0L
        val baseMs = when (tier) {
            ThumbnailTier.FLAGSHIP -> if (isFastFling) 24L else 0L
            ThumbnailTier.HIGH -> if (isFastFling) 32L else 12L
            ThumbnailTier.MID -> if (isFastFling) 48L else 20L
            ThumbnailTier.LOW -> if (isFastFling) 64L else 32L
            ThumbnailTier.ULTRA_LOW -> if (isFastFling) 80L else 44L
        }
        val govBonus = when (governorLevel) {
            Level.FULL -> 0L
            Level.REDUCED -> 16L
            Level.MINIMAL -> 32L
        }
        val pressureBonus = if (transientUiPressure) 16L else 0L
        return (baseMs + govBonus + pressureBonus).coerceAtMost(120L)
    }

    /**
     * Optional minimum GL preview render interval during active scrub/fling gestures so
     * Timeline UI stays responsive on low-end or thermally throttled devices.
     *
     * Always returns 0L during [PlayMode.PLAYING] and [PlayMode.PAUSED] so live playback
     * FPS is never artificially capped.
     */
    fun minPreviewRenderIntervalNsDuringMotion(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Long {
        if (playMode != PlayMode.SCRUBBING && playMode != PlayMode.FLINGING) return 0L
        if (governorLevel == Level.FULL && !transientUiPressure) {
            return when (tier) {
                ThumbnailTier.FLAGSHIP, ThumbnailTier.HIGH -> 0L
                ThumbnailTier.MID -> if (playMode == PlayMode.FLINGING) 20_000_000L else 0L
                ThumbnailTier.LOW -> if (playMode == PlayMode.FLINGING) 33_333_333L else 20_000_000L
                ThumbnailTier.ULTRA_LOW -> 33_333_333L
            }
        }
        return when {
            governorLevel == Level.MINIMAL || tier == ThumbnailTier.ULTRA_LOW -> 41_666_666L
            transientUiPressure || governorLevel == Level.REDUCED || tier == ThumbnailTier.LOW -> 33_333_333L
            else -> 20_000_000L
        }
    }
}
