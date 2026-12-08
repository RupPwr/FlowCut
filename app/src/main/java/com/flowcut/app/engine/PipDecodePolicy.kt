package com.flowcut.app.engine

import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.PreviewAdaptivePolicy
import com.flowcut.app.engine.perf.Tier
import kotlin.math.abs

/**
 * Adaptive streaming playback budget for Picture-in-Picture (PiP) video overlays across
 * Android 11+ Low-End, Mid-Range, and High-End devices.
 *
 * Pure Kotlin (zero android.* imports) for deterministic JVM unit testing.
 */
data class PipPlaybackProfile(
    val maxConcurrentStreamDecoders: Int,
    val maxHardwareStreamDecoders: Int,
    val previewMaxDim: Int,
    val maxStreamFps: Int,
    val idleReleaseMs: Long
)

/**
 * Per-frame resolved multi-layer playback budget for Main Clip + up to 4 active PIP video layers.
 *
 * Key guarantees:
 * - [maxActiveStreamDecoders] ALWAYS covers all active visible PIP layers up to
 *   [PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS] (4), eliminating per-frame eviction thrash
 *   and disappearing PIP previews on Low-End and Mid-Range devices.
 * - [maxHardwareStreamDecoders] strictly honors [PipDecodePolicy.RESERVED_MAIN_HW_DECODERS]
 *   and runtime hardware exhaustion caps so Main Video Preview never stalls.
 * - [maxConcurrentSwDecodes] and [swSliceBudgetMs] cooperatively pace software decoders so
 *   4 concurrent SW streams never saturate CPU cores or trigger Main Thread ANRs.
 * - [previewMaxDim] and [targetStreamFps] adapt smoothly to active PIP count and
 *   [QualityGovernor] [Level] strictly for live preview (never affecting Final Export).
 */
data class PipMultiLayerBudget(
    val maxActiveStreamDecoders: Int,
    val maxOffscreenWarmDecoders: Int,
    val maxHardwareStreamDecoders: Int,
    val maxConcurrentSwDecodes: Int,
    val previewMaxDim: Int,
    val targetStreamFps: Int,
    val swSliceBudgetMs: Long,
    val idleReleaseMs: Long
)

/**
 * Action selected by [PipDecodePolicy.decideStreamAction] for a sequential PiP video decoder.
 */
enum class PipStreamAction {
    /** Current rendered frame already satisfies targetUs (hold with zero decode work). */
    HOLD,
    /** Continue decoding sequentially forward from current codec state (zero flush/re-seek). */
    DECODE_FORWARD,
    /** Flush codec and seek extractor to previous sync keyframe before decoding to targetUs. */
    SEEK_AND_FLUSH
}

/**
 * Pure-Kotlin adaptive decoding policy for Picture-in-Picture (PiP) video overlays.
 *
 * Balances smooth live preview playback on Android 11+ devices (Low-End to High-End)
 * with frame-accurate offline export:
 * - Live preview streams PIP video sequentially via [PipVideoStreamDecoder] directly into
 *   GPU textures, reserving hardware decoder headroom for Main Video Preview so main
 *   playback never stalls or drops frames.
 * - Synchronous offline export ALWAYS uses exact frame decoding (`useKeyframeFastPath = false`)
 *   on original media at full resolution.
 * - Fallback retriever path adapts when stream decoding is unavailable.
 */
object PipDecodePolicy {

    /** Maximum simultaneous PIP video layers supported on screen without eviction thrash. */
    const val MAX_CONCURRENT_PIP_LAYERS: Int = 4

    const val SLOW_DECODE_THRESHOLD_MS: Long = 55L
    const val SCRUB_JUMP_BUCKETS: Long = 2L
    const val FAILURE_RETRY_COOLDOWN_MS: Long = 500L

    /**
     * Maximum forward gap (3.2s) where sequential forward decoding is preferred over
     * flushing and re-seeking to a keyframe. Covers typical 2–3s mobile H.264/HEVC GOPs
     * without inducing forward-lag flush/rewind loops.
     */
    const val DEFAULT_FORWARD_SEEK_THRESHOLD_US: Long = 3_200_000L

    /**
     * Hardware decoder instances reserved for Main Video Preview (Slot A + Slot B standby)
     * plus background proxy/thumbnail extraction before allocating HW decoders to PIP layers.
     */
    const val RESERVED_MAIN_HW_DECODERS: Int = 3

    const val MAX_CONSECUTIVE_ZERO_OUTPUT_PASSES: Int = 18
    const val STALL_RECOVERY_TIMEOUT_MS: Long = 650L

    val DEFAULT_PLAYBACK_PROFILE: PipPlaybackProfile = PipPlaybackProfile(
        maxConcurrentStreamDecoders = 3,
        maxHardwareStreamDecoders = 1,
        previewMaxDim = 640,
        maxStreamFps = 30,
        idleReleaseMs = 3_000L
    )

    /**
     * Resolves baseline device-adaptive PIP preview streaming limits from [DeviceProfile] and [Tier].
     *
     * Note: [PipPlaybackProfile.maxConcurrentStreamDecoders] governs the off-screen warm keep-alive
     * pool; active visible PIP layers on the current frame (up to [MAX_CONCURRENT_PIP_LAYERS]) are
     * protected from eviction by [resolveActiveMultiLayerBudget].
     */
    fun resolvePlaybackProfile(
        device: DeviceProfile,
        tier: Tier = DeviceCapabilityMatrix.resolve(device).tier
    ): PipPlaybackProfile = resolvePlaybackProfile(
        matrix = DeviceCapabilityMatrix.resolve(device),
        tierOverride = tier
    )

    fun resolvePlaybackProfile(
        matrix: DeviceCapabilityMatrix,
        tierOverride: Tier = matrix.tier
    ): PipPlaybackProfile {
        val maxHwDecoders = PreviewAdaptivePolicy.computeEffectiveMaxHwPipDecoders(
            matrix = matrix,
            tierOverride = tierOverride,
            reservedMainInstances = RESERVED_MAIN_HW_DECODERS
        )
        return when (tierOverride) {
            Tier.LOW -> PipPlaybackProfile(
                maxConcurrentStreamDecoders = 2,
                maxHardwareStreamDecoders = maxHwDecoders,
                previewMaxDim = 540,
                maxStreamFps = 30,
                idleReleaseMs = 2_000L
            )
            Tier.MID -> PipPlaybackProfile(
                maxConcurrentStreamDecoders = 3,
                maxHardwareStreamDecoders = maxHwDecoders,
                previewMaxDim = 640,
                maxStreamFps = 30,
                idleReleaseMs = 3_000L
            )
            Tier.HIGH -> PipPlaybackProfile(
                maxConcurrentStreamDecoders = 4,
                maxHardwareStreamDecoders = maxHwDecoders,
                previewMaxDim = 720,
                maxStreamFps = 60,
                idleReleaseMs = 4_000L
            )
        }
    }

    /**
     * Resolves the live, frame-adaptive multi-layer PIP budget given the device profile,
     * current [QualityGovernor] [Level], simultaneous active PIP count (1..4), and any runtime
     * hardware decoder cap lowered after real `ERROR_INSUFFICIENT_RESOURCE` / `ERROR_RECLAIMED`.
     */
    fun resolveActiveMultiLayerBudget(
        device: DeviceProfile,
        tier: Tier = DeviceCapabilityMatrix.resolve(device).tier,
        governorLevel: Level = Level.FULL,
        activePipCount: Int = 1,
        liveHwBudgetCap: Int = Int.MAX_VALUE
    ): PipMultiLayerBudget {
        val base = resolvePlaybackProfile(DeviceCapabilityMatrix.resolve(device), tier)
        val safeActive = activePipCount.coerceIn(1, MAX_CONCURRENT_PIP_LAYERS)

        // Never allow maxActiveStreamDecoders to drop below the active visible PIP count (up to 4).
        // This guarantees all 4 active PIP layers stay alive and visible without eviction storms.
        val maxActive = maxOf(base.maxConcurrentStreamDecoders, safeActive)
            .coerceAtMost(MAX_CONCURRENT_PIP_LAYERS)

        val maxOffscreenWarm = when (governorLevel) {
            Level.MINIMAL -> 0
            Level.REDUCED -> when (tier) {
                Tier.LOW -> 0
                Tier.MID -> 1
                Tier.HIGH -> 2
            }
            Level.FULL -> when (tier) {
                Tier.LOW -> 1
                Tier.MID -> 2
                Tier.HIGH -> 3
            }
        }

        // Hardware PIP admission respects static SoC headroom, live exhaustion signals, and thermal pressure.
        val thermalHwCap = when (governorLevel) {
            Level.FULL -> base.maxHardwareStreamDecoders
            Level.REDUCED -> base.maxHardwareStreamDecoders.coerceAtMost(if (tier == Tier.HIGH) 3 else 1)
            Level.MINIMAL -> if (tier == Tier.HIGH) base.maxHardwareStreamDecoders.coerceAtMost(2) else 0
        }
        val effectiveHwBudget = minOf(thermalHwCap, liveHwBudgetCap.coerceAtLeast(0))
            .coerceIn(0, MAX_CONCURRENT_PIP_LAYERS)

        // Cooperative SW concurrency cap prevents 4 SW codecs (12+ SIMD threads) from causing ANRs.
        val maxConcurrentSw = when (governorLevel) {
            Level.MINIMAL -> 1
            Level.REDUCED -> if (tier == Tier.HIGH) 2 else 1
            Level.FULL -> when (tier) {
                Tier.LOW -> 1
                Tier.MID -> 2
                Tier.HIGH -> if (safeActive >= 4) 2 else 3
            }
        }

        // Adaptive preview texture resolution scales down smoothly as simultaneous PIP layers increase
        // or thermal/memory pressure rises. Original media & offline export are NEVER affected.
        val baseDimForCount = when (tier) {
            Tier.LOW -> when {
                safeActive >= 3 -> 360
                safeActive == 2 -> 480
                else -> 540
            }
            Tier.MID -> when {
                safeActive >= 4 -> 480
                safeActive == 3 -> 540
                else -> 640
            }
            Tier.HIGH -> when {
                safeActive >= 3 -> 640
                else -> 720
            }
        }
        val previewMaxDim = when (governorLevel) {
            Level.FULL -> baseDimForCount
            Level.REDUCED -> when (tier) {
                Tier.LOW -> minOf(baseDimForCount, 360)
                Tier.MID -> minOf(baseDimForCount, 480)
                Tier.HIGH -> minOf(baseDimForCount, 540)
            }
            Level.MINIMAL -> when (tier) {
                Tier.LOW -> 320
                Tier.MID -> 360
                Tier.HIGH -> 480
            }
        }

        // Adaptive per-layer cadence (always uses minOf with governor pressure, never maxOf).
        val baseFpsForCount = when (tier) {
            Tier.LOW -> when {
                safeActive >= 4 -> 20
                safeActive == 3 -> 24
                else -> 24
            }
            Tier.MID -> when {
                safeActive >= 4 -> 24
                safeActive == 3 -> 24
                else -> 30
            }
            Tier.HIGH -> when {
                safeActive >= 3 -> 30
                else -> 60
            }
        }
        val governorFpsCap = when (governorLevel) {
            Level.FULL -> base.maxStreamFps
            Level.REDUCED -> when (tier) {
                Tier.LOW -> 15
                Tier.MID -> 20
                Tier.HIGH -> 24
            }
            Level.MINIMAL -> 12
        }
        val targetStreamFps = minOf(baseFpsForCount, governorFpsCap).coerceAtLeast(12)

        // Balanced SW slices ensure each turn completes at least 1 decoded frame without starving
        // sibling PIPs or saturating CPU cores.
        val swSliceBudgetMs = when {
            governorLevel == Level.MINIMAL -> 18L
            safeActive >= 3 || governorLevel != Level.FULL -> 20L
            else -> 24L
        }

        val idleReleaseMs = when (governorLevel) {
            Level.MINIMAL -> minOf(base.idleReleaseMs, 1_000L)
            Level.REDUCED -> minOf(base.idleReleaseMs, 1_500L)
            Level.FULL -> base.idleReleaseMs
        }

        return PipMultiLayerBudget(
            maxActiveStreamDecoders = maxActive,
            maxOffscreenWarmDecoders = maxOffscreenWarm,
            maxHardwareStreamDecoders = effectiveHwBudget,
            maxConcurrentSwDecodes = maxConcurrentSw,
            previewMaxDim = previewMaxDim,
            targetStreamFps = targetStreamFps,
            swSliceBudgetMs = swSliceBudgetMs,
            idleReleaseMs = idleReleaseMs
        )
    }

    /**
     * Decides whether a lightweight preview proxy should be generated in the background
     * (when playback is idle) for a PIP video layer.
     *
     * Always enabled on LOW/MID tiers, and enabled on HIGH tier when multiple PIPs are stacked,
     * source resolution exceeds 1080p (e.g. 4K), or hardware decoder exhaustion occurred.
     * Original media and final export quality remain untouched.
     */
    fun shouldAutoGenerateProxy(
        tier: Tier,
        totalVideoPipCount: Int,
        intrinsicWidth: Int = 0,
        intrinsicHeight: Int = 0,
        hwExhausted: Boolean = false
    ): Boolean {
        if (tier != Tier.HIGH) return true
        if (hwExhausted) return true
        if (totalVideoPipCount >= 2) return true
        val maxSide = maxOf(intrinsicWidth, intrinsicHeight)
        val minSide = minOf(intrinsicWidth, intrinsicHeight)
        return maxSide > 1920 || minSide > 1080
    }

    /**
     * Returns true when a PIP `SurfaceTexture.OnFrameAvailableListener` should request an
     * immediate GLSurfaceView render.
     *
     * During active playback, [FrameDriver] already drives vsync rendering continuously, so
     * suppressing redundant per-PIP `requestRender()` calls eliminates 120–240 duplicate GL
     * draw triggers per second while ALWAYS rendering the very first frame immediately.
     */
    fun shouldNotifyFrameReadyOnGl(
        isActivelyPlaying: Boolean,
        hasDisplayedFirstFrame: Boolean
    ): Boolean {
        return !isActivelyPlaying || !hasDisplayedFirstFrame
    }

    /**
     * Computes the `MediaFormat.KEY_OPERATING_RATE` hint for a hardware PIP decoder.
     *
     * Never throttles the hardware VPU below 30fps (setting operating rate to 15–20fps on
     * Qualcomm/MediaTek/Exynos Codec2 drivers artificially downclocks the VPU and adds 50–100ms
     * frame latency), while capping at 60fps so Main Video (`Short.MAX_VALUE`) keeps priority.
     */
    fun computeEffectiveHardwareOperatingRate(
        nativeVideoFps: Int,
        targetStreamFps: Int
    ): Int {
        val safeNative = nativeVideoFps.coerceIn(24, 60)
        val safeTarget = targetStreamFps.coerceIn(30, 60)
        return maxOf(safeNative, safeTarget).coerceIn(30, 60)
    }

    /**
     * Returns true when a forward-lag `SEEK_AND_FLUSH` should be suppressed in favor of
     * continuing sequential `DECODE_FORWARD`, preventing infinite same-GOP flush/rewind loops
     * when `SEEK_TO_PREVIOUS_SYNC` would jump backward to a keyframe earlier than the decoder's
     * current position.
     */
    fun shouldSuppressForwardLagSeek(
        targetUs: Long,
        currentDecoderPtsUs: Long,
        lastSeenSyncPtsUs: Long,
        estimatedGopUs: Long,
        noForwardSeekUntilUs: Long
    ): Boolean {
        if (currentDecoderPtsUs < 0L || targetUs <= currentDecoderPtsUs) return false
        if (noForwardSeekUntilUs > 0L && targetUs < noForwardSeekUntilUs) return true
        if (lastSeenSyncPtsUs >= 0L && estimatedGopUs > 0L && targetUs < lastSeenSyncPtsUs + estimatedGopUs) {
            return true
        }
        return false
    }

    /**
     * Computes the maximum acceptable forward catch-up delta before jumping to a keyframe seek
     * for a PIP stream. Thresholds remain wide enough (>= 2.2s) to avoid rewinding inside typical
     * mobile H.264/HEVC GOPs, while still allowing lagging SW streams to jump sooner than HW.
     */
    fun computeForwardSeekThresholdUs(
        isUsingHardwareCodec: Boolean,
        activePipCount: Int,
        governorLevel: Level
    ): Long {
        if (isUsingHardwareCodec && governorLevel == Level.FULL) {
            return DEFAULT_FORWARD_SEEK_THRESHOLD_US
        }
        return when {
            governorLevel == Level.MINIMAL || activePipCount >= 4 -> 2_200_000L
            activePipCount >= 3 || governorLevel == Level.REDUCED -> 2_600_000L
            else -> DEFAULT_FORWARD_SEEK_THRESHOLD_US
        }
    }

    /**
     * Decides whether a sequential PIP [PipVideoStreamDecoder] should hold the currently
     * displayed frame, decode sequentially forward, or flush & seek to a keyframe.
     *
     * Key invariants:
     * - Monotonic playback NEVER triggers redundant flush/seek or snaps backward to keyframes.
     * - End-of-stream tails hold the final valid frame without ping-pong re-seeks.
     * - Backward scrubs and large forward jumps (> [forwardSeekThresholdUs]) seek cleanly.
     */
    fun decideStreamAction(
        targetUs: Long,
        lastRenderedPtsUs: Long,
        currentDecoderPtsUs: Long,
        frameDurationUs: Long,
        outputEos: Boolean,
        lastVideoPtsUs: Long,
        forwardSeekThresholdUs: Long = DEFAULT_FORWARD_SEEK_THRESHOLD_US
    ): PipStreamAction {
        val safeFrameUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
        val halfFrameUs = (safeFrameUs / 2L).coerceAtLeast(8_000L)
        val backwardSeekTolUs = maxOf(safeFrameUs * 3L, 120_000L)

        // 1. Confirmed clip tail: hold final frame when target stays at/after clip end.
        if (lastRenderedPtsUs >= 0L && outputEos) {
            val tailPtsUs = if (lastVideoPtsUs >= 0L) maxOf(lastVideoPtsUs, lastRenderedPtsUs) else lastRenderedPtsUs
            if (targetUs >= tailPtsUs - safeFrameUs) {
                return PipStreamAction.HOLD
            }
            return PipStreamAction.SEEK_AND_FLUSH
        }

        // 2. Current rendered frame already covers targetUs within +/- half-frame nearest-vsync window.
        // Starting decode at +halfFrameUs (instead of +0.75*frameDur) lets frames land right on vsync.
        if (lastRenderedPtsUs >= 0L) {
            val deltaFromRenderedUs = targetUs - lastRenderedPtsUs
            if (deltaFromRenderedUs >= -backwardSeekTolUs && deltaFromRenderedUs < halfFrameUs) {
                return PipStreamAction.HOLD
            }
            if (deltaFromRenderedUs < -backwardSeekTolUs) {
                return PipStreamAction.SEEK_AND_FLUSH
            }
        }

        // 3. Cold start (no decoded frame yet): seek cleanly to target GOP.
        if (currentDecoderPtsUs < 0L) {
            return PipStreamAction.SEEK_AND_FLUSH
        }

        // 4. Backward relative to decoder's current PTS beyond small B-frame/jitter tolerance.
        val deltaFromDecoderUs = targetUs - currentDecoderPtsUs
        if (deltaFromDecoderUs < -backwardSeekTolUs) {
            return PipStreamAction.SEEK_AND_FLUSH
        }

        // 5. Large forward jump (scrub/timeline tap): jump directly via keyframe seek.
        if (deltaFromDecoderUs > forwardSeekThresholdUs) {
            return PipStreamAction.SEEK_AND_FLUSH
        }

        // 6. Continuous forward playback: decode next frame(s) sequentially without flushing.
        return PipStreamAction.DECODE_FORWARD
    }

    /**
     * Returns true when a streaming decoder has made zero output progress for long enough
     * to indicate a wedged codec instance that should be recovered/demoted to software decode.
     */
    fun isStreamStalled(
        consecutiveZeroOutputPasses: Int,
        elapsedWithoutFrameMs: Long
    ): Boolean {
        return consecutiveZeroOutputPasses >= MAX_CONSECUTIVE_ZERO_OUTPUT_PASSES &&
            elapsedWithoutFrameMs >= STALL_RECOVERY_TIMEOUT_MS
    }

    /**
     * Codec- and cold-start-aware stall check using active decode time (excluding time spent
     * cooperatively waiting in line on [CooperativeSwDecodeGate]). Prevents Low-End software
     * PIP cold starts from falsely failing and degrading to slow MediaMetadataRetriever fallback.
     */
    fun isStreamStalledForCodec(
        consecutiveZeroOutputPasses: Int,
        activeNoOutputMs: Long,
        isUsingHardwareCodec: Boolean,
        hasDisplayedFrame: Boolean
    ): Boolean {
        if (isUsingHardwareCodec) {
            return isStreamStalled(consecutiveZeroOutputPasses, activeNoOutputMs)
        }
        return if (!hasDisplayedFrame) {
            consecutiveZeroOutputPasses >= 45 && activeNoOutputMs >= 1_800L
        } else {
            consecutiveZeroOutputPasses >= 28 && activeNoOutputMs >= 1_100L
        }
    }

    /**
     * Decides whether a PIP stream decoder should freeze instantaneously when playback pauses
     * at [targetSourceUs] instead of continuing to decode/present frames after Pause.
     *
     * Returns true when an exact (non-scrub-keyframe) frame is already displayed within 2 frames
     * of [targetSourceUs], at/past [targetSourceUs], or at clip end — guaranteeing zero late-stopping PIPs.
     * Returns false only when the PIP is blank (cold start), scrub-keyframe-only, or visibly lagging
     * far behind [targetSourceUs] (in which case it converges silently without intermediate renders).
     */
    fun shouldFreezeImmediatelyOnPause(
        lastRenderedPtsUs: Long,
        targetSourceUs: Long,
        frameDurationUs: Long,
        outputEos: Boolean,
        mediaDurationUs: Long = -1L,
        lastRenderWasScrubKeyframeOnly: Boolean = false
    ): Boolean {
        if (lastRenderedPtsUs < 0L || lastRenderWasScrubKeyframeOnly) return false
        val safeFrameUs = frameDurationUs.coerceIn(16_000L, 120_000L)
        if (outputEos && targetSourceUs >= lastRenderedPtsUs - safeFrameUs) return true
        if (mediaDurationUs > 0L &&
            targetSourceUs >= mediaDurationUs - safeFrameUs * 2L &&
            lastRenderedPtsUs >= mediaDurationUs - maxOf(safeFrameUs * 4L, 200_000L)
        ) {
            return true
        }
        val lagTolUs = maxOf(safeFrameUs * 2L, 85_000L)
        return lastRenderedPtsUs >= targetSourceUs - lagTolUs
    }

    /**
     * Decides whether updating a PIP decoder's requested timestamp should bump [requestGeneration]
     * and preempt an in-flight decode pass.
     *
     * CRITICAL: Monotonic forward playback advances within [forwardSeekThresholdUs] NEVER preempt,
     * eliminating the Low-End frame-drop livelock spiral where >160ms vsync hiccups previously
     * caused PIP decoders to cancel themselves before ever presenting a frame.
     */
    fun shouldPreemptOnTargetUpdate(
        prevTargetUs: Long,
        newTargetUs: Long,
        frameDurationUs: Long,
        forwardSeekThresholdUs: Long,
        isScrubbing: Boolean
    ): Boolean {
        if (prevTargetUs < 0L || newTargetUs == prevTargetUs) return false
        val safeFrameUs = frameDurationUs.coerceIn(16_000L, 120_000L)
        if (isScrubbing) {
            return abs(newTargetUs - prevTargetUs) > maxOf(safeFrameUs * 4L, 160_000L)
        }
        val backwardTolUs = maxOf(safeFrameUs * 2L, 80_000L)
        if (newTargetUs < prevTargetUs - backwardTolUs) return true
        if (newTargetUs - prevTargetUs > forwardSeekThresholdUs) return true
        return false
    }

    /**
     * Governs whether an intermediate (not-yet-at-target) decoded frame held in `pendingOutIdx`
     * at the end of a bounded decode slice should be presented to the SurfaceTexture.
     *
     * - While paused: NEVER present intermediate catch-up frames (eliminates slow-motion post-pause
     *   stepping; only the single final converged target frame is ever presented).
     * - During playback: Always present cold-start first frames and EOS tails so no PIP stays blank;
     *   otherwise enforce SurfaceTexture BufferQueue backpressure ([pendingUnconsumedFrames] < 2).
     */
    fun shouldPresentIntermediatePipFrame(
        isPaused: Boolean,
        isColdStart: Boolean,
        isOutputEos: Boolean,
        pendingUnconsumedFrames: Int,
        pendingPtsUs: Long,
        lastRenderedPtsUs: Long
    ): Boolean {
        if (isPaused) {
            return isColdStart && isOutputEos
        }
        if (isColdStart || isOutputEos) return true
        if (pendingUnconsumedFrames >= 2) return false
        return pendingPtsUs > lastRenderedPtsUs
    }

    /**
     * Prevents destructive mid-playback decoder teardown when a background proxy finishes encoding.
     * Allows immediate swap when paused/scrubbing, before first frame, or when a software decoder
     * is struggling with >=1080p original media.
     */
    fun shouldHotSwapToProxyNow(
        isActivelyPlaying: Boolean,
        hasDisplayedFrame: Boolean,
        isUsingHardwareCodec: Boolean,
        currentWidth: Int,
        currentHeight: Int
    ): Boolean {
        if (!isActivelyPlaying || !hasDisplayedFrame) return true
        if (!isUsingHardwareCodec && maxOf(currentWidth, currentHeight) >= 1080) return true
        return false
    }

    /**
     * Decides whether an upcoming PIP entering within [lookaheadUs] should be pre-opened
     * off-screen during playback so its first frame is ready on frame 0 without cold-start pop-in.
     */
    fun shouldLookaheadWarmPip(
        timelineUs: Long,
        pipStartUs: Long,
        pipEndUs: Long,
        lookaheadUs: Long,
        activeStreamCount: Int,
        maxTotalStreams: Int
    ): Boolean {
        if (pipEndUs <= pipStartUs || lookaheadUs <= 0L) return false
        if (activeStreamCount >= maxTotalStreams) return false
        val timeUntilStartUs = pipStartUs - timelineUs
        return timeUntilStartUs in 1L..lookaheadUs
    }

    /**
     * Computes a short cooperative duty-cycle breathing cooldown (in ms) after a software
     * MediaCodec decode slice during active playback.
     *
     * On Android 11+, `c2.android.*` runs out-of-process inside `media.swcodec` at standard OS
     * priority — lowering the Java worker thread priority does not throttle `media.swcodec`'s
     * native SIMD pool. Without an inter-slice breathing pause, 1–4 un-proxied 1080p/4K SW PIPs
     * saturate 100% CPU continuously and freeze the Compose Main Thread, HWUI RenderThread,
     * Main Video GL Thread, and Audio.
     *
     * Cold starts (first frame), paused exact-seek convergence, and scrubbing return 0ms so
     * initial appearance and seek responsiveness stay instantaneous.
     */
    fun computeSwInterSliceCooldownMs(
        sliceElapsedMs: Long,
        activePipCount: Int,
        isHighResUnproxied: Boolean,
        isColdStart: Boolean,
        isPaused: Boolean,
        isScrubbing: Boolean,
        governorLevel: Level = Level.FULL
    ): Long {
        if (isColdStart || isPaused || isScrubbing) return 0L
        val safeActive = activePipCount.coerceIn(1, MAX_CONCURRENT_PIP_LAYERS)
        var cooldown = if (isHighResUnproxied) {
            when {
                safeActive >= 3 -> 14L
                safeActive == 2 -> 10L
                else -> 6L
            }
        } else {
            when {
                safeActive >= 4 -> 8L
                safeActive == 3 -> 6L
                safeActive == 2 -> 4L
                else -> 2L
            }
        }
        when (governorLevel) {
            Level.MINIMAL -> cooldown += 4L
            Level.REDUCED -> cooldown += 2L
            Level.FULL -> Unit
        }
        if (sliceElapsedMs >= 16L) {
            cooldown = maxOf(cooldown, (sliceElapsedMs / 3L).coerceAtMost(14L))
        }
        return cooldown.coerceIn(0L, 16L)
    }

    /**
     * Resolves the effective concurrent software MediaCodec permit count for [CooperativeSwDecodeGate].
     *
     * Drops concurrency to 1 whenever any active un-proxied >=1080p PIP is decoding in SW (or on
     * LOW/MID devices with 2+ active PIPs), preventing multiple simultaneous `media.swcodec` SIMD
     * thread pools from freezing the entire Editor UI and Preview.
     */
    fun resolveEffectiveSwConcurrency(
        baseMaxConcurrentSw: Int,
        hasHighResUnproxiedSwPip: Boolean,
        activePipCount: Int,
        tier: Tier
    ): Int {
        if (hasHighResUnproxiedSwPip) return 1
        if (tier == Tier.LOW) return 1
        if (tier == Tier.MID && activePipCount >= 2) return 1
        return baseMaxConcurrentSw.coerceAtLeast(1)
    }

    /**
     * Returns true only when [newTargetUs] actually requires waking the PIP decoder worker thread.
     *
     * Suppresses redundant 60Hz `LockSupport.unpark()` wakeups while [newTargetUs] remains strictly
     * inside the `PipStreamAction.HOLD` window of [lastRenderedPtsUs], cutting worker context
     * switching by 50–75% across 4 concurrent PIP layers without ever delaying cold starts,
     * scrubs, pauses, or frame advances.
     */
    fun shouldWakeWorkerForTarget(
        prevTargetUs: Long,
        newTargetUs: Long,
        lastRenderedPtsUs: Long,
        effectiveFrameDurUs: Long,
        isScrubbing: Boolean,
        isPaused: Boolean,
        lastRenderWasScrubKeyframeOnly: Boolean
    ): Boolean {
        if (lastRenderedPtsUs < 0L || isScrubbing || isPaused || lastRenderWasScrubKeyframeOnly || prevTargetUs < 0L) {
            return true
        }
        if (newTargetUs == prevTargetUs) return false
        val safeFrameUs = if (effectiveFrameDurUs > 0L) effectiveFrameDurUs else 33_333L
        val halfFrameUs = (safeFrameUs / 2L).coerceAtLeast(8_000L)
        val backwardSeekTolUs = maxOf(safeFrameUs * 3L, 120_000L)
        val deltaFromRenderedUs = newTargetUs - lastRenderedPtsUs
        if (deltaFromRenderedUs >= -backwardSeekTolUs && deltaFromRenderedUs < halfFrameUs) {
            return false
        }
        return true
    }

    /**
     * Resolution- and pixel-rate-aware hardware VPU admission gate for secondary PIP decoders.
     *
     * Prevents multiple raw 4K/1080p60 PIP layers from over-subscribing the SoC VPU macroblock
     * bandwidth shared with Main Clip (`FrameSource`), while allowing lightweight 640px proxies
     * to run in hardware smoothly.
     */
    fun canAdmitHardwarePipDecoder(
        activeHwPipCount: Int,
        maxHardwareStreamDecoders: Int,
        activeHwPixelsPerSec: Long,
        candidateWidth: Int,
        candidateHeight: Int,
        candidateFps: Int,
        isUsingProxy: Boolean,
        tier: Tier,
        vpuBudgetPpsOverride: Long = 0L
    ): Boolean {
        if (maxHardwareStreamDecoders <= 0 || activeHwPipCount >= maxHardwareStreamDecoders) return false
        val safeW = if (candidateWidth > 0) candidateWidth else 640
        val safeH = if (candidateHeight > 0) candidateHeight else 360
        val safeFps = candidateFps.coerceIn(15, 60)
        val candidatePps = safeW.toLong() * safeH.toLong() * safeFps.toLong()
        val vpuBudgetPps = if (vpuBudgetPpsOverride > 0L) {
            vpuBudgetPpsOverride
        } else {
            when (tier) {
                Tier.LOW -> 35_000_000L
                Tier.MID -> 80_000_000L
                Tier.HIGH -> 190_000_000L
            }
        }
        val currentPps = activeHwPixelsPerSec.coerceAtLeast(0L)
        if (isUsingProxy) {
            return currentPps + candidatePps <= vpuBudgetPps * 2L
        }
        if (currentPps + candidatePps <= vpuBudgetPps) return true
        // Allow at least 1 un-proxied 4K30/1080p60 HW PIP on HIGH-tier devices when no other HW PIP is active.
        return activeHwPipCount == 0 && tier == Tier.HIGH && vpuBudgetPps >= 150_000_000L && candidatePps <= 260_000_000L
    }

    /**
     * Returns true when an inactive off-screen PIP decoder should release its MediaCodec
     * while preserving its last blitted GL texture.
     */
    fun shouldReclaimIdleStream(
        lastAccessMs: Long,
        nowMs: Long,
        idleReleaseMs: Long
    ): Boolean {
        if (lastAccessMs <= 0L || idleReleaseMs <= 0L) return false
        return (nowMs - lastAccessMs) >= idleReleaseMs
    }

    /**
     * Computes even, aspect-ratio-preserving preview texture dimensions for a PIP video layer.
     * Never stretches, squashes, or exceeds [maxDimCap] or [maxGlTextureSize].
     */
    fun computeAdaptivePreviewDims(
        intrinsicWidth: Int,
        intrinsicHeight: Int,
        maxDimCap: Int,
        maxGlTextureSize: Int = 2048
    ): Pair<Int, Int> {
        val inW = if (intrinsicWidth > 0) intrinsicWidth else 640
        val inH = if (intrinsicHeight > 0) intrinsicHeight else 360
        val maxDim = maxDimCap.coerceIn(320, maxGlTextureSize.coerceAtLeast(320))
        val cappedMax = minOf(maxOf(inW, inH), maxDim)
        val rawW: Int
        val rawH: Int
        if (inW >= inH) {
            rawW = cappedMax
            rawH = ((cappedMax.toLong() * inH.toLong()) / inW.toLong()).toInt().coerceAtLeast(16)
        } else {
            rawH = cappedMax
            rawW = ((cappedMax.toLong() * inW.toLong()) / inH.toLong()).toInt().coerceAtLeast(16)
        }
        return Pair(((rawW / 2) * 2).coerceAtLeast(16), ((rawH / 2) * 2).coerceAtLeast(16))
    }

    /**
     * Returns true when `MediaMetadataRetriever.OPTION_CLOSEST_SYNC` should be preferred
     * over `OPTION_CLOSEST` for responsiveness on the retriever fallback path.
     */
    fun shouldUseKeyframeFastPath(
        isSynchronousExport: Boolean,
        hasReadyProxy: Boolean,
        lastBucket: Long,
        targetBucket: Long,
        lastDecodeDurationMs: Long
    ): Boolean {
        if (isSynchronousExport) return false
        if (hasReadyProxy) return false
        if (lastBucket >= 0L && abs(targetBucket - lastBucket) > SCRUB_JUMP_BUCKETS) {
            return true
        }
        return lastDecodeDurationMs >= SLOW_DECODE_THRESHOLD_MS
    }

    /**
     * Guards against infinite 60fps retry loops when a PiP video file is missing or corrupt.
     */
    fun shouldSkipFailedBucket(
        failedBucket: Long,
        targetBucket: Long,
        lastFailedAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (failedBucket != targetBucket) return false
        return (nowMs - lastFailedAtMs) in 0L until FAILURE_RETRY_COOLDOWN_MS
    }
}
