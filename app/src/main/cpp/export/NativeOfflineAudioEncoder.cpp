#include "export/NativeOfflineAudioEncoder.h"

#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstring>

extern "C" {
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/mathematics.h>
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

    sampleRate_ = (config.audioSampleRate > 0) ? config.audioSampleRate : kMixerSampleRate;
    channels_ = std::clamp<int32_t>((config.audioChannels > 0) ? config.audioChannels : kMixerChannels, 1, 2);
    syntheticTone_ = config.syntheticTestTone;

    codecCtx_->sample_rate = sampleRate_;
    av_channel_layout_default(&codecCtx_->ch_layout, channels_);
    codecCtx_->sample_fmt = AV_SAMPLE_FMT_FLTP;
    codecCtx_->bit_rate = (config.audioBitrateBps > 0) ? config.audioBitrateBps : 192000;
    codecCtx_->time_base = AVRational{1, sampleRate_};
    codecCtx_->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;

    int err = avcodec_open2(codecCtx_, encoder, nullptr);
    if (err < 0) {
        outError = "avcodec_open2(AAC) failed: " + avErrToString(err);
        close();
        return false;
    }

    frameSize_ = (codecCtx_->frame_size > 0) ? codecCtx_->frame_size : 1024;

    // Explicitly bind SwrContext input to NativeAudioMixerPipeline's fixed 48kHz stereo FLT output
    // so non-48kHz or mono export configs resample/downmix cleanly with zero pitch shift or buffer overrun.
    AVChannelLayout inLayout{};
    AVChannelLayout outLayout{};
    av_channel_layout_default(&inLayout, kMixerChannels);
    av_channel_layout_default(&outLayout, channels_);
    err = swr_alloc_set_opts2(
        &swrCtx_,
        &outLayout, codecCtx_->sample_fmt, sampleRate_,
        &inLayout, AV_SAMPLE_FMT_FLT, kMixerSampleRate,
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

    // Always allocate interleavedScratch_ for mixer's fixed 2-channel 48kHz stereo output.
    interleavedScratch_.assign(static_cast<size_t>(frameSize_) * kMixerChannels, 0.0f);
    pendingPcm_.clear();
    planarFifo_.assign(static_cast<size_t>(channels_), {});
    encodedSamples_ = 0;
    mixerSamplesConsumed_ = 0;
    nextFallbackPtsSamples_ = -static_cast<int64_t>(initialPaddingSamples());
    lastEmittedPtsSamples_ = AV_NOPTS_VALUE;

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Opened FFmpeg AAC encoder (%dHz, %dch, %lldbps, frameSize=%d, initialPadding=%d, extradata=%dB)",
        sampleRate_,
        channels_,
        static_cast<long long>(codecCtx_->bit_rate),
        frameSize_,
        initialPaddingSamples(),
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

int32_t NativeOfflineAudioEncoder::initialPaddingSamples() const noexcept {
    return (codecCtx_ != nullptr && codecCtx_->initial_padding > 0)
        ? codecCtx_->initial_padding
        : 0;
}

bool NativeOfflineAudioEncoder::resampleAndEnqueueMixerBlock(
    const float* interleavedMixerStereo,
    int32_t mixerFrames,
    NativeFfmpegMp4Muxer* muxer,
    std::vector<NativeEncodedAudioPacket>* outPackets,
    std::string& outError
) {
    if (codecCtx_ == nullptr || swrCtx_ == nullptr) return true;

    const int64_t delay = swr_get_delay(swrCtx_, kMixerSampleRate);
    const int64_t maxOut = av_rescale_rnd(
        delay + std::max<int32_t>(0, mixerFrames),
        sampleRate_,
        kMixerSampleRate,
        AV_ROUND_UP
    );
    if (maxOut <= 0) return true;

    std::vector<std::vector<float>> tmp(
        static_cast<size_t>(channels_),
        std::vector<float>(static_cast<size_t>(maxOut), 0.0f)
    );
    uint8_t* outPtrs[2] = {nullptr, nullptr};
    for (int32_t ch = 0; ch < channels_; ++ch) {
        outPtrs[ch] = reinterpret_cast<uint8_t*>(tmp[static_cast<size_t>(ch)].data());
    }
    const uint8_t* inPtrs[1] = {
        (interleavedMixerStereo != nullptr && mixerFrames > 0)
            ? reinterpret_cast<const uint8_t*>(interleavedMixerStereo)
            : nullptr
    };

    const int converted = swr_convert(
        swrCtx_,
        outPtrs,
        static_cast<int>(maxOut),
        (inPtrs[0] != nullptr) ? inPtrs : nullptr,
        (inPtrs[0] != nullptr) ? mixerFrames : 0
    );
    if (converted < 0) {
        outError = "swr_convert(48k FLT->target FLTP) failed: " + avErrToString(converted);
        return false;
    }
    if (converted > 0) {
        for (int32_t ch = 0; ch < channels_; ++ch) {
            planarFifo_[static_cast<size_t>(ch)].insert(
                planarFifo_[static_cast<size_t>(ch)].end(),
                tmp[static_cast<size_t>(ch)].begin(),
                tmp[static_cast<size_t>(ch)].begin() + converted
            );
        }
    }
    return encodeQueuedPlanarFrames(/*padFinalPartial=*/false, muxer, outPackets, outError);
}

bool NativeOfflineAudioEncoder::encodeQueuedPlanarFrames(
    bool padFinalPartial,
    NativeFfmpegMp4Muxer* muxer,
    std::vector<NativeEncodedAudioPacket>* outPackets,
    std::string& outError
) {
    if (codecCtx_ == nullptr || frame_ == nullptr) return true;
    while (!planarFifo_.empty()) {
        const size_t avail = planarFifo_[0].size();
        if (avail < static_cast<size_t>(frameSize_) && (!padFinalPartial || avail == 0u)) {
            break;
        }
        int err = av_frame_make_writable(frame_);
        if (err < 0) {
            outError = "av_frame_make_writable(AAC) failed: " + avErrToString(err);
            return false;
        }
        const size_t take = std::min(avail, static_cast<size_t>(frameSize_));
        for (int32_t ch = 0; ch < channels_; ++ch) {
            auto* dst = reinterpret_cast<float*>(frame_->data[ch]);
            std::memcpy(dst, planarFifo_[static_cast<size_t>(ch)].data(), take * sizeof(float));
            if (take < static_cast<size_t>(frameSize_)) {
                std::memset(dst + take, 0, (static_cast<size_t>(frameSize_) - take) * sizeof(float));
            }
            planarFifo_[static_cast<size_t>(ch)].erase(
                planarFifo_[static_cast<size_t>(ch)].begin(),
                planarFifo_[static_cast<size_t>(ch)].begin() + static_cast<std::ptrdiff_t>(take)
            );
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
        if (padFinalPartial) break;
    }
    return true;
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

    const int64_t safeTotalUs = std::max<int64_t>(0, totalDurationUs);
    const int64_t clampedTargetUs = std::min(std::max<int64_t>(0, targetTimelineUs), safeTotalUs);

    // Fast 1:1 path when encoder matches mixer's native 48,000 Hz rate.
    if (sampleRate_ == kMixerSampleRate) {
        const int64_t targetSamples = (clampedTargetUs * static_cast<int64_t>(kMixerSampleRate)) / 1000000LL;
        const int64_t totalSamples = (safeTotalUs * static_cast<int64_t>(kMixerSampleRate)) / 1000000LL;

        while (encodedSamples_ < targetSamples) {
            const int64_t chunkStartUs = (encodedSamples_ * 1000000LL) / static_cast<int64_t>(kMixerSampleRate);
            const int64_t remainingTotalSamples = totalSamples - encodedSamples_;
            const int32_t validFrames = static_cast<int32_t>(
                std::clamp<int64_t>(remainingTotalSamples, 0, frameSize_)
            );

            std::fill(interleavedScratch_.begin(), interleavedScratch_.end(), 0.0f);
            if (validFrames > 0) {
                if (syntheticTone_ && mixer.trackCount() == 0) {
                    for (int32_t i = 0; i < validFrames; ++i) {
                        const double t = static_cast<double>(encodedSamples_ + i) / static_cast<double>(kMixerSampleRate);
                        const float sample = static_cast<float>(std::sin(kTwoPi * 440.0 * t) * 0.25);
                        interleavedScratch_[static_cast<size_t>(i) * kMixerChannels] = sample;
                        interleavedScratch_[static_cast<size_t>(i) * kMixerChannels + 1] = sample;
                    }
                } else {
                    mixer.renderOfflineFrames(chunkStartUs, interleavedScratch_.data(), validFrames);
                }
            }

            if (!encodeSingleInterleavedFrame(interleavedScratch_.data(), muxer, outPackets, outError)) {
                return false;
            }
            mixerSamplesConsumed_ += frameSize_;
        }
        return true;
    }

    // Resampling path for non-48kHz targets (e.g. 44.1kHz): render exact 48kHz stereo blocks from
    // mixer and feed through SwrContext + planarFifo_ so pitch, duration, and buffer bounds stay exact.
    const int64_t targetMixerSamples = (clampedTargetUs * static_cast<int64_t>(kMixerSampleRate)) / 1000000LL;
    const int64_t totalMixerSamples = (safeTotalUs * static_cast<int64_t>(kMixerSampleRate)) / 1000000LL;

    while (mixerSamplesConsumed_ < targetMixerSamples) {
        const int64_t chunkStartUs = (mixerSamplesConsumed_ * 1000000LL) / static_cast<int64_t>(kMixerSampleRate);
        const int32_t pullFrames = static_cast<int32_t>(
            std::clamp<int64_t>(totalMixerSamples - mixerSamplesConsumed_, 1, frameSize_)
        );

        std::fill(interleavedScratch_.begin(), interleavedScratch_.end(), 0.0f);
        if (syntheticTone_ && mixer.trackCount() == 0) {
            for (int32_t i = 0; i < pullFrames; ++i) {
                const double t = static_cast<double>(mixerSamplesConsumed_ + i) / static_cast<double>(kMixerSampleRate);
                const float sample = static_cast<float>(std::sin(kTwoPi * 440.0 * t) * 0.25);
                interleavedScratch_[static_cast<size_t>(i) * kMixerChannels] = sample;
                interleavedScratch_[static_cast<size_t>(i) * kMixerChannels + 1] = sample;
            }
        } else {
            mixer.renderOfflineFrames(chunkStartUs, interleavedScratch_.data(), pullFrames);
        }

        mixerSamplesConsumed_ += pullFrames;
        if (!resampleAndEnqueueMixerBlock(interleavedScratch_.data(), pullFrames, muxer, outPackets, outError)) {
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
    if (sampleRate_ != kMixerSampleRate) {
        if (!resampleAndEnqueueMixerBlock(nullptr, 0, &muxer, nullptr, outError)) return false;
        if (!encodeQueuedPlanarFrames(/*padFinalPartial=*/true, &muxer, nullptr, outError)) return false;
    }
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
    if (sampleRate_ != kMixerSampleRate) {
        if (!resampleAndEnqueueMixerBlock(nullptr, 0, nullptr, &outPackets, outError)) return false;
        if (!encodeQueuedPlanarFrames(/*padFinalPartial=*/true, nullptr, &outPackets, outError)) return false;
    }
    const int err = avcodec_send_frame(codecCtx_, nullptr);
    if (err < 0 && err != AVERROR_EOF) {
        outError = "avcodec_send_frame(AAC flush) failed: " + avErrToString(err);
        return false;
    }
    return drainEncodedPackets(nullptr, &outPackets, outError);
}

bool NativeOfflineAudioEncoder::encodeSingleInterleavedFrame(
    const float* interleavedFrame,
    NativeFfmpegMp4Muxer* muxer,
    std::vector<NativeEncodedAudioPacket>* outPackets,
    std::string& outError
) {
    if (codecCtx_ == nullptr || frame_ == nullptr || packet_ == nullptr || swrCtx_ == nullptr) {
        return true;
    }
    if (sampleRate_ != kMixerSampleRate) {
        return resampleAndEnqueueMixerBlock(interleavedFrame, frameSize_, muxer, outPackets, outError);
    }
    int err = av_frame_make_writable(frame_);
    if (err < 0) {
        outError = "av_frame_make_writable(AAC) failed: " + avErrToString(err);
        return false;
    }
    const uint8_t* inPtrs[1] = {reinterpret_cast<const uint8_t*>(interleavedFrame)};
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
    return drainEncodedPackets(muxer, outPackets, outError);
}

bool NativeOfflineAudioEncoder::encodeInterleavedPcm(
    const float* interleavedStereoPcm,
    int32_t frameCount,
    NativeFfmpegMp4Muxer& muxer,
    std::string& outError
) {
    if (codecCtx_ == nullptr || interleavedStereoPcm == nullptr || frameCount <= 0) {
        return true;
    }
    // Caller contract: interleaved 48kHz stereo (kMixerChannels == 2) float32 PCM.
    const size_t samplesPerFrame = static_cast<size_t>(std::max(1, frameSize_)) * kMixerChannels;
    const size_t incomingSamples = static_cast<size_t>(frameCount) * kMixerChannels;

    pendingPcm_.insert(pendingPcm_.end(), interleavedStereoPcm, interleavedStereoPcm + incomingSamples);

    size_t consumed = 0;
    while (pendingPcm_.size() - consumed >= samplesPerFrame) {
        if (!encodeSingleInterleavedFrame(pendingPcm_.data() + consumed, &muxer, nullptr, outError)) {
            return false;
        }
        consumed += samplesPerFrame;
    }
    if (consumed > 0) {
        pendingPcm_.erase(pendingPcm_.begin(), pendingPcm_.begin() + static_cast<std::ptrdiff_t>(consumed));
    }
    return true;
}

bool NativeOfflineAudioEncoder::flushInterleavedPcm(
    NativeFfmpegMp4Muxer& muxer,
    std::string& outError
) {
    if (codecCtx_ == nullptr) return true;
    const size_t samplesPerFrame = static_cast<size_t>(std::max(1, frameSize_)) * kMixerChannels;
    if (!pendingPcm_.empty()) {
        std::fill(interleavedScratch_.begin(), interleavedScratch_.end(), 0.0f);
        const size_t copyCount = std::min(pendingPcm_.size(), samplesPerFrame);
        std::memcpy(interleavedScratch_.data(), pendingPcm_.data(), copyCount * sizeof(float));
        pendingPcm_.clear();
        if (!encodeSingleInterleavedFrame(interleavedScratch_.data(), &muxer, nullptr, outError)) {
            return false;
        }
    }
    return flush(muxer, outError);
}

bool NativeOfflineAudioEncoder::drainEncodedPackets(
    NativeFfmpegMp4Muxer* muxer,
    std::vector<NativeEncodedAudioPacket>* outPackets,
    std::string& outError
) {
    const int32_t safeSr = std::max<int32_t>(1, sampleRate_);
    while (true) {
        const int err = avcodec_receive_packet(codecCtx_, packet_);
        if (err == AVERROR(EAGAIN) || err == AVERROR_EOF) {
            return true;
        }
        if (err < 0) {
            outError = "avcodec_receive_packet(AAC) failed: " + avErrToString(err);
            return false;
        }

        // Preserve AAC priming packet PTS (e.g. -1024 samples matching codecCtx_->initial_padding)
        // instead of clamping to 0 (which previously collided with packet #1 at pts=0).
        const int64_t durSamples = (packet_->duration > 0) ? packet_->duration : frameSize_;
        int64_t ptsSamples = (packet_->pts != AV_NOPTS_VALUE) ? packet_->pts : nextFallbackPtsSamples_;
        if (lastEmittedPtsSamples_ != AV_NOPTS_VALUE && ptsSamples <= lastEmittedPtsSamples_) {
            ptsSamples = lastEmittedPtsSamples_ + durSamples;
        }
        lastEmittedPtsSamples_ = ptsSamples;
        nextFallbackPtsSamples_ = ptsSamples + durSamples;

        const int64_t ptsUs = av_rescale_q_rnd(
            ptsSamples,
            AVRational{1, safeSr},
            AVRational{1, 1000000},
            AV_ROUND_NEAR_INF
        );
        const int64_t durUs = av_rescale_q_rnd(
            durSamples,
            AVRational{1, safeSr},
            AVRational{1, 1000000},
            AV_ROUND_NEAR_INF
        );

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
    pendingPcm_.clear();
    planarFifo_.clear();
    encodedSamples_ = 0;
    mixerSamplesConsumed_ = 0;
    nextFallbackPtsSamples_ = 0;
    lastEmittedPtsSamples_ = AV_NOPTS_VALUE;
}

} // namespace flowcut
