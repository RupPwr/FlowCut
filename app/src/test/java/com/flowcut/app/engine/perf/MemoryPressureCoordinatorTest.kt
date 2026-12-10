package com.flowcut.app.engine.perf

import android.content.ComponentCallbacks2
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
}
