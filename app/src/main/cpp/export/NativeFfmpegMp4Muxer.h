#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "export/NativeExportConfig.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
}

namespace flowcut {

/**
 * Production FFmpeg `libavformat` MP4 muxer for Phase 4 Native Offline Export.
 *
 * Responsibilities:
 *  - Opens an MP4 output container (`avformat_alloc_output_context2(..., "mp4", ...)`).
 *  - Configures H.264 (AVC) or H.265 (HEVC) video stream + optional AAC audio stream (48kHz stereo).
 *  - Parses Annex-B `AMediaCodec` codec-config data (`csd-0` / `csd-1` / `BUFFER_FLAG_CODEC_CONFIG`)
 *    into standards-compliant ISO/IEC 14496-15 `avcC` (H.264) or `hvcC` (H.265) extradata records,
 *    and converts every encoded Annex-B video packet to 4-byte length-prefixed MP4 NAL units.
 *  - Writes `AV_PKT_DATA_DISPLAYMATRIX` rotation metadata when `encodeRotationDegrees != 0`.
 *  - Enables `movflags=+faststart` (with safe retry fallback if storage is tight).
 *  - Defers `avformat_write_header` until video (and audio, if enabled) CSD extradata are ready,
 *    buffering any early packets so timestamps and interleaving stay strictly monotonic.
 *  - Guarantees RAII cleanup and partial-file removal on cancel or failure.
 */
class NativeFfmpegMp4Muxer {
public:
    NativeFfmpegMp4Muxer() = default;
    ~NativeFfmpegMp4Muxer();

    NativeFfmpegMp4Muxer(const NativeFfmpegMp4Muxer&) = delete;
    NativeFfmpegMp4Muxer& operator=(const NativeFfmpegMp4Muxer&) = delete;

    bool open(const NativeExportConfig& config, std::string& outError);

    /**
     * Supplies codec-specific config data from `AMediaCodec` (`csd-0`, optional `csd-1`, or
     * `AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG` payload). Safe to call multiple times; builds valid
     * `avcC` / `hvcC` extradata once all required parameter sets are available.
     */
    bool setVideoCodecConfig(
        const uint8_t* csd0,
        size_t csd0Size,
        const uint8_t* csd1 = nullptr,
        size_t csd1Size = 0
    );

    /**
     * Supplies AudioSpecificConfig (`extradata`) and AAC encoder priming delay (`initial_padding`,
     * typically 1024 samples) from the FFmpeg AAC encoder before writing the MP4 header.
     */
    bool setAudioCodecConfig(
        const uint8_t* extradata,
        size_t extradataSize,
        int32_t initialPaddingSamples = 0
    );

    /**
     * Writes an encoded H.264/HEVC video packet (Annex-B or AVCC/HVCC) with microsecond PTS.
     * Automatically converts Annex-B start codes into 4-byte length-prefixed MP4 NAL units.
     */
    bool writeVideoPacket(
        const uint8_t* data,
        size_t size,
        int64_t ptsUs,
        bool isKeyframe,
        std::string& outError
    );

    /**
     * Writes an encoded raw AAC frame packet with microsecond PTS & duration.
     */
    bool writeAudioPacket(
        const uint8_t* data,
        size_t size,
        int64_t ptsUs,
        int64_t durationUs,
        std::string& outError
    );

    /** Writes MP4 trailer (`moov` atom, moving to front under `+faststart`) and closes file cleanly. */
    bool finalize(std::string& outError);

    /** Immediately closes FFmpeg handles and deletes any incomplete partial output file. */
    void abortAndCleanup();

    [[nodiscard]] bool isOpen() const noexcept { return fmtCtx_ != nullptr; }
    [[nodiscard]] bool headerWritten() const noexcept { return headerWritten_; }
    [[nodiscard]] int64_t videoPacketsWritten() const noexcept { return videoPacketCount_; }
    [[nodiscard]] int64_t audioPacketsWritten() const noexcept { return audioPacketCount_; }
    [[nodiscard]] int64_t videoMuxUs() const noexcept { return videoMuxUs_; }
    [[nodiscard]] int64_t audioMuxUs() const noexcept { return audioMuxUs_; }
    [[nodiscard]] int64_t finalizeMuxUs() const noexcept { return finalizeMuxUs_; }
    [[nodiscard]] int64_t totalMuxUs() const noexcept { return videoMuxUs_ + audioMuxUs_ + finalizeMuxUs_; }

private:
    struct BufferedPacket {
        bool isVideo = true;
        std::vector<uint8_t> data;
        int64_t ptsUs = 0;
        int64_t durationUs = 0;
        bool isKeyframe = false;
    };

    bool tryWriteHeader(std::string& outError);
    bool flushBufferedPackets(std::string& outError);
    bool writePacketImmediate(
        bool isVideo,
        const uint8_t* data,
        size_t size,
        int64_t ptsUs,
        int64_t durationUs,
        bool isKeyframe,
        std::string& outError
    );
    void closeHandlesOnly();

    static bool isAnnexB(const uint8_t* data, size_t size) noexcept;
    static std::vector<std::vector<uint8_t>> splitAnnexBNalus(const uint8_t* data, size_t size);
    static bool buildAvccExtradata(
        const std::vector<std::vector<uint8_t>>& spsList,
        const std::vector<std::vector<uint8_t>>& ppsList,
        std::vector<uint8_t>& outAvcc
    );
    static bool buildHvccExtradata(
        const std::vector<std::vector<uint8_t>>& vpsList,
        const std::vector<std::vector<uint8_t>>& spsList,
        const std::vector<std::vector<uint8_t>>& ppsList,
        std::vector<uint8_t>& outHvcc
    );
    static void convertVideoPayloadToMp4NalsInto(
        const uint8_t* data,
        size_t size,
        NativeExportVideoCodec codec,
        std::vector<uint8_t>& outBuf,
        bool& outHasVclNal
    );

    NativeExportConfig config_;
    AVFormatContext* fmtCtx_ = nullptr;
    AVStream* videoStream_ = nullptr;
    AVStream* audioStream_ = nullptr;
    AVPacket* reusablePacket_ = nullptr;

    bool headerWritten_ = false;
    bool finalized_ = false;
    bool videoConfigReady_ = false;
    bool audioConfigReady_ = false;

    std::vector<std::vector<uint8_t>> collectedVps_;
    std::vector<std::vector<uint8_t>> collectedSps_;
    std::vector<std::vector<uint8_t>> collectedPps_;
    std::vector<uint8_t> videoExtradata_;
    std::vector<uint8_t> audioExtradata_;
    int32_t audioInitialPadding_ = 0;
    std::vector<uint8_t> mp4NalScratch_;

    std::vector<BufferedPacket> pendingPackets_;
    int64_t lastVideoPtsTicks_ = AV_NOPTS_VALUE;
    int64_t lastAudioPtsTicks_ = AV_NOPTS_VALUE;
    int64_t videoPacketCount_ = 0;
    int64_t audioPacketCount_ = 0;
    int64_t videoMuxUs_ = 0;
    int64_t audioMuxUs_ = 0;
    int64_t finalizeMuxUs_ = 0;
};

} // namespace flowcut
