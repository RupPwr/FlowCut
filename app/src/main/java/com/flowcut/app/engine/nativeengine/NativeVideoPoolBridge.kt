package com.flowcut.app.engine.nativeengine

import android.view.Surface

enum class NativeDecodeMode(val code: Int) {
    NONE(0),
    HW_MEDIACODEC(1),
    SW_FFMPEG(2),
    SW_MEDIACODEC(3);

    companion object {
        fun fromCode(code: Int): NativeDecodeMode =
            entries.firstOrNull { it.code == code } ?: NONE
    }
}

/**
 * Immutable descriptor for a video layer (Main or PiP) registered in C++ `NativeDecoderPool`.
 */
data class NativeVideoLayerSpec(
    val layerId: Int,
    val isMain: Boolean,
    val zOrder: Int = 0,
    val slotIndex: Int = -1,
    val fd: Int,
    val length: Long = -1L,
    val timelineStartUs: Long,
    val timelineEndUs: Long,
    val sourceInUs: Long = 0L,
    val playbackRate: Float = 1.0f,
    val targetMaxFps: Float = 0.0f,
    val disableOperatingRateKey: Boolean = false,
    val preferSoftwareDecode: Boolean = false
) {
    val isValid: Boolean
        get() = fd >= 0 && timelineStartUs >= 0L && timelineEndUs > timelineStartUs

    fun normalized(): NativeVideoLayerSpec = copy(
        timelineStartUs = timelineStartUs.coerceAtLeast(0L),
        sourceInUs = sourceInUs.coerceAtLeast(0L),
        playbackRate = if (playbackRate.isFinite() && playbackRate > 0f) playbackRate.coerceIn(0.1f, 8.0f) else 1.0f,
        targetMaxFps = if (targetMaxFps.isFinite() && targetMaxFps >= 0f) targetMaxFps.coerceAtMost(120f) else 0f
    )

    fun overlapsVisibleWindow(timelineUs: Long): Boolean {
        val windowStartUs = (timelineUs - WINDOW_BEHIND_US).coerceAtLeast(0L)
        val windowEndUs = timelineUs + WINDOW_AHEAD_US
        return timelineEndUs >= windowStartUs && timelineStartUs <= windowEndUs
    }

    companion object {
        const val MAX_ACTIVE_MAIN: Int = 2
        const val MAX_ACTIVE_PIP: Int = 4
        const val MAX_ACTIVE_TOTAL: Int = MAX_ACTIVE_MAIN + MAX_ACTIVE_PIP
        const val TOTAL_SURFACE_SLOTS: Int = 6 // 0 = Main A, 1..4 = PiP 0..3, 5 = Main B
        const val MAIN_SLOT_A: Int = 0
        const val MAIN_SLOT_B: Int = 5
        const val WINDOW_BEHIND_US: Long = 200_000L
        const val WINDOW_AHEAD_US: Long = 500_000L
        const val MAIN_PREWARM_AHEAD_US: Long = 1_500_000L
    }
}

/**
 * Lock-free diagnostic snapshot read from `NativeDecoderPool::getLayerStats()`.
 */
data class NativeLayerStats(
    val activeMode: NativeDecodeMode = NativeDecodeMode.NONE,
    val droppedFrames: Long = 0L,
    val renderedFrames: Long = 0L,
    val lastPtsUs: Long = -1L,
    val isStalled: Boolean = false
)

/**
 * Planned admission entry mirroring `NativeDecoderPool::reconcileWindowLocked()` for JVM tests.
 */
data class PlannedLayerAdmission(
    val layerId: Int,
    val isMain: Boolean,
    val useHardware: Boolean,
    val isPrewarm: Boolean = false
)

/**
 * Compatibility facade over C++ `NativeDecoderPool` (Dual-Slot Main + 4 visible PiP).
 * All JNI calls delegate cleanly through the single gateway [NativeEngineBridge].
 */
object NativeVideoPoolBridge {

    fun planVisibleActiveLayers(
        layers: List<NativeVideoLayerSpec>,
        timelineUs: Long,
        maxHwDecoders: Int
    ): List<PlannedLayerAdmission> {
        val safeTimeline = timelineUs.coerceAtLeast(0L)
        val hwCap = maxHwDecoders.coerceAtLeast(0)
        val valid = layers.filter { it.isValid }
        val prewarmEndUs = safeTimeline + NativeVideoLayerSpec.MAIN_PREWARM_AHEAD_US

        val allMain = valid
            .filter { it.isMain }
            .sortedWith(compareBy<NativeVideoLayerSpec> { it.timelineStartUs }.thenBy { it.layerId })

        var primaryIdx = allMain.indexOfFirst {
            safeTimeline >= it.timelineStartUs && safeTimeline < it.timelineEndUs
        }
        if (primaryIdx < 0) {
            primaryIdx = allMain.indexOfFirst { it.overlapsVisibleWindow(safeTimeline) }
        }

        val selectedMain = ArrayList<Pair<NativeVideoLayerSpec, Boolean>>(2)
        if (primaryIdx >= 0) {
            val primary = allMain[primaryIdx]
            selectedMain.add(primary to false)
            if (primaryIdx + 1 < allMain.size) {
                val next = allMain[primaryIdx + 1]
                val withinHorizon = next.timelineStartUs <= prewarmEndUs || primary.timelineEndUs <= prewarmEndUs
                val distinctSlot = primary.slotIndex < 0 || next.slotIndex < 0 || next.slotIndex != primary.slotIndex
                if (withinHorizon && distinctSlot) {
                    selectedMain.add(next to true)
                }
            }
        }

        val selectedPips = valid
            .filter { !it.isMain && it.overlapsVisibleWindow(safeTimeline) }
            .sortedWith(
                compareBy<NativeVideoLayerSpec> { it.zOrder }
                    .thenBy { it.timelineStartUs }
                    .thenBy { it.layerId }
            )
            .take(NativeVideoLayerSpec.MAX_ACTIVE_PIP)
            .map { it to false }

        var hwUsed = 0
        val result = ArrayList<PlannedLayerAdmission>(selectedMain.size + selectedPips.size)
        for ((layer, isPrewarm) in selectedMain + selectedPips) {
            val useHw = !layer.preferSoftwareDecode && hwUsed < hwCap
            if (useHw) hwUsed++
            result.add(PlannedLayerAdmission(layer.layerId, layer.isMain, useHw, isPrewarm))
        }
        return result
    }

    fun configureVideoPool(maxHwDecoders: Int, handle: Long = NativeEngineBridge.acquireSessionHandle()) {
        NativeEngineBridge.configureVideoPool(handle, maxHwDecoders)
    }

    fun attachVideoLayer(
        spec: NativeVideoLayerSpec,
        surface: Surface,
        handle: Long = NativeEngineBridge.acquireSessionHandle()
    ): Boolean = NativeEngineBridge.attachVideoLayer(handle, spec, surface)

    fun detachVideoLayer(layerId: Int, handle: Long = NativeEngineBridge.currentSessionHandle()) {
        NativeEngineBridge.detachVideoLayer(handle, layerId)
    }

    fun updateVisibleWindow(timelineUs: Long, handle: Long = NativeEngineBridge.currentSessionHandle()) {
        NativeEngineBridge.updateVisibleWindow(handle, timelineUs)
    }

    fun getLayerStats(layerId: Int, handle: Long = NativeEngineBridge.currentSessionHandle()): NativeLayerStats =
        NativeEngineBridge.getLayerStats(handle, layerId)

    fun releaseVideoPool(handle: Long = NativeEngineBridge.currentSessionHandle()) {
        NativeEngineBridge.releaseVideoPool(handle)
    }
}
