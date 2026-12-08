package com.flowcut.app.audio

import com.flowcut.app.core.model.Project
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MultiTrackAudioMixingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * Helper to write a valid 16-bit PCM WAV file for unit tests.
     */
    private fun createTestWav(
        sampleRate: Int = 48000,
        channels: Int = 2,
        durationSeconds: Float = 1.0f,
        frequencyHz: Double = 440.0
    ): File {
        val file = tempFolder.newFile("test_${sampleRate}_${channels}ch_${frequencyHz.toInt()}hz.wav")
        val numFrames = (sampleRate * durationSeconds).toInt()
        val dataSize = numFrames * channels * 2

        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        // RIFF header
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        // fmt chunk
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16) // Subchunk1Size
        buffer.putShort(1.toShort()) // PCM format
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * channels * 2) // ByteRate
        buffer.putShort((channels * 2).toShort()) // BlockAlign
        buffer.putShort(16.toShort()) // BitsPerSample
        // data chunk
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)

        for (i in 0 until numFrames) {
            val t = i.toDouble() / sampleRate.toDouble()
            val sampleVal = kotlin.math.sin(2.0 * Math.PI * frequencyHz * t) * 0.7
            val s16 = (sampleVal * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            for (c in 0 until channels) {
                buffer.putShort(s16)
            }
        }

        file.writeBytes(buffer.array())
        return file
    }

    @Test
    fun testWavFastParsingAndReading() {
        val wavFile = createTestWav(sampleRate = 48000, channels = 2, durationSeconds = 0.5f, frequencyHz = 440.0)
        val decoder = ClipAudioDecoder(wavFile.absolutePath)

        assertTrue("WAV decoder should be prepared", decoder.isPrepared)
        assertTrue("WAV decoder should have audio", decoder.hasAudio)

        val out = FloatArray(480 * 2) // 10ms block
        decoder.read(sourceFrame = 0L, count = 480, out = out, outOffset = 0, gain = 1.0f)

        var hasNonZero = false
        for (sample in out) {
            if (kotlin.math.abs(sample) > 0.01f) {
                hasNonZero = true
                break
            }
        }
        assertTrue("Output should contain decoded sine wave samples", hasNonZero)
    }

    @Test
    fun testWavResamplingFrom44100To48000() {
        val wavFile = createTestWav(sampleRate = 44100, channels = 1, durationSeconds = 0.5f, frequencyHz = 880.0)
        val decoder = ClipAudioDecoder(wavFile.absolutePath)

        assertTrue(decoder.isPrepared)
        assertTrue(decoder.hasAudio)

        val out = FloatArray(480 * 2)
        decoder.readResampled(sourceStartFrame = 0L, count = 480, speed = 1.5f, out = out, outOffset = 0, gain = 1.0f)

        var maxSample = 0f
        for (sample in out) {
            maxSample = maxOf(maxSample, kotlin.math.abs(sample))
        }
        assertTrue("Resampled audio should contain non-zero samples", maxSample > 0.05f)
    }

    @Test
    fun testEffectiveGainAndSoftLimit() {
        // Gain mapping tests
        assertEquals(0.0f, ClipAudioContributor.computeEffectiveGain(0.0f), 0.001f)
        assertEquals(0.25f, ClipAudioContributor.computeEffectiveGain(0.5f), 0.001f)
        assertEquals(1.0f, ClipAudioContributor.computeEffectiveGain(1.0f), 0.001f)
        assertEquals(4.0f, ClipAudioContributor.computeEffectiveGain(2.0f), 0.001f)

        // Soft limit tests
        assertEquals(0.0f, ClipAudioContributor.softLimit(0.0f), 0.001f)
        assertEquals(0.5f, ClipAudioContributor.softLimit(0.5f), 0.001f)
        assertEquals(-0.5f, ClipAudioContributor.softLimit(-0.5f), 0.001f)
        assertEquals(0.6f, ClipAudioContributor.softLimit(0.6f), 0.001f)

        val limitedHigh = ClipAudioContributor.softLimit(2.0f)
        assertTrue("Soft limited high sample should be < 1.0f", limitedHigh < 1.0f)
        assertTrue("Soft limited high sample should be > 0.6f", limitedHigh > 0.6f)

        val limitedNegative = ClipAudioContributor.softLimit(-2.0f)
        assertTrue("Soft limited negative sample should be > -1.0f", limitedNegative > -1.0f)
        assertTrue("Soft limited negative sample should be < -0.6f", limitedNegative < -0.6f)
    }

    @Test
    fun testMultiTrackOverlayMixingWithMainTrackMuted() {
        val wavFile = createTestWav(sampleRate = 48000, channels = 2, durationSeconds = 2.0f, frequencyHz = 500.0)

        val emptyProject = Project()
        val snapshot = TimelineSnapshot(
            version = 1L,
            project = emptyProject
        )
        val snapshotHolder = SnapshotHolder(snapshot)
        val contributor = ClipAudioContributor(snapshotHolder)

        // Create an audio overlay item
        val audioItem = OverlayItem(
            id = "test_audio_1",
            type = LayerType.AUDIO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 2_000_000L,
            mediaPath = wavFile.absolutePath,
            volume = 1.0f,
            fadeInUs = 100_000L,
            fadeOutUs = 100_000L,
            speed = 1.0f,
            sourceInUs = 0L
        )

        ClipAudioContributor.syncAudioOverlays(listOf(audioItem))

        // Ensure main track is MUTED
        ClipAudioContributor.isMainTrackMuted = true

        val out = FloatArray(480 * 2) // 10ms at frame 0 (time 0us)
        contributor.render(startFrame = 0L, frames = 480, out = out)

        // Even though main track is muted, the audio overlay must be rendered into out!
        var hasOverlayAudio = false
        for (sample in out) {
            if (kotlin.math.abs(sample) > 0.0001f) {
                hasOverlayAudio = true
                break
            }
        }
        assertTrue("Overlay audio MUST play even when isMainTrackMuted is true", hasOverlayAudio)

        // Check synchronous rendering for offline export
        val syncOut = FloatArray(480 * 2)
        contributor.renderSynchronous(startFrame = 0L, frames = 480, syncOut)

        var hasSyncAudio = false
        for (sample in syncOut) {
            if (kotlin.math.abs(sample) > 0.0001f) {
                hasSyncAudio = true
                break
            }
        }
        assertTrue("renderSynchronous MUST mix overlay audio for offline export", hasSyncAudio)

        // Clean up
        ClipAudioContributor.isMainTrackMuted = false
        ClipAudioContributor.syncAudioOverlays(emptyList())
        contributor.release()
    }

    @Test
    fun testFadeInGainEnvelopeAttenuation() {
        val wavFile = createTestWav(sampleRate = 48000, channels = 2, durationSeconds = 3.0f, frequencyHz = 400.0)

        val emptyProject = Project()
        val snapshot = TimelineSnapshot(
            version = 1L,
            project = emptyProject
        )
        val snapshotHolder = SnapshotHolder(snapshot)
        val contributor = ClipAudioContributor(snapshotHolder)

        val fadeInDurationUs = 1_000_000L // 1 second fade-in
        val audioItem = OverlayItem(
            id = "fade_test_audio",
            type = LayerType.AUDIO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L,
            mediaPath = wavFile.absolutePath,
            volume = 1.0f,
            fadeInUs = fadeInDurationUs,
            fadeOutUs = 0L,
            speed = 1.0f,
            sourceInUs = 0L
        )

        ClipAudioContributor.syncAudioOverlays(listOf(audioItem))

        // Block at t = 10ms (10,000us) -> fadeInGain is approx 10,000 / 1,000,000 = 0.01 (very quiet)
        val earlyOut = FloatArray(480 * 2)
        contributor.render(startFrame = 0L, frames = 480, out = earlyOut)
        var earlyMax = 0f
        for (s in earlyOut) earlyMax = maxOf(earlyMax, kotlin.math.abs(s))

        // Block at t = 1.5s (after fade-in completes) -> fadeInGain is 1.0f (full volume)
        val lateFrame = 48000L + 24000L // 1.5s
        val lateOut = FloatArray(480 * 2)
        contributor.render(startFrame = lateFrame, frames = 480, out = lateOut)
        var lateMax = 0f
        for (s in lateOut) lateMax = maxOf(lateMax, kotlin.math.abs(s))

        assertTrue("Early in fade-in envelope should be significantly quieter than full volume", earlyMax < lateMax * 0.1f)

        // Clean up
        ClipAudioContributor.syncAudioOverlays(emptyList())
        contributor.release()
    }

    @Test
    fun testFiveSimultaneousStreamsHeadroomAndSmoothLimiting() {
        // Single-stream headroom MUST be 1.0f (unity transparent)
        assertEquals(1.0f, ClipAudioContributor.computeMultiStreamHeadroomGain(0), 0.0001f)
        assertEquals(1.0f, ClipAudioContributor.computeMultiStreamHeadroomGain(1), 0.0001f)
        // Multi-stream equal-power headroom scales as 1/sqrt(N)
        assertEquals(1.0f / kotlin.math.sqrt(5.0f), ClipAudioContributor.computeMultiStreamHeadroomGain(5), 0.001f)

        // Create 5 distinct WAV sources: Main Clip + 4 PIP Video Audio streams at 100% volume
        val freqs = doubleArrayOf(220.0, 330.0, 440.0, 550.0, 660.0)
        val wavs = freqs.mapIndexed { idx, hz ->
            val file = tempFolder.newFile("mix5_${idx}.wav")
            val sr = 48000
            val ch = 2
            val numFrames = sr // 1.0s
            val dataSize = numFrames * ch * 2
            val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataSize)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(1.toShort())
            buf.putShort(ch.toShort())
            buf.putInt(sr)
            buf.putInt(sr * ch * 2)
            buf.putShort((ch * 2).toShort())
            buf.putShort(16.toShort())
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataSize)
            for (i in 0 until numFrames) {
                val t = i.toDouble() / sr.toDouble()
                val s = (kotlin.math.sin(2.0 * Math.PI * hz * t) * 0.85 * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                buf.putShort(s)
                buf.putShort(s)
            }
            file.writeBytes(buf.array())
            file
        }

        val mainClip = com.flowcut.app.core.model.Clip(
            id = "main_clip_1",
            path = wavs[0].absolutePath,
            durationMs = 1000L,
            width = 1280,
            height = 720,
            rotation = 0
        )
        val project = Project(clips = listOf(mainClip))
        val snapshotHolder = SnapshotHolder(TimelineSnapshot(version = 1L, project = project))
        val contributor = ClipAudioContributor(snapshotHolder)

        val pipOverlays = (1..4).map { idx ->
            OverlayItem(
                id = "pip_video_$idx",
                type = LayerType.VIDEO,
                laneIndex = idx,
                zIndex = idx,
                startUs = 0L,
                endUs = 1_000_000L,
                mediaPath = wavs[idx].absolutePath,
                volume = 1.0f,
                speed = 1.0f,
                sourceInUs = 0L
            )
        }
        ClipAudioContributor.isMainTrackMuted = false
        ClipAudioContributor.syncAudioOverlays(pipOverlays)
        contributor.onPlaybackStarting(0L)

        // Render 20 consecutive 10ms live blocks (200ms) across all 5 simultaneous streams
        val block = FloatArray(480 * 2)
        var overallPeak = 0f
        var nonZeroBlocks = 0
        for (b in 0 until 20) {
            block.fill(0f)
            contributor.render(startFrame = b * 480L, frames = 480, out = block)
            var blockPeak = 0f
            for (sample in block) {
                val a = kotlin.math.abs(sample)
                assertFalse("Mixed 5-stream output must never contain NaN", sample.isNaN())
                assertTrue("Smooth master bus dynamics must keep 5-stream peaks bounded < 1.0", a < 1.0f)
                if (a > blockPeak) blockPeak = a
            }
            if (blockPeak > 0.05f) nonZeroBlocks++
            if (blockPeak > overallPeak) overallPeak = blockPeak
        }
        assertEquals("All 20 blocks across 5 simultaneous streams should produce clean audio", 20, nonZeroBlocks)
        assertTrue("5-stream mix should have healthy audible output (> 0.25f)", overallPeak > 0.25f)

        // Verify synchronous export path also bounds 5-stream peaks cleanly
        val syncBlock = FloatArray(480 * 2)
        contributor.renderSynchronous(startFrame = 4800L, frames = 480, out = syncBlock)
        var syncPeak = 0f
        for (s in syncBlock) {
            val a = kotlin.math.abs(s)
            assertTrue("Offline synchronous 5-stream export must remain bounded < 1.0", a < 1.0f)
            if (a > syncPeak) syncPeak = a
        }
        assertTrue("Offline synchronous 5-stream export should produce audible audio", syncPeak > 0.2f)

        ClipAudioContributor.syncAudioOverlays(emptyList())
        contributor.release()
    }

    @Test
    fun testReadTrackedReportsActiveFramesAndEofAccurately() {
        val wavFile = createTestWav(sampleRate = 48000, channels = 2, durationSeconds = 0.25f, frequencyHz = 440.0)
        val decoder = ClipAudioDecoder(wavFile.absolutePath)
        val out = FloatArray(480 * 2)

        assertTrue("readTracked must return true when decoding active WAV frames", decoder.readTracked(0L, 480, out, 0, 1.0f))
        assertFalse("readTracked must return false past WAV EOF", decoder.readTracked(48000L, 480, out, 0, 1.0f))
        decoder.release()
    }

    @Test
    fun testScrubEndPrewarmAndAudioReadinessAcrossMainPlusFourPips() {
        val wavs = (0..4).map { idx ->
            createTestWav(
                sampleRate = 48000,
                channels = 2,
                durationSeconds = 1.0f,
                frequencyHz = 220.0 + idx * 110.0
            )
        }
        val mainClip = com.flowcut.app.core.model.Clip(
            id = "main_ready_0",
            path = wavs[0].absolutePath,
            durationMs = 1000L,
            width = 1280,
            height = 720,
            rotation = 0
        )
        val project = Project(clips = listOf(mainClip))
        val snapshotHolder = SnapshotHolder(TimelineSnapshot(version = 1L, project = project))
        val contributor = ClipAudioContributor(snapshotHolder)

        val pipOverlays = (1..4).map { idx ->
            OverlayItem(
                id = "pip_ready_$idx",
                type = LayerType.VIDEO,
                laneIndex = idx,
                zIndex = idx,
                startUs = 0L,
                endUs = 1_000_000L,
                mediaPath = wavs[idx].absolutePath,
                volume = 1.0f,
                speed = 1.0f,
                sourceInUs = 0L
            )
        }
        ClipAudioContributor.isMainTrackMuted = false
        ClipAudioContributor.syncAudioOverlays(pipOverlays)

        // Prewarm at 400ms after scrub-end (decoders open asynchronously on loaderPool)
        contributor.prewarmForScrubEnd(400_000L)
        val deadlineMs = System.currentTimeMillis() + 1_500L
        var becameReady = false
        while (System.currentTimeMillis() < deadlineMs) {
            if (contributor.isAudioReadyForPlayback(timelineUs = 400_000L, minBufferedMs = 80)) {
                becameReady = true
                break
            }
            Thread.sleep(10L)
        }
        assertTrue(
            "Main + 4 PIP WAV streams must become audio-ready after scrub-end prewarm",
            becameReady
        )

        // Subsequent immediate check at the same position must remain ready (0ms)
        assertTrue(
            "Already-prewarmed Main + 4 PIP streams must report ready immediately",
            contributor.isAudioReadyForPlayback(timelineUs = 400_000L, minBufferedMs = 80)
        )

        // Verify ClipAudioDecoder readiness check directly
        val directDec = ClipAudioDecoder(wavs[0].absolutePath)
        assertTrue(directDec.isReadyForPlaybackAt(targetFrame = 19200L, minBufferedFrames = 2400))
        directDec.release()

        ClipAudioContributor.syncAudioOverlays(emptyList())
        contributor.release()
    }

    @Test
    fun testNineSimultaneousStreamsMaxLoadMixingAndReadiness() {
        // Max load: Main Clip + 4 PIP Videos + 4 Parallel Audio Tracks = 9 simultaneous streams
        assertEquals(1.0f / kotlin.math.sqrt(9.0f), ClipAudioContributor.computeMultiStreamHeadroomGain(9), 0.001f)

        val wavs = (0..8).map { idx ->
            createTestWav(
                sampleRate = 48000,
                channels = 2,
                durationSeconds = 1.0f,
                frequencyHz = 180.0 + idx * 90.0
            )
        }
        val mainClip = com.flowcut.app.core.model.Clip(
            id = "main_max_0",
            path = wavs[0].absolutePath,
            durationMs = 1000L,
            width = 1280,
            height = 720,
            rotation = 0
        )
        val project = Project(clips = listOf(mainClip))
        val snapshotHolder = SnapshotHolder(TimelineSnapshot(version = 1L, project = project))
        val contributor = ClipAudioContributor(snapshotHolder)

        val overlays = mutableListOf<OverlayItem>()
        for (p in 1..4) {
            overlays.add(
                OverlayItem(
                    id = "max_pip_$p",
                    type = LayerType.VIDEO,
                    laneIndex = p - 1,
                    zIndex = p,
                    startUs = 0L,
                    endUs = 1_000_000L,
                    mediaPath = wavs[p].absolutePath,
                    volume = 1.0f,
                    speed = 1.0f,
                    sourceInUs = 0L
                )
            )
        }
        for (a in 5..8) {
            overlays.add(
                OverlayItem(
                    id = "max_audio_${a - 4}",
                    type = LayerType.AUDIO,
                    laneIndex = a - 5,
                    zIndex = a,
                    startUs = 0L,
                    endUs = 1_000_000L,
                    mediaPath = wavs[a].absolutePath,
                    volume = 0.85f,
                    speed = 1.0f,
                    sourceInUs = 0L,
                    // Include one fade-in track so both fast-path and envelope-path execute in the same block
                    fadeInUs = if (a == 8) 100_000L else 0L
                )
            )
        }

        ClipAudioContributor.isMainTrackMuted = false
        ClipAudioContributor.syncAudioOverlays(overlays)
        assertTrue("syncAudioOverlays must never leak idle decoders into sharedOverlayDecoders", ClipAudioContributor.sharedOverlayDecoders.isEmpty())

        // Prewarm all 9 streams in parallel and verify readiness
        contributor.prewarmForScrubEnd(250_000L)
        val deadlineMs = System.currentTimeMillis() + 2_000L
        var ready = false
        while (System.currentTimeMillis() < deadlineMs) {
            if (contributor.isAudioReadyForPlayback(timelineUs = 250_000L, minBufferedMs = 80)) {
                ready = true
                break
            }
            Thread.sleep(10L)
        }
        assertTrue("All 9 simultaneous streams (Main + 4 PIP + 4 Audio) must become ready after prewarm", ready)

        // Render 25 consecutive 10ms live blocks (covering both steady-state fast path and boundary/fade blocks)
        val block = FloatArray(480 * 2)
        var nonZeroBlocks = 0
        var maxPeak = 0f
        for (b in 0 until 25) {
            block.fill(0f)
            contributor.render(startFrame = b * 480L, frames = 480, out = block)
            var blockPeak = 0f
            for (s in block) {
                val a = kotlin.math.abs(s)
                assertFalse("9-stream mix must never produce NaN", s.isNaN())
                assertTrue("9-stream master bus dynamics must keep peaks strictly < 1.0", a < 1.0f)
                if (a > blockPeak) blockPeak = a
            }
            if (blockPeak > 0.05f) nonZeroBlocks++
            if (blockPeak > maxPeak) maxPeak = blockPeak
        }
        assertEquals("All 25 live blocks across 9 simultaneous streams must output clean audio", 25, nonZeroBlocks)
        assertTrue("9-stream live mix must produce healthy audible output", maxPeak > 0.2f)

        // Verify offline synchronous export path also mixes all 9 streams cleanly
        val syncOut = FloatArray(480 * 2)
        contributor.renderSynchronous(startFrame = 12000L, frames = 480, out = syncOut)
        var syncPeak = 0f
        for (s in syncOut) {
            val a = kotlin.math.abs(s)
            assertFalse("9-stream export must never produce NaN", s.isNaN())
            assertTrue("9-stream export must keep peaks strictly < 1.0", a < 1.0f)
            if (a > syncPeak) syncPeak = a
        }
        assertTrue("9-stream export must produce audible output", syncPeak > 0.2f)

        ClipAudioContributor.syncAudioOverlays(emptyList())
        contributor.release()
    }
}

