package com.flowcut.app.engine.export

import android.os.Handler
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceTier

/**
 * Factory creating a single sequential [ExportPipDecoder] instance on the export EGL thread.
 * Injectable for deterministic JVM unit testing without MediaCodec or EGL.
 */
fun interface ExportPipDecoderFactory {
    fun create(item: OverlayItem, allowHardware: Boolean): ExportPipDecoder?
}

/**
 * Bounded lifecycle & VPU-admission manager for sequential PiP video decoders during offline export.
 *
 * Guarantees:
 * - Lazy creation only when a PiP enters the current export frame window.
 * - Immediate window eviction (`timelineUs > pip.endUs`) so VPU/RAM slots are freed the instant
 *   a PiP finishes and never starve Main Video Decode + Export Encode on single-VPU devices.
 * - Safe concurrent HW PiP decoder cap (`0` on single-VPU, `preferSoftwarePipDecode`,
 *   `softwareOnly`, `lowMemoryMode`, or LOW/ULTRA_LOW tiers) routing PiPs to fast sequential SW
 *   `MediaCodec` while preserving the VPU for Main Clip + Export Encoder.
 * - Sticky per-item fallback tracking: if a sequential decoder fails or times out, it is released
 *   immediately and returns `null` so `ExportEngine` seamlessly falls back to `RetrieverPool`.
 */
class ExportPipDecoderManager(
    val maxHardwarePipDecoders: Int,
    val maxTotalPipDecoders: Int = DEFAULT_MAX_TOTAL_PIP_DECODERS,
    private val decoderFactory: ExportPipDecoderFactory
) {
    private class ActiveEntry(
        val itemId: String,
        val mediaPath: String,
        val startUs: Long,
        val endUs: Long,
        val decoder: ExportPipDecoder,
        var lastAccessTimelineUs: Long
    )

    private val activeEntries = LinkedHashMap<String, ActiveEntry>(maxTotalPipDecoders.coerceAtLeast(1))
    private val failedFallbackIds = HashSet<String>()
    private var released: Boolean = false

    val activeDecoderCount: Int
        get() = activeEntries.size

    val activeHardwareDecoderCount: Int
        get() {
            var count = 0
            for (entry in activeEntries.values) {
                if (entry.decoder.isUsingHardware) count++
            }
            return count
        }

    fun isFallbackOnly(itemId: String): Boolean = itemId in failedFallbackIds

    /**
     * Immediately releases any active PiP decoder whose timeline window has ended
     * (`timelineUs > entry.endUs`), freeing VPU and native buffer slots on the export EGL thread.
     */
    fun evictExpiredDecoders(timelineUs: Long): Int {
        if (activeEntries.isEmpty()) return 0
        var evicted = 0
        val it = activeEntries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (timelineUs > entry.endUs) {
                runCatching { entry.decoder.release() }
                it.remove()
                evicted++
            }
        }
        return evicted
    }

    /**
     * Acquires the sequential frame texture for [item] at [timelineUs], lazily opening a decoder
     * when the PiP enters its active window. Returns `null` when the caller should fall back to
     * `OverlayTextureCache.getOrUpdateVideoTexture(..., isSynchronous = true)` (`RetrieverPool`).
     */
    fun acquireFrameTexture(item: OverlayItem, timelineUs: Long): ExportPipFrameTexture? {
        if (released || item.type != LayerType.VIDEO || item.mediaPath.isEmpty()) return null
        if (item.id in failedFallbackIds) return null

        evictExpiredDecoders(timelineUs)

        var entry = activeEntries[item.id]
        if (entry != null && entry.mediaPath != item.mediaPath) {
            runCatching { entry.decoder.release() }
            activeEntries.remove(item.id)
            entry = null
        }

        if (entry == null) {
            evictLruIfAtCapacity()
            val allowHardware = activeHardwareDecoderCount < maxHardwarePipDecoders
            val decoder = runCatching { decoderFactory.create(item, allowHardware) }.getOrNull()
            if (decoder == null || decoder.isFailed) {
                runCatching { decoder?.release() }
                failedFallbackIds.add(item.id)
                return null
            }
            entry = ActiveEntry(
                itemId = item.id,
                mediaPath = item.mediaPath,
                startUs = item.startUs,
                endUs = item.endUs,
                decoder = decoder,
                lastAccessTimelineUs = timelineUs
            )
            activeEntries[item.id] = entry
        } else {
            entry.lastAccessTimelineUs = timelineUs
        }

        val sourceTimeUs = computeSourceTimeUs(item, timelineUs)
        val frame = runCatching { entry.decoder.decodeFrameAt(sourceTimeUs) }.getOrNull()
        if (frame != null && frame.texId > 0 && !entry.decoder.isFailed) {
            return frame
        }

        // Persistent decode failure or stall timeout: tear down immediately and mark sticky fallback.
        runCatching { entry.decoder.release() }
        activeEntries.remove(item.id)
        failedFallbackIds.add(item.id)
        return null
    }

    private fun evictLruIfAtCapacity() {
        val cap = maxTotalPipDecoders.coerceAtLeast(1)
        while (activeEntries.size >= cap) {
            var oldestKey: String? = null
            var oldestTime = Long.MAX_VALUE
            for ((key, entry) in activeEntries) {
                if (entry.lastAccessTimelineUs < oldestTime) {
                    oldestTime = entry.lastAccessTimelineUs
                    oldestKey = key
                }
            }
            val keyToRemove = oldestKey ?: break
            activeEntries.remove(keyToRemove)?.let { victim ->
                runCatching { victim.decoder.release() }
            }
        }
    }

    /** Unconditionally releases all active sequential decoders (called in ExportEngine finally). */
    fun releaseAll() {
        released = true
        for (entry in activeEntries.values) {
            runCatching { entry.decoder.release() }
        }
        activeEntries.clear()
        failedFallbackIds.clear()
    }

    companion object {
        const val DEFAULT_MAX_TOTAL_PIP_DECODERS: Int = 4

        /**
         * Resolves safe concurrent hardware PiP decoder slots during offline export.
         *
         * Reserves hardware VPU capacity for Main Clip Decode (A/B) + Export Encode:
         * - Single-VPU, `preferSoftwarePipDecode`, `softwareOnly`, `lowMemoryMode`, or LOW tiers: `0` HW
         *   (routes PiP export to fast sequential SW MediaCodec so the single VPU never starves).
         * - MID tier with >= 6 HW decoder instances: `1` HW PiP slot.
         * - HIGH / FLAGSHIP tier: up to `2` HW PiP slots after reserving 4 slots for Main + Encode.
         */
        fun resolveMaxHardwarePipDecoders(
            matrix: DeviceCapabilityMatrix,
            softwareOnly: Boolean,
            lowMemoryMode: Boolean
        ): Int {
            if (softwareOnly || lowMemoryMode || matrix.isSingleVpu || matrix.quirks.preferSoftwarePipDecode) {
                return 0
            }
            val hwInstances = matrix.profile.hwAvcDecInstances
            return when (matrix.deviceTier) {
                DeviceTier.ULTRA_LOW, DeviceTier.LOW -> 0
                DeviceTier.MID -> if (hwInstances >= 6) 1 else 0
                DeviceTier.HIGH, DeviceTier.FLAGSHIP -> (hwInstances - 4).coerceIn(0, 2)
            }
        }

        /** Computes clamped source timestamp (us) for a PiP [OverlayItem] at [timelineUs]. */
        fun computeSourceTimeUs(item: OverlayItem, timelineUs: Long): Long {
            val localUs = (timelineUs - item.startUs).coerceAtLeast(0L)
            val speedVal = if (item.speed > 0f) item.speed.toDouble() else 1.0
            val rawSourceUs = item.sourceInUs + (localUs.toDouble() * speedVal).toLong()
            return if (item.naturalDurationUs > 0L) {
                rawSourceUs.coerceIn(0L, (item.naturalDurationUs - 1_000L).coerceAtLeast(0L))
            } else {
                rawSourceUs.coerceAtLeast(0L)
            }
        }

        fun createDefault(
            matrix: DeviceCapabilityMatrix,
            softwareOnly: Boolean,
            lowMemoryMode: Boolean,
            callbackHandler: Handler,
            isCancelled: () -> Boolean = { false }
        ): ExportPipDecoderManager {
            val maxHw = resolveMaxHardwarePipDecoders(
                matrix = matrix,
                softwareOnly = softwareOnly,
                lowMemoryMode = lowMemoryMode
            )
            val baseMaxTotal = if (lowMemoryMode) 2 else DEFAULT_MAX_TOTAL_PIP_DECODERS
            val maxTotal = matrix.quirks.maxSafeConcurrentPipCap?.let {
                minOf(baseMaxTotal, it.coerceAtLeast(1))
            } ?: baseMaxTotal
            return ExportPipDecoderManager(
                maxHardwarePipDecoders = maxHw,
                maxTotalPipDecoders = maxTotal,
                decoderFactory = ExportPipDecoderFactory { item, allowHardware ->
                    ExportPipStreamDecoder(
                        itemId = item.id,
                        mediaPath = item.mediaPath,
                        allowHardware = allowHardware,
                        callbackHandler = callbackHandler,
                        intrinsicWidth = item.intrinsicWidth,
                        intrinsicHeight = item.intrinsicHeight,
                        disableOperatingRateKey = matrix.quirks.disableOperatingRateKey,
                        isCancelled = isCancelled
                    )
                }
            )
        }
    }
}
