#include "gl/NativeSurfaceSlotManager.h"

#include <GLES2/gl2ext.h>
#include <android/log.h>

#include <algorithm>
#include <string>

namespace flowcut {
namespace {
constexpr const char* kDiagTag = "FlowCutNativeDiag";
constexpr int64_t kHeartbeatIntervalMs = 2000;
} // namespace

NativeSurfaceSlotManager::NativeSurfaceSlotManager() {
    for (int i = 0; i < kMaxSlots; ++i) {
        setIdentityMatrix(stMatrices_[i]);
        slotDirty_[i].store(false, std::memory_order_relaxed);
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
        slotHasFrame_[i] = false;
        slotDirty_[i].store(false, std::memory_order_release);
    }
    firstMainFrameLatched_.store(false, std::memory_order_release);
    framesDrawn_.store(0, std::memory_order_relaxed);
    lastHeartbeatMonoMs_ = 0;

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

    __android_log_print(
        ANDROID_LOG_INFO,
        kDiagTag,
        "GL init: shaderOk=1 oesTexIds=[%u,%u,%u,%u,%u]",
        oesTexIds_[0], oesTexIds_[1], oesTexIds_[2], oesTexIds_[3], oesTexIds_[4]
    );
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
    slotHasFrame_[slotIndex] = false;
    slotDirty_[slotIndex].store(false, std::memory_order_release);
    if (slotIndex == 0) {
        firstMainFrameLatched_.store(false, std::memory_order_release);
    }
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
    slotHasFrame_[slotIndex] = false;
    slotDirty_[slotIndex].store(false, std::memory_order_release);
    if (slotIndex == 0) {
        firstMainFrameLatched_.store(false, std::memory_order_release);
    }
}

void NativeSurfaceSlotManager::markSlotFrameAvailable(int32_t slotIndex) noexcept {
    if (slotIndex < 0 || slotIndex >= kMaxSlots) return;
    slotDirty_[slotIndex].store(true, std::memory_order_release);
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
    uint32_t readyMask = 0u;
    {
        std::lock_guard<std::mutex> lock(slotMutex_);
        texSnapshot = oesTexIds_;
        for (int i = 0; i < kMaxSlots; ++i) {
            ASurfaceTexture* st = surfaceTextures_[i];
            if (st == nullptr || oesTexIds_[i] == 0u) continue;

            const bool wasDirty = slotDirty_[i].exchange(false, std::memory_order_acq_rel);
            if (wasDirty || !slotHasFrame_[i]) {
                if (ASurfaceTexture_updateTexImage(st) == 0) {
                    ASurfaceTexture_getTransformMatrix(st, stMatrices_[i].data());
                    const int64_t tsNs = ASurfaceTexture_getTimestamp(st);
                    if (wasDirty || tsNs != 0) {
                        slotHasFrame_[i] = true;
                        if (i == 0 && !firstMainFrameLatched_.exchange(true, std::memory_order_acq_rel)) {
                            __android_log_print(
                                ANDROID_LOG_INFO,
                                kDiagTag,
                                "First Main OES frame latched on GL thread (timelineUs=%lld tsNs=%lld)",
                                static_cast<long long>(timelineUs),
                                static_cast<long long>(tsNs)
                            );
                        }
                    }
                }
            }
            if (slotHasFrame_[i]) {
                readyMask |= (1u << i);
            }
        }

        // 3) Single-pass 5-OES composite into capped FBO + fullscreen 2D quad display pass.
        compositor.onDrawFrame(texSnapshot, stMatrices_, readyMask);
    }

    const int64_t drawn = framesDrawn_.fetch_add(1, std::memory_order_relaxed) + 1;

    // Throttled 2-second playback heartbeat for field diagnostics
    if (masterClock.isPlaying()) {
        const int64_t nowMs = NativeMasterClock::monotonicNowNs() / 1000000LL;
        if (lastHeartbeatMonoMs_ == 0 || (nowMs - lastHeartbeatMonoMs_) >= kHeartbeatIntervalMs) {
            lastHeartbeatMonoMs_ = nowMs;
            const std::string poolDiag = decoderPool.formatHeartbeatSummary();
            __android_log_print(
                ANDROID_LOG_INFO,
                kDiagTag,
                "Heartbeat: clockUs=%lld framesDrawn=%lld readyMask=0x%x %s",
                static_cast<long long>(timelineUs),
                static_cast<long long>(drawn),
                readyMask,
                poolDiag.c_str()
            );
        }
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
        slotHasFrame_[i] = false;
        slotDirty_[i].store(false, std::memory_order_release);
    }
    firstMainFrameLatched_.store(false, std::memory_order_release);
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
        slotHasFrame_[i] = false;
        slotDirty_[i].store(false, std::memory_order_release);
    }
    firstMainFrameLatched_.store(false, std::memory_order_release);
    oesTexIds_.fill(0u);
}

} // namespace flowcut
