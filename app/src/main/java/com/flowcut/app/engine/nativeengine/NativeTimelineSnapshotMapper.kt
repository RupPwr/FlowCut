package com.flowcut.app.engine.nativeengine

import com.flowcut.app.core.model.TransitionConstraints
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

/**
 * Pure Kotlin representation of a single video item inside an immutable versioned snapshot
 * pushed to C++ `NativeTimelineGraph`.
 */
data class NativeSnapshotVideoItem(
    val itemId: Int,
    val stableKey: String,
    val mediaUri: String,
    val isMain: Boolean,
    val zOrder: Int,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val sourceStartUs: Long,
    val sourceEndUs: Long,
    val speedNum: Int,
    val speedDen: Int,
    val isFreeze: Boolean,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotation: Int,
    val frameRate: Int,
    val isStill: Boolean,
    val transform: NativeSlotTransform,
    val filterPresetId: Int = 0,
    val filterIntensity: Float = 0.8f,
    val effectPresetId: Int = 0,
    val effectIntensity: Float = 0.7f,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f
) {
    val playbackRate: Float
        get() = if (isFreeze || speedNum <= 0 || speedDen <= 0) 0f else speedNum.toFloat() / speedDen.toFloat()

    fun hasSameMediaIdentity(other: NativeSnapshotVideoItem): Boolean =
        isMain == other.isMain && isStill == other.isStill && mediaUri == other.mediaUri

    fun hasSameTimingOrParams(other: NativeSnapshotVideoItem): Boolean =
        zOrder == other.zOrder &&
            timelineStartUs == other.timelineStartUs &&
            timelineEndUs == other.timelineEndUs &&
            sourceStartUs == other.sourceStartUs &&
            sourceEndUs == other.sourceEndUs &&
            speedNum == other.speedNum &&
            speedDen == other.speedDen &&
            isFreeze == other.isFreeze &&
            displayWidth == other.displayWidth &&
            displayHeight == other.displayHeight &&
            rotation == other.rotation &&
            frameRate == other.frameRate &&
            transform == other.transform &&
            filterPresetId == other.filterPresetId &&
            filterIntensity == other.filterIntensity &&
            effectPresetId == other.effectPresetId &&
            effectIntensity == other.effectIntensity &&
            brightness == other.brightness &&
            contrast == other.contrast &&
            saturation == other.saturation
}

data class NativeSnapshotAudioItem(
    val itemId: Int,
    val stableKey: String,
    val mediaUri: String,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val sourceStartUs: Long,
    val sourceEndUs: Long,
    val speedNum: Int,
    val speedDen: Int,
    val isFreeze: Boolean,
    val volume: Float,
    val muted: Boolean,
    val fadeInUs: Long,
    val fadeOutUs: Long,
    val trackKind: Int = NativeAudioTrackSpec.TRACK_KIND_MAIN
) {
    val speed: Float
        get() = if (isFreeze || speedNum <= 0 || speedDen <= 0) 1.0f else speedNum.toFloat() / speedDen.toFloat()
}

data class NativeSnapshotTransitionItem(
    val junctionIndex: Int,
    val typeGlId: Int,
    val durationUs: Long,
    val timelineStartUs: Long,
    val timelineEndUs: Long
)

data class NativeTimelineSnapshotData(
    val version: Long,
    val totalDurationUs: Long,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val canvasFps: Float,
    val mainClips: List<NativeSnapshotVideoItem>,
    val overlayClips: List<NativeSnapshotVideoItem>,
    val audioItems: List<NativeSnapshotAudioItem>,
    val transitions: List<NativeSnapshotTransitionItem>
)

enum class IncrementalVideoDiffKind {
    ADDED,
    REMOVED,
    MEDIA_CHANGED,
    TRANSFORM_OR_PARAMS_ONLY
}

data class IncrementalVideoDiffEntry(
    val itemId: Int,
    val stableKey: String,
    val isMain: Boolean,
    val kind: IncrementalVideoDiffKind,
    val item: NativeSnapshotVideoItem?
)

/**
 * Compact Kotlin -> C++ snapshot mapper & little-endian direct `ByteBuffer` serializer.
 *
 * Matches `app/src/main/cpp/core/NativeTimelineSnapshot.cpp` (magic `'FCSN'`, format v2) byte-for-byte,
 * mirrors `com.flowcut.app.core.timeline.MainIndex` & `TimeMap` microsecond-for-microsecond, and
 * includes Main clip audio, PiP video audio, and unlimited `LayerType.AUDIO` overlay tracks.
 */
object NativeTimelineSnapshotMapper {

    const val WIRE_MAGIC: Int = 0x4E534346 // 'FCSN' little-endian
    const val WIRE_FORMAT_VERSION: Int = 2

    /** Deterministic positive 31-bit layer ID from stable clip/overlay string key. */
    fun stableItemId(isMain: Boolean, stableKey: String): Int {
        var hash = if (isMain) 0x1A2B3C4D else 0x5E6F7A8B
        for (ch in stableKey) {
            hash = (hash * 31) xor ch.code
        }
        val positive = hash and 0x7FFFFFFF
        return if (positive == 0) 1 else positive
    }

    /**
     * Maps current Kotlin editor state into an immutable versioned [NativeTimelineSnapshotData].
     * Respects `MainIndex` transition overlap rules, exact rational `TimeMap` bounds, and includes
     * all valid `LayerType.AUDIO` overlay tracks with fades, volume, mute, and speed.
     */
    fun buildSnapshot(
        version: Long,
        clips: List<Clip>,
        overlays: List<OverlayItem>,
        aspectRatio: Float,
        clipTimeMaps: Map<String, TimeMap> = emptyMap(),
        transitions: List<Transition> = emptyList(),
        canvasFps: Float = 30f
    ): NativeTimelineSnapshotData {
        val safeAspect = if (aspectRatio.isFinite() && aspectRatio > 0.05f) aspectRatio else 16f / 9f
        val (canvasW, canvasH) = NativePreviewLayoutMath.computePreviewFboDimensions(
            safeAspect,
            NativePreviewLayoutMath.CAP_HIGH_SHORT_SIDE_PX
        )

        val n = clips.size
        val durMs = LongArray(n) { clips[it].durationMs.coerceAtLeast(1L) }
        val overlapMs = LongArray(maxOf(0, n - 1)) { j ->
            val raw = transitions.getOrNull(j)
            if (raw != null &&
                raw.type != TransitionType.NONE &&
                raw.durationMs > 0L &&
                TransitionConstraints.isEligible(durMs[j], durMs[j + 1])
            ) {
                TransitionConstraints.clampDurationMs(raw.durationMs, durMs[j], durMs[j + 1])
            } else {
                0L
            }
        }

        val mainItems = ArrayList<NativeSnapshotVideoItem>(n)
        val transitionItems = ArrayList<NativeSnapshotTransitionItem>(maxOf(0, n - 1))
        val audioItems = ArrayList<NativeSnapshotAudioItem>(n + overlays.size)

        var cursorMs = 0L
        for (i in 0 until n) {
            val clip = clips[i]
            val startUs = msToUs(cursorMs)
            val endMs = cursorMs + durMs[i]
            val endUs = msToUs(endMs)
            val tm = clipTimeMaps[clip.id]
            val isFreeze = clip.isStill || (tm != null && tm.speedNum == 0)
            val srcStartUs = tm?.inUs ?: 0L
            val srcEndUs = tm?.outUs ?: if (clip.isStill) 0L else msToUs(durMs[i])
            val speedNum = tm?.speedNum ?: if (clip.isStill) 0 else 1
            val speedDen = tm?.speedDen ?: if (clip.isStill) 100 else 1

            val mediaAspect = if (clip.displayWidth > 0 && clip.displayHeight > 0) {
                clip.displayWidth.toFloat() / clip.displayHeight.toFloat()
            } else {
                safeAspect
            }
            val (fitX, fitY) = NativePreviewLayoutMath.computeAspectFitScale(mediaAspect, safeAspect)
            val itemId = stableItemId(isMain = true, stableKey = clip.id)

            mainItems.add(
                NativeSnapshotVideoItem(
                    itemId = itemId,
                    stableKey = clip.id,
                    mediaUri = clip.path,
                    isMain = true,
                    zOrder = 0,
                    timelineStartUs = startUs,
                    timelineEndUs = endUs,
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = isFreeze,
                    displayWidth = clip.displayWidth,
                    displayHeight = clip.displayHeight,
                    rotation = clip.rotation,
                    frameRate = clip.frameRate.coerceIn(15, 60),
                    isStill = clip.isStill,
                    transform = NativeSlotTransform(
                        centerX = 0.5f,
                        centerY = 0.5f,
                        scaleX = fitX,
                        scaleY = fitY,
                        opacity = 1.0f,
                        visible = true
                    ),
                    filterPresetId = clip.renderParams.filter.filterPresetId,
                    filterIntensity = clip.renderParams.filter.filterIntensity,
                    effectPresetId = clip.renderParams.filter.effectPresetId,
                    effectIntensity = clip.renderParams.filter.effectIntensity
                )
            )

            if (!clip.isStill && clip.path.isNotBlank()) {
                audioItems.add(
                    NativeSnapshotAudioItem(
                        itemId = itemId,
                        stableKey = clip.id,
                        mediaUri = clip.path,
                        timelineStartUs = startUs,
                        timelineEndUs = endUs,
                        sourceStartUs = srcStartUs,
                        sourceEndUs = srcEndUs,
                        speedNum = speedNum,
                        speedDen = speedDen,
                        isFreeze = isFreeze,
                        volume = 1.0f,
                        muted = false,
                        fadeInUs = 0L,
                        fadeOutUs = 0L,
                        trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN
                    )
                )
            }

            if (i < n - 1) {
                val dMs = overlapMs[i]
                if (dMs > 0L) {
                    val transStartUs = msToUs(endMs - dMs)
                    val transEndUs = endUs
                    transitionItems.add(
                        NativeSnapshotTransitionItem(
                            junctionIndex = i,
                            typeGlId = transitions[i].type.glId,
                            durationUs = msToUs(dMs),
                            timelineStartUs = transStartUs,
                            timelineEndUs = transEndUs
                        )
                    )
                }
                cursorMs = endMs - dMs
            } else {
                cursorMs = endMs
            }
        }

        val totalDurationUs = if (n == 0) 0L else msToUs(cursorMs)

        // PiP video overlays (up to 4 simultaneous visible PiPs)
        val videoOverlays = overlays.asSequence()
            .filter { it.type == LayerType.VIDEO && it.mediaPath.isNotBlank() && it.isValid() }
            .sortedBy { it.zIndex }
            .take(NativeVideoLayerSpec.MAX_ACTIVE_PIP)
            .toList()

        val overlayItems = ArrayList<NativeSnapshotVideoItem>(videoOverlays.size)
        for (ov in videoOverlays) {
            val itemId = stableItemId(isMain = false, stableKey = ov.id)
            val safeSpeed = if (ov.speed.isFinite() && ov.speed > 0.01f) ov.speed.coerceIn(0.1f, 8.0f) else 1.0f
            val speedNum = (safeSpeed * 1000f).roundToInt().coerceAtLeast(1)
            val speedDen = 1000
            val durUs = (ov.endUs - ov.startUs).coerceAtLeast(1L)
            val srcStartUs = ov.sourceInUs.coerceAtLeast(0L)
            val srcEndUs = srcStartUs + (durUs * speedNum / speedDen)
            val tr = ov.transform

            overlayItems.add(
                NativeSnapshotVideoItem(
                    itemId = itemId,
                    stableKey = ov.id,
                    mediaUri = ov.mediaPath,
                    isMain = false,
                    zOrder = ov.zIndex,
                    timelineStartUs = ov.startUs.coerceAtLeast(0L),
                    timelineEndUs = ov.endUs.coerceAtLeast(ov.startUs + 1L),
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = false,
                    displayWidth = ov.intrinsicWidth,
                    displayHeight = ov.intrinsicHeight,
                    rotation = 0,
                    frameRate = 30,
                    isStill = false,
                    transform = NativeSlotTransform(
                        centerX = 0.5f + tr.panX,
                        centerY = 0.5f + tr.panY,
                        scaleX = tr.scale,
                        scaleY = tr.scale,
                        rotationRad = Math.toRadians(tr.rotationDeg.toDouble()).toFloat(),
                        cropL = ov.cropLeft,
                        cropT = ov.cropTop,
                        cropR = ov.cropRight,
                        cropB = ov.cropBottom,
                        opacity = tr.opacity,
                        visible = true
                    ),
                    filterPresetId = ov.filterPresetId,
                    filterIntensity = ov.filterIntensity,
                    effectPresetId = ov.effectPresetId,
                    effectIntensity = ov.effectIntensity,
                    brightness = ov.adjustBrightness,
                    contrast = ov.adjustContrast,
                    saturation = ov.adjustSaturation
                )
            )

            audioItems.add(
                NativeSnapshotAudioItem(
                    itemId = itemId,
                    stableKey = ov.id,
                    mediaUri = ov.mediaPath,
                    timelineStartUs = ov.startUs.coerceAtLeast(0L),
                    timelineEndUs = ov.endUs.coerceAtLeast(ov.startUs + 1L),
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = false,
                    volume = ov.volume,
                    muted = ov.volume <= 0.001f,
                    fadeInUs = ov.fadeInUs.coerceAtLeast(0L),
                    fadeOutUs = ov.fadeOutUs.coerceAtLeast(0L),
                    trackKind = NativeAudioTrackSpec.TRACK_KIND_PIP
                )
            )
        }

        // Dedicated LayerType.AUDIO tracks (unlimited — voiceovers, BGM, SFX)
        val audioOverlays = overlays.asSequence()
            .filter { it.type == LayerType.AUDIO && it.mediaPath.isNotBlank() && it.isValid() }
            .sortedWith(compareBy<OverlayItem> { it.laneIndex }.thenBy { it.startUs }.thenBy { it.id })
            .toList()

        for (aud in audioOverlays) {
            val itemId = stableItemId(isMain = false, stableKey = "audio:${aud.id}")
            val safeSpeed = if (aud.speed.isFinite() && aud.speed > 0.01f) {
                aud.speed.coerceIn(NativeAudioTrackSpec.MIN_SPEED, NativeAudioTrackSpec.MAX_SPEED)
            } else {
                1.0f
            }
            val speedNum = (safeSpeed * 1000f).roundToInt().coerceAtLeast(1)
            val speedDen = 1000
            val durUs = (aud.endUs - aud.startUs).coerceAtLeast(1L)
            val srcStartUs = aud.sourceInUs.coerceAtLeast(0L)
            val srcEndUs = srcStartUs + (durUs * speedNum / speedDen)

            audioItems.add(
                NativeSnapshotAudioItem(
                    itemId = itemId,
                    stableKey = aud.id,
                    mediaUri = aud.mediaPath,
                    timelineStartUs = aud.startUs.coerceAtLeast(0L),
                    timelineEndUs = aud.endUs.coerceAtLeast(aud.startUs + 1L),
                    sourceStartUs = srcStartUs,
                    sourceEndUs = srcEndUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isFreeze = false,
                    volume = aud.volume.coerceIn(NativeAudioTrackSpec.MIN_VOLUME, NativeAudioTrackSpec.MAX_VOLUME),
                    muted = aud.volume <= 0.001f,
                    fadeInUs = aud.fadeInUs.coerceAtLeast(0L),
                    fadeOutUs = aud.fadeOutUs.coerceAtLeast(0L),
                    trackKind = NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY
                )
            )
        }

        return NativeTimelineSnapshotData(
            version = version,
            totalDurationUs = totalDurationUs,
            canvasWidth = canvasW,
            canvasHeight = canvasH,
            canvasFps = canvasFps,
            mainClips = mainItems,
            overlayClips = overlayItems,
            audioItems = audioItems,
            transitions = transitionItems
        )
    }

    /**
     * Pure Kotlin mirror of `NativeTimelineGraph::computeDiff` so `NativePreviewController`
     * attaches/detaches ONLY `Added`, `Removed`, or `MediaChanged` video layers without ever
     * tearing down decoders on trim/speed/transform/param edits.
     */
    fun computeIncrementalVideoDiff(
        prev: NativeTimelineSnapshotData?,
        next: NativeTimelineSnapshotData
    ): List<IncrementalVideoDiffEntry> {
        fun keyOf(item: NativeSnapshotVideoItem): String =
            (if (item.isMain) "M:" else "O:") + item.stableKey

        val prevMap = LinkedHashMap<String, NativeSnapshotVideoItem>()
        if (prev != null) {
            prev.mainClips.forEach { prevMap.putIfAbsent(keyOf(it), it) }
            prev.overlayClips.forEach { prevMap.putIfAbsent(keyOf(it), it) }
        }

        val nextMap = LinkedHashMap<String, NativeSnapshotVideoItem>()
        next.mainClips.forEach { nextMap.putIfAbsent(keyOf(it), it) }
        next.overlayClips.forEach { nextMap.putIfAbsent(keyOf(it), it) }

        val changes = ArrayList<IncrementalVideoDiffEntry>()

        for ((key, prevItem) in prevMap) {
            if (!nextMap.containsKey(key)) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = prevItem.itemId,
                        stableKey = prevItem.stableKey,
                        isMain = prevItem.isMain,
                        kind = IncrementalVideoDiffKind.REMOVED,
                        item = null
                    )
                )
            }
        }

        for ((key, nextItem) in nextMap) {
            val prevItem = prevMap[key]
            if (prevItem == null) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = nextItem.itemId,
                        stableKey = nextItem.stableKey,
                        isMain = nextItem.isMain,
                        kind = IncrementalVideoDiffKind.ADDED,
                        item = nextItem
                    )
                )
            } else if (!prevItem.hasSameMediaIdentity(nextItem)) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = nextItem.itemId,
                        stableKey = nextItem.stableKey,
                        isMain = nextItem.isMain,
                        kind = IncrementalVideoDiffKind.MEDIA_CHANGED,
                        item = nextItem
                    )
                )
            } else if (!prevItem.hasSameTimingOrParams(nextItem)) {
                changes.add(
                    IncrementalVideoDiffEntry(
                        itemId = nextItem.itemId,
                        stableKey = nextItem.stableKey,
                        isMain = nextItem.isMain,
                        kind = IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY,
                        item = nextItem
                    )
                )
            }
        }
        return changes
    }

    /**
     * Serializes [snapshot] into a little-endian direct [ByteBuffer] matching
     * `NativeTimelineSnapshot::deserialize` (wire format v2).
     */
    fun serializeToDirectBuffer(
        snapshot: NativeTimelineSnapshotData,
        reuseBuffer: ByteBuffer? = null
    ): Pair<ByteBuffer, Int> {
        val neededBytes = estimateSizeBytes(snapshot)
        val buf = if (reuseBuffer != null && reuseBuffer.isDirect && reuseBuffer.capacity() >= neededBytes) {
            reuseBuffer.clear()
            reuseBuffer.order(ByteOrder.LITTLE_ENDIAN)
            reuseBuffer
        } else {
            ByteBuffer.allocateDirect(maxOf(neededBytes, 4096)).order(ByteOrder.LITTLE_ENDIAN)
        }

        // Header (52 bytes)
        buf.putInt(WIRE_MAGIC)
        buf.putInt(WIRE_FORMAT_VERSION)
        buf.putLong(snapshot.version)
        buf.putLong(snapshot.totalDurationUs)
        buf.putInt(snapshot.canvasWidth)
        buf.putInt(snapshot.canvasHeight)
        buf.putFloat(snapshot.canvasFps)
        buf.putInt(snapshot.mainClips.size)
        buf.putInt(snapshot.overlayClips.size)
        buf.putInt(snapshot.audioItems.size)
        buf.putInt(snapshot.transitions.size)

        for (item in snapshot.mainClips) {
            writeVideoItem(buf, item)
        }
        for (item in snapshot.overlayClips) {
            writeVideoItem(buf, item)
        }
        for (item in snapshot.audioItems) {
            writeAudioItem(buf, item)
        }
        for (tr in snapshot.transitions) {
            buf.putInt(tr.junctionIndex)
            buf.putInt(tr.typeGlId)
            buf.putLong(tr.durationUs)
            buf.putLong(tr.timelineStartUs)
            buf.putLong(tr.timelineEndUs)
        }

        val written = buf.position()
        buf.flip()
        return buf to written
    }

    private fun estimateSizeBytes(s: NativeTimelineSnapshotData): Int {
        var total = 64
        fun videoSize(v: NativeSnapshotVideoItem): Int =
            220 + v.stableKey.length * 3 + v.mediaUri.length * 3
        fun audioSize(a: NativeSnapshotAudioItem): Int =
            148 + a.stableKey.length * 3 + a.mediaUri.length * 3
        s.mainClips.forEach { total += videoSize(it) }
        s.overlayClips.forEach { total += videoSize(it) }
        s.audioItems.forEach { total += audioSize(it) }
        total += s.transitions.size * 36
        return total
    }

    private fun writeString(buf: ByteBuffer, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        buf.putInt(bytes.size)
        buf.put(bytes)
    }

    private fun writeSingleSegmentTimeMap(
        buf: ByteBuffer,
        timelineDurUs: Long,
        srcStartUs: Long,
        srcEndUs: Long,
        speedNum: Int,
        speedDen: Int,
        isFreeze: Boolean
    ) {
        buf.putInt(1)
        buf.putLong(0L)
        buf.putLong(timelineDurUs.coerceAtLeast(0L))
        buf.putLong(srcStartUs.coerceAtLeast(0L))
        buf.putLong(srcEndUs.coerceAtLeast(srcStartUs.coerceAtLeast(0L)))
        buf.putInt(if (isFreeze) 0 else speedNum.coerceAtLeast(0))
        buf.putInt(speedDen.coerceAtLeast(1))
        buf.put(if (isFreeze) 1.toByte() else 0.toByte())
    }

    private fun writeVideoItem(buf: ByteBuffer, item: NativeSnapshotVideoItem) {
        buf.putInt(item.itemId)
        writeString(buf, item.stableKey)
        writeString(buf, item.mediaUri)
        buf.put(if (item.isMain) 1.toByte() else 0.toByte())
        buf.putInt(item.zOrder)
        buf.putLong(item.timelineStartUs)
        buf.putLong(item.timelineEndUs)
        writeSingleSegmentTimeMap(
            buf = buf,
            timelineDurUs = item.timelineEndUs - item.timelineStartUs,
            srcStartUs = item.sourceStartUs,
            srcEndUs = item.sourceEndUs,
            speedNum = item.speedNum,
            speedDen = item.speedDen,
            isFreeze = item.isFreeze
        )
        buf.putInt(item.displayWidth)
        buf.putInt(item.displayHeight)
        buf.putInt(item.rotation)
        buf.putInt(item.frameRate)
        buf.put(if (item.isStill) 1.toByte() else 0.toByte())
        buf.putFloat(item.transform.centerX)
        buf.putFloat(item.transform.centerY)
        buf.putFloat(item.transform.scaleX)
        buf.putFloat(item.transform.scaleY)
        buf.putFloat(item.transform.rotationRad)
        buf.putFloat(item.transform.cropL)
        buf.putFloat(item.transform.cropT)
        buf.putFloat(item.transform.cropR)
        buf.putFloat(item.transform.cropB)
        buf.putFloat(item.transform.opacity)
        buf.put(if (item.transform.visible) 1.toByte() else 0.toByte())
        buf.putInt(item.filterPresetId)
        buf.putFloat(item.filterIntensity)
        buf.putInt(item.effectPresetId)
        buf.putFloat(item.effectIntensity)
        buf.putFloat(item.brightness)
        buf.putFloat(item.contrast)
        buf.putFloat(item.saturation)
    }

    private fun writeAudioItem(buf: ByteBuffer, item: NativeSnapshotAudioItem) {
        buf.putInt(item.itemId)
        writeString(buf, item.stableKey)
        writeString(buf, item.mediaUri)
        buf.putLong(item.timelineStartUs)
        buf.putLong(item.timelineEndUs)
        writeSingleSegmentTimeMap(
            buf = buf,
            timelineDurUs = item.timelineEndUs - item.timelineStartUs,
            srcStartUs = item.sourceStartUs,
            srcEndUs = item.sourceEndUs,
            speedNum = item.speedNum,
            speedDen = item.speedDen,
            isFreeze = item.isFreeze
        )
        buf.putFloat(item.volume)
        buf.put(if (item.muted) 1.toByte() else 0.toByte())
        buf.putLong(item.fadeInUs)
        buf.putLong(item.fadeOutUs)
        buf.putInt(item.trackKind)
    }
}
