package com.flowcut.app.engine.export

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.ExportEngine
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.perf.DeviceProfileProbe
import com.flowcut.app.engine.perf.SessionGuard
import com.flowcut.app.shared.ExportState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    var fallbackNotice: String? = null
        private set

    @Volatile
    private var isCancelRequested = false

    private val isExportInProgress = AtomicBoolean(false)
    private val pendingRequest = AtomicReference<ExportRequest?>()
    private val activeEngine = AtomicReference<ExportEngine?>()

    fun takePendingRequest(): ExportRequest? = pendingRequest.getAndSet(null)

    fun start(context: Context, request: ExportRequest) {
        if (!isExportInProgress.compareAndSet(false, true)) {
            Log.w("EXPORT", "Export start ignored: an export is already in progress")
            return
        }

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
        fallbackNotice = null
        pendingRequest.set(request)
        _state.value = ExportState.Exporting(0f)

        val intent = Intent(context, ExportService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            pendingRequest.set(null)
            isExportInProgress.set(false)
            fail(e.message ?: "Failed to start export foreground service")
        }
    }

    fun cancel(reason: String = "Export cancelled by user") {
        isCancelRequested = true
        val hadPending = pendingRequest.getAndSet(null) != null
        val engine = activeEngine.get()
        engine?.cancel()
        if (engine == null && hadPending) {
            isExportInProgress.set(false)
        }
        errorMessage = reason
        _state.value = ExportState.Failed
    }

    fun fail(message: String) {
        pendingRequest.set(null)
        if (activeEngine.get() == null) {
            isExportInProgress.set(false)
        }
        errorMessage = message
        _state.value = ExportState.Failed
    }

    data class ExportAttempt(
        val spec: OutputSpec,
        val allowSoftware: Boolean,
        val isStepDown: Boolean
    )

    /**
     * Builds the ordered export attempt plan:
     * 1. Hardware-only pass at the exact requested resolution & FPS (requested codec, then alternate codec).
     * 2. Software-enabled pass at the exact requested resolution & FPS (requested codec, then alternate codec),
     *    guaranteeing 4K 60 FPS uses software encoding before ever stepping down resolution/FPS.
     * 3. Lower-spec ladder fallbacks (with software enabled) only if even software encoding fails.
     */
    fun buildAttemptPlan(
        requestedSpec: OutputSpec,
        isExcluded: (String) -> Boolean = { false }
    ): List<ExportAttempt> {
        val altCodec = if (requestedSpec.codec == OutCodec.AVC) OutCodec.HEVC else OutCodec.AVC
        val altRequestedSpec = requestedSpec.copy(codec = altCodec)
        val plan = mutableListOf<ExportAttempt>()

        // Pass 1: Hardware acceleration at full requested resolution & FPS
        plan.add(ExportAttempt(requestedSpec, allowSoftware = false, isStepDown = false))
        plan.add(ExportAttempt(altRequestedSpec, allowSoftware = false, isStepDown = false))

        // Pass 2: Software fallback at full requested resolution & FPS
        plan.add(ExportAttempt(requestedSpec, allowSoftware = true, isStepDown = false))
        plan.add(ExportAttempt(altRequestedSpec, allowSoftware = true, isStepDown = false))

        // Pass 3: Step-down ladder only if full requested spec fails on both HW and SW encoders
        val requestedKeys = setOf(requestedSpec.key(), altRequestedSpec.key())
        val stepDowns = ExportLadder.candidates(requestedSpec)
            .filter { it.key() !in requestedKeys && !isExcluded(it.key()) }
        for (spec in stepDowns) {
            plan.add(ExportAttempt(spec, allowSoftware = true, isStepDown = true))
        }
        return plan
    }

    /**
     * Converts low-level encoder/OS exceptions into clear, actionable user-facing messages.
     */
    fun formatExportErrorMessage(e: Throwable): String {
        if (e is OutOfMemoryError) {
            return "Device ran low on memory during export. Close other apps or try a lower resolution."
        }
        val raw = e.message.orEmpty()
        return when {
            raw.contains("ENOSPC", ignoreCase = true) ||
                raw.contains("No space left", ignoreCase = true) ||
                raw.contains("storage", ignoreCase = true) ->
                "Not enough free storage space to save the exported MP4 video."
            raw.contains("timeout", ignoreCase = true) || e is ExportFrameTimeoutException ->
                "Video decoding timed out under heavy load. Please try again."
            raw.contains("No clips", ignoreCase = true) ->
                "There are no video clips on the timeline to export."
            raw.contains("MediaStore", ignoreCase = true) || raw.contains("output stream", ignoreCase = true) ->
                "Could not save the exported MP4 file to Gallery. Please check storage permissions."
            raw.contains("encoder", ignoreCase = true) || raw.contains("codec", ignoreCase = true) ->
                "Video encoder encountered an error on this device. Please try again or choose a lower setting."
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
        val altCodec = if (request.spec.codec == OutCodec.AVC) OutCodec.HEVC else OutCodec.AVC
        // Never permanently lock out the user's explicitly selected preset
        guard.resetFailures(request.spec.key())
        guard.resetFailures(request.spec.copy(codec = altCodec).key())

        val deviceProfile = try {
            DeviceProfileProbe(context).probe()
        } catch (_: Throwable) {
            null
        }
        val attempts = buildAttemptPlan(request.spec) { specKey -> guard.isExcluded(specKey) }

        PreviewRenderer.releaseActiveDecoders()
        val engine = ExportEngine(context)
        activeEngine.set(engine)

        var lastError: Throwable? = null
        var oomPixelAreaCeiling = Long.MAX_VALUE
        try {
            for ((attemptIndex, attempt) in attempts.withIndex()) {
                if (isCancelRequested) {
                    throw kotlinx.coroutines.CancellationException("Export cancelled by user")
                }

                val candidateSpec = attempt.spec
                val candidateSize = candidateSpec.size()
                val candidatePixelArea = candidateSize.w.toLong() * candidateSize.h.toLong()
                if (candidatePixelArea >= oomPixelAreaCeiling) {
                    Log.w(
                        "EXPORT",
                        "Skipping attempt $attemptIndex (${candidateSpec.key()}): pixel area $candidatePixelArea >= OOM ceiling $oomPixelAreaCeiling"
                    )
                    continue
                }

                if (attempt.isStepDown) {
                    val notice = "Export adjusted to ${candidateSpec.shortSide}p ${candidateSpec.fps}fps (${candidateSpec.codec})"
                    fallbackNotice = notice
                    Log.w("EXPORT", "Export step-down attempt $attemptIndex: $notice")
                } else {
                    fallbackNotice = null
                }

                guard.markExportStart(candidateSpec.key())
                var lastNotifiedPct = -1
                try {
                    val uri = engine.export(
                        snapshot = request.snapshot,
                        spec = candidateSpec,
                        explicitBitrateBps = if (candidateSpec == request.spec) request.explicitBitrateBps else null,
                        allowSoftware = attempt.allowSoftware,
                        renderState = request.renderState,
                        deviceProfile = deviceProfile,
                        onEncoderSelected = { choice ->
                            if (!attempt.isStepDown && !choice.hardware) {
                                fallbackNotice = "Using software encoder (may take longer)"
                            }
                        }
                    ) { progress ->
                        _state.value = ExportState.Exporting(progress)
                        val pct = (progress * 100).toInt().coerceIn(0, 100)
                        if (pct != lastNotifiedPct) {
                            lastNotifiedPct = pct
                            onProgress(pct)
                        }
                    }
                    guard.markExportEnd()
                    lastCompletedSpec = candidateSpec
                    exportedUri = uri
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
                        FailureRecoveryAction.OOM_STEP_DOWN -> {
                            oomPixelAreaCeiling = minOf(oomPixelAreaCeiling, candidatePixelArea)
                            fallbackNotice = "Low memory detected — stepping down resolution"
                            Log.w(
                                "EXPORT",
                                "Attempt $attemptIndex (${candidateSpec.key()}) hit OutOfMemoryError; lowering pixel area ceiling to <$oomPixelAreaCeiling"
                            )
                            try { System.gc() } catch (_: Throwable) {}
                        }
                        FailureRecoveryAction.TRY_NEXT_CANDIDATE -> {
                            Log.w(
                                "EXPORT",
                                "Attempt $attemptIndex (${candidateSpec.key()}, allowSoftware=${attempt.allowSoftware}) failed: ${e.message}. Trying next option."
                            )
                        }
                    }
                    lastError = e
                }
            }
            throw lastError ?: IllegalStateException("All export candidates failed")
        } catch (e: Throwable) {
            val isCancelled = e is kotlinx.coroutines.CancellationException ||
                    e.message?.contains("cancelled", ignoreCase = true) == true
            val msg = if (isCancelled) {
                errorMessage ?: "Export cancelled by user"
            } else {
                formatExportErrorMessage(e)
            }
            errorMessage = msg
            _state.value = ExportState.Failed
            throw e
        } finally {
            activeEngine.set(null)
            isExportInProgress.set(false)
            PreviewRenderer.resumeActiveDecoders()
        }
    }
}
