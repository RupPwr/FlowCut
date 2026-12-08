#pragma once

#include <GLES3/gl3.h>
#include <android/surface_texture.h>

#include <array>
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
 * On each GL render tick, updates NativeDecoderPool's visible window from NativeMasterClock,
 * latches the latest decoded frame via ASurfaceTexture_updateTexImage() + getTransformMatrix(),
 * and invokes NativeGlCompositor::onDrawFrame().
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
};

} // namespace flowcut
