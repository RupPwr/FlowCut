package com.flowcut.app.engine.nativeengine

import kotlin.math.roundToLong

/**
 * Pure Kotlin preview smoothness policies mirroring C++20 `NativeVideoTypes.h`,
 * `NativeVideoTrackDecoder.cpp`, `NativePerformanceGovernor.cpp`, and `NativeRenderThread.cpp`.
 *
 * Strictly applies to interactive live preview only — offline export ALWAYS remains full
 * user-selected resolution, full 13-tap Gaussian blur pyramid, and exact frame-accurate decode.
 */
object PreviewSmoothnessPolicy {

    /** Active playback late-frame drop threshold (40 ms ≈ 1–2 frames at 30–60 FPS). */
    const val LATE_DROP_THRESHOLD_US: Long = 40_000L

    /** Active playback SW FFmpeg keyframe catch-up jump threshold (350 ms). */
    const val SW_KEYFRAME_CATCHUP_THRESHOLD_US: Long = 350_000L

    /** Active playback HW hard-seek catch-up threshold (500 ms). */
    const val HW_HARD_SEEK_THRESHOLD_US: Long = 500_000L

    /** Cooldown between catch-up keyframe jumps to prevent seek thrashing. */
    const val CATCHUP_SEEK_COOLDOWN_MS: Long = 300L

    /** Vsync pacing jitter tolerance (1.5 ms) so 30 FPS pacing locks cleanly to 60/90/120 Hz displays. */
    const val VSYNC_JITTER_TOLERANCE_NS: Long = 1_500_000L

    /** Maximum Gaussian blur taps on LOW tier preview (`<= 5` taps). */
    const val LOW_TIER_MAX_BLUR_TAPS: Int = 5

    /** Full separable Gaussian blur taps on MID/HIGH preview and ALL offline exports. */
    const val FULL_QUALITY_BLUR_TAPS: Int = 13

    enum class FrameSyncAction {
        RENDER,
        DROP_FRAME,
        KEYFRAME_CATCHUP_SEEK
    }

    /**
     * Startup tier-locked preview pacing & cache budget profile (zero waiting for jank).
     */
    data class PreviewTierPacingProfile(
        val tier: NativePerformanceGovernorPolicy.Tier,
        val initialPreviewCapPx: Int,
        val minPreviewCapPx: Int,
        val startupPreviewFps: Float,
        val minAdaptivePreviewFps: Float,
        val frameIntervalMs: Float,
        val maxBlurTaps: Int,
        val maxHwPipSlots: Int,
        val preferSwPipFallback: Boolean,
        val fboPoolMaxEntries: Int,
        val imageCacheMaxTextures: Int,
        val scrubThrottleIntervalMs: Long
    )

    fun pacingProfileFor(tier: NativePerformanceGovernorPolicy.Tier): PreviewTierPacingProfile = when (tier) {
        NativePerformanceGovernorPolicy.Tier.LOW -> PreviewTierPacingProfile(
            tier = tier,
            initialPreviewCapPx = 540,
            minPreviewCapPx = 480,
            startupPreviewFps = 30f,
            minAdaptivePreviewFps = 30f,
            frameIntervalMs = 1000f / 30f,
            maxBlurTaps = LOW_TIER_MAX_BLUR_TAPS,
            maxHwPipSlots = 1,
            preferSwPipFallback = true,
            fboPoolMaxEntries = 10,
            imageCacheMaxTextures = 8,
            scrubThrottleIntervalMs = 45L
        )
        NativePerformanceGovernorPolicy.Tier.MID -> PreviewTierPacingProfile(
            tier = tier,
            initialPreviewCapPx = 720,
            minPreviewCapPx = 480,
            startupPreviewFps = 60f,
            minAdaptivePreviewFps = 30f,
            frameIntervalMs = 1000f / 60f,
            maxBlurTaps = FULL_QUALITY_BLUR_TAPS,
            maxHwPipSlots = 2,
            preferSwPipFallback = false,
            fboPoolMaxEntries = 14,
            imageCacheMaxTextures = 12,
            scrubThrottleIntervalMs = 33L
        )
        NativePerformanceGovernorPolicy.Tier.HIGH -> PreviewTierPacingProfile(
            tier = tier,
            initialPreviewCapPx = 1080,
            minPreviewCapPx = 480,
            startupPreviewFps = 60f,
            minAdaptivePreviewFps = 60f,
            frameIntervalMs = 1000f / 60f,
            maxBlurTaps = FULL_QUALITY_BLUR_TAPS,
            maxHwPipSlots = 3,
            preferSwPipFallback = false,
            fboPoolMaxEntries = 18,
            imageCacheMaxTextures = 16,
            scrubThrottleIntervalMs = 16L
        )
    }

    fun targetFrameIntervalNs(targetFps: Float): Long {
        val safeFps = targetFps.coerceIn(15f, 120f)
        return (1_000_000_000.0 / safeFps.toDouble()).roundToLong()
    }

    /**
     * Mirrors C++ `NativePerformanceGovernor::shouldDrawOnVsync` for deterministic 30/60 FPS pacing
     * on 60 Hz, 90 Hz, and 120 Hz Android displays.
     */
    fun shouldDrawOnVsync(
        vsyncTimeNs: Long,
        lastRenderedVsyncNs: Long,
        targetFps: Float
    ): Boolean {
        if (lastRenderedVsyncNs <= 0L || vsyncTimeNs <= 0L) return true
        val safeFps = targetFps.coerceIn(15f, 120f)
        if (safeFps >= 59.5f) return true
        val minIntervalNs = (targetFrameIntervalNs(safeFps) - VSYNC_JITTER_TOLERANCE_NS).coerceAtLeast(0L)
        return (vsyncTimeNs - lastRenderedVsyncNs) >= minIntervalNs
    }

    /**
     * Mirrors C++ `NativeVideoTrackDecoder` audio-master late-frame drop & SW keyframe catch-up logic
     * during active playback (`isPlaying == true`).
     */
    fun evaluateActivePlaybackFrame(
        framePtsUs: Long,
        masterTargetUs: Long,
        isSoftwareBackend: Boolean,
        inputEos: Boolean = false,
        msSinceLastHardSeek: Long = CATCHUP_SEEK_COOLDOWN_MS
    ): FrameSyncAction {
        if (inputEos) return FrameSyncAction.RENDER
        val lagUs = masterTargetUs - framePtsUs
        if (lagUs <= LATE_DROP_THRESHOLD_US) return FrameSyncAction.RENDER
        val catchupThresholdUs = if (isSoftwareBackend) {
            SW_KEYFRAME_CATCHUP_THRESHOLD_US
        } else {
            HW_HARD_SEEK_THRESHOLD_US
        }
        if (lagUs > catchupThresholdUs && msSinceLastHardSeek >= CATCHUP_SEEK_COOLDOWN_MS) {
            return FrameSyncAction.KEYFRAME_CATCHUP_SEEK
        }
        return FrameSyncAction.DROP_FRAME
    }
}

/**
 * Latest-wins two-stage scrub coalescer:
 * - While `isFastScrubbing == true`: throttles rapid mid-drag seek requests cleanly and stores only
 *   the latest target timestamp (never queues stale seeks), dispatching fast keyframe-only seeks.
 * - When `isFastScrubbing` transitions to `false` (finger settle) or on single-tap seek: immediately
 *   cancels any pending throttled fast seek and dispatches an unthrottled exact-frame settle seek.
 */
class TwoStageScrubCoalescer(
    private val minScrubIntervalMs: Long = 33L
) {
    sealed class Action {
        data object NoOp : Action()
        data class DispatchFastKeyframeSeek(val targetMs: Long) : Action()
        data class DeferFastKeyframeSeek(val delayMs: Long, val pendingTargetMs: Long) : Action()
        data class DispatchExactSettleSeek(val targetMs: Long) : Action()
    }

    var isFastScrubbing: Boolean = false
        private set

    var pendingScrubTargetMs: Long? = null
        private set

    var lastDispatchedTargetMs: Long? = null
        private set

    private var lastFastDispatchMonoMs: Long = Long.MIN_VALUE

    fun onScrubStart() {
        isFastScrubbing = true
        pendingScrubTargetMs = null
        lastFastDispatchMonoMs = Long.MIN_VALUE
    }

    fun onScrubMove(targetMs: Long, nowMs: Long): Action {
        val clamped = targetMs.coerceAtLeast(0L)
        if (!isFastScrubbing) {
            isFastScrubbing = true
            lastFastDispatchMonoMs = Long.MIN_VALUE
        }
        if (pendingScrubTargetMs == null && lastDispatchedTargetMs == clamped && lastFastDispatchMonoMs != Long.MIN_VALUE) {
            return Action.NoOp
        }
        val safeInterval = minScrubIntervalMs.coerceAtLeast(0L)
        val elapsed = if (lastFastDispatchMonoMs == Long.MIN_VALUE) {
            safeInterval
        } else {
            (nowMs - lastFastDispatchMonoMs).coerceAtLeast(0L)
        }
        return if (elapsed >= safeInterval) {
            pendingScrubTargetMs = null
            lastDispatchedTargetMs = clamped
            lastFastDispatchMonoMs = nowMs
            Action.DispatchFastKeyframeSeek(clamped)
        } else {
            // Latest-wins overwrite: stale intermediate targets are dropped, never queued.
            pendingScrubTargetMs = clamped
            val remaining = (safeInterval - elapsed).coerceAtLeast(1L)
            Action.DeferFastKeyframeSeek(delayMs = remaining, pendingTargetMs = clamped)
        }
    }

    fun onCoalescedTimerFired(nowMs: Long): Action {
        if (!isFastScrubbing) {
            pendingScrubTargetMs = null
            return Action.NoOp
        }
        val target = pendingScrubTargetMs ?: return Action.NoOp
        pendingScrubTargetMs = null
        if (lastDispatchedTargetMs == target) {
            return Action.NoOp
        }
        lastDispatchedTargetMs = target
        lastFastDispatchMonoMs = nowMs
        return Action.DispatchFastKeyframeSeek(target)
    }

    fun onScrubEnd(finalTargetMs: Long? = null): Action {
        val settled = finalTargetMs?.coerceAtLeast(0L)
            ?: pendingScrubTargetMs
            ?: lastDispatchedTargetMs
        isFastScrubbing = false
        pendingScrubTargetMs = null
        lastFastDispatchMonoMs = Long.MIN_VALUE
        if (settled == null) return Action.NoOp
        lastDispatchedTargetMs = settled
        return Action.DispatchExactSettleSeek(settled)
    }

    fun onDirectSeek(targetMs: Long): Action {
        val clamped = targetMs.coerceAtLeast(0L)
        isFastScrubbing = false
        pendingScrubTargetMs = null
        lastFastDispatchMonoMs = Long.MIN_VALUE
        lastDispatchedTargetMs = clamped
        return Action.DispatchExactSettleSeek(clamped)
    }

    fun reset() {
        isFastScrubbing = false
        pendingScrubTargetMs = null
        lastDispatchedTargetMs = null
        lastFastDispatchMonoMs = Long.MIN_VALUE
    }
}
