package com.flowcut.app.ui.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Process
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.flowcut.app.engine.perf.Level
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
import kotlin.coroutines.coroutineContext

/**
 * ThumbnailService provides hardware-adaptive, frame-accurate background-decoded filmstrip
 * tile thumbnails for main-track video and image clips across Android 11–16 devices.
 *
 * Architecture:
 * - RAM / CPU / GPU Adaptive Profile Engine: scales tile resolution, worker count (1..3),
 *   retriever slots, RAM/GPU/disk budgets, JPEG quality, UI invalidation cadence, cooperative
 *   CPU yield pacing, and accurate-seek budgets from [ThumbnailCapabilityPolicy] + live
 *   QualityGovernor thermal/memory telemetry.
 * - Timestamp-Accurate Frame Extraction: supports exact trim-clamped, speed-aware source
 *   timestamps with direct `OPTION_CLOSEST` decoding for settled visible tiles, EOF retry
 *   guard, square max-dimension scaling for portrait & landscape videos, and range-bounded
 *   lock-free fallback so trimmed/split cuts never leak or duplicate frames.
 * - Zero Playback/Fling Contention: decode workers exit cleanly in `DISK_ONLY` mode (zero
 *   background polling wakeups during playback or flinging) and wake immediately via
 *   [notifyThrottleStateChanged] when the timeline settles.
 * - Versioned, Fingerprinted Disk Cache: `v2_` disk keys incorporate file size & modification
 *   timestamp so replaced/edited media never displays stale cached frames.
 * - Enforces Rule R10: strictly lock-free, zero-allocation O(log n) [peek] with true
 *   access-order LRU eviction that protects currently visible tiles.
 */
class ThumbnailService(
    val diskDir: File,
    private val scope: CoroutineScope,
    @Volatile private var maxMemEntries: Int = activeProfile.maxMemEntries,
    @Volatile private var maxDiskBytes: Long = activeProfile.maxDiskBytes,
    @Volatile private var maxMemBytes: Long = activeProfile.maxMemBytes
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        maxMemEntries: Int = activeProfile.maxMemEntries,
        maxDiskBytes: Long = activeProfile.maxDiskBytes
    ) : this(
        context.noBackupFilesDir.resolve("main_thumbnails"),
        scope,
        maxMemEntries,
        maxDiskBytes,
        activeProfile.maxMemBytes
    )

    enum class ThrottleMode {
        /** Playhead idle/settled: adaptive workers (1..3) + frame-accurate decoding. */
        FULL,
        /** Gentle scrub on capable hardware: 1 lowest-priority keyframe worker + live disk cache. */
        SINGLE_LANE,
        /** Fast fling / playback / export: serve RAM & disk cache live, zero HW decode or polling. */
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

    private class CachedTile(
        val path: String,
        val bucketUs: Long,
        val bitmap: ImageBitmap,
        val byteSize: Long,
        val isAccurate: Boolean
    )

    private class PendingTask(
        val key: String,
        val path: String,
        val bucketUs: Long,
        var priority: Int,
        var order: Int,
        var onChanged: () -> Unit,
        var diskChecked: Boolean = false,
        var isRefinement: Boolean = false
    )

    private class DiskWriteItem(
        val key: String,
        val diskName: String,
        val bitmap: Bitmap,
        val jpegQuality: Int
    )

    private class DecodedFrame(
        val bitmap: Bitmap,
        val isAccurate: Boolean
    )

    private class LongBitmapTable(
        val buckets: LongArray,
        val bitmaps: Array<ImageBitmap>
    ) {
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

        fun upsertSorted(bucketUs: Long, bitmap: ImageBitmap): LongBitmapTable {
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
                    return LongBitmapTable(buckets, newBitmaps)
                }
            }
            val insertAt = lo
            val newBuckets = LongArray(size + 1)
            val newBitmaps = arrayOfNulls<ImageBitmap>(size + 1)
            if (insertAt > 0) {
                System.arraycopy(buckets, 0, newBuckets, 0, insertAt)
                System.arraycopy(bitmaps, 0, newBitmaps, 0, insertAt)
            }
            newBuckets[insertAt] = bucketUs
            newBitmaps[insertAt] = bitmap
            if (insertAt < size) {
                System.arraycopy(buckets, insertAt, newBuckets, insertAt + 1, size - insertAt)
                System.arraycopy(bitmaps, insertAt, newBitmaps, insertAt + 1, size - insertAt)
            }
            @Suppress("UNCHECKED_CAST")
            return LongBitmapTable(newBuckets, newBitmaps as Array<ImageBitmap>)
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

    // True access-order LRU memory store guarded by cacheLock (no full-map copy on publish!).
    private val cacheLock = Any()
    private val memLru = LinkedHashMap<String, CachedTile>(128, 0.75f, true)
    private var totalMemBytes: Long = 0L

    // Lock-free tile-key -> isAccurate index for O(1) presence & refinement checks without cacheLock.
    private val readyTileAccuracy = ConcurrentHashMap<String, Boolean>(256)

    // Copy-on-write per-path sorted bitmap tables: reads in peek() are lock-free & zero-alloc (Rule R10).
    @Volatile
    private var readyByPath: Map<String, LongBitmapTable> = emptyMap()

    // Per-path media content fingerprint cache (file size + lastModified) to prevent stale disk tiles.
    private val fileFingerprintCache = ConcurrentHashMap<String, String>(32)

    // Priority work queue + worker coordination
    private val queueLock = Any()
    private val pendingQueue = LinkedHashMap<String, PendingTask>()
    private val activeKeys = HashSet<String>()
    private var diskWorkerJob: Job? = null
    private val decodeWorkerJobs = arrayOfNulls<Job>(MAX_DECODE_WORKERS)

    // Bounded async disk writer queue (decouples JPEG compression from decode workers)
    private val diskWriteLock = Any()
    private val diskWriteQueue = ArrayDeque<DiskWriteItem>(MAX_PENDING_DISK_WRITES)
    private var diskWriterJob: Job? = null

    private val failureCounts = ConcurrentHashMap<String, Int>()
    private val latencyTracker = ClipDecodeLatencyTracker()

    // Lock-free in-memory index of persisted v2 disk cache filenames + base tile keys.
    private val knownDiskNames = ConcurrentHashMap.newKeySet<String>()
    private val knownDiskTileKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var diskIndexReady = false

    // Keys currently visible on the timeline viewport; protected from eviction during prefetch & trims
    @Volatile
    private var activeVisibleKeys: Set<String> = emptySet()

    /** Legacy binary pause hook (preserved for compatibility when throttleMode is unset). */
    var isPaused: () -> Boolean = { false }

    /** Velocity- and hardware-adaptive throttle hook (FULL / SINGLE_LANE / DISK_ONLY). */
    var throttleMode: (() -> ThrottleMode)? = null

    private fun currentThrottleMode(): ThrottleMode {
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

    /**
     * Dynamically applies a new hardware/thermal [ThumbnailProfile] at runtime without clearing
     * currently visible filmstrip tiles. Immediately releases excess HW decoders and trims memory
     * if pressure increases.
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
            trimRetrieversToLimit(newProfile.maxRetrieverSlots)
        }
    }

    /**
     * Called when playback/scrub/fling state transitions so workers wake instantaneously on settle
     * and release hardware MediaMetadataRetriever handles promptly when playback starts.
     */
    fun notifyThrottleStateChanged() {
        if (poolCleared) return
        val mode = currentThrottleMode()
        if (mode == ThrottleMode.DISK_ONLY) {
            scheduleIdleRelease(customDelayMs = 450L)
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
     * Evicts cached memory tiles and cached file fingerprint for a modified or replaced media file.
     */
    fun invalidatePath(path: String) {
        if (path.isEmpty()) return
        fileFingerprintCache.remove(path)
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
     * Checks out an exclusive RetrieverSlot for [path].
     * Slow MediaMetadataRetriever.setDataSource() calls run OUTSIDE retrieverPoolLock
     * so concurrent workers never stall each other on file open.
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
        val bitmaps = Array(list.size) { i ->
            buckets[i] = list[i].bucketUs
            list[i].bitmap
        }
        return LongBitmapTable(buckets, bitmaps)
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
            val bitmaps = Array(list.size) { i ->
                buckets[i] = list[i].bucketUs
                list[i].bitmap
            }
            result[p] = LongBitmapTable(buckets, bitmaps)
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

    private fun notifyChangeThrottled(onChanged: () -> Unit) {
        val now = System.currentTimeMillis()
        val throttleMs = profile.notifyThrottleMs.coerceIn(16L, 120L)
        synchronized(notifyLock) {
            if (now - lastNotifyTimeMs >= throttleMs) {
                lastNotifyTimeMs = now
                pendingNotifyJob?.cancel()
                pendingNotifyJob = null
                scope.launch(Dispatchers.Main) { onChanged() }
            } else if (pendingNotifyJob == null || pendingNotifyJob?.isActive != true) {
                val waitMs = (throttleMs - (now - lastNotifyTimeMs)).coerceAtLeast(16L)
                pendingNotifyJob = scope.launch(Dispatchers.Main) {
                    delay(waitMs)
                    synchronized(notifyLock) {
                        lastNotifyTimeMs = System.currentTimeMillis()
                        pendingNotifyJob = null
                    }
                    onChanged()
                }
            }
        }
    }

    init {
        activeInstance = this
        try {
            if (!diskDir.exists()) {
                diskDir.mkdirs()
            }
        } catch (_: Throwable) {}
        // Populate knownDiskNames off the main thread and purge legacy unversioned cache files
        scope.launch(Dispatchers.IO) {
            try {
                val names = diskDir.list()
                if (names != null) {
                    for (name in names) {
                        if (!name.endsWith(".jpg") || name.length <= 4) continue
                        val stem = name.substring(0, name.length - 4)
                        if (stem.startsWith(DISK_CACHE_VERSION_PREFIX)) {
                            knownDiskNames.add(stem)
                            extractBaseTileKey(stem)?.let { knownDiskTileKeys.add(it) }
                        } else {
                            // Remove legacy unversioned coarse-sync disk files to avoid stale frames
                            try { File(diskDir, name).delete() } catch (_: Throwable) {}
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                diskIndexReady = true
            }
        }
    }

    private fun fileFingerprintFor(path: String): String {
        fileFingerprintCache[path]?.let { return it }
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
            if (fileFingerprintCache.size >= 128) {
                fileFingerprintCache.clear()
            }
            fileFingerprintCache[path] = fp
        }
        return fp
    }

    /**
     * Lock-free O(1) check whether an exact tile key is already decoded in RAM.
     */
    fun hasExactInMemory(key: String): Boolean = readyTileAccuracy.containsKey(key)

    /**
     * Lock-free O(1) check whether a tile key is already persisted in the versioned disk cache.
     * Returns true conservatively while the background disk index scan is still warming up.
     */
    fun isKnownOnDisk(key: String): Boolean {
        return !diskIndexReady || knownDiskTileKeys.contains(key)
    }

    /**
     * Hot-path safe lookup for TimelineCanvas onDraw (Rule R10).
     * Strictly lock-free, zero heap allocation, and zero disk/network I/O.
     * Bounded strictly inside `[minSourceUs, maxSourceUs]` and `maxFallbackDeltaUs` so
     * trimmed or split clips NEVER display frames from outside their active cut range.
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
        return table.getNearestInRange(
            targetUs = timeUs.coerceAtLeast(0L),
            minUs = minSourceUs.coerceAtLeast(0L),
            maxUs = maxSourceUs.coerceAtLeast(minSourceUs.coerceAtLeast(0L)),
            maxDeltaUs = maxFallbackDeltaUs.coerceAtLeast(0L)
        )
    }

    /**
     * Legacy hot-path safe lookup (Rule R10): strictly lock-free, zero heap allocation.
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
     * Enqueues prioritized visible + directional prefetch tiles in O(n) without spawning
     * per-tile coroutines or aborting already-running hardware decodes.
     *
     * Supports automatic refinement: if a visible tile currently holds a fast scroll sync frame
     * (`isAccurate == false`), schedules a high-priority [PRIORITY_REFINE] upgrade ahead of
     * off-screen prefetch once the timeline settles.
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

        // Deduplicate while preserving priority order so slow-mo/static clips never starve neighbors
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
            // Drop stale visible/prefetch/refinement entries that scrolled out of view; preserve anchors
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.priority < PRIORITY_ANCHOR && !reqKeys.contains(entry.key)) {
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
                if (existingAccurate != null) {
                    // Already accurate -> nothing to do!
                    if (existingAccurate) {
                        orderCounter++
                        continue
                    }
                    // Fast scroll sync tile on screen -> upgrade to frame-accurate once settled
                    val canRefine = isVisibleBand &&
                        currentProfile.allowAccurateRefinement &&
                        !isStaticImagePath(req.path) &&
                        latencyTracker.shouldUseAccurateSeek(req.path, currentProfile)
                    if (!canRefine) {
                        orderCounter++
                        continue
                    }
                    val existingPending = pendingQueue[key]
                    if (existingPending == null) {
                        pendingQueue[key] = PendingTask(
                            key = key,
                            path = req.path,
                            bucketUs = req.bucketUs,
                            priority = PRIORITY_REFINE,
                            order = orderCounter,
                            onChanged = onChanged,
                            diskChecked = false,
                            isRefinement = true
                        )
                    } else {
                        existingPending.onChanged = onChanged
                    }
                    orderCounter++
                    continue
                }

                val priority = if (isVisibleBand) PRIORITY_VISIBLE else PRIORITY_PREFETCH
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
     * Schedules a lightweight background anchor strip across clips so scrolling always finds
     * nearby real frames while exact tiles finish decoding.
     */
    fun prewarmClipAnchors(clips: List<ClipAnchorSpec>, onChanged: () -> Unit) {
        if (clips.isEmpty()) return
        val currentProfile = profile
        if (currentProfile.governorLevel == Level.MINIMAL) return

        var orderCounter = 0
        val maxPerClip = currentProfile.maxAnchorsPerClip
        val maxTotal = currentProfile.maxTotalAnchors

        synchronized(queueLock) {
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.priority >= PRIORITY_ANCHOR) {
                    iter.remove()
                }
            }

            var totalQueued = 0
            for (clip in clips) {
                if (clip.path.isEmpty() || totalQueued >= maxTotal) continue
                val timestamps = if (isStaticImagePath(clip.path)) {
                    longArrayOf(0L)
                } else {
                    planAnchorTimestampsUs(
                        sourceInUs = clip.sourceInUs,
                        sourceOutUs = clip.sourceOutUs,
                        maxAnchors = maxPerClip
                    )
                }
                for (tUs in timestamps) {
                    if (totalQueued >= maxTotal) break
                    val bucketUs = canonicalExactUs(clip.path, tUs)
                    val key = tileKey(clip.path, bucketUs)
                    if (readyTileAccuracy.containsKey(key) || activeKeys.contains(key) || pendingQueue.containsKey(key)) {
                        continue
                    }
                    if ((failureCounts[key] ?: 0) >= MAX_FAILURES_PER_TILE) continue
                    pendingQueue[key] = PendingTask(
                        key = key,
                        path = clip.path,
                        bucketUs = bucketUs,
                        priority = PRIORITY_ANCHOR,
                        order = orderCounter++,
                        onChanged = onChanged,
                        isRefinement = false
                    )
                    totalQueued++
                }
            }
            if (totalQueued > 0) {
                ensureWorkersLocked()
            }
        }
        checkGeneratingState()
    }

    /**
     * Cancels queued visible/prefetch/refinement tasks that scrolled out of view.
     */
    fun cancelStaleRequests(activeVisibleKeys: Set<String>) {
        synchronized(queueLock) {
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.priority < PRIORITY_ANCHOR && !activeVisibleKeys.contains(entry.key)) {
                    iter.remove()
                }
            }
        }
        checkGeneratingState()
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
        synchronized(queueLock) {
            pendingQueue.clear()
            activeKeys.clear()
            diskWorkerJob?.cancel()
            diskWorkerJob = null
            for (i in decodeWorkerJobs.indices) {
                decodeWorkerJobs[i]?.cancel()
                decodeWorkerJobs[i] = null
            }
        }
        synchronized(diskWriteLock) {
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
        if (activeInstance === this) {
            activeInstance = null
        }
        poolCleared = false
        checkGeneratingState()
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
            while (memLru.size > target) {
                var victimKey: String? = null
                var victimSize = 0L
                for (entry in memLru.entries) {
                    if (!protectedKeys.contains(entry.key)) {
                        victimKey = entry.key
                        victimSize = entry.value.byteSize
                        break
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
     * Clears all disk cache files.
     */
    fun clearDiskCache() {
        knownDiskNames.clear()
        knownDiskTileKeys.clear()
        try {
            diskDir.listFiles()?.forEach { file ->
                try { file.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun ensureWorkersLocked() {
        if (poolCleared || pendingQueue.isEmpty()) return

        var hasUncheckedDiskCandidate = false
        for (task in pendingQueue.values) {
            if (!task.diskChecked && (!diskIndexReady || knownDiskTileKeys.contains(task.key))) {
                hasUncheckedDiskCandidate = true
                break
            }
        }
        if (hasUncheckedDiskCandidate && (diskWorkerJob == null || diskWorkerJob?.isActive != true)) {
            diskWorkerJob = scope.launch(Dispatchers.IO) { runDiskWorker() }
        }

        // Never spawn decode workers in DISK_ONLY mode (playback / fling / export): zero busy-loop wakeups!
        val mode = currentThrottleMode()
        val desiredWorkers = when (mode) {
            ThrottleMode.DISK_ONLY -> 0
            ThrottleMode.SINGLE_LANE -> 1
            ThrottleMode.FULL -> minOf(profile.maxDecodeWorkers, defaultMaxDecodeWorkers)
                .coerceIn(1, MAX_DECODE_WORKERS)
        }
        for (i in 0 until desiredWorkers) {
            if (decodeWorkerJobs[i] == null || decodeWorkerJobs[i]?.isActive != true) {
                val workerIdx = i
                decodeWorkerJobs[i] = scope.launch(Dispatchers.IO) { runDecodeWorker(workerIdx) }
            }
        }
    }

    /**
     * Fast Disk-Cache Lane: serves cached accurate JPEG tiles (<1ms) continuously even during
     * rapid scrolling/flinging/playback without ever acquiring a hardware video decoder.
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

            // Skip filesystem syscall completely when disk index confirms a cache miss
            if (diskIndexReady && !knownDiskTileKeys.contains(candidate.key)) {
                continue
            }

            val fp = fileFingerprintFor(candidate.path)
            val diskName = diskTileName(candidate.key, fp)
            if (diskIndexReady && !knownDiskNames.contains(diskName)) {
                continue
            }

            val diskFile = File(diskDir, "$diskName.jpg")
            if (!diskFile.exists() || diskFile.length() <= 0L) {
                knownDiskNames.remove(diskName)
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
                    publish(
                        key = candidate.key,
                        path = candidate.path,
                        bucketUs = candidate.bucketUs,
                        img = cachedBmp.asImageBitmap(),
                        byteSize = cachedBmp.allocationByteCount.toLong().coerceAtLeast(1024L),
                        isAccurate = true
                    )
                    notifyChangeThrottled(candidate.onChanged)
                } else {
                    knownDiskNames.remove(diskName)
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
                // Ignore transient disk read errors
            } finally {
                synchronized(queueLock) {
                    activeKeys.remove(candidate.key)
                }
                checkGeneratingState()
            }
        }
    }

    /**
     * Hardware-Adaptive Decode Worker with Warm-Retriever & GOP-Sequential Task Selection:
     * - Exits cleanly with zero polling wakeups in `DISK_ONLY` (playback / fling / export).
     * - Worker 0 runs in `FULL` and `SINGLE_LANE` (lowest thread priority during scrubbing).
     * - Workers 1..2 run ONLY in `FULL` (within hardware-safe `profile.maxDecodeWorkers`).
     * - Prefers forward sequential timestamps on the active clip, then clips with a warm idle
     *   retriever slot, minimizing `setDataSource()` thrashing and backwards GOP seeks.
     * - Yields cooperatively (`profile.interTileYieldMs`) on entry/mid CPUs to guarantee smooth UI.
     */
    private suspend fun runDecodeWorker(workerIndex: Int) {
        var currentThreadPrio = Process.THREAD_PRIORITY_BACKGROUND
        try {
            Process.setThreadPriority(currentThreadPrio)
        } catch (_: Throwable) {}

        var lastPath: String? = null
        var lastBucketUs: Long = Long.MIN_VALUE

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
                ThrottleMode.SINGLE_LANE -> workerIndex == 0
                ThrottleMode.DISK_ONLY -> false
            }

            if (!allowedToDecode) {
                if (mode == ThrottleMode.DISK_ONLY && workerIndex == 0) {
                    scheduleIdleRelease(customDelayMs = 450L)
                }
                // Exit cleanly instead of spinning in a polling loop during playback or flinging!
                // Workers are re-spawned instantaneously via notifyThrottleStateChanged() / requestTiles().
                synchronized(queueLock) { decodeWorkerJobs[workerIndex] = null }
                checkGeneratingState()
                return
            }

            val desiredPrio = if (mode == ThrottleMode.SINGLE_LANE) {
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
                    if (mode == ThrottleMode.SINGLE_LANE && candidate.priority >= PRIORITY_REFINE) {
                        continue
                    }
                    // Let the fast disk lane serve known disk hits instead of wasting a HW decode slot
                    if (diskWorkerActive && !candidate.diskChecked && diskIndexReady && knownDiskTileKeys.contains(candidate.key)) {
                        continue
                    }
                    if (candidate.priority < bestPriority) {
                        bestPriority = candidate.priority
                    }
                }
                if (bestPriority == Int.MAX_VALUE) {
                    if (diskWorkerActive && pendingQueue.isNotEmpty()) {
                        null
                    } else {
                        decodeWorkerJobs[workerIndex] = null
                        return
                    }
                } else {
                    var best: PendingTask? = null
                    var bestIsSameClipForward = false
                    var bestIsSameClip = false
                    var bestIsWarmClip = false
                    for (candidate in pendingQueue.values) {
                        if (candidate.priority != bestPriority) continue
                        if (diskWorkerActive && !candidate.diskChecked && diskIndexReady && knownDiskTileKeys.contains(candidate.key)) {
                            continue
                        }
                        val sameClip = (lastPath != null && candidate.path == lastPath)
                        val forward = sameClip && candidate.bucketUs >= lastBucketUs
                        val isWarm = (warmPath != null && candidate.path == warmPath)

                        val better = when {
                            best == null -> true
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
                if (existingAccurate != null && (!task.isRefinement || existingAccurate)) {
                    continue
                }
                val isStatic = isStaticImagePath(task.path)
                val preferAccurate = when {
                    isStatic -> true
                    task.isRefinement -> mode == ThrottleMode.FULL && currentProfile.allowAccurateRefinement
                    // Settled visible tiles decode frame-accurately on the first pass (zero wrong-frame flash!)
                    mode == ThrottleMode.FULL && task.priority <= PRIORITY_VISIBLE -> currentProfile.allowAccurateRefinement
                    else -> false
                }
                val fp = fileFingerprintFor(task.path)
                val diskName = diskTileName(task.key, fp)
                val decoded = decodeTileBitmap(
                    path = task.path,
                    bucketUs = task.bucketUs,
                    key = task.key,
                    diskName = diskName,
                    preferAccurate = preferAccurate,
                    currentProfile = currentProfile
                )
                if (decoded != null) {
                    lastPath = task.path
                    lastBucketUs = task.bucketUs
                    failureCounts.remove(task.key)
                    val bitmap = decoded.bitmap
                    publish(
                        key = task.key,
                        path = task.path,
                        bucketUs = task.bucketUs,
                        img = bitmap.asImageBitmap(),
                        byteSize = bitmap.allocationByteCount.toLong().coerceAtLeast(1024L),
                        isAccurate = decoded.isAccurate
                    )
                    notifyChangeThrottled(task.onChanged)

                    // Never persist coarse sync frames on refinement-capable profiles so wrong keyframes
                    // never poison the disk cache.
                    if (shouldPersistToDisk(decoded.isAccurate, currentProfile.allowAccurateRefinement)) {
                        enqueueDiskWrite(task.key, diskName, bitmap, currentProfile.jpegQuality)
                    }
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

            // Cooperative CPU pacing on low-end/mid-range SoCs to keep Compose UI & Preview 60 FPS
            val yieldMs = currentProfile.interTileYieldMs
            if (yieldMs > 0L) {
                val hasMore = synchronized(queueLock) { pendingQueue.isNotEmpty() }
                if (hasMore) {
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
        diskName: String,
        preferAccurate: Boolean,
        currentProfile: ThumbnailProfile
    ): DecodedFrame? {
        coroutineContext.ensureActive()

        // Fast disk check only when index indicates a hit (or index is still warming up)
        if (!diskIndexReady || knownDiskNames.contains(diskName)) {
            val diskFile = File(diskDir, "$diskName.jpg")
            if (diskFile.exists() && diskFile.length() > 0L) {
                val cached = decodeDiskCacheBitmap(diskFile)
                if (cached != null) return DecodedFrame(cached, isAccurate = true)
            } else {
                knownDiskNames.remove(diskName)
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

        val slot = checkoutRetrieverSlot(path) ?: return null
        var broken = false

        return try {
            coroutineContext.ensureActive()
            val targetUs = bucketUs.coerceAtLeast(0L)
            // Timestamp 0 is always an IDR keyframe: single fast OPTION_CLOSEST_SYNC decode is already exact!
            val isStartKeyframe = targetUs == 0L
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
                // Near-EOF guard: Android decoders often return null on the last 1–3 frames with OPTION_CLOSEST.
                // Retry slightly earlier with OPTION_CLOSEST before falling back to a distant keyframe.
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
                // Fall through to standard getScaledFrameAtTime on quirky vendor HALs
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

        // Handle oversized frames (some vendor decoders ignore scaled hints on certain codecs)
        if (w > maxW * 2 || h > maxH * 2) {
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

        // Convert to software RGB_565 only if HAL didn't already honor BitmapParams(RGB_565)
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
            normalizeVideoTileBitmap(raw, targetW, targetH)
        } catch (_: Throwable) {
            null
        }
    }

    private fun enqueueDiskWrite(key: String, diskName: String, bmp: Bitmap, jpegQuality: Int) {
        if (poolCleared) return
        synchronized(diskWriteLock) {
            if (diskWriteQueue.size >= MAX_PENDING_DISK_WRITES) {
                diskWriteQueue.removeFirst()
            }
            diskWriteQueue.addLast(DiskWriteItem(key, diskName, bmp, jpegQuality))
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
                // Exit cleanly during playback/fling/export; notifyThrottleStateChanged() resumes later
                synchronized(diskWriteLock) { diskWriterJob = null }
                return
            }
            val item = synchronized(diskWriteLock) {
                if (diskWriteQueue.isEmpty()) {
                    diskWriterJob = null
                    return
                }
                diskWriteQueue.removeFirst()
            }
            persistTileToDisk(item.key, item.diskName, item.bitmap, item.jpegQuality)
        }
    }

    private fun persistTileToDisk(key: String, diskName: String, bmp: Bitmap, jpegQuality: Int) {
        try {
            if (bmp.isRecycled) return
            if (!diskDir.exists()) diskDir.mkdirs()
            val diskFile = File(diskDir, "$diskName.jpg")
            val temp = File(diskDir, "$diskName.jpg.tmp")
            FileOutputStream(temp).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(60, 90), fos)
            }
            if (diskFile.exists()) diskFile.delete()
            if (temp.renameTo(diskFile)) {
                diskFile.setLastModified(System.currentTimeMillis())
                knownDiskNames.add(diskName)
                knownDiskTileKeys.add(key)
                if (diskWritesSincePrune.incrementAndGet() >= DISK_PRUNE_INTERVAL) {
                    diskWritesSincePrune.set(0)
                    pruneDiskCache()
                }
            } else {
                temp.delete()
            }
        } catch (_: Throwable) {}
    }

    private fun publish(
        key: String,
        path: String,
        bucketUs: Long,
        img: ImageBitmap,
        byteSize: Long,
        isAccurate: Boolean
    ) {
        synchronized(cacheLock) {
            val prevExisting = memLru[key]
            // Never overwrite an already-accurate tile with a coarse sync frame
            if (prevExisting != null && prevExisting.isAccurate && !isAccurate) {
                return
            }

            if (prevExisting != null) {
                totalMemBytes = (totalMemBytes - prevExisting.byteSize).coerceAtLeast(0L)
            }
            memLru[key] = CachedTile(path, bucketUs, img, byteSize, isAccurate)
            readyTileAccuracy[key] = isAccurate
            totalMemBytes += byteSize

            var evictedPaths: HashSet<String>? = null
            var pathHadEviction = false
            val protectedKeys = activeVisibleKeys
            val byteLimit = minOf(maxMemBytes, profile.maxGpuTextureBytes)
            while (memLru.size > maxMemEntries || (totalMemBytes > byteLimit && memLru.size > MIN_KEEP_ENTRIES)) {
                // Evict oldest off-screen LRU tile first so lookahead prefetch never evicts visible cells
                var victimKey: String? = null
                var victimTile: CachedTile? = null
                for (entry in memLru.entries) {
                    if (entry.key != key && !protectedKeys.contains(entry.key)) {
                        victimKey = entry.key
                        victimTile = entry.value
                        break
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

            // Incremental O(k) sorted-array update on the tiny path-keyed map (zero full LRU clone!)
            val nextByPath = HashMap(readyByPath)
            val existingTable = nextByPath[path]
            val updatedTable = if (!pathHadEviction && existingTable != null) {
                existingTable.upsertSorted(bucketUs, img)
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
            val files = diskDir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return
            var totalBytes = files.sumOf { it.length() }
            val cap = maxDiskBytes
            if (totalBytes <= cap) return

            val oldestFirst = files.sortedBy { it.lastModified() }
            for (f in oldestFirst) {
                val len = f.length()
                val stem = f.name.removeSuffix(".jpg")
                if (f.delete()) {
                    knownDiskNames.remove(stem)
                    totalBytes -= len
                    if (totalBytes <= cap) break
                }
            }
        } catch (_: Throwable) {}
    }

    companion object {
        private const val MAX_DECODE_WORKERS = 3
        private const val MAX_RETRIEVER_SLOTS = 3
        private const val MAX_BATCH_REQUESTS_CEILING = 96
        private const val HIGH_PRIORITY_VISIBLE_COUNT = 20
        private const val MAX_ANCHORS_PER_CLIP = 20
        private const val MAX_PENDING_DISK_WRITES = 36
        private const val MAX_FAILURES_PER_TILE = 2
        private const val DISK_PRUNE_INTERVAL = 24
        private const val DISK_LANE_HANDOFF_MS = 16L
        private const val DISK_TOUCH_INTERVAL_MS = 300_000L // 5 min mtime throttle to avoid eMMC wear
        private const val LEGACY_FALLBACK_DELTA_US = 1_500_000L
        private const val MIN_KEEP_ENTRIES = 16
        private const val TILE_KEY_CACHE_LIMIT = 4096
        private const val DISK_CACHE_VERSION_PREFIX = "v2_"

        internal const val PRIORITY_VISIBLE = 0
        internal const val PRIORITY_REFINE = 1
        internal const val PRIORITY_PREFETCH = 2
        internal const val PRIORITY_ANCHOR = 3

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )
        private val sha256ThreadLocal: ThreadLocal<MessageDigest> = ThreadLocal.withInitial {
            MessageDigest.getInstance("SHA-256")
        }
        private val tileKeyCache = ConcurrentHashMap<String, String>(512)
        const val TILE_WIDTH_PX = 128
        const val TILE_HEIGHT_PX = 96
        const val DEFAULT_MAX_DISK_BYTES = 100L * 1024L * 1024L // 100 MB

        @Volatile
        var activeProfile: ThumbnailProfile = ThumbnailProfile.DEFAULT_MID

        @Volatile
        var defaultMaxMemEntries: Int = ThumbnailProfile.DEFAULT_MID.maxMemEntries

        @Volatile
        var defaultMaxMemBytes: Long = ThumbnailProfile.DEFAULT_MID.maxMemBytes

        @Volatile
        var defaultMaxDecodeWorkers: Int = ThumbnailProfile.DEFAULT_MID.maxDecodeWorkers

        @Volatile
        var activeInstance: ThumbnailService? = null

        /**
         * Updates the process-wide hardware/thermal thumbnail profile and notifies any live
         * [ThumbnailService] instance immediately.
         */
        fun applyGlobalProfile(newProfile: ThumbnailProfile) {
            activeProfile = newProfile
            defaultMaxMemEntries = newProfile.maxMemEntries
            defaultMaxMemBytes = minOf(newProfile.maxMemBytes, newProfile.maxGpuTextureBytes)
            defaultMaxDecodeWorkers = newProfile.maxDecodeWorkers
            activeInstance?.applyProfile(newProfile)
        }

        fun trimActiveMemory(maxKeepEntries: Int) {
            activeInstance?.trimMemory(maxKeepEntries)
        }

        private fun compareTasks(a: PendingTask, b: PendingTask): Int {
            val p = a.priority.compareTo(b.priority)
            return if (p != 0) p else a.order.compareTo(b.order)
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
         * Formats the versioned disk cache stem name (`v2_<tileKey>_<fingerprint>`).
         * Pure Kotlin for deterministic JVM verification.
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
         * Plans evenly-spaced anchor timestamps strictly inside a clip's active source range
         * so fast scrolling always finds a nearby real frame without crossing trim boundaries.
         * Pure Kotlin for JVM unit testing without Android dependencies.
         */
        internal fun planAnchorTimestampsUs(
            sourceInUs: Long,
            sourceOutUs: Long,
            maxAnchors: Int = MAX_ANCHORS_PER_CLIP,
            minStepUs: Long = 2_000_000L
        ): LongArray {
            val startUs = sourceInUs.coerceAtLeast(0L)
            val endUs = sourceOutUs.coerceAtLeast(startUs)
            val spanUs = endUs - startUs
            if (maxAnchors <= 0) return LongArray(0)
            if (spanUs <= 0L) return longArrayOf(startUs)

            val rawStepUs = maxOf(minStepUs, spanUs / maxAnchors)
            // Quantize step to 500ms bucket multiples for clean cache reuse
            val stepUs = maxOf(500_000L, ((rawStepUs + 499_999L) / 500_000L) * 500_000L)
            val count = ((spanUs / stepUs) + 1L).toInt().coerceIn(1, maxAnchors)
            val out = LongArray(count)
            var t = startUs
            for (i in 0 until count) {
                val aligned = if (i == 0) {
                    startUs
                } else {
                    bucketTimeUs(t.coerceAtMost(endUs)).coerceIn(startUs, endUs)
                }
                out[i] = aligned
                t += stepUs
            }
            return out
        }

        internal fun isStaticImagePath(path: String): Boolean {
            val dot = path.lastIndexOf('.')
            if (dot < 0 || dot >= path.length - 1) return false
            val ext = path.substring(dot + 1).lowercase()
            return ext == "jpg" || ext == "jpeg" || ext == "png" ||
                ext == "webp" || ext == "bmp" || ext == "heic" || ext == "heif"
        }

        /**
         * Lock-free, zero-allocation O(log n) exact + nearest bucket search.
         * Pure Kotlin for JVM unit testing without Android dependencies.
         */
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

        /**
         * Lock-free, zero-allocation O(log n) exact + range-bounded nearest bucket search.
         * Guarantees fallback tiles NEVER cross a clip's `[minUs, maxUs]` trim/split boundaries.
         */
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

        /**
         * Determines whether a decoded frame may be persisted to disk.
         * Coarse sync frames decoded during latency cooldown are NEVER persisted so they
         * cannot permanently poison the disk cache with wrong/shifted keyframes.
         */
        internal fun shouldPersistToDisk(
            isAccurate: Boolean,
            allowAccurateRefinement: Boolean
        ): Boolean = isAccurate || !allowAccurateRefinement

        /**
         * Canonicalizes static image clips to bucket 0 so photo clips decode once and reuse
         * that single bitmap across every timeline cell.
         */
        internal fun canonicalBucketUs(path: String, timeUs: Long): Long =
            if (isStaticImagePath(path)) 0L else bucketTimeUs(timeUs)

        /**
         * Canonicalizes exact-timestamp requests: static images collapse to `0L`, while video
         * requests preserve the exact trim-clamped, speed-aware sample timestamp.
         */
        internal fun canonicalExactUs(path: String, timeUs: Long): Long =
            if (isStaticImagePath(path)) 0L else timeUs.coerceAtLeast(0L)

        /**
         * Quantizes timestamp to nearest bucket so timeline scrub hits cached keyframes.
         * Pure Kotlin for JVM unit testing without Android dependencies.
         */
        fun bucketTimeUs(timeUs: Long, bucketStepUs: Long = 500_000L): Long {
            require(bucketStepUs > 0L) { "bucketStepUs must be > 0" }
            return (timeUs.coerceAtLeast(0L) / bucketStepUs) * bucketStepUs
        }

        /**
         * Deterministic SHA-256 cache key for source media tile using a ThreadLocal digest
         * and bounded cache to eliminate per-tick crypto allocations.
         * Pure Kotlin for JVM unit testing without Android dependencies.
         */
        fun tileKey(path: String, bucketUs: Long): String {
            val input = "$path:$bucketUs"
            tileKeyCache[input]?.let { return it }
            val md = sha256ThreadLocal.get() ?: MessageDigest.getInstance("SHA-256")
            md.reset()
            val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
            val chars = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[b ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[b and 0x0F]
            }
            val result = String(chars)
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
