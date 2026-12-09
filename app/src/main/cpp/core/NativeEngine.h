#pragma once

#include <android/native_window.h>
#include <android/surface_texture.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeMasterClock.h"
#include "audio/NativeOboeMixer.h"
#include "core/NativeTimelineGraph.h"
#include "gl/NativeGlCompositor.h"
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
    bool play();
    void pause();
    void seekTo(int64_t timelineUs);
    void setScrubbing(bool scrubbing);
    void setPlaybackRate(float rate);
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

private:
    NativeEngine();

    NativeEngine(const NativeEngine&) = delete;
    NativeEngine& operator=(const NativeEngine&) = delete;

    void applySnapshotTransformsAndTimings(
        const NativeTimelineSnapshot& snapshot,
        const NativeSnapshotDiff& diff
    );

    std::atomic<bool> shutdownDone_{false};

    NativeMasterClock masterClock_;
    NativeTimelineGraph timelineGraph_;
    std::unique_ptr<NativeAudioMixerPipeline> audioMixerPipeline_;
    std::unique_ptr<NativeOboeMixer> oboeMixer_;
    std::unique_ptr<NativeDecoderPool> videoPool_;
    std::unique_ptr<NativeGlCompositor> glCompositor_;
    std::unique_ptr<NativeSurfaceSlotManager> surfaceSlots_;
    std::unique_ptr<NativeRenderThread> renderThread_;
};

} // namespace flowcut
