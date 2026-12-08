package com.flowcut.app.ui.timeline

import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.UiPerfMonitor
import com.flowcut.app.ui.media.ThumbnailTier

/**
 * Adaptive timeline rendering & background-work policy across Android 11+ device tiers
 * (ULTRA_LOW through FLAGSHIP), reacting to [Level] (thermal/memory/jank governor),
 * live interaction state, and fling velocity without altering static visual fidelity.
 */
object TimelineAdaptivePolicy {

    const val FAST_FLING_PX_PER_SEC = 1800f

    fun isInteractingMode(playMode: PlayMode): Boolean =
        playMode != PlayMode.PAUSED

    /**
     * Step spacing (dp) between vertical waveform ticks in Main clips and Audio bars.
     * Preserves crisp 3dp density on flagship/normal static frames while bounding per-frame
     * draw & peak-sampling cost on low-end GPUs, thermal throttling, or high-speed flings.
     */
    fun waveformStepDp(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        isFastFling: Boolean,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Float {
        if (governorLevel == Level.MINIMAL || (transientUiPressure && tier <= ThumbnailTier.LOW)) {
            return if (isFastFling) 5.5f else 4.5f
        }
        return when (tier) {
            ThumbnailTier.ULTRA_LOW -> if (isFastFling) 5.5f else 4.5f
            ThumbnailTier.LOW -> if (isFastFling || governorLevel == Level.REDUCED) 4.5f else 4.0f
            ThumbnailTier.MID -> {
                if (governorLevel == Level.REDUCED || transientUiPressure || (playMode == PlayMode.FLINGING && isFastFling)) {
                    4.0f
                } else {
                    3.0f
                }
            }
            ThumbnailTier.HIGH,
            ThumbnailTier.FLAGSHIP -> {
                if (governorLevel == Level.REDUCED || (transientUiPressure && isFastFling)) {
                    4.0f
                } else if (playMode == PlayMode.FLINGING && isFastFling) {
                    3.75f
                } else {
                    3.0f
                }
            }
        }
    }

    /**
     * Maximum overlapping audio tracks merged per column in the collapsed Sound Bar so
     * 40 stacked audio layers never cause 40x redundant waveform draws at identical pixels.
     */
    fun maxCollapsedSoundTracksToSample(
        tier: ThumbnailTier,
        governorLevel: Level,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Int {
        if (governorLevel == Level.MINIMAL || tier == ThumbnailTier.ULTRA_LOW) return 2
        if (governorLevel == Level.REDUCED || tier == ThumbnailTier.LOW || transientUiPressure) return 3
        return 4
    }

    /**
     * Whether newly decoded thumbnail tiles should run a 204ms 60Hz fade-in reveal ticker.
     * During interactive motion, on low-end tiers, or under governor/UI pressure, snapping tiles
     * straight to alpha = 1.0 avoids 13 extra canvas invalidations and placeholder+bitmap overdraw.
     */
    fun allowThumbnailRevealAnimation(
        tier: ThumbnailTier,
        governorLevel: Level,
        isHeavyWorkDeferred: Boolean,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Boolean {
        if (isHeavyWorkDeferred || transientUiPressure) return false
        if (governorLevel != Level.FULL) return false
        return tier >= ThumbnailTier.MID
    }

    /**
     * Scheduler debounce window (ms) for issuing fresh thumbnail batch requests while scrolling.
     * Returns 0ms when settled/paused for instant loading.
     */
    fun thumbnailRequestDebounceMs(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        isFastFling: Boolean
    ): Long {
        if (playMode == PlayMode.PAUSED) return 0L
        val base = when {
            governorLevel == Level.MINIMAL || tier == ThumbnailTier.ULTRA_LOW -> 140L
            governorLevel == Level.REDUCED || tier == ThumbnailTier.LOW -> 96L
            tier == ThumbnailTier.MID -> 64L
            else -> 32L
        }
        return if (playMode == PlayMode.FLINGING && isFastFling) (base + 40L).coerceAtMost(180L) else base
    }

    /**
     * Background disk hydration sleep duration (ms) when interactive scroll/play/scrub is active.
     * Returns 0L when interaction is idle so resting disk hydration runs unthrottled.
     */
    fun diskWorkerInteractiveYieldMs(
        tier: ThumbnailTier,
        governorLevel: Level,
        isHeavyWorkDeferred: Boolean,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Long {
        if (!isHeavyWorkDeferred) return 0L
        if (governorLevel == Level.MINIMAL || tier == ThumbnailTier.ULTRA_LOW) return 64L
        if (governorLevel == Level.REDUCED || tier == ThumbnailTier.LOW || transientUiPressure) return 44L
        if (tier == ThumbnailTier.MID) return 28L
        return 18L
    }

    /**
     * Minimum interval (ns) between GLSurfaceView preview render requests during active
     * SCRUBBING or FLINGING on constrained tiers. Keeps the Timeline UI itself at full vsync
     * (60+ FPS) while preventing MediaCodec / multi-PIP GL work from starving Compose RenderThread.
     * Returns 0L when every vsync should render.
     */
    fun minPreviewRenderIntervalNsDuringMotion(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        transientUiPressure: Boolean = UiPerfMonitor.isTransientUiPressureActive()
    ): Long {
        if (playMode != PlayMode.SCRUBBING && playMode != PlayMode.FLINGING) return 0L
        val fpsCap = when {
            governorLevel == Level.MINIMAL || tier == ThumbnailTier.ULTRA_LOW -> 20
            governorLevel == Level.REDUCED || tier == ThumbnailTier.LOW -> 30
            transientUiPressure && tier == ThumbnailTier.MID -> 30
            playMode == PlayMode.FLINGING && tier == ThumbnailTier.MID -> 30
            else -> 60
        }
        return if (fpsCap >= 60) 0L else (1_000_000_000L / fpsCap.toLong())
    }
}
