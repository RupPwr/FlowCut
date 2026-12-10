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
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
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

void NativeSurfaceSlotManager::setSwTransformMatrix(std::array<float, 16>& m, int32_t rotationDegrees) noexcept {
    // Shader supplies p = (local.x, 1.0 - local.y, 0.0, 1.0) where local (0,0) is top-left.
    // FFmpeg RGBA8888 uploaded to GL_TEXTURE_2D has row 0 at v=0 (top-left).
    m.fill(0.0f);
    m[10] = 1.0f;
    m[15] = 1.0f;
    const int32_t normRot = ((rotationDegrees % 360) + 360) % 360;
    if (normRot == 90) {
        // u = 1.0 - p.y (= local.y), v = 1.0 - p.x (= 1.0 - local.x)
        m[4] = -1.0f; m[12] = 1.0f;
        m[1] = -1.0f; m[13] = 1.0f;
    } else if (normRot == 180) {
        // u = 1.0 - p.x, v = p.y
        m[0] = -1.0f; m[12] = 1.0f;
        m[5] = 1.0f;  m[13] = 0.0f;
    } else if (normRot == 270) {
        // u = p.y, v = p.x
        m[4] = 1.0f; m[12] = 0.0f;
        m[1] = 1.0f; m[13] = 0.0f;
    } else {
        // 0 degrees: u = p.x (= local.x), v = 1.0 - p.y (= local.y)
        m[0] = 1.0f;  m[12] = 0.0f;
        m[5] = -1.0f; m[13] = 1.0f;
    }
}

void NativeSurfaceSlotManager::onGlContextCreated(int32_t* outTexIds, int32_t outCount) {
    std::lock_guard<std::mutex> lock(slotMutex_);

    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        if (surfaceTextures_[i] != nullptr) {
            ASurfaceTexture_release(surfaceTextures_[i]);
            surfaceTextures_[i] = nullptr;
        }
        setIdentityMatrix(stMatrices_[i]);
        slotHasFrame_[i] = false;
        slotUsesSw2d_[i] = false;
        swTexWidths_[i] = 0;
        swTexHeights_[i] = 0;
        swFrameGens_[i] = 0;
        slotDirty_[i].store(false, std::memory_order_release);
    }
    lastReadyMainSlot_ = video_policy::kMainSlotA;
    firstMainFrameLatched_.store(false, std::memory_order_release);
    framesDrawn_.store(0, std::memory_order_relaxed);
    lastHeartbeatMonoMs_ = 0;

    glGenTextures(kTotalSurfaceSlots, oesTexIds_.data());
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexIds_[i]);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

    glGenTextures(kTotalSurfaceSlots, swTexIds_.data());
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        glBindTexture(GL_TEXTURE_2D, swTexIds_[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(GL_TEXTURE_2D, 0);

    if (outTexIds != nullptr && outCount > 0) {
        const int32_t copyCount = std::min<int32_t>(outCount, kTotalSurfaceSlots);
        for (int32_t i = 0; i < copyCount; ++i) {
            outTexIds[i] = static_cast<int32_t>(oesTexIds_[i]);
        }
    }

    __android_log_print(
        ANDROID_LOG_INFO,
        kDiagTag,
        "GL init: shaderOk=1 oesTexIds=[%u,%u,%u,%u,%u,%u] swTexIds=[%u,%u,%u,%u,%u,%u]",
        oesTexIds_[0], oesTexIds_[1], oesTexIds_[2], oesTexIds_[3], oesTexIds_[4], oesTexIds_[5],
        swTexIds_[0], swTexIds_[1], swTexIds_[2], swTexIds_[3], swTexIds_[4], swTexIds_[5]
    );
}

bool NativeSurfaceSlotManager::attachSurfaceTexture(int32_t slotIndex, ASurfaceTexture* surfaceTexture) {
    if (slotIndex < 0 || slotIndex >= kTotalSurfaceSlots) {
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
    slotUsesSw2d_[slotIndex] = false;
    swFrameGens_[slotIndex] = 0;
    slotDirty_[slotIndex].store(false, std::memory_order_release);
    return surfaceTexture != nullptr;
}

void NativeSurfaceSlotManager::detachSurfaceTexture(int32_t slotIndex) {
    if (slotIndex < 0 || slotIndex >= kTotalSurfaceSlots) return;
    std::lock_guard<std::mutex> lock(slotMutex_);
    if (surfaceTextures_[slotIndex] != nullptr) {
        ASurfaceTexture_release(surfaceTextures_[slotIndex]);
        surfaceTextures_[slotIndex] = nullptr;
    }
    setIdentityMatrix(stMatrices_[slotIndex]);
    slotHasFrame_[slotIndex] = false;
    slotUsesSw2d_[slotIndex] = false;
    swFrameGens_[slotIndex] = 0;
    slotDirty_[slotIndex].store(false, std::memory_order_release);
}

void NativeSurfaceSlotManager::detachAllSurfaceTextures() {
    std::lock_guard<std::mutex> lock(slotMutex_);
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        if (surfaceTextures_[i] != nullptr) {
            ASurfaceTexture_release(surfaceTextures_[i]);
            surfaceTextures_[i] = nullptr;
        }
        setIdentityMatrix(stMatrices_[i]);
        slotHasFrame_[i] = false;
        slotUsesSw2d_[i] = false;
        swFrameGens_[i] = 0;
        slotDirty_[i].store(false, std::memory_order_release);
    }
    lastReadyMainSlot_ = video_policy::kMainSlotA;
    firstMainFrameLatched_.store(false, std::memory_order_release);
}

void NativeSurfaceSlotManager::markSlotFrameAvailable(int32_t slotIndex) noexcept {
    if (slotIndex < 0 || slotIndex >= kTotalSurfaceSlots) return;
    slotDirty_[slotIndex].store(true, std::memory_order_release);
}

void NativeSurfaceSlotManager::renderFrame(
    const NativeMasterClock& masterClock,
    const NativeTimelineGraph& timelineGraph,
    NativeImageTextureCache& imageCache,
    NativeOverlayTextureCache& overlayCache,
    const NativePerformanceGovernor& perfGovernor,
    NativeDecoderPool& decoderPool,
    NativeGlCompositor& compositor
) {
    // 0) Drain any pending edit-time overlay RGBA uploads & evictions strictly on GL thread.
    overlayCache.drainPendingOnGlThread();

    // 1) Advance dynamic visible-window & dual-slot pre-warm admission from lock-free MasterClock.
    const int64_t timelineUs = masterClock.getCurrentTimelineUs();
    decoderPool.updateTimelineWindow(timelineUs);

    const int32_t desiredMainSlot = decoderPool.activeMainSlotIndex();
    uint32_t readyMask = 0u;
    uint32_t sw2dMask = 0u;

    // 2) Upload any newer SW FFmpeg RGBA8888 frames strictly on GL thread WITHOUT holding slotMutex_.
    //    swTexIds_, swFrameGens_, swTexWidths_, swTexHeights_, stagingSwFrame_ are GL-thread-only.
    std::array<bool, kTotalSurfaceSlots> slotUpdatedBySw{};
    std::array<bool, kTotalSurfaceSlots> slotRetainedBySw{};
    std::array<std::array<float, 16>, kTotalSurfaceSlots> swMatrices{};
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        bool isSwMode = false;
        const bool hasNewSwFrame = decoderPool.consumeSwFrameForSlot(
            i, swFrameGens_[i], stagingSwFrame_, isSwMode
        );
        if (hasNewSwFrame && swTexIds_[i] != 0u && stagingSwFrame_.valid()) {
            glBindTexture(GL_TEXTURE_2D, swTexIds_[i]);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            if (swTexWidths_[i] != stagingSwFrame_.width ||
                swTexHeights_[i] != stagingSwFrame_.height) {
                glTexImage2D(
                    GL_TEXTURE_2D,
                    0,
                    GL_RGBA8,
                    stagingSwFrame_.width,
                    stagingSwFrame_.height,
                    0,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    stagingSwFrame_.rgba.data()
                );
                swTexWidths_[i] = stagingSwFrame_.width;
                swTexHeights_[i] = stagingSwFrame_.height;
            } else {
                glTexSubImage2D(
                    GL_TEXTURE_2D,
                    0,
                    0,
                    0,
                    stagingSwFrame_.width,
                    stagingSwFrame_.height,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    stagingSwFrame_.rgba.data()
                );
            }
            glBindTexture(GL_TEXTURE_2D, 0);

            swFrameGens_[i] = stagingSwFrame_.generation;
            setSwTransformMatrix(swMatrices[i], stagingSwFrame_.rotationDegrees);
            slotUpdatedBySw[i] = true;

            if ((i == video_policy::kMainSlotA || i == video_policy::kMainSlotB) &&
                !firstMainFrameLatched_.exchange(true, std::memory_order_acq_rel)) {
                __android_log_print(
                    ANDROID_LOG_INFO,
                    kDiagTag,
                    "First Main SW GL_TEXTURE_2D frame uploaded (slot=%d timelineUs=%lld %dx%d)",
                    i, static_cast<long long>(timelineUs),
                    stagingSwFrame_.width, stagingSwFrame_.height
                );
            }
        } else if (isSwMode) {
            slotRetainedBySw[i] = true;
        }
    }

    // 3) Briefly hold slotMutex_ ONLY to latch dirty OES frames and snapshot minimal slot state.
    //    NEVER hold slotMutex_ across compositor.renderFrame() or decoderPool calls.
    std::array<GLuint, kTotalSurfaceSlots> snapOesTex{};
    std::array<GLuint, kTotalSurfaceSlots> snapSwTex{};
    std::array<std::array<float, 16>, kTotalSurfaceSlots> snapMatrices{};
    std::array<bool, kTotalSurfaceSlots> snapHasFrame{};
    std::array<bool, kTotalSurfaceSlots> snapUsesSw2d{};
    int32_t displayMainSlot = video_policy::kMainSlotA;
    int32_t fallbackMainSlot = video_policy::kMainSlotA;

    {
        std::lock_guard<std::mutex> lock(slotMutex_);

        for (int i = 0; i < kTotalSurfaceSlots; ++i) {
            if (slotUpdatedBySw[i]) {
                slotUsesSw2d_[i] = true;
                slotHasFrame_[i] = true;
                stMatrices_[i] = swMatrices[i];
                continue;
            }
            if (slotRetainedBySw[i] && slotUsesSw2d_[i]) {
                // Keep retaining the last uploaded SW 2D frame (zero black frame while paused/scrubbing).
                continue;
            }

            ASurfaceTexture* st = surfaceTextures_[i];
            if (st == nullptr || oesTexIds_[i] == 0u) continue;

            const bool wasDirty = slotDirty_[i].exchange(false, std::memory_order_acq_rel);
            if (wasDirty || !slotHasFrame_[i]) {
                if (ASurfaceTexture_updateTexImage(st) == 0) {
                    ASurfaceTexture_getTransformMatrix(st, stMatrices_[i].data());
                    const int64_t tsNs = ASurfaceTexture_getTimestamp(st);
                    if (wasDirty || tsNs != 0) {
                        slotHasFrame_[i] = true;
                        slotUsesSw2d_[i] = false;
                        if ((i == video_policy::kMainSlotA || i == video_policy::kMainSlotB) &&
                            !firstMainFrameLatched_.exchange(true, std::memory_order_acq_rel)) {
                            __android_log_print(
                                ANDROID_LOG_INFO,
                                kDiagTag,
                                "First Main OES frame latched on GL thread (slot=%d timelineUs=%lld tsNs=%lld)",
                                i, static_cast<long long>(timelineUs), static_cast<long long>(tsNs)
                            );
                        }
                    }
                }
            }
        }

        // Zero-black-frame Main slot selection (ping-pong Slot 0 <-> Slot 5):
        displayMainSlot = (desiredMainSlot == video_policy::kMainSlotB)
            ? video_policy::kMainSlotB
            : video_policy::kMainSlotA;
        if (slotHasFrame_[displayMainSlot]) {
            lastReadyMainSlot_ = displayMainSlot;
        } else if (slotHasFrame_[lastReadyMainSlot_]) {
            displayMainSlot = lastReadyMainSlot_;
        }
        fallbackMainSlot = lastReadyMainSlot_;

        snapOesTex = oesTexIds_;
        snapSwTex = swTexIds_;
        snapMatrices = stMatrices_;
        snapHasFrame = slotHasFrame_;
        snapUsesSw2d = slotUsesSw2d_;
    }

    // 4) Execute unified Phase 3A Multi-Pass GLES 3.0 Render Graph with slotMutex_ RELEASED.
    const auto snapshot = timelineGraph.currentSnapshot();
    if (snapshot != nullptr && !snapshot->mainClips.empty()) {
        NativeFrameInputs frameInputs;
        for (int i = 0; i < kTotalSurfaceSlots; ++i) {
            frameInputs.slots[i].oesTexId = snapOesTex[i];
            frameInputs.slots[i].swTexId = snapSwTex[i];
            frameInputs.slots[i].stMatrix = snapMatrices[i];
            frameInputs.slots[i].hasFrame = snapHasFrame[i];
            frameInputs.slots[i].is2D = snapUsesSw2d[i];
            if (snapHasFrame[i]) readyMask |= (1u << i);
            if (snapUsesSw2d[i]) sw2dMask |= (1u << i);
        }
        frameInputs.fallbackMainSlot = fallbackMainSlot;
        frameInputs.imageCache = &imageCache;
        frameInputs.overlayCache = &overlayCache;
        frameInputs.reducedBlurTaps = perfGovernor.reducedBlurTaps();
        frameInputs.previewShortSideCapOverridePx = perfGovernor.activePreviewCapPx();
        frameInputs.slotIndexForItemId = [&decoderPool](int32_t itemId) {
            return decoderPool.slotIndexForLayer(itemId);
        };
        bool mainFrameRendered = false;
        frameInputs.outMainFrameRendered = &mainFrameRendered;

        compositor.renderFrame(
            *snapshot,
            timelineUs,
            0u,
            compositor.viewWidth(),
            compositor.viewHeight(),
            frameInputs
        );

        if (mainFrameRendered &&
            !firstMainFrameLatched_.exchange(true, std::memory_order_acq_rel)) {
            __android_log_print(
                ANDROID_LOG_INFO,
                kDiagTag,
                "First Main multi-pass frame rendered (timelineUs=%lld)",
                static_cast<long long>(timelineUs)
            );
        }
    } else {
        // Legacy fallback before first TimelineSnapshot arrives.
        const std::array<int32_t, kMaxSlots> slotMap{{displayMainSlot, 1, 2, 3, 4}};
        std::array<GLuint, kMaxSlots> compOesTex{};
        std::array<GLuint, kMaxSlots> compSwTex{};
        std::array<std::array<float, 16>, kMaxSlots> compStMatrices{};

        for (int compIdx = 0; compIdx < kMaxSlots; ++compIdx) {
            const int32_t srcSlot = slotMap[compIdx];
            compOesTex[compIdx] = snapOesTex[srcSlot];
            compSwTex[compIdx] = snapSwTex[srcSlot];
            compStMatrices[compIdx] = snapMatrices[srcSlot];
            if (snapHasFrame[srcSlot]) {
                readyMask |= (1u << compIdx);
            }
            if (snapUsesSw2d[srcSlot]) {
                sw2dMask |= (1u << compIdx);
            }
        }

        compositor.onDrawFrame(compOesTex, compSwTex, compStMatrices, readyMask, sw2dMask);
    }

    const int64_t drawn = framesDrawn_.fetch_add(1, std::memory_order_relaxed) + 1;

    if (masterClock.isPlaying()) {
        const int64_t nowMs = NativeMasterClock::monotonicNowNs() / 1000000LL;
        if (lastHeartbeatMonoMs_ == 0 || (nowMs - lastHeartbeatMonoMs_) >= kHeartbeatIntervalMs) {
            lastHeartbeatMonoMs_ = nowMs;
            const std::string poolDiag = decoderPool.formatHeartbeatSummary();
            __android_log_print(
                ANDROID_LOG_INFO,
                kDiagTag,
                "Heartbeat: clockUs=%lld framesDrawn=%lld readyMask=0x%x sw2dMask=0x%x %s",
                static_cast<long long>(timelineUs),
                static_cast<long long>(drawn),
                readyMask,
                sw2dMask,
                poolDiag.c_str()
            );
        }
    }
}

void NativeSurfaceSlotManager::releaseGl() {
    std::lock_guard<std::mutex> lock(slotMutex_);
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        if (surfaceTextures_[i] != nullptr) {
            ASurfaceTexture_release(surfaceTextures_[i]);
            surfaceTextures_[i] = nullptr;
        }
        setIdentityMatrix(stMatrices_[i]);
        slotHasFrame_[i] = false;
        slotUsesSw2d_[i] = false;
        swTexWidths_[i] = 0;
        swTexHeights_[i] = 0;
        swFrameGens_[i] = 0;
        slotDirty_[i].store(false, std::memory_order_release);
    }
    firstMainFrameLatched_.store(false, std::memory_order_release);
    bool anyOes = false;
    bool anySw = false;
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        if (oesTexIds_[i] != 0u) anyOes = true;
        if (swTexIds_[i] != 0u) anySw = true;
    }
    if (anyOes) {
        glDeleteTextures(kTotalSurfaceSlots, oesTexIds_.data());
        oesTexIds_.fill(0u);
    }
    if (anySw) {
        glDeleteTextures(kTotalSurfaceSlots, swTexIds_.data());
        swTexIds_.fill(0u);
    }
}

void NativeSurfaceSlotManager::releaseAll() {
    std::lock_guard<std::mutex> lock(slotMutex_);
    for (int i = 0; i < kTotalSurfaceSlots; ++i) {
        if (surfaceTextures_[i] != nullptr) {
            ASurfaceTexture_release(surfaceTextures_[i]);
            surfaceTextures_[i] = nullptr;
        }
        setIdentityMatrix(stMatrices_[i]);
        slotHasFrame_[i] = false;
        slotUsesSw2d_[i] = false;
        swTexWidths_[i] = 0;
        swTexHeights_[i] = 0;
        swFrameGens_[i] = 0;
        slotDirty_[i].store(false, std::memory_order_release);
    }
    firstMainFrameLatched_.store(false, std::memory_order_release);
    oesTexIds_.fill(0u);
    swTexIds_.fill(0u);
}

} // namespace flowcut
