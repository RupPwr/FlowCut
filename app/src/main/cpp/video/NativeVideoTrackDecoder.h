#pragma once

#include <android/native_window.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>

#include "audio/NativeMasterClock.h"
#include "core/NativeTimeMap.h"
#include "video/NativeVideoTypes.h"

struct AMediaCodec;
struct AMediaExtractor;

namespace flowcut {

/**
 * Single-layer native video decoder supporting:
 *  - Zero-copy hardware AMediaCodec decoding directly to an ANativeWindow (SurfaceTexture OES).
 *  - Smart frame dropping & hard-seek recovery driven by lock-free [NativeMasterClock].
 *  - Zero-spin condition-variable parking on pause/scrub.
 *  - Dual-mode silent Software Fallback:
 *      * FLOWCUT_HAS_FFMPEG == 1: FFmpeg (libavformat/libavcodec/libswscale) -> ANativeWindow RGBA_8888.
 *      * FLOWCUT_HAS_FFMPEG == 0: Android native SW AMediaCodec (c2.android.*) -> ANativeWindow.
 */
class NativeVideoTrackDecoder {
public:
    NativeVideoTrackDecoder(
        const NativeVideoLayerSpec& spec,
        ANativeWindow* window,
        const NativeMasterClock& masterClock,
        bool forceSoftware
    );
    ~NativeVideoTrackDecoder();

    NativeVideoTrackDecoder(const NativeVideoTrackDecoder&) = delete;
    NativeVideoTrackDecoder& operator=(const NativeVideoTrackDecoder&) = delete;

    bool start();
    void stopAndRelease();

    void notifyWake();
    void notifySeek();
    void updateTimingSpec(
        int64_t timelineStartUs,
        int64_t timelineEndUs,
        const NativeTimeMap& timeMap
    );

    NativeLayerStats getStats() const noexcept;
    NativeDecodeMode activeMode() const noexcept;
    bool isUsingHardware() const noexcept;
    int32_t layerId() const noexcept { return spec_.layerId; }

private:
    struct FfmpegContext;

    void decodeLoop();

    // Backend lifecycle
    bool openHardwareCodec();
    bool openSoftwareFallback();
    bool openSoftwareMediaCodec();
    void closeMediaCodecBackend();
    bool openFfmpegBackend();
    void closeFfmpegBackend();
    void closeAllBackends();

    // Decode & sync helpers
    int64_t mapTimelineToSourceUs(int64_t timelineUs) const noexcept;
    bool isCodecFatalError(int64_t status) const noexcept;
    void seekActiveBackend(int64_t targetSourceUs);
    bool stepMediaCodec(int64_t targetSourceUs, bool playing, bool forceExactFrame);
    bool stepFfmpeg(int64_t targetSourceUs, bool playing, bool forceExactFrame);
    bool shouldPaceFrame(int64_t nowMs) const noexcept;

    NativeVideoLayerSpec spec_;
    mutable std::mutex timingMutex_;
    int64_t liveTimelineStartUs_ = 0;
    int64_t liveTimelineEndUs_ = 0;
    NativeTimeMap liveTimeMap_;
    const NativeMasterClock& masterClock_;
    bool forceSoftware_ = false;

    int dupFd_ = -1;
    int64_t resolvedLength_ = -1;
    ANativeWindow* window_ = nullptr;

    std::atomic<bool> stopRequested_{false};
    std::atomic<uint64_t> localWakeToken_{0};
    std::atomic<int32_t> activeMode_{static_cast<int32_t>(NativeDecodeMode::NONE)};
    std::atomic<int64_t> droppedFrames_{0};
    std::atomic<int64_t> renderedFrames_{0};
    std::atomic<int64_t> lastPtsUs_{-1};
    std::atomic<bool> isStalled_{false};

    std::mutex wakeMutex_;
    std::condition_variable wakeCv_;
    std::thread workerThread_;

    // MediaCodec backend (worker-thread only)
    AMediaExtractor* extractor_ = nullptr;
    AMediaCodec* codec_ = nullptr;
    std::string videoMime_;
    bool inputEos_ = false;
    bool outputEos_ = false;
    bool swFallbackAttempted_ = false;
    int64_t lastProgressMonoMs_ = 0;
    int64_t lastRenderedMonoMs_ = 0;
    int64_t lastRenderedSourceUs_ = -1;
    uint64_t observedSeekGen_ = 0;
    int64_t lastPausedTargetUs_ = -1;

    // Optional FFmpeg backend (worker-thread only)
    FfmpegContext* ffmpeg_ = nullptr;
};

} // namespace flowcut
