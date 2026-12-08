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
        const val MAX_ACTIVE_MAIN: Int = 1
        const val MAX_ACTIVE_PIP: Int = 4
        const val MAX_ACTIVE_TOTAL: Int = MAX_ACTIVE_MAIN + MAX_ACTIVE_PIP
        const val WINDOW_BEHIND_US: Long = 200_000L
        const val WINDOW_AHEAD_US: Long = 500_000L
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
    val useHardware: Boolean
)

/**
 * Modular Kotlin JNI controller for C++ `NativeDecoderPool` (1 Main + 4 visible PiP).
 * Degrades cleanly to safe no-ops on JVM unit-test hosts without Android NDK libraries.
 */
object NativeVideoPoolBridge {

    fun planVisibleActiveLayers(
        layers: List<NativeVideoLayerSpec>,
        timelineUs: Long,
        maxHwDecoders: Int
    ): List<PlannedLayerAdmission> {
        val safeTimeline = timelineUs.coerceAtLeast(0L)
        val hwCap = maxHwDecoders.coerceAtLeast(0)
        val overlapping = layers.filter { it.isValid && it.overlapsVisibleWindow(safeTimeline) }

        val selectedMain = overlapping
            .filter { it.isMain }
            .sortedWith(
                compareByDescending<NativeVideoLayerSpec> {
                    it.timelineStartUs <= safeTimeline && it.timelineEndUs >= safeTimeline
                }.thenBy { it.timelineStartUs }.thenBy { it.layerId }
            )
            .take(NativeVideoLayerSpec.MAX_ACTIVE_MAIN)

        val selectedPips = overlapping
            .filter { !it.isMain }
            .sortedWith(
                compareBy<NativeVideoLayerSpec> { it.zOrder }
                    .thenBy { it.timelineStartUs }
                    .thenBy { it.layerId }
            )
            .take(NativeVideoLayerSpec.MAX_ACTIVE_PIP)

        var hwUsed = 0
        val result = ArrayList<PlannedLayerAdmission>(selectedMain.size + selectedPips.size)
        for (layer in selectedMain + selectedPips) {
            val useHw = !layer.preferSoftwareDecode && hwUsed < hwCap
            if (useHw) hwUsed++
            result.add(PlannedLayerAdmission(layer.layerId, layer.isMain, useHw))
        }
        return result
    }

    fun configureVideoPool(maxHwDecoders: Int) {
        val handle = NativeEngineBridge.acquireSessionHandle()
        if (handle == 0L) return
        try {
            nativeConfigureVideoPool(handle, maxHwDecoders.coerceAtLeast(0))
        } catch (_: Throwable) {
        }
    }

    fun attachVideoLayer(spec: NativeVideoLayerSpec, surface: Surface): Boolean {
        if (!spec.isValid) return false
        val handle = NativeEngineBridge.acquireSessionHandle()
        if (handle == 0L) return false
        val s = spec.normalized()
        return try {
            nativeAttachVideoLayer(
                handle = handle,
                layerId = s.layerId,
                isMain = s.isMain,
                zOrder = s.zOrder,
                fd = s.fd,
                length = s.length,
                timelineStartUs = s.timelineStartUs,
                timelineEndUs = s.timelineEndUs,
                sourceInUs = s.sourceInUs,
                playbackRate = s.playbackRate,
                targetMaxFps = s.targetMaxFps,
                disableOperatingRateKey = s.disableOperatingRateKey,
                preferSoftwareDecode = s.preferSoftwareDecode,
                surface = surface
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun detachVideoLayer(layerId: Int) {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeDetachVideoLayer(handle, layerId) } catch (_: Throwable) {}
    }

    fun updateVisibleWindow(timelineUs: Long) {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeUpdateVisibleWindow(handle, timelineUs.coerceAtLeast(0L)) } catch (_: Throwable) {}
    }

    fun getLayerStats(layerId: Int): NativeLayerStats {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return NativeLayerStats()
        val out = LongArray(5)
        return try {
            if (!nativeGetLayerStats(handle, layerId, out)) return NativeLayerStats()
            NativeLayerStats(
                activeMode = NativeDecodeMode.fromCode(out[0].toInt()),
                droppedFrames = out[1],
                renderedFrames = out[2],
                lastPtsUs = out[3],
                isStalled = out[4] != 0L
            )
        } catch (_: Throwable) {
            NativeLayerStats()
        }
    }

    fun releaseVideoPool() {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeReleaseVideoPool(handle) } catch (_: Throwable) {}
    }

    private external fun nativeConfigureVideoPool(handle: Long, maxHwDecoders: Int)
    private external fun nativeAttachVideoLayer(
        handle: Long,
        layerId: Int,
        isMain: Boolean,
        zOrder: Int,
        fd: Int,
        length: Long,
        timelineStartUs: Long,
        timelineEndUs: Long,
        sourceInUs: Long,
        playbackRate: Float,
        targetMaxFps: Float,
        disableOperatingRateKey: Boolean,
        preferSoftwareDecode: Boolean,
        surface: Surface
    ): Boolean
    private external fun nativeDetachVideoLayer(handle: Long, layerId: Int)
    private external fun nativeUpdateVisibleWindow(handle: Long, timelineUs: Long)
    private external fun nativeGetLayerStats(handle: Long, layerId: Int, outStats: LongArray): Boolean
    private external fun nativeReleaseVideoPool(handle: Long)
}
