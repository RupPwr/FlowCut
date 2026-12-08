package com.flowcut.app.ui.media

import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.DeviceTier
import com.flowcut.app.engine.perf.GpuTier
import com.flowcut.app.engine.perf.Level
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Five-level hardware capability classification tailored for Android 11+ (API 30–36)
 * thumbnail decoding across entry-level, mid-range, high-end, and flagship SoCs.
 */
enum class ThumbnailTier {
    ULTRA_LOW,
    LOW,
    MID,
    HIGH,
    FLAGSHIP
}

/**
 * Unified adaptive execution profile controlling all thumbnail producers across FlowCut
 * (Timeline 10-second filmstrip, PIP track, Pre-Edit trim scrubber, and Gallery grid).
 *
 * Strictly pure Kotlin (zero `android.*` dependencies) for deterministic JVM verification.
 */
data class ThumbnailProfile(
    val tier: ThumbnailTier,
    val governorLevel: Level = Level.FULL,
    val tileWidthPx: Int,
    val tileHeightPx: Int,
    val maxDecodeWorkers: Int,
    val maxRetrieverSlots: Int,
    val maxMemEntries: Int,
    val maxMemBytes: Long,
    val maxDiskBytes: Long,
    val jpegQuality: Int,
    val accurateDecodeBudgetMs: Long,
    val accurateSlowStreakThreshold: Int,
    val accurateCooldownMs: Long,
    val allowAccurateRefinement: Boolean,
    val allowLiveSingleLaneWhileScrub: Boolean,
    val allowLiveSingleLaneWhilePlaying: Boolean,
    val slowScrubMaxPxPerSec: Float,
    val idleRetrieverReleaseMs: Long,
    val maxAnchorsPerClip: Int,
    val maxTotalAnchors: Int,
    val maxBatchRequests: Int,
    val galleryDecodeParallelism: Int,
    val galleryThumbSizePx: Int,
    val pipThumbMaxEntries: Int,
    val pipDecodeParallelism: Int,
    val pipThumbSizePx: Int,
    val preEditFilmstripCount: Int,
    val preEditThumbWidthPx: Int,
    val preEditThumbHeightPx: Int,
    val gpuTier: GpuTier = GpuTier.MID,
    val notifyThrottleMs: Long = 32L,
    val interTileYieldMs: Long = 2L,
    val maxGpuTextureBytes: Long = 1L * 1024L * 1024L,
    /** Number of off-screen 10-second segments processed per background batch before yielding. */
    val backgroundBatchSize: Int = 8,
    /** Cooperative yield (ms) between tiles when decoding at low priority during playback. */
    val playbackDecodeYieldMs: Long = 48L,
    /** Lossy WebP compression quality (0..100) targeting ~4-5 MB total disk cache for 90 tiles. */
    val webpQuality: Int = jpegQuality
) {
    companion object {
        /** Canonical 10-second segment cadence: 1 min = 6, 7m30s = 45, 15 min = 90 thumbnails. */
        val SEGMENT_DURATION_US: Long = TimeUnit.SECONDS.toMicros(10L)

        /** Target disk cache cap (~4.5-5 MB for 90 thumbnails in lossy WebP format). */
        const val TARGET_DISK_CACHE_BYTES_LOW: Long = 4L * 1024L * 1024L
        const val TARGET_DISK_CACHE_BYTES_MID: Long = 4_718_592L // 4.5 MB
        const val TARGET_DISK_CACHE_BYTES_HIGH: Long = 5L * 1024L * 1024L // 5.0 MB

        val DEFAULT_MID: ThumbnailProfile = ThumbnailProfile(
            tier = ThumbnailTier.MID,
            governorLevel = Level.FULL,
            tileWidthPx = 128,
            tileHeightPx = 72,
            maxDecodeWorkers = 2,
            maxRetrieverSlots = 2,
            maxMemEntries = 180,
            maxMemBytes = 3_840L * 1024L, // ~3.75 MB RGB_565 (~18 KB/tile -> holds full clips cleanly)
            maxDiskBytes = TARGET_DISK_CACHE_BYTES_MID,
            jpegQuality = 75,
            accurateDecodeBudgetMs = 220L,
            accurateSlowStreakThreshold = 4,
            accurateCooldownMs = 15_000L,
            allowAccurateRefinement = true,
            allowLiveSingleLaneWhileScrub = true,
            allowLiveSingleLaneWhilePlaying = true,
            slowScrubMaxPxPerSec = 850f,
            idleRetrieverReleaseMs = 2_400L,
            maxAnchorsPerClip = 90,
            maxTotalAnchors = 180,
            maxBatchRequests = 128,
            galleryDecodeParallelism = 3,
            galleryThumbSizePx = 224,
            pipThumbMaxEntries = 128,
            pipDecodeParallelism = 2,
            pipThumbSizePx = 96,
            preEditFilmstripCount = 8,
            preEditThumbWidthPx = 128,
            preEditThumbHeightPx = 72,
            gpuTier = GpuTier.MID,
            notifyThrottleMs = 36L,
            interTileYieldMs = 4L,
            maxGpuTextureBytes = 3_840L * 1024L,
            backgroundBatchSize = 8,
            playbackDecodeYieldMs = 56L,
            webpQuality = 75
        )
    }
}

/**
 * Pure-Kotlin hardware & runtime capability resolver and canonical 10-second segment planner
 * for the FlowCut Timeline Thumbnail System.
 *
 * Guarantees:
 * - Strict 10-second segment frequency: 1 min = 6, 7m30s = 45, 15 min = 90 unique thumbnails,
 *   including any final partial segment.
 * - Low-resolution yet crisp aspect-preserving RGB_565 dimensions (`96x54` .. `160x90`, ~10–28 KB
 *   per tile in RAM) compressed as Android 11+ `WEBP_LOSSY` with a tight 4–5 MB disk cache budget.
 * - Tier-adapted LRU RAM budgets (`100..320` entries, `1.5–9.5 MB`) keep every loaded thumbnail
 *   of active timeline clips resident across scrolling and playhead movement without evicting
 *   clip tiles around the playhead, while still bounding RAM cleanly and shrinking under OS
 *   low-memory emergencies.
 * - Always reserves at least 2 hardware AVC decoder slots for PreviewRenderer / ExportEngine
 *   so background thumbnail extraction never causes MediaCodec exhaustion.
 * - Adapts batch size, worker parallelism, memory usage, and playback throttling smoothly across
 *   Android 11+ low-end, mid-range, and high-end/flagship devices.
 */
object ThumbnailCapabilityPolicy {

    /** Canonical 10-second segment interval in microseconds (Rule R5). */
    val SEGMENT_DURATION_US: Long = ThumbnailProfile.SEGMENT_DURATION_US

    /** Safety margin before clip EOF (~1 frame at 30fps) so decoders never return null at exact end. */
    private const val EOF_SAFETY_MARGIN_US: Long = 33_333L

    /**
     * Maps the unified [DeviceTier] from [DeviceCapabilityMatrix] 1:1 to [ThumbnailTier].
     */
    fun classifyTier(matrix: DeviceCapabilityMatrix): ThumbnailTier = when (matrix.deviceTier) {
        DeviceTier.ULTRA_LOW -> ThumbnailTier.ULTRA_LOW
        DeviceTier.LOW -> ThumbnailTier.LOW
        DeviceTier.MID -> ThumbnailTier.MID
        DeviceTier.HIGH -> ThumbnailTier.HIGH
        DeviceTier.FLAGSHIP -> ThumbnailTier.FLAGSHIP
    }

    /**
     * Classifies a device into one of 5 thumbnail performance tiers via [DeviceCapabilityMatrix]
     * (single source of truth).
     */
    fun classifyTier(device: DeviceProfile): ThumbnailTier =
        classifyTier(DeviceCapabilityMatrix.resolve(device))

    /**
     * Resolves an effective [ThumbnailProfile] combining static RAM/CPU/GPU hardware capabilities
     * with live runtime telemetry (QualityGovernor level, thermal throttling, low memory).
     */
    fun resolve(
        device: DeviceProfile,
        governorLevel: Level = Level.FULL,
        isThermalThrottling: Boolean = false,
        isMemoryLow: Boolean = false
    ): ThumbnailProfile = resolve(
        matrix = DeviceCapabilityMatrix.resolve(device),
        governorLevel = governorLevel,
        isThermalThrottling = isThermalThrottling,
        isMemoryLow = isMemoryLow
    )

    fun resolve(
        matrix: DeviceCapabilityMatrix,
        governorLevel: Level = Level.FULL,
        isThermalThrottling: Boolean = false,
        isMemoryLow: Boolean = false
    ): ThumbnailProfile {
        val device = matrix.profile
        val tier = classifyTier(matrix)
        val resolvedGpuTier = matrix.gpuTier

        // Reserve at least 2 HW video decoders for PreviewRenderer (main clip + transition/PIP)
        val safeCodecHeadroom = (device.hwAvcDecInstances - 2).coerceAtLeast(1)

        val base = when (tier) {
            ThumbnailTier.ULTRA_LOW -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 96,
                tileHeightPx = 54,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = 100, // 96x54 RGB_565 ~= 10.1 KB/tile -> 90 tiles ~= 0.91 MB
                maxMemBytes = 1_536L * 1024L, // 1.5 MB
                maxDiskBytes = ThumbnailProfile.TARGET_DISK_CACHE_BYTES_LOW,
                jpegQuality = 68,
                accurateDecodeBudgetMs = 180L,
                accurateSlowStreakThreshold = 3,
                accurateCooldownMs = 25_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                slowScrubMaxPxPerSec = 0f,
                idleRetrieverReleaseMs = 1_000L,
                maxAnchorsPerClip = 90,
                maxTotalAnchors = 100,
                maxBatchRequests = 64,
                galleryDecodeParallelism = 2,
                galleryThumbSizePx = 180,
                pipThumbMaxEntries = 64,
                pipDecodeParallelism = 1,
                pipThumbSizePx = 80,
                preEditFilmstripCount = 6,
                preEditThumbWidthPx = 96,
                preEditThumbHeightPx = 54,
                gpuTier = device.gpuTier,
                notifyThrottleMs = 72L,
                interTileYieldMs = 16L,
                maxGpuTextureBytes = 1_536L * 1024L,
                backgroundBatchSize = 4,
                playbackDecodeYieldMs = 120L,
                webpQuality = 68
            )

            ThumbnailTier.LOW -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 112,
                tileHeightPx = 63,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = 128, // 112x63 RGB_565 ~= 13.8 KB/tile -> 90 tiles ~= 1.24 MB
                maxMemBytes = 2_304L * 1024L, // 2.25 MB
                maxDiskBytes = 4_404_019L, // ~4.2 MB
                jpegQuality = 72,
                accurateDecodeBudgetMs = 200L,
                accurateSlowStreakThreshold = 3,
                accurateCooldownMs = 20_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                slowScrubMaxPxPerSec = 450f,
                idleRetrieverReleaseMs = 1_400L,
                maxAnchorsPerClip = 90,
                maxTotalAnchors = 128,
                maxBatchRequests = 96,
                galleryDecodeParallelism = 2,
                galleryThumbSizePx = 200,
                pipThumbMaxEntries = 96,
                pipDecodeParallelism = 1,
                pipThumbSizePx = 88,
                preEditFilmstripCount = 8,
                preEditThumbWidthPx = 112,
                preEditThumbHeightPx = 63,
                gpuTier = device.gpuTier,
                notifyThrottleMs = 48L,
                interTileYieldMs = 8L,
                maxGpuTextureBytes = 2_304L * 1024L,
                backgroundBatchSize = 6,
                playbackDecodeYieldMs = 96L,
                webpQuality = 72
            )

            ThumbnailTier.MID -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 128,
                tileHeightPx = 72,
                maxDecodeWorkers = minOf(2, safeCodecHeadroom),
                maxRetrieverSlots = minOf(2, safeCodecHeadroom),
                maxMemEntries = 180, // 128x72 RGB_565 ~= 18.0 KB/tile -> 90 tiles ~= 1.62 MB
                maxMemBytes = 3_840L * 1024L, // 3.75 MB
                maxDiskBytes = ThumbnailProfile.TARGET_DISK_CACHE_BYTES_MID, // 4.5 MB
                jpegQuality = 75,
                accurateDecodeBudgetMs = 240L,
                accurateSlowStreakThreshold = 4,
                accurateCooldownMs = 18_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = safeCodecHeadroom >= 2,
                allowLiveSingleLaneWhilePlaying = safeCodecHeadroom >= 2,
                slowScrubMaxPxPerSec = 850f,
                idleRetrieverReleaseMs = 2_400L,
                maxAnchorsPerClip = 90,
                maxTotalAnchors = 180,
                maxBatchRequests = 128,
                galleryDecodeParallelism = 3,
                galleryThumbSizePx = 224,
                pipThumbMaxEntries = 128,
                pipDecodeParallelism = 2,
                pipThumbSizePx = 96,
                preEditFilmstripCount = 8,
                preEditThumbWidthPx = 128,
                preEditThumbHeightPx = 72,
                gpuTier = device.gpuTier,
                notifyThrottleMs = 36L,
                interTileYieldMs = 4L,
                maxGpuTextureBytes = 3_840L * 1024L,
                backgroundBatchSize = 8,
                playbackDecodeYieldMs = 64L,
                webpQuality = 75
            )

            ThumbnailTier.HIGH -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 144,
                tileHeightPx = 81,
                maxDecodeWorkers = minOf(2, safeCodecHeadroom),
                maxRetrieverSlots = minOf(2, safeCodecHeadroom),
                maxMemEntries = 240, // 144x81 RGB_565 ~= 22.8 KB/tile -> 90 tiles ~= 2.05 MB
                maxMemBytes = 6_144L * 1024L, // 6.0 MB
                maxDiskBytes = ThumbnailProfile.TARGET_DISK_CACHE_BYTES_HIGH, // 5.0 MB
                jpegQuality = 78,
                accurateDecodeBudgetMs = 280L,
                accurateSlowStreakThreshold = 4,
                accurateCooldownMs = 14_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = true,
                allowLiveSingleLaneWhilePlaying = safeCodecHeadroom >= 2,
                slowScrubMaxPxPerSec = 1_150f,
                idleRetrieverReleaseMs = 3_200L,
                maxAnchorsPerClip = 90,
                maxTotalAnchors = 240,
                maxBatchRequests = 128,
                galleryDecodeParallelism = 4,
                galleryThumbSizePx = 256,
                pipThumbMaxEntries = 160,
                pipDecodeParallelism = 2,
                pipThumbSizePx = 112,
                preEditFilmstripCount = 10,
                preEditThumbWidthPx = 144,
                preEditThumbHeightPx = 81,
                gpuTier = device.gpuTier,
                notifyThrottleMs = 28L,
                interTileYieldMs = 2L,
                maxGpuTextureBytes = 6_144L * 1024L,
                backgroundBatchSize = 12,
                playbackDecodeYieldMs = 48L,
                webpQuality = 78
            )

            ThumbnailTier.FLAGSHIP -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 160,
                tileHeightPx = 90,
                maxDecodeWorkers = minOf(3, safeCodecHeadroom),
                maxRetrieverSlots = minOf(3, safeCodecHeadroom),
                maxMemEntries = 320, // 160x90 RGB_565 ~= 28.1 KB/tile -> 90 tiles ~= 2.53 MB
                maxMemBytes = 9_728L * 1024L, // 9.5 MB
                maxDiskBytes = ThumbnailProfile.TARGET_DISK_CACHE_BYTES_HIGH, // 5.0 MB
                jpegQuality = 80,
                accurateDecodeBudgetMs = 320L,
                accurateSlowStreakThreshold = 5,
                accurateCooldownMs = 10_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = true,
                allowLiveSingleLaneWhilePlaying = safeCodecHeadroom >= 3,
                slowScrubMaxPxPerSec = 1_450f,
                idleRetrieverReleaseMs = 4_000L,
                maxAnchorsPerClip = 90,
                maxTotalAnchors = 320,
                maxBatchRequests = 128,
                galleryDecodeParallelism = 4,
                galleryThumbSizePx = 280,
                pipThumbMaxEntries = 192,
                pipDecodeParallelism = 2,
                pipThumbSizePx = 128,
                preEditFilmstripCount = 10,
                preEditThumbWidthPx = 160,
                preEditThumbHeightPx = 90,
                gpuTier = device.gpuTier,
                notifyThrottleMs = 24L,
                interTileYieldMs = 0L,
                maxGpuTextureBytes = 9_728L * 1024L,
                backgroundBatchSize = 16,
                playbackDecodeYieldMs = 36L,
                webpQuality = 80
            )
        }

        // Adapt RAM/GPU budgets to Dalvik heap class (~3.1% of heap) & weak-GPU upload throttling
        val heapSafeBytes = (device.memoryClassMb.toLong().coerceAtLeast(64L) * 1024L * 1024L) / 32L
        var adapted = base.copy(
            maxMemBytes = minOf(base.maxMemBytes, heapSafeBytes).coerceAtLeast(1_536L * 1024L),
            maxGpuTextureBytes = minOf(base.maxGpuTextureBytes, heapSafeBytes).coerceAtLeast(1_536L * 1024L)
        )
        if (resolvedGpuTier == GpuTier.LOW && tier != ThumbnailTier.ULTRA_LOW) {
            // Weak GPU paired with mid/high RAM: batch UI invalidations and throttle GPU upload rate
            // while still retaining a full 90-tile RGB_565 clip in RAM (~1.6-2.0 MB) so scrolling
            // never flashes blank placeholders.
            adapted = adapted.copy(
                gpuTier = resolvedGpuTier,
                notifyThrottleMs = maxOf(adapted.notifyThrottleMs, 56L),
                interTileYieldMs = maxOf(adapted.interTileYieldMs, 8L),
                maxGpuTextureBytes = minOf(adapted.maxGpuTextureBytes, 2_048L * 1024L),
                maxMemBytes = minOf(adapted.maxMemBytes, 2_048L * 1024L),
                maxMemEntries = minOf(adapted.maxMemEntries, 112),
                backgroundBatchSize = minOf(adapted.backgroundBatchSize, 6),
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false
            )
        } else if (resolvedGpuTier == GpuTier.MID && (tier == ThumbnailTier.HIGH || tier == ThumbnailTier.FLAGSHIP)) {
            adapted = adapted.copy(
                gpuTier = resolvedGpuTier,
                notifyThrottleMs = maxOf(adapted.notifyThrottleMs, 32L)
            )
        } else {
            adapted = adapted.copy(gpuTier = resolvedGpuTier)
        }

        if (matrix.quirks.conservativeThumbnailBudget) {
            adapted = adapted.copy(
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = minOf(adapted.maxMemEntries, 96),
                maxMemBytes = minOf(adapted.maxMemBytes, 1_536L * 1024L),
                maxGpuTextureBytes = minOf(adapted.maxGpuTextureBytes, 1_536L * 1024L),
                backgroundBatchSize = minOf(adapted.backgroundBatchSize, 4)
            )
        }

        val effectiveLevel = when {
            isMemoryLow || governorLevel == Level.MINIMAL -> Level.MINIMAL
            isThermalThrottling || governorLevel == Level.REDUCED -> Level.REDUCED
            else -> Level.FULL
        }

        return when (effectiveLevel) {
            Level.FULL -> adapted.copy(governorLevel = Level.FULL)
            Level.REDUCED -> adapted.copy(
                governorLevel = Level.REDUCED,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = (adapted.maxMemEntries * 75 / 100).coerceAtLeast(90),
                maxMemBytes = (adapted.maxMemBytes * 75L / 100L).coerceAtLeast(1_536L * 1024L),
                maxGpuTextureBytes = (adapted.maxGpuTextureBytes * 75L / 100L).coerceAtLeast(1_536L * 1024L),
                notifyThrottleMs = maxOf(adapted.notifyThrottleMs, 48L),
                interTileYieldMs = maxOf(adapted.interTileYieldMs, 10L),
                backgroundBatchSize = minOf(adapted.backgroundBatchSize, 4),
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                idleRetrieverReleaseMs = minOf(adapted.idleRetrieverReleaseMs, 1_200L),
                galleryDecodeParallelism = minOf(adapted.galleryDecodeParallelism, 2),
                pipDecodeParallelism = 1
            )
            Level.MINIMAL -> adapted.copy(
                governorLevel = Level.MINIMAL,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = minOf(adapted.maxMemEntries, 32),
                maxMemBytes = minOf(adapted.maxMemBytes, 768L * 1024L),
                maxGpuTextureBytes = minOf(adapted.maxGpuTextureBytes, 768L * 1024L),
                notifyThrottleMs = maxOf(adapted.notifyThrottleMs, 80L),
                interTileYieldMs = maxOf(adapted.interTileYieldMs, 18L),
                backgroundBatchSize = 2,
                allowAccurateRefinement = false,
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                idleRetrieverReleaseMs = 500L,
                maxAnchorsPerClip = minOf(adapted.maxAnchorsPerClip, 16),
                maxTotalAnchors = minOf(adapted.maxTotalAnchors, 24),
                galleryDecodeParallelism = 1,
                pipDecodeParallelism = 1
            )
        }
    }

    /**
     * Velocity-, playback-, and hardware-aware throttle decision so Timeline scrubbing, flinging,
     * and Preview playback maintain smooth frame rates:
     * - Flinging / explicit deferral -> `DISK_ONLY` (fast <1ms WebP reads only, zero HW decode).
     * - Live playback -> `LOW_PRIORITY` on Mid/High/Flagship when `Level.FULL` (single lowest-priority
     *   worker with cooperative yield for visible/playhead-near misses only), or `DISK_ONLY` on
     *   Low-End / throttled devices.
     * - Gentle scrubbing -> `SINGLE_LANE` on Mid/High/Flagship when `Level.FULL`, else `DISK_ONLY`.
     * - Settled idle -> `FULL` adaptive workers.
     */
    fun resolveThrottleMode(
        isFlinging: Boolean,
        isScrubbing: Boolean,
        isPlaying: Boolean,
        scrollSpeedPxPerSec: Float,
        backgroundWorkDeferred: Boolean,
        profile: ThumbnailProfile,
        isExplicitlyPaused: Boolean = false,
        hasActiveVideoOverlays: Boolean = false
    ): ThumbnailService.ThrottleMode {
        if (isExplicitlyPaused) {
            return ThumbnailService.ThrottleMode.DISK_ONLY
        }
        if (isFlinging) {
            return ThumbnailService.ThrottleMode.DISK_ONLY
        }
        if (isScrubbing) {
            return if (profile.allowLiveSingleLaneWhileScrub &&
                profile.governorLevel == Level.FULL &&
                scrollSpeedPxPerSec <= profile.slowScrubMaxPxPerSec
            ) {
                ThumbnailService.ThrottleMode.SINGLE_LANE
            } else {
                ThumbnailService.ThrottleMode.DISK_ONLY
            }
        }
        if (isPlaying) {
            if (hasActiveVideoOverlays) {
                return ThumbnailService.ThrottleMode.DISK_ONLY
            }
            return if (profile.allowLiveSingleLaneWhilePlaying && profile.governorLevel == Level.FULL) {
                ThumbnailService.ThrottleMode.LOW_PRIORITY
            } else {
                ThumbnailService.ThrottleMode.DISK_ONLY
            }
        }
        if (backgroundWorkDeferred) {
            return ThumbnailService.ThrottleMode.DISK_ONLY
        }
        return ThumbnailService.ThrottleMode.FULL
    }

    /**
     * Canonical timeline filmstrip segment duration: strictly 10 seconds across all zoom levels.
     * Ensures 1 min = 6, 7m30s = 45, and 15 min = 90 unique thumbnails without zoom-driven
     * duplicate regeneration.
     */
    fun computeTimelineCellStepUs(
        @Suppress("UNUSED_PARAMETER") pxPerSec: Double = 0.0,
        @Suppress("UNUSED_PARAMETER") dpPerSec: Double = 0.0
    ): Long = SEGMENT_DURATION_US

    /**
     * Computes exact number of unique thumbnails required for a clip of [durationUs] at 10-second
     * cadence, ALWAYS including the final partial segment:
     * - 60s (1 min) -> 6
     * - 450s (7m 30s) -> 45
     * - 900s (15 min) -> 90
     * - 65s -> 7 (6 full + 1 partial 5s segment)
     * - Static image or freeze frame -> 1
     */
    fun computeSegmentCount(
        durationUs: Long,
        isStill: Boolean = false,
        speedNum: Int = 100
    ): Int {
        if (durationUs <= 0L) return 0
        if (isStill || speedNum <= 0) return 1
        return ((durationUs + SEGMENT_DURATION_US - 1L) / SEGMENT_DURATION_US)
            .toInt()
            .coerceAtLeast(1)
    }

    /**
     * Computes a responsive playhead scroll bucket so viewport prioritization updates smoothly
     * as the user scrolls across 10-second segments.
     */
    fun computePlayheadScrollBucket(playheadUs: Long, cellStepUs: Long): Long {
        val triggerGranularityUs = minOf(cellStepUs.coerceAtLeast(1_000_000L), 2_000_000L)
        return playheadUs.coerceAtLeast(0L) / triggerGranularityUs
    }

    /**
     * Computes the exact, trim-clamped, speed-aware source timestamp representing 10-second
     * segment [segmentIndex] inside a clip.
     *
     * Guarantees:
     * - Segment 0 (`segmentIndex == 0`) ALWAYS samples exact `clipInUs`.
     * - Every subsequent segment `k` maps `k * 10s` through `TimeMap` speed ratio
     *   `clipInUs + (localTimelineUs * speedNum) / speedDen`, clamped strictly to `[clipInUs, safeOutUs]`.
     * - Zero coarse grid quantization that could cause duplicate timestamps on trimmed or slow-mo clips.
     * - Still images collapse to `0L`; freeze-frame clips hold `clipInUs`.
     */
    fun computeSegmentSampleUs(
        segmentIndex: Int,
        clipInUs: Long,
        clipOutUs: Long,
        speedNum: Int = 100,
        speedDen: Int = 100,
        isStill: Boolean = false
    ): Long {
        if (isStill) return 0L
        val inUs = clipInUs.coerceAtLeast(0L)
        val safeOutUs = (clipOutUs - EOF_SAFETY_MARGIN_US).coerceAtLeast(inUs)
        if (speedNum <= 0 || speedDen <= 0 || segmentIndex <= 0) {
            return inUs.coerceAtMost(safeOutUs)
        }
        val localTimelineUs = segmentIndex.toLong() * SEGMENT_DURATION_US
        val rawSourceUs = inUs + (localTimelineUs * speedNum.toLong()) / speedDen.toLong()
        return rawSourceUs.coerceIn(inUs, safeOutUs)
    }

    /**
     * Plans all unique representative timestamps for a clip at exact 10-second intervals,
     * including the final partial segment.
     *
     * Every returned timestamp is strictly inside `[clipInUs, safeOutUs]` and strictly unique
     * (never emits duplicate timestamps even for ultra-short trailing partial segments).
     */
    fun planClipSegmentTimestampsUs(
        clipDurationUs: Long,
        clipInUs: Long,
        clipOutUs: Long,
        speedNum: Int = 100,
        speedDen: Int = 100,
        isStill: Boolean = false
    ): LongArray {
        val count = computeSegmentCount(
            durationUs = clipDurationUs,
            isStill = isStill,
            speedNum = speedNum
        )
        if (count <= 0) return LongArray(0)
        if (count == 1) {
            return longArrayOf(
                computeSegmentSampleUs(
                    segmentIndex = 0,
                    clipInUs = clipInUs,
                    clipOutUs = clipOutUs,
                    speedNum = speedNum,
                    speedDen = speedDen,
                    isStill = isStill
                )
            )
        }
        val out = LongArray(count)
        for (segIdx in 0 until count) {
            out[segIdx] = computeSegmentSampleUs(
                segmentIndex = segIdx,
                clipInUs = clipInUs,
                clipOutUs = clipOutUs,
                speedNum = speedNum,
                speedDen = speedDen,
                isStill = false
            )
        }
        return out
    }

    /**
     * Computes the exact, trim-clamped, speed-aware source timestamp for a timeline cell at
     * [localTimelineUs]. For the canonical 10-second timeline model (`cellStepUs == SEGMENT_DURATION_US`),
     * maps directly to the owning 10-second segment index so every point in `[k*10s, (k+1)*10s)`
     * resolves to the exact unique timestamp of segment `k`.
     */
    fun computeTileSampleUs(
        localTimelineUs: Long,
        cellStepUs: Long = SEGMENT_DURATION_US,
        clipInUs: Long,
        clipOutUs: Long,
        speedNum: Int = 100,
        speedDen: Int = 100,
        isStill: Boolean = false
    ): Long {
        if (isStill) return 0L
        val inUs = clipInUs.coerceAtLeast(0L)
        val safeOutUs = (clipOutUs - EOF_SAFETY_MARGIN_US).coerceAtLeast(inUs)
        if (speedNum <= 0 || speedDen <= 0) {
            return inUs.coerceAtMost(safeOutUs)
        }
        val clampedLocalUs = localTimelineUs.coerceAtLeast(0L)
        if (clampedLocalUs == 0L) {
            return inUs.coerceAtMost(safeOutUs)
        }
        if (cellStepUs >= SEGMENT_DURATION_US) {
            val segIdx = (clampedLocalUs / SEGMENT_DURATION_US).toInt()
            return computeSegmentSampleUs(
                segmentIndex = segIdx,
                clipInUs = inUs,
                clipOutUs = clipOutUs,
                speedNum = speedNum,
                speedDen = speedDen,
                isStill = false
            )
        }
        val rawSourceUs = inUs + (clampedLocalUs * speedNum.toLong()) / speedDen.toLong()
        return rawSourceUs.coerceIn(inUs, safeOutUs)
    }

    /**
     * Exact-match policy for 10-second timeline segments: returns `0L` so adjacent 10-second
     * segments NEVER substitute each other's frames (no duplicate or wrong frames).
     */
    fun computeMaxFallbackDeltaUs(
        @Suppress("UNUSED_PARAMETER") cellStepUs: Long = SEGMENT_DURATION_US,
        @Suppress("UNUSED_PARAMETER") speedNum: Int = 100,
        @Suppress("UNUSED_PARAMETER") speedDen: Int = 100,
        @Suppress("UNUSED_PARAMETER") isStill: Boolean = false
    ): Long = 0L

    /**
     * Returns the constant, zoom-independent visual tile width (in px) for Main Clip Layer
     * filmstrip thumbnails. Matching track height produces uniform, clear 1:1 square tiles
     * that never shrink or distort regardless of how far the timeline is zoomed out.
     */
    fun computeFixedTileWidthPx(trackHeightPx: Float): Float = trackHeightPx.coerceAtLeast(1f)

    /**
     * Computes the first visible fixed-width tile slot index for a clip spanning [clipLeftX]
     * inside a viewport starting at [viewportLeftX]. Zero allocations (Rule R10).
     */
    fun computeVisibleSlotStart(
        clipLeftX: Float,
        viewportLeftX: Float,
        tileWidthPx: Float
    ): Int {
        if (tileWidthPx <= 0f || clipLeftX >= viewportLeftX) return 0
        return kotlin.math.floor(((viewportLeftX - clipLeftX) / tileWidthPx).toDouble())
            .toInt()
            .coerceAtLeast(0)
    }

    /**
     * Computes the last visible fixed-width tile slot index (inclusive) for a clip spanning
     * [clipLeftX]..[clipRightX] inside a viewport ending at [viewportRightX].
     * Returns `-1` if the clip has no visible width in the viewport.
     */
    fun computeVisibleSlotEnd(
        clipLeftX: Float,
        clipRightX: Float,
        viewportRightX: Float,
        tileWidthPx: Float
    ): Int {
        if (tileWidthPx <= 0f) return -1
        val visibleRight = minOf(clipRightX, viewportRightX)
        if (visibleRight <= clipLeftX) return -1
        return (kotlin.math.ceil(((visibleRight - clipLeftX) / tileWidthPx).toDouble()).toInt() - 1)
            .coerceAtLeast(0)
    }

    /**
     * Maps a fixed-width visual tile slot ([slotIndex]) to its canonical 10-second segment index.
     *
     * - When zoomed out (`tileWidthPx / pxPerUs > 10s`): automatically skips intermediate
     *   segments so only evenly spaced, legible thumbnails are displayed without shrinking or crowding.
     * - When zoomed in (`tileWidthPx / pxPerUs < 10s`): tiles repeat the segment's cached frame
     *   at constant visual size with zero extra decodes.
     */
    fun computeSlotSegmentIndex(
        slotIndex: Int,
        tileWidthPx: Float,
        pxPerUs: Double,
        segmentCount: Int,
        isStill: Boolean,
        speedNum: Int
    ): Int {
        if (segmentCount <= 1 || isStill || speedNum <= 0 || pxPerUs <= 0.0 || tileWidthPx <= 0f) {
            return 0
        }
        val safeSlot = slotIndex.coerceAtLeast(0)
        val slotOffsetUs = ((safeSlot.toDouble() * tileWidthPx.toDouble()) / pxPerUs)
            .toLong()
            .coerceAtLeast(0L)
        return (slotOffsetUs / SEGMENT_DURATION_US).toInt().coerceIn(0, segmentCount - 1)
    }

    /**
     * Computes the exact count of canonical 10-second **source-anchored** segments (`0s, 10s, 20s, ...`)
     * intersecting `[clipInUs, clipOutUs]`.
     *
     * Anchoring segments to the underlying source file's 10-second grid ensures that splitting or
     * left-trimming a clip at any arbitrary timestamp (e.g. `13.4s`) maps both halves directly onto
     * the already-cached `0s, 10s, 20s, 30s, ...` frames instead of shifting keys to `13.4s, 23.4s...`
     * and triggering redundant regeneration.
     */
    fun computeSourceAnchoredSegmentCount(
        clipInUs: Long,
        clipOutUs: Long,
        isStill: Boolean = false,
        speedNum: Int = 100
    ): Int {
        if (isStill) return 1
        val inUs = clipInUs.coerceAtLeast(0L)
        if (clipOutUs <= inUs) return 0
        if (speedNum <= 0) return 1
        val safeLastUs = (clipOutUs - EOF_SAFETY_MARGIN_US).coerceAtLeast(inUs)
        val firstBucket = inUs / SEGMENT_DURATION_US
        val lastBucket = safeLastUs / SEGMENT_DURATION_US
        return (lastBucket - firstBucket + 1L).toInt().coerceAtLeast(1)
    }

    /**
     * Zero-allocation canonical source timestamp (`k * 10s`) for source-anchored segment index
     * [segmentIndex] inside `[clipInUs, clipOutUs]`.
     */
    fun computeSourceAnchoredSegmentSampleUs(
        segmentIndex: Int,
        clipInUs: Long,
        clipOutUs: Long,
        isStill: Boolean = false,
        speedNum: Int = 100
    ): Long {
        if (isStill) return 0L
        val inUs = clipInUs.coerceAtLeast(0L)
        val safeLastUs = (clipOutUs - EOF_SAFETY_MARGIN_US).coerceAtLeast(inUs)
        val firstBucket = inUs / SEGMENT_DURATION_US
        if (speedNum <= 0 || segmentIndex <= 0) {
            return firstBucket * SEGMENT_DURATION_US
        }
        val lastBucket = safeLastUs / SEGMENT_DURATION_US
        val targetBucket = (firstBucket + segmentIndex.toLong()).coerceIn(firstBucket, lastBucket)
        return targetBucket * SEGMENT_DURATION_US
    }

    /**
     * Zero-allocation (Rule R10) source-anchored 10-second cache timestamp for a fixed-width visual
     * timeline tile slot ([slotIndex]).
     *
     * Maps the slot's local timeline offset through the clip's [TimeMap] (`inUs + slotOffsetUs * speed`)
     * and snaps onto the canonical 10-second source grid (`(sourceUs / 10s) * 10s`). Both halves of a
     * split clip immediately resolve to the exact same cached frames at the exact same positions with
     * zero flickering and zero unnecessary regeneration.
     */
    fun computeSourceAnchoredSlotSampleUs(
        slotIndex: Int,
        tileWidthPx: Float,
        pxPerUs: Double,
        clipInUs: Long,
        clipOutUs: Long,
        speedNum: Int = 100,
        speedDen: Int = 100,
        isStill: Boolean = false
    ): Long {
        if (isStill) return 0L
        val inUs = clipInUs.coerceAtLeast(0L)
        val safeOutUs = (clipOutUs - EOF_SAFETY_MARGIN_US).coerceAtLeast(inUs)
        if (speedNum <= 0 || speedDen <= 0 || pxPerUs <= 0.0 || tileWidthPx <= 0f) {
            return (inUs / SEGMENT_DURATION_US) * SEGMENT_DURATION_US
        }
        val safeSlot = slotIndex.coerceAtLeast(0)
        val slotOffsetUs = ((safeSlot.toDouble() * tileWidthPx.toDouble()) / pxPerUs)
            .toLong()
            .coerceAtLeast(0L)
        val rawSourceUs = (inUs + (slotOffsetUs * speedNum.toLong()) / speedDen.toLong())
            .coerceIn(inUs, safeOutUs)
        return (rawSourceUs / SEGMENT_DURATION_US) * SEGMENT_DURATION_US
    }

    /** Hard cap on generated thumbnails per PIP layer (largest PIP layer gets at most 3). */
    const val MAX_PIP_THUMBNAILS: Int = 3

    /**
     * Determines the stable number of unique thumbnails to generate & cache for a PIP layer:
     * - Static IMAGE PIP -> always `1`.
     * - Very short VIDEO PIP (< 4s) -> `1`.
     * - Short-to-medium VIDEO PIP (4s..12s) -> `1` if much shorter than the largest PIP, else `2`.
     * - Longer VIDEO PIP (>= 12s) -> `3` for the largest PIP layer (hard cap), `1–2` for smaller PIPs.
     *
     * Intentionally zoom-independent so thumbnails are generated ONCE and never duplicated on zoom/scroll.
     */
    fun computePipGeneratedThumbnailCount(
        pipDurationUs: Long,
        maxPipDurationUs: Long,
        isImage: Boolean
    ): Int {
        if (isImage || pipDurationUs <= 0L) return 1
        if (pipDurationUs < 4_000_000L) return 1
        val safeMaxUs = maxOf(maxPipDurationUs, pipDurationUs)
        if (pipDurationUs < 12_000_000L) {
            return if (safeMaxUs > 0L && pipDurationUs < safeMaxUs / 3L) 1 else 2
        }
        return when {
            pipDurationUs < safeMaxUs / 4L -> 1
            pipDurationUs < (safeMaxUs * 2L) / 3L -> 2
            else -> MAX_PIP_THUMBNAILS
        }
    }

    /**
     * Zero-allocation (Rule R10) canonical timestamp lookup for PIP thumbnail slot [slotIndex]
     * in `0 until totalCount` (`totalCount` in `1..3`).
     *
     * Aligns with Main Clip Layer's canonical 10-second segments whenever the PIP spans enough
     * 10-second segments so shared video assets reuse existing RAM & disk cache entries with
     * zero duplicate decoding.
     */
    fun computePipThumbnailTimestampUs(
        slotIndex: Int,
        totalCount: Int,
        pipDurationUs: Long,
        sourceInUs: Long,
        naturalDurationUs: Long,
        speed: Float = 1f,
        isImage: Boolean = false
    ): Long {
        if (isImage) return 0L
        val safeInUs = sourceInUs.coerceAtLeast(0L)
        val clampedCount = totalCount.coerceIn(1, MAX_PIP_THUMBNAILS)
        val clampedSlot = slotIndex.coerceIn(0, clampedCount - 1)
        if (clampedCount <= 1 || clampedSlot == 0 || pipDurationUs <= 0L) {
            return safeInUs
        }

        val safeSpeed = if (speed.isFinite() && speed > 0.01f) speed.toDouble() else 1.0
        val speedNum = (safeSpeed * 100.0).toInt().coerceAtLeast(1)
        val sourceSpanUs = (pipDurationUs.toDouble() * safeSpeed).toLong().coerceAtLeast(0L)
        val rawSourceOutUs = if (naturalDurationUs > safeInUs) {
            minOf(safeInUs + sourceSpanUs, naturalDurationUs)
        } else {
            safeInUs + sourceSpanUs
        }
        val safeOutUs = (rawSourceOutUs - EOF_SAFETY_MARGIN_US).coerceAtLeast(safeInUs)
        val effectiveSpanUs = (safeOutUs - safeInUs).coerceAtLeast(0L)
        if (effectiveSpanUs <= 0L) return safeInUs

        val segCount = computeSegmentCount(
            durationUs = pipDurationUs,
            isStill = false,
            speedNum = speedNum
        )
        if (segCount >= clampedCount) {
            val segIdx = when {
                clampedCount == 2 -> (segCount / 2).coerceIn(1, segCount - 1)
                clampedSlot == 1 -> (segCount / 2).coerceIn(1, segCount - 2)
                else -> (segCount - 1).coerceAtLeast(2)
            }
            return computeSegmentSampleUs(
                segmentIndex = segIdx,
                clipInUs = safeInUs,
                clipOutUs = rawSourceOutUs,
                speedNum = speedNum,
                speedDen = 100,
                isStill = false
            )
        }

        val offsetUs = when {
            clampedCount == 2 -> effectiveSpanUs / 2L
            clampedSlot == 1 -> effectiveSpanUs / 2L
            else -> (effectiveSpanUs * 85L) / 100L
        }
        return (safeInUs + offsetUs).coerceIn(safeInUs, safeOutUs)
    }

    /**
     * Plans the exact deduplicated set of `1..3` canonical timestamps to generate and cache
     * for a PIP layer.
     */
    fun planPipThumbnailTimestampsUs(
        pipDurationUs: Long,
        maxPipDurationUs: Long,
        sourceInUs: Long,
        naturalDurationUs: Long,
        speed: Float = 1f,
        isImage: Boolean = false
    ): LongArray {
        val count = computePipGeneratedThumbnailCount(
            pipDurationUs = pipDurationUs,
            maxPipDurationUs = maxPipDurationUs,
            isImage = isImage
        )
        val tmp = LongArray(count)
        var uniqueCount = 0
        for (slotIdx in 0 until count) {
            val ts = computePipThumbnailTimestampUs(
                slotIndex = slotIdx,
                totalCount = count,
                pipDurationUs = pipDurationUs,
                sourceInUs = sourceInUs,
                naturalDurationUs = naturalDurationUs,
                speed = speed,
                isImage = isImage
            )
            var exists = false
            for (j in 0 until uniqueCount) {
                if (tmp[j] == ts) {
                    exists = true
                    break
                }
            }
            if (!exists) {
                tmp[uniqueCount++] = ts
            }
        }
        return if (uniqueCount == count) tmp else tmp.copyOf(uniqueCount)
    }

    /**
     * Computes the exact aspect-preserving visual width (in px) for a PIP thumbnail drawn at
     * [rowHeightPx]. Preserves true original proportions across portrait (`9:16`), square (`1:1`),
     * `4:3`, `16:9`, and ultrawide (`21:9`) media without squishing or stretching, while guarding
     * against degenerate ultra-thin/panoramic ratios (`0.45x..2.4x` of row height).
     */
    fun computeAspectPreservingTileWidthPx(
        rowHeightPx: Float,
        imgWidth: Int,
        imgHeight: Int
    ): Float {
        val safeH = rowHeightPx.coerceAtLeast(1f)
        if (imgWidth <= 0 || imgHeight <= 0) return safeH
        val aspect = imgWidth.toFloat() / imgHeight.toFloat()
        if (!aspect.isFinite() || aspect <= 0f) return safeH
        return (safeH * aspect).coerceIn(safeH * 0.45f, safeH * 2.4f)
    }

    /**
     * Computes how many aspect-preserving visual tile slots fit across a PIP bar of width
     * [itemWidthPx], automatically adapting displayed thumbnail count to available timeline space.
     */
    fun computePipDisplaySlotCount(
        itemWidthPx: Float,
        tileWidthPx: Float
    ): Int {
        if (itemWidthPx <= 0f || tileWidthPx <= 0f) return 1
        return kotlin.math.ceil((itemWidthPx / tileWidthPx).toDouble())
            .toInt()
            .coerceAtLeast(1)
    }

    /**
     * Maps a visible aspect-preserving PIP display slot ([slotIndex] in `0 until totalDisplaySlots`)
     * to one of the `1..3` already-generated cached thumbnails (`0 until generatedCount`).
     *
     * - Narrow space (`totalDisplaySlots == 1`): shows thumbnail `0` (never squished).
     * - Medium space (`totalDisplaySlots == 2`, `generatedCount == 3`): shows thumbnails `0` and `2`.
     * - Wide/zoomed-in space (`totalDisplaySlots > generatedCount`): partitions the bar evenly across
     *   the `1..3` cached thumbnails at original aspect ratio with zero extra decodes.
     */
    fun computePipDisplaySlotGenIndex(
        slotIndex: Int,
        totalDisplaySlots: Int,
        generatedCount: Int
    ): Int {
        if (generatedCount <= 1 || totalDisplaySlots <= 1) return 0
        val clampedSlot = slotIndex.coerceIn(0, totalDisplaySlots - 1)
        if (totalDisplaySlots <= generatedCount) {
            return ((clampedSlot.toLong() * (generatedCount - 1).toLong()) / (totalDisplaySlots - 1).toLong())
                .toInt()
                .coerceIn(0, generatedCount - 1)
        }
        return ((clampedSlot.toLong() * generatedCount.toLong()) / totalDisplaySlots.toLong())
            .toInt()
            .coerceIn(0, generatedCount - 1)
    }
}

/**
 * Per-clip adaptive decode latency tracker using Exponential Moving Average (EMA) and a
 * consecutive slow-streak cooldown instead of a permanent 1-strike ban on accurate seeks.
 */
class ClipDecodeLatencyTracker(
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() }
) {
    private data class ClipMetrics(
        var emaMs: Double = 0.0,
        var sampleCount: Int = 0,
        var slowStreak: Int = 0,
        var cooldownUntilMs: Long = 0L
    )

    private val metricsByPath = ConcurrentHashMap<String, ClipMetrics>()

    fun shouldUseAccurateSeek(path: String, profile: ThumbnailProfile): Boolean {
        if (!profile.allowAccurateRefinement) return false
        val m = metricsByPath[path] ?: return true
        synchronized(m) {
            val now = nowMsProvider()
            if (m.cooldownUntilMs > now) return false
            if (m.cooldownUntilMs != 0L && now >= m.cooldownUntilMs) {
                m.cooldownUntilMs = 0L
                m.slowStreak = 0
            }
            return true
        }
    }

    fun recordAccurateDecode(path: String, elapsedMs: Long, succeeded: Boolean, profile: ThumbnailProfile) {
        val m = metricsByPath.computeIfAbsent(path) { ClipMetrics() }
        synchronized(m) {
            val clampedMs = elapsedMs.coerceAtLeast(0L).toDouble()
            m.emaMs = if (m.sampleCount == 0) clampedMs else (m.emaMs * 0.65) + (clampedMs * 0.35)
            m.sampleCount++

            val isSlow = !succeeded || elapsedMs > profile.accurateDecodeBudgetMs
            if (isSlow) {
                m.slowStreak++
                val severeEma = m.sampleCount >= 2 && m.emaMs > profile.accurateDecodeBudgetMs * 1.45
                if (m.slowStreak >= profile.accurateSlowStreakThreshold || severeEma) {
                    m.cooldownUntilMs = nowMsProvider() + profile.accurateCooldownMs
                }
            } else {
                m.slowStreak = 0
                m.cooldownUntilMs = 0L
            }
        }
    }

    fun isCoolingDown(path: String): Boolean {
        val m = metricsByPath[path] ?: return false
        synchronized(m) {
            return m.cooldownUntilMs > nowMsProvider()
        }
    }

    fun clear() {
        metricsByPath.clear()
    }
}
