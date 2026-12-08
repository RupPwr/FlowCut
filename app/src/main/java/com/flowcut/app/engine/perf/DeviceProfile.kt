package com.flowcut.app.engine.perf

/**
 * Pure Kotlin hardware & system profile representations.
 * Zero android.* dependencies to ensure 100% JVM unit testability.
 */
enum class GpuTier { LOW, MID, HIGH, FLAGSHIP }

data class DeviceProfile(
    val sdk: Int,
    val totalRamMb: Long,
    val isLowRam: Boolean,
    val mediaPerfClass: Int,        // API 31+; 0 when lower or unknown
    val hwAvcEnc1080p60: Boolean,   // ExportCapabilities 1080p60 hardware encode capability
    val hwAvcDecInstances: Int,     // CodecCapabilities.maxSupportedInstances upper-bound hint
    val cpuCores: Int = 8,
    val is64Bit: Boolean = true,
    val hwHevcEnc1080p: Boolean = false,
    val hw1440pEnc: Boolean = false,
    val hw4kEnc: Boolean = false,
    val gpuTier: GpuTier = GpuTier.MID,
    val hasVulkan11: Boolean = false,
    val glEsVersionMajor: Int = 3,
    val glEsVersionMinor: Int = 0,
    val memoryClassMb: Int = 256,
    val hwAvcDecMaxPps: Long = 0L,  // API 29+ VideoCapabilities real decode throughput (pixels/sec); 0 = unknown
    val hwAvcDec4k: Boolean = false,
    val hwHevcDecSupported: Boolean = true,
    val hwHevcDecInstances: Int = hwAvcDecInstances,
    val displayRefreshHz: Float = 60f,
    val manufacturer: String = "",
    val brand: String = "",
    val hardware: String = "",
    val board: String = "",
    val socModel: String = "",
    val glRenderer: String = ""
) {
    /**
     * True when the probed hardware video decoder is a single-VPU entry-level block
     * (sustained decode ceiling <= ~1080p60 / 150M pps, no 4K decode/encode) such as
     * MediaTek Helio G80 (Redmi 9 Prime) or Unisoc T700 (Moto E40).
     *
     * Returns false when [hwAvcDecMaxPps] was not probed (0L) so legacy callers remain unaffected.
     */
    fun isSingleVpuConstrained(): Boolean {
        if (hwAvcDecMaxPps <= 0L) return false
        return hwAvcDecMaxPps <= 150_000_000L && !hwAvcDec4k && !hw4kEnc
    }

    companion object {
        /**
         * Classifies device GPU / HWUI texture upload headroom using OpenGL ES version,
         * Vulkan 1.1+ availability, Media Performance Class, hardware media blocks, and RAM.
         */
        fun classifyGpuTier(
            totalRamMb: Long,
            isLowRam: Boolean,
            mediaPerfClass: Int,
            hwAvcEnc1080p60: Boolean,
            hw4kEnc: Boolean,
            glEsVersionMajor: Int,
            glEsVersionMinor: Int,
            hasVulkan11: Boolean
        ): GpuTier {
            if (isLowRam ||
                totalRamMb in 1L..2559L ||
                glEsVersionMajor < 3 ||
                (glEsVersionMajor == 3 && glEsVersionMinor < 1 && !hasVulkan11 && !hwAvcEnc1080p60)
            ) {
                return GpuTier.LOW
            }
            val isFlagshipGpu = hasVulkan11 &&
                glEsVersionMajor >= 3 &&
                glEsVersionMinor >= 2 &&
                totalRamMb >= 7500L &&
                (mediaPerfClass >= 33 || (hw4kEnc && hwAvcEnc1080p60))
            if (isFlagshipGpu) {
                return GpuTier.FLAGSHIP
            }
            val isHighGpu = glEsVersionMajor >= 3 &&
                glEsVersionMinor >= 2 &&
                totalRamMb >= 5600L &&
                (hasVulkan11 || hwAvcEnc1080p60)
            if (isHighGpu) {
                return GpuTier.HIGH
            }
            return GpuTier.MID
        }
    }
}

enum class Tier { LOW, MID, HIGH }

data class QualityBudget(
    val tier: Tier,
    val pipDecodeThreads: Int,
    val overlayTexBudgetMb: Int,
    val pipUpdateFps: Int,
    val autoProxy: Boolean,
    val thumbnailMemEntries: Int = 256,
    val recommendedExportResolution: Int = 1080,
    val recommendedExportFps: Int = 30,
    val maxAudioOverlayDecoders: Int = 6,
    val exportPipMaxDim: Int = 1080
)
