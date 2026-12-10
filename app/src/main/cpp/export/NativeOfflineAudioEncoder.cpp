#include "export/NativeOfflineAudioEncoder.h"

#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstring>

extern "C" {
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutNativeAudioEnc";
constexpr double kTwoPi = 6.28318530717958647692;

std::string avErrToString(int err) {
    char buf[AV_ERROR_MAX_STRING_SIZE] = {};
    av_strerror(err, buf, sizeof(buf));
    return std::string(buf);
}

} // namespace

NativeOfflineAudioEncoder::~NativeOfflineAudioEncoder() {
    close();
}

bool NativeOfflineAudioEncoder::open(const NativeExportConfig& config, std::string& outError) {
    close();
    outError.clear();

    const AVCodec* encoder = avcodec_find_encoder(AV_CODEC_ID_AAC);
    if (encoder == nullptr) {
        outError = "FFmpeg AAC encoder (AV_CODEC_ID_AAC) not found";
        return false;
    }

    codecCtx_ = avcodec_alloc_context3(encoder);
    if (codecCtx_ == nullptr) {
        outError = "avcodec_alloc_context3(AAC) failed";
        return false;
    }

    sampleRate_ = (config.audioSampleRate > 0) ? config.audioSampleRate : 48000;
    channels_ = (config.audioChannels > 0) ? config.audioChannels : 2;
    syntheticTone_ = config.syntheticTestTone;

    codecCtx_->sample_rate = sampleRate_;
    av_channel_layout_default(&codecCtx_->ch_layout, channels_);
    codecCtx_->sample_fmt = AV_SAMPLE_FMT_FLTP;
    codecCtx_->bit_rate = (config.audioBitrateBps > 0) ? config.audioBitrateBps : 192000;
    codecCtx_->time_base = AVRational{1, sampleRate_};
    codecCtx_->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    codecCtx_->strict_std_compliance = FF_COMPLIANCE_EXPERIMENTAL;

    int err = avcodec_open2(codecCtx_, encoder, nullptr);
    if (err < 0) {
        outError = "avcodec_open2(AAC) failed: " + avErrToString(err);
        close();
        return false;
    }

    frameSize_ = (codecCtx_->frame_size > 0) ? codecCtx_->frame_size : 1024;

    AVChannelLayout inLayout{};
    AVChannelLayout outLayout{};
    av_channel_layout_default(&inLayout, channels_);
    av_channel_layout_default(&outLayout, channels_);
    err = swr_alloc_set_opts2(
        &swrCtx_,
        &outLayout, codecCtx_->sample_fmt, sampleRate_,
        &inLayout, AV_SAMPLE_FMT_FLT, sampleRate_,
        0, nullptr
    );
    av_channel_layout_uninit(&inLayout);
    av_channel_layout_uninit(&outLayout);
    if (err < 0 || swrCtx_ == nullptr || swr_init(swrCtx_) < 0) {
        outError = "SwrContext init for offline AAC encoder failed";
        close();
        return false;
    }

    frame_ = av_frame_alloc();
    packet_ = av_packet_alloc();
    if (frame_ == nullptr || packet_ == nullptr) {
        outError = "Failed to allocate AVFrame/AVPacket for AAC encoder";
        close();
        return false;
    }

    frame_->format = codecCtx_->sample_fmt;
    av_channel_layout_copy(&frame_->ch_layout, &codecCtx_->ch_layout);
    frame_->sample_rate = sampleRate_;
    frame_->nb_samples = frameSize_;
    err = av_frame_get_buffer(frame_, 0);
    if (err < 0) {
        outError = "av_frame_get_buffer(AAC) failed: " + avErrToString(err);
        close();
        return false;
    }

    interleavedScratch_.assign(static_cast<size_t>(frameSize_) * channels_, 0.0f);
    encodedSamples_ = 0;

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Opened FFmpeg AAC encoder (%dHz, %dch, %lldbps, frameSize=%d, extradata=%dB)",
        sampleRate_,
        channels_,
        static_cast<long long>(codecCtx_->bit_rate),
        frameSize_,
        codecCtx_->extradata_size
    );
    return true;
}

const uint8_t* NativeOfflineAudioEncoder::extradata() const noexcept {
    return (codecCtx_ != nullptr) ? codecCtx_->extradata : nullptr;
}

size_t NativeOfflineAudioEncoder::extradataSize() const noexcept {
    return (codecCtx_ != nullptr && codecCtx_->extradata_size > 0)
        ? static_cast<size_t>(codecCtx_->extradata_size)
        : 0u;
}

bool NativeOfflineAudioEncoder::encodeStepsUpTo(
    int64_t targetTimelineUs,
    int64_t totalDurationUs,
    NativeAudioMixerPipeline& mixer,
    NativeFfmpegMp4Muxer* muxer,
    std::vector<NativeEncodedAudioPacket>* outPackets,
    std::string& outError
) {
    if (codecCtx_ == nullptr || frame_ == nullptr || packet_ == nullptr || swrCtx_ == nullptr) {
        return true;
    }

    const int64_t clampedTargetUs = std::min(std::max<int64_t>(0, targetTimelineUs), std::max<int64_t>(0, totalDurationUs));
    const int64_t targetSamples = (clampedTargetUs * static_cast<int64_t>(sampleRate_)) / 1000000LL;

    while (encodedSamples_ < targetSamples) {
        const int64_t chunkStartUs = (encodedSamples_ * 1000000LL) / static_cast<int64_t>(sampleRate_);
        const int64_t remainingTotalSamples =
            ((std::max<int64_t>(0, totalDurationUs) * static_cast<int64_t>(sampleRate_)) / 1000000LL) - encodedSamples_;
        const int32_t validFrames = static_cast<int32_t>(
            std::clamp<int64_t>(remainingTotalSamples, 0, frameSize_)
        );

        std::fill(interleavedScratch_.begin(), interleavedScratch_.end(), 0.0f);
        if (validFrames > 0) {
            if (syntheticTone_ && mixer.trackCount() == 0) {
                // Clean 440 Hz stereo sine wave at -12 dBFS for standalone C++ smoke verification
                for (int32_t i = 0; i < validFrames; ++i) {
                    const double t = static_cast<double>(encodedSamples_ + i) / static_cast<double>(sampleRate_);
                    const float sample = static_cast<float>(std::sin(kTwoPi * 440.0 * t) * 0.25);
                    interleavedScratch_[static_cast<size_t>(i) * 2] = sample;
                    interleavedScratch_[static_cast<size_t>(i) * 2 + 1] = sample;
                }
            } else {
                mixer.renderOfflineFrames(chunkStartUs, interleavedScratch_.data(), validFrames);
            }
        }

        int err = av_frame_make_writable(frame_);
        if (err < 0) {
            outError = "av_frame_make_writable(AAC) failed: " + avErrToString(err);
            return false;
        }

        const uint8_t* inPtrs[1] = {reinterpret_cast<const uint8_t*>(interleavedScratch_.data())};
        const int converted = swr_convert(
            swrCtx_,
            frame_->extended_data,
            frameSize_,
            inPtrs,
            frameSize_
        );
        if (converted < 0) {
            outError = "swr_convert(FLT->FLTP) failed: " + avErrToString(converted);
            return false;
        }

        frame_->nb_samples = frameSize_;
        frame_->pts = encodedSamples_;

        err = avcodec_send_frame(codecCtx_, frame_);
        if (err < 0) {
            outError = "avcodec_send_frame(AAC) failed: " + avErrToString(err);
            return false;
        }

        encodedSamples_ += frameSize_;
        if (!drainEncodedPackets(muxer, outPackets, outError)) {
            return false;
        }
    }

    return true;
}

bool NativeOfflineAudioEncoder::encodeUpToTimelineUs(
    int64_t targetTimelineUs,
    int64_t totalDurationUs,
    NativeAudioMixerPipeline& mixer,
    NativeFfmpegMp4Muxer& muxer,
    std::string& outError
) {
    return encodeStepsUpTo(targetTimelineUs, totalDurationUs, mixer, &muxer, nullptr, outError);
}

bool NativeOfflineAudioEncoder::encodeBatchBuffered(
    int64_t targetTimelineUs,
    int64_t totalDurationUs,
    NativeAudioMixerPipeline& mixer,
    std::vector<NativeEncodedAudioPacket>& outPackets,
    std::string& outError
) {
    return encodeStepsUpTo(targetTimelineUs, totalDurationUs, mixer, nullptr, &outPackets, outError);
}

bool NativeOfflineAudioEncoder::flush(NativeFfmpegMp4Muxer& muxer, std::string& outError) {
    if (codecCtx_ == nullptr) return true;
    const int err = avcodec_send_frame(codecCtx_, nullptr);
    if (err < 0 && err != AVERROR_EOF) {
        outError = "avcodec_send_frame(AAC flush) failed: " + avErrToString(err);
        return false;
    }
    return drainEncodedPackets(&muxer, nullptr, outError);
}

bool NativeOfflineAudioEncoder::flushBuffered(
    std::vector<NativeEncodedAudioPacket>& outPackets,
    std::string& outError
) {
    if (codecCtx_ == nullptr) return true;
    const int err = avcodec_send_frame(codecCtx_, nullptr);
    if (err < 0 && err != AVERROR_EOF) {
        outError = "avcodec_send_frame(AAC flush) failed: " + avErrToString(err);
        return false;
    }
    return drainEncodedPackets(nullptr, &outPackets, outError);
}

bool NativeOfflineAudioEncoder::drainEncodedPackets(
    NativeFfmpegMp4Muxer* muxer,
    std::vector<NativeEncodedAudioPacket>* outPackets,
    std::string& outError
) {
    while (true) {
        const int err = avcodec_receive_packet(codecCtx_, packet_);
        if (err == AVERROR(EAGAIN) || err == AVERROR_EOF) {
            return true;
        }
        if (err < 0) {
            outError = "avcodec_receive_packet(AAC) failed: " + avErrToString(err);
            return false;
        }

        const int64_t ptsSamples = (packet_->pts != AV_NOPTS_VALUE) ? std::max<int64_t>(0, packet_->pts) : 0;
        const int64_t ptsUs = (ptsSamples * 1000000LL) / static_cast<int64_t>(std::max(1, sampleRate_));
        const int64_t durSamples = (packet_->duration > 0) ? packet_->duration : frameSize_;
        const int64_t durUs = (durSamples * 1000000LL) / static_cast<int64_t>(std::max(1, sampleRate_));

        bool ok = true;
        if (muxer != nullptr) {
            ok = muxer->writeAudioPacket(
                packet_->data,
                static_cast<size_t>(std::max(0, packet_->size)),
                ptsUs,
                durUs,
                outError
            );
        } else if (outPackets != nullptr && packet_->data != nullptr && packet_->size > 0) {
            NativeEncodedAudioPacket encoded;
            encoded.data.assign(packet_->data, packet_->data + packet_->size);
            encoded.ptsUs = ptsUs;
            encoded.durationUs = durUs;
            outPackets->push_back(std::move(encoded));
        }
        av_packet_unref(packet_);
        if (!ok) return false;
    }
}

void NativeOfflineAudioEncoder::close() {
    if (packet_ != nullptr) {
        av_packet_free(&packet_);
    }
    if (frame_ != nullptr) {
        av_frame_free(&frame_);
    }
    if (swrCtx_ != nullptr) {
        swr_free(&swrCtx_);
    }
    if (codecCtx_ != nullptr) {
        avcodec_free_context(&codecCtx_);
    }
    interleavedScratch_.clear();
    encodedSamples_ = 0;
}

} // namespace flowcut
