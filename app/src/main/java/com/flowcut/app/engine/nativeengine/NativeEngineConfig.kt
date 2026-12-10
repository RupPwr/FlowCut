package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.flowcut.app.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Origin of the current C++ Safe Mode state in [NativeEngineCircuitBreaker].
 */
enum class NativeSafeModeSource {
    NORMAL,
    AUTO_TRIPPED,
    MANUAL_DEBUG
}

/**
 * Outcome of automatic Safe Mode recovery checks performed during startup initialization.
 */
enum class AutoHealOutcome {
    NONE,
    HEALED_ON_APP_UPDATE,
    HEALED_ON_COOLDOWN
}

/**
 * Pure JVM-testable result of tapping the App Version row in Settings.
 */
data class DevUnlockTapResult(
    val nextTapCount: Int,
    val unlockedNow: Boolean,
    val toastMessage: String?
)

/**
 * Pure JVM-testable visibility policy for Settings diagnostics & user Compatibility Mode banner.
 */
data class SettingsDiagnosticsVisibility(
    val showCompatibilityBanner: Boolean,
    val showDeveloperDiagnostics: Boolean
)

/**
 * Central configuration governing FlowCut's single C++20 (NDK + AMediaCodec +
 * FFmpeg + Oboe + GLES 3.0) media engine and its self-healing **C++ Safe Mode** recovery policy.
 *
 * Legacy Kotlin preview/audio/export engines have been removed in Batch 3:
 * [USE_NATIVE_ENGINE] and [isNativeEngineActive] are unconditionally `true`.
 * When [NativeEngineCircuitBreaker] auto-trips (2 consecutive unresolved native init failures),
 * FlowCut automatically enters **C++ Safe Mode** and self-heals automatically on:
 *  - App `versionCode` upgrade (clean reset back to full HW capabilities), or
 *  - 7-day cooldown expiry (1-shot HW recovery attempt with immediate 1-crash re-trip guard).
 * Manual QA Safe Mode (`MANUAL_DEBUG`) is never overridden automatically until reset by QA.
 */
object NativeEngineConfig {
    internal const val PREFS_NAME = "flowcut_native_engine_prefs"
    private const val KEY_SHOW_NATIVE_PERF_HUD = "show_native_perf_hud"
    internal const val KEY_NATIVE_SAFE_MODE = "native_safe_mode"
    internal const val KEY_NATIVE_SAFE_MODE_REASON = "native_safe_mode_reason"
    internal const val KEY_NATIVE_SAFE_MODE_SOURCE = "native_safe_mode_source"
    internal const val KEY_PENDING_NATIVE_INIT_COUNT = "pending_native_init_count"
    internal const val KEY_SAFE_MODE_TRIPPED_VERSION_CODE = "safe_mode_tripped_version_code"
    internal const val KEY_SAFE_MODE_TRIPPED_AT_MS = "safe_mode_tripped_at_ms"
    internal const val KEY_DEV_DIAGNOSTICS_UNLOCKED = "dev_diagnostics_unlocked"

    const val DEV_UNLOCK_TAP_COUNT = 7
    const val DEV_UNLOCK_HINT_START_TAP = 4
    const val DEV_UNLOCK_TAP_TIMEOUT_MS = 2_500L

    private val initLock = Any()

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var cachedPerfHudEnabled: Boolean = false

    @Volatile
    private var cachedDevDiagnosticsUnlocked: Boolean = false

    @Volatile
    internal var currentAppVersionCode: Long = 1L

    private val _nativeEngineEnabledFlow = MutableStateFlow(true)
    val nativeEngineEnabledFlow: StateFlow<Boolean> = _nativeEngineEnabledFlow.asStateFlow()

    private val _nativePerfHudEnabledFlow = MutableStateFlow(false)
    val nativePerfHudEnabledFlow: StateFlow<Boolean> = _nativePerfHudEnabledFlow.asStateFlow()

    private val _nativeSafeModeFlow = MutableStateFlow(false)
    val nativeSafeModeFlow: StateFlow<Boolean> = _nativeSafeModeFlow.asStateFlow()

    private val _nativeSafeModeSourceFlow = MutableStateFlow(NativeSafeModeSource.NORMAL)
    val nativeSafeModeSourceFlow: StateFlow<NativeSafeModeSource> = _nativeSafeModeSourceFlow.asStateFlow()

    private val _developerDiagnosticsUnlockedFlow = MutableStateFlow(false)
    val developerDiagnosticsUnlockedFlow: StateFlow<Boolean> = _developerDiagnosticsUnlockedFlow.asStateFlow()

    /** C++20 is FlowCut's sole media engine (always `true`). */
    val USE_NATIVE_ENGINE: Boolean
        get() = true

    /** Unconditionally `true` — FlowCut runs solely on the C++20/FFmpeg/Oboe/GLES 3.0 engine. */
    fun isNativeEngineActive(): Boolean = true

    /** True when in-engine C++ Safe Mode (SW decode/encode + LOW-tier caps) is active. */
    val NATIVE_SAFE_MODE: Boolean
        get() = NativeEngineCircuitBreaker.isSafeModeActive()

    fun isSafeModeActive(): Boolean = NativeEngineCircuitBreaker.isSafeModeActive()

    fun currentSafeModeSource(): NativeSafeModeSource = NativeEngineCircuitBreaker.safeModeSource

    /** Current runtime value of the opt-in Live Native Perf HUD toggle (defaults to `false`). */
    val SHOW_NATIVE_PERF_HUD: Boolean
        get() = cachedPerfHudEnabled

    fun isDeveloperDiagnosticsUnlocked(context: Context): Boolean {
        initialize(context)
        return cachedDevDiagnosticsUnlocked
    }

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            val appCtx = context.applicationContext ?: context
            val resolvedVersionCode = resolveAppVersionCode(appCtx)
            currentAppVersionCode = resolvedVersionCode

            val prefs = try {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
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
            val persistedSource = try {
                prefs?.getString(KEY_NATIVE_SAFE_MODE_SOURCE, "") ?: ""
            } catch (_: Throwable) {
                ""
            }
            val persistedPendingInit = try {
                prefs?.getInt(KEY_PENDING_NATIVE_INIT_COUNT, 0) ?: 0
            } catch (_: Throwable) {
                0
            }
            val persistedTrippedVersionCode = try {
                prefs?.getLong(KEY_SAFE_MODE_TRIPPED_VERSION_CODE, -1L) ?: -1L
            } catch (_: Throwable) {
                -1L
            }
            val persistedTrippedAtMs = try {
                prefs?.getLong(KEY_SAFE_MODE_TRIPPED_AT_MS, 0L) ?: 0L
            } catch (_: Throwable) {
                0L
            }
            val devUnlocked = try {
                if (prefs?.contains(KEY_DEV_DIAGNOSTICS_UNLOCKED) == true) {
                    prefs.getBoolean(KEY_DEV_DIAGNOSTICS_UNLOCKED, false)
                } else {
                    isDebugBuildDefault()
                }
            } catch (_: Throwable) {
                isDebugBuildDefault()
            }

            cachedPerfHudEnabled = perfHudEnabled
            cachedDevDiagnosticsUnlocked = devUnlocked
            _nativeEngineEnabledFlow.value = true
            _nativePerfHudEnabledFlow.value = perfHudEnabled
            _developerDiagnosticsUnlockedFlow.value = devUnlocked

            NativeEngineCircuitBreaker.restorePersistedState(
                safeMode = persistedSafeMode,
                reason = persistedReason,
                pendingInitCount = persistedPendingInit,
                sourceName = persistedSource,
                trippedVersionCode = persistedTrippedVersionCode,
                trippedAtMs = persistedTrippedAtMs,
                currentVersionCode = resolvedVersionCode,
                nowMs = System.currentTimeMillis(),
                context = appCtx
            )
            val resolvedSafeMode = NativeEngineCircuitBreaker.isSafeModeActive()
            _nativeSafeModeFlow.value = resolvedSafeMode
            _nativeSafeModeSourceFlow.value = NativeEngineCircuitBreaker.safeModeSource
            syncSafeModeToNative(resolvedSafeMode)
            syncLearnedQuirksToNative()
            initialized = true
        }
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
        initialize(context)
        cachedPerfHudEnabled = enabled
        _nativePerfHudEnabledFlow.value = enabled
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SHOW_NATIVE_PERF_HUD, enabled)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun setDeveloperDiagnosticsUnlocked(context: Context, unlocked: Boolean) {
        initialize(context)
        cachedDevDiagnosticsUnlocked = unlocked
        _developerDiagnosticsUnlockedFlow.value = unlocked
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEV_DIAGNOSTICS_UNLOCKED, unlocked)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun setSafeModeEnabled(context: Context?, enabled: Boolean, reason: String = "Manual Safe Mode") {
        if (enabled) {
            NativeEngineCircuitBreaker.trip(
                reason = reason,
                context = context,
                source = NativeSafeModeSource.MANUAL_DEBUG
            )
        } else {
            NativeEngineCircuitBreaker.reset(context)
        }
    }

    fun resetSafeMode(context: Context?) {
        NativeEngineCircuitBreaker.reset(context)
        syncLearnedQuirksToNative()
    }

    fun syncLearnedQuirksToNative() {
        try {
            val q = com.flowcut.app.engine.perf.DeviceCapabilityStore.currentQuirks()
            NativeEngineBridge.syncLearnedQuirks(
                disableOperatingRateKey = q.disableOperatingRateKey,
                preferSoftwareMainDecode = q.preferSoftwareMainDecode,
                preferSoftwarePipDecode = q.preferSoftwarePipDecode,
                maxSafeExportHeight = q.maxSafeExportHeight ?: 0
            )
        } catch (_: Throwable) {
        }
    }

    internal fun onSafeModeStateChanged(active: Boolean, source: NativeSafeModeSource) {
        _nativeSafeModeFlow.value = active
        _nativeSafeModeSourceFlow.value = source
        syncSafeModeToNative(active)
    }

    private fun syncSafeModeToNative(active: Boolean) {
        try {
            NativeEngineBridge.setSafeMode(active)
        } catch (_: Throwable) {
        }
    }

    /**
     * Resolves Developer Diagnostics & user Compatibility Mode banner visibility cleanly without `android.*`.
     */
    fun resolveSettingsDiagnosticsVisibility(
        isDeveloperUnlocked: Boolean,
        safeModeActive: Boolean,
        safeModeSource: NativeSafeModeSource
    ): SettingsDiagnosticsVisibility {
        val showCompatibilityBanner =
            safeModeActive && safeModeSource == NativeSafeModeSource.AUTO_TRIPPED
        return SettingsDiagnosticsVisibility(
            showCompatibilityBanner = showCompatibilityBanner,
            showDeveloperDiagnostics = isDeveloperUnlocked
        )
    }

    /**
     * Evaluates a tap on the App Version row for standard 7-tap Developer Diagnostics unlock.
     */
    fun evaluateDeveloperUnlockTap(
        currentTaps: Int,
        alreadyUnlocked: Boolean,
        nowMs: Long,
        lastTapMs: Long,
        tapTimeoutMs: Long = DEV_UNLOCK_TAP_TIMEOUT_MS
    ): DevUnlockTapResult {
        if (alreadyUnlocked) {
            return DevUnlockTapResult(nextTapCount = 0, unlockedNow = false, toastMessage = null)
        }
        val baseTaps = if (lastTapMs > 0L && (nowMs - lastTapMs) > tapTimeoutMs) {
            0
        } else {
            currentTaps.coerceAtLeast(0)
        }
        val next = baseTaps + 1
        return when {
            next >= DEV_UNLOCK_TAP_COUNT -> DevUnlockTapResult(
                nextTapCount = 0,
                unlockedNow = true,
                toastMessage = "Developer Diagnostics unlocked"
            )
            next >= DEV_UNLOCK_HINT_START_TAP -> {
                val remaining = DEV_UNLOCK_TAP_COUNT - next
                val stepWord = if (remaining == 1) "step" else "steps"
                DevUnlockTapResult(
                    nextTapCount = next,
                    unlockedNow = false,
                    toastMessage = "$remaining $stepWord away from Developer Diagnostics"
                )
            }
            else -> DevUnlockTapResult(
                nextTapCount = next,
                unlockedNow = false,
                toastMessage = null
            )
        }
    }

    private fun isDebugBuildDefault(): Boolean = try {
        BuildConfig.DEBUG
    } catch (_: Throwable) {
        false
    }

    private fun resolveAppVersionCode(context: Context): Long {
        return try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (_: Throwable) {
            try {
                BuildConfig.VERSION_CODE.toLong()
            } catch (_: Throwable) {
                1L
            }
        }
    }

    /** Test helper to reset in-memory flags and Safe Mode circuit breaker back to clean defaults. */
    internal fun resetForTesting() {
        cachedPerfHudEnabled = false
        cachedDevDiagnosticsUnlocked = false
        currentAppVersionCode = 1L
        _nativeEngineEnabledFlow.value = true
        _nativePerfHudEnabledFlow.value = false
        _nativeSafeModeFlow.value = false
        _nativeSafeModeSourceFlow.value = NativeSafeModeSource.NORMAL
        _developerDiagnosticsUnlockedFlow.value = false
        initialized = false
        NativeEngineCircuitBreaker.reset()
    }
}

/**
 * In-engine **C++ Safe Mode** self-healing recovery circuit breaker.
 *
 * Instead of falling back to any removed legacy Kotlin engine, tripping this circuit breaker
 * engages **Native Safe Mode** inside C++ (`NativeDeviceQuirkRegistry::setSafeMode(true)` +
 * `NativePerformanceGovernor` LOW tier + `NativeExportPolicy` SW decode/encode + low-memory mode).
 *
 * Crash-loop protection & smart self-healing:
 *  - [markNativeInitStarted] increments a persisted `pendingNativeInitCount` before engine init.
 *  - [markNativeInitSucceeded] clears `pendingNativeInitCount = 0` once preview/GL initializes.
 *  - If the process crashes twice consecutively during native init (`pendingNativeInitCount >= 2`),
 *    Safe Mode auto-trips (`AUTO_TRIPPED`) recording `trippedVersionCode` and `trippedAtMs`.
 *  - On app `versionCode` upgrade, `AUTO_TRIPPED` resets cleanly (`pendingNativeInitCount = 0`) so
 *    updates immediately restore full HW acceleration.
 *  - After [AUTO_HEAL_COOLDOWN_MS] (7 days), `AUTO_TRIPPED` attempts a clean 1-shot HW recovery
 *    (`safeMode = false`, `pendingNativeInitCount = 1`) so a single startup crash re-trips immediately.
 *  - `MANUAL_DEBUG` Safe Mode toggled in Developer Diagnostics never auto-clears.
 */
object NativeEngineCircuitBreaker {
    const val AUTO_TRIP_INIT_FAILURE_THRESHOLD: Int = 2
    const val AUTO_HEAL_COOLDOWN_MS: Long = 7L * 24L * 60L * 60L * 1000L

    @Volatile
    private var safeModeActive: Boolean = false

    @Volatile
    private var lastReason: String = ""

    @Volatile
    private var sourceState: NativeSafeModeSource = NativeSafeModeSource.NORMAL

    @Volatile
    private var pendingInitCount: Int = 0

    @Volatile
    private var trippedVersionCodeState: Long = -1L

    @Volatile
    private var trippedAtMsState: Long = 0L

    @Volatile
    private var oneShotCooldownRecoveryArmed: Boolean = false

    @Volatile
    var lastAutoHealOutcome: AutoHealOutcome = AutoHealOutcome.NONE
        private set

    fun isSafeModeActive(): Boolean = safeModeActive

    /** Backward-compatible alias for [isSafeModeActive]. */
    fun isTripped(): Boolean = safeModeActive

    val tripReason: String
        get() = lastReason

    val safeModeSource: NativeSafeModeSource
        get() = sourceState

    val pendingNativeInitCount: Int
        get() = pendingInitCount

    val trippedVersionCode: Long
        get() = trippedVersionCodeState

    val trippedAtMs: Long
        get() = trippedAtMsState

    internal fun restorePersistedState(
        safeMode: Boolean,
        reason: String,
        pendingInitCount: Int
    ): AutoHealOutcome = restorePersistedState(
        safeMode = safeMode,
        reason = reason,
        pendingInitCount = pendingInitCount,
        sourceName = "",
        trippedVersionCode = -1L,
        trippedAtMs = 0L,
        currentVersionCode = NativeEngineConfig.currentAppVersionCode,
        nowMs = System.currentTimeMillis(),
        context = null
    )

    internal fun restorePersistedState(
        safeMode: Boolean,
        reason: String,
        pendingInitCount: Int,
        sourceName: String = "",
        trippedVersionCode: Long = -1L,
        trippedAtMs: Long = 0L,
        currentVersionCode: Long = NativeEngineConfig.currentAppVersionCode,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null
    ): AutoHealOutcome {
        this.oneShotCooldownRecoveryArmed = false
        this.lastAutoHealOutcome = AutoHealOutcome.NONE
        this.pendingInitCount = pendingInitCount.coerceAtLeast(0)

        val resolvedSource = NativeSafeModeSource.entries.firstOrNull { it.name == sourceName }
            ?: when {
                !safeMode -> NativeSafeModeSource.NORMAL
                reason.contains("Auto Safe Mode", ignoreCase = true) -> NativeSafeModeSource.AUTO_TRIPPED
                else -> NativeSafeModeSource.MANUAL_DEBUG
            }

        this.safeModeActive = safeMode
        this.lastReason = if (safeMode) reason else ""
        this.sourceState = if (safeMode) resolvedSource else NativeSafeModeSource.NORMAL
        this.trippedVersionCodeState = if (safeMode) trippedVersionCode else -1L
        this.trippedAtMsState = if (safeMode) trippedAtMs else 0L

        if (!this.safeModeActive && this.pendingInitCount >= AUTO_TRIP_INIT_FAILURE_THRESHOLD) {
            this.safeModeActive = true
            this.sourceState = NativeSafeModeSource.AUTO_TRIPPED
            this.lastReason = "Auto Safe Mode after ${this.pendingInitCount} consecutive native init failures"
            this.trippedVersionCodeState = currentVersionCode.takeIf { it > 0L } ?: -1L
            this.trippedAtMsState = nowMs
            persistState(context)
            return AutoHealOutcome.NONE
        }

        if (this.safeModeActive && this.sourceState == NativeSafeModeSource.AUTO_TRIPPED) {
            // 1. Auto-heal cleanly on app update (versionCode increment).
            if (currentVersionCode > 0L &&
                this.trippedVersionCodeState > 0L &&
                currentVersionCode > this.trippedVersionCodeState
            ) {
                this.safeModeActive = false
                this.sourceState = NativeSafeModeSource.NORMAL
                this.lastReason = ""
                this.pendingInitCount = 0
                this.trippedVersionCodeState = -1L
                this.trippedAtMsState = 0L
                this.lastAutoHealOutcome = AutoHealOutcome.HEALED_ON_APP_UPDATE
                persistState(context)
                return AutoHealOutcome.HEALED_ON_APP_UPDATE
            }

            // 2. Auto-heal after 7-day cooldown with 1-shot re-trip protection (pendingNativeInitCount = 1).
            if (this.trippedAtMsState > 0L &&
                nowMs >= this.trippedAtMsState &&
                (nowMs - this.trippedAtMsState) >= AUTO_HEAL_COOLDOWN_MS
            ) {
                this.safeModeActive = false
                this.sourceState = NativeSafeModeSource.NORMAL
                this.lastReason = ""
                this.pendingInitCount = 1
                this.trippedVersionCodeState = -1L
                this.trippedAtMsState = 0L
                this.oneShotCooldownRecoveryArmed = true
                this.lastAutoHealOutcome = AutoHealOutcome.HEALED_ON_COOLDOWN
                persistState(context)
                return AutoHealOutcome.HEALED_ON_COOLDOWN
            }
        }

        return AutoHealOutcome.NONE
    }

    /**
     * Records the start of native engine/EGL initialization.
     * If [pendingNativeInitCount] reaches [AUTO_TRIP_INIT_FAILURE_THRESHOLD] (`2`) without an
     * intervening [markNativeInitSucceeded], C++ Safe Mode is tripped immediately (except while
     * running the active 1-shot cooldown recovery probe, which persists `2` upfront so a crash
     * re-trips immediately on next startup).
     */
    fun markNativeInitStarted(
        context: Context? = null,
        versionCode: Long = NativeEngineConfig.currentAppVersionCode,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val next = pendingInitCount + 1
        pendingInitCount = next
        persistState(context)
        if (oneShotCooldownRecoveryArmed) {
            oneShotCooldownRecoveryArmed = false
            return safeModeActive
        }
        if (next >= AUTO_TRIP_INIT_FAILURE_THRESHOLD && !safeModeActive) {
            trip(
                reason = "Auto Safe Mode after $next consecutive native init failures",
                context = context,
                source = NativeSafeModeSource.AUTO_TRIPPED,
                versionCode = versionCode,
                timestampMs = nowMs
            )
            return true
        }
        return safeModeActive
    }

    /** Clears the consecutive native init failure counter once session/GL init succeeds. */
    fun markNativeInitSucceeded(context: Context? = null) {
        oneShotCooldownRecoveryArmed = false
        if (pendingInitCount == 0) return
        pendingInitCount = 0
        persistState(context)
    }

    fun trip(
        reason: String,
        context: Context? = null,
        source: NativeSafeModeSource = inferSourceFromReason(reason),
        versionCode: Long = NativeEngineConfig.currentAppVersionCode,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        oneShotCooldownRecoveryArmed = false
        lastReason = reason
        sourceState = source
        safeModeActive = true
        trippedVersionCodeState = versionCode.takeIf { it > 0L } ?: -1L
        trippedAtMsState = timestampMs
        persistState(context)
        NativeEngineConfig.onSafeModeStateChanged(true, source)
    }

    fun reset(context: Context? = null) {
        oneShotCooldownRecoveryArmed = false
        safeModeActive = false
        sourceState = NativeSafeModeSource.NORMAL
        lastReason = ""
        pendingInitCount = 0
        trippedVersionCodeState = -1L
        trippedAtMsState = 0L
        lastAutoHealOutcome = AutoHealOutcome.NONE
        persistState(context)
        NativeEngineConfig.onSafeModeStateChanged(false, NativeSafeModeSource.NORMAL)
    }

    private fun inferSourceFromReason(reason: String): NativeSafeModeSource =
        if (reason.contains("Auto Safe Mode", ignoreCase = true)) {
            NativeSafeModeSource.AUTO_TRIPPED
        } else {
            NativeSafeModeSource.MANUAL_DEBUG
        }

    private fun persistState(context: Context?) {
        if (context == null) return
        try {
            context.applicationContext
                .getSharedPreferences(NativeEngineConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(NativeEngineConfig.KEY_NATIVE_SAFE_MODE, safeModeActive)
                .putString(NativeEngineConfig.KEY_NATIVE_SAFE_MODE_REASON, lastReason)
                .putString(NativeEngineConfig.KEY_NATIVE_SAFE_MODE_SOURCE, sourceState.name)
                .putInt(NativeEngineConfig.KEY_PENDING_NATIVE_INIT_COUNT, pendingInitCount)
                .putLong(NativeEngineConfig.KEY_SAFE_MODE_TRIPPED_VERSION_CODE, trippedVersionCodeState)
                .putLong(NativeEngineConfig.KEY_SAFE_MODE_TRIPPED_AT_MS, trippedAtMsState)
                .apply()
        } catch (_: Throwable) {
        }
    }
}
