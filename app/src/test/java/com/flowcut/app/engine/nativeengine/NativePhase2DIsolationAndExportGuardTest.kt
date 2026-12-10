package com.flowcut.app.engine.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying Phase 2D invariants:
 * 1. Strict mutual exclusion between Legacy Kotlin and Native C++ preview engines.
 * 2. Idempotent `NativeExportSuspendGuard` state machine preserving playhead across export.
 * 3. Safe JVM behavior of `NativeEngineBridge.runFoundationDiagnostics()` and single-gateway JNI methods.
 * 4. `NativeEngineConfig.USE_NATIVE_ENGINE` default remains `false`.
 */
class NativePhase2DIsolationAndExportGuardTest {

    @Test
    fun coexistencePolicy_strictlyMutuallyExclusive() {
        // Legacy mode (default)
        assertEquals(
            ActivePreviewBackend.LEGACY_KOTLIN,
            NativeEngineCoexistencePolicy.resolveActiveBackend(useNativeEngine = false)
        )
        assertTrue(NativeEngineCoexistencePolicy.shouldAllocateLegacyEngine(useNativeEngine = false))
        assertFalse(NativeEngineCoexistencePolicy.shouldAllocateNativeEngine(useNativeEngine = false))

        // Native C++ mode
        assertEquals(
            ActivePreviewBackend.NATIVE_CPP,
            NativeEngineCoexistencePolicy.resolveActiveBackend(useNativeEngine = true)
        )
        assertFalse(NativeEngineCoexistencePolicy.shouldAllocateLegacyEngine(useNativeEngine = true))
        assertTrue(NativeEngineCoexistencePolicy.shouldAllocateNativeEngine(useNativeEngine = true))
    }

    @Test
    fun exportSuspendGuard_preservesPlayheadAndBlocksPlaybackWhileSuspended() {
        val guard = NativeExportSuspendGuard()
        assertFalse(guard.isSuspended)
        assertTrue(guard.canStartPlayback())
        assertEquals(0, guard.suspendCount)
        assertEquals(0, guard.resumeCount)

        // First suspend transitions active -> suspended and latches playhead
        assertTrue(guard.onSuspend(currentPlayheadMs = 14_250L, isCurrentlyPlaying = true))
        assertTrue(guard.isSuspended)
        assertFalse(guard.canStartPlayback())
        assertEquals(14_250L, guard.preservedPlayheadMs)
        assertTrue(guard.wasPlayingBeforeSuspend)
        assertEquals(1, guard.suspendCount)

        // Repeated suspend is idempotent and does not overwrite latched state
        assertFalse(guard.onSuspend(currentPlayheadMs = 0L, isCurrentlyPlaying = false))
        assertEquals(14_250L, guard.preservedPlayheadMs)
        assertTrue(guard.wasPlayingBeforeSuspend)
        assertEquals(1, guard.suspendCount)

        // Resume returns exact preserved playhead and re-enables playback
        val restoredMs = guard.onResume()
        assertEquals(14_250L, restoredMs)
        assertFalse(guard.isSuspended)
        assertTrue(guard.canStartPlayback())
        assertEquals(1, guard.resumeCount)

        // Repeated resume is a safe no-op returning null
        assertNull(guard.onResume())
        assertEquals(1, guard.resumeCount)
    }

    @Test
    fun exportSuspendGuard_clampsNegativePlayheadAndTracksSeekWhileSuspended() {
        val guard = NativeExportSuspendGuard()
        assertTrue(guard.onSuspend(currentPlayheadMs = -500L, isCurrentlyPlaying = false))
        assertEquals(0L, guard.preservedPlayheadMs)

        guard.updatePreservedPlayheadIfSuspended(7_800L)
        assertEquals(7_800L, guard.preservedPlayheadMs)

        // Negative update clamps to 0
        guard.updatePreservedPlayheadIfSuspended(-42L)
        assertEquals(0L, guard.preservedPlayheadMs)

        guard.updatePreservedPlayheadIfSuspended(3_333L)
        assertEquals(3_333L, guard.onResume())

        // Once resumed, updatePreservedPlayheadIfSuspended is ignored
        guard.updatePreservedPlayheadIfSuspended(99_999L)
        assertEquals(3_333L, guard.preservedPlayheadMs)
    }

    @Test
    fun nativeEngineConfig_defaultToggleIsEnabled() {
        NativeEngineConfig.resetForTesting()
        assertTrue(
            "NativeEngineConfig.USE_NATIVE_ENGINE must default to true in Batch 1",
            NativeEngineConfig.USE_NATIVE_ENGINE
        )
    }

    @Test
    fun nativeEngineBridge_exposesPhase2DJniMethodsAndSafeDiagnosticsFallbackOnJvm() {
        val report = NativeEngineBridge.runFoundationDiagnostics()
        assertNotNull(report)
        assertTrue(report.isNotBlank())
        assertTrue("Report must include structured status", report.contains("OVERALL:"))

        val declaredNames = NativeEngineBridge::class.java.declaredMethods.map { it.name }.toSet()
        assertTrue("Missing nativeSuspendForExport", "nativeSuspendForExport" in declaredNames)
        assertTrue("Missing nativeResumeAfterExport", "nativeResumeAfterExport" in declaredNames)
        assertTrue("Missing nativeRunFoundationDiagnostics", "nativeRunFoundationDiagnostics" in declaredNames)
    }
}
