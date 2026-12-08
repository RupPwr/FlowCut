#include "gl/NativeSurfaceSlotManager.h"

#include <GLES2/gl2ext.h>

#include <algorithm>

namespace flowcut {

NativeSurfaceSlotManager::NativeSurfaceSlotManager() {
    for (int i = 0; i < kMaxSlots; ++i) {
        setIdentityMatrix(stMatrices_[i]);
    }
}

NativeSurfaceSlotManager::~NativeSurfaceSlotManager() {
    releaseAll();
}

void NativeSurfaceSlotManager::setIdentityMatrix(std::array<float, 16>& m) noexcept {
    m.fill(0.0f);
    m[0] = 1.0f;
    m[5] = 1.0f;
    m[10] = 1.0f;
    m[15] = 1.0f;
}

void NativeSurfaceSlotManager::onGlContextCreated(int32_t outTexIds[kMaxSlots]) {
    std::lock_guard<std::mutex> lock(slotMutex_);

    // Release any stale ASurfaceTexture refs from a previous EGL context before creating new OES IDs.
    for (int i = 0; i < kMaxSlots; ++i) {
        if (surfaceTextures_[i] != nullptr) {
            ASurfaceTexture_release(surfaceTextures_[i]);
            surfaceTextures_[i] = nullptr;
        }
        setIdentityMatrix(stMatrices_[i]);
    }

    glGenTextures(kMaxSlots, oesTexIds_.data());
    for (int i = 0; i < kMaxSlots; ++i) {
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexIds_[i]);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        if (outTexIds != nullptr) {
            outTexIds[i] = static_cast<int32_t>(oesTexIds_[i]);
        }
    }
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
}

bool NativeSurfaceSlotManager::attachSurfaceTexture(int32_t slotIndex, ASurfaceTexture* surfaceTexture) {
    if (slotIndex < 0 || slotIndex >= kMaxSlots) {
        if (surfaceTexture != nullptr) {
            ASurfaceTexture_release(surfaceTexture);
        }
        return false;
    }

    std::lock_guard<std::mutex> lock(slotMutex_);
    if (surfaceTextures_[slotIndex] != nullptr) {
        ASurfaceTexture_release(surfaceTextures_[slotIndex]);
    }
    surfaceTextures_[slotIndex] = surfaceTexture;
    setIdentityMatrix(stMatrices_[slotIndex]);
    return surfaceTexture != nullptr;
}

void NativeSurfaceSlotManager::detachSurfaceTexture(int32_t slotIndex) {
    if (slotIndex < 0 || slotIndex >= kMaxSlots) return;
    std::lock_guard<std::mutex> lock(slotMutex_);
    if (surfaceTextures_[slotIndex] != nullptr) {
        ASurfaceTexture_release(surfaceTextures_[slotIndex]);
        surfaceTextures_[slotIndex] = nullptr;
    }
    setIdentityMatrix(stMatrices_[slotIndex]);
}

void NativeSurfaceSlotManager::renderFrame(
    const NativeMasterClock& masterClock,
    NativeDecoderPool& decoderPool,
    NativeGlCompositor& compositor
) {
    // 1) Advance dynamic visible-window admission/eviction from authoritative lock-free MasterClock.
    const int64_t timelineUs = masterClock.getCurrentTimelineUs();
    decoderPool.updateTimelineWindow(timelineUs);

    // 2) Latch latest decoded frames into OES textures & read their 4x4 ST matrices on GL thread.
    std::array<GLuint, kMaxSlots> texSnapshot{};
    uint32_t attachedMask = 0u;
    {
        std::lock_guard<std::mutex> lock(slotMutex_);
        texSnapshot = oesTexIds_;
        for (int i = 0; i < kMaxSlots; ++i) {
            ASurfaceTexture* st = surfaceTextures_[i];
            if (st != nullptr && oesTexIds_[i] != 0u) {
                if (ASurfaceTexture_updateTexImage(st) == 0) {
                    ASurfaceTexture_getTransformMatrix(st, stMatrices_[i].data());
                }
                attachedMask |= (1u << i);
            }
        }
        // 3) Single-pass 5-OES composite draw into capped FBO + display blit.
        compositor.onDrawFrame(texSnapshot, stMatrices_, attachedMask);
    }
}

void NativeSurfaceSlotManager::releaseGl() {
    std::lock_guard<std::mutex> lock(slotMutex_);
    for (int i = 0; i < kMaxSlots; ++i) {
        if (surfaceTextures_[i] != nullptr) {
            ASurfaceTexture_release(surfaceTextures_[i]);
            surfaceTextures_[i] = nullptr;
        }
        setIdentityMatrix(stMatrices_[i]);
    }
    bool anyTex = false;
    for (GLuint id : oesTexIds_) {
        if (id != 0u) anyTex = true;
    }
    if (anyTex) {
        glDeleteTextures(kMaxSlots, oesTexIds_.data());
        oesTexIds_.fill(0u);
    }
}

void NativeSurfaceSlotManager::releaseAll() {
    std::lock_guard<std::mutex> lock(slotMutex_);
    for (int i = 0; i < kMaxSlots; ++i) {
        if (surfaceTextures_[i] != nullptr) {
            ASurfaceTexture_release(surfaceTextures_[i]);
            surfaceTextures_[i] = nullptr;
        }
        setIdentityMatrix(stMatrices_[i]);
    }
    oesTexIds_.fill(0u);
}

} // namespace flowcut
