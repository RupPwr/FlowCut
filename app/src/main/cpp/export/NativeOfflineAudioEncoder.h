#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "audio/NativeAudioMixerPipeline.h"
#include "export/NativeExportConfig.h"
#include "export/NativeFfmpegMp4Muxer.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libswresample/swresample.h>
}

namespace flowcut {

struct NativeEncodedAudioPacket {
    std::vector<uint8_t> data;
    int64_t ptsUs = 0;
    int64_t durationUs = 0;
};

/**
 * Deterministic Offline FFmpeg AAC Audio Encoder for Phase 4 Export.
 *
 * Pulls microsecond-synced 48 kHz stereo float32 PCM directly from `NativeAudioMixerPipeline`
 * (`renderOfflineFrames`) with zero Oboe involvement, converts interleaved `FLT` -> planar `FLTP`
 * via `SwrContext`, encodes AAC frames with `AV_CODEC_FLAG_GLOBAL_HEADER`, and writes exact-PTS
 * packets into `NativeFfmpegMp4Muxer`.
 */
class NativeOfflineAudioEncoder {
public:
    NativeOfflineAudioEncoder() = default;
    ~NativeOfflineAudioEncoder();

    NativeOfflineAudioEncoder(const NativeOfflineAudioEncoder&) = delete;
    NativeOfflineAudioEncoder& operator=(const NativeOfflineAudioEncoder&) = delete;

    bool open(const NativeExportConfig& config, std::string& outError);

    /** Returns `AudioSpecificConfig` bytes populated when `AV_CODEC_FLAG_GLOBAL_HEADER` is active. */
    [[nodiscard]] const uint8_t* extradata() const noexcept;
    [[nodiscard]] size_t extradataSize() const noexcept;

    /**
     * Synchronously pulls & encodes enough 1024-sample AAC frames from [mixer] to cover up to
     * [targetTimelineUs] (clamped to [totalDurationUs]), writing every encoded packet to [muxer].
     */
    bool encodeUpToTimelineUs(
        int64_t targetTimelineUs,
        int64_t totalDurationUs,
        NativeAudioMixerPipeline& mixer,
        NativeFfmpegMp4Muxer& muxer,
        std::string& outError
    );

    /** Flushes remaining encoder delay frames into [muxer]. */
    bool flush(NativeFfmpegMp4Muxer& muxer, std::string& outError);

    /** Concurrent-export helper: encodes audio chunks up to [targetTimelineUs] into [outPackets] without touching [muxer]. */
    bool encodeBatchBuffered(
        int64_t targetTimelineUs,
        int64_t totalDurationUs,
        NativeAudioMixerPipeline& mixer,
        std::vector<NativeEncodedAudioPacket>& outPackets,
        std::string& outError
    );

    /** Flushes remaining encoder delay frames into [outPackets]. */
    bool flushBuffered(
        std::vector<NativeEncodedAudioPacket>& outPackets,
        std::string& outError
    );

    void close();

    [[nodiscard]] bool isOpen() const noexcept { return codecCtx_ != nullptr; }

private:
    bool encodeStepsUpTo(
        int64_t targetTimelineUs,
        int64_t totalDurationUs,
        NativeAudioMixerPipeline& mixer,
        NativeFfmpegMp4Muxer* muxer,
        std::vector<NativeEncodedAudioPacket>* outPackets,
        std::string& outError
    );
    bool drainEncodedPackets(
        NativeFfmpegMp4Muxer* muxer,
        std::vector<NativeEncodedAudioPacket>* outPackets,
        std::string& outError
    );

    AVCodecContext* codecCtx_ = nullptr;
    SwrContext* swrCtx_ = nullptr;
    AVFrame* frame_ = nullptr;
    AVPacket* packet_ = nullptr;

    int32_t sampleRate_ = 48000;
    int32_t channels_ = 2;
    int32_t frameSize_ = 1024;
    bool syntheticTone_ = false;
    int64_t encodedSamples_ = 0;

    std::vector<float> interleavedScratch_;
};

} // namespace flowcut
