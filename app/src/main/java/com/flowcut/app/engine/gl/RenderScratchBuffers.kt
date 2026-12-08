package com.flowcut.app.engine.gl

/**
 * GL-thread-confined, pre-allocated workspace of matrices, uniform scratch arrays,
 * integer rects, and reusable collections for the per-frame render loop.
 *
 * Pure-Kotlin initialization guarantees identity matrices even in JVM unit tests
 * without an Android OpenGL runtime.
 */
class RenderScratchBuffers {
    // 4x4 texture/UV transform matrices (GL thread only)
    val matA = FloatArray(16)
    val matB = FloatArray(16)
    val rawMatA = FloatArray(16)
    val rawMatB = FloatArray(16)
    val fgNormMatA = FloatArray(16)
    val fgNormMatB = FloatArray(16)
    val bgNormMat = FloatArray(16)
    val cropUvMat = FloatArray(16)
    val bgMatA = FloatArray(16)
    val bgMatB = FloatArray(16)
    val lastActiveVideoMat = FloatArray(16)
    val tempMat = FloatArray(16)

    // 2D / 4D shader uniform scratch vectors
    val cropA = floatArrayOf(1f, 1f)
    val cropB = floatArrayOf(1f, 1f)
    val lastActiveCrop = floatArrayOf(1f, 1f)
    val texelSize = FloatArray(2)
    val bgParamsA = FloatArray(4)
    val bgParamsB = FloatArray(4)

    // Color adjustment uniform packs (3 x vec4 per clip slot)
    val adjA0 = FloatArray(4)
    val adjA1 = FloatArray(4)
    val adjA2 = FloatArray(4)
    val adjB0 = FloatArray(4)
    val adjB1 = FloatArray(4)
    val adjB2 = FloatArray(4)

    // Viewport, scissor, and GL handle scratch buffers
    val scissorRect = IntArray(4)
    val viewportRect = IntArray(4)
    val tempGlIds = IntArray(4)

    // Reusable non-reallocating per-frame collections
    val activeOverlayIds = ArrayList<String>(32)
    val activeClipIndices = IntArray(16)
    var activeClipCount: Int = 0

    init {
        resetMatrices()
    }

    /**
     * Resets transient per-frame lists without releasing backing capacity.
     */
    fun resetFrameLists() {
        activeOverlayIds.clear()
        activeClipCount = 0
    }

    /**
     * Restores core matrices and crops to identity defaults (e.g. on surface init/reset).
     */
    fun resetMatrices() {
        setIdentity(matA)
        setIdentity(matB)
        setIdentity(rawMatA)
        setIdentity(rawMatB)
        setIdentity(fgNormMatA)
        setIdentity(fgNormMatB)
        setIdentity(bgNormMat)
        setIdentity(cropUvMat)
        setIdentity(bgMatA)
        setIdentity(bgMatB)
        setIdentity(lastActiveVideoMat)
        setIdentity(tempMat)
        cropA[0] = 1f
        cropA[1] = 1f
        cropB[0] = 1f
        cropB[1] = 1f
        lastActiveCrop[0] = 1f
        lastActiveCrop[1] = 1f
    }

    companion object {
        fun setIdentity(m: FloatArray) {
            for (i in 0 until 16) m[i] = 0f
            m[0] = 1f
            m[5] = 1f
            m[10] = 1f
            m[15] = 1f
        }
    }
}
