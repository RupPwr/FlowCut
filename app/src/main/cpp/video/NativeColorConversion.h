#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

extern "C" {
#include <libavutil/frame.h>
#include <libavutil/pixdesc.h>
#include <libavutil/pixfmt.h>
#include <libswscale/swscale.h>
}

namespace flowcut::color_conv {

struct NormalizedSourceFormat {
    AVPixelFormat pixelFormat = AV_PIX_FMT_NONE;
    bool isFullRange = false;
    bool isHighBitDepth = false;
};

/**
 * Normalizes deprecated full-range `AV_PIX_FMT_YUVJ*` formats into their canonical planar YUV
 * counterparts while preserving full-range (JPEG) signaling for `sws_setColorspaceDetails`.
 */
inline NormalizedSourceFormat normalizeSourceFormat(
    AVPixelFormat rawFmt,
    AVColorRange colorRange
) noexcept {
    NormalizedSourceFormat out;
    out.pixelFormat = rawFmt;
    out.isFullRange = (colorRange == AVCOL_RANGE_JPEG);

    switch (rawFmt) {
        case AV_PIX_FMT_YUVJ420P:
            out.pixelFormat = AV_PIX_FMT_YUV420P;
            out.isFullRange = true;
            break;
        case AV_PIX_FMT_YUVJ422P:
            out.pixelFormat = AV_PIX_FMT_YUV422P;
            out.isFullRange = true;
            break;
        case AV_PIX_FMT_YUVJ444P:
            out.pixelFormat = AV_PIX_FMT_YUV444P;
            out.isFullRange = true;
            break;
        case AV_PIX_FMT_YUVJ440P:
            out.pixelFormat = AV_PIX_FMT_YUV440P;
            out.isFullRange = true;
            break;
        default:
            break;
    }

    if (const AVPixFmtDescriptor* desc = av_pix_fmt_desc_get(out.pixelFormat)) {
        if (desc->nb_components > 0 && desc->comp[0].depth > 8) {
            out.isHighBitDepth = true;
        }
    }
    return out;
}

inline int resolveSwsColorspace(AVColorSpace cs, int32_t width, int32_t height, bool isHdrHint) noexcept {
    switch (cs) {
        case AVCOL_SPC_BT2020_NCL:
        case AVCOL_SPC_BT2020_CL:
            return SWS_CS_BT2020;
        case AVCOL_SPC_BT709:
            return SWS_CS_ITU709;
        case AVCOL_SPC_BT470BG:
        case AVCOL_SPC_SMPTE170M:
            return SWS_CS_ITU601;
        case AVCOL_SPC_SMPTE240M:
            return SWS_CS_SMPTE240M;
        case AVCOL_SPC_FCC:
            return SWS_CS_FCC;
        default:
            if (isHdrHint) return SWS_CS_BT2020;
            return (width >= 1280 || height >= 720) ? SWS_CS_ITU709 : SWS_CS_ITU601;
    }
}

inline bool isHdrTransfer(AVColorTransferCharacteristic trc) noexcept {
    return trc == AVCOL_TRC_SMPTE2084 || trc == AVCOL_TRC_ARIB_STD_B67;
}

/**
 * Creates an `SwsContext` converting arbitrary 8-bit or 10/12-bit YUV (including `YUV420P10LE`,
 * `P010LE`, `YUVJ420P`, BT.2020, BT.709, BT.601, limited/full range) cleanly into `AV_PIX_FMT_RGBA`
 * with explicit `sws_setColorspaceDetails` matrices so 10-bit/HDR frames never render green or black.
 */
inline SwsContext* createRgbaSwsContext(
    int32_t srcW,
    int32_t srcH,
    AVPixelFormat rawSrcFmt,
    int32_t dstW,
    int32_t dstH,
    AVColorSpace colorSpace,
    AVColorRange colorRange,
    AVColorTransferCharacteristic colorTrc
) noexcept {
    if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0 || rawSrcFmt == AV_PIX_FMT_NONE) {
        return nullptr;
    }

    const NormalizedSourceFormat norm = normalizeSourceFormat(rawSrcFmt, colorRange);
    const int flags = norm.isHighBitDepth
        ? (SWS_BILINEAR | SWS_ACCURATE_RND | SWS_FULL_CHR_H_INT)
        : SWS_BILINEAR;

    SwsContext* ctx = sws_getContext(
        srcW, srcH, norm.pixelFormat,
        dstW, dstH, AV_PIX_FMT_RGBA,
        flags, nullptr, nullptr, nullptr
    );
    if (ctx == nullptr) {
        return nullptr;
    }

    const int swsCs = resolveSwsColorspace(colorSpace, srcW, srcH, isHdrTransfer(colorTrc));
    const int* srcCoeffs = sws_getCoefficients(swsCs);
    const int* dstCoeffs = sws_getCoefficients(SWS_CS_ITU709);
    const int srcRange = norm.isFullRange ? 1 : 0;
    const int dstRange = 1; // Full-range [0..255] RGBA8888

    sws_setColorspaceDetails(
        ctx,
        srcCoeffs, srcRange,
        dstCoeffs, dstRange,
        0,         // brightness
        1 << 16,   // contrast (1.0)
        1 << 16    // saturation (1.0)
    );
    return ctx;
}

inline uint8_t linearToSrgbByte(double linear) noexcept {
    const double clamped = std::clamp(linear, 0.0, 1.0);
    const double srgb = (clamped <= 0.0031308)
        ? (12.92 * clamped)
        : (1.055 * std::pow(clamped, 1.0 / 2.4) - 0.055);
    return static_cast<uint8_t>(std::clamp(std::lround(srgb * 255.0), 0L, 255L));
}

inline const std::array<uint8_t, 256>& pqToSdrLut() noexcept {
    static const std::array<uint8_t, 256> kLut = []() {
        // SMPTE ST 2084 (PQ) EOTF -> 203-nit SDR reference -> Reinhard tone-map -> sRGB OETF
        constexpr double m1 = 2610.0 / 16384.0;
        constexpr double m2 = (2523.0 / 4096.0) * 128.0;
        constexpr double c1 = 3424.0 / 4096.0;
        constexpr double c2 = (2413.0 / 4096.0) * 32.0;
        constexpr double c3 = (2392.0 / 4096.0) * 32.0;

        std::array<uint8_t, 256> lut{};
        for (int i = 0; i < 256; ++i) {
            const double v = static_cast<double>(i) / 255.0;
            const double vp = std::pow(v, 1.0 / m2);
            const double num = std::max(0.0, vp - c1);
            const double den = std::max(1e-9, c2 - c3 * vp);
            const double nits = 10000.0 * std::pow(num / den, 1.0 / m1);
            // Reference SDR diffuse white at 203 nits with smooth highlight roll-off
            const double scaled = nits / 203.0;
            const double mapped = scaled / (1.0 + scaled);
            lut[static_cast<size_t>(i)] = linearToSrgbByte(mapped);
        }
        return lut;
    }();
    return kLut;
}

inline const std::array<uint8_t, 256>& hlgToSdrLut() noexcept {
    static const std::array<uint8_t, 256> kLut = []() {
        // ARIB STD-B67 (HLG) inverse OETF -> smooth Reinhard roll-off -> sRGB OETF
        constexpr double a = 0.17883277;
        constexpr double b = 1.0 - 4.0 * a;
        const double c = 0.5 - a * std::log(4.0 * a);

        std::array<uint8_t, 256> lut{};
        for (int i = 0; i < 256; ++i) {
            const double e = static_cast<double>(i) / 255.0;
            double scene = 0.0;
            if (e <= 0.5) {
                scene = (e * e) / 3.0;
            } else {
                scene = (std::exp((e - c) / a) + b) / 12.0;
            }
            // Apply HLG system gamma (~1.2) and mild highlight compression for vibrant SDR
            const double display = std::pow(std::max(0.0, scene), 1.2) * 1.85;
            const double mapped = display / (1.0 + display * 0.85);
            lut[static_cast<size_t>(i)] = linearToSrgbByte(mapped);
        }
        return lut;
    }();
    return kLut;
}

/**
 * Applies fast, zero-allocation 256-entry LUT HDR->SDR tone-mapping in-place on an RGBA8888
 * frame when [colorTrc] is PQ (`AVCOL_TRC_SMPTE2084`) or HLG (`AVCOL_TRC_ARIB_STD_B67`).
 * Preserves alpha channel strictly (`255`). No-op for SDR transfers.
 */
inline void applyHdrToneMapInPlace(
    uint8_t* rgba,
    int32_t strideBytes,
    int32_t width,
    int32_t height,
    AVColorTransferCharacteristic colorTrc
) noexcept {
    if (rgba == nullptr || strideBytes <= 0 || width <= 0 || height <= 0) return;
    if (!isHdrTransfer(colorTrc)) return;

    const auto& lut = (colorTrc == AVCOL_TRC_SMPTE2084) ? pqToSdrLut() : hlgToSdrLut();
    for (int32_t y = 0; y < height; ++y) {
        uint8_t* row = rgba + static_cast<size_t>(y) * static_cast<size_t>(strideBytes);
        for (int32_t x = 0; x < width; ++x) {
            uint8_t* px = row + static_cast<size_t>(x) * 4u;
            px[0] = lut[px[0]];
            px[1] = lut[px[1]];
            px[2] = lut[px[2]];
            px[3] = 255u;
        }
    }
}

} // namespace flowcut::color_conv
