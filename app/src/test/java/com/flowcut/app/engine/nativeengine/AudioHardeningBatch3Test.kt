package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.ui.SecondaryAudioFocusController
import com.flowcut.app.ui.resolveRecordedAudioDurationUs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying FlowCut Audio Hardening Batch 3 contracts:
 *  - H-6: Secondary AudioFocus ordering (timeline paused BEFORE requesting transient focus,
 *    idempotent abandon, focus-loss callback & abandon) and native-probed voiceover duration
 *    preference over UI wall-clock elapsedMs.
 *  - H-8: Background suspend/resume lifecycle directive guarantees across both surface-preserved
 *    and surface-destroyed Android ON_STOP -> ON_RESUME orderings.
 */
class AudioHardeningBatch3Test {

    @Test
    fun `H-6 secondary audio focus pauses timeline before requesting focus and abandons idempotently`() {
        val events = mutableListOf<String>()
        val gateway = object : AudioFocusGateway {
            override fun requestFocus(): Int {
                events.add("requestFocus")
                return PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED
            }

            override fun abandonFocus() {
                events.add("abandonFocus")
            }
        }
        val controller = SecondaryAudioFocusController(
            gateway = gateway,
            onPauseTimelinePlayback = { events.add("pauseTimeline") },
            onFocusLost = { events.add("focusLost") }
        )

        assertTrue(controller.requestFocusForStart())
        assertTrue(controller.hasFocus)
        assertEquals(listOf("pauseTimeline", "requestFocus"), events)

        // First abandon releases focus; second abandon is a safe no-op
        controller.abandonFocus()
        controller.abandonFocus()
        assertFalse(controller.hasFocus)
        assertEquals(listOf("pauseTimeline", "requestFocus", "abandonFocus"), events)
    }

    @Test
    fun `H-6 secondary audio focus loss invokes callback before abandoning focus`() {
        val events = mutableListOf<String>()
        val gateway = object : AudioFocusGateway {
            override fun requestFocus(): Int = PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED
            override fun abandonFocus() {
                events.add("abandonFocus")
            }
        }
        val controller = SecondaryAudioFocusController(
            gateway = gateway,
            onFocusLost = { events.add("stopSecondaryAudio") }
        )

        assertTrue(controller.requestFocusForStart())
        controller.handleFocusChange(PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT)
        assertFalse(controller.hasFocus)
        assertEquals(listOf("stopSecondaryAudio", "abandonFocus"), events)

        // Focus denied on start does not mark focus as held
        val deniedController = SecondaryAudioFocusController(
            gateway = object : AudioFocusGateway {
                override fun requestFocus(): Int = PreviewAudioFocusCoordinator.FOCUS_REQUEST_FAILED
                override fun abandonFocus() {
                    events.add("unexpectedAbandon")
                }
            }
        )
        assertFalse(deniedController.requestFocusForStart())
        assertFalse(deniedController.hasFocus)
        deniedController.abandonFocus()
        assertFalse(events.contains("unexpectedAbandon"))
    }

    @Test
    fun `H-6 voiceover duration resolver prefers native probed duration and falls back only when invalid`() {
        // Probed native duration wins over slightly drifted UI wall-clock elapsedMs
        assertEquals(
            3_420_000L,
            resolveRecordedAudioDurationUs(
                probedDurationUs = 3_420_000L,
                fallbackElapsedMs = 3_650L
            )
        )

        // Null or <= 0 native probe falls back cleanly to elapsedMs * 1000
        assertEquals(
            2_500_000L,
            resolveRecordedAudioDurationUs(
                probedDurationUs = null,
                fallbackElapsedMs = 2_500L
            )
        )
        assertEquals(
            1_800_000L,
            resolveRecordedAudioDurationUs(
                probedDurationUs = 0L,
                fallbackElapsedMs = 1_800L
            )
        )
        assertEquals(
            900_000L,
            resolveRecordedAudioDurationUs(
                probedDurationUs = -500L,
                fallbackElapsedMs = 900L
            )
        )

        // Enforces minimum overlay duration floor
        assertEquals(
            OverlayItem.MIN_DURATION_US,
            resolveRecordedAudioDurationUs(
                probedDurationUs = 50_000L,
                fallbackElapsedMs = 50L
            )
        )
    }

    @Test
    fun `H-8 background lifecycle preserves exact playhead across surface-preserved and surface-destroyed resume`() {
        val state = NativeBackgroundLifecycleState()

        // Case 1: Surface-preserved ON_STOP -> ON_RESUME (audio PFDs still re-supplied via cleared cache)
        assertEquals(null, state.onSurfaceCreated())
        assertTrue(state.onStop(currentPlayheadMs = 4_250L))
        assertTrue(state.isSuspendedForBackground)
        val preservedResume = state.onResume()
        assertNotNull(preservedResume)
        assertEquals(4_250L, preservedResume!!.playheadMs)
        assertFalse(preservedResume.forceReattachLayers)

        // Case 2: Surface-destroyed ON_STOP -> surfaceDestroyed -> ON_RESUME -> surfaceCreated
        assertTrue(state.onStop(currentPlayheadMs = 9_100L))
        state.onSurfaceDestroyed()
        assertEquals(null, state.onResume()) // Deferred until surface recreated
        val recreatedResume = state.onSurfaceCreated()
        assertNotNull(recreatedResume)
        assertEquals(9_100L, recreatedResume!!.playheadMs)
        assertTrue(recreatedResume.forceReattachLayers)
    }
}
