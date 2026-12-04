package com.flowcut.app

import android.media.ExifInterface
import com.flowcut.app.audio.ClipAudioContributor
import com.flowcut.app.audio.WaveformData
import com.flowcut.app.audio.WaveformService
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCoordinator
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.engine.proxy.ProxyStore
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Project
import com.flowcut.app.storage.DraftLibraryUtils
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.OverlayItemDraft
import com.flowcut.app.storage.ProjectStore
import com.flowcut.app.storage.StillClipGenerator
import com.flowcut.app.ui.media.PipThumbLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs

/**
 * End-to-end stability audit regression & stress tests verifying fixes across:
 * - ProjectStore non-MP4 sidecar preservation & multi-draft media reference collection
 * - PipThumbLoader video container extension detection
 * - WaveformService disk cache, LRU trimMemory, and clearMemory lifecycle
 * - ClipAudioContributor release safety, shared overlay decoder cleanup, and limiter/crossfade math
 * - ExportCoordinator attempt-plan invariants and error message classification
 */
class StabilityAuditRegressionTest {

    @Test
    fun projectStore_sidecarMatchingSupportsAllVideoContainersAndRejectsOrphans() {
        val activePaths = setOf(
            "/data/user/0/com.flowcut.app/files/clips/clip_a.mp4",
            "/data/user/0/com.flowcut.app/files/clips/clip_b.mov",
            "/data/user/0/com.flowcut.app/files/clips/clip_c.mkv",
            "/data/user/0/com.flowcut.app/files/clips/clip_d.webm",
            "/data/user/0/com.flowcut.app/files/clips/clip_e.3gp",
            "/data/user/0/com.flowcut.app/files/clips/clip_f.m4v"
        )

        assertTrue(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip_a.idx", activePaths))
        assertTrue(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip_b.idx", activePaths))
        assertTrue(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip_c.idx", activePaths))
        assertTrue(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip_d.idx", activePaths))
        assertTrue(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip_e.idx", activePaths))
        assertTrue(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip_f.idx", activePaths))

        // Orphans & non-sidecars must NOT match
        assertFalse(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/orphan.idx", activePaths))
        assertFalse(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip_a.mp4", activePaths))
        assertFalse(ProjectStore.isSidecarForActivePath("/data/user/0/com.flowcut.app/files/clips/clip.idx", activePaths))
    }

    @Test
    fun draftLibrary_collectReferencedMediaPathsPreservesUnsavedOverlaysAndCoverUnderStress() {
        val drafts = (0 until 50).map { d ->
            val clips = (0 until 5).map { c ->
                Clip(
                    id = "d${d}_c$c",
                    path = "/clips/d${d}_c$c.mp4",
                    durationMs = 5_000L,
                    width = 1920,
                    height = 1080,
                    rotation = 0
                )
            }
            val overlays = (0 until 20).map { o ->
                OverlayItemDraft(
                    id = "d${d}_ov$o",
                    type = if (o % 2 == 0) LayerType.AUDIO.name else LayerType.VIDEO.name,
                    startUs = o * 1_000_000L,
                    endUs = (o + 1) * 1_000_000L,
                    laneIndex = 0,
                    zIndex = o,
                    mediaPath = "/media/d${d}_ov$o.${if (o % 2 == 0) "m4a" else "webm"}"
                )
            }
            FullProjectDraft(
                draftId = "draft_$d",
                title = "Project $d",
                project = Project(
                    clips = clips,
                    transitions = List(clips.size - 1) { com.flowcut.app.model.Transition() }
                ),
                layerItems = overlays,
                customCoverPath = "/media/cover_$d.jpg"
            )
        }

        val referenced = DraftLibraryUtils.collectReferencedMediaPaths(drafts)
        // 50 * (5 clips + 20 overlays + 1 cover) = 1300 unique referenced media paths
        assertEquals(1300, referenced.size)
        assertTrue(referenced.contains("/clips/d0_c0.mp4"))
        assertTrue(referenced.contains("/media/d49_ov19.webm"))
        assertTrue(referenced.contains("/media/d49_ov18.m4a"))
        assertTrue(referenced.contains("/media/cover_25.jpg"))
    }

    @Test
    fun pipThumbLoader_detectsAllSupportedVideoExtensions() {
        val videoPaths = listOf(
            "/storage/a.mp4",
            "/storage/b.MKV",
            "/storage/c.Mov",
            "/storage/d.webm",
            "/storage/e.3gp",
            "/storage/f.m4v",
            "/storage/g.avi",
            "/storage/h.ts",
            "/data/files/media/overlay_vid_12345"
        )
        for (p in videoPaths) {
            assertTrue("Expected video path: $p", PipThumbLoader.isVideoMediaPath(p))
        }

        val imagePaths = listOf(
            "/storage/photo.jpg",
            "/storage/photo.jpeg",
            "/storage/sticker.png",
            "/storage/banner.webp",
            "/storage/heic_photo.heic"
        )
        for (p in imagePaths) {
            assertFalse("Expected image path: $p", PipThumbLoader.isVideoMediaPath(p))
        }
    }

    @Test
    fun waveformService_diskCacheRoundTripAndMemoryBoundsAreStable() {
        val tempDir = Files.createTempDirectory("flowcut_wave_test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val service = WaveformService(diskDir = tempDir, scope = scope, samplesPerSec = 40)
            val peaks = FloatArray(400) { i -> ((i % 40) / 40f).coerceIn(0f, 1f) }
            val original = WaveformData(40, peaks)

            val outFile = File(tempDir, "sample.wave")
            WaveformService.writeToDisk(outFile, original)
            val loaded = WaveformService.readFromDisk(outFile)
            assertNotNull(loaded)
            assertEquals(40, loaded!!.samplesPerSec)
            assertEquals(400, loaded.peaks.size)
            for (i in peaks.indices) {
                assertTrue(abs(peaks[i] - loaded.peaks[i]) <= (1f / 255f) + 1e-4f)
            }

            // Verify clearMemory and trimMemory are safe even when empty
            service.trimMemory(8)
            service.trimMemory(0)
            service.clearMemory()
            assertNull(service.peek("/nonexistent.mp4"))
            service.clearDiskCache()
            assertFalse(outFile.exists())
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun clipAudioContributor_releaseIsIdempotentAndLimiterCrossfadeMathHolds() {
        val holder = SnapshotHolder(TimelineSnapshot.EMPTY)
        val contributor = ClipAudioContributor(holder)

        // Zero-frame and silent render must not throw
        val out = FloatArray(960)
        contributor.render(0L, 480, out)
        for (sample in out) {
            assertEquals(0f, sample, 1e-6f)
        }

        // Release multiple times + clear shared decoders must be completely safe
        contributor.release()
        contributor.release()
        ClipAudioContributor.releaseSharedOverlayDecoders()
        assertTrue(ClipAudioContributor.sharedOverlayDecoders.isEmpty())

        // Soft limiter never clips beyond +-1.0 even at extreme overdrive
        assertEquals(0.5f, ClipAudioContributor.softLimit(0.5f), 1e-6f)
        assertTrue(ClipAudioContributor.softLimit(100f) in 0.6f..0.995f)
        assertTrue(ClipAudioContributor.softLimit(-100f) in -0.995f..-0.6f)

        // Equal-power crossfade maintains constant energy: gainA^2 + gainB^2 == 1.0
        for (step in 0..100) {
            val p = step / 100f
            val a = ClipAudioContributor.equalPowerGainA(p)
            val b = ClipAudioContributor.equalPowerGainB(p)
            assertEquals(1.0f, a * a + b * b, 1e-4f)
        }
    }

    @Test
    fun exportCoordinator_attemptPlanStrictlyPreservesResolutionAndFpsAcrossAllFallbacks() {
        val specs = listOf(
            OutputSpec(Aspect(9, 16), 720, 30, Quality.HIGH, OutCodec.AVC),
            OutputSpec(Aspect(16, 9), 1080, 60, Quality.HIGH, OutCodec.HEVC),
            OutputSpec(Aspect(16, 9), 2160, 60, Quality.HIGH, OutCodec.AVC)
        )
        for (requested in specs) {
            val plan = ExportCoordinator.buildAttemptPlan(requested)
            assertTrue("Expected multi-tier fallback plan", plan.size >= 3)
            for (attempt in plan) {
                assertEquals("Resolution must never silently downgrade", requested.size(), attempt.spec.size())
                assertEquals("FPS must never silently downgrade", requested.fps, attempt.spec.fps)
            }
            assertFalse("First attempt should try hardware encoder", plan.first().allowSoftware)
            assertTrue("Final attempt should enable low-memory software mode", plan.last().lowMemoryMode && plan.last().softwareOnly)
        }

        val oomMsg = ExportCoordinator.formatExportErrorMessage(OutOfMemoryError("heap"), specs[2])
        assertTrue(oomMsg.contains("out of memory", ignoreCase = true))

        val spaceMsg = ExportCoordinator.formatExportErrorMessage(RuntimeException("write failed: ENOSPC"), specs[0])
        assertTrue(spaceMsg.contains("storage space", ignoreCase = true))
    }

    @Test
    fun stillClipGenerator_yuvBufferSizeAccountsForHardwareStrideAndSliceHeightPadding() {
        // Tightly packed 720x1280 YUV420 = 1,382,400 bytes
        val tight = StillClipGenerator.computeYuvInputBufferSize(
            width = 720,
            height = 1280,
            stride = 720,
            sliceHeight = 1280,
            bufferCapacity = 1_382_400
        )
        assertEquals(1_382_400, tight)

        // Qualcomm/MediaTek padded stride=768, sliceHeight=1280 -> 1,474,560 bytes
        // Must NOT truncate down to 1,382,400 bytes when bufferCapacity accommodates the stride!
        val padded = StillClipGenerator.computeYuvInputBufferSize(
            width = 720,
            height = 1280,
            stride = 768,
            sliceHeight = 1280,
            bufferCapacity = 1_572_864
        )
        assertEquals(1_474_560, padded)

        // Never exceed actual codec ByteBuffer capacity
        val clamped = StillClipGenerator.computeYuvInputBufferSize(
            width = 720,
            height = 1280,
            stride = 1024,
            sliceHeight = 1344,
            bufferCapacity = 1_500_000
        )
        assertEquals(1_500_000, clamped)
    }

    @Test
    fun stillClipGenerator_exifTransformHandlesAllEightOrientationsIncludingFlips() {
        assertFalse(StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_NORMAL).isTransformed)
        assertEquals(90, StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_ROTATE_90).rotationDegrees)
        assertEquals(180, StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_ROTATE_180).rotationDegrees)
        assertEquals(270, StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_ROTATE_270).rotationDegrees)

        val flipH = StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_FLIP_HORIZONTAL)
        assertTrue(flipH.flipHorizontal && !flipH.flipVertical && flipH.rotationDegrees == 0)

        val flipV = StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_FLIP_VERTICAL)
        assertTrue(flipV.flipVertical && !flipV.flipHorizontal && flipV.rotationDegrees == 0)

        val transpose = StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_TRANSPOSE)
        assertTrue(transpose.flipHorizontal && transpose.rotationDegrees == 90)

        val transverse = StillClipGenerator.resolveExifTransform(ExifInterface.ORIENTATION_TRANSVERSE)
        assertTrue(transverse.flipHorizontal && transverse.rotationDegrees == 270)
    }

    @Test
    fun proxyStore_recreatesDeletedDirectoryAfterClearCache() {
        val tempRoot = Files.createTempDirectory("flowcut_proxy_test").toFile()
        try {
            val proxyDir = File(tempRoot, "pip_proxies")
            val store = ProxyStore(proxyDir = proxyDir, maxBytes = 10L * 1024L * 1024L)
            assertTrue(proxyDir.exists())

            // Simulate user clearing app cache/proxy directory externally while app is alive
            assertTrue(proxyDir.deleteRecursively())
            assertFalse(proxyDir.exists())

            val key = ProxyStore.computeCacheKey("/media/pip.mp4", 4096L, 123456L)
            val tmpFile = store.getTempProxyFile(key)
            assertTrue("getTempProxyFile must recreate missing proxyDir", proxyDir.exists())
            tmpFile.writeBytes(ByteArray(2048) { 1 })

            val committed = store.commitProxy(key)
            assertNotNull("commitProxy must succeed cleanly", committed)
            assertTrue(committed!!.exists() && committed.length() == 2048L)
            assertEquals(committed.absolutePath, store.getReadyProxyPathForKey(key))
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
