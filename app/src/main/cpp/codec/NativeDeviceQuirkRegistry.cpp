#include "codec/NativeDeviceQuirkRegistry.h"

#include <android/log.h>
#include <sys/system_properties.h>

#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <regex>

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutQuirks";

// FFmpeg AVColorPrimaries / AVColorTransferCharacteristic numeric constants (ISO/IEC 23091-2)
constexpr int32_t kAvColPriBt2020 = 9;
constexpr int32_t kAvColTrcSmpte2084 = 16; // PQ / HDR10
constexpr int32_t kAvColTrcAribStdB67 = 18; // HLG

// Android MediaFormat / FFmpeg profile identifiers for 10-bit streams
constexpr int32_t kFfProfileHevcMain10 = 2;
constexpr int32_t kFfProfileH264High10 = 110;
constexpr int32_t kFfProfileH264High10Intra = 2158;

constexpr int32_t kRuntimeStallForceSwThreshold = 2;

int32_t normalizeRotation(int32_t degrees) noexcept {
    const int32_t norm = ((degrees % 360) + 360) % 360;
    if (norm == 90 || norm == 180 || norm == 270) return norm;
    return 0;
}

int32_t alignUp(int32_t value, int32_t alignment) noexcept {
    if (value <= 0) return alignment;
    return ((value + alignment - 1) / alignment) * alignment;
}

bool containsAnySubstring(const std::string& haystack, std::initializer_list<const char*> needles) {
    for (const char* n : needles) {
        if (haystack.find(n) != std::string::npos) return true;
    }
    return false;
}

} // namespace

NativeDeviceQuirkRegistry& NativeDeviceQuirkRegistry::instance() {
    static NativeDeviceQuirkRegistry registry;
    return registry;
}

NativeDeviceQuirkRegistry::NativeDeviceQuirkRegistry() {
    identity_.boardPlatform = readSystemProperty("ro.board.platform");
    identity_.hardware = readSystemProperty("ro.hardware");
    identity_.socModel = readSystemProperty("ro.soc.model");
    identity_.manufacturer = readSystemProperty("ro.product.manufacturer");
    identity_.brand = readSystemProperty("ro.product.brand");
    identity_.model = readSystemProperty("ro.product.model");
    const std::string sdkStr = readSystemProperty("ro.build.version.sdk");
    const int parsedSdk = sdkStr.empty() ? 30 : std::atoi(sdkStr.c_str());
    identity_.sdkInt = (parsedSdk > 0) ? parsedSdk : 30;
    identity_.totalRamMb = readTotalRamMb();
    identity_.is64Bit = (sizeof(void*) == 8);
    quirks_ = evaluateIdentity(identity_);

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeDeviceQuirkRegistry init: mfr=%s model=%s platform=%s hw=%s soc=%s sdk=%d ramMb=%lld bit=%d "
        "singleVpu=%d disableOpRate=%d swPip=%d mb16=%d maxHwDec=%d",
        identity_.manufacturer.c_str(),
        identity_.model.c_str(),
        identity_.boardPlatform.c_str(),
        identity_.hardware.c_str(),
        identity_.socModel.c_str(),
        identity_.sdkInt,
        static_cast<long long>(identity_.totalRamMb),
        identity_.is64Bit ? 64 : 32,
        quirks_.isSingleVpuChipset ? 1 : 0,
        quirks_.disableOperatingRateKey ? 1 : 0,
        quirks_.preferSoftwarePipDecode ? 1 : 0,
        quirks_.requireMacroblock16Alignment ? 1 : 0,
        quirks_.maxConcurrentHwDecoders
    );
}

int64_t NativeDeviceQuirkRegistry::readTotalRamMb() {
    std::ifstream meminfo("/proc/meminfo");
    if (!meminfo.is_open()) return 0;
    std::string line;
    while (std::getline(meminfo, line)) {
        if (line.rfind("MemTotal:", 0) == 0) {
            long long kb = 0;
            if (std::sscanf(line.c_str(), "MemTotal:%lld", &kb) == 1 && kb > 0) {
                return static_cast<int64_t>(kb / 1024LL);
            }
            break;
        }
    }
    return 0;
}

std::string NativeDeviceQuirkRegistry::readSystemProperty(const char* propName) {
    if (propName == nullptr) return {};
    char buf[PROP_VALUE_MAX] = {};
    const int len = __system_property_get(propName, buf);
    if (len <= 0) return {};
    return std::string(buf, static_cast<size_t>(len));
}

std::string NativeDeviceQuirkRegistry::toLowerAscii(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        out.push_back(static_cast<char>(std::tolower(c)));
    }
    return out;
}

void NativeDeviceQuirkRegistry::setGlRenderer(const std::string& glRenderer) {
    if (glRenderer.empty()) return;
    std::lock_guard<std::mutex> lock(mutex_);
    if (identity_.glRenderer == glRenderer) return;
    identity_.glRenderer = glRenderer;
    quirks_ = evaluateIdentity(identity_);
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "GL renderer detected: '%s' -> singleVpu=%d swPip=%d maxHwDec=%d",
        glRenderer.c_str(),
        quirks_.isSingleVpuChipset ? 1 : 0,
        quirks_.preferSoftwarePipDecode ? 1 : 0,
        quirks_.maxConcurrentHwDecoders
    );
}

void NativeDeviceQuirkRegistry::setSafeMode(bool enabled) noexcept {
    const bool previous = safeMode_.exchange(enabled, std::memory_order_acq_rel);
    if (previous != enabled) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kLogTag,
            "Native Safe Mode %s (forcing SW decode/encode + LOW-tier GPU/RAM ceilings)",
            enabled ? "ENABLED" : "DISABLED"
        );
    }
}

NativeDeviceIdentity NativeDeviceQuirkRegistry::currentIdentity() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return identity_;
}

NativeDeviceQuirks NativeDeviceQuirkRegistry::currentQuirks() const {
    std::lock_guard<std::mutex> lock(mutex_);
    NativeDeviceQuirks q = quirks_;
    if (safeMode_.load(std::memory_order_acquire)) {
        q.isSingleVpuChipset = true;
        q.disableOperatingRateKey = true;
        q.preferSoftwareMainDecode = true;
        q.preferSoftwarePipDecode = true;
        q.maxConcurrentHwDecoders = 0;
        if (q.maxSafeExportHeight == 0 || q.maxSafeExportHeight > 1080) {
            q.maxSafeExportHeight = 1080;
        }
        return q;
    }
    if (persistedDisableOpRate_ || telemetryOpRateFailures_ >= kRuntimeStallForceSwThreshold) {
        q.disableOperatingRateKey = true;
    }
    if (persistedPreferSwMain_ || totalMainHwFailures_ >= kRuntimeStallForceSwThreshold) {
        q.preferSoftwareMainDecode = true;
    }
    if (persistedPreferSwPip_ || totalPipHwFailures_ >= kRuntimeStallForceSwThreshold) {
        q.preferSoftwarePipDecode = true;
    }
    if (persistedMaxSafeExportHeight_ > 0 &&
        (q.maxSafeExportHeight == 0 || persistedMaxSafeExportHeight_ < q.maxSafeExportHeight)) {
        q.maxSafeExportHeight = persistedMaxSafeExportHeight_;
    }
    return q;
}

NativeDeviceQuirks NativeDeviceQuirkRegistry::evaluateIdentity(const NativeDeviceIdentity& identity) {
    NativeDeviceQuirks q;
    if (!identity.hasAnyIdentity()) {
        return q;
    }

    const std::string mfr = toLowerAscii(identity.manufacturer);
    const std::string brand = toLowerAscii(identity.brand);
    const std::string hw = toLowerAscii(identity.hardware);
    const std::string board = toLowerAscii(identity.boardPlatform);
    const std::string soc = toLowerAscii(identity.socModel);
    const std::string gl = toLowerAscii(identity.glRenderer);
    const std::string chipTokens = hw + " " + board + " " + soc;
    const int32_t sdk = identity.sdkInt;

    // Compiled once, thread-safe in C++20
    static const std::regex kMtkAnyRx(R"(\b(mt6\d{3}\w*|mt8\d{3}\w*|helio|dimensity)\b)");
    static const std::regex kMtkHelioEntryRx(R"(\b(mt67\d{2}\w*|mt65\d{2}\w*|helio\s*[gpa]\d{2}\w*)\b)");
    static const std::regex kMtk6833Rx(R"(\bmt6833\w*\b)");
    static const std::regex kUnisocRx(
        R"(\b(unisoc|sprd|spreadtrum|ums\d{3,4}\w*|sc98\d{2}\w*|sp98\d{2}\w*|tiger\s*t[67]\d{2}\w*|t6\d{2}|t7\d{2})\b)"
    );
    static const std::regex kQcomLowRx(
        R"(\b(sdm4\d{2}|sm4\d{3}|msm89\d{2}|qm215|sdm632|sdm660|sdm665|sm6115|sm6125|sm6225|sm6375|bengal|trinket|khaje|holi|blair|snapdragon\s*4\d{2}|snapdragon\s*6(1\d|2\d|3\d|6[025]|8[05]))\b)"
    );
    static const std::regex kQcom1080pCapRx(
        R"(\b(sdm4\d{2}|sm4\d{3}|msm89\d{2}|qm215|sdm632|sdm660|sdm665|sm6115|sm6125|sm6225|bengal|trinket|khaje|snapdragon\s*4\d{2}|snapdragon\s*6(1\d|2\d|32|6[025]|8[05]))\b)"
    );
    static const std::regex kExynosAnyRx(R"(\b(exynos\s*\d{3,4}\w*|s5e\d{4}\w*|universal\d{4}\w*)\b)");
    static const std::regex kExynosEntryRx(
        R"(\b(exynos\s*(850|7870|7884|7885|7904|9610|9611|1280|1330)|s5e3830|s5e8535|universal3830|universal7885|universal9611)\b)"
    );
    static const std::regex kExynos1080pCapRx(
        R"(\b(exynos\s*(850|7870|7884|7885|7904)|s5e3830|universal3830|universal7885)\b)"
    );
    static const std::regex kKirinRx(R"(\b(kirin\s*\d{3,4}\w*|hi36\d{2}\w*|hi62\d{2}\w*)\b)");
    static const std::regex kLowGpuRx(
        R"((mali-g52(\s*mc1)?|mali-g57\s*mc1|mali-g31|mali-t[78]\d{2}|powervr(\s*rogue)?\s*(ge8\d{3}|gm9\d{3}|ge|gm|rogue)?|imgtec|adreno.*(50[45689]|61[02])))"
    );
    static const std::regex kLegacyAdrenoMb16Rx(R"(adreno.*(50\d|610))");

    const bool isMtkAny = std::regex_search(chipTokens, kMtkAnyRx);
    const bool isMtkHelioEntry = std::regex_search(chipTokens, kMtkHelioEntryRx);
    const bool isMtk6833 = std::regex_search(chipTokens, kMtk6833Rx);
    const bool isUnisoc = std::regex_search(chipTokens, kUnisocRx);
    const bool isQcomLow = std::regex_search(chipTokens, kQcomLowRx);
    const bool isQcom1080pCap = std::regex_search(chipTokens, kQcom1080pCapRx);
    const bool isExynosAny = std::regex_search(chipTokens, kExynosAnyRx);
    const bool isExynosEntry = std::regex_search(chipTokens, kExynosEntryRx);
    const bool isExynos1080pCap = std::regex_search(chipTokens, kExynos1080pCapRx);
    const bool isKirin = std::regex_search(chipTokens, kKirinRx);
    const bool isLowGpu = std::regex_search(gl, kLowGpuRx);
    const bool isPowerVr = (gl.find("powervr") != std::string::npos);
    const bool isLegacyAdrenoMb16 = std::regex_search(gl, kLegacyAdrenoMb16Rx);
    const bool isTranssion =
        containsAnySubstring(mfr, {"tecno", "infinix", "itel"}) ||
        containsAnySubstring(brand, {"tecno", "infinix", "itel"});

    q.isSingleVpuChipset = isMtkHelioEntry || isMtk6833 || isUnisoc ||
                           isQcomLow || isExynosEntry || isLowGpu;

    q.disableOperatingRateKey = isUnisoc ||
                                (isMtkHelioEntry && sdk <= 32) ||
                                (isExynosEntry || (mfr == "samsung" && isExynosAny && sdk <= 31)) ||
                                (isTranssion && q.isSingleVpuChipset) ||
                                isKirin;

    q.requireMacroblock16Alignment = isMtkAny || isUnisoc || isExynosAny ||
                                     isQcomLow || isPowerVr || isLegacyAdrenoMb16;

    if (isUnisoc || isMtkHelioEntry || isQcom1080pCap || isExynos1080pCap || isPowerVr) {
        q.maxSafeExportHeight = 1080;
    } else if (isMtk6833) {
        q.maxSafeExportHeight = 1440;
    } else {
        q.maxSafeExportHeight = 0;
    }

    // Per-SoC concurrent HW decoder cap (protects single-VPU / Unisoc / entry Helio from OOM/RECLAIMED)
    if (isUnisoc || isPowerVr || (!identity.is64Bit && identity.totalRamMb > 0 && identity.totalRamMb <= 3072)) {
        q.maxConcurrentHwDecoders = 1;
    } else if (isMtkHelioEntry || isExynos1080pCap) {
        q.maxConcurrentHwDecoders = 2;
    } else if (q.isSingleVpuChipset) {
        q.maxConcurrentHwDecoders = 2;
    } else {
        q.maxConcurrentHwDecoders = 4;
    }

    // Reserve HW slots for Main A + Main B transitions on single-VPU or <=2 HW decoder chipsets
    // (including MediaTek MT6833/MT6833P) so Video PiP never contends with main-track playback.
    q.preferSoftwarePipDecode = isUnisoc ||
                                (isMtkHelioEntry && sdk <= 32) ||
                                isPowerVr ||
                                (isQcom1080pCap && sdk <= 31) ||
                                isExynos1080pCap ||
                                q.isSingleVpuChipset ||
                                (q.maxConcurrentHwDecoders <= 2);

    return q;
}

NativeAudioQuirkProfile NativeDeviceQuirkRegistry::currentAudioQuirkProfile() const {
    const bool safe = safeMode_.load(std::memory_order_acquire);
    const NativeDeviceIdentity id = currentIdentity();
    const NativeDeviceQuirks q = currentQuirks();
    return evaluateAudioQuirkProfile(id, q, safe);
}

NativeAudioQuirkProfile NativeDeviceQuirkRegistry::evaluateAudioQuirkProfile(
    const NativeDeviceIdentity& identity,
    const NativeDeviceQuirks& quirks,
    bool safeMode
) noexcept {
    NativeAudioQuirkProfile profile;
    if (safeMode) {
        profile.preferLowLatency = false;
        profile.initialBurstMultiplier = 4;
        profile.maxBurstMultiplier = 8;
        profile.preferOpenSles = false;
        return profile;
    }

    if (!identity.hasAnyIdentity()) {
        if (quirks.isSingleVpuChipset || quirks.maxConcurrentHwDecoders <= 2) {
            profile.preferLowLatency = false;
            profile.initialBurstMultiplier = 3;
            profile.maxBurstMultiplier = 6;
        }
        return profile;
    }

    const std::string mfr = toLowerAscii(identity.manufacturer);
    const std::string brand = toLowerAscii(identity.brand);
    const std::string hw = toLowerAscii(identity.hardware);
    const std::string board = toLowerAscii(identity.boardPlatform);
    const std::string soc = toLowerAscii(identity.socModel);
    const std::string gl = toLowerAscii(identity.glRenderer);
    const std::string chipTokens = hw + " " + board + " " + soc;

    const bool isUnisoc =
        containsAnySubstring(chipTokens, {"unisoc", "sprd", "spreadtrum", "ums", "sc98", "sp98"});
    const bool isBudgetMtk =
        containsAnySubstring(chipTokens, {"mt67", "mt65", "helio", "mt6833"});
    const bool isExynos =
        containsAnySubstring(chipTokens, {"exynos", "s5e", "universal"});
    const bool isExynosAndroid11Or12 = isExynos && identity.sdkInt <= 32;
    const bool isPowerVr = (gl.find("powervr") != std::string::npos);
    const bool isLowRam = (identity.totalRamMb > 0 && identity.totalRamMb <= 3072) || !identity.is64Bit;
    const bool isMidRam = (identity.totalRamMb > 0 && identity.totalRamMb <= 4096);
    const bool isTranssionBudget =
        (containsAnySubstring(mfr, {"tecno", "infinix", "itel"}) ||
         containsAnySubstring(brand, {"tecno", "infinix", "itel"})) &&
        quirks.isSingleVpuChipset;

    if (isUnisoc || isPowerVr || isLowRam || isExynosAndroid11Or12 ||
        (isBudgetMtk && identity.sdkInt <= 32) || isTranssionBudget ||
        quirks.maxConcurrentHwDecoders <= 1) {
        // LOW tier / risky HALs (budget MediaTek, Unisoc, Android 11-12 Exynos):
        // Avoid AAudio LowLatency fast-track underruns and start with generous 4x burst headroom.
        profile.preferLowLatency = false;
        profile.initialBurstMultiplier = 4;
        profile.maxBurstMultiplier = 8;
        profile.preferOpenSles = false;
    } else if (quirks.isSingleVpuChipset || quirks.maxConcurrentHwDecoders <= 2 ||
               isBudgetMtk || isMidRam) {
        // MID tier / single-VPU SoCs: prefer stable PerformanceMode::None + 3x burst buffer.
        profile.preferLowLatency = false;
        profile.initialBurstMultiplier = 3;
        profile.maxBurstMultiplier = 6;
        profile.preferOpenSles = false;
    } else {
        // HIGH / flagship tier: low-latency AAudio + 2x burst buffer, adaptive expansion up to 4x.
        profile.preferLowLatency = true;
        profile.initialBurstMultiplier = 2;
        profile.maxBurstMultiplier = 4;
        profile.preferOpenSles = false;
    }

    return profile;
}

bool NativeDeviceQuirkRegistry::shouldRoutePipToSoftware(
    const NativeDeviceQuirks& quirks,
    int32_t reservedMainHwSlots,
    int32_t effectiveHwCap
) noexcept {
    if (quirks.preferSoftwarePipDecode || quirks.isSingleVpuChipset) {
        return true;
    }
    if (effectiveHwCap <= 2) {
        return true;
    }
    return reservedMainHwSlots >= effectiveHwCap;
}

bool NativeDeviceQuirkRegistry::isSecureCodecName(const std::string& codecName) noexcept {
    const std::string lower = toLowerAscii(codecName);
    return lower.find(".secure") != std::string::npos ||
           lower.find("_secure") != std::string::npos ||
           lower.find(".drm") != std::string::npos;
}

bool NativeDeviceQuirkRegistry::isSoftwareCodecName(const std::string& codecName) noexcept {
    const std::string lower = toLowerAscii(codecName);
    return lower.rfind("omx.google.", 0) == 0 ||
           lower.rfind("c2.android.", 0) == 0 ||
           lower.find(".sw.") != std::string::npos ||
           lower.find("ffmpeg") != std::string::npos ||
           lower.find("soft") != std::string::npos;
}

bool NativeDeviceQuirkRegistry::isHardwareCodecAllowed(const std::string& codecName) noexcept {
    if (codecName.empty()) return false;
    if (isSecureCodecName(codecName)) return false;
    if (isSoftwareCodecName(codecName)) return false;
    return true;
}

bool NativeDeviceQuirkRegistry::isHdrOrTenBitStream(const NativeStreamColorInfo& info) noexcept {
    if (info.isDolbyVision) return true;
    const std::string lowerMime = toLowerAscii(info.mimeType);
    if (lowerMime.find("dolby-vision") != std::string::npos) return true;
    if (info.bitsPerComponent > 8) return true;
    if (info.colorTransfer == kAvColTrcSmpte2084 || info.colorTransfer == kAvColTrcAribStdB67) {
        return true;
    }
    if (info.colorPrimaries == kAvColPriBt2020) {
        return true;
    }
    if (lowerMime == "video/hevc" && info.profile == kFfProfileHevcMain10) {
        return true;
    }
    if (lowerMime == "video/avc" &&
        (info.profile == kFfProfileH264High10 || info.profile == kFfProfileH264High10Intra)) {
        return true;
    }
    return false;
}

NativeVideoGeometry NativeDeviceQuirkRegistry::resolveVideoGeometry(
    int32_t codedWidth,
    int32_t codedHeight,
    int32_t rotationDegrees,
    int32_t sarNum,
    int32_t sarDen,
    bool requireMb16
) noexcept {
    NativeVideoGeometry g;
    g.codedWidth = std::max<int32_t>(0, codedWidth);
    g.codedHeight = std::max<int32_t>(0, codedHeight);
    g.rotationDegrees = normalizeRotation(rotationDegrees);
    g.sarNum = (sarNum > 0) ? sarNum : 1;
    g.sarDen = (sarDen > 0) ? sarDen : 1;

    int32_t sarW = g.codedWidth;
    if (g.sarNum != g.sarDen && g.codedWidth > 0) {
        sarW = static_cast<int32_t>(
            (static_cast<int64_t>(g.codedWidth) * g.sarNum + (g.sarDen / 2)) / g.sarDen
        );
    }

    if (g.rotationDegrees == 90 || g.rotationDegrees == 270) {
        g.displayWidth = g.codedHeight;
        g.displayHeight = sarW;
    } else {
        g.displayWidth = sarW;
        g.displayHeight = g.codedHeight;
    }

    const int32_t align = requireMb16 ? 16 : 2;
    g.alignedStrideWidth = alignUp(g.codedWidth, align);
    g.alignedSliceHeight = alignUp(g.codedHeight, align);
    return g;
}

int32_t NativeDeviceQuirkRegistry::resolutionBucket(int32_t width, int32_t height) noexcept {
    const int32_t maxDim = std::max(width, height);
    if (maxDim >= 3840) return 2160;
    if (maxDim >= 2560) return 1440;
    if (maxDim >= 1920) return 1080;
    if (maxDim >= 1280) return 720;
    return 480;
}

std::string NativeDeviceQuirkRegistry::makeFailureKey(
    const std::string& mimeType,
    int32_t width,
    int32_t height
) {
    return toLowerAscii(mimeType) + "@" + std::to_string(resolutionBucket(width, height));
}

NativeDecodeRouteDecision NativeDeviceQuirkRegistry::decideDecodeRoute(
    const NativeStreamColorInfo& streamInfo,
    bool isMainLayer,
    int32_t layerId
) const {
    // 0. Native Safe Mode unconditionally routes all decoding to FFmpeg SW to avoid vendor VPU bugs.
    if (safeMode_.load(std::memory_order_acquire)) {
        return NativeDecodeRouteDecision::ForceSoftwareDeviceQuirk;
    }

    // 1. Upfront HDR / 10-bit protection: avoid OEM green/washed frames by routing to FFmpeg SW + swscale.
    if (isHdrOrTenBitStream(streamInfo)) {
        return NativeDecodeRouteDecision::ForceSoftwareHdrOr10Bit;
    }

    // 2. Check runtime-learned failures for this (mime, resolution) or specific layerId.
    if (isRuntimeForcedSoftware(streamInfo.mimeType, streamInfo.width, streamInfo.height, layerId)) {
        return NativeDecodeRouteDecision::ForceSoftwareRuntimeLearned;
    }

    // 3. Static device quirk policy (single-VPU PiP offload or runtime-promoted Main SW fallback).
    const NativeDeviceQuirks q = currentQuirks();
    if (isMainLayer && q.preferSoftwareMainDecode) {
        return NativeDecodeRouteDecision::ForceSoftwareDeviceQuirk;
    }
    if (!isMainLayer && q.preferSoftwarePipDecode) {
        return NativeDecodeRouteDecision::ForceSoftwareDeviceQuirk;
    }

    // 4. Reject codecs without standard MediaCodec mime mapping to FFmpeg SW cleanly.
    if (streamInfo.mimeType.empty()) {
        return NativeDecodeRouteDecision::ForceSoftwareUnsupportedProfile;
    }

    return NativeDecodeRouteDecision::UseHardware;
}

void NativeDeviceQuirkRegistry::recordHwCodecFailure(
    const std::string& mimeType,
    int32_t width,
    int32_t height,
    int32_t layerId,
    bool immediateForceSoftware,
    bool isMainLayer
) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int32_t delta = immediateForceSoftware ? kRuntimeStallForceSwThreshold : 1;
    const bool isDiagTest = (mimeType == "video/x-flowcut-diag-test") || (layerId == -991122);
    if (!mimeType.empty()) {
        const std::string key = makeFailureKey(mimeType, width, height);
        codecFailureCounts_[key] += delta;
        __android_log_print(
            ANDROID_LOG_WARN,
            kLogTag,
            "Runtime quirk learner recorded HW failure: key=%s layerId=%d main=%d count=%d immediate=%d",
            key.c_str(),
            layerId,
            isMainLayer ? 1 : 0,
            codecFailureCounts_[key],
            immediateForceSoftware ? 1 : 0
        );
    }
    if (layerId != 0) {
        layerFailureCounts_[layerId] += delta;
    }
    if (!isDiagTest) {
        if (isMainLayer) {
            totalMainHwFailures_ += delta;
            ++telemetryMainHwFailures_;
        } else {
            totalPipHwFailures_ += delta;
            ++telemetryPipHwFailures_;
        }
    }
}

void NativeDeviceQuirkRegistry::recordOperatingRateFailure() {
    std::lock_guard<std::mutex> lock(mutex_);
    ++telemetryOpRateFailures_;
    __android_log_print(
        ANDROID_LOG_WARN,
        kLogTag,
        "Runtime quirk learner recorded operating-rate configure failure (count=%d)",
        telemetryOpRateFailures_
    );
}

void NativeDeviceQuirkRegistry::applyPersistedLearnedQuirks(
    bool disableOperatingRateKey,
    bool preferSoftwareMainDecode,
    bool preferSoftwarePipDecode,
    int32_t maxSafeExportHeight
) {
    std::lock_guard<std::mutex> lock(mutex_);
    const bool hadPersisted = persistedDisableOpRate_ || persistedPreferSwMain_ ||
                              persistedPreferSwPip_ || persistedMaxSafeExportHeight_ > 0;
    persistedDisableOpRate_ = disableOperatingRateKey;
    persistedPreferSwMain_ = preferSoftwareMainDecode;
    persistedPreferSwPip_ = preferSoftwarePipDecode;
    persistedMaxSafeExportHeight_ = std::max<int32_t>(0, maxSafeExportHeight);

    const bool hasPersistedNow = persistedDisableOpRate_ || persistedPreferSwMain_ ||
                                 persistedPreferSwPip_ || persistedMaxSafeExportHeight_ > 0;
    if (hadPersisted && !hasPersistedNow) {
        codecFailureCounts_.clear();
        layerFailureCounts_.clear();
        totalMainHwFailures_ = 0;
        totalPipHwFailures_ = 0;
    }
}

NativeQuirkTelemetrySnapshot NativeDeviceQuirkRegistry::telemetrySnapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    NativeQuirkTelemetrySnapshot out;
    out.operatingRateFailures = telemetryOpRateFailures_;
    out.mainHwFailures = telemetryMainHwFailures_;
    out.pipHwFailures = telemetryPipHwFailures_;
    return out;
}

bool NativeDeviceQuirkRegistry::isRuntimeForcedSoftware(
    const std::string& mimeType,
    int32_t width,
    int32_t height,
    int32_t layerId
) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (layerId != 0) {
        const auto lit = layerFailureCounts_.find(layerId);
        if (lit != layerFailureCounts_.end() && lit->second >= kRuntimeStallForceSwThreshold) {
            return true;
        }
    }
    if (!mimeType.empty()) {
        const std::string key = makeFailureKey(mimeType, width, height);
        const auto cit = codecFailureCounts_.find(key);
        if (cit != codecFailureCounts_.end() && cit->second >= kRuntimeStallForceSwThreshold) {
            return true;
        }
    }
    return false;
}

void NativeDeviceQuirkRegistry::clearRuntimeFailureForTest(
    const std::string& mimeType,
    int32_t width,
    int32_t height,
    int32_t layerId
) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!mimeType.empty()) {
        codecFailureCounts_.erase(makeFailureKey(mimeType, width, height));
    }
    if (layerId != 0) {
        layerFailureCounts_.erase(layerId);
    }
}

void NativeDeviceQuirkRegistry::resetRuntimeLearned() {
    std::lock_guard<std::mutex> lock(mutex_);
    codecFailureCounts_.clear();
    layerFailureCounts_.clear();
    totalMainHwFailures_ = 0;
    totalPipHwFailures_ = 0;
    telemetryOpRateFailures_ = 0;
    telemetryMainHwFailures_ = 0;
    telemetryPipHwFailures_ = 0;
    persistedDisableOpRate_ = false;
    persistedPreferSwMain_ = false;
    persistedPreferSwPip_ = false;
    persistedMaxSafeExportHeight_ = 0;
}

int32_t NativeDeviceQuirkRegistry::resolveEffectiveHwDecoderCap(int32_t requestedCap) const {
    if (safeMode_.load(std::memory_order_acquire)) {
        return 0;
    }
    const NativeDeviceQuirks q = currentQuirks();
    const int32_t quirkCap = std::max<int32_t>(0, q.maxConcurrentHwDecoders);
    if (requestedCap <= 0) return quirkCap;
    return std::min(requestedCap, quirkCap);
}

} // namespace flowcut
