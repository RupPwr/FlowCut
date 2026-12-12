package com.flowcut.app.engine.perf

import android.os.Build

/**
 * Immutable hardware identity snapshot used for offline chipset & OEM quirk classification.
 * Decoupled from `android.os.Build` so [DeviceQuirkRegistry.evaluate] is 100% deterministic on JVM.
 */
data class DeviceHardwareIdentity(
    val manufacturer: String = "",
    val brand: String = "",
    val hardware: String = "",
    val board: String = "",
    val socModel: String = "",
    val glRenderer: String = "",
    val sdk: Int = 30
) {
    fun hasAnyIdentity(): Boolean =
        manufacturer.isNotBlank() ||
            brand.isNotBlank() ||
            hardware.isNotBlank() ||
            board.isNotBlank() ||
            socModel.isNotBlank() ||
            glRenderer.isNotBlank()
}

/**
 * Explicit, deterministic hardware/OEM quirk flags resolved purely offline.
 *
 * Consumed by [DeviceCapabilityMatrix] and codec/export policies to prevent VPU starvation,
 * `MediaCodec.configure` hangs, `ERROR_RECLAIMED` storms, green-bar encoder stride corruption,
 * and unsafe export resolutions on buggy vendor HALs.
 */
data class DeviceQuirks(
    /** Entry-level single-VPU SoC (e.g., Helio G/MT67xx/MT6833, Unisoc T6xx/T7xx, SD 4xx/low-6xx). */
    val isSingleVpuChipset: Boolean = false,
    /** Omit `MediaFormat.KEY_OPERATING_RATE` where OEM/SoC HALs hang or reject configure(). */
    val disableOperatingRateKey: Boolean = false,
    /** Route secondary PIP video streams to software decode to prevent `ERROR_RECLAIMED` / VPU stalls. */
    val preferSoftwarePipDecode: Boolean = false,
    /** Enforce 16-pixel macroblock alignment on video encoders to prevent green bars / configure errors. */
    val requireMacroblock16Alignment: Boolean = false,
    /** Optional hard short-side export resolution cap (e.g., 1080 or 1440) for known constrained/buggy encoders. */
    val maxSafeExportHeight: Int? = null,
    /** Route Main Clip video decode straight to software after repeated HW stalls on unknown devices. */
    val preferSoftwareMainDecode: Boolean = false,
    /** Optional preview short-side cap (e.g., 540px) learned after sustained severe preview jank. */
    val previewResolutionCap: Int? = null,
    /** Optional concurrent PiP decoder cap learned after repeated multi-PiP VPU exhaustion. */
    val maxSafeConcurrentPipCap: Int? = null,
    /** Tighter timeline thumbnail & overlay RAM caps learned after repeated EMERGENCY memory pressure. */
    val conservativeThumbnailBudget: Boolean = false
) {
    /**
     * Combines static hardware quirks with runtime [learned] overrides:
     * booleans combine with logical OR; numeric caps take the safer minimum (`minOfNotNull`).
     */
    fun mergeWith(learned: LearnedQuirks): DeviceQuirks {
        if (!learned.hasAnyActiveOverride) return this
        return copy(
            disableOperatingRateKey = disableOperatingRateKey || learned.disableOperatingRateKey,
            preferSoftwarePipDecode = preferSoftwarePipDecode || learned.preferSoftwarePipDecode,
            requireMacroblock16Alignment = requireMacroblock16Alignment || learned.requireMacroblock16Alignment,
            maxSafeExportHeight = minOfNotNull(maxSafeExportHeight, learned.maxSafeExportHeightCap),
            preferSoftwareMainDecode = preferSoftwareMainDecode || learned.preferSoftwareMainDecode,
            previewResolutionCap = minOfNotNull(previewResolutionCap, learned.previewResolutionCap),
            maxSafeConcurrentPipCap = minOfNotNull(maxSafeConcurrentPipCap, learned.maxSafeConcurrentPipCap),
            conservativeThumbnailBudget = conservativeThumbnailBudget || learned.conservativeThumbnailBudget
        )
    }

    companion object {
        val NONE = DeviceQuirks()

        private fun minOfNotNull(a: Int?, b: Int?): Int? = when {
            a != null && b != null -> minOf(a, b)
            a != null -> a
            else -> b
        }
    }
}

/**
 * Offline, zero-network chipset and OEM quirk registry for Android 11+ (minSdk 30) devices.
 */
object DeviceQuirkRegistry {

    // MediaTek patterns
    private val MTK_ANY_RX = Regex("""\b(mt6\d{3}\w*|mt8\d{3}\w*|helio|dimensity)\b""")
    private val MTK_HELIO_ENTRY_RX = Regex("""\b(mt67\d{2}\w*|mt65\d{2}\w*|helio\s*[gpa]\d{2}\w*)\b""")
    private val MTK_MT6833_RX = Regex("""\bmt6833\w*\b""")

    // Unisoc / Spreadtrum patterns (T606, T610, T612, T616, T618, T700, T760, SC9863A, etc.)
    private val UNISOC_RX = Regex("""\b(unisoc|sprd|spreadtrum|ums\d{3,4}\w*|sc98\d{2}\w*|sp98\d{2}\w*|tiger\s*t[67]\d{2}\w*|t6\d{2}|t7\d{2})\b""")

    // Qualcomm Snapdragon 4xx and entry-level 6xx (single-VPU Adreno 506/610/619 class)
    private val QCOM_LOW_RX = Regex(
        """\b(sdm4\d{2}|sm4\d{3}|msm89\d{2}|qm215|sdm632|sdm660|sdm665|sm6115|sm6125|sm6225|sm6375|bengal|trinket|khaje|holi|blair|snapdragon\s*4\d{2}|snapdragon\s*6(1\d|2\d|3\d|6[025]|8[05]))\b"""
    )
    private val QCOM_1080P_CAP_RX = Regex(
        """\b(sdm4\d{2}|sm4\d{3}|msm89\d{2}|qm215|sdm632|sdm660|sdm665|sm6115|sm6125|sm6225|bengal|trinket|khaje|snapdragon\s*4\d{2}|snapdragon\s*6(1\d|2\d|32|6[025]|8[05]))\b"""
    )

    // Samsung Exynos patterns
    private val EXYNOS_ANY_RX = Regex("""\b(exynos\s*\d{3,4}\w*|s5e\d{4}\w*|universal\d{4}\w*)\b""")
    private val EXYNOS_ENTRY_RX = Regex(
        """\b(exynos\s*(850|7870|7884|7885|7904|9610|9611|1280|1330)|s5e3830|s5e8535|universal3830|universal7885|universal9611)\b"""
    )
    private val EXYNOS_1080P_CAP_RX = Regex(
        """\b(exynos\s*(850|7870|7884|7885|7904)|s5e3830|universal3830|universal7885)\b"""
    )

    // Huawei / Honor Kirin
    private val KIRIN_RX = Regex("""\b(kirin\s*\d{3,4}\w*|hi36\d{2}\w*|hi62\d{2}\w*)\b""")

    // Low-end GPU renderers (fallback when SoC/board strings are generic)
    private val LOW_GPU_RENDERER_RX = Regex(
        """(mali-g52(\s*mc1)?|mali-g57\s*mc1|mali-g31|mali-t[78]\d{2}|powervr(\s*rogue)?\s*(ge8\d{3}|gm9\d{3}|ge|gm|rogue)?|imgtec|adreno.*(50[45689]|61[02]))"""
    )
    private val POWERVR_RX = Regex("""powervr|imgtec""")
    private val LEGACY_ADRENO_MB16_RX = Regex("""adreno.*(50\d|610)""")

    private val TRANSSION_OEMS = setOf("tecno", "infinix", "itel")

    /**
     * Reads current device hardware identifiers from `android.os.Build` safely.
     * Uses `Build.SOC_MODEL` on API 31+ and tolerates mocked/null JVM test environments.
     */
    fun readBuildIdentity(glRenderer: String = ""): DeviceHardwareIdentity {
        val sdk = try { Build.VERSION.SDK_INT } catch (_: Throwable) { 30 }
        val socModel = if (sdk >= Build.VERSION_CODES.S) {
            safeBuildString { Build.SOC_MODEL }
        } else {
            ""
        }
        return DeviceHardwareIdentity(
            manufacturer = safeBuildString { Build.MANUFACTURER },
            brand = safeBuildString { Build.BRAND },
            hardware = safeBuildString { Build.HARDWARE },
            board = safeBuildString { Build.BOARD },
            socModel = socModel,
            glRenderer = glRenderer.trim(),
            sdk = if (sdk > 0) sdk else 30
        )
    }

    /**
     * Resolves [DeviceQuirks] from a probed [DeviceProfile]'s stored hardware identity fields.
     */
    fun resolve(profile: DeviceProfile): DeviceQuirks {
        val identity = DeviceHardwareIdentity(
            manufacturer = profile.manufacturer,
            brand = profile.brand,
            hardware = profile.hardware,
            board = profile.board,
            socModel = profile.socModel,
            glRenderer = profile.glRenderer,
            sdk = profile.sdk
        )
        return evaluate(identity)
    }

    /**
     * Pure deterministic offline evaluation of [DeviceQuirks] from hardware identity fields.
     */
    fun evaluate(identity: DeviceHardwareIdentity): DeviceQuirks {
        if (!identity.hasAnyIdentity()) return DeviceQuirks.NONE

        val mfr = identity.manufacturer.trim().lowercase()
        val brand = identity.brand.trim().lowercase()
        val hw = identity.hardware.trim().lowercase()
        val board = identity.board.trim().lowercase()
        val soc = identity.socModel.trim().lowercase()
        val gl = identity.glRenderer.trim().lowercase()
        val chipTokens = "$hw $board $soc"
        val sdk = identity.sdk

        val isMtkAny = MTK_ANY_RX.containsMatchIn(chipTokens)
        val isMtkHelioEntry = MTK_HELIO_ENTRY_RX.containsMatchIn(chipTokens)
        val isMtk6833 = MTK_MT6833_RX.containsMatchIn(chipTokens)
        val isUnisoc = UNISOC_RX.containsMatchIn(chipTokens)
        val isQcomLow = QCOM_LOW_RX.containsMatchIn(chipTokens)
        val isQcom1080pCap = QCOM_1080P_CAP_RX.containsMatchIn(chipTokens)
        val isExynosAny = EXYNOS_ANY_RX.containsMatchIn(chipTokens)
        val isExynosEntry = EXYNOS_ENTRY_RX.containsMatchIn(chipTokens)
        val isExynos1080pCap = EXYNOS_1080P_CAP_RX.containsMatchIn(chipTokens)
        val isKirin = KIRIN_RX.containsMatchIn(chipTokens)
        val isLowGpu = LOW_GPU_RENDERER_RX.containsMatchIn(gl)
        val isPowerVr = POWERVR_RX.containsMatchIn(gl)
        val isLegacyAdrenoMb16 = LEGACY_ADRENO_MB16_RX.containsMatchIn(gl)
        val isTranssion = mfr in TRANSSION_OEMS || brand in TRANSSION_OEMS

        val isSingleVpu = isMtkHelioEntry ||
            isMtk6833 ||
            isUnisoc ||
            isQcomLow ||
            isExynosEntry ||
            isLowGpu

        val disableOperatingRate = isUnisoc ||
            (isMtkHelioEntry && sdk <= 32) ||
            (isExynosEntry || (mfr == "samsung" && isExynosAny && sdk <= 31)) ||
            (isTranssion && isSingleVpu) ||
            isKirin

        val preferSoftwarePip = isUnisoc ||
            (isMtkHelioEntry && sdk <= 32) ||
            isPowerVr ||
            (isQcom1080pCap && sdk <= 31) ||
            isExynos1080pCap

        val requireMb16 = isMtkAny ||
            isUnisoc ||
            isExynosAny ||
            isQcomLow ||
            isPowerVr ||
            isLegacyAdrenoMb16

        val maxSafeExportHeight: Int? = when {
            isUnisoc -> 1080
            isMtkHelioEntry -> 1080
            isQcom1080pCap -> 1080
            isExynos1080pCap -> 1080
            isPowerVr -> 1080
            isMtk6833 -> 1440
            else -> null
        }

        return DeviceQuirks(
            isSingleVpuChipset = isSingleVpu,
            disableOperatingRateKey = disableOperatingRate,
            preferSoftwarePipDecode = preferSoftwarePip,
            requireMacroblock16Alignment = requireMb16,
            maxSafeExportHeight = maxSafeExportHeight
        )
    }

    private inline fun safeBuildString(provider: () -> String?): String {
        return try {
            provider()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }
}
