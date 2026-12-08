package com.flowcut.app.engine

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.flowcut.app.engine.perf.CodecWatchdog
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.ResourceTracker
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs

/**
 * Fair FIFO concurrency gate shared across active software PIP stream decoders.
 *
 * Prevents 3–4 simultaneous software `MediaCodec` instances (each spawning 2–4 internal SIMD
 * threads) from saturating CPU cores and starving the Main UI Thread (ANR), Audio Thread, or
 * Main Video Preview. Supports lock-free fast-path permit resizing from the GL thread.
 */
internal class CooperativeSwDecodeGate(initialMaxPermits: Int = 1) {
    private val lock = ReentrantLock(true)
    private val slotAvailable = lock.newCondition()

    @Volatile
    private var maxPermits: Int = initialMaxPermits.coerceAtLeast(1)
    private var activePermits: Int = 0
    // Waiter count per PipSchedulePriority.rank (0=FAULT_ISOLATED, 1=STEADY, 2=LAGGING, 3=COLD_START)
    private val waitersByRank = IntArray(4)
    private var consecutivePriorityGrants: Int = 0

    fun updateMaxPermits(newMax: Int) {
        val clamped = newMax.coerceAtLeast(1)
        if (maxPermits == clamped) return
        lock.lock()
        try {
            maxPermits = clamped
            slotAvailable.signalAll()
        } finally {
            lock.unlock()
        }
    }

    fun tryAcquire(timeoutMs: Long, isCancelled: () -> Boolean): Boolean =
        tryAcquire(timeoutMs = timeoutMs, priority = PipSchedulePriority.STEADY_HEALTHY, isCancelled = isCancelled)

    fun tryAcquire(timeoutMs: Long, highPriority: Boolean, isCancelled: () -> Boolean): Boolean =
        tryAcquire(
            timeoutMs = timeoutMs,
            priority = if (highPriority) PipSchedulePriority.COLD_START else PipSchedulePriority.STEADY_HEALTHY,
            isCancelled = isCancelled
        )

    private fun hasHigherPriorityWaiter(rank: Int): Boolean {
        var r = rank + 1
        while (r < waitersByRank.size) {
            if (waitersByRank[r] > 0) return true
            r++
        }
        return false
    }

    private fun hasAnyHigherThanLowestWaiter(): Boolean {
        return waitersByRank[1] > 0 || waitersByRank[2] > 0 || waitersByRank[3] > 0
    }

    fun tryAcquire(
        timeoutMs: Long,
        priority: PipSchedulePriority,
        isCancelled: () -> Boolean
    ): Boolean {
        val rank = priority.rank.coerceIn(0, waitersByRank.size - 1)
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        lock.lock()
        waitersByRank[rank]++
        try {
            while (activePermits >= maxPermits ||
                (hasHigherPriorityWaiter(rank) && consecutivePriorityGrants < PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
            ) {
                if (isCancelled() || remainingNanos <= 0L) return false
                remainingNanos = slotAvailable.awaitNanos(remainingNanos)
            }
            if (isCancelled()) return false
            activePermits++
            if (rank >= PipSchedulePriority.LAGGING_HEALTHY.rank) {
                consecutivePriorityGrants++
            } else if (rank == PipSchedulePriority.STEADY_HEALTHY.rank && waitersByRank[0] > 0) {
                // Count steady healthy grants ahead of fault-isolated waiters so fault-isolated
                // layers still get periodic recovery turns without starving healthy layers.
                consecutivePriorityGrants++
            } else {
                consecutivePriorityGrants = 0
            }
            return true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } finally {
            if (waitersByRank[rank] > 0) {
                waitersByRank[rank]--
            }
            lock.unlock()
        }
    }

    fun release() {
        lock.lock()
        try {
            if (activePermits > 0) activePermits--
            if (hasAnyHigherThanLowestWaiter()) {
                slotAvailable.signalAll()
            } else {
                slotAvailable.signal()
            }
        } finally {
            lock.unlock()
        }
    }
}

/**
 * Dedicated non-blocking sequential MediaCodec video stream decoder for live PIP preview.
 *
 * Architectural goals:
 * - Decodes PIP frames sequentially via [MediaExtractor] + [MediaCodec] directly into a
 *   GPU [SurfaceTexture] (zero CPU Bitmap allocation, zero per-frame MediaMetadataRetriever
 *   GOP re-seeking, zero GLUtils.texImage2D stalls, zero Main-Thread work).
 * - Uses lock-free [AtomicLong] + [LockSupport.unpark] target updates so the GL draw thread
 *   never blocks or allocates (Rule R10).
 * - Protects Main Video Preview and UI responsiveness by honoring hardware decoder headroom
 *   (`allowHardware`), setting lower codec priority (`KEY_PRIORITY = 1`), bounding hardware
 *   `KEY_OPERATING_RATE`, cooperatively pacing software decode slices via [CooperativeSwDecodeGate],
 *   and lowering SW worker OS thread priority (`THREAD_PRIORITY_BACKGROUND`) so Main UI and Audio
 *   always preempt background PIP decoding.
 * - Reports real hardware codec exhaustion (`ERROR_INSUFFICIENT_RESOURCE` / `ERROR_RECLAIMED`)
 *   to the coordinator so remaining layers adapt immediately without repeatedly stalling the VPU.
 * - Releases native MediaCodec, MediaExtractor, Surface, and SurfaceTexture in strict reverse
 *   ownership order on worker exit to eliminate BufferQueue abandonment and codec leaks.
 */
internal class PipVideoStreamDecoder(
    val itemId: String,
    val mediaPath: String,
    private val surfaceTexture: SurfaceTexture,
    private val allowHardware: Boolean,
    initialMaxStreamFps: Int,
    initialPreviewMaxDim: Int = 540,
    private val swDecodeGate: CooperativeSwDecodeGate? = null,
    private val pendingSurfaceFrames: AtomicInteger? = null,
    private val onHardwareResourceExhausted: (() -> Unit)? = null,
    private val onPermanentlyFailed: (() -> Unit)? = null,
    val isUsingProxy: Boolean = false,
    private val scheduler: PipMultiLayerScheduler? = null,
    private val onResourcesClosed: (() -> Unit)? = null
) {
    private val requestedTargetUs = AtomicLong(-1L)
    private val workerParked = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val pauseGeneration = AtomicLong(0L)
    private val watchdogStallTripped = AtomicBoolean(false)

    @Volatile
    private var isOpeningCodec: Boolean = false

    private val decodeWatchdog = CodecWatchdog(
        name = "pip:$itemId",
        initialThresholdMs = CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS,
        onStall = { onWatchdogStallDetected() }
    )

    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    var isFrozenAtPausedTarget: Boolean = false
        private set

    @Volatile
    private var pausedTargetUs: Long = -1L

    @Volatile
    private var runtimeMaxStreamFps: Int = initialMaxStreamFps.coerceIn(10, 60)

    @Volatile
    private var runtimePreviewMaxDim: Int = initialPreviewMaxDim.coerceIn(320, 1080)

    @Volatile
    private var runtimeSwSliceBudgetMs: Long = 20L

    @Volatile
    private var runtimeForwardSeekThresholdUs: Long = PipDecodePolicy.DEFAULT_FORWARD_SEEK_THRESHOLD_US

    @Volatile
    private var runtimeActivePipCount: Int = 1

    @Volatile
    private var runtimeGovernorLevel: com.flowcut.app.engine.perf.Level = com.flowcut.app.engine.perf.Level.FULL

    @Volatile
    var isUsingHardwareCodec: Boolean = false
        private set

    @Volatile
    private var codecInitialized: Boolean = false

    val countsTowardHardwareBudget: Boolean
        get() = !isFailed && !released.get() && (isUsingHardwareCodec || (allowHardware && !codecInitialized))

    val isHighResUnproxiedSw: Boolean
        get() = !isFailed && !released.get() && codecInitialized && !isUsingHardwareCodec &&
            !isUsingProxy && maxOf(displayWidth, displayHeight) >= 1080

    val estimatedPixelsPerSec: Long
        get() {
            val w = if (displayWidth > 0) displayWidth else 640
            val h = if (displayHeight > 0) displayHeight else 360
            return w.toLong() * h.toLong() * nativeVideoFps.coerceIn(15, 60).toLong()
        }

    @Volatile
    var displayWidth: Int = 0
        private set

    @Volatile
    var displayHeight: Int = 0
        private set

    private var codedWidth: Int = 0
    private var codedHeight: Int = 0

    @Volatile
    var lastRenderedPtsUs: Long = -1L
        private set

    /** PTS most recently latched & blitted onto the GPU 2D texture on the GL thread. */
    @Volatile
    var lastBlittedPtsUs: Long = -1L

    /** True while timeline is actively scrubbing/flinging so PIP uses keyframe fast preview. */
    @Volatile
    var isScrubbing: Boolean = false
        private set

    /** True when [lastRenderedPtsUs] came from a scrub keyframe preview rather than an exact target frame. */
    @Volatile
    var lastRenderWasScrubKeyframeOnly: Boolean = false
        private set

    val hasDisplayedFrame: Boolean
        get() = lastRenderedPtsUs >= 0L

    val effectiveFrameDurationUs: Long
        get() = computeEffectiveFrameDurationUs()

    @Volatile
    var isFailed: Boolean = false
        private set

    /** True while this single PIP layer is isolated due to chronic decode overload/stall. */
    @Volatile
    var isFaultIsolated: Boolean = false
        private set

    /** Lock-free EMA per-frame decode time (ms) reported by [PipMultiLayerScheduler]. */
    @Volatile
    var lastEmaFrameDecodeMs: Long = 0L
        private set

    /** Owner overlay item ID (updated on split-segment stream handoff without tearing down codec). */
    @Volatile
    var ownerItemId: String = itemId
        private set

    private val requestGeneration = AtomicLong(0L)
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var videoTrackIndex: Int = -1
    private var videoFormat: MediaFormat? = null
    private var currentMime: String = ""
    private var frameDurationUs: Long = 33_333L
    private var nativeVideoFps: Int = 30
    private var mediaDurationUs: Long = -1L
    private var inputEos: Boolean = false
    private var outputEos: Boolean = false
    private var currentDecoderPtsUs: Long = -1L
    private var lastVideoPtsUs: Long = -1L
    private var lastSeenSyncPtsUs: Long = -1L
    private var lastScrubKeyframeSyncUs: Long = -1L
    private var estimatedGopUs: Long = 2_500_000L
    private var observedRealGop: Boolean = false
    private var noForwardSeekUntilUs: Long = -1L
    private var swFallbackUsed: Boolean = !allowHardware
    private var hwExhaustionReported: Boolean = false
    private var recoveryAttempts: Int = 0
    private var consecutiveZeroOutputPasses: Int = 0
    private var activeDecodeNoOutputMs: Long = 0L
    private var lastOutputProgressMs: Long = 0L
    private var lastSliceDecodedFrames: Int = 0

    private val bufferInfo = MediaCodec.BufferInfo()
    private val workerThread: Thread

    companion object {
        // Cached per-MIME software decoder names & HW capability probe results (queried off Main/GL thread).
        private val swDecoderNameCache = ConcurrentHashMap<String, String>()
        private val hwMaxInstancesByMimeCache = ConcurrentHashMap<String, Int>()
        private const val NO_SW_DECODER = "__NONE__"

        private fun lookupSoftwareDecoderName(mime: String): String? {
            val cached = swDecoderNameCache[mime]
            if (cached != null) return if (cached == NO_SW_DECODER) null else cached
            val found = try {
                val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
                var candidate: String? = null
                for (info in codecList.codecInfos) {
                    if (info.isEncoder) continue
                    val name = info.name
                    if (name.startsWith("c2.android.", ignoreCase = true) ||
                        name.startsWith("OMX.google.", ignoreCase = true)
                    ) {
                        if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                            candidate = name
                            break
                        }
                    }
                }
                candidate
            } catch (_: Throwable) {
                null
            }
            swDecoderNameCache[mime] = found ?: NO_SW_DECODER
            return found
        }

        private fun isHardwareSizeSupported(mime: String, width: Int, height: Int): Boolean {
            if (width <= 0 || height <= 0) return true
            return try {
                val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                for (info in codecList.codecInfos) {
                    if (info.isEncoder) continue
                    val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        info.isHardwareAccelerated
                    } else {
                        !info.name.startsWith("c2.android.", ignoreCase = true) &&
                            !info.name.startsWith("OMX.google.", ignoreCase = true)
                    }
                    if (!isHw) continue
                    if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                        val caps = info.getCapabilitiesForType(mime)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            hwMaxInstancesByMimeCache.putIfAbsent(mime, caps.maxSupportedInstances)
                        }
                        val vCaps = caps.videoCapabilities ?: return true
                        if (vCaps.isSizeSupported(width, height) || vCaps.isSizeSupported(height, width)) return true
                    }
                }
                false
            } catch (_: Throwable) {
                true
            }
        }

        private fun getCachedHwInstancesForMime(mime: String): Int {
            return hwMaxInstancesByMimeCache[mime] ?: Int.MAX_VALUE
        }
    }

    init {
        val shortId = if (itemId.length > 8) itemId.substring(0, 8) else itemId
        workerThread = Thread({ runDecodeLoop() }, "FlowCut-PipStream-$shortId").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
        }
        workerThread.start()
    }

    /**
     * Lock-free, zero-allocation runtime budget update safe to invoke once per frame from the GL thread.
     */
    fun updateRuntimeParams(
        maxStreamFps: Int,
        previewMaxDim: Int,
        swSliceBudgetMs: Long,
        forwardSeekThresholdUs: Long,
        activePipCount: Int = runtimeActivePipCount,
        governorLevel: com.flowcut.app.engine.perf.Level = runtimeGovernorLevel
    ) {
        runtimeMaxStreamFps = maxStreamFps.coerceIn(10, 60)
        runtimePreviewMaxDim = previewMaxDim.coerceIn(320, 1080)
        runtimeSwSliceBudgetMs = swSliceBudgetMs.coerceIn(10L, 40L)
        runtimeForwardSeekThresholdUs = forwardSeekThresholdUs.coerceAtLeast(500_000L)
        runtimeActivePipCount = activePipCount.coerceIn(1, PipDecodePolicy.MAX_CONCURRENT_PIP_LAYERS)
        runtimeGovernorLevel = governorLevel
    }

    /**
     * Lock-free, zero-allocation target timestamp update safe to invoke on the 60fps GL draw thread.
     */
    fun requestTarget(targetSourceUs: Long, scrubMode: Boolean = false) {
        if (released.get() || isFailed) return
        val safeUs = targetSourceUs.coerceAtLeast(0L)
        if (isPaused && !scrubMode) {
            val prevPausedUs = pausedTargetUs
            if (isFrozenAtPausedTarget && prevPausedUs >= 0L && abs(safeUs - prevPausedUs) <= 1_000L) {
                return
            }
            if (prevPausedUs >= 0L && abs(safeUs - prevPausedUs) > 1_000L) {
                // Discrete paused seek/jump: allow silent exact convergence to the new target.
                pausedTargetUs = safeUs
                isFrozenAtPausedTarget = false
                pauseGeneration.incrementAndGet()
                requestGeneration.incrementAndGet()
            }
        }
        val wasScrubbing = isScrubbing
        isScrubbing = scrubMode
        if (scrubMode && isPaused) {
            isPaused = false
            isFrozenAtPausedTarget = false
            pausedTargetUs = -1L
            pauseGeneration.incrementAndGet()
        }
        if (wasScrubbing && !scrubMode) {
            noForwardSeekUntilUs = -1L
            requestGeneration.incrementAndGet()
        }
        val effectiveFrameDurUs = computeEffectiveFrameDurationUs()
        val prev = requestedTargetUs.getAndSet(safeUs)
        if (PipDecodePolicy.shouldPreemptOnTargetUpdate(
                prevTargetUs = prev,
                newTargetUs = safeUs,
                frameDurationUs = effectiveFrameDurUs,
                forwardSeekThresholdUs = runtimeForwardSeekThresholdUs,
                isScrubbing = scrubMode
            )
        ) {
            requestGeneration.incrementAndGet()
        }
        val shouldWake = (wasScrubbing != scrubMode) || PipDecodePolicy.shouldWakeWorkerForTarget(
            prevTargetUs = prev,
            newTargetUs = safeUs,
            lastRenderedPtsUs = lastRenderedPtsUs,
            effectiveFrameDurUs = effectiveFrameDurUs,
            isScrubbing = scrubMode,
            isPaused = isPaused,
            lastRenderWasScrubKeyframeOnly = lastRenderWasScrubKeyframeOnly
        )
        if (shouldWake) {
            if (workerParked.compareAndSet(true, false)) {
                LockSupport.unpark(workerThread)
            }
        }
    }

    /**
     * Immediate atomic pause fence invoked when playback transitions PLAYING -> PAUSED.
     *
     * - If the PIP already displays an exact frame matching/near [targetSourceUs], freezes
     *   instantaneously so in-flight decode passes drop non-target frames and NEVER emit
     *   late-stopping frames after Pause.
     * - If the PIP was lagging far behind or cold-starting, allows silent convergence straight
     *   to the single exact paused frame (with zero intermediate stepping), then freezes.
     */
    fun pauseAt(targetSourceUs: Long) {
        if (released.get() || isFailed) return
        val safeUs = targetSourceUs.coerceAtLeast(0L)
        isScrubbing = false
        isPaused = true
        pausedTargetUs = safeUs
        val freezeNow = PipDecodePolicy.shouldFreezeImmediatelyOnPause(
            lastRenderedPtsUs = lastRenderedPtsUs,
            targetSourceUs = safeUs,
            frameDurationUs = computeEffectiveFrameDurationUs(),
            outputEos = outputEos,
            mediaDurationUs = mediaDurationUs,
            lastRenderWasScrubKeyframeOnly = lastRenderWasScrubKeyframeOnly
        )
        isFrozenAtPausedTarget = freezeNow
        pauseGeneration.incrementAndGet()
        requestedTargetUs.set(safeUs)
        if (!freezeNow) {
            requestGeneration.incrementAndGet()
            workerParked.set(false)
            LockSupport.unpark(workerThread)
        }
    }

    /**
     * Unfreezes a paused PIP decoder and resumes lockstep at [startSourceUs] when playback starts.
     * When the decoder is ALREADY synced on the exact frame at [startSourceUs] (from scrubbing or
     * pause), clears pause flags without redundantly waking the worker until playback advances.
     */
    fun resumePlayback(startSourceUs: Long) {
        if (released.get() || isFailed) return
        val safeUs = startSourceUs.coerceAtLeast(0L)
        val alreadySyncedAtStart = isReadyForPlaybackAt(safeUs)
        isScrubbing = false
        isPaused = false
        isFrozenAtPausedTarget = false
        pausedTargetUs = -1L
        noForwardSeekUntilUs = -1L
        pauseGeneration.incrementAndGet()
        requestedTargetUs.set(safeUs)
        if (alreadySyncedAtStart) {
            lastRenderWasScrubKeyframeOnly = false
            return
        }
        workerParked.set(false)
        LockSupport.unpark(workerThread)
    }

    /**
     * Cancels any stale scrub-mode work and immediately wakes the worker to decode
     * an exact frame at [targetSourceUs] for smooth synchronized playback start.
     *
     * Idempotent & non-disruptive:
     * - Returns immediately without waking the worker if [targetSourceUs] is already decoded.
     * - Does not interrupt an in-flight post-scrub decode pass already targeting [targetSourceUs].
     */
    fun prepareForPlayback(targetSourceUs: Long) {
        if (released.get() || isFailed) return
        val safeUs = targetSourceUs.coerceAtLeast(0L)
        val wasScrubbing = isScrubbing
        isScrubbing = false
        if (isReadyForPlaybackAt(safeUs)) {
            lastRenderWasScrubKeyframeOnly = false
            requestedTargetUs.set(safeUs)
            if (isPaused) {
                pausedTargetUs = safeUs
                isFrozenAtPausedTarget = true
            }
            return
        }
        val prevTargetUs = requestedTargetUs.get()
        if (!wasScrubbing && !isFrozenAtPausedTarget && prevTargetUs >= 0L && abs(prevTargetUs - safeUs) <= 15_000L) {
            // Post-scrub decode for this exact target is already in flight: do not interrupt it.
            requestedTargetUs.set(safeUs)
            if (workerParked.get()) {
                workerParked.set(false)
                LockSupport.unpark(workerThread)
            }
            return
        }
        if (isPaused) {
            pausedTargetUs = safeUs
            isFrozenAtPausedTarget = false
            pauseGeneration.incrementAndGet()
        }
        noForwardSeekUntilUs = -1L
        requestGeneration.incrementAndGet()
        requestedTargetUs.set(safeUs)
        workerParked.set(false)
        LockSupport.unpark(workerThread)
    }

    /**
     * Transfers logical ownership of a live healthy decoder stream across a split-segment cut
     * sharing the exact same media path, avoiding 150-300ms codec teardown/reopen glitches.
     */
    fun rebindOwnerItemId(newOwnerItemId: String) {
        if (newOwnerItemId.isEmpty() || newOwnerItemId == ownerItemId) return
        val oldId = ownerItemId
        ownerItemId = newOwnerItemId
        scheduler?.removeLayer(oldId)
    }

    /**
     * Lock-free readiness query: returns true when this PIP stream has decoded a frame
     * accurately matching [targetSourceUs] (including exact scrub keyframes / all-intra proxies),
     * or when this single layer is permanently failed/fault-isolated so it NEVER blocks
     * Main Clip + sibling PIP playback.
     */
    fun isReadyForPlaybackAt(targetSourceUs: Long): Boolean {
        if (released.get() || isFailed) return true
        if (!PipMultiLayerScheduler.isLayerEligibleForReadinessWait(
                isFailed = isFailed,
                isFaultIsolated = isFaultIsolated,
                streamDisabled = false
            )
        ) {
            return true
        }
        if (!codecInitialized || lastRenderedPtsUs < 0L) return false
        val safeUs = targetSourceUs.coerceAtLeast(0L)
        val effFrameDurUs = computeEffectiveFrameDurationUs()
        if (lastRenderWasScrubKeyframeOnly) {
            // A fast-scrub keyframe is already exact if it landed right on target (e.g. all-intra
            // proxy or keyframe boundary) or at confirmed EOS tail.
            val exactKeyframeTolUs = maxOf(effFrameDurUs, 40_000L)
            val exactHit = abs(lastRenderedPtsUs - safeUs) <= exactKeyframeTolUs ||
                (outputEos && safeUs >= lastRenderedPtsUs - effFrameDurUs)
            if (!exactHit) return false
        }
        return PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
            renderedOrBlittedPtsUs = lastRenderedPtsUs,
            targetSourceUs = safeUs,
            frameDurationUs = effFrameDurUs,
            outputEos = outputEos,
            mediaDurationUs = mediaDurationUs
        )
    }

    /**
     * Non-blocking release safe to call from GL, Main, or lifecycle threads.
     * The worker thread exits immediately and releases codec -> surface -> surfaceTexture
     * in strict reverse order so MediaCodec never renders to an abandoned SurfaceTexture.
     */
    fun releaseAsync() {
        if (released.compareAndSet(false, true)) {
            decodeWatchdog.stop()
            try {
                surfaceTexture.setOnFrameAvailableListener(null)
            } catch (_: Throwable) {}
            workerParked.set(false)
            LockSupport.unpark(workerThread)
        }
    }

    private fun onWatchdogStallDetected() {
        if (released.get() || isFailed) return
        watchdogStallTripped.set(true)
        isFaultIsolated = true
        val nowMs = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.nanoTime() / 1_000_000L }
        scheduler?.forceFaultIsolate(ownerItemId, nowMs)
        if (isUsingHardwareCodec || isOpeningCodec) {
            DeviceCapabilityStore.recordRuntimeFailure(
                com.flowcut.app.engine.perf.RuntimeFailureSignal.PIP_HW_DECODE_STALL
            )
            notifyHardwareResourceExhaustedOnce()
        }
        if (isOpeningCodec) {
            // OEM MediaCodec configure/start hung in JNI: fail stream immediately so preview
            // switches to fallback instead of keeping the PiP layer blank indefinitely.
            markPermanentlyFailed()
        }
        try { workerThread.interrupt() } catch (_: Throwable) {}
        workerParked.set(false)
        LockSupport.unpark(workerThread)
    }

    private fun watchdogThresholdForCurrentCodec(): Long =
        if (isUsingHardwareCodec) CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS else 4_000L

    private fun applyWorkerThreadPriority() {
        try {
            if (isUsingHardwareCodec) {
                // Slightly below normal so Main UI, Audio, and GL threads always take priority,
                // while still servicing HW codec output buffers promptly.
                Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE)
            } else {
                // Software MediaCodec performs heavy CPU SIMD work; background nice priority
                // guarantees zero Main Thread ANR and zero Audio Thread underruns.
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            }
        } catch (_: Throwable) {}
    }

    private fun runDecodeLoop() {
        try {
            try {
                Process.setThreadPriority(
                    if (allowHardware) Process.THREAD_PRIORITY_LESS_FAVORABLE
                    else Process.THREAD_PRIORITY_BACKGROUND
                )
            } catch (_: Throwable) {}

            if (!prepareExtractor()) {
                markPermanentlyFailed()
                return
            }

            // Respect per-MIME hardware support, instance limits, and offline chipset quirks.
            val quirks = DeviceCapabilityStore.currentQuirks()
            val checkW = if (codedWidth > 0) codedWidth else displayWidth
            val checkH = if (codedHeight > 0) codedHeight else displayHeight
            val canTryHardware = allowHardware && !swFallbackUsed &&
                !quirks.preferSoftwarePipDecode &&
                isHardwareSizeSupported(currentMime, checkW, checkH) &&
                getCachedHwInstancesForMime(currentMime) > PipDecodePolicy.RESERVED_MAIN_HW_DECODERS

            isOpeningCodec = true
            decodeWatchdog.start(
                if (canTryHardware) CodecWatchdog.PREVIEW_DECODE_STALL_THRESHOLD_MS else 4_000L
            )
            val opened = try {
                openCodec(preferHardware = canTryHardware)
            } finally {
                isOpeningCodec = false
                decodeWatchdog.stop()
            }
            if (!opened || isFailed) {
                markPermanentlyFailed()
                return
            }
            applyWorkerThreadPriority()

            while (!released.get() && !isFailed) {
                val targetUs = requestedTargetUs.get()
                if (targetUs < 0L || (isPaused && isFrozenAtPausedTarget && !isScrubbing)) {
                    parkUntilSignal()
                    continue
                }

                val effectiveFrameDurUs = computeEffectiveFrameDurationUs()
                val scrubActive = isScrubbing

                // Fast Scrubbing Path: decode keyframe-only preview and skip redundant same-GOP flushes
                // so 4 PIP streams never accumulate stale intermediate frame backlogs during fast drags.
                if (scrubActive) {
                    val scrubHoldTolUs = maxOf(effectiveFrameDurUs * 2L, 80_000L)
                    if (lastRenderedPtsUs >= 0L && abs(targetUs - lastRenderedPtsUs) <= scrubHoldTolUs) {
                        parkUntilSignal()
                        continue
                    }
                    runWithCooperativeGateIfSw {
                        if (seekForScrubKeyframe(targetUs)) {
                            decodeScrubKeyframe(targetUs)
                        }
                    }
                    // Park if target did not move while decoding this scrub keyframe.
                    if (requestedTargetUs.get() == targetUs && isScrubbing) {
                        parkUntilSignal()
                    }
                    continue
                }

                var action = PipDecodePolicy.decideStreamAction(
                    targetUs = targetUs,
                    lastRenderedPtsUs = lastRenderedPtsUs,
                    currentDecoderPtsUs = currentDecoderPtsUs,
                    frameDurationUs = effectiveFrameDurUs,
                    outputEos = outputEos,
                    lastVideoPtsUs = lastVideoPtsUs,
                    forwardSeekThresholdUs = runtimeForwardSeekThresholdUs
                )

                // Exiting fast scrub: never settle on a stale scrub keyframe if target is outside exact window.
                if (lastRenderWasScrubKeyframeOnly) {
                    val exactEnough = lastRenderedPtsUs >= 0L &&
                        PlaybackReadinessPolicy.isPipFrameReadyForPlayback(
                            renderedOrBlittedPtsUs = lastRenderedPtsUs,
                            targetSourceUs = targetUs,
                            frameDurationUs = effectiveFrameDurUs,
                            outputEos = outputEos,
                            mediaDurationUs = mediaDurationUs
                        )
                    if (exactEnough) {
                        lastRenderWasScrubKeyframeOnly = false
                    } else if (action == PipStreamAction.HOLD) {
                        action = if (currentDecoderPtsUs >= 0L &&
                            targetUs >= currentDecoderPtsUs &&
                            targetUs - currentDecoderPtsUs <= runtimeForwardSeekThresholdUs
                        ) {
                            PipStreamAction.DECODE_FORWARD
                        } else {
                            PipStreamAction.SEEK_AND_FLUSH
                        }
                    }
                }

                when (action) {
                    PipStreamAction.HOLD -> {
                        parkUntilSignal()
                    }
                    PipStreamAction.SEEK_AND_FLUSH -> {
                        val prevDecoderPtsUs = currentDecoderPtsUs
                        val isForwardLagSeek = prevDecoderPtsUs >= 0L && targetUs > prevDecoderPtsUs
                        if (isForwardLagSeek && PipDecodePolicy.shouldSuppressForwardLagSeek(
                                targetUs = targetUs,
                                currentDecoderPtsUs = prevDecoderPtsUs,
                                lastSeenSyncPtsUs = lastSeenSyncPtsUs,
                                estimatedGopUs = estimatedGopUs,
                                noForwardSeekUntilUs = noForwardSeekUntilUs
                            )
                        ) {
                            runWithCooperativeGateIfSw {
                                decodeUntilTarget(initialTargetUs = targetUs, fromSeek = false)
                            }
                        } else {
                            if (!isForwardLagSeek) {
                                noForwardSeekUntilUs = -1L
                            }
                            runWithCooperativeGateIfSw {
                                if (!seekAndFlush(targetUs, prevDecoderPtsUs, effectiveFrameDurUs)) {
                                    if (!attemptCodecRecovery(targetUs)) {
                                        markPermanentlyFailed()
                                    }
                                } else {
                                    decodeUntilTarget(initialTargetUs = targetUs, fromSeek = true)
                                }
                            }
                        }
                    }
                    PipStreamAction.DECODE_FORWARD -> {
                        val shouldLeapForward = observedRealGop &&
                            PipMultiLayerScheduler.shouldAttemptForwardSyncLeap(
                                targetUs = targetUs,
                                currentDecoderPtsUs = currentDecoderPtsUs,
                                lastSeenSyncPtsUs = lastSeenSyncPtsUs,
                                estimatedGopUs = estimatedGopUs,
                                noForwardSeekUntilUs = noForwardSeekUntilUs,
                                isUsingHardwareCodec = isUsingHardwareCodec,
                                isFaultIsolated = isFaultIsolated,
                                isPaused = isPaused,
                                isScrubbing = isScrubbing
                            )
                        if (shouldLeapForward) {
                            val prevDecoderPtsUs = currentDecoderPtsUs
                            runWithCooperativeGateIfSw {
                                if (seekAndFlush(targetUs, prevDecoderPtsUs, effectiveFrameDurUs)) {
                                    decodeUntilTarget(initialTargetUs = targetUs, fromSeek = true)
                                } else if (!attemptCodecRecovery(targetUs)) {
                                    markPermanentlyFailed()
                                }
                            }
                        } else {
                            runWithCooperativeGateIfSw {
                                decodeUntilTarget(initialTargetUs = targetUs, fromSeek = false)
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            if (!released.get()) {
                markPermanentlyFailed()
            }
        } finally {
            scheduler?.removeLayer(ownerItemId)
            closeAllNativeResources()
        }
    }

    private inline fun runWithCooperativeGateIfSw(block: () -> Unit) {
        val gate = if (!isUsingHardwareCodec) swDecodeGate else null
        val isColdStart = lastRenderedPtsUs < 0L
        val targetAtEntry = requestedTargetUs.get()
        val lagAtEntryUs = if (targetAtEntry >= 0L && currentDecoderPtsUs >= 0L) {
            (targetAtEntry - currentDecoderPtsUs).coerceAtLeast(0L)
        } else {
            0L
        }
        val nowBeforeWaitMs = SystemClock.elapsedRealtime()
        val priority = scheduler?.resolvePriority(
            itemId = ownerItemId,
            isColdStart = isColdStart,
            isPaused = isPaused,
            isScrubbing = isScrubbing,
            lagUs = lagAtEntryUs,
            frameDurationUs = computeEffectiveFrameDurationUs(),
            nowMs = nowBeforeWaitMs
        ) ?: if (isColdStart) PipSchedulePriority.COLD_START else PipSchedulePriority.STEADY_HEALTHY

        val shouldArmWatchdog = !isPaused || isScrubbing
        if (gate == null) {
            val sliceStartMs = nowBeforeWaitMs
            lastSliceDecodedFrames = 0
            if (shouldArmWatchdog) {
                decodeWatchdog.start(watchdogThresholdForCurrentCodec())
            }
            try {
                block()
            } finally {
                if (shouldArmWatchdog) {
                    decodeWatchdog.stop()
                }
            }
            handlePendingWatchdogStallIfNeeded()
            recordLayerSliceTelemetry(sliceStartMs, isColdStart)
            return
        }
        val waitTimeoutMs = when (priority) {
            PipSchedulePriority.COLD_START -> 90L
            PipSchedulePriority.LAGGING_HEALTHY -> 55L
            PipSchedulePriority.STEADY_HEALTHY -> 45L
            PipSchedulePriority.FAULT_ISOLATED -> 30L
        }
        if (!gate.tryAcquire(waitTimeoutMs, priority = priority) {
                released.get() || isFailed || (isPaused && isFrozenAtPausedTarget && !isScrubbing)
            }
        ) {
            // Another SW PIP is currently in its bounded slice; loop will re-read latest timeline clock.
            return
        }
        val sliceStartMs = SystemClock.elapsedRealtime()
        var ranSlice = false
        lastSliceDecodedFrames = 0
        try {
            if (isPaused && isFrozenAtPausedTarget && !isScrubbing) return
            ranSlice = true
            if (shouldArmWatchdog) {
                decodeWatchdog.start(watchdogThresholdForCurrentCodec())
            }
            try {
                block()
            } finally {
                if (shouldArmWatchdog) {
                    decodeWatchdog.stop()
                }
            }
        } finally {
            gate.release()
        }
        handlePendingWatchdogStallIfNeeded()
        if (ranSlice && !released.get() && !isFailed) {
            val sliceElapsedMs = (SystemClock.elapsedRealtime() - sliceStartMs).coerceAtLeast(0L)
            recordLayerSliceTelemetry(sliceStartMs, isColdStart)
            var cooldownMs = PipDecodePolicy.computeSwInterSliceCooldownMs(
                sliceElapsedMs = sliceElapsedMs,
                activePipCount = runtimeActivePipCount,
                isHighResUnproxied = !isUsingProxy && maxOf(displayWidth, displayHeight) >= 1080,
                isColdStart = isColdStart || lastRenderedPtsUs < 0L,
                isPaused = isPaused,
                isScrubbing = isScrubbing,
                governorLevel = runtimeGovernorLevel
            )
            if (isFaultIsolated && !isPaused && !isScrubbing && runtimeActivePipCount > 1) {
                // Fault-isolated layer yields extra breathing room so sibling healthy PIPs stay smooth.
                cooldownMs = maxOf(cooldownMs, 14L)
            }
            if (cooldownMs > 0L) {
                // Cooperative duty-cycle breather AFTER releasing swDecodeGate so out-of-process
                // media.swcodec SIMD threads never saturate 100% CPU and freeze Main UI / GL / Audio.
                LockSupport.parkNanos(cooldownMs * 1_000_000L)
            }
        }
    }

    private fun handlePendingWatchdogStallIfNeeded() {
        if (!watchdogStallTripped.compareAndSet(true, false)) return
        // Clear any interrupt flag raised by onWatchdogStallDetected before recovery/parking.
        Thread.interrupted()
        if (released.get() || isFailed) return
        val target = requestedTargetUs.get().coerceAtLeast(0L)
        if (!attemptCodecRecovery(target)) {
            markPermanentlyFailed()
        }
    }

    private fun recordLayerSliceTelemetry(sliceStartMs: Long, wasColdStart: Boolean) {
        val sched = scheduler ?: return
        if (isPaused || isScrubbing || released.get()) return
        val nowMs = SystemClock.elapsedRealtime()
        val elapsedMs = (nowMs - sliceStartMs).coerceAtLeast(1L)
        val liveTarget = requestedTargetUs.get()
        val lagUs = if (liveTarget >= 0L && lastRenderedPtsUs >= 0L) {
            (liveTarget - lastRenderedPtsUs).coerceAtLeast(0L)
        } else {
            0L
        }
        isFaultIsolated = sched.updateSliceTelemetry(
            itemId = ownerItemId,
            sliceElapsedMs = elapsedMs,
            framesDecoded = lastSliceDecodedFrames,
            lagUs = lagUs,
            nowMs = nowMs,
            activePipCount = runtimeActivePipCount,
            isColdStart = wasColdStart
        )
        lastEmaFrameDecodeMs = sched.getLayerEmaDecodeMs(ownerItemId)
    }

    private fun computeEffectiveFrameDurationUs(): Long {
        val capFps = runtimeMaxStreamFps
        val minIntervalForCapUs = if (capFps > 0) 1_000_000L / capFps.toLong() else 33_333L
        return maxOf(frameDurationUs, minIntervalForCapUs)
    }

    private fun parkUntilSignal() {
        if (released.get()) return
        val seenTarget = requestedTargetUs.get()
        val seenPauseGen = pauseGeneration.get()
        workerParked.set(true)
        // Store-load barrier: re-check target & pause generation after arming workerParked.
        if (released.get() || requestedTargetUs.get() != seenTarget || pauseGeneration.get() != seenPauseGen) {
            workerParked.set(false)
            return
        }
        LockSupport.parkNanos(250_000_000L)
        workerParked.set(false)
    }

    private fun markPermanentlyFailed() {
        isFailed = true
        onPermanentlyFailed?.invoke()
    }

    private fun notifyHardwareResourceExhaustedOnce() {
        if (!hwExhaustionReported) {
            hwExhaustionReported = true
            DeviceCapabilityStore.recordRuntimeFailure(
                com.flowcut.app.engine.perf.RuntimeFailureSignal.MULTI_PIP_CONTENTION
            )
            onHardwareResourceExhausted?.invoke()
        }
    }

    private fun isResourceExhaustionError(t: Throwable): Boolean {
        if (t is MediaCodec.CodecException) {
            val code = t.errorCode
            if (code == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
                code == MediaCodec.CodecException.ERROR_RECLAIMED
            ) {
                return true
            }
        }
        val msg = t.message ?: return false
        return msg.contains("INSUFFICIENT_RESOURCE", ignoreCase = true) ||
            msg.contains("RECLAIMED", ignoreCase = true) ||
            msg.contains("0xfffffff4", ignoreCase = true) ||
            msg.contains("-12")
    }

    private fun prepareExtractor(): Boolean {
        val file = File(mediaPath)
        if (!file.exists() || !file.canRead()) return false
        var createdExt: MediaExtractor? = null
        return try {
            val ext = MediaExtractor()
            createdExt = ext
            ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
            ext.setDataSource(mediaPath)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) {
                ext.release()
                ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
                return false
            }
            ext.selectTrack(track)
            extractor = ext
            createdExt = null
            videoTrackIndex = track

            val rawMime = format.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            if (rawMime.contains("dolby-vision", ignoreCase = true)) {
                currentMime = MediaFormat.MIMETYPE_VIDEO_HEVC
                format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
                try {
                    if (format.containsKey(MediaFormat.KEY_PROFILE)) format.setInteger(MediaFormat.KEY_PROFILE, 0)
                    if (format.containsKey(MediaFormat.KEY_LEVEL)) format.setInteger(MediaFormat.KEY_LEVEL, 0)
                } catch (_: Throwable) {}
            } else {
                currentMime = rawMime
            }

            val rawW = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
            val rawH = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
            val rot = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
            } else {
                0
            }
            if (rawW > 0 && rawH > 0) {
                codedWidth = rawW
                codedHeight = rawH
                if (rot == 90 || rot == 270) {
                    displayWidth = rawH
                    displayHeight = rawW
                } else {
                    displayWidth = rawW
                    displayHeight = rawH
                }
            }

            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                val fps = try {
                    format.getInteger(MediaFormat.KEY_FRAME_RATE)
                } catch (_: Throwable) {
                    try { format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() } catch (_: Throwable) { 0 }
                }
                if (fps in 1..240) {
                    nativeVideoFps = fps.coerceIn(15, 60)
                    frameDurationUs = 1_000_000L / fps.toLong()
                }
            }
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                try {
                    val d = format.getLong(MediaFormat.KEY_DURATION)
                    if (d > 0L) mediaDurationUs = d
                } catch (_: Throwable) {}
            }
            videoFormat = format
            true
        } catch (_: Throwable) {
            createdExt?.let { leaked ->
                try { leaked.release() } catch (_: Throwable) {}
                ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
            }
            false
        }
    }

    private fun openCodec(preferHardware: Boolean): Boolean {
        val ext = extractor ?: return false
        if (videoFormat == null) return false
        val targetMime = currentMime.ifEmpty { MediaFormat.MIMETYPE_VIDEO_AVC }

        if (surface == null) {
            // Do NOT call surfaceTexture.setDefaultBufferSize() before MediaCodec.configure():
            // MediaCodec is a native ANativeWindow producer that sets coded dimensions itself;
            // overriding default buffer size to downscaled/rotated dims causes blank OES frames
            // on Android 11 Unisoc/Mali OMX/C2 drivers.
            surface = try {
                Surface(surfaceTexture).also {
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.SURFACE, "pip:$itemId")
                }
            } catch (_: Throwable) {
                return false
            }
        }
        val decSurface = surface ?: return false

        var createdCodec: MediaCodec? = null
        var isHw = false
        var hwFailedWithResourcePressure = false

        // Pass 1: Hardware decoder with best-effort priority (1) and bounded operating rate so
        // Main Video (priority 0) ALWAYS wins hardware media resources on Android 11+ SoCs.
        // Directly enforce DeviceQuirks.preferSoftwarePipDecode regardless of caller flags.
        val quirks = DeviceCapabilityStore.currentQuirks()
        val effectivePreferHardware = preferHardware && !quirks.preferSoftwarePipDecode
        if (effectivePreferHardware) {
            try {
                val hwFormat = ext.getTrackFormat(videoTrackIndex)
                hwFormat.setString(MediaFormat.KEY_MIME, targetMime)
                try {
                    hwFormat.setInteger(MediaFormat.KEY_PRIORITY, 1)
                    if (!quirks.disableOperatingRateKey) {
                        hwFormat.setInteger(
                            MediaFormat.KEY_OPERATING_RATE,
                            PipDecodePolicy.computeEffectiveHardwareOperatingRate(nativeVideoFps, runtimeMaxStreamFps)
                        )
                    }
                    // Intentionally omit KEY_LOW_LATENCY=1 on secondary PIP HW decoders: enabling
                    // low-latency mode on 2–4 concurrent PIPs disables SoC VPU frame pipelining and
                    // stalls Main Clip's priority-0 decoder on Qualcomm/MediaTek/Exynos drivers.
                } catch (_: Throwable) {}
                val dec = MediaCodec.createDecoderByType(targetMime)
                createdCodec = dec
                ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                dec.configure(hwFormat, decSurface, null, 0)
                dec.start()
                isHw = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) dec.codecInfo.isHardwareAccelerated
                    else !dec.name.startsWith("c2.android.", ignoreCase = true) &&
                        !dec.name.startsWith("OMX.google.", ignoreCase = true)
                } catch (_: Throwable) {
                    true
                }
            } catch (t: Throwable) {
                if (isResourceExhaustionError(t)) hwFailedWithResourcePressure = true
                createdCodec?.let {
                    try { it.release() } catch (_: Throwable) {}
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                }
                createdCodec = null
            }

            // Pass 2: Clean hardware track format without vendor priority/rate hints
            if (createdCodec == null && !hwFailedWithResourcePressure) {
                try {
                    val cleanFormat = ext.getTrackFormat(videoTrackIndex)
                    cleanFormat.setString(MediaFormat.KEY_MIME, targetMime)
                    val dec = MediaCodec.createDecoderByType(targetMime)
                    createdCodec = dec
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    dec.configure(cleanFormat, decSurface, null, 0)
                    dec.start()
                    if (!quirks.disableOperatingRateKey) {
                        DeviceCapabilityStore.recordRuntimeFailure(
                            com.flowcut.app.engine.perf.RuntimeFailureSignal.OPERATING_RATE_CONFIGURE_FAILURE
                        )
                    }
                    isHw = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) dec.codecInfo.isHardwareAccelerated
                        else !dec.name.startsWith("c2.android.", ignoreCase = true) &&
                            !dec.name.startsWith("OMX.google.", ignoreCase = true)
                    } catch (_: Throwable) {
                        true
                    }
                } catch (t: Throwable) {
                    if (isResourceExhaustionError(t)) hwFailedWithResourcePressure = true
                    createdCodec?.let {
                        try { it.release() } catch (_: Throwable) {}
                        ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    }
                    createdCodec = null
                }
            }

            if (createdCodec == null && hwFailedWithResourcePressure) {
                notifyHardwareResourceExhaustedOnce()
            }
        }

        // Pass 3: Clean Software MediaCodec fallback (c2.android.* / OMX.google.*)
        // Omit KEY_LOW_LATENCY and KEY_PRIORITY: Android 11 (API 30) SW codecs on Unisoc/Mali
        // devices reject vendor/low-latency keys and throw IllegalArgumentException in configure().
        if (createdCodec == null) {
            val swName = lookupSoftwareDecoderName(targetMime)
            if (swName != null) {
                try {
                    val swFormat = ext.getTrackFormat(videoTrackIndex)
                    swFormat.setString(MediaFormat.KEY_MIME, targetMime)
                    val dec = MediaCodec.createByCodecName(swName)
                    createdCodec = dec
                    ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    dec.configure(swFormat, decSurface, null, 0)
                    dec.start()
                    isHw = false
                    swFallbackUsed = true
                } catch (_: Throwable) {
                    createdCodec?.let {
                        try { it.release() } catch (_: Throwable) {}
                        ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                    }
                    createdCodec = null
                }

                // Pass 4: Bare minimum MediaFormat SW retry (strips profile/level/vendor keys
                // that strict Android 11 C2 software decoders can reject on camera/WhatsApp clips).
                if (createdCodec == null) {
                    try {
                        val trackFmt = ext.getTrackFormat(videoTrackIndex)
                        val bareW = if (codedWidth > 0) codedWidth else displayWidth.coerceAtLeast(320)
                        val bareH = if (codedHeight > 0) codedHeight else displayHeight.coerceAtLeast(240)
                        val bareFormat = MediaFormat.createVideoFormat(targetMime, bareW, bareH)
                        if (trackFmt.containsKey("csd-0")) {
                            trackFmt.getByteBuffer("csd-0")?.let { bareFormat.setByteBuffer("csd-0", it) }
                        }
                        if (trackFmt.containsKey("csd-1")) {
                            trackFmt.getByteBuffer("csd-1")?.let { bareFormat.setByteBuffer("csd-1", it) }
                        }
                        if (trackFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                            bareFormat.setInteger(MediaFormat.KEY_ROTATION, trackFmt.getInteger(MediaFormat.KEY_ROTATION))
                        }
                        val dec = MediaCodec.createByCodecName(swName)
                        createdCodec = dec
                        ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                        dec.configure(bareFormat, decSurface, null, 0)
                        dec.start()
                        isHw = false
                        swFallbackUsed = true
                    } catch (_: Throwable) {
                        createdCodec?.let {
                            try { it.release() } catch (_: Throwable) {}
                            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
                        }
                        createdCodec = null
                    }
                }
            }
        }

        if (createdCodec == null) {
            return false
        }

        codec = createdCodec
        isUsingHardwareCodec = isHw
        codecInitialized = true
        inputEos = false
        outputEos = false
        currentDecoderPtsUs = -1L
        lastOutputProgressMs = SystemClock.elapsedRealtime()
        consecutiveZeroOutputPasses = 0
        activeDecodeNoOutputMs = 0L
        return true
    }

    private fun seekAndFlush(
        targetUs: Long,
        previousDecoderPtsUs: Long = -1L,
        effectiveFrameDurUs: Long = 33_333L
    ): Boolean {
        val ext = extractor ?: return false
        val dec = codec ?: return false
        return try {
            ext.seekTo(targetUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val landedSyncUs = ext.sampleTime
            if (landedSyncUs >= 0L) {
                lastSeenSyncPtsUs = landedSyncUs
                if (previousDecoderPtsUs >= 0L && targetUs > previousDecoderPtsUs &&
                    landedSyncUs <= previousDecoderPtsUs + effectiveFrameDurUs
                ) {
                    // Forward-lag seek landed on the same or earlier GOP sync frame: suppress
                    // further forward flushes until playhead crosses into the next GOP.
                    noForwardSeekUntilUs = targetUs + maxOf(estimatedGopUs, 2_500_000L)
                }
            }
            dec.flush()
            inputEos = false
            outputEos = false
            currentDecoderPtsUs = -1L
            lastScrubKeyframeSyncUs = -1L
            consecutiveZeroOutputPasses = 0
            activeDecodeNoOutputMs = 0L
            lastOutputProgressMs = SystemClock.elapsedRealtime()
            true
        } catch (t: Throwable) {
            if (isUsingHardwareCodec && isResourceExhaustionError(t)) {
                notifyHardwareResourceExhaustedOnce()
            }
            false
        }
    }

    /**
     * Seeks to the nearest previous sync keyframe for fast scrubbing.
     * Returns false (no-op) when the exact same sync keyframe is already displayed,
     * avoiding redundant hardware MediaCodec flushes at 60Hz during fast timeline drags.
     */
    private fun seekForScrubKeyframe(targetUs: Long): Boolean {
        val ext = extractor ?: return false
        val dec = codec ?: return false
        return try {
            ext.seekTo(targetUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val syncUs = ext.sampleTime
            if (syncUs >= 0L && syncUs == lastScrubKeyframeSyncUs && lastRenderedPtsUs >= 0L && !outputEos) {
                return false
            }
            if (syncUs >= 0L) {
                lastSeenSyncPtsUs = syncUs
                lastScrubKeyframeSyncUs = syncUs
            }
            dec.flush()
            inputEos = false
            outputEos = false
            currentDecoderPtsUs = -1L
            consecutiveZeroOutputPasses = 0
            lastOutputProgressMs = SystemClock.elapsedRealtime()
            true
        } catch (t: Throwable) {
            if (isUsingHardwareCodec && isResourceExhaustionError(t)) {
                notifyHardwareResourceExhaustedOnce()
            }
            false
        }
    }

    /**
     * Decodes and displays only the first keyframe after [seekForScrubKeyframe] so fast scrubbing
     * stays instant across 4 PIP layers and leaves zero stale frame backlog when Play is pressed.
     */
    private fun decodeScrubKeyframe(initialTargetUs: Long) {
        val ext = extractor ?: return
        val dec = codec ?: return
        val passStartMs = SystemClock.elapsedRealtime()
        val maxWaitMs = if (isUsingHardwareCodec) 24L else maxOf(runtimeSwSliceBudgetMs, 28L)
        val passGen = requestGeneration.get()
        try {
            while (!released.get() && !outputEos && !decodeWatchdog.isStalled && !watchdogStallTripped.get()) {
                if (!isScrubbing) return
                val liveTargetUs = requestedTargetUs.get()
                if (requestGeneration.get() != passGen &&
                    PlaybackReadinessPolicy.shouldPreemptStalePipDecode(
                        isScrubbing = true,
                        liveTargetUs = liveTargetUs,
                        passTargetUs = initialTargetUs,
                        currentDecoderPtsUs = currentDecoderPtsUs,
                        frameDurationUs = computeEffectiveFrameDurationUs(),
                        forwardSeekThresholdUs = runtimeForwardSeekThresholdUs
                    )
                ) {
                    return
                }
                var fed = 0
                while (fed < 4 && !inputEos && !released.get()) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val sampleSize = ext.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val sampleTimeUs = ext.sampleTime.coerceAtLeast(0L)
                            val flags = FrameSource.mapExtractorFlagsToCodecFlags(ext.sampleFlags)
                            dec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, flags)
                            ext.advance()
                        }
                    }
                    fed++
                }
                val outIdx = dec.dequeueOutputBuffer(bufferInfo, 2_500L)
                if (outIdx >= 0) {
                    decodeWatchdog.markProgress()
                    val ptsUs = bufferInfo.presentationTimeUs
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val hasPayload = bufferInfo.size > 0
                    if (isEos) outputEos = true
                    if (isEos && !hasPayload) {
                        dec.releaseOutputBuffer(outIdx, false)
                        return
                    }
                    currentDecoderPtsUs = ptsUs
                    if (ptsUs > lastVideoPtsUs) lastVideoPtsUs = ptsUs
                    consecutiveZeroOutputPasses = 0
                    lastOutputProgressMs = SystemClock.elapsedRealtime()
                    // Render fast keyframe unless already preempted by a newer scrub/play target.
                    val staleNow = !isScrubbing || (
                        requestGeneration.get() != passGen &&
                            PlaybackReadinessPolicy.shouldPreemptStalePipDecode(
                                isScrubbing = true,
                                liveTargetUs = requestedTargetUs.get(),
                                passTargetUs = initialTargetUs,
                                currentDecoderPtsUs = ptsUs,
                                frameDurationUs = computeEffectiveFrameDurationUs(),
                                forwardSeekThresholdUs = runtimeForwardSeekThresholdUs
                            )
                        )
                    if (staleNow) {
                        dec.releaseOutputBuffer(outIdx, false)
                    } else {
                        dec.releaseOutputBuffer(outIdx, true)
                        lastRenderedPtsUs = ptsUs
                        val liveTarget = requestedTargetUs.get()
                        val exactHit = liveTarget >= 0L && abs(ptsUs - liveTarget) <= computeEffectiveFrameDurationUs()
                        lastRenderWasScrubKeyframeOnly = !exactHit
                    }
                    return
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    decodeWatchdog.markProgress()
                    try { updateDisplayDimensionsFromOutputFormat(dec.outputFormat) } catch (_: Throwable) {}
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (SystemClock.elapsedRealtime() - passStartMs >= maxWaitMs) return
                }
            }
        } catch (t: Throwable) {
            if (isUsingHardwareCodec && isResourceExhaustionError(t)) {
                notifyHardwareResourceExhaustedOnce()
            }
        }
    }

    private fun decodeUntilTarget(initialTargetUs: Long, fromSeek: Boolean) {
        val ext = extractor ?: return
        val dec = codec ?: return
        val effectiveFrameDurUs = computeEffectiveFrameDurationUs()
        val halfFrameUs = (effectiveFrameDurUs / 2L).coerceAtLeast(8_000L)
        var targetUs = initialTargetUs
        var renderedIntermediateForSeek = false
        val passStartMs = SystemClock.elapsedRealtime()
        val passPauseGen = pauseGeneration.get()
        var preemptedByNewTarget = false
        // Software decoders yield after a tight adaptive slice budget so all 4 PIPs rotate fairly,
        // and fault-isolated layers receive tighter slices so they never monopolize the SW gate.
        val maxPassSliceMs = when {
            isUsingHardwareCodec -> 28L
            else -> scheduler?.computeAdaptiveSliceBudgetMs(
                baseSwSliceBudgetMs = runtimeSwSliceBudgetMs,
                itemId = ownerItemId,
                activePipCount = runtimeActivePipCount,
                isColdStart = lastRenderedPtsUs < 0L,
                isPaused = isPaused,
                governorLevel = runtimeGovernorLevel,
                nowMs = passStartMs
            ) ?: if (lastRenderedPtsUs < 0L) maxOf(runtimeSwSliceBudgetMs, 36L) else runtimeSwSliceBudgetMs
        }
        // When a SW slice has not yet produced any frame, allow completing the in-flight frame
        // up to this hard cap so a cooperative turn is never wasted with zero output progress.
        val swFirstFrameGraceMs = if (isFaultIsolated && lastRenderedPtsUs >= 0L) {
            maxOf(maxPassSliceMs, 18L)
        } else {
            maxOf(maxPassSliceMs, 36L)
        }
        var pendingOutIdx = -1
        var pendingOutPtsUs = -1L
        var eosEmptyRetries = 0
        var producedAnyOutput = false

        try {
            while (!released.get() && !outputEos && !decodeWatchdog.isStalled && !watchdogStallTripped.get()) {
                // Immediately honor pause freeze fence or scrub switch without presenting stale frames.
                if (isScrubbing || isFrozenAtPausedTarget ||
                    (isPaused && pauseGeneration.get() != passPauseGen)
                ) {
                    preemptedByNewTarget = true
                    break
                }
                val liveTargetUs = requestedTargetUs.get()
                if (liveTargetUs >= 0L && liveTargetUs != targetUs) {
                    if (PlaybackReadinessPolicy.shouldPreemptStalePipDecode(
                            isScrubbing = false,
                            liveTargetUs = liveTargetUs,
                            passTargetUs = targetUs,
                            currentDecoderPtsUs = currentDecoderPtsUs,
                            frameDurationUs = effectiveFrameDurUs,
                            forwardSeekThresholdUs = runtimeForwardSeekThresholdUs
                        )
                    ) {
                        preemptedByNewTarget = true
                        break
                    }
                    targetUs = liveTargetUs
                }

                // 1. Burst-feed input samples without blocking
                val maxFeedBatch = if (isUsingHardwareCodec) 8 else 6
                var fed = 0
                while (fed < maxFeedBatch && !inputEos && !released.get()) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val sampleSize = ext.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val sampleTimeUs = ext.sampleTime.coerceAtLeast(0L)
                            val sampleFlags = ext.sampleFlags
                            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                if (lastSeenSyncPtsUs >= 0L && sampleTimeUs > lastSeenSyncPtsUs) {
                                    estimatedGopUs = (sampleTimeUs - lastSeenSyncPtsUs)
                                        .coerceIn(33_333L, 10_000_000L)
                                    observedRealGop = true
                                }
                                lastSeenSyncPtsUs = sampleTimeUs
                                // In-stream forward keyframe leap: if the decoder is visibly lagging behind
                                // targetUs and the extractor just reached a fresh sync keyframe <= targetUs,
                                // drop stale queued frames in the codec pipeline and jump straight to it!
                                if (!isPaused && !isScrubbing && currentDecoderPtsUs >= 0L &&
                                    sampleTimeUs <= targetUs &&
                                    sampleTimeUs - currentDecoderPtsUs >= 200_000L &&
                                    targetUs - currentDecoderPtsUs >= 250_000L
                                ) {
                                    if (pendingOutIdx >= 0) {
                                        dec.releaseOutputBuffer(pendingOutIdx, false)
                                        pendingOutIdx = -1
                                    }
                                    dec.flush()
                                    val freshIdx = dec.dequeueInputBuffer(2_000L)
                                    if (freshIdx >= 0) {
                                        val freshBuf = dec.getInputBuffer(freshIdx)
                                        if (freshBuf != null) {
                                            freshBuf.clear()
                                            val freshSize = ext.readSampleData(freshBuf, 0)
                                            if (freshSize >= 0) {
                                                dec.queueInputBuffer(
                                                    freshIdx,
                                                    0,
                                                    freshSize,
                                                    sampleTimeUs,
                                                    FrameSource.mapExtractorFlagsToCodecFlags(sampleFlags)
                                                )
                                                ext.advance()
                                                currentDecoderPtsUs = sampleTimeUs
                                                fed++
                                                break
                                            }
                                        }
                                    }
                                    break
                                }
                            }
                            val flags = FrameSource.mapExtractorFlagsToCodecFlags(sampleFlags)
                            dec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, flags)
                            ext.advance()
                        }
                    }
                    fed++
                }

                // 2. Burst-drain all ready decoded output frames (tight wait once, then non-blocking 0us drain)
                var drainedCount = 0
                var shouldBreakOuter = false
                while (drainedCount < 8 && !released.get() && !outputEos) {
                    val waitUs = if (drainedCount == 0) {
                        if (inputEos) 2_000L else if (isUsingHardwareCodec) 2_500L else 1_000L
                    } else {
                        0L
                    }
                    val outIdx = dec.dequeueOutputBuffer(bufferInfo, waitUs)
                    if (outIdx >= 0) {
                        decodeWatchdog.markProgress()
                        drainedCount++
                        lastSliceDecodedFrames++
                        eosEmptyRetries = 0
                        producedAnyOutput = true
                        consecutiveZeroOutputPasses = 0
                        activeDecodeNoOutputMs = 0L
                        lastOutputProgressMs = SystemClock.elapsedRealtime()

                        val ptsUs = bufferInfo.presentationTimeUs
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val hasPayload = bufferInfo.size > 0
                        if (isEos) {
                            outputEos = true
                            if (hasPayload && ptsUs > lastVideoPtsUs) {
                                lastVideoPtsUs = ptsUs
                            } else if (pendingOutPtsUs > lastVideoPtsUs) {
                                lastVideoPtsUs = pendingOutPtsUs
                            }
                        }

                        if (isEos && !hasPayload) {
                            dec.releaseOutputBuffer(outIdx, false)
                            shouldBreakOuter = true
                            break
                        }

                        currentDecoderPtsUs = ptsUs
                        if (ptsUs > lastVideoPtsUs) {
                            lastVideoPtsUs = ptsUs
                        }

                        // Pause freeze fence: never release a frame to SurfaceTexture after an immediate pause freeze.
                        if (isFrozenAtPausedTarget || (isPaused && pauseGeneration.get() != passPauseGen)) {
                            dec.releaseOutputBuffer(outIdx, false)
                            preemptedByNewTarget = true
                            shouldBreakOuter = true
                            break
                        }

                        val latestTarget = requestedTargetUs.get().let { if (it >= 0L) it else targetUs }
                        targetUs = latestTarget

                        val atClipEnd = outputEos ||
                            (mediaDurationUs > 0L && ptsUs >= mediaDurationUs - effectiveFrameDurUs)

                        if (ptsUs >= targetUs - halfFrameUs || atClipEnd) {
                            // Discard any older queued intermediate frame and present the synchronized target frame.
                            if (pendingOutIdx >= 0) {
                                dec.releaseOutputBuffer(pendingOutIdx, false)
                                pendingOutIdx = -1
                            }
                            if (released.get() || isFrozenAtPausedTarget ||
                                (isPaused && pauseGeneration.get() != passPauseGen)
                            ) {
                                dec.releaseOutputBuffer(outIdx, false)
                                return
                            }
                            dec.releaseOutputBuffer(outIdx, true)
                            lastRenderedPtsUs = ptsUs
                            lastRenderWasScrubKeyframeOnly = false
                            if (isPaused) {
                                isFrozenAtPausedTarget = true
                            }
                            return
                        } else {
                            // Intermediate frame during seek catch-up or >1x playback:
                            // Present immediately on cold start (never blank) or slow playback seek,
                            // but NEVER present intermediate frames while paused (zero post-pause stepping).
                            val nowMs = SystemClock.elapsedRealtime()
                            val unconsumed = pendingSurfaceFrames?.get() ?: 0
                            val shouldShowPreviewKeyframe =
                                (!isPaused && lastRenderedPtsUs < 0L) ||
                                (!isPaused && fromSeek && !renderedIntermediateForSeek &&
                                    unconsumed < 2 && (nowMs - passStartMs) >= 20L)
                            if (shouldShowPreviewKeyframe) {
                                if (pendingOutIdx >= 0) {
                                    dec.releaseOutputBuffer(pendingOutIdx, false)
                                    pendingOutIdx = -1
                                }
                                if (released.get() || isFrozenAtPausedTarget ||
                                    (isPaused && pauseGeneration.get() != passPauseGen)
                                ) {
                                    dec.releaseOutputBuffer(outIdx, false)
                                    preemptedByNewTarget = true
                                    shouldBreakOuter = true
                                    break
                                }
                                dec.releaseOutputBuffer(outIdx, true)
                                lastRenderedPtsUs = ptsUs
                                renderedIntermediateForSeek = true
                            } else {
                                if (pendingOutIdx >= 0) {
                                    dec.releaseOutputBuffer(pendingOutIdx, false)
                                }
                                pendingOutIdx = outIdx
                                pendingOutPtsUs = ptsUs
                            }

                            // Yield bounded SW slice even while draining fast frames so other PIPs rotate fairly.
                            if (!isUsingHardwareCodec && (nowMs - passStartMs) >= maxPassSliceMs) {
                                shouldBreakOuter = true
                                break
                            }
                        }
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        decodeWatchdog.markProgress()
                        try {
                            val outFmt = dec.outputFormat
                            updateDisplayDimensionsFromOutputFormat(outFmt)
                        } catch (_: Throwable) {}
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                        continue
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (drainedCount > 0) {
                            // Drained all currently ready outputs; check slice budget before next feed cycle.
                            val elapsedMs = SystemClock.elapsedRealtime() - passStartMs
                            if (currentDecoderPtsUs >= 0L && elapsedMs >= maxPassSliceMs) {
                                shouldBreakOuter = true
                            }
                            break
                        }
                        val elapsedMs = SystemClock.elapsedRealtime() - passStartMs
                        if (inputEos) {
                            eosEmptyRetries++
                            if (eosEmptyRetries >= 15) {
                                outputEos = true
                                shouldBreakOuter = true
                            }
                        } else if (!producedAnyOutput) {
                            val zeroOutLimitMs = if (isUsingHardwareCodec) maxPassSliceMs else swFirstFrameGraceMs
                            if ((currentDecoderPtsUs >= 0L || !isUsingHardwareCodec) && elapsedMs >= zeroOutLimitMs) {
                                shouldBreakOuter = true
                            }
                        } else if (currentDecoderPtsUs >= 0L && elapsedMs >= maxPassSliceMs) {
                            shouldBreakOuter = true
                        }
                        break
                    }
                }
                if (shouldBreakOuter) break
            }

            // Track stall progress strictly by active decode slices (excluding gate wait / park time).
            if (!producedAnyOutput && !outputEos && !preemptedByNewTarget && !released.get()) {
                consecutiveZeroOutputPasses++
                activeDecodeNoOutputMs += (SystemClock.elapsedRealtime() - passStartMs).coerceAtLeast(1L)
                if (PipDecodePolicy.isStreamStalledForCodec(
                        consecutiveZeroOutputPasses = consecutiveZeroOutputPasses,
                        activeNoOutputMs = activeDecodeNoOutputMs,
                        isUsingHardwareCodec = isUsingHardwareCodec,
                        hasDisplayedFrame = lastRenderedPtsUs >= 0L
                    )
                ) {
                    if (pendingOutIdx >= 0) {
                        dec.releaseOutputBuffer(pendingOutIdx, false)
                        pendingOutIdx = -1
                    }
                    if (isUsingHardwareCodec) {
                        notifyHardwareResourceExhaustedOnce()
                    }
                    if (!attemptCodecRecovery(targetUs)) {
                        markPermanentlyFailed()
                    }
                    return
                }
            }

            // Present newest decoded frame held in pendingOutIdx respecting pause freeze fence & BufferQueue backpressure.
            if (pendingOutIdx >= 0 && !released.get()) {
                val pauseFrozenNow = isFrozenAtPausedTarget || (isPaused && pauseGeneration.get() != passPauseGen)
                val shouldPresent = !preemptedByNewTarget && !pauseFrozenNow &&
                    PipDecodePolicy.shouldPresentIntermediatePipFrame(
                        isPaused = isPaused,
                        isColdStart = lastRenderedPtsUs < 0L,
                        isOutputEos = outputEos,
                        pendingUnconsumedFrames = pendingSurfaceFrames?.get() ?: 0,
                        pendingPtsUs = pendingOutPtsUs,
                        lastRenderedPtsUs = lastRenderedPtsUs
                    )
                dec.releaseOutputBuffer(pendingOutIdx, shouldPresent)
                if (shouldPresent) {
                    lastRenderedPtsUs = pendingOutPtsUs
                    if (isPaused && outputEos) {
                        isFrozenAtPausedTarget = true
                    }
                }
                pendingOutIdx = -1
            }
        } catch (t: Throwable) {
            if (pendingOutIdx >= 0) {
                try { dec.releaseOutputBuffer(pendingOutIdx, false) } catch (_: Throwable) {}
            }
            if (isUsingHardwareCodec && isResourceExhaustionError(t)) {
                notifyHardwareResourceExhaustedOnce()
            }
            if (!released.get()) {
                if (!attemptCodecRecovery(targetUs)) {
                    markPermanentlyFailed()
                }
            }
        }
    }

    private fun updateDisplayDimensionsFromOutputFormat(outFmt: MediaFormat) {
        if (displayWidth > 0 && displayHeight > 0) return
        val w = if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) outFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
        val h = if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) outFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
        if (w > 0 && h > 0) {
            displayWidth = w
            displayHeight = h
        }
    }

    private fun attemptCodecRecovery(targetUs: Long): Boolean {
        if (released.get()) return false
        recoveryAttempts++
        if (recoveryAttempts > 2) return false

        // Tear down only the wedged MediaCodec (keep extractor & surface alive) and demote to SW codec.
        codec?.let { old ->
            try { old.stop() } catch (_: Throwable) {}
            try { old.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
        }
        codec = null
        isUsingHardwareCodec = false
        swFallbackUsed = true
        noForwardSeekUntilUs = -1L

        isOpeningCodec = true
        decodeWatchdog.start(4_000L)
        val reopened = try {
            openCodec(preferHardware = false)
        } finally {
            isOpeningCodec = false
            decodeWatchdog.stop()
        }
        if (!reopened) {
            return false
        }
        applyWorkerThreadPriority()
        return seekAndFlush(targetUs)
    }

    private fun closeAllNativeResources() {
        decodeWatchdog.stop()
        codec?.let { dec ->
            try { dec.stop() } catch (_: Throwable) {}
            try { dec.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_CODEC, "pip:$itemId")
        }
        codec = null
        isUsingHardwareCodec = false

        extractor?.let { ext ->
            try { ext.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_EXTRACTOR, "pip:$itemId")
        }
        extractor = null

        surface?.let { surf ->
            try { surf.release() } catch (_: Throwable) {}
            ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE, "pip:$itemId")
        }
        surface = null

        try {
            surfaceTexture.setOnFrameAvailableListener(null)
            surfaceTexture.release()
            ResourceTracker.onReleased(ResourceTracker.ResourceType.SURFACE_TEXTURE, "pip:$itemId")
        } catch (_: Throwable) {}

        // Notify cache ONLY after codec, surface, and surfaceTexture are completely released
        // so the backing GL_TEXTURE_EXTERNAL_OES ID can be safely deleted on the GL thread.
        try {
            onResourcesClosed?.invoke()
        } catch (_: Throwable) {}
    }
}
