package com.flowcut.app.engine

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.flowcut.app.BuildConfig
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.engine.perf.CodecStallException
import com.flowcut.app.engine.perf.CodecWatchdog
import com.flowcut.app.engine.perf.PreviewEventLog
import com.flowcut.app.engine.perf.PreviewEventType
import com.flowcut.app.engine.perf.ResourceTracker
import com.flowcut.app.model.Clip
import com.flowcut.app.storage.StillClipMediaDecoder
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * FrameSource (Section 19.6 & 19.7):
 * Low-latency hardware decoder wrapper with async cleanup, API 30 flags, and flush reuse.
 */
class FrameSource(
    clip: Clip,
    private val surfaceTexture: SurfaceTexture
) {
    companion object {
        /** Active device profile routed through [com.flowcut.app.engine.perf.DeviceCapabilityStore]. */
        @Deprecated(
            message = "Read from DeviceCapabilityStore.currentProfileOrNull() / DeviceCapabilityStore.currentMatrix()",
            replaceWith = ReplaceWith(
                "com.flowcut.app.engine.perf.DeviceCapabilityStore.currentProfileOrNull()"
            )
        )
        var activeDeviceProfile: com.flowcut.app.engine.perf.DeviceProfile?
            get() = com.flowcut.app.engine.perf.DeviceCapabilityStore.currentProfileOrNull()
            set(value) {
                if (value != null) {
                    com.flowcut.app.engine.perf.DeviceCapabilityStore.updateProfile(value)
                } else {
                    com.flowcut.app.engine.perf.DeviceCapabilityStore.resetToDefault()
                }
            }

        private val releaseExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "FlowCut-CodecRelease").apply { isDaemon = true }
        }

        private fun isMainThread(): Boolean = try {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() == main
        } catch (_: Throwable) {
            false
        }

        internal fun mapExtractorFlagsToCodecFlags(extractorFlags: Int): Int {
            var codecFlags = 0
            if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            }
            if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
            }
            return codecFlags
        }

        /**
         * Pure frame selection decision function.
         * Principle: The frame shown must be the newest decoded frame whose pts <= playhead local time
         * (with tolerance up to half a frame); a previous frame may only be reused while it is still that newest frame.
         * Never skip a newer eligible frame that is already decoded/available.
         */
        fun shouldReusePreviousFrame(
            lastRenderedPtsUs: Long,
            localUs: Long,
            frameDurationUs: Long,
            mode: PlayMode
        ): Boolean {
            if (lastRenderedPtsUs < 0L) return false
            if (mode != PlayMode.PLAYING) {
                // Non-playing modes (PAUSED, SCRUBBING, FLINGING) preserve exact legacy window
                return lastRenderedPtsUs in (localUs - 25_000L)..(localUs + 45_000L)
            }
            val safeDurationUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
            val toleranceUs = safeDurationUs / 4L
            val minReuseUs = lastRenderedPtsUs - toleranceUs
            val maxReuseUs = lastRenderedPtsUs + safeDurationUs - toleranceUs
            return localUs in minReuseUs until maxReuseUs
        }

        /**
         * Bounded decode deadline per onDrawFrame call.
         * During active 60fps playback, keep decoder work strictly inside a 7ms slice
         * so total GL frame time (decode + updateTexImage + base/overlay shader passes + swap)
         * comfortably fits inside the 16.67ms 60fps vsync budget without dropping to 30fps.
         */
        internal fun decodeForwardDeadlineNs(mode: PlayMode): Long {
            return if (mode == PlayMode.PLAYING) 7_000_000L else 12_000_000L
        }

        /**
         * Dynamic forward-decode budget: preserves the strict 7ms 60fps slice during
         * steady-state playback, while granting a bounded 20ms burst slice only while
         * actively catching up from a seek/fast-scrub so the decoder outruns the live
         * playback clock and locks onto the target frame immediately.
         */
        internal fun decodeForwardBudgetNs(mode: PlayMode, isCatchingUp: Boolean): Long {
            return if (isCatchingUp) 20_000_000L else decodeForwardDeadlineNs(mode)
        }

        /**
         * True when a newly initialized/recovered decoder in prewarmStage == 2 is stale
         * relative to [targetUs] (for example after fast scrubbing or playback advancing
         * across a GOP boundary) and must flush & re-seek instead of linearly decoding
         * hundreds/thousands of frames while showing a black screen.
         */
        internal fun shouldReseekDuringPrewarm(
            targetUs: Long,
            currentPtsUs: Long,
            lastSeekTargetUs: Long,
            prewarmSyncUs: Long,
            syncFramePtsUs: Long?,
            frameDurationUs: Long,
            keyframeIntervalUs: Long
        ): Boolean {
            val backwardTolUs = maxOf(frameDurationUs, 40_000L)
            if (currentPtsUs != -1L && targetUs < currentPtsUs - backwardTolUs) {
                return true
            }
            if (prewarmSyncUs != -1L && targetUs < prewarmSyncUs - backwardTolUs) {
                return true
            }
            val basePtsUs = maxOf(currentPtsUs, prewarmSyncUs)
            if (basePtsUs == -1L) return false

            if (syncFramePtsUs != null) {
                return syncFramePtsUs > basePtsUs + 50_000L
            }
            if (lastSeekTargetUs != -1L && targetUs > lastSeekTargetUs + 1_000_000L) {
                val forwardGapUs = if (keyframeIntervalUs > 0L) {
                    keyframeIntervalUs.coerceIn(1_500_000L, 4_000_000L)
                } else {
                    2_000_000L
                }
                if (targetUs - basePtsUs > forwardGapUs) {
                    return true
                }
            }
            return false
        }

        /**
         * True when PLAY mode can continue decoding forward from its current GOP position
         * without calling dec.flush(). Prevents redundant flush-and-rewind when transitioning
         * immediately from fast-scrub keyframe preview into playback within the same GOP,
         * while allowing a fast jump whenever [localUs] has crossed into a newer GOP.
         */
        internal fun shouldContinueSameGopDuringPlay(
            localUs: Long,
            currentPtsUs: Long,
            lastSeekTargetUs: Long,
            lastFastSeekKeyframeUs: Long,
            isCatchingUpFromSeek: Boolean,
            outputEos: Boolean,
            inputEos: Boolean,
            syncFramePtsUs: Long?,
            keyframeIntervalUs: Long
        ): Boolean {
            if (outputEos || inputEos) return false
            val baseUs = when {
                currentPtsUs != -1L -> currentPtsUs
                isCatchingUpFromSeek -> lastSeekTargetUs
                else -> -1L
            }
            if (baseUs == -1L || localUs < baseUs - 50_000L) return false

            if (syncFramePtsUs != null) {
                // If a closer keyframe exists ahead of our current decoder PTS, jump to it
                // instead of decoding through the remainder of the previous GOP.
                return syncFramePtsUs <= baseUs + 50_000L
            }

            if (isCatchingUpFromSeek) {
                val maxNoIdxGapUs = if (keyframeIntervalUs > 0L) {
                    maxOf(keyframeIntervalUs, 2_000_000L).coerceAtMost(6_000_000L)
                } else {
                    3_000_000L
                }
                return (localUs - baseUs <= maxNoIdxGapUs) ||
                    (lastSeekTargetUs != -1L && localUs <= lastSeekTargetUs + 400_000L)
            }

            if (lastFastSeekKeyframeUs != -1L && keyframeIntervalUs > 0L &&
                currentPtsUs >= lastFastSeekKeyframeUs - 50_000L &&
                localUs - lastFastSeekKeyframeUs < keyframeIntervalUs - 50_000L
            ) {
                return true
            }
            return false
        }

        /**
         * True when no frame has been latched to the SurfaceTexture yet ([lastRenderedPtsUs] == -1L)
         * and a decoded intermediate frame is available at slice deadline. Rendering it immediately
         * prevents a black screen while catch-up continues to the exact target frame.
         */
        internal fun shouldRenderFallbackFrameToPreventBlackScreen(
            lastRenderedPtsUs: Long,
            hasPendingFrame: Boolean
        ): Boolean {
            return hasPendingFrame && lastRenderedPtsUs == -1L
        }

        /**
         * True when playback is advancing monotonically and the decoder already rendered
         * a frame slightly ahead of [localUs] (common on 24fps, 30fps, or VFR videos on
         * 60Hz displays). Holding that frame prevents spurious backward flush/seek loops
         * and frame jitter.
         */
        internal fun shouldHoldSlightlyAheadFrameDuringPlay(
            lastRenderedPtsUs: Long,
            localUs: Long,
            lastRenderedLocalUs: Long,
            frameDurationUs: Long
        ): Boolean {
            if (lastRenderedPtsUs < 0L || lastRenderedLocalUs < 0L) return false
            if (localUs < lastRenderedLocalUs) return false
            val aheadUs = lastRenderedPtsUs - localUs
            if (aheadUs <= 0L) return false
            val safeDurationUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
            val maxHoldAheadUs = maxOf(safeDurationUs * 3L, 150_000L)
            return aheadUs <= maxHoldAheadUs
        }

        /**
         * True when the decoder is already displaying the final playable video frame of the clip
         * and [localUs] is at or beyond that final frame. Latching this state prevents trim-handle
         * hold ping-pong loops (flush -> rewind to keyframe -> forward decode -> EOS -> repeat),
         * including very short / single-frame clips (where [lastVideoPtsUs] == 0L) and containers
         * whose audio/container duration exceeds the final video frame PTS.
         */
        internal fun isAtConfirmedClipTail(
            localUs: Long,
            lastRenderedPtsUs: Long,
            lastVideoPtsUs: Long,
            clipDurationUs: Long,
            frameDurationUs: Long,
            outputEos: Boolean
        ): Boolean {
            if (lastRenderedPtsUs < 0L) return false
            val safeFrameUs = if (frameDurationUs > 0L) frameDurationUs else 33_333L
            val tailToleranceUs = maxOf(safeFrameUs * 3L, 120_000L)
            if (outputEos && localUs >= lastRenderedPtsUs - safeFrameUs) {
                if (lastVideoPtsUs >= 0L) {
                    return lastRenderedPtsUs >= lastVideoPtsUs - safeFrameUs &&
                        localUs >= lastVideoPtsUs - safeFrameUs
                }
                return true
            }
            if (lastVideoPtsUs >= 0L &&
                lastRenderedPtsUs >= lastVideoPtsUs - safeFrameUs &&
                localUs >= lastVideoPtsUs - safeFrameUs
            ) {
                return true
            }
            if (outputEos && clipDurationUs > 0L &&
                lastRenderedPtsUs >= clipDurationUs - tailToleranceUs &&
                localUs >= lastRenderedPtsUs - safeFrameUs
            ) {
                return true
            }
            return false
        }

        /**
         * Classifies whether a decoder failure should immediately promote a [FrameSource] instance
         * from its hardware decoder to the clean software decoder (`c2.android.*` / `OMX.google.*`).
         */
        internal fun shouldPromoteToSoftwareForException(cause: Throwable?): Boolean {
            if (cause == null) return false
            if (cause is CodecStallException) return true
            if (cause is MediaCodec.CodecException) {
                val code = cause.errorCode
                if (code == MediaCodec.CodecException.ERROR_RECLAIMED ||
                    code == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE
                ) {
                    return true
                }
                return cause.isRecoverable || cause.isTransient || !cause.isRecoverable
            }
            return false
        }

        internal fun isSoftwareCodecName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            return name.startsWith("c2.android.", ignoreCase = true) ||
                name.startsWith("OMX.google.", ignoreCase = true)
        }
    }

    var slot: Int = -1

    init {
        PreviewEventLog.log(PreviewEventType.FRAMESOURCE_CREATE, slot = slot, clipId = clip.id)
    }

    var clip: Clip = clip
        set(value) {
            val oldPath = field.path
            val oldDurationMs = field.durationMs   // save BEFORE field = value
            field = value
            val clipDurUs = value.durationMs * 1000L
            if (oldPath != value.path) {
                // New clip file: reset all stale state so the replaced clip starts fresh
                mediaDurationUs = -1L
                cachedKeyframes = null
                keyframesLoaded = false
                cachedFrameDurationUs = -1L
                keyframeIntervalUs = -1L
                acceptedTargetUs = -1L
                lastRenderedPtsUs = -1L
                lastFastSeekKeyframeUs = -1L
                extractorRewoundSinceDecode = false
                lastVideoPtsUs = -1L
                lastRenderedLocalUs = -1L
                lastKeyframePtsUs = -1L
                lastSeekTargetUs = -1L
                prewarmSeekSyncUs = -1L
                directStillUploaded = false
                exportFirstFrameReported = false
                isAccuratePausedFrameLatched = false
                outputEos = false
                inputEos = false
                seekState = SeekState()
                seekConsecutiveNoProgress = 0
                lastSeekAttemptPtsUs = -1L
                lastCatchUpProgressPtsUs = -1L
                lastCatchUpProgressMs = 0L
                consecutiveZeroOutputCalls = 0
                lastScrubTargetUs = -1L
                lastScrubDirection = 0
                didAttemptNoProgressRecovery = false
                forceSoftwareDecoder = false
                isSoftwareDecoderActive = false
                pendingWatchdogSwPromotion = false
                inActiveDecodeCall = false
                lastActivePlayCallMs = 0L
                previewDecodeWatchdog.reset()
            } else {
                // Same file — duration may have changed (handle drag / trim extend)
                if (value.durationMs != oldDurationMs) {
                    // Allow new targets beyond the old clip boundary without wiping active
                    // decoder/EOS state: clearing inputEos/outputEos without dec.flush()
                    // desynchronizes Kotlin state from the native MediaCodec EOS state,
                    // and wiping lastFastSeekKeyframeUs/seekState causes a 60Hz flush storm.
                    acceptedTargetUs = -1L
                    isAccuratePausedFrameLatched = false
                    seekConsecutiveNoProgress = 0
                    didAttemptNoProgressRecovery = false
                }
            }
        }

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private val surfaceLock = Any()
    @Volatile private var directStillUploaded = false
    private var exportFirstFrameReported = false
    private val isDirectStillSource: Boolean
        get() = StillClipMediaDecoder.isDirectStillClipPath(clip.path)
    private val reusableBufferInfo: MediaCodec.BufferInfo = MediaCodec.BufferInfo()
    private var isPrepared = false
    private var inputEos = false
    private var outputEos = false
    @Volatile var currentPtsUs: Long = -1L
        private set
    @Volatile var lastRenderedPtsUs: Long = -1L
        private set
    @Volatile private var fastTargetUs: Long = -1L
    @Volatile private var fastRun = false
    private var fastThread: Thread? = null
    @Volatile private var fastStampNs: Long = 0L
    private var lastHopKfUs: Long = -1L
    private var lastFastSeekKeyframeUs: Long = -1L
    private var extractorRewoundSinceDecode: Boolean = false
    private var lastVideoPtsUs: Long = -1L
    var isWaitingForFrame: Boolean = false
    var onSeekAcceptedLastFrame: (() -> Unit)? = null
    val lastDecodedPtsUs: Long get() = if (lastRenderedPtsUs != -1L) lastRenderedPtsUs else currentPtsUs
    val currentDecoderPtsUs: Long get() = currentPtsUs
    val isAtEndOfMedia: Boolean
        get() = outputEos && lastRenderedPtsUs >= 0L
    val lastAvailablePtsUs: Long
        get() = lastRenderedPtsUs
    val codecName: String? get() = try { codec?.name } catch (_: Throwable) { null }
    val currentMimeType: String get() = currentMime
    @Volatile var didReleaseOutputBuffer: Boolean = false
        internal set

    @Volatile private var cachedFrameDurationUs: Long = -1L

    val frameDurationUs: Long
        get() {
            val cached = cachedFrameDurationUs
            if (cached > 0L) return cached
            val vf = videoFormat
            if (vf != null && vf.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                val fps = try {
                    vf.getInteger(MediaFormat.KEY_FRAME_RATE)
                } catch (_: Exception) {
                    try { vf.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() } catch (_: Exception) { 0 }
                }
                if (fps > 0) {
                    val dur = 1_000_000L / fps
                    cachedFrameDurationUs = dur
                    return dur
                }
            }
            if (clip.frameRate > 0) {
                return 1_000_000L / clip.frameRate
            }
            return 33_333L // fallback ~30 fps
        }

    @Volatile var playbackSpeed: Float = 1.0f
    private val effSpeed: Float get() = playbackSpeed.coerceAtLeast(1.0f)
    private var currentMime: String = ""
    private var lastSeekTargetUs: Long = -1L
    private var prewarmSeekSyncUs: Long = -1L
    private var lastKeyframePtsUs: Long = -1L
    private var lastRenderedLocalUs: Long = -1L
    var isAccuratePausedFrameLatched: Boolean = false
        internal set
    var keyframeIntervalUs: Long = -1L
        private set
    private var acceptedTargetUs: Long = -1L
    var seekState: SeekState = SeekState()
        internal set
    private var seekConsecutiveNoProgress: Int = 0
    private var lastSeekAttemptPtsUs: Long = -1L
    private var catchUpStartMs: Long = 0L
    private var lastCatchUpProgressPtsUs: Long = -1L
    private var lastCatchUpProgressMs: Long = 0L
    private var consecutiveZeroOutputCalls: Int = 0
    private var lastScrubTargetUs: Long = -1L
    private var lastScrubDirection: Int = 0
    private var didAttemptNoProgressRecovery: Boolean = false
    private var _isCatchingUpFromSeek: Boolean = false
    private var mediaDurationUs: Long = -1L

    /** True once this [FrameSource] instance has been promoted to a software decoder (`c2.android.*` / `OMX.google.*`). */
    @Volatile var isSoftwareDecoderActive: Boolean = false
        private set
    @Volatile private var forceSoftwareDecoder: Boolean = false
    @Volatile private var lastActivePlayCallMs: Long = 0L
    @Volatile private var inActiveDecodeCall: Boolean = false
    @Volatile private var pendingWatchdogSwPromotion: Boolean = false

    private val previewDecodeWatchdog = CodecWatchdog(
        name = "frameSource_${clip.id}",
        initialThresholdMs = CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS,
        clockMs = SystemClock::elapsedRealtime,
        onStall = { stalledMs ->
            val nowMs = SystemClock.elapsedRealtime()
            val activelyPlaying = inActiveDecodeCall ||
                (lastActivePlayCallMs > 0L && (nowMs - lastActivePlayCallMs) < CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS)
            if (activelyPlaying) {
                pendingWatchdogSwPromotion = true
                if (!isSoftwareDecoderActive) {
                    com.flowcut.app.engine.perf.DeviceCapabilityStore.recordRuntimeFailure(
                        com.flowcut.app.engine.perf.RuntimeFailureSignal.MAIN_HW_DECODE_STALL
                    )
                }
                Log.w(
                    "CODEC",
                    "Preview decode watchdog tripped for clip=${clip.id} (codec=$codecName, sw=$isSoftwareDecoderActive, stalledMs=${stalledMs}ms)"
                )
            }
        }
    )

    private fun markDecodeProgress(ptsUs: Long) {
        consecutiveZeroOutputCalls = 0
        didAttemptNoProgressRecovery = false
        previewDecodeWatchdog.markProgress()
        if (ptsUs != lastCatchUpProgressPtsUs) {
            lastCatchUpProgressPtsUs = ptsUs
            lastCatchUpProgressMs = SystemClock.elapsedRealtime()
        }
    }

    private fun recordOutputEos(framePtsUs: Long, hasPayload: Boolean, pendingPtsUs: Long = -1L) {
        outputEos = true
        var bestPts = lastVideoPtsUs
        if (lastRenderedPtsUs >= 0L && lastRenderedPtsUs > bestPts) bestPts = lastRenderedPtsUs
        if (currentPtsUs >= 0L && currentPtsUs > bestPts) bestPts = currentPtsUs
        if (pendingPtsUs >= 0L && pendingPtsUs > bestPts) bestPts = pendingPtsUs
        if (hasPayload && framePtsUs >= 0L && framePtsUs > bestPts) bestPts = framePtsUs
        if (bestPts >= 0L) {
            lastVideoPtsUs = bestPts
        }
    }

    private val effectiveMediaDurationUs: Long
        get() {
            var dur = mediaDurationUs
            if (dur <= 0L && videoFormat?.containsKey(MediaFormat.KEY_DURATION) == true) {
                try {
                    val d = videoFormat!!.getLong(MediaFormat.KEY_DURATION)
                    if (d > 0L) {
                        mediaDurationUs = d
                        dur = d
                    }
                } catch (_: Exception) {}
            }
            if (dur > 0L) return dur
            return clip.durationMs * 1000L
        }

    var isCatchingUpFromSeek: Boolean
        get() {
            checkCatchUpTimeout()
            return _isCatchingUpFromSeek
        }
        set(value) {
            if (value) {
                if (!_isCatchingUpFromSeek || catchUpStartMs == 0L) {
                    val now = SystemClock.elapsedRealtime()
                    catchUpStartMs = now
                    lastCatchUpProgressMs = now
                    lastCatchUpProgressPtsUs = currentPtsUs
                }
            } else {
                catchUpStartMs = 0L
                lastCatchUpProgressMs = 0L
            }
            _isCatchingUpFromSeek = value
        }

    private fun checkCatchUpTimeout() {
        if (_isCatchingUpFromSeek && catchUpStartMs > 0L) {
            val now = SystemClock.elapsedRealtime()
            if (currentPtsUs != lastCatchUpProgressPtsUs) {
                lastCatchUpProgressPtsUs = currentPtsUs
                lastCatchUpProgressMs = now
                return
            }
            val stalledMs = now - (if (lastCatchUpProgressMs > 0L) lastCatchUpProgressMs else catchUpStartMs)
            if (stalledMs > CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS) {
                // Genuine decoder stall: no PTS progress for > 2.5s.
                // Promote wedged HW decoder to clean software decode instead of looping on broken HW.
                isAccuratePausedFrameLatched = false
                lastRenderedPtsUs = -1L
                lastVideoPtsUs = -1L
                catchUpStartMs = now
                lastCatchUpProgressMs = now
                val recoveryTargetUs = when {
                    lastSeekTargetUs >= 0L -> lastSeekTargetUs
                    lastRenderedLocalUs >= 0L -> lastRenderedLocalUs
                    else -> 0L
                }
                recoverCodec(recoveryTargetUs, promoteToSoftware = !isSoftwareDecoderActive)
            }
        }
    }

    fun hasValidFrameNear(targetUs: Long): Boolean {
        if (isDirectStillSource) {
            return isPrepared && directStillUploaded
        }
        checkCatchUpTimeout()
        if (isAccuratePausedFrameLatched) return true
        if (effSpeed > 1.5f && lastRenderedPtsUs != -1L &&
            kotlin.math.abs(targetUs - lastRenderedPtsUs) <= (60_000L * effSpeed).toLong().coerceAtLeast(400_000L)) {
            return true
        }
        val durationUs = effectiveMediaDurationUs
        // Wider EOS proximity: last 500ms of clip counts as "near EOS" to avoid
        // spurious catch-up states when user scrubs in the last half-second of a clip.
        val isNearEos = durationUs > 0L && targetUs >= durationUs - 500_000L
        if (isNearEos && lastRenderedPtsUs != -1L && (outputEos || lastRenderedPtsUs >= durationUs - 85_000L)) {
            return true
        }
        if (PreviewLoadingCoordinator.isFramePtsNearTarget(lastRenderedPtsUs, targetUs, frameDurationUs)) {
            return true
        }
        return false
    }
    private var lastForwardKeyframeHopUs: Long = -1L
    private var hasNotifiedFirstFrame: Boolean = false
    var onFirstFrameDecoded: (() -> Unit)? = null

    var prewarmStage: Int = 0 // 0 = uninitialized, 1 = extractor ready, 2 = codec configured & seeked, 3 = target frame decoded & ready
    private var videoTrackIndex: Int = -1
    private var videoFormat: MediaFormat? = null

    private var cachedKeyframes: LongArray? = null
    private var keyframesLoaded: Boolean = false

    private fun getKeyframes(): LongArray? {
        if (keyframesLoaded) return cachedKeyframes
        keyframesLoaded = true
        val idxPath = clip.path.replace(".mp4", ".idx")
        cachedKeyframes = com.flowcut.app.storage.KeyframeIndex.load(idxPath)
        return cachedKeyframes
    }

    private fun findSoftwareDecoderName(mime: String): String? {
        return try {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            for (info in codecList.codecInfos) {
                if (info.isEncoder) continue
                val name = info.name
                if (name.startsWith("c2.android.", ignoreCase = true) || name.startsWith("OMX.google.", ignoreCase = true)) {
                    for (type in info.supportedTypes) {
                        if (type.equals(mime, ignoreCase = true)) {
                            return name
                        }
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun notifyFirstFrame() {
        if (!hasNotifiedFirstFrame) {
            hasNotifiedFirstFrame = true
            onFirstFrameDecoded?.invoke()
        }
    }

    fun prepareExtractorOnly(): Boolean {
        if (isDirectStillSource) {
            if (prewarmStage >= 1) return true
            val file = File(clip.path)
            if (!file.exists()) return false
            mediaDurationUs = (clip.durationMs * 1000L).coerceAtLeast(0L)
            currentMime = "image/*"
            prewarmStage = 1
            return true
        }
        if (prewarmStage >= 1 && extractor != null) return true
        val file = File(clip.path)
        if (!file.exists()) return false

        val t0 = SystemClock.elapsedRealtime()
        var createdExt: MediaExtractor? = null
        try {
            val ext = MediaExtractor()
            createdExt = ext
            ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, clip.id)
            ext.setDataSource(clip.path)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track == -1 || format == null) {
                ext.release()
                createdExt = null
                ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, clip.id)
                return false
            }

            ext.selectTrack(track)
            extractor = ext
            createdExt = null
            videoTrackIndex = track

            val keyframes = getKeyframes()
            if (keyframes != null && keyframes.size >= 2) {
                keyframeIntervalUs = (keyframes[1] - keyframes[0]) * 1000L
            } else {
                try {
                    ext.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val first = ext.sampleTime
                    ext.seekTo(if (first >= 0L) first + 1L else 1L, MediaExtractor.SEEK_TO_NEXT_SYNC)
                    var second = ext.sampleTime
                    if (second <= first) {
                        var count = 0
                        while (ext.advance() && count < 300) {
                            count++
                            if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                second = ext.sampleTime
                                break
                            }
                        }
                    }
                    if (first >= 0L && second > first) {
                        keyframeIntervalUs = second - first
                    }
                    ext.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                } catch (_: Exception) {}
            }
            if (BuildConfig.DEBUG) {
                Log.w("SEEKTRACE", "GOP clip=${clip.id} intervalUs=$keyframeIntervalUs")
            }

            val rawMime = format.getString(MediaFormat.KEY_MIME) ?: ""
            // MediaTek MT6833 / Codec2 Dolby Vision Fallback:
            // Standard GL surfaces fail on video/dolby-vision with "failed config".
            // Normalize to standard video/hevc and remove profile/level constraints.
            if (rawMime.contains("dolby-vision", ignoreCase = true)) {
                currentMime = "video/hevc"
                format.setString(MediaFormat.KEY_MIME, "video/hevc")
                try {
                    if (format.containsKey(MediaFormat.KEY_PROFILE)) {
                        format.setInteger(MediaFormat.KEY_PROFILE, 0)
                    }
                    if (format.containsKey(MediaFormat.KEY_LEVEL)) {
                        format.setInteger(MediaFormat.KEY_LEVEL, 0)
                    }
                } catch (_: Exception) {}
            } else {
                currentMime = rawMime
            }
            videoFormat = format
            cachedFrameDurationUs = -1L
            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                val fps = try {
                    format.getInteger(MediaFormat.KEY_FRAME_RATE)
                } catch (_: Exception) {
                    try { format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() } catch (_: Exception) { 0 }
                }
                if (fps > 0) {
                    cachedFrameDurationUs = 1_000_000L / fps
                }
            }
            mediaDurationUs = -1L
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                try {
                    val d = format.getLong(MediaFormat.KEY_DURATION)
                    if (d > 0L) mediaDurationUs = d
                } catch (_: Exception) {}
            }
            if (mediaDurationUs <= 0L) {
                for (i in 0 until ext.trackCount) {
                    try {
                        val f = ext.getTrackFormat(i)
                        if (f.containsKey(MediaFormat.KEY_DURATION)) {
                            val d = f.getLong(MediaFormat.KEY_DURATION)
                            if (d > 0L) {
                                mediaDurationUs = d
                                break
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            if (mediaDurationUs <= 0L) {
                val retriever = android.media.MediaMetadataRetriever()
                ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, clip.id)
                try {
                    retriever.setDataSource(clip.path)
                    val durStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    val durMs = durStr?.toLongOrNull() ?: 0L
                    if (durMs > 0L) {
                        mediaDurationUs = durMs * 1000L
                    }
                } catch (e: Exception) {
                    PreviewEventLog.logSwallowedException("FrameSource.retriever_dur", e)
                } finally {
                    try { retriever.release() } catch (_: Throwable) {}
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, clip.id)
                }
            }
            val clipDurUs = clip.durationMs * 1000L
            if (clipDurUs > mediaDurationUs) {
                mediaDurationUs = clipDurUs
            }
            prewarmStage = 1
            val durMs = SystemClock.elapsedRealtime() - t0
            PreviewEventLog.log(PreviewEventType.FRAMESOURCE_CONFIGURE, slot = slot, clipId = clip.id, arg0 = durMs, reason = "extractor_ready")
            return true
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.prepareExtractorOnly", e)
            createdExt?.let { leaked ->
                try { leaked.release() } catch (_: Throwable) {}
                ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, clip.id)
            }
            return false
        }
    }

    fun startCodecAndSeek(targetUs: Long): Boolean {
        if (isDirectStillSource) {
            if (!prepareExtractorOnly()) return false
            return renderDirectStillInternal(targetUs = targetUs, forceRender = false)
        }
        stopFast()
        lastHopKfUs = -1L
        if (prewarmStage >= 2 && codec != null) return true
        if (prewarmStage < 1 || extractor == null || videoFormat == null) {
            if (!prepareExtractorOnly()) return false
        }

        val ext = extractor ?: return false
        val format = videoFormat ?: return false
        val targetMime = if (currentMime.contains("dolby-vision", ignoreCase = true)) {
            "video/hevc"
        } else {
            currentMime.ifEmpty { format.getString(MediaFormat.KEY_MIME) ?: "video/avc" }
        }
        if (currentMime.contains("dolby-vision", ignoreCase = true)) {
            format.setString(MediaFormat.KEY_MIME, "video/hevc")
        }

        val t0 = SystemClock.elapsedRealtime()
        try {
            surface = Surface(surfaceTexture)
            ResourceTracker.onCreated(ResourceTracker.ResourceType.SURFACE, clip.id)
            var appliedOperatingRateKey = false
            val preferSwMainQuirk = com.flowcut.app.engine.perf.DeviceCapabilityStore.currentQuirks().preferSoftwareMainDecode
            try {
                val matrix = if (com.flowcut.app.engine.perf.DeviceCapabilityStore.isInitialized) {
                    com.flowcut.app.engine.perf.DeviceCapabilityStore.currentMatrix()
                } else {
                    null
                }
                val hints = matrix?.let {
                    com.flowcut.app.engine.perf.PreviewAdaptivePolicy.resolveMainCodecConfigHints(
                        matrix = it,
                        clipFps = clip.frameRate
                    )
                }
                format.setInteger(MediaFormat.KEY_PRIORITY, hints?.priority ?: 0)
                if (hints?.disableOperatingRateKey != true) {
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE, hints?.operatingRate ?: Short.MAX_VALUE.toInt())
                    appliedOperatingRateKey = true
                }
                val useLowLatency = hints?.useLowLatency ?: (android.os.Build.VERSION.SDK_INT in 30..34)
                if (useLowLatency && android.os.Build.VERSION.SDK_INT >= 30) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            } catch (_: Exception) {}
            var decoder: MediaCodec? = null

            fun tryStartSoftwareDecoder(): MediaCodec? {
                val swCodecName = findSoftwareDecoderName(targetMime) ?: return null
                var swCandidate: MediaCodec? = null
                return try {
                    val swFormat = ext.getTrackFormat(videoTrackIndex)
                    swFormat.setString(MediaFormat.KEY_MIME, targetMime)
                    val swDec = MediaCodec.createByCodecName(swCodecName)
                    swCandidate = swDec
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                    swDec.configure(swFormat, surface, null, 0)
                    swDec.start()
                    swDec
                } catch (e3: Exception) {
                    PreviewEventLog.logSwallowedException("FrameSource.startCodec_swPass3", e3)
                    try {
                        if (swCandidate != null) {
                            swCandidate.release()
                            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                        }
                    } catch (_: Exception) {}
                    null
                }
            }

            if (forceSoftwareDecoder || preferSwMainQuirk) {
                // Promoted after persistent HW stall or learned quirk: skip broken HW directly.
                decoder = tryStartSoftwareDecoder()
            } else {
                // Pass 1: Try Hardware Decoder
                try {
                    val hwDec = MediaCodec.createDecoderByType(targetMime)
                    decoder = hwDec
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                    hwDec.configure(format, surface, null, 0)
                    hwDec.start()
                } catch (e1: Exception) {
                    PreviewEventLog.logSwallowedException("FrameSource.startCodec_hwPass1", e1)
                    try {
                        if (decoder != null) {
                            decoder.release()
                            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                        }
                    } catch (_: Exception) {}
                    decoder = null

                    // Pass 2: Retry Hardware Decoder with stripped profile/level and basic dimensions
                    try {
                        val fallbackFormat = ext.getTrackFormat(videoTrackIndex)
                        fallbackFormat.setString(MediaFormat.KEY_MIME, targetMime)
                        val hwRetry = MediaCodec.createDecoderByType(targetMime)
                        decoder = hwRetry
                        ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                        hwRetry.configure(fallbackFormat, surface, null, 0)
                        hwRetry.start()
                        if (appliedOperatingRateKey) {
                            com.flowcut.app.engine.perf.DeviceCapabilityStore.recordRuntimeFailure(
                                com.flowcut.app.engine.perf.RuntimeFailureSignal.OPERATING_RATE_CONFIGURE_FAILURE
                            )
                        }
                    } catch (e2: Exception) {
                        PreviewEventLog.logSwallowedException("FrameSource.startCodec_hwPass2", e2)
                        try {
                            if (decoder != null) {
                                decoder.release()
                                ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                            }
                        } catch (_: Exception) {}
                        decoder = null

                        // Pass 3: Fallback to Software Codec (c2.android.* / OMX.google.*)
                        // Use a clean track format without vendor real-time/low-latency keys that SW codecs may reject on Android 11+
                        decoder = tryStartSoftwareDecoder()
                    }
                }
            }

            if (decoder == null) {
                try {
                    surface?.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, clip.id)
                } catch (_: Exception) {}
                surface = null
                isPrepared = false
                isSoftwareDecoderActive = false
                return false
            }

            codec = decoder
            isPrepared = true
            isSoftwareDecoderActive = forceSoftwareDecoder || isSoftwareCodecName(
                try { decoder.name } catch (_: Throwable) { null }
            )

            if (BuildConfig.DEBUG) {
                try {
                    val isHw = decoder.codecInfo.isHardwareAccelerated
                    Log.d(
                        "CODEC",
                        "Decoder started: name=${decoder.name}, isHardwareAccelerated=$isHw, clipId=${clip.id}, mime=$targetMime, size=${clip.width}x${clip.height}"
                    )
                } catch (_: Throwable) {}
            }

            ext.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val syncSampleTimeUs = ext.sampleTime
            val framesToDecode = if (frameDurationUs > 0L) (targetUs - syncSampleTimeUs).coerceAtLeast(0L) / frameDurationUs else 0L
            PreviewEventLog.log(PreviewEventType.SEEK_SYNC, slot = slot, clipId = clip.id, arg0 = syncSampleTimeUs, arg1 = targetUs, reason = "frames=$framesToDecode")
            inputEos = false
            outputEos = false
            currentPtsUs = -1L
            lastSeekTargetUs = targetUs
            prewarmSeekSyncUs = syncSampleTimeUs
            lastKeyframePtsUs = -1L
            lastRenderedLocalUs = -1L
            isAccuratePausedFrameLatched = false
            isCatchingUpFromSeek = true
            lastForwardKeyframeHopUs = -1L
            prewarmStage = 2
            val durMs = SystemClock.elapsedRealtime() - t0
            PreviewEventLog.log(PreviewEventType.FRAMESOURCE_START, slot = slot, clipId = clip.id, arg0 = durMs, arg1 = targetUs, reason = "startCodecAndSeek_done")
            return true
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.startCodecAndSeek", e)
            try {
                surface?.release()
                ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, clip.id)
            } catch (_: Exception) {}
            surface = null
            isPrepared = false
            return false
        }
    }

    fun stepPrewarmTo(targetUs: Long, budgetNs: Long = 18_000_000L): Boolean {
        if (isDirectStillSource) {
            return if (directStillUploaded && prewarmStage >= 3) {
                true
            } else {
                startCodecAndSeek(targetUs)
            }
        }
        if (prewarmStage >= 3) return true
        if (prewarmStage < 2) return false
        checkCatchUpTimeout()

        val ext = extractor ?: return false
        val dec = codec ?: return false

        val keyframes = getKeyframes()
        val syncFramePtsUs = if (keyframes != null && keyframes.isNotEmpty()) {
            msToUs(com.flowcut.app.storage.KeyframeIndex.findClosestKeyframeAtOrBefore(keyframes, usToMs(targetUs)))
        } else null

        if (shouldReseekDuringPrewarm(
                targetUs = targetUs,
                currentPtsUs = currentPtsUs,
                lastSeekTargetUs = lastSeekTargetUs,
                prewarmSyncUs = prewarmSeekSyncUs,
                syncFramePtsUs = syncFramePtsUs,
                frameDurationUs = frameDurationUs,
                keyframeIntervalUs = keyframeIntervalUs
            )
        ) {
            try {
                ext.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val newSyncUs = ext.sampleTime
                dec.flush()
                PreviewEventLog.log(PreviewEventType.FRAMESOURCE_FLUSH, slot = slot, clipId = clip.id, arg0 = newSyncUs, arg1 = targetUs, reason = "stepPrewarmTo_reseek")
                PreviewEventLog.flushCounter.recordFlush("stepPrewarmTo_reseek")
                inputEos = false
                outputEos = false
                currentPtsUs = -1L
                lastSeekTargetUs = targetUs
                prewarmSeekSyncUs = newSyncUs
                consecutiveZeroOutputCalls = 0
                isCatchingUpFromSeek = true
            } catch (e: Exception) {
                PreviewEventLog.logSwallowedException("FrameSource.stepPrewarmTo_reseek", e)
                recoverCodec(targetUs)
                return false
            }
        }

        var pendingIdx = -1
        var pendingPts = -1L
        var decodedCount = 0L
        try {
            val bufferInfo = reusableBufferInfo
            val clipDurationUs = effectiveMediaDurationUs
            val deadlineNs = System.nanoTime() + budgetNs
            var eosTryAgain = 0
            var passCount = 0

            while (!outputEos && (passCount == 0 || System.nanoTime() < deadlineNs)) {
                passCount++

                // Burst-feed up to 16 input buffers (0L non-blocking)
                var fed = 0
                while (fed < 16 && !inputEos) {
                    val inIndex = dec.dequeueInputBuffer(0L)
                    if (inIndex >= 0) {
                        val inBuf = dec.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = ext.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                dec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                dec.queueInputBuffer(inIndex, 0, sampleSize, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                                ext.advance()
                            }
                        }
                        fed++
                    } else {
                        break
                    }
                }

                // Drain all currently ready output buffers within the time slice
                var drainedThisPass = 0
                var firstDrain = true
                while (!outputEos && System.nanoTime() < deadlineNs) {
                    val timeoutUs = when {
                        inputEos -> 2_000L
                        firstDrain && passCount == 1 -> 2_500L
                        firstDrain -> 500L
                        else -> 0L
                    }
                    firstDrain = false
                    val outIndex = dec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                    if (outIndex >= 0) {
                        eosTryAgain = 0
                        drainedThisPass++
                        decodedCount++
                        val pts = bufferInfo.presentationTimeUs
                        markDecodeProgress(pts)
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (isEos) {
                            recordOutputEos(pts, hasPayload = bufferInfo.size > 0, pendingPtsUs = pendingPts)
                        }
                        if (isEos && bufferInfo.size == 0) {
                            dec.releaseOutputBuffer(outIndex, false)
                            break
                        }
                        val atClipEnd = outputEos ||
                            (clipDurationUs > 0L && pts >= clipDurationUs - 85_000L)

                        if (pts >= targetUs - 20_000L || atClipEnd) {
                            if (pendingIdx >= 0) {
                                dec.releaseOutputBuffer(pendingIdx, false)
                                pendingIdx = -1
                            }
                            didReleaseOutputBuffer = true
                            dec.releaseOutputBuffer(outIndex, true)
                            currentPtsUs = pts
                            lastRenderedPtsUs = pts
                            lastRenderedLocalUs = targetUs
                            isAccuratePausedFrameLatched = true
                            isCatchingUpFromSeek = false
                            prewarmStage = 3
                            notifyFirstFrame()
                            return true
                        } else {
                            if (pendingIdx >= 0) {
                                dec.releaseOutputBuffer(pendingIdx, false)
                            }
                            pendingIdx = outIndex
                            pendingPts = pts
                            currentPtsUs = pts
                        }
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                        outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                        continue
                    } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos) {
                        eosTryAgain++
                        if (eosTryAgain >= 15) {
                            recordOutputEos(-1L, hasPayload = false, pendingPtsUs = pendingPts)
                            break
                        }
                    } else {
                        break
                    }
                }
                if (fed == 0 && drainedThisPass == 0 && !inputEos) {
                    break
                }
            }

            if (pendingIdx >= 0 && outputEos) {
                didReleaseOutputBuffer = true
                dec.releaseOutputBuffer(pendingIdx, true)
                currentPtsUs = pendingPts
                lastRenderedPtsUs = pendingPts
                lastRenderedLocalUs = targetUs
                isAccuratePausedFrameLatched = true
                isCatchingUpFromSeek = false
                prewarmStage = 3
                pendingIdx = -1
                notifyFirstFrame()
                return true
            }
            if (shouldRenderFallbackFrameToPreventBlackScreen(lastRenderedPtsUs, pendingIdx >= 0)) {
                // Latch the first decoded frame immediately so a freshly created/recovered
                // SurfaceTexture never displays a black screen while catching up to targetUs.
                didReleaseOutputBuffer = true
                dec.releaseOutputBuffer(pendingIdx, true)
                currentPtsUs = pendingPts
                lastRenderedPtsUs = pendingPts
                isAccuratePausedFrameLatched = false
                isCatchingUpFromSeek = true
                pendingIdx = -1
                notifyFirstFrame()
            }
            if (decodedCount == 0L && !outputEos) {
                consecutiveZeroOutputCalls++
                if (consecutiveZeroOutputCalls >= 15) {
                    consecutiveZeroOutputCalls = 0
                    recoverCodec(targetUs)
                    return false
                }
            }
            if (outputEos && prewarmStage < 3) {
                // Never wedge permanently at prewarmStage == 2 when EOS is reached without a frame.
                // Promote to stage 3 so frameAt() can flush and re-seek cleanly on subsequent targets.
                prewarmStage = 3
                isCatchingUpFromSeek = false
            }
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.stepPrewarmTo", e)
            recoverCodec(targetUs, cause = e)
            return false
        } finally {
            if (pendingIdx >= 0) {
                try { dec.releaseOutputBuffer(pendingIdx, false) } catch (_: Exception) {}
            }
        }
        return prewarmStage >= 3
    }

    fun ensureDecodedAt(targetUs: Long): Boolean {
        if (isDirectStillSource) {
            didReleaseOutputBuffer = false
            if (!directStillUploaded || prewarmStage < 3) {
                return startCodecAndSeek(targetUs)
            }
            lastRenderedLocalUs = targetUs
            isCatchingUpFromSeek = false
            isAccuratePausedFrameLatched = true
            prewarmStage = 3
            return true
        }
        checkCatchUpTimeout()
        if (prewarmStage >= 3 && codec != null && !isCatchingUpFromSeek && hasValidFrameNear(targetUs)) return true
        val clipDurationUs = effectiveMediaDurationUs
        val isNearClipEnd = clipDurationUs > 0L && targetUs >= clipDurationUs - 85_000L
        if (isPrepared && lastRenderedPtsUs != -1L && (kotlin.math.abs(targetUs - lastRenderedPtsUs) <= 45_000L || (isNearClipEnd && lastRenderedPtsUs >= clipDurationUs - 85_000L))) {
            prewarmStage = 3
            isCatchingUpFromSeek = false
            isAccuratePausedFrameLatched = true
            return true
        }
        if (prewarmStage < 1 || extractor == null || videoFormat == null) {
            if (!prepareExtractorOnly()) return false
        }
        if (prewarmStage < 2 || codec == null) {
            if (!startCodecAndSeek(targetUs)) return false
            val didRender = seekTo(targetUs, fastKeyframeOnly = false)
            if (didRender) {
                prewarmStage = 3
                isCatchingUpFromSeek = false
                isAccuratePausedFrameLatched = true
                return true
            }
        }
        for (i in 0 until 5) {
            if (stepPrewarmTo(targetUs)) {
                prewarmStage = 3
                isCatchingUpFromSeek = false
                isAccuratePausedFrameLatched = true
                return true
            }
        }
        if ((outputEos && isNearClipEnd && lastRenderedPtsUs != -1L) || (clipDurationUs > 0L && isNearClipEnd && lastRenderedPtsUs >= clipDurationUs - 85_000L)) {
            prewarmStage = 3
            isCatchingUpFromSeek = false
            isAccuratePausedFrameLatched = true
        }
        return prewarmStage >= 3 && hasValidFrameNear(targetUs)
    }

    fun prepare() {
        if (isPrepared) return
        if (prewarmStage < 1) {
            prepareExtractorOnly()
        }
        if (prewarmStage < 2) {
            startCodecAndSeek(0L)
        }
    }

    private var isRecoveringCodec = false

    /**
     * Tears down the current hardware decoder and permanently promotes this [FrameSource]
     * instance to the clean software decoder (`c2.android.*` / `OMX.google.*`).
     */
    fun promoteToSoftwareDecoder(targetUs: Long, reason: String): Boolean {
        val prevCodec = codecName
        if (!forceSoftwareDecoder) {
            forceSoftwareDecoder = true
            Log.w(
                "CODEC",
                "Promoting FrameSource (clip=${clip.id}, prevCodec=$prevCodec) to software decoder: reason=$reason"
            )
            PreviewEventLog.log(
                PreviewEventType.FRAMESOURCE_RELEASE,
                slot = slot,
                clipId = clip.id,
                reason = "promote_sw_$reason"
            )
        }
        return recoverCodec(targetUs, promoteToSoftware = true)
    }

    /**
     * Recreates the codec if it crashes, stalls, or flushes with an unrecoverable error.
     * Automatically promotes to the clean software decoder when [promoteToSoftware] is true
     * or [cause] is a [MediaCodec.CodecException] / [CodecStallException].
     */
    fun recoverCodec(
        targetUs: Long,
        cause: Throwable? = null,
        promoteToSoftware: Boolean = false
    ): Boolean {
        if (isRecoveringCodec) return false
        isRecoveringCodec = true
        previewDecodeWatchdog.reset()
        pendingWatchdogSwPromotion = false
        if ((promoteToSoftware || shouldPromoteToSoftwareForException(cause)) && !forceSoftwareDecoder) {
            forceSoftwareDecoder = true
            Log.w(
                "CODEC",
                "Auto-promoting FrameSource (clip=${clip.id}, prevCodec=$codecName) to software decoder on ${cause?.javaClass?.simpleName ?: "stall"}"
            )
        }
        if (isDirectStillSource) {
            return try {
                synchronized(surfaceLock) {
                    val oldSurface = surface
                    surface = null
                    directStillUploaded = false
                    exportFirstFrameReported = false
                    if (oldSurface != null) {
                        try { oldSurface.release() } catch (_: Throwable) {}
                        ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, clip.id)
                    }
                }
                prewarmStage = 1
                startCodecAndSeek(targetUs)
            } finally {
                isRecoveringCodec = false
            }
        }
        PreviewEventLog.log(PreviewEventType.FRAMESOURCE_RELEASE, slot = slot, clipId = clip.id, reason = "recoverCodec")
        try {
            try { codec?.stop() } catch (e: Exception) { PreviewEventLog.logSwallowedException("FrameSource.recoverCodec_stop", e) }
            try {
                if (codec != null) {
                    codec?.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                }
            } catch (e: Exception) {
                PreviewEventLog.logSwallowedException("FrameSource.recoverCodec_release", e)
            }
            try {
                if (surface != null) {
                    surface?.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, clip.id)
                }
            } catch (e: Exception) {
                PreviewEventLog.logSwallowedException("FrameSource.recoverCodec_surface", e)
            }
            surface = null
            codec = null
            isSoftwareDecoderActive = false
            currentPtsUs = -1L
            lastRenderedPtsUs = -1L
            lastFastSeekKeyframeUs = -1L
            lastVideoPtsUs = -1L
            prewarmSeekSyncUs = -1L
            inputEos = false
            outputEos = false
            seekState = SeekState()
            seekConsecutiveNoProgress = 0
            lastSeekAttemptPtsUs = -1L
            consecutiveZeroOutputCalls = 0
            lastCatchUpProgressPtsUs = -1L
            lastCatchUpProgressMs = 0L
            lastScrubTargetUs = -1L
            lastScrubDirection = 0
            didAttemptNoProgressRecovery = false
            prewarmStage = 1
            return startCodecAndSeek(targetUs)
        } finally {
            isRecoveringCodec = false
        }
    }

    /**
     * Check if decoder can be reused for another clip with same mime & dimensions (Section 19.7).
     */
    fun canReuse(other: Clip): Boolean {
        if (isDirectStillSource || StillClipMediaDecoder.isDirectStillClipPath(other.path)) {
            return isPrepared && directStillUploaded && surface != null &&
                clip.path == other.path && clip.width == other.width && clip.height == other.height
        }
        return isPrepared && codec != null && clip.path == other.path && clip.width == other.width && clip.height == other.height
    }

    val currentPath: String get() = clip.path

    private fun renderDirectStillInternal(targetUs: Long, forceRender: Boolean): Boolean {
        synchronized(surfaceLock) {
            if (!forceRender && directStillUploaded && surface?.isValid == true) {
                isPrepared = true
                prewarmStage = 3
                currentPtsUs = 0L
                lastRenderedPtsUs = 0L
                lastVideoPtsUs = maxOf(0L, effectiveMediaDurationUs)
                lastRenderedLocalUs = targetUs
                isCatchingUpFromSeek = false
                isAccuratePausedFrameLatched = true
                return true
            }
            val currentSurface = surface?.takeIf { it.isValid } ?: Surface(surfaceTexture).also { created ->
                val old = surface
                if (old != null && old !== created) {
                    try { old.release() } catch (_: Throwable) {}
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, clip.id)
                }
                surface = created
                ResourceTracker.onCreated(ResourceTracker.ResourceType.SURFACE, clip.id)
            }
            val rendered = StillClipMediaDecoder.renderDirectStillToSurface(
                surface = currentSurface,
                surfaceTexture = surfaceTexture,
                clipWidth = clip.width,
                clipHeight = clip.height,
                path = clip.path
            )
            if (!rendered) {
                didReleaseOutputBuffer = false
                return false
            }
            directStillUploaded = true
            isPrepared = true
            prewarmStage = 3
            currentPtsUs = 0L
            lastRenderedPtsUs = 0L
            lastVideoPtsUs = maxOf(0L, effectiveMediaDurationUs)
            lastRenderedLocalUs = targetUs
            isCatchingUpFromSeek = false
            isAccuratePausedFrameLatched = true
            didReleaseOutputBuffer = true
            notifyFirstFrame()
            return true
        }
    }

    fun seekTo(
        localUs: Long,
        fastKeyframeOnly: Boolean = false,
        isExport: Boolean = false,
        exportFps: Int = 30,
        maxSliceMs: Long = 28L,
        allowSwRetry: Boolean = true
    ): Boolean {
        if (isDirectStillSource) {
            acceptedTargetUs = -1L
            if (!directStillUploaded || prewarmStage < 3) {
                if (!startCodecAndSeek(localUs)) return false
                if (isExport) exportFirstFrameReported = true
                return true
            }
            if (isExport) {
                // If this is a fallback re-seek retry after prepare(), re-post so gateA/B signals cleanly.
                if (exportFirstFrameReported) {
                    return renderDirectStillInternal(targetUs = localUs, forceRender = true)
                }
                exportFirstFrameReported = true
                lastRenderedLocalUs = localUs
                didReleaseOutputBuffer = false
                return true
            }
            lastRenderedLocalUs = localUs
            isCatchingUpFromSeek = false
            isAccuratePausedFrameLatched = true
            didReleaseOutputBuffer = false
            return true
        }
        acceptedTargetUs = -1L
        if (BuildConfig.DEBUG) {
            android.util.Log.w("SEEKTRACE", "ENTER target=$localUs fast=$fastKeyframeOnly export=$isExport lastVideoPts=$lastVideoPtsUs lastRendered=$lastRenderedPtsUs eos=$outputEos")
        }
        checkCatchUpTimeout()
        stopFast()
        lastHopKfUs = -1L
        if (fastKeyframeOnly || (lastRenderedLocalUs != -1L && kotlin.math.abs(localUs - lastRenderedLocalUs) > 15_000L)) {
            isAccuratePausedFrameLatched = false
        }
        val clipDurationUs = effectiveMediaDurationUs
        val endTolUs = maxOf(250_000L, frameDurationUs * 15)
        val isNearClipEnd = clipDurationUs > 0L && localUs >= clipDurationUs - endTolUs
        if (!isExport && isPrepared && lastRenderedPtsUs != -1L && !fastKeyframeOnly) {
            val inTargetWindow = PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = lastRenderedPtsUs,
                targetUs = localUs,
                frameDurationUs = frameDurationUs
            )
            val nearEnd = (outputEos || lastRenderedPtsUs >= clipDurationUs - endTolUs) &&
                localUs >= clipDurationUs - 500_000L
            if (inTargetWindow || nearEnd) {
                isCatchingUpFromSeek = false
                isAccuratePausedFrameLatched = true
                prewarmStage = 3
                if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-1 rendered=true target=$localUs")
                return true
            }
        }
        val ext = extractor ?: run {
            if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-2 rendered=false target=$localUs")
            return false
        }
        val dec = codec ?: run {
            if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-3 rendered=false target=$localUs")
            return false
        }
        var pendingIndex = -1
        val t0 = SystemClock.elapsedRealtime()
        try {
            lastSeekTargetUs = localUs
            isCatchingUpFromSeek = true
            var seekTimeUs = localUs
            if (fastKeyframeOnly) {
                // Short-circuit sub-half-frame redundant scrub targets without touching MediaExtractor or MediaCodec
                if (!outputEos && !inputEos && lastRenderedPtsUs != -1L && lastRenderedLocalUs != -1L &&
                    abs(localUs - lastRenderedLocalUs) < (frameDurationUs / 2L).coerceAtLeast(12_000L)
                ) {
                    isCatchingUpFromSeek = false
                    return true
                }
                val keyframes = getKeyframes()
                if (keyframes != null && keyframes.isNotEmpty()) {
                    val targetMs = localUs / 1000L
                    val closestKeyframeMs = com.flowcut.app.storage.KeyframeIndex.findClosestKeyframeAtOrBefore(keyframes, targetMs)
                    seekTimeUs = closestKeyframeMs * 1000L
                }
                if (!outputEos && !inputEos && lastFastSeekKeyframeUs == seekTimeUs) {
                    val isInvalid = lastRenderedPtsUs <= 0L && localUs > 1_000_000L
                    val withinTolerance = abs(lastRenderedPtsUs - localUs) <= maxOf(250_000L, frameDurationUs * 15)
                    if (!isInvalid && withinTolerance) {
                        isCatchingUpFromSeek = false
                        if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-4 rendered=true target=$localUs")
                        return true   // this keyframe is already on screen; no flush needed
                    }
                }
                // Only skip the seek if the frame was accurately latched at this keyframe.
                // After a clip replace, isAccuratePausedFrameLatched is reset to false,
                // which prevents stale state from freezing the preview on the wrong frame.
                if (!outputEos && !inputEos && isAccuratePausedFrameLatched && lastKeyframePtsUs != -1L && seekTimeUs == lastKeyframePtsUs && lastRenderedPtsUs == lastKeyframePtsUs) {
                    isCatchingUpFromSeek = false
                    if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-5 rendered=true target=$localUs")
                    return true
                }
            }

            val sameGopForward = if (!isExport && !fastKeyframeOnly && !outputEos && !inputEos &&
                !extractorRewoundSinceDecode && currentPtsUs >= 0L && localUs >= currentPtsUs
            ) {
                val keyframes = getKeyframes()
                val syncFramePtsUs = if (keyframes != null && keyframes.isNotEmpty()) {
                    com.flowcut.app.storage.KeyframeIndex.findClosestKeyframeAtOrBefore(keyframes, localUs / 1000L) * 1000L
                } else {
                    null
                }
                shouldContinueSameGopDuringPlay(
                    localUs = localUs,
                    currentPtsUs = currentPtsUs,
                    lastSeekTargetUs = lastSeekTargetUs,
                    lastFastSeekKeyframeUs = lastFastSeekKeyframeUs,
                    isCatchingUpFromSeek = false,
                    outputEos = outputEos,
                    inputEos = inputEos,
                    syncFramePtsUs = syncFramePtsUs,
                    keyframeIntervalUs = keyframeIntervalUs
                )
            } else {
                false
            }

            var resolvedSyncUs = if (lastFastSeekKeyframeUs >= 0L) lastFastSeekKeyframeUs else seekTimeUs
            if (!sameGopForward) {
                ext.seekTo(seekTimeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val syncSampleTimeUs = ext.sampleTime
                resolvedSyncUs = if (syncSampleTimeUs >= 0L) syncSampleTimeUs else seekTimeUs
                if (fastKeyframeOnly && !outputEos && !inputEos && syncSampleTimeUs >= 0L &&
                    lastRenderedPtsUs != -1L && lastFastSeekKeyframeUs == syncSampleTimeUs &&
                    abs(lastRenderedPtsUs - syncSampleTimeUs) <= maxOf(250_000L, frameDurationUs * 8)
                ) {
                    // Even without an .idx file or with B-frame reordering offsets, MediaExtractor
                    // resolved to the exact same sync frame already displayed. Skip dec.flush()
                    // so hardware MediaCodec is never hammered at 60Hz, and mark extractor rewound
                    // so a subsequent non-flush exact seek does not feed duplicate packets.
                    extractorRewoundSinceDecode = true
                    isCatchingUpFromSeek = false
                    lastRenderedLocalUs = localUs
                    return true
                }
                val framesToDecode = if (frameDurationUs > 0L) (localUs - syncSampleTimeUs).coerceAtLeast(0L) / frameDurationUs else 0L
                PreviewEventLog.log(PreviewEventType.SEEK_SYNC, slot = slot, clipId = clip.id, arg0 = syncSampleTimeUs, arg1 = localUs, reason = "frames=$framesToDecode")
                try {
                    dec.flush()
                    extractorRewoundSinceDecode = false
                    val flushDurMs = SystemClock.elapsedRealtime() - t0
                    PreviewEventLog.log(PreviewEventType.FRAMESOURCE_FLUSH, slot = slot, clipId = clip.id, arg0 = flushDurMs, arg1 = localUs, reason = "seekTo(fast=$fastKeyframeOnly)")
                    PreviewEventLog.flushCounter.recordFlush("seekTo_fast$fastKeyframeOnly")
                } catch (e: Exception) {
                    PreviewEventLog.logSwallowedException("FrameSource.seekTo_flush", e)
                    val recovered = recoverCodec(localUs, cause = e)
                    val renderedNow = if (recovered) {
                        stepPrewarmTo(localUs, budgetNs = 22_000_000L) || didReleaseOutputBuffer
                    } else {
                        false
                    }
                    if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-6 rendered=$renderedNow target=$localUs")
                    return renderedNow
                }
                inputEos = false
                outputEos = false
                currentPtsUs = -1L
            }

            val bufferInfo = reusableBufferInfo
            var rendered = false
            var attempts = 0
            val maxAttempts = if (isExport) 2000 else 100
            val sliceNs = if (isExport) 60_000_000L else maxSliceMs.coerceIn(10L, 28L) * 1_000_000L
            val deadlineNs = System.nanoTime() + sliceNs
            val exportTolUs = if (isExport) ExportDecodePolicy.prerollToleranceUs(frameDurationUs, exportFps) else 25_000L
            var pendingPts = -1L

            var eosTryAgain = 0
            var lastOutputProgressMs = SystemClock.elapsedRealtime()
            while (!rendered && attempts < maxAttempts && !outputEos) {
                attempts++

                // Burst-feed up to 8 input buffers (non-blocking 0L)
                var fed = 0
                while (!inputEos && fed < 8) {
                    val inputIndex = dec.dequeueInputBuffer(0L)
                    if (inputIndex >= 0) {
                        val inputBuffer = dec.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            inputBuffer.clear()
                            val sampleSize = ext.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                dec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                dec.queueInputBuffer(inputIndex, 0, sampleSize, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                                ext.advance()
                            }
                        }
                        fed++
                    } else {
                        break
                    }
                }

                val timeoutUs = when {
                    isExport -> 5_000L
                    (attempts == 1 && fed > 0) || inputEos -> 2_000L
                    else -> 500L
                }
                val outIndex = dec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                if (outIndex >= 0) {
                    eosTryAgain = 0
                    lastOutputProgressMs = SystemClock.elapsedRealtime()
                    val pts = bufferInfo.presentationTimeUs
                    markDecodeProgress(pts)
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (isEos) {
                        recordOutputEos(pts, hasPayload = bufferInfo.size > 0, pendingPtsUs = pendingPts)
                    }
                    if (isEos && bufferInfo.size == 0) {
                        dec.releaseOutputBuffer(outIndex, false)
                        break
                    }

                    val atClipEnd = if (isExport) {
                        outputEos
                    } else {
                        outputEos || (clipDurationUs > 0L && pts >= clipDurationUs - endTolUs)
                    }

                    if (fastKeyframeOnly) {
                        if (pendingIndex >= 0) {
                            dec.releaseOutputBuffer(pendingIndex, false)
                            pendingIndex = -1
                        }
                        didReleaseOutputBuffer = true
                        dec.releaseOutputBuffer(outIndex, true)
                        currentPtsUs = pts
                        lastRenderedPtsUs = pts
                        lastKeyframePtsUs = pts
                        lastFastSeekKeyframeUs = resolvedSyncUs
                        rendered = true
                        lastRenderedLocalUs = localUs
                        isAccuratePausedFrameLatched = false
                        isCatchingUpFromSeek = false
                        prewarmStage = 3
                        seekState = SeekState(
                            lastTargetUs = localUs,
                            lastFast = true,
                            outcome = SeekOutcome.REACHED,
                            lastRenderedPtsUs = bufferInfo.presentationTimeUs
                        )
                        notifyFirstFrame()
                        break
                    } else {
                        // Exact Silent Preroll: silently discard all frames before localUs - exportTolUs
                        if (pts >= localUs - exportTolUs || atClipEnd) {
                            if (pendingIndex >= 0) {
                                dec.releaseOutputBuffer(pendingIndex, false)
                                pendingIndex = -1
                            }
                            didReleaseOutputBuffer = true
                            dec.releaseOutputBuffer(outIndex, true)
                            currentPtsUs = pts
                            lastRenderedPtsUs = pts
                            lastKeyframePtsUs = pts
                            rendered = true
                            lastFastSeekKeyframeUs = -1L
                            lastRenderedLocalUs = localUs
                            isAccuratePausedFrameLatched = true
                            isCatchingUpFromSeek = false
                            prewarmStage = 3
                            seekState = SeekState(
                                lastTargetUs = localUs,
                                lastFast = false,
                                outcome = SeekOutcome.REACHED,
                                lastRenderedPtsUs = pts
                            )
                            notifyFirstFrame()
                            break
                        } else {
                            if (pendingIndex >= 0) {
                                dec.releaseOutputBuffer(pendingIndex, false)
                            }
                            pendingIndex = outIndex
                            pendingPts = pts
                            currentPtsUs = pts
                        }
                    }
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos) {
                    eosTryAgain++
                    val eosLimit = if (isExport) 40 else 15
                    if (eosTryAgain >= eosLimit) {
                        recordOutputEos(-1L, hasPayload = false, pendingPtsUs = pendingPts)
                        break
                    }
                }

                if (isExport) {
                    val exportStalledMs = SystemClock.elapsedRealtime() - lastOutputProgressMs
                    val exportStallLimitMs = if (isSoftwareDecoderActive) {
                        CodecWatchdog.EXPORT_SW_LOW_MEM_STALL_THRESHOLD_MS
                    } else {
                        CodecWatchdog.EXPORT_HW_STALL_THRESHOLD_MS
                    }
                    if (exportStalledMs >= exportStallLimitMs) {
                        if (pendingIndex >= 0) {
                            try { dec.releaseOutputBuffer(pendingIndex, false) } catch (_: Exception) {}
                            pendingIndex = -1
                        }
                        if (allowSwRetry && !isSoftwareDecoderActive &&
                            promoteToSoftwareDecoder(localUs, "export_seek_stall")
                        ) {
                            return seekTo(
                                localUs = localUs,
                                fastKeyframeOnly = fastKeyframeOnly,
                                isExport = true,
                                exportFps = exportFps,
                                maxSliceMs = maxSliceMs,
                                allowSwRetry = false
                            )
                        }
                        throw CodecStallException(
                            stage = "FrameSource.seekTo_export",
                            stalledMs = exportStalledMs,
                            codecName = codecName
                        )
                    }
                } else if (System.nanoTime() >= deadlineNs) {
                    break
                }
            }

            if (!rendered && pendingIndex >= 0) {
                if (fastKeyframeOnly || outputEos || isExport) {
                    didReleaseOutputBuffer = true
                    dec.releaseOutputBuffer(pendingIndex, true)
                    currentPtsUs = pendingPts
                    lastRenderedPtsUs = pendingPts
                    lastKeyframePtsUs = pendingPts
                    if (fastKeyframeOnly) {
                        lastFastSeekKeyframeUs = resolvedSyncUs
                    } else {
                        lastFastSeekKeyframeUs = -1L
                    }
                    rendered = true
                    lastRenderedLocalUs = localUs
                    isAccuratePausedFrameLatched = !fastKeyframeOnly
                    isCatchingUpFromSeek = false
                    prewarmStage = 3
                    seekState = SeekState(
                        lastTargetUs = localUs,
                        lastFast = fastKeyframeOnly,
                        outcome = SeekOutcome.REACHED,
                        lastRenderedPtsUs = pendingPts
                    )
                    notifyFirstFrame()
                } else if (shouldRenderFallbackFrameToPreventBlackScreen(lastRenderedPtsUs, hasPendingFrame = true)) {
                    // SurfaceTexture has no latched frame yet: render the latest decoded frame
                    // immediately to avoid a black screen, while keeping catch-up active to reach targetUs.
                    didReleaseOutputBuffer = true
                    dec.releaseOutputBuffer(pendingIndex, true)
                    currentPtsUs = pendingPts
                    lastRenderedPtsUs = pendingPts
                    isAccuratePausedFrameLatched = false
                    isCatchingUpFromSeek = true
                    seekState = SeekState(
                        lastTargetUs = localUs,
                        lastFast = false,
                        outcome = SeekOutcome.IN_PROGRESS,
                        lastRenderedPtsUs = pendingPts
                    )
                    notifyFirstFrame()
                    rendered = false
                } else {
                    // Silently drop intermediate frame before target in accurate seek:
                    // Keep isCatchingUpFromSeek = true to allow resumable forward catch-up on subsequent draws without flushing!
                    dec.releaseOutputBuffer(pendingIndex, false)
                    currentPtsUs = pendingPts
                    isAccuratePausedFrameLatched = false
                    isCatchingUpFromSeek = true
                    seekState = SeekState(
                        lastTargetUs = localUs,
                        lastFast = false,
                        outcome = SeekOutcome.IN_PROGRESS,
                        lastRenderedPtsUs = lastRenderedPtsUs
                    )
                    rendered = false
                }
                pendingIndex = -1
            }

            if (!rendered && fastKeyframeOnly && !outputEos) {
                var fallbackAttempts = 0
                var fallbackEosTryAgain = 0
                while (!rendered && fallbackAttempts < 18 && !outputEos) {
                    fallbackAttempts++
                    if (!inputEos) {
                        val inIdx = dec.dequeueInputBuffer(1_000L)
                        if (inIdx >= 0) {
                            val inBuf = dec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val sz = ext.readSampleData(inBuf, 0)
                                if (sz < 0) {
                                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEos = true
                                } else {
                                    dec.queueInputBuffer(inIdx, 0, sz, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                                    ext.advance()
                                }
                            }
                        }
                    }
                    val outIndex = dec.dequeueOutputBuffer(bufferInfo, 2_000L)
                    if (outIndex >= 0) {
                        fallbackEosTryAgain = 0
                        val pts = bufferInfo.presentationTimeUs
                        markDecodeProgress(pts)
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (isEos) {
                            recordOutputEos(pts, hasPayload = bufferInfo.size > 0)
                        }
                        if (isEos && bufferInfo.size == 0) {
                            dec.releaseOutputBuffer(outIndex, false)
                            break
                        }
                        didReleaseOutputBuffer = true
                        dec.releaseOutputBuffer(outIndex, true)
                        currentPtsUs = pts
                        lastRenderedPtsUs = pts
                        lastKeyframePtsUs = pts
                        lastFastSeekKeyframeUs = resolvedSyncUs
                        rendered = true
                        lastRenderedLocalUs = localUs
                        isAccuratePausedFrameLatched = false
                        isCatchingUpFromSeek = false
                        prewarmStage = 3
                        seekState = SeekState(
                            lastTargetUs = localUs,
                            lastFast = true,
                            outcome = SeekOutcome.REACHED,
                            lastRenderedPtsUs = bufferInfo.presentationTimeUs
                        )
                        notifyFirstFrame()
                        break
                    } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos) {
                        fallbackEosTryAgain++
                        if (fallbackEosTryAgain >= 15) {
                            recordOutputEos(-1L, hasPayload = false)
                            break
                        }
                    }
                }
            }

            if (!rendered && fastKeyframeOnly && outputEos && clipDurationUs > 0L) {
                try {
                    val safeTailUs = ((if (lastVideoPtsUs >= 0L) lastVideoPtsUs else clipDurationUs) - 100_000L).coerceAtLeast(0L)
                    ext.seekTo(safeTailUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val tailSyncUs = ext.sampleTime
                    dec.flush()
                    inputEos = false
                    outputEos = false
                    var tailAttempts = 0
                    var tailEosTryAgain = 0
                    while (!rendered && tailAttempts < 18 && !outputEos) {
                        tailAttempts++
                        var tailFed = 0
                        while (!inputEos && tailFed < 8) {
                            val inIdx = dec.dequeueInputBuffer(0L)
                            if (inIdx < 0) break
                            val inBuf = dec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val sz = ext.readSampleData(inBuf, 0)
                                if (sz < 0) {
                                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEos = true
                                } else {
                                    dec.queueInputBuffer(inIdx, 0, sz, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                                    ext.advance()
                                }
                            }
                            tailFed++
                        }
                        val outIndex = dec.dequeueOutputBuffer(bufferInfo, 2_000L)
                        if (outIndex >= 0) {
                            tailEosTryAgain = 0
                            val pts = bufferInfo.presentationTimeUs
                            markDecodeProgress(pts)
                            val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (isEos && bufferInfo.size == 0) {
                                outputEos = true
                                dec.releaseOutputBuffer(outIndex, false)
                                break
                            }
                            didReleaseOutputBuffer = true
                            dec.releaseOutputBuffer(outIndex, true)
                            currentPtsUs = pts
                            lastRenderedPtsUs = pts
                            lastKeyframePtsUs = pts
                            lastFastSeekKeyframeUs = if (tailSyncUs >= 0L) tailSyncUs else resolvedSyncUs
                            rendered = true
                            lastRenderedLocalUs = localUs
                            isAccuratePausedFrameLatched = false
                            isCatchingUpFromSeek = false
                            prewarmStage = 3
                            seekState = SeekState(
                                lastTargetUs = localUs,
                                lastFast = true,
                                outcome = SeekOutcome.REACHED,
                                lastRenderedPtsUs = pts
                            )
                            notifyFirstFrame()
                            break
                        } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos) {
                            tailEosTryAgain++
                            if (tailEosTryAgain >= 15) {
                                outputEos = true
                                break
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            if (rendered) {
                isCatchingUpFromSeek = false
                isAccuratePausedFrameLatched = !fastKeyframeOnly
                prewarmStage = 3
                lastRenderedLocalUs = localUs
                if (!fastKeyframeOnly) {
                    lastFastSeekKeyframeUs = -1L
                }
            } else {
                lastFastSeekKeyframeUs = -1L
                if (outputEos) {
                    if (lastRenderedPtsUs > lastVideoPtsUs) {
                        lastVideoPtsUs = lastRenderedPtsUs
                    }
                    isCatchingUpFromSeek = false
                    isAccuratePausedFrameLatched = !fastKeyframeOnly
                    prewarmStage = 3
                    lastRenderedLocalUs = localUs
                } else {
                    isCatchingUpFromSeek = true
                    isAccuratePausedFrameLatched = false
                }
            }
            val totalDurMs = SystemClock.elapsedRealtime() - t0
            PreviewEventLog.log(PreviewEventType.SEEK_RESULT, slot = slot, clipId = clip.id, arg0 = totalDurMs, arg1 = if (rendered) 1L else 0L, reason = "seekTo_rendered=$rendered")
            if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-7 rendered=$rendered target=$localUs")
            return rendered
        } catch (e: CodecStallException) {
            throw e
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.seekTo", e)
            val shouldRetrySw = isExport && allowSwRetry && !isSoftwareDecoderActive &&
                shouldPromoteToSoftwareForException(e)
            val recovered = recoverCodec(localUs, cause = e)
            if (shouldRetrySw && recovered) {
                return seekTo(
                    localUs = localUs,
                    fastKeyframeOnly = fastKeyframeOnly,
                    isExport = true,
                    exportFps = exportFps,
                    maxSliceMs = maxSliceMs,
                    allowSwRetry = false
                )
            }
            isCatchingUpFromSeek = false
            isAccuratePausedFrameLatched = false
            if (BuildConfig.DEBUG) android.util.Log.w("SEEKTRACE", "EXIT-8 rendered=false target=$localUs")
            return false
        } finally {
            if (pendingIndex >= 0) {
                try { dec.releaseOutputBuffer(pendingIndex, false) } catch (_: Exception) {}
            }
        }
    }

    private fun startFast() {
        // Disabled: Deterministic vsync-paced Case A drain handles 0.2x..10.0x without rogue background thread
        return
    }

    private fun stopFast() {
        fastRun = false
        fastTargetUs = -1L
        val th = fastThread
        fastThread = null
        if (th != null && th !== Thread.currentThread()) {
            try {
                th.interrupt()
                th.join(200)
            } catch (_: Exception) {}
        }
    }

    private fun hopToKeyframe(kfUs: Long): Boolean {
        val ext = extractor ?: return false
        val dec = codec ?: return false
        return try {
            ext.seekTo(kfUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            dec.flush()
            PreviewEventLog.log(PreviewEventType.FRAMESOURCE_FLUSH, slot = slot, clipId = clip.id, arg0 = kfUs, reason = "hopToKeyframe")
            PreviewEventLog.flushCounter.recordFlush("hopToKeyframe")
            inputEos = false
            outputEos = false
            currentPtsUs = kfUs
            lastSeekTargetUs = kfUs
            isAccuratePausedFrameLatched = false
            isCatchingUpFromSeek = false
            true
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.hopToKeyframe", e)
            false
        }
    }

    private fun feedInput(ext: MediaExtractor, dec: MediaCodec, max: Int): Int {
        var fed = 0
        while (!inputEos && fed < max) {
            val inIdx = dec.dequeueInputBuffer(0L)
            if (inIdx < 0) break
            val inBuf = dec.getInputBuffer(inIdx)
            if (inBuf != null) {
                inBuf.clear()
                val size = ext.readSampleData(inBuf, 0)
                if (size < 0) {
                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputEos = true
                } else {
                    dec.queueInputBuffer(inIdx, 0, size, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                    ext.advance()
                }
            }
            fed++
        }
        return fed
    }

    private fun decodeCatchUpSlice(
        targetUs: Long,
        ext: MediaExtractor,
        dec: MediaCodec,
        clipDurationUs: Long
    ): Boolean {
        val info = reusableBufferInfo
        val deadlineNs = System.nanoTime() + 22_000_000L // 22ms slice when paused settles accurate seeks 2-3x faster
        var reached = false
        var eosTryAgain = 0
        var decodedCount = 0L
        var pendingIdx = -1
        var pendingPts = -1L

        try {
            while (!reached && !outputEos && System.nanoTime() < deadlineNs) {
                // Burst feed input buffers
                var fed = 0
                while (!inputEos && fed < 16) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val size = ext.readSampleData(inBuf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                            ext.advance()
                        }
                    }
                    fed++
                }

                // Drain output buffers without wasting 1ms per empty dequeue after the first poll
                var firstDrain = true
                while (true) {
                    val outTimeoutUs = when {
                        inputEos -> 2_000L
                        firstDrain -> 1_000L
                        else -> 0L
                    }
                    firstDrain = false
                    val outIdx = dec.dequeueOutputBuffer(info, outTimeoutUs)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                        outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                    if (outIdx < 0) {
                        if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos) {
                            eosTryAgain++
                            if (eosTryAgain >= 15) {
                                recordOutputEos(-1L, hasPayload = false, pendingPtsUs = pendingPts)
                            }
                        }
                        break
                    }

                    eosTryAgain = 0
                    decodedCount++
                    val pts = info.presentationTimeUs
                    markDecodeProgress(pts)
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (isEos) {
                        recordOutputEos(pts, hasPayload = info.size > 0, pendingPtsUs = pendingPts)
                    }
                    if (isEos && info.size == 0) {
                        dec.releaseOutputBuffer(outIdx, false)
                        break
                    }
                    val atEnd = outputEos || (clipDurationUs > 0L && pts >= clipDurationUs - 85_000L)
                    currentPtsUs = pts

                    if (pts >= targetUs - 25_000L || atEnd) {
                        if (pendingIdx >= 0) {
                            dec.releaseOutputBuffer(pendingIdx, false)
                            pendingIdx = -1
                        }
                        didReleaseOutputBuffer = true
                        dec.releaseOutputBuffer(outIdx, true)
                        lastRenderedPtsUs = pts
                        lastKeyframePtsUs = pts
                        lastRenderedLocalUs = targetUs
                        isAccuratePausedFrameLatched = true
                        isCatchingUpFromSeek = false
                        prewarmStage = 3
                        seekState = SeekState(
                            lastTargetUs = targetUs,
                            lastFast = false,
                            outcome = SeekOutcome.REACHED,
                            lastRenderedPtsUs = pts
                        )
                        notifyFirstFrame()
                        reached = true
                        break
                    } else {
                        if (pendingIdx >= 0) {
                            dec.releaseOutputBuffer(pendingIdx, false)
                        }
                        pendingIdx = outIdx
                        pendingPts = pts
                    }
                }
            }

            if (!reached && pendingIdx >= 0) {
                if (outputEos || shouldRenderFallbackFrameToPreventBlackScreen(lastRenderedPtsUs, hasPendingFrame = true)) {
                    didReleaseOutputBuffer = true
                    dec.releaseOutputBuffer(pendingIdx, true)
                    currentPtsUs = pendingPts
                    lastRenderedPtsUs = pendingPts
                    notifyFirstFrame()
                    if (outputEos) {
                        if (pendingPts > lastVideoPtsUs) lastVideoPtsUs = pendingPts
                        lastKeyframePtsUs = pendingPts
                        lastRenderedLocalUs = targetUs
                        isAccuratePausedFrameLatched = true
                        isCatchingUpFromSeek = false
                        prewarmStage = 3
                        seekState = SeekState(
                            lastTargetUs = targetUs,
                            lastFast = false,
                            outcome = SeekOutcome.REACHED,
                            lastRenderedPtsUs = pendingPts
                        )
                        reached = true
                    }
                    pendingIdx = -1
                }
            }

            if (!reached && !outputEos && decodedCount == 0L) {
                consecutiveZeroOutputCalls++
                if (consecutiveZeroOutputCalls >= 8) {
                    consecutiveZeroOutputCalls = 0
                    recoverCodec(targetUs)
                    return false
                }
            }

            if (!reached) {
                if (outputEos) {
                    isCatchingUpFromSeek = false
                    isAccuratePausedFrameLatched = true
                    prewarmStage = 3
                    lastRenderedLocalUs = targetUs
                } else {
                    isCatchingUpFromSeek = true
                    seekState = seekState.copy(
                        lastTargetUs = targetUs,
                        lastFast = false,
                        outcome = SeekOutcome.IN_PROGRESS,
                        lastRenderedPtsUs = lastRenderedPtsUs
                    )
                }
            }
            return reached
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.decodeCatchUpSlice", e)
            recoverCodec(targetUs, cause = e)
            isCatchingUpFromSeek = false
            return false
        } finally {
            if (pendingIdx >= 0) {
                try { dec.releaseOutputBuffer(pendingIdx, false) } catch (_: Exception) {}
            }
        }
    }

    /**
     * Bounded forward decode slice used during active forward scrub / trim-handle drag.
     * Decodes smoothly through the current GOP with zero dec.flush() calls and renders
     * the latest decoded frame on every draw tick so long-GOP videos never freeze on a
     * single keyframe while dragging a trim handle forward.
     */
    private fun decodeForwardScrubSlice(
        targetUs: Long,
        ext: MediaExtractor,
        dec: MediaCodec,
        clipDurationUs: Long
    ): Boolean {
        val info = reusableBufferInfo
        val deadlineNs = System.nanoTime() + 12_000_000L // 12ms slice keeps UI/timeline at 60fps
        var pendingIdx = -1
        var pendingPts = -1L
        var reached = false
        var eosTryAgain = 0
        var decodedCount = 0L

        try {
            while (!reached && !outputEos && System.nanoTime() < deadlineNs) {
                var fed = 0
                while (!inputEos && fed < 16) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val size = ext.readSampleData(inBuf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                            ext.advance()
                        }
                    }
                    fed++
                }

                var first = true
                while (true) {
                    val outTimeoutUs = when {
                        inputEos -> 2_000L
                        first -> 1_500L
                        else -> 0L
                    }
                    val outIdx = dec.dequeueOutputBuffer(info, outTimeoutUs)
                    first = false
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                        outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                    if (outIdx < 0) {
                        if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos) {
                            eosTryAgain++
                            if (eosTryAgain >= 15) {
                                recordOutputEos(-1L, hasPayload = false, pendingPtsUs = pendingPts)
                            }
                        }
                        break
                    }

                    eosTryAgain = 0
                    decodedCount++
                    val pts = info.presentationTimeUs
                    markDecodeProgress(pts)
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (isEos) {
                        recordOutputEos(pts, hasPayload = info.size > 0, pendingPtsUs = pendingPts)
                    }
                    if (isEos && info.size == 0) {
                        dec.releaseOutputBuffer(outIdx, false)
                        reached = true
                        break
                    }
                    if (pendingIdx >= 0) {
                        dec.releaseOutputBuffer(pendingIdx, false)
                    }
                    pendingIdx = outIdx
                    pendingPts = pts
                    currentPtsUs = pts
                    if (pts >= targetUs - 15_000L || outputEos) {
                        reached = true
                        break
                    }
                }
            }

            if (pendingIdx >= 0) {
                didReleaseOutputBuffer = true
                dec.releaseOutputBuffer(pendingIdx, true)
                currentPtsUs = pendingPts
                lastRenderedPtsUs = pendingPts
                if (outputEos && pendingPts >= 0L && pendingPts > lastVideoPtsUs) {
                    lastVideoPtsUs = pendingPts
                }
                lastRenderedLocalUs = targetUs
                isAccuratePausedFrameLatched = false
                isCatchingUpFromSeek = !reached && !outputEos
                prewarmStage = 3
                seekState = SeekState(
                    lastTargetUs = targetUs,
                    lastFast = true,
                    outcome = if (reached || outputEos) SeekOutcome.REACHED else SeekOutcome.IN_PROGRESS,
                    lastRenderedPtsUs = pendingPts
                )
                notifyFirstFrame()
                pendingIdx = -1
                return true
            }

            if (decodedCount == 0L && !outputEos) {
                consecutiveZeroOutputCalls++
                if (consecutiveZeroOutputCalls >= 8) {
                    consecutiveZeroOutputCalls = 0
                    recoverCodec(targetUs)
                    return false
                }
            }

            if (outputEos) {
                recordOutputEos(-1L, hasPayload = false)
                isCatchingUpFromSeek = false
                prewarmStage = 3
                lastRenderedLocalUs = targetUs
                if (lastRenderedPtsUs >= 0L) {
                    seekState = SeekState(
                        lastTargetUs = targetUs,
                        lastFast = true,
                        outcome = SeekOutcome.REACHED,
                        lastRenderedPtsUs = lastRenderedPtsUs
                    )
                }
            } else {
                isCatchingUpFromSeek = true
            }
            return false
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.decodeForwardScrubSlice", e)
            recoverCodec(targetUs, cause = e)
            isCatchingUpFromSeek = false
            return false
        } finally {
            if (pendingIdx >= 0) {
                try { dec.releaseOutputBuffer(pendingIdx, false) } catch (_: Exception) {}
            }
        }
    }

    private fun decodeForwardFast(
        localUs: Long,
        ext: MediaExtractor,
        dec: MediaCodec,
        clipDurationUs: Long,
        isScrubbing: Boolean = false,
        mode: PlayMode = PlayMode.PLAYING
    ): Boolean {
        val info = reusableBufferInfo
        val deadlineNs = System.nanoTime() + decodeForwardBudgetNs(mode, isCatchingUp = isCatchingUpFromSeek)
        var pendingIdx = -1
        var pendingPts = -1L
        var reached = false
        var droppedCount = 0L
        var queuedCount = 0L
        var tryAgainCount = 0L
        var decodedCount = 0L

        var eosTryAgain = 0
        try {
            while (!reached && !outputEos) {
                // feed: queue bhari rakho
                var fed = 0
                while (!inputEos && fed < 24) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val size = ext.readSampleData(inBuf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, ext.sampleTime.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                            ext.advance()
                        }
                    }
                    fed++
                }
                queuedCount += fed

                // drain: beech ke frames drop, sirf latest hold
                var first = true
                while (true) {
                    val outTimeoutUs = when {
                        inputEos -> 2_000L
                        first && pendingIdx < 0 -> 1_000L
                        else -> 0L
                    }
                    val outIdx = dec.dequeueOutputBuffer(info, outTimeoutUs)
                    first = false
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                        outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                    if (outIdx < 0) {
                        if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            tryAgainCount++
                            if (inputEos) {
                                eosTryAgain++
                                if (eosTryAgain >= 15) {
                                    recordOutputEos(-1L, hasPayload = false, pendingPtsUs = pendingPts)
                                }
                            }
                        }
                        break
                    }

                    eosTryAgain = 0
                    decodedCount++
                    val pts = info.presentationTimeUs
                    markDecodeProgress(pts)
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (isEos) {
                        recordOutputEos(pts, hasPayload = info.size > 0, pendingPtsUs = pendingPts)
                    }
                    if (isEos && info.size == 0) {
                        dec.releaseOutputBuffer(outIdx, false)
                        droppedCount++
                        reached = true
                        break
                    }
                    if (pendingIdx >= 0) {
                        dec.releaseOutputBuffer(pendingIdx, false)
                        droppedCount++
                    }
                    pendingIdx = outIdx
                    pendingPts = pts
                    if (isEos || pendingPts >= localUs - 15_000L) {
                        reached = true
                        break
                    }
                }
                if (!reached && System.nanoTime() >= deadlineNs) break
            }

            if (pendingIdx >= 0) {
                val atEnd = outputEos || (clipDurationUs > 0L && pendingPts >= clipDurationUs - 85_000L)
                val staleOnScreenScene = lastRenderedPtsUs != -1L &&
                    (lastRenderedPtsUs < pendingPts - 2_000_000L || lastRenderedPtsUs > localUs + 500_000L)
                val isSilentCatchUpFrame = !isScrubbing && isCatchingUpFromSeek && !reached && !atEnd &&
                    lastRenderedPtsUs != -1L && !staleOnScreenScene && pendingPts < localUs - 150_000L
                if (isSilentCatchUpFrame) {
                    // Still catching up from an earlier sync frame to the current playhead target:
                    // advance decoder state silently instead of rendering intermediate frames,
                    // preventing visible 2-3s Fast Forward bursts after seek/trim.
                    dec.releaseOutputBuffer(pendingIdx, false)
                    droppedCount++
                    currentPtsUs = pendingPts
                    pendingIdx = -1
                    queuedCount += feedInput(ext, dec, 20)
                    return false
                }

                didReleaseOutputBuffer = true
                dec.releaseOutputBuffer(pendingIdx, true)   // har tick par max 1 frame render
                currentPtsUs = pendingPts
                lastRenderedPtsUs = pendingPts
                lastRenderedLocalUs = localUs
                if (reached || atEnd) isAccuratePausedFrameLatched = !isScrubbing
                if (reached || currentPtsUs >= localUs - 50_000L || atEnd) {
                    isCatchingUpFromSeek = false
                }
                if (atEnd) prewarmStage = 3
                queuedCount += feedInput(ext, dec, 20)   // keep hardware pipeline fed without premature EOS over-queuing
                notifyFirstFrame()
                pendingIdx = -1
                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && mode == PlayMode.PLAYING) {
                    PacePerfTracker.onDecoderFrameAtResult(
                        rendered = true,
                        dropped = droppedCount,
                        queued = queuedCount,
                        tryAgain = tryAgainCount,
                        decodedThisCall = decodedCount,
                        mode = mode
                    )
                }
                return true
            }
            if (pendingIdx < 0) {
                queuedCount += feedInput(ext, dec, 20)
            }
            if (decodedCount == 0L && !outputEos) {
                consecutiveZeroOutputCalls++
                if (consecutiveZeroOutputCalls >= 24) {
                    consecutiveZeroOutputCalls = 0
                    PreviewEventLog.log(
                        PreviewEventType.SEEK_RESULT,
                        slot = slot,
                        clipId = clip.id,
                        arg0 = localUs,
                        arg1 = currentPtsUs,
                        reason = "decodeForwardFast_stall_recover"
                    )
                    recoverCodec(localUs, promoteToSoftware = !isSoftwareDecoderActive)
                    return false
                }
            }
            if (outputEos) {
                isCatchingUpFromSeek = false
                isAccuratePausedFrameLatched = !isScrubbing
                prewarmStage = 3
                lastRenderedLocalUs = localUs
            }
            return false
        } finally {
            if (pendingIdx >= 0) {
                try {
                    dec.releaseOutputBuffer(pendingIdx, false)
                    droppedCount++
                } catch (_: Exception) {}
            }
            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && mode == PlayMode.PLAYING && !didReleaseOutputBuffer) {
                PacePerfTracker.onDecoderFrameAtResult(
                    rendered = false,
                    dropped = droppedCount,
                    queued = queuedCount,
                    tryAgain = tryAgainCount,
                    decodedThisCall = decodedCount,
                    mode = mode
                )
            }
        }
    }

    fun frameAt(
        localUs: Long,
        isScrubbing: Boolean = false,
        isPaused: Boolean = false,
        mode: PlayMode = if (isPaused) PlayMode.PAUSED else if (isScrubbing) PlayMode.SCRUBBING else PlayMode.PLAYING
    ): Boolean {
        didReleaseOutputBuffer = false
        if (isDirectStillSource) {
            if (!directStillUploaded || prewarmStage < 3) {
                return startCodecAndSeek(localUs)
            }
            lastRenderedLocalUs = localUs
            isCatchingUpFromSeek = false
            isAccuratePausedFrameLatched = true
            prewarmStage = 3
            return false
        }
        checkCatchUpTimeout()
        if (isScrubbing || (lastRenderedLocalUs != -1L && kotlin.math.abs(localUs - lastRenderedLocalUs) > 15_000L)) {
            isAccuratePausedFrameLatched = false
        }
        val ext = extractor ?: return false
        val dec = codec ?: return false
        val clipDurationUs = effectiveMediaDurationUs
        val isNearClipEnd = clipDurationUs > 0L && localUs >= clipDurationUs - 85_000L

        try {
            // Hot path for PLAYING mode: preserve 100% existing logic and PacePerf numbers
            if (mode == PlayMode.PLAYING) {
                lastScrubTargetUs = -1L
                lastScrubDirection = 0
                lastActivePlayCallMs = SystemClock.elapsedRealtime()

                if (pendingWatchdogSwPromotion || previewDecodeWatchdog.evaluateNow()) {
                    pendingWatchdogSwPromotion = false
                    previewDecodeWatchdog.reset()
                    promoteToSoftwareDecoder(localUs, "preview_play_watchdog_stall")
                    return false
                }
                if (!previewDecodeWatchdog.isRunning && !outputEos) {
                    previewDecodeWatchdog.start(CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS)
                }

                val inTargetWindow = shouldReusePreviousFrame(lastRenderedPtsUs, localUs, frameDurationUs, mode)
                val holdSlightlyAhead = shouldHoldSlightlyAheadFrameDuringPlay(
                    lastRenderedPtsUs = lastRenderedPtsUs,
                    localUs = localUs,
                    lastRenderedLocalUs = lastRenderedLocalUs,
                    frameDurationUs = frameDurationUs
                )
                val atClipEnd = isNearClipEnd && lastRenderedPtsUs != -1L &&
                    (outputEos || lastRenderedPtsUs >= clipDurationUs - 85_000L) &&
                    localUs >= clipDurationUs - 500_000L
                if (!isScrubbing && !isCatchingUpFromSeek && (inTargetWindow || holdSlightlyAhead || atClipEnd)) {
                    if (atClipEnd && outputEos) {
                        previewDecodeWatchdog.reset()
                    } else {
                        previewDecodeWatchdog.markProgress()
                    }
                    prewarmStage = 3
                    lastRenderedLocalUs = localUs
                    PreviewEventLog.log(PreviewEventType.SEEK_RESULT, slot = slot, clipId = clip.id, arg0 = localUs, arg1 = lastRenderedPtsUs, reason = "frameAt_coalesced_skip")
                    if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                        PacePerfTracker.onDecoderFrameAtResult(
                            rendered = false,
                            dropped = 0L,
                            queued = 0L,
                            tryAgain = 0L,
                            decodedThisCall = 0L,
                            mode = mode
                        )
                    }
                    return true
                }

                val isInitial = lastRenderedPtsUs == -1L
                val backwardJumpTolUs = maxOf(frameDurationUs, 40_000L)
                val isBackwardJump = currentPtsUs != -1L && localUs < currentPtsUs - backwardJumpTolUs
                val forwardJumpThresholdUs = maxOf(900_000L, (650_000L * effSpeed).toLong())
                val isForwardJump = currentPtsUs != -1L && (localUs > currentPtsUs + forwardJumpThresholdUs)

                if ((isCatchingUpFromSeek || isForwardJump) && !isInitial && !isBackwardJump) {
                    val keyframes = getKeyframes()
                    val syncFramePtsUs = if (keyframes != null && keyframes.isNotEmpty()) {
                        msToUs(com.flowcut.app.storage.KeyframeIndex.findClosestKeyframeAtOrBefore(keyframes, usToMs(localUs)))
                    } else null
                    if (shouldContinueSameGopDuringPlay(
                            localUs = localUs,
                            currentPtsUs = currentPtsUs,
                            lastSeekTargetUs = lastSeekTargetUs,
                            lastFastSeekKeyframeUs = lastFastSeekKeyframeUs,
                            isCatchingUpFromSeek = isCatchingUpFromSeek,
                            outputEos = outputEos,
                            inputEos = inputEos,
                            syncFramePtsUs = syncFramePtsUs,
                            keyframeIntervalUs = keyframeIntervalUs
                        )
                    ) {
                        if (!isCatchingUpFromSeek) {
                            isCatchingUpFromSeek = true
                            lastSeekTargetUs = localUs
                        }
                        inActiveDecodeCall = true
                        return try {
                            decodeForwardFast(localUs, ext, dec, clipDurationUs, isScrubbing = false, mode = mode)
                        } finally {
                            inActiveDecodeCall = false
                        }
                    }
                }

                val lastKnownUs = if (lastRenderedPtsUs != -1L) lastRenderedPtsUs else currentPtsUs
                val eosDrained = !atClipEnd && lastKnownUs != -1L && (
                    (outputEos && (localUs < lastKnownUs - 100_000L || localUs > lastKnownUs + 250_000L)) ||
                    (inputEos && localUs < lastKnownUs - 100_000L)
                )
                val needsSeek = isInitial || isBackwardJump || isForwardJump || eosDrained

                if (needsSeek) {
                    val reasonStr = when {
                        isInitial -> "isInitial"
                        isBackwardJump -> "isBackwardJump"
                        isForwardJump -> "isForwardJump"
                        eosDrained -> "eosDrained"
                        else -> "other"
                    }
                    PreviewEventLog.log(PreviewEventType.SEEK_ENTER, slot = slot, clipId = clip.id, arg0 = localUs, arg1 = currentPtsUs, reason = "frameAt_needsSeek_$reasonStr")
                    stopFast()
                    lastForwardKeyframeHopUs = -1L
                    // Keep GL-thread seek slice under 1 vsync (14ms) during active PLAYING so multi-layer PIP
                    // compositing never stalls; any remaining GOP frames finish via resumable catch-up.
                    inActiveDecodeCall = true
                    val didRender = try {
                        seekTo(localUs, fastKeyframeOnly = false, maxSliceMs = 14L)
                    } finally {
                        inActiveDecodeCall = false
                    }
                    if (didRender) {
                        lastRenderedLocalUs = localUs
                        isAccuratePausedFrameLatched = true
                    }
                    if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                        PacePerfTracker.onDecoderFrameAtResult(
                            rendered = didRender,
                            dropped = 0L,
                            queued = 0L,
                            tryAgain = 0L,
                            decodedThisCall = if (didRender) 1L else 0L,
                            mode = mode
                        )
                    }
                    return didRender
                }

                inActiveDecodeCall = true
                return try {
                    decodeForwardFast(localUs, ext, dec, clipDurationUs, isScrubbing = false, mode = mode)
                } finally {
                    inActiveDecodeCall = false
                }
            }

            // PAUSED / SCRUBBING / FLINGING modes: disarm active-playback watchdog so idle never trips it.
            previewDecodeWatchdog.reset()
            pendingWatchdogSwPromotion = false

            // PAUSED and SCRUBBING modes: evaluate through pure SeekDecisionEngine
            val isForwardScrub = if (isScrubbing) {
                val halfFrameDirUs = (frameDurationUs / 2L).coerceAtLeast(16_000L)
                if (lastScrubTargetUs != -1L) {
                    when {
                        localUs > lastScrubTargetUs + 1_000L -> lastScrubDirection = 1
                        localUs < lastScrubTargetUs - 1_000L -> lastScrubDirection = -1
                    }
                } else if (currentPtsUs != -1L && localUs > currentPtsUs + halfFrameDirUs) {
                    lastScrubDirection = 1
                } else {
                    lastScrubDirection = 0
                }
                lastScrubTargetUs = localUs
                lastScrubDirection > 0
            } else {
                lastScrubTargetUs = -1L
                lastScrubDirection = 0
                false
            }

            val keyframes = getKeyframes()
            val syncFramePtsUs = if (keyframes != null && keyframes.isNotEmpty()) {
                val targetMs = localUs / 1000L
                com.flowcut.app.storage.KeyframeIndex.findClosestKeyframeAtOrBefore(keyframes, targetMs) * 1000L
            } else null

            if (lastSeekTargetUs != localUs) {
                seekConsecutiveNoProgress = 0
                lastSeekTargetUs = localUs
                lastSeekAttemptPtsUs = currentPtsUs
                didAttemptNoProgressRecovery = false
            } else if (currentPtsUs != -1L && currentPtsUs == lastSeekAttemptPtsUs) {
                seekConsecutiveNoProgress++
            } else {
                seekConsecutiveNoProgress = 0
                lastSeekAttemptPtsUs = currentPtsUs
            }

            val decoderAtEosForTarget = outputEos ||
                (inputEos && (currentPtsUs == -1L || localUs < currentPtsUs - frameDurationUs))

            val isAtClipTail = isAtConfirmedClipTail(
                localUs = localUs,
                lastRenderedPtsUs = lastRenderedPtsUs,
                lastVideoPtsUs = lastVideoPtsUs,
                clipDurationUs = clipDurationUs,
                frameDurationUs = frameDurationUs,
                outputEos = outputEos
            )

            val decision = SeekDecisionEngine.evaluate(
                targetUs = localUs,
                currentPtsUs = currentPtsUs,
                lastRenderedPtsUs = lastRenderedPtsUs,
                state = seekState.copy(consecutiveNoProgressAttempts = seekConsecutiveNoProgress),
                frameDurationUs = frameDurationUs,
                isScrubbing = isScrubbing,
                isPaused = isPaused,
                isCatchingUpFromSeek = isCatchingUpFromSeek,
                syncFramePtsUs = syncFramePtsUs,
                isEos = decoderAtEosForTarget,
                isForwardScrub = isForwardScrub,
                isAtClipTail = isAtClipTail
            )

            when (decision.action) {
                SeekAction.ACCEPT_CURRENT -> {
                    if (decision.reason == "no_progress_guard_tripped") {
                        val farFromTarget = lastRenderedPtsUs != -1L && abs(localUs - lastRenderedPtsUs) > 200_000L
                        if (lastRenderedPtsUs == -1L || (!outputEos && !didAttemptNoProgressRecovery && farFromTarget)) {
                            // Recover a silently wedged decoder instead of permanently freezing on a stale frame.
                            didAttemptNoProgressRecovery = true
                            seekConsecutiveNoProgress = 0
                            lastSeekAttemptPtsUs = -1L
                            recoverCodec(localUs)
                            return false
                        }
                        if (acceptedTargetUs != localUs) {
                            acceptedTargetUs = localUs
                            android.util.Log.w("PreviewErr", "seek accepted last available frame")
                            seekState = seekState.copy(
                                lastTargetUs = localUs,
                                lastFast = isScrubbing,
                                outcome = SeekOutcome.BEST_EFFORT,
                                lastRenderedPtsUs = lastRenderedPtsUs
                            )
                            isWaitingForFrame = false
                            onSeekAcceptedLastFrame?.invoke()
                        }
                        if (!isScrubbing) {
                            isAccuratePausedFrameLatched = true
                        }
                    } else if (isPaused && !isScrubbing) {
                        isAccuratePausedFrameLatched = true
                    }
                    isCatchingUpFromSeek = false
                    prewarmStage = 3
                    lastRenderedLocalUs = localUs
                    PreviewEventLog.log(
                        PreviewEventType.SEEK_RESULT,
                        slot = slot,
                        clipId = clip.id,
                        arg0 = localUs,
                        arg1 = lastRenderedPtsUs,
                        reason = "accept_${decision.reason}"
                    )
                    return true
                }
                SeekAction.RENDER_NEAREST_SYNC -> {
                    PreviewEventLog.log(
                        PreviewEventType.SEEK_ENTER,
                        slot = slot,
                        clipId = clip.id,
                        arg0 = localUs,
                        arg1 = currentPtsUs,
                        reason = "render_sync"
                    )
                    stopFast()
                    val didRender = seekTo(localUs, fastKeyframeOnly = true)
                    if (didRender) {
                        lastRenderedLocalUs = localUs
                    }
                    return didRender
                }
                SeekAction.RESUME_CATCHUP -> {
                    PreviewEventLog.log(
                        PreviewEventType.SEEK_ENTER,
                        slot = slot,
                        clipId = clip.id,
                        arg0 = localUs,
                        arg1 = currentPtsUs,
                        reason = "resume_catchup_${decision.reason}"
                    )
                    isCatchingUpFromSeek = true
                    lastSeekTargetUs = localUs
                    return if (isScrubbing) {
                        decodeForwardScrubSlice(localUs, ext, dec, clipDurationUs)
                    } else {
                        decodeCatchUpSlice(localUs, ext, dec, clipDurationUs)
                    }
                }
                SeekAction.FLUSH_AND_SEEK -> {
                    PreviewEventLog.log(
                        PreviewEventType.SEEK_ENTER,
                        slot = slot,
                        clipId = clip.id,
                        arg0 = localUs,
                        arg1 = currentPtsUs,
                        reason = "flush_seek_${decision.reason}"
                    )
                    stopFast()
                    lastForwardKeyframeHopUs = -1L
                    seekConsecutiveNoProgress = 0
                    lastSeekAttemptPtsUs = -1L
                    val didRender = seekTo(localUs, fastKeyframeOnly = false)
                    if (didRender) {
                        lastRenderedLocalUs = localUs
                    }
                    return didRender
                }
            }
        } catch (e: Exception) {
            PreviewEventLog.logSwallowedException("FrameSource.frameAt", e)
            recoverCodec(localUs, cause = e)
            isCatchingUpFromSeek = false
            return false
        }
    }

    /**
     * Dedicated 100% frame-accurate offline export decoder.
     * Never skips to visual burst, silently discards frames until targetUs, never renders empty
     * EOS buffers to the SurfaceTexture, and returns true ONLY when a real video frame is released
     * with render=true (guaranteeing FrameGate receives onFrameAvailable).
     */
    fun frameAtExport(localUs: Long, exportFps: Int = 30): Boolean {
        if (isDirectStillSource) {
            if (!directStillUploaded || prewarmStage < 3) {
                val ok = renderDirectStillInternal(targetUs = localUs, forceRender = true)
                if (ok) exportFirstFrameReported = true
                return ok
            }
            if (!exportFirstFrameReported) {
                exportFirstFrameReported = true
                lastRenderedLocalUs = localUs
                return true
            }
            lastRenderedLocalUs = localUs
            currentPtsUs = 0L
            lastRenderedPtsUs = 0L
            return false
        }
        val ext = extractor ?: return false
        val dec = codec ?: return false

        var pendingIndex = -1
        var pendingPts = -1L
        try {
            if (ExportDecodePolicy.shouldReuseLatchedFrame(
                    localUs = localUs,
                    lastRenderedPtsUs = lastRenderedPtsUs,
                    lastRenderedLocalUs = lastRenderedLocalUs,
                    frameDurationUs = frameDurationUs,
                    exportFps = exportFps,
                    outputEos = outputEos
                )
            ) {
                return false
            }

            if (ExportDecodePolicy.shouldSeekBeforeForwardDecode(
                    localUs = localUs,
                    lastRenderedPtsUs = lastRenderedPtsUs,
                    currentPtsUs = currentPtsUs,
                    frameDurationUs = frameDurationUs,
                    exportFps = exportFps,
                    outputEos = outputEos
                )
            ) {
                return seekTo(localUs, fastKeyframeOnly = false, isExport = true, exportFps = exportFps)
            }

            val bufferInfo = reusableBufferInfo
            val tolUs = ExportDecodePolicy.prerollToleranceUs(frameDurationUs, exportFps)
            val maxAttempts = ExportDecodePolicy.exportMaxDecodeAttempts(frameDurationUs, exportFps)
            var attempts = 0
            var eosTryAgain = 0
            var lastOutputProgressMs = SystemClock.elapsedRealtime()
            val exportStallLimitMs = if (isSoftwareDecoderActive) {
                CodecWatchdog.EXPORT_SW_LOW_MEM_STALL_THRESHOLD_MS
            } else {
                CodecWatchdog.EXPORT_HW_STALL_THRESHOLD_MS
            }

            while (attempts < maxAttempts && !outputEos) {
                attempts++

                // Burst-feed up to 4 input packets so high-speed / B-frame streams never starve
                var fed = 0
                while (!inputEos && fed < 4) {
                    val inIndex = dec.dequeueInputBuffer(if (fed == 0) 2_000L else 0L)
                    if (inIndex >= 0) {
                        val inBuf = dec.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = ext.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                dec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                dec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    sampleSize,
                                    ext.sampleTime.coerceAtLeast(0L),
                                    mapExtractorFlagsToCodecFlags(ext.sampleFlags)
                                )
                                ext.advance()
                            }
                        }
                        fed++
                    } else {
                        break
                    }
                }

                val outIndex = dec.dequeueOutputBuffer(bufferInfo, 5_000L)
                if (outIndex >= 0) {
                    eosTryAgain = 0
                    lastOutputProgressMs = SystemClock.elapsedRealtime()
                    val pts = bufferInfo.presentationTimeUs
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (isEos) {
                        recordOutputEos(pts, hasPayload = bufferInfo.size > 0, pendingPtsUs = pendingPts)
                    }

                    // Critical: NEVER call releaseOutputBuffer(outIndex, true) on a 0-byte EOS buffer —
                    // SurfaceTexture will never fire onFrameAvailable and FrameGate would time out!
                    if (isEos && bufferInfo.size == 0) {
                        dec.releaseOutputBuffer(outIndex, false)
                        break
                    }

                    if (pts >= localUs - tolUs || outputEos) {
                        if (pendingIndex >= 0) {
                            dec.releaseOutputBuffer(pendingIndex, false)
                            pendingIndex = -1
                        }
                        didReleaseOutputBuffer = true
                        dec.releaseOutputBuffer(outIndex, true)
                        currentPtsUs = pts
                        lastRenderedPtsUs = pts
                        lastRenderedLocalUs = localUs
                        markDecodeProgress(pts)
                        return true
                    } else {
                        if (pendingIndex >= 0) {
                            dec.releaseOutputBuffer(pendingIndex, false)
                        }
                        pendingIndex = outIndex
                        pendingPts = pts
                        currentPtsUs = pts
                        markDecodeProgress(pts)
                    }
                } else {
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos) {
                        eosTryAgain++
                        if (eosTryAgain >= 40) {
                            recordOutputEos(-1L, hasPayload = false, pendingPtsUs = pendingPts)
                            break
                        }
                    }
                    val stalledMs = SystemClock.elapsedRealtime() - lastOutputProgressMs
                    if (stalledMs >= exportStallLimitMs) {
                        if (pendingIndex >= 0) {
                            try { dec.releaseOutputBuffer(pendingIndex, false) } catch (_: Throwable) {}
                            pendingIndex = -1
                        }
                        if (!isSoftwareDecoderActive &&
                            promoteToSoftwareDecoder(localUs, "export_decode_stall")
                        ) {
                            return seekTo(
                                localUs = localUs,
                                fastKeyframeOnly = false,
                                isExport = true,
                                exportFps = exportFps,
                                allowSwRetry = false
                            )
                        }
                        throw CodecStallException(
                            stage = "FrameSource.frameAtExport",
                            stalledMs = stalledMs,
                            codecName = codecName
                        )
                    }
                }
            }

            // If we hit EOS or attempt cap while holding a valid decoded frame, render it now
            // so the clip tail always shows its final valid frame rather than freezing earlier.
            if (pendingIndex >= 0) {
                didReleaseOutputBuffer = true
                dec.releaseOutputBuffer(pendingIndex, true)
                pendingIndex = -1
                currentPtsUs = pendingPts
                lastRenderedPtsUs = pendingPts
                lastRenderedLocalUs = localUs
                return true
            }
        } catch (e: CodecStallException) {
            if (pendingIndex >= 0) {
                try { dec.releaseOutputBuffer(pendingIndex, false) } catch (_: Throwable) {}
            }
            throw e
        } catch (e: Exception) {
            if (pendingIndex >= 0) {
                try { dec.releaseOutputBuffer(pendingIndex, false) } catch (_: Throwable) {}
            }
            PreviewEventLog.logSwallowedException("FrameSource.frameAtExport", e)
            if (shouldPromoteToSoftwareForException(e) && !isSoftwareDecoderActive &&
                promoteToSoftwareDecoder(localUs, "export_codec_exception_${e.javaClass.simpleName}")
            ) {
                return seekTo(
                    localUs = localUs,
                    fastKeyframeOnly = false,
                    isExport = true,
                    exportFps = exportFps,
                    allowSwRetry = false
                )
            }
            return false
        }
        return false
    }

    /**
     * Release decoders on background thread (Section 19.7) so GL thread is never blocked.
     * Note: Do NOT call surface.release() here as it invalidates the underlying SurfaceTexture's connection.
     * Set synchronous = true when tearing down decoders to be immediately recreated on the same SurfaceTexture.
     */
    fun release(synchronous: Boolean = false) {
        val t0 = SystemClock.elapsedRealtime()
        stopFast()
        previewDecodeWatchdog.reset()
        pendingWatchdogSwPromotion = false
        inActiveDecodeCall = false
        lastActivePlayCallMs = 0L
        forceSoftwareDecoder = false
        isSoftwareDecoderActive = false
        lastHopKfUs = -1L
        val oldCodec = codec
        val oldExt = extractor
        val oldSurface = surface

        codec = null
        extractor = null
        surface = null
        videoFormat = null
        videoTrackIndex = -1
        isPrepared = false
        inputEos = false
        outputEos = false
        currentPtsUs = -1L
        lastRenderedPtsUs = -1L
        lastFastSeekKeyframeUs = -1L
        extractorRewoundSinceDecode = false
        lastVideoPtsUs = -1L
        lastSeekTargetUs = -1L
        prewarmSeekSyncUs = -1L
        lastKeyframePtsUs = -1L
        lastRenderedLocalUs = -1L
        isAccuratePausedFrameLatched = false
        isCatchingUpFromSeek = false
        catchUpStartMs = 0L
        lastCatchUpProgressPtsUs = -1L
        lastCatchUpProgressMs = 0L
        consecutiveZeroOutputCalls = 0
        lastScrubTargetUs = -1L
        lastScrubDirection = 0
        didAttemptNoProgressRecovery = false
        lastForwardKeyframeHopUs = -1L
        prewarmStage = 0
        mediaDurationUs = -1L
        didReleaseOutputBuffer = false
        directStillUploaded = false
        exportFirstFrameReported = false
        seekState = SeekState()
        seekConsecutiveNoProgress = 0
        lastSeekAttemptPtsUs = -1L

        val task = Runnable {
            try {
                oldCodec?.stop()
            } catch (e: Throwable) {
                PreviewEventLog.logSwallowedException("FrameSource.release_stop", e)
            }
            try {
                if (oldCodec != null) {
                    oldCodec.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, clip.id)
                }
            } catch (e: Throwable) {
                PreviewEventLog.logSwallowedException("FrameSource.release_codec", e)
            }
            try {
                if (oldSurface != null) {
                    synchronized(surfaceLock) {
                        oldSurface.release()
                    }
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, clip.id)
                }
            } catch (e: Throwable) {
                PreviewEventLog.logSwallowedException("FrameSource.release_surface", e)
            }
            try {
                if (oldExt != null) {
                    oldExt.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, clip.id)
                }
            } catch (e: Throwable) {
                PreviewEventLog.logSwallowedException("FrameSource.release_ext", e)
            }
            val durMs = SystemClock.elapsedRealtime() - t0
            PreviewEventLog.log(PreviewEventType.FRAMESOURCE_RELEASE, slot = slot, clipId = clip.id, arg0 = durMs, reason = "release_done(sync=$synchronous)")
        }

        // Never block the Main/UI thread on synchronous MediaCodec.stop()/release() Binder IPC.
        if (synchronous && !isMainThread()) {
            task.run()
        } else {
            try {
                releaseExecutor.execute(task)
            } catch (_: Throwable) {
                if (!isMainThread()) task.run()
            }
        }
    }
}
