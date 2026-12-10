package com.flowcut.app.engine.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeAudioTrackSpecTest {

    @Test
    fun trackValidation_filtersInvalidFdsAndWindows_andClampsVolumeAndSourceOffset() {
        val invalidFd = NativeAudioTrackSpec(fd = -1, timelineStartUs = 0L, timelineEndUs = 5_000_000L)
        val invertedWindow = NativeAudioTrackSpec(fd = 10, timelineStartUs = 5_000_000L, timelineEndUs = 5_000_000L)
        val negativeStart = NativeAudioTrackSpec(fd = 11, timelineStartUs = -100L, timelineEndUs = 2_000_000L)
        val loudTrack = NativeAudioTrackSpec(
            fd = 12,
            timelineStartUs = 1_000_000L,
            timelineEndUs = 4_000_000L,
            sourceInUs = -500L,
            volume = 5.0f,
            muted = false
        )
        val nanVolumeTrack = NativeAudioTrackSpec(
            fd = 13,
            timelineStartUs = 0L,
            timelineEndUs = 3_000_000L,
            volume = Float.NaN,
            muted = true
        )

        assertFalse(invalidFd.isValid)
        assertFalse(invertedWindow.isValid)
        assertFalse(negativeStart.isValid)
        assertTrue(loudTrack.isValid)

        val sanitized = NativeAudioTrackSpec.sanitizeTrackList(
            listOf(invalidFd, invertedWindow, negativeStart, loudTrack, nanVolumeTrack)
        )
        assertEquals(2, sanitized.size)
        assertEquals(12, sanitized[0].fd)
        assertEquals(0L, sanitized[0].sourceInUs)
        assertEquals(NativeAudioTrackSpec.MAX_VOLUME, sanitized[0].volume, 0.0001f)
        assertEquals(13, sanitized[1].fd)
        assertEquals(1.0f, sanitized[1].volume, 0.0001f)
        assertTrue(sanitized[1].muted)
    }

    @Test
    fun sanitizeTrackList_supportsUnlimitedSimultaneousTracksAndClampsFadesAndSpeed() {
        val twelveTracks = (1..12).map { idx ->
            NativeAudioTrackSpec(
                fd = idx + 20,
                timelineStartUs = 0L,
                timelineEndUs = 10_000_000L,
                volume = 0.8f,
                fadeInUs = if (idx == 1) -500L else 250_000L,
                fadeOutUs = if (idx == 2) -100L else 500_000L,
                speed = when (idx) {
                    1 -> Float.NaN
                    2 -> 0.05f
                    3 -> 15.0f
                    4 -> 9.0f
                    else -> 1.25f
                },
                trackKind = if (idx <= 2) NativeAudioTrackSpec.TRACK_KIND_MAIN
                else if (idx <= 5) NativeAudioTrackSpec.TRACK_KIND_PIP
                else NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY
            )
        }
        val sanitized = NativeAudioTrackSpec.sanitizeTrackList(twelveTracks)
        assertEquals(12, sanitized.size)
        assertEquals(21, sanitized.first().fd)
        assertEquals(32, sanitized.last().fd)
        assertEquals(0L, sanitized[0].fadeInUs)
        assertEquals(1.0f, sanitized[0].speed, 1e-4f)
        assertEquals(0L, sanitized[1].fadeOutUs)
        assertEquals(NativeAudioTrackSpec.MIN_SPEED, sanitized[1].speed, 1e-4f)
        assertEquals(NativeAudioTrackSpec.MAX_SPEED, sanitized[2].speed, 1e-4f)
        assertEquals(9.0f, sanitized[3].speed, 1e-4f)
        assertEquals(NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY, sanitized.last().trackKind)
    }

    @Test
    fun computeEnvelopeGain_handlesFadeInFadeOutOverlapMuteAndVolumeClamp() {
        // Linear fade-in ramp over 1.0s
        assertEquals(0.0f, NativeAudioTrackSpec.computeEnvelopeGain(0L, 4_000_000L, 1_000_000L, 1_000_000L, 1.0f, false), 1e-4f)
        assertEquals(0.5f, NativeAudioTrackSpec.computeEnvelopeGain(500_000L, 4_000_000L, 1_000_000L, 1_000_000L, 1.0f, false), 1e-4f)
        // Quadratic perceptual attenuation at 0.5 slider -> 0.25x gain
        assertEquals(0.25f, NativeAudioTrackSpec.computeEnvelopeGain(2_000_000L, 4_000_000L, 1_000_000L, 1_000_000L, 0.5f, false), 1e-4f)
        // Unity plateau with 1.5 slider -> 1.0 + (1.5 - 1.0)*3.0 = 2.5x perceptual boost
        assertEquals(2.5f, NativeAudioTrackSpec.computeEnvelopeGain(2_000_000L, 4_000_000L, 1_000_000L, 1_000_000L, 1.5f, false), 1e-4f)
        // Linear fade-out ramp
        assertEquals(0.5f, NativeAudioTrackSpec.computeEnvelopeGain(3_500_000L, 4_000_000L, 1_000_000L, 1_000_000L, 1.0f, false), 1e-4f)
        assertEquals(0.0f, NativeAudioTrackSpec.computeEnvelopeGain(4_000_000L, 4_000_000L, 1_000_000L, 1_000_000L, 1.0f, false), 1e-4f)
        // Overlapping fades (fadeIn + fadeOut > duration) scale proportionally to meet at midpoint
        assertEquals(1.0f, NativeAudioTrackSpec.computeEnvelopeGain(500_000L, 1_000_000L, 800_000L, 800_000L, 1.0f, false), 1e-3f)
        assertEquals(0.5f, NativeAudioTrackSpec.computeEnvelopeGain(250_000L, 1_000_000L, 800_000L, 800_000L, 1.0f, false), 1e-3f)
        // Muted track always returns 0
        assertEquals(0.0f, NativeAudioTrackSpec.computeEnvelopeGain(2_000_000L, 4_000_000L, 0L, 0L, 1.0f, true), 1e-4f)
        // Excess volume clamps to MAX_VOLUME (2.0) -> MAX_PERCEPTUAL_GAIN (4.0x)
        assertEquals(NativeAudioTrackSpec.MAX_PERCEPTUAL_GAIN, NativeAudioTrackSpec.computeEnvelopeGain(2_000_000L, 4_000_000L, 0L, 0L, 9.0f, false), 1e-4f)
    }

    @Test
    fun nativeEngineBridgeAudioControls_areSafeJvmNoOpsWhenNativeLibAbsent() {
        val track = NativeAudioTrackSpec(
            fd = 5,
            timelineStartUs = 0L,
            timelineEndUs = 2_000_000L,
            fadeInUs = 200_000L,
            fadeOutUs = 200_000L,
            speed = 1.5f,
            trackKind = NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY
        )
        assertFalse(NativeEngineBridge.configureAudioTracks(listOf(track)))
        assertFalse(NativeEngineBridge.play())
        NativeEngineBridge.seekTo(1_500_000L)
        NativeEngineBridge.setScrubbing(true)
        NativeEngineBridge.setScrubbing(false)
        NativeEngineBridge.setPlaybackRate(1.5f)
        assertEquals(0L, NativeEngineBridge.getMasterClockUs())
        assertEquals(null, NativeEngineBridge.extractWaveformPeaks(fd = 5, length = 4096L, targetSamples = 64))
        assertEquals(null, NativeEngineBridge.extractWaveformPeaksFromPath("/tmp/audio.aac", targetSamples = 64))
        NativeEngineBridge.pause()
        NativeEngineBridge.releaseAudio()
    }
}
