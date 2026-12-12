#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>

namespace flowcut {

/**
 * Immutable Android hardware identity read from system properties (`__system_property_get`)
 * and runtime GL renderer string once EGL initializes.
 */
struct NativeDeviceIdentity {
    std::string boardPlatform;
    std::string hardware;
    std::string socModel;
    std::string manufacturer;
    std::string brand;
    std::string model;
    std::string glRenderer;
    int32_t sdkInt = 30;
    int64_t totalRamMb = 0;
    bool is64Bit = (sizeof(void*) == 8);

    [[nodiscard]] bool hasAnyIdentity() const noexcept {
        return !boardPlatform.empty() || !hardware.empty() || !socModel.empty() ||
               !manufacturer.empty() || !brand.empty() || !model.empty() || !glRenderer.empty() ||
               totalRamMb > 0;
    }
};

/**
 * Deterministic static + runtime-adjusted hardware quirk profile matching Kotlin
 * `DeviceQuirkRegistry` & `ColorInfoCheck`.
 */
struct NativeDeviceQuirks {
    bool isSingleVpuChipset = false;
    bool disableOperatingRateKey = false;
    bool preferSoftwarePipDecode = false;
    bool preferSoftwareMainDecode = false;
    bool requireMacroblock16Alignment = false;
    int32_t maxConcurrentHwDecoders = 4;
    int32_t maxSafeExportHeight = 0; // 0 = uncapped
};

/**
 * Device-tier and SoC-specific Oboe audio profile driving low-latency eligibility
 * and dynamic burst buffer headroom across budget MediaTek/Unisoc/Exynos to flagship devices.
 */
struct NativeAudioQuirkProfile {
    bool preferLowLatency = true;
    int32_t initialBurstMultiplier = 2;
    int32_t maxBurstMultiplier = 4;
    bool preferOpenSles = false;
};

struct NativeQuirkTelemetrySnapshot {
    int32_t operatingRateFailures = 0;
    int32_t mainHwFailures = 0;
    int32_t pipHwFailures = 0;
};

/**
 * Video stream color, bit-depth, and geometry metadata extracted by `NativeFfmpegDemuxer`.
 */
struct NativeStreamColorInfo {
    std::string mimeType;
    int32_t width = 0;
    int32_t height = 0;
    int32_t profile = -1;
    int32_t bitsPerComponent = 8;
    int32_t colorPrimaries = 2; // AVCOL_PRI_UNSPECIFIED
    int32_t colorTransfer = 2;  // AVCOL_TRC_UNSPECIFIED
    int32_t colorSpace = 2;     // AVCOL_SPC_UNSPECIFIED
    bool isDolbyVision = false;
};

struct NativeVideoGeometry {
    int32_t codedWidth = 0;
    int32_t codedHeight = 0;
    int32_t displayWidth = 0;
    int32_t displayHeight = 0;
    int32_t rotationDegrees = 0; // normalized to 0, 90, 180, 270
    int32_t sarNum = 1;
    int32_t sarDen = 1;
    int32_t alignedStrideWidth = 0;
    int32_t alignedSliceHeight = 0;
};

enum class NativeDecodeRouteDecision : int32_t {
    UseHardware = 0,
    ForceSoftwareHdrOr10Bit = 1,
    ForceSoftwareDeviceQuirk = 2,
    ForceSoftwareRuntimeLearned = 3,
    ForceSoftwareUnsupportedProfile = 4,
};

/**
 * Thread-safe native C++ Device Quirk Registry & Session-Scoped Runtime Quirk Learner.
 *
 * - Reads Android properties via `__system_property_get`, RAM via `/proc/meminfo`, and GL renderer.
 * - Rejects `*.secure` codecs and distinguishes vendor HW codecs from `OMX.google.*` / `c2.android.*`.
 * - Detects 10-bit / HDR (PQ/HLG/BT.2020/Dolby Vision) upfront so streams safely tone-map via SW fallback.
 * - Reserves HW decoder slots for Main A + Main B on single-VPU (`maxConcurrentHwDecoders <= 2`) SoCs
 *   and dynamically routes concurrent Video PiP to FFmpeg SW decode.
 * - Learns runtime HW codec failures per `(mime, resolutionBucket)` and/or `layerId` so failed HW
 *   decoders automatically route to FFmpeg `libavcodec` SW fallback for the remainder of the session.
 */
class NativeDeviceQuirkRegistry {
public:
    static NativeDeviceQuirkRegistry& instance();

    /** Updates detected GL renderer string from `glGetString(GL_RENDERER)` once EGL initializes. */
    void setGlRenderer(const std::string& glRenderer);

    /** Enables or disables in-engine C++ Safe Mode (forces SW decode + LOW-tier conservative caps). */
    void setSafeMode(bool enabled) noexcept;

    /** Returns true when in-engine C++ Safe Mode is active. */
    [[nodiscard]] bool isSafeMode() const noexcept {
        return safeMode_.load(std::memory_order_acquire);
    }

    /** Returns current hardware identity snapshot (thread-safe). */
    NativeDeviceIdentity currentIdentity() const;

    /** Returns current evaluated static device quirks (thread-safe). */
    NativeDeviceQuirks currentQuirks() const;

    /** Returns current evaluated Oboe audio quirk profile (thread-safe). */
    NativeAudioQuirkProfile currentAudioQuirkProfile() const;

    /** Pure deterministic evaluation from any [identity] (offline & unit-testable). */
    static NativeDeviceQuirks evaluateIdentity(const NativeDeviceIdentity& identity);

    /** Pure deterministic Oboe audio profile evaluation from [identity], [quirks], and [safeMode]. */
    static NativeAudioQuirkProfile evaluateAudioQuirkProfile(
        const NativeDeviceIdentity& identity,
        const NativeDeviceQuirks& quirks,
        bool safeMode = false
    ) noexcept;

    /**
     * Pure deterministic Video PiP HW/SW contention guard:
     * Reserves HW slots for Main A + Main B on single-VPU or <=2 HW decoder SoCs (e.g., MT6833P)
     * or whenever active main slots + PiP would exceed [effectiveHwCap].
     */
    static bool shouldRoutePipToSoftware(
        const NativeDeviceQuirks& quirks,
        int32_t reservedMainHwSlots,
        int32_t effectiveHwCap
    ) noexcept;

    /** Codec selection policy helpers. */
    static bool isSecureCodecName(const std::string& codecName) noexcept;
    static bool isSoftwareCodecName(const std::string& codecName) noexcept;
    static bool isHardwareCodecAllowed(const std::string& codecName) noexcept;

    /** Stream color/bit-depth safety check (mirrors Kotlin `ColorInfoCheck`). */
    static bool isHdrOrTenBitStream(const NativeStreamColorInfo& info) noexcept;

    /** Computes normalized display geometry & macroblock alignment for a stream. */
    static NativeVideoGeometry resolveVideoGeometry(
        int32_t codedWidth,
        int32_t codedHeight,
        int32_t rotationDegrees,
        int32_t sarNum,
        int32_t sarDen,
        bool requireMb16
    ) noexcept;

    /**
     * Resolves whether a video stream should decode via HW `AMediaCodec` or FFmpeg SW fallback,
     * factoring in static SoC quirks, HDR/10-bit safety, and session-scoped runtime failures.
     */
    NativeDecodeRouteDecision decideDecodeRoute(
        const NativeStreamColorInfo& streamInfo,
        bool isMainLayer,
        int32_t layerId
    ) const;

    /**
     * Records a hardware codec failure (`configure`, `start`, or consecutive dequeue/timeout stall).
     * Fatal configure/start errors immediately mark `ForceSoftware`; runtime stalls promote after 2 hits.
     */
    void recordHwCodecFailure(
        const std::string& mimeType,
        int32_t width,
        int32_t height,
        int32_t layerId,
        bool immediateForceSoftware,
        bool isMainLayer = true
    );

    /** Records an OEM `AMediaCodec_configure` failure caused by floating operating-rate key. */
    void recordOperatingRateFailure();

    /** Applies persisted Kotlin `LearnedQuirks` overrides into C++ on startup / reset. */
    void applyPersistedLearnedQuirks(
        bool disableOperatingRateKey,
        bool preferSoftwareMainDecode,
        bool preferSoftwarePipDecode,
        int32_t maxSafeExportHeight
    );

    /** Snapshot of cumulative C++ runtime quirk fault counters exported to Kotlin `RuntimeQuirkLearner`. */
    [[nodiscard]] NativeQuirkTelemetrySnapshot telemetrySnapshot() const;

    bool isRuntimeForcedSoftware(
        const std::string& mimeType,
        int32_t width,
        int32_t height,
        int32_t layerId
    ) const;

    void clearRuntimeFailureForTest(
        const std::string& mimeType,
        int32_t width,
        int32_t height,
        int32_t layerId
    );

    void resetRuntimeLearned();

    /** Returns effective concurrent HW decoder budget combining caller hint and SoC quirk cap. */
    int32_t resolveEffectiveHwDecoderCap(int32_t requestedCap) const;

private:
    NativeDeviceQuirkRegistry();

    static int64_t readTotalRamMb();
    static std::string readSystemProperty(const char* propName);
    static std::string toLowerAscii(const std::string& s);
    static std::string makeFailureKey(const std::string& mimeType, int32_t width, int32_t height);
    static int32_t resolutionBucket(int32_t width, int32_t height) noexcept;

    mutable std::mutex mutex_;
    std::atomic<bool> safeMode_{false};
    NativeDeviceIdentity identity_;
    NativeDeviceQuirks quirks_;

    // Session-scoped runtime quirk learner state
    std::unordered_map<std::string, int32_t> codecFailureCounts_;
    std::unordered_map<int32_t, int32_t> layerFailureCounts_;
    int32_t totalMainHwFailures_ = 0;
    int32_t totalPipHwFailures_ = 0;

    // Monotonic C++ telemetry counters synced into persistent Kotlin RuntimeQuirkLearner
    int32_t telemetryOpRateFailures_ = 0;
    int32_t telemetryMainHwFailures_ = 0;
    int32_t telemetryPipHwFailures_ = 0;

    // Persisted overrides mirrored from Kotlin DeviceCapabilityStore
    bool persistedDisableOpRate_ = false;
    bool persistedPreferSwMain_ = false;
    bool persistedPreferSwPip_ = false;
    int32_t persistedMaxSafeExportHeight_ = 0;
};

} // namespace flowcut
