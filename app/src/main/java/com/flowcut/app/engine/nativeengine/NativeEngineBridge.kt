package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.AudioVolumeKeyframeMath
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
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
    val usedFfmpeg: Boolean = false,
    val bitDepth: Int = 8,
    val isHdr: Boolean = false,
    val hasVideo: Boolean = width > 0 && height > 0,
    val videoDurationUs: Long = durationUs,
    val audioDurationUs: Long = if (hasAudio) durationUs else 0L
) {
    val displayWidth: Int get() = if (rotation == 90 || rotation == 270) height else width
    val displayHeight: Int get() = if (rotation == 90 || rotation == 270) width else height
}

/**
 * Result of C++ FFmpeg lossless trimmed MP4 remux or Video-to-Audio stream extraction.
 */
data class NativeRemuxResult(
    val success: Boolean = false,
    val syncOffsetUs: Long = 0L,
    val muxedDurationUs: Long = 0L,
    val videoPacketsWritten: Long = 0L,
    val audioPacketsWritten: Long = 0L,
    val streamCopied: Boolean = true
)

/**
 * Result returned by Feature Batch 4 C++20 chunked offline reverse video engine.
 * Constructor signature `(ZILjava/lang/String;JIIZ)V` is invoked directly from `FlowCutJniBridge.cpp`.
 */
data class NativeReverseVideoResult(
    val success: Boolean = false,
    val errorCode: Int = ERR_OK,
    val errorMessage: String = "",
    val durationUs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = false
) {
    companion object {
        const val ERR_OK = 0
        const val ERR_INVALID_ARGS = 1
        const val ERR_CANCELLED = 2
        const val ERR_OPEN_FAILED = 3
        const val ERR_NO_VIDEO = 4
        const val ERR_DECODE_FAILED = 5
        const val ERR_ENCODE_FAILED = 6
        const val ERR_MUX_FAILED = 7
        const val ERR_NO_SPACE = 8
    }

    val isCancelled: Boolean get() = errorCode == ERR_CANCELLED
    val isNoSpace: Boolean get() = errorCode == ERR_NO_SPACE
}

/**
 * Progress callback invoked synchronously from C++ `NativeVideoReverser` on the worker thread
 * with strictly monotonic percentages in `[0..100]`. Kept via `proguard-rules.pro`.
 */
fun interface NativeReverseProgressCallback {
    fun onProgress(percent: Int)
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
 * Runtime performance governor snapshot reported by C++ `NativePerformanceGovernor`.
 * Preview caps apply strictly to interactive preview; offline export renders full resolution.
 */
data class NativePerformanceGovernorInfo(
    val tier: String = "MID",
    val activePreviewCapPx: Int = 720,
    val maxOverlayBitmapDimPx: Int = 1536,
    val cacheBudgetMb: Int = 128,
    val reducedBlurTaps: Boolean = false,
    val stepDownCount: Int = 0
)

/**
 * Lightweight live native performance & telemetry snapshot polled at ~2Hz by the opt-in
 * Native Perf HUD when Native C++ mode is active.
 */
@Serializable
data class NativePerfMetrics(
    val previewFps: Float = 0f,
    val droppedFrames: Long = 0L,
    val governorTier: String = "MID",
    val governorCapPx: Int = 720,
    val governorStepDowns: Int = 0,
    val emaFrameTimeMs: Float = 0f,
    val quirkOpRateFailures: Int = 0,
    val quirkMainHwFailures: Int = 0,
    val quirkPipHwFailures: Int = 0,
    val renderWidth: Int = 0,
    val renderHeight: Int = 0,
    val mainHwDecoders: Int = 0,
    val mainSwDecoders: Int = 0,
    val pipHwDecoders: Int = 0,
    val pipSwDecoders: Int = 0,
    val hasLastExport: Boolean = false,
    val lastExportWidth: Int = 0,
    val lastExportHeight: Int = 0,
    val lastExportEncoderIsHw: Boolean = true,
    val lastExportRetryPass: Int = 0,
    val lastExportSpeedX: Float = 0f
) {
    fun previewFpsLabel(): String =
        "FPS ${String.format(Locale.US, "%.1f", previewFps.coerceAtLeast(0f))} · Drop ${droppedFrames.coerceAtLeast(0L)}"

    fun governorResolutionLabel(): String {
        val safeTier = governorTier.ifBlank { "MID" }
        val safeCap = governorCapPx.coerceIn(480, 1080)
        return if (renderWidth > 0 && renderHeight > 0) {
            "$safeTier / ${safeCap}p (${renderWidth}x${renderHeight})"
        } else {
            "$safeTier / ${safeCap}p"
        }
    }

    fun decoderModesLabel(): String =
        "Dec M ${mainHwDecoders}HW/${mainSwDecoders}SW · PiP ${pipHwDecoders}HW/${pipSwDecoders}SW"

    fun lastExportLabel(): String {
        if (!hasLastExport || lastExportWidth <= 0 || lastExportHeight <= 0) {
            return "Exp --"
        }
        val enc = if (lastExportEncoderIsHw) "HW" else "SW"
        val speed = String.format(Locale.US, "%.2fx", lastExportSpeedX.coerceAtLeast(0f))
        return "Exp ${lastExportWidth}x${lastExportHeight} $enc P$lastExportRetryPass $speed"
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(raw: String?): NativePerfMetrics {
            if (raw.isNullOrBlank()) return NativePerfMetrics()
            return try {
                json.decodeFromString<NativePerfMetrics>(raw)
            } catch (_: Throwable) {
                NativePerfMetrics()
            }
        }
    }
}

/**
 * Snapshot of Phase 4 C++ offline export session progress & terminal state polled from
 * `NativeExportSession` (zero JNI callback global-ref leaks).
 */
data class NativeExportProgressState(
    val state: Int = STATE_IDLE,
    val progress: Float = 0f,
    val renderedFrames: Long = 0L,
    val totalFrames: Long = 0L,
    val etaMs: Long = -1L,
    val errorCode: Int = 0,
    val encodedVideoPackets: Long = 0L,
    val encodedAudioPackets: Long = 0L,
    val activeEncoderName: String = "",
    val activeEncoderIsHardware: Boolean = true,
    val errorMessage: String = ""
) {
    companion object {
        const val STATE_IDLE: Int = 0
        const val STATE_RUNNING: Int = 1
        const val STATE_PAUSED: Int = 2
        const val STATE_COMPLETED: Int = 3
        const val STATE_CANCELLED: Int = 4
        const val STATE_FAILED: Int = 5
    }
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
    val trackKind: Int = TRACK_KIND_MAIN,
    val audioDsp: AudioDspConfig = AudioDspConfig.DEFAULT,
    val volumeKeyframes: List<AudioVolumeKeyframe> = emptyList(),
    val itemId: String = ""
) {
    val isValid: Boolean get() = fd >= 0 && timelineStartUs >= 0L && timelineEndUs > timelineStartUs

    fun normalized(): NativeAudioTrackSpec = copy(
        timelineStartUs = timelineStartUs.coerceAtLeast(0L),
        sourceInUs = sourceInUs.coerceAtLeast(0L),
        volume = if (volume.isFinite()) volume.coerceIn(MIN_VOLUME, MAX_VOLUME) else 1.0f,
        fadeInUs = fadeInUs.coerceAtLeast(0L),
        fadeOutUs = fadeOutUs.coerceAtLeast(0L),
        speed = if (speed.isFinite() && speed > 0.01f) speed.coerceIn(MIN_SPEED, MAX_SPEED) else 1.0f,
        audioDsp = audioDsp.sanitized(),
        volumeKeyframes = AudioVolumeKeyframeMath.sanitizeList(volumeKeyframes)
    )

    companion object {
        const val TRACK_KIND_MAIN: Int = 0
        const val TRACK_KIND_PIP: Int = 1
        const val TRACK_KIND_AUDIO_OVERLAY: Int = 2
        const val MIN_VOLUME: Float = 0.0f
        const val MAX_VOLUME: Float = 2.0f
        const val MAX_PERCEPTUAL_GAIN: Float = 4.0f
        const val MIN_SPEED: Float = 0.1f
        const val MAX_SPEED: Float = 10.0f
        const val MAX_WSOLA_SPEED: Float = 4.0f

        /**
         * Exact Kotlin mirror of C++ `audio_dsp::computePerceptualGain` & `ClipAudioContributor.computeEffectiveGain`:
         * - `0.0..1.0`: quadratic perceptual curve (`v^2`)
         * - `1.0..2.0`: linear high-impact boost up to `4.0x` (+12 dB)
         */
        fun computePerceptualGain(sliderVol: Float): Float {
            if (!sliderVol.isFinite() || sliderVol <= 0.0001f) return 0.0f
            val v = sliderVol.coerceIn(MIN_VOLUME, MAX_VOLUME)
            return if (v <= 1.0f) v * v else 1.0f + (v - 1.0f) * 3.0f
        }

        /**
         * Exact Kotlin mirror of C++ `audio_dsp::computeMultiStreamHeadroomGain` & `ClipAudioContributor.computeMultiStreamHeadroomGain`:
         * `1.0f / sqrt(activeStreamCount)` when `activeStreamCount > 1`, else `1.0f`.
         */
        fun computeMultiStreamHeadroomGain(activeStreamCount: Int): Float {
            if (activeStreamCount <= 1) return 1.0f
            return (1.0 / kotlin.math.sqrt(activeStreamCount.toDouble())).toFloat()
        }

        /**
         * Exact Kotlin mirror of C++ `audio_dsp::softLimitSample` (shared by BOTH Preview `NativeOboeMixer`
         * and Export `NativeAudioMixerPipeline`) & `ClipAudioContributor.softLimit`.
         */
        fun softLimit(x: Float): Float {
            if (!x.isFinite()) return 0.0f
            val absX = kotlin.math.abs(x)
            if (absX <= 0.6f) return x
            val sign = if (x >= 0.0f) 1.0f else -1.0f
            val diff = absX - 0.6f
            return sign * (0.6f + 0.39f * (diff / (0.39f + diff)))
        }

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
         * Pure mirror of `NativeAudioTrackDecoder::computeEnvelopeGain` for JVM verification
         * (quadratic perceptual gain * fade-in/out envelope * optional `AUDIO_IN/OUT/LOOP` animation gain).
         */
        fun computeEnvelopeGain(
            localUs: Long,
            clipDurationUs: Long,
            fadeInUs: Long,
            fadeOutUs: Long,
            volume: Float,
            muted: Boolean,
            animation: NativeSnapshotAnimation? = null
        ): Float {
            if (muted || !volume.isFinite() || volume <= 0.0001f || clipDurationUs <= 0L) {
                return 0.0f
            }
            val perceptualGain = computePerceptualGain(volume)
            if (perceptualGain <= 0.0001f) return 0.0f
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
            val animGain = if (animation != null && (animation.inType > 0 || animation.outType > 0 || animation.loopType > 0)) {
                com.flowcut.app.engine.LayerAnimationEvaluator.evaluateAudioAnimationGain(
                    inType = animation.inType,
                    inDurationUs = animation.inDurationUs,
                    outType = animation.outType,
                    outDurationUs = animation.outDurationUs,
                    loopType = animation.loopType,
                    loopDurationUs = animation.loopDurationUs,
                    localUs = safeLocal,
                    layerDurationUs = clipDurationUs
                )
            } else {
                1.0f
            }
            return perceptualGain * env.coerceIn(0.0f, 1.0f) * animGain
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
     * Suspends active hardware video decoders and closes the Oboe audio stream when the host
     * Activity enters `ON_STOP`, preserving timeline snapshot and playhead timestamp.
     */
    fun suspendForBackground(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeSuspendForBackground(handle) } catch (_: Throwable) {}
    }

    /**
     * Restores decoder admission and requests an immediate frame render when returning to foreground.
     */
    fun resumeFromBackground(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeResumeFromBackground(handle) } catch (_: Throwable) {}
    }

    /**
     * Dispatches Android memory pressure trim (`0=SOFT`, `1=AGGRESSIVE`, `2=EMERGENCY`) onto C++
     * `NativeRenderThread` to shrink FBO, image, and overlay GPU texture caches safely.
     */
    fun trimMemory(handle: Long, level: Int) {
        if (handle == 0L || !ensureLoaded()) return
        try { nativeTrimMemory(handle, level.coerceIn(0, 2)) } catch (_: Throwable) {}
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

    /** Enables or disables in-engine C++ Safe Mode (forces SW decode + LOW-tier conservative caps). */
    fun setSafeMode(enabled: Boolean) {
        if (!ensureLoaded()) return
        try { nativeSetSafeMode(enabled) } catch (_: Throwable) {}
    }

    /** Returns true when C++ NativeDeviceQuirkRegistry Safe Mode is active. */
    fun isSafeMode(): Boolean {
        if (!ensureLoaded()) return false
        return try { nativeIsSafeMode() } catch (_: Throwable) { false }
    }

    /** Synchronizes persisted Kotlin `LearnedQuirks` into C++ `NativeDeviceQuirkRegistry`. */
    fun syncLearnedQuirks(
        disableOperatingRateKey: Boolean,
        preferSoftwareMainDecode: Boolean,
        preferSoftwarePipDecode: Boolean,
        maxSafeExportHeight: Int
    ) {
        if (!ensureLoaded()) return
        try {
            nativeSyncLearnedQuirks(
                disableOperatingRateKey = disableOperatingRateKey,
                preferSoftwareMainDecode = preferSoftwareMainDecode,
                preferSoftwarePipDecode = preferSoftwarePipDecode,
                maxSafeExportHeight = maxSafeExportHeight.coerceAtLeast(0)
            )
        } catch (_: Throwable) {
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

    private fun openUriReadOnlyPfd(context: Context, uri: Uri): ParcelFileDescriptor? = try {
        if (uri.scheme == "content") {
            context.contentResolver.openFileDescriptor(uri, "r")
        } else {
            openReadOnlyPfd(context, uri.toString())
        }
    } catch (_: Throwable) {
        null
    }

    fun probeMediaMetadataFromUri(context: Context, uri: Uri): NativeMediaMetadata? {
        if (!ensureLoaded()) return null
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = openUriReadOnlyPfd(context, uri) ?: return null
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

    internal class PackedAudioTracksJni(
        val fds: IntArray,
        val lengths: LongArray,
        val starts: LongArray,
        val ends: LongArray,
        val srcIns: LongArray,
        val vols: FloatArray,
        val muted: BooleanArray,
        val fadeIns: LongArray,
        val fadeOuts: LongArray,
        val speeds: FloatArray,
        val kinds: IntArray,
        val eqBandsFlat: FloatArray,
        val voiceEffects: IntArray,
        val noiseReductions: FloatArray,
        val autoDuckFlags: BooleanArray,
        val duckAmounts: FloatArray,
        val volKfOffsets: IntArray,
        val volKfCounts: IntArray,
        val volKfTimesMs: LongArray,
        val volKfValues: FloatArray,
        val itemIds: Array<String>
    )

    internal fun packAudioTracksForJni(valid: List<NativeAudioTrackSpec>): PackedAudioTracksJni {
        val n = valid.size
        val eqBandsFlat = FloatArray(n * AudioDspConfig.BAND_COUNT)
        val voiceEffects = IntArray(n)
        val noiseReductions = FloatArray(n)
        val autoDuckFlags = BooleanArray(n)
        val duckAmounts = FloatArray(n)
        val volKfOffsets = IntArray(n)
        val volKfCounts = IntArray(n)
        var totalKfs = 0
        for (i in 0 until n) {
            val spec = valid[i]
            val dsp = spec.audioDsp.sanitized()
            val eqBase = i * AudioDspConfig.BAND_COUNT
            for (b in 0 until AudioDspConfig.BAND_COUNT) {
                eqBandsFlat[eqBase + b] = dsp.eqBandsDb.getOrElse(b) { 0.0f }
            }
            voiceEffects[i] = dsp.voiceEffect.id
            noiseReductions[i] = dsp.noiseReduction
            autoDuckFlags[i] = dsp.autoDuck
            duckAmounts[i] = dsp.duckAmount
            volKfOffsets[i] = totalKfs
            volKfCounts[i] = spec.volumeKeyframes.size
            totalKfs += spec.volumeKeyframes.size
        }
        val volKfTimesMs = LongArray(totalKfs)
        val volKfValues = FloatArray(totalKfs)
        var kfCursor = 0
        for (i in 0 until n) {
            for (kf in valid[i].volumeKeyframes) {
                volKfTimesMs[kfCursor] = kf.localTimeMs
                volKfValues[kfCursor] = kf.volume
                kfCursor++
            }
        }
        return PackedAudioTracksJni(
            fds = IntArray(n) { valid[it].fd },
            lengths = LongArray(n) { valid[it].length },
            starts = LongArray(n) { valid[it].timelineStartUs },
            ends = LongArray(n) { valid[it].timelineEndUs },
            srcIns = LongArray(n) { valid[it].sourceInUs },
            vols = FloatArray(n) { valid[it].volume },
            muted = BooleanArray(n) { valid[it].muted },
            fadeIns = LongArray(n) { valid[it].fadeInUs },
            fadeOuts = LongArray(n) { valid[it].fadeOutUs },
            speeds = FloatArray(n) { valid[it].speed },
            kinds = IntArray(n) { valid[it].trackKind },
            eqBandsFlat = eqBandsFlat,
            voiceEffects = voiceEffects,
            noiseReductions = noiseReductions,
            autoDuckFlags = autoDuckFlags,
            duckAmounts = duckAmounts,
            volKfOffsets = volKfOffsets,
            volKfCounts = volKfCounts,
            volKfTimesMs = volKfTimesMs,
            volKfValues = volKfValues,
            itemIds = Array(n) { valid[it].itemId }
        )
    }

    fun configureAudioTracks(handle: Long, tracks: List<NativeAudioTrackSpec>): Boolean {
        val valid = NativeAudioTrackSpec.sanitizeTrackList(tracks)
        if (handle == 0L || !ensureLoaded()) return false
        val p = packAudioTracksForJni(valid)
        return try {
            nativeConfigureAudioTracks(
                handle,
                p.fds, p.lengths, p.starts, p.ends, p.srcIns, p.vols, p.muted,
                p.fadeIns, p.fadeOuts, p.speeds, p.kinds,
                p.eqBandsFlat, p.voiceEffects, p.noiseReductions, p.autoDuckFlags, p.duckAmounts,
                p.volKfOffsets, p.volKfCounts, p.volKfTimesMs, p.volKfValues, p.itemIds
            )
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Zero-teardown incremental audio parameter update (`H-1`): updates volume, mute, fades,
     * DSP settings, and volume keyframes in-place WITHOUT opening PFDs, recreating FFmpeg
     * decoders, or flushing the ring buffer. Returns `false` if full reconfigure is required.
     */
    fun updateAudioTrackParams(handle: Long, tracks: List<NativeAudioTrackSpec>): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        val normalized = tracks.asSequence()
            .filter { it.timelineEndUs > it.timelineStartUs }
            .map { it.normalized() }
            .toList()
        val p = packAudioTracksForJni(normalized)
        return try {
            nativeUpdateAudioTrackParams(
                handle,
                p.vols, p.muted, p.fadeIns, p.fadeOuts,
                p.eqBandsFlat, p.voiceEffects, p.noiseReductions, p.autoDuckFlags, p.duckAmounts,
                p.volKfOffsets, p.volKfCounts, p.volKfTimesMs, p.volKfValues, p.itemIds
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

    fun setAudioDuckGain(handle: Long, gain: Float) {
        if (handle == 0L || !ensureLoaded()) return
        val safeGain = if (gain.isFinite()) gain.coerceIn(0.0f, 1.0f) else 1.0f
        try { nativeSetAudioDuckGain(handle, safeGain) } catch (_: Throwable) {}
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

    /**
     * Stages a pre-rasterized ARGB_8888 overlay bitmap (Text, Caption, Sticker, or Static Image)
     * into C++ `NativeOverlayTextureCache` via `-ljnigraphics` (`AndroidBitmap_lockPixels`).
     * The actual `glTexImage2D`/`glTexSubImage2D` upload executes on `NativeRenderThread`.
     */
    fun uploadOverlayTexture(
        handle: Long,
        overlayId: String,
        contentHash: Long,
        bitmap: Bitmap
    ): Boolean {
        if (handle == 0L || overlayId.isBlank() || bitmap.isRecycled || !ensureLoaded()) return false
        return try {
            nativeUploadOverlayTexture(handle, overlayId, contentHash, bitmap)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Evicts any overlay GPU textures whose IDs are no longer present in the active timeline.
     */
    fun evictUnusedOverlayTextures(handle: Long, activeOverlayIds: Array<String>) {
        if (handle == 0L || !ensureLoaded()) return
        try {
            nativeEvictUnusedOverlayTextures(handle, activeOverlayIds)
        } catch (_: Throwable) {}
    }

    /**
     * Polls lightweight live preview/decoder/governor/export telemetry from C++ in a single JNI call (~2Hz).
     */
    fun getPerfMetrics(handle: Long = currentSessionHandle()): NativePerfMetrics {
        if (!ensureLoaded()) return NativePerfMetrics()
        val raw = try {
            nativeGetPerfMetricsJson(handle)
        } catch (_: Throwable) {
            null
        }
        return NativePerfMetrics.fromJson(raw)
    }

    /**
     * Queries the current `NativePerformanceGovernor` tier, dynamic preview cap, overlay bitmap
     * dimension cap, and cache budget from C++.
     */
    fun getPerformanceGovernorInfo(handle: Long): NativePerformanceGovernorInfo {
        if (handle == 0L || !ensureLoaded()) return NativePerformanceGovernorInfo()
        val raw = try {
            nativeGetPerformanceGovernorInfo(handle)
        } catch (_: Throwable) {
            null
        } ?: return NativePerformanceGovernorInfo()
        val parts = raw.split('|')
        if (parts.size < 6) return NativePerformanceGovernorInfo()
        return NativePerformanceGovernorInfo(
            tier = parts[0].ifBlank { "MID" },
            activePreviewCapPx = parts[1].toIntOrNull()?.coerceIn(480, 1080) ?: 720,
            maxOverlayBitmapDimPx = parts[2].toIntOrNull()?.coerceIn(512, 2048) ?: 1536,
            cacheBudgetMb = parts[3].toIntOrNull()?.coerceIn(32, 512) ?: 128,
            reducedBlurTaps = parts[4] == "1",
            stepDownCount = parts[5].toIntOrNull()?.coerceAtLeast(0) ?: 0
        )
    }

    // =========================================================================
    // Phase 4 Native C++ Offline Export Engine (Isolated Export Sessions)
    // =========================================================================

    fun createExportSession(): Long {
        if (!ensureLoaded()) return 0L
        return try { nativeCreateExportSession() } catch (_: Throwable) { 0L }
    }

    fun destroyExportSession(exportHandle: Long) {
        if (exportHandle == 0L || !ensureLoaded()) return
        try { nativeDestroyExportSession(exportHandle) } catch (_: Throwable) {}
    }

    fun exportApplySnapshot(exportHandle: Long, directBuffer: ByteBuffer, byteLength: Int): Boolean {
        if (exportHandle == 0L || !directBuffer.isDirect || byteLength <= 0 || !ensureLoaded()) return false
        return try { nativeExportApplySnapshot(exportHandle, directBuffer, byteLength) } catch (_: Throwable) { false }
    }

    fun exportRegisterMediaFd(exportHandle: Long, mediaKey: String, fd: Int, length: Long = -1L): Boolean {
        if (exportHandle == 0L || mediaKey.isBlank() || fd < 0 || !ensureLoaded()) return false
        return try { nativeExportRegisterMediaFd(exportHandle, mediaKey, fd, length) } catch (_: Throwable) { false }
    }

    fun exportConfigureAudioTracks(exportHandle: Long, tracks: List<NativeAudioTrackSpec>): Boolean {
        if (exportHandle == 0L || !ensureLoaded()) return false
        val valid = NativeAudioTrackSpec.sanitizeTrackList(tracks)
        val p = packAudioTracksForJni(valid)
        return try {
            nativeExportConfigureAudioTracks(
                exportHandle = exportHandle,
                fds = p.fds,
                lengths = p.lengths,
                timelineStartsUs = p.starts,
                timelineEndsUs = p.ends,
                sourceInsUs = p.srcIns,
                volumes = p.vols,
                mutedFlags = p.muted,
                fadeInsUs = p.fadeIns,
                fadeOutsUs = p.fadeOuts,
                speeds = p.speeds,
                trackKinds = p.kinds,
                eqBandsFlat = p.eqBandsFlat,
                voiceEffects = p.voiceEffects,
                noiseReductions = p.noiseReductions,
                autoDuckFlags = p.autoDuckFlags,
                duckAmounts = p.duckAmounts,
                volKfOffsets = p.volKfOffsets,
                volKfCounts = p.volKfCounts,
                volKfTimesMs = p.volKfTimesMs,
                volKfValues = p.volKfValues,
                itemIds = p.itemIds
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun exportUploadOverlayTexture(
        exportHandle: Long,
        overlayId: String,
        contentHash: Long,
        bitmap: Bitmap
    ): Boolean {
        if (exportHandle == 0L || overlayId.isBlank() || bitmap.isRecycled || !ensureLoaded()) return false
        return try {
            nativeExportUploadOverlayTexture(exportHandle, overlayId, contentHash, bitmap)
        } catch (_: Throwable) {
            false
        }
    }

    fun exportStart(
        exportHandle: Long,
        outputPath: String,
        width: Int,
        height: Int,
        displayWidth: Int,
        displayHeight: Int,
        fps: Int,
        videoCodecId: Int,
        videoBitrateBps: Int,
        audioBitrateBps: Int,
        retryPass: Int,
        encodeRotationDegrees: Int,
        preferredEncoderName: String,
        forceSoftwareDecode: Boolean,
        forceSoftwareEncode: Boolean,
        supportsVbr: Boolean,
        profile: Int,
        level: Int,
        thermalPaceDelayMs: Int,
        lowMemoryMode: Boolean,
        enableAudio: Boolean
    ): Boolean {
        if (exportHandle == 0L || outputPath.isBlank() || !ensureLoaded()) return false
        return try {
            nativeExportStart(
                exportHandle = exportHandle,
                outputPath = outputPath,
                width = width,
                height = height,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                fps = fps,
                videoCodecId = videoCodecId,
                videoBitrateBps = videoBitrateBps,
                audioBitrateBps = audioBitrateBps,
                retryPass = retryPass,
                encodeRotationDegrees = encodeRotationDegrees,
                preferredEncoderName = preferredEncoderName,
                forceSoftwareDecode = forceSoftwareDecode,
                forceSoftwareEncode = forceSoftwareEncode,
                supportsVbr = supportsVbr,
                profile = profile,
                level = level,
                thermalPaceDelayMs = thermalPaceDelayMs,
                lowMemoryMode = lowMemoryMode,
                enableAudio = enableAudio
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun exportPause(exportHandle: Long) {
        if (exportHandle == 0L || !ensureLoaded()) return
        try { nativeExportPause(exportHandle) } catch (_: Throwable) {}
    }

    fun exportResume(exportHandle: Long) {
        if (exportHandle == 0L || !ensureLoaded()) return
        try { nativeExportResume(exportHandle) } catch (_: Throwable) {}
    }

    fun exportCancel(exportHandle: Long) {
        if (exportHandle == 0L || !ensureLoaded()) return
        try { nativeExportCancel(exportHandle) } catch (_: Throwable) {}
    }

    fun exportSetThermalPaceDelayMs(exportHandle: Long, delayMs: Int) {
        if (exportHandle == 0L || !ensureLoaded()) return
        try { nativeExportSetThermalPaceDelayMs(exportHandle, delayMs.coerceIn(0, 100)) } catch (_: Throwable) {}
    }

    fun exportTrimMemory(exportHandle: Long, level: Int) {
        if (exportHandle == 0L || !ensureLoaded()) return
        try { nativeExportTrimMemory(exportHandle, level.coerceIn(0, 2)) } catch (_: Throwable) {}
    }

    fun exportPollProgress(exportHandle: Long, includeStatusDetail: Boolean = false): NativeExportProgressState {
        if (exportHandle == 0L || !ensureLoaded()) return NativeExportProgressState()
        val longs = LongArray(7)
        val floats = FloatArray(1)
        val ok = try {
            nativeExportPollProgress(exportHandle, longs, floats)
        } catch (_: Throwable) {
            false
        }
        if (!ok) return NativeExportProgressState()

        var encoderName = ""
        var encoderIsHw = true
        var errMsg = ""
        val stateCode = longs[0].toInt()
        if (includeStatusDetail ||
            stateCode == NativeExportProgressState.STATE_FAILED ||
            stateCode == NativeExportProgressState.STATE_COMPLETED
        ) {
            val detail = try { nativeExportGetStatusDetail(exportHandle) } catch (_: Throwable) { null }
            if (detail != null) {
                val firstSep = detail.indexOf('|')
                val secondSep = if (firstSep >= 0) detail.indexOf('|', firstSep + 1) else -1
                if (firstSep >= 0 && secondSep > firstSep) {
                    encoderName = detail.substring(0, firstSep)
                    encoderIsHw = detail.substring(firstSep + 1, secondSep) == "1"
                    errMsg = detail.substring(secondSep + 1)
                }
            }
        }

        return NativeExportProgressState(
            state = stateCode,
            progress = floats[0].coerceIn(0f, 1f),
            renderedFrames = longs[1],
            totalFrames = longs[2],
            etaMs = longs[3],
            errorCode = longs[4].toInt(),
            encodedVideoPackets = longs[5],
            encodedAudioPackets = longs[6],
            activeEncoderName = encoderName,
            activeEncoderIsHardware = encoderIsHw,
            errorMessage = errMsg
        )
    }

    /**
     * Runs a self-contained 1.0s synthetic 720p@30fps native C++ export smoke test writing a
     * playable MP4 with H.264 video + 440Hz AAC audio to [outputPath].
     */
    fun runExportSmokeTest(outputPath: String): String {
        if (outputPath.isBlank() || !ensureLoaded()) {
            return "FAIL: native library unavailable"
        }
        return try {
            nativeRunExportSmokeTest(outputPath) ?: "FAIL: empty smoke test summary"
        } catch (t: Throwable) {
            "FAIL: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    // =========================================================================
    // Wave 3: C++ FFmpeg Thumbnail & Frame Extractor (-ljnigraphics)
    // =========================================================================

    private const val MAX_STRIP_THUMB_EDGE_PX = 384
    private const val MAX_SINGLE_FRAME_EDGE_PX = 1080
    private val stripCancelTokenSeq = java.util.concurrent.atomic.AtomicLong(1L)

    // Tiny bounded cache of display aspect ratios (path -> Pair(dispW, dispH)) to avoid redundant probes per tile
    private val thumbDimCacheLock = Any()
    private val thumbDimCache = object : LinkedHashMap<String, Pair<Int, Int>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Int, Int>>?): Boolean = size > 64
    }

    fun nextThumbnailStripCancelToken(): Long = stripCancelTokenSeq.getAndIncrement()

    fun cancelThumbnailStrip(cancelToken: Long) {
        if (cancelToken == 0L || !ensureLoaded()) return
        try { nativeCancelThumbnailStrip(cancelToken) } catch (_: Throwable) {}
    }

    /**
     * Computes aspect-ratio-preserving bounded thumbnail dimensions clamped to `[16..maxEdgePx]`.
     */
    fun computeBoundedThumbSize(
        displayWidth: Int,
        displayHeight: Int,
        maxEdgePx: Int = MAX_STRIP_THUMB_EDGE_PX
    ): Pair<Int, Int> {
        val safeMax = maxEdgePx.coerceIn(16, MAX_SINGLE_FRAME_EDGE_PX)
        if (displayWidth <= 0 || displayHeight <= 0) return safeMax to safeMax
        val longSide = maxOf(displayWidth, displayHeight)
        val scale = if (longSide > safeMax) safeMax.toFloat() / longSide.toFloat() else 1.0f
        val w = (displayWidth * scale).toInt().coerceIn(2, safeMax)
        val h = (displayHeight * scale).toInt().coerceIn(2, safeMax)
        return w to h
    }

    private fun normalizeThumbConfig(preferredConfig: Bitmap.Config): Bitmap.Config =
        if (preferredConfig == Bitmap.Config.RGB_565 || preferredConfig == Bitmap.Config.ARGB_8888) {
            preferredConfig
        } else {
            Bitmap.Config.RGB_565
        }

    private fun resolveThumbDimensionsForPath(path: String, maxEdgePx: Int): Pair<Int, Int> {
        val cached = synchronized(thumbDimCacheLock) { thumbDimCache[path] }
        if (cached != null) {
            return computeBoundedThumbSize(cached.first, cached.second, maxEdgePx)
        }
        val meta = probeMediaMetadataFromPath(path)
        if (meta != null && meta.displayWidth > 0 && meta.displayHeight > 0) {
            synchronized(thumbDimCacheLock) {
                thumbDimCache[path] = meta.displayWidth to meta.displayHeight
            }
            return computeBoundedThumbSize(meta.displayWidth, meta.displayHeight, maxEdgePx)
        }
        val safe = maxEdgePx.coerceIn(16, MAX_SINGLE_FRAME_EDGE_PX)
        return safe to safe
    }

    private fun resolveThumbDimensionsForFd(
        cacheKey: String,
        fd: Int,
        length: Long,
        maxEdgePx: Int
    ): Pair<Int, Int> {
        val cached = synchronized(thumbDimCacheLock) { thumbDimCache[cacheKey] }
        if (cached != null) {
            return computeBoundedThumbSize(cached.first, cached.second, maxEdgePx)
        }
        val meta = probeMediaMetadata(fd, length)
        if (meta != null && meta.displayWidth > 0 && meta.displayHeight > 0) {
            synchronized(thumbDimCacheLock) {
                thumbDimCache[cacheKey] = meta.displayWidth to meta.displayHeight
            }
            return computeBoundedThumbSize(meta.displayWidth, meta.displayHeight, maxEdgePx)
        }
        val safe = maxEdgePx.coerceIn(16, MAX_SINGLE_FRAME_EDGE_PX)
        return safe to safe
    }

    /**
     * Extracts a single video frame at [timeUs] directly into the caller-provided [targetBitmap]
     * (`ARGB_8888` or `RGB_565`) via C++ FFmpeg + `libswscale` + `-ljnigraphics`.
     */
    fun extractFrameToBitmap(
        filePath: String,
        timeUs: Long,
        targetBitmap: Bitmap,
        fastKeyframe: Boolean = true
    ): Boolean {
        if (filePath.isBlank() || targetBitmap.isRecycled || !ensureLoaded()) return false
        return try {
            nativeExtractFrameToBitmapFromPath(
                filePath,
                timeUs.coerceAtLeast(0L),
                fastKeyframe,
                targetBitmap
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun extractFrameToBitmapFromFd(
        fd: Int,
        length: Long,
        timeUs: Long,
        targetBitmap: Bitmap,
        fastKeyframe: Boolean = true
    ): Boolean {
        if (fd < 0 || targetBitmap.isRecycled || !ensureLoaded()) return false
        return try {
            nativeExtractFrameToBitmapFromFd(
                fd,
                length,
                timeUs.coerceAtLeast(0L),
                fastKeyframe,
                targetBitmap
            )
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Allocates an aspect-preserving bounded `Bitmap` (`<= 1080px`) and extracts a single frame
     * via C++ FFmpeg. Automatically recycles the bitmap on failure.
     */
    fun extractScaledThumbnailBitmap(
        filePath: String,
        timeUs: Long,
        maxEdgePx: Int = MAX_STRIP_THUMB_EDGE_PX,
        fastKeyframe: Boolean = true,
        preferredConfig: Bitmap.Config = Bitmap.Config.RGB_565
    ): Bitmap? {
        if (filePath.isBlank() || !ensureLoaded()) return null
        val boundedEdge = maxEdgePx.coerceIn(32, MAX_SINGLE_FRAME_EDGE_PX)
        val (w, h) = resolveThumbDimensionsForPath(filePath, boundedEdge)
        val safeConfig = normalizeThumbConfig(preferredConfig)
        val bmp = try {
            Bitmap.createBitmap(w, h, safeConfig)
        } catch (_: Throwable) {
            return null
        }
        val ok = extractFrameToBitmap(filePath, timeUs, bmp, fastKeyframe)
        if (!ok) {
            try { bmp.recycle() } catch (_: Throwable) {}
            return null
        }
        return bmp
    }

    /**
     * Opens ONE read-only [ParcelFileDescriptor] for [uri] (`content://`, `file://`, or local path),
     * probes dimensions and extracts a bounded frame via C++ FFmpeg, then closes the PFD cleanly.
     */
    fun extractScaledThumbnailBitmapFromUri(
        context: Context,
        uri: Uri,
        timeUs: Long = 0L,
        maxEdgePx: Int = MAX_STRIP_THUMB_EDGE_PX,
        fastKeyframe: Boolean = true,
        preferredConfig: Bitmap.Config = Bitmap.Config.RGB_565
    ): Bitmap? {
        if (!ensureLoaded()) return null
        var pfd: ParcelFileDescriptor? = null
        var bmp: Bitmap? = null
        return try {
            pfd = openUriReadOnlyPfd(context, uri) ?: return null
            val boundedEdge = maxEdgePx.coerceIn(32, MAX_SINGLE_FRAME_EDGE_PX)
            val (w, h) = resolveThumbDimensionsForFd(uri.toString(), pfd.fd, pfd.statSize, boundedEdge)
            val safeConfig = normalizeThumbConfig(preferredConfig)
            bmp = Bitmap.createBitmap(w, h, safeConfig)
            val ok = extractFrameToBitmapFromFd(pfd.fd, pfd.statSize, timeUs, bmp, fastKeyframe)
            if (!ok) {
                try { bmp.recycle() } catch (_: Throwable) {}
                null
            } else {
                bmp.also { bmp = null }
            }
        } catch (_: Throwable) {
            try { bmp?.recycle() } catch (_: Throwable) {}
            null
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Opens the FFmpeg demuxer & decoder ONCE for [filePath] and extracts frames for every
     * timestamp in [timestampsUs] directly into [targetBitmaps]. Returns extracted frame count.
     */
    fun extractThumbnailStrip(
        filePath: String,
        timestampsUs: LongArray,
        targetBitmaps: Array<Bitmap>,
        fastKeyframe: Boolean = true,
        cancelToken: Long = 0L
    ): Int {
        if (filePath.isBlank() || timestampsUs.isEmpty() || targetBitmaps.isEmpty() || !ensureLoaded()) {
            return 0
        }
        return try {
            nativeExtractThumbnailStripFromPath(
                filePath,
                timestampsUs,
                fastKeyframe,
                cancelToken,
                targetBitmaps
            )
        } catch (_: Throwable) {
            0
        }
    }

    fun extractThumbnailStripFromFd(
        fd: Int,
        length: Long,
        timestampsUs: LongArray,
        targetBitmaps: Array<Bitmap>,
        fastKeyframe: Boolean = true,
        cancelToken: Long = 0L
    ): Int {
        if (fd < 0 || timestampsUs.isEmpty() || targetBitmaps.isEmpty() || !ensureLoaded()) {
            return 0
        }
        return try {
            nativeExtractThumbnailStripFromFd(
                fd,
                length,
                timestampsUs,
                fastKeyframe,
                cancelToken,
                targetBitmaps
            )
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * Convenience batch strip extractor: allocates bounded (`<= 384px`) `Bitmap`s for [timestampsUs],
     * extracts them in a single C++ FFmpeg demuxer/decoder session, and recycles any unpopulated slots.
     */
    fun extractScaledThumbnailStrip(
        filePath: String,
        timestampsUs: LongArray,
        maxEdgePx: Int = MAX_STRIP_THUMB_EDGE_PX,
        fastKeyframe: Boolean = true,
        preferredConfig: Bitmap.Config = Bitmap.Config.RGB_565,
        cancelToken: Long = 0L
    ): List<Bitmap?> {
        if (filePath.isBlank() || timestampsUs.isEmpty() || !ensureLoaded()) return emptyList()
        val boundedEdge = maxEdgePx.coerceIn(32, MAX_STRIP_THUMB_EDGE_PX)
        val (w, h) = resolveThumbDimensionsForPath(filePath, boundedEdge)
        return allocateAndExtractStrip(w, h, timestampsUs.size, preferredConfig) { arr ->
            extractThumbnailStrip(filePath, timestampsUs, arr, fastKeyframe, cancelToken)
        }
    }

    /**
     * Opens ONE read-only [ParcelFileDescriptor] for [uri], allocates bounded (`<= 384px`) `Bitmap`s,
     * extracts all [timestampsUs] in a single C++ FFmpeg session, and closes the PFD cleanly.
     */
    fun extractScaledThumbnailStripFromUri(
        context: Context,
        uri: Uri,
        timestampsUs: LongArray,
        maxEdgePx: Int = MAX_STRIP_THUMB_EDGE_PX,
        fastKeyframe: Boolean = true,
        preferredConfig: Bitmap.Config = Bitmap.Config.RGB_565,
        cancelToken: Long = 0L
    ): List<Bitmap?> {
        if (timestampsUs.isEmpty() || !ensureLoaded()) return emptyList()
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = openUriReadOnlyPfd(context, uri) ?: return emptyList()
            val boundedEdge = maxEdgePx.coerceIn(32, MAX_STRIP_THUMB_EDGE_PX)
            val (w, h) = resolveThumbDimensionsForFd(uri.toString(), pfd.fd, pfd.statSize, boundedEdge)
            allocateAndExtractStrip(w, h, timestampsUs.size, preferredConfig) { arr ->
                extractThumbnailStripFromFd(pfd.fd, pfd.statSize, timestampsUs, arr, fastKeyframe, cancelToken)
            }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    private inline fun allocateAndExtractStrip(
        w: Int,
        h: Int,
        count: Int,
        preferredConfig: Bitmap.Config,
        extractor: (Array<Bitmap>) -> Int
    ): List<Bitmap?> {
        val safeConfig = normalizeThumbConfig(preferredConfig)
        val bitmaps = ArrayList<Bitmap>(count)
        try {
            for (i in 0 until count) {
                bitmaps.add(Bitmap.createBitmap(w, h, safeConfig))
            }
        } catch (_: Throwable) {
            for (b in bitmaps) {
                try { b.recycle() } catch (_: Throwable) {}
            }
            return emptyList()
        }
        val arr = bitmaps.toTypedArray()
        val extractedCount = extractor(arr)
        if (extractedCount <= 0) {
            for (b in arr) {
                try { b.recycle() } catch (_: Throwable) {}
            }
            return emptyList()
        }
        return List(arr.size) { idx ->
            if (idx < extractedCount) {
                arr[idx]
            } else {
                try { arr[idx].recycle() } catch (_: Throwable) {}
                null
            }
        }
    }

    // =========================================================================
    // Wave 3: C++ FFmpeg Lossless Trimmed MP4 Remux & Video-to-Audio Extraction
    // =========================================================================

    fun remuxTrimmedMp4FromFd(
        fd: Int,
        length: Long,
        outputPath: String,
        startUs: Long,
        endUs: Long,
        orientationHint: Int = 0,
        includeAudio: Boolean = true
    ): NativeRemuxResult {
        if (fd < 0 || outputPath.isBlank() || !ensureLoaded()) return NativeRemuxResult()
        val outMetrics = LongArray(5)
        val ok = try {
            nativeRemuxTrimmedMp4FromFd(
                fd = fd,
                length = length,
                outputPath = outputPath,
                startUs = startUs.coerceAtLeast(0L),
                endUs = endUs.coerceAtLeast(startUs.coerceAtLeast(0L)),
                orientationHint = orientationHint,
                includeAudio = includeAudio,
                outMetrics = outMetrics
            )
        } catch (_: Throwable) {
            false
        }
        return NativeRemuxResult(
            success = ok,
            syncOffsetUs = outMetrics[0],
            muxedDurationUs = outMetrics[1],
            videoPacketsWritten = outMetrics[2],
            audioPacketsWritten = outMetrics[3],
            streamCopied = outMetrics[4] != 0L
        )
    }

    fun remuxTrimmedMp4FromPath(
        inputPath: String,
        outputPath: String,
        startUs: Long,
        endUs: Long,
        orientationHint: Int = 0,
        includeAudio: Boolean = true
    ): NativeRemuxResult {
        if (inputPath.isBlank() || outputPath.isBlank() || !ensureLoaded()) return NativeRemuxResult()
        val outMetrics = LongArray(5)
        val ok = try {
            nativeRemuxTrimmedMp4FromPath(
                inputPath = inputPath,
                outputPath = outputPath,
                startUs = startUs.coerceAtLeast(0L),
                endUs = endUs.coerceAtLeast(startUs.coerceAtLeast(0L)),
                orientationHint = orientationHint,
                includeAudio = includeAudio,
                outMetrics = outMetrics
            )
        } catch (_: Throwable) {
            false
        }
        return NativeRemuxResult(
            success = ok,
            syncOffsetUs = outMetrics[0],
            muxedDurationUs = outMetrics[1],
            videoPacketsWritten = outMetrics[2],
            audioPacketsWritten = outMetrics[3],
            streamCopied = outMetrics[4] != 0L
        )
    }

    /**
     * Opens a read-only PFD for [uri], invokes C++ FFmpeg lossless trimmed MP4 remux (C++ `::dup()`s
     * the FD synchronously), and closes the PFD in `finally` with zero FD leaks.
     */
    fun remuxTrimmedMp4FromUri(
        context: Context,
        uri: Uri,
        outputPath: String,
        startUs: Long,
        endUs: Long,
        orientationHint: Int = 0,
        includeAudio: Boolean = true
    ): NativeRemuxResult {
        if (outputPath.isBlank() || !ensureLoaded()) return NativeRemuxResult()
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = openUriReadOnlyPfd(context, uri) ?: return NativeRemuxResult()
            remuxTrimmedMp4FromFd(
                fd = pfd.fd,
                length = pfd.statSize,
                outputPath = outputPath,
                startUs = startUs,
                endUs = endUs,
                orientationHint = orientationHint,
                includeAudio = includeAudio
            )
        } catch (_: Throwable) {
            NativeRemuxResult()
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    fun extractAudioStreamFromFd(
        fd: Int,
        length: Long,
        outputPath: String
    ): NativeRemuxResult {
        if (fd < 0 || outputPath.isBlank() || !ensureLoaded()) return NativeRemuxResult()
        val outMetrics = LongArray(5)
        val ok = try {
            nativeExtractAudioStreamFromFd(fd, length, outputPath, outMetrics)
        } catch (_: Throwable) {
            false
        }
        return NativeRemuxResult(
            success = ok,
            syncOffsetUs = outMetrics[0],
            muxedDurationUs = outMetrics[1],
            videoPacketsWritten = outMetrics[2],
            audioPacketsWritten = outMetrics[3],
            streamCopied = outMetrics[4] != 0L
        )
    }

    fun extractAudioStreamFromPath(
        inputPath: String,
        outputPath: String
    ): NativeRemuxResult {
        if (inputPath.isBlank() || outputPath.isBlank() || !ensureLoaded()) return NativeRemuxResult()
        val outMetrics = LongArray(5)
        val ok = try {
            nativeExtractAudioStreamFromPath(inputPath, outputPath, outMetrics)
        } catch (_: Throwable) {
            false
        }
        return NativeRemuxResult(
            success = ok,
            syncOffsetUs = outMetrics[0],
            muxedDurationUs = outMetrics[1],
            videoPacketsWritten = outMetrics[2],
            audioPacketsWritten = outMetrics[3],
            streamCopied = outMetrics[4] != 0L
        )
    }

    /**
     * Extracts ONLY the audio track from [uri] directly into a lightweight `.m4a` at [outputPath]
     * via FFmpeg lossless stream copy (or fast AAC transcode for Opus/Vorbis/PCM), closing the PFD
     * in `finally` with zero FD leaks and zero full-video cache duplication.
     */
    fun extractAudioStreamFromUri(
        context: Context,
        uri: Uri,
        outputPath: String
    ): NativeRemuxResult {
        if (outputPath.isBlank() || !ensureLoaded()) return NativeRemuxResult()
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = openUriReadOnlyPfd(context, uri) ?: return NativeRemuxResult()
            extractAudioStreamFromFd(pfd.fd, pfd.statSize, outputPath)
        } catch (_: Throwable) {
            NativeRemuxResult()
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    // =========================================================================
    // Feature Batch 4: C++20 Chunked Offline Reverse Video Clip Engine
    // =========================================================================

    fun validateReverseVideoArgs(
        inputFd: Int,
        outputPath: String,
        trimInUs: Long,
        trimOutUs: Long
    ): NativeReverseVideoResult? {
        if (inputFd < 0) {
            return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_INVALID_ARGS,
                errorMessage = "Invalid input file descriptor"
            )
        }
        if (outputPath.isBlank()) {
            return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_INVALID_ARGS,
                errorMessage = "Output path cannot be blank"
            )
        }
        if (trimInUs < 0L) {
            return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_INVALID_ARGS,
                errorMessage = "trimInUs cannot be negative"
            )
        }
        if (trimOutUs > 0L && trimOutUs <= trimInUs) {
            return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_INVALID_ARGS,
                errorMessage = "trimOutUs must be greater than trimInUs"
            )
        }
        return null
    }

    fun computeRequiredReverseStorageBytes(sourceFileBytes: Long): Long {
        val safeSource = sourceFileBytes.coerceAtLeast(0L)
        val estimated = (safeSource.toDouble() * 1.35).roundToLong() + (32L * 1024L * 1024L)
        return maxOf(64L * 1024L * 1024L, estimated)
    }

    fun allocateReverseCancelToken(): Long {
        if (!ensureLoaded()) return 0L
        return try { nativeAllocateReverseCancelToken() } catch (_: Throwable) { 0L }
    }

    fun cancelReverseVideo(cancelTokenId: Long) {
        if (cancelTokenId <= 0L || !ensureLoaded()) return
        try { nativeCancelReverseVideo(cancelTokenId) } catch (_: Throwable) {}
    }

    fun reverseVideoClip(
        inputFd: Int,
        outputPath: String,
        trimInUs: Long = 0L,
        trimOutUs: Long = 0L,
        cancelTokenId: Long = 0L,
        progressCallback: NativeReverseProgressCallback? = null,
        inputLength: Long = -1L
    ): NativeReverseVideoResult {
        validateReverseVideoArgs(inputFd, outputPath, trimInUs, trimOutUs)?.let { return it }
        if (!ensureLoaded()) {
            return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_OPEN_FAILED,
                errorMessage = "Native video engine unavailable"
            )
        }
        return try {
            nativeReverseVideoClip(
                inputFd = inputFd,
                inputLength = inputLength,
                outputPath = outputPath,
                trimInUs = trimInUs,
                trimOutUs = trimOutUs,
                cancelTokenId = cancelTokenId,
                progressCallback = progressCallback
            ) ?: NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_ENCODE_FAILED,
                errorMessage = "Reverse video returned null result"
            )
        } catch (t: Throwable) {
            NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_ENCODE_FAILED,
                errorMessage = t.message ?: "Reverse video failed"
            )
        }
    }

    fun reverseVideoClipFromPathOrUri(
        context: Context,
        pathOrUri: String,
        outputPath: String,
        trimInUs: Long = 0L,
        trimOutUs: Long = 0L,
        cancelTokenId: Long = 0L,
        progressCallback: NativeReverseProgressCallback? = null
    ): NativeReverseVideoResult {
        if (pathOrUri.isBlank() || outputPath.isBlank()) {
            return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_INVALID_ARGS,
                errorMessage = "Source media or output path is blank"
            )
        }
        if (!ensureLoaded()) {
            return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_OPEN_FAILED,
                errorMessage = "Native video engine unavailable"
            )
        }
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = when {
                pathOrUri.startsWith("content://") -> openUriReadOnlyPfd(context, Uri.parse(pathOrUri))
                pathOrUri.startsWith("file://") -> {
                    val path = Uri.parse(pathOrUri).path
                    if (path.isNullOrBlank()) null else ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
                }
                else -> ParcelFileDescriptor.open(File(pathOrUri), ParcelFileDescriptor.MODE_READ_ONLY)
            } ?: return NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_OPEN_FAILED,
                errorMessage = "Could not open source video"
            )
            reverseVideoClip(
                inputFd = pfd.fd,
                outputPath = outputPath,
                trimInUs = trimInUs,
                trimOutUs = trimOutUs,
                cancelTokenId = cancelTokenId,
                progressCallback = progressCallback,
                inputLength = pfd.statSize
            )
        } catch (t: Throwable) {
            NativeReverseVideoResult(
                success = false,
                errorCode = NativeReverseVideoResult.ERR_ENCODE_FAILED,
                errorMessage = t.message ?: "Reverse video failed"
            )
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    // =========================================================================
    // Consolidated JNI Native Method Declarations (ONLY place in Kotlin codebase)
    // =========================================================================

    private external fun nativeCreateSession(): Long
    private external fun nativeDestroySession(handle: Long)
    private external fun nativeSuspendForExport(handle: Long)
    private external fun nativeResumeAfterExport(handle: Long)
    private external fun nativeSuspendForBackground(handle: Long)
    private external fun nativeResumeFromBackground(handle: Long)
    private external fun nativeTrimMemory(handle: Long, level: Int)
    private external fun nativeSetSafeMode(enabled: Boolean)
    private external fun nativeIsSafeMode(): Boolean
    private external fun nativeSyncLearnedQuirks(
        disableOperatingRateKey: Boolean,
        preferSoftwareMainDecode: Boolean,
        preferSoftwarePipDecode: Boolean,
        maxSafeExportHeight: Int
    )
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
        trackKinds: IntArray,
        eqBandsFlat: FloatArray,
        voiceEffects: IntArray,
        noiseReductions: FloatArray,
        autoDuckFlags: BooleanArray,
        duckAmounts: FloatArray,
        volKfOffsets: IntArray,
        volKfCounts: IntArray,
        volKfTimesMs: LongArray,
        volKfValues: FloatArray,
        itemIds: Array<String>
    ): Boolean
    private external fun nativeUpdateAudioTrackParams(
        handle: Long,
        volumes: FloatArray,
        mutedFlags: BooleanArray,
        fadeInsUs: LongArray,
        fadeOutsUs: LongArray,
        eqBandsFlat: FloatArray,
        voiceEffects: IntArray,
        noiseReductions: FloatArray,
        autoDuckFlags: BooleanArray,
        duckAmounts: FloatArray,
        volKfOffsets: IntArray,
        volKfCounts: IntArray,
        volKfTimesMs: LongArray,
        volKfValues: FloatArray,
        itemIds: Array<String>
    ): Boolean
    private external fun nativePlay(handle: Long): Boolean
    private external fun nativePause(handle: Long)
    private external fun nativeSeekTo(handle: Long, timelineUs: Long)
    private external fun nativeSetScrubbing(handle: Long, isScrubbing: Boolean)
    private external fun nativeSetPlaybackRate(handle: Long, rate: Float)
    private external fun nativeSetAudioDuckGain(handle: Long, gain: Float)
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
    private external fun nativeUploadOverlayTexture(
        handle: Long,
        overlayId: String,
        contentHash: Long,
        bitmap: Bitmap
    ): Boolean
    private external fun nativeEvictUnusedOverlayTextures(
        handle: Long,
        activeOverlayIds: Array<String>
    )
    private external fun nativeGetPerformanceGovernorInfo(handle: Long): String?
    private external fun nativeGetPerfMetricsJson(handle: Long): String?

    private external fun nativeCreateExportSession(): Long
    private external fun nativeDestroyExportSession(exportHandle: Long)
    private external fun nativeExportApplySnapshot(
        exportHandle: Long,
        directByteBuffer: ByteBuffer,
        byteLength: Int
    ): Boolean
    private external fun nativeExportRegisterMediaFd(
        exportHandle: Long,
        mediaKey: String,
        fd: Int,
        length: Long
    ): Boolean
    private external fun nativeExportConfigureAudioTracks(
        exportHandle: Long,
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
        trackKinds: IntArray,
        eqBandsFlat: FloatArray,
        voiceEffects: IntArray,
        noiseReductions: FloatArray,
        autoDuckFlags: BooleanArray,
        duckAmounts: FloatArray,
        volKfOffsets: IntArray,
        volKfCounts: IntArray,
        volKfTimesMs: LongArray,
        volKfValues: FloatArray,
        itemIds: Array<String>
    ): Boolean
    private external fun nativeExportUploadOverlayTexture(
        exportHandle: Long,
        overlayId: String,
        contentHash: Long,
        bitmap: Bitmap
    ): Boolean
    private external fun nativeExportStart(
        exportHandle: Long,
        outputPath: String,
        width: Int,
        height: Int,
        displayWidth: Int,
        displayHeight: Int,
        fps: Int,
        videoCodecId: Int,
        videoBitrateBps: Int,
        audioBitrateBps: Int,
        retryPass: Int,
        encodeRotationDegrees: Int,
        preferredEncoderName: String,
        forceSoftwareDecode: Boolean,
        forceSoftwareEncode: Boolean,
        supportsVbr: Boolean,
        profile: Int,
        level: Int,
        thermalPaceDelayMs: Int,
        lowMemoryMode: Boolean,
        enableAudio: Boolean
    ): Boolean
    private external fun nativeExportPause(exportHandle: Long)
    private external fun nativeExportResume(exportHandle: Long)
    private external fun nativeExportCancel(exportHandle: Long)
    private external fun nativeExportSetThermalPaceDelayMs(exportHandle: Long, delayMs: Int)
    private external fun nativeExportTrimMemory(exportHandle: Long, level: Int)
    private external fun nativeExportPollProgress(
        exportHandle: Long,
        outLongs: LongArray,
        outFloats: FloatArray
    ): Boolean
    private external fun nativeExportGetStatusDetail(exportHandle: Long): String?
    private external fun nativeRunExportSmokeTest(outputPath: String): String?

    private external fun nativeExtractFrameToBitmapFromPath(
        filePath: String,
        timeUs: Long,
        fastKeyframe: Boolean,
        targetBitmap: Bitmap
    ): Boolean
    private external fun nativeExtractFrameToBitmapFromFd(
        fd: Int,
        length: Long,
        timeUs: Long,
        fastKeyframe: Boolean,
        targetBitmap: Bitmap
    ): Boolean
    private external fun nativeExtractThumbnailStripFromPath(
        filePath: String,
        timestampsUs: LongArray,
        fastKeyframe: Boolean,
        cancelToken: Long,
        targetBitmaps: Array<Bitmap>
    ): Int
    private external fun nativeExtractThumbnailStripFromFd(
        fd: Int,
        length: Long,
        timestampsUs: LongArray,
        fastKeyframe: Boolean,
        cancelToken: Long,
        targetBitmaps: Array<Bitmap>
    ): Int
    private external fun nativeCancelThumbnailStrip(cancelToken: Long)

    private external fun nativeRemuxTrimmedMp4FromFd(
        fd: Int,
        length: Long,
        outputPath: String,
        startUs: Long,
        endUs: Long,
        orientationHint: Int,
        includeAudio: Boolean,
        outMetrics: LongArray
    ): Boolean
    private external fun nativeRemuxTrimmedMp4FromPath(
        inputPath: String,
        outputPath: String,
        startUs: Long,
        endUs: Long,
        orientationHint: Int,
        includeAudio: Boolean,
        outMetrics: LongArray
    ): Boolean
    private external fun nativeExtractAudioStreamFromFd(
        fd: Int,
        length: Long,
        outputPath: String,
        outMetrics: LongArray
    ): Boolean
    private external fun nativeExtractAudioStreamFromPath(
        inputPath: String,
        outputPath: String,
        outMetrics: LongArray
    ): Boolean

    private external fun nativeAllocateReverseCancelToken(): Long
    private external fun nativeCancelReverseVideo(cancelTokenId: Long)
    private external fun nativeReverseVideoClip(
        inputFd: Int,
        inputLength: Long,
        outputPath: String,
        trimInUs: Long,
        trimOutUs: Long,
        cancelTokenId: Long,
        progressCallback: NativeReverseProgressCallback?
    ): NativeReverseVideoResult?
}
