package com.flowcut.app.engine.export

import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.DeviceQuirks
import com.flowcut.app.engine.perf.GpuTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportPipDecoderManagerTest {

    private class FakeExportPipDecoder(
        override val itemId: String,
        override val isUsingHardware: Boolean,
        private val failOnCall: Int = -1
    ) : ExportPipDecoder {
        val requestedSourceTimesUs = mutableListOf<Long>()
        var releaseCount = 0
        override var isFailed: Boolean = false
        private var calls = 0
        private val frame = ExportPipFrameTexture(texId = 42, width = 1280, height = 720, isExternalOes = true)

        override fun decodeFrameAt(sourceTimeUs: Long): ExportPipFrameTexture? {
            calls++
            requestedSourceTimesUs.add(sourceTimeUs)
            if (failOnCall in 1..calls) {
                isFailed = true
                return null
            }
            return frame
        }

        override fun release() {
            releaseCount++
        }
    }

    private fun pipItem(
        id: String,
        startUs: Long,
        endUs: Long,
        sourceInUs: Long = 0L,
        speed: Float = 1.0f,
        naturalDurationUs: Long = 10_000_000L
    ): OverlayItem = OverlayItem(
        id = id,
        type = LayerType.VIDEO,
        laneIndex = 1,
        zIndex = 1,
        startUs = startUs,
        endUs = endUs,
        mediaPath = "/tmp/$id.mp4",
        sourceInUs = sourceInUs,
        speed = speed,
        naturalDurationUs = naturalDurationUs
    )

    private fun matrixFor(
        hwAvcDecInstances: Int,
        totalRamMb: Long,
        isSingleVpuChipset: Boolean = false,
        preferSoftwarePipDecode: Boolean = false
    ): DeviceCapabilityMatrix {
        val profile = DeviceProfile(
            sdk = 33,
            totalRamMb = totalRamMb,
            isLowRam = totalRamMb <= 3072L,
            mediaPerfClass = if (totalRamMb >= 8192L) 33 else 0,
            hwAvcEnc1080p60 = totalRamMb >= 6144L,
            hwAvcDecInstances = hwAvcDecInstances,
            gpuTier = if (totalRamMb >= 8192L) GpuTier.HIGH else GpuTier.LOW
        )
        val quirks = DeviceQuirks(
            isSingleVpuChipset = isSingleVpuChipset,
            disableOperatingRateKey = false,
            preferSoftwarePipDecode = preferSoftwarePipDecode,
            requireMacroblock16Alignment = false,
            maxSafeExportHeight = null
        )
        return DeviceCapabilityMatrix.resolve(profile, quirks)
    }

    @Test
    fun lazyCreation_andImmediateEviction_whenTimelinePassesPipEnd() {
        val created = mutableListOf<FakeExportPipDecoder>()
        val manager = ExportPipDecoderManager(
            maxHardwarePipDecoders = 1,
            decoderFactory = ExportPipDecoderFactory { item, allowHw ->
                FakeExportPipDecoder(item.id, allowHw).also { created.add(it) }
            }
        )
        val pip = pipItem(id = "pip1", startUs = 1_000_000L, endUs = 2_000_000L)

        // Before active window: zero decoders created.
        assertEquals(0, manager.activeDecoderCount)
        assertEquals(0, manager.evictExpiredDecoders(500_000L))

        // Enter window -> lazily created once and reused across frames.
        assertNotNull(manager.acquireFrameTexture(pip, 1_000_000L))
        assertNotNull(manager.acquireFrameTexture(pip, 1_033_333L))
        assertEquals(1, created.size)
        assertEquals(1, manager.activeDecoderCount)
        assertEquals(0, created[0].releaseCount)

        // Advance past endUs -> evicted and released immediately.
        assertEquals(1, manager.evictExpiredDecoders(2_000_001L))
        assertEquals(0, manager.activeDecoderCount)
        assertEquals(1, created[0].releaseCount)
    }

    @Test
    fun singleVpu_andQuirkedDevices_forceZeroHardwarePipDecoders_highEndAllowsTwo() {
        val singleVpu = matrixFor(hwAvcDecInstances = 4, totalRamMb = 4096L, isSingleVpuChipset = true)
        assertEquals(0, ExportPipDecoderManager.resolveMaxHardwarePipDecoders(singleVpu, softwareOnly = false, lowMemoryMode = false))

        val preferSwQuirk = matrixFor(hwAvcDecInstances = 8, totalRamMb = 8192L, preferSoftwarePipDecode = true)
        assertEquals(0, ExportPipDecoderManager.resolveMaxHardwarePipDecoders(preferSwQuirk, softwareOnly = false, lowMemoryMode = false))

        val flagship = matrixFor(hwAvcDecInstances = 8, totalRamMb = 12288L)
        assertEquals(2, ExportPipDecoderManager.resolveMaxHardwarePipDecoders(flagship, softwareOnly = false, lowMemoryMode = false))
        assertEquals(0, ExportPipDecoderManager.resolveMaxHardwarePipDecoders(flagship, softwareOnly = true, lowMemoryMode = false))
        assertEquals(0, ExportPipDecoderManager.resolveMaxHardwarePipDecoders(flagship, softwareOnly = false, lowMemoryMode = true))

        // Enforce HW cap across simultaneous PiPs: first gets HW, second drops cleanly to SW.
        val allowHwFlags = mutableListOf<Boolean>()
        val manager = ExportPipDecoderManager(
            maxHardwarePipDecoders = 1,
            decoderFactory = ExportPipDecoderFactory { item, allowHw ->
                allowHwFlags.add(allowHw)
                FakeExportPipDecoder(item.id, allowHw)
            }
        )
        assertNotNull(manager.acquireFrameTexture(pipItem("a", 0L, 5_000_000L), 100_000L))
        assertNotNull(manager.acquireFrameTexture(pipItem("b", 0L, 5_000_000L), 100_000L))
        assertEquals(listOf(true, false), allowHwFlags)
        assertEquals(1, manager.activeHardwareDecoderCount)
        assertEquals(2, manager.activeDecoderCount)
    }

    @Test
    fun monotonicForwardProgression_andBackwardJump_deliverAccurateSourceTimestamps() {
        lateinit var decoder: FakeExportPipDecoder
        val manager = ExportPipDecoderManager(
            maxHardwarePipDecoders = 0,
            decoderFactory = ExportPipDecoderFactory { item, allowHw ->
                FakeExportPipDecoder(item.id, allowHw).also { decoder = it }
            }
        )
        val pip = pipItem(
            id = "speedPip",
            startUs = 1_000_000L,
            endUs = 5_000_000L,
            sourceInUs = 500_000L,
            speed = 2.0f,
            naturalDurationUs = 4_000_000L
        )

        assertNotNull(manager.acquireFrameTexture(pip, 1_000_000L)) // 500_000
        assertNotNull(manager.acquireFrameTexture(pip, 1_100_000L)) // 700_000
        assertNotNull(manager.acquireFrameTexture(pip, 1_200_000L)) // 900_000
        // Backward jump (e.g., loop/reverse timeline jump)
        assertNotNull(manager.acquireFrameTexture(pip, 1_050_000L)) // 600_000

        assertEquals(listOf(500_000L, 700_000L, 900_000L, 600_000L), decoder.requestedSourceTimesUs)
    }

    @Test
    fun decoderFailureOrTimeout_releasesImmediately_andFallsBackStickilyToRetriever() {
        var creations = 0
        lateinit var failingDecoder: FakeExportPipDecoder
        val manager = ExportPipDecoderManager(
            maxHardwarePipDecoders = 1,
            decoderFactory = ExportPipDecoderFactory { item, allowHw ->
                creations++
                FakeExportPipDecoder(item.id, allowHw, failOnCall = 2).also { failingDecoder = it }
            }
        )
        val pip = pipItem("flaky", 0L, 5_000_000L)

        // Frame 1 succeeds
        assertNotNull(manager.acquireFrameTexture(pip, 0L))
        assertFalse(manager.isFallbackOnly("flaky"))

        // Frame 2 fails/stalls -> immediately released and marked sticky fallback
        assertNull(manager.acquireFrameTexture(pip, 33_333L))
        assertEquals(1, failingDecoder.releaseCount)
        assertEquals(0, manager.activeDecoderCount)
        assertTrue(manager.isFallbackOnly("flaky"))

        // Subsequent frames return null immediately without recreating the broken decoder
        assertNull(manager.acquireFrameTexture(pip, 66_666L))
        assertEquals(1, creations)
    }

    @Test
    fun releaseAll_tearsDownAllActiveDecoders_andPreventsPostReleaseAcquisitions() {
        val created = mutableListOf<FakeExportPipDecoder>()
        val manager = ExportPipDecoderManager(
            maxHardwarePipDecoders = 2,
            decoderFactory = ExportPipDecoderFactory { item, allowHw ->
                FakeExportPipDecoder(item.id, allowHw).also { created.add(it) }
            }
        )
        val p1 = pipItem("p1", 0L, 4_000_000L)
        val p2 = pipItem("p2", 0L, 4_000_000L)
        assertNotNull(manager.acquireFrameTexture(p1, 0L))
        assertNotNull(manager.acquireFrameTexture(p2, 0L))
        assertEquals(2, manager.activeDecoderCount)

        manager.releaseAll()
        assertEquals(0, manager.activeDecoderCount)
        assertTrue(created.all { it.releaseCount == 1 })
        assertNull(manager.acquireFrameTexture(p1, 33_333L))
    }
}
