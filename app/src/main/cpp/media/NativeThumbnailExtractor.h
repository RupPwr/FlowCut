#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

namespace flowcut {

/**
 * Pixel buffer descriptor for a locked Android `Bitmap` (`ANDROID_BITMAP_FORMAT_RGBA_8888`
 * or `ANDROID_BITMAP_FORMAT_RGB_565`).
 */
struct NativeThumbnailBitmapTarget {
    void* pixels = nullptr;
    int32_t width = 0;
    int32_t height = 0;
    int32_t strideBytes = 0;
    int32_t androidBitmapFormat = 0; // 1 = RGBA_8888, 4 = RGB_565
};

/**
 * Callback supplied by JNI bridge to lock target bitmap [index], invoke [writePixels] with the
 * locked buffer descriptor, and immediately unlock in RAII fashion (never holding multiple locks).
 */
using NativeBitmapWriteCallback = std::function<bool(
    size_t index,
    const std::function<bool(const NativeThumbnailBitmapTarget&)>& writePixels
)>;

/**
 * Fast, OEM-consistent C++20 FFmpeg thumbnail & frame extractor writing directly into downscaled
 * Android `Bitmap`s via `-ljnigraphics`.
 *
 * - Enforces bounded concurrent extractor instances (`kMaxConcurrentExtractors = 3`) so scrolling
 *   long 4K timelines never spikes decoder RAM on 2-3 GB devices.
 * - Scales directly via `libswscale` before applying container rotation (`0/90/180/270`) and
 *   10-bit/HDR PQ/HLG LUT tone-mapping, keeping per-frame scratch memory < 1 MB even on 4K sources.
 * - Provides BOTH single-frame (`extractFrame*`) and single-demuxer batch strip (`extractStrip*`)
 *   APIs with lock-free cancellation tokens.
 */
class NativeThumbnailExtractor {
public:
    static constexpr int32_t kMaxConcurrentExtractors = 3;
    static constexpr int32_t kMaxStripEdgePx = 384;
    static constexpr int32_t kMaxSingleEdgePx = 1080;

    static bool extractFrameFromPath(
        const std::string& path,
        int64_t timeUs,
        bool fastKeyframe,
        const NativeThumbnailBitmapTarget& target
    );

    static bool extractFrameFromFd(
        int fd,
        int64_t length,
        int64_t timeUs,
        bool fastKeyframe,
        const NativeThumbnailBitmapTarget& target
    );

    /**
     * Opens the FFmpeg demuxer & video decoder ONCE for [path] and extracts frames for every
     * timestamp in [timestampsUs], writing each frame through [writeAtIndex].
     * Returns the number of successfully extracted frames.
     */
    static int32_t extractStripFromPath(
        const std::string& path,
        const std::vector<int64_t>& timestampsUs,
        bool fastKeyframe,
        int64_t cancelToken,
        const NativeBitmapWriteCallback& writeAtIndex
    );

    /**
     * Opens the FFmpeg demuxer & video decoder ONCE for [fd] (safely `::dup()`d internally)
     * and extracts frames for every timestamp in [timestampsUs].
     */
    static int32_t extractStripFromFd(
        int fd,
        int64_t length,
        const std::vector<int64_t>& timestampsUs,
        bool fastKeyframe,
        int64_t cancelToken,
        const NativeBitmapWriteCallback& writeAtIndex
    );

    /** Signals cancellation for an in-flight batch strip call identified by [cancelToken]. */
    static void cancelStrip(int64_t cancelToken);

private:
    static std::shared_ptr<std::atomic<bool>> acquireCancelFlag(int64_t cancelToken);
    static void releaseCancelFlag(int64_t cancelToken);
};

} // namespace flowcut
