#pragma once

#include <cstdint>
#include <vector>

namespace flowcut {

/**
 * A single piecewise-constant speed or freeze-frame segment within a clip's local timeline.
 *
 * Parity contract with Kotlin `com.flowcut.app.core.time.TimeMap`:
 *  - Linear segment (`speedNum > 0`, `isFreeze == false`):
 *      timelineDurationUs = (sourceEndUs - sourceStartUs) * speedDen / speedNum
 *      sourceUs(localUs)  = sourceStartUs + (localUs * speedNum) / speedDen
 *  - Freeze segment (`speedNum == 0` or `isFreeze == true`):
 *      timelineDurationUs = (localTimelineEndUs - localTimelineStartUs), or (sourceEndUs - sourceStartUs)
 *      sourceUs(localUs)  = sourceStartUs (held constant across the entire interval)
 */
struct NativeTimeSegment {
    int64_t localTimelineStartUs = 0;
    int64_t localTimelineEndUs = 0;
    int64_t sourceStartUs = 0;
    int64_t sourceEndUs = 0;
    int32_t speedNum = 1;
    int32_t speedDen = 1;
    bool isFreeze = false;

    bool operator==(const NativeTimeSegment& other) const noexcept = default;

    [[nodiscard]] int64_t timelineDurationUs() const noexcept {
        return (localTimelineEndUs > localTimelineStartUs)
            ? (localTimelineEndUs - localTimelineStartUs)
            : 0;
    }

    [[nodiscard]] bool isFreezeSegment() const noexcept {
        return isFreeze || speedNum == 0;
    }
};

/**
 * Pure C++20 microsecond-accurate timelineUs <-> sourceUs mapping matching Kotlin `TimeMap`.
 * Supports constant speed, trim bounds, variable-speed segments, and freeze-frame hold intervals.
 */
class NativeTimeMap {
public:
    NativeTimeMap() = default;

    /**
     * Constructs a single-segment time map matching Kotlin `TimeMap(inUs, outUs, speedNum, speedDen)`.
     * Uses exact 128-bit intermediate integer arithmetic to avoid overflow while matching Kotlin integer division.
     */
    static NativeTimeMap fromLinear(
        int64_t sourceStartUs,
        int64_t sourceEndUs,
        int32_t speedNum = 1,
        int32_t speedDen = 1,
        bool isFreeze = false
    );

    /**
     * Constructs a multi-segment time map (variable speed and/or mid-clip freeze intervals).
     * Segments are normalized so `localTimelineStartUs`/`localTimelineEndUs` form contiguous intervals from 0.
     */
    static NativeTimeMap fromSegments(std::vector<NativeTimeSegment> segments);

    /** Total timeline duration of this clip in microseconds. */
    [[nodiscard]] int64_t timelineDurationUs() const noexcept { return totalTimelineDurationUs_; }

    /** Primary source trim-in timestamp in microseconds. */
    [[nodiscard]] int64_t sourceStartUs() const noexcept;

    /** Primary source trim-out timestamp in microseconds. */
    [[nodiscard]] int64_t sourceEndUs() const noexcept;

    /** Effective speed ratio (speedNum / speedDen) at localTimelineUs (0.0f when frozen). */
    [[nodiscard]] float effectiveSpeedAt(int64_t localTimelineUs) const noexcept;

    /** Primary segment speed numerator / denominator (matches Kotlin single-segment TimeMap). */
    [[nodiscard]] int32_t primarySpeedNum() const noexcept;
    [[nodiscard]] int32_t primarySpeedDen() const noexcept;

    /** True if the clip is holding a frozen frame at `localTimelineUs`. */
    [[nodiscard]] bool isFreezeAt(int64_t localTimelineUs) const noexcept;

    /**
     * Maps clip-local timeline timestamp (`localTimelineUs`) -> media source timestamp (`sourceUs`).
     * Negative inputs clamp to 0; inputs past `timelineDurationUs()` clamp to the clip's end source timestamp
     * unless `clampEnd == false`.
     */
    [[nodiscard]] int64_t timelineToSourceUs(
        int64_t localTimelineUs,
        bool clampEnd = true
    ) const noexcept;

    /**
     * Inverse mapping: maps a media `sourceUs` timestamp back to clip-local timeline microseconds.
     */
    [[nodiscard]] int64_t sourceToTimelineUs(int64_t sourceUs) const noexcept;

    [[nodiscard]] const std::vector<NativeTimeSegment>& segments() const noexcept { return segments_; }
    [[nodiscard]] bool empty() const noexcept { return segments_.empty(); }

    bool operator==(const NativeTimeMap& other) const noexcept = default;

private:
    static int64_t mulDivExact(int64_t value, int32_t num, int32_t den) noexcept;

    std::vector<NativeTimeSegment> segments_;
    int64_t totalTimelineDurationUs_ = 0;
};

} // namespace flowcut
