package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.model.Clip
import java.io.File
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Drives the C++ Native Preview Pipeline: allocates 5 OES `SurfaceTexture`+`Surface` pairs strictly
 * after `NativeGlCompositor` creates GL textures, binds them to `ASurfaceTexture` and
 * `NativeVideoPoolBridge` (1 Main + 4 PiPs), syncs Oboe audio, and pumps vsync via `Choreographer`.
 */
class NativePreviewController(
    context: Context,
    private val onFirstFrameLatched: () -> Unit = {}
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val slotLock = Any()

    private val oesTexIds = IntArray(NativePreviewLayoutMath.MAX_SLOTS)
    private val packedTransforms = FloatArray(NativePreviewLayoutMath.PACKED_BUFFER_SIZE)
    private val surfaceTextures = arrayOfNulls<SurfaceTexture>(NativePreviewLayoutMath.MAX_SLOTS)
    private val surfaces = arrayOfNulls<Surface>(NativePreviewLayoutMath.MAX_SLOTS)

    @Volatile private var glReady: Boolean = false
    @Volatile private var playing: Boolean = false
    @Volatile private var released: Boolean = false
    @Volatile private var firstFrameReported: Boolean = false
    @Volatile private var currentAspectRatio: Float = 16f / 9f
    @Volatile private var cachedClips: List<Clip> = emptyList()
    @Volatile private var cachedOverlays: List<OverlayItem> = emptyList()
    @Volatile private var lastMediaSignature: String = ""

    private val choreographerCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!playing || released) return
            glSurfaceView.requestRender()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val glRenderer = object : GLSurfaceView.Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            if (released) return
            val cap = resolveShortSideCap()
            val ok = NativePreviewLayoutMath.initGl(cap, oesTexIds)
            Log.d(DIAG_TAG, "GL init on GLThread: ok=$ok cap=$cap oesTexIds=${oesTexIds.joinToString(",")}")
            if (!ok || oesTexIds[0] == 0) return
            rebuildSurfaceSlotsLocked()
            glReady = true
            lastMediaSignature = ""
            rebindTimelineMedia(forceRebind = true)
            glSurfaceView.requestRender()
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            if (released || width <= 0 || height <= 0) return
            NativePreviewLayoutMath.resizeGl(width, height, resolveShortSideCap())
            updateSlotTransformsOnly()
            glSurfaceView.requestRender()
        }

        override fun onDrawFrame(gl: GL10?) {
            if (released || !glReady) return
            NativePreviewLayoutMath.renderFrame()
            if (!firstFrameReported && NativePreviewLayoutMath.hasFirstMainFrame()) {
                firstFrameReported = true
                mainHandler.post { if (!released) onFirstFrameLatched() }
            }
        }
    }

    val glSurfaceView: GLSurfaceView = GLSurfaceView(context).apply {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(glRenderer)
        renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    fun syncTimeline(clips: List<Clip>, overlays: List<OverlayItem>, aspectRatio: Float) {
        if (released) return
        cachedClips = clips
        cachedOverlays = overlays
        currentAspectRatio = if (aspectRatio.isFinite() && aspectRatio > 0.05f) aspectRatio else 16f / 9f
        rebindTimelineMedia(forceRebind = false)
        glSurfaceView.requestRender()
    }

    fun setPlaying(isPlayingNow: Boolean) {
        if (released || playing == isPlayingNow) return
        playing = isPlayingNow
        if (isPlayingNow) {
            NativeEngineBridge.play()
            Choreographer.getInstance().postFrameCallback(choreographerCallback)
        } else {
            Choreographer.getInstance().removeFrameCallback(choreographerCallback)
            NativeEngineBridge.pause()
            glSurfaceView.requestRender()
        }
    }

    fun seekToMs(positionMs: Long) {
        if (released) return
        val targetUs = positionMs.coerceAtLeast(0L) * 1000L
        NativeEngineBridge.seekTo(targetUs)
        NativeVideoPoolBridge.updateVisibleWindow(targetUs)
        glSurfaceView.requestRender()
    }

    fun currentMasterClockMs(): Long = NativeEngineBridge.getMasterClockUs() / 1000L

    fun onHostPause() {
        if (released) return
        setPlaying(false)
        try { glSurfaceView.onPause() } catch (_: Throwable) {}
    }

    fun onHostResume() {
        if (released) return
        try { glSurfaceView.onResume() } catch (_: Throwable) {}
        glSurfaceView.requestRender()
    }

    fun release() {
        if (released) return
        released = true
        playing = false
        try { Choreographer.getInstance().removeFrameCallback(choreographerCallback) } catch (_: Throwable) {}
        NativeEngineBridge.pause()
        NativeVideoPoolBridge.releaseVideoPool()
        NativeEngineBridge.releaseAudio()
        glSurfaceView.queueEvent { NativePreviewLayoutMath.releaseGl() }
        synchronized(slotLock) { releaseSlotsLocked() }
        glReady = false
        Log.d(DIAG_TAG, "NativePreviewController released")
    }

    private fun resolveShortSideCap(): Int =
        NativePreviewLayoutMath.resolvePreviewShortSideCap(DeviceCapabilityStore.currentMatrix())

    private fun rebuildSurfaceSlotsLocked() {
        synchronized(slotLock) {
            releaseSlotsLocked()
            for (slot in 0 until NativePreviewLayoutMath.MAX_SLOTS) {
                val texId = oesTexIds[slot]
                if (texId == 0) continue
                val st = SurfaceTexture(texId).apply {
                    setOnFrameAvailableListener({
                        if (!released) {
                            NativePreviewLayoutMath.markSlotFrameAvailable(slot)
                            glSurfaceView.requestRender()
                        }
                    }, mainHandler)
                }
                surfaceTextures[slot] = st
                surfaces[slot] = Surface(st)
                NativePreviewLayoutMath.attachSlotSurfaceTexture(slot, st)
            }
        }
    }

    private fun computeMediaSignature(clips: List<Clip>, videoOverlays: List<OverlayItem>): String = buildString {
        clips.forEach { append("M:").append(it.id).append('|').append(it.path).append('|').append(it.durationMs).append(';') }
        videoOverlays.forEach {
            append("P:").append(it.id).append('|').append(it.mediaPath).append('|')
                .append(it.startUs).append('-').append(it.endUs).append('|').append(it.zIndex).append(';')
        }
    }

    private fun updateSlotTransformsOnly() {
        val videoOverlays = activeVideoOverlays()
        val transforms = ArrayList<NativeSlotTransform>(NativePreviewLayoutMath.MAX_SLOTS)
        val firstClip = cachedClips.firstOrNull()
        val mediaAspect = if (firstClip != null && firstClip.displayWidth > 0 && firstClip.displayHeight > 0) {
            firstClip.displayWidth.toFloat() / firstClip.displayHeight.toFloat()
        } else currentAspectRatio
        val (fitX, fitY) = NativePreviewLayoutMath.computeAspectFitScale(mediaAspect, currentAspectRatio)
        transforms.add(NativeSlotTransform(scaleX = fitX, scaleY = fitY, opacity = 1.0f, visible = firstClip != null))
        videoOverlays.forEach { o ->
            val tr = o.transform
            transforms.add(NativeSlotTransform(
                centerX = 0.5f + tr.panX, centerY = 0.5f + tr.panY, scaleX = tr.scale, scaleY = tr.scale,
                rotationRad = Math.toRadians(tr.rotationDeg.toDouble()).toFloat(),
                cropL = o.cropLeft, cropT = o.cropTop, cropR = o.cropRight, cropB = o.cropBottom,
                opacity = tr.opacity, visible = true
            ))
        }
        NativePreviewLayoutMath.packLayerTransforms(transforms, packedTransforms)
        NativePreviewLayoutMath.updateLayerTransforms(packedTransforms, NativePreviewLayoutMath.MAX_SLOTS)
    }

    private fun activeVideoOverlays(): List<OverlayItem> = cachedOverlays.asSequence()
        .filter { it.type == LayerType.VIDEO && it.mediaPath.isNotBlank() && it.isValid() }
        .sortedBy { it.zIndex }.take(NativeVideoLayerSpec.MAX_ACTIVE_PIP).toList()

    private fun rebindTimelineMedia(forceRebind: Boolean) {
        updateSlotTransformsOnly()
        if (!glReady || released) return
        val videoOverlays = activeVideoOverlays()
        val signature = computeMediaSignature(cachedClips, videoOverlays)
        if (!forceRebind && signature == lastMediaSignature) return
        lastMediaSignature = signature

        val matrix = DeviceCapabilityStore.currentMatrix()
        val quirks = matrix.quirks
        NativeVideoPoolBridge.configureVideoPool(NativePreviewLayoutMath.resolveMaxHardwareDecoders(matrix))
        val audioTracks = ArrayList<NativeAudioTrackSpec>(NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS)
        val tempPfds = ArrayList<ParcelFileDescriptor>()
        try {
            synchronized(slotLock) {
                NativeVideoPoolBridge.releaseVideoPool()
                val mainSurface = surfaces[0]
                var cursorUs = 0L
                cachedClips.forEachIndexed { idx, clip ->
                    val startUs = cursorUs
                    val endUs = cursorUs + clip.durationMs.coerceAtLeast(1L) * 1000L
                    cursorUs = endUs
                    val pfd = openReadOnlyPfd(clip.path) ?: return@forEachIndexed
                    tempPfds.add(pfd)
                    val attached = mainSurface != null && NativeVideoPoolBridge.attachVideoLayer(
                        NativeVideoLayerSpec(
                            layerId = 1000 + idx, isMain = true, zOrder = 0, fd = pfd.fd, length = pfd.statSize,
                            timelineStartUs = startUs, timelineEndUs = endUs, sourceInUs = 0L, playbackRate = 1.0f,
                            targetMaxFps = clip.frameRate.coerceIn(15, 60).toFloat(),
                            disableOperatingRateKey = quirks.disableOperatingRateKey,
                            preferSoftwareDecode = quirks.preferSoftwareMainDecode
                        ), mainSurface
                    )
                    Log.d(DIAG_TAG, "Attach layerId=${1000 + idx} isMain=true fdValid=${pfd.fd >= 0} attached=$attached")
                    if (audioTracks.size < NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS) {
                        audioTracks.add(NativeAudioTrackSpec(pfd.fd, pfd.statSize, startUs, endUs))
                    }
                }
                videoOverlays.forEachIndexed { i, overlay ->
                    val slot = i + 1
                    val pipSurface = surfaces[slot]
                    val pfd = openReadOnlyPfd(overlay.mediaPath) ?: return@forEachIndexed
                    tempPfds.add(pfd)
                    val attached = pipSurface != null && NativeVideoPoolBridge.attachVideoLayer(
                        NativeVideoLayerSpec(
                            layerId = 2000 + slot, isMain = false, zOrder = overlay.zIndex, fd = pfd.fd,
                            length = pfd.statSize, timelineStartUs = overlay.startUs, timelineEndUs = overlay.endUs,
                            sourceInUs = overlay.sourceInUs, playbackRate = overlay.speed.coerceIn(0.25f, 4.0f),
                            targetMaxFps = matrix.qualityBudget.pipUpdateFps.toFloat(),
                            disableOperatingRateKey = quirks.disableOperatingRateKey,
                            preferSoftwareDecode = quirks.preferSoftwarePipDecode
                        ), pipSurface
                    )
                    Log.d(DIAG_TAG, "Attach layerId=${2000 + slot} isMain=false fdValid=${pfd.fd >= 0} attached=$attached")
                    if (audioTracks.size < NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS) {
                        audioTracks.add(
                            NativeAudioTrackSpec(
                                pfd.fd, pfd.statSize, overlay.startUs, overlay.endUs,
                                overlay.sourceInUs, overlay.volume, overlay.volume <= 0.001f
                            )
                        )
                    }
                }
            }
            // C++ synchronously ::dup()s every FD inside attachVideoLayer() & configureAudioTracks().
            NativeEngineBridge.configureAudioTracks(audioTracks)
        } finally {
            tempPfds.forEach { try { it.close() } catch (_: Throwable) {} }
        }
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
        for (i in 0 until NativePreviewLayoutMath.MAX_SLOTS) {
            surfaces[i]?.release(); surfaces[i] = null
            surfaceTextures[i]?.release(); surfaceTextures[i] = null
        }
    }

    companion object { private const val DIAG_TAG = "FlowCutNativeDiag" }
}
