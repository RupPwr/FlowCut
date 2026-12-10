#pragma once

#include <cstdint>
#include <string>

namespace flowcut {

struct NativeRemuxOutcome {
    bool success = false;
    int64_t syncOffsetUs = 0;
    int64_t muxedDurationUs = 0;
    int64_t videoPacketsWritten = 0;
    int64_t audioPacketsWritten = 0;
    bool streamCopied = true;
};

/**
 * Pure FFmpeg `libavformat` lossless trimmed MP4 remuxer and Video-to-Audio stream extractor.
 *
 * - Zero video re-encoding: copies compressed video (+ optional audio) packets directly into
 *   a `+faststart` MP4 while preserving `AV_PKT_DATA_DISPLAYMATRIX` rotation metadata and
 *   normalizing PTS/DTS monotonically from 0.
 * - Video-to-Audio extraction copies MP4/M4A-compatible audio streams (`AAC`, `MP3`, `ALAC`)
 *   losslessly in milliseconds (creating a lightweight `.m4a` instead of duplicating multi-hundred-MB
 *   source videos), or performs a fast `SwrContext` + `AV_CODEC_ID_AAC` transcode for `Opus`/
 *   `Vorbis`/`PCM`/`FLAC` audio tracks.
 * - All FD inputs are safely duplicated & closed inside `NativeFfmpegDemuxer` with zero FD leaks.
 */
class NativeFfmpegRemuxer {
public:
    static constexpr int64_t kEndGopMarginUs = 250000LL; // +250ms cover for final GOP / B-frames

    static NativeRemuxOutcome remuxTrimmedMp4FromFd(
        int fd,
        int64_t length,
        const std::string& outputPath,
        int64_t startUs,
        int64_t endUs,
        int32_t orientationHint,
        bool includeAudio
    );

    static NativeRemuxOutcome remuxTrimmedMp4FromPath(
        const std::string& inputPath,
        const std::string& outputPath,
        int64_t startUs,
        int64_t endUs,
        int32_t orientationHint,
        bool includeAudio
    );

    static NativeRemuxOutcome extractAudioStreamFromFd(
        int fd,
        int64_t length,
        const std::string& outputPath
    );

    static NativeRemuxOutcome extractAudioStreamFromPath(
        const std::string& inputPath,
        const std::string& outputPath
    );
};

} // namespace flowcut
