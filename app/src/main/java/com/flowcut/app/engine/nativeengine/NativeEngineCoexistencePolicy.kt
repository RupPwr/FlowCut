package com.flowcut.app.engine.nativeengine

/**
 * Active preview backend identifier.
 * FlowCut is consolidated unconditionally onto [NATIVE_CPP] (C++20 + NDK + FFmpeg + Oboe + GLES 3.0).
 */
enum class ActivePreviewBackend {
    NATIVE_CPP
}

object NativeEngineCoexistencePolicy {

    /** Unconditionally resolves to [ActivePreviewBackend.NATIVE_CPP]. */
    fun resolveActiveBackend(useNativeEngine: Boolean = true): ActivePreviewBackend =
        ActivePreviewBackend.NATIVE_CPP

    /** Legacy Kotlin media engines have been removed in Batch 3. */
    fun shouldAllocateLegacyEngine(useNativeEngine: Boolean = true): Boolean = false

    /** Native C++20 engine is always allocated unconditionally. */
    fun shouldAllocateNativeEngine(useNativeEngine: Boolean = true): Boolean = true

    /** Legacy Kotlin PiP proxy transcoding has been removed; C++ decodes source PiP directly. */
    fun shouldScheduleLegacyPipProxy(nativeEngineActive: Boolean = true): Boolean = false

    /** 10-bit / HLG / PQ / HDR clips are handled natively via FFmpeg SW tone-mapping. */
    fun shouldBypassLegacyHdrRejection(nativeEngineActive: Boolean = true): Boolean = true

    /**
     * Evaluates whether a probed video codec/MIME is accepted during import by FlowCut's
     * C++20 + FFmpeg pipeline (supports AVC, HEVC including 10-bit/HDR, VP8, VP9, AV1,
     * MPEG-4, MJPEG, and Dolby Vision base-layer streams).
     */
    fun isVideoCodecAllowedForImport(codecOrMime: String, nativeEngineActive: Boolean = true): Boolean {
        val lower = codecOrMime.trim().lowercase()
        if (lower.isEmpty()) return false
        return lower.startsWith("video/") ||
            lower == "h264" || lower == "hevc" || lower == "h265" ||
            lower == "vp8" || lower == "vp9" || lower == "av1" ||
            lower == "mpeg4" || lower == "mjpeg" || lower.contains("avc") ||
            lower.contains("hevc") || lower.contains("dolby")
    }

    /** Routes metadata probing, thumbnails, lossless remux/audio-extract, and ExportVerifier to C++ FFmpeg. */
    fun shouldUseNativeFfmpegMediaTools(nativeEngineActive: Boolean = true, nativeLibLoaded: Boolean = true): Boolean =
        nativeLibLoaded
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
