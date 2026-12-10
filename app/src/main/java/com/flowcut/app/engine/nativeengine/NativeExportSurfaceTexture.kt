package com.flowcut.app.engine.nativeengine

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread

/**
 * Lightweight zero-copy SurfaceTexture + frame-available latch bridge used exclusively by C++
 * `NativeOfflineVideoDecoder` on the isolated export EGL context.
 *
 * Uses a single lazily-started daemon [HandlerThread] across all offline export decoders so
 * long multi-clip timelines never spawn per-clip callback threads and `AMediaCodec` surface
 * output frames latch deterministically with zero race conditions across all Android 11+ OEMs.
 *
 * Note: Declares zero JNI native methods to strictly preserve the single JNI gateway in
 * [NativeEngineBridge].
 */
internal class NativeExportSurfaceTexture private constructor(
    val surfaceTexture: SurfaceTexture
) {
    private val lock = Object()

    @Volatile
    private var frameAvailable = false

    @Volatile
    private var released = false

    init {
        surfaceTexture.setOnFrameAvailableListener({
            synchronized(lock) {
                frameAvailable = true
                lock.notifyAll()
            }
        }, sharedCallbackHandler())
    }

    fun resetLatch() {
        synchronized(lock) {
            frameAvailable = false
        }
    }

    fun awaitFrame(timeoutMs: Long): Boolean {
        val safeTimeoutMs = timeoutMs.coerceIn(1L, 5000L)
        val deadlineNs = System.nanoTime() + safeTimeoutMs * 1_000_000L
        synchronized(lock) {
            while (!frameAvailable && !released) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) break
                val waitMs = remainingNs / 1_000_000L
                val waitNs = (remainingNs % 1_000_000L).toInt()
                try {
                    lock.wait(waitMs, waitNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            val got = frameAvailable && !released
            frameAvailable = false
            return got
        }
    }

    fun release() {
        synchronized(lock) {
            if (released) return
            released = true
            lock.notifyAll()
        }
        try {
            surfaceTexture.setOnFrameAvailableListener(null)
        } catch (_: Throwable) {
        }
        try {
            surfaceTexture.release()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private val threadLock = Any()

        @Volatile
        private var callbackThread: HandlerThread? = null

        @Volatile
        private var callbackHandler: Handler? = null

        private fun sharedCallbackHandler(): Handler {
            callbackHandler?.let { existing ->
                if (callbackThread?.isAlive == true) return existing
            }
            synchronized(threadLock) {
                callbackHandler?.let { existing ->
                    if (callbackThread?.isAlive == true) return existing
                }
                val ht = HandlerThread("FlowCutExportSTCallback").apply {
                    isDaemon = true
                    start()
                }
                val handler = Handler(ht.looper)
                callbackThread = ht
                callbackHandler = handler
                return handler
            }
        }

        @JvmStatic
        fun create(texId: Int): NativeExportSurfaceTexture? {
            if (texId <= 0) return null
            return try {
                NativeExportSurfaceTexture(SurfaceTexture(texId))
            } catch (_: Throwable) {
                null
            }
        }
    }
}
