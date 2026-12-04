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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Hardware-adaptive asynchronous thumbnail loader for PIP video & image timeline rows.
 *
 * - Respects [BackgroundWorkGate] so PIP decoding never contends with active scrubbing/playback.
 * - Uses Android 11+ `MediaMetadataRetriever.BitmapParams(RGB_565)` for 50% lower RAM footprint
 *   and preserves original aspect ratio without distortion.
 * - Adapts concurrency, resolution, and LRU bounds to [ThumbnailService.activeProfile].
 */
class PipThumbLoader(
    private val scope: CoroutineScope,
    @Volatile private var maxEntries: Int = ThumbnailService.activeProfile.pipThumbMaxEntries
) {
    // Copy-on-write: draw-phase reads lock-free (Rule R10). Published only via synchronized path.
    @Volatile
    private var ready: Map<String, ImageBitmap> = emptyMap()

    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    init {
        activeInstance = this
    }

    /** Hot-path safe read (Rule R10): strictly lock-free, zero allocation, zero I/O. */
    fun peek(path: String): ImageBitmap? = ready[path]

    fun ensure(paths: Collection<String>, onChanged: () -> Unit) {
        val currentProfile = ThumbnailService.activeProfile
        maxEntries = currentProfile.pipThumbMaxEntries

        for (p in paths) {
            if (p.isEmpty() || ready.containsKey(p) || failed.contains(p) || !inFlight.add(p)) {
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

                    val bmp = activeSem.withPermit {
                        try {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                        } catch (_: Throwable) {}
                        try {
                            decode(p, targetPx)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (bmp != null) {
                        publish(p, bmp.asImageBitmap())
                        withContext(Dispatchers.Main) {
                            onChanged()
                        }
                    } else {
                        failed.add(p)
                    }
                } catch (_: CancellationException) {
                    // Do not blacklist cancelled PIP thumbnail decode
                } finally {
                    inFlight.remove(p)
                }
            }
        }
    }

    fun forget(path: String) {
        failed.remove(path)
    }

    @Synchronized
    fun trimMemory(maxKeepEntries: Int) {
        val target = maxKeepEntries.coerceAtLeast(0)
        if (ready.size <= target) return
        if (target == 0) {
            ready = emptyMap()
            return
        }
        val next = LinkedHashMap(ready)
        while (next.size > target) {
            val oldest = next.keys.firstOrNull() ?: break
            next.remove(oldest)
        }
        ready = next
    }

    @Synchronized
    fun clearMemory() {
        ready = emptyMap()
        failed.clear()
        inFlight.clear()
        if (activeInstance === this) {
            activeInstance = null
        }
    }

    @Synchronized
    private fun publish(path: String, img: ImageBitmap) {
        val cap = maxEntries.coerceAtLeast(16)
        val next = LinkedHashMap(ready)
        next.remove(path)
        next[path] = img
        while (next.size > cap) {
            val oldestKey = next.keys.firstOrNull() ?: break
            next.remove(oldestKey)
        }
        ready = next
    }

    private fun decode(path: String, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        return if (isVideoMediaPath(path)) {
            decodeVideoThumb(file, targetPx)
        } else {
            decodeImageThumb(path, targetPx)
        }
    }

    private fun decodeVideoThumb(file: File, targetPx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val params = MediaMetadataRetriever.BitmapParams().apply {
                        preferredConfig = Bitmap.Config.RGB_565
                    }
                    retriever.getScaledFrameAtTime(
                        0L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetPx,
                        targetPx,
                        params
                    )
                } catch (_: Throwable) {
                    retriever.getScaledFrameAtTime(
                        0L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetPx,
                        targetPx
                    )
                }
            } else {
                retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    targetPx,
                    targetPx
                )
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
