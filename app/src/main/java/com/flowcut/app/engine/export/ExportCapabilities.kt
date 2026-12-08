package com.flowcut.app.engine.export

import android.media.AudioFormat
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.flowcut.app.engine.perf.DeviceCapabilityStore

class ExportCapabilities(
    private val encoders: List<MediaCodecInfo> = discoverEncoders()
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
        val isCanonicalCodec2: Boolean = false,
        val encodeRotationDegrees: Int = 0,
        val displayWidth: Int = width,
        val displayHeight: Int = height
    )

    data class EncoderCandidateInfo(
        val choice: Choice,
        val sizeSupported: Boolean,
        val sizeAndRateSupported: Boolean
    )

    data class OrientationSupportResult(
        val encodeWidth: Int,
        val encodeHeight: Int,
        val displayWidth: Int,
        val displayHeight: Int,
        val encodeRotationDegrees: Int,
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

        private fun discoverEncoders(): List<MediaCodecInfo> {
            val seen = LinkedHashSet<String>()
            val out = mutableListOf<MediaCodecInfo>()
            fun addFrom(kind: Int) {
                try {
                    for (info in MediaCodecList(kind).codecInfos) {
                        if (info.isEncoder && seen.add(info.name)) {
                            out.add(info)
                        }
                    }
                } catch (_: Throwable) {}
            }
            addFrom(MediaCodecList.REGULAR_CODECS)
            addFrom(MediaCodecList.ALL_CODECS)
            return out
        }

        private fun floorAlign(value: Int, align: Int): Int {
            val safeAlign = align.coerceAtLeast(2)
            return ((value / safeAlign) * safeAlign).coerceAtLeast(safeAlign)
        }

        /**
         * Pure-Kotlin orientation & alignment evaluator for hardware and software encoders.
         *
         * Handles two real-world OEM quirks that otherwise break 4K 60 FPS export on devices
         * like Xiaomi / MediaTek:
         * 1. Portrait 4K (`2160x3840`): many hardware encoders declare `maxWidth=3840, maxHeight=2160`
         *    (landscape-only silicon). When direct `(2160, 3840)` is rejected, we test landscape
         *    `(3840, 2160)` and return `encodeRotationDegrees = 90` (paired with `muxer.setOrientationHint(90)`).
         * 2. Coarse CTU alignment (`heightAlignment = 32` or `64`): half-up rounding turns `2160` into
         *    `2176`, which exceeds a `2160` upper height cap. We test exact 16-aligned dimensions first,
         *    then strict aligned, then floor-aligned (within 16px).
         */
        fun evaluateOrientationSupport(
            spec: OutputSpec,
            alignW: Int,
            alignH: Int,
            isSizeSupported: (Int, Int) -> Boolean,
            areSizeAndRateSupported: (Int, Int, Double) -> Boolean
        ): OrientationSupportResult {
            val safeAlignW = alignW.coerceAtLeast(2)
            val safeAlignH = alignH.coerceAtLeast(2)
            val base16 = spec.size(minOf(safeAlignW, 16), minOf(safeAlignH, 16))
            val strictAligned = spec.size(safeAlignW, safeAlignH)
            val floorDirect = OutSize(
                floorAlign(base16.w, safeAlignW),
                floorAlign(base16.h, safeAlignH)
            )
            val directVariants = linkedSetOf(base16, strictAligned, floorDirect)

            var bestDirect: OrientationSupportResult? = null
            for (cand in directVariants) {
                val okSize = try { isSizeSupported(cand.w, cand.h) } catch (_: Throwable) { false }
                if (!okSize) continue
                val okRate = try { areSizeAndRateSupported(cand.w, cand.h, spec.fps.toDouble()) } catch (_: Throwable) { false }
                val res = OrientationSupportResult(
                    encodeWidth = cand.w,
                    encodeHeight = cand.h,
                    displayWidth = cand.w,
                    displayHeight = cand.h,
                    encodeRotationDegrees = 0,
                    sizeSupported = true,
                    sizeAndRateSupported = okRate
                )
                if (okRate) return res
                if (bestDirect == null) bestDirect = res
            }

            // If direct orientation is portrait (height > width) and either unsupported OR only
            // rate-limited while landscape supports full rate, evaluate landscape-rotated encoding.
            if (base16.h > base16.w) {
                val swappedSpec = spec.copy(aspect = Aspect(spec.aspect.h, spec.aspect.w))
                val rot16 = swappedSpec.size(minOf(safeAlignW, 16), minOf(safeAlignH, 16))
                val rotStrict = swappedSpec.size(safeAlignW, safeAlignH)
                val rotFloor = OutSize(
                    floorAlign(rot16.w, safeAlignW),
                    floorAlign(rot16.h, safeAlignH)
                )
                val rotatedVariants = linkedSetOf(rot16, rotStrict, rotFloor)

                var bestRotated: OrientationSupportResult? = null
                for (cand in rotatedVariants) {
                    val okSize = try { isSizeSupported(cand.w, cand.h) } catch (_: Throwable) { false }
                    if (!okSize) continue
                    val okRate = try { areSizeAndRateSupported(cand.w, cand.h, spec.fps.toDouble()) } catch (_: Throwable) { false }
                    val res = OrientationSupportResult(
                        encodeWidth = cand.w,
                        encodeHeight = cand.h,
                        displayWidth = cand.h,
                        displayHeight = cand.w,
                        encodeRotationDegrees = 90,
                        sizeSupported = true,
                        sizeAndRateSupported = okRate
                    )
                    if (okRate) {
                        // Prefer full-rate rotated hardware over rate-limited direct orientation
                        return res
                    }
                    if (bestRotated == null) bestRotated = res
                }
                if (bestDirect != null) return bestDirect
                if (bestRotated != null) return bestRotated
            } else if (bestDirect != null) {
                return bestDirect
            }

            return OrientationSupportResult(
                encodeWidth = strictAligned.w,
                encodeHeight = strictAligned.h,
                displayWidth = strictAligned.w,
                displayHeight = strictAligned.h,
                encodeRotationDegrees = 0,
                sizeSupported = false,
                sizeAndRateSupported = false
            )
        }

        /**
         * Pure-Kotlin preferred codec selector for high-resolution/high-FPS exports.
         * Keeps AVC first when AVC hardware matches or exceeds HEVC hardware, but automatically
         * prefers HEVC first for 4K 50/60 FPS when HEVC hardware natively supports 4K60 while
         * AVC hardware does not (matching CapCut behavior on MediaTek/mid-range SoCs).
         */
        fun choosePreferredCodec(
            shortSide: Int,
            fps: Int,
            avcHwCandidates: List<EncoderCandidateInfo>,
            hevcHwCandidates: List<EncoderCandidateInfo>
        ): OutCodec {
            val avcHasRateHw = avcHwCandidates.any { it.choice.hardware && it.sizeSupported && it.sizeAndRateSupported }
            val hevcHasRateHw = hevcHwCandidates.any { it.choice.hardware && it.sizeSupported && it.sizeAndRateSupported }
            val avcHasAnyHw = avcHwCandidates.any { it.choice.hardware && it.sizeSupported }
            val hevcHasAnyHw = hevcHwCandidates.any { it.choice.hardware && it.sizeSupported }

            if (shortSide >= 2160 && fps >= 50) {
                if (hevcHasRateHw && !avcHasRateHw) return OutCodec.HEVC
                if (hevcHasAnyHw && !avcHasAnyHw) return OutCodec.HEVC
            } else if (!avcHasAnyHw && hevcHasAnyHw) {
                return OutCodec.HEVC
            }
            return OutCodec.AVC
        }

        /**
         * Pure-Kotlin tiered encoder ranking:
         * 0. Hardware + size & rate supported (ideal real-time HW, direct or landscape-rotated)
         * 1. Hardware + size supported (offline frame-by-frame HW, direct or landscape-rotated)
         * 2. Software + size & rate supported (when allowSoftware = true)
         * 3. Software + size supported (offline SW)
         * 4. Software best-effort (when allowSoftware = true, even if conservative
         *    VideoCapabilities under-reports 4K60 offline encoding)
         *
         * Within the same tier, canonical Codec2 (c2.*, non-alias) and unrotated encoders are
         * preferred, while hardware rotated encoders always outrank software encoders.
         */
        fun rankCandidates(
            candidates: List<EncoderCandidateInfo>,
            allowSoftware: Boolean,
            softwareOnly: Boolean = false,
            excludedCodecNames: Set<String> = emptySet()
        ): List<Choice> {
            val tiered = mutableListOf<Pair<Int, Choice>>()
            for (item in candidates) {
                if (item.choice.codecName in excludedCodecNames) continue
                val hw = item.choice.hardware
                if (softwareOnly && hw) continue
                if (!hw && !allowSoftware && !softwareOnly) continue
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
                        .thenBy { if (it.second.encodeRotationDegrees == 0) 0 else 1 }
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
         * Builds ordered AAC-LC audio encoder formats (48 kHz stereo) with stripped and explicit
         * channel-mask fallbacks so Android 11-16 OEM/Codec2 audio encoders never fail initialization.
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
            val explicitChannelMask = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, minOf(targetBps, 128_000))
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_CHANNEL_MASK, AudioFormat.CHANNEL_IN_STEREO)
            }
            return listOf(primary, fallback, explicitChannelMask)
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
     * Selects the best starting codec (AVC vs HEVC) for the requested export spec based on
     * actual device hardware capabilities (e.g. preferring HW HEVC for 4K 60 FPS on SoCs
     * where AVC HW is capped at 4K 30 FPS).
     */
    fun selectPreferredCodec(
        aspect: Aspect,
        shortSide: Int,
        fps: Int,
        quality: Quality
    ): OutCodec {
        val avcSpec = OutputSpec(aspect, shortSide, fps, quality, OutCodec.AVC)
        val hevcSpec = OutputSpec(aspect, shortSide, fps, quality, OutCodec.HEVC)
        val avcHw = collectCandidates(avcSpec, allowSoftware = false)
        val hevcHw = collectCandidates(hevcSpec, allowSoftware = false)
        return choosePreferredCodec(shortSide, fps, avcHw, hevcHw)
    }

    /**
     * Returns all viable encoders for [spec] in priority order (Hardware first, then Software).
     * When [softwareOnly] is true, hardware encoders are excluded so fallback passes genuinely
     * use software encoders instead of repeating a broken hardware encoder.
     */
    fun findAll(
        spec: OutputSpec,
        allowSoftware: Boolean = true,
        softwareOnly: Boolean = false,
        excludedCodecNames: Set<String> = emptySet()
    ): List<Choice> = rankCandidates(
        candidates = collectCandidates(spec, allowSoftware = allowSoftware || softwareOnly),
        allowSoftware = allowSoftware || softwareOnly,
        softwareOnly = softwareOnly,
        excludedCodecNames = excludedCodecNames
    )

    /**
     * Returns non-secure AAC audio encoder names in priority order, always appending the canonical
     * AOSP Codec2 AAC software encoder (`c2.android.aac.encoder`) as a guaranteed fallback.
     */
    fun discoverAacEncoderNames(): List<String> {
        val names = LinkedHashSet<String>()
        for (info in encoders) {
            if (Android16ExportCompat.isSecureOrUnsupportedEncoderName(info.name)) continue
            if (info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) }) {
                names.add(info.name)
            }
        }
        names.add("c2.android.aac.encoder")
        return names.toList()
    }

    internal fun inspectCandidates(spec: OutputSpec, allowSoftware: Boolean): List<EncoderCandidateInfo> =
        collectCandidates(spec, allowSoftware)

    private fun collectCandidates(spec: OutputSpec, allowSoftware: Boolean): List<EncoderCandidateInfo> {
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
            if (Android16ExportCompat.isSecureOrUnsupportedEncoderName(info.name)) continue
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
            val forceMb16 = DeviceCapabilityStore.currentQuirks().requireMacroblock16Alignment
            val minAlign = if (forceMb16) 16 else 2
            val alignW = vc.widthAlignment.coerceAtLeast(minAlign)
            val alignH = vc.heightAlignment.coerceAtLeast(minAlign)
            val orient = evaluateOrientationSupport(
                spec = spec,
                alignW = alignW,
                alignH = alignH,
                isSizeSupported = { w, h -> vc.isSizeSupported(w, h) },
                areSizeAndRateSupported = { w, h, fps -> vc.areSizeAndRateSupported(w, h, fps) }
            )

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
                width = orient.encodeWidth,
                height = orient.encodeHeight,
                minBps = minBps,
                maxBps = maxBps,
                supportsVbr = supportsVbr,
                supportedProfile = matchedProfile,
                supportedLevel = maxLevelForProfile,
                supportsCbr = supportsCbr,
                isCanonicalCodec2 = isCanonicalCodec2,
                encodeRotationDegrees = orient.encodeRotationDegrees,
                displayWidth = orient.displayWidth,
                displayHeight = orient.displayHeight
            )
            candidates.add(
                EncoderCandidateInfo(
                    choice = choice,
                    sizeSupported = orient.sizeSupported,
                    sizeAndRateSupported = orient.sizeAndRateSupported
                )
            )
        }
        return candidates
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
