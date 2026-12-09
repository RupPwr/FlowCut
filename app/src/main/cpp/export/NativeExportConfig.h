#pragma once

#include <cstdint>
#include <string>

namespace flowcut {

enum class NativeExportVideoCodec : int32_t {
    H264 = 0,
    HEVC = 1,
};

enum class NativeExportState : int32_t {
    Idle = 0,
    Running = 1,
    Paused = 2,
    Completed = 3,
    Cancelled = 4,
    Failed = 5,
};

/**
 * Immutable export configuration passed from Kotlin (`NativeExportEngine` / `ExportCapabilities`)
 * or C++ diagnostics (`runExportSmokeTest`) into `NativeExportSession`.
 */
struct NativeExportConfig {
    std::string outputPath;

    // Encoded surface dimensions (already macroblock / CTU aligned).
    // When encodeRotationDegrees == 90 (landscape-only 4K portrait HW encoder),
    // width/height are landscape (e.g. 3840x2160) while displayWidth/displayHeight are portrait (2160x3840).
    int32_t width = 1080;
    int32_t height = 1920;
    int32_t displayWidth = 1080;
    int32_t displayHeight = 1920;
    int32_t fps = 30;

    NativeExportVideoCodec videoCodec = NativeExportVideoCodec::H264;
    int32_t videoBitrateBps = 12000000;
    int32_t audioBitrateBps = 192000;
    int32_t audioSampleRate = 48000;
    int32_t audioChannels = 2;

    // 3-pass retry tier:
    //  0 = HW decode + HW encode
    //  1 = SW decode + HW/SW encode + thermal pacing
    //  2 = Low-memory conservative + SW decode + SW/fallback encoder + tighter thermal pacing
    int32_t retryPass = 0;

    // Display rotation hint written into MP4 tkhd matrix (0, 90, 180, 270).
    int32_t encodeRotationDegrees = 0;

    // Optional explicit Android MediaCodec encoder name from ExportCapabilities (strictly non-secure).
    std::string preferredEncoderName;

    bool forceSoftwareDecode = false;
    bool forceSoftwareEncode = false;
    bool supportsVbr = true;
    int32_t profile = 0;
    int32_t level = 0;
    int32_t thermalPaceDelayMs = 0;
    bool lowMemoryMode = false;
    bool enableAudio = true;

    // Optional synthetic tone for standalone C++ smoke test when no real audio tracks exist.
    bool syntheticTestTone = false;
};

struct NativeExportProgress {
    float progress = 0.0f;
    int64_t renderedFrames = 0;
    int64_t totalFrames = 0;
    int64_t etaMs = -1;
    int32_t state = static_cast<int32_t>(NativeExportState::Idle);
    int32_t errorCode = 0;
    std::string errorMessage;
    std::string activeEncoderName;
    bool activeEncoderIsHardware = true;
    int64_t encodedVideoPackets = 0;
    int64_t encodedAudioPackets = 0;
};

} // namespace flowcut
