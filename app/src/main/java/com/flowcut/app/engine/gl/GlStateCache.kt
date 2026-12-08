package com.flowcut.app.engine.gl

import android.opengl.GLES30

/**
 * Thin abstraction over OpenGL ES 3.0 state mutation calls so [GlStateCache]
 * can be unit-tested on the JVM without an EGL context.
 */
interface GlStateOps {
    fun useProgram(programId: Int)
    fun activeTexture(glTextureUnit: Int)
    fun bindTexture(target: Int, textureId: Int)
    fun setBlendEnabled(enabled: Boolean)
    fun blendFunc(srcFactor: Int, dstFactor: Int)
    fun viewport(x: Int, y: Int, width: Int, height: Int)
}

/** Production [GlStateOps] delegating directly to [GLES30]. */
object Gles30StateOps : GlStateOps {
    override fun useProgram(programId: Int) = GLES30.glUseProgram(programId)
    override fun activeTexture(glTextureUnit: Int) = GLES30.glActiveTexture(glTextureUnit)
    override fun bindTexture(target: Int, textureId: Int) = GLES30.glBindTexture(target, textureId)
    override fun setBlendEnabled(enabled: Boolean) {
        if (enabled) GLES30.glEnable(GLES30.GL_BLEND) else GLES30.glDisable(GLES30.GL_BLEND)
    }
    override fun blendFunc(srcFactor: Int, dstFactor: Int) = GLES30.glBlendFunc(srcFactor, dstFactor)
    override fun viewport(x: Int, y: Int, width: Int, height: Int) = GLES30.glViewport(x, y, width, height)
}

/**
 * Zero-allocation, GL-thread-confined OpenGL ES state cache that eliminates
 * redundant driver state mutations across render passes.
 *
 * Call [reset] on EGL context creation, context loss, or after any external
 * component mutates GL state directly outside this cache.
 */
class GlStateCache(
    private val ops: GlStateOps = Gles30StateOps,
    val maxTextureUnits: Int = DEFAULT_MAX_TEXTURE_UNITS,
) {
    init {
        require(maxTextureUnits > 0) { "maxTextureUnits must be positive" }
    }

    private var boundProgramId: Int = UNKNOWN_INT
    private var activeUnitIndex: Int = UNKNOWN_INT
    private val bound2dTextures = IntArray(maxTextureUnits) { UNKNOWN_INT }
    private val boundOesTextures = IntArray(maxTextureUnits) { UNKNOWN_INT }

    private var blendState: Int = UNKNOWN_BOOL
    private var blendSrcFactor: Int = UNKNOWN_INT
    private var blendDstFactor: Int = UNKNOWN_INT

    private var viewportX: Int = UNKNOWN_INT
    private var viewportY: Int = UNKNOWN_INT
    private var viewportWidth: Int = UNKNOWN_INT
    private var viewportHeight: Int = UNKNOWN_INT

    var cacheHits: Long = 0L
        private set
    var cacheMisses: Long = 0L
        private set

    fun useProgram(programId: Int) {
        if (boundProgramId == programId) {
            cacheHits++
            return
        }
        cacheMisses++
        boundProgramId = programId
        ops.useProgram(programId)
    }

    fun activeTexture(unitIndex: Int) {
        if (unitIndex < 0 || unitIndex >= maxTextureUnits) {
            cacheMisses++
            activeUnitIndex = UNKNOWN_INT
            ops.activeTexture(GL_TEXTURE0_ENUM + unitIndex)
            return
        }
        if (activeUnitIndex == unitIndex) {
            cacheHits++
            return
        }
        cacheMisses++
        activeUnitIndex = unitIndex
        ops.activeTexture(GL_TEXTURE0_ENUM + unitIndex)
    }

    fun bindTexture2D(unitIndex: Int, textureId: Int) =
        bindTextureInternal(unitIndex, GL_TEXTURE_2D_ENUM, textureId, bound2dTextures)

    fun bindTextureOes(unitIndex: Int, textureId: Int) =
        bindTextureInternal(unitIndex, GL_TEXTURE_EXTERNAL_OES_ENUM, textureId, boundOesTextures)

    private fun bindTextureInternal(unitIndex: Int, target: Int, textureId: Int, cacheArray: IntArray) {
        if (unitIndex < 0 || unitIndex >= maxTextureUnits) {
            activeTexture(unitIndex)
            cacheMisses++
            ops.bindTexture(target, textureId)
            return
        }
        if (cacheArray[unitIndex] == textureId) {
            cacheHits++
            return
        }
        activeTexture(unitIndex)
        cacheMisses++
        cacheArray[unitIndex] = textureId
        ops.bindTexture(target, textureId)
    }

    fun setBlendEnabled(enabled: Boolean) {
        val targetState = if (enabled) BOOL_TRUE else BOOL_FALSE
        if (blendState == targetState) {
            cacheHits++
            return
        }
        cacheMisses++
        blendState = targetState
        ops.setBlendEnabled(enabled)
    }

    fun blendFunc(srcFactor: Int, dstFactor: Int) {
        if (blendSrcFactor == srcFactor && blendDstFactor == dstFactor) {
            cacheHits++
            return
        }
        cacheMisses++
        blendSrcFactor = srcFactor
        blendDstFactor = dstFactor
        ops.blendFunc(srcFactor, dstFactor)
    }

    fun viewport(x: Int, y: Int, width: Int, height: Int) {
        if (viewportX == x && viewportY == y && viewportWidth == width && viewportHeight == height) {
            cacheHits++
            return
        }
        cacheMisses++
        viewportX = x
        viewportY = y
        viewportWidth = width
        viewportHeight = height
        ops.viewport(x, y, width, height)
    }

    /** Invalidates cached program, active unit, and textures after a contained sub-pass (e.g. blur). */
    fun invalidateProgramAndTextures() {
        boundProgramId = UNKNOWN_INT
        activeUnitIndex = UNKNOWN_INT
        for (i in 0 until maxTextureUnits) {
            bound2dTextures[i] = UNKNOWN_INT
            boundOesTextures[i] = UNKNOWN_INT
        }
    }

    /** Full reset for EGL context creation, context loss, or after external direct GL passes. */
    fun reset() {
        invalidateProgramAndTextures()
        blendState = UNKNOWN_BOOL
        blendSrcFactor = UNKNOWN_INT
        blendDstFactor = UNKNOWN_INT
        viewportX = UNKNOWN_INT
        viewportY = UNKNOWN_INT
        viewportWidth = UNKNOWN_INT
        viewportHeight = UNKNOWN_INT
        cacheHits = 0L
        cacheMisses = 0L
    }

    companion object {
        const val DEFAULT_MAX_TEXTURE_UNITS = 8
        const val GL_TEXTURE0_ENUM = 0x84C0
        const val GL_TEXTURE_2D_ENUM = 0x0DE1
        const val GL_TEXTURE_EXTERNAL_OES_ENUM = 0x8D65

        private const val UNKNOWN_INT = Int.MIN_VALUE
        private const val UNKNOWN_BOOL = -1
        private const val BOOL_FALSE = 0
        private const val BOOL_TRUE = 1
    }
}
