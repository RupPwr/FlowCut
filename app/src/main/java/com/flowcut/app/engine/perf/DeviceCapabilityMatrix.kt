package com.flowcut.app.engine.perf

/**
 * Unified 5-level hardware capability tier consolidating legacy [Tier], [GpuTier], and
 * thumbnail tier classifications into a single authoritative ladder.
 */
enum class DeviceTier {
    ULTRA_LOW,
    LOW,
    MID,
    HIGH,
    FLAGSHIP;

    /** Projects the unified 5-level tier onto the legacy 3-level [Tier] for backward compatibility. */
    fun toLegacyTier(): Tier = when (this) {
        ULTRA_LOW, LOW -> Tier.LOW
        MID -> Tier.MID
        HIGH, FLAGSHIP -> Tier.HIGH
    }
}

/**
 * Single Source of Truth combining probed hardware capabilities ([DeviceProfile]) and
 * offline chipset/OEM quirks ([DeviceQuirks]) into one immutable, consistent decision matrix.
 *
 * Pure Kotlin (zero `android.*` dependencies) for 100% deterministic JVM unit testing.
 * All policies (`TierPolicy`, `PreviewAdaptivePolicy`, `ExportDevicePolicy`, `PipDecodePolicy`,
 * `LoadScalingPolicy`, `ThumbnailCapabilityPolicy`, `ExportCapabilityResolver`) read from
 * this resolved matrix instead of computing conflicting tiers independently.
 */
data class DeviceCapabilityMatrix(
    val profile: DeviceProfile,
    val quirks: DeviceQuirks,
    val deviceTier: DeviceTier,
    val tier: Tier,
    val gpuTier: GpuTier,
    val isSingleVpu: Boolean,
    val maxSafeExportResolution: Int,
    val supportedExportResolutions: List<Int>,
    val qualityBudget: QualityBudget
) {
    val supports4kExport: Boolean get() = maxSafeExportResolution >= 2160
    val supports1440pExport: Boolean get() = maxSafeExportResolution >= 1440

    companion object {
        const val MIN_EXPORT_RESOLUTION: Int = 480
        const val MAX_POSSIBLE_EXPORT_RESOLUTION: Int = 2160
        val ALL_EXPORT_RESOLUTIONS: List<Int> = listOf(480, 720, 1080, 1440, 2160)

        val DEFAULT_PROFILE: DeviceProfile = DeviceProfile(
            sdk = 30,
            totalRamMb = 4096L,
            isLowRam = false,
            mediaPerfClass = 0,
            hwAvcEnc1080p60 = true,
            hwAvcDecInstances = 4,
            cpuCores = 8,
            is64Bit = true,
            hw1440pEnc = false,
            hw4kEnc = false,
            gpuTier = GpuTier.MID
        )

        val DEFAULT: DeviceCapabilityMatrix = resolve(DEFAULT_PROFILE, DeviceQuirks.NONE)

        /**
         * Resolves a unified, immutable [DeviceCapabilityMatrix] from a [DeviceProfile] and
         * optional pre-evaluated [DeviceQuirks] (defaults to [DeviceQuirkRegistry.resolve]).
         */
        fun resolve(
            profile: DeviceProfile,
            quirks: DeviceQuirks = DeviceQuirkRegistry.resolve(profile)
        ): DeviceCapabilityMatrix {
            val isSingleVpu = profile.isSingleVpuConstrained() || quirks.isSingleVpuChipset
            val deviceTier = classifyDeviceTier(profile, isSingleVpu)
            val legacyTier = deviceTier.toLegacyTier()
            val resolvedGpuTier = resolveGpuTier(profile, deviceTier, isSingleVpu)
            val maxSafeExportRes = resolveMaxSafeExportResolution(
                profile = profile,
                deviceTier = deviceTier,
                isSingleVpu = isSingleVpu,
                quirks = quirks
            )
            val supportedResolutions = ALL_EXPORT_RESOLUTIONS.filter { it <= maxSafeExportRes }
            val baseBudget = buildQualityBudget(legacyTier)
            val budget = if (quirks.conservativeThumbnailBudget) {
                baseBudget.copy(
                    overlayTexBudgetMb = minOf(baseBudget.overlayTexBudgetMb, 64),
                    thumbnailMemEntries = minOf(baseBudget.thumbnailMemEntries, 96)
                )
            } else {
                baseBudget
            }

            return DeviceCapabilityMatrix(
                profile = profile,
                quirks = quirks,
                deviceTier = deviceTier,
                tier = legacyTier,
                gpuTier = resolvedGpuTier,
                isSingleVpu = isSingleVpu,
                maxSafeExportResolution = maxSafeExportRes,
                supportedExportResolutions = supportedResolutions,
                qualityBudget = budget
            )
        }

        /**
         * Single authoritative device tier classifier spanning Android 11+ (minSdk 30) hardware.
         *
         * Eliminates divergence between `TierPolicy`, `ExportDevicePolicy`, and
         * `ThumbnailCapabilityPolicy` by unifying RAM, 64-bit ABI, CPU cores, MediaCodec
         * concurrency, Media Performance Class, and single-VPU constraints in one place.
         */
        fun classifyDeviceTier(
            profile: DeviceProfile,
            isSingleVpu: Boolean = profile.isSingleVpuConstrained() || DeviceQuirkRegistry.resolve(profile).isSingleVpuChipset
        ): DeviceTier {
            if (profile.isLowRam ||
                profile.totalRamMb in 1L..2559L ||
                profile.hwAvcDecInstances <= 2 ||
                (!profile.is64Bit && profile.totalRamMb < 4096L)
            ) {
                return DeviceTier.ULTRA_LOW
            }
            if (profile.totalRamMb < 3600L ||
                !profile.hwAvcEnc1080p60 ||
                profile.cpuCores <= 4 ||
                profile.hwAvcDecInstances <= 3 ||
                (isSingleVpu && profile.totalRamMb < 5000L)
            ) {
                return DeviceTier.LOW
            }
            if (!profile.is64Bit ||
                profile.totalRamMb < 6000L ||
                profile.cpuCores < 6 ||
                profile.hwAvcDecInstances < 5 ||
                isSingleVpu
            ) {
                return DeviceTier.MID
            }
            val isFlagship = profile.totalRamMb >= 7500L &&
                profile.cpuCores >= 8 &&
                profile.hwAvcDecInstances >= 8 &&
                (profile.mediaPerfClass >= 33 || (profile.hw4kEnc && profile.hwAvcEnc1080p60))
            return if (isFlagship) DeviceTier.FLAGSHIP else DeviceTier.HIGH
        }

        /**
         * Resolves GPU capability tier consistently with [DeviceProfile.gpuTier] while clamping
         * single-VPU / low-tier silicon so GPU upload budgets never overshoot real fill-rate.
         */
        fun resolveGpuTier(
            profile: DeviceProfile,
            deviceTier: DeviceTier,
            isSingleVpu: Boolean
        ): GpuTier {
            val raw = profile.gpuTier
            return when {
                deviceTier == DeviceTier.ULTRA_LOW -> GpuTier.LOW
                isSingleVpu && raw.ordinal > GpuTier.MID.ordinal -> GpuTier.MID
                else -> raw
            }
        }

        /**
         * Dynamically resolves the maximum safe export short-side resolution (1080p / 1440p / 2160p):
         * - `2160p` (4K) is unlocked ONLY when the device is `HIGH` or `FLAGSHIP`, NOT single-VPU,
         *   has verified hardware 4K encoder support (`profile.hw4kEnc`), and has no quirk cap.
         * - `MID` devices are capped at `1440p` when verified 1440p/4K HW encode is available
         *   (and not RAM-constrained single-VPU), otherwise `1080p`.
         * - `LOW` / `ULTRA_LOW` devices are safely capped at `1080p`.
         * - Any non-null [DeviceQuirks.maxSafeExportHeight] hard cap always wins.
         */
        fun resolveMaxSafeExportResolution(
            profile: DeviceProfile,
            deviceTier: DeviceTier,
            isSingleVpu: Boolean,
            quirks: DeviceQuirks
        ): Int {
            val has1440pHw = profile.hw1440pEnc || profile.hw4kEnc
            val tierCap = when (deviceTier) {
                DeviceTier.ULTRA_LOW, DeviceTier.LOW -> 1080
                DeviceTier.MID -> when {
                    isSingleVpu && profile.totalRamMb < 5000L -> 1080
                    has1440pHw -> 1440
                    else -> 1080
                }
                DeviceTier.HIGH, DeviceTier.FLAGSHIP -> when {
                    !isSingleVpu && profile.hw4kEnc -> 2160
                    has1440pHw -> 1440
                    else -> 1080
                }
            }
            val quirkCap = quirks.maxSafeExportHeight
            val effectiveCap = if (quirkCap != null) minOf(tierCap, quirkCap) else tierCap
            return effectiveCap.coerceIn(MIN_EXPORT_RESOLUTION, MAX_POSSIBLE_EXPORT_RESOLUTION)
        }

        fun buildQualityBudget(tier: Tier): QualityBudget = when (tier) {
            Tier.LOW -> QualityBudget(
                tier = Tier.LOW,
                pipDecodeThreads = 1,
                overlayTexBudgetMb = 64,
                pipUpdateFps = 15,
                autoProxy = true,
                thumbnailMemEntries = 96,
                recommendedExportResolution = 720,
                recommendedExportFps = 30,
                maxAudioOverlayDecoders = 4,
                exportPipMaxDim = 720
            )
            Tier.MID -> QualityBudget(
                tier = Tier.MID,
                pipDecodeThreads = 2,
                overlayTexBudgetMb = 128,
                pipUpdateFps = 30,
                autoProxy = true,
                thumbnailMemEntries = 160,
                recommendedExportResolution = 1080,
                recommendedExportFps = 30,
                maxAudioOverlayDecoders = 6,
                exportPipMaxDim = 1080
            )
            Tier.HIGH -> QualityBudget(
                tier = Tier.HIGH,
                pipDecodeThreads = 2,
                overlayTexBudgetMb = 256,
                pipUpdateFps = 30,
                autoProxy = false,
                thumbnailMemEntries = 256,
                recommendedExportResolution = 1080,
                recommendedExportFps = 30,
                maxAudioOverlayDecoders = 8,
                exportPipMaxDim = 1080
            )
        }
    }
}
