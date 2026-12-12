#pragma once

#include <cstdint>
#include <vector>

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
    int32_t slotIndex = -1; // 0 = Main A, 5 = Main B, 1..4 = PiP 0..3 (-1 = auto)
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
 * Thread-safe CPU RGBA8888 frame mailbox payload produced by FFmpeg SW fallback decoders
 * and uploaded exclusively on NativeRenderThread to GL_TEXTURE_2D (zero ANativeWindow_lock races).
 */
struct NativeSwRgbaFrame {
    int32_t width = 0;
    int32_t height = 0;
    int64_t ptsUs = -1;
    uint64_t generation = 0;
    int32_t rotationDegrees = 0;
    std::vector<uint8_t> rgba;

    [[nodiscard]] bool valid() const noexcept {
        return width > 0 && height > 0 &&
               rgba.size() >= static_cast<size_t>(width) * static_cast<size_t>(height) * 4u;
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
constexpr int32_t kMaxActiveMainDecoders = 2;      // Active Main + pre-warmed Next Main
constexpr int32_t kMaxActivePipDecoders = 4;
constexpr int32_t kMaxActiveDecoders = kMaxActiveMainDecoders + kMaxActivePipDecoders;
constexpr int32_t kTotalSurfaceSlots = 6;          // Slot 0 = Main A, 1..4 = PiP, 5 = Main B
constexpr int32_t kMainSlotA = 0;
constexpr int32_t kMainSlotB = 5;
constexpr int64_t kWindowBehindUs = 200000;        // 200 ms behind playhead
constexpr int64_t kWindowAheadUs = 500000;         // 500 ms ahead of playhead
constexpr int64_t kMainPrewarmAheadUs = 1500000;   // 1.5 s lookahead for gapless Main pre-warm
constexpr int64_t kLateDropThresholdUs = 40000;          // 40 ms (~1-2 frames) late -> drop stale output frame
constexpr int64_t kSwKeyframeCatchupThresholdUs = 350000; // 350 ms SW lag -> keyframe catch-up jump to audio time
constexpr int64_t kHardSeekThresholdUs = 500000;          // 500 ms HW lag -> sync seek + flush
constexpr int64_t kCatchupSeekCooldownMs = 300;           // Cooldown between catch-up jumps to prevent thrash
constexpr int64_t kEarlyPresentMarginUs = 8000;           // 8 ms presentation window
constexpr int64_t kWatchdogStallTimeoutMs = 2500;         // 2.5 s watchdog before silent SW fallback
constexpr float kDefaultSwPipMaxFps = 15.0f;              // CPU protection for SW PiP fallback
} // namespace video_policy

} // namespace flowcut
