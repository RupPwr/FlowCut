#pragma once

#include <GLES3/gl3.h>

#include <cstddef>
#include <cstdint>
#include <vector>

namespace flowcut {

/**
 * Pooled RGBA8 offscreen render target leased for a single render pass on `NativeRenderThread`.
 */
struct NativeFboTarget {
    GLuint fbo = 0;
    GLuint tex = 0;
    int32_t width = 0;
    int32_t height = 0;
    int32_t poolIndex = -1;

    [[nodiscard]] bool valid() const noexcept {
        return fbo != 0u && tex != 0u && width > 0 && height > 0;
    }
};

/**
 * Reusable GPU FBO/Texture pool keyed by `(width, height)` for zero-allocation multi-pass
 * rendering (Main A/B clip FBOs, Dual-Kawase/Gaussian blur pyramid, ping-pong effect/filter FBOs).
 *
 * Threading: Strictly owned and invoked on `NativeRenderThread` (GL context current).
 */
class NativeFboPool {
public:
    static constexpr size_t kMaxPoolEntries = 18;
    static constexpr uint64_t kUnusedTrimFrames = 120;

    NativeFboPool() = default;
    ~NativeFboPool();

    NativeFboPool(const NativeFboPool&) = delete;
    NativeFboPool& operator=(const NativeFboPool&) = delete;

    /** Marks the start of a new rendered frame (increments monotonic frame counter). */
    void beginFrame() noexcept;

    /**
     * Acquires an unused `RGBA8` `GL_TEXTURE_2D` + `GL_FRAMEBUFFER` matching `(width, height)`.
     * Reuses an existing pooled entry with zero GL allocations whenever available.
     */
    NativeFboTarget acquire(int32_t width, int32_t height);

    /** Returns a leased FBO target back to the pool for reuse in subsequent passes or frames. */
    void release(NativeFboTarget& target) noexcept;

    /** Releases any forgotten leases and trims long-unused mismatched-size FBOs to bound VRAM. */
    void endFrame();

    /** Sets tier-scaled max pooled FBO count (LOW: 10, MID: 14, HIGH: 18). Must run on GL thread. */
    void setMaxPoolEntries(size_t maxEntries);

    /** Evicts idle pooled FBOs under memory pressure (0=SOFT, 1=AGGRESSIVE, 2=EMERGENCY). GL thread only. */
    void trimIdle(int32_t level);

    /** Deletes all pooled GL framebuffers and textures (must run with GL context current). */
    void releaseAll();

    [[nodiscard]] size_t maxPoolEntries() const noexcept { return maxPoolEntries_; }
    [[nodiscard]] size_t totalCreated() const noexcept { return totalCreated_; }
    [[nodiscard]] size_t totalReused() const noexcept { return totalReused_; }
    [[nodiscard]] size_t pooledCount() const noexcept { return entries_.size(); }
    [[nodiscard]] size_t activeLeaseCount() const noexcept;

private:
    struct Entry {
        GLuint fbo = 0;
        GLuint tex = 0;
        int32_t width = 0;
        int32_t height = 0;
        bool inUse = false;
        uint64_t lastUsedFrame = 0;
    };

    bool createEntry(int32_t width, int32_t height, Entry& outEntry);
    void destroyEntry(Entry& entry) noexcept;
    void evictOldestFreeEntry();

    std::vector<Entry> entries_;
    size_t maxPoolEntries_ = kMaxPoolEntries;
    uint64_t frameCounter_ = 0;
    size_t totalCreated_ = 0;
    size_t totalReused_ = 0;
};

} // namespace flowcut
