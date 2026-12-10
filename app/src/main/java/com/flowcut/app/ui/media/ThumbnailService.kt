package com.flowcut.app.ui.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.MemoryPressureCoordinator
import com.flowcut.app.engine.perf.MemoryPressureLevel
import com.flowcut.app.engine.perf.MemoryTrimParticipant
import com.flowcut.app.storage.StillClipMediaDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/**
 * ThumbnailService provides hardware-adaptive, timestamp-accurate background filmstrip
 * thumbnails on a strict 10-second segment cadence across Android 11–16 devices.
 *
 * Key properties:
 * - 10-Second Segment Cadence: 1 min = 6, 7m30s = 45, 15 min = 90 unique thumbnails (including
 *   final partial segments), never regenerating across zoom changes or duplicate passes.
 * - Efficient Storage & Bounded RAM: Android 11+ `WEBP_LOSSY` disk cache organized by clip
 *   identity (`clip_<hash>/v3_<timestampUs>_<fingerprint>.webp`) targeting ~4–5 MB for 90
 *   thumbnails, paired with a strictly bounded `RGB_565` LRU memory cache (18–48 entries, <= 2 MB)
 *   so all 90 thumbnails are never kept decoded in RAM simultaneously.
 * - Priority + Batch Pipeline: Visible timeline area (closest to playhead first) -> playhead
 *   lookahead -> remaining clip segments in device-adapted batches (`4..16` tiles/batch).
 *   Off-screen batch decodes persist straight to disk and recycle immediately if RAM is full.
 * - Smooth Placeholder Reveal: Tracks per-tile ready timestamps (`readyAtUptimeMs`) inside
 *   lock-free primitive arrays so `TimelineCanvas` cross-fades ready thumbnails over placeholders
 *   with zero allocations inside `onDraw` (Rule R10).
 * - Playback & Pause Safety: Low-priority cooperative yielding during playback on capable devices,
 *   disk-only mode on low-end/flinging/export, composable `pauseProcessing(reason)` /
 *   `resumeProcessing(reason)`, and pooled `MediaMetadataRetriever` reuse per clip.
 */
class ThumbnailService(
    val diskDir: File,
    private val scope: CoroutineScope,
    @Volatile private var maxMemEntries: Int = activeProfile.maxMemEntries,
    @Volatile private var maxDiskBytes: Long = activeProfile.maxDiskBytes,
    @Volatile private var maxMemBytes: Long = activeProfile.maxMemBytes
) : MemoryTrimParticipant {
    constructor(
        context: Context,
        scope: CoroutineScope,
        maxMemEntries: Int = activeProfile.maxMemEntries,
        maxDiskBytes: Long = activeProfile.maxDiskBytes
    ) : this(
        context.applicationContext.noBackupFilesDir.resolve("main_thumbnails"),
        scope,
        maxMemEntries,
        maxDiskBytes,
        activeProfile.maxMemBytes
    )

    enum class ThrottleMode {
        /** Playhead idle/settled: adaptive workers (1..3) + batch background generation. */
        FULL,
        /** Gentle scrub on capable hardware: 1 lowest-priority worker for visible/near tiles. */
        SINGLE_LANE,
        /** Playback on capable Mid/High/Flagship: 1 lowest-priority worker with generous yield. */
        LOW_PRIORITY,
        /** Fast fling / low-end playback / export / paused: fast <1ms WebP disk reads only. */
        DISK_ONLY
    }

    data class TileRequest(
        val path: String,
        val timeUs: Long,
        val useExactTimestamp: Boolean = false
    ) {
        val bucketUs: Long = if (useExactTimestamp) {
            canonicalExactUs(path, timeUs)
        } else {
            canonicalBucketUs(path, timeUs)
        }
        val key: String by lazy(LazyThreadSafetyMode.PUBLICATION) { tileKey(path, bucketUs) }

        companion object {
            fun exact(path: String, sampleUs: Long): TileRequest =
                TileRequest(path = path, timeUs = sampleUs, useExactTimestamp = true)
        }
    }

    data class ClipAnchorSpec(
        val path: String,
        val sourceInUs: Long,
        val sourceOutUs: Long
    )

    data class ClipSegmentSpec(
        val path: String,
        val durationUs: Long,
        val sourceInUs: Long,
        val sourceOutUs: Long,
        val speedNum: Int = 100,
        val speedDen: Int = 100,
        val isStill: Boolean = false,
        val timelineStartUs: Long = 0L
    )

    private class CachedTile(
        val path: String,
        val bucketUs: Long,
        val bitmap: ImageBitmap,
        val byteSize: Long,
        val isAccurate: Boolean,
        val readyAtUptimeMs: Long
    )

    private class CachedFingerprint(
        val value: String,
        val checkedAtMs: Long
    )

    private class PendingTask(
        val key: String,
        val path: String,
        val bucketUs: Long,
        var priority: Int,
        var order: Int,
        var onChanged: (() -> Unit)?,
        var diskChecked: Boolean = false,
        var isRefinement: Boolean = false
    )

    private class DiskWriteItem(
        val key: String,
        val clipId: String,
        val bucketUs: Long,
        val fingerprint: String,
        val bitmap: Bitmap,
        val quality: Int,
        val recycleAfterWrite: Boolean
    )

    private class DecodedFrame(
        val bitmap: Bitmap,
        val isAccurate: Boolean
    )

    private class LongBitmapTable(
        val buckets: LongArray,
        val bitmaps: Array<ImageBitmap>,
        val readyAtUptimeMs: LongArray
    ) {
        fun getExact(bucketUs: Long): ImageBitmap? {
            val idx = findExactBucketIndex(buckets, bucketUs)
            return if (idx >= 0) bitmaps[idx] else null
        }

        fun getExactReadyAtMs(bucketUs: Long): Long {
            val idx = findExactBucketIndex(buckets, bucketUs)
            return if (idx >= 0) readyAtUptimeMs[idx] else -1L
        }

        fun getNearest(bucketUs: Long, maxDeltaUs: Long): ImageBitmap? {
            val idx = findNearestBucketIndex(buckets, bucketUs, maxDeltaUs)
            return if (idx >= 0) bitmaps[idx] else null
        }

        fun getNearestInRange(
            targetUs: Long,
            minUs: Long,
            maxUs: Long,
            maxDeltaUs: Long
        ): ImageBitmap? {
            val idx = findNearestBucketIndexInRange(buckets, targetUs, minUs, maxUs, maxDeltaUs)
            return if (idx >= 0) bitmaps[idx] else null
        }

        fun upsertSorted(bucketUs: Long, bitmap: ImageBitmap, readyAtMs: Long): LongBitmapTable {
            val size = buckets.size
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = buckets[mid]
                if (v < bucketUs) {
                    lo = mid + 1
                } else if (v > bucketUs) {
                    hi = mid - 1
                } else {
                    val newBitmaps = bitmaps.copyOf()
                    newBitmaps[mid] = bitmap
                    val newReady = readyAtUptimeMs.copyOf()
                    // Keep original reveal timestamp when upgrading/refreshing an already visible tile
                    if (newReady[mid] <= 0L) newReady[mid] = readyAtMs
                    return LongBitmapTable(buckets, newBitmaps, newReady)
                }
            }
            val insertAt = lo
            val newBuckets = LongArray(size + 1)
            val newBitmaps = arrayOfNulls<ImageBitmap>(size + 1)
            val newReady = LongArray(size + 1)
            if (insertAt > 0) {
                System.arraycopy(buckets, 0, newBuckets, 0, insertAt)
                System.arraycopy(bitmaps, 0, newBitmaps, 0, insertAt)
                System.arraycopy(readyAtUptimeMs, 0, newReady, 0, insertAt)
            }
            newBuckets[insertAt] = bucketUs
            newBitmaps[insertAt] = bitmap
            newReady[insertAt] = readyAtMs
            if (insertAt < size) {
                System.arraycopy(buckets, insertAt, newBuckets, insertAt + 1, size - insertAt)
                System.arraycopy(bitmaps, insertAt, newBitmaps, insertAt + 1, size - insertAt)
                System.arraycopy(readyAtUptimeMs, insertAt, newReady, insertAt + 1, size - insertAt)
            }
            @Suppress("UNCHECKED_CAST")
            return LongBitmapTable(newBuckets, newBitmaps as Array<ImageBitmap>, newReady)
        }
    }

    private class RetrieverSlot(
        var path: String,
        val retriever: MediaMetadataRetriever,
        var lastUsedMs: Long,
        var inUse: Boolean = false
    )

    @Volatile
    private var profile: ThumbnailProfile = activeProfile

    // True access-order bounded LRU memory cache guarded by cacheLock
    private val cacheLock = Any()
    private val memLru = LinkedHashMap<String, CachedTile>(64, 0.75f, true)
    private var totalMemBytes: Long = 0L

    // Lock-free tile-key -> isAccurate index for O(1) presence checks without cacheLock
    private val readyTileAccuracy = ConcurrentHashMap<String, Boolean>(128)

    // Copy-on-write per-path sorted bitmap tables: peek() is lock-free & zero-alloc (Rule R10)
    @Volatile
    private var readyByPath: Map<String, LongBitmapTable> = emptyMap()

    // Per-path media content fingerprint cache (file size + lastModified) with short TTL
    private val fileFingerprintCache = ConcurrentHashMap<String, CachedFingerprint>(32)

    // Priority work queue + worker coordination
    private val queueLock = Any()
    private val pendingQueue = LinkedHashMap<String, PendingTask>()
    private val activeKeys = HashSet<String>()
    private var diskWorkerJob: Job? = null
    private var resumptionWatcherJob: Job? = null
    private val decodeWorkerJobs = arrayOfNulls<Job>(MAX_DECODE_WORKERS)

    // Bounded async disk writer queue (decouples WebP compression from decode workers)
    private val diskWriteLock = Any()
    private val diskWriteQueue = ArrayDeque<DiskWriteItem>(MAX_PENDING_DISK_WRITES)
    private var diskWriterJob: Job? = null

    private val failureCounts = ConcurrentHashMap<String, Int>()
    private val latencyTracker = ClipDecodeLatencyTracker()

    // Lock-free in-memory index of persisted v3 WebP disk cache relative paths + base tile keys
    private val knownDiskRelPaths = ConcurrentHashMap.newKeySet<String>()
    private val knownDiskTileKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var diskIndexReady = false

    // Keys currently visible on the timeline viewport; protected from LRU eviction
    @Volatile
    private var activeVisibleKeys: Set<String> = emptySet()

    // Clip media paths currently present on the active project timeline; protected over inactive clips
    @Volatile
    private var activeProjectPaths: Set<String> = emptySet()

    // Composable explicit pause reasons (e.g., "export", "background", "memory_pressure")
    private val pauseReasons = ConcurrentHashMap.newKeySet<String>()

    /** Legacy binary pause hook (preserved for compatibility when throttleMode is unset). */
    var isPaused: () -> Boolean = { false }

    /** Velocity-, playback-, and hardware-adaptive throttle hook. */
    var throttleMode: (() -> ThrottleMode)? = null

    /** Optional global redraw listener attached by the active TimelineCanvas. */
    @Volatile
    var onVisualChanged: (() -> Unit)? = null

    private fun currentThrottleMode(): ThrottleMode {
        if (pauseReasons.isNotEmpty()) return ThrottleMode.DISK_ONLY
        val provider = throttleMode
        if (provider != null) return provider()
        return if (isPaused()) ThrottleMode.DISK_ONLY else ThrottleMode.FULL
    }

    private val retrieverPoolLock = Any()
    private val retrieverPool = ArrayList<RetrieverSlot>(MAX_RETRIEVER_SLOTS)

    @Volatile
    private var poolCleared = false
    private val diskWritesSincePrune = AtomicInteger(0)

    private var idleReleaseJob: Job? = null
    private val idleReleaseLock = Any()

    // Smooth fade-in reveal animation driver (runs only for ~180ms when a new visible tile arrives)
    private val latestRevealEndUptimeMs = AtomicLong(0L)
    private val revealAnimLock = Any()
    private var revealAnimJob: Job? = null

    /**
     * Temporarily pauses background thumbnail decoding and disk writes for [reason]
     * (e.g. "export", "background", "import_heavy"). Fast disk reads remain unaffected.
     */
    fun pauseProcessing(reason: String) {
        if (reason.isEmpty()) return
        pauseReasons.add(reason)
        scheduleIdleRelease(customDelayMs = 350L)
    }

    /**
     * Resumes background thumbnail processing when [reason] clears and no other pause reasons remain.
     */
    fun resumeProcessing(reason: String) {
        if (reason.isEmpty()) return
        pauseReasons.remove(reason)
        if (pauseReasons.isEmpty()) {
            notifyThrottleStateChanged()
        }
    }

    fun isProcessingPaused(): Boolean = pauseReasons.isNotEmpty()

    /**
     * Dynamically applies a new hardware/thermal [ThumbnailProfile] at runtime without clearing
     * currently visible filmstrip tiles. Immediately trims RAM and excess HW retrievers if needed.
     */
    fun applyProfile(newProfile: ThumbnailProfile) {
        profile = newProfile
        maxMemEntries = newProfile.maxMemEntries
        maxMemBytes = minOf(newProfile.maxMemBytes, newProfile.maxGpuTextureBytes)
        maxDiskBytes = newProfile.maxDiskBytes

        if (newProfile.governorLevel != Level.FULL) {
            trimMemory(newProfile.maxMemEntries)
            releaseUnusedRetrievers()
        } else {
            trimMemory(newProfile.maxMemEntries)
            trimRetrieversToLimit(newProfile.maxRetrieverSlots)
        }
    }

    /**
     * Called when playback/scrub/fling/pause state transitions so workers wake immediately on
     * settle and release hardware MediaMetadataRetriever handles promptly when deferred.
     */
    fun notifyThrottleStateChanged() {
        if (poolCleared) return
        val mode = currentThrottleMode()
        if (mode == ThrottleMode.DISK_ONLY) {
            scheduleIdleRelease(customDelayMs = 400L)
            val hasWork = synchronized(queueLock) { pendingQueue.isNotEmpty() } ||
                synchronized(diskWriteLock) { diskWriteQueue.isNotEmpty() }
            if (hasWork) {
                synchronized(queueLock) { ensureResumptionWatcherLocked() }
            }
            return
        }
        synchronized(queueLock) {
            if (pendingQueue.isNotEmpty()) {
                ensureWorkersLocked()
            }
        }
        synchronized(diskWriteLock) {
            if (diskWriteQueue.isNotEmpty() && (diskWriterJob == null || diskWriterJob?.isActive != true)) {
                diskWriterJob = scope.launch(Dispatchers.IO) { runDiskWriter() }
            }
        }
    }

    /**
     * Evicts cached memory tiles, disk files, and source fingerprint for a modified or replaced file.
     */
    fun invalidatePath(path: String) {
        if (path.isEmpty()) return
        fileFingerprintCache.remove(path)
        val clipId = clipIdentity(path)
        synchronized(cacheLock) {
            val iter = memLru.entries.iterator()
            var removedAny = false
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.path == path) {
                    totalMemBytes = (totalMemBytes - entry.value.byteSize).coerceAtLeast(0L)
                    readyTileAccuracy.remove(entry.key)
                    iter.remove()
                    removedAny = true
                }
            }
            if (removedAny) {
                val nextByPath = HashMap(readyByPath)
                nextByPath.remove(path)
                readyByPath = nextByPath
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                val keyPrefix = "$clipId:"
                knownDiskTileKeys.removeIf { it.startsWith(keyPrefix) }
                val clipFolder = File(diskDir, clipDirName(clipId))
                if (clipFolder.exists() && clipFolder.isDirectory) {
                    clipFolder.listFiles()?.forEach { f ->
                        val rel = "${clipFolder.name}/${f.name}"
                        knownDiskRelPaths.remove(rel)
                        try { f.delete() } catch (_: Throwable) {}
                    }
                    try { clipFolder.delete() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
    }

    private fun cancelIdleRelease() {
        synchronized(idleReleaseLock) {
            idleReleaseJob?.cancel()
            idleReleaseJob = null
        }
    }

    private fun scheduleIdleRelease(customDelayMs: Long? = null) {
        val delayMs = (customDelayMs ?: profile.idleRetrieverReleaseMs).coerceIn(300L, 6_000L)
        synchronized(idleReleaseLock) {
            if (customDelayMs == null && idleReleaseJob?.isActive == true) {
                return
            }
            idleReleaseJob?.cancel()
            idleReleaseJob = scope.launch(Dispatchers.IO) {
                delay(delayMs)
                val idleOrDeferred = synchronized(queueLock) {
                    (pendingQueue.isEmpty() && activeKeys.isEmpty()) ||
                        currentThrottleMode() == ThrottleMode.DISK_ONLY
                }
                if (idleOrDeferred) {
                    releaseUnusedRetrievers()
                }
            }
        }
    }

    private fun releaseUnusedRetrievers() {
        val toRelease = ArrayList<MediaMetadataRetriever>()
        synchronized(retrieverPoolLock) {
            val iter = retrieverPool.iterator()
            while (iter.hasNext()) {
                val slot = iter.next()
                if (!slot.inUse) {
                    toRelease.add(slot.retriever)
                    iter.remove()
                }
            }
        }
        for (r in toRelease) {
            try { r.release() } catch (_: Throwable) {}
        }
    }

    private fun trimRetrieversToLimit(maxSlots: Int) {
        val toRelease = ArrayList<MediaMetadataRetriever>()
        synchronized(retrieverPoolLock) {
            while (retrieverPool.size > maxSlots) {
                val victim = retrieverPool.filter { !it.inUse }.minByOrNull { it.lastUsedMs } ?: break
                retrieverPool.remove(victim)
                toRelease.add(victim.retriever)
            }
        }
        for (r in toRelease) {
            try { r.release() } catch (_: Throwable) {}
        }
    }

    private fun findWarmIdleRetrieverPath(): String? {
        synchronized(retrieverPoolLock) {
            for (i in retrieverPool.indices) {
                val slot = retrieverPool[i]
                if (!slot.inUse) return slot.path
            }
        }
        return null
    }

    /**
     * Checks out an exclusive pooled [RetrieverSlot] for [path], reusing open decoders across
     * consecutive 10-second segments to eliminate unnecessary MediaMetadataRetriever creation.
     */
    private fun checkoutRetrieverSlot(path: String): RetrieverSlot? {
        if (poolCleared || path.isEmpty()) return null
        val now = System.currentTimeMillis()
        var recycled: RetrieverSlot? = null
        var shouldCreateNew = false

        val maxSlots = minOf(
            profile.maxRetrieverSlots,
            defaultMaxDecodeWorkers
        ).coerceIn(1, MAX_RETRIEVER_SLOTS)

        synchronized(retrieverPoolLock) {
            if (poolCleared) return null
            val exact = retrieverPool.firstOrNull { !it.inUse && it.path == path }
            if (exact != null) {
                exact.inUse = true
                exact.lastUsedMs = now
                return exact
            }
            if (retrieverPool.size < maxSlots) {
                shouldCreateNew = true
            } else {
                val lru = retrieverPool.filter { !it.inUse }.minByOrNull { it.lastUsedMs }
                if (lru != null) {
                    lru.inUse = true
                    lru.lastUsedMs = now
                    recycled = lru
                }
            }
        }

        if (shouldCreateNew) {
            val r = MediaMetadataRetriever()
            return try {
                r.setDataSource(path)
                val slot = RetrieverSlot(path, r, now, inUse = true)
                var accepted = false
                synchronized(retrieverPoolLock) {
                    if (!poolCleared) {
                        retrieverPool.add(slot)
                        accepted = true
                    }
                }
                if (accepted) {
                    slot
                } else {
                    try { r.release() } catch (_: Throwable) {}
                    null
                }
            } catch (_: Throwable) {
                try { r.release() } catch (_: Throwable) {}
                null
            }
        }

        val slot = recycled ?: return null
        return try {
            slot.retriever.setDataSource(path)
            slot.path = path
            slot.lastUsedMs = System.currentTimeMillis()
            slot
        } catch (_: Throwable) {
            returnRetrieverSlot(slot, broken = true)
            null
        }
    }

    private fun returnRetrieverSlot(slot: RetrieverSlot, broken: Boolean) {
        var releaseNow = false
        val maxSlots = minOf(profile.maxRetrieverSlots, defaultMaxDecodeWorkers).coerceIn(1, MAX_RETRIEVER_SLOTS)
        synchronized(retrieverPoolLock) {
            if (broken || poolCleared || retrieverPool.size > maxSlots) {
                retrieverPool.remove(slot)
                releaseNow = true
            } else {
                slot.inUse = false
                slot.lastUsedMs = System.currentTimeMillis()
            }
        }
        if (releaseNow) {
            try { slot.retriever.release() } catch (_: Throwable) {}
        }
    }

    private fun buildPathTableLocked(targetPath: String): LongBitmapTable? {
        val list = ArrayList<CachedTile>()
        for (tile in memLru.values) {
            if (tile.path == targetPath) {
                list.add(tile)
            }
        }
        if (list.isEmpty()) return null
        list.sortBy { it.bucketUs }
        val buckets = LongArray(list.size)
        val ready = LongArray(list.size)
        val bitmaps = Array(list.size) { i ->
            buckets[i] = list[i].bucketUs
            ready[i] = list[i].readyAtUptimeMs
            list[i].bitmap
        }
        return LongBitmapTable(buckets, bitmaps, ready)
    }

    private fun rebuildPathIndexLocked(): Map<String, LongBitmapTable> {
        if (memLru.isEmpty()) return emptyMap()
        val grouped = HashMap<String, ArrayList<CachedTile>>()
        for (tile in memLru.values) {
            grouped.getOrPut(tile.path) { ArrayList() }.add(tile)
        }
        val result = HashMap<String, LongBitmapTable>(grouped.size)
        for ((p, list) in grouped) {
            list.sortBy { it.bucketUs }
            val buckets = LongArray(list.size)
            val ready = LongArray(list.size)
            val bitmaps = Array(list.size) { i ->
                buckets[i] = list[i].bucketUs
                ready[i] = list[i].readyAtUptimeMs
                list[i].bitmap
            }
            result[p] = LongBitmapTable(buckets, bitmaps, ready)
        }
        return result
    }

    var onGeneratingChanged: ((Boolean) -> Unit)? = null
    @Volatile
    private var lastGeneratingReported: Boolean = false

    private fun checkGeneratingState() {
        val isGen = synchronized(queueLock) {
            pendingQueue.isNotEmpty() || activeKeys.isNotEmpty()
        }
        if (isGen) {
            cancelIdleRelease()
        } else if (lastGeneratingReported) {
            scheduleIdleRelease()
        }
        if (isGen != lastGeneratingReported) {
            lastGeneratingReported = isGen
            val cb = onGeneratingChanged
            if (cb != null) {
                scope.launch(Dispatchers.Main) { cb(isGen) }
            }
        }
    }

    private var lastNotifyTimeMs = 0L
    private var pendingNotifyJob: Job? = null
    private val notifyLock = Any()

    private fun fireVisualChanged(callback: (() -> Unit)?) {
        callback?.invoke()
        onVisualChanged?.invoke()
    }

    private fun notifyChangeThrottled(onChanged: (() -> Unit)?, triggerRevealAnim: Boolean = true) {
        val deferred = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()
        val allowReveal = com.flowcut.app.ui.timeline.TimelineAdaptivePolicy.allowThumbnailRevealAnimation(
            tier = profile.tier,
            governorLevel = com.flowcut.app.engine.perf.QualityGovernor.latestLevel,
            isHeavyWorkDeferred = deferred
        )
        if (triggerRevealAnim && allowReveal) {
            scheduleRevealAnimation(onChanged)
        }
        val now = System.currentTimeMillis()
        val baseThrottleMs = if (deferred) maxOf(profile.notifyThrottleMs, 64L) else profile.notifyThrottleMs
        val throttleMs = baseThrottleMs.coerceIn(16L, 120L)
        synchronized(notifyLock) {
            if (now - lastNotifyTimeMs >= throttleMs) {
                lastNotifyTimeMs = now
                pendingNotifyJob?.cancel()
                pendingNotifyJob = null
                scope.launch(Dispatchers.Main) { fireVisualChanged(onChanged) }
            } else if (pendingNotifyJob == null || pendingNotifyJob?.isActive != true) {
                val waitMs = (throttleMs - (now - lastNotifyTimeMs)).coerceAtLeast(16L)
                pendingNotifyJob = scope.launch(Dispatchers.Main) {
                    delay(waitMs)
                    synchronized(notifyLock) {
                        lastNotifyTimeMs = System.currentTimeMillis()
                        pendingNotifyJob = null
                    }
                    fireVisualChanged(onChanged)
                }
            }
        }
    }

    private fun scheduleRevealAnimation(onChanged: (() -> Unit)?) {
        val targetEnd = safeUptimeMillis() + REVEAL_FADE_DURATION_MS + 24L
        var prev = latestRevealEndUptimeMs.get()
        while (targetEnd > prev && !latestRevealEndUptimeMs.compareAndSet(prev, targetEnd)) {
            prev = latestRevealEndUptimeMs.get()
        }
        synchronized(revealAnimLock) {
            if (revealAnimJob?.isActive == true) return
            revealAnimJob = scope.launch(Dispatchers.Main) {
                try {
                    while (!poolCleared) {
                        delay(16L)
                        val now = safeUptimeMillis()
                        fireVisualChanged(onChanged)
                        if (now >= latestRevealEndUptimeMs.get()) {
                            break
                        }
                    }
                } finally {
                    synchronized(revealAnimLock) {
                        revealAnimJob = null
                    }
                }
            }
        }
    }

    init {
        activeInstance = this
        MemoryPressureCoordinator.register(this)
        try {
            if (!diskDir.exists()) {
                diskDir.mkdirs()
            }
        } catch (_: Throwable) {}
        // Index v3 clip-organized WebP cache off the main thread & purge legacy bloated .jpg caches
        scope.launch(Dispatchers.IO) {
            try {
                val entries = diskDir.listFiles()
                if (entries != null) {
                    for (entry in entries) {
                        if (entry.isFile) {
                            // Remove legacy v1/v2 flat JPEG or temp files to enforce 4-5 MB WebP budget
                            if (entry.name.endsWith(".jpg") || entry.name.endsWith(".tmp")) {
                                try { entry.delete() } catch (_: Throwable) {}
                            }
                        } else if (entry.isDirectory && entry.name.startsWith(CLIP_DIR_PREFIX)) {
                            val clipId = entry.name.removePrefix(CLIP_DIR_PREFIX)
                            val files = entry.listFiles() ?: continue
                            for (f in files) {
                                if (!f.isFile) continue
                                if (f.name.endsWith(".tmp")) {
                                    try { f.delete() } catch (_: Throwable) {}
                                    continue
                                }
                                if (!f.name.endsWith(DISK_CACHE_EXT)) {
                                    try { f.delete() } catch (_: Throwable) {}
                                    continue
                                }
                                val stem = f.name.removeSuffix(DISK_CACHE_EXT)
                                val parsedTs = parseV3TimestampUs(stem)
                                if (parsedTs != null && f.length() > 0L) {
                                    knownDiskRelPaths.add("${entry.name}/${f.name}")
                                    knownDiskTileKeys.add(clipTimestampIndexKey(clipId, parsedTs))
                                } else {
                                    try { f.delete() } catch (_: Throwable) {}
                                }
                            }
                        }
                    }
                }
                pruneDiskCache()
            } catch (_: Throwable) {
            } finally {
                diskIndexReady = true
            }
        }
    }

    private fun fileFingerprintFor(path: String): String {
        val now = System.currentTimeMillis()
        val cached = fileFingerprintCache[path]
        if (cached != null && (now - cached.checkedAtMs) < FINGERPRINT_TTL_MS) {
            return cached.value
        }
        val fp = try {
            val f = File(path)
            if (f.exists() && f.isFile) {
                computeFileFingerprint(f.length(), f.lastModified())
            } else {
                ""
            }
        } catch (_: Throwable) {
            ""
        }
        if (fp.isNotEmpty()) {
            if (cached != null && cached.value != fp) {
                // Source file changed on disk: evict stale RAM entries for this path automatically
                evictPathFromRamOnly(path)
            }
            if (fileFingerprintCache.size >= 128) {
                fileFingerprintCache.clear()
            }
            fileFingerprintCache[path] = CachedFingerprint(fp, now)
        }
        return fp
    }

    private fun evictPathFromRamOnly(path: String) {
        synchronized(cacheLock) {
            val iter = memLru.entries.iterator()
            var removed = false
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.path == path) {
                    totalMemBytes = (totalMemBytes - entry.value.byteSize).coerceAtLeast(0L)
                    readyTileAccuracy.remove(entry.key)
                    iter.remove()
                    removed = true
                }
            }
            if (removed) {
                val nextByPath = HashMap(readyByPath)
                nextByPath.remove(path)
                readyByPath = nextByPath
            }
        }
    }

    /**
     * Lock-free O(1) check whether an exact tile key is already decoded in RAM.
     */
    fun hasExactInMemory(key: String): Boolean = readyTileAccuracy.containsKey(key)

    /**
     * Lock-free O(1) check whether a clip+timestamp is already persisted in the v3 WebP disk cache.
     */
    fun isKnownOnDisk(path: String, bucketUs: Long): Boolean {
        if (!diskIndexReady) return true
        val canonicalUs = canonicalExactUs(path, bucketUs)
        return knownDiskTileKeys.contains(clipTimestampIndexKey(clipIdentity(path), canonicalUs))
    }

    /**
     * Legacy overload retained for compatibility.
     */
    fun isKnownOnDisk(key: String): Boolean {
        return !diskIndexReady || knownDiskTileKeys.contains(key)
    }

    /**
     * Exact-match hot-path lookup for TimelineCanvas 10-second segments (Rule R10).
     * Strictly lock-free, zero heap allocation, and NEVER returns a neighbor segment's frame.
     */
    fun peekExact(path: String, timeUs: Long): ImageBitmap? {
        if (path.isEmpty()) return null
        val table = readyByPath[path] ?: return null
        if (isStaticImagePath(path)) {
            return table.bitmaps.firstOrNull()
        }
        return table.getExact(timeUs.coerceAtLeast(0L))
    }

    /**
     * Lock-free, zero-allocation reveal alpha (`0f..1f`) for smooth placeholder -> thumbnail
     * fade-in transition inside `TimelineCanvas` `onDraw` (Rule R10).
     */
    fun peekRevealAlpha(path: String, timeUs: Long, nowUptimeMs: Long): Float {
        if (path.isEmpty()) return 1f
        val table = readyByPath[path] ?: return 0f
        val readyAt = if (isStaticImagePath(path)) {
            table.readyAtUptimeMs.firstOrNull() ?: return 0f
        } else {
            table.getExactReadyAtMs(timeUs.coerceAtLeast(0L))
        }
        if (readyAt < 0L) return 0f
        return computeRevealAlpha(readyAt, nowUptimeMs)
    }

    /**
     * Hot-path safe lookup for TimelineCanvas onDraw (Rule R10).
     * When [maxFallbackDeltaUs] == 0L (default for 10-second segments), enforces exact match only.
     */
    fun peek(
        path: String,
        timeUs: Long,
        minSourceUs: Long,
        maxSourceUs: Long,
        maxFallbackDeltaUs: Long
    ): ImageBitmap? {
        if (path.isEmpty()) return null
        val table = readyByPath[path] ?: return null
        if (isStaticImagePath(path)) {
            return table.bitmaps.firstOrNull()
        }
        val clampedTarget = timeUs.coerceAtLeast(0L)
        if (maxFallbackDeltaUs <= 0L) {
            return table.getExact(clampedTarget)
        }
        return table.getNearestInRange(
            targetUs = clampedTarget,
            minUs = minSourceUs.coerceAtLeast(0L),
            maxUs = maxSourceUs.coerceAtLeast(minSourceUs.coerceAtLeast(0L)),
            maxDeltaUs = maxFallbackDeltaUs
        )
    }

    /**
     * Legacy hot-path safe lookup (Rule R10, used by TrimUi): strictly lock-free, zero allocation.
     */
    fun peek(path: String, timeUs: Long): ImageBitmap? {
        if (path.isEmpty()) return null
        val table = readyByPath[path] ?: return null
        if (isStaticImagePath(path)) {
            return table.bitmaps.firstOrNull()
        }
        return table.getNearest(bucketTimeUs(timeUs), LEGACY_FALLBACK_DELTA_US)
    }

    /**
     * Starts immediate background 10-second segment thumbnail generation as soon as clips are
     * imported or loaded, prioritizing segments nearest [priorityPlayheadUs] and processing all
     * remaining segments in device-adapted batches without regenerating cached thumbnails.
     */
    fun scheduleImportBatchGeneration(
        clips: List<ClipSegmentSpec>,
        priorityPlayheadUs: Long = 0L,
        onChanged: (() -> Unit)? = null
    ) {
        if (clips.isEmpty() || poolCleared) return
        val mergedPaths = HashSet<String>(activeProjectPaths.size + clips.size + 4)
        mergedPaths.addAll(activeProjectPaths)
        for (clip in clips) {
            if (clip.path.isNotEmpty()) mergedPaths.add(clip.path)
        }
        activeProjectPaths = mergedPaths
        scope.launch(Dispatchers.Default) {
            val planned = ArrayList<Pair<Long, TileRequest>>(96)
            val seen = HashSet<String>(128)
            for (clip in clips) {
                if (clip.path.isEmpty() || clip.durationUs <= 0L) continue
                val timestamps = ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
                    clipDurationUs = clip.durationUs,
                    clipInUs = clip.sourceInUs,
                    clipOutUs = clip.sourceOutUs,
                    speedNum = clip.speedNum,
                    speedDen = clip.speedDen,
                    isStill = clip.isStill
                )
                for (segIdx in timestamps.indices) {
                    val sampleUs = timestamps[segIdx]
                    val req = TileRequest.exact(clip.path, sampleUs)
                    if (!seen.add(req.key)) continue
                    val segTimelineUs = clip.timelineStartUs + segIdx.toLong() * ThumbnailCapabilityPolicy.SEGMENT_DURATION_US
                    val dist = abs(segTimelineUs - priorityPlayheadUs)
                    planned.add(dist to req)
                }
            }
            if (planned.isEmpty()) return@launch
            planned.sortBy { it.first }

            synchronized(queueLock) {
                var orderCounter = 0
                for ((distUs, req) in planned) {
                    val key = req.key
                    if (readyTileAccuracy[key] == true || activeKeys.contains(key)) {
                        orderCounter++
                        continue
                    }
                    if ((failureCounts[key] ?: 0) >= MAX_FAILURES_PER_TILE) {
                        orderCounter++
                        continue
                    }
                    val prio = if (distUs <= PLAYHEAD_NEAR_WINDOW_US || orderCounter < IMPORT_PRIORITY_HEAD_COUNT) {
                        PRIORITY_PLAYHEAD_NEAR
                    } else {
                        PRIORITY_BACKGROUND_BATCH
                    }
                    // Keep disk-cached segments queued as well when not yet resident in RAM so
                    // runDiskWorker hydrates the entire clip timeline smoothly without re-decoding video.
                    val existing = pendingQueue[key]
                    if (existing != null) {
                        if (prio < existing.priority || (prio == existing.priority && orderCounter < existing.order)) {
                            if (prio < PRIORITY_BACKGROUND_BATCH && existing.priority >= PRIORITY_BACKGROUND_BATCH) {
                                existing.diskChecked = false
                            }
                            existing.priority = prio
                            existing.order = orderCounter
                        }
                        if (onChanged != null) existing.onChanged = onChanged
                    } else {
                        pendingQueue[key] = PendingTask(
                            key = key,
                            path = req.path,
                            bucketUs = req.bucketUs,
                            priority = prio,
                            order = orderCounter,
                            onChanged = onChanged
                        )
                    }
                    orderCounter++
                }
                ensureWorkersLocked()
            }
            checkGeneratingState()
        }
    }

    /**
     * Unified viewport + playhead + background-batch scheduler for `TimelineCanvas`:
     * 1. Visible segments -> `PRIORITY_VISIBLE` (playhead-nearest first, protected from LRU eviction).
     * 2. Playhead-adjacent segments -> `PRIORITY_PLAYHEAD_NEAR`.
     * 3. Remaining project segments -> `PRIORITY_BACKGROUND_BATCH` (hydrated from disk cache or
     *    generated in background batches so every segment across the entire clip stays loaded).
     */
    fun updateViewportAndBackgroundBatches(
        visibleRequests: List<TileRequest>,
        playheadNearRequests: List<TileRequest>,
        backgroundBatchRequests: List<TileRequest>,
        activeClipPaths: Set<String> = emptySet(),
        onChanged: () -> Unit
    ) {
        if (poolCleared) return
        val visibleKeys = HashSet<String>(visibleRequests.size * 2 + 4)
        val foregroundKeys = HashSet<String>((visibleRequests.size + playheadNearRequests.size) * 2 + 4)
        val updatedActivePaths = HashSet<String>(activeClipPaths.size + 8)
        if (activeClipPaths.isNotEmpty()) {
            updatedActivePaths.addAll(activeClipPaths)
        }

        for (req in visibleRequests) {
            if (req.path.isNotEmpty()) {
                visibleKeys.add(req.key)
                foregroundKeys.add(req.key)
                updatedActivePaths.add(req.path)
            }
        }
        for (req in playheadNearRequests) {
            if (req.path.isNotEmpty()) {
                foregroundKeys.add(req.key)
                updatedActivePaths.add(req.path)
            }
        }
        for (req in backgroundBatchRequests) {
            if (req.path.isNotEmpty()) {
                updatedActivePaths.add(req.path)
            }
        }
        activeVisibleKeys = visibleKeys
        if (updatedActivePaths.isNotEmpty()) {
            activeProjectPaths = updatedActivePaths
        }

        synchronized(queueLock) {
            // Demote off-screen uncompleted foreground tasks to background batch instead of dropping
            // them, so every 10-second segment of active clips finishes generating/hydrating into RAM.
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val task = entry.value
                if (task.priority < PRIORITY_BACKGROUND_BATCH && !foregroundKeys.contains(entry.key)) {
                    task.priority = PRIORITY_BACKGROUND_BATCH
                }
            }

            var order = 0
            fun enqueueBand(list: List<TileRequest>, priority: Int) {
                for (req in list) {
                    if (req.path.isEmpty()) continue
                    val key = req.key
                    if (activeKeys.contains(key)) {
                        order++
                        continue
                    }
                    if ((failureCounts[key] ?: 0) >= MAX_FAILURES_PER_TILE) {
                        order++
                        continue
                    }
                    if (readyTileAccuracy[key] == true) {
                        order++
                        continue
                    }
                    val existing = pendingQueue[key]
                    if (existing != null) {
                        if (priority < existing.priority || (priority == existing.priority && order < existing.order)) {
                            if (priority < PRIORITY_BACKGROUND_BATCH) {
                                existing.diskChecked = false
                            }
                            existing.priority = priority
                            existing.order = order
                            existing.isRefinement = false
                        }
                        existing.onChanged = onChanged
                    } else {
                        pendingQueue[key] = PendingTask(
                            key = key,
                            path = req.path,
                            bucketUs = req.bucketUs,
                            priority = priority,
                            order = order,
                            onChanged = onChanged,
                            isRefinement = false
                        )
                    }
                    order++
                }
            }

            enqueueBand(visibleRequests, PRIORITY_VISIBLE)
            enqueueBand(playheadNearRequests, PRIORITY_PLAYHEAD_NEAR)
            enqueueBand(backgroundBatchRequests, PRIORITY_BACKGROUND_BATCH)

            // Guard against unbounded queue growth across repeated project switches
            if (pendingQueue.size > MAX_PENDING_QUEUE_SIZE) {
                val pruneIter = pendingQueue.entries.iterator()
                while (pendingQueue.size > MAX_PENDING_QUEUE_SIZE && pruneIter.hasNext()) {
                    val entry = pruneIter.next()
                    if (entry.value.priority >= PRIORITY_BACKGROUND_BATCH && !foregroundKeys.contains(entry.key)) {
                        pruneIter.remove()
                    }
                }
            }

            ensureWorkersLocked()
        }
        checkGeneratingState()
    }

    /**
     * Enqueues prioritized visible + prefetch tiles (retained for TrimUi & callers).
     */
    fun requestTiles(
        requests: List<TileRequest>,
        visibleCount: Int = HIGH_PRIORITY_VISIBLE_COUNT,
        onChanged: () -> Unit
    ) {
        if (requests.isEmpty()) {
            activeVisibleKeys = emptySet()
            cancelStaleRequests(emptySet())
            return
        }

        val currentProfile = profile
        val batchLimit = currentProfile.maxBatchRequests.coerceIn(16, MAX_BATCH_REQUESTS_CEILING)
        val effectiveVisibleCount = visibleCount.coerceIn(1, batchLimit)

        val uniqueRequests = ArrayList<TileRequest>(minOf(requests.size, batchLimit))
        val reqKeys = HashSet<String>(minOf(requests.size, batchLimit) * 2)
        val visibleKeys = HashSet<String>(effectiveVisibleCount * 2)

        for (req in requests) {
            if (req.path.isEmpty()) continue
            val key = req.key
            if (!reqKeys.add(key)) continue
            if (uniqueRequests.size < effectiveVisibleCount) {
                visibleKeys.add(key)
            }
            uniqueRequests.add(req)
            if (uniqueRequests.size >= batchLimit) break
        }
        activeVisibleKeys = visibleKeys

        synchronized(queueLock) {
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.priority < PRIORITY_BACKGROUND_BATCH && !reqKeys.contains(entry.key)) {
                    iter.remove()
                }
            }

            var orderCounter = 0
            for (req in uniqueRequests) {
                val key = req.key
                if (activeKeys.contains(key)) {
                    orderCounter++
                    continue
                }
                if ((failureCounts[key] ?: 0) >= MAX_FAILURES_PER_TILE) {
                    orderCounter++
                    continue
                }

                val isVisibleBand = orderCounter < effectiveVisibleCount
                val existingAccurate = readyTileAccuracy[key]
                if (existingAccurate == true) {
                    orderCounter++
                    continue
                }

                val priority = if (isVisibleBand) PRIORITY_VISIBLE else PRIORITY_PLAYHEAD_NEAR
                val existing = pendingQueue[key]
                if (existing != null) {
                    if (priority < existing.priority || (priority == existing.priority && orderCounter < existing.order)) {
                        existing.priority = priority
                        existing.order = orderCounter
                        existing.isRefinement = false
                    }
                    existing.onChanged = onChanged
                } else {
                    pendingQueue[key] = PendingTask(
                        key = key,
                        path = req.path,
                        bucketUs = req.bucketUs,
                        priority = priority,
                        order = orderCounter,
                        onChanged = onChanged,
                        isRefinement = false
                    )
                }
                orderCounter++
            }
            ensureWorkersLocked()
        }
        checkGeneratingState()
    }

    /**
     * Non-destructive supplemental tile request for secondary filmstrips (such as Trim Bottom Sheet):
     * - Reuses already-cached RAM/disk thumbnails with zero duplicate generation.
     * - Enqueues ONLY genuinely missing canonical tiles (already prioritized by caller).
     * - NEVER overwrites `activeVisibleKeys` or cancels Main Clip Layer's pending queue.
     */
    fun requestSupplementTiles(
        requests: List<TileRequest>,
        onChanged: () -> Unit
    ) {
        if (requests.isEmpty() || poolCleared) return
        val existingActivePaths = activeProjectPaths
        var needsActiveMerge = false
        for (req in requests) {
            if (req.path.isNotEmpty() && !existingActivePaths.contains(req.path)) {
                needsActiveMerge = true
                break
            }
        }
        if (needsActiveMerge) {
            val merged = HashSet<String>(existingActivePaths.size + requests.size)
            merged.addAll(existingActivePaths)
            for (req in requests) {
                if (req.path.isNotEmpty()) merged.add(req.path)
            }
            activeProjectPaths = merged
        }
        var anyQueued = false
        synchronized(queueLock) {
            var orderCounter = 0
            for (req in requests) {
                if (req.path.isEmpty()) continue
                val key = req.key
                if (readyTileAccuracy[key] == true || activeKeys.contains(key)) {
                    orderCounter++
                    continue
                }
                if ((failureCounts[key] ?: 0) >= MAX_FAILURES_PER_TILE) {
                    orderCounter++
                    continue
                }
                val existing = pendingQueue[key]
                if (existing != null) {
                    if (PRIORITY_VISIBLE < existing.priority ||
                        (PRIORITY_VISIBLE == existing.priority && orderCounter < existing.order)
                    ) {
                        existing.diskChecked = false
                        existing.priority = PRIORITY_VISIBLE
                        existing.order = orderCounter
                        existing.isRefinement = false
                    }
                    existing.onChanged = onChanged
                } else {
                    pendingQueue[key] = PendingTask(
                        key = key,
                        path = req.path,
                        bucketUs = req.bucketUs,
                        priority = PRIORITY_VISIBLE,
                        order = orderCounter,
                        onChanged = onChanged,
                        isRefinement = false
                    )
                }
                anyQueued = true
                orderCounter++
            }
            if (anyQueued) {
                ensureWorkersLocked()
            }
        }
        if (anyQueued) {
            checkGeneratingState()
        }
    }

    /**
     * Maps legacy anchor prewarm requests directly onto the canonical 10-second segment cadence
     * so no duplicate non-10s frames are ever generated.
     */
    fun prewarmClipAnchors(clips: List<ClipAnchorSpec>, onChanged: () -> Unit) {
        if (clips.isEmpty()) return
        val specs = ArrayList<ClipSegmentSpec>(clips.size)
        for (c in clips) {
            val durUs = (c.sourceOutUs - c.sourceInUs).coerceAtLeast(1L)
            specs.add(
                ClipSegmentSpec(
                    path = c.path,
                    durationUs = durUs,
                    sourceInUs = c.sourceInUs,
                    sourceOutUs = c.sourceOutUs,
                    isStill = isStaticImagePath(c.path)
                )
            )
        }
        scheduleImportBatchGeneration(specs, priorityPlayheadUs = 0L, onChanged = onChanged)
    }

    /**
     * Demotes off-screen foreground tasks to background batch (preserving full-clip generation)
     * or clears stale foreground tasks when no visible keys are active.
     */
    fun cancelStaleRequests(activeVisibleKeys: Set<String>) {
        synchronized(queueLock) {
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val task = entry.value
                if (task.priority < PRIORITY_BACKGROUND_BATCH && !activeVisibleKeys.contains(entry.key)) {
                    if (activeVisibleKeys.isEmpty() || (diskIndexReady && isKnownOnDisk(task.path, task.bucketUs))) {
                        iter.remove()
                    } else {
                        task.priority = PRIORITY_BACKGROUND_BATCH
                    }
                }
            }
        }
        checkGeneratingState()
    }

    /**
     * Purges queued tasks belonging to clips that are no longer part of the active project
     * (e.g., when switching drafts or creating a new project), preventing wasted decodes.
     */
    fun prunePendingForPathsNotIn(activePaths: Set<String>) {
        activeProjectPaths = HashSet(activePaths)
        synchronized(queueLock) {
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                if (!activePaths.contains(iter.next().value.path)) {
                    iter.remove()
                }
            }
        }
        checkGeneratingState()
    }

    internal fun pendingTaskCountForTest(): Int = synchronized(queueLock) { pendingQueue.size }

    internal fun pendingPriorityForTest(path: String, bucketUs: Long): Int? {
        val key = tileKey(path, canonicalExactUs(path, bucketUs))
        return synchronized(queueLock) { pendingQueue[key]?.priority }
    }

    internal fun ramEntryCountForTest(): Int = synchronized(cacheLock) { memLru.size }

    internal fun markKnownOnDiskForTest(path: String, bucketUs: Long) {
        val canonicalUs = canonicalExactUs(path, bucketUs)
        diskIndexReady = true
        knownDiskTileKeys.add(clipTimestampIndexKey(clipIdentity(path), canonicalUs))
    }

    /**
     * Clears all in-memory and queued states and releases open MediaMetadataRetriever instances.
     */
    fun clearMemory() {
        poolCleared = true
        cancelIdleRelease()
        synchronized(notifyLock) {
            pendingNotifyJob?.cancel()
            pendingNotifyJob = null
        }
        synchronized(revealAnimLock) {
            revealAnimJob?.cancel()
            revealAnimJob = null
        }
        synchronized(queueLock) {
            pendingQueue.clear()
            activeKeys.clear()
            diskWorkerJob?.cancel()
            diskWorkerJob = null
            resumptionWatcherJob?.cancel()
            resumptionWatcherJob = null
            for (i in decodeWorkerJobs.indices) {
                decodeWorkerJobs[i]?.cancel()
                decodeWorkerJobs[i] = null
            }
        }
        synchronized(diskWriteLock) {
            for (item in diskWriteQueue) {
                if (item.recycleAfterWrite && !item.bitmap.isRecycled) {
                    try { item.bitmap.recycle() } catch (_: Throwable) {}
                }
            }
            diskWriteQueue.clear()
            diskWriterJob?.cancel()
            diskWriterJob = null
        }
        failureCounts.clear()
        latencyTracker.clear()
        fileFingerprintCache.clear()
        val toRelease = ArrayList<MediaMetadataRetriever>()
        synchronized(retrieverPoolLock) {
            for (slot in retrieverPool) {
                toRelease.add(slot.retriever)
            }
            retrieverPool.clear()
        }
        for (r in toRelease) {
            try { r.release() } catch (_: Throwable) {}
        }
        synchronized(cacheLock) {
            memLru.clear()
            readyTileAccuracy.clear()
            readyByPath = emptyMap()
            totalMemBytes = 0L
        }
        MemoryPressureCoordinator.unregister(this)
        if (activeInstance === this) {
            activeInstance = null
        }
        poolCleared = false
        checkGeneratingState()
    }

    /**
     * Graduated [MemoryTrimParticipant] handler that shrinks only the in-memory LRU cache
     * (`SOFT` -> 60%, `AGGRESSIVE` -> 25%, `EMERGENCY` -> 0 entries) while strictly preserving
     * the persisted WebP disk cache.
     */
    override fun onMemoryPressure(level: MemoryPressureLevel) {
        val targetEntries = when (level) {
            MemoryPressureLevel.SOFT -> (maxMemEntries * 0.60f).toInt().coerceAtLeast(1)
            MemoryPressureLevel.AGGRESSIVE -> (maxMemEntries * 0.25f).toInt().coerceAtLeast(1)
            MemoryPressureLevel.EMERGENCY -> 0
        }
        trimMemory(targetEntries)
    }

    /**
     * Dynamically shrinks in-memory filmstrip bitmap cache under low-RAM or thermal pressure
     * while protecting currently visible on-screen tiles from premature eviction.
     */
    fun trimMemory(maxKeepEntries: Int) {
        val target = maxKeepEntries.coerceAtLeast(0)
        releaseUnusedRetrievers()
        synchronized(cacheLock) {
            if (memLru.size <= target) return
            if (target == 0) {
                memLru.clear()
                readyTileAccuracy.clear()
                readyByPath = emptyMap()
                totalMemBytes = 0L
                return
            }
            val protectedKeys = activeVisibleKeys
            val activePaths = activeProjectPaths
            while (memLru.size > target) {
                var victimKey: String? = null
                var victimSize = 0L
                // Tier 1: evict tiles from inactive/removed clips first
                for (entry in memLru.entries) {
                    if (!protectedKeys.contains(entry.key) && !activePaths.contains(entry.value.path)) {
                        victimKey = entry.key
                        victimSize = entry.value.byteSize
                        break
                    }
                }
                // Tier 2: evict oldest non-visible tiles
                if (victimKey == null) {
                    for (entry in memLru.entries) {
                        if (!protectedKeys.contains(entry.key)) {
                            victimKey = entry.key
                            victimSize = entry.value.byteSize
                            break
                        }
                    }
                }
                if (victimKey == null) {
                    val oldest = memLru.entries.firstOrNull() ?: break
                    victimKey = oldest.key
                    victimSize = oldest.value.byteSize
                }
                memLru.remove(victimKey)
                readyTileAccuracy.remove(victimKey)
                totalMemBytes = (totalMemBytes - victimSize).coerceAtLeast(0L)
            }
            readyByPath = rebuildPathIndexLocked()
        }
    }

    /**
     * Clears all disk cache files and per-clip cache folders.
     */
    fun clearDiskCache() {
        knownDiskRelPaths.clear()
        knownDiskTileKeys.clear()
        try {
            diskDir.listFiles()?.forEach { entry ->
                try {
                    if (entry.isDirectory) {
                        entry.listFiles()?.forEach { f -> try { f.delete() } catch (_: Throwable) {} }
                    }
                    entry.delete()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun ensureResumptionWatcherLocked() {
        if (poolCleared) return
        if (resumptionWatcherJob?.isActive == true) return
        resumptionWatcherJob = scope.launch(Dispatchers.Default) { runResumptionWatcher() }
    }

    /**
     * Lightweight auto-resume watcher that guarantees queued 10-second batch thumbnails NEVER
     * remain stranded after temporary `BackgroundWorkGate` first-frame latches, 250ms scroll/scrub
     * settle cooldowns, or playback pauses. Exits with zero overhead as soon as all work is active
     * or drained.
     */
    private suspend fun runResumptionWatcher() {
        try {
            while (!poolCleared) {
                coroutineContext.ensureActive()
                val hasPendingDecode = synchronized(queueLock) { pendingQueue.isNotEmpty() }
                val hasPendingDiskWrite = synchronized(diskWriteLock) { diskWriteQueue.isNotEmpty() }
                if (!hasPendingDecode && !hasPendingDiskWrite) {
                    return
                }

                val mode = currentThrottleMode()
                val deferred = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()

                if (hasPendingDecode && mode != ThrottleMode.DISK_ONLY) {
                    val hasBgTasks: Boolean
                    val canRunAny: Boolean
                    synchronized(queueLock) {
                        hasBgTasks = pendingQueue.values.any { it.priority >= PRIORITY_BACKGROUND_BATCH }
                        canRunAny = mode == ThrottleMode.FULL ||
                            pendingQueue.values.any { it.priority < PRIORITY_BACKGROUND_BATCH }
                        if (canRunAny && pendingQueue.isNotEmpty()) {
                            ensureWorkersLocked()
                        }
                    }
                    if (mode == ThrottleMode.FULL && (!hasPendingDiskWrite || !deferred)) {
                        // All decode tiers unblocked; check disk writer too before exiting watcher
                        if (hasPendingDiskWrite && !deferred) {
                            synchronized(diskWriteLock) {
                                if (diskWriteQueue.isNotEmpty() && (diskWriterJob == null || diskWriterJob?.isActive != true)) {
                                    diskWriterJob = scope.launch(Dispatchers.IO) { runDiskWriter() }
                                }
                            }
                        }
                        return
                    }
                    if (!hasBgTasks && !hasPendingDiskWrite) {
                        return
                    }
                }

                if (hasPendingDiskWrite && mode != ThrottleMode.DISK_ONLY && !deferred) {
                    synchronized(diskWriteLock) {
                        if (diskWriteQueue.isNotEmpty() && (diskWriterJob == null || diskWriterJob?.isActive != true)) {
                            diskWriterJob = scope.launch(Dispatchers.IO) { runDiskWriter() }
                        }
                    }
                    if (!hasPendingDecode) {
                        return
                    }
                }

                val waitMs = if (pauseReasons.isNotEmpty() || com.flowcut.app.shared.BackgroundWorkGate.isAppBackgrounded()) {
                    RESUMPTION_WATCH_PAUSED_MS
                } else {
                    RESUMPTION_WATCH_ACTIVE_MS
                }
                delay(waitMs)
            }
        } finally {
            synchronized(queueLock) {
                if (resumptionWatcherJob === coroutineContext[Job]) {
                    resumptionWatcherJob = null
                }
            }
        }
    }

    private fun ensureWorkersLocked() {
        if (poolCleared || pendingQueue.isEmpty()) return

        var hasUncheckedDiskCandidate = false
        var hasBackgroundBatchTask = false
        for (task in pendingQueue.values) {
            if (task.priority >= PRIORITY_BACKGROUND_BATCH) {
                hasBackgroundBatchTask = true
            }
            if (!task.diskChecked &&
                (!diskIndexReady || isKnownOnDisk(task.path, task.bucketUs))
            ) {
                hasUncheckedDiskCandidate = true
            }
            if (hasUncheckedDiskCandidate && hasBackgroundBatchTask) break
        }
        if (hasUncheckedDiskCandidate && (diskWorkerJob == null || diskWorkerJob?.isActive != true)) {
            diskWorkerJob = scope.launch(Dispatchers.IO) { runDiskWorker() }
        }

        val mode = currentThrottleMode()
        val desiredWorkers = when (mode) {
            ThrottleMode.DISK_ONLY -> 0
            ThrottleMode.SINGLE_LANE, ThrottleMode.LOW_PRIORITY -> 1
            ThrottleMode.FULL -> minOf(profile.maxDecodeWorkers, defaultMaxDecodeWorkers)
                .coerceIn(1, MAX_DECODE_WORKERS)
        }
        for (i in 0 until desiredWorkers) {
            if (decodeWorkerJobs[i] == null || decodeWorkerJobs[i]?.isActive != true) {
                val workerIdx = i
                decodeWorkerJobs[i] = scope.launch(Dispatchers.IO) { runDecodeWorker(workerIdx) }
            }
        }
        // If decode work is currently gated (e.g. 250ms settle cooldown, first-frame latch, or playback
        // skipping background batch tiles), arm the watcher so workers wake automatically once settled.
        if (desiredWorkers == 0 || (mode != ThrottleMode.FULL && hasBackgroundBatchTask)) {
            ensureResumptionWatcherLocked()
        }
    }

    /**
     * Fast Disk-Cache Lane: serves cached accurate WebP tiles (<1ms into RGB_565) continuously
     * across both visible viewport slots AND full-clip background hydration without ever acquiring
     * a HW video decoder. Foreground slots always preempt background hydration and run with zero
     * delay; background hydration cooperatively yields so scrolling & playback remain silky smooth.
     */
    private suspend fun runDiskWorker() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {}

        while (!poolCleared) {
            coroutineContext.ensureActive()
            val candidate: PendingTask = synchronized(queueLock) {
                var best: PendingTask? = null
                for (task in pendingQueue.values) {
                    if (task.diskChecked) continue
                    if (best == null || compareTasks(task, best) < 0) {
                        best = task
                    }
                }
                if (best == null) {
                    diskWorkerJob = null
                    return
                }
                best.diskChecked = true
                best
            }

            if (diskIndexReady && !isKnownOnDisk(candidate.path, candidate.bucketUs)) {
                continue
            }

            val clipId = clipIdentity(candidate.path)
            val fp = fileFingerprintFor(candidate.path)
            val relPath = diskRelativePath(clipId, candidate.bucketUs, fp)
            if (diskIndexReady && !knownDiskRelPaths.contains(relPath)) {
                continue
            }

            val diskFile = File(diskDir, relPath)
            if (!diskFile.exists() || diskFile.length() <= 0L) {
                knownDiskRelPaths.remove(relPath)
                knownDiskTileKeys.remove(clipTimestampIndexKey(clipId, candidate.bucketUs))
                continue
            }

            val isBackgroundHydration = candidate.priority >= PRIORITY_BACKGROUND_BATCH &&
                !activeVisibleKeys.contains(candidate.key)
            // If RAM is already completely filled with active project clips (e.g., ultra-long multi-clip
            // timeline), skip pre-hydrating distant off-screen disk tiles to avoid evicting active tiles;
            // they remain safely on disk and load in <1ms when scrolled near the viewport.
            if (isBackgroundHydration && !hasRamHeadroomForBackground(candidate.path)) {
                synchronized(queueLock) {
                    pendingQueue.remove(candidate.key)
                }
                checkGeneratingState()
                continue
            }

            val claimed = synchronized(queueLock) {
                if (pendingQueue.remove(candidate.key) != null) {
                    activeKeys.add(candidate.key)
                    true
                } else {
                    false
                }
            }
            if (!claimed) continue

            try {
                val cachedBmp = decodeDiskCacheBitmap(diskFile)
                if (cachedBmp != null) {
                    failureCounts.remove(candidate.key)
                    val byteSize = cachedBmp.allocationByteCount.toLong().coerceAtLeast(1024L)
                    val isCurrentlyVisible = activeVisibleKeys.contains(candidate.key)
                    val isForeground = candidate.priority < PRIORITY_BACKGROUND_BATCH || isCurrentlyVisible
                    if (isForeground) {
                        publish(
                            key = candidate.key,
                            path = candidate.path,
                            bucketUs = candidate.bucketUs,
                            img = cachedBmp.asImageBitmap(),
                            byteSize = byteSize,
                            isAccurate = true,
                            immediateVisible = !isCurrentlyVisible
                        )
                        notifyChangeThrottled(candidate.onChanged, triggerRevealAnim = isCurrentlyVisible)
                    } else {
                        val stored = publishIfHeadroomAvailable(
                            key = candidate.key,
                            path = candidate.path,
                            bucketUs = candidate.bucketUs,
                            img = cachedBmp.asImageBitmap(),
                            byteSize = byteSize,
                            isAccurate = true,
                            immediateVisible = true
                        )
                        if (stored) {
                            notifyChangeThrottled(candidate.onChanged, triggerRevealAnim = false)
                        } else if (!cachedBmp.isRecycled) {
                            try { cachedBmp.recycle() } catch (_: Throwable) {}
                        }
                    }
                } else {
                    knownDiskRelPaths.remove(relPath)
                    knownDiskTileKeys.remove(clipTimestampIndexKey(clipId, candidate.bucketUs))
                    try { diskFile.delete() } catch (_: Throwable) {}
                    synchronized(queueLock) {
                        if (!poolCleared && !readyTileAccuracy.containsKey(candidate.key)) {
                            pendingQueue[candidate.key] = candidate
                            ensureWorkersLocked()
                        }
                    }
                }
            } catch (_: CancellationException) {
                throw CancellationException()
            } catch (_: Throwable) {
                // Ignore transient disk read error
            } finally {
                synchronized(queueLock) {
                    activeKeys.remove(candidate.key)
                }
                checkGeneratingState()
            }

            if (isBackgroundHydration) {
                val deferred = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()
                val adaptiveYieldMs = com.flowcut.app.ui.timeline.TimelineAdaptivePolicy.diskWorkerInteractiveYieldMs(
                    tier = profile.tier,
                    governorLevel = com.flowcut.app.engine.perf.QualityGovernor.latestLevel,
                    isHeavyWorkDeferred = deferred
                )
                val yieldMs = if (adaptiveYieldMs > 0L) {
                    adaptiveYieldMs
                } else if (currentThrottleMode() == ThrottleMode.FULL) {
                    2L
                } else {
                    12L
                }
                delay(yieldMs)
            }
        }
    }

    /**
     * Hardware-Adaptive Decode Worker with Batch Pacing & Pooled Retriever Reuse:
     * - Exits cleanly with zero polling wakeups in `DISK_ONLY` (fling / export / low-end playback / paused).
     * - Worker 0 runs in `FULL`, `SINGLE_LANE`, and `LOW_PRIORITY` (at `THREAD_PRIORITY_LOWEST` with
     *   cooperative yield during playback, serving only visible/near tiles).
     * - Workers 1..2 run ONLY in `FULL` (within `profile.maxDecodeWorkers`).
     * - Prefers forward sequential timestamps on the active clip to minimize retriever switches and
     *   backwards seeks.
     * - Off-screen `PRIORITY_BACKGROUND_BATCH` decodes persist straight to WebP disk cache and do
     *   NOT evict visible tiles or fill decoded RAM past the bounded LRU cap!
     */
    private suspend fun runDecodeWorker(workerIndex: Int) {
        var currentThreadPrio = Process.THREAD_PRIORITY_BACKGROUND
        try {
            Process.setThreadPriority(currentThreadPrio)
        } catch (_: Throwable) {}

        var lastPath: String? = null
        var lastBucketUs: Long = Long.MIN_VALUE
        var batchTilesProcessed = 0

        while (!poolCleared) {
            coroutineContext.ensureActive()

            val currentProfile = profile
            val allowedLimit = minOf(currentProfile.maxDecodeWorkers, defaultMaxDecodeWorkers)
                .coerceIn(1, MAX_DECODE_WORKERS)
            if (workerIndex >= allowedLimit) {
                synchronized(queueLock) { decodeWorkerJobs[workerIndex] = null }
                checkGeneratingState()
                return
            }

            val mode = currentThrottleMode()
            val allowedToDecode = when (mode) {
                ThrottleMode.FULL -> true
                ThrottleMode.SINGLE_LANE, ThrottleMode.LOW_PRIORITY -> workerIndex == 0
                ThrottleMode.DISK_ONLY -> false
            }

            if (!allowedToDecode) {
                if (mode == ThrottleMode.DISK_ONLY && workerIndex == 0) {
                    scheduleIdleRelease(customDelayMs = 400L)
                }
                synchronized(queueLock) {
                    decodeWorkerJobs[workerIndex] = null
                    if (pendingQueue.isNotEmpty()) {
                        ensureResumptionWatcherLocked()
                    }
                }
                checkGeneratingState()
                return
            }

            val desiredPrio = if (mode == ThrottleMode.SINGLE_LANE || mode == ThrottleMode.LOW_PRIORITY) {
                Process.THREAD_PRIORITY_LOWEST
            } else {
                Process.THREAD_PRIORITY_BACKGROUND
            }
            if (desiredPrio != currentThreadPrio) {
                currentThreadPrio = desiredPrio
                try { Process.setThreadPriority(desiredPrio) } catch (_: Throwable) {}
            }

            val warmPath = if (lastPath == null) findWarmIdleRetrieverPath() else null

            val task: PendingTask? = synchronized(queueLock) {
                val diskWorkerActive = diskWorkerJob?.isActive == true
                var bestPriority = Int.MAX_VALUE
                for (candidate in pendingQueue.values) {
                    if ((mode == ThrottleMode.SINGLE_LANE || mode == ThrottleMode.LOW_PRIORITY) &&
                        candidate.priority >= PRIORITY_BACKGROUND_BATCH
                    ) {
                        continue
                    }
                    if (diskWorkerActive &&
                        !candidate.diskChecked &&
                        diskIndexReady &&
                        isKnownOnDisk(candidate.path, candidate.bucketUs)
                    ) {
                        continue
                    }
                    if (candidate.priority < bestPriority) {
                        bestPriority = candidate.priority
                    }
                }
                if (bestPriority == Int.MAX_VALUE) {
                    if (diskWorkerActive && pendingQueue.values.any { !it.diskChecked }) {
                        null
                    } else {
                        decodeWorkerJobs[workerIndex] = null
                        if (pendingQueue.isNotEmpty()) {
                            ensureResumptionWatcherLocked()
                        }
                        return
                    }
                } else {
                    var best: PendingTask? = null
                    var bestIsSameClipForward = false
                    var bestIsSameClip = false
                    var bestIsWarmClip = false
                    for (candidate in pendingQueue.values) {
                        if (candidate.priority != bestPriority) continue
                        if (diskWorkerActive &&
                            !candidate.diskChecked &&
                            diskIndexReady &&
                            isKnownOnDisk(candidate.path, candidate.bucketUs)
                        ) {
                            continue
                        }
                        val sameClip = (lastPath != null && candidate.path == lastPath)
                        val forward = sameClip && candidate.bucketUs >= lastBucketUs
                        val isWarm = (warmPath != null && candidate.path == warmPath)

                        val better = when {
                            best == null -> true
                            // For visible tiles, preserve playhead-nearest order first, breaking ties by warm clip
                            bestPriority == PRIORITY_VISIBLE -> candidate.order < best.order
                            forward && !bestIsSameClipForward -> true
                            !forward && bestIsSameClipForward -> false
                            forward && bestIsSameClipForward -> candidate.bucketUs < best.bucketUs
                            sameClip && !bestIsSameClip -> true
                            !sameClip && bestIsSameClip -> false
                            sameClip && bestIsSameClip -> candidate.bucketUs < best.bucketUs
                            isWarm && !bestIsWarmClip -> true
                            !isWarm && bestIsWarmClip -> false
                            else -> candidate.order < best.order
                        }
                        if (better) {
                            best = candidate
                            bestIsSameClipForward = forward
                            bestIsSameClip = sameClip
                            bestIsWarmClip = isWarm
                        }
                    }
                    val chosen = best ?: run {
                        decodeWorkerJobs[workerIndex] = null
                        return
                    }
                    pendingQueue.remove(chosen.key)
                    activeKeys.add(chosen.key)
                    chosen
                }
            }
            if (task == null) {
                delay(DISK_LANE_HANDOFF_MS)
                continue
            }

            try {
                val existingAccurate = readyTileAccuracy[task.key]
                if (existingAccurate == true) {
                    continue
                }
                val clipId = clipIdentity(task.path)
                val fp = fileFingerprintFor(task.path)
                val relPath = diskRelativePath(clipId, task.bucketUs, fp)

                // Off-screen background batch: if already cached on disk for current source fingerprint,
                // hydrate straight from the compact WebP file into RAM (zero HW video decoding!) when
                // RAM headroom is available, so the entire clip stays loaded across scroll/playhead moves.
                if (task.priority == PRIORITY_BACKGROUND_BATCH) {
                    val diskFile = File(diskDir, relPath)
                    if (diskFile.exists() && diskFile.length() > 0L) {
                        knownDiskRelPaths.add(relPath)
                        knownDiskTileKeys.add(clipTimestampIndexKey(clipId, task.bucketUs))
                        if (hasRamHeadroomForBackground(task.path) || activeVisibleKeys.contains(task.key)) {
                            val cachedBmp = decodeDiskCacheBitmap(diskFile)
                            if (cachedBmp != null) {
                                val byteSize = cachedBmp.allocationByteCount.toLong().coerceAtLeast(1024L)
                                val isVis = activeVisibleKeys.contains(task.key)
                                val stored = if (isVis) {
                                    publish(
                                        key = task.key,
                                        path = task.path,
                                        bucketUs = task.bucketUs,
                                        img = cachedBmp.asImageBitmap(),
                                        byteSize = byteSize,
                                        isAccurate = true,
                                        immediateVisible = false
                                    )
                                    true
                                } else {
                                    publishIfHeadroomAvailable(
                                        key = task.key,
                                        path = task.path,
                                        bucketUs = task.bucketUs,
                                        img = cachedBmp.asImageBitmap(),
                                        byteSize = byteSize,
                                        isAccurate = true,
                                        immediateVisible = true
                                    )
                                }
                                if (stored) {
                                    notifyChangeThrottled(task.onChanged, triggerRevealAnim = isVis)
                                } else if (!cachedBmp.isRecycled) {
                                    try { cachedBmp.recycle() } catch (_: Throwable) {}
                                }
                            }
                        }
                        continue
                    }
                }

                // Wave 3: When Native C++ FFmpeg media tools are active, coalesce up to 8 queued
                // tiles from the same video clip into ONE single-demuxer C++ batch strip pass.
                val useNativeStrip = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                    .shouldUseNativeFfmpegMediaTools(
                        nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                        nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
                    ) && !isStaticImagePath(task.path) && File(task.path).let { it.exists() && it.isFile }

                val coalescedTasks: List<PendingTask> = if (useNativeStrip) {
                    val extras = synchronized(queueLock) {
                        val picked = ArrayList<PendingTask>(7)
                        for (candidate in pendingQueue.values) {
                            if (picked.size >= 7) break
                            if (candidate.path != task.path) continue
                            if (readyTileAccuracy[candidate.key] == true) continue
                            if ((mode == ThrottleMode.SINGLE_LANE || mode == ThrottleMode.LOW_PRIORITY) &&
                                candidate.priority >= PRIORITY_BACKGROUND_BATCH
                            ) {
                                continue
                            }
                            picked.add(candidate)
                        }
                        for (c in picked) {
                            pendingQueue.remove(c.key)
                            activeKeys.add(c.key)
                        }
                        picked
                    }
                    if (extras.isNotEmpty()) {
                        (listOf(task) + extras).sortedBy { it.bucketUs }
                    } else {
                        emptyList()
                    }
                } else {
                    emptyList()
                }

                if (coalescedTasks.isNotEmpty()) {
                    try {
                        val maxDim = maxOf(currentProfile.tileWidthPx, currentProfile.tileHeightPx).coerceAtMost(384)
                        val fastKeyframe = !latencyTracker.shouldUseAccurateSeek(task.path, currentProfile)
                        val timestamps = LongArray(coalescedTasks.size) { coalescedTasks[it].bucketUs.coerceAtLeast(0L) }
                        val cancelToken = com.flowcut.app.engine.nativeengine.NativeEngineBridge.nextThumbnailStripCancelToken()
                        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                            if (cause is CancellationException) {
                                com.flowcut.app.engine.nativeengine.NativeEngineBridge.cancelThumbnailStrip(cancelToken)
                            }
                        }
                        val bitmaps = try {
                            com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailStrip(
                                filePath = task.path,
                                timestampsUs = timestamps,
                                maxEdgePx = maxDim,
                                fastKeyframe = fastKeyframe,
                                preferredConfig = Bitmap.Config.RGB_565,
                                cancelToken = cancelToken
                            )
                        } finally {
                            cancelHandle?.dispose()
                        }

                        var anyDecoded = false
                        for (i in coalescedTasks.indices) {
                            val item = coalescedTasks[i]
                            val rawBmp = bitmaps.getOrNull(i)
                            val normalized = if (rawBmp != null) {
                                normalizeVideoTileBitmap(rawBmp, maxDim, maxDim)
                            } else {
                                null
                            }
                            if (normalized != null) {
                                anyDecoded = true
                                lastPath = item.path
                                lastBucketUs = item.bucketUs
                                failureCounts.remove(item.key)
                                val isAcc = !fastKeyframe || item.bucketUs == 0L
                                val byteSize = normalized.allocationByteCount.toLong().coerceAtLeast(1024L)
                                val isCurrentlyVisible = activeVisibleKeys.contains(item.key)
                                val isCurrentlyForeground = item.priority < PRIORITY_BACKGROUND_BATCH || isCurrentlyVisible
                                val canPersist = shouldPersistToDisk(isAcc, currentProfile.allowAccurateRefinement) ||
                                    latencyTracker.isCoolingDown(item.path)

                                if (!isCurrentlyForeground) {
                                    val storedInRam = publishIfHeadroomAvailable(
                                        key = item.key,
                                        path = item.path,
                                        bucketUs = item.bucketUs,
                                        img = normalized.asImageBitmap(),
                                        byteSize = byteSize,
                                        isAccurate = isAcc,
                                        immediateVisible = true
                                    )
                                    if (canPersist) {
                                        persistTileToDisk(
                                            key = item.key,
                                            clipId = clipId,
                                            bucketUs = item.bucketUs,
                                            fingerprint = fp,
                                            bmp = normalized,
                                            quality = currentProfile.webpQuality
                                        )
                                    }
                                    if (!storedInRam && activeVisibleKeys.contains(item.key)) {
                                        publish(
                                            key = item.key,
                                            path = item.path,
                                            bucketUs = item.bucketUs,
                                            img = normalized.asImageBitmap(),
                                            byteSize = byteSize,
                                            isAccurate = isAcc,
                                            immediateVisible = false
                                        )
                                        notifyChangeThrottled(item.onChanged, triggerRevealAnim = true)
                                    } else if (storedInRam) {
                                        notifyChangeThrottled(item.onChanged, triggerRevealAnim = false)
                                    } else if (!normalized.isRecycled) {
                                        try { normalized.recycle() } catch (_: Throwable) {}
                                    }
                                } else {
                                    publish(
                                        key = item.key,
                                        path = item.path,
                                        bucketUs = item.bucketUs,
                                        img = normalized.asImageBitmap(),
                                        byteSize = byteSize,
                                        isAccurate = isAcc,
                                        immediateVisible = !isCurrentlyVisible
                                    )
                                    notifyChangeThrottled(item.onChanged, triggerRevealAnim = isCurrentlyVisible)
                                    if (canPersist) {
                                        enqueueDiskWrite(
                                            key = item.key,
                                            clipId = clipId,
                                            bucketUs = item.bucketUs,
                                            fingerprint = fp,
                                            bmp = normalized,
                                            quality = currentProfile.webpQuality,
                                            recycleAfterWrite = false
                                        )
                                    }
                                }
                                batchTilesProcessed++
                            } else {
                                // Fallback for any unpopulated slot: single-tile decode (which also falls back cleanly)
                                val itemRel = diskRelativePath(clipId, item.bucketUs, fp)
                                val single = decodeTileBitmap(
                                    path = item.path,
                                    bucketUs = item.bucketUs,
                                    key = item.key,
                                    relPath = itemRel,
                                    preferAccurate = true,
                                    currentProfile = currentProfile
                                )
                                if (single != null) {
                                    anyDecoded = true
                                    lastPath = item.path
                                    lastBucketUs = item.bucketUs
                                    failureCounts.remove(item.key)
                                    val sb = single.bitmap
                                    val sBytes = sb.allocationByteCount.toLong().coerceAtLeast(1024L)
                                    val isVis = activeVisibleKeys.contains(item.key)
                                    publish(
                                        key = item.key,
                                        path = item.path,
                                        bucketUs = item.bucketUs,
                                        img = sb.asImageBitmap(),
                                        byteSize = sBytes,
                                        isAccurate = single.isAccurate,
                                        immediateVisible = !isVis
                                    )
                                    notifyChangeThrottled(item.onChanged, triggerRevealAnim = isVis)
                                    batchTilesProcessed++
                                } else if (!poolCleared) {
                                    failureCounts[item.key] = (failureCounts[item.key] ?: 0) + 1
                                }
                            }
                        }
                        if (anyDecoded) {
                            continue
                        }
                    } finally {
                        synchronized(queueLock) {
                            for (c in coalescedTasks) {
                                if (c.key != task.key) {
                                    activeKeys.remove(c.key)
                                }
                            }
                        }
                    }
                }

                // Always decode accurate timestamps for 10-second segments (zero duplicate/wrong frames!)
                val decoded = decodeTileBitmap(
                    path = task.path,
                    bucketUs = task.bucketUs,
                    key = task.key,
                    relPath = relPath,
                    preferAccurate = true,
                    currentProfile = currentProfile
                )
                if (decoded != null) {
                    lastPath = task.path
                    lastBucketUs = task.bucketUs
                    failureCounts.remove(task.key)
                    val bitmap = decoded.bitmap
                    val byteSize = bitmap.allocationByteCount.toLong().coerceAtLeast(1024L)
                    // Check visibility AT COMPLETION TIME so background batch tiles that scrolled
                    // into view while decoding are published to RAM and revealed immediately.
                    val isCurrentlyVisible = activeVisibleKeys.contains(task.key)
                    val isCurrentlyForeground = task.priority < PRIORITY_BACKGROUND_BATCH || isCurrentlyVisible
                    val canPersist = shouldPersistToDisk(decoded.isAccurate, currentProfile.allowAccurateRefinement) ||
                        latencyTracker.isCoolingDown(task.path)

                    if (!isCurrentlyForeground) {
                        // Persist to WebP disk cache AND keep resident in RAM up to the tier budget
                        // (evicting inactive clips first) so thumbnails across the entire clip stay loaded.
                        val storedInRam = publishIfHeadroomAvailable(
                            key = task.key,
                            path = task.path,
                            bucketUs = task.bucketUs,
                            img = bitmap.asImageBitmap(),
                            byteSize = byteSize,
                            isAccurate = decoded.isAccurate,
                            immediateVisible = true
                        )
                        if (canPersist) {
                            persistTileToDisk(
                                key = task.key,
                                clipId = clipId,
                                bucketUs = task.bucketUs,
                                fingerprint = fp,
                                bmp = bitmap,
                                quality = currentProfile.webpQuality
                            )
                        }
                        if (!storedInRam && activeVisibleKeys.contains(task.key)) {
                            // Tile became visible during WebP disk write: publish immediately!
                            publish(
                                key = task.key,
                                path = task.path,
                                bucketUs = task.bucketUs,
                                img = bitmap.asImageBitmap(),
                                byteSize = byteSize,
                                isAccurate = decoded.isAccurate,
                                immediateVisible = false
                            )
                            notifyChangeThrottled(task.onChanged, triggerRevealAnim = true)
                        } else if (storedInRam) {
                            notifyChangeThrottled(task.onChanged, triggerRevealAnim = false)
                        } else if (!bitmap.isRecycled) {
                            try { bitmap.recycle() } catch (_: Throwable) {}
                        }
                    } else {
                        publish(
                            key = task.key,
                            path = task.path,
                            bucketUs = task.bucketUs,
                            img = bitmap.asImageBitmap(),
                            byteSize = byteSize,
                            isAccurate = decoded.isAccurate,
                            immediateVisible = !isCurrentlyVisible
                        )
                        notifyChangeThrottled(task.onChanged, triggerRevealAnim = isCurrentlyVisible)
                        if (canPersist) {
                            enqueueDiskWrite(
                                key = task.key,
                                clipId = clipId,
                                bucketUs = task.bucketUs,
                                fingerprint = fp,
                                bmp = bitmap,
                                quality = currentProfile.webpQuality,
                                recycleAfterWrite = false
                            )
                        }
                    }
                    batchTilesProcessed++
                } else if (!poolCleared) {
                    val count = (failureCounts[task.key] ?: 0) + 1
                    failureCounts[task.key] = count
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (!poolCleared) {
                    val count = (failureCounts[task.key] ?: 0) + 1
                    failureCounts[task.key] = count
                }
            } finally {
                synchronized(queueLock) {
                    activeKeys.remove(task.key)
                }
                checkGeneratingState()
            }

            // Cooperative CPU pacing: low-priority yield during playback, adaptive batch pause between off-screen batches
            val hasMore = synchronized(queueLock) { pendingQueue.isNotEmpty() }
            if (hasMore) {
                val yieldMs = when {
                    mode == ThrottleMode.LOW_PRIORITY -> currentProfile.playbackDecodeYieldMs.coerceAtLeast(32L)
                    task.priority >= PRIORITY_BACKGROUND_BATCH &&
                        batchTilesProcessed >= currentProfile.backgroundBatchSize.coerceAtLeast(2) -> {
                        batchTilesProcessed = 0
                        if (currentProfile.tier == ThumbnailTier.ULTRA_LOW || currentProfile.tier == ThumbnailTier.LOW) {
                            maxOf(currentProfile.interTileYieldMs * 2L, BATCH_PAUSE_MIN_MS)
                        } else {
                            maxOf(currentProfile.interTileYieldMs, BATCH_PAUSE_FAST_MS)
                        }
                    }
                    else -> currentProfile.interTileYieldMs
                }
                if (yieldMs > 0L) {
                    delay(yieldMs)
                }
            }
        }
    }

    private fun decodeDiskCacheBitmap(diskFile: File): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(diskFile.absolutePath, opts)
            if (bmp != null) {
                val now = System.currentTimeMillis()
                if (now - diskFile.lastModified() >= DISK_TOUCH_INTERVAL_MS) {
                    try { diskFile.setLastModified(now) } catch (_: Throwable) {}
                }
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun decodeTileBitmap(
        path: String,
        bucketUs: Long,
        key: String,
        relPath: String,
        preferAccurate: Boolean,
        currentProfile: ThumbnailProfile
    ): DecodedFrame? {
        coroutineContext.ensureActive()

        if (!diskIndexReady || knownDiskRelPaths.contains(relPath)) {
            val diskFile = File(diskDir, relPath)
            if (diskFile.exists() && diskFile.length() > 0L) {
                val cached = decodeDiskCacheBitmap(diskFile)
                if (cached != null) return DecodedFrame(cached, isAccurate = true)
            } else {
                knownDiskRelPaths.remove(relPath)
            }
        }

        val srcFile = File(path)
        if (!srcFile.exists() || !srcFile.isFile) {
            failureCounts[key] = MAX_FAILURES_PER_TILE
            return null
        }

        val maxDim = maxOf(currentProfile.tileWidthPx, currentProfile.tileHeightPx)
        if (isStaticImagePath(path)) {
            val img = decodeStaticImageTile(path, maxDim, maxDim)
            return img?.let { DecodedFrame(it, isAccurate = true) }
        }

        // Wave 3: Fast C++ FFmpeg thumbnail extractor (-ljnigraphics, bounded <= 384px, HDR/10-bit safe).
        // Zero MediaMetadataRetriever allocation when Native mode is active.
        if (com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
            )
        ) {
            coroutineContext.ensureActive()
            val targetUs = bucketUs.coerceAtLeast(0L)
            val isStartKeyframe = targetUs == 0L
            val useAccurate = !isStartKeyframe &&
                preferAccurate &&
                latencyTracker.shouldUseAccurateSeek(path, currentProfile)
            val t0Ns = System.nanoTime()
            var nativeAcc = useAccurate || isStartKeyframe
            var nativeBmp = com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmap(
                filePath = path,
                timeUs = targetUs,
                maxEdgePx = maxDim.coerceAtMost(384),
                fastKeyframe = !useAccurate,
                preferredConfig = Bitmap.Config.RGB_565
            )
            if (useAccurate) {
                val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L
                latencyTracker.recordAccurateDecode(
                    path = path,
                    elapsedMs = elapsedMs,
                    succeeded = nativeBmp != null,
                    profile = currentProfile
                )
            }
            if (nativeBmp == null && useAccurate) {
                nativeAcc = false
                nativeBmp = com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmap(
                    filePath = path,
                    timeUs = targetUs,
                    maxEdgePx = maxDim.coerceAtMost(384),
                    fastKeyframe = true,
                    preferredConfig = Bitmap.Config.RGB_565
                )
            }
            if (nativeBmp != null) {
                val normalized = normalizeVideoTileBitmap(nativeBmp, maxDim, maxDim)
                if (normalized != null) {
                    return DecodedFrame(normalized, isAccurate = nativeAcc)
                }
            }
        }

        val slot = checkoutRetrieverSlot(path)
        if (slot == null) {
            // Safe fallback for extensionless or non-standard image files imported into PIP layers
            val fallbackImg = decodeStaticImageTile(path, maxDim, maxDim)
            return fallbackImg?.let { DecodedFrame(it, isAccurate = true) }
        }
        var broken = false

        return try {
            coroutineContext.ensureActive()
            val targetUs = bucketUs.coerceAtLeast(0L)
            val isStartKeyframe = targetUs == 0L
            // Use exact frame-accurate seeks by default; adaptively fall back to fast keyframe
            // seeks on heavy/4K/HEVC clips when latencyTracker detects sustained slow decodes.
            val useAccurate = !isStartKeyframe &&
                preferAccurate &&
                latencyTracker.shouldUseAccurateSeek(path, currentProfile)
            var frameIsAccurate = false

            val rawBmp: Bitmap? = if (useAccurate) {
                val t0Ns = System.nanoTime()
                var accurateBmp = retrieveScaledRgb565Frame(
                    retriever = slot.retriever,
                    timeUs = targetUs,
                    option = MediaMetadataRetriever.OPTION_CLOSEST,
                    dstWidth = maxDim,
                    dstHeight = maxDim
                )
                // Near-EOF guard: retry slightly earlier with OPTION_CLOSEST before falling back
                if (accurateBmp == null && targetUs > 66_666L) {
                    accurateBmp = retrieveScaledRgb565Frame(
                        retriever = slot.retriever,
                        timeUs = (targetUs - 66_666L).coerceAtLeast(0L),
                        option = MediaMetadataRetriever.OPTION_CLOSEST,
                        dstWidth = maxDim,
                        dstHeight = maxDim
                    )
                }
                if (accurateBmp == null && targetUs > 150_000L) {
                    accurateBmp = retrieveScaledRgb565Frame(
                        retriever = slot.retriever,
                        timeUs = (targetUs - 150_000L).coerceAtLeast(0L),
                        option = MediaMetadataRetriever.OPTION_CLOSEST,
                        dstWidth = maxDim,
                        dstHeight = maxDim
                    )
                }
                val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L
                latencyTracker.recordAccurateDecode(
                    path = path,
                    elapsedMs = elapsedMs,
                    succeeded = accurateBmp != null,
                    profile = currentProfile
                )
                if (accurateBmp != null) {
                    frameIsAccurate = true
                    accurateBmp
                } else {
                    retrieveScaledRgb565Frame(
                        retriever = slot.retriever,
                        timeUs = targetUs,
                        option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        dstWidth = maxDim,
                        dstHeight = maxDim
                    )
                }
            } else {
                val syncBmp = retrieveScaledRgb565Frame(
                    retriever = slot.retriever,
                    timeUs = targetUs,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    dstWidth = maxDim,
                    dstHeight = maxDim
                )
                if (syncBmp != null) {
                    if (isStartKeyframe) frameIsAccurate = true
                    syncBmp
                } else {
                    val fallbackBmp = retrieveScaledRgb565Frame(
                        retriever = slot.retriever,
                        timeUs = targetUs,
                        option = MediaMetadataRetriever.OPTION_CLOSEST,
                        dstWidth = maxDim,
                        dstHeight = maxDim
                    )
                    if (fallbackBmp != null) frameIsAccurate = true
                    fallbackBmp
                }
            }

            val normalized = normalizeVideoTileBitmap(rawBmp, maxDim, maxDim)
            normalized?.let { DecodedFrame(it, isAccurate = frameIsAccurate) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            broken = true
            null
        } finally {
            returnRetrieverSlot(slot, broken = broken)
        }
    }

    /**
     * Android 11+ (API 30+) zero-copy RGB_565 scaled frame extraction using
     * `MediaMetadataRetriever.BitmapParams`, falling back cleanly on any vendor quirk.
     */
    private fun retrieveScaledRgb565Frame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        dstWidth: Int,
        dstHeight: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val params = MediaMetadataRetriever.BitmapParams().apply {
                    preferredConfig = Bitmap.Config.RGB_565
                }
                val bmp = retriever.getScaledFrameAtTime(timeUs, option, dstWidth, dstHeight, params)
                if (bmp != null) return bmp
            } catch (_: Throwable) {
                // Fall through to standard getScaledFrameAtTime
            }
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(timeUs, option, dstWidth, dstHeight)
        } else {
            retriever.getFrameAtTime(timeUs, option)
        }
    }

    private fun normalizeVideoTileBitmap(raw: Bitmap?, maxW: Int, maxH: Int): Bitmap? {
        if (raw == null) return null
        val w = raw.width
        val h = raw.height
        if (w <= 0 || h <= 0) return null
        var working = raw

        // Downscale tightly to [maxW, maxH] preserving aspect ratio so disk & RAM stay minimal
        if (w > maxW || h > maxH) {
            val scale = minOf(maxW.toFloat() / w, maxH.toFloat() / h)
            val outW = (w * scale).toInt().coerceAtLeast(1)
            val outH = (h * scale).toInt().coerceAtLeast(1)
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
            val rgb565 = try {
                working.copy(Bitmap.Config.RGB_565, false)
            } catch (_: Throwable) {
                null
            }
            if (rgb565 != null) {
                if (rgb565 !== working) {
                    working.recycle()
                }
                working = rgb565
            }
        }
        return working
    }

    private fun decodeStaticImageTile(path: String, targetW: Int, targetH: Int): Bitmap? {
        return try {
            if (StillClipMediaDecoder.isColorPresetPath(path)) {
                val colorBmp = StillClipMediaDecoder.decodePreviewBitmap(
                    path = path,
                    maxW = targetW,
                    maxH = targetH,
                    preferredConfig = Bitmap.Config.RGB_565
                ) ?: return null
                return normalizeVideoTileBitmap(colorBmp, targetW, targetH)
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null
            var sample = 1
            while (srcW / (sample * 2) >= targetW && srcH / (sample * 2) >= targetH) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = BitmapFactory.decodeFile(path, opts) ?: return null
            val oriented = applyExifOrientationIfNeeded(path, raw)
            normalizeVideoTileBitmap(oriented, targetW, targetH)
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyExifOrientationIfNeeded(path: String, bmp: Bitmap): Bitmap {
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
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bmp
        }
        return try {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (rotated !== bmp) {
                bmp.recycle()
            }
            rotated
        } catch (_: Throwable) {
            bmp
        }
    }

    private fun enqueueDiskWrite(
        key: String,
        clipId: String,
        bucketUs: Long,
        fingerprint: String,
        bmp: Bitmap,
        quality: Int,
        recycleAfterWrite: Boolean
    ) {
        if (poolCleared) return
        synchronized(diskWriteLock) {
            if (diskWriteQueue.size >= MAX_PENDING_DISK_WRITES) {
                val dropped = diskWriteQueue.removeFirst()
                if (dropped.recycleAfterWrite && !dropped.bitmap.isRecycled) {
                    try { dropped.bitmap.recycle() } catch (_: Throwable) {}
                }
            }
            diskWriteQueue.addLast(
                DiskWriteItem(key, clipId, bucketUs, fingerprint, bmp, quality, recycleAfterWrite)
            )
            if (currentThrottleMode() != ThrottleMode.DISK_ONLY &&
                (diskWriterJob == null || diskWriterJob?.isActive != true)
            ) {
                diskWriterJob = scope.launch(Dispatchers.IO) { runDiskWriter() }
            }
        }
    }

    private suspend fun runDiskWriter() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST)
        } catch (_: Throwable) {}

        while (!poolCleared) {
            coroutineContext.ensureActive()
            if (currentThrottleMode() == ThrottleMode.DISK_ONLY ||
                com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()
            ) {
                val hasWrites = synchronized(diskWriteLock) {
                    diskWriterJob = null
                    diskWriteQueue.isNotEmpty()
                }
                if (hasWrites) {
                    synchronized(queueLock) { ensureResumptionWatcherLocked() }
                }
                return
            }
            val item = synchronized(diskWriteLock) {
                if (diskWriteQueue.isEmpty()) {
                    diskWriterJob = null
                    return
                }
                diskWriteQueue.removeFirst()
            }
            persistTileToDisk(
                key = item.key,
                clipId = item.clipId,
                bucketUs = item.bucketUs,
                fingerprint = item.fingerprint,
                bmp = item.bitmap,
                quality = item.quality
            )
            if (item.recycleAfterWrite && !item.bitmap.isRecycled) {
                try { item.bitmap.recycle() } catch (_: Throwable) {}
            }
        }
    }

    private fun persistTileToDisk(
        @Suppress("UNUSED_PARAMETER") key: String,
        clipId: String,
        bucketUs: Long,
        fingerprint: String,
        bmp: Bitmap,
        quality: Int
    ) {
        try {
            if (bmp.isRecycled) return
            val clipFolder = File(diskDir, clipDirName(clipId))
            if (!clipFolder.exists()) clipFolder.mkdirs()

            val fileName = v3DiskFileName(bucketUs, fingerprint)
            val relPath = "${clipFolder.name}/$fileName"
            val diskFile = File(clipFolder, fileName)
            val temp = File(clipFolder, "$fileName.tmp")

            val compressFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.JPEG
            }
            FileOutputStream(temp).use { fos ->
                bmp.compress(compressFormat, quality.coerceIn(60, 88), fos)
            }
            if (diskFile.exists()) diskFile.delete()
            if (temp.renameTo(diskFile)) {
                diskFile.setLastModified(System.currentTimeMillis())
                knownDiskRelPaths.add(relPath)
                knownDiskTileKeys.add(clipTimestampIndexKey(clipId, bucketUs))

                // Remove any stale fingerprint variants of this same (clipId, timestampUs)
                val tsPrefix = "${DISK_CACHE_VERSION_PREFIX}${bucketUs}_"
                clipFolder.listFiles()?.forEach { sibling ->
                    if (sibling.name != fileName && sibling.name.startsWith(tsPrefix)) {
                        knownDiskRelPaths.remove("${clipFolder.name}/${sibling.name}")
                        try { sibling.delete() } catch (_: Throwable) {}
                    }
                }

                if (diskWritesSincePrune.incrementAndGet() >= DISK_PRUNE_INTERVAL) {
                    diskWritesSincePrune.set(0)
                    pruneDiskCache()
                }
            } else {
                temp.delete()
            }
        } catch (_: Throwable) {}
    }

    /**
     * Checks whether a background-batch tile for [path] can be stored in RAM without evicting
     * any tile belonging to currently active project clips (evicting inactive/removed clips is allowed).
     */
    private fun hasRamHeadroomForBackground(path: String): Boolean {
        synchronized(cacheLock) {
            val byteLimit = minOf(maxMemBytes, profile.maxGpuTextureBytes)
            if (memLru.size < maxMemEntries && totalMemBytes < byteLimit) {
                return true
            }
            val activePaths = activeProjectPaths
            if (activePaths.isEmpty() || !activePaths.contains(path)) {
                return false
            }
            val protectedKeys = activeVisibleKeys
            for (entry in memLru.entries) {
                if (!protectedKeys.contains(entry.key) && !activePaths.contains(entry.value.path)) {
                    return true
                }
            }
            return false
        }
    }

    /**
     * Inserts a background-batch tile into RAM if the bounded LRU cache has headroom OR can reclaim
     * space from inactive/removed clips (never evicts tiles belonging to active project clips!).
     */
    private fun publishIfHeadroomAvailable(
        key: String,
        path: String,
        bucketUs: Long,
        img: ImageBitmap,
        byteSize: Long,
        isAccurate: Boolean,
        immediateVisible: Boolean = true
    ): Boolean {
        synchronized(cacheLock) {
            val byteLimit = minOf(maxMemBytes, profile.maxGpuTextureBytes)
            val activePaths = activeProjectPaths
            val protectedKeys = activeVisibleKeys
            // Reclaim inactive-clip entries first so active clip timelines keep all their tiles resident
            if ((memLru.size >= maxMemEntries || (totalMemBytes + byteSize) > byteLimit) &&
                activePaths.contains(path)
            ) {
                var evictedPaths: HashSet<String>? = null
                val iter = memLru.entries.iterator()
                while ((memLru.size >= maxMemEntries || (totalMemBytes + byteSize) > byteLimit) && iter.hasNext()) {
                    val entry = iter.next()
                    if (!protectedKeys.contains(entry.key) && !activePaths.contains(entry.value.path)) {
                        val vTile = entry.value
                        iter.remove()
                        readyTileAccuracy.remove(entry.key)
                        totalMemBytes = (totalMemBytes - vTile.byteSize).coerceAtLeast(0L)
                        if (evictedPaths == null) evictedPaths = HashSet(2)
                        evictedPaths.add(vTile.path)
                    }
                }
                if (evictedPaths != null) {
                    val nextByPath = HashMap(readyByPath)
                    for (ep in evictedPaths) {
                        val epTable = buildPathTableLocked(ep)
                        if (epTable != null) {
                            nextByPath[ep] = epTable
                        } else {
                            nextByPath.remove(ep)
                        }
                    }
                    readyByPath = nextByPath
                }
            }
            if (memLru.size >= maxMemEntries || (totalMemBytes + byteSize) > byteLimit) {
                return false
            }
        }
        publish(
            key = key,
            path = path,
            bucketUs = bucketUs,
            img = img,
            byteSize = byteSize,
            isAccurate = isAccurate,
            immediateVisible = immediateVisible
        )
        return true
    }

    private fun publish(
        key: String,
        path: String,
        bucketUs: Long,
        img: ImageBitmap,
        byteSize: Long,
        isAccurate: Boolean,
        immediateVisible: Boolean = false
    ) {
        val snapImmediate = immediateVisible || !com.flowcut.app.ui.timeline.TimelineAdaptivePolicy.allowThumbnailRevealAnimation(
            tier = profile.tier,
            governorLevel = com.flowcut.app.engine.perf.QualityGovernor.latestLevel,
            isHeavyWorkDeferred = com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()
        )
        val nowUptime = if (snapImmediate) 0L else safeUptimeMillis()
        synchronized(cacheLock) {
            val prevExisting = memLru[key]
            if (prevExisting != null && prevExisting.isAccurate && !isAccurate) {
                return
            }

            if (prevExisting != null) {
                totalMemBytes = (totalMemBytes - prevExisting.byteSize).coerceAtLeast(0L)
            }
            val readyAt = prevExisting?.readyAtUptimeMs ?: nowUptime
            memLru[key] = CachedTile(path, bucketUs, img, byteSize, isAccurate, readyAt)
            readyTileAccuracy[key] = isAccurate
            totalMemBytes += byteSize

            var evictedPaths: HashSet<String>? = null
            var pathHadEviction = false
            val protectedKeys = activeVisibleKeys
            val activePaths = activeProjectPaths
            val byteLimit = minOf(maxMemBytes, profile.maxGpuTextureBytes)
            while (memLru.size > maxMemEntries || (totalMemBytes > byteLimit && memLru.size > MIN_KEEP_ENTRIES)) {
                var victimKey: String? = null
                var victimTile: CachedTile? = null
                // Tier 1: always evict tiles from inactive/removed clips first
                for (entry in memLru.entries) {
                    if (entry.key != key &&
                        !protectedKeys.contains(entry.key) &&
                        !activePaths.contains(entry.value.path)
                    ) {
                        victimKey = entry.key
                        victimTile = entry.value
                        break
                    }
                }
                // Tier 2: evict oldest LRU off-screen tile if all cached tiles belong to active clips
                if (victimKey == null) {
                    for (entry in memLru.entries) {
                        if (entry.key != key && !protectedKeys.contains(entry.key)) {
                            victimKey = entry.key
                            victimTile = entry.value
                            break
                        }
                    }
                }
                if (victimKey == null) {
                    val oldest = memLru.entries.firstOrNull { it.key != key } ?: break
                    victimKey = oldest.key
                    victimTile = oldest.value
                }
                memLru.remove(victimKey)
                readyTileAccuracy.remove(victimKey)
                val vTile = victimTile ?: continue
                totalMemBytes = (totalMemBytes - vTile.byteSize).coerceAtLeast(0L)
                val evictedPath = vTile.path
                if (evictedPath == path) {
                    pathHadEviction = true
                } else {
                    if (evictedPaths == null) evictedPaths = HashSet(2)
                    evictedPaths.add(evictedPath)
                }
            }

            val nextByPath = HashMap(readyByPath)
            val existingTable = nextByPath[path]
            val updatedTable = if (!pathHadEviction && existingTable != null) {
                existingTable.upsertSorted(bucketUs, img, readyAt)
            } else {
                buildPathTableLocked(path)
            }
            if (updatedTable != null) {
                nextByPath[path] = updatedTable
            } else {
                nextByPath.remove(path)
            }
            if (evictedPaths != null) {
                for (ep in evictedPaths) {
                    val epTable = buildPathTableLocked(ep)
                    if (epTable != null) {
                        nextByPath[ep] = epTable
                    } else {
                        nextByPath.remove(ep)
                    }
                }
            }
            readyByPath = nextByPath
        }
    }

    private fun pruneDiskCache() {
        try {
            val allFiles = ArrayList<Pair<File, String>>(128)
            var totalBytes = 0L
            val clipDirs = diskDir.listFiles() ?: return
            for (dir in clipDirs) {
                if (!dir.isDirectory || !dir.name.startsWith(CLIP_DIR_PREFIX)) continue
                val children = dir.listFiles() ?: continue
                for (f in children) {
                    if (f.isFile && f.name.endsWith(DISK_CACHE_EXT)) {
                        totalBytes += f.length()
                        allFiles.add(f to "${dir.name}/${f.name}")
                    }
                }
            }
            val cap = maxDiskBytes.coerceAtLeast(MIN_DISK_CACHE_BYTES)
            if (totalBytes <= cap) return

            val targetAfterPrune = (cap * 90L) / 100L
            allFiles.sortBy { it.first.lastModified() }
            for ((f, relPath) in allFiles) {
                val len = f.length()
                if (f.delete()) {
                    knownDiskRelPaths.remove(relPath)
                    val slashIdx = relPath.indexOf('/')
                    if (slashIdx > 0) {
                        val dirName = relPath.substring(0, slashIdx)
                        val fileName = relPath.substring(slashIdx + 1)
                        val clipId = dirName.removePrefix(CLIP_DIR_PREFIX)
                        val parsedTs = parseV3TimestampUs(fileName.removeSuffix(DISK_CACHE_EXT))
                        if (parsedTs != null) {
                            knownDiskTileKeys.remove(clipTimestampIndexKey(clipId, parsedTs))
                        }
                    }
                    totalBytes -= len
                    if (totalBytes <= targetAfterPrune) break
                }
            }
            // Remove empty clip folders
            for (dir in clipDirs) {
                if (dir.isDirectory && dir.list()?.isEmpty() == true) {
                    try { dir.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    companion object {
        private const val MAX_DECODE_WORKERS = 3
        private const val MAX_RETRIEVER_SLOTS = 3
        private const val MAX_BATCH_REQUESTS_CEILING = 128
        private const val MAX_PENDING_QUEUE_SIZE = 512
        private const val HIGH_PRIORITY_VISIBLE_COUNT = 16
        private const val IMPORT_PRIORITY_HEAD_COUNT = 8
        private const val MAX_PENDING_DISK_WRITES = 24
        private const val MAX_FAILURES_PER_TILE = 2
        private const val DISK_PRUNE_INTERVAL = 12
        private const val DISK_LANE_HANDOFF_MS = 16L
        private const val RESUMPTION_WATCH_ACTIVE_MS = 80L
        private const val RESUMPTION_WATCH_PAUSED_MS = 320L
        private const val DISK_TOUCH_INTERVAL_MS = 300_000L
        private const val FINGERPRINT_TTL_MS = 2_000L
        private const val LEGACY_FALLBACK_DELTA_US = 1_500_000L
        private const val MIN_KEEP_ENTRIES = 8
        private const val MIN_DISK_CACHE_BYTES = 2L * 1024L * 1024L
        private const val BATCH_PAUSE_MIN_MS = 18L
        private const val BATCH_PAUSE_FAST_MS = 8L
        private const val TILE_KEY_CACHE_LIMIT = 4096
        private const val CLIP_DIR_PREFIX = "clip_"
        internal const val DISK_CACHE_VERSION_PREFIX = "v3_"
        internal const val DISK_CACHE_EXT = ".webp"
        internal const val REVEAL_FADE_DURATION_MS = 180L
        internal const val PLAYHEAD_NEAR_WINDOW_US = 30_000_000L // +/- 30s around playhead

        internal const val PRIORITY_VISIBLE = 0
        internal const val PRIORITY_PLAYHEAD_NEAR = 1
        internal const val PRIORITY_REFINE = 2
        internal const val PRIORITY_BACKGROUND_BATCH = 3

        private val sharedLock = Any()

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )
        private val sha256ThreadLocal: ThreadLocal<MessageDigest> = ThreadLocal.withInitial {
            MessageDigest.getInstance("SHA-256")
        }
        private val tileKeyCache = ConcurrentHashMap<String, String>(512)
        private val clipIdentityCache = ConcurrentHashMap<String, String>(64)

        const val TILE_WIDTH_PX = 128
        const val TILE_HEIGHT_PX = 72
        const val DEFAULT_MAX_DISK_BYTES = ThumbnailProfile.TARGET_DISK_CACHE_BYTES_MID

        @Volatile
        private var cachedActiveProfile: ThumbnailProfile = ThumbnailProfile.DEFAULT_MID

        @Volatile
        private var cachedMatrixVersion: Long = -1L

        @Deprecated(
            message = "Resolve from DeviceCapabilityStore.currentMatrix() via ThumbnailCapabilityPolicy.resolve()",
            replaceWith = ReplaceWith(
                "ThumbnailCapabilityPolicy.resolve(com.flowcut.app.engine.perf.DeviceCapabilityStore.currentMatrix())"
            )
        )
        var activeProfile: ThumbnailProfile
            get() {
                val storeVersion = com.flowcut.app.engine.perf.DeviceCapabilityStore.version
                if (cachedMatrixVersion == storeVersion) {
                    return cachedActiveProfile
                }
                val resolved = if (com.flowcut.app.engine.perf.DeviceCapabilityStore.isInitialized) {
                    ThumbnailCapabilityPolicy.resolve(
                        matrix = com.flowcut.app.engine.perf.DeviceCapabilityStore.currentMatrix(),
                        governorLevel = com.flowcut.app.engine.perf.DeviceCapabilityStore.currentGovernorLevel()
                    )
                } else {
                    cachedActiveProfile
                }
                cachedActiveProfile = resolved
                cachedMatrixVersion = storeVersion
                return resolved
            }
            set(value) {
                cachedActiveProfile = value
                cachedMatrixVersion = com.flowcut.app.engine.perf.DeviceCapabilityStore.version
            }

        @Volatile
        var defaultMaxMemEntries: Int = ThumbnailProfile.DEFAULT_MID.maxMemEntries

        @Volatile
        var defaultMaxMemBytes: Long = ThumbnailProfile.DEFAULT_MID.maxMemBytes

        @Volatile
        var defaultMaxDecodeWorkers: Int = ThumbnailProfile.DEFAULT_MID.maxDecodeWorkers

        @Volatile
        var activeInstance: ThumbnailService? = null

        /**
         * Returns the shared process-wide [ThumbnailService] instance so clip-import background
         * generation in `EditorViewModel` and viewport rendering in `TimelineCanvas` share a
         * single cache, priority queue, and pooled decoder set (zero duplicate processing).
         */
        fun getOrCreateShared(context: Context, scope: CoroutineScope): ThumbnailService {
            activeInstance?.let { return it }
            synchronized(sharedLock) {
                activeInstance?.let { return it }
                return ThumbnailService(context.applicationContext, scope).also {
                    activeInstance = it
                }
            }
        }

        fun applyGlobalProfile(newProfile: ThumbnailProfile) {
            cachedActiveProfile = newProfile
            cachedMatrixVersion = com.flowcut.app.engine.perf.DeviceCapabilityStore.version
            defaultMaxMemEntries = newProfile.maxMemEntries
            defaultMaxMemBytes = minOf(newProfile.maxMemBytes, newProfile.maxGpuTextureBytes)
            defaultMaxDecodeWorkers = newProfile.maxDecodeWorkers
            activeInstance?.applyProfile(newProfile)
        }

        fun trimActiveMemory(maxKeepEntries: Int) {
            activeInstance?.trimMemory(maxKeepEntries)
        }

        fun pauseActiveProcessing(reason: String) {
            activeInstance?.pauseProcessing(reason)
        }

        fun resumeActiveProcessing(reason: String) {
            activeInstance?.resumeProcessing(reason)
        }

        private fun safeUptimeMillis(): Long = try {
            SystemClock.uptimeMillis()
        } catch (_: Throwable) {
            System.currentTimeMillis()
        }

        private fun compareTasks(a: PendingTask, b: PendingTask): Int {
            val p = a.priority.compareTo(b.priority)
            return if (p != 0) p else a.order.compareTo(b.order)
        }

        /**
         * Pure-Kotlin smooth reveal alpha computation (`0f..1f` over 180ms).
         */
        internal fun computeRevealAlpha(readyAtUptimeMs: Long, nowUptimeMs: Long): Float {
            if (readyAtUptimeMs <= 0L) return 1f
            val elapsed = (nowUptimeMs - readyAtUptimeMs).coerceAtLeast(0L)
            if (elapsed >= REVEAL_FADE_DURATION_MS) return 1f
            val t = elapsed.toFloat() / REVEAL_FADE_DURATION_MS.toFloat()
            // Smooth ease-out curve for crisp visual transition over placeholder
            val inv = 1f - t
            return (1f - inv * inv).coerceIn(0f, 1f)
        }

        /**
         * Deterministic 16-char clip identity hash for organizing disk cache by clip.
         */
        internal fun clipIdentity(path: String): String {
            clipIdentityCache[path]?.let { return it }
            val full = sha256Hex(path)
            val id = full.substring(0, 16)
            if (clipIdentityCache.size >= 256) clipIdentityCache.clear()
            clipIdentityCache[path] = id
            return id
        }

        internal fun clipDirName(clipId: String): String = "$CLIP_DIR_PREFIX$clipId"

        internal fun clipTimestampIndexKey(clipId: String, bucketUs: Long): String = "$clipId:$bucketUs"

        internal fun v3DiskFileName(bucketUs: Long, fileFingerprint: String = ""): String {
            return if (fileFingerprint.isEmpty()) {
                "${DISK_CACHE_VERSION_PREFIX}${bucketUs}$DISK_CACHE_EXT"
            } else {
                "${DISK_CACHE_VERSION_PREFIX}${bucketUs}_${fileFingerprint}$DISK_CACHE_EXT"
            }
        }

        internal fun diskRelativePath(clipId: String, bucketUs: Long, fileFingerprint: String = ""): String {
            return "${clipDirName(clipId)}/${v3DiskFileName(bucketUs, fileFingerprint)}"
        }

        internal fun parseV3TimestampUs(stem: String): Long? {
            if (!stem.startsWith(DISK_CACHE_VERSION_PREFIX)) return null
            val body = stem.substring(DISK_CACHE_VERSION_PREFIX.length)
            val sep = body.indexOf('_')
            val tsPart = if (sep >= 0) body.substring(0, sep) else body
            return tsPart.toLongOrNull()?.takeIf { it >= 0L }
        }

        /**
         * Computes a compact deterministic fingerprint from file size & modification time so
         * replaced/edited media files automatically invalidate stale disk thumbnails.
         */
        internal fun computeFileFingerprint(fileLengthBytes: Long, lastModifiedMs: Long): String {
            val mixed = (fileLengthBytes * 31L) xor (lastModifiedMs * 17L) xor (fileLengthBytes ushr 16)
            return java.lang.Long.toHexString(mixed)
        }

        /**
         * Formats versioned disk tile stem name (`v3_<tileKey>_<fingerprint>`).
         */
        internal fun diskTileName(tileKey: String, fileFingerprint: String = ""): String {
            return if (fileFingerprint.isEmpty()) {
                "${DISK_CACHE_VERSION_PREFIX}$tileKey"
            } else {
                "${DISK_CACHE_VERSION_PREFIX}${tileKey}_$fileFingerprint"
            }
        }

        internal fun extractBaseTileKey(diskStem: String): String? {
            if (!diskStem.startsWith(DISK_CACHE_VERSION_PREFIX)) return null
            val body = diskStem.substring(DISK_CACHE_VERSION_PREFIX.length)
            if (body.length < 64) return null
            return body.substring(0, 64)
        }

        /**
         * Plans canonical 10-second segment timestamps strictly inside `[sourceInUs, sourceOutUs]`.
         * Retained for backwards compatibility with callers/tests.
         */
        internal fun planAnchorTimestampsUs(
            sourceInUs: Long,
            sourceOutUs: Long,
            @Suppress("UNUSED_PARAMETER") maxAnchors: Int = 90,
            @Suppress("UNUSED_PARAMETER") minStepUs: Long = ThumbnailCapabilityPolicy.SEGMENT_DURATION_US
        ): LongArray {
            val startUs = sourceInUs.coerceAtLeast(0L)
            val endUs = sourceOutUs.coerceAtLeast(startUs)
            val spanUs = (endUs - startUs).coerceAtLeast(1L)
            return ThumbnailCapabilityPolicy.planClipSegmentTimestampsUs(
                clipDurationUs = spanUs,
                clipInUs = startUs,
                clipOutUs = endUs
            )
        }

        internal fun isStaticImagePath(path: String): Boolean {
            return StillClipMediaDecoder.isDirectStillClipPath(path)
        }

        /**
         * Lock-free, zero-allocation O(log n) exact bucket search.
         */
        internal fun findExactBucketIndex(buckets: LongArray, targetUs: Long): Int {
            var lo = 0
            var hi = buckets.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = buckets[mid]
                if (v < targetUs) {
                    lo = mid + 1
                } else if (v > targetUs) {
                    hi = mid - 1
                } else {
                    return mid
                }
            }
            return -1
        }

        internal fun findNearestBucketIndex(
            buckets: LongArray,
            targetUs: Long,
            maxDeltaUs: Long
        ): Int {
            return findNearestBucketIndexInRange(
                buckets = buckets,
                targetUs = targetUs,
                minUs = Long.MIN_VALUE,
                maxUs = Long.MAX_VALUE,
                maxDeltaUs = maxDeltaUs
            )
        }

        internal fun findNearestBucketIndexInRange(
            buckets: LongArray,
            targetUs: Long,
            minUs: Long,
            maxUs: Long,
            maxDeltaUs: Long
        ): Int {
            val size = buckets.size
            if (size == 0) return -1
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = buckets[mid]
                if (v < targetUs) {
                    lo = mid + 1
                } else if (v > targetUs) {
                    hi = mid - 1
                } else {
                    return if (v in minUs..maxUs) mid else -1
                }
            }
            if (maxDeltaUs <= 0L) return -1
            var bestIdx = -1
            var bestDist = maxDeltaUs + 1L
            if (hi >= 0) {
                val v = buckets[hi]
                if (v in minUs..maxUs) {
                    val d = targetUs - v
                    if (d in 0L..maxDeltaUs && d < bestDist) {
                        bestDist = d
                        bestIdx = hi
                    }
                }
            }
            if (lo < size) {
                val v = buckets[lo]
                if (v in minUs..maxUs) {
                    val d = v - targetUs
                    if (d in 0L..maxDeltaUs && d < bestDist) {
                        bestIdx = lo
                    }
                }
            }
            return bestIdx
        }

        internal fun shouldPersistToDisk(
            isAccurate: Boolean,
            allowAccurateRefinement: Boolean
        ): Boolean = isAccurate || !allowAccurateRefinement

        internal fun canonicalBucketUs(path: String, timeUs: Long): Long =
            if (isStaticImagePath(path)) 0L else bucketTimeUs(timeUs)

        internal fun canonicalExactUs(path: String, timeUs: Long): Long =
            if (isStaticImagePath(path)) 0L else timeUs.coerceAtLeast(0L)

        fun bucketTimeUs(timeUs: Long, bucketStepUs: Long = 500_000L): Long {
            require(bucketStepUs > 0L) { "bucketStepUs must be > 0" }
            return (timeUs.coerceAtLeast(0L) / bucketStepUs) * bucketStepUs
        }

        private fun sha256Hex(input: String): String {
            val md = sha256ThreadLocal.get() ?: MessageDigest.getInstance("SHA-256")
            md.reset()
            val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
            val chars = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[b ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[b and 0x0F]
            }
            return String(chars)
        }

        fun tileKey(path: String, bucketUs: Long): String {
            val input = "$path:$bucketUs"
            tileKeyCache[input]?.let { return it }
            val result = sha256Hex(input)
            if (tileKeyCache.size >= TILE_KEY_CACHE_LIMIT) {
                tileKeyCache.clear()
            }
            tileKeyCache[input] = result
            return result
        }
    }
}

fun bucketTimeUs(timeUs: Long, bucketStepUs: Long = 500_000L): Long =
    ThumbnailService.bucketTimeUs(timeUs, bucketStepUs)

fun tileKey(path: String, bucketUs: Long): String =
    ThumbnailService.tileKey(path, bucketUs)
