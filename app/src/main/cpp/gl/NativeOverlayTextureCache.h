#pragma once

#include <GLES3/gl3.h>

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace flowcut {

struct NativeOverlayTextureHandle {
    GLuint textureId = 0;
    int32_t width = 0;
    int32_t height = 0;
    int64_t contentHash = 0;
    bool premultipliedAlpha = true;
};

/**
 * Zero-GC Overlay GPU Texture Cache for Text, Captions, Stickers, and Static Image PiPs.
 *
 * Threading model:
 *  - `stageRgbaUpload(...)` and `requestEvictUnused(...)` are called from JNI/Kotlin worker threads
 *    (only when an overlay's `(overlayId, contentHash)` is newly created or edited — NEVER per frame).
 *  - `drainPendingOnGlThread()` and `resolveTextureOnGlThread(...)` run strictly on `NativeRenderThread`
 *    with the EGL/GLES 3.0 context current, uploading staged RGBA buffers into LRU-bounded `GL_TEXTURE_2D`
 *    entries and honoring `maxBudgetBytes_` from `NativePerformanceGovernor`.
 */
class NativeOverlayTextureCache {
public:
    NativeOverlayTextureCache() = default;
    ~NativeOverlayTextureCache() = default;

    NativeOverlayTextureCache(const NativeOverlayTextureCache&) = delete;
    NativeOverlayTextureCache& operator=(const NativeOverlayTextureCache&) = delete;

    /** Sets the LRU GPU VRAM byte budget (e.g., 64MB LOW, 128MB MID, 256MB HIGH). */
    void setMaxByteBudget(int64_t maxBytes) noexcept;

    /**
     * Stages a locked AndroidBitmap RGBA_8888 pixel buffer for GL upload.
     * Supports arbitrary row stride (`strideBytes >= width * 4`).
     * Deduplicates immediately if `(overlayId, contentHash)` is already resident or staged.
     */
    bool stageRgbaUpload(
        const std::string& overlayId,
        int64_t contentHash,
        const uint8_t* rgbaPixels,
        int32_t width,
        int32_t height,
        int32_t strideBytes,
        bool premultipliedAlpha = true
    );

    /** Queues eviction of any cached overlay texture whose ID is not in [activeOverlayIds]. */
    void requestEvictUnused(const std::vector<std::string>& activeOverlayIds);

    /** GL-thread: drains pending uploads and evictions, enforcing LRU byte budget. */
    bool drainPendingOnGlThread();

    /** GL-thread: O(1) zero-allocation lookup for an overlay's resident GL_TEXTURE_2D. */
    bool resolveTextureOnGlThread(
        const std::string& overlayId,
        int64_t expectedContentHash,
        NativeOverlayTextureHandle& outHandle
    );

    /** GL-thread: evicts LRU overlay textures under OS memory pressure (0=SOFT, 1=AGGRESSIVE, 2=EMERGENCY). */
    void trimMemoryOnGlThread(int32_t level);

    /** GL-thread: deletes all resident GL textures and clears staged state. */
    void releaseGl();

    [[nodiscard]] int64_t totalResidentBytes() const noexcept { return totalResidentBytes_; }
    [[nodiscard]] size_t residentCount() const noexcept { return glEntries_.size(); }

private:
    struct StagedUpload {
        std::string overlayId;
        int64_t contentHash = 0;
        int32_t width = 0;
        int32_t height = 0;
        bool premultipliedAlpha = true;
        std::vector<uint8_t> packedRgba;
    };

    struct GlEntry {
        GLuint textureId = 0;
        int32_t width = 0;
        int32_t height = 0;
        int64_t contentHash = 0;
        bool premultipliedAlpha = true;
        int64_t byteSize = 0;
        uint64_t lastUsedTick = 0;
    };

    void evictToBudgetLockedOnGlThread(const std::string& protectedId);

    mutable std::mutex stagingMutex_;
    std::unordered_map<std::string, StagedUpload> pendingUploads_;
    std::unordered_map<std::string, int64_t> knownHashes_;
    bool hasPendingEvictList_ = false;
    std::unordered_set<std::string> pendingKeepIds_;
    int64_t maxBudgetBytes_ = 128LL * 1024LL * 1024LL;

    // Strictly owned by NativeRenderThread (GL thread only)
    std::unordered_map<std::string, GlEntry> glEntries_;
    int64_t totalResidentBytes_ = 0;
    uint64_t useTick_ = 0;
};

} // namespace flowcut
