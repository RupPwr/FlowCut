package com.flowcut.app.engine

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipPlaybackPolicyTest {

    @Test
    fun resolvePlaybackProfile_reservesMainVideoHardwareHeadroomAcrossTiers() {
        val lowEnd = DeviceProfile(
            sdk = 30,
            totalRamMb = 2800L,
            isLowRam = true,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = false,
            hwAvcDecInstances = 3
        )
        val lowProfile = PipDecodePolicy.resolvePlaybackProfile(lowEnd, Tier.LOW)
        assertEquals(0, lowProfile.maxHardwareStreamDecoders)
        assertEquals(2, lowProfile.maxConcurrentStreamDecoders)
        assertEquals(540, lowProfile.previewMaxDim)

        val midRange = DeviceProfile(
            sdk = 31,
            totalRamMb = 4096L,
            isLowRam = false,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 5
        )
        val midProfile = PipDecodePolicy.resolvePlaybackProfile(midRange, Tier.MID)
        assertEquals(2, midProfile.maxHardwareStreamDecoders)
        assertEquals(3, midProfile.maxConcurrentStreamDecoders)
        assertEquals(640, midProfile.previewMaxDim)

        val highEnd = DeviceProfile(
            sdk = 34,
            totalRamMb = 8192L,
            isLowRam = false,
            mediaPerfClass = 33,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 8
        )
        val highProfile = PipDecodePolicy.resolvePlaybackProfile(highEnd, Tier.HIGH)
        assertEquals(4, highProfile.maxHardwareStreamDecoders)
        assertEquals(4, highProfile.maxConcurrentStreamDecoders)
        assertEquals(720, highProfile.previewMaxDim)
        assertEquals(60, highProfile.maxStreamFps)

        // High-RAM device with tight HW decoder pool must still reserve Main Video slots
        val constrainedHigh = highEnd.copy(hwAvcDecInstances = 3)
        val constrainedProfile = PipDecodePolicy.resolvePlaybackProfile(constrainedHigh, Tier.HIGH)
        assertEquals(0, constrainedProfile.maxHardwareStreamDecoders)
        assertTrue(constrainedProfile.maxConcurrentStreamDecoders >= 2)
    }

    @Test
    fun decideStreamAction_streamsContinuouslyForwardWithoutSpuriousFlushes() {
        val frameDurUs = 33_333L

        // Cold start requires initial seek & flush
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 500_000L,
                lastRenderedPtsUs = -1L,
                currentDecoderPtsUs = -1L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = -1L
            )
        )

        // Same frame window holds without wasted decode
        assertEquals(
            PipStreamAction.HOLD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 510_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Advancing monotonically to next frame decodes sequentially forward (never flushes)
        assertEquals(
            PipStreamAction.DECODE_FORWARD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 533_333L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Fast 2x/4x forward advance within 2.5s still streams forward without GOP seek stall
        assertEquals(
            PipStreamAction.DECODE_FORWARD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 1_500_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Large forward jump > 2.5s seeks cleanly to target GOP
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 4_000_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )

        // Backward scrub seeks cleanly
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 200_000L,
                lastRenderedPtsUs = 500_000L,
                currentDecoderPtsUs = 500_000L,
                frameDurationUs = frameDurUs,
                outputEos = false,
                lastVideoPtsUs = 500_000L
            )
        )
    }

    @Test
    fun decideStreamAction_holdsConfirmedEosTailAndRecoversOnBackwardSeek() {
        val frameDurUs = 33_333L

        // At clip tail after EOS: hold final frame (no ping-pong seek loop)
        assertEquals(
            PipStreamAction.HOLD,
            PipDecodePolicy.decideStreamAction(
                targetUs = 5_000_000L,
                lastRenderedPtsUs = 4_966_000L,
                currentDecoderPtsUs = 4_966_000L,
                frameDurationUs = frameDurUs,
                outputEos = true,
                lastVideoPtsUs = 4_966_000L
            )
        )

        // Scrubbing backward out of EOS triggers clean SEEK_AND_FLUSH
        assertEquals(
            PipStreamAction.SEEK_AND_FLUSH,
            PipDecodePolicy.decideStreamAction(
                targetUs = 2_000_000L,
                lastRenderedPtsUs = 4_966_000L,
                currentDecoderPtsUs = 4_966_000L,
                frameDurationUs = frameDurUs,
                outputEos = true,
                lastVideoPtsUs = 4_966_000L
            )
        )
    }

    @Test
    fun stallAndIdleReclamationAndAspectDims_behaveDeterministically() {
        assertFalse(PipDecodePolicy.isStreamStalled(consecutiveZeroOutputPasses = 5, elapsedWithoutFrameMs = 200L))
        assertFalse(PipDecodePolicy.isStreamStalled(consecutiveZeroOutputPasses = 20, elapsedWithoutFrameMs = 300L))
        assertTrue(PipDecodePolicy.isStreamStalled(consecutiveZeroOutputPasses = 20, elapsedWithoutFrameMs = 700L))

        assertFalse(PipDecodePolicy.shouldReclaimIdleStream(lastAccessMs = 1000L, nowMs = 2500L, idleReleaseMs = 3000L))
        assertTrue(PipDecodePolicy.shouldReclaimIdleStream(lastAccessMs = 1000L, nowMs = 4500L, idleReleaseMs = 3000L))

        val (portW, portH) = PipDecodePolicy.computeAdaptivePreviewDims(1080, 1920, maxDimCap = 720)
        assertEquals(720, portH)
        assertEquals(404, portW)
        assertEquals(0, portW % 2)
        assertEquals(0, portH % 2)

        val (landW, landH) = PipDecodePolicy.computeAdaptivePreviewDims(1920, 1080, maxDimCap = 540)
        assertEquals(540, landW)
        assertEquals(302, landH)
        assertEquals(0, landW % 2)
        assertEquals(0, landH % 2)
    }
}
