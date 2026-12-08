package com.flowcut.app.ui.timeline

import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.ui.media.ThumbnailTier

/**
 * Pure Kotlin adaptive timeline UI/thumbnail pacing policy.
 * Reduces non-essential timeline UI churn during fast flings or heavy load on low-end devices
 * without ever throttling live video playback FPS.
 */
object TimelineAdaptivePolicy {
    const val FAST_FLING_PX_PER_SEC: Float = 2400f

    fun thumbnailRequestDebounceMs(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        isFastFling: Boolean
    ): Long {
        if (playMode == PlayMode.PAUSED) return 0L
        if (isFastFling) {
            return when {
                tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL -> 140L
                tier == ThumbnailTier.MID || governorLevel == Level.REDUCED -> 90L
                else -> 50L
            }
        }
        return when (playMode) {
            PlayMode.PLAYING -> when {
                tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL -> 120L
                tier == ThumbnailTier.MID || governorLevel == Level.REDUCED -> 80L
                else -> 48L
            }
            PlayMode.SCRUBBING, PlayMode.FLINGING -> when {
                tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL -> 64L
                tier == ThumbnailTier.MID || governorLevel == Level.REDUCED -> 40L
                else -> 16L
            }
            else -> 0L
        }
    }

    fun waveformStepDp(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
        isFastFling: Boolean
    ): Float {
        if (isFastFling) {
            return if (tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL) 8f else 6f
        }
        return when {
            tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL ->
                if (playMode == PlayMode.PLAYING) 5.5f else 4.5f
            tier == ThumbnailTier.MID || governorLevel == Level.REDUCED ->
                if (playMode == PlayMode.PLAYING) 4.5f else 3.5f
            else -> 3.0f
        }
    }

    fun maxCollapsedSoundTracksToSample(
        tier: ThumbnailTier,
        governorLevel: Level
    ): Int = when {
        tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL -> 2
        tier == ThumbnailTier.MID || governorLevel == Level.REDUCED -> 3
        else -> 4
    }

    fun allowThumbnailRevealAnimation(
        tier: ThumbnailTier,
        governorLevel: Level,
        isHeavyWorkDeferred: Boolean
    ): Boolean {
        if (isHeavyWorkDeferred) return false
        if (tier <= ThumbnailTier.LOW || governorLevel != Level.FULL) return false
        return true
    }

    fun diskWorkerInteractiveYieldMs(
        tier: ThumbnailTier,
        governorLevel: Level,
        isHeavyWorkDeferred: Boolean
    ): Long {
        if (!isHeavyWorkDeferred) return 0L
        return when {
            tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL -> 32L
            tier == ThumbnailTier.MID || governorLevel == Level.REDUCED -> 18L
            else -> 8L
        }
    }

    /**
     * Only lightly paces redundant preview redraws during rapid timeline scrub/fling on low-end
     * devices. NEVER artificially caps live [PlayMode.PLAYING] frame rate.
     */
    fun minPreviewRenderIntervalNsDuringMotion(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode
    ): Long {
        if (playMode != PlayMode.SCRUBBING && playMode != PlayMode.FLINGING) return 0L
        return when {
            tier <= ThumbnailTier.LOW || governorLevel == Level.MINIMAL -> 33_333_333L
            tier == ThumbnailTier.MID || governorLevel == Level.REDUCED -> 22_000_000L
            else -> 0L
        }
    }
}
