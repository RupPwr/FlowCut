package com.flowcut.app.engine.nativeengine

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Central feature-flag configuration governing the C++20 (NDK + AMediaCodec +
 * FFmpeg + Oboe + GLES 3.0) media engine alongside the legacy Kotlin fallback.
 *
 * Defaults to `true` so the native hardware-pipelined preview & export engine is the
 * active path out-of-the-box on Android 11+ devices, while preserving the circuit breaker
 * and Settings toggle for safe fallback.
 */
object NativeEngineConfig {
    private const val PREFS_NAME = "flowcut_native_engine_prefs"
    private const val KEY_USE_NATIVE_ENGINE = "use_native_preview_engine"
    private const val KEY_SHOW_NATIVE_PERF_HUD = "show_native_perf_hud"

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var cachedEnabled: Boolean = true

    @Volatile
    private var cachedPerfHudEnabled: Boolean = false

    private val _nativeEngineEnabledFlow = MutableStateFlow(true)
    val nativeEngineEnabledFlow: StateFlow<Boolean> = _nativeEngineEnabledFlow.asStateFlow()

    private val _nativePerfHudEnabledFlow = MutableStateFlow(false)
    val nativePerfHudEnabledFlow: StateFlow<Boolean> = _nativePerfHudEnabledFlow.asStateFlow()

    /** Current runtime value of the native C++ engine flag (defaults to `true`). */
    val USE_NATIVE_ENGINE: Boolean
        get() = cachedEnabled

    /**
     * Authoritative runtime check for whether the Native C++20/FFmpeg engine is active
     * (enabled in config AND not tripped by [NativeEngineCircuitBreaker]).
     */
    fun isNativeEngineActive(): Boolean = cachedEnabled && !NativeEngineCircuitBreaker.isTripped()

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
        val enabled = try {
            prefs?.getBoolean(KEY_USE_NATIVE_ENGINE, true) ?: true
        } catch (_: Throwable) {
            true
        }
        val perfHudEnabled = try {
            prefs?.getBoolean(KEY_SHOW_NATIVE_PERF_HUD, false) ?: false
        } catch (_: Throwable) {
            false
        }
        cachedEnabled = enabled
        cachedPerfHudEnabled = perfHudEnabled
        _nativeEngineEnabledFlow.value = enabled
        _nativePerfHudEnabledFlow.value = perfHudEnabled
        initialized = true
    }

    fun isNativeEngineEnabled(context: Context): Boolean {
        initialize(context)
        return cachedEnabled
    }

    fun setNativeEngineEnabled(context: Context, enabled: Boolean) {
        cachedEnabled = enabled
        _nativeEngineEnabledFlow.value = enabled
        initialized = true
        if (enabled) {
            NativeEngineCircuitBreaker.reset()
        }
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_USE_NATIVE_ENGINE, enabled)
                .apply()
        } catch (_: Throwable) {
        }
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

    /** Test helper to toggle in-memory native engine flag without Android Context. */
    internal fun setNativeEngineEnabledForTesting(enabled: Boolean) {
        cachedEnabled = enabled
        _nativeEngineEnabledFlow.value = enabled
        initialized = true
    }

    /** Test helper to reset in-memory flags and circuit breaker back to default `true`. */
    internal fun resetForTesting() {
        cachedEnabled = true
        cachedPerfHudEnabled = false
        _nativeEngineEnabledFlow.value = true
        _nativePerfHudEnabledFlow.value = false
        initialized = false
        NativeEngineCircuitBreaker.reset()
    }
}

/**
 * Process-scoped safety circuit breaker for the Native C++ engine.
 * When tripped, [NativeEngineConfig.isNativeEngineActive] returns `false` and all Wave 3
 * pipelines (PipProxyGenerator, legacy MediaMetadataRetriever/ColorInfoCheck/MediaExtractor/
 * MediaMuxer fallbacks) seamlessly re-engage.
 */
object NativeEngineCircuitBreaker {
    @Volatile
    private var tripped: Boolean = false

    @Volatile
    private var lastReason: String = ""

    fun isTripped(): Boolean = tripped

    val tripReason: String
        get() = lastReason

    fun trip(reason: String) {
        lastReason = reason
        tripped = true
    }

    fun reset() {
        tripped = false
        lastReason = ""
    }
}
