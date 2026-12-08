package com.flowcut.app.engine.perf

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality

/**
 * System and hardware capabilities probe with SharedPreferences caching.
 * Keyed by Build.FINGERPRINT so cold app startup reads cached profile in < 1 ms.
 */
class DeviceProfileProbe(private val context: Context) {

    companion object {
        private const val PREFS_NAME = "flowcut_device_profile"
        private const val PROBE_SCHEMA_VERSION = 6
        private const val KEY_PROBE_VERSION = "probe_version"
        private const val KEY_FINGERPRINT = "fingerprint"
        private const val KEY_SDK = "sdk"
        private const val KEY_TOTAL_RAM_MB = "total_ram_mb"
        private const val KEY_IS_LOW_RAM = "is_low_ram"
        private const val KEY_MEDIA_PERF_CLASS = "media_perf_class"
        private const val KEY_HW_AVC_ENC_1080P60 = "hw_avc_enc_1080p60"
        private const val KEY_HW_AVC_DEC_INSTANCES = "hw_avc_dec_instances"
        private const val KEY_CPU_CORES = "cpu_cores"
        private const val KEY_IS_64_BIT = "is_64_bit"
        private const val KEY_HW_HEVC_ENC_1080P = "hw_hevc_enc_1080p"
        private const val KEY_HW_1440P_ENC = "hw_1440p_enc"
        private const val KEY_HW_4K_ENC = "hw_4k_enc"
        private const val KEY_GPU_TIER = "gpu_tier"
        private const val KEY_HAS_VULKAN_11 = "has_vulkan_11"
        private const val KEY_GLES_MAJOR = "gles_major"
        private const val KEY_GLES_MINOR = "gles_minor"
        private const val KEY_MEMORY_CLASS_MB = "memory_class_mb"
        private const val KEY_HW_AVC_DEC_MAX_PPS = "hw_avc_dec_max_pps"
        private const val KEY_HW_AVC_DEC_4K = "hw_avc_dec_4k"
        private const val KEY_HW_HEVC_DEC_SUPPORTED = "hw_hevc_dec_supported"
        private const val KEY_HW_HEVC_DEC_INSTANCES = "hw_hevc_dec_instances"
        private const val KEY_DISPLAY_REFRESH_HZ = "display_refresh_hz"
        private const val KEY_GL_RENDERER = "gl_renderer"
        private const val VULKAN_VERSION_1_1 = 0x401000

        /** Persists a GL_RENDERER string discovered on the GL thread for future cold starts. */
        fun saveGlRenderer(context: Context, glRenderer: String) {
            val trimmed = glRenderer.trim()
            if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) return
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_GL_RENDERER, trimmed)
                    .apply()
            } catch (_: Throwable) {}
        }
    }

    private data class HwDecoderMetrics(
        val avcInstances: Int,
        val avcMaxPps: Long,
        val avc4k: Boolean,
        val hevcSupported: Boolean,
        val hevcInstances: Int
    )

    /**
     * Returns cached profile if Build.FINGERPRINT and probe schema version match, otherwise
     * performs full hardware probe and persists the result.
     * Display refresh rate is always read live (cheap < 0.2ms query) because users can
     * switch 60Hz/90Hz/120Hz in Android Display Settings without changing Build.FINGERPRINT.
     */
    fun probe(): DeviceProfile {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedFingerprint = prefs.getString(KEY_FINGERPRINT, null)
        val cachedVersion = prefs.getInt(KEY_PROBE_VERSION, 0)
        val currentFingerprint = Build.FINGERPRINT
        val liveRefreshHz = queryDisplayRefreshHz()

        val cachedGlRenderer = prefs.getString(KEY_GL_RENDERER, null).orEmpty()
        val identity = DeviceQuirkRegistry.readBuildIdentity(cachedGlRenderer)

        if (cachedVersion == PROBE_SCHEMA_VERSION &&
            cachedFingerprint == currentFingerprint &&
            prefs.contains(KEY_TOTAL_RAM_MB)
        ) {
            val cachedGpuTier = try {
                GpuTier.valueOf(prefs.getString(KEY_GPU_TIER, GpuTier.MID.name) ?: GpuTier.MID.name)
            } catch (_: Throwable) {
                GpuTier.MID
            }
            val avcInstances = prefs.getInt(KEY_HW_AVC_DEC_INSTANCES, 1)
            val cached4kEnc = prefs.getBoolean(KEY_HW_4K_ENC, false)
            return DeviceProfile(
                sdk = prefs.getInt(KEY_SDK, Build.VERSION.SDK_INT),
                totalRamMb = prefs.getLong(KEY_TOTAL_RAM_MB, 0L),
                isLowRam = prefs.getBoolean(KEY_IS_LOW_RAM, false),
                mediaPerfClass = prefs.getInt(KEY_MEDIA_PERF_CLASS, 0),
                hwAvcEnc1080p60 = prefs.getBoolean(KEY_HW_AVC_ENC_1080P60, false),
                hwAvcDecInstances = avcInstances,
                cpuCores = prefs.getInt(KEY_CPU_CORES, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)),
                is64Bit = prefs.getBoolean(KEY_IS_64_BIT, Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()),
                hwHevcEnc1080p = prefs.getBoolean(KEY_HW_HEVC_ENC_1080P, false),
                hw1440pEnc = prefs.getBoolean(KEY_HW_1440P_ENC, cached4kEnc),
                hw4kEnc = cached4kEnc,
                gpuTier = cachedGpuTier,
                hasVulkan11 = prefs.getBoolean(KEY_HAS_VULKAN_11, false),
                glEsVersionMajor = prefs.getInt(KEY_GLES_MAJOR, 3),
                glEsVersionMinor = prefs.getInt(KEY_GLES_MINOR, 0),
                memoryClassMb = prefs.getInt(KEY_MEMORY_CLASS_MB, 256),
                hwAvcDecMaxPps = prefs.getLong(KEY_HW_AVC_DEC_MAX_PPS, 0L),
                hwAvcDec4k = prefs.getBoolean(KEY_HW_AVC_DEC_4K, false),
                hwHevcDecSupported = prefs.getBoolean(KEY_HW_HEVC_DEC_SUPPORTED, true),
                hwHevcDecInstances = prefs.getInt(KEY_HW_HEVC_DEC_INSTANCES, avcInstances),
                displayRefreshHz = liveRefreshHz,
                manufacturer = identity.manufacturer,
                brand = identity.brand,
                hardware = identity.hardware,
                board = identity.board,
                socModel = identity.socModel,
                glRenderer = identity.glRenderer
            )
        }

        val probed = runProbe(liveRefreshHz, identity)

        prefs.edit()
            .putInt(KEY_PROBE_VERSION, PROBE_SCHEMA_VERSION)
            .putString(KEY_FINGERPRINT, currentFingerprint)
            .putInt(KEY_SDK, probed.sdk)
            .putLong(KEY_TOTAL_RAM_MB, probed.totalRamMb)
            .putBoolean(KEY_IS_LOW_RAM, probed.isLowRam)
            .putInt(KEY_MEDIA_PERF_CLASS, probed.mediaPerfClass)
            .putBoolean(KEY_HW_AVC_ENC_1080P60, probed.hwAvcEnc1080p60)
            .putInt(KEY_HW_AVC_DEC_INSTANCES, probed.hwAvcDecInstances)
            .putInt(KEY_CPU_CORES, probed.cpuCores)
            .putBoolean(KEY_IS_64_BIT, probed.is64Bit)
            .putBoolean(KEY_HW_HEVC_ENC_1080P, probed.hwHevcEnc1080p)
            .putBoolean(KEY_HW_1440P_ENC, probed.hw1440pEnc)
            .putBoolean(KEY_HW_4K_ENC, probed.hw4kEnc)
            .putString(KEY_GPU_TIER, probed.gpuTier.name)
            .putBoolean(KEY_HAS_VULKAN_11, probed.hasVulkan11)
            .putInt(KEY_GLES_MAJOR, probed.glEsVersionMajor)
            .putInt(KEY_GLES_MINOR, probed.glEsVersionMinor)
            .putInt(KEY_MEMORY_CLASS_MB, probed.memoryClassMb)
            .putLong(KEY_HW_AVC_DEC_MAX_PPS, probed.hwAvcDecMaxPps)
            .putBoolean(KEY_HW_AVC_DEC_4K, probed.hwAvcDec4k)
            .putBoolean(KEY_HW_HEVC_DEC_SUPPORTED, probed.hwHevcDecSupported)
            .putInt(KEY_HW_HEVC_DEC_INSTANCES, probed.hwHevcDecInstances)
            .putFloat(KEY_DISPLAY_REFRESH_HZ, probed.displayRefreshHz)
            .apply()

        return probed
    }

    private fun runProbe(displayRefreshHz: Float, identity: DeviceHardwareIdentity): DeviceProfile {
        val sdk = Build.VERSION.SDK_INT

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        var totalRamMb = 0L
        var isLowRam = false
        var memoryClassMb = 256
        var glEsMajor = 3
        var glEsMinor = 0
        if (am != null) {
            try {
                am.getMemoryInfo(memInfo)
                totalRamMb = (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(0L)
                isLowRam = am.isLowRamDevice
                memoryClassMb = am.memoryClass.coerceAtLeast(64)
                val reqGlEs = am.deviceConfigurationInfo?.reqGlEsVersion ?: 0x00030000
                if (reqGlEs > 0) {
                    glEsMajor = ((reqGlEs and 0xFFFF0000.toInt()) ushr 16).coerceIn(2, 5)
                    glEsMinor = (reqGlEs and 0x0000FFFF).coerceIn(0, 9)
                }
            } catch (_: Throwable) {}
        }

        val hasVulkan11 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                context.packageManager.hasSystemFeature(
                    PackageManager.FEATURE_VULKAN_HARDWARE_VERSION,
                    VULKAN_VERSION_1_1
                )
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

        val mediaPerfClass = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                Build.VERSION.MEDIA_PERFORMANCE_CLASS
            } catch (_: Throwable) {
                0
            }
        } else {
            0
        }

        val capabilities = ExportCapabilities()
        val hwAvcEnc1080p60 = try {
            val choice = capabilities.find(
                OutputSpec(Aspect.R16_9, shortSide = 1080, fps = 60, quality = Quality.HIGH, codec = OutCodec.AVC),
                allowSoftware = false
            )
            choice != null && choice.hardware
        } catch (_: Throwable) {
            false
        }

        val hwHevcEnc1080p = try {
            val choice = capabilities.find(
                OutputSpec(Aspect.R16_9, shortSide = 1080, fps = 30, quality = Quality.HIGH, codec = OutCodec.HEVC),
                allowSoftware = false
            )
            choice != null && choice.hardware
        } catch (_: Throwable) {
            false
        }

        val hw1440pEnc = try {
            capabilities.hasHardwareEncoder(
                OutputSpec(Aspect.R16_9, shortSide = 1440, fps = 30, quality = Quality.HIGH, codec = OutCodec.AVC)
            ) && hasVerifiedHwEncoderPoint(2560, 1440, 30)
        } catch (_: Throwable) {
            false
        }

        val hw4kEnc = try {
            capabilities.hasHardwareEncoder(
                OutputSpec(Aspect.R16_9, shortSide = 2160, fps = 30, quality = Quality.HIGH, codec = OutCodec.AVC)
            ) && hasVerifiedHwEncoderPoint(3840, 2160, 30)
        } catch (_: Throwable) {
            false
        }

        val hwDecMetrics = queryHwDecoderMetrics()
        val cpuCores = try {
            Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        } catch (_: Throwable) {
            4
        }
        val is64Bit = try {
            Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        } catch (_: Throwable) {
            true
        }

        val gpuTier = DeviceProfile.classifyGpuTier(
            totalRamMb = totalRamMb,
            isLowRam = isLowRam,
            mediaPerfClass = mediaPerfClass,
            hwAvcEnc1080p60 = hwAvcEnc1080p60,
            hw4kEnc = hw4kEnc,
            glEsVersionMajor = glEsMajor,
            glEsVersionMinor = glEsMinor,
            hasVulkan11 = hasVulkan11
        )

        return DeviceProfile(
            sdk = sdk,
            totalRamMb = totalRamMb,
            isLowRam = isLowRam,
            mediaPerfClass = mediaPerfClass,
            hwAvcEnc1080p60 = hwAvcEnc1080p60,
            hwAvcDecInstances = hwDecMetrics.avcInstances,
            cpuCores = cpuCores,
            is64Bit = is64Bit,
            hwHevcEnc1080p = hwHevcEnc1080p,
            hw1440pEnc = hw1440pEnc || hw4kEnc,
            hw4kEnc = hw4kEnc,
            gpuTier = gpuTier,
            hasVulkan11 = hasVulkan11,
            glEsVersionMajor = glEsMajor,
            glEsVersionMinor = glEsMinor,
            memoryClassMb = memoryClassMb,
            hwAvcDecMaxPps = hwDecMetrics.avcMaxPps,
            hwAvcDec4k = hwDecMetrics.avc4k,
            hwHevcDecSupported = hwDecMetrics.hevcSupported,
            hwHevcDecInstances = hwDecMetrics.hevcInstances,
            displayRefreshHz = displayRefreshHz,
            manufacturer = identity.manufacturer,
            brand = identity.brand,
            hardware = identity.hardware,
            board = identity.board,
            socModel = identity.socModel,
            glRenderer = identity.glRenderer
        )
    }

    /**
     * Verifies hardware encoder capability using Android [MediaCodecInfo.VideoCapabilities] and
     * [MediaCodecInfo.VideoCapabilities.PerformancePoint] (when advertised by the vendor HAL)
     * across hardware AVC/HEVC encoders.
     */
    private fun hasVerifiedHwEncoderPoint(width: Int, height: Int, fps: Int): Boolean {
        return try {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val targetPoint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, fps)
            } else {
                null
            }
            val rotatedPoint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaCodecInfo.VideoCapabilities.PerformancePoint(height, width, fps)
            } else {
                null
            }
            for (info in codecs) {
                if (!info.isEncoder) continue
                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    !info.name.startsWith("omx.google.", ignoreCase = true) &&
                        !info.name.startsWith("c2.android.", ignoreCase = true)
                }
                if (!isHw) continue
                for (mime in arrayOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                    if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                    val vCaps = try {
                        info.getCapabilitiesForType(mime).videoCapabilities
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val sizeOk = vCaps.isSizeSupported(width, height) || vCaps.isSizeSupported(height, width)
                    if (!sizeOk) continue
                    val points = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try { vCaps.supportedPerformancePoints } catch (_: Throwable) { null }
                    } else {
                        null
                    }
                    if (!points.isNullOrEmpty() && targetPoint != null && rotatedPoint != null) {
                        if (points.any { it.covers(targetPoint) || it.covers(rotatedPoint) }) return true
                    } else if (vCaps.areSizeAndRateSupported(width, height, fps.toDouble()) ||
                        vCaps.areSizeAndRateSupported(height, width, fps.toDouble())
                    ) {
                        return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun queryDisplayRefreshHz(): Float {
        return try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val hz = display?.mode?.refreshRate ?: display?.refreshRate ?: 60f
            if (hz.isFinite() && hz >= 45f) hz.coerceIn(50f, 240f) else 60f
        } catch (_: Throwable) {
            60f
        }
    }

    private fun queryHwDecoderMetrics(): HwDecoderMetrics {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            var bestAvcInstances = 1
            var bestAvcPps = 0L
            var avc4k = false
            var hevcSupported = false
            var bestHevcInstances = 0

            for (info in list) {
                if (info.isEncoder) continue
                val hw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    !info.name.startsWith("omx.google.", ignoreCase = true) &&
                        !info.name.startsWith("c2.android.", ignoreCase = true)
                }
                if (!hw) continue

                if (info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
                    val caps = try {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    } catch (_: Throwable) {
                        null
                    }
                    if (caps != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            val instances = caps.maxSupportedInstances
                            if (instances > bestAvcInstances) bestAvcInstances = instances
                        }
                        val vCaps = caps.videoCapabilities
                        if (vCaps != null) {
                            val probedPps = probeVideoCapabilitiesMaxPps(vCaps)
                            if (probedPps > bestAvcPps) bestAvcPps = probedPps
                            if (probedPps >= 240_000_000L || is4k30Supported(vCaps)) {
                                avc4k = true
                            }
                        }
                    }
                }

                if (info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) {
                    hevcSupported = true
                    val caps = try {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                    } catch (_: Throwable) {
                        null
                    }
                    if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val instances = caps.maxSupportedInstances
                        if (instances > bestHevcInstances) bestHevcInstances = instances
                    }
                }
            }
            HwDecoderMetrics(
                avcInstances = bestAvcInstances,
                avcMaxPps = bestAvcPps,
                avc4k = avc4k,
                hevcSupported = hevcSupported,
                hevcInstances = if (hevcSupported) bestHevcInstances.coerceAtLeast(1) else 0
            )
        } catch (_: Throwable) {
            HwDecoderMetrics(
                avcInstances = 1,
                avcMaxPps = 0L,
                avc4k = false,
                hevcSupported = true,
                hevcInstances = 1
            )
        }
    }

    private fun is4k30Supported(vCaps: MediaCodecInfo.VideoCapabilities): Boolean {
        return try {
            vCaps.areSizeAndRateSupported(3840, 2160, 30.0) ||
                vCaps.areSizeAndRateSupported(2160, 3840, 30.0)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Measures real sustained hardware decoder pixel throughput (pixels/sec) using Android 10+
     * [MediaCodecInfo.VideoCapabilities.PerformancePoint] (or rate-capability fallback).
     * Unlike [MediaCodecInfo.CodecCapabilities.maxSupportedInstances] (which entry-level MTK/Unisoc
     * HALs inflate to 16–32), PerformancePoints reflect real VPU silicon capacity.
     */
    private fun probeVideoCapabilitiesMaxPps(vCaps: MediaCodecInfo.VideoCapabilities): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val points = try {
                vCaps.supportedPerformancePoints
            } catch (_: Throwable) {
                null
            }
            if (!points.isNullOrEmpty()) {
                val ladder = arrayOf(
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(7680, 4320, 30) to 995_328_000L,
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(3840, 2160, 60) to 497_664_000L,
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(3840, 2160, 30) to 248_832_000L,
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(1920, 1080, 120) to 248_832_000L,
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(1920, 1080, 60) to 124_416_000L,
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(1920, 1080, 30) to 62_208_000L,
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(1280, 720, 60) to 55_296_000L,
                    MediaCodecInfo.VideoCapabilities.PerformancePoint(1280, 720, 30) to 27_648_000L
                )
                for ((probePoint, pps) in ladder) {
                    if (points.any { it.covers(probePoint) }) {
                        return pps
                    }
                }
            }
        }
        return try {
            when {
                vCaps.areSizeAndRateSupported(3840, 2160, 60.0) -> 497_664_000L
                vCaps.areSizeAndRateSupported(3840, 2160, 30.0) -> 248_832_000L
                vCaps.areSizeAndRateSupported(1920, 1080, 120.0) -> 248_832_000L
                vCaps.areSizeAndRateSupported(1920, 1080, 60.0) -> 124_416_000L
                vCaps.areSizeAndRateSupported(1920, 1080, 30.0) -> 62_208_000L
                vCaps.areSizeAndRateSupported(1280, 720, 60.0) -> 55_296_000L
                else -> 30_000_000L
            }
        } catch (_: Throwable) {
            0L
        }
    }
}
