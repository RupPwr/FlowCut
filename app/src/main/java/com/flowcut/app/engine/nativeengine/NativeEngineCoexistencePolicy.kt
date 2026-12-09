package com.flowcut.app.engine.nativeengine

/**
 * Strictly mutually exclusive preview backend selection.
 * Guarantees Legacy Kotlin (`PreviewRenderer`/`AudioEngine`/`FrameDriver`) and
 * Native C++ (`NativePreviewController`/`NativeEngine`) NEVER allocate or hold
 * hardware decoders or audio focus concurrently.
 */
enum class ActivePreviewBackend {
    LEGACY_KOTLIN,
    NATIVE_CPP
}

object NativeEngineCoexistencePolicy {

    /**
     * Resolves which single preview backend is active for the current setting.
     * When [useNativeEngine] is true, Legacy Kotlin engines MUST NOT be instantiated.
     * When [useNativeEngine] is false, Native C++ sessions MUST NOT be allocated.
     */
    fun resolveActiveBackend(useNativeEngine: Boolean): ActivePreviewBackend =
        if (useNativeEngine) ActivePreviewBackend.NATIVE_CPP else ActivePreviewBackend.LEGACY_KOTLIN

    fun shouldAllocateLegacyEngine(useNativeEngine: Boolean): Boolean = !useNativeEngine

    fun shouldAllocateNativeEngine(useNativeEngine: Boolean): Boolean = useNativeEngine
}

/**
 * Thread-safe, idempotent state machine governing `suspendForExport()` / `resumeAfterExport()`
 * on [NativePreviewController]. Preserves the playhead position and prevents preview playback
 * or decoder attachment while an export session owns hardware MediaCodec slots.
 */
class NativeExportSuspendGuard {
    private val lock = Any()

    @Volatile
    private var suspended: Boolean = false

    @Volatile
    private var preservedPlayheadMsValue: Long = 0L

    @Volatile
    private var wasPlayingBeforeSuspendValue: Boolean = false

    private var suspendTransitionCount: Int = 0
    private var resumeTransitionCount: Int = 0

    val isSuspended: Boolean
        get() = suspended

    val preservedPlayheadMs: Long
        get() = preservedPlayheadMsValue

    val wasPlayingBeforeSuspend: Boolean
        get() = wasPlayingBeforeSuspendValue

    val suspendCount: Int
        get() = synchronized(lock) { suspendTransitionCount }

    val resumeCount: Int
        get() = synchronized(lock) { resumeTransitionCount }

    /**
     * Transitions into export-suspended state idempotently.
     * Returns `true` ONLY on the active -> suspended transition so callers perform teardown once.
     */
    fun onSuspend(currentPlayheadMs: Long, isCurrentlyPlaying: Boolean): Boolean = synchronized(lock) {
        if (suspended) return@synchronized false
        suspended = true
        preservedPlayheadMsValue = currentPlayheadMs.coerceAtLeast(0L)
        wasPlayingBeforeSuspendValue = isCurrentlyPlaying
        suspendTransitionCount += 1
        true
    }

    /**
     * Transitions out of export-suspended state idempotently.
     * Returns the preserved playhead timestamp in ms on the suspended -> active transition,
     * or `null` if not currently suspended.
     */
    fun onResume(): Long? = synchronized(lock) {
        if (!suspended) return@synchronized null
        suspended = false
        resumeTransitionCount += 1
        preservedPlayheadMsValue
    }

    /** Preview playback MUST NOT start while export holds hardware codec slots. */
    fun canStartPlayback(): Boolean = !suspended

    /** Updates preserved playhead if user/system seeks while suspended so resume lands accurately. */
    fun updatePreservedPlayheadIfSuspended(positionMs: Long) = synchronized(lock) {
        if (suspended) {
            preservedPlayheadMsValue = positionMs.coerceAtLeast(0L)
        }
    }
}
