package com.flowcut.app.engine.perf

import android.content.ComponentCallbacks2
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Deterministic application-wide memory pressure severity ladder.
 */
enum class MemoryPressureLevel {
    /** Early pressure: gently shed non-essential cache headroom. */
    SOFT,
    /** Backgrounded or low-memory pressure: reclaim majority of cached GPU/RAM buffers. */
    AGGRESSIVE,
    /** Critical OOM imminent: drop all non-essential/inactive caches while protecting active frame. */
    EMERGENCY
}

/**
 * Lightweight callback implemented by GPU/RAM caches and pools to participate in unified
 * memory pressure trimming without tight coupling to Activity/ViewModel lifecycles.
 *
 * Implementations MUST be thread-safe and MUST NEVER invoke OpenGL ES calls directly off the
 * GL thread (defer GL deletions to the next GL tick instead).
 */
fun interface MemoryTrimParticipant {
    fun onMemoryPressure(level: MemoryPressureLevel)
}

/**
 * Central coordinator that maps Android [ComponentCallbacks2.onTrimMemory] signals onto
 * deterministic [MemoryPressureLevel] tiers and dispatches them safely to all registered
 * [MemoryTrimParticipant] subsystems.
 */
object MemoryPressureCoordinator {

    private val registrationLock = Any()
    private val participants = CopyOnWriteArrayList<MemoryTrimParticipant>()

    /**
     * Maps an Android [ComponentCallbacks2] trim level constant to a [MemoryPressureLevel],
     * or `null` if the level does not represent actionable memory pressure.
     */
    fun mapTrimLevel(androidTrimLevel: Int): MemoryPressureLevel? = when (androidTrimLevel) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> MemoryPressureLevel.SOFT
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> MemoryPressureLevel.AGGRESSIVE
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
        ComponentCallbacks2.TRIM_MEMORY_MODERATE,
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> MemoryPressureLevel.EMERGENCY
        else -> if (androidTrimLevel > ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            MemoryPressureLevel.EMERGENCY
        } else {
            null
        }
    }

    /**
     * Registers [participant] if not already registered (by reference identity).
     */
    fun register(participant: MemoryTrimParticipant) {
        synchronized(registrationLock) {
            for (existing in participants) {
                if (existing === participant) return
            }
            participants.add(participant)
        }
    }

    /**
     * Unregisters [participant] (by reference identity). Safe to call multiple times.
     */
    fun unregister(participant: MemoryTrimParticipant) {
        synchronized(registrationLock) {
            val iterator = participants.iterator()
            var removed = false
            while (iterator.hasNext()) {
                if (iterator.next() === participant) {
                    participants.remove(participant)
                    removed = true
                    break
                }
            }
            if (!removed) {
                participants.remove(participant)
            }
        }
    }

    /**
     * Maps [androidTrimLevel] and dispatches the resulting [MemoryPressureLevel] to all
     * registered participants. Returns the dispatched level, or `null` if no dispatch occurred.
     */
    fun dispatchTrimMemory(androidTrimLevel: Int): MemoryPressureLevel? {
        val level = mapTrimLevel(androidTrimLevel) ?: return null
        dispatchPressure(level)
        return level
    }

    /**
     * Directly dispatches [level] to all registered participants, isolating any individual
     * participant failure so remaining subsystems always reclaim memory.
     */
    fun dispatchPressure(level: MemoryPressureLevel) {
        if (level == MemoryPressureLevel.EMERGENCY) {
            DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.REPEATED_EMERGENCY_MEMORY_PRESSURE)
        }
        for (participant in participants) {
            try {
                participant.onMemoryPressure(level)
            } catch (_: Throwable) {
                // Isolate participant errors so one cache cannot block others from freeing memory.
            }
        }
    }

    fun participantCount(): Int = participants.size

    internal fun clearParticipantsForTesting() {
        synchronized(registrationLock) {
            participants.clear()
        }
    }
}
