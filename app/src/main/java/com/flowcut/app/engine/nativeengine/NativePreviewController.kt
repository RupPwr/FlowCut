package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.ParcelFileDescriptor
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
 * Drives the C++ Native Preview Pipeline: allocates 5 OES `SurfaceTexture`+`Surface` pairs, binds
 * them to `NativeGlCompositor` (`ASurfaceTexture`) and `NativeVideoPoolBridge` (1 Main + 4 PiPs),
 * syncs Oboe audio (`NativeEngineBridge`), and pumps `GLSurfaceView` on vsync via `Choreographer`.
 */
class NativePreviewController(context: Context) {
    private val appContext: Context = context.applicationContext
    private val slotLock = Any()
    private val oesTexIds = IntArray(NativePreviewLayoutMath.MAX_SLOTS)
    private val packedTransforms = FloatArray(NativePreviewLayoutMath.PACKED_BUFFER_SIZE)
    private val surfaceTextures = arrayOfNulls<SurfaceTexture>(NativePreviewLayoutMath.MAX_SLOTS)
    private val surfaces = arrayOfNulls<Surface>(NativePreviewLayoutMath.MAX_SLOTS)
    private val ownedPfds = mutableListOf<ParcelFileDescriptor>()

    @Volatile private var glReady: Boolean = false
    @Volatile private var playing: Boolean = false
    @Volatile private var released: Boolean = false
    @Volatile private var currentAspectRatio: Float = 16f / 9f
    @Volatile private var cachedClips: List<Clip> = emptyList()
    @Volatile private var cachedOverlays: List<OverlayItem> = emptyList()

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
            if (!NativePreviewLayoutMath.initGl(resolveShortSideCap(), oesTexIds)) return
            rebuildSurfaceSlotsLocked()
            glReady = true
            rebindTimelineMedia()
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            if (released || width <= 0 || height <= 0) return
            NativePreviewLayoutMath.resizeGl(width, height, resolveShortSideCap())
            glSurfaceView.requestRender()
        }

        override fun onDrawFrame(gl: GL10?) {
            if (released || !glReady) return
            NativePreviewLayoutMath.renderFrame()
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
        rebindTimelineMedia()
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

    fun release() {
        if (released) return
        released = true
        playing = false
        try { Choreographer.getInstance().removeFrameCallback(choreographerCallback) } catch (_: Throwable) {}
        NativeEngineBridge.pause()
        NativeVideoPoolBridge.releaseVideoPool()
        NativeEngineBridge.releaseAudio()
        glSurfaceView.queueEvent { NativePreviewLayoutMath.releaseGl() }
        synchronized(slotLock) {
            releaseSlotsLocked()
            closeOwnedPfdsLocked()
        }
        glReady = false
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
                    setOnFrameAvailableListener { if (!released) glSurfaceView.requestRender() }
                }
                surfaceTextures[slot] = st
                surfaces[slot] = Surface(st)
                NativePreviewLayoutMath.attachSlotSurfaceTexture(slot, st)
            }
        }
    }

    private fun rebindTimelineMedia() {
        if (!glReady || released) return
        val matrix = DeviceCapabilityStore.currentMatrix()
        val quirks = matrix.quirks
        NativeVideoPoolBridge.configureVideoPool(NativePreviewLayoutMath.resolveMaxHardwareDecoders(matrix))

        val videoOverlays = cachedOverlays
            .asSequence()
            .filter { it.type == LayerType.VIDEO && it.mediaPath.isNotBlank() && it.isValid() }
            .sortedBy { it.zIndex }
            .take(NativeVideoLayerSpec.MAX_ACTIVE_PIP)
            .toList()

        val audioTracks = ArrayList<NativeAudioTrackSpec>(NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS)
        val slotTransforms = ArrayList<NativeSlotTransform>(NativePreviewLayoutMath.MAX_SLOTS)

        synchronized(slotLock) {
            NativeVideoPoolBridge.releaseVideoPool()
            closeOwnedPfdsLocked()

            val mainSurface = surfaces[0]
            var cursorUs = 0L
            var mainVisible = false
            cachedClips.forEachIndexed { idx, clip ->
                val startUs = cursorUs
                val endUs = cursorUs + clip.durationMs.coerceAtLeast(1L) * 1000L
                cursorUs = endUs
                val pfd = openReadOnlyPfd(clip.path) ?: return@forEachIndexed
                if (mainSurface == null) { pfd.close(); return@forEachIndexed }
                ownedPfds.add(pfd)
                val spec = NativeVideoLayerSpec(
                    layerId = 1000 + idx, isMain = true, zOrder = 0, fd = pfd.fd, length = pfd.statSize,
                    timelineStartUs = startUs, timelineEndUs = endUs, sourceInUs = 0L, playbackRate = 1.0f,
                    targetMaxFps = clip.frameRate.coerceIn(15, 60).toFloat(),
                    disableOperatingRateKey = quirks.disableOperatingRateKey,
                    preferSoftwareDecode = quirks.preferSoftwareMainDecode
                )
                if (NativeVideoPoolBridge.attachVideoLayer(spec, mainSurface)) mainVisible = true
                if (audioTracks.size < NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS) {
                    audioTracks.add(NativeAudioTrackSpec(pfd.fd, pfd.statSize, startUs, endUs))
                }
            }
            slotTransforms.add(NativeSlotTransform(visible = mainVisible))

            videoOverlays.forEachIndexed { i, overlay ->
                val slot = i + 1
                val pipSurface = surfaces[slot]
                val pfd = openReadOnlyPfd(overlay.mediaPath)
                var pipVisible = false
                if (pfd != null && pipSurface != null) {
                    ownedPfds.add(pfd)
                    val spec = NativeVideoLayerSpec(
                        layerId = 2000 + slot, isMain = false, zOrder = overlay.zIndex, fd = pfd.fd,
                        length = pfd.statSize, timelineStartUs = overlay.startUs, timelineEndUs = overlay.endUs,
                        sourceInUs = overlay.sourceInUs, playbackRate = overlay.speed.coerceIn(0.25f, 4.0f),
                        targetMaxFps = matrix.qualityBudget.pipUpdateFps.toFloat(),
                        disableOperatingRateKey = quirks.disableOperatingRateKey,
                        preferSoftwareDecode = quirks.preferSoftwarePipDecode
                    )
                    pipVisible = NativeVideoPoolBridge.attachVideoLayer(spec, pipSurface)
                    if (audioTracks.size < NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS) {
                        audioTracks.add(
                            NativeAudioTrackSpec(
                                fd = pfd.fd, length = pfd.statSize, timelineStartUs = overlay.startUs,
                                timelineEndUs = overlay.endUs, sourceInUs = overlay.sourceInUs,
                                volume = overlay.volume, muted = overlay.volume <= 0.001f
                            )
                        )
                    }
                } else {
                    pfd?.close()
                }
                val tr = overlay.transform
                slotTransforms.add(
                    NativeSlotTransform(
                        centerX = 0.5f + tr.panX, centerY = 0.5f + tr.panY,
                        scaleX = tr.scale, scaleY = tr.scale,
                        rotationRad = Math.toRadians(tr.rotationDeg.toDouble()).toFloat(),
                        cropL = overlay.cropLeft, cropT = overlay.cropTop,
                        cropR = overlay.cropRight, cropB = overlay.cropBottom,
                        opacity = tr.opacity, visible = pipVisible
                    )
                )
            }
        }

        NativePreviewLayoutMath.packLayerTransforms(slotTransforms, packedTransforms)
        NativePreviewLayoutMath.updateLayerTransforms(packedTransforms, NativePreviewLayoutMath.MAX_SLOTS)
        NativeEngineBridge.configureAudioTracks(audioTracks)
    }

    private fun openReadOnlyPfd(path: String): ParcelFileDescriptor? = try {
        if (path.startsWith("content://")) {
            appContext.contentResolver.openFileDescriptor(Uri.parse(path), "r")
        } else {
            val file = File(path)
            if (file.exists() && file.canRead()) ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) else null
        }
    } catch (_: Throwable) {
        null
    }

    private fun releaseSlotsLocked() {
        for (i in 0 until NativePreviewLayoutMath.MAX_SLOTS) {
            surfaces[i]?.release(); surfaces[i] = null
            surfaceTextures[i]?.release(); surfaceTextures[i] = null
        }
    }

    private fun closeOwnedPfdsLocked() {
        ownedPfds.forEach { try { it.close() } catch (_: Throwable) {} }
        ownedPfds.clear()
    }
}
