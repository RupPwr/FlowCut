#pragma once

#include <cstdint>
#include <string>

namespace flowcut {

struct NativeMediaMetadataResult {
    bool valid = false;
    int32_t width = 0;
    int32_t height = 0;
    int64_t durationUs = 0;
    float fps = 0.0f;
    int32_t rotation = 0;
    std::string videoCodec;
    int32_t audioSampleRate = 0;
    int32_t audioChannels = 0;
    bool hasAudio = false;
    bool usedFfmpeg = false;
};

/**
 * Header-only instant metadata probe (10-30ms, zero frame decoding, zero file copying).
 *
 * Duplicates [fd] via `dup(fd)` so the caller's file descriptor ownership/offset is untouched.
 * Uses libavformat when FLOWCUT_HAS_FFMPEG=1 and falls back to NDK AMediaExtractor (mediandk).
 */
class NativeMetadataProbe {
public:
    static NativeMediaMetadataResult probeFromFd(int fd, int64_t length);
};

} // namespace flowcut
