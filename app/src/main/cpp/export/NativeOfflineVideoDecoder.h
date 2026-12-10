#pragma once

#include <GLES3/gl3.h>
#include <media/NdkMediaCodec.h>

#include <cstdint>
#include <string>
#include <vector>

#include "media/NativeFfmpegDemuxer.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libswscale/swscale.h>
}

namespace flowcut {

/**
 * Deterministic, frame-exact offline video decoder for Phase 4 Native Export.
 *
 * Architecture:
 *  - Powered by `NativeFfmpegDemuxer` (handles `content://` FDs via `::pread` and filesystem paths).
 *  - On Pass 0 for 8-bit SDR non-quirk streams: uses NDK `AMediaCodec` ByteBuffer decode
 *    (`COLOR_FormatYUV420Flexible` / NV12 / I420 -> `libswscale` -> upright bottom-up RGBA8888 ->
 *    `GL_TEXTURE_2D`) for hardware VPU acceleration with zero Java SurfaceTexture dependency.
 *  - On Pass >= 1, HDR/10-bit/Dolby Vision, single-VPU PiP, or any HW fault: automatically
 *    switches to FFmpeg `libavcodec` + `libswscale` SW decode into the exact same `GL_TEXTURE_2D`.
 *  - Implements frame-exact `ExportDecodePolicy`: NEVER drops frames, holds the exact frame across
 *    slow-motion / VFR / 30->60fps expansion, and flushes+seeks only on backward or >1.5s forward jumps.
 */
class NativeOfflineVideoDecoder {
public:
    NativeOfflineVideoDecoder() = default;
    ~NativeOfflineVideoDecoder();

    NativeOfflineVideoDecoder(const NativeOfflineVideoDecoder&) = delete;
    NativeOfflineVideoDecoder& operator=(const NativeOfflineVideoDecoder&) = delete;

    bool open(
        int fd,
        int64_t fdLength,
        const std::string& fallbackPath,
        bool forceSoftware,
        bool isMainTrack,
        int32_t exportFps
    );

    /**
     * Decodes (or reuses cached exact frame) for [targetSourceUs] and ensures [textureId()] holds
     * the upright bottom-up RGBA8888 `GL_TEXTURE_2D` on the current export GL context.
     */
    bool decodeFrameAtSourceUs(int64_t targetSourceUs);

    /** Releases GL texture (must be called with export EGL context current). */
    void releaseGl();

    /** Closes demuxer, codecs, swscale, and owned buffers. */
    void close();

    [[nodiscard]] bool isOpen() const noexcept { return opened_; }
    [[nodiscard]] bool hasFrame() const noexcept { return hasUploadedFrame_ && glTexId_ != 0u; }
    [[nodiscard]] GLuint textureId() const noexcept { return glTexId_; }
    [[nodiscard]] int32_t displayWidth() const noexcept { return uploadedWidth_; }
    [[nodiscard]] int32_t displayHeight() const noexcept { return uploadedHeight_; }
    [[nodiscard]] bool isUsingHardware() const noexcept { return usingHardware_; }

private:
    bool openHardwareDecoder();
    bool openSoftwareDecoder();
    void closeHardwareDecoder();
    void closeSoftwareDecoder();

    bool stepHardwareToUs(int64_t targetSourceUs);
    bool stepSoftwareToUs(int64_t targetSourceUs);
    bool seekToSourceUs(int64_t targetSourceUs);

    bool uploadRgbaToGl(
        const uint8_t* rgbaTopDown,
        int32_t srcStrideBytes,
        int32_t rawW,
        int32_t rawH,
        int32_t rotationDeg
    );

    bool ensureSwsContext(
        int32_t srcW,
        int32_t srcH,
        AVPixelFormat srcFmt,
        AVColorSpace colorSpace = AVCOL_SPC_UNSPECIFIED,
        AVColorRange colorRange = AVCOL_RANGE_UNSPECIFIED,
        AVColorTransferCharacteristic colorTrc = AVCOL_TRC_UNSPECIFIED
    );
    bool shouldReuseCurrentFrame(int64_t targetSourceUs) const noexcept;
    bool shouldSeekBeforeStep(int64_t targetSourceUs) const noexcept;
    int64_t prerollToleranceUs() const noexcept;

    NativeFfmpegDemuxer demuxer_;
    int ownedFd_ = -1;
    int64_t fdLength_ = -1;
    std::string fallbackPath_;
    bool forceSoftware_ = false;
    bool isMainTrack_ = true;
    int32_t exportFps_ = 30;
    int64_t frameDurationUs_ = 33333;
    int32_t rotationDegrees_ = 0;
    bool opened_ = false;
    bool usingHardware_ = false;
    bool swFallbackAttempted_ = false;

    // Hardware ByteBuffer AMediaCodec state
    AMediaCodec* hwCodec_ = nullptr;
    AVPacket* hwPacket_ = nullptr;
    int32_t hwColorFormat_ = 0;
    int32_t hwStride_ = 0;
    int32_t hwSliceHeight_ = 0;
    int32_t hwCropLeft_ = 0;
    int32_t hwCropTop_ = 0;
    int32_t hwWidth_ = 0;
    int32_t hwHeight_ = 0;

    // Software FFmpeg libavcodec state
    AVCodecContext* swCodecCtx_ = nullptr;
    AVFrame* swFrame_ = nullptr;
    AVPacket* swPacket_ = nullptr;

    // Shared SwsContext + RGBA scratch buffers
    SwsContext* swsCtx_ = nullptr;
    int32_t swsSrcW_ = 0;
    int32_t swsSrcH_ = 0;
    AVPixelFormat swsSrcFmt_ = AV_PIX_FMT_NONE;
    std::vector<uint8_t> rgbaTopDown_;
    std::vector<uint8_t> rgbaBottomUp_;

    // Frame-exact ExportDecodePolicy tracking
    bool inputEos_ = false;
    bool outputEos_ = false;
    int64_t lastDecodedPtsUs_ = -1;
    int64_t lastRequestedTargetUs_ = -1;

    // Export GL thread texture
    GLuint glTexId_ = 0;
    int32_t uploadedWidth_ = 0;
    int32_t uploadedHeight_ = 0;
    bool hasUploadedFrame_ = false;
};

} // namespace flowcut
