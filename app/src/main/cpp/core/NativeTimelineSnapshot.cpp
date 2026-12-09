#include "core/NativeTimelineSnapshot.h"

#include <cstring>

namespace flowcut {
namespace {

constexpr uint32_t kMaxItemsPerSection = 4096u;
constexpr uint32_t kMaxSegmentsPerItem = 256u;
constexpr uint32_t kMaxStringBytes = 4096u;

class BinaryReader {
public:
    BinaryReader(const uint8_t* data, size_t size) noexcept
        : data_(data), size_(size), pos_(0) {}

    bool readU32(uint32_t& out) noexcept {
        if (size_ - pos_ < sizeof(uint32_t)) return false;
        std::memcpy(&out, data_ + pos_, sizeof(uint32_t));
        pos_ += sizeof(uint32_t);
        return true;
    }

    bool readI32(int32_t& out) noexcept {
        if (size_ - pos_ < sizeof(int32_t)) return false;
        std::memcpy(&out, data_ + pos_, sizeof(int32_t));
        pos_ += sizeof(int32_t);
        return true;
    }

    bool readU64(uint64_t& out) noexcept {
        if (size_ - pos_ < sizeof(uint64_t)) return false;
        std::memcpy(&out, data_ + pos_, sizeof(uint64_t));
        pos_ += sizeof(uint64_t);
        return true;
    }

    bool readI64(int64_t& out) noexcept {
        if (size_ - pos_ < sizeof(int64_t)) return false;
        std::memcpy(&out, data_ + pos_, sizeof(int64_t));
        pos_ += sizeof(int64_t);
        return true;
    }

    bool readF32(float& out) noexcept {
        if (size_ - pos_ < sizeof(float)) return false;
        std::memcpy(&out, data_ + pos_, sizeof(float));
        pos_ += sizeof(float);
        return true;
    }

    bool readU8(uint8_t& out) noexcept {
        if (size_ - pos_ < 1) return false;
        out = data_[pos_++];
        return true;
    }

    bool readString(std::string& out) {
        uint32_t len = 0;
        if (!readU32(len) || len > kMaxStringBytes || (size_ - pos_) < len) {
            return false;
        }
        out.assign(reinterpret_cast<const char*>(data_ + pos_), len);
        pos_ += len;
        return true;
    }

    bool readTimeMap(NativeTimeMap& out) {
        uint32_t segCount = 0;
        if (!readU32(segCount) || segCount > kMaxSegmentsPerItem) return false;
        if (segCount == 0) {
            out = NativeTimeMap{};
            return true;
        }
        std::vector<NativeTimeSegment> segs;
        segs.reserve(segCount);
        for (uint32_t i = 0; i < segCount; ++i) {
            NativeTimeSegment seg;
            uint8_t freezeByte = 0;
            if (!readI64(seg.localTimelineStartUs) ||
                !readI64(seg.localTimelineEndUs) ||
                !readI64(seg.sourceStartUs) ||
                !readI64(seg.sourceEndUs) ||
                !readI32(seg.speedNum) ||
                !readI32(seg.speedDen) ||
                !readU8(freezeByte)) {
                return false;
            }
            seg.isFreeze = (freezeByte != 0);
            segs.push_back(seg);
        }
        if (segs.size() == 1 && segs[0].localTimelineStartUs == 0 && segs[0].localTimelineEndUs <= 0) {
            out = NativeTimeMap::fromLinear(
                segs[0].sourceStartUs,
                segs[0].sourceEndUs,
                segs[0].speedNum,
                segs[0].speedDen,
                segs[0].isFreeze
            );
        } else {
            out = NativeTimeMap::fromSegments(std::move(segs));
        }
        return true;
    }

    bool readVideoItem(NativeVideoItem& item) {
        uint8_t isMainByte = 0;
        uint8_t isStillByte = 0;
        uint8_t visibleByte = 0;
        if (!readI32(item.itemId) ||
            !readString(item.stableKey) ||
            !readString(item.mediaUri) ||
            !readU8(isMainByte) ||
            !readI32(item.zOrder) ||
            !readI64(item.timelineStartUs) ||
            !readI64(item.timelineEndUs) ||
            !readTimeMap(item.timeMap) ||
            !readI32(item.displayWidth) ||
            !readI32(item.displayHeight) ||
            !readI32(item.rotation) ||
            !readI32(item.frameRate) ||
            !readU8(isStillByte) ||
            !readF32(item.transform.centerX) ||
            !readF32(item.transform.centerY) ||
            !readF32(item.transform.scaleX) ||
            !readF32(item.transform.scaleY) ||
            !readF32(item.transform.rotationRad) ||
            !readF32(item.transform.cropL) ||
            !readF32(item.transform.cropT) ||
            !readF32(item.transform.cropR) ||
            !readF32(item.transform.cropB) ||
            !readF32(item.transform.opacity) ||
            !readU8(visibleByte) ||
            !readI32(item.effects.filterPresetId) ||
            !readF32(item.effects.filterIntensity) ||
            !readI32(item.effects.effectPresetId) ||
            !readF32(item.effects.effectIntensity) ||
            !readF32(item.effects.brightness) ||
            !readF32(item.effects.contrast) ||
            !readF32(item.effects.saturation)) {
            return false;
        }
        item.isMain = (isMainByte != 0);
        item.isStill = (isStillByte != 0);
        item.transform.visible = (visibleByte != 0);
        return true;
    }

    bool readAudioItem(NativeAudioItem& item, uint32_t formatVersion) {
        uint8_t mutedByte = 0;
        if (!readI32(item.itemId) ||
            !readString(item.stableKey) ||
            !readString(item.mediaUri) ||
            !readI64(item.timelineStartUs) ||
            !readI64(item.timelineEndUs) ||
            !readTimeMap(item.timeMap) ||
            !readF32(item.volume) ||
            !readU8(mutedByte) ||
            !readI64(item.fadeInUs) ||
            !readI64(item.fadeOutUs)) {
            return false;
        }
        item.muted = (mutedByte != 0);
        if (formatVersion >= NativeTimelineSnapshot::kWireFormatVersion) {
            if (!readI32(item.trackKind)) return false;
        } else {
            item.trackKind = NativeAudioItem::kTrackKindMain;
        }
        return true;
    }

    bool readTransitionItem(NativeTransitionItem& item) {
        return readI32(item.junctionIndex) &&
               readI32(item.typeGlId) &&
               readI64(item.durationUs) &&
               readI64(item.timelineStartUs) &&
               readI64(item.timelineEndUs);
    }

private:
    const uint8_t* data_;
    size_t size_;
    size_t pos_;
};

} // namespace

bool NativeTimelineSnapshot::deserialize(const uint8_t* data, size_t sizeBytes, NativeTimelineSnapshot& out) {
    if (data == nullptr || sizeBytes < 32) return false;

    BinaryReader reader(data, sizeBytes);
    uint32_t magic = 0;
    uint32_t formatVer = 0;
    if (!reader.readU32(magic) || magic != kWireMagic) return false;
    if (!reader.readU32(formatVer) ||
        (formatVer != kWireFormatVersionV1 && formatVer != kWireFormatVersion)) {
        return false;
    }

    NativeTimelineSnapshot parsed;
    uint32_t mainCount = 0;
    uint32_t overlayCount = 0;
    uint32_t audioCount = 0;
    uint32_t transitionCount = 0;

    if (!reader.readU64(parsed.version) ||
        !reader.readI64(parsed.totalDurationUs) ||
        !reader.readI32(parsed.canvasWidth) ||
        !reader.readI32(parsed.canvasHeight) ||
        !reader.readF32(parsed.canvasFps) ||
        !reader.readU32(mainCount) ||
        !reader.readU32(overlayCount) ||
        !reader.readU32(audioCount) ||
        !reader.readU32(transitionCount)) {
        return false;
    }

    if (mainCount > kMaxItemsPerSection ||
        overlayCount > kMaxItemsPerSection ||
        audioCount > kMaxItemsPerSection ||
        transitionCount > kMaxItemsPerSection) {
        return false;
    }

    parsed.mainClips.reserve(mainCount);
    for (uint32_t i = 0; i < mainCount; ++i) {
        NativeVideoItem item;
        if (!reader.readVideoItem(item)) return false;
        parsed.mainClips.push_back(std::move(item));
    }

    parsed.overlayClips.reserve(overlayCount);
    for (uint32_t i = 0; i < overlayCount; ++i) {
        NativeVideoItem item;
        if (!reader.readVideoItem(item)) return false;
        parsed.overlayClips.push_back(std::move(item));
    }

    parsed.audioItems.reserve(audioCount);
    for (uint32_t i = 0; i < audioCount; ++i) {
        NativeAudioItem item;
        if (!reader.readAudioItem(item, formatVer)) return false;
        parsed.audioItems.push_back(std::move(item));
    }

    parsed.transitions.reserve(transitionCount);
    for (uint32_t i = 0; i < transitionCount; ++i) {
        NativeTransitionItem item;
        if (!reader.readTransitionItem(item)) return false;
        parsed.transitions.push_back(item);
    }

    out = std::move(parsed);
    return true;
}

} // namespace flowcut
