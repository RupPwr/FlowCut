package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.perf.MemoryPressureLevel
import java.util.LinkedHashMap

/**
 * Deterministic lifecycle state machine coordinating Android `ON_STOP` / `ON_RESUME` and
 * `SurfaceHolder.Callback` (`surfaceDestroyed` / `surfaceCreated`) for [NativePreviewController].
 *
 * Guarantees both event orderings (`ON_STOP -> surfaceDestroyed -> ON_RESUME -> surfaceCreated`
 * and `ON_STOP -> surfaceDestroyed -> surfaceCreated -> ON_RESUME`, as well as surface-preserved
 * `ON_STOP -> ON_RESUME`) restore the exact preserved playhead exactly once without black frames
 * or duplicate decoder re-attachments.
 */
class NativeBackgroundLifecycleState {
    private val lock = Any()
    private var suspendedForBackground: Boolean = false
    private var surfaceReady: Boolean = false
    private var preservedPlayheadMs: Long = 0L
    private var pendingRestoreAfterSurface: Boolean = false
    private var surfaceRecreatedSinceStop: Boolean = false

    val isSuspendedForBackground: Boolean
        get() = synchronized(lock) { suspendedForBackground }

    val isSurfaceReady: Boolean
        get() = synchronized(lock) { surfaceReady }

    val lastPreservedPlayheadMs: Long
        get() = synchronized(lock) { preservedPlayheadMs }

    data class RestoreDirective(
        val playheadMs: Long,
        val forceReattachLayers: Boolean
    )

    /**
     * Records transition into Android `ON_STOP`. Returns `true` if this call transitioned from
     * foreground to background (idempotent if called multiple times while stopped).
     */
    fun onStop(currentPlayheadMs: Long): Boolean = synchronized(lock) {
        if (suspendedForBackground) return false
        suspendedForBackground = true
        preservedPlayheadMs = currentPlayheadMs.coerceAtLeast(0L)
        pendingRestoreAfterSurface = false
        surfaceRecreatedSinceStop = false
        true
    }

    /** Updates preserved playhead if an external seek arrives while backgrounded. */
    fun updatePreservedPlayheadIfSuspended(positionMs: Long) = synchronized(lock) {
        if (suspendedForBackground || pendingRestoreAfterSurface) {
            preservedPlayheadMs = positionMs.coerceAtLeast(0L)
        }
    }

    /** Records `SurfaceHolder.Callback.surfaceDestroyed`. */
    fun onSurfaceDestroyed() = synchronized(lock) {
        surfaceReady = false
        if (suspendedForBackground || pendingRestoreAfterSurface) {
            surfaceRecreatedSinceStop = true
        }
    }

    /**
     * Records `SurfaceHolder.Callback.surfaceCreated` / window re-attach.
     * Returns a non-null [RestoreDirective] if `ON_RESUME` already arrived while waiting for the
     * surface to be recreated; otherwise returns `null`.
     */
    fun onSurfaceCreated(): RestoreDirective? = synchronized(lock) {
        surfaceReady = true
        if (pendingRestoreAfterSurface && !suspendedForBackground) {
            pendingRestoreAfterSurface = false
            val force = surfaceRecreatedSinceStop
            surfaceRecreatedSinceStop = false
            return RestoreDirective(preservedPlayheadMs, forceReattachLayers = force)
        }
        null
    }

    /**
     * Records Android `ON_RESUME`.
     * - If the surface is already ready, returns a [RestoreDirective] immediately.
     * - If the surface was destroyed and has not yet been recreated, defers restoration until
     *   [onSurfaceCreated] runs and returns `null`.
     * - If not previously stopped, returns `null`.
     */
    fun onResume(): RestoreDirective? = synchronized(lock) {
        if (!suspendedForBackground) return null
        suspendedForBackground = false
        if (surfaceReady) {
            val force = surfaceRecreatedSinceStop
            surfaceRecreatedSinceStop = false
            pendingRestoreAfterSurface = false
            RestoreDirective(preservedPlayheadMs, forceReattachLayers = force)
        } else {
            pendingRestoreAfterSurface = true
            null
        }
    }

    fun reset() = synchronized(lock) {
        suspendedForBackground = false
        surfaceReady = false
        preservedPlayheadMs = 0L
        pendingRestoreAfterSurface = false
        surfaceRecreatedSinceStop = false
    }
}

/**
 * Pure Kotlin mirror of C++ `NativePerformanceGovernor` tier ceilings and memory trim mappings.
 * Used for deterministic cross-device budgeting and unit-test verification against C++ constants.
 */
object NativeTierBudgetPolicy {
    const val TRIM_LEVEL_SOFT: Int = 0
    const val TRIM_LEVEL_AGGRESSIVE: Int = 1
    const val TRIM_LEVEL_EMERGENCY: Int = 2

    const val EXPORT_OVERLAY_BUDGET_LOW_BYTES: Long = 64L * 1024L * 1024L
    const val EXPORT_OVERLAY_BUDGET_MID_BYTES: Long = 128L * 1024L * 1024L
    const val EXPORT_OVERLAY_BUDGET_HIGH_BYTES: Long = 256L * 1024L * 1024L

    fun mapMemoryPressureToNativeTrimLevel(level: MemoryPressureLevel): Int = when (level) {
        MemoryPressureLevel.SOFT -> TRIM_LEVEL_SOFT
        MemoryPressureLevel.AGGRESSIVE -> TRIM_LEVEL_AGGRESSIVE
        MemoryPressureLevel.EMERGENCY -> TRIM_LEVEL_EMERGENCY
    }

    fun swMainMaxShortSidePx(tier: String, activePreviewCapPx: Int): Int {
        val tierCap = when (tier.uppercase()) {
            "LOW" -> 540
            "HIGH" -> 1080
            else -> 720
        }
        val activeCap = if (activePreviewCapPx > 0) activePreviewCapPx else tierCap
        return minOf(tierCap, activeCap).coerceIn(360, 1080)
    }

    fun swPipMaxShortSidePx(tier: String): Int = when (tier.uppercase()) {
        "LOW" -> 360
        else -> 540
    }

    fun swThreadCount(tier: String, isMain: Boolean, hwCores: Int): Int {
        val safeCores = hwCores.coerceAtLeast(1)
        return if (tier.uppercase() == "LOW") {
            if (isMain) 2 else 1
        } else {
            if (isMain) safeCores.coerceIn(2, 4) else 2
        }
    }

    fun fboPoolMaxEntries(tier: String): Int = when (tier.uppercase()) {
        "LOW" -> 10
        "HIGH" -> 18
        else -> 14
    }

    fun imageCacheMaxTextures(tier: String): Int = when (tier.uppercase()) {
        "LOW" -> 8
        "HIGH" -> 16
        else -> 12
    }

    fun exportOverlayCacheBudgetBytes(tier: String, lowMemoryMode: Boolean): Long {
        if (lowMemoryMode) return EXPORT_OVERLAY_BUDGET_LOW_BYTES
        return when (tier.uppercase()) {
            "LOW" -> EXPORT_OVERLAY_BUDGET_LOW_BYTES
            "HIGH" -> EXPORT_OVERLAY_BUDGET_HIGH_BYTES
            else -> EXPORT_OVERLAY_BUDGET_MID_BYTES
        }
    }
}

/**
 * Deduplicates opened file-descriptor handles by canonical URI within a single staging batch
 * (e.g. 50 split clips referencing 3 unique media URIs open at most 3 handles total) and closes
 * every opened handle cleanly on [close].
 */
class NativeUriFdDeduplicator<T : AutoCloseable>(
    private val opener: (canonicalUri: String) -> T?
) : AutoCloseable {
    private val openedByUri = LinkedHashMap<String, T>()
    private val failedUris = HashSet<String>()

    fun acquire(uri: String): T? {
        val canonical = uri.trim()
        if (canonical.isEmpty()) return null
        openedByUri[canonical]?.let { return it }
        if (failedUris.contains(canonical)) return null
        val handle = opener(canonical)
        if (handle != null) {
            openedByUri[canonical] = handle
        } else {
            failedUris.add(canonical)
        }
        return handle
    }

    val openedCount: Int
        get() = openedByUri.size

    override fun close() {
        for (handle in openedByUri.values) {
            try {
                handle.close()
            } catch (_: Throwable) {}
        }
        openedByUri.clear()
        failedUris.clear()
    }
}
