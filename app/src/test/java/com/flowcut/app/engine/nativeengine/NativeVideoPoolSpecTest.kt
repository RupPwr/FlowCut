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
    fun `planner enforces dual-slot gapless Main pre-warming plus 4 visible PiPs with Main HW priority and silent SW spillover`() {
        val layers = listOf(
            // Sequential Main clips on alternating surface slots (Slot 0 = Main A, Slot 5 = Main B)
            NativeVideoLayerSpec(
                layerId = 100, isMain = true, slotIndex = NativeVideoLayerSpec.MAIN_SLOT_A,
                fd = 1, timelineStartUs = 0L, timelineEndUs = 4_000_000L
            ),
            NativeVideoLayerSpec(
                layerId = 101, isMain = true, slotIndex = NativeVideoLayerSpec.MAIN_SLOT_B,
                fd = 2, timelineStartUs = 4_100_000L, timelineEndUs = 9_000_000L
            ),
            // 6 overlapping PiPs in unsorted z-order -> top 4 by zOrder admitted
            NativeVideoLayerSpec(layerId = 205, isMain = false, zOrder = 5, slotIndex = 1, fd = 3, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 201, isMain = false, zOrder = 1, slotIndex = 1, fd = 4, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 204, isMain = false, zOrder = 4, slotIndex = 4, fd = 5, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 202, isMain = false, zOrder = 2, slotIndex = 2, fd = 6, timelineStartUs = 0L, timelineEndUs = 8_000_000L, preferSoftwareDecode = true),
            NativeVideoLayerSpec(layerId = 203, isMain = false, zOrder = 3, slotIndex = 3, fd = 7, timelineStartUs = 0L, timelineEndUs = 8_000_000L),
            NativeVideoLayerSpec(layerId = 206, isMain = false, zOrder = 6, slotIndex = 4, fd = 8, timelineStartUs = 0L, timelineEndUs = 8_000_000L)
        )

        // Playhead at 3.8s: clip 100 is active and clip 101 starts in 300ms (within 1.5s pre-warm horizon)
        // on distinct Slot 5. With maxHwDecoders = 3:
        // Main(100) gets HW #1, Pre-warm Main(101) gets HW #2, PiP(201, z=1) gets HW #3,
        // PiP(202, z=2) prefers SW -> SW, PiP(203, z=3) & PiP(204, z=4) spill over to SW (never hidden).
        val plan = NativeVideoPoolBridge.planVisibleActiveLayers(
            layers = layers,
            timelineUs = 3_800_000L,
            maxHwDecoders = 3
        )

        assertEquals(6, plan.size)
        assertEquals(PlannedLayerAdmission(100, isMain = true, useHardware = true, isPrewarm = false), plan[0])
        assertEquals(PlannedLayerAdmission(101, isMain = true, useHardware = true, isPrewarm = true), plan[1])
        assertEquals(PlannedLayerAdmission(201, isMain = false, useHardware = true, isPrewarm = false), plan[2])
        assertEquals(PlannedLayerAdmission(202, isMain = false, useHardware = false, isPrewarm = false), plan[3])
        assertEquals(PlannedLayerAdmission(203, isMain = false, useHardware = false, isPrewarm = false), plan[4])
        assertEquals(PlannedLayerAdmission(204, isMain = false, useHardware = false, isPrewarm = false), plan[5])

        // With HW budget = 2 -> both active + pre-warm Main claim HW, and all 4 PiPs spill over to SW.
        val tightHwPlan = NativeVideoPoolBridge.planVisibleActiveLayers(
            layers = layers,
            timelineUs = 3_800_000L,
            maxHwDecoders = 2
        )
        assertEquals(6, tightHwPlan.size)
        assertTrue(tightHwPlan[0].useHardware)
        assertTrue(tightHwPlan[1].useHardware && tightHwPlan[1].isPrewarm)
        assertTrue(tightHwPlan.drop(2).all { !it.useHardware })
    }

    @Test
    fun `planner skips pre-warming next Main clip beyond 1_5s horizon or sharing same surface slot`() {
        val farSequential = listOf(
            NativeVideoLayerSpec(
                layerId = 10, isMain = true, slotIndex = NativeVideoLayerSpec.MAIN_SLOT_A,
                fd = 1, timelineStartUs = 0L, timelineEndUs = 5_000_000L
            ),
            NativeVideoLayerSpec(
                layerId = 11, isMain = true, slotIndex = NativeVideoLayerSpec.MAIN_SLOT_B,
                fd = 2, timelineStartUs = 5_000_000L, timelineEndUs = 10_000_000L
            )
        )
        // At t = 2.0s, clip 11 is 3.0s away (> 1.5s horizon) -> only clip 10 is active.
        val farPlan = NativeVideoPoolBridge.planVisibleActiveLayers(farSequential, timelineUs = 2_000_000L, maxHwDecoders = 2)
        assertEquals(1, farPlan.size)
        assertEquals(10, farPlan[0].layerId)

        // At t = 3.5s, clip 11 is exactly 1.5s away -> clip 11 pre-warms cleanly on Slot B.
        val edgePlan = NativeVideoPoolBridge.planVisibleActiveLayers(farSequential, timelineUs = 3_500_000L, maxHwDecoders = 2)
        assertEquals(2, edgePlan.size)
        assertTrue(edgePlan[1].isPrewarm)

        // If both Main clips mistakenly share Slot A, do NOT pre-warm simultaneously on the same slot.
        val sameSlot = listOf(
            farSequential[0],
            farSequential[1].copy(slotIndex = NativeVideoLayerSpec.MAIN_SLOT_A)
        )
        val sameSlotPlan = NativeVideoPoolBridge.planVisibleActiveLayers(sameSlot, timelineUs = 4_000_000L, maxHwDecoders = 2)
        assertEquals(1, sameSlotPlan.size)
        assertEquals(10, sameSlotPlan[0].layerId)
    }

    @Test
    fun `video pool bridge degrades cleanly to no-ops on JVM host without native library`() {
        NativeEngineConfig.resetForTesting()
        assertTrue(NativeEngineConfig.USE_NATIVE_ENGINE)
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
