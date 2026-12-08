package com.flowcut.app.engine.proxy

import android.content.Context
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * ProxyStore manages persistent storage and lifecycle for PIP video proxies.
 *
 * Proxies are stored inside `context.noBackupFilesDir.resolve("pip_proxies")` with a default
 * size budget of 1 GB (1_024 MB). Oldest proxies are evicted according to LRU timestamp.
 *
 * Maintains a lock-free in-memory lookup table ([peekReadyProxyPath]) so the 60fps GL draw
 * thread can resolve ready proxy paths in O(1) with zero disk I/O, zero locks, and zero SHA-256
 * hashing (Rule R10).
 */
class ProxyStore(
    val proxyDir: File,
    val maxBytes: Long = DEFAULT_MAX_BYTES
) {
    constructor(context: Context, maxBytes: Long = DEFAULT_MAX_BYTES) : this(
        context.noBackupFilesDir.resolve("pip_proxies"),
        maxBytes
    )

    private val lock = Any()
    // Lock-free memory cache: sourcePath -> ready absolute proxy path (populated off GL thread)
    private val readyProxyBySource = ConcurrentHashMap<String, String>()
    private val sourceByKey = ConcurrentHashMap<String, String>()
    private val lastTouchMsByKey = ConcurrentHashMap<String, Long>()

    init {
        try {
            if (!proxyDir.exists()) {
                proxyDir.mkdirs()
            }
            cleanStaleTempFiles()
        } catch (_: Throwable) {}
    }

    /**
     * Lock-free, zero-disk-I/O, zero-allocation lookup safe for the 60fps GL draw thread (Rule R10).
     * Returns the ready proxy path if previously warmed, discovered, or committed in this session.
     */
    fun peekReadyProxyPath(sourcePath: String): String? {
        if (sourcePath.isEmpty()) return null
        return readyProxyBySource[sourcePath]
    }

    /**
     * Registers a known ready proxy path in the lock-free memory cache without blocking.
     */
    fun registerReadyProxy(sourcePath: String, key: String, proxyPath: String) {
        if (sourcePath.isNotEmpty() && proxyPath.isNotEmpty()) {
            readyProxyBySource[sourcePath] = proxyPath
            if (key.isNotEmpty()) {
                sourceByKey[key] = sourcePath
            }
        }
    }

    /**
     * Thread-safe lookup for a ready proxy (performs disk check; call off GL/Main thread).
     * Returns valid absolute file path ONLY when the .mp4 proxy is completely written,
     * throttling lastModified disk writes for LRU eviction.
     */
    fun getReadyProxyPath(sourcePath: String): String? {
        if (sourcePath.isEmpty()) return null
        val key = computeKeyForSource(sourcePath)
        sourceByKey[key] = sourcePath
        val resolved = getReadyProxyPathForKey(key)
        if (resolved != null) {
            readyProxyBySource[sourcePath] = resolved
        } else {
            readyProxyBySource.remove(sourcePath)
        }
        return resolved
    }

    /**
     * Looks up ready proxy by cache key.
     */
    fun getReadyProxyPathForKey(key: String): String? {
        if (key.isEmpty()) return null
        val proxyFile = getProxyFile(key)
        synchronized(lock) {
            if (proxyFile.exists() && proxyFile.isFile && proxyFile.length() > 0L) {
                val now = System.currentTimeMillis()
                val lastTouch = lastTouchMsByKey[key] ?: 0L
                if (now - lastTouch >= LRU_TOUCH_THROTTLE_MS) {
                    proxyFile.setLastModified(now)
                    lastTouchMsByKey[key] = now
                }
                val absPath = proxyFile.absolutePath
                sourceByKey[key]?.let { src -> readyProxyBySource[src] = absPath }
                return absPath
            }
        }
        sourceByKey[key]?.let { src -> readyProxyBySource.remove(src) }
        return null
    }

    /**
     * Computes cache key from source file attributes on disk.
     */
    fun computeKeyForSource(sourcePath: String): String {
        val file = File(sourcePath)
        val (size, mtime) = if (file.exists()) {
            Pair(file.length(), file.lastModified())
        } else {
            Pair(0L, 0L)
        }
        val key = computeCacheKey(sourcePath, size, mtime)
        if (sourcePath.isNotEmpty()) {
            sourceByKey[key] = sourcePath
        }
        return key
    }

    /**
     * Final proxy file destination for a given cache key.
     */
    fun getProxyFile(key: String): File = File(proxyDir, "$key.mp4")

    /**
     * Temporary proxy file written during transcode before atomic rename.
     */
    fun getTempProxyFile(key: String): File {
        if (!proxyDir.exists()) {
            try { proxyDir.mkdirs() } catch (_: Throwable) {}
        }
        return File(proxyDir, "$key.mp4.tmp")
    }

    /**
     * Atomically commits a completed temporary proxy file to its final destination.
     * Updates lastModified timestamp, refreshes the lock-free memory cache, and triggers budget pruning.
     */
    fun commitProxy(key: String, sourcePath: String? = null): File? {
        val temp = getTempProxyFile(key)
        val target = getProxyFile(key)
        synchronized(lock) {
            if (!proxyDir.exists()) {
                try { proxyDir.mkdirs() } catch (_: Throwable) {}
            }
            if (!temp.exists() || temp.length() == 0L) {
                try { temp.delete() } catch (_: Throwable) {}
                return null
            }
            if (target.exists()) {
                target.delete()
            }
            if (temp.renameTo(target)) {
                val now = System.currentTimeMillis()
                target.setLastModified(now)
                lastTouchMsByKey[key] = now
                val resolvedSource = sourcePath ?: sourceByKey[key]
                if (!resolvedSource.isNullOrEmpty()) {
                    sourceByKey[key] = resolvedSource
                    readyProxyBySource[resolvedSource] = target.absolutePath
                }
                pruneToBudget()
                return target
            }
            return null
        }
    }

    /**
     * Evicts oldest proxy files (lastModified ascending) until total directory size is <= maxBytes,
     * and cleans up abandoned .mp4.tmp files left behind by crashed transcodes.
     */
    fun pruneToBudget() {
        synchronized(lock) {
            try {
                cleanStaleTempFilesLocked()
                val files = proxyDir.listFiles()?.filter { it.isFile && it.name.endsWith(".mp4") } ?: return
                var totalBytes = files.sumOf { it.length() }
                if (totalBytes <= maxBytes) return

                val oldestFirst = files.sortedBy { it.lastModified() }
                for (f in oldestFirst) {
                    val len = f.length()
                    val evictedKey = f.name.removeSuffix(".mp4")
                    if (f.delete()) {
                        totalBytes -= len
                        lastTouchMsByKey.remove(evictedKey)
                        sourceByKey.remove(evictedKey)?.let { src ->
                            readyProxyBySource.remove(src)
                        }
                        if (totalBytes <= maxBytes) break
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    fun cleanStaleTempFiles(maxAgeMs: Long = STALE_TEMP_MAX_AGE_MS) {
        synchronized(lock) {
            cleanStaleTempFilesLocked(maxAgeMs)
        }
    }

    private fun cleanStaleTempFilesLocked(maxAgeMs: Long = STALE_TEMP_MAX_AGE_MS) {
        try {
            val cutoff = System.currentTimeMillis() - maxAgeMs
            proxyDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".mp4.tmp") && file.lastModified() < cutoff) {
                    try { file.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    /**
     * Deletes proxy files (both target and temp) associated with the given source path.
     */
    fun deleteProxyFor(sourcePath: String) {
        if (sourcePath.isEmpty()) return
        readyProxyBySource.remove(sourcePath)
        val key = computeKeyForSource(sourcePath)
        deleteProxyForKey(key)
    }

    /**
     * Deletes proxy files associated with the given cache key.
     */
    fun deleteProxyForKey(key: String) {
        if (key.isEmpty()) return
        synchronized(lock) {
            lastTouchMsByKey.remove(key)
            sourceByKey.remove(key)?.let { src -> readyProxyBySource.remove(src) }
            val target = getProxyFile(key)
            val temp = getTempProxyFile(key)
            try { if (target.exists()) target.delete() } catch (_: Throwable) {}
            try { if (temp.exists()) temp.delete() } catch (_: Throwable) {}
        }
    }

    /**
     * Clears all proxy files in the store.
     */
    fun clearAll() {
        synchronized(lock) {
            readyProxyBySource.clear()
            sourceByKey.clear()
            lastTouchMsByKey.clear()
            try {
                proxyDir.listFiles()?.forEach { file ->
                    try { file.delete() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 1_024L * 1024L * 1024L // 1 GB cap
        const val STALE_TEMP_MAX_AGE_MS: Long = 60L * 60L * 1000L // 1 hour
        const val LRU_TOUCH_THROTTLE_MS: Long = 60_000L // Avoid per-lookup filesystem writes

        /**
         * Computes deterministic SHA-256 cache key for source media.
         * Pure Kotlin for JVM unit testing without Android dependencies.
         */
        fun computeCacheKey(sourcePath: String, fileSize: Long, lastModifiedMs: Long): String {
            val input = "$sourcePath:$fileSize:$lastModifiedMs"
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /**
         * Computes proxy dimensions scaled down so longest side <= maxSide (default 640),
         * applying 90/270 degree rotation swap, avoiding upscaling for small sources,
         * and aligning both width and height to 16-pixel macroblocks when
         * [requireMacroblock16Alignment] is enabled (or 2-byte even multiples otherwise).
         */
        fun computeProxyDimensions(
            srcW: Int,
            srcH: Int,
            rotationDeg: Int,
            maxSide: Int = 640,
            requireMacroblock16Alignment: Boolean = DeviceCapabilityStore.currentQuirks().requireMacroblock16Alignment
        ): Pair<Int, Int> {
            val safeW = srcW.coerceAtLeast(1)
            val safeH = srcH.coerceAtLeast(1)
            val normalizedRot = ((rotationDeg % 360) + 360) % 360
            val (effW, effH) = if (normalizedRot == 90 || normalizedRot == 270) {
                Pair(safeH, safeW)
            } else {
                Pair(safeW, safeH)
            }
            val longest = maxOf(effW, effH)
            val (scaledW, scaledH) = if (longest > maxSide) {
                val scale = maxSide.toDouble() / longest.toDouble()
                Pair(
                    (effW * scale).roundToInt(),
                    (effH * scale).roundToInt()
                )
            } else {
                Pair(effW, effH)
            }
            val alignMask = if (requireMacroblock16Alignment) 15.inv() else 1.inv()
            val minDim = if (requireMacroblock16Alignment) 16 else 2
            val finalW = (scaledW and alignMask).coerceAtLeast(minDim)
            val finalH = (scaledH and alignMask).coerceAtLeast(minDim)
            return Pair(finalW, finalH)
        }
    }
}

fun computeCacheKey(sourcePath: String, fileSize: Long, lastModifiedMs: Long): String =
    ProxyStore.computeCacheKey(sourcePath, fileSize, lastModifiedMs)

fun computeProxyDimensions(
    srcW: Int,
    srcH: Int,
    rotationDeg: Int,
    maxSide: Int = 640,
    requireMacroblock16Alignment: Boolean = DeviceCapabilityStore.currentQuirks().requireMacroblock16Alignment
): Pair<Int, Int> =
    ProxyStore.computeProxyDimensions(srcW, srcH, rotationDeg, maxSide, requireMacroblock16Alignment)
