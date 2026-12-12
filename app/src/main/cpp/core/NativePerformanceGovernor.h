#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>

#include "codec/NativeDeviceQuirkRegistry.h"

namespace flowcut {

enum class NativePerformanceTier : int32_t {
    LOW = 0,
    MID = 1,
    HIGH = 2,
};

struct NativePerformanceProfile {
    NativePerformanceTier tier = NativePerformanceTier::MID;
    int32_t initialPreviewShortSideCapPx = 720;
    int32_t minPreviewShortSideCapPx = 480;
    float targetPreviewFps = 60.0f;
    float minAdaptivePreviewFps = 30.0f;
    bool reducedBlurTaps = false;
    int32_t maxBlurTaps = 13;
    int64_t overlayCacheBudgetBytes = 128LL * 1024LL * 1024LL;
    int32_t maxOverlayBitmapDimPx = 1536;
    int32_t maxConcurrentHwDecoders = 2;
    int32_t maxHwPipSlots = 2;
    bool preferSoftwarePipDecode = false;
};

struct NativeGovernorSnapshot {
    NativePerformanceTier tier = NativePerformanceTier::MID;
    int32_t initialPreviewCapPx = 720;
    int32_t activePreviewCapPx = 720;
    float targetPreviewFps = 60.0f;
    float activePreviewFps = 60.0f;
    bool reducedBlurTaps = false;
    int32_t maxBlurTaps = 13;
    int32_t maxHwPipSlots = 2;
    int64_t overlayCacheBudgetBytes = 128LL * 1024LL * 1024LL;
    int32_t maxOverlayBitmapDimPx = 1536;
    float emaFrameTimeMs = 0.0f;
    int32_t stepDownCount = 0;
};

/**
 * Universal Cross-Device Performance Governor.
 *
 * Classifies Android hardware deterministically into LOW / MID / HIGH tiers and
 * dynamically monitors interactive preview frame-time EMA.
 *
 * CRITICAL INVARIANT:
 *   Preview resolution cap, FPS pacing, and reduced blur taps apply STRICTLY to interactive
 *   preview (`isExport == false`). Offline export (`targetFbo != 0`) ALWAYS renders at full
 *   requested output resolution and full 13-tap Gaussian blur quality.
 */
class NativePerformanceGovernor {
public:
    static constexpr int32_t kSlowFrameStreakThreshold = 20;
    static constexpr float kSlowFrameBudgetMultiplier = 1.4f;
    static constexpr int32_t kPreviewFloorShortSidePx = 480;
    static constexpr int32_t kLowTierMaxBlurTaps = 5;
    static constexpr int32_t kFullQualityBlurTaps = 13;
    static constexpr int64_t kVsyncJitterToleranceNs = 1500000LL; // 1.5 ms

    NativePerformanceGovernor();

    /** Re-evaluates static profile from current NativeDeviceQuirkRegistry identity & quirks. */
    void refreshFromDeviceQuirks();

    /** Pure deterministic classifier usable from unit tests & diagnostics. */
    static NativePerformanceProfile evaluateProfile(
        const NativeDeviceIdentity& identity,
        const NativeDeviceQuirks& quirks
    );

    /** Returns true if [glRenderer] matches a known entry-level / low-fill-rate mobile GPU. */
    static bool isLowTierGpuRenderer(const std::string& glRenderer);

    /** Startup target preview FPS for [tier] (LOW: 30, MID: 60 adaptive down to 30, HIGH: 60). */
    static float targetPreviewFps(NativePerformanceTier tier) noexcept;

    /** Minimum adaptive preview FPS for [tier] (LOW: 30, MID: 30, HIGH: 60). */
    static float minAdaptivePreviewFps(NativePerformanceTier tier) noexcept;

    /** Target preview frame interval in nanoseconds for [fps]. */
    static int64_t previewFrameIntervalNs(float fps) noexcept;

    /** Target preview frame budget in milliseconds for [fps]. */
    static float previewFrameBudgetMs(float fps) noexcept;

    /** Maximum Gaussian blur taps for preview (LOW / reducedBlur: <= 5; MID / HIGH: 13). */
    static int32_t maxBlurTaps(NativePerformanceTier tier, bool reducedBlur) noexcept;

    /** Maximum HW PiP slots for [tier] (LOW: 1 + SW fallback, MID: 2, HIGH: 3). */
    static int32_t maxHwPipSlots(NativePerformanceTier tier) noexcept;

    /**
     * Vsync cadence gate for tier-locked preview pacing (e.g. locks LOW tier to 30 FPS
     * cleanly on 60 Hz, 90 Hz, and 120 Hz Android displays without waiting for jank).
     */
    static bool shouldDrawOnVsync(
        int64_t vsyncTimeNs,
        int64_t lastRenderedVsyncNs,
        float targetFps
    ) noexcept;

    /** Returns the next stepped-down preview short-side resolution notch (floor 480p). */
    static int32_t nextLowerPreviewCapPx(int32_t currentCapPx) noexcept;

    /** Returns human-readable tier name ("LOW", "MID", "HIGH"). */
    static const char* tierName(NativePerformanceTier tier) noexcept;

    /** Tier-bounded SW Main preview short-side target (clamped to active preview cap). */
    static int32_t swMainMaxShortSidePx(
        NativePerformanceTier tier,
        int32_t activePreviewCapPx
    ) noexcept;

    /** Tier-bounded SW PiP preview short-side target (LOW: 360p, MID/HIGH: 540p). */
    static int32_t swPipMaxShortSidePx(NativePerformanceTier tier) noexcept;

    /** Tier-bounded SW FFmpeg thread count (LOW: 2/1, MID/HIGH: clamp(cores,2,4)/2). */
    static int32_t swThreadCount(
        NativePerformanceTier tier,
        bool isMain,
        int32_t hwCores
    ) noexcept;

    /** Tier-bounded GPU FBO pool entry cap (LOW: 10, MID: 14, HIGH: 18). */
    static size_t fboPoolMaxEntries(NativePerformanceTier tier) noexcept;

    /** Tier-bounded GPU still/freeze image texture cap (LOW: 8, MID: 12, HIGH: 16). */
    static size_t imageCacheMaxTextures(NativePerformanceTier tier) noexcept;

    /** Tier-bounded offline export overlay texture cache VRAM budget (64/128/256 MB). */
    static int64_t exportOverlayCacheBudgetBytes(
        NativePerformanceTier tier,
        bool lowMemoryMode
    ) noexcept;

    /**
     * Resolves internal render buffer dimensions for a surface of [surfaceW x surfaceH].
     * When [isExport] is true, ALWAYS returns the unscaled full requested dimensions.
     */
    void resolveRenderDimensions(
        int32_t surfaceW,
        int32_t surfaceH,
        bool isExport,
        int32_t& outW,
        int32_t& outH
    ) const noexcept;

    /**
     * Feeds a completed interactive preview frame render duration into the EMA governor.
     * Returns true if a preview resolution or FPS step-down occurred on this frame.
     */
    bool recordPreviewFrameTimeMs(float frameTimeMs, float vsyncBudgetMs = 16.67f);

    /** Resets transient slow-frame streak (e.g. when pausing/scrubbing starts). */
    void resetSlowFrameStreak() noexcept;

    [[nodiscard]] NativeGovernorSnapshot snapshot() const;
    [[nodiscard]] NativePerformanceTier currentTier() const noexcept {
        return static_cast<NativePerformanceTier>(tier_.load(std::memory_order_acquire));
    }
    [[nodiscard]] int32_t activePreviewCapPx() const noexcept {
        return activePreviewCapPx_.load(std::memory_order_acquire);
    }
    [[nodiscard]] float activePreviewFps() const noexcept {
        return activePreviewFps_.load(std::memory_order_acquire);
    }
    [[nodiscard]] int64_t activePreviewFrameIntervalNs() const noexcept {
        return previewFrameIntervalNs(activePreviewFps());
    }
    [[nodiscard]] float activePreviewFrameBudgetMs() const noexcept {
        return previewFrameBudgetMs(activePreviewFps());
    }
    [[nodiscard]] bool reducedBlurTaps() const noexcept {
        return reducedBlurTaps_.load(std::memory_order_acquire);
    }
    [[nodiscard]] int32_t activeMaxBlurTaps() const noexcept {
        return maxBlurTaps(currentTier(), reducedBlurTaps());
    }
    [[nodiscard]] int32_t activeMaxHwPipSlots() const noexcept {
        return maxHwPipSlots(currentTier());
    }
    [[nodiscard]] int64_t overlayCacheBudgetBytes() const noexcept {
        return overlayCacheBudgetBytes_.load(std::memory_order_acquire);
    }
    [[nodiscard]] int32_t maxOverlayBitmapDimPx() const noexcept {
        return maxOverlayBitmapDimPx_.load(std::memory_order_acquire);
    }
    [[nodiscard]] int32_t swMainMaxShortSidePx() const noexcept {
        return swMainMaxShortSidePx(currentTier(), activePreviewCapPx());
    }
    [[nodiscard]] int32_t swPipMaxShortSidePx() const noexcept {
        return swPipMaxShortSidePx(currentTier());
    }
    [[nodiscard]] size_t fboPoolMaxEntries() const noexcept {
        return fboPoolMaxEntries(currentTier());
    }
    [[nodiscard]] size_t imageCacheMaxTextures() const noexcept {
        return imageCacheMaxTextures(currentTier());
    }

    std::string formatSummary() const;

private:
    mutable std::mutex mutex_;
    NativePerformanceProfile profile_;
    std::atomic<int32_t> tier_{static_cast<int32_t>(NativePerformanceTier::MID)};
    std::atomic<int32_t> activePreviewCapPx_{720};
    std::atomic<float> activePreviewFps_{60.0f};
    std::atomic<bool> reducedBlurTaps_{false};
    std::atomic<int64_t> overlayCacheBudgetBytes_{128LL * 1024LL * 1024LL};
    std::atomic<int32_t> maxOverlayBitmapDimPx_{1536};
    float emaFrameTimeMs_ = 0.0f;
    int32_t consecutiveSlowFrames_ = 0;
    int32_t stepDownCount_ = 0;
};

} // namespace flowcut
