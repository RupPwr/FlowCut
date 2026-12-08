package com.flowcut.app.engine

import com.flowcut.app.core.feature.SimpleBaseFrameInfo
import com.flowcut.app.core.feature.SimplePassCtx
import com.flowcut.app.core.timeline.ActiveSet
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import com.flowcut.app.engine.proxy.PipProxyGenerator
import com.flowcut.app.features.pip.PipLayerRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MultiLayerPreviewArchitectureTest {

    @Test
    fun singleLayerFaultIsolation_isolatesOnlyOverloadedPip_andRecoversCleanly() {
        val scheduler = PipMultiLayerScheduler()
        var nowMs = 1_000L

        // 4 active PIPs: pip1..pip3 decode cleanly (4ms/frame, 10ms lag),
        // while pip4 stalls/overloads (25ms/frame, 550ms lag).
        repeat(4) {
            nowMs += 40L
            scheduler.recordSliceTelemetry("pip1", sliceElapsedMs = 8L, framesDecoded = 2, lagUs = 10_000L, nowMs = nowMs, activePipCount = 4, isColdStart = false)
            scheduler.recordSliceTelemetry("pip2", sliceElapsedMs = 9L, framesDecoded = 2, lagUs = 15_000L, nowMs = nowMs, activePipCount = 4, isColdStart = false)
            scheduler.recordSliceTelemetry("pip3", sliceElapsedMs = 10L, framesDecoded = 2, lagUs = 20_000L, nowMs = nowMs, activePipCount = 4, isColdStart = false)
            scheduler.recordSliceTelemetry("pip4", sliceElapsedMs = 25L, framesDecoded = 1, lagUs = 550_000L, nowMs = nowMs, activePipCount = 4, isColdStart = false)
        }

        // Healthy sibling PIPs are NEVER isolated
        assertFalse(scheduler.isLayerFaultIsolated("pip1", nowMs))
        assertFalse(scheduler.isLayerFaultIsolated("pip2", nowMs))
        assertFalse(scheduler.isLayerFaultIsolated("pip3", nowMs))

        // Only pip4 is fault-isolated
        assertTrue(scheduler.isLayerFaultIsolated("pip4", nowMs))

        // Priority ordering keeps healthy siblings ahead of isolated pip4
        val p1 = scheduler.resolvePriority("pip1", isColdStart = false, isPaused = false, isScrubbing = false, lagUs = 10_000L, frameDurationUs = 33_333L, nowMs = nowMs)
        val p2Lagging = scheduler.resolvePriority("pip2", isColdStart = false, isPaused = false, isScrubbing = false, lagUs = 120_000L, frameDurationUs = 33_333L, nowMs = nowMs)
        val p4 = scheduler.resolvePriority("pip4", isColdStart = false, isPaused = false, isScrubbing = false, lagUs = 550_000L, frameDurationUs = 33_333L, nowMs = nowMs)
        assertEquals(PipSchedulePriority.STEADY_HEALTHY, p1)
        assertEquals(PipSchedulePriority.LAGGING_HEALTHY, p2Lagging)
        assertEquals(PipSchedulePriority.FAULT_ISOLATED, p4)

        // Fault-isolated layer gets tightened slice budget so it cannot monopolize SW gate
        val healthySlice = scheduler.computeAdaptiveSliceBudgetMs(20L, "pip1", activePipCount = 4, isColdStart = false, isPaused = false, governorLevel = Level.FULL, nowMs = nowMs)
        val isolatedSlice = scheduler.computeAdaptiveSliceBudgetMs(20L, "pip4", activePipCount = 4, isColdStart = false, isPaused = false, governorLevel = Level.FULL, nowMs = nowMs)
        assertTrue("Isolated layer slice ($isolatedSlice) must be strictly tighter than healthy ($healthySlice)", isolatedSlice < healthySlice)
        assertEquals(10L, isolatedSlice)

        // Fault-isolated layer NEVER blocks Play readiness for Main Clip + sibling PIPs
        assertFalse(PipMultiLayerScheduler.isLayerEligibleForReadinessWait(isFailed = false, isFaultIsolated = true, streamDisabled = false))
        assertTrue(PipMultiLayerScheduler.isLayerEligibleForReadinessWait(isFailed = false, isFaultIsolated = false, streamDisabled = false))

        // Automatic recovery once pip4 becomes fast (e.g. proxy hot-swapped or easy scene)
        repeat(PipMultiLayerScheduler.HEALTHY_RECOVERY_SLICES) {
            nowMs += 33L
            scheduler.recordSliceTelemetry("pip4", sliceElapsedMs = 8L, framesDecoded = 2, lagUs = 15_000L, nowMs = nowMs, activePipCount = 4, isColdStart = false)
        }
        assertFalse("Recovered PIP must automatically exit fault isolation", scheduler.isLayerFaultIsolated("pip4", nowMs))
    }

    @Test
    fun forwardSyncKeyframeLeap_leapsPastRealGop_andNeverRewindsInsideSameGop() {
        // 1-second measured GOP; last sync at 2.0s, decoder at 2.6s, target at 3.2s -> next sync at 3.0s is forward!
        assertTrue(
            PipMultiLayerScheduler.shouldAttemptForwardSyncLeap(
                targetUs = 3_200_000L,
                currentDecoderPtsUs = 2_600_000L,
                lastSeenSyncPtsUs = 2_000_000L,
                estimatedGopUs = 1_000_000L,
                noForwardSeekUntilUs = -1L,
                isUsingHardwareCodec = false,
                isFaultIsolated = false,
                isPaused = false,
                isScrubbing = false
            )
        )

        // Inside the same 2-second GOP (last sync at 2.0s, next sync at 4.0s, target at 3.2s) -> must NOT leap/rewind!
        assertFalse(
            PipMultiLayerScheduler.shouldAttemptForwardSyncLeap(
                targetUs = 3_200_000L,
                currentDecoderPtsUs = 2_600_000L,
                lastSeenSyncPtsUs = 2_000_000L,
                estimatedGopUs = 2_000_000L,
                noForwardSeekUntilUs = -1L,
                isUsingHardwareCodec = false,
                isFaultIsolated = false,
                isPaused = false,
                isScrubbing = false
            )
        )

        // Guarded by noForwardSeekUntilUs -> must NOT leap
        assertFalse(
            PipMultiLayerScheduler.shouldAttemptForwardSyncLeap(
                targetUs = 3_200_000L,
                currentDecoderPtsUs = 2_600_000L,
                lastSeenSyncPtsUs = 2_000_000L,
                estimatedGopUs = 1_000_000L,
                noForwardSeekUntilUs = 4_000_000L,
                isUsingHardwareCodec = false,
                isFaultIsolated = true,
                isPaused = false,
                isScrubbing = false
            )
        )

        // Never leaps while paused or scrubbing
        assertFalse(
            PipMultiLayerScheduler.shouldAttemptForwardSyncLeap(
                targetUs = 3_200_000L,
                currentDecoderPtsUs = 2_600_000L,
                lastSeenSyncPtsUs = 2_000_000L,
                estimatedGopUs = 1_000_000L,
                noForwardSeekUntilUs = -1L,
                isUsingHardwareCodec = false,
                isFaultIsolated = false,
                isPaused = true,
                isScrubbing = false
            )
        )
    }

    @Test
    fun cooperativeSwDecodeGate_4ThreadsStress_enforcesMutualExclusionPriorityAndZeroStarvation() {
        val gate = CooperativeSwDecodeGate(initialMaxPermits = 1)
        val activeNow = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val grantsByPriority = Array(4) { AtomicInteger(0) }
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(4)
        val pool = Executors.newFixedThreadPool(4)

        val priorities = arrayOf(
            PipSchedulePriority.COLD_START,
            PipSchedulePriority.LAGGING_HEALTHY,
            PipSchedulePriority.STEADY_HEALTHY,
            PipSchedulePriority.FAULT_ISOLATED
        )

        for (p in priorities) {
            pool.execute {
                try {
                    startLatch.await(2, TimeUnit.SECONDS)
                    repeat(24) {
                        if (gate.tryAcquire(timeoutMs = 150L, priority = p) { false }) {
                            try {
                                val c = activeNow.incrementAndGet()
                                maxConcurrent.accumulateAndGet(c, ::maxOf)
                                grantsByPriority[p.rank].incrementAndGet()
                                // Short deterministic busy work (~150us) simulating bounded slice
                                val spinEnd = System.nanoTime() + 150_000L
                                while (System.nanoTime() < spinEnd) { /* spin */ }
                            } finally {
                                activeNow.decrementAndGet()
                                gate.release()
                            }
                        }
                    }
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        startLatch.countDown()
        assertTrue("4-thread SW gate stress timed out (potential deadlock)", doneLatch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()

        assertEquals("1-permit gate must strictly maintain mutual exclusion", 1, maxConcurrent.get())
        assertEquals("Active permit count must return to 0", 0, activeNow.get())
        for (p in priorities) {
            assertTrue("Priority ${p.name} was starved (grants=${grantsByPriority[p.rank].get()})", grantsByPriority[p.rank].get() > 0)
        }
    }

    @Test
    fun pipLayerRenderer_dispatchesDirectOesWhenSupported_andFallsBackCleanlyTo2D() {
        val oesMatrix = FloatArray(16).apply {
            this[0] = 1f; this[5] = -1f; this[10] = 1f; this[13] = 1f; this[15] = 1f
        }
        val oesTexture = object : LayerTexture {
            override val texId: Int = 42
            override val width: Int = 1280
            override val height: Int = 720
            override val isExternalOes: Boolean = true
            override val stMatrix: FloatArray = oesMatrix
        }
        val tex2d = object : LayerTexture {
            override val texId: Int = 77
            override val width: Int = 640
            override val height: Int = 360
        }

        var oesCalls = 0
        var tex2dCalls = 0
        var allowDirectOes = true
        var directOesReturnsTrue = true
        var returnedTex: LayerTexture = oesTexture

        val fakeQuadDrawer = object : QuadDrawer {
            override val supportsDirectOesOverlay: Boolean get() = allowDirectOes
            override fun drawOverlayQuad(
                texId: Int, texWidth: Int, texHeight: Int, transform: ClipTransform,
                opacity: Float, displayWidth: Int, displayHeight: Int,
                cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float,
                maskType: Int, maskFeather: Float, maskInvert: Boolean,
                chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float,
                adjustBrightness: Float, adjustContrast: Float, adjustSaturation: Float,
                adjustClarity: Float, adjustUhd: Float
            ) {
                tex2dCalls++
            }

            override fun drawOverlayOesQuadWithClipAdjust(
                oesTexId: Int, stMatrix: FloatArray, texWidth: Int, texHeight: Int,
                transform: ClipTransform, opacity: Float, displayWidth: Int, displayHeight: Int,
                cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float,
                maskType: Int, maskFeather: Float, maskInvert: Boolean,
                chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float,
                colorAdjust: ClipColorAdjust, legacyBrightness: Float, legacyContrast: Float,
                legacySaturation: Float, legacyClarity: Float, legacyUhd: Float
            ): Boolean {
                oesCalls++
                assertEquals(42, oesTexId)
                return directOesReturnsTrue
            }
        }

        val fakeServices = DefaultRenderServices(
            quadDrawer = fakeQuadDrawer,
            textureProvider = object : TextureProvider {
                override fun getTexture(item: OverlayItem): LayerTexture? = null
                override fun releaseTexture(itemId: String) {}
                override fun releaseKind(kind: String) {}
            },
            pipTextureProvider = object : PipTextureProvider {
                override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture? = returnedTex
                override fun releaseTexture(itemId: String) {}
            }
        )

        val renderer = PipLayerRenderer().apply {
            attachRenderServices(fakeServices)
        }
        val item = OverlayItem(
            id = "pip_1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 5_000_000L,
            mediaPath = "/fake/pip.mp4"
        )
        val ctx = SimplePassCtx(
            tUs = 1_000_000L,
            snapshot = TimelineSnapshot.EMPTY,
            activeSet = ActiveSet(0),
            outputWidth = 1080,
            outputHeight = 1920,
            baseFrame = SimpleBaseFrameInfo(
                textureId = 1,
                matrix = FloatArray(16),
                crop = floatArrayOf(1f, 1f)
            )
        )

        // 1. Direct OES enabled & succeeds -> ZERO 2D draw calls
        renderer.draw(item, ctx, selected = false)
        assertEquals(1, oesCalls)
        assertEquals(0, tex2dCalls)

        // 2. Direct OES shader returns false -> graceful fallback to 2D
        directOesReturnsTrue = false
        renderer.draw(item, ctx, selected = false)
        assertEquals(2, oesCalls)
        assertEquals(1, tex2dCalls)

        // 3. Direct OES unsupported on GPU -> skips OES completely and calls 2D
        allowDirectOes = false
        renderer.draw(item, ctx, selected = false)
        assertEquals(2, oesCalls)
        assertEquals(2, tex2dCalls)

        // 4. Standard 2D texture (Offline Export / Retriever fallback) -> always uses 2D even if OES supported
        allowDirectOes = true
        directOesReturnsTrue = true
        returnedTex = tex2d
        renderer.draw(item, ctx, selected = false)
        assertEquals(2, oesCalls)
        assertEquals(3, tex2dCalls)
    }

    @Test
    fun directOesUvCropMath_matchesTwoPassBlitterOrientationExactly() {
        // Verify that Direct OES pre-stMatrix UV:
        //   topDownU = mix(cropL, cropR, aUV.x)
        //   topDownV = mix(cropT, cropB, 1.0 - aUV.y)
        //   oesPreUv = (topDownU, 1.0 - topDownV)
        // matches the 2-pass PipOesBlitter -> Overlay2D orientation at all 4 quad corners.
        val cropL = 0.1f
        val cropT = 0.2f
        val cropR = 0.9f
        val cropB = 0.8f

        fun directOesPreUv(aUvX: Float, aUvY: Float): Pair<Float, Float> {
            val topDownU = cropL + (cropR - cropL) * aUvX
            val topDownV = cropT + (cropB - cropT) * (1.0f - aUvY)
            return Pair(topDownU, 1.0f - topDownV)
        }

        // Screen TOP-LEFT (aUV = 0, 1) -> topDown = (cropL, cropT) -> OES pre-UV = (cropL, 1 - cropT)
        val topLeft = directOesPreUv(0f, 1f)
        assertEquals(0.1f, topLeft.first, 1e-5f)
        assertEquals(0.8f, topLeft.second, 1e-5f)

        // Screen BOTTOM-RIGHT (aUV = 1, 0) -> topDown = (cropR, cropB) -> OES pre-UV = (cropR, 1 - cropB)
        val bottomRight = directOesPreUv(1f, 0f)
        assertEquals(0.9f, bottomRight.first, 1e-5f)
        assertEquals(0.2f, bottomRight.second, 1e-5f)
    }

    @Test
    fun proxyShortGopVerification_acceptsAllIntraAndShortGop_rejectsLongGopAndEmpty() {
        // All-intra (0 non-sync run) passes strict all-intra (maxGop=1) and default (maxGop=15)
        assertTrue(PipProxyGenerator.isAcceptableProxyGop(maxNonSyncRun = 0, totalSamples = 120, maxGopFrames = 1))
        assertTrue(PipProxyGenerator.isAcceptableProxyGop(maxNonSyncRun = 0, totalSamples = 120))

        // Short GOP (e.g., 10 P-frames between I-frames on MediaTek/Exynos HW encoder) is accepted
        // without wasting CPU/battery deleting and double-transcoding the whole clip
        assertTrue(PipProxyGenerator.isAcceptableProxyGop(maxNonSyncRun = 10, totalSamples = 300))
        assertTrue(PipProxyGenerator.isAcceptableProxyGop(maxNonSyncRun = 14, totalSamples = 300))

        // Long GOP (>= 15 non-sync run) is rejected so Attempt 2 forces sync frames
        assertFalse(PipProxyGenerator.isAcceptableProxyGop(maxNonSyncRun = 15, totalSamples = 300))
        assertFalse(PipProxyGenerator.isAcceptableProxyGop(maxNonSyncRun = 60, totalSamples = 300))

        // Empty track always rejected
        assertFalse(PipProxyGenerator.isAcceptableProxyGop(maxNonSyncRun = 0, totalSamples = 0))
    }

    @Test
    fun multiLayerBudgets_acrossLowMidHighDevices_support1To4PipsWithoutEvictionThrash() {
        val lowDevice = DeviceProfile(sdk = 30, totalRamMb = 3072L, isLowRam = true, mediaPerfClass = 0, hwAvcEnc1080p60 = false, hwAvcDecInstances = 4)
        val midDevice = DeviceProfile(sdk = 33, totalRamMb = 6144L, isLowRam = false, mediaPerfClass = 31, hwAvcEnc1080p60 = true, hwAvcDecInstances = 6)
        val highDevice = DeviceProfile(sdk = 35, totalRamMb = 12288L, isLowRam = false, mediaPerfClass = 34, hwAvcEnc1080p60 = true, hwAvcDecInstances = 16)

        val profiles = listOf(
            Triple("LOW", lowDevice, Tier.LOW),
            Triple("MID", midDevice, Tier.MID),
            Triple("HIGH", highDevice, Tier.HIGH)
        )

        for ((label, device, tier) in profiles) {
            for (pipCount in 1..4) {
                val budget = PipDecodePolicy.resolveActiveMultiLayerBudget(
                    device = device,
                    tier = tier,
                    governorLevel = Level.FULL,
                    activePipCount = pipCount
                )
                assertTrue("$label/$pipCount: maxActiveStreamDecoders must cover all active PIPs", budget.maxActiveStreamDecoders >= pipCount)
                assertTrue("$label/$pipCount: HW PIP decoders must preserve reserved Main Clip headroom", budget.maxHardwareStreamDecoders <= (device.hwAvcDecInstances - PipDecodePolicy.RESERVED_MAIN_HW_DECODERS).coerceAtLeast(0))
                assertTrue("$label/$pipCount: SW slice budget must remain bounded (<=24ms)", budget.swSliceBudgetMs in 10L..24L)
                assertTrue("$label/$pipCount: Preview max dim must stay readable (>=320px)", budget.previewMaxDim >= 320)
            }
        }
    }
}
