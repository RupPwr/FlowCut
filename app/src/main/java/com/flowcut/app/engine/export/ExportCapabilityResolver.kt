package com.flowcut.app.engine.export

import android.content.Context
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.DeviceProfileProbe
import com.flowcut.app.engine.perf.Tier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Honest classification of how a given (Resolution, FPS) preset will execute on this device.
 */
enum class PresetSupportTier {
    /** Hardware encoder supports both resolution and target frame rate natively. */
    HARDWARE_OPTIMAL,
    /** Hardware encoder supports the resolution for offline frame-by-frame encoding. */
    HARDWARE_COMPATIBLE,
    /** No hardware encoder supports this preset; a compatible software encoder will be used. */
    SOFTWARE_FALLBACK,
    /** Neither hardware nor software encoders on this device support this configuration. */
    UNSUPPORTED
}

data class PresetCapabilityInfo(
    val shortSide: Int,
    val fps: Int,
    val supportTier: PresetSupportTier,
    val preferredCodec: OutCodec,
    val statusLabel: String,
    val detailReason: String? = null,
    val isRecommended: Boolean = false
) {
    val isSupported: Boolean get() = supportTier != PresetSupportTier.UNSUPPORTED
    val isHardware: Boolean
        get() = supportTier == PresetSupportTier.HARDWARE_OPTIMAL ||
            supportTier == PresetSupportTier.HARDWARE_COMPATIBLE
}

data class DeviceExportCapabilityReport(
    val tier: Tier,
    val recommendedResolution: Int,
    val recommendedFps: Int,
    val maxHardwareResolution: Int,
    val presetMatrix: Map<Pair<Int, Int>, PresetCapabilityInfo>
) {
    fun lookup(shortSide: Int, fps: Int): PresetCapabilityInfo? = presetMatrix[shortSide to fps]

    fun tierLabel(): String = when (tier) {
        Tier.LOW -> "Standard Performance"
        Tier.MID -> "Balanced Performance"
        Tier.HIGH -> "High Performance"
    }
}

/**
 * Pure-Kotlin capability evaluation and quality-bitrate resolution rules.
 * Keeps all capability decisions deterministic and JVM unit-testable without fake support claims.
 */
object ExportCapabilityResolver {

    const val MAX_EXPORT_RESOLUTION = 1440
    val STANDARD_RESOLUTIONS = listOf(480, 720, 1080, 1440)
    val STANDARD_FPS = listOf(24, 25, 30, 50, 60)

    fun clampExportResolution(shortSide: Int): Int =
        shortSide.coerceIn(480, MAX_EXPORT_RESOLUTION)

    /**
     * Resolves the exact [Quality] tier closest to a requested bitrate for a given (aspect, res, fps, codec).
     * Fixes inaccurate global bitrate thresholds that misclassified 480p/720p or 4K bitrates.
     */
    fun resolveQualityForBitrate(
        aspect: Aspect,
        shortSide: Int,
        fps: Int,
        bitrateBps: Int,
        codec: OutCodec = OutCodec.AVC
    ): Quality {
        if (bitrateBps <= 0) return Quality.HIGH
        val size = OutputSpec(aspect, shortSide, fps, Quality.HIGH, codec).size()
        return Quality.entries.minByOrNull { q ->
            val refBps = BitrateTable.videoBps(size.w, size.h, fps, q, codec)
            abs(refBps - bitrateBps)
        } ?: Quality.HIGH
    }

    /**
     * Evaluates the real support tier for a single `(shortSide, fps)` preset from discovered
     * AVC and HEVC encoder candidate lists. Never fakes support if both HW and SW lists are empty.
     */
    fun evaluatePreset(
        shortSide: Int,
        fps: Int,
        avcCandidates: List<ExportCapabilities.EncoderCandidateInfo>,
        hevcCandidates: List<ExportCapabilities.EncoderCandidateInfo>,
        isRecommended: Boolean = false
    ): PresetCapabilityInfo {
        val avcHw = avcCandidates.filter { it.choice.hardware }
        val hevcHw = hevcCandidates.filter { it.choice.hardware }
        val preferredCodec = ExportCapabilities.choosePreferredCodec(shortSide, fps, avcHw, hevcHw)

        val allHw = avcHw + hevcHw
        val hwRate = allHw.any { it.sizeSupported && it.sizeAndRateSupported }
        val hwOffline = allHw.any { it.sizeSupported }

        val swCandidates = (avcCandidates + hevcCandidates).filter { !it.choice.hardware }
        val hasSoftware = swCandidates.isNotEmpty()

        val label = "${Resolutions.label(shortSide)} ${fps} FPS"

        return when {
            hwRate -> PresetCapabilityInfo(
                shortSide = shortSide,
                fps = fps,
                supportTier = PresetSupportTier.HARDWARE_OPTIMAL,
                preferredCodec = preferredCodec,
                statusLabel = "Hardware accelerated",
                detailReason = null,
                isRecommended = isRecommended
            )
            hwOffline -> PresetCapabilityInfo(
                shortSide = shortSide,
                fps = fps,
                supportTier = PresetSupportTier.HARDWARE_COMPATIBLE,
                preferredCodec = preferredCodec,
                statusLabel = "Hardware encoding",
                detailReason = null,
                isRecommended = isRecommended
            )
            hasSoftware -> {
                val swCodec = if (avcCandidates.any { !it.choice.hardware }) OutCodec.AVC else OutCodec.HEVC
                PresetCapabilityInfo(
                    shortSide = shortSide,
                    fps = fps,
                    supportTier = PresetSupportTier.SOFTWARE_FALLBACK,
                    preferredCodec = swCodec,
                    statusLabel = "Software encoder fallback",
                    detailReason = "Software encoding will be used at $label (may take longer)",
                    isRecommended = isRecommended
                )
            }
            else -> PresetCapabilityInfo(
                shortSide = shortSide,
                fps = fps,
                supportTier = PresetSupportTier.UNSUPPORTED,
                preferredCodec = OutCodec.AVC,
                statusLabel = "Unsupported on this device",
                detailReason = "No compatible hardware or software encoder on this device supports $label.",
                isRecommended = false
            )
        }
    }

    /**
     * Builds the full device export capability report for all standard resolutions & FPS values,
     * choosing honest device-tier recommendations without silently downgrading user selections.
     */
    fun buildReport(
        profile: DeviceProfile,
        presetCandidates: Map<Pair<Int, Int>, Pair<List<ExportCapabilities.EncoderCandidateInfo>, List<ExportCapabilities.EncoderCandidateInfo>>>
    ): DeviceExportCapabilityReport {
        val effectiveTier = ExportDevicePolicy.resolveEffectiveTier(profile)
        val preliminary = LinkedHashMap<Pair<Int, Int>, PresetCapabilityInfo>()
        var maxHwRes = 0

        for (res in STANDARD_RESOLUTIONS) {
            for (fps in STANDARD_FPS) {
                val pair = presetCandidates[res to fps] ?: (emptyList<ExportCapabilities.EncoderCandidateInfo>() to emptyList())
                val info = evaluatePreset(
                    shortSide = res,
                    fps = fps,
                    avcCandidates = pair.first,
                    hevcCandidates = pair.second,
                    isRecommended = false
                )
                preliminary[res to fps] = info
                if (info.isHardware && res > maxHwRes) {
                    maxHwRes = res
                }
            }
        }

        val targetRecRes = when (effectiveTier) {
            Tier.LOW -> 720
            Tier.MID -> 1080
            Tier.HIGH -> 1080
        }
        val targetRecFps = 30
        val recommendedPair = when {
            preliminary[targetRecRes to targetRecFps]?.isHardware == true -> targetRecRes to targetRecFps
            preliminary[1080 to 30]?.isHardware == true -> 1080 to 30
            preliminary[720 to 30]?.isHardware == true -> 720 to 30
            preliminary[targetRecRes to targetRecFps]?.isSupported == true -> targetRecRes to targetRecFps
            else -> preliminary.entries.firstOrNull { it.value.isSupported }?.key ?: (1080 to 30)
        }

        val finalMatrix = LinkedHashMap<Pair<Int, Int>, PresetCapabilityInfo>(preliminary.size)
        for ((key, info) in preliminary) {
            finalMatrix[key] = if (key == recommendedPair) info.copy(isRecommended = true) else info
        }

        return DeviceExportCapabilityReport(
            tier = effectiveTier,
            recommendedResolution = recommendedPair.first,
            recommendedFps = recommendedPair.second,
            maxHardwareResolution = maxHwRes,
            presetMatrix = finalMatrix
        )
    }
}

/**
 * Thread-safe, process-cached Android capability probe.
 * Guarantees `MediaCodecList` enumeration never runs on the Main Thread during UI composition
 * or when starting an export.
 */
object ExportCapabilitiesCache {

    @Volatile
    private var cachedCapabilities: ExportCapabilities? = null
    private val reportCache = ConcurrentHashMap<Aspect, DeviceExportCapabilityReport>()

    fun getCapabilities(): ExportCapabilities {
        cachedCapabilities?.let { return it }
        synchronized(this) {
            cachedCapabilities?.let { return it }
            return ExportCapabilities().also { cachedCapabilities = it }
        }
    }

    suspend fun getReport(
        context: Context,
        aspect: Aspect
    ): DeviceExportCapabilityReport {
        reportCache[aspect]?.let { return it }
        return withContext(Dispatchers.Default) {
            reportCache[aspect]?.let { return@withContext it }
            val appCtx = context.applicationContext
            val profile = try {
                DeviceProfileProbe(appCtx).probe()
            } catch (_: Throwable) {
                DeviceProfile(
                    sdk = android.os.Build.VERSION.SDK_INT,
                    totalRamMb = 4096L,
                    isLowRam = false,
                    mediaPerfClass = 0,
                    hwAvcEnc1080p60 = true,
                    hwAvcDecInstances = 4,
                    cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                    is64Bit = android.os.Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
                )
            }
            val caps = getCapabilities()
            val candidateMap = LinkedHashMap<Pair<Int, Int>, Pair<List<ExportCapabilities.EncoderCandidateInfo>, List<ExportCapabilities.EncoderCandidateInfo>>>()
            for (res in ExportCapabilityResolver.STANDARD_RESOLUTIONS) {
                for (fps in ExportCapabilityResolver.STANDARD_FPS) {
                    val avcSpec = OutputSpec(aspect, res, fps, Quality.HIGH, OutCodec.AVC)
                    val hevcSpec = OutputSpec(aspect, res, fps, Quality.HIGH, OutCodec.HEVC)
                    val avcList = caps.inspectCandidates(avcSpec, allowSoftware = true)
                    val hevcList = caps.inspectCandidates(hevcSpec, allowSoftware = true)
                    candidateMap[res to fps] = avcList to hevcList
                }
            }
            val report = ExportCapabilityResolver.buildReport(profile, candidateMap)
            reportCache[aspect] = report
            report
        }
    }

    fun selectPreferredCodecCached(
        aspect: Aspect,
        shortSide: Int,
        fps: Int,
        quality: Quality
    ): OutCodec {
        reportCache[aspect]?.lookup(shortSide, fps)?.let { return it.preferredCodec }
        return try {
            getCapabilities().selectPreferredCodec(aspect, shortSide, fps, quality)
        } catch (_: Throwable) {
            OutCodec.AVC
        }
    }
}
