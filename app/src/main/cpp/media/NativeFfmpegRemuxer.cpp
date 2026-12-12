#include "media/NativeFfmpegRemuxer.h"

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <deque>
#include <vector>

#include "media/NativeFfmpegDemuxer.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/dict.h>
#include <libavutil/display.h>
#include <libavutil/frame.h>
#include <libavutil/mathematics.h>
#include <libavutil/mem.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutRemuxer";

bool isMp4RemuxAudioCodec(AVCodecID id) noexcept {
    switch (id) {
        case AV_CODEC_ID_AAC:
        case AV_CODEC_ID_MP3:
        case AV_CODEC_ID_OPUS:
        case AV_CODEC_ID_AC3:
        case AV_CODEC_ID_EAC3:
        case AV_CODEC_ID_AMR_NB:
        case AV_CODEC_ID_AMR_WB:
        case AV_CODEC_ID_ALAC:
            return true;
        default:
            return false;
    }
}

bool isM4aStreamCopyCodec(AVCodecID id) noexcept {
    switch (id) {
        case AV_CODEC_ID_AAC:
        case AV_CODEC_ID_MP3:
        case AV_CODEC_ID_ALAC:
            return true;
        default:
            return false;
    }
}

void attachRotationDisplayMatrix(
    AVStream* outVideoStream,
    const AVStream* inVideoStream,
    int32_t orientationHint
) {
    if (outVideoStream == nullptr || outVideoStream->codecpar == nullptr) return;

    // 1. Preserve source display matrix byte-for-byte when present
    if (inVideoStream != nullptr && inVideoStream->codecpar != nullptr) {
        const AVPacketSideData* srcMatrix = av_packet_side_data_get(
            inVideoStream->codecpar->coded_side_data,
            inVideoStream->codecpar->nb_coded_side_data,
            AV_PKT_DATA_DISPLAYMATRIX
        );
        if (srcMatrix != nullptr && srcMatrix->data != nullptr && srcMatrix->size >= 9 * sizeof(int32_t)) {
            auto* copyBuf = static_cast<uint8_t*>(av_malloc(srcMatrix->size));
            if (copyBuf != nullptr) {
                std::memcpy(copyBuf, srcMatrix->data, srcMatrix->size);
                if (av_packet_side_data_add(
                        &outVideoStream->codecpar->coded_side_data,
                        &outVideoStream->codecpar->nb_coded_side_data,
                        AV_PKT_DATA_DISPLAYMATRIX,
                        copyBuf,
                        srcMatrix->size,
                        0
                    ) == nullptr) {
                    av_free(copyBuf);
                }
            }
            return;
        }
    }

    // 2. Otherwise synthesize display matrix from orientationHint if non-zero
    const int32_t normRot = ((orientationHint % 360) + 360) % 360;
    if (normRot == 90 || normRot == 180 || normRot == 270) {
        constexpr size_t kMatrixBytes = 9 * sizeof(int32_t);
        auto* matrix = static_cast<int32_t*>(av_mallocz(kMatrixBytes));
        if (matrix != nullptr) {
            av_display_rotation_set(matrix, -static_cast<double>(normRot));
            if (av_packet_side_data_add(
                    &outVideoStream->codecpar->coded_side_data,
                    &outVideoStream->codecpar->nb_coded_side_data,
                    AV_PKT_DATA_DISPLAYMATRIX,
                    reinterpret_cast<uint8_t*>(matrix),
                    kMatrixBytes,
                    0
                ) == nullptr) {
                av_free(matrix);
            }
        }
    }
}

bool writeMp4HeaderWithFaststart(AVFormatContext* outCtx) {
    AVDictionary* opts = nullptr;
    av_dict_set(&opts, "movflags", "+faststart", 0);
    int res = avformat_write_header(outCtx, &opts);
    av_dict_free(&opts);
    if (res >= 0) return true;

    // Fallback without +faststart on extremely tight storage
    res = avformat_write_header(outCtx, nullptr);
    return res >= 0;
}

int64_t packetTimestampUs(const AVPacket* pkt, AVRational tb, int64_t streamStartUs) noexcept {
    const int64_t raw = (pkt->pts != AV_NOPTS_VALUE) ? pkt->pts : pkt->dts;
    if (raw == AV_NOPTS_VALUE) return 0;
    const int64_t rawUs = av_rescale_q(raw, tb, AVRational{1, 1000000});
    return std::max<int64_t>(0, rawUs - std::max<int64_t>(0, streamStartUs));
}

void cleanupFailedOutput(AVFormatContext*& outCtx, const std::string& outputPath, bool headerWritten) {
    if (outCtx != nullptr) {
        if (headerWritten) {
            av_write_trailer(outCtx);
        }
        if ((outCtx->oformat->flags & AVFMT_NOFILE) == 0 && outCtx->pb != nullptr) {
            avio_closep(&outCtx->pb);
        }
        avformat_free_context(outCtx);
        outCtx = nullptr;
    }
    if (!outputPath.empty()) {
        ::unlink(outputPath.c_str());
    }
}

NativeRemuxOutcome remuxTrimmedInternal(
    NativeFfmpegDemuxer& demuxer,
    const std::string& outputPath,
    int64_t startUs,
    int64_t endUs,
    int32_t orientationHint,
    bool includeAudio
) {
    NativeRemuxOutcome outcome;
    AVFormatContext* inCtx = demuxer.formatContext();
    const NativeDemuxerStreamInfo& info = demuxer.streamInfo();
    if (inCtx == nullptr || !info.hasVideo || info.videoStreamIndex < 0 || outputPath.empty()) {
        return outcome;
    }

    const int inVideoIdx = info.videoStreamIndex;
    const int inAudioIdx = (includeAudio && info.hasAudio && info.audioStreamIndex >= 0)
        ? info.audioStreamIndex
        : -1;
    AVStream* inVideo = inCtx->streams[inVideoIdx];
    AVStream* inAudio = (inAudioIdx >= 0) ? inCtx->streams[inAudioIdx] : nullptr;

    AVFormatContext* outCtx = nullptr;
    if (avformat_alloc_output_context2(&outCtx, nullptr, "mp4", outputPath.c_str()) < 0 || outCtx == nullptr) {
        return outcome;
    }

    bool headerWritten = false;
    AVPacket* pkt = av_packet_alloc();
    if (pkt == nullptr) {
        cleanupFailedOutput(outCtx, outputPath, false);
        return outcome;
    }

    AVStream* outVideo = avformat_new_stream(outCtx, nullptr);
    if (outVideo == nullptr || avcodec_parameters_copy(outVideo->codecpar, inVideo->codecpar) < 0) {
        av_packet_free(&pkt);
        cleanupFailedOutput(outCtx, outputPath, false);
        return outcome;
    }
    outVideo->codecpar->codec_tag = 0;
    outVideo->time_base = inVideo->time_base;
    attachRotationDisplayMatrix(outVideo, inVideo, orientationHint);

    AVStream* outAudio = nullptr;
    if (inAudio != nullptr && inAudio->codecpar != nullptr &&
        isMp4RemuxAudioCodec(inAudio->codecpar->codec_id)) {
        outAudio = avformat_new_stream(outCtx, nullptr);
        if (outAudio != nullptr && avcodec_parameters_copy(outAudio->codecpar, inAudio->codecpar) >= 0) {
            outAudio->codecpar->codec_tag = 0;
            outAudio->time_base = inAudio->time_base;
        } else {
            outAudio = nullptr;
        }
    }

    if ((outCtx->oformat->flags & AVFMT_NOFILE) == 0) {
        if (avio_open(&outCtx->pb, outputPath.c_str(), AVIO_FLAG_WRITE) < 0) {
            av_packet_free(&pkt);
            cleanupFailedOutput(outCtx, outputPath, false);
            return outcome;
        }
    }

    if (!writeMp4HeaderWithFaststart(outCtx)) {
        av_packet_free(&pkt);
        cleanupFailedOutput(outCtx, outputPath, false);
        return outcome;
    }
    headerWritten = true;

    const int64_t safeStartUs = std::max<int64_t>(0, startUs);
    const int64_t safeEndUs = std::max<int64_t>(safeStartUs + 100000LL, endUs);
    const int64_t stopUs = safeEndUs + NativeFfmpegRemuxer::kEndGopMarginUs;

    // Seek video stream backward to preceding keyframe before startUs
    const int64_t shiftedStartUs = safeStartUs + std::max<int64_t>(0, info.videoStartTimeUs);
    const int64_t seekTs = av_rescale_q(shiftedStartUs, AVRational{1, 1000000}, inVideo->time_base);
    int seekRes = av_seek_frame(inCtx, inVideoIdx, seekTs, AVSEEK_FLAG_BACKWARD);
    if (seekRes < 0) {
        av_seek_frame(inCtx, inVideoIdx, 0, AVSEEK_FLAG_BACKWARD | AVSEEK_FLAG_ANY);
    }

    bool foundFirstVideoKey = false;
    int64_t baseVideoPtsUs = safeStartUs;
    int64_t baseAudioPtsUs = safeStartUs;
    bool videoDone = false;
    bool audioDone = (outAudio == nullptr);

    int64_t lastVideoOutDts = AV_NOPTS_VALUE;
    int64_t lastAudioOutDts = AV_NOPTS_VALUE;
    int64_t lastAudioOutDur = 0;
    int64_t maxOutVideoPtsUs = 0;
    int64_t maxOutAudioPtsUs = 0;

    // Allow 1 boundary-spanning audio frame (~21-23 ms) prior to baseVideoPtsUs so AAC MDCT
    // priming stays intact and MP4 `elst` locks boundary A/V sync within <5 ms (`M-6`).
    int64_t audioFrameDurUs = 23220LL;
    if (inAudio != nullptr && inAudio->codecpar != nullptr && inAudio->codecpar->sample_rate > 0) {
        const int frameSamples = (inAudio->codecpar->frame_size > 0) ? inAudio->codecpar->frame_size : 1024;
        audioFrameDurUs = std::clamp<int64_t>(
            (static_cast<int64_t>(frameSamples) * 1000000LL) / static_cast<int64_t>(inAudio->codecpar->sample_rate),
            10000LL,
            30000LL
        );
    }
    const int64_t audioPrerollUs = std::min<int64_t>(audioFrameDurUs + 2000LL, 25000LL);

    // Hold up to 4 pre-keyframe audio packets in case container interleaving places the
    // boundary-spanning audio frame immediately before the first video keyframe.
    std::deque<AVPacket*> preKeyAudioQueue;
    auto clearPreKeyAudioQueue = [&]() {
        while (!preKeyAudioQueue.empty()) {
            AVPacket* p = preKeyAudioQueue.front();
            preKeyAudioQueue.pop_front();
            if (p != nullptr) av_packet_free(&p);
        }
    };

    auto emitTrimmedAudioPacket = [&](AVPacket* aPkt) {
        if (aPkt == nullptr || outAudio == nullptr || audioDone) return;
        const int64_t ptsUs = packetTimestampUs(aPkt, inAudio->time_base, info.audioStartTimeUs);
        if (ptsUs < baseAudioPtsUs - audioPrerollUs) {
            return;
        }
        if (ptsUs > stopUs) {
            audioDone = true;
            return;
        }

        // Keep signed preroll offset in [-audioPrerollUs, ...) instead of clamping negative
        // priming timestamps to 0 (which previously caused distinct packets to collide onto
        // `lastAudioOutDts + 1` jitter spikes).
        const int64_t signedShiftedPtsUs = ptsUs - baseAudioPtsUs;
        const int64_t outDur = (aPkt->duration > 0)
            ? av_rescale_q(aPkt->duration, inAudio->time_base, outAudio->time_base)
            : 0;
        int64_t outPts = av_rescale_q(signedShiftedPtsUs, AVRational{1, 1000000}, outAudio->time_base);
        int64_t outDts = outPts;
        if (lastAudioOutDts != AV_NOPTS_VALUE && outDts <= lastAudioOutDts) {
            // Only advance genuinely duplicate/non-monotonic packets; preserve nominal frame step
            // instead of collapsing onto a +1 tick spike whenever duration is known.
            const int64_t step = (lastAudioOutDur > 0)
                ? lastAudioOutDur
                : ((outDur > 0) ? outDur : 1LL);
            outDts = lastAudioOutDts + step;
            outPts = outDts;
        }
        lastAudioOutDts = outDts;
        if (outDur > 0) {
            lastAudioOutDur = outDur;
        }

        aPkt->stream_index = outAudio->index;
        aPkt->pts = outPts;
        aPkt->dts = outDts;
        if (outDur > 0) {
            aPkt->duration = outDur;
        }
        aPkt->pos = -1;

        if (av_interleaved_write_frame(outCtx, aPkt) >= 0) {
            ++outcome.audioPacketsWritten;
            const int64_t nonNegEndUs = std::max<int64_t>(0, signedShiftedPtsUs);
            if (nonNegEndUs > maxOutAudioPtsUs) maxOutAudioPtsUs = nonNegEndUs;
        }
    };

    while (!videoDone || !audioDone) {
        const int readRes = av_read_frame(inCtx, pkt);
        if (readRes < 0) {
            break;
        }

        if (pkt->stream_index == inVideoIdx && !videoDone) {
            const int64_t ptsUs = packetTimestampUs(pkt, inVideo->time_base, info.videoStartTimeUs);
            const bool isKey = (pkt->flags & AV_PKT_FLAG_KEY) != 0;

            if (!foundFirstVideoKey) {
                if (!isKey) {
                    av_packet_unref(pkt);
                    continue;
                }
                foundFirstVideoKey = true;
                baseVideoPtsUs = ptsUs;
                baseAudioPtsUs = ptsUs;
                outcome.syncOffsetUs = baseVideoPtsUs;

                // Flush any boundary-spanning audio priming packet buffered before this keyframe.
                while (!preKeyAudioQueue.empty()) {
                    AVPacket* prePkt = preKeyAudioQueue.front();
                    preKeyAudioQueue.pop_front();
                    if (prePkt != nullptr) {
                        emitTrimmedAudioPacket(prePkt);
                        av_packet_free(&prePkt);
                    }
                }
            }

            if (ptsUs > stopUs && outcome.videoPacketsWritten > 0) {
                videoDone = true;
                av_packet_unref(pkt);
                continue;
            }

            const int64_t dtsRawUs = (pkt->dts != AV_NOPTS_VALUE)
                ? std::max<int64_t>(0, av_rescale_q(pkt->dts, inVideo->time_base, AVRational{1, 1000000}) -
                                           std::max<int64_t>(0, info.videoStartTimeUs))
                : ptsUs;

            const int64_t shiftedPtsUs = std::max<int64_t>(0, ptsUs - baseVideoPtsUs);
            const int64_t shiftedDtsUs = std::min(shiftedPtsUs, std::max<int64_t>(0, dtsRawUs - baseVideoPtsUs));

            int64_t outPts = av_rescale_q(shiftedPtsUs, AVRational{1, 1000000}, outVideo->time_base);
            int64_t outDts = av_rescale_q(shiftedDtsUs, AVRational{1, 1000000}, outVideo->time_base);
            if (lastVideoOutDts != AV_NOPTS_VALUE && outDts <= lastVideoOutDts) {
                outDts = lastVideoOutDts + 1;
            }
            if (outPts < outDts) {
                outPts = outDts;
            }
            lastVideoOutDts = outDts;

            pkt->stream_index = outVideo->index;
            pkt->pts = outPts;
            pkt->dts = outDts;
            if (pkt->duration > 0) {
                pkt->duration = av_rescale_q(pkt->duration, inVideo->time_base, outVideo->time_base);
            }
            pkt->pos = -1;

            if (av_interleaved_write_frame(outCtx, pkt) >= 0) {
                ++outcome.videoPacketsWritten;
                if (shiftedPtsUs > maxOutVideoPtsUs) maxOutVideoPtsUs = shiftedPtsUs;
            }
            av_packet_unref(pkt);
        } else if (outAudio != nullptr && pkt->stream_index == inAudioIdx && !audioDone) {
            if (!foundFirstVideoKey) {
                AVPacket* cloned = av_packet_clone(pkt);
                if (cloned != nullptr) {
                    if (preKeyAudioQueue.size() >= 4u) {
                        AVPacket* oldest = preKeyAudioQueue.front();
                        preKeyAudioQueue.pop_front();
                        if (oldest != nullptr) av_packet_free(&oldest);
                    }
                    preKeyAudioQueue.push_back(cloned);
                }
                av_packet_unref(pkt);
                continue;
            }
            emitTrimmedAudioPacket(pkt);
            av_packet_unref(pkt);
        } else {
            if (videoDone && !audioDone && pkt->stream_index == inVideoIdx) {
                const int64_t trailingVideoPtsUs = packetTimestampUs(pkt, inVideo->time_base, info.videoStartTimeUs);
                if (trailingVideoPtsUs > stopUs + 1000000LL) {
                    audioDone = true;
                }
            }
            av_packet_unref(pkt);
        }
    }

    clearPreKeyAudioQueue();
    av_packet_free(&pkt);

    if (outcome.videoPacketsWritten <= 0) {
        cleanupFailedOutput(outCtx, outputPath, headerWritten);
        return outcome;
    }

    const int trailerRes = av_write_trailer(outCtx);
    if ((outCtx->oformat->flags & AVFMT_NOFILE) == 0 && outCtx->pb != nullptr) {
        avio_closep(&outCtx->pb);
    }
    avformat_free_context(outCtx);
    outCtx = nullptr;

    if (trailerRes < 0) {
        ::unlink(outputPath.c_str());
        return outcome;
    }

    outcome.muxedDurationUs = std::max<int64_t>(maxOutVideoPtsUs, maxOutAudioPtsUs);
    if (outcome.muxedDurationUs <= 0) {
        outcome.muxedDurationUs = std::max<int64_t>(100000LL, safeEndUs - outcome.syncOffsetUs);
    }
    outcome.streamCopied = true;
    outcome.success = true;
    return outcome;
}

NativeRemuxOutcome extractAudioStreamCopy(
    AVFormatContext* inCtx,
    AVStream* inAudio,
    const NativeDemuxerStreamInfo& info,
    const std::string& outputPath
) {
    NativeRemuxOutcome outcome;
    AVFormatContext* outCtx = nullptr;
    if (avformat_alloc_output_context2(&outCtx, nullptr, "mp4", outputPath.c_str()) < 0 || outCtx == nullptr) {
        return outcome;
    }

    AVBSFContext* bsfCtx = nullptr;
    const bool needsAdtsToAsc =
        (inAudio->codecpar->codec_id == AV_CODEC_ID_AAC) &&
        (inAudio->codecpar->extradata == nullptr || inAudio->codecpar->extradata_size == 0);
    if (needsAdtsToAsc) {
        const AVBitStreamFilter* filter = av_bsf_get_by_name("aac_adtstoasc");
        if (filter != nullptr && av_bsf_alloc(filter, &bsfCtx) >= 0 && bsfCtx != nullptr) {
            if (avcodec_parameters_copy(bsfCtx->par_in, inAudio->codecpar) < 0 ||
                av_bsf_init(bsfCtx) < 0) {
                av_bsf_free(&bsfCtx);
                bsfCtx = nullptr;
            }
        }
    }

    AVStream* outAudio = avformat_new_stream(outCtx, nullptr);
    const AVCodecParameters* srcPar = (bsfCtx != nullptr && bsfCtx->par_out != nullptr)
        ? bsfCtx->par_out
        : inAudio->codecpar;
    if (outAudio == nullptr || avcodec_parameters_copy(outAudio->codecpar, srcPar) < 0) {
        if (bsfCtx != nullptr) av_bsf_free(&bsfCtx);
        cleanupFailedOutput(outCtx, outputPath, false);
        return outcome;
    }
    outAudio->codecpar->codec_tag = 0;
    outAudio->time_base = inAudio->time_base;

    if ((outCtx->oformat->flags & AVFMT_NOFILE) == 0) {
        if (avio_open(&outCtx->pb, outputPath.c_str(), AVIO_FLAG_WRITE) < 0) {
            if (bsfCtx != nullptr) av_bsf_free(&bsfCtx);
            cleanupFailedOutput(outCtx, outputPath, false);
            return outcome;
        }
    }

    if (!writeMp4HeaderWithFaststart(outCtx)) {
        if (bsfCtx != nullptr) av_bsf_free(&bsfCtx);
        cleanupFailedOutput(outCtx, outputPath, false);
        return outcome;
    }

    AVPacket* pkt = av_packet_alloc();
    AVPacket* filtered = av_packet_alloc();
    if (pkt == nullptr || filtered == nullptr) {
        if (pkt != nullptr) av_packet_free(&pkt);
        if (filtered != nullptr) av_packet_free(&filtered);
        if (bsfCtx != nullptr) av_bsf_free(&bsfCtx);
        cleanupFailedOutput(outCtx, outputPath, true);
        return outcome;
    }

    const int inAudioIdx = info.audioStreamIndex;
    bool hasBase = false;
    int64_t baseUs = 0;
    int64_t lastDts = AV_NOPTS_VALUE;
    int64_t maxPtsUs = 0;

    auto writePacket = [&](AVPacket* p) {
        const int64_t ptsUs = packetTimestampUs(p, inAudio->time_base, info.audioStartTimeUs);
        if (!hasBase) {
            hasBase = true;
            baseUs = ptsUs;
        }
        const int64_t shiftedUs = std::max<int64_t>(0, ptsUs - baseUs);
        int64_t outPts = av_rescale_q(shiftedUs, AVRational{1, 1000000}, outAudio->time_base);
        int64_t outDts = outPts;
        if (lastDts != AV_NOPTS_VALUE && outDts <= lastDts) {
            outDts = lastDts + 1;
            outPts = outDts;
        }
        lastDts = outDts;

        p->stream_index = outAudio->index;
        p->pts = outPts;
        p->dts = outDts;
        if (p->duration > 0) {
            p->duration = av_rescale_q(p->duration, inAudio->time_base, outAudio->time_base);
        }
        p->pos = -1;
        if (av_interleaved_write_frame(outCtx, p) >= 0) {
            ++outcome.audioPacketsWritten;
            if (shiftedUs > maxPtsUs) maxPtsUs = shiftedUs;
        }
    };

    while (av_read_frame(inCtx, pkt) >= 0) {
        if (pkt->stream_index != inAudioIdx) {
            av_packet_unref(pkt);
            continue;
        }
        if (bsfCtx != nullptr) {
            if (av_bsf_send_packet(bsfCtx, pkt) >= 0) {
                while (av_bsf_receive_packet(bsfCtx, filtered) == 0) {
                    writePacket(filtered);
                    av_packet_unref(filtered);
                }
            }
            av_packet_unref(pkt);
        } else {
            writePacket(pkt);
            av_packet_unref(pkt);
        }
    }

    if (bsfCtx != nullptr) {
        av_bsf_send_packet(bsfCtx, nullptr);
        while (av_bsf_receive_packet(bsfCtx, filtered) == 0) {
            writePacket(filtered);
            av_packet_unref(filtered);
        }
        av_bsf_free(&bsfCtx);
        bsfCtx = nullptr;
    }

    av_packet_free(&pkt);
    av_packet_free(&filtered);

    if (outcome.audioPacketsWritten <= 0) {
        cleanupFailedOutput(outCtx, outputPath, true);
        return outcome;
    }

    const int trailerRes = av_write_trailer(outCtx);
    if ((outCtx->oformat->flags & AVFMT_NOFILE) == 0 && outCtx->pb != nullptr) {
        avio_closep(&outCtx->pb);
    }
    avformat_free_context(outCtx);
    outCtx = nullptr;

    if (trailerRes < 0) {
        ::unlink(outputPath.c_str());
        return outcome;
    }

    outcome.muxedDurationUs = (maxPtsUs > 0) ? maxPtsUs : info.audioDurationUs;
    outcome.streamCopied = true;
    outcome.success = true;
    return outcome;
}

NativeRemuxOutcome extractAudioTranscodeToAac(
    AVFormatContext* inCtx,
    AVStream* inAudio,
    const NativeDemuxerStreamInfo& info,
    const std::string& outputPath
) {
    NativeRemuxOutcome outcome;

    const AVCodec* decoder = avcodec_find_decoder(inAudio->codecpar->codec_id);
    const AVCodec* encoder = avcodec_find_encoder(AV_CODEC_ID_AAC);
    if (decoder == nullptr || encoder == nullptr) {
        return outcome;
    }

    AVCodecContext* decCtx = avcodec_alloc_context3(decoder);
    AVCodecContext* encCtx = avcodec_alloc_context3(encoder);
    AVFormatContext* outCtx = nullptr;
    SwrContext* swrCtx = nullptr;
    AVFrame* decFrame = nullptr;
    AVFrame* encFrame = nullptr;
    AVPacket* inPkt = nullptr;
    AVPacket* outPkt = nullptr;
    bool headerWritten = false;

    auto releaseAll = [&](bool deleteOutput) {
        if (inPkt != nullptr) av_packet_free(&inPkt);
        if (outPkt != nullptr) av_packet_free(&outPkt);
        if (decFrame != nullptr) av_frame_free(&decFrame);
        if (encFrame != nullptr) av_frame_free(&encFrame);
        if (swrCtx != nullptr) swr_free(&swrCtx);
        if (decCtx != nullptr) avcodec_free_context(&decCtx);
        if (encCtx != nullptr) avcodec_free_context(&encCtx);
        if (deleteOutput) {
            cleanupFailedOutput(outCtx, outputPath, headerWritten);
        } else if (outCtx != nullptr) {
            if ((outCtx->oformat->flags & AVFMT_NOFILE) == 0 && outCtx->pb != nullptr) {
                avio_closep(&outCtx->pb);
            }
            avformat_free_context(outCtx);
            outCtx = nullptr;
        }
    };

    if (decCtx == nullptr || encCtx == nullptr ||
        avcodec_parameters_to_context(decCtx, inAudio->codecpar) < 0 ||
        avcodec_open2(decCtx, decoder, nullptr) < 0) {
        releaseAll(true);
        return outcome;
    }

    const int outSampleRate = (decCtx->sample_rate >= 8000 && decCtx->sample_rate <= 48000)
        ? decCtx->sample_rate
        : 48000;
    const int outChannels = std::clamp(decCtx->ch_layout.nb_channels, 1, 2);

    encCtx->sample_rate = outSampleRate;
    av_channel_layout_default(&encCtx->ch_layout, outChannels);
    encCtx->sample_fmt = AV_SAMPLE_FMT_FLTP;
    encCtx->bit_rate = 160000;
    encCtx->time_base = AVRational{1, outSampleRate};
    encCtx->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;

    if (avcodec_open2(encCtx, encoder, nullptr) < 0) {
        releaseAll(true);
        return outcome;
    }

    if (avformat_alloc_output_context2(&outCtx, nullptr, "mp4", outputPath.c_str()) < 0 || outCtx == nullptr) {
        releaseAll(true);
        return outcome;
    }

    AVStream* outAudio = avformat_new_stream(outCtx, nullptr);
    if (outAudio == nullptr || avcodec_parameters_from_context(outAudio->codecpar, encCtx) < 0) {
        releaseAll(true);
        return outcome;
    }
    outAudio->codecpar->codec_tag = 0;
    outAudio->time_base = encCtx->time_base;

    if ((outCtx->oformat->flags & AVFMT_NOFILE) == 0) {
        if (avio_open(&outCtx->pb, outputPath.c_str(), AVIO_FLAG_WRITE) < 0) {
            releaseAll(true);
            return outcome;
        }
    }
    if (!writeMp4HeaderWithFaststart(outCtx)) {
        releaseAll(true);
        return outcome;
    }
    headerWritten = true;

    int swrInSr = 0;
    AVSampleFormat swrInFmt = AV_SAMPLE_FMT_NONE;
    AVChannelLayout swrInLayout{};
    bool swrInLayoutValid = false;

    auto releaseSwrLayout = [&]() {
        if (swrInLayoutValid) {
            av_channel_layout_uninit(&swrInLayout);
            swrInLayoutValid = false;
        }
    };

    auto ensureSwrForFormat = [&](int sr, AVSampleFormat fmt, const AVChannelLayout& layout) -> bool {
        const int safeSr = (sr > 0) ? sr : outSampleRate;
        const AVSampleFormat safeFmt = (fmt != AV_SAMPLE_FMT_NONE) ? fmt : AV_SAMPLE_FMT_FLTP;
        if (swrCtx != nullptr &&
            swrInLayoutValid &&
            swrInSr == safeSr &&
            swrInFmt == safeFmt &&
            av_channel_layout_compare(&layout, &swrInLayout) == 0) {
            return true;
        }
        if (swrCtx != nullptr) {
            swr_free(&swrCtx);
            swrCtx = nullptr;
        }
        releaseSwrLayout();
        SwrContext* nextSwr = nullptr;
        const int swrErr = swr_alloc_set_opts2(
            &nextSwr,
            &encCtx->ch_layout, encCtx->sample_fmt, outSampleRate,
            &layout, safeFmt, safeSr,
            0, nullptr
        );
        if (swrErr >= 0 && nextSwr != nullptr && layout.nb_channels > 2) {
            av_opt_set_double(nextSwr, "rematrix_maxval", 1.0, 0);
            av_opt_set_double(nextSwr, "lfe_mix_level", 0.5, 0);
        }
        if (swrErr < 0 || nextSwr == nullptr || swr_init(nextSwr) < 0) {
            if (nextSwr != nullptr) swr_free(&nextSwr);
            return false;
        }
        if (av_channel_layout_copy(&swrInLayout, &layout) < 0) {
            swr_free(&nextSwr);
            return false;
        }
        swrCtx = nextSwr;
        swrInSr = safeSr;
        swrInFmt = safeFmt;
        swrInLayoutValid = true;
        return true;
    };

    AVChannelLayout initLayout{};
    if (decCtx->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&initLayout, &decCtx->ch_layout);
    } else {
        av_channel_layout_default(&initLayout, outChannels);
    }
    const bool initSwrOk = ensureSwrForFormat(decCtx->sample_rate, decCtx->sample_fmt, initLayout);
    av_channel_layout_uninit(&initLayout);
    if (!initSwrOk) {
        releaseSwrLayout();
        releaseAll(true);
        return outcome;
    }

    const int frameSize = (encCtx->frame_size > 0) ? encCtx->frame_size : 1024;
    decFrame = av_frame_alloc();
    encFrame = av_frame_alloc();
    inPkt = av_packet_alloc();
    outPkt = av_packet_alloc();
    if (decFrame == nullptr || encFrame == nullptr || inPkt == nullptr || outPkt == nullptr) {
        releaseSwrLayout();
        releaseAll(true);
        return outcome;
    }

    encFrame->format = encCtx->sample_fmt;
    av_channel_layout_copy(&encFrame->ch_layout, &encCtx->ch_layout);
    encFrame->sample_rate = outSampleRate;
    encFrame->nb_samples = frameSize;
    if (av_frame_get_buffer(encFrame, 0) < 0) {
        releaseSwrLayout();
        releaseAll(true);
        return outcome;
    }

    std::vector<std::vector<float>> fifo(static_cast<size_t>(outChannels));
    int64_t nextPtsSamples = 0;

    auto drainEncodedPackets = [&]() {
        while (avcodec_receive_packet(encCtx, outPkt) == 0) {
            av_packet_rescale_ts(outPkt, encCtx->time_base, outAudio->time_base);
            outPkt->stream_index = outAudio->index;
            if (av_interleaved_write_frame(outCtx, outPkt) >= 0) {
                ++outcome.audioPacketsWritten;
            }
            av_packet_unref(outPkt);
        }
    };

    auto encodeQueuedFrames = [&](bool padFinalPartial) {
        while (true) {
            const size_t avail = fifo.empty() ? 0 : fifo[0].size();
            if (avail < static_cast<size_t>(frameSize) && (!padFinalPartial || avail == 0)) {
                break;
            }
            if (av_frame_make_writable(encFrame) < 0) break;
            const size_t take = std::min(avail, static_cast<size_t>(frameSize));
            encFrame->nb_samples = frameSize;
            for (int ch = 0; ch < outChannels; ++ch) {
                auto* dst = reinterpret_cast<float*>(encFrame->data[ch]);
                std::memcpy(dst, fifo[static_cast<size_t>(ch)].data(), take * sizeof(float));
                if (take < static_cast<size_t>(frameSize)) {
                    std::memset(dst + take, 0, (static_cast<size_t>(frameSize) - take) * sizeof(float));
                }
                fifo[static_cast<size_t>(ch)].erase(
                    fifo[static_cast<size_t>(ch)].begin(),
                    fifo[static_cast<size_t>(ch)].begin() + static_cast<std::ptrdiff_t>(take)
                );
            }
            encFrame->pts = nextPtsSamples;
            nextPtsSamples += frameSize;
            if (avcodec_send_frame(encCtx, encFrame) >= 0) {
                drainEncodedPackets();
            }
            if (padFinalPartial) break;
        }
    };

    auto resampleAndQueue = [&](const AVFrame* f) {
        if (f != nullptr) {
            const int frameSr = (f->sample_rate > 0) ? f->sample_rate : swrInSr;
            const AVSampleFormat frameFmt = (f->format != AV_SAMPLE_FMT_NONE)
                ? static_cast<AVSampleFormat>(f->format)
                : swrInFmt;
            AVChannelLayout frameLayout{};
            if (f->ch_layout.nb_channels > 0) {
                av_channel_layout_copy(&frameLayout, &f->ch_layout);
            } else if (swrInLayoutValid) {
                av_channel_layout_copy(&frameLayout, &swrInLayout);
            } else {
                av_channel_layout_default(&frameLayout, outChannels);
            }
            const bool swrReady = ensureSwrForFormat(frameSr, frameFmt, frameLayout);
            av_channel_layout_uninit(&frameLayout);
            if (!swrReady || swrCtx == nullptr) return;
        }
        if (swrCtx == nullptr) return;
        const int maxOut = swr_get_out_samples(swrCtx, (f != nullptr) ? f->nb_samples : 0);
        if (maxOut <= 0) return;
        std::vector<std::vector<float>> tmp(static_cast<size_t>(outChannels), std::vector<float>(static_cast<size_t>(maxOut)));
        uint8_t* outPtrs[2] = {nullptr, nullptr};
        for (int ch = 0; ch < outChannels; ++ch) {
            outPtrs[ch] = reinterpret_cast<uint8_t*>(tmp[static_cast<size_t>(ch)].data());
        }
        const int converted = swr_convert(
            swrCtx,
            outPtrs,
            maxOut,
            (f != nullptr) ? const_cast<const uint8_t**>(f->extended_data) : nullptr,
            (f != nullptr) ? f->nb_samples : 0
        );
        if (converted > 0) {
            for (int ch = 0; ch < outChannels; ++ch) {
                fifo[static_cast<size_t>(ch)].insert(
                    fifo[static_cast<size_t>(ch)].end(),
                    tmp[static_cast<size_t>(ch)].begin(),
                    tmp[static_cast<size_t>(ch)].begin() + converted
                );
            }
            encodeQueuedFrames(/* padFinalPartial= */ false);
        }
    };

    struct SwrLayoutGuard {
        AVChannelLayout& layout;
        bool& valid;
        ~SwrLayoutGuard() {
            if (valid) {
                av_channel_layout_uninit(&layout);
                valid = false;
            }
        }
    } swrLayoutGuard{swrInLayout, swrInLayoutValid};

    const int inAudioIdx = info.audioStreamIndex;
    while (av_read_frame(inCtx, inPkt) >= 0) {
        if (inPkt->stream_index != inAudioIdx) {
            av_packet_unref(inPkt);
            continue;
        }
        if (avcodec_send_packet(decCtx, inPkt) >= 0) {
            while (avcodec_receive_frame(decCtx, decFrame) == 0) {
                resampleAndQueue(decFrame);
                av_frame_unref(decFrame);
            }
        }
        av_packet_unref(inPkt);
    }

    // Flush decoder, resampler, partial FIFO, and AAC encoder
    avcodec_send_packet(decCtx, nullptr);
    while (avcodec_receive_frame(decCtx, decFrame) == 0) {
        resampleAndQueue(decFrame);
        av_frame_unref(decFrame);
    }
    resampleAndQueue(nullptr);
    encodeQueuedFrames(/* padFinalPartial= */ true);
    avcodec_send_frame(encCtx, nullptr);
    drainEncodedPackets();

    if (outcome.audioPacketsWritten <= 0) {
        releaseAll(true);
        return outcome;
    }

    const int trailerRes = av_write_trailer(outCtx);
    releaseAll(trailerRes < 0);
    if (trailerRes < 0) {
        return outcome;
    }

    outcome.muxedDurationUs = (nextPtsSamples * 1000000LL) / static_cast<int64_t>(outSampleRate);
    outcome.streamCopied = false;
    outcome.success = true;
    return outcome;
}

NativeRemuxOutcome extractAudioInternal(
    NativeFfmpegDemuxer& demuxer,
    const std::string& outputPath
) {
    NativeRemuxOutcome outcome;
    AVFormatContext* inCtx = demuxer.formatContext();
    const NativeDemuxerStreamInfo& info = demuxer.streamInfo();
    if (inCtx == nullptr || !info.hasAudio || info.audioStreamIndex < 0 || outputPath.empty()) {
        return outcome;
    }

    AVStream* inAudio = inCtx->streams[info.audioStreamIndex];
    if (inAudio == nullptr || inAudio->codecpar == nullptr) {
        return outcome;
    }

    if (isM4aStreamCopyCodec(inAudio->codecpar->codec_id)) {
        outcome = extractAudioStreamCopy(inCtx, inAudio, info, outputPath);
        if (outcome.success) {
            return outcome;
        }
        // Rewind to start before attempting AAC transcode fallback
        av_seek_frame(inCtx, info.audioStreamIndex, 0, AVSEEK_FLAG_BACKWARD | AVSEEK_FLAG_ANY);
    }

    return extractAudioTranscodeToAac(inCtx, inAudio, info, outputPath);
}

} // namespace

NativeRemuxOutcome NativeFfmpegRemuxer::remuxTrimmedMp4FromFd(
    int fd,
    int64_t length,
    const std::string& outputPath,
    int64_t startUs,
    int64_t endUs,
    int32_t orientationHint,
    bool includeAudio
) {
    NativeRemuxOutcome outcome;
    if (fd < 0 || outputPath.empty()) return outcome;
    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromFd(fd, length, /* fastProbe= */ false)) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "remuxTrimmedMp4FromFd open failed (fd=%d)", fd);
        return outcome;
    }
    return remuxTrimmedInternal(demuxer, outputPath, startUs, endUs, orientationHint, includeAudio);
}

NativeRemuxOutcome NativeFfmpegRemuxer::remuxTrimmedMp4FromPath(
    const std::string& inputPath,
    const std::string& outputPath,
    int64_t startUs,
    int64_t endUs,
    int32_t orientationHint,
    bool includeAudio
) {
    NativeRemuxOutcome outcome;
    if (inputPath.empty() || outputPath.empty()) return outcome;
    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromPath(inputPath, /* fastProbe= */ false)) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "remuxTrimmedMp4FromPath open failed: %s", inputPath.c_str());
        return outcome;
    }
    return remuxTrimmedInternal(demuxer, outputPath, startUs, endUs, orientationHint, includeAudio);
}

NativeRemuxOutcome NativeFfmpegRemuxer::extractAudioStreamFromFd(
    int fd,
    int64_t length,
    const std::string& outputPath
) {
    NativeRemuxOutcome outcome;
    if (fd < 0 || outputPath.empty()) return outcome;
    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromFd(fd, length, /* fastProbe= */ false)) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "extractAudioStreamFromFd open failed (fd=%d)", fd);
        return outcome;
    }
    return extractAudioInternal(demuxer, outputPath);
}

NativeRemuxOutcome NativeFfmpegRemuxer::extractAudioStreamFromPath(
    const std::string& inputPath,
    const std::string& outputPath
) {
    NativeRemuxOutcome outcome;
    if (inputPath.empty() || outputPath.empty()) return outcome;
    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromPath(inputPath, /* fastProbe= */ false)) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "extractAudioStreamFromPath open failed: %s", inputPath.c_str());
        return outcome;
    }
    return extractAudioInternal(demuxer, outputPath);
}

} // namespace flowcut
