package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.perf.MemoryPressureLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger

/**
 * Batch 2 unit tests verifying:
 * 1. Background (`ON_STOP`) / Foreground (`ON_RESUME`) and Surface recreation recovery state machine.
 * 2. Cross-device LOW / MID / HIGH tier ceilings for SW decode, FBO pool, image cache, export VRAM,
 *    and Android memory pressure trim mappings.
 * 3. Canonical-URI FD deduplication across 50+ split clips referencing repeated media files.
 * 4. Source-level Batch 2 concurrency, non-blocking teardown, bounded media tool maps/vectors,
 *    Single JNI Gateway, and ProGuard keep contracts.
 */
class NativeBatch2StabilityAndLifecycleTest {

    private fun resolveRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "app/src/main/cpp").isDirectory && File(dir, "app/proguard-rules.pro").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate FlowCut repository root from ${System.getProperty("user.dir")}")
    }

    @Test
    fun backgroundLifecycle_stopDestroyResumeSurfaceCreate_restoresExactPlayheadWithReattach() {
        val state = NativeBackgroundLifecycleState()
        assertNull(state.onSurfaceCreated())
        assertTrue(state.isSurfaceReady)

        // Activity stops at 12,345ms -> surface destroyed by Android
        assertTrue(state.onStop(currentPlayheadMs = 12_345L))
        assertFalse(state.onStop(currentPlayheadMs = 99_999L)) // idempotent
        assertTrue(state.isSuspendedForBackground)
        assertEquals(12_345L, state.lastPreservedPlayheadMs)

        state.onSurfaceDestroyed()
        assertFalse(state.isSurfaceReady)

        // ON_RESUME arrives before SurfaceView recreates -> must defer restore until surfaceCreated
        assertNull(state.onResume())
        assertFalse(state.isSuspendedForBackground)

        // SurfaceView recreates -> triggers exact one-shot restore with forceReattachLayers=true
        val directive = state.onSurfaceCreated()
        assertNotNull(directive)
        assertEquals(12_345L, directive!!.playheadMs)
        assertTrue(directive.forceReattachLayers)

        // Subsequent surfaceChanged/resume does not double-restore
        assertNull(state.onSurfaceCreated())
        assertNull(state.onResume())
    }

    @Test
    fun backgroundLifecycle_stopDestroySurfaceCreateResume_restoresOnResumeWithReattach() {
        val state = NativeBackgroundLifecycleState()
        state.onSurfaceCreated()

        assertTrue(state.onStop(currentPlayheadMs = 4_200L))
        state.onSurfaceDestroyed()

        // Surface recreated while still backgrounded -> must NOT restore yet
        assertNull(state.onSurfaceCreated())
        assertTrue(state.isSurfaceReady)
        assertTrue(state.isSuspendedForBackground)

        // External seek while stopped updates preserved playhead
        state.updatePreservedPlayheadIfSuspended(6_500L)

        val directive = state.onResume()
        assertNotNull(directive)
        assertEquals(6_500L, directive!!.playheadMs)
        assertTrue(directive.forceReattachLayers)
    }

    @Test
    fun backgroundLifecycle_stopAndResumeWithPreservedSurface_restoresImmediatelyWithoutForcedReattach() {
        val state = NativeBackgroundLifecycleState()
        state.onSurfaceCreated()

        assertTrue(state.onStop(currentPlayheadMs = 8_000L))
        val directive = state.onResume()
        assertNotNull(directive)
        assertEquals(8_000L, directive!!.playheadMs)
        assertFalse(directive.forceReattachLayers)
    }

    @Test
    fun tierBudgetPolicy_enforcesLowMidHighCeilingsAndMemoryTrimMapping() {
        // SW preview short-side ceilings
        assertEquals(540, NativeTierBudgetPolicy.swMainMaxShortSidePx("LOW", 720))
        assertEquals(480, NativeTierBudgetPolicy.swMainMaxShortSidePx("LOW", 480))
        assertEquals(720, NativeTierBudgetPolicy.swMainMaxShortSidePx("MID", 1080))
        assertEquals(1080, NativeTierBudgetPolicy.swMainMaxShortSidePx("HIGH", 1080))

        assertEquals(360, NativeTierBudgetPolicy.swPipMaxShortSidePx("LOW"))
        assertEquals(540, NativeTierBudgetPolicy.swPipMaxShortSidePx("MID"))
        assertEquals(540, NativeTierBudgetPolicy.swPipMaxShortSidePx("HIGH"))

        // SW FFmpeg thread ceilings
        assertEquals(2, NativeTierBudgetPolicy.swThreadCount("LOW", isMain = true, hwCores = 8))
        assertEquals(1, NativeTierBudgetPolicy.swThreadCount("LOW", isMain = false, hwCores = 8))
        assertEquals(4, NativeTierBudgetPolicy.swThreadCount("MID", isMain = true, hwCores = 8))
        assertEquals(2, NativeTierBudgetPolicy.swThreadCount("MID", isMain = false, hwCores = 8))
        assertEquals(2, NativeTierBudgetPolicy.swThreadCount("HIGH", isMain = true, hwCores = 2))

        // GPU FBO & image texture caps
        assertEquals(10, NativeTierBudgetPolicy.fboPoolMaxEntries("LOW"))
        assertEquals(14, NativeTierBudgetPolicy.fboPoolMaxEntries("MID"))
        assertEquals(18, NativeTierBudgetPolicy.fboPoolMaxEntries("HIGH"))

        assertEquals(8, NativeTierBudgetPolicy.imageCacheMaxTextures("LOW"))
        assertEquals(12, NativeTierBudgetPolicy.imageCacheMaxTextures("MID"))
        assertEquals(16, NativeTierBudgetPolicy.imageCacheMaxTextures("HIGH"))

        // Export overlay VRAM budgets
        assertEquals(64L * 1024L * 1024L, NativeTierBudgetPolicy.exportOverlayCacheBudgetBytes("LOW", false))
        assertEquals(128L * 1024L * 1024L, NativeTierBudgetPolicy.exportOverlayCacheBudgetBytes("MID", false))
        assertEquals(256L * 1024L * 1024L, NativeTierBudgetPolicy.exportOverlayCacheBudgetBytes("HIGH", false))
        assertEquals(64L * 1024L * 1024L, NativeTierBudgetPolicy.exportOverlayCacheBudgetBytes("HIGH", true))

        // Memory pressure trim levels
        assertEquals(0, NativeTierBudgetPolicy.mapMemoryPressureToNativeTrimLevel(MemoryPressureLevel.SOFT))
        assertEquals(1, NativeTierBudgetPolicy.mapMemoryPressureToNativeTrimLevel(MemoryPressureLevel.AGGRESSIVE))
        assertEquals(2, NativeTierBudgetPolicy.mapMemoryPressureToNativeTrimLevel(MemoryPressureLevel.EMERGENCY))
    }

    @Test
    fun uriFdDeduplicator_fiftySplitClipsAcrossThreeUniqueFilesOpensOnlyThreeHandlesAndClosesAll() {
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)

        class FakeHandle(val id: Int) : AutoCloseable {
            var closed = false
            override fun close() {
                if (!closed) {
                    closed = true
                    closes.incrementAndGet()
                }
            }
        }

        val uniqueUris = listOf(
            "content://media/external/video/101",
            "content://media/external/video/202",
            "content://media/external/audio/303"
        )
        val missingUri = "content://media/external/video/missing"
        val acquiredByUri = HashMap<String, FakeHandle>()

        NativeUriFdDeduplicator<FakeHandle> { uri ->
            if (uri == missingUri) {
                opens.incrementAndGet()
                null
            } else {
                FakeHandle(opens.incrementAndGet())
            }
        }.use { dedup ->
            for (i in 0 until 50) {
                val uri = uniqueUris[i % uniqueUris.size]
                val handle = dedup.acquire(uri)
                assertNotNull(handle)
                val first = acquiredByUri.putIfAbsent(uri, handle!!)
                if (first != null) {
                    assertSame("Repeated URI must reuse same opened handle", first, handle)
                }
            }
            // Repeated failures must also be memoized without repeated Binder IPC opens
            assertNull(dedup.acquire(missingUri))
            assertNull(dedup.acquire(missingUri))
            assertEquals(3, dedup.openedCount)
        }

        assertEquals("50 clips over 3 unique URIs + 1 missing URI should only invoke opener 4 times", 4, opens.get())
        assertEquals("All 3 opened handles must be closed on exit", 3, closes.get())
    }

    @Test
    fun previewControllerAndLifecycleContracts_offloadMainThreadAndWireBackgroundRecovery() {
        val root = resolveRepoRoot()
        val controllerSrc = File(
            root,
            "app/src/main/java/com/flowcut/app/engine/nativeengine/NativePreviewController.kt"
        ).readText()
        val helpersSrc = File(
            root,
            "app/src/main/java/com/flowcut/app/ui/EditorScreenHelpers.kt"
        ).readText()

        assertTrue(controllerSrc.contains("FlowCutNativeControlThread"))
        assertTrue(controllerSrc.contains("FlowCutFrameCallbackThread"))
        assertTrue(controllerSrc.contains("}, frameCallbackHandler)"))
        assertFalse(
            "SurfaceTexture frame callbacks must not be dispatched onto mainHandler",
            controllerSrc.contains("}, mainHandler)")
        )
        assertTrue(controllerSrc.contains("MemoryPressureCoordinator.register(memoryTrimParticipant)"))
        assertTrue(controllerSrc.contains("MemoryPressureCoordinator.unregister(memoryTrimParticipant)"))
        assertTrue(controllerSrc.contains("fun onHostStop()"))
        assertTrue(controllerSrc.contains("NativeEngineBridge.suspendForBackground(sessionHandle)"))
        assertTrue(controllerSrc.contains("NativeEngineBridge.resumeFromBackground(sessionHandle)"))
        assertTrue(controllerSrc.contains("NativeEngineBridge.trimMemory(sessionHandle"))
        assertTrue(controllerSrc.contains("NativeUriFdDeduplicator<ParcelFileDescriptor>"))
        assertTrue(controllerSrc.contains("glReady = false"))

        assertTrue(helpersSrc.contains("Lifecycle.Event.ON_STOP ->"))
        assertTrue(helpersSrc.contains("currentNativeController?.onHostStop()"))
    }

    @Test
    fun nativeCppContracts_verifyAsyncTeardownUnlockedRenderFrameSharedFdsAndBoundedTools() {
        val root = resolveRepoRoot()

        val slotMgrSrc = File(root, "app/src/main/cpp/gl/NativeSurfaceSlotManager.cpp").readText()
        val renderFrameBody = slotMgrSrc.substringAfter("void NativeSurfaceSlotManager::renderFrame(")
        val lockScopeIndex = renderFrameBody.indexOf("std::lock_guard<std::mutex> lock(slotMutex_)")
        val drawCallIndex = renderFrameBody.lastIndexOf("compositor.renderFrame(")
        assertTrue("renderFrame should briefly lock slotMutex_", lockScopeIndex > 0)
        assertTrue("renderFrame should call compositor.renderFrame", drawCallIndex > lockScopeIndex)
        val between = renderFrameBody.substring(lockScopeIndex, drawCallIndex)
        assertTrue(
            "slotMutex_ scope must close BEFORE compositor.renderFrame()",
            between.contains("with slotMutex_ RELEASED") && between.contains("}")
        )

        val decoderPoolSrc = File(root, "app/src/main/cpp/video/NativeDecoderPool.cpp").readText()
        assertTrue(decoderPoolSrc.contains("teardownQueue_"))
        assertTrue(decoderPoolSrc.contains("requestStopAsync()"))
        assertTrue(decoderPoolSrc.contains("suspendAll()"))
        assertTrue(decoderPoolSrc.contains("resumeFromSuspend()"))
        assertTrue(decoderPoolSrc.contains("sharedFdPool_"))

        val trackDecoderSrc = File(root, "app/src/main/cpp/video/NativeVideoTrackDecoder.cpp").readText()
        assertTrue(trackDecoderSrc.contains("computeBoundedSwPreviewSize"))
        assertTrue(trackDecoderSrc.contains("swBackBuffer"))
        assertTrue(trackDecoderSrc.contains("requestStopAsync()"))

        val oboeSrc = File(root, "app/src/main/cpp/audio/NativeOboeMixer.cpp").readText()
        assertTrue(oboeSrc.contains("void NativeOboeMixer::closeStream()"))
        assertTrue(oboeSrc.contains("suspended_.load"))

        val thumbSrc = File(root, "app/src/main/cpp/media/NativeThumbnailExtractor.cpp").readText()
        assertTrue(thumbSrc.contains("kMaxTrackedCancelFlags = 64"))
        assertTrue(thumbSrc.contains("evictOldestCancelFlagsLocked"))

        val waveSrc = File(root, "app/src/main/cpp/audio/NativeWaveformExtractor.cpp").readText()
        assertTrue(waveSrc.contains("kMaxFallbackBlocks = 65536"))
        assertTrue(waveSrc.contains("pushFallbackBlock"))

        val audioMixerSrc = File(root, "app/src/main/cpp/audio/NativeAudioMixerPipeline.cpp").readText()
        assertTrue(audioMixerSrc.contains("sharedFdPool_.acquire("))

        val exportSessionSrc = File(root, "app/src/main/cpp/export/NativeExportSession.cpp").readText()
        assertTrue(exportSessionSrc.contains("sharedFdPool_.acquire("))
        assertTrue(exportSessionSrc.contains("exportOverlayCacheBudgetBytes"))
        assertTrue(exportSessionSrc.contains("setMaxFboPoolEntries"))
        assertTrue(exportSessionSrc.contains("setMaxCachedTextures"))
    }

    @Test
    fun singleJniGatewayAndProguardRules_coverAllBatch2ClassesAndMethods() {
        // Pure-Kotlin helper classes must declare ZERO native methods
        for (cls in listOf(
            NativeBackgroundLifecycleState::class.java,
            NativeTierBudgetPolicy::class.java,
            NativeUriFdDeduplicator::class.java
        )) {
            val nativeMethods = cls.declaredMethods.filter { Modifier.isNative(it.modifiers) }
            assertEquals(
                "${cls.simpleName} must not declare native methods (Single JNI Gateway)",
                0,
                nativeMethods.size
            )
        }

        val root = resolveRepoRoot()
        val proguard = File(root, "app/proguard-rules.pro").readText()
        assertTrue(proguard.contains("NativeBackgroundLifecycleState"))
        assertTrue(proguard.contains("NativeTierBudgetPolicy"))
        assertTrue(proguard.contains("NativeUriFdDeduplicator"))

        val jniCpp = File(root, "app/src/main/cpp/jni/FlowCutJniBridge.cpp").readText()
        assertTrue(jniCpp.contains("NativeEngineBridge_nativeSuspendForBackground"))
        assertTrue(jniCpp.contains("NativeEngineBridge_nativeResumeFromBackground"))
        assertTrue(jniCpp.contains("NativeEngineBridge_nativeTrimMemory"))
    }
}
