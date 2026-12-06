package com.flowcut.app.shared

import kotlinx.coroutines.delay

/**
 * Lock-free, zero-allocation activity gate coordinating heavy background processing
 * (filmstrip thumbnail decoding/JPEG writing, audio waveform extraction, keyframe indexing)
 * with foreground 60fps timeline scrolling, flinging, and video playback.
 *
 * When the user is actively scrubbing, flinging, or playing, or within the short settle
 * cooldown immediately following motion, heavy background decoders and disk I/O pause
 * cleanly so the UI thread, RenderThread, GL thread, and hardware MediaCodec maintain
 * a stable 60 FPS even immediately after importing new clips.
 */
object BackgroundWorkGate {

    const val SETTLE_COOLDOWN_NS: Long = 250_000_000L // 250 ms cooldown across consecutive scroll flicks

    @Volatile
    private var interactiveActive: Boolean = false

    @Volatile
    private var appBackgrounded: Boolean = false

    @Volatile
    private var lastInteractiveEndedNs: Long = 0L

    /**
     * Hot-path safe state update (zero allocations, zero locks).
     */
    fun setInteractiveActive(active: Boolean, nowNs: Long = System.nanoTime()) {
        if (active) {
            interactiveActive = true
        } else if (interactiveActive) {
            lastInteractiveEndedNs = nowNs
            interactiveActive = false
        }
    }

    /**
     * Suspends all heavy background decoding/indexing/thumbnail coroutines while the app
     * is in Recent Apps or backgrounded, preventing unnecessary CPU/GPU/battery drain.
     */
    fun setAppBackgrounded(backgrounded: Boolean) {
        appBackgrounded = backgrounded
    }

    fun isAppBackgrounded(): Boolean = appBackgrounded

    /**
     * Returns true when heavy background work (MediaMetadataRetriever, Waveform MediaCodec,
     * KeyframeIndex MediaExtractor, JPEG disk compression) should yield to keep scrolling
     * and playback at a stable 60 FPS, or pause completely while app is backgrounded.
     */
    fun shouldDeferHeavyWork(nowNs: Long = System.nanoTime()): Boolean {
        if (appBackgrounded || interactiveActive) return true
        val endedNs = lastInteractiveEndedNs
        if (endedNs == 0L) return false
        return (nowNs - endedNs) < SETTLE_COOLDOWN_NS
    }

    /**
     * Suspends background coroutines while app is backgrounded, interactive scrolling/playback,
     * or settle cooldown is active.
     */
    suspend fun awaitIdle(pollMs: Long = 32L) {
        while (shouldDeferHeavyWork()) {
            delay(if (appBackgrounded) 120L else pollMs)
        }
    }

    fun resetForTest() {
        interactiveActive = false
        appBackgrounded = false
        lastInteractiveEndedNs = 0L
    }
}

