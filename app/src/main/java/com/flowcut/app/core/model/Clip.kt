package com.flowcut.app.core.model

import androidx.compose.runtime.Immutable
import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import kotlinx.serialization.Serializable

@Immutable
@Serializable
data class Clip(
    val id: String,
    val path: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val frameRate: Int = 30,
    val timeMap: TimeMap? = null,
    val speedCurve: SpeedCurve? = null,
    val renderParams: ClipRenderParams = ClipRenderParams.DEFAULT,
    val isStill: Boolean = false,
    val isReversed: Boolean = false,
    val originalUri: String? = null,
    val reversedUri: String? = null
) {
    val displayWidth: Int
        get() = if (rotation == 90 || rotation == 270) height else width

    val displayHeight: Int
        get() = if (rotation == 90 || rotation == 270) width else height
}

private val STILL_TIME_MAP = TimeMap(0L, 0L, speedNum = 0, speedDen = 100)

fun Clip.map(): TimeMap = timeMap ?: if (isStill) {
    STILL_TIME_MAP
} else {
    TimeMap(0L, msToUs(durationMs))
}

/** Zero-allocation source-in timestamp in microseconds (equivalent to `map().inUs`). */
fun Clip.resolveInUs(): Long = timeMap?.inUs ?: 0L

/** Zero-allocation source-out timestamp in microseconds (equivalent to `map().outUs`). */
fun Clip.resolveOutUs(): Long = timeMap?.outUs ?: if (isStill) 0L else msToUs(durationMs)

/** Zero-allocation speed numerator (equivalent to `map().speedNum`). */
fun Clip.resolveSpeedNum(): Int = timeMap?.speedNum ?: if (isStill) 0 else 1

/** Zero-allocation speed denominator (equivalent to `map().speedDen`). */
fun Clip.resolveSpeedDen(): Int = timeMap?.speedDen ?: if (isStill) 100 else 1

/** Zero-allocation timeline-to-source mapping (equivalent to `map().sourceUs(localTimelineUs)`). */
fun Clip.resolveSourceUs(localTimelineUs: Long): Long {
    val tm = timeMap
    if (tm != null) return tm.sourceUs(localTimelineUs)
    return if (isStill) 0L else localTimelineUs
}
