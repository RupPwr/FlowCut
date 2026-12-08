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
    fun sanitizeTrackList_enforcesMaxFiveConcurrentTracks() {
        val sevenTracks = (1..7).map { idx ->
            NativeAudioTrackSpec(
                fd = idx + 20,
                timelineStartUs = 0L,
                timelineEndUs = 10_000_000L,
                volume = 0.8f
            )
        }
        val sanitized = NativeAudioTrackSpec.sanitizeTrackList(sevenTracks)
        assertEquals(NativeAudioTrackSpec.MAX_CONCURRENT_TRACKS, sanitized.size)
        assertEquals(21, sanitized.first().fd)
        assertEquals(25, sanitized.last().fd)
    }

    @Test
    fun nativeEngineBridgeAudioControls_areSafeJvmNoOpsWhenNativeLibAbsent() {
        val track = NativeAudioTrackSpec(fd = 5, timelineStartUs = 0L, timelineEndUs = 2_000_000L)
        assertFalse(NativeEngineBridge.configureAudioTracks(listOf(track)))
        assertFalse(NativeEngineBridge.play())
        NativeEngineBridge.seekTo(1_500_000L)
        NativeEngineBridge.setPlaybackRate(1.5f)
        assertEquals(0L, NativeEngineBridge.getMasterClockUs())
        NativeEngineBridge.pause()
        NativeEngineBridge.releaseAudio()
    }
}
