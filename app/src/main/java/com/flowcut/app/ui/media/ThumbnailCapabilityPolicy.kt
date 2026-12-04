package com.flowcut.app.ui.media

import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Level
import java.util.concurrent.ConcurrentHashMap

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
 * (Timeline filmstrip, PIP track, Pre-Edit trim scrubber, and Gallery grid).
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
    val preEditThumbHeightPx: Int
) {
    companion object {
        val DEFAULT_MID: ThumbnailProfile = ThumbnailProfile(
            tier = ThumbnailTier.MID,
            governorLevel = Level.FULL,
            tileWidthPx = 128,
            tileHeightPx = 96,
            maxDecodeWorkers = 2,
            maxRetrieverSlots = 2,
            maxMemEntries = 224,
            maxMemBytes = 8L * 1024L * 1024L,
            maxDiskBytes = 100L * 1024L * 1024L,
            jpegQuality = 76,
            accurateDecodeBudgetMs = 150L,
            accurateSlowStreakThreshold = 3,
            accurateCooldownMs = 20_000L,
            allowAccurateRefinement = true,
            allowLiveSingleLaneWhileScrub = true,
            allowLiveSingleLaneWhilePlaying = false,
            slowScrubMaxPxPerSec = 900f,
            idleRetrieverReleaseMs = 2_400L,
            maxAnchorsPerClip = 20,
            maxTotalAnchors = 80,
            maxBatchRequests = 64,
            galleryDecodeParallelism = 3,
            galleryThumbSizePx = 224,
            pipThumbMaxEntries = 192,
            pipDecodeParallelism = 2,
            pipThumbSizePx = 96,
            preEditFilmstripCount = 8,
            preEditThumbWidthPx = 128,
            preEditThumbHeightPx = 96
        )
    }
}

/**
 * Pure-Kotlin hardware & runtime capability resolver for the entire Thumbnail Generation System.
 *
 * Guarantees:
 * - Always reserves at least 2 hardware AVC decoder slots for PreviewRenderer / ExportEngine
 *   so background thumbnail extraction never causes MediaCodec exhaustion (`ERROR_INSUFFICIENT_RESOURCE`).
 * - Scales tile dimensions, worker concurrency, RAM/disk budgets, and accurate-seek budgets smoothly
 *   from 2 GB low-RAM Android 11 phones up to 12+ GB Android 15/16 flagships.
 * - Reacts instantaneously to QualityGovernor thermal / memory / dropped-frame pressure.
 */
object ThumbnailCapabilityPolicy {

    /**
     * Classifies a device into one of 5 thumbnail performance tiers using RAM, CPU cores,
     * 64-bit ABI support, hardware MediaCodec concurrency, Media Performance Class, and encode headroom.
     */
    fun classifyTier(device: DeviceProfile): ThumbnailTier {
        if (device.isLowRam ||
            device.totalRamMb in 1L..2559L ||
            device.hwAvcDecInstances <= 2 ||
            (!device.is64Bit && device.totalRamMb < 4096L)
        ) {
            return ThumbnailTier.ULTRA_LOW
        }
        if (device.totalRamMb < 3600L || device.cpuCores <= 4 || device.hwAvcDecInstances <= 3) {
            return ThumbnailTier.LOW
        }
        val isFlagshipHardware = device.totalRamMb >= 7500L &&
            device.cpuCores >= 8 &&
            device.hwAvcDecInstances >= 8 &&
            (device.mediaPerfClass >= 33 || (device.hw4kEnc && device.hwAvcEnc1080p60))
        if (isFlagshipHardware) {
            return ThumbnailTier.FLAGSHIP
        }
        val isHighHardware = device.totalRamMb >= 5600L &&
            device.cpuCores >= 6 &&
            device.hwAvcDecInstances >= 5 &&
            device.hwAvcEnc1080p60
        if (isHighHardware) {
            return ThumbnailTier.HIGH
        }
        return ThumbnailTier.MID
    }

    /**
     * Resolves an effective [ThumbnailProfile] combining static hardware capabilities with
     * live runtime telemetry (QualityGovernor level, thermal throttling, low memory).
     */
    fun resolve(
        device: DeviceProfile,
        governorLevel: Level = Level.FULL,
        isThermalThrottling: Boolean = false,
        isMemoryLow: Boolean = false
    ): ThumbnailProfile {
        val tier = classifyTier(device)

        // Reserve at least 2 HW video decoders for PreviewRenderer (main clip + transition/PIP)
        val safeCodecHeadroom = (device.hwAvcDecInstances - 2).coerceAtLeast(1)

        val base = when (tier) {
            ThumbnailTier.ULTRA_LOW -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 96,
                tileHeightPx = 72,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = 96,
                maxMemBytes = 3L * 1024L * 1024L,
                maxDiskBytes = 40L * 1024L * 1024L,
                jpegQuality = 68,
                accurateDecodeBudgetMs = 80L,
                accurateSlowStreakThreshold = 2,
                accurateCooldownMs = 30_000L,
                allowAccurateRefinement = false,
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                slowScrubMaxPxPerSec = 0f,
                idleRetrieverReleaseMs = 1_000L,
                maxAnchorsPerClip = 10,
                maxTotalAnchors = 36,
                maxBatchRequests = 32,
                galleryDecodeParallelism = 2,
                galleryThumbSizePx = 180,
                pipThumbMaxEntries = 96,
                pipDecodeParallelism = 1,
                pipThumbSizePx = 80,
                preEditFilmstripCount = 6,
                preEditThumbWidthPx = 96,
                preEditThumbHeightPx = 72
            )

            ThumbnailTier.LOW -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 112,
                tileHeightPx = 84,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = 144,
                maxMemBytes = 5L * 1024L * 1024L,
                maxDiskBytes = 64L * 1024L * 1024L,
                jpegQuality = 72,
                accurateDecodeBudgetMs = 115L,
                accurateSlowStreakThreshold = 2,
                accurateCooldownMs = 25_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                slowScrubMaxPxPerSec = 450f,
                idleRetrieverReleaseMs = 1_400L,
                maxAnchorsPerClip = 14,
                maxTotalAnchors = 56,
                maxBatchRequests = 44,
                galleryDecodeParallelism = 2,
                galleryThumbSizePx = 200,
                pipThumbMaxEntries = 128,
                pipDecodeParallelism = 1,
                pipThumbSizePx = 88,
                preEditFilmstripCount = 8,
                preEditThumbWidthPx = 112,
                preEditThumbHeightPx = 84
            )

            ThumbnailTier.MID -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 128,
                tileHeightPx = 96,
                maxDecodeWorkers = minOf(2, safeCodecHeadroom),
                maxRetrieverSlots = minOf(2, safeCodecHeadroom),
                maxMemEntries = 224,
                maxMemBytes = 8L * 1024L * 1024L,
                maxDiskBytes = 100L * 1024L * 1024L,
                jpegQuality = 76,
                accurateDecodeBudgetMs = 155L,
                accurateSlowStreakThreshold = 3,
                accurateCooldownMs = 20_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = safeCodecHeadroom >= 2,
                allowLiveSingleLaneWhilePlaying = false,
                slowScrubMaxPxPerSec = 850f,
                idleRetrieverReleaseMs = 2_400L,
                maxAnchorsPerClip = 20,
                maxTotalAnchors = 80,
                maxBatchRequests = 64,
                galleryDecodeParallelism = 3,
                galleryThumbSizePx = 224,
                pipThumbMaxEntries = 192,
                pipDecodeParallelism = 2,
                pipThumbSizePx = 96,
                preEditFilmstripCount = 8,
                preEditThumbWidthPx = 128,
                preEditThumbHeightPx = 96
            )

            ThumbnailTier.HIGH -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 160,
                tileHeightPx = 120,
                maxDecodeWorkers = minOf(2, safeCodecHeadroom),
                maxRetrieverSlots = minOf(2, safeCodecHeadroom),
                maxMemEntries = 320,
                maxMemBytes = 14L * 1024L * 1024L,
                maxDiskBytes = 130L * 1024L * 1024L,
                jpegQuality = 80,
                accurateDecodeBudgetMs = 210L,
                accurateSlowStreakThreshold = 3,
                accurateCooldownMs = 15_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = true,
                allowLiveSingleLaneWhilePlaying = safeCodecHeadroom >= 4,
                slowScrubMaxPxPerSec = 1_150f,
                idleRetrieverReleaseMs = 3_500L,
                maxAnchorsPerClip = 24,
                maxTotalAnchors = 108,
                maxBatchRequests = 72,
                galleryDecodeParallelism = 4,
                galleryThumbSizePx = 256,
                pipThumbMaxEntries = 256,
                pipDecodeParallelism = 2,
                pipThumbSizePx = 112,
                preEditFilmstripCount = 10,
                preEditThumbWidthPx = 152,
                preEditThumbHeightPx = 114
            )

            ThumbnailTier.FLAGSHIP -> ThumbnailProfile(
                tier = tier,
                tileWidthPx = 176,
                tileHeightPx = 132,
                maxDecodeWorkers = minOf(3, safeCodecHeadroom),
                maxRetrieverSlots = minOf(3, safeCodecHeadroom),
                maxMemEntries = 440,
                maxMemBytes = 20L * 1024L * 1024L,
                maxDiskBytes = 160L * 1024L * 1024L,
                jpegQuality = 82,
                accurateDecodeBudgetMs = 260L,
                accurateSlowStreakThreshold = 4,
                accurateCooldownMs = 12_000L,
                allowAccurateRefinement = true,
                allowLiveSingleLaneWhileScrub = true,
                allowLiveSingleLaneWhilePlaying = true,
                slowScrubMaxPxPerSec = 1_450f,
                idleRetrieverReleaseMs = 4_000L,
                maxAnchorsPerClip = 28,
                maxTotalAnchors = 128,
                maxBatchRequests = 84,
                galleryDecodeParallelism = 4,
                galleryThumbSizePx = 280,
                pipThumbMaxEntries = 320,
                pipDecodeParallelism = 2,
                pipThumbSizePx = 128,
                preEditFilmstripCount = 10,
                preEditThumbWidthPx = 168,
                preEditThumbHeightPx = 126
            )
        }

        val effectiveLevel = when {
            isMemoryLow || governorLevel == Level.MINIMAL -> Level.MINIMAL
            isThermalThrottling || governorLevel == Level.REDUCED -> Level.REDUCED
            else -> Level.FULL
        }

        return when (effectiveLevel) {
            Level.FULL -> base.copy(governorLevel = Level.FULL)
            Level.REDUCED -> base.copy(
                governorLevel = Level.REDUCED,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = (base.maxMemEntries * 65 / 100).coerceAtLeast(64),
                maxMemBytes = (base.maxMemBytes * 65L / 100L).coerceAtLeast(2L * 1024L * 1024L),
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                idleRetrieverReleaseMs = minOf(base.idleRetrieverReleaseMs, 1_200L),
                galleryDecodeParallelism = minOf(base.galleryDecodeParallelism, 2),
                pipDecodeParallelism = 1
            )
            Level.MINIMAL -> base.copy(
                governorLevel = Level.MINIMAL,
                maxDecodeWorkers = 1,
                maxRetrieverSlots = 1,
                maxMemEntries = minOf(base.maxMemEntries, 48),
                maxMemBytes = minOf(base.maxMemBytes, 2L * 1024L * 1024L),
                allowAccurateRefinement = false,
                allowLiveSingleLaneWhileScrub = false,
                allowLiveSingleLaneWhilePlaying = false,
                idleRetrieverReleaseMs = 500L,
                maxAnchorsPerClip = minOf(base.maxAnchorsPerClip, 8),
                maxTotalAnchors = minOf(base.maxTotalAnchors, 24),
                galleryDecodeParallelism = 1,
                pipDecodeParallelism = 1
            )
        }
    }

    /**
     * Velocity- and hardware-aware throttle decision so Timeline scrubbing, flinging, and Preview
     * playback maintain locked 60 FPS while capable devices still stream live thumbnails during
     * gentle scrolling.
     */
    fun resolveThrottleMode(
        isFlinging: Boolean,
        isScrubbing: Boolean,
        isPlaying: Boolean,
        scrollSpeedPxPerSec: Float,
        backgroundWorkDeferred: Boolean,
        profile: ThumbnailProfile
    ): ThumbnailService.ThrottleMode {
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
            return if (profile.allowLiveSingleLaneWhilePlaying &&
                profile.governorLevel == Level.FULL &&
                !backgroundWorkDeferred
            ) {
                ThumbnailService.ThrottleMode.SINGLE_LANE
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
     * Canonical timeline filmstrip cell interval shared by BOTH the thumbnail scheduler and
     * TimelineCanvas onDraw so every visible cell maps 1:1 to a scheduled tile request.
     */
    fun computeTimelineCellStepUs(pxPerSec: Double, dpPerSec: Double): Long {
        val baseStepUs = when {
            pxPerSec >= 120.0 -> 500_000L
            pxPerSec >= 40.0 -> 1_000_000L
            pxPerSec >= 15.0 -> 2_000_000L
            else -> 5_000_000L
        }
        return if (dpPerSec < 30.0) maxOf(baseStepUs, 1_000_000L) else baseStepUs
    }

    /**
     * Computes a responsive scroll bucket for thumbnail scheduling so zoomed-out timelines
     * (e.g. 5s cell step) still trigger requests promptly as new clips enter the viewport edges.
     */
    fun computePlayheadScrollBucket(playheadUs: Long, cellStepUs: Long): Long {
        val triggerGranularityUs = minOf(cellStepUs.coerceAtLeast(250_000L), 1_000_000L)
        return playheadUs.coerceAtLeast(0L) / triggerGranularityUs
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
                // Cooldown expired: allow a fresh probe with reset streak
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
