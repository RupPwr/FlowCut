package com.flowcut.app.engine.nativeengine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.MemoryPressureCoordinator
import com.flowcut.app.engine.perf.MemoryPressureLevel
import com.flowcut.app.engine.perf.MemoryTrimParticipant
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Transition
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Drives the C++20 Native Preview Pipeline via a plain Android [SurfaceView] -> `ANativeWindow`
 * owned by C++ `NativeRenderThread` (EGL 1.5 / OpenGL ES 3.0) with zero Java `GLSurfaceView` or
 * Java `Choreographer` loop.
 *
 * Phase 2C upgrades:
 *  - Allocates 6 OES surface slots (`0` = Main A, `1..4` = PiP 0..3, `5` = Main B) and alternates
 *    sequential main clips across Main A <-> Main B for 0-black-frame dual-slot gapless cuts.
 *  - Configures unlimited FFmpeg `libswresample` audio tracks (Main + PiP + `LayerType.AUDIO`)
 *    with per-track fade-in/fade-out envelopes and speed.
 *  - Exposes zero-black-frame `setScrubbing(Boolean)` routed directly to C++ `NativeDecoderPool`.
 */
class NativePreviewController(
    context: Context,
    private val onFirstFrameLatched: () -> Unit = {},
    private val onExternalPlaybackPause: (() -> Unit)? = null
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val controlThread = HandlerThread("FlowCutNativeControlThread").apply { start() }
    private val controlHandler = Handler(controlThread.looper)
    private val frameCallbackThread = HandlerThread("FlowCutFrameCallbackThread").apply { start() }
    private val frameCallbackHandler = Handler(frameCallbackThread.looper)
    private val slotLock = Any()
    private val syncLock = Any()

    private val sessionHandle: Long = run {
        NativeEngineConfig.initialize(appContext)
        NativeEngineCircuitBreaker.markNativeInitStarted(appContext)
        NativeEngineBridge.setSafeMode(NativeEngineConfig.isSafeModeActive())
        NativeEngineBridge.createSession()
    }
    private val exportSuspendGuard = NativeExportSuspendGuard()
    private val backgroundLifecycleState = NativeBackgroundLifecycleState()
    private val oesTexIds = IntArray(NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS)
    private val boundOesTexIds = IntArray(NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS)
    private val surfaceTextures = arrayOfNulls<SurfaceTexture>(NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS)
    private val surfaces = arrayOfNulls<Surface>(NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS)

    private var slotsInitialized: Boolean = false
    private var poolConfigured: Boolean = false
    private var snapshotVersion: Long = 0L
    private var reusableSnapshotBuffer: ByteBuffer? = null
    private var lastAttachedSnapshot: NativeTimelineSnapshotData? = null
    private var lastAudioItems: List<NativeSnapshotAudioItem> = emptyList()
    private val attachedItemIds = HashSet<Int>()
    private val mainSlotByItemId = HashMap<Int, Int>()
    private val pipSlotByItemId = HashMap<Int, Int>()
    private val registeredStaticKeys = HashSet<String>()
    private val overlayTextureUploader = NativeOverlayTextureUploader(appContext)
    private val renderStateSyncPending = AtomicBoolean(false)
    private val pendingCommitForceAttachAll = AtomicBoolean(false)
    private val hasRenderStateDirty = AtomicBoolean(false)

    private val scrubLock = Any()
    private val scrubCoalescer = TwoStageScrubCoalescer(resolveScrubThrottleMs())
    private var scrubFlushScheduled: Boolean = false
    private val scrubFlushRunnable = Runnable {
        val action = synchronized(scrubLock) {
            scrubFlushScheduled = false
            scrubCoalescer.onCoalescedTimerFired(SystemClock.uptimeMillis())
        }
        if (!released && sessionHandle != 0L && action is TwoStageScrubCoalescer.Action.DispatchFastKeyframeSeek) {
            dispatchNativeSeek(action.targetMs, isFastScrubbing = true)
        }
    }

    @Volatile private var glReady: Boolean = false
    @Volatile private var playing: Boolean = false
    @Volatile private var scrubbing: Boolean = false
    @Volatile private var released: Boolean = false
    @Volatile private var firstFrameReported: Boolean = false
    @Volatile private var hasCommittedInitialSnapshot: Boolean = false
    @Volatile private var lastCommittedSnapshotData: NativeTimelineSnapshotData? = null
    @Volatile private var lastCommittedOverlays: List<OverlayItem> = emptyList()
    @Volatile private var currentAspectRatio: Float = 16f / 9f
    @Volatile private var cachedClips: List<Clip> = emptyList()
    @Volatile private var cachedOverlays: List<OverlayItem> = emptyList()
    @Volatile private var cachedTimeMaps: Map<String, TimeMap> = emptyMap()
    @Volatile private var cachedTransitions: List<Transition> = emptyList()

    private val noisyReceiverRegistered = AtomicBoolean(false)
    private val audioFocusCoordinator = PreviewAudioFocusCoordinator(
        gateway = PreviewAudioFocusCoordinator.createAndroidGateway(appContext, mainHandler) { focusChange ->
            handleAudioFocusChangeInternal(focusChange)
        },
        onPauseRequested = { pauseFromAudioPolicy() },
        onDuckGainChanged = { gain ->
            if (!released && sessionHandle != 0L) {
                NativeEngineBridge.setAudioDuckGain(sessionHandle, gain)
            }
        }
    )
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (released) return
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                audioFocusCoordinator.handleBecomingNoisy()
            }
        }
    }

    private fun handleAudioFocusChangeInternal(focusChange: Int) {
        if (!released) {
            audioFocusCoordinator.handleAudioFocusChange(focusChange)
        }
    }

    private fun pauseFromAudioPolicy() {
        if (released || sessionHandle == 0L) return
        if (playing) {
            setPlaying(false)
            notifyExternalPlaybackPauseOnMain()
        }
    }

    private fun notifyExternalPlaybackPauseOnMain() {
        val cb = onExternalPlaybackPause ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cb.invoke()
        } else {
            mainHandler.post {
                if (!released) cb.invoke()
            }
        }
    }

    private fun registerBecomingNoisyReceiver() {
        if (!noisyReceiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(becomingNoisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(becomingNoisyReceiver, filter)
            }
        } catch (_: Throwable) {
            noisyReceiverRegistered.set(false)
        }
    }

    private fun unregisterBecomingNoisyReceiver() {
        if (!noisyReceiverRegistered.compareAndSet(true, false)) return
        try {
            appContext.unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Throwable) {
        }
    }

    private val controlSyncRunnable = Runnable {
        renderStateSyncPending.set(false)
        val forceAttach = pendingCommitForceAttachAll.getAndSet(false)
        if (!released && sessionHandle != 0L && (cachedClips.isNotEmpty() || forceAttach)) {
            commitSnapshotAndIncrementalMedia(forceAttachAll = forceAttach)
        }
    }

    private fun scheduleCommitOnControlThread(forceAttachAll: Boolean = false) {
        if (released || sessionHandle == 0L) return
        if (forceAttachAll) {
            pendingCommitForceAttachAll.set(true)
        }
        if (renderStateSyncPending.compareAndSet(false, true)) {
            controlHandler.post(controlSyncRunnable)
        }
    }

    private val renderStateChangeListener: () -> Unit = {
        if (!released && sessionHandle != 0L && cachedClips.isNotEmpty()) {
            hasRenderStateDirty.set(true)
            scheduleCommitOnControlThread(forceAttachAll = false)
        }
    }

    private val memoryTrimParticipant = MemoryTrimParticipant { level ->
        if (released || sessionHandle == 0L) return@MemoryTrimParticipant
        val nativeLevel = NativeTierBudgetPolicy.mapMemoryPressureToNativeTrimLevel(level)
        controlHandler.post {
            if (released || sessionHandle == 0L) return@post
            NativeEngineBridge.trimMemory(sessionHandle, nativeLevel)
            if (level != MemoryPressureLevel.SOFT) {
                synchronized(syncLock) {
                    overlayTextureUploader.reset()
                }
            }
        }
    }

    private val firstFrameCheckRunnable = object : Runnable {
        private var remainingChecks: Int = 0

        fun schedule(checks: Int = 8) {
            if (firstFrameReported || released) return
            remainingChecks = maxOf(remainingChecks, checks)
            mainHandler.removeCallbacks(this)
            mainHandler.post(this)
        }

        override fun run() {
            if (released || firstFrameReported) return
            if (NativeEngineBridge.hasFirstMainFrame(sessionHandle)) {
                firstFrameReported = true
                onFirstFrameLatched()
                return
            }
            if (remainingChecks > 0) {
                remainingChecks--
                mainHandler.postDelayed(this, 16L)
            }
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            if (released || sessionHandle == 0L) return
            val frame = holder.surfaceFrame
            val width = if (frame != null && frame.width() > 0) frame.width() else surfaceView.width.coerceAtLeast(1)
            val height = if (frame != null && frame.height() > 0) frame.height() else surfaceView.height.coerceAtLeast(1)
            attachNativeWindow(holder.surface, width, height)
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (released || sessionHandle == 0L || width <= 0 || height <= 0) return
            if (!glReady) {
                attachNativeWindow(holder.surface, width, height)
            } else {
                NativeEngineBridge.resizeDisplaySurface(sessionHandle, width, height, resolveShortSideCap())
                NativeEngineBridge.requestRender(sessionHandle)
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            glReady = false
            backgroundLifecycleState.onSurfaceDestroyed()
            if (sessionHandle == 0L) return
            NativeEngineBridge.detachDisplaySurface(sessionHandle)
        }
    }

    val surfaceView: SurfaceView = SurfaceView(context).apply {
        holder.addCallback(surfaceCallback)
    }

    init {
        if (sessionHandle != 0L) {
            activeControllers.add(this)
            RenderStateStore.addStateChangeListener(renderStateChangeListener)
            MemoryPressureCoordinator.register(memoryTrimParticipant)
            registerBecomingNoisyReceiver()
        }
    }

    val isPlayingNow: Boolean
        get() = playing && !released

    /** Backwards-compatible alias for call sites expecting `glSurfaceView` (`View` / `SurfaceView`). */
    val glSurfaceView: SurfaceView
        get() = surfaceView

    /** Opaque native engine handle for ~2Hz Perf HUD polling when Native C++ mode is active. */
    internal val sessionHandleForMetrics: Long
        get() = if (released) 0L else sessionHandle

    fun syncTimeline(
        clips: List<Clip>,
        overlays: List<OverlayItem>,
        aspectRatio: Float,
        clipTimeMaps: Map<String, TimeMap> = emptyMap(),
        transitions: List<Transition> = emptyList()
    ) {
        if (released) return
        val safeAspect = if (aspectRatio.isFinite() && aspectRatio > 0.05f) aspectRatio else 16f / 9f
        if (hasCommittedInitialSnapshot &&
            !hasRenderStateDirty.get() &&
            !renderStateSyncPending.get() &&
            cachedClips == clips &&
            cachedOverlays == overlays &&
            cachedTimeMaps == clipTimeMaps &&
            cachedTransitions == transitions &&
            kotlin.math.abs(currentAspectRatio - safeAspect) < 1e-4f
        ) {
            return
        }
        cachedClips = clips
        cachedOverlays = overlays
        cachedTimeMaps = clipTimeMaps
        cachedTransitions = transitions
        currentAspectRatio = safeAspect
        scheduleCommitOnControlThread(forceAttachAll = false)
    }

    fun setPlaying(isPlayingNow: Boolean) {
        if (released || sessionHandle == 0L || playing == isPlayingNow) return
        if (isPlayingNow) {
            if (!exportSuspendGuard.canStartPlayback()) {
                Log.d(DIAG_TAG, "Ignoring play() while NativePreviewController is suspended for export")
                return
            }
            if (!audioFocusCoordinator.requestFocusForPlaybackStart()) {
                Log.w(DIAG_TAG, "AudioFocus denied; keeping preview playback paused")
                playing = false
                NativeEngineBridge.pause(sessionHandle)
                NativeEngineBridge.requestRender(sessionHandle)
                notifyExternalPlaybackPauseOnMain()
                return
            }
            playing = true
            scrubbing = false
            cancelPendingScrubFlush(resetCoalescer = true)
            var started = NativeEngineBridge.play(sessionHandle)
            if (!started) {
                Log.w(DIAG_TAG, "NativeEngineBridge.play() returned false; retrying once safely")
                started = NativeEngineBridge.play(sessionHandle)
            }
            if (!started) {
                Log.w(DIAG_TAG, "NativeEngineBridge.play() failed after retry; rolling back playback state cleanly")
                playing = false
                NativeEngineBridge.pause(sessionHandle)
                NativeEngineBridge.requestRender(sessionHandle)
                audioFocusCoordinator.abandonFocusOnPauseOrStop()
                notifyExternalPlaybackPauseOnMain()
                return
            }
            firstFrameCheckRunnable.schedule(checks = 12)
        } else {
            playing = false
            NativeEngineBridge.pause(sessionHandle)
            NativeEngineBridge.requestRender(sessionHandle)
            audioFocusCoordinator.abandonFocusOnPauseOrStop()
        }
    }

    /**
     * Enables/disables two-stage scrubbing mode:
     * - `isScrubbingNow == true`: fast keyframe-only snap (`AVSEEK_FLAG_BACKWARD`) with latest-wins coalescing.
     * - `isScrubbingNow == false`: immediately cancels pending throttled scrub and performs exact frame-accurate settle seek.
     */
    fun setScrubbing(isScrubbingNow: Boolean) {
        if (released || sessionHandle == 0L || scrubbing == isScrubbingNow) return
        scrubbing = isScrubbingNow
        if (isScrubbingNow) {
            playing = false
            audioFocusCoordinator.abandonFocusOnPauseOrStop()
            synchronized(scrubLock) {
                scrubCoalescer.onScrubStart()
            }
            NativeEngineBridge.setScrubbing(sessionHandle, true)
            NativeEngineBridge.requestRender(sessionHandle)
        } else {
            val settleAction = synchronized(scrubLock) {
                scrubFlushScheduled = false
                mainHandler.removeCallbacks(scrubFlushRunnable)
                scrubCoalescer.onScrubEnd()
            }
            NativeEngineBridge.setScrubbing(sessionHandle, false)
            if (settleAction is TwoStageScrubCoalescer.Action.DispatchExactSettleSeek) {
                dispatchNativeSeek(settleAction.targetMs, isFastScrubbing = false)
            } else {
                NativeEngineBridge.requestRender(sessionHandle)
            }
        }
    }

    /**
     * Seeks preview playhead to [positionMs].
     * When [isFastScrubbing] is true, redundant mid-drag seeks are latest-wins coalesced cleanly
     * (never queueing stale seeks) and decoded as fast nearest-keyframe snaps.
     * When [isFastScrubbing] is false, immediately performs an exact frame-accurate decode (`SEEK_EXACT`).
     */
    fun seekToMs(positionMs: Long, isFastScrubbing: Boolean = scrubbing) {
        if (released || sessionHandle == 0L) return
        val clampedMs = positionMs.coerceAtLeast(0L)
        if (exportSuspendGuard.isSuspended) {
            exportSuspendGuard.updatePreservedPlayheadIfSuspended(clampedMs)
            return
        }
        if (backgroundLifecycleState.isSuspendedForBackground) {
            backgroundLifecycleState.updatePreservedPlayheadIfSuspended(clampedMs)
            return
        }
        if (isFastScrubbing) {
            if (!scrubbing) {
                scrubbing = true
                playing = false
                audioFocusCoordinator.abandonFocusOnPauseOrStop()
                NativeEngineBridge.setScrubbing(sessionHandle, true)
            }
            val nowMs = SystemClock.uptimeMillis()
            val action = synchronized(scrubLock) {
                val res = scrubCoalescer.onScrubMove(clampedMs, nowMs)
                when (res) {
                    is TwoStageScrubCoalescer.Action.DispatchFastKeyframeSeek -> {
                        if (scrubFlushScheduled) {
                            scrubFlushScheduled = false
                            mainHandler.removeCallbacks(scrubFlushRunnable)
                        }
                    }
                    is TwoStageScrubCoalescer.Action.DeferFastKeyframeSeek -> {
                        if (!scrubFlushScheduled) {
                            scrubFlushScheduled = true
                            mainHandler.postDelayed(scrubFlushRunnable, res.delayMs)
                        }
                    }
                    else -> Unit
                }
                res
            }
            if (action is TwoStageScrubCoalescer.Action.DispatchFastKeyframeSeek) {
                dispatchNativeSeek(action.targetMs, isFastScrubbing = true)
            }
        } else {
            val wasScrubbing = scrubbing
            if (wasScrubbing) {
                scrubbing = false
            }
            synchronized(scrubLock) {
                if (scrubFlushScheduled) {
                    scrubFlushScheduled = false
                    mainHandler.removeCallbacks(scrubFlushRunnable)
                }
                scrubCoalescer.onDirectSeek(clampedMs)
            }
            if (wasScrubbing) {
                NativeEngineBridge.setScrubbing(sessionHandle, false)
            }
            dispatchNativeSeek(clampedMs, isFastScrubbing = false)
        }
    }

    private fun dispatchNativeSeek(positionMs: Long, isFastScrubbing: Boolean) {
        if (released || sessionHandle == 0L) return
        val targetUs = positionMs.coerceAtLeast(0L) * 1000L
        NativeEngineBridge.seekTo(sessionHandle, targetUs)
        NativeEngineBridge.updateVisibleWindow(sessionHandle, targetUs)
        NativeEngineBridge.requestRender(sessionHandle)
        if (!isFastScrubbing) {
            firstFrameCheckRunnable.schedule(checks = 8)
        }
    }

    private fun cancelPendingScrubFlush(resetCoalescer: Boolean) {
        synchronized(scrubLock) {
            scrubFlushScheduled = false
            mainHandler.removeCallbacks(scrubFlushRunnable)
            if (resetCoalescer) {
                scrubCoalescer.reset()
            }
        }
    }

    private fun resolveScrubThrottleMs(): Long {
        val matrix = DeviceCapabilityStore.currentMatrix()
        val cap = NativePreviewLayoutMath.resolvePreviewShortSideCap(matrix)
        val tier = when {
            NativeEngineConfig.isSafeModeActive() || cap <= 540 -> NativePerformanceGovernorPolicy.Tier.LOW
            cap <= 720 -> NativePerformanceGovernorPolicy.Tier.MID
            else -> NativePerformanceGovernorPolicy.Tier.HIGH
        }
        return PreviewSmoothnessPolicy.pacingProfileFor(tier).scrubThrottleIntervalMs
    }

    /** Triggers a coalesced snapshot commit (if state changed) and immediate C++ GLES re-render. */
    fun requestRender() {
        if (released || sessionHandle == 0L) return
        if (cachedClips.isNotEmpty()) {
            scheduleCommitOnControlThread(forceAttachAll = false)
        }
        NativeEngineBridge.requestRender(sessionHandle)
    }

    /**
     * Samples the RGB color at normalized preview coordinates (`normX`, `normY` in `[0, 1]`)
     * directly from the active [SurfaceView] via `PixelCopy` (API 30+), invoking [onSampled]
     * on the Main thread.
     */
    fun samplePreviewPixel(
        normX: Float,
        normY: Float,
        onSampled: (Int) -> Unit
    ) {
        if (released) return
        val sv = surfaceView
        val surface = sv.holder?.surface ?: return
        if (!surface.isValid || sv.width <= 0 || sv.height <= 0) return
        val sampleW = 160
        val sampleH = 160
        val bmp = try {
            android.graphics.Bitmap.createBitmap(sampleW, sampleH, android.graphics.Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return
        }
        val clampedX = normX.coerceIn(0f, 1f)
        val clampedY = normY.coerceIn(0f, 1f)
        try {
            android.view.PixelCopy.request(
                sv,
                bmp,
                { copyResult ->
                    try {
                        if (copyResult == android.view.PixelCopy.SUCCESS) {
                            val px = (clampedX * (sampleW - 1)).toInt().coerceIn(0, sampleW - 1)
                            val py = (clampedY * (sampleH - 1)).toInt().coerceIn(0, sampleH - 1)
                            val argb = bmp.getPixel(px, py) or (0xFF shl 24)
                            mainHandler.post { onSampled(argb) }
                        }
                    } finally {
                        bmp.recycle()
                    }
                },
                frameCallbackHandler
            )
        } catch (_: Throwable) {
            bmp.recycle()
        }
    }

    fun currentMasterClockMs(): Long {
        if (exportSuspendGuard.isSuspended) return exportSuspendGuard.preservedPlayheadMs
        if (backgroundLifecycleState.isSuspendedForBackground) return backgroundLifecycleState.lastPreservedPlayheadMs
        return if (sessionHandle == 0L) 0L else NativeEngineBridge.getMasterClockUs(sessionHandle) / 1000L
    }

    /**
     * Suspends playback, Oboe audio, vsync ticks, and all hardware video decoders/surface textures
     * before an export starts so chipset MediaCodec slots and RAM never collide.
     * Preserves the active timeline snapshot, cached media graph, and current playhead timestamp.
     */
    fun suspendForExport() {
        if (released || sessionHandle == 0L) return
        val currentPlayheadMs = currentMasterClockMs()
        if (!exportSuspendGuard.onSuspend(currentPlayheadMs, playing)) return

        playing = false
        scrubbing = false
        audioFocusCoordinator.abandonFocusOnPauseOrStop()
        syncQuirkTelemetryFromNative()
        mainHandler.removeCallbacks(firstFrameCheckRunnable)
        NativeEngineBridge.suspendForExport(sessionHandle)

        synchronized(slotLock) {
            releaseSlotsLocked()
            slotsInitialized = false
        }
        synchronized(syncLock) {
            attachedItemIds.clear()
            mainSlotByItemId.clear()
            pipSlotByItemId.clear()
            registeredStaticKeys.clear()
            overlayTextureUploader.reset()
            lastAttachedSnapshot = null
            lastAudioItems = emptyList()
            poolConfigured = false
        }
        firstFrameReported = false
        Log.d(
            DIAG_TAG,
            "NativePreviewController suspended for export (handle=$sessionHandle preservedPlayheadMs=$currentPlayheadMs)"
        )
    }

    /**
     * Lazily restores preview decoders and surface slots at the preserved playhead after export
     * completes, cancels, or fails, and renders the current frame without black screen or state loss.
     */
    fun resumeAfterExport() {
        if (released || sessionHandle == 0L) return
        val restoredPlayheadMs = exportSuspendGuard.onResume() ?: return

        controlHandler.post {
            if (released || sessionHandle == 0L || exportSuspendGuard.isSuspended) return@post
            NativeEngineBridge.resumeAfterExport(sessionHandle)
            if (glReady && oesTexIds[0] != 0) {
                val slotsRebuilt = ensureSurfaceSlotsLocked()
                commitSnapshotAndIncrementalMedia(forceAttachAll = true || slotsRebuilt)
                val targetUs = restoredPlayheadMs.coerceAtLeast(0L) * 1000L
                NativeEngineBridge.seekTo(sessionHandle, targetUs)
                NativeEngineBridge.updateVisibleWindow(sessionHandle, targetUs)
                NativeEngineBridge.requestRender(sessionHandle)
                firstFrameCheckRunnable.schedule(checks = 12)
            }
            Log.d(
                DIAG_TAG,
                "NativePreviewController resumed after export (handle=$sessionHandle restoredPlayheadMs=$restoredPlayheadMs glReady=$glReady)"
            )
        }
    }

    val isSuspendedForExport: Boolean
        get() = exportSuspendGuard.isSuspended

    fun onHostPause() {
        if (released) return
        setPlaying(false)
        syncQuirkTelemetryFromNative()
    }

    /**
     * Called on Android `ON_STOP`: cleanly suspends active hardware video decoders, closes the
     * Oboe audio stream, trims GPU caches, and preserves the exact playhead for foreground restore.
     */
    fun onHostStop() {
        if (released || sessionHandle == 0L || exportSuspendGuard.isSuspended) return
        val currentPlayheadMs = currentMasterClockMs()
        if (!backgroundLifecycleState.onStop(currentPlayheadMs)) return

        playing = false
        scrubbing = false
        cancelPendingScrubFlush(resetCoalescer = true)
        firstFrameReported = false
        audioFocusCoordinator.abandonFocusOnPauseOrStop()
        mainHandler.removeCallbacks(firstFrameCheckRunnable)

        controlHandler.post {
            if (released || sessionHandle == 0L || exportSuspendGuard.isSuspended) return@post
            NativeEngineBridge.suspendForBackground(sessionHandle)
            synchronized(syncLock) {
                overlayTextureUploader.reset()
                // Native suspendForBackground() releases retained audio FDs; clearing lastAudioItems
                // guarantees onHostResume() re-supplies fresh PFDs even if the Surface is preserved.
                lastAudioItems = emptyList()
            }
            Log.d(
                DIAG_TAG,
                "NativePreviewController suspended on ON_STOP (handle=$sessionHandle playheadMs=$currentPlayheadMs)"
            )
        }
    }

    fun onHostResume() {
        if (released || sessionHandle == 0L || exportSuspendGuard.isSuspended) return
        val restoreDirective = backgroundLifecycleState.onResume()
        if (restoreDirective != null) {
            dispatchBackgroundRestore(restoreDirective, slotsRebuilt = false)
        } else if (glReady) {
            NativeEngineBridge.requestRender(sessionHandle)
        }
    }

    private fun dispatchBackgroundRestore(
        directive: NativeBackgroundLifecycleState.RestoreDirective,
        slotsRebuilt: Boolean
    ) {
        controlHandler.post {
            if (released || sessionHandle == 0L || exportSuspendGuard.isSuspended || !glReady) return@post
            val rebuiltNow = slotsRebuilt || ensureSurfaceSlotsLocked()
            NativeEngineBridge.resumeFromBackground(sessionHandle)
            commitSnapshotAndIncrementalMedia(forceAttachAll = directive.forceReattachLayers || rebuiltNow)
            val targetUs = directive.playheadMs.coerceAtLeast(0L) * 1000L
            NativeEngineBridge.seekTo(sessionHandle, targetUs)
            NativeEngineBridge.updateVisibleWindow(sessionHandle, targetUs)
            NativeEngineBridge.requestRender(sessionHandle)
            firstFrameCheckRunnable.schedule(checks = 12)
            Log.d(
                DIAG_TAG,
                "NativePreviewController restored from background (handle=$sessionHandle playheadMs=${directive.playheadMs} forceReattach=${directive.forceReattachLayers || rebuiltNow})"
            )
        }
    }

    fun release() {
        if (released) return
        released = true
        activeControllers.remove(this)
        RenderStateStore.removeStateChangeListener(renderStateChangeListener)
        MemoryPressureCoordinator.unregister(memoryTrimParticipant)
        unregisterBecomingNoisyReceiver()
        audioFocusCoordinator.abandonFocusOnPauseOrStop()
        syncQuirkTelemetryFromNative()
        playing = false
        scrubbing = false
        cancelPendingScrubFlush(resetCoalescer = true)
        renderStateSyncPending.set(false)
        pendingCommitForceAttachAll.set(false)
        backgroundLifecycleState.reset()
        controlHandler.removeCallbacksAndMessages(null)
        frameCallbackHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacks(firstFrameCheckRunnable)
        try { surfaceView.holder.removeCallback(surfaceCallback) } catch (_: Throwable) {}
        if (sessionHandle != 0L) {
            NativeEngineBridge.destroySession(sessionHandle)
        }
        synchronized(slotLock) {
            releaseSlotsLocked()
            slotsInitialized = false
        }
        synchronized(syncLock) {
            attachedItemIds.clear()
            mainSlotByItemId.clear()
            pipSlotByItemId.clear()
            registeredStaticKeys.clear()
            overlayTextureUploader.reset()
            lastAttachedSnapshot = null
            lastAudioItems = emptyList()
            reusableSnapshotBuffer = null
        }
        glReady = false
        try { controlThread.quitSafely() } catch (_: Throwable) {}
        try { frameCallbackThread.quitSafely() } catch (_: Throwable) {}
        Log.d(DIAG_TAG, "NativePreviewController released (handle=$sessionHandle)")
    }

    private fun resolveShortSideCap(): Int {
        val baseCap = NativePreviewLayoutMath.resolvePreviewShortSideCap(DeviceCapabilityStore.currentMatrix())
        return if (NativeEngineConfig.isSafeModeActive()) minOf(baseCap, 540) else baseCap
    }

    private fun attachNativeWindow(surface: Surface, width: Int, height: Int) {
        val cap = resolveShortSideCap()
        val ok = NativeEngineBridge.attachDisplaySurface(
            handle = sessionHandle,
            surface = surface,
            width = width,
            height = height,
            shortSideCapPx = cap,
            outOesTexIds = oesTexIds
        )
        Log.d(
            DIAG_TAG,
            "Display surface attached: ok=$ok handle=$sessionHandle size=${width}x$height cap=$cap oes=${oesTexIds.joinToString(",")}"
        )
        if (!ok || oesTexIds[0] == 0) return

        glReady = true
        NativeEngineCircuitBreaker.markNativeInitSucceeded(appContext)
        val restoreDirective = backgroundLifecycleState.onSurfaceCreated()
        if (exportSuspendGuard.isSuspended) {
            Log.d(DIAG_TAG, "Display surface re-attached while export suspended; deferring slot/decoder allocation")
            return
        }
        val slotsRebuilt = ensureSurfaceSlotsLocked()
        if (restoreDirective != null) {
            dispatchBackgroundRestore(restoreDirective, slotsRebuilt = slotsRebuilt)
        } else if (!backgroundLifecycleState.isSuspendedForBackground) {
            scheduleCommitOnControlThread(forceAttachAll = slotsRebuilt)
            NativeEngineBridge.requestRender(sessionHandle)
            firstFrameCheckRunnable.schedule(checks = 12)
        }
    }

    private fun ensureSurfaceSlotsLocked(): Boolean {
        synchronized(slotLock) {
            if (slotsInitialized && oesTexIds.contentEquals(boundOesTexIds)) {
                return false
            }
            releaseSlotsLocked()
            for (slot in 0 until NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS) {
                val texId = oesTexIds[slot]
                boundOesTexIds[slot] = texId
                if (texId == 0) continue
                val st = SurfaceTexture(texId).apply {
                    setOnFrameAvailableListener({
                        if (!released && sessionHandle != 0L) {
                            NativeEngineBridge.markSlotFrameAvailable(sessionHandle, slot)
                            // During playback, AChoreographer vsync drives swaps cleanly at display cadence;
                            // avoid off-vsync double swaps except when paused or before playback starts.
                            if (!playing) {
                                NativeEngineBridge.requestRender(sessionHandle)
                            }
                            val isMainSlot = slot == NativeVideoLayerSpec.MAIN_SLOT_A ||
                                slot == NativeVideoLayerSpec.MAIN_SLOT_B
                            if (isMainSlot && !firstFrameReported) {
                                firstFrameCheckRunnable.schedule(checks = 4)
                            }
                        }
                    }, frameCallbackHandler)
                }
                surfaceTextures[slot] = st
                surfaces[slot] = Surface(st)
                NativeEngineBridge.attachSlotSurfaceTexture(sessionHandle, slot, st)
            }
            slotsInitialized = true
            return true
        }
    }

    private fun commitSnapshotAndIncrementalMedia(forceAttachAll: Boolean) {
        if (released || sessionHandle == 0L) return
        synchronized(syncLock) {
            if (released) return
            hasRenderStateDirty.set(false)
            val overlaysCopy = cachedOverlays.toList()
            snapshotVersion += 1L
            val clipTimeSegments = NativeTimelineSnapshotMapper.buildClipTimeSegments(
                clips = cachedClips,
                clipTimeMaps = cachedTimeMaps,
                clipSpeedCurves = RenderStateStore.clipSpeedCurves
            )
            val nextSnapshot = NativeTimelineSnapshotMapper.buildSnapshot(
                version = snapshotVersion,
                clips = cachedClips,
                overlays = overlaysCopy,
                aspectRatio = currentAspectRatio,
                clipTimeMaps = cachedTimeMaps,
                transitions = cachedTransitions,
                clipKeyframes = RenderStateStore.clipKeyframes,
                clipTimeSegments = clipTimeSegments,
                clipMasks = RenderStateStore.clipMasks,
                clipAudioDsp = RenderStateStore.clipAudioDsp,
                clipVolumeKeyframes = RenderStateStore.clipVolumeKeyframes
            )

            val prevCommitted = if (forceAttachAll) null else lastCommittedSnapshotData
            if (prevCommitted != null &&
                glReady &&
                !exportSuspendGuard.isSuspended &&
                prevCommitted == nextSnapshot.copy(version = prevCommitted.version) &&
                lastCommittedOverlays == overlaysCopy
            ) {
                hasCommittedInitialSnapshot = true
                return
            }

            val (buf, writtenBytes) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(
                snapshot = nextSnapshot,
                reuseBuffer = reusableSnapshotBuffer
            )
            reusableSnapshotBuffer = buf
            val diffSummary = NativeEngineBridge.applyTimelineSnapshot(sessionHandle, buf, writtenBytes)

            if (!glReady || exportSuspendGuard.isSuspended) {
                return
            }

            val matrix = DeviceCapabilityStore.currentMatrix()
            val quirks = matrix.quirks
            if (!poolConfigured) {
                NativeEngineBridge.configureVideoPool(
                    sessionHandle,
                    NativePreviewLayoutMath.resolveMaxHardwareDecoders(matrix)
                )
                poolConfigured = true
            }

            val prevSnapshot = if (forceAttachAll) null else lastAttachedSnapshot
            if (forceAttachAll && attachedItemIds.isNotEmpty()) {
                for (id in attachedItemIds) {
                    NativeEngineBridge.detachVideoLayer(sessionHandle, id)
                }
                attachedItemIds.clear()
                mainSlotByItemId.clear()
                pipSlotByItemId.clear()
            }

            // Compute chronological Main A (slot 0) <-> Main B (slot 5) ping-pong assignments
            // strictly across hardware-decoded video clips (still & freeze clips use 0 HW decoder slots).
            val desiredMainSlotById = HashMap<Int, Int>(nextSnapshot.mainClips.size)
            var videoParity = 0
            for (mainClip in nextSnapshot.mainClips) {
                if (mainClip.usesStaticTextureCache) continue
                desiredMainSlotById[mainClip.itemId] = if (videoParity % 2 == 0) {
                    NativeVideoLayerSpec.MAIN_SLOT_A
                } else {
                    NativeVideoLayerSpec.MAIN_SLOT_B
                }
                videoParity++
            }

            val desiredPipSlotById = NativePreviewLayoutMath.assignPipSlots(
                items = nextSnapshot.overlayClips,
                existingAssignments = pipSlotByItemId
            )

            val videoDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(prevSnapshot, nextSnapshot)
            val audioChanged = forceAttachAll || lastAudioItems != nextSnapshot.audioItems

            // 0. Register FDs for any new still-image / .fcolor / freeze-frame clips (0 HW decoder slots).
            //    C++ synchronously ::dup()s every FD, so close each ParcelFileDescriptor immediately.
            val currentStaticKeys = HashSet<String>()
            for (mainClip in nextSnapshot.mainClips) {
                if (!mainClip.usesStaticTextureCache || mainClip.mediaUri.isBlank()) continue
                val cacheKey = staticCacheKey(mainClip)
                currentStaticKeys.add(cacheKey)
                if (registeredStaticKeys.add(cacheKey)) {
                    openReadOnlyPfd(mainClip.mediaUri)?.use { pfd ->
                        NativeEngineBridge.registerStaticMediaFd(
                            handle = sessionHandle,
                            cacheKey = cacheKey,
                            fd = pfd.fd,
                            length = pfd.statSize
                        )
                    }
                }
            }
            registeredStaticKeys.retainAll(currentStaticKeys)

            // 1. Incremental video detach/attach ONLY for Removed, MediaChanged, Added, or Main-slot swap.
            synchronized(slotLock) {
                for (entry in videoDiff) {
                    when (entry.kind) {
                        IncrementalVideoDiffKind.REMOVED -> {
                            NativeEngineBridge.detachVideoLayer(sessionHandle, entry.itemId)
                            attachedItemIds.remove(entry.itemId)
                            mainSlotByItemId.remove(entry.itemId)
                            pipSlotByItemId.remove(entry.itemId)
                        }
                        IncrementalVideoDiffKind.MEDIA_CHANGED -> {
                            NativeEngineBridge.detachVideoLayer(sessionHandle, entry.itemId)
                            attachedItemIds.remove(entry.itemId)
                        }
                        IncrementalVideoDiffKind.ADDED,
                        IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY -> Unit
                    }
                }

                // If a reorder/insertion flipped a main clip's alternating slot parity, re-attach it cleanly.
                val itemsToAttach = ArrayList<Pair<NativeSnapshotVideoItem, String>>()
                for (entry in videoDiff) {
                    if (entry.kind == IncrementalVideoDiffKind.ADDED ||
                        entry.kind == IncrementalVideoDiffKind.MEDIA_CHANGED
                    ) {
                        entry.item?.let { itemsToAttach.add(it to entry.kind.name) }
                    }
                }
                for (mainClip in nextSnapshot.mainClips) {
                    if (mainClip.usesStaticTextureCache) continue
                    val desiredSlot = desiredMainSlotById[mainClip.itemId] ?: NativeVideoLayerSpec.MAIN_SLOT_A
                    val currentSlot = mainSlotByItemId[mainClip.itemId]
                    if (currentSlot != null && currentSlot != desiredSlot &&
                        attachedItemIds.contains(mainClip.itemId)
                    ) {
                        NativeEngineBridge.detachVideoLayer(sessionHandle, mainClip.itemId)
                        attachedItemIds.remove(mainClip.itemId)
                        mainSlotByItemId.remove(mainClip.itemId)
                        if (itemsToAttach.none { it.first.itemId == mainClip.itemId }) {
                            itemsToAttach.add(mainClip to "SLOT_PARITY_REBIND")
                        }
                    }
                }

                for (pipClip in nextSnapshot.overlayClips) {
                    if (pipClip.usesStaticTextureCache) continue
                    val desiredSlot = desiredPipSlotById[pipClip.itemId] ?: continue
                    val currentSlot = pipSlotByItemId[pipClip.itemId]
                    if (currentSlot != null && currentSlot != desiredSlot &&
                        attachedItemIds.contains(pipClip.itemId)
                    ) {
                        NativeEngineBridge.detachVideoLayer(sessionHandle, pipClip.itemId)
                        attachedItemIds.remove(pipClip.itemId)
                        pipSlotByItemId.remove(pipClip.itemId)
                        if (itemsToAttach.none { it.first.itemId == pipClip.itemId }) {
                            itemsToAttach.add(pipClip to "PIP_SLOT_REBIND")
                        }
                    } else if (!attachedItemIds.contains(pipClip.itemId) &&
                        itemsToAttach.none { it.first.itemId == pipClip.itemId }
                    ) {
                        itemsToAttach.add(pipClip to "PIP_DYNAMIC_ATTACH")
                    }
                }

                for ((item, reason) in itemsToAttach) {
                    if (item.usesStaticTextureCache || item.mediaUri.isBlank()) continue
                    val resolvedSlot = if (item.isMain) {
                        desiredMainSlotById[item.itemId] ?: NativeVideoLayerSpec.MAIN_SLOT_A
                    } else {
                        desiredPipSlotById[item.itemId] ?: -1
                    }
                    val targetSurface = if (resolvedSlot in 0 until NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS) {
                        surfaces[resolvedSlot]
                    } else {
                        null
                    } ?: continue

                    openReadOnlyPfd(item.mediaUri)?.use { pfd ->
                        val attached = NativeEngineBridge.attachVideoLayer(
                            handle = sessionHandle,
                            spec = NativeVideoLayerSpec(
                                layerId = item.itemId,
                                isMain = item.isMain,
                                zOrder = item.zOrder,
                                slotIndex = resolvedSlot,
                                fd = pfd.fd,
                                length = pfd.statSize,
                                timelineStartUs = item.timelineStartUs,
                                timelineEndUs = item.timelineEndUs,
                                sourceInUs = item.sourceStartUs,
                                playbackRate = if (item.playbackRate > 0f) item.playbackRate else 1.0f,
                                targetMaxFps = if (item.isMain) {
                                    item.frameRate.coerceIn(15, 60).toFloat()
                                } else {
                                    matrix.qualityBudget.pipUpdateFps.toFloat()
                                },
                                disableOperatingRateKey = quirks.disableOperatingRateKey,
                                preferSoftwareDecode = if (item.isMain) {
                                    quirks.preferSoftwareMainDecode
                                } else {
                                    quirks.preferSoftwarePipDecode
                                }
                            ),
                            surface = targetSurface
                        )
                        if (attached) {
                            attachedItemIds.add(item.itemId)
                            if (item.isMain) {
                                mainSlotByItemId[item.itemId] = resolvedSlot
                            } else {
                                pipSlotByItemId[item.itemId] = resolvedSlot
                            }
                        }
                        Log.d(
                            DIAG_TAG,
                            "Incremental attach itemId=${item.itemId} isMain=${item.isMain} slot=$resolvedSlot reason=$reason attached=$attached"
                        )
                    }
                }
            }

            // 2. Audio track sync:
            //    - Fast path (`H-1`): when only volume, mute, fades, DSP, keyframes, or animations changed,
            //      update parameters in-place with ZERO PFD opens, ZERO decoder teardown, and ZERO flush.
            //    - Structural path: deduplicate Kotlin PFDs by canonical URI and reconfigure tracks.
            if (audioChanged) {
                val canIncrementalUpdate = !forceAttachAll &&
                    canUseIncrementalAudioParamUpdate(lastAudioItems, nextSnapshot.audioItems)
                var updatedInPlace = false
                if (canIncrementalUpdate) {
                    val paramSpecs = ArrayList<NativeAudioTrackSpec>(nextSnapshot.audioItems.size)
                    for (audio in nextSnapshot.audioItems) {
                        if (audio.mediaUri.isBlank() || audio.isFreeze) continue
                        paramSpecs.add(
                            NativeAudioTrackSpec(
                                fd = -1,
                                length = 0L,
                                timelineStartUs = audio.timelineStartUs,
                                timelineEndUs = audio.timelineEndUs,
                                sourceInUs = audio.sourceStartUs,
                                volume = audio.volume,
                                muted = audio.muted,
                                fadeInUs = audio.fadeInUs,
                                fadeOutUs = audio.fadeOutUs,
                                speed = audio.speed,
                                trackKind = audio.trackKind,
                                audioDsp = audio.audioDsp,
                                volumeKeyframes = audio.volumeKeyframes,
                                itemId = audio.stableKey
                            )
                        )
                    }
                    updatedInPlace = NativeEngineBridge.updateAudioTrackParams(sessionHandle, paramSpecs)
                }

                if (!updatedInPlace) {
                    NativeUriFdDeduplicator<ParcelFileDescriptor> { uri -> openReadOnlyPfd(uri) }.use { fdPool ->
                        val audioSpecs = ArrayList<NativeAudioTrackSpec>(nextSnapshot.audioItems.size)
                        for (audio in nextSnapshot.audioItems) {
                            if (audio.mediaUri.isBlank() || audio.isFreeze) continue
                            val pfd = fdPool.acquire(audio.mediaUri) ?: continue
                            audioSpecs.add(
                                NativeAudioTrackSpec(
                                    fd = pfd.fd,
                                    length = pfd.statSize,
                                    timelineStartUs = audio.timelineStartUs,
                                    timelineEndUs = audio.timelineEndUs,
                                    sourceInUs = audio.sourceStartUs,
                                    volume = audio.volume,
                                    muted = audio.muted,
                                    fadeInUs = audio.fadeInUs,
                                    fadeOutUs = audio.fadeOutUs,
                                    speed = audio.speed,
                                    trackKind = audio.trackKind,
                                    audioDsp = audio.audioDsp,
                                    volumeKeyframes = audio.volumeKeyframes,
                                    itemId = audio.stableKey
                                )
                            )
                        }
                        // C++ deduplicates and retains via NativeSharedFdPool synchronously inside configureAudioTracks().
                        NativeEngineBridge.configureAudioTracks(sessionHandle, audioSpecs)
                    }
                }
            }

            // 3. Zero-GC Text, Caption, Sticker & Static Image GPU texture sync (rasterize once on edit).
            val govInfo = NativeEngineBridge.getPerformanceGovernorInfo(sessionHandle)
            overlayTextureUploader.syncOverlays(
                sessionHandle = sessionHandle,
                overlays = overlaysCopy,
                maxBitmapDimPx = govInfo.maxOverlayBitmapDimPx
            )

            lastAttachedSnapshot = nextSnapshot
            lastCommittedSnapshotData = nextSnapshot
            lastCommittedOverlays = overlaysCopy
            lastAudioItems = nextSnapshot.audioItems
            hasCommittedInitialSnapshot = true

            if (diffSummary.applied) {
                NativeEngineBridge.requestRender(sessionHandle)
                if (!firstFrameReported) {
                    firstFrameCheckRunnable.schedule(checks = 8)
                }
            }
        }
    }

    private fun staticCacheKey(item: NativeSnapshotVideoItem): String = when {
        item.isStill -> "still:${item.mediaUri}"
        item.isFreeze -> "freeze:${item.mediaUri}@${item.sourceStartUs.coerceAtLeast(0L)}"
        else -> "img:${item.mediaUri}"
    }

    private fun openReadOnlyPfd(path: String): ParcelFileDescriptor? = try {
        when {
            path.startsWith("content://") -> appContext.contentResolver.openFileDescriptor(Uri.parse(path), "r")
            path.startsWith("file://") -> Uri.parse(path).path?.let(::File)
                ?.takeIf { it.exists() && it.canRead() }
                ?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
            else -> File(path).takeIf { it.exists() && it.canRead() }
                ?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
        }
    } catch (_: Throwable) { null }

    private fun releaseSlotsLocked() {
        for (i in 0 until NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS) {
            surfaces[i]?.release()
            surfaces[i] = null
            surfaceTextures[i]?.release()
            surfaceTextures[i] = null
            boundOesTexIds[i] = 0
        }
    }

    private fun syncQuirkTelemetryFromNative() {
        if (sessionHandle == 0L) return
        try {
            val metrics = NativeEngineBridge.getPerfMetrics(sessionHandle)
            NativeQuirkTelemetrySync.shared.ingestMetrics(metrics)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val DIAG_TAG = "FlowCutNativeDiag"
        private val activeControllers: MutableSet<NativePreviewController> =
            Collections.newSetFromMap(ConcurrentHashMap())

        /** Returns an active native preview session handle for telemetry sync, or 0L if none. */
        fun activeSessionHandleForTelemetry(): Long =
            activeControllers.firstOrNull { !it.released && it.sessionHandle != 0L }?.sessionHandle ?: 0L

        /** Suspends all live native preview sessions before an export begins. Idempotent & thread-safe. */
        fun suspendActiveForExport() {
            for (controller in activeControllers) {
                try {
                    controller.suspendForExport()
                } catch (t: Throwable) {
                    Log.w(DIAG_TAG, "suspendActiveForExport failed: ${t.message}")
                }
            }
        }

        /**
         * Pure classifier determining whether an audio track list change can be applied via
         * zero-teardown `NativeEngineBridge.updateAudioTrackParams()` (`H-1`) without opening PFDs,
         * recreating FFmpeg decoders, or flushing the Oboe ring buffer.
         *
         * Returns `true` ONLY when active non-freeze audio track count, item identities, media URIs,
         * trim/timeline windows, speeds, time segments, and track kinds are identical — meaning
         * only volume, mute, fades, DSP config, volume keyframes, or animations changed.
         */
        internal fun canUseIncrementalAudioParamUpdate(
            previous: List<NativeSnapshotAudioItem>,
            next: List<NativeSnapshotAudioItem>
        ): Boolean {
            val prevActive = previous.filter { it.mediaUri.isNotBlank() && !it.isFreeze }
            val nextActive = next.filter { it.mediaUri.isNotBlank() && !it.isFreeze }
            if (prevActive.isEmpty() || prevActive.size != nextActive.size) return false
            for (i in prevActive.indices) {
                val a = prevActive[i]
                val b = nextActive[i]
                if (a.itemId != b.itemId ||
                    a.stableKey != b.stableKey ||
                    a.mediaUri != b.mediaUri ||
                    a.timelineStartUs != b.timelineStartUs ||
                    a.timelineEndUs != b.timelineEndUs ||
                    a.sourceStartUs != b.sourceStartUs ||
                    a.sourceEndUs != b.sourceEndUs ||
                    a.speedNum != b.speedNum ||
                    a.speedDen != b.speedDen ||
                    a.isFreeze != b.isFreeze ||
                    a.trackKind != b.trackKind ||
                    a.timeSegments != b.timeSegments
                ) {
                    return false
                }
            }
            return true
        }

        /** Resumes all live native preview sessions after an export finishes/cancels/fails. Idempotent. */
        fun resumeActiveAfterExport() {
            for (controller in activeControllers) {
                try {
                    controller.resumeAfterExport()
                } catch (t: Throwable) {
                    Log.w(DIAG_TAG, "resumeActiveAfterExport failed: ${t.message}")
                }
            }
        }
    }
}
