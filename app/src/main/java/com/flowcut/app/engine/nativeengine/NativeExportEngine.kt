package com.flowcut.app.engine.nativeengine

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.flowcut.app.core.model.map
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.export.BitrateTable
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.ExportDevicePolicy
import com.flowcut.app.engine.export.ExportMediaStoreWriter
import com.flowcut.app.engine.export.ExportPacingDecision
import com.flowcut.app.engine.export.ExportPhase
import com.flowcut.app.engine.export.ExportProgressSnapshot
import com.flowcut.app.engine.export.ExportProgressTracker
import com.flowcut.app.engine.export.ExportRuntimeSignals
import com.flowcut.app.engine.export.ExportThermalLevel
import com.flowcut.app.engine.export.ExportVerificationException
import com.flowcut.app.engine.export.ExportVerificationResult
import com.flowcut.app.engine.export.ExportVerifier
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import com.flowcut.app.model.Clip as ModelClip
import com.flowcut.app.model.Transition as ModelTransition
import com.flowcut.app.model.TransitionType as ModelTransitionType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Resolved native C++ export execution parameters for a single attempt pass in FlowCut's
 * 3-pass cross-device retry ladder. Pure Kotlin for 100% JVM unit testability.
 */
data class NativeExportPassConfig(
    val retryPass: Int,
    val encodeWidth: Int,
    val encodeHeight: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val encodeRotationDegrees: Int,
    val fps: Int,
    val videoCodecId: Int,
    val videoBitrateBps: Int,
    val audioBitrateBps: Int,
    val preferredEncoderName: String,
    val forceSoftwareDecode: Boolean,
    val forceSoftwareEncode: Boolean,
    val supportsVbr: Boolean,
    val profile: Int,
    val level: Int,
    val thermalPaceDelayMs: Int,
    val lowMemoryMode: Boolean,
    val overlayMaxBitmapDimPx: Int
)

data class NativeExportConfigValidation(
    val valid: Boolean,
    val reason: String? = null
)

/**
 * Pure-Kotlin cross-device policy for the Phase 4 Native C++ Offline Export Engine.
 * Zero `android.*` dependencies so every alignment, rotation, codec exclusion, and 3-pass retry
 * invariant is deterministically unit-tested on the JVM.
 */
object NativeExportPolicy {

    const val CODEC_ID_H264: Int = 0
    const val CODEC_ID_HEVC: Int = 1

    /** Resolves effective per-frame export pacing delay without accelerating retry passes below baseline. */
    fun resolveLivePaceDelayMs(basePassDelayMs: Int, decision: ExportPacingDecision): Int =
        maxOf(basePassDelayMs.coerceAtLeast(0), decision.delayMs.toInt().coerceAtLeast(0)).coerceIn(0, 100)

    /** Returns true if [codecName] is a DRM/secure codec that MUST NEVER be selected for offline export. */
    fun isSecureCodecName(codecName: String): Boolean {
        if (codecName.isBlank()) return false
        val lower = codecName.lowercase(Locale.US)
        return lower.endsWith(".secure") || lower.contains(".secure.") || lower.contains("_secure")
    }

    /** Aligns [value] to a macroblock/CTU power-of-two boundary (minimum 2). */
    fun alignDimension(value: Int, alignment: Int = 16): Int {
        val safeAlign = alignment.coerceAtLeast(2)
        val clamped = value.coerceAtLeast(safeAlign)
        val rounded = ((clamped + safeAlign / 2) / safeAlign) * safeAlign
        return rounded.coerceAtLeast(safeAlign)
    }

    /**
     * Resolves the MP4 display-matrix rotation hint (`0` or `90`) when landscape-only 4K silicon
     * encodes a portrait export (`2160x3840`) as `3840x2160` + `90°` metadata rotation.
     */
    fun resolveRotationMatrixHint(
        requestedWidth: Int,
        requestedHeight: Int,
        encodeWidth: Int,
        encodeHeight: Int,
        choiceRotationDegrees: Int
    ): Int {
        val normalizedChoice = ((choiceRotationDegrees % 360) + 360) % 360
        if (normalizedChoice == 90 || normalizedChoice == 180 || normalizedChoice == 270) {
            return normalizedChoice
        }
        val requestedPortrait = requestedHeight > requestedWidth
        val encodedLandscape = encodeWidth > encodeHeight
        return if (requestedPortrait && encodedLandscape) 90 else 0
    }

    /**
     * Computes deterministic pass configuration across the 3-pass cross-device retry ladder:
     * - Pass 0 (Primary HW): Hardware surface encoder + HW ByteBuffer decode (or SW decode on
     *   2-3GB 32-bit / single-VPU Unisoc/MediaTek chips when PiP layers are active).
     * - Pass 1 (SW Decode Fallback): Forces FFmpeg `libavcodec` SW decode + mild thermal pacing
     *   while keeping HW encoder unless `softwareOnly == true`.
     * - Pass 2 (Safe SW Decode + SW Encode + Low-Memory): Forces FFmpeg SW decode + canonical SW
     *   encoder + conservative bitrate + tighter overlay bitmap cap + thermal pacing, strictly
     *   preserving the user-selected resolution and FPS.
     */
    fun resolvePassConfig(
        spec: OutputSpec,
        choice: ExportCapabilities.Choice,
        requestedBitrateBps: Int,
        allowSoftware: Boolean,
        softwareOnly: Boolean,
        lowMemoryMode: Boolean,
        deviceProfile: DeviceProfile?,
        hasPipLayers: Boolean = false,
        isThermallyThrottled: Boolean = false,
        safeMode: Boolean = NativeEngineConfig.isSafeModeActive()
    ): NativeExportPassConfig {
        val tier = if (safeMode) {
            Tier.LOW
        } else if (deviceProfile != null) {
            ExportDevicePolicy.resolveEffectiveTier(deviceProfile)
        } else {
            Tier.MID
        }
        val isConstrainedDevice = safeMode || tier == Tier.LOW ||
            (deviceProfile != null && (deviceProfile.isLowRam || !deviceProfile.is64Bit || deviceProfile.isSingleVpuConstrained()))
        val effectiveLowMem = lowMemoryMode || safeMode

        val retryPass = when {
            effectiveLowMem -> 2
            softwareOnly || !choice.hardware -> 1
            else -> 0
        }

        val forceSwDecode = when {
            safeMode -> true
            retryPass >= 1 -> true
            isConstrainedDevice && hasPipLayers -> true
            deviceProfile != null && deviceProfile.totalRamMb in 1L..2559L -> true
            else -> false
        }

        val forceSwEncode = safeMode || softwareOnly || !choice.hardware || retryPass >= 2

        val baseEffectiveBps = ExportCapabilities.effectiveBitrateBps(spec, choice, requestedBitrateBps)
        val finalVideoBps = if (effectiveLowMem || retryPass >= 2) {
            ExportCapabilities.clampBitrate(((baseEffectiveBps.toLong() * 2L) / 3L).toInt(), choice.minBps, choice.maxBps)
        } else {
            baseEffectiveBps
        }

        val audioBitrateBps = if (effectiveLowMem || isConstrainedDevice) 128_000 else 192_000

        // Pass 0 runs at full unthrottled hardware speed by default; only apply gentle thermal pacing
        // on Pass 0 when Android reports THERMAL_STATUS_SEVERE+, or on retry Pass 1/2.
        val thermalPaceDelayMs = when {
            retryPass >= 2 -> if (isConstrainedDevice) 18 else 12
            retryPass == 1 -> if (isConstrainedDevice) 10 else 6
            isThermallyThrottled -> 4
            else -> 0
        }

        val overlayMaxDim = when {
            effectiveLowMem -> 1024
            isConstrainedDevice -> 1536
            else -> 2048
        }

        val requestedSize = spec.size()
        val rotationHint = resolveRotationMatrixHint(
            requestedWidth = requestedSize.w,
            requestedHeight = requestedSize.h,
            encodeWidth = choice.width,
            encodeHeight = choice.height,
            choiceRotationDegrees = choice.encodeRotationDegrees
        )

        val safeCodecName = if (isSecureCodecName(choice.codecName)) "" else choice.codecName
        val videoCodecId = if (spec.codec == OutCodec.HEVC) CODEC_ID_HEVC else CODEC_ID_H264

        return NativeExportPassConfig(
            retryPass = retryPass,
            encodeWidth = alignDimension(choice.width, 2),
            encodeHeight = alignDimension(choice.height, 2),
            displayWidth = alignDimension(choice.displayWidth, 2),
            displayHeight = alignDimension(choice.displayHeight, 2),
            encodeRotationDegrees = rotationHint,
            fps = spec.fps.coerceIn(15, 120),
            videoCodecId = videoCodecId,
            videoBitrateBps = finalVideoBps.coerceAtLeast(250_000),
            audioBitrateBps = audioBitrateBps,
            preferredEncoderName = safeCodecName,
            forceSoftwareDecode = forceSwDecode,
            forceSoftwareEncode = forceSwEncode,
            supportsVbr = choice.supportsVbr,
            profile = if (forceSwEncode) 0 else choice.supportedProfile,
            level = if (forceSwEncode) 0 else choice.supportedLevel,
            thermalPaceDelayMs = thermalPaceDelayMs,
            lowMemoryMode = lowMemoryMode || retryPass >= 2,
            overlayMaxBitmapDimPx = overlayMaxDim
        )
    }

    /**
     * Pure JVM mirror of C++ `NativeGlCompositor::canUseDirectSinglePass` determining whether a
     * frame rendered to `targetFbo == 0` can bypass intermediate Normalize/ClipComposite/DisplayBlit
     * FBO passes in a single direct GPU pass (~3x lower memory bandwidth).
     */
    fun canUseDirectSinglePass(
        targetFbo: Int,
        hasActiveTransition: Boolean,
        colorAdjustNeutral: Boolean,
        chromaKeyEnabled: Boolean,
        backgroundMode: Int,
        clipFilterPresetId: Int,
        clipFilterIntensity: Float,
        clipEffectPresetId: Int,
        clipEffectIntensity: Float,
        hasActiveOverlayEffect: Boolean,
        hasActiveVideoOverlay: Boolean,
        hasActiveGraphicOverlay: Boolean,
        hasMainClipMask: Boolean = false
    ): Boolean {
        if (targetFbo != 0) return false
        if (hasActiveTransition) return false
        if (!colorAdjustNeutral) return false
        if (chromaKeyEnabled) return false
        if (hasMainClipMask) return false
        if (backgroundMode == 2) return false
        if (clipFilterPresetId > 0 && clipFilterIntensity > 0.001f) return false
        if (clipEffectPresetId > 0 && clipEffectIntensity > 0.001f) return false
        if (hasActiveOverlayEffect) return false
        if (hasActiveVideoOverlay) return false
        if (hasActiveGraphicOverlay) return false
        return true
    }

    /** Validates native export parameters before crossing JNI. */
    fun validateExportConfig(
        outputPath: String,
        config: NativeExportPassConfig
    ): NativeExportConfigValidation {
        if (outputPath.isBlank()) {
            return NativeExportConfigValidation(false, "Output path is empty")
        }
        if (config.encodeWidth < 16 || config.encodeHeight < 16) {
            return NativeExportConfigValidation(false, "Encode dimensions too small: ${config.encodeWidth}x${config.encodeHeight}")
        }
        if ((config.encodeWidth and 1) != 0 || (config.encodeHeight and 1) != 0) {
            return NativeExportConfigValidation(false, "Encode dimensions must be even: ${config.encodeWidth}x${config.encodeHeight}")
        }
        if (config.fps !in 15..120) {
            return NativeExportConfigValidation(false, "Unsupported FPS: ${config.fps}")
        }
        if (config.videoBitrateBps <= 0) {
            return NativeExportConfigValidation(false, "Invalid video bitrate: ${config.videoBitrateBps}")
        }
        if (isSecureCodecName(config.preferredEncoderName)) {
            return NativeExportConfigValidation(false, "Secure encoder is forbidden for export: ${config.preferredEncoderName}")
        }
        if (config.encodeRotationDegrees !in setOf(0, 90, 180, 270)) {
            return NativeExportConfigValidation(false, "Invalid rotation degrees: ${config.encodeRotationDegrees}")
        }
        return NativeExportConfigValidation(true)
    }
}

/**
 * Pure-Kotlin lock-free lifecycle state machine governing native export pause/resume/cancel
 * transitions so UI calls can never race or block the Main Thread.
 */
class NativeExportLifecycleMachine {
    companion object {
        const val STATE_IDLE = 0
        const val STATE_RUNNING = 1
        const val STATE_PAUSED = 2
        const val STATE_CANCELLED = 3
        const val STATE_COMPLETED = 4
        const val STATE_FAILED = 5
    }

    private val state = AtomicInteger(STATE_IDLE)

    fun currentState(): Int = state.get()

    fun isPaused(): Boolean = state.get() == STATE_PAUSED

    fun isCancelled(): Boolean = state.get() == STATE_CANCELLED

    fun beginRun(): Boolean {
        while (true) {
            val cur = state.get()
            if (cur == STATE_CANCELLED) return false
            if (state.compareAndSet(cur, STATE_RUNNING)) return true
        }
    }

    fun requestPause(): Boolean = state.compareAndSet(STATE_RUNNING, STATE_PAUSED)

    fun requestResume(): Boolean = state.compareAndSet(STATE_PAUSED, STATE_RUNNING)

    fun requestCancel(): Boolean {
        while (true) {
            val cur = state.get()
            if (cur == STATE_COMPLETED || cur == STATE_FAILED) return false
            if (cur == STATE_CANCELLED) return true
            if (state.compareAndSet(cur, STATE_CANCELLED)) return true
        }
    }

    fun markCompleted(): Boolean {
        while (true) {
            val cur = state.get()
            if (cur == STATE_CANCELLED || cur == STATE_FAILED) return false
            if (state.compareAndSet(cur, STATE_COMPLETED)) return true
        }
    }

    fun markFailed(): Boolean {
        while (true) {
            val cur = state.get()
            if (cur == STATE_CANCELLED || cur == STATE_COMPLETED) return false
            if (state.compareAndSet(cur, STATE_FAILED)) return true
        }
    }
}

/**
 * Phase 4 Native C++20 Offline Export Engine Bridge.
 *
 * Activated strictly when `NativeEngineConfig.USE_NATIVE_ENGINE == true`. Shares the exact same
 * unified GLES 3.0 render graph (`NativeGlCompositor::renderFrame` with preview downscaling
 * bypassed), C++ keyframe/animation evaluator, unlimited `libswresample` offline audio mixer +
 * FFmpeg AAC encoder, NDK `AMediaCodec` surface-input video encoder, and FFmpeg `libavformat` MP4
 * muxer (`+faststart`, `avcC`/`hvcC`, display matrix rotation).
 *
 * Reuses existing [ExportCapabilities], [ExportVerifier], and [ExportMediaStoreWriter] verbatim.
 */
class NativeExportEngine(private val context: Context) {

    companion object {
        private const val TAG = "FLOWCUT_NATIVE_EXPORT"
        private const val POLL_INTERVAL_MS = 80L
        private const val PACING_EVAL_INTERVAL_MS = 1600L
        private const val MEMORY_TRIM_COOLDOWN_MS = 4000L
    }

    private val lifecycle = NativeExportLifecycleMachine()
    private val activeExportHandle = AtomicLong(0L)
    private val overlayUploader = NativeOverlayTextureUploader(context.applicationContext)

    fun pause(): Boolean {
        if (!lifecycle.requestPause()) return false
        val handle = activeExportHandle.get()
        if (handle != 0L) {
            NativeEngineBridge.exportPause(handle)
        }
        return true
    }

    fun resume(): Boolean {
        if (!lifecycle.requestResume()) return false
        val handle = activeExportHandle.get()
        if (handle != 0L) {
            NativeEngineBridge.exportResume(handle)
        }
        return true
    }

    fun isPaused(): Boolean = lifecycle.isPaused()

    fun cancel() {
        lifecycle.requestCancel()
        val handle = activeExportHandle.get()
        if (handle != 0L) {
            NativeEngineBridge.exportCancel(handle)
        }
    }

    suspend fun export(
        snapshot: TimelineSnapshot,
        spec: OutputSpec,
        explicitBitrateBps: Int? = null,
        allowSoftware: Boolean = false,
        softwareOnly: Boolean = false,
        excludedCodecNames: Set<String> = emptySet(),
        lowMemoryMode: Boolean = false,
        renderState: ExportRenderState = ExportRenderState.captureFromRenderStateStore(),
        deviceProfile: DeviceProfile? = null,
        onEncoderSelected: (ExportCapabilities.Choice) -> Unit = {},
        onVerified: (ExportVerificationResult) -> Unit = {},
        onProgressSnapshot: (ExportProgressSnapshot) -> Unit = {},
        onProgress: (Float) -> Unit
    ): Uri = withContext(Dispatchers.IO) {
        if (lifecycle.isCancelled()) {
            throw CancellationException("Export cancelled.")
        }
        if (snapshot.project.clips.isEmpty() || snapshot.totalMs <= 0L) {
            throw IllegalStateException("No clips available for export")
        }
        if (!NativeEngineBridge.isNativeLibraryLoaded) {
            throw IllegalStateException("Native C++ export library failed to load")
        }

        // 1. Resolve encoder candidate using existing ExportCapabilities (strictly excluding *.secure)
        val candidates = ExportCapabilities()
            .findAll(
                spec = spec,
                allowSoftware = allowSoftware,
                softwareOnly = softwareOnly,
                excludedCodecNames = excludedCodecNames
            )
            .filterNot { NativeExportPolicy.isSecureCodecName(it.codecName) }

        val choice = candidates.firstOrNull()
            ?: throw UnsupportedOperationException(
                "No non-secure encoder candidate for ${spec.key()} (allowSoftware=$allowSoftware, softwareOnly=$softwareOnly)"
            )
        onEncoderSelected(choice)

        val requestedBps = explicitBitrateBps ?: BitrateTable.videoBps(
            w = choice.displayWidth,
            h = choice.displayHeight,
            fps = spec.fps,
            q = spec.quality,
            codec = spec.codec
        )

        val mergedOverlays = collectExportOverlays(renderState)
        val hasPipLayers = mergedOverlays.any { it.type == LayerType.VIDEO && it.mediaPath.isNotBlank() && it.isValid() }

        val isThermallyThrottled = try {
            val pm = context.getSystemService(PowerManager::class.java)
            pm != null && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        } catch (_: Throwable) {
            false
        }

        val passConfig = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = choice,
            requestedBitrateBps = requestedBps,
            allowSoftware = allowSoftware,
            softwareOnly = softwareOnly,
            lowMemoryMode = lowMemoryMode,
            deviceProfile = deviceProfile,
            hasPipLayers = hasPipLayers,
            isThermallyThrottled = isThermallyThrottled
        )

        val totalFrames = ((snapshot.totalMs.toDouble() * passConfig.fps.toDouble()) / 1000.0)
            .roundToInt()
            .coerceAtLeast(1)
        val tracker = ExportProgressTracker(totalFrames, SystemClock.elapsedRealtime())
        fun emitSnapshot(snap: ExportProgressSnapshot) {
            if (!lifecycle.isCancelled()) {
                onProgressSnapshot(snap)
                onProgress(snap.progress)
            }
        }
        emitSnapshot(tracker.onPreparing(0.25f))

        // 2. Build immutable v4 TimelineSnapshot matching Preview WYSIWYG 1-to-1
        val nativeSnapshot = buildNativeSnapshot(
            snapshot = snapshot,
            overlays = mergedOverlays,
            displayWidth = passConfig.displayWidth,
            displayHeight = passConfig.displayHeight,
            fps = passConfig.fps,
            renderState = renderState
        )
        val (directBuf, byteLength) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(nativeSnapshot)

        val tempFile = File(
            context.cacheDir,
            "flowcut_native_export_${System.currentTimeMillis()}_${passConfig.retryPass}.mp4"
        )
        val validation = NativeExportPolicy.validateExportConfig(tempFile.absolutePath, passConfig)
        if (!validation.valid) {
            throw IllegalArgumentException(validation.reason ?: "Invalid native export configuration")
        }

        val exportHandle = NativeEngineBridge.createExportSession()
        if (exportHandle == 0L) {
            throw IllegalStateException("Failed to allocate native C++ export session")
        }
        activeExportHandle.set(exportHandle)

        var activeEncoderName = passConfig.preferredEncoderName.ifBlank { choice.codecName }
        var activeEncoderIsHw = !passConfig.forceSoftwareEncode && choice.hardware
        val hasAudioTracks = nativeSnapshot.audioItems.any {
            !it.muted && (it.volume > 0.0001f || it.volumeKeyframes.any { kf -> kf.volume > 0.0001f })
        }

        try {
            if (!lifecycle.beginRun()) {
                throw CancellationException("Export cancelled.")
            }

            // 3. Push immutable TimelineSnapshot v4 to isolated C++ export session
            if (!NativeEngineBridge.exportApplySnapshot(exportHandle, directBuf, byteLength)) {
                throw IllegalStateException("Failed to apply TimelineSnapshot to native export session")
            }
            emitSnapshot(tracker.onPreparing(0.55f))

            // 4. Register all unique media FDs (Main clips, PiP clips, still/freeze clips).
            //    C++ ::dup()s every FD immediately, so each Kotlin PFD closes right away (zero leaks).
            val uniqueMediaUris = LinkedHashSet<String>()
            nativeSnapshot.mainClips.forEach { if (it.mediaUri.isNotBlank()) uniqueMediaUris.add(it.mediaUri) }
            nativeSnapshot.overlayClips.forEach { if (it.mediaUri.isNotBlank()) uniqueMediaUris.add(it.mediaUri) }
            for (uriStr in uniqueMediaUris) {
                if (lifecycle.isCancelled()) throw CancellationException("Export cancelled.")
                openReadOnlyFd(uriStr)?.use { pfd ->
                    val len = pfd.statSize.takeIf { it > 0L } ?: -1L
                    NativeEngineBridge.exportRegisterMediaFd(exportHandle, uriStr, pfd.fd, len)
                }
            }

            // 5. Configure unlimited offline audio tracks (Main + PiP + LayerType.AUDIO)
            //    Deduplicate Kotlin PFDs by canonical URI so 50+ split clips from 3 files open only 3 PFDs.
            if (hasAudioTracks) {
                NativeUriFdDeduplicator<ParcelFileDescriptor> { uri -> openReadOnlyFd(uri) }.use { fdPool ->
                    val audioSpecs = ArrayList<NativeAudioTrackSpec>(nativeSnapshot.audioItems.size)
                    for (item in nativeSnapshot.audioItems) {
                        val hasPositiveGain = item.volume > 0.0001f || item.volumeKeyframes.any { it.volume > 0.0001f }
                        if (item.muted || !hasPositiveGain || item.mediaUri.isBlank()) continue
                        val pfd = fdPool.acquire(item.mediaUri) ?: continue
                        val len = pfd.statSize.takeIf { it > 0L } ?: -1L
                        audioSpecs.add(
                            NativeAudioTrackSpec(
                                fd = pfd.fd,
                                length = len,
                                timelineStartUs = item.timelineStartUs,
                                timelineEndUs = item.timelineEndUs,
                                sourceInUs = item.sourceStartUs,
                                volume = item.volume,
                                muted = item.muted,
                                fadeInUs = item.fadeInUs,
                                fadeOutUs = item.fadeOutUs,
                                speed = item.speed,
                                trackKind = item.trackKind,
                                audioDsp = item.audioDsp,
                                volumeKeyframes = item.volumeKeyframes,
                                itemId = item.stableKey
                            )
                        )
                    }
                    if (audioSpecs.isNotEmpty()) {
                        NativeEngineBridge.exportConfigureAudioTracks(exportHandle, audioSpecs)
                    }
                }
            }

            // 6. Rasterize & upload full-export-resolution Text/Sticker/Image overlays once (0 per-frame GC)
            overlayUploader.uploadToExportSession(
                exportHandle = exportHandle,
                overlays = mergedOverlays,
                maxBitmapDimPx = passConfig.overlayMaxBitmapDimPx
            )
            emitSnapshot(tracker.onPreparing(0.95f))

            if (lifecycle.isCancelled()) {
                throw CancellationException("Export cancelled.")
            }

            // 7. Start native C++ offline export worker
            val started = NativeEngineBridge.exportStart(
                exportHandle = exportHandle,
                outputPath = tempFile.absolutePath,
                width = passConfig.encodeWidth,
                height = passConfig.encodeHeight,
                displayWidth = passConfig.displayWidth,
                displayHeight = passConfig.displayHeight,
                fps = passConfig.fps,
                videoCodecId = passConfig.videoCodecId,
                videoBitrateBps = passConfig.videoBitrateBps,
                audioBitrateBps = passConfig.audioBitrateBps,
                retryPass = passConfig.retryPass,
                encodeRotationDegrees = passConfig.encodeRotationDegrees,
                preferredEncoderName = passConfig.preferredEncoderName,
                forceSoftwareDecode = passConfig.forceSoftwareDecode,
                forceSoftwareEncode = passConfig.forceSoftwareEncode,
                supportsVbr = passConfig.supportsVbr,
                profile = passConfig.profile,
                level = passConfig.level,
                thermalPaceDelayMs = passConfig.thermalPaceDelayMs,
                lowMemoryMode = passConfig.lowMemoryMode,
                enableAudio = hasAudioTracks
            )
            if (!started) {
                throw IllegalStateException("Native C++ export session rejected start()")
            }
            if (lifecycle.isPaused()) {
                NativeEngineBridge.exportPause(exportHandle)
            }

            emitSnapshot(tracker.onRenderStarted(SystemClock.elapsedRealtime()))

            // 8. Non-blocking coroutine poll loop using suspending delay()
            val effectiveProfile = deviceProfile ?: try {
                DeviceCapabilityStore.getOrInitialize(context).profile
            } catch (_: Throwable) {
                DeviceCapabilityStore.currentProfile()
            }
            val isHighResExport = passConfig.displayWidth >= 1440 || passConfig.displayHeight >= 1440
            var lastPacingEvalMs = 0L
            var lastHeadroomSampleMs = 0L
            var lastHeadroomValue = Float.NaN
            var lastMemTrimMs = 0L
            var lastAppliedPaceDelayMs = passConfig.thermalPaceDelayMs
            var wasPaused = false
            var lastReportedFrames = -1
            var finalState = NativeExportProgressState()

            while (true) {
                if (lifecycle.isCancelled()) {
                    NativeEngineBridge.exportCancel(exportHandle)
                }

                val poll = NativeEngineBridge.exportPollProgress(exportHandle)
                finalState = poll
                val nowMs = SystemClock.elapsedRealtime()

                if (poll.state == NativeExportProgressState.STATE_RUNNING &&
                    (nowMs - lastPacingEvalMs) >= PACING_EVAL_INTERVAL_MS
                ) {
                    lastPacingEvalMs = nowMs
                    val sampleHeadroom = (nowMs - lastHeadroomSampleMs) >= 10_000L
                    val signals = sampleExportRuntimeSignals(
                        sampleHeadroomNow = sampleHeadroom,
                        cachedHeadroom = lastHeadroomValue
                    )
                    if (sampleHeadroom) {
                        lastHeadroomSampleMs = nowMs
                        lastHeadroomValue = signals.thermalHeadroom
                    }
                    val decision = ExportDevicePolicy.evaluatePacing(
                        profile = effectiveProfile,
                        signals = signals,
                        isHardwareEncoder = activeEncoderIsHw,
                        isHighRes = isHighResExport
                    )
                    val targetDelayMs = NativeExportPolicy.resolveLivePaceDelayMs(
                        basePassDelayMs = passConfig.thermalPaceDelayMs,
                        decision = decision
                    )
                    if (targetDelayMs != lastAppliedPaceDelayMs) {
                        lastAppliedPaceDelayMs = targetDelayMs
                        NativeEngineBridge.exportSetThermalPaceDelayMs(exportHandle, targetDelayMs)
                    }
                    if ((decision.shouldTrimCaches || decision.shouldFlushGpu) &&
                        (nowMs - lastMemTrimMs) >= MEMORY_TRIM_COOLDOWN_MS
                    ) {
                        lastMemTrimMs = nowMs
                        NativeEngineBridge.exportTrimMemory(exportHandle, if (decision.shouldFlushGpu) 2 else 1)
                    }
                }

                when (poll.state) {
                    NativeExportProgressState.STATE_PAUSED -> {
                        if (!wasPaused) {
                            wasPaused = true
                            emitSnapshot(tracker.onPaused(nowMs))
                        }
                    }
                    NativeExportProgressState.STATE_RUNNING -> {
                        if (wasPaused) {
                            wasPaused = false
                            emitSnapshot(tracker.onResumed(nowMs))
                        }
                        val frames = poll.renderedFrames.toInt().coerceIn(0, totalFrames)
                        if (frames != lastReportedFrames) {
                            lastReportedFrames = frames
                            emitSnapshot(tracker.onFrameCompleted(frames, nowMs))
                        } else if (frames >= totalFrames && poll.progress >= 0.96f) {
                            emitSnapshot(tracker.onFinalizing(0.5f))
                        }
                    }
                    NativeExportProgressState.STATE_COMPLETED -> {
                        if (poll.activeEncoderName.isNotBlank()) {
                            activeEncoderName = poll.activeEncoderName
                            activeEncoderIsHw = poll.activeEncoderIsHardware
                        }
                        emitSnapshot(tracker.onFinalizing(1.0f))
                        break
                    }
                    NativeExportProgressState.STATE_CANCELLED -> {
                        throw CancellationException("Export cancelled.")
                    }
                    NativeExportProgressState.STATE_FAILED -> {
                        lifecycle.markFailed()
                        val err = poll.errorMessage.ifBlank {
                            "Native C++ export failed (code=${poll.errorCode})"
                        }
                        throw IllegalStateException(err)
                    }
                }

                delay(POLL_INTERVAL_MS)
            }

            if (lifecycle.isCancelled()) {
                throw CancellationException("Export cancelled.")
            }

            // 9. Authoritative MP4 verification via existing ExportVerifier before Gallery publish
            emitSnapshot(tracker.onVerifying())
            val verification = ExportVerifier.verifyFile(
                file = tempFile,
                requestedSpec = spec,
                expectedWidth = passConfig.displayWidth,
                expectedHeight = passConfig.displayHeight,
                codecName = activeEncoderName,
                isHardwareEncoded = activeEncoderIsHw,
                expectAudioTrack = hasAudioTracks
            )
            onVerified(verification)
            if (!verification.passed) {
                throw ExportVerificationException(verification)
            }

            if (lifecycle.isCancelled()) {
                throw CancellationException("Export cancelled.")
            }

            // 10. Publish finalized MP4 to Android Gallery via existing ExportMediaStoreWriter
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val displayName = "FlowCut_$stamp.mp4"
            val copyBufSize = if (passConfig.lowMemoryMode) 64 * 1024 else 256 * 1024
            val publishedUri = ExportMediaStoreWriter.publishMp4(
                context = context,
                sourceFile = tempFile,
                displayName = displayName,
                copyBufferSizeBytes = copyBufSize,
                isCancelled = { lifecycle.isCancelled() },
                onBytesCopied = { copied, total ->
                    emitSnapshot(tracker.onSaving(copied, total))
                }
            )

            lifecycle.markCompleted()
            emitSnapshot(tracker.onCompleted())
            Log.i(
                TAG,
                "Native C++ export completed: ${verification.summaryLabel()} encoder=$activeEncoderName " +
                    "vPkts=${finalState.encodedVideoPackets} aPkts=${finalState.encodedAudioPackets}"
            )
            publishedUri
        } finally {
            activeExportHandle.set(0L)
            NativeEngineBridge.destroyExportSession(exportHandle)
            try {
                NativeQuirkTelemetrySync.shared.ingestMetrics(NativeEngineBridge.getPerfMetrics(0L))
            } catch (_: Throwable) {}
            try {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            } catch (_: Throwable) {}
        }
    }

    private fun sampleExportRuntimeSignals(
        sampleHeadroomNow: Boolean,
        cachedHeadroom: Float
    ): ExportRuntimeSignals {
        val pm = try {
            context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        } catch (_: Throwable) {
            null
        }
        val thermalLevel = if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ExportDevicePolicy.mapAndroidThermalStatus(pm.currentThermalStatus)
            } catch (_: Throwable) {
                ExportThermalLevel.NORMAL
            }
        } else {
            ExportThermalLevel.NORMAL
        }
        val headroom = if (sampleHeadroomNow && pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                pm.getThermalHeadroom(10)
            } catch (_: Throwable) {
                Float.NaN
            }
        } else {
            cachedHeadroom
        }
        val powerSave = try {
            pm?.isPowerSaveMode == true
        } catch (_: Throwable) {
            false
        }

        var availableRamMb = 2048L
        var isLowMemory = false
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val memInfo = ActivityManager.MemoryInfo()
                am.getMemoryInfo(memInfo)
                availableRamMb = (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L)
                isLowMemory = memInfo.lowMemory
            }
        } catch (_: Throwable) {
        }

        var batteryPct = 100
        var isCharging = false
        try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            if (bm != null) {
                val cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (cap in 0..100) {
                    batteryPct = cap
                }
                isCharging = bm.isCharging
            }
        } catch (_: Throwable) {
        }

        return ExportRuntimeSignals(
            availableRamMb = availableRamMb,
            isLowMemory = isLowMemory,
            thermalLevel = thermalLevel,
            thermalHeadroom = headroom,
            batteryPercent = batteryPct,
            isPowerSaveMode = powerSave,
            isCharging = isCharging
        )
    }

    private fun collectExportOverlays(renderState: ExportRenderState): List<OverlayItem> {
        val byId = LinkedHashMap<String, OverlayItem>()
        for (item in renderState.layerPlan.items) {
            if (item.isValid()) {
                byId[item.id] = item
            }
        }
        for (aud in renderState.audioOverlays) {
            if (aud.isValid() && !byId.containsKey(aud.id)) {
                byId[aud.id] = aud
            }
        }
        return ArrayList(byId.values)
    }

    private fun buildNativeSnapshot(
        snapshot: TimelineSnapshot,
        overlays: List<OverlayItem>,
        displayWidth: Int,
        displayHeight: Int,
        fps: Int,
        renderState: ExportRenderState
    ): NativeTimelineSnapshotData {
        val coreClips = snapshot.project.clips
        val modelClips = ArrayList<ModelClip>(coreClips.size)
        val timeMaps = LinkedHashMap<String, com.flowcut.app.core.time.TimeMap>(coreClips.size)
        for (c in coreClips) {
            modelClips.add(
                ModelClip(
                    id = c.id,
                    path = c.path,
                    durationMs = c.durationMs,
                    width = c.width,
                    height = c.height,
                    rotation = c.rotation,
                    frameRate = c.frameRate,
                    renderParams = c.renderParams,
                    isStill = c.isStill
                )
            )
            timeMaps[c.id] = c.map()
        }

        val modelTransitions = snapshot.project.transitions.map { t ->
            val mappedType = try {
                ModelTransitionType.valueOf(t.type.name)
            } catch (_: Throwable) {
                ModelTransitionType.NONE
            }
            ModelTransition(type = mappedType, durationMs = t.durationMs)
        }

        val aspectRatio = if (displayWidth > 0 && displayHeight > 0) {
            displayWidth.toFloat() / displayHeight.toFloat()
        } else {
            16f / 9f
        }

        val clipTimeSegments = NativeTimelineSnapshotMapper.buildClipTimeSegments(
            clips = modelClips,
            clipTimeMaps = timeMaps,
            clipSpeedCurves = renderState.clipSpeedCurves
        )

        return NativeTimelineSnapshotMapper.buildSnapshot(
            version = snapshot.version.coerceAtLeast(1L),
            clips = modelClips,
            overlays = overlays,
            aspectRatio = aspectRatio,
            clipTimeMaps = timeMaps,
            transitions = modelTransitions,
            canvasFps = fps.toFloat(),
            clipTransforms = renderState.clipTransforms,
            clipColorAdjusts = renderState.clipColorAdjusts,
            clipBackgrounds = renderState.clipBackgrounds,
            clipChromaKeys = renderState.clipChromaKeys,
            liveFilterOverrides = renderState.liveFilterOverrides,
            junctionTransitionTypes = renderState.junctionTransitionTypes,
            clipVolumes = renderState.clipVolumes,
            isMainTrackMuted = renderState.isMainTrackMuted,
            clipAnimations = renderState.clipAnimations,
            clipKeyframes = renderState.clipKeyframes,
            clipTimeSegments = clipTimeSegments,
            clipMasks = renderState.clipMasks,
            clipAudioDsp = renderState.clipAudioDsp,
            clipVolumeKeyframes = renderState.clipVolumeKeyframes
        )
    }

    private fun openReadOnlyFd(rawPath: String): ParcelFileDescriptor? = try {
        if (rawPath.startsWith("content://")) {
            context.contentResolver.openFileDescriptor(Uri.parse(rawPath), "r")
        } else {
            val resolved = if (rawPath.startsWith("file://")) Uri.parse(rawPath).path ?: rawPath else rawPath
            val file = File(resolved)
            if (file.exists() && file.canRead()) {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                null
            }
        }
    } catch (_: Throwable) {
        null
    }
}
