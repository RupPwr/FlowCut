package com.flowcut.app.engine.gl

import android.opengl.GLES30
import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.DeviceTier
import com.flowcut.app.engine.perf.MemoryPressureLevel
import com.flowcut.app.engine.perf.MemoryTrimParticipant
import java.util.concurrent.atomic.AtomicInteger

/** Pooled OpenGL ES 3.0 FBO + RGBA8 texture pair with in-place LRU stamp (0-alloc reuse). */
data class PooledFbo(
    val fboId: Int,
    val textureId: Int,
    val width: Int,
    val height: Int
) {
    val estimatedBytes: Long get() = width.toLong() * height.toLong() * 4L
    internal var lastReleasedSeq: Long = 0L
}

/** Injectable GL allocation backend (defaults to [Gles30BufferOps], fakeable for JVM tests). */
interface GlBufferOps {
    fun createFboAndTexture(width: Int, height: Int): PooledFbo?
    fun deleteFboAndTexture(fbo: PooledFbo)
}

/** Production OpenGL ES 3.0 RGBA8 FBO + texture creator preserving the caller's bound FBO. */
object Gles30BufferOps : GlBufferOps {
    override fun createFboAndTexture(width: Int, height: Int): PooledFbo? {
        if (width <= 0 || height <= 0) return null
        val savedFbo = IntArray(1)
        val fboIds = IntArray(1)
        val texIds = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, savedFbo, 0)
        GLES30.glGenFramebuffers(1, fboIds, 0)
        GLES30.glGenTextures(1, texIds, 0)
        val fboId = fboIds[0]
        val texId = texIds[0]
        if (fboId == 0 || texId == 0) {
            if (fboId != 0) GLES30.glDeleteFramebuffers(1, fboIds, 0)
            if (texId != 0) GLES30.glDeleteTextures(1, texIds, 0)
            return null
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texId, 0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, savedFbo[0])

        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glDeleteFramebuffers(1, fboIds, 0)
            GLES30.glDeleteTextures(1, texIds, 0)
            return null
        }
        return PooledFbo(fboId = fboId, textureId = texId, width = width, height = height)
    }

    override fun deleteFboAndTexture(fbo: PooledFbo) {
        val ids = IntArray(1)
        if (fbo.fboId != 0) {
            ids[0] = fbo.fboId
            GLES30.glDeleteFramebuffers(1, ids, 0)
        }
        if (fbo.textureId != 0) {
            ids[0] = fbo.textureId
            GLES30.glDeleteTextures(1, ids, 0)
        }
    }
}

/**
 * Bounded OpenGL ES 3.0 FBO + RGBA8 texture pool with matrix-derived GPU byte budget,
 * LRU eviction, zero-allocation steady-state reuse, context-loss safety, and thread-safe
 * deferred memory-pressure trimming. All mutating methods except [onMemoryPressure] must
 * run on the owning GL thread.
 */
class GlFrameBufferPool(
    val maxByteBudget: Long = resolveBudgetBytes(DeviceCapabilityStore.currentMatrix()),
    private val glOps: GlBufferOps = Gles30BufferOps
) : MemoryTrimParticipant {

    private val idle = ArrayList<PooledFbo>(12)
    private val inUse = ArrayList<PooledFbo>(12)
    private var releaseSeq = 0L
    private val pendingTrimFractionBits = AtomicInteger(NO_PENDING_TRIM)

    var idleBytes: Long = 0L
        private set
    var inUseBytes: Long = 0L
        private set
    val totalTrackedBytes: Long get() = idleBytes + inUseBytes
    val idleCount: Int get() = idle.size
    val inUseCount: Int get() = inUse.size
    var reuseHitCount: Long = 0L
        private set
    var allocationCount: Long = 0L
        private set

    /** Thread-safe pressure signal; never issues GL calls directly off the GL thread. */
    override fun onMemoryPressure(level: MemoryPressureLevel) {
        val requestedFraction = when (level) {
            MemoryPressureLevel.SOFT -> 0.5f
            MemoryPressureLevel.AGGRESSIVE,
            MemoryPressureLevel.EMERGENCY -> 0.0f
        }
        while (true) {
            val currentBits = pendingTrimFractionBits.get()
            val next = if (currentBits == NO_PENDING_TRIM) {
                requestedFraction
            } else {
                minOf(Float.fromBits(currentBits), requestedFraction)
            }
            if (pendingTrimFractionBits.compareAndSet(currentBits, next.toRawBits())) break
        }
    }

    /** Applies any deferred off-thread memory trim on the GL thread (0-alloc when idle). */
    fun drainPendingTrimOnGlThread() {
        val bits = pendingTrimFractionBits.getAndSet(NO_PENDING_TRIM)
        if (bits == NO_PENDING_TRIM) return
        val fraction = Float.fromBits(bits)
        if (fraction <= 0.0f) trimUnused() else trimToFraction(fraction)
    }

    fun acquire(width: Int, height: Int): PooledFbo? {
        if (width <= 0 || height <= 0) return null
        drainPendingTrimOnGlThread()

        for (i in idle.size - 1 downTo 0) {
            val candidate = idle[i]
            if (candidate.width == width && candidate.height == height) {
                removeAtFast(idle, i)
                idleBytes -= candidate.estimatedBytes
                inUse.add(candidate)
                inUseBytes += candidate.estimatedBytes
                reuseHitCount++
                return candidate
            }
        }

        val neededBytes = width.toLong() * height.toLong() * 4L
        evictIdleUntilTotalAtMost((maxByteBudget - neededBytes).coerceAtLeast(0L))
        val created = glOps.createFboAndTexture(width, height) ?: return null
        inUse.add(created)
        inUseBytes += created.estimatedBytes
        allocationCount++
        return created
    }

    fun release(fbo: PooledFbo) {
        val idx = indexOfIdentity(inUse, fbo)
        if (idx < 0) return
        removeAtFast(inUse, idx)
        inUseBytes -= fbo.estimatedBytes
        fbo.lastReleasedSeq = ++releaseSeq
        idle.add(fbo)
        idleBytes += fbo.estimatedBytes
        evictIdleUntilTotalAtMost(maxByteBudget)
    }

    fun trimToFraction(fraction: Float) {
        val targetBytes = (maxByteBudget.toDouble() * fraction.coerceIn(0.0f, 1.0f).toDouble()).toLong()
        evictIdleUntilTotalAtMost(targetBytes)
    }

    fun trimUnused() {
        for (i in idle.size - 1 downTo 0) {
            glOps.deleteFboAndTexture(idle[i])
        }
        idle.clear()
        idleBytes = 0L
    }

    fun releaseAll() {
        pendingTrimFractionBits.set(NO_PENDING_TRIM)
        trimUnused()
        for (i in inUse.size - 1 downTo 0) glOps.deleteFboAndTexture(inUse[i])
        inUse.clear()
        inUseBytes = 0L
    }

    /** Clears tracking on EGL context loss without issuing invalid GL delete calls. */
    fun onContextLost() {
        pendingTrimFractionBits.set(NO_PENDING_TRIM)
        idle.clear()
        inUse.clear()
        idleBytes = 0L
        inUseBytes = 0L
    }

    private fun evictIdleUntilTotalAtMost(targetTotalBytes: Long) {
        while (totalTrackedBytes > targetTotalBytes && idle.isNotEmpty()) {
            var oldestIdx = 0
            var oldestSeq = idle[0].lastReleasedSeq
            for (i in 1 until idle.size) {
                val seq = idle[i].lastReleasedSeq
                if (seq < oldestSeq) {
                    oldestSeq = seq
                    oldestIdx = i
                }
            }
            val victim = removeAtFast(idle, oldestIdx)
            idleBytes -= victim.estimatedBytes
            glOps.deleteFboAndTexture(victim)
        }
    }

    private fun indexOfIdentity(list: ArrayList<PooledFbo>, target: PooledFbo): Int {
        for (i in 0 until list.size) if (list[i] === target) return i
        return -1
    }

    private fun removeAtFast(list: ArrayList<PooledFbo>, index: Int): PooledFbo {
        val lastIdx = list.size - 1
        val removed = list[index]
        if (index != lastIdx) list[index] = list[lastIdx]
        list.removeAt(lastIdx)
        return removed
    }

    companion object {
        private const val MB: Long = 1024L * 1024L
        private const val NO_PENDING_TRIM: Int = Int.MIN_VALUE

        fun resolveBudgetBytes(matrix: DeviceCapabilityMatrix): Long = when (matrix.deviceTier) {
            DeviceTier.ULTRA_LOW -> 8L * MB
            DeviceTier.LOW -> 16L * MB
            DeviceTier.MID -> if (matrix.isSingleVpu) 24L * MB else 32L * MB
            DeviceTier.HIGH -> if (matrix.isSingleVpu) 32L * MB else 64L * MB
            DeviceTier.FLAGSHIP -> 96L * MB
        }
    }
}
