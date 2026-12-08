package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.DeviceQuirks
import com.flowcut.app.engine.perf.GpuTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePreviewLayoutMathTest {

    @Test
    fun `computes 2px aligned 540p and 720p FBO dimensions across 16_9 9_16 and 1_1 aspects`() {
        val fbo540Landscape = NativePreviewLayoutMath.computePreviewFboDimensions(16f / 9f, 540)
        assertEquals(960 to 540, fbo540Landscape)
        assertEquals(0, fbo540Landscape.first % 2)
        assertEquals(0, fbo540Landscape.second % 2)

        val fbo540Portrait = NativePreviewLayoutMath.computePreviewFboDimensions(9f / 16f, 540)
        assertEquals(540 to 960, fbo540Portrait)
        assertEquals(0, fbo540Portrait.first % 2)
        assertEquals(0, fbo540Portrait.second % 2)

        val fbo540Square = NativePreviewLayoutMath.computePreviewFboDimensions(1f, 540)
        assertEquals(540 to 540, fbo540Square)

        val fbo720Landscape = NativePreviewLayoutMath.computePreviewFboDimensions(16f / 9f, 720)
        assertEquals(1280 to 720, fbo720Landscape)

        val fbo720Portrait = NativePreviewLayoutMath.computePreviewFboDimensions(9f / 16f, 720)
        assertEquals(720 to 1280, fbo720Portrait)

        val fbo720Square = NativePreviewLayoutMath.computePreviewFboDimensions(1f, 720)
        assertEquals(720 to 720, fbo720Square)
    }

    @Test
    fun `resolves 540p cap on LOW ULTRA_LOW or single-VPU and 720p cap on MID HIGH FLAGSHIP`() {
        val lowSingleVpu = DeviceCapabilityMatrix.resolve(
            profile = DeviceProfile(
                sdk = 30,
                totalRamMb = 3072L,
                isLowRam = false,
                mediaPerfClass = 0,
                hwAvcEnc1080p60 = false,
                hwAvcDecInstances = 3,
                cpuCores = 8,
                is64Bit = true,
                hw1440pEnc = false,
                hw4kEnc = false,
                gpuTier = GpuTier.LOW
            ),
            quirks = DeviceQuirks(isSingleVpuChipset = true)
        )
        assertEquals(540, NativePreviewLayoutMath.resolvePreviewShortSideCap(lowSingleVpu))

        val highMultiVpu = DeviceCapabilityMatrix.resolve(
            profile = DeviceProfile(
                sdk = 35,
                totalRamMb = 8192L,
                isLowRam = false,
                mediaPerfClass = 34,
                hwAvcEnc1080p60 = true,
                hwAvcDecInstances = 12,
                cpuCores = 8,
                is64Bit = true,
                hw1440pEnc = true,
                hw4kEnc = true,
                gpuTier = GpuTier.HIGH
            ),
            quirks = DeviceQuirks.NONE
        )
        assertEquals(720, NativePreviewLayoutMath.resolvePreviewShortSideCap(highMultiVpu))

        // Runtime-learned preview cap downgrades even high-end devices cleanly to 540p
        val learnedDowngraded = DeviceCapabilityMatrix.resolve(
            profile = highMultiVpu.profile,
            quirks = DeviceQuirks(previewResolutionCap = 540)
        )
        assertEquals(540, NativePreviewLayoutMath.resolvePreviewShortSideCap(learnedDowngraded))
    }

    @Test
    fun `packs up to 5 normalized layer transforms and crops cleanly with zero unused leaks`() {
        val buffer = FloatArray(NativePreviewLayoutMath.PACKED_BUFFER_SIZE)
        val layers = listOf(
            NativeSlotTransform(
                centerX = 0.5f,
                centerY = 0.5f,
                scaleX = 1.0f,
                scaleY = 1.0f,
                rotationRad = 0.0f,
                cropL = 0.0f,
                cropT = 0.0f,
                cropR = 1.0f,
                cropB = 1.0f,
                opacity = 1.0f,
                visible = true
            ),
            NativeSlotTransform(
                centerX = 0.75f,
                centerY = 0.25f,
                scaleX = 0.4f,
                scaleY = 0.4f,
                rotationRad = 0.5f,
                cropL = 0.2f,
                cropT = 0.1f,
                cropR = 0.1f, // inverted -> clamped to >= cropL (0.2f)
                cropB = 0.9f,
                opacity = 1.5f, // clamped to 1.0f
                visible = true
            )
        )

        NativePreviewLayoutMath.packLayerTransforms(layers, buffer)

        // Slot 0 (Main)
        assertEquals(0.5f, buffer[0], 1e-5f)
        assertEquals(1.0f, buffer[9], 1e-5f)
        assertEquals(1.0f, buffer[10], 1e-5f)

        // Slot 1 (PiP 0)
        val s1 = NativePreviewLayoutMath.FLOATS_PER_TRANSFORM
        assertEquals(0.75f, buffer[s1 + 0], 1e-5f)
        assertEquals(0.25f, buffer[s1 + 1], 1e-5f)
        assertEquals(0.4f, buffer[s1 + 2], 1e-5f)
        assertEquals(0.5f, buffer[s1 + 4], 1e-5f)
        assertEquals(0.2f, buffer[s1 + 5], 1e-5f)
        assertEquals(0.2f, buffer[s1 + 7], 1e-5f) // cropR clamped to >= cropL
        assertEquals(1.0f, buffer[s1 + 9], 1e-5f) // opacity clamped
        assertEquals(1.0f, buffer[s1 + 10], 1e-5f)

        // Slots 2..4 (unused -> visible == 0f, opacity == 0f)
        for (slot in 2 until NativePreviewLayoutMath.MAX_SLOTS) {
            val base = slot * NativePreviewLayoutMath.FLOATS_PER_TRANSFORM
            assertEquals(0.0f, buffer[base + 9], 1e-5f)
            assertEquals(0.0f, buffer[base + 10], 1e-5f)
        }
    }

    @Test
    fun `gl compositor JNI wrappers degrade safely to no-ops on JVM host`() {
        NativeEngineConfig.resetForTesting()
        assertFalse(NativeEngineConfig.USE_NATIVE_ENGINE)
        val texIds = IntArray(NativePreviewLayoutMath.MAX_SLOTS)
        assertFalse(NativePreviewLayoutMath.initGl(720, texIds))
        NativePreviewLayoutMath.resizeGl(1080, 1920, 720)
        assertFalse(NativePreviewLayoutMath.attachSlotSurfaceTexture(0, null))
        NativePreviewLayoutMath.markSlotFrameAvailable(0)
        assertFalse(NativePreviewLayoutMath.hasFirstMainFrame())
        NativePreviewLayoutMath.updateLayerTransforms(FloatArray(NativePreviewLayoutMath.PACKED_BUFFER_SIZE))
        NativePreviewLayoutMath.renderFrame()
        NativePreviewLayoutMath.releaseGl()
        assertTrue(texIds.all { it == 0 })
    }

    @Test
    fun `computes aspect-fit scale cleanly for matching, letterboxed, pillarboxed, and invalid aspects`() {
        val (sameX, sameY) = NativePreviewLayoutMath.computeAspectFitScale(16f / 9f, 16f / 9f)
        assertEquals(1.0f, sameX, 1e-5f)
        assertEquals(1.0f, sameY, 1e-5f)

        // Landscape media inside portrait canvas -> full width, letterboxed height
        val (wideX, wideY) = NativePreviewLayoutMath.computeAspectFitScale(16f / 9f, 9f / 16f)
        assertEquals(1.0f, wideX, 1e-5f)
        assertEquals((9f / 16f) / (16f / 9f), wideY, 1e-4f)

        // Portrait media inside landscape canvas -> pillarboxed width, full height
        val (tallX, tallY) = NativePreviewLayoutMath.computeAspectFitScale(9f / 16f, 16f / 9f)
        assertEquals((9f / 16f) / (16f / 9f), tallX, 1e-4f)
        assertEquals(1.0f, tallY, 1e-5f)

        // Invalid inputs safely fall back to (1, 1)
        assertEquals(1.0f to 1.0f, NativePreviewLayoutMath.computeAspectFitScale(0f, 16f / 9f))
        assertEquals(1.0f to 1.0f, NativePreviewLayoutMath.computeAspectFitScale(Float.NaN, 1f))
    }

    @Test
    fun `syncExternalClockUs updates playhead without firing seekEventListener or starting clock`() {
        val controller = com.flowcut.app.core.playback.PlaybackController()
        var seekEvents = 0
        controller.seekEventListener = object : com.flowcut.app.core.playback.PlaybackController.SeekEventListener {
            override fun onSeekEvent(source: String, targetUs: Long, playheadUs: Long, coalesced: Boolean) {
                seekEvents++
            }
        }
        controller.syncExternalClockUs(1_250_000L)
        assertEquals(1_250_000L, controller.playhead.timeUs)
        assertEquals(com.flowcut.app.core.playback.PlayMode.PAUSED, controller.playhead.mode)
        assertEquals(0, seekEvents)
    }
}
