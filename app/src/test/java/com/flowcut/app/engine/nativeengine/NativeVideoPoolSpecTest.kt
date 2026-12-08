package com.flowcut.app.engine.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeVideoPoolSpecTest {

    @Test
    fun `layer spec validation and normalization rejects invalid windows and clamps parameters`() {
        val invalidFd = NativeVideoLayerSpec(
            layerId = 1,
            isMain = true,
            fd = -1,
            timelineStartUs = 0L,
            timelineEndUs = 2_000_000L
        )
        val invertedWindow = NativeVideoLayerSpec(
            layerId = 2,
            isMain = false,
            fd = 5,
            timelineStartUs = 3_000_000L,
            timelineEndUs = 3_000_000L
        )
        val rawValid = NativeVideoLayerSpec(
            layerId = 3,
            isMain = false,
            fd = 8,
            timelineStartUs = 500_000L,
            timelineEndUs = 4_000_000L,
            sourceInUs = -100L,
            playbackRate = Float.NaN,
            targetMaxFps = 240f
        )

        assertFalse(invalidFd.isValid)
        assertFalse(invertedWindow.isValid)
        assertTrue(rawValid.isValid)

        val normalized = rawValid.normalized()
        assertEquals(0L, normalized.sourceInUs)
        assertEquals(1.0f, normalized.playbackRate, 1e-4f)
        assertEquals(120.0f, normalized.targetMaxFps, 1e-4f)
    }

    @Test
    fun `visible window enforces 200ms behind and 500ms ahead admission and eviction`() {
        val playheadUs = 5_000_000L // window = [4_800_000, 5_500_000]
        val behindEvicted = NativeVideoLayerSpec(
            layerId = 1, isMain = false, fd = 10,
            timelineStartUs = 1_000_000L, timelineEndUs = 4_799_999L
        )
        val behindEdgeKept = NativeVideoLayerSpec(
            layerId = 2, isMain = false, fd = 11,
            timelineStartUs = 1_000_000L, timelineEndUs = 4_800_000L
        )
        val aheadEdgeKept = NativeVideoLayerSpec(
            layerId = 3, isMain = false, fd = 12,
            timelineStartUs = 5_500_000L, timelineEndUs = 8_000_000L
        )
        val tooFarAhead = NativeVideoLayerSpec(
            layerId = 4, isMain = false, fd = 13,
            timelineStartUs = 5_500_001L, timelineEndUs = 8_000_000L
        )

        assertFalse(behindEvicted.overlapsVisibleWindow(playheadUs))
        assertTrue(behindEdgeKept.overlapsVisibleWindow(playheadUs))
        assertTrue(aheadEdgeKept.overlapsVisibleWindow(playheadUs))
        assertFalse(tooFarAhead.overlapsVisibleWindow(playheadUs))
    }

    @Test
    fun `planner enforces 1 Main plus 4 visible PiPs with Main HW priority and silent SW spillover`() {
        val layers = listOf(
            // Two overlapping Main clips (only the active spanning playhead should be selected)
            NativeVideoLayerSpec(layerId = 100, isMain = true, fd = 1, timelineStartUs = 0L, timelineEndUs = 4_000_000L),
            NativeVideoLayerSpec(layerId = 101, isMain = true, fd = 2, timelineStartUs = 4_100_000L, timelineEndUs = 9_000_000L),
            // 6 overlapping PiPs in unsorted z-order -> top 4 by zOrder admitted
            NativeVideoLayerSpec(layerId = 205, isMain = false, zOrder = 5, fd = 3, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 201, isMain = false, zOrder = 1, fd = 4, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 204, isMain = false, zOrder = 4, fd = 5, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 202, isMain = false, zOrder = 2, fd = 6, timelineStartUs = 0L, timelineEndUs = 8_000_000L, preferSoftwareDecode = true),
            NativeVideoLayerSpec(layerId = 203, isMain = false, zOrder = 3, fd = 7, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 206, isMain = false, zOrder = 6, fd = 8, timelineStartUs = 0L, timelineEndUs = 8_000_000L)
        )

        // Playhead at 3.8s overlaps both Main clips (100 spans playhead, 101 is 300ms ahead).
        // HW budget = 2 -> Main(100) gets HW #1, PiP(201, z=1) gets HW #2,
        // PiP(202, z=2) prefers SW -> SW, PiP(203, z=3) & PiP(204, z=4) spill over to SW (never hidden).
        val plan = NativeVideoPoolBridge.planVisibleActiveLayers(
            layers = layers,
            timelineUs = 3_800_000L,
            maxHwDecoders = 2
        )

        assertEquals(5, plan.size)
        assertEquals(PlannedLayerAdmission(100, isMain = true, useHardware = true), plan[0])
        assertEquals(PlannedLayerAdmission(201, isMain = false, useHardware = true), plan[1])
        assertEquals(PlannedLayerAdmission(202, isMain = false, useHardware = false), plan[2])
        assertEquals(PlannedLayerAdmission(203, isMain = false, useHardware = false), plan[3])
        assertEquals(PlannedLayerAdmission(204, isMain = false, useHardware = false), plan[4])
    }

    @Test
    fun `video pool bridge degrades cleanly to no-ops on JVM host without native library`() {
        assertFalse(NativeEngineConfig.USE_NATIVE_ENGINE)
        NativeVideoPoolBridge.configureVideoPool(3)
        NativeVideoPoolBridge.updateVisibleWindow(1_000_000L)
        NativeVideoPoolBridge.detachVideoLayer(42)
        val stats = NativeVideoPoolBridge.getLayerStats(42)
        assertEquals(NativeDecodeMode.NONE, stats.activeMode)
        assertEquals(0L, stats.droppedFrames)
        assertEquals(0L, stats.renderedFrames)
        assertEquals(-1L, stats.lastPtsUs)
        assertFalse(stats.isStalled)
        NativeVideoPoolBridge.releaseVideoPool()
    }
}
