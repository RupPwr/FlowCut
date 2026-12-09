#include "video/NativeDecoderPool.h"

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <unordered_set>
#include <vector>

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutNativeDiag";

const char* modeShortName(NativeDecodeMode mode) noexcept {
    switch (mode) {
        case NativeDecodeMode::HW_MEDIACODEC: return "HW";
        case NativeDecodeMode::SW_FFMPEG: return "SW_FF";
        case NativeDecodeMode::SW_MEDIACODEC: return "SW_MC";
        default: return "NONE";
    }
}

bool overlapsVisibleWindow(const NativeVideoLayerSpec& spec, int64_t windowStartUs, int64_t windowEndUs) {
    return spec.timelineEndUs >= windowStartUs && spec.timelineStartUs <= windowEndUs;
}

} // namespace

NativeDecoderPool::NativeDecoderPool(const NativeMasterClock& masterClock)
    : masterClock_(masterClock) {}

NativeDecoderPool::~NativeDecoderPool() {
    releaseAll();
}

void NativeDecoderPool::configure(int32_t maxHardwareDecoders) {
    std::lock_guard<std::mutex> lock(poolMutex_);
    maxHardwareDecoders_ = std::max<int32_t>(0, maxHardwareDecoders);
    reconcileWindowLocked(lastWindowTimelineUs_);
}

bool NativeDecoderPool::attachLayer(const NativeVideoLayerSpec& spec, ANativeWindow* window) {
    if (!spec.isValid() || window == nullptr) {
        return false;
    }

    const int dupFd = ::dup(spec.fd);
    if (dupFd < 0) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "dup(fd) failed while attaching layerId=%d", spec.layerId);
        return false;
    }

    ANativeWindow_acquire(window);

    std::lock_guard<std::mutex> lock(poolMutex_);

    // Detach any pre-existing decoder & resources for this layerId first.
    auto activeIt = activeDecoders_.find(spec.layerId);
    if (activeIt != activeDecoders_.end()) {
        activeIt->second->stopAndRelease();
        activeDecoders_.erase(activeIt);
    }
    auto regIt = registeredLayers_.find(spec.layerId);
    if (regIt != registeredLayers_.end()) {
        releaseRegisteredLayerResources(regIt->second);
        registeredLayers_.erase(regIt);
    }

    RegisteredLayer entry;
    entry.spec = spec;
    entry.spec.fd = dupFd;
    entry.ownedFd = dupFd;
    entry.window = window;
    registeredLayers_.emplace(spec.layerId, entry);

    const int64_t currentUs = masterClock_.getCurrentTimelineUs();
    lastWindowTimelineUs_ = currentUs;
    reconcileWindowLocked(currentUs);
    return true;
}

void NativeDecoderPool::detachLayer(int32_t layerId) {
    std::lock_guard<std::mutex> lock(poolMutex_);

    auto activeIt = activeDecoders_.find(layerId);
    if (activeIt != activeDecoders_.end()) {
        activeIt->second->stopAndRelease();
        activeDecoders_.erase(activeIt);
    }

    auto regIt = registeredLayers_.find(layerId);
    if (regIt != registeredLayers_.end()) {
        releaseRegisteredLayerResources(regIt->second);
        registeredLayers_.erase(regIt);
    }

    reconcileWindowLocked(lastWindowTimelineUs_);
}

bool NativeDecoderPool::updateLayerTiming(
    int32_t layerId,
    int64_t timelineStartUs,
    int64_t timelineEndUs,
    const NativeTimeMap& timeMap,
    int32_t zOrder
) {
    std::lock_guard<std::mutex> lock(poolMutex_);
    auto regIt = registeredLayers_.find(layerId);
    if (regIt == registeredLayers_.end()) {
        return false;
    }

    regIt->second.spec.timelineStartUs = std::max<int64_t>(0, timelineStartUs);
    regIt->second.spec.timelineEndUs = std::max<int64_t>(regIt->second.spec.timelineStartUs + 1, timelineEndUs);
    regIt->second.spec.sourceInUs = std::max<int64_t>(0, timeMap.sourceStartUs());
    regIt->second.spec.zOrder = zOrder;
    const float speed = timeMap.effectiveSpeedAt(0);
    regIt->second.spec.playbackRate = (speed > 0.001f) ? speed : 1.0f;

    auto activeIt = activeDecoders_.find(layerId);
    if (activeIt != activeDecoders_.end() && activeIt->second) {
        activeIt->second->updateTimingSpec(
            regIt->second.spec.timelineStartUs,
            regIt->second.spec.timelineEndUs,
            timeMap
        );
    }

    reconcileWindowLocked(lastWindowTimelineUs_);
    return true;
}

void NativeDecoderPool::updateTimelineWindow(int64_t currentTimelineUs) {
    std::lock_guard<std::mutex> lock(poolMutex_);
    lastWindowTimelineUs_ = std::max<int64_t>(0, currentTimelineUs);
    reconcileWindowLocked(lastWindowTimelineUs_);
}

void NativeDecoderPool::notifyPlaybackStateChanged() {
    std::lock_guard<std::mutex> lock(poolMutex_);
    for (auto& kv : activeDecoders_) {
        if (kv.second) kv.second->notifyWake();
    }
}

void NativeDecoderPool::notifySeek() {
    std::lock_guard<std::mutex> lock(poolMutex_);
    const int64_t currentUs = masterClock_.getCurrentTimelineUs();
    lastWindowTimelineUs_ = currentUs;
    reconcileWindowLocked(currentUs);
    for (auto& kv : activeDecoders_) {
        if (kv.second) kv.second->notifySeek();
    }
}

NativeLayerStats NativeDecoderPool::getLayerStats(int32_t layerId) const {
    std::lock_guard<std::mutex> lock(poolMutex_);
    auto it = activeDecoders_.find(layerId);
    if (it == activeDecoders_.end() || !it->second) {
        return NativeLayerStats{};
    }
    return it->second->getStats();
}

std::string NativeDecoderPool::formatHeartbeatSummary() const {
    std::lock_guard<std::mutex> lock(poolMutex_);
    int64_t mainPtsUs = -1;
    int64_t totalDropped = 0;
    std::string modes;
    for (const auto& kv : activeDecoders_) {
        if (!kv.second) continue;
        const NativeLayerStats s = kv.second->getStats();
        totalDropped += s.droppedFrames;
        const auto regIt = registeredLayers_.find(kv.first);
        const bool isMain = (regIt != registeredLayers_.end() && regIt->second.spec.isMain);
        if (isMain) {
            mainPtsUs = s.lastPtsUs;
        }
        if (!modes.empty()) modes += ",";
        modes += (isMain ? "M:" : "P:");
        modes += modeShortName(s.activeMode);
    }
    if (modes.empty()) modes = "none";
    return "slot0Pts=" + std::to_string(mainPtsUs) +
           " modes=[" + modes + "] dropped=" + std::to_string(totalDropped);
}

void NativeDecoderPool::releaseAll() {
    std::lock_guard<std::mutex> lock(poolMutex_);
    for (auto& kv : activeDecoders_) {
        if (kv.second) kv.second->stopAndRelease();
    }
    activeDecoders_.clear();

    for (auto& kv : registeredLayers_) {
        releaseRegisteredLayerResources(kv.second);
    }
    registeredLayers_.clear();
}

void NativeDecoderPool::releaseRegisteredLayerResources(RegisteredLayer& layer) {
    if (layer.window != nullptr) {
        ANativeWindow_release(layer.window);
        layer.window = nullptr;
    }
    if (layer.ownedFd >= 0) {
        ::close(layer.ownedFd);
        layer.ownedFd = -1;
    }
    layer.spec.fd = -1;
}

void NativeDecoderPool::reconcileWindowLocked(int64_t currentTimelineUs) {
    const int64_t windowStartUs = std::max<int64_t>(0, currentTimelineUs - video_policy::kWindowBehindUs);
    const int64_t windowEndUs = currentTimelineUs + video_policy::kWindowAheadUs;

    std::vector<const RegisteredLayer*> mainCandidates;
    std::vector<const RegisteredLayer*> pipCandidates;
    mainCandidates.reserve(4);
    pipCandidates.reserve(registeredLayers_.size());

    for (const auto& kv : registeredLayers_) {
        const RegisteredLayer& layer = kv.second;
        if (!overlapsVisibleWindow(layer.spec, windowStartUs, windowEndUs)) {
            continue;
        }
        if (layer.spec.isMain) {
            mainCandidates.push_back(&layer);
        } else {
            pipCandidates.push_back(&layer);
        }
    }

    // Select at most 1 Main layer: prefer active spanning playhead, else earliest upcoming.
    const RegisteredLayer* selectedMain = nullptr;
    if (!mainCandidates.empty()) {
        std::sort(mainCandidates.begin(), mainCandidates.end(),
                  [currentTimelineUs](const RegisteredLayer* a, const RegisteredLayer* b) {
                      const bool aLive = (a->spec.timelineStartUs <= currentTimelineUs &&
                                          a->spec.timelineEndUs >= currentTimelineUs);
                      const bool bLive = (b->spec.timelineStartUs <= currentTimelineUs &&
                                          b->spec.timelineEndUs >= currentTimelineUs);
                      if (aLive != bLive) return aLive;
                      if (a->spec.timelineStartUs != b->spec.timelineStartUs) {
                          return a->spec.timelineStartUs < b->spec.timelineStartUs;
                      }
                      return a->spec.layerId < b->spec.layerId;
                  });
        selectedMain = mainCandidates.front();
    }

    // Select up to 4 visible PiP layers ordered by z-order (deterministic tie-break).
    std::sort(pipCandidates.begin(), pipCandidates.end(),
              [](const RegisteredLayer* a, const RegisteredLayer* b) {
                  if (a->spec.zOrder != b->spec.zOrder) {
                      return a->spec.zOrder < b->spec.zOrder;
                  }
                  if (a->spec.timelineStartUs != b->spec.timelineStartUs) {
                      return a->spec.timelineStartUs < b->spec.timelineStartUs;
                  }
                  return a->spec.layerId < b->spec.layerId;
              });
    if (pipCandidates.size() > static_cast<size_t>(video_policy::kMaxActivePipDecoders)) {
        pipCandidates.resize(static_cast<size_t>(video_policy::kMaxActivePipDecoders));
    }

    // Priority list: Main first, then visible PiPs in z-order (max 5 total).
    std::vector<const RegisteredLayer*> desired;
    desired.reserve(video_policy::kMaxActiveDecoders);
    std::unordered_set<int32_t> desiredIds;
    if (selectedMain != nullptr) {
        desired.push_back(selectedMain);
        desiredIds.insert(selectedMain->spec.layerId);
    }
    for (const RegisteredLayer* pip : pipCandidates) {
        desired.push_back(pip);
        desiredIds.insert(pip->spec.layerId);
    }

    // 1) Immediately evict decoders outside the visible window or cap to free VPU slots first.
    for (auto it = activeDecoders_.begin(); it != activeDecoders_.end();) {
        if (desiredIds.find(it->first) == desiredIds.end()) {
            if (it->second) it->second->stopAndRelease();
            it = activeDecoders_.erase(it);
        } else {
            ++it;
        }
    }

    // 2) Count currently occupied HW decoder slots among retained decoders.
    int32_t hwSlotsUsed = 0;
    for (const auto& kv : activeDecoders_) {
        if (kv.second && kv.second->isUsingHardware()) {
            ++hwSlotsUsed;
        }
    }

    // 3) If Main is newly admitted and wants HW, ensure Main receives HW priority by reclaiming
    //    a HW slot from the lowest-priority PiP if the HW budget is currently saturated.
    if (selectedMain != nullptr &&
        !selectedMain->spec.preferSoftwareDecode &&
        maxHardwareDecoders_ > 0 &&
        activeDecoders_.find(selectedMain->spec.layerId) == activeDecoders_.end() &&
        hwSlotsUsed >= maxHardwareDecoders_) {
        for (auto it = pipCandidates.rbegin(); it != pipCandidates.rend(); ++it) {
            const int32_t pipId = (*it)->spec.layerId;
            auto decIt = activeDecoders_.find(pipId);
            if (decIt != activeDecoders_.end() && decIt->second && decIt->second->isUsingHardware()) {
                decIt->second->stopAndRelease();
                activeDecoders_.erase(decIt);
                --hwSlotsUsed;
                break;
            }
        }
    }

    // 4) Spawn any newly admitted layers; overflow silently spills to SW fallback without hiding.
    for (const RegisteredLayer* layer : desired) {
        if (activeDecoders_.find(layer->spec.layerId) != activeDecoders_.end()) {
            continue;
        }

        const bool wantHw = !layer->spec.preferSoftwareDecode && (hwSlotsUsed < maxHardwareDecoders_);
        const bool forceSoftware = !wantHw;

        auto decoder = std::make_unique<NativeVideoTrackDecoder>(
            layer->spec,
            layer->window,
            masterClock_,
            forceSoftware
        );
        if (decoder->start()) {
            if (wantHw) {
                ++hwSlotsUsed;
            }
            activeDecoders_.emplace(layer->spec.layerId, std::move(decoder));
        }
    }
}

} // namespace flowcut
