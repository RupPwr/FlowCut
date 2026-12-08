package com.flowcut.app.engine.perf

import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCoordinator
import com.flowcut.app.engine.export.ExportDevicePolicy
import com.flowcut.app.engine.export.FailureRecoveryAction
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionGuardTest {

    @Test
    fun isExcluded_triggersAfterTwoCrashes() {
        val store = InMemorySessionGuardStore()
        var nowMs = 1_000_000L
        val guard = SessionGuard(store = store, environmentSignature = "fp1|10", clockMs = { nowMs })
        val specKey = "9x16_1080_30_HIGH_AVC"

        assertFalse(guard.isExcluded(specKey))
        assertEquals(0, guard.failureCount(specKey))

        // Crash 1 (in-flight marker left behind on app restart)
        guard.markExportStart(specKey)
        assertEquals(specKey, guard.recordCrashIfAny())
        assertEquals(1, guard.failureCount(specKey))
        assertFalse("Single crash should not exclude spec yet", guard.isExcluded(specKey))

        // Crash 2
        nowMs += 5_000L
        guard.markExportStart(specKey)
        assertEquals(specKey, guard.recordCrashIfAny())
        assertEquals(2, guard.failureCount(specKey))
        assertTrue("Two crashes must exclude spec", guard.isExcluded(specKey))

        // Subsequent clean launch has no inflight marker and retains exclusion
        assertNull(guard.recordCrashIfAny())
        assertTrue(guard.isExcluded(specKey))
    }

    @Test
    fun isExcluded_triggersOnUnifiedCrashAndStallCounts() {
        val store = InMemorySessionGuardStore()
        val guard = SessionGuard(store = store, environmentSignature = "fp1|10", clockMs = { 5_000L })
        val specKey = "16x9_2160_60_HIGH_HEVC"

        // 1 crash + 1 stall => excluded
        guard.markExportStart(specKey)
        guard.recordCrashIfAny()
        assertFalse(guard.isExcluded(specKey))

        val count = guard.recordStall(specKey)
        assertEquals(2, count)
        assertTrue("1 crash + 1 stall must trigger exclusion", guard.isExcluded(specKey))

        // 2 stalls directly on another spec => excluded
        val stallOnlySpec = "16x9_1440_30_HIGH_AVC"
        assertEquals(1, guard.recordStall(stallOnlySpec))
        assertFalse(guard.isExcluded(stallOnlySpec))
        assertEquals(2, guard.recordStall(stallOnlySpec))
        assertTrue("2 stalls must trigger exclusion", guard.isExcluded(stallOnlySpec))
    }

    @Test
    fun startingRunDoesNotWipePriorFailures_onlyVerifiedSuccessClears() {
        val store = InMemorySessionGuardStore()
        val guard = SessionGuard(store = store, environmentSignature = "fp1|10", clockMs = { 10_000L })
        val specKey = "9x16_1080_60_HIGH_AVC"

        guard.recordStall(specKey)
        assertEquals(1, guard.failureCount(specKey))

        // Starting and ending a run (e.g., cancelled or failed before verification) must NOT reset count.
        guard.markExportStart(specKey)
        guard.markExportEnd()
        assertEquals(1, guard.failureCount(specKey))

        // Re-instantiating SessionGuard on same environment must preserve prior failure count.
        val guardReloaded = SessionGuard(store = store, environmentSignature = "fp1|10", clockMs = { 20_000L })
        assertEquals(1, guardReloaded.failureCount(specKey))

        // Only explicit resetFailures (called after ExportVerifier passes) clears the count.
        guardReloaded.resetFailures(specKey)
        assertEquals(0, guardReloaded.failureCount(specKey))
        assertFalse(guardReloaded.isExcluded(specKey))
    }

    @Test
    fun excludedHwCandidatesAreSkippedInFavorOfSafeFallback() {
        val store = InMemorySessionGuardStore()
        val guard = SessionGuard(store = store, environmentSignature = "fp1|10", clockMs = { 50_000L })

        val reqAvc = OutputSpec(Aspect.R16_9, 1080, 60, Quality.HIGH, OutCodec.AVC)
        val altHevc = reqAvc.copy(codec = OutCodec.HEVC)

        // Exclude primary HW AVC only: HW HEVC should remain first, followed by SW passes.
        guard.recordStall(reqAvc.key())
        guard.recordStall(reqAvc.key())
        assertTrue(guard.isExcluded(reqAvc.key()))

        val partialFiltered = ExportCoordinator.buildEffectiveAttemptPlan(reqAvc, guard::isExcluded)
        assertEquals(5, partialFiltered.size)
        assertEquals(altHevc, partialFiltered[0].spec)
        assertTrue(ExportCoordinator.isHardwareAttempt(partialFiltered[0]))

        // Exclude both HW AVC and HW HEVC: ALL HW passes skipped immediately -> SW-only pass is first!
        guard.recordStall(altHevc.key())
        guard.recordStall(altHevc.key())
        assertTrue(guard.isExcluded(altHevc.key()))

        val swOnlyPlan = ExportCoordinator.buildEffectiveAttemptPlan(reqAvc, guard::isExcluded)
        assertEquals(4, swOnlyPlan.size)
        assertTrue(
            "Every remaining attempt must be a safe software fallback when all HW specs are excluded",
            swOnlyPlan.all { it.softwareOnly && it.allowSoftware }
        )
        assertEquals(reqAvc, swOnlyPlan[0].spec)
        assertFalse(swOnlyPlan[0].lowMemoryMode)
    }

    @Test
    fun environmentChangeAndTtlExpiryResetStaleExclusions() {
        val store = InMemorySessionGuardStore()
        var nowMs = 1_000_000L
        val ttlMs = 10_000L
        val specKey = "9x16_1080_30_HIGH_AVC"

        val guardV1 = SessionGuard(
            store = store,
            environmentSignature = "android13/fpA|100",
            clockMs = { nowMs },
            exclusionTtlMs = ttlMs
        )
        guardV1.recordStall(specKey)
        guardV1.recordStall(specKey)
        assertTrue(guardV1.isExcluded(specKey))

        // Before TTL expires -> still excluded
        nowMs += 9_999L
        assertTrue(guardV1.isExcluded(specKey))

        // Once TTL expires -> exclusion expires cleanly
        nowMs += 1L
        assertFalse(guardV1.isExcluded(specKey))
        assertEquals(0, guardV1.failureCount(specKey))

        // Re-exclude on v1, then simulate OS/app update (new Build.FINGERPRINT / versionCode)
        guardV1.recordStall(specKey)
        guardV1.recordStall(specKey)
        assertTrue(guardV1.isExcluded(specKey))

        val guardV2 = SessionGuard(
            store = store,
            environmentSignature = "android14/fpB|101",
            clockMs = { nowMs },
            exclusionTtlMs = ttlMs
        )
        assertFalse("OS/app update must reset stale exclusions", guardV2.isExcluded(specKey))
        assertEquals(0, guardV2.failureCount(specKey))
    }

    @Test
    fun codecStallExceptionTriggersNextCandidateFallbackWithCleanUserMessage() {
        val stall = CodecStallException(stage = "video_eos_drain", stalledMs = 5200L, codecName = "c2.mtk.avc.encoder")
        assertEquals(
            FailureRecoveryAction.TRY_NEXT_CANDIDATE,
            ExportDevicePolicy.classifyFailureAction(stall)
        )
        val userMessage = ExportCoordinator.formatExportErrorMessage(stall)
        assertTrue(userMessage.contains("too long", ignoreCase = true))
        assertFalse(userMessage.contains("c2.mtk", ignoreCase = true))
        assertFalse(userMessage.contains("Codec", ignoreCase = true))
    }
}
