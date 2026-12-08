package com.flowcut.app.engine.nativeengine

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Central feature-flag configuration governing staged rollout of the C++ (NDK + AMediaCodec +
 * FFmpeg + Oboe + GLES 3.0) media engine alongside the existing Kotlin preview/export engine.
 *
 * Defaults to `false` so existing PreviewRenderer / ExportEngine behavior stays 100% unchanged
 * unless explicitly toggled ON in Settings ("Native C++ Preview Engine (Beta)").
 */
object NativeEngineConfig {
    private const val PREFS_NAME = "flowcut_native_engine_prefs"
    private const val KEY_USE_NATIVE_ENGINE = "use_native_preview_engine"

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var cachedEnabled: Boolean = false

    private val _nativeEngineEnabledFlow = MutableStateFlow(false)
    val nativeEngineEnabledFlow: StateFlow<Boolean> = _nativeEngineEnabledFlow.asStateFlow()

    /** Current runtime value of the native C++ preview engine flag (defaults to `false`). */
    val USE_NATIVE_ENGINE: Boolean
        get() = cachedEnabled

    fun initialize(context: Context) {
        if (initialized) return
        val enabled = try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_USE_NATIVE_ENGINE, false)
        } catch (_: Throwable) {
            false
        }
        cachedEnabled = enabled
        _nativeEngineEnabledFlow.value = enabled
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
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_USE_NATIVE_ENGINE, enabled)
                .apply()
        } catch (_: Throwable) {
        }
    }

    /** Test helper to reset in-memory flag back to safe default `false`. */
    internal fun resetForTesting() {
        cachedEnabled = false
        _nativeEngineEnabledFlow.value = false
        initialized = false
    }
}
