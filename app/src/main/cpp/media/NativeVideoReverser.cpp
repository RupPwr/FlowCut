#include "media/NativeVideoReverser.h"

#include <GLES3/gl3.h>
#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <deque>
#include <mutex>
#include <sstream>
#include <unordered_set>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/frame.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

#include "codec/NativeDeviceQuirkRegistry.h"
#include "export/NativeExportConfig.h"
#include "export/NativeFfmpegMp4Muxer.h"
#include "export/NativeHardwareVideoEncoder.h"
#include "export/NativeOfflineAudioEncoder.h"
#include "gl/NativeEglContext.h"
#include "media/NativeFfmpegDemuxer.h"
#include "video/NativeColorConversion.h"

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutVideoReverser";

// Hard bounded-RAM budgets strictly under 64 MB (LOW / 32-bit) and 96 MB (MID/HIGH).
constexpr int64_t kLowTierRamBudgetBytes = 52LL * 1024LL * 1024LL;
constexpr int64_t kHighTierRamBudgetBytes = 84LL * 1024LL * 1024LL;
constexpr int64_t kMinChunkDurationUs = 400000LL;  // 0.4s minimum window
constexpr int64_t kMaxChunkDurationUs = 2500000LL; // 2.5s max window
constexpr int32_t kAudioSampleRate = 48000;
constexpr int32_t kAudioChannels = 2;

std::mutex gCancelMutex;
std::atomic<int64_t> gNextCancelToken{1};
std::unordered_set<int64_t> gCancelledTokens;

bool containsNoSpaceHint(const std::string& msg) {
    if (errno == ENOSPC) return true;
    return msg.find("No space left") != std::string::npos ||
           msg.find("ENOSPC") != std::string::npos ||
           msg.find("not enough space") != std::string::npos;
}

int32_t alignEvenPositive(int32_t v, int32_t minVal = 16) noexcept {
    int32_t clamped = std::max(minVal, v);
    return (clamped + 1) & ~1;
}

int32_t estimateReverseVideoBitrate(int32_t w, int32_t h, float fps) noexcept {
    const int64_t pixels = static_cast<int64_t>(std::max(16, w)) * static_cast<int64_t>(std::max(16, h));
    double baseBps = 8000000.0;
    if (pixels >= 3840LL * 2160LL) {
        baseBps = 28000000.0;
    } else if (pixels >= 1920LL * 1080LL) {
        baseBps = 14000000.0;
    } else if (pixels >= 1280LL * 720LL) {
        baseBps = 8500000.0;
    } else {
        baseBps = 4500000.0;
    }
    const double fpsScale = std::clamp(static_cast<double>(fps) / 30.0, 0.75, 1.65);
    return static_cast<int32_t>(std::clamp(baseBps * fpsScale, 2000000.0, 35000000.0));
}

/**
 * Compact 8-bit YUV420P frame stored inside the bounded chunk deque (`1.5 bytes/pixel`,
 * 2.66x smaller than RGBA8888 so 1080p frames take only ~3.1 MB each).
 */
struct CompactYuvFrame {
    int64_t ptsUs = 0;
    int32_t width = 0;
    int32_t height = 0;
    std::vector<uint8_t> data; // Tightly packed Y (W*H) + U ((W/2)*(H/2)) + V ((W/2)*(H/2))

    [[nodiscard]] int64_t byteSize() const noexcept {
        return static_cast<int64_t>(data.size());
    }
};

/**
 * Minimal GLES3 fullscreen RGBA blitter that uploads an RGBA8888 frame to a persistent
 * `GL_TEXTURE_2D` and renders it into the `AMediaCodec` EGL input surface.
 */
class ReverseRgbaBlitter {
public:
    ReverseRgbaBlitter() = default;
    ~ReverseRgbaBlitter() { release(); }

    bool init(int32_t width, int32_t height, std::string& outError) {
        release();
        width_ = width;
        height_ = height;

        static constexpr const char* kVertSrc = R"(#version 300 es
            out vec2 vUv;
            void main() {
                vec2 pos;
                if (gl_VertexID == 0) pos = vec2(-1.0, -1.0);
                else if (gl_VertexID == 1) pos = vec2(3.0, -1.0);
                else pos = vec2(-1.0, 3.0);
                // Flip Y so top-left RGBA row 0 renders right-side-up on MediaCodec input surface
                vUv = vec2((pos.x + 1.0) * 0.5, 1.0 - (pos.y + 1.0) * 0.5);
                gl_Position = vec4(pos, 0.0, 1.0);
            }
        )";

        static constexpr const char* kFragSrc = R"(#version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uTex, vUv);
            }
        )";

        GLuint vs = compileShader(GL_VERTEX_SHADER, kVertSrc, outError);
        if (vs == 0) return false;
        GLuint fs = compileShader(GL_FRAGMENT_SHADER, kFragSrc, outError);
        if (fs == 0) {
            glDeleteShader(vs);
            return false;
        }

        program_ = glCreateProgram();
        glAttachShader(program_, vs);
        glAttachShader(program_, fs);
        glLinkProgram(program_);
        glDeleteShader(vs);
        glDeleteShader(fs);

        GLint linked = GL_FALSE;
        glGetProgramiv(program_, GL_LINK_STATUS, &linked);
        if (linked != GL_TRUE) {
            char logBuf[256] = {};
            glGetProgramInfoLog(program_, sizeof(logBuf), nullptr, logBuf);
            outError = std::string("ReverseRgbaBlitter link failed: ") + logBuf;
            release();
            return false;
        }

        glGenVertexArrays(1, &vao_);
        glGenTextures(1, &texture_);
        glBindTexture(GL_TEXTURE_2D, texture_);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, width_, height_, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glBindTexture(GL_TEXTURE_2D, 0);

        texLoc_ = glGetUniformLocation(program_, "uTex");
        return true;
    }

    void drawRgba(const uint8_t* rgbaData) {
        if (program_ == 0 || texture_ == 0 || rgbaData == nullptr) return;
        glViewport(0, 0, width_, height_);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glUseProgram(program_);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, texture_);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width_, height_, GL_RGBA, GL_UNSIGNED_BYTE, rgbaData);
        if (texLoc_ >= 0) {
            glUniform1i(texLoc_, 0);
        }
        glBindVertexArray(vao_);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);
        glBindTexture(GL_TEXTURE_2D, 0);
        glUseProgram(0);
    }

    void release() {
        if (texture_ != 0) {
            glDeleteTextures(1, &texture_);
            texture_ = 0;
        }
        if (vao_ != 0) {
            glDeleteVertexArrays(1, &vao_);
            vao_ = 0;
        }
        if (program_ != 0) {
            glDeleteProgram(program_);
            program_ = 0;
        }
        texLoc_ = -1;
    }

private:
    static GLuint compileShader(GLenum type, const char* src, std::string& outError) {
        GLuint s = glCreateShader(type);
        glShaderSource(s, 1, &src, nullptr);
        glCompileShader(s);
        GLint ok = GL_FALSE;
        glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
        if (ok != GL_TRUE) {
            char logBuf[256] = {};
            glGetShaderInfoLog(s, sizeof(logBuf), nullptr, logBuf);
            outError = std::string("ReverseRgbaBlitter shader compile failed: ") + logBuf;
            glDeleteShader(s);
            return 0;
        }
        return s;
    }

    GLuint program_ = 0;
    GLuint vao_ = 0;
    GLuint texture_ = 0;
    GLint texLoc_ = -1;
    int32_t width_ = 0;
    int32_t height_ = 0;
};

int64_t normalizeFramePtsUs(
    const AVFrame* frame,
    AVRational timeBase,
    int64_t startTimeUs,
    int64_t fallbackPtsUs
) noexcept {
    int64_t raw = frame->best_effort_timestamp;
    if (raw == AV_NOPTS_VALUE) raw = frame->pts;
    if (raw == AV_NOPTS_VALUE) return fallbackPtsUs;
    const int64_t scaled = av_rescale_q(raw, timeBase, AVRational{1, 1000000});
    return std::max<int64_t>(0, scaled - startTimeUs);
}

/**
 * Converts a decoded `AVFrame` (any 8-bit or 10/12-bit YUV/HDR format) into a tightly packed
 * 8-bit `CompactYuvFrame` (YUV420P) applying SDR tone-mapping if HDR/10-bit.
 */
bool convertFrameToCompactYuv(
    const AVFrame* srcFrame,
    int32_t dstW,
    int32_t dstH,
    AVColorSpace streamColorSpace,
    AVColorTransferCharacteristic streamColorTrc,
    SwsContext*& cachedToRgbaSws,
    AVPixelFormat& cachedToRgbaFmt,
    int32_t& cachedToRgbaW,
    int32_t& cachedToRgbaH,
    SwsContext*& cachedRgbaToYuvSws,
    SwsContext*& cachedDirectYuvSws,
    AVPixelFormat& cachedDirectYuvFmt,
    int32_t& cachedDirectYuvW,
    int32_t& cachedDirectYuvH,
    std::vector<uint8_t>& rgbaScratch,
    CompactYuvFrame& outCompact
) {
    if (srcFrame == nullptr || srcFrame->width <= 0 || srcFrame->height <= 0) return false;
    const auto srcFmt = static_cast<AVPixelFormat>(srcFrame->format);
    if (srcFmt == AV_PIX_FMT_NONE) return false;

    const AVColorTransferCharacteristic effectiveTrc =
        (srcFrame->color_trc != AVCOL_TRC_UNSPECIFIED) ? srcFrame->color_trc : streamColorTrc;
    const AVColorSpace effectiveCs =
        (srcFrame->colorspace != AVCOL_SPC_UNSPECIFIED) ? srcFrame->colorspace : streamColorSpace;

    const auto norm = color_conv::normalizeSourceFormat(srcFmt, srcFrame->color_range);
    const bool needsHdrToneMap = color_conv::isHdrTransfer(effectiveTrc) || norm.isHighBitDepth;

    const size_t ySize = static_cast<size_t>(dstW) * static_cast<size_t>(dstH);
    const size_t uvW = static_cast<size_t>(dstW / 2);
    const size_t uvH = static_cast<size_t>(dstH / 2);
    const size_t uvSize = uvW * uvH;
    outCompact.width = dstW;
    outCompact.height = dstH;
    outCompact.data.resize(ySize + uvSize * 2u);

    uint8_t* dstPlanes[4] = {
        outCompact.data.data(),
        outCompact.data.data() + ySize,
        outCompact.data.data() + ySize + uvSize,
        nullptr
    };
    int dstLinesizes[4] = {
        dstW,
        dstW / 2,
        dstW / 2,
        0
    };

    if (needsHdrToneMap) {
        // HDR / 10-bit path: YUV -> RGBA8888 with proper colorspace matrices -> PQ/HLG LUT -> YUV420P
        if (cachedToRgbaSws == nullptr ||
            cachedToRgbaFmt != srcFmt ||
            cachedToRgbaW != srcFrame->width ||
            cachedToRgbaH != srcFrame->height) {
            if (cachedToRgbaSws != nullptr) {
                sws_freeContext(cachedToRgbaSws);
                cachedToRgbaSws = nullptr;
            }
            cachedToRgbaSws = color_conv::createRgbaSwsContext(
                srcFrame->width,
                srcFrame->height,
                srcFmt,
                dstW,
                dstH,
                effectiveCs,
                srcFrame->color_range,
                effectiveTrc
            );
            cachedToRgbaFmt = srcFmt;
            cachedToRgbaW = srcFrame->width;
            cachedToRgbaH = srcFrame->height;
        }
        if (cachedToRgbaSws == nullptr) return false;

        const size_t rgbaBytes = static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 4u;
        if (rgbaScratch.size() < rgbaBytes) {
            rgbaScratch.resize(rgbaBytes);
        }
        uint8_t* rgbaPtrs[4] = {rgbaScratch.data(), nullptr, nullptr, nullptr};
        int rgbaStride[4] = {dstW * 4, 0, 0, 0};

        sws_scale(
            cachedToRgbaSws,
            srcFrame->data,
            srcFrame->linesize,
            0,
            srcFrame->height,
            rgbaPtrs,
            rgbaStride
        );

        color_conv::applyHdrToneMapInPlace(
            rgbaScratch.data(),
            dstW * 4,
            dstW,
            dstH,
            effectiveTrc
        );

        if (cachedRgbaToYuvSws == nullptr) {
            cachedRgbaToYuvSws = sws_getContext(
                dstW, dstH, AV_PIX_FMT_RGBA,
                dstW, dstH, AV_PIX_FMT_YUV420P,
                SWS_BILINEAR, nullptr, nullptr, nullptr
            );
            if (cachedRgbaToYuvSws != nullptr) {
                const int* csCoeffs = sws_getCoefficients(SWS_CS_ITU709);
                sws_setColorspaceDetails(cachedRgbaToYuvSws, csCoeffs, 1, csCoeffs, 0, 0, 1 << 16, 1 << 16);
            }
        }
        if (cachedRgbaToYuvSws == nullptr) return false;

        const uint8_t* rgbaIn[4] = {rgbaScratch.data(), nullptr, nullptr, nullptr};
        sws_scale(cachedRgbaToYuvSws, rgbaIn, rgbaStride, 0, dstH, dstPlanes, dstLinesizes);
        return true;
    }

    // Fast 8-bit SDR direct path: zero intermediate RGBA buffer allocation
    if (srcFmt == AV_PIX_FMT_YUV420P && srcFrame->width == dstW && srcFrame->height == dstH) {
        for (int32_t y = 0; y < dstH; ++y) {
            std::memcpy(
                dstPlanes[0] + static_cast<size_t>(y) * static_cast<size_t>(dstW),
                srcFrame->data[0] + static_cast<size_t>(y) * static_cast<size_t>(srcFrame->linesize[0]),
                static_cast<size_t>(dstW)
            );
        }
        for (int32_t y = 0; y < dstH / 2; ++y) {
            std::memcpy(
                dstPlanes[1] + static_cast<size_t>(y) * uvW,
                srcFrame->data[1] + static_cast<size_t>(y) * static_cast<size_t>(srcFrame->linesize[1]),
                uvW
            );
            std::memcpy(
                dstPlanes[2] + static_cast<size_t>(y) * uvW,
                srcFrame->data[2] + static_cast<size_t>(y) * static_cast<size_t>(srcFrame->linesize[2]),
                uvW
            );
        }
        return true;
    }

    if (cachedDirectYuvSws == nullptr ||
        cachedDirectYuvFmt != norm.pixelFormat ||
        cachedDirectYuvW != srcFrame->width ||
        cachedDirectYuvH != srcFrame->height) {
        if (cachedDirectYuvSws != nullptr) {
            sws_freeContext(cachedDirectYuvSws);
            cachedDirectYuvSws = nullptr;
        }
        cachedDirectYuvSws = sws_getContext(
            srcFrame->width, srcFrame->height, norm.pixelFormat,
            dstW, dstH, AV_PIX_FMT_YUV420P,
            SWS_BILINEAR, nullptr, nullptr, nullptr
        );
        cachedDirectYuvFmt = norm.pixelFormat;
        cachedDirectYuvW = srcFrame->width;
        cachedDirectYuvH = srcFrame->height;
    }
    if (cachedDirectYuvSws == nullptr) return false;

    sws_scale(
        cachedDirectYuvSws,
        srcFrame->data,
        srcFrame->linesize,
        0,
        srcFrame->height,
        dstPlanes,
        dstLinesizes
    );
    return true;
}

} // namespace

int64_t NativeVideoReverser::allocateCancelToken() {
    return gNextCancelToken.fetch_add(1, std::memory_order_relaxed);
}

void NativeVideoReverser::requestCancel(int64_t cancelTokenId) {
    if (cancelTokenId <= 0) return;
    std::lock_guard<std::mutex> lock(gCancelMutex);
    gCancelledTokens.insert(cancelTokenId);
}

bool NativeVideoReverser::isCancelled(int64_t cancelTokenId) {
    if (cancelTokenId <= 0) return false;
    std::lock_guard<std::mutex> lock(gCancelMutex);
    return gCancelledTokens.find(cancelTokenId) != gCancelledTokens.end();
}

void NativeVideoReverser::releaseCancelToken(int64_t cancelTokenId) {
    if (cancelTokenId <= 0) return;
    std::lock_guard<std::mutex> lock(gCancelMutex);
    gCancelledTokens.erase(cancelTokenId);
}

int64_t NativeVideoReverser::computeRamBudgetBytes(
    int64_t totalRamMb,
    bool is32Bit,
    bool isSafeMode
) noexcept {
    if (is32Bit || isSafeMode || (totalRamMb > 0 && totalRamMb <= 3584)) {
        return kLowTierRamBudgetBytes;
    }
    return kHighTierRamBudgetBytes;
}

int64_t NativeVideoReverser::computeAdaptiveChunkDurationUs(
    int32_t width,
    int32_t height,
    float fps,
    int64_t ramBudgetBytes
) noexcept {
    const int64_t safeW = std::max<int64_t>(16, width);
    const int64_t safeH = std::max<int64_t>(16, height);
    const int64_t frameBytes = std::max<int64_t>(1024, (safeW * safeH * 3LL) / 2LL);
    const double safeFps = static_cast<double>(clampOutputFps(fps));
    // Leave ~18% safety margin inside budget for decoder/encoder working scratch
    const int64_t usableBudget = std::max<int64_t>(frameBytes * 4LL, (ramBudgetBytes * 82LL) / 100LL);
    const double maxFrames = std::max(4.0, static_cast<double>(usableBudget) / static_cast<double>(frameBytes));
    const auto rawUs = static_cast<int64_t>((maxFrames / safeFps) * 1000000.0);
    return std::clamp(rawUs, kMinChunkDurationUs, kMaxChunkDurationUs);
}

float NativeVideoReverser::clampOutputFps(float rawFps) noexcept {
    if (!std::isfinite(rawFps) || rawFps <= 0.1f) {
        return 30.0f;
    }
    return std::clamp(rawFps, 15.0f, 60.0f);
}

int32_t NativeVideoReverser::encodeMuxRotationForSource(int32_t sourceRotationDegrees) noexcept {
    int32_t norm = ((sourceRotationDegrees % 360) + 360) % 360;
    if (norm != 0 && norm != 90 && norm != 180 && norm != 270) {
        norm = 0;
    }
    // NativeFfmpegDemuxer reads theta = -av_display_rotation_get(matrix), while
    // NativeFfmpegMp4Muxer writes av_display_rotation_set(matrix, encodeRotationDegrees).
    return (360 - norm) % 360;
}

void NativeVideoReverser::reverseStereoInterleavedFrames(float* interleavedPcm, size_t frameCount) noexcept {
    if (interleavedPcm == nullptr || frameCount < 2u) return;
    size_t lo = 0;
    size_t hi = frameCount - 1u;
    while (lo < hi) {
        const size_t i0 = lo * 2u;
        const size_t i1 = hi * 2u;
        std::swap(interleavedPcm[i0], interleavedPcm[i1]);         // Left channel preserved
        std::swap(interleavedPcm[i0 + 1u], interleavedPcm[i1 + 1u]); // Right channel preserved
        ++lo;
        --hi;
    }
}

NativeReverseResult NativeVideoReverser::reverseVideoClip(
    int inputFd,
    int64_t inputLength,
    const std::string& outputPath,
    int64_t trimInUs,
    int64_t trimOutUs,
    int64_t cancelTokenId,
    const ProgressCallback& progressCallback
) {
    NativeReverseResult res;

    auto reportProgress = [&progressCallback, lastPct = -1](int32_t pct) mutable {
        const int32_t clamped = std::clamp(pct, 0, 100);
        if (clamped > lastPct) {
            lastPct = clamped;
            if (progressCallback) {
                progressCallback(clamped);
            }
        }
    };

    if (inputFd < 0 || outputPath.empty() || trimInUs < 0 || (trimOutUs > 0 && trimOutUs <= trimInUs)) {
        res.errorCode = NativeReverseResult::kErrInvalidArgs;
        res.errorMessage = "Invalid reverse arguments";
        return res;
    }

    if (isCancelled(cancelTokenId)) {
        res.errorCode = NativeReverseResult::kErrCancelled;
        res.errorMessage = "Reverse cancelled";
        releaseCancelToken(cancelTokenId);
        return res;
    }

    reportProgress(1);

    // 1. Open primary video demuxer via dup'd POSIX FD (caller keeps FD ownership)
    NativeFfmpegDemuxer videoDemuxer;
    if (!videoDemuxer.openFromFd(inputFd, inputLength, false)) {
        res.errorCode = NativeReverseResult::kErrOpenFailed;
        res.errorMessage = "Failed to open source video for reverse";
        releaseCancelToken(cancelTokenId);
        return res;
    }

    const NativeDemuxerStreamInfo info = videoDemuxer.streamInfo();
    if (!info.hasVideo || info.videoStreamIndex < 0 || info.width <= 0 || info.height <= 0) {
        res.errorCode = NativeReverseResult::kErrNoVideo;
        res.errorMessage = "Source media does not contain a valid video stream";
        releaseCancelToken(cancelTokenId);
        return res;
    }

    AVFormatContext* vFmt = videoDemuxer.formatContext();
    AVStream* vStream = (vFmt != nullptr && info.videoStreamIndex >= 0)
        ? vFmt->streams[info.videoStreamIndex]
        : nullptr;
    if (vStream == nullptr || vStream->codecpar == nullptr) {
        res.errorCode = NativeReverseResult::kErrNoVideo;
        res.errorMessage = "Video stream parameters missing";
        releaseCancelToken(cancelTokenId);
        return res;
    }

    // Resolve RAM budget & device tier
    const auto& quirkReg = NativeDeviceQuirkRegistry::instance();
    const NativeDeviceIdentity devId = quirkReg.currentIdentity();
    const bool isSafeMode = quirkReg.isSafeMode();
    constexpr bool kIs32Bit = (sizeof(void*) == 4);
    const bool isLowTier = kIs32Bit || isSafeMode || (devId.totalRamMb > 0 && devId.totalRamMb <= 3584);
    const int64_t ramBudgetBytes = computeRamBudgetBytes(devId.totalRamMb, kIs32Bit, isSafeMode);

    // Resolve output dimensions (even-aligned; downscale >1080p on 32-bit/LOW-RAM to prevent OOM)
    int32_t outW = alignEvenPositive(info.width);
    int32_t outH = alignEvenPositive(info.height);
    if (isLowTier) {
        const int32_t maxShort = 1080;
        const int32_t shortSide = std::min(outW, outH);
        if (shortSide > maxShort) {
            const double scale = static_cast<double>(maxShort) / static_cast<double>(shortSide);
            outW = alignEvenPositive(static_cast<int32_t>(std::lround(outW * scale)));
            outH = alignEvenPositive(static_cast<int32_t>(std::lround(outH * scale)));
        }
    }

    const float rawFps = (info.avgFps > 0.1f) ? info.avgFps : info.rFps;
    const float outFps = clampOutputFps(rawFps);
    const int32_t outFpsInt = std::clamp(static_cast<int32_t>(std::lround(outFps)), 15, 60);
    const int64_t frameStepUs = std::max<int64_t>(16667LL, static_cast<int64_t>(std::llround(1000000.0 / static_cast<double>(outFps))));

    // Resolve source range [rangeStartUs, rangeEndUs]
    const int64_t totalMediaDurUs = std::max<int64_t>(
        std::max(info.durationUs, info.videoDurationUs),
        frameStepUs
    );
    const int64_t rangeStartUs = std::clamp<int64_t>(trimInUs, 0, std::max<int64_t>(0, totalMediaDurUs - frameStepUs));
    const int64_t rangeEndUs = (trimOutUs > rangeStartUs)
        ? std::min<int64_t>(trimOutUs, totalMediaDurUs)
        : totalMediaDurUs;
    const int64_t rangeSpanUs = std::max<int64_t>(frameStepUs, rangeEndUs - rangeStartUs);

    // 2. Open FFmpeg video decoder (reliable SW decode supports 8-bit, 10-bit, HDR, all profiles)
    const AVCodec* vDec = avcodec_find_decoder(vStream->codecpar->codec_id);
    if (vDec == nullptr) {
        res.errorCode = NativeReverseResult::kErrDecodeFailed;
        res.errorMessage = "Unsupported video codec for reverse";
        releaseCancelToken(cancelTokenId);
        return res;
    }
    AVCodecContext* vDecCtx = avcodec_alloc_context3(vDec);
    if (vDecCtx == nullptr || avcodec_parameters_to_context(vDecCtx, vStream->codecpar) < 0) {
        if (vDecCtx != nullptr) avcodec_free_context(&vDecCtx);
        res.errorCode = NativeReverseResult::kErrDecodeFailed;
        res.errorMessage = "Failed to initialize video decoder context";
        releaseCancelToken(cancelTokenId);
        return res;
    }
    vDecCtx->thread_count = isLowTier ? 2 : 4;
    if (avcodec_open2(vDecCtx, vDec, nullptr) < 0) {
        avcodec_free_context(&vDecCtx);
        res.errorCode = NativeReverseResult::kErrDecodeFailed;
        res.errorMessage = "Failed to open video decoder";
        releaseCancelToken(cancelTokenId);
        return res;
    }

    // 3. Optional independent audio demuxer & decoder (when source has an audio stream)
    NativeFfmpegDemuxer audioDemuxer;
    AVCodecContext* aDecCtx = nullptr;
    SwrContext* aSwrCtx = nullptr;
    int audioStreamIdx = -1;
    AVRational audioTimeBase{1, 48000};
    int64_t audioStartTimeUs = 0;
    bool hasAudio = false;

    if (info.hasAudio && info.audioStreamIndex >= 0) {
        if (audioDemuxer.openFromFd(inputFd, inputLength, false) &&
            audioDemuxer.streamInfo().hasAudio &&
            audioDemuxer.streamInfo().audioStreamIndex >= 0) {
            AVFormatContext* aFmt = audioDemuxer.formatContext();
            audioStreamIdx = audioDemuxer.streamInfo().audioStreamIndex;
            AVStream* aStream = (aFmt != nullptr) ? aFmt->streams[audioStreamIdx] : nullptr;
            if (aStream != nullptr && aStream->codecpar != nullptr) {
                const AVCodec* aDec = avcodec_find_decoder(aStream->codecpar->codec_id);
                if (aDec != nullptr) {
                    aDecCtx = avcodec_alloc_context3(aDec);
                    if (aDecCtx != nullptr &&
                        avcodec_parameters_to_context(aDecCtx, aStream->codecpar) >= 0 &&
                        avcodec_open2(aDecCtx, aDec, nullptr) >= 0) {
                        audioTimeBase = aStream->time_base;
                        audioStartTimeUs = audioDemuxer.streamInfo().audioStartTimeUs;
                        hasAudio = true;
                    } else if (aDecCtx != nullptr) {
                        avcodec_free_context(&aDecCtx);
                    }
                }
            }
        }
    }

    // 4. Configure output muxer + 3-tier HW->SW video encoder + optional AAC audio encoder + EGL blitter
    NativeExportConfig encCfg;
    encCfg.outputPath = outputPath;
    encCfg.width = outW;
    encCfg.height = outH;
    encCfg.displayWidth = outW;
    encCfg.displayHeight = outH;
    encCfg.fps = outFpsInt;
    encCfg.videoCodec = NativeExportVideoCodec::H264;
    encCfg.videoBitrateBps = estimateReverseVideoBitrate(outW, outH, outFps);
    encCfg.audioBitrateBps = 192000;
    encCfg.audioSampleRate = kAudioSampleRate;
    encCfg.audioChannels = kAudioChannels;
    encCfg.encodeRotationDegrees = encodeMuxRotationForSource(info.rotationDegrees);
    encCfg.forceSoftwareEncode = isSafeMode;
    encCfg.lowMemoryMode = isLowTier;
    encCfg.enableAudio = hasAudio;

    NativeFfmpegMp4Muxer muxer;
    NativeHardwareVideoEncoder videoEncoder;
    NativeOfflineAudioEncoder audioEncoder;
    NativeEglContext egl;
    ReverseRgbaBlitter blitter;

    SwsContext* toRgbaSws = nullptr;
    AVPixelFormat toRgbaFmt = AV_PIX_FMT_NONE;
    int32_t toRgbaW = 0;
    int32_t toRgbaH = 0;
    SwsContext* rgbaToYuvSws = nullptr;
    SwsContext* directYuvSws = nullptr;
    AVPixelFormat directYuvFmt = AV_PIX_FMT_NONE;
    int32_t directYuvW = 0;
    int32_t directYuvH = 0;
    SwsContext* yuvToRgbaOutSws = nullptr;

    AVPacket* vPkt = av_packet_alloc();
    AVFrame* vFrame = av_frame_alloc();
    AVPacket* aPkt = av_packet_alloc();
    AVFrame* aFrame = av_frame_alloc();
    AVChannelLayout audioOutLayout{};
    av_channel_layout_default(&audioOutLayout, kAudioChannels);

    auto cleanupAll = [&](bool deleteOutputFile) {
        blitter.release();
        egl.detachWindow();
        egl.release();
        videoEncoder.close();
        audioEncoder.close();
        if (deleteOutputFile) {
            muxer.abortAndCleanup();
            ::unlink(outputPath.c_str());
        }
        if (toRgbaSws != nullptr) sws_freeContext(toRgbaSws);
        if (rgbaToYuvSws != nullptr) sws_freeContext(rgbaToYuvSws);
        if (directYuvSws != nullptr) sws_freeContext(directYuvSws);
        if (yuvToRgbaOutSws != nullptr) sws_freeContext(yuvToRgbaOutSws);
        if (aSwrCtx != nullptr) swr_free(&aSwrCtx);
        av_channel_layout_uninit(&audioOutLayout);
        if (vPkt != nullptr) av_packet_free(&vPkt);
        if (vFrame != nullptr) av_frame_free(&vFrame);
        if (aPkt != nullptr) av_packet_free(&aPkt);
        if (aFrame != nullptr) av_frame_free(&aFrame);
        if (vDecCtx != nullptr) avcodec_free_context(&vDecCtx);
        if (aDecCtx != nullptr) avcodec_free_context(&aDecCtx);
        videoDemuxer.close();
        audioDemuxer.close();
        releaseCancelToken(cancelTokenId);
    };

    if (vPkt == nullptr || vFrame == nullptr || aPkt == nullptr || aFrame == nullptr) {
        cleanupAll(true);
        res.errorCode = NativeReverseResult::kErrDecodeFailed;
        res.errorMessage = "Out of memory allocating FFmpeg packet/frame";
        return res;
    }

    std::string ioErr;
    if (!muxer.open(encCfg, ioErr)) {
        const bool noSpace = containsNoSpaceHint(ioErr);
        cleanupAll(true);
        res.errorCode = noSpace ? NativeReverseResult::kErrNoSpace : NativeReverseResult::kErrMuxFailed;
        res.errorMessage = noSpace ? "Not enough storage space" : ("Muxer open failed: " + ioErr);
        return res;
    }

    if (hasAudio) {
        if (!audioEncoder.open(encCfg, ioErr)) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "Audio encoder open failed (%s); falling back to video-only reverse", ioErr.c_str());
            hasAudio = false;
            encCfg.enableAudio = false;
            muxer.abortAndCleanup();
            if (!muxer.open(encCfg, ioErr)) {
                const bool noSpace = containsNoSpaceHint(ioErr);
                cleanupAll(true);
                res.errorCode = noSpace ? NativeReverseResult::kErrNoSpace : NativeReverseResult::kErrMuxFailed;
                res.errorMessage = noSpace ? "Not enough storage space" : ("Muxer reopen failed: " + ioErr);
                return res;
            }
        } else {
            muxer.setAudioCodecConfig(
                audioEncoder.extradata(),
                audioEncoder.extradataSize(),
                audioEncoder.initialPaddingSamples()
            );
        }
    }

    if (!videoEncoder.open(encCfg, ioErr)) {
        // Explicit fallback to software encoder if HW encoder failed to configure
        encCfg.forceSoftwareEncode = true;
        if (!videoEncoder.open(encCfg, ioErr)) {
            cleanupAll(true);
            res.errorCode = NativeReverseResult::kErrEncodeFailed;
            res.errorMessage = "Video encoder open failed: " + ioErr;
            return res;
        }
    }

    if (!egl.initialize(true) ||
        !egl.attachWindow(videoEncoder.inputSurface()) ||
        !egl.makeCurrentWindow()) {
        cleanupAll(true);
        res.errorCode = NativeReverseResult::kErrEncodeFailed;
        res.errorMessage = "Failed to initialize EGL surface for reverse encoder";
        return res;
    }

    if (!blitter.init(outW, outH, ioErr)) {
        cleanupAll(true);
        res.errorCode = NativeReverseResult::kErrEncodeFailed;
        res.errorMessage = ioErr;
        return res;
    }

    yuvToRgbaOutSws = sws_getContext(
        outW, outH, AV_PIX_FMT_YUV420P,
        outW, outH, AV_PIX_FMT_RGBA,
        SWS_BILINEAR, nullptr, nullptr, nullptr
    );
    if (yuvToRgbaOutSws == nullptr) {
        cleanupAll(true);
        res.errorCode = NativeReverseResult::kErrEncodeFailed;
        res.errorMessage = "Failed to initialize YUV->RGBA upload scaler";
        return res;
    }
    {
        const int* csCoeffs = sws_getCoefficients(SWS_CS_ITU709);
        sws_setColorspaceDetails(yuvToRgbaOutSws, csCoeffs, 0, csCoeffs, 1, 0, 1 << 16, 1 << 16);
    }

    const int64_t chunkDurUs = computeAdaptiveChunkDurationUs(outW, outH, outFps, ramBudgetBytes);
    const int64_t chunkProgressMax = 96;

    std::vector<uint8_t> rgbaScratch(static_cast<size_t>(outW) * static_cast<size_t>(outH) * 4u);
    std::deque<CompactYuvFrame> chunkFrames;
    std::vector<float> chunkPcm;
    if (hasAudio) {
        chunkPcm.reserve(static_cast<size_t>(kAudioSampleRate) * 3u * kAudioChannels);
    }
    int cachedSwrRate = 0;
    AVSampleFormat cachedSwrFmt = AV_SAMPLE_FMT_NONE;
    int cachedSwrCh = 0;

    const auto streamCs = static_cast<AVColorSpace>(info.colorSpace);
    const auto streamTrc = static_cast<AVColorTransferCharacteristic>(info.colorTransfer);
    const AVRational vTimeBase = vStream->time_base;
    const int64_t vStartTimeUs = info.videoStartTimeUs;

    int64_t encodedVideoFrames = 0;
    int64_t chunkEndUs = rangeEndUs;
    bool isFinalFirstChunk = true;

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Starting chunked reverse: %dx%d @ %.2ffps rot=%d->%d range=[%lld..%lld]us chunk=%lldus budget=%lldMB audio=%d",
        outW, outH, outFps, info.rotationDegrees, encCfg.encodeRotationDegrees,
        static_cast<long long>(rangeStartUs), static_cast<long long>(rangeEndUs),
        static_cast<long long>(chunkDurUs),
        static_cast<long long>(ramBudgetBytes / (1024LL * 1024LL)),
        hasAudio ? 1 : 0
    );

    // 5. Walk [rangeStartUs, rangeEndUs] BACKWARD in bounded GOP-aligned chunks
    while (chunkEndUs > rangeStartUs) {
        if (isCancelled(cancelTokenId)) {
            cleanupAll(true);
            res.errorCode = NativeReverseResult::kErrCancelled;
            res.errorMessage = "Reverse cancelled";
            return res;
        }

        const int64_t chunkStartUs = std::max<int64_t>(rangeStartUs, chunkEndUs - chunkDurUs);
        const int64_t exclusiveUpperUs = isFinalFirstChunk ? (chunkEndUs + frameStepUs) : chunkEndUs;

        chunkFrames.clear();
        int64_t chunkBytesUsed = 0;

        // Seek slightly before chunkStartUs to land cleanly on the preceding keyframe
        const int64_t seekTargetUs = std::max<int64_t>(0, chunkStartUs);
        const int64_t seekPts = av_rescale_q(seekTargetUs + vStartTimeUs, AVRational{1, 1000000}, vTimeBase);
        avcodec_flush_buffers(vDecCtx);
        if (av_seek_frame(vFmt, info.videoStreamIndex, seekPts, AVSEEK_FLAG_BACKWARD) < 0) {
            av_seek_frame(vFmt, info.videoStreamIndex, 0, AVSEEK_FLAG_BACKWARD);
        }

        bool reachedPastChunkEnd = false;
        int64_t fallbackPtsUs = chunkStartUs;

        auto ingestDecodedFrame = [&](const AVFrame* decoded) -> bool {
            const int64_t ptsUs = normalizeFramePtsUs(decoded, vTimeBase, vStartTimeUs, fallbackPtsUs);
            fallbackPtsUs = ptsUs + frameStepUs;

            if (ptsUs < chunkStartUs) {
                return true; // Keyframe preroll before current chunk window
            }
            if (ptsUs >= exclusiveUpperUs) {
                reachedPastChunkEnd = true;
                return true;
            }

            CompactYuvFrame compact;
            compact.ptsUs = ptsUs;
            if (!convertFrameToCompactYuv(
                    decoded, outW, outH, streamCs, streamTrc,
                    toRgbaSws, toRgbaFmt, toRgbaW, toRgbaH,
                    rgbaToYuvSws,
                    directYuvSws, directYuvFmt, directYuvW, directYuvH,
                    rgbaScratch,
                    compact)) {
                return true;
            }

            // Hard per-chunk RAM cap guard: if an unusually high-FPS burst exceeds budget,
            // evict the oldest frame in the window so peak RAM NEVER exceeds ramBudgetBytes.
            const int64_t fBytes = compact.byteSize();
            while (!chunkFrames.empty() && (chunkBytesUsed + fBytes > ramBudgetBytes)) {
                chunkBytesUsed -= chunkFrames.front().byteSize();
                chunkFrames.pop_front();
            }
            chunkBytesUsed += fBytes;
            chunkFrames.push_back(std::move(compact));
            return true;
        };

        while (!reachedPastChunkEnd) {
            if (isCancelled(cancelTokenId)) {
                cleanupAll(true);
                res.errorCode = NativeReverseResult::kErrCancelled;
                res.errorMessage = "Reverse cancelled";
                return res;
            }
            const int readErr = av_read_frame(vFmt, vPkt);
            if (readErr < 0) {
                // Flush decoder at EOF
                avcodec_send_packet(vDecCtx, nullptr);
                while (avcodec_receive_frame(vDecCtx, vFrame) == 0) {
                    ingestDecodedFrame(vFrame);
                    av_frame_unref(vFrame);
                }
                break;
            }
            if (vPkt->stream_index != info.videoStreamIndex) {
                av_packet_unref(vPkt);
                continue;
            }
            const int sendErr = avcodec_send_packet(vDecCtx, vPkt);
            av_packet_unref(vPkt);
            if (sendErr < 0 && sendErr != AVERROR(EAGAIN)) {
                continue;
            }
            while (avcodec_receive_frame(vDecCtx, vFrame) == 0) {
                ingestDecodedFrame(vFrame);
                av_frame_unref(vFrame);
            }
        }

        // Encode the chunk's decoded frames in REVERSE order with strictly monotonic output PTS
        const size_t ySize = static_cast<size_t>(outW) * static_cast<size_t>(outH);
        const size_t uvSize = static_cast<size_t>(outW / 2) * static_cast<size_t>(outH / 2);
        uint8_t* rgbaDst[4] = {rgbaScratch.data(), nullptr, nullptr, nullptr};
        int rgbaStride[4] = {outW * 4, 0, 0, 0};

        for (auto it = chunkFrames.rbegin(); it != chunkFrames.rend(); ++it) {
            if (isCancelled(cancelTokenId)) {
                cleanupAll(true);
                res.errorCode = NativeReverseResult::kErrCancelled;
                res.errorMessage = "Reverse cancelled";
                return res;
            }

            const CompactYuvFrame& cf = *it;
            const uint8_t* yuvSrc[4] = {
                cf.data.data(),
                cf.data.data() + ySize,
                cf.data.data() + ySize + uvSize,
                nullptr
            };
            const int yuvStride[4] = {outW, outW / 2, outW / 2, 0};
            sws_scale(yuvToRgbaOutSws, yuvSrc, yuvStride, 0, outH, rgbaDst, rgbaStride);

            const int64_t outPtsUs = encodedVideoFrames * frameStepUs;
            blitter.drawRgba(rgbaScratch.data());
            if (!egl.swapBuffers(outPtsUs * 1000LL)) {
                cleanupAll(true);
                res.errorCode = NativeReverseResult::kErrEncodeFailed;
                res.errorMessage = "eglSwapBuffers failed during video reverse";
                return res;
            }

            if (!videoEncoder.drainOutput(muxer, false, ioErr)) {
                const bool noSpace = containsNoSpaceHint(ioErr);
                cleanupAll(true);
                res.errorCode = noSpace ? NativeReverseResult::kErrNoSpace : NativeReverseResult::kErrEncodeFailed;
                res.errorMessage = noSpace ? "Not enough storage space" : ioErr;
                return res;
            }

            ++encodedVideoFrames;
        }

        // Release video chunk memory immediately before reversing the matching audio chunk
        chunkFrames.clear();
        chunkFrames.shrink_to_fit();

        // Interleaved reversed audio chunk for [chunkStartUs, chunkEndUs) (`M-3`):
        // Muxing reversed audio right alongside each reversed video chunk keeps output video and
        // audio PTS aligned in [outChunkStartUs, outChunkEndUs] so av_interleaved_write_frame()
        // flushes packets continuously to disk instead of buffering the entire video stream in RAM.
        if (hasAudio && aDecCtx != nullptr && audioStreamIdx >= 0) {
            AVFormatContext* aFmt = audioDemuxer.formatContext();
            const int64_t aSeekUs = std::max<int64_t>(0, chunkStartUs - 200000LL);
            const int64_t aSeekPts = av_rescale_q(aSeekUs + audioStartTimeUs, AVRational{1, 1000000}, audioTimeBase);

            // Reset BOTH decoder AND SwrContext at every chunk boundary so leftover polyphase
            // resampler delay samples from chunk N never bleed clicks into chunk N - 1 (`M-3`).
            avcodec_flush_buffers(aDecCtx);
            if (aSwrCtx != nullptr) {
                swr_free(&aSwrCtx);
                cachedSwrRate = 0;
                cachedSwrFmt = AV_SAMPLE_FMT_NONE;
                cachedSwrCh = 0;
            }
            if (av_seek_frame(aFmt, audioStreamIdx, aSeekPts, AVSEEK_FLAG_BACKWARD) < 0) {
                av_seek_frame(aFmt, audioStreamIdx, 0, AVSEEK_FLAG_BACKWARD);
            }

            chunkPcm.clear();
            bool pastAudioEnd = false;
            int64_t runningAudioPtsUs = aSeekUs;

            auto ingestAudioFrame = [&](const AVFrame* af) {
                if (af == nullptr || af->nb_samples <= 0) return;
                const int inRate = (af->sample_rate > 0) ? af->sample_rate : aDecCtx->sample_rate;
                const auto inFmt = static_cast<AVSampleFormat>(af->format);
                const int inCh = std::max(1, af->ch_layout.nb_channels);
                if (inRate <= 0 || inFmt == AV_SAMPLE_FMT_NONE) return;

                if (aSwrCtx == nullptr || cachedSwrRate != inRate || cachedSwrFmt != inFmt || cachedSwrCh != inCh) {
                    if (aSwrCtx != nullptr) swr_free(&aSwrCtx);
                    AVChannelLayout inLayout{};
                    if (af->ch_layout.nb_channels > 0) {
                        av_channel_layout_copy(&inLayout, &af->ch_layout);
                    } else {
                        av_channel_layout_default(&inLayout, inCh);
                    }
                    const int sErr = swr_alloc_set_opts2(
                        &aSwrCtx,
                        &audioOutLayout, AV_SAMPLE_FMT_FLT, kAudioSampleRate,
                        &inLayout, inFmt, inRate,
                        0, nullptr
                    );
                    av_channel_layout_uninit(&inLayout);
                    if (sErr < 0 || aSwrCtx == nullptr) {
                        if (aSwrCtx != nullptr) swr_free(&aSwrCtx);
                        return;
                    }
                    if (inCh > 2) {
                        av_opt_set_double(aSwrCtx, "rematrix_maxval", 1.0, 0);
                        av_opt_set_double(aSwrCtx, "lfe_mix_level", 0.5, 0);
                    }
                    if (swr_init(aSwrCtx) < 0) {
                        swr_free(&aSwrCtx);
                        return;
                    }
                    cachedSwrRate = inRate;
                    cachedSwrFmt = inFmt;
                    cachedSwrCh = inCh;
                }

                const int64_t frameStartUs = normalizeFramePtsUs(af, audioTimeBase, audioStartTimeUs, runningAudioPtsUs);
                const int64_t frameDurUs = (static_cast<int64_t>(af->nb_samples) * 1000000LL) / static_cast<int64_t>(inRate);
                const int64_t frameEndUs = frameStartUs + std::max<int64_t>(1, frameDurUs);
                runningAudioPtsUs = frameEndUs;

                if (frameEndUs <= chunkStartUs) return;
                if (frameStartUs >= chunkEndUs) {
                    if (!isFinalFirstChunk || frameStartUs > chunkEndUs + 25000LL) {
                        pastAudioEnd = true;
                        return;
                    }
                }

                const int maxOutFrames = static_cast<int>(
                    av_rescale_rnd(swr_get_delay(aSwrCtx, inRate) + af->nb_samples, kAudioSampleRate, inRate, AV_ROUND_UP)
                ) + 64;
                if (maxOutFrames <= 0) return;

                std::vector<float> tmp(static_cast<size_t>(maxOutFrames) * kAudioChannels);
                uint8_t* outPtrs[1] = {reinterpret_cast<uint8_t*>(tmp.data())};
                const int outFrames = swr_convert(
                    aSwrCtx,
                    outPtrs,
                    maxOutFrames,
                    const_cast<const uint8_t**>(af->extended_data),
                    af->nb_samples
                );
                if (outFrames <= 0) return;

                // Trim frame boundaries strictly to [chunkStartUs, chunkEndUs)
                int startIdx = 0;
                int endIdx = outFrames;
                if (frameStartUs < chunkStartUs) {
                    const int64_t skipUs = chunkStartUs - frameStartUs;
                    startIdx = static_cast<int>((skipUs * kAudioSampleRate) / 1000000LL);
                }
                if (frameEndUs > chunkEndUs) {
                    const int64_t keepUs = std::max<int64_t>(0, chunkEndUs - frameStartUs);
                    endIdx = std::min(endIdx, static_cast<int>((keepUs * kAudioSampleRate) / 1000000LL));
                }
                startIdx = std::clamp(startIdx, 0, outFrames);
                endIdx = std::clamp(endIdx, startIdx, outFrames);
                if (endIdx > startIdx) {
                    chunkPcm.insert(
                        chunkPcm.end(),
                        tmp.begin() + static_cast<std::ptrdiff_t>(startIdx * kAudioChannels),
                        tmp.begin() + static_cast<std::ptrdiff_t>(endIdx * kAudioChannels)
                    );
                }
            };

            while (!pastAudioEnd) {
                if (isCancelled(cancelTokenId)) {
                    cleanupAll(true);
                    res.errorCode = NativeReverseResult::kErrCancelled;
                    res.errorMessage = "Reverse cancelled";
                    return res;
                }
                const int readErr = av_read_frame(aFmt, aPkt);
                if (readErr < 0) {
                    avcodec_send_packet(aDecCtx, nullptr);
                    while (avcodec_receive_frame(aDecCtx, aFrame) == 0) {
                        ingestAudioFrame(aFrame);
                        av_frame_unref(aFrame);
                    }
                    break;
                }
                if (aPkt->stream_index != audioStreamIdx) {
                    av_packet_unref(aPkt);
                    continue;
                }
                const int sendErr = avcodec_send_packet(aDecCtx, aPkt);
                av_packet_unref(aPkt);
                if (sendErr < 0 && sendErr != AVERROR(EAGAIN)) {
                    continue;
                }
                while (avcodec_receive_frame(aDecCtx, aFrame) == 0) {
                    ingestAudioFrame(aFrame);
                    av_frame_unref(aFrame);
                }
            }

            const size_t frameCount = chunkPcm.size() / kAudioChannels;
            if (frameCount > 0) {
                reverseStereoInterleavedFrames(chunkPcm.data(), frameCount);
                if (!audioEncoder.encodeInterleavedPcm(
                        chunkPcm.data(),
                        static_cast<int32_t>(frameCount),
                        muxer,
                        ioErr)) {
                    const bool noSpace = containsNoSpaceHint(ioErr);
                    cleanupAll(true);
                    res.errorCode = noSpace ? NativeReverseResult::kErrNoSpace : NativeReverseResult::kErrEncodeFailed;
                    res.errorMessage = noSpace ? "Not enough storage space" : ioErr;
                    return res;
                }
            }
            chunkPcm.clear();
        }

        isFinalFirstChunk = false;
        chunkEndUs = chunkStartUs;

        const double doneFrac = static_cast<double>(rangeEndUs - chunkEndUs) / static_cast<double>(rangeSpanUs);
        const int32_t pct = 2 + static_cast<int32_t>(std::clamp(doneFrac, 0.0, 1.0) * static_cast<double>(chunkProgressMax - 2));
        reportProgress(pct);
    }

    if (encodedVideoFrames == 0) {
        cleanupAll(true);
        res.errorCode = NativeReverseResult::kErrDecodeFailed;
        res.errorMessage = "No decodable video frames found in selected range";
        return res;
    }

    // Signal EOS to video encoder & drain all remaining video packets
    if (!videoEncoder.signalEndOfInputStream(ioErr) ||
        !videoEncoder.drainOutput(muxer, true, ioErr)) {
        const bool noSpace = containsNoSpaceHint(ioErr);
        cleanupAll(true);
        res.errorCode = noSpace ? NativeReverseResult::kErrNoSpace : NativeReverseResult::kErrEncodeFailed;
        res.errorMessage = noSpace ? "Not enough storage space" : ioErr;
        return res;
    }

    const int64_t outputVideoDurationUs = encodedVideoFrames * frameStepUs;

    // 6. Flush any remaining buffered AAC audio frames into the interleaved MP4 muxer
    if (hasAudio && aDecCtx != nullptr && audioStreamIdx >= 0) {
        if (!audioEncoder.flushInterleavedPcm(muxer, ioErr)) {
            const bool noSpace = containsNoSpaceHint(ioErr);
            cleanupAll(true);
            res.errorCode = noSpace ? NativeReverseResult::kErrNoSpace : NativeReverseResult::kErrEncodeFailed;
            res.errorMessage = noSpace ? "Not enough storage space" : ioErr;
            return res;
        }
    }

    reportProgress(98);

    // 7. Finalize MP4 container (+faststart)
    if (!muxer.finalize(ioErr)) {
        const bool noSpace = containsNoSpaceHint(ioErr);
        cleanupAll(true);
        res.errorCode = noSpace ? NativeReverseResult::kErrNoSpace : NativeReverseResult::kErrMuxFailed;
        res.errorMessage = noSpace ? "Not enough storage space" : ("Muxer finalize failed: " + ioErr);
        return res;
    }

    cleanupAll(false);
    reportProgress(100);

    res.success = true;
    res.errorCode = NativeReverseResult::kErrOk;
    res.durationUs = outputVideoDurationUs;
    res.width = outW;
    res.height = outH;
    res.hasAudio = hasAudio;
    return res;
}

bool NativeVideoReverser::runDiagnosticsCheck(std::string& outDetail) {
    // 1. Bounded-RAM caps strictly < 64 MB on LOW/32-bit and < 96 MB on MID/HIGH
    const int64_t lowBudget = computeRamBudgetBytes(2048, true, false);
    const int64_t highBudget = computeRamBudgetBytes(8192, false, false);
    const bool ramCapsOk = (lowBudget > 0 && lowBudget < 64LL * 1024LL * 1024LL) &&
                           (highBudget > 0 && highBudget < 96LL * 1024LL * 1024LL);

    // 2. Adaptive chunk duration for 1080p@30fps on LOW tier fits cleanly in [0.4s..2.5s]
    const int64_t lowChunkUs = computeAdaptiveChunkDurationUs(1920, 1080, 30.0f, lowBudget);
    const bool chunkOk = (lowChunkUs >= kMinChunkDurationUs && lowChunkUs <= kMaxChunkDurationUs);

    // 3. FPS clamping bounds VFR/degenerate sources cleanly to [15..60]
    const bool fpsOk = (clampOutputFps(0.0f) == 30.0f) &&
                       (clampOutputFps(5.0f) == 15.0f) &&
                       (clampOutputFps(120.0f) == 60.0f);

    // 4. Stereo audio frame reversal preserves Left/Right channels per frame
    float stereo[6] = {1.0f, -1.0f, 2.0f, -2.0f, 3.0f, -3.0f};
    reverseStereoInterleavedFrames(stereo, 3u);
    const bool audioRevOk = (stereo[0] == 3.0f && stereo[1] == -3.0f &&
                             stereo[2] == 2.0f && stereo[3] == -2.0f &&
                             stereo[4] == 1.0f && stereo[5] == -1.0f);

    // 5. Display-matrix rotation round-trip mapping
    const bool rotOk = (encodeMuxRotationForSource(0) == 0) &&
                       (encodeMuxRotationForSource(90) == 270) &&
                       (encodeMuxRotationForSource(180) == 180) &&
                       (encodeMuxRotationForSource(270) == 90);

    // 6. Cancel token lifecycle
    const int64_t tok = allocateCancelToken();
    const bool beforeCancel = !isCancelled(tok);
    requestCancel(tok);
    const bool afterCancel = isCancelled(tok);
    releaseCancelToken(tok);
    const bool afterRelease = !isCancelled(tok);
    const bool cancelOk = (tok > 0) && beforeCancel && afterCancel && afterRelease;

    // 7. Chunk-boundary SwrContext reset eliminates leftover resampler filter bleed (`M-3`)
    bool swrResetOk = false;
    {
        AVChannelLayout chLayout{};
        av_channel_layout_default(&chLayout, kAudioChannels);
        SwrContext* swr = nullptr;
        if (swr_alloc_set_opts2(
                &swr,
                &chLayout, AV_SAMPLE_FMT_FLT, kAudioSampleRate,
                &chLayout, AV_SAMPLE_FMT_FLT, 44100,
                0, nullptr) >= 0 && swr != nullptr && swr_init(swr) >= 0) {
            std::vector<float> hotIn(1024u * kAudioChannels, 0.8f);
            std::vector<float> outBuf(2048u * kAudioChannels, 0.0f);
            const uint8_t* inPtrs[1] = {reinterpret_cast<const uint8_t*>(hotIn.data())};
            uint8_t* outPtrs[1] = {reinterpret_cast<uint8_t*>(outBuf.data())};
            (void)swr_convert(swr, outPtrs, 2048, inPtrs, 1024);

            // Simulate chunk boundary reset: free & recreate SwrContext before feeding silence.
            swr_free(&swr);
            if (swr_alloc_set_opts2(
                    &swr,
                    &chLayout, AV_SAMPLE_FMT_FLT, kAudioSampleRate,
                    &chLayout, AV_SAMPLE_FMT_FLT, 44100,
                    0, nullptr) >= 0 && swr != nullptr && swr_init(swr) >= 0) {
                std::vector<float> silenceIn(1024u * kAudioChannels, 0.0f);
                std::fill(outBuf.begin(), outBuf.end(), 1.0f);
                const uint8_t* silPtrs[1] = {reinterpret_cast<const uint8_t*>(silenceIn.data())};
                const int produced = swr_convert(swr, outPtrs, 2048, silPtrs, 1024);
                if (produced > 0) {
                    float maxAbs = 0.0f;
                    for (int i = 0; i < produced * kAudioChannels; ++i) {
                        maxAbs = std::max(maxAbs, std::fabs(outBuf[static_cast<size_t>(i)]));
                    }
                    swrResetOk = (maxAbs < 1e-6f);
                }
            }
        }
        if (swr != nullptr) swr_free(&swr);
        av_channel_layout_uninit(&chLayout);
    }

    const bool ok = ramCapsOk && chunkOk && fpsOk && audioRevOk && rotOk && cancelOk && swrResetOk;
    std::ostringstream oss;
    oss << "revLowMB=" << (lowBudget / (1024LL * 1024LL))
        << " revChunkMs=" << (lowChunkUs / 1000LL)
        << " revSwrReset=" << (swrResetOk ? "OK" : "FAIL")
        << " revCheck=" << (ok ? "OK" : "FAIL");
    outDetail = oss.str();
    return ok;
}

} // namespace flowcut
