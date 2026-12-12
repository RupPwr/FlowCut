package com.flowcut.app.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.nativeengine.AudioFocusGateway
import com.flowcut.app.engine.nativeengine.PreviewAudioFocusCoordinator

/**
 * Coordinates AudioFocus and timeline-playback mutual exclusion for secondary audio surfaces
 * (`AudioSoundsSheet`, `AudioEffectsSheet`, `AudioVoiceRecordSheet`, and `PreEditCanvasScreen`).
 *
 * Contract (`H-6`):
 *  1. Before requesting focus, pauses any active editor timeline playback (`onPauseTimelinePlayback`)
 *     so Oboe preview and secondary `MediaPlayer`/`MediaRecorder` never collide.
 *  2. Requests transient focus (`AUDIOFOCUS_GAIN_TRANSIENT` for preview playback, or
 *     `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` for voiceover recording).
 *  3. Abandons focus idempotently on stop, completion, error, backgrounding, or disposal.
 *  4. Immediately invokes [onFocusLost] and abandons focus whenever OS focus is lost.
 */
internal class SecondaryAudioFocusController(
    private val gateway: AudioFocusGateway,
    private val onPauseTimelinePlayback: () -> Unit = {},
    private val onFocusLost: () -> Unit = {}
) {
    private val lock = Any()

    @Volatile
    var hasFocus: Boolean = false
        private set

    fun requestFocusForStart(): Boolean {
        onPauseTimelinePlayback()
        val granted = try {
            gateway.requestFocus() == PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED
        } catch (_: Throwable) {
            false
        }
        synchronized(lock) {
            hasFocus = granted
        }
        return granted
    }

    fun abandonFocus() {
        val shouldAbandon = synchronized(lock) {
            val prev = hasFocus
            hasFocus = false
            prev
        }
        if (shouldAbandon) {
            try {
                gateway.abandonFocus()
            } catch (_: Throwable) {
            }
        }
    }

    fun handleFocusChange(focusChange: Int) {
        when (focusChange) {
            PreviewAudioFocusCoordinator.FOCUS_LOSS,
            PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT,
            PreviewAudioFocusCoordinator.FOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val hadFocus = synchronized(lock) {
                    val prev = hasFocus
                    hasFocus = false
                    prev
                }
                onFocusLost()
                if (hadFocus || focusChange == PreviewAudioFocusCoordinator.FOCUS_LOSS) {
                    try {
                        gateway.abandonFocus()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    companion object {
        fun createForTransientPlayback(
            context: Context,
            onPauseTimelinePlayback: () -> Unit = {},
            onFocusLost: () -> Unit = {}
        ): SecondaryAudioFocusController {
            lateinit var controller: SecondaryAudioFocusController
            val gateway = createAndroidGateway(
                context = context,
                focusGainType = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                usage = AudioAttributes.USAGE_MEDIA,
                contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
                onFocusChange = { change -> controller.handleFocusChange(change) }
            )
            controller = SecondaryAudioFocusController(
                gateway = gateway,
                onPauseTimelinePlayback = onPauseTimelinePlayback,
                onFocusLost = onFocusLost
            )
            return controller
        }

        fun createForVoiceRecording(
            context: Context,
            onPauseTimelinePlayback: () -> Unit = {},
            onFocusLost: () -> Unit = {}
        ): SecondaryAudioFocusController {
            lateinit var controller: SecondaryAudioFocusController
            val gateway = createAndroidGateway(
                context = context,
                focusGainType = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
                usage = AudioAttributes.USAGE_MEDIA,
                contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
                onFocusChange = { change -> controller.handleFocusChange(change) }
            )
            controller = SecondaryAudioFocusController(
                gateway = gateway,
                onPauseTimelinePlayback = onPauseTimelinePlayback,
                onFocusLost = onFocusLost
            )
            return controller
        }

        private fun createAndroidGateway(
            context: Context,
            focusGainType: Int,
            usage: Int,
            contentType: Int,
            onFocusChange: (Int) -> Unit
        ): AudioFocusGateway {
            val audioManager = try {
                context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            } catch (_: Throwable) {
                null
            }
            if (audioManager == null) {
                return object : AudioFocusGateway {
                    override fun requestFocus(): Int = PreviewAudioFocusCoordinator.FOCUS_REQUEST_GRANTED
                    override fun abandonFocus() {}
                }
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .build()
            val focusRequest = AudioFocusRequest.Builder(focusGainType)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(true)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(
                    { change -> onFocusChange(change) },
                    Handler(Looper.getMainLooper())
                )
                .build()
            return object : AudioFocusGateway {
                override fun requestFocus(): Int = try {
                    audioManager.requestAudioFocus(focusRequest)
                } catch (_: Throwable) {
                    PreviewAudioFocusCoordinator.FOCUS_REQUEST_FAILED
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
}

/**
 * Resolves the authoritative clip duration in microseconds for a finished voiceover `.m4a` file:
 * prefers native FFmpeg header probe duration (`NativeEngineBridge.probeMediaMetadataFromPath`)
 * and falls back to wall-clock `fallbackElapsedMs` ONLY if probing failed or returned `<= 0`.
 */
internal fun resolveRecordedAudioDurationUs(
    probedDurationUs: Long?,
    fallbackElapsedMs: Long,
    minDurationUs: Long = OverlayItem.MIN_DURATION_US
): Long {
    if (probedDurationUs != null && probedDurationUs > 0L) {
        return probedDurationUs.coerceAtLeast(minDurationUs)
    }
    return (fallbackElapsedMs.coerceAtLeast(0L) * 1000L).coerceAtLeast(minDurationUs)
}
