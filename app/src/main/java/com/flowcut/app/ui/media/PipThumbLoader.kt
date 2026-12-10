package com.flowcut.app.ui.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Process
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.flowcut.app.shared.BackgroundWorkGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Hardware-adaptive asynchronous thumbnail loader for PIP video & image timeline rows.
 *
 * - Supports trim-accurate `sourceInUs` frames for trimmed PIP videos while preserving
 *   zero-allocation, strictly lock-free `peek(path, sourceInUs)` reads in Canvas `onDraw` (Rule R10).
 * - Respects [BackgroundWorkGate] BOTH before acquiring a semaphore permit AND inside the permit
 *   so PIP decoding never contends with active scrubbing, flinging, or playback.
 * - Uses Android 11+ `MediaMetadataRetriever.BitmapParams(RGB_565)` for 50% lower RAM footprint
 *   and preserves original aspect ratio without distortion.
 * - Batches `onChanged` draw invalidations using GPU-aware [ThumbnailProfile.notifyThrottleMs].
 */
class PipThumbLoader(
    private val scope: CoroutineScope,
    @Volatile private var maxEntries: Int = ThumbnailService.activeProfile.pipThumbMaxEntries
) {
    data class PipThumbSpec(
        val path: String,
        val sourceTimeUs: Long = 0L
    ) {
        val canonicalTimeUs: Long = if (isVideoMediaPath(path)) {
            quantizePipTimeUs(sourceTimeUs)
        } else {
            0L
        }
    }

    private class PipTimeTable(
        val timesUs: LongArray,
        val bitmaps: Array<ImageBitmap>
    ) {
        fun getExactOrFallback(targetUs: Long): ImageBitmap? {
            val size = timesUs.size
            if (size == 0) return null
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = timesUs[mid]
                if (v < targetUs) {
                    lo = mid + 1
                } else if (v > targetUs) {
                    hi = mid - 1
                } else {
                    return bitmaps[mid]
                }
            }
            return bitmaps[0]
        }

        fun upsert(timeUs: Long, bitmap: ImageBitmap): PipTimeTable {
            val size = timesUs.size
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = timesUs[mid]
                if (v < timeUs) {
                    lo = mid + 1
                } else if (v > timeUs) {
                    hi = mid - 1
                } else {
                    val copy = bitmaps.copyOf()
                    copy[mid] = bitmap
                    return PipTimeTable(timesUs, copy)
                }
            }
            val insertAt = lo
            val newTimes = LongArray(size + 1)
            val newBitmaps = arrayOfNulls<ImageBitmap>(size + 1)
            if (insertAt > 0) {
                System.arraycopy(timesUs, 0, newTimes, 0, insertAt)
                System.arraycopy(bitmaps, 0, newBitmaps, 0, insertAt)
            }
            newTimes[insertAt] = timeUs
            newBitmaps[insertAt] = bitmap
            if (insertAt < size) {
                System.arraycopy(timesUs, insertAt, newTimes, insertAt + 1, size - insertAt)
                System.arraycopy(bitmaps, insertAt, newBitmaps, insertAt + 1, size - insertAt)
            }
            @Suppress("UNCHECKED_CAST")
            return PipTimeTable(newTimes, newBitmaps as Array<ImageBitmap>)
        }
    }

    private class CachedPipEntry(
        val path: String,
        val timeUs: Long,
        val bitmap: ImageBitmap
    )

    private val cacheLock = Any()
    private val lru = LinkedHashMap<String, CachedPipEntry>(64, 0.75f, true)
    private val readyKeys = ConcurrentHashMap.newKeySet<String>()

    // Copy-on-write per-path table: draw-phase reads are lock-free & zero-allocation (Rule R10).
    @Volatile
    private var readyByPath: Map<String, PipTimeTable> = emptyMap()

    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    private val notifyLock = Any()
    private var lastNotifyMs = 0L
    private var pendingNotifyJob: Job? = null

    init {
        activeInstance = this
    }

    /** Hot-path safe read (Rule R10): strictly lock-free, zero allocation, zero I/O. */
    fun peek(path: String): ImageBitmap? {
        if (path.isEmpty()) return null
        return readyByPath[path]?.bitmaps?.firstOrNull()
    }

    /** Trim-aware hot-path safe read (Rule R10): strictly lock-free, zero allocation, zero I/O. */
    fun peek(path: String, sourceTimeUs: Long): ImageBitmap? {
        if (path.isEmpty()) return null
        val table = readyByPath[path] ?: return null
        val targetUs = if (sourceTimeUs <= 0L) 0L else quantizePipTimeUs(sourceTimeUs)
        return table.getExactOrFallback(targetUs)
    }

    fun ensure(paths: Collection<String>, onChanged: () -> Unit) {
        if (paths.isEmpty()) return
        val specs = ArrayList<PipThumbSpec>(paths.size)
        for (p in paths) {
            if (p.isNotEmpty()) specs.add(PipThumbSpec(p, 0L))
        }
        ensureSpecs(specs, onChanged)
    }

    fun ensureSpecs(specs: Collection<PipThumbSpec>, onChanged: () -> Unit) {
        val currentProfile = ThumbnailService.activeProfile
        maxEntries = currentProfile.pipThumbMaxEntries

        for (spec in specs) {
            val p = spec.path
            val tUs = spec.canonicalTimeUs
            if (p.isEmpty()) continue
            val cacheKey = makeCacheKey(p, tUs)
            if (readyKeys.contains(cacheKey) || failed.contains(cacheKey) || !inFlight.add(cacheKey)) {
                continue
            }
            scope.launch(Dispatchers.IO) {
                try {
                    // Never compete with active timeline scrubbing, flinging, or playback
                    BackgroundWorkGate.awaitIdle(pollMs = 40L)

                    val activeSem = if (ThumbnailService.activeProfile.pipDecodeParallelism <= 1) {
                        singleLaneSemaphore
                    } else {
                        dualLaneSemaphore
                    }
                    val targetPx = ThumbnailService.activeProfile.pipThumbSizePx.coerceIn(64, 160)

                    var deferredRetry = false
                    val bmp = activeSem.withPermit {
                        // Re-check gate inside the permit in case playback/scrub started while waiting
                        if (BackgroundWorkGate.shouldDeferHeavyWork()) {
                            deferredRetry = true
                            return@withPermit null
                        }
                        try {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                        } catch (_: Throwable) {}
                        try {
                            decode(p, tUs, targetPx)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (deferredRetry) {
                        // Re-attempt quietly once interaction settles without blacklisting
                        BackgroundWorkGate.awaitIdle(pollMs = 60L)
                        val retryBmp = activeSem.withPermit {
                            if (BackgroundWorkGate.shouldDeferHeavyWork()) return@withPermit null
                            try {
                                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                            } catch (_: Throwable) {}
                            try { decode(p, tUs, targetPx) } catch (_: Throwable) { null }
                        }
                        if (retryBmp != null) {
                            publish(cacheKey, p, tUs, retryBmp.asImageBitmap())
                            notifyChangedThrottled(onChanged)
                        }
                    } else if (bmp != null) {
                        publish(cacheKey, p, tUs, bmp.asImageBitmap())
                        notifyChangedThrottled(onChanged)
                    } else {
                        failed.add(cacheKey)
                    }
                } catch (_: CancellationException) {
                    // Do not blacklist cancelled PIP thumbnail decode
                } finally {
                    inFlight.remove(cacheKey)
                }
            }
        }
    }

    private fun notifyChangedThrottled(onChanged: () -> Unit) {
        val now = System.currentTimeMillis()
        val throttleMs = ThumbnailService.activeProfile.notifyThrottleMs.coerceIn(24L, 120L)
        synchronized(notifyLock) {
            if (now - lastNotifyMs >= throttleMs) {
                lastNotifyMs = now
                pendingNotifyJob?.cancel()
                pendingNotifyJob = null
                scope.launch(Dispatchers.Main) { onChanged() }
            } else if (pendingNotifyJob == null || pendingNotifyJob?.isActive != true) {
                val waitMs = (throttleMs - (now - lastNotifyMs)).coerceAtLeast(16L)
                pendingNotifyJob = scope.launch(Dispatchers.Main) {
                    delay(waitMs)
                    synchronized(notifyLock) {
                        lastNotifyMs = System.currentTimeMillis()
                        pendingNotifyJob = null
                    }
                    onChanged()
                }
            }
        }
    }

    fun forget(path: String) {
        val prefix = "$path|"
        failed.removeIf { it.startsWith(prefix) || it == path }
    }

    fun trimMemory(maxKeepEntries: Int) {
        val target = maxKeepEntries.coerceAtLeast(0)
        synchronized(cacheLock) {
            if (lru.size <= target) return
            if (target == 0) {
                lru.clear()
                readyKeys.clear()
                readyByPath = emptyMap()
                return
            }
            while (lru.size > target) {
                val oldest = lru.keys.firstOrNull() ?: break
                lru.remove(oldest)
                readyKeys.remove(oldest)
            }
            readyByPath = rebuildByPathLocked()
        }
    }

    fun clearMemory() {
        synchronized(notifyLock) {
            pendingNotifyJob?.cancel()
            pendingNotifyJob = null
        }
        synchronized(cacheLock) {
            lru.clear()
            readyKeys.clear()
            readyByPath = emptyMap()
        }
        failed.clear()
        inFlight.clear()
        if (activeInstance === this) {
            activeInstance = null
        }
    }

    private fun publish(cacheKey: String, path: String, timeUs: Long, img: ImageBitmap) {
        synchronized(cacheLock) {
            val cap = maxEntries.coerceAtLeast(16)
            lru[cacheKey] = CachedPipEntry(path, timeUs, img)
            readyKeys.add(cacheKey)
            var evicted = false
            while (lru.size > cap) {
                val oldestKey = lru.keys.firstOrNull() ?: break
                lru.remove(oldestKey)
                readyKeys.remove(oldestKey)
                evicted = true
            }
            if (evicted) {
                readyByPath = rebuildByPathLocked()
            } else {
                val nextByPath = HashMap(readyByPath)
                val existing = nextByPath[path]
                nextByPath[path] = existing?.upsert(timeUs, img)
                    ?: PipTimeTable(longArrayOf(timeUs), arrayOf(img))
                readyByPath = nextByPath
            }
        }
    }

    private fun rebuildByPathLocked(): Map<String, PipTimeTable> {
        if (lru.isEmpty()) return emptyMap()
        val grouped = HashMap<String, ArrayList<CachedPipEntry>>()
        for (entry in lru.values) {
            grouped.getOrPut(entry.path) { ArrayList() }.add(entry)
        }
        val out = HashMap<String, PipTimeTable>(grouped.size)
        for ((p, list) in grouped) {
            list.sortBy { it.timeUs }
            val times = LongArray(list.size)
            val bitmaps = Array(list.size) { i ->
                times[i] = list[i].timeUs
                list[i].bitmap
            }
            out[p] = PipTimeTable(times, bitmaps)
        }
        return out
    }

    private fun decode(path: String, sourceTimeUs: Long, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        return if (isVideoMediaPath(path)) {
            decodeVideoThumb(file, sourceTimeUs, targetPx)
        } else {
            decodeImageThumb(path, targetPx)
        }
    }

    private fun decodeVideoThumb(file: File, sourceTimeUs: Long, targetPx: Int): Bitmap? {
        val tUs = sourceTimeUs.coerceAtLeast(0L)
        val wantAccurate = tUs != 0L && ThumbnailService.activeProfile.allowAccurateRefinement

        // Wave 3: Fast C++ FFmpeg thumbnail extraction when Native mode is active (zero MediaMetadataRetriever).
        if (com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
            )
        ) {
            var nativeRaw = com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmap(
                filePath = file.absolutePath,
                timeUs = tUs,
                maxEdgePx = targetPx.coerceIn(32, 384),
                fastKeyframe = !wantAccurate,
                preferredConfig = Bitmap.Config.RGB_565
            )
            if (nativeRaw == null && wantAccurate) {
                nativeRaw = com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmap(
                    filePath = file.absolutePath,
                    timeUs = tUs,
                    maxEdgePx = targetPx.coerceIn(32, 384),
                    fastKeyframe = true,
                    preferredConfig = Bitmap.Config.RGB_565
                )
            }
            if (nativeRaw != null) {
                return ensureRgb565PreservingAspect(nativeRaw, targetPx)
            }
        }

        val retriever = MediaMetadataRetriever()
        val option = if (!wantAccurate) {
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        } else {
            MediaMetadataRetriever.OPTION_CLOSEST
        }
        try {
            retriever.setDataSource(file.absolutePath)
            var raw = retrieveScaled(retriever, tUs, option, targetPx)
            if (raw == null && option == MediaMetadataRetriever.OPTION_CLOSEST) {
                raw = retrieveScaled(retriever, tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetPx)
            }
            if (raw != null) {
                return ensureRgb565PreservingAspect(raw, targetPx)
            }
        } catch (_: Throwable) {
            // Fall through to ThumbnailUtils
        } finally {
            try { retriever.release() } catch (_: Throwable) {}
        }

        return try {
            val raw = ThumbnailUtils.createVideoThumbnail(file, Size(targetPx, targetPx), null)
            raw?.let { ensureRgb565PreservingAspect(it, targetPx) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun retrieveScaled(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        targetPx: Int
    ): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val params = MediaMetadataRetriever.BitmapParams().apply {
                    preferredConfig = Bitmap.Config.RGB_565
                }
                retriever.getScaledFrameAtTime(timeUs, option, targetPx, targetPx, params)
            } catch (_: Throwable) {
                retriever.getScaledFrameAtTime(timeUs, option, targetPx, targetPx)
            }
        } else {
            retriever.getScaledFrameAtTime(timeUs, option, targetPx, targetPx)
        }
    }

    private fun decodeImageThumb(path: String, targetPx: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while (opts.outWidth / (sample * 2) >= targetPx && opts.outHeight / (sample * 2) >= targetPx) {
                sample *= 2
            }
            opts.inJustDecodeBounds = false
            opts.inSampleSize = sample
            opts.inPreferredConfig = Bitmap.Config.RGB_565
            val raw = BitmapFactory.decodeFile(path, opts) ?: return null
            val oriented = applyExifOrientation(path, raw)
            ensureRgb565PreservingAspect(oriented, targetPx)
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyExifOrientation(path: String, raw: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return raw
        }
        return try {
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated !== raw) raw.recycle()
            rotated
        } catch (_: Throwable) {
            raw
        }
    }

    private fun ensureRgb565PreservingAspect(raw: Bitmap, maxDimPx: Int): Bitmap {
        var working = raw
        val w = working.width
        val h = working.height
        val maxSide = maxOf(w, h)
        if (maxSide > maxDimPx && w > 0 && h > 0) {
            val scale = maxDimPx.toFloat() / maxSide.toFloat()
            val outW = (w * scale).roundToInt().coerceAtLeast(1)
            val outH = (h * scale).roundToInt().coerceAtLeast(1)
            val scaled = try {
                Bitmap.createScaledBitmap(working, outW, outH, true)
            } catch (_: Throwable) {
                working
            }
            if (scaled !== working) {
                working.recycle()
                working = scaled
            }
        }
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && working.config == Bitmap.Config.HARDWARE
        if (isHardware || working.config != Bitmap.Config.RGB_565) {
            val copy = try {
                working.copy(Bitmap.Config.RGB_565, false)
            } catch (_: Throwable) {
                null
            }
            if (copy != null && copy !== working) {
                working.recycle()
                working = copy
            }
        }
        return working
    }

    companion object {
        private val singleLaneSemaphore = Semaphore(1)
        private val dualLaneSemaphore = Semaphore(2)

        @Volatile
        var activeInstance: PipThumbLoader? = null

        fun trimActiveMemory(maxKeepEntries: Int) {
            activeInstance?.trimMemory(maxKeepEntries)
        }

        internal fun quantizePipTimeUs(sourceTimeUs: Long): Long {
            val clamped = sourceTimeUs.coerceAtLeast(0L)
            return ((clamped + 125_000L) / 250_000L) * 250_000L
        }

        private fun makeCacheKey(path: String, canonicalTimeUs: Long): String = "$path|$canonicalTimeUs"

        internal fun isVideoMediaPath(path: String): Boolean {
            if (path.contains("overlay_vid_")) return true
            val lower = path.lowercase(java.util.Locale.US)
            return lower.endsWith(".mp4") ||
                lower.endsWith(".mkv") ||
                lower.endsWith(".mov") ||
                lower.endsWith(".webm") ||
                lower.endsWith(".3gp") ||
                lower.endsWith(".m4v") ||
                lower.endsWith(".avi") ||
                lower.endsWith(".ts")
        }
    }
}
