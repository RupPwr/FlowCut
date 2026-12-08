package com.flowcut.app.ui.timeline

import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.ui.media.ThumbnailTier

/**
 */
object TimelineAdaptivePolicy {


    fun waveformStepDp(
        tier: ThumbnailTier,
        governorLevel: Level,
        playMode: PlayMode,
    ): Float {
                }
        }
    }

    fun maxCollapsedSoundTracksToSample(
        tier: ThumbnailTier,
    }

    fun allowThumbnailRevealAnimation(
        tier: ThumbnailTier,
        governorLevel: Level,
    ): Boolean {
    }

    fun diskWorkerInteractiveYieldMs(
        tier: ThumbnailTier,
        governorLevel: Level,
    ): Long {
        if (!isHeavyWorkDeferred) return 0L
    }

    /**
     */
    fun minPreviewRenderIntervalNsDuringMotion(
        tier: ThumbnailTier,
        governorLevel: Level,
    ): Long {
        if (playMode != PlayMode.SCRUBBING && playMode != PlayMode.FLINGING) return 0L
        }
    }
}
