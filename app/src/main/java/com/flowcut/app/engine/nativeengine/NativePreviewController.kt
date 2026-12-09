package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Transition
import java.io.File
import java.nio.ByteBuffer

/**
 * Drives the C++20 Native Preview Pipeline via a plain Android [SurfaceView] -> `ANativeWindow`
 * owned by C++ `NativeRenderThread` (EGL 1.5 / OpenGL ES 3.0) with zero Java `GLSurfaceView` or
 * Java `Choreographer` loop.
 *
 * Uses a dedicated per-instance native session handle (`NativeHandleRegistry`), versioned binary
 * `TimelineSnapshot` commits, and incremental decoder attach/detach (ZERO `releaseVideoPool()`
 * teardown on trim, speed, freeze, filter, or transform edits).
 */
class NativePreviewController(
    context: Context,
    private val onFirstFrameLatched: () -> Unit = {}
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val slotLock = Any()
    private val syncLock = Any()

    private val sessionHandle: Long = NativeEngineBridge.createSession()
    private val oesTexIds = IntArray(NativePreviewLayoutMath.MAX_SLOTS)
    private val boundOesTexIds = IntArray(NativePreviewLayoutMath.MAX_SLOTS)
    private val surfaceTextures = arrayOfNulls<SurfaceTexture>(NativePreviewLayoutMath.MAX_SLOTS)
    private val surfaces = arrayOfNulls<Surface>(NativePreviewLayoutMath.MAX_SLOTS)

    private var slotsInitialized: Boolean = false
    private var poolConfigured: Boolean = false
    private var snapshotVersion: Long = 0L
    private var reusableSnapshotBuffer: ByteBuffer? = null
    private var lastAttachedSnapshot: NativeTimelineSnapshotData? = null
    private var lastAudioItems: List<NativeSnapshotAudioItem> = emptyList()
    private val attachedItemIds = HashSet<Int>()
    private val pipSlotByItemId = HashMap<Int, Int>()

    @Volatile private var glReady: Boolean = false
    @Volatile private var playing: Boolean = false
    @Volatile private var released: Boolean = false
    @Volatile private var firstFrameReported: Boolean = false
    @Volatile private var currentAspectRatio: Float = 16f / 9f
    @Volatile private var cachedClips: List<Clip> = emptyList()
    @Volatile private var cachedOverlays: List<OverlayItem> = emptyList()
    @Volatile private var cachedTimeMaps: Map<String, TimeMap> = emptyMap()
    @Volatile private var cachedTransitions: List<Transition> = emptyList()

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
            if (sessionHandle == 0L) return
            // Synchronous barrier: C++ unbinds window surface & releases ANativeWindow before return.
            NativeEngineBridge.detachDisplaySurface(sessionHandle)
        }
    }

    val surfaceView: SurfaceView = SurfaceView(context).apply {
        holder.addCallback(surfaceCallback)
    }

    /** Backwards-compatible alias for call sites expecting `glSurfaceView` (`View` / `SurfaceView`). */
    val glSurfaceView: SurfaceView
        get() = surfaceView

    fun syncTimeline(
        clips: List<Clip>,
        overlays: List<OverlayItem>,
        aspectRatio: Float,
        clipTimeMaps: Map<String, TimeMap> = emptyMap(),
        transitions: List<Transition> = emptyList()
    ) {
        if (released) return
        cachedClips = clips
        cachedOverlays = overlays
        cachedTimeMaps = clipTimeMaps
        cachedTransitions = transitions
        currentAspectRatio = if (aspectRatio.isFinite() && aspectRatio > 0.05f) aspectRatio else 16f / 9f
        commitSnapshotAndIncrementalMedia(forceAttachAll = false)
    }

    fun setPlaying(isPlayingNow: Boolean) {
        if (released || sessionHandle == 0L || playing == isPlayingNow) return
        playing = isPlayingNow
        if (isPlayingNow) {
            NativeEngineBridge.play(sessionHandle)
            firstFrameCheckRunnable.schedule(checks = 12)
        } else {
            NativeEngineBridge.pause(sessionHandle)
            NativeEngineBridge.requestRender(sessionHandle)
        }
    }

    fun seekToMs(positionMs: Long) {
        if (released || sessionHandle == 0L) return
        val targetUs = positionMs.coerceAtLeast(0L) * 1000L
        NativeEngineBridge.seekTo(sessionHandle, targetUs)
        NativeEngineBridge.updateVisibleWindow(sessionHandle, targetUs)
        NativeEngineBridge.requestRender(sessionHandle)
        firstFrameCheckRunnable.schedule(checks = 8)
    }

    fun currentMasterClockMs(): Long =
        if (sessionHandle == 0L) 0L else NativeEngineBridge.getMasterClockUs(sessionHandle) / 1000L

    fun onHostPause() {
        if (released) return
        setPlaying(false)
    }

    fun onHostResume() {
        if (released || sessionHandle == 0L) return
        NativeEngineBridge.requestRender(sessionHandle)
    }

    fun release() {
        if (released) return
        released = true
        playing = false
        mainHandler.removeCallbacks(firstFrameCheckRunnable)
        try { surfaceView.holder.removeCallback(surfaceCallback) } catch (_: Throwable) {}
        if (sessionHandle != 0L) {
            // Idempotent, race-free C++ teardown: detaches display surface, stops EGL render
            // thread, releases video pool & Oboe audio, and removes handle from registry.
            NativeEngineBridge.destroySession(sessionHandle)
        }
        synchronized(slotLock) {
            releaseSlotsLocked()
            slotsInitialized = false
        }
        synchronized(syncLock) {
            attachedItemIds.clear()
            pipSlotByItemId.clear()
            lastAttachedSnapshot = null
            lastAudioItems = emptyList()
            reusableSnapshotBuffer = null
        }
        glReady = false
        Log.d(DIAG_TAG, "NativePreviewController released (handle=$sessionHandle)")
    }

    private fun resolveShortSideCap(): Int =
        NativePreviewLayoutMath.resolvePreviewShortSideCap(DeviceCapabilityStore.currentMatrix())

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

        val slotsRebuilt = ensureSurfaceSlotsLocked()
        glReady = true
        commitSnapshotAndIncrementalMedia(forceAttachAll = slotsRebuilt)
        NativeEngineBridge.requestRender(sessionHandle)
        firstFrameCheckRunnable.schedule(checks = 12)
    }

    /**
     * Reuses existing `SurfaceTexture` + `Surface` slots across `surfaceDestroyed` -> `surfaceCreated`
     * whenever the C++ persistent EGL context kept the same OES texture IDs.
     */
    private fun ensureSurfaceSlotsLocked(): Boolean {
        synchronized(slotLock) {
            if (slotsInitialized && oesTexIds.contentEquals(boundOesTexIds)) {
                return false
            }
            releaseSlotsLocked()
            for (slot in 0 until NativePreviewLayoutMath.MAX_SLOTS) {
                val texId = oesTexIds[slot]
                boundOesTexIds[slot] = texId
                if (texId == 0) continue
                val st = SurfaceTexture(texId).apply {
                    setOnFrameAvailableListener({
                        if (!released && sessionHandle != 0L) {
                            NativeEngineBridge.markSlotFrameAvailable(sessionHandle, slot)
                            NativeEngineBridge.requestRender(sessionHandle)
                            if (slot == 0 && !firstFrameReported) {
                                firstFrameCheckRunnable.schedule(checks = 4)
                            }
                        }
                    }, mainHandler)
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
            snapshotVersion += 1L
            val nextSnapshot = NativeTimelineSnapshotMapper.buildSnapshot(
                version = snapshotVersion,
                clips = cachedClips,
                overlays = cachedOverlays,
                aspectRatio = currentAspectRatio,
                clipTimeMaps = cachedTimeMaps,
                transitions = cachedTransitions
            )

            val (buf, writtenBytes) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(
                snapshot = nextSnapshot,
                reuseBuffer = reusableSnapshotBuffer
            )
            reusableSnapshotBuffer = buf
            val diffSummary = NativeEngineBridge.applyTimelineSnapshot(sessionHandle, buf, writtenBytes)

            if (!glReady) {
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
                pipSlotByItemId.clear()
            }

            val videoDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(prevSnapshot, nextSnapshot)
            val audioChanged = forceAttachAll || lastAudioItems != nextSnapshot.audioItems
            val tempPfds = ArrayList<ParcelFileDescriptor>()
            try {
                // 1. Incremental video detach/attach ONLY for Removed, MediaChanged, or Added clips.
                // Transform, trim, speed, freeze, filter, and effect edits update in-place in C++!
                synchronized(slotLock) {
                    for (entry in videoDiff) {
                        when (entry.kind) {
                            IncrementalVideoDiffKind.REMOVED -> {
                                NativeEngineBridge.detachVideoLayer(sessionHandle, entry.itemId)
                                attachedItemIds.remove(entry.itemId)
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

                    for (entry in videoDiff) {
                        if (entry.kind != IncrementalVideoDiffKind.ADDED &&
                            entry.kind != IncrementalVideoDiffKind.MEDIA_CHANGED
                        ) {
                            continue
                        }
                        val item = entry.item ?: continue
                        if (item.isStill || item.mediaUri.isBlank()) continue
                        val targetSurface = if (item.isMain) {
                            surfaces[0]
                        } else {
                            val slot = acquirePipSlotLocked(item.itemId)
                            if (slot in 1 until NativePreviewLayoutMath.MAX_SLOTS) surfaces[slot] else null
                        } ?: continue

                        val pfd = openReadOnlyPfd(item.mediaUri) ?: continue
                        tempPfds.add(pfd)
                        val attached = NativeEngineBridge.attachVideoLayer(
                            handle = sessionHandle,
                            spec = NativeVideoLayerSpec(
                                layerId = item.itemId,
                                isMain = item.isMain,
                                zOrder = item.zOrder,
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
                        }
                        Log.d(
                            DIAG_TAG,
                            "Incremental attach itemId=${item.itemId} isMain=${item.isMain} kind=${entry.kind} attached=$attached"
                        )
                    }
                }

                // 2. Reconfigure Oboe audio tracks only when audio descriptors changed.
                if (audioChanged) {
                    val audioSpecs = ArrayList<NativeAudioTrackSpec>(NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS)
                    for (audio in nextSnapshot.audioItems) {
                        if (audioSpecs.size >= NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS) break
                        if (audio.mediaUri.isBlank() || audio.isFreeze) continue
                        val pfd = openReadOnlyPfd(audio.mediaUri) ?: continue
                        tempPfds.add(pfd)
                        audioSpecs.add(
                            NativeAudioTrackSpec(
                                fd = pfd.fd,
                                length = pfd.statSize,
                                timelineStartUs = audio.timelineStartUs,
                                timelineEndUs = audio.timelineEndUs,
                                sourceInUs = audio.sourceStartUs,
                                volume = audio.volume,
                                muted = audio.muted
                            )
                        )
                    }
                    // C++ synchronously ::dup()s every FD inside configureAudioTracks().
                    NativeEngineBridge.configureAudioTracks(sessionHandle, audioSpecs)
                }

                lastAttachedSnapshot = nextSnapshot
                lastAudioItems = nextSnapshot.audioItems
            } finally {
                tempPfds.forEach { try { it.close() } catch (_: Throwable) {} }
            }

            if (diffSummary.applied) {
                NativeEngineBridge.requestRender(sessionHandle)
                if (!firstFrameReported) {
                    firstFrameCheckRunnable.schedule(checks = 8)
                }
            }
        }
    }

    private fun acquirePipSlotLocked(itemId: Int): Int {
        pipSlotByItemId[itemId]?.let { return it }
        val used = pipSlotByItemId.values
        for (slot in 1 until NativePreviewLayoutMath.MAX_SLOTS) {
            if (slot !in used) {
                pipSlotByItemId[itemId] = slot
                return slot
            }
        }
        return -1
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
            surfaces[i]?.release()
            surfaces[i] = null
            surfaceTextures[i]?.release()
            surfaceTextures[i] = null
            boundOesTexIds[i] = 0
        }
    }

    companion object { private const val DIAG_TAG = "FlowCutNativeDiag" }
}
