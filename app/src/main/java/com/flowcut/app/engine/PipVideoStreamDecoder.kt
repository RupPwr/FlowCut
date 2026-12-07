package com.flowcut.app.engine

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.flowcut.app.engine.perf.ResourceTracker
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs

/**
 * Dedicated non-blocking sequential MediaCodec video stream decoder for live PIP preview.
 *
 * Architectural goals:
 * - Decodes PIP frames sequentially via [MediaExtractor] + [MediaCodec] directly into a
 *   GPU [SurfaceTexture] (zero CPU Bitmap allocation, zero per-frame MediaMetadataRetriever
 *   GOP re-seeking, zero GLUtils.texImage2D stalls, zero Main-Thread work).
 * - Uses lock-free [AtomicLong] + [LockSupport.unpark] target updates so the GL draw thread
 *   never blocks or allocates (Rule R10).
 * - Protects Main Video Preview by honoring hardware decoder headroom (`allowHardware`),
 *   configuring lower codec priority (`KEY_PRIORITY = 1`), and transparently falling back
 *   to software MediaCodec (`c2.android.*` / `OMX.google.*`) on resource contention or stalls.
 * - Releases native MediaCodec, MediaExtractor, Surface, and SurfaceTexture in strict reverse
 *   ownership order on worker exit to eliminate BufferQueue abandonment and codec leaks.
 */
internal class PipVideoStreamDecoder(
    val itemId: String,
    val mediaPath: String,
    private val surfaceTexture: SurfaceTexture,
    private val allowHardware: Boolean,
    private val maxStreamFps: Int,
    private val onPermanentlyFailed: (() -> Unit)? = null
) {
    private val requestedTargetUs = AtomicLong(-1L)
    private val workerParked = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    @Volatile
    var isUsingHardwareCodec: Boolean = false
        private set

    @Volatile
    private var codecInitialized: Boolean = false

    val countsTowardHardwareBudget: Boolean
        get() = !isFailed && !released.get() && (isUsingHardwareCodec || (allowHardware && !codecInitialized))

    @Volatile
    var displayWidth: Int = 0
        private set

    @Volatile
    var displayHeight: Int = 0
        private set

    @Volatile
    var lastRenderedPtsUs: Long = -1L
        private set

    @Volatile
    var isFailed: Boolean = false
        private set

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var videoTrackIndex: Int = -1
    private var videoFormat: MediaFormat? = null
    private var currentMime: String = ""
    private var frameDurationUs: Long = 33_333L
    private var mediaDurationUs: Long = -1L
    private var inputEos: Boolean = false
    private var outputEos: Boolean = false
    private var currentDecoderPtsUs: Long = -1L
    private var lastVideoPtsUs: Long = -1L
    private var swFallbackUsed: Boolean = !allowHardware
    private var recoveryAttempts: Int = 0
    private var consecutiveZeroOutputPasses: Int = 0
    private var lastOutputProgressMs: Long = 0L

    private val bufferInfo = MediaCodec.BufferInfo()
    private val workerThread: Thread

    init {
        val shortId = if (itemId.length > 8) itemId.substring(0, 8) else itemId
        workerThread = Thread({ runDecodeLoop() }, "FlowCut-PipStream-$shortId").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
        }
        workerThread.start()
    }

    /**
     * Lock-free, zero-allocation target timestamp update safe to invoke on the 60fps GL draw thread.
     */
    fun requestTarget(targetSourceUs: Long) {
        if (released.get() || isFailed) return
        val safeUs = targetSourceUs.coerceAtLeast(0L)
        val prev = requestedTargetUs.getAndSet(safeUs)
        if (prev != safeUs || lastRenderedPtsUs < 0L) {
            if (workerParked.compareAndSet(true, false)) {
                LockSupport.unpark(workerThread)
            }
        }
    }

    /**
     * Non-blocking release safe to call from GL, Main, or lifecycle threads.
     * The worker thread exits immediately and releases codec -> surface -> surfaceTexture
     * in strict reverse order so MediaCodec never renders to an abandoned SurfaceTexture.
     */
    fun releaseAsync() {
        if (released.compareAndSet(false, true)) {
            try {
                surfaceTexture.setOnFrameAvailableListener(null)
            } catch (_: Throwable) {}
            workerParked.set(false)
            LockSupport.unpark(workerThread)
        }
    }

    private fun runDecodeLoop() {
        try {
            if (!prepareExtractor()) {
                markPermanentlyFailed()
                return
            }
            if (!openCodec(preferHardware = allowHardware && !swFallbackUsed)) {
                markPermanentlyFailed()
                return
            }

            while (!released.get() && !isFailed) {
                val targetUs = requestedTargetUs.get()
                if (targetUs < 0L) {
                    parkUntilSignal()
                    continue
                }

                val effectiveFrameDurUs = computeEffectiveFrameDurationUs()
                val action = PipDecodePolicy.decideStreamAction(
                    targetUs = targetUs,
                    lastRenderedPtsUs = lastRenderedPtsUs,
                    currentDecoderPtsUs = currentDecoderPtsUs,
                    frameDurationUs = effectiveFrameDurUs,
                    outputEos = outputEos,
                    lastVideoPtsUs = lastVideoPtsUs
                )

                when (action) {
                    PipStreamAction.HOLD -> {
                        parkUntilSignal()
                    }
                    PipStreamAction.SEEK_AND_FLUSH -> {
                        if (!seekAndFlush(targetUs)) {
                            if (!attemptCodecRecovery(targetUs)) {
                                markPermanentlyFailed()
                                break
                            }
                            continue
                        }
                        decodeUntilTarget(initialTargetUs = targetUs, fromSeek = true)
                    }
                    PipStreamAction.DECODE_FORWARD -> {
                        decodeUntilTarget(initialTargetUs = targetUs, fromSeek = false)
                    }
                }
            }
        } catch (_: Throwable) {
            if (!released.get()) {
                markPermanentlyFailed()
            }
        } finally {
            closeAllNativeResources()
        }
    }

    private fun computeEffectiveFrameDurationUs(): Long {
        val minIntervalForCapUs = if (maxStreamFps > 0) 1_000_000L / maxStreamFps.toLong() else 33_333L
        return maxOf(frameDurationUs, minIntervalForCapUs)
    }

    private fun parkUntilSignal() {
        if (released.get()) return
        val seenTarget = requestedTargetUs.get()
        workerParked.set(true)
        // Store-load barrier: re-check target after arming workerParked so a wake is never missed.
        if (released.get() || requestedTargetUs.get() != seenTarget) {
            workerParked.set(false)
            return
        }
        LockSupport.parkNanos(250_000_000L)
        workerParked.set(false)
    }

    private fun markPermanentlyFailed() {
        isFailed = true
        onPermanentlyFailed?.invoke()
    }

    private fun prepareExtractor(): Boolean {
        val file = File(mediaPath)
        if (!file.exists() || !file.canRead()) return false
        var createdExt: MediaExtractor? = null
        return try {
            val ext = MediaExtractor()
            createdExt = ext
            ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
            ext.setDataSource(mediaPath)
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
            if (track < 0 || format == null) {
                ext.release()
                ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
                return false
            }
            ext.selectTrack(track)
            extractor = ext
            createdExt = null
            videoTrackIndex = track

            val rawMime = format.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            if (rawMime.contains("dolby-vision", ignoreCase = true)) {
                currentMime = MediaFormat.MIMETYPE_VIDEO_HEVC
                format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
                try {
                    if (format.containsKey(MediaFormat.KEY_PROFILE)) format.setInteger(MediaFormat.KEY_PROFILE, 0)
                    if (format.containsKey(MediaFormat.KEY_LEVEL)) format.setInteger(MediaFormat.KEY_LEVEL, 0)
                } catch (_: Throwable) {}
            } else {
                currentMime = rawMime
            }

            val rawW = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
            val rawH = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
            val rot = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
            } else {
                0
            }
            if (rawW > 0 && rawH > 0) {
                if (rot == 90 || rot == 270) {
                    displayWidth = rawH
                    displayHeight = rawW
                } else {
                    displayWidth = rawW
                    displayHeight = rawH
                }
            }

            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                val fps = try {
                    format.getInteger(MediaFormat.KEY_FRAME_RATE)
                } catch (_: Throwable) {
                    try { format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() } catch (_: Throwable) { 0 }
                }
                if (fps in 1..240) {
                    frameDurationUs = 1_000_000L / fps.toLong()
                }
            }
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                try {
                    val d = format.getLong(MediaFormat.KEY_DURATION)
                    if (d > 0L) mediaDurationUs = d
                } catch (_: Throwable) {}
            }
            videoFormat = format
            true
        } catch (_: Throwable) {
            createdExt?.let { leaked ->
                try { leaked.release() } catch (_: Throwable) {}
                ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
            }
            false
        }
    }

    private fun openCodec(preferHardware: Boolean): Boolean {
        val ext = extractor ?: return false
        val format = videoFormat ?: return false
        val targetMime = currentMime.ifEmpty { MediaFormat.MIMETYPE_VIDEO_AVC }

        if (surface == null) {
            surface = try {
                Surface(surfaceTexture).also {
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.SURFACE, "pip:$itemId")
                }
            } catch (_: Throwable) {
                return false
            }
        }
        val decSurface = surface ?: return false

        var createdCodec: MediaCodec? = null
        var isHw = false

        // Pass 1: Hardware decoder with best-effort priority (1) so Main Video (priority 0)
        // ALWAYS wins hardware media resources on Android 11+ SoCs.
        if (preferHardware) {
            try {
                val hwFormat = ext.getTrackFormat(videoTrackIndex)
                hwFormat.setString(MediaFormat.KEY_MIME, targetMime)
                try {
                    hwFormat.setInteger(MediaFormat.KEY_PRIORITY, 1)
                    if (Build.VERSION.SDK_INT >= 30) {
                        hwFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                } catch (_: Throwable) {}
                val dec = MediaCodec.createDecoderByType(targetMime)
                createdCodec = dec
                ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                dec.configure(hwFormat, decSurface, null, 0)
                dec.start()
                isHw = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) dec.codecInfo.isHardwareAccelerated
                    else !dec.name.startsWith("c2.android.", ignoreCase = true) &&
                        !dec.name.startsWith("OMX.google.", ignoreCase = true)
                } catch (_: Throwable) {
                    true
                }
            } catch (_: Throwable) {
                createdCodec?.let {
                    try { it.release() } catch (_: Throwable) {}
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                }
                createdCodec = null
            }

            // Pass 2: Clean hardware track format without vendor priority/low-latency hints
            if (createdCodec == null) {
                try {
                    val cleanFormat = ext.getTrackFormat(videoTrackIndex)
                    cleanFormat.setString(MediaFormat.KEY_MIME, targetMime)
                    val dec = MediaCodec.createDecoderByType(targetMime)
                    createdCodec = dec
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    dec.configure(cleanFormat, decSurface, null, 0)
                    dec.start()
                    isHw = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) dec.codecInfo.isHardwareAccelerated
                        else !dec.name.startsWith("c2.android.", ignoreCase = true) &&
                            !dec.name.startsWith("OMX.google.", ignoreCase = true)
                    } catch (_: Throwable) {
                        true
                    }
                } catch (_: Throwable) {
                    createdCodec?.let {
                        try { it.release() } catch (_: Throwable) {}
                        ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    }
                    createdCodec = null
                }
            }
        }

        // Pass 3: Software MediaCodec fallback (c2.android.* / OMX.google.*)
        // Sequential SW decode to SurfaceTexture runs smoothly with zero HW contention.
        if (createdCodec == null) {
            val swName = findSoftwareDecoderName(targetMime)
            if (swName != null) {
                try {
                    val swFormat = ext.getTrackFormat(videoTrackIndex)
                    swFormat.setString(MediaFormat.KEY_MIME, targetMime)
                    val dec = MediaCodec.createByCodecName(swName)
                    createdCodec = dec
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    dec.configure(swFormat, decSurface, null, 0)
                    dec.start()
                    isHw = false
                    swFallbackUsed = true
                } catch (_: Throwable) {
                    createdCodec?.let {
                        try { it.release() } catch (_: Throwable) {}
                        ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    }
                    createdCodec = null
                }
            }
        }

        if (createdCodec == null) {
            return false
        }

        codec = createdCodec
        isUsingHardwareCodec = isHw
        codecInitialized = true
        inputEos = false
        outputEos = false
        currentDecoderPtsUs = -1L
        lastOutputProgressMs = SystemClock.elapsedRealtime()
        consecutiveZeroOutputPasses = 0
        return true
    }

    private fun seekAndFlush(targetUs: Long): Boolean {
        val ext = extractor ?: return false
        val dec = codec ?: return false
        return try {
            ext.seekTo(targetUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            dec.flush()
            inputEos = false
            outputEos = false
            currentDecoderPtsUs = -1L
            consecutiveZeroOutputPasses = 0
            lastOutputProgressMs = SystemClock.elapsedRealtime()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun decodeUntilTarget(initialTargetUs: Long, fromSeek: Boolean) {
        val ext = extractor ?: return
        val dec = codec ?: return
        val effectiveFrameDurUs = computeEffectiveFrameDurationUs()
        val halfFrameUs = (effectiveFrameDurUs / 2L).coerceAtLeast(8_000L)
        var targetUs = initialTargetUs
        var renderedIntermediateForSeek = false
        val passStartMs = SystemClock.elapsedRealtime()
        var pendingOutIdx = -1
        var pendingOutPtsUs = -1L
        var eosEmptyRetries = 0
        var producedAnyOutput = false

        try {
            while (!released.get() && !outputEos) {
                // Re-read live playhead target so rapid scrubbing or playback never chases stale timestamps.
                val liveTargetUs = requestedTargetUs.get()
                if (liveTargetUs >= 0L && liveTargetUs != targetUs) {
                    if (fromSeek && abs(liveTargetUs - targetUs) > PipDecodePolicy.DEFAULT_FORWARD_SEEK_THRESHOLD_US) {
                        // User scrubbed far away mid-catch-up: abort stale catch-up immediately.
                        break
                    }
                    if (fromSeek && currentDecoderPtsUs >= 0L && liveTargetUs < currentDecoderPtsUs - effectiveFrameDurUs * 2L) {
                        // User scrubbed backward mid-catch-up: abort immediately and seek backward.
                        break
                    }
                    targetUs = liveTargetUs
                }

                // 1. Burst-feed up to 8 input samples without blocking
                var fed = 0
                while (fed < 8 && !inputEos && !released.get()) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val sampleSize = ext.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val sampleTimeUs = ext.sampleTime.coerceAtLeast(0L)
                            val flags = FrameSource.mapExtractorFlagsToCodecFlags(ext.sampleFlags)
                            dec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, flags)
                            ext.advance()
                        }
                    }
                    fed++
                }

                // 2. Drain decoded output frames
                val waitUs = if (inputEos) 4_000L else 5_000L
                val outIdx = dec.dequeueOutputBuffer(bufferInfo, waitUs)
                if (outIdx >= 0) {
                    eosEmptyRetries = 0
                    producedAnyOutput = true
                    consecutiveZeroOutputPasses = 0
                    lastOutputProgressMs = SystemClock.elapsedRealtime()

                    val ptsUs = bufferInfo.presentationTimeUs
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val hasPayload = bufferInfo.size > 0
                    if (isEos) {
                        outputEos = true
                        if (hasPayload && ptsUs > lastVideoPtsUs) {
                            lastVideoPtsUs = ptsUs
                        } else if (pendingOutPtsUs > lastVideoPtsUs) {
                            lastVideoPtsUs = pendingOutPtsUs
                        }
                    }

                    if (isEos && !hasPayload) {
                        dec.releaseOutputBuffer(outIdx, false)
                        break
                    }

                    currentDecoderPtsUs = ptsUs
                    if (ptsUs > lastVideoPtsUs) {
                        lastVideoPtsUs = ptsUs
                    }

                    val latestTarget = requestedTargetUs.get().let { if (it >= 0L) it else targetUs }
                    targetUs = latestTarget

                    val atClipEnd = outputEos ||
                        (mediaDurationUs > 0L && ptsUs >= mediaDurationUs - effectiveFrameDurUs)

                    if (ptsUs >= targetUs - halfFrameUs || atClipEnd) {
                        // Discard any older queued intermediate frame and present the target frame.
                        if (pendingOutIdx >= 0) {
                            dec.releaseOutputBuffer(pendingOutIdx, false)
                            pendingOutIdx = -1
                        }
                        dec.releaseOutputBuffer(outIdx, true)
                        lastRenderedPtsUs = ptsUs
                        return
                    } else {
                        // Intermediate frame during seek catch-up or >1x playback:
                        // If this is a cold start or a slow seek catch-up (> 24ms), present one
                        // preview frame immediately so PIP never stays blank/frozen while catching up.
                        val nowMs = SystemClock.elapsedRealtime()
                        val shouldShowPreviewKeyframe =
                            (lastRenderedPtsUs < 0L) ||
                            (fromSeek && !renderedIntermediateForSeek && (nowMs - passStartMs) >= 24L)
                        if (shouldShowPreviewKeyframe) {
                            if (pendingOutIdx >= 0) {
                                dec.releaseOutputBuffer(pendingOutIdx, false)
                                pendingOutIdx = -1
                            }
                            dec.releaseOutputBuffer(outIdx, true)
                            lastRenderedPtsUs = ptsUs
                            renderedIntermediateForSeek = true
                        } else {
                            if (pendingOutIdx >= 0) {
                                dec.releaseOutputBuffer(pendingOutIdx, false)
                            }
                            pendingOutIdx = outIdx
                            pendingOutPtsUs = ptsUs
                        }
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    try {
                        val outFmt = dec.outputFormat
                        updateDisplayDimensionsFromOutputFormat(outFmt)
                    } catch (_: Throwable) {}
                } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    continue
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (inputEos) {
                        eosEmptyRetries++
                        if (eosEmptyRetries >= 15) {
                            outputEos = true
                            break
                        }
                    } else if (!producedAnyOutput) {
                        consecutiveZeroOutputPasses++
                        val stalledMs = SystemClock.elapsedRealtime() - lastOutputProgressMs
                        if (PipDecodePolicy.isStreamStalled(consecutiveZeroOutputPasses, stalledMs)) {
                            if (pendingOutIdx >= 0) {
                                dec.releaseOutputBuffer(pendingOutIdx, false)
                                pendingOutIdx = -1
                            }
                            if (!attemptCodecRecovery(targetUs)) {
                                markPermanentlyFailed()
                            }
                            return
                        }
                        // Only yield back to outer loop once we have a valid decoder PTS;
                        // during post-seek warmup (currentDecoderPtsUs < 0L), keep feeding/draining
                        // so 4K/HEVC B-frame pipelines are never prematurely flushed.
                        if (currentDecoderPtsUs >= 0L && (SystemClock.elapsedRealtime() - passStartMs) >= 25L) {
                            break
                        }
                    } else if (currentDecoderPtsUs >= 0L && (SystemClock.elapsedRealtime() - passStartMs) >= 30L) {
                        // Bounded slice: render newest pending frame if we made progress
                        break
                    }
                }
            }

            // If we hit EOS or finished a bounded slice with a newer decoded frame held in pendingOutIdx,
            // present it so playback stays visually advancing without stalling.
            if (pendingOutIdx >= 0 && !released.get()) {
                val shouldPresent = outputEos || lastRenderedPtsUs < 0L || pendingOutPtsUs > lastRenderedPtsUs
                dec.releaseOutputBuffer(pendingOutIdx, shouldPresent)
                if (shouldPresent) {
                    lastRenderedPtsUs = pendingOutPtsUs
                }
                pendingOutIdx = -1
            }
        } catch (_: Throwable) {
            if (pendingOutIdx >= 0) {
                try { dec.releaseOutputBuffer(pendingOutIdx, false) } catch (_: Throwable) {}
            }
            if (!released.get()) {
                if (!attemptCodecRecovery(targetUs)) {
                    markPermanentlyFailed()
                }
            }
        }
    }

    private fun updateDisplayDimensionsFromOutputFormat(outFmt: MediaFormat) {
        if (displayWidth > 0 && displayHeight > 0) return
        val w = if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) outFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
        val h = if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) outFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
        if (w > 0 && h > 0) {
            displayWidth = w
            displayHeight = h
        }
    }

    private fun attemptCodecRecovery(targetUs: Long): Boolean {
        if (released.get()) return false
        recoveryAttempts++
        if (recoveryAttempts > 2) return false

        // Tear down only the wedged MediaCodec (keep extractor & surface alive) and demote to SW codec.
        codec?.let { old ->
            try { old.stop() } catch (_: Throwable) {}
            try { old.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
        }
        codec = null
        isUsingHardwareCodec = false
        swFallbackUsed = true

        if (!openCodec(preferHardware = false)) {
            return false
        }
        return seekAndFlush(targetUs)
    }

    private fun closeAllNativeResources() {
        codec?.let { dec ->
            try { dec.stop() } catch (_: Throwable) {}
            try { dec.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
        }
        codec = null
        isUsingHardwareCodec = false

        extractor?.let { ext ->
            try { ext.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
        }
        extractor = null

        surface?.let { surf ->
            try { surf.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, "pip:$itemId")
        }
        surface = null

        try {
            surfaceTexture.setOnFrameAvailableListener(null)
            surfaceTexture.release()
            ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE_TEXTURE, "pip:$itemId")
        } catch (_: Throwable) {}
    }

    private fun findSoftwareDecoderName(mime: String): String? {
        return try {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            for (info in codecList.codecInfos) {
                if (info.isEncoder) continue
                val name = info.name
                if (name.startsWith("c2.android.", ignoreCase = true) ||
                    name.startsWith("OMX.google.", ignoreCase = true)
                ) {
                    if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                        return name
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }
}
