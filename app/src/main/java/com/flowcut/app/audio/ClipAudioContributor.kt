package com.flowcut.app.audio

import android.os.Looper
import com.flowcut.app.core.feature.AudioContributor
import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.map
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
    private val overlayDecoderLastUsedBlock = ConcurrentHashMap<String, Long>()
    private val inFlightOverlayPreps = ConcurrentHashMap.newKeySet<String>()
    private var renderBlockSeq: Long = 0L

    // Dedicated single-thread background worker for pre-warming next clips
    private val prewarmExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "FlowCut-AudioPrewarm").apply { isDaemon = true }
    }

    @Volatile
    private var isReleased: Boolean = false

    // Pre-allocated scratch buffers for zero-allocation overlay and transition mixing (Rule R10)
    private val overlayScratch = FloatArray(MAX_SCRATCH_SAMPLES)
    private val syncScratch = FloatArray(MAX_SCRATCH_SAMPLES)
    private val transitionMixScratch = FloatArray(MAX_SCRATCH_SAMPLES)

    // De-click state tracking (~3 ms = 144 frames at 48 kHz)
    private var isFirstBlockAfterStop: Boolean = true
    private var lastAIndex: Int = -1
    private var lastBIndex: Int = -1
    private var lastPrewarmedClipKey: String? = null
    private var lastPrewarmedInUs: Long = Long.MIN_VALUE

    companion object {
        const val DECLICK_RAMP_FRAMES = 144 // 3 ms at 48,000 Hz
        const val LOOKAHEAD_PREWARM_US = 1_000_000L // 1 second lookahead
        const val MAX_SCRATCH_SAMPLES = 19200 // 9600 frames * 2 channels (200 ms at 48 kHz)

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
    }

    override fun render(startFrame: Long, frames: Int, out: FloatArray) {
        if (frames <= 0) return

        try {
            val startTimelineUs = ClipAudioDecoder.framesToUs(startFrame)
            val snapshot = snapshotHolder.current
            val clips = snapshot.project.clips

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
                    // Always include immediate next clip when an active transition exists at aIndex,
                    // even if both clips are split from the same media file.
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
                            val targetInUs = nextClip.map().inUs
                            val nextKey = clipDecoderKey(nextClip)
                            if (lastPrewarmedClipKey != nextKey || lastPrewarmedInUs != targetInUs) {
                                lastPrewarmedClipKey = nextKey
                                lastPrewarmedInUs = targetInUs
                                prewarmClip(nextClip, targetInUs)
                            }
                        }
                    }

                    // Prune excess decoders to prevent hardware codec exhaustion (Rule R10: zero allocations)
                    val keyA = clipDecoderKey(clipA)
                    val keyB = if (bIndex in clips.indices) clipDecoderKey(clips[bIndex]) else null
                    val keyNext = if (m in clips.indices) clipDecoderKey(clips[m]) else null
                    pruneDecoders(keyA, keyB, keyNext)

                    var handledCutSplit = false
                    // Sub-Block Cut Splitting: If 10ms block straddles a hard cut boundary (TransitionType.NONE)
                    if (bIndex == -1 && nextIndex in clips.indices) {
                        val nextClip = clips[nextIndex]
                        val isSamePathContiguous = nextClip.path == clipA.path &&
                                kotlin.math.abs(nextClip.map().inUs - clipA.map().outUs) <= 5_000L

                        if (!isSamePathContiguous) {
                            val clipEndUs = msToUs(snapshot.main.endMs[aIndex])
                            val blockDurationUs = (frames * 1000L) / 48L
                            val blockEndTimelineUs = startTimelineUs + blockDurationUs

                            if (clipEndUs in (startTimelineUs + 1) until blockEndTimelineUs) {
                                val framesBeforeCut = usToAudioFrames(clipEndUs - startTimelineUs).toInt().coerceIn(0, frames)
                                val framesAfterCut = frames - framesBeforeCut

                                out.fill(0f, 0, frames * 2)

                                // 1. Render first N frames from Clip k
                                if (framesBeforeCut > 0) {
                                    val mapA = clipA.map()
                                    if (mapA.speedNum > 0) {
                                        val speedA = if (mapA.speedDen > 0) mapA.speedNum.toFloat() / mapA.speedDen.toFloat() else 1.0f
                                        if (speedA <= 10.0f) {
                                            val decoderA = getOrCreateDecoder(clipA)
                                            val srcUsA = mapA.sourceUs(activeSet.aLocalUs)
                                            val srcFrameA = usToAudioFrames(srcUsA)
                                            val volA = computeEffectiveGain(getClipVolume(clipA.id))
                                            decoderA.readResampled(srcFrameA, framesBeforeCut, speedA, out, 0, volA)
                                        }
                                    }
                                }

                                // 2. Render remaining (frames - N) frames from Clip k + 1
                                if (framesAfterCut > 0) {
                                    val mapNext = nextClip.map()
                                    if (mapNext.speedNum > 0) {
                                        val speedNext = if (mapNext.speedDen > 0) mapNext.speedNum.toFloat() / mapNext.speedDen.toFloat() else 1.0f
                                        if (speedNext <= 10.0f) {
                                            val decoderNext = getOrCreateDecoder(nextClip)
                                            val srcUsNext = mapNext.sourceUs(0L)
                                            val srcFrameNext = usToAudioFrames(srcUsNext)
                                            val volNext = computeEffectiveGain(getClipVolume(nextClip.id))
                                            decoderNext.readResampled(srcFrameNext, framesAfterCut, speedNext, out, framesBeforeCut * 2, volNext)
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
                        out.fill(0f, 0, frames * 2)
                        val isSamePathContiguous = lastAIndex in clips.indices && aIndex in clips.indices &&
                                clips[lastAIndex].path == clipA.path &&
                                kotlin.math.abs(clipA.map().inUs - clips[lastAIndex].map().outUs) <= 5_000L

                        val isCutTransition = (lastAIndex != -1 && lastAIndex != aIndex && lastBIndex == -1 && bIndex == -1 && !isSamePathContiguous)
                        val needsDeclick = isFirstBlockAfterStop || isCutTransition

                        if (bIndex == -1) {
                            // Case 1: Single clip playback
                            val mapA = clipA.map()
                            if (mapA.speedNum > 0) {
                                val speedA = if (mapA.speedDen > 0) mapA.speedNum.toFloat() / mapA.speedDen.toFloat() else 1.0f
                                if (speedA <= 10.0f) {
                                    val decoderA = getOrCreateDecoder(clipA)
                                    val srcUsA = mapA.sourceUs(activeSet.aLocalUs)
                                    val srcFrameA = usToAudioFrames(srcUsA)
                                    val volA = computeEffectiveGain(getClipVolume(clipA.id))

                                    decoderA.readResampled(srcFrameA, frames, speedA, out, 0, volA)

                                    if (needsDeclick) {
                                        applyDeclickRamp(out, 0, frames)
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

                            val mapA = clipA.map()
                            if (mapA.speedNum > 0) {
                                val speedA = if (mapA.speedDen > 0) mapA.speedNum.toFloat() / mapA.speedDen.toFloat() else 1.0f
                                if (speedA <= 10.0f) {
                                    val decoderA = getOrCreateDecoder(clipA)
                                    val srcUsA = mapA.sourceUs(activeSet.aLocalUs)
                                    val srcFrameA = usToAudioFrames(srcUsA)
                                    if (canRamp) {
                                        transitionMixScratch.fill(0f, 0, sampleCount)
                                        decoderA.readResampled(srcFrameA, frames, speedA, transitionMixScratch, 0, 1.0f)
                                        com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                            transitionMixScratch, frames, gainAStart, gainAEnd
                                        )
                                        for (si in 0 until sampleCount) {
                                            out[si] += transitionMixScratch[si]
                                        }
                                    } else {
                                        decoderA.readResampled(srcFrameA, frames, speedA, out, 0, 0.5f * (gainAStart + gainAEnd))
                                    }
                                }
                            }

                            val mapB = clipB.map()
                            if (mapB.speedNum > 0) {
                                val speedB = if (mapB.speedDen > 0) mapB.speedNum.toFloat() / mapB.speedDen.toFloat() else 1.0f
                                if (speedB <= 10.0f) {
                                    val decoderB = getOrCreateDecoder(clipB)
                                    val srcUsB = mapB.sourceUs(activeSet.bLocalUs)
                                    val srcFrameB = usToAudioFrames(srcUsB)
                                    if (canRamp) {
                                        transitionMixScratch.fill(0f, 0, sampleCount)
                                        decoderB.readResampled(srcFrameB, frames, speedB, transitionMixScratch, 0, 1.0f)
                                        com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                            transitionMixScratch, frames, gainBStart, gainBEnd
                                        )
                                        for (si in 0 until sampleCount) {
                                            out[si] += transitionMixScratch[si]
                                        }
                                    } else {
                                        decoderB.readResampled(srcFrameB, frames, speedB, out, 0, 0.5f * (gainBStart + gainBEnd))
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

            // Mix active LayerType.AUDIO overlay items across rows 0..3
            mixAudioOverlays(startTimelineUs, frames, out, isSynchronous = false)

            // Soft limit boosted/mixed audio cleanly (Rule R10: zero allocations)
            val sampleCount = frames * 2
            for (si in 0 until sampleCount) {
                out[si] = softLimit(out[si])
            }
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
                                kotlin.math.abs(nextClip.map().inUs - clipA.map().outUs) <= 5_000L

                        if (!isSamePathContiguous) {
                            val clipEndUs = msToUs(snapshot.main.endMs[aIndex])
                            val blockDurationUs = (frames * 1000L) / 48L
                            val blockEndTimelineUs = startTimelineUs + blockDurationUs

                            if (clipEndUs in (startTimelineUs + 1) until blockEndTimelineUs) {
                                val framesBeforeCut = usToAudioFrames(clipEndUs - startTimelineUs).toInt().coerceIn(0, frames)
                                val framesAfterCut = frames - framesBeforeCut

                                out.fill(0f, 0, frames * 2)

                                if (framesBeforeCut > 0) {
                                    val mapA = clipA.map()
                                    if (mapA.speedNum > 0) {
                                        val speedA = if (mapA.speedDen > 0) mapA.speedNum.toFloat() / mapA.speedDen.toFloat() else 1.0f
                                        if (speedA > 0f && speedA <= 10.0f) {
                                            val decoderA = getOrCreateExportDecoder(clipA)
                                            val srcUsA = mapA.sourceUs(activeSet.aLocalUs)
                                            val srcFrameA = usToAudioFrames(srcUsA)
                                            val rawVolA = exportRenderState?.getClipVolume(clipA.id) ?: getClipVolume(clipA.id)
                                            val volA = computeEffectiveGain(rawVolA)
                                            decoderA.readResampledSynchronous(srcFrameA, framesBeforeCut, speedA, out, 0, volA)
                                        }
                                    }
                                }

                                if (framesAfterCut > 0) {
                                    val mapNext = nextClip.map()
                                    if (mapNext.speedNum > 0) {
                                        val speedNext = if (mapNext.speedDen > 0) mapNext.speedNum.toFloat() / mapNext.speedDen.toFloat() else 1.0f
                                        if (speedNext > 0f && speedNext <= 10.0f) {
                                            val decoderNext = getOrCreateExportDecoder(nextClip)
                                            val srcUsNext = mapNext.sourceUs(0L)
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
                        out.fill(0f, 0, frames * 2)
                        val isSamePathContiguous = lastAIndex in clips.indices && aIndex in clips.indices &&
                                clips[lastAIndex].path == clipA.path &&
                                kotlin.math.abs(clipA.map().inUs - clips[lastAIndex].map().outUs) <= 5_000L

                        val isCutTransition = (lastAIndex != -1 && lastAIndex != aIndex && lastBIndex == -1 && bIndex == -1 && !isSamePathContiguous)
                        val needsDeclick = isFirstBlockAfterStop || isCutTransition

                        if (bIndex == -1) {
                            val mapA = clipA.map()
                            if (mapA.speedNum > 0) {
                                val speedA = if (mapA.speedDen > 0) mapA.speedNum.toFloat() / mapA.speedDen.toFloat() else 1.0f
                                if (speedA > 0f && speedA <= 10.0f) {
                                    val decoderA = getOrCreateExportDecoder(clipA)
                                    val srcUsA = mapA.sourceUs(activeSet.aLocalUs)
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

                            val mapA = clipA.map()
                            if (mapA.speedNum > 0) {
                                val speedA = if (mapA.speedDen > 0) mapA.speedNum.toFloat() / mapA.speedDen.toFloat() else 1.0f
                                if (speedA > 0f && speedA <= 10.0f) {
                                    val decoderA = getOrCreateExportDecoder(clipA)
                                    val srcUsA = mapA.sourceUs(activeSet.aLocalUs)
                                    val srcFrameA = usToAudioFrames(srcUsA)
                                    if (canRamp) {
                                        transitionMixScratch.fill(0f, 0, sampleCount)
                                        decoderA.readResampledSynchronous(srcFrameA, frames, speedA, transitionMixScratch, 0, 1.0f)
                                        com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                            transitionMixScratch, frames, gainAStart, gainAEnd
                                        )
                                        for (si in 0 until sampleCount) {
                                            out[si] += transitionMixScratch[si]
                                        }
                                    } else {
                                        decoderA.readResampledSynchronous(srcFrameA, frames, speedA, out, 0, 0.5f * (gainAStart + gainAEnd))
                                    }
                                }
                            }

                            val mapB = clipB.map()
                            if (mapB.speedNum > 0) {
                                val speedB = if (mapB.speedDen > 0) mapB.speedNum.toFloat() / mapB.speedDen.toFloat() else 1.0f
                                if (speedB > 0f && speedB <= 10.0f) {
                                    val decoderB = getOrCreateExportDecoder(clipB)
                                    val srcUsB = mapB.sourceUs(activeSet.bLocalUs)
                                    val srcFrameB = usToAudioFrames(srcUsB)
                                    if (canRamp) {
                                        transitionMixScratch.fill(0f, 0, sampleCount)
                                        decoderB.readResampledSynchronous(srcFrameB, frames, speedB, transitionMixScratch, 0, 1.0f)
                                        com.flowcut.app.engine.TransitionSyncPolicy.applyStereoGainRamp(
                                            transitionMixScratch, frames, gainBStart, gainBEnd
                                        )
                                        for (si in 0 until sampleCount) {
                                            out[si] += transitionMixScratch[si]
                                        }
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
            mixAudioOverlays(startTimelineUs, frames, out, isSynchronous = true)

            // Soft limit boosted/mixed audio cleanly (Rule R10: zero allocations)
            val sampleCount = frames * 2
            for (si in 0 until sampleCount) {
                out[si] = softLimit(out[si])
            }
        } catch (_: Throwable) {
            // Failure isolation
        }
    }

    /**
     * Zero-allocation additive audio mixing for LayerType.AUDIO overlay items across rows 0..3 (Rule R10).
     */
    private fun mixAudioOverlays(
        startTimelineUs: Long,
        frames: Int,
        out: FloatArray,
        isSynchronous: Boolean
    ) {
        renderBlockSeq++
        val overlays = if (isSynchronous && exportRenderState != null) {
            exportRenderState.audioOverlays
        } else if (hasSyncedAudioOverlays) {
            activeAudioOverlays
        } else {
            PreviewRenderer.currentLayerPlan.items
        }
        val overlayCount = overlays.size
        if (overlayCount == 0) return

        val blockDurationUs = (frames.toLong() * 1_000_000L) / 48000L
        val endTimelineUs = startTimelineUs + blockDurationUs
        val scratch = if (isSynchronous) syncScratch else overlayScratch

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
                initialSourceFrame = sourceStartFrame
            ) ?: continue
            val neededSamples = framesToRender * 2
            if (neededSamples <= scratch.size) {
                scratch.fill(0f, 0, neededSamples)
                if (isSynchronous) {
                    decoder.readResampledSynchronous(sourceStartFrame, framesToRender, item.speed, scratch, 0, 1.0f)
                } else {
                    decoder.readResampled(sourceStartFrame, framesToRender, item.speed, scratch, 0, 1.0f)
                }

                // Check touching adjacent split segments AND sourceInUs continuity to prevent micro-ramping
                // across true continuous splits while still de-clicking non-contiguous edits (Fix M7).
                var hasPrecedingTouching = false
                var hasFollowingTouching = false
                val itemSourceEndUs = item.sourceInUs + (item.durationUs.toDouble() * item.speed.toDouble()).toLong()
                for (j in 0 until overlayCount) {
                    if (j == k) continue
                    val other = overlays[j]
                    if ((other.type == item.type) && other.laneIndex == item.laneIndex && other.mediaPath == path) {
                        if (other.endUs == item.startUs) {
                            val otherSourceEndUs = other.sourceInUs + (other.durationUs.toDouble() * other.speed.toDouble()).toLong()
                            if (kotlin.math.abs(otherSourceEndUs - item.sourceInUs) <= 50_000L) {
                                hasPrecedingTouching = true
                            }
                        }
                        if (other.startUs == item.endUs) {
                            if (kotlin.math.abs(itemSourceEndUs - other.sourceInUs) <= 50_000L) {
                                hasFollowingTouching = true
                            }
                        }
                    }
                }

                val needsStartMicroRamp = (item.startUs >= startTimelineUs && !hasPrecedingTouching && item.fadeInUs == 0L)
                val needsEndMicroRamp = (item.endUs <= endTimelineUs && !hasFollowingTouching && item.fadeOutUs == 0L)
                val rampFrames = 32

                val baseGain = computeEffectiveGain(item.volume)
                val hasAudioAnim = (item.type == LayerType.AUDIO) &&
                    (item.animInType > 0 || item.animOutType > 0 || item.animLoopType > 0)
                val itemDurUs = item.durationUs

                for (f in 0 until framesToRender) {
                    val sampleLocalUs = localItemUs + (f.toLong() * 1_000_000L) / 48000L
                    val sampleTimelinePosUs = renderTimelineUs + (f.toLong() * 1_000_000L) / 48000L
                    val remainingItemUs = (item.endUs - sampleTimelinePosUs).coerceAtLeast(0L)

                    val fadeInGain = if (item.fadeInUs > 0L && sampleLocalUs < item.fadeInUs) {
                        (sampleLocalUs.toFloat() / item.fadeInUs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        1.0f
                    }

                    val fadeOutGain = if (item.fadeOutUs > 0L && remainingItemUs < item.fadeOutUs) {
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

    /**
     * Applies a 2-5ms (144 frames) linear gain ramp to smooth out abrupt audio starts or cuts.
     */
    private fun applyDeclickRamp(out: FloatArray, offset: Int, frames: Int) {
        val rampCount = minOf(frames, DECLICK_RAMP_FRAMES)
        for (f in 0 until rampCount) {
            val factor = f.toFloat() / DECLICK_RAMP_FRAMES.toFloat()
            val lIdx = offset + (f shl 1)
            val rIdx = lIdx + 1
            out[lIdx] *= factor
            out[rIdx] *= factor
        }
    }

    fun onPlaybackStopped() {
        isFirstBlockAfterStop = true
        lastAIndex = -1
        lastBIndex = -1
        lastPrewarmedClipKey = null
        lastPrewarmedInUs = Long.MIN_VALUE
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
        initialSourceFrame: Long
    ): ClipAudioDecoder? {
        val currentSeq = renderBlockSeq
        val existing = overlayDecoders[key]
        if (existing != null) {
            if (existing.filePath == path) {
                overlayDecoderLastUsedBlock[key] = currentSeq
                return existing
            }
            // Item's media path was replaced while preserving item ID; release stale decoder.
            if (overlayDecoders.remove(key, existing)) {
                overlayDecoderLastUsedBlock.remove(key)
                try {
                    prewarmExecutor.execute {
                        try { existing.release() } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {
                    try { existing.release() } catch (_: Throwable) {}
                }
            }
        }
        val cap = (exportMaxOverlayDecoders ?: maxOverlayDecoders).coerceAtLeast(2)
        if (overlayDecoders.size >= cap) {
            // Evict the least-recently-used decoder that was NOT used in the current audio block (Fix H10).
            var victimKey: String? = null
            var oldestSeq = Long.MAX_VALUE
            val iter = overlayDecoders.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val k = entry.key
                val usedSeq = overlayDecoderLastUsedBlock[k] ?: 0L
                if (usedSeq < currentSeq && usedSeq < oldestSeq) {
                    oldestSeq = usedSeq
                    victimKey = k
                }
            }
            if (victimKey != null) {
                overlayDecoderLastUsedBlock.remove(victimKey)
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
                                overlayDecoderLastUsedBlock[key] = renderBlockSeq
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
        overlayDecoderLastUsedBlock[key] = currentSeq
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
        overlayDecoderLastUsedBlock.clear()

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
