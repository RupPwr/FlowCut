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
import com.flowcut.app.engine.perf.DeviceProfileProbe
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

    private val isExportInProgress = AtomicBoolean(false)
    private val pendingRequest = AtomicReference<ExportRequest?>()
    private val queuedRestart = AtomicReference<Pair<Context, ExportRequest>?>()
    private val activeEngine = AtomicReference<ExportEngine?>()
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun takePendingRequest(): ExportRequest? = pendingRequest.getAndSet(null)

    fun start(context: Context, request: ExportRequest) {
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
            isExportInProgress.set(false)
            fail(preflight.message)
            return
        }

        isCancelRequested = false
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
        val engine = activeEngine.get() ?: return
        if (engine.pause()) {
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
    }

    fun resume() {
        val engine = activeEngine.get() ?: return
        if (engine.resume()) {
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
    }

    fun cancel(reason: String = "Export cancelled by user") {
        isCancelRequested = true
        queuedRestart.set(null)
        val hadPending = pendingRequest.getAndSet(null) != null
        val engine = activeEngine.get()
        engine?.cancel()
        if (engine == null && hadPending) {
            isExportInProgress.set(false)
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
        if (activeEngine.get() == null) {
            isExportInProgress.set(false)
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

    /**
     * Converts low-level encoder/OS exceptions into clear, actionable user-facing messages
     * that explain why the selected settings could not be exported without silently changing them.
     */
    fun formatExportErrorMessage(e: Throwable, requestedSpec: OutputSpec? = null): String {
        val settingLabel = requestedSpec?.let {
            val size = it.size()
            "${Resolutions.label(it.shortSide)} (${size.w}×${size.h}) at ${it.fps} FPS"
        }

        if (e is ExportVerificationException) {
            return e.message
                ?: "Export verification failed: output did not match ${settingLabel ?: "selected settings"}."
        }
        if (e is OutOfMemoryError || e.cause is OutOfMemoryError) {
            return if (settingLabel != null) {
                "Device ran out of memory while exporting $settingLabel (even in low-memory mode). " +
                    "Close background apps or manually select a lower resolution/FPS."
            } else {
                "Device ran out of memory during export. Close background apps or manually choose a lower resolution."
            }
        }
        val raw = e.message.orEmpty()
        return when {
            raw.contains("ENOSPC", ignoreCase = true) ||
                raw.contains("No space left", ignoreCase = true) ||
                raw.contains("storage", ignoreCase = true) ->
                "Not enough free storage space to save the exported MP4 video."
            raw.contains("timeout", ignoreCase = true) || e is ExportFrameTimeoutException ->
                if (settingLabel != null) {
                    "Export at $settingLabel timed out because the device decoder/encoder was overloaded. " +
                        "Close other apps and try again, or manually choose a lower setting."
                } else {
                    "Video decoding timed out under heavy load. Please try again."
                }
            raw.contains("No clips", ignoreCase = true) ->
                "There are no video clips on the timeline to export."
            raw.contains("MediaStore", ignoreCase = true) || raw.contains("output stream", ignoreCase = true) ->
                "Could not save the exported MP4 file to Gallery. Please check storage permissions."
            e is UnsupportedOperationException ||
                raw.contains("No supported encoder", ignoreCase = true) ||
                raw.contains("Unable to initialize video encoder", ignoreCase = true) ||
                raw.contains("encoder", ignoreCase = true) ||
                raw.contains("codec", ignoreCase = true) ->
                if (settingLabel != null) {
                    "This device's hardware and software encoders could not export $settingLabel. " +
                        "Your selected settings were not changed — please try again or manually select another resolution/FPS."
                } else {
                    "This device's hardware and software encoders could not export with the selected settings."
                }
            raw.isNotBlank() -> raw
            else -> "Export failed. Please try again."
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

        for (spec in ExportLadder.candidates(requestedSpec)) {
            guard.resetFailures(spec.key())
        }

        val deviceProfile = try {
            DeviceProfileProbe(context).probe()
        } catch (_: Throwable) {
            null
        }
        val attempts = buildAttemptPlan(requestedSpec)

        PreviewRenderer.releaseActiveDecoders()
        try { OverlayTextureCache.pruneDefaultCache() } catch (_: Throwable) {}
        val engine = ExportEngine(context)
        activeEngine.set(engine)

        var lastError: Throwable? = null
        var forceLowMemory = false
        val failedCodecNames = LinkedHashSet<String>()
        try {
            for ((attemptIndex, attempt) in attempts.withIndex()) {
                if (isCancelRequested) {
                    throw kotlinx.coroutines.CancellationException("Export cancelled by user")
                }

                if (forceLowMemory && !attempt.lowMemoryMode) {
                    continue
                }

                val candidateSpec = attempt.spec
                fallbackNotice = when {
                    attempt.lowMemoryMode ->
                        "Low-memory mode active for $settingShortLabel (may take longer)"
                    attempt.allowSoftware ->
                        "Using software encoder for $settingShortLabel (may take longer)"
                    else -> null
                }

                guard.markExportStart(candidateSpec.key())
                var lastNotifiedPct = -1
                var selectedCodecName: String? = null
                try {
                    var verifiedResult: ExportVerificationResult? = null
                    val uri = engine.export(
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
                            fallbackNotice = when {
                                !choice.hardware && attempt.lowMemoryMode ->
                                    "Low-memory software encoding at $settingShortLabel (may take longer)"
                                !choice.hardware ->
                                    "Using software encoder for $settingShortLabel (may take longer)"
                                attempt.lowMemoryMode ->
                                    "Low-memory encoding at $settingShortLabel"
                                else -> null
                            }
                        },
                        onVerified = { verification ->
                            verifiedResult = verification
                        },
                        onProgressSnapshot = { snap ->
                            _progressSnapshot.value = snap
                            if (snap.isPaused) {
                                _state.value = ExportState.Paused(snap.progress)
                            }
                        }
                    ) { progress ->
                        if (!engine.isPaused()) {
                            _state.value = ExportState.Exporting(progress)
                        }
                        val pct = (progress * 100).toInt().coerceIn(0, 100)
                        if (pct != lastNotifiedPct) {
                            lastNotifiedPct = pct
                            onProgress(pct)
                        }
                    }
                    guard.markExportEnd()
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
                    when (ExportDevicePolicy.classifyFailureAction(e)) {
                        FailureRecoveryAction.ABORT_IMMEDIATELY -> {
                            Log.w("EXPORT", "Attempt $attemptIndex failed with non-recoverable error: ${e.message}. Aborting.")
                            throw e
                        }
                        FailureRecoveryAction.RETRY_LOW_MEMORY_SAME_SPEC -> {
                            forceLowMemory = true
                            fallbackNotice = "Low memory detected — optimizing resources for $settingShortLabel"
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
            val msg = if (isCancelled) {
                errorMessage ?: "Export cancelled by user"
            } else {
                formatExportErrorMessage(e, requestedSpec)
            }
            errorMessage = msg
            _state.value = ExportState.Failed
            throw e
        } finally {
            activeEngine.set(null)
            isExportInProgress.set(false)
            val next = queuedRestart.getAndSet(null)
            if (next != null) {
                start(next.first, next.second)
            } else {
                PreviewRenderer.resumeActiveDecoders()
            }
        }
    }
}
