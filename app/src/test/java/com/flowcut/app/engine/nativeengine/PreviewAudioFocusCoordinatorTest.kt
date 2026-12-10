package com.flowcut.app.engine.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying OS AudioFocus & `ACTION_AUDIO_BECOMING_NOISY` resilience:
 * - Play request rejected if focus denied
 * - `AUDIOFOCUS_LOSS` / `AUDIOFOCUS_LOSS_TRANSIENT` / `ACTION_AUDIO_BECOMING_NOISY` pause cleanly
 * - `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` ducks Oboe gain (`0.25f`) and `AUDIOFOCUS_GAIN` restores `1.0f`
 * - Focus is abandoned cleanly on pause/stop
 */
class PreviewAudioFocusCoordinatorTest {

    private class FakeAudioFocusGateway(
        var nextRequestResult: Int = PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED
    ) : AudioFocusGateway {
        var requestCalls: Int = 0
        var abandonCalls: Int = 0

        override fun requestFocus(): Int {
            requestCalls++
            return nextRequestResult
        }

        override fun abandonFocus() {
            abandonCalls++
        }
    }

    @Test
    fun focusDenied_keepsPlaybackPausedWithoutSettingAudioFocus() {
        val gateway = FakeAudioFocusGateway(PreviewAudioFocusCoordinator.FOCUS_REQUEST_FAILED)
        var pausedCalls = 0
        val gains = mutableListOf<Float>()
        val coordinator = PreviewAudioFocusCoordinator(
            gateway = gateway,
            onPauseRequested = { pausedCalls++ },
            onDuckGainChanged = { gains.add(it) }
        )

        assertFalse(coordinator.requestFocusForPlaybackStart())
        assertFalse(coordinator.hasAudioFocus)
        assertEquals(1, gateway.requestCalls)
        assertEquals(0, pausedCalls)

        // Subsequent pause does not spuriously abandon focus we never owned.
        coordinator.abandonFocusOnPauseOrStop()
        assertEquals(0, gateway.abandonCalls)
    }

    @Test
    fun audioFocusLoss_transientLoss_andBecomingNoisy_pauseAndAbandonCleanly() {
        val gateway = FakeAudioFocusGateway(PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED)
        var pausedCalls = 0
        val coordinator = PreviewAudioFocusCoordinator(
            gateway = gateway,
            onPauseRequested = { pausedCalls++ },
            onDuckGainChanged = {}
        )

        // 1. Grant focus and lose it permanently (e.g. another media app takes over)
        assertTrue(coordinator.requestFocusForPlaybackStart())
        assertTrue(coordinator.hasAudioFocus)
        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS)
        assertFalse(coordinator.hasAudioFocus)
        assertEquals(1, gateway.abandonCalls)
        assertEquals(1, pausedCalls)

        // 2. Grant again, then handle transient focus loss (e.g. phone call) and pause/abandon
        assertTrue(coordinator.requestFocusForPlaybackStart())
        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT)
        assertEquals(2, pausedCalls)
        coordinator.abandonFocusOnPauseOrStop()
        assertFalse(coordinator.hasAudioFocus)
        assertEquals(2, gateway.abandonCalls)

        // 3. Grant again, then unplug headset (`ACTION_AUDIO_BECOMING_NOISY`)
        assertTrue(coordinator.requestFocusForPlaybackStart())
        coordinator.handleBecomingNoisy()
        assertEquals(3, pausedCalls)
        coordinator.abandonFocusOnPauseOrStop()
        assertEquals(3, gateway.abandonCalls)
    }

    @Test
    fun transientCanDuck_ducksGainWithoutPausing_andRestoresOnGainOrPause() {
        val gateway = FakeAudioFocusGateway(PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED)
        var pausedCalls = 0
        val gains = mutableListOf<Float>()
        val coordinator = PreviewAudioFocusCoordinator(
            gateway = gateway,
            onPauseRequested = { pausedCalls++ },
            onDuckGainChanged = { gains.add(it) }
        )

        assertTrue(coordinator.requestFocusForPlaybackStart())
        assertEquals(PreviewAudioFocusCoordinator.FULL_GAIN, gains.last(), 1e-4f)

        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(coordinator.isDucked)
        assertEquals(0, pausedCalls)
        assertEquals(PreviewAudioFocusCoordinator.DUCKED_GAIN, gains.last(), 1e-4f)

        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_GAIN)
        assertFalse(coordinator.isDucked)
        assertEquals(PreviewAudioFocusCoordinator.FULL_GAIN, gains.last(), 1e-4f)

        // Also ensure ducked state resets to full gain if paused while ducked
        coordinator.handleAudioFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(coordinator.isDucked)
        coordinator.abandonFocusOnPauseOrStop()
        assertFalse(coordinator.isDucked)
        assertEquals(PreviewAudioFocusCoordinator.FULL_GAIN, gains.last(), 1e-4f)
    }
}
