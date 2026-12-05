package com.flowcut.app.engine.export

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.view.Surface

private const val EGL_RECORDABLE_ANDROID = 0x3142

/**
 * Dedicated Android 11–16 EGL + GLES30 window surface session for encoding directly onto a
 * `MediaCodec` input [Surface].
 *
 * Handles Android 16 ANGLE (GLES-over-Vulkan) + vendor driver quirks by validating
 * `eglChooseConfig` + `eglCreateContext` + `eglCreateWindowSurface` + `eglMakeCurrent` together
 * across RGBA8888/RGB888 and ES3/ES2/RECORDABLE candidate configs, and guarantees leak-free
 * teardown without ever terminating the process-shared default EGLDisplay.
 */
internal class ExportSurfaceSession private constructor(
    private val display: EGLDisplay,
    private val context: EGLContext,
    private val surface: EGLSurface
) {
    @Volatile
    private var released = false

    @Volatile
    private var isCurrent = true

    fun setPresentationTime(presentationTimeNs: Long) {
        EGLExt.eglPresentationTimeANDROID(display, surface, presentationTimeNs)
    }

    fun swapBuffers(frameIndex: Int) {
        if (!EGL14.eglSwapBuffers(display, surface)) {
            throw IllegalStateException(
                "EGL swapBuffers failed at frame $frameIndex (err=0x${Integer.toHexString(EGL14.eglGetError())})"
            )
        }
    }

    fun flush() {
        try {
            GLES30.glFlush()
        } catch (_: Throwable) {}
    }

    fun finish() {
        try {
            GLES30.glFinish()
        } catch (_: Throwable) {}
    }

    /**
     * Detaches the EGL context from the current thread before suspending on export pause so
     * the GPU driver and HWUI RenderThread are never stalled while paused, and so the export
     * coroutine can safely resume on any worker thread.
     */
    fun detachCurrent() {
        if (released || !isCurrent || display == EGL14.EGL_NO_DISPLAY) return
        try {
            GLES30.glFlush()
        } catch (_: Throwable) {}
        try {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            isCurrent = false
        } catch (_: Throwable) {}
    }

    /**
     * Re-attaches this session's EGL context and window surface to the current worker thread
     * after resuming from pause or before GL teardown.
     */
    fun makeCurrent(): Boolean {
        if (released ||
            display == EGL14.EGL_NO_DISPLAY ||
            context == EGL14.EGL_NO_CONTEXT ||
            surface == EGL14.EGL_NO_SURFACE
        ) {
            return false
        }
        val ok = try {
            EGL14.eglMakeCurrent(display, surface, surface, context)
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            isCurrent = true
        }
        return ok
    }

    fun release() {
        if (released) return
        released = true
        isCurrent = false
        if (display != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(
                    display,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            } catch (_: Throwable) {}
            if (surface != EGL14.EGL_NO_SURFACE) {
                try {
                    EGL14.eglDestroySurface(display, surface)
                } catch (_: Throwable) {}
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                try {
                    EGL14.eglDestroyContext(display, context)
                } catch (_: Throwable) {}
            }
            // Never call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY): it is process-shared with Preview/HWUI.
            try {
                EGL14.eglReleaseThread()
            } catch (_: Throwable) {}
        }
    }

    companion object {
        fun create(inputSurface: Surface): ExportSurfaceSession {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                error("EGL display unavailable")
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                error("EGL initialize failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
            }

            val configCandidates = arrayOf(
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 0,
                    EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 0,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, 0x0040,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
                )
            )

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(8)
            val numConfigs = IntArray(1)
            var lastEglErr = EGL14.EGL_SUCCESS

            for (attribs in configCandidates) {
                configs.fill(null)
                numConfigs[0] = 0
                if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, configs.size, numConfigs, 0) ||
                    numConfigs[0] <= 0
                ) {
                    lastEglErr = EGL14.eglGetError()
                    continue
                }
                val count = numConfigs[0].coerceAtMost(configs.size)
                for (cfgIdx in 0 until count) {
                    val candidateConfig = configs[cfgIdx] ?: continue
                    val tryCtx = EGL14.eglCreateContext(display, candidateConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
                    if (tryCtx == null || tryCtx == EGL14.EGL_NO_CONTEXT) {
                        lastEglErr = EGL14.eglGetError()
                        continue
                    }
                    val trySurf = EGL14.eglCreateWindowSurface(display, candidateConfig, inputSurface, surfaceAttribs, 0)
                    if (trySurf == null || trySurf == EGL14.EGL_NO_SURFACE) {
                        lastEglErr = EGL14.eglGetError()
                        try { EGL14.eglDestroyContext(display, tryCtx) } catch (_: Throwable) {}
                        continue
                    }
                    if (!EGL14.eglMakeCurrent(display, trySurf, trySurf, tryCtx)) {
                        lastEglErr = EGL14.eglGetError()
                        try { EGL14.eglDestroySurface(display, trySurf) } catch (_: Throwable) {}
                        try { EGL14.eglDestroyContext(display, tryCtx) } catch (_: Throwable) {}
                        continue
                    }
                    return ExportSurfaceSession(display, tryCtx, trySurf)
                }
            }

            error("EGL setup failed for encoder surface (err=0x${Integer.toHexString(lastEglErr)})")
        }
    }
}
