package com.flowcut.app.ui.timeline

import androidx.compose.runtime.Immutable
import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.map
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem

/**
 * Immutable, pre-bucketed view of [OverlayItem]s built once when the project overlay list changes.
 * Eliminates repeated 280-item linear scans, type checks, ID lookups, and String allocations inside
 * `TimelineCanvas.onDraw` and `TimelineHitTester`.
 */
@Immutable
class TimelineOverlayIndex private constructor(
    val allItems: List<OverlayItem>,
    val rowAPins: List<OverlayItem>,
    val textItems: List<OverlayItem>,
    val stickerItems: List<OverlayItem>,
    val filterItems: List<OverlayItem>,
    val effectItems: List<OverlayItem>,
    val mosaicItems: List<OverlayItem>,
    val pipItems: List<OverlayItem>,
    private val pipLanes: Array<List<OverlayItem>>,
    val activePipLaneCount: Int,
    val maxPipDurationUs: Long,
    val audioItems: List<OverlayItem>,
    private val byId: Map<String, OverlayItem>,
    private val singleLineTexts: Map<String, String>,
    private val audioDisplayLabels: Map<String, String>
) {
    val hasPipItems: Boolean get() = pipItems.isNotEmpty()
    val hasAudioItems: Boolean get() = audioItems.isNotEmpty()

    fun findById(id: String?): OverlayItem? = if (id.isNullOrEmpty()) null else byId[id]

    fun pipLaneItems(laneIndex: Int): List<OverlayItem> =
        if (laneIndex in pipLanes.indices) pipLanes[laneIndex] else emptyList()

    fun pinsForFocusedType(focusedType: LayerType?): List<OverlayItem> = when (focusedType) {
        null -> rowAPins
        LayerType.TEXT -> textItems
        LayerType.STICKER -> stickerItems
        LayerType.FILTER -> filterItems
        LayerType.EFFECT -> effectItems
        LayerType.MOSAIC -> mosaicItems
        LayerType.VIDEO, LayerType.IMAGE -> pipItems
        LayerType.AUDIO -> audioItems
    }

    /** Returns precomputed single-line label for Row B/pins without per-frame `.replace()` allocations. */
    fun getSingleLineText(item: OverlayItem): String =
        singleLineTexts[item.id] ?: item.text

    /** Returns precomputed `"🎤 ..."` or `"♪ ..."` label without per-frame string interpolation. */
    fun getAudioDisplayLabel(item: OverlayItem): String =
        audioDisplayLabels[item.id] ?: formatAudioLabel(item)

    companion object {
        val EMPTY = TimelineOverlayIndex(
            allItems = emptyList(),
            rowAPins = emptyList(),
            textItems = emptyList(),
            stickerItems = emptyList(),
            filterItems = emptyList(),
            effectItems = emptyList(),
            mosaicItems = emptyList(),
            pipItems = emptyList(),
            pipLanes = Array(4) { emptyList() },
            activePipLaneCount = 0,
            maxPipDurationUs = 0L,
            audioItems = emptyList(),
            byId = emptyMap(),
            singleLineTexts = emptyMap(),
            audioDisplayLabels = emptyMap()
        )

        private fun formatAudioLabel(item: OverlayItem): String {
            return if (item.audioSubType == 1) {
                "🎤 ${if (item.text.isNotEmpty()) item.text else "1"}"
            } else {
                "♪ ${if (item.text.isNotEmpty()) item.text else "Sound"}"
            }
        }

        fun build(items: List<OverlayItem>): TimelineOverlayIndex {
            if (items.isEmpty()) return EMPTY

            val rowAPins = ArrayList<OverlayItem>(items.size)
            val textItems = ArrayList<OverlayItem>()
            val stickerItems = ArrayList<OverlayItem>()
            val filterItems = ArrayList<OverlayItem>()
            val effectItems = ArrayList<OverlayItem>()
            val mosaicItems = ArrayList<OverlayItem>()
            val pipItems = ArrayList<OverlayItem>()
            val laneLists = Array(4) { ArrayList<OverlayItem>() }
            val audioItems = ArrayList<OverlayItem>()
            val byId = HashMap<String, OverlayItem>((items.size * 4) / 3 + 2)
            val singleLineTexts = HashMap<String, String>()
            val audioLabels = HashMap<String, String>()

            var maxPipLane = -1
            var maxPipDurUs = 0L

            for (i in items.indices) {
                val item = items[i]
                byId[item.id] = item
                if (item.text.indexOf('\n') >= 0) {
                    singleLineTexts[item.id] = item.text.replace('\n', ' ')
                }
                when (item.type) {
                    LayerType.VIDEO, LayerType.IMAGE -> {
                        pipItems.add(item)
                        val lane = item.laneIndex.coerceIn(0, 3)
                        laneLists[lane].add(item)
                        if (lane > maxPipLane) maxPipLane = lane
                        val durUs = (item.endUs - item.startUs).coerceAtLeast(0L)
                        if (durUs > maxPipDurUs) maxPipDurUs = durUs
                    }
                    LayerType.AUDIO -> {
                        audioItems.add(item)
                        audioLabels[item.id] = formatAudioLabel(item)
                    }
                    LayerType.TEXT -> {
                        rowAPins.add(item)
                        textItems.add(item)
                    }
                    LayerType.STICKER -> {
                        rowAPins.add(item)
                        stickerItems.add(item)
                    }
                    LayerType.FILTER -> {
                        rowAPins.add(item)
                        filterItems.add(item)
                    }
                    LayerType.EFFECT -> {
                        rowAPins.add(item)
                        effectItems.add(item)
                    }
                    LayerType.MOSAIC -> {
                        rowAPins.add(item)
                        mosaicItems.add(item)
                    }
                }
            }

            val pipLanesArray: Array<List<OverlayItem>> = Array(4) { idx -> laneLists[idx] }
            return TimelineOverlayIndex(
                allItems = items,
                rowAPins = rowAPins,
                textItems = textItems,
                stickerItems = stickerItems,
                filterItems = filterItems,
                effectItems = effectItems,
                mosaicItems = mosaicItems,
                pipItems = pipItems,
                pipLanes = pipLanesArray,
                activePipLaneCount = if (maxPipLane >= 0) maxPipLane + 1 else 0,
                maxPipDurationUs = maxPipDurUs,
                audioItems = audioItems,
                byId = byId,
                singleLineTexts = singleLineTexts,
                audioDisplayLabels = audioLabels
            )
        }
    }
}

/**
 * Caches [TimeMap] instances per clip so `TimelineCanvas.onDraw` avoids calling `Clip.map()`
 * (which allocates a new [TimeMap] whenever `clip.timeMap == null`) on every waveform tick.
 */
class TimelineClipMapCache {
    private var cachedClipsRef: List<Clip>? = null
    private var cachedMaps: Array<TimeMap> = emptyArray()

    fun getMaps(clips: List<Clip>): Array<TimeMap> {
        if (clips === cachedClipsRef && cachedMaps.size == clips.size) {
            return cachedMaps
        }
        val arr = Array(clips.size) { idx -> clips[idx].map() }
        cachedClipsRef = clips
        cachedMaps = arr
        return arr
    }
}
