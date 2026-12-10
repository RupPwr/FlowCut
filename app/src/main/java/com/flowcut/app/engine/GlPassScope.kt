package com.flowcut.app.engine

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log

/**
 * Isolated GL Pass Scope for FlowCut render utilities.
 *
 * Ensures draw passes run with explicitly configured GL state and restore a known baseline
 * state in finally, isolating errors and preventing GL state contamination across passes.
 */
object GlPassScope {

    const val TAG: String = "GlPassScope"

    fun restoreBaseline(
        viewportWidth: Int,
        viewportHeight: Int
    ) {
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)

        GLES30.glBindVertexArray(0)
        GLES30.glUseProgram(0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        if (viewportWidth > 0 && viewportHeight > 0) {
            GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        }
    }

    inline fun runPass(
        passName: String,
        viewportWidth: Int,
        viewportHeight: Int,
        enableBlend: Boolean = false,
        blendSrc: Int = GLES30.GL_SRC_ALPHA,
        blendDst: Int = GLES30.GL_ONE_MINUS_SRC_ALPHA,
        enableScissor: Boolean = false,
        scissorRect: IntArray? = null,
        pass: () -> Unit
    ) {
        try {
            if (viewportWidth > 0 && viewportHeight > 0) {
                GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
            }

            if (enableBlend) {
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(blendSrc, blendDst)
            } else {
                GLES30.glDisable(GLES30.GL_BLEND)
            }

            if (enableScissor && scissorRect != null && scissorRect.size >= 4) {
                GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                GLES30.glScissor(scissorRect[0], scissorRect[1], scissorRect[2], scissorRect[3])
            } else {
                GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            }

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

            pass()
        } catch (e: Throwable) {
            com.flowcut.app.engine.perf.PreviewEventLog.logSwallowedException("GlPassScope.runPass($passName)", e)
            Log.e(TAG, "GL draw pass '$passName' failed: ${e.message}", e)
        } finally {
            restoreBaseline(viewportWidth, viewportHeight)
        }
    }
}
