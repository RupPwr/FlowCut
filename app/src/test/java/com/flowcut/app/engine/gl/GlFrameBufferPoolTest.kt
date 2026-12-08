package com.flowcut.app.engine.gl

import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.DeviceQuirks
import com.flowcut.app.engine.perf.GpuTier
import com.flowcut.app.engine.perf.MemoryPressureLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GlFrameBufferPoolTest {

    private class FakeGlBufferOps : GlBufferOps {
        private var nextId = 1
        val created = mutableListOf<PooledFbo>()
        val deleted = mutableListOf<PooledFbo>()
        var failAllocations = false

        override fun createFboAndTexture(width: Int, height: Int): PooledFbo? {
            if (failAllocations) return null
            val id = nextId++
            val fbo = PooledFbo(fboId = id, textureId = id + 1000, width = width, height = height)
            created.add(fbo)
            return fbo
        }

        override fun deleteFboAndTexture(fbo: PooledFbo) {
            deleted.add(fbo)
        }
    }

    @Test
    fun acquireAndReleaseReusesExactMatchWithZeroExtraAllocations() {
        val ops = FakeGlBufferOps()
        val pool = GlFrameBufferPool(maxByteBudget = 16L * 1024 * 1024, glOps = ops)

        val first = pool.acquire(384, 216)
        assertNotNull(first)
        assertEquals(384L * 216L * 4L, first!!.estimatedBytes)
        assertEquals(1, pool.allocationCount)
        assertEquals(0, pool.reuseHitCount)
        assertEquals(first.estimatedBytes, pool.inUseBytes)
        assertEquals(0L, pool.idleBytes)

        pool.release(first)
        assertEquals(0L, pool.inUseBytes)
        assertEquals(first.estimatedBytes, pool.idleBytes)
        assertEquals(1, pool.idleCount)

        val second = pool.acquire(384, 216)
        assertSame(first, second)
        assertEquals(1, pool.allocationCount)
        assertEquals(1, pool.reuseHitCount)
        assertEquals(1, ops.created.size)
        assertTrue(ops.deleted.isEmpty())
    }

    @Test
    fun lruEvictsOldestIdleFboWhenOverBudgetAndNeverEvictsInUse() {
        val ops = FakeGlBufferOps()
        // 100x100 RGBA8 = 40,000 bytes. Budget fits exactly 2 FBOs (80,000 bytes).
        val pool = GlFrameBufferPool(maxByteBudget = 80_000L, glOps = ops)

        val fbo1 = pool.acquire(100, 100)!!
        val fbo2 = pool.acquire(100, 100)!!
        pool.release(fbo1) // oldest released
        pool.release(fbo2) // newer released

        // Acquiring a different size forces eviction of fbo1 (LRU) before creating fbo4.
        val fbo3 = pool.acquire(100, 100)!! // reuses fbo2 (MRU)
        assertSame(fbo2, fbo3)
        val fbo4 = pool.acquire(120, 100)!! // 48,000 bytes -> 40k + 48k > 80k -> evicts fbo1
        assertEquals(1, ops.deleted.size)
        assertSame(fbo1, ops.deleted[0])
        assertEquals(2, pool.inUseCount)
        assertEquals(0, pool.idleCount)

        // Release both: total 88,000 > 80,000 -> oldest released (fbo3) evicted on release of fbo4.
        pool.release(fbo3)
        pool.release(fbo4)
        assertEquals(2, ops.deleted.size)
        assertSame(fbo3, ops.deleted[1])
        assertEquals(fbo4.estimatedBytes, pool.idleBytes)
    }

    @Test
    fun trimToFractionAndTrimUnusedProtectInUseFbos() {
        val ops = FakeGlBufferOps()
        // 4 FBOs of 100x100 = 160,000 bytes total; cap = 160,000 bytes.
        val pool = GlFrameBufferPool(maxByteBudget = 160_000L, glOps = ops)

        val a = pool.acquire(100, 100)!!
        val b = pool.acquire(100, 100)!!
        val c = pool.acquire(100, 100)!!
        val active = pool.acquire(100, 100)!!

        pool.release(a)
        pool.release(b)
        pool.release(c)
        assertEquals(160_000L, pool.totalTrackedBytes)

        // 50% cap = 80,000 bytes -> evicts a & b (oldest idle), keeps c + active.
        pool.trimToFraction(0.5f)
        assertEquals(2, ops.deleted.size)
        assertSame(a, ops.deleted[0])
        assertSame(b, ops.deleted[1])
        assertEquals(1, pool.idleCount)
        assertEquals(1, pool.inUseCount)
        assertEquals(80_000L, pool.totalTrackedBytes)

        // trimUnused evicts c, never touches active.
        pool.trimUnused()
        assertEquals(3, ops.deleted.size)
        assertSame(c, ops.deleted[2])
        assertEquals(0, pool.idleCount)
        assertEquals(1, pool.inUseCount)
    }

    @Test
    fun onContextLostResetsStateWithoutIssuingInvalidGlDeletes() {
        val ops = FakeGlBufferOps()
        val pool = GlFrameBufferPool(maxByteBudget = 1_000_000L, glOps = ops)

        val a = pool.acquire(100, 100)!!
        val b = pool.acquire(200, 200)!!
        pool.release(a)

        pool.onContextLost()
        assertEquals(0, ops.deleted.size)
        assertEquals(0, pool.idleCount)
        assertEquals(0, pool.inUseCount)
        assertEquals(0L, pool.totalTrackedBytes)
        // Releasing stale FBO after context loss is a safe no-op.
        pool.release(b)
        assertEquals(0, pool.idleCount)
    }

    @Test
    fun releaseAllDeletesBothIdleAndInUseFbos() {
        val ops = FakeGlBufferOps()
        val pool = GlFrameBufferPool(maxByteBudget = 1_000_000L, glOps = ops)

        val a = pool.acquire(100, 100)!!
        pool.acquire(200, 200)!!
        pool.release(a)

        pool.releaseAll()
        assertEquals(2, ops.deleted.size)
        assertEquals(0, pool.idleCount)
        assertEquals(0, pool.inUseCount)
        assertEquals(0L, pool.totalTrackedBytes)
    }

    @Test
    fun memoryPressureDefersGlDeletesUntilNextGlThreadTickAndEscalatesSeverity() {
        val ops = FakeGlBufferOps()
        val pool = GlFrameBufferPool(maxByteBudget = 160_000L, glOps = ops)

        val a = pool.acquire(100, 100)!!
        val b = pool.acquire(100, 100)!!
        val c = pool.acquire(100, 100)!!
        val d = pool.acquire(100, 100)!!
        pool.release(a)
        pool.release(b)
        pool.release(c)
        pool.release(d)

        // Off-thread SOFT pressure must NOT call GL deletes immediately.
        pool.onMemoryPressure(MemoryPressureLevel.SOFT)
        assertEquals(0, ops.deleted.size)

        // Drain on GL thread trims idle buffers down to 50% (80,000 bytes -> 2 left).
        pool.drainPendingTrimOnGlThread()
        assertEquals(2, ops.deleted.size)
        assertEquals(80_000L, pool.idleBytes)

        // Escalate SOFT -> EMERGENCY before draining: stricter level wins and evicts all idle.
        pool.onMemoryPressure(MemoryPressureLevel.SOFT)
        pool.onMemoryPressure(MemoryPressureLevel.EMERGENCY)
        assertEquals(2, ops.deleted.size)

        pool.drainPendingTrimOnGlThread()
        assertEquals(4, ops.deleted.size)
        assertEquals(0, pool.idleCount)
        assertEquals(0L, pool.idleBytes)
    }

    @Test
    fun dynamicBudgetScalesWithDeviceCapabilityMatrixTiers() {
        val ultraLow = DeviceCapabilityMatrix.resolve(
            DeviceProfile(
                sdk = 30, totalRamMb = 2048L, isLowRam = true, mediaPerfClass = 0,
                hwAvcEnc1080p60 = false, hwAvcDecInstances = 2
            ),
            DeviceQuirks.NONE
        )
        val low = DeviceCapabilityMatrix.resolve(
            DeviceProfile(
                sdk = 30, totalRamMb = 3072L, isLowRam = false, mediaPerfClass = 0,
                hwAvcEnc1080p60 = false, hwAvcDecInstances = 3
            ),
            DeviceQuirks.NONE
        )
        val midSingleVpu = DeviceCapabilityMatrix.resolve(
            DeviceProfile(
                sdk = 31, totalRamMb = 6000L, isLowRam = false, mediaPerfClass = 0,
                hwAvcEnc1080p60 = true, hwAvcDecInstances = 4
            ),
            DeviceQuirks(isSingleVpuChipset = true)
        )
        val mid = DeviceCapabilityMatrix.resolve(
            DeviceProfile(
                sdk = 31, totalRamMb = 4096L, isLowRam = false, mediaPerfClass = 0,
                hwAvcEnc1080p60 = true, hwAvcDecInstances = 4
            ),
            DeviceQuirks.NONE
        )
        val high = DeviceCapabilityMatrix.resolve(
            DeviceProfile(
                sdk = 33, totalRamMb = 6144L, isLowRam = false, mediaPerfClass = 0,
                hwAvcEnc1080p60 = true, hwAvcDecInstances = 6, cpuCores = 8, is64Bit = true,
                gpuTier = GpuTier.HIGH
            ),
            DeviceQuirks.NONE
        )
        val flagship = DeviceCapabilityMatrix.resolve(
            DeviceProfile(
                sdk = 34, totalRamMb = 12288L, isLowRam = false, mediaPerfClass = 34,
                hwAvcEnc1080p60 = true, hwAvcDecInstances = 16, cpuCores = 8, is64Bit = true,
                hw4kEnc = true, gpuTier = GpuTier.HIGH
            ),
            DeviceQuirks.NONE
        )

        val bUltraLow = GlFrameBufferPool.resolveBudgetBytes(ultraLow)
        val bLow = GlFrameBufferPool.resolveBudgetBytes(low)
        val bMidSingle = GlFrameBufferPool.resolveBudgetBytes(midSingleVpu)
        val bMid = GlFrameBufferPool.resolveBudgetBytes(mid)
        val bHigh = GlFrameBufferPool.resolveBudgetBytes(high)
        val bFlagship = GlFrameBufferPool.resolveBudgetBytes(flagship)

        assertTrue(bUltraLow < bLow)
        assertTrue(bLow < bMidSingle)
        assertTrue(bMidSingle < bMid)
        assertTrue(bMid < bHigh)
        assertTrue(bHigh < bFlagship)
    }

    @Test
    fun acquireRejectsInvalidDimensionsAndAllocationFailure() {
        val ops = FakeGlBufferOps()
        val pool = GlFrameBufferPool(maxByteBudget = 1_000_000L, glOps = ops)
        assertNull(pool.acquire(0, 100))
        assertNull(pool.acquire(100, -1))

        ops.failAllocations = true
        assertNull(pool.acquire(64, 64))
        assertEquals(0, pool.inUseCount)
    }
}
