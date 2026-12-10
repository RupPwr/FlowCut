#pragma once

#include <android/native_window.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>

#include "audio/NativeMasterClock.h"
#include "core/NativeTimeMap.h"
#include "video/NativeVideoTrackDecoder.h"
#include "video/NativeVideoTypes.h"

namespace flowcut {

struct NativeDecoderPoolPerfStats {
    int32_t mainHwCount = 0;
    int32_t mainSwCount = 0;
    int32_t pipHwCount = 0;
    int32_t pipSwCount = 0;
    int64_t droppedFrames = 0;
};

/**
 * Dynamic multi-track native video decoder pool managing up to 6 simultaneous active decoders
 * (2 Main for dual-slot gapless pre-warming + 4 visible PiP) across any number of registered clips.
 *
 * Enforces:
 *  - Dual-slot Main gapless transitions: active Main clip + pre-warmed Next Main clip (within 1.5s)
 *    alternating between surface slots 0 (Main A) and 5 (Main B) for 0-black-frame cuts.
 *  - Visible-window admission & immediate eviction for PiP layers ([t - 200ms, t + 500ms]).
 *  - DeviceQuirkRegistry-aware hardware VPU budget allocation (Main priority first, then PiPs).
 *  - Silent FFmpeg SW fallback spillover onto GL_TEXTURE_2D when HW slots are exhausted or fail.
 *  - Zero-black-frame scrubbing (`setScrubbing`).
 */
class NativeDecoderPool {
public:
    explicit NativeDecoderPool(const NativeMasterClock& masterClock);
    ~NativeDecoderPool();

    NativeDecoderPool(const NativeDecoderPool&) = delete;
    NativeDecoderPool& operator=(const NativeDecoderPool&) = delete;

    void configure(int32_t maxHardwareDecoders);

    /** Sets callback invoked when any SW FFmpeg decoder publishes a new RGBA frame. */
    void setSwFrameReadyCallback(std::function<void()> callback);

    /**
     * Registers or replaces a video layer with its target ANativeWindow (acquired internally).
     * Immediately evaluates visible-window admission at the current master clock timestamp.
     */
    bool attachLayer(
        const NativeVideoLayerSpec& spec,
        ANativeWindow* window,
        const NativeTimeMap* initialTimeMap = nullptr
    );

    void detachLayer(int32_t layerId);

    /**
     * Updates a registered layer's timeline bounds, TimeMap, and z-order in-place with ZERO
     * decoder teardown (keeps existing hardware/software codec instance alive).
     */
    bool updateLayerTiming(
        int32_t layerId,
        int64_t timelineStartUs,
        int64_t timelineEndUs,
        const NativeTimeMap& timeMap,
        int32_t zOrder
    );

    /**
     * Re-evaluates active layers (Dual-slot Main + visible PiPs), evicting decoders behind the
     * playhead and pre-warming the next sequential main clip on its alternating surface slot.
     */
    void updateTimelineWindow(int64_t currentTimelineUs);

    void notifyPlaybackStateChanged();
    void notifySeek();
    void setScrubbing(bool scrubbing);

    [[nodiscard]] bool isScrubbing() const noexcept {
        return scrubbing_.load(std::memory_order_acquire);
    }

    /** Currently active main surface slot (`0` = Main A or `5` = Main B). */
    [[nodiscard]] int32_t activeMainSlotIndex() const noexcept {
        return activeMainSlotIndex_.load(std::memory_order_acquire);
    }

    /** Returns the surface slot `(0..5)` bound to [layerId], or `-1` if not registered. */
    [[nodiscard]] int32_t slotIndexForLayer(int32_t layerId) const;

    /**
     * Copies the latest SW FFmpeg RGBA frame for [slotIndex] if newer than [lastGeneration].
     * Also reports via [outIsSwMode] whether the slot's active decoder is currently in SW_FFMPEG mode.
     * Called strictly on `NativeRenderThread`.
     */
    bool consumeSwFrameForSlot(
        int32_t slotIndex,
        uint64_t lastGeneration,
        NativeSwRgbaFrame& outFrame,
        bool& outIsSwMode
    ) const;

    NativeLayerStats getLayerStats(int32_t layerId) const;
    NativeDecoderPoolPerfStats getPerfStats() const;
    std::string formatHeartbeatSummary() const;
    void releaseAll();

private:
    struct RegisteredLayer {
        NativeVideoLayerSpec spec;
        NativeTimeMap timeMap;
        bool hasTimeMap = false;
        int ownedFd = -1;
        ANativeWindow* window = nullptr;
    };

    void retireActiveDecoderLocked(std::unique_ptr<NativeVideoTrackDecoder>& decoder);
    void releaseRegisteredLayerResources(RegisteredLayer& layer);
    void reconcileWindowLocked(int64_t currentTimelineUs);
    static int32_t resolveSlotForLayer(const NativeVideoLayerSpec& spec) noexcept;

    const NativeMasterClock& masterClock_;
    mutable std::mutex poolMutex_;

    int32_t maxHardwareDecoders_ = 4;
    int64_t lastWindowTimelineUs_ = 0;
    int64_t retiredDroppedFrames_ = 0;
    std::atomic<bool> scrubbing_{false};
    std::atomic<int32_t> activeMainSlotIndex_{video_policy::kMainSlotA};
    std::function<void()> swFrameReadyCallback_;

    std::unordered_map<int32_t, RegisteredLayer> registeredLayers_;
    std::unordered_map<int32_t, std::unique_ptr<NativeVideoTrackDecoder>> activeDecoders_;
    std::array<int32_t, video_policy::kTotalSurfaceSlots> slotToLayerId_{{-1, -1, -1, -1, -1, -1}};
};

} // namespace flowcut
