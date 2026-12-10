#include "media/NativeFfmpegDemuxer.h"

#include <android/log.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <limits>

extern "C" {
#include <libavutil/dict.h>
#include <libavutil/display.h>
#include <libavutil/mathematics.h>
#include <libavutil/pixdesc.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutDemuxer";
constexpr int kAvioBufferSize = 32 * 1024;

int32_t normalizeRotation(int32_t degrees) noexcept {
    int32_t norm = ((degrees % 360) + 360) % 360;
    if (norm >= 45 && norm < 135) return 90;
    if (norm >= 135 && norm < 225) return 180;
    if (norm >= 225 && norm < 315) return 270;
    return 0;
}

int64_t resolveFdSize(int fd, int64_t requestedLength) {
    if (requestedLength > 0 && requestedLength < std::numeric_limits<int64_t>::max()) {
        return requestedLength;
    }
    struct stat st {};
    if (::fstat(fd, &st) == 0 && st.st_size > 0) {
        return static_cast<int64_t>(st.st_size);
    }
    const off_t endPos = ::lseek(fd, 0, SEEK_END);
    if (endPos > 0) {
        ::lseek(fd, 0, SEEK_SET);
        return static_cast<int64_t>(endPos);
    }
    return 0;
}

int32_t extractRotationDegrees(const AVStream* st) {
    if (st == nullptr || st->codecpar == nullptr) return 0;

    // 1. FFmpeg 7.x primary path: AV_PKT_DATA_DISPLAYMATRIX in codecpar->coded_side_data
    const AVPacketSideData* sd = av_packet_side_data_get(
        st->codecpar->coded_side_data,
        st->codecpar->nb_coded_side_data,
        AV_PKT_DATA_DISPLAYMATRIX
    );
    if (sd != nullptr && sd->data != nullptr && sd->size >= static_cast<size_t>(9 * sizeof(int32_t))) {
        const auto* matrix = reinterpret_cast<const int32_t*>(sd->data);
        const double theta = -av_display_rotation_get(matrix);
        if (std::isfinite(theta)) {
            return normalizeRotation(static_cast<int32_t>(std::llround(theta)));
        }
    }

    // 2. Fallback: stream metadata "rotate" tag
    if (const AVDictionaryEntry* rotEntry = av_dict_get(st->metadata, "rotate", nullptr, 0)) {
        if (rotEntry->value != nullptr) {
            return normalizeRotation(std::atoi(rotEntry->value));
        }
    }
    return 0;
}

bool isAvccOrHvccExtradata(const uint8_t* data, int size) noexcept {
    // ISO/IEC 14496-15 AVCDecoderConfigurationRecord / HEVCDecoderConfigurationRecord starts with version == 1
    // and does NOT begin with Annex-B start code 0x00 0x00 0x01 or 0x00 0x00 0x00 0x01.
    if (data == nullptr || size < 7) return false;
    if (data[0] == 0x00 && data[1] == 0x00 &&
        (data[2] == 0x01 || (data[2] == 0x00 && data[3] == 0x01))) {
        return false;
    }
    return data[0] == 0x01;
}

} // namespace

NativeFfmpegDemuxer::~NativeFfmpegDemuxer() {
    close();
}

int NativeFfmpegDemuxer::avioReadPacket(void* opaque, uint8_t* buf, int bufSize) {
    auto* state = static_cast<FdAvioState*>(opaque);
    if (state == nullptr || state->fd < 0 || bufSize <= 0) return AVERROR_EOF;
    if (state->size > 0 && state->pos >= state->size) return AVERROR_EOF;
    int64_t toRead = bufSize;
    if (state->size > 0 && state->pos + toRead > state->size) {
        toRead = state->size - state->pos;
    }
    const ssize_t n = ::pread(state->fd, buf, static_cast<size_t>(toRead), static_cast<off_t>(state->pos));
    if (n <= 0) return AVERROR_EOF;
    state->pos += n;
    return static_cast<int>(n);
}

int64_t NativeFfmpegDemuxer::avioSeek(void* opaque, int64_t offset, int whence) {
    auto* state = static_cast<FdAvioState*>(opaque);
    if (state == nullptr || state->fd < 0) return -1;
    if (whence == AVSEEK_SIZE) {
        return (state->size > 0) ? state->size : -1;
    }
    int64_t nextPos = state->pos;
    switch (whence & ~AVSEEK_FORCE) {
        case SEEK_SET:
            nextPos = offset;
            break;
        case SEEK_CUR:
            nextPos = state->pos + offset;
            break;
        case SEEK_END:
            if (state->size <= 0) return -1;
            nextPos = state->size + offset;
            break;
        default:
            return -1;
    }
    if (nextPos < 0) return -1;
    state->pos = nextPos;
    return state->pos;
}

std::string NativeFfmpegDemuxer::mimeForVideoCodecId(AVCodecID codecId) {
    switch (codecId) {
        case AV_CODEC_ID_H264: return "video/avc";
        case AV_CODEC_ID_HEVC: return "video/hevc";
        case AV_CODEC_ID_VP9: return "video/x-vnd.on2.vp9";
        case AV_CODEC_ID_VP8: return "video/x-vnd.on2.vp8";
        case AV_CODEC_ID_MPEG4: return "video/mp4v-es";
        case AV_CODEC_ID_AV1: return "video/av01";
        default: return {};
    }
}

bool NativeFfmpegDemuxer::openFromFd(int fd, int64_t length, bool fastProbe) {
    close();
    if (fd < 0) return false;

    const int dupFd = ::dup(fd);
    if (dupFd < 0) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup(fd=%d) failed", fd);
        return false;
    }

    auto* avioBuf = static_cast<uint8_t*>(av_malloc(kAvioBufferSize));
    if (avioBuf == nullptr) {
        ::close(dupFd);
        return false;
    }

    avioState_ = new FdAvioState();
    avioState_->fd = dupFd;
    avioState_->pos = 0;
    avioState_->size = resolveFdSize(dupFd, length);

    avioCtx_ = avio_alloc_context(
        avioBuf,
        kAvioBufferSize,
        0,
        avioState_,
        &NativeFfmpegDemuxer::avioReadPacket,
        nullptr,
        &NativeFfmpegDemuxer::avioSeek
    );
    if (avioCtx_ == nullptr) {
        av_free(avioBuf);
        close();
        return false;
    }

    fmtCtx_ = avformat_alloc_context();
    if (fmtCtx_ == nullptr) {
        close();
        return false;
    }

    fmtCtx_->pb = avioCtx_;
    fmtCtx_->flags |= AVFMT_FLAG_CUSTOM_IO;
    if (fastProbe) {
        fmtCtx_->probesize = 256 * 1024;
        fmtCtx_->max_analyze_duration = 500000;
    }

    if (avformat_open_input(&fmtCtx_, nullptr, nullptr, nullptr) < 0) {
        fmtCtx_ = nullptr; // avformat_open_input frees fmtCtx on failure
        close();
        return false;
    }

    if (avformat_find_stream_info(fmtCtx_, nullptr) < 0) {
        close();
        return false;
    }

    rawPacket_ = av_packet_alloc();
    if (rawPacket_ == nullptr) {
        close();
        return false;
    }

    return inspectStreams();
}

bool NativeFfmpegDemuxer::openFromPath(const std::string& path, bool fastProbe) {
    close();
    if (path.empty()) return false;

    fmtCtx_ = avformat_alloc_context();
    if (fmtCtx_ == nullptr) return false;

    if (fastProbe) {
        fmtCtx_->probesize = 256 * 1024;
        fmtCtx_->max_analyze_duration = 500000;
    }

    if (avformat_open_input(&fmtCtx_, path.c_str(), nullptr, nullptr) < 0) {
        fmtCtx_ = nullptr;
        close();
        return false;
    }

    if (avformat_find_stream_info(fmtCtx_, nullptr) < 0) {
        close();
        return false;
    }

    rawPacket_ = av_packet_alloc();
    if (rawPacket_ == nullptr) {
        close();
        return false;
    }

    return inspectStreams();
}

bool NativeFfmpegDemuxer::inspectStreams() {
    info_ = NativeDemuxerStreamInfo{};
    if (fmtCtx_ == nullptr) return false;

    if (fmtCtx_->duration != AV_NOPTS_VALUE && fmtCtx_->duration > 0) {
        info_.durationUs = av_rescale_q(fmtCtx_->duration, AV_TIME_BASE_Q, AVRational{1, 1000000});
    }

    const int bestVideo = av_find_best_stream(fmtCtx_, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    if (bestVideo >= 0) {
        AVStream* st = fmtCtx_->streams[bestVideo];
        const AVCodecParameters* par = st->codecpar;
        if (par != nullptr && par->width > 0 && par->height > 0) {
            info_.hasVideo = true;
            info_.videoStreamIndex = bestVideo;
            info_.videoCodecId = par->codec_id;
            const char* name = avcodec_get_name(par->codec_id);
            info_.videoCodecName = (name != nullptr) ? name : "";
            info_.videoMimeType = mimeForVideoCodecId(par->codec_id);
            info_.width = par->width;
            info_.height = par->height;
            info_.rotationDegrees = extractRotationDegrees(st);

            AVRational sar = par->sample_aspect_ratio;
            if (sar.num <= 0 || sar.den <= 0) {
                sar = st->sample_aspect_ratio;
            }
            if (sar.num > 0 && sar.den > 0) {
                info_.sarNum = sar.num;
                info_.sarDen = sar.den;
            }

            if (st->avg_frame_rate.num > 0 && st->avg_frame_rate.den > 0) {
                info_.avgFps = static_cast<float>(av_q2d(st->avg_frame_rate));
            }
            if (st->r_frame_rate.num > 0 && st->r_frame_rate.den > 0) {
                info_.rFps = static_cast<float>(av_q2d(st->r_frame_rate));
            }
            if (info_.avgFps <= 0.0f) {
                info_.avgFps = info_.rFps;
            }
            if (info_.avgFps > 0.0f && info_.rFps > 0.0f) {
                const float ratio = info_.rFps / info_.avgFps;
                info_.isVfr = (ratio > 1.05f || ratio < 0.95f);
            }

            info_.profile = par->profile;
            info_.colorPrimaries = static_cast<int32_t>(par->color_primaries);
            info_.colorTransfer = static_cast<int32_t>(par->color_trc);
            info_.colorSpace = static_cast<int32_t>(par->color_space);

            int32_t bitDepth = 8;
            const auto pixFmt = static_cast<AVPixelFormat>(par->format);
            if (const AVPixFmtDescriptor* desc = av_pix_fmt_desc_get(pixFmt)) {
                if (desc->nb_components > 0 && desc->comp[0].depth > 0) {
                    bitDepth = desc->comp[0].depth;
                }
            }
            if (par->bits_per_raw_sample > bitDepth) {
                bitDepth = par->bits_per_raw_sample;
            }
            info_.bitsPerComponent = bitDepth;

            // Check Dolby Vision side data (DOVI configuration record)
            const AVPacketSideData* dovi = av_packet_side_data_get(
                par->coded_side_data,
                par->nb_coded_side_data,
                AV_PKT_DATA_DOVI_CONF
            );
            info_.isDolbyVision = (dovi != nullptr);

            if (st->start_time != AV_NOPTS_VALUE) {
                info_.videoStartTimeUs = av_rescale_q(st->start_time, st->time_base, AVRational{1, 1000000});
            }
            if (st->duration != AV_NOPTS_VALUE && st->duration > 0) {
                info_.videoDurationUs = av_rescale_q(st->duration, st->time_base, AVRational{1, 1000000});
                if (info_.durationUs <= 0) {
                    info_.durationUs = info_.videoDurationUs;
                }
            } else {
                info_.videoDurationUs = info_.durationUs;
            }
            if (par->extradata != nullptr && par->extradata_size > 0) {
                info_.videoExtradata.assign(par->extradata, par->extradata + par->extradata_size);
            }
        }
    }

    const int bestAudio = av_find_best_stream(fmtCtx_, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
    if (bestAudio >= 0) {
        AVStream* st = fmtCtx_->streams[bestAudio];
        const AVCodecParameters* par = st->codecpar;
        if (par != nullptr) {
            info_.hasAudio = true;
            info_.audioStreamIndex = bestAudio;
            info_.audioCodecId = par->codec_id;
            const char* name = avcodec_get_name(par->codec_id);
            info_.audioCodecName = (name != nullptr) ? name : "";
            info_.audioSampleRate = par->sample_rate;
            info_.audioChannels = par->ch_layout.nb_channels;
            if (st->start_time != AV_NOPTS_VALUE) {
                info_.audioStartTimeUs = av_rescale_q(st->start_time, st->time_base, AVRational{1, 1000000});
            }
            if (st->duration != AV_NOPTS_VALUE && st->duration > 0) {
                info_.audioDurationUs = av_rescale_q(st->duration, st->time_base, AVRational{1, 1000000});
                if (info_.durationUs <= 0) {
                    info_.durationUs = info_.audioDurationUs;
                }
            } else {
                info_.audioDurationUs = info_.durationUs;
            }
        }
    }

    info_.valid = info_.hasVideo || info_.hasAudio;
    return info_.valid;
}

bool NativeFfmpegDemuxer::selectStream(NativeMediaKind kind, bool enableBitstreamFilter) {
    releaseBsf();
    activeCsd_.clear();
    activeStreamIndex_ = -1;
    activeStartTimeUs_ = 0;

    if (fmtCtx_ == nullptr) return false;

    if (kind == NativeMediaKind::Video) {
        if (!info_.hasVideo || info_.videoStreamIndex < 0) return false;
        activeStreamIndex_ = info_.videoStreamIndex;
        activeStartTimeUs_ = info_.videoStartTimeUs;

        const AVCodecParameters* par = fmtCtx_->streams[activeStreamIndex_]->codecpar;
        if (enableBitstreamFilter && par != nullptr) {
            if (par->codec_id == AV_CODEC_ID_H264 && isAvccOrHvccExtradata(par->extradata, par->extradata_size)) {
                if (!initBitstreamFilterLocked("h264_mp4toannexb", par)) {
                    __android_log_print(ANDROID_LOG_WARN, kLogTag, "h264_mp4toannexb BSF init failed");
                }
            } else if (par->codec_id == AV_CODEC_ID_HEVC && isAvccOrHvccExtradata(par->extradata, par->extradata_size)) {
                if (!initBitstreamFilterLocked("hevc_mp4toannexb", par)) {
                    __android_log_print(ANDROID_LOG_WARN, kLogTag, "hevc_mp4toannexb BSF init failed");
                }
            }
        }

        if (bsfCtx_ != nullptr && bsfCtx_->par_out != nullptr &&
            bsfCtx_->par_out->extradata != nullptr && bsfCtx_->par_out->extradata_size > 0) {
            activeCsd_.assign(
                bsfCtx_->par_out->extradata,
                bsfCtx_->par_out->extradata + bsfCtx_->par_out->extradata_size
            );
            info_.annexBExtradata = activeCsd_;
        } else if (par != nullptr && par->extradata != nullptr && par->extradata_size > 0) {
            activeCsd_.assign(par->extradata, par->extradata + par->extradata_size);
        }
        return true;
    }

    // Audio stream selection
    if (!info_.hasAudio || info_.audioStreamIndex < 0) return false;
    activeStreamIndex_ = info_.audioStreamIndex;
    activeStartTimeUs_ = info_.audioStartTimeUs;

    const AVCodecParameters* par = fmtCtx_->streams[activeStreamIndex_]->codecpar;
    if (enableBitstreamFilter && par != nullptr &&
        par->codec_id == AV_CODEC_ID_AAC &&
        (par->extradata == nullptr || par->extradata_size == 0)) {
        // Raw ADTS AAC stream -> convert to ASC for muxers/codecs expecting AudioSpecificConfig
        initBitstreamFilterLocked("aac_adtstoasc", par);
    }
    if (bsfCtx_ != nullptr && bsfCtx_->par_out != nullptr &&
        bsfCtx_->par_out->extradata != nullptr && bsfCtx_->par_out->extradata_size > 0) {
        activeCsd_.assign(
            bsfCtx_->par_out->extradata,
            bsfCtx_->par_out->extradata + bsfCtx_->par_out->extradata_size
        );
    } else if (par != nullptr && par->extradata != nullptr && par->extradata_size > 0) {
        activeCsd_.assign(par->extradata, par->extradata + par->extradata_size);
    }
    return true;
}

bool NativeFfmpegDemuxer::initBitstreamFilterLocked(const char* bsfName, const AVCodecParameters* srcPar) {
    if (bsfName == nullptr || srcPar == nullptr) return false;
    const AVBitStreamFilter* filter = av_bsf_get_by_name(bsfName);
    if (filter == nullptr) return false;

    AVBSFContext* ctx = nullptr;
    if (av_bsf_alloc(filter, &ctx) < 0 || ctx == nullptr) {
        return false;
    }
    if (avcodec_parameters_copy(ctx->par_in, srcPar) < 0) {
        av_bsf_free(&ctx);
        return false;
    }
    if (activeStreamIndex_ >= 0 && fmtCtx_ != nullptr) {
        ctx->time_base_in = fmtCtx_->streams[activeStreamIndex_]->time_base;
    }
    if (av_bsf_init(ctx) < 0) {
        av_bsf_free(&ctx);
        return false;
    }

    bsfCtx_ = ctx;
    bsfPendingDrain_ = false;
    return true;
}

void NativeFfmpegDemuxer::releaseBsf() {
    if (bsfCtx_ != nullptr) {
        av_bsf_free(&bsfCtx_);
        bsfCtx_ = nullptr;
    }
    bsfPendingDrain_ = false;
}

bool NativeFfmpegDemuxer::seekToUs(int64_t targetUs) {
    if (fmtCtx_ == nullptr || activeStreamIndex_ < 0) return false;

    AVStream* st = fmtCtx_->streams[activeStreamIndex_];
    const int64_t safeTargetUs = std::max<int64_t>(0, targetUs);
    const int64_t shiftedUs = safeTargetUs + std::max<int64_t>(0, activeStartTimeUs_);
    const int64_t streamTs = av_rescale_q(shiftedUs, AVRational{1, 1000000}, st->time_base);

    int res = av_seek_frame(fmtCtx_, activeStreamIndex_, streamTs, AVSEEK_FLAG_BACKWARD);
    if (res < 0 && safeTargetUs == 0) {
        res = av_seek_frame(fmtCtx_, activeStreamIndex_, 0, AVSEEK_FLAG_BACKWARD | AVSEEK_FLAG_ANY);
    }
    if (bsfCtx_ != nullptr) {
        av_bsf_flush(bsfCtx_);
        bsfPendingDrain_ = false;
    }
    return res >= 0;
}

int64_t NativeFfmpegDemuxer::normalizePtsUs(
    int64_t rawPts,
    AVRational timeBase,
    int64_t startTimeUs
) const noexcept {
    if (rawPts == AV_NOPTS_VALUE) return 0;
    const int64_t ptsUs = av_rescale_q(rawPts, timeBase, AVRational{1, 1000000});
    if (startTimeUs > 0 && ptsUs >= startTimeUs) {
        return ptsUs - startTimeUs;
    }
    return std::max<int64_t>(0, ptsUs);
}

int NativeFfmpegDemuxer::readNextPacket(
    AVPacket* outPacket,
    int64_t& outPtsUs,
    bool& outIsKeyframe
) {
    if (fmtCtx_ == nullptr || activeStreamIndex_ < 0 || outPacket == nullptr || rawPacket_ == nullptr) {
        return -1;
    }

    AVStream* st = fmtCtx_->streams[activeStreamIndex_];
    const AVRational outTb = (bsfCtx_ != nullptr && bsfCtx_->time_base_out.den > 0)
        ? bsfCtx_->time_base_out
        : st->time_base;

    while (true) {
        // If BSF is active, drain any buffered filtered packet first.
        if (bsfCtx_ != nullptr) {
            const int rec = av_bsf_receive_packet(bsfCtx_, outPacket);
            if (rec == 0) {
                const int64_t rawTs = (outPacket->pts != AV_NOPTS_VALUE) ? outPacket->pts : outPacket->dts;
                outPtsUs = normalizePtsUs(rawTs, outTb, activeStartTimeUs_);
                outIsKeyframe = (outPacket->flags & AV_PKT_FLAG_KEY) != 0;
                return 1;
            }
            if (rec == AVERROR_EOF) {
                return 0;
            }
            if (rec != AVERROR(EAGAIN)) {
                return -1;
            }
            if (bsfPendingDrain_) {
                return 0;
            }
        }

        const int readRes = av_read_frame(fmtCtx_, rawPacket_);
        if (readRes == AVERROR_EOF) {
            if (bsfCtx_ != nullptr && !bsfPendingDrain_) {
                bsfPendingDrain_ = true;
                av_bsf_send_packet(bsfCtx_, nullptr);
                continue;
            }
            return 0;
        }
        if (readRes < 0) {
            return -1;
        }

        if (rawPacket_->stream_index != activeStreamIndex_) {
            av_packet_unref(rawPacket_);
            continue;
        }

        if (bsfCtx_ != nullptr) {
            const int sendRes = av_bsf_send_packet(bsfCtx_, rawPacket_);
            av_packet_unref(rawPacket_);
            if (sendRes < 0) {
                return -1;
            }
            continue;
        }

        av_packet_move_ref(outPacket, rawPacket_);
        const int64_t rawTs = (outPacket->pts != AV_NOPTS_VALUE) ? outPacket->pts : outPacket->dts;
        outPtsUs = normalizePtsUs(rawTs, st->time_base, activeStartTimeUs_);
        outIsKeyframe = (outPacket->flags & AV_PKT_FLAG_KEY) != 0;
        return 1;
    }
}

AVStream* NativeFfmpegDemuxer::activeStream() const noexcept {
    if (fmtCtx_ == nullptr || activeStreamIndex_ < 0 ||
        static_cast<unsigned>(activeStreamIndex_) >= fmtCtx_->nb_streams) {
        return nullptr;
    }
    return fmtCtx_->streams[activeStreamIndex_];
}

const AVCodecParameters* NativeFfmpegDemuxer::activeCodecParameters() const noexcept {
    AVStream* st = activeStream();
    return (st != nullptr) ? st->codecpar : nullptr;
}

void NativeFfmpegDemuxer::close() {
    releaseBsf();
    if (rawPacket_ != nullptr) {
        av_packet_free(&rawPacket_);
        rawPacket_ = nullptr;
    }
    if (fmtCtx_ != nullptr) {
        avformat_close_input(&fmtCtx_);
        fmtCtx_ = nullptr;
    }
    if (avioCtx_ != nullptr) {
        av_freep(&avioCtx_->buffer);
        avio_context_free(&avioCtx_);
        avioCtx_ = nullptr;
    }
    if (avioState_ != nullptr) {
        if (avioState_->fd >= 0) {
            ::close(avioState_->fd);
            avioState_->fd = -1;
        }
        delete avioState_;
        avioState_ = nullptr;
    }
    activeStreamIndex_ = -1;
    activeStartTimeUs_ = 0;
    activeCsd_.clear();
    info_ = NativeDemuxerStreamInfo{};
}

} // namespace flowcut
