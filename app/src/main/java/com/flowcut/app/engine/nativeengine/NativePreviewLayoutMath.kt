package com.flowcut.app.engine.nativeengine

import android.graphics.SurfaceTexture
import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceTier
import kotlin.math.roundToInt

/**
 * Normalized per-slot transform/crop/opacity descriptor packed into 11 floats for the
 * single-pass 5-OES fragment shader (`NativeGlCompositor`).
 */
data class NativeSlotTransform(
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    val scaleX: Float = 1.0f,
    val scaleY: Float = 1.0f,
    val rotationRad: Float = 0.0f,
    val cropL: Float = 0.0f,
    val cropT: Float = 0.0f,
    val cropR: Float = 1.0f,
    val cropB: Float = 1.0f,
    val opacity: Float = 1.0f,
    val visible: Boolean = false
)

/**
 * Pure Kotlin layout/transform math + low-level JNI bridge for C++ `NativeGlCompositor`
 * and `NativeSurfaceSlotManager`.
 */
object NativePreviewLayoutMath {

    const val MAX_SLOTS: Int = 5
    const val FLOATS_PER_TRANSFORM: Int = 11
    const val PACKED_BUFFER_SIZE: Int = MAX_SLOTS * FLOATS_PER_TRANSFORM
    const val CAP_LOW_SHORT_SIDE_PX: Int = 540
    const val CAP_HIGH_SHORT_SIDE_PX: Int = 720

    /**
     * Resolves internal preview FBO short-side cap from [DeviceCapabilityMatrix]:
     * - `540p` on `ULTRA_LOW`, `LOW`, single-VPU chipsets, or when learned quirks cap <= 540.
     * - `720p` on `MID`, `HIGH`, and `FLAGSHIP`.
     */
    fun resolvePreviewShortSideCap(matrix: DeviceCapabilityMatrix): Int {
        val quirkCap = matrix.quirks.previewResolutionCap
        if (quirkCap != null && quirkCap <= CAP_LOW_SHORT_SIDE_PX) {
            return CAP_LOW_SHORT_SIDE_PX
        }
        if (matrix.isSingleVpu ||
            matrix.deviceTier == DeviceTier.ULTRA_LOW ||
            matrix.deviceTier == DeviceTier.LOW
        ) {
            return CAP_LOW_SHORT_SIDE_PX
        }
        return CAP_HIGH_SHORT_SIDE_PX
    }

    /** Resolves safe concurrent hardware video decoder budget from [DeviceCapabilityMatrix]. */
    fun resolveMaxHardwareDecoders(matrix: DeviceCapabilityMatrix): Int {
        val reported = matrix.profile.hwAvcDecInstances.coerceAtLeast(1)
        val base = if (matrix.isSingleVpu) minOf(reported, 2) else minOf(reported, MAX_SLOTS)
        val pipQuirkCap = matrix.quirks.maxSafeConcurrentPipCap
        return if (pipQuirkCap != null) minOf(base, (pipQuirkCap + 1).coerceAtLeast(1)) else base
    }

    /**
     * Computes 2px-aligned internal preview FBO dimensions matching [aspectRatio] (width / height)
     * with the shorter side capped at [shortSideCapPx] (540 or 720).
     */
    fun computePreviewFboDimensions(aspectRatio: Float, shortSideCapPx: Int): Pair<Int, Int> {
        val safeAspect = if (aspectRatio.isFinite() && aspectRatio > 0.05f) {
            aspectRatio.coerceIn(0.25f, 4.0f)
        } else {
            16f / 9f
        }
        val cap = shortSideCapPx.coerceIn(240, 1080)
        val (rawW, rawH) = if (safeAspect >= 1.0f) {
            (cap * safeAspect).roundToInt() to cap
        } else {
            cap to (cap / safeAspect).roundToInt()
        }
        return alignEven(rawW) to alignEven(rawH)
    }

    /**
     * Computes normalized `(scaleX, scaleY)` inside `[0, 1]` canvas space to aspect-fit media
     * without stretching (letterbox/pillarbox cleanly inside the single-pass shader).
     */
    fun computeAspectFitScale(mediaAspect: Float, canvasAspect: Float): Pair<Float, Float> {
        val m = if (mediaAspect.isFinite() && mediaAspect > 0.05f) mediaAspect else return 1.0f to 1.0f
        val c = if (canvasAspect.isFinite() && canvasAspect > 0.05f) canvasAspect else return 1.0f to 1.0f
        return if (m >= c) {
            1.0f to (c / m).coerceIn(0.1f, 1.0f)
        } else {
            (m / c).coerceIn(0.1f, 1.0f) to 1.0f
        }
    }

    /**
     * Zero-allocation transform/crop/opacity packing for up to 5 slots into [outBuffer] (size >= 55).
     */
    fun packLayerTransforms(layers: List<NativeSlotTransform>, outBuffer: FloatArray) {
        require(outBuffer.size >= PACKED_BUFFER_SIZE) {
            "Expected outBuffer.size >= $PACKED_BUFFER_SIZE, got ${outBuffer.size}"
        }
        for (slot in 0 until MAX_SLOTS) {
            val base = slot * FLOATS_PER_TRANSFORM
            val t = layers.getOrNull(slot)
            if (t == null) {
                outBuffer[base + 0] = 0.5f
                outBuffer[base + 1] = 0.5f
                outBuffer[base + 2] = 1.0f
                outBuffer[base + 3] = 1.0f
                outBuffer[base + 4] = 0.0f
                outBuffer[base + 5] = 0.0f
                outBuffer[base + 6] = 0.0f
                outBuffer[base + 7] = 1.0f
                outBuffer[base + 8] = 1.0f
                outBuffer[base + 9] = 0.0f
                outBuffer[base + 10] = 0.0f
            } else {
                val cropL = sanitizeUnit(t.cropL, 0.0f)
                val cropT = sanitizeUnit(t.cropT, 0.0f)
                val cropR = sanitizeUnit(t.cropR, 1.0f).coerceAtLeast(cropL)
                val cropB = sanitizeUnit(t.cropB, 1.0f).coerceAtLeast(cropT)
                outBuffer[base + 0] = if (t.centerX.isFinite()) t.centerX else 0.5f
                outBuffer[base + 1] = if (t.centerY.isFinite()) t.centerY else 0.5f
                outBuffer[base + 2] = if (t.scaleX.isFinite()) t.scaleX.coerceIn(0.05f, 8.0f) else 1.0f
                outBuffer[base + 3] = if (t.scaleY.isFinite()) t.scaleY.coerceIn(0.05f, 8.0f) else 1.0f
                outBuffer[base + 4] = if (t.rotationRad.isFinite()) t.rotationRad else 0.0f
                outBuffer[base + 5] = cropL
                outBuffer[base + 6] = cropT
                outBuffer[base + 7] = cropR
                outBuffer[base + 8] = cropB
                outBuffer[base + 9] = sanitizeUnit(t.opacity, 1.0f)
                outBuffer[base + 10] = if (t.visible) 1.0f else 0.0f
            }
        }
    }

    private fun alignEven(value: Int): Int = ((value + 1) and 1.inv()).coerceAtLeast(2)

    private fun sanitizeUnit(v: Float, fallback: Float): Float =
        if (v.isFinite()) v.coerceIn(0.0f, 1.0f) else fallback

    // Safe Kotlin wrappers over Phase D JNI exports

    fun initGl(shortSideCapPx: Int, outOesTexIds: IntArray): Boolean {
        if (outOesTexIds.size < MAX_SLOTS) return false
        val handle = NativeEngineBridge.acquireSessionHandle()
        if (handle == 0L) return false
        return try { nativeInitGl(handle, shortSideCapPx, outOesTexIds) } catch (_: Throwable) { false }
    }

    fun resizeGl(viewWidth: Int, viewHeight: Int, shortSideCapPx: Int) {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeResizeGl(handle, viewWidth, viewHeight, shortSideCapPx) } catch (_: Throwable) {}
    }

    fun attachSlotSurfaceTexture(slotIndex: Int, surfaceTexture: SurfaceTexture?): Boolean {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return false
        return try {
            nativeAttachSlotSurfaceTexture(handle, slotIndex, surfaceTexture)
        } catch (_: Throwable) {
            false
        }
    }

    fun updateLayerTransforms(packedTransforms: FloatArray, slotCount: Int = MAX_SLOTS) {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeUpdateLayerTransforms(handle, packedTransforms, slotCount) } catch (_: Throwable) {}
    }

    fun renderFrame() {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeRenderFrame(handle) } catch (_: Throwable) {}
    }

    fun releaseGl() {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeReleaseGl(handle) } catch (_: Throwable) {}
    }

    fun markSlotFrameAvailable(slotIndex: Int) {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return
        try { nativeMarkSlotFrameAvailable(handle, slotIndex) } catch (_: Throwable) {}
    }

    fun hasFirstMainFrame(): Boolean {
        val handle = NativeEngineBridge.currentSessionHandle()
        if (handle == 0L) return false
        return try { nativeHasFirstMainFrame(handle) } catch (_: Throwable) { false }
    }

    private external fun nativeInitGl(handle: Long, shortSideCapPx: Int, outOesTexIds: IntArray): Boolean
    private external fun nativeResizeGl(handle: Long, viewWidth: Int, viewHeight: Int, shortSideCapPx: Int)
    private external fun nativeAttachSlotSurfaceTexture(
        handle: Long,
        slotIndex: Int,
        surfaceTexture: SurfaceTexture?
    ): Boolean
    private external fun nativeUpdateLayerTransforms(handle: Long, packedTransforms: FloatArray, slotCount: Int)
    private external fun nativeRenderFrame(handle: Long)
    private external fun nativeReleaseGl(handle: Long)
    private external fun nativeMarkSlotFrameAvailable(handle: Long, slotIndex: Int)
    private external fun nativeHasFirstMainFrame(handle: Long): Boolean
}
