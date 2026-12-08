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

    @Volatile
    private var quirkLearner: RuntimeQuirkLearner? = null

    /** Monotonic revision bumped on every matrix update so dependent caches can sync cheaply. */
    val version: Long get() = versionCounter.get()

    val isInitialized: Boolean get() = initialized

    /**
     * Initializes the store once from [DeviceProfileProbe] + [DeviceQuirkRegistry] + [RuntimeQuirkLearner].
     * Subsequent calls return the cached matrix immediately unless [forceReprobe] is true.
     */
    fun initialize(context: Context, forceReprobe: Boolean = false): DeviceCapabilityMatrix {
        if (initialized && !forceReprobe) return matrix
        synchronized(initLock) {
            if (initialized && !forceReprobe) return matrix
            val appCtx = context.applicationContext
            if (quirkLearner == null) {
                quirkLearner = try {
                    RuntimeQuirkLearner(appCtx) { learned -> refreshMatrixWithLearnedQuirks(learned) }
                } catch (_: Throwable) {
                    null
                }
            }
            val probed = try {
                DeviceProfileProbe(appCtx).probe()
            } catch (_: Throwable) {
                DeviceCapabilityMatrix.DEFAULT_PROFILE
            }
            val resolved = resolveWithLearned(probed)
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

    /** Returns the deterministic union of static [DeviceQuirkRegistry] + runtime [LearnedQuirks]. */
    fun currentQuirks(): DeviceQuirks = matrix.quirks

    fun currentLearnedQuirks(): LearnedQuirks = quirkLearner?.currentLearnedQuirks() ?: LearnedQuirks.NONE

    fun currentDeviceTier(): DeviceTier = matrix.deviceTier

    fun currentTier(): Tier = matrix.tier

    fun currentGovernorLevel(): Level = governorLevel

    fun updateGovernorLevel(level: Level) {
        governorLevel = level
    }

    /**
     * Records a runtime failure [signal] into the active [RuntimeQuirkLearner].
     * If promoted, refreshes the cached [DeviceCapabilityMatrix] atomically for all subsystems.
     */
    fun recordRuntimeFailure(signal: RuntimeFailureSignal): Boolean {
        val learner = quirkLearner ?: return false
        val promoted = learner.recordSignal(signal)
        if (promoted) {
            refreshMatrixWithLearnedQuirks(learner.currentLearnedQuirks())
        }
        return promoted
    }

    /**
     * Clears all runtime-learned quirks and immediately refreshes the cached [DeviceCapabilityMatrix]
     * back to static hardware quirks.
     */
    fun resetLearnedQuirks() {
        val learner = quirkLearner
        learner?.resetAllLearnedQuirks()
        refreshMatrixWithLearnedQuirks(LearnedQuirks.NONE)
    }

    /** Attaches a [RuntimeQuirkLearner] (used in JVM tests or custom harnesses) and refreshes matrix. */
    fun attachQuirkLearner(learner: RuntimeQuirkLearner): DeviceCapabilityMatrix {
        synchronized(initLock) {
            quirkLearner = learner
            val resolved = resolveWithLearned(matrix.profile, learner.currentLearnedQuirks())
            matrix = resolved
            versionCounter.incrementAndGet()
            return resolved
        }
    }

    /**
     * Updates the active store from a [DeviceProfile] (used by legacy backward-compatible setters
     * and deterministic unit tests).
     */
    fun updateProfile(profile: DeviceProfile): DeviceCapabilityMatrix {
        synchronized(initLock) {
            val resolved = resolveWithLearned(profile)
            matrix = resolved
            initialized = true
            versionCounter.incrementAndGet()
            return resolved
        }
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
            quirkLearner = null
            matrix = DeviceCapabilityMatrix.DEFAULT
            governorLevel = Level.FULL
            initialized = false
            versionCounter.incrementAndGet()
        }
    }

    private fun refreshMatrixWithLearnedQuirks(learned: LearnedQuirks) {
        synchronized(initLock) {
            val resolved = resolveWithLearned(matrix.profile, learned)
            if (resolved != matrix) {
                matrix = resolved
                versionCounter.incrementAndGet()
            }
        }
    }

    private fun resolveWithLearned(
        profile: DeviceProfile,
        learned: LearnedQuirks = quirkLearner?.currentLearnedQuirks() ?: LearnedQuirks.NONE
    ): DeviceCapabilityMatrix {
        val mergedQuirks = DeviceQuirkRegistry.resolve(profile).mergeWith(learned)
        return DeviceCapabilityMatrix.resolve(profile, mergedQuirks)
    }
}
