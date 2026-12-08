package com.flowcut.app.engine

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.flowcut.app.BuildConfig
import com.flowcut.app.audio.ClipAudioContributor
import com.flowcut.app.engine.perf.CodecStallException
import com.flowcut.app.engine.perf.CodecWatchdog
import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.ThermalMonitor
import com.flowcut.app.engine.proxy.ProxyStore
import com.flowcut.app.engine.export.Android16ExportCompat
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.BitrateTable
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.ExportCapabilitiesCache
import com.flowcut.app.engine.export.ExportDevicePolicy
import com.flowcut.app.engine.export.ExportEstimator
import com.flowcut.app.engine.export.ExportFrameTimeoutException
import com.flowcut.app.engine.export.ExportMediaStoreWriter
import com.flowcut.app.engine.export.ExportPauseGate
import com.flowcut.app.engine.export.ExportPhase
import com.flowcut.app.engine.export.ExportPipDecoderManager
import com.flowcut.app.engine.export.ExportProgressSnapshot
import com.flowcut.app.engine.export.ExportProgressTracker
import com.flowcut.app.engine.export.ExportRotationFbo
import com.flowcut.app.engine.export.ExportRuntimeSignals
import com.flowcut.app.engine.export.ExportSurfaceSession
import com.flowcut.app.engine.export.FrameGate
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.core.model.map
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.model.EXPORT_BITRATE
import com.flowcut.app.model.EXPORT_FPS
import com.flowcut.app.model.EXPORT_H
import com.flowcut.app.model.EXPORT_W
import com.flowcut.app.model.ProgramTimeline
import com.flowcut.app.model.TransitionType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Resolved frame information for export frame-by-frame loop.
 */
data class ExportFrameResolution(
    val frameIndex: Int,
    val tUs: Long,
    val clipAIndex: Int,
    val sourceUsA: Long,
    val isTransition: Boolean,
    val clipBIndex: Int,
    val sourceUsB: Long,
    val transitionType: TransitionType,
    val linearP: Float,
    val easedP: Float
)

data class ExportStats(
    val totalFrames: Int = 0,
    val timeoutsA: Int = 0,
    val timeoutsB: Int = 0,
    val duplicatesA: Int = 0,
    val duplicatesB: Int = 0,
    val skippedOverlays: Int = 0,
    val elapsedMs: Long = 0L,
    val avgFps: Double = 0.0
)

class ExportEngine(private val context: Context) {

    private val isCancelled = AtomicBoolean(false)
    private val pauseGate = ExportPauseGate()
    private val activeGateA = AtomicReference<FrameGate?>(null)
    private val activeGateB = AtomicReference<FrameGate?>(null)
    var lastStats: ExportStats? = null

    fun pause(): Boolean = pauseGate.pause()

    fun resume(): Boolean = pauseGate.resume()

    fun isPaused(): Boolean = pauseGate.isPaused()

    fun cancel() {
        isCancelled.set(true)
        pauseGate.cancel()
        activeGateA.get()?.cancel()
        activeGateB.get()?.cancel()
    }

    private fun readRuntimeSignals(thermalMonitor: ThermalMonitor?): ExportRuntimeSignals {
        var availRamMb = 2048L
        var isLowMem = false
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                availRamMb = (mi.availMem / (1024L * 1024L)).coerceAtLeast(1L)
                isLowMem = mi.lowMemory
            }
        } catch (_: Throwable) {}

        val thermalLevel = ExportDevicePolicy.mapAndroidThermalStatus(thermalMonitor?.status ?: 0)
        val headroom = thermalMonitor?.headroom ?: Float.NaN

        var isPowerSave = false
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            isPowerSave = pm?.isPowerSaveMode == true
        } catch (_: Throwable) {}

        var batteryPct = 100
        var isCharging = false
        try {
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (batteryIntent != null) {
                val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                if (level >= 0 && scale > 0) {
                    batteryPct = ((level * 100) / scale).coerceIn(0, 100)
                }
                val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            }
        } catch (_: Throwable) {}

        return ExportRuntimeSignals(
            availableRamMb = availRamMb,
            isLowMemory = isLowMem,
            thermalLevel = thermalLevel,
            thermalHeadroom = headroom,
            batteryPercent = batteryPct,
            isPowerSaveMode = isPowerSave,
            isCharging = isCharging
        )
    }

    /**
     * Helper to resolve frame state during export using TimelineSnapshot and TimeMap (Rule R11).
     */
    fun resolveExportFrame(
        snapshot: TimelineSnapshot,
        frameIndex: Int,
        fps: Int = EXPORT_FPS,
        activeSet: ActiveSet = ActiveSet(snapshot.lanes.size)
    ): ExportFrameResolution = Companion.resolveExportFrame(snapshot, frameIndex, fps, activeSet)

    companion object {
        val DEFAULT_OUTPUT_SPEC = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)

        fun resolveExportFrame(
            snapshot: TimelineSnapshot,
            frameIndex: Int,
            fps: Int = EXPORT_FPS,
            activeSet: ActiveSet = ActiveSet(snapshot.lanes.size)
        ): ExportFrameResolution {
            val tUs = (frameIndex * 1_000_000L) / fps
            snapshot.resolve(tUs, activeSet)

            val clipA = if (activeSet.aIndex in snapshot.project.clips.indices) {
                snapshot.project.clips[activeSet.aIndex]
            } else null
            val sourceUsA = clipA?.map()?.sourceUs(activeSet.aLocalUs) ?: 0L

            val isTransition = activeSet.bIndex >= 0 && activeSet.bIndex in snapshot.project.clips.indices
            val clipB = if (isTransition) snapshot.project.clips[activeSet.bIndex] else null
            val sourceUsB = clipB?.map()?.sourceUs(activeSet.bLocalUs) ?: 0L

            val modelTransType = when (activeSet.type) {
                com.flowcut.app.core.model.TransitionType.NONE -> TransitionType.NONE
                com.flowcut.app.core.model.TransitionType.SLIDE -> TransitionType.SLIDE
                com.flowcut.app.core.model.TransitionType.CIRCLE -> TransitionType.CIRCLE
                com.flowcut.app.core.model.TransitionType.ZOOM -> TransitionType.ZOOM
                com.flowcut.app.core.model.TransitionType.FADE -> TransitionType.FADE
            }
            val easedP = ProgramTimeline.ease(activeSet.linearP)

            return ExportFrameResolution(
                frameIndex = frameIndex,
                tUs = tUs,
                clipAIndex = activeSet.aIndex,
                sourceUsA = sourceUsA,
                isTransition = isTransition,
                clipBIndex = if (isTransition) activeSet.bIndex else -1,
                sourceUsB = sourceUsB,
                transitionType = modelTransType,
                linearP = activeSet.linearP,
                easedP = easedP
            )
        }
    }

    suspend fun export(
        timeline: ProgramTimeline,
        width: Int = EXPORT_W,
        height: Int = EXPORT_H,
        onProgress: (Float) -> Unit
    ): Uri {
        val coreClips = timeline.project.clips.map {
            com.flowcut.app.core.model.Clip(
                id = it.id,
                path = it.path,
                durationMs = it.durationMs,
                width = it.width,
                height = it.height,
                rotation = it.rotation,
                frameRate = it.frameRate,
                renderParams = it.renderParams
            )
        }
        val coreTransitions = timeline.project.transitions.map {
            com.flowcut.app.core.model.Transition(
                type = when (it.type) {
                    TransitionType.NONE -> com.flowcut.app.core.model.TransitionType.NONE
                    TransitionType.SLIDE -> com.flowcut.app.core.model.TransitionType.SLIDE
                    TransitionType.CIRCLE -> com.flowcut.app.core.model.TransitionType.CIRCLE
                    TransitionType.ZOOM -> com.flowcut.app.core.model.TransitionType.ZOOM
                    TransitionType.FADE -> com.flowcut.app.core.model.TransitionType.FADE
                },
                durationMs = it.durationMs
            )
        }
        val snapshot = TimelineSnapshot(1L, com.flowcut.app.core.model.Project(coreClips, coreTransitions))
        return export(snapshot, width, height, onProgress = onProgress)
    }

    suspend fun export(
        timeline: ProgramTimeline,
        onProgress: (Float) -> Unit
    ): Uri = export(timeline, EXPORT_W, EXPORT_H, onProgress)

    private data class PendingSample(
        val isVideo: Boolean,
        val data: ByteArray,
        val flags: Int,
        val presentationTimeUs: Long
    )

    /**
     * Snapshot-based frame-by-frame export loop with full video + AAC audio multiplexing.
     * Muxes into a local cache file, finalizes the MP4 cleanly, and then writes to MediaStore.
     */
    suspend fun export(
        snapshot: TimelineSnapshot,
        spec: OutputSpec = DEFAULT_OUTPUT_SPEC,
        onProgress: (Float) -> Unit
    ): Uri = export(
        snapshot = snapshot,
        spec = spec,
        explicitBitrateBps = null,
        onProgress = onProgress
    )

    suspend fun export(
        snapshot: TimelineSnapshot,
        width: Int = EXPORT_W,
        height: Int = EXPORT_H,
        fps: Int = EXPORT_FPS,
        bitrateBps: Int = EXPORT_BITRATE,
        onProgress: (Float) -> Unit
    ): Uri {
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        val wSafe = width.coerceAtLeast(1)
        val hSafe = height.coerceAtLeast(1)
        val g = gcd(wSafe, hSafe)
        val aspect = Aspect(wSafe / g, hSafe / g)
        val shortSide = minOf(wSafe, hSafe)
        val spec = OutputSpec(aspect, shortSide, fps, Quality.HIGH, OutCodec.AVC)
        return export(snapshot = snapshot, spec = spec, explicitBitrateBps = bitrateBps, onProgress = onProgress)
    }

    suspend fun export(
        snapshot: TimelineSnapshot,
        spec: OutputSpec,
        explicitBitrateBps: Int?,
        allowSoftware: Boolean = true,
        softwareOnly: Boolean = false,
        excludedCodecNames: Set<String> = emptySet(),
        lowMemoryMode: Boolean = false,
        renderState: ExportRenderState = ExportRenderState.captureFromRenderStateStore(),
        deviceProfile: DeviceProfile? = null,
        onEncoderSelected: (ExportCapabilities.Choice) -> Unit = {},
        onVerified: (com.flowcut.app.engine.export.ExportVerificationResult) -> Unit = {},
        onProgressSnapshot: (ExportProgressSnapshot) -> Unit = {},
        onProgress: (Float) -> Unit
    ): Uri = withContext(Dispatchers.IO) {
        if (isCancelled.get() || pauseGate.isCancelled()) {
            throw CancellationException("Export cancelled by user")
        }

        if (snapshot.project.clips.isEmpty()) {
            error("No clips to export")
        }

        val profile = deviceProfile ?: try {
            DeviceCapabilityStore.getOrInitialize(context).profile
        } catch (_: Throwable) {
            DeviceProfile(
                sdk = Build.VERSION.SDK_INT,
                totalRamMb = 4096L,
                isLowRam = false,
                mediaPerfClass = 0,
                hwAvcEnc1080p60 = true,
                hwAvcDecInstances = 4,
                cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
            )
        }

        val capabilities = ExportCapabilitiesCache.getCapabilities()
        val candidateChoices = capabilities.findAll(
            spec = spec,
            allowSoftware = allowSoftware,
            softwareOnly = softwareOnly,
            excludedCodecNames = excludedCodecNames
        )
        if (candidateChoices.isEmpty()) {
            throw UnsupportedOperationException("No supported encoder for ${spec.key()}")
        }

        val fps = spec.fps
        val totalDurationMs = snapshot.totalMs
        val totalFrames = ExportEstimator.totalFrames(totalDurationMs, fps).toInt().coerceAtLeast(1)
        val progressTracker = ExportProgressTracker(totalFrames, SystemClock.uptimeMillis())

        var lastProgressEmitMs = 0L
        var lastEmittedPhase: ExportPhase? = null
        fun emitProgress(snap: ExportProgressSnapshot, force: Boolean = false) {
            val nowMs = SystemClock.uptimeMillis()
            val phaseChanged = snap.phase != lastEmittedPhase
            if (!force && !phaseChanged && (nowMs - lastProgressEmitMs) < 66L) {
                return
            }
            lastProgressEmitMs = nowMs
            lastEmittedPhase = snap.phase
            onProgressSnapshot(snap)
            onProgress(snap.progress)
        }
        emitProgress(progressTracker.onPreparing(0.25f), force = true)

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "FlowCut_$timestamp.mp4"

        // Step 1: Always mux into a local file first
        val tempFile = File(context.cacheDir, "flowcut_export_${System.currentTimeMillis()}_$timestamp.mp4")
        if (tempFile.exists()) {
            tempFile.delete()
        }

        var muxer: MediaMuxer? = null
        var videoEncoder: MediaCodec? = null
        var audioEncoder: MediaCodec? = null
        var encoderInputSurface: Surface? = null
        var frameCallbackThread: HandlerThread? = null
        var surfaceSession: ExportSurfaceSession? = null
        var renderer: TransitionRenderer? = null
        var rotationFbo: ExportRotationFbo? = null
        var overlayTextureCache: OverlayTextureCache? = null
        var exportPipDecoderManager: ExportPipDecoderManager? = null
        var surfaceTextureA: SurfaceTexture? = null
        var surfaceTextureB: SurfaceTexture? = null
        var frameSourceA: FrameSource? = null
        var frameSourceB: FrameSource? = null
        var audioContributor: ClipAudioContributor? = null
        var thermalExec: ScheduledExecutorService? = null
        var thermalMonitor: ThermalMonitor? = null
        var exportWatchdog: CodecWatchdog? = null
        val snapshotHolder = SnapshotHolder(snapshot)
        val activeLayerSet = ActiveLayerSet()
        val exportPlan = renderState.layerPlan

        var muxerStarted = false
        var muxerReleased = false
        var previousThreadPriority: Int? = null

        val prevCanvasAspect = PreviewRenderer.canvasAspectRatio
        try {
            thermalExec = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "FlowCut-ExportThermal").apply { isDaemon = true }
            }
            thermalMonitor = ThermalMonitor(context, thermalExec).also { it.start() }

            val mux = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux

            // Step 2: Try every viable video encoder candidate in priority order (HW -> SW)
            // with 3-tier format fallback (full -> Android 11+ compatible -> minimal) per encoder
            // so 720p/1080p/2K/4K at 30/60 FPS work reliably across Qualcomm, Exynos, MediaTek, and Unisoc.
            var startedChoice: ExportCapabilities.Choice? = null
            var startedEncoder: MediaCodec? = null
            var startedSurface: Surface? = null
            var startedBitrateBps = 0
            var lastEncoderError: Throwable? = null

            for (candidate in candidateChoices) {
                if (isCancelled.get()) {
                    throw CancellationException("Export cancelled by user")
                }
                val requestedBps = explicitBitrateBps
                    ?: BitrateTable.videoBps(candidate.displayWidth, candidate.displayHeight, fps, spec.quality, spec.codec)
                val safeBps = ExportDevicePolicy.effectiveBitrateBps(profile, spec, candidate, requestedBps, lowMemoryMode = lowMemoryMode)

                val formatsToTry = if (lowMemoryMode) {
                    listOf(
                        ExportCapabilities.buildLowMemoryVideoFormat(spec, candidate, safeBps),
                        ExportCapabilities.buildMinimalVideoFormat(spec, candidate, safeBps),
                        ExportCapabilities.buildCompatibleVideoFormat(spec, candidate, safeBps)
                    )
                } else {
                    listOf(
                        ExportCapabilities.buildVideoFormat(spec, candidate, safeBps),
                        ExportCapabilities.buildCompatibleVideoFormat(spec, candidate, safeBps),
                        ExportCapabilities.buildMinimalVideoFormat(spec, candidate, safeBps),
                        ExportCapabilities.buildLowMemoryVideoFormat(spec, candidate, safeBps)
                    )
                }

                for (format in formatsToTry) {
                    var codec: MediaCodec? = null
                    var surface: Surface? = null
                    try {
                        codec = MediaCodec.createByCodecName(candidate.codecName)
                        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        surface = codec.createInputSurface()
                        codec.start()
                        startedChoice = candidate
                        startedEncoder = codec
                        startedSurface = surface
                        startedBitrateBps = safeBps
                        break
                    } catch (e: Throwable) {
                        lastEncoderError = e
                        try { surface?.release() } catch (_: Throwable) {}
                        try { codec?.release() } catch (_: Throwable) {}
                    }
                }
                if (startedEncoder != null) break
            }

            val choice = startedChoice
                ?: throw IllegalStateException(
                    "Unable to initialize video encoder for ${spec.key()}: ${lastEncoderError?.message ?: "unknown error"}",
                    lastEncoderError
                )
            val vEnc = startedEncoder!!
            val inputSurface = startedSurface!!
            videoEncoder = vEnc
            encoderInputSurface = inputSurface
            val encodeWidth = choice.width
            val encodeHeight = choice.height
            val width = choice.displayWidth
            val height = choice.displayHeight
            val isHighResExport = minOf(width, height) >= 1440
            val bitrateBps = startedBitrateBps
            mux.setOrientationHint(choice.encodeRotationDegrees)
            onEncoderSelected(choice)

            val initialSignals = readRuntimeSignals(thermalMonitor)
            val runtimePlan = ExportDevicePolicy.buildRuntimePlan(
                profile = profile,
                spec = spec,
                signals = initialSignals,
                isHardwareEncoder = choice.hardware,
                lowMemoryMode = lowMemoryMode
            )
            // Always keep the export worker at background CPU priority so the Main Thread,
            // RenderThread, Pause/Resume buttons, and Cancel dialog stay responsive on all devices.
            try {
                previousThreadPriority = Process.getThreadPriority(Process.myTid())
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: Throwable) {}

            val exportPipMaxDim = runtimePlan.pipMaxDim
            val audioContrib = ClipAudioContributor(
                snapshotHolder = snapshotHolder,
                exportRenderState = renderState,
                exportMaxOverlayDecoders = runtimePlan.maxAudioOverlayDecoders
            )
            audioContributor = audioContrib

            if (BuildConfig.DEBUG) {
                try {
                    val isHw = choice.hardware
                    val mime = if (spec.codec == OutCodec.AVC) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
                    Log.d(
                        "CODEC",
                        "Video encoder started: name=${choice.codecName}, isHardwareAccelerated=$isHw, mime=$mime, encode=${encodeWidth}x${encodeHeight}, display=${width}x${height}, rot=${choice.encodeRotationDegrees}, fps=$fps, bitrate=$bitrateBps, tier=${runtimePlan.tier}, texBudgetMb=${runtimePlan.overlayTexBudgetMb}, pipMaxDim=$exportPipMaxDim"
                    )
                } catch (_: Throwable) {}
            }

            // Step 3: Configure AAC audio encoder (48kHz, stereo) with Android 11-16 format & Codec2 fallback
            var startedAudioEncoder: MediaCodec? = null
            var lastAudioError: Throwable? = null
            val audioFormatsToTry = ExportCapabilities.buildAudioFormats(runtimePlan.audioBitrateBps)
            for (audioFormat in audioFormatsToTry) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    codec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.start()
                    startedAudioEncoder = codec
                    break
                } catch (e: Throwable) {
                    lastAudioError = e
                    try { codec?.release() } catch (_: Throwable) {}
                }
            }
            if (startedAudioEncoder == null) {
                for (aacCodecName in capabilities.discoverAacEncoderNames()) {
                    for (audioFormat in audioFormatsToTry) {
                        var codec: MediaCodec? = null
                        try {
                            codec = MediaCodec.createByCodecName(aacCodecName)
                            codec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            codec.start()
                            startedAudioEncoder = codec
                            break
                        } catch (e: Throwable) {
                            lastAudioError = e
                            try { codec?.release() } catch (_: Throwable) {}
                        }
                    }
                    if (startedAudioEncoder != null) break
                }
            }
            val aEnc = startedAudioEncoder
                ?: throw IllegalStateException(
                    "Unable to initialize AAC audio encoder: ${lastAudioError?.message ?: "unknown error"}",
                    lastAudioError
                )
            audioEncoder = aEnc

            if (BuildConfig.DEBUG) {
                try {
                    val isHw = aEnc.codecInfo.isHardwareAccelerated
                    Log.d(
                        "CODEC",
                        "Audio encoder started: name=${aEnc.name}, isHardwareAccelerated=$isHw, sampleRate=48000, channels=2, bitrate=${runtimePlan.audioBitrateBps}"
                    )
                } catch (_: Throwable) {}
            }

            // Step 4: Setup dedicated EGL surface session onto encoder's input surface (Android 11-16 ANGLE/Vulkan safe)
            val eglSession = ExportSurfaceSession.create(inputSurface)
            surfaceSession = eglSession
            emitProgress(progressTracker.onPreparing(0.75f))
            val exportAspect = (width.toFloat() / height.toFloat()).coerceAtLeast(0.01f)
            PreviewRenderer.setCanvasAspectRatio(exportAspect)
            TransitionRenderer.canvasAspect = exportAspect
            GLES30.glViewport(0, 0, width, height)
            // Step 5: Setup TransitionRenderer and SurfaceTextures
            val rnd = TransitionRenderer(context.cacheDir)
            renderer = rnd
            rnd.init()
            if (choice.encodeRotationDegrees != 0) {
                rotationFbo = ExportRotationFbo(
                    displayWidth = width,
                    displayHeight = height,
                    orientationHintDegrees = choice.encodeRotationDegrees,
                    fboPool = rnd.fboPool
                ).apply {
                    init()
                }
            }
            // Precompile all shaders (GradeEffect, Transition, Overlay, Mosaic) and lift the
            // per-frame lazy-compile budget so Frame 0 never drops filters, text, stickers, PIP, or mosaic.
            rnd.precompileAllPrograms()
            val otc = OverlayTextureCache(
                proxyStore = OverlayTextureCache.defaultProxyStore ?: ProxyStore(context),
                pipDecodeThreads = 1
            ).apply {
                maxByteBudget = runtimePlan.overlayTexBudgetMb * 1024L * 1024L
                bakeScale = runtimePlan.textBakeScale
            }
            overlayTextureCache = otc
            val animEvaluator = AnimatedTransformEvaluator()

            val gateA = FrameGate()
            val gateB = FrameGate()
            activeGateA.set(gateA)
            activeGateB.set(gateB)

            val watchdogThresholdMs = if (!choice.hardware || lowMemoryMode) {
                CodecWatchdog.EXPORT_SW_LOW_MEM_STALL_THRESHOLD_MS
            } else {
                CodecWatchdog.EXPORT_HW_STALL_THRESHOLD_MS
            }
            val watchdog = CodecWatchdog(
                name = "export_${choice.codecName}",
                initialThresholdMs = watchdogThresholdMs,
                clockMs = SystemClock::uptimeMillis,
                onStall = { stalledMs ->
                    Log.w(
                        "EXPORT",
                        "CodecWatchdog tripped during export (codec=${choice.codecName}, hw=${choice.hardware}, lowMem=$lowMemoryMode, stalledMs=${stalledMs}ms)"
                    )
                    gateA.cancel()
                    gateB.cancel()
                }
            )
            exportWatchdog = watchdog

            fun checkExportWatchdog(stage: String) {
                if (watchdog.evaluateNow()) {
                    throw CodecStallException(
                        stage = stage,
                        stalledMs = watchdog.lastStalledDurationMs.coerceAtLeast(watchdog.thresholdMs),
                        codecName = choice.codecName
                    )
                }
            }

            val cbThread = HandlerThread("FlowCut-ExportFrameCb").apply { start() }
            frameCallbackThread = cbThread
            val cbHandler = Handler(cbThread.looper)

            val pipDecoderManager = ExportPipDecoderManager.createDefault(
                matrix = DeviceCapabilityMatrix.resolve(profile),
                softwareOnly = softwareOnly,
                lowMemoryMode = lowMemoryMode,
                callbackHandler = cbHandler,
                isCancelled = { isCancelled.get() }
            )
            exportPipDecoderManager = pipDecoderManager

            val stA = SurfaceTexture(rnd.textureIdA()).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener({
                    gateA.signal()
                }, cbHandler)
            }
            val stB = SurfaceTexture(rnd.textureIdB()).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener({
                    gateB.signal()
                }, cbHandler)
            }
            surfaceTextureA = stA
            surfaceTextureB = stB

            val matA = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val matB = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val rawMatA = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val rawMatB = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val cropA = FloatArray(2) { 1f }
            val cropB = FloatArray(2) { 1f }
            val scissorRect = IntArray(4)
            val activeSet = ActiveSet(snapshot.lanes.size)

            val adjA0 = FloatArray(4)
            val adjA1 = FloatArray(4)
            val adjA2 = FloatArray(4)
            val adjB0 = FloatArray(4)
            val adjB1 = FloatArray(4)
            val adjB2 = FloatArray(4)
            val texelSize = floatArrayOf(1.0f / width.toFloat(), 1.0f / height.toFloat())

            val fgNormMatA = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val fgNormMatB = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val bgNormMat = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val cropUvMat = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val mosaicVideoMat = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val bgMatA = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val bgMatB = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val bgParamsA = FloatArray(4)
            val bgParamsB = FloatArray(4)

            val drawSpec = DrawSpec()

            var currentAIndex = -1
            var currentBIndex = -1

            var timeoutsA = 0
            var timeoutsB = 0
            var duplicatesA = 0
            var duplicatesB = 0
            var skippedOverlays = 0
            val exportStartTimeMs = SystemClock.uptimeMillis()

            var videoTrackIndex = -1
            var audioTrackIndex = -1
            val pendingSamples = mutableListOf<PendingSample>()
            var pendingSamplesBytes = 0L
            var lastVideoPtsUs = -1L
            var lastAudioPtsUs = -1L

            val muxerWriteInfo = MediaCodec.BufferInfo()

            fun flushPendingSamples(includeAudio: Boolean) {
                if (pendingSamples.isEmpty()) return
                val maxPendingBytes = pendingSamples.maxOf { it.data.size }.coerceAtLeast(64 * 1024)
                val sampleBuf = ByteBuffer.allocateDirect(maxPendingBytes)
                val sampleInfo = MediaCodec.BufferInfo()
                for (pending in pendingSamples) {
                    if (!pending.isVideo && !includeAudio) continue
                    val trackIdx = if (pending.isVideo) videoTrackIndex else audioTrackIndex
                    if (trackIdx < 0) continue
                    sampleBuf.clear()
                    sampleBuf.put(pending.data)
                    sampleBuf.flip()
                    val cleanFlags = Android16ExportCompat.sanitizeMuxerSampleFlags(pending.flags)
                    sampleInfo.set(0, pending.data.size, pending.presentationTimeUs, cleanFlags)
                    mux.writeSampleData(trackIdx, sampleBuf, sampleInfo)
                }
                pendingSamples.clear()
                pendingSamplesBytes = 0L
            }

            fun checkStartMuxer() {
                if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
                    mux.start()
                    muxerStarted = true
                    flushPendingSamples(includeAudio = true)
                }
            }

            fun writeOutputSample(isVideo: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    return
                }
                if (info.size <= 0) {
                    return
                }

                if (isVideo) {
                    if (info.presentationTimeUs <= lastVideoPtsUs) {
                        info.presentationTimeUs = lastVideoPtsUs + 100L
                    }
                    if (info.presentationTimeUs < 0L) {
                        info.presentationTimeUs = 0L
                    }
                    lastVideoPtsUs = info.presentationTimeUs
                } else {
                    if (info.presentationTimeUs <= lastAudioPtsUs) {
                        info.presentationTimeUs = lastAudioPtsUs + 100L
                    }
                    if (info.presentationTimeUs < 0L) {
                        info.presentationTimeUs = 0L
                    }
                    lastAudioPtsUs = info.presentationTimeUs
                }

                val cleanFlags = Android16ExportCompat.sanitizeMuxerSampleFlags(info.flags)
                if (muxerStarted) {
                    val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
                    if (trackIdx >= 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        muxerWriteInfo.set(info.offset, info.size, info.presentationTimeUs, cleanFlags)
                        mux.writeSampleData(trackIdx, buffer, muxerWriteInfo)
                    }
                } else {
                    val data = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(data)
                    pendingSamples.add(
                        PendingSample(
                            isVideo = isVideo,
                            data = data,
                            flags = cleanFlags,
                            presentationTimeUs = info.presentationTimeUs
                        )
                    )
                    pendingSamplesBytes += data.size.toLong()
                }
                watchdog.markProgress()
            }

            val videoDrainInfo = MediaCodec.BufferInfo()
            val audioDrainInfo = MediaCodec.BufferInfo()
            val maxAudioFramesPerVideoFrame = (48000 / fps.coerceAtLeast(1)) + 8
            var reusablePcmFloats = FloatArray(maxAudioFramesPerVideoFrame * 2)
            var reusablePcmBytes = ByteArray(maxAudioFramesPerVideoFrame * 4)

            fun drainVideo(endOfStream: Boolean) {
                val timeoutUs = if (endOfStream) 10_000L else 0L
                val maxEosTries = if (!choice.hardware || isHighResExport) 3000 else 1000
                var triesWithoutOutput = 0
                while (true) {
                    if (endOfStream && isCancelled.get()) {
                        throw CancellationException("Export cancelled by user")
                    }
                    val status = vEnc.dequeueOutputBuffer(videoDrainInfo, timeoutUs)
                    if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                        checkExportWatchdog("video_eos_drain")
                        triesWithoutOutput++
                        if (triesWithoutOutput > maxEosTries) break
                    } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        watchdog.markProgress()
                        // Android 16 Codec2 encoders can emit a second INFO_OUTPUT_FORMAT_CHANGED
                        // (e.g. color aspect updates). Ignore once the track is already registered.
                        if (videoTrackIndex < 0 && !muxerStarted) {
                            videoTrackIndex = mux.addTrack(vEnc.outputFormat)
                            checkStartMuxer()
                        } else {
                            Log.w("EXPORT", "Ignoring duplicate video INFO_OUTPUT_FORMAT_CHANGED after track add")
                        }
                    } else if (status >= 0) {
                        triesWithoutOutput = 0
                        watchdog.markProgress()
                        val outBuf = vEnc.getOutputBuffer(status)
                        if (outBuf != null) {
                            writeOutputSample(isVideo = true, buffer = outBuf, info = videoDrainInfo)
                        }
                        vEnc.releaseOutputBuffer(status, false)
                        if ((videoDrainInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }

            fun drainAudio(endOfStream: Boolean, pollTimeoutUs: Long = 0L) {
                val timeoutUs = if (endOfStream) 10_000L else pollTimeoutUs
                var triesWithoutOutput = 0
                while (true) {
                    if (endOfStream && isCancelled.get()) {
                        throw CancellationException("Export cancelled by user")
                    }
                    val status = aEnc.dequeueOutputBuffer(audioDrainInfo, timeoutUs)
                    if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                        checkExportWatchdog("audio_eos_drain")
                        triesWithoutOutput++
                        if (triesWithoutOutput > 500) break
                    } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        watchdog.markProgress()
                        if (audioTrackIndex < 0 && !muxerStarted) {
                            audioTrackIndex = mux.addTrack(aEnc.outputFormat)
                            checkStartMuxer()
                        } else {
                            Log.w("EXPORT", "Ignoring duplicate audio INFO_OUTPUT_FORMAT_CHANGED after track add")
                        }
                    } else if (status >= 0) {
                        triesWithoutOutput = 0
                        watchdog.markProgress()
                        val outBuf = aEnc.getOutputBuffer(status)
                        if (outBuf != null) {
                            writeOutputSample(isVideo = false, buffer = outBuf, info = audioDrainInfo)
                        }
                        aEnc.releaseOutputBuffer(status, false)
                        if ((audioDrainInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }

            fun feedAudioInput(data: ByteArray, length: Int, isEos: Boolean, ptsUs: Long) {
                var offset = 0
                var remaining = length
                var eosQueued = !isEos
                var stalledRetries = 0
                while (remaining > 0 || !eosQueued) {
                    if (isCancelled.get()) {
                        throw CancellationException("Export cancelled by user")
                    }
                    val inIndex = aEnc.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        stalledRetries = 0
                        val inBuf = aEnc.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val chunkPtsUs = ptsUs + ((offset / 4).toLong() * 1_000_000L) / 48000L
                            val toWrite = minOf(remaining, inBuf.capacity())
                            if (toWrite > 0) {
                                inBuf.put(data, offset, toWrite)
                                offset += toWrite
                                remaining -= toWrite
                            }
                            val sendEos = isEos && remaining == 0
                            val flags = if (sendEos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                            aEnc.queueInputBuffer(inIndex, 0, toWrite, chunkPtsUs, flags)
                            if (sendEos) eosQueued = true
                        } else {
                            // Defensive fallback: return buffer to codec and avoid spinning forever
                            val chunkPtsUs = ptsUs + ((offset / 4).toLong() * 1_000_000L) / 48000L
                            val sendEos = isEos && remaining == 0
                            val flags = if (sendEos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                            aEnc.queueInputBuffer(inIndex, 0, 0, chunkPtsUs, flags)
                            if (sendEos) eosQueued = true
                            break
                        }
                        if (remaining == 0 && eosQueued) break
                    } else {
                        // Drain encoded audio output so the codec can recycle input buffers
                        drainAudio(false)
                        checkExportWatchdog("audio_input_feed")
                        stalledRetries++
                        if (stalledRetries > 200) {
                            throw IllegalStateException("Audio encoder input buffer stalled during export")
                        }
                    }
                }
            }

            // Precompute immutable per-clip render caches once before the hot loop (zero GC churn per frame)
            val projectClips = snapshot.project.clips
            val legacyClips = Array(projectClips.size) { idx -> PreviewRenderer.toLegacyClip(projectClips[idx]) }
            val cachedTransforms = Array(projectClips.size) { idx -> renderState.getClipTransform(projectClips[idx].id) }
            val cachedBackgrounds = Array(projectClips.size) { idx -> renderState.getClipBackground(projectClips[idx].id) }
            val cachedChromaKeys = Array(projectClips.size) { idx -> renderState.getClipChromaKey(projectClips[idx].id) }
            val cachedAnimations = Array(projectClips.size) { idx -> renderState.getClipAnimation(projectClips[idx].id) }
            val cachedColorAdjusts = Array(projectClips.size) { idx -> renderState.getClipColorAdjust(projectClips[idx].id) }
            val cachedFilterOverrides = Array(projectClips.size) { idx -> renderState.getLiveFilterOverride(projectClips[idx].id) }
            val exportAnimTransformA = ClipTransform()
            val exportAnimTransformB = ClipTransform()

            // Step 6: Render frame-by-frame loop with lockstep audio blocks, pause/resume gate, and adaptive thermal/RAM pacing
            var lastPacingCheckMs = SystemClock.uptimeMillis()
            var currentPacing = ExportDevicePolicy.evaluatePacing(
                profile = profile,
                signals = initialSignals,
                isHardwareEncoder = choice.hardware,
                isHighRes = isHighResExport
            )
            val activeVisualIdsForTrim = HashSet<String>()
            emitProgress(progressTracker.onRenderStarted(SystemClock.uptimeMillis()))
            watchdog.start(watchdogThresholdMs)

            for (i in 0 until totalFrames) {
                if (isCancelled.get()) {
                    throw CancellationException("Export cancelled by user")
                }
                checkExportWatchdog("frame_loop_$i")

                // Non-blocking cooperative Pause/Resume gate:
                // Drains pending encoder buffers and detaches EGL before suspending so neither
                // the UI thread, HWUI RenderThread, nor any IO thread can stall or ANR while paused.
                if (!pauseGate.awaitIfPausedSuspend(
                        onEnterPause = {
                            watchdog.stop()
                            try { drainVideo(false) } catch (_: Throwable) {}
                            try { drainAudio(false) } catch (_: Throwable) {}
                            eglSession.detachCurrent()
                            emitProgress(progressTracker.onPaused(SystemClock.uptimeMillis()), force = true)
                        },
                        onExitPause = {
                            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Throwable) {}
                            if (!eglSession.makeCurrent()) {
                                throw IllegalStateException("Failed to reattach EGL context after export resume")
                            }
                            GLES30.glViewport(0, 0, width, height)
                            lastPacingCheckMs = SystemClock.uptimeMillis()
                            watchdog.start(watchdogThresholdMs)
                            emitProgress(progressTracker.onResumed(lastPacingCheckMs), force = true)
                        }
                    )
                ) {
                    throw CancellationException("Export cancelled by user")
                }

                val nowUptimeMs = SystemClock.uptimeMillis()
                if (i > 0 && nowUptimeMs - lastPacingCheckMs >= 2500L) {
                    lastPacingCheckMs = nowUptimeMs
                    val signals = readRuntimeSignals(thermalMonitor)
                    currentPacing = ExportDevicePolicy.evaluatePacing(
                        profile = profile,
                        signals = signals,
                        isHardwareEncoder = choice.hardware,
                        isHighRes = isHighResExport
                    )
                }

                // 6a. Render corresponding synchronous audio block (reusing buffers to avoid GC churn)
                val startAudioFrame = (i * 48000L) / fps
                val endAudioFrame = ((i + 1) * 48000L) / fps
                val audioFramesCount = (endAudioFrame - startAudioFrame).toInt()
                val audioPtsUs = (startAudioFrame * 1_000_000L) / 48000L

                if (audioFramesCount > 0) {
                    val neededFloats = audioFramesCount * 2
                    val neededBytes = audioFramesCount * 4
                    if (reusablePcmFloats.size < neededFloats) {
                        reusablePcmFloats = FloatArray(neededFloats)
                    }
                    if (reusablePcmBytes.size < neededBytes) {
                        reusablePcmBytes = ByteArray(neededBytes)
                    }
                    audioContrib.renderSynchronous(startAudioFrame, audioFramesCount, reusablePcmFloats)

                    var bIdx = 0
                    for (f in 0 until neededFloats) {
                        val sampleInt = (reusablePcmFloats[f].coerceIn(-1.0f, 1.0f) * 32767.0f).toInt()
                        reusablePcmBytes[bIdx++] = (sampleInt and 0xFF).toByte()
                        reusablePcmBytes[bIdx++] = ((sampleInt shr 8) and 0xFF).toByte()
                    }

                    feedAudioInput(reusablePcmBytes, neededBytes, isEos = false, ptsUs = audioPtsUs)
                    drainAudio(false)
                }

                // 6b. Render video frame
                val res = resolveExportFrame(snapshot, i, fps, activeSet)
                val clipA = projectClips[res.clipAIndex]
                val legacyClipA = legacyClips[res.clipAIndex]

                gateA.arm()
                var renderedA: Boolean
                if (currentAIndex != res.clipAIndex || frameSourceA == null) {
                    frameSourceA?.release(synchronous = true)
                    frameSourceA = FrameSource(legacyClipA, stA).apply {
                        prepare()
                    }
                    currentAIndex = res.clipAIndex
                    renderedA = frameSourceA!!.seekTo(res.sourceUsA, fastKeyframeOnly = false, isExport = true, exportFps = fps)
                    if (!renderedA && frameSourceA?.currentPtsUs == -1L && res.sourceUsA > 0L) {
                        gateA.arm()
                        renderedA = frameSourceA!!.seekTo(0L, fastKeyframeOnly = false, isExport = true, exportFps = fps)
                    }
                } else {
                    renderedA = frameSourceA!!.frameAtExport(res.sourceUsA, exportFps = fps)
                }

                if (renderedA) {
                    val gateTimeoutMs = currentPacing.frameGateTimeoutMs
                    var ok = gateA.await(gateTimeoutMs)
                    checkExportWatchdog("frame_gate_A_$i")
                    if (!ok && !isCancelled.get()) {
                        timeoutsA++
                        ok = gateA.await(gateTimeoutMs)
                        checkExportWatchdog("frame_gate_A_retry_$i")
                    }
                    if (isCancelled.get()) {
                        throw CancellationException("Export cancelled by user")
                    }
                    if (!ok) {
                        throw ExportFrameTimeoutException(i)
                    }
                    try {
                        stA.updateTexImage()
                        stA.getTransformMatrix(rawMatA)
                    } catch (e: Throwable) {
                        throw IllegalStateException("Failed to updateTexImage for Slot A at export frame $i: ${e.message}", e)
                    }
                } else {
                    if (frameSourceA?.currentPtsUs == -1L) {
                        throw IllegalStateException("FrameSource A has no latched frame for export at frame $i (targetUs=${res.sourceUsA})")
                    }
                    duplicatesA++
                }

                val aScreen = (width.toFloat() / height.toFloat()).coerceAtLeast(0.01f)
                val baseTransformA = cachedTransforms[res.clipAIndex]
                val clipAnimA = cachedAnimations[res.clipAIndex]
                val transformA = if (clipAnimA.isActive && res.clipAIndex in 0 until snapshot.main.n) {
                    val clipAStartUs = snapshot.main.startMs[res.clipAIndex] * 1000L
                    val clipAEndUs = snapshot.main.endMs[res.clipAIndex] * 1000L
                    val clipADurUs = (clipAEndUs - clipAStartUs).coerceAtLeast(1L)
                    LayerAnimationEvaluator.applyClipAnimation(
                        base = baseTransformA,
                        anim = clipAnimA,
                        localUs = (res.tUs - clipAStartUs).coerceIn(0L, clipADurUs),
                        clipDurationUs = clipADurUs,
                        outTransform = exportAnimTransformA
                    )
                } else {
                    baseTransformA
                }
                PreviewRenderer.computeFgNormMatrix(fgNormMatA, transformA, clipA.displayWidth, clipA.displayHeight, aScreen)
                PreviewRenderer.applyClipCropToTexMatrix(rawMatA, matA, clipA.displayWidth, clipA.displayHeight, transformA, cropUvMat)
                PreviewRenderer.calculateClipCrop(clipA.displayWidth, clipA.displayHeight, transformA, cropA)
                PreviewRenderer.computeBgNormMatrix(bgNormMat, transformA, clipA.displayWidth, clipA.displayHeight, aScreen)
                Matrix.multiplyMM(bgMatA, 0, rawMatA, 0, bgNormMat, 0)
                val bgA = cachedBackgrounds[res.clipAIndex]
                var bgModeA = PreviewRenderer.packBackground(bgA, bgParamsA)
                val videoAspectA = PreviewRenderer.computeVideoAspect(clipA.displayWidth, clipA.displayHeight, transformA)
                if (PreviewRenderer.shouldUseAutoBlurBackground(bgModeA, transformA, videoAspectA, aScreen)) {
                    bgModeA = 2
                    bgParamsA[0] = 0f
                    bgParamsA[1] = 0f
                    bgParamsA[2] = 0f
                    bgParamsA[3] = if (bgA.blurLevel > 0.01f) bgA.blurLevel.coerceIn(0.01f, 1.0f) else 0.5f
                }
                val chromaA = cachedChromaKeys[res.clipAIndex]
                if (bgModeA != 0 && !chromaA.isEffectivelyActive && !clipAnimA.isActive && transformA.opacity >= 0.999f &&
                    PreviewRenderer.isForegroundCoveringCanvas(transformA, clipA.displayWidth, clipA.displayHeight, aScreen)
                ) {
                    bgModeA = 0
                }

                val isTransition = res.isTransition && res.clipBIndex >= 0
                var bgB = ClipBackground.DEFAULT
                var bgModeB = 0
                var opacityB = 0.0f

                if (isTransition) {
                    val clipB = projectClips[res.clipBIndex]
                    val legacyClipB = legacyClips[res.clipBIndex]
                    gateB.arm()
                    var renderedB: Boolean
                    if (currentBIndex != res.clipBIndex || frameSourceB == null) {
                        frameSourceB?.release(synchronous = true)
                        frameSourceB = FrameSource(legacyClipB, stB).apply {
                            prepare()
                        }
                        currentBIndex = res.clipBIndex
                        renderedB = frameSourceB!!.seekTo(res.sourceUsB, fastKeyframeOnly = false, isExport = true, exportFps = fps)
                        if (!renderedB && frameSourceB?.currentPtsUs == -1L && res.sourceUsB > 0L) {
                            gateB.arm()
                            renderedB = frameSourceB!!.seekTo(0L, fastKeyframeOnly = false, isExport = true, exportFps = fps)
                        }
                    } else {
                        renderedB = frameSourceB!!.frameAtExport(res.sourceUsB, exportFps = fps)
                    }

                    if (renderedB) {
                        val gateTimeoutMs = currentPacing.frameGateTimeoutMs
                        var ok = gateB.await(gateTimeoutMs)
                        checkExportWatchdog("frame_gate_B_$i")
                        if (!ok && !isCancelled.get()) {
                            timeoutsB++
                            ok = gateB.await(gateTimeoutMs)
                            checkExportWatchdog("frame_gate_B_retry_$i")
                        }
                        if (isCancelled.get()) {
                            throw CancellationException("Export cancelled by user")
                        }
                        if (!ok) {
                            throw ExportFrameTimeoutException(i)
                        }
                        try {
                            stB.updateTexImage()
                            stB.getTransformMatrix(rawMatB)
                        } catch (e: Throwable) {
                            throw IllegalStateException("Failed to updateTexImage for Slot B at export frame $i: ${e.message}", e)
                        }
                    } else {
                        if (frameSourceB?.currentPtsUs == -1L) {
                            throw IllegalStateException("FrameSource B has no latched frame for export at frame $i (targetUs=${res.sourceUsB})")
                        }
                        duplicatesB++
                    }

                    val baseTransformB = cachedTransforms[res.clipBIndex]
                    val clipAnimB = cachedAnimations[res.clipBIndex]
                    val transformB = if (clipAnimB.isActive && res.clipBIndex in 0 until snapshot.main.n) {
                        val clipBStartUs = snapshot.main.startMs[res.clipBIndex] * 1000L
                        val clipBEndUs = snapshot.main.endMs[res.clipBIndex] * 1000L
                        val clipBDurUs = (clipBEndUs - clipBStartUs).coerceAtLeast(1L)
                        LayerAnimationEvaluator.applyClipAnimation(
                            base = baseTransformB,
                            anim = clipAnimB,
                            localUs = (res.tUs - clipBStartUs).coerceIn(0L, clipBDurUs),
                            clipDurationUs = clipBDurUs,
                            outTransform = exportAnimTransformB
                        )
                    } else {
                        baseTransformB
                    }
                    opacityB = transformB.opacity
                    PreviewRenderer.computeFgNormMatrix(fgNormMatB, transformB, clipB.displayWidth, clipB.displayHeight, aScreen)
                    PreviewRenderer.applyClipCropToTexMatrix(rawMatB, matB, clipB.displayWidth, clipB.displayHeight, transformB, cropUvMat)
                    PreviewRenderer.calculateClipCrop(clipB.displayWidth, clipB.displayHeight, transformB, cropB)
                    PreviewRenderer.computeBgNormMatrix(bgNormMat, transformB, clipB.displayWidth, clipB.displayHeight, aScreen)
                    Matrix.multiplyMM(bgMatB, 0, rawMatB, 0, bgNormMat, 0)
                    bgB = cachedBackgrounds[res.clipBIndex]
                    bgModeB = PreviewRenderer.packBackground(bgB, bgParamsB)
                    val videoAspectB = PreviewRenderer.computeVideoAspect(clipB.displayWidth, clipB.displayHeight, transformB)
                    if (PreviewRenderer.shouldUseAutoBlurBackground(bgModeB, transformB, videoAspectB, aScreen)) {
                        bgModeB = 2
                        bgParamsB[0] = 0f
                        bgParamsB[1] = 0f
                        bgParamsB[2] = 0f
                        bgParamsB[3] = if (bgB.blurLevel > 0.01f) bgB.blurLevel.coerceIn(0.01f, 1.0f) else 0.5f
                    }
                    val chromaB = cachedChromaKeys[res.clipBIndex]
                    if (bgModeB != 0 && !chromaB.isEffectivelyActive && !clipAnimB.isActive && transformB.opacity >= 0.999f &&
                        PreviewRenderer.isForegroundCoveringCanvas(transformB, clipB.displayWidth, clipB.displayHeight, aScreen)
                    ) {
                        bgModeB = 0
                    }
                } else {
                    if (frameSourceB != null) {
                        frameSourceB?.release(synchronous = true)
                        frameSourceB = null
                        currentBIndex = -1
                    }
                }

                rotationFbo?.bindForSceneRender()
                GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

                val adjustA = cachedColorAdjusts[res.clipAIndex]
                PreviewRenderer.packAdjust(adjustA, adjA0, adjA1, adjA2)

                if (isTransition) {
                    val adjustB = cachedColorAdjusts[res.clipBIndex]
                    PreviewRenderer.packAdjust(adjustB, adjB0, adjB1, adjB2)
                } else {
                    PreviewRenderer.packAdjust(ClipColorAdjust.DEFAULT, adjB0, adjB1, adjB2)
                }

                val jt = if (isTransition) renderState.getJunctionTransitionType(res.clipAIndex) else 0
                val glTransType = if (!isTransition) 0 else if (jt > 0) jt else when (res.transitionType) {
                    TransitionType.SLIDE -> 4
                    TransitionType.CIRCLE -> 8
                    TransitionType.ZOOM -> 6
                    TransitionType.FADE -> 1
                    else -> 0
                }
                drawSpec.type = if (isTransition) res.transitionType else TransitionType.NONE
                drawSpec.swapTextures = false
                drawSpec.transitionType = glTransType
                drawSpec.easedP = if (isTransition) res.easedP else 0.0f
                drawSpec.matA = matA
                drawSpec.matB = matB
                drawSpec.cropA = cropA
                drawSpec.cropB = cropB
                drawSpec.opacityA = transformA.opacity
                drawSpec.opacityB = opacityB
                drawSpec.adjA0 = adjA0
                drawSpec.adjA1 = adjA1
                drawSpec.adjA2 = adjA2
                drawSpec.adjB0 = adjB0
                drawSpec.adjB1 = adjB1
                drawSpec.adjB2 = adjB2
                drawSpec.texelSize = texelSize
                drawSpec.fgNormMatA = fgNormMatA
                drawSpec.fgNormMatB = if (isTransition) fgNormMatB else null
                drawSpec.bgMatA = bgMatA
                drawSpec.bgMatB = if (isTransition) bgMatB else null
                drawSpec.bgModeA = bgModeA
                drawSpec.bgModeB = bgModeB
                drawSpec.bgParamsA = bgParamsA
                drawSpec.bgParamsB = if (isTransition) bgParamsB else null
                drawSpec.aspectRatio = (width.toFloat() / height.toFloat()).coerceAtLeast(0.01f)

                val timeSec = (res.tUs.toDouble() / 1_000_000.0).toFloat()
                val exportTotalUs = totalDurationMs * 1000L
                val planResolveUs = if (exportTotalUs > 0L && res.tUs >= exportTotalUs) {
                    (exportTotalUs - 1L).coerceAtLeast(0L)
                } else {
                    res.tUs
                }
                val activeFilterClipIndex = if (isTransition && res.easedP >= 0.5f) res.clipBIndex else res.clipAIndex
                val resolvedFilter = PreviewRenderer.resolveFilterAndEffectState(
                    clip = projectClips[activeFilterClipIndex],
                    liveOverride = cachedFilterOverrides[activeFilterClipIndex],
                    plan = exportPlan,
                    tUs = planResolveUs,
                    activeLayerSet = activeLayerSet
                )

                drawSpec.filterPresetId = resolvedFilter.filterPresetId
                drawSpec.filterIntensity = resolvedFilter.filterIntensity
                drawSpec.effectPresetId = resolvedFilter.effectPresetId
                drawSpec.effectIntensity = resolvedFilter.effectIntensity
                drawSpec.timeSec = timeSec
                val chromaSpecB = if (isTransition) cachedChromaKeys[res.clipBIndex] else ClipChromaKey.DEFAULT
                drawSpec.chromaEnabledA = chromaA.enabled
                drawSpec.chromaColorArgbA = chromaA.colorArgb
                drawSpec.chromaThresholdA = chromaA.threshold
                drawSpec.chromaBlendA = chromaA.shadow
                drawSpec.chromaEnabledB = chromaSpecB.enabled
                drawSpec.chromaColorArgbB = chromaSpecB.colorArgb
                drawSpec.chromaThresholdB = chromaSpecB.threshold
                drawSpec.chromaBlendB = chromaSpecB.shadow

                // Match PreviewRenderer exactly: never scissor during active transitions (Clip B may have
                // different dimensions/transforms, and Slide/Zoom animate across the full canvas),
                // and never scissor away background regions when chroma keying is active.
                val needsScissor = !isTransition && (bgModeA == 0) && !chromaA.isEffectivelyActive && !clipAnimA.isActive && transformA.opacity >= 0.999f &&
                    PreviewRenderer.computeScissorRect(width, height, transformA, clipA.displayWidth, clipA.displayHeight, scissorRect)
                if (needsScissor) {
                    GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                    GLES30.glScissor(scissorRect[0], scissorRect[1], scissorRect[2], scissorRect[3])
                }
                try {
                    rnd.draw(drawSpec)
                } finally {
                    if (needsScissor) {
                        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
                    }
                }
                val mosaicUseClipB = isTransition && res.easedP >= 0.5f
                if (mosaicUseClipB) {
                    Matrix.multiplyMM(mosaicVideoMat, 0, matB, 0, fgNormMatB, 0)
                } else {
                    Matrix.multiplyMM(mosaicVideoMat, 0, matA, 0, fgNormMatA, 0)
                }

                // Overlay compositor hook: explicitly resolve active overlay layers and isolate per-layer failures
                if (exportPlan.segments.isNotEmpty()) {
                    exportPlan.resolveAt(planResolveUs, activeLayerSet)
                } else {
                    activeLayerSet.reset()
                }
                pipDecoderManager.evictExpiredDecoders(res.tUs)
                if (exportPlan.segments.isNotEmpty() && activeLayerSet.visualCount > 0) {
                    val safeVisualCount = activeLayerSet.visualCount.coerceAtMost(activeLayerSet.activeVisualIndices.size)
                    for (v in 0 until safeVisualCount) {
                        val itemIndex = activeLayerSet.activeVisualIndices[v]
                        val item = exportPlan.items.getOrNull(itemIndex) ?: continue
                        try {
                            val effTransform = animEvaluator.evaluate(item, res.tUs)
                            if (effTransform.opacity <= 0.001f) continue

                            if (item.type == LayerType.MOSAIC) {
                                if (item.mosaicStyle >= 0) {
                                    rnd.drawMosaicRegion(
                                        videoTexId = if (mosaicUseClipB) rnd.textureIdB() else rnd.textureIdA(),
                                        videoMat = mosaicVideoMat,
                                        crop = if (mosaicUseClipB) cropB else cropA,
                                        transform = effTransform,
                                        mosaicStyle = item.mosaicStyle,
                                        mosaicIntensity = item.mosaicIntensity,
                                        mosaicFeather = item.mosaicFeather,
                                        opacity = effTransform.opacity,
                                        displayWidth = width,
                                        displayHeight = height
                                    )
                                }
                                continue
                            }

                            if (item.type == LayerType.VIDEO) {
                                val seqFrame = pipDecoderManager.acquireFrameTexture(item, res.tUs)
                                rnd.glStateCache.invalidateProgramAndTextures()
                                if (seqFrame != null && seqFrame.texId > 0) {
                                    watchdog.markProgress()
                                    if (seqFrame.isExternalOes && rnd.supportsDirectOesOverlay) {
                                        val drawnOes = rnd.drawOverlayOesQuadWithClipAdjust(
                                            oesTexId = seqFrame.texId,
                                            stMatrix = seqFrame.stMatrix,
                                            texWidth = seqFrame.width,
                                            texHeight = seqFrame.height,
                                            transform = effTransform,
                                            opacity = effTransform.opacity,
                                            displayWidth = width,
                                            displayHeight = height,
                                            cropLeft = item.cropLeft,
                                            cropTop = item.cropTop,
                                            cropRight = item.cropRight,
                                            cropBottom = item.cropBottom,
                                            maskType = item.maskType,
                                            maskFeather = item.maskFeather,
                                            maskInvert = item.maskInvert,
                                            chromaEnabled = item.chromaEnabled,
                                            chromaColorArgb = item.chromaColorArgb,
                                            chromaThreshold = item.chromaThreshold,
                                            chromaBlend = item.chromaBlend,
                                            colorAdjust = item.colorAdjust,
                                            legacyBrightness = item.adjustBrightness,
                                            legacyContrast = item.adjustContrast,
                                            legacySaturation = item.adjustSaturation,
                                            legacyClarity = item.adjustClarity,
                                            legacyUhd = item.adjustUhd
                                        )
                                        if (drawnOes) continue
                                    }
                                }
                            }

                            val cached = if (item.type == LayerType.VIDEO) {
                                otc.getOrUpdateVideoTexture(
                                    item = item,
                                    timelineUs = res.tUs,
                                    isSynchronous = true,
                                    exportFpsOverride = fps,
                                    exportMaxDimOverride = exportPipMaxDim
                                ).also {
                                    rnd.glStateCache.invalidateProgramAndTextures()
                                    if (it != null && it.texId > 0) watchdog.markProgress()
                                }
                            } else {
                                otc.getOrBakeTexture(
                                    item = item,
                                    overlayScale = effTransform.scale,
                                    displayWidth = width,
                                    displayHeight = height
                                )
                            }
                            if (cached == null || cached.texId <= 0) {
                                skippedOverlays++
                                continue
                            }
                            rnd.drawOverlayQuadWithClipAdjust(
                                texId = cached.texId,
                                texWidth = cached.width,
                                texHeight = cached.height,
                                transform = effTransform,
                                opacity = effTransform.opacity,
                                displayWidth = width,
                                displayHeight = height,
                                cropLeft = item.cropLeft,
                                cropTop = item.cropTop,
                                cropRight = item.cropRight,
                                cropBottom = item.cropBottom,
                                maskType = item.maskType,
                                maskFeather = item.maskFeather,
                                maskInvert = item.maskInvert,
                                chromaEnabled = item.chromaEnabled,
                                chromaColorArgb = item.chromaColorArgb,
                                chromaThreshold = item.chromaThreshold,
                                chromaBlend = item.chromaBlend,
                                colorAdjust = item.colorAdjust,
                                legacyBrightness = item.adjustBrightness,
                                legacyContrast = item.adjustContrast,
                                legacySaturation = item.adjustSaturation,
                                legacyClarity = item.adjustClarity,
                                legacyUhd = item.adjustUhd
                            )
                        } catch (e: Throwable) {
                            skippedOverlays++
                            GLES30.glDisable(GLES30.GL_BLEND)
                            if (rotationFbo != null) {
                                rotationFbo.bindForSceneRender()
                            } else {
                                GLES30.glViewport(0, 0, width, height)
                            }
                            Log.w("EXPORT", "Skipped overlay item ${item.id} (${item.type}) at frame $i: ${e.message}")
                        }
                    }
                }

                rotationFbo?.blitRotatedToDefaultFramebuffer(encodeWidth, encodeHeight)

                // Drain queued output buffers before swapping to prevent Surface BufferQueue
                // backpressure and memory spikes on slower 4K software encoders.
                drainVideo(false)

                // Non-zero monotonic EGL timestamp: offset by +1ms (1,000,000 ns) to avoid driver 0L pitfalls
                val presentationTimeNs = (i * 1_000_000_000L / fps) + 1_000_000L
                eglSession.setPresentationTime(presentationTimeNs)
                eglSession.swapBuffers(i)

                drainVideo(false)

                if (!muxerStarted && pendingSamplesBytes > runtimePlan.maxPendingMuxerBytes) {
                    var flushTries = 0
                    while (!muxerStarted && flushTries < 20 && !isCancelled.get()) {
                        drainAudio(false, pollTimeoutUs = 5_000L)
                        drainVideo(false)
                        flushTries++
                    }
                }

                if (currentPacing.shouldTrimCaches ||
                    (i > 0 && i % runtimePlan.periodicTrimIntervalFrames == 0)
                ) {
                    try {
                        activeVisualIdsForTrim.clear()
                        if (exportPlan.segments.isNotEmpty() && activeLayerSet.visualCount > 0) {
                            val safeVisualCount = activeLayerSet.visualCount.coerceAtMost(activeLayerSet.activeVisualIndices.size)
                            for (v in 0 until safeVisualCount) {
                                val itemIndex = activeLayerSet.activeVisualIndices[v]
                                exportPlan.items.getOrNull(itemIndex)?.id?.let { activeVisualIdsForTrim.add(it) }
                            }
                        }
                        otc.pruneToBudget(activeVisualIdsForTrim)
                    } catch (_: Throwable) {}
                }
                if (currentPacing.shouldFlushGpu || (lowMemoryMode && i > 0 && i % runtimePlan.periodicTrimIntervalFrames == 0)) {
                    eglSession.finish()
                }
                if (currentPacing.delayMs > 0L) {
                    delay(currentPacing.delayMs)
                }

                val completedFrames = i + 1
                watchdog.markProgress()
                emitProgress(
                    progressTracker.onFrameCompleted(completedFrames, SystemClock.uptimeMillis()),
                    force = (completedFrames == totalFrames)
                )
            }

            // Step 7: Signal EOS on both video & audio encoders before draining so short clips never deadlock
            emitProgress(progressTracker.onFinalizing(0.25f))
            val finalAudioPtsUs = (totalFrames * 48000L / fps * 1_000_000L) / 48000L
            feedAudioInput(ByteArray(0), 0, isEos = true, ptsUs = finalAudioPtsUs)
            vEnc.signalEndOfInputStream()
            drainAudio(false)
            drainVideo(true)
            drainAudio(true)
            watchdog.stop()

            // If audio never emitted a track format (e.g. ultra-short/silent edge case) but valid
            // video frames were produced, flush video-only into the muxer instead of losing the export.
            if (!muxerStarted && videoTrackIndex >= 0) {
                Log.w("EXPORT", "Audio track format was not emitted before EOS; finalizing video-only MP4")
                mux.start()
                muxerStarted = true
                flushPendingSamples(includeAudio = false)
            }

            // Step 8: Finalize MediaMuxer BEFORE copying to MediaStore
            if (!muxerStarted || videoTrackIndex < 0) {
                error("Export failed: encoder produced no valid video frames")
            }
            emitProgress(progressTracker.onFinalizing(0.85f))
            mux.stop()
            mux.release()
            muxerReleased = true

            val elapsedMs = SystemClock.uptimeMillis() - exportStartTimeMs
            val avgFps = if (elapsedMs > 0) (totalFrames.toDouble() * 1000.0) / elapsedMs else 0.0
            val stats = ExportStats(
                totalFrames = totalFrames,
                timeoutsA = timeoutsA,
                timeoutsB = timeoutsB,
                duplicatesA = duplicatesA,
                duplicatesB = duplicatesB,
                skippedOverlays = skippedOverlays,
                elapsedMs = elapsedMs,
                avgFps = avgFps
            )
            lastStats = stats

            if (BuildConfig.DEBUG) {
                try {
                    Log.d(
                        "EXPORTSTAT",
                        "Export completed: totalFrames=$totalFrames, timeoutsA=$timeoutsA, timeoutsB=$timeoutsB, duplicatesA=$duplicatesA, duplicatesB=$duplicatesB, skippedOverlays=$skippedOverlays, elapsedMs=${elapsedMs}ms, avgFps=${String.format(Locale.US, "%.2f", avgFps)}"
                    )
                } catch (_: Throwable) {}
            }

            if (!tempFile.exists() || tempFile.length() < 1024L) {
                error("Export failed: output file is missing or corrupted (${tempFile.length()} bytes)")
            }

            // Step 8b: Verify real output resolution, FPS, audio track presence, and A/V sync
            emitProgress(progressTracker.onVerifying())
            val verification = com.flowcut.app.engine.export.ExportVerifier.verifyFile(
                file = tempFile,
                requestedSpec = spec,
                expectedWidth = width,
                expectedHeight = height,
                codecName = choice.codecName,
                isHardwareEncoded = choice.hardware,
                expectAudioTrack = (audioTrackIndex >= 0)
            )
            if (!verification.passed) {
                throw com.flowcut.app.engine.export.ExportVerificationException(verification)
            }
            onVerified(verification)

            // Step 9: Publish finalized MP4 via Scoped Storage MediaStore with real chunked copy progress
            emitProgress(progressTracker.onSaving(0L, tempFile.length()))
            val uri = ExportMediaStoreWriter.publishMp4(
                context = context,
                sourceFile = tempFile,
                displayName = fileName,
                copyBufferSizeBytes = runtimePlan.copyBufferSizeBytes,
                isCancelled = { isCancelled.get() },
                onBytesCopied = { copied, total ->
                    emitProgress(progressTracker.onSaving(copied, total))
                }
            )
            emitProgress(progressTracker.onCompleted(), force = true)
            return@withContext uri

        } finally {
            try { exportWatchdog?.stop() } catch (_: Throwable) {}
            activeGateA.set(null)
            activeGateB.set(null)
            previousThreadPriority?.let { prevPrio ->
                try {
                    Process.setThreadPriority(prevPrio)
                } catch (_: Throwable) {}
            }
            try { thermalMonitor?.stop() } catch (_: Throwable) {}
            try { thermalExec?.shutdownNow() } catch (_: Throwable) {}
            try {
                PreviewRenderer.setCanvasAspectRatio(prevCanvasAspect)
                TransitionRenderer.canvasAspect = prevCanvasAspect
            } catch (_: Throwable) {}
            try { audioContributor?.release() } catch (_: Throwable) {}
            try { frameSourceA?.release(synchronous = true) } catch (_: Throwable) {}
            try { frameSourceB?.release(synchronous = true) } catch (_: Throwable) {}
            try { surfaceTextureA?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { surfaceTextureB?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { surfaceTextureA?.release() } catch (_: Throwable) {}
            try { surfaceTextureB?.release() } catch (_: Throwable) {}
            try { frameCallbackThread?.quitSafely() } catch (_: Throwable) {}
            try { surfaceSession?.makeCurrent() } catch (_: Throwable) {}
            try { exportPipDecoderManager?.releaseAll() } catch (_: Throwable) {}
            try { overlayTextureCache?.release() } catch (_: Throwable) {}
            try { rotationFbo?.release() } catch (_: Throwable) {}
            try { renderer?.release() } catch (_: Throwable) {}
            try { surfaceSession?.release() } catch (_: Throwable) {}

            try { encoderInputSurface?.release() } catch (_: Throwable) {}

            try {
                videoEncoder?.stop()
            } catch (_: Throwable) {}
            try {
                videoEncoder?.release()
            } catch (_: Throwable) {}

            try {
                audioEncoder?.stop()
            } catch (_: Throwable) {}
            try {
                audioEncoder?.release()
            } catch (_: Throwable) {}

            if (!muxerReleased) {
                try {
                    if (muxerStarted) muxer?.stop()
                } catch (_: Throwable) {}
                try {
                    muxer?.release()
                } catch (_: Throwable) {}
            }

            try {
                tempFile.delete()
            } catch (_: Throwable) {}
        }
    }
}
