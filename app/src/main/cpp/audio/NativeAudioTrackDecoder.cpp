#include "audio/NativeAudioTrackDecoder.h"
#include "audio/NativeAudioLimiter.h"
#include "core/NativeKeyframeEvaluator.h"

#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstring>

extern "C" {
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutAudioDec";
constexpr float kPi = 3.14159265358979323846f;
constexpr float kMinSpeed = audio_dsp::kMinAudioSpeed;   // 0.1x (matches ClipAudioContributor.kt)
constexpr float kMaxSpeed = audio_dsp::kMaxAudioSpeed;   // 10.0x (matches ClipAudioContributor.kt)
constexpr float kMaxWsolaSpeed = audio_dsp::kMaxWsolaSpeed; // 4.0x WSOLA ceiling; >4x uses anti-aliased decimation

int64_t framesToUsExact(double frames) noexcept {
    return static_cast<int64_t>(
        std::llround((frames * 1000000.0) / static_cast<double>(NativeAudioTrackDecoder::kOutputSampleRate))
    );
}

} // namespace

NativeAudioTrackDecoder::~NativeAudioTrackDecoder() {
    close();
}

float NativeAudioTrackDecoder::computeEnvelopeGain(
    int64_t localUs,
    int64_t clipDurationUs,
    int64_t fadeInUs,
    int64_t fadeOutUs,
    float volume,
    bool muted,
    const NativeAnimationSpec* animation
) noexcept {
    if (muted || !std::isfinite(volume) || volume <= 0.0001f || clipDurationUs <= 0) {
        return 0.0f;
    }
    const float perceptualGain = audio_dsp::computePerceptualGain(volume);
    if (perceptualGain <= 0.0001f) {
        return 0.0f;
    }
    const int64_t safeLocal = std::clamp<int64_t>(localUs, 0, clipDurationUs);

    int64_t effFadeIn = std::max<int64_t>(0, fadeInUs);
    int64_t effFadeOut = std::max<int64_t>(0, fadeOutUs);
    const int64_t totalFade = effFadeIn + effFadeOut;
    if (totalFade > clipDurationUs && totalFade > 0) {
        const double scale = static_cast<double>(clipDurationUs) / static_cast<double>(totalFade);
        effFadeIn = static_cast<int64_t>(std::llround(static_cast<double>(effFadeIn) * scale));
        effFadeOut = clipDurationUs - effFadeIn;
    }

    float env = 1.0f;
    if (effFadeIn > 0 && safeLocal < effFadeIn) {
        env *= static_cast<float>(safeLocal) / static_cast<float>(effFadeIn);
    }
    const int64_t remainingUs = clipDurationUs - safeLocal;
    if (effFadeOut > 0 && remainingUs < effFadeOut) {
        env *= static_cast<float>(remainingUs) / static_cast<float>(effFadeOut);
    }

    float animGain = 1.0f;
    if (animation != nullptr &&
        (animation->inType > 0 || animation->outType > 0 || animation->loopType > 0)) {
        animGain = NativeKeyframeEvaluator::evaluateAudioAnimationGain(*animation, safeLocal, clipDurationUs);
    }

    return perceptualGain * std::clamp(env, 0.0f, 1.0f) * animGain;
}

float NativeAudioTrackDecoder::computeEqualPowerCrossfadeGain(
    int64_t timelineUs,
    int64_t transStartUs,
    int64_t transEndUs,
    bool isOutgoing
) noexcept {
    const int64_t durUs = transEndUs - transStartUs;
    if (durUs <= 0 || timelineUs < transStartUs || timelineUs > transEndUs) {
        return 1.0f;
    }
    const double p = std::clamp(
        static_cast<double>(timelineUs - transStartUs) / static_cast<double>(durUs),
        0.0,
        1.0
    );
    const double angle = p * (static_cast<double>(kPi) * 0.5);
    return isOutgoing
        ? static_cast<float>(std::cos(angle))
        : static_cast<float>(std::sin(angle));
}

bool NativeAudioTrackDecoder::ensureSwrForFormat(
    int sampleRate,
    AVSampleFormat sampleFmt,
    const AVChannelLayout& inLayout
) {
    const int safeSr = (sampleRate > 0) ? sampleRate : kOutputSampleRate;
    const AVSampleFormat safeFmt = (sampleFmt != AV_SAMPLE_FMT_NONE) ? sampleFmt : AV_SAMPLE_FMT_FLTP;

    if (swrCtx_ != nullptr &&
        swrInLayoutValid_ &&
        swrInSampleRate_ == safeSr &&
        swrInSampleFmt_ == safeFmt &&
        av_channel_layout_compare(&inLayout, &swrInLayout_) == 0) {
        return true;
    }

    if (swrCtx_ != nullptr) {
        __android_log_print(
            ANDROID_LOG_INFO, kLogTag,
            "Dynamic SwrContext re-init (HE-AAC/format change): %dHz/ch=%d/fmt=%d -> %dHz/ch=%d/fmt=%d",
            swrInSampleRate_,
            swrInLayoutValid_ ? swrInLayout_.nb_channels : 0,
            static_cast<int>(swrInSampleFmt_),
            safeSr,
            inLayout.nb_channels,
            static_cast<int>(safeFmt)
        );
        swr_free(&swrCtx_);
        swrCtx_ = nullptr;
    }
    if (swrInLayoutValid_) {
        av_channel_layout_uninit(&swrInLayout_);
        swrInLayoutValid_ = false;
    }

    AVChannelLayout outLayout{};
    av_channel_layout_default(&outLayout, kOutputChannels);

    SwrContext* swr = nullptr;
    const int swrRes = swr_alloc_set_opts2(
        &swr,
        &outLayout,
        AV_SAMPLE_FMT_FLT,
        kOutputSampleRate,
        &inLayout,
        safeFmt,
        safeSr,
        0,
        nullptr
    );
    av_channel_layout_uninit(&outLayout);

    if (swrRes >= 0 && swr != nullptr && inLayout.nb_channels > 2) {
        av_opt_set_double(swr, "rematrix_maxval", 1.0, 0);
        av_opt_set_double(swr, "lfe_mix_level", 0.5, 0);
    }

    if (swrRes < 0 || swr == nullptr || swr_init(swr) < 0) {
        if (swr != nullptr) swr_free(&swr);
        return false;
    }

    if (av_channel_layout_copy(&swrInLayout_, &inLayout) < 0) {
        swr_free(&swr);
        return false;
    }
    swrCtx_ = swr;
    swrInSampleRate_ = safeSr;
    swrInSampleFmt_ = safeFmt;
    swrInLayoutValid_ = true;
    return true;
}

bool NativeAudioTrackDecoder::open(int fd, int64_t length) {
    close();
    if (fd < 0) return false;

    if (!demuxer_.openFromFd(fd, length, false)) {
        return false;
    }
    if (!demuxer_.selectStream(NativeMediaKind::Audio, /*enableBitstreamFilter=*/false)) {
        demuxer_.close();
        return false;
    }

    const AVCodecParameters* par = demuxer_.activeCodecParameters();
    if (par == nullptr) {
        demuxer_.close();
        return false;
    }

    const AVCodec* decoder = avcodec_find_decoder(par->codec_id);
    if (decoder == nullptr) {
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "No FFmpeg audio decoder found for codec_id=%d", static_cast<int>(par->codec_id)
        );
        demuxer_.close();
        return false;
    }

    codecCtx_ = avcodec_alloc_context3(decoder);
    if (!codecCtx_) {
        close();
        return false;
    }
    if (avcodec_parameters_to_context(codecCtx_, par) < 0 ||
        avcodec_open2(codecCtx_, decoder, nullptr) < 0) {
        close();
        return false;
    }

    AVChannelLayout inLayout{};
    if (codecCtx_->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&inLayout, &codecCtx_->ch_layout);
    } else {
        av_channel_layout_default(&inLayout, std::max(1, par->ch_layout.nb_channels));
    }

    const int inSampleRate = (codecCtx_->sample_rate > 0) ? codecCtx_->sample_rate : kOutputSampleRate;
    const AVSampleFormat inSampleFmt = (codecCtx_->sample_fmt != AV_SAMPLE_FMT_NONE)
        ? codecCtx_->sample_fmt
        : AV_SAMPLE_FMT_FLTP;

    const bool swrOk = ensureSwrForFormat(inSampleRate, inSampleFmt, inLayout);
    av_channel_layout_uninit(&inLayout);
    if (!swrOk) {
        close();
        return false;
    }

    packet_ = av_packet_alloc();
    frame_ = av_frame_alloc();
    if (!packet_ || !frame_) {
        close();
        return false;
    }

    // Precompute Hann window once for WSOLA non-1.0x playback.
    hannWindow_.resize(kWsolaWindowFrames);
    for (int32_t i = 0; i < kWsolaWindowFrames; ++i) {
        hannWindow_[i] = 0.5f * (1.0f - std::cos(2.0f * kPi * static_cast<float>(i) / static_cast<float>(kWsolaWindowFrames)));
    }
    resetWsolaState();
    pcmFifo_.clear();
    pcmReadFrameOffset_ = 0;
    sourceAnchorUs_ = 0;
    pcmTotalDroppedFrames_ = 0;
    currentSourceUs_ = 0;
    inputEos_ = false;
    eof_ = false;
    return true;
}

void NativeAudioTrackDecoder::close() {
    if (swrCtx_ != nullptr) {
        swr_free(&swrCtx_);
        swrCtx_ = nullptr;
    }
    if (swrInLayoutValid_) {
        av_channel_layout_uninit(&swrInLayout_);
        swrInLayoutValid_ = false;
    }
    swrInSampleRate_ = 0;
    swrInSampleFmt_ = AV_SAMPLE_FMT_NONE;
    if (frame_ != nullptr) {
        av_frame_free(&frame_);
        frame_ = nullptr;
    }
    if (packet_ != nullptr) {
        av_packet_free(&packet_);
        packet_ = nullptr;
    }
    if (codecCtx_ != nullptr) {
        avcodec_free_context(&codecCtx_);
        codecCtx_ = nullptr;
    }
    demuxer_.close();
    pcmFifo_.clear();
    pcmReadFrameOffset_ = 0;
    resetWsolaState();
    sourceAnchorUs_ = 0;
    pcmTotalDroppedFrames_ = 0;
    currentSourceUs_ = 0;
    inputEos_ = false;
    eof_ = false;
}

void NativeAudioTrackDecoder::resetWsolaState() {
    wsolaOverlap_.assign(static_cast<size_t>(kWsolaHopFrames) * kOutputChannels, 0.0f);
    wsolaOutFifo_.clear();
    wsolaOutReadOffset_ = 0;
    wsolaInputPosFrames_ = 0.0;
    wsolaPrimed_ = false;
    wsolaEofFlushed_ = false;
    highSpeedInputPosFrames_ = 0.0;
    lastSpeedMode_ = 0;
    lastOutputSampleL_ = 0.0f;
    lastOutputSampleR_ = 0.0f;
    modeSwitchFadeRemaining_ = 0;
}

bool NativeAudioTrackDecoder::seekToSourceUs(int64_t sourceUs) {
    if (!isOpen()) return false;
    const int64_t safeTarget = std::max<int64_t>(0, sourceUs);
    demuxer_.seekToUs(safeTarget);
    avcodec_flush_buffers(codecCtx_);

    // Flush internal SwrContext delay buffer cleanly by re-initializing.
    swr_init(swrCtx_);

    pcmFifo_.clear();
    pcmReadFrameOffset_ = 0;
    resetWsolaState();
    inputEos_ = false;
    eof_ = false;
    sourceAnchorUs_ = safeTarget;
    pcmTotalDroppedFrames_ = 0;
    currentSourceUs_ = safeTarget;

    // Preroll and discard decoded samples strictly before safeTarget (frame-accurate seek).
    // Align with NativeFfmpegDemuxer: clamp negative audioStartTimeUs (MP4 edit lists / AAC priming)
    // to 0 so negative priming offsets never shift seek/playback forward by +21..44ms.
    AVStream* stream = demuxer_.activeStream();
    const int64_t startUs = std::max<int64_t>(0, demuxer_.streamInfo().audioStartTimeUs);
    int guard = 0;
    while (!eof_ && guard++ < 512) {
        int64_t pktPtsUs = 0;
        bool isKey = false;
        const int readRes = demuxer_.readNextPacket(packet_, pktPtsUs, isKey);
        if (readRes <= 0) {
            avcodec_send_packet(codecCtx_, nullptr);
            inputEos_ = true;
            break;
        }
        avcodec_send_packet(codecCtx_, packet_);
        av_packet_unref(packet_);

        bool reachedTarget = false;
        while (true) {
            const int recRes = avcodec_receive_frame(codecCtx_, frame_);
            if (recRes == AVERROR(EAGAIN) || recRes == AVERROR_EOF) break;
            if (recRes < 0) {
                eof_ = true;
                return false;
            }

            int64_t framePtsUs = safeTarget;
            if (stream != nullptr && frame_->best_effort_timestamp != AV_NOPTS_VALUE) {
                const int64_t rawUs = av_rescale_q(
                    frame_->best_effort_timestamp,
                    stream->time_base,
                    AVRational{1, 1000000}
                );
                framePtsUs = std::max<int64_t>(0, rawUs - startUs);
            }
            const int64_t frameDurUs = (frame_->sample_rate > 0)
                ? (static_cast<int64_t>(frame_->nb_samples) * 1000000LL) / frame_->sample_rate
                : 0;

            if (framePtsUs + frameDurUs <= safeTarget) {
                continue;
            }

            const size_t beforeFrames = pcmFifo_.size() / kOutputChannels;
            appendResampledFrame(frame_);
            const size_t afterFrames = pcmFifo_.size() / kOutputChannels;

            if (framePtsUs < safeTarget && afterFrames > beforeFrames) {
                const int64_t skipUs = safeTarget - framePtsUs;
                const size_t skipFrames = static_cast<size_t>(
                    (skipUs * kOutputSampleRate) / 1000000LL
                );
                const size_t added = afterFrames - beforeFrames;
                pcmReadFrameOffset_ = std::min(pcmReadFrameOffset_ + std::min(skipFrames, added), afterFrames);
            }
            reachedTarget = true;
        }
        if (reachedTarget) break;
    }

    currentSourceUs_ = safeTarget;
    return true;
}

bool NativeAudioTrackDecoder::appendResampledFrame(const AVFrame* frame) {
    if (frame == nullptr || frame->nb_samples <= 0) return false;

    const int frameSr = (frame->sample_rate > 0)
        ? frame->sample_rate
        : ((codecCtx_ != nullptr && codecCtx_->sample_rate > 0) ? codecCtx_->sample_rate : kOutputSampleRate);
    const AVSampleFormat frameFmt = (frame->format != AV_SAMPLE_FMT_NONE)
        ? static_cast<AVSampleFormat>(frame->format)
        : swrInSampleFmt_;

    AVChannelLayout frameLayout{};
    if (frame->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&frameLayout, &frame->ch_layout);
    } else if (codecCtx_ != nullptr && codecCtx_->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&frameLayout, &codecCtx_->ch_layout);
    } else {
        av_channel_layout_default(&frameLayout, kOutputChannels);
    }

    const bool swrReady = ensureSwrForFormat(frameSr, frameFmt, frameLayout);
    av_channel_layout_uninit(&frameLayout);
    if (!swrReady || swrCtx_ == nullptr) return false;

    const int64_t delay = swr_get_delay(swrCtx_, frameSr);
    const int64_t maxOutFrames = av_rescale_rnd(
        delay + frame->nb_samples,
        kOutputSampleRate,
        frameSr,
        AV_ROUND_UP
    );
    if (maxOutFrames <= 0) return false;

    const size_t prevSamples = pcmFifo_.size();
    pcmFifo_.resize(prevSamples + static_cast<size_t>(maxOutFrames) * kOutputChannels);
    uint8_t* outPtrs[1] = {reinterpret_cast<uint8_t*>(pcmFifo_.data() + prevSamples)};

    const int convertedFrames = swr_convert(
        swrCtx_,
        outPtrs,
        static_cast<int>(maxOutFrames),
        const_cast<const uint8_t**>(frame->extended_data),
        frame->nb_samples
    );
    if (convertedFrames < 0) {
        pcmFifo_.resize(prevSamples);
        return false;
    }
    pcmFifo_.resize(prevSamples + static_cast<size_t>(convertedFrames) * kOutputChannels);
    return convertedFrames > 0;
}

bool NativeAudioTrackDecoder::decodeMoreSourceFrames(int32_t minFramesNeeded) {
    if (!isOpen() || eof_) return false;

    // Compact consumed prefix before appending new PCM frames.
    if (pcmReadFrameOffset_ > 0) {
        const size_t consumedSamples = pcmReadFrameOffset_ * kOutputChannels;
        if (consumedSamples >= pcmFifo_.size()) {
            pcmFifo_.clear();
        } else if (consumedSamples > 4096) {
            pcmFifo_.erase(pcmFifo_.begin(), pcmFifo_.begin() + static_cast<ptrdiff_t>(consumedSamples));
        } else {
            // Keep small prefix until threshold to minimize memmoves
        }
        if (pcmFifo_.empty() || consumedSamples > 4096) {
            pcmReadFrameOffset_ = 0;
        }
    }

    int iterations = 0;
    while (static_cast<int32_t>((pcmFifo_.size() / kOutputChannels) - pcmReadFrameOffset_) < minFramesNeeded &&
           !eof_ && iterations++ < 64) {
        bool gotFrame = false;
        while (true) {
            const int recRes = avcodec_receive_frame(codecCtx_, frame_);
            if (recRes == AVERROR(EAGAIN)) break;
            if (recRes == AVERROR_EOF) {
                // Flush remaining samples from SwrContext tail.
                const int64_t tailDelay = swr_get_delay(swrCtx_, kOutputSampleRate);
                if (tailDelay > 0) {
                    const size_t prevSamples = pcmFifo_.size();
                    pcmFifo_.resize(prevSamples + static_cast<size_t>(tailDelay + 64) * kOutputChannels);
                    uint8_t* outPtrs[1] = {reinterpret_cast<uint8_t*>(pcmFifo_.data() + prevSamples)};
                    const int flushed = swr_convert(
                        swrCtx_, outPtrs, static_cast<int>(tailDelay + 64), nullptr, 0
                    );
                    if (flushed > 0) {
                        pcmFifo_.resize(prevSamples + static_cast<size_t>(flushed) * kOutputChannels);
                    } else {
                        pcmFifo_.resize(prevSamples);
                    }
                }
                eof_ = true;
                break;
            }
            if (recRes < 0) {
                eof_ = true;
                return false;
            }
            appendResampledFrame(frame_);
            gotFrame = true;
        }

        if (eof_) break;
        if (gotFrame) continue;

        if (!inputEos_) {
            int64_t pktPtsUs = 0;
            bool isKey = false;
            const int readRes = demuxer_.readNextPacket(packet_, pktPtsUs, isKey);
            if (readRes > 0) {
                avcodec_send_packet(codecCtx_, packet_);
                av_packet_unref(packet_);
            } else {
                avcodec_send_packet(codecCtx_, nullptr);
                inputEos_ = true;
            }
        } else {
            eof_ = true;
        }
    }

    return ((pcmFifo_.size() / kOutputChannels) > pcmReadFrameOffset_);
}

int32_t NativeAudioTrackDecoder::produceWsolaFrames(float* outStereo, int32_t requestedFrames, float speed) {
    const float clampedSpeed = std::clamp(speed, kMinSpeed, kMaxWsolaSpeed);
    const double analysisHop = static_cast<double>(kWsolaHopFrames) * static_cast<double>(clampedSpeed);

    int32_t written = 0;
    while (written < requestedFrames) {
        // 1) Drain already-synthesized WSOLA output FIFO first.
        const size_t availOutFrames = (wsolaOutFifo_.size() / kOutputChannels) - wsolaOutReadOffset_;
        if (availOutFrames > 0) {
            const int32_t take = std::min<int32_t>(requestedFrames - written, static_cast<int32_t>(availOutFrames));
            std::memcpy(
                outStereo + static_cast<size_t>(written) * kOutputChannels,
                wsolaOutFifo_.data() + wsolaOutReadOffset_ * kOutputChannels,
                static_cast<size_t>(take) * kOutputChannels * sizeof(float)
            );
            wsolaOutReadOffset_ += static_cast<size_t>(take);
            written += take;
            if (wsolaOutReadOffset_ * kOutputChannels >= wsolaOutFifo_.size()) {
                wsolaOutFifo_.clear();
                wsolaOutReadOffset_ = 0;
            }
            const size_t remOutFrames = (wsolaOutFifo_.size() / kOutputChannels) - wsolaOutReadOffset_;
            const double effectiveSrcFrames = std::max(
                0.0,
                static_cast<double>(pcmTotalDroppedFrames_) + wsolaInputPosFrames_ -
                    static_cast<double>(remOutFrames) * static_cast<double>(clampedSpeed)
            );
            currentSourceUs_ = sourceAnchorUs_ + framesToUsExact(effectiveSrcFrames);
            continue;
        }

        // 2) Ensure enough source PCM frames for one WSOLA analysis window + search margin.
        const int32_t neededFrames = kWsolaWindowFrames + kWsolaSearchFrames + static_cast<int32_t>(std::ceil(analysisHop)) + 64;
        decodeMoreSourceFrames(neededFrames);

        const size_t availInFrames = (pcmFifo_.size() / kOutputChannels) - pcmReadFrameOffset_;
        if (availInFrames < static_cast<size_t>(kWsolaWindowFrames)) {
            if (!eof_ || wsolaEofFlushed_) {
                break;
            }
            // Flush final < 960-sample tail cleanly at EOF using zero-padded Hann overlap-add
            // instead of silently dropping the last ~20ms of audio.
            wsolaEofFlushed_ = true;
            const int32_t nominalStart = std::max<int32_t>(0, static_cast<int32_t>(std::llround(wsolaInputPosFrames_)));
            const size_t startU = static_cast<size_t>(nominalStart);
            const size_t availTail = (startU < availInFrames)
                ? std::min<size_t>(static_cast<size_t>(kWsolaWindowFrames), availInFrames - startU)
                : 0u;
            if (!wsolaPrimed_ && availTail == 0u) {
                break;
            }

            std::vector<float> tailWin(static_cast<size_t>(kWsolaWindowFrames) * kOutputChannels, 0.0f);
            if (availTail > 0u) {
                const float* tailSrc = pcmFifo_.data() + (pcmReadFrameOffset_ + startU) * kOutputChannels;
                std::memcpy(tailWin.data(), tailSrc, availTail * kOutputChannels * sizeof(float));
            }

            const size_t emitFrames = wsolaPrimed_
                ? std::max<size_t>(static_cast<size_t>(kWsolaHopFrames), availTail)
                : availTail;
            wsolaOutFifo_.resize(emitFrames * kOutputChannels, 0.0f);
            const size_t firstHalf = std::min<size_t>(emitFrames, static_cast<size_t>(kWsolaHopFrames));
            for (size_t i = 0; i < firstHalf; ++i) {
                const float wIn = hannWindow_[i];
                const size_t idx = i * kOutputChannels;
                if (wsolaPrimed_) {
                    wsolaOutFifo_[idx] = wsolaOverlap_[idx] + tailWin[idx] * wIn;
                    wsolaOutFifo_[idx + 1] = wsolaOverlap_[idx + 1] + tailWin[idx + 1] * wIn;
                } else {
                    wsolaOutFifo_[idx] = tailWin[idx];
                    wsolaOutFifo_[idx + 1] = tailWin[idx + 1];
                }
            }
            for (size_t i = firstHalf; i < emitFrames; ++i) {
                const float wTail = hannWindow_[i];
                const size_t idx = i * kOutputChannels;
                wsolaOutFifo_[idx] = tailWin[idx] * wTail;
                wsolaOutFifo_[idx + 1] = tailWin[idx + 1] * wTail;
            }
            wsolaOutReadOffset_ = 0;
            wsolaPrimed_ = false;
            std::fill(wsolaOverlap_.begin(), wsolaOverlap_.end(), 0.0f);

            pcmReadFrameOffset_ += availInFrames;
            pcmTotalDroppedFrames_ += static_cast<int64_t>(availInFrames);
            wsolaInputPosFrames_ = 0.0;
            continue;
        }

        const float* inBase = pcmFifo_.data() + pcmReadFrameOffset_ * kOutputChannels;
        const int32_t maxStart = static_cast<int32_t>(availInFrames) - kWsolaWindowFrames;
        const int32_t nominalStart = std::clamp<int32_t>(
            static_cast<int32_t>(std::llround(wsolaInputPosFrames_)),
            0,
            maxStart
        );

        int32_t bestStart = nominalStart;
        if (wsolaPrimed_) {
            // Energy-normalized cross-correlation (NCC) with silence epsilon guard so loud
            // transients never bias search offsets and silent spans stay locked at nominalStart.
            float refEnergy = 0.0f;
            for (int32_t i = 0; i < kWsolaHopFrames; i += 4) {
                const float refL = wsolaOverlap_[static_cast<size_t>(i) * 2];
                const float refR = wsolaOverlap_[static_cast<size_t>(i) * 2 + 1];
                refEnergy += refL * refL + refR * refR;
            }
            if (refEnergy > 1e-8f) {
                const int32_t searchLo = std::max<int32_t>(0, nominalStart - kWsolaSearchFrames);
                const int32_t searchHi = std::min<int32_t>(maxStart, nominalStart + kWsolaSearchFrames);
                float bestNcc = -2.0f;
                for (int32_t cand = searchLo; cand <= searchHi; cand += 4) {
                    float dot = 0.0f;
                    float candEnergy = 0.0f;
                    const float* candPtr = inBase + static_cast<size_t>(cand) * kOutputChannels;
                    for (int32_t i = 0; i < kWsolaHopFrames; i += 4) {
                        const float refL = wsolaOverlap_[static_cast<size_t>(i) * 2];
                        const float refR = wsolaOverlap_[static_cast<size_t>(i) * 2 + 1];
                        const float curL = candPtr[static_cast<size_t>(i) * 2];
                        const float curR = candPtr[static_cast<size_t>(i) * 2 + 1];
                        dot += refL * curL + refR * curR;
                        candEnergy += curL * curL + curR * curR;
                    }
                    const float denom = std::sqrt(refEnergy * candEnergy + 1e-12f);
                    const float ncc = dot / denom;
                    if (ncc > bestNcc) {
                        bestNcc = ncc;
                        bestStart = cand;
                    }
                }
            }
        }

        // Overlap-add first half with previous tail, store second half as next overlap tail.
        const float* seg = inBase + static_cast<size_t>(bestStart) * kOutputChannels;
        wsolaOutFifo_.resize(static_cast<size_t>(kWsolaHopFrames) * kOutputChannels);
        for (int32_t i = 0; i < kWsolaHopFrames; ++i) {
            const float wIn = hannWindow_[i];
            const size_t idx = static_cast<size_t>(i) * kOutputChannels;
            if (wsolaPrimed_) {
                wsolaOutFifo_[idx] = wsolaOverlap_[idx] + seg[idx] * wIn;
                wsolaOutFifo_[idx + 1] = wsolaOverlap_[idx + 1] + seg[idx + 1] * wIn;
            } else {
                wsolaOutFifo_[idx] = seg[idx];
                wsolaOutFifo_[idx + 1] = seg[idx + 1];
            }
            const float wTail = hannWindow_[i + kWsolaHopFrames];
            const size_t tailIdx = static_cast<size_t>(i + kWsolaHopFrames) * kOutputChannels;
            wsolaOverlap_[idx] = seg[tailIdx] * wTail;
            wsolaOverlap_[idx + 1] = seg[tailIdx + 1] * wTail;
        }
        wsolaOutReadOffset_ = 0;
        wsolaPrimed_ = true;

        // Deterministic strict phase accumulator: advance nominal input position by analysisHop
        // (NEVER bestStart + analysisHop) so search offsets can NEVER accumulate into timing drift.
        wsolaInputPosFrames_ += analysisHop;
        const int32_t dropFrames = std::max<int32_t>(
            0,
            static_cast<int32_t>(std::floor(wsolaInputPosFrames_)) - kWsolaSearchFrames
        );
        if (dropFrames > 0) {
            const size_t actualDrop = std::min<size_t>(static_cast<size_t>(dropFrames), availInFrames);
            pcmReadFrameOffset_ += actualDrop;
            wsolaInputPosFrames_ -= static_cast<double>(actualDrop);
            pcmTotalDroppedFrames_ += static_cast<int64_t>(actualDrop);
        }
    }

    return written;
}

int32_t NativeAudioTrackDecoder::produceHighSpeedFrames(
    float* outStereo,
    int32_t requestedFrames,
    float speed
) {
    const float clampedSpeed = std::clamp(speed, kMaxWsolaSpeed, kMaxSpeed);
    const double step = static_cast<double>(clampedSpeed);
    int32_t written = 0;

    while (written < requestedFrames) {
        const int32_t remainingOut = requestedFrames - written;
        // Decode in clean batches so high-speed (>4x..10x) stays lock-free of per-sample decode churn.
        const int32_t batchOut = std::min<int32_t>(remainingOut, 256);
        const int32_t neededSrc = static_cast<int32_t>(
            std::ceil(highSpeedInputPosFrames_ + static_cast<double>(batchOut) * step)
        ) + 4;
        decodeMoreSourceFrames(neededSrc);

        const size_t availInFrames = (pcmFifo_.size() / kOutputChannels) - pcmReadFrameOffset_;
        if (availInFrames == 0) {
            break;
        }
        const float* inBase = pcmFifo_.data() + pcmReadFrameOffset_ * kOutputChannels;
        int32_t producedThisBatch = 0;

        while (written < requestedFrames && producedThisBatch < batchOut) {
            const int32_t i0 = static_cast<int32_t>(std::floor(highSpeedInputPosFrames_));
            const int32_t i1 = std::max<int32_t>(
                i0 + 1,
                static_cast<int32_t>(std::floor(highSpeedInputPosFrames_ + step))
            );
            if (static_cast<size_t>(i1) > availInFrames) {
                if (eof_ && static_cast<size_t>(i0) < availInFrames) {
                    const size_t clampedEnd = availInFrames;
                    float sumL = 0.0f;
                    float sumR = 0.0f;
                    const size_t count = clampedEnd - static_cast<size_t>(i0);
                    for (size_t k = static_cast<size_t>(i0); k < clampedEnd; ++k) {
                        sumL += inBase[k * kOutputChannels];
                        sumR += inBase[k * kOutputChannels + 1];
                    }
                    const float inv = 1.0f / static_cast<float>(count);
                    outStereo[static_cast<size_t>(written) * kOutputChannels] = sumL * inv;
                    outStereo[static_cast<size_t>(written) * kOutputChannels + 1] = sumR * inv;
                    ++written;
                    ++producedThisBatch;
                    highSpeedInputPosFrames_ = static_cast<double>(clampedEnd);
                }
                break;
            }

            // Anti-aliased box-filter decimation across [i0, i1) prevents high-frequency foldover at 4x..10x.
            float sumL = 0.0f;
            float sumR = 0.0f;
            for (int32_t k = i0; k < i1; ++k) {
                const size_t idx = static_cast<size_t>(k) * kOutputChannels;
                sumL += inBase[idx];
                sumR += inBase[idx + 1];
            }
            const float inv = 1.0f / static_cast<float>(i1 - i0);
            const size_t dstIdx = static_cast<size_t>(written) * kOutputChannels;
            outStereo[dstIdx] = sumL * inv;
            outStereo[dstIdx + 1] = sumR * inv;

            highSpeedInputPosFrames_ += step;
            ++written;
            ++producedThisBatch;
        }

        const size_t dropFrames = std::min<size_t>(
            static_cast<size_t>(std::floor(highSpeedInputPosFrames_)),
            availInFrames
        );
        if (dropFrames > 0) {
            pcmReadFrameOffset_ += dropFrames;
            highSpeedInputPosFrames_ -= static_cast<double>(dropFrames);
            pcmTotalDroppedFrames_ += static_cast<int64_t>(dropFrames);
        }
        currentSourceUs_ = sourceAnchorUs_ +
            framesToUsExact(static_cast<double>(pcmTotalDroppedFrames_) + highSpeedInputPosFrames_);

        if (producedThisBatch == 0) {
            break;
        }
    }

    return written;
}

int32_t NativeAudioTrackDecoder::readStereoFrames(float* outStereo, int32_t requestedFrames, float speed) {
    if (!isOpen() || outStereo == nullptr || requestedFrames <= 0) {
        return 0;
    }

    const float clampedSpeed = std::clamp(speed, kMinSpeed, kMaxSpeed);
    int32_t targetMode = 0;
    if (clampedSpeed > kMaxWsolaSpeed) {
        targetMode = 2; // >4.0x..10.0x anti-aliased decimation
    } else if (std::abs(clampedSpeed - 1.0f) >= 0.005f) {
        targetMode = 1; // 0.1x..4.0x pitch-preserving Hann WSOLA
    }

    if (targetMode != lastSpeedMode_) {
        // Cleanly reset resampler overlap state on speed-ramp regime transitions without re-opening decoder,
        // and arm a short 64-frame (~1.33 ms) linear crossfade from the previous output sample to avoid clicks.
        wsolaOverlap_.assign(static_cast<size_t>(kWsolaHopFrames) * kOutputChannels, 0.0f);
        wsolaOutFifo_.clear();
        wsolaOutReadOffset_ = 0;
        wsolaInputPosFrames_ = 0.0;
        wsolaPrimed_ = false;
        wsolaEofFlushed_ = false;
        highSpeedInputPosFrames_ = 0.0;
        lastSpeedMode_ = targetMode;
        modeSwitchFadeRemaining_ = kModeSwitchFadeFrames;
    }

    int32_t written = 0;
    if (targetMode == 2) {
        written = produceHighSpeedFrames(outStereo, requestedFrames, clampedSpeed);
    } else if (targetMode == 1) {
        written = produceWsolaFrames(outStereo, requestedFrames, clampedSpeed);
    } else {
        // 1.0x straight pass-through directly from libswresample 48kHz stereo float32 FIFO.
        while (written < requestedFrames) {
            const size_t availFrames = (pcmFifo_.size() / kOutputChannels) - pcmReadFrameOffset_;
            if (availFrames == 0) {
                if (!decodeMoreSourceFrames(requestedFrames - written)) {
                    break;
                }
                continue;
            }
            const int32_t take = std::min<int32_t>(requestedFrames - written, static_cast<int32_t>(availFrames));
            std::memcpy(
                outStereo + static_cast<size_t>(written) * kOutputChannels,
                pcmFifo_.data() + pcmReadFrameOffset_ * kOutputChannels,
                static_cast<size_t>(take) * kOutputChannels * sizeof(float)
            );
            pcmReadFrameOffset_ += static_cast<size_t>(take);
            written += take;
            pcmTotalDroppedFrames_ += static_cast<int64_t>(take);
            currentSourceUs_ = sourceAnchorUs_ + framesToUsExact(static_cast<double>(pcmTotalDroppedFrames_));
        }
    }

    if (written > 0) {
        if (modeSwitchFadeRemaining_ > 0) {
            const int32_t fadeCount = std::min<int32_t>(written, modeSwitchFadeRemaining_);
            const int32_t alreadyDone = kModeSwitchFadeFrames - modeSwitchFadeRemaining_;
            for (int32_t i = 0; i < fadeCount; ++i) {
                const float alpha = static_cast<float>(alreadyDone + i + 1) /
                    static_cast<float>(kModeSwitchFadeFrames);
                const float invAlpha = 1.0f - alpha;
                const size_t idx = static_cast<size_t>(i) * kOutputChannels;
                outStereo[idx] = lastOutputSampleL_ * invAlpha + outStereo[idx] * alpha;
                outStereo[idx + 1] = lastOutputSampleR_ * invAlpha + outStereo[idx + 1] * alpha;
            }
            modeSwitchFadeRemaining_ -= fadeCount;
        }
        const size_t lastIdx = static_cast<size_t>(written - 1) * kOutputChannels;
        lastOutputSampleL_ = outStereo[lastIdx];
        lastOutputSampleR_ = outStereo[lastIdx + 1];
    }
    return written;
}

} // namespace flowcut
