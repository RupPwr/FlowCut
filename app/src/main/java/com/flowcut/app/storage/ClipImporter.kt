package com.flowcut.app.storage

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.Surface
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.engine.export.FrameGate
import com.flowcut.app.engine.media.ColorInfoCheck
import com.flowcut.app.model.Clip
import com.flowcut.app.model.MAX_1080P_LONG_SIDE
import com.flowcut.app.model.MAX_1080P_SHORT_SIDE
import com.flowcut.app.model.MAX_4K_LONG_SIDE
import com.flowcut.app.model.MAX_4K_SHORT_SIDE
import com.flowcut.app.model.MAX_CLIP_MS
import com.flowcut.app.model.MAX_SIDE_PX
import com.flowcut.app.model.MAX_TOTAL_MS
import com.flowcut.app.model.MIN_CLIP_MS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.roundToInt

sealed class ImportValidationResult {
    data class Success(val clip: Clip) : ImportValidationResult()
    data class Error(val message: String) : ImportValidationResult()
}

sealed class ProbeVideoResult {
    data class Success(val candidate: PreEditVideoCandidate) : ProbeVideoResult()
    data class Error(val message: String) : ProbeVideoResult()
}

data class ImportedSegmentResult(
    val clip: Clip,
    val timeMap: TimeMap?,
    val naturalDurationUs: Long
)

class ClipImporter(private val context: Context) {

    private val importerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun release() {
        importerScope.cancel()
    }

    private val clipsDir: File
        get() = File(context.filesDir, "clips").apply { if (!exists()) mkdirs() }

    suspend fun importUris(
        uris: List<Uri>,
        currentTotalMs: Long,
        onProgress: (current: Int, total: Int) -> Unit,
        onError: (message: String) -> Unit,
        onProgressFraction: (Float) -> Unit = {},
        onClipReady: ((Clip, TimeMap?) -> Unit)? = null
    ): List<Clip> = withContext(Dispatchers.IO) {
        val importedClips = mutableListOf<Clip>()
        var runningTotalMs = currentTotalMs
        val total = uris.size

        for ((index, uri) in uris.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(index + 1, total)
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 0f))
            val res = validateAndImport(
                uri = uri,
                currentTotalMs = runningTotalMs,
                isCancelled = { !coroutineContext.isActive },
                onProgressFraction = { itemFrac ->
                    onProgressFraction(ImportProgressMath.overallProgress(index, total, itemFrac))
                }
            )
            when (res) {
                is ImportValidationResult.Success -> {
                    importedClips.add(res.clip)
                    runningTotalMs += res.clip.durationMs
                    onClipReady?.invoke(res.clip, null)
                }
                is ImportValidationResult.Error -> {
                    withContext(Dispatchers.Main) {
                        onError(res.message)
                    }
                }
            }
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 1f))
        }
        importedClips
    }

    /**
     * Imports already-probed [PreEditVideoCandidate] entries without running a redundant
     * second MediaExtractor + MediaMetadataRetriever probe pass per clip.
     */
    suspend fun importProbedCandidates(
        candidates: List<PreEditVideoCandidate>,
        currentTotalMs: Long,
        onProgress: (current: Int, total: Int) -> Unit,
        onError: (message: String) -> Unit,
        onProgressFraction: (Float) -> Unit = {},
        onClipReady: ((Clip, TimeMap?) -> Unit)? = null
    ): List<Clip> = withContext(Dispatchers.IO) {
        val importedClips = mutableListOf<Clip>()
        var runningTotalMs = currentTotalMs
        val total = candidates.size

        for ((index, candidate) in candidates.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(index + 1, total)
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 0f))
            val res = importSingleCandidate(
                candidate = candidate,
                currentTotalMs = runningTotalMs,
                isCancelled = { !coroutineContext.isActive },
                onProgressFraction = { itemFrac ->
                    onProgressFraction(ImportProgressMath.overallProgress(index, total, itemFrac))
                }
            )
            when (res) {
                is ImportValidationResult.Success -> {
                    importedClips.add(res.clip)
                    runningTotalMs += res.clip.durationMs
                    onClipReady?.invoke(res.clip, null)
                }
                is ImportValidationResult.Error -> {
                    withContext(Dispatchers.Main) {
                        onError(res.message)
                    }
                }
            }
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 1f))
        }
        importedClips
    }

    /**
     * Fast metadata & codec probe directly on ContentResolver URIs (zero file copy).
     * Never rejects videos solely for exceeding 15 minutes so they can be trimmed in Pre-Editing Canvas.
     */
    suspend fun probeUris(
        uris: List<Uri>,
        onProgress: (current: Int, total: Int) -> Unit,
        onError: (message: String) -> Unit,
        onProgressFraction: (Float) -> Unit = {}
    ): List<PreEditVideoCandidate> = withContext(Dispatchers.IO) {
        val results = mutableListOf<PreEditVideoCandidate>()
        val total = uris.size
        for ((index, uri) in uris.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(index + 1, total)
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 0.2f))
            when (val res = probeSingleUri(uri, index)) {
                is ProbeVideoResult.Success -> results.add(res.candidate)
                is ProbeVideoResult.Error -> {
                    withContext(Dispatchers.Main) {
                        onError(res.message)
                    }
                }
            }
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 1f))
        }
        results
    }

    private fun copyStreamWithProgress(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        isCancelled: () -> Boolean,
        onFraction: (Float) -> Unit
    ) {
        val buffer = ByteArray(512 * 1024)
        var copied = 0L
        var lastReportedPct = -1
        while (true) {
            if (isCancelled()) throw CancellationException("Import cancelled")
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) {
                output.write(buffer, 0, read)
                copied += read
                if (totalBytes > 0L) {
                    val frac = ImportProgressMath.copyFraction(copied, totalBytes)
                    val pct = (frac * 100f).toInt()
                    if (pct >= lastReportedPct + 2 || pct == 100) {
                        lastReportedPct = pct
                        onFraction(frac)
                    }
                }
            }
        }
        output.flush()
        onFraction(1f)
    }

    private fun importSingleCandidate(
        candidate: PreEditVideoCandidate,
        currentTotalMs: Long,
        isCancelled: () -> Boolean,
        onProgressFraction: (Float) -> Unit
    ): ImportValidationResult {
        if (isCancelled()) throw CancellationException("Import cancelled")

        val shortSide = minOf(candidate.displayWidth, candidate.displayHeight)
        val longSide = maxOf(candidate.displayWidth, candidate.displayHeight)
        if (candidate.durationMs < MIN_CLIP_MS) {
            return ImportValidationResult.Error("Clip must be at least 1 second")
        }
        if (candidate.durationMs > MAX_CLIP_MS) {
            return ImportValidationResult.Error("Video exceeds 15-minute limit")
        }
        if (shortSide > MAX_4K_SHORT_SIDE || longSide > MAX_4K_LONG_SIDE) {
            return ImportValidationResult.Error(
                "Video resolution (${candidate.displayWidth}x${candidate.displayHeight}) exceeds maximum 4K limit (${MAX_4K_LONG_SIDE}px)."
            )
        }
        if (currentTotalMs + candidate.durationMs > MAX_TOTAL_MS) {
            return ImportValidationResult.Error("Project duration exceeds 15-minute limit")
        }

        val uri = Uri.parse(candidate.uriString)
        val tempId = UUID.randomUUID().toString()
        val tempFile = File(clipsDir, "temp_$tempId.mp4")
        val clipId = UUID.randomUUID().toString()
        val destFile = File(clipsDir, "$clipId.mp4")
        try {
            val mime = candidate.videoMime.ifBlank { MediaFormat.MIMETYPE_VIDEO_AVC }
            val isWithin1080p = shortSide <= MAX_1080P_SHORT_SIDE && longSide <= MAX_1080P_LONG_SIDE
            val canHwDecode = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive() ||
                isWithin1080p ||
                isHardwareDecoderSupported(mime, candidate.rawWidth, candidate.rawHeight)
            val copyWeightEnd = if (canHwDecode) 0.96f else 0.35f

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    copyStreamWithProgress(
                        input = input,
                        output = output,
                        totalBytes = candidate.fileSizeBytes,
                        isCancelled = isCancelled,
                        onFraction = { frac ->
                            onProgressFraction(ImportProgressMath.stageProgress(0f, copyWeightEnd, frac))
                        }
                    )
                }
            } ?: return ImportValidationResult.Error("Unsupported video format")

            if (isCancelled()) throw CancellationException("Import cancelled")

            var finalWidth = candidate.rawWidth
            var finalHeight = candidate.rawHeight
            var finalRotation = candidate.rotation

            if (canHwDecode) {
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
                onProgressFraction(1f)
            } else {
                val (targetW, targetH) = computeTarget1080pDimensions(candidate.displayWidth, candidate.displayHeight)
                val ok = downscaleTo1080p(
                    sourceFile = tempFile,
                    outputFile = destFile,
                    videoMime = mime,
                    targetW = targetW,
                    targetH = targetH,
                    sourceRotation = candidate.rotation,
                    durationUs = msToUs(candidate.durationMs),
                    isCancelled = isCancelled,
                    onProgressFraction = { frac ->
                        onProgressFraction(ImportProgressMath.stageProgress(copyWeightEnd, 0.98f, frac))
                    }
                )
                tempFile.delete()
                if (!ok || !destFile.exists() || destFile.length() <= 0L) {
                    destFile.delete()
                    return ImportValidationResult.Error("Failed to transcode high-resolution video")
                }
                finalWidth = targetW
                finalHeight = targetH
                finalRotation = 0
                onProgressFraction(1f)
            }

            importerScope.launch {
                KeyframeIndex.build(destFile.absolutePath, destFile.absolutePath.replace(".mp4", ".idx"))
            }

            return ImportValidationResult.Success(
                Clip(
                    id = clipId,
                    path = destFile.absolutePath,
                    durationMs = candidate.durationMs,
                    width = finalWidth,
                    height = finalHeight,
                    rotation = finalRotation,
                    frameRate = candidate.frameRate
                )
            )
        } catch (ce: CancellationException) {
            tempFile.delete()
            destFile.delete()
            throw ce
        } catch (_: Exception) {
            tempFile.delete()
            destFile.delete()
            return ImportValidationResult.Error("Unsupported video format")
        }
    }

    private fun queryDisplayName(uri: Uri, fallbackIndex: Int): String {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Throwable) {}
        return "Video ${fallbackIndex + 1}"
    }

    private fun mapNativeCodecToMime(codec: String): String {
        val lower = codec.trim().lowercase()
        return when {
            lower.startsWith("video/") -> lower
            lower == "h264" || lower.contains("avc") -> MediaFormat.MIMETYPE_VIDEO_AVC
            lower == "hevc" || lower == "h265" || lower.contains("hevc") -> MediaFormat.MIMETYPE_VIDEO_HEVC
            lower == "vp9" -> "video/x-vnd.on2.vp9"
            lower == "vp8" -> "video/x-vnd.on2.vp8"
            lower == "av1" -> "video/av01"
            lower == "mpeg4" -> "video/mp4v-es"
            else -> MediaFormat.MIMETYPE_VIDEO_AVC
        }
    }

    private fun probeSingleUri(uri: Uri, index: Int): ProbeVideoResult {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: return ProbeVideoResult.Error("Unsupported video format")

        var durationMs = 0L
        var retrW = 0
        var retrH = 0
        var retrRot = 0
        var frameRate = 30
        val fileSize: Long
        var videoTrackFormat: MediaFormat? = null
        var videoMime: String? = null
        var probedNatively = false

        val nativeActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()
        val useNativeTools = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
            .shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = nativeActive,
                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
            )

        try {
            fileSize = pfd.statSize

            // Native-first FFmpeg probing: zero MediaExtractor/MediaMetadataRetriever leaks and
            // unlocks 10-bit / HLG / PQ / HDR clips handled by C++ SW decode + SDR tone-mapping.
            val nativeMeta = if (useNativeTools) {
                com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadata(pfd.fd, fileSize)
            } else {
                null
            }
            if (nativeMeta != null && nativeMeta.hasVideo && nativeMeta.width > 0 && nativeMeta.height > 0 && nativeMeta.durationUs > 0L) {
                if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                        .isVideoCodecAllowedForImport(nativeMeta.videoCodec, nativeEngineActive = true)
                ) {
                    return ProbeVideoResult.Error("Unsupported video format")
                }
                probedNatively = true
                durationMs = nativeMeta.durationUs / 1000L
                retrW = nativeMeta.width
                retrH = nativeMeta.height
                retrRot = nativeMeta.rotation
                frameRate = if (nativeMeta.fps > 1f) nativeMeta.fps.toInt().coerceAtLeast(1) else 30
                videoMime = mapNativeCodecToMime(nativeMeta.videoCodec)
            } else {
                val extractor = MediaExtractor()
                var videoTrackIndex = -1
                try {
                    extractor.setDataSource(pfd.fileDescriptor)
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/")) {
                            videoTrackIndex = i
                            videoMime = mime
                            videoTrackFormat = format
                            break
                        }
                    }
                } catch (_: Exception) {
                    return ProbeVideoResult.Error("Unsupported video format")
                } finally {
                    try { extractor.release() } catch (_: Exception) {}
                }

                if (videoTrackIndex == -1 || videoMime == null) {
                    return ProbeVideoResult.Error("Unsupported video format")
                }

                val bypassHdrRejection = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                    .shouldBypassLegacyHdrRejection(nativeActive)
                if (!bypassHdrRejection) {
                    val isAvc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                    val isHevc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                    if (videoMime.contains("dolby-vision", ignoreCase = true)) {
                        return ProbeVideoResult.Error("HDR / 10-bit videos abhi support nahi hain.")
                    }
                    if (!isAvc && !isHevc) {
                        return ProbeVideoResult.Error("Unsupported video format")
                    }
                    if (videoTrackFormat != null && ColorInfoCheck.check(videoTrackFormat) != ColorInfoCheck.Verdict.OK) {
                        return ProbeVideoResult.Error("HDR / 10-bit videos abhi support nahi hain.")
                    }
                } else if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                        .isVideoCodecAllowedForImport(videoMime, nativeEngineActive = true)
                ) {
                    return ProbeVideoResult.Error("Unsupported video format")
                }

                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(pfd.fileDescriptor)
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    retrW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    retrH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    retrRot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

                    try {
                        if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            frameRate = videoTrackFormat.getInteger(MediaFormat.KEY_FRAME_RATE)
                        }
                    } catch (_: Exception) {
                        try {
                            frameRate = videoTrackFormat?.getFloat(MediaFormat.KEY_FRAME_RATE)?.toInt() ?: 30
                        } catch (_: Exception) {}
                    }
                    if (frameRate <= 0) {
                        frameRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                            ?.toFloatOrNull()?.toInt() ?: 30
                    }
                    if (frameRate <= 0) frameRate = 30
                } catch (_: Exception) {
                    return ProbeVideoResult.Error("Unsupported video format")
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
            }
        } finally {
            try { pfd.close() } catch (_: Exception) {}
        }

        val formatW = if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_WIDTH)) {
            videoTrackFormat.getInteger(MediaFormat.KEY_WIDTH)
        } else 0
        val formatH = if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
            videoTrackFormat.getInteger(MediaFormat.KEY_HEIGHT)
        } else 0
        val formatRot = if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            videoTrackFormat.getInteger(MediaFormat.KEY_ROTATION)
        } else -1

        val canonicalRotation = when {
            formatRot in listOf(0, 90, 180, 270) -> formatRot
            retrRot in listOf(0, 90, 180, 270) -> retrRot
            else -> 0
        }

        val rawWidth: Int
        val rawHeight: Int
        if (probedNatively && retrW > 0 && retrH > 0) {
            // FFmpeg codecpar always reports exact raw coded buffer dimensions (unrotated).
            rawWidth = retrW
            rawHeight = retrH
        } else if (formatW > 0 && formatH > 0) {
            rawWidth = formatW
            rawHeight = formatH
        } else if (retrW > 0 && retrH > 0) {
            if ((canonicalRotation == 90 || canonicalRotation == 270) && retrW < retrH) {
                rawWidth = retrH
                rawHeight = retrW
            } else {
                rawWidth = retrW
                rawHeight = retrH
            }
        } else {
            rawWidth = maxOf(formatW, retrW)
            rawHeight = maxOf(formatH, retrH)
        }

        val displayWidth = if (canonicalRotation == 90 || canonicalRotation == 270) rawHeight else rawWidth
        val displayHeight = if (canonicalRotation == 90 || canonicalRotation == 270) rawWidth else rawHeight
        val shortSide = minOf(displayWidth, displayHeight)
        val longSide = maxOf(displayWidth, displayHeight)

        if (durationMs < MIN_CLIP_MS) {
            return ProbeVideoResult.Error("Clip must be at least 1 second")
        }
        if (shortSide > MAX_4K_SHORT_SIDE || longSide > MAX_4K_LONG_SIDE) {
            return ProbeVideoResult.Error(
                "Video resolution (${displayWidth}x${displayHeight}) exceeds maximum 4K limit (${MAX_4K_LONG_SIDE}px)."
            )
        }

        return ProbeVideoResult.Success(
            PreEditVideoCandidate(
                id = UUID.randomUUID().toString(),
                uriString = uri.toString(),
                displayName = queryDisplayName(uri, index),
                durationMs = durationMs,
                rawWidth = rawWidth,
                rawHeight = rawHeight,
                rotation = canonicalRotation,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                frameRate = frameRate,
                videoMime = videoMime ?: MediaFormat.MIMETYPE_VIDEO_AVC,
                fileSizeBytes = fileSize
            )
        )
    }

    /**
     * Imports user-confirmed segments from Pre-Editing Canvas.
     * Uses fast lossless MediaExtractor+MediaMuxer range remuxing for trimmed/long videos so
     * selecting 2-minute clips from a 1-hour video never copies gigabytes of unused data, while
     * preserving exact millisecond trim accuracy via [TimeMap].
     */
    suspend fun importConfirmedSegments(
        segments: List<ConfirmedImportSegment>,
        onProgress: (current: Int, total: Int) -> Unit,
        onError: (message: String) -> Unit,
        onProgressFraction: (Float) -> Unit = {},
        onClipReady: ((Clip, TimeMap?) -> Unit)? = null
    ): List<ImportedSegmentResult> = withContext(Dispatchers.IO) {
        val imported = mutableListOf<ImportedSegmentResult>()
        val total = segments.size
        for ((index, seg) in segments.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(index + 1, total)
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 0f))
            val res = importSingleConfirmedSegment(
                seg = seg,
                isCancelled = { !coroutineContext.isActive },
                onProgressFraction = { itemFrac ->
                    onProgressFraction(ImportProgressMath.overallProgress(index, total, itemFrac))
                }
            )
            if (res != null) {
                imported.add(res)
                onClipReady?.invoke(res.clip, res.timeMap)
            } else {
                withContext(Dispatchers.Main) {
                    onError("Failed to import ${seg.candidate.displayName}")
                }
            }
            onProgressFraction(ImportProgressMath.overallProgress(index, total, 1f))
        }
        imported
    }

    private data class RemuxOutcome(
        val success: Boolean,
        val syncOffsetUs: Long = 0L,
        val muxedDurationUs: Long = 0L,
        val syncKeyframesMs: List<Long> = emptyList()
    )

    private fun importSingleConfirmedSegment(
        seg: ConfirmedImportSegment,
        isCancelled: () -> Boolean,
        onProgressFraction: (Float) -> Unit
    ): ImportedSegmentResult? {
        if (isCancelled()) throw CancellationException("Import cancelled")
        val c = seg.candidate
        val uri = Uri.parse(c.uriString)
        val isUntrimmedShort = seg.startMs <= 50L &&
            seg.endMs >= (c.durationMs - 50L) &&
            c.durationMs <= MAX_CLIP_MS

        if (isUntrimmedShort) {
            return when (val direct = importSingleCandidate(c, 0L, isCancelled, onProgressFraction)) {
                is ImportValidationResult.Success -> ImportedSegmentResult(
                    clip = direct.clip,
                    timeMap = null,
                    naturalDurationUs = msToUs(direct.clip.durationMs)
                )
                is ImportValidationResult.Error -> null
            }
        }

        val startUs = msToUs(seg.startMs.coerceIn(0L, c.durationMs))
        val endUs = msToUs(seg.endMs.coerceIn(seg.startMs + MIN_CLIP_MS, c.durationMs))
        val targetDurationUs = (endUs - startUs).coerceAtLeast(msToUs(MIN_CLIP_MS))

        val tempId = UUID.randomUUID().toString()
        val tempFile = File(clipsDir, "trim_temp_$tempId.mp4")
        val clipId = UUID.randomUUID().toString()
        val destFile = File(clipsDir, "$clipId.mp4")

        try {
            val shortSide = minOf(c.displayWidth, c.displayHeight)
            val longSide = maxOf(c.displayWidth, c.displayHeight)
            val isWithin1080p = shortSide <= MAX_1080P_SHORT_SIDE && longSide <= MAX_1080P_LONG_SIDE
            val canHwDecode = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive() ||
                isWithin1080p ||
                isHardwareDecoderSupported(c.videoMime, c.rawWidth, c.rawHeight)
            val extractWeightEnd = if (canHwDecode) 0.96f else 0.40f

            // Primary path: single-extractor interleaved lossless bitstream remux (zero decode/re-encode).
            var remux = extractTrimmedSegmentToFile(
                uri = uri,
                outputFile = tempFile,
                startUs = startUs,
                endUs = endUs,
                orientationHint = c.rotation,
                includeAudio = true,
                isCancelled = isCancelled,
                onProgressFraction = { frac ->
                    onProgressFraction(ImportProgressMath.stageProgress(0.02f, extractWeightEnd, frac))
                }
            )
            if (isCancelled()) throw CancellationException("Import cancelled")

            // If audio track caused a muxer failure on an exotic container, retry fast video-only remux
            // instead of falling back to a slow full-file copy.
            if (!remux.success || !tempFile.exists() || tempFile.length() <= 1024L) {
                tempFile.delete()
                remux = extractTrimmedSegmentToFile(
                    uri = uri,
                    outputFile = tempFile,
                    startUs = startUs,
                    endUs = endUs,
                    orientationHint = c.rotation,
                    includeAudio = false,
                    isCancelled = isCancelled,
                    onProgressFraction = { frac ->
                        onProgressFraction(ImportProgressMath.stageProgress(0.02f, extractWeightEnd, frac))
                    }
                )
            }
            if (isCancelled()) throw CancellationException("Import cancelled")

            var clipTimeMap: TimeMap
            var naturalDurationUs: Long
            var prebuiltKeyframes: List<Long> = emptyList()

            if (remux.success && tempFile.exists() && tempFile.length() > 1024L) {
                val (tm, natDur) = TrimmedRemuxPlanner.computePostRemuxTimeMap(
                    requestedStartUs = startUs,
                    requestedEndUs = endUs,
                    syncOffsetUs = remux.syncOffsetUs,
                    muxedDurationUs = remux.muxedDurationUs
                )
                clipTimeMap = tm
                naturalDurationUs = natDur
                prebuiltKeyframes = remux.syncKeyframesMs
                onProgressFraction(extractWeightEnd)
            } else {
                // Only fall back to direct copy for small files (<= 250 MB); never hang copying multi-GB videos.
                tempFile.delete()
                if (!TrimmedRemuxPlanner.shouldAllowFullFileFallback(c.fileSizeBytes, clipsDir.usableSpace)) {
                    return null
                }
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        copyStreamWithProgress(
                            input = input,
                            output = output,
                            totalBytes = c.fileSizeBytes,
                            isCancelled = isCancelled,
                            onFraction = { frac ->
                                onProgressFraction(ImportProgressMath.stageProgress(0.08f, extractWeightEnd, frac))
                            }
                        )
                    }
                } ?: return null
                clipTimeMap = TimeMap(startUs, endUs)
                naturalDurationUs = msToUs(c.durationMs)
            }

            if (isCancelled()) throw CancellationException("Import cancelled")

            var finalWidth = c.rawWidth
            var finalHeight = c.rawHeight
            var finalRotation = c.rotation

            if (canHwDecode) {
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
                onProgressFraction(1f)
            } else {
                val (targetW, targetH) = computeTarget1080pDimensions(c.displayWidth, c.displayHeight)
                val ok = downscaleTo1080p(
                    sourceFile = tempFile,
                    outputFile = destFile,
                    videoMime = c.videoMime,
                    targetW = targetW,
                    targetH = targetH,
                    durationUs = targetDurationUs,
                    isCancelled = isCancelled,
                    onProgressFraction = { frac ->
                        onProgressFraction(ImportProgressMath.stageProgress(extractWeightEnd, 0.98f, frac))
                    }
                )
                tempFile.delete()
                if (!ok || !destFile.exists() || destFile.length() <= 0L) {
                    destFile.delete()
                    return null
                }
                finalWidth = targetW
                finalHeight = targetH
                finalRotation = 0
                prebuiltKeyframes = emptyList()
                onProgressFraction(1f)
            }

            val indexPath = destFile.absolutePath.replace(".mp4", ".idx")
            if (prebuiltKeyframes.isNotEmpty()) {
                // Zero-cost keyframe index captured during the single remux pass (no redundant MediaExtractor scan!)
                importerScope.launch {
                    KeyframeIndex.writeSyncKeyframes(indexPath, prebuiltKeyframes)
                }
            } else {
                importerScope.launch {
                    KeyframeIndex.build(destFile.absolutePath, indexPath)
                }
            }

            val finalDurationMs = usToMs(clipTimeMap.outUs - clipTimeMap.inUs).coerceAtLeast(MIN_CLIP_MS)
            val clip = Clip(
                id = clipId,
                path = destFile.absolutePath,
                durationMs = finalDurationMs,
                width = finalWidth,
                height = finalHeight,
                rotation = finalRotation,
                frameRate = c.frameRate
            )
            return ImportedSegmentResult(
                clip = clip,
                timeMap = clipTimeMap,
                naturalDurationUs = naturalDurationUs
            )
        } catch (ce: CancellationException) {
            try { tempFile.delete() } catch (_: Throwable) {}
            try { destFile.delete() } catch (_: Throwable) {}
            throw ce
        } catch (_: Throwable) {
            try { tempFile.delete() } catch (_: Throwable) {}
            try { destFile.delete() } catch (_: Throwable) {}
            return null
        }
    }

    /**
     * Ultra-fast, single-extractor interleaved lossless extraction of `[startUs..endUs]`
     * (keyframe-aligned at start) from [uri] into [outputFile].
     *
     * Key optimizations for multi-GB long videos:
     * - Opens ONE ParcelFileDescriptor and ONE MediaExtractor (parses huge MP4 `moov` table once).
     * - Reads video and audio packets naturally interleaved in sequential file order.
     * - Zero video/audio decoding or re-encoding (compressed bitstream packet copy only).
     * - Auto-grows direct ByteBuffer using `extractor.sampleSize` so large 4K IDR frames never fail.
     * - Bounds early-audio skipping so broken audio sync tables never scan minutes of audio packets.
     * - Reports live progress and checks cancellation cooperatively every 32 packets.
     * - Captures sync keyframe timestamps in-pass to avoid a redundant post-import index scan.
     */
    private fun extractTrimmedSegmentToFile(
        uri: Uri,
        outputFile: File,
        startUs: Long,
        endUs: Long,
        orientationHint: Int,
        includeAudio: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgressFraction: (Float) -> Unit = {}
    ): RemuxOutcome {
        if (isCancelled()) throw CancellationException("Import cancelled")

        // Wave 3: Route lossless trimmed MP4 remuxing through C++ FFmpeg (+faststart, display matrix)
        // when Native mode is active, falling back to legacy MediaExtractor/MediaMuxer only if
        // Native mode is disabled, circuit-broken, or FFmpeg remux returns failure.
        if (com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
            )
        ) {
            val nativeRes = com.flowcut.app.engine.nativeengine.NativeEngineBridge.remuxTrimmedMp4FromUri(
                context = context,
                uri = uri,
                outputPath = outputFile.absolutePath,
                startUs = startUs,
                endUs = endUs,
                orientationHint = orientationHint,
                includeAudio = includeAudio
            )
            if (isCancelled()) {
                try { outputFile.delete() } catch (_: Throwable) {}
                throw CancellationException("Import cancelled")
            }
            if (nativeRes.success && outputFile.exists() && outputFile.length() > 1024L) {
                onProgressFraction(1f)
                return RemuxOutcome(
                    success = true,
                    syncOffsetUs = nativeRes.syncOffsetUs,
                    muxedDurationUs = nativeRes.muxedDurationUs
                )
            }
            try { outputFile.delete() } catch (_: Throwable) {}
        }

        var pfd: android.os.ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            if (isCancelled()) throw CancellationException("Import cancelled")
            pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return RemuxOutcome(false)
            val ext = MediaExtractor()
            extractor = ext
            ext.setDataSource(pfd.fileDescriptor)

            var vTrack = -1
            var aTrack = -1
            var vFormat: MediaFormat? = null
            var aFormat: MediaFormat? = null

            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && vTrack == -1) {
                    vTrack = i
                    vFormat = fmt
                } else if (includeAudio && mime.startsWith("audio/") && aTrack == -1) {
                    if (TrimmedRemuxPlanner.isMp4MuxableAudioMime(mime, Build.VERSION.SDK_INT)) {
                        aTrack = i
                        aFormat = fmt
                    }
                }
            }
            if (vTrack < 0 || vFormat == null) return RemuxOutcome(false)

            // 1. Seek video track first to find the exact preceding IDR keyframe timestamp.
            ext.selectTrack(vTrack)
            ext.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val firstVideoPts = ext.sampleTime
            if (firstVideoPts < 0L) return RemuxOutcome(false)

            val window = TrimmedRemuxPlanner.computeRemuxWindow(
                startUs = startUs,
                endUs = endUs,
                firstVideoPtsUs = firstVideoPts
            )
            val syncOffsetUs = window.syncOffsetUs

            val mux = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux
            if (orientationHint in listOf(0, 90, 180, 270)) {
                mux.setOrientationHint(orientationHint)
            }

            val muxVideoTrack = mux.addTrack(vFormat)
            var muxAudioTrack = -1
            if (aTrack >= 0 && aFormat != null) {
                try {
                    muxAudioTrack = mux.addTrack(aFormat)
                } catch (_: Throwable) {
                    muxAudioTrack = -1
                }
            }

            // 2. Select audio on the SAME MediaExtractor and align both tracks to firstVideoPts
            //    (+1ms avoids strict-< boundary jump to an earlier GOP) so video and audio
            //    packets arrive sequentially interleaved in disk order.
            if (muxAudioTrack >= 0) {
                ext.selectTrack(aTrack)
                ext.seekTo(firstVideoPts + 1_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            mux.start()
            muxerStarted = true

            val hintedMax = try {
                if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                } else {
                    TrimmedRemuxPlanner.DEFAULT_SAMPLE_BUFFER_BYTES
                }
            } catch (_: Throwable) {
                TrimmedRemuxPlanner.DEFAULT_SAMPLE_BUFFER_BYTES
            }
            var sampleBuf = ByteBuffer.allocateDirect(
                hintedMax.coerceIn(
                    TrimmedRemuxPlanner.DEFAULT_SAMPLE_BUFFER_BYTES,
                    TrimmedRemuxPlanner.MAX_SAMPLE_BUFFER_BYTES
                )
            )
            val info = MediaCodec.BufferInfo()

            var actualBasePtsUs = syncOffsetUs
            var videoDone = false
            var audioDone = muxAudioTrack < 0
            var lastVideoOutPtsUs = -1L
            var lastAudioOutPtsUs = -1L
            var videoSamplesWritten = 0
            var earlyAudioSkipped = 0
            var packetCounter = 0
            var lastReportedPct = -1
            val syncKeyframesMs = ArrayList<Long>(64)

            while (!videoDone || !audioDone) {
                if ((packetCounter and 31) == 0 && isCancelled()) {
                    throw CancellationException("Import cancelled")
                }
                packetCounter++

                val trackIdx = ext.sampleTrackIndex
                if (trackIdx < 0) break

                val rawPts = ext.sampleTime
                if (rawPts < 0L) break

                if (trackIdx == vTrack) {
                    if (videoDone || (rawPts > window.videoStopUs && videoSamplesWritten > 0)) {
                        if (!videoDone) {
                            videoDone = true
                            try { ext.unselectTrack(vTrack) } catch (_: Throwable) {}
                        }
                        if (audioDone) break
                        if (!ext.advance()) break
                        continue
                    }

                    // Ensure direct buffer fits even huge 4K/high-bitrate IDR frames without throwing.
                    val sampleSizeHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ext.sampleSize.toInt()
                    } else {
                        -1
                    }
                    if (sampleSizeHint > sampleBuf.capacity()) {
                        val nextCap = TrimmedRemuxPlanner.computeNextBufferCapacity(
                            currentCapacity = sampleBuf.capacity(),
                            neededBytes = sampleSizeHint
                        )
                        if (nextCap <= 0) return RemuxOutcome(false)
                        sampleBuf = ByteBuffer.allocateDirect(nextCap)
                    }

                    sampleBuf.clear()
                    val size = try {
                        ext.readSampleData(sampleBuf, 0)
                    } catch (_: IllegalArgumentException) {
                        val nextCap = TrimmedRemuxPlanner.computeNextBufferCapacity(
                            currentCapacity = sampleBuf.capacity(),
                            neededBytes = sampleBuf.capacity() * 2
                        )
                        if (nextCap <= 0) return RemuxOutcome(false)
                        sampleBuf = ByteBuffer.allocateDirect(nextCap)
                        sampleBuf.clear()
                        ext.readSampleData(sampleBuf, 0)
                    }
                    if (size < 0) {
                        videoDone = true
                        try { ext.unselectTrack(vTrack) } catch (_: Throwable) {}
                        if (audioDone) break
                        continue
                    }

                    val extFlags = ext.sampleFlags
                    val codecFlags = mapExtractorFlagsToCodecFlags(extFlags)
                    val isKey = (extFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0

                    // Drop stray pre-sync non-key frames before the first IDR so output starts cleanly.
                    if (videoSamplesWritten == 0 && !isKey) {
                        if (!ext.advance()) break
                        continue
                    }

                    if (videoSamplesWritten == 0 && rawPts < actualBasePtsUs) {
                        actualBasePtsUs = rawPts.coerceAtLeast(0L)
                    }

                    val shiftedPts = (rawPts - actualBasePtsUs).coerceAtLeast(0L)
                    sampleBuf.position(0)
                    sampleBuf.limit(size)
                    info.set(0, size, shiftedPts, codecFlags)
                    mux.writeSampleData(muxVideoTrack, sampleBuf, info)
                    if (shiftedPts > lastVideoOutPtsUs) lastVideoOutPtsUs = shiftedPts
                    if (isKey) {
                        syncKeyframesMs.add(shiftedPts / 1000L)
                    }
                    videoSamplesWritten++

                    // Throttle progress updates to every 2% to keep UI silky smooth with minimal state churn.
                    val frac = TrimmedRemuxPlanner.computeRemuxProgress(rawPts, actualBasePtsUs, endUs)
                    val pct = (frac * 100f).toInt()
                    if (pct >= lastReportedPct + 2) {
                        lastReportedPct = pct
                        onProgressFraction(frac)
                    }
                } else if (trackIdx == aTrack && muxAudioTrack >= 0) {
                    if (audioDone || rawPts > window.audioStopUs) {
                        if (!audioDone) {
                            audioDone = true
                            try { ext.unselectTrack(aTrack) } catch (_: Throwable) {}
                        }
                        if (videoDone) break
                        if (!ext.advance()) break
                        continue
                    }

                    if (rawPts < actualBasePtsUs) {
                        earlyAudioSkipped++
                        // Guard against broken containers where audio seek landed far earlier than video.
                        if (earlyAudioSkipped > TrimmedRemuxPlanner.MAX_EARLY_AUDIO_SKIP_PACKETS && videoSamplesWritten == 0) {
                            audioDone = true
                            try { ext.unselectTrack(aTrack) } catch (_: Throwable) {}
                        }
                        if (!ext.advance()) break
                        continue
                    }

                    sampleBuf.clear()
                    val size = ext.readSampleData(sampleBuf, 0)
                    if (size < 0) {
                        audioDone = true
                        try { ext.unselectTrack(aTrack) } catch (_: Throwable) {}
                        if (videoDone) break
                        continue
                    }

                    var shiftedPts = (rawPts - actualBasePtsUs).coerceAtLeast(0L)
                    if (shiftedPts <= lastAudioOutPtsUs) {
                        shiftedPts = lastAudioOutPtsUs + 1L
                    }
                    lastAudioOutPtsUs = shiftedPts
                    sampleBuf.position(0)
                    sampleBuf.limit(size)
                    info.set(0, size, shiftedPts, mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                    try {
                        mux.writeSampleData(muxAudioTrack, sampleBuf, info)
                    } catch (_: Throwable) {
                        // Isolate audio packet anomalies so video remux still succeeds instantaneously.
                        audioDone = true
                        try { ext.unselectTrack(aTrack) } catch (_: Throwable) {}
                    }
                }

                if (!ext.advance()) break
            }

            if (videoSamplesWritten == 0) return RemuxOutcome(false)

            mux.stop()
            muxerStarted = false
            mux.release()
            muxer = null

            onProgressFraction(1f)
            val muxedDurUs = (lastVideoOutPtsUs + 40_000L).coerceAtLeast(endUs - actualBasePtsUs)
            return RemuxOutcome(
                success = true,
                syncOffsetUs = actualBasePtsUs,
                muxedDurationUs = muxedDurUs,
                syncKeyframesMs = syncKeyframesMs
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return RemuxOutcome(false)
        } finally {
            try { extractor?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {}
            }
            try { muxer?.release() } catch (_: Throwable) {}
        }
    }

    private fun validateAndImport(
        uri: Uri,
        currentTotalMs: Long,
        isCancelled: () -> Boolean = { false },
        onProgressFraction: (Float) -> Unit = {}
    ): ImportValidationResult {
        if (isCancelled()) throw CancellationException("Import cancelled")
        val contentResolver = context.contentResolver
        val pfd = contentResolver.openFileDescriptor(uri, "r")
            ?: return ImportValidationResult.Error("Unsupported video format")

        var durationMs = 0L
        var retrW = 0
        var retrH = 0
        var retrRot = 0
        var frameRate = 30
        val fileSize: Long

        var videoTrackFormat: MediaFormat? = null
        var videoMime: String? = null
        var probedNatively = false

        val nativeActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()
        val useNativeTools = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
            .shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = nativeActive,
                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
            )

        try {
            fileSize = pfd.statSize
            val usableSpace = clipsDir.usableSpace
            val requiredBytes = if (fileSize > 0L) (fileSize * 1.2).toLong() else 50L * 1024L * 1024L
            if (usableSpace < requiredBytes) {
                return ImportValidationResult.Error("Not enough storage")
            }

            // 1. Native-first FFmpeg probing (zero MediaExtractor/MediaMetadataRetriever leaks +
            //    unlocks 10-bit/HLG/PQ/HDR clips for C++ SW decode & SDR tone-mapping).
            val nativeMeta = if (useNativeTools) {
                com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadata(pfd.fd, fileSize)
            } else {
                null
            }
            if (nativeMeta != null && nativeMeta.hasVideo && nativeMeta.width > 0 && nativeMeta.height > 0 && nativeMeta.durationUs > 0L) {
                if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                        .isVideoCodecAllowedForImport(nativeMeta.videoCodec, nativeEngineActive = true)
                ) {
                    return ImportValidationResult.Error("Unsupported video format")
                }
                probedNatively = true
                durationMs = nativeMeta.durationUs / 1000L
                retrW = nativeMeta.width
                retrH = nativeMeta.height
                retrRot = nativeMeta.rotation
                frameRate = if (nativeMeta.fps > 1f) nativeMeta.fps.toInt().coerceAtLeast(1) else 30
                videoMime = mapNativeCodecToMime(nativeMeta.videoCodec)
            } else {
                // Legacy fallback: Pre-validate tracks and codec via MediaExtractor directly from file descriptor
                val extractor = MediaExtractor()
                var videoTrackIndex = -1
                try {
                    extractor.setDataSource(pfd.fileDescriptor)
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/")) {
                            videoTrackIndex = i
                            videoMime = mime
                            videoTrackFormat = format
                            break
                        }
                    }
                } catch (_: Exception) {
                    return ImportValidationResult.Error("Unsupported video format")
                } finally {
                    try { extractor.release() } catch (_: Exception) {}
                }

                if (videoTrackIndex == -1 || videoMime == null) {
                    return ImportValidationResult.Error("Unsupported video format")
                }

                val bypassHdrRejection = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                    .shouldBypassLegacyHdrRejection(nativeActive)
                if (!bypassHdrRejection) {
                    val isAvc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                    val isHevc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                    val isDolbyVision = videoMime.contains("dolby-vision", ignoreCase = true)
                    if (isDolbyVision) {
                        return ImportValidationResult.Error("HDR / 10-bit videos abhi support nahi hain.")
                    }
                    if (!isAvc && !isHevc) {
                        return ImportValidationResult.Error("Unsupported video format")
                    }
                    if (videoTrackFormat != null) {
                        val verdict = ColorInfoCheck.check(videoTrackFormat)
                        if (verdict != ColorInfoCheck.Verdict.OK) {
                            return ImportValidationResult.Error("HDR / 10-bit videos abhi support nahi hain.")
                        }
                    }
                } else if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                        .isVideoCodecAllowedForImport(videoMime, nativeEngineActive = true)
                ) {
                    return ImportValidationResult.Error("Unsupported video format")
                }

                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(pfd.fileDescriptor)
                    val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    durationMs = durStr?.toLongOrNull() ?: 0L

                    val wStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    retrW = wStr?.toIntOrNull() ?: 0

                    val hStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    retrH = hStr?.toIntOrNull() ?: 0

                    val rotStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    retrRot = rotStr?.toIntOrNull() ?: 0

                    // Frame rate detection from format or metadata BEFORE releasing retriever
                    try {
                        if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            frameRate = videoTrackFormat.getInteger(MediaFormat.KEY_FRAME_RATE)
                        }
                    } catch (_: Exception) {
                        try {
                            frameRate = videoTrackFormat?.getFloat(MediaFormat.KEY_FRAME_RATE)?.toInt() ?: 30
                        } catch (_: Exception) {}
                    }
                    if (frameRate <= 0) {
                        val fpsMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                        frameRate = fpsMeta?.toFloatOrNull()?.toInt() ?: 30
                    }
                    if (frameRate <= 0) {
                        frameRate = 30
                    }
                } catch (_: Exception) {
                    return ImportValidationResult.Error("Unsupported video format")
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
            }
        } finally {
            try { pfd.close() } catch (_: Exception) {}
        }

        // Canonical raw coded dimensions and rotation resolution:
        val formatW = if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_WIDTH)) {
            videoTrackFormat.getInteger(MediaFormat.KEY_WIDTH)
        } else 0
        val formatH = if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
            videoTrackFormat.getInteger(MediaFormat.KEY_HEIGHT)
        } else 0
        val formatRot = if (videoTrackFormat != null && videoTrackFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            videoTrackFormat.getInteger(MediaFormat.KEY_ROTATION)
        } else -1

        val canonicalRotation = when {
            formatRot in listOf(0, 90, 180, 270) -> formatRot
            retrRot in listOf(0, 90, 180, 270) -> retrRot
            else -> 0
        }

        // Canonical raw coded dimensions (unrotated buffer dimensions):
        val rawWidth: Int
        val rawHeight: Int
        if (probedNatively && retrW > 0 && retrH > 0) {
            rawWidth = retrW
            rawHeight = retrH
        } else if (formatW > 0 && formatH > 0) {
            rawWidth = formatW
            rawHeight = formatH
        } else if (retrW > 0 && retrH > 0) {
            if ((canonicalRotation == 90 || canonicalRotation == 270) && retrW < retrH) {
                // Guard against OEM MediaMetadataRetriever implementations that already return pre-rotated display dimensions
                rawWidth = retrH
                rawHeight = retrW
            } else {
                rawWidth = retrW
                rawHeight = retrH
            }
        } else {
            rawWidth = maxOf(formatW, retrW)
            rawHeight = maxOf(formatH, retrH)
        }

        // Display dimensions (after container rotation):
        val displayWidth = if (canonicalRotation == 90 || canonicalRotation == 270) rawHeight else rawWidth
        val displayHeight = if (canonicalRotation == 90 || canonicalRotation == 270) rawWidth else rawHeight
        val shortSide = minOf(displayWidth, displayHeight)
        val longSide = maxOf(displayWidth, displayHeight)

        // 3. Validations:
        // Duration < 1000 ms: "Clip must be at least 1 second"
        if (durationMs < MIN_CLIP_MS) {
            return ImportValidationResult.Error("Clip must be at least 1 second")
        }

        // Duration > 900000 ms: "Video exceeds 15-minute limit"
        if (durationMs > MAX_CLIP_MS) {
            return ImportValidationResult.Error("Video exceeds 15-minute limit")
        }

        // Reject only if video resolution exceeds maximum 4K limit
        if (shortSide > MAX_4K_SHORT_SIDE || longSide > MAX_4K_LONG_SIDE) {
            return ImportValidationResult.Error(
                "Video resolution (${displayWidth}x${displayHeight}) exceeds maximum 4K limit (${MAX_4K_LONG_SIDE}px)."
            )
        }

        // Total timeline > 900000 ms: "Project duration exceeds 15-minute limit"
        if (currentTotalMs + durationMs > MAX_TOTAL_MS) {
            return ImportValidationResult.Error("Project duration exceeds 15-minute limit")
        }

        // 4. All validations passed: Copy URI stream to tempFile using 64KB buffer
        val tempId = UUID.randomUUID().toString()
        val tempFile = File(clipsDir, "temp_$tempId.mp4")
        val clipId = UUID.randomUUID().toString()
        val destFile = File(clipsDir, "$clipId.mp4")
        try {
            val mime = videoMime ?: MediaFormat.MIMETYPE_VIDEO_AVC
            val isWithin1080p = shortSide <= MAX_1080P_SHORT_SIDE && longSide <= MAX_1080P_LONG_SIDE
            val canHwDecode = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive() ||
                isWithin1080p ||
                isHardwareDecoderSupported(mime, rawWidth, rawHeight)
            val copyWeightEnd = if (canHwDecode) 0.96f else 0.35f
            val totalBytes = try {
                contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
            } catch (_: Throwable) {
                0L
            }

            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    copyStreamWithProgress(
                        input = input,
                        output = output,
                        totalBytes = totalBytes,
                        isCancelled = isCancelled,
                        onFraction = { frac ->
                            onProgressFraction(ImportProgressMath.stageProgress(0.10f, copyWeightEnd, frac))
                        }
                    )
                }
            } ?: return ImportValidationResult.Error("Unsupported video format")

            if (isCancelled()) throw CancellationException("Import cancelled")

            var finalWidth = rawWidth
            var finalHeight = rawHeight
            var finalRotation = canonicalRotation

            if (canHwDecode) {
                // Direct import with ZERO re-encoding (standard/aligned 1080p or hardware-supported 2K/4K)
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
                onProgressFraction(1f)
            } else {
                // Gracefully downscale/transcode 2K/4K to 1080p preserving aspect ratio
                val (targetW, targetH) = computeTarget1080pDimensions(displayWidth, displayHeight)
                val ok = downscaleTo1080p(
                    sourceFile = tempFile,
                    outputFile = destFile,
                    videoMime = mime,
                    targetW = targetW,
                    targetH = targetH,
                    sourceRotation = canonicalRotation,
                    durationUs = msToUs(durationMs),
                    isCancelled = isCancelled,
                    onProgressFraction = { frac ->
                        onProgressFraction(ImportProgressMath.stageProgress(copyWeightEnd, 0.98f, frac))
                    }
                )
                tempFile.delete()
                if (!ok || !destFile.exists() || destFile.length() <= 0L) {
                    destFile.delete()
                    return ImportValidationResult.Error("Failed to transcode high-resolution video")
                }
                finalWidth = targetW
                finalHeight = targetH
                finalRotation = 0
                onProgressFraction(1f)
            }

            // Trigger keyframe index in background (Section 19.8)
            importerScope.launch {
                KeyframeIndex.build(destFile.absolutePath, destFile.absolutePath.replace(".mp4", ".idx"))
            }

            val clip = Clip(
                id = clipId,
                path = destFile.absolutePath,
                durationMs = durationMs,
                width = finalWidth,
                height = finalHeight,
                rotation = finalRotation,
                frameRate = frameRate
            )
            return ImportValidationResult.Success(clip)
        } catch (ce: CancellationException) {
            tempFile.delete()
            destFile.delete()
            throw ce
        } catch (e: Exception) {
            tempFile.delete()
            destFile.delete()
            return ImportValidationResult.Error("Unsupported video format")
        }
    }

    private fun isHardwareDecoderSupported(mime: String, width: Int, height: Int): Boolean {
        return try {
            val decoders = getCachedHardwareDecoders()
            val alignedW = (width and 15.inv()).coerceAtLeast(16)
            val alignedH = (height and 15.inv()).coerceAtLeast(16)
            for (info in decoders) {
                val types = info.supportedTypes
                if (types.none { it.equals(mime, ignoreCase = true) }) continue
                val caps = try {
                    info.getCapabilitiesForType(mime)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val videoCaps = caps.videoCapabilities ?: continue
                if (videoCaps.isSizeSupported(width, height) ||
                    videoCaps.isSizeSupported(height, width) ||
                    videoCaps.isSizeSupported(alignedW, alignedH) ||
                    videoCaps.isSizeSupported(alignedH, alignedW)
                ) {
                    return true
                }
                val wRange = videoCaps.supportedWidths
                val hRange = videoCaps.supportedHeights
                if (TrimmedRemuxPlanner.isSizeWithinDecoderBounds(
                        rawW = width,
                        rawH = height,
                        minWidth = wRange.lower,
                        maxWidth = wRange.upper,
                        minHeight = hRange.lower,
                        maxHeight = hRange.upper
                    )
                ) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun computeTarget1080pDimensions(displayW: Int, displayH: Int): Pair<Int, Int> {
        val isPortrait = displayW <= displayH
        val targetW: Int
        val targetH: Int
        if (isPortrait) {
            val aspect = displayW.toDouble() / displayH.toDouble()
            targetW = 1080
            val h = (1080.0 / aspect).roundToInt()
            targetH = (minOf(h, MAX_1080P_LONG_SIDE) and 1.inv()).coerceAtLeast(2)
        } else {
            val aspect = displayW.toDouble() / displayH.toDouble()
            targetH = 1080
            val w = (1080.0 * aspect).roundToInt()
            targetW = (minOf(w, MAX_1080P_LONG_SIDE) and 1.inv()).coerceAtLeast(2)
        }
        return Pair(targetW and 1.inv(), targetH and 1.inv())
    }

    private fun downscaleTo1080p(
        sourceFile: File,
        outputFile: File,
        videoMime: String,
        targetW: Int,
        targetH: Int,
        sourceRotation: Int = 0,
        durationUs: Long = 0L,
        isCancelled: () -> Boolean = { false },
        onProgressFraction: (Float) -> Unit = {}
    ): Boolean {
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var encoderInputSurface: Surface? = null
        var frameCallbackThread: HandlerThread? = null
        var muxer: MediaMuxer? = null
        var surfaceTexture: SurfaceTexture? = null
        var decoderSurface: Surface? = null
        var renderer: ImportTextureRenderer? = null
        var audioExtractor: MediaExtractor? = null

        var eglDisplay: EGLDisplay? = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext? = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface? = EGL14.EGL_NO_SURFACE
        val texIds = IntArray(1)
        var muxerStarted = false
        var videoTrackIndexInMuxer = -1
        var audioTrackIndexInMuxer = -1

        try {
            val ext = MediaExtractor()
            extractor = ext
            ext.setDataSource(sourceFile.absolutePath)

            var videoTrackIdx = -1
            var videoFormat: MediaFormat? = null
            var audioTrackIdx = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until ext.trackCount) {
                val format = ext.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && videoTrackIdx == -1) {
                    videoTrackIdx = i
                    videoFormat = format
                } else if (mime.startsWith("audio/") && audioTrackIdx == -1) {
                    audioTrackIdx = i
                    audioFormat = format
                }
            }

            if (videoTrackIdx < 0 || videoFormat == null) return false
            ext.selectTrack(videoTrackIdx)

            // 1. Configure video encoder (AVC, target dimensions, 8 Mbps, 30 fps)
            // Fall back to c2.android.avc.encoder if hardware AVC encoder is busy/unavailable.
            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, targetW, targetH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            var vEncOpt: MediaCodec? = null
            var inputSurfaceOpt: Surface? = null
            try {
                val hwEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                vEncOpt = hwEnc
                encoder = hwEnc
                hwEnc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurfaceOpt = hwEnc.createInputSurface()
                encoderInputSurface = inputSurfaceOpt
                hwEnc.start()
            } catch (_: Throwable) {
                try { inputSurfaceOpt?.release() } catch (_: Throwable) {}
                inputSurfaceOpt = null
                encoderInputSurface = null
                try { vEncOpt?.release() } catch (_: Throwable) {}
                vEncOpt = null
                encoder = null
                val swEnc = MediaCodec.createByCodecName("c2.android.avc.encoder")
                vEncOpt = swEnc
                encoder = swEnc
                swEnc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurfaceOpt = swEnc.createInputSurface()
                encoderInputSurface = inputSurfaceOpt
                swEnc.start()
            }
            val vEnc = vEncOpt ?: return false
            val inputSurface = inputSurfaceOpt ?: return false

            // 2. EGL setup for encoder inputSurface
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            eglDisplay = display
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false

            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            val configCandidates = arrayOf(
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    0x3142, 1, // EGL_RECORDABLE_ANDROID
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
                )
            )
            var config: EGLConfig? = null
            for (attribs in configCandidates) {
                configs[0] = null
                numConfigs[0] = 0
                if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
                ) {
                    config = configs[0]
                    break
                }
            }
            if (config == null) return false

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) return false
            eglContext = ctx

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            val surf = EGL14.eglCreateWindowSurface(display, config, inputSurface, surfAttribs, 0)
            if (surf == null || surf == EGL14.EGL_NO_SURFACE) return false
            eglSurface = surf

            if (!EGL14.eglMakeCurrent(display, surf, surf, ctx)) return false

            // 3. OES Texture and Renderer setup
            val rnd = ImportTextureRenderer()
            renderer = rnd
            rnd.init()

            GLES20.glGenTextures(1, texIds, 0)
            val oesTexId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val frameGate = FrameGate()
            val cbThread = HandlerThread("FlowCut-ImportCb").apply { start() }
            frameCallbackThread = cbThread
            val cbHandler = Handler(cbThread.looper)
            val st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(targetW, targetH)
                setOnFrameAvailableListener({
                    frameGate.signal()
                }, cbHandler)
            }
            surfaceTexture = st
            val decSurf = Surface(st)
            decoderSurface = decSurf

            // 4. Configure video decoder (propagate rotation metadata if container omitted it,
            // and fall back to software decoder when hardware decoder rejects 2K/4K resolution).
            if (sourceRotation != 0 && !videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                try { videoFormat.setInteger(MediaFormat.KEY_ROTATION, sourceRotation) } catch (_: Throwable) {}
            }
            val vDec = createImportDecoderWithSwFallback(videoMime, videoFormat, decSurf) ?: return false
            decoder = vDec

            // 5. MediaMuxer & interleaved audio extractor setup
            val mux = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux

            var audioBuf: ByteBuffer? = null
            val aBufInfo = MediaCodec.BufferInfo()
            var audioEos = audioTrackIdx < 0
            var lastAudioPtsUs = -1L
            if (audioTrackIdx >= 0) {
                val aExt = MediaExtractor()
                audioExtractor = aExt
                aExt.setDataSource(sourceFile.absolutePath)
                aExt.selectTrack(audioTrackIdx)
                val maxAudioInput = try {
                    if (audioFormat != null && audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                    } else {
                        256 * 1024
                    }
                } catch (_: Throwable) {
                    256 * 1024
                }.coerceAtLeast(256 * 1024)
                audioBuf = ByteBuffer.allocateDirect(maxAudioInput)
            }

            fun drainAudioUpTo(limitPtsUs: Long) {
                val aExt = audioExtractor ?: return
                val buf = audioBuf ?: return
                if (audioEos || audioTrackIndexInMuxer < 0 || !muxerStarted) return
                while (true) {
                    val rawPtsUs = aExt.sampleTime
                    if (rawPtsUs < 0L) {
                        audioEos = true
                        break
                    }
                    if (rawPtsUs > limitPtsUs) break
                    buf.clear()
                    val sampleSize = aExt.readSampleData(buf, 0)
                    if (sampleSize < 0) {
                        audioEos = true
                        break
                    }
                    val monoPtsUs = if (rawPtsUs < lastAudioPtsUs) lastAudioPtsUs else rawPtsUs
                    lastAudioPtsUs = monoPtsUs
                    buf.position(0)
                    buf.limit(sampleSize)
                    aBufInfo.offset = 0
                    aBufInfo.size = sampleSize
                    aBufInfo.presentationTimeUs = monoPtsUs
                    aBufInfo.flags = mapExtractorFlagsToCodecFlags(aExt.sampleFlags)
                    mux.writeSampleData(audioTrackIndexInMuxer, buf, aBufInfo)
                    if (!aExt.advance()) {
                        audioEos = true
                        break
                    }
                }
            }

            // 6. Transcoding loop
            val decBufferInfo = MediaCodec.BufferInfo()
            val encBufferInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)
            var inputEos = false
            var decoderOutputEos = false
            var encoderOutputEos = false
            var eosRetries = 0
            var lastEncodedPtsUs = -1L
            var lastMuxedVideoPtsUs = -1L
            val stallWatchdog = CodecStallWatchdog()
            var lastReportedPct = -1

            while (!encoderOutputEos) {
                if (isCancelled()) throw CancellationException("Import cancelled")
                var madeProgress = false

                // Feed decoder
                if (!inputEos) {
                    val inIdx = vDec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = vDec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = ext.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                vDec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                val pts = ext.sampleTime.coerceAtLeast(0L)
                                val codecFlags = mapExtractorFlagsToCodecFlags(ext.sampleFlags)
                                vDec.queueInputBuffer(inIdx, 0, sampleSize, pts, codecFlags)
                                ext.advance()
                            }
                            madeProgress = true
                        }
                    }
                }

                // Drain decoder
                if (!decoderOutputEos) {
                    val decStatus = vDec.dequeueOutputBuffer(decBufferInfo, 10_000L)
                    if (decStatus >= 0) {
                        madeProgress = true
                        val render = decBufferInfo.size > 0
                        if (render) {
                            frameGate.arm()
                        }
                        vDec.releaseOutputBuffer(decStatus, render)
                        if (render) {
                            if (frameGate.await(2000L)) {
                                st.updateTexImage()
                                st.getTransformMatrix(stMatrix)
                                GLES20.glViewport(0, 0, targetW, targetH)
                                rnd.draw(stMatrix, oesTexId)
                                val rawPtsUs = decBufferInfo.presentationTimeUs.coerceAtLeast(0L)
                                val monoPtsUs = if (rawPtsUs <= lastEncodedPtsUs) lastEncodedPtsUs + 100L else rawPtsUs
                                lastEncodedPtsUs = monoPtsUs
                                EGLExt.eglPresentationTimeANDROID(display, surf, monoPtsUs * 1000L)
                                EGL14.eglSwapBuffers(display, surf)
                            }
                        }
                        if ((decBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderOutputEos = true
                            vEnc.signalEndOfInputStream()
                        }
                    }
                }

                // Drain encoder
                while (true) {
                    if (isCancelled()) throw CancellationException("Import cancelled")
                    val encStatus = vEnc.dequeueOutputBuffer(encBufferInfo, 10_000L)
                    if (encStatus == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        madeProgress = true
                        if (!muxerStarted) {
                            videoTrackIndexInMuxer = mux.addTrack(vEnc.outputFormat)
                            if (audioFormat != null) {
                                try {
                                    audioTrackIndexInMuxer = mux.addTrack(audioFormat)
                                } catch (_: Throwable) {
                                    audioTrackIndexInMuxer = -1
                                }
                            }
                            mux.start()
                            muxerStarted = true
                        }
                    } else if (encStatus >= 0) {
                        madeProgress = true
                        val outBuf = vEnc.getOutputBuffer(encStatus)
                        if (outBuf != null && encBufferInfo.size > 0 && muxerStarted) {
                            if ((encBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                if (encBufferInfo.presentationTimeUs <= lastMuxedVideoPtsUs) {
                                    encBufferInfo.presentationTimeUs = lastMuxedVideoPtsUs + 100L
                                }
                                if (encBufferInfo.presentationTimeUs < 0L) {
                                    encBufferInfo.presentationTimeUs = 0L
                                }
                                lastMuxedVideoPtsUs = encBufferInfo.presentationTimeUs
                                outBuf.position(encBufferInfo.offset)
                                outBuf.limit(encBufferInfo.offset + encBufferInfo.size)
                                mux.writeSampleData(videoTrackIndexInMuxer, outBuf, encBufferInfo)
                                // Interleave audio packets up to the current muxed video PTS
                                drainAudioUpTo(lastMuxedVideoPtsUs)
                                if (durationUs > 0L) {
                                    val frac = (lastMuxedVideoPtsUs.toDouble() / durationUs.toDouble()).toFloat().coerceIn(0f, 1f)
                                    val pct = (frac * 100f).toInt()
                                    if (pct >= lastReportedPct + 2) {
                                        lastReportedPct = pct
                                        onProgressFraction(frac)
                                    }
                                }
                            }
                        }
                        vEnc.releaseOutputBuffer(encStatus, false)
                        if ((encBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderOutputEos = true
                            break
                        }
                    }
                }

                val nowMs = SystemClock.uptimeMillis()
                if (madeProgress) {
                    stallWatchdog.recordProgress(nowMs)
                } else if (stallWatchdog.recordIdle(nowMs)) {
                    return false
                }

                if (decoderOutputEos && !encoderOutputEos) {
                    eosRetries++
                    if (eosRetries > 300) {
                        break
                    }
                }
            }

            // 7. Flush any remaining interleaved audio samples after video EOS
            if (muxerStarted && !audioEos) {
                drainAudioUpTo(Long.MAX_VALUE)
            }

            if (!muxerStarted || lastMuxedVideoPtsUs < 0L) {
                return false
            }
            // Finalize MP4 container inside try block so muxer.stop() errors fail cleanly.
            mux.stop()
            muxerStarted = false
            return true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return false
        } finally {
            try { audioExtractor?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { decoderSurface?.release() } catch (_: Throwable) {}
            try { surfaceTexture?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { surfaceTexture?.release() } catch (_: Throwable) {}
            try { frameCallbackThread?.quitSafely() } catch (_: Throwable) {}
            try { renderer?.release() } catch (_: Throwable) {}
            if (texIds[0] != 0) {
                try { GLES20.glDeleteTextures(1, texIds, 0) } catch (_: Throwable) {}
            }
            if (eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                } catch (_: Throwable) {}
                if (eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                    try { EGL14.eglDestroySurface(eglDisplay, eglSurface) } catch (_: Throwable) {}
                }
                if (eglContext != null && eglContext != EGL14.EGL_NO_CONTEXT) {
                    try { EGL14.eglDestroyContext(eglDisplay, eglContext) } catch (_: Throwable) {}
                }
                // Never call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY): it is process-shared with Preview/HWUI.
                try { EGL14.eglReleaseThread() } catch (_: Throwable) {}
            }
            try { encoderInputSurface?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {}
            }
            try { muxer?.release() } catch (_: Throwable) {}
        }
    }

    private fun createImportDecoderWithSwFallback(
        mime: String,
        format: MediaFormat,
        surface: Surface
    ): MediaCodec? {
        var dec: MediaCodec? = null
        try {
            dec = MediaCodec.createDecoderByType(mime)
            dec.configure(format, surface, null, 0)
            dec.start()
            return dec
        } catch (_: Throwable) {
            try { dec?.release() } catch (_: Throwable) {}
            dec = null
        }

        val swName = findSoftwareDecoderName(mime) ?: return null
        return try {
            val swDec = MediaCodec.createByCodecName(swName)
            dec = swDec
            swDec.configure(format, surface, null, 0)
            swDec.start()
            swDec
        } catch (_: Throwable) {
            try { dec?.release() } catch (_: Throwable) {}
            null
        }
    }

    private fun findSoftwareDecoderName(mime: String): String? {
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            infos.firstOrNull { info ->
                if (info.isEncoder) return@firstOrNull false
                val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    info.name.startsWith("omx.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true)
                }
                isSw && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }?.name
        } catch (_: Throwable) {
            null
        }
    }

    private class ImportTextureRenderer {
        private val vertexShaderCode = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uSTMatrix;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """.trimIndent()

        private val fragmentShaderCode = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """.trimIndent()

        private var program = 0
        private var uSTMatrixHandle = 0
        private var aPositionHandle = 0
        private var aTextureHandle = 0

        private val triangleVerticesData = floatArrayOf(
            -1.0f, -1.0f, 0f, 0f, 0f,
             1.0f, -1.0f, 0f, 1f, 0f,
            -1.0f,  1.0f, 0f, 0f, 1f,
             1.0f,  1.0f, 0f, 1f, 1f
        )
        private val triangleVertices = ByteBuffer.allocateDirect(triangleVerticesData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(triangleVerticesData)
                position(0)
            }

        fun init() {
            val vShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
            val fShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vShader)
            GLES20.glAttachShader(program, fShader)
            GLES20.glLinkProgram(program)
            GLES20.glDeleteShader(vShader)
            GLES20.glDeleteShader(fShader)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                program = 0
                throw IllegalStateException("Import shader link failed: $log")
            }
            aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
            uSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
        }

        fun draw(stMatrix: FloatArray, textureId: Int) {
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            triangleVertices.position(0)
            GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 5 * 4, triangleVertices)
            GLES20.glEnableVertexAttribArray(aPositionHandle)

            triangleVertices.position(3)
            GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 5 * 4, triangleVertices)
            GLES20.glEnableVertexAttribArray(aTextureHandle)

            GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun release() {
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
        }

        private fun loadShader(type: Int, shaderCode: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("Import shader compile failed: $log")
            }
            return shader
        }
    }

    companion object {
        @Volatile
        private var cachedHwDecoders: List<MediaCodecInfo>? = null

        private fun getCachedHardwareDecoders(): List<MediaCodecInfo> {
            cachedHwDecoders?.let { return it }
            return synchronized(this) {
                cachedHwDecoders?.let { return it }
                val list = try {
                    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                        if (info.isEncoder) return@filter false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            info.isHardwareAccelerated
                        } else {
                            !info.name.startsWith("omx.google.", ignoreCase = true) &&
                                !info.name.startsWith("c2.android.", ignoreCase = true)
                        }
                    }
                } catch (_: Throwable) {
                    emptyList()
                }
                cachedHwDecoders = list
                list
            }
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
    }
}
