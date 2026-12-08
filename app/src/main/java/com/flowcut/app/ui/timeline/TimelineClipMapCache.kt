package com.flowcut.app.ui.timeline

import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.map
import com.flowcut.app.core.time.TimeMap

/**
 * Per-composition memoizing cache of [Clip.map] values so TimelineCanvas draw passes
 * avoid re-allocating [TimeMap] instances every vsync frame (Rule R10).
 */
class TimelineClipMapCache {
    private var cachedClipsRef: List<Clip>? = null
    private var cachedMaps: List<TimeMap> = emptyList()

    fun getMaps(clips: List<Clip>): List<TimeMap> {
        if (cachedClipsRef === clips && cachedMaps.size == clips.size) {
            return cachedMaps
        }
        val list = ArrayList<TimeMap>(clips.size)
        for (i in clips.indices) {
            list.add(clips[i].map())
        }
        cachedClipsRef = clips
        cachedMaps = list
        return list
    }
}
