package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.perf.DeviceHardwareIdentity
import com.flowcut.app.engine.perf.DeviceQuirkRegistry
import com.flowcut.app.engine.perf.InMemoryRuntimeQuirkStore
import com.flowcut.app.engine.perf.RuntimeFailureSignal
import com.flowcut.app.engine.perf.RuntimeQuirkLearner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

class NativePhase2CPolicyTest {

    @Test
    fun deviceQuirkRegistry_parityMatchesNativeSocOemAndGpuRules() {
        // Entry-level MediaTek Helio on API 31 -> single-VPU, disable operating rate, SW PiP, MB16
        val helio = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "Xiaomi",
                brand = "Redmi",
                hardware = "mt6768",
                board = "mt6768",
                socModel = "Helio G85",
                glRenderer = "Mali-G52 MC2",
                sdk = 31
            )
        )
        assertTrue(helio.isSingleVpuChipset)
        assertTrue(helio.disableOperatingRateKey)
        assertTrue(helio.preferSoftwarePipDecode)
        assertTrue(helio.requireMacroblock16Alignment)
        assertEquals(1080, helio.maxSafeExportHeight)

        // Unisoc T612 -> single-VPU, disable operating rate, SW PiP, MB16, 1080p export cap
        val unisoc = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "realme",
                brand = "realme",
                hardware = "ums9230",
                board = "ums9230_hulk",
                socModel = "T612",
                glRenderer = "Mali-G57",
                sdk = 33
            )
        )
        assertTrue(unisoc.isSingleVpuChipset)
        assertTrue(unisoc.disableOperatingRateKey)
        assertTrue(unisoc.preferSoftwarePipDecode)
        assertTrue(unisoc.requireMacroblock16Alignment)
        assertEquals(1080, unisoc.maxSafeExportHeight)

        // Samsung Exynos 850 -> single-VPU, disable operating rate, SW PiP, MB16
        val exynosEntry = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "samsung",
                brand = "samsung",
                hardware = "exynos850",
                board = "universal3830",
                socModel = "Exynos 850",
                glRenderer = "Mali-G52",
                sdk = 33
            )
        )
        assertTrue(exynosEntry.isSingleVpuChipset)
        assertTrue(exynosEntry.disableOperatingRateKey)
        assertTrue(exynosEntry.preferSoftwarePipDecode)
        assertTrue(exynosEntry.requireMacroblock16Alignment)

        // Flagship Snapdragon 8 Gen 2 -> zero forced SW quirks
        val flagship = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "Google",
                brand = "google",
                hardware = "kalama",
                board = "kalama",
                socModel = "SM8550",
                glRenderer = "Adreno (TM) 740",
                sdk = 34
            )
        )
        assertFalse(flagship.isSingleVpuChipset)
        assertFalse(flagship.disableOperatingRateKey)
        assertFalse(flagship.preferSoftwarePipDecode)
        assertFalse(flagship.requireMacroblock16Alignment)
        assertEquals(null, flagship.maxSafeExportHeight)
    }

    @Test
    fun runtimeQuirkLearner_promotesHwToSwFallbackAfterTwoStalls() {
        val learner = RuntimeQuirkLearner(
            store = InMemoryRuntimeQuirkStore(),
            environmentSignature = "test_build_fp_1"
        )

        assertFalse(learner.currentLearnedQuirks().preferSoftwareMainDecode)
        assertFalse(learner.recordSignal(RuntimeFailureSignal.MAIN_HW_DECODE_STALL))
        assertFalse(learner.currentLearnedQuirks().preferSoftwareMainDecode)

        // 2nd stall promotes HW -> SW fallback override
        assertTrue(learner.recordSignal(RuntimeFailureSignal.MAIN_HW_DECODE_STALL))
        assertTrue(learner.currentLearnedQuirks().preferSoftwareMainDecode)

        // PiP stall also promotes after 2 hits
        assertFalse(learner.recordSignal(RuntimeFailureSignal.PIP_HW_DECODE_STALL))
        assertTrue(learner.recordSignal(RuntimeFailureSignal.PIP_HW_DECODE_STALL))
        assertTrue(learner.currentLearnedQuirks().preferSoftwarePipDecode)
    }

    @Test
    fun unlimitedAudioMixSpecs_supportTenMixedTracksWithIndependentSpeedsAndFades() {
        val specs = buildList {
            add(
                NativeAudioTrackSpec(
                    fd = 10, timelineStartUs = 0L, timelineEndUs = 6_000_000L,
                    volume = 1.0f, fadeInUs = 250_000L, fadeOutUs = 250_000L,
                    speed = 1.0f, trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN
                )
            )
            repeat(3) { i ->
                add(
                    NativeAudioTrackSpec(
                        fd = 20 + i, timelineStartUs = 500_000L, timelineEndUs = 5_500_000L,
                        volume = 0.7f, fadeInUs = 150_000L, fadeOutUs = 150_000L,
                        speed = 1.5f, trackKind = NativeAudioTrackSpec.TRACK_KIND_PIP
                    )
                )
            }
            repeat(6) { i ->
                add(
                    NativeAudioTrackSpec(
                        fd = 30 + i, timelineStartUs = 0L, timelineEndUs = 6_000_000L,
                        volume = 0.6f, fadeInUs = 500_000L, fadeOutUs = 500_000L,
                        speed = if (i % 2 == 0) 0.5f else 2.0f,
                        trackKind = NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY
                    )
                )
            }
        }

        val sanitized = NativeAudioTrackSpec.sanitizeTrackList(specs)
        assertEquals(10, sanitized.size)
        assertEquals(1, sanitized.count { it.trackKind == NativeAudioTrackSpec.TRACK_KIND_MAIN })
        assertEquals(3, sanitized.count { it.trackKind == NativeAudioTrackSpec.TRACK_KIND_PIP })
        assertEquals(6, sanitized.count { it.trackKind == NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY })
    }

    @Test
    fun singleJniGateway_includesAllPhase2CNativeMethodsAndNoLeaksInOtherClasses() {
        val nativeMethodNames = NativeEngineBridge::class.java.declaredMethods
            .filter { Modifier.isNative(it.modifiers) }
            .map { it.name }
            .toSet()

        assertTrue(nativeMethodNames.contains("nativeSetScrubbing"))
        assertTrue(nativeMethodNames.contains("nativeExtractWaveformPeaks"))
        assertTrue(nativeMethodNames.contains("nativeExtractWaveformPeaksFromPath"))
        assertTrue(nativeMethodNames.contains("nativeConfigureAudioTracks"))
        assertTrue(nativeMethodNames.contains("nativeAttachVideoLayer"))

        assertEquals(0, NativeVideoPoolBridge::class.java.declaredMethods.count { Modifier.isNative(it.modifiers) })
        assertEquals(0, NativePreviewLayoutMath::class.java.declaredMethods.count { Modifier.isNative(it.modifiers) })
        assertEquals(0, NativePreviewController::class.java.declaredMethods.count { Modifier.isNative(it.modifiers) })
        assertEquals(0, NativeTimelineSnapshotMapper::class.java.declaredMethods.count { Modifier.isNative(it.modifiers) })
    }
}
