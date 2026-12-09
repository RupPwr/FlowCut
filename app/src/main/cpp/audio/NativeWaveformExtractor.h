#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace flowcut {

/**
 * Native FFmpeg (`libavformat` + `libavcodec` + `libswresample`) audio waveform peak extractor.
 *
 * Replaces fragile OEM MediaExtractor/MediaCodec waveform extraction with a fast, consistent
 * native pass returning normalized amplitude peaks in `[0.0f, 1.0f]` across [targetSampleCount] bins.
 */
class NativeWaveformExtractor {
public:
    static constexpr int32_t kMinSampleCount = 8;
    static constexpr int32_t kMaxSampleCount = 4096;

    /** Extracts normalized peaks directly from an Android file descriptor (`dup()`d internally). */
    static std::vector<float> extractFromFd(
        int fd,
        int64_t length,
        int32_t targetSampleCount
    );

    /** Extracts normalized peaks directly from a filesystem path. */
    static std::vector<float> extractFromPath(
        const std::string& path,
        int32_t targetSampleCount
    );
};

} // namespace flowcut
