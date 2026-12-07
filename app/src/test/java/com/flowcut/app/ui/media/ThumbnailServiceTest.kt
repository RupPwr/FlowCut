package com.flowcut.app.ui.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailServiceTest {

    @Test
    fun testBucketTimeUsQuantization() {
        assertEquals(0L, bucketTimeUs(0L))
        assertEquals(0L, bucketTimeUs(499_999L))
        assertEquals(500_000L, bucketTimeUs(500_000L))
        assertEquals(1_000_000L, bucketTimeUs(1_250_000L))
        assertEquals(0L, bucketTimeUs(-500_000L))
        assertEquals(1_000_000L, bucketTimeUs(1_200_000L, bucketStepUs = 1_000_000L))
    }

    @Test
    fun testTileKeyDeterminismAndUniqueness() {
        val pathA = "/storage/emulated/0/DCIM/clipA.mp4"
        val pathB = "/storage/emulated/0/DCIM/clipB.mp4"
        val key1 = tileKey(pathA, 10_000_000L)
        val key2 = tileKey(pathA, 10_000_000L)

        assertEquals(key1, key2)
        assertEquals("SHA-256 key should be 64 characters hex", 64, key1.length)
        assertNotEquals(key1, tileKey(pathB, 10_000_000L))
        assertNotEquals(key1, tileKey(pathA, 20_000_000L))
    }

    @Test
    fun testFindExactBucketIndexMatchesOnlyExactTimestamp() {
        val buckets = longArrayOf(0L, 10_000_000L, 20_000_000L, 30_000_000L)
        assertEquals(0, ThumbnailService.findExactBucketIndex(buckets, 0L))
        assertEquals(1, ThumbnailService.findExactBucketIndex(buckets, 10_000_000L))
        assertEquals(3, ThumbnailService.findExactBucketIndex(buckets, 30_000_000L))
        // Non-matching timestamps MUST return -1 (never leak neighbor segment's frame)
        assertEquals(-1, ThumbnailService.findExactBucketIndex(buckets, 5_000_000L))
        assertEquals(-1, ThumbnailService.findExactBucketIndex(buckets, 10_000_001L))
        assertEquals(-1, ThumbnailService.findExactBucketIndex(LongArray(0), 0L))
    }

    @Test
    fun testFindNearestBucketIndexInRangePreventsCrossCutLeakage() {
        val buckets = longArrayOf(0L, 10_000_000L, 20_000_000L, 50_000_000L)

        // Exact match returns even with zero fallback delta
        assertEquals(
            2,
            ThumbnailService.findNearestBucketIndexInRange(
                buckets = buckets,
                targetUs = 20_000_000L,
                minUs = 10_000_000L,
                maxUs = 40_000_000L,
                maxDeltaUs = 0L
            )
        )
        // Zero fallback delta never returns neighboring bucket
        assertEquals(
            -1,
            ThumbnailService.findNearestBucketIndexInRange(
                buckets = buckets,
                targetUs = 21_000_000L,
                minUs = 10_000_000L,
                maxUs = 40_000_000L,
                maxDeltaUs = 0L
            )
        )
    }

    @Test
    fun testStaticImagePathDetectionAndCanonicalCollapsing() {
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.jpg"))
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.JPEG"))
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.png"))
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.webp"))
        assertTrue(ThumbnailService.isStaticImagePath("/storage/solid.fcolor"))
        assertFalse(ThumbnailService.isStaticImagePath("/storage/video.mp4"))
        assertFalse(ThumbnailService.isStaticImagePath("/storage/video.mkv"))

        assertEquals(0L, ThumbnailService.canonicalExactUs("/storage/photo.png", 20_000_000L))
        assertEquals(0L, ThumbnailService.canonicalExactUs("/storage/solid.fcolor", 20_000_000L))
        assertEquals(20_000_000L, ThumbnailService.canonicalExactUs("/storage/video.mp4", 20_000_000L))
    }

    @Test
    fun testPlanAnchorTimestampsFollowsExactTenSecondCadence() {
        // 60s clip -> 6 unique timestamps at 10s cadence (zero non-10s duplicate work!)
        val oneMin = ThumbnailService.planAnchorTimestampsUs(0L, 60_000_000L)
        assertEquals(6, oneMin.size)
        assertEquals(0L, oneMin[0])
        assertEquals(10_000_000L, oneMin[1])
        assertEquals(50_000_000L, oneMin[5])

        // 15-minute clip -> 90 unique timestamps
        val fifteenMin = ThumbnailService.planAnchorTimestampsUs(0L, 900_000_000L)
        assertEquals(90, fifteenMin.size)
        assertEquals(890_000_000L, fifteenMin.last())

        // Trimmed clip [10s..28s] -> 2 segments: 10s, 20s
        val trimmed = ThumbnailService.planAnchorTimestampsUs(10_000_000L, 28_000_000L)
        assertEquals(listOf(10_000_000L, 20_000_000L), trimmed.toList())
    }

    @Test
    fun testPriorityOrderVisibleOutranksPlayheadNearAndBackgroundBatch() {
        assertTrue(ThumbnailService.PRIORITY_VISIBLE < ThumbnailService.PRIORITY_PLAYHEAD_NEAR)
        assertTrue(ThumbnailService.PRIORITY_PLAYHEAD_NEAR < ThumbnailService.PRIORITY_REFINE)
        assertTrue(ThumbnailService.PRIORITY_REFINE < ThumbnailService.PRIORITY_BACKGROUND_BATCH)

        assertTrue(ThumbnailService.shouldPersistToDisk(isAccurate = true, allowAccurateRefinement = true))
        assertFalse(ThumbnailService.shouldPersistToDisk(isAccurate = false, allowAccurateRefinement = true))
    }

    @Test
    fun testClipIdentityAndTimestampOrganizedWebpDiskCacheAndSourceInvalidation() {
        val clipA = ThumbnailService.clipIdentity("/storage/DCIM/clipA.mp4")
        val clipB = ThumbnailService.clipIdentity("/storage/DCIM/clipB.mp4")
        assertEquals(16, clipA.length)
        assertNotEquals(clipA, clipB)

        val fpV1 = ThumbnailService.computeFileFingerprint(fileLengthBytes = 10_000_000L, lastModifiedMs = 1_700_000_000_000L)
        val fpV2 = ThumbnailService.computeFileFingerprint(fileLengthBytes = 10_000_000L, lastModifiedMs = 1_700_000_050_000L)
        assertNotEquals(fpV1, fpV2)

        val relV1 = ThumbnailService.diskRelativePath(clipA, 20_000_000L, fpV1)
        val relV2 = ThumbnailService.diskRelativePath(clipA, 20_000_000L, fpV2)

        assertTrue(relV1.startsWith("clip_$clipA/v3_20000000_"))
        assertTrue(relV1.endsWith(".webp"))
        assertNotEquals("Modified source must produce distinct disk path", relV1, relV2)

        val stem = ThumbnailService.v3DiskFileName(20_000_000L, fpV1).removeSuffix(".webp")
        assertEquals(20_000_000L, ThumbnailService.parseV3TimestampUs(stem))
        assertNull(ThumbnailService.parseV3TimestampUs("v2_legacy_key"))
    }

    @Test
    fun testSmoothRevealAlphaTransitionOver180Ms() {
        val readyAt = 1_000L
        assertEquals(0f, ThumbnailService.computeRevealAlpha(readyAt, 1_000L), 0.001f)
        val midAlpha = ThumbnailService.computeRevealAlpha(readyAt, 1_090L)
        assertTrue("Midpoint alpha should be smoothly between 0.5 and 0.9, got $midAlpha", midAlpha in 0.5f..0.9f)
        assertEquals(1f, ThumbnailService.computeRevealAlpha(readyAt, 1_180L), 0.001f)
        assertEquals(1f, ThumbnailService.computeRevealAlpha(readyAt, 2_000L), 0.001f)
    }

    @Test
    fun testImportSchedulesAll90TenSecondSegmentsAndDemotesOffscreenInsteadOfDropping() {
        val tempDir = java.nio.file.Files.createTempDirectory("thumb_test_batch").toFile()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
        )
        try {
            val service = ThumbnailService(diskDir = tempDir, scope = scope)
            // Keep workers paused in DISK_ONLY so we can inspect queue invariants deterministically
            service.throttleMode = { ThumbnailService.ThrottleMode.DISK_ONLY }

            val clipPath = "/nonexistent/clip_15min.mp4"
            val spec = ThumbnailService.ClipSegmentSpec(
                path = clipPath,
                durationUs = 900_000_000L, // 15 minutes = 90 segments
                sourceInUs = 0L,
                sourceOutUs = 900_000_000L,
                timelineStartUs = 0L
            )
            service.scheduleImportBatchGeneration(listOf(spec), priorityPlayheadUs = 0L)

            val deadline = System.currentTimeMillis() + 3_000L
            while (service.pendingTaskCountForTest() < 90 && System.currentTimeMillis() < deadline) {
                Thread.sleep(15L)
            }
            assertEquals("All 90 ten-second segments must be enqueued", 90, service.pendingTaskCountForTest())
            assertEquals(ThumbnailService.PRIORITY_PLAYHEAD_NEAR, service.pendingPriorityForTest(clipPath, 0L))
            assertEquals(ThumbnailService.PRIORITY_BACKGROUND_BATCH, service.pendingPriorityForTest(clipPath, 500_000_000L))

            // Scroll viewport to 400s..410s without passing backgroundBatchRequests (simulating scrub):
            // previously foreground 0s..30s tiles MUST be demoted to PRIORITY_BACKGROUND_BATCH, NOT dropped!
            val newVisible = listOf(
                ThumbnailService.TileRequest.exact(clipPath, 400_000_000L),
                ThumbnailService.TileRequest.exact(clipPath, 410_000_000L)
            )
            service.updateViewportAndBackgroundBatches(
                visibleRequests = newVisible,
                playheadNearRequests = emptyList(),
                backgroundBatchRequests = emptyList(),
                onChanged = {}
            )

            assertEquals("No uncompleted segments may be dropped on viewport move", 90, service.pendingTaskCountForTest())
            assertEquals(ThumbnailService.PRIORITY_VISIBLE, service.pendingPriorityForTest(clipPath, 400_000_000L))
            assertEquals(ThumbnailService.PRIORITY_BACKGROUND_BATCH, service.pendingPriorityForTest(clipPath, 0L))

            // Pruning removed clips removes old clip queue cleanly
            service.prunePendingForPathsNotIn(setOf("/other/active_clip.mp4"))
            assertEquals(0, service.pendingTaskCountForTest())
            service.clearMemory()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testAutoResumptionWatcherDrainsStrandedQueueAfterDeferralClears() {
        val tempDir = java.nio.file.Files.createTempDirectory("thumb_test_resume").toFile()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
        )
        try {
            val deferred = java.util.concurrent.atomic.AtomicBoolean(true)
            val service = ThumbnailService(diskDir = tempDir, scope = scope)
            service.throttleMode = {
                if (deferred.get()) ThumbnailService.ThrottleMode.DISK_ONLY else ThumbnailService.ThrottleMode.FULL
            }

            val clipPath = "/nonexistent/clip_resume.mp4"
            val spec = ThumbnailService.ClipSegmentSpec(
                path = clipPath,
                durationUs = 60_000_000L, // 1 min = 6 segments
                sourceInUs = 0L,
                sourceOutUs = 60_000_000L
            )
            service.scheduleImportBatchGeneration(listOf(spec), priorityPlayheadUs = 0L)

            val enqueueDeadline = System.currentTimeMillis() + 3_000L
            while (service.pendingTaskCountForTest() < 6 && System.currentTimeMillis() < enqueueDeadline) {
                Thread.sleep(15L)
            }
            assertEquals(6, service.pendingTaskCountForTest())

            // Flip deferral off WITHOUT calling notifyThrottleStateChanged():
            // simulates BackgroundWorkGate 250ms settle cooldown expiring silently.
            deferred.set(false)

            val drainDeadline = System.currentTimeMillis() + 3_000L
            while (service.pendingTaskCountForTest() > 0 && System.currentTimeMillis() < drainDeadline) {
                Thread.sleep(25L)
            }
            assertEquals(
                "Resumption watcher must automatically wake decode workers once deferral clears",
                0,
                service.pendingTaskCountForTest()
            )
            service.clearMemory()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testDiskCachedSegmentsAcrossFullClipRemainQueuedForRamHydrationOnScrollAndImport() {
        val tempDir = java.nio.file.Files.createTempDirectory("thumb_test_full_clip_hydrate").toFile()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
        )
        try {
            val service = ThumbnailService(diskDir = tempDir, scope = scope)
            service.throttleMode = { ThumbnailService.ThrottleMode.DISK_ONLY }

            val clipPath = "/nonexistent/clip_cached_15min.mp4"
            // Simulate all 90 ten-second segments already persisted on disk (e.g., reopened draft)
            for (segIdx in 0 until 90) {
                service.markKnownOnDiskForTest(clipPath, segIdx.toLong() * 10_000_000L)
            }

            // Viewport is at 0s..20s, remaining 88 segments are off-screen background batches.
            // None of the disk-cached segments may be skipped while still absent from RAM!
            val visible = listOf(
                ThumbnailService.TileRequest.exact(clipPath, 0L),
                ThumbnailService.TileRequest.exact(clipPath, 10_000_000L)
            )
            val background = (2 until 90).map { segIdx ->
                ThumbnailService.TileRequest.exact(clipPath, segIdx.toLong() * 10_000_000L)
            }
            service.updateViewportAndBackgroundBatches(
                visibleRequests = visible,
                playheadNearRequests = emptyList(),
                backgroundBatchRequests = background,
                activeClipPaths = setOf(clipPath),
                onChanged = {}
            )

            assertEquals(
                "All 90 disk-cached segments must stay queued for RAM hydration across the full clip",
                90,
                service.pendingTaskCountForTest()
            )
            assertEquals(ThumbnailService.PRIORITY_VISIBLE, service.pendingPriorityForTest(clipPath, 0L))
            assertEquals(ThumbnailService.PRIORITY_BACKGROUND_BATCH, service.pendingPriorityForTest(clipPath, 890_000_000L))

            // Scroll playhead far away to 700s..710s: previously visible 0s..10s tiles (even though
            // known on disk) MUST be demoted to background hydration, NEVER dropped!
            service.updateViewportAndBackgroundBatches(
                visibleRequests = listOf(
                    ThumbnailService.TileRequest.exact(clipPath, 700_000_000L),
                    ThumbnailService.TileRequest.exact(clipPath, 710_000_000L)
                ),
                playheadNearRequests = emptyList(),
                backgroundBatchRequests = emptyList(),
                activeClipPaths = setOf(clipPath),
                onChanged = {}
            )
            assertEquals(
                "Scrolling away must not drop unhydrated disk-cached clip segments",
                90,
                service.pendingTaskCountForTest()
            )
            assertEquals(ThumbnailService.PRIORITY_BACKGROUND_BATCH, service.pendingPriorityForTest(clipPath, 0L))
            assertEquals(ThumbnailService.PRIORITY_VISIBLE, service.pendingPriorityForTest(clipPath, 700_000_000L))
            assertEquals(1f, ThumbnailService.computeRevealAlpha(0L, 5_000L), 0.001f)
            service.clearMemory()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            tempDir.deleteRecursively()
        }
    }
}
