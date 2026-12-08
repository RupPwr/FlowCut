package com.flowcut.app.ui.timeline

import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem

/**
 * Immutable pre-bucketed overlay index built once per overlay-list change so TimelineCanvas
 * draw passes and TimelineHitTester lookups avoid O(N) filtering and string allocations
 * every vsync frame (Rule R10).
 */
class TimelineOverlayIndex private constructor(
    val rowAPins: List<OverlayItem>,
    val textItems: List<OverlayItem>,
    val stickerItems: List<OverlayItem>,
    val filterItems: List<OverlayItem>,
    val effectItems: List<OverlayItem>,
    val mosaicItems: List<OverlayItem>,
    val pipItems: List<OverlayItem>,
    val audioItems: List<OverlayItem>,
    private val pipLanes: Array<List<OverlayItem>>,
    val activePipLaneCount: Int,
    val maxPipDurationUs: Long,
    val hasVideoPipItems: Boolean,
    private val byId: Map<String, OverlayItem>,
    private val singleLineTexts: Map<String, String>,
    private val audioDisplayLabels: Map<String, String>
) {
    val hasPipItems: Boolean
        get() = pipItems.isNotEmpty()

    val hasAudioItems: Boolean
        get() = audioItems.isNotEmpty()

    fun pipLaneItems(lane: Int): List<OverlayItem> {
        return if (lane in pipLanes.indices) pipLanes[lane] else emptyList()
    }

    fun findById(id: String?): OverlayItem? {
        if (id == null) return null
        return byId[id]
    }

    fun getSingleLineText(item: OverlayItem): String {
        return singleLineTexts[item.id] ?: sanitizeSingleLine(item.text)
    }

    fun getAudioDisplayLabel(item: OverlayItem): String {
        return audioDisplayLabels[item.id] ?: formatAudioLabel(item)
    }

    companion object {
        private const val MAX_PIP_LANES = 4

        val EMPTY: TimelineOverlayIndex = TimelineOverlayIndex(
            rowAPins = emptyList(),
            textItems = emptyList(),
            stickerItems = emptyList(),
            filterItems = emptyList(),
            effectItems = emptyList(),
            mosaicItems = emptyList(),
            pipItems = emptyList(),
            audioItems = emptyList(),
            pipLanes = Array(MAX_PIP_LANES) { emptyList() },
            activePipLaneCount = 0,
            maxPipDurationUs = 0L,
            hasVideoPipItems = false,
            byId = emptyMap(),
            singleLineTexts = emptyMap(),
            audioDisplayLabels = emptyMap()
        )

        private fun sanitizeSingleLine(raw: String): String {
            if (raw.isEmpty()) return ""
            return raw.replace('\r', ' ').replace('\n', ' ').trim()
        }

        private fun formatAudioLabel(item: OverlayItem): String {
            val clean = sanitizeSingleLine(item.text)
            val fallbackName = (item.laneIndex.coerceAtLeast(0) + 1).toString()
            val title = if (clean.isNotEmpty()) clean else fallbackName
            return if (item.audioSubType == 1) {
                "🎤 $title"
            } else {
                "♪ $title"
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
            val audioItems = ArrayList<OverlayItem>()
            val pipLaneBuckets = Array(MAX_PIP_LANES) { ArrayList<OverlayItem>() }
            val byId = HashMap<String, OverlayItem>(items.size * 2)
            val singleLineTexts = HashMap<String, String>()
            val audioDisplayLabels = HashMap<String, String>()

            var maxPipLaneIdx = -1
            var maxPipDurationUs = 0L
            var hasVideoPipItems = false

            for (i in items.indices) {
                val item = items[i]
                byId[item.id] = item
                when (item.type) {
                    LayerType.TEXT -> {
                        rowAPins.add(item)
                        textItems.add(item)
                        singleLineTexts[item.id] = sanitizeSingleLine(item.text)
                    }
                    LayerType.STICKER -> {
                        rowAPins.add(item)
                        stickerItems.add(item)
                        singleLineTexts[item.id] = sanitizeSingleLine(item.text)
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
                    LayerType.VIDEO, LayerType.IMAGE -> {
                        pipItems.add(item)
                        if (item.type == LayerType.VIDEO && item.mediaPath.isNotEmpty()) {
                            hasVideoPipItems = true
                        }
                        val lane = item.laneIndex.coerceIn(0, MAX_PIP_LANES - 1)
                        pipLaneBuckets[lane].add(item)
                        if (lane > maxPipLaneIdx) maxPipLaneIdx = lane
                        val durUs = (item.endUs - item.startUs).coerceAtLeast(0L)
                        if (durUs > maxPipDurationUs) maxPipDurationUs = durUs
                    }
                    LayerType.AUDIO -> {
                        audioItems.add(item)
                        audioDisplayLabels[item.id] = formatAudioLabel(item)
                    }
                }
            }

            val pipLanes: Array<List<OverlayItem>> = Array(MAX_PIP_LANES) { idx ->
                if (pipLaneBuckets[idx].isEmpty()) emptyList() else pipLaneBuckets[idx]
            }
            val activePipLaneCount = if (maxPipLaneIdx >= 0) maxPipLaneIdx + 1 else 0

            return TimelineOverlayIndex(
                rowAPins = rowAPins,
                textItems = textItems,
                stickerItems = stickerItems,
                filterItems = filterItems,
                effectItems = effectItems,
                mosaicItems = mosaicItems,
                pipItems = pipItems,
                audioItems = audioItems,
                pipLanes = pipLanes,
                activePipLaneCount = activePipLaneCount,
                maxPipDurationUs = maxPipDurationUs,
                hasVideoPipItems = hasVideoPipItems,
                byId = byId,
                singleLineTexts = singleLineTexts,
                audioDisplayLabels = audioDisplayLabels
            )
        }
    }
}
