#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "core/NativeKeyframeEvaluator.h"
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

    // Phase 3A (v3) full ClipTransform parity fields
    float panX = 0.0f;
    float panY = 0.0f;
    float userScale = 1.0f;
    float rotationDeg = 0.0f;
    bool isFlippedH = false;
    bool isFlippedV = false;
    bool customCropEnabled = false;
    float targetCropAspect = 0.0f; // 0 = ORIGINAL, >0 = resolved aspect ratio (e.g. 1.0, 16/9, 9/16)

    bool operator==(const NativeClipTransform& other) const noexcept = default;
};

/**
 * Full 12-parameter Color Adjustments matching `ClipColorAdjust` ([-1..1] / [0..1] neutral = 0.0f).
 */
struct NativeColorAdjust {
    float brightness = 0.0f;
    float contrast = 0.0f;
    float saturation = 0.0f;
    float exposure = 0.0f;
    float warmth = 0.0f;
    float tint = 0.0f;
    float highlights = 0.0f;
    float shadows = 0.0f;
    float sharpness = 0.0f;
    float vignette = 0.0f;
    float clarity = 0.0f;
    float uhd = 0.0f; // sharpPlus

    [[nodiscard]] bool isNeutral() const noexcept {
        return brightness == 0.0f && contrast == 0.0f && saturation == 0.0f && exposure == 0.0f &&
               warmth == 0.0f && tint == 0.0f && highlights == 0.0f && shadows == 0.0f &&
               sharpness == 0.0f && vignette == 0.0f && clarity == 0.0f && uhd == 0.0f;
    }

    bool operator==(const NativeColorAdjust& other) const noexcept = default;
};

/**
 * Canvas background configuration matching `ClipBackground` & `PreviewRenderer.packBackground`.
 * mode: 0 = Black/None, 1 = Solid Color (colorArgb), 2 = Blurred Video (blurLevel), 3 = Gradient (gradientIndex 0..5).
 */
struct NativeBackgroundSpec {
    int32_t mode = 0;
    int32_t colorArgb = static_cast<int32_t>(0xFF000000u);
    float blurLevel = 0.5f;
    int32_t gradientIndex = -1;

    bool operator==(const NativeBackgroundSpec& other) const noexcept = default;
};

/**
 * Chroma key parameters matching `ClipChromaKey` and `OverlayItem` chroma properties.
 */
struct NativeChromaKeySpec {
    bool enabled = false;
    int32_t keyColorArgb = static_cast<int32_t>(0xFF00FF00u);
    float threshold = 0.35f;
    float shadow = 0.2f;

    bool operator==(const NativeChromaKeySpec& other) const noexcept = default;
};

/**
 * Unified clip & overlay mask shape parameters (0=None, 1=Circle, 2=RoundedRect,
 * 3=Heart, 4=Star5, 5=LinearSplit, 6=MirrorBand) with smooth anti-aliased feathering,
 * invert, and normalized geometry (v6).
 */
struct NativeMaskSpec {
    int32_t type = 0;
    float feather = 0.05f;
    bool invert = false;
    float centerX = 0.5f;
    float centerY = 0.5f;
    float width = 1.0f;
    float height = 1.0f;
    float rotationDeg = 0.0f;
    float cornerRadius = 0.15f;

    bool operator==(const NativeMaskSpec& other) const noexcept = default;
};

/**
 * Mosaic / privacy blur overlay parameters matching `OverlayItem` styles 0..7.
 */
struct NativeMosaicSpec {
    int32_t style = 0;
    float intensity = 0.5f;
    float feather = 0.05f;

    bool operator==(const NativeMosaicSpec& other) const noexcept = default;
};

struct NativeEffectParams {
    int32_t filterPresetId = 0;
    float filterIntensity = 0.8f;
    int32_t effectPresetId = 0;
    float effectIntensity = 0.7f;
    // Legacy v1/v2 fields preserved for wire compatibility
    float brightness = 0.0f;
    float contrast = 1.0f;
    float saturation = 1.0f;
    // Phase 3A (v3) full 12-param color adjustments, background & chroma key
    NativeColorAdjust colorAdjust;
    NativeBackgroundSpec background;
    NativeChromaKeySpec chromaKey;

    bool operator==(const NativeEffectParams& other) const noexcept = default;
};

struct NativeTransitionItem {
    int32_t junctionIndex = 0;
    int32_t typeGlId = 0; // 0..8 matching TransitionRenderer.kt uType
    int64_t durationUs = 0;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;

    bool operator==(const NativeTransitionItem& other) const noexcept = default;
};

/**
 * Timeline overlay-lane Filter (`LayerType.FILTER`) or Visual Effect (`LayerType.EFFECT`) item.
 * Overrides per-clip filter/effect during `[timelineStartUs, timelineEndUs)` just like
 * `PreviewRenderer.resolveFilterAndEffectInto`.
 */
struct NativeOverlayEffectItem {
    int32_t itemId = 0;
    std::string stableKey;
    bool isEffect = false; // false = LayerType.FILTER, true = LayerType.EFFECT
    int32_t zIndex = 0;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    int32_t presetId = 0;
    float intensity = 1.0f;
    // Wave 2 (v5): Filter/Effect IN/OUT/LOOP animation curve
    NativeAnimationSpec animation;

    bool operator==(const NativeOverlayEffectItem& other) const noexcept = default;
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
    // Phase 3B (v4) Video PiP / Main clip mask, animations & keyframes
    NativeMaskSpec mask;
    NativeAnimationSpec animation;
    std::vector<NativeKeyframe> keyframes;
    // Feature Batch 2 (v6): Layer blend mode (0=Normal .. 7=SoftLight)
    int32_t blendMode = 0;

    [[nodiscard]] bool isFreezeFrame() const noexcept {
        return !isStill && timeMap.isFreezeAt(0);
    }

    [[nodiscard]] bool usesStaticTextureCache() const noexcept {
        return isStill || isFreezeFrame();
    }

    [[nodiscard]] bool hasSameMediaIdentity(const NativeVideoItem& other) const noexcept {
        return isMain == other.isMain &&
               isStill == other.isStill &&
               isFreezeFrame() == other.isFreezeFrame() &&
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
               effects == other.effects &&
               mask == other.mask &&
               animation == other.animation &&
               keyframes == other.keyframes &&
               blendMode == other.blendMode;
    }
};

/**
 * Phase 3B (v4) Graphic / Mosaic Overlay item representing TEXT, CAPTION, STICKER, IMAGE PiP,
 * or MOSAIC layers. Consumes 0 hardware video decoder slots (textures uploaded once on edit
 * into `NativeOverlayTextureCache`).
 */
struct NativeGraphicOverlayItem {
    static constexpr int32_t kKindText = 0;
    static constexpr int32_t kKindSticker = 1;
    static constexpr int32_t kKindImage = 2;
    static constexpr int32_t kKindMosaic = 3;

    int32_t itemId = 0;
    std::string stableKey; // matches OverlayItem.id (key in NativeOverlayTextureCache)
    int32_t layerKind = kKindText;
    int64_t contentHash = 0;
    int32_t zOrder = 0;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    int32_t intrinsicWidth = 0;
    int32_t intrinsicHeight = 0;
    NativeClipTransform transform;
    NativeMaskSpec mask;
    NativeChromaKeySpec chromaKey;
    NativeColorAdjust colorAdjust;
    NativeMosaicSpec mosaic;
    NativeAnimationSpec animation;
    std::vector<NativeKeyframe> keyframes;
    // Feature Batch 2 (v6): Layer blend mode (0=Normal .. 7=SoftLight)
    int32_t blendMode = 0;

    bool operator==(const NativeGraphicOverlayItem& other) const noexcept = default;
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
    // Wave 2 (v5): Audio overlay IN/OUT/LOOP gain envelope animation
    NativeAnimationSpec animation;

    bool operator==(const NativeAudioItem& other) const noexcept = default;
};

/**
 * Immutable versioned timeline snapshot pushed from Kotlin across the single JNI gateway.
 * Wire format is a compact little-endian direct ByteBuffer (magic 'FCSN', format v6; fully
 * backward compatible with v1, v2, v3, v4, and v5).
 */
struct NativeTimelineSnapshot {
    static constexpr uint32_t kWireMagic = 0x4E534346u; // 'FCSN' little-endian
    static constexpr uint32_t kWireFormatVersionV1 = 1u;
    static constexpr uint32_t kWireFormatVersionV2 = 2u;
    static constexpr uint32_t kWireFormatVersionV3 = 3u;
    static constexpr uint32_t kWireFormatVersionV4 = 4u;
    static constexpr uint32_t kWireFormatVersionV5 = 5u;
    static constexpr uint32_t kWireFormatVersion = 6u;

    uint64_t version = 0;
    int64_t totalDurationUs = 0;
    int32_t canvasWidth = 1080;
    int32_t canvasHeight = 1920;
    float canvasFps = 30.0f;

    std::vector<NativeVideoItem> mainClips;
    std::vector<NativeVideoItem> overlayClips;
    std::vector<NativeAudioItem> audioItems;
    std::vector<NativeTransitionItem> transitions;
    std::vector<NativeOverlayEffectItem> overlayEffects;
    std::vector<NativeGraphicOverlayItem> graphicOverlays;

    /** Parses a packed binary snapshot buffer produced by Kotlin `NativeTimelineSnapshotMapper`. */
    static bool deserialize(const uint8_t* data, size_t sizeBytes, NativeTimelineSnapshot& out);
};

} // namespace flowcut
