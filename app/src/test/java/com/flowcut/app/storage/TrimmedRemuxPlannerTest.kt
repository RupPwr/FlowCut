package com.flowcut.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrimmedRemuxPlannerTest {

    @Test
    fun computeRemuxWindow_anchorsToPrecedingKeyframeAndAddsEndGopMargin() {
        val startUs = 1_500_000_000L // 25:00
        val endUs = 1_560_000_000L   // 26:00 (1 minute trimmed from long video)
        val firstKeyUs = 1_496_000_000L // Preceding IDR at 24:56

        val window = TrimmedRemuxPlanner.computeRemuxWindow(startUs, endUs, firstKeyUs)
        assertEquals(1_496_000_000L, window.syncOffsetUs)
        assertEquals(endUs + TrimmedRemuxPlanner.END_GOP_MARGIN_US, window.videoStopUs)
        assertEquals(endUs + TrimmedRemuxPlanner.END_GOP_MARGIN_US, window.audioStopUs)
        assertEquals(60_000_000L, window.targetDurationUs)
    }

    @Test
    fun computePostRemuxTimeMap_preservesExactMillisecondTrimAccuracy() {
        val startUs = 1_500_500_000L // 25:00.500
        val endUs = 1_560_500_000L   // 26:00.500 (exact 60s)
        val syncOffsetUs = 1_496_000_000L // Keyframe 4.5s before start
        val muxedDurUs = 64_800_000L // 64.8s muxed file

        val (timeMap, naturalDurUs) = TrimmedRemuxPlanner.computePostRemuxTimeMap(
            requestedStartUs = startUs,
            requestedEndUs = endUs,
            syncOffsetUs = syncOffsetUs,
            muxedDurationUs = muxedDurUs
        )

        assertEquals(4_500_000L, timeMap.inUs)
        assertEquals(64_500_000L, timeMap.outUs)
        assertEquals(60_000_000L, timeMap.outUs - timeMap.inUs)
        assertEquals(64_800_000L, naturalDurUs)
    }

    @Test
    fun isMp4MuxableAudioMime_filtersUnsafeAudioTracksBeforeMuxerCrash() {
        assertTrue(TrimmedRemuxPlanner.isMp4MuxableAudioMime("audio/mp4a-latm", sdkInt = 30))
        assertTrue(TrimmedRemuxPlanner.isMp4MuxableAudioMime("audio/opus", sdkInt = 30))
        assertFalse(TrimmedRemuxPlanner.isMp4MuxableAudioMime("audio/opus", sdkInt = 28))
        assertFalse(TrimmedRemuxPlanner.isMp4MuxableAudioMime("audio/ac3", sdkInt = 36))
        assertFalse(TrimmedRemuxPlanner.isMp4MuxableAudioMime("audio/eac3", sdkInt = 36))
        assertFalse(TrimmedRemuxPlanner.isMp4MuxableAudioMime("audio/raw", sdkInt = 36))
    }

    @Test
    fun computeNextBufferCapacity_growsSafelyForLarge4kKeyframesAndRejectsAbsurdSizes() {
        // Fits already -> keep unchanged
        assertEquals(2 * 1024 * 1024, TrimmedRemuxPlanner.computeNextBufferCapacity(2 * 1024 * 1024, 1_500_000))
        // Exceeds 2MB -> grows to 4MB
        val grown = TrimmedRemuxPlanner.computeNextBufferCapacity(2 * 1024 * 1024, 3_100_000)
        assertTrue("Grown buffer must hold needed bytes", grown >= 3_100_000)
        assertEquals(4 * 1024 * 1024, grown)
        // Exceeds 16MB hard cap -> returns -1
        assertEquals(-1, TrimmedRemuxPlanner.computeNextBufferCapacity(2 * 1024 * 1024, 20 * 1024 * 1024))
    }

    @Test
    fun computeRemuxProgress_tracksMonotonicPacketTimestampProgress() {
        val syncOffset = 1_000_000_000L
        val endUs = 1_100_000_000L // 100s span

        assertEquals(0f, TrimmedRemuxPlanner.computeRemuxProgress(syncOffset, syncOffset, endUs), 0.001f)
        assertEquals(0.5f, TrimmedRemuxPlanner.computeRemuxProgress(1_050_000_000L, syncOffset, endUs), 0.001f)
        assertEquals(1f, TrimmedRemuxPlanner.computeRemuxProgress(endUs + 200_000L, syncOffset, endUs), 0.001f)
    }

    @Test
    fun shouldAllowFullFileFallback_blocksMultiGbLongVideoCopyFallback() {
        val tenGbFree = 10L * 1024L * 1024L * 1024L
        // Small 80 MB clip -> allowed if storage available
        assertTrue(TrimmedRemuxPlanner.shouldAllowFullFileFallback(80L * 1024L * 1024L, tenGbFree))
        // Huge 2.5 GB long video -> NEVER silently copy full file!
        assertFalse(TrimmedRemuxPlanner.shouldAllowFullFileFallback(2_500L * 1024L * 1024L, tenGbFree))
        // Small clip without enough disk space -> rejected
        assertFalse(TrimmedRemuxPlanner.shouldAllowFullFileFallback(100L * 1024L * 1024L, 50L * 1024L * 1024L))
    }

    @Test
    fun isSizeWithinDecoderBounds_acceptsNativeAndRotatedModernPhoneResolutions() {
        // Decoder advertises landscape 4K max (3840x2160)
        assertTrue(TrimmedRemuxPlanner.isSizeWithinDecoderBounds(2160, 3840, 64, 3840, 64, 2160))
        // Modern 20:9 portrait screen recording (1080x2400)
        assertTrue(TrimmedRemuxPlanner.isSizeWithinDecoderBounds(1080, 2400, 64, 3840, 64, 2160))
        // 8K exceeds 4K decoder bounds
        assertFalse(TrimmedRemuxPlanner.isSizeWithinDecoderBounds(7680, 4320, 64, 3840, 64, 2160))
    }
}
