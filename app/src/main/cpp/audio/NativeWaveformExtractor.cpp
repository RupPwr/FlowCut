#include "audio/NativeWaveformExtractor.h"

#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <vector>

#include "media/NativeFfmpegDemuxer.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutWaveform";
constexpr int32_t kAnalysisSampleRate = 16000; // Fast & accurate for UI envelope peaks

std::vector<float> extractFromOpenedDemuxer(
    NativeFfmpegDemuxer& demuxer,
    int32_t targetSampleCount
) {
    const int32_t count = std::clamp<int32_t>(
        targetSampleCount,
        NativeWaveformExtractor::kMinSampleCount,
        NativeWaveformExtractor::kMaxSampleCount
    );

    if (!demuxer.selectStream(NativeMediaKind::Audio, /*enableBitstreamFilter=*/false)) {
        return {};
    }
    const AVCodecParameters* par = demuxer.activeCodecParameters();
    if (par == nullptr) return {};

    const AVCodec* decoder = avcodec_find_decoder(par->codec_id);
    if (decoder == nullptr) return {};

    AVCodecContext* codecCtx = avcodec_alloc_context3(decoder);
    if (!codecCtx) return {};

    if (avcodec_parameters_to_context(codecCtx, par) < 0 ||
        avcodec_open2(codecCtx, decoder, nullptr) < 0) {
        avcodec_free_context(&codecCtx);
        return {};
    }

    AVChannelLayout outLayout{};
    av_channel_layout_default(&outLayout, 1); // Mono envelope

    AVChannelLayout activeInLayout{};
    bool activeInLayoutValid = false;
    int activeInSr = 0;
    AVSampleFormat activeInFmt = AV_SAMPLE_FMT_NONE;
    SwrContext* swr = nullptr;

    auto ensureSwrForFormat = [&](int sr, AVSampleFormat fmt, const AVChannelLayout& layout) -> bool {
        const int safeSr = (sr > 0) ? sr : 48000;
        const AVSampleFormat safeFmt = (fmt != AV_SAMPLE_FMT_NONE) ? fmt : AV_SAMPLE_FMT_FLTP;
        if (swr != nullptr &&
            activeInLayoutValid &&
            activeInSr == safeSr &&
            activeInFmt == safeFmt &&
            av_channel_layout_compare(&layout, &activeInLayout) == 0) {
            return true;
        }
        if (swr != nullptr) {
            swr_free(&swr);
            swr = nullptr;
        }
        if (activeInLayoutValid) {
            av_channel_layout_uninit(&activeInLayout);
            activeInLayoutValid = false;
        }
        SwrContext* nextSwr = nullptr;
        const int swrRes = swr_alloc_set_opts2(
            &nextSwr,
            &outLayout,
            AV_SAMPLE_FMT_FLT,
            kAnalysisSampleRate,
            &layout,
            safeFmt,
            safeSr,
            0,
            nullptr
        );
        if (swrRes >= 0 && nextSwr != nullptr && layout.nb_channels > 2) {
            av_opt_set_double(nextSwr, "rematrix_maxval", 1.0, 0);
            av_opt_set_double(nextSwr, "lfe_mix_level", 0.5, 0);
        }
        if (swrRes < 0 || nextSwr == nullptr || swr_init(nextSwr) < 0) {
            if (nextSwr != nullptr) swr_free(&nextSwr);
            return false;
        }
        if (av_channel_layout_copy(&activeInLayout, &layout) < 0) {
            swr_free(&nextSwr);
            return false;
        }
        swr = nextSwr;
        activeInSr = safeSr;
        activeInFmt = safeFmt;
        activeInLayoutValid = true;
        return true;
    };

    AVChannelLayout initInLayout{};
    if (codecCtx->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&initInLayout, &codecCtx->ch_layout);
    } else {
        av_channel_layout_default(&initInLayout, std::max(1, par->ch_layout.nb_channels));
    }
    const int initInSr = (codecCtx->sample_rate > 0) ? codecCtx->sample_rate : 48000;
    const AVSampleFormat initInFmt = (codecCtx->sample_fmt != AV_SAMPLE_FMT_NONE)
        ? codecCtx->sample_fmt
        : AV_SAMPLE_FMT_FLTP;

    const bool initSwrOk = ensureSwrForFormat(initInSr, initInFmt, initInLayout);
    av_channel_layout_uninit(&initInLayout);
    if (!initSwrOk) {
        av_channel_layout_uninit(&outLayout);
        avcodec_free_context(&codecCtx);
        return {};
    }

    AVPacket* packet = av_packet_alloc();
    AVFrame* frame = av_frame_alloc();
    if (!packet || !frame) {
        if (packet) av_packet_free(&packet);
        if (frame) av_frame_free(&frame);
        if (swr) swr_free(&swr);
        if (activeInLayoutValid) av_channel_layout_uninit(&activeInLayout);
        av_channel_layout_uninit(&outLayout);
        avcodec_free_context(&codecCtx);
        return {};
    }

    const int64_t durationUs = demuxer.streamInfo().durationUs;
    const int64_t estimatedTotalSamples = (durationUs > 0)
        ? std::max<int64_t>(count, (durationUs * kAnalysisSampleRate) / 1000000LL)
        : 0;

    constexpr size_t kMaxFallbackBlocks = 65536; // <= 256 KB peak ceiling even on multi-hour unknown-duration audio
    std::vector<float> peaks(static_cast<size_t>(count), 0.0f);
    std::vector<float> fallbackAllPeaks;
    int32_t fallbackBlockStride = 64;
    int32_t fallbackBlockFill = 0;
    float fallbackBlockMax = 0.0f;
    std::vector<float> monoBuf;
    int64_t totalProcessedSamples = 0;

    auto pushFallbackBlock = [&](float blockVal) {
        if (fallbackAllPeaks.size() >= kMaxFallbackBlocks) {
            const size_t half = fallbackAllPeaks.size() / 2;
            for (size_t k = 0; k < half; ++k) {
                fallbackAllPeaks[k] = std::max(fallbackAllPeaks[k * 2], fallbackAllPeaks[k * 2 + 1]);
            }
            fallbackAllPeaks.resize(half);
            if (fallbackBlockStride < (1 << 20)) {
                fallbackBlockStride *= 2;
            }
        }
        fallbackAllPeaks.push_back(blockVal);
    };

    auto accumulateMono = [&](const float* data, int32_t numSamples) {
        if (numSamples <= 0) return;
        if (estimatedTotalSamples > 0) {
            for (int32_t i = 0; i < numSamples; ++i) {
                const int64_t sampleIdx = totalProcessedSamples + i;
                const int32_t bin = std::clamp<int32_t>(
                    static_cast<int32_t>((sampleIdx * count) / estimatedTotalSamples),
                    0,
                    count - 1
                );
                const float mag = std::abs(data[i]);
                if (mag > peaks[static_cast<size_t>(bin)]) {
                    peaks[static_cast<size_t>(bin)] = mag;
                }
            }
        } else {
            // Unknown duration fallback: accumulate bounded adaptive-stride block peaks
            for (int32_t i = 0; i < numSamples; ++i) {
                fallbackBlockMax = std::max(fallbackBlockMax, std::abs(data[i]));
                if (++fallbackBlockFill >= fallbackBlockStride) {
                    pushFallbackBlock(fallbackBlockMax);
                    fallbackBlockMax = 0.0f;
                    fallbackBlockFill = 0;
                }
            }
        }
        totalProcessedSamples += numSamples;
    };

    auto drainDecodedFrames = [&]() {
        while (true) {
            const int recRes = avcodec_receive_frame(codecCtx, frame);
            if (recRes == AVERROR(EAGAIN) || recRes == AVERROR_EOF) break;
            if (recRes < 0) break;

            const int frameSr = (frame->sample_rate > 0) ? frame->sample_rate : activeInSr;
            const AVSampleFormat frameFmt = (frame->format != AV_SAMPLE_FMT_NONE)
                ? static_cast<AVSampleFormat>(frame->format)
                : activeInFmt;
            AVChannelLayout frameLayout{};
            if (frame->ch_layout.nb_channels > 0) {
                av_channel_layout_copy(&frameLayout, &frame->ch_layout);
            } else if (activeInLayoutValid) {
                av_channel_layout_copy(&frameLayout, &activeInLayout);
            } else {
                av_channel_layout_default(&frameLayout, 2);
            }
            const bool swrOk = ensureSwrForFormat(frameSr, frameFmt, frameLayout);
            av_channel_layout_uninit(&frameLayout);
            if (!swrOk || swr == nullptr) continue;

            const int64_t delay = swr_get_delay(swr, activeInSr);
            const int64_t maxOut = av_rescale_rnd(
                delay + frame->nb_samples, kAnalysisSampleRate, activeInSr, AV_ROUND_UP
            );
            if (maxOut <= 0) continue;

            if (monoBuf.size() < static_cast<size_t>(maxOut)) {
                monoBuf.resize(static_cast<size_t>(maxOut));
            }
            uint8_t* outPtrs[1] = {reinterpret_cast<uint8_t*>(monoBuf.data())};
            const int converted = swr_convert(
                swr,
                outPtrs,
                static_cast<int>(maxOut),
                const_cast<const uint8_t**>(frame->extended_data),
                frame->nb_samples
            );
            if (converted > 0) {
                accumulateMono(monoBuf.data(), converted);
            }
        }
    };

    int64_t pktPtsUs = 0;
    bool isKey = false;
    while (demuxer.readNextPacket(packet, pktPtsUs, isKey) > 0) {
        if (avcodec_send_packet(codecCtx, packet) >= 0) {
            drainDecodedFrames();
        }
        av_packet_unref(packet);
    }
    avcodec_send_packet(codecCtx, nullptr);
    drainDecodedFrames();

    av_packet_free(&packet);
    av_frame_free(&frame);
    if (swr != nullptr) swr_free(&swr);
    if (activeInLayoutValid) av_channel_layout_uninit(&activeInLayout);
    av_channel_layout_uninit(&outLayout);
    avcodec_free_context(&codecCtx);

    if (estimatedTotalSamples <= 0 && fallbackBlockFill > 0) {
        pushFallbackBlock(fallbackBlockMax);
        fallbackBlockFill = 0;
        fallbackBlockMax = 0.0f;
    }

    if (estimatedTotalSamples <= 0 && !fallbackAllPeaks.empty()) {
        const size_t totalBlocks = fallbackAllPeaks.size();
        for (int32_t b = 0; b < count; ++b) {
            const size_t lo = (static_cast<size_t>(b) * totalBlocks) / static_cast<size_t>(count);
            const size_t hi = std::max(
                lo + 1,
                (static_cast<size_t>(b + 1) * totalBlocks) / static_cast<size_t>(count)
            );
            float m = 0.0f;
            for (size_t k = lo; k < std::min(hi, totalBlocks); ++k) {
                m = std::max(m, fallbackAllPeaks[k]);
            }
            peaks[static_cast<size_t>(b)] = m;
        }
    }

    // Normalize cleanly to [0.0f, 1.0f]
    float maxPeak = 0.0f;
    for (float v : peaks) {
        if (std::isfinite(v) && v > maxPeak) maxPeak = v;
    }
    if (maxPeak > 0.0001f) {
        const float inv = 1.0f / maxPeak;
        for (float& v : peaks) {
            v = std::clamp(v * inv, 0.0f, 1.0f);
        }
    } else {
        std::fill(peaks.begin(), peaks.end(), 0.0f);
    }

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Extracted %d waveform peaks via FFmpeg (processedSamples=%lld)",
        count, static_cast<long long>(totalProcessedSamples)
    );
    return peaks;
}

} // namespace

std::vector<float> NativeWaveformExtractor::extractFromFd(
    int fd,
    int64_t length,
    int32_t targetSampleCount
) {
    if (fd < 0) return {};
    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromFd(fd, length, false)) {
        return {};
    }
    return extractFromOpenedDemuxer(demuxer, targetSampleCount);
}

std::vector<float> NativeWaveformExtractor::extractFromPath(
    const std::string& path,
    int32_t targetSampleCount
) {
    if (path.empty()) return {};
    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromPath(path, false)) {
        return {};
    }
    return extractFromOpenedDemuxer(demuxer, targetSampleCount);
}

} // namespace flowcut
