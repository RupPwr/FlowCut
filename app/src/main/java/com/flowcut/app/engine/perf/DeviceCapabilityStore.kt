package com.flowcut.app.engine.perf

import android.content.Context
import java.util.concurrent.atomic.AtomicLong

/**
 * Single process-wide holder for the resolved [DeviceCapabilityMatrix].
 *
 * Replaces scattered `@Volatile` static globals (`OverlayTextureCache.defaultDeviceProfile`,
 * `ThumbnailService.activeProfile`, `FrameSource.activeDeviceProfile`) with one startup-initialized
 * store while keeping zero-allocation lock-free reads on hot render/UI paths.
 */
object DeviceCapabilityStore {

    private val initLock = Any()
    private val versionCounter = AtomicLong(0L)

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var matrix: DeviceCapabilityMatrix = DeviceCapabilityMatrix.DEFAULT

    @Volatile
    private var governorLevel: Level = Level.FULL

    /** Monotonic revision bumped on every matrix update so dependent caches can sync cheaply. */
    val version: Long get() = versionCounter.get()

    val isInitialized: Boolean get() = initialized

    /**
     * Initializes the store once from [DeviceProfileProbe] + [DeviceQuirkRegistry].
     * Subsequent calls return the cached matrix immediately unless [forceReprobe] is true.
     */
    fun initialize(context: Context, forceReprobe: Boolean = false): DeviceCapabilityMatrix {
        if (initialized && !forceReprobe) return matrix
        synchronized(initLock) {
            if (initialized && !forceReprobe) return matrix
            val probed = try {
                DeviceProfileProbe(context.applicationContext).probe()
            } catch (_: Throwable) {
                DeviceCapabilityMatrix.DEFAULT_PROFILE
            }
            val resolved = DeviceCapabilityMatrix.resolve(probed)
            matrix = resolved
            initialized = true
            versionCounter.incrementAndGet()
            return resolved
        }
    }

    /** Fast-path accessor that initializes lazily if called before Activity startup (e.g., ExportService). */
    fun getOrInitialize(context: Context): DeviceCapabilityMatrix =
        if (initialized) matrix else initialize(context)

    fun currentMatrix(): DeviceCapabilityMatrix = matrix

    fun currentProfile(): DeviceProfile = matrix.profile

    /** Returns the active [DeviceProfile] once initialized/configured, or null before startup. */
    fun currentProfileOrNull(): DeviceProfile? = if (initialized) matrix.profile else null

    fun currentQuirks(): DeviceQuirks = matrix.quirks

    fun currentDeviceTier(): DeviceTier = matrix.deviceTier

    fun currentTier(): Tier = matrix.tier

    fun currentGovernorLevel(): Level = governorLevel

    fun updateGovernorLevel(level: Level) {
        governorLevel = level
    }

    /**
     * Updates the active store from a [DeviceProfile] (used by legacy backward-compatible setters
     * and deterministic unit tests).
     */
    fun updateProfile(profile: DeviceProfile): DeviceCapabilityMatrix {
        val resolved = DeviceCapabilityMatrix.resolve(profile)
        synchronized(initLock) {
            matrix = resolved
            initialized = true
            versionCounter.incrementAndGet()
        }
        return resolved
    }

    /**
     * Records a GL_RENDERER string discovered on the GL thread, persists it to [DeviceProfileProbe]
     * if [context] is provided, and refreshes [DeviceQuirks] / [DeviceCapabilityMatrix] if changed.
     */
    fun updateGlRenderer(glRenderer: String, context: Context? = null): DeviceCapabilityMatrix {
        val trimmed = glRenderer.trim()
        if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) return matrix
        if (context != null) {
            try {
                DeviceProfileProbe.saveGlRenderer(context.applicationContext, trimmed)
            } catch (_: Throwable) {}
        }
        val current = matrix.profile
        if (current.glRenderer == trimmed) return matrix
        return updateProfile(current.copy(glRenderer = trimmed))
    }

    /** Directly installs a resolved [DeviceCapabilityMatrix] (for JVM tests). */
    fun overrideMatrixForTesting(newMatrix: DeviceCapabilityMatrix) {
        synchronized(initLock) {
            matrix = newMatrix
            initialized = true
            versionCounter.incrementAndGet()
        }
    }

    /** Resets store back to uninitialized default state (for JVM test isolation). */
    fun resetToDefault() {
        synchronized(initLock) {
            matrix = DeviceCapabilityMatrix.DEFAULT
            governorLevel = Level.FULL
            initialized = false
            versionCounter.incrementAndGet()
        }
    }
}
