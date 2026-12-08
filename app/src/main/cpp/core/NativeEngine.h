#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "audio/NativeAudioTrackDecoder.h"
#include "audio/NativeMasterClock.h"
#include "audio/NativeOboeMixer.h"
#include "gl/NativeGlCompositor.h"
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
 * Core native media engine session holder for FlowCut's C++ pipeline.
 * Owns [NativeMasterClock], [NativeAudioTrackDecoder], [NativeOboeMixer],
 * [NativeDecoderPool], [NativeGlCompositor], and [NativeSurfaceSlotManager].
 */
class NativeEngine {
public:
    static NativeEngine* create();
    static void destroy(NativeEngine* engine);

    ~NativeEngine();

    bool hasFfmpeg() const noexcept;
    bool oboeAvailable() const noexcept;
    NativeEngineCapabilities queryCapabilities() const;

    // Phase B: Lock-free Master Clock + Oboe Multi-Track Audio controls
    bool configureAudioTracks(const std::vector<NativeAudioTrackSpec>& specs);
    bool play();
    void pause();
    void seekTo(int64_t timelineUs);
    void setPlaybackRate(float rate);
    int64_t getMasterClockUs() const noexcept;
    void releaseAudio();

    // Phase C: Multi-Track Video Decoder Pool (1 Main + 4 Visible PiP)
    void configureVideoPool(int32_t maxHardwareDecoders);
    bool attachVideoLayer(const NativeVideoLayerSpec& spec, ANativeWindow* window);
    void detachVideoLayer(int32_t layerId);
    void updateVisibleWindow(int64_t timelineUs);
    NativeLayerStats getLayerStats(int32_t layerId) const;
    void releaseVideoPool();

    // Phase D: Single-Pass GLES 3.0 Multi-OES Compositor & ASurfaceTexture Slot Manager
    bool initGl(int32_t shortSideCapPx, int32_t outOesTexIds[NativeGlCompositor::kMaxSlots]);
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

    NativeMasterClock masterClock_;
    std::unique_ptr<NativeAudioTrackDecoder> trackDecoder_;
    std::unique_ptr<NativeOboeMixer> oboeMixer_;
    std::unique_ptr<NativeDecoderPool> videoPool_;
    std::unique_ptr<NativeGlCompositor> glCompositor_;
    std::unique_ptr<NativeSurfaceSlotManager> surfaceSlots_;
};

} // namespace flowcut
