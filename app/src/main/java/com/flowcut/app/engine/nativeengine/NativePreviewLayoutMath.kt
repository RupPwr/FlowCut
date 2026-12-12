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
 * Pure Kotlin layout/transform math + compatibility wrappers delegating all JNI calls
 * through the single gateway [NativeEngineBridge].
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
        val isConstrainedTier = matrix.isSingleVpu ||
            matrix.deviceTier == DeviceTier.ULTRA_LOW ||
            matrix.deviceTier == DeviceTier.LOW
        val base = if (isConstrainedTier) minOf(reported, 2) else minOf(reported, MAX_SLOTS)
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

    const val PIP_WINDOW_GUARD_US: Long = 700_000L

    /**
     * Dynamically assigns surface slots `1..maxSlots` across any number of timeline PiP video items
     * using interval-graph coloring with a [guardMarginUs] window guard (default 700ms matching
     * `kWindowBehindUs + kWindowAheadUs` in `NativeDecoderPool`).
     *
     * Sequential PiPs (5th, 6th, 10th, ...) automatically reuse slots once earlier PiPs exit the
     * visible window, while preserving existing slot bindings whenever still conflict-free.
     */
    fun assignPipSlots(
        items: List<NativeSnapshotVideoItem>,
        maxSlots: Int = NativeVideoLayerSpec.MAX_ACTIVE_PIP,
        guardMarginUs: Long = PIP_WINDOW_GUARD_US,
        existingAssignments: Map<Int, Int> = emptyMap()
    ): Map<Int, Int> {
        if (items.isEmpty() || maxSlots <= 0) return emptyMap()
        val safeGuard = guardMarginUs.coerceAtLeast(0L)
        val sorted = items.asSequence()
            .filter { !it.isMain && !it.usesStaticTextureCache }
            .sortedWith(
                compareBy<NativeSnapshotVideoItem> { it.timelineStartUs }
                    .thenBy { it.zOrder }
                    .thenBy { it.itemId }
            )
            .toList()
        if (sorted.isEmpty()) return emptyMap()

        val slotFreeAfterUs = LongArray(maxSlots) { Long.MIN_VALUE }
        val assigned = LinkedHashMap<Int, Int>(sorted.size)
        for (item in sorted) {
            val prevSlot = existingAssignments[item.itemId]
            var chosenSlot = -1
            if (prevSlot != null && prevSlot in 1..maxSlots &&
                slotFreeAfterUs[prevSlot - 1] <= item.timelineStartUs
            ) {
                chosenSlot = prevSlot
            } else {
                for (slot in 1..maxSlots) {
                    if (slotFreeAfterUs[slot - 1] <= item.timelineStartUs) {
                        chosenSlot = slot
                        break
                    }
                }
            }
            if (chosenSlot < 0) {
                // More than `maxSlots` PiPs overlap simultaneously: pick slot freeing soonest.
                var bestIdx = 0
                for (i in 1 until maxSlots) {
                    if (slotFreeAfterUs[i] < slotFreeAfterUs[bestIdx]) {
                        bestIdx = i
                    }
                }
                chosenSlot = bestIdx + 1
            }
            val newFreeAfter = item.timelineEndUs + safeGuard
            if (newFreeAfter > slotFreeAfterUs[chosenSlot - 1]) {
                slotFreeAfterUs[chosenSlot - 1] = newFreeAfter
            }
            assigned[item.itemId] = chosenSlot
        }
        return assigned
    }

    /**
     * Converts source-time early lead (`ptsUs - liveTargetUs`) into wall-clock sleep microseconds
     * scaled by effective playback speed (`clipSpeed * masterClockRate`), matching C++
     * `NativeVideoTrackDecoder::computeWallSleepUs`.
     */
    fun computeWallSleepUs(
        earlySourceUs: Long,
        effectiveSpeed: Double,
        earlyMarginUs: Long = 8_000L,
        minLeadUs: Long = 2_000L,
        maxSleepUs: Long = 40_000L
    ): Long {
        if (earlySourceUs <= earlyMarginUs) return 0L
        val safeSpeed = if (effectiveSpeed.isFinite()) effectiveSpeed.coerceAtLeast(0.1) else 1.0
        val wallEarlyUs = kotlin.math.round(earlySourceUs.toDouble() / safeSpeed).toLong()
        return (wallEarlyUs - minLeadUs).coerceIn(0L, maxSleepUs)
    }

    private fun alignEven(value: Int): Int = ((value + 1) and 1.inv()).coerceAtLeast(2)

    private fun sanitizeUnit(v: Float, fallback: Float): Float =
        if (v.isFinite()) v.coerceIn(0.0f, 1.0f) else fallback

    // Safe Kotlin compatibility wrappers delegating through NativeEngineBridge

    fun initGl(
        shortSideCapPx: Int,
        outOesTexIds: IntArray,
        handle: Long = NativeEngineBridge.acquireSessionHandle()
    ): Boolean = NativeEngineBridge.initGl(handle, shortSideCapPx, outOesTexIds)

    fun resizeGl(
        viewWidth: Int,
        viewHeight: Int,
        shortSideCapPx: Int,
        handle: Long = NativeEngineBridge.currentSessionHandle()
    ) {
        NativeEngineBridge.resizeGl(handle, viewWidth, viewHeight, shortSideCapPx)
    }

    fun attachSlotSurfaceTexture(
        slotIndex: Int,
        surfaceTexture: SurfaceTexture?,
        handle: Long = NativeEngineBridge.currentSessionHandle()
    ): Boolean = NativeEngineBridge.attachSlotSurfaceTexture(handle, slotIndex, surfaceTexture)

    fun updateLayerTransforms(
        packedTransforms: FloatArray,
        slotCount: Int = MAX_SLOTS,
        handle: Long = NativeEngineBridge.currentSessionHandle()
    ) {
        NativeEngineBridge.updateLayerTransforms(handle, packedTransforms, slotCount)
    }

    fun renderFrame(handle: Long = NativeEngineBridge.currentSessionHandle()) {
        NativeEngineBridge.renderFrame(handle)
    }

    fun releaseGl(handle: Long = NativeEngineBridge.currentSessionHandle()) {
        NativeEngineBridge.releaseGl(handle)
    }

    fun markSlotFrameAvailable(slotIndex: Int, handle: Long = NativeEngineBridge.currentSessionHandle()) {
        NativeEngineBridge.markSlotFrameAvailable(handle, slotIndex)
    }

    fun hasFirstMainFrame(handle: Long = NativeEngineBridge.currentSessionHandle()): Boolean =
        NativeEngineBridge.hasFirstMainFrame(handle)
}
