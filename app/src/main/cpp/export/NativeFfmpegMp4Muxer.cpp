#include "export/NativeFfmpegMp4Muxer.h"

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <cstring>

extern "C" {
#include <libavutil/channel_layout.h>
#include <libavutil/display.h>
#include <libavutil/error.h>
#include <libavutil/mathematics.h>
#include <libavutil/opt.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutNativeMuxer";
constexpr int32_t kVideoTimebaseDen = 90000;

std::string avErrToString(int err) {
    char buf[AV_ERROR_MAX_STRING_SIZE] = {};
    av_strerror(err, buf, sizeof(buf));
    return std::string(buf);
}

void appendUniqueNal(std::vector<std::vector<uint8_t>>& list, const std::vector<uint8_t>& nal) {
    if (nal.empty()) return;
    for (const auto& existing : list) {
        if (existing == nal) return;
    }
    list.push_back(nal);
}

bool isAlreadyAvccOrHvcc(const uint8_t* data, size_t size) noexcept {
    if (data == nullptr || size < 7) return false;
    if (data[0] == 0x00 && data[1] == 0x00 &&
        (data[2] == 0x01 || (data[2] == 0x00 && data[3] == 0x01))) {
        return false;
    }
    return data[0] == 0x01;
}

} // namespace

NativeFfmpegMp4Muxer::~NativeFfmpegMp4Muxer() {
    if (fmtCtx_ != nullptr && !finalized_) {
        abortAndCleanup();
    } else {
        closeHandlesOnly();
    }
}

bool NativeFfmpegMp4Muxer::open(const NativeExportConfig& config, std::string& outError) {
    abortAndCleanup();
    config_ = config;
    outError.clear();

    if (config_.outputPath.empty() || config_.width <= 0 || config_.height <= 0 || config_.fps <= 0) {
        outError = "Invalid MP4 muxer configuration";
        return false;
    }

    int err = avformat_alloc_output_context2(&fmtCtx_, nullptr, "mp4", config_.outputPath.c_str());
    if (err < 0 || fmtCtx_ == nullptr) {
        outError = "avformat_alloc_output_context2(mp4) failed: " + avErrToString(err);
        closeHandlesOnly();
        return false;
    }

    // 1. Video stream
    videoStream_ = avformat_new_stream(fmtCtx_, nullptr);
    if (videoStream_ == nullptr) {
        outError = "Failed to create MP4 video stream";
        closeHandlesOnly();
        return false;
    }
    videoStream_->id = 0;
    videoStream_->time_base = AVRational{1, kVideoTimebaseDen};
    videoStream_->avg_frame_rate = AVRational{config_.fps, 1};
    videoStream_->r_frame_rate = AVRational{config_.fps, 1};

    AVCodecParameters* vpar = videoStream_->codecpar;
    vpar->codec_type = AVMEDIA_TYPE_VIDEO;
    vpar->codec_id = (config_.videoCodec == NativeExportVideoCodec::HEVC)
        ? AV_CODEC_ID_HEVC
        : AV_CODEC_ID_H264;
    vpar->codec_tag = (config_.videoCodec == NativeExportVideoCodec::HEVC)
        ? MKTAG('h', 'v', 'c', '1')
        : MKTAG('a', 'v', 'c', '1');
    vpar->width = config_.width;
    vpar->height = config_.height;
    vpar->format = AV_PIX_FMT_YUV420P;
    vpar->bit_rate = config_.videoBitrateBps;
    vpar->color_range = AVCOL_RANGE_MPEG;
    vpar->color_primaries = AVCOL_PRI_BT709;
    vpar->color_trc = AVCOL_TRC_BT709;
    vpar->color_space = AVCOL_SPC_BT709;
    vpar->sample_aspect_ratio = AVRational{1, 1};

    // Attach ISO/IEC 14496-12 display rotation matrix if encoding rotated (e.g. portrait 4K on landscape HW).
    const int32_t normRot = ((config_.encodeRotationDegrees % 360) + 360) % 360;
    if (normRot != 0) {
        AVPacketSideData* sd = av_packet_side_data_new(
            &vpar->coded_side_data,
            &vpar->nb_coded_side_data,
            AV_PKT_DATA_DISPLAYMATRIX,
            9 * sizeof(int32_t),
            0
        );
        if (sd != nullptr && sd->data != nullptr) {
            auto* matrix = reinterpret_cast<int32_t*>(sd->data);
            av_display_rotation_set(matrix, static_cast<double>(normRot));
        }
    }

    // 2. Optional AAC audio stream
    if (config_.enableAudio) {
        audioStream_ = avformat_new_stream(fmtCtx_, nullptr);
        if (audioStream_ == nullptr) {
            outError = "Failed to create MP4 audio stream";
            closeHandlesOnly();
            return false;
        }
        audioStream_->id = 1;
        const int32_t sr = (config_.audioSampleRate > 0) ? config_.audioSampleRate : 48000;
        const int32_t ch = (config_.audioChannels > 0) ? config_.audioChannels : 2;
        audioStream_->time_base = AVRational{1, sr};

        AVCodecParameters* apar = audioStream_->codecpar;
        apar->codec_type = AVMEDIA_TYPE_AUDIO;
        apar->codec_id = AV_CODEC_ID_AAC;
        apar->codec_tag = 0;
        apar->sample_rate = sr;
        av_channel_layout_default(&apar->ch_layout, ch);
        apar->bit_rate = (config_.audioBitrateBps > 0) ? config_.audioBitrateBps : 192000;
        apar->frame_size = 1024;
    } else {
        audioConfigReady_ = true;
    }

    if ((fmtCtx_->oformat->flags & AVFMT_NOFILE) == 0) {
        err = avio_open(&fmtCtx_->pb, config_.outputPath.c_str(), AVIO_FLAG_WRITE);
        if (err < 0) {
            outError = "avio_open failed for output MP4: " + avErrToString(err);
            closeHandlesOnly();
            return false;
        }
    }

    finalized_ = false;
    headerWritten_ = false;
    videoConfigReady_ = false;
    videoPacketCount_ = 0;
    audioPacketCount_ = 0;
    lastVideoPtsTicks_ = -1;
    lastAudioPtsTicks_ = -1;
    return true;
}

bool NativeFfmpegMp4Muxer::isAnnexB(const uint8_t* data, size_t size) noexcept {
    if (data == nullptr || size < 3) return false;
    if (data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x01) return true;
    if (size >= 4 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x00 && data[3] == 0x01) {
        return true;
    }
    return false;
}

std::vector<std::vector<uint8_t>> NativeFfmpegMp4Muxer::splitAnnexBNalus(
    const uint8_t* data,
    size_t size
) {
    std::vector<std::vector<uint8_t>> nalus;
    if (data == nullptr || size == 0) return nalus;

    auto findStartCode = [&](size_t from, size_t& outPos, size_t& outLen) -> bool {
        for (size_t i = from; i + 2 < size; ++i) {
            if (data[i] == 0x00 && data[i + 1] == 0x00) {
                if (data[i + 2] == 0x01) {
                    outPos = i;
                    outLen = 3;
                    return true;
                }
                if (i + 3 < size && data[i + 2] == 0x00 && data[i + 3] == 0x01) {
                    outPos = i;
                    outLen = 4;
                    return true;
                }
            }
        }
        return false;
    };

    size_t scPos = 0;
    size_t scLen = 0;
    if (!findStartCode(0, scPos, scLen)) {
        // Treat entire buffer as a single raw NAL unit
        nalus.emplace_back(data, data + size);
        return nalus;
    }

    while (scPos + scLen <= size) {
        const size_t nalStart = scPos + scLen;
        size_t nextPos = 0;
        size_t nextLen = 0;
        const bool hasNext = findStartCode(nalStart, nextPos, nextLen);
        size_t nalEnd = hasNext ? nextPos : size;
        // Trim trailing zero padding bytes immediately preceding the next start code
        while (nalEnd > nalStart && data[nalEnd - 1] == 0x00 && hasNext) {
            --nalEnd;
        }
        if (nalEnd > nalStart) {
            nalus.emplace_back(data + nalStart, data + nalEnd);
        }
        if (!hasNext) break;
        scPos = nextPos;
        scLen = nextLen;
    }

    return nalus;
}

bool NativeFfmpegMp4Muxer::buildAvccExtradata(
    const std::vector<std::vector<uint8_t>>& spsList,
    const std::vector<std::vector<uint8_t>>& ppsList,
    std::vector<uint8_t>& outAvcc
) {
    outAvcc.clear();
    if (spsList.empty() || ppsList.empty()) return false;
    const auto& sps0 = spsList.front();
    if (sps0.size() < 4) return false;

    outAvcc.reserve(64);
    outAvcc.push_back(0x01);       // configurationVersion
    outAvcc.push_back(sps0[1]);    // AVCProfileIndication
    outAvcc.push_back(sps0[2]);    // profile_compatibility
    outAvcc.push_back(sps0[3]);    // AVCLevelIndication
    outAvcc.push_back(0xFF);       // 6 reserved '1' bits + lengthSizeMinusOne (3 => 4-byte NAL length)

    const size_t numSps = std::min<size_t>(spsList.size(), 31);
    outAvcc.push_back(static_cast<uint8_t>(0xE0u | (numSps & 0x1Fu)));
    for (size_t i = 0; i < numSps; ++i) {
        const auto& sps = spsList[i];
        if (sps.size() > 0xFFFFu) return false;
        outAvcc.push_back(static_cast<uint8_t>((sps.size() >> 8) & 0xFFu));
        outAvcc.push_back(static_cast<uint8_t>(sps.size() & 0xFFu));
        outAvcc.insert(outAvcc.end(), sps.begin(), sps.end());
    }

    const size_t numPps = std::min<size_t>(ppsList.size(), 255);
    outAvcc.push_back(static_cast<uint8_t>(numPps & 0xFFu));
    for (size_t i = 0; i < numPps; ++i) {
        const auto& pps = ppsList[i];
        if (pps.size() > 0xFFFFu) return false;
        outAvcc.push_back(static_cast<uint8_t>((pps.size() >> 8) & 0xFFu));
        outAvcc.push_back(static_cast<uint8_t>(pps.size() & 0xFFu));
        outAvcc.insert(outAvcc.end(), pps.begin(), pps.end());
    }

    return true;
}

bool NativeFfmpegMp4Muxer::buildHvccExtradata(
    const std::vector<std::vector<uint8_t>>& vpsList,
    const std::vector<std::vector<uint8_t>>& spsList,
    const std::vector<std::vector<uint8_t>>& ppsList,
    std::vector<uint8_t>& outHvcc
) {
    outHvcc.clear();
    if (vpsList.empty() || spsList.empty() || ppsList.empty()) return false;

    // ISO/IEC 14496-15 HEVCDecoderConfigurationRecord (23-byte fixed header + 3 arrays: VPS, SPS, PPS).
    // FFmpeg's movenc.c parses the array entries directly and fills profile/tier/level cleanly.
    outHvcc.reserve(128);
    outHvcc.push_back(0x01);       // configurationVersion
    outHvcc.push_back(0x01);       // general_profile_space(0) | tier(0) | profile_idc(1 = Main)
    // general_profile_compatibility_flags (4 bytes)
    outHvcc.push_back(0x60); outHvcc.push_back(0x00); outHvcc.push_back(0x00); outHvcc.push_back(0x00);
    // general_constraint_indicator_flags (6 bytes)
    outHvcc.push_back(0x90); outHvcc.push_back(0x00); outHvcc.push_back(0x00);
    outHvcc.push_back(0x00); outHvcc.push_back(0x00); outHvcc.push_back(0x00);
    outHvcc.push_back(120);        // general_level_idc (4.0 = 120)
    outHvcc.push_back(0xF0); outHvcc.push_back(0x00); // min_spatial_segmentation_idc
    outHvcc.push_back(0xFC);       // parallelismType
    outHvcc.push_back(0xFD);       // chromaFormat (1 = 4:2:0)
    outHvcc.push_back(0xF8);       // bitDepthLumaMinus8 (0 => 8-bit)
    outHvcc.push_back(0xF8);       // bitDepthChromaMinus8 (0 => 8-bit)
    outHvcc.push_back(0x00); outHvcc.push_back(0x00); // avgFrameRate
    outHvcc.push_back(0x0F);       // constantFrameRate(0)|numTemporalLayers(1)|temporalIdNested(1)|lengthSizeMinusOne(3)
    outHvcc.push_back(0x03);       // numOfArrays = 3 (VPS=32, SPS=33, PPS=34)

    auto writeArray = [&](uint8_t nalType, const std::vector<std::vector<uint8_t>>& list) -> bool {
        outHvcc.push_back(static_cast<uint8_t>(0x80u | (nalType & 0x3Fu))); // array_completeness=1
        const uint16_t count = static_cast<uint16_t>(std::min<size_t>(list.size(), 65535));
        outHvcc.push_back(static_cast<uint8_t>((count >> 8) & 0xFFu));
        outHvcc.push_back(static_cast<uint8_t>(count & 0xFFu));
        for (uint16_t i = 0; i < count; ++i) {
            const auto& nal = list[i];
            if (nal.size() > 0xFFFFu) return false;
            outHvcc.push_back(static_cast<uint8_t>((nal.size() >> 8) & 0xFFu));
            outHvcc.push_back(static_cast<uint8_t>(nal.size() & 0xFFu));
            outHvcc.insert(outHvcc.end(), nal.begin(), nal.end());
        }
        return true;
    };

    if (!writeArray(32u, vpsList)) return false;
    if (!writeArray(33u, spsList)) return false;
    if (!writeArray(34u, ppsList)) return false;
    return true;
}

bool NativeFfmpegMp4Muxer::setVideoCodecConfig(
    const uint8_t* csd0,
    size_t csd0Size,
    const uint8_t* csd1,
    size_t csd1Size
) {
    if (videoStream_ == nullptr || headerWritten_) {
        return videoConfigReady_;
    }

    // Fast path: already ISO/IEC 14496-15 AVCC or HVCC record
    if (csd0 != nullptr && csd0Size >= 7 && csd1 == nullptr && isAlreadyAvccOrHvcc(csd0, csd0Size)) {
        videoExtradata_.assign(csd0, csd0 + csd0Size);
        videoConfigReady_ = true;
        return true;
    }

    auto ingestBuffer = [&](const uint8_t* buf, size_t len) {
        if (buf == nullptr || len == 0) return;
        const auto nalus = splitAnnexBNalus(buf, len);
        for (const auto& nal : nalus) {
            if (nal.empty()) continue;
            if (config_.videoCodec == NativeExportVideoCodec::HEVC) {
                if (nal.size() < 2) continue;
                const uint8_t nalType = static_cast<uint8_t>((nal[0] >> 1) & 0x3Fu);
                if (nalType == 32u) appendUniqueNal(collectedVps_, nal);
                else if (nalType == 33u) appendUniqueNal(collectedSps_, nal);
                else if (nalType == 34u) appendUniqueNal(collectedPps_, nal);
            } else {
                const uint8_t nalType = static_cast<uint8_t>(nal[0] & 0x1Fu);
                if (nalType == 7u) appendUniqueNal(collectedSps_, nal);
                else if (nalType == 8u) appendUniqueNal(collectedPps_, nal);
            }
        }
    };

    ingestBuffer(csd0, csd0Size);
    ingestBuffer(csd1, csd1Size);

    std::vector<uint8_t> record;
    bool built = false;
    if (config_.videoCodec == NativeExportVideoCodec::HEVC) {
        built = buildHvccExtradata(collectedVps_, collectedSps_, collectedPps_, record);
    } else {
        built = buildAvccExtradata(collectedSps_, collectedPps_, record);
    }

    if (built && !record.empty()) {
        videoExtradata_ = std::move(record);
        videoConfigReady_ = true;
    }
    return videoConfigReady_;
}

bool NativeFfmpegMp4Muxer::setAudioCodecConfig(const uint8_t* extradata, size_t extradataSize) {
    if (!config_.enableAudio || audioStream_ == nullptr) {
        audioConfigReady_ = true;
        return true;
    }
    if (headerWritten_) {
        return audioConfigReady_;
    }
    if (extradata != nullptr && extradataSize > 0) {
        audioExtradata_.assign(extradata, extradata + extradataSize);
        audioConfigReady_ = true;
    }
    return audioConfigReady_;
}

std::vector<uint8_t> NativeFfmpegMp4Muxer::convertVideoPayloadToMp4Nals(
    const uint8_t* data,
    size_t size,
    NativeExportVideoCodec codec,
    bool& outHasVclNal
) {
    outHasVclNal = false;
    std::vector<uint8_t> out;
    if (data == nullptr || size == 0) return out;

    if (!isAnnexB(data, size)) {
        // Already 4-byte length-prefixed MP4 format
        out.assign(data, data + size);
        outHasVclNal = (size > 4);
        return out;
    }

    const auto nalus = splitAnnexBNalus(data, size);
    out.reserve(size + nalus.size() * 4);
    for (const auto& nal : nalus) {
        if (nal.empty()) continue;
        if (codec == NativeExportVideoCodec::HEVC) {
            if (nal.size() < 2) continue;
            const uint8_t nalType = static_cast<uint8_t>((nal[0] >> 1) & 0x3Fu);
            // Skip parameter sets already stored in hvcC extradata
            if (nalType == 32u || nalType == 33u || nalType == 34u) continue;
            if (nalType <= 31u) outHasVclNal = true;
        } else {
            const uint8_t nalType = static_cast<uint8_t>(nal[0] & 0x1Fu);
            // Skip parameter sets already stored in avcC extradata
            if (nalType == 7u || nalType == 8u) continue;
            if (nalType >= 1u && nalType <= 5u) outHasVclNal = true;
        }
        const uint32_t len = static_cast<uint32_t>(nal.size());
        out.push_back(static_cast<uint8_t>((len >> 24) & 0xFFu));
        out.push_back(static_cast<uint8_t>((len >> 16) & 0xFFu));
        out.push_back(static_cast<uint8_t>((len >> 8) & 0xFFu));
        out.push_back(static_cast<uint8_t>(len & 0xFFu));
        out.insert(out.end(), nal.begin(), nal.end());
    }
    return out;
}

bool NativeFfmpegMp4Muxer::tryWriteHeader(std::string& outError) {
    if (headerWritten_) return true;
    if (!videoConfigReady_ || !audioConfigReady_ || fmtCtx_ == nullptr || videoStream_ == nullptr) {
        return true; // Still waiting for codec config; caller will buffer packet
    }

    auto assignExtradata = [](AVCodecParameters* par, const std::vector<uint8_t>& src) -> bool {
        if (par == nullptr || src.empty()) return true;
        if (par->extradata != nullptr) {
            av_freep(&par->extradata);
            par->extradata_size = 0;
        }
        auto* buf = static_cast<uint8_t*>(av_mallocz(src.size() + AV_INPUT_BUFFER_PADDING_SIZE));
        if (buf == nullptr) return false;
        std::memcpy(buf, src.data(), src.size());
        par->extradata = buf;
        par->extradata_size = static_cast<int>(src.size());
        return true;
    };

    if (!assignExtradata(videoStream_->codecpar, videoExtradata_)) {
        outError = "Failed to allocate MP4 video extradata";
        return false;
    }
    if (audioStream_ != nullptr && !audioExtradata_.empty()) {
        if (!assignExtradata(audioStream_->codecpar, audioExtradata_)) {
            outError = "Failed to allocate MP4 audio extradata";
            return false;
        }
    }

    AVDictionary* opts = nullptr;
    av_dict_set(&opts, "movflags", "+faststart", 0);
    int err = avformat_write_header(fmtCtx_, &opts);
    av_dict_free(&opts);

    if (err < 0) {
        // Fallback retry without +faststart on unusual filesystem / low-temp-space conditions
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "avformat_write_header(+faststart) failed (%s); retrying default movflags",
            avErrToString(err).c_str()
        );
        err = avformat_write_header(fmtCtx_, nullptr);
        if (err < 0) {
            outError = "avformat_write_header failed: " + avErrToString(err);
            return false;
        }
    }

    headerWritten_ = true;
    return flushBufferedPackets(outError);
}

bool NativeFfmpegMp4Muxer::flushBufferedPackets(std::string& outError) {
    for (const auto& pkt : pendingPackets_) {
        if (!writePacketImmediate(pkt, outError)) {
            return false;
        }
    }
    pendingPackets_.clear();
    return true;
}

bool NativeFfmpegMp4Muxer::writePacketImmediate(const BufferedPacket& bp, std::string& outError) {
    if (fmtCtx_ == nullptr || !headerWritten_) {
        outError = "Muxer header not initialized";
        return false;
    }
    AVStream* st = bp.isVideo ? videoStream_ : audioStream_;
    if (st == nullptr || bp.data.empty()) return true;

    AVPacket* pkt = av_packet_alloc();
    if (pkt == nullptr) {
        outError = "av_packet_alloc failed";
        return false;
    }

    int err = av_new_packet(pkt, static_cast<int>(bp.data.size()));
    if (err < 0) {
        av_packet_free(&pkt);
        outError = "av_new_packet failed: " + avErrToString(err);
        return false;
    }
    std::memcpy(pkt->data, bp.data.data(), bp.data.size());
    pkt->stream_index = st->index;

    int64_t ptsTicks = av_rescale_q(
        std::max<int64_t>(0, bp.ptsUs),
        AVRational{1, 1000000},
        st->time_base
    );

    if (bp.isVideo) {
        if (lastVideoPtsTicks_ >= 0 && ptsTicks <= lastVideoPtsTicks_) {
            ptsTicks = lastVideoPtsTicks_ + 1;
        }
        lastVideoPtsTicks_ = ptsTicks;
        const int64_t frameDurTicks = std::max<int64_t>(
            1,
            av_rescale_q(1000000LL / std::max<int32_t>(1, config_.fps), AVRational{1, 1000000}, st->time_base)
        );
        pkt->pts = ptsTicks;
        pkt->dts = ptsTicks;
        pkt->duration = frameDurTicks;
        if (bp.isKeyframe) {
            pkt->flags |= AV_PKT_FLAG_KEY;
        }
    } else {
        if (lastAudioPtsTicks_ >= 0 && ptsTicks <= lastAudioPtsTicks_) {
            ptsTicks = lastAudioPtsTicks_ + 1;
        }
        lastAudioPtsTicks_ = ptsTicks;
        pkt->pts = ptsTicks;
        pkt->dts = ptsTicks;
        pkt->duration = (bp.durationUs > 0)
            ? std::max<int64_t>(1, av_rescale_q(bp.durationUs, AVRational{1, 1000000}, st->time_base))
            : 1024;
        pkt->flags |= AV_PKT_FLAG_KEY;
    }

    err = av_interleaved_write_frame(fmtCtx_, pkt);
    av_packet_free(&pkt);

    if (err < 0) {
        outError = "av_interleaved_write_frame failed: " + avErrToString(err);
        return false;
    }

    if (bp.isVideo) {
        ++videoPacketCount_;
    } else {
        ++audioPacketCount_;
    }
    return true;
}

bool NativeFfmpegMp4Muxer::writeVideoPacket(
    const uint8_t* data,
    size_t size,
    int64_t ptsUs,
    bool isKeyframe,
    std::string& outError
) {
    if (fmtCtx_ == nullptr || videoStream_ == nullptr) {
        outError = "Muxer not open";
        return false;
    }
    if (data == nullptr || size == 0) return true;

    // Extract inline SPS/PPS/VPS if encoder prepended them to an IDR frame before CSD was ready
    if (!videoConfigReady_ && isAnnexB(data, size)) {
        setVideoCodecConfig(data, size, nullptr, 0);
    }

    bool hasVclNal = false;
    std::vector<uint8_t> mp4Payload = convertVideoPayloadToMp4Nals(data, size, config_.videoCodec, hasVclNal);
    if (mp4Payload.empty() || !hasVclNal) {
        // Pure parameter-set packet; already captured into extradata
        return true;
    }

    BufferedPacket bp;
    bp.isVideo = true;
    bp.data = std::move(mp4Payload);
    bp.ptsUs = ptsUs;
    bp.isKeyframe = isKeyframe;

    if (!headerWritten_) {
        if (!tryWriteHeader(outError)) {
            return false;
        }
    }

    if (!headerWritten_) {
        pendingPackets_.push_back(std::move(bp));
        return true;
    }

    return writePacketImmediate(bp, outError);
}

bool NativeFfmpegMp4Muxer::writeAudioPacket(
    const uint8_t* data,
    size_t size,
    int64_t ptsUs,
    int64_t durationUs,
    std::string& outError
) {
    if (!config_.enableAudio || audioStream_ == nullptr) return true;
    if (fmtCtx_ == nullptr) {
        outError = "Muxer not open";
        return false;
    }
    if (data == nullptr || size == 0) return true;

    BufferedPacket bp;
    bp.isVideo = false;
    bp.data.assign(data, data + size);
    bp.ptsUs = ptsUs;
    bp.durationUs = durationUs;
    bp.isKeyframe = true;

    if (!headerWritten_) {
        if (!tryWriteHeader(outError)) {
            return false;
        }
    }

    if (!headerWritten_) {
        pendingPackets_.push_back(std::move(bp));
        return true;
    }

    return writePacketImmediate(bp, outError);
}

bool NativeFfmpegMp4Muxer::finalize(std::string& outError) {
    if (fmtCtx_ == nullptr) {
        outError = "Muxer not open";
        return false;
    }
    if (finalized_) return true;

    if (!headerWritten_) {
        if (!tryWriteHeader(outError)) {
            abortAndCleanup();
            return false;
        }
        if (!headerWritten_) {
            outError = "Encoder finished without producing valid codec config data";
            abortAndCleanup();
            return false;
        }
    }

    const int err = av_write_trailer(fmtCtx_);
    closeHandlesOnly();
    if (err < 0) {
        outError = "av_write_trailer failed: " + avErrToString(err);
        if (!config_.outputPath.empty()) {
            ::unlink(config_.outputPath.c_str());
        }
        return false;
    }

    finalized_ = true;
    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Finalized MP4 '%s' (videoPkts=%lld, audioPkts=%lld, rot=%d)",
        config_.outputPath.c_str(),
        static_cast<long long>(videoPacketCount_),
        static_cast<long long>(audioPacketCount_),
        config_.encodeRotationDegrees
    );
    return true;
}

void NativeFfmpegMp4Muxer::closeHandlesOnly() {
    if (fmtCtx_ != nullptr) {
        if (fmtCtx_->pb != nullptr && (fmtCtx_->oformat->flags & AVFMT_NOFILE) == 0) {
            avio_closep(&fmtCtx_->pb);
        }
        avformat_free_context(fmtCtx_);
        fmtCtx_ = nullptr;
    }
    videoStream_ = nullptr;
    audioStream_ = nullptr;
    pendingPackets_.clear();
    collectedVps_.clear();
    collectedSps_.clear();
    collectedPps_.clear();
    videoExtradata_.clear();
    audioExtradata_.clear();
}

void NativeFfmpegMp4Muxer::abortAndCleanup() {
    const std::string pathToRemove = config_.outputPath;
    const bool hadOpenCtx = (fmtCtx_ != nullptr);
    closeHandlesOnly();
    headerWritten_ = false;
    videoConfigReady_ = false;
    audioConfigReady_ = false;
    if (hadOpenCtx && !finalized_ && !pathToRemove.empty()) {
        ::unlink(pathToRemove.c_str());
    }
}

} // namespace flowcut
