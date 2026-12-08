package com.flowcut.app.ui.timeline

import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import java.io.File

/**
 * Immutable pre-bucketed overlay index built once per overlay list mutation so
 * TimelineCanvas drawing and TimelineHitTester lookups run in O(1)/O(bucket) with zero allocations.
 */
class TimelineOverlayIndex private constructor(
    private val byId: Map<String, OverlayItem>,
    val rowAPins: List<OverlayItem>,
    val pipItems: List<OverlayItem>,
    val audioItems: List<OverlayItem>,
    private val pipLanes: Array<List<OverlayItem>>,
    val activePipLaneCount: Int,
    val hasAudioItems: Boolean,
    val maxPipDurationUs: Long,
    private val singleLineTexts: Map<String, String>,
    private val audioDisplayLabels: Map<String, String>
) {
    fun findById(id: String?): OverlayItem? {
        if (id == null) return null
        return byId[id]
    }

    fun pipLaneItems(lane: Int): List<OverlayItem> {
        if (lane !in pipLanes.indices) return emptyList()
        return pipLanes[lane]
    }

    fun getSingleLineText(item: OverlayItem): String {
        return singleLineTexts[item.id] ?: formatSingleLine(item.text)
    }

    fun getAudioDisplayLabel(item: OverlayItem): String {
        return audioDisplayLabels[item.id] ?: formatAudioLabel(item)
    }

    companion object {
        private const val MAX_PIP_LANES = 4

        private fun isRowAPin(type: LayerType): Boolean =
            type == LayerType.TEXT ||
                type == LayerType.STICKER ||
                type == LayerType.FILTER ||
                type == LayerType.EFFECT ||
                type == LayerType.MOSAIC

        private fun formatSingleLine(raw: String): String {
            if (raw.isEmpty()) return ""
            return raw.replace('\n', ' ').replace('\r', ' ').trim()
        }

        private fun formatAudioLabel(item: OverlayItem): String {
            val t = item.text.trim()
            if (t.isNotEmpty()) return t
            val p = item.mediaPath
            if (p.isNotEmpty()) {
                val name = File(p).nameWithoutExtension
                if (name.isNotEmpty()) return name
            }
            return "Audio"
        }

        fun build(overlayItems: List<OverlayItem>): TimelineOverlayIndex {
            val byId = HashMap<String, OverlayItem>(overlayItems.size * 2)
            val rowAPins = ArrayList<OverlayItem>()
            val pipItems = ArrayList<OverlayItem>()
            val audioItems = ArrayList<OverlayItem>()
            val laneBuckets = Array(MAX_PIP_LANES) { ArrayList<OverlayItem>() }
            val singleLineTexts = HashMap<String, String>()
            val audioDisplayLabels = HashMap<String, String>()
            var highestPipLane = -1
            var maxPipDurationUs = 0L

            for (i in overlayItems.indices) {
                val item = overlayItems[i]
                byId[item.id] = item
                when {
                    isRowAPin(item.type) -> {
                        rowAPins.add(item)
                        if (item.type == LayerType.TEXT || item.type == LayerType.STICKER) {
                            singleLineTexts[item.id] = formatSingleLine(item.text)
                        }
                    }
                    item.type == LayerType.VIDEO || item.type == LayerType.IMAGE -> {
                        pipItems.add(item)
                        val lane = item.laneIndex.coerceIn(0, MAX_PIP_LANES - 1)
                        laneBuckets[lane].add(item)
                        if (lane > highestPipLane) highestPipLane = lane
                        val dur = (item.endUs - item.startUs).coerceAtLeast(0L)
                        if (dur > maxPipDurationUs) maxPipDurationUs = dur
                    }
                    item.type == LayerType.AUDIO -> {
                        audioItems.add(item)
                        audioDisplayLabels[item.id] = formatAudioLabel(item)
                    }
                }
            }

            val frozenLanes: Array<List<OverlayItem>> = Array(MAX_PIP_LANES) { idx ->
                if (laneBuckets[idx].isEmpty()) emptyList() else laneBuckets[idx]
            }
            val activeLaneCount = if (pipItems.isEmpty()) 0 else (highestPipLane + 1).coerceIn(1, MAX_PIP_LANES)

            return TimelineOverlayIndex(
                byId = byId,
                rowAPins = rowAPins,
                pipItems = pipItems,
                audioItems = audioItems,
                pipLanes = frozenLanes,
                activePipLaneCount = activeLaneCount,
                hasAudioItems = audioItems.isNotEmpty(),
                maxPipDurationUs = maxPipDurationUs,
                singleLineTexts = singleLineTexts,
                audioDisplayLabels = audioDisplayLabels
            )
        }
    }
}
