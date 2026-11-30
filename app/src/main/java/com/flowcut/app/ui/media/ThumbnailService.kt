package com.flowcut.app.ui.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Process
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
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
 * ThumbnailService provides real-time, resource-conscious background-decoded filmstrip
 * tile thumbnails for main-track video and image clips on TimelineCanvas.
 *
 * Architecture:
 * - Priority Worker Engine: 1 fast disk-cache lane (never paused) + up to 2 adaptive
 *   hardware-decode workers pulling from a single prioritized queue (zero coroutine storms).
 * - Two-stage progressive rendering: coarse clip anchor prewarm + fine visible tiles
 *   with adaptive per-clip OPTION_CLOSEST vs OPTION_CLOSEST_SYNC selection.
 * - Strict memory & codec stewardship: RGB_565 bitmaps, byte-budgeted + count-budgeted LRU,
 *   async bounded disk writer, max 2 MediaMetadataRetriever slots with 3s idle auto-release.
 * - Enforces Rule R10: lock-free, zero-allocation O(log n) peek() with nearest-tile fallback.
 */
class ThumbnailService(
    val diskDir: File,
    private val scope: CoroutineScope,
    @Volatile private var maxMemEntries: Int = defaultMaxMemEntries,
    private val maxDiskBytes: Long = DEFAULT_MAX_DISK_BYTES,
    @Volatile private var maxMemBytes: Long = defaultMaxMemBytes
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        maxMemEntries: Int = defaultMaxMemEntries,
        maxDiskBytes: Long = DEFAULT_MAX_DISK_BYTES
    ) : this(
        context.noBackupFilesDir.resolve("main_thumbnails"),
        scope,
        maxMemEntries,
        maxDiskBytes,
        defaultMaxMemBytes
    )

    enum class ThrottleMode {
        /** Playhead idle/settled: 2 decode workers + adaptive accurate seeking. */
        FULL,
        /** Active scrubbing / playing: 1 background keyframe worker + live disk cache. */
        SINGLE_LANE,
        /** Ultra-fast fling: serve disk cache live, pause hardware decode until speed drops. */
        DISK_ONLY
    }

    data class TileRequest(val path: String, val timeUs: Long) {
        val bucketUs: Long = bucketTimeUs(timeUs)
        val key: String by lazy(LazyThreadSafetyMode.PUBLICATION) { tileKey(path, bucketUs) }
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
        val byteSize: Long
    )

    private class PendingTask(
        val key: String,
        val path: String,
        val bucketUs: Long,
        var priority: Int,
        var order: Int,
        var onChanged: () -> Unit,
        var diskChecked: Boolean = false
    )

    private class DiskWriteItem(
        val key: String,
        val bitmap: Bitmap
    )

    private class LongBitmapTable(
        val buckets: LongArray,
        val bitmaps: Array<ImageBitmap>
    ) {
        fun getNearest(bucketUs: Long, maxDeltaUs: Long): ImageBitmap? {
            val idx = findNearestBucketIndex(buckets, bucketUs, maxDeltaUs)
            return if (idx >= 0) bitmaps[idx] else null
        }
    }

    private class RetrieverSlot(
        var path: String,
        val retriever: MediaMetadataRetriever,
        var lastUsedMs: Long,
        var inUse: Boolean = false
    )

    // Copy-on-write memory cache: reads in peek() are strictly lock-free and zero-allocation (Rule R10)
    @Volatile
    private var ready: Map<String, CachedTile> = emptyMap()

    @Volatile
    private var readyByPath: Map<String, LongBitmapTable> = emptyMap()

    private var totalMemBytes: Long = 0L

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
    private val clipFastAccurate = ConcurrentHashMap<String, Boolean>()

    /** Legacy binary pause hook (preserved for compatibility when throttleMode is unset). */
    var isPaused: () -> Boolean = { false }

    /** Velocity-adaptive throttle hook (FULL / SINGLE_LANE / DISK_ONLY). */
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

    private fun cancelIdleRelease() {
        synchronized(idleReleaseLock) {
            idleReleaseJob?.cancel()
            idleReleaseJob = null
        }
    }

    private fun scheduleIdleRelease() {
        synchronized(idleReleaseLock) {
            idleReleaseJob?.cancel()
            idleReleaseJob = scope.launch(Dispatchers.IO) {
                delay(IDLE_RETRIEVER_RELEASE_MS)
                val idle = synchronized(queueLock) {
                    pendingQueue.isEmpty() && activeKeys.isEmpty()
                }
                if (idle) {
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

        synchronized(retrieverPoolLock) {
            if (poolCleared) return null
            val exact = retrieverPool.firstOrNull { !it.inUse && it.path == path }
            if (exact != null) {
                exact.inUse = true
                exact.lastUsedMs = now
                return exact
            }
            val maxSlots = defaultMaxDecodeWorkers.coerceIn(1, MAX_RETRIEVER_SLOTS)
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
        synchronized(retrieverPoolLock) {
            if (broken || poolCleared) {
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

    private fun buildPathTable(source: Map<String, CachedTile>, targetPath: String): LongBitmapTable? {
        val list = ArrayList<CachedTile>()
        for (tile in source.values) {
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

    private fun rebuildPathIndex(source: Map<String, CachedTile>): Map<String, LongBitmapTable> {
        if (source.isEmpty()) return emptyMap()
        val grouped = HashMap<String, ArrayList<CachedTile>>()
        for (tile in source.values) {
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
        } else {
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
        synchronized(notifyLock) {
            if (now - lastNotifyTimeMs >= NOTIFY_THROTTLE_MS) {
                lastNotifyTimeMs = now
                pendingNotifyJob?.cancel()
                pendingNotifyJob = null
                scope.launch(Dispatchers.Main) { onChanged() }
            } else if (pendingNotifyJob == null || pendingNotifyJob?.isActive != true) {
                val waitMs = (NOTIFY_THROTTLE_MS - (now - lastNotifyTimeMs)).coerceAtLeast(16L)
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
    }

    /**
     * Hot-path safe lookup for TimelineCanvas onDraw (Rule R10).
     * Strictly lock-free, zero heap allocation, and zero disk/network I/O.
     * Returns exact bucket hit when ready, or nearest cached/anchor tile within
     * MAX_FALLBACK_DELTA_US so filmstrips display real frames immediately while scrolling.
     */
    fun peek(path: String, timeUs: Long): ImageBitmap? {
        if (path.isEmpty()) return null
        val table = readyByPath[path] ?: return null
        return table.getNearest(bucketTimeUs(timeUs), MAX_FALLBACK_DELTA_US)
    }

    /**
     * Enqueues prioritized visible + directional prefetch tiles in O(n) without spawning
     * per-tile coroutines or aborting already-running hardware decodes.
     * Caller order defines priority (tiles closest to playhead first).
     */
    fun requestTiles(requests: List<TileRequest>, onChanged: () -> Unit) {
        if (requests.isEmpty()) {
            cancelStaleRequests(emptySet())
            return
        }

        val capped = if (requests.size > MAX_BATCH_REQUESTS) {
            requests.subList(0, MAX_BATCH_REQUESTS)
        } else {
            requests
        }

        val reqKeys = HashSet<String>(capped.size * 2)
        for (req in capped) {
            if (req.path.isNotEmpty()) {
                reqKeys.add(req.key)
            }
        }

        val currentReady = ready
        synchronized(queueLock) {
            // Drop stale visible/prefetch entries that scrolled out of view; keep low-priority anchors
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.priority < PRIORITY_ANCHOR && !reqKeys.contains(entry.key)) {
                    iter.remove()
                }
            }

            var orderCounter = 0
            for (req in capped) {
                if (req.path.isEmpty()) continue
                val key = req.key
                if (currentReady.containsKey(key) || activeKeys.contains(key)) continue
                if ((failureCounts[key] ?: 0) >= MAX_FAILURES_PER_TILE) continue

                val priority = if (orderCounter < HIGH_PRIORITY_VISIBLE_COUNT) {
                    PRIORITY_VISIBLE
                } else {
                    PRIORITY_PREFETCH
                }
                val existing = pendingQueue[key]
                if (existing != null) {
                    if (priority < existing.priority || (priority == existing.priority && orderCounter < existing.order)) {
                        existing.priority = priority
                        existing.order = orderCounter
                    }
                    existing.onChanged = onChanged
                } else {
                    pendingQueue[key] = PendingTask(
                        key = key,
                        path = req.path,
                        bucketUs = req.bucketUs,
                        priority = priority,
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

    /**
     * Schedules a lightweight background coarse anchor strip across clips so any scroll
     * position immediately displays real frames via nearest-tile fallback while exact tiles decode.
     */
    fun prewarmClipAnchors(clips: List<ClipAnchorSpec>, onChanged: () -> Unit) {
        if (clips.isEmpty()) return
        val currentReady = ready
        var orderCounter = 0

        synchronized(queueLock) {
            // Replace previous anchor tasks with current project's anchor plan
            val iter = pendingQueue.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.priority >= PRIORITY_ANCHOR) {
                    iter.remove()
                }
            }

            var totalQueued = 0
            for (clip in clips) {
                if (clip.path.isEmpty() || totalQueued >= MAX_TOTAL_ANCHORS) continue
                val timestamps = planAnchorTimestampsUs(
                    sourceInUs = clip.sourceInUs,
                    sourceOutUs = clip.sourceOutUs,
                    maxAnchors = MAX_ANCHORS_PER_CLIP
                )
                for (tUs in timestamps) {
                    if (totalQueued >= MAX_TOTAL_ANCHORS) break
                    val bucketUs = bucketTimeUs(tUs)
                    val key = tileKey(clip.path, bucketUs)
                    if (currentReady.containsKey(key) || activeKeys.contains(key) || pendingQueue.containsKey(key)) {
                        continue
                    }
                    if ((failureCounts[key] ?: 0) >= MAX_FAILURES_PER_TILE) continue
                    pendingQueue[key] = PendingTask(
                        key = key,
                        path = clip.path,
                        bucketUs = bucketUs,
                        priority = PRIORITY_ANCHOR,
                        order = orderCounter++,
                        onChanged = onChanged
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
     * Cancels queued visible/prefetch tasks that scrolled out of view.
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
        clipFastAccurate.clear()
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
        synchronized(this) {
            ready = emptyMap()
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
     * without wiping the most recently used tiles currently visible on screen.
     */
    @Synchronized
    fun trimMemory(maxKeepEntries: Int) {
        val target = maxKeepEntries.coerceAtLeast(0)
        releaseUnusedRetrievers()
        if (ready.size <= target) return
        if (target == 0) {
            ready = emptyMap()
            readyByPath = emptyMap()
            totalMemBytes = 0L
            return
        }
        val next = LinkedHashMap(ready)
        var bytes = totalMemBytes
        while (next.size > target) {
            val oldest = next.entries.firstOrNull() ?: break
            next.remove(oldest.key)
            bytes = (bytes - oldest.value.byteSize).coerceAtLeast(0L)
        }
        ready = next
        totalMemBytes = bytes
        readyByPath = rebuildPathIndex(next)
    }

    /**
     * Clears all disk cache files.
     */
    fun clearDiskCache() {
        try {
            diskDir.listFiles()?.forEach { file ->
                try { file.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun ensureWorkersLocked() {
        if (poolCleared || pendingQueue.isEmpty()) return
        if (diskWorkerJob == null || diskWorkerJob?.isActive != true) {
            diskWorkerJob = scope.launch(Dispatchers.IO) { runDiskWorker() }
        }
        val activeLimit = defaultMaxDecodeWorkers.coerceIn(1, MAX_DECODE_WORKERS)
        for (i in 0 until activeLimit) {
            if (decodeWorkerJobs[i] == null || decodeWorkerJobs[i]?.isActive != true) {
                val workerIdx = i
                decodeWorkerJobs[i] = scope.launch(Dispatchers.IO) { runDecodeWorker(workerIdx) }
            }
        }
    }

    /**
     * Fast Disk-Cache Lane: serves cached JPEG tiles (<1ms) continuously even during rapid
     * scrolling/flinging without ever acquiring a hardware decoder.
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

            val diskFile = File(diskDir, "${candidate.key}.jpg")
            if (!diskFile.exists() || diskFile.length() <= 0L) {
                continue
            }

            // Claim the key before decoding disk JPEG so decode workers don't duplicate it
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
                        byteSize = cachedBmp.allocationByteCount.toLong().coerceAtLeast(1024L)
                    )
                    notifyChangeThrottled(candidate.onChanged)
                } else {
                    // Corrupt disk file: delete and re-queue for hardware decode
                    try { diskFile.delete() } catch (_: Throwable) {}
                    synchronized(queueLock) {
                        if (!poolCleared && !ready.containsKey(candidate.key)) {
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
     * Adaptive Decode Worker:
     * - Worker 0 runs in FULL and SINGLE_LANE (live real-time decoding while scrolling!).
     * - Worker 1 runs ONLY in FULL (burst fill when settled without starving PreviewRenderer).
     */
    private suspend fun runDecodeWorker(workerIndex: Int) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {}

        while (!poolCleared) {
            coroutineContext.ensureActive()

            val mode = currentThrottleMode()
            val allowedToDecode = when (mode) {
                ThrottleMode.FULL -> true
                ThrottleMode.SINGLE_LANE -> workerIndex == 0
                ThrottleMode.DISK_ONLY -> false
            }

            if (!allowedToDecode) {
                val hasWork = synchronized(queueLock) { pendingQueue.isNotEmpty() }
                if (!hasWork) {
                    synchronized(queueLock) { decodeWorkerJobs[workerIndex] = null }
                    checkGeneratingState()
                    return
                }
                delay(PAUSE_POLL_MS)
                continue
            }

            val task: PendingTask? = synchronized(queueLock) {
                var best: PendingTask? = null
                for (candidate in pendingQueue.values) {
                    // During active scroll/play (SINGLE_LANE), skip low-priority anchor prewarm
                    if (mode == ThrottleMode.SINGLE_LANE && candidate.priority >= PRIORITY_ANCHOR) {
                        continue
                    }
                    if (best == null || compareTasks(candidate, best) < 0) {
                        best = candidate
                    }
                }
                if (best == null) {
                    // If only anchor tasks remain during SINGLE_LANE, pause briefly rather than spinning
                    if (mode == ThrottleMode.SINGLE_LANE && pendingQueue.isNotEmpty()) {
                        null
                    } else {
                        decodeWorkerJobs[workerIndex] = null
                        return
                    }
                } else {
                    pendingQueue.remove(best.key)
                    activeKeys.add(best.key)
                    best
                }
            }
            if (task == null) {
                delay(PAUSE_POLL_MS * 2)
                continue
            }

            try {
                if (ready.containsKey(task.key)) {
                    continue
                }
                val preferAccurate = (mode == ThrottleMode.FULL && task.priority <= PRIORITY_VISIBLE)
                val decoded = decodeTileBitmap(task.path, task.bucketUs, task.key, preferAccurate)
                if (decoded != null) {
                    failureCounts.remove(task.key)
                    publish(
                        key = task.key,
                        path = task.path,
                        bucketUs = task.bucketUs,
                        img = decoded.asImageBitmap(),
                        byteSize = decoded.allocationByteCount.toLong().coerceAtLeast(1024L)
                    )
                    notifyChangeThrottled(task.onChanged)
                    enqueueDiskWrite(task.key, decoded)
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
        }
    }

    private fun decodeDiskCacheBitmap(diskFile: File): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(diskFile.absolutePath, opts)
            if (bmp != null) {
                diskFile.setLastModified(System.currentTimeMillis())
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
        preferAccurate: Boolean
    ): Bitmap? {
        coroutineContext.ensureActive()

        // Fast disk check in case diskWorker hadn't reached this task yet
        val diskFile = File(diskDir, "$key.jpg")
        if (diskFile.exists() && diskFile.length() > 0L) {
            val cached = decodeDiskCacheBitmap(diskFile)
            if (cached != null) return cached
        }

        val srcFile = File(path)
        if (!srcFile.exists() || !srcFile.isFile) {
            failureCounts[key] = MAX_FAILURES_PER_TILE
            return null
        }

        if (isStaticImagePath(path)) {
            return decodeStaticImageTile(path)
        }

        val slot = checkoutRetrieverSlot(path) ?: return null
        var broken = false
        return try {
            coroutineContext.ensureActive()
            val targetUs = bucketUs.coerceAtLeast(0L)
            val useAccurate = preferAccurate && (clipFastAccurate[path] != false)
            val rawBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                if (useAccurate) {
                    val t0Ns = System.nanoTime()
                    val accurateBmp = slot.retriever.getScaledFrameAtTime(
                        targetUs,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        TILE_WIDTH_PX,
                        TILE_HEIGHT_PX
                    )
                    val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L
                    if (elapsedMs > ACCURATE_DECODE_BUDGET_MS) {
                        clipFastAccurate[path] = false
                    } else if (accurateBmp != null) {
                        clipFastAccurate.putIfAbsent(path, true)
                    }
                    accurateBmp ?: slot.retriever.getScaledFrameAtTime(
                        targetUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        TILE_WIDTH_PX,
                        TILE_HEIGHT_PX
                    )
                } else {
                    slot.retriever.getScaledFrameAtTime(
                        targetUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        TILE_WIDTH_PX,
                        TILE_HEIGHT_PX
                    ) ?: slot.retriever.getScaledFrameAtTime(
                        targetUs,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        TILE_WIDTH_PX,
                        TILE_HEIGHT_PX
                    )
                }
            } else {
                slot.retriever.getFrameAtTime(
                    targetUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                )
            }
            normalizeVideoTileBitmap(rawBmp)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            broken = true
            null
        } finally {
            returnRetrieverSlot(slot, broken = broken)
        }
    }

    private fun normalizeVideoTileBitmap(raw: Bitmap?): Bitmap? {
        if (raw == null) return null
        val w = raw.width
        val h = raw.height
        if (w <= 0 || h <= 0) return null
        var working = raw
        if (w > TILE_WIDTH_PX * 2 || h > TILE_HEIGHT_PX * 2) {
            val scale = minOf(TILE_WIDTH_PX.toFloat() / w, TILE_HEIGHT_PX.toFloat() / h)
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
        if (working.config != Bitmap.Config.RGB_565) {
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

    private fun decodeStaticImageTile(path: String): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null
            var sample = 1
            while (srcW / (sample * 2) >= TILE_WIDTH_PX && srcH / (sample * 2) >= TILE_HEIGHT_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = BitmapFactory.decodeFile(path, opts) ?: return null
            normalizeVideoTileBitmap(raw)
        } catch (_: Throwable) {
            null
        }
    }

    private fun enqueueDiskWrite(key: String, bmp: Bitmap) {
        if (poolCleared) return
        synchronized(diskWriteLock) {
            if (diskWriteQueue.size >= MAX_PENDING_DISK_WRITES) {
                diskWriteQueue.removeFirst()
            }
            diskWriteQueue.addLast(DiskWriteItem(key, bmp))
            if (diskWriterJob == null || diskWriterJob?.isActive != true) {
                diskWriterJob = scope.launch(Dispatchers.IO) { runDiskWriter() }
            }
        }
    }

    private suspend fun runDiskWriter() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {}

        while (!poolCleared) {
            coroutineContext.ensureActive()
            if (currentThrottleMode() == ThrottleMode.DISK_ONLY ||
                com.flowcut.app.shared.BackgroundWorkGate.shouldDeferHeavyWork()
            ) {
                val hasWork = synchronized(diskWriteLock) { diskWriteQueue.isNotEmpty() }
                if (!hasWork) {
                    synchronized(diskWriteLock) { diskWriterJob = null }
                    return
                }
                delay(PAUSE_POLL_MS * 2)
                continue
            }
            val item = synchronized(diskWriteLock) {
                if (diskWriteQueue.isEmpty()) {
                    diskWriterJob = null
                    return
                }
                diskWriteQueue.removeFirst()
            }
            persistTileToDisk(item.key, item.bitmap)
        }
    }

    private fun persistTileToDisk(key: String, bmp: Bitmap) {
        try {
            if (bmp.isRecycled) return
            val diskFile = File(diskDir, "$key.jpg")
            if (diskFile.exists() && diskFile.length() > 0L) return
            val temp = File(diskDir, "$key.jpg.tmp")
            FileOutputStream(temp).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 76, fos)
            }
            if (diskFile.exists()) diskFile.delete()
            if (temp.renameTo(diskFile)) {
                diskFile.setLastModified(System.currentTimeMillis())
                if (diskWritesSincePrune.incrementAndGet() >= DISK_PRUNE_INTERVAL) {
                    diskWritesSincePrune.set(0)
                    pruneDiskCache()
                }
            } else {
                temp.delete()
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    private fun publish(key: String, path: String, bucketUs: Long, img: ImageBitmap, byteSize: Long) {
        val next = LinkedHashMap(ready)
        var bytes = totalMemBytes
        val prev = next.remove(key)
        if (prev != null) {
            bytes = (bytes - prev.byteSize).coerceAtLeast(0L)
        }
        next[key] = CachedTile(path, bucketUs, img, byteSize)
        bytes += byteSize

        var evictedPaths: HashSet<String>? = null
        while (next.size > maxMemEntries || (bytes > maxMemBytes && next.size > MIN_KEEP_ENTRIES)) {
            val oldestEntry = next.entries.firstOrNull() ?: break
            next.remove(oldestEntry.key)
            bytes = (bytes - oldestEntry.value.byteSize).coerceAtLeast(0L)
            val evictedPath = oldestEntry.value.path
            if (evictedPath != path) {
                if (evictedPaths == null) evictedPaths = HashSet(2)
                evictedPaths.add(evictedPath)
            }
        }
        ready = next
        totalMemBytes = bytes

        // Incremental index update: only rebuild LongBitmapTable for affected path(s)
        val nextByPath = HashMap(readyByPath)
        val updatedTable = buildPathTable(next, path)
        if (updatedTable != null) {
            nextByPath[path] = updatedTable
        } else {
            nextByPath.remove(path)
        }
        if (evictedPaths != null) {
            for (ep in evictedPaths) {
                val epTable = buildPathTable(next, ep)
                if (epTable != null) {
                    nextByPath[ep] = epTable
                } else {
                    nextByPath.remove(ep)
                }
            }
        }
        readyByPath = nextByPath
    }

    private fun pruneDiskCache() {
        try {
            val files = diskDir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return
            var totalBytes = files.sumOf { it.length() }
            if (totalBytes <= maxDiskBytes) return

            val oldestFirst = files.sortedBy { it.lastModified() }
            for (f in oldestFirst) {
                val len = f.length()
                if (f.delete()) {
                    totalBytes -= len
                    if (totalBytes <= maxDiskBytes) break
                }
            }
        } catch (_: Throwable) {}
    }

    companion object {
        private const val MAX_DECODE_WORKERS = 2
        private const val MAX_RETRIEVER_SLOTS = 2
        private const val MAX_BATCH_REQUESTS = 64
        private const val HIGH_PRIORITY_VISIBLE_COUNT = 18
        private const val MAX_ANCHORS_PER_CLIP = 20
        private const val MAX_TOTAL_ANCHORS = 80
        private const val MAX_PENDING_DISK_WRITES = 32
        private const val MAX_FAILURES_PER_TILE = 2
        private const val DISK_PRUNE_INTERVAL = 24
        private const val NOTIFY_THROTTLE_MS = 45L
        private const val PAUSE_POLL_MS = 24L
        private const val IDLE_RETRIEVER_RELEASE_MS = 3_000L
        private const val ACCURATE_DECODE_BUDGET_MS = 55L
        private const val MAX_FALLBACK_DELTA_US = 6_000_000L
        private const val MIN_KEEP_ENTRIES = 16

        private const val PRIORITY_VISIBLE = 0
        private const val PRIORITY_PREFETCH = 1
        private const val PRIORITY_ANCHOR = 2

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )
        const val TILE_WIDTH_PX = 128
        const val TILE_HEIGHT_PX = 96
        const val DEFAULT_MAX_DISK_BYTES = 100L * 1024L * 1024L // 100 MB

        @Volatile
        var defaultMaxMemEntries: Int = 256

        @Volatile
        var defaultMaxMemBytes: Long = 8L * 1024L * 1024L // 8 MB (~320 RGB_565 128x96 tiles)

        @Volatile
        var defaultMaxDecodeWorkers: Int = MAX_DECODE_WORKERS

        @Volatile
        var activeInstance: ThumbnailService? = null

        fun trimActiveMemory(maxKeepEntries: Int) {
            activeInstance?.trimMemory(maxKeepEntries)
        }

        private fun compareTasks(a: PendingTask, b: PendingTask): Int {
            val p = a.priority.compareTo(b.priority)
            return if (p != 0) p else a.order.compareTo(b.order)
        }

        /**
         * Plans evenly-spaced coarse anchor timestamps across a clip's active source range
         * so fast scrolling always finds a nearby real frame within MAX_FALLBACK_DELTA_US.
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
            if (spanUs <= 0L) return longArrayOf(bucketTimeUs(startUs))

            val rawStepUs = maxOf(minStepUs, spanUs / maxAnchors)
            // Quantize step to 500ms bucket multiples for clean cache reuse
            val stepUs = maxOf(500_000L, ((rawStepUs + 499_999L) / 500_000L) * 500_000L)
            val count = ((spanUs / stepUs) + 1L).toInt().coerceIn(1, maxAnchors)
            val out = LongArray(count)
            var t = startUs
            for (i in 0 until count) {
                out[i] = bucketTimeUs(t.coerceAtMost(endUs))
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
                    return mid
                }
            }
            var bestIdx = -1
            var bestDist = maxDeltaUs + 1L
            if (hi >= 0) {
                val d = targetUs - buckets[hi]
                if (d in 0L..maxDeltaUs && d < bestDist) {
                    bestDist = d
                    bestIdx = hi
                }
            }
            if (lo < size) {
                val d = buckets[lo] - targetUs
                if (d in 0L..maxDeltaUs && d < bestDist) {
                    bestIdx = lo
                }
            }
            return bestIdx
        }

        /**
         * Quantizes timestamp to nearest bucket so timeline scrub hits cached keyframes.
         * Pure Kotlin for JVM unit testing without Android dependencies.
         */
        fun bucketTimeUs(timeUs: Long, bucketStepUs: Long = 500_000L): Long {
            require(bucketStepUs > 0L) { "bucketStepUs must be > 0" }
            return (timeUs.coerceAtLeast(0L) / bucketStepUs) * bucketStepUs
        }

        /**
         * Deterministic SHA-256 cache key for source media tile.
         * Pure Kotlin for JVM unit testing without Android dependencies.
         */
        fun tileKey(path: String, bucketUs: Long): String {
            val input = "$path:$bucketUs"
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
            val chars = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[b ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[b and 0x0F]
            }
            return String(chars)
        }
    }
}

fun bucketTimeUs(timeUs: Long, bucketStepUs: Long = 500_000L): Long =
    ThumbnailService.bucketTimeUs(timeUs, bucketStepUs)

fun tileKey(path: String, bucketUs: Long): String =
    ThumbnailService.tileKey(path, bucketUs)
