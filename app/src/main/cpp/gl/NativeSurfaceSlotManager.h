#pragma once

#include <GLES3/gl3.h>
#include <android/surface_texture.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <mutex>

#include "audio/NativeMasterClock.h"
#include "gl/NativeGlCompositor.h"
#include "video/NativeDecoderPool.h"

namespace flowcut {

/**
 * Owns 5 GL_TEXTURE_EXTERNAL_OES texture slots and their bound NDK ASurfaceTexture* handles
 * (slot 0 = Main, slots 1..4 = visible PiP overlays).
 *
 * Tracks per-slot frame availability via markSlotFrameAvailable() + ASurfaceTexture timestamps,
 * updates NativeDecoderPool's visible window from NativeMasterClock, latches OES frames on the
 * GL thread, invokes NativeGlCompositor::onDrawFrame(), and emits a 2s throttled heartbeat log.
 */
class NativeSurfaceSlotManager {
public:
    static constexpr int kMaxSlots = NativeGlCompositor::kMaxSlots;

    NativeSurfaceSlotManager();
    ~NativeSurfaceSlotManager();

    NativeSurfaceSlotManager(const NativeSurfaceSlotManager&) = delete;
    NativeSurfaceSlotManager& operator=(const NativeSurfaceSlotManager&) = delete;

    /** Allocates 5 GL_TEXTURE_EXTERNAL_OES texture IDs on the GL thread. */
    void onGlContextCreated(int32_t outTexIds[kMaxSlots]);

    /**
     * Attaches an ASurfaceTexture* (obtained via ASurfaceTexture_fromSurfaceTexture) to [slotIndex].
     * Takes ownership of [surfaceTexture] (caller must not release it after passing).
     */
    bool attachSurfaceTexture(int32_t slotIndex, ASurfaceTexture* surfaceTexture);

    void detachSurfaceTexture(int32_t slotIndex);

    /** Lock-free notification from Java SurfaceTexture.OnFrameAvailableListener. */
    void markSlotFrameAvailable(int32_t slotIndex) noexcept;

    /** True once slot 0 (Main) has latched at least one decoded video frame. */
    bool hasFirstMainFrame() const noexcept {
        return firstMainFrameLatched_.load(std::memory_order_acquire);
    }

    /** Runs on the GL render thread: syncs window, updates OES textures, and executes single-pass draw. */
    void renderFrame(
        const NativeMasterClock& masterClock,
        NativeDecoderPool& decoderPool,
        NativeGlCompositor& compositor
    );

    /** Releases GL OES textures and all held ASurfaceTexture references cleanly. */
    void releaseGl();
    void releaseAll();

private:
    static void setIdentityMatrix(std::array<float, 16>& m) noexcept;

    std::mutex slotMutex_;
    std::array<GLuint, kMaxSlots> oesTexIds_{{0, 0, 0, 0, 0}};
    std::array<ASurfaceTexture*, kMaxSlots> surfaceTextures_{{nullptr, nullptr, nullptr, nullptr, nullptr}};
    std::array<std::array<float, 16>, kMaxSlots> stMatrices_{};
    std::array<bool, kMaxSlots> slotHasFrame_{{false, false, false, false, false}};
    std::array<std::atomic<bool>, kMaxSlots> slotDirty_{};

    std::atomic<int64_t> framesDrawn_{0};
    std::atomic<bool> firstMainFrameLatched_{false};
    int64_t lastHeartbeatMonoMs_ = 0;
};

} // namespace flowcut
