package com.flowcut.app.engine.nativeengine

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.GpuTier
import com.flowcut.app.model.Clip
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Batch 1 unit tests verifying:
 * 1. Native engine default-enabled lock (`USE_NATIVE_ENGINE == true`) & circuit breaker override.
 * 2. Pass 0 thermal pacing defaults to `0ms` and only engages (`4ms`) when thermally throttled.
 * 3. Single-pass direct GPU compositor fast-path predicate (`canUseDirectSinglePass`).
 * 4. Unlimited sequential PiP preservation in Snapshot v5 (no `.take(4)` truncation) and
 *    dynamic interval-graph slot allocation/reclamation across slots `1..4`.
 * 5. Wall-time sleep pacing math across variable playback speeds (0.25x .. 4.0x).
 * 6. Architectural guardrails: Single JNI Gateway (`NativeExportSurfaceTexture` has 0 native
 *    methods) and ProGuard keep rule for `NativeExportSurfaceTexture`.
 */
class NativeBatch1ExportAndSyncTest {

    @Before
    fun setUp() {
        NativeEngineConfig.resetForTesting()
    }

    @After
    fun tearDown() {
        NativeEngineConfig.resetForTesting()
    }

    private fun constrainedProfile() = DeviceProfile(
        sdk = 31,
        totalRamMb = 3072L,
        isLowRam = true,
        mediaPerfClass = 0,
        hwAvcEnc1080p60 = false,
        hwAvcDecInstances = 2,
        cpuCores = 4,
        is64Bit = false,
        hwAvcDecMaxPps = 62_208_000L,
        hwAvcDec4k = false,
        hw4kEnc = false,
        gpuTier = GpuTier.LOW,
        manufacturer = "Xiaomi",
        hardware = "mt6765",
        socModel = "Helio P35"
    )

    private fun sampleHwChoice() = ExportCapabilities.Choice(
        codecName = "c2.mtk.avc.encoder",
        hardware = true,
        width = 1080,
        height = 1920,
        minBps = 500_000,
        maxBps = 60_000_000,
        supportsVbr = true,
        supportedProfile = 8,
        supportedLevel = 4096,
        encodeRotationDegrees = 0,
        displayWidth = 1080,
        displayHeight = 1920
    )

    @Test
    fun nativeEngineConfig_defaultsActiveAndRespectsCircuitBreaker() {
        assertTrue(NativeEngineConfig.USE_NATIVE_ENGINE)
        assertTrue(NativeEngineConfig.isNativeEngineActive())
        assertFalse(NativeEngineConfig.isSafeModeActive())

        NativeEngineCircuitBreaker.trip("export_watchdog_timeout")
        assertTrue(NativeEngineConfig.isNativeEngineActive())
        assertTrue(NativeEngineConfig.isSafeModeActive())

        NativeEngineCircuitBreaker.reset()
        assertTrue(NativeEngineConfig.isNativeEngineActive())
        assertFalse(NativeEngineConfig.isSafeModeActive())
    }

    @Test
    fun pass0ThermalPacing_zeroByDefaultAndEngagesOnlyWhenThermallyThrottled() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)

        val unthrottled = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleHwChoice(),
            requestedBitrateBps = 12_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = constrainedProfile(),
            hasPipLayers = true,
            isThermallyThrottled = false
        )
        assertEquals(0, unthrottled.retryPass)
        assertEquals(0, unthrottled.thermalPaceDelayMs)

        val throttled = NativeExportPolicy.resolvePassConfig(
            spec = spec,
            choice = sampleHwChoice(),
            requestedBitrateBps = 12_000_000,
            allowSoftware = false,
            softwareOnly = false,
            lowMemoryMode = false,
            deviceProfile = constrainedProfile(),
            hasPipLayers = true,
            isThermallyThrottled = true
        )
        assertEquals(0, throttled.retryPass)
        assertEquals(4, throttled.thermalPaceDelayMs)
    }

    @Test
    fun directSinglePassPredicate_enablesOnlyForCleanSingleClipToDefaultFbo() {
        fun check(
            targetFbo: Int = 0,
            hasActiveTransition: Boolean = false,
            colorAdjustNeutral: Boolean = true,
            chromaKeyEnabled: Boolean = false,
            backgroundMode: Int = 0,
            clipFilterPresetId: Int = 0,
            clipFilterIntensity: Float = 0f,
            clipEffectPresetId: Int = 0,
            clipEffectIntensity: Float = 0f,
            hasActiveOverlayEffect: Boolean = false,
            hasActiveVideoOverlay: Boolean = false,
            hasActiveGraphicOverlay: Boolean = false
        ): Boolean = NativeExportPolicy.canUseDirectSinglePass(
            targetFbo = targetFbo,
            hasActiveTransition = hasActiveTransition,
            colorAdjustNeutral = colorAdjustNeutral,
            chromaKeyEnabled = chromaKeyEnabled,
            backgroundMode = backgroundMode,
            clipFilterPresetId = clipFilterPresetId,
            clipFilterIntensity = clipFilterIntensity,
            clipEffectPresetId = clipEffectPresetId,
            clipEffectIntensity = clipEffectIntensity,
            hasActiveOverlayEffect = hasActiveOverlayEffect,
            hasActiveVideoOverlay = hasActiveVideoOverlay,
            hasActiveGraphicOverlay = hasActiveGraphicOverlay
        )

        // Plain clip on black (0), solid color (1), or gradient (3) background -> 1-pass eligible
        assertTrue(check(backgroundMode = 0))
        assertTrue(check(backgroundMode = 1))
        assertTrue(check(backgroundMode = 3))
        // Zero-intensity filter/effect preset is still a no-op -> 1-pass eligible
        assertTrue(check(clipFilterPresetId = 4, clipFilterIntensity = 0.0f))
        assertTrue(check(clipEffectPresetId = 2, clipEffectIntensity = 0.0005f))

        // Any active multi-pass feature must disable direct single-pass cleanly
        assertFalse(check(targetFbo = 7))
        assertFalse(check(hasActiveTransition = true))
        assertFalse(check(colorAdjustNeutral = false))
        assertFalse(check(chromaKeyEnabled = true))
        assertFalse(check(backgroundMode = 2)) // Blur background requires 2-pass blur
        assertFalse(check(clipFilterPresetId = 3, clipFilterIntensity = 0.5f))
        assertFalse(check(clipEffectPresetId = 2, clipEffectIntensity = 0.8f))
        assertFalse(check(hasActiveOverlayEffect = true))
        assertFalse(check(hasActiveVideoOverlay = true))
        assertFalse(check(hasActiveGraphicOverlay = true))
    }

    @Test
    fun snapshotV5AndDynamicPipAllocator_preserveAndScheduleSixSequentialPipsAcrossFourSlots() {
        val mainClip = Clip(
            id = "main_1",
            path = "/movies/main.mp4",
            durationMs = 30_000L,
            width = 1920,
            height = 1080,
            rotation = 0,
            frameRate = 30
        )

        // 6 sequential PiPs (spaced >700ms apart so earlier slots cleanly reclaim)
        val sixSequentialPips = (0 until 6).map { idx ->
            val startUs = idx * 4_000_000L
            OverlayItem(
                id = "pip_seq_$idx",
                type = LayerType.VIDEO,
                laneIndex = 1,
                zIndex = 10 + idx,
                startUs = startUs,
                endUs = startUs + 2_500_000L,
                mediaPath = "/movies/pip_$idx.mp4",
                intrinsicWidth = 1080,
                intrinsicHeight = 1920
            )
        }

        val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 1L,
            clips = listOf(mainClip),
            overlays = sixSequentialPips,
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(mainClip.id to TimeMap(0L, 30_000_000L, 1, 1))
        )

        // All 6 PiPs must be preserved in Snapshot v5 (no legacy .take(4) truncation)
        assertEquals(6, snapshot.overlayClips.size)

        val slots = NativePreviewLayoutMath.assignPipSlots(snapshot.overlayClips)
        assertEquals(6, slots.size)
        assertTrue(
            "Every assigned PiP slot must lie in 1..4",
            slots.values.all { it in 1..NativeVideoLayerSpec.MAX_ACTIVE_PIP }
        )

        // Existing assignments stay stable when re-evaluated without conflicts
        val stableSlots = NativePreviewLayoutMath.assignPipSlots(
            items = snapshot.overlayClips,
            existingAssignments = slots
        )
        assertEquals(slots, stableSlots)

        // 4 simultaneously overlapping PiPs MUST receive 4 distinct slots 1..4,
        // and a 5th PiP starting after their guard window cleanly reuses a freed slot.
        val overlappingFourPlusOne = listOf(
            OverlayItem(
                id = "ov_a", type = LayerType.VIDEO, laneIndex = 1, zIndex = 10,
                startUs = 0L, endUs = 3_000_000L, mediaPath = "/movies/a.mp4",
                intrinsicWidth = 720, intrinsicHeight = 1280
            ),
            OverlayItem(
                id = "ov_b", type = LayerType.VIDEO, laneIndex = 2, zIndex = 11,
                startUs = 500_000L, endUs = 3_500_000L, mediaPath = "/movies/b.mp4",
                intrinsicWidth = 720, intrinsicHeight = 1280
            ),
            OverlayItem(
                id = "ov_c", type = LayerType.VIDEO, laneIndex = 3, zIndex = 12,
                startUs = 1_000_000L, endUs = 4_000_000L, mediaPath = "/movies/c.mp4",
                intrinsicWidth = 720, intrinsicHeight = 1280
            ),
            OverlayItem(
                id = "ov_d", type = LayerType.VIDEO, laneIndex = 4, zIndex = 13,
                startUs = 1_500_000L, endUs = 4_500_000L, mediaPath = "/movies/d.mp4",
                intrinsicWidth = 720, intrinsicHeight = 1280
            ),
            OverlayItem(
                id = "ov_e_after", type = LayerType.VIDEO, laneIndex = 1, zIndex = 14,
                startUs = 4_000_000L, endUs = 7_000_000L, mediaPath = "/movies/e.mp4",
                intrinsicWidth = 720, intrinsicHeight = 1280
            )
        )
        val overlapSnap = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 2L,
            clips = listOf(mainClip),
            overlays = overlappingFourPlusOne,
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(mainClip.id to TimeMap(0L, 30_000_000L, 1, 1))
        )
        assertEquals(5, overlapSnap.overlayClips.size)
        val overlapSlots = NativePreviewLayoutMath.assignPipSlots(overlapSnap.overlayClips)
        val firstFourIds = overlapSnap.overlayClips.take(4).map { it.itemId }
        assertEquals(
            "4 concurrent PiPs must occupy 4 distinct slots",
            setOf(1, 2, 3, 4),
            firstFourIds.map { overlapSlots[it] }.toSet()
        )
        val fifthId = overlapSnap.overlayClips[4].itemId
        val slotA = overlapSlots[firstFourIds[0]]!!
        // ov_a ends at 3.0s (+0.7s guard = 3.7s <= 4.0s start of ov_e_after), so ov_e_after reuses slotA!
        assertEquals(slotA, overlapSlots[fifthId])
        assertNotEquals(overlapSlots[firstFourIds[3]], overlapSlots[fifthId])
    }

    @Test
    fun wallTimeSleepPacing_scalesAccuratelyAcrossSpeedRampsAndClampsBounds() {
        // Within 8ms early margin -> no sleep
        assertEquals(0L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 8_000L, effectiveSpeed = 1.0))
        assertEquals(0L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 4_000L, effectiveSpeed = 0.5))

        // 1.0x speed: 22ms early -> 22ms - 2ms = 20ms wall sleep
        assertEquals(20_000L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 22_000L, effectiveSpeed = 1.0))

        // 2.0x speed: 24ms source-time early = 12ms wall-time -> 12ms - 2ms = 10ms (NOT 22ms!)
        assertEquals(10_000L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 24_000L, effectiveSpeed = 2.0))

        // 4.0x speed: 40ms source-time early = 10ms wall-time -> 10ms - 2ms = 8ms
        assertEquals(8_000L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 40_000L, effectiveSpeed = 4.0))

        // 0.5x slow-mo: 16ms source-time early = 32ms wall-time -> 32ms - 2ms = 30ms
        assertEquals(30_000L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 16_000L, effectiveSpeed = 0.5))

        // 0.25x slow-mo: 20ms source-time early = 80ms wall-time -> clamped to 40ms max
        assertEquals(40_000L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 20_000L, effectiveSpeed = 0.25))

        // Degenerate/zero speed clamps safely to 0.1x and still bounds to 40ms
        assertEquals(40_000L, NativePreviewLayoutMath.computeWallSleepUs(earlySourceUs = 10_000L, effectiveSpeed = 0.0))
    }

    @Test
    fun guardrails_exportSurfaceTextureHasZeroNativeMethodsAndIsKeptInProguard() {
        val nativeMethodCount = NativeExportSurfaceTexture::class.java.declaredMethods
            .count { Modifier.isNative(it.modifiers) }
        assertEquals(
            "NativeExportSurfaceTexture must NOT declare external fun (Single JNI Gateway)",
            0,
            nativeMethodCount
        )

        val appDir = listOf(File("."), File("app")).firstOrNull { File(it, "proguard-rules.pro").isFile }
        assertTrue("Expected proguard-rules.pro to exist", appDir != null)
        val proguardText = File(appDir!!, "proguard-rules.pro").readText()
        assertTrue(
            "ProGuard rules must keep NativeExportSurfaceTexture for C++ JNI callbacks",
            proguardText.contains("NativeExportSurfaceTexture")
        )
    }
}
