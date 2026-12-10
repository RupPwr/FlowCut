package com.flowcut.app.storage

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.model.Clip
import com.flowcut.app.model.MAX_4K_LONG_SIDE
import com.flowcut.app.model.MAX_4K_SHORT_SIDE
import com.flowcut.app.model.MAX_CLIP_MS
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
import java.util.UUID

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
            val copyWeightEnd = 0.96f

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

            val finalWidth = candidate.rawWidth
            val finalHeight = candidate.rawHeight
            val finalRotation = candidate.rotation

            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            onProgressFraction(1f)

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

        val fileSize: Long
        val nativeMeta = try {
            fileSize = pfd.statSize
            com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadata(pfd.fd, fileSize)
        } finally {
            try { pfd.close() } catch (_: Exception) {}
        }

        if (nativeMeta == null || !nativeMeta.hasVideo || nativeMeta.width <= 0 || nativeMeta.height <= 0 || nativeMeta.durationUs <= 0L) {
            return ProbeVideoResult.Error("Unsupported video format")
        }
        if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                .isVideoCodecAllowedForImport(nativeMeta.videoCodec)
        ) {
            return ProbeVideoResult.Error("Unsupported video format")
        }

        val durationMs = nativeMeta.durationUs / 1000L
        val rawWidth = nativeMeta.width
        val rawHeight = nativeMeta.height
        val canonicalRotation = if (nativeMeta.rotation in listOf(0, 90, 180, 270)) nativeMeta.rotation else 0
        val frameRate = if (nativeMeta.fps > 1f) nativeMeta.fps.toInt().coerceAtLeast(1) else 30
        val videoMime = mapNativeCodecToMime(nativeMeta.videoCodec)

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
                videoMime = videoMime,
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
            val extractWeightEnd = 0.96f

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

            val finalWidth = c.rawWidth
            val finalHeight = c.rawHeight
            val finalRotation = c.rotation

            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            onProgressFraction(1f)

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
        return RemuxOutcome(false)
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

        val fileSize: Long
        val nativeMeta = try {
            fileSize = pfd.statSize
            val usableSpace = clipsDir.usableSpace
            val requiredBytes = if (fileSize > 0L) (fileSize * 1.2).toLong() else 50L * 1024L * 1024L
            if (usableSpace < requiredBytes) {
                return ImportValidationResult.Error("Not enough storage")
            }
            com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadata(pfd.fd, fileSize)
        } finally {
            try { pfd.close() } catch (_: Exception) {}
        }

        if (nativeMeta == null || !nativeMeta.hasVideo || nativeMeta.width <= 0 || nativeMeta.height <= 0 || nativeMeta.durationUs <= 0L) {
            return ImportValidationResult.Error("Unsupported video format")
        }
        if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                .isVideoCodecAllowedForImport(nativeMeta.videoCodec)
        ) {
            return ImportValidationResult.Error("Unsupported video format")
        }

        val durationMs = nativeMeta.durationUs / 1000L
        val rawWidth = nativeMeta.width
        val rawHeight = nativeMeta.height
        val canonicalRotation = if (nativeMeta.rotation in listOf(0, 90, 180, 270)) nativeMeta.rotation else 0
        val frameRate = if (nativeMeta.fps > 1f) nativeMeta.fps.toInt().coerceAtLeast(1) else 30

        val displayWidth = if (canonicalRotation == 90 || canonicalRotation == 270) rawHeight else rawWidth
        val displayHeight = if (canonicalRotation == 90 || canonicalRotation == 270) rawWidth else rawHeight
        val shortSide = minOf(displayWidth, displayHeight)
        val longSide = maxOf(displayWidth, displayHeight)

        if (durationMs < MIN_CLIP_MS) {
            return ImportValidationResult.Error("Clip must be at least 1 second")
        }
        if (durationMs > MAX_CLIP_MS) {
            return ImportValidationResult.Error("Video exceeds 15-minute limit")
        }
        if (shortSide > MAX_4K_SHORT_SIDE || longSide > MAX_4K_LONG_SIDE) {
            return ImportValidationResult.Error(
                "Video resolution (${displayWidth}x${displayHeight}) exceeds maximum 4K limit (${MAX_4K_LONG_SIDE}px)."
            )
        }
        if (currentTotalMs + durationMs > MAX_TOTAL_MS) {
            return ImportValidationResult.Error("Project duration exceeds 15-minute limit")
        }

        val tempId = UUID.randomUUID().toString()
        val tempFile = File(clipsDir, "temp_$tempId.mp4")
        val clipId = UUID.randomUUID().toString()
        val destFile = File(clipsDir, "$clipId.mp4")
        try {
            val copyWeightEnd = 0.96f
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

            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            onProgressFraction(1f)

            importerScope.launch {
                KeyframeIndex.build(destFile.absolutePath, destFile.absolutePath.replace(".mp4", ".idx"))
            }

            val clip = Clip(
                id = clipId,
                path = destFile.absolutePath,
                durationMs = durationMs,
                width = rawWidth,
                height = rawHeight,
                rotation = canonicalRotation,
                frameRate = frameRate
            )
            return ImportValidationResult.Success(clip)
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

    companion object {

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
