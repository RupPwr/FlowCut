package com.flowcut.app.engine

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import com.flowcut.app.engine.perf.TierPolicy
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
 * - Synchronous offline export ALWAYS uses exact frame decoding (`useKeyframeFastPath = false`).
 * - Fallback retriever path adapts when stream decoding is unavailable.
 */
object PipDecodePolicy {

    const val SLOW_DECODE_THRESHOLD_MS: Long = 55L
    const val SCRUB_JUMP_BUCKETS: Long = 2L
    const val FAILURE_RETRY_COOLDOWN_MS: Long = 500L

    /**
     * Maximum forward gap (2.5s) where sequential forward decoding is preferred over
     * flushing and re-seeking to a keyframe. Covers normal 1x–4x playback and short jumps
     * without inducing GOP re-seek stalls.
     */
    const val DEFAULT_FORWARD_SEEK_THRESHOLD_US: Long = 2_500_000L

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
     * Resolves device-adaptive PIP preview streaming limits from [DeviceProfile] and [Tier].
     *
     * Low-End devices prioritize Main Video Preview stability by keeping PIP on sequential
     * software MediaCodec (`maxHardwareStreamDecoders = 0`) unless ample HW instances exist,
     * while Mid/High devices leverage spare HW decoder headroom with automatic SW overflow.
     */
    fun resolvePlaybackProfile(
        device: DeviceProfile,
        tier: Tier = TierPolicy.tier(device)
    ): PipPlaybackProfile {
        val hwInstances = device.hwAvcDecInstances.coerceAtLeast(1)
        val spareHw = (hwInstances - RESERVED_MAIN_HW_DECODERS).coerceAtLeast(0)
        return when (tier) {
            Tier.LOW -> PipPlaybackProfile(
                maxConcurrentStreamDecoders = 2,
                maxHardwareStreamDecoders = if (hwInstances >= 5) 1 else 0,
                previewMaxDim = 540,
                maxStreamFps = 30,
                idleReleaseMs = 2_000L
            )
            Tier.MID -> PipPlaybackProfile(
                maxConcurrentStreamDecoders = 3,
                maxHardwareStreamDecoders = spareHw.coerceIn(0, 2),
                previewMaxDim = 640,
                maxStreamFps = 30,
                idleReleaseMs = 3_000L
            )
            Tier.HIGH -> PipPlaybackProfile(
                maxConcurrentStreamDecoders = 4,
                maxHardwareStreamDecoders = spareHw.coerceIn(0, 4),
                previewMaxDim = 720,
                maxStreamFps = 60,
                idleReleaseMs = 4_000L
            )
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

        // 2. Current rendered frame already covers targetUs (normal hold between video frames
        // or paused on exact frame, plus tolerance for slightly-ahead VFR/24fps/30fps frames).
        if (lastRenderedPtsUs >= 0L) {
            val deltaFromRenderedUs = targetUs - lastRenderedPtsUs
            if (deltaFromRenderedUs >= -backwardSeekTolUs && deltaFromRenderedUs < safeFrameUs - (halfFrameUs / 2L)) {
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
