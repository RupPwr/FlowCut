#include "core/NativePerformanceGovernor.h"

#include <android/log.h>

#include <algorithm>
#include <cctype>
#include <cmath>
#include <regex>
#include <sstream>

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutPerfGov";

std::string toLowerAscii(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        out.push_back(static_cast<char>(std::tolower(c)));
    }
    return out;
}

int32_t alignEven(int32_t v) noexcept {
    const int32_t clamped = std::max<int32_t>(2, v);
    return (clamped & ~1);
}

} // namespace

NativePerformanceGovernor::NativePerformanceGovernor() {
    refreshFromDeviceQuirks();
}

void NativePerformanceGovernor::refreshFromDeviceQuirks() {
    const auto& reg = NativeDeviceQuirkRegistry::instance();
    const NativePerformanceProfile next = evaluateProfile(reg.currentIdentity(), reg.currentQuirks());
    std::lock_guard<std::mutex> lock(mutex_);
    profile_ = next;
    tier_.store(static_cast<int32_t>(next.tier), std::memory_order_release);
    // Never raise activePreviewCapPx above the newly evaluated static cap (keep any runtime step-downs).
    const int32_t prevCap = activePreviewCapPx_.load(std::memory_order_relaxed);
    const int32_t targetCap = (stepDownCount_ > 0)
        ? std::min<int32_t>(prevCap, next.initialPreviewShortSideCapPx)
        : next.initialPreviewShortSideCapPx;
    activePreviewCapPx_.store(
        std::max<int32_t>(kPreviewFloorShortSidePx, targetCap),
        std::memory_order_release
    );
    reducedBlurTaps_.store(next.reducedBlurTaps, std::memory_order_release);
    overlayCacheBudgetBytes_.store(next.overlayCacheBudgetBytes, std::memory_order_release);
    maxOverlayBitmapDimPx_.store(next.maxOverlayBitmapDimPx, std::memory_order_release);
}

NativePerformanceProfile NativePerformanceGovernor::evaluateProfile(
    const NativeDeviceIdentity& identity,
    const NativeDeviceQuirks& quirks
) {
    NativePerformanceProfile p;
    p.maxConcurrentHwDecoders = quirks.maxConcurrentHwDecoders;
    p.preferSoftwarePipDecode = quirks.preferSoftwarePipDecode;

    const std::string tokens = toLowerAscii(
        identity.hardware + " " + identity.boardPlatform + " " + identity.socModel
    );
    const std::string gl = toLowerAscii(identity.glRenderer);

    static const std::regex kLowTierSocOrGpuRx(
        R"((unisoc|sprd|spreadtrum|ums\d{3,4}|sc98\d{2}|sp98\d{2}|tiger\s*t[67]\d{2}|mali-g31|mali-g52|mali-t8\d{2}|powervr|adreno.*(50\d|51\d|53\d|610)))"
    );
    static const std::regex kMidTierSocOrGpuRx(
        R"((mt68\d{2}|mt67\d{2}|dimensity|helio|mali-g57|mali-g68|adreno.*(61[89]|62\d|63\d|64\d|650)|exynos\s*(850|961\d|1280|1330|1380)))"
    );
    static const std::regex kFlagshipSocOrGpuRx(
        R"((sm8\d{3}|kalama|pineapple|sun|taro|lahaina|kona|snapdragon\s*8|adreno.*(7[2345]\d|8\d{2})|immortalis|mali-g715|mali-g720|xclipse|exynos\s*(2100|2200|2400)|dimensity\s*9\d{3}|mt69\d{2}))"
    );

    const bool lowRam = (identity.totalRamMb > 0 && identity.totalRamMb <= 3328);
    const bool midRam = (identity.totalRamMb > 3328 && identity.totalRamMb <= 6656);
    const bool highRam = (identity.totalRamMb > 6656);
    const bool is32Bit = !identity.is64Bit;
    const bool isLowSocGpu =
        std::regex_search(tokens, kLowTierSocOrGpuRx) ||
        std::regex_search(gl, kLowTierSocOrGpuRx);
    const bool isMidSocGpu =
        std::regex_search(tokens, kMidTierSocOrGpuRx) ||
        std::regex_search(gl, kMidTierSocOrGpuRx);
    const bool isFlagshipSocGpu =
        std::regex_search(tokens, kFlagshipSocOrGpuRx) ||
        std::regex_search(gl, kFlagshipSocOrGpuRx);

    if (lowRam || is32Bit || quirks.maxConcurrentHwDecoders <= 1 || isLowSocGpu) {
        p.tier = NativePerformanceTier::LOW;
        p.initialPreviewShortSideCapPx = 540;
        p.minPreviewShortSideCapPx = kPreviewFloorShortSidePx;
        p.reducedBlurTaps = true;
        p.overlayCacheBudgetBytes = 64LL * 1024LL * 1024LL;
        p.maxOverlayBitmapDimPx = 1024;
    } else if (highRam && !quirks.isSingleVpuChipset && (isFlagshipSocGpu || !isMidSocGpu)) {
        p.tier = NativePerformanceTier::HIGH;
        p.initialPreviewShortSideCapPx = 1080;
        p.minPreviewShortSideCapPx = kPreviewFloorShortSidePx;
        p.reducedBlurTaps = false;
        p.overlayCacheBudgetBytes = 256LL * 1024LL * 1024LL;
        p.maxOverlayBitmapDimPx = 2048;
    } else if (midRam || quirks.isSingleVpuChipset || isMidSocGpu || identity.totalRamMb == 0) {
        p.tier = NativePerformanceTier::MID;
        p.initialPreviewShortSideCapPx = 720;
        p.minPreviewShortSideCapPx = kPreviewFloorShortSidePx;
        p.reducedBlurTaps = false;
        p.overlayCacheBudgetBytes = 128LL * 1024LL * 1024LL;
        p.maxOverlayBitmapDimPx = 1536;
    } else {
        p.tier = NativePerformanceTier::HIGH;
        p.initialPreviewShortSideCapPx = 1080;
        p.minPreviewShortSideCapPx = kPreviewFloorShortSidePx;
        p.reducedBlurTaps = false;
        p.overlayCacheBudgetBytes = 256LL * 1024LL * 1024LL;
        p.maxOverlayBitmapDimPx = 2048;
    }

    return p;
}

int32_t NativePerformanceGovernor::nextLowerPreviewCapPx(int32_t currentCapPx) noexcept {
    if (currentCapPx > 720) return 720;
    if (currentCapPx > 540) return 540;
    return kPreviewFloorShortSidePx;
}

const char* NativePerformanceGovernor::tierName(NativePerformanceTier tier) noexcept {
    switch (tier) {
        case NativePerformanceTier::LOW: return "LOW";
        case NativePerformanceTier::MID: return "MID";
        case NativePerformanceTier::HIGH: return "HIGH";
        default: return "MID";
    }
}

int32_t NativePerformanceGovernor::swMainMaxShortSidePx(
    NativePerformanceTier tier,
    int32_t activePreviewCapPx
) noexcept {
    const int32_t safeCap = std::clamp<int32_t>(activePreviewCapPx, 360, 1080);
    switch (tier) {
        case NativePerformanceTier::LOW:  return std::min<int32_t>(safeCap, 540);
        case NativePerformanceTier::MID:  return std::min<int32_t>(safeCap, 720);
        case NativePerformanceTier::HIGH: return std::min<int32_t>(safeCap, 1080);
        default:                          return std::min<int32_t>(safeCap, 720);
    }
}

int32_t NativePerformanceGovernor::swPipMaxShortSidePx(NativePerformanceTier tier) noexcept {
    switch (tier) {
        case NativePerformanceTier::LOW:  return 360;
        case NativePerformanceTier::MID:  return 540;
        case NativePerformanceTier::HIGH: return 540;
        default:                          return 540;
    }
}

int32_t NativePerformanceGovernor::swThreadCount(
    NativePerformanceTier tier,
    bool isMain,
    int32_t hwCores
) noexcept {
    const int32_t safeCores = std::max<int32_t>(2, hwCores);
    if (tier == NativePerformanceTier::LOW) {
        return isMain ? 2 : 1;
    }
    return isMain ? std::clamp<int32_t>(safeCores, 2, 4) : 2;
}

size_t NativePerformanceGovernor::fboPoolMaxEntries(NativePerformanceTier tier) noexcept {
    switch (tier) {
        case NativePerformanceTier::LOW:  return 10u;
        case NativePerformanceTier::MID:  return 14u;
        case NativePerformanceTier::HIGH: return 18u;
        default:                          return 14u;
    }
}

size_t NativePerformanceGovernor::imageCacheMaxTextures(NativePerformanceTier tier) noexcept {
    switch (tier) {
        case NativePerformanceTier::LOW:  return 8u;
        case NativePerformanceTier::MID:  return 12u;
        case NativePerformanceTier::HIGH: return 16u;
        default:                          return 12u;
    }
}

int64_t NativePerformanceGovernor::exportOverlayCacheBudgetBytes(
    NativePerformanceTier tier,
    bool lowMemoryMode
) noexcept {
    if (lowMemoryMode || tier == NativePerformanceTier::LOW) {
        return 64LL * 1024LL * 1024LL;
    }
    if (tier == NativePerformanceTier::HIGH) {
        return 256LL * 1024LL * 1024LL;
    }
    return 128LL * 1024LL * 1024LL;
}

void NativePerformanceGovernor::resolveRenderDimensions(
    int32_t surfaceW,
    int32_t surfaceH,
    bool isExport,
    int32_t& outW,
    int32_t& outH
) const noexcept {
    const int32_t safeW = std::max<int32_t>(2, surfaceW);
    const int32_t safeH = std::max<int32_t>(2, surfaceH);
    if (isExport) {
        // Offline export ALWAYS renders at full requested output resolution.
        outW = safeW;
        outH = safeH;
        return;
    }

    const int32_t capShort = std::max<int32_t>(
        kPreviewFloorShortSidePx,
        activePreviewCapPx_.load(std::memory_order_acquire)
    );
    const int32_t shortSide = std::min(safeW, safeH);
    if (shortSide <= capShort) {
        outW = safeW;
        outH = safeH;
        return;
    }

    const float scale = static_cast<float>(capShort) / static_cast<float>(shortSide);
    outW = alignEven(static_cast<int32_t>(std::lround(static_cast<float>(safeW) * scale)));
    outH = alignEven(static_cast<int32_t>(std::lround(static_cast<float>(safeH) * scale)));
}

bool NativePerformanceGovernor::recordPreviewFrameTimeMs(float frameTimeMs, float vsyncBudgetMs) {
    if (frameTimeMs <= 0.0f || !std::isfinite(frameTimeMs)) return false;
    const float safeBudget = (vsyncBudgetMs > 4.0f && std::isfinite(vsyncBudgetMs))
        ? vsyncBudgetMs
        : 16.67f;

    std::lock_guard<std::mutex> lock(mutex_);
    if (emaFrameTimeMs_ <= 0.001f) {
        emaFrameTimeMs_ = frameTimeMs;
    } else {
        emaFrameTimeMs_ = 0.80f * emaFrameTimeMs_ + 0.20f * frameTimeMs;
    }

    const float thresholdMs = safeBudget * kSlowFrameBudgetMultiplier;
    if (emaFrameTimeMs_ > thresholdMs) {
        ++consecutiveSlowFrames_;
        if (consecutiveSlowFrames_ >= kSlowFrameStreakThreshold) {
            consecutiveSlowFrames_ = 0;
            const int32_t curCap = activePreviewCapPx_.load(std::memory_order_relaxed);
            const int32_t nextCap = nextLowerPreviewCapPx(curCap);
            if (nextCap < curCap) {
                activePreviewCapPx_.store(nextCap, std::memory_order_release);
                if (nextCap <= 540) {
                    reducedBlurTaps_.store(true, std::memory_order_release);
                }
                ++stepDownCount_;
                __android_log_print(
                    ANDROID_LOG_WARN,
                    kLogTag,
                    "Preview governor step-down #%d: %dp -> %dp (ema=%.2fms budget=%.2fms tier=%s)",
                    stepDownCount_,
                    curCap,
                    nextCap,
                    emaFrameTimeMs_,
                    safeBudget,
                    tierName(profile_.tier)
                );
                return true;
            }
        }
    } else {
        consecutiveSlowFrames_ = 0;
    }
    return false;
}

void NativePerformanceGovernor::resetSlowFrameStreak() noexcept {
    std::lock_guard<std::mutex> lock(mutex_);
    consecutiveSlowFrames_ = 0;
}

NativeGovernorSnapshot NativePerformanceGovernor::snapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    NativeGovernorSnapshot s;
    s.tier = profile_.tier;
    s.initialPreviewCapPx = profile_.initialPreviewShortSideCapPx;
    s.activePreviewCapPx = activePreviewCapPx_.load(std::memory_order_acquire);
    s.reducedBlurTaps = reducedBlurTaps_.load(std::memory_order_acquire);
    s.overlayCacheBudgetBytes = overlayCacheBudgetBytes_.load(std::memory_order_acquire);
    s.maxOverlayBitmapDimPx = maxOverlayBitmapDimPx_.load(std::memory_order_acquire);
    s.emaFrameTimeMs = emaFrameTimeMs_;
    s.stepDownCount = stepDownCount_;
    return s;
}

std::string NativePerformanceGovernor::formatSummary() const {
    const NativeGovernorSnapshot s = snapshot();
    std::ostringstream oss;
    oss << "tier=" << tierName(s.tier)
        << " previewCap=" << s.activePreviewCapPx << "p"
        << " reducedBlur=" << (s.reducedBlurTaps ? 1 : 0)
        << " cacheMB=" << (s.overlayCacheBudgetBytes / (1024LL * 1024LL))
        << " stepDowns=" << s.stepDownCount;
    return oss.str();
}

} // namespace flowcut
