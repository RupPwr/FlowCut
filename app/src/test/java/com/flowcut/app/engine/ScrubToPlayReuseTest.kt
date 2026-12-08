package com.flowcut.app.engine

import com.flowcut.app.audio.ClipAudioDecoder
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Verifies that resources prepared during Timeline Scrubbing or Pause (decoders, synced frames,
 * audio ring buffers) are safely reused when Play is pressed — eliminating redundant seeking,
 * codec flushes, duplicate decoding, and false-unready stalls while still updating/invalidating
 * cleanly whenever timeline position or media changes.
 */
class ScrubToPlayReuseTest {

    @Test
    fun settledScrubToPlay_reusesPreparedResourcesWithZeroMissingWork() {
        for (tier in listOf(Tier.LOW, Tier.MID, Tier.HIGH)) {
            for (pipCount in 0..4) {
                val budget = PlaybackReadinessPolicy.resolveBudget(tier, pipCount, Level.FULL)
                assertTrue(budget.maxWaitMs > 0L)
                assertTrue(budget.minAudioBufferedMs >= 40)

                val decision = PlaybackReadinessPolicy.decidePlayStart(
                    hasMainClips = true,
                    wasScrubbingOrFlinging = false,
                    didWrapToStart = false,
                    isMainVideoReady = true,
                    areActivePipsReady = true,
                    isAudioReady = true,
                    isHeavyMultiLayer = pipCount > 0
                )
                assertEquals(
                    "Settled scrub with ready Main+$pipCount PIPs+Audio on $tier must start immediately",
                    PlayStartDecision.START_IMMEDIATELY,
                    decision
                )

                val prepWork = PlaybackReadinessPolicy.computeMissingPlayPrepWork(
                    hasMainClips = true,
                    wasScrubbingOrFlinging = false,
                    didWrapToStart = false,
                    isMainVideoReady = true,
                    activePipCount = pipCount,
                    areActivePipsReady = true,
                    isAudioReady = true
                )
                assertFalse("No work needed when already prepared ($tier, $pipCount PIPs)", prepWork.anyWorkNeeded)
                assertFalse(prepWork.needMainSeek)
                assertFalse(prepWork.needPipPrep)
                assertFalse(prepWork.needAudioPrep)
            }
        }
    }

    @Test
    fun partialReadinessOnPlay_preparesOnlyMissingSubsystemWithoutTouchingReadyStreams() {
        // Case 1: Main + 4 PIPs already synced from scrubbing; ONLY audio still buffering
        val audioOnly = PlaybackReadinessPolicy.computeMissingPlayPrepWork(
            hasMainClips = true,
            wasScrubbingOrFlinging = false,
            didWrapToStart = false,
            isMainVideoReady = true,
            activePipCount = 4,
            areActivePipsReady = true,
            isAudioReady = false
        )
        assertFalse("Ready Main Clip must NOT be re-seeked", audioOnly.needMainSeek)
        assertFalse("Ready 4 PIPs must NOT be re-prepared", audioOnly.needPipPrep)
        assertTrue("Missing audio must be prepared", audioOnly.needAudioPrep)

        // Case 2: Main + Audio ready; 1 of 4 PIPs still catching up
        val pipOnly = PlaybackReadinessPolicy.computeMissingPlayPrepWork(
            hasMainClips = true,
            wasScrubbingOrFlinging = false,
            didWrapToStart = false,
            isMainVideoReady = true,
            activePipCount = 4,
            areActivePipsReady = false,
            isAudioReady = true
        )
        assertFalse("Ready Main Clip must NOT be re-seeked", pipOnly.needMainSeek)
        assertTrue("Missing PIP layer must be prepared", pipOnly.needPipPrep)
        assertFalse("Ready Audio must NOT be re-prewarmed", pipOnly.needAudioPrep)

        // Case 3: Play interrupts active mid-scrub while PIPs & Audio are already ready -> only Main seeks
        val midScrubMainOnly = PlaybackReadinessPolicy.computeMissingPlayPrepWork(
            hasMainClips = true,
            wasScrubbingOrFlinging = true,
            didWrapToStart = false,
            isMainVideoReady = true,
            activePipCount = 2,
            areActivePipsReady = true,
            isAudioReady = true
        )
        assertTrue("Mid-scrub keyframe Main Clip requires exact frame seek", midScrubMainOnly.needMainSeek)
        assertFalse("Already-ready PIPs must be reused", midScrubMainOnly.needPipPrep)
        assertFalse("Already-ready Audio must be reused", midScrubMainOnly.needAudioPrep)

        // Case 4: Wrap-to-start genuinely changed playhead position -> all active streams at 0L must prepare
        val wrapWork = PlaybackReadinessPolicy.computeMissingPlayPrepWork(
            hasMainClips = true,
            wasScrubbingOrFlinging = false,
            didWrapToStart = true,
            isMainVideoReady = true,
            activePipCount = 3,
            areActivePipsReady = true,
            isAudioReady = true
        )
        assertTrue(wrapWork.needMainSeek)
        assertTrue(wrapWork.needPipPrep)
        assertTrue(wrapWork.needAudioPrep)
    }

    @Test
    fun settledPositionCache_deduplicatesIdenticalScrubEndAndInvalidatesOnMoveOrMediaEdit() {
        val settledUs = 12_500_000L
        val snapshotVer = 42L

        // Duplicate scrub-end / FrameDriver stoppedMoving at exact same position -> reusable
        assertTrue(
            PlaybackReadinessPolicy.isSettledPositionReusable(
                targetUs = settledUs,
                lastPreparedUs = settledUs,
                currentSnapshotVersion = snapshotVer,
                lastPreparedSnapshotVersion = snapshotVer,
                sameLayerPlan = true
            )
        )
        // Sub-20ms rounding jitter at settled position -> still reusable
        assertTrue(
            PlaybackReadinessPolicy.isSettledPositionReusable(
                targetUs = settledUs + 15_000L,
                lastPreparedUs = settledUs,
                currentSnapshotVersion = snapshotVer,
                lastPreparedSnapshotVersion = snapshotVer,
                sameLayerPlan = true
            )
        )
        // Timeline position moved -> invalidated!
        assertFalse(
            PlaybackReadinessPolicy.isSettledPositionReusable(
                targetUs = settledUs + 50_000L,
                lastPreparedUs = settledUs,
                currentSnapshotVersion = snapshotVer,
                lastPreparedSnapshotVersion = snapshotVer,
                sameLayerPlan = true
            )
        )
        // Media/project edited (snapshot version changed) -> invalidated!
        assertFalse(
            PlaybackReadinessPolicy.isSettledPositionReusable(
                targetUs = settledUs,
                lastPreparedUs = settledUs,
                currentSnapshotVersion = snapshotVer + 1L,
                lastPreparedSnapshotVersion = snapshotVer,
                sameLayerPlan = true
            )
        )
        // Overlay/PIP/Audio plan edited -> invalidated!
        assertFalse(
            PlaybackReadinessPolicy.isSettledPositionReusable(
                targetUs = settledUs,
                lastPreparedUs = settledUs,
                currentSnapshotVersion = snapshotVer,
                lastPreparedSnapshotVersion = snapshotVer,
                sameLayerPlan = false
            )
        )
        // Uninitialized / explicitly invalidated cache -> not reusable
        assertFalse(
            PlaybackReadinessPolicy.isSettledPositionReusable(
                targetUs = settledUs,
                lastPreparedUs = -1L,
                currentSnapshotVersion = snapshotVer,
                lastPreparedSnapshotVersion = snapshotVer,
                sameLayerPlan = true
            )
        )
    }

    @Test
    fun audioDecoderRangeCoverage_reusesAacOpusPacketAlignedBuffersWithoutFlushLoop() {
        val targetFrame = 48_000L // 1.000 s
        // AAC/Opus first decoded packet PTS after SEEK_TO_PREVIOUS_SYNC often lands +10.6ms after target
        val alignedCurStart = 48_512L
        val alignedCurEnd = alignedCurStart + ClipAudioDecoder.PREFILL_FRAMES

        assertTrue(
            "Packet-aligned start within tolerance of anchored seek must NOT trigger re-seek",
            ClipAudioDecoder.isWithinAlignedStart(
                targetFrame = targetFrame,
                curStart = alignedCurStart,
                anchoredTargetFrame = targetFrame
            )
        )
        assertTrue(
            "Packet-aligned pre-buffered audio must report ready on Play without hanging PLAYBACK_PREP",
            ClipAudioDecoder.isRangeCoveringTarget(
                targetFrame = targetFrame,
                curStart = alignedCurStart,
                curEnd = alignedCurEnd,
                minBufferedFrames = 2_400L,
                outputEos = false,
                anchoredTargetFrame = targetFrame
            )
        )
        assertTrue(
            "Packet-aligned ~1.0s buffer must skip background thread wakeup in seekAndPrefillAsync",
            ClipAudioDecoder.hasHealthyLookahead(
                targetFrame = targetFrame,
                curStart = alignedCurStart,
                curEnd = alignedCurEnd,
                outputEos = false,
                anchoredTargetFrame = targetFrame
            )
        )

        // Genuine backward seek outside tolerance must NOT falsely reuse buffer
        assertFalse(
            ClipAudioDecoder.isWithinAlignedStart(
                targetFrame = 24_000L,
                curStart = alignedCurStart,
                anchoredTargetFrame = targetFrame
            )
        )
        assertFalse(
            ClipAudioDecoder.isRangeCoveringTarget(
                targetFrame = 24_000L,
                curStart = alignedCurStart,
                curEnd = alignedCurEnd,
                minBufferedFrames = 2_400L,
                outputEos = false,
                anchoredTargetFrame = targetFrame
            )
        )

        // Without an anchored seek, target < curStart must still seek cleanly
        assertFalse(
            ClipAudioDecoder.isWithinAlignedStart(
                targetFrame = targetFrame,
                curStart = alignedCurStart,
                anchoredTargetFrame = -1L
            )
        )

        // Short clip near EOF with aligned start must be treated as ready & healthy
        assertTrue(
            ClipAudioDecoder.isRangeCoveringTarget(
                targetFrame = targetFrame,
                curStart = alignedCurStart,
                curEnd = alignedCurStart + 1_024L,
                minBufferedFrames = 2_400L,
                outputEos = true,
                anchoredTargetFrame = targetFrame
            )
        )
        assertTrue(
            ClipAudioDecoder.hasHealthyLookahead(
                targetFrame = targetFrame,
                curStart = alignedCurStart,
                curEnd = alignedCurStart + 1_024L,
                outputEos = true,
                anchoredTargetFrame = targetFrame
            )
        )
    }

    @Test
    fun clipAudioDecoder_cachesMissingSilentClipAsPreparedAndPrimesWavAtInitialTarget() {
        // Missing/silent file must mark isPrepared = true so scrub-end & Play never re-open disk
        val missingDecoder = ClipAudioDecoder("/tmp/flowcut_nonexistent_silent_clip_${System.nanoTime()}.mp4")
        try {
            assertTrue("Missing/silent file must be marked prepared once", missingDecoder.isPrepared)
            assertFalse("Missing/silent file must report hasAudio = false", missingDecoder.hasAudio)
            assertTrue("Silent decoder must immediately report ready for Play", missingDecoder.isReadyForPlaybackAt(48_000L))
        } finally {
            missingDecoder.release()
        }

        // Real WAV file primed directly with initialTargetFrame
        val wavFile = File.createTempFile("flowcut_scrub_reuse_", ".wav")
        try {
            writeSilentPcm16StereoWav(wavFile, sampleRate = 48_000, numFrames = 96_000)
            val wavDecoder = ClipAudioDecoder(wavFile.absolutePath, initialTargetFrame = 48_000L)
            try {
                assertTrue(wavDecoder.isPrepared)
                assertTrue(wavDecoder.hasAudio)
                assertTrue(wavDecoder.isReadyForPlaybackAt(48_000L, minBufferedFrames = 2_400))
            } finally {
                wavDecoder.release()
            }
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun mainClipSeekReuseTolerance_acceptsSettled24And30FpsFramesAndRejectsCoarseKeyframes() {
        // 24fps clip settled at target - 36ms is the exact nearest frame (must reuse without GOP flush)
        assertTrue(
            PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = 1_964_000L,
                targetUs = 2_000_000L,
                frameDurationUs = 41_667L
            )
        )
        // 30fps clip settled at target - 32ms is the exact nearest frame (must reuse without GOP flush)
        assertTrue(
            PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = 1_968_000L,
                targetUs = 2_000_000L,
                frameDurationUs = 33_333L
            )
        )
        // Stale coarse scrub keyframe 500ms behind target must NOT be falsely reused
        assertFalse(
            PreviewLoadingCoordinator.isFramePtsNearTarget(
                lastRenderedPtsUs = 1_500_000L,
                targetUs = 2_000_000L,
                frameDurationUs = 33_333L
            )
        )
    }

    private fun writeSilentPcm16StereoWav(file: File, sampleRate: Int, numFrames: Int) {
        val channels = 2
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val dataSize = numFrames * blockAlign
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0L)
            raf.write(header)
            raf.write(ByteArray(dataSize))
        }
    }
}
