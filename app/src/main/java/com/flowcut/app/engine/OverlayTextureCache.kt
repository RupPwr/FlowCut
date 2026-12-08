package com.flowcut.app.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.MemoryPressureCoordinator
import com.flowcut.app.engine.perf.MemoryPressureLevel
import com.flowcut.app.engine.perf.MemoryTrimParticipant
import com.flowcut.app.engine.perf.PipHardwareBudgetTracker
import com.flowcut.app.engine.perf.PreviewAdaptivePolicy
import com.flowcut.app.engine.perf.QualityBudget
import com.flowcut.app.engine.perf.ResourceTracker
import com.flowcut.app.engine.perf.Tier
import com.flowcut.app.engine.perf.TierPolicy
import com.flowcut.app.engine.proxy.ProxyStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Holder for a baked OpenGL GL_TEXTURE_2D overlay texture.
 * Mutable fields allow zero-allocation cache hits on 60/120fps render loops (Rule R10).
 */
class CachedOverlayTex(
    override var texId: Int = 0,
    var contentHash: Int = 0,
    override var width: Int = 0,
    override var height: Int = 0,
    var lastUsedNs: Long = 0L,
    var kind: String = "",
    var bakedScale: Float = 1.0f,
    var unscaledWidth: Int = 0,
    var unscaledHeight: Int = 0
) : LayerTexture {
    val byteSize: Long get() = width.toLong() * height.toLong() * 4L
}

/**
 * One-time GPU Texture Baker & Cache for multi-layer overlays (TEXT, STICKER, IMAGE).
 * Instantiated per GL context (PreviewRenderer and ExportEngine) and freed on release().
 */
class OverlayTextureCache(
    @Volatile var proxyStore: ProxyStore? = null,
    pipDecodeThreads: Int = defaultPipDecodeThreads()
) : TextureProvider, PipTextureProvider, MemoryTrimParticipant {

    @Volatile
    var maxByteBudget: Long = resolveAlignedByteBudget()

    @Volatile
    private var explicitPipUpdateFps: Int = 0

    var pipUpdateFps: Int
        get() = if (explicitPipUpdateFps > 0) explicitPipUpdateFps else defaultPipUpdateFps
        set(value) {
            explicitPipUpdateFps = value
        }

    var bakeScale: Float = 1.0f

    private val cache = HashMap<String, CachedOverlayTex>()
    private data class BakedDimensions(val width: Int, val height: Int, val contentHash: Int)
    private val bakedDimensions = ConcurrentHashMap<String, BakedDimensions>()
    private val videoStates = HashMap<String, VideoPipState>()
    private val activeStreamDecoders = ConcurrentHashMap<String, PipVideoStreamDecoder>()
    private val failedStreamPipIds = ConcurrentHashMap.newKeySet<String>()
    private val swDecodeGate = CooperativeSwDecodeGate(initialMaxPermits = 1)
    private val pipScheduler = PipMultiLayerScheduler()
    // OES texture IDs retired strictly AFTER PipVideoStreamDecoder.closeAllNativeResources() finishes
    // releasing codec -> surface -> surfaceTexture, eliminating GL/EGL use-after-free texture races.
    private val retiredOesTexIds = ConcurrentLinkedQueue<Int>()
    // Pre-allocated frame-level active sets & batch blit scratch buffers (Rule R10: zero allocation on 60fps GL draw loop)
    private val activeFramePipIds = HashSet<String>(8)
    private val activeFrameProtectedIds = HashSet<String>(128)
    private val batchPipItems = arrayOfNulls<OverlayItem>(PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
    private val batchReadyStates = arrayOfNulls<VideoPipState>(PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
    private val batchReadyTexIds = IntArray(PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
    private val batchReadyDstW = IntArray(PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
    private val batchReadyDstH = IntArray(PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
    private val batchReadyBuckets = LongArray(PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
    private var activeFramePipCount: Int = 0
    private var activeFrameVisualCount: Int = 0
    private var activeFrameBudget: PipMultiLayerBudget = PipDecodePolicy.resolveActiveMultiLayerBudget(
        device = defaultDeviceProfile,
        tier = defaultTier,
        governorLevel = defaultGovernorLevel,
        activePipCount = 1,
        liveHwBudgetCap = liveHardwareBudgetCap.get()
    )
    @Volatile
    private var activeHeavyLoadProfile: HeavyLoadProfile = LoadScalingPolicy.resolve(
        tier = defaultTier,
        governorLevel = defaultGovernorLevel,
        activeVisualCount = 0,
        activePipCount = 0,
        cpuCores = Runtime.getRuntime().availableProcessors()
    )
    private val typefaceCache = ConcurrentHashMap<String, Typeface>(32)
    private var lastBudgetFingerprint: Int = Int.MIN_VALUE
    @Volatile
    private var isActivelyPlayingFrame: Boolean = false
    @Volatile
    private var isScrubOrFlingFrame: Boolean = false
    private val tempTexIds = IntArray(1)
    private val retrieverPool = RetrieverPool(maxEntries = 4)
    private val oesBlitter = PipOesBlitter()
    private val stThreadLock = Any()
    private var pipStThread: HandlerThread? = null
    @Volatile
    private var pipStHandler: Handler? = null
    private var lastIdleStreamSweepMs: Long = 0L
    private var accessCounter = 0L
    private var currentFrameSeq = 0L
    private var lastPreBatchedPlan: CompiledLayerPlan? = null
    private var lastPreBatchedTimeUs: Long = Long.MIN_VALUE
    private var lastEffectiveSwPermits: Int = 1
    private val pendingPruneRequested = AtomicBoolean(false)
    private val pendingMemoryPressure = AtomicReference<MemoryPressureLevel?>(null)
    private val pendingRemoveIds = ConcurrentLinkedQueue<String>()
    @Volatile
    private var isReleased = false
    private var cachedMaxGlTextureSize = 0

    init {
        MemoryPressureCoordinator.register(this)
    }

    internal var onDirectGlStateMutated: (() -> Unit)? = null

    private fun canUseDirectOesCompositing(): Boolean {
        val tr = PreviewRenderer.activeInstance?.transitionRenderer ?: return false
        return tr.supportsDirectOesOverlay
    }

    private fun notifyDirectGlStateMutated(fullReset: Boolean = false) {
        val customHook = onDirectGlStateMutated
        if (customHook != null) {
            customHook.invoke()
            return
        }
        val tr = PreviewRenderer.activeInstance?.transitionRenderer ?: return
        if (fullReset) {
            tr.glStateCache.reset()
        }
        tr.invalidateGlStateCache()
    }

    private fun drainRetiredOesTexturesOnGlThread(glActive: Boolean) {
        if (!glActive) {
            retiredOesTexIds.clear()
            return
        }
        while (true) {
            val id = retiredOesTexIds.poll() ?: break
            if (id > 0) {
                tempTexIds[0] = id
                GLES20.glDeleteTextures(1, tempTexIds, 0)
            }
        }
    }

    private fun drainPendingSurfaceFrames(state: VideoPipState, st: SurfaceTexture): Int {
        val pending = state.pendingSurfaceFrames.get()
        if (pending <= 0) return 0
        val drainCount = pending.coerceAtMost(MAX_SURFACE_DRAIN_PER_FRAME)
        var drained = 0
        while (drained < drainCount) {
            st.updateTexImage()
            drained++
        }
        // Subtract strictly the exact drained count (floor 0) so frames arriving concurrently
        // or beyond MAX_SURFACE_DRAIN_PER_FRAME are NEVER stranded inside Android's BufferQueue.
        while (true) {
            val cur = state.pendingSurfaceFrames.get()
            val next = (cur - drained).coerceAtLeast(0)
            if (state.pendingSurfaceFrames.compareAndSet(cur, next)) break
        }
        return drained
    }

    private fun createFrameListener(pipState: VideoPipState): SurfaceTexture.OnFrameAvailableListener {
        return SurfaceTexture.OnFrameAvailableListener {
            if (!isReleased && !pipState.removed) {
                // ALWAYS record pending frame arrival so SurfaceTexture BufferQueue counters never drift
                // or strand buffers across pause/resume transitions; only suppress redundant GL render wakes.
                pipState.pendingSurfaceFrames.incrementAndGet()
                val decRef = pipState.streamDecoder
                if (!isActivelyPlayingFrame && decRef != null &&
                    decRef.isPaused && decRef.isFrozenAtPausedTarget &&
                    pipState.hasDisplayedAnyFrame &&
                    decRef.lastBlittedPtsUs == decRef.lastRenderedPtsUs
                ) {
                    return@OnFrameAvailableListener
                }
                if (PipDecodePolicy.shouldNotifyFrameReadyOnGl(
                        isActivelyPlaying = isActivelyPlayingFrame,
                        hasDisplayedFirstFrame = pipState.hasDisplayedAnyFrame
                    )
                ) {
                    onFrameReady?.invoke()
                }
            }
        }
    }

    /**
     * Reuses a healthy, already-open MediaCodec + SurfaceTexture from an inactive sibling PIP
     * sharing the exact same media path (e.g. across a split-PIP timeline cut), eliminating
     * 150-300ms decoder teardown/reopen freezes at split boundaries.
     */
    private fun tryHandoffStreamFromInactiveSibling(
        targetState: VideoPipState,
        desiredStreamPath: String
    ): Boolean {
        if (desiredStreamPath.isEmpty()) return false
        var donor: VideoPipState? = null
        var mostRecentAccess = Long.MIN_VALUE
        for (candidate in videoStates.values) {
            if (candidate === targetState) continue
            if (candidate.itemId in activeFramePipIds) continue
            val dec = candidate.streamDecoder ?: continue
            if (dec.isFailed) continue
            if (candidate.activeStreamPath != desiredStreamPath) continue
            if (candidate.oesTexId <= 0 || candidate.surfaceTexture == null) continue
            if (candidate.lastAccessMs >= mostRecentAccess) {
                mostRecentAccess = candidate.lastAccessMs
                donor = candidate
            }
        }
        val src = donor ?: return false
        val dec = src.streamDecoder ?: return false
        val st = src.surfaceTexture ?: return false
        val oesId = src.oesTexId

        // Transfer ownership cleanly without touching native MediaCodec or GL texture IDs.
        targetState.oesTexId = oesId
        targetState.surfaceTexture = st
        targetState.streamDecoder = dec
        targetState.activeStreamPath = src.activeStreamPath
        targetState.pendingSurfaceFrames = src.pendingSurfaceFrames
        targetState.hasLatchedOesFrame = src.hasLatchedOesFrame
        targetState.oesLayerTex.texId = if (src.hasLatchedOesFrame) oesId else 0
        targetState.oesLayerTex.width = src.oesLayerTex.width
        targetState.oesLayerTex.height = src.oesLayerTex.height
        System.arraycopy(src.oesLayerTex.stMatrix, 0, targetState.oesLayerTex.stMatrix, 0, 16)
        System.arraycopy(src.stMatrix, 0, targetState.stMatrix, 0, 16)

        src.streamDecoder = null
        src.surfaceTexture = null
        src.oesTexId = 0
        src.activeStreamPath = ""
        src.hasLatchedOesFrame = false
        src.oesLayerTex.texId = 0
        src.pendingSurfaceFrames = AtomicInteger(0)

        activeStreamDecoders.remove(src.itemId, dec)
        activeStreamDecoders[targetState.itemId] = dec
        dec.rebindOwnerItemId(targetState.itemId)
        failedStreamPipIds.remove(targetState.itemId)

        val stHandler = getOrCreatePipStHandler()
        val listener = createFrameListener(targetState)
        try {
            if (stHandler != null) {
                st.setOnFrameAvailableListener(listener, stHandler)
            } else {
                st.setOnFrameAvailableListener(listener)
            }
        } catch (_: Throwable) {}
        return true
    }

    /**
     * Runs PIP stream preparation, lockstep target dispatch, and batched OES->2D blits BEFORE
     * BaseVideoPass draws to FBO 0, eliminating mid-frame mobile TBDR tile-buffer flushes and
     * skipping synchronous `glGetIntegerv` queries by passing the known viewport directly.
     */
    fun prepareFrameBeforeBasePass(
        timelineUs: Long,
        plan: CompiledLayerPlan,
        activeLayerSet: ActiveLayerSet,
        viewportWidth: Int,
        viewportHeight: Int
    ) {
        if (isReleased) return
        beginFrameInternal(
            timelineUs = timelineUs,
            plan = plan,
            activeLayerSet = activeLayerSet,
            knownFboId = 0,
            knownViewportW = viewportWidth,
            knownViewportH = viewportHeight
        )
        lastPreBatchedPlan = plan
        lastPreBatchedTimeUs = timelineUs
    }

    override fun beginFrame(timelineUs: Long, plan: CompiledLayerPlan, activeLayerSet: ActiveLayerSet) {
        if (isReleased) return
        if (lastPreBatchedPlan === plan && lastPreBatchedTimeUs == timelineUs) {
            lastPreBatchedPlan = null
            lastPreBatchedTimeUs = Long.MIN_VALUE
            return
        }
        lastPreBatchedPlan = null
        lastPreBatchedTimeUs = Long.MIN_VALUE
        beginFrameInternal(
            timelineUs = timelineUs,
            plan = plan,
            activeLayerSet = activeLayerSet,
            knownFboId = -1,
            knownViewportW = 0,
            knownViewportH = 0
        )
    }

    private fun beginFrameInternal(
        timelineUs: Long,
        plan: CompiledLayerPlan,
        activeLayerSet: ActiveLayerSet,
        knownFboId: Int,
        knownViewportW: Int,
        knownViewportH: Int
    ) {
        currentFrameSeq++
        activeFramePipIds.clear()
        activeFrameProtectedIds.clear()

        val safeVisualCount = activeLayerSet.visualCount.coerceAtMost(activeLayerSet.activeVisualIndices.size)
        val items = plan.items
        val itemCount = items.size
        var batchItemCount = 0
        var i = 0
        while (i < safeVisualCount) {
            val idx = activeLayerSet.activeVisualIndices[i]
            if (idx in 0 until itemCount) {
                val item = items[idx]
                activeFrameProtectedIds.add(item.id)
                if (item.type == LayerType.VIDEO && item.mediaPath.isNotEmpty() &&
                    item.endUs > item.startUs &&
                    timelineUs >= item.startUs &&
                    (timelineUs < item.endUs || timelineUs == item.endUs)
                ) {
                    if (activeFramePipIds.add(item.id) && batchItemCount < batchPipItems.size) {
                        batchPipItems[batchItemCount] = item
                        batchItemCount++
                    }
                }
            }
            i++
        }
        activeFramePipCount = activeFramePipIds.size
        activeFrameVisualCount = safeVisualCount
        val modeNow = PreviewRenderer.activeInstance?.playhead?.mode
        isActivelyPlayingFrame = (modeNow == PlayMode.PLAYING)
        isScrubOrFlingFrame = (modeNow == PlayMode.SCRUBBING || modeNow == PlayMode.FLINGING)

        refreshActiveFrameBudgetIfNeeded(activeFramePipCount.coerceAtLeast(1), safeVisualCount)

        val glActive = hasCurrentGlContext()
        if (glActive) {
            drainRetiredOesTexturesOnGlThread(glActive = true)
            drainPendingPruneOnGlThread(protectedItemId = "")
            val nowMs = SystemClock.elapsedRealtime()
            if (videoStates.isNotEmpty()) {
                reclaimIdleStreamsIfNeeded(nowMs, activeFrameBudget.idleReleaseMs, glActive = true)
                // Keep off-screen warm decoders bounded without EVER evicting active visible PIP layers.
                val maxTotalAllowed = maxOf(
                    activeFrameBudget.maxActiveStreamDecoders,
                    activeFramePipCount
                ) + activeFrameBudget.maxOffscreenWarmDecoders
                var guard = 0
                while (activeStreamCount() > maxTotalAllowed && guard < 8) {
                    guard++
                    if (!evictLruInactiveStream(protectedItemId = "", glActive = true)) break
                }
            }

            // Lockstep stream creation + target dispatch + single-pass batched GPU OES->2D blit
            // for ALL active PIP layers (1..4). Eliminates cold-start missed frames, 4x redundant
            // FBO/program/VAO switches, and 32x per-frame glGetIntegerv GPU pipeline stalls.
            if (batchItemCount > 0) {
                batchUpdateAndBlitActivePips(
                    timelineUs = timelineUs,
                    itemCount = batchItemCount,
                    nowMs = nowMs,
                    knownFboId = knownFboId,
                    knownViewportW = knownViewportW,
                    knownViewportH = knownViewportH
                )
            }

            // Proactive lookahead pre-warming of upcoming PIP layers entering within 1.2s during playback
            // ONLY when <=1 PIP is already active and thermal/governor headroom is FULL so we never
            // open extra codecs mid-playback while 2–4 PIPs are actively decoding.
            if (isActivelyPlayingFrame &&
                activeFramePipCount <= 1 &&
                defaultGovernorLevel == Level.FULL &&
                activeFrameBudget.maxOffscreenWarmDecoders > 0 &&
                itemCount > 0
            ) {
                warmUpcomingPipsInLookahead(timelineUs, items, nowMs)
            }
        }

        // Clear scratch item references so OverlayTextureCache never retains stale plan items
        var c = 0
        while (c < batchItemCount) {
            batchPipItems[c] = null
            c++
        }
    }

    /**
     * Ensures [VideoPipState] and its sequential GPU [PipVideoStreamDecoder] exist for [item].
     * Shared by [beginFrame] (batched hot path) and [getOrUpdateVideoTexture] (fallback path).
     */
    private fun ensureVideoPipStateAndStream(
        item: OverlayItem,
        budget: PipMultiLayerBudget,
        nowElapsedMs: Long,
        glActive: Boolean
    ): VideoPipState {
        var state = videoStates[item.id]
        if (state == null) {
            val newState = VideoPipState(item.id)
            newState.decodeTask = Runnable {
                if (isReleased || newState.removed) {
                    newState.isDecoding = false
                    return@Runnable
                }
                val path = newState.mediaPath
                val decodeBucket = newState.targetBucket
                val decodeSourceUs = newState.targetSourceUs
                val fastKeyframe = newState.useKeyframeFastPath
                val (dstW, dstH) = computePipTargetDimensions(
                    newState.intrinsicWidth,
                    newState.intrinsicHeight,
                    maxDimCap = activeFrameBudget.previewMaxDim
                )
                val t0 = System.nanoTime()
                val decoded = extractScaledVideoFrame(
                    path = path,
                    targetSourceUs = decodeSourceUs,
                    targetW = dstW,
                    targetH = dstH,
                    preferKeyframeFastPath = fastKeyframe
                )
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                newState.lastDecodeDurationMs = elapsedMs
                if (decoded != null && !decoded.isRecycled) {
                    var shouldNotify = false
                    synchronized(newState.lock) {
                        if (isReleased || newState.removed) {
                            decoded.recycle()
                        } else {
                            val old = newState.backBitmap
                            newState.backBitmap = decoded
                            newState.pendingDecodedBucket = decodeBucket
                            newState.hasDirtyBitmap = true
                            shouldNotify = true
                            if (old != null && old != decoded && !old.isRecycled) {
                                old.recycle()
                            }
                        }
                    }
                    if (shouldNotify) {
                        newState.lastFailedBucket = -1L
                        if (PipDecodePolicy.shouldNotifyFrameReadyOnGl(
                                isActivelyPlaying = isActivelyPlayingFrame,
                                hasDisplayedFirstFrame = newState.texEntry.texId > 0
                            )
                        ) {
                            onFrameReady?.invoke()
                        }
                    }
                } else {
                    newState.lastFailedBucket = decodeBucket
                    newState.lastFailedAtMs = System.currentTimeMillis()
                }
                newState.isDecoding = false
            }
            videoStates[item.id] = newState
            state = newState
        }

        state.lastAccessMs = nowElapsedMs

        // Keep live PiP metadata up to date even if the user replaces or edits the item
        if (state.mediaPath != item.mediaPath) {
            releaseVideoStreamForState(state, glActive)
            state.mediaPath = item.mediaPath
            state.streamDisabled = false
            state.streamFailedAtMs = 0L
            state.streamRecoveryAttempts = 0
            state.forceSoftwareStream = false
            failedStreamPipIds.remove(item.id)
            state.currentBucket = -1L
            state.lastFailedBucket = -1L
            state.lastDecodeDurationMs = 0L
        }
        state.intrinsicWidth = item.intrinsicWidth
        state.intrinsicHeight = item.intrinsicHeight

        if (!glActive) return state
        if (state.streamDisabled) {
            // Bounded automatic recovery after transient Android 11 codec reclaim / cold-start failure:
            // retry cleanly in software mode after cooldown so a PIP never stays permanently invisible.
            if (!oesBlitter.isFailed && PreviewAdaptivePolicy.shouldAllowStreamRecoveryRetry(
                    failedAtMs = state.streamFailedAtMs,
                    nowMs = nowElapsedMs,
                    retryCount = state.streamRecoveryAttempts
                )
            ) {
                state.streamRecoveryAttempts++
                state.streamDisabled = false
                state.forceSoftwareStream = true
                failedStreamPipIds.remove(item.id)
            } else {
                return state
            }
        }

        // Lock-free proxy lookup (zero disk I/O / zero SHA-256 on GL draw thread - Rule R10).
        val store = proxyStore ?: defaultProxyStore
        val readyProxyPath = store?.peekReadyProxyPath(item.mediaPath)
        val desiredStreamPath = readyProxyPath ?: item.mediaPath

        val existingDec = state.streamDecoder
        if (existingDec != null) {
            val externallyDetached = activeStreamDecoders[item.id] !== existingDec
            val proxyBecameReady = readyProxyPath != null &&
                state.activeStreamPath.isNotEmpty() &&
                state.activeStreamPath != readyProxyPath &&
                PipDecodePolicy.shouldHotSwapToProxyNow(
                    isActivelyPlaying = isActivelyPlayingFrame,
                    hasDisplayedFrame = existingDec.hasDisplayedFrame,
                    isUsingHardwareCodec = existingDec.isUsingHardwareCodec,
                    currentWidth = if (existingDec.displayWidth > 0) existingDec.displayWidth else item.intrinsicWidth,
                    currentHeight = if (existingDec.displayHeight > 0) existingDec.displayHeight else item.intrinsicHeight
                )
            if (existingDec.isFailed) {
                releaseVideoStreamForState(state, glActive = true)
                state.streamDisabled = true
                state.streamFailedAtMs = nowElapsedMs
                state.forceSoftwareStream = true
                failedStreamPipIds.add(item.id)
            } else if (externallyDetached || proxyBecameReady) {
                // Seamless flicker-free swap: state.texEntry stays intact on screen while new proxy warms up.
                releaseVideoStreamForState(state, glActive = true)
            }
        }

        if (state.streamDecoder == null && !state.streamDisabled) {
            // Fast path for split-PIP cuts: seamlessly hand off an already-open healthy stream
            // from an inactive sibling sharing the exact same media path (zero codec teardown!).
            if (tryHandoffStreamFromInactiveSibling(state, desiredStreamPath)) {
                return state
            }

            // Only evict off-screen inactive decoders; active visible PIP layers (up to 4) are NEVER evicted.
            val maxAllowedStreams = maxOf(
                budget.maxActiveStreamDecoders,
                activeFramePipCount.coerceIn(1, PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
            ) + budget.maxOffscreenWarmDecoders
            var evictGuard = 0
            while (activeStreamCount() >= maxAllowedStreams && evictGuard < 8) {
                evictGuard++
                if (!evictLruInactiveStream(item.id, glActive = true)) break
            }

            val isUsingProxy = readyProxyPath != null && desiredStreamPath == readyProxyPath
            val explicitFpsPre = explicitPipUpdateFps
            val targetFps = if (explicitFpsPre > 0) {
                minOf(explicitFpsPre, budget.targetStreamFps).coerceAtLeast(10)
            } else {
                budget.targetStreamFps
            }
            val effectiveVpuBudgetPps = PreviewAdaptivePolicy.computeEffectivePipVpuBudgetPps(
                device = defaultDeviceProfile,
                tier = defaultTier
            )
            val allowHw = !state.forceSoftwareStream && PipDecodePolicy.canAdmitHardwarePipDecoder(
                activeHwPipCount = activeHardwareStreamCount(),
                maxHardwareStreamDecoders = budget.maxHardwareStreamDecoders,
                activeHwPixelsPerSec = activeHardwarePixelsPerSec(),
                candidateWidth = if (isUsingProxy) 640 else item.intrinsicWidth,
                candidateHeight = if (isUsingProxy) 360 else item.intrinsicHeight,
                candidateFps = targetFps,
                isUsingProxy = isUsingProxy,
                tier = defaultTier,
                vpuBudgetPpsOverride = effectiveVpuBudgetPps
            )
            GLES20.glGenTextures(1, tempTexIds, 0)
            val oesId = tempTexIds[0]
            if (oesId > 0) {
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesId)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

                val st = try {
                    SurfaceTexture(oesId).also {
                        ResourceTracker.onCreated(ResourceTracker.ResourceType.SURFACE_TEXTURE, "pip:${item.id}")
                    }
                } catch (_: Throwable) {
                    tempTexIds[0] = oesId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                    null
                }
                if (st != null) {
                    val stHandler = getOrCreatePipStHandler()
                    val frameListener = createFrameListener(state)
                    if (stHandler != null) {
                        st.setOnFrameAvailableListener(frameListener, stHandler)
                    } else {
                        st.setOnFrameAvailableListener(frameListener)
                    }

                    val forwardThresholdUs = PipDecodePolicy.computeForwardSeekThresholdUs(
                        isUsingHardwareCodec = allowHw,
                        activePipCount = activeFramePipCount.coerceAtLeast(1),
                        governorLevel = defaultGovernorLevel
                    )
                    val decoder = PipVideoStreamDecoder(
                        itemId = item.id,
                        mediaPath = desiredStreamPath,
                        surfaceTexture = st,
                        allowHardware = allowHw,
                        initialMaxStreamFps = targetFps,
                        initialPreviewMaxDim = budget.previewMaxDim,
                        swDecodeGate = swDecodeGate,
                        pendingSurfaceFrames = state.pendingSurfaceFrames,
                        onHardwareResourceExhausted = { onHardwareDecoderExhausted() },
                        onPermanentlyFailed = { onFrameReady?.invoke() },
                        isUsingProxy = isUsingProxy,
                        scheduler = pipScheduler,
                        onResourcesClosed = {
                            if (oesId > 0) {
                                retiredOesTexIds.offer(oesId)
                            }
                        }
                    )
                    decoder.updateRuntimeParams(
                        maxStreamFps = targetFps,
                        previewMaxDim = budget.previewMaxDim,
                        swSliceBudgetMs = budget.swSliceBudgetMs,
                        forwardSeekThresholdUs = forwardThresholdUs,
                        activePipCount = activeFramePipCount.coerceAtLeast(1),
                        governorLevel = defaultGovernorLevel
                    )
                    state.oesTexId = oesId
                    state.surfaceTexture = st
                    state.streamDecoder = decoder
                    state.activeStreamPath = desiredStreamPath
                    state.hasLatchedOesFrame = false
                    state.oesLayerTex.texId = 0
                    failedStreamPipIds.remove(item.id)
                    activeStreamDecoders[item.id] = decoder
                } else {
                    state.streamDisabled = true
                    failedStreamPipIds.add(item.id)
                }
            } else {
                state.streamDisabled = true
                failedStreamPipIds.add(item.id)
            }
        }
        return state
    }

    /**
     * Proactively opens and pre-decodes frame 0 of upcoming PIP layers entering within
     * [LOOKAHEAD_WARM_WINDOW_US] so incoming PIPs appear seamlessly on their exact entry frame.
     */
    private fun warmUpcomingPipsInLookahead(timelineUs: Long, items: List<OverlayItem>, nowMs: Long) {
        val budget = activeFrameBudget
        val maxTotalStreams = maxOf(budget.maxActiveStreamDecoders, activeFramePipCount) +
            budget.maxOffscreenWarmDecoders
        var curCount = activeStreamCount()
        if (curCount >= maxTotalStreams) return
        var i = 0
        val n = items.size
        while (i < n && curCount < maxTotalStreams) {
            val item = items[i]
            i++
            if (item.type != LayerType.VIDEO || item.mediaPath.isEmpty()) continue
            if (item.id in activeFramePipIds) continue
            if (item.id in failedStreamPipIds) continue
            if (!PipDecodePolicy.shouldLookaheadWarmPip(
                    timelineUs = timelineUs,
                    pipStartUs = item.startUs,
                    pipEndUs = item.endUs,
                    lookaheadUs = LOOKAHEAD_WARM_WINDOW_US,
                    activeStreamCount = curCount,
                    maxTotalStreams = maxTotalStreams
                )
            ) {
                continue
            }
            val existing = videoStates[item.id]
            if (existing?.streamDecoder != null && !existing.streamDecoder!!.isFailed) continue
            val state = ensureVideoPipStateAndStream(item, budget, nowMs, glActive = true)
            val dec = state.streamDecoder
            if (dec != null && !dec.isFailed) {
                curCount++
                val entrySourceUs = computePipSourceTargetUs(item, item.startUs)
                dec.requestTarget(entrySourceUs, scrubMode = false)
            }
        }
    }

    /**
     * Dispatches lockstep timeline targets to all active PIP stream decoders (creating any new
     * streams upfront) and blits all newly decoded SurfaceTexture frames in ONE single OpenGL
     * FBO/shader batch pass. Zero heap allocations (Rule R10).
     */
    private fun batchUpdateAndBlitActivePips(
        timelineUs: Long,
        itemCount: Int,
        nowMs: Long,
        knownFboId: Int = -1,
        knownViewportW: Int = 0,
        knownViewportH: Int = 0
    ) {
        val budget = activeFrameBudget
        val effectiveFps = resolveEffectivePipBucketFps(
            explicitFps = explicitPipUpdateFps,
            targetStreamFps = budget.targetStreamFps
        )
        val bucketStepUs = 1_000_000L / effectiveFps.toLong()
        val maxTexSize = maxSupportedTextureSize()
        val useDirectOes = canUseDirectOesCompositing()
        var readyCount = 0
        var anyTextureResizedOrCreated = false

        var k = 0
        while (k < itemCount) {
            val item = batchPipItems[k]
            k++
            if (item == null) continue
            val state = ensureVideoPipStateAndStream(item, budget, nowMs, glActive = true)
            if (state.streamDisabled || state.removed) continue
            val dec = state.streamDecoder ?: continue
            if (dec.isFailed || activeStreamDecoders[item.id] !== dec) continue

            state.lastBatchedFrameSeq = currentFrameSeq
            val targetSourceUs = computePipSourceTargetUs(item, timelineUs)

            // Issue lockstep target update for all active PIPs at the exact start of the frame
            dec.requestTarget(targetSourceUs, scrubMode = isScrubOrFlingFrame)

            val pendingCount = state.pendingSurfaceFrames.get()
            val needsInitial2dFallbackBlit = !useDirectOes && state.hasLatchedOesFrame && state.texEntry.texId <= 0
            if (pendingCount <= 0 && !needsInitial2dFallbackBlit) continue
            if (!needsInitial2dFallbackBlit && !isActivelyPlayingFrame && dec.isPaused && dec.isFrozenAtPausedTarget &&
                state.hasDisplayedAnyFrame && dec.lastBlittedPtsUs == dec.lastRenderedPtsUs
            ) {
                continue
            }
            val st = state.surfaceTexture ?: continue
            val oesId = state.oesTexId
            if (oesId <= 0) continue

            try {
                val drained = if (pendingCount > 0) drainPendingSurfaceFrames(state, st) else 0
                if (drained <= 0 && !needsInitial2dFallbackBlit) continue

                val srcW = if (dec.displayWidth > 0) dec.displayWidth else item.intrinsicWidth
                val srcH = if (dec.displayHeight > 0) dec.displayHeight else item.intrinsicHeight

                if (useDirectOes) {
                    // ZERO-COPY DIRECT OES PATH:
                    // Latch SurfaceTexture directly for TransitionRenderer's OES overlay shader.
                    // Eliminates 1-4 offscreen FBO attachment switches, RGBA8888 texture allocations,
                    // tile-buffer flushes, and DRAM bandwidth writes/reads on mobile TBDR GPUs.
                    st.getTransformMatrix(state.oesLayerTex.stMatrix)
                    state.oesLayerTex.texId = oesId
                    state.oesLayerTex.width = if (srcW > 0) srcW else 640
                    state.oesLayerTex.height = if (srcH > 0) srcH else 360
                    state.hasLatchedOesFrame = true
                    state.currentBucket = targetSourceUs / bucketStepUs
                    dec.lastBlittedPtsUs = dec.lastRenderedPtsUs
                    continue
                }

                // Fallback 2D Blit Path (only if GPU rejected direct OES overlay shaders)
                st.getTransformMatrix(state.stMatrix)
                val (dstW, dstH) = PipDecodePolicy.computeAdaptivePreviewDims(
                    intrinsicWidth = srcW,
                    intrinsicHeight = srcH,
                    maxDimCap = budget.previewMaxDim,
                    maxGlTextureSize = maxTexSize
                )
                val prevTexId = state.texEntry.texId
                val prevW = state.texEntry.width
                val prevH = state.texEntry.height
                val targetTexId = ensureReusable2dTexture(state.texEntry, dstW, dstH)
                if (targetTexId > 0 && readyCount < batchReadyStates.size) {
                    if (prevTexId != targetTexId || prevW != dstW || prevH != dstH) {
                        anyTextureResizedOrCreated = true
                    }
                    batchReadyStates[readyCount] = state
                    batchReadyTexIds[readyCount] = targetTexId
                    batchReadyDstW[readyCount] = dstW
                    batchReadyDstH[readyCount] = dstH
                    batchReadyBuckets[readyCount] = targetSourceUs / bucketStepUs
                    readyCount++
                }
            } catch (_: Throwable) {
                // Ignore transient SurfaceTexture latch glitch; next frame recovers cleanly
            }
        }

        // Tighten SW decode gate dynamically if any active un-proxied >=1080p PIP initialized in SW.
        syncEffectiveSwConcurrency(budget.maxConcurrentSwDecodes, activeFramePipCount.coerceAtLeast(1))

        if (readyCount <= 0) return

        if (oesBlitter.beginBatch(knownFboId, knownViewportW, knownViewportH)) {
            try {
                var b = 0
                while (b < readyCount) {
                    val state = batchReadyStates[b]
                    if (state != null) {
                        val dstTexId = batchReadyTexIds[b]
                        val dstW = batchReadyDstW[b]
                        val dstH = batchReadyDstH[b]
                        if (oesBlitter.blitInBatch(state.oesTexId, state.stMatrix, dstTexId, dstW, dstH)) {
                            state.texEntry.texId = dstTexId
                            state.texEntry.width = dstW
                            state.texEntry.height = dstH
                            state.currentBucket = batchReadyBuckets[b]
                            state.streamDecoder?.let { dec ->
                                dec.lastBlittedPtsUs = dec.lastRenderedPtsUs
                            }
                        }
                    }
                    b++
                }
            } finally {
                oesBlitter.endBatch()
                notifyDirectGlStateMutated(fullReset = true)
            }
            // Only scan/prune texture budget when a texture was newly allocated or resized (not every frame!).
            if (anyTextureResizedOrCreated) {
                val lastState = batchReadyStates[readyCount - 1]
                if (lastState != null) {
                    pruneProtectingActiveFrame(lastState.itemId)
                }
            }
        } else if (oesBlitter.isFailed) {
            var b = 0
            while (b < readyCount) {
                val state = batchReadyStates[b]
                if (state != null) {
                    releaseVideoStreamForState(state, glActive = true)
                    state.streamDisabled = true
                    failedStreamPipIds.add(state.itemId)
                }
                b++
            }
        }

        var r = 0
        while (r < readyCount) {
            batchReadyStates[r] = null
            r++
        }
    }

    private fun computePipSourceTargetUs(item: OverlayItem, timelineUs: Long): Long {
        val localUs = (timelineUs - item.startUs).coerceAtLeast(0L)
        val speedVal = if (item.speed > 0f) item.speed.toDouble() else 1.0
        val rawSourceUs = item.sourceInUs + (localUs.toDouble() * speedVal).toLong()
        return if (item.naturalDurationUs > 0L) {
            rawSourceUs.coerceIn(0L, (item.naturalDurationUs - 1_000L).coerceAtLeast(0L))
        } else {
            rawSourceUs.coerceAtLeast(0L)
        }
    }

    /**
     * Thread-safe count of active visible PIP video layers at [timelineUs].
     */
    fun countActivePipsAt(timelineUs: Long, plan: CompiledLayerPlan): Int {
        val items = plan.items
        var count = 0
        var i = 0
        while (i < items.size) {
            val item = items[i]
            if (item.type == LayerType.VIDEO && item.mediaPath.isNotEmpty() &&
                timelineUs >= item.startUs && timelineUs < item.endUs
            ) {
                count++
                if (count >= PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS) break
            }
            i++
        }
        return count
    }

    /**
     * Thread-safe immediate Pause freeze propagated from [PreviewRenderer.onPausedFromPlayback].
     * Freezes every active and warm PIP stream decoder at [timelineUs] atomically so ZERO
     * PIP layers continue advancing or stop late after Pause is pressed.
     */
    fun onPausedFromPlayback(timelineUs: Long, plan: CompiledLayerPlan) {
        if (isReleased) return
        isActivelyPlayingFrame = false
        isScrubOrFlingFrame = false
        val items = plan.items
        val activeIds = HashSet<String>(8)
        var i = 0
        while (i < items.size) {
            val item = items[i]
            if (item.type == LayerType.VIDEO && item.mediaPath.isNotEmpty() &&
                item.endUs > item.startUs &&
                timelineUs >= item.startUs &&
                (timelineUs < item.endUs || timelineUs == item.endUs)
            ) {
                activeIds.add(item.id)
                val dec = activeStreamDecoders[item.id]
                if (dec != null && !dec.isFailed) {
                    dec.pauseAt(computePipSourceTargetUs(item, timelineUs))
                }
            }
            i++
        }
        // Also freeze any off-screen lookahead-warmed decoders so no background decode runs while paused.
        for ((id, dec) in activeStreamDecoders) {
            if (id !in activeIds && !dec.isFailed) {
                dec.pauseAt(dec.lastRenderedPtsUs.coerceAtLeast(0L))
            }
        }
    }

    /**
     * Thread-safe lockstep playback start trigger propagated from [PreviewRenderer.onPlaybackStarted].
     * Unfreezes all active PIP stream decoders at [timelineUs] so Main Clip, PIPs, and Audio
     * start advancing in lockstep from Master Timeline Clock frame 0.
     */
    fun onPlaybackStarted(timelineUs: Long, plan: CompiledLayerPlan) {
        if (isReleased) return
        isActivelyPlayingFrame = true
        isScrubOrFlingFrame = false
        val items = plan.items
        var i = 0
        while (i < items.size) {
            val item = items[i]
            if (item.type == LayerType.VIDEO && item.mediaPath.isNotEmpty() &&
                timelineUs >= item.startUs && timelineUs < item.endUs
            ) {
                val dec = activeStreamDecoders[item.id]
                if (dec != null && !dec.isFailed) {
                    dec.resumePlayback(computePipSourceTargetUs(item, timelineUs))
                }
            }
            i++
        }
    }

    /**
     * Thread-safe preparation trigger called when Fast Scrubbing ends or Play is pressed:
     * prepares ONLY active PIP decoders that are missing or stale at [timelineUs], reusing
     * already-decoded & GPU-latched PIP frames without waking their worker threads.
     */
    fun prepareActivePipsForPlayback(timelineUs: Long, plan: CompiledLayerPlan) {
        if (isReleased) return
        val items = plan.items
        var i = 0
        while (i < items.size) {
            val item = items[i]
            if (item.type == LayerType.VIDEO && item.mediaPath.isNotEmpty() &&
                timelineUs >= item.startUs && timelineUs < item.endUs
            ) {
                val dec = activeStreamDecoders[item.id]
                if (dec != null && !dec.isFailed) {
                    val targetSourceUs = computePipSourceTargetUs(item, timelineUs)
                    val blittedPts = dec.lastBlittedPtsUs
                    val alreadyReadyAndLatched = dec.isReadyForPlaybackAt(targetSourceUs) &&
                        blittedPts >= 0L &&
                        (blittedPts == dec.lastRenderedPtsUs ||
                            PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
                                renderedOrBlittedPtsUs = blittedPts,
                                targetSourceUs = targetSourceUs,
                                frameDurationUs = dec.effectiveFrameDurationUs
                            ))
                    if (!alreadyReadyAndLatched) {
                        dec.prepareForPlayback(targetSourceUs)
                    }
                }
            }
            i++
        }
    }

    /**
     * Lock-free, thread-safe readiness check callable from the Main thread before starting playback.
     * Returns true when every active PIP video layer at [timelineUs] has decoded AND blitted
     * its synchronized frame onto the GPU (failed/unsupported PIPs never hang playback).
     */
    fun areActivePipsReadyForPlayback(timelineUs: Long, plan: CompiledLayerPlan): Boolean {
        if (isReleased) return true
        val items = plan.items
        var checked = 0
        var i = 0
        while (i < items.size) {
            val item = items[i]
            if (item.type == LayerType.VIDEO && item.mediaPath.isNotEmpty() &&
                timelineUs >= item.startUs && timelineUs < item.endUs
            ) {
                checked++
                if (item.id !in failedStreamPipIds) {
                    val dec = activeStreamDecoders[item.id] ?: return false
                    if (PipMultiLayerScheduler.isLayerEligibleForReadinessWait(
                            isFailed = dec.isFailed,
                            isFaultIsolated = dec.isFaultIsolated,
                            streamDisabled = false
                        )
                    ) {
                        val targetSourceUs = computePipSourceTargetUs(item, timelineUs)
                        if (!dec.isReadyForPlaybackAt(targetSourceUs)) return false
                        val blittedPts = dec.lastBlittedPtsUs
                        if (blittedPts < 0L) return false
                        val blittedMatchesDecoded = (blittedPts == dec.lastRenderedPtsUs) ||
                            PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
                                renderedOrBlittedPtsUs = blittedPts,
                                targetSourceUs = targetSourceUs,
                                frameDurationUs = dec.effectiveFrameDurationUs
                            )
                        if (!blittedMatchesDecoded) return false
                    }
                }
                if (checked >= PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS) break
            }
            i++
        }
        return true
    }

    private fun refreshActiveFrameBudgetIfNeeded(effectivePipCount: Int, visualCount: Int = activeFrameVisualCount) {
        val matrix = DeviceCapabilityStore.currentMatrix()
        val device = matrix.profile
        val tier = defaultTier
        val gov = defaultGovernorLevel
        val recoveredCap = hwBudgetTracker.maybeRecover(
            baseMaxHwDecoders = defaultPlaybackProfile.maxHardwareStreamDecoders,
            preferSoftwarePipDecode = matrix.quirks.preferSoftwarePipDecode,
            isActivelyPlaying = isActivelyPlayingFrame
        )
        if (recoveredCap != liveHardwareBudgetCap.get()) {
            liveHardwareBudgetCap.set(recoveredCap)
        }
        val hwCap = liveHardwareBudgetCap.get()
        val densityBand = when {
            visualCount >= LoadScalingPolicy.HEAVY_VISUAL_LOAD_THRESHOLD -> 2
            visualCount >= LoadScalingPolicy.MODERATE_VISUAL_LOAD_THRESHOLD -> 1
            else -> 0
        }
        val fp = ((((((tier.ordinal * 31 + gov.ordinal) * 31 + effectivePipCount) * 31 + hwCap) * 31 +
            device.hwAvcDecInstances) * 31 + densityBand) * 31 +
            (if (matrix.quirks.preferSoftwarePipDecode) 1 else 0))
        if (fp == lastBudgetFingerprint) return
        lastBudgetFingerprint = fp

        val heavyProfile = LoadScalingPolicy.resolve(
            tier = tier,
            governorLevel = gov,
            activeVisualCount = visualCount,
            activePipCount = effectivePipCount,
            cpuCores = Runtime.getRuntime().availableProcessors()
        )
        activeHeavyLoadProfile = heavyProfile

        val baseResolved = PipDecodePolicy.resolveActiveMultiLayerBudget(
            device = device,
            tier = tier,
            governorLevel = gov,
            activePipCount = effectivePipCount,
            liveHwBudgetCap = hwCap
        )
        val scaledPreviewDim = LoadScalingPolicy.scalePipPreviewDim(
            baseMaxDim = baseResolved.previewMaxDim,
            pipDimScaleFactor = heavyProfile.pipDimScaleFactor
        )
        val resolved = if (scaledPreviewDim != baseResolved.previewMaxDim) {
            baseResolved.copy(previewMaxDim = scaledPreviewDim)
        } else {
            baseResolved
        }
        activeFrameBudget = resolved
        syncEffectiveSwConcurrency(resolved.maxConcurrentSwDecodes, effectivePipCount)

        // Push updated adaptive cadence & slice budgets lock-free to all open PIP stream decoders.
        val explicitFps = explicitPipUpdateFps
        val cappedFps = if (explicitFps > 0) minOf(explicitFps, resolved.targetStreamFps).coerceAtLeast(10)
        else resolved.targetStreamFps
        for (v in videoStates.values) {
            val dec = v.streamDecoder ?: continue
            if (!dec.isFailed) {
                val forwardThresholdUs = PipDecodePolicy.computeForwardSeekThresholdUs(
                    isUsingHardwareCodec = dec.isUsingHardwareCodec,
                    activePipCount = effectivePipCount,
                    governorLevel = gov
                )
                dec.updateRuntimeParams(
                    maxStreamFps = cappedFps,
                    previewMaxDim = resolved.previewMaxDim,
                    swSliceBudgetMs = resolved.swSliceBudgetMs,
                    forwardSeekThresholdUs = forwardThresholdUs,
                    activePipCount = effectivePipCount,
                    governorLevel = gov
                )
            }
        }
    }

    private fun getOrCreatePipStHandler(): Handler? {
        val existing = pipStHandler
        if (existing != null) return existing
        synchronized(stThreadLock) {
            if (isReleased) return null
            val again = pipStHandler
            if (again != null) return again
            return try {
                val thread = HandlerThread("FlowCut-PipST").apply {
                    isDaemon = true
                    start()
                }
                pipStThread = thread
                Handler(thread.looper).also { pipStHandler = it }
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun releaseVideoStreamForState(state: VideoPipState, glActive: Boolean) {
        val dec = state.streamDecoder
        val oldOesId = state.oesTexId
        state.streamDecoder = null
        state.surfaceTexture = null
        state.activeStreamPath = ""
        state.oesTexId = 0
        state.hasLatchedOesFrame = false
        state.oesLayerTex.texId = 0
        state.pendingSurfaceFrames.set(0)
        pipScheduler.removeLayer(state.itemId)
        if (dec != null) {
            activeStreamDecoders.remove(state.itemId, dec)
            // Defer glDeleteTextures(oldOesId) strictly until dec.closeAllNativeResources()
            // finishes releasing MediaCodec -> Surface -> SurfaceTexture (via onResourcesClosed).
            dec.releaseAsync()
        } else if (oldOesId > 0 && glActive) {
            tempTexIds[0] = oldOesId
            GLES20.glDeleteTextures(1, tempTexIds, 0)
        }
    }

    private fun activeStreamCount(): Int {
        var count = 0
        for (v in videoStates.values) {
            val dec = v.streamDecoder
            if (dec != null && !dec.isFailed) count++
        }
        return count
    }

    private fun activeHardwareStreamCount(): Int {
        var count = 0
        for (v in videoStates.values) {
            val dec = v.streamDecoder
            if (dec != null && dec.countsTowardHardwareBudget) count++
        }
        return count
    }

    private fun activeHardwarePixelsPerSec(): Long {
        var total = 0L
        for (v in videoStates.values) {
            val dec = v.streamDecoder
            if (dec != null && dec.countsTowardHardwareBudget) {
                total += dec.estimatedPixelsPerSec
            }
        }
        return total
    }

    private fun hasAnyHighResUnproxiedSwPip(): Boolean {
        for (v in videoStates.values) {
            val dec = v.streamDecoder
            if (dec != null && dec.isHighResUnproxiedSw) return true
        }
        return false
    }

    private fun syncEffectiveSwConcurrency(baseMaxConcurrentSw: Int, activePipCount: Int) {
        val effectivePermits = PipDecodePolicy.resolveEffectiveSwConcurrency(
            baseMaxConcurrentSw = baseMaxConcurrentSw,
            hasHighResUnproxiedSwPip = hasAnyHighResUnproxiedSwPip(),
            activePipCount = activePipCount,
            tier = defaultTier
        )
        if (effectivePermits != lastEffectiveSwPermits) {
            lastEffectiveSwPermits = effectivePermits
            swDecodeGate.updateMaxPermits(effectivePermits)
        }
    }

    /**
     * Evicts the oldest OFF-SCREEN inactive PIP decoder.
     * Active visible PIP layers on the current frame ([activeFramePipIds]) and [protectedItemId]
     * are NEVER evicted, completely eliminating multi-layer eviction thrash & disappearing PIPs.
     */
    private fun evictLruInactiveStream(protectedItemId: String, glActive: Boolean): Boolean {
        var victim: VideoPipState? = null
        var oldestAccess = Long.MAX_VALUE
        for (v in videoStates.values) {
            if (v.streamDecoder == null) continue
            if (v.itemId == protectedItemId || v.itemId in activeFramePipIds) continue
            if (v.lastAccessMs < oldestAccess) {
                oldestAccess = v.lastAccessMs
                victim = v
            }
        }
        if (victim != null) {
            releaseVideoStreamForState(victim, glActive)
            return true
        }
        return false
    }

    private fun reclaimIdleStreamsIfNeeded(
        nowMs: Long,
        idleReleaseMs: Long,
        glActive: Boolean,
        protectedItemId: String = ""
    ) {
        if (nowMs - lastIdleStreamSweepMs < 1_000L) return
        lastIdleStreamSweepMs = nowMs
        for (v in videoStates.values) {
            if (v.streamDecoder == null) continue
            if (v.itemId == protectedItemId || v.itemId in activeFramePipIds) continue
            if (PipDecodePolicy.shouldReclaimIdleStream(v.lastAccessMs, nowMs, idleReleaseMs)) {
                releaseVideoStreamForState(v, glActive)
            }
        }
    }

    private fun hasCurrentGlContext(): Boolean {
        return try {
            EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
            false
        }
    }

    private fun maxSupportedTextureSize(): Int {
        if (cachedMaxGlTextureSize > 0) return cachedMaxGlTextureSize
        if (!hasCurrentGlContext()) return 2048
        val maxTex = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        val detected = if (maxTex[0] > 0) maxTex[0] else 2048
        cachedMaxGlTextureSize = detected.coerceIn(1024, 4096)
        return cachedMaxGlTextureSize
    }

    private fun maxTextTexPixels(): Long {
        val budgetPixels = (maxByteBudget / 8L) / 4L
        if (bakeScale > 1.05f) {
            // Offline export: preserve full crisp text resolution
            return budgetPixels.coerceIn(2_097_152L, ExportDecodePolicy.DEFAULT_MAX_TEXT_TEX_PIXELS)
        }
        val adaptiveCap = activeHeavyLoadProfile.maxTextTexPixels
        return minOf(budgetPixels, adaptiveCap).coerceIn(
            LoadScalingPolicy.LOW_TIER_HEAVY_TEXT_TEX_PIXELS,
            ExportDecodePolicy.DEFAULT_MAX_TEXT_TEX_PIXELS
        )
    }

    /**
     * Thread-safe prune request safe to invoke from PerfGovernor or Main/onTrimMemory threads.
     * Actual map eviction and glDeleteTextures run on the GL thread during the next draw pass.
     */
    fun requestPrune() {
        pendingPruneRequested.set(true)
    }

    /**
     * Thread-safe [MemoryTrimParticipant] hook. Defers all GL texture deletions to the next
     * GL thread pass while escalating to the highest pending severity.
     */
    override fun onMemoryPressure(level: MemoryPressureLevel) {
        while (true) {
            val current = pendingMemoryPressure.get()
            if (current != null && current.ordinal >= level.ordinal) break
            if (pendingMemoryPressure.compareAndSet(current, level)) break
        }
        pendingPruneRequested.set(true)
    }

    /**
     * Thread-safe removal request safe to invoke from UI/ViewModel threads when deleting an overlay.
     * Actual glDeleteTextures runs safely on the GL thread during the next draw pass.
     */
    fun requestRemove(itemId: String) {
        if (itemId.isNotEmpty()) {
            pendingRemoveIds.offer(itemId)
        }
    }

    private fun drainPendingPruneOnGlThread(protectedItemId: String) {
        if (!hasCurrentGlContext()) return
        while (true) {
            val id = pendingRemoveIds.poll() ?: break
            if (id != protectedItemId) {
                remove(id)
            }
        }
        if (pendingPruneRequested.get() && pendingPruneRequested.compareAndSet(true, false)) {
            val pressure = pendingMemoryPressure.getAndSet(null)
            val targetBudget = when (pressure) {
                MemoryPressureLevel.SOFT -> (maxByteBudget * 0.70f).toLong()
                MemoryPressureLevel.AGGRESSIVE -> (maxByteBudget * 0.40f).toLong()
                MemoryPressureLevel.EMERGENCY -> 0L
                null -> maxByteBudget
            }
            when (pressure) {
                MemoryPressureLevel.AGGRESSIVE -> {
                    // Release idle/off-screen warm PIP decoders (strictly protecting active/visible PIPs)
                    // and trim native MediaMetadataRetriever instances down to 1.
                    evictOffscreenWarmStreams(protectedItemId = protectedItemId, glActive = true)
                    retrieverPool.trimToMaxEntries(1)
                }
                MemoryPressureLevel.EMERGENCY -> {
                    // Evict all off-screen warm PIP decoders and clear RetrieverPool completely to
                    // prevent LMK/OOM kills on 3–4 GB RAM devices while preserving active-frame textures.
                    evictOffscreenWarmStreams(protectedItemId = protectedItemId, glActive = true)
                    retrieverPool.clearPool()
                }
                else -> Unit
            }
            pruneProtectingActiveFrame(protectedItemId, targetBudget)
        }
    }

    private fun evictOffscreenWarmStreams(protectedItemId: String, glActive: Boolean) {
        for (v in videoStates.values) {
            if (v.streamDecoder == null) continue
            if (v.itemId == protectedItemId || v.itemId in activeFramePipIds) continue
            releaseVideoStreamForState(v, glActive)
        }
    }

    /**
     * Dedicated background executor for non-blocking preview PIP video frame decoding.
     */
    private val pipDecodeExecutor = Executors.newFixedThreadPool(pipDecodeThreads.coerceIn(1, 4)) { runnable ->
        Thread(runnable, "FlowCut-PipDecode").apply { isDaemon = true }
    }

    /**
     * Callback invoked whenever a new video overlay frame has been decoded on the background thread.
     */
    var onFrameReady: (() -> Unit)? = null

    /**
     * Computes deterministic content hash for an overlay item.
     * Scale, Pan, Rotation, and Opacity transforms are strictly excluded so dynamic
     * 60fps animations and preview drags never trigger unnecessary texture re-baking!
     */
    fun computeContentHash(item: OverlayItem): Int {
        var h = item.type.ordinal
        h = 31 * h + item.text.hashCode()
        h = 31 * h + item.textColorArgb
        h = 31 * h + item.bgStyle
        h = 31 * h + item.mediaPath.hashCode()
        h = 31 * h + item.fontIndex
        h = 31 * h + item.textAlpha.toBits()
        h = 31 * h + item.labelColorArgb
        h = 31 * h + item.labelAlpha.toBits()
        h = 31 * h + item.borderColorArgb
        h = 31 * h + item.borderAlpha.toBits()
        h = 31 * h + item.borderThickness.toBits()
        h = 31 * h + item.shadowColorArgb
        h = 31 * h + item.shadowAlpha.toBits()
        h = 31 * h + item.fontName.hashCode()
        h = 31 * h + item.customFontPath.hashCode()
        h = 31 * h + item.textAlign
        h = 31 * h + item.letterSpacing.toBits()
        h = 31 * h + item.lineSpacing.toBits()
        h = 31 * h + if (item.isBold) 1 else 0
        h = 31 * h + if (item.isItalic) 1 else 0
        h = 31 * h + if (item.isUnderline) 1 else 0
        h = 31 * h + if (item.isUppercase) 1 else 0
        h = 31 * h + if (item.type == LayerType.TEXT) item.intrinsicWidth else 0
        h = 31 * h + (bakeScale.coerceIn(1.0f, 2.5f) * 100).toInt()
        return h
    }

    /**
     * Fast retrieval of baked texture.
     * Returns cached (texId, width, height) in < 0.001 ms with ZERO heap allocations
     * during playback (Rule R10).
     */
    fun getOrBakeTexture(item: OverlayItem): CachedOverlayTex? {
        return getOrBakeTexture(item, overlayScale = 1.0f, displayWidth = 0, displayHeight = 0)
    }

    /**
     * Scale- and viewport-aware texture retrieval.
     * For [LayerType.TEXT], dynamically matches rasterization resolution to on-screen pixel density
     * using hysteresis-quantized buckets so zoomed text stays razor sharp without frame-by-frame
     * re-baking during pinch-zoom or keyframe animations.
     */
    fun getOrBakeTexture(
        item: OverlayItem,
        overlayScale: Float,
        displayWidth: Int,
        displayHeight: Int
    ): CachedOverlayTex? {
        if (item.type == LayerType.VIDEO) {
            return getOrUpdateVideoTexture(item, item.startUs, isSynchronous = false)
        }
        drainPendingPruneOnGlThread(item.id)
        val targetHash = computeContentHash(item)
        val existing = cache[item.id]
        val useDynamicTextScale = item.type == LayerType.TEXT && displayWidth > 0 && displayHeight > 0

        val isExportBake = bakeScale > 1.05f
        var dynamicTextTargetScale: Float? = null
        if (existing != null && existing.contentHash == targetHash && existing.texId > 0) {
            if (!useDynamicTextScale || LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                    isPlaying = isActivelyPlayingFrame,
                    isScrubOrFling = isScrubOrFlingFrame,
                    isExport = isExportBake,
                    hasExistingMatchingTex = true
                )
            ) {
                existing.lastUsedNs = ++accessCounter
                return existing
            }
            if (existing.unscaledWidth > 0 && existing.unscaledHeight > 0) {
                val maxTexDim = maxSupportedTextureSize()
                val maxTexPixels = maxTextTexPixels()
                val maxSafeScale = ExportDecodePolicy.resolveSafeTextBakeScale(
                    requestedBakeScale = ExportDecodePolicy.MAX_TEXT_BAKE_SCALE,
                    unscaledBmpW = existing.unscaledWidth,
                    unscaledBmpH = existing.unscaledHeight,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                val desiredScale = ExportDecodePolicy.computeDynamicTextBakeScale(
                    unscaledBmpW = existing.unscaledWidth,
                    unscaledBmpH = existing.unscaledHeight,
                    overlayScale = overlayScale,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    cropLeft = item.cropLeft,
                    cropTop = item.cropTop,
                    cropRight = item.cropRight,
                    cropBottom = item.cropBottom,
                    baseBakeScale = bakeScale,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                val quantizedScale = ExportDecodePolicy.selectQuantizedTextBakeScale(
                    desiredScale = desiredScale,
                    currentBakedScale = existing.bakedScale,
                    maxSafeScale = maxSafeScale
                )
                if (abs(quantizedScale - existing.bakedScale) <= 0.01f) {
                    existing.lastUsedNs = ++accessCounter
                    return existing
                }
                dynamicTextTargetScale = quantizedScale
            }
        }

        // Texture needs rasterization and GL upload
        var bakedTextResult: BakedTextResult? = null
        val bitmap = when (item.type) {
            LayerType.TEXT -> {
                val currentBakedScale = if (existing != null && existing.contentHash == targetHash && existing.texId > 0) {
                    existing.bakedScale
                } else {
                    0f
                }
                bakedTextResult = bakeText(
                    item = item,
                    overlayScale = overlayScale,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    currentBakedScale = currentBakedScale,
                    precomputedTargetScale = dynamicTextTargetScale
                )
                bakedTextResult?.bitmap
            }
            LayerType.STICKER -> bakeSticker(item)
            LayerType.IMAGE -> bakeImage(item)
            else -> null
        } ?: return null

        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) {
            bitmap.recycle()
            return null
        }

        val oldTexId = existing?.texId ?: 0
        val targetTexId = if (oldTexId > 0) {
            oldTexId
        } else {
            GLES20.glGenTextures(1, tempTexIds, 0)
            tempTexIds[0]
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)

        if (item.type == LayerType.TEXT) {
            // Trilinear mipmaps keep zoomed-out text smooth and shimmer-free on Android 11+ (GLES 3.0).
            // RGBA8 2D NPOT mipmaps are mandatory in GLES 3.0 — skip synchronous glGetError() pipeline stall.
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
        } else {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        // Immediately recycle the temporary CPU bitmap after GPU upload
        bitmap.recycle()

        val entry = existing ?: CachedOverlayTex().also { cache[item.id] = it }
        entry.texId = targetTexId
        entry.contentHash = targetHash
        entry.width = w
        entry.height = h
        entry.kind = item.type.name
        entry.lastUsedNs = ++accessCounter
        if (bakedTextResult != null) {
            entry.bakedScale = bakedTextResult.effScale
            entry.unscaledWidth = bakedTextResult.unscaledWidth
            entry.unscaledHeight = bakedTextResult.unscaledHeight
        } else {
            entry.bakedScale = bakeScale
            entry.unscaledWidth = w
            entry.unscaledHeight = h
        }
        bakedDimensions[item.id] = BakedDimensions(w, h, targetHash)

        // Protect ALL layers visible in the current frame (up to 40 Text/Stickers + 4 PIPs)
        // so baking layer #25 never evicts layers #1..#10 on the same frame.
        pruneProtectingActiveFrame(item.id)
        return entry
    }

    /**
     * Thread-safe query returning the exact aspect ratio (width / height) of the currently baked
     * GPU texture for [item], or null if not yet baked for the item's current content hash.
     */
    fun getBakedAspectRatio(item: OverlayItem): Float? {
        val dims = bakedDimensions[item.id] ?: return null
        if (dims.width <= 0 || dims.height <= 0) return null
        if (dims.contentHash != computeContentHash(item)) return null
        return dims.width.toFloat() / dims.height.toFloat()
    }

    /**
     * Deterministic text layout metrics matching [bakeText] 1:1, used for live preview sizing
     * and real-time Right-Mid Circular Button width/word-wrapping drags.
     */
    data class TextLayoutMetrics(
        val textW: Int,
        val textH: Int,
        val padX: Int,
        val padY: Int,
        val bmpW: Int,
        val bmpH: Int,
        val effScale: Float,
        val minWrapWidthPx: Int,
        val maxWrapWidthPx: Int,
        val effectiveWrapWidthPx: Int,
        val lineCount: Int
    ) {
        val aspectRatio: Float get() = if (bmpH > 0) bmpW.toFloat() / bmpH.toFloat() else 1f
    }

    private data class BuiltTextLayout(
        val rawText: String,
        val textPaint: TextPaint,
        val alignment: Layout.Alignment,
        val lineSpacingMultiplier: Float,
        val layout: StaticLayout,
        val metrics: TextLayoutMetrics,
        val unscaledBmpW: Int = metrics.bmpW,
        val unscaledBmpH: Int = metrics.bmpH
    )

    private data class BakedTextResult(
        val bitmap: Bitmap,
        val effScale: Float,
        val unscaledWidth: Int,
        val unscaledHeight: Int
    )

    private fun measureWidestWordWidthPx(rawText: String, paint: TextPaint): Int {
        var maxWordW = 0f
        var i = 0
        val len = rawText.length
        while (i < len) {
            while (i < len && rawText[i].isWhitespace()) i++
            if (i >= len) break
            val start = i
            while (i < len && !rawText[i].isWhitespace()) i++
            val w = StaticLayout.getDesiredWidth(rawText, start, i, paint)
            if (w > maxWordW) maxWordW = w
        }
        return ceil(maxWordW).toInt()
    }

    private fun buildTextLayout(
        item: OverlayItem,
        overrideWrapWidthPx: Int?,
        maxTexDim: Int,
        fillColor: Int,
        requestedScaleOverride: Float? = null,
        maxTexPixels: Long = 0L,
        precomputedBaseLayout: BuiltTextLayout? = null
    ): BuiltTextLayout? {
        val displayText = if (item.text.isBlank()) "Your Text" else item.text
        val rawText = if (item.isUppercase) displayText.uppercase() else displayText
        if (rawText.isEmpty()) return null

        val requestedScale = (requestedScaleOverride ?: bakeScale).coerceIn(1.0f, ExportDecodePolicy.MAX_TEXT_BAKE_SCALE)
        val typeface = resolveTypeface(item.fontName, item.customFontPath, item.isBold, item.isItalic)
        val alignment = when (item.textAlign) {
            0 -> Layout.Alignment.ALIGN_NORMAL
            2 -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        val lineSpacingMultiplier = item.lineSpacing.coerceIn(0.55f, 2.80f)
        val hasLabel = item.labelAlpha > 0.01f || item.bgStyle in 1..2

        fun buildAtScale(
            scale: Float,
            baseRef: BuiltTextLayout? = null
        ): BuiltTextLayout {
            val textPaint = TextPaint(
                Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
            ).apply {
                color = fillColor
                textSize = 68f * scale
                this.typeface = typeface
                letterSpacing = item.letterSpacing.coerceIn(-0.08f, 1.40f)
                isUnderlineText = item.isUnderline
                isFakeBoldText = item.isBold
            }

            val desiredWidth = ceil(StaticLayout.getDesiredWidth(rawText, textPaint)).toInt().coerceAtLeast(1)
            val maxTextW = (1920f * scale).roundToInt().coerceIn(512, maxTexDim)
            val maxWrapScaledW = desiredWidth.coerceIn(1, maxTextW)

            val widestWordScaledW = measureWidestWordWidthPx(rawText, textPaint)
            val minCharScaledW = ceil(textPaint.textSize * 1.15f).toInt().coerceAtLeast(1)
            val widestWordCapScaledW = (480f * scale).toInt().coerceAtLeast(minCharScaledW)
            val minWrapScaledW = widestWordScaledW
                .coerceAtMost(widestWordCapScaledW)
                .coerceAtLeast(minCharScaledW)
                .coerceAtMost(maxWrapScaledW)

            val requestedWrapPx = overrideWrapWidthPx ?: item.intrinsicWidth
            val textW = if (baseRef != null && scale > 1.01f) {
                // Anchor scaled wrap width to baseLayout so line breaks and aspect ratio stay 1:1 across zoom levels
                val scaledBaseW = ceil(baseRef.metrics.textW * scale).toInt().coerceAtLeast(1)
                if (baseRef.metrics.lineCount == 1 && requestedWrapPx <= 0) {
                    maxOf(desiredWidth, scaledBaseW).coerceIn(1, maxTextW)
                } else {
                    scaledBaseW.coerceIn(minWrapScaledW, maxWrapScaledW)
                }
            } else if (requestedWrapPx > 0) {
                (requestedWrapPx * scale).roundToInt().coerceIn(minWrapScaledW, maxWrapScaledW)
            } else {
                maxWrapScaledW
            }

            val layout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, textPaint, textW)
                .setAlignment(alignment)
                .setLineSpacing(0f, lineSpacingMultiplier)
                .setIncludePad(true)
                .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

            val textH = layout.height.coerceAtLeast(1)
            val strokeOffset = TextBorderMath.resolveBorderPaddingPx(item.borderThickness, item.borderAlpha) * scale
            val padX = if (hasLabel) (64f * scale).toInt() else (40f * scale + strokeOffset).toInt()
            val padY = if (hasLabel) (44f * scale).toInt() else (28f * scale + strokeOffset).toInt()

            val bmpW = (textW + padX * 2).coerceIn(1, maxTexDim)
            val bmpH = (textH + padY * 2).coerceIn(1, maxTexDim)

            val minWrapUnscaled = ceil(minWrapScaledW / scale).toInt().coerceAtLeast(1)
            val maxWrapUnscaled = ceil(maxWrapScaledW / scale).toInt().coerceAtLeast(minWrapUnscaled)
            val effWrapUnscaled = (textW / scale).roundToInt().coerceIn(minWrapUnscaled, maxWrapUnscaled)

            return BuiltTextLayout(
                rawText = rawText,
                textPaint = textPaint,
                alignment = alignment,
                lineSpacingMultiplier = lineSpacingMultiplier,
                layout = layout,
                metrics = TextLayoutMetrics(
                    textW = textW,
                    textH = textH,
                    padX = padX,
                    padY = padY,
                    bmpW = bmpW,
                    bmpH = bmpH,
                    effScale = scale,
                    minWrapWidthPx = minWrapUnscaled,
                    maxWrapWidthPx = maxWrapUnscaled,
                    effectiveWrapWidthPx = effWrapUnscaled,
                    lineCount = layout.lineCount.coerceAtLeast(1)
                ),
                unscaledBmpW = baseRef?.metrics?.bmpW ?: bmpW,
                unscaledBmpH = baseRef?.metrics?.bmpH ?: bmpH
            )
        }

        if (requestedScale <= 1.0f) {
            return precomputedBaseLayout ?: buildAtScale(1.0f)
        }

        // Measure unscaled dimensions first so high-resolution zoomed text / exports NEVER clamp
        // width or height asymmetrically against maxTexDim (which would alter line-wrapping or aspect ratio).
        val baseLayout = precomputedBaseLayout ?: buildAtScale(1.0f)
        val safeScale = ExportDecodePolicy.resolveSafeTextBakeScale(
            requestedBakeScale = requestedScale,
            unscaledBmpW = baseLayout.metrics.bmpW,
            unscaledBmpH = baseLayout.metrics.bmpH,
            maxTexDim = maxTexDim,
            maxTexPixels = maxTexPixels
        )
        return if (safeScale <= 1.01f) baseLayout else buildAtScale(safeScale, baseRef = baseLayout)
    }

    /**
     * Measures exact text layout dimensions, wrapping bounds, and line count for [item],
     * optionally previewing a candidate [overrideWrapWidthPx] (in unscaled effScale=1 bake units).
     * Safe to call on the UI thread during interactive width-wrapping drags.
     */
    fun measureTextLayoutMetrics(item: OverlayItem, overrideWrapWidthPx: Int? = null): TextLayoutMetrics? {
        if (item.type != LayerType.TEXT) return null
        val maxTexDim = if (cachedMaxGlTextureSize > 0) cachedMaxGlTextureSize else 2048
        return buildTextLayout(
            item = item,
            overrideWrapWidthPx = overrideWrapWidthPx,
            maxTexDim = maxTexDim,
            fillColor = 0xFFFFFFFF.toInt(),
            requestedScaleOverride = 1.0f
        )?.metrics
    }

    /**
     * Computes the exact aspect ratio (bmpW / bmpH) that [bakeText] produces for [item],
     * using identical typeface, StaticLayout, letter/line spacing, wrap width, border, and label padding math.
     * Safe to call on the UI thread when the GPU texture has not yet been uploaded for a live edit.
     */
    fun measureTextAspectRatio(item: OverlayItem): Float? {
        return measureTextLayoutMetrics(item)?.aspectRatio
    }

    /**
     * Computes total VRAM bytes currently occupied by cached textures.
     */
    fun currentTotalBytes(): Long {
        var total = 0L
        for (entry in cache.values) {
            if (entry.texId > 0) total += entry.byteSize
        }
        for (v in videoStates.values) {
            if (v.texEntry.texId > 0) total += v.texEntry.byteSize
        }
        return total
    }

    fun pruneToBudget(protectedItemId: String) {
        val total = currentTotalBytes()
        if (total <= maxByteBudget) return
        pruneToBudgetTarget(maxByteBudget, java.util.Collections.singleton(protectedItemId))
    }

    /**
     * LRU Cache Pruning (Task T5.4):
     * Evicts oldest unreferenced textures via glDeleteTextures when total bytes exceed maxByteBudget.
     * Protected items (currently visible/active in frame) are NEVER evicted.
     */
    fun pruneToBudget(protectedItemIds: Set<String> = emptySet()) {
        pruneToBudgetTarget(maxByteBudget, protectedItemIds)
    }

    private fun pruneToBudgetTarget(targetBudgetBytes: Long, protectedItemIds: Set<String>) {
        if (!hasCurrentGlContext()) {
            // Never mutate unsynchronized GL maps or call glDeleteTextures without an active EGL context.
            pendingPruneRequested.set(true)
            return
        }
        val safeTarget = targetBudgetBytes.coerceAtLeast(0L)
        var total = currentTotalBytes()
        if (total <= safeTarget) return

        val candidates = cache.entries
            .filter { it.value.texId > 0 && it.key !in protectedItemIds }
            .sortedBy { it.value.lastUsedNs }

        for ((id, entry) in candidates) {
            if (total <= safeTarget) break
            if (entry.texId > 0) {
                tempTexIds[0] = entry.texId
                GLES20.glDeleteTextures(1, tempTexIds, 0)
                entry.texId = 0
            }
            total -= entry.byteSize
            cache.remove(id)
            bakedDimensions.remove(id)
        }

        if (total > safeTarget) {
            val videoCandidates = videoStates.entries
                .filter { it.value.texEntry.texId > 0 && it.key !in protectedItemIds }
                .sortedBy { it.value.texEntry.lastUsedNs }

            for ((id, vState) in videoCandidates) {
                if (total <= safeTarget) break
                releaseVideoStreamForState(vState, glActive = true)
                if (vState.texEntry.texId > 0) {
                    tempTexIds[0] = vState.texEntry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                    vState.texEntry.texId = 0
                }
                total -= vState.texEntry.byteSize
                synchronized(vState.lock) {
                    vState.removed = true
                    vState.hasDirtyBitmap = false
                    vState.backBitmap?.recycle()
                    vState.backBitmap = null
                }
                videoStates.remove(id)
            }
        }
    }

    private fun resolveTypeface(fontName: String, customFontPath: String, isBold: Boolean, isItalic: Boolean): Typeface {
        val style = when {
            isBold && isItalic -> Typeface.BOLD_ITALIC
            isBold -> Typeface.BOLD
            isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val cacheKey = "$fontName|$customFontPath|$style"
        typefaceCache[cacheKey]?.let { return it }

        val resolved: Typeface = run {
            if (customFontPath.isNotEmpty()) {
                val file = java.io.File(customFontPath)
                if (file.exists()) {
                    try {
                        val tf = Typeface.createFromFile(file)
                        return@run Typeface.create(tf, style)
                    } catch (_: Throwable) {}
                }
            }

            val boldStyle = if (isItalic) Typeface.BOLD_ITALIC else Typeface.BOLD
            val italicStyle = if (isBold) Typeface.BOLD_ITALIC else Typeface.ITALIC

            when (fontName.lowercase()) {
                "permanentmarker", "marker", "casual" -> Typeface.create("casual", style)
                "bebas", "bebas-bold" -> Typeface.create("sans-serif-condensed", boldStyle)
                "condensed" -> Typeface.create("sans-serif-condensed", style)
                "condensed-light" -> Typeface.create("sans-serif-condensed-light", style)
                "aileron" -> Typeface.create("sans-serif", style)
                "roboto-thin", "thin" -> Typeface.create("sans-serif-thin", style)
                "roboto-light", "light" -> Typeface.create("sans-serif-light", style)
                "roboto-black", "heavy" -> Typeface.create("sans-serif-black", style)
                "roboto-italic", "slant" -> Typeface.create("sans-serif", italicStyle)
                "serif-bold" -> Typeface.create(Typeface.SERIF, boldStyle)
                "serif-classic", "serif" -> Typeface.create(Typeface.SERIF, style)
                "serif-italic", "editorial" -> Typeface.create(Typeface.SERIF, italicStyle)
                "monospace", "mono" -> Typeface.create(Typeface.MONOSPACE, style)
                "mono-bold" -> Typeface.create(Typeface.MONOSPACE, boldStyle)
                "slab-mono", "typewriter" -> Typeface.create("serif-monospace", style)
                "cursive", "script" -> Typeface.create("cursive", style)
                "smallcaps", "caps" -> Typeface.create("sans-serif-smallcaps", style)
                else -> Typeface.create("sans-serif-medium", style)
            }
        }
        if (typefaceCache.size >= 64) {
            typefaceCache.clear()
        }
        typefaceCache[cacheKey] = resolved
        return resolved
    }

    private fun bakeText(
        item: OverlayItem,
        overlayScale: Float = 1.0f,
        displayWidth: Int = 0,
        displayHeight: Int = 0,
        currentBakedScale: Float = 0f,
        precomputedTargetScale: Float? = null
    ): BakedTextResult? {
        val textA = (item.textAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
        val fillTextColor = (item.textColorArgb and 0x00FFFFFF) or (textA shl 24)
        val maxTexDim = maxSupportedTextureSize()
        val maxTexPixels = maxTextTexPixels()

        val baseLayout = buildTextLayout(
            item = item,
            overrideWrapWidthPx = null,
            maxTexDim = maxTexDim,
            fillColor = fillTextColor,
            requestedScaleOverride = 1.0f
        ) ?: return null

        val targetScale = when {
            precomputedTargetScale != null -> precomputedTargetScale
            displayWidth > 0 && displayHeight > 0 -> {
                val maxSafeScale = ExportDecodePolicy.resolveSafeTextBakeScale(
                    requestedBakeScale = ExportDecodePolicy.MAX_TEXT_BAKE_SCALE,
                    unscaledBmpW = baseLayout.metrics.bmpW,
                    unscaledBmpH = baseLayout.metrics.bmpH,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                val desiredScale = ExportDecodePolicy.computeDynamicTextBakeScale(
                    unscaledBmpW = baseLayout.metrics.bmpW,
                    unscaledBmpH = baseLayout.metrics.bmpH,
                    overlayScale = overlayScale,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    cropLeft = item.cropLeft,
                    cropTop = item.cropTop,
                    cropRight = item.cropRight,
                    cropBottom = item.cropBottom,
                    baseBakeScale = bakeScale,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                ExportDecodePolicy.selectQuantizedTextBakeScale(
                    desiredScale = desiredScale,
                    currentBakedScale = currentBakedScale,
                    maxSafeScale = maxSafeScale
                )
            }
            else -> bakeScale
        }

        val built = buildTextLayout(
            item = item,
            overrideWrapWidthPx = null,
            maxTexDim = maxTexDim,
            fillColor = fillTextColor,
            requestedScaleOverride = targetScale,
            maxTexPixels = maxTexPixels,
            precomputedBaseLayout = baseLayout
        ) ?: return null

        val rawText = built.rawText
        val textPaint = built.textPaint
        val alignment = built.alignment
        val lineSpacingMultiplier = built.lineSpacingMultiplier
        val layout = built.layout
        val effScale = built.metrics.effScale
        val textW = built.metrics.textW
        val padX = built.metrics.padX
        val padY = built.metrics.padY
        val bmpW = built.metrics.bmpW
        val bmpH = built.metrics.bmpH

        val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 1. Label / Background Pill
        if (item.labelAlpha > 0.01f) {
            val labelA = (item.labelAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
            val labelColor = (item.labelColorArgb and 0x00FFFFFF) or (labelA shl 24)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = labelColor
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            val cornerRadius = 32f * effScale
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
        } else if (item.bgStyle == 1) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xCC000000.toInt()
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            val cornerRadius = 32f * effScale
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
        } else if (item.bgStyle == 2) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            val cornerRadius = 32f * effScale
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
        }

        val textPaintFlags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG

        // 2. Border / Stroke Outline (strictly invisible at 0% opacity or 0% thickness; thickness independent of opacity)
        if (TextBorderMath.isBorderVisible(item.borderAlpha, item.borderThickness)) {
            val borderColor = TextBorderMath.resolveBorderColorArgb(item.borderColorArgb, item.borderAlpha)
            val dynamicStrokeWidth = TextBorderMath.resolveBorderStrokeWidthPx(
                borderThickness = item.borderThickness,
                borderAlpha = item.borderAlpha,
                effScale = effScale
            )
            if (dynamicStrokeWidth > 0f) {
                val strokePaint = TextPaint(textPaintFlags).apply {
                    color = borderColor
                    textSize = textPaint.textSize
                    this.typeface = textPaint.typeface
                    letterSpacing = textPaint.letterSpacing
                    isFakeBoldText = textPaint.isFakeBoldText
                    style = Paint.Style.STROKE
                    strokeWidth = dynamicStrokeWidth
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                }
                val strokeLayout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, strokePaint, textW)
                    .setAlignment(alignment)
                    .setLineSpacing(0f, lineSpacingMultiplier)
                    .setIncludePad(true)
                    .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build()

                canvas.save()
                canvas.translate(padX.toFloat(), padY.toFloat())
                strokeLayout.draw(canvas)
                canvas.restore()
            }
        }

        // 3. Drop Shadow with dynamic radius up to 22f and (8f, 8f) offset
        if (item.shadowAlpha >= TextBorderMath.MIN_VISIBLE_EPSILON) {
            val shadowA = (item.shadowAlpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(1, 255)
            val shadowColor = (item.shadowColorArgb and 0x00FFFFFF) or (shadowA shl 24)
            val shadowRadius = ((item.shadowAlpha.coerceIn(0f, 1f) * 22f).coerceAtLeast(1f) * effScale).coerceAtMost(96f)
            textPaint.setShadowLayer(shadowRadius, 8f * effScale, 8f * effScale, shadowColor)
        }

        // 4. Draw primary text fill
        canvas.save()
        canvas.translate(padX.toFloat(), padY.toFloat())
        layout.draw(canvas)
        canvas.restore()

        return BakedTextResult(
            bitmap = bitmap,
            effScale = effScale,
            unscaledWidth = built.unscaledBmpW,
            unscaledHeight = built.unscaledBmpH
        )
    }

    private fun bakeSticker(item: OverlayItem): Bitmap? {
        if (item.mediaPath.isNotBlank()) {
            return bakeImage(item)
        }
        val glyph = item.text
        if (glyph.isEmpty()) return null

        val effScale = bakeScale.coerceIn(1.0f, 2.5f)
        val baseStickerDim = if (bakeScale > 1.05f) {
            LoadScalingPolicy.DEFAULT_PREVIEW_STICKER_DIM
        } else {
            activeHeavyLoadProfile.previewStickerMaxDim.coerceIn(
                LoadScalingPolicy.LOW_TIER_HEAVY_STICKER_DIM,
                LoadScalingPolicy.DEFAULT_PREVIEW_STICKER_DIM
            )
        }
        val size = (baseStickerDim * effScale).roundToInt().coerceIn(128, 1024)
        val dimRatio = size.toFloat() / 256f
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 170f * dimRatio
            textAlign = Paint.Align.CENTER
            setShadowLayer(14f * dimRatio, 0f, 6f * dimRatio, 0x55000000.toInt())
        }

        val maxGlyphWidth = size * 0.84f
        val measuredWidth = paint.measureText(glyph)
        if (measuredWidth > maxGlyphWidth && measuredWidth > 0f) {
            paint.textSize = (paint.textSize * (maxGlyphWidth / measuredWidth)).coerceAtLeast(24f)
        }

        val fontMetrics = paint.fontMetrics
        val center = size / 2f
        val baseline = center - (fontMetrics.descent + fontMetrics.ascent) / 2f
        canvas.drawText(glyph, center, baseline, paint)
        return bitmap
    }

    private fun bakeImage(item: OverlayItem): Bitmap? {
        val path = item.mediaPath
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.exists() || !file.canRead()) return null

        val boundsOpts = android.graphics.BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        android.graphics.BitmapFactory.decodeFile(path, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        // Scale max dimension cleanly with bakeScale (adaptive preview cap under heavy load, up to 2048px in 4K export)
        val maxTex = maxSupportedTextureSize()
        val maxImageDim = if (bakeScale > 1.05f) {
            (1024f * bakeScale.coerceIn(1.0f, 2.0f))
                .roundToInt()
                .coerceIn(1024, minOf(2048, maxTex))
        } else {
            activeHeavyLoadProfile.previewImageMaxDim.coerceIn(512, minOf(1024, maxTex))
        }
        var sampleSize = 1
        val maxDim = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        while (maxDim / (sampleSize * 2) >= maxImageDim) {
            sampleSize *= 2
        }

        val decodeOpts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rawBitmap = android.graphics.BitmapFactory.decodeFile(path, decodeOpts) ?: return null

        // Respect EXIF orientation
        val orientation = try {
            val exif = ExifInterface(path)
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        }

        val oriented = if (!matrix.isIdentity) {
            val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
            if (rotated != rawBitmap) {
                rawBitmap.recycle()
            }
            rotated
        } else {
            rawBitmap
        }

        // Clamp final dimension <= maxImageDim if still slightly over
        val curMax = maxOf(oriented.width, oriented.height)
        if (curMax > maxImageDim) {
            val scale = maxImageDim.toFloat() / curMax.toFloat()
            val finalW = (oriented.width * scale).roundToInt().coerceAtLeast(1)
            val finalH = (oriented.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(oriented, finalW, finalH, true)
            if (scaled != oriented) {
                oriented.recycle()
            }
            return scaled
        }
        return oriented
    }

    /**
     * Computes target dimensions for PIP video frame extraction.
     * Live preview caps at 640px for smooth decode; offline export honors tier-appropriate [maxDimCap].
     */
    private fun computePipTargetDimensions(
        intrinsicWidth: Int,
        intrinsicHeight: Int,
        maxDimCap: Int = 640
    ): Pair<Int, Int> {
        val inW = if (intrinsicWidth > 0) intrinsicWidth else 640
        val inH = if (intrinsicHeight > 0) intrinsicHeight else 360
        val maxDim = maxDimCap.coerceIn(320, maxSupportedTextureSize())
        val cappedMax = minOf(maxOf(inW, inH), maxDim)
        val targetW: Int
        val targetH: Int
        if (inW >= inH) {
            targetW = cappedMax
            targetH = ((cappedMax.toLong() * inH.toLong()) / inW.toLong()).toInt().coerceAtLeast(16)
        } else {
            targetH = cappedMax
            targetW = ((cappedMax.toLong() * inW.toLong()) / inH.toLong()).toInt().coerceAtLeast(16)
        }
        return Pair(((targetW / 2) * 2).coerceAtLeast(16), ((targetH / 2) * 2).coerceAtLeast(16))
    }

    /**
     * Extracts a scaled video frame from the thread-safe bounded retriever pool.
     * - Live preview prefers 640px all-intra proxy when available.
     * - Offline export ([preferOriginalSource] = true) prefers original high-res source media,
     *   falling back to proxy only if original decode fails.
     */
    private fun extractScaledVideoFrame(
        path: String,
        targetSourceUs: Long,
        targetW: Int,
        targetH: Int,
        preferKeyframeFastPath: Boolean,
        preferOriginalSource: Boolean = false
    ): Bitmap? {
        if (path.isEmpty()) return null
        val store = proxyStore ?: defaultProxyStore
        val proxyPath = store?.getReadyProxyPath(path)
        val primaryPath = if (preferOriginalSource || proxyPath == null) path else proxyPath
        val secondaryPath = if (primaryPath == path) proxyPath else path
        val usingProxyPrimary = (primaryPath == proxyPath && proxyPath != null)
        val effectiveOption = if (!usingProxyPrimary && preferKeyframeFastPath) {
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        } else {
            MediaMetadataRetriever.OPTION_CLOSEST
        }

        val safeUs = targetSourceUs.coerceAtLeast(0L)
        var bmp = retrieverPool.decodeFrame(
            path = primaryPath,
            targetSourceUs = safeUs,
            option = effectiveOption,
            targetW = targetW,
            targetH = targetH
        )
        // On some codecs / near clip tails, OPTION_CLOSEST returns null; retry with OPTION_CLOSEST_SYNC
        // so Video PIP layers never silently vanish during offline export.
        if (bmp == null && effectiveOption != MediaMetadataRetriever.OPTION_CLOSEST_SYNC) {
            bmp = retrieverPool.decodeFrame(
                path = primaryPath,
                targetSourceUs = safeUs,
                option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                targetW = targetW,
                targetH = targetH
            )
        }
        if (bmp == null && secondaryPath != null && secondaryPath != primaryPath) {
            val fallbackOption = if (preferKeyframeFastPath && !preferOriginalSource) {
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            } else {
                MediaMetadataRetriever.OPTION_CLOSEST
            }
            bmp = retrieverPool.decodeFrame(
                path = secondaryPath,
                targetSourceUs = safeUs,
                option = fallbackOption,
                targetW = targetW,
                targetH = targetH
            )
            if (bmp == null && fallbackOption != MediaMetadataRetriever.OPTION_CLOSEST_SYNC) {
                bmp = retrieverPool.decodeFrame(
                    path = secondaryPath,
                    targetSourceUs = safeUs,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    targetW = targetW,
                    targetH = targetH
                )
            }
        }
        return bmp
    }

    /**
     * Dynamic frame-accurate video overlay texture retrieval.
     * - Quantizes to effectiveFps buckets so texture only updates when frame advances.
     * - Offline Export: Synchronously extracts exact full-resolution frame at targetSourceUs (OPTION_CLOSEST),
     *   supporting up to 60fps matching [exportFpsOverride].
     * - Live Preview: Non-blocking background decode on pipDecodeExecutor with zero GL thread allocations (Rule R10).
     */
    fun getOrUpdateVideoTexture(
        item: OverlayItem,
        timelineUs: Long,
        isSynchronous: Boolean = false,
        exportFpsOverride: Int = 0,
        exportMaxDimOverride: Int = 0
    ): CachedOverlayTex? {
        if (item.mediaPath.isEmpty()) return null
        drainPendingPruneOnGlThread(item.id)
        val localUs = (timelineUs - item.startUs).coerceAtLeast(0L)
        val speedVal = if (item.speed > 0f) item.speed.toDouble() else 1.0
        val rawSourceUs = item.sourceInUs + (localUs.toDouble() * speedVal).toLong()
        val targetSourceUs = if (item.naturalDurationUs > 0L) {
            rawSourceUs.coerceIn(0L, (item.naturalDurationUs - 1_000L).coerceAtLeast(0L))
        } else {
            rawSourceUs.coerceAtLeast(0L)
        }
        val effectiveFps = resolveEffectivePipBucketFps(
            explicitFps = explicitPipUpdateFps,
            targetStreamFps = activeFrameBudget.targetStreamFps,
            isSynchronous = isSynchronous,
            exportFpsOverride = exportFpsOverride
        )
        val bucketStepUs = 1_000_000L / effectiveFps.toLong()
        val frameBucket = targetSourceUs / bucketStepUs

        if (isSynchronous) {
            // Offline Export: 100% frame-accurate synchronous decode at full export tier resolution
            val state = videoStates.getOrPut(item.id) { VideoPipState(item.id) }
            if (state.currentBucket != frameBucket || state.texEntry.texId == 0 || state.mediaPath != item.mediaPath) {
                state.mediaPath = item.mediaPath
                val maxExportDim = if (exportMaxDimOverride > 0) exportMaxDimOverride else defaultExportPipMaxDim
                val (targetW, targetH) = computePipTargetDimensions(
                    intrinsicWidth = item.intrinsicWidth,
                    intrinsicHeight = item.intrinsicHeight,
                    maxDimCap = maxExportDim
                )
                val bmp = extractScaledVideoFrame(
                    path = item.mediaPath,
                    targetSourceUs = targetSourceUs,
                    targetW = targetW,
                    targetH = targetH,
                    preferKeyframeFastPath = false,
                    preferOriginalSource = true
                )
                if (bmp != null && !bmp.isRecycled) {
                    val w = bmp.width
                    val h = bmp.height
                    if (w <= 0 || h <= 0) {
                        bmp.recycle()
                    } else {
                        val targetTexId = if (state.texEntry.texId > 0) {
                            state.texEntry.texId
                        } else {
                            GLES20.glGenTextures(1, tempTexIds, 0)
                            tempTexIds[0]
                        }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTexId)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        bmp.recycle()

                        state.texEntry.texId = targetTexId
                        state.texEntry.width = w
                        state.texEntry.height = h
                        state.currentBucket = frameBucket
                        pruneToBudget(item.id)
                    }
                }
            }
            if (state.texEntry.texId > 0) {
                state.texEntry.lastUsedNs = ++accessCounter
                return state.texEntry
            }
            return null
        }

        // Live Preview: Sequential MediaCodec -> SurfaceTexture -> zero-CPU GPU OES-to-2D blit,
        // with adaptive multi-layer HW/SW budgeting, cooperative SW concurrency pacing, and
        // non-blocking RetrieverPool fallback.
        if (isReleased) return null

        // O(1) Fast Path: beginFrame() already created/dispatched/batched-blitted this PIP for
        // the current frame — skip duplicate requestTarget() and avoid mid-pass glGetIntegerv stalls.
        // Exception: if Direct OES just disabled mid-frame while a latched OES frame has no 2D texture
        // yet, fall through so we blit it into a real GL_TEXTURE_2D immediately (zero blank frames).
        val existingFastState = videoStates[item.id]
        if (existingFastState != null &&
            existingFastState.lastBatchedFrameSeq == currentFrameSeq &&
            !existingFastState.streamDisabled &&
            existingFastState.mediaPath == item.mediaPath &&
            existingFastState.streamDecoder != null &&
            !existingFastState.streamDecoder!!.isFailed &&
            !(existingFastState.hasLatchedOesFrame && existingFastState.texEntry.texId <= 0)
        ) {
            if (existingFastState.texEntry.texId > 0) {
                existingFastState.texEntry.lastUsedNs = ++accessCounter
                return existingFastState.texEntry
            }
            return null
        }

        val glActive = hasCurrentGlContext()
        refreshActiveFrameBudgetIfNeeded(activeFramePipCount.coerceAtLeast(1))
        val budget = activeFrameBudget
        val nowElapsedMs = SystemClock.elapsedRealtime()
        if (glActive) {
            drainRetiredOesTexturesOnGlThread(glActive = true)
            reclaimIdleStreamsIfNeeded(nowElapsedMs, budget.idleReleaseMs, glActive = true, protectedItemId = item.id)
        }
        val state = ensureVideoPipStateAndStream(item, budget, nowElapsedMs, glActive)

        // Primary Live Preview Path: Sequential MediaCodec streaming directly to GPU SurfaceTexture
        if (glActive && !state.streamDisabled) {
            val streamDec = state.streamDecoder
            if (streamDec != null && !streamDec.isFailed) {
                // Lock-free target timestamp update (zero allocations, zero GL stall)
                streamDec.requestTarget(targetSourceUs, scrubMode = isScrubOrFlingFrame)

                // Latch newest decoded GPU frame via fast OES -> GL_TEXTURE_2D FBO blit (when 2D is requested)
                val pendingCount = state.pendingSurfaceFrames.get()
                val needsInitial2dFallbackBlit = state.hasLatchedOesFrame && state.texEntry.texId <= 0
                if ((pendingCount > 0 || needsInitial2dFallbackBlit) && (needsInitial2dFallbackBlit || !(
                        !isActivelyPlayingFrame && streamDec.isPaused && streamDec.isFrozenAtPausedTarget &&
                            state.hasDisplayedAnyFrame && streamDec.lastBlittedPtsUs == streamDec.lastRenderedPtsUs
                        ))
                ) {
                    val st = state.surfaceTexture
                    val oesId = state.oesTexId
                    if (st != null && oesId > 0) {
                        try {
                            val drained = if (pendingCount > 0) drainPendingSurfaceFrames(state, st) else 0
                            if (drained > 0 || needsInitial2dFallbackBlit) {
                                st.getTransformMatrix(state.stMatrix)
                                val srcW = if (streamDec.displayWidth > 0) streamDec.displayWidth else item.intrinsicWidth
                                val srcH = if (streamDec.displayHeight > 0) streamDec.displayHeight else item.intrinsicHeight
                                val (dstW, dstH) = PipDecodePolicy.computeAdaptivePreviewDims(
                                    intrinsicWidth = srcW,
                                    intrinsicHeight = srcH,
                                    maxDimCap = budget.previewMaxDim,
                                    maxGlTextureSize = maxSupportedTextureSize()
                                )
                                val prevTexId = state.texEntry.texId
                                val prevW = state.texEntry.width
                                val prevH = state.texEntry.height
                                val targetTexId = ensureReusable2dTexture(state.texEntry, dstW, dstH)
                                val blitted = targetTexId > 0 && oesBlitter.blit(oesId, state.stMatrix, targetTexId, dstW, dstH)
                                // PipOesBlitter.blit() unbinds GL_TEXTURE_EXTERNAL_OES and touches raw FBO/program;
                                // always resync GlStateCache immediately so mid-batch draws never skip rebinding.
                                notifyDirectGlStateMutated(fullReset = false)
                                if (blitted) {
                                    state.texEntry.texId = targetTexId
                                    state.texEntry.width = dstW
                                    state.texEntry.height = dstH
                                    state.currentBucket = frameBucket
                                    streamDec.lastBlittedPtsUs = streamDec.lastRenderedPtsUs
                                    if (prevTexId != targetTexId || prevW != dstW || prevH != dstH) {
                                        pruneProtectingActiveFrame(item.id)
                                    }
                                } else if (oesBlitter.isFailed) {
                                    releaseVideoStreamForState(state, glActive = true)
                                    state.streamDisabled = true
                                    failedStreamPipIds.add(item.id)
                                }
                            }
                        } catch (_: Throwable) {
                            // Ignore transient SurfaceTexture latch glitches; next frame recovers cleanly
                        }
                    }
                }

                if (state.texEntry.texId > 0) {
                    state.texEntry.lastUsedNs = ++accessCounter
                    return state.texEntry
                }
                return null
            }
        }

        // Fallback Live Preview Path (used only if MediaCodec stream is unavailable or in headless JVM tests)
        // Upload ready decoded bitmap on GL thread
        if (state.hasDirtyBitmap) {
            var bmpToUpload: Bitmap? = null
            var uploadedBucket = state.currentBucket
            synchronized(state.lock) {
                bmpToUpload = state.backBitmap
                uploadedBucket = state.pendingDecodedBucket
                state.backBitmap = null
                state.hasDirtyBitmap = false
            }
            if (bmpToUpload != null && !bmpToUpload!!.isRecycled) {
                val w = bmpToUpload!!.width
                val h = bmpToUpload!!.height
                if (w <= 0 || h <= 0) {
                    bmpToUpload!!.recycle()
                } else {
                    val targetTexId = if (state.texEntry.texId > 0) {
                        state.texEntry.texId
                    } else {
                        GLES20.glGenTextures(1, tempTexIds, 0)
                        tempTexIds[0]
                    }
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTexId)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmpToUpload, 0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                    bmpToUpload!!.recycle()

                    state.texEntry.texId = targetTexId
                    state.texEntry.width = w
                    state.texEntry.height = h
                    state.currentBucket = uploadedBucket
                    pruneProtectingActiveFrame(item.id)
                }
            }
        }

        // Guard against a stalled retriever thread wedging state.isDecoding forever
        if (state.isDecoding && state.decodeStartedAtMs > 0L && (nowElapsedMs - state.decodeStartedAtMs) > 2_500L) {
            state.isDecoding = false
        }

        // Trigger background retriever decoding if timestamp bucket advanced
        val nowMs = System.currentTimeMillis()
        val skipFailed = PipDecodePolicy.shouldSkipFailedBucket(
            failedBucket = state.lastFailedBucket,
            targetBucket = frameBucket,
            lastFailedAtMs = state.lastFailedAtMs,
            nowMs = nowMs
        )
        if (state.currentBucket != frameBucket && !state.isDecoding && !skipFailed) {
            val store = proxyStore ?: defaultProxyStore
            val hasProxy = store?.peekReadyProxyPath(item.mediaPath) != null
            state.useKeyframeFastPath = PipDecodePolicy.shouldUseKeyframeFastPath(
                isSynchronousExport = false,
                hasReadyProxy = hasProxy,
                lastBucket = state.currentBucket,
                targetBucket = frameBucket,
                lastDecodeDurationMs = state.lastDecodeDurationMs
            )
            state.targetBucket = frameBucket
            state.targetSourceUs = targetSourceUs
            state.decodeStartedAtMs = nowElapsedMs
            state.isDecoding = true
            try {
                pipDecodeExecutor.execute(state.decodeTask)
            } catch (_: Throwable) {
                state.isDecoding = false
            }
        }

        if (state.texEntry.texId > 0) {
            state.texEntry.lastUsedNs = ++accessCounter
            return state.texEntry
        }
        return null
    }

    private fun pruneProtectingActiveFrame(
        currentItemId: String,
        targetBudgetBytes: Long = maxByteBudget
    ) {
        if (currentTotalBytes() <= targetBudgetBytes) return
        if (activeFrameProtectedIds.isNotEmpty()) {
            if (currentItemId.isNotEmpty()) {
                activeFrameProtectedIds.add(currentItemId)
            }
            pruneToBudgetTarget(targetBudgetBytes, activeFrameProtectedIds)
        } else if (currentItemId.isNotEmpty()) {
            pruneToBudgetTarget(targetBudgetBytes, java.util.Collections.singleton(currentItemId))
        } else {
            pruneToBudgetTarget(targetBudgetBytes, emptySet())
        }
    }

    private fun ensureReusable2dTexture(entry: CachedOverlayTex, width: Int, height: Int): Int {
        val texId = if (entry.texId > 0) {
            entry.texId
        } else {
            GLES20.glGenTextures(1, tempTexIds, 0)
            tempTexIds[0]
        }
        if (texId <= 0) return 0
        if (entry.texId != texId || entry.width != width || entry.height != height) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                width,
                height,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null
            )
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
        return texId
    }

    override fun getTexture(item: OverlayItem): LayerTexture? = getOrBakeTexture(item)

    override fun getTexture(
        item: OverlayItem,
        overlayScale: Float,
        displayWidth: Int,
        displayHeight: Int
    ): LayerTexture? = getOrBakeTexture(
        item = item,
        overlayScale = overlayScale,
        displayWidth = displayWidth,
        displayHeight = displayHeight
    )

    override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture? {
        if (isReleased || item.mediaPath.isEmpty()) return null
        if (canUseDirectOesCompositing()) {
            val fastState = videoStates[item.id]
            if (fastState != null &&
                !fastState.streamDisabled &&
                fastState.mediaPath == item.mediaPath &&
                fastState.streamDecoder != null &&
                !fastState.streamDecoder!!.isFailed
            ) {
                if (fastState.lastBatchedFrameSeq == currentFrameSeq) {
                    if (fastState.hasLatchedOesFrame && fastState.oesLayerTex.texId > 0) {
                        return fastState.oesLayerTex
                    }
                    // During proxy hot-swap before first new OES frame arrives, hold previous 2D if any.
                    if (fastState.texEntry.texId > 0) {
                        fastState.texEntry.lastUsedNs = ++accessCounter
                        return fastState.texEntry
                    }
                    return null
                }
                // Non-batched live preview call: latch directly into OES without FBO blit.
                val glActive = hasCurrentGlContext()
                if (glActive) {
                    val dec = fastState.streamDecoder
                    val st = fastState.surfaceTexture
                    val oesId = fastState.oesTexId
                    if (dec != null && st != null && oesId > 0) {
                        val targetSourceUs = computePipSourceTargetUs(item, timelineUs)
                        dec.requestTarget(targetSourceUs, scrubMode = isScrubOrFlingFrame)
                        if (fastState.pendingSurfaceFrames.get() > 0 && !(
                                !isActivelyPlayingFrame && dec.isPaused && dec.isFrozenAtPausedTarget &&
                                    fastState.hasDisplayedAnyFrame && dec.lastBlittedPtsUs == dec.lastRenderedPtsUs
                                )
                        ) {
                            try {
                                if (drainPendingSurfaceFrames(fastState, st) > 0) {
                                    st.getTransformMatrix(fastState.oesLayerTex.stMatrix)
                                    val srcW = if (dec.displayWidth > 0) dec.displayWidth else item.intrinsicWidth
                                    val srcH = if (dec.displayHeight > 0) dec.displayHeight else item.intrinsicHeight
                                    fastState.oesLayerTex.texId = oesId
                                    fastState.oesLayerTex.width = if (srcW > 0) srcW else 640
                                    fastState.oesLayerTex.height = if (srcH > 0) srcH else 360
                                    fastState.hasLatchedOesFrame = true
                                    dec.lastBlittedPtsUs = dec.lastRenderedPtsUs
                                }
                            } catch (_: Throwable) {}
                        }
                        if (fastState.hasLatchedOesFrame && fastState.oesLayerTex.texId > 0) {
                            return fastState.oesLayerTex
                        }
                    }
                }
            }
        }
        return getOrUpdateVideoTexture(item, timelineUs, isSynchronous = false)
    }

    override fun releaseTexture(itemId: String) = remove(itemId)

    override fun releaseKind(kind: String) = clearKind(kind)

    fun clearKind(kind: String) {
        val deleteIds = IntArray(1)
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.kind.equals(kind, ignoreCase = true)) {
                if (entry.value.texId > 0) {
                    deleteIds[0] = entry.value.texId
                    GLES20.glDeleteTextures(1, deleteIds, 0)
                    entry.value.texId = 0
                }
                bakedDimensions.remove(entry.key)
                iterator.remove()
            }
        }
    }

    fun remove(itemId: String) {
        val glActive = hasCurrentGlContext()
        bakedDimensions.remove(itemId)
        val cached = cache.remove(itemId)
        if (cached != null && cached.texId > 0) {
            if (glActive) {
                tempTexIds[0] = cached.texId
                GLES20.glDeleteTextures(1, tempTexIds, 0)
            }
            cached.texId = 0
        }
        val vState = videoStates.remove(itemId)
        if (vState != null) {
            releaseVideoStreamForState(vState, glActive)
            if (vState.texEntry.texId > 0) {
                if (glActive) {
                    tempTexIds[0] = vState.texEntry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                }
                vState.texEntry.texId = 0
            }
            synchronized(vState.lock) {
                vState.removed = true
                vState.hasDirtyBitmap = false
                vState.backBitmap?.recycle()
                vState.backBitmap = null
            }
        }
    }

    fun clear() {
        val glActive = hasCurrentGlContext()
        oesBlitter.release(glActive)
        for (entry in cache.values) {
            if (entry.texId > 0) {
                if (glActive) {
                    tempTexIds[0] = entry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                }
                entry.texId = 0
            }
        }
        cache.clear()
        bakedDimensions.clear()

        for (vState in videoStates.values) {
            releaseVideoStreamForState(vState, glActive)
            if (vState.texEntry.texId > 0) {
                if (glActive) {
                    tempTexIds[0] = vState.texEntry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                }
                vState.texEntry.texId = 0
            }
            synchronized(vState.lock) {
                vState.removed = true
                vState.backBitmap?.recycle()
                vState.backBitmap = null
                vState.hasDirtyBitmap = false
            }
        }
        videoStates.clear()
        failedStreamPipIds.clear()
        pipScheduler.clear()
        releaseDetachedStreamDecoders()
        drainRetiredOesTexturesOnGlThread(glActive)
    }

    /**
     * Thread-safe immediate release of all active PIP MediaCodec streams and native retrievers,
     * safe to invoke from Main/Export threads without risking Main Thread ANR.
     */
    fun releaseActiveVideoCodecsOffGlThread() {
        releaseDetachedStreamDecoders()
        if (isMainThread()) {
            releaseCleanupExecutor.execute {
                try { retrieverPool.clearPool() } catch (_: Throwable) {}
            }
        } else {
            retrieverPool.clearPool()
        }
    }

    private fun isMainThread(): Boolean {
        return try {
            Looper.getMainLooper()?.thread === Thread.currentThread()
        } catch (_: Throwable) {
            false
        }
    }

    private fun releaseDetachedStreamDecoders() {
        val it = activeStreamDecoders.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            it.remove()
            try {
                entry.value.releaseAsync()
            } catch (_: Throwable) {}
        }
    }

    /**
     * Releases native PIP stream decoders, MediaMetadataRetriever instances, and pending video
     * bitmaps when the app moves to the background or starts export, while keeping the cache
     * reusable on resume.
     */
    fun suspendVideoDecoders() {
        releaseDetachedStreamDecoders()
        failedStreamPipIds.clear()
        if (isMainThread()) {
            releaseCleanupExecutor.execute {
                try { retrieverPool.clearPool() } catch (_: Throwable) {}
            }
        } else {
            retrieverPool.clearPool()
        }
        val glActive = hasCurrentGlContext()
        oesBlitter.release(glActive)
        for (vState in videoStates.values) {
            releaseVideoStreamForState(vState, glActive)
            if (vState.texEntry.texId > 0) {
                if (glActive) {
                    tempTexIds[0] = vState.texEntry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                }
                vState.texEntry.texId = 0
            }
            synchronized(vState.lock) {
                vState.removed = true
                vState.backBitmap?.recycle()
                vState.backBitmap = null
                vState.hasDirtyBitmap = false
            }
        }
        videoStates.clear()
        pipScheduler.clear()
        drainRetiredOesTexturesOnGlThread(glActive)
    }

    fun release() {
        isReleased = true
        MemoryPressureCoordinator.unregister(this)
        onFrameReady = null
        releaseDetachedStreamDecoders()
        val onMain = isMainThread()
        try {
            pipDecodeExecutor.shutdownNow()
            if (!onMain) {
                pipDecodeExecutor.awaitTermination(150L, TimeUnit.MILLISECONDS)
            }
        } catch (_: Throwable) {}
        synchronized(stThreadLock) {
            pipStHandler = null
            try {
                pipStThread?.quitSafely()
            } catch (_: Throwable) {}
            pipStThread = null
        }
        if (onMain) {
            releaseCleanupExecutor.execute {
                try { retrieverPool.release() } catch (_: Throwable) {}
            }
        } else {
            retrieverPool.release()
        }
        clear()
    }

    companion object {
        private const val LOOKAHEAD_WARM_WINDOW_US = 1_200_000L
        private const val MAX_SURFACE_DRAIN_PER_FRAME = 8

        private val DEFAULT_DEVICE_PROFILE = DeviceProfile(
            sdk = 30,
            totalRamMb = 4096L,
            isLowRam = false,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 4
        )

        private val releaseCleanupExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "FlowCut-OverlayCleanup").apply { isDaemon = true }
        }

        @Volatile
        var defaultProxyStore: ProxyStore? = null

        @Volatile
        var defaultMaxByteBudget: Long = 0L

        internal fun resolveAlignedByteBudget(): Long {
            val explicit = defaultMaxByteBudget
            if (explicit > 0L) return explicit
            return DeviceCapabilityStore.currentMatrix().qualityBudget.overlayTexBudgetMb * 1024L * 1024L
        }

        @Volatile
        var defaultPipUpdateFps: Int = 30

        @Volatile
        var defaultExportPipMaxDim: Int = 1080

        @Deprecated(
            message = "Read from DeviceCapabilityStore.currentProfile() / DeviceCapabilityStore.currentMatrix()",
            replaceWith = ReplaceWith(
                "com.flowcut.app.engine.perf.DeviceCapabilityStore.currentProfile()"
            )
        )
        var defaultDeviceProfile: DeviceProfile
            get() = com.flowcut.app.engine.perf.DeviceCapabilityStore.currentProfile()
            set(value) {
                com.flowcut.app.engine.perf.DeviceCapabilityStore.updateProfile(value)
            }

        @Volatile
        var defaultTier: Tier = Tier.MID

        @Volatile
        var defaultGovernorLevel: Level = Level.FULL

        val hwBudgetTracker: PipHardwareBudgetTracker = PipHardwareBudgetTracker()

        val liveHardwareBudgetCap: AtomicInteger = AtomicInteger(Int.MAX_VALUE)

        @Volatile
        var defaultPlaybackProfile: PipPlaybackProfile = PipDecodePolicy.DEFAULT_PLAYBACK_PROFILE

        /**
         * Resolves effective PiP frame-bucket cadence from [targetStreamFps] (up to 60fps on
         * HIGH/FLAGSHIP devices, conservative caps on LOW/single-VPU devices) instead of
         * hard-clamping preview buckets at 30fps.
         */
        internal fun resolveEffectivePipBucketFps(
            explicitFps: Int,
            targetStreamFps: Int,
            isSynchronous: Boolean = false,
            exportFpsOverride: Int = 0
        ): Int {
            if (isSynchronous && exportFpsOverride > 0) {
                return exportFpsOverride.coerceIn(15, 60)
            }
            val ceiling = targetStreamFps.coerceIn(10, 60)
            return if (explicitFps > 0) {
                minOf(explicitFps, ceiling).coerceAtLeast(10)
            } else {
                ceiling
            }
        }

        fun configureAdaptivePipProfile(device: DeviceProfile, budget: QualityBudget) {
            val matrix = DeviceCapabilityStore.updateProfile(device)
            defaultTier = budget.tier
            defaultMaxByteBudget = matrix.qualityBudget.overlayTexBudgetMb * 1024L * 1024L
            PreviewRenderer.activeInstance?.overlayTextureCache?.maxByteBudget = defaultMaxByteBudget
            defaultPlaybackProfile = PipDecodePolicy.resolvePlaybackProfile(matrix, budget.tier)
            hwBudgetTracker.reset()
            liveHardwareBudgetCap.set(Int.MAX_VALUE)
        }

        /**
         * Propagates runtime [QualityGovernor] thermal/memory/late-frame pressure into live
         * multi-layer PIP preview resolution, cadence, and SW concurrency caps.
         */
        fun updateGovernorLevel(level: Level) {
            defaultGovernorLevel = level
            com.flowcut.app.engine.perf.DeviceCapabilityStore.updateGovernorLevel(level)
        }

        /**
         * Called when a live PIP hardware `MediaCodec` encounters `ERROR_INSUFFICIENT_RESOURCE`
         * or `ERROR_RECLAIMED`. Immediately ratchets down runtime HW admission via
         * [hwBudgetTracker] so subsequent PIP layers route straight to cooperatively paced
         * software decode, with automatic cooldown-based recovery after sustained stable playback.
         */
        fun onHardwareDecoderExhausted() {
            val next = hwBudgetTracker.recordExhaustion(defaultPlaybackProfile.maxHardwareStreamDecoders)
            liveHardwareBudgetCap.set(next)
        }

        fun suspendDefaultVideoDecoders() {
            PreviewRenderer.activeInstance?.overlayTextureCache?.releaseActiveVideoCodecsOffGlThread()
        }

        fun defaultPipDecodeThreads(): Int =
            if (Runtime.getRuntime().availableProcessors() >= 4) 2 else 1

        fun pruneDefaultCache() {
            PreviewRenderer.activeInstance?.overlayTextureCache?.requestPrune()
        }

        fun requestRemoveFromDefaultCache(itemId: String) {
            PreviewRenderer.activeInstance?.overlayTextureCache?.requestRemove(itemId)
        }
    }
}

/**
 * Zero-allocation OpenGL ES 3.0 GPU-to-GPU blitter that copies an external OES video frame
 * (with its SurfaceTexture transform matrix) directly into a reusable GL_TEXTURE_2D overlay
 * texture, matching GLUtils.texImage2D top-down orientation for TransitionRenderer's overlay
 * shader pipeline.
 */
private class PipOesBlitter {
    private var initialized = false
    private var failed = false
    val isFailed: Boolean get() = failed
    private var program = 0
    private var uSTMatrixLoc = -1
    private var uOesTexLoc = -1
    private var vaoId = 0
    private var vboId = 0
    private var fboId = 0
    // 8-slot validated FBO attachment ring cache so up to 4+ simultaneous PIP textures achieve
    // a 100% cache hit rate after frame 1 and NEVER trigger synchronous glCheckFramebufferStatus
    // tile-GPU pipeline flushes on Mali/Adreno drivers.
    private val validatedTexIds = IntArray(8)
    private val validatedWs = IntArray(8)
    private val validatedHs = IntArray(8)
    private var validatedCursor = 0

    // Pre-allocated state save/restore buffers (Rule R10: zero allocation on hot draw path)
    private val savedFbo = IntArray(1)
    private val savedProgram = IntArray(1)
    private val savedViewport = IntArray(4)
    private val savedActiveTex = IntArray(1)
    private val savedTex2D = IntArray(1)
    private val savedVao = IntArray(1)
    private val tempIds = IntArray(1)
    private var batchActive = false

    private fun isAttachmentValidated(texId: Int, w: Int, h: Int): Boolean {
        var i = 0
        while (i < validatedTexIds.size) {
            if (validatedTexIds[i] == texId && validatedWs[i] == w && validatedHs[i] == h) {
                return true
            }
            i++
        }
        return false
    }

    private fun recordValidatedAttachment(texId: Int, w: Int, h: Int) {
        var i = 0
        while (i < validatedTexIds.size) {
            if (validatedTexIds[i] == texId) {
                validatedWs[i] = w
                validatedHs[i] = h
                return
            }
            i++
        }
        validatedTexIds[validatedCursor] = texId
        validatedWs[validatedCursor] = w
        validatedHs[validatedCursor] = h
        validatedCursor = (validatedCursor + 1) and 7
    }

    private fun clearValidatedAttachments() {
        var i = 0
        while (i < validatedTexIds.size) {
            validatedTexIds[i] = 0
            validatedWs[i] = 0
            validatedHs[i] = 0
            i++
        }
        validatedCursor = 0
    }

    private val invalidateAttachments = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)

    // NDC (x, y) -> OES pre-stMatrix (u, v)
    // FBO row v=0 (NDC y=-1) maps to Screen TOP in TransitionRenderer overlay shader (1.0 - aUV.y),
    // so NDC y=-1 samples OES v=1 (video TOP) and NDC y=+1 samples OES v=0 (video BOTTOM).
    private val quadData = floatArrayOf(
        -1.0f, -1.0f, 0.0f, 1.0f,
         1.0f, -1.0f, 1.0f, 1.0f,
        -1.0f,  1.0f, 0.0f, 0.0f,
         1.0f,  1.0f, 1.0f, 0.0f
    )

    private val vertexShaderEssl3 = """
        #version 300 es
        layout(location = 0) in vec2 aPos;
        layout(location = 1) in vec2 aTexCoord;
        uniform mat4 uSTMatrix;
        out vec2 vTexCoord;
        void main() {
            gl_Position = vec4(aPos, 0.0, 1.0);
            vTexCoord = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fragmentShaderEssl3 = """
        #version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        uniform samplerExternalOES uOesTex;
        in vec2 vTexCoord;
        out vec4 outColor;
        void main() {
            outColor = texture(uOesTex, vTexCoord);
        }
    """.trimIndent()

    // Fallback ESSL 1.00 shader for Android GPUs that lack GL_OES_EGL_image_external_essl3.
    private val vertexShaderEssl1 = """
        attribute vec2 aPos;
        attribute vec2 aTexCoord;
        uniform mat4 uSTMatrix;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = vec4(aPos, 0.0, 1.0);
            vTexCoord = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fragmentShaderEssl1 = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES uOesTex;
        varying vec2 vTexCoord;
        void main() {
            gl_FragColor = texture2D(uOesTex, vTexCoord);
        }
    """.trimIndent()

    private fun buildProgram(vsSrc: String, fsSrc: String, bindExplicitAttribs: Boolean): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        if (bindExplicitAttribs) {
            GLES30.glBindAttribLocation(prog, 0, "aPos")
            GLES30.glBindAttribLocation(prog, 1, "aTexCoord")
        }
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, tempIds, 0)
        if (tempIds[0] == 0) {
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun ensureInitialized(): Boolean {
        if (initialized) return true
        if (failed) return false
        var prog = buildProgram(vertexShaderEssl3, fragmentShaderEssl3, bindExplicitAttribs = false)
        if (prog == 0) {
            prog = buildProgram(vertexShaderEssl1, fragmentShaderEssl1, bindExplicitAttribs = true)
        }
        if (prog == 0) {
            failed = true
            return false
        }
        program = prog
        uSTMatrixLoc = GLES30.glGetUniformLocation(prog, "uSTMatrix")
        uOesTexLoc = GLES30.glGetUniformLocation(prog, "uOesTex")

        GLES30.glGenFramebuffers(1, tempIds, 0)
        fboId = tempIds[0]
        GLES30.glGenVertexArrays(1, tempIds, 0)
        vaoId = tempIds[0]
        GLES30.glGenBuffers(1, tempIds, 0)
        vboId = tempIds[0]

        val buf = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quadData)
                position(0)
            }

        GLES30.glGetIntegerv(GLES30.GL_VERTEX_ARRAY_BINDING, savedVao, 0)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadData.size * 4, buf, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 4 * 4, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 4 * 4, 2 * 4)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(savedVao[0])

        initialized = (program > 0 && fboId > 0 && vaoId > 0 && vboId > 0)
        if (!initialized) {
            release(glActive = true)
            failed = true
        }
        return initialized
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) return 0
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, tempIds, 0)
        if (tempIds[0] == 0) {
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    /**
     * Begins a multi-PIP batched GPU blit pass (called from [OverlayTextureCache.beginFrame]
     * immediately before [GlPassScope.runPass]).
     *
     * Performs only 2 state saves total for ALL 4 PIPs (instead of 32 per-frame GL queries)
     * and binds FBO, shader program, texture unit, and VAO once.
     */
    fun beginBatch(
        knownFboId: Int = -1,
        knownViewportW: Int = 0,
        knownViewportH: Int = 0
    ): Boolean {
        if (!ensureInitialized()) return false
        if (knownFboId >= 0 && knownViewportW > 0 && knownViewportH > 0) {
            savedFbo[0] = knownFboId
            savedViewport[0] = 0
            savedViewport[1] = 0
            savedViewport[2] = knownViewportW
            savedViewport[3] = knownViewportH
        } else {
            GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, savedFbo, 0)
            GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, savedViewport, 0)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(uOesTexLoc, 0)
        GLES30.glBindVertexArray(vaoId)
        batchActive = true
        return true
    }

    /**
     * Blits one PIP OES texture into its target 2D texture inside an active [beginBatch]/[endBatch]
     * pair with zero GL state queries and zero redundant shader/VAO/FBO switches.
     */
    fun blitInBatch(oesTexId: Int, stMatrix: FloatArray, dstTex2dId: Int, dstW: Int, dstH: Int): Boolean {
        if (!batchActive || oesTexId <= 0 || dstTex2dId <= 0 || dstW <= 0 || dstH <= 0) return false
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            dstTex2dId,
            0
        )
        val fboComplete = if (isAttachmentValidated(dstTex2dId, dstW, dstH)) {
            true
        } else {
            val complete = (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE)
            if (complete) {
                recordValidatedAttachment(dstTex2dId, dstW, dstH)
            }
            complete
        }
        if (!fboComplete) return false

        // Hint mobile TBDR GPUs (Adreno/Mali/PowerVR) to discard previous texture contents before
        // overwriting the full opaque quad, eliminating a DRAM tile load per PIP blit.
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateAttachments, 0)
        GLES30.glViewport(0, 0, dstW, dstH)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glUniformMatrix4fv(uSTMatrixLoc, 1, false, stMatrix, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        return true
    }

    /**
     * Finishes a batched multi-PIP blit pass and cleanly restores FBO and viewport bindings.
     */
    fun endBatch() {
        if (!batchActive) return
        batchActive = false
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            0,
            0
        )
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES30.glBindVertexArray(0)
        GLES30.glUseProgram(0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, savedFbo[0])
        GLES30.glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3])
    }

    fun blit(oesTexId: Int, stMatrix: FloatArray, dstTex2dId: Int, dstW: Int, dstH: Int): Boolean {
        if (oesTexId <= 0 || dstTex2dId <= 0 || dstW <= 0 || dstH <= 0) return false
        if (!ensureInitialized()) return false

        GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, savedFbo, 0)
        GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, savedProgram, 0)
        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, savedViewport, 0)
        GLES30.glGetIntegerv(GLES30.GL_ACTIVE_TEXTURE, savedActiveTex, 0)
        GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, savedTex2D, 0)
        GLES30.glGetIntegerv(GLES30.GL_VERTEX_ARRAY_BINDING, savedVao, 0)
        val wasBlend = GLES30.glIsEnabled(GLES30.GL_BLEND)
        val wasScissor = GLES30.glIsEnabled(GLES30.GL_SCISSOR_TEST)

        var ok = false
        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                dstTex2dId,
                0
            )
            // Validate FBO completeness only when a texture or its dimensions are first seen.
            val fboComplete = if (isAttachmentValidated(dstTex2dId, dstW, dstH)) {
                true
            } else {
                val complete = (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE)
                if (complete) {
                    recordValidatedAttachment(dstTex2dId, dstW, dstH)
                }
                complete
            }
            if (fboComplete) {
                GLES30.glViewport(0, 0, dstW, dstH)
                if (wasBlend) GLES30.glDisable(GLES30.GL_BLEND)
                if (wasScissor) GLES30.glDisable(GLES30.GL_SCISSOR_TEST)

                GLES30.glUseProgram(program)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                GLES30.glUniform1i(uOesTexLoc, 0)
                GLES30.glUniformMatrix4fv(uSTMatrixLoc, 1, false, stMatrix, 0)

                GLES30.glBindVertexArray(vaoId)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glBindVertexArray(0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                ok = true
            }
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                0,
                0
            )
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, savedFbo[0])
            GLES30.glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3])
            if (wasBlend) GLES30.glEnable(GLES30.GL_BLEND) else GLES30.glDisable(GLES30.GL_BLEND)
            if (wasScissor) GLES30.glEnable(GLES30.GL_SCISSOR_TEST) else GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glActiveTexture(savedActiveTex[0])
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, savedTex2D[0])
            GLES30.glBindVertexArray(savedVao[0])
            GLES30.glUseProgram(savedProgram[0])
        }
        return ok
    }

    fun release(glActive: Boolean) {
        if (glActive) {
            if (program > 0) GLES30.glDeleteProgram(program)
            if (fboId > 0) {
                tempIds[0] = fboId
                GLES30.glDeleteFramebuffers(1, tempIds, 0)
            }
            if (vaoId > 0) {
                tempIds[0] = vaoId
                GLES30.glDeleteVertexArrays(1, tempIds, 0)
            }
            if (vboId > 0) {
                tempIds[0] = vboId
                GLES30.glDeleteBuffers(1, tempIds, 0)
            }
        }
        program = 0
        fboId = 0
        vaoId = 0
        vboId = 0
        uSTMatrixLoc = -1
        uOesTexLoc = -1
        batchActive = false
        clearValidatedAttachments()
        initialized = false
        failed = false
    }
}

/**
 * Zero-allocation LayerTexture wrapper exposing a live PIP `GL_TEXTURE_EXTERNAL_OES` texture
 * and its 4x4 `SurfaceTexture.getTransformMatrix()` directly to `PipLayerRenderer` / `TransitionRenderer`.
 */
private class OesPipLayerTexture(
    override var texId: Int = 0,
    override var width: Int = 0,
    override var height: Int = 0,
    override val stMatrix: FloatArray = FloatArray(16)
) : LayerTexture {
    override val isExternalOes: Boolean get() = true
}

private class VideoPipState(
    val itemId: String,
    val texEntry: CachedOverlayTex = CachedOverlayTex(),
    val oesLayerTex: OesPipLayerTexture = OesPipLayerTexture(),
    @Volatile var mediaPath: String = "",
    @Volatile var intrinsicWidth: Int = 640,
    @Volatile var intrinsicHeight: Int = 360,
    var currentBucket: Long = -1L,
    var pendingDecodedBucket: Long = -1L,
    @Volatile var targetBucket: Long = -1L,
    @Volatile var targetSourceUs: Long = 0L,
    @Volatile var useKeyframeFastPath: Boolean = false,
    @Volatile var lastDecodeDurationMs: Long = 0L,
    @Volatile var lastFailedBucket: Long = -1L,
    @Volatile var lastFailedAtMs: Long = 0L,
    @Volatile var decodeStartedAtMs: Long = 0L,
    @Volatile var isDecoding: Boolean = false,
    @Volatile var hasDirtyBitmap: Boolean = false,
    @Volatile var removed: Boolean = false,
    var backBitmap: Bitmap? = null,
    val lock: Any = Any(),
    // Live preview sequential MediaCodec stream state
    var oesTexId: Int = 0,
    var surfaceTexture: SurfaceTexture? = null,
    var streamDecoder: PipVideoStreamDecoder? = null,
    var activeStreamPath: String = "",
    @Volatile var pendingSurfaceFrames: AtomicInteger = AtomicInteger(0),
    val stMatrix: FloatArray = FloatArray(16),
    @Volatile var hasLatchedOesFrame: Boolean = false,
    var lastAccessMs: Long = 0L,
    var lastBatchedFrameSeq: Long = -1L,
    var streamDisabled: Boolean = false,
    var streamFailedAtMs: Long = 0L,
    var streamRecoveryAttempts: Int = 0,
    var forceSoftwareStream: Boolean = false
) {
    var decodeTask: Runnable? = null
    val hasDisplayedAnyFrame: Boolean
        get() = hasLatchedOesFrame || texEntry.texId > 0
}

private class RetrieverPool(private val maxEntries: Int = 4) {
    private val entries = ArrayList<RetrieverEntry>(maxEntries)
    @Volatile
    private var released = false

    class RetrieverEntry(
        var path: String = "",
        val retriever: MediaMetadataRetriever = MediaMetadataRetriever().also {
            ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
        },
        var lastUsedTime: Long = 0L,
        val lock: Any = Any()
    )

    @Synchronized
    private fun acquireEntry(path: String): RetrieverEntry? {
        if (released || path.isEmpty()) return null
        val now = System.currentTimeMillis()
        val existing = entries.firstOrNull { it.path == path }
        if (existing != null) {
            existing.lastUsedTime = now
            return existing
        }
        if (entries.size < maxEntries) {
            val entry = RetrieverEntry(path, MediaMetadataRetriever().also {
                ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
            }, now)
            return try {
                entry.retriever.setDataSource(path)
                entries.add(entry)
                entry
            } catch (_: Throwable) {
                try {
                    entry.retriever.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
                } catch (_: Throwable) {}
                null
            }
        }
        val lru = entries.minByOrNull { it.lastUsedTime } ?: entries[0]
        synchronized(lru.lock) {
            return try {
                lru.retriever.setDataSource(path)
                lru.path = path
                lru.lastUsedTime = now
                lru
            } catch (_: Throwable) {
                // Failed setDataSource can leave the native MediaMetadataRetriever in a broken state
                // while lru.path still points at an older media file; evict and release it cleanly.
                lru.path = ""
                entries.remove(lru)
                try {
                    lru.retriever.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
                } catch (_: Throwable) {}
                null
            }
        }
    }

    /**
     * Thread-safely decodes a scaled frame using a per-entry lock so concurrent
     * pipDecodeExecutor threads never invoke JNI on the same MediaMetadataRetriever simultaneously.
     */
    fun decodeFrame(
        path: String,
        targetSourceUs: Long,
        option: Int,
        targetW: Int,
        targetH: Int
    ): Bitmap? {
        val entry = acquireEntry(path) ?: return null
        synchronized(entry.lock) {
            if (released || entry.path != path) return null
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    entry.retriever.getScaledFrameAtTime(targetSourceUs, option, targetW, targetH)
                        ?: entry.retriever.getFrameAtTime(targetSourceUs, option)
                } else {
                    entry.retriever.getFrameAtTime(targetSourceUs, option)
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    @Synchronized
    fun trimToMaxEntries(maxToKeep: Int) {
        val target = maxToKeep.coerceAtLeast(0)
        while (entries.size > target) {
            val lru = entries.minByOrNull { it.lastUsedTime } ?: break
            synchronized(lru.lock) {
                try {
                    lru.retriever.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
                } catch (_: Throwable) {}
            }
            entries.remove(lru)
        }
    }

    @Synchronized
    fun clearPool() {
        for (e in entries) {
            synchronized(e.lock) {
                try {
                    e.retriever.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
                } catch (_: Throwable) {}
            }
        }
        entries.clear()
    }

    @Synchronized
    fun release() {
        released = true
        clearPool()
    }
}

