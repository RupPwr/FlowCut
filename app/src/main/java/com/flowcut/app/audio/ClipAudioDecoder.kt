package com.flowcut.app.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.time.AUDIO_FRAMES_PER_MS
import com.flowcut.app.core.time.US_PER_MS
import com.flowcut.app.core.time.usToAudioFrames
import com.flowcut.app.storage.StillClipMediaDecoder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Hardware/Codec2 audio decoder with a decoupled async background producer and bounded
 * circular ring buffer.
 *
 * Architecture guarantees:
 * - Rule R10: Zero heap allocations, zero disk I/O, and zero MediaCodec/MediaExtractor calls
 *   on the real-time 10 ms FlowCut-Audio thread ([read] / [readResampled] only touch the
 *   pre-filled ring buffer under an ultra-short [ringLock] held for < 10 µs).
 * - Multi-stream stability: Main Clip + 4 PIP Video Clips + Audio overlays decode & pre-buffer
 *   ~1.0–1.5 s ahead in parallel on a bounded shared background pool with real MediaCodec wait
 *   timeouts, eliminating AudioTrack underruns, AudioClock stalls, and flush-thrash loops.
 * - Accurate preroll-trimmed seeking: Discards SEEK_TO_PREVIOUS_SYNC preroll PCM before the
 *   requested target frame so every seek lands sample-accurately on target instead of drifting.
 * - Offline export fidelity: [readSynchronous] and [readResampledSynchronous] remain 100%
 *   synchronous and exact sample-accurate on original media.
 * - Bounded memory (~1.1 MB ring buffer per streaming instance) preventing OOM.
 */
class ClipAudioDecoder(
    val filePath: String,
    private val initialTargetFrame: Long = 0L
) {

    constructor(clip: Clip, initialTargetFrame: Long = 0L) : this(clip.path, initialTargetFrame)

    /** Primitive block sequence stamp updated lock-free on the real-time audio thread (zero boxing). */
    @Volatile
    var lastUsedBlockSeq: Long = 0L

    companion object {
        const val TARGET_SAMPLE_RATE = 48000
        const val TARGET_CHANNELS = 2
        // Circular buffer holds 131,072 stereo frames (~2.73 seconds at 48kHz)
        const val BUFFER_FRAMES = 131072
        const val BUFFER_MASK = BUFFER_FRAMES - 1
        const val BUFFER_SAMPLES = BUFFER_FRAMES * TARGET_CHANNELS
        const val PREFILL_FRAMES = 48000 // 1.0 second lookahead
        const val REFILL_LOW_WATER_FRAMES = 36000 // Trigger async refill below 0.75 s lookahead
        const val SEEK_JUMP_THRESHOLD_FRAMES = 48000L // Forward gap > 1.0 s triggers async seek
        // Tolerance (50 ms at 48kHz) for AAC/Opus packet-boundary or edit-list offsets where
        // MediaExtractor SEEK_TO_PREVIOUS_SYNC + MediaCodec first decoded PTS lands slightly after targetFrame.
        const val AUDIO_START_ALIGNMENT_TOL_FRAMES = 2400L
        private const val SEEK_LEAD_IN_FRAMES = 960L // Keep 20 ms lead-in before target frame
        private const val STAGING_FRAMES = 2048 // ~42 ms off-lock decode staging chunk
        private const val DECODE_TIMEOUT_US = 0L
        private const val BG_DECODE_TIMEOUT_US = 4_000L
        private const val PCM_24BIT_PACKED = 21 // AudioFormat.ENCODING_PCM_24BIT_PACKED (API 31+)
        private const val PCM_32BIT = 22        // AudioFormat.ENCODING_PCM_32BIT (API 31+)

        private val decodeThreadCounter = AtomicInteger(1)
        // Bounded shared pool scaled to 4..6 threads to service Main + 4 PIPs + 4 Audio tracks
        // (up to 9 simultaneous compressed audio streams) in parallel without ring-buffer starvation.
        private val backgroundDecodePool = Executors.newFixedThreadPool(
            com.flowcut.app.engine.LoadScalingPolicy.computeAudioPoolThreads(Runtime.getRuntime().availableProcessors())
        ) { runnable ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
                } catch (_: Throwable) {}
                runnable.run()
            }, "FlowCut-AudioDecode-${decodeThreadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }

        fun framesToUs(frames: Long): Long = Math.floorDiv(frames * US_PER_MS, AUDIO_FRAMES_PER_MS)

        /**
         * Returns true when [targetFrame] is at or past [curStart], OR sits within the bounded
         * AAC/Opus packet-alignment tolerance of an already-completed seek anchored at [anchoredTargetFrame].
         */
        fun isWithinAlignedStart(
            targetFrame: Long,
            curStart: Long,
            anchoredTargetFrame: Long
        ): Boolean {
            val clamped = maxOf(0L, targetFrame)
            if (clamped >= curStart) return true
            val startGap = curStart - clamped
            return startGap <= AUDIO_START_ALIGNMENT_TOL_FRAMES &&
                anchoredTargetFrame >= 0L &&
                kotlin.math.abs(anchoredTargetFrame - clamped) <= AUDIO_START_ALIGNMENT_TOL_FRAMES
        }

        /**
         * Pure range-coverage predicate used by both readiness queries and seek-reuse checks so
         * packet-aligned buffers prepared during scrubbing are reused cleanly without flush loops.
         */
        fun isRangeCoveringTarget(
            targetFrame: Long,
            curStart: Long,
            curEnd: Long,
            minBufferedFrames: Long,
            outputEos: Boolean,
            anchoredTargetFrame: Long = -1L
        ): Boolean {
            val clamped = maxOf(0L, targetFrame)
            val safeMin = maxOf(0L, minBufferedFrames)
            if (clamped >= curStart) {
                if (curEnd >= clamped + safeMin) return true
                if (outputEos && clamped <= curEnd && curEnd >= curStart) return true
                return false
            }
            if (isWithinAlignedStart(clamped, curStart, anchoredTargetFrame)) {
                if (curEnd >= curStart + safeMin) return true
                if (outputEos && curEnd >= curStart) return true
            }
            return false
        }

        /**
         * Returns true when the ring buffer already holds a full healthy lookahead (~0.9s or EOF)
         * at [targetFrame], so [seekAndPrefillAsync] can return in O(1) without waking background threads.
         */
        fun hasHealthyLookahead(
            targetFrame: Long,
            curStart: Long,
            curEnd: Long,
            outputEos: Boolean,
            anchoredTargetFrame: Long = -1L
        ): Boolean {
            val minHealthyFrames = (PREFILL_FRAMES - 4800).toLong()
            return isRangeCoveringTarget(
                targetFrame = targetFrame,
                curStart = curStart,
                curEnd = curEnd,
                minBufferedFrames = minHealthyFrames,
                outputEos = outputEos,
                anchoredTargetFrame = anchoredTargetFrame
            )
        }
    }

    // codecLock protects MediaExtractor, MediaCodec, and WAV RandomAccessFile (NEVER acquired on FlowCut-Audio).
    private val codecLock = ReentrantLock()
    // ringLock protects ONLY pcmBuffer/bufferStartFrame/writeFrame/bufferedFrames (< 10 µs memcpy).
    private val ringLock = ReentrantLock()

    @Volatile var hasAudio: Boolean = false
        private set
    @Volatile var isPrepared: Boolean = false
        private set
    @Volatile private var released: Boolean = false

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null

    private var srcSampleRate: Int = TARGET_SAMPLE_RATE
    private var srcChannels: Int = TARGET_CHANNELS
    private var srcPcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT

    // Fast-path in-memory PCM data for small WAV files (<= 4 MB, zero allocations on audio thread)
    private var wavPcmData: FloatArray? = null
    private var wavTotalFrames: Int = 0

    // Bounded streaming path for large WAV files (> 4 MB) into pcmBuffer ring buffer (prevents OOM)
    private var wavStreamRaf: RandomAccessFile? = null
    private var wavMeta: WavMetadata? = null
    private var wavRemainingBytes: Long = 0L
    private var wavChunkBytes: ByteArray? = null
    private var wavChunkBuf: ByteBuffer? = null

    // Sample-continuous tracking to eliminate click/pop artifacts across split audio segments
    @Volatile var lastReadEndSourceFrame: Long = -1L
    @Volatile private var lastReadEndSourceFrameExact: Double = -1.0

    // Bounded circular ring buffer, allocated lazily only when MediaCodec or streaming-WAV audio is prepared
    // (saves ~1.05 MB heap per silent clip or small in-memory WAV clip).
    private var pcmBuffer: FloatArray? = null
    @Volatile private var bufferStartFrame: Long = 0L
    @Volatile private var writeFrame: Long = 0L
    @Volatile private var bufferedFrames: Int = 0

    // Pre-allocated off-lock staging buffer (allocated lazily with pcmBuffer) so codec decoding
    // never holds ringLock across MediaExtractor/MediaCodec calls.
    private var stagingBuf: FloatArray? = null
    private var stagingCount: Int = 0
    private var stagingStartFrame: Long = 0L
    private var resetRingOnNextFlush: Boolean = false

    private fun ensurePcmBuffer(): FloatArray {
        if (stagingBuf == null) {
            stagingBuf = FloatArray(STAGING_FRAMES * TARGET_CHANNELS)
        }
        return pcmBuffer ?: FloatArray(BUFFER_SAMPLES).also { pcmBuffer = it }
    }

    private var inputEos: Boolean = false
    @Volatile private var outputEos: Boolean = false
    @Volatile private var lastSeekAnchoredTargetFrame: Long = -1L
    private var pendingSeekSync: Boolean = false
    private var decodeCursorFrame: Long = 0L
    private var seekKeepFromFrame: Long = 0L
    private var awaitingFirstKeptFrame: Boolean = false

    // Lock-free coalesced async fill/seek request state (zero allocation on FlowCut-Audio)
    private val desiredTargetFrame = AtomicLong(-1L)
    private val desiredFillEndFrame = AtomicLong(0L)
    private val desiredSeekPending = AtomicBoolean(false)
    private val fillScheduled = AtomicBoolean(false)
    private val fillDirty = AtomicBoolean(false)
    private val fillTask = Runnable { runBackgroundFill() }

    // Pre-allocated scratch buffers for decoding
    private val bufferInfo = MediaCodec.BufferInfo()
    private var prevSrcSampleL: Float = 0f
    private var prevSrcSampleR: Float = 0f
    private var resamplePhase: Double = 0.0

    init {
        prepare()
    }

    fun prepare() {
        codecLock.lock()
        try {
            if (isPrepared) return
            val file = File(filePath)
            if (!file.exists()) {
                hasAudio = false
                isPrepared = true
                return
            }

            if (StillClipMediaDecoder.isDirectStillClipPath(filePath)) {
                hasAudio = false
                isPrepared = true
                return
            }

            if (filePath.endsWith(".wav", ignoreCase = true)) {
                if (prepareWav(file)) {
                    return
                }
            }

            try {
                val ext = MediaExtractor()
                ext.setDataSource(filePath)

                var audioTrack = -1
                var audioFormat: MediaFormat? = null
                for (i in 0 until ext.trackCount) {
                    val f = ext.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("audio/")) {
                        audioTrack = i
                        audioFormat = f
                        break
                    }
                }

                if (audioTrack == -1 || audioFormat == null) {
                    ext.release()
                    hasAudio = false
                    isPrepared = true
                    return
                }

                ext.selectTrack(audioTrack)
                extractor = ext

                val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: ""
                val dec = MediaCodec.createDecoderByType(mime)
                codec = dec
                dec.configure(audioFormat, null, null, 0)
                dec.start()

                srcSampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                } else TARGET_SAMPLE_RATE

                srcChannels = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                } else TARGET_CHANNELS

                srcPcmEncoding = if (audioFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    audioFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else AudioFormat.ENCODING_PCM_16BIT

                ensurePcmBuffer()
                hasAudio = true
                isPrepared = true

                // Prime directly at initialTargetFrame in a single pass (avoids decoding frame 0
                // and immediately flushing when prewarming a mid-timeline scrub/play position).
                val primeFrame = maxOf(0L, initialTargetFrame)
                internalSeekToFrame(
                    targetFrame = primeFrame,
                    maxIterations = if (primeFrame > 0L) 200 else 80,
                    targetMinFrames = if (primeFrame > 0L) PREFILL_FRAMES else PREFILL_FRAMES / 2,
                    timeoutUs = BG_DECODE_TIMEOUT_US,
                    maxWallMs = if (primeFrame > 0L) 140L else 70L
                )
            } catch (_: Throwable) {
                hasAudio = false
                isPrepared = false
                internalRelease()
            }
        } finally {
            codecLock.unlock()
        }
    }

    private fun prepareWav(file: File): Boolean {
        var raf: RandomAccessFile? = null
        try {
            raf = RandomAccessFile(file, "r")
            val meta = WavHeaderParser.parse(raf) ?: return false

            srcSampleRate = meta.sampleRate
            srcChannels = meta.channels
            srcPcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            if (meta.dataSize <= WavHeaderParser.MAX_IN_MEMORY_WAV_BYTES) {
                val pcm = WavHeaderParser.decodeSmallWavToStereo48k(raf, meta, TARGET_SAMPLE_RATE) ?: return false
                try { raf.close() } catch (_: Throwable) {}
                raf = null
                wavPcmData = pcm
                wavTotalFrames = pcm.size / TARGET_CHANNELS
                hasAudio = true
                isPrepared = true
                return true
            }

            // Large WAV (> 4 MB): stream via RandomAccessFile into the bounded 1.1 MB ring buffer
            val framesPerChunk = (16384 / meta.bytesPerSrcFrame).coerceAtLeast(1)
            val chunkBytes = ByteArray(framesPerChunk * meta.bytesPerSrcFrame)
            wavStreamRaf = raf
            wavMeta = meta
            wavChunkBytes = chunkBytes
            wavChunkBuf = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
            wavRemainingBytes = meta.dataSize
            raf.seek(meta.dataOffset)
            raf = null // ownership transferred to wavStreamRaf

            ensurePcmBuffer()
            hasAudio = true
            isPrepared = true
            val primeFrame = maxOf(0L, initialTargetFrame)
            internalSeekToFrame(
                targetFrame = primeFrame,
                maxIterations = if (primeFrame > 0L) 24 else 12,
                targetMinFrames = if (primeFrame > 0L) PREFILL_FRAMES else PREFILL_FRAMES / 2
            )
            return true
        } catch (_: Throwable) {
            // Fall back to MediaExtractor if parsing fails
            try { raf?.close() } catch (_: Throwable) {}
            try { wavStreamRaf?.close() } catch (_: Throwable) {}
            wavStreamRaf = null
            wavMeta = null
            wavChunkBytes = null
            wavChunkBuf = null
            wavRemainingBytes = 0L
        } finally {
            try { raf?.close() } catch (_: Throwable) {}
        }
        return false
    }

    fun seekToFrame(targetFrame: Long) {
        if (wavPcmData != null || released) return
        if (codecLock.tryLock()) {
            try {
                if (released || !hasAudio || !isPrepared) return
                internalSeekToFrame(
                    targetFrame = targetFrame,
                    maxIterations = 240,
                    targetMinFrames = PREFILL_FRAMES,
                    timeoutUs = BG_DECODE_TIMEOUT_US,
                    maxWallMs = 160L
                )
            } finally {
                codecLock.unlock()
            }
        } else {
            seekAndPrefillAsync(targetFrame)
        }
    }

    /**
     * Non-blocking async seek & prefill safe to invoke from Main, Audio, or playback-start threads.
     * Pre-buffers 1.0 s of 48kHz stereo PCM starting cleanly at [targetFrame] on the shared
     * background audio decoder pool.
     *
     * Idempotent: if the ring buffer ALREADY covers [targetFrame .. targetFrame + 2400] (e.g.
     * pre-buffered during Play-readiness wait or scrub-end prewarm), preserves the existing PCM
     * buffer without flushing the codec and only tops up lookahead frames.
     */
    fun seekAndPrefillAsync(targetFrame: Long) {
        if (wavPcmData != null || released || !hasAudio || !isPrepared) return
        val clamped = maxOf(0L, targetFrame)
        val alreadyBufferedAtTarget: Boolean
        val alreadyWellBuffered: Boolean
        val anchored = lastSeekAnchoredTargetFrame
        ringLock.lock()
        try {
            val curStart = bufferStartFrame
            val curEnd = curStart + bufferedFrames
            val noPendingSeek = !desiredSeekPending.get()
            alreadyBufferedAtTarget = noPendingSeek && isRangeCoveringTarget(
                targetFrame = clamped,
                curStart = curStart,
                curEnd = curEnd,
                minBufferedFrames = 2400L,
                outputEos = outputEos,
                anchoredTargetFrame = anchored
            )
            alreadyWellBuffered = noPendingSeek && hasHealthyLookahead(
                targetFrame = clamped,
                curStart = curStart,
                curEnd = curEnd,
                outputEos = outputEos,
                anchoredTargetFrame = anchored
            )
        } finally {
            ringLock.unlock()
        }
        desiredTargetFrame.set(clamped)
        desiredFillEndFrame.set(clamped + PREFILL_FRAMES)
        if (alreadyWellBuffered) {
            // Ring buffer already covers targetFrame with ~1.0s lookahead (or EOF): O(1) reuse!
            return
        }
        if (!alreadyBufferedAtTarget) {
            desiredSeekPending.set(true)
        }
        scheduleBackgroundFill()
    }

    /**
     * Fast readiness query callable from Main thread before starting synchronized playback.
     * Returns true when this stream has at least [minBufferedFrames] of 48kHz PCM buffered
     * at [targetFrame] (or has reached EOF / has no audio / is an in-memory WAV).
     */
    fun isReadyForPlaybackAt(targetFrame: Long, minBufferedFrames: Int = 2400): Boolean {
        if (released || !hasAudio) return true
        if (!isPrepared) return false
        if (wavPcmData != null) return true
        if (desiredSeekPending.get()) return false
        val clamped = maxOf(0L, targetFrame)
        val safeMin = minBufferedFrames.coerceIn(480, PREFILL_FRAMES).toLong()
        val anchored = lastSeekAnchoredTargetFrame
        ringLock.lock()
        try {
            val curStart = bufferStartFrame
            val curEnd = curStart + bufferedFrames
            return isRangeCoveringTarget(
                targetFrame = clamped,
                curStart = curStart,
                curEnd = curEnd,
                minBufferedFrames = safeMin,
                outputEos = outputEos,
                anchoredTargetFrame = anchored
            )
        } finally {
            ringLock.unlock()
        }
    }

    private fun scheduleBackgroundFill() {
        if (released || !hasAudio || !isPrepared || wavPcmData != null) return
        fillDirty.set(true)
        if (fillScheduled.compareAndSet(false, true)) {
            try {
                backgroundDecodePool.execute(fillTask)
            } catch (_: Throwable) {
                fillScheduled.set(false)
            }
        }
    }

    private fun runBackgroundFill() {
        try {
            while (!released) {
                fillDirty.set(false)
                if (!hasAudio || !isPrepared || wavPcmData != null) break

                val target = desiredTargetFrame.get()
                if (target < 0L) break
                val fillEnd = maxOf(desiredFillEndFrame.get(), target + PREFILL_FRAMES)
                val forceSeek = desiredSeekPending.getAndSet(false)

                codecLock.lock()
                try {
                    if (released || !hasAudio || !isPrepared) break

                    var curStart: Long
                    var curEnd: Long
                    ringLock.lock()
                    try {
                        curStart = bufferStartFrame
                        curEnd = bufferStartFrame + bufferedFrames
                    } finally {
                        ringLock.unlock()
                    }

                    val alignedStartOk = isWithinAlignedStart(target, curStart, lastSeekAnchoredTargetFrame)
                    val needsSeek = forceSeek ||
                        !alignedStartOk ||
                        target > curEnd + SEEK_JUMP_THRESHOLD_FRAMES ||
                        (curEnd == curStart && target > 0L)

                    if (needsSeek) {
                        val minPrefill = (fillEnd - target).coerceIn(PREFILL_FRAMES.toLong(), (BUFFER_FRAMES - 8192).toLong()).toInt()
                        internalSeekToFrame(
                            targetFrame = target,
                            maxIterations = 240,
                            targetMinFrames = minPrefill,
                            timeoutUs = BG_DECODE_TIMEOUT_US,
                            maxWallMs = 160L,
                            abortOnNewerSeek = true
                        )
                    } else {
                        val cappedEnd = minOf(fillEnd, target + (BUFFER_FRAMES - 8192).toLong())
                        var noProgress = 0
                        var iterations = 0
                        val startMs = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.currentTimeMillis() }
                        while (!released && !outputEos && !desiredSeekPending.get() && iterations < 180 && noProgress < 40) {
                            val currentWrite: Long
                            ringLock.lock()
                            try {
                                currentWrite = bufferStartFrame + bufferedFrames
                            } finally {
                                ringLock.unlock()
                            }
                            if (currentWrite >= cappedEnd) break
                            val produced = internalDecodeChunk(timeoutUs = BG_DECODE_TIMEOUT_US)
                            iterations++
                            if (produced) {
                                noProgress = 0
                            } else {
                                noProgress++
                                if (inputEos && noProgress >= 20) break
                            }
                            val nowMs = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.currentTimeMillis() }
                            if (nowMs - startMs >= 120L) break
                        }
                    }
                } finally {
                    codecLock.unlock()
                }

                if (!fillDirty.get() && !desiredSeekPending.get()) break
            }
        } catch (_: Throwable) {
            // Failure isolation: never crash background audio decode worker
        } finally {
            fillScheduled.set(false)
            // Re-check store-load barrier so a fill request arriving right before unscheduling is never lost.
            if (!released && (fillDirty.get() || desiredSeekPending.get())) {
                if (fillScheduled.compareAndSet(false, true)) {
                    try {
                        backgroundDecodePool.execute(fillTask)
                    } catch (_: Throwable) {
                        fillScheduled.set(false)
                    }
                }
            }
        }
    }

    private fun resetRingBufferState(anchorFrame: Long) {
        stagingCount = 0
        stagingStartFrame = anchorFrame
        resetRingOnNextFlush = false
        ringLock.lock()
        try {
            bufferStartFrame = anchorFrame
            writeFrame = anchorFrame
            bufferedFrames = 0
        } finally {
            ringLock.unlock()
        }
    }

    private fun internalSeekToFrame(
        targetFrame: Long,
        maxIterations: Int = 80,
        targetMinFrames: Int = PREFILL_FRAMES,
        timeoutUs: Long = BG_DECODE_TIMEOUT_US,
        maxWallMs: Long = 0L,
        abortOnNewerSeek: Boolean = false
    ) {
        if (!hasAudio || !isPrepared || released) return

        val safeMinFrames = targetMinFrames.coerceIn(480, BUFFER_FRAMES - 4096)

        // Streaming large-WAV seek path (O(1) file seek, zero codec flush overhead)
        val raf = wavStreamRaf
        val meta = wavMeta
        if (raf != null && meta != null) {
            try {
                lastReadEndSourceFrame = -1L
                lastReadEndSourceFrameExact = -1.0
                val clampedTargetFrame = maxOf(0L, targetFrame)
                val srcFrame = if (meta.sampleRate == TARGET_SAMPLE_RATE) {
                    clampedTargetFrame
                } else {
                    (clampedTargetFrame * meta.sampleRate.toLong()) / TARGET_SAMPLE_RATE.toLong()
                }.coerceIn(0L, meta.totalSrcFrames)

                val byteOffset = srcFrame * meta.bytesPerSrcFrame.toLong()
                raf.seek(meta.dataOffset + byteOffset)
                wavRemainingBytes = (meta.dataSize - byteOffset).coerceAtLeast(0L)

                inputEos = wavRemainingBytes <= 0L
                outputEos = wavRemainingBytes <= 0L
                pendingSeekSync = false
                awaitingFirstKeptFrame = false
                decodeCursorFrame = clampedTargetFrame
                seekKeepFromFrame = clampedTargetFrame
                resetRingBufferState(clampedTargetFrame)
                lastSeekAnchoredTargetFrame = clampedTargetFrame
                resamplePhase = 0.0
                prevSrcSampleL = 0f
                prevSrcSampleR = 0f

                var iterations = 0
                while (bufferedFrames < safeMinFrames && !outputEos && !released && iterations < maxIterations) {
                    if (abortOnNewerSeek && desiredSeekPending.get()) break
                    if (!internalDecodeChunk(timeoutUs)) break
                    iterations++
                }
            } catch (_: Throwable) {
                outputEos = true
            }
            return
        }

        val ext = extractor ?: return
        val dec = codec ?: return

        try {
            lastReadEndSourceFrame = -1L
            lastReadEndSourceFrameExact = -1.0
            val clampedTargetFrame = maxOf(0L, targetFrame)
            val seekTargetUs = framesToUs(clampedTargetFrame)

            ext.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            dec.flush()

            inputEos = false
            outputEos = false
            pendingSeekSync = true
            decodeCursorFrame = clampedTargetFrame
            seekKeepFromFrame = (clampedTargetFrame - SEEK_LEAD_IN_FRAMES).coerceAtLeast(0L)
            awaitingFirstKeptFrame = seekKeepFromFrame > 0L
            resetRingBufferState(clampedTargetFrame)
            lastSeekAnchoredTargetFrame = clampedTargetFrame
            resamplePhase = 0.0
            prevSrcSampleL = 0f
            prevSrcSampleR = 0f

            // Decode forward past any SEEK_TO_PREVIOUS_SYNC preroll until target + prefill is ready.
            val desiredEndFrame = clampedTargetFrame + safeMinFrames
            var iterations = 0
            var noProgressRetries = 0
            val maxNoProgress = if (timeoutUs > 0L) 60 else maxIterations
            val wallStartMs = if (maxWallMs > 0L) {
                try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.currentTimeMillis() }
            } else 0L

            while (!released && !outputEos && iterations < maxIterations && noProgressRetries < maxNoProgress) {
                if (abortOnNewerSeek && desiredSeekPending.get()) break
                if (decodeCursorFrame >= desiredEndFrame && !awaitingFirstKeptFrame) {
                    val curBuf = bufferedFrames
                    if (curBuf >= safeMinFrames || writeFrame >= desiredEndFrame) break
                }
                val decoded = internalDecodeChunk(timeoutUs)
                if (decoded) {
                    noProgressRetries = 0
                } else {
                    noProgressRetries++
                    if (inputEos && noProgressRetries >= 25) break
                }
                iterations++
                if (maxWallMs > 0L && (iterations and 3) == 0) {
                    val nowMs = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.currentTimeMillis() }
                    if (nowMs - wallStartMs >= maxWallMs) break
                }
            }
        } catch (_: Throwable) {
            // Decodes will fall back to silence
        }
    }

    /**
     * Reads [count] audio frames starting at [sourceFrame] and adds them to [out] at [outOffset]
     * scaled by [gain].
     *
     * Rule R10: Zero heap allocations, zero disk I/O, zero MediaCodec calls on FlowCut-Audio.
     */
    fun read(sourceFrame: Long, count: Int, out: FloatArray, outOffset: Int, gain: Float) {
        readTracked(sourceFrame, count, out, outOffset, gain)
    }

    /**
     * Same zero-allocation real-time read as [read], returning true iff at least one buffered
     * PCM frame was available and mixed into [out] (allows smooth first-entry fade-in & accurate
     * multi-stream headroom counting).
     */
    fun readTracked(sourceFrame: Long, count: Int, out: FloatArray, outOffset: Int, gain: Float): Boolean {
        if (!hasAudio || !isPrepared || released || count <= 0 || gain <= 0f) return false

        // Snap to lastReadEndSourceFrame if within ±96 frames (±2ms) to eliminate split boundary clicks
        val actualSourceFrame = if (lastReadEndSourceFrame >= 0L && kotlin.math.abs(sourceFrame - lastReadEndSourceFrame) <= 96L) {
            lastReadEndSourceFrame
        } else {
            sourceFrame
        }

        val pcm = wavPcmData
        if (pcm != null) {
            var curFrame = actualSourceFrame
            var dstIdx = outOffset
            val totalFrames = wavTotalFrames
            var readAny = false
            for (i in 0 until count) {
                if (curFrame in 0 until totalFrames) {
                    val idx = (curFrame.toInt()) shl 1
                    out[dstIdx] += pcm[idx] * gain
                    out[dstIdx + 1] += pcm[idx + 1] * gain
                    readAny = true
                }
                curFrame++
                dstIdx += TARGET_CHANNELS
            }
            lastReadEndSourceFrame = actualSourceFrame + count
            lastReadEndSourceFrameExact = lastReadEndSourceFrame.toDouble()
            return readAny
        }

        // Real-time audio thread: ONLY acquire ultra-short ringLock (< 10 µs memcpy).
        // NEVER invoke MediaExtractor or MediaCodec on FlowCut-Audio!
        var needAsyncFill = false
        var needAsyncSeek = false
        var readAny = false
        if (ringLock.tryLock()) {
            try {
                val ring = pcmBuffer
                val curStart = bufferStartFrame
                val curBuffered = bufferedFrames
                val curEnd = curStart + curBuffered
                val targetEnd = actualSourceFrame + count

                if (ring != null && curBuffered > 0) {
                    var curFrame = actualSourceFrame
                    var dstIdx = outOffset
                    for (i in 0 until count) {
                        if (curFrame in curStart until curEnd) {
                            val ringIdx = ((curFrame and BUFFER_MASK.toLong()).toInt()) shl 1
                            out[dstIdx] += ring[ringIdx] * gain
                            out[dstIdx + 1] += ring[ringIdx + 1] * gain
                            readAny = true
                        }
                        curFrame++
                        dstIdx += TARGET_CHANNELS
                    }
                }

                val alignedStartOk = isWithinAlignedStart(actualSourceFrame, curStart, lastSeekAnchoredTargetFrame)
                if (!alignedStartOk || actualSourceFrame > curEnd + SEEK_JUMP_THRESHOLD_FRAMES) {
                    needAsyncSeek = true
                    needAsyncFill = true
                } else if (!outputEos && (curEnd - targetEnd) < REFILL_LOW_WATER_FRAMES) {
                    needAsyncFill = true
                }
            } finally {
                ringLock.unlock()
            }
        } else {
            needAsyncFill = true
        }

        if (needAsyncFill) {
            desiredTargetFrame.set(maxOf(0L, actualSourceFrame))
            desiredFillEndFrame.set(maxOf(0L, actualSourceFrame + count + PREFILL_FRAMES))
            if (needAsyncSeek) {
                desiredSeekPending.set(true)
            }
            scheduleBackgroundFill()
        }

        lastReadEndSourceFrame = actualSourceFrame + count
        lastReadEndSourceFrameExact = lastReadEndSourceFrame.toDouble()
        return readAny
    }

    /**
     * Reads [count] timeline audio frames starting at [sourceStartFrame] playing at [speed] multiplier
     * (0.2f to 10.0f) using zero-heap-allocation linear interpolation resampling (Rule R10).
     */
    fun readResampled(sourceStartFrame: Long, count: Int, speed: Float, out: FloatArray, outOffset: Int, gain: Float) {
        readResampledTracked(sourceStartFrame, count, speed, out, outOffset, gain)
    }

    /**
     * Same zero-allocation resampled read as [readResampled], returning true iff at least one
     * buffered PCM frame was available and mixed into [out].
     */
    fun readResampledTracked(sourceStartFrame: Long, count: Int, speed: Float, out: FloatArray, outOffset: Int, gain: Float): Boolean {
        if (!hasAudio || !isPrepared || released || count <= 0 || gain <= 0f) return false
        if (kotlin.math.abs(speed - 1.0f) < 0.01f) {
            return readTracked(sourceStartFrame, count, out, outOffset, gain)
        }

        // Cap supported speed range between 0.1f and 10.0f
        if (speed > 10.0f || speed <= 0f) {
            return false
        }

        // Snap to exact double position if within ±96 frames (±2ms) to eliminate phase drift and boundary clicks
        val exactStartFrame = if (lastReadEndSourceFrameExact >= 0.0 && kotlin.math.abs(sourceStartFrame.toDouble() - lastReadEndSourceFrameExact) <= 96.0) {
            lastReadEndSourceFrameExact
        } else {
            sourceStartFrame.toDouble()
        }
        val actualStartFrame = kotlin.math.floor(exactStartFrame).toLong()

        val pcm = wavPcmData
        if (pcm != null) {
            val totalFrames = wavTotalFrames
            var dstIdx = outOffset
            var readAny = false
            for (i in 0 until count) {
                val exactSrcPos = exactStartFrame + i.toDouble() * speed.toDouble()
                val f0 = exactSrcPos.toLong()
                val f1 = f0 + 1L
                val frac = (exactSrcPos - f0.toDouble()).toFloat()

                if (f0 in 0 until totalFrames) {
                    val idx0 = (f0.toInt()) shl 1
                    val s0L = pcm[idx0]
                    val s0R = pcm[idx0 + 1]

                    val sL: Float
                    val sR: Float
                    if (f1 in 0 until totalFrames) {
                        val idx1 = (f1.toInt()) shl 1
                        val s1L = pcm[idx1]
                        val s1R = pcm[idx1 + 1]
                        sL = s0L * (1f - frac) + s1L * frac
                        sR = s0R * (1f - frac) + s1R * frac
                    } else {
                        sL = s0L
                        sR = s0R
                    }

                    out[dstIdx] += sL * gain
                    out[dstIdx + 1] += sR * gain
                    readAny = true
                }
                dstIdx += TARGET_CHANNELS
            }
            val exactEndFrame = exactStartFrame + count.toDouble() * speed.toDouble()
            lastReadEndSourceFrameExact = exactEndFrame
            lastReadEndSourceFrame = kotlin.math.round(exactEndFrame).toLong()
            return readAny
        }

        val totalNeededSrcFrames = (count * speed).toInt() + 2
        val targetEnd = actualStartFrame + totalNeededSrcFrames
        val scaledLowWater = minOf((REFILL_LOW_WATER_FRAMES * speed.coerceAtLeast(1.0f)).toLong(), (BUFFER_FRAMES / 2).toLong())
        val scaledPrefill = minOf((PREFILL_FRAMES * speed.coerceAtLeast(1.0f)).toLong(), (BUFFER_FRAMES - 8192).toLong())

        var needAsyncFill = false
        var needAsyncSeek = false
        var readAny = false
        if (ringLock.tryLock()) {
            try {
                val ring = pcmBuffer
                val curStart = bufferStartFrame
                val curBuffered = bufferedFrames
                val curEnd = curStart + curBuffered

                if (ring != null && curBuffered > 0) {
                    var dstIdx = outOffset
                    for (i in 0 until count) {
                        val exactSrcPos = exactStartFrame + i.toDouble() * speed.toDouble()
                        val f0 = exactSrcPos.toLong()
                        val f1 = f0 + 1L
                        val frac = (exactSrcPos - f0.toDouble()).toFloat()

                        if (f0 in curStart until curEnd) {
                            val ringIdx0 = ((f0 and BUFFER_MASK.toLong()).toInt()) shl 1
                            val s0L = ring[ringIdx0]
                            val s0R = ring[ringIdx0 + 1]

                            val sL: Float
                            val sR: Float
                            if (f1 in curStart until curEnd) {
                                val ringIdx1 = ((f1 and BUFFER_MASK.toLong()).toInt()) shl 1
                                val s1L = ring[ringIdx1]
                                val s1R = ring[ringIdx1 + 1]
                                sL = s0L * (1f - frac) + s1L * frac
                                sR = s0R * (1f - frac) + s1R * frac
                            } else {
                                sL = s0L
                                sR = s0R
                            }

                            out[dstIdx] += sL * gain
                            out[dstIdx + 1] += sR * gain
                            readAny = true
                        }
                        dstIdx += TARGET_CHANNELS
                    }
                }

                val alignedStartOk = isWithinAlignedStart(actualStartFrame, curStart, lastSeekAnchoredTargetFrame)
                if (!alignedStartOk || actualStartFrame > curEnd + SEEK_JUMP_THRESHOLD_FRAMES) {
                    needAsyncSeek = true
                    needAsyncFill = true
                } else if (!outputEos && (curEnd - targetEnd) < scaledLowWater) {
                    needAsyncFill = true
                }
            } finally {
                ringLock.unlock()
            }
        } else {
            needAsyncFill = true
        }

        if (needAsyncFill) {
            desiredTargetFrame.set(maxOf(0L, actualStartFrame))
            desiredFillEndFrame.set(maxOf(0L, targetEnd + scaledPrefill))
            if (needAsyncSeek) {
                desiredSeekPending.set(true)
            }
            scheduleBackgroundFill()
        }

        val exactEndFrame = exactStartFrame + count.toDouble() * speed.toDouble()
        lastReadEndSourceFrameExact = exactEndFrame
        lastReadEndSourceFrame = kotlin.math.round(exactEndFrame).toLong()
        return readAny
    }

    /**
     * Synchronous accurate audio read for offline export with variable speed linear resampling.
     */
    fun readResampledSynchronous(sourceStartFrame: Long, count: Int, speed: Float, out: FloatArray, outOffset: Int, gain: Float) {
        if (!hasAudio || !isPrepared || count <= 0 || gain <= 0f) return
        if (wavPcmData != null) {
            readResampled(sourceStartFrame, count, speed, out, outOffset, gain)
            return
        }
        if (kotlin.math.abs(speed - 1.0f) < 0.01f) {
            readSynchronous(sourceStartFrame, count, out, outOffset, gain)
            return
        }
        codecLock.lock()
        try {
            val exactStartFrame = if (lastReadEndSourceFrameExact >= 0.0 && kotlin.math.abs(sourceStartFrame.toDouble() - lastReadEndSourceFrameExact) <= 96.0) {
                lastReadEndSourceFrameExact
            } else {
                sourceStartFrame.toDouble()
            }
            val actualStartFrame = kotlin.math.floor(exactStartFrame).toLong()
            val totalNeededSrcFrames = (count * speed).toInt() + 2
            val targetEnd = actualStartFrame + totalNeededSrcFrames
            if (actualStartFrame < bufferStartFrame || actualStartFrame >= bufferStartFrame + bufferedFrames) {
                internalSeekToFrame(
                    targetFrame = actualStartFrame,
                    maxIterations = 400,
                    targetMinFrames = maxOf(totalNeededSrcFrames, PREFILL_FRAMES),
                    timeoutUs = 5_000L
                )
            }

            var noProgressRetries = 0
            var totalLoops = 0
            while (bufferStartFrame + bufferedFrames < targetEnd && !outputEos && noProgressRetries < 120 && totalLoops < 1000) {
                val decoded = internalDecodeChunk(timeoutUs = 5_000L)
                totalLoops++
                if (decoded) {
                    noProgressRetries = 0
                } else {
                    noProgressRetries++
                    if (inputEos && noProgressRetries >= 25) break
                }
            }

            val ring = pcmBuffer ?: return
            val curStart = bufferStartFrame
            val curBuffered = bufferedFrames
            val curEnd = curStart + curBuffered

            var dstIdx = outOffset
            for (i in 0 until count) {
                val exactSrcPos = exactStartFrame + i.toDouble() * speed.toDouble()
                val f0 = exactSrcPos.toLong()
                val f1 = f0 + 1L
                val frac = (exactSrcPos - f0.toDouble()).toFloat()

                if (f0 in curStart until curEnd) {
                    val ringIdx0 = ((f0 and BUFFER_MASK.toLong()).toInt()) shl 1
                    val s0L = ring[ringIdx0]
                    val s0R = ring[ringIdx0 + 1]

                    val sL: Float
                    val sR: Float
                    if (f1 in curStart until curEnd) {
                        val ringIdx1 = ((f1 and BUFFER_MASK.toLong()).toInt()) shl 1
                        val s1L = ring[ringIdx1]
                        val s1R = ring[ringIdx1 + 1]
                        sL = s0L * (1f - frac) + s1L * frac
                        sR = s0R * (1f - frac) + s1R * frac
                    } else {
                        sL = s0L
                        sR = s0R
                    }

                    out[dstIdx] += sL * gain
                    out[dstIdx + 1] += sR * gain
                }
                dstIdx += TARGET_CHANNELS
            }
            val exactEndFrame = exactStartFrame + count.toDouble() * speed.toDouble()
            lastReadEndSourceFrameExact = exactEndFrame
            lastReadEndSourceFrame = kotlin.math.round(exactEndFrame).toLong()
        } finally {
            codecLock.unlock()
        }
    }

    /**
     * Synchronous accurate audio read for offline export.
     * Decodes source audio synchronously up to [sourceFrame] + [count] instead of dropping to silence.
     */
    fun readSynchronous(sourceFrame: Long, count: Int, out: FloatArray, outOffset: Int, gain: Float) {
        if (!hasAudio || !isPrepared || count <= 0 || gain <= 0f) return
        if (wavPcmData != null) {
            read(sourceFrame, count, out, outOffset, gain)
            return
        }
        codecLock.lock()
        try {
            val actualSourceFrame = if (lastReadEndSourceFrame >= 0L && kotlin.math.abs(sourceFrame - lastReadEndSourceFrame) <= 96L) {
                lastReadEndSourceFrame
            } else {
                sourceFrame
            }
            val targetEnd = actualSourceFrame + count
            if (actualSourceFrame < bufferStartFrame || actualSourceFrame >= bufferStartFrame + bufferedFrames) {
                internalSeekToFrame(
                    targetFrame = actualSourceFrame,
                    maxIterations = 400,
                    targetMinFrames = maxOf(count, PREFILL_FRAMES),
                    timeoutUs = 5_000L
                )
            }

            var noProgressRetries = 0
            var totalLoops = 0
            while (bufferStartFrame + bufferedFrames < targetEnd && !outputEos && noProgressRetries < 120 && totalLoops < 1000) {
                val decoded = internalDecodeChunk(timeoutUs = 5_000L)
                totalLoops++
                if (decoded) {
                    noProgressRetries = 0
                } else {
                    noProgressRetries++
                    if (inputEos && noProgressRetries >= 25) break
                }
            }

            val ring = pcmBuffer ?: return
            var curFrame = actualSourceFrame
            var dstIdx = outOffset
            val curStart = bufferStartFrame
            val curBuffered = bufferedFrames

            for (i in 0 until count) {
                if (curFrame in curStart until (curStart + curBuffered)) {
                    val ringIdx = ((curFrame and BUFFER_MASK.toLong()).toInt()) shl 1
                    out[dstIdx] += ring[ringIdx] * gain
                    out[dstIdx + 1] += ring[ringIdx + 1] * gain
                }
                curFrame++
                dstIdx += TARGET_CHANNELS
            }
            lastReadEndSourceFrame = actualSourceFrame + count
            lastReadEndSourceFrameExact = lastReadEndSourceFrame.toDouble()
        } finally {
            codecLock.unlock()
        }
    }

    fun decodeChunk(): Boolean {
        codecLock.lock()
        try {
            return internalDecodeChunk()
        } finally {
            codecLock.unlock()
        }
    }

    private fun internalDecodeChunk(timeoutUs: Long = DECODE_TIMEOUT_US): Boolean {
        val raf = wavStreamRaf
        val meta = wavMeta
        val chunkBytes = wavChunkBytes
        val chunkBuf = wavChunkBuf
        if (raf != null && meta != null && chunkBytes != null && chunkBuf != null) {
            if (wavRemainingBytes <= 0L) {
                inputEos = true
                outputEos = true
                return false
            }
            return try {
                val maxRead = minOf(chunkBytes.size.toLong(), wavRemainingBytes).toInt()
                val alignedMax = (maxRead / meta.bytesPerSrcFrame) * meta.bytesPerSrcFrame
                if (alignedMax <= 0) {
                    inputEos = true
                    outputEos = true
                    return false
                }
                val read = raf.read(chunkBytes, 0, alignedMax)
                if (read <= 0) {
                    wavRemainingBytes = 0L
                    inputEos = true
                    outputEos = true
                    return false
                }
                val usable = (read / meta.bytesPerSrcFrame) * meta.bytesPerSrcFrame
                wavRemainingBytes = (wavRemainingBytes - read).coerceAtLeast(0L)
                if (wavRemainingBytes <= 0L) {
                    inputEos = true
                    outputEos = true
                }
                if (usable > 0) {
                    chunkBuf.position(0)
                    chunkBuf.limit(usable)
                    appendPcm(chunkBuf)
                    flushStagingToRing()
                    true
                } else {
                    false
                }
            } catch (_: Throwable) {
                outputEos = true
                false
            }
        }

        val ext = extractor ?: return false
        val dec = codec ?: return false

        var produced = false

        try {
            // 1. Burst-feed up to 4 input packets (first may wait briefly if decoder is warming up; rest 0L)
            var fed = 0
            while (!inputEos && fed < 4) {
                val inTimeout = if (fed == 0) minOf(timeoutUs, 1_000L) else 0L
                val inIndex = dec.dequeueInputBuffer(inTimeout)
                if (inIndex < 0) break
                val inBuf = dec.getInputBuffer(inIndex)
                if (inBuf != null) {
                    inBuf.clear()
                    val sampleSize = ext.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        dec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                    } else {
                        dec.queueInputBuffer(inIndex, 0, sampleSize, ext.sampleTime.coerceAtLeast(0L), 0)
                        ext.advance()
                    }
                }
                fed++
            }

            // 2. Drain up to 4 ready output buffers (first uses timeoutUs, subsequent use 0L non-blocking)
            var drained = 0
            while (!outputEos && drained < 4) {
                val outTimeout = if (drained == 0) timeoutUs else 0L
                val outIndex = dec.dequeueOutputBuffer(bufferInfo, outTimeout)
                if (outIndex >= 0) {
                    drained++
                    val outBuf = dec.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size > 0) {
                        if (pendingSeekSync) {
                            pendingSeekSync = false
                            val ptsUs = bufferInfo.presentationTimeUs
                            if (ptsUs >= 0L) {
                                decodeCursorFrame = usToAudioFrames(ptsUs)
                                if (decodeCursorFrame >= seekKeepFromFrame) {
                                    awaitingFirstKeptFrame = false
                                    resetRingOnNextFlush = true
                                    stagingStartFrame = decodeCursorFrame
                                }
                            } else {
                                awaitingFirstKeptFrame = false
                                resetRingOnNextFlush = true
                                stagingStartFrame = decodeCursorFrame
                            }
                        }
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        appendPcm(outBuf)
                        flushStagingToRing()
                        produced = true
                    }
                    dec.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputEos = true
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val newFormat = dec.outputFormat
                    if (newFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcSampleRate = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                    }
                    if (newFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    }
                    if (newFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        srcPcmEncoding = newFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                } else {
                    break
                }
            }
        } catch (_: Throwable) {
            // Codec transient error: fail gracefully without crashing
            return false
        }

        return produced
    }

    private fun readOtherPcmSample(byteBuf: ByteBuffer, encoding: Int): Float {
        return when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> ((byteBuf.get().toInt() and 0xFF) - 128) / 128.0f
            PCM_24BIT_PACKED -> {
                val b0 = byteBuf.get().toInt() and 0xFF
                val b1 = byteBuf.get().toInt() and 0xFF
                val b2 = byteBuf.get().toInt() // sign-extended MSB
                val s24 = (b2 shl 16) or (b1 shl 8) or b0
                s24 / 8388608.0f
            }
            PCM_32BIT -> byteBuf.int / 2147483648.0f
            else -> byteBuf.short / 32768.0f
        }
    }

    private fun appendPcm(byteBuf: ByteBuffer) {
        byteBuf.order(ByteOrder.LITTLE_ENDIAN)

        val encoding = srcPcmEncoding
        val channels = maxOf(1, srcChannels)
        val safeRate = maxOf(8000, srcSampleRate)

        if (encoding == AudioFormat.ENCODING_PCM_8BIT || encoding == PCM_24BIT_PACKED || encoding == PCM_32BIT) {
            val bytesPerSample = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                PCM_24BIT_PACKED -> 3
                else -> 4
            }
            val bytesPerFrame = bytesPerSample * channels
            val totalSrcFrames = byteBuf.remaining() / bytesPerFrame
            if (totalSrcFrames <= 0) return

            if (safeRate == TARGET_SAMPLE_RATE) {
                for (f in 0 until totalSrcFrames) {
                    val sL = readOtherPcmSample(byteBuf, encoding)
                    val sR = if (channels > 1) readOtherPcmSample(byteBuf, encoding) else sL
                    for (c in 2 until channels) {
                        readOtherPcmSample(byteBuf, encoding)
                    }
                    writeSampleToRing(sL, sR)
                }
                return
            }

            val step = safeRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            for (f in 0 until totalSrcFrames) {
                val sL = readOtherPcmSample(byteBuf, encoding)
                val sR = if (channels > 1) readOtherPcmSample(byteBuf, encoding) else sL
                for (c in 2 until channels) {
                    readOtherPcmSample(byteBuf, encoding)
                }
                while (resamplePhase < 1.0) {
                    val frac = resamplePhase.toFloat()
                    val outL = prevSrcSampleL * (1f - frac) + sL * frac
                    val outR = prevSrcSampleR * (1f - frac) + sR * frac
                    writeSampleToRing(outL, outR)
                    resamplePhase += step
                }
                resamplePhase -= 1.0
                prevSrcSampleL = sL
                prevSrcSampleR = sR
            }
            return
        }

        val is16Bit = encoding != AudioFormat.ENCODING_PCM_FLOAT

        if (is16Bit) {
            val shortBuf = byteBuf.asShortBuffer()
            val availableShorts = shortBuf.remaining()
            val totalSrcFrames = availableShorts / channels
            if (totalSrcFrames <= 0) return

            // Direct 48kHz stereo fast-path
            if (srcSampleRate == TARGET_SAMPLE_RATE && channels == TARGET_CHANNELS) {
                for (f in 0 until totalSrcFrames) {
                    val sL = shortBuf.get() / 32768.0f
                    val sR = shortBuf.get() / 32768.0f
                    writeSampleToRing(sL, sR)
                }
                return
            }

            // Direct 48kHz mono fast-path
            if (srcSampleRate == TARGET_SAMPLE_RATE && channels == 1) {
                for (f in 0 until totalSrcFrames) {
                    val s = shortBuf.get() / 32768.0f
                    writeSampleToRing(s, s)
                }
                return
            }

            // Resampling path (e.g. 44.1 kHz -> 48 kHz)
            val step = srcSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            var srcIndex = 0
            while (srcIndex < totalSrcFrames) {
                val sL: Float
                val sR: Float
                if (channels == 1) {
                    val mono = shortBuf.get() / 32768.0f
                    sL = mono
                    sR = mono
                } else {
                    sL = shortBuf.get() / 32768.0f
                    sR = shortBuf.get() / 32768.0f
                    for (c in 2 until channels) {
                        shortBuf.get()
                    }
                }

                while (resamplePhase < 1.0) {
                    val frac = resamplePhase.toFloat()
                    val outL = prevSrcSampleL * (1f - frac) + sL * frac
                    val outR = prevSrcSampleR * (1f - frac) + sR * frac
                    writeSampleToRing(outL, outR)
                    resamplePhase += step
                }
                resamplePhase -= 1.0
                prevSrcSampleL = sL
                prevSrcSampleR = sR
                srcIndex++
            }
        } else {
            // Float PCM path (with full resampling support when srcSampleRate != TARGET_SAMPLE_RATE)
            val floatBuf = byteBuf.asFloatBuffer()
            val totalSrcFrames = floatBuf.remaining() / channels
            if (totalSrcFrames <= 0) return

            if (srcSampleRate == TARGET_SAMPLE_RATE) {
                for (f in 0 until totalSrcFrames) {
                    val sL = floatBuf.get()
                    val sR = if (channels > 1) floatBuf.get() else sL
                    for (c in 2 until channels) {
                        floatBuf.get()
                    }
                    writeSampleToRing(sL, sR)
                }
                return
            }

            val step = srcSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            for (f in 0 until totalSrcFrames) {
                val sL = floatBuf.get()
                val sR = if (channels > 1) floatBuf.get() else sL
                for (c in 2 until channels) {
                    floatBuf.get()
                }
                while (resamplePhase < 1.0) {
                    val frac = resamplePhase.toFloat()
                    val outL = prevSrcSampleL * (1f - frac) + sL * frac
                    val outR = prevSrcSampleR * (1f - frac) + sR * frac
                    writeSampleToRing(outL, outR)
                    resamplePhase += step
                }
                resamplePhase -= 1.0
                prevSrcSampleL = sL
                prevSrcSampleR = sR
            }
        }
    }

    private fun writeSampleToRing(sampleL: Float, sampleR: Float) {
        val frameIdx = decodeCursorFrame
        decodeCursorFrame = frameIdx + 1L

        // Discard SEEK_TO_PREVIOUS_SYNC preroll samples prior to target lead-in window
        if (awaitingFirstKeptFrame) {
            if (frameIdx < seekKeepFromFrame) {
                return
            }
            awaitingFirstKeptFrame = false
            resetRingOnNextFlush = true
            stagingCount = 0
            stagingStartFrame = frameIdx
        }

        val staging = stagingBuf
        if (staging == null) {
            // Fallback direct write (should not happen after ensurePcmBuffer)
            ringLock.lock()
            try {
                val ring = pcmBuffer ?: return
                val ringIdx = ((writeFrame and BUFFER_MASK.toLong()).toInt()) shl 1
                ring[ringIdx] = sampleL.coerceIn(-1f, 1f)
                ring[ringIdx + 1] = sampleR.coerceIn(-1f, 1f)
                writeFrame++
                if (bufferedFrames < BUFFER_FRAMES) {
                    bufferedFrames++
                } else {
                    bufferStartFrame++
                }
            } finally {
                ringLock.unlock()
            }
            return
        }

        if (stagingCount == 0 && !resetRingOnNextFlush) {
            stagingStartFrame = frameIdx
        }
        val dstIdx = stagingCount shl 1
        staging[dstIdx] = sampleL.coerceIn(-1f, 1f)
        staging[dstIdx + 1] = sampleR.coerceIn(-1f, 1f)
        stagingCount++
        if (stagingCount >= STAGING_FRAMES) {
            flushStagingToRing()
        }
    }

    private fun flushStagingToRing() {
        val count = stagingCount
        if (count <= 0) return
        val staging = stagingBuf ?: return
        stagingCount = 0

        ringLock.lock()
        try {
            val ring = pcmBuffer ?: return
            if (resetRingOnNextFlush) {
                bufferStartFrame = stagingStartFrame
                writeFrame = stagingStartFrame
                bufferedFrames = 0
                resetRingOnNextFlush = false
            }
            var wf = writeFrame
            var bf = bufferedFrames
            var bs = bufferStartFrame
            for (i in 0 until count) {
                val sIdx = i shl 1
                val ringIdx = ((wf and BUFFER_MASK.toLong()).toInt()) shl 1
                ring[ringIdx] = staging[sIdx]
                ring[ringIdx + 1] = staging[sIdx + 1]
                wf++
                if (bf < BUFFER_FRAMES) {
                    bf++
                } else {
                    bs++
                }
            }
            writeFrame = wf
            bufferedFrames = bf
            bufferStartFrame = bs
        } finally {
            ringLock.unlock()
        }
    }

    fun release() {
        released = true
        fillDirty.set(false)
        desiredSeekPending.set(false)
        codecLock.lock()
        try {
            internalRelease()
        } finally {
            codecLock.unlock()
        }
    }

    private fun internalRelease() {
        try {
            codec?.stop()
        } catch (_: Throwable) {}
        try {
            codec?.release()
        } catch (_: Throwable) {}
        codec = null

        try {
            extractor?.release()
        } catch (_: Throwable) {}
        extractor = null

        try {
            wavStreamRaf?.close()
        } catch (_: Throwable) {}
        wavStreamRaf = null
        wavMeta = null
        wavChunkBytes = null
        wavChunkBuf = null
        wavRemainingBytes = 0L

        hasAudio = false
        isPrepared = false
        lastSeekAnchoredTargetFrame = -1L
        pendingSeekSync = false
        awaitingFirstKeptFrame = false
        stagingCount = 0
        resetRingOnNextFlush = false
        ringLock.lock()
        try {
            bufferedFrames = 0
            pcmBuffer = null
        } finally {
            ringLock.unlock()
        }
        stagingBuf = null
        wavPcmData = null
        wavTotalFrames = 0
        lastReadEndSourceFrame = -1L
        lastReadEndSourceFrameExact = -1.0
    }
}
