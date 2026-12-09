#pragma once

#include <GLES3/gl3.h>
#include <android/surface_texture.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <mutex>

#include "audio/NativeMasterClock.h"
#include "core/NativePerformanceGovernor.h"
#include "core/NativeTimelineGraph.h"
#include "gl/NativeGlCompositor.h"
#include "gl/NativeImageTextureCache.h"
#include "gl/NativeOverlayTextureCache.h"
#include "video/NativeDecoderPool.h"
#include "video/NativeVideoTypes.h"

namespace flowcut {

/**
 * Owns 6 GL_TEXTURE_EXTERNAL_OES texture slots + 6 GL_TEXTURE_2D SW-fallback textures and
 * their bound NDK ASurfaceTexture* handles:
 *   - Slot 0: Main A
 *   - Slots 1..4: Visible PiP overlays 0..3
 *   - Slot 5: Main B (pre-warmed next sequential clip for zero-black-frame gapless cuts & transitions)
 *
 * Strictly executes all GL calls on `NativeRenderThread`:
 *   - Latches OES frames via `ASurfaceTexture_updateTexImage`
 *   - Uploads SW FFmpeg RGBA8888 frames to `GL_TEXTURE_2D` via `glTexImage2D`/`glTexSubImage2D`
 *   - Routes latched slot textures + `NativeImageTextureCache` into `NativeGlCompositor::renderFrame`
 *   - Retains the last valid main frame across cuts & scrubbing so ZERO black frames flash.
 */
class NativeSurfaceSlotManager {
public:
    static constexpr int kTotalSurfaceSlots = video_policy::kTotalSurfaceSlots; // 6
    static constexpr int kMaxSlots = NativeGlCompositor::kMaxSlots;             // 5 composited slots

    NativeSurfaceSlotManager();
    ~NativeSurfaceSlotManager();

    NativeSurfaceSlotManager(const NativeSurfaceSlotManager&) = delete;
    NativeSurfaceSlotManager& operator=(const NativeSurfaceSlotManager&) = delete;

    /** Allocates 6 OES + 6 SW 2D textures on the GL thread; writes up to [outCount] OES IDs. */
    void onGlContextCreated(int32_t* outTexIds, int32_t outCount = kTotalSurfaceSlots);

    /**
     * Attaches an ASurfaceTexture* (obtained via ASurfaceTexture_fromSurfaceTexture) to [slotIndex] (0..5).
     * Takes ownership of [surfaceTexture] (caller must not release it after passing).
     */
    bool attachSurfaceTexture(int32_t slotIndex, ASurfaceTexture* surfaceTexture);

    void detachSurfaceTexture(int32_t slotIndex);
    void detachAllSurfaceTextures();

    /** Lock-free notification from Java SurfaceTexture.OnFrameAvailableListener. */
    void markSlotFrameAvailable(int32_t slotIndex) noexcept;

    /** True once either Main slot (0 or 5) or a static/freeze main clip has rendered a frame. */
    bool hasFirstMainFrame() const noexcept {
        return firstMainFrameLatched_.load(std::memory_order_acquire);
    }

    /** Total compositor frames drawn on NativeRenderThread (lock-free). */
    [[nodiscard]] int64_t framesDrawn() const noexcept {
        return framesDrawn_.load(std::memory_order_relaxed);
    }

    /** Runs strictly on NativeRenderThread: updates pool, drains overlay cache, latches OES & SW frames, draws. */
    void renderFrame(
        const NativeMasterClock& masterClock,
        const NativeTimelineGraph& timelineGraph,
        NativeImageTextureCache& imageCache,
        NativeOverlayTextureCache& overlayCache,
        const NativePerformanceGovernor& perfGovernor,
        NativeDecoderPool& decoderPool,
        NativeGlCompositor& compositor
    );

    /** Releases GL OES + SW 2D textures and all held ASurfaceTexture references cleanly. */
    void releaseGl();
    void releaseAll();

private:
    static void setIdentityMatrix(std::array<float, 16>& m) noexcept;
    static void setSwTransformMatrix(std::array<float, 16>& m, int32_t rotationDegrees) noexcept;

    std::mutex slotMutex_;
    std::array<GLuint, kTotalSurfaceSlots> oesTexIds_{{0, 0, 0, 0, 0, 0}};
    std::array<GLuint, kTotalSurfaceSlots> swTexIds_{{0, 0, 0, 0, 0, 0}};
    std::array<int32_t, kTotalSurfaceSlots> swTexWidths_{{0, 0, 0, 0, 0, 0}};
    std::array<int32_t, kTotalSurfaceSlots> swTexHeights_{{0, 0, 0, 0, 0, 0}};
    std::array<uint64_t, kTotalSurfaceSlots> swFrameGens_{{0, 0, 0, 0, 0, 0}};
    std::array<bool, kTotalSurfaceSlots> slotUsesSw2d_{{false, false, false, false, false, false}};
    std::array<ASurfaceTexture*, kTotalSurfaceSlots> surfaceTextures_{{nullptr, nullptr, nullptr, nullptr, nullptr, nullptr}};
    std::array<std::array<float, 16>, kTotalSurfaceSlots> stMatrices_{};
    std::array<bool, kTotalSurfaceSlots> slotHasFrame_{{false, false, false, false, false, false}};
    std::array<std::atomic<bool>, kTotalSurfaceSlots> slotDirty_{};

    // Reusable CPU staging buffer on NativeRenderThread (avoids per-frame heap thrashing)
    NativeSwRgbaFrame stagingSwFrame_;
    int32_t lastReadyMainSlot_ = video_policy::kMainSlotA;

    std::atomic<int64_t> framesDrawn_{0};
    std::atomic<bool> firstMainFrameLatched_{false};
    int64_t lastHeartbeatMonoMs_ = 0;
};

} // namespace flowcut
