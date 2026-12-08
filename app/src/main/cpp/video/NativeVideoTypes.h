#pragma once

#include <cstdint>

namespace flowcut {

enum class NativeDecodeMode : int32_t {
    NONE = 0,
    HW_MEDIACODEC = 1,
    SW_FFMPEG = 2,
    SW_MEDIACODEC = 3,
};

/**
 * Immutable layer configuration passed from Kotlin / NativeDecoderPool to a single video decoder.
 * Caller retains ownership of [fd]; native layers always duplicate it via ::dup(fd).
 */
struct NativeVideoLayerSpec {
    int32_t layerId = 0;
    bool isMain = false;
    int32_t zOrder = 0;
    int fd = -1;
    int64_t length = -1;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    int64_t sourceInUs = 0;
    float playbackRate = 1.0f;
    float targetMaxFps = 0.0f;
    bool disableOperatingRateKey = false;
    bool preferSoftwareDecode = false;

    bool isValid() const noexcept {
        return fd >= 0 && timelineStartUs >= 0 && timelineEndUs > timelineStartUs;
    }
};

/**
 * Lock-free diagnostic snapshot for a single video layer decoder.
 */
struct NativeLayerStats {
    NativeDecodeMode activeMode = NativeDecodeMode::NONE;
    int64_t droppedFrames = 0;
    int64_t renderedFrames = 0;
    int64_t lastPtsUs = -1;
    bool isStalled = false;
};

namespace video_policy {
constexpr int32_t kMaxActiveMainDecoders = 1;
constexpr int32_t kMaxActivePipDecoders = 4;
constexpr int32_t kMaxActiveDecoders = kMaxActiveMainDecoders + kMaxActivePipDecoders;
constexpr int64_t kWindowBehindUs = 200000;        // 200 ms behind playhead
constexpr int64_t kWindowAheadUs = 500000;         // 500 ms ahead of playhead
constexpr int64_t kLateDropThresholdUs = 33000;    // 33 ms late -> drop output buffer
constexpr int64_t kHardSeekThresholdUs = 500000;   // 500 ms behind -> sync seek + flush
constexpr int64_t kEarlyPresentMarginUs = 8000;    // 8 ms presentation window
constexpr int64_t kWatchdogStallTimeoutMs = 2500;  // 2.5 s watchdog before silent SW fallback
constexpr float kDefaultSwPipMaxFps = 15.0f;       // CPU protection for SW PiP fallback
} // namespace video_policy

} // namespace flowcut
