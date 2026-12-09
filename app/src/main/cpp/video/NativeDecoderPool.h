#pragma once

#include <android/native_window.h>

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>

#include "audio/NativeMasterClock.h"
#include "core/NativeTimeMap.h"
#include "video/NativeVideoTrackDecoder.h"
#include "video/NativeVideoTypes.h"

namespace flowcut {

/**
 * Dynamic multi-track native video decoder pool managing up to 5 simultaneous active decoders
 * (1 Main + 4 visible PiP) across any number of registered timeline clips.
 *
 * Enforces:
 *  - Visible-window admission & immediate eviction ([t - 200ms, t + 500ms]).
 *  - Dynamic hardware VPU budget allocation (Main priority first, then visible PiPs in z-order).
 *  - Silent SW fallback spillover when hardware slots are exhausted without ever hiding layers.
 */
class NativeDecoderPool {
public:
    explicit NativeDecoderPool(const NativeMasterClock& masterClock);
    ~NativeDecoderPool();

    NativeDecoderPool(const NativeDecoderPool&) = delete;
    NativeDecoderPool& operator=(const NativeDecoderPool&) = delete;

    void configure(int32_t maxHardwareDecoders);

    /**
     * Registers or replaces a video layer with its target ANativeWindow (acquired internally).
     * Immediately evaluates visible-window admission at the current master clock timestamp.
     */
    bool attachLayer(const NativeVideoLayerSpec& spec, ANativeWindow* window);

    void detachLayer(int32_t layerId);

    /**
     * Updates a registered layer's timeline bounds, TimeMap, and z-order in-place with ZERO
     * decoder teardown (keeps existing hardware/software MediaCodec/FFmpeg instance alive).
     */
    bool updateLayerTiming(
        int32_t layerId,
        int64_t timelineStartUs,
        int64_t timelineEndUs,
        const NativeTimeMap& timeMap,
        int32_t zOrder
    );

    /**
     * Re-evaluates active layers overlapping [currentTimelineUs - 200ms, currentTimelineUs + 500ms],
     * immediately releasing decoders behind the playhead and admitting upcoming layers.
     */
    void updateTimelineWindow(int64_t currentTimelineUs);

    void notifyPlaybackStateChanged();
    void notifySeek();

    NativeLayerStats getLayerStats(int32_t layerId) const;
    std::string formatHeartbeatSummary() const;
    void releaseAll();

private:
    struct RegisteredLayer {
        NativeVideoLayerSpec spec;
        int ownedFd = -1;
        ANativeWindow* window = nullptr;
    };

    void releaseRegisteredLayerResources(RegisteredLayer& layer);
    void reconcileWindowLocked(int64_t currentTimelineUs);

    const NativeMasterClock& masterClock_;
    mutable std::mutex poolMutex_;

    int32_t maxHardwareDecoders_ = 4;
    int64_t lastWindowTimelineUs_ = 0;

    std::unordered_map<int32_t, RegisteredLayer> registeredLayers_;
    std::unordered_map<int32_t, std::unique_ptr<NativeVideoTrackDecoder>> activeDecoders_;
};

} // namespace flowcut
