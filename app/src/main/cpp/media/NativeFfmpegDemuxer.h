#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "codec/NativeDeviceQuirkRegistry.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
}

namespace flowcut {

enum class NativeMediaKind : int32_t {
    Video = 0,
    Audio = 1,
};

/**
 * Unified stream metadata extracted by `NativeFfmpegDemuxer` directly from `libavformat`.
 */
struct NativeDemuxerStreamInfo {
    bool valid = false;

    // Container / timeline duration
    int64_t durationUs = 0;

    // Video stream metadata
    bool hasVideo = false;
    int videoStreamIndex = -1;
    AVCodecID videoCodecId = AV_CODEC_ID_NONE;
    std::string videoCodecName;
    std::string videoMimeType;
    int32_t width = 0;
    int32_t height = 0;
    int32_t rotationDegrees = 0;
    int32_t sarNum = 1;
    int32_t sarDen = 1;
    float avgFps = 0.0f;
    float rFps = 0.0f;
    bool isVfr = false;
    int32_t profile = -1;
    int32_t bitsPerComponent = 8;
    int32_t colorPrimaries = 2;
    int32_t colorTransfer = 2;
    int32_t colorSpace = 2;
    bool isDolbyVision = false;
    int64_t videoStartTimeUs = 0;
    int64_t videoDurationUs = 0;
    std::vector<uint8_t> videoExtradata;
    std::vector<uint8_t> annexBExtradata;

    // Audio stream metadata
    bool hasAudio = false;
    int audioStreamIndex = -1;
    AVCodecID audioCodecId = AV_CODEC_ID_NONE;
    std::string audioCodecName;
    int32_t audioSampleRate = 0;
    int32_t audioChannels = 0;
    int64_t audioStartTimeUs = 0;
    int64_t audioDurationUs = 0;

    [[nodiscard]] NativeStreamColorInfo toColorInfo() const {
        NativeStreamColorInfo c;
        c.mimeType = videoMimeType;
        c.width = width;
        c.height = height;
        c.profile = profile;
        c.bitsPerComponent = bitsPerComponent;
        c.colorPrimaries = colorPrimaries;
        c.colorTransfer = colorTransfer;
        c.colorSpace = colorSpace;
        c.isDolbyVision = isDolbyVision;
        return c;
    }
};

/**
 * RAII FFmpeg `libavformat` + `AVBSFContext` demuxer powering all native media paths.
 *
 * - Supports both file paths AND Android Scoped Storage FDs via custom `AVIOContext` over `::pread`
 *   on an owned `::dup(fd)` (seekable without copying files or perturbing caller FD offsets).
 * - Automatically attaches `h264_mp4toannexb` / `hevc_mp4toannexb` BSF when feeding `AMediaCodec`,
 *   and `aac_adtstoasc` when requested for ADTS AAC streams.
 * - Normalizes timestamps relative to stream `start_time` so MP4 edit lists & non-zero start times
 *   align cleanly to microsecond timeline coordinates.
 */
class NativeFfmpegDemuxer {
public:
    NativeFfmpegDemuxer() = default;
    ~NativeFfmpegDemuxer();

    NativeFfmpegDemuxer(const NativeFfmpegDemuxer&) = delete;
    NativeFfmpegDemuxer& operator=(const NativeFfmpegDemuxer&) = delete;

    /**
     * Opens from an Android file descriptor (`dup()`d internally so caller keeps ownership).
     * [fastProbe] caps probesize/max_analyze_duration for 10-30ms metadata probing.
     */
    bool openFromFd(int fd, int64_t length, bool fastProbe = false);

    /** Opens directly from a filesystem path. */
    bool openFromPath(const std::string& path, bool fastProbe = false);

    /**
     * Selects the active stream (`Video` or `Audio`) and optionally enables Annex-B / ADTS-to-ASC
     * bitstream filtering for hardware `AMediaCodec` consumption.
     */
    bool selectStream(NativeMediaKind kind, bool enableBitstreamFilter);

    /**
     * Microsecond-accurate backward keyframe seek (`AVSEEK_FLAG_BACKWARD`) on the active stream,
     * flushing any active `AVBSFContext` cleanly.
     */
    bool seekToUs(int64_t targetUs);

    /**
     * Reads the next packet for the active stream (applying BSF if enabled).
     * Returns:
     *   1  -> packet populated in [outPacket] with normalized [outPtsUs] and [outIsKeyframe]
     *   0  -> clean EOF
     *  -1  -> fatal error / not open
     */
    int readNextPacket(AVPacket* outPacket, int64_t& outPtsUs, bool& outIsKeyframe);

    void close();

    [[nodiscard]] bool isOpen() const noexcept { return fmtCtx_ != nullptr; }
    [[nodiscard]] AVFormatContext* formatContext() const noexcept { return fmtCtx_; }
    [[nodiscard]] const NativeDemuxerStreamInfo& streamInfo() const noexcept { return info_; }
    [[nodiscard]] int activeStreamIndex() const noexcept { return activeStreamIndex_; }
    [[nodiscard]] AVStream* activeStream() const noexcept;
    [[nodiscard]] const AVCodecParameters* activeCodecParameters() const noexcept;
    [[nodiscard]] const std::vector<uint8_t>& activeCsd() const noexcept { return activeCsd_; }

    /** Maps FFmpeg AVCodecID to Android MediaCodec MIME string. */
    static std::string mimeForVideoCodecId(AVCodecID codecId);

private:
    struct FdAvioState {
        int fd = -1;
        int64_t pos = 0;
        int64_t size = 0;
    };

    static int avioReadPacket(void* opaque, uint8_t* buf, int bufSize);
    static int64_t avioSeek(void* opaque, int64_t offset, int whence);

    bool inspectStreams();
    bool initBitstreamFilterLocked(const char* bsfName, const AVCodecParameters* srcPar);
    void releaseBsf();
    int64_t normalizePtsUs(int64_t rawPts, AVRational timeBase, int64_t startTimeUs) const noexcept;

    AVFormatContext* fmtCtx_ = nullptr;
    AVIOContext* avioCtx_ = nullptr;
    FdAvioState* avioState_ = nullptr;
    AVBSFContext* bsfCtx_ = nullptr;
    AVPacket* rawPacket_ = nullptr;

    NativeDemuxerStreamInfo info_;
    int activeStreamIndex_ = -1;
    int64_t activeStartTimeUs_ = 0;
    bool bsfPendingDrain_ = false;
    std::vector<uint8_t> activeCsd_;
};

} // namespace flowcut
