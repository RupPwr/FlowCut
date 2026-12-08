package com.flowcut.app.engine.perf

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.flowcut.app.BuildConfig

/**
 * Minimal persistence abstraction backing [SessionGuard] so crash-loop and stall exclusion
 * logic can be verified deterministically on the JVM without Android framework mocks.
 */
interface SessionGuardStore {
    fun getString(key: String): String?
    fun getInt(key: String, defaultValue: Int = 0): Int
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun allKeys(): Set<String>
    fun putString(key: String, value: String)
    fun putInt(key: String, value: Int)
    fun putLong(key: String, value: Long)
    fun remove(key: String)
    fun removeAll(keys: Collection<String>)
}

/**
 * Synchronous [SharedPreferences]-backed store for production crash-loop durability (`commit()`).
 */
private class SharedPreferencesGuardStore(
    private val sp: SharedPreferences
) : SessionGuardStore {
    override fun getString(key: String): String? = sp.getString(key, null)
    override fun getInt(key: String, defaultValue: Int): Int = sp.getInt(key, defaultValue)
    override fun getLong(key: String, defaultValue: Long): Long = sp.getLong(key, defaultValue)
    override fun allKeys(): Set<String> = sp.all.keys.toSet()

    override fun putString(key: String, value: String) {
        sp.edit().putString(key, value).commit()
    }

    override fun putInt(key: String, value: Int) {
        sp.edit().putInt(key, value).commit()
    }

    override fun putLong(key: String, value: Long) {
        sp.edit().putLong(key, value).commit()
    }

    override fun remove(key: String) {
        sp.edit().remove(key).commit()
    }

    override fun removeAll(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val editor = sp.edit()
        for (k in keys) editor.remove(k)
        editor.commit()
    }
}

/**
 * Thread-safe in-memory store for deterministic JVM unit tests.
 */
class InMemorySessionGuardStore : SessionGuardStore {
    private val data = LinkedHashMap<String, Any>()

    @Synchronized override fun getString(key: String): String? = data[key] as? String
    @Synchronized override fun getInt(key: String, defaultValue: Int): Int = (data[key] as? Int) ?: defaultValue
    @Synchronized override fun getLong(key: String, defaultValue: Long): Long = (data[key] as? Long) ?: defaultValue
    @Synchronized override fun allKeys(): Set<String> = data.keys.toSet()
    @Synchronized override fun putString(key: String, value: String) { data[key] = value }
    @Synchronized override fun putInt(key: String, value: Int) { data[key] = value }
    @Synchronized override fun putLong(key: String, value: Long) { data[key] = value }
    @Synchronized override fun remove(key: String) { data.remove(key) }
    @Synchronized override fun removeAll(keys: Collection<String>) { keys.forEach { data.remove(it) } }
}

/**
 * Offline crash-loop and codec-stall guard preventing repeated hard crashes, LMK kills,
 * or MediaCodec hangs on problematic hardware export specs.
 *
 * Lifecycle:
 * - [markExportStart] persists an in-flight spec marker before a hardware pass starts.
 * - [markExportEnd] clears the in-flight marker on completion, cancellation, or handled error.
 * - [recordCrashIfAny] runs at app startup: an uncleared marker blames that spec (+1 failure).
 * - [recordStall] records codec hangs/deadlocks into the same unified failure counter (+1 failure).
 * - [isExcluded] returns `true` once failures reach [EXCLUSION_THRESHOLD] (2), so
 *   `ExportCoordinator` immediately skips broken hardware candidates in favor of SW fallback.
 * - [resetFailures] must ONLY be called after a verified export success (`ExportVerifier`) or
 *   explicit user/environment reset.
 * - Exclusions automatically reset when OS `Build.FINGERPRINT` or app version changes, or
 *   when an exclusion entry exceeds [exclusionTtlMs].
 */
class SessionGuard(
    private val store: SessionGuardStore,
    private val environmentSignature: String = currentEnvironmentSignature(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val exclusionThreshold: Int = EXCLUSION_THRESHOLD,
    private val exclusionTtlMs: Long = DEFAULT_EXCLUSION_TTL_MS
) {
    constructor(ctx: Context) : this(
        store = SharedPreferencesGuardStore(
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ),
        environmentSignature = currentEnvironmentSignature()
    )

    init {
        resetIfEnvironmentChanged()
    }

    fun markExportStart(specKey: String) {
        store.putString(KEY_INFLIGHT, specKey)
    }

    fun markExportEnd() {
        store.remove(KEY_INFLIGHT)
    }

    /**
     * Called at app startup. If a spec remained marked as in-flight, the process crashed or was
     * killed by LMK during that export pass; blame that spec (+1 unified failure count).
     */
    fun recordCrashIfAny(): String? {
        val inflightKey = store.getString(KEY_INFLIGHT) ?: return null
        store.remove(KEY_INFLIGHT)
        incrementFailure(inflightKey)
        return inflightKey
    }

    /**
     * Records a codec stall/hang/deadlock for [specKey] using the unified failure counter.
     * Clears the in-flight marker if it matches [specKey] and returns the updated failure count.
     */
    fun recordStall(specKey: String): Int {
        if (store.getString(KEY_INFLIGHT) == specKey) {
            store.remove(KEY_INFLIGHT)
        }
        return incrementFailure(specKey)
    }

    /**
     * Unified failure recorder for hard crashes, stalls, or repeated hardware failures.
     */
    fun recordFailure(specKey: String): Int = recordStall(specKey)

    /**
     * Returns the current non-expired failure count for [specKey].
     */
    fun failureCount(specKey: String): Int {
        val count = store.getInt(failKey(specKey), 0)
        if (count <= 0) return 0
        if (isExpired(specKey)) {
            resetFailures(specKey)
            return 0
        }
        return count
    }

    /**
     * Returns `true` when [specKey] has reached [exclusionThreshold] (>= 2) non-expired crashes/stalls.
     */
    fun isExcluded(specKey: String): Boolean = failureCount(specKey) >= exclusionThreshold

    /**
     * Clears failure state for [specKey]. Must ONLY be called after a verified export success
     * or explicit user reset — never unconditionally before attempting an export.
     */
    fun resetFailures(specKey: String) {
        store.removeAll(listOf(failKey(specKey), failTimestampKey(specKey)))
    }

    /**
     * Explicit full reset of all tracked failures and exclusions while retaining environment signature.
     */
    fun clearAllExclusions() {
        val toRemove = store.allKeys().filter { key ->
            key == KEY_INFLIGHT || key.startsWith(PREFIX_FAIL) || key.startsWith(PREFIX_FAIL_TS)
        }
        store.removeAll(toRemove)
    }

    private fun incrementFailure(specKey: String): Int {
        val current = failureCount(specKey)
        val updated = current + 1
        store.putInt(failKey(specKey), updated)
        store.putLong(failTimestampKey(specKey), clockMs())
        return updated
    }

    private fun isExpired(specKey: String): Boolean {
        if (exclusionTtlMs <= 0L) return false
        val recordedAt = store.getLong(failTimestampKey(specKey), 0L)
        if (recordedAt <= 0L) return false
        val ageMs = clockMs() - recordedAt
        return ageMs >= exclusionTtlMs
    }

    private fun resetIfEnvironmentChanged() {
        val storedSignature = store.getString(KEY_ENV_SIGNATURE)
        if (storedSignature == environmentSignature) return
        // Only wipe existing exclusions if we previously tracked an older fingerprint/version,
        // or establish the baseline signature cleanly on first upgrade without erasing fresh keys.
        if (storedSignature != null) {
            clearAllExclusions()
        }
        store.putString(KEY_ENV_SIGNATURE, environmentSignature)
    }

    private fun failKey(specKey: String): String = "$PREFIX_FAIL$specKey"
    private fun failTimestampKey(specKey: String): String = "$PREFIX_FAIL_TS$specKey"

    companion object {
        const val PREFS_NAME = "flowcut_guard"
        const val EXCLUSION_THRESHOLD = 2
        const val DEFAULT_EXCLUSION_TTL_MS = 14L * 24L * 60L * 60L * 1000L // 14 days

        private const val KEY_INFLIGHT = "inflight"
        private const val KEY_ENV_SIGNATURE = "env_signature"
        private const val PREFIX_FAIL = "fail_"
        private const val PREFIX_FAIL_TS = "fail_ts_"

        fun currentEnvironmentSignature(): String {
            val fingerprint = try {
                Build.FINGERPRINT?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val versionCode = try {
                BuildConfig.VERSION_CODE.toString()
            } catch (_: Throwable) {
                "0"
            }
            return "$fingerprint|$versionCode"
        }
    }
}
