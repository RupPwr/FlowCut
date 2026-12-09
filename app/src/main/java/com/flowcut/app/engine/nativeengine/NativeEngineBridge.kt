package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToLong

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
 * Summary of an incremental snapshot commit reported back by C++ `NativeTimelineGraph`.
 */
data class NativeSnapshotDiffSummary(
    val applied: Boolean = false,
    val addedCount: Int = 0,
    val removedCount: Int = 0,
    val mediaChangedCount: Int = 0,
    val transformOrParamsOnlyCount: Int = 0
) {
    val hasStructuralDecoderChanges: Boolean
        get() = addedCount > 0 || removedCount > 0 || mediaChangedCount > 0
}

/**
 * Immutable descriptor for a single audio track (Main clip, PiP video, or dedicated `LayerType.AUDIO`)
 * scheduled on the unlimited FFmpeg `libswresample` + Oboe native mixer.
 */
data class NativeAudioTrackSpec(
    val fd: Int,
    val length: Long = -1L,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val sourceInUs: Long = 0L,
    val volume: Float = 1.0f,
    val muted: Boolean = false,
    val fadeInUs: Long = 0L,
    val fadeOutUs: Long = 0L,
    val speed: Float = 1.0f,
    val trackKind: Int = TRACK_KIND_MAIN
) {
    val isValid: Boolean get() = fd >= 0 && timelineStartUs >= 0L && timelineEndUs > timelineStartUs

    fun normalized(): NativeAudioTrackSpec = copy(
        timelineStartUs = timelineStartUs.coerceAtLeast(0L),
        sourceInUs = sourceInUs.coerceAtLeast(0L),
        volume = if (volume.isFinite()) volume.coerceIn(MIN_VOLUME, MAX_VOLUME) else 1.0f,
        fadeInUs = fadeInUs.coerceAtLeast(0L),
        fadeOutUs = fadeOutUs.coerceAtLeast(0L),
        speed = if (speed.isFinite() && speed > 0.01f) speed.coerceIn(MIN_SPEED, MAX_SPEED) else 1.0f
    )

    companion object {
        const val TRACK_KIND_MAIN: Int = 0
        const val TRACK_KIND_PIP: Int = 1
        const val TRACK_KIND_AUDIO_OVERLAY: Int = 2
        const val MIN_VOLUME: Float = 0.0f
        const val MAX_VOLUME: Float = 2.0f
        const val MIN_SPEED: Float = 0.25f
        const val MAX_SPEED: Float = 4.0f

        /**
         * Filters invalid windows and clamps volumes/offsets/fades/speed for unlimited simultaneous tracks.
         * (Removes the legacy 5-track hard cap; C++ `NativeAudioMixerPipeline` mixes all active tracks.)
         */
        fun sanitizeTrackList(tracks: List<NativeAudioTrackSpec>): List<NativeAudioTrackSpec> =
            tracks.asSequence()
                .filter { it.isValid }
                .map { it.normalized() }
                .toList()

        /**
         * Pure mirror of `NativeAudioTrackDecoder::computeEnvelopeGain` for JVM verification.
         */
        fun computeEnvelopeGain(
            localUs: Long,
            clipDurationUs: Long,
            fadeInUs: Long,
            fadeOutUs: Long,
            volume: Float,
            muted: Boolean
        ): Float {
            if (muted || !volume.isFinite() || volume <= 0.0001f || clipDurationUs <= 0L) {
                return 0.0f
            }
            val clampedVol = volume.coerceIn(MIN_VOLUME, MAX_VOLUME)
            val safeLocal = localUs.coerceIn(0L, clipDurationUs)
            var effFadeIn = fadeInUs.coerceAtLeast(0L)
            var effFadeOut = fadeOutUs.coerceAtLeast(0L)
            val totalFade = effFadeIn + effFadeOut
            if (totalFade > clipDurationUs && totalFade > 0L) {
                val scale = clipDurationUs.toDouble() / totalFade.toDouble()
                effFadeIn = (effFadeIn.toDouble() * scale).roundToLong()
                effFadeOut = clipDurationUs - effFadeIn
            }
            var env = 1.0f
            if (effFadeIn > 0L && safeLocal < effFadeIn) {
                env *= safeLocal.toFloat() / effFadeIn.toFloat()
            }
            val remainingUs = clipDurationUs - safeLocal
            if (effFadeOut > 0L && remainingUs < effFadeOut) {
                env *= remainingUs.toFloat() / effFadeOut.toFloat()
            }
            return clampedVol * env.coerceIn(0.0f, 1.0f)
        }
    }
}

/**
 * Unified single Kotlin JNI gateway over `libflowcut_native.so`.
 *
 * Every native entry point (`external fun`) in FlowCut lives exclusively in this object and maps
 * 1:1 to `app/src/main/cpp/jni/FlowCutJniBridge.cpp`, backed by C++'s thread-safe
 * `NativeHandleRegistry` (monotonic opaque session handles, zero raw pointers).
 *
 * Degrades cleanly to safe no-ops on JVM unit-test hosts where Android NDK libraries are absent.
 */
object NativeEngineBridge {

    private const val LIBRARY_NAME = "flowcut_native"
    private val lock = Any()

    @Volatile private var loadAttempted: Boolean = false
    @Volatile private var libraryLoaded: Boolean = false
    @Volatile private var defaultSessionHandle: Long = 0L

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

    // =========================================================================
    // Instance Session Handle Management (Backed by C++ NativeHandleRegistry)
    // =========================================================================

    /** Allocates a dedicated native engine session handle (monotonic non-zero ID, or 0L if unavailable). */
    fun createSession(): Long {
        if (!ensureLoaded()) return 0L
        return try { nativeCreateSession() } catch (_: Throwable) { 0L }
    }

    /**
     * Idempotently destroys [handle]: synchronously detaches display surface, stops C++ render
     * thread, drains work, and removes the handle from `NativeHandleRegistry`.
     */
    fun destroySession(handle: Long) {
        if (handle == 0L) return
        synchronized(lock) {
            if (defaultSessionHandle == handle) {
                defaultSessionHandle = 0L
            }
        }
        if (!ensureLoaded()) return
        try { nativeDestroySession(handle) } catch (_: Throwable) {}
    }

    /**
     * Suspends preview video decoders, Oboe audio, and vsync rendering for [handle] before export
     * starts so hardware MediaCodec slots & RAM never collide. Preserves snapshot & playhead.
     */
    fun suspendForExport(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeSuspendForExport(handle) } catch (_: Throwable) {}
    }

    /**
     * Restores preview readiness on [handle] at the preserved playhead after export finishes,
     * cancels, or fails.
     */
    fun resumeAfterExport(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeResumeAfterExport(handle) } catch (_: Throwable) {}
    }

    /**
     * Runs the 5-layer real-device C++ foundation self-test suite (must be called off the UI thread).
     * Returns a formatted PASS/FAIL diagnostic report.
     */
    fun runFoundationDiagnostics(): String {
        if (!ensureLoaded()) {
            return buildString {
                appendLine("=== FlowCut 5-Layer Native Foundation Diagnostics ===")
                appendLine("[LAYER 1&2] FAIL - libflowcut_native.so not loaded")
                appendLine("[LAYER 3A]  FAIL - libflowcut_native.so not loaded")
                appendLine("[LAYER 3B]  FAIL - libflowcut_native.so not loaded")
                appendLine("[LAYER 4]   FAIL - libflowcut_native.so not loaded")
                appendLine("[LAYER 5]   FAIL - libflowcut_native.so not loaded")
                append("OVERALL: FAIL (native library unavailable)")
            }
        }
        return try {
            nativeRunFoundationDiagnostics() ?: "OVERALL: FAIL (empty native diagnostic report)"
        } catch (t: Throwable) {
            "OVERALL: FAIL (${t.javaClass.simpleName}: ${t.message})"
        }
    }

    private fun ensureDefaultSessionLocked(): Long {
        if (!libraryLoaded) return 0L
        if (defaultSessionHandle == 0L) {
            defaultSessionHandle = try { nativeCreateSession() } catch (_: Throwable) { 0L }
        }
        return defaultSessionHandle
    }

    internal fun acquireSessionHandle(): Long {
        if (!ensureLoaded()) return 0L
        return synchronized(lock) { ensureDefaultSessionLocked() }
    }

    internal fun currentSessionHandle(): Long = if (ensureLoaded()) defaultSessionHandle else 0L

    fun releaseSession() {
        val handle = synchronized(lock) {
            val h = defaultSessionHandle
            defaultSessionHandle = 0L
            h
        }
        if (handle != 0L && libraryLoaded) {
            try { nativeDestroySession(handle) } catch (_: Throwable) {}
        }
    }

    // =========================================================================
    // Capabilities, Header-Only Media Probing & Native FFmpeg Waveforms
    // =========================================================================

    fun getNativeCapabilities(handle: Long = 0L): NativeCapabilities {
        if (!ensureLoaded()) return NativeCapabilities(nativeLoaded = false)
        val resolvedHandle = if (handle != 0L) handle else acquireSessionHandle()
        return try {
            nativeGetCapabilities(resolvedHandle) ?: NativeCapabilities(nativeLoaded = true)
        } catch (_: Throwable) {
            NativeCapabilities(nativeLoaded = false)
        }
    }

    fun probeMediaMetadata(fd: Int, length: Long = -1L): NativeMediaMetadata? {
        if (fd < 0 || !ensureLoaded()) return null
        return try { nativeProbeMediaMetadata(fd, length) } catch (_: Throwable) { null }
    }

    /**
     * Opens a read-only [ParcelFileDescriptor] for a local file path (or `file://` URI),
     * invokes header-only native FFmpeg metadata probing, and closes the PFD in `finally`.
     */
    fun probeMediaMetadataFromPath(filePath: String): NativeMediaMetadata? {
        if (filePath.isBlank() || !ensureLoaded()) return null
        val cleanPath = if (filePath.startsWith("file://")) {
            Uri.parse(filePath).path ?: filePath.removePrefix("file://")
        } else {
            filePath
        }
        val file = File(cleanPath)
        if (!file.exists()) return null
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            nativeProbeMediaMetadata(pfd.fd, pfd.statSize)
        } catch (_: Throwable) {
            null
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Opens a read-only [ParcelFileDescriptor] for a `content://` URI, `file://` URI, or raw path,
     * invokes header-only native FFmpeg metadata probing (C++ `::dup()`s the FD synchronously),
     * and closes the PFD in `finally` with zero FD leaks.
     */
    fun probeMediaMetadataFromPathOrUri(context: Context, pathOrUri: String): NativeMediaMetadata? {
        if (pathOrUri.isBlank() || !ensureLoaded()) return null
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = openReadOnlyPfd(context, pathOrUri) ?: return null
            nativeProbeMediaMetadata(pfd.fd, pfd.statSize)
        } catch (_: Throwable) {
            null
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    fun probeMediaMetadataFromUri(context: Context, uri: Uri): NativeMediaMetadata? {
        if (!ensureLoaded()) return null
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = if (uri.scheme == "content") {
                context.contentResolver.openFileDescriptor(uri, "r")
            } else {
                openReadOnlyPfd(context, uri.toString())
            } ?: return null
            nativeProbeMediaMetadata(pfd.fd, pfd.statSize)
        } catch (_: Throwable) {
            null
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    private fun openReadOnlyPfd(context: Context, pathOrUri: String): ParcelFileDescriptor? = try {
        when {
            pathOrUri.startsWith("content://") ->
                context.contentResolver.openFileDescriptor(Uri.parse(pathOrUri), "r")
            pathOrUri.startsWith("file://") ->
                Uri.parse(pathOrUri).path?.let(::File)
                    ?.takeIf { it.exists() && it.canRead() }
                    ?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
            else ->
                File(pathOrUri).takeIf { it.exists() && it.canRead() }
                    ?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
        }
    } catch (_: Throwable) {
        null
    }

    /** Extracts normalized `[0f..1f]` audio waveform peaks via FFmpeg `libavformat`+`libswresample`. */
    fun extractWaveformPeaks(fd: Int, length: Long = -1L, targetSamples: Int = 128): FloatArray? {
        if (fd < 0 || targetSamples <= 0 || !ensureLoaded()) return null
        return try { nativeExtractWaveformPeaks(fd, length, targetSamples) } catch (_: Throwable) { null }
    }

    /** Extracts normalized `[0f..1f]` audio waveform peaks from a filesystem path via FFmpeg. */
    fun extractWaveformPeaksFromPath(filePath: String, targetSamples: Int = 128): FloatArray? {
        if (filePath.isBlank() || targetSamples <= 0 || !ensureLoaded()) return null
        return try { nativeExtractWaveformPeaksFromPath(filePath, targetSamples) } catch (_: Throwable) { null }
    }

    // =========================================================================
    // Versioned TimelineSnapshot & Incremental Diff
    // =========================================================================

    fun applyTimelineSnapshot(
        handle: Long,
        directBuffer: ByteBuffer,
        byteLength: Int
    ): NativeSnapshotDiffSummary {
        if (handle == 0L || !directBuffer.isDirect || byteLength <= 0 || !ensureLoaded()) {
            return NativeSnapshotDiffSummary(applied = false)
        }
        val outSummary = IntArray(5)
        return try {
            val ok = nativeApplyTimelineSnapshot(handle, directBuffer, byteLength, outSummary)
            NativeSnapshotDiffSummary(
                applied = ok && outSummary[0] != 0,
                addedCount = outSummary[1],
                removedCount = outSummary[2],
                mediaChangedCount = outSummary[3],
                transformOrParamsOnlyCount = outSummary[4]
            )
        } catch (_: Throwable) {
            NativeSnapshotDiffSummary(applied = false)
        }
    }

    // =========================================================================
    // Dedicated C++ EGL 1.5 / GLES 3.0 Render Thread Display Surface Lifecycle
    // =========================================================================

    fun attachDisplaySurface(
        handle: Long,
        surface: Surface,
        width: Int,
        height: Int,
        shortSideCapPx: Int,
        outOesTexIds: IntArray
    ): Boolean {
        if (handle == 0L || outOesTexIds.size < NativePreviewLayoutMath.MAX_SLOTS || !ensureLoaded()) {
            return false
        }
        return try {
            nativeAttachDisplaySurface(handle, surface, width, height, shortSideCapPx, outOesTexIds)
        } catch (_: Throwable) {
            false
        }
    }

    fun resizeDisplaySurface(handle: Long, width: Int, height: Int, shortSideCapPx: Int) {
        if (handle == 0L || width <= 0 || height <= 0 || !ensureLoaded()) return
        try { nativeResizeDisplaySurface(handle, width, height, shortSideCapPx) } catch (_: Throwable) {}
    }

    /** Synchronous barrier for `SurfaceHolder.Callback.surfaceDestroyed`. */
    fun detachDisplaySurface(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeDetachDisplaySurface(handle) } catch (_: Throwable) {}
    }

    fun requestRender(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeRequestRender(handle) } catch (_: Throwable) {}
    }

    // =========================================================================
    // Unlimited Multi-Track FFmpeg Audio & Master Clock
    // =========================================================================

    fun configureAudioTracks(tracks: List<NativeAudioTrackSpec>): Boolean =
        configureAudioTracks(acquireSessionHandle(), tracks)

    fun configureAudioTracks(handle: Long, tracks: List<NativeAudioTrackSpec>): Boolean {
        val valid = NativeAudioTrackSpec.sanitizeTrackList(tracks)
        if (handle == 0L || !ensureLoaded()) return false
        val n = valid.size
        val fds = IntArray(n) { valid[it].fd }
        val lengths = LongArray(n) { valid[it].length }
        val starts = LongArray(n) { valid[it].timelineStartUs }
        val ends = LongArray(n) { valid[it].timelineEndUs }
        val srcIns = LongArray(n) { valid[it].sourceInUs }
        val vols = FloatArray(n) { valid[it].volume }
        val muted = BooleanArray(n) { valid[it].muted }
        val fadeIns = LongArray(n) { valid[it].fadeInUs }
        val fadeOuts = LongArray(n) { valid[it].fadeOutUs }
        val speeds = FloatArray(n) { valid[it].speed }
        val kinds = IntArray(n) { valid[it].trackKind }
        return try {
            nativeConfigureAudioTracks(
                handle, fds, lengths, starts, ends, srcIns, vols, muted, fadeIns, fadeOuts, speeds, kinds
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun play(): Boolean = play(acquireSessionHandle())

    fun play(handle: Long): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        return try { nativePlay(handle) } catch (_: Throwable) { false }
    }

    fun pause() = pause(currentSessionHandle())

    fun pause(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativePause(handle) } catch (_: Throwable) {}
    }

    fun seekTo(timelineUs: Long) = seekTo(acquireSessionHandle(), timelineUs)

    fun seekTo(handle: Long, timelineUs: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeSeekTo(handle, timelineUs.coerceAtLeast(0L)) } catch (_: Throwable) {}
    }

    fun setScrubbing(isScrubbing: Boolean) = setScrubbing(currentSessionHandle(), isScrubbing)

    fun setScrubbing(handle: Long, isScrubbing: Boolean) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeSetScrubbing(handle, isScrubbing) } catch (_: Throwable) {}
    }

    fun setPlaybackRate(rate: Float) = setPlaybackRate(acquireSessionHandle(), rate)

    fun setPlaybackRate(handle: Long, rate: Float) {
        if (handle == 0L || !ensureLoaded()) return
        val safeRate = if (rate.isFinite() && rate > 0f) rate.coerceIn(0.1f, 8.0f) else 1.0f
        try { nativeSetPlaybackRate(handle, safeRate) } catch (_: Throwable) {}
    }

    fun getMasterClockUs(): Long = getMasterClockUs(currentSessionHandle())

    fun getMasterClockUs(handle: Long): Long {
        if (handle == 0L || !ensureLoaded()) return 0L
        return try { nativeGetMasterClockUs(handle) } catch (_: Throwable) { 0L }
    }

    fun releaseAudio() = releaseAudio(currentSessionHandle())

    fun releaseAudio(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeReleaseAudio(handle) } catch (_: Throwable) {}
    }

    // =========================================================================
    // Video Decoder Pool (Single Gateway — Delegated to by NativeVideoPoolBridge)
    // =========================================================================

    fun configureVideoPool(handle: Long, maxHwDecoders: Int) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeConfigureVideoPool(handle, maxHwDecoders.coerceAtLeast(0)) } catch (_: Throwable) {}
    }

    fun attachVideoLayer(handle: Long, spec: NativeVideoLayerSpec, surface: Surface): Boolean {
        if (handle == 0L || !spec.isValid || !ensureLoaded()) return false
        val s = spec.normalized()
        return try {
            nativeAttachVideoLayer(
                handle = handle,
                layerId = s.layerId,
                isMain = s.isMain,
                zOrder = s.zOrder,
                slotIndex = s.slotIndex,
                fd = s.fd,
                length = s.length,
                timelineStartUs = s.timelineStartUs,
                timelineEndUs = s.timelineEndUs,
                sourceInUs = s.sourceInUs,
                playbackRate = s.playbackRate,
                targetMaxFps = s.targetMaxFps,
                disableOperatingRateKey = s.disableOperatingRateKey,
                preferSoftwareDecode = s.preferSoftwareDecode,
                surface = surface
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun detachVideoLayer(handle: Long, layerId: Int) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeDetachVideoLayer(handle, layerId) } catch (_: Throwable) {}
    }

    fun updateVisibleWindow(handle: Long, timelineUs: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeUpdateVisibleWindow(handle, timelineUs.coerceAtLeast(0L)) } catch (_: Throwable) {}
    }

    fun getLayerStats(handle: Long, layerId: Int): NativeLayerStats {
        if (handle == 0L || !ensureLoaded()) return NativeLayerStats()
        val out = LongArray(5)
        return try {
            if (!nativeGetLayerStats(handle, layerId, out)) return NativeLayerStats()
            NativeLayerStats(
                activeMode = NativeDecodeMode.fromCode(out[0].toInt()),
                droppedFrames = out[1],
                renderedFrames = out[2],
                lastPtsUs = out[3],
                isStalled = out[4] != 0L
            )
        } catch (_: Throwable) {
            NativeLayerStats()
        }
    }

    fun releaseVideoPool(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeReleaseVideoPool(handle) } catch (_: Throwable) {}
    }

    // =========================================================================
    // GLES 3.0 Compositor & OES Slot Controls (Single Gateway)
    // =========================================================================

    fun initGl(handle: Long, shortSideCapPx: Int, outOesTexIds: IntArray): Boolean {
        if (handle == 0L || outOesTexIds.size < NativePreviewLayoutMath.MAX_SLOTS || !ensureLoaded()) {
            return false
        }
        return try { nativeInitGl(handle, shortSideCapPx, outOesTexIds) } catch (_: Throwable) { false }
    }

    fun resizeGl(handle: Long, viewWidth: Int, viewHeight: Int, shortSideCapPx: Int) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeResizeGl(handle, viewWidth, viewHeight, shortSideCapPx) } catch (_: Throwable) {}
    }

    fun attachSlotSurfaceTexture(handle: Long, slotIndex: Int, surfaceTexture: SurfaceTexture?): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        return try {
            nativeAttachSlotSurfaceTexture(handle, slotIndex, surfaceTexture)
        } catch (_: Throwable) {
            false
        }
    }

    fun updateLayerTransforms(handle: Long, packedTransforms: FloatArray, slotCount: Int) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeUpdateLayerTransforms(handle, packedTransforms, slotCount) } catch (_: Throwable) {}
    }

    fun renderFrame(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeRenderFrame(handle) } catch (_: Throwable) {}
    }

    fun releaseGl(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeReleaseGl(handle) } catch (_: Throwable) {}
    }

    fun markSlotFrameAvailable(handle: Long, slotIndex: Int) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeMarkSlotFrameAvailable(handle, slotIndex) } catch (_: Throwable) {}
    }

    fun hasFirstMainFrame(handle: Long): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        return try { nativeHasFirstMainFrame(handle) } catch (_: Throwable) { false }
    }

    /**
     * Registers a read-only FD for a still image, `.fcolor` file, or freeze-frame video segment
     * so `NativeImageTextureCache` can decode it off-thread without consuming any HW decoder slot.
     * C++ duplicates the FD synchronously via `::dup()`.
     */
    fun registerStaticMediaFd(handle: Long, cacheKey: String, fd: Int, length: Long = -1L): Boolean {
        if (handle == 0L || cacheKey.isBlank() || fd < 0 || !ensureLoaded()) return false
        return try { nativeRegisterStaticMediaFd(handle, cacheKey, fd, length) } catch (_: Throwable) { false }
    }

    // =========================================================================
    // Consolidated JNI Native Method Declarations (ONLY place in Kotlin codebase)
    // =========================================================================

    private external fun nativeCreateSession(): Long
    private external fun nativeDestroySession(handle: Long)
    private external fun nativeSuspendForExport(handle: Long)
    private external fun nativeResumeAfterExport(handle: Long)
    private external fun nativeRunFoundationDiagnostics(): String?
    private external fun nativeGetCapabilities(handle: Long): NativeCapabilities?
    private external fun nativeProbeMediaMetadata(fd: Int, length: Long): NativeMediaMetadata?
    private external fun nativeExtractWaveformPeaks(fd: Int, length: Long, targetSamples: Int): FloatArray?
    private external fun nativeExtractWaveformPeaksFromPath(filePath: String, targetSamples: Int): FloatArray?

    private external fun nativeApplyTimelineSnapshot(
        handle: Long,
        directByteBuffer: ByteBuffer,
        byteLength: Int,
        outDiffSummary: IntArray?
    ): Boolean

    private external fun nativeAttachDisplaySurface(
        handle: Long,
        surface: Surface,
        width: Int,
        height: Int,
        shortSideCapPx: Int,
        outOesTexIds: IntArray
    ): Boolean
    private external fun nativeResizeDisplaySurface(
        handle: Long,
        width: Int,
        height: Int,
        shortSideCapPx: Int
    )
    private external fun nativeDetachDisplaySurface(handle: Long)
    private external fun nativeRequestRender(handle: Long)

    private external fun nativeConfigureAudioTracks(
        handle: Long,
        fds: IntArray,
        lengths: LongArray,
        timelineStartsUs: LongArray,
        timelineEndsUs: LongArray,
        sourceInsUs: LongArray,
        volumes: FloatArray,
        mutedFlags: BooleanArray,
        fadeInsUs: LongArray,
        fadeOutsUs: LongArray,
        speeds: FloatArray,
        trackKinds: IntArray
    ): Boolean
    private external fun nativePlay(handle: Long): Boolean
    private external fun nativePause(handle: Long)
    private external fun nativeSeekTo(handle: Long, timelineUs: Long)
    private external fun nativeSetScrubbing(handle: Long, isScrubbing: Boolean)
    private external fun nativeSetPlaybackRate(handle: Long, rate: Float)
    private external fun nativeGetMasterClockUs(handle: Long): Long
    private external fun nativeReleaseAudio(handle: Long)

    private external fun nativeConfigureVideoPool(handle: Long, maxHwDecoders: Int)
    private external fun nativeAttachVideoLayer(
        handle: Long,
        layerId: Int,
        isMain: Boolean,
        zOrder: Int,
        slotIndex: Int,
        fd: Int,
        length: Long,
        timelineStartUs: Long,
        timelineEndUs: Long,
        sourceInUs: Long,
        playbackRate: Float,
        targetMaxFps: Float,
        disableOperatingRateKey: Boolean,
        preferSoftwareDecode: Boolean,
        surface: Surface
    ): Boolean
    private external fun nativeDetachVideoLayer(handle: Long, layerId: Int)
    private external fun nativeUpdateVisibleWindow(handle: Long, timelineUs: Long)
    private external fun nativeGetLayerStats(handle: Long, layerId: Int, outStats: LongArray): Boolean
    private external fun nativeReleaseVideoPool(handle: Long)

    private external fun nativeInitGl(handle: Long, shortSideCapPx: Int, outOesTexIds: IntArray): Boolean
    private external fun nativeResizeGl(handle: Long, viewWidth: Int, viewHeight: Int, shortSideCapPx: Int)
    private external fun nativeAttachSlotSurfaceTexture(
        handle: Long,
        slotIndex: Int,
        surfaceTexture: SurfaceTexture?
    ): Boolean
    private external fun nativeUpdateLayerTransforms(handle: Long, packedTransforms: FloatArray, slotCount: Int)
    private external fun nativeRenderFrame(handle: Long)
    private external fun nativeReleaseGl(handle: Long)
    private external fun nativeMarkSlotFrameAvailable(handle: Long, slotIndex: Int)
    private external fun nativeHasFirstMainFrame(handle: Long): Boolean
    private external fun nativeRegisterStaticMediaFd(
        handle: Long,
        cacheKey: String,
        fd: Int,
        length: Long
    ): Boolean
}
