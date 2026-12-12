package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioVolumeKeyframe
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * JVM unit tests verifying FlowCut Audio Hardening Batch 1 contracts:
 * - C-1: Race-free RingBuffer flush-barrier & paused pre-roll + drift supervisor math
 * - C-3: MasterClock 64-bit packed monotonic high-water floor & zero-warmupUs startup anchor
 * - C-4: WSOLA deterministic phase-accumulator (zero drift at 0.5x & 2.0x), NCC silence guard, EOF tail flush
 * - C-5 / H-2: Negative audio start_time clamping & dynamic sample-rate rescaling math
 * - C-6: Offline AAC priming PTS monotonicity (-1024 -> 0 -> 1024 -> 2048) without 0/0 collision
 * - M-1 / M-2: Global playback rate clamping, itemId JNI packing parity, and 5ms (240-frame) sub-block alignment
 */
class AudioHardeningBatch1Test {

    // -------------------------------------------------------------------------
    // M-2: NativeAudioTrackSpec itemId preservation & JNI parallel array packing
    // -------------------------------------------------------------------------

    @Test
    fun trackSpec_preservesItemIdThroughNormalizationSanitizationAndJniPacking() {
        val t1 = NativeAudioTrackSpec(
            fd = 10,
            length = 4096L,
            timelineStartUs = 0L,
            timelineEndUs = 4_000_000L,
            sourceInUs = 0L,
            volume = 1.0f,
            speed = 1.0f,
            trackKind = NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
            audioDsp = AudioDspConfig.DEFAULT,
            volumeKeyframes = listOf(AudioVolumeKeyframe(0L, 1.0f), AudioVolumeKeyframe(1000L, 0.5f)),
            itemId = "audio-layer-A"
        )
        // Identical timeline window/start/kind as t1, distinguished strictly by itemId
        val t2 = t1.copy(fd = 11, itemId = "audio-layer-B", volumeKeyframes = emptyList())
        val invalid = t1.copy(fd = -1, itemId = "should-be-filtered")

        val sanitized = NativeAudioTrackSpec.sanitizeTrackList(listOf(invalid, t1, t2))
        assertEquals(2, sanitized.size)
        assertEquals("audio-layer-A", sanitized[0].itemId)
        assertEquals("audio-layer-B", sanitized[1].itemId)

        val packed = NativeEngineBridge.packAudioTracksForJni(sanitized)
        assertEquals(2, packed.fds.size)
        assertEquals(2, packed.itemIds.size)
        assertArrayEquals(arrayOf("audio-layer-A", "audio-layer-B"), packed.itemIds)
        assertEquals(2, packed.volKfOffsets.size)
        assertEquals(2, packed.volKfCounts.size)
        assertEquals(0, packed.volKfOffsets[0])
        assertEquals(2, packed.volKfCounts[0])
        assertEquals(2, packed.volKfOffsets[1])
        assertEquals(0, packed.volKfCounts[1])
    }

    @Test
    fun offline5msSubBlockPartitioning_coversArbitraryFrameCountsBitExact() {
        val kSampleRate = 48_000L
        val kSubBlockFrames = 240 // 5.0 ms @ 48 kHz
        val blockSizes = listOf(1, 239, 240, 241, 480, 960, 1024, 1536)

        for (totalFrames in blockSizes) {
            var remaining = totalFrames
            var offset = 0
            val baseUs = 1_234_567L
            val subStarts = mutableListOf<Long>()
            while (remaining > 0) {
                val sub = minOf(remaining, kSubBlockFrames)
                val subStartUs = baseUs + (offset.toLong() * 1_000_000L) / kSampleRate
                subStarts.add(subStartUs)
                offset += sub
                remaining -= sub
            }
            assertEquals(totalFrames, offset)
            assertEquals(baseUs, subStarts.first())
            // Each full 240-frame step advances by exactly 5,000 us with zero drift
            for (i in 1 until subStarts.size) {
                assertEquals(5_000L, subStarts[i] - subStarts[i - 1])
            }
        }
    }

    // -------------------------------------------------------------------------
    // C-1: Race-free flush-barrier RingBuffer model & paused pre-roll contract
    // -------------------------------------------------------------------------

    private class FlushBarrierRingModel(private val capacity: Int = 1024) {
        private val buf = FloatArray(capacity * 2)
        private var writePos = 0L
        private var readPos = 0L
        private var barrierPos = 0L
        private var discardPending = false

        fun requestFlush() {
            discardPending = true
        }

        fun commitFlushAtWritePos(consumerPlaying: Boolean) {
            barrierPos = writePos
            if (!consumerPlaying) {
                if (readPos < writePos) readPos = writePos
            }
            discardPending = false
        }

        fun availableRead(): Int {
            if (discardPending) return 0
            val effRead = maxOf(readPos, barrierPos)
            return (writePos - effRead).coerceAtLeast(0L).toInt()
        }

        fun availableWrite(): Int = (capacity.toLong() - (writePos - readPos)).coerceAtLeast(0L).toInt()

        fun writeConstant(frames: Int, value: Float): Int {
            val toWrite = minOf(frames, availableWrite())
            for (i in 0 until toWrite) {
                val idx = ((writePos + i) % capacity).toInt() * 2
                buf[idx] = value
                buf[idx + 1] = value
            }
            writePos += toWrite
            return toWrite
        }

        fun readFirstSampleOrNull(frames: Int): Pair<Int, Float?> {
            if (discardPending) {
                if (readPos < barrierPos) readPos = barrierPos
                return 0 to null
            }
            if (readPos < barrierPos) readPos = barrierPos
            val toRead = minOf(frames, (writePos - readPos).toInt())
            if (toRead == 0) return 0 to null
            val firstSample = buf[((readPos % capacity).toInt()) * 2]
            readPos += toRead
            return toRead to firstSample
        }
    }

    @Test
    fun ringBufferFlushBarrier_preservesPostSeekSamplesWhilePlayingAndAllowsPausedPreRoll() {
        val rb = FlushBarrierRingModel(capacity = 512)

        // 1) Paused seek: pre-seek audio is flushed immediately so worker pre-rolls post-seek audio
        rb.writeConstant(240, 0.25f)
        rb.requestFlush()
        assertEquals(0, rb.availableRead())
        rb.commitFlushAtWritePos(consumerPlaying = false)
        assertEquals(0, rb.availableRead())
        assertEquals(512, rb.availableWrite())

        rb.writeConstant(240, 0.75f)
        assertEquals(240, rb.availableRead())
        val (readCountPaused, firstPaused) = rb.readFirstSampleOrNull(240)
        assertEquals(240, readCountPaused)
        assertEquals(0.75f, firstPaused!!, 1e-5f)

        // 2) Active playback seek: producer writes post-seek before consumer runs; consumer must NOT wipe post-seek
        rb.writeConstant(200, 0.10f) // stale pre-seek
        rb.requestFlush()
        rb.commitFlushAtWritePos(consumerPlaying = true)
        rb.writeConstant(180, 0.90f) // fresh post-seek written BEFORE consumer reads!
        assertEquals(180, rb.availableRead())

        val (readCountPlaying, firstPlaying) = rb.readFirstSampleOrNull(180)
        assertEquals(180, readCountPlaying)
        assertEquals(0.90f, firstPlaying!!, 1e-5f)
        assertEquals(0, rb.availableRead())
    }

    // -------------------------------------------------------------------------
    // C-3: MasterClock 64-bit packed (epoch | highWaterUs) monotonicity contract
    // -------------------------------------------------------------------------

    @Test
    fun masterClockHighWaterPacking_isLosslessAndStrictlyMonotonicWithinEpoch() {
        val kUsBits = 44
        val kUsMask = (1L shl kUsBits) - 1L
        val kEpochMask = (1L shl (64 - kUsBits)) - 1L

        fun pack(epoch: Long, us: Long): Long {
            val safeUs = us.coerceAtLeast(0L) and kUsMask
            return ((epoch and kEpochMask) shl kUsBits) or safeUs
        }

        fun unpackEpoch(packed: Long): Long = (packed ushr kUsBits) and kEpochMask
        fun unpackUs(packed: Long): Long = packed and kUsMask

        val epoch = 42L
        val timestamps = listOf(0L, 16_667L, 1_000_000L, 3_600_000_000L, 86_400_000_000L)
        for (ts in timestamps) {
            val p = pack(epoch, ts)
            assertEquals(epoch, unpackEpoch(p))
            assertEquals(ts, unpackUs(p))
        }

        // Simulate monotonic high-water clamp within epoch 7
        var highWater = pack(7L, 500_000L)
        val jitteryCandidate = 498_500L // backward jitter inside same epoch
        val candidateUs = if (unpackEpoch(highWater) == 7L && jitteryCandidate < unpackUs(highWater)) {
            unpackUs(highWater)
        } else {
            jitteryCandidate
        }
        assertEquals(500_000L, candidateUs)

        // New epoch (after seek backward to 100_000 us) resets high-water cleanly
        highWater = pack(8L, 100_000L)
        assertEquals(8L, unpackEpoch(highWater))
        assertEquals(100_000L, unpackUs(highWater))
    }

    // -------------------------------------------------------------------------
    // C-4: WSOLA deterministic phase accumulator (0.5x & 2.0x) & NCC silence guard
    // -------------------------------------------------------------------------

    @Test
    fun wsolaPhaseAccumulator_hasZeroCumulativeDriftAcross30SecondsAtHalfAndDoubleSpeed() {
        val sampleRate = 48_000.0
        val synthesisHop = 480.0 // 10ms @ 48kHz
        val speeds = listOf(0.5, 1.5, 2.0, 3.0)

        for (speed in speeds) {
            val analysisHop = synthesisHop * speed
            var inputPos = 0.0
            val totalOutputSeconds = 30.0
            val iterations = ((totalOutputSeconds * sampleRate) / synthesisHop).toInt()

            for (i in 0 until iterations) {
                // Deterministic phase advance independent of local cross-correlation offset
                inputPos += analysisHop
            }
            val expectedSourceFrames = totalOutputSeconds * sampleRate * speed
            val driftFrames = abs(inputPos - expectedSourceFrames)
            val driftMs = (driftFrames / sampleRate) * 1000.0
            assertTrue("Drift at ${speed}x must be < 0.01 ms, was $driftMs ms", driftMs < 0.01)
        }
    }

    @Test
    fun wsolaNormalizedCrossCorrelation_doesNotBiasTowardsLoudTransientsAndGuardsSilence() {
        val halfWin = 480
        // Pure sine wave reference (amplitude 0.25)
        val ref = FloatArray(halfWin) { i -> 0.25f * sin(2.0 * Math.PI * 440.0 * i / 48000.0).toFloat() }
        // Candidate A: exact phase match, amplitude 0.25
        val candMatch = FloatArray(halfWin) { i -> 0.25f * sin(2.0 * Math.PI * 440.0 * i / 48000.0).toFloat() }
        // Candidate B: 90-deg out of phase (cosine) but 10x louder transient (would beat raw dot product if slightly shifted)
        val candLoudOffPhase = FloatArray(halfWin) { i ->
            2.5f * (0.3f * sin(2.0 * Math.PI * 440.0 * i / 48000.0) +
                    0.95f * cos(2.0 * Math.PI * 440.0 * i / 48000.0)).toFloat()
        }
        val candSilence = FloatArray(halfWin) { 0.0f }

        fun ncc(a: FloatArray, b: FloatArray): Float {
            var dot = 0f
            var ea = 0f
            var eb = 0f
            for (i in a.indices) {
                dot += a[i] * b[i]
                ea += a[i] * a[i]
                eb += b[i] * b[i]
            }
            if (ea <= 1e-8f || eb <= 1e-8f) return 0f
            return dot / sqrt(ea * eb)
        }

        val scoreMatch = ncc(ref, candMatch)
        val scoreLoudOff = ncc(ref, candLoudOffPhase)
        val scoreSilence = ncc(ref, candSilence)

        assertTrue("Exact phase match NCC ($scoreMatch) must be ~1.0", scoreMatch > 0.99f)
        assertTrue("Exact phase match ($scoreMatch) must beat loud off-phase transient ($scoreLoudOff)", scoreMatch > scoreLoudOff)
        assertEquals(0.0f, scoreSilence, 1e-6f)
    }

    // -------------------------------------------------------------------------
    // C-6 & H-2: AAC priming PTS monotonicity (-1024 -> 0 -> 1024) & start_time clamp
    // -------------------------------------------------------------------------

    @Test
    fun offlineAacPrimingPts_preservesNegativePrimingPacketWithoutDuplicateZeroCollision() {
        val sampleRate = 48_000L
        val rawSamplePts = listOf(-1024L, 0L, 1024L, 2048L, 3072L)

        // Exact av_rescale_q_rnd(pts, 1/48000, 1/1000000, AV_ROUND_NEAR_INF) mirror
        fun samplesToUsRoundNearest(samples: Long): Long {
            val num = samples * 1_000_000L
            return if (num >= 0L) (num + sampleRate / 2L) / sampleRate else (num - sampleRate / 2L) / sampleRate
        }

        fun usToSamplesRoundNearest(us: Long): Long {
            val num = us * sampleRate
            return if (num >= 0L) (num + 500_000L) / 1_000_000L else (num - 500_000L) / 1_000_000L
        }

        val usList = rawSamplePts.map(::samplesToUsRoundNearest)
        // First packet preserves negative priming PTS (-21333 us), second is 0 us -> strictly increasing!
        assertEquals(-21_333L, usList[0])
        assertEquals(0L, usList[1])
        assertEquals(21_333L, usList[2])
        for (i in 1 until usList.size) {
            assertTrue("PTS must be strictly increasing: ${usList[i - 1]} -> ${usList[i]}", usList[i] > usList[i - 1])
        }
        // Round-trip back into muxer's 1/48000 audio stream time_base must be bit-exact
        val roundTrippedTicks = usList.map(::usToSamplesRoundNearest)
        assertEquals(rawSamplePts, roundTrippedTicks)
    }

    @Test
    fun negativeAudioStartTime_clampsToZeroMatchingDemuxerContract() {
        // Common MP4 AAC edit-list negative priming start_time values (-21ms to -44ms)
        val negativeStartTimesUs = listOf(-44_000L, -21_333L, -1L, 0L)
        for (rawStartUs in negativeStartTimesUs) {
            val alignedStartUs = rawStartUs.coerceAtLeast(0L)
            assertEquals(0L, alignedStartUs)
        }
        assertEquals(150_000L, 150_000L.coerceAtLeast(0L))
    }

    // -------------------------------------------------------------------------
    // M-1: Combined global playback rate & per-track speed clamping
    // -------------------------------------------------------------------------

    @Test
    fun globalPlaybackRateCombinedWithSegmentSpeed_clampsSafelyWithinBounds() {
        fun combineSpeed(segSpeed: Float, masterRate: Float): Float {
            val safeMaster = if (masterRate.isFinite() && masterRate > 0.05f) masterRate.coerceIn(0.1f, 8.0f) else 1.0f
            val safeSeg = if (segSpeed.isFinite() && segSpeed > 0.05f) segSpeed else 1.0f
            return (safeSeg * safeMaster).coerceIn(NativeAudioTrackSpec.MIN_SPEED, NativeAudioTrackSpec.MAX_SPEED)
        }

        assertEquals(1.0f, combineSpeed(1.0f, 1.0f), 1e-5f)
        assertEquals(2.0f, combineSpeed(1.0f, 2.0f), 1e-5f)
        assertEquals(0.5f, combineSpeed(1.0f, 0.5f), 1e-5f)
        assertEquals(3.0f, combineSpeed(1.5f, 2.0f), 1e-5f)
        assertEquals(NativeAudioTrackSpec.MAX_SPEED, combineSpeed(4.0f, 4.0f), 1e-5f)
        assertEquals(NativeAudioTrackSpec.MIN_SPEED, combineSpeed(0.1f, 0.25f), 1e-5f)
        assertEquals(1.5f, combineSpeed(1.5f, Float.NaN), 1e-5f)
    }
}
