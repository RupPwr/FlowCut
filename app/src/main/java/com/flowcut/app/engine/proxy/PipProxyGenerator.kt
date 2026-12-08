package com.flowcut.app.engine.proxy

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.export.FrameGate
import com.flowcut.app.engine.perf.CodecStallException
import com.flowcut.app.engine.perf.CodecWatchdog
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.shared.BackgroundWorkGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PipProxyGenerator handles background transcode of PIP videos into max-side-640,
 * all-intra, video-only MP4 proxies.
 *
 * Audio is explicitly excluded from the proxy (remains referenced from original file
 * by ClipAudioContributor). In-flight proxy generation jobs are deduplicated so identical
 * source videos never trigger concurrent duplicate transcodes.
 */
class PipProxyGenerator(
    private val context: Context,
    val proxyStore: ProxyStore = ProxyStore(context),
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
) {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val proxyScope = CoroutineScope(scope.coroutineContext + job)
    private val transcodeSemaphore = Semaphore(1)
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()
    @Volatile
    private var activeFrameGate: FrameGate? = null

    /**
     * Checks if a ready proxy exists without triggering transcode.
     */
    fun getReadyProxyPath(sourcePath: String): String? = proxyStore.getReadyProxyPath(sourcePath)

    /**
     * Asynchronously warms [ProxyStore]'s lock-free in-memory lookup cache from disk so the
     * 60fps GL draw thread picks up previously generated proxies with zero disk I/O.
     */
    fun warmReadyProxyCache(sourcePath: String) {
        if (sourcePath.isEmpty() || !job.isActive) return
        if (proxyStore.peekReadyProxyPath(sourcePath) != null) return
        proxyScope.async(Dispatchers.IO) {
            try {
                val ready = proxyStore.getReadyProxyPath(sourcePath)
                if (ready != null) {
                    PreviewRenderer.activeInstance?.requestRender()
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * Retrieves an existing proxy or enqueues an idle-gated background transcode task.
     * Deduplicates in-flight jobs using source cache key and serializes hardware codec usage.
     */
    fun getOrGenerateProxy(sourcePath: String): Deferred<String?> {
        val ready = proxyStore.peekReadyProxyPath(sourcePath)
        if (ready != null) {
            return CompletableDeferred(ready)
        }
        if (!job.isActive) {
            return CompletableDeferred(null)
        }

        val key = proxyStore.computeKeyForSource(sourcePath)
        inFlight[key]?.let { existing ->
            if (!existing.isCancelled) return existing
        }

        var selfRef: Deferred<String?>? = null
        val created = proxyScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                // Fast disk check before waiting on playback idle
                val alreadyOnDisk = proxyStore.getReadyProxyPath(sourcePath)
                if (alreadyOnDisk != null) {
                    PreviewRenderer.activeInstance?.requestRender()
                    return@async alreadyOnDisk
                }

                var yieldRetries = 0
                while (isActive && yieldRetries < 6) {
                    // Wait until active playback/scrubbing settles BEFORE acquiring the transcode
                    // permit or opening HW MediaCodec / EGL resources so live multi-layer preview
                    // never suffers decoder exhaustion or GPU bandwidth contention on low-end SoCs.
                    BackgroundWorkGate.awaitIdle()
                    if (!isActive) return@async null

                    var yieldedToPlayback = false
                    val resultPath = transcodeSemaphore.withPermit {
                        if (BackgroundWorkGate.shouldDeferHeavyWork()) {
                            yieldedToPlayback = true
                            return@withPermit null
                        }
                        val existing = proxyStore.getReadyProxyPath(sourcePath)
                        if (existing != null) {
                            PreviewRenderer.activeInstance?.requestRender()
                            return@withPermit existing
                        }

                        val tempFile = proxyStore.getTempProxyFile(key)
                        val checkCancelled = {
                            !isActive ||
                                Thread.currentThread().isInterrupted ||
                                BackgroundWorkGate.shouldDeferHeavyWork()
                        }
                        val ok = transcodeWithFallback(sourcePath, tempFile, checkCancelled)
                        if (ok && !checkCancelled() && tempFile.exists() && tempFile.length() > 0L) {
                            val committed = proxyStore.commitProxy(key, sourcePath)
                            if (committed != null) {
                                PreviewRenderer.activeInstance?.requestRender()
                            }
                            committed?.absolutePath
                        } else {
                            try { tempFile.delete() } catch (_: Throwable) {}
                            if (isActive && BackgroundWorkGate.shouldDeferHeavyWork()) {
                                yieldedToPlayback = true
                            }
                            null
                        }
                    }

                    if (resultPath != null) {
                        return@async resultPath
                    }
                    if (!yieldedToPlayback) {
                        return@async null
                    }
                    yieldRetries++
                }
                null
            } catch (_: Throwable) {
                try { proxyStore.getTempProxyFile(key).delete() } catch (_: Throwable) {}
                null
            } finally {
                selfRef?.let { inFlight.remove(key, it) }
            }
        }
        selfRef = created
        val winner = inFlight.putIfAbsent(key, created)
        if (winner != null && !winner.isCancelled) {
            created.cancel()
            return winner
        }
        if (winner != null && winner.isCancelled) {
            inFlight.replace(key, winner, created)
        }
        created.start()
        return created
    }

    /**
     * Suspending shorthand for proxy generation.
     */
    suspend fun generateProxy(sourcePath: String): String? =
        getOrGenerateProxy(sourcePath).await()

    /**
     * Transcodes source video to tempFile with short-GOP / all-intra verification and fallback.
     *
     * Many MediaTek/Exynos/Qualcomm hardware encoders ignore `KEY_I_FRAME_INTERVAL = 0` or emit
     * occasional short-GOP P-frames (~0.25-0.5s). Accepting valid short-GOP proxies (<=15 frames)
     * eliminates wasteful full-file deletion and double-transcoding while keeping seek & streaming fast.
     */
    fun transcodeWithFallback(
        sourcePath: String,
        tempFile: File,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Boolean {
        if (isCancelled()) return false
        val quirks = DeviceCapabilityStore.currentQuirks()
        var forceSwDecoder = quirks.preferSoftwarePipDecode
        val stalledFlag = AtomicBoolean(false)

        // Attempt 1: All-intra via KEY_I_FRAME_INTERVAL = 0
        var success = transcodeInternal(
            sourcePath = sourcePath,
            tempFile = tempFile,
            forcePerFrameSync = false,
            isCancelled = isCancelled,
            forceSoftwareDecoder = forceSwDecoder,
            stalledOut = stalledFlag
        )
        if (!success && stalledFlag.get() && !forceSwDecoder && !isCancelled()) {
            // Buggy HW decoder/encoder stalled before EOS: report signal and retry with SW decoder
            DeviceCapabilityStore.recordRuntimeFailure(
                com.flowcut.app.engine.perf.RuntimeFailureSignal.PROXY_ENCODE_ALIGNMENT_OR_STALL
            )
            try { tempFile.delete() } catch (_: Throwable) {}
            forceSwDecoder = true
            stalledFlag.set(false)
            success = transcodeInternal(
                sourcePath = sourcePath,
                tempFile = tempFile,
                forcePerFrameSync = false,
                isCancelled = isCancelled,
                forceSoftwareDecoder = true,
                stalledOut = stalledFlag
            )
        }
        if (isCancelled()) {
            try { tempFile.delete() } catch (_: Throwable) {}
            return false
        }
        if (success && tempFile.exists() && tempFile.length() > 0L) {
            if (verifyShortGopProxy(tempFile, MAX_ACCEPTABLE_PROXY_GOP_FRAMES)) {
                return true
            }
            // Encoder ignored interval=0 and produced a long GOP: delete temp and retry with per-frame sync request
            try { tempFile.delete() } catch (_: Throwable) {}
        }

        if (isCancelled()) return false
        // Attempt 2: Fallback with per-frame PARAMETER_KEY_REQUEST_SYNC_FRAME
        stalledFlag.set(false)
        success = transcodeInternal(
            sourcePath = sourcePath,
            tempFile = tempFile,
            forcePerFrameSync = true,
            isCancelled = isCancelled,
            forceSoftwareDecoder = forceSwDecoder,
            stalledOut = stalledFlag
        )
        if (!success && stalledFlag.get() && !forceSwDecoder && !isCancelled()) {
            try { tempFile.delete() } catch (_: Throwable) {}
            stalledFlag.set(false)
            success = transcodeInternal(
                sourcePath = sourcePath,
                tempFile = tempFile,
                forcePerFrameSync = true,
                isCancelled = isCancelled,
                forceSoftwareDecoder = true,
                stalledOut = stalledFlag
            )
        }
        if (isCancelled()) {
            try { tempFile.delete() } catch (_: Throwable) {}
            return false
        }
        return success && tempFile.exists() && tempFile.length() > 0L
    }

    /**
     * Verifies that all samples in the video track have SAMPLE_FLAG_SYNC set.
     */
    fun verifyAllSamplesSync(proxyFile: File): Boolean =
        verifyShortGopProxy(proxyFile, maxGopFrames = 1)

    /**
     * Verifies that the video track has at least one sample, begins with a sync frame, and never
     * exceeds [maxGopFrames] frames between keyframes (maxGopFrames = 1 requires strict all-intra).
     */
    fun verifyShortGopProxy(proxyFile: File, maxGopFrames: Int = MAX_ACCEPTABLE_PROXY_GOP_FRAMES): Boolean {
        if (!proxyFile.exists() || proxyFile.length() <= 0L) return false
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(proxyFile.absolutePath)
            var videoTrackIdx = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    videoTrackIdx = i
                    break
                }
            }
            if (videoTrackIdx < 0) return false
            extractor.selectTrack(videoTrackIdx)

            var sampleCount = 0
            var currentNonSyncRun = 0
            var maxNonSyncRun = 0
            var firstIsSync = false
            while (true) {
                val flags = extractor.sampleFlags
                if (flags < 0) break
                val isSync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                if (sampleCount == 0) {
                    firstIsSync = isSync
                }
                if (isSync) {
                    currentNonSyncRun = 0
                } else {
                    currentNonSyncRun++
                    if (currentNonSyncRun > maxNonSyncRun) {
                        maxNonSyncRun = currentNonSyncRun
                    }
                    if (maxNonSyncRun >= maxGopFrames.coerceAtLeast(1)) {
                        return false
                    }
                }
                sampleCount++
                if (!extractor.advance()) break
            }
            return firstIsSync && isAcceptableProxyGop(
                maxNonSyncRun = maxNonSyncRun,
                totalSamples = sampleCount,
                maxGopFrames = maxGopFrames
            )
        } catch (_: Throwable) {
            return false
        } finally {
            try { extractor.release() } catch (_: Throwable) {}
        }
    }

    private fun transcodeInternal(
        sourcePath: String,
        tempFile: File,
        forcePerFrameSync: Boolean,
        isCancelled: () -> Boolean,
        forceSoftwareDecoder: Boolean = false,
        stalledOut: AtomicBoolean? = null
    ): Boolean {
        if (isCancelled() || sourcePath.isEmpty()) return false
        val srcFile = File(sourcePath)
        if (!srcFile.exists() || srcFile.length() <= 0L) return false

        var srcW = 0
        var srcH = 0
        var rotation = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(sourcePath)
            srcW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            srcH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Throwable) {
            return false
        } finally {
            try { retriever.release() } catch (_: Throwable) {}
        }
        if (srcW <= 0 || srcH <= 0) return false
        if (isCancelled() || BackgroundWorkGate.shouldDeferHeavyWork()) return false

        val quirks = DeviceCapabilityStore.currentQuirks()
        val (targetW, targetH) = ProxyStore.computeProxyDimensions(
            srcW = srcW,
            srcH = srcH,
            rotationDeg = rotation,
            maxSide = 640,
            requireMacroblock16Alignment = quirks.requireMacroblock16Alignment
        )

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var encoderInputSurface: Surface? = null
        var frameCallbackThread: HandlerThread? = null
        var muxer: MediaMuxer? = null
        var surfaceTexture: SurfaceTexture? = null
        var decoderSurface: Surface? = null
        var renderer: TextureRenderer? = null
        var watchdog: CodecWatchdog? = null

        var eglDisplay: EGLDisplay? = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext? = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface? = EGL14.EGL_NO_SURFACE
        val texIds = IntArray(1)

        var muxerStarted = false
        var videoTrackIndexInMuxer = -1

        try {
            extractor.setDataSource(sourcePath)
            var videoTrackIdx = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    videoTrackIdx = i
                    videoFormat = format
                    break
                }
            }
            if (videoTrackIdx < 0 || videoFormat == null) return false
            extractor.selectTrack(videoTrackIdx)

            // 1. Encoder setup (video-only, AVC, max-side 640, 4 Mbps, 30 fps, I-frame interval 0)
            // Lower priority (KEY_PRIORITY = 1) so live Preview always wins hardware codec resources.
            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, targetW, targetH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
                try { setInteger(MediaFormat.KEY_PRIORITY, 1) } catch (_: Throwable) {}
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            var vEnc: MediaCodec? = null
            var inputSurface: Surface? = null
            try {
                val hwEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                vEnc = hwEnc
                encoder = hwEnc
                hwEnc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = hwEnc.createInputSurface()
                encoderInputSurface = inputSurface
                hwEnc.start()
            } catch (_: Throwable) {
                DeviceCapabilityStore.recordRuntimeFailure(
                    com.flowcut.app.engine.perf.RuntimeFailureSignal.PROXY_ENCODE_ALIGNMENT_OR_STALL
                )
                try { inputSurface?.release() } catch (_: Throwable) {}
                inputSurface = null
                encoderInputSurface = null
                try { vEnc?.release() } catch (_: Throwable) {}
                vEnc = null
                encoder = null
                val swEnc = MediaCodec.createByCodecName("c2.android.avc.encoder")
                vEnc = swEnc
                encoder = swEnc
                swEnc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = swEnc.createInputSurface()
                encoderInputSurface = inputSurface
                swEnc.start()
            }
            val activeEnc = vEnc ?: return false
            val activeInputSurface = inputSurface ?: return false

            // 2. EGL setup for encoder inputSurface
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            eglDisplay = display
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false

            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            val configCandidates = arrayOf(
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
                )
            )
            var config: EGLConfig? = null
            for (attribs in configCandidates) {
                configs[0] = null
                numConfigs[0] = 0
                if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
                ) {
                    config = configs[0]
                    break
                }
            }
            if (config == null) return false

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) return false
            eglContext = ctx

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            val surf = EGL14.eglCreateWindowSurface(display, config, activeInputSurface, surfAttribs, 0)
            if (surf == null || surf == EGL14.EGL_NO_SURFACE) return false
            eglSurface = surf

            if (!EGL14.eglMakeCurrent(display, surf, surf, ctx)) return false

            // 3. OES Texture & TextureRenderer setup
            val rnd = TextureRenderer()
            renderer = rnd
            rnd.init()

            GLES20.glGenTextures(1, texIds, 0)
            val oesTexId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val frameGate = FrameGate()
            activeFrameGate = frameGate
            val cbThread = HandlerThread("FlowCut-PipProxyCb").apply { start() }
            frameCallbackThread = cbThread
            val cbHandler = Handler(cbThread.looper)
            val st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(targetW, targetH)
                setOnFrameAvailableListener({
                    frameGate.signal()
                }, cbHandler)
            }
            surfaceTexture = st
            val decSurf = Surface(st)
            decoderSurface = decSurf

            // 4. Decoder setup (propagate rotation metadata if container omitted KEY_ROTATION,
            // normalize Dolby Vision -> HEVC, and fall back to SW decoder if HW decoder fails).
            val rawMime = videoFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            val decMime = if (rawMime.contains("dolby-vision", ignoreCase = true)) {
                videoFormat.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
                MediaFormat.MIMETYPE_VIDEO_HEVC
            } else {
                rawMime
            }
            if (rotation != 0 && !videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                try { videoFormat.setInteger(MediaFormat.KEY_ROTATION, rotation) } catch (_: Throwable) {}
            }
            if (quirks.disableOperatingRateKey) {
                try {
                    if (videoFormat.containsKey(MediaFormat.KEY_OPERATING_RATE)) {
                        videoFormat.removeKey(MediaFormat.KEY_OPERATING_RATE)
                    }
                } catch (_: Throwable) {}
            }
            val preferSwDecoder = forceSoftwareDecoder || quirks.preferSoftwarePipDecode
            val createdDec = createDecoderWithSwFallback(
                mime = decMime,
                format = videoFormat,
                surface = decSurf,
                preferSoftwareOnly = preferSwDecoder,
                disableOperatingRateKey = quirks.disableOperatingRateKey
            ) ?: return false
            val vDec = createdDec.first
            val decoderIsHardware = createdDec.second
            decoder = vDec

            // 5. Muxer setup (video-only)
            tempFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            if (tempFile.exists()) tempFile.delete()
            val mux = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux

            // 6. Transcoding loop guarded by CodecWatchdog so pre-EOS decoder/encoder hangs
            // abort cleanly and trigger SW fallback instead of spinning indefinitely.
            val watchdogThresholdMs = if (decoderIsHardware) {
                CodecWatchdog.EXPORT_HW_STALL_THRESHOLD_MS
            } else {
                CodecWatchdog.EXPORT_SW_LOW_MEM_STALL_THRESHOLD_MS
            }
            val activeWatchdog = CodecWatchdog(
                name = "pip-proxy:${tempFile.name}",
                initialThresholdMs = watchdogThresholdMs,
                onStall = {
                    stalledOut?.set(true)
                    frameGate.cancel()
                }
            )
            watchdog = activeWatchdog
            activeWatchdog.start(watchdogThresholdMs)

            var inputEos = false
            var decoderEos = false
            var encoderEos = false
            var encoderSignaledEos = false
            val decBufferInfo = MediaCodec.BufferInfo()
            val encBufferInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)
            val syncBundle = if (forcePerFrameSync) {
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            } else null
            var eosRetries = 0
            var lastEncodedPtsUs = -1L
            var lastMuxedPtsUs = -1L

            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Throwable) {}
            while (!encoderEos) {
                // Immediately abort transcoding if live playback or scrubbing starts so our
                // finally block releases the HW decoder, HW encoder, and EGL context at once
                // instead of parking while holding scarce SoC codec instances.
                if (isCancelled() || BackgroundWorkGate.shouldDeferHeavyWork()) return false
                if (activeWatchdog.isStalled || activeWatchdog.evaluateNow()) {
                    stalledOut?.set(true)
                    throw CodecStallException("pip_proxy_transcode", activeWatchdog.lastStalledDurationMs)
                }
                // A. Feed Extractor -> Decoder
                if (!inputEos) {
                    val inIdx = vDec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = vDec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                vDec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                val timeUs = extractor.sampleTime.coerceAtLeast(0L)
                                val codecFlags = mapExtractorFlagsToCodecFlags(extractor.sampleFlags)
                                vDec.queueInputBuffer(inIdx, 0, sampleSize, timeUs, codecFlags)
                                extractor.advance()
                            }
                        }
                    }
                }

                // B. Drain Decoder -> Render to EGL input surface
                if (!decoderEos) {
                    val decStatus = vDec.dequeueOutputBuffer(decBufferInfo, 10_000L)
                    if (decStatus >= 0) {
                        activeWatchdog.markProgress()
                        val doRender = (decBufferInfo.size != 0)
                        if (doRender) {
                            frameGate.arm()
                            vDec.releaseOutputBuffer(decStatus, true)
                            if (frameGate.await(500L)) {
                                try {
                                    st.updateTexImage()
                                    st.getTransformMatrix(stMatrix)

                                    if (syncBundle != null) {
                                        try {
                                            activeEnc.setParameters(syncBundle)
                                        } catch (_: Throwable) {}
                                    }

                                    GLES20.glViewport(0, 0, targetW, targetH)
                                    rnd.draw(stMatrix, oesTexId)
                                    val rawPtsUs = decBufferInfo.presentationTimeUs.coerceAtLeast(0L)
                                    val monoPtsUs = if (rawPtsUs <= lastEncodedPtsUs) lastEncodedPtsUs + 100L else rawPtsUs
                                    lastEncodedPtsUs = monoPtsUs
                                    EGLExt.eglPresentationTimeANDROID(display, surf, monoPtsUs * 1000L)
                                    EGL14.eglSwapBuffers(display, surf)
                                } catch (_: Throwable) {}
                            }
                        } else {
                            vDec.releaseOutputBuffer(decStatus, false)
                        }

                        if ((decBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderEos = true
                            if (!encoderSignaledEos) {
                                activeEnc.signalEndOfInputStream()
                                encoderSignaledEos = true
                            }
                        }
                    }
                }

                // C. Drain Encoder -> Muxer
                while (true) {
                    if (isCancelled()) return false
                    if (activeWatchdog.isStalled || activeWatchdog.evaluateNow()) {
                        stalledOut?.set(true)
                        throw CodecStallException("pip_proxy_encode_drain", activeWatchdog.lastStalledDurationMs)
                    }
                    val encStatus = activeEnc.dequeueOutputBuffer(encBufferInfo, 5_000L)
                    if (encStatus == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        activeWatchdog.markProgress()
                        if (!muxerStarted) {
                            val newFormat = activeEnc.outputFormat
                            videoTrackIndexInMuxer = mux.addTrack(newFormat)
                            mux.start()
                            muxerStarted = true
                        }
                    } else if (encStatus >= 0) {
                        activeWatchdog.markProgress()
                        val outBuf = activeEnc.getOutputBuffer(encStatus)
                        if (outBuf != null) {
                            if ((encBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                encBufferInfo.size = 0
                            }
                            if (encBufferInfo.size > 0 && muxerStarted) {
                                if (encBufferInfo.presentationTimeUs <= lastMuxedPtsUs) {
                                    encBufferInfo.presentationTimeUs = lastMuxedPtsUs + 100L
                                }
                                if (encBufferInfo.presentationTimeUs < 0L) {
                                    encBufferInfo.presentationTimeUs = 0L
                                }
                                lastMuxedPtsUs = encBufferInfo.presentationTimeUs
                                outBuf.position(encBufferInfo.offset)
                                outBuf.limit(encBufferInfo.offset + encBufferInfo.size)
                                mux.writeSampleData(videoTrackIndexInMuxer, outBuf, encBufferInfo)
                            }
                        }
                        activeEnc.releaseOutputBuffer(encStatus, false)
                        if ((encBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderEos = true
                            break
                        }
                    }
                }

                if (decoderEos && !encoderEos) {
                    eosRetries++
                    if (eosRetries > 200) {
                        break
                    }
                }
            }

            if (!muxerStarted || lastMuxedPtsUs < 0L) {
                return false
            }
            // Finalize MP4 container inside try block so muxer.stop() errors fail cleanly.
            mux.stop()
            muxerStarted = false
            return true
        } catch (t: Throwable) {
            if (t is CodecStallException) {
                stalledOut?.set(true)
            }
            return false
        } finally {
            try { watchdog?.stop() } catch (_: Throwable) {}
            activeFrameGate = null
            try { extractor.release() } catch (_: Throwable) {}
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { decoderSurface?.release() } catch (_: Throwable) {}
            try { surfaceTexture?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { surfaceTexture?.release() } catch (_: Throwable) {}
            try { frameCallbackThread?.quitSafely() } catch (_: Throwable) {}
            try { renderer?.release() } catch (_: Throwable) {}
            if (texIds[0] != 0) {
                try { GLES20.glDeleteTextures(1, texIds, 0) } catch (_: Throwable) {}
            }
            if (eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                } catch (_: Throwable) {}
                if (eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                    try { EGL14.eglDestroySurface(eglDisplay, eglSurface) } catch (_: Throwable) {}
                }
                if (eglContext != null && eglContext != EGL14.EGL_NO_CONTEXT) {
                    try { EGL14.eglDestroyContext(eglDisplay, eglContext) } catch (_: Throwable) {}
                }
                // Never call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY): it is process-shared with Preview/HWUI.
                try { EGL14.eglReleaseThread() } catch (_: Throwable) {}
            }
            try { encoderInputSurface?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {}
            }
            try { muxer?.release() } catch (_: Throwable) {}
        }
    }

    private fun createDecoderWithSwFallback(
        mime: String,
        format: MediaFormat,
        surface: Surface,
        preferSoftwareOnly: Boolean = false,
        disableOperatingRateKey: Boolean = false
    ): Pair<MediaCodec, Boolean>? {
        if (disableOperatingRateKey) {
            try {
                if (format.containsKey(MediaFormat.KEY_OPERATING_RATE)) {
                    format.removeKey(MediaFormat.KEY_OPERATING_RATE)
                }
            } catch (_: Throwable) {}
        }
        var dec: MediaCodec? = null
        if (!preferSoftwareOnly) {
            try { format.setInteger(MediaFormat.KEY_PRIORITY, 1) } catch (_: Throwable) {}
            try {
                dec = MediaCodec.createDecoderByType(mime)
                dec.configure(format, surface, null, 0)
                dec.start()
                val isHw = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) dec.codecInfo.isHardwareAccelerated
                    else !dec.name.startsWith("c2.android.", ignoreCase = true) &&
                        !dec.name.startsWith("OMX.google.", ignoreCase = true)
                } catch (_: Throwable) {
                    true
                }
                return Pair(dec, isHw)
            } catch (_: Throwable) {
                try { dec?.release() } catch (_: Throwable) {}
                dec = null
            }
        }

        val swName = findSoftwareDecoderName(mime)
        if (swName != null) {
            try {
                val swDec = MediaCodec.createByCodecName(swName)
                dec = swDec
                swDec.configure(format, surface, null, 0)
                swDec.start()
                return Pair(swDec, false)
            } catch (_: Throwable) {
                try { dec?.release() } catch (_: Throwable) {}
                dec = null
            }
        }

        // Last resort when preferSoftwareOnly found no named SW decoder for this MIME
        if (preferSoftwareOnly) {
            return try {
                val fallbackDec = MediaCodec.createDecoderByType(mime)
                dec = fallbackDec
                fallbackDec.configure(format, surface, null, 0)
                fallbackDec.start()
                Pair(fallbackDec, true)
            } catch (_: Throwable) {
                try { dec?.release() } catch (_: Throwable) {}
                null
            }
        }
        return null
    }

    private fun findSoftwareDecoderName(mime: String): String? {
        return try {
            val infos = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            infos.firstOrNull { info ->
                if (info.isEncoder) return@firstOrNull false
                val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    info.name.startsWith("omx.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true)
                }
                isSw && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }?.name
        } catch (_: Throwable) {
            null
        }
    }

    fun cancelAll() {
        try { activeFrameGate?.cancel() } catch (_: Throwable) {}
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }

    fun release() {
        cancelAll()
        try {
            job.cancel()
        } catch (_: Throwable) {}
    }

    private class TextureRenderer {
        private val vertexShaderCode = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uSTMatrix;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """.trimIndent()

        private val fragmentShaderCode = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """.trimIndent()

        private var program = 0
        private var uSTMatrixHandle = 0
        private var aPositionHandle = 0
        private var aTextureHandle = 0

        private val triangleVerticesData = floatArrayOf(
            -1.0f, -1.0f, 0f, 0f, 0f,
             1.0f, -1.0f, 0f, 1f, 0f,
            -1.0f,  1.0f, 0f, 0f, 1f,
             1.0f,  1.0f, 0f, 1f, 1f
        )
        private val triangleVertices = ByteBuffer.allocateDirect(triangleVerticesData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(triangleVerticesData)
                position(0)
            }

        fun init() {
            val vShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
            val fShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vShader)
            GLES20.glAttachShader(program, fShader)
            GLES20.glLinkProgram(program)
            GLES20.glDeleteShader(vShader)
            GLES20.glDeleteShader(fShader)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                program = 0
                throw IllegalStateException("PipProxy shader link failed: $log")
            }
            aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
            uSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
        }

        fun draw(stMatrix: FloatArray, textureId: Int) {
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            triangleVertices.position(0)
            GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 5 * 4, triangleVertices)
            GLES20.glEnableVertexAttribArray(aPositionHandle)

            triangleVertices.position(3)
            GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 5 * 4, triangleVertices)
            GLES20.glEnableVertexAttribArray(aTextureHandle)

            GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun release() {
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
        }

        private fun loadShader(type: Int, shaderCode: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("PipProxy shader compile failed: $log")
            }
            return shader
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        const val MAX_ACCEPTABLE_PROXY_GOP_FRAMES: Int = 15

        internal fun isAcceptableProxyGop(
            maxNonSyncRun: Int,
            totalSamples: Int,
            maxGopFrames: Int = MAX_ACCEPTABLE_PROXY_GOP_FRAMES
        ): Boolean {
            if (totalSamples <= 0) return false
            val limit = maxGopFrames.coerceAtLeast(1)
            return maxNonSyncRun in 0 until limit
        }

        internal fun mapExtractorFlagsToCodecFlags(extractorFlags: Int): Int {
            var codecFlags = 0
            if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            }
            if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
            }
            return codecFlags
        }
    }
}
