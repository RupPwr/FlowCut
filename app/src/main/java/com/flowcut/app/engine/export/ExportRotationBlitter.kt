package com.flowcut.app.engine.export

import android.opengl.GLES30
import com.flowcut.app.engine.gl.GlFrameBufferPool
import com.flowcut.app.engine.gl.PooledFbo
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin coordinate mapping math for rotated landscape hardware encoding.
 *
 * When a portrait video (e.g. 2160x3840 4K) is encoded on a hardware encoder that only accepts
 * landscape dimensions (3840x2160), we set `MediaMuxer.setOrientationHint(90)` (which instructs
 * players to rotate 90° clockwise on display) and pre-rotate the rendered portrait scene 90°
 * counter-clockwise onto the landscape encoder buffer.
 */
object ExportRotationMath {

    /**
     * Maps a landscape destination UV `(sx, sy)` (OpenGL convention: `(0,1)` = top-left,
     * `(1,1)` = top-right, `(0,0)` = bottom-left, `(1,0)` = bottom-right) to the source
     * upright portrait FBO UV `(u, v)`.
     */
    fun mapDestinationUvToSourceUv(sx: Float, sy: Float, orientationHintDegrees: Int): Pair<Float, Float> {
        return when (orientationHintDegrees) {
            90 -> Pair(sy, 1.0f - sx)
            270 -> Pair(1.0f - sy, sx)
            180 -> Pair(1.0f - sx, 1.0f - sy)
            else -> Pair(sx, sy)
        }
    }
}

/**
 * Offscreen RGBA8 FBO + single-quad rotation blitter used during export ONLY when a hardware
 * encoder requires landscape-rotated input (e.g. 2160x3840 portrait encoded as 3840x2160 + 90° hint).
 *
 * Rendering the entire scene (base video, transitions, blur, filters, effects, overlays, mosaic)
 * into an upright `displayWidth x displayHeight` FBO and blitting once into the rotated encoder
 * surface guarantees pixel-exact parity across every shader and overlay pass.
 */
internal class ExportRotationFbo(
    val displayWidth: Int,
    val displayHeight: Int,
    val orientationHintDegrees: Int,
    private val fboPool: GlFrameBufferPool? = null
) {
    private var pooledFbo: PooledFbo? = null
    private var fboId: Int = 0
    private var colorTexId: Int = 0
    private var programId: Int = 0
    private var vaoId: Int = 0
    private var vboId: Int = 0
    private var uTexLoc: Int = -1

    fun init() {
        val maxTexSize = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexSize, 0)
        val required = maxOf(displayWidth, displayHeight)
        if (maxTexSize[0] in 1 until required) {
            error("GPU GL_MAX_TEXTURE_SIZE (${maxTexSize[0]}) is smaller than required rotated export size ($required)")
        }

        val pool = fboPool
        if (pool != null) {
            val acquired = pool.acquire(displayWidth, displayHeight)
                ?: error("ExportRotationFbo pool allocation failed (${displayWidth}x${displayHeight})")
            pooledFbo = acquired
            fboId = acquired.fboId
            colorTexId = acquired.textureId
        } else {
            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            colorTexId = texIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, colorTexId)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA8,
                displayWidth,
                displayHeight,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

            val fboIds = IntArray(1)
            GLES30.glGenFramebuffers(1, fboIds, 0)
            fboId = fboIds[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                colorTexId,
                0
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                release()
                error("ExportRotationFbo incomplete: 0x${Integer.toHexString(status)}")
            }
        }

        val vsSrc = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
        """.trimIndent()

        val fsSrc = """
            #version 300 es
            precision highp float;
            uniform sampler2D uTex;
            in vec2 vUv;
            out vec4 outColor;
            void main() {
                outColor = texture(uTex, vUv);
            }
        """.trimIndent()

        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            release()
            error("ExportRotationFbo shader link failed: $log")
        }
        programId = prog
        uTexLoc = GLES30.glGetUniformLocation(programId, "uTex")

        val (blU, blV) = ExportRotationMath.mapDestinationUvToSourceUv(0f, 0f, orientationHintDegrees)
        val (brU, brV) = ExportRotationMath.mapDestinationUvToSourceUv(1f, 0f, orientationHintDegrees)
        val (tlU, tlV) = ExportRotationMath.mapDestinationUvToSourceUv(0f, 1f, orientationHintDegrees)
        val (trU, trV) = ExportRotationMath.mapDestinationUvToSourceUv(1f, 1f, orientationHintDegrees)

        val verts = floatArrayOf(
            -1f, -1f, blU, blV,
             1f, -1f, brU, brV,
            -1f,  1f, tlU, tlV,
             1f,  1f, trU, trV
        )
        val buf = ByteBuffer.allocateDirect(verts.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(verts)
        buf.position(0)

        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        vaoId = vaos[0]
        vboId = vbos[0]

        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, buf, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)
    }

    fun bindForSceneRender() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glViewport(0, 0, displayWidth, displayHeight)
    }

    fun blitRotatedToDefaultFramebuffer(encodeWidth: Int, encodeHeight: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glViewport(0, 0, encodeWidth, encodeHeight)
        GLES30.glUseProgram(programId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, colorTexId)
        GLES30.glUniform1i(uTexLoc, 0)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glUseProgram(0)
    }

    fun release() {
        if (vboId != 0) {
            try { GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0) } catch (_: Throwable) {}
            vboId = 0
        }
        if (vaoId != 0) {
            try { GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0) } catch (_: Throwable) {}
            vaoId = 0
        }
        if (programId != 0) {
            try { GLES30.glDeleteProgram(programId) } catch (_: Throwable) {}
            programId = 0
        }
        val leased = pooledFbo
        if (leased != null && fboPool != null) {
            pooledFbo = null
            fboId = 0
            colorTexId = 0
            try { fboPool.release(leased) } catch (_: Throwable) {}
        } else {
            if (fboId != 0) {
                try { GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0) } catch (_: Throwable) {}
                fboId = 0
            }
            if (colorTexId != 0) {
                try { GLES30.glDeleteTextures(1, intArrayOf(colorTexId), 0) } catch (_: Throwable) {}
                colorTexId = 0
            }
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, src)
        GLES30.glCompileShader(id)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(id)
            GLES30.glDeleteShader(id)
            error("ExportRotationFbo shader compile failed: $log")
        }
        return id
    }
}
