package com.flowcut.app.engine.export

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import com.flowcut.app.shared.ExportState
import com.flowcut.app.ui.exportanim.AnimationStateManager
import com.flowcut.app.ui.exportanim.LithographyExportBridge
import com.flowcut.app.ui.exportanim.LithographyStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ExportOptimizationModulesTest {

    // -------------------------------------------------------------------------
    // 1. ExportProgressTracker: weighted monotonic phases + pause-aware ETA
    // -------------------------------------------------------------------------

    @Test
    fun progressTracker_isStrictlyMonotonicAcrossAllPhases() {
        val tracker = ExportProgressTracker(totalFrames = 300, startTimeMs = 1_000L)

        val sPrep = tracker.onPreparing(0.5f)
        assertEquals(ExportPhase.PREPARING, sPrep.phase)
        assertTrue(sPrep.progress in 0.005f..ExportProgressTracker.WEIGHT_PREPARE_END)

        val sStart = tracker.onRenderStarted(2_000L)
        assertEquals(ExportPhase.RENDERING, sStart.phase)
        assertTrue(sStart.progress >= sPrep.progress)

        val sMid = tracker.onFrameCompleted(150, 7_000L) // 150 frames in 5s = 30 fps
        assertEquals(ExportPhase.RENDERING, sMid.phase)
        assertTrue(sMid.progress > sStart.progress && sMid.progress < ExportProgressTracker.WEIGHT_RENDER_END)
        assertNotNull("ETA should be computed after steady rendering", sMid.etaSeconds)
        assertEquals("~7s left", sMid.formattedEta())

        val sFinal = tracker.onFinalizing(0.5f)
        assertEquals(ExportPhase.FINALIZING, sFinal.phase)
        assertTrue(sFinal.progress >= ExportProgressTracker.WEIGHT_RENDER_END)
        assertTrue(sFinal.progress <= ExportProgressTracker.WEIGHT_FINALIZE_END)

        val sVerify = tracker.onVerifying()
        assertEquals(ExportPhase.VERIFYING, sVerify.phase)
        assertTrue(sVerify.progress >= sFinal.progress)

        val sSaveHalf = tracker.onSaving(copiedBytes = 5_000_000L, totalBytes = 10_000_000L)
        assertEquals(ExportPhase.SAVING, sSaveHalf.phase)
        assertTrue(sSaveHalf.progress > sVerify.progress && sSaveHalf.progress < 1f)

        val sDone = tracker.onCompleted()
        assertEquals(ExportPhase.COMPLETED, sDone.phase)
        assertEquals(1f, sDone.progress, 0.0001f)
    }

    @Test
    fun progressTracker_excludesPausedTimeFromFpsAndEta() {
        val tracker = ExportProgressTracker(totalFrames = 600, startTimeMs = 0L)
        tracker.onRenderStarted(10_000L)

        // Render 60 frames over 2 seconds (30 fps)
        val beforePause = tracker.onFrameCompleted(60, 12_000L)
        assertTrue(beforePause.currentFps in 25.0..35.0)

        // Pause for a full 120 seconds!
        val paused = tracker.onPaused(12_000L)
        assertTrue(paused.isPaused)
        assertEquals(ExportPhase.PAUSED, paused.phase)
        assertNull(paused.etaSeconds)

        // Resume at t = 132_000L
        val resumed = tracker.onResumed(132_000L)
        assertFalse(resumed.isPaused)
        assertEquals(ExportPhase.RENDERING, resumed.phase)
        assertTrue("Smoothed FPS must survive long pause", resumed.currentFps in 25.0..35.0)

        // Render 30 more frames in 1 second after resume -> FPS must stay ~30, NOT collapse due to pause duration
        val afterResume = tracker.onFrameCompleted(90, 133_000L)
        assertTrue("FPS after resume should stay near 30 fps, got ${afterResume.currentFps}", afterResume.currentFps in 25.0..35.0)
        assertTrue("Progress must stay monotonic", afterResume.progress > beforePause.progress)
    }

    @Test
    fun progressSnapshot_formatsMinutesAndSecondsCleanly() {
        val snapSec = ExportProgressSnapshot(etaSeconds = 42L)
        assertEquals("~42s left", snapSec.formattedEta())

        val snapMin = ExportProgressSnapshot(etaSeconds = 125L)
        assertEquals("~2m 5s left", snapMin.formattedEta())

        val snapZero = ExportProgressSnapshot(etaSeconds = 0L)
        assertNull(snapZero.formattedEta())
    }

    // -------------------------------------------------------------------------
    // 2. ExportPauseGate: zero-deadlock pause/resume & immediate cancel wakeup
    // -------------------------------------------------------------------------

    @Test
    fun pauseGate_blocksOnPauseAndResumesCleanly() {
        val gate = ExportPauseGate()
        val entered = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val enterCount = AtomicInteger(0)
        val exitCount = AtomicInteger(0)

        assertTrue(gate.pause())
        assertTrue(gate.isPaused())

        val worker = Thread {
            val ok = gate.awaitIfPaused(
                onEnterPause = {
                    enterCount.incrementAndGet()
                    entered.countDown()
                },
                onExitPause = {
                    exitCount.incrementAndGet()
                    exited.countDown()
                }
            )
            result.set(ok)
        }
        worker.start()

        assertTrue("Worker should enter paused state", entered.await(2, TimeUnit.SECONDS))
        assertEquals(1, enterCount.get())
        assertEquals(0, exitCount.get())

        assertTrue(gate.resume())
        assertTrue("Worker should exit pause after resume", exited.await(2, TimeUnit.SECONDS))
        worker.join(2_000L)

        assertTrue("awaitIfPaused should return true after resume", result.get())
        assertEquals(1, exitCount.get())
        assertFalse(gate.isPaused())
    }

    @Test
    fun pauseGate_cancelWhilePausedUnblocksImmediatelyAndReturnsFalse() {
        val gate = ExportPauseGate()
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicBoolean(true)

        gate.pause()
        val worker = Thread {
            result.set(
                gate.awaitIfPaused(
                    onEnterPause = { entered.countDown() }
                )
            )
            finished.countDown()
        }
        worker.start()

        assertTrue(entered.await(2, TimeUnit.SECONDS))
        gate.cancel()
        assertTrue("Cancel must immediately wake paused worker", finished.await(2, TimeUnit.SECONDS))
        worker.join(2_000L)

        assertFalse("awaitIfPaused must return false on cancel", result.get())
        assertTrue(gate.isCancelled())
    }

    // -------------------------------------------------------------------------
    // 3. FrameGate: instant cancel wakeup without waiting full decoder timeout
    // -------------------------------------------------------------------------

    @Test
    fun frameGate_cancelUnblocksAwaitImmediately() {
        val gate = FrameGate()
        gate.arm()
        val awaitResult = AtomicBoolean(true)
        val done = CountDownLatch(1)
        val t0 = System.nanoTime()

        val waiter = Thread {
            awaitResult.set(gate.await(15_000L))
            done.countDown()
        }
        waiter.start()

        // Cancel shortly after waiter begins
        Thread {
            // Give waiter a moment to enter lock without using Thread.sleep in prod code
            val waitLatch = CountDownLatch(1)
            waitLatch.await(40, TimeUnit.MILLISECONDS)
            gate.cancel()
        }.start()

        assertTrue("FrameGate.cancel() must unblock await immediately", done.await(2, TimeUnit.SECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertFalse("Cancelled await must return false", awaitResult.get())
        assertTrue("Expected fast wakeup (< 1000ms), got ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    // -------------------------------------------------------------------------
    // 4. ExportCapabilityResolver: bitrate->Quality & honest capability tiers
    // -------------------------------------------------------------------------

    @Test
    fun capabilityResolver_mapsBitrateToExactQualityAcrossResolutions() {
        val resolutions = listOf(480, 720, 1080, 1440, 2160)
        val fpsList = listOf(24, 30, 60)

        for (res in resolutions) {
            for (fps in fpsList) {
                for (expectedQuality in Quality.entries) {
                    val spec = OutputSpec(Aspect.R9_16, res, fps, expectedQuality, OutCodec.AVC)
                    val s = spec.size()
                    val bps = BitrateTable.videoBps(s.w, s.h, fps, expectedQuality, OutCodec.AVC)
                    val resolved = ExportCapabilityResolver.resolveQualityForBitrate(
                        aspect = Aspect.R9_16,
                        shortSide = res,
                        fps = fps,
                        bitrateBps = bps,
                        codec = OutCodec.AVC
                    )
                    assertEquals(
                        "Failed round-trip quality for ${res}p@${fps}fps ${expectedQuality} (${bps} bps)",
                        expectedQuality,
                        resolved
                    )
                }
            }
        }
    }

    @Test
    fun capabilityResolver_evaluatesHardwareSoftwareAndUnsupportedHonestly() {
        val hwRate = ExportCapabilities.EncoderCandidateInfo(
            choice = ExportCapabilities.Choice("c2.qti.avc.encoder", hardware = true, width = 1080, height = 1920, minBps = 500_000, maxBps = 50_000_000),
            sizeSupported = true,
            sizeAndRateSupported = true
        )
        val hwOfflineOnly = ExportCapabilities.EncoderCandidateInfo(
            choice = ExportCapabilities.Choice("c2.qti.hevc.encoder", hardware = true, width = 2160, height = 3840, minBps = 500_000, maxBps = 100_000_000),
            sizeSupported = true,
            sizeAndRateSupported = false
        )
        val swFallback = ExportCapabilities.EncoderCandidateInfo(
            choice = ExportCapabilities.Choice("c2.android.avc.encoder", hardware = false, width = 1440, height = 2560, minBps = 500_000, maxBps = 40_000_000),
            sizeSupported = true,
            sizeAndRateSupported = true
        )

        val optimal = ExportCapabilityResolver.evaluatePreset(1080, 30, listOf(hwRate), emptyList())
        assertEquals(PresetSupportTier.HARDWARE_OPTIMAL, optimal.supportTier)
        assertTrue(optimal.isSupported)
        assertTrue(optimal.isHardware)

        val compat = ExportCapabilityResolver.evaluatePreset(2160, 60, emptyList(), listOf(hwOfflineOnly))
        assertEquals(PresetSupportTier.HARDWARE_COMPATIBLE, compat.supportTier)
        assertEquals(OutCodec.HEVC, compat.preferredCodec)
        assertTrue(compat.isSupported)

        val swOnly = ExportCapabilityResolver.evaluatePreset(1440, 60, listOf(swFallback), emptyList())
        assertEquals(PresetSupportTier.SOFTWARE_FALLBACK, swOnly.supportTier)
        assertTrue(swOnly.isSupported)
        assertFalse(swOnly.isHardware)
        assertNotNull(swOnly.detailReason)

        val unsupported = ExportCapabilityResolver.evaluatePreset(2160, 60, emptyList(), emptyList())
        assertEquals(PresetSupportTier.UNSUPPORTED, unsupported.supportTier)
        assertFalse("Must never fake support when no HW or SW encoder exists", unsupported.isSupported)
        assertNotNull(unsupported.detailReason)
    }

    @Test
    fun capabilityResolver_recommendsTierAppropriatePresets() {
        val hwCand = listOf(
            ExportCapabilities.EncoderCandidateInfo(
                choice = ExportCapabilities.Choice("c2.hw.avc", hardware = true, width = 1080, height = 1920, minBps = 500_000, maxBps = 60_000_000),
                sizeSupported = true,
                sizeAndRateSupported = true
            )
        )
        val fullMatrix = buildMap {
            for (r in ExportCapabilityResolver.STANDARD_RESOLUTIONS) {
                for (f in ExportCapabilityResolver.STANDARD_FPS) {
                    put(r to f, hwCand to emptyList<ExportCapabilities.EncoderCandidateInfo>())
                }
            }
        }

        val lowEnd = DeviceProfile(
            sdk = 31, totalRamMb = 3072L, isLowRam = true, mediaPerfClass = 0,
            hwAvcEnc1080p60 = false, hwAvcDecInstances = 2, cpuCores = 4, is64Bit = true
        )
        val highEnd = DeviceProfile(
            sdk = 36, totalRamMb = 12288L, isLowRam = false, mediaPerfClass = 34,
            hwAvcEnc1080p60 = true, hwAvcDecInstances = 8, cpuCores = 8, is64Bit = true
        )

        val lowReport = ExportCapabilityResolver.buildReport(lowEnd, fullMatrix)
        assertEquals(Tier.LOW, lowReport.tier)
        assertEquals(720, lowReport.recommendedResolution)
        assertEquals(30, lowReport.recommendedFps)
        assertTrue(lowReport.lookup(720, 30)?.isRecommended == true)

        val highReport = ExportCapabilityResolver.buildReport(highEnd, fullMatrix)
        assertEquals(Tier.HIGH, highReport.tier)
        assertEquals(1080, highReport.recommendedResolution)
        assertEquals(30, highReport.recommendedFps)
        assertTrue(highReport.lookup(1080, 30)?.isRecommended == true)
    }

    // -------------------------------------------------------------------------
    // 5. ExportVerifier: Audio Track Integrity & A/V Synchronization
    // -------------------------------------------------------------------------

    @Test
    fun verifier_acceptsSyncedAudioAndMarksSummary() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)
        val res = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 1080,
            expectedHeight = 1920,
            actualWidth = 1080,
            actualHeight = 1920,
            actualFps = 30.0,
            videoSampleCount = 300,
            fileSizeBytes = 12_000_000L,
            codecName = "c2.qti.avc.encoder",
            isHardwareEncoded = true,
            expectAudioTrack = true,
            hasAudioTrack = true,
            audioSampleCount = 430,
            videoDurationMs = 10_000L,
            audioDurationMs = 9_920L
        )
        assertTrue("Expected synced video+audio to pass: ${res.failureReason}", res.passed)
        assertEquals(80L, res.avSyncDriftMs)
        assertTrue("Summary should include A/V Sync OK", res.summaryLabel().contains("A/V Sync OK"))
    }

    @Test
    fun verifier_rejectsMissingExpectedAudioTrack() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)
        val res = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 1080,
            expectedHeight = 1920,
            actualWidth = 1080,
            actualHeight = 1920,
            actualFps = 30.0,
            videoSampleCount = 300,
            fileSizeBytes = 10_000_000L,
            expectAudioTrack = true,
            hasAudioTrack = false,
            audioSampleCount = 0,
            videoDurationMs = 10_000L,
            audioDurationMs = 0L
        )
        assertFalse("Missing expected audio track must fail verification", res.passed)
        assertTrue(res.failureReason.orEmpty().contains("audio", ignoreCase = true))
    }

    @Test
    fun verifier_rejectsSevereAvSyncDrift() {
        val spec = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.AVC)
        val res = ExportVerifier.verifyMetrics(
            requestedSpec = spec,
            expectedWidth = 1080,
            expectedHeight = 1920,
            actualWidth = 1080,
            actualHeight = 1920,
            actualFps = 30.0,
            videoSampleCount = 300,
            fileSizeBytes = 10_000_000L,
            expectAudioTrack = true,
            hasAudioTrack = true,
            audioSampleCount = 250,
            videoDurationMs = 10_000L,
            audioDurationMs = 7_000L
        )
        assertFalse("3000ms A/V drift must fail verification", res.passed)
        assertEquals(3_000L, res.avSyncDriftMs)
        assertTrue(res.failureReason.orEmpty().contains("drift", ignoreCase = true))
    }

    // -------------------------------------------------------------------------
    // 6. Lithography Animation Pause/Resume continuity
    // -------------------------------------------------------------------------

    @Test
    fun lithographyAnimation_preservesRevealProgressAcrossPauseAndResume() {
        assertEquals(
            LithographyStatus.PAUSED,
            LithographyExportBridge.mapExportStateToStatus(ExportState.Paused(0.45f), null)
        )

        val manager = AnimationStateManager()
        assertTrue(manager.syncExternalState(LithographyStatus.SCANNING, 0.0f))
        assertFalse(manager.syncExternalState(LithographyStatus.SCANNING, 0.45f))

        // Advance several frames so display catches up and laser powers on
        var snap = manager.tick(0.05f, 45, 100)
        repeat(15) { snap = manager.tick(0.05f, 45, 100) }
        assertTrue(snap.displayProgress > 0.40f)
        assertTrue(snap.beamPower > 0.9f)

        // Pause export -> laser powers down and loop stops once beamPower reaches 0
        assertFalse(manager.syncExternalState(LithographyStatus.PAUSED, 0.45f))
        repeat(10) { snap = manager.tick(0.05f, 45, 100) }
        assertEquals(LithographyStatus.PAUSED, snap.status)
        assertEquals(0f, snap.beamPower, 0.001f)
        assertFalse("Active 60fps loop should stop while paused to save battery", snap.isActiveLoopNeeded)

        // Resume export -> MUST NOT start a new session or reset revealed wafer progress!
        val restarted = manager.syncExternalState(LithographyStatus.SCANNING, 0.46f)
        assertFalse("Resuming from PAUSED must never reset wafer progress", restarted)
        val resumedSnap = manager.tick(0.05f, 46, 100)
        assertTrue(resumedSnap.realProgress >= 0.46f)
        assertTrue(resumedSnap.isActiveLoopNeeded)
    }

    // -------------------------------------------------------------------------
    // 7. Dynamic capability-matrix export resolution clamping (1080p / 1440p / 4K)
    // -------------------------------------------------------------------------

    @Test
    fun capabilityResolver_resolvesExportResolutionsDynamicallyFromCapabilityMatrix() {
        assertEquals(2160, ExportCapabilityResolver.ABSOLUTE_MAX_EXPORT_RESOLUTION)
        assertTrue(ExportCapabilityResolver.STANDARD_RESOLUTIONS.contains(2160))

        val lowEnd = DeviceProfile(
            sdk = 31, totalRamMb = 3072L, isLowRam = true, mediaPerfClass = 0,
            hwAvcEnc1080p60 = false, hwAvcDecInstances = 2, cpuCores = 4, is64Bit = true
        )
        val mid1440p = DeviceProfile(
            sdk = 33, totalRamMb = 5500L, isLowRam = false, mediaPerfClass = 31,
            hwAvcEnc1080p60 = true, hwAvcDecInstances = 6, cpuCores = 8, is64Bit = true,
            hw1440pEnc = true, hw4kEnc = true
        )
        val flagship4k = DeviceProfile(
            sdk = 35, totalRamMb = 12288L, isLowRam = false, mediaPerfClass = 35,
            hwAvcEnc1080p60 = true, hwAvcDecInstances = 16, cpuCores = 8, is64Bit = true,
            hw1440pEnc = true, hw4kEnc = true
        )

        assertEquals(1080, ExportCapabilityResolver.maxExportResolution(lowEnd))
        assertEquals(1080, ExportCapabilityResolver.clampExportResolution(2160, lowEnd))
        assertEquals(1440, ExportCapabilityResolver.maxExportResolution(mid1440p))
        assertEquals(1440, ExportCapabilityResolver.clampExportResolution(2160, mid1440p))
        assertEquals(2160, ExportCapabilityResolver.maxExportResolution(flagship4k))
        assertEquals(2160, ExportCapabilityResolver.clampExportResolution(2160, flagship4k))
        assertEquals(2160, ExportCapabilityResolver.clampExportResolution(4320, flagship4k))
        assertEquals(1080, ExportCapabilityResolver.clampExportResolution(1080, flagship4k))
        assertEquals(480, ExportCapabilityResolver.clampExportResolution(360, flagship4k))
    }

    // -------------------------------------------------------------------------
    // 8. Lock-free suspending ExportPauseGate repeated pause/resume & cancel
    // -------------------------------------------------------------------------

    @Test
    fun pauseGateSuspend_handlesRepeatedPauseResumeAndCancelWithoutDeadlock() = runBlocking {
        val gate = ExportPauseGate()
        val enterCount = AtomicInteger(0)
        val exitCount = AtomicInteger(0)

        repeat(5) {
            assertTrue(gate.pause())
            val entered = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.Default) {
                val ok = gate.awaitIfPausedSuspend(
                    onEnterPause = {
                        enterCount.incrementAndGet()
                        entered.complete(Unit)
                    },
                    onExitPause = {
                        exitCount.incrementAndGet()
                    }
                )
                assertTrue("Expected resume to return true", ok)
            }
            entered.await()
            assertTrue(gate.resume())
            job.join()
        }
        assertEquals(5, enterCount.get())
        assertEquals(5, exitCount.get())

        // Cancel while suspended must wake immediately and return false
        assertTrue(gate.pause())
        val enteredBeforeCancel = CompletableDeferred<Unit>()
        val cancelResult = AtomicBoolean(true)
        val cancelJob = launch(Dispatchers.Default) {
            cancelResult.set(
                gate.awaitIfPausedSuspend(
                    onEnterPause = { enteredBeforeCancel.complete(Unit) }
                )
            )
        }
        enteredBeforeCancel.await()
        gate.cancel()
        cancelJob.join()
        assertFalse("Cancelled awaitIfPausedSuspend must return false", cancelResult.get())
    }

    // -------------------------------------------------------------------------
    // 9. User-friendly export error messages (zero technical jargon)
    // -------------------------------------------------------------------------

    @Test
    fun formatExportErrorMessage_hidesTechnicalDetailsForAllFailures() {
        val spec = OutputSpec(Aspect.R9_16, 1440, 60, Quality.HIGH, OutCodec.AVC)
        val technicalFailures = listOf(
            IllegalStateException("EGL swapBuffers failed at frame 42 (err=0x300b)"),
            IllegalStateException("Unable to initialize video encoder for 9x16_1440p60: c2.qti.avc.encoder failed"),
            UnsupportedOperationException("No supported encoder for 9x16_1440p60"),
            RuntimeException("MediaCodec dequeueOutputBuffer error -10000"),
            ExportFrameTimeoutException(12),
            OutOfMemoryError("Direct buffer memory exhausted"),
            RuntimeException("write failed: ENOSPC (No space left on device)"),
            SecurityException("MediaStore permission denied"),
            IllegalStateException("No clips to export"),
            ExportVerificationException(
                ExportVerificationResult(
                    requestedSpec = spec,
                    expectedWidth = 1440,
                    expectedHeight = 2560,
                    actualWidth = 720,
                    actualHeight = 1280,
                    actualFps = 30.0,
                    videoSampleCount = 100,
                    fileSizeBytes = 1024L,
                    codecName = "c2.android.avc.encoder",
                    isHardwareEncoded = false,
                    passed = false,
                    failureReason = "Verification failed: resolution mismatch"
                )
            )
        )

        val forbiddenTechnicalTerms = listOf(
            "egl", "codec", "encoder", "mediacodec", "mediastore",
            "software", "hardware", "verification", "enospc", "0x300b", "c2."
        )

        for (error in technicalFailures) {
            val msg = ExportCoordinator.formatExportErrorMessage(error, spec)
            assertTrue("Error message must not be blank for ${error.javaClass.simpleName}", msg.isNotBlank())
            val lower = msg.lowercase()
            for (term in forbiddenTechnicalTerms) {
                assertFalse(
                    "User-facing export error must not contain technical term '$term': $msg",
                    lower.contains(term)
                )
            }
        }
    }
}
