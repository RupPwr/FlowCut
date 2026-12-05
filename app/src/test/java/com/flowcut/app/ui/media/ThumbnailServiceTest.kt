package com.flowcut.app.ui.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailServiceTest {

    @Test
    fun testBucketTimeUsQuantization() {
        // Default bucket step = 500_000 us (500 ms)
        assertEquals(0L, bucketTimeUs(0L))
        assertEquals(0L, bucketTimeUs(100_000L))
        assertEquals(0L, bucketTimeUs(250_000L))
        assertEquals(0L, bucketTimeUs(499_999L))

        assertEquals(500_000L, bucketTimeUs(500_000L))
        assertEquals(500_000L, bucketTimeUs(750_000L))
        assertEquals(500_000L, bucketTimeUs(999_999L))

        assertEquals(1_000_000L, bucketTimeUs(1_000_000L))
        assertEquals(1_000_000L, bucketTimeUs(1_250_000L))

        // Negative timeUs clamped to 0
        assertEquals(0L, bucketTimeUs(-500_000L))
        assertEquals(0L, bucketTimeUs(-1L))

        // Custom bucket step (1_000_000 us = 1s)
        assertEquals(0L, bucketTimeUs(800_000L, bucketStepUs = 1_000_000L))
        assertEquals(1_000_000L, bucketTimeUs(1_200_000L, bucketStepUs = 1_000_000L))
        assertEquals(2_000_000L, bucketTimeUs(2_000_000L, bucketStepUs = 1_000_000L))
    }

    @Test
    fun testTileKeyDeterminismAndUniqueness() {
        val pathA = "/storage/emulated/0/DCIM/clipA.mp4"
        val pathB = "/storage/emulated/0/DCIM/clipB.mp4"
        val bucket1 = 500_000L
        val bucket2 = 1_000_000L

        val key1 = tileKey(pathA, bucket1)
        val key2 = tileKey(pathA, bucket1)

        // Deterministic
        assertEquals(key1, key2)
        assertEquals("SHA-256 key should be 64 characters hex", 64, key1.length)

        // Path sensitivity
        val keyDifferentPath = tileKey(pathB, bucket1)
        assertNotEquals(key1, keyDifferentPath)

        // Bucket time sensitivity
        val keyDifferentBucket = tileKey(pathA, bucket2)
        assertNotEquals(key1, keyDifferentBucket)
    }

    @Test
    fun testFindNearestBucketIndexExactAndFallback() {
        val buckets = longArrayOf(0L, 1_000_000L, 4_000_000L)
        val maxDelta = 2_000_000L

        // Empty array
        assertEquals(-1, ThumbnailService.findNearestBucketIndex(LongArray(0), 500_000L, maxDelta))

        // Exact matches
        assertEquals(0, ThumbnailService.findNearestBucketIndex(buckets, 0L, maxDelta))
        assertEquals(1, ThumbnailService.findNearestBucketIndex(buckets, 1_000_000L, maxDelta))
        assertEquals(2, ThumbnailService.findNearestBucketIndex(buckets, 4_000_000L, maxDelta))

        // Nearest neighbor within maxDelta
        assertEquals(0, ThumbnailService.findNearestBucketIndex(buckets, 400_000L, maxDelta))
        assertEquals(1, ThumbnailService.findNearestBucketIndex(buckets, 600_000L, maxDelta))
        assertEquals(1, ThumbnailService.findNearestBucketIndex(buckets, 2_000_000L, maxDelta))
        assertEquals(2, ThumbnailService.findNearestBucketIndex(buckets, 3_000_000L, maxDelta))
        assertEquals(2, ThumbnailService.findNearestBucketIndex(buckets, 6_000_000L, maxDelta))

        // Outside maxDelta returns -1
        assertEquals(-1, ThumbnailService.findNearestBucketIndex(buckets, 7_000_000L, maxDelta))
        assertEquals(-1, ThumbnailService.findNearestBucketIndex(longArrayOf(10_000_000L), 0L, maxDelta))
    }

    @Test
    fun testStaticImagePathDetection() {
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.jpg"))
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.JPEG"))
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.png"))
        assertTrue(ThumbnailService.isStaticImagePath("/storage/photo.webp"))
        assertFalse(ThumbnailService.isStaticImagePath("/storage/video.mp4"))
        assertFalse(ThumbnailService.isStaticImagePath("/storage/video.mkv"))
        assertFalse(ThumbnailService.isStaticImagePath("/storage/no_extension"))
    }

    @Test
    fun testPlanAnchorTimestampsUsCoverageAndBounds() {
        // Short 6s clip: 2s minimum step -> 0s, 2s, 4s, 6s
        val shortAnchors = ThumbnailService.planAnchorTimestampsUs(0L, 6_000_000L, maxAnchors = 20)
        assertTrue("Expected 4 anchors for 6s clip, got ${shortAnchors.size}", shortAnchors.size == 4)
        assertEquals(0L, shortAnchors[0])
        assertEquals(2_000_000L, shortAnchors[1])
        assertEquals(4_000_000L, shortAnchors[2])
        assertEquals(6_000_000L, shortAnchors[3])

        // Long 120s clip: capped at maxAnchors = 20 with uniform bucket-aligned steps
        val longAnchors = ThumbnailService.planAnchorTimestampsUs(0L, 120_000_000L, maxAnchors = 20)
        assertTrue("Anchor count must not exceed maxAnchors", longAnchors.size in 1..20)
        for (i in 1 until longAnchors.size) {
            assertTrue("Anchors must be non-decreasing", longAnchors[i] >= longAnchors[i - 1])
            assertEquals("Anchors must align to 500ms buckets", 0L, longAnchors[i] % 500_000L)
        }

        // Trimmed clip starting at 10s..18s stays inside source range
        val trimmedAnchors = ThumbnailService.planAnchorTimestampsUs(10_000_000L, 18_000_000L, maxAnchors = 20)
        assertEquals(10_000_000L, trimmedAnchors.first())
        assertTrue(trimmedAnchors.last() <= 18_000_000L)
    }

    @Test
    fun testPriorityOrderAndDiskCacheAntiPoisoning() {
        // Visible on-screen tiles and visible refinement MUST outrank off-screen prefetch and anchors
        assertTrue(ThumbnailService.PRIORITY_VISIBLE < ThumbnailService.PRIORITY_REFINE)
        assertTrue(ThumbnailService.PRIORITY_REFINE < ThumbnailService.PRIORITY_PREFETCH)
        assertTrue(ThumbnailService.PRIORITY_PREFETCH < ThumbnailService.PRIORITY_ANCHOR)

        // Accurate frames always persist; coarse sync frames NEVER persist on refinement-capable devices
        assertTrue(ThumbnailService.shouldPersistToDisk(isAccurate = true, allowAccurateRefinement = true))
        assertFalse(ThumbnailService.shouldPersistToDisk(isAccurate = false, allowAccurateRefinement = true))
        // On ultra-low devices where accurate refinement is disabled, sync frames may persist
        assertTrue(ThumbnailService.shouldPersistToDisk(isAccurate = false, allowAccurateRefinement = false))
    }

    @Test
    fun testStaticImageCanonicalBucketCollapsesAllTimestamps() {
        assertEquals(0L, ThumbnailService.canonicalBucketUs("/storage/photo.jpg", 0L))
        assertEquals(0L, ThumbnailService.canonicalBucketUs("/storage/photo.png", 4_500_000L))
        assertEquals(0L, ThumbnailService.canonicalBucketUs("/storage/photo.WEBP", 12_750_000L))
        assertEquals(4_500_000L, ThumbnailService.canonicalBucketUs("/storage/video.mp4", 4_750_000L))
    }

    @Test
    fun testFindNearestBucketIndexInRangePreventsCrossCutLeakage() {
        val buckets = longArrayOf(0L, 1_000_000L, 2_000_000L, 5_000_000L)

        // Trimmed clip [1.35s..4.0s]: target 1.35s cannot fall back to 1.0s (outside trim range!)
        assertEquals(
            2,
            ThumbnailService.findNearestBucketIndexInRange(
                buckets = buckets,
                targetUs = 1_350_000L,
                minUs = 1_350_000L,
                maxUs = 4_000_000L,
                maxDeltaUs = 1_000_000L
            )
        )
        // If NO cached tile exists inside [1.35s..1.9s], returns -1 instead of leaking 1.0s or 2.0s!
        assertEquals(
            -1,
            ThumbnailService.findNearestBucketIndexInRange(
                buckets = buckets,
                targetUs = 1_500_000L,
                minUs = 1_350_000L,
                maxUs = 1_900_000L,
                maxDeltaUs = 1_500_000L
            )
        )
        // Exact match returns immediately even with zero fallback delta
        assertEquals(
            2,
            ThumbnailService.findNearestBucketIndexInRange(
                buckets = buckets,
                targetUs = 2_000_000L,
                minUs = 1_350_000L,
                maxUs = 4_000_000L,
                maxDeltaUs = 0L
            )
        )
    }

    @Test
    fun testExactTileRequestPreservesFineTimestampsAndCollapsesStaticImages() {
        val r0 = ThumbnailService.TileRequest.exact("/storage/video.mp4", 0L)
        val rQuarter = ThumbnailService.TileRequest.exact("/storage/video.mp4", 250_000L)
        val rTrimStart = ThumbnailService.TileRequest.exact("/storage/video.mp4", 1_350_000L)
        val rPhoto = ThumbnailService.TileRequest.exact("/storage/photo.png", 1_350_000L)

        assertEquals(0L, r0.bucketUs)
        assertEquals(250_000L, rQuarter.bucketUs)
        assertEquals(1_350_000L, rTrimStart.bucketUs)
        assertEquals(0L, rPhoto.bucketUs)
        assertNotEquals(r0.key, rQuarter.key)
    }

    @Test
    fun testVersionedDiskTileNameAndFileFingerprintInvalidation() {
        val baseKey = tileKey("/storage/video.mp4", 1_350_000L)
        val fpV1 = ThumbnailService.computeFileFingerprint(fileLengthBytes = 10_000_000L, lastModifiedMs = 1_700_000_000_000L)
        val fpV2 = ThumbnailService.computeFileFingerprint(fileLengthBytes = 10_000_000L, lastModifiedMs = 1_700_000_050_000L)

        assertNotEquals(fpV1, fpV2)
        val stemV1 = ThumbnailService.diskTileName(baseKey, fpV1)
        val stemV2 = ThumbnailService.diskTileName(baseKey, fpV2)

        assertTrue(stemV1.startsWith("v2_"))
        assertNotEquals(stemV1, stemV2)
        assertEquals(baseKey, ThumbnailService.extractBaseTileKey(stemV1))
        assertEquals(baseKey, ThumbnailService.extractBaseTileKey(stemV2))
        assertEquals(null, ThumbnailService.extractBaseTileKey(baseKey))
    }

    @Test
    fun testTrimmedClipAnchorStartsAtExactTrimIn() {
        val anchors = ThumbnailService.planAnchorTimestampsUs(1_350_000L, 8_000_000L, maxAnchors = 10)
        assertTrue(anchors.isNotEmpty())
        assertEquals(1_350_000L, anchors.first())
        for (t in anchors) {
            assertTrue("Anchor $t must stay inside trimmed source bounds", t in 1_350_000L..8_000_000L)
        }
    }
}
