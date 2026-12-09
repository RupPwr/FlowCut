#include "core/NativeTimelineGraph.h"

#include <unordered_map>

namespace flowcut {
namespace {

std::string makeLookupKey(const NativeVideoItem& item) {
    if (!item.stableKey.empty()) {
        return (item.isMain ? "M:" : "O:") + item.stableKey;
    }
    return (item.isMain ? "M#" : "O#") + std::to_string(item.itemId);
}

void collectVideoItems(
    const NativeTimelineSnapshot& snap,
    std::unordered_map<std::string, const NativeVideoItem*>& outMap,
    std::vector<std::string>& outOrder
) {
    outMap.reserve(snap.mainClips.size() + snap.overlayClips.size());
    outOrder.reserve(snap.mainClips.size() + snap.overlayClips.size());
    for (const auto& clip : snap.mainClips) {
        std::string key = makeLookupKey(clip);
        if (outMap.emplace(key, &clip).second) {
            outOrder.push_back(std::move(key));
        }
    }
    for (const auto& ov : snap.overlayClips) {
        std::string key = makeLookupKey(ov);
        if (outMap.emplace(key, &ov).second) {
            outOrder.push_back(std::move(key));
        }
    }
}

bool audioListEquals(
    const std::vector<NativeAudioItem>& a,
    const std::vector<NativeAudioItem>& b
) {
    return a == b;
}

} // namespace

NativeSnapshotDiff NativeTimelineGraph::computeDiff(
    const NativeTimelineSnapshot* prev,
    const NativeTimelineSnapshot& next
) {
    NativeSnapshotDiff diff;
    diff.applied = true;
    diff.previousVersion = (prev != nullptr) ? prev->version : 0;
    diff.newVersion = next.version;

    std::unordered_map<std::string, const NativeVideoItem*> prevMap;
    std::vector<std::string> prevOrder;
    if (prev != nullptr) {
        collectVideoItems(*prev, prevMap, prevOrder);
    }

    std::unordered_map<std::string, const NativeVideoItem*> nextMap;
    std::vector<std::string> nextOrder;
    collectVideoItems(next, nextMap, nextOrder);

    // 1) Removed items (present in prev, absent in next)
    for (const auto& key : prevOrder) {
        if (nextMap.find(key) == nextMap.end()) {
            const NativeVideoItem* item = prevMap[key];
            NativeClipDiffEntry entry;
            entry.itemId = item->itemId;
            entry.stableKey = item->stableKey;
            entry.isMain = item->isMain;
            entry.kind = NativeClipDiffKind::Removed;
            diff.videoChanges.push_back(std::move(entry));
            ++diff.removedCount;
        }
    }

    // 2) Added, MediaChanged, TransformOrParamsOnly, or Unchanged items
    for (const auto& key : nextOrder) {
        const NativeVideoItem* nextItem = nextMap[key];
        auto prevIt = prevMap.find(key);
        if (prevIt == prevMap.end()) {
            NativeClipDiffEntry entry;
            entry.itemId = nextItem->itemId;
            entry.stableKey = nextItem->stableKey;
            entry.isMain = nextItem->isMain;
            entry.kind = NativeClipDiffKind::Added;
            diff.videoChanges.push_back(std::move(entry));
            ++diff.addedCount;
            continue;
        }

        const NativeVideoItem* prevItem = prevIt->second;
        if (!prevItem->hasSameMediaIdentity(*nextItem)) {
            NativeClipDiffEntry entry;
            entry.itemId = nextItem->itemId;
            entry.stableKey = nextItem->stableKey;
            entry.isMain = nextItem->isMain;
            entry.kind = NativeClipDiffKind::MediaChanged;
            diff.videoChanges.push_back(std::move(entry));
            ++diff.mediaChangedCount;
        } else if (!prevItem->hasSameTimingOrParams(*nextItem)) {
            NativeClipDiffEntry entry;
            entry.itemId = nextItem->itemId;
            entry.stableKey = nextItem->stableKey;
            entry.isMain = nextItem->isMain;
            entry.kind = NativeClipDiffKind::TransformOrParamsOnly;
            diff.videoChanges.push_back(std::move(entry));
            ++diff.transformOrParamsOnlyCount;
        }
    }

    diff.audioTopologyChanged = (prev == nullptr)
        ? !next.audioItems.empty()
        : !audioListEquals(prev->audioItems, next.audioItems);

    diff.transitionsChanged = (prev == nullptr)
        ? !next.transitions.empty()
        : (prev->transitions != next.transitions);

    diff.overlayEffectsChanged = (prev == nullptr)
        ? !next.overlayEffects.empty()
        : (prev->overlayEffects != next.overlayEffects);

    diff.graphicOverlaysChanged = (prev == nullptr)
        ? !next.graphicOverlays.empty()
        : (prev->graphicOverlays != next.graphicOverlays);

    return diff;
}

NativeSnapshotDiff NativeTimelineGraph::commitSnapshot(
    std::shared_ptr<const NativeTimelineSnapshot> next
) {
    NativeSnapshotDiff diff;
    if (!next) return diff;

    std::lock_guard<std::mutex> lock(mutex_);
    if (activeSnapshot_ != nullptr && next->version > 0 && next->version <= activeSnapshot_->version) {
        diff.applied = false;
        diff.previousVersion = activeSnapshot_->version;
        diff.newVersion = activeSnapshot_->version;
        return diff;
    }

    diff = computeDiff(activeSnapshot_.get(), *next);
    activeSnapshot_ = std::move(next);
    return diff;
}

std::shared_ptr<const NativeTimelineSnapshot> NativeTimelineGraph::currentSnapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return activeSnapshot_;
}

void NativeTimelineGraph::clear() {
    std::lock_guard<std::mutex> lock(mutex_);
    activeSnapshot_.reset();
}

} // namespace flowcut
