package com.flowcut.app.engine.perf

import android.content.Context
import android.content.SharedPreferences

/**
 * Immutable app-wide runtime-learned adaptive overrides persisted locally on-device.
 * Merged with static [DeviceQuirks] in [DeviceCapabilityStore] and refreshed live.
 */
data class LearnedQuirks(
    val disableOperatingRateKey: Boolean = false,
    val preferSoftwareMainDecode: Boolean = false,
    val previewResolutionCap: Int? = null,
    val preferSoftwarePipDecode: Boolean = false,
    val requireMacroblock16Alignment: Boolean = false,
    val maxSafeConcurrentPipCap: Int? = null,
    val conservativeThumbnailBudget: Boolean = false,
    val maxSafeExportHeightCap: Int? = null
) {
    val hasAnyActiveOverride: Boolean
        get() = disableOperatingRateKey || preferSoftwareMainDecode || previewResolutionCap != null ||
            preferSoftwarePipDecode || requireMacroblock16Alignment || maxSafeConcurrentPipCap != null ||
            conservativeThumbnailBudget || maxSafeExportHeightCap != null

    companion object { val NONE = LearnedQuirks() }
}

/**
 * App-wide runtime failure signals fed into [RuntimeQuirkLearner].
 * Every signal is threshold-gated (`>= 2` occurrences) so transient glitches never downgrade hardware.
 */
sealed class RuntimeFailureSignal {
    data object OPERATING_RATE_CONFIGURE_FAILURE : RuntimeFailureSignal()
    data object MAIN_HW_DECODE_STALL : RuntimeFailureSignal()
    data object PIP_HW_DECODE_STALL : RuntimeFailureSignal()
    @Deprecated("Legacy proxy pipeline removed; kept solely for backward-safe signal key handling")
    data object PROXY_ENCODE_ALIGNMENT_OR_STALL : RuntimeFailureSignal()
    data object MULTI_PIP_CONTENTION : RuntimeFailureSignal()
    data object SUSTAINED_SEVERE_PREVIEW_JANK : RuntimeFailureSignal()
    data object REPEATED_EMERGENCY_MEMORY_PRESSURE : RuntimeFailureSignal()
    data class HW_EXPORT_RESOLUTION_FAILURE(val height: Int) : RuntimeFailureSignal()
}

/**
 * Persistence contract backing [RuntimeQuirkLearner] (decoupled from Android framework for JVM tests).
 */
interface RuntimeQuirkStore {
    fun getString(key: String): String?
    fun getInt(key: String, defaultValue: Int = 0): Int
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun allKeys(): Set<String>
    fun putString(key: String, value: String)
    fun putInt(key: String, value: Int)
    fun putLong(key: String, value: Long)
    fun removeAll(keys: Collection<String>)
}

/**
 * Non-blocking [SharedPreferences] store using `.apply()` so hot-path signal recording never blocks
 * render, decode, or audio threads on disk I/O.
 */
class SharedPreferencesRuntimeQuirkStore(
    private val sp: SharedPreferences
) : RuntimeQuirkStore {
    override fun getString(key: String): String? = sp.getString(key, null)
    override fun getInt(key: String, defaultValue: Int): Int = sp.getInt(key, defaultValue)
    override fun getLong(key: String, defaultValue: Long): Long = sp.getLong(key, defaultValue)
    override fun allKeys(): Set<String> = sp.all.keys.toSet()
    override fun putString(key: String, value: String) { sp.edit().putString(key, value).apply() }
    override fun putInt(key: String, value: Int) { sp.edit().putInt(key, value).apply() }
    override fun putLong(key: String, value: Long) { sp.edit().putLong(key, value).apply() }
    override fun removeAll(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val editor = sp.edit()
        for (k in keys) editor.remove(k)
        editor.apply()
    }
}

/** Thread-safe in-memory store for deterministic JVM unit tests. */
class InMemoryRuntimeQuirkStore : RuntimeQuirkStore {
    private val data = LinkedHashMap<String, Any>()

    @Synchronized override fun getString(key: String): String? = data[key] as? String
    @Synchronized override fun getInt(key: String, defaultValue: Int): Int = (data[key] as? Int) ?: defaultValue
    @Synchronized override fun getLong(key: String, defaultValue: Long): Long = (data[key] as? Long) ?: defaultValue
    @Synchronized override fun allKeys(): Set<String> = data.keys.toSet()
    @Synchronized override fun putString(key: String, value: String) { data[key] = value }
    @Synchronized override fun putInt(key: String, value: Int) { data[key] = value }
    @Synchronized override fun putLong(key: String, value: Long) { data[key] = value }
    @Synchronized override fun removeAll(keys: Collection<String>) { keys.forEach { data.remove(it) } }
}

/**
 * Offline self-learning runtime quirk engine for unknown Android devices.
 *
 * - Threshold-gated: promotes a failure signal to an active [LearnedQuirks] override only after
 *   [promotionThreshold] (default 2) non-expired failures.
 * - Auto-reset: wipes stale learned quirks when OS `Build.FINGERPRINT` or app `VERSION_CODE`
 *   changes, or when individual quirk entries exceed [ttlMs] (default 30 days).
 * - Thread-safe with lock-free reads of the cached [LearnedQuirks] snapshot.
 */
class RuntimeQuirkLearner(
    private val store: RuntimeQuirkStore,
    private val environmentSignature: String = SessionGuard.currentEnvironmentSignature(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val promotionThreshold: Int = DEFAULT_PROMOTION_THRESHOLD,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val onLearnedQuirksChanged: ((LearnedQuirks) -> Unit)? = null
) {
    constructor(context: Context, onLearnedQuirksChanged: ((LearnedQuirks) -> Unit)? = null) : this(
        store = SharedPreferencesRuntimeQuirkStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ),
        environmentSignature = SessionGuard.currentEnvironmentSignature(),
        onLearnedQuirksChanged = onLearnedQuirksChanged
    )

    private val lock = Any()
    @Volatile private var cachedQuirks: LearnedQuirks = LearnedQuirks.NONE

    init {
        synchronized(lock) {
            resetIfEnvironmentChangedLocked()
            cachedQuirks = computeLearnedQuirksLocked(purgeExpired = true)
        }
    }

    /** Fast lock-free read of active learned quirks; purges expired entries lazily if needed. */
    fun currentLearnedQuirks(): LearnedQuirks {
        synchronized(lock) {
            val fresh = computeLearnedQuirksLocked(purgeExpired = true)
            if (fresh != cachedQuirks) {
                cachedQuirks = fresh
                onLearnedQuirksChanged?.invoke(fresh)
            }
            return fresh
        }
    }

    /** Returns the non-expired failure count recorded for [signal]. */
    fun failureCount(signal: RuntimeFailureSignal): Int {
        val key = signalKey(signal) ?: return 0
        synchronized(lock) { return activeCountLocked(key, purgeExpired = true) }
    }

    /**
     * Records a runtime failure [signal]. Returns `true` if this call promoted a new or stricter
     * [LearnedQuirks] override (and notifies [onLearnedQuirksChanged]).
     */
    fun recordSignal(signal: RuntimeFailureSignal): Boolean {
        val key = signalKey(signal) ?: return false
        val updated: LearnedQuirks
        val changed: Boolean
        synchronized(lock) {
            val count = activeCountLocked(key, purgeExpired = true) + 1
            store.putInt(countKey(key), count)
            store.putLong(tsKey(key), clockMs())
            updated = computeLearnedQuirksLocked(purgeExpired = true)
            changed = updated != cachedQuirks
            cachedQuirks = updated
        }
        if (changed) onLearnedQuirksChanged?.invoke(updated)
        return changed
    }

    /** Explicit reset clearing all learned quirks and failure counters while retaining env signature. */
    fun resetAllLearnedQuirks() {
        val changed: Boolean
        synchronized(lock) {
            clearStoredQuirkKeysLocked()
            changed = cachedQuirks != LearnedQuirks.NONE
            cachedQuirks = LearnedQuirks.NONE
        }
        if (changed) onLearnedQuirksChanged?.invoke(LearnedQuirks.NONE)
    }

    private fun computeLearnedQuirksLocked(purgeExpired: Boolean): LearnedQuirks {
        val disableOpRate = isPromotedLocked(SIG_OP_RATE, purgeExpired)
        val preferSwMain = isPromotedLocked(SIG_MAIN_STALL, purgeExpired)
        val proxyStall = isPromotedLocked(SIG_PROXY_STALL, purgeExpired)
        val preferSwPip = isPromotedLocked(SIG_PIP_STALL, purgeExpired) || proxyStall
        val requireMb16 = proxyStall
        val previewCap = if (isPromotedLocked(SIG_PREVIEW_JANK, purgeExpired)) LEARNED_PREVIEW_CAP_PX else null
        val pipCap = if (isPromotedLocked(SIG_MULTI_PIP, purgeExpired)) LEARNED_CONCURRENT_PIP_CAP else null
        val conservativeThumb = isPromotedLocked(SIG_EMERGENCY_MEM, purgeExpired)

        val export2160Failed = isPromotedLocked(SIG_EXPORT_2160, purgeExpired)
        val export1440Failed = isPromotedLocked(SIG_EXPORT_1440, purgeExpired)
        val exportCap: Int? = when {
            export1440Failed -> 1080
            export2160Failed -> 1440
            else -> null
        }

        return LearnedQuirks(
            disableOperatingRateKey = disableOpRate,
            preferSoftwareMainDecode = preferSwMain,
            previewResolutionCap = previewCap,
            preferSoftwarePipDecode = preferSwPip,
            requireMacroblock16Alignment = requireMb16,
            maxSafeConcurrentPipCap = pipCap,
            conservativeThumbnailBudget = conservativeThumb,
            maxSafeExportHeightCap = exportCap
        )
    }

    private fun isPromotedLocked(key: String, purgeExpired: Boolean): Boolean =
        activeCountLocked(key, purgeExpired) >= promotionThreshold

    private fun activeCountLocked(key: String, purgeExpired: Boolean): Int {
        val count = store.getInt(countKey(key), 0)
        if (count <= 0) return 0
        if (ttlMs > 0L) {
            val recordedAt = store.getLong(tsKey(key), 0L)
            if (recordedAt > 0L && (clockMs() - recordedAt) >= ttlMs) {
                if (purgeExpired) store.removeAll(listOf(countKey(key), tsKey(key)))
                return 0
            }
        }
        return count
    }

    private fun resetIfEnvironmentChangedLocked() {
        val stored = store.getString(KEY_ENV_SIGNATURE)
        if (stored == environmentSignature) return
        if (stored != null) clearStoredQuirkKeysLocked()
        store.putString(KEY_ENV_SIGNATURE, environmentSignature)
    }

    private fun clearStoredQuirkKeysLocked() {
        val keys = store.allKeys().filter { it.startsWith(PREFIX_COUNT) || it.startsWith(PREFIX_TS) }
        store.removeAll(keys)
    }

    @Suppress("DEPRECATION")
    private fun signalKey(signal: RuntimeFailureSignal): String? = when (signal) {
        RuntimeFailureSignal.OPERATING_RATE_CONFIGURE_FAILURE -> SIG_OP_RATE
        RuntimeFailureSignal.MAIN_HW_DECODE_STALL -> SIG_MAIN_STALL
        RuntimeFailureSignal.PIP_HW_DECODE_STALL -> SIG_PIP_STALL
        RuntimeFailureSignal.PROXY_ENCODE_ALIGNMENT_OR_STALL -> SIG_PROXY_STALL
        RuntimeFailureSignal.MULTI_PIP_CONTENTION -> SIG_MULTI_PIP
        RuntimeFailureSignal.SUSTAINED_SEVERE_PREVIEW_JANK -> SIG_PREVIEW_JANK
        RuntimeFailureSignal.REPEATED_EMERGENCY_MEMORY_PRESSURE -> SIG_EMERGENCY_MEM
        is RuntimeFailureSignal.HW_EXPORT_RESOLUTION_FAILURE -> when {
            signal.height >= 2160 -> SIG_EXPORT_2160
            signal.height >= 1440 -> SIG_EXPORT_1440
            else -> null
        }
    }

    private fun countKey(sig: String): String = "$PREFIX_COUNT$sig"
    private fun tsKey(sig: String): String = "$PREFIX_TS$sig"

    companion object {
        const val PREFS_NAME = "flowcut_runtime_quirks"
        const val DEFAULT_PROMOTION_THRESHOLD = 2
        const val DEFAULT_TTL_MS = 30L * 24L * 60L * 60L * 1000L // 30 days
        const val LEARNED_PREVIEW_CAP_PX = 540
        const val LEARNED_CONCURRENT_PIP_CAP = 1

        private const val KEY_ENV_SIGNATURE = "env_signature"
        private const val PREFIX_COUNT = "cnt_"
        private const val PREFIX_TS = "ts_"

        private const val SIG_OP_RATE = "op_rate"
        private const val SIG_MAIN_STALL = "main_hw_stall"
        private const val SIG_PIP_STALL = "pip_hw_stall"
        private const val SIG_PROXY_STALL = "proxy_align_stall"
        private const val SIG_MULTI_PIP = "multi_pip_contention"
        private const val SIG_PREVIEW_JANK = "preview_severe_jank"
        private const val SIG_EMERGENCY_MEM = "emergency_mem"
        private const val SIG_EXPORT_2160 = "export_hw_2160"
        private const val SIG_EXPORT_1440 = "export_hw_1440"
    }
}
