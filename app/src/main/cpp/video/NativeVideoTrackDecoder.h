#pragma once

#include <android/native_window.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#include "audio/NativeMasterClock.h"
#include "core/NativeTimeMap.h"
#include "media/NativeFfmpegDemuxer.h"
#include "video/NativeVideoTypes.h"

struct AMediaCodec;

namespace flowcut {

/**
 * Single-layer native video decoder powered exclusively by `NativeFfmpegDemuxer`:
 *  - Primary HW path: FFmpeg `libavformat` + Annex-B BSF -> NDK `AMediaCodec` -> `ANativeWindow` (OES).
 *  - Automatic SW fallback: FFmpeg `libavformat` + `libavcodec` + `libswscale` RGBA8888 ->
 *    thread-safe `NativeSwRgbaFrame` mailbox uploaded to `GL_TEXTURE_2D` strictly on `NativeRenderThread`.
 *  - Consults & trains `NativeDeviceQuirkRegistry` (SoC quirks, HDR/10-bit detection, runtime HW failure).
 *  - Supports gapless pre-warming (`setPrewarmMode`) and zero-black-frame scrubbing (`setScrubbing`).
 */
class NativeVideoTrackDecoder {
public:
    NativeVideoTrackDecoder(
        const NativeVideoLayerSpec& spec,
        ANativeWindow* window,
        const NativeMasterClock& masterClock,
        bool forceSoftware,
        std::function<void()> onSwFrameReady = nullptr,
        int32_t swMaxShortSidePx = 540,
        int32_t swThreadCount = 0
    );
    ~NativeVideoTrackDecoder();

    NativeVideoTrackDecoder(const NativeVideoTrackDecoder&) = delete;
    NativeVideoTrackDecoder& operator=(const NativeVideoTrackDecoder&) = delete;

    bool start();
    /** Non-blocking stop signal for asynchronous teardown (never joins worker thread). */
    void requestStopAsync() noexcept;
    void stopAndRelease();

    void notifyWake();
    void notifySeek();
    void setPrewarmMode(bool prewarm);
    void setScrubbing(bool scrubbing);
    void setSwDecodeBudget(int32_t maxShortSidePx, int32_t threadCount) noexcept;
    void updateTimingSpec(
        int64_t timelineStartUs,
        int64_t timelineEndUs,
        const NativeTimeMap& timeMap
    );

    /**
     * Exchanges the latest SW RGBA frame into [outFrame] via 2-buffer ping-pong swap if its
     * generation is strictly greater than [lastGeneration].
     * Called strictly from `NativeRenderThread` inside `NativeSurfaceSlotManager::renderFrame`.
     */
    bool copyLatestSwFrameIfNewer(uint64_t lastGeneration, NativeSwRgbaFrame& outFrame) const;

    NativeLayerStats getStats() const noexcept;
    NativeDecodeMode activeMode() const noexcept;
    bool isUsingHardware() const noexcept;
    bool isPrewarmReady() const noexcept {
        return prewarmFrameRendered_.load(std::memory_order_acquire);
    }
    int32_t layerId() const noexcept { return spec_.layerId; }
    int32_t slotIndex() const noexcept { return spec_.slotIndex; }
    ANativeWindow* targetWindow() const noexcept { return window_; }

private:
    struct FfmpegSwContext;

    void decodeLoop();

    // Backend lifecycle (all backed by NativeFfmpegDemuxer)
    bool openHardwareCodec();
    bool openSoftwareFallback();
    bool openFfmpegSwBackend();
    void closeMediaCodecBackend();
    void closeFfmpegSwBackend();
    void closeAllBackends();

    // Decode & sync helpers
    int64_t mapTimelineToSourceUs(int64_t timelineUs) const noexcept;
    int64_t computeWallSleepUs(int64_t earlySourceUs, int64_t timelineUs) const noexcept;
    bool isCodecFatalError(int64_t status) const noexcept;
    void seekActiveBackend(int64_t targetSourceUs);
    bool stepMediaCodec(int64_t targetSourceUs, bool playing, bool forceExactFrame, bool fastKeyframeSnap);
    bool stepFfmpegSw(int64_t targetSourceUs, bool playing, bool forceExactFrame, bool fastKeyframeSnap);
    bool shouldPaceFrame(int64_t nowMs) const noexcept;
    void publishSwRgbaFrameSwap(
        std::vector<uint8_t>& backBuffer,
        int32_t width,
        int32_t height,
        int64_t ptsUs,
        int32_t rotationDegrees
    );

    NativeVideoLayerSpec spec_;
    mutable std::mutex timingMutex_;
    int64_t liveTimelineStartUs_ = 0;
    int64_t liveTimelineEndUs_ = 0;
    NativeTimeMap liveTimeMap_;
    const NativeMasterClock& masterClock_;
    bool forceSoftware_ = false;
    std::function<void()> onSwFrameReady_;
    std::atomic<int32_t> swMaxShortSidePx_{540};
    std::atomic<int32_t> swThreadCount_{2};

    int dupFd_ = -1;
    int64_t resolvedLength_ = -1;
    ANativeWindow* window_ = nullptr;

    std::atomic<bool> stopRequested_{false};
    std::atomic<bool> prewarmMode_{false};
    std::atomic<bool> prewarmFrameRendered_{false};
    std::atomic<bool> scrubbing_{false};
    std::atomic<bool> forceReseekRequested_{false};
    std::atomic<uint64_t> localWakeToken_{0};
    std::atomic<int32_t> activeMode_{static_cast<int32_t>(NativeDecodeMode::NONE)};
    std::atomic<int64_t> droppedFrames_{0};
    std::atomic<int64_t> renderedFrames_{0};
    std::atomic<int64_t> lastPtsUs_{-1};
    std::atomic<bool> isStalled_{false};

    std::mutex wakeMutex_;
    std::condition_variable wakeCv_;
    std::thread workerThread_;

    // Thread-safe SW RGBA frame mailbox using 2-buffer ping-pong swap (written by worker, consumed by GL thread)
    mutable std::mutex swFrameMutex_;
    mutable NativeSwRgbaFrame swFrameMailbox_;
    mutable bool swFrameConsumed_ = true;
    uint64_t swFrameCounter_ = 0;

    // Worker-thread only state
    NativeFfmpegDemuxer demuxer_;
    AMediaCodec* codec_ = nullptr;
    AVPacket* hwPacket_ = nullptr;
    std::string videoMime_;
    int32_t videoWidth_ = 0;
    int32_t videoHeight_ = 0;
    int32_t videoRotationDegrees_ = 0;
    bool inputEos_ = false;
    bool outputEos_ = false;
    bool swFallbackAttempted_ = false;
    int64_t lastProgressMonoMs_ = 0;
    int64_t lastRenderedMonoMs_ = 0;
    int64_t lastRenderedSourceUs_ = -1;
    int64_t lastDecodedSourceUs_ = -1;
    int64_t lastHardSeekMonoMs_ = -1000;
    int64_t lastHardSeekSourceUs_ = -1;
    uint64_t observedSeekGen_ = 0;
    int64_t lastPausedTargetUs_ = -1;
    bool lastPausedWasKeyframeSnap_ = false;
    bool wasPrewarming_ = false;

    std::unique_ptr<FfmpegSwContext> ffmpegSw_;
};

} // namespace flowcut
