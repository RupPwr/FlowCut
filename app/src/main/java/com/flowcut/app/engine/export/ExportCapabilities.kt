package com.flowcut.app.engine.export

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

class ExportCapabilities(
    private val encoders: List<MediaCodecInfo> = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
    } catch (_: Throwable) {
        emptyList()
    }
) {
    data class Choice(
        val codecName: String,
        val hardware: Boolean,
        val width: Int,
        val height: Int,
        val minBps: Int,
        val maxBps: Int,
        val supportsVbr: Boolean = true,
        val supportedProfile: Int = 0,
        val supportedLevel: Int = 0,
        val supportsCbr: Boolean = true,
        val isCanonicalCodec2: Boolean = false
    )

    data class EncoderCandidateInfo(
        val choice: Choice,
        val sizeSupported: Boolean,
        val sizeAndRateSupported: Boolean
    )

    companion object {
        private const val SOFTWARE_MAX_AVC_BPS = 45_000_000
        private const val SOFTWARE_MAX_HEVC_BPS = 35_000_000

        /**
         * Software encoding fallback is always permitted when hardware encoding is unavailable,
         * so no resolution/FPS preset (including 4K 60 FPS) is ever hard-blocked.
         */
        fun isHardwareRequired(spec: OutputSpec): Boolean = false

        /**
         * Advisory heuristic: >1080p area (2,073,600 px) or >30 FPS strongly prefers
         * hardware acceleration for speed, while still allowing software encoding fallback.
         */
        fun isHardwarePreferred(spec: OutputSpec): Boolean {
            val base = spec.size()
            val pixelArea = base.w.toLong() * base.h
            return pixelArea > 2_073_600L || spec.fps > 30
        }

        /**
         * Clamps requested bitrate into the encoder's supported bitrate bounds.
         */
        fun clampBitrate(bps: Int, minBps: Int, maxBps: Int): Int {
            val lower = minOf(minBps, maxBps).coerceAtLeast(1)
            val upper = maxOf(minBps, maxBps).coerceAtLeast(lower)
            return bps.coerceIn(lower, upper)
        }

        /**
         * Computes a safe, memory-efficient target bitrate for the chosen encoder.
         * Software encoders use a conservative upper cap so 4K60 encodes stay crisp
         * without exhausting RAM or triggering codec configure failures.
         */
        fun effectiveBitrateBps(spec: OutputSpec, c: Choice, requestedBps: Int): Int {
            val target = if (c.hardware) {
                requestedBps
            } else {
                val swCap = if (spec.codec == OutCodec.HEVC) SOFTWARE_MAX_HEVC_BPS else SOFTWARE_MAX_AVC_BPS
                minOf(requestedBps, swCap)
            }
            return clampBitrate(target, c.minBps, c.maxBps)
        }

        /**
         * Pure-Kotlin tiered encoder ranking:
         * 0. Hardware + size & rate supported (ideal real-time HW)
         * 1. Hardware + size supported (offline frame-by-frame HW)
         * 2. Software + size & rate supported (when allowSoftware = true)
         * 3. Software + size supported (offline SW)
         * 4. Software best-effort (when allowSoftware = true, even if conservative
         *    VideoCapabilities under-reports 4K60 offline encoding)
         *
         * Within the same tier, canonical Codec2 (c2.*, non-alias) encoders are preferred
         * over legacy OMX.* wrappers on Android 11+.
         */
        fun rankCandidates(
            candidates: List<EncoderCandidateInfo>,
            allowSoftware: Boolean
        ): List<Choice> {
            val tiered = mutableListOf<Pair<Int, Choice>>()
            for (item in candidates) {
                val hw = item.choice.hardware
                if (!hw && !allowSoftware) continue
                val tier = when {
                    hw && item.sizeSupported && item.sizeAndRateSupported -> 0
                    hw && item.sizeSupported -> 1
                    !hw && item.sizeSupported && item.sizeAndRateSupported -> 2
                    !hw && item.sizeSupported -> 3
                    !hw -> 4
                    else -> continue // Never violate hardware silicon max-dimension limits
                }
                tiered.add(tier to item.choice)
            }
            return tiered
                .sortedWith(
                    compareBy<Pair<Int, Choice>> { it.first }
                        .thenBy { if (it.second.isCanonicalCodec2) 0 else 1 }
                )
                .map { it.second }
        }

        fun buildVideoFormat(spec: OutputSpec, c: Choice, bps: Int): MediaFormat {
            val mime = if (spec.codec == OutCodec.AVC) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
            val safeBps = effectiveBitrateBps(spec, c, bps)
            return MediaFormat.createVideoFormat(mime, c.width, c.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, safeBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 1) // Offline non-realtime scheduling
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                if (c.supportsVbr) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                } else if (c.supportsCbr) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                // Only pin profile/level on hardware encoders; let software encoders auto-select
                // a compatible profile/level for high resolutions like 4K 60 FPS.
                if (c.hardware && c.supportedProfile > 0 && c.supportedLevel > 0) {
                    setInteger(MediaFormat.KEY_PROFILE, c.supportedProfile)
                    setInteger(MediaFormat.KEY_LEVEL, c.supportedLevel)
                }
            }
        }

        /**
         * Middle-tier Android 11+ compatible format: keeps BT.709 color tags, zero B-frames, and
         * offline priority, while omitting explicit profile/level and bitrate mode so picky vendor
         * encoders (Qualcomm/MediaTek/Exynos/Unisoc) can auto-negotiate cleanly.
         */
        fun buildCompatibleVideoFormat(spec: OutputSpec, c: Choice, bps: Int): MediaFormat {
            val mime = if (spec.codec == OutCodec.AVC) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
            val safeBps = effectiveBitrateBps(spec, c, bps)
            return MediaFormat.createVideoFormat(mime, c.width, c.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, safeBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 1)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
        }

        fun buildMinimalVideoFormat(spec: OutputSpec, c: Choice, bps: Int): MediaFormat {
            val mime = if (spec.codec == OutCodec.AVC) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
            val safeBps = effectiveBitrateBps(spec, c, bps)
            return MediaFormat.createVideoFormat(mime, c.width, c.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, safeBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
        }

        /**
         * Conservative low-memory format fallback: strictly keeps the exact user-selected
         * width, height, and FPS while reducing bitrate pressure and keyframe frequency for
         * constrained hardware/software encoders.
         */
        fun buildLowMemoryVideoFormat(spec: OutputSpec, c: Choice, bps: Int): MediaFormat {
            val mime = if (spec.codec == OutCodec.AVC) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
            val baseSafe = effectiveBitrateBps(spec, c, bps)
            val reducedBps = clampBitrate(((baseSafe.toLong() * 2L) / 3L).toInt(), c.minBps, c.maxBps)
            return MediaFormat.createVideoFormat(mime, c.width, c.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, reducedBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
        }

        /**
         * Builds ordered AAC-LC audio encoder formats (48 kHz stereo) with a stripped 128 kbps
         * fallback so Android 11+ OEM audio encoders never fail export initialization.
         */
        fun buildAudioFormats(preferredBitrateBps: Int = 192_000): List<MediaFormat> {
            val targetBps = preferredBitrateBps.coerceIn(96_000, 256_000)
            val primary = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, targetBps)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val fallback = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, minOf(targetBps, 128_000))
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            return listOf(primary, fallback)
        }
    }

    fun find(spec: OutputSpec, allowSoftware: Boolean = true): Choice? =
        findAll(spec, allowSoftware).firstOrNull()

    /**
     * Returns true if at least one hardware encoder can handle [spec] (in either AVC or HEVC).
     * Used purely for informational hints in UI without ever blocking export.
     */
    fun hasHardwareEncoder(spec: OutputSpec): Boolean {
        val primary = find(spec, allowSoftware = false)
        if (primary != null && primary.hardware) return true
        val altCodec = if (spec.codec == OutCodec.AVC) OutCodec.HEVC else OutCodec.AVC
        val alternate = find(spec.copy(codec = altCodec), allowSoftware = false)
        return alternate != null && alternate.hardware
    }

    /**
     * Returns all viable encoders for [spec] in priority order (Hardware first, then Software).
     */
    fun findAll(spec: OutputSpec, allowSoftware: Boolean = true): List<Choice> {
        val mime = if (spec.codec == OutCodec.AVC) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
        val preferHighAvcProfile = spec.codec == OutCodec.AVC && (spec.shortSide >= 1440 || spec.fps > 30)
        val primaryProfile = when {
            spec.codec == OutCodec.HEVC -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            preferHighAvcProfile -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            else -> MediaCodecInfo.CodecProfileLevel.AVCProfileMain
        }
        val fallbackProfile = if (spec.codec == OutCodec.AVC) {
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain
        } else {
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        }

        val candidates = mutableListOf<EncoderCandidateInfo>()

        for (info in encoders) {
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val hw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !info.name.startsWith("omx.google.", ignoreCase = true) &&
                        !info.name.startsWith("c2.android.", ignoreCase = true)
            }
            if (!hw && !allowSoftware) continue

            val isCanonicalCodec2 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                !info.isAlias && info.name.startsWith("c2.", ignoreCase = true)
            } else {
                info.name.startsWith("c2.", ignoreCase = true)
            }

            val caps = try {
                info.getCapabilitiesForType(mime)
            } catch (_: Throwable) {
                null
            } ?: continue

            val colorFormats = caps.colorFormats
            if (colorFormats != null && colorFormats.isNotEmpty() &&
                !colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            ) {
                continue
            }

            val vc = caps.videoCapabilities ?: continue
            val alignW = vc.widthAlignment.coerceAtLeast(2)
            val alignH = vc.heightAlignment.coerceAtLeast(2)
            val size = spec.size(alignW, alignH)

            val sizeSupported = try {
                vc.isSizeSupported(size.w, size.h)
            } catch (_: Throwable) {
                false
            }
            val sizeAndRateSupported = if (sizeSupported) {
                try {
                    vc.areSizeAndRateSupported(size.w, size.h, spec.fps.toDouble())
                } catch (_: Throwable) {
                    false
                }
            } else {
                false
            }

            val range = vc.bitrateRange
            val minBps = range?.lower ?: 200_000
            val maxBps = range?.upper ?: Int.MAX_VALUE
            val supportsVbr = try {
                caps.encoderCapabilities?.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                ) ?: true
            } catch (_: Throwable) {
                false
            }
            val supportsCbr = try {
                caps.encoderCapabilities?.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                ) ?: true
            } catch (_: Throwable) {
                true
            }
            var matchedProfile = 0
            var maxLevelForProfile = 0
            var fallbackMatchedProfile = 0
            var fallbackMaxLevel = 0
            try {
                for (pl in caps.profileLevels.orEmpty()) {
                    if (pl.profile == primaryProfile && pl.level > maxLevelForProfile) {
                        matchedProfile = pl.profile
                        maxLevelForProfile = pl.level
                    } else if (pl.profile == fallbackProfile && pl.level > fallbackMaxLevel) {
                        fallbackMatchedProfile = pl.profile
                        fallbackMaxLevel = pl.level
                    }
                }
            } catch (_: Throwable) {}
            if (matchedProfile == 0 && fallbackMatchedProfile != 0) {
                matchedProfile = fallbackMatchedProfile
                maxLevelForProfile = fallbackMaxLevel
            }

            val choice = Choice(
                codecName = info.name,
                hardware = hw,
                width = size.w,
                height = size.h,
                minBps = minBps,
                maxBps = maxBps,
                supportsVbr = supportsVbr,
                supportedProfile = matchedProfile,
                supportedLevel = maxLevelForProfile,
                supportsCbr = supportsCbr,
                isCanonicalCodec2 = isCanonicalCodec2
            )
            candidates.add(
                EncoderCandidateInfo(
                    choice = choice,
                    sizeSupported = sizeSupported,
                    sizeAndRateSupported = sizeAndRateSupported
                )
            )
        }
        return rankCandidates(candidates, allowSoftware)
    }

    fun dumpSupportedSummary(): String {
        val sb = StringBuilder("=== Export Encoder Capabilities ===\n")
        for (info in encoders) {
            val hw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !info.name.startsWith("omx.google.", ignoreCase = true) &&
                        !info.name.startsWith("c2.android.", ignoreCase = true)
            }
            sb.append("Codec: ${info.name} (hardware=$hw)\n")
            for (type in info.supportedTypes) {
                if (type.contains("video", ignoreCase = true)) {
                    val vc = try { info.getCapabilitiesForType(type).videoCapabilities } catch (_: Throwable) { null }
                    if (vc != null) {
                        sb.append("  - $type: align=[${vc.widthAlignment}x${vc.heightAlignment}], " +
                                "widths=${vc.supportedWidths}, heights=${vc.supportedHeights}, " +
                                "frameRates=${vc.supportedFrameRates}, bitrates=${vc.bitrateRange}\n")
                    } else {
                        sb.append("  - $type\n")
                    }
                }
            }
        }
        return sb.toString()
    }
}
