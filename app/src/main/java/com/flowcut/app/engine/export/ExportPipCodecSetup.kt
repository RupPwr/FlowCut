package com.flowcut.app.engine.export

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.view.Surface
import com.flowcut.app.engine.LayerTexture
import com.flowcut.app.engine.perf.ResourceTracker
import com.flowcut.app.engine.perf.ResourceTracker.ResourceType

/** Reusable zero-allocation frame holder returned by [ExportPipDecoder] on the export EGL thread. */
class ExportPipFrameTexture(
    override var texId: Int = 0,
    override var width: Int = 0,
    override var height: Int = 0,
    override var isExternalOes: Boolean = true,
    override val stMatrix: FloatArray = FloatArray(16)
) : LayerTexture

/** Mockable contract for a sequential offline export PiP video decoder. */
interface ExportPipDecoder {
    val itemId: String
    val isUsingHardware: Boolean
    val isFailed: Boolean
    fun decodeFrameAt(sourceTimeUs: Long): ExportPipFrameTexture?
    fun release()
}

internal data class ExportPipTrackInfo(
    val trackIndex: Int,
    val mime: String,
    val displayWidth: Int,
    val displayHeight: Int,
    val frameDurationUs: Long,
    val durationUs: Long
)

internal data class OpenedPipCodec(
    val codec: MediaCodec,
    val isHardware: Boolean
)

/**
 * Low-level MediaExtractor track probing, GL OES texture setup, and HW -> SW MediaCodec opener
 * shared by [ExportPipStreamDecoder].
 */
internal object ExportPipCodecSetup {

    fun probeVideoTrack(extractor: MediaExtractor, fallbackW: Int, fallbackH: Int): ExportPipTrackInfo? {
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: return null
        extractor.selectTrack(track)
        val fmt = extractor.getTrackFormat(track)
        val rawMime = fmt.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
        val mime = if (rawMime.contains("dolby-vision", ignoreCase = true)) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            rawMime
        }
        val (w, h) = resolveDisplayDimensions(fmt, fallbackW, fallbackH)
        var frameDurationUs = 33_333L
        if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            val fps = runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE) }
                .getOrElse { runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }.getOrDefault(30) }
            if (fps in 1..240) frameDurationUs = 1_000_000L / fps.toLong()
        }
        val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
            runCatching { fmt.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(-1L)
        } else -1L
        return ExportPipTrackInfo(track, mime, w, h, frameDurationUs, durationUs)
    }

    fun resolveDisplayDimensions(fmt: MediaFormat, fallbackW: Int, fallbackH: Int): Pair<Int, Int> {
        val rawW = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
        val rawH = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
        val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
            ((fmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
        } else 0
        if (rawW <= 0 || rawH <= 0) return fallbackW to fallbackH
        return if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
    }

    fun createOesTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        if (id <= 0) return 0
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return id
    }

    /**
     * Opens a MediaCodec decoder for [mime] targeting [surface].
     * Pass 1 tries HW (priority 1 so Main Decode + Export Encode keep priority 0) when [preferHardware]
     * is true; Pass 2 falls back to a verified SW decoder (`c2.android.*` / `OMX.google.*`).
     */
    fun openCodec(
        extractor: MediaExtractor,
        trackIndex: Int,
        mime: String,
        surface: Surface,
        preferHardware: Boolean,
        disableOperatingRateKey: Boolean,
        tag: String
    ): OpenedPipCodec? {
        if (preferHardware) {
            tryStartCodec(extractor, trackIndex, mime, surface, null, 1, disableOperatingRateKey, tag)?.let {
                return it
            }
            com.flowcut.app.engine.perf.DeviceCapabilityStore.recordRuntimeFailure(
                com.flowcut.app.engine.perf.RuntimeFailureSignal.PIP_HW_DECODE_STALL
            )
        }
        val swName = findSoftwareDecoderName(mime) ?: return null
        return tryStartCodec(extractor, trackIndex, mime, surface, swName, null, disableOperatingRateKey, tag)
    }

    private fun tryStartCodec(
        extractor: MediaExtractor,
        trackIndex: Int,
        mime: String,
        surface: Surface,
        codecName: String?,
        priority: Int?,
        disableOperatingRateKey: Boolean,
        tag: String
    ): OpenedPipCodec? {
        var candidate: MediaCodec? = null
        return try {
            val fmt = extractor.getTrackFormat(trackIndex).apply {
                setString(MediaFormat.KEY_MIME, mime)
                if (disableOperatingRateKey && containsKey(MediaFormat.KEY_OPERATING_RATE)) {
                    runCatching { removeKey(MediaFormat.KEY_OPERATING_RATE) }
                }
                if (priority != null) runCatching { setInteger(MediaFormat.KEY_PRIORITY, priority) }
            }
            val dec = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            candidate = dec
            ResourceTracker.onCreated(ResourceType.MEDIA_CODEC, tag)
            dec.configure(fmt, surface, null, 0)
            dec.start()
            OpenedPipCodec(dec, isHardware = if (codecName != null) false else isHardwareCodec(dec))
        } catch (_: Throwable) {
            candidate?.let {
                runCatching { it.release() }
                ResourceTracker.onReleased(ResourceType.MEDIA_CODEC, tag)
            }
            null
        }
    }

    private fun isHardwareCodec(dec: MediaCodec): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) dec.codecInfo.isHardwareAccelerated
        else !dec.name.startsWith("c2.android.", ignoreCase = true) &&
            !dec.name.startsWith("OMX.google.", ignoreCase = true)
    }.getOrDefault(true)

    private fun findSoftwareDecoderName(mime: String): String? = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            if (info.isEncoder) return@firstOrNull false
            val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isSoftwareOnly
            } else {
                info.name.startsWith("c2.android.", ignoreCase = true) ||
                    info.name.startsWith("omx.google.", ignoreCase = true)
            }
            isSw && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }?.name
    }.getOrNull()
}
