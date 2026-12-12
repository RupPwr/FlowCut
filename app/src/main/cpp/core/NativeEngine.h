#pragma once

#include <android/native_window.h>
#include <android/surface_texture.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeMasterClock.h"
#include "audio/NativeOboeMixer.h"
#include "core/NativePerformanceGovernor.h"
#include "core/NativeTimelineGraph.h"
#include "gl/NativeGlCompositor.h"
#include "gl/NativeImageTextureCache.h"
#include "gl/NativeOverlayTextureCache.h"
#include "gl/NativeRenderThread.h"
#include "gl/NativeSurfaceSlotManager.h"
#include "video/NativeDecoderPool.h"

namespace flowcut {

struct NativeEngineCapabilities {
    bool hasFfmpeg = false;
    bool oboeAvailable = false;
    std::string activeAbi;
    std::string oboeVersion;
};

struct NativePerfMetricsSnapshot {
    float previewFps = 0.0f;
    int64_t droppedFrames = 0;
    std::string governorTier = "MID";
    int32_t governorCapPx = 720;
    int32_t governorStepDowns = 0;
    float emaFrameTimeMs = 0.0f;
    int32_t quirkOpRateFailures = 0;
    int32_t quirkMainHwFailures = 0;
    int32_t quirkPipHwFailures = 0;
    int32_t renderWidth = 0;
    int32_t renderHeight = 0;
    int32_t mainHwDecoders = 0;
    int32_t mainSwDecoders = 0;
    int32_t pipHwDecoders = 0;
    int32_t pipSwDecoders = 0;
    bool hasLastExport = false;
    int32_t lastExportWidth = 0;
    int32_t lastExportHeight = 0;
    bool lastExportEncoderIsHw = true;
    int32_t lastExportRetryPass = 0;
    float lastExportSpeedX = 0.0f;
};

/**
 * Core native media engine session holder for FlowCut's C++20 pipeline.
 * Owns [NativeMasterClock], [NativeTimelineGraph], [NativeAudioMixerPipeline],
 * [NativeOboeMixer], [NativeDecoderPool], [NativeGlCompositor],
 * [NativeSurfaceSlotManager], and dedicated [NativeRenderThread].
 */
class NativeEngine {
public:
    static std::shared_ptr<NativeEngine> createShared();
    static NativeEngine* create();
    static void destroy(NativeEngine* engine);

    ~NativeEngine();

    /** Idempotent, synchronous teardown: detaches surface, stops render thread, releases decoders & audio. */
    void shutdown();

    /**
     * Suspends preview decoders, Oboe audio, and vsync rendering while an export session runs so
     * chipset MediaCodec slots and RAM never collide. Preserves active TimelineSnapshot & playhead.
     */
    void suspendForExport();

    /**
     * Restores preview playback readiness at the preserved playhead after export completes, cancels,
     * or fails, requesting an immediate render once slots/decoders re-attach.
     */
    void resumeAfterExport();

    [[nodiscard]] bool isSuspendedForExport() const noexcept {
        return suspendedForExport_.load(std::memory_order_acquire);
    }
    [[nodiscard]] bool isSuspendedForBackground() const noexcept {
        return suspendedForBackground_.load(std::memory_order_acquire);
    }
    [[nodiscard]] int64_t preservedPlayheadUs() const noexcept {
        return preservedPlayheadUs_.load(std::memory_order_acquire);
    }

    /**
     * Suspends active hardware decoders and closes the Oboe audio stream on Android `ON_STOP`
     * while preserving timeline snapshot, registered media layers, and current playhead.
     */
    void suspendForBackground();

    /**
     * Restores decoder admission and requests an immediate preview frame render on `ON_RESUME`.
     */
    void resumeFromBackground();

    /**
     * Trims GPU texture and FBO caches strictly on `NativeRenderThread`.
     * level: 0 = SOFT, 1 = AGGRESSIVE, 2 = EMERGENCY.
     */
    void trimMemory(int32_t level);

    bool hasFfmpeg() const noexcept;
    bool oboeAvailable() const noexcept;
    static std::string getFfmpegVersionInfo();
    NativeEngineCapabilities queryCapabilities() const;

    // Versioned C++20 TimelineSnapshot & Incremental Diff Graph
    NativeSnapshotDiff applyTimelineSnapshot(const uint8_t* data, size_t sizeBytes);
    std::shared_ptr<const NativeTimelineSnapshot> currentTimelineSnapshot() const;

    // Dedicated C++ EGL 1.5 / GLES 3.0 Render Thread Surface Lifecycle
    bool attachDisplaySurface(
        ANativeWindow* window,
        int32_t width,
        int32_t height,
        int32_t shortSideCapPx,
        int32_t* outOesTexIds,
        int32_t outTexCount
    );
    void resizeDisplaySurface(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx);
    void detachDisplaySurface();
    void requestRender();

    // Audio & Master Clock controls (unlimited FFmpeg libswresample tracks)
    bool configureAudioTracks(const std::vector<NativeAudioTrackSpec>& specs);
    bool updateAudioTrackParams(const std::vector<NativeAudioTrackSpec>& specs);
    bool play();
    void pause();
    void seekTo(int64_t timelineUs);
    void setScrubbing(bool scrubbing);
    void setPlaybackRate(float rate);
    void setAudioDuckGain(float gain) noexcept;
    int64_t getMasterClockUs() const noexcept;
    void releaseAudio();

    // Multi-Track Video Decoder Pool (Dual-Slot Main + 4 Visible PiP)
    void configureVideoPool(int32_t maxHardwareDecoders);
    bool attachVideoLayer(const NativeVideoLayerSpec& spec, ANativeWindow* window);
    void detachVideoLayer(int32_t layerId);
    void updateVisibleWindow(int64_t timelineUs);
    NativeLayerStats getLayerStats(int32_t layerId) const;
    void releaseVideoPool();

    // Multi-OES + SW-2D Compositor & ASurfaceTexture Slot controls (strictly routed via NativeRenderThread)
    bool initGl(int32_t shortSideCapPx, int32_t* outOesTexIds, int32_t outTexCount);
    void resizeGl(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx);
    bool attachSlotSurfaceTexture(int32_t slotIndex, ASurfaceTexture* surfaceTexture);
    void markSlotFrameAvailable(int32_t slotIndex) noexcept;
    bool hasFirstMainFrame() const noexcept;
    void updateLayerTransforms(const float* packedTransforms, int32_t slotCount);
    void renderFrame();
    void releaseGl();

    // Still image, .fcolor & freeze-frame texture cache FD registration (0 HW decoder slots)
    bool registerStaticMediaFd(const std::string& cacheKey, int fd, int64_t length);

    // Phase 3B Zero-GC Overlay GPU Texture Cache (Text/Captions/Stickers/Static Image PiP)
    bool uploadOverlayTexture(
        const std::string& overlayId,
        int64_t contentHash,
        const uint8_t* rgbaPixels,
        int32_t width,
        int32_t height,
        int32_t strideBytes,
        bool premultipliedAlpha = true
    );
    void evictUnusedOverlayTextures(const std::vector<std::string>& activeOverlayIds);

    // Phase 3B Universal Cross-Device Performance Governor
    NativeGovernorSnapshot getPerformanceGovernorSnapshot() const;
    int32_t maxOverlayBitmapDimPx() const noexcept;
    void refreshSafeModeProfile();

    // Phase 5A Opt-In Live Native Perf HUD Snapshot (polled at ~2Hz off hot paths)
    NativePerfMetricsSnapshot getPerfMetricsSnapshot() const;
    static std::string buildDefaultPerfMetricsJson();
    static std::string formatPerfMetricsJson(const NativePerfMetricsSnapshot& metrics);

private:
    NativeEngine();

    NativeEngine(const NativeEngine&) = delete;
    NativeEngine& operator=(const NativeEngine&) = delete;

    void applySnapshotTransformsAndTimings(
        const NativeTimelineSnapshot& snapshot,
        const NativeSnapshotDiff& diff
    );

    std::atomic<bool> shutdownDone_{false};
    std::atomic<bool> suspendedForExport_{false};
    std::atomic<bool> suspendedForBackground_{false};
    std::atomic<bool> scrubbing_{false};
    std::atomic<int64_t> preservedPlayheadUs_{0};

    mutable std::mutex perfSampleMutex_;
    mutable int64_t lastPerfSampleNs_ = 0;
    mutable int64_t lastPerfSampleFrames_ = 0;
    mutable float lastMeasuredFps_ = 0.0f;

    NativeMasterClock masterClock_;
    NativeTimelineGraph timelineGraph_;
    std::unique_ptr<NativeAudioMixerPipeline> audioMixerPipeline_;
    std::unique_ptr<NativeOboeMixer> oboeMixer_;
    std::unique_ptr<NativeDecoderPool> videoPool_;
    std::unique_ptr<NativeGlCompositor> glCompositor_;
    std::unique_ptr<NativeImageTextureCache> imageCache_;
    std::unique_ptr<NativeOverlayTextureCache> overlayCache_;
    std::unique_ptr<NativePerformanceGovernor> perfGovernor_;
    std::unique_ptr<NativeSurfaceSlotManager> surfaceSlots_;
    std::unique_ptr<NativeRenderThread> renderThread_;
};

} // namespace flowcut
