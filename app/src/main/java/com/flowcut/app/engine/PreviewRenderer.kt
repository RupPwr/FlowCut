package com.flowcut.app.engine

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.flowcut.app.core.feature.FeatureRegistry
import com.flowcut.app.core.feature.FrameCtx
import com.flowcut.app.core.feature.LayerRenderer
import com.flowcut.app.core.feature.PassCtx
import com.flowcut.app.core.feature.Prefetcher
import com.flowcut.app.core.feature.RenderContributor
import com.flowcut.app.core.feature.RenderPass
import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.TransitionType
import com.flowcut.app.core.model.map
import com.flowcut.app.core.model.resolveSourceUs
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlayheadReader
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.gl.RenderScratchBuffers
import com.flowcut.app.engine.perf.PreviewEventLog
import com.flowcut.app.engine.perf.PreviewEventType
import com.flowcut.app.engine.perf.PreviewWatchdog
import com.flowcut.app.engine.perf.PreviewWatchdogStateProvider
import com.flowcut.app.engine.perf.RenderFrameBudgetTracker
import com.flowcut.app.engine.perf.ResourceTracker
import com.flowcut.app.model.ProgramTimeline
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Live preview resolution (720x1280, 9:16 portrait).
 * ExportEngine stays at full 1080x1920.
 */
const val PREVIEW_W: Int = 720
const val PREVIEW_H: Int = 1280

/**
 * Global migration switch (Section 15).
 * Switched to true default on completion of Step F2.7.
 */
const val USE_NEW_CORE: Boolean = true

/**
 * Minimal PlayheadReader implementation for testing or standalone playback.
 */
class DefaultPlayheadReader(
    @Volatile override var timeUs: Long = 0L,
    @Volatile override var mode: PlayMode = PlayMode.PAUSED,
    @Volatile override var generation: Int = 0
) : PlayheadReader

/**
 * Zero-allocation container holding resolved frame metadata for the current render tick.
 */
class ResolvedFrame {
    var clipAIndex: Int = -1
    var clipAId: String? = null
    var clipAPath: String? = null
    var clipASourceUs: Long = 0L

    var isTransition: Boolean = false
    var clipBIndex: Int = -1
    var clipBId: String? = null
    var clipBPath: String? = null
    var clipBSourceUs: Long = 0L

    var transitionType: TransitionType = TransitionType.NONE
    var linearP: Float = 0f
    var generation: Int = 0
    var tUs: Long = 0L

    fun reset() {
        clipAIndex = -1
        clipAId = null
        clipAPath = null
        clipASourceUs = 0L
        isTransition = false
        clipBIndex = -1
        clipBId = null
        clipBPath = null
        clipBSourceUs = 0L
        transitionType = TransitionType.NONE
        linearP = 0f
        generation = 0
        tUs = 0L
    }
}

/**
 * Reusable FrameCtx implementation passed to RenderContributors without heap allocation.
 */
class MutableFrameCtx : FrameCtx {
    override var tUs: Long = 0L
    override var snapshot: TimelineSnapshot = TimelineSnapshot.EMPTY
    override var active: ActiveSet = ActiveSet(0)
    override var outputWidth: Int = PREVIEW_W
    override var outputHeight: Int = PREVIEW_H
}

/**
 * Background prefetch coordinator (Sections 10 & 11).
 * Runs at ~10 Hz on Dispatchers.Default, invoking registered Prefetchers
 * and calculating video decoder prefetch using TimelineSnapshot and TimeMap (Rule R11).
 */
class PrefetchCoordinator(
    private val holder: SnapshotHolder,
    private val playhead: PlayheadReader,
    private val prefetchersProvider: () -> List<Prefetcher>,
    private val onVideoDecoderPrefetch: (clipIndex: Int, sourceUs: Long) -> Unit = { _, _ -> },
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private var job: Job? = null

    var isRunning: Boolean = false
        private set

    fun start(scope: CoroutineScope) {
        if (isRunning) return
        isRunning = true
        job = scope.launch(defaultDispatcher) {
            while (isActive) {
                delay(100L) // ~10 Hz
                triggerPrefetch()
            }
        }
    }

    fun stop() {
        isRunning = false
        job?.cancel()
        job = null
    }

    fun triggerPrefetch(windowUs: Long = 2_000_000L) {
        val s = holder.current
        val tUs = playhead.timeUs

        // 1. Registered Prefetchers
        val list = prefetchersProvider()
        for (i in list.indices) {
            try {
                list[i].prefetch(s, tUs, windowUs)
            } catch (_: Throwable) {
                // Feature failure isolation
            }
        }

        // 2. Video decoder prefetch using TimelineSnapshot + TimeMap (Rule R11)
        if (s.main.n > 0) {
            val tMs = usToMs(tUs)
            val currentClipIndex = s.main.lastStartAtOrBefore(tMs)
            val nextClipIndex = currentClipIndex + 1
            if (nextClipIndex < s.main.n && currentClipIndex in s.project.clips.indices) {
                val currentClip = s.project.clips[currentClipIndex]
                val nextClip = s.project.clips[nextClipIndex]
                if (nextClip.id != currentClip.id) {
                    val isContinuousSameFileSplit = (nextClip.path == currentClip.path) &&
                            kotlin.math.abs(nextClip.map().inUs - currentClip.map().outUs) <= 50_000L
                    if (!isContinuousSameFileSplit) {
                        val nextStartUs = msToUs(s.main.startMs[nextClipIndex])
                        if (tUs + windowUs >= nextStartUs) {
                            val sourceUs = nextClip.map().sourceUs(0L)
                            onVideoDecoderPrefetch(nextClipIndex, sourceUs)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Per-clip transform state: rotation in degrees (continuous Float)
 * and horizontal mirror (isFlippedH).
 */
data class ClipTransform(
    var rotationDeg: Float = 0f,
    var isFlippedH: Boolean = false,
    var scale: Float = 1.0f, // 0.25f to 5.0f
    var panX: Float = 0.0f,  // normalized screen offset
    var panY: Float = 0.0f,  // normalized screen offset
    var opacity: Float = 1.0f, // 0.0f to 1.0f, default 1.0f = 100%
    var cropAspectMode: AspectRatioMode = AspectRatioMode.ORIGINAL,
    var customCropEnabled: Boolean = false,
    var cropLeft: Float = 0.0f,
    var cropTop: Float = 0.0f,
    var cropRight: Float = 1.0f,
    var cropBottom: Float = 1.0f
) {
    val hasActiveCustomCrop: Boolean
        get() = customCropEnabled && (
            cropLeft > 0.001f ||
            cropTop > 0.001f ||
            cropRight < 0.999f ||
            cropBottom < 0.999f
        )

    companion object {
        val DEFAULT = ClipTransform(0f, false, 1.0f, 0.0f, 0.0f, 1.0f, AspectRatioMode.ORIGINAL)
    }
}

/**
 * Per-clip color adjustment state (Requirement 1):
 * Normalized values in -1.0f..1.0f (sharpness in 0.0f..1.0f), all defaulting to 0.0f.
 */
data class ClipColorAdjust(
    val brightness: Float = 0f,  // -1f..1f (UI: -50 to +50)
    val contrast: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val saturation: Float = 0f,  // -1f..1f (UI: -50 to +50, -1f = grayscale)
    val exposure: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val warmth: Float = 0f,      // -1f..1f (UI: -50 to +50, cool to warm)
    val tint: Float = 0f,        // -1f..1f (UI: -50 to +50, green to magenta)
    val highlights: Float = 0f,  // -1f..1f (UI: -50 to +50)
    val shadows: Float = 0f,     // -1f..1f (UI: -50 to +50)
    val sharpness: Float = 0f,   //  0f..1f (UI:  0 to 100)
    val vignette: Float = 0f,    // -1f..1f (UI: -50 to +50)
    val clarity: Float = 0f,     // -1f..1f (UI: -50 to +50)
    val sharpPlus: Float = 0f    //  0f..1f (UI:  0 to 100)
) {
    val isIdentity: Boolean get() =
        brightness == 0f && contrast == 0f && saturation == 0f &&
        exposure == 0f && warmth == 0f && tint == 0f &&
        highlights == 0f && shadows == 0f && sharpness == 0f && vignette == 0f &&
        clarity == 0f && sharpPlus == 0f

    companion object {
        val DEFAULT = ClipColorAdjust()
    }
}

/**
 * Per-clip canvas background state (Requirement 1):
 * NONE (black padding), COLOR (solid ARGB color), BLUR (creamy Gaussian blur of the clip), or GRADIENT (Phase 9).
 */
enum class BackgroundType { NONE, COLOR, BLUR }

data class ClipBackground(
    val type: BackgroundType = BackgroundType.NONE,
    val colorArgb: Int = 0xFF000000.toInt(), // Used when type == COLOR
    val blurLevel: Float = 0.5f,             // 0.1f..1.0f (presets: 0.25f, 0.5f, 0.75f, 1.0f)
    val gradientIndex: Int = -1              // -1 = none, 0..5 = smooth 2-color vertical gradients (Phase 9)
) {
    companion object {
        val DEFAULT = ClipBackground()
    }
}

/**
 * 12 Pro aspect ratios supported across Preview and Export (Phase 9).
 * All export dimensions are even integers divisible by 2 for MediaCodec H.264 compatibility.
 */
enum class AspectRatioMode(
    val id: Int,
    val label: String,
    val aspect: Float,
    val exportWidth: Int,
    val exportHeight: Int,
    val ratioWidth: Int = 9,
    val ratioHeight: Int = 16
) {
    ORIGINAL(-1, "Original", 0f, 0, 0, 0, 0),
    RATIO_9_16(0, "9:16", 9f / 16f, 1080, 1920, 9, 16),
    RATIO_16_9(1, "16:9", 16f / 9f, 1920, 1080, 16, 9),
    RATIO_1_1(2, "1:1", 1f / 1f, 1080, 1080, 1, 1),
    RATIO_4_5(3, "4:5", 4f / 5f, 1080, 1350, 4, 5),
    RATIO_4_3(4, "4:3", 4f / 3f, 1440, 1080, 4, 3),
    RATIO_3_4(5, "3:4", 3f / 4f, 1080, 1440, 3, 4),
    RATIO_5_4(6, "5:4", 5f / 4f, 1350, 1080, 5, 4),
    RATIO_3_2(7, "3:2", 3f / 2f, 1620, 1080, 3, 2),
    RATIO_2_3(8, "2:3", 2f / 3f, 1080, 1620, 2, 3),
    RATIO_2_1(9, "2:1", 2f / 1f, 1920, 960, 2, 1),
    RATIO_1_2(10, "1:2", 1f / 2f, 960, 1920, 1, 2),
    RATIO_21_9(11, "21:9", 21f / 9f, 1920, 822, 21, 9);

    val width: Int get() = exportWidth
    val height: Int get() = exportHeight

    companion object {
        fun fromIndex(index: Int): AspectRatioMode =
            entries.firstOrNull { it.id == index } ?: entries.getOrNull(index) ?: RATIO_9_16

        fun fromLabel(label: String): AspectRatioMode =
            entries.firstOrNull { it.label.equals(label, ignoreCase = true) } ?: RATIO_9_16
    }
}

/**
 * PreviewRenderer on the new core architecture (Sections 5, 7, 10, 11 & 15).
 * - Reads `val s = holder.current` and `val tUs = playhead.timeUs` ONCE per frame on the render path.
 * - Reuses a single pre-allocated `ActiveSet` (resized only if `s.lanes.size` grows) and calls `s.resolve(tUs, activeSet)`.
 * - Strictly enforces Rule R11 (TimeMap) for clip source timestamps.
 * - Dispatches to registered RenderContributors filtered by active items in activeSet.laneItem, with failure isolation.
 * - Manages GL rendering pipeline (FrameSource, SurfaceTexture, TransitionRenderer) on Android and clean headless execution in tests.
 */
class PreviewRenderer(
    val holder: SnapshotHolder = SnapshotHolder(),
    val playhead: PlayheadReader = DefaultPlayheadReader(),
    val context: Context? = null,
    var onRenderRequested: (() -> Unit)? = null,
    val onVideoDecoderPrefetch: ((clipIndex: Int, sourceUs: Long) -> Unit)? = null,
    val featureRegistry: FeatureRegistry? = null
) : GLSurfaceView.Renderer, OverlayHost, PreviewWatchdogStateProvider {

    private var surfaceCreatedCount: Int = 0
    private var lastNewFrameMsA: Long = 0L
    private var lastNewFrameMsB: Long = 0L

    private fun onNewFrameLatchedSlotA(ts: Long) {
        val now = System.currentTimeMillis()
        if (lastNewFrameMsA > 0L) {
            val delta = now - lastNewFrameMsA
            if (delta > 300L) {
                PreviewEventLog.log(PreviewEventType.STALL_FLAG, slot = 0, arg0 = delta, reason = "stall_slot_0")
            }
        }
        lastNewFrameMsA = now
        PreviewEventLog.log(PreviewEventType.NEW_FRAME_LATCHED, slot = 0, arg0 = ts)
    }

    private fun onNewFrameLatchedSlotB(ts: Long) {
        val now = System.currentTimeMillis()
        if (lastNewFrameMsB > 0L) {
            val delta = now - lastNewFrameMsB
            if (delta > 300L) {
                PreviewEventLog.log(PreviewEventType.STALL_FLAG, slot = 1, arg0 = delta, reason = "stall_slot_1")
            }
        }
        lastNewFrameMsB = now
        PreviewEventLog.log(PreviewEventType.NEW_FRAME_LATCHED, slot = 1, arg0 = ts)
    }

    override val playMode: PlayMode get() = playhead.mode
    override val generation: Int get() = playhead.generation
    override val slotAInfo: String get() = "clipId=${frameSourceA?.clip?.id}, stage=${frameSourceA?.prewarmStage}, catchUp=${frameSourceA?.isCatchingUpFromSeek}, lastPts=${frameSourceA?.lastRenderedPtsUs}, curPts=${frameSourceA?.currentPtsUs}"
    override val slotBInfo: String get() = "clipId=${frameSourceB?.clip?.id}, stage=${frameSourceB?.prewarmStage}, catchUp=${frameSourceB?.isCatchingUpFromSeek}, lastPts=${frameSourceB?.lastRenderedPtsUs}, curPts=${frameSourceB?.currentPtsUs}"
    override val pendingSurfaceFramesCountA: Int get() = this.pendingSurfaceFramesA.get()
    override val pendingSurfaceFramesCountB: Int get() = this.pendingSurfaceFramesB.get()
    override val pendingSeekInfo: String get() = "accuratePending=$forceAccurateSeekPending, waiting=$isWaitingForFrame, trimPreview=$trimPreviewTimeUs"
    override val isSuspended: Boolean get() = isSuspendedForExport || isSuspendedForLifecycle
    override val stateMachineState: String get() = "waiting=$isWaitingForFrame, latched=$isFirstFrameLatched"

    private val glDrawInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    val isGlDrawInFlight: Boolean get() = glDrawInFlight.get()

    private val renderer = TransitionRenderer(context?.cacheDir)
    internal val transitionRenderer: TransitionRenderer get() = renderer

    val overlayTextureCache = OverlayTextureCache().apply {
        onFrameReady = { requestRender() }
    }

    val passRegistry: PassRegistry = PassRegistry()
    val overlayStagePass: OverlayStagePass = OverlayStagePass(this)
    private val baseFrameInfo = MutableBaseFrameInfo()
    private val passCtx = MutablePassCtx(baseFrame = baseFrameInfo)

    init {
        passRegistry.register(overlayStagePass)
        featureRegistry?.let {
            passRegistry.wireTo(it)
            overlayStagePass.wireTo(it)
        }
        PreviewWatchdog.start(this)
    }

    val glSurfaceView: GLSurfaceView? = context?.let { ctx ->
        GLSurfaceView(ctx).apply {
            setEGLContextClientVersion(3)
            setRenderer(this@PreviewRenderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            this.holder.setSizeFromLayout()
        }
    }

    private val stCallbackThread: HandlerThread? = context?.let {
        HandlerThread("FlowCut-ST-Frames").apply { start() }
    }
    private val stCallbackHandler: Handler? = stCallbackThread?.let { Handler(it.looper) }

    @Volatile
    var isFirstFrameLatched: Boolean = false
        set(value) {
            field = value
            if (value) {
                hasEverLatchedPreviewFrame = true
            }
        }

    /**
     * Stays true across background/resume decoder releases so FirstClipThumbnailOverlay
     * only covers initial cold start and never flashes Clip 0 frame 0 when resuming from Recent Apps.
     */
    @Volatile
    var hasEverLatchedPreviewFrame: Boolean = false

    @Volatile
    var isWaitingForFrame: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                onWaitingForFrameChanged?.invoke(value)
            }
        }

    var onWaitingForFrameChanged: ((Boolean) -> Unit)? = null
    var onSeekRequested: (() -> Unit)? = null
    @Volatile
    var lateFrames: Long = 0L
    @Volatile
    var renderedFrames: Long = 0L
    val frameBudgetTracker = RenderFrameBudgetTracker()
    private val animEvaluator = AnimatedTransformEvaluator()
    private val animatedClipTransformA = ClipTransform()
    private val animatedClipTransformB = ClipTransform()
    private var surfaceTextureA: SurfaceTexture? = null
    private var surfaceTextureB: SurfaceTexture? = null

    private var frameSourceA: FrameSource? = null
    private var frameSourceB: FrameSource? = null
    private val prewarmGuard = PreviewPrewarmGuard()

    private class ColorSampleRequest(
        val normX: Float,
        val normY: Float,
        val includeOverlays: Boolean,
        val onSampled: (Int) -> Unit
    )

    private val mainUiHandler: Handler? = context?.let { Handler(Looper.getMainLooper()) }
    private val pendingColorSample = AtomicReference<ColorSampleRequest?>(null)
    private val colorSampleBuffer: ByteBuffer = ByteBuffer.allocateDirect(3 * 3 * 4)
    private val colorSampleBytes: ByteArray = ByteArray(3 * 3 * 4)

    /**
     * Requests a real-time 3x3 averaged RGB color sample from the un-keyed preview frame at
     * normalized coordinates ([normX], [normY]) in [0f..1f] (top-left origin).
     *
     * Runs strictly on the GL thread immediately before the final keyed draw in [onDrawFrame],
     * guaranteeing zero visual flicker, zero extra FBO VRAM, and exact transform alignment for
     * both Main Clip ([includeOverlays] = false) and PIP ([includeOverlays] = true) layers.
     */
    fun requestPreviewColorSample(
        normX: Float,
        normY: Float,
        includeOverlays: Boolean,
        onSampled: (Int) -> Unit
    ) {
        val nx = ChromaKeyMath.clampSampleNormCoord(normX)
        val ny = ChromaKeyMath.clampSampleNormCoord(normY)
        pendingColorSample.set(ColorSampleRequest(nx, ny, includeOverlays, onSampled))
        safeRequestRender()
    }

    private fun readPixelPatchArgb(normX: Float, normY: Float): Int {
        if (viewportWidth <= 0 || viewportHeight <= 0) return ClipChromaKey.DEFAULT_KEY_COLOR_ARGB
        val px = (normX * (viewportWidth - 1).coerceAtLeast(0)).toInt().coerceIn(0, viewportWidth - 1)
        val py = ((1.0f - normY) * (viewportHeight - 1).coerceAtLeast(0)).toInt().coerceIn(0, viewportHeight - 1)
        val readW = minOf(3, viewportWidth)
        val readH = minOf(3, viewportHeight)
        val startX = (px - readW / 2).coerceIn(0, (viewportWidth - readW).coerceAtLeast(0))
        val startY = (py - readH / 2).coerceIn(0, (viewportHeight - readH).coerceAtLeast(0))
        colorSampleBuffer.clear()
        GLES30.glReadPixels(startX, startY, readW, readH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, colorSampleBuffer)
        val pixelCount = readW * readH
        colorSampleBuffer.rewind()
        colorSampleBuffer.get(colorSampleBytes, 0, pixelCount * 4)
        return ChromaKeyMath.averageRgbaPatchToArgb(colorSampleBytes, pixelCount)
    }

    private fun consumePendingColorSampleIfNeeded(
        tUs: Long,
        restoreScissor: Boolean,
        restoreScissorRect: IntArray?
    ) {
        val req = pendingColorSample.getAndSet(null) ?: return
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        val prevMainSuppress = renderer.forceDisableMainClipChroma
        val prevOverlaySuppress = renderer.forceDisableOverlayChroma
        try {
            GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            if (req.includeOverlays) {
                // PIP sampling: suppress overlay chroma so the selected PIP renders un-keyed on top.
                renderer.forceDisableOverlayChroma = true
                renderer.draw(drawSpec)
                renderOverlaysStage(tUs)
            } else {
                // Main Clip sampling: suppress main clip chroma and omit overlays to read pure clip pixels.
                renderer.forceDisableMainClipChroma = true
                renderer.draw(drawSpec)
            }
            val sampledArgb = readPixelPatchArgb(req.normX, req.normY)
            val handler = mainUiHandler
            if (handler != null) {
                handler.post { req.onSampled(sampledArgb) }
            } else {
                req.onSampled(sampledArgb)
            }
        } catch (_: Throwable) {
            // Never abort GL rendering if readback fails on an edge driver state
        } finally {
            renderer.forceDisableMainClipChroma = prevMainSuppress
            renderer.forceDisableOverlayChroma = prevOverlaySuppress
            GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            if (restoreScissor && restoreScissorRect != null) {
                GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                GLES30.glScissor(
                    restoreScissorRect[0],
                    restoreScissorRect[1],
                    restoreScissorRect[2],
                    restoreScissorRect[3]
                )
            }
        }
    }

    /**
     * Settles the current paused frame cleanly (used when a paused seek guard times out
     * or when the decoder is idle on the closest available frame) without triggering a
     * redundant redraw that could re-enter the waiting loop.
     */
    fun markPausedFrameSettled() {
        forceAccurateSeekPending = false
        frameSourceA?.let { fs ->
            if (fs.lastRenderedPtsUs != -1L) {
                fs.isAccuratePausedFrameLatched = true
            }
            fs.isCatchingUpFromSeek = false
        }
        frameSourceB?.let { fs ->
            if (fs.lastRenderedPtsUs != -1L) {
                fs.isAccuratePausedFrameLatched = true
            }
            fs.isCatchingUpFromSeek = false
        }
        pausedCatchUpAttempts = 0
        isWaitingForFrame = false
    }

    /**
     * Called when transitioning from PLAYING -> PAUSED. The playback frame is already latched
     * on screen, so we accept it immediately and cancel any pending accurate-seek flag.
     */
    fun onPausedFromPlayback() {
        forceAccurateSeekPending = false
        if (isFirstFrameLatched) {
            frameSourceA?.let { fs ->
                if (fs.prewarmStage >= 3 && !fs.isCatchingUpFromSeek && fs.lastRenderedPtsUs != -1L) {
                    fs.isAccuratePausedFrameLatched = true
                }
            }
            frameSourceB?.let { fs ->
                if (fs.prewarmStage >= 3 && !fs.isCatchingUpFromSeek && fs.lastRenderedPtsUs != -1L) {
                    fs.isAccuratePausedFrameLatched = true
                }
            }
        }
        overlayTextureCache.onPausedFromPlayback(playhead.timeUs, currentLayerPlan)
        pausedCatchUpAttempts = 0
        isWaitingForFrame = false
    }

    /**
     * Called when transitioning into PLAYING so all active PIP stream decoders unfreeze and
     * resume lockstep with Main Clip and Audio on the single Master Timeline Clock.
     */
    fun onPlaybackStarted(timelineUs: Long = playhead.timeUs) {
        forceAccurateSeekPending = false
        isWaitingForFrame = false
        pausedCatchUpAttempts = 0
        overlayTextureCache.onPlaybackStarted(timelineUs, currentLayerPlan)
    }

    val owesFrame: Boolean
        get() {
            val activeSlot = primarySlot
            if (prewarmGuard.isExhausted(activeSlot)) return false
            return isWaitingForFrame ||
                forceAccurateSeekPending ||
                (frameSourceA?.isCatchingUpFromSeek == true && !prewarmGuard.isExhausted(0)) ||
                (frameSourceB?.isCatchingUpFromSeek == true && !prewarmGuard.isExhausted(1))
        }

    private var currentClipIndexA: Int = -1
    private var currentClipIndexB: Int = -1
    private var latchedClipIdA: String? = null
    private var latchedClipIdB: String? = null
    private var primarySlot: Int = 0 // 0 = Slot A (stA / texAId), 1 = Slot B (stB / texBId)
    private var standbySlotReadyForClipId: String? = null
    private var standbyPreparedPath: String? = null
    private var standbyPreparedInUs: Long = -1L
    private var standbyFailedClipId: String? = null
    private var lastTransitionIncomingSlot: Int = -1
    private var lastTransitionIncomingClipIndex: Int = -1
    private var lastRenderedTransitionJunction: Int = -1
    private var smoothedTransitionP: Float = 0f

    private class StandbyPrepJob(
        val slot: Int,
        val clipIndex: Int,
        val clipId: String,
        val clipPath: String,
        val targetInUs: Long,
        val targetSurfaceTexture: SurfaceTexture
    ) {
        @Volatile var cancelled: Boolean = false
        @Volatile var done: Boolean = false
        @Volatile var failed: Boolean = false
        @Volatile var readyFrameSource: FrameSource? = null
    }

    private val standbyPrepExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FlowCut-StandbyPrep").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
        }
    }

    @Volatile
    private var activeStandbyPrep: StandbyPrepJob? = null

    private fun syncLegacyClipDurationIfNeeded(fs: FrameSource?, clip: Clip) {
        if (fs == null) return
        val tm = clip.timeMap
        val effDurMs = if (tm != null && tm.speedNum > 0 && tm.outUs > 0L) {
            usToMs(tm.outUs)
        } else {
            maxOf(clip.durationMs, usToMs(tm?.outUs ?: 0L))
        }
        if (fs.clip.durationMs != effDurMs) {
            fs.clip = toLegacyClip(clip)
        }
    }

    private fun cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight: Boolean = true) {
        val job = activeStandbyPrep ?: return
        activeStandbyPrep = null
        job.cancelled = true
        if (job.done) {
            val fs = job.readyFrameSource
            job.readyFrameSource = null
            fs?.release(synchronous = false)
        } else if (recreateSurfaceIfInFlight) {
            if (job.slot == 1 && surfaceTextureB === job.targetSurfaceTexture) {
                recreateSurfaceTextureB()
            } else if (job.slot == 0 && surfaceTextureA === job.targetSurfaceTexture) {
                recreateSurfaceTextureA()
            }
        }
    }

    private fun latchStandbySlotTexture(targetSlot: Int, nextClip: Clip, nextClipInUs: Long) {
        if (targetSlot == 1) {
            val stB = surfaceTextureB ?: return
            if (pendingSurfaceFramesB.get() == 0) {
                synchronized(frameLockB) {
                    if (pendingSurfaceFramesB.get() == 0) {
                        try { frameLockB.wait(4L) } catch (_: InterruptedException) {}
                    }
                }
            }
            val pending = pendingSurfaceFramesB.getAndSet(0)
            try {
                var drained = 0
                while (drained < pending) {
                    stB.updateTexImage()
                    drained++
                }
                if (drained == 0) {
                    stB.updateTexImage()
                }
                stB.getTransformMatrix(rawMatB)
                latchedClipIdB = nextClip.id
                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                    val ts = stB.timestamp
                    if (ts != lastSeenTexTimestampB) {
                        lastSeenTexTimestampB = ts
                        onNewFrameLatchedSlotB(ts)
                    }
                }
            } catch (e: Exception) {
                PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.standby_stB", e)
            }
            val nextTransform = getClipTransform(nextClip.id)
            System.arraycopy(rawMatB, 0, matB, 0, 16)
            applyTransformMatrix(matB, nextTransform, nextClip.displayWidth, nextClip.displayHeight)
            calculateClipCrop(nextClip.displayWidth, nextClip.displayHeight, nextTransform, cropB)
        } else {
            val stA = surfaceTextureA ?: return
            if (pendingSurfaceFramesA.get() == 0) {
                synchronized(frameLockA) {
                    if (pendingSurfaceFramesA.get() == 0) {
                        try { frameLockA.wait(4L) } catch (_: InterruptedException) {}
                    }
                }
            }
            val pending = pendingSurfaceFramesA.getAndSet(0)
            try {
                var drained = 0
                while (drained < pending) {
                    stA.updateTexImage()
                    drained++
                }
                if (drained == 0) {
                    stA.updateTexImage()
                }
                stA.getTransformMatrix(rawMatA)
                latchedClipIdA = nextClip.id
                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                    val ts = stA.timestamp
                    if (ts != lastSeenTexTimestampA) {
                        lastSeenTexTimestampA = ts
                        onNewFrameLatchedSlotA(ts)
                    }
                }
            } catch (e: Exception) {
                PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.standby_stA", e)
            }
            val nextTransform = getClipTransform(nextClip.id)
            System.arraycopy(rawMatA, 0, matA, 0, 16)
            applyTransformMatrix(matA, nextTransform, nextClip.displayWidth, nextClip.displayHeight)
            calculateClipCrop(nextClip.displayWidth, nextClip.displayHeight, nextTransform, cropA)
        }
        standbySlotReadyForClipId = nextClip.id
        standbyPreparedPath = nextClip.path
        standbyPreparedInUs = nextClipInUs
    }

    private fun tryAdoptCompletedStandbyJob(targetClip: Clip, targetClipIndex: Int): Boolean {
        val job = activeStandbyPrep ?: return false
        if (!job.done) return false
        if (job.clipIndex != targetClipIndex || job.clipId != targetClip.id || job.clipPath != targetClip.path) {
            return false
        }
        activeStandbyPrep = null
        val readyFs = job.readyFrameSource
        job.readyFrameSource = null
        if (readyFs == null || job.failed) {
            standbyFailedClipId = targetClip.id
            return false
        }
        if (job.slot == 1) {
            frameSourceB = readyFs
            currentClipIndexB = targetClipIndex
        } else {
            frameSourceA = readyFs
            currentClipIndexA = targetClipIndex
        }
        latchStandbySlotTexture(job.slot, targetClip, job.targetInUs)
        return true
    }

    private fun pollOrLaunchStandbyPrewarm(
        targetSlot: Int,
        s: TimelineSnapshot,
        clipA: Clip,
        frame: ResolvedFrame,
        isScrubbing: Boolean
    ) {
        val m = frame.clipAIndex + 1
        if (m !in s.project.clips.indices) {
            if (!isScrubbing) {
                cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight = false)
                if (standbySlotReadyForClipId != null) {
                    if (targetSlot == 1) {
                        frameSourceB?.release()
                        frameSourceB = null
                        currentClipIndexB = -1
                    } else {
                        frameSourceA?.release()
                        frameSourceA = null
                        currentClipIndexA = -1
                    }
                    standbySlotReadyForClipId = null
                    standbyPreparedPath = null
                    standbyPreparedInUs = -1L
                }
            }
            return
        }
        if (isReleased) return
        val modeNow = resolveEffectivePlayMode()
        val isPlayingNow = modeNow == PlayMode.PLAYING
        val isPausedNow = modeNow == PlayMode.PAUSED
        val hasActiveTransition = (frame.clipAIndex in s.main.dMs.indices) && s.main.dMs[frame.clipAIndex] > 0L

        // Proactively prewarm transition shader program before reaching the junction
        // so the very first transition frame renders at locked 60fps with 0ms compile stall.
        if (hasActiveTransition && !isScrubbing && !renderer.isTransitionProgramReady()) {
            renderer.prewarmTransitionProgram()
        }

        val nextClip = s.project.clips[m]
        val transitionStartUs = msToUs(s.main.startMs[m])
        val timeUntilTransitionUs = transitionStartUs - frame.tUs
        val nextClipInUs = nextClip.map().inUs
        if (!TransitionSyncPolicy.shouldPrewarmStandbyClip(
                nextClipPath = nextClip.path,
                currentClipPath = clipA.path,
                nextClipInUs = nextClipInUs,
                currentClipOutUs = clipA.map().outUs,
                hasActiveTransition = hasActiveTransition,
                isPlaying = isPlayingNow,
                isPaused = isPausedNow,
                isScrubbing = isScrubbing,
                timeUntilTransitionUs = timeUntilTransitionUs
            )
        ) {
            return
        }

        val standbyFs = if (targetSlot == 1) frameSourceB else frameSourceA
        val alreadyPrepared = (standbySlotReadyForClipId == nextClip.id &&
            standbyPreparedPath == nextClip.path &&
            standbyPreparedInUs == nextClipInUs &&
            (standbyFs?.prewarmStage ?: 0) >= 3)
        if (alreadyPrepared) return

        val currentJob = activeStandbyPrep
        if (currentJob != null) {
            if (currentJob.slot != targetSlot ||
                currentJob.clipIndex != m ||
                currentJob.clipId != nextClip.id ||
                currentJob.clipPath != nextClip.path ||
                currentJob.targetInUs != nextClipInUs
            ) {
                cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight = true)
            } else if (currentJob.done) {
                tryAdoptCompletedStandbyJob(nextClip, m)
                return
            } else {
                // Background worker is still preparing — zero GL thread stall!
                return
            }
        }

        if (standbyFailedClipId == nextClip.id) return

        // Detach any old standby FrameSource and prepare target SurfaceTexture on GL thread
        val oldFs = if (targetSlot == 1) frameSourceB else frameSourceA
        val oldPath = oldFs?.clip?.path
        if (targetSlot == 1) {
            frameSourceB = null
            currentClipIndexB = -1
            latchedClipIdB = null
        } else {
            frameSourceA = null
            currentClipIndexA = -1
            latchedClipIdA = null
        }

        val targetSt = if (targetSlot == 1) {
            if (oldPath != null && oldPath != nextClip.path) {
                recreateSurfaceTextureB()
            } else {
                pendingSurfaceFramesB.set(0)
                surfaceTextureB ?: return
            }
        } else {
            if (oldPath != null && oldPath != nextClip.path) {
                recreateSurfaceTextureA()
            } else {
                pendingSurfaceFramesA.set(0)
                surfaceTextureA ?: return
            }
        }

        val legacyNextClip = toLegacyClip(nextClip)
        val job = StandbyPrepJob(
            slot = targetSlot,
            clipIndex = m,
            clipId = nextClip.id,
            clipPath = nextClip.path,
            targetInUs = nextClipInUs,
            targetSurfaceTexture = targetSt
        )
        activeStandbyPrep = job

        try {
            standbyPrepExecutor.execute {
                try {
                    oldFs?.release(synchronous = true)
                    if (job.cancelled || isReleased) {
                        job.failed = true
                        return@execute
                    }
                    val fs = FrameSource(legacyNextClip, targetSt).apply { slot = targetSlot }
                    ResourceTracker.logAliveCounts(if (targetSlot == 1) "slot_recreated_B" else "slot_recreated_A")
                    if (!fs.prepareExtractorOnly() || job.cancelled || isReleased) {
                        fs.release(synchronous = true)
                        job.failed = true
                        return@execute
                    }
                    if (!fs.startCodecAndSeek(nextClipInUs) || job.cancelled || isReleased) {
                        fs.release(synchronous = true)
                        job.failed = true
                        return@execute
                    }
                    var attempts = 0
                    while (!job.cancelled && !isReleased && fs.prewarmStage < 3 && attempts < 20) {
                        attempts++
                        if (fs.stepPrewarmTo(nextClipInUs, budgetNs = 15_000_000L)) break
                    }
                    if (job.cancelled || isReleased) {
                        fs.release(synchronous = true)
                        job.failed = true
                        return@execute
                    }
                    job.readyFrameSource = fs
                } catch (e: Throwable) {
                    PreviewEventLog.logSwallowedException("PreviewRenderer.standbyPrep", e)
                    job.failed = true
                } finally {
                    job.done = true
                }
            }
        } catch (_: Throwable) {
            activeStandbyPrep = null
            oldFs?.release(synchronous = false)
        }
    }

    // Pre-allocated arrays and structures (Rule R10: Zero heap allocations on hot path)
    @Volatile var trimPreviewTimeUs: Long = -1L
    @Volatile var trimPreviewMode: PlayMode = PlayMode.PAUSED

    fun clearTrimPreview() {
        trimPreviewMode = PlayMode.PAUSED
        trimPreviewTimeUs = -1L
    }

    internal fun resolveEffectivePlayMode(): PlayMode =
        if (trimPreviewTimeUs >= 0L) trimPreviewMode else playhead.mode

    private var activeSet: ActiveSet = ActiveSet(holder.current.lanes.size)
    override val activeLayerSet: ActiveLayerSet = ActiveLayerSet()
    private var lastResolvedLayerPlan: CompiledLayerPlan? = null
    private var lastResolvedLayerPlanTimeUs: Long = Long.MIN_VALUE
    override val resolvedLayerPlanForFrame: CompiledLayerPlan? get() = lastResolvedLayerPlan
    override val resolvedLayerPlanTimeUs: Long get() = lastResolvedLayerPlanTimeUs
    private val resolvedFilterOut = MutableFilterEffectOut()
    private val resolvedFrame = ResolvedFrame()
    private val frameCtx = MutableFrameCtx()

    // Centralized zero-GC GL-thread scratch workspace (Rule R10)
    private val scratch = RenderScratchBuffers().apply {
        texelSize[0] = 1.0f / PREVIEW_W.toFloat()
        texelSize[1] = 1.0f / PREVIEW_H.toFloat()
    }
    private val matA: FloatArray get() = scratch.matA
    private val matB: FloatArray get() = scratch.matB
    private val rawMatA: FloatArray get() = scratch.rawMatA
    private val rawMatB: FloatArray get() = scratch.rawMatB
    private val cropA: FloatArray get() = scratch.cropA
    private val cropB: FloatArray get() = scratch.cropB
    private val scissorRect: IntArray get() = scratch.scissorRect
    private val adjA0: FloatArray get() = scratch.adjA0
    private val adjA1: FloatArray get() = scratch.adjA1
    private val adjA2: FloatArray get() = scratch.adjA2
    private val adjB0: FloatArray get() = scratch.adjB0
    private val adjB1: FloatArray get() = scratch.adjB1
    private val adjB2: FloatArray get() = scratch.adjB2
    private val texelSize: FloatArray get() = scratch.texelSize

    private var viewportWidth: Int = PREVIEW_W
    private var viewportHeight: Int = PREVIEW_H

    @Volatile
    var isSuspendedForExport: Boolean = false

    @Volatile
    var isSuspendedForLifecycle: Boolean = false

    init {
        activeInstance = this
    }

    @Volatile
    private var _canvasAspectRatio: Float = Companion.canvasAspectRatio
    val canvasAspectRatio: Float get() = _canvasAspectRatio

    fun setAspectRatioMode(mode: AspectRatioMode, firstClip: Any? = null) {
        val clip0 = firstClip ?: holder.current.project.clips.firstOrNull()
        Companion.setAspectRatioMode(mode, clip0)
        val aspect = Companion.resolveEffectiveAspect(mode, clip0)
        setCanvasAspectRatio(aspect)
    }

    fun setCanvasAspectRatio(aspect: Float) {
        if (aspect > 0f) {
            _canvasAspectRatio = aspect
            Companion.setCanvasAspectRatio(aspect)
            TransitionRenderer.canvasAspect = aspect
            requestRender()
            onRenderRequested?.invoke()
        }
    }

    fun setJunctionTransitionType(junctionIndex: Int, type: Int) {
        Companion.setJunctionTransitionType(junctionIndex, type)
    }

    fun getJunctionTransitionType(junctionIndex: Int): Int =
        Companion.getJunctionTransitionType(junctionIndex)

    private fun safeRequestRender(caller: RenderRequestCaller = RenderRequestCaller.OTHER) {
        PreviewWatchdog.onRequestRender()
        if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
            PacePerfTracker.onRequestRender(caller, playhead.mode)
        }
        val req = onRenderRequested
        if (req != null) {
            req.invoke()
        } else {
            glSurfaceView?.requestRender()
        }
    }

    // Step C: Debug-only metrics (zero allocations per frame, reused StringBuilder)
    private var passPerfFramesDrawn: Long = 0L
    private var passPerfFramesLate: Long = 0L
    private var passPerfBasePassTotalNs: Long = 0L
    private var passPerfBasePassMaxNs: Long = 0L
    private var passPerfBasePassCount: Long = 0L
    private var lastPassPerfLogNs: Long = 0L
    private val passPerfSb: StringBuilder = StringBuilder(256)

    // STEP A: Debug-only FramePerf telemetry (zero allocations per frame, reused StringBuilder)
    // PassPerf "late" counter definition (Rule R10 / Step A.4):
    // The existing `passPerfFramesLate` counter is defined as DRAW EXECUTION DURATION of onDrawFrame() exceeding 16.666 ms
    // (i.e. (System.nanoTime() - startNs) / 1000L > 16_666L), measuring CPU/GPU submission time of a single draw pass.
    // It does NOT measure frame interval / pacing cadence (the elapsed time between consecutive frame starts).
    // In FramePerf below, we track both whole onDrawFrame draw duration and frame interval between starts
    // (including interval > 20ms and > 33ms dropped-vsync intervals) to separate decoder/draw bottlenecks from pacing jitter.
    private var framePerfDecoderWaitTotalNs: Long = 0L
    private var framePerfDecoderWaitMaxNs: Long = 0L
    private var framePerfDecoderWaitCount: Long = 0L

    private var framePerfUpdateTexTotalNs: Long = 0L
    private var framePerfUpdateTexMaxNs: Long = 0L
    private var framePerfUpdateTexCount: Long = 0L

    private var framePerfDrawCpuTotalNs: Long = 0L
    private var framePerfDrawCpuMaxNs: Long = 0L
    private var framePerfDrawCpuCount: Long = 0L

    private var framePerfWholeDrawTotalNs: Long = 0L
    private var framePerfWholeDrawMaxNs: Long = 0L
    private var framePerfWholeDrawCount: Long = 0L

    private var framePerfLastFrameStartNs: Long = 0L
    private var framePerfIntervalTotalNs: Long = 0L
    private var framePerfIntervalMaxNs: Long = 0L
    private var framePerfIntervalCount: Long = 0L
    private var framePerfIntervalGt20ms: Long = 0L
    private var framePerfIntervalGt33ms: Long = 0L

    private var framePerfNewFramesCount: Long = 0L
    private var framePerfRepeatedFramesCount: Long = 0L

    private var lastFramePerfLogNs: Long = 0L
    private val framePerfSb: StringBuilder = StringBuilder(512)
    private var framePerfLoggedPlaybackStart: Boolean = false
    private var lastSeenTexTimestampA: Long = -1L
    private var lastSeenTexTimestampB: Long = -1L

    private fun logPlaybackStart(clip: Clip, fs: FrameSource?) {
        val codecStr = fs?.codecName ?: fs?.currentMimeType ?: "unknown"
        val proxyStore = overlayTextureCache.proxyStore ?: OverlayTextureCache.defaultProxyStore
        val isProxyUsed = proxyStore?.getReadyProxyPath(clip.path) != null
        try {
            android.util.Log.i(
                "FramePerf",
                "Playback Start: clipId=${clip.id}, res=${clip.width}x${clip.height} (display=${clip.displayWidth}x${clip.displayHeight}), fps=${clip.frameRate}, codec=$codecStr, proxyUsed=$isProxyUsed"
            )
        } catch (_: Throwable) {
            println("[FramePerf] Playback Start: clipId=${clip.id}, res=${clip.width}x${clip.height} (display=${clip.displayWidth}x${clip.displayHeight}), fps=${clip.frameRate}, codec=$codecStr, proxyUsed=$isProxyUsed")
        }
    }

    // Foreground/background matrices & parameters delegated to RenderScratchBuffers (Rule R10)
    private val fgNormMatA: FloatArray get() = scratch.fgNormMatA
    private val fgNormMatB: FloatArray get() = scratch.fgNormMatB
    private val bgNormMat: FloatArray get() = scratch.bgNormMat
    private val cropUvMat: FloatArray get() = scratch.cropUvMat
    private val bgMatA: FloatArray get() = scratch.bgMatA
    private val bgMatB: FloatArray get() = scratch.bgMatB
    private val bgParamsA: FloatArray get() = scratch.bgParamsA
    private val bgParamsB: FloatArray get() = scratch.bgParamsB
    private var lastActiveVideoTexId: Int = 0
    private val lastActiveVideoMat: FloatArray get() = scratch.lastActiveVideoMat
    private val lastActiveCrop: FloatArray get() = scratch.lastActiveCrop

    internal val drawSpec = DrawSpec()

    private val contributors = mutableListOf<RenderContributor>()
    private val disabledContributors = mutableSetOf<RenderContributor>()
    private var sortedContributors: Array<RenderContributor> = emptyArray()
    private var cachedSnapshot: TimelineSnapshot? = null
    private var contributorLaneMap: Array<IntArray> = emptyArray()

    private val prefetchers = mutableListOf<Prefetcher>()
    private val pendingSurfaceFramesA = AtomicInteger(0)
    private val pendingSurfaceFramesB = AtomicInteger(0)
    private val frameLockA = java.lang.Object()
    private val frameLockB = java.lang.Object()

    val prefetchCoordinator = PrefetchCoordinator(
        holder = holder,
        playhead = playhead,
        prefetchersProvider = { prefetchers },
        onVideoDecoderPrefetch = { clipIndex, sourceUs ->
            onVideoDecoderPrefetch?.invoke(clipIndex, sourceUs)
        }
    )

    fun registerContributor(c: RenderContributor) {
        if (!contributors.contains(c)) {
            contributors.add(c)
            rebuildContributors()
        }
    }

    fun unregisterContributor(c: RenderContributor) {
        if (contributors.remove(c)) {
            disabledContributors.remove(c)
            rebuildContributors()
        }
    }

    fun isContributorDisabled(c: RenderContributor): Boolean = disabledContributors.contains(c)

    private fun rebuildContributors() {
        val sorted = contributors.sortedBy { it.order }
        sortedContributors = sorted.toTypedArray()
        cachedSnapshot = null
    }

    fun registerPrefetcher(p: Prefetcher) {
        if (!prefetchers.contains(p)) {
            prefetchers.add(p)
        }
    }

    fun unregisterPrefetcher(p: Prefetcher) {
        prefetchers.remove(p)
    }

    fun startPrefetch(scope: CoroutineScope) {
        // Disabled: Standby slot in onDrawFrame handles pre-warming safely without extra decoders.
    }

    /**
     * Currently selected overlay item ID drawn last (topmost) on preview without mutating project z-index.
     */
    @Volatile
    override var selectedOverlayIdForPreview: String? = null

    fun stopPrefetch() {
        // Disabled
    }

    fun triggerPrefetch(windowUs: Long = 2_000_000L) {
        // Disabled
    }

    @Volatile
    private var forceAccurateSeekPending = false

    fun requestAccurateSeek() {
        forceAccurateSeekPending = true
        onSeekRequested?.invoke()
        PreviewEventLog.log(PreviewEventType.SEEK_ENTER, reason = "requestAccurateSeek")
        safeRequestRender(RenderRequestCaller.SEEK)
    }

    fun requestRender(caller: RenderRequestCaller = RenderRequestCaller.OTHER) {
        safeRequestRender(caller)
    }

    /**
     * Resolves the current frame and executes active RenderContributors (Hot Path).
     * Zero allocations, zero locks, zero sleep.
     */
    fun renderFrame(
        outputWidth: Int = PREVIEW_W,
        outputHeight: Int = PREVIEW_H
    ): ResolvedFrame {
        // Step 1: Read snapshot and playhead ONCE per frame
        val s = holder.current
        val previewTimeUs = trimPreviewTimeUs
        val tUs = if (previewTimeUs >= 0L) previewTimeUs else playhead.timeUs
        val gen = playhead.generation

        // Step 2: Ensure pre-allocated ActiveSet has capacity for lanes
        if (activeSet.laneItem.size < s.lanes.size) {
            activeSet = ActiveSet(s.lanes.size)
        }
        s.resolve(tUs, activeSet)

        // Step 3: Enforce Rule R11 (TimeMap) for clip source timestamps (zero-allocation)
        val clipA = if (activeSet.aIndex in s.project.clips.indices) {
            s.project.clips[activeSet.aIndex]
        } else null
        val sourceUsA = clipA?.resolveSourceUs(activeSet.aLocalUs) ?: 0L

        val isTransition = activeSet.bIndex >= 0 && activeSet.bIndex in s.project.clips.indices
        val clipB = if (isTransition) s.project.clips[activeSet.bIndex] else null
        val sourceUsB = clipB?.resolveSourceUs(activeSet.bLocalUs) ?: 0L

        // Step 4: Write resolved state into pre-allocated container
        resolvedFrame.clipAIndex = activeSet.aIndex
        resolvedFrame.clipAId = clipA?.id
        resolvedFrame.clipAPath = clipA?.path
        resolvedFrame.clipASourceUs = sourceUsA

        resolvedFrame.isTransition = isTransition
        resolvedFrame.clipBIndex = if (isTransition) activeSet.bIndex else -1
        resolvedFrame.clipBId = clipB?.id
        resolvedFrame.clipBPath = clipB?.path
        resolvedFrame.clipBSourceUs = sourceUsB

        resolvedFrame.transitionType = activeSet.type
        resolvedFrame.linearP = activeSet.linearP
        resolvedFrame.generation = gen
        resolvedFrame.tUs = tUs

        // Step 5: Update lane index table if snapshot changed (not on normal hot path)
        if (s !== cachedSnapshot) {
            updateLaneMapping(s)
        }

        // Step 6: Dispatch to active RenderContributors with failure isolation
        frameCtx.tUs = tUs
        frameCtx.snapshot = s
        frameCtx.active = activeSet
        frameCtx.outputWidth = outputWidth
        frameCtx.outputHeight = outputHeight

        for (i in sortedContributors.indices) {
            val c = sortedContributors[i]
            if (disabledContributors.contains(c)) continue

            val laneIndices = contributorLaneMap[i]
            var isActive = false
            for (j in laneIndices.indices) {
                val laneIdx = laneIndices[j]
                if (laneIdx in activeSet.laneItem.indices && activeSet.laneItem[laneIdx] >= 0) {
                    isActive = true
                    break
                }
            }

            if (isActive) {
                try {
                    c.onFrame(frameCtx)
                } catch (e: Throwable) {
                    disabledContributors.add(c)
                    try {
                        android.util.Log.e(
                            "PreviewRenderer",
                            "Disabling failing contributor ${c.javaClass.simpleName}: ${e.message}",
                            e
                        )
                    } catch (_: Throwable) {
                        System.err.println("PreviewRenderer: Disabling failing contributor ${c.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
        }

        return resolvedFrame
    }

    private fun updateLaneMapping(s: TimelineSnapshot) {
        cachedSnapshot = s
        val map = Array(sortedContributors.size) { i ->
            val c = sortedContributors[i]
            if (c.kinds.isEmpty()) {
                IntArray(0)
            } else {
                val indices = mutableListOf<Int>()
                for (laneIdx in s.project.lanes.indices) {
                    if (s.project.lanes[laneIdx].kind in c.kinds) {
                        indices.add(laneIdx)
                    }
                }
                indices.toIntArray()
            }
        }
        contributorLaneMap = map
    }

    // ---------------------------------------------------------------------------------------------
    // GLSurfaceView.Renderer implementation
    // ---------------------------------------------------------------------------------------------
    @Volatile
    private var isReleased: Boolean = false

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (isReleased) return
        PreviewWatchdog.glThread = Thread.currentThread()
        surfaceCreatedCount++
        val isEglLoss = surfaceCreatedCount > 1
        PreviewEventLog.log(
            if (isEglLoss) PreviewEventType.EGL_CONTEXT_LOSS else PreviewEventType.GL_SURFACE_CREATED,
            arg0 = surfaceCreatedCount.toLong(),
            reason = "recreate: renderer.init, textures, decoders, passes"
        )
        if (isEglLoss) {
            // Purge stale GL texture IDs from the destroyed EGL context before passes re-initialize.
            try { overlayTextureCache.clear() } catch (_: Throwable) {}
        }
        renderer.init()
        GlPassScope.restoreBaseline(PREVIEW_W, PREVIEW_H, renderer.glStateCache)
        recreateSurfaceTextures(regenerateGlTextures = false)
        releaseDecoders(synchronous = true)
        passRegistry.onGlCreated()
    }

    private fun recreateSurfaceTextureA(regenerateGlTexture: Boolean = true): SurfaceTexture {
        if (surfaceTextureA != null) {
            surfaceTextureA?.setOnFrameAvailableListener(null)
            surfaceTextureA?.release()
            ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE_TEXTURE, "stA")
        }
        pendingSurfaceFramesA.set(0)
        latchedClipIdA = null
        val texIdA = if (regenerateGlTexture && context != null && Thread.currentThread() === PreviewWatchdog.glThread) {
            renderer.recreateTextureA()
        } else {
            renderer.textureIdA()
        }
        val stA = SurfaceTexture(texIdA).apply {
            ResourceTracker.onCreated(ResourceTracker.ResourceType.SURFACE_TEXTURE, "stA")
            setDefaultBufferSize(PREVIEW_W, PREVIEW_H)
            setOnFrameAvailableListener({
                pendingSurfaceFramesA.incrementAndGet()
                synchronized(frameLockA) {
                    frameLockA.notifyAll()
                }
                isWaitingForFrame = false
                val modeNow = resolveEffectivePlayMode()
                if (modeNow != PlayMode.PLAYING) {
                    safeRequestRender(RenderRequestCaller.ON_FRAME_AVAILABLE)
                } else if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                    PacePerfTracker.onRequestRender(RenderRequestCaller.ON_FRAME_AVAILABLE, modeNow)
                }
            }, stCallbackHandler)
        }
        surfaceTextureA = stA
        return stA
    }

    private fun recreateSurfaceTextureB(regenerateGlTexture: Boolean = true): SurfaceTexture {
        if (surfaceTextureB != null) {
            surfaceTextureB?.setOnFrameAvailableListener(null)
            surfaceTextureB?.release()
            ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE_TEXTURE, "stB")
        }
        pendingSurfaceFramesB.set(0)
        latchedClipIdB = null
        val texIdB = if (regenerateGlTexture && context != null && Thread.currentThread() === PreviewWatchdog.glThread) {
            renderer.recreateTextureB()
        } else {
            renderer.textureIdB()
        }
        val stB = SurfaceTexture(texIdB).apply {
            ResourceTracker.onCreated(ResourceTracker.ResourceType.SURFACE_TEXTURE, "stB")
            setDefaultBufferSize(PREVIEW_W, PREVIEW_H)
            setOnFrameAvailableListener({
                pendingSurfaceFramesB.incrementAndGet()
                synchronized(frameLockB) {
                    frameLockB.notifyAll()
                }
                isWaitingForFrame = false
                val modeNow = resolveEffectivePlayMode()
                if (modeNow != PlayMode.PLAYING) {
                    safeRequestRender(RenderRequestCaller.ON_FRAME_AVAILABLE)
                } else if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                    PacePerfTracker.onRequestRender(RenderRequestCaller.ON_FRAME_AVAILABLE, modeNow)
                }
            }, stCallbackHandler)
        }
        surfaceTextureB = stB
        return stB
    }

    private fun recreateSurfaceTextures(regenerateGlTextures: Boolean = true) {
        recreateSurfaceTextureA(regenerateGlTexture = regenerateGlTextures)
        recreateSurfaceTextureB(regenerateGlTexture = regenerateGlTextures)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        PreviewWatchdog.glThread = Thread.currentThread()
        PreviewEventLog.log(PreviewEventType.GL_SURFACE_CHANGED, arg0 = width.toLong(), arg1 = height.toLong(), reason = "viewport=${width}x${height}")
        if (width > 0 && height > 0) {
            viewportWidth = width
            viewportHeight = height
            texelSize[0] = 1.0f / width.toFloat()
            texelSize[1] = 1.0f / height.toFloat()
            val surfaceAspect = width.toFloat() / height.toFloat()
            val currentMode = currentAspectRatioMode
            val firstClip = holder.current.project.clips.firstOrNull()
            val resolvedAspect = if (firstClip != null || currentMode != AspectRatioMode.ORIGINAL) {
                Companion.resolveEffectiveAspect(currentMode, firstClip)
            } else {
                surfaceAspect
            }
            val targetAspect = if (resolvedAspect > 0f) resolvedAspect else if (_canvasAspectRatio > 0f) _canvasAspectRatio else surfaceAspect
            _canvasAspectRatio = targetAspect
            Companion.setCanvasAspectRatio(targetAspect)
            TransitionRenderer.canvasAspect = targetAspect
        }
        GlPassScope.restoreBaseline(width, height, renderer.glStateCache)
        requestRender()
        onRenderRequested?.invoke()
    }

    private var lastPausedTargetUs: Long = -1L
    private var pausedCatchUpAttempts: Int = 0

    private fun checkIsCatchingUp(frame: ResolvedFrame, isTransition: Boolean): Boolean {
        // During active scrubbing/flinging: fast keyframe preview is shown, no loader needed.
        // Only signal catching-up (loader) when truly paused and waiting for accurate frame.
        val effectiveMode = resolveEffectivePlayMode()
        val isScrubOrFling = effectiveMode == PlayMode.SCRUBBING ||
                effectiveMode == PlayMode.FLINGING
        if (isScrubOrFling) {
            lastPausedTargetUs = -1L
            pausedCatchUpAttempts = 0
            return false
        }

        return if (effectiveMode == PlayMode.PAUSED) {
            if (frame.tUs != lastPausedTargetUs) {
                lastPausedTargetUs = frame.tUs
                pausedCatchUpAttempts = 0
            }
            pausedCatchUpAttempts++
            if (pausedCatchUpAttempts > 120) {
                markPausedFrameSettled()
                false
            } else {
                val activeFs = if (primarySlot == 0) frameSourceA else frameSourceB
                if (isTransition) {
                    if (prewarmGuard.isExhausted(0) && prewarmGuard.isExhausted(1)) {
                        return false
                    }
                    val isOutgoingOnSlotB = drawSpec.swapTextures
                    val slot0TargetUs = TransitionSyncPolicy.slot0TargetSourceUs(
                        isOutgoingOnSlotB, frame.clipASourceUs, frame.clipBSourceUs
                    )
                    val slot1TargetUs = TransitionSyncPolicy.slot1TargetSourceUs(
                        isOutgoingOnSlotB, frame.clipASourceUs, frame.clipBSourceUs
                    )
                    val readySlot0 = prewarmGuard.isExhausted(0) || (frameSourceA != null && frameSourceA!!.prewarmStage >= 3 &&
                            !frameSourceA!!.isCatchingUpFromSeek && frameSourceA!!.hasValidFrameNear(slot0TargetUs))
                    val readySlot1 = prewarmGuard.isExhausted(1) || (frameSourceB != null && frameSourceB!!.prewarmStage >= 3 &&
                            !frameSourceB!!.isCatchingUpFromSeek && frameSourceB!!.hasValidFrameNear(slot1TargetUs))
                    !(readySlot0 && readySlot1)
                } else {
                    if (prewarmGuard.isExhausted(primarySlot)) {
                        return false
                    }
                    val isReady = activeFs != null && activeFs.prewarmStage >= 3 &&
                            !activeFs.isCatchingUpFromSeek && activeFs.hasValidFrameNear(frame.clipASourceUs)
                    !isReady
                }
            }
        } else {
            lastPausedTargetUs = -1L
            pausedCatchUpAttempts = 0
            val hasValidFrameNear = if (isTransition) {
                val isOutgoingOnSlotB = drawSpec.swapTextures
                val slot0TargetUs = TransitionSyncPolicy.slot0TargetSourceUs(
                    isOutgoingOnSlotB, frame.clipASourceUs, frame.clipBSourceUs
                )
                val slot1TargetUs = TransitionSyncPolicy.slot1TargetSourceUs(
                    isOutgoingOnSlotB, frame.clipASourceUs, frame.clipBSourceUs
                )
                (frameSourceA?.hasValidFrameNear(slot0TargetUs) == true) &&
                        (frameSourceB?.hasValidFrameNear(slot1TargetUs) == true)
            } else {
                val activeFs = if (primarySlot == 0) frameSourceA else frameSourceB
                activeFs?.hasValidFrameNear(frame.clipASourceUs) == true
            }
            if (hasValidFrameNear) {
                false
            } else if (isTransition) {
                !isFirstFrameLatched ||
                    (frameSourceA != null && (frameSourceA!!.prewarmStage < 3 || frameSourceA!!.isCatchingUpFromSeek)) ||
                    (frameSourceB != null && (frameSourceB!!.prewarmStage < 3 || frameSourceB!!.isCatchingUpFromSeek))
            } else {
                val activeFs = if (primarySlot == 0) frameSourceA else frameSourceB
                !isFirstFrameLatched || (activeFs != null && (activeFs.prewarmStage < 3 || activeFs.isCatchingUpFromSeek))
            }
        }
    }

    private fun isDecoderActivelyWorking(fs: FrameSource?, slotIndex: Int): Boolean {
        if (prewarmGuard.isExhausted(slotIndex)) return false
        if (fs == null) return true
        val pendingFrames = if (slotIndex == 0) pendingSurfaceFramesA.get() else pendingSurfaceFramesB.get()
        return fs.prewarmStage < 3 ||
            fs.isCatchingUpFromSeek ||
            fs.didReleaseOutputBuffer ||
            pendingFrames > 0
    }

    private fun isAnyActiveDecoderWorking(isTransition: Boolean): Boolean {
        return if (isTransition) {
            isDecoderActivelyWorking(frameSourceA, 0) || isDecoderActivelyWorking(frameSourceB, 1)
        } else {
            val activeFs = if (primarySlot == 0) frameSourceA else frameSourceB
            isDecoderActivelyWorking(activeFs, primarySlot)
        }
    }

    private fun updateWaitingStateAfterDraw(
        frame: ResolvedFrame,
        isTransition: Boolean,
        isPaused: Boolean,
        isPlayingMode: Boolean
    ) {
        val isCatchingUp = checkIsCatchingUp(frame, isTransition)
        if (isCatchingUp) {
            if (isPaused) {
                val anyActivelyWorking = isAnyActiveDecoderWorking(isTransition)
                if (PreviewLoadingCoordinator.shouldWaitForPausedFrame(
                        isPaused = true,
                        isCatchingUp = true,
                        isFirstFrameLatched = isFirstFrameLatched,
                        anyDecoderActivelyWorking = anyActivelyWorking
                    )
                ) {
                    isWaitingForFrame = true
                    if (anyActivelyWorking) {
                        safeRequestRender()
                    }
                } else {
                    // Decoder is idle and a valid closest frame is already displayed.
                    // Settle immediately so no orphaned waiting state or loader loop can occur.
                    markPausedFrameSettled()
                }
            } else if (!isPlayingMode) {
                safeRequestRender()
            }
        } else if (isWaitingForFrame && isFirstFrameLatched) {
            // Target frame is already decoded and latched on screen (e.g., ACCEPT_CURRENT);
            // clear waiting state immediately so FrameDriver/loader do not spin or stall.
            isWaitingForFrame = false
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        if (isReleased) return
        glDrawInFlight.set(true)
        PreviewWatchdog.onDrawFrameStart()
        val startNs = System.nanoTime()
        val wasWaitingInitial = isWaitingForFrame
        var showedNewFrame = false
        var didDrawFrame = false
        try {
            if (isReleased) return
            scratch.resetFrameLists()
            lastResolvedLayerPlan = null
            lastResolvedLayerPlanTimeUs = Long.MIN_VALUE
            if (isSuspendedForLifecycle) {
                isWaitingForFrame = false
                return
            }
            if (isSuspendedForExport) {
                PreviewEventLog.onBlackoutClearBranch("isSuspendedForExport", "isSuspended=true")
                renderer.glStateCache.viewport(0, 0, viewportWidth, viewportHeight)
                GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }
            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                PacePerfTracker.onDrawFrameStart(playhead.mode)
            }
            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                if (playhead.mode == PlayMode.PLAYING) {
                    if (framePerfLastFrameStartNs > 0L) {
                        val intervalNs = startNs - framePerfLastFrameStartNs
                        framePerfIntervalTotalNs += intervalNs
                        if (intervalNs > framePerfIntervalMaxNs) framePerfIntervalMaxNs = intervalNs
                        framePerfIntervalCount++
                        if (intervalNs > 20_000_000L) framePerfIntervalGt20ms++
                        if (intervalNs > 33_333_333L) framePerfIntervalGt33ms++
                    }
                    framePerfLastFrameStartNs = startNs
                } else {
                    framePerfLastFrameStartNs = 0L
                }
            }
            val s = holder.current
            val clips = s.project.clips
            if (clips.isEmpty()) {
                PreviewEventLog.onBlackoutClearBranch("clips_empty", "clipCount=0")
                isFirstFrameLatched = false
                hasEverLatchedPreviewFrame = false
                isWaitingForFrame = false
                renderer.glStateCache.viewport(0, 0, viewportWidth, viewportHeight)
                GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }

            renderer.glStateCache.viewport(0, 0, viewportWidth, viewportHeight)

            val frame = renderFrame(viewportWidth, viewportHeight)
            if (frame.clipAIndex < 0) {
                PreviewEventLog.onBlackoutClearBranch("slot_invalid_negative_clip_index", "clipAIndex=${frame.clipAIndex}")
                GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                isWaitingForFrame = false
                return
            }

            var stA = surfaceTextureA ?: run {
                PreviewEventLog.onBlackoutClearBranch("surface_textures_null", "stA=false, stB=${surfaceTextureB != null}")
                return
            }
            var stB = surfaceTextureB ?: run {
                PreviewEventLog.onBlackoutClearBranch("surface_textures_null", "stA=true, stB=false")
                return
            }
            val clipA = s.project.clips.getOrNull(frame.clipAIndex)
            if (clipA == null) {
                PreviewEventLog.onBlackoutClearBranch("clipA_null", "clipAIndex=${frame.clipAIndex}, clipCount=${clips.size}")
                isWaitingForFrame = false
                return
            }

            val speedA = clipA.timeMap?.let { tm ->
                tm.speedNum.toFloat() / tm.speedDen.coerceAtLeast(1).toFloat()
            } ?: 1.0f
            val clipBForSpeed = if (frame.isTransition && frame.clipBIndex >= 0) s.project.clips.getOrNull(frame.clipBIndex) else null
            val speedB = clipBForSpeed?.timeMap?.let { tm ->
                tm.speedNum.toFloat() / tm.speedDen.coerceAtLeast(1).toFloat()
            } ?: 1.0f

            val effectiveMode = resolveEffectivePlayMode()
            val isPlayingMode = effectiveMode == PlayMode.PLAYING
            val isPaused = effectiveMode == PlayMode.PAUSED
            val isAccurateSeek = forceAccurateSeekPending && isPaused
            if (isAccurateSeek || !isPaused) {
                forceAccurateSeekPending = false
            }
            if (!isPaused && isWaitingForFrame) {
                isWaitingForFrame = false
            }
            val isScrubbing = !isAccurateSeek && (effectiveMode == PlayMode.SCRUBBING ||
                    effectiveMode == PlayMode.FLINGING)

            if (isScrubbing) {
                cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight = true)
                stA = surfaceTextureA ?: stA
                stB = surfaceTextureB ?: stB
                standbySlotReadyForClipId = null
                standbyPreparedPath = null
                standbyPreparedInUs = -1L
                standbyFailedClipId = null
            }

            // Prepare & batch-blit active PIP OES->2D textures BEFORE BaseVideoPass renders to FBO 0:
            // eliminates mid-frame mobile TBDR tile-buffer flushes/reloads, removes glGetIntegerv stalls,
            // and dispatches PIP target timestamps at the exact start of the frame.
            preparePipsBeforeBasePass(frame.tUs)
            // PipOesBlitter issues direct GL calls on offscreen FBOs; resync state cache cheaply.
            renderer.glStateCache.reset()
            didDrawFrame = true

            // Case 1: Active transition between Clip A and Clip B
            if (frame.isTransition && frame.clipBIndex >= 0) {
                val clipB = s.project.clips.getOrNull(frame.clipBIndex)
                if (clipB != null) {
                    if (activeStandbyPrep != null) {
                        if (!tryAdoptCompletedStandbyJob(clipB, frame.clipBIndex)) {
                            cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight = true)
                            stA = surfaceTextureA ?: stA
                            stB = surfaceTextureB ?: stB
                        }
                    }
                    val isOutgoingOnSlotB = (currentClipIndexB == frame.clipAIndex && frameSourceB?.clip?.id == clipA.id && currentClipIndexA != frame.clipAIndex)
                    drawSpec.swapTextures = isOutgoingOnSlotB

                    val transformA = evaluateClipTransform(clipA.id, frame.clipAIndex, s, frame.tUs, animatedClipTransformA)
                    val transformB = evaluateClipTransform(clipB.id, frame.clipBIndex, s, frame.tUs, animatedClipTransformB)
                    val latchWaitMs = if (isPlayingMode) 2L else 6L

                    if (isOutgoingOnSlotB) {
                        // Outgoing clipA is on Slot B (stB)
                        val clipAChanged = frameSourceB == null ||
                                currentClipIndexB != frame.clipAIndex ||
                                frameSourceB?.clip?.id != clipA.id ||
                                frameSourceB?.clip?.path != clipA.path
                        if (clipAChanged) {
                            val oldPathB = frameSourceB?.clip?.path
                            frameSourceB?.release(synchronous = true)
                            latchedClipIdB = null
                            if (oldPathB != null && oldPathB != clipA.path) {
                                stB = recreateSurfaceTextureB()
                            } else {
                                pendingSurfaceFramesB.set(0)
                            }
                            frameSourceB = FrameSource(toLegacyClip(clipA), stB).apply { slot = 1 }
                            ResourceTracker.logAliveCounts("slot_recreated_B")
                            currentClipIndexB = frame.clipAIndex
                        } else {
                            syncLegacyClipDurationIfNeeded(frameSourceB, clipA)
                        }
                        val fsWaitStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                        val fsOutgoing = frameSourceB
                        fsOutgoing?.playbackSpeed = speedA
                        fsOutgoing?.didReleaseOutputBuffer = false
                        if (fsOutgoing != null && fsOutgoing.prewarmStage < 3) {
                            fsOutgoing.ensureDecodedAt(frame.clipASourceUs)
                        }
                        val renderedA = try {
                            fsOutgoing?.frameAt(frame.clipASourceUs, isScrubbing = isScrubbing, isPaused = isPaused, mode = effectiveMode) ?: false
                        } catch (e: Exception) {
                            PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_fsOutgoing_B", e)
                            false
                        }
                        if (!renderedA && !isPlayingMode && fsOutgoing?.isCatchingUpFromSeek == true) {
                            prewarmGuard.syncSlotKey(1, clipA.id, clipA.path, frame.clipASourceUs)
                            val retryNowMs = android.os.SystemClock.uptimeMillis()
                            if (prewarmGuard.onCatchUpStep(1, renderedFrame = false, nowMs = retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(1)) {
                                isWaitingForFrame = false
                            }
                        }
                        if (fsOutgoing?.didReleaseOutputBuffer == true && pendingSurfaceFramesB.get() == 0) {
                            synchronized(frameLockB) {
                                if (pendingSurfaceFramesB.get() == 0) {
                                    try { frameLockB.wait(latchWaitMs) } catch (_: InterruptedException) {}
                                }
                            }
                        }
                        val pendingB = pendingSurfaceFramesB.getAndSet(0)
                        if (pendingB > 0 || (renderedA && latchedClipIdB != clipA.id && (fsOutgoing?.lastRenderedPtsUs ?: -1L) >= 0L)) {
                            val updateStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                            try {
                                var drained = 0
                                while (drained < pendingB) {
                                    stB.updateTexImage()
                                    drained++
                                }
                                if (drained == 0 && (fsOutgoing?.lastRenderedPtsUs ?: -1L) >= 0L) {
                                    stB.updateTexImage()
                                }
                                stB.getTransformMatrix(rawMatB)
                                latchedClipIdB = clipA.id
                                isFirstFrameLatched = true
                                isWaitingForFrame = false
                                prewarmGuard.onFrameLatched(1)
                                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                                    val ts = stB.timestamp
                                    if (ts != lastSeenTexTimestampB) {
                                        lastSeenTexTimestampB = ts
                                        showedNewFrame = true
                                        onNewFrameLatchedSlotB(ts)
                                    }
                                }
                            } catch (e: Exception) {
                                PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_stB", e)
                            }
                            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                                val updateDur = System.nanoTime() - updateStartNs
                                framePerfUpdateTexTotalNs += updateDur
                                if (updateDur > framePerfUpdateTexMaxNs) framePerfUpdateTexMaxNs = updateDur
                                framePerfUpdateTexCount++
                            }
                        } else if (fsOutgoing?.didReleaseOutputBuffer == true && !isPlayingMode) {
                            safeRequestRender()
                        }

                        // Incoming clipB is on Slot A (stA)
                        val clipBChanged = frameSourceA == null ||
                                currentClipIndexA != frame.clipBIndex ||
                                frameSourceA?.clip?.id != clipB.id ||
                                frameSourceA?.clip?.path != clipB.path
                        if (clipBChanged) {
                            val oldPathA = frameSourceA?.clip?.path
                            frameSourceA?.release(synchronous = true)
                            latchedClipIdA = null
                            if (oldPathA != null && oldPathA != clipB.path) {
                                stA = recreateSurfaceTextureA()
                            } else {
                                pendingSurfaceFramesA.set(0)
                            }
                            frameSourceA = FrameSource(toLegacyClip(clipB), stA).apply { slot = 0 }
                            ResourceTracker.logAliveCounts("slot_recreated_A")
                            currentClipIndexA = frame.clipBIndex
                        } else {
                            syncLegacyClipDurationIfNeeded(frameSourceA, clipB)
                        }
                        val fsIncoming = frameSourceA
                        fsIncoming?.playbackSpeed = speedB
                        fsIncoming?.didReleaseOutputBuffer = false
                        if (fsIncoming != null && fsIncoming.prewarmStage < 3) {
                            fsIncoming.ensureDecodedAt(frame.clipBSourceUs)
                        }
                        val renderedB = try {
                            fsIncoming?.frameAt(frame.clipBSourceUs, isScrubbing = isScrubbing, isPaused = isPaused, mode = effectiveMode) ?: false
                        } catch (e: Exception) {
                            PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_fsIncoming_A", e)
                            false
                        }
                        if (!renderedB && !isPlayingMode && fsIncoming?.isCatchingUpFromSeek == true) {
                            prewarmGuard.syncSlotKey(0, clipB.id, clipB.path, frame.clipBSourceUs)
                            val retryNowMs = android.os.SystemClock.uptimeMillis()
                            if (prewarmGuard.onCatchUpStep(0, renderedFrame = false, nowMs = retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(0)) {
                                isWaitingForFrame = false
                            }
                        }
                        if (fsIncoming?.didReleaseOutputBuffer == true && pendingSurfaceFramesA.get() == 0) {
                            synchronized(frameLockA) {
                                if (pendingSurfaceFramesA.get() == 0) {
                                    try { frameLockA.wait(latchWaitMs) } catch (_: InterruptedException) {}
                                }
                            }
                        }
                        val pendingA = pendingSurfaceFramesA.getAndSet(0)
                        if (pendingA > 0 || (renderedB && latchedClipIdA != clipB.id && (fsIncoming?.lastRenderedPtsUs ?: -1L) >= 0L)) {
                            val updateStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                            try {
                                var drained = 0
                                while (drained < pendingA) {
                                    stA.updateTexImage()
                                    drained++
                                }
                                if (drained == 0 && (fsIncoming?.lastRenderedPtsUs ?: -1L) >= 0L) {
                                    stA.updateTexImage()
                                }
                                stA.getTransformMatrix(rawMatA)
                                latchedClipIdA = clipB.id
                                isFirstFrameLatched = true
                                isWaitingForFrame = false
                                prewarmGuard.onFrameLatched(0)
                                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                                    val ts = stA.timestamp
                                    if (ts != lastSeenTexTimestampA) {
                                        lastSeenTexTimestampA = ts
                                        showedNewFrame = true
                                        onNewFrameLatchedSlotA(ts)
                                    }
                                }
                            } catch (e: Exception) {
                                PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_stA", e)
                            }
                            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                                val updateDur = System.nanoTime() - updateStartNs
                                framePerfUpdateTexTotalNs += updateDur
                                if (updateDur > framePerfUpdateTexMaxNs) framePerfUpdateTexMaxNs = updateDur
                                framePerfUpdateTexCount++
                            }
                        } else if (fsIncoming?.didReleaseOutputBuffer == true && !isPlayingMode) {
                            safeRequestRender()
                        }
                        if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                            val fsWaitDur = System.nanoTime() - fsWaitStartNs
                            framePerfDecoderWaitTotalNs += fsWaitDur
                            if (fsWaitDur > framePerfDecoderWaitMaxNs) framePerfDecoderWaitMaxNs = fsWaitDur
                            framePerfDecoderWaitCount++
                            if (!framePerfLoggedPlaybackStart) {
                                framePerfLoggedPlaybackStart = true
                                logPlaybackStart(clipA, fsOutgoing)
                            }
                        }

                        computeFgNormMatrix(fgNormMatA, transformA, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
                        applyClipCropToTexMatrix(rawMatB, matA, clipA.displayWidth, clipA.displayHeight, transformA, cropUvMat)
                        calculateClipCrop(clipA.displayWidth, clipA.displayHeight, transformA, cropA)
                        computeBgNormMatrix(bgNormMat, transformA, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
                        Matrix.multiplyMM(bgMatA, 0, rawMatB, 0, bgNormMat, 0)

                        computeFgNormMatrix(fgNormMatB, transformB, clipB.displayWidth, clipB.displayHeight, this.canvasAspectRatio)
                        applyClipCropToTexMatrix(rawMatA, matB, clipB.displayWidth, clipB.displayHeight, transformB, cropUvMat)
                        calculateClipCrop(clipB.displayWidth, clipB.displayHeight, transformB, cropB)
                        computeBgNormMatrix(bgNormMat, transformB, clipB.displayWidth, clipB.displayHeight, this.canvasAspectRatio)
                        Matrix.multiplyMM(bgMatB, 0, rawMatA, 0, bgNormMat, 0)
                    } else {
                        // Outgoing clipA is on Slot A (stA)
                        val clipAChanged = frameSourceA == null ||
                                currentClipIndexA != frame.clipAIndex ||
                                frameSourceA?.clip?.id != clipA.id ||
                                frameSourceA?.clip?.path != clipA.path
                        if (clipAChanged) {
                            val oldPathA = frameSourceA?.clip?.path
                            frameSourceA?.release(synchronous = true)
                            latchedClipIdA = null
                            if (oldPathA != null && oldPathA != clipA.path) {
                                stA = recreateSurfaceTextureA()
                            } else {
                                pendingSurfaceFramesA.set(0)
                            }
                            frameSourceA = FrameSource(toLegacyClip(clipA), stA).apply { slot = 0 }
                            ResourceTracker.logAliveCounts("slot_recreated_A")
                            currentClipIndexA = frame.clipAIndex
                        } else {
                            syncLegacyClipDurationIfNeeded(frameSourceA, clipA)
                        }
                        val fsWaitStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                        val fsOutgoing = frameSourceA
                        fsOutgoing?.playbackSpeed = speedA
                        fsOutgoing?.didReleaseOutputBuffer = false
                        if (fsOutgoing != null && fsOutgoing.prewarmStage < 3) {
                            fsOutgoing.ensureDecodedAt(frame.clipASourceUs)
                        }
                        val renderedA = try {
                            fsOutgoing?.frameAt(frame.clipASourceUs, isScrubbing = isScrubbing, isPaused = isPaused, mode = effectiveMode) ?: false
                        } catch (e: Exception) {
                            PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_fsOutgoing_A", e)
                            false
                        }
                        if (!renderedA && !isPlayingMode && fsOutgoing?.isCatchingUpFromSeek == true) {
                            prewarmGuard.syncSlotKey(0, clipA.id, clipA.path, frame.clipASourceUs)
                            val retryNowMs = android.os.SystemClock.uptimeMillis()
                            if (prewarmGuard.onCatchUpStep(0, renderedFrame = false, nowMs = retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(0)) {
                                isWaitingForFrame = false
                            }
                        }
                        if (fsOutgoing?.didReleaseOutputBuffer == true && pendingSurfaceFramesA.get() == 0) {
                            synchronized(frameLockA) {
                                if (pendingSurfaceFramesA.get() == 0) {
                                    try { frameLockA.wait(latchWaitMs) } catch (_: InterruptedException) {}
                                }
                            }
                        }
                        val pendingA = pendingSurfaceFramesA.getAndSet(0)
                        if (pendingA > 0 || (renderedA && latchedClipIdA != clipA.id && (fsOutgoing?.lastRenderedPtsUs ?: -1L) >= 0L)) {
                            val updateStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                            try {
                                var drained = 0
                                while (drained < pendingA) {
                                    stA.updateTexImage()
                                    drained++
                                }
                                if (drained == 0 && (fsOutgoing?.lastRenderedPtsUs ?: -1L) >= 0L) {
                                    stA.updateTexImage()
                                }
                                stA.getTransformMatrix(rawMatA)
                                latchedClipIdA = clipA.id
                                isFirstFrameLatched = true
                                isWaitingForFrame = false
                                prewarmGuard.onFrameLatched(0)
                                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                                    val ts = stA.timestamp
                                    if (ts != lastSeenTexTimestampA) {
                                        lastSeenTexTimestampA = ts
                                        showedNewFrame = true
                                        onNewFrameLatchedSlotA(ts)
                                    }
                                }
                            } catch (e: Exception) {
                                PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_stA", e)
                            }
                            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                                val updateDur = System.nanoTime() - updateStartNs
                                framePerfUpdateTexTotalNs += updateDur
                                if (updateDur > framePerfUpdateTexMaxNs) framePerfUpdateTexMaxNs = updateDur
                                framePerfUpdateTexCount++
                            }
                        } else if (fsOutgoing?.didReleaseOutputBuffer == true && !isPlayingMode) {
                            safeRequestRender()
                        }

                        // Incoming clipB is on Slot B (stB)
                        val clipBChanged = frameSourceB == null ||
                                currentClipIndexB != frame.clipBIndex ||
                                frameSourceB?.clip?.id != clipB.id ||
                                frameSourceB?.clip?.path != clipB.path
                        if (clipBChanged) {
                            val oldPathB = frameSourceB?.clip?.path
                            frameSourceB?.release(synchronous = true)
                            latchedClipIdB = null
                            if (oldPathB != null && oldPathB != clipB.path) {
                                stB = recreateSurfaceTextureB()
                            } else {
                                pendingSurfaceFramesB.set(0)
                            }
                            frameSourceB = FrameSource(toLegacyClip(clipB), stB).apply { slot = 1 }
                            ResourceTracker.logAliveCounts("slot_recreated_B")
                            currentClipIndexB = frame.clipBIndex
                        } else {
                            syncLegacyClipDurationIfNeeded(frameSourceB, clipB)
                        }
                        val fsIncoming = frameSourceB
                        fsIncoming?.playbackSpeed = speedB
                        fsIncoming?.didReleaseOutputBuffer = false
                        if (fsIncoming != null && fsIncoming.prewarmStage < 3) {
                            fsIncoming.ensureDecodedAt(frame.clipBSourceUs)
                        }
                        val renderedB = try {
                            fsIncoming?.frameAt(frame.clipBSourceUs, isScrubbing = isScrubbing, isPaused = isPaused, mode = effectiveMode) ?: false
                        } catch (e: Exception) {
                            PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_fsIncoming_B", e)
                            false
                        }
                        if (!renderedB && !isPlayingMode && fsIncoming?.isCatchingUpFromSeek == true) {
                            prewarmGuard.syncSlotKey(1, clipB.id, clipB.path, frame.clipBSourceUs)
                            val retryNowMs = android.os.SystemClock.uptimeMillis()
                            if (prewarmGuard.onCatchUpStep(1, renderedFrame = false, nowMs = retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(1)) {
                                isWaitingForFrame = false
                            }
                        }
                        if (fsIncoming?.didReleaseOutputBuffer == true && pendingSurfaceFramesB.get() == 0) {
                            synchronized(frameLockB) {
                                if (pendingSurfaceFramesB.get() == 0) {
                                    try { frameLockB.wait(latchWaitMs) } catch (_: InterruptedException) {}
                                }
                            }
                        }
                        val pendingB = pendingSurfaceFramesB.getAndSet(0)
                        if (pendingB > 0 || (renderedB && latchedClipIdB != clipB.id && (fsIncoming?.lastRenderedPtsUs ?: -1L) >= 0L)) {
                            val updateStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                            try {
                                var drained = 0
                                while (drained < pendingB) {
                                    stB.updateTexImage()
                                    drained++
                                }
                                if (drained == 0 && (fsIncoming?.lastRenderedPtsUs ?: -1L) >= 0L) {
                                    stB.updateTexImage()
                                }
                                stB.getTransformMatrix(rawMatB)
                                latchedClipIdB = clipB.id
                                isFirstFrameLatched = true
                                isWaitingForFrame = false
                                prewarmGuard.onFrameLatched(1)
                                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                                    val ts = stB.timestamp
                                    if (ts != lastSeenTexTimestampB) {
                                        lastSeenTexTimestampB = ts
                                        showedNewFrame = true
                                        onNewFrameLatchedSlotB(ts)
                                    }
                                }
                            } catch (e: Exception) {
                                PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.case1_stB", e)
                            }
                            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                                val updateDur = System.nanoTime() - updateStartNs
                                framePerfUpdateTexTotalNs += updateDur
                                if (updateDur > framePerfUpdateTexMaxNs) framePerfUpdateTexMaxNs = updateDur
                                framePerfUpdateTexCount++
                            }
                        } else if (fsIncoming?.didReleaseOutputBuffer == true && !isPlayingMode) {
                            safeRequestRender()
                        }
                        if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                            val fsWaitDur = System.nanoTime() - fsWaitStartNs
                            framePerfDecoderWaitTotalNs += fsWaitDur
                            if (fsWaitDur > framePerfDecoderWaitMaxNs) framePerfDecoderWaitMaxNs = fsWaitDur
                            framePerfDecoderWaitCount++
                            if (!framePerfLoggedPlaybackStart) {
                                framePerfLoggedPlaybackStart = true
                                logPlaybackStart(clipA, fsOutgoing)
                            }
                        }

                        computeFgNormMatrix(fgNormMatA, transformA, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
                        applyClipCropToTexMatrix(rawMatA, matA, clipA.displayWidth, clipA.displayHeight, transformA, cropUvMat)
                        calculateClipCrop(clipA.displayWidth, clipA.displayHeight, transformA, cropA)
                        computeBgNormMatrix(bgNormMat, transformA, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
                        Matrix.multiplyMM(bgMatA, 0, rawMatA, 0, bgNormMat, 0)

                        computeFgNormMatrix(fgNormMatB, transformB, clipB.displayWidth, clipB.displayHeight, this.canvasAspectRatio)
                        applyClipCropToTexMatrix(rawMatB, matB, clipB.displayWidth, clipB.displayHeight, transformB, cropUvMat)
                        calculateClipCrop(clipB.displayWidth, clipB.displayHeight, transformB, cropB)
                        computeBgNormMatrix(bgNormMat, transformB, clipB.displayWidth, clipB.displayHeight, this.canvasAspectRatio)
                        Matrix.multiplyMM(bgMatB, 0, rawMatB, 0, bgNormMat, 0)
                    }

                    val aScreen = if (canvasAspectRatio > 0f) canvasAspectRatio else (9f / 16f)

                    val bgA = getClipBackground(clipA.id)
                    var bgModeA = packBackground(bgA, bgParamsA)
                    val videoAspectA = computeVideoAspect(clipA.displayWidth, clipA.displayHeight, transformA)
                    if (shouldUseAutoBlurBackground(bgModeA, transformA, videoAspectA, aScreen)) {
                        bgModeA = 2
                        bgParamsA[0] = 0f
                        bgParamsA[1] = 0f
                        bgParamsA[2] = 0f
                        bgParamsA[3] = if (bgA.blurLevel > 0.01f) bgA.blurLevel.coerceIn(0.01f, 1.0f) else 0.5f
                    }
                    val chromaA = getClipChromaKey(clipA.id)
                    if (bgModeA != 0 && !chromaA.isEffectivelyActive && isForegroundCoveringCanvas(transformA, clipA.displayWidth, clipA.displayHeight, aScreen)) {
                        bgModeA = 0
                    }

                    val bgB = getClipBackground(clipB.id)
                    var bgModeB = packBackground(bgB, bgParamsB)
                    val videoAspectB = computeVideoAspect(clipB.displayWidth, clipB.displayHeight, transformB)
                    if (shouldUseAutoBlurBackground(bgModeB, transformB, videoAspectB, aScreen)) {
                        bgModeB = 2
                        bgParamsB[0] = 0f
                        bgParamsB[1] = 0f
                        bgParamsB[2] = 0f
                        bgParamsB[3] = if (bgB.blurLevel > 0.01f) bgB.blurLevel.coerceIn(0.01f, 1.0f) else 0.5f
                    }
                    val chromaB = getClipChromaKey(clipB.id)
                    if (bgModeB != 0 && !chromaB.isEffectivelyActive && isForegroundCoveringCanvas(transformB, clipB.displayWidth, clipB.displayHeight, aScreen)) {
                        bgModeB = 0
                    }

                    val outgoingLatched = if (isOutgoingOnSlotB) latchedClipIdB == clipA.id else latchedClipIdA == clipA.id
                    val incomingLatched = if (isOutgoingOnSlotB) latchedClipIdA == clipB.id else latchedClipIdB == clipB.id
                    val targetLinearP = frame.linearP.coerceIn(0.0f, 1.0f)
                    val effectiveLinearP = TransitionSyncPolicy.resolveEffectiveTransitionProgress(
                        targetLinearP = targetLinearP,
                        outgoingLatched = outgoingLatched,
                        incomingLatched = incomingLatched
                    )
                    lastRenderedTransitionJunction = frame.clipAIndex
                    smoothedTransitionP = effectiveLinearP
                    val easedP = ProgramTimeline.ease(effectiveLinearP)
                    val legacyType = when (frame.transitionType) {
                        TransitionType.NONE -> com.flowcut.app.model.TransitionType.NONE
                        TransitionType.SLIDE -> com.flowcut.app.model.TransitionType.SLIDE
                        TransitionType.CIRCLE -> com.flowcut.app.model.TransitionType.CIRCLE
                        TransitionType.ZOOM -> com.flowcut.app.model.TransitionType.ZOOM
                        TransitionType.FADE -> com.flowcut.app.model.TransitionType.FADE
                    }

                    // Never scissor during active transitions: Clip B may have a different aspect ratio
                    // or transform than Clip A, and Slide/Zoom transitions animate across the full canvas.
                    val baseStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) System.nanoTime() else 0L
                    GlPassScope.runPass(
                        passName = "TransitionVideoPass",
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                        enableBlend = false,
                        enableScissor = false,
                        scissorRect = null,
                        stateCache = renderer.glStateCache
                    ) {
                        val adjustA = getClipColorAdjust(clipA.id)
                        packAdjust(adjustA, adjA0, adjA1, adjA2)
                        val adjustB = getClipColorAdjust(clipB.id)
                        packAdjust(adjustB, adjB0, adjB1, adjB2)

                        drawSpec.type = legacyType
                        drawSpec.transitionType = getJunctionTransitionType(frame.clipAIndex)
                        drawSpec.easedP = easedP
                        drawSpec.matA = matA
                        drawSpec.matB = matB
                        drawSpec.cropA = cropA
                        drawSpec.cropB = cropB
                        drawSpec.opacityA = transformA.opacity
                        drawSpec.opacityB = transformB.opacity
                        drawSpec.adjA0 = adjA0
                        drawSpec.adjA1 = adjA1
                        drawSpec.adjA2 = adjA2
                        drawSpec.adjB0 = adjB0
                        drawSpec.adjB1 = adjB1
                        drawSpec.adjB2 = adjB2
                        drawSpec.texelSize = texelSize
                        drawSpec.fgNormMatA = fgNormMatA
                        drawSpec.fgNormMatB = fgNormMatB
                        drawSpec.bgMatA = bgMatA
                        drawSpec.bgMatB = bgMatB
                        drawSpec.bgModeA = bgModeA
                        drawSpec.bgModeB = bgModeB
                        drawSpec.bgParamsA = bgParamsA
                        drawSpec.bgParamsB = bgParamsB
                        drawSpec.chromaEnabledA = chromaA.enabled
                        drawSpec.chromaColorArgbA = chromaA.colorArgb
                        drawSpec.chromaThresholdA = chromaA.threshold
                        drawSpec.chromaBlendA = chromaA.shadow
                        drawSpec.chromaEnabledB = chromaB.enabled
                        drawSpec.chromaColorArgbB = chromaB.colorArgb
                        drawSpec.chromaThresholdB = chromaB.threshold
                        drawSpec.chromaBlendB = chromaB.shadow
                        drawSpec.aspectRatio = if (canvasAspectRatio > 0f) canvasAspectRatio else if (viewportHeight > 0) viewportWidth.toFloat() / viewportHeight.toFloat() else (9.0f / 16.0f)

                        if (isOutgoingOnSlotB) {
                            if (easedP < 0.5f) {
                                lastActiveVideoTexId = renderer.textureIdB()
                                Matrix.multiplyMM(lastActiveVideoMat, 0, matA, 0, fgNormMatA, 0)
                                lastActiveCrop[0] = cropA[0]
                                lastActiveCrop[1] = cropA[1]
                            } else {
                                lastActiveVideoTexId = renderer.textureIdA()
                                Matrix.multiplyMM(lastActiveVideoMat, 0, matB, 0, fgNormMatB, 0)
                                lastActiveCrop[0] = cropB[0]
                                lastActiveCrop[1] = cropB[1]
                            }
                        } else {
                            if (easedP < 0.5f) {
                                lastActiveVideoTexId = renderer.textureIdA()
                                Matrix.multiplyMM(lastActiveVideoMat, 0, matA, 0, fgNormMatA, 0)
                                lastActiveCrop[0] = cropA[0]
                                lastActiveCrop[1] = cropA[1]
                            } else {
                                lastActiveVideoTexId = renderer.textureIdB()
                                Matrix.multiplyMM(lastActiveVideoMat, 0, matB, 0, fgNormMatB, 0)
                                lastActiveCrop[0] = cropB[0]
                                lastActiveCrop[1] = cropB[1]
                            }
                        }

                        resolveFilterAndEffect(if (easedP < 0.5f) clipA else clipB, frame.tUs)
                        consumePendingColorSampleIfNeeded(frame.tUs, restoreScissor = false, restoreScissorRect = null)
                        val drawCpuStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                        PreviewEventLog.onVideoDrawn()
                        renderer.draw(drawSpec)
                        if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                            val drawCpuDur = System.nanoTime() - drawCpuStartNs
                            framePerfDrawCpuTotalNs += drawCpuDur
                            if (drawCpuDur > framePerfDrawCpuMaxNs) framePerfDrawCpuMaxNs = drawCpuDur
                            framePerfDrawCpuCount++
                        }
                    }

                    if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                        val baseDur = System.nanoTime() - baseStartNs
                        passPerfBasePassTotalNs += baseDur
                        if (baseDur > passPerfBasePassMaxNs) passPerfBasePassMaxNs = baseDur
                        passPerfBasePassCount++
                    }

                    lastTransitionIncomingSlot = if (isOutgoingOnSlotB) 0 else 1
                    lastTransitionIncomingClipIndex = frame.clipBIndex

                    renderOverlaysStage(frame.tUs)

                    val isTransition = frame.isTransition && frame.clipBIndex >= 0
                    updateWaitingStateAfterDraw(frame, isTransition, isPaused, isPlayingMode)
                    return
                }
            }

            // Case 2: Single clip playback with Ping-Pong Primary & Standby Slots (Hard Cut)
        // Handover from Case 1 Transition exit:
        if (lastTransitionIncomingClipIndex != -1) {
            if (lastTransitionIncomingClipIndex == frame.clipAIndex) {
                primarySlot = lastTransitionIncomingSlot
                if (primarySlot == 0) {
                    frameSourceB?.release()
                    frameSourceB = null
                    currentClipIndexB = -1
                    latchedClipIdB = null
                } else {
                    frameSourceA?.release()
                    frameSourceA = null
                    currentClipIndexA = -1
                    latchedClipIdA = null
                }
                standbySlotReadyForClipId = null
                standbyPreparedPath = null
                standbyPreparedInUs = -1L
            }
            lastTransitionIncomingClipIndex = -1
        }
        lastRenderedTransitionJunction = -1
        smoothedTransitionP = 0f

        // Adopt completed background standby prewarm if we just crossed onto that clip
        if (activeStandbyPrep != null) {
            tryAdoptCompletedStandbyJob(clipA, frame.clipAIndex)
        }

        // 0ms Instant Cut Handover at the Boundary:
        if (primarySlot == 0) {
            val isCrossingToNextClip = currentClipIndexA != -1 && currentClipIndexA != frame.clipAIndex
            if (isCrossingToNextClip && activeStandbyPrep != null) {
                cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight = true)
                stA = surfaceTextureA ?: stA
                stB = surfaceTextureB ?: stB
            }
            val continuityLimitUs = maxOf(150_000L, (200_000L * speedA).toLong())
            val canSlotAContinue = !isCrossingToNextClip && frameSourceA != null && frameSourceA?.clip?.path == clipA.path &&
                (frameSourceA!!.prewarmStage >= 3) &&
                (kotlin.math.abs(frame.clipASourceUs - frameSourceA!!.lastDecodedPtsUs) <= continuityLimitUs ||
                 (frame.clipASourceUs >= frameSourceA!!.lastDecodedPtsUs && frame.clipASourceUs - frameSourceA!!.lastDecodedPtsUs <= continuityLimitUs))

            if (isCrossingToNextClip && !canSlotAContinue && (standbySlotReadyForClipId == clipA.id || (standbyPreparedPath == clipA.path && currentClipIndexB == frame.clipAIndex)) &&
                frameSourceB != null && (frameSourceB?.clip?.id == clipA.id || currentClipIndexB == frame.clipAIndex)) {
                primarySlot = 1
                standbySlotReadyForClipId = null
                standbyPreparedPath = null
                standbyPreparedInUs = -1L
                frameSourceA?.release()
                frameSourceA = null
                currentClipIndexA = -1
            }
        } else {
            val isCrossingToNextClip = currentClipIndexB != -1 && currentClipIndexB != frame.clipAIndex
            if (isCrossingToNextClip && activeStandbyPrep != null) {
                cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight = true)
                stA = surfaceTextureA ?: stA
                stB = surfaceTextureB ?: stB
            }
            val continuityLimitUs = maxOf(150_000L, (200_000L * speedA).toLong())
            val canSlotBContinue = !isCrossingToNextClip && frameSourceB != null && frameSourceB?.clip?.path == clipA.path &&
                (frameSourceB!!.prewarmStage >= 3) &&
                (kotlin.math.abs(frame.clipASourceUs - frameSourceB!!.lastDecodedPtsUs) <= continuityLimitUs ||
                 (frame.clipASourceUs >= frameSourceB!!.lastDecodedPtsUs && frame.clipASourceUs - frameSourceB!!.lastDecodedPtsUs <= continuityLimitUs))

            // primarySlot == 1: Release frameSourceA if it still held an old clip from before the transition
            if (frameSourceA != null && (frameSourceA?.clip?.id != clipA.id || frameSourceA?.clip?.path != clipA.path) && currentClipIndexA < frame.clipAIndex && !canSlotBContinue) {
                frameSourceA?.release()
                frameSourceA = null
                currentClipIndexA = -1
            }
            if (isCrossingToNextClip && !canSlotBContinue && (standbySlotReadyForClipId == clipA.id || (standbyPreparedPath == clipA.path && currentClipIndexA == frame.clipAIndex)) &&
                frameSourceA != null && (frameSourceA?.clip?.id == clipA.id || currentClipIndexA == frame.clipAIndex)) {
                primarySlot = 0
                standbySlotReadyForClipId = null
                standbyPreparedPath = null
                standbyPreparedInUs = -1L
                frameSourceB?.release()
                frameSourceB = null
                currentClipIndexB = -1
            }
        }

        if (primarySlot == 0) {
            // --- Slot A is Primary (stA / texAId) ---
            val clipAChanged = frameSourceA == null ||
                frameSourceA?.clip?.id != clipA.id ||
                frameSourceA?.clip?.path != clipA.path ||
                currentClipIndexA != frame.clipAIndex

            if (clipAChanged) {
                val legacyClipA = toLegacyClip(clipA)
                val activeFs = frameSourceA
                if (activeFs != null && activeFs.clip.path == clipA.path && activeFs.canReuse(legacyClipA)) {
                    // Reuse active decoder across split clips sharing the same media path
                    activeFs.clip = legacyClipA
                    if (activeFs.lastRenderedPtsUs >= 0L) {
                        latchedClipIdA = clipA.id
                    }
                    PreviewEventLog.log(PreviewEventType.FRAMESOURCE_REUSE, slot = 0, clipId = clipA.id, reason = "split_reuse")
                    currentClipIndexA = frame.clipAIndex
                    if (activeFs.prewarmStage >= 3) {
                        val currentPts = activeFs.lastDecodedPtsUs
                        val targetPts = frame.clipASourceUs
                        val effectiveTargetPts =
                            if (activeFs.isAtEndOfMedia)
                                minOf(targetPts, activeFs.lastAvailablePtsUs)
                            else targetPts
                        val fwdLimit = maxOf(600_000L, (400_000L * speedA).toLong())
                        val isContinuous = (currentPts != -1L) &&
                            (effectiveTargetPts >= currentPts - 100_000L && effectiveTargetPts <= currentPts + fwdLimit)
                        val shouldSeek = if (!isPaused && !isScrubbing) {
                            currentPts != -1L && (effectiveTargetPts < currentPts - 100_000L || effectiveTargetPts > currentPts + fwdLimit)
                        } else {
                            !isContinuous && (currentPts == -1L || kotlin.math.abs(effectiveTargetPts - currentPts) > 60_000L)
                        }
                        if (com.flowcut.app.BuildConfig.DEBUG) {
                            Log.w("SEEKTRACE", "DECIDE shouldSeek=$shouldSeek target=$targetPts eff=$effectiveTargetPts atEnd=${activeFs.isAtEndOfMedia}")
                        }
                        if (shouldSeek) {
                            pendingSurfaceFramesA.set(0)
                            val useFast = isScrubbing &&
                                activeFs.keyframeIntervalUs in 1..1_500_000L
                            activeFs.seekTo(effectiveTargetPts, fastKeyframeOnly = useFast)
                        }
                    }
                } else {
                    val oldPathA = frameSourceA?.clip?.path
                    frameSourceA?.release(synchronous = true)
                    latchedClipIdA = null
                    if (oldPathA != null && oldPathA != clipA.path) {
                        stA = recreateSurfaceTextureA()
                    } else {
                        pendingSurfaceFramesA.set(0)
                    }
                    frameSourceA = FrameSource(legacyClipA, stA).apply { slot = 0 }
                    ResourceTracker.logAliveCounts("slot_recreated_A")
                    currentClipIndexA = frame.clipAIndex
                }
            } else {
                currentClipIndexA = frame.clipAIndex
                if (frameSourceA == null || frameSourceA?.clip?.path != clipA.path) {
                    val oldPathA = frameSourceA?.clip?.path
                    frameSourceA?.release(synchronous = true)
                    latchedClipIdA = null
                    if (oldPathA != null && oldPathA != clipA.path) {
                        stA = recreateSurfaceTextureA()
                    } else {
                        pendingSurfaceFramesA.set(0)
                    }
                    frameSourceA = FrameSource(toLegacyClip(clipA), stA).apply { slot = 0 }
                    ResourceTracker.logAliveCounts("slot_recreated_A")
                } else {
                    syncLegacyClipDurationIfNeeded(frameSourceA, clipA)
                }
            }

            val fsWaitStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
            val fsA = frameSourceA
            if (fsA != null) {
                fsA.playbackSpeed = speedA
                prewarmGuard.syncSlotKey(0, clipA.id, clipA.path, frame.clipASourceUs)
                if (!prewarmGuard.isExhausted(0)) {
                    val retryNowMs = android.os.SystemClock.uptimeMillis()
                    if (fsA.prewarmStage < 2) {
                        val started = fsA.startCodecAndSeek(frame.clipASourceUs)
                        if (!isPlayingMode) {
                            if (prewarmGuard.onCodecStartAttempt(0, started, retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(0)) {
                                isWaitingForFrame = false
                            }
                        }
                    }
                    if (fsA.prewarmStage == 2) {
                        val reachedReady = fsA.stepPrewarmTo(
                            frame.clipASourceUs,
                            budgetNs = PreviewPrewarmGuard.PREWARM_STEP_BUDGET_NS
                        )
                        if (!isPlayingMode) {
                            if (prewarmGuard.onPrewarmStep(0, reachedReady || fsA.prewarmStage >= 3, retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(0)) {
                                isWaitingForFrame = false
                            }
                        }
                    } else if (fsA.prewarmStage >= 3) {
                        val rendered = try {
                            fsA.frameAt(frame.clipASourceUs, isScrubbing = isScrubbing, isPaused = isPaused, mode = effectiveMode)
                        } catch (e: Exception) {
                            PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.fsA", e)
                            false
                        }
                        if ((!rendered || isScrubbing) && !isPlayingMode && fsA.isCatchingUpFromSeek) {
                            if (prewarmGuard.onCatchUpStep(0, renderedFrame = rendered, nowMs = retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(0)) {
                                isWaitingForFrame = false
                            }
                        }
                    }
                } else {
                    isWaitingForFrame = false
                }
            }
            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                val fsWaitDur = System.nanoTime() - fsWaitStartNs
                framePerfDecoderWaitTotalNs += fsWaitDur
                if (fsWaitDur > framePerfDecoderWaitMaxNs) framePerfDecoderWaitMaxNs = fsWaitDur
                framePerfDecoderWaitCount++
                if (!framePerfLoggedPlaybackStart) {
                    framePerfLoggedPlaybackStart = true
                    logPlaybackStart(clipA, fsA)
                }
            }

            val waitMsA = if (isPlayingMode) 2L else 6L
            if ((fsA?.didReleaseOutputBuffer == true) && pendingSurfaceFramesA.get() == 0) {
                synchronized(frameLockA) {
                    if (pendingSurfaceFramesA.get() == 0) {
                        try {
                            frameLockA.wait(waitMsA)
                        } catch (_: InterruptedException) {}
                    }
                }
            }

            val pendingA = pendingSurfaceFramesA.getAndSet(0)
            if (pendingA > 0) {
                val updateStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                try {
                    var drained = 0
                    while (drained < pendingA) {
                        stA.updateTexImage()
                        drained++
                    }
                    stA.getTransformMatrix(rawMatA)
                    latchedClipIdA = clipA.id
                    isFirstFrameLatched = true
                    val stillSeekingExactA = !isPlayingMode && fsA != null && (
                        fsA.prewarmStage < 3 || fsA.isCatchingUpFromSeek
                    )
                    if (stillSeekingExactA) {
                        isWaitingForFrame = true
                        safeRequestRender()
                    } else {
                        isWaitingForFrame = false
                        prewarmGuard.onFrameLatched(0)
                    }
                    if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                        val ts = stA.timestamp
                        if (ts != lastSeenTexTimestampA) {
                            lastSeenTexTimestampA = ts
                            showedNewFrame = true
                            onNewFrameLatchedSlotA(ts)
                        }
                    }
                } catch (e: Exception) {
                    PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.stA", e)
                }
                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                    val updateDur = System.nanoTime() - updateStartNs
                    framePerfUpdateTexTotalNs += updateDur
                    if (updateDur > framePerfUpdateTexMaxNs) framePerfUpdateTexMaxNs = updateDur
                    framePerfUpdateTexCount++
                }
            } else if (fsA?.didReleaseOutputBuffer == true && !isPlayingMode) {
                safeRequestRender()
            }
            val clipAnimA = getClipAnimation(clipA.id)
            val transformA = evaluateClipTransform(clipA.id, frame.clipAIndex, s, frame.tUs, animatedClipTransformA)
            applyClipCropToTexMatrix(rawMatA, matA, clipA.displayWidth, clipA.displayHeight, transformA, cropUvMat)
            calculateClipCrop(clipA.displayWidth, clipA.displayHeight, transformA, cropA)

            // Standby Slot B: Off-GL-thread background pre-warm of upcoming clip within 3.0s
            pollOrLaunchStandbyPrewarm(targetSlot = 1, s = s, clipA = clipA, frame = frame, isScrubbing = isScrubbing)
            stB = surfaceTextureB ?: stB

            computeFgNormMatrix(fgNormMatA, transformA, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
            computeBgNormMatrix(bgNormMat, transformA, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
            Matrix.multiplyMM(bgMatA, 0, rawMatA, 0, bgNormMat, 0)
            val bgA = getClipBackground(clipA.id)
            var bgModeA = packBackground(bgA, bgParamsA)
            val videoAspectA = computeVideoAspect(clipA.displayWidth, clipA.displayHeight, transformA)
            val aScreen = if (canvasAspectRatio > 0f) canvasAspectRatio else (9f / 16f)
            if (shouldUseAutoBlurBackground(bgModeA, transformA, videoAspectA, aScreen)) {
                bgModeA = 2
                bgParamsA[0] = 0f
                bgParamsA[1] = 0f
                bgParamsA[2] = 0f
                bgParamsA[3] = if (bgA.blurLevel > 0.01f) bgA.blurLevel.coerceIn(0.01f, 1.0f) else 0.5f
            }
            val chromaA = getClipChromaKey(clipA.id)
            if (bgModeA != 0 && !chromaA.isEffectivelyActive && !clipAnimA.isActive && transformA.opacity >= 0.999f &&
                isForegroundCoveringCanvas(transformA, clipA.displayWidth, clipA.displayHeight, aScreen)
            ) {
                bgModeA = 0
            }

            val needsScissor = (bgModeA == 0) && !chromaA.isEffectivelyActive && !clipAnimA.isActive && transformA.opacity >= 0.999f &&
                computeScissorRect(viewportWidth, viewportHeight, transformA, clipA.displayWidth, clipA.displayHeight, scissorRect, aScreen)
            val baseStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) System.nanoTime() else 0L
            GlPassScope.runPass(
                passName = "BaseVideoPassSlotA",
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                enableBlend = false,
                enableScissor = needsScissor,
                scissorRect = if (needsScissor) scissorRect else null,
                stateCache = renderer.glStateCache
            ) {
                val adjustA = getClipColorAdjust(clipA.id)
                packAdjust(adjustA, adjA0, adjA1, adjA2)
                packAdjust(ClipColorAdjust.DEFAULT, adjB0, adjB1, adjB2)

                drawSpec.type = com.flowcut.app.model.TransitionType.NONE
                drawSpec.transitionType = 0
                drawSpec.easedP = 0.0f
                drawSpec.swapTextures = false
                drawSpec.matA = matA
                drawSpec.matB = matB
                drawSpec.cropA = cropA
                drawSpec.cropB = cropB
                drawSpec.opacityA = transformA.opacity
                drawSpec.opacityB = 0.0f
                drawSpec.adjA0 = adjA0
                drawSpec.adjA1 = adjA1
                drawSpec.adjA2 = adjA2
                drawSpec.adjB0 = adjB0
                drawSpec.adjB1 = adjB1
                drawSpec.adjB2 = adjB2
                drawSpec.texelSize = texelSize
                drawSpec.fgNormMatA = fgNormMatA
                drawSpec.fgNormMatB = null
                drawSpec.bgMatA = bgMatA
                drawSpec.bgMatB = null
                drawSpec.bgModeA = bgModeA
                drawSpec.bgModeB = 0
                drawSpec.bgParamsA = bgParamsA
                drawSpec.bgParamsB = null
                drawSpec.chromaEnabledA = chromaA.enabled
                drawSpec.chromaColorArgbA = chromaA.colorArgb
                drawSpec.chromaThresholdA = chromaA.threshold
                drawSpec.chromaBlendA = chromaA.shadow
                drawSpec.chromaEnabledB = false
                drawSpec.chromaColorArgbB = ClipChromaKey.DEFAULT_KEY_COLOR_ARGB
                drawSpec.chromaThresholdB = 0.0f
                drawSpec.chromaBlendB = 0.0f
                drawSpec.aspectRatio = if (canvasAspectRatio > 0f) canvasAspectRatio else if (viewportHeight > 0) viewportWidth.toFloat() / viewportHeight.toFloat() else (9.0f / 16.0f)
                lastActiveVideoTexId = renderer.textureIdA()
                Matrix.multiplyMM(lastActiveVideoMat, 0, matA, 0, fgNormMatA, 0)
                lastActiveCrop[0] = cropA[0]
                lastActiveCrop[1] = cropA[1]

                resolveFilterAndEffect(clipA, frame.tUs)
                consumePendingColorSampleIfNeeded(frame.tUs, restoreScissor = needsScissor, restoreScissorRect = scissorRect)
                val drawCpuStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                PreviewEventLog.onVideoDrawn()
                renderer.draw(drawSpec)
                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                    val drawCpuDur = System.nanoTime() - drawCpuStartNs
                    framePerfDrawCpuTotalNs += drawCpuDur
                    if (drawCpuDur > framePerfDrawCpuMaxNs) framePerfDrawCpuMaxNs = drawCpuDur
                    framePerfDrawCpuCount++
                }
            }

            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                val baseDur = System.nanoTime() - baseStartNs
                passPerfBasePassTotalNs += baseDur
                if (baseDur > passPerfBasePassMaxNs) passPerfBasePassMaxNs = baseDur
                passPerfBasePassCount++
            }

            renderOverlaysStage(frame.tUs)

            val isTransition = frame.isTransition && frame.clipBIndex >= 0
            updateWaitingStateAfterDraw(frame, isTransition, isPaused, isPlayingMode)
        } else {
            // --- Slot B is Primary (stB / texBId) ---
            val clipBChanged = frameSourceB == null ||
                frameSourceB?.clip?.id != clipA.id ||
                frameSourceB?.clip?.path != clipA.path ||
                currentClipIndexB != frame.clipAIndex

            if (clipBChanged) {
                val legacyClipA = toLegacyClip(clipA)
                val activeFs = frameSourceB
                if (activeFs != null && activeFs.clip.path == clipA.path && activeFs.canReuse(legacyClipA)) {
                    // Reuse active decoder across split clips sharing the same media path
                    activeFs.clip = legacyClipA
                    if (activeFs.lastRenderedPtsUs >= 0L) {
                        latchedClipIdB = clipA.id
                    }
                    PreviewEventLog.log(PreviewEventType.FRAMESOURCE_REUSE, slot = 1, clipId = clipA.id, reason = "split_reuse")
                    currentClipIndexB = frame.clipAIndex
                    if (activeFs.prewarmStage >= 3) {
                        val currentPts = activeFs.lastDecodedPtsUs
                        val targetPts = frame.clipASourceUs
                        val effectiveTargetPts =
                            if (activeFs.isAtEndOfMedia)
                                minOf(targetPts, activeFs.lastAvailablePtsUs)
                            else targetPts
                        val fwdLimit = maxOf(600_000L, (400_000L * speedA).toLong())
                        val isContinuous = (currentPts != -1L) &&
                            (effectiveTargetPts >= currentPts - 100_000L && effectiveTargetPts <= currentPts + fwdLimit)
                        val shouldSeek = if (!isPaused && !isScrubbing) {
                            currentPts != -1L && (effectiveTargetPts < currentPts - 100_000L || effectiveTargetPts > currentPts + fwdLimit)
                        } else {
                            !isContinuous && (currentPts == -1L || kotlin.math.abs(effectiveTargetPts - currentPts) > 60_000L)
                        }
                        if (com.flowcut.app.BuildConfig.DEBUG) {
                            Log.w("SEEKTRACE", "DECIDE shouldSeek=$shouldSeek target=$targetPts eff=$effectiveTargetPts atEnd=${activeFs.isAtEndOfMedia}")
                        }
                        if (shouldSeek) {
                            pendingSurfaceFramesB.set(0)
                            val useFast = isScrubbing &&
                                activeFs.keyframeIntervalUs in 1..1_500_000L
                            activeFs.seekTo(effectiveTargetPts, fastKeyframeOnly = useFast)
                        }
                    }
                } else {
                    val oldPathB = frameSourceB?.clip?.path
                    frameSourceB?.release(synchronous = true)
                    latchedClipIdB = null
                    if (oldPathB != null && oldPathB != clipA.path) {
                        stB = recreateSurfaceTextureB()
                    } else {
                        pendingSurfaceFramesB.set(0)
                    }
                    frameSourceB = FrameSource(legacyClipA, stB).apply { slot = 1 }
                    ResourceTracker.logAliveCounts("slot_recreated_B")
                    currentClipIndexB = frame.clipAIndex
                }
            } else {
                currentClipIndexB = frame.clipAIndex
                if (frameSourceB == null || frameSourceB?.clip?.path != clipA.path) {
                    val oldPathB = frameSourceB?.clip?.path
                    frameSourceB?.release(synchronous = true)
                    latchedClipIdB = null
                    if (oldPathB != null && oldPathB != clipA.path) {
                        stB = recreateSurfaceTextureB()
                    } else {
                        pendingSurfaceFramesB.set(0)
                    }
                    frameSourceB = FrameSource(toLegacyClip(clipA), stB).apply { slot = 1 }
                    ResourceTracker.logAliveCounts("slot_recreated_B")
                } else {
                    syncLegacyClipDurationIfNeeded(frameSourceB, clipA)
                }
            }

            val fsWaitStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
            val fsB = frameSourceB
            if (fsB != null) {
                fsB.playbackSpeed = speedA
                prewarmGuard.syncSlotKey(1, clipA.id, clipA.path, frame.clipASourceUs)
                if (!prewarmGuard.isExhausted(1)) {
                    val retryNowMs = android.os.SystemClock.uptimeMillis()
                    if (fsB.prewarmStage < 2) {
                        val started = fsB.startCodecAndSeek(frame.clipASourceUs)
                        if (!isPlayingMode) {
                            if (prewarmGuard.onCodecStartAttempt(1, started, retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(1)) {
                                isWaitingForFrame = false
                            }
                        }
                    }
                    if (fsB.prewarmStage == 2) {
                        val reachedReady = fsB.stepPrewarmTo(
                            frame.clipASourceUs,
                            budgetNs = PreviewPrewarmGuard.PREWARM_STEP_BUDGET_NS
                        )
                        if (!isPlayingMode) {
                            if (prewarmGuard.onPrewarmStep(1, reachedReady || fsB.prewarmStage >= 3, retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(1)) {
                                isWaitingForFrame = false
                            }
                        }
                    } else if (fsB.prewarmStage >= 3) {
                        val rendered = try {
                            fsB.frameAt(frame.clipASourceUs, isScrubbing = isScrubbing, isPaused = isPaused, mode = effectiveMode)
                        } catch (e: Exception) {
                            PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.fsB", e)
                            false
                        }
                        if ((!rendered || isScrubbing) && !isPlayingMode && fsB.isCatchingUpFromSeek) {
                            if (prewarmGuard.onCatchUpStep(1, renderedFrame = rendered, nowMs = retryNowMs)) {
                                safeRequestRender()
                            } else if (prewarmGuard.isExhausted(1)) {
                                isWaitingForFrame = false
                            }
                        }
                    }
                } else {
                    isWaitingForFrame = false
                }
            }
            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                val fsWaitDur = System.nanoTime() - fsWaitStartNs
                framePerfDecoderWaitTotalNs += fsWaitDur
                if (fsWaitDur > framePerfDecoderWaitMaxNs) framePerfDecoderWaitMaxNs = fsWaitDur
                framePerfDecoderWaitCount++
                if (!framePerfLoggedPlaybackStart) {
                    framePerfLoggedPlaybackStart = true
                    logPlaybackStart(clipA, fsB)
                }
            }

            val waitMsB = if (isPlayingMode) 2L else 6L
            if ((fsB?.didReleaseOutputBuffer == true) && pendingSurfaceFramesB.get() == 0) {
                synchronized(frameLockB) {
                    if (pendingSurfaceFramesB.get() == 0) {
                        try {
                            frameLockB.wait(waitMsB)
                        } catch (_: InterruptedException) {}
                    }
                }
            }

            val pendingB = pendingSurfaceFramesB.getAndSet(0)
            if (pendingB > 0) {
                val updateStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                try {
                    var drained = 0
                    while (drained < pendingB) {
                        stB.updateTexImage()
                        drained++
                    }
                    stB.getTransformMatrix(rawMatB)
                    latchedClipIdB = clipA.id
                    isFirstFrameLatched = true
                    val stillSeekingExactB = !isPlayingMode && fsB != null && (
                        fsB.prewarmStage < 3 || fsB.isCatchingUpFromSeek
                    )
                    if (stillSeekingExactB) {
                        isWaitingForFrame = true
                        safeRequestRender()
                    } else {
                        isWaitingForFrame = false
                        prewarmGuard.onFrameLatched(1)
                    }
                    if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                        val ts = stB.timestamp
                        if (ts != lastSeenTexTimestampB) {
                            lastSeenTexTimestampB = ts
                            showedNewFrame = true
                            onNewFrameLatchedSlotB(ts)
                        }
                    }
                } catch (e: Exception) {
                    PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame.stB", e)
                }
                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                    val updateDur = System.nanoTime() - updateStartNs
                    framePerfUpdateTexTotalNs += updateDur
                    if (updateDur > framePerfUpdateTexMaxNs) framePerfUpdateTexMaxNs = updateDur
                    framePerfUpdateTexCount++
                }
            } else if (fsB?.didReleaseOutputBuffer == true && !isPlayingMode) {
                safeRequestRender()
            }
            val clipAnimB = getClipAnimation(clipA.id)
            val transformB = evaluateClipTransform(clipA.id, frame.clipAIndex, s, frame.tUs, animatedClipTransformB)
            applyClipCropToTexMatrix(rawMatB, matB, clipA.displayWidth, clipA.displayHeight, transformB, cropUvMat)
            calculateClipCrop(clipA.displayWidth, clipA.displayHeight, transformB, cropB)

            // Standby Slot A: Off-GL-thread background pre-warm of upcoming clip within 3.0s
            pollOrLaunchStandbyPrewarm(targetSlot = 0, s = s, clipA = clipA, frame = frame, isScrubbing = isScrubbing)
            stA = surfaceTextureA ?: stA

            computeFgNormMatrix(fgNormMatB, transformB, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
            computeBgNormMatrix(bgNormMat, transformB, clipA.displayWidth, clipA.displayHeight, this.canvasAspectRatio)
            Matrix.multiplyMM(bgMatB, 0, rawMatB, 0, bgNormMat, 0)
            val bgB = getClipBackground(clipA.id)
            var bgModeB = packBackground(bgB, bgParamsB)
            val videoAspectB = computeVideoAspect(clipA.displayWidth, clipA.displayHeight, transformB)
            val aScreen = if (canvasAspectRatio > 0f) canvasAspectRatio else (9f / 16f)
            if (shouldUseAutoBlurBackground(bgModeB, transformB, videoAspectB, aScreen)) {
                bgModeB = 2
                bgParamsB[0] = 0f
                bgParamsB[1] = 0f
                bgParamsB[2] = 0f
                bgParamsB[3] = if (bgB.blurLevel > 0.01f) bgB.blurLevel.coerceIn(0.01f, 1.0f) else 0.5f
            }
            val chromaB = getClipChromaKey(clipA.id)
            if (bgModeB != 0 && !chromaB.isEffectivelyActive && !clipAnimB.isActive && transformB.opacity >= 0.999f &&
                isForegroundCoveringCanvas(transformB, clipA.displayWidth, clipA.displayHeight, aScreen)
            ) {
                bgModeB = 0
            }

            val needsScissor = (bgModeB == 0) && !chromaB.isEffectivelyActive && !clipAnimB.isActive && transformB.opacity >= 0.999f &&
                computeScissorRect(viewportWidth, viewportHeight, transformB, clipA.displayWidth, clipA.displayHeight, scissorRect, aScreen)
            val baseStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) System.nanoTime() else 0L
            GlPassScope.runPass(
                passName = "BaseVideoPassSlotB",
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                enableBlend = false,
                enableScissor = needsScissor,
                scissorRect = if (needsScissor) scissorRect else null,
                stateCache = renderer.glStateCache
            ) {
                packAdjust(ClipColorAdjust.DEFAULT, adjA0, adjA1, adjA2)
                val adjustB = getClipColorAdjust(clipA.id)
                packAdjust(adjustB, adjB0, adjB1, adjB2)

                drawSpec.type = com.flowcut.app.model.TransitionType.NONE
                drawSpec.transitionType = 0
                drawSpec.easedP = 0.0f
                drawSpec.swapTextures = false
                drawSpec.matA = matA
                drawSpec.matB = matB
                drawSpec.cropA = cropA
                drawSpec.cropB = cropB
                drawSpec.opacityA = 0.0f
                drawSpec.opacityB = transformB.opacity
                drawSpec.adjA0 = adjA0
                drawSpec.adjA1 = adjA1
                drawSpec.adjA2 = adjA2
                drawSpec.adjB0 = adjB0
                drawSpec.adjB1 = adjB1
                drawSpec.adjB2 = adjB2
                drawSpec.texelSize = texelSize
                drawSpec.fgNormMatA = null
                drawSpec.fgNormMatB = fgNormMatB
                drawSpec.bgMatA = null
                drawSpec.bgMatB = bgMatB
                drawSpec.bgModeA = 0
                drawSpec.bgModeB = bgModeB
                drawSpec.bgParamsA = null
                drawSpec.bgParamsB = bgParamsB
                drawSpec.chromaEnabledA = false
                drawSpec.chromaColorArgbA = ClipChromaKey.DEFAULT_KEY_COLOR_ARGB
                drawSpec.chromaThresholdA = 0.0f
                drawSpec.chromaBlendA = 0.0f
                drawSpec.chromaEnabledB = chromaB.enabled
                drawSpec.chromaColorArgbB = chromaB.colorArgb
                drawSpec.chromaThresholdB = chromaB.threshold
                drawSpec.chromaBlendB = chromaB.shadow
                drawSpec.aspectRatio = if (canvasAspectRatio > 0f) canvasAspectRatio else if (viewportHeight > 0) viewportWidth.toFloat() / viewportHeight.toFloat() else (9.0f / 16.0f)
                lastActiveVideoTexId = renderer.textureIdB()
                Matrix.multiplyMM(lastActiveVideoMat, 0, matB, 0, fgNormMatB, 0)
                lastActiveCrop[0] = cropB[0]
                lastActiveCrop[1] = cropB[1]

                resolveFilterAndEffect(clipA, frame.tUs)
                consumePendingColorSampleIfNeeded(frame.tUs, restoreScissor = needsScissor, restoreScissorRect = scissorRect)
                val drawCpuStartNs = if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) System.nanoTime() else 0L
                PreviewEventLog.onVideoDrawn()
                renderer.draw(drawSpec)
                if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && playhead.mode == PlayMode.PLAYING) {
                    val drawCpuDur = System.nanoTime() - drawCpuStartNs
                    framePerfDrawCpuTotalNs += drawCpuDur
                    if (drawCpuDur > framePerfDrawCpuMaxNs) framePerfDrawCpuMaxNs = drawCpuDur
                    framePerfDrawCpuCount++
                }
            }

            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                val baseDur = System.nanoTime() - baseStartNs
                passPerfBasePassTotalNs += baseDur
                if (baseDur > passPerfBasePassMaxNs) passPerfBasePassMaxNs = baseDur
                passPerfBasePassCount++
            }

            renderOverlaysStage(frame.tUs)

            val isTransition = frame.isTransition && frame.clipBIndex >= 0
            updateWaitingStateAfterDraw(frame, isTransition, isPaused, isPlayingMode)
        }
        } catch (e: Throwable) {
            PreviewEventLog.logSwallowedException("PreviewRenderer.onDrawFrame", e)
            PreviewEventLog.onBlackoutClearBranch("exception_caught_onDrawFrame", e.javaClass.simpleName)
            throw e
        } finally {
            glDrawInFlight.set(false)
            PreviewWatchdog.onDrawFrameEnd()
            val finalWaiting = isWaitingForFrame
            val activelyCatchingUp =
                (frameSourceA?.isCatchingUpFromSeek == true && !prewarmGuard.isExhausted(0)) ||
                (frameSourceB?.isCatchingUpFromSeek == true && !prewarmGuard.isExhausted(1))
            val finalEffectiveMode = resolveEffectivePlayMode()
            if (finalEffectiveMode != PlayMode.PLAYING && !prewarmGuard.isExhausted(primarySlot)) {
                if (wasWaitingInitial && !finalWaiting) {
                    safeRequestRender()
                } else if (finalWaiting && (finalEffectiveMode != PlayMode.PAUSED || activelyCatchingUp)) {
                    safeRequestRender()
                }
            }

            val drawEndNs = System.nanoTime()
            val isPlayingNow = playhead.mode == PlayMode.PLAYING
            if (didDrawFrame) {
                val isOverBudget = frameBudgetTracker.recordFrame(
                    drawDurationNs = drawEndNs - startNs,
                    frameStartNs = startNs,
                    isPlaying = isPlayingNow
                )
                renderedFrames++
                if (isOverBudget) lateFrames++
            } else if (!isPlayingNow) {
                frameBudgetTracker.onPlaybackPaused()
            }

            if (com.flowcut.app.BuildConfig.PERF_TELEMETRY) {
                val nowNs = drawEndNs
                val isPlaying = isPlayingNow
                if (isPlaying) {
                    val wholeDurNs = nowNs - startNs
                    framePerfWholeDrawTotalNs += wholeDurNs
                    if (wholeDurNs > framePerfWholeDrawMaxNs) framePerfWholeDrawMaxNs = wholeDurNs
                    framePerfWholeDrawCount++

                    if (showedNewFrame) {
                        framePerfNewFramesCount++
                    } else {
                        framePerfRepeatedFramesCount++
                    }

                    if (lastFramePerfLogNs == 0L) {
                        lastFramePerfLogNs = nowNs
                    } else if (nowNs - lastFramePerfLogNs >= 2_000_000_000L) {
                        val wholeAvgMs = if (framePerfWholeDrawCount > 0L) (framePerfWholeDrawTotalNs.toDouble() / framePerfWholeDrawCount) / 1_000_000.0 else 0.0
                        val wholeMaxMs = framePerfWholeDrawMaxNs / 1_000_000.0
                        val decAvgMs = if (framePerfDecoderWaitCount > 0L) (framePerfDecoderWaitTotalNs.toDouble() / framePerfDecoderWaitCount) / 1_000_000.0 else 0.0
                        val decMaxMs = framePerfDecoderWaitMaxNs / 1_000_000.0
                        val texAvgMs = if (framePerfUpdateTexCount > 0L) (framePerfUpdateTexTotalNs.toDouble() / framePerfUpdateTexCount) / 1_000_000.0 else 0.0
                        val texMaxMs = framePerfUpdateTexMaxNs / 1_000_000.0
                        val drawAvgMs = if (framePerfDrawCpuCount > 0L) (framePerfDrawCpuTotalNs.toDouble() / framePerfDrawCpuCount) / 1_000_000.0 else 0.0
                        val drawMaxMs = framePerfDrawCpuMaxNs / 1_000_000.0
                        val intervalAvgMs = if (framePerfIntervalCount > 0L) (framePerfIntervalTotalNs.toDouble() / framePerfIntervalCount) / 1_000_000.0 else 0.0
                        val intervalMaxMs = framePerfIntervalMaxNs / 1_000_000.0

                        // Definition: "new" frame count represents onDrawFrame calls that latched a new SurfaceTexture frame
                        // (detected by SurfaceTexture.timestamp change after updateTexImage), whereas "repeated" draws re-rendered the previous frame.
                        val activeFs = if (primarySlot == 0) frameSourceA else frameSourceB
                        val clipFps = activeFs?.clip?.frameRate ?: (holder.current.project.clips.firstOrNull()?.frameRate ?: 30)
                        val approxDisplayHz = if (intervalAvgMs > 5.0) 1000.0 / intervalAvgMs else 60.0
                        val expectedNew = ((clipFps / approxDisplayHz) * framePerfWholeDrawCount).toLong().coerceIn(0L, framePerfWholeDrawCount)

                        framePerfSb.setLength(0)
                        framePerfSb.append("draws=").append(framePerfWholeDrawCount)
                            .append(" (new=").append(framePerfNewFramesCount)
                            .append(", repeated=").append(framePerfRepeatedFramesCount)
                            .append(", expectedNew=").append(expectedNew)
                            .append(") | whole: avg=").append(String.format(java.util.Locale.US, "%.2f", wholeAvgMs)).append("ms max=").append(String.format(java.util.Locale.US, "%.2f", wholeMaxMs)).append("ms")
                            .append(" | decWait: avg=").append(String.format(java.util.Locale.US, "%.2f", decAvgMs)).append("ms max=").append(String.format(java.util.Locale.US, "%.2f", decMaxMs)).append("ms")
                            .append(" | texUpdate: avg=").append(String.format(java.util.Locale.US, "%.2f", texAvgMs)).append("ms max=").append(String.format(java.util.Locale.US, "%.2f", texMaxMs)).append("ms")
                            .append(" | drawCpu: avg=").append(String.format(java.util.Locale.US, "%.2f", drawAvgMs)).append("ms max=").append(String.format(java.util.Locale.US, "%.2f", drawMaxMs)).append("ms")
                            .append(" | interval: avg=").append(String.format(java.util.Locale.US, "%.2f", intervalAvgMs)).append("ms max=").append(String.format(java.util.Locale.US, "%.2f", intervalMaxMs)).append("ms")
                            .append(" (>20ms=").append(framePerfIntervalGt20ms)
                            .append(", >33ms=").append(framePerfIntervalGt33ms).append(")")

                        try {
                            android.util.Log.d("FramePerf", framePerfSb.toString())
                        } catch (_: Throwable) {
                            println("[FramePerf] $framePerfSb")
                        }

                        framePerfDecoderWaitTotalNs = 0L
                        framePerfDecoderWaitMaxNs = 0L
                        framePerfDecoderWaitCount = 0L
                        framePerfUpdateTexTotalNs = 0L
                        framePerfUpdateTexMaxNs = 0L
                        framePerfUpdateTexCount = 0L
                        framePerfDrawCpuTotalNs = 0L
                        framePerfDrawCpuMaxNs = 0L
                        framePerfDrawCpuCount = 0L
                        framePerfWholeDrawTotalNs = 0L
                        framePerfWholeDrawMaxNs = 0L
                        framePerfWholeDrawCount = 0L
                        framePerfIntervalTotalNs = 0L
                        framePerfIntervalMaxNs = 0L
                        framePerfIntervalCount = 0L
                        framePerfIntervalGt20ms = 0L
                        framePerfIntervalGt33ms = 0L
                        framePerfNewFramesCount = 0L
                        framePerfRepeatedFramesCount = 0L
                        lastFramePerfLogNs = nowNs
                    }
                } else {
                    lastFramePerfLogNs = 0L
                    framePerfLastFrameStartNs = 0L
                    framePerfLoggedPlaybackStart = false
                }

                // PassPerf "late" counter definition (Rule R10 / Step A.4):
                // Note: The existing `passPerfFramesLate` below is defined as DRAW EXECUTION DURATION
                // of onDrawFrame() exceeding 16.666 ms (durationUs > 16_666L), measuring CPU/GPU submission
                // time of a single frame. It does NOT measure pacing/cadence (intervals between frame starts).
                // Cadence intervals are measured above in FramePerf (>20ms and >33ms).
                val durationUs = (nowNs - startNs) / 1000L
                passPerfFramesDrawn++
                if (durationUs > 16_666L) {
                    passPerfFramesLate++
                }
                if (lastPassPerfLogNs == 0L) {
                    lastPassPerfLogNs = nowNs
                } else if (nowNs - lastPassPerfLogNs >= 2_000_000_000L) {
                    passPerfSb.setLength(0)
                    val baseAvgMs = if (passPerfBasePassCount > 0L) (passPerfBasePassTotalNs.toDouble() / passPerfBasePassCount) / 1_000_000.0 else 0.0
                    val baseMaxMs = passPerfBasePassMaxNs / 1_000_000.0
                    passPerfSb.append("frames=").append(passPerfFramesDrawn)
                        .append(", late=").append(passPerfFramesLate)
                        .append(", base: avg=").append(String.format(java.util.Locale.US, "%.2f", baseAvgMs)).append("ms max=").append(String.format(java.util.Locale.US, "%.2f", baseMaxMs)).append("ms")
                    overlayStagePass.appendDebugTimings(passPerfSb)
                    try {
                        android.util.Log.d("PassPerf", passPerfSb.toString())
                    } catch (_: Throwable) {
                        println("[PassPerf] $passPerfSb")
                    }
                    passPerfFramesDrawn = 0L
                    passPerfFramesLate = 0L
                    passPerfBasePassTotalNs = 0L
                    passPerfBasePassMaxNs = 0L
                    passPerfBasePassCount = 0L
                    overlayStagePass.resetWindowTimings()
                    lastPassPerfLogNs = nowNs
                }
                PacePerfTracker.maybeLog(nowNs, context, glSurfaceView?.display, playhead.mode)
            }
        }
    }

    private fun evaluateClipTransform(
        clipId: String?,
        clipIndex: Int,
        snapshot: TimelineSnapshot,
        timelineUs: Long,
        outScratch: ClipTransform
    ): ClipTransform {
        val base = getClipTransform(clipId)
        val anim = getClipAnimation(clipId)
        if (!anim.isActive) return base
        val startUs = if (clipIndex in 0 until snapshot.main.n) msToUs(snapshot.main.startMs[clipIndex]) else 0L
        val endUs = if (clipIndex in 0 until snapshot.main.n) msToUs(snapshot.main.endMs[clipIndex]) else startUs
        val durUs = (endUs - startUs).coerceAtLeast(1L)
        val localUs = (timelineUs - startUs).coerceIn(0L, durUs)
        return LayerAnimationEvaluator.applyClipAnimation(
            base = base,
            anim = anim,
            localUs = localUs,
            clipDurationUs = durUs,
            outTransform = outScratch
        )
    }

    private fun preparePipsBeforeBasePass(tUs: Long) {
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        val plan = currentLayerPlan
        if (plan.items.isEmpty()) return
        val totalUs = msToUs(holder.current.totalMs)
        val planResolveUs = if (totalUs > 0L && tUs >= totalUs) (totalUs - 1L).coerceAtLeast(0L) else tUs
        plan.resolveAt(planResolveUs, activeLayerSet)
        overlayTextureCache.prepareFrameBeforeBasePass(
            timelineUs = tUs,
            plan = plan,
            activeLayerSet = activeLayerSet,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight
        )
    }

    internal fun resolveFilterAndEffect(clip: com.flowcut.app.core.model.Clip?, tUs: Long) {
        // Snapshot plan once per frame so Base Pass + OverlayStagePass evaluate the exact same plan and reuse activeLayerSet (Rule R10 / P5)
        val plan = currentLayerPlan
        // CompiledLayerPlan segments are half-open [startUs, endUs). Clamp exact end-of-timeline tUs
        // identically to MainIndex so overlays ending at totalUs stay visible at the final timestamp.
        val totalUs = msToUs(holder.current.totalMs)
        val planResolveUs = if (totalUs > 0L && tUs >= totalUs) (totalUs - 1L).coerceAtLeast(0L) else tUs
        resolveFilterAndEffectInto(
            clip = clip,
            liveOverride = if (clip?.id != null && liveFilterOverrides.isNotEmpty()) liveFilterOverrides[clip.id] else null,
            plan = plan,
            tUs = planResolveUs,
            activeLayerSet = activeLayerSet,
            out = resolvedFilterOut
        )
        lastResolvedLayerPlan = plan
        lastResolvedLayerPlanTimeUs = tUs
        drawSpec.filterPresetId = resolvedFilterOut.filterPresetId
        drawSpec.filterIntensity = resolvedFilterOut.filterIntensity
        drawSpec.effectPresetId = resolvedFilterOut.effectPresetId
        drawSpec.effectIntensity = resolvedFilterOut.effectIntensity
        drawSpec.timeSec = (tUs.toDouble() / 1_000_000.0).toFloat()
    }

    private fun renderOverlaysStage(tUs: Long) {
        val vTex = if (lastActiveVideoTexId > 0) lastActiveVideoTexId else renderer.textureIdA()
        baseFrameInfo.update(vTex, lastActiveVideoMat, lastActiveCrop)
        passCtx.tUs = tUs
        passCtx.snapshot = holder.current
        passCtx.activeSet = activeSet
        passCtx.outputWidth = viewportWidth
        passCtx.outputHeight = viewportHeight
        passRegistry.drawAll(passCtx)
    }



    private fun releaseDecoders(synchronous: Boolean = false) {
        cancelStandbyPrepOnGlThread(recreateSurfaceIfInFlight = false)
        standbyFailedClipId = null
        isFirstFrameLatched = false
        lastPausedTargetUs = -1L
        pausedCatchUpAttempts = 0
        pendingSurfaceFramesA.set(0)
        pendingSurfaceFramesB.set(0)
        frameSourceA?.release(synchronous = synchronous)
        frameSourceA = null
        currentClipIndexA = -1
        latchedClipIdA = null

        frameSourceB?.release(synchronous = synchronous)
        frameSourceB = null
        currentClipIndexB = -1
        latchedClipIdB = null

        primarySlot = 0
        standbySlotReadyForClipId = null
        standbyPreparedPath = null
        standbyPreparedInUs = -1L
        lastTransitionIncomingSlot = -1
        lastTransitionIncomingClipIndex = -1
        lastRenderedTransitionJunction = -1
        smoothedTransitionP = 0f
        if (context != null) {
            Matrix.setIdentityM(rawMatA, 0)
            Matrix.setIdentityM(rawMatB, 0)
        }
        ResourceTracker.logAliveCounts("releaseDecoders")
    }

    fun invalidateDecoders() {
        clearTrimPreview()
        forceAccurateSeekPending = false
        isWaitingForFrame = false
        val gl = glSurfaceView
        if (gl != null) {
            gl.queueEvent {
                releaseDecoders(synchronous = true)
                recreateSurfaceTextures(regenerateGlTextures = true)
                glSurfaceView?.requestRender()
                onRenderRequested?.invoke()
            }
        } else {
            releaseDecoders(synchronous = true)
            if (surfaceTextureA != null || surfaceTextureB != null) {
                recreateSurfaceTextures(regenerateGlTextures = false)
            }
            glSurfaceView?.requestRender()
            onRenderRequested?.invoke()
        }
    }

    fun suspendForExport() {
        isSuspendedForExport = true
        val gl = glSurfaceView
        if (gl != null) {
            gl.queueEvent {
                releaseDecoders(synchronous = true)
            }
        } else {
            releaseDecoders(synchronous = true)
        }
    }

    fun resumeFromExport() {
        isSuspendedForExport = false
        prewarmGuard.resetAll()
        lastPausedTargetUs = -1L
        forceAccurateSeekPending = true
        onRenderRequested?.invoke()
        glSurfaceView?.requestRender()
    }

    /**
     * Halts all background decoding, prefetching, PIP retrievers, and watchdog activity when the
     * app moves to Recent Apps / background, preserving [hasEverLatchedPreviewFrame] so resume
     * restores the exact last frame without flashing Clip 0.
     */
    fun suspendForLifecycle() {
        isSuspendedForLifecycle = true
        isWaitingForFrame = false
        stopPrefetch()
        PreviewWatchdog.stop()
        val gl = glSurfaceView
        if (gl != null) {
            try {
                gl.queueEvent {
                    releaseDecoders(synchronous = true)
                    try { overlayTextureCache.suspendVideoDecoders() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
                releaseDecoders(synchronous = true)
                try { overlayTextureCache.suspendVideoDecoders() } catch (_: Throwable) {}
            }
        } else {
            releaseDecoders(synchronous = true)
            try { overlayTextureCache.suspendVideoDecoders() } catch (_: Throwable) {}
        }
    }

    /**
     * Resumes preview rendering cleanly from background and forces an exact-frame decode at
     * the restored playhead position instead of stopping on an earlier keyframe.
     */
    fun resumeFromLifecycle() {
        isSuspendedForLifecycle = false
        prewarmGuard.resetAll()
        lastPausedTargetUs = -1L
        pausedCatchUpAttempts = 0
        forceAccurateSeekPending = true
        isWaitingForFrame = true
        PreviewWatchdog.start(this)
        safeRequestRender()
    }

    fun release() {
        isReleased = true
        hasEverLatchedPreviewFrame = false
        if (activeInstance === this) {
            activeInstance = null
        }
        onRenderRequested = null
        clearTrimPreview()
        stopPrefetch()
        releaseDecoders(synchronous = true)
        try {
            standbyPrepExecutor.shutdownNow()
        } catch (_: Throwable) {}
        try {
            stCallbackThread?.quitSafely()
        } catch (_: Throwable) {}
        surfaceTextureA?.setOnFrameAvailableListener(null)
        surfaceTextureA?.release()
        ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE_TEXTURE, "stA")
        surfaceTextureA = null
        surfaceTextureB?.setOnFrameAvailableListener(null)
        surfaceTextureB?.release()
        ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE_TEXTURE, "stB")
        surfaceTextureB = null
        pendingSurfaceFramesA.set(0)
        pendingSurfaceFramesB.set(0)
        PreviewWatchdog.stop()
        val gl = glSurfaceView
        if (gl != null) {
            try {
                gl.queueEvent {
                    try { overlayTextureCache.clear() } catch (_: Throwable) {}
                    try { renderer.release() } catch (_: Throwable) {}
                    try { passRegistry.onGlDestroyed() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
        try {
            overlayTextureCache.release()
        } catch (_: Throwable) {}
        try {
            renderer.release()
        } catch (_: Throwable) {}
        for (c in contributors) {
            try {
                c.release()
            } catch (_: Throwable) {}
        }
        try {
            passRegistry.onGlDestroyed()
        } catch (_: Throwable) {}
    }

    fun registerPass(pass: RenderPass) {
        passRegistry.register(pass)
    }

    fun unregisterPass(passId: String) {
        passRegistry.unregister(passId)
    }

    fun registerLayerRenderer(r: LayerRenderer) {
        overlayStagePass.registerLayerRenderer(r)
    }

    fun unregisterLayerRenderer(id: String) {
        overlayStagePass.unregisterLayerRenderer(id)
    }

    companion object {
        @Volatile
        var activeInstance: PreviewRenderer? = null

        fun releaseActiveDecoders() {
            activeInstance?.suspendForExport()
        }

        fun resumeActiveDecoders() {
            activeInstance?.resumeFromExport()
        }

        fun activeLateFrames(): Long = activeInstance?.lateFrames ?: 0L
        fun activeRenderedFrames(): Long = activeInstance?.renderedFrames ?: 0L
        fun activeFrameBudgetTracker(): RenderFrameBudgetTracker? = activeInstance?.frameBudgetTracker

        val canvasAspectRatio: Float get() = RenderStateStore.canvasAspectRatio

        var currentAspectRatioMode: AspectRatioMode
            get() = RenderStateStore.currentAspectRatioMode
            set(value) { RenderStateStore.currentAspectRatioMode = value }

        fun resolveEffectiveAspect(mode: AspectRatioMode, firstClip: Any? = null): Float =
            RenderStateStore.resolveEffectiveAspect(mode, firstClip)

        fun setAspectRatioMode(mode: AspectRatioMode, firstClip: Any? = null) =
            RenderStateStore.setAspectRatioMode(mode, firstClip)

        fun setCanvasAspectRatio(aspect: Float) =
            RenderStateStore.setCanvasAspectRatio(aspect)

        var currentLayerPlan: CompiledLayerPlan
            get() = RenderStateStore.currentLayerPlan
            set(value) { RenderStateStore.currentLayerPlan = value }

        fun setLayerPlan(plan: CompiledLayerPlan) =
            RenderStateStore.setLayerPlan(plan)

        fun setOverlayTextureId(itemId: String, texId: Int) =
            RenderStateStore.setOverlayTextureId(itemId, texId)

        fun getOverlayTextureId(itemId: String): Int =
            RenderStateStore.getOverlayTextureId(itemId)

        fun clearOverlayTextures() =
            RenderStateStore.clearOverlayTextures()

        val clipTransforms: ConcurrentHashMap<String, ClipTransform>
            get() = RenderStateStore.clipTransforms
        val clipColorAdjusts: ConcurrentHashMap<String, ClipColorAdjust>
            get() = RenderStateStore.clipColorAdjusts
        val clipBackgrounds: ConcurrentHashMap<String, ClipBackground>
            get() = RenderStateStore.clipBackgrounds

        fun getClipOpacity(clipId: String?): Float {
            if (clipId == null) return 1.0f
            return getClipTransform(clipId).opacity
        }

        fun setClipOpacity(clipId: String, opacity: Float) {
            val t = getClipTransform(clipId)
            setClipTransform(clipId, t.copy(opacity = opacity.coerceIn(0f, 1f)))
        }

        fun getClipTransform(clipId: String?): ClipTransform =
            RenderStateStore.getClipTransform(clipId)

        fun setClipTransform(clipId: String, transform: ClipTransform) =
            RenderStateStore.setClipTransform(clipId, transform)

        fun syncTransforms(transforms: Map<String, ClipTransform>) =
            RenderStateStore.syncTransforms(transforms)

        fun getClipColorAdjust(clipId: String?): ClipColorAdjust =
            RenderStateStore.getClipColorAdjust(clipId)

        fun setClipColorAdjust(clipId: String, adjust: ClipColorAdjust) =
            RenderStateStore.setClipColorAdjust(clipId, adjust)

        fun syncColorAdjusts(adjusts: Map<String, ClipColorAdjust>) =
            RenderStateStore.syncColorAdjusts(adjusts)

        fun getClipBackground(clipId: String?): ClipBackground =
            RenderStateStore.getClipBackground(clipId)

        fun setClipBackground(clipId: String, bg: ClipBackground) =
            RenderStateStore.setClipBackground(clipId, bg)

        fun syncBackgrounds(bgs: Map<String, ClipBackground>) =
            RenderStateStore.syncBackgrounds(bgs)

        val clipChromaKeys: ConcurrentHashMap<String, ClipChromaKey>
            get() = RenderStateStore.clipChromaKeys

        fun getClipChromaKey(clipId: String?): ClipChromaKey =
            RenderStateStore.getClipChromaKey(clipId)

        fun setClipChromaKey(clipId: String, chroma: ClipChromaKey) =
            RenderStateStore.setClipChromaKey(clipId, chroma)

        fun syncChromaKeys(chromaKeys: Map<String, ClipChromaKey>) =
            RenderStateStore.syncChromaKeys(chromaKeys)

        val clipAnimations: ConcurrentHashMap<String, ClipAnimation>
            get() = RenderStateStore.clipAnimations

        fun getClipAnimation(clipId: String?): ClipAnimation =
            RenderStateStore.getClipAnimation(clipId)

        fun setClipAnimation(clipId: String, anim: ClipAnimation) =
            RenderStateStore.setClipAnimation(clipId, anim)

        fun syncAnimations(animations: Map<String, ClipAnimation>) =
            RenderStateStore.syncAnimations(animations)

        val liveFilterOverrides: ConcurrentHashMap<String, ClipFilterState>
            get() = RenderStateStore.liveFilterOverrides

        fun setLiveFilterOverride(clipId: String, filter: ClipFilterState) =
            RenderStateStore.setLiveFilterOverride(clipId, filter)

        fun clearLiveFilterOverride(clipId: String? = null) =
            RenderStateStore.clearLiveFilterOverride(clipId)

        fun getClipFilterState(clipId: String?): ClipFilterState {
            if (clipId == null) return ClipFilterState.DEFAULT
            return liveFilterOverrides[clipId]
                ?: activeInstance?.holder?.current?.project?.clips?.find { it.id == clipId }?.renderParams?.filter
                ?: ClipFilterState.DEFAULT
        }

        fun setClipFilter(clipId: String, presetId: Int, intensity: Float) {
            val existing = getClipFilterState(clipId)
            liveFilterOverrides[clipId] = existing.copy(filterPresetId = presetId, filterIntensity = intensity)
        }

        fun setClipEffect(clipId: String, presetId: Int, intensity: Float) {
            val existing = getClipFilterState(clipId)
            liveFilterOverrides[clipId] = existing.copy(effectPresetId = presetId, effectIntensity = intensity)
        }

        class MutableFilterEffectOut {
            var filterPresetId: Int = 0
            var filterIntensity: Float = 1.0f
            var effectPresetId: Int = 0
            var effectIntensity: Float = 1.0f
        }

        fun resolveFilterAndEffectInto(
            clip: com.flowcut.app.core.model.Clip?,
            liveOverride: ClipFilterState? = null,
            plan: CompiledLayerPlan? = null,
            tUs: Long = 0L,
            activeLayerSet: ActiveLayerSet? = null,
            out: MutableFilterEffectOut
        ) {
            val clipId = clip?.id
            val st = liveOverride
                ?: (if (clipId != null && liveFilterOverrides.isNotEmpty()) liveFilterOverrides[clipId] else null)
                ?: clip?.renderParams?.filter
                ?: com.flowcut.app.core.model.ClipFilterParams.DEFAULT
            var filterId = st.filterPresetId
            var filterInt = st.filterIntensity
            var effectId = st.effectPresetId
            var effectInt = st.effectIntensity

            if (plan != null && plan.segments.isNotEmpty() && activeLayerSet != null) {
                val found = plan.resolveAt(tUs, activeLayerSet)
                if (found && activeLayerSet.filterCount > 0) {
                    val safeFilterCount = activeLayerSet.filterCount.coerceAtMost(activeLayerSet.activeFilterIndices.size)
                    for (f in 0 until safeFilterCount) {
                        val idx = activeLayerSet.activeFilterIndices[f]
                        val item = plan.items.getOrNull(idx) ?: continue
                        if (item.type == LayerType.FILTER) {
                            filterId = item.filterPresetId
                            val baseInt = if (item.filterPresetId == 0) 0f else item.filterIntensity
                            val mult = if (item.animInType > 0 || item.animOutType > 0 || item.animLoopType > 0) {
                                LayerAnimationEvaluator.evaluateFilterEffectIntensityMultiplier(
                                    inType = item.animInType,
                                    inDurationUs = item.animInDurationUs,
                                    outType = item.animOutType,
                                    outDurationUs = item.animOutDurationUs,
                                    loopType = item.animLoopType,
                                    loopDurationUs = item.animLoopDurationUs,
                                    localUs = (tUs - item.startUs).coerceIn(0L, item.durationUs),
                                    layerDurationUs = item.durationUs
                                )
                            } else 1.0f
                            filterInt = baseInt * mult
                        }
                        if (item.type == LayerType.EFFECT) {
                            effectId = item.effectPresetId
                            val baseInt = if (item.effectPresetId == 0) 0f else item.effectIntensity
                            val mult = if (item.animInType > 0 || item.animOutType > 0 || item.animLoopType > 0) {
                                LayerAnimationEvaluator.evaluateFilterEffectIntensityMultiplier(
                                    inType = item.animInType,
                                    inDurationUs = item.animInDurationUs,
                                    outType = item.animOutType,
                                    outDurationUs = item.animOutDurationUs,
                                    loopType = item.animLoopType,
                                    loopDurationUs = item.animLoopDurationUs,
                                    localUs = (tUs - item.startUs).coerceIn(0L, item.durationUs),
                                    layerDurationUs = item.durationUs
                                )
                            } else 1.0f
                            effectInt = baseInt * mult
                        }
                    }
                }
            } else if (activeLayerSet != null) {
                activeLayerSet.reset()
            }
            out.filterPresetId = filterId
            out.filterIntensity = filterInt
            out.effectPresetId = effectId
            out.effectIntensity = effectInt
        }

        fun resolveFilterAndEffectState(
            clip: com.flowcut.app.core.model.Clip?,
            liveOverride: ClipFilterState? = null,
            plan: CompiledLayerPlan? = null,
            tUs: Long = 0L,
            activeLayerSet: ActiveLayerSet? = null
        ): ClipFilterState {
            val out = MutableFilterEffectOut()
            resolveFilterAndEffectInto(
                clip = clip,
                liveOverride = liveOverride,
                plan = plan,
                tUs = tUs,
                activeLayerSet = activeLayerSet,
                out = out
            )
            return com.flowcut.app.core.model.ClipFilterParams(
                filterPresetId = out.filterPresetId,
                filterIntensity = out.filterIntensity,
                effectPresetId = out.effectPresetId,
                effectIntensity = out.effectIntensity
            )
        }

        val junctionTransitionTypes: ConcurrentHashMap<Int, Int>
            get() = RenderStateStore.junctionTransitionTypes

        fun resetAll() = RenderStateStore.resetAll()

        fun getJunctionTransitionType(junctionIndex: Int): Int =
            RenderStateStore.getJunctionTransitionType(junctionIndex)

        fun setJunctionTransitionType(junctionIndex: Int, type: Int) =
            RenderStateStore.setJunctionTransitionType(junctionIndex, type)

        fun syncJunctionTransitions(types: Map<Int, Int>) =
            RenderStateStore.syncJunctionTransitions(types)

        fun packBackground(bg: ClipBackground, outParams: FloatArray): Int {
            if (bg.gradientIndex in 0..5) {
                outParams[0] = bg.gradientIndex.toFloat()
                outParams[1] = 0f
                outParams[2] = 0f
                outParams[3] = 0f
                return 3
            }
            when (bg.type) {
                BackgroundType.NONE -> {
                    outParams[0] = 0f
                    outParams[1] = 0f
                    outParams[2] = 0f
                    outParams[3] = 0f
                    return 0
                }
                BackgroundType.COLOR -> {
                    val r = ((bg.colorArgb ushr 16) and 0xFF) / 255f
                    val g = ((bg.colorArgb ushr 8) and 0xFF) / 255f
                    val b = (bg.colorArgb and 0xFF) / 255f
                    val a = ((bg.colorArgb ushr 24) and 0xFF) / 255f
                    outParams[0] = r
                    outParams[1] = g
                    outParams[2] = b
                    outParams[3] = a
                    return 1
                }
                BackgroundType.BLUR -> {
                    outParams[0] = 0f
                    outParams[1] = 0f
                    outParams[2] = 0f
                    outParams[3] = bg.blurLevel.coerceIn(0.01f, 1.0f)
                    return 2
                }
            }
        }

        /**
         * Checks whether the foreground clip completely covers the 9:16 viewport with zero exposed background bars:
         * Specifically when rotationDeg % 180f == 0f (or 90°/270° aligned) and the transformed clip's
         * normalized half-extents (hw, hh) satisfy panX - hw <= -0.5f && panX + hw >= 0.5f && panY - hh <= -0.5f && panY + hh >= 0.5f.
         */
        fun resolveTargetCropAspect(mode: AspectRatioMode): Float = when {
            mode == AspectRatioMode.ORIGINAL -> 0f
            mode.aspect > 0f -> mode.aspect
            mode.ratioWidth > 0 && mode.ratioHeight > 0 -> mode.ratioWidth.toFloat() / mode.ratioHeight.toFloat()
            else -> 0f
        }

        /**
         * Computes the centered normalized crop window (cropW, cropH) within the source video frame
         * for [mode], keeping source dimensions intact and avoiding distortion.
         */
        fun computeCenteredCropUvFraction(
            displayWidth: Int,
            displayHeight: Int,
            mode: AspectRatioMode,
            outWh: FloatArray
        ) {
            if (mode == AspectRatioMode.ORIGINAL) {
                outWh[0] = 1.0f
                outWh[1] = 1.0f
                return
            }
            val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
            val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
            val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
            val targetAspect = resolveTargetCropAspect(mode)
            if (targetAspect <= 0f) {
                outWh[0] = 1.0f
                outWh[1] = 1.0f
                return
            }
            if (srcAspect > targetAspect) {
                outWh[0] = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
                outWh[1] = 1.0f
            } else {
                outWh[0] = 1.0f
                outWh[1] = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
            }
        }

        /**
         * Composes [rawMat] (SurfaceTexture display->OES matrix) with a centered UV crop sub-rect
         * for [transform.cropAspectMode] into [outMat] with zero allocations.
         */
        fun applyClipCropToTexMatrix(
            rawMat: FloatArray,
            outMat: FloatArray,
            displayWidth: Int,
            displayHeight: Int,
            transform: ClipTransform,
            scratchCropMat: FloatArray
        ) {
            if (transform.customCropEnabled) {
                val left = transform.cropLeft.coerceIn(0f, 0.9f)
                val top = transform.cropTop.coerceIn(0f, 0.9f)
                val right = transform.cropRight.coerceIn(left + 0.1f, 1f)
                val bottom = transform.cropBottom.coerceIn(top + 0.1f, 1f)
                val cw = (right - left).coerceIn(0.05f, 1.0f)
                val ch = (bottom - top).coerceIn(0.05f, 1.0f)
                if (kotlin.math.abs(cw - 1.0f) < 0.0001f && kotlin.math.abs(ch - 1.0f) < 0.0001f) {
                    System.arraycopy(rawMat, 0, outMat, 0, 16)
                    return
                }
                for (i in 0 until 16) scratchCropMat[i] = 0f
                scratchCropMat[0] = cw
                scratchCropMat[5] = ch
                scratchCropMat[10] = 1.0f
                // GL display UV has y=0 at bottom and y=1 at top while cropTop/cropBottom are top-down.
                scratchCropMat[12] = left
                scratchCropMat[13] = 1.0f - bottom
                scratchCropMat[15] = 1.0f
                Matrix.multiplyMM(outMat, 0, rawMat, 0, scratchCropMat, 0)
                return
            }
            val mode = transform.cropAspectMode
            if (mode == AspectRatioMode.ORIGINAL) {
                System.arraycopy(rawMat, 0, outMat, 0, 16)
                return
            }
            val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
            val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
            val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
            val targetAspect = resolveTargetCropAspect(mode)
            if (targetAspect <= 0f) {
                System.arraycopy(rawMat, 0, outMat, 0, 16)
                return
            }
            val cw: Float
            val ch: Float
            if (srcAspect > targetAspect) {
                cw = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
                ch = 1.0f
            } else {
                cw = 1.0f
                ch = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
            }
            if (kotlin.math.abs(cw - 1.0f) < 0.0001f && kotlin.math.abs(ch - 1.0f) < 0.0001f) {
                System.arraycopy(rawMat, 0, outMat, 0, 16)
                return
            }
            for (i in 0 until 16) scratchCropMat[i] = 0f
            scratchCropMat[0] = cw
            scratchCropMat[5] = ch
            scratchCropMat[10] = 1.0f
            scratchCropMat[12] = 0.5f * (1.0f - cw)
            scratchCropMat[13] = 0.5f * (1.0f - ch)
            scratchCropMat[15] = 1.0f
            Matrix.multiplyMM(outMat, 0, rawMat, 0, scratchCropMat, 0)
        }

        fun computeVideoAspect(
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            transform: ClipTransform = ClipTransform.DEFAULT,
            cropLeft: Float = 0.0f,
            cropTop: Float = 0.0f,
            cropRight: Float = 1.0f,
            cropBottom: Float = 1.0f
        ): Float {
            val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
            val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
            var cropW = (cropRight - cropLeft).coerceIn(0.05f, 1.0f)
            var cropH = (cropBottom - cropTop).coerceIn(0.05f, 1.0f)
            if (transform.customCropEnabled &&
                cropLeft == 0.0f && cropTop == 0.0f && cropRight == 1.0f && cropBottom == 1.0f
            ) {
                val left = transform.cropLeft.coerceIn(0f, 0.9f)
                val top = transform.cropTop.coerceIn(0f, 0.9f)
                val right = transform.cropRight.coerceIn(left + 0.1f, 1f)
                val bottom = transform.cropBottom.coerceIn(top + 0.1f, 1f)
                cropW = (right - left).coerceIn(0.05f, 1.0f)
                cropH = (bottom - top).coerceIn(0.05f, 1.0f)
            } else if (transform.cropAspectMode != AspectRatioMode.ORIGINAL &&
                cropLeft == 0.0f && cropTop == 0.0f && cropRight == 1.0f && cropBottom == 1.0f
            ) {
                val srcAspect = (rawW / rawH).coerceIn(0.01f, 100f)
                val targetAspect = resolveTargetCropAspect(transform.cropAspectMode)
                if (targetAspect > 0f) {
                    if (srcAspect > targetAspect) {
                        cropW = (targetAspect / srcAspect).coerceIn(0.05f, 1.0f)
                        cropH = 1.0f
                    } else {
                        cropW = 1.0f
                        cropH = (srcAspect / targetAspect).coerceIn(0.05f, 1.0f)
                    }
                }
            }
            return ((rawW * cropW) / (rawH * cropH)).coerceIn(0.01f, 100f)
        }

        fun shouldUseAutoBlurBackground(
            bgMode: Int,
            transform: ClipTransform,
            videoAspect: Float,
            canvasAspect: Float
        ): Boolean {
            if (bgMode != 0) return false
            if (transform.hasActiveCustomCrop || transform.cropAspectMode != AspectRatioMode.ORIGINAL) return false
            if (transform.scale < 0.999f) return true
            if (PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, canvasAspect, transform.rotationDeg)) {
                return false
            }
            return kotlin.math.abs(videoAspect - canvasAspect) > 0.01f
        }

        fun isForegroundCoveringCanvas(
            transform: ClipTransform,
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            canvasAspect: Float = canvasAspectRatio
        ): Boolean {
            val normRot = ((transform.rotationDeg % 360f) + 360f) % 360f
            val nearestCardinal = (Math.round(normRot / 90.0).toInt() * 90) % 360
            if (kotlin.math.abs(normRot - nearestCardinal) > 0.05f) {
                return false
            }
            val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
            val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform)

            val rad = Math.toRadians(normRot.toDouble())
            val cos = Math.abs(Math.cos(rad)).toFloat()
            val sin = Math.abs(Math.sin(rad)).toFloat()

            val maxBaseW = (0.5f * aScreen) / (videoAspect * cos + sin).coerceAtLeast(0.0001f)
            val maxBaseH = 0.5f / (videoAspect * sin + cos).coerceAtLeast(0.0001f)
            val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
            val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

            val w_v = baseSize * videoAspect
            val h_v = baseSize

            val scale = transform.scale.coerceIn(0.1f, 10.0f)
            val hw = ((w_v * cos + h_v * sin) / aScreen) * scale
            val hh = (w_v * sin + h_v * cos) * scale
            val eps = 1e-4f

            return (transform.panX - hw <= -0.5f + eps) &&
                   (transform.panX + hw >= 0.5f - eps) &&
                   (transform.panY - hh <= -0.5f + eps) &&
                   (transform.panY + hh >= 0.5f - eps)
        }

        fun computeFgNormMatrix(
            outMat: FloatArray,
            transform: ClipTransform,
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            canvasAspect: Float = canvasAspectRatio,
            cropLeft: Float = 0.0f,
            cropTop: Float = 0.0f,
            cropRight: Float = 1.0f,
            cropBottom: Float = 1.0f
        ) {
            Matrix.setIdentityM(outMat, 0)
            val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
            val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform, cropLeft, cropTop, cropRight, cropBottom)

            val rad = Math.toRadians(transform.rotationDeg.toDouble())
            val cos = Math.abs(Math.cos(rad)).toFloat()
            val sin = Math.abs(Math.sin(rad)).toFloat()

            // Fit rotated video inside canvas; snap edge-to-edge on <=2.5% codec padding mismatches
            // so no thin gap or hairline blur bar appears around matching aspect ratios.
            val maxBaseW = (0.5f * aScreen) / (videoAspect * cos + sin).coerceAtLeast(0.0001f)
            val maxBaseH = 0.5f / (videoAspect * sin + cos).coerceAtLeast(0.0001f)
            val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
            val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

            val w_v = baseSize * videoAspect
            val h_v = baseSize

            val scale_vid_x = 0.5f / w_v
            val scale_vid_y = 0.5f / h_v

            Matrix.translateM(outMat, 0, 0.5f, 0.5f, 0f)
            Matrix.scaleM(outMat, 0, scale_vid_x, scale_vid_y, 1f)
            val sInv = 1.0f / transform.scale.coerceIn(0.1f, 10.0f)
            Matrix.scaleM(outMat, 0, sInv, sInv, 1f)
            if (transform.rotationDeg != 0f) {
                Matrix.rotateM(outMat, 0, transform.rotationDeg, 0f, 0f, 1f)
            }
            if (transform.isFlippedH) {
                Matrix.scaleM(outMat, 0, -1f, 1f, 1f)
            }
            Matrix.scaleM(outMat, 0, aScreen, 1.0f, 1f)
            Matrix.translateM(outMat, 0, -0.5f - transform.panX, -0.5f - transform.panY, 0f)
        }

        fun computeBgNormMatrix(
            outMat: FloatArray,
            transform: ClipTransform,
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            canvasAspect: Float = canvasAspectRatio
        ) {
            Matrix.setIdentityM(outMat, 0)
            val aScreen = if (canvasAspect > 0f) canvasAspect else (9.0f / 16.0f)
            val rot = (((Math.round(transform.rotationDeg / 90.0).toInt() * 90) % 360 + 360) % 360)
            val rawW = if (displayWidth > 0) displayWidth.toFloat() else 1080f
            val rawH = if (displayHeight > 0) displayHeight.toFloat() else 1920f
            val videoAspect = (rawW / rawH).coerceIn(0.01f, 100f)

            val rad = Math.toRadians(rot.toDouble())
            val cos = Math.abs(Math.cos(rad)).toFloat()
            val sin = Math.abs(Math.sin(rad)).toFloat()

            // For background COVER mode:
            // Bounding box of rotated video in isotropic space must be >= canvas size (0.5 * aScreen, 0.5):
            val minBaseW = (0.5f * aScreen) / (videoAspect * cos + sin).coerceAtLeast(0.0001f)
            val minBaseH = 0.5f / (videoAspect * sin + cos).coerceAtLeast(0.0001f)
            val bgBaseSize = maxOf(minBaseW, minBaseH)

            val bg_w_v = bgBaseSize * videoAspect
            val bg_h_v = bgBaseSize

            val scale_bg_x = 0.5f / bg_w_v
            val scale_bg_y = 0.5f / bg_h_v

            Matrix.translateM(outMat, 0, 0.5f, 0.5f, 0f)
            Matrix.scaleM(outMat, 0, scale_bg_x, scale_bg_y, 1f)
            if (rot != 0) {
                Matrix.rotateM(outMat, 0, rot.toFloat(), 0f, 0f, 1f)
            }
            if (transform.isFlippedH) {
                Matrix.scaleM(outMat, 0, -1f, 1f, 1f)
            }
            Matrix.scaleM(outMat, 0, aScreen, 1.0f, 1f)
            Matrix.translateM(outMat, 0, -0.5f, -0.5f, 0f)
        }

        fun packAdjust(adjust: ClipColorAdjust, out0: FloatArray, out1: FloatArray, out2: FloatArray) {
            out0[0] = adjust.brightness
            out0[1] = adjust.contrast
            out0[2] = adjust.saturation
            out0[3] = adjust.exposure
            out1[0] = adjust.warmth
            out1[1] = adjust.tint
            out1[2] = adjust.highlights
            out1[3] = adjust.shadows
            out2[0] = adjust.sharpness
            out2[1] = adjust.vignette
            out2[2] = adjust.clarity
            out2[3] = adjust.sharpPlus
        }

        fun calculateClipCrop(
            displayWidth: Int,
            displayHeight: Int,
            transform: ClipTransform,
            out: FloatArray,
            cropLeft: Float = 0.0f,
            cropTop: Float = 0.0f,
            cropRight: Float = 1.0f,
            cropBottom: Float = 1.0f
        ) {
            val cropW = (cropRight - cropLeft).coerceIn(0.01f, 1.0f)
            val cropH = (cropBottom - cropTop).coerceIn(0.01f, 1.0f)
            out[0] = cropW
            out[1] = cropH
        }

        fun calculateCropInto(displayWidth: Int, displayHeight: Int, out: FloatArray) {
            val aspect = displayWidth.toFloat() / displayHeight.toFloat()
            val target = if (canvasAspectRatio > 0f) canvasAspectRatio else (9f / 16f)
            if (aspect > target) {
                out[0] = target / aspect
                out[1] = 1.0f
            } else {
                out[0] = 1.0f
                out[1] = aspect / target
            }
        }

        fun applyTransformMatrix(
            mat: FloatArray,
            transform: ClipTransform,
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            canvasAspect: Float = canvasAspectRatio,
            cropLeft: Float = 0.0f,
            cropTop: Float = 0.0f,
            cropRight: Float = 1.0f,
            cropBottom: Float = 1.0f
        ) {
            computeFgNormMatrix(mat, transform, displayWidth, displayHeight, canvasAspect, cropLeft, cropTop, cropRight, cropBottom)
        }

        fun computeScissorRect(
            width: Int,
            height: Int,
            transform: ClipTransform,
            displayWidth: Int = 1080,
            displayHeight: Int = 1920,
            out: IntArray,
            canvasAspect: Float = canvasAspectRatio
        ): Boolean {
            val aScreen = if (canvasAspect > 0f) canvasAspect else if (height > 0) width.toFloat() / height.toFloat() else (9.0f / 16.0f)
            val videoAspect = computeVideoAspect(displayWidth, displayHeight, transform)

            val rad = Math.toRadians(transform.rotationDeg.toDouble())
            val cos = Math.abs(Math.cos(rad)).toFloat()
            val sin = Math.abs(Math.sin(rad)).toFloat()

            val maxBaseW = (0.5f * aScreen) / (videoAspect * cos + sin).coerceAtLeast(0.0001f)
            val maxBaseH = 0.5f / (videoAspect * sin + cos).coerceAtLeast(0.0001f)
            val snapCover = PreviewAspectFitMath.shouldSnapCoverMicroMismatch(videoAspect, aScreen, transform.rotationDeg)
            val baseSize = if (snapCover) maxOf(maxBaseW, maxBaseH) else minOf(maxBaseW, maxBaseH)

            val w_v = baseSize * videoAspect
            val h_v = baseSize

            val scale = transform.scale.coerceIn(0.1f, 10.0f)
            val rx = ((w_v * cos + h_v * sin) / aScreen) * scale
            val ry = (w_v * sin + h_v * cos) * scale

            val leftNorm = 0.5f + transform.panX - rx
            val rightNorm = 0.5f + transform.panX + rx
            val bottomNorm = 0.5f + transform.panY - ry
            val topNorm = 0.5f + transform.panY + ry
            val eps = 1e-4f

            if (leftNorm <= eps && rightNorm >= 1f - eps && bottomNorm <= eps && topNorm >= 1f - eps) {
                out[0] = 0
                out[1] = 0
                out[2] = width
                out[3] = height
                return false
            }

            val xMin = kotlin.math.floor((leftNorm * width).toDouble()).toInt().coerceIn(0, width)
            val xMax = kotlin.math.ceil((rightNorm * width).toDouble()).toInt().coerceIn(0, width)
            val yMin = kotlin.math.floor((bottomNorm * height).toDouble()).toInt().coerceIn(0, height)
            val yMax = kotlin.math.ceil((topNorm * height).toDouble()).toInt().coerceIn(0, height)

            val scissorW = (xMax - xMin).coerceAtLeast(0)
            val scissorH = (yMax - yMin).coerceAtLeast(0)

            out[0] = xMin
            out[1] = yMin
            out[2] = scissorW
            out[3] = scissorH
            return true
        }

        fun toLegacyClip(clip: Clip): com.flowcut.app.model.Clip {
            val tm = clip.timeMap
            val effDurMs = if (tm != null && tm.speedNum > 0 && tm.outUs > 0L) {
                usToMs(tm.outUs)
            } else {
                maxOf(clip.durationMs, usToMs(tm?.outUs ?: 0L))
            }
            return com.flowcut.app.model.Clip(
                id = clip.id,
                path = clip.path,
                durationMs = effDurMs,
                width = clip.width,
                height = clip.height,
                rotation = clip.rotation,
                frameRate = clip.frameRate,
                isStill = clip.isStill
            )
        }
    }
}
