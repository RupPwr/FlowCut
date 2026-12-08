package com.flowcut.app.engine.perf

import android.content.ComponentCallbacks2
import com.flowcut.app.engine.gl.GlBufferOps
import com.flowcut.app.engine.gl.GlFrameBufferPool
import com.flowcut.app.engine.gl.PooledFbo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class MemoryPressureCoordinatorTest {

    @Before
    fun setUp() {
        MemoryPressureCoordinator.clearParticipantsForTesting()
    }

    @After
    fun tearDown() {
        MemoryPressureCoordinator.clearParticipantsForTesting()
    }

    @Test
    fun mapsAllAndroidComponentCallbacks2LevelsDeterministically() {
        assertEquals(
            MemoryPressureLevel.SOFT,
            MemoryPressureCoordinator.mapTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        )
        assertEquals(
            MemoryPressureLevel.AGGRESSIVE,
            MemoryPressureCoordinator.mapTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        )
        assertEquals(
            MemoryPressureLevel.AGGRESSIVE,
            MemoryPressureCoordinator.mapTrimLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        )
        assertEquals(
            MemoryPressureLevel.EMERGENCY,
            MemoryPressureCoordinator.mapTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        )
        assertEquals(
            MemoryPressureLevel.EMERGENCY,
            MemoryPressureCoordinator.mapTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        )
        assertEquals(
            MemoryPressureLevel.EMERGENCY,
            MemoryPressureCoordinator.mapTrimLevel(ComponentCallbacks2.TRIM_MEMORY_MODERATE)
        )
        assertEquals(
            MemoryPressureLevel.EMERGENCY,
            MemoryPressureCoordinator.mapTrimLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        )
        assertNull(MemoryPressureCoordinator.mapTrimLevel(0))
        assertNull(MemoryPressureCoordinator.mapTrimLevel(-1))
    }

    @Test
    fun registerDeduplicatesAndUnregisterStopsDelivery() {
        val received = mutableListOf<MemoryPressureLevel>()
        val participant = MemoryTrimParticipant { level -> received.add(level) }

        MemoryPressureCoordinator.register(participant)
        MemoryPressureCoordinator.register(participant) // duplicate ignored
        assertEquals(1, MemoryPressureCoordinator.participantCount())

        val dispatched = MemoryPressureCoordinator.dispatchTrimMemory(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
        )
        assertEquals(MemoryPressureLevel.SOFT, dispatched)
        assertEquals(listOf(MemoryPressureLevel.SOFT), received)

        MemoryPressureCoordinator.unregister(participant)
        assertEquals(0, MemoryPressureCoordinator.participantCount())

        MemoryPressureCoordinator.dispatchTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        assertEquals(listOf(MemoryPressureLevel.SOFT), received)
    }

    @Test
    fun isolatesParticipantExceptionsSoRemainingParticipantsStillTrim() {
        val healthyEvents = mutableListOf<MemoryPressureLevel>()
        val failing = MemoryTrimParticipant { throw IllegalStateException("simulated failure") }
        val healthy = MemoryTrimParticipant { level -> healthyEvents.add(level) }

        MemoryPressureCoordinator.register(failing)
        MemoryPressureCoordinator.register(healthy)

        MemoryPressureCoordinator.dispatchTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        MemoryPressureCoordinator.dispatchTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)

        assertEquals(
            listOf(MemoryPressureLevel.AGGRESSIVE, MemoryPressureLevel.EMERGENCY),
            healthyEvents
        )
    }

    @Test
    fun coordinatorDrivesGlFrameBufferPoolDeferredEvictionSafely() {
        var nextId = 1
        val deleted = mutableListOf<PooledFbo>()
        val fakeOps = object : GlBufferOps {
            override fun createFboAndTexture(width: Int, height: Int): PooledFbo {
                val id = nextId++
                return PooledFbo(id, id + 100, width, height)
            }

            override fun deleteFboAndTexture(fbo: PooledFbo) {
                deleted.add(fbo)
            }
        }

        val pool = GlFrameBufferPool(maxByteBudget = 160_000L, glOps = fakeOps)
        MemoryPressureCoordinator.register(pool)

        val f1 = pool.acquire(100, 100)!!
        val f2 = pool.acquire(100, 100)!!
        pool.release(f1)
        pool.release(f2)

        // Dispatch UI_HIDDEN -> AGGRESSIVE off GL thread: zero immediate GL deletes.
        val level = MemoryPressureCoordinator.dispatchTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(MemoryPressureLevel.AGGRESSIVE, level)
        assertEquals(0, deleted.size)

        // Next GL thread tick drains and evicts all idle FBOs.
        pool.drainPendingTrimOnGlThread()
        assertEquals(2, deleted.size)
        assertEquals(0, pool.idleCount)
    }
}
