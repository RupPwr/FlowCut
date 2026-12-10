package com.flowcut.app.engine.perf

import com.flowcut.app.ui.media.ThumbnailCapabilityPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RuntimeQuirkLearnerTest {

    @Before
    fun setUp() {
        DeviceCapabilityStore.resetToDefault()
    }

    @After
    fun tearDown() {
        DeviceCapabilityStore.resetToDefault()
    }

    private fun unknownHighEndProfile(): DeviceProfile = DeviceProfile(
        sdk = 34,
        totalRamMb = 12288L,
        isLowRam = false,
        mediaPerfClass = 34,
        hwAvcEnc1080p60 = true,
        hwAvcDecInstances = 8,
        cpuCores = 8,
        is64Bit = true,
        hw1440pEnc = true,
        hw4kEnc = true,
        gpuTier = GpuTier.HIGH,
        manufacturer = "UnknownOEM",
        brand = "UnknownBrand",
        hardware = "unknown_soc",
        board = "unknown_board",
        socModel = "FUTURE_SOC_999"
    )

    @Test
    fun singleFailureDoesNotPromote_secondFailurePromotesAndUpdatesStoreLive() {
        val store = InMemoryRuntimeQuirkStore()
        val learner = RuntimeQuirkLearner(store = store, environmentSignature = "fp1|100", clockMs = { 1_000L })
        DeviceCapabilityStore.updateProfile(unknownHighEndProfile())
        DeviceCapabilityStore.attachQuirkLearner(learner)

        val v0 = DeviceCapabilityStore.version
        assertFalse(DeviceCapabilityStore.currentQuirks().disableOperatingRateKey)
        assertFalse(DeviceCapabilityStore.currentQuirks().preferSoftwareMainDecode)

        // 1st failure: below threshold (2), must NOT activate quirk.
        assertFalse(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.OPERATING_RATE_CONFIGURE_FAILURE))
        assertFalse(DeviceCapabilityStore.currentQuirks().disableOperatingRateKey)
        assertEquals(v0, DeviceCapabilityStore.version)

        // 2nd failure: reaches threshold, promotes quirk and refreshes DeviceCapabilityStore live.
        assertTrue(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.OPERATING_RATE_CONFIGURE_FAILURE))
        assertTrue(DeviceCapabilityStore.currentQuirks().disableOperatingRateKey)
        assertTrue(DeviceCapabilityStore.version > v0)

        // Same for MAIN_HW_DECODE_STALL, PIP_HW_DECODE_STALL, SUSTAINED_SEVERE_PREVIEW_JANK, EMERGENCY_MEM
        assertFalse(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.MAIN_HW_DECODE_STALL))
        assertTrue(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.MAIN_HW_DECODE_STALL))
        assertTrue(DeviceCapabilityStore.currentQuirks().preferSoftwareMainDecode)

        assertFalse(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.SUSTAINED_SEVERE_PREVIEW_JANK))
        assertTrue(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.SUSTAINED_SEVERE_PREVIEW_JANK))
        assertEquals(540, DeviceCapabilityStore.currentQuirks().previewResolutionCap)
        assertEquals(540, PreviewAdaptivePolicy.resolvePreviewSurfaceShortSidePx(DeviceCapabilityStore.currentMatrix()))

        assertFalse(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.REPEATED_EMERGENCY_MEMORY_PRESSURE))
        assertTrue(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.REPEATED_EMERGENCY_MEMORY_PRESSURE))
        assertTrue(DeviceCapabilityStore.currentQuirks().conservativeThumbnailBudget)
        val thumbProfile = ThumbnailCapabilityPolicy.resolve(DeviceCapabilityStore.currentMatrix())
        assertTrue(thumbProfile.maxMemEntries <= 96)
        assertEquals(1, thumbProfile.maxDecodeWorkers)
    }

    @Test
    fun mergeRules_booleansCombineWithOr_numericCapsTakeSaferMinimum() {
        val staticQuirks = DeviceQuirks(
            isSingleVpuChipset = false,
            disableOperatingRateKey = true,
            preferSoftwarePipDecode = false,
            requireMacroblock16Alignment = false,
            maxSafeExportHeight = 1440,
            previewResolutionCap = 640,
            maxSafeConcurrentPipCap = 2
        )
        val learned = LearnedQuirks(
            disableOperatingRateKey = false,
            preferSoftwareMainDecode = true,
            previewResolutionCap = 540,
            preferSoftwarePipDecode = true,
            requireMacroblock16Alignment = true,
            maxSafeConcurrentPipCap = 1,
            conservativeThumbnailBudget = true,
            maxSafeExportHeightCap = 1080
        )

        val merged = staticQuirks.mergeWith(learned)
        assertTrue(merged.disableOperatingRateKey)     // true || false
        assertTrue(merged.preferSoftwarePipDecode)     // false || true
        assertTrue(merged.requireMacroblock16Alignment)// false || true
        assertTrue(merged.preferSoftwareMainDecode)    // false || true
        assertTrue(merged.conservativeThumbnailBudget) // false || true
        assertEquals(1080, merged.maxSafeExportHeight) // min(1440, 1080)
        assertEquals(540, merged.previewResolutionCap) // min(640, 540)
        assertEquals(1, merged.maxSafeConcurrentPipCap)// min(2, 1)

        // When static cap is already stricter than learned cap, static wins.
        val stricterStatic = staticQuirks.copy(maxSafeExportHeight = 1080)
        val looserLearned = LearnedQuirks(maxSafeExportHeightCap = 1440)
        assertEquals(1080, stricterStatic.mergeWith(looserLearned).maxSafeExportHeight)
    }

    @Test
    fun exportResolutionStepDown_2160To1440To1080_andResetAllLearnedQuirks() {
        val store = InMemoryRuntimeQuirkStore()
        val learner = RuntimeQuirkLearner(store = store, environmentSignature = "fp1|100", clockMs = { 5_000L })
        DeviceCapabilityStore.updateProfile(unknownHighEndProfile())
        DeviceCapabilityStore.attachQuirkLearner(learner)

        assertEquals(2160, DeviceCapabilityStore.currentMatrix().maxSafeExportResolution)

        // 1st 2160p failure does not downgrade
        assertFalse(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.HW_EXPORT_RESOLUTION_FAILURE(2160)))
        assertEquals(2160, DeviceCapabilityStore.currentMatrix().maxSafeExportResolution)

        // 2nd 2160p failure steps down 2160 -> 1440
        assertTrue(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.HW_EXPORT_RESOLUTION_FAILURE(2160)))
        assertEquals(1440, DeviceCapabilityStore.currentQuirks().maxSafeExportHeight)
        assertEquals(1440, DeviceCapabilityStore.currentMatrix().maxSafeExportResolution)

        // 2 failures at 1440p step down 1440 -> 1080
        assertFalse(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.HW_EXPORT_RESOLUTION_FAILURE(1440)))
        assertTrue(DeviceCapabilityStore.recordRuntimeFailure(RuntimeFailureSignal.HW_EXPORT_RESOLUTION_FAILURE(1440)))
        assertEquals(1080, DeviceCapabilityStore.currentQuirks().maxSafeExportHeight)
        assertEquals(1080, DeviceCapabilityStore.currentMatrix().maxSafeExportResolution)

        // Explicit reset restores full capability immediately
        DeviceCapabilityStore.resetLearnedQuirks()
        assertNull(DeviceCapabilityStore.currentQuirks().maxSafeExportHeight)
        assertEquals(2160, DeviceCapabilityStore.currentMatrix().maxSafeExportResolution)
    }

    @Suppress("DEPRECATION")
    @Test
    fun environmentSignatureChange_and30DayTtlExpiry_autoResetLearnedQuirks() {
        val store = InMemoryRuntimeQuirkStore()
        var nowMs = 10_000L
        val learner1 = RuntimeQuirkLearner(
            store = store,
            environmentSignature = "android14_fp|100",
            clockMs = { nowMs }
        )
        learner1.recordSignal(RuntimeFailureSignal.PROXY_ENCODE_ALIGNMENT_OR_STALL)
        learner1.recordSignal(RuntimeFailureSignal.PROXY_ENCODE_ALIGNMENT_OR_STALL)
        assertTrue(learner1.currentLearnedQuirks().requireMacroblock16Alignment)
        assertTrue(learner1.currentLearnedQuirks().preferSoftwarePipDecode)

        // Same environment before 30-day TTL -> persisted quirks remain active.
        nowMs += 10L * 24L * 60L * 60L * 1000L
        val learnerSameEnv = RuntimeQuirkLearner(
            store = store,
            environmentSignature = "android14_fp|100",
            clockMs = { nowMs }
        )
        assertTrue(learnerSameEnv.currentLearnedQuirks().requireMacroblock16Alignment)

        // Advance past 30-day TTL -> automatically expires back to neutral.
        nowMs += 25L * 24L * 60L * 60L * 1000L
        assertFalse(learnerSameEnv.currentLearnedQuirks().requireMacroblock16Alignment)
        assertFalse(learnerSameEnv.currentLearnedQuirks().preferSoftwarePipDecode)

        // Re-learn, then simulate OS/app update (signature changes) -> auto-wipes cleanly.
        learnerSameEnv.recordSignal(RuntimeFailureSignal.MULTI_PIP_CONTENTION)
        learnerSameEnv.recordSignal(RuntimeFailureSignal.MULTI_PIP_CONTENTION)
        assertEquals(1, learnerSameEnv.currentLearnedQuirks().maxSafeConcurrentPipCap)

        val learnerAfterOsUpdate = RuntimeQuirkLearner(
            store = store,
            environmentSignature = "android15_fp|101",
            clockMs = { nowMs }
        )
        assertNull(learnerAfterOsUpdate.currentLearnedQuirks().maxSafeConcurrentPipCap)
        assertEquals(0, learnerAfterOsUpdate.failureCount(RuntimeFailureSignal.MULTI_PIP_CONTENTION))
    }

    @Test
    fun qualityGovernor_reportsSustainedSevereJank_oncePerSession() {
        var reportedCount = 0
        val governor = QualityGovernor(
            sustainedSevereJankMs = 10_000L,
            onSustainedSevereJank = { reportedCount++ }
        )
        // Drops immediately to MINIMAL at t=0
        governor.update(0L, false, false, Float.NaN, 50f, false, FrameBudgetPressure.SEVERE_JANK)
        assertEquals(0, reportedCount)

        // Still severe at t=9_000ms -> not yet sustained
        governor.update(9_000L, false, false, Float.NaN, 50f, false, FrameBudgetPressure.SEVERE_JANK)
        assertEquals(0, reportedCount)

        // Persists at t=10_500ms -> fires once
        governor.update(10_500L, false, false, Float.NaN, 50f, false, FrameBudgetPressure.SEVERE_JANK)
        assertEquals(1, reportedCount)

        // Continues at t=30_000ms -> still at most once per session
        governor.update(30_000L, false, false, Float.NaN, 50f, false, FrameBudgetPressure.SEVERE_JANK)
        assertEquals(1, reportedCount)
    }

    @Test
    fun nativeQuirkTelemetrySync_promotesCppCountersIntoPersistentLearnerAcrossRestarts() {
        val store = InMemoryRuntimeQuirkStore()
        val learner1 = RuntimeQuirkLearner(store = store, environmentSignature = "fp_cpp|200", clockMs = { 5_000L })
        DeviceCapabilityStore.updateProfile(unknownHighEndProfile())
        DeviceCapabilityStore.attachQuirkLearner(learner1)

        var syncToCppCalls = 0
        val sync = com.flowcut.app.engine.nativeengine.NativeQuirkTelemetrySync(
            recordSignal = DeviceCapabilityStore::recordRuntimeFailure,
            onPromoted = { syncToCppCalls++ }
        )

        // 1st C++ operating-rate & main/pip failure poll: count=1 each -> NOT promoted yet
        val ingested1 = sync.ingestMetrics(
            com.flowcut.app.engine.nativeengine.NativePerfMetrics(
                quirkOpRateFailures = 1,
                quirkMainHwFailures = 1,
                quirkPipHwFailures = 1
            )
        )
        assertEquals(3, ingested1)
        assertEquals(0, syncToCppCalls)
        assertFalse(DeviceCapabilityStore.currentQuirks().disableOperatingRateKey)
        assertFalse(DeviceCapabilityStore.currentQuirks().preferSoftwareMainDecode)
        assertFalse(DeviceCapabilityStore.currentQuirks().preferSoftwarePipDecode)

        // Redundant duplicate poll with same counts -> 0 new events ingested
        assertEquals(
            0,
            sync.ingestMetrics(
                com.flowcut.app.engine.nativeengine.NativePerfMetrics(
                    quirkOpRateFailures = 1,
                    quirkMainHwFailures = 1,
                    quirkPipHwFailures = 1
                )
            )
        )

        // 2nd fault occurrence in C++ -> reaches promotion threshold (2), persists & syncs back to C++
        val ingested2 = sync.ingestMetrics(
            com.flowcut.app.engine.nativeengine.NativePerfMetrics(
                quirkOpRateFailures = 2,
                quirkMainHwFailures = 2,
                quirkPipHwFailures = 2
            )
        )
        assertEquals(3, ingested2)
        assertEquals(1, syncToCppCalls)
        assertTrue(DeviceCapabilityStore.currentQuirks().disableOperatingRateKey)
        assertTrue(DeviceCapabilityStore.currentQuirks().preferSoftwareMainDecode)
        assertTrue(DeviceCapabilityStore.currentQuirks().preferSoftwarePipDecode)

        // Simulated cold process restart: new RuntimeQuirkLearner over same store restores overrides
        val learnerAfterRestart = RuntimeQuirkLearner(
            store = store,
            environmentSignature = "fp_cpp|200",
            clockMs = { 10_000L }
        )
        assertTrue(learnerAfterRestart.currentLearnedQuirks().disableOperatingRateKey)
        assertTrue(learnerAfterRestart.currentLearnedQuirks().preferSoftwareMainDecode)
        assertTrue(learnerAfterRestart.currentLearnedQuirks().preferSoftwarePipDecode)
    }
}
