#pragma once

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "core/NativeTimelineSnapshot.h"

namespace flowcut {

enum class NativeClipDiffKind : int32_t {
    Unchanged = 0,
    Added = 1,
    Removed = 2,
    MediaChanged = 3,
    TransformOrParamsOnly = 4,
};

struct NativeClipDiffEntry {
    int32_t itemId = 0;
    std::string stableKey;
    bool isMain = false;
    NativeClipDiffKind kind = NativeClipDiffKind::Unchanged;
};

struct NativeSnapshotDiff {
    bool applied = false;
    uint64_t previousVersion = 0;
    uint64_t newVersion = 0;
    std::vector<NativeClipDiffEntry> videoChanges;
    bool audioTopologyChanged = false;
    bool transitionsChanged = false;
    bool overlayEffectsChanged = false;
    bool graphicOverlaysChanged = false;

    int32_t addedCount = 0;
    int32_t removedCount = 0;
    int32_t mediaChangedCount = 0;
    int32_t transformOrParamsOnlyCount = 0;

    /** True only when decoders must be spawned or torn down (Added / Removed / MediaChanged). */
    [[nodiscard]] bool hasStructuralDecoderChanges() const noexcept {
        return addedCount > 0 || removedCount > 0 || mediaChangedCount > 0;
    }
};

/**
 * Thread-safe holder of the active immutable [NativeTimelineSnapshot] with incremental diffing.
 * Enables zero-teardown in-place updates for trim, speed, transform, opacity, and filter edits.
 */
class NativeTimelineGraph {
public:
    NativeTimelineGraph() = default;

    /**
     * Atomically commits [next] if `next->version > current->version` (or if no snapshot exists).
     * Returns the incremental diff computed against the previously active snapshot.
     */
    NativeSnapshotDiff commitSnapshot(std::shared_ptr<const NativeTimelineSnapshot> next);

    /** Returns an immutable handle to the currently active snapshot (may be null before first commit). */
    [[nodiscard]] std::shared_ptr<const NativeTimelineSnapshot> currentSnapshot() const;

    /** Resets active snapshot to null (used on engine shutdown). */
    void clear();

    /** Pure deterministic diff function comparing [prev] (nullable) against [next]. */
    static NativeSnapshotDiff computeDiff(
        const NativeTimelineSnapshot* prev,
        const NativeTimelineSnapshot& next
    );

private:
    mutable std::mutex mutex_;
    std::shared_ptr<const NativeTimelineSnapshot> activeSnapshot_;
};

} // namespace flowcut
