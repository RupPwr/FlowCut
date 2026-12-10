package com.flowcut.app.engine.nativeengine

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Central configuration governing FlowCut's single C++20 (NDK + AMediaCodec +
 * FFmpeg + Oboe + GLES 3.0) media engine and its in-engine **C++ Safe Mode** recovery policy.
 *
 * Legacy Kotlin preview/audio/export engines have been removed in Batch 3:
 * [USE_NATIVE_ENGINE] and [isNativeEngineActive] are unconditionally `true`.
 * When [NativeEngineCircuitBreaker] trips (e.g., 2 consecutive unresolved native init failures
 * on an OEM driver), FlowCut automatically enters **C++ Safe Mode** (SW decode/encode + LOW-tier
 * GPU/RAM ceilings) inside the C++ engine rather than falling back to a legacy Kotlin engine.
 */
object NativeEngineConfig {
    internal const val PREFS_NAME = "flowcut_native_engine_prefs"
    private const val KEY_SHOW_NATIVE_PERF_HUD = "show_native_perf_hud"
    internal const val KEY_NATIVE_SAFE_MODE = "native_safe_mode"
    internal const val KEY_NATIVE_SAFE_MODE_REASON = "native_safe_mode_reason"
    internal const val KEY_PENDING_NATIVE_INIT_COUNT = "pending_native_init_count"

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var cachedPerfHudEnabled: Boolean = false

    private val _nativeEngineEnabledFlow = MutableStateFlow(true)
    val nativeEngineEnabledFlow: StateFlow<Boolean> = _nativeEngineEnabledFlow.asStateFlow()

    private val _nativePerfHudEnabledFlow = MutableStateFlow(false)
    val nativePerfHudEnabledFlow: StateFlow<Boolean> = _nativePerfHudEnabledFlow.asStateFlow()

    private val _nativeSafeModeFlow = MutableStateFlow(false)
    val nativeSafeModeFlow: StateFlow<Boolean> = _nativeSafeModeFlow.asStateFlow()

    /** C++20 is FlowCut's sole media engine (always `true`). */
    val USE_NATIVE_ENGINE: Boolean
        get() = true

    /** Unconditionally `true` — FlowCut runs solely on the C++20/FFmpeg/Oboe/GLES 3.0 engine. */
    fun isNativeEngineActive(): Boolean = true

    /** True when in-engine C++ Safe Mode (SW decode/encode + LOW-tier caps) is active. */
    val NATIVE_SAFE_MODE: Boolean
        get() = NativeEngineCircuitBreaker.isSafeModeActive()

    fun isSafeModeActive(): Boolean = NativeEngineCircuitBreaker.isSafeModeActive()

    /** Current runtime value of the opt-in Live Native Perf HUD toggle (defaults to `false`). */
    val SHOW_NATIVE_PERF_HUD: Boolean
        get() = cachedPerfHudEnabled

    fun initialize(context: Context) {
        if (initialized) return
        val prefs = try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
        val perfHudEnabled = try {
            prefs?.getBoolean(KEY_SHOW_NATIVE_PERF_HUD, false) ?: false
        } catch (_: Throwable) {
            false
        }
        val persistedSafeMode = try {
            prefs?.getBoolean(KEY_NATIVE_SAFE_MODE, false) ?: false
        } catch (_: Throwable) {
            false
        }
        val persistedReason = try {
            prefs?.getString(KEY_NATIVE_SAFE_MODE_REASON, "") ?: ""
        } catch (_: Throwable) {
            ""
        }
        val persistedPendingInit = try {
            prefs?.getInt(KEY_PENDING_NATIVE_INIT_COUNT, 0) ?: 0
        } catch (_: Throwable) {
            0
        }

        cachedPerfHudEnabled = perfHudEnabled
        _nativeEngineEnabledFlow.value = true
        _nativePerfHudEnabledFlow.value = perfHudEnabled
        NativeEngineCircuitBreaker.restorePersistedState(
            safeMode = persistedSafeMode,
            reason = persistedReason,
            pendingInitCount = persistedPendingInit
        )
        _nativeSafeModeFlow.value = NativeEngineCircuitBreaker.isSafeModeActive()
        syncSafeModeToNative(NativeEngineCircuitBreaker.isSafeModeActive())
        initialized = true
    }

    fun isNativeEngineEnabled(context: Context): Boolean {
        initialize(context)
        return true
    }

    fun isNativePerfHudEnabled(context: Context): Boolean {
        initialize(context)
        return cachedPerfHudEnabled
    }

    fun setNativePerfHudEnabled(context: Context, enabled: Boolean) {
        cachedPerfHudEnabled = enabled
        _nativePerfHudEnabledFlow.value = enabled
        initialized = true
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SHOW_NATIVE_PERF_HUD, enabled)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun setSafeModeEnabled(context: Context?, enabled: Boolean, reason: String = "Manual Safe Mode") {
        if (enabled) {
            NativeEngineCircuitBreaker.trip(reason, context)
        } else {
            NativeEngineCircuitBreaker.reset(context)
        }
    }

    fun resetSafeMode(context: Context?) {
        NativeEngineCircuitBreaker.reset(context)
    }

    internal fun onSafeModeStateChanged(active: Boolean) {
        _nativeSafeModeFlow.value = active
        syncSafeModeToNative(active)
    }

    private fun syncSafeModeToNative(active: Boolean) {
        try {
            if (NativeEngineBridge.isNativeLibraryLoaded) {
                NativeEngineBridge.setSafeMode(active)
            }
        } catch (_: Throwable) {
        }
    }

    /** Test helper to reset in-memory flags and Safe Mode circuit breaker back to clean defaults. */
    internal fun resetForTesting() {
        cachedPerfHudEnabled = false
        _nativeEngineEnabledFlow.value = true
        _nativePerfHudEnabledFlow.value = false
        _nativeSafeModeFlow.value = false
        initialized = false
        NativeEngineCircuitBreaker.reset()
    }
}

/**
 * In-engine **C++ Safe Mode** recovery circuit breaker.
 *
 * Instead of falling back to any removed legacy Kotlin engine, tripping this circuit breaker
 * engages **Native Safe Mode** inside C++ (`NativeDeviceQuirkRegistry::setSafeMode(true)` +
 * `NativePerformanceGovernor` LOW tier + `NativeExportPolicy` SW decode/encode + low-memory mode).
 *
 * Crash-loop protection:
 *  - [markNativeInitStarted] increments a persisted `pendingNativeInitCount` before engine init.
 *  - [markNativeInitSucceeded] clears `pendingNativeInitCount = 0` once preview/GL initializes.
 *  - If the process crashes twice consecutively during native init (`pendingNativeInitCount >= 2`),
 *    the next startup automatically trips C++ Safe Mode.
 */
object NativeEngineCircuitBreaker {
    const val AUTO_TRIP_INIT_FAILURE_THRESHOLD: Int = 2

    @Volatile
    private var safeModeActive: Boolean = false

    @Volatile
    private var lastReason: String = ""

    @Volatile
    private var pendingInitCount: Int = 0

    fun isSafeModeActive(): Boolean = safeModeActive

    /** Backward-compatible alias for [isSafeModeActive]. */
    fun isTripped(): Boolean = safeModeActive

    val tripReason: String
        get() = lastReason

    val pendingNativeInitCount: Int
        get() = pendingInitCount

    internal fun restorePersistedState(safeMode: Boolean, reason: String, pendingInitCount: Int) {
        this.safeModeActive = safeMode
        this.lastReason = reason
        this.pendingInitCount = pendingInitCount.coerceAtLeast(0)
        if (!safeMode && this.pendingInitCount >= AUTO_TRIP_INIT_FAILURE_THRESHOLD) {
            this.safeModeActive = true
            this.lastReason = "Auto Safe Mode after ${this.pendingInitCount} consecutive native init failures"
        }
    }

    /**
     * Records the start of native engine/EGL initialization.
     * If [pendingNativeInitCount] reaches [AUTO_TRIP_INIT_FAILURE_THRESHOLD] (`2`) without an
     * intervening [markNativeInitSucceeded], C++ Safe Mode is tripped immediately.
     */
    fun markNativeInitStarted(context: Context? = null): Boolean {
        val next = pendingInitCount + 1
        pendingInitCount = next
        persistState(context)
        if (next >= AUTO_TRIP_INIT_FAILURE_THRESHOLD && !safeModeActive) {
            trip("Auto Safe Mode after $next consecutive native init failures", context)
            return true
        }
        return safeModeActive
    }

    /** Clears the consecutive native init failure counter once session/GL init succeeds. */
    fun markNativeInitSucceeded(context: Context? = null) {
        if (pendingInitCount == 0) return
        pendingInitCount = 0
        persistState(context)
    }

    fun trip(reason: String, context: Context? = null) {
        lastReason = reason
        safeModeActive = true
        persistState(context)
        NativeEngineConfig.onSafeModeStateChanged(true)
    }

    fun reset(context: Context? = null) {
        safeModeActive = false
        lastReason = ""
        pendingInitCount = 0
        persistState(context)
        NativeEngineConfig.onSafeModeStateChanged(false)
    }

    private fun persistState(context: Context?) {
        if (context == null) return
        try {
            context.applicationContext
                .getSharedPreferences(NativeEngineConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(NativeEngineConfig.KEY_NATIVE_SAFE_MODE, safeModeActive)
                .putString(NativeEngineConfig.KEY_NATIVE_SAFE_MODE_REASON, lastReason)
                .putInt(NativeEngineConfig.KEY_PENDING_NATIVE_INIT_COUNT, pendingInitCount)
                .apply()
        } catch (_: Throwable) {
        }
    }
}
