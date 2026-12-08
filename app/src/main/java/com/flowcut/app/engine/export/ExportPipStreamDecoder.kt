package com.flowcut.app.engine.export

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES20
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import com.flowcut.app.engine.FrameSource
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.ResourceTracker
import com.flowcut.app.engine.perf.ResourceTracker.ResourceType
import java.io.File

/**
 * Forward-only, deterministic sequential `MediaExtractor` + `MediaCodec` -> `SurfaceTexture` OES
 * decoder for offline frame-by-frame PiP export.
 *
 * - Advances sequentially on monotonic forward timestamps without seeking back to keyframes.
 * - Handles backward jumps (looped/reversed PiP) with a single `SEEK_TO_PREVIOUS_SYNC` + forward step.
 * - Enforces `DeviceQuirks` (`disableOperatingRateKey`, `preferSoftwarePipDecode`), Pass 1 HW ->
 *   Pass 2 SW recovery, bounded dequeue timeouts, and reverse-order teardown.
 */
class ExportPipStreamDecoder(
    override val itemId: String,
    private val mediaPath: String,
    private val allowHardware: Boolean,
    private val callbackHandler: Handler,
    private val intrinsicWidth: Int = 0,
    private val intrinsicHeight: Int = 0,
    private val disableOperatingRateKey: Boolean = DeviceCapabilityStore.currentQuirks().disableOperatingRateKey,
    private val frameGateTimeoutMs: Long = DEFAULT_FRAME_GATE_TIMEOUT_MS,
    private val maxDecodeStepMs: Long = DEFAULT_MAX_DECODE_STEP_MS,
    private val isCancelled: () -> Boolean = { false }
) : ExportPipDecoder {

    private val frameTexture = ExportPipFrameTexture()
    private val frameGate = FrameGate()
    private val bufferInfo = MediaCodec.BufferInfo()
    private val tag = "export-pip:$itemId"

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var oesTexId = 0
    private var videoTrackIndex = -1
    private var currentMime = MediaFormat.MIMETYPE_VIDEO_AVC
    private var displayWidth = intrinsicWidth.coerceAtLeast(0)
    private var displayHeight = intrinsicHeight.coerceAtLeast(0)
    private var frameDurationUs = 33_333L
    private var mediaDurationUs = -1L

    private var prepared = false
    private var released = false
    private var inputEos = false
    private var outputEos = false
    private var hasLatchedFrame = false
    private var currentDecoderPtsUs = -1L
    private var lastRenderedPtsUs = -1L
    private var swRecoveryAttempted = false

    override var isUsingHardware = false
        private set
    override var isFailed = false
        private set

    override fun decodeFrameAt(sourceTimeUs: Long): ExportPipFrameTexture? {
        if (released || isFailed || isCancelled()) return null
        if (!prepared && !prepare()) return failAndRelease()

        val targetUs = if (mediaDurationUs > 0L) sourceTimeUs.coerceIn(0L, (mediaDurationUs - 1_000L).coerceAtLeast(0L))
        else sourceTimeUs.coerceAtLeast(0L)
        val halfFrameUs = (frameDurationUs / 2L).coerceAtLeast(4_000L)

        // Reuse latched frame for duplicate timestamps (slow-mo PiP) or clip tail after EOS.
        if (hasLatchedFrame && lastRenderedPtsUs >= 0L && targetUs >= lastRenderedPtsUs) {
            if ((targetUs - lastRenderedPtsUs) < halfFrameUs || outputEos) return frameTexture
        }

        val first = runCatching { decodeFrameInternal(targetUs, halfFrameUs) }.getOrNull()
        if (first != null) return first

        // Runtime HW -> SW demotion once before letting ExportPipDecoderManager fall back to RetrieverPool.
        if (isUsingHardware && !swRecoveryAttempted && !released && !isCancelled()) {
            swRecoveryAttempted = true
            releaseCodecOnly()
            if (openCodec(preferHardware = false) && seekToPreviousSyncAndFlush(targetUs)) {
                runCatching { decodeFrameInternal(targetUs, halfFrameUs) }.getOrNull()?.let { return it }
            }
        }
        return failAndRelease()
    }

    private fun failAndRelease(): ExportPipFrameTexture? { isFailed = true; release(); return null }

    private fun decodeFrameInternal(targetUs: Long, halfFrameUs: Long): ExportPipFrameTexture? {
        val ext = extractor ?: return null
        val dec = codec ?: return null
        val st = surfaceTexture ?: return null

        val needsSeek = when {
            currentDecoderPtsUs < 0L -> targetUs > frameDurationUs
            targetUs < currentDecoderPtsUs - frameDurationUs -> true // Backward jump (loop/reverse)
            targetUs - currentDecoderPtsUs > FORWARD_SEEK_LEAP_US -> true
            else -> false
        }
        if (needsSeek && !seekToPreviousSyncAndFlush(targetUs)) return null

        val deadlineMs = SystemClock.uptimeMillis() + maxDecodeStepMs
        var pendingIdx = -1
        var pendingPtsUs = -1L
        var eosEmptyRetries = 0
        try {
            while (!released && !isCancelled()) {
                if (SystemClock.uptimeMillis() >= deadlineMs) return null
                feedInputSamples(ext, dec)

                val outIdx = dec.dequeueOutputBuffer(bufferInfo, 5_000L)
                if (outIdx >= 0) {
                    eosEmptyRetries = 0
                    val ptsUs = bufferInfo.presentationTimeUs
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (isEos) outputEos = true

                    if (isEos && bufferInfo.size <= 0) {
                        dec.releaseOutputBuffer(outIdx, false)
                        val res = flushPendingOrLatched(dec, st, pendingIdx, pendingPtsUs)
                        pendingIdx = -1
                        return res
                    }

                    currentDecoderPtsUs = ptsUs
                    val atClipEnd = outputEos || (mediaDurationUs > 0L && ptsUs >= mediaDurationUs - frameDurationUs)
                    if (ptsUs >= targetUs - halfFrameUs || atClipEnd) {
                        if (pendingIdx >= 0) {
                            dec.releaseOutputBuffer(pendingIdx, false)
                            pendingIdx = -1
                        }
                        return if (latchOutputBuffer(dec, st, outIdx, ptsUs)) frameTexture else null
                    }
                    if (pendingIdx >= 0) dec.releaseOutputBuffer(pendingIdx, false)
                    pendingIdx = outIdx
                    pendingPtsUs = ptsUs
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val (w, h) = ExportPipCodecSetup.resolveDisplayDimensions(dec.outputFormat, displayWidth, displayHeight)
                    displayWidth = w
                    displayHeight = h
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputEos && ++eosEmptyRetries >= MAX_EOS_EMPTY_RETRIES) {
                    outputEos = true
                    val res = flushPendingOrLatched(dec, st, pendingIdx, pendingPtsUs)
                    pendingIdx = -1
                    return res
                }
            }
            return null
        } finally {
            if (pendingIdx >= 0) runCatching { dec.releaseOutputBuffer(pendingIdx, false) }
        }
    }

    private fun feedInputSamples(ext: MediaExtractor, dec: MediaCodec) {
        var fed = 0
        while (fed < 4 && !inputEos) {
            val inIdx = dec.dequeueInputBuffer(0L)
            if (inIdx < 0) break
            dec.getInputBuffer(inIdx)?.let { buf ->
                buf.clear()
                val size = ext.readSampleData(buf, 0)
                if (size < 0) {
                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputEos = true
                } else {
                    val flags = FrameSource.mapExtractorFlagsToCodecFlags(ext.sampleFlags)
                    dec.queueInputBuffer(inIdx, 0, size, ext.sampleTime.coerceAtLeast(0L), flags)
                    ext.advance()
                }
            }
            fed++
        }
    }

    private fun flushPendingOrLatched(
        dec: MediaCodec, st: SurfaceTexture, pendingIdx: Int, pendingPtsUs: Long
    ): ExportPipFrameTexture? = when {
        pendingIdx >= 0 -> if (latchOutputBuffer(dec, st, pendingIdx, pendingPtsUs)) frameTexture else null
        hasLatchedFrame -> frameTexture
        else -> null
    }

    private fun latchOutputBuffer(dec: MediaCodec, st: SurfaceTexture, outIdx: Int, ptsUs: Long): Boolean {
        frameGate.arm()
        dec.releaseOutputBuffer(outIdx, true)
        if (!frameGate.await(frameGateTimeoutMs)) return false
        st.updateTexImage()
        st.getTransformMatrix(frameTexture.stMatrix)
        frameTexture.texId = oesTexId
        frameTexture.width = if (displayWidth > 0) displayWidth else 640
        frameTexture.height = if (displayHeight > 0) displayHeight else 360
        frameTexture.isExternalOes = true
        lastRenderedPtsUs = ptsUs
        hasLatchedFrame = true
        return true
    }

    private fun seekToPreviousSyncAndFlush(targetUs: Long): Boolean {
        val ext = extractor ?: return false
        val dec = codec ?: return false
        return runCatching {
            ext.seekTo(targetUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            dec.flush()
            inputEos = false; outputEos = false; currentDecoderPtsUs = -1L
            true
        }.getOrDefault(false)
    }

    private fun prepare(): Boolean {
        val file = File(mediaPath)
        if (!file.exists() || !file.canRead()) return false
        return runCatching {
            val ext = MediaExtractor().also { ResourceTracker.onCreated(ResourceType.MEDIA_EXTRACTOR, tag) }
            extractor = ext
            ext.setDataSource(mediaPath)
            val info = ExportPipCodecSetup.probeVideoTrack(ext, displayWidth, displayHeight) ?: return false
            videoTrackIndex = info.trackIndex
            currentMime = info.mime
            displayWidth = info.displayWidth
            displayHeight = info.displayHeight
            frameDurationUs = info.frameDurationUs
            mediaDurationUs = info.durationUs

            oesTexId = ExportPipCodecSetup.createOesTexture()
            if (oesTexId <= 0) return false
            val st = SurfaceTexture(oesTexId).apply { setOnFrameAvailableListener({ frameGate.signal() }, callbackHandler) }
            ResourceTracker.onCreated(ResourceType.SURFACE_TEXTURE, tag)
            surfaceTexture = st
            surface = Surface(st).also { ResourceTracker.onCreated(ResourceType.SURFACE, tag) }

            val preferHw = allowHardware && !DeviceCapabilityStore.currentQuirks().preferSoftwarePipDecode
            if (!openCodec(preferHardware = preferHw)) return false
            prepared = true
            true
        }.getOrDefault(false)
    }

    private fun openCodec(preferHardware: Boolean): Boolean {
        val ext = extractor ?: return false
        val decSurface = surface ?: return false
        val opened = ExportPipCodecSetup.openCodec(
            ext, videoTrackIndex, currentMime, decSurface, preferHardware, disableOperatingRateKey, tag
        ) ?: return false
        codec = opened.codec
        isUsingHardware = opened.isHardware
        return true
    }

    private fun releaseCodecOnly() {
        codec?.let {
            runCatching { it.stop() }; runCatching { it.release() }
            ResourceTracker.onReleased(ResourceType.MEDIA_CODEC, tag)
        }
        codec = null
        isUsingHardware = false
    }

    /** Strict reverse-order teardown: MediaCodec -> Surface -> SurfaceTexture -> MediaExtractor -> GL OES texture. */
    override fun release() {
        if (released) return
        released = true
        frameGate.cancel()
        releaseCodecOnly()
        surface?.let { runCatching { it.release() }; ResourceTracker.onReleased(ResourceType.SURFACE, tag) }
        surface = null
        surfaceTexture?.let { runCatching { it.setOnFrameAvailableListener(null) }; runCatching { it.release() }; ResourceTracker.onReleased(ResourceType.SURFACE_TEXTURE, tag) }
        surfaceTexture = null
        extractor?.let { runCatching { it.release() }; ResourceTracker.onReleased(ResourceType.MEDIA_EXTRACTOR, tag) }
        extractor = null
        if (oesTexId > 0) { runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }; oesTexId = 0 }
        frameTexture.texId = 0
    }

    companion object {
        private const val DEFAULT_FRAME_GATE_TIMEOUT_MS = 1_500L
        private const val DEFAULT_MAX_DECODE_STEP_MS = 2_500L
        private const val FORWARD_SEEK_LEAP_US = 2_500_000L
        private const val MAX_EOS_EMPTY_RETRIES = 40
    }
}
