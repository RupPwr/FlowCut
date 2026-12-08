package com.flowcut.app.engine.gl

import org.junit.Assert.assertEquals
import org.junit.Test

class GlStateCacheTest {

    private class RecordingGlStateOps : GlStateOps {
        var useProgramCalls = 0
        var activeTextureCalls = 0
        var bindTextureCalls = 0
        var blendEnabledCalls = 0
        var blendFuncCalls = 0
        var viewportCalls = 0

        var lastProgram = -1
        var lastActiveUnit = -1
        var lastBindTarget = -1
        var lastBindTex = -1
        var lastBlendEnabled: Boolean? = null
        var lastBlendSrc = -1
        var lastBlendDst = -1
        var lastVp = IntArray(4)

        override fun useProgram(programId: Int) {
            useProgramCalls++
            lastProgram = programId
        }

        override fun activeTexture(glTextureUnit: Int) {
            activeTextureCalls++
            lastActiveUnit = glTextureUnit
        }

        override fun bindTexture(target: Int, textureId: Int) {
            bindTextureCalls++
            lastBindTarget = target
            lastBindTex = textureId
        }

        override fun setBlendEnabled(enabled: Boolean) {
            blendEnabledCalls++
            lastBlendEnabled = enabled
        }

        override fun blendFunc(srcFactor: Int, dstFactor: Int) {
            blendFuncCalls++
            lastBlendSrc = srcFactor
            lastBlendDst = dstFactor
        }

        override fun viewport(x: Int, y: Int, width: Int, height: Int) {
            viewportCalls++
            lastVp[0] = x
            lastVp[1] = y
            lastVp[2] = width
            lastVp[3] = height
        }
    }

    @Test
    fun redundantProgramAndViewportCallsAreDeduplicated() {
        val ops = RecordingGlStateOps()
        val cache = GlStateCache(ops)

        cache.useProgram(42)
        cache.useProgram(42)
        cache.useProgram(42)
        assertEquals(1, ops.useProgramCalls)
        assertEquals(42, ops.lastProgram)

        cache.useProgram(7)
        assertEquals(2, ops.useProgramCalls)
        assertEquals(7, ops.lastProgram)

        cache.viewport(0, 0, 720, 1280)
        cache.viewport(0, 0, 720, 1280)
        assertEquals(1, ops.viewportCalls)

        cache.viewport(0, 0, 1080, 1920)
        assertEquals(2, ops.viewportCalls)
        assertEquals(1080, ops.lastVp[2])
        assertEquals(1920, ops.lastVp[3])
    }

    @Test
    fun blendStateAndBlendFuncCacheHitsSkipDriverCalls() {
        val ops = RecordingGlStateOps()
        val cache = GlStateCache(ops)

        cache.setBlendEnabled(true)
        cache.setBlendEnabled(true)
        assertEquals(1, ops.blendEnabledCalls)
        assertEquals(true, ops.lastBlendEnabled)

        cache.setBlendEnabled(false)
        cache.setBlendEnabled(false)
        assertEquals(2, ops.blendEnabledCalls)
        assertEquals(false, ops.lastBlendEnabled)

        cache.blendFunc(0x0302, 0x0303)
        cache.blendFunc(0x0302, 0x0303)
        assertEquals(1, ops.blendFuncCalls)

        cache.blendFunc(1, 0x0303)
        assertEquals(2, ops.blendFuncCalls)
    }

    @Test
    fun textureBindingsTrackedIndependentlyPerUnitAndTarget() {
        val ops = RecordingGlStateOps()
        val cache = GlStateCache(ops)

        // Bind OES tex 10 on unit 0, and 2D tex 20 on unit 0 (separate targets)
        cache.bindTextureOes(0, 10)
        cache.bindTexture2D(0, 20)
        assertEquals(1, ops.activeTextureCalls) // unit 0 already active for 2nd bind
        assertEquals(2, ops.bindTextureCalls)

        // Repeat same binds: both should be cache hits (zero GL calls)
        cache.bindTextureOes(0, 10)
        cache.bindTexture2D(0, 20)
        assertEquals(1, ops.activeTextureCalls)
        assertEquals(2, ops.bindTextureCalls)

        // Bind on unit 1 switches active unit once
        cache.bindTexture2D(1, 99)
        assertEquals(2, ops.activeTextureCalls)
        assertEquals(GlStateCache.GL_TEXTURE0_ENUM + 1, ops.lastActiveUnit)
        assertEquals(3, ops.bindTextureCalls)

        // Binding same tex 99 on unit 1 again skips both activeTexture and bindTexture
        cache.bindTexture2D(1, 99)
        assertEquals(2, ops.activeTextureCalls)
        assertEquals(3, ops.bindTextureCalls)
    }

    @Test
    fun invalidateProgramAndTexturesPreservesViewportAndBlend() {
        val ops = RecordingGlStateOps()
        val cache = GlStateCache(ops)

        cache.viewport(0, 0, 720, 1280)
        cache.setBlendEnabled(true)
        cache.useProgram(5)
        cache.bindTextureOes(0, 12)

        cache.invalidateProgramAndTextures()

        // Viewport and blend remain cached
        cache.viewport(0, 0, 720, 1280)
        cache.setBlendEnabled(true)
        assertEquals(1, ops.viewportCalls)
        assertEquals(1, ops.blendEnabledCalls)

        // Program and textures must re-issue GL calls
        cache.useProgram(5)
        cache.bindTextureOes(0, 12)
        assertEquals(2, ops.useProgramCalls)
        assertEquals(2, ops.bindTextureCalls)
    }

    @Test
    fun resetOnContextLossForcesFullRebind() {
        val ops = RecordingGlStateOps()
        val cache = GlStateCache(ops)

        cache.useProgram(11)
        cache.viewport(0, 0, 720, 1280)
        cache.setBlendEnabled(false)
        cache.blendFunc(0x0302, 0x0303)
        cache.bindTexture2D(0, 33)

        cache.reset()
        assertEquals(0L, cache.cacheHits)
        assertEquals(0L, cache.cacheMisses)

        cache.useProgram(11)
        cache.viewport(0, 0, 720, 1280)
        cache.setBlendEnabled(false)
        cache.blendFunc(0x0302, 0x0303)
        cache.bindTexture2D(0, 33)

        assertEquals(2, ops.useProgramCalls)
        assertEquals(2, ops.viewportCalls)
        assertEquals(2, ops.blendEnabledCalls)
        assertEquals(2, ops.blendFuncCalls)
        assertEquals(2, ops.bindTextureCalls)
    }
}
