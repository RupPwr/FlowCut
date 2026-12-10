#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#include "audio/NativeAudioTrackDecoder.h"
#include "core/NativeSharedFd.h"
#include "core/NativeTimelineSnapshot.h"
#include "export/NativeExportConfig.h"
#include "gl/NativeImageTextureCache.h"
#include "gl/NativeOverlayTextureCache.h"

namespace flowcut {

using NativeExportHandle = int64_t;

struct NativeLastExportMetrics {
    bool valid = false;
    int32_t width = 0;
    int32_t height = 0;
    bool encoderIsHardware = true;
    int32_t retryPass = 0;
    float speedXRealtime = 0.0f;
};

/**
 * Isolated, RAII Phase 4 Native C++ Offline Export Session.
 *
 * Lifecycle:
 *  1. Caller allocates session via `NativeExportHandleRegistry::createSession()`.
 *  2. Caller stages immutable Snapshot v4 (`applyTimelineSnapshot`), media FDs (`registerMediaFd`),
 *     unlimited audio track specs (`configureAudioTracks`), and full-export-resolution overlay
 *     bitmaps (`stageOverlayTexture`).
 *  3. `start(config)` launches a dedicated C++ worker thread owning:
 *       - Isolated `NativeEglContext(recordableSurface = true)`
 *       - Isolated `NativeGlCompositor` (shared unified GLES 3.0 render graph, `bypassPreviewScale = true`)
 *       - Isolated frame-exact `NativeOfflineVideoDecoder` pool (Main Slot A/B + PiP 0..3)
 *       - Isolated offline `NativeAudioMixerPipeline` + `NativeOfflineAudioEncoder` (48kHz stereo AAC)
 *       - `NativeHardwareVideoEncoder` (NDK `AMediaCodec` surface input) + `NativeFfmpegMp4Muxer` (`+faststart`)
 *  4. Supports zero-busy-spin `pause()` / `resume()`, immediate `cancel()`, atomic `pollProgress()`,
 *     and guaranteed RAII cleanup of all FDs, MediaCodec, FFmpeg, EGL, and GL resources on every exit path.
 */
class NativeExportSession {
public:
    NativeExportSession();
    ~NativeExportSession();

    NativeExportSession(const NativeExportSession&) = delete;
    NativeExportSession& operator=(const NativeExportSession&) = delete;

    bool applyTimelineSnapshot(const uint8_t* data, size_t size);
    bool registerMediaFd(const std::string& mediaKey, int fd, int64_t length);
    bool configureAudioTracks(const std::vector<NativeAudioTrackSpec>& specs);
    bool stageOverlayTexture(
        const std::string& overlayId,
        int64_t contentHash,
        const uint8_t* rgbaPixels,
        int32_t width,
        int32_t height,
        int32_t strideBytes,
        bool premultipliedAlpha = true
    );

    bool start(const NativeExportConfig& config);
    void pause();
    void resume();
    void cancel();
    void stopAndJoin();
    void setThermalPaceDelayMs(int32_t delayMs) noexcept;
    void requestTrimMemory(int32_t level) noexcept;

    [[nodiscard]] NativeExportProgress getProgress() const;

    /** Returns metrics from the most recently completed native C++ export session (thread-safe). */
    static NativeLastExportMetrics lastCompletedExportMetrics();

    /**
     * Self-contained 1.0s synthetic 720p@30fps export smoke test exercising the full Phase 4
     * C++ pipeline (`NativeGlCompositor` -> `AMediaCodec` -> `NativeOfflineAudioEncoder` ->
     * `NativeFfmpegMp4Muxer`) to produce a real playable MP4 at [outputPath].
     */
    static bool runSyntheticSmokeTest(const std::string& outputPath, std::string& outSummary);

private:
    struct StagedFd {
        std::shared_ptr<NativeSharedFd> sharedFd;
        int64_t length = -1;
    };

    void runWorker();
    bool waitIfPausedOrCancelled();
    void setStateFailed(int32_t errorCode, const std::string& message);
    void setStateCancelled();
    void closeStagedFds();

    mutable std::mutex stateMutex_;
    std::condition_variable pauseCv_;
    bool started_ = false;
    bool paused_ = false;
    std::atomic<bool> cancelRequested_{false};
    std::atomic<int32_t> thermalPaceDelayMs_{0};
    std::atomic<int32_t> pendingTrimLevel_{-1};

    NativeExportConfig config_;
    std::shared_ptr<NativeTimelineSnapshot> snapshot_;
    NativeSharedFdPool sharedFdPool_;
    std::unordered_map<std::string, StagedFd> stagedMediaFds_;
    std::vector<NativeAudioTrackSpec> stagedAudioTracks_;
    std::vector<std::shared_ptr<NativeSharedFd>> stagedAudioFds_;

    NativeOverlayTextureCache overlayCache_;
    NativeImageTextureCache imageCache_;

    // Progress telemetry (protected by progressMutex_)
    mutable std::mutex progressMutex_;
    NativeExportProgress progress_;

    std::thread workerThread_;
};

/**
 * Thread-safe monotonic handle registry for `NativeExportSession` (zero raw pointers across JNI).
 */
class NativeExportHandleRegistry {
public:
    static NativeExportHandleRegistry& instance();

    NativeExportHandle createSession();
    std::shared_ptr<NativeExportSession> find(NativeExportHandle handle) const;
    bool destroySession(NativeExportHandle handle);
    [[nodiscard]] size_t activeCount() const;

private:
    NativeExportHandleRegistry() = default;

    mutable std::mutex mutex_;
    std::atomic<NativeExportHandle> nextHandle_{1};
    std::unordered_map<NativeExportHandle, std::shared_ptr<NativeExportSession>> sessions_;
};

} // namespace flowcut
