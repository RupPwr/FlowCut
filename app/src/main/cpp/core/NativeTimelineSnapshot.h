#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "core/NativeTimeMap.h"

namespace flowcut {

struct NativeClipTransform {
    float centerX = 0.5f;
    float centerY = 0.5f;
    float scaleX = 1.0f;
    float scaleY = 1.0f;
    float rotationRad = 0.0f;
    float cropL = 0.0f;
    float cropT = 0.0f;
    float cropR = 1.0f;
    float cropB = 1.0f;
    float opacity = 1.0f;
    bool visible = true;

    bool operator==(const NativeClipTransform& other) const noexcept = default;
};

struct NativeEffectParams {
    int32_t filterPresetId = 0;
    float filterIntensity = 0.8f;
    int32_t effectPresetId = 0;
    float effectIntensity = 0.7f;
    float brightness = 0.0f;
    float contrast = 1.0f;
    float saturation = 1.0f;

    bool operator==(const NativeEffectParams& other) const noexcept = default;
};

struct NativeTransitionItem {
    int32_t junctionIndex = 0;
    int32_t typeGlId = 0;
    int64_t durationUs = 0;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;

    bool operator==(const NativeTransitionItem& other) const noexcept = default;
};

struct NativeVideoItem {
    int32_t itemId = 0;
    std::string stableKey;
    std::string mediaUri;
    bool isMain = false;
    int32_t zOrder = 0;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    NativeTimeMap timeMap;
    int32_t displayWidth = 0;
    int32_t displayHeight = 0;
    int32_t rotation = 0;
    int32_t frameRate = 30;
    bool isStill = false;
    NativeClipTransform transform;
    NativeEffectParams effects;

    [[nodiscard]] bool hasSameMediaIdentity(const NativeVideoItem& other) const noexcept {
        return isMain == other.isMain &&
               isStill == other.isStill &&
               mediaUri == other.mediaUri;
    }

    [[nodiscard]] bool hasSameTimingOrParams(const NativeVideoItem& other) const noexcept {
        return zOrder == other.zOrder &&
               timelineStartUs == other.timelineStartUs &&
               timelineEndUs == other.timelineEndUs &&
               timeMap == other.timeMap &&
               displayWidth == other.displayWidth &&
               displayHeight == other.displayHeight &&
               rotation == other.rotation &&
               frameRate == other.frameRate &&
               transform == other.transform &&
               effects == other.effects;
    }
};

struct NativeAudioItem {
    static constexpr int32_t kTrackKindMain = 0;
    static constexpr int32_t kTrackKindPip = 1;
    static constexpr int32_t kTrackKindAudioOverlay = 2;

    int32_t itemId = 0;
    std::string stableKey;
    std::string mediaUri;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    NativeTimeMap timeMap;
    float volume = 1.0f;
    bool muted = false;
    int64_t fadeInUs = 0;
    int64_t fadeOutUs = 0;
    int32_t trackKind = kTrackKindMain;

    bool operator==(const NativeAudioItem& other) const noexcept = default;
};

/**
 * Immutable versioned timeline snapshot pushed from Kotlin across the single JNI gateway.
 * Wire format is a compact little-endian direct ByteBuffer (magic 'FCSN', format v2; backward
 * compatible with v1).
 */
struct NativeTimelineSnapshot {
    static constexpr uint32_t kWireMagic = 0x4E534346u; // 'FCSN' little-endian
    static constexpr uint32_t kWireFormatVersionV1 = 1u;
    static constexpr uint32_t kWireFormatVersion = 2u;

    uint64_t version = 0;
    int64_t totalDurationUs = 0;
    int32_t canvasWidth = 1080;
    int32_t canvasHeight = 1920;
    float canvasFps = 30.0f;

    std::vector<NativeVideoItem> mainClips;
    std::vector<NativeVideoItem> overlayClips;
    std::vector<NativeAudioItem> audioItems;
    std::vector<NativeTransitionItem> transitions;

    /** Parses a packed binary snapshot buffer produced by Kotlin `NativeTimelineSnapshotMapper`. */
    static bool deserialize(const uint8_t* data, size_t sizeBytes, NativeTimelineSnapshot& out);
};

} // namespace flowcut
