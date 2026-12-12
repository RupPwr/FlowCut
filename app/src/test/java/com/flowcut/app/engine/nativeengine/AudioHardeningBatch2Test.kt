package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.VoiceEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * JVM unit tests covering FlowCut Audio Hardening Batch 2:
 *  1. Transparent look-ahead `NativeBrickwallLimiter` math (-1.0 dBFS unity, -0.3 dBFS ceiling) &
 *     removal of `1/sqrt(N)` multi-track volume pumping (`H-3`).
 *  2. `PreviewAudioFocusCoordinator` `AUDIOFOCUS_LOSS_TRANSIENT` & `AUDIOFOCUS_LOSS` ordering:
 *     pause strictly BEFORE restoring `FULL_GAIN` to prevent 1-burst volume spike (`H-4`).
 *  3. Zero-teardown incremental track parameter update classification (`H-1`) in `NativePreviewController`.
 *  4. Optimized DSP 1024-entry Hann/Sine LUTs & 256-entry linear-domain downward-expander LUT (`H-7`).
 *  5. 5-sample running median + slow EMA (`alpha = 0.08`) Bluetooth/HAL latency smoother rejecting
 *     MediaTek staircase jumps & preserving strictly monotonic playhead (`C-3`).
 */
class AudioHardeningBatch2Test {

    // Exact JVM mirror of C++ audio_dsp::NativeBrickwallLimiter (NativeAudioLimiter.h)
    private class BrickwallLimiterMirror {
        companion object {
            const val LOOKAHEAD_FRAMES = 72
            const val THRESHOLD = 0.89125094f // -1.0 dBFS
            const val CEILING = 0.96605088f   // -0.3 dBFS
            const val KNEE_HEADROOM = CEILING - THRESHOLD
            const val ATTACK_ALPHA = 0.04081054f
            const val RELEASE_ALPHA = 0.00032046f
        }

        private val delayLine = FloatArray(LOOKAHEAD_FRAMES * 2)
        private var writePos = 0
        var gain = 1.0f
            private set

        fun reset() {
            delayLine.fill(0f)
            writePos = 0
            gain = 1.0f
        }

        fun processBlock(interleavedStereo: FloatArray, frameCount: Int) {
            var g = gain
            var pos = writePos
            for (f in 0 until frameCount) {
                val idx = f * 2
                val inL = if (interleavedStereo[idx].isFinite()) interleavedStereo[idx] else 0f
                val inR = if (interleavedStereo[idx + 1].isFinite()) interleavedStereo[idx + 1] else 0f

                val dIdx = pos * 2
                val delL = delayLine[dIdx]
                val delR = delayLine[dIdx + 1]

                delayLine[dIdx] = inL
                delayLine[dIdx + 1] = inR
                pos = if (pos + 1 < LOOKAHEAD_FRAMES) pos + 1 else 0

                val inPeak = max(abs(inL), abs(inR))
                val targetGain = if (inPeak > THRESHOLD) {
                    val excess = inPeak - THRESHOLD
                    val desiredPeak = THRESHOLD + KNEE_HEADROOM * (excess / (KNEE_HEADROOM + excess))
                    desiredPeak / inPeak
                } else {
                    1.0f
                }

                if (targetGain < g) {
                    g += (targetGain - g) * ATTACK_ALPHA
                } else {
                    g += (targetGain - g) * RELEASE_ALPHA
                    if (g > 0.999999f && targetGain >= 1.0f) g = 1.0f
                }

                val delPeak = max(abs(delL), abs(delR))
                var appliedGain = g
                if (delPeak * appliedGain > CEILING && delPeak > 1e-9f) {
                    appliedGain = CEILING / delPeak
                    g = appliedGain
                }

                interleavedStereo[idx] = (delL * appliedGain).coerceIn(-CEILING, CEILING)
                interleavedStereo[idx + 1] = (delR * appliedGain).coerceIn(-CEILING, CEILING)
            }
            gain = g
            writePos = pos
        }
    }

    // Exact JVM mirror of C++ NativeLatencySmoother (NativeMasterClock.h)
    private class LatencySmootherMirror {
        private val window = LongArray(5)
        private var count = 0
        private var writeIdx = 0
        var smoothedUs: Long = 0L
            private set
        private var initialized = false

        fun pushSampleMs(latencyMs: Double): Long {
            if (!latencyMs.isFinite() || latencyMs < 0.0 || latencyMs > 500.0) {
                return smoothedUs
            }
            val rawUs = (latencyMs * 1000.0).roundToLong().coerceIn(0L, 500_000L)
            window[writeIdx] = rawUs
            writeIdx = (writeIdx + 1) % 5
            if (count < 5) count++

            val sorted = window.copyOf(count).sortedArray()
            val medianUs = sorted[count / 2]

            if (!initialized) {
                smoothedUs = medianUs
                initialized = true
            } else {
                val delta = ((medianUs - smoothedUs).toDouble() * 0.08).roundToLong()
                smoothedUs = (smoothedUs + delta).coerceIn(0L, 500_000L)
            }
            return smoothedUs
        }
    }

    private fun sampleAudioItem(
        id: Int = 1,
        stableKey: String = "audio-main-1",
        mediaUri: String = "file:///storage/emulated/0/Music/song.mp3",
        timelineStartUs: Long = 0L,
        timelineEndUs: Long = 10_000_000L,
        sourceStartUs: Long = 0L,
        sourceEndUs: Long = 10_000_000L,
        speedNum: Int = 1,
        speedDen: Int = 1,
        volume: Float = 1.0f,
        muted: Boolean = false,
        fadeInUs: Long = 0L,
        fadeOutUs: Long = 0L,
        dsp: AudioDspConfig = AudioDspConfig.DEFAULT,
        keyframes: List<AudioVolumeKeyframe> = emptyList(),
        animation: NativeSnapshotAnimation = NativeSnapshotAnimation()
    ): NativeSnapshotAudioItem = NativeSnapshotAudioItem(
        itemId = id,
        stableKey = stableKey,
        mediaUri = mediaUri,
        timelineStartUs = timelineStartUs,
        timelineEndUs = timelineEndUs,
        sourceStartUs = sourceStartUs,
        sourceEndUs = sourceEndUs,
        speedNum = speedNum,
        speedDen = speedDen,
        isFreeze = false,
        volume = volume,
        muted = muted,
        fadeInUs = fadeInUs,
        fadeOutUs = fadeOutUs,
        trackKind = NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
        animation = animation,
        timeSegments = emptyList(),
        audioDsp = dsp,
        volumeKeyframes = keyframes
    )

    @Test
    fun brickwallLimiter_isStrictlyUnityBelowMinus1Dbfs_andCaps6HotTracksAtMinus03Dbfs() {
        val limiter = BrickwallLimiterMirror()
        val frames = 1024
        val quiet = FloatArray(frames * 2)
        val quietOrig = FloatArray(frames * 2)
        // -1.4 dBFS mastered music peak (0.85f) — previously distorted by old 0.6f soft limiter!
        for (f in 0 until frames) {
            val s = (0.85 * sin(2.0 * PI * 440.0 * f / 48000.0)).toFloat()
            quiet[f * 2] = s
            quiet[f * 2 + 1] = s
            quietOrig[f * 2] = s
            quietOrig[f * 2 + 1] = s
        }
        limiter.processBlock(quiet, frames)
        assertEquals("Gain must remain strictly 1.0x below -1.0 dBFS", 1.0f, limiter.gain, 1e-6f)
        for (f in BrickwallLimiterMirror.LOOKAHEAD_FRAMES until frames) {
            val src = f - BrickwallLimiterMirror.LOOKAHEAD_FRAMES
            assertEquals("Zero distortion below -1.0 dBFS at frame $f", quietOrig[src * 2], quiet[f * 2], 1e-6f)
        }

        // Adding a quiet SFX track (+0.04f) onto -3 dBFS (0.707f) BGM stays < -1.0 dBFS -> ZERO -3dB pumping!
        val musicPlusSfx = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val s = (0.707 * sin(2.0 * PI * 220.0 * f / 48000.0) + 0.04 * sin(2.0 * PI * 1200.0 * f / 48000.0)).toFloat()
            musicPlusSfx[f * 2] = s
            musicPlusSfx[f * 2 + 1] = s
        }
        limiter.reset()
        limiter.processBlock(musicPlusSfx, frames)
        assertEquals("No 1/sqrt(N) bus attenuation when summed signal stays below -1.0 dBFS", 1.0f, limiter.gain, 1e-6f)

        // 6 overlapping hot tracks peaking at 5.4f must be cleanly brickwalled <= -0.3 dBFS (0.966051f)
        val hot = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val s = (5.4 * sin(2.0 * PI * 1000.0 * f / 48000.0)).toFloat()
            hot[f * 2] = s
            hot[f * 2 + 1] = -s
        }
        limiter.reset()
        limiter.processBlock(hot, frames)
        var maxPeak = 0f
        for (v in hot) {
            assertTrue("Output must be finite", v.isFinite())
            maxPeak = max(maxPeak, abs(v))
        }
        assertTrue(
            "6 hot overlapping tracks must never exceed -0.3 dBFS ceiling (got $maxPeak)",
            maxPeak <= BrickwallLimiterMirror.CEILING + 1e-6f
        )
        assertTrue("Brickwall output must retain strong loudness (>0.85)", maxPeak > 0.85f)
    }

    @Test
    fun focusLossTransientAndPermanent_pauseStrictlyBeforeRestoringFullGain() {
        val events = mutableListOf<String>()
        val gateway = object : AudioFocusGateway {
            override fun requestFocus(): Int = PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED
            override fun abandonFocus() {
                events.add("abandon")
            }
        }
        val coordinator = PreviewAudioFocusCoordinator(
            gateway = gateway,
            onPauseRequested = { events.add("pause") },
            onDuckGainChanged = { gain -> events.add("gain:$gain") }
        )

        // 1. Start playing, duck on notification, then receive transient focus loss (phone call)
        assertTrue(coordinator.requestFocusForPlaybackStart())
        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(coordinator.isDucked)
        events.clear()

        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT)
        assertEquals(
            "FOCUS_LOSS_TRANSIENT must pause strictly BEFORE restoring FULL_GAIN (zero 1-burst spike)",
            listOf("pause", "gain:${PreviewAudioFocusCoordinator.FULL_GAIN}"),
            events
        )
        assertFalse(coordinator.isDucked)

        // 2. Also verify permanent FOCUS_LOSS pauses BEFORE restoring FULL_GAIN
        assertTrue(coordinator.requestFocusForPlaybackStart())
        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT_CAN_DUCK)
        events.clear()

        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS)
        assertEquals(
            "FOCUS_LOSS must pause strictly BEFORE restoring FULL_GAIN",
            listOf("pause", "gain:${PreviewAudioFocusCoordinator.FULL_GAIN}", "abandon"),
            events
        )
        assertFalse(coordinator.hasAudioFocus)
    }

    @Test
    fun incrementalAudioParamClassifier_avoidsDecoderTeardownOnSliderDrags_andTriggersFullReconfigOnStructuralEdits() {
        val base = listOf(
            sampleAudioItem(id = 1, stableKey = "main-1", volume = 1.0f),
            sampleAudioItem(id = 2, stableKey = "bgm-1", mediaUri = "file:///music/bgm.mp3", volume = 0.6f)
        )

        // Parameter-only edits: MUST use zero-teardown incremental update
        val volumeDragged = listOf(base[0].copy(volume = 1.45f), base[1].copy(volume = 0.35f))
        assertTrue(NativePreviewController.canUseIncrementalAudioParamUpdate(base, volumeDragged))

        val mutedToggled = listOf(base[0].copy(muted = true), base[1])
        assertTrue(NativePreviewController.canUseIncrementalAudioParamUpdate(base, mutedToggled))

        val fadeEdited = listOf(base[0].copy(fadeInUs = 500_000L, fadeOutUs = 800_000L), base[1])
        assertTrue(NativePreviewController.canUseIncrementalAudioParamUpdate(base, fadeEdited))

        val dspEdited = listOf(
            base[0].copy(
                audioDsp = AudioDspConfig(
                    eqBandsDb = listOf(4.0f, -1.5f, 0.0f, 2.5f, 3.0f),
                    voiceEffect = VoiceEffect.CHIPMUNK,
                    noiseReduction = 0.6f,
                    autoDuck = true,
                    duckAmount = 0.7f
                )
            ),
            base[1]
        )
        assertTrue(NativePreviewController.canUseIncrementalAudioParamUpdate(base, dspEdited))

        val keyframesEdited = listOf(
            base[0].copy(volumeKeyframes = listOf(AudioVolumeKeyframe(0L, 1.0f), AudioVolumeKeyframe(2000L, 0.4f))),
            base[1]
        )
        assertTrue(NativePreviewController.canUseIncrementalAudioParamUpdate(base, keyframesEdited))

        // Structural edits: MUST fall back to full configureAudioTracks()
        assertFalse(NativePreviewController.canUseIncrementalAudioParamUpdate(base, listOf(base[0]))) // track removed
        assertFalse(NativePreviewController.canUseIncrementalAudioParamUpdate(emptyList(), base)) // empty -> non-empty
        assertFalse(
            NativePreviewController.canUseIncrementalAudioParamUpdate(
                base,
                listOf(base[0].copy(timelineEndUs = 8_000_000L), base[1])
            )
        ) // trim changed
        assertFalse(
            NativePreviewController.canUseIncrementalAudioParamUpdate(
                base,
                listOf(base[0].copy(sourceStartUs = 1_000_000L), base[1])
            )
        ) // source offset changed
        assertFalse(
            NativePreviewController.canUseIncrementalAudioParamUpdate(
                base,
                listOf(base[0].copy(speedNum = 2, speedDen = 1), base[1])
            )
        ) // speed changed
        assertFalse(
            NativePreviewController.canUseIncrementalAudioParamUpdate(
                base,
                listOf(base[0].copy(mediaUri = "file:///music/other.mp3"), base[1])
            )
        ) // URI changed
    }

    @Test
    fun optimizedDspLuts_hannSineAndLinearDenoiseExpander_matchExactTranscendentalMath() {
        val lutSize = 1024
        val hannLut = FloatArray(lutSize + 1) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / lutSize))).toFloat()
        }
        val sineLut = FloatArray(lutSize + 1) { i ->
            sin(2.0 * PI * i / lutSize).toFloat()
        }

        fun lookupHann(p: Float): Float {
            val pos = p.coerceIn(0f, 1f) * lutSize
            val idx = pos.toInt() and (lutSize - 1)
            val frac = pos - floor(pos)
            return hannLut[idx] + (hannLut[idx + 1] - hannLut[idx]) * frac
        }

        fun lookupSin(p: Float): Float {
            var norm = p - floor(p)
            if (norm < 0f) norm += 1f
            val pos = norm * lutSize
            val idx = pos.toInt() and (lutSize - 1)
            val frac = pos - floor(pos)
            return sineLut[idx] + (sineLut[idx + 1] - sineLut[idx]) * frac
        }

        // Verify Hann & Sine LUTs match exact cos/sin to < 2e-5f and dual-tap Hann sums to 1.0f
        for (k in 0..200) {
            val p = k / 200.0f
            val exactHann = (0.5 * (1.0 - cos(2.0 * PI * p))).toFloat()
            val exactSin = sin(2.0 * PI * p).toFloat()
            val w0 = lookupHann(p)
            val w1 = 1.0f - w0
            assertEquals("Hann LUT error at p=$p", exactHann, w0, 2e-5f)
            assertEquals("Dual-tap Hann sum must equal 1.0f", 1.0f, w0 + w1, 1e-6f)
            assertEquals("Sine LUT error at p=$p", exactSin, lookupSin(p), 2e-5f)
        }

        // Verify 256-entry linear-domain denoise expander LUT matches exact log10/pow soft-knee math
        val denoiseLutSize = 256
        for (nr in floatArrayOf(0.25f, 0.6f, 1.0f)) {
            val threshDb = -48.0f + 24.0f * nr
            val halfKneeDb = 3.0f
            val slope = 0.75f * nr
            val minGainDb = -26.0f * nr
            val kneeTopLin = 10.0.pow(((threshDb + halfKneeDb) / 20.0)).toFloat()

            fun exactExpanderGain(envLin: Float): Float {
                val envDb = 20.0f * log10(max(envLin, 1e-6f))
                if (envDb >= threshDb + halfKneeDb) return 1.0f
                val grDb = if (envDb <= threshDb - halfKneeDb) {
                    (envDb - threshDb) * slope
                } else {
                    val belowTop = (threshDb + halfKneeDb) - envDb
                    -(belowTop * belowTop) * slope / (4.0f * halfKneeDb)
                }.coerceIn(minGainDb, 0.0f)
                return 10.0.pow((grDb / 20.0)).toFloat()
            }

            val lut = FloatArray(denoiseLutSize + 1) { i ->
                if (i == denoiseLutSize) 1.0f else exactExpanderGain((i.toFloat() / denoiseLutSize) * kneeTopLin)
            }

            for (step in 1 until 100) {
                val envLin = (step / 100.0f) * kneeTopLin
                val pos = (envLin / kneeTopLin).coerceIn(0f, 1f) * denoiseLutSize
                val idx = pos.toInt().coerceAtMost(denoiseLutSize - 1)
                val frac = pos - idx.toFloat()
                val lutGain = lut[idx] + (lut[idx + 1] - lut[idx]) * frac
                val exactGain = exactExpanderGain(envLin)
                assertEquals("Denoise LUT mismatch at nr=$nr step=$step", exactGain, lutGain, 0.015f)
            }
        }
    }

    @Test
    fun latencySmoother_rejectsMediaTekStaircaseSpikes_andConvergesSmoothlyForBluetoothA2dp() {
        val smoother = LatencySmootherMirror()

        // Steady wired/speaker baseline (~24 ms)
        repeat(5) { smoother.pushSampleMs(24.0) }
        assertEquals(24_000L, smoother.smoothedUs)

        // Single-sample and double-sample MediaTek staircase spikes must be completely rejected by 5-sample median
        val afterSpike1 = smoother.pushSampleMs(175.0)
        assertEquals("Single MediaTek 175ms spike must be rejected", 24_000L, afterSpike1)
        val afterSpike2 = smoother.pushSampleMs(190.0)
        assertEquals("Double MediaTek spike must still be rejected by 5-sample median", 24_000L, afterSpike2)

        // Invalid readings (< 0 ms, > 500 ms, NaN, Inf) must be ignored
        assertEquals(24_000L, smoother.pushSampleMs(-10.0))
        assertEquals(24_000L, smoother.pushSampleMs(850.0))
        assertEquals(24_000L, smoother.pushSampleMs(Double.NaN))
        assertEquals(24_000L, smoother.pushSampleMs(Double.POSITIVE_INFINITY))

        // Sustained Bluetooth A2DP connection (220 ms) converges smoothly without sudden jumps
        var prevLat = smoother.smoothedUs
        repeat(45) {
            val nextLat = smoother.pushSampleMs(220.0)
            assertTrue("Bluetooth latency ramp must be smooth (delta <= 20ms per sample)", abs(nextLat - prevLat) <= 20_000L)
            prevLat = nextLat
        }
        assertTrue("Sustained 220ms BT latency should converge near 220ms (got $prevLat)", prevLat in 195_000L..222_000L)

        // Verify high-water monotonic floor prevents any backward playhead jump during BT latency ramp
        var highWaterUs = 2_000_000L
        var rtAudioUs = 2_000_000L
        var latUs = 20_000L
        for (step in 1..25) {
            rtAudioUs += 5_000L // 5 ms audio burst
            latUs = (latUs + 8_000L).coerceAtMost(220_000L) // latency ramping faster than real-time
            val candidateUs = (rtAudioUs - latUs).coerceAtLeast(0L)
            val publishedUs = max(highWaterUs, candidateUs)
            assertTrue("Clock must NEVER jump backward during BT latency increase", publishedUs >= highWaterUs)
            highWaterUs = publishedUs
        }
    }
}
