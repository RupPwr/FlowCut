package com.flowcut.app.engine.nativeengine

/**
 * Capability snapshot reported by `libflowcut_native.so`.
 * Constructor signature is invoked directly from `FlowCutJniBridge.cpp` — keep field order stable.
 */
data class NativeCapabilities(
    val nativeLoaded: Boolean = false,
    val hasFfmpeg: Boolean = false,
    val oboeAvailable: Boolean = false,
    val activeAbi: String = "",
    val oboeVersion: String = ""
)

/**
 * Header-only media metadata returned in 10-30ms by `NativeMetadataProbe` without decoding frames.
 * Constructor signature is invoked directly from `FlowCutJniBridge.cpp` — keep field order stable.
 */
data class NativeMediaMetadata(
    val width: Int,
    val height: Int,
    val durationUs: Long,
    val fps: Float,
    val rotation: Int,
    val videoCodec: String,
    val audioSampleRate: Int,
    val audioChannels: Int,
    val hasAudio: Boolean,
    val usedFfmpeg: Boolean = false
) {
    val displayWidth: Int get() = if (rotation == 90 || rotation == 270) height else width
    val displayHeight: Int get() = if (rotation == 90 || rotation == 270) width else height
}

/**
 * Immutable descriptor for a single audio track (Main or PiP) scheduled on the native Oboe mixer.
 */
data class NativeAudioTrackSpec(
    val fd: Int,
    val length: Long = -1L,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val sourceInUs: Long = 0L,
    val volume: Float = 1.0f,
    val muted: Boolean = false
) {
    val isValid: Boolean get() = fd >= 0 && timelineStartUs >= 0L && timelineEndUs > timelineStartUs

    fun normalized(): NativeAudioTrackSpec = copy(
        timelineStartUs = timelineStartUs.coerceAtLeast(0L),
        sourceInUs = sourceInUs.coerceAtLeast(0L),
        volume = if (volume.isFinite()) volume.coerceIn(MIN_VOLUME, MAX_VOLUME) else 1.0f
    )

    companion object {
        const val MAX_CONCURRENT_TRACKS: Int = 5
        const val MIN_VOLUME: Float = 0.0f
        const val MAX_VOLUME: Float = 2.0f

        /** Filters invalid windows, clamps volumes/offsets, and enforces the 5-track mixer cap. */
        fun sanitizeTrackList(tracks: List<NativeAudioTrackSpec>): List<NativeAudioTrackSpec> =
            tracks.asSequence()
                .filter { it.isValid }
                .take(MAX_CONCURRENT_TRACKS)
                .map { it.normalized() }
                .toList()
    }
}

/**
 * Safe Kotlin JNI facade over `libflowcut_native.so`.
 *
 * Loads the native library lazily and degrades cleanly on JVM unit-test hosts where Android NDK
 * shared libraries are unavailable.
 */
object NativeEngineBridge {

    private const val LIBRARY_NAME = "flowcut_native"
    private val lock = Any()

    @Volatile private var loadAttempted: Boolean = false
    @Volatile private var libraryLoaded: Boolean = false
    @Volatile private var sessionHandle: Long = 0L

    val isNativeLibraryLoaded: Boolean
        get() {
            ensureLoaded()
            return libraryLoaded
        }

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return libraryLoaded
        synchronized(lock) {
            if (loadAttempted) return libraryLoaded
            libraryLoaded = try {
                System.loadLibrary(LIBRARY_NAME)
                true
            } catch (_: Throwable) {
                false
            }
            loadAttempted = true
            return libraryLoaded
        }
    }

    private fun ensureSessionLocked(): Long {
        if (!libraryLoaded) return 0L
        if (sessionHandle == 0L) {
            sessionHandle = try { nativeCreateSession() } catch (_: Throwable) { 0L }
        }
        return sessionHandle
    }

    internal fun acquireSessionHandle(): Long {
        if (!ensureLoaded()) return 0L
        return synchronized(lock) { ensureSessionLocked() }
    }

    internal fun currentSessionHandle(): Long = if (ensureLoaded()) sessionHandle else 0L

    fun getNativeCapabilities(): NativeCapabilities {
        if (!ensureLoaded()) return NativeCapabilities(nativeLoaded = false)
        return synchronized(lock) {
            val handle = ensureSessionLocked()
            try {
                nativeGetCapabilities(handle) ?: NativeCapabilities(nativeLoaded = true)
            } catch (_: Throwable) {
                NativeCapabilities(nativeLoaded = false)
            }
        }
    }

    fun probeMediaMetadata(fd: Int, length: Long = -1L): NativeMediaMetadata? {
        if (fd < 0 || !ensureLoaded()) return null
        return try { nativeProbeMediaMetadata(fd, length) } catch (_: Throwable) { null }
    }

    fun configureAudioTracks(tracks: List<NativeAudioTrackSpec>): Boolean {
        val valid = NativeAudioTrackSpec.sanitizeTrackList(tracks)
        if (!ensureLoaded()) return false
        val n = valid.size
        val fds = IntArray(n) { valid[it].fd }
        val lengths = LongArray(n) { valid[it].length }
        val starts = LongArray(n) { valid[it].timelineStartUs }
        val ends = LongArray(n) { valid[it].timelineEndUs }
        val srcIns = LongArray(n) { valid[it].sourceInUs }
        val vols = FloatArray(n) { valid[it].volume }
        val muted = BooleanArray(n) { valid[it].muted }
        return synchronized(lock) {
            val handle = ensureSessionLocked()
            if (handle == 0L) return@synchronized false
            try {
                nativeConfigureAudioTracks(handle, fds, lengths, starts, ends, srcIns, vols, muted)
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun play(): Boolean {
        if (!ensureLoaded()) return false
        return synchronized(lock) {
            val handle = ensureSessionLocked()
            if (handle == 0L) return@synchronized false
            try { nativePlay(handle) } catch (_: Throwable) { false }
        }
    }

    fun pause() {
        if (!ensureLoaded()) return
        synchronized(lock) {
            val handle = sessionHandle
            if (handle != 0L) try { nativePause(handle) } catch (_: Throwable) {}
        }
    }

    fun seekTo(timelineUs: Long) {
        if (!ensureLoaded()) return
        synchronized(lock) {
            val handle = ensureSessionLocked()
            if (handle != 0L) try { nativeSeekTo(handle, timelineUs.coerceAtLeast(0L)) } catch (_: Throwable) {}
        }
    }

    fun setPlaybackRate(rate: Float) {
        if (!ensureLoaded()) return
        val safeRate = if (rate.isFinite() && rate > 0f) rate.coerceIn(0.1f, 8.0f) else 1.0f
        synchronized(lock) {
            val handle = ensureSessionLocked()
            if (handle != 0L) try { nativeSetPlaybackRate(handle, safeRate) } catch (_: Throwable) {}
        }
    }

    fun getMasterClockUs(): Long {
        if (!ensureLoaded()) return 0L
        val handle = sessionHandle
        if (handle == 0L) return 0L
        return try { nativeGetMasterClockUs(handle) } catch (_: Throwable) { 0L }
    }

    fun releaseAudio() {
        if (!ensureLoaded()) return
        synchronized(lock) {
            val handle = sessionHandle
            if (handle != 0L) try { nativeReleaseAudio(handle) } catch (_: Throwable) {}
        }
    }

    fun releaseSession() {
        synchronized(lock) {
            val handle = sessionHandle
            sessionHandle = 0L
            if (handle != 0L && libraryLoaded) {
                try { nativeDestroySession(handle) } catch (_: Throwable) {}
            }
        }
    }

    private external fun nativeCreateSession(): Long
    private external fun nativeDestroySession(handle: Long)
    private external fun nativeGetCapabilities(handle: Long): NativeCapabilities?
    private external fun nativeProbeMediaMetadata(fd: Int, length: Long): NativeMediaMetadata?
    private external fun nativeConfigureAudioTracks(
        handle: Long,
        fds: IntArray,
        lengths: LongArray,
        timelineStartsUs: LongArray,
        timelineEndsUs: LongArray,
        sourceInsUs: LongArray,
        volumes: FloatArray,
        mutedFlags: BooleanArray
    ): Boolean
    private external fun nativePlay(handle: Long): Boolean
    private external fun nativePause(handle: Long)
    private external fun nativeSeekTo(handle: Long, timelineUs: Long)
    private external fun nativeSetPlaybackRate(handle: Long, rate: Float)
    private external fun nativeGetMasterClockUs(handle: Long): Long
    private external fun nativeReleaseAudio(handle: Long)
}
