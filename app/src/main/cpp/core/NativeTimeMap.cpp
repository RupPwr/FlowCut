#include "core/NativeTimeMap.h"

#include <algorithm>

namespace flowcut {

int64_t NativeTimeMap::mulDivExact(int64_t value, int32_t num, int32_t den) noexcept {
    if (den <= 0 || num == 0 || value == 0) return 0;
#if defined(__SIZEOF_INT128__)
    const __int128 prod = static_cast<__int128>(value) * static_cast<__int128>(num);
    return static_cast<int64_t>(prod / static_cast<__int128>(den));
#else
    const int64_t d = static_cast<int64_t>(den);
    const int64_t n = static_cast<int64_t>(num);
    const int64_t q = value / d;
    const int64_t r = value % d;
    return q * n + (r * n) / d;
#endif
}

NativeTimeMap NativeTimeMap::fromLinear(
    int64_t sourceStartUs,
    int64_t sourceEndUs,
    int32_t speedNum,
    int32_t speedDen,
    bool isFreeze
) {
    const int64_t safeIn = std::max<int64_t>(0, sourceStartUs);
    const int64_t safeOut = std::max<int64_t>(safeIn, sourceEndUs);
    const int32_t safeNum = std::max<int32_t>(0, speedNum);
    const int32_t safeDen = std::max<int32_t>(1, speedDen);
    const bool freeze = isFreeze || (safeNum == 0);

    const int64_t span = safeOut - safeIn;
    const int64_t timelineDur = freeze ? span : mulDivExact(span, safeDen, safeNum);

    NativeTimeSegment seg;
    seg.localTimelineStartUs = 0;
    seg.localTimelineEndUs = std::max<int64_t>(0, timelineDur);
    seg.sourceStartUs = safeIn;
    seg.sourceEndUs = safeOut;
    seg.speedNum = freeze ? 0 : safeNum;
    seg.speedDen = safeDen;
    seg.isFreeze = freeze;

    NativeTimeMap map;
    map.segments_.push_back(seg);
    map.totalTimelineDurationUs_ = seg.localTimelineEndUs;
    return map;
}

NativeTimeMap NativeTimeMap::fromSegments(std::vector<NativeTimeSegment> segments) {
    NativeTimeMap map;
    int64_t cursorUs = 0;
    map.segments_.reserve(segments.size());

    for (auto seg : segments) {
        seg.sourceStartUs = std::max<int64_t>(0, seg.sourceStartUs);
        seg.sourceEndUs = std::max<int64_t>(seg.sourceStartUs, seg.sourceEndUs);
        seg.speedNum = std::max<int32_t>(0, seg.speedNum);
        seg.speedDen = std::max<int32_t>(1, seg.speedDen);
        seg.isFreeze = seg.isFreeze || (seg.speedNum == 0);
        if (seg.isFreeze) {
            seg.speedNum = 0;
        }

        int64_t segTimelineDur = seg.localTimelineEndUs - seg.localTimelineStartUs;
        if (segTimelineDur <= 0) {
            const int64_t srcSpan = seg.sourceEndUs - seg.sourceStartUs;
            segTimelineDur = seg.isFreeze ? srcSpan : mulDivExact(srcSpan, seg.speedDen, seg.speedNum);
        }
        segTimelineDur = std::max<int64_t>(0, segTimelineDur);

        seg.localTimelineStartUs = cursorUs;
        seg.localTimelineEndUs = cursorUs + segTimelineDur;
        cursorUs = seg.localTimelineEndUs;
        map.segments_.push_back(seg);
    }

    map.totalTimelineDurationUs_ = cursorUs;
    return map;
}

int64_t NativeTimeMap::sourceStartUs() const noexcept {
    return segments_.empty() ? 0 : segments_.front().sourceStartUs;
}

int64_t NativeTimeMap::sourceEndUs() const noexcept {
    return segments_.empty() ? 0 : segments_.back().sourceEndUs;
}

int32_t NativeTimeMap::primarySpeedNum() const noexcept {
    return segments_.empty() ? 1 : segments_.front().speedNum;
}

int32_t NativeTimeMap::primarySpeedDen() const noexcept {
    return segments_.empty() ? 1 : segments_.front().speedDen;
}

float NativeTimeMap::effectiveSpeedAt(int64_t localTimelineUs) const noexcept {
    if (segments_.empty()) return 1.0f;
    const int64_t clamped = std::clamp<int64_t>(localTimelineUs, 0, totalTimelineDurationUs_);
    for (const auto& seg : segments_) {
        if (clamped < seg.localTimelineEndUs || &seg == &segments_.back()) {
            if (seg.isFreezeSegment()) return 0.0f;
            return static_cast<float>(seg.speedNum) / static_cast<float>(seg.speedDen);
        }
    }
    return 1.0f;
}

bool NativeTimeMap::isFreezeAt(int64_t localTimelineUs) const noexcept {
    if (segments_.empty()) return false;
    const int64_t clamped = std::clamp<int64_t>(localTimelineUs, 0, totalTimelineDurationUs_);
    for (const auto& seg : segments_) {
        if (clamped < seg.localTimelineEndUs || &seg == &segments_.back()) {
            return seg.isFreezeSegment();
        }
    }
    return false;
}

int64_t NativeTimeMap::timelineToSourceUs(int64_t localTimelineUs, bool clampEnd) const noexcept {
    if (segments_.empty()) {
        return std::max<int64_t>(0, localTimelineUs);
    }

    const int64_t safeLocal = std::max<int64_t>(0, localTimelineUs);
    const int64_t queryLocal = clampEnd
        ? std::min<int64_t>(safeLocal, totalTimelineDurationUs_)
        : safeLocal;

    for (size_t i = 0; i < segments_.size(); ++i) {
        const auto& seg = segments_[i];
        const bool isLast = (i + 1 == segments_.size());
        if (queryLocal < seg.localTimelineEndUs || isLast) {
            if (seg.isFreezeSegment()) {
                return seg.sourceStartUs;
            }
            const int64_t offsetInSeg = std::max<int64_t>(0, queryLocal - seg.localTimelineStartUs);
            const int64_t rawSource = seg.sourceStartUs + mulDivExact(offsetInSeg, seg.speedNum, seg.speedDen);
            if (clampEnd && seg.sourceEndUs > seg.sourceStartUs) {
                return std::min<int64_t>(rawSource, seg.sourceEndUs);
            }
            return rawSource;
        }
    }

    return segments_.back().sourceStartUs;
}

int64_t NativeTimeMap::sourceToTimelineUs(int64_t sourceUs) const noexcept {
    if (segments_.empty()) {
        return std::max<int64_t>(0, sourceUs);
    }
    const int64_t safeSource = std::max<int64_t>(0, sourceUs);

    for (size_t i = 0; i < segments_.size(); ++i) {
        const auto& seg = segments_[i];
        if (seg.isFreezeSegment()) {
            if (safeSource == seg.sourceStartUs) {
                return seg.localTimelineStartUs;
            }
            continue;
        }
        if (safeSource <= seg.sourceStartUs) {
            return seg.localTimelineStartUs;
        }
        if (safeSource <= seg.sourceEndUs) {
            const int64_t deltaSrc = safeSource - seg.sourceStartUs;
            const int64_t deltaTimeline = mulDivExact(deltaSrc, seg.speedDen, seg.speedNum);
            return std::min<int64_t>(seg.localTimelineStartUs + deltaTimeline, seg.localTimelineEndUs);
        }
    }

    return totalTimelineDurationUs_;
}

} // namespace flowcut
