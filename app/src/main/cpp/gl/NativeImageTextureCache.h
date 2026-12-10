#pragma once

#include <GLES3/gl3.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "core/NativeSharedFd.h"

namespace flowcut {

struct NativeCachedImageTexture {
    GLuint texId = 0;
    int32_t width = 0;
    int32_t height = 0;
    bool valid() const noexcept { return texId != 0u && width > 0 && height > 0; }
};

/**
 * Asynchronous off-GL-thread decoder and LRU-bounded `GL_TEXTURE_2D` cache for:
 *  - Main-track static photo clips (JPEG/PNG/WebP/BMP/GIF)
 *  - `.fcolor` solid/gradient descriptors (`FCOLOR_V1`)
 *  - Freeze-frame video segments (`isFreeze == true`, exact single frame at `freezeSourceUs`)
 *
 * Consumes ZERO hardware `AMediaCodec` decoder slots, caps decoded resolution per
 * `NativeDeviceQuirkRegistry` RAM/SoC tier and `GL_MAX_TEXTURE_SIZE`, uploads once on
 * `NativeRenderThread`, and automatically evicts unused keys when clips are removed.
 */
class NativeImageTextureCache {
public:
    static constexpr size_t kMaxCachedGlTextures = 16;

    NativeImageTextureCache();
    ~NativeImageTextureCache();

    NativeImageTextureCache(const NativeImageTextureCache&) = delete;
    NativeImageTextureCache& operator=(const NativeImageTextureCache&) = delete;

    void setTextureReadyCallback(std::function<void()> callback);

    /**
     * Registers an already-opened read-only FD (duplicated internally via `::dup`) for a still or
     * freeze-frame item (supports `content://` URIs that cannot be opened via filesystem paths).
     */
    void registerFdSource(const std::string& cacheKey, int fd, int64_t length);

    /**
     * Resolves a ready `GL_TEXTURE_2D` strictly on `NativeRenderThread`.
     * If not yet cached, queues an asynchronous decode on the background worker thread and returns
     * `{0, 0, 0}` without blocking the render thread.
     */
    NativeCachedImageTexture resolveOrRequestOnGlThread(
        const std::string& cacheKey,
        const std::string& mediaUri,
        bool isStill,
        bool isFreeze,
        int64_t freezeSourceUs,
        int32_t rotationHintDeg
    );

    /**
     * Evicts GL textures and registered FDs whose keys are no longer present in [activeKeys].
     * Must be called strictly on `NativeRenderThread` (with GL context current).
     */
    void evictUnusedOnGlThread(const std::unordered_set<std::string>& activeKeys);

    /** Sets tier-scaled max cached GL textures (LOW: 8, MID: 12, HIGH: 16). Safe from any thread. */
    void setMaxCachedTextures(size_t maxEntries) noexcept;

    /** Evicts cached GL textures under OS memory pressure (0=SOFT, 1=AGGRESSIVE, 2=EMERGENCY). GL thread only. */
    void trimMemoryOnGlThread(int32_t level);

    /** Releases all GL textures (must be called strictly on `NativeRenderThread`). */
    void releaseGl();

    /** Stops worker thread and frees CPU buffers & dup'd FDs (safe from any thread after releaseGl). */
    void shutdown();

    [[nodiscard]] size_t maxCachedTextures() const noexcept {
        return maxCachedTextures_.load(std::memory_order_acquire);
    }
    [[nodiscard]] size_t cachedTextureCount() const noexcept { return glEntries_.size(); }

    /** Builds a deterministic cache key for a still image or freeze-frame video item. */
    static std::string makeCacheKey(
        const std::string& mediaUri,
        bool isStill,
        bool isFreeze,
        int64_t freezeSourceUs
    );

private:
    struct DecodeRequest {
        std::string cacheKey;
        std::string mediaUri;
        bool isStill = false;
        bool isFreeze = false;
        int64_t freezeSourceUs = 0;
        int32_t rotationHintDeg = 0;
        int32_t maxDimPx = 1280;
    };

    struct DecodedRgba {
        std::string cacheKey;
        int32_t width = 0;
        int32_t height = 0;
        std::vector<uint8_t> rgba; // bottom-up GL row order (row 0 = bottom, row H-1 = top)
        bool success = false;
    };

    struct GlEntry {
        GLuint texId = 0;
        int32_t width = 0;
        int32_t height = 0;
        uint64_t lastUsedTick = 0;
    };

    struct FdSource {
        std::shared_ptr<NativeSharedFd> sharedFd;
        int64_t length = -1;
    };

    void ensureWorkerStarted();
    void workerLoop();
    DecodedRgba decodeItemOffThread(const DecodeRequest& req);
    bool decodeFcolorFile(const std::string& path, int32_t maxDimPx, DecodedRgba& out);
    bool decodeViaFfmpeg(const DecodeRequest& req, int dupFd, int64_t fdLength, DecodedRgba& out);
    void drainPendingUploadsOnGlThread();
    void enforceLruCapOnGlThread(size_t targetCap);

    std::mutex mutex_;
    std::condition_variable cv_;
    std::deque<DecodeRequest> requestQueue_;
    std::unordered_set<std::string> inFlightKeys_;
    std::unordered_set<std::string> failedKeys_;
    std::deque<DecodedRgba> readyUploads_;
    NativeSharedFdPool sharedFdPool_;
    std::unordered_map<std::string, FdSource> fdSources_;
    std::function<void()> onReadyCallback_;
    std::atomic<size_t> maxCachedTextures_{kMaxCachedGlTextures};

    bool workerStarted_ = false;
    bool stopRequested_ = false;
    std::thread workerThread_;

    // GL-thread-only state
    std::unordered_map<std::string, GlEntry> glEntries_;
    uint64_t lruTick_ = 0;
    int32_t glMaxTextureSize_ = 0;
};

} // namespace flowcut
