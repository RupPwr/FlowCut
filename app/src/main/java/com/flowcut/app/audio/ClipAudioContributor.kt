package com.flowcut.app.audio

import android.os.Looper
import com.flowcut.app.core.feature.AudioContributor
import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.resolveInUs
import com.flowcut.app.core.model.resolveOutUs
import com.flowcut.app.core.model.resolveSourceUs
import com.flowcut.app.core.model.resolveSpeedDen
import com.flowcut.app.core.model.resolveSpeedNum
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToAudioFrames
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.RenderStateStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Concrete AudioContributor implementation (Section 10 & 14).
 *
 * Pulls the current project snapshot on each 10 ms audio block, resolves active clips
 * via ActiveSet, maps timeline time to media source time via TimeMap (Rule R11), and
 * blends transitions smoothly without clicks or pops.
 *
 * Enforces:
 * - Rule R10: Zero heap allocations on the hot audio path.
 * - Rule R11: Timeline-to-source mapping via clip.map().sourceUs().
 * - Fix 1: Lookahead background audio pre-warming of next clip + exact sub-block cut splitting.
 * - Multi-track 4-row LayerType.AUDIO mixing with exact sourceInUs, volume, speed, fadeInUs/fadeOutUs.
 * - Failure isolation: Never throws or crashes the audio thread.
 */
class ClipAudioContributor(
    private val snapshotHolder: SnapshotHolder,
    private val exportRenderState: ExportRenderState? = null,
    private val exportMaxOverlayDecoders: Int? = null
) : AudioContributor {

    override val kinds: Set<String> = emptySet()

    // Pre-allocated ActiveSet for zero-allocation resolution on the audio thread
    private val activeSet = ActiveSet(laneCount = 16)

    // Cached decoders by clip ID (prevents same-file split transitions from seek-thrashing one decoder)
    private val decoders = ConcurrentHashMap<String, ClipAudioDecoder>()

    // Per-clip-ID decoders for offline export so split/duplicate clips sharing the same media file
    // never seek-thrash each other during crossfade transitions
    private val exportClipDecoders = ConcurrentHashMap<String, ClipAudioDecoder>()

    // Per-instance overlay decoders keyed by overlay item ID (prevents preview/export cross-release and same-file seek thrash)
    private val overlayDecoders = ConcurrentHashMap<String, ClipAudioDecoder>()
    private val inFlightOverlayPreps = ConcurrentHashMap.newKeySet<String>()
    private val inFlightMainPreps = ConcurrentHashMap.newKeySet<String>()
    private val overlayReadyRamped = ConcurrentHashMap.newKeySet<String>()
    private val mainReadyRamped = ConcurrentHashMap.newKeySet<String>()
    private var renderBlockSeq: Long = 0L

    // Bounded parallel background pool (4..6 threads) for pre-warming Main + 4 PIP + 4 Audio decoders concurrently
    private val prewarmThreadSeq = java.util.concurrent.atomic.AtomicInteger(1)
    private val prewarmExecutor = Executors.newFixedThreadPool(
        com.flowcut.app.engine.LoadScalingPolicy.computeAudioPoolThreads(Runtime.getRuntime().availableProcessors())
    ) { runnable ->
        Thread(runnable, "FlowCut-AudioPrewarm-${prewarmThreadSeq.getAndIncrement()}").apply { isDaemon = true }
    }

    @Volatile
    private var isReleased: Boolean = false

    // Pre-allocated zero-GC scratch workspace for overlay and transition mixing (Rule R10)
    private val mixScratch = AudioMixScratchBuffer(maxScratchSamples = MAX_SCRATCH_SAMPLES)
    private val overlayScratch: FloatArray get() = mixScratch.overlayScratch
    private val syncScratch: FloatArray get() = mixScratch.syncScratch
    private val transitionMixScratch: FloatArray get() = mixScratch.transitionMixScratch
    // Dedicated ActiveSet for background playback-start prewarming (never touches audio-thread activeSet)
    private val prewarmActiveSet = ActiveSet(laneCount = 16)

    // De-click & master-bus dynamics state (Rule R10: zero allocations on FlowCut-Audio)
    private var isFirstBlockAfterStop: Boolean = true
    private var lastAIndex: Int = -1
    private var lastBIndex: Int = -1
    private var lastPrewarmedClipKey: String? = null
    private var lastPrewarmedInUs: Long = Long.MIN_VALUE
    private var liveBusHeadroomGain: Float = 1.0f
    private var liveLimiterGain: Float = 1.0f
    private var syncBusHeadroomGain: Float = 1.0f
    private var syncLimiterGain: Float = 1.0f

    companion object {
        const val DECLICK_RAMP_FRAMES = 144 // 3 ms at 48,000 Hz
        const val ASYNC_ENTRY_RAMP_FRAMES = 240 // 5 ms seamless fade-in when an async stream becomes ready
        const val LOOKAHEAD_PREWARM_US = 1_000_000L // 1 second lookahead
        const val MAX_SCRATCH_SAMPLES = 19200 // 9600 frames * 2 channels (200 ms at 48 kHz)
        private const val HEADROOM_SMOOTH_ALPHA = 0.002f // ~10 ms glide at 48 kHz
        private const val LIMITER_CEILING = 0.94f
        private const val LIMITER_ATTACK_ALPHA = 0.06f // ~0.35 ms fast peak catch
        private const val LIMITER_RELEASE_ALPHA = 0.0005f // ~42 ms smooth transparent release

        // Shared lock-free state delegated to unified RenderStateStore
        var isMainTrackMuted: Boolean
            get() = RenderStateStore.isMainTrackMuted
            set(value) { RenderStateStore.isMainTrackMuted = value }

        val clipVolumes: ConcurrentHashMap<String, Float>
            get() = RenderStateStore.clipVolumes

        // Active overlay audio items across 4 audio rows
        var activeAudioOverlays: List<OverlayItem>
            get() = RenderStateStore.activeAudioOverlays
            set(value) { RenderStateStore.activeAudioOverlays = value }

        // Tracks whether syncAudioOverlays has ever been called so an empty list is respected
        // instead of falling back to stale PreviewRenderer.currentLayerPlan.items (Fix C4).
        @Volatile
        var hasSyncedAudioOverlays: Boolean = false

        // Hardware-tier cap for concurrent overlay audio decoders (LOW=4, MID=6, HIGH=8)
        @Volatile
        var maxOverlayDecoders: Int = 6

        // Shared thread-safe decoder cache for audio overlay items
        val sharedOverlayDecoders = ConcurrentHashMap<String, ClipAudioDecoder>()

        private val staticPrewarmExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "FlowCut-StaticAudioPrewarm").apply { isDaemon = true }
        }

        private val staticReleaseExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "FlowCut-AudioDecRelease").apply { isDaemon = true }
        }

        fun syncAudioOverlays(items: List<OverlayItem>) {
            activeAudioOverlays = items
            hasSyncedAudioOverlays = true
            val cacheLimit = maxOverlayDecoders.coerceAtLeast(4)
            if (sharedOverlayDecoders.size > cacheLimit) {
                val activePaths = HashSet<String>()
                for (i in items.indices) {
                    val p = items[i].mediaPath
                    if (p.isNotEmpty()) activePaths.add(p)
                }
                val it = sharedOverlayDecoders.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    if (!activePaths.contains(entry.key)) {
                        val d = entry.value
                        it.remove()
                        try {
                            staticReleaseExecutor.execute {
                                try { d.release() } catch (_: Throwable) {}
                            }
                        } catch (_: Throwable) {
                            try { d.release() } catch (_: Throwable) {}
                        }
                    }
                }
            }
        }

        fun getSharedOverlayDecoder(path: String): ClipAudioDecoder {
            return sharedOverlayDecoders.computeIfAbsent(path) {
                val dec = ClipAudioDecoder(path)
                dec.prepare()
                dec
            }
        }

        fun prewarmAudioPath(path: String) {
            if (path.isEmpty()) return
            try {
                staticPrewarmExecutor.execute {
                    try {
                        val cap = maxOverlayDecoders.coerceAtLeast(4)
                        if (!sharedOverlayDecoders.containsKey(path) && sharedOverlayDecoders.size >= cap) {
                            val oldestKey = sharedOverlayDecoders.keys.firstOrNull()
                            if (oldestKey != null) {
                                val evicted = sharedOverlayDecoders.remove(oldestKey)
                                if (evicted != null) {
                                    try { evicted.release() } catch (_: Throwable) {}
                                }
                            }
                        }
                        val dec = sharedOverlayDecoders.computeIfAbsent(path) {
                            ClipAudioDecoder(path)
                        }
                        if (!dec.isPrepared) {
                            dec.prepare()
                        }
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }

        fun releaseSharedOverlayDecoders() {
            val toRelease = ArrayList<ClipAudioDecoder>(sharedOverlayDecoders.size)
            val it = sharedOverlayDecoders.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                toRelease.add(entry.value)
                it.remove()
            }
            if (toRelease.isEmpty()) return
            try {
                staticReleaseExecutor.execute {
                    for (d in toRelease) {
                        try { d.release() } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {
                for (d in toRelease) {
                    try { d.release() } catch (_: Throwable) {}
                }
            }
        }

        fun getClipVolume(clipId: String): Float = RenderStateStore.getClipVolume(clipId)

        fun setClipVolume(clipId: String, volume: Float) = RenderStateStore.setClipVolume(clipId, volume)

        fun syncVolumes(volumes: Map<String, Float>) = RenderStateStore.syncVolumes(volumes)

        /**
         * Maps slider volume (0.0f..2.0f) to effective perceptual gain:
         * - 0.0f..1.0f: Quadratic perceptual attenuation (sliderVol^2) so 50% sounds like half-volume.
         * - 1.0f..2.0f: Linear high-impact boost factor up to 4.0x (+12 dB) at 200%.
         */
        fun computeEffectiveGain(sliderVol: Float): Float {
            return if (sliderVol <= 1.0f) {
                sliderVol * sliderVol
            } else {
                1.0f + (sliderVol - 1.0f) * 3.0f
            }
        }

        /**
         * Zero-allocation soft-knee saturation limiter (Rule R10).
         * - abs(x) <= 0.6f: Linear, completely uncompressed (0 distortion).
         * - abs(x) > 0.6f: Smooth asymptotic compression towards 0.99f without harsh digital clipping.
         */
        fun softLimit(x: Float): Float {
            val absX = kotlin.math.abs(x)
            if (absX <= 0.6f) return x
            val sign = if (x >= 0f) 1f else -1f
            val diff = absX - 0.6f
            return sign * (0.6f + 0.39f * (diff / (0.39f + diff)))
        }

        /**
         * Equal-power crossfade gains (cos^2 + sin^2 = 1.0) so transitions maintain
         * steady loudness without the -3 dB midpoint dip of linear crossfades.
         */
        fun equalPowerGainA(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            return kotlin.math.cos(p.toDouble() * (Math.PI * 0.5)).toFloat()
        }

        fun equalPowerGainB(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            return kotlin.math.sin(p.toDouble() * (Math.PI * 0.5)).toFloat()
        }

        /**
         * Equal-power multi-stream headroom factor so 2..5 simultaneous audio streams (e.g.
         * Main Clip + 4 PIP Video Clips) sum cleanly without harsh clipping or intermodulation
         * distortion while preserving exact 1.0f unity gain for single-stream playback.
         */
        fun computeMultiStreamHeadroomGain(activeStreamCount: Int): Float {
            if (activeStreamCount <= 1) return 1.0f
            return (1.0 / kotlin.math.sqrt(activeStreamCount.toDouble())).toFloat()
        }
    }

    override fun render(startFrame: Long, frames: Int, out: FloatArray) {
        if (frames <= 0) return

        try {
            val startTimelineUs = ClipAudioDecoder.framesToUs(startFrame)
            val snapshot = snapshotHolder.current
            val clips = snapshot.project.clips
            var mainContributed = false

            if (isMainTrackMuted || clips.isEmpty()) {
                out.fill(0f, 0, frames * 2)
                lastAIndex = -1
                lastBIndex = -1
            } else {
                // Resolve active clips for this timeline time block
                snapshot.resolve(startTimelineUs, activeSet)
                val aIndex = activeSet.aIndex
                val bIndex = activeSet.bIndex

                if (aIndex < 0 || aIndex >= clips.size) {
                    out.fill(0f, 0, frames * 2)
                    lastAIndex = -1
                    lastBIndex = -1
                } else {
                    val nextIndex = aIndex + 1
                    val clipA = clips[aIndex]

                    // Lookahead Pre-Warming: Trigger background decoding of upcoming clip within 1s.
                    val hasActiveTransitionAhead = (aIndex in snapshot.main.dMs.indices) && snapshot.main.dMs[aIndex] > 0L
                    var m = aIndex + 1
                    if (!hasActiveTransitionAhead) {
                        while (m < clips.size && clips[m].path == clipA.path) {
                            m++
                        }
                    }
                    if (m in clips.indices) {
                        val nextClip = clips[m]
                        val nextStartUs = msToUs(snapshot.main.startMs[m])
                        val remainingUs = nextStartUs - startTimelineUs
                        if (remainingUs in 0L..LOOKAHEAD_PREWARM_US) {
                            val targetInUs = nextClip.resolveInUs()
                            val nextKey = clipDecoderKey(nextClip)
                            if (lastPrewarmedClipKey != nextKey || lastPrewarmedInUs != targetInUs) {
                                lastPrewarmedClipKey = nextKey
                                lastPrewarmedInUs = targetInUs
                                prewarmClip(nextClip, targetInUs)
                            }
                        }
                    }

                    // Prune excess decoders to prevent codec exhaustion (Rule R10: zero allocations)
                    val keyA = clipDecoderKey(clipA)
                    val keyB = if (bIndex in clips.indices) clipDecoderKey(clips[bIndex]) else null
                    val keyNext = if (m in clips.indices) clipDecoderKey(clips[m]) else null
                    pruneDecoders(keyA, keyB, keyNext)

                    var handledCutSplit = false
                    // Sub-Block Cut Splitting: If 10ms block straddles a hard cut boundary (TransitionType.NONE)
                    if (bIndex == -1 && nextIndex in clips.indices) {
                        val nextClip = clips[nextIndex]
                        val isSamePathContiguous = nextClip.path == clipA.path &&
                                kotlin.math.abs(nextClip.resolveInUs() - clipA.resolveOutUs()) <= 5_000L

                        if (!isSamePathContiguous) {
                            val clipEndUs = msToUs(snapshot.main.endMs[aIndex])
                            val blockDurationUs = (frames * 1000L) / 48L
                            val blockEndTimelineUs = startTimelineUs + blockDurationUs

                            if (clipEndUs in (startTimelineUs + 1) until blockEndTimelineUs) {
                                val framesBeforeCut = usToAudioFrames(clipEndUs - startTimelineUs).toInt().coerceIn(0, frames)
                                val framesAfterCut = frames - framesBeforeCut

                                AudioMixScratchBuffer.clear(out, 0, frames * 2)

                                // 1. Render first N frames from Clip k
                                if (framesBeforeCut > 0) {
                                    val speedNumA = clipA.resolveSpeedNum()
                                    if (speedNumA > 0) {
                                        val speedDenA = clipA.resolveSpeedDen()
                                        val speedA = if (speedDenA > 0) speedNumA.toFloat() / speedDenA.toFloat() else 1.0f
                                        if (speedA <= 10.0f) {
                                            val srcUsA = clipA.resolveSourceUs(activeSet.aLocalUs)
                                            val srcFrameA = usToAudioFrames(srcUsA)
                                            val decoderA = getOrCreateLiveDecoder(clipA, srcFrameA)
                                            if (decoderA != null) {
                                                val volA = computeEffectiveGain(getClipVolume(clipA.id))
                                                if (decoderA.readResampledTracked(srcFrameA, framesBeforeCut, speedA, out, 0, volA)) {
                                                    mainContributed = true
                                                    mainReadyRamped.add(keyA)
                                                }
                                            }
                                        }
                                    }
                                }

                                // 2. Render remaining (frames - N) frames from Clip k + 1
                                if (framesAfterCut > 0) {
                                    val speedNumNext = nextClip.resolveSpeedNum()
                                    if (speedNumNext > 0) {
                                        val speedDenNext = nextClip.resolveSpeedDen()
                                        val speedNext = if (speedDenNext > 0) speedNumNext.toFloat() / speedDenNext.toFloat() else 1.0f
                                        if (speedNext <= 10.0f) {
                                            val srcUsNext = nextClip.resolveSourceUs(0L)
                                            val srcFrameNext = usToAudioFrames(srcUsNext)
                                            val decoderNext = getOrCreateLiveDecoder(nextClip, srcFrameNext)
                                            if (decoderNext != null) {
                                                val volNext = computeEffectiveGain(getClipVolume(nextClip.id))
                                                if (decoderNext.readResampledTracked(srcFrameNext, framesAfterCut, speedNext, out, framesBeforeCut * 2, volNext)) {
                                                    mainContributed = true
                                                    mainReadyRamped.add(clipDecoderKey(nextClip))
                                                }
                                            }
                                        }
                                    }
                                }

                                lastAIndex = nextIndex
                                lastBIndex = -1
                                isFirstBlockAfterStop = false
                                handledCutSplit = true
                            }
                        }
                    }

                    if (!handledCutSplit) {
                        AudioMixScratchBuffer.clear(out, 0, frames * 2)
                        val isSamePathContiguous = lastAIndex in clips.indices && aIndex in clips.indices &&
                                clips[lastAIndex].path == clipA.path &&
                                kotlin.math.abs(clipA.resolveInUs() - clips[lastAIndex].resolveOutUs()) <= 5_000L

                        val isCutTransition = (lastAIndex != -1 && lastAIndex != aIndex && lastBIndex == -1 && bIndex == -1 && !isSamePathContiguous)
                        val needsDeclick = isFirstBlockAfterStop || isCutTransition

                        if (bIndex == -1) {
                            // Case 1: Single clip playback
                            val speedNumA = clipA.resolveSpeedNum()
                            if (speedNumA > 0) {
                                val speedDenA = clipA.resolveSpeedDen()
                                val speedA = if (speedDenA > 0) speedNumA.toFloat() / speedDenA.toFloat() else 1.0f
                                if (speedA <= 10.0f) {
                                    val srcUsA = clipA.resolveSourceUs(activeSet.aLocalUs)
                                    val srcFrameA = usToAudioFrames(srcUsA)
                                    val decoderA = getOrCreateLiveDecoder(clipA, srcFrameA)
                                    if (decoderA != null) {
                                        val volA = computeEffectiveGain(getClipVolume(clipA.id))
                                        val readOk = decoderA.readResampledTracked(srcFrameA, frames, speedA, out, 0, volA)
                                        if (readOk) {
                                            mainContributed = true
                                            val firstEntry = mainReadyRamped.add(keyA)
                                            if (needsDeclick || firstEntry) {
                                                applyDeclickRamp(out, 0, frames, if (firstEntry && !needsDeclick) ASYNC_ENTRY_RAMP_FRAMES else DECLICK_RAMP_FRAMES)
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (bIndex in clips.indices) {
                            // Case 2: Smooth per-sample equal-power transition crossfade between clip A and clip B
                            val clipB = clips[bIndex]
                            val volA = computeEffectiveGain(getClipVolume(clipA.id))
                            val volB = computeEffectiveGain(getClipVolume(clipB.id))
                            val transDurUs = msToUs(snapshot.main.dMs.getOrElse(aIndex) { 0L })
                            val blockDurationUs = (frames * 1000L) / 48L
                            val startP = activeSet.linearP.coerceIn(0f, 1f)
                            val endP = if (transDurUs > 0L) {
                                ((startTimelineUs + blockDurationUs - msToUs(snapshot.main.startMs[bIndex])).toFloat() / transDurUs.toFloat()).coerceIn(0f, 1f)
                            } else {
                                startP
                            }
                            val gainAStart = equalPowerGainA(startP) * volA
                            val gainAEnd = equalPowerGainA(endP) * volA
                            val gainBStart = equalPowerGainB(startP) * volB
                            val gainBEnd = equalPowerGainB(endP) * volB
                            val sampleCount = frames * 2
                            val canRamp = sampleCount <= transitionMixScratch.size

                            val speedNumA = clipA.resolveSpeedNum()
                            if (speedNumA > 0) {
                                val speedDenA = clipA.resolveSpeedDen()
                                val speedA = if (speedDenA > 0) speedNumA.toFloat() / speedDenA.toFloat() else 1.0f
                                if (speedA <= 10.0f) {
                                    val srcUsA = clipA.resolveSourceUs(activeSet.aLocalUs)
                                    val srcFrameA = usToAudioFrames(srcUsA)
                                    val decoderA = getOrCreateLiveDecoder(clipA, srcFrameA)
                                    if (decoderA != null) {
                                        if (canRamp) {
                                            AudioMixScratchBuffer.clear(transitionMixScratch, 0, sampleCount)
                                            if (decoderA.readResampledTracked(srcFrameA, frames, speedA, transitionMixScratch, 0, 1.0f)) {
                                                mainContributed = true
                                                mainReadyRamped.add(keyA)
                                            }
                                            com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                                transitionMixScratch, frames, gainAStart, gainAEnd
                                            )
                                            AudioMixScratchBuffer.mixAdditive(transitionMixScratch, out, sampleCount)
                                        } else {
                                            if (decoderA.readResampledTracked(srcFrameA, frames, speedA, out, 0, 0.5f * (gainAStart + gainAEnd))) {
                                                mainContributed = true
                                                mainReadyRamped.add(keyA)
                                            }
                                        }
                                    }
                                }
                            }

                            val speedNumB = clipB.resolveSpeedNum()
                            if (speedNumB > 0) {
                                val speedDenB = clipB.resolveSpeedDen()
                                val speedB = if (speedDenB > 0) speedNumB.toFloat() / speedDenB.toFloat() else 1.0f
                                if (speedB <= 10.0f) {
                                    val srcUsB = clipB.resolveSourceUs(activeSet.bLocalUs)
                                    val srcFrameB = usToAudioFrames(srcUsB)
                                    val decoderB = getOrCreateLiveDecoder(clipB, srcFrameB)
                                    if (decoderB != null) {
                                        if (canRamp) {
                                            AudioMixScratchBuffer.clear(transitionMixScratch, 0, sampleCount)
                                            if (decoderB.readResampledTracked(srcFrameB, frames, speedB, transitionMixScratch, 0, 1.0f)) {
                                                mainContributed = true
                                                keyB?.let { mainReadyRamped.add(it) }
                                            }
                                            com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                                transitionMixScratch, frames, gainBStart, gainBEnd
                                            )
                                            AudioMixScratchBuffer.mixAdditive(transitionMixScratch, out, sampleCount)
                                        } else {
                                            if (decoderB.readResampledTracked(srcFrameB, frames, speedB, out, 0, 0.5f * (gainBStart + gainBEnd))) {
                                                mainContributed = true
                                                keyB?.let { mainReadyRamped.add(it) }
                                            }
                                        }
                                    }
                                }
                            }

                            if (isFirstBlockAfterStop && mainContributed) {
                                applyDeclickRamp(out, 0, frames)
                            }
                        }

                        isFirstBlockAfterStop = false
                        lastAIndex = aIndex
                        lastBIndex = bIndex
                    }
                }
            }

            // Mix active LayerType.AUDIO and PIP LayerType.VIDEO overlay items across rows 0..3
            val activeOverlaysMixed = mixAudioOverlays(startTimelineUs, frames, out, isSynchronous = false)
            val totalActiveStreams = (if (mainContributed) 1 else 0) + activeOverlaysMixed

            // Smooth equal-power multi-stream headroom + transparent envelope peak limiter (Rule R10)
            applyMasterBusDynamics(out, frames, totalActiveStreams, isSynchronous = false)
        } catch (_: Throwable) {
            // Failure isolation: never bubble exceptions to AudioEngine
        }
    }

    /**
     * Synchronous accurate audio render for offline export.
     * Guarantees all samples are decoded from source clips and overlay audio tracks.
     */
    fun renderSynchronous(startFrame: Long, frames: Int, out: FloatArray) {
        if (frames <= 0) return

        try {
            val startTimelineUs = ClipAudioDecoder.framesToUs(startFrame)
            val snapshot = snapshotHolder.current
            val clips = snapshot.project.clips
            val mainMuted = exportRenderState?.isMainTrackMuted ?: isMainTrackMuted

            if (mainMuted || clips.isEmpty()) {
                out.fill(0f, 0, frames * 2)
                lastAIndex = -1
                lastBIndex = -1
            } else {
                snapshot.resolve(startTimelineUs, activeSet)
                val aIndex = activeSet.aIndex
                val bIndex = activeSet.bIndex

                if (aIndex < 0 || aIndex >= clips.size) {
                    out.fill(0f, 0, frames * 2)
                    lastAIndex = -1
                    lastBIndex = -1
                } else {
                    val nextIndex = aIndex + 1
                    val clipA = clips[aIndex]
                    val clipBId = if (bIndex in clips.indices) clips[bIndex].id else null
                    val nextClipId = if (nextIndex in clips.indices) clips[nextIndex].id else null
                    pruneExportDecoders(clipA.id, clipBId, nextClipId)

                    var handledCutSplit = false
                    // Sub-Block Cut Splitting: If 10ms block straddles a hard cut boundary (TransitionType.NONE)
                    if (bIndex == -1 && nextIndex in clips.indices) {
                        val nextClip = clips[nextIndex]
                        val isSamePathContiguous = nextClip.path == clipA.path &&
                                kotlin.math.abs(nextClip.resolveInUs() - clipA.resolveOutUs()) <= 5_000L

                        if (!isSamePathContiguous) {
                            val clipEndUs = msToUs(snapshot.main.endMs[aIndex])
                            val blockDurationUs = (frames * 1000L) / 48L
                            val blockEndTimelineUs = startTimelineUs + blockDurationUs

                            if (clipEndUs in (startTimelineUs + 1) until blockEndTimelineUs) {
                                val framesBeforeCut = usToAudioFrames(clipEndUs - startTimelineUs).toInt().coerceIn(0, frames)
                                val framesAfterCut = frames - framesBeforeCut

                                AudioMixScratchBuffer.clear(out, 0, frames * 2)

                                if (framesBeforeCut > 0) {
                                    val speedNumA = clipA.resolveSpeedNum()
                                    if (speedNumA > 0) {
                                        val speedDenA = clipA.resolveSpeedDen()
                                        val speedA = if (speedDenA > 0) speedNumA.toFloat() / speedDenA.toFloat() else 1.0f
                                        if (speedA > 0f && speedA <= 10.0f) {
                                            val decoderA = getOrCreateExportDecoder(clipA)
                                            val srcUsA = clipA.resolveSourceUs(activeSet.aLocalUs)
                                            val srcFrameA = usToAudioFrames(srcUsA)
                                            val rawVolA = exportRenderState?.getClipVolume(clipA.id) ?: getClipVolume(clipA.id)
                                            val volA = computeEffectiveGain(rawVolA)
                                            decoderA.readResampledSynchronous(srcFrameA, framesBeforeCut, speedA, out, 0, volA)
                                        }
                                    }
                                }

                                if (framesAfterCut > 0) {
                                    val speedNumNext = nextClip.resolveSpeedNum()
                                    if (speedNumNext > 0) {
                                        val speedDenNext = nextClip.resolveSpeedDen()
                                        val speedNext = if (speedDenNext > 0) speedNumNext.toFloat() / speedDenNext.toFloat() else 1.0f
                                        if (speedNext > 0f && speedNext <= 10.0f) {
                                            val decoderNext = getOrCreateExportDecoder(nextClip)
                                            val srcUsNext = nextClip.resolveSourceUs(0L)
                                            val srcFrameNext = usToAudioFrames(srcUsNext)
                                            val rawVolNext = exportRenderState?.getClipVolume(nextClip.id) ?: getClipVolume(nextClip.id)
                                            val volNext = computeEffectiveGain(rawVolNext)
                                            decoderNext.readResampledSynchronous(srcFrameNext, framesAfterCut, speedNext, out, framesBeforeCut * 2, volNext)
                                        }
                                    }
                                }

                                lastAIndex = nextIndex
                                lastBIndex = -1
                                isFirstBlockAfterStop = false
                                handledCutSplit = true
                            }
                        }
                    }

                    if (!handledCutSplit) {
                        AudioMixScratchBuffer.clear(out, 0, frames * 2)
                        val isSamePathContiguous = lastAIndex in clips.indices && aIndex in clips.indices &&
                                clips[lastAIndex].path == clipA.path &&
                                kotlin.math.abs(clipA.resolveInUs() - clips[lastAIndex].resolveOutUs()) <= 5_000L

                        val isCutTransition = (lastAIndex != -1 && lastAIndex != aIndex && lastBIndex == -1 && bIndex == -1 && !isSamePathContiguous)
                        val needsDeclick = isFirstBlockAfterStop || isCutTransition

                        if (bIndex == -1) {
                            val speedNumA = clipA.resolveSpeedNum()
                            if (speedNumA > 0) {
                                val speedDenA = clipA.resolveSpeedDen()
                                val speedA = if (speedDenA > 0) speedNumA.toFloat() / speedDenA.toFloat() else 1.0f
                                if (speedA > 0f && speedA <= 10.0f) {
                                    val decoderA = getOrCreateExportDecoder(clipA)
                                    val srcUsA = clipA.resolveSourceUs(activeSet.aLocalUs)
                                    val srcFrameA = usToAudioFrames(srcUsA)
                                    val rawVolA = exportRenderState?.getClipVolume(clipA.id) ?: getClipVolume(clipA.id)
                                    val volA = computeEffectiveGain(rawVolA)

                                    decoderA.readResampledSynchronous(srcFrameA, frames, speedA, out, 0, volA)

                                    if (needsDeclick) {
                                        applyDeclickRamp(out, 0, frames)
                                    }
                                }
                            }
                        } else if (bIndex in clips.indices) {
                            val clipB = clips[bIndex]
                            val rawVolA = exportRenderState?.getClipVolume(clipA.id) ?: getClipVolume(clipA.id)
                            val rawVolB = exportRenderState?.getClipVolume(clipB.id) ?: getClipVolume(clipB.id)
                            val volA = computeEffectiveGain(rawVolA)
                            val volB = computeEffectiveGain(rawVolB)
                            val transDurUs = msToUs(snapshot.main.dMs.getOrElse(aIndex) { 0L })
                            val blockDurationUs = (frames * 1000L) / 48L
                            val startP = activeSet.linearP.coerceIn(0f, 1f)
                            val endP = if (transDurUs > 0L) {
                                ((startTimelineUs + blockDurationUs - msToUs(snapshot.main.startMs[bIndex])).toFloat() / transDurUs.toFloat()).coerceIn(0f, 1f)
                            } else {
                                startP
                            }
                            val gainAStart = equalPowerGainA(startP) * volA
                            val gainAEnd = equalPowerGainA(endP) * volA
                            val gainBStart = equalPowerGainB(startP) * volB
                            val gainBEnd = equalPowerGainB(endP) * volB
                            val sampleCount = frames * 2
                            val canRamp = sampleCount <= transitionMixScratch.size

                            val speedNumA = clipA.resolveSpeedNum()
                            if (speedNumA > 0) {
                                val speedDenA = clipA.resolveSpeedDen()
                                val speedA = if (speedDenA > 0) speedNumA.toFloat() / speedDenA.toFloat() else 1.0f
                                if (speedA > 0f && speedA <= 10.0f) {
                                    val decoderA = getOrCreateExportDecoder(clipA)
                                    val srcUsA = clipA.resolveSourceUs(activeSet.aLocalUs)
                                    val srcFrameA = usToAudioFrames(srcUsA)
                                    if (canRamp) {
                                        AudioMixScratchBuffer.clear(transitionMixScratch, 0, sampleCount)
                                        decoderA.readResampledSynchronous(srcFrameA, frames, speedA, transitionMixScratch, 0, 1.0f)
                                        com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                            transitionMixScratch, frames, gainAStart, gainAEnd
                                        )
                                        AudioMixScratchBuffer.mixAdditive(transitionMixScratch, out, sampleCount)
                                    } else {
                                        decoderA.readResampledSynchronous(srcFrameA, frames, speedA, out, 0, 0.5f * (gainAStart + gainAEnd))
                                    }
                                }
                            }

                            val speedNumB = clipB.resolveSpeedNum()
                            if (speedNumB > 0) {
                                val speedDenB = clipB.resolveSpeedDen()
                                val speedB = if (speedDenB > 0) speedNumB.toFloat() / speedDenB.toFloat() else 1.0f
                                if (speedB > 0f && speedB <= 10.0f) {
                                    val decoderB = getOrCreateExportDecoder(clipB)
                                    val srcUsB = clipB.resolveSourceUs(activeSet.bLocalUs)
                                    val srcFrameB = usToAudioFrames(srcUsB)
                                    if (canRamp) {
                                        AudioMixScratchBuffer.clear(transitionMixScratch, 0, sampleCount)
                                        decoderB.readResampledSynchronous(srcFrameB, frames, speedB, transitionMixScratch, 0, 1.0f)
                                        com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                            transitionMixScratch, frames, gainBStart, gainBEnd
                                        )
                                        AudioMixScratchBuffer.mixAdditive(transitionMixScratch, out, sampleCount)
                                    } else {
                                        decoderB.readResampledSynchronous(srcFrameB, frames, speedB, out, 0, 0.5f * (gainBStart + gainBEnd))
                                    }
                                }
                            }

                            if (isFirstBlockAfterStop) {
                                applyDeclickRamp(out, 0, frames)
                            }
                        }

                        isFirstBlockAfterStop = false
                        lastAIndex = aIndex
                        lastBIndex = bIndex
                    }
                }
            }

            // Mix active LayerType.AUDIO and PIP LayerType.VIDEO overlay items across rows 0..3
            val mainHasAudioInBlock = !mainMuted && clips.isNotEmpty() && lastAIndex >= 0
            val activeOverlaysMixed = mixAudioOverlays(startTimelineUs, frames, out, isSynchronous = true)
            val totalActiveStreams = (if (mainHasAudioInBlock) 1 else 0) + activeOverlaysMixed

            // Smooth equal-power multi-stream headroom + transparent envelope peak limiter
            applyMasterBusDynamics(out, frames, totalActiveStreams, isSynchronous = true)
        } catch (_: Throwable) {
            // Failure isolation
        }
    }

    /**
     * Zero-allocation additive audio mixing for LayerType.AUDIO and PIP LayerType.VIDEO overlay items
     * across rows 0..3 (Rule R10). Returns the number of overlay streams that actually contributed audio
     * in this block so master-bus headroom scales smoothly without distortion.
     */
    private fun mixAudioOverlays(
        startTimelineUs: Long,
        frames: Int,
        out: FloatArray,
        isSynchronous: Boolean
    ): Int {
        renderBlockSeq++
        val overlays = if (isSynchronous && exportRenderState != null) {
            exportRenderState.audioOverlays
        } else if (hasSyncedAudioOverlays) {
            activeAudioOverlays
        } else {
            PreviewRenderer.currentLayerPlan.items
        }
        val overlayCount = overlays.size
        if (overlayCount == 0) return 0

        val blockDurationUs = (frames.toLong() * 1_000_000L) / 48000L
        val endTimelineUs = startTimelineUs + blockDurationUs
        val scratch = if (isSynchronous) syncScratch else overlayScratch

        // Count active overlays in this block upfront so LRU eviction NEVER drops an active PIP audio decoder.
        var activeInBlockCount = 0
        for (k in 0 until overlayCount) {
            val item = overlays[k]
            if ((item.type == LayerType.AUDIO || item.type == LayerType.VIDEO) &&
                item.volume > 0.001f &&
                item.mediaPath.isNotEmpty() &&
                item.startUs < endTimelineUs &&
                item.endUs > startTimelineUs
            ) {
                activeInBlockCount++
            }
        }
        if (activeInBlockCount == 0) return 0

        var contributedOverlayStreams = 0

        for (k in 0 until overlayCount) {
            val item = overlays[k]
            if (item.type != LayerType.AUDIO && item.type != LayerType.VIDEO) continue
            if (item.volume <= 0.001f) continue
            val path = item.mediaPath
            if (path.isEmpty()) continue
            if (item.startUs >= endTimelineUs || item.endUs <= startTimelineUs) continue

            val frameOffset = if (item.startUs > startTimelineUs) {
                usToAudioFrames(item.startUs - startTimelineUs).toInt().coerceIn(0, frames)
            } else {
                0
            }
            val framesToEnd = if (item.endUs < endTimelineUs) {
                usToAudioFrames(item.endUs - startTimelineUs).toInt().coerceIn(0, frames)
            } else {
                frames
            }
            val framesToRender = (framesToEnd - frameOffset).coerceIn(0, frames - frameOffset)
            if (framesToRender <= 0) continue

            val renderTimelineUs = startTimelineUs + ClipAudioDecoder.framesToUs(frameOffset.toLong())
            val localItemUs = (renderTimelineUs - item.startUs).coerceAtLeast(0L)
            val sourceAudioUs = item.sourceInUs + (localItemUs.toDouble() * item.speed.toDouble()).toLong()
            val sourceStartFrame = usToAudioFrames(sourceAudioUs.coerceAtLeast(0L))

            val decoderKey = if (item.id.isNotEmpty()) item.id else path
            val decoder = getOrCreateOverlayDecoder(
                key = decoderKey,
                path = path,
                isSynchronous = isSynchronous,
                initialSourceFrame = sourceStartFrame,
                minActiveCap = activeInBlockCount
            ) ?: continue
            val neededSamples = framesToRender * 2
            if (neededSamples <= scratch.size) {
                scratch.fill(0f, 0, neededSamples)
                val hadSamples: Boolean
                if (isSynchronous) {
                    decoder.readResampledSynchronous(sourceStartFrame, framesToRender, item.speed, scratch, 0, 1.0f)
                    hadSamples = decoder.hasAudio
                } else {
                    hadSamples = decoder.readResampledTracked(sourceStartFrame, framesToRender, item.speed, scratch, 0, 1.0f)
                }
                if (!hadSamples) continue
                contributedOverlayStreams++

                // Smooth 5 ms fade-in on the very first live block an async-prepared overlay outputs PCM
                val needsAsyncEntryRamp = !isSynchronous && overlayReadyRamped.add(decoderKey)
                if (needsAsyncEntryRamp) {
                    applyDeclickRamp(scratch, 0, framesToRender, ASYNC_ENTRY_RAMP_FRAMES)
                }

                // Check touching adjacent split segments ONLY when this 10ms block actually crosses
                // the item's start or end boundary (skips O(N^2) scan on >99.5% of playback blocks).
                val touchesStartBoundary = (item.startUs >= startTimelineUs && item.fadeInUs == 0L)
                val touchesEndBoundary = (item.endUs <= endTimelineUs && item.fadeOutUs == 0L)
                var hasPrecedingTouching = false
                var hasFollowingTouching = false
                if (touchesStartBoundary || touchesEndBoundary) {
                    val itemSourceEndUs = item.sourceInUs + (item.durationUs.toDouble() * item.speed.toDouble()).toLong()
                    for (j in 0 until overlayCount) {
                        if (j == k) continue
                        val other = overlays[j]
                        if ((other.type == item.type) && other.laneIndex == item.laneIndex && other.mediaPath == path) {
                            if (touchesStartBoundary && other.endUs == item.startUs) {
                                val otherSourceEndUs = other.sourceInUs + (other.durationUs.toDouble() * other.speed.toDouble()).toLong()
                                if (kotlin.math.abs(otherSourceEndUs - item.sourceInUs) <= 50_000L) {
                                    hasPrecedingTouching = true
                                }
                            }
                            if (touchesEndBoundary && other.startUs == item.endUs) {
                                if (kotlin.math.abs(itemSourceEndUs - other.sourceInUs) <= 50_000L) {
                                    hasFollowingTouching = true
                                }
                            }
                        }
                    }
                }

                val needsStartMicroRamp = touchesStartBoundary && !hasPrecedingTouching
                val needsEndMicroRamp = touchesEndBoundary && !hasFollowingTouching
                val rampFrames = 32

                val baseGain = computeEffectiveGain(item.volume)
                val hasAudioAnim = (item.type == LayerType.AUDIO) &&
                    (item.animInType > 0 || item.animOutType > 0 || item.animLoopType > 0)

                val hasActiveFadeIn = item.fadeInUs > 0L && localItemUs < item.fadeInUs
                val blockEndTimelineUs = renderTimelineUs + ClipAudioDecoder.framesToUs(framesToRender.toLong())
                val hasActiveFadeOut = item.fadeOutUs > 0L && (item.endUs - blockEndTimelineUs) < item.fadeOutUs

                if (!hasActiveFadeIn && !hasActiveFadeOut && !hasAudioAnim && !needsStartMicroRamp && !needsEndMicroRamp) {
                    // Steady-state zero-branch multiply-add fast path (>98% of all 10ms audio blocks)
                    var f = 0
                    while (f < framesToRender) {
                        val dstIdx = (frameOffset + f) shl 1
                        val srcIdx = f shl 1
                        out[dstIdx] += scratch[srcIdx] * baseGain
                        out[dstIdx + 1] += scratch[srcIdx + 1] * baseGain
                        f++
                    }
                } else {
                    val itemDurUs = item.durationUs
                    for (f in 0 until framesToRender) {
                        val sampleLocalUs = localItemUs + (f.toLong() * 1_000_000L) / 48000L
                        val sampleTimelinePosUs = renderTimelineUs + (f.toLong() * 1_000_000L) / 48000L
                        val remainingItemUs = (item.endUs - sampleTimelinePosUs).coerceAtLeast(0L)

                        val fadeInGain = if (hasActiveFadeIn && sampleLocalUs < item.fadeInUs) {
                            (sampleLocalUs.toFloat() / item.fadeInUs.toFloat()).coerceIn(0f, 1f)
                        } else {
                            1.0f
                        }

                        val fadeOutGain = if (hasActiveFadeOut && remainingItemUs < item.fadeOutUs) {
                            (remainingItemUs.toFloat() / item.fadeOutUs.toFloat()).coerceIn(0f, 1f)
                        } else {
                            1.0f
                        }

                        val animGain = if (hasAudioAnim) {
                            com.flowcut.app.engine.LayerAnimationEvaluator.evaluateAudioAnimationGain(
                                inType = item.animInType,
                                inDurationUs = item.animInDurationUs,
                                outType = item.animOutType,
                                outDurationUs = item.animOutDurationUs,
                                loopType = item.animLoopType,
                                loopDurationUs = item.animLoopDurationUs,
                                localUs = sampleLocalUs,
                                layerDurationUs = itemDurUs
                            )
                        } else {
                            1.0f
                        }

                        val microInGain = if (needsStartMicroRamp && f < rampFrames) {
                            f.toFloat() / rampFrames.toFloat()
                        } else 1.0f

                        val remainingFrames = framesToRender - 1 - f
                        val microOutGain = if (needsEndMicroRamp && remainingFrames < rampFrames) {
                            remainingFrames.toFloat() / rampFrames.toFloat()
                        } else 1.0f

                        val effectiveGain = baseGain * fadeInGain * fadeOutGain * animGain * microInGain * microOutGain
                        val dstIdx = (frameOffset + f) shl 1
                        val srcIdx = f shl 1
                        out[dstIdx] += scratch[srcIdx] * effectiveGain
                        out[dstIdx + 1] += scratch[srcIdx + 1] * effectiveGain
                    }
                }
            }
        }
        return contributedOverlayStreams
    }

    /**
     * Zero-allocation equal-power multi-stream headroom normalization + smooth stereo peak-envelope
     * limiter followed by softLimit safety ceiling (Rule R10).
     *
     * - Single stream (activeStreams <= 1): unity headroom gain (1.0f) & transparent pass-through
     *   below LIMITER_CEILING, preserving 100% existing single-track loudness and unit-test fidelity.
     * - Multiple simultaneous streams (2..5, e.g. Main + 4 PIPs): glides smoothly to 1/sqrt(N)
     *   headroom and catches transient peaks via smooth envelope limiting instead of harsh clipping.
     */
    private fun applyMasterBusDynamics(
        out: FloatArray,
        frames: Int,
        activeStreams: Int,
        isSynchronous: Boolean
    ) {
        val targetHeadroom = computeMultiStreamHeadroomGain(activeStreams)
        var busGain = if (isSynchronous) syncBusHeadroomGain else liveBusHeadroomGain
        var limGain = if (isSynchronous) syncLimiterGain else liveLimiterGain

        for (f in 0 until frames) {
            busGain += (targetHeadroom - busGain) * HEADROOM_SMOOTH_ALPHA

            val lIdx = f shl 1
            val rIdx = lIdx + 1
            val sL = out[lIdx] * busGain
            val sR = out[rIdx] * busGain

            val peak = maxOf(kotlin.math.abs(sL), kotlin.math.abs(sR))
            val desiredLim = if (peak > LIMITER_CEILING) LIMITER_CEILING / peak else 1.0f
            val alpha = if (desiredLim < limGain) LIMITER_ATTACK_ALPHA else LIMITER_RELEASE_ALPHA
            limGain += (desiredLim - limGain) * alpha

            out[lIdx] = softLimit(sL * limGain)
            out[rIdx] = softLimit(sR * limGain)
        }

        if (isSynchronous) {
            syncBusHeadroomGain = busGain
            syncLimiterGain = limGain
        } else {
            liveBusHeadroomGain = busGain
            liveLimiterGain = limGain
        }
    }

    /**
     * Applies a smooth linear fade-in ramp (default 3 ms = 144 frames) to eliminate clicks/pops.
     */
    private fun applyDeclickRamp(
        out: FloatArray,
        offset: Int,
        frames: Int,
        rampLen: Int = DECLICK_RAMP_FRAMES
    ) {
        AudioMixScratchBuffer.applyStereoDeclickRampIn(out, offset, frames, rampLen.coerceAtLeast(1))
    }

    /**
     * Invoked when playback starts or seeks while playing so Main Clip and all active PIP/Audio
     * overlays pre-open and pre-seek to exact [startTimelineUs] in parallel on background workers.
     * Eliminates staggered 100–400 ms entry desync and audio-thread stalls on block 0.
     */
    fun onPlaybackStarting(startTimelineUs: Long) {
        if (isReleased) return
        isFirstBlockAfterStop = true
        liveBusHeadroomGain = 1.0f
        liveLimiterGain = 1.0f
        overlayReadyRamped.clear()
        mainReadyRamped.clear()

        for (d in decoders.values) {
            d.lastReadEndSourceFrame = -1L
        }
        for (d in overlayDecoders.values) {
            d.lastReadEndSourceFrame = -1L
        }

        val safeStartUs = startTimelineUs.coerceAtLeast(0L)
        val snapshot = snapshotHolder.current
        val clips = snapshot.project.clips
        if (!isMainTrackMuted && clips.isNotEmpty()) {
            try {
                synchronized(prewarmActiveSet) {
                    snapshot.resolve(safeStartUs, prewarmActiveSet)
                    val aIdx = prewarmActiveSet.aIndex
                    val bIdx = prewarmActiveSet.bIndex
                    if (aIdx in clips.indices) {
                        val clipA = clips[aIdx]
                        val srcUsA = clipA.resolveSourceUs(prewarmActiveSet.aLocalUs)
                        prewarmMainAt(clipA, usToAudioFrames(srcUsA.coerceAtLeast(0L)))
                    }
                    if (bIdx in clips.indices) {
                        val clipB = clips[bIdx]
                        val srcUsB = clipB.resolveSourceUs(prewarmActiveSet.bLocalUs)
                        prewarmMainAt(clipB, usToAudioFrames(srcUsB.coerceAtLeast(0L)))
                    }
                }
            } catch (_: Throwable) {}
        }

        val overlays = if (hasSyncedAudioOverlays) activeAudioOverlays else PreviewRenderer.currentLayerPlan.items
        val lookaheadEndUs = safeStartUs + LOOKAHEAD_PREWARM_US
        for (i in overlays.indices) {
            val item = overlays[i]
            if (item.type != LayerType.AUDIO && item.type != LayerType.VIDEO) continue
            if (item.volume <= 0.001f || item.mediaPath.isEmpty()) continue
            if (item.endUs <= safeStartUs || item.startUs > lookaheadEndUs) continue
            val key = if (item.id.isNotEmpty()) item.id else item.mediaPath
            val localItemUs = (safeStartUs - item.startUs).coerceAtLeast(0L)
            val srcUs = item.sourceInUs + (localItemUs.toDouble() * item.speed.toDouble()).toLong()
            val targetFrame = usToAudioFrames(srcUs.coerceAtLeast(0L))
            prewarmOverlayAt(key, item.mediaPath, targetFrame)
        }
    }

    /**
     * Lightweight background pre-seek triggered when Fast Scrubbing / Flinging settles to PAUSED,
     * so Main Clip and active PIP audio ring buffers are often already ready when the user taps Play.
     */
    fun prewarmForScrubEnd(timelineUs: Long) {
        if (isReleased) return
        val safeUs = timelineUs.coerceAtLeast(0L)
        val snapshot = snapshotHolder.current
        val clips = snapshot.project.clips
        if (!isMainTrackMuted && clips.isNotEmpty()) {
            try {
                synchronized(prewarmActiveSet) {
                    snapshot.resolve(safeUs, prewarmActiveSet)
                    val aIdx = prewarmActiveSet.aIndex
                    val bIdx = prewarmActiveSet.bIndex
                    if (aIdx in clips.indices) {
                        val clipA = clips[aIdx]
                        if (!clipA.isStill && clipA.path.isNotEmpty()) {
                            val srcUsA = clipA.resolveSourceUs(prewarmActiveSet.aLocalUs)
                            prewarmMainAt(clipA, usToAudioFrames(srcUsA.coerceAtLeast(0L)))
                        }
                    }
                    if (bIdx in clips.indices) {
                        val clipB = clips[bIdx]
                        if (!clipB.isStill && clipB.path.isNotEmpty()) {
                            val srcUsB = clipB.resolveSourceUs(prewarmActiveSet.bLocalUs)
                            prewarmMainAt(clipB, usToAudioFrames(srcUsB.coerceAtLeast(0L)))
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        val overlays = if (hasSyncedAudioOverlays) activeAudioOverlays else PreviewRenderer.currentLayerPlan.items
        for (i in overlays.indices) {
            val item = overlays[i]
            if (item.type != LayerType.AUDIO && item.type != LayerType.VIDEO) continue
            if (item.volume <= 0.001f || item.mediaPath.isEmpty()) continue
            if (safeUs < item.startUs || safeUs >= item.endUs) continue
            val key = if (item.id.isNotEmpty()) item.id else item.mediaPath
            val localItemUs = (safeUs - item.startUs).coerceAtLeast(0L)
            val srcUs = item.sourceInUs + (localItemUs.toDouble() * item.speed.toDouble()).toLong()
            prewarmOverlayAt(key, item.mediaPath, usToAudioFrames(srcUs.coerceAtLeast(0L)))
        }
    }

    /**
     * Zero-allocation count of active audible overlay tracks (AUDIO tracks + audible PIP videos)
     * at [timelineUs], used to distinguish lightweight single-clip playback from heavy multi-layer play.
     */
    fun countActiveAudibleOverlaysAt(timelineUs: Long): Int {
        if (isReleased) return 0
        val safeUs = timelineUs.coerceAtLeast(0L)
        val overlays = if (hasSyncedAudioOverlays) activeAudioOverlays else PreviewRenderer.currentLayerPlan.items
        var count = 0
        for (i in overlays.indices) {
            val item = overlays[i]
            if (item.type != LayerType.AUDIO && item.type != LayerType.VIDEO) continue
            if (item.volume <= 0.001f || item.mediaPath.isEmpty()) continue
            if (safeUs >= item.startUs && safeUs < item.endUs) {
                count++
            }
        }
        return count
    }

    /**
     * Fast, thread-safe readiness check callable from Main thread before starting AudioClock.
     * Returns true when Main Clip(s) and all audible active PIP/Audio overlays at [timelineUs]
     * have at least [minBufferedMs] of 48kHz stereo PCM buffered (or have no audio track).
     */
    fun isAudioReadyForPlayback(timelineUs: Long, minBufferedMs: Int = 50): Boolean {
        if (isReleased) return true
        val safeUs = timelineUs.coerceAtLeast(0L)
        val minFrames = minBufferedMs.coerceIn(10, 300) * 48
        val snapshot = snapshotHolder.current
        val clips = snapshot.project.clips

        if (!isMainTrackMuted && clips.isNotEmpty()) {
            val mainReady = try {
                synchronized(prewarmActiveSet) {
                    snapshot.resolve(safeUs, prewarmActiveSet)
                    var ok = true
                    val aIdx = prewarmActiveSet.aIndex
                    if (aIdx in clips.indices) {
                        val clipA = clips[aIdx]
                        if (!clipA.isStill && clipA.path.isNotEmpty()) {
                            val decA = decoders[clipDecoderKey(clipA)]
                            if (decA == null || decA.filePath != clipA.path) {
                                ok = false
                            } else {
                                val srcUsA = clipA.resolveSourceUs(prewarmActiveSet.aLocalUs)
                                if (!decA.isReadyForPlaybackAt(usToAudioFrames(srcUsA.coerceAtLeast(0L)), minFrames)) {
                                    ok = false
                                }
                            }
                        }
                    }
                    val bIdx = prewarmActiveSet.bIndex
                    if (ok && bIdx in clips.indices) {
                        val clipB = clips[bIdx]
                        if (!clipB.isStill && clipB.path.isNotEmpty()) {
                            val decB = decoders[clipDecoderKey(clipB)]
                            if (decB == null || decB.filePath != clipB.path) {
                                ok = false
                            } else {
                                val srcUsB = clipB.resolveSourceUs(prewarmActiveSet.bLocalUs)
                                if (!decB.isReadyForPlaybackAt(usToAudioFrames(srcUsB.coerceAtLeast(0L)), minFrames)) {
                                    ok = false
                                }
                            }
                        }
                    }
                    ok
                }
            } catch (_: Throwable) {
                true
            }
            if (!mainReady) return false
        }

        val overlays = if (hasSyncedAudioOverlays) activeAudioOverlays else PreviewRenderer.currentLayerPlan.items
        for (i in overlays.indices) {
            val item = overlays[i]
            if (item.type != LayerType.AUDIO && item.type != LayerType.VIDEO) continue
            if (item.volume <= 0.001f || item.mediaPath.isEmpty()) continue
            if (safeUs < item.startUs || safeUs >= item.endUs) continue
            val key = if (item.id.isNotEmpty()) item.id else item.mediaPath
            val dec = overlayDecoders[key] ?: return false
            if (dec.filePath != item.mediaPath) return false
            val localItemUs = (safeUs - item.startUs).coerceAtLeast(0L)
            val srcUs = item.sourceInUs + (localItemUs.toDouble() * item.speed.toDouble()).toLong()
            if (!dec.isReadyForPlaybackAt(usToAudioFrames(srcUs.coerceAtLeast(0L)), minFrames)) {
                return false
            }
        }
        return true
    }

    private fun prewarmMainAt(clip: Clip, targetFrame: Long) {
        if (isReleased) return
        val key = clipDecoderKey(clip)
        val existing = decoders[key]
        if (existing != null && existing.filePath == clip.path && existing.isPrepared) {
            if (!existing.hasAudio) return
            existing.seekAndPrefillAsync(targetFrame)
            return
        }
        if (inFlightMainPreps.add(key)) {
            try {
                prewarmExecutor.execute {
                    try {
                        if (isReleased) return@execute
                        var createdNew = false
                        val dec = decoders.computeIfAbsent(key) {
                            createdNew = true
                            ClipAudioDecoder(clip, initialTargetFrame = targetFrame)
                        }
                        if (!dec.isPrepared) {
                            dec.prepare()
                        }
                        if (isReleased) {
                            if (decoders.remove(key, dec)) {
                                try { dec.release() } catch (_: Throwable) {}
                            }
                            return@execute
                        }
                        if (dec.isPrepared && dec.hasAudio &&
                            (!createdNew || !dec.isReadyForPlaybackAt(targetFrame, ClipAudioDecoder.PREFILL_FRAMES / 2))
                        ) {
                            dec.seekToFrame(targetFrame)
                        }
                    } catch (_: Throwable) {
                    } finally {
                        inFlightMainPreps.remove(key)
                    }
                }
            } catch (_: Throwable) {
                inFlightMainPreps.remove(key)
            }
        }
    }

    private fun prewarmOverlayAt(key: String, path: String, targetFrame: Long) {
        if (isReleased || path.isEmpty()) return
        val existing = overlayDecoders[key]
        if (existing != null && existing.filePath == path && existing.isPrepared) {
            if (!existing.hasAudio) return
            existing.seekAndPrefillAsync(targetFrame)
            return
        }
        if (inFlightOverlayPreps.add(key)) {
            try {
                prewarmExecutor.execute {
                    try {
                        if (isReleased) return@execute
                        val dec = ClipAudioDecoder(path, initialTargetFrame = targetFrame)
                        if (isReleased) {
                            try { dec.release() } catch (_: Throwable) {}
                            return@execute
                        }
                        val prev = overlayDecoders.putIfAbsent(key, dec)
                        if (prev != null && prev !== dec) {
                            try { dec.release() } catch (_: Throwable) {}
                            if (prev.isPrepared && prev.hasAudio) {
                                prev.seekAndPrefillAsync(targetFrame)
                            }
                        } else {
                            dec.lastUsedBlockSeq = renderBlockSeq
                        }
                    } catch (_: Throwable) {
                    } finally {
                        inFlightOverlayPreps.remove(key)
                    }
                }
            } catch (_: Throwable) {
                inFlightOverlayPreps.remove(key)
            }
        }
    }

    fun onPlaybackStopped() {
        isFirstBlockAfterStop = true
        lastAIndex = -1
        lastBIndex = -1
        lastPrewarmedClipKey = null
        lastPrewarmedInUs = Long.MIN_VALUE
        liveBusHeadroomGain = 1.0f
        liveLimiterGain = 1.0f
        overlayReadyRamped.clear()
        mainReadyRamped.clear()
        for (d in decoders.values) {
            d.lastReadEndSourceFrame = -1L
        }
        for (d in overlayDecoders.values) {
            d.lastReadEndSourceFrame = -1L
        }
        for (d in sharedOverlayDecoders.values) {
            d.lastReadEndSourceFrame = -1L
        }
    }

    private fun getOrCreateOverlayDecoder(
        key: String,
        path: String,
        isSynchronous: Boolean,
        initialSourceFrame: Long,
        minActiveCap: Int = 1
    ): ClipAudioDecoder? {
        val currentSeq = renderBlockSeq
        val existing = overlayDecoders[key]
        if (existing != null) {
            if (existing.filePath == path) {
                existing.lastUsedBlockSeq = currentSeq
                return existing
            }
            // Item's media path was replaced while preserving item ID; release stale decoder.
            if (overlayDecoders.remove(key, existing)) {
                overlayReadyRamped.remove(key)
                try {
                    prewarmExecutor.execute {
                        try { existing.release() } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {
                    try { existing.release() } catch (_: Throwable) {}
                }
            }
        }
        val configuredCap = (exportMaxOverlayDecoders ?: maxOverlayDecoders).coerceAtLeast(6)
        val cap = maxOf(configuredCap, minActiveCap)
        if (overlayDecoders.size >= cap) {
            // Evict the least-recently-used decoder that was NOT used in the current audio block (Fix H10).
            var victimKey: String? = null
            var oldestSeq = Long.MAX_VALUE
            val iter = overlayDecoders.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val k = entry.key
                val usedSeq = entry.value.lastUsedBlockSeq
                if (usedSeq < currentSeq && usedSeq < oldestSeq) {
                    oldestSeq = usedSeq
                    victimKey = k
                }
            }
            if (victimKey != null) {
                overlayReadyRamped.remove(victimKey)
                val victim = overlayDecoders.remove(victimKey)
                if (victim != null) {
                    try {
                        prewarmExecutor.execute {
                            try { victim.release() } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {
                        try { victim.release() } catch (_: Throwable) {}
                    }
                }
            }
        }

        // Live preview (Rule R10): NEVER synchronously open MediaExtractor/MediaCodec on the
        // 10ms real-time FlowCut-Audio callback; prepare compressed video/audio decoders
        // asynchronously so AudioClock never stalls. Uncompressed PCM .wav files open in <0.2ms
        // without MediaCodec and remain immediately available.
        val isUncompressedWav = path.endsWith(".wav", ignoreCase = true)
        if (!isSynchronous && !isUncompressedWav) {
            if (!isReleased && inFlightOverlayPreps.add(key)) {
                try {
                    prewarmExecutor.execute {
                        try {
                            if (isReleased) return@execute
                            val dec = ClipAudioDecoder(path)
                            dec.prepare()
                            if (isReleased) {
                                try { dec.release() } catch (_: Throwable) {}
                                return@execute
                            }
                            if (dec.isPrepared && initialSourceFrame > 0L) {
                                try { dec.seekToFrame(initialSourceFrame) } catch (_: Throwable) {}
                            }
                            val prev = overlayDecoders.putIfAbsent(key, dec)
                            if (prev != null && prev !== dec) {
                                try { dec.release() } catch (_: Throwable) {}
                            } else {
                                dec.lastUsedBlockSeq = renderBlockSeq
                            }
                        } catch (_: Throwable) {
                        } finally {
                            inFlightOverlayPreps.remove(key)
                        }
                    }
                } catch (_: Throwable) {
                    inFlightOverlayPreps.remove(key)
                }
            }
            return null
        }

        val created = overlayDecoders.computeIfAbsent(key) {
            val dec = ClipAudioDecoder(path)
            dec.prepare()
            dec
        }
        created.lastUsedBlockSeq = currentSeq
        return created
    }

    private fun clipDecoderKey(clip: Clip): String =
        if (clip.id.isNotEmpty()) clip.id else clip.path

    private fun pruneDecoders(keyA: String, keyB: String?, keyNext: String?) {
        if (decoders.size > 3) {
            val iterator = decoders.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val k = entry.key
                if (k != keyA && (keyB == null || k != keyB) && (keyNext == null || k != keyNext)) {
                    val oldDec = entry.value
                    iterator.remove()
                    try {
                        prewarmExecutor.execute {
                            try {
                                oldDec.release()
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {
                        try { oldDec.release() } catch (_: Throwable) {}
                    }
                }
            }
        }
    }

    private fun prewarmClip(clip: Clip, targetSourceUs: Long) {
        if (isReleased) return
        val key = clipDecoderKey(clip)
        try {
            prewarmExecutor.execute {
                if (isReleased) return@execute
                try {
                    val dec = decoders.computeIfAbsent(key) {
                        ClipAudioDecoder(clip)
                    }
                    if (isReleased) {
                        if (decoders.remove(key, dec)) {
                            try { dec.release() } catch (_: Throwable) {}
                        }
                        return@execute
                    }
                    if (dec.isPrepared) {
                        val targetFrame = usToAudioFrames(targetSourceUs)
                        dec.seekToFrame(targetFrame)
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    /**
     * Non-blocking live Main Clip decoder lookup (Rule R10): uncompressed .wav files open
     * immediately (< 0.2 ms), while compressed MP4/AAC clips prepare asynchronously on
     * [prewarmExecutor] so FlowCut-Audio NEVER stalls on MediaExtractor/MediaCodec creation.
     */
    private fun getOrCreateLiveDecoder(clip: Clip, initialSourceFrame: Long): ClipAudioDecoder? {
        val key = clipDecoderKey(clip)
        val existing = decoders[key]
        if (existing != null) {
            if (existing.filePath == clip.path) return existing
            if (decoders.remove(key, existing)) {
                mainReadyRamped.remove(key)
                try {
                    prewarmExecutor.execute {
                        try { existing.release() } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {
                    try { existing.release() } catch (_: Throwable) {}
                }
            }
        }
        val isUncompressedWav = clip.path.endsWith(".wav", ignoreCase = true)
        if (!isUncompressedWav) {
            prewarmMainAt(clip, initialSourceFrame)
            return null
        }
        return decoders.computeIfAbsent(key) { ClipAudioDecoder(clip) }
    }

    private fun getOrCreateDecoder(clip: Clip): ClipAudioDecoder {
        val key = clipDecoderKey(clip)
        return decoders.computeIfAbsent(key) {
            ClipAudioDecoder(clip)
        }
    }

    private fun getOrCreateExportDecoder(clip: Clip): ClipAudioDecoder {
        val key = if (clip.id.isNotEmpty()) clip.id else clip.path
        return exportClipDecoders.computeIfAbsent(key) {
            ClipAudioDecoder(clip)
        }
    }

    private fun pruneExportDecoders(idA: String, idB: String?, idNext: String?) {
        if (exportClipDecoders.size > 3) {
            val iterator = exportClipDecoders.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val k = entry.key
                if (k != idA && (idB == null || k != idB) && (idNext == null || k != idNext)) {
                    val oldDec = entry.value
                    iterator.remove()
                    try { oldDec.release() } catch (_: Throwable) {}
                }
            }
        }
    }

    fun release() {
        isReleased = true
        try {
            prewarmExecutor.shutdownNow()
        } catch (_: Throwable) {}

        val toRelease = ArrayList<ClipAudioDecoder>(
            decoders.size + exportClipDecoders.size + overlayDecoders.size
        )
        toRelease.addAll(decoders.values)
        decoders.clear()

        toRelease.addAll(exportClipDecoders.values)
        exportClipDecoders.clear()

        toRelease.addAll(overlayDecoders.values)
        overlayDecoders.clear()

        lastAIndex = -1
        lastBIndex = -1
        lastPrewarmedClipKey = null
        lastPrewarmedInUs = Long.MIN_VALUE
        isFirstBlockAfterStop = true

        if (toRelease.isEmpty()) return

        val isMain = try {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() == main
        } catch (_: Throwable) {
            false
        }

        val releaseTask = Runnable {
            for (i in toRelease.indices) {
                try { toRelease[i].release() } catch (_: Throwable) {}
            }
        }

        if (isMain) {
            try {
                staticReleaseExecutor.execute(releaseTask)
                return
            } catch (_: Throwable) {}
        }
        releaseTask.run()
    }
}
