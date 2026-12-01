package com.flowcut.app.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportCapabilitiesTest {

    @Test
    fun testSoftwareFallbackNeverHardBlocked() {
        val specs = listOf(
            OutputSpec(Aspect.R9_16, 720, 30, Quality.HIGH, OutCodec.AVC),
            OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC),
            OutputSpec(Aspect.R9_16, 1080, 60, Quality.HIGH, OutCodec.AVC),
            OutputSpec(Aspect.R9_16, 1440, 30, Quality.HIGH, OutCodec.AVC),
            OutputSpec(Aspect.R16_9, 2160, 30, Quality.HIGH, OutCodec.AVC),
            OutputSpec(Aspect.R16_9, 2160, 60, Quality.EXTREME, OutCodec.AVC)
        )
        for (spec in specs) {
            assertFalse(
                "Preset ${spec.key()} must never hard-require hardware encoder",
                ExportCapabilities.isHardwareRequired(spec)
            )
        }
    }

    @Test
    fun testIsHardwarePreferredAdvisoryLogic() {
        val spec720p30 = OutputSpec(Aspect.R9_16, 720, 30, Quality.HIGH, OutCodec.AVC)
        val spec1080p30 = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)
        val spec1080p60 = OutputSpec(Aspect.R9_16, 1080, 60, Quality.HIGH, OutCodec.AVC)
        val spec1440p30 = OutputSpec(Aspect.R9_16, 1440, 30, Quality.HIGH, OutCodec.AVC)
        val spec4k60 = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)

        assertFalse(ExportCapabilities.isHardwarePreferred(spec720p30))
        assertFalse(ExportCapabilities.isHardwarePreferred(spec1080p30))
        assertTrue(ExportCapabilities.isHardwarePreferred(spec1080p60))
        assertTrue(ExportCapabilities.isHardwarePreferred(spec1440p30))
        assertTrue(ExportCapabilities.isHardwarePreferred(spec4k60))
    }

    @Test
    fun testRankCandidatesPrioritizesHardwareThenSoftwareFallback() {
        fun mk(name: String, hw: Boolean, sizeOk: Boolean, rateOk: Boolean) =
            ExportCapabilities.EncoderCandidateInfo(
                choice = ExportCapabilities.Choice(
                    codecName = name,
                    hardware = hw,
                    width = 3840,
                    height = 2160,
                    minBps = 200_000,
                    maxBps = 100_000_000
                ),
                sizeSupported = sizeOk,
                sizeAndRateSupported = rateOk
            )

        val candidates = listOf(
            mk("sw.bestEffort", hw = false, sizeOk = false, rateOk = false),
            mk("hw.oversize", hw = true, sizeOk = false, rateOk = false),
            mk("sw.offline", hw = false, sizeOk = true, rateOk = false),
            mk("hw.offline", hw = true, sizeOk = true, rateOk = false),
            mk("sw.strict", hw = false, sizeOk = true, rateOk = true),
            mk("hw.strict", hw = true, sizeOk = true, rateOk = true)
        )

        val allRanked = ExportCapabilities.rankCandidates(candidates, allowSoftware = true)
        assertEquals(
            listOf("hw.strict", "hw.offline", "sw.strict", "sw.offline", "sw.bestEffort"),
            allRanked.map { it.codecName }
        )

        val hwOnly = ExportCapabilities.rankCandidates(candidates, allowSoftware = false)
        assertEquals(
            listOf("hw.strict", "hw.offline"),
            hwOnly.map { it.codecName }
        )
    }

    @Test
    fun testClampAndEffectiveBitrate() {
        val min = 200_000
        val max = 100_000_000

        assertEquals(10_000_000, ExportCapabilities.clampBitrate(10_000_000, min, max))
        assertEquals(min, ExportCapabilities.clampBitrate(50_000, min, max))
        assertEquals(max, ExportCapabilities.clampBitrate(150_000_000, min, max))

        val spec4kAvc = OutputSpec(Aspect.R16_9, 2160, 60, Quality.EXTREME, OutCodec.AVC)
        val spec4kHevc = spec4kAvc.copy(codec = OutCodec.HEVC)
        val hwChoice = ExportCapabilities.Choice("hw.avc", true, 3840, 2160, min, max)
        val swChoice = ExportCapabilities.Choice("c2.android.avc.encoder", false, 3840, 2160, min, max)

        // HW keeps full requested bitrate within codec bounds
        assertEquals(80_000_000, ExportCapabilities.effectiveBitrateBps(spec4kAvc, hwChoice, 80_000_000))
        // SW caps safely for memory/CPU stability while staying crisp
        assertEquals(45_000_000, ExportCapabilities.effectiveBitrateBps(spec4kAvc, swChoice, 80_000_000))
        assertEquals(35_000_000, ExportCapabilities.effectiveBitrateBps(spec4kHevc, swChoice, 80_000_000))
    }

    @Test
    fun testCoordinatorAttemptPlanTriesSoftware4K60BeforeStepDown() {
        val req = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val plan = ExportCoordinator.buildAttemptPlan(req)

        assertTrue("Plan should have at least 4 full-spec attempts", plan.size >= 4)

        // Pass 1: Hardware AVC then Hardware HEVC at 4K 60 FPS
        assertEquals(req, plan[0].spec)
        assertFalse(plan[0].allowSoftware)
        assertFalse(plan[0].isStepDown)

        assertEquals(req.copy(codec = OutCodec.HEVC), plan[1].spec)
        assertFalse(plan[1].allowSoftware)
        assertFalse(plan[1].isStepDown)

        // Pass 2: Software fallback AVC then HEVC at full 4K 60 FPS
        assertEquals(req, plan[2].spec)
        assertTrue(plan[2].allowSoftware)
        assertFalse(plan[2].isStepDown)

        assertEquals(req.copy(codec = OutCodec.HEVC), plan[3].spec)
        assertTrue(plan[3].allowSoftware)
        assertFalse(plan[3].isStepDown)

        // Pass 3: Remaining entries are step-downs with software enabled
        for (i in 4 until plan.size) {
            assertTrue(plan[i].isStepDown)
            assertTrue(plan[i].allowSoftware)
        }
    }

    @Test
    fun testFormatExportErrorMessageUserFriendly() {
        assertTrue(
            ExportCoordinator.formatExportErrorMessage(OutOfMemoryError("oom"))
                .contains("memory", ignoreCase = true)
        )
        assertTrue(
            ExportCoordinator.formatExportErrorMessage(IllegalStateException("write failed: ENOSPC"))
                .contains("storage", ignoreCase = true)
        )
        assertTrue(
            ExportCoordinator.formatExportErrorMessage(ExportFrameTimeoutException(42))
                .contains("timed out", ignoreCase = true)
        )
    }
}
