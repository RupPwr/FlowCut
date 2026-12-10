package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler

/**
 * Abstract gateway wrapping Android `AudioManager` focus requests so [PreviewAudioFocusCoordinator]
 * is 100% deterministically unit-testable on the JVM.
 */
interface AudioFocusGateway {
    fun requestFocus(): Int
    fun abandonFocus()
}

/**
 * Coordinates Android OS AudioFocus (`AudioFocusRequest` on API 30+) and `ACTION_AUDIO_BECOMING_NOISY`
 * headphone/Bluetooth disconnect events for preview playback:
 * - Requests `AUDIOFOCUS_GAIN` on playback start; denies playback cleanly if focus is rejected.
 * - Immediately pauses playback on `AUDIOFOCUS_LOSS`, `AUDIOFOCUS_LOSS_TRANSIENT`, or noisy disconnect.
 * - Ducks Oboe mixer gain cleanly to `0.25f` on `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` and restores
 *   `1.0f` on `AUDIOFOCUS_GAIN` or pause/stop.
 */
class PreviewAudioFocusCoordinator(
    private val gateway: AudioFocusGateway,
    private val onPauseRequested: () -> Unit,
    private val onDuckGainChanged: (Float) -> Unit
) {
    companion object {
        const val FOCUS_REQUEST_FAILED: Int = 0
        const val FOCUS_REQUEST_GRANTED: Int = 1

        const val FOCUS_GAIN: Int = 1
        const val FOCUS_LOSS: Int = -1
        const val FOCUS_LOSS_TRANSIENT: Int = -2
        const val FOCUS_LOSS_TRANSIENT_CAN_DUCK: Int = -3

        const val FULL_GAIN: Float = 1.0f
        const val DUCKED_GAIN: Float = 0.25f

        fun createAndroidGateway(
            context: Context,
            callbackHandler: Handler,
            onFocusChanged: (Int) -> Unit
        ): AudioFocusGateway {
            val audioManager = try {
                context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            } catch (_: Throwable) {
                null
            }
            if (audioManager == null) {
                return object : AudioFocusGateway {
                    override fun requestFocus(): Int = FOCUS_REQUEST_GRANTED
                    override fun abandonFocus() {}
                }
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(
                    { change -> onFocusChanged(change) },
                    callbackHandler
                )
                .build()
            return object : AudioFocusGateway {
                override fun requestFocus(): Int = try {
                    audioManager.requestAudioFocus(focusRequest)
                } catch (_: Throwable) {
                    FOCUS_REQUEST_FAILED
                }

                override fun abandonFocus() {
                    try {
                        audioManager.abandonAudioFocusRequest(focusRequest)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private val lock = Any()

    @Volatile
    var hasAudioFocus: Boolean = false
        private set

    @Volatile
    var isDucked: Boolean = false
        private set

    fun requestFocusForPlaybackStart(): Boolean {
        val granted = try {
            gateway.requestFocus() == FOCUS_REQUEST_GRANTED
        } catch (_: Throwable) {
            false
        }
        synchronized(lock) {
            hasAudioFocus = granted
            isDucked = false
        }
        onDuckGainChanged(FULL_GAIN)
        return granted
    }

    fun abandonFocusOnPauseOrStop() {
        val shouldAbandon: Boolean
        val wasDucked: Boolean
        synchronized(lock) {
            shouldAbandon = hasAudioFocus
            wasDucked = isDucked
            hasAudioFocus = false
            isDucked = false
        }
        if (wasDucked) {
            onDuckGainChanged(FULL_GAIN)
        }
        if (shouldAbandon) {
            try {
                gateway.abandonFocus()
            } catch (_: Throwable) {
            }
        }
    }

    fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            FOCUS_LOSS -> {
                synchronized(lock) {
                    hasAudioFocus = false
                    isDucked = false
                }
                onDuckGainChanged(FULL_GAIN)
                try {
                    gateway.abandonFocus()
                } catch (_: Throwable) {
                }
                onPauseRequested()
            }
            FOCUS_LOSS_TRANSIENT -> {
                synchronized(lock) {
                    isDucked = false
                }
                onDuckGainChanged(FULL_GAIN)
                onPauseRequested()
            }
            FOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                synchronized(lock) {
                    isDucked = true
                }
                onDuckGainChanged(DUCKED_GAIN)
            }
            FOCUS_GAIN -> {
                val wasDucked = synchronized(lock) {
                    val prev = isDucked
                    isDucked = false
                    hasAudioFocus = true
                    prev
                }
                if (wasDucked) {
                    onDuckGainChanged(FULL_GAIN)
                }
            }
        }
    }

    fun handleBecomingNoisy() {
        onPauseRequested()
    }
}
