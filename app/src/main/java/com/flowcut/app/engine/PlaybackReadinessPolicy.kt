package com.flowcut.app.engine

import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import kotlin.math.abs

/**
 * Device-adaptive readiness budget for synchronized Play startup after Fast Scrubbing,
 * Playhead Jumps, or Multi-Layer (Main + up to 4 PIPs) playback start across Android 11+ devices.
 *
 * Pure Kotlin (zero android.* imports) for deterministic JVM unit testing.
 */
data class PlaybackReadinessBudget(
    /** Maximum wall-clock time to wait for Main Video + Active PIPs + Audio before graceful start. */
    val maxWaitMs: Long,
    /** Minimum stereo 48kHz audio PCM buffered per active audible stream before AudioClock starts. */
    val minAudioBufferedMs: Int,
    /** Polling cadence (1 vsync) while checking multi-layer decoder readiness. */
    val pollIntervalMs: Long = 16L
)

/**
 * Pure decision result when the user taps Play.
 */
enum class PlayStartDecision {
    /** All required streams (Main Video, Active PIPs, Audio) are already ready -> start immediately (0ms). */
    START_IMMEDIATELY,
    /** One or more streams are still decoding/buffering -> show existing loader until ready, then start. */
    SHOW_LOADER_AND_PREPARE
}

/**
 * Exact minimal set of subsystems that actually need preparation when starting playback.
 * Already-prepared/synced streams from scrubbing or paused playback are reused untouched.
 */
data class PlayPrepWork(
    val needMainSeek: Boolean,
    val needPipPrep: Boolean,
    val needAudioPrep: Boolean
) {
    val anyWorkNeeded: Boolean
        get() = needMainSeek || needPipPrep || needAudioPrep
}

/**
 * Pure-Kotlin adaptive policy coordinating Fast Scrubbing -> Synchronized Play readiness
 * across Low-End, Mid-Range, and High-End Android 11+ devices with Main Clip + up to 4 PIP layers.
 */
object PlaybackReadinessPolicy {

    const val SETTLED_POSITION_REUSE_TOLERANCE_US = 20_000L

    /**
     * Resolves adaptive Play-startup readiness thresholds based on device tier,
     * active simultaneous PIP count (0..4), and thermal/memory governor level.
     */
    fun resolveBudget(
        tier: Tier,
        activePipCount: Int,
        governorLevel: Level = Level.FULL
    ): PlaybackReadinessBudget {
        val safePips = activePipCount.coerceIn(0, PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)

        val baseWaitMs = when (tier) {
            Tier.HIGH -> when {
                safePips >= 4 -> 1_600L
                safePips >= 2 -> 1_300L
                safePips == 1 -> 1_100L
                else -> 900L
            }
            Tier.MID -> when {
                safePips >= 4 -> 2_200L
                safePips >= 2 -> 1_800L
                safePips == 1 -> 1_450L
                else -> 1_200L
            }
            Tier.LOW -> when {
                safePips >= 4 -> 2_800L
                safePips >= 2 -> 2_300L
                safePips == 1 -> 1_850L
                else -> 1_500L
            }
        }
        val maxWaitMs = when (governorLevel) {
            Level.FULL -> baseWaitMs
            Level.REDUCED -> (baseWaitMs + 300L).coerceAtMost(3_000L)
            Level.MINIMAL -> (baseWaitMs + 500L).coerceAtMost(3_200L)
        }

        val minAudioBufferedMs = when (tier) {
            Tier.HIGH -> if (safePips >= 3) 60 else 40
            Tier.MID -> if (safePips >= 3) 80 else 50
            Tier.LOW -> if (safePips >= 3) 100 else 60
        }

        return PlaybackReadinessBudget(
            maxWaitMs = maxWaitMs,
            minAudioBufferedMs = minAudioBufferedMs,
            pollIntervalMs = 16L
        )
    }

    /**
     * Decides whether tapping Play can start immediately (0ms, zero loader flash)
     * or must show the compact progress indicator while genuine heavy initialization /
     * multi-layer buffering finishes.
     *
     * Rules:
     * - Normal lightweight playback ([isHeavyMultiLayer] = false) where Main Video is ready
     *   and the user is not interrupting an active fast-scrub/fling starts IMMEDIATELY (0ms)
     *   with zero unnecessary processing or progress bar.
     * - Heavy multi-layer playback (active PIPs or parallel audio overlays), unready Main Video,
     *   or immediate Play during active fast-scrubbing only waits when real decoder/buffer work
     *   is actually pending.
     */
    fun decidePlayStart(
        hasMainClips: Boolean,
        wasScrubbingOrFlinging: Boolean,
        didWrapToStart: Boolean,
        isMainVideoReady: Boolean,
        areActivePipsReady: Boolean,
        isAudioReady: Boolean,
        isHeavyMultiLayer: Boolean = true
    ): PlayStartDecision {
        val mainOk = !hasMainClips || isMainVideoReady
        if (!hasMainClips && areActivePipsReady && isAudioReady) {
            return PlayStartDecision.START_IMMEDIATELY
        }
        if (!isHeavyMultiLayer) {
            // Single-stream normal playback: never block Play or show a loader when main video is ready
            // unless actively interrupting fast-scrub/fling where main decoder needs an exact frame seek.
            if (!wasScrubbingOrFlinging && mainOk) {
                return PlayStartDecision.START_IMMEDIATELY
            }
            if (wasScrubbingOrFlinging && mainOk && isAudioReady) {
                return PlayStartDecision.START_IMMEDIATELY
            }
            return PlayStartDecision.SHOW_LOADER_AND_PREPARE
        }
        if (wasScrubbingOrFlinging || didWrapToStart) {
            return PlayStartDecision.SHOW_LOADER_AND_PREPARE
        }
        return if (mainOk && areActivePipsReady && isAudioReady) {
            PlayStartDecision.START_IMMEDIATELY
        } else {
            PlayStartDecision.SHOW_LOADER_AND_PREPARE
        }
    }

    /**
     * Determines the minimal missing preparation work required before playback starts so
     * already-initialized, synced, and buffered resources from scrubbing or pause are reused
     * without duplicate seeking, flushing, or decoding.
     */
    fun computeMissingPlayPrepWork(
        hasMainClips: Boolean,
        wasScrubbingOrFlinging: Boolean,
        didWrapToStart: Boolean,
        isMainVideoReady: Boolean,
        activePipCount: Int,
        areActivePipsReady: Boolean,
        isAudioReady: Boolean
    ): PlayPrepWork {
        val needMainSeek = hasMainClips && (didWrapToStart || wasScrubbingOrFlinging || !isMainVideoReady)
        val needPipPrep = activePipCount > 0 && (didWrapToStart || !areActivePipsReady)
        val needAudioPrep = didWrapToStart || !isAudioReady
        return PlayPrepWork(
            needMainSeek = needMainSeek,
            needPipPrep = needPipPrep,
            needAudioPrep = needAudioPrep
        )
    }

    /**
     * Returns true when post-scrub/settled preparation has ALREADY been dispatched for the same
     * timeline position, project snapshot version, and compiled layer plan identity — preventing
     * duplicate scrub-end seeks/prewarms and letting Play reuse the settled cache directly.
     */
    fun isSettledPositionReusable(
        targetUs: Long,
        lastPreparedUs: Long,
        currentSnapshotVersion: Long,
        lastPreparedSnapshotVersion: Long,
        sameLayerPlan: Boolean
    ): Boolean {
        if (targetUs < 0L || lastPreparedUs < 0L) return false
        if (currentSnapshotVersion != lastPreparedSnapshotVersion) return false
        if (!sameLayerPlan) return false
        return abs(targetUs - lastPreparedUs) <= SETTLED_POSITION_REUSE_TOLERANCE_US
    }

    /**
     * Returns true when a Play-preparation wait loop should keep waiting (showing loader)
     * vs finish and start synchronized playback.
     */
    fun shouldKeepWaiting(
        hasMainClips: Boolean,
        isMainVideoReady: Boolean,
        areActivePipsReady: Boolean,
        isAudioReady: Boolean,
        elapsedMs: Long,
        maxWaitMs: Long
    ): Boolean {
        val mainOk = !hasMainClips || isMainVideoReady
        if (mainOk && areActivePipsReady && isAudioReady) {
            return false
        }
        return elapsedMs < maxWaitMs
    }

    /**
     * Frame-rate-aware check for whether a PIP video stream's decoded/blitted PTS
     * accurately matches [targetSourceUs] for smooth synchronized playback start.
     */
    fun isPipFrameReadyForPlayback(
        renderedOrBlittedPtsUs: Long,
        targetSourceUs: Long,
        frameDurationUs: Long,
        outputEos: Boolean = false,
        mediaDurationUs: Long = -1L
    ): Boolean {
        if (renderedOrBlittedPtsUs < 0L) return false
        val safeFrameUs = frameDurationUs.coerceIn(16_000L, 120_000L)
        if (outputEos && targetSourceUs >= renderedOrBlittedPtsUs - safeFrameUs) {
            return true
        }
        if (mediaDurationUs > 0L &&
            targetSourceUs >= mediaDurationUs - safeFrameUs * 2L &&
            renderedOrBlittedPtsUs >= mediaDurationUs - maxOf(safeFrameUs * 4L, 200_000L)
        ) {
            return true
        }
        val tolBeforeUs = maxOf(safeFrameUs * 3L, 140_000L)
        val tolAfterUs = maxOf(safeFrameUs * 2L, 100_000L)
        return renderedOrBlittedPtsUs >= targetSourceUs - tolBeforeUs &&
            renderedOrBlittedPtsUs <= targetSourceUs + tolAfterUs
    }

    /**
     * Returns true when a scrub/fling target change is large enough to preempt and discard
     * an in-flight PIP decode pass immediately instead of decoding stale intermediate frames.
     */
    fun shouldPreemptStalePipDecode(
        isScrubbing: Boolean,
        liveTargetUs: Long,
        passTargetUs: Long,
        currentDecoderPtsUs: Long,
        frameDurationUs: Long,
        forwardSeekThresholdUs: Long
    ): Boolean {
        if (liveTargetUs < 0L || liveTargetUs == passTargetUs) return false
        val safeFrameUs = frameDurationUs.coerceIn(16_000L, 120_000L)
        if (isScrubbing) {
            val scrubPreemptThresholdUs = maxOf(safeFrameUs * 4L, 160_000L)
            return abs(liveTargetUs - passTargetUs) > scrubPreemptThresholdUs
        }
        if (currentDecoderPtsUs >= 0L && liveTargetUs < currentDecoderPtsUs - safeFrameUs * 2L) {
            return true
        }
        if (abs(liveTargetUs - passTargetUs) > forwardSeekThresholdUs) {
            return true
        }
        return false
    }

    /**
     * Returns true when post-scrub multi-layer background decoding/buffering (active PIPs or
     * audible overlays) genuinely needs readiness tracking while paused, so the existing Preview
     * progress indicator appears automatically if preparation exceeds the anti-flicker delay.
     * Lightweight single-clip tracks stay covered by Main seek monitoring alone (never flash).
     */
    fun shouldMonitorPostScrubProcessing(
        hasMainClips: Boolean,
        isHeavyMultiLayer: Boolean,
        isMainVideoReady: Boolean,
        areActivePipsReady: Boolean,
        isAudioReady: Boolean
    ): Boolean {
        if (!isHeavyMultiLayer) return false
        val mainOk = !hasMainClips || isMainVideoReady
        return !(mainOk && areActivePipsReady && isAudioReady)
    }

    /**
     * Helper to identify active scrub/fling/timeline-scroll states that leave decoders
     * in fast-keyframe preview mode until settled.
     */
    fun isScrubOrFlingMode(mode: PlayMode, isTimelineScrolling: Boolean = false): Boolean {
        return isTimelineScrolling || mode == PlayMode.SCRUBBING || mode == PlayMode.FLINGING
    }
}
