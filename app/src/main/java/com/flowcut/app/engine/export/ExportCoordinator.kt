package com.flowcut.app.engine.export

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.ExportEngine
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.OverlayTextureCache
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.nativeengine.NativeEngineConfig
import com.flowcut.app.engine.nativeengine.NativeExportEngine
import com.flowcut.app.engine.nativeengine.NativePreviewController
import com.flowcut.app.engine.perf.CodecStallException
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.SessionGuard
import com.flowcut.app.shared.ExportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private fun buildLegacySpec(width: Int, height: Int, fps: Int): OutputSpec {
    var a = width.coerceAtLeast(1)
    var b = height.coerceAtLeast(1)
    while (b != 0) {
        val t = b
        b = a % b
        a = t
    }
    val g = a
    val wSafe = width.coerceAtLeast(1)
    val hSafe = height.coerceAtLeast(1)
    return OutputSpec(Aspect(wSafe / g, hSafe / g), minOf(wSafe, hSafe), fps, Quality.HIGH, OutCodec.AVC)
}

data class ExportRequest(
    val snapshot: TimelineSnapshot,
    val spec: OutputSpec,
    val explicitBitrateBps: Int? = null,
    val renderState: ExportRenderState = ExportRenderState.captureFromRenderStateStore()
) {
    val width: Int get() = spec.size().w
    val height: Int get() = spec.size().h
    val fps: Int get() = spec.fps
    val bitrateBps: Int get() = explicitBitrateBps ?: BitrateTable.videoBps(width, height, fps, spec.quality, spec.codec)

    // Backward-compatible constructor for existing callers
    constructor(
        snapshot: TimelineSnapshot,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int
    ) : this(
        snapshot = snapshot,
        spec = buildLegacySpec(width, height, fps),
        explicitBitrateBps = bitrateBps
    )
}

object ExportCoordinator {

    private val _state = MutableStateFlow<ExportState>(ExportState.Ready)
    val state: StateFlow<ExportState> = _state.asStateFlow()

    private val _progressSnapshot = MutableStateFlow<ExportProgressSnapshot?>(null)
    val progressSnapshot: StateFlow<ExportProgressSnapshot?> = _progressSnapshot.asStateFlow()

    @Volatile
    var exportedUri: Uri? = null
        private set

    @Volatile
    var errorMessage: String? = null
        private set

    @Volatile
    var lastCompletedSpec: OutputSpec? = null
        private set

    @Volatile
    var lastVerification: ExportVerificationResult? = null
        private set

    @Volatile
    var fallbackNotice: String? = null
        private set

    @Volatile
    private var isCancelRequested = false

    private val isPauseRequested = AtomicBoolean(false)
    private val isExportInProgress = AtomicBoolean(false)
    private val pendingRequest = AtomicReference<ExportRequest?>()
    private val queuedRestart = AtomicReference<Pair<Context, ExportRequest>?>()
    private val activeEngine = AtomicReference<ExportEngine?>()
    private val activeNativeEngine = AtomicReference<NativeExportEngine?>()
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isRunning(): Boolean = isExportInProgress.get()

    fun takePendingRequest(): ExportRequest? = pendingRequest.getAndSet(null)

    fun start(context: Context, rawRequest: ExportRequest) {
        val matrix = DeviceCapabilityStore.getOrInitialize(context)
        val clampedShortSide = ExportCapabilityResolver.clampExportResolution(rawRequest.spec.shortSide, matrix)
        val safeSpec = if (rawRequest.spec.shortSide != clampedShortSide) {
            rawRequest.spec.copy(shortSide = clampedShortSide)
        } else {
            rawRequest.spec
        }
        val request = if (safeSpec === rawRequest.spec) {
            rawRequest
        } else {
            rawRequest.copy(spec = safeSpec)
        }

        if (!isExportInProgress.compareAndSet(false, true)) {
            if (isCancelRequested) {
                // Previous export is still winding down after cancel; queue the user's retry so it starts immediately after cleanup.
                queuedRestart.set(context.applicationContext to request)
                _progressSnapshot.value = ExportProgressSnapshot(progress = 0f, phase = ExportPhase.PREPARING)
                _state.value = ExportState.Exporting(0f)
                Log.i("EXPORT", "Previous export is still cancelling; queued immediate restart")
                return
            }
            Log.w("EXPORT", "Export start ignored: an export is already in progress")
            return
        }
        queuedRestart.set(null)

        val preflight = ExportPreflight.check(context, request.snapshot.totalMs, request.bitrateBps)
        if (preflight is PreflightResult.InsufficientStorage) {
            Log.w("EXPORT", "Preflight storage check failed: ${preflight.message}")
            isExportInProgress.set(false)
            fail("Not enough storage space. Free up some space and try again.")
            return
        }

        // Release native preview decoders & Oboe audio BEFORE launching ExportService or ExportEngine.
        NativePreviewController.suspendActiveForExport()

        isCancelRequested = false
        isPauseRequested.set(false)
        exportedUri = null
        errorMessage = null
        lastCompletedSpec = null
        lastVerification = null
        fallbackNotice = null
        _progressSnapshot.value = ExportProgressSnapshot(progress = 0f, phase = ExportPhase.PREPARING)
        pendingRequest.set(request)
        _state.value = ExportState.Exporting(0f)

        val appContext = context.applicationContext
        val intent = Intent(appContext, ExportService::class.java)
        try {
            ContextCompat.startForegroundService(appContext, intent)
        } catch (e: Throwable) {
            // Android 15/16 can throw ForegroundServiceStartNotAllowedException or SecurityException
            // under strict OEM background/FGS policies. Fall back to running the export directly
            // in-process while the user is in the app instead of aborting.
            Log.w(
                "EXPORT",
                "Foreground service start rejected (${e.javaClass.simpleName}: ${e.message}); falling back to direct in-process export"
            )
            val fallbackRequest = takePendingRequest() ?: request
            fallbackScope.launch {
                try {
                    run(appContext, fallbackRequest) {}
                } catch (_: Throwable) {
                    // ExportCoordinator.run already updated state & errorMessage cleanly.
                }
            }
        }
    }

    fun pause() {
        if (!isExportInProgress.get() || isCancelRequested) return
        if (!isPauseRequested.compareAndSet(false, true)) return
        activeEngine.get()?.pause()
        activeNativeEngine.get()?.pause()
        val currentProgress = when (val st = _state.value) {
            is ExportState.Exporting -> st.progress
            is ExportState.Paused -> st.progress
            else -> _progressSnapshot.value?.progress ?: 0f
        }
        _progressSnapshot.value = (_progressSnapshot.value ?: ExportProgressSnapshot(progress = currentProgress)).copy(
            progress = currentProgress,
            phase = ExportPhase.PAUSED,
            phaseLabel = ExportPhase.PAUSED.defaultLabel,
            etaSeconds = null,
            isPaused = true
        )
        _state.value = ExportState.Paused(currentProgress)
    }

    fun resume() {
        if (!isExportInProgress.get() || isCancelRequested) return
        if (!isPauseRequested.compareAndSet(true, false)) return
        activeEngine.get()?.resume()
        activeNativeEngine.get()?.resume()
        val currentProgress = when (val st = _state.value) {
            is ExportState.Paused -> st.progress
            is ExportState.Exporting -> st.progress
            else -> _progressSnapshot.value?.progress ?: 0f
        }
        _progressSnapshot.value = (_progressSnapshot.value ?: ExportProgressSnapshot(progress = currentProgress)).copy(
            progress = currentProgress,
            phase = ExportPhase.RENDERING,
            phaseLabel = ExportPhase.RENDERING.defaultLabel,
            isPaused = false
        )
        _state.value = ExportState.Exporting(currentProgress)
    }

    fun cancel(reason: String = "Export cancelled.") {
        isCancelRequested = true
        isPauseRequested.set(false)
        queuedRestart.set(null)
        val hadPending = pendingRequest.getAndSet(null) != null
        val engine = activeEngine.get()
        val nativeEngine = activeNativeEngine.get()
        engine?.cancel()
        nativeEngine?.cancel()
        if (engine == null && nativeEngine == null && hadPending) {
            isExportInProgress.set(false)
            NativePreviewController.resumeActiveAfterExport()
        }
        errorMessage = reason
        _progressSnapshot.value = (_progressSnapshot.value ?: ExportProgressSnapshot()).copy(
            phase = ExportPhase.FAILED,
            phaseLabel = ExportPhase.FAILED.defaultLabel,
            etaSeconds = null,
            isPaused = false
        )
        _state.value = ExportState.Failed
    }

    fun fail(message: String) {
        pendingRequest.set(null)
        if (activeEngine.get() == null && activeNativeEngine.get() == null) {
            isExportInProgress.set(false)
            NativePreviewController.resumeActiveAfterExport()
        }
        errorMessage = message
        _progressSnapshot.value = (_progressSnapshot.value ?: ExportProgressSnapshot()).copy(
            phase = ExportPhase.FAILED,
            phaseLabel = ExportPhase.FAILED.defaultLabel,
            etaSeconds = null,
            isPaused = false
        )
        _state.value = ExportState.Failed
    }

    data class ExportAttempt(
        val spec: OutputSpec,
        val allowSoftware: Boolean,
        val lowMemoryMode: Boolean = false,
        val softwareOnly: Boolean = allowSoftware
    )

    /**
     * Builds the ordered export attempt plan while STRICTLY preserving the user-selected
     * resolution and FPS on every single attempt:
     * 1. Hardware encoder pass (requested codec, then alternate codec) at exact requested resolution & FPS.
     * 2. Software-only encoder pass (requested codec, then alternate codec) at exact requested resolution & FPS.
     * 3. Low-memory software-only encoder pass (tightened texture/buffer/bitrate budgets) at exact requested resolution & FPS.
     *
     * Resolution and FPS are NEVER silently reduced.
     */
    fun buildAttemptPlan(
        requestedSpec: OutputSpec
    ): List<ExportAttempt> {
        val codecSpecs = ExportLadder.candidates(requestedSpec)
        val plan = mutableListOf<ExportAttempt>()

        // Pass 1: Hardware acceleration at exact requested resolution & FPS
        for (spec in codecSpecs) {
            plan.add(ExportAttempt(spec = spec, allowSoftware = false, lowMemoryMode = false, softwareOnly = false))
        }

        // Pass 2: Guaranteed software encoder fallback at exact requested resolution & FPS
        for (spec in codecSpecs) {
            plan.add(ExportAttempt(spec = spec, allowSoftware = true, lowMemoryMode = false, softwareOnly = true))
        }

        // Pass 3: Low-memory software encoder fallback at exact requested resolution & FPS
        for (spec in codecSpecs) {
            plan.add(ExportAttempt(spec = spec, allowSoftware = true, lowMemoryMode = true, softwareOnly = true))
        }

        return plan
    }

    /** True when [attempt] targets a hardware-only encoder pass (subject to [SessionGuard] exclusion). */
    fun isHardwareAttempt(attempt: ExportAttempt): Boolean =
        !attempt.softwareOnly && !attempt.allowSoftware

    /**
     * Filters out hardware attempts whose spec key is excluded by [SessionGuard] (`>= 2` prior
     * crashes or stalls), while always retaining software fallback passes so export remains safe.
     */
    fun filterExcludedAttempts(
        attempts: List<ExportAttempt>,
        isSpecExcluded: (String) -> Boolean
    ): List<ExportAttempt> = attempts.filterNot { attempt ->
        isHardwareAttempt(attempt) && isSpecExcluded(attempt.spec.key())
    }

    /**
     * Convenience helper building the attempt plan with excluded hardware specs skipped immediately.
     */
    fun buildEffectiveAttemptPlan(
        requestedSpec: OutputSpec,
        isSpecExcluded: (String) -> Boolean
    ): List<ExportAttempt> = filterExcludedAttempts(buildAttemptPlan(requestedSpec), isSpecExcluded)

    /** Explicit user/diagnostic reset for all persisted [SessionGuard] exclusions. */
    fun resetSessionGuard(context: Context) {
        SessionGuard(context).clearAllExclusions()
    }

    /**
     * Converts internal export exceptions into short, clear, user-friendly messages
     * with zero technical codec, encoder, EGL, or system jargon.
     */
    fun formatExportErrorMessage(e: Throwable, requestedSpec: OutputSpec? = null): String {
        if (e is kotlinx.coroutines.CancellationException) {
            return "Export cancelled."
        }
        if (e is OutOfMemoryError || e.cause is OutOfMemoryError) {
            return "Device ran out of memory. Close other apps or try a lower resolution."
        }
        val raw = e.message.orEmpty()
        return when {
            raw.contains("cancelled", ignoreCase = true) ->
                "Export cancelled."
            raw.contains("ENOSPC", ignoreCase = true) ||
                raw.contains("No space left", ignoreCase = true) ||
                raw.contains("Not enough storage", ignoreCase = true) ||
                raw.contains("storage", ignoreCase = true) ->
                "Not enough storage space. Free up some space and try again."
            raw.contains("No clips", ignoreCase = true) ->
                "Add at least one clip before exporting."
            e is SecurityException ||
                raw.contains("MediaStore", ignoreCase = true) ||
                raw.contains("output stream", ignoreCase = true) ||
                raw.contains("permission", ignoreCase = true) ->
                "Couldn't save the video to your gallery. Please check storage permissions and try again."
            e is CodecStallException ||
                e is ExportFrameTimeoutException ||
                raw.contains("timeout", ignoreCase = true) ->
                "Export took too long. Close other apps and try again."
            else ->
                "Couldn't export this video. Please try again or choose a lower resolution."
        }
    }

    suspend fun run(
        context: Context,
        request: ExportRequest,
        onProgress: (Int) -> Unit
    ) {
        isExportInProgress.set(true)
        val guard = SessionGuard(context)
        val requestedSpec = request.spec
        val settingShortLabel = "${Resolutions.label(requestedSpec.shortSide)} ${requestedSpec.fps} FPS"

        val deviceProfile = try {
            DeviceCapabilityStore.getOrInitialize(context).profile
        } catch (_: Throwable) {
            null
        }
        val attempts = buildAttemptPlan(requestedSpec)

        PreviewRenderer.releaseActiveDecoders()
        NativePreviewController.suspendActiveForExport()
        try { OverlayTextureCache.pruneDefaultCache() } catch (_: Throwable) {}

        NativeEngineConfig.initialize(context)
        val useNativeExport = NativeEngineConfig.isNativeEngineActive()
        val legacyEngine = if (!useNativeExport) ExportEngine(context) else null
        val nativeEngine = if (useNativeExport) NativeExportEngine(context) else null
        activeEngine.set(legacyEngine)
        activeNativeEngine.set(nativeEngine)
        if (isCancelRequested) {
            legacyEngine?.cancel()
            nativeEngine?.cancel()
        } else if (isPauseRequested.get()) {
            legacyEngine?.pause()
            nativeEngine?.pause()
        }

        var lastError: Throwable? = null
        var forceLowMemory = false
        var hwResolutionFailureReported = false
        val failedCodecNames = LinkedHashSet<String>()
        try {
            for ((attemptIndex, attempt) in attempts.withIndex()) {
                if (isCancelRequested) {
                    throw kotlinx.coroutines.CancellationException("Export cancelled.")
                }

                if (forceLowMemory && !attempt.lowMemoryMode) {
                    continue
                }

                val candidateSpec = attempt.spec
                val hwAttempt = isHardwareAttempt(attempt)
                if (hwAttempt && guard.isExcluded(candidateSpec.key())) {
                    Log.w(
                        "EXPORT",
                        "Skipping excluded HW attempt $attemptIndex (${candidateSpec.key()}, failures=${guard.failureCount(candidateSpec.key())}); advancing to next safe candidate"
                    )
                    continue
                }
                fallbackNotice = null

                if (hwAttempt) {
                    guard.markExportStart(candidateSpec.key())
                }
                var lastNotifiedPct = -1
                var selectedCodecName: String? = null
                try {
                    var verifiedResult: ExportVerificationResult? = null
                    val onSnapshotCallback: (ExportProgressSnapshot) -> Unit = { snap ->
                        if (!isCancelRequested) {
                            val currentlyPaused = isPauseRequested.get() ||
                                (legacyEngine?.isPaused() == true) ||
                                (nativeEngine?.isPaused() == true)
                            if (!currentlyPaused || snap.isPaused) {
                                _progressSnapshot.value = snap
                                if (snap.isPaused) {
                                    _state.value = ExportState.Paused(snap.progress)
                                }
                            }
                        }
                    }
                    val onProgressCallback: (Float) -> Unit = { progress ->
                        if (!isCancelRequested) {
                            val currentlyPaused = isPauseRequested.get() ||
                                (legacyEngine?.isPaused() == true) ||
                                (nativeEngine?.isPaused() == true)
                            if (!currentlyPaused) {
                                _state.value = ExportState.Exporting(progress)
                            }
                            val pct = (progress * 100).toInt().coerceIn(0, 100)
                            if (pct != lastNotifiedPct) {
                                lastNotifiedPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    val uri = if (nativeEngine != null) {
                        nativeEngine.export(
                            snapshot = request.snapshot,
                            spec = candidateSpec,
                            explicitBitrateBps = if (candidateSpec == requestedSpec && !attempt.lowMemoryMode) request.explicitBitrateBps else null,
                            allowSoftware = attempt.allowSoftware,
                            softwareOnly = attempt.softwareOnly,
                            excludedCodecNames = if (attempt.lowMemoryMode) emptySet() else failedCodecNames.toSet(),
                            lowMemoryMode = attempt.lowMemoryMode,
                            renderState = request.renderState,
                            deviceProfile = deviceProfile,
                            onEncoderSelected = { choice ->
                                selectedCodecName = choice.codecName
                                fallbackNotice = null
                            },
                            onVerified = { verification ->
                                verifiedResult = verification
                            },
                            onProgressSnapshot = onSnapshotCallback,
                            onProgress = onProgressCallback
                        )
                    } else {
                        legacyEngine!!.export(
                            snapshot = request.snapshot,
                            spec = candidateSpec,
                            explicitBitrateBps = if (candidateSpec == requestedSpec && !attempt.lowMemoryMode) request.explicitBitrateBps else null,
                            allowSoftware = attempt.allowSoftware,
                            softwareOnly = attempt.softwareOnly,
                            excludedCodecNames = if (attempt.lowMemoryMode) emptySet() else failedCodecNames.toSet(),
                            lowMemoryMode = attempt.lowMemoryMode,
                            renderState = request.renderState,
                            deviceProfile = deviceProfile,
                            onEncoderSelected = { choice ->
                                selectedCodecName = choice.codecName
                                fallbackNotice = null
                            },
                            onVerified = { verification ->
                                verifiedResult = verification
                            },
                            onProgressSnapshot = onSnapshotCallback,
                            onProgress = onProgressCallback
                        )
                    }
                    guard.markExportEnd()
                    // Only clear SessionGuard failure counts after a verified hardware export succeeds.
                    if (hwAttempt && verifiedResult?.passed == true) {
                        guard.resetFailures(candidateSpec.key())
                    }
                    lastCompletedSpec = candidateSpec
                    lastVerification = verifiedResult
                    exportedUri = uri
                    _progressSnapshot.value = ExportProgressSnapshot(
                        progress = 1f,
                        phase = ExportPhase.COMPLETED,
                        phaseLabel = ExportPhase.COMPLETED.defaultLabel
                    )
                    _state.value = ExportState.Done
                    return
                } catch (e: Throwable) {
                    guard.markExportEnd()
                    val isCancelled = e is kotlinx.coroutines.CancellationException ||
                        e.message?.contains("cancelled", ignoreCase = true) == true
                    if (isCancelled) {
                        throw e
                    }
                    if (hwAttempt && (e is CodecStallException || e is ExportFrameTimeoutException)) {
                        val failCount = guard.recordStall(candidateSpec.key())
                        Log.w(
                            "EXPORT",
                            "Recorded HW stall for ${candidateSpec.key()} (failures=$failCount, excluded=${guard.isExcluded(candidateSpec.key())}): ${e.message}"
                        )
                    }
                    if (hwAttempt && !hwResolutionFailureReported &&
                        ExportDevicePolicy.classifyFailureAction(e) != FailureRecoveryAction.ABORT_IMMEDIATELY
                    ) {
                        hwResolutionFailureReported = true
                        DeviceCapabilityStore.recordRuntimeFailure(
                            com.flowcut.app.engine.perf.RuntimeFailureSignal.HW_EXPORT_RESOLUTION_FAILURE(
                                candidateSpec.shortSide
                            )
                        )
                    }
                    when (ExportDevicePolicy.classifyFailureAction(e)) {
                        FailureRecoveryAction.ABORT_IMMEDIATELY -> {
                            Log.w("EXPORT", "Attempt $attemptIndex failed with non-recoverable error: ${e.message}. Aborting.")
                            throw e
                        }
                        FailureRecoveryAction.RETRY_LOW_MEMORY_SAME_SPEC -> {
                            forceLowMemory = true
                            Log.w(
                                "EXPORT",
                                "Attempt $attemptIndex (${candidateSpec.key()}) hit OutOfMemoryError; reclaiming memory and retrying same resolution/FPS in low-memory mode"
                            )
                            try { OverlayTextureCache.pruneDefaultCache() } catch (_: Throwable) {}
                            try { System.gc() } catch (_: Throwable) {}
                        }
                        FailureRecoveryAction.TRY_NEXT_CANDIDATE -> {
                            selectedCodecName?.let { failedCodecNames.add(it) }
                            Log.w(
                                "EXPORT",
                                "Attempt $attemptIndex (${candidateSpec.key()}, codec=$selectedCodecName, allowSoftware=${attempt.allowSoftware}, softwareOnly=${attempt.softwareOnly}, lowMemory=${attempt.lowMemoryMode}) failed: ${e.message}. Trying next encoder at same resolution & FPS."
                            )
                            try { OverlayTextureCache.pruneDefaultCache() } catch (_: Throwable) {}
                        }
                    }
                    lastError = e
                }
            }
            throw lastError ?: UnsupportedOperationException("No hardware or software encoder succeeded for $settingShortLabel")
        } catch (e: Throwable) {
            val isCancelled = e is kotlinx.coroutines.CancellationException ||
                e.message?.contains("cancelled", ignoreCase = true) == true
            if (!isCancelled) {
                Log.w("EXPORT", "Export failed (${requestedSpec.key()}): ${e.javaClass.simpleName}: ${e.message}")
            }
            val msg = if (isCancelled) {
                errorMessage ?: "Export cancelled."
            } else {
                formatExportErrorMessage(e, requestedSpec)
            }
            errorMessage = msg
            _state.value = ExportState.Failed
            throw e
        } finally {
            isPauseRequested.set(false)
            activeEngine.set(null)
            activeNativeEngine.set(null)
            isExportInProgress.set(false)
            val next = queuedRestart.getAndSet(null)
            if (next != null) {
                start(next.first, next.second)
            } else {
                PreviewRenderer.resumeActiveDecoders()
                NativePreviewController.resumeActiveAfterExport()
            }
        }
    }
}
