#include "video/NativeDecoderPool.h"

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <unordered_set>
#include <utility>
#include <vector>

#include "codec/NativeDeviceQuirkRegistry.h"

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
    drainTeardownWorkerForShutdown();
}

void NativeDecoderPool::ensureTeardownWorkerStarted() {
    std::lock_guard<std::mutex> lock(teardownMutex_);
    if (teardownWorkerStarted_ || teardownStop_) return;
    teardownWorkerStarted_ = true;
    teardownThread_ = std::thread(&NativeDecoderPool::teardownWorkerLoop, this);
}

void NativeDecoderPool::teardownWorkerLoop() {
    while (true) {
        std::unique_ptr<NativeVideoTrackDecoder> victim;
        ANativeWindow* victimWindow = nullptr;
        {
            std::unique_lock<std::mutex> lock(teardownMutex_);
            teardownCv_.wait(lock, [this]() {
                return teardownStop_ || !teardownQueue_.empty();
            });
            if (teardownQueue_.empty()) {
                if (teardownStop_) break;
                continue;
            }
            victim = std::move(teardownQueue_.front());
            teardownQueue_.pop_front();
            victimWindow = victim ? victim->targetWindow() : nullptr;
        }

        if (victim) {
            victim->stopAndRelease();
            victim.reset();
        }

        if (victimWindow != nullptr) {
            bool windowCleared = false;
            std::function<void()> wakeCb;
            {
                std::lock_guard<std::mutex> lock(teardownMutex_);
                auto it = retiringWindows_.find(victimWindow);
                if (it != retiringWindows_.end()) {
                    if (--it->second <= 0) {
                        retiringWindows_.erase(it);
                        windowCleared = true;
                    }
                }
                if (windowCleared) {
                    wakeCb = retireWakeCallback_;
                }
            }
            teardownDoneCv_.notify_all();
            if (windowCleared && wakeCb) {
                wakeCb();
            }
        }
    }
}

void NativeDecoderPool::drainTeardownWorkerForShutdown() {
    std::thread toJoin;
    {
        std::lock_guard<std::mutex> lock(teardownMutex_);
        teardownStop_ = true;
        if (teardownThread_.joinable()) {
            toJoin = std::move(teardownThread_);
        }
        teardownWorkerStarted_ = false;
    }
    teardownCv_.notify_all();
    teardownDoneCv_.notify_all();
    if (toJoin.joinable()) {
        toJoin.join();
    }
    std::lock_guard<std::mutex> lock(teardownMutex_);
    teardownQueue_.clear();
    retiringWindows_.clear();
}

bool NativeDecoderPool::isWindowRetiring(ANativeWindow* window) const {
    if (window == nullptr) return false;
    std::lock_guard<std::mutex> lock(teardownMutex_);
    auto it = retiringWindows_.find(window);
    return it != retiringWindows_.end() && it->second > 0;
}

bool NativeDecoderPool::waitForWindowNotRetiring(ANativeWindow* window, int64_t timeoutMs) {
    if (window == nullptr || timeoutMs <= 0) return !isWindowRetiring(window);
    std::unique_lock<std::mutex> lock(teardownMutex_);
    return teardownDoneCv_.wait_for(lock, std::chrono::milliseconds(timeoutMs), [&]() {
        if (teardownStop_) return true;
        auto it = retiringWindows_.find(window);
        return it == retiringWindows_.end() || it->second <= 0;
    });
}

int32_t NativeDecoderPool::resolveSlotForLayer(const NativeVideoLayerSpec& spec) noexcept {
    if (spec.slotIndex >= 0 && spec.slotIndex < video_policy::kTotalSurfaceSlots) {
        return spec.slotIndex;
    }
    return spec.isMain ? video_policy::kMainSlotA : -1;
}

void NativeDecoderPool::configure(int32_t maxHardwareDecoders) {
    std::lock_guard<std::mutex> lock(poolMutex_);
    maxHardwareDecoders_ = std::max<int32_t>(0, maxHardwareDecoders);
    reconcileWindowLocked(lastWindowTimelineUs_);
}

void NativeDecoderPool::setSwDecodeTier(NativePerformanceTier tier, int32_t activePreviewCapPx) {
    swTier_.store(static_cast<int32_t>(tier), std::memory_order_release);
    swActivePreviewCapPx_.store(std::clamp<int32_t>(activePreviewCapPx, 360, 1080), std::memory_order_release);
    const int32_t hwCores = std::max<int32_t>(2, static_cast<int32_t>(std::thread::hardware_concurrency()));
    const int32_t mainCap = NativePerformanceGovernor::swMainMaxShortSidePx(tier, activePreviewCapPx);
    const int32_t pipCap = NativePerformanceGovernor::swPipMaxShortSidePx(tier);
    const int32_t mainThreads = NativePerformanceGovernor::swThreadCount(tier, true, hwCores);
    const int32_t pipThreads = NativePerformanceGovernor::swThreadCount(tier, false, hwCores);

    std::lock_guard<std::mutex> lock(poolMutex_);
    for (auto& kv : activeDecoders_) {
        if (!kv.second) continue;
        const auto regIt = registeredLayers_.find(kv.first);
        const bool isMain = (regIt != registeredLayers_.end() && regIt->second.spec.isMain);
        kv.second->setSwDecodeBudget(isMain ? mainCap : pipCap, isMain ? mainThreads : pipThreads);
    }
}

void NativeDecoderPool::setSwFrameReadyCallback(std::function<void()> callback) {
    std::lock_guard<std::mutex> lock(poolMutex_);
    swFrameReadyCallback_ = std::move(callback);
}

void NativeDecoderPool::setRetireWakeCallback(std::function<void()> callback) {
    std::lock_guard<std::mutex> lock(teardownMutex_);
    retireWakeCallback_ = std::move(callback);
}

bool NativeDecoderPool::attachLayer(
    const NativeVideoLayerSpec& spec,
    ANativeWindow* window,
    const NativeTimeMap* initialTimeMap
) {
    if (!spec.isValid() || window == nullptr) {
        return false;
    }

    auto sharedFd = sharedFdPool_.acquire(spec.fd);
    if (!sharedFd || !sharedFd->valid()) {
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "sharedFdPool.acquire(fd) failed while attaching layerId=%d", spec.layerId
        );
        return false;
    }

    ANativeWindow_acquire(window);

    std::lock_guard<std::mutex> lock(poolMutex_);

    auto activeIt = activeDecoders_.find(spec.layerId);
    if (activeIt != activeDecoders_.end()) {
        retireActiveDecoderLocked(activeIt->second);
        activeDecoders_.erase(activeIt);
    }
    auto regIt = registeredLayers_.find(spec.layerId);
    if (regIt != registeredLayers_.end()) {
        releaseRegisteredLayerResources(regIt->second);
        registeredLayers_.erase(regIt);
    }

    RegisteredLayer entry;
    entry.spec = spec;
    entry.spec.fd = sharedFd->fd();
    entry.spec.slotIndex = resolveSlotForLayer(spec);
    if (initialTimeMap != nullptr && !initialTimeMap->empty()) {
        entry.timeMap = *initialTimeMap;
        entry.hasTimeMap = true;
    }
    entry.sharedFd = std::move(sharedFd);
    entry.window = window;
    registeredLayers_.emplace(spec.layerId, std::move(entry));

    const int64_t currentUs = masterClock_.getCurrentTimelineUs();
    lastWindowTimelineUs_ = currentUs;
    if (!suspended_.load(std::memory_order_acquire)) {
        reconcileWindowLocked(currentUs);
    }
    return true;
}

void NativeDecoderPool::detachLayer(int32_t layerId) {
    std::lock_guard<std::mutex> lock(poolMutex_);

    auto activeIt = activeDecoders_.find(layerId);
    if (activeIt != activeDecoders_.end()) {
        retireActiveDecoderLocked(activeIt->second);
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
    regIt->second.timeMap = timeMap;
    regIt->second.hasTimeMap = !timeMap.empty();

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

void NativeDecoderPool::setScrubbing(bool scrubbing) {
    scrubbing_.store(scrubbing, std::memory_order_release);
    std::lock_guard<std::mutex> lock(poolMutex_);
    for (auto& kv : activeDecoders_) {
        if (kv.second) kv.second->setScrubbing(scrubbing);
    }
}

int32_t NativeDecoderPool::slotIndexForLayer(int32_t layerId) const {
    std::lock_guard<std::mutex> lock(poolMutex_);
    auto it = registeredLayers_.find(layerId);
    if (it == registeredLayers_.end()) return -1;
    return it->second.spec.slotIndex;
}

bool NativeDecoderPool::consumeSwFrameForSlot(
    int32_t slotIndex,
    uint64_t lastGeneration,
    NativeSwRgbaFrame& outFrame,
    bool& outIsSwMode
) const {
    outIsSwMode = false;
    if (slotIndex < 0 || slotIndex >= video_policy::kTotalSurfaceSlots) {
        return false;
    }

    std::lock_guard<std::mutex> lock(poolMutex_);
    const int32_t layerId = slotToLayerId_[slotIndex];
    if (layerId < 0) return false;

    auto it = activeDecoders_.find(layerId);
    if (it == activeDecoders_.end() || !it->second) return false;

    outIsSwMode = (it->second->activeMode() == NativeDecodeMode::SW_FFMPEG);
    if (!outIsSwMode) return false;

    return it->second->copyLatestSwFrameIfNewer(lastGeneration, outFrame);
}

NativeLayerStats NativeDecoderPool::getLayerStats(int32_t layerId) const {
    std::lock_guard<std::mutex> lock(poolMutex_);
    auto it = activeDecoders_.find(layerId);
    if (it == activeDecoders_.end() || !it->second) {
        return NativeLayerStats{};
    }
    return it->second->getStats();
}

NativeDecoderPoolPerfStats NativeDecoderPool::getPerfStats() const {
    // Strictly lock-free read of atomics updated by reconcileWindowLocked() / retire / suspend.
    NativeDecoderPoolPerfStats out;
    out.mainHwCount = statMainHwCount_.load(std::memory_order_acquire);
    out.mainSwCount = statMainSwCount_.load(std::memory_order_acquire);
    out.pipHwCount = statPipHwCount_.load(std::memory_order_acquire);
    out.pipSwCount = statPipSwCount_.load(std::memory_order_acquire);
    out.droppedFrames = statDroppedFrames_.load(std::memory_order_acquire);
    return out;
}

void NativeDecoderPool::publishPerfStatsLocked() {
    int32_t mainHw = 0;
    int32_t mainSw = 0;
    int32_t pipHw = 0;
    int32_t pipSw = 0;
    int64_t dropped = retiredDroppedFrames_;
    for (const auto& kv : activeDecoders_) {
        if (!kv.second) continue;
        const NativeLayerStats s = kv.second->getStats();
        dropped += std::max<int64_t>(0, s.droppedFrames);
        const auto regIt = registeredLayers_.find(kv.first);
        const bool isMain = (regIt != registeredLayers_.end() && regIt->second.spec.isMain);
        if (s.activeMode == NativeDecodeMode::HW_MEDIACODEC) {
            if (isMain) ++mainHw; else ++pipHw;
        } else if (s.activeMode == NativeDecodeMode::SW_FFMPEG ||
                   s.activeMode == NativeDecodeMode::SW_MEDIACODEC) {
            if (isMain) ++mainSw; else ++pipSw;
        }
    }
    statMainHwCount_.store(mainHw, std::memory_order_release);
    statMainSwCount_.store(mainSw, std::memory_order_release);
    statPipHwCount_.store(pipHw, std::memory_order_release);
    statPipSwCount_.store(pipSw, std::memory_order_release);
    statDroppedFrames_.store(std::max<int64_t>(0, dropped), std::memory_order_release);
}

std::string NativeDecoderPool::formatHeartbeatSummary() const {
    std::lock_guard<std::mutex> lock(poolMutex_);
    int64_t mainPtsUs = -1;
    int64_t totalDropped = 0;
    std::string modes;
    const int32_t activeMainSlot = activeMainSlotIndex_.load(std::memory_order_acquire);
    for (const auto& kv : activeDecoders_) {
        if (!kv.second) continue;
        const NativeLayerStats s = kv.second->getStats();
        totalDropped += s.droppedFrames;
        const auto regIt = registeredLayers_.find(kv.first);
        const bool isMain = (regIt != registeredLayers_.end() && regIt->second.spec.isMain);
        if (isMain && kv.second->slotIndex() == activeMainSlot) {
            mainPtsUs = s.lastPtsUs;
        }
        if (!modes.empty()) modes += ",";
        modes += (isMain ? "M" + std::to_string(kv.second->slotIndex()) + ":" : "P:");
        modes += modeShortName(s.activeMode);
    }
    if (modes.empty()) modes = "none";
    return "mainSlot=" + std::to_string(activeMainSlot) +
           " mainPts=" + std::to_string(mainPtsUs) +
           " modes=[" + modes + "] dropped=" + std::to_string(totalDropped);
}

void NativeDecoderPool::retireActiveDecoderLocked(std::unique_ptr<NativeVideoTrackDecoder>& decoder) {
    if (!decoder) return;
    retiredDroppedFrames_ += std::max<int64_t>(0, decoder->getStats().droppedFrames);
    decoder->requestStopAsync();
    ANativeWindow* win = decoder->targetWindow();
    ensureTeardownWorkerStarted();
    {
        std::unique_lock<std::mutex> lock(teardownMutex_);
        if (teardownStop_) {
            lock.unlock();
            decoder->stopAndRelease();
            decoder.reset();
            return;
        }
        if (win != nullptr) {
            retiringWindows_[win] += 1;
        }
        teardownQueue_.push_back(std::move(decoder));
    }
    teardownCv_.notify_one();
}

void NativeDecoderPool::suspendAll() {
    suspended_.store(true, std::memory_order_release);
    std::lock_guard<std::mutex> lock(poolMutex_);
    for (auto& kv : activeDecoders_) {
        retireActiveDecoderLocked(kv.second);
    }
    activeDecoders_.clear();
    slotToLayerId_.fill(-1);
    publishPerfStatsLocked();
}

void NativeDecoderPool::resumeFromSuspend() {
    suspended_.store(false, std::memory_order_release);
    std::lock_guard<std::mutex> lock(poolMutex_);
    const int64_t currentUs = masterClock_.getCurrentTimelineUs();
    lastWindowTimelineUs_ = currentUs;
    reconcileWindowLocked(currentUs);
    for (auto& kv : activeDecoders_) {
        if (kv.second) kv.second->notifySeek();
    }
}

void NativeDecoderPool::releaseAll() {
    std::lock_guard<std::mutex> lock(poolMutex_);
    for (auto& kv : activeDecoders_) {
        retireActiveDecoderLocked(kv.second);
    }
    activeDecoders_.clear();
    slotToLayerId_.fill(-1);

    for (auto& kv : registeredLayers_) {
        releaseRegisteredLayerResources(kv.second);
    }
    registeredLayers_.clear();
    sharedFdPool_.clearWeakIndex();
    retiredDroppedFrames_ = 0;
    activeMainSlotIndex_.store(video_policy::kMainSlotA, std::memory_order_release);
    publishPerfStatsLocked();
}

void NativeDecoderPool::releaseRegisteredLayerResources(RegisteredLayer& layer) {
    if (layer.window != nullptr) {
        ANativeWindow_release(layer.window);
        layer.window = nullptr;
    }
    layer.sharedFd.reset();
    layer.spec.fd = -1;
}

void NativeDecoderPool::reconcileWindowLocked(int64_t currentTimelineUs) {
    if (suspended_.load(std::memory_order_acquire)) {
        return;
    }
    const int64_t windowStartUs = std::max<int64_t>(0, currentTimelineUs - video_policy::kWindowBehindUs);
    const int64_t windowEndUs = currentTimelineUs + video_policy::kWindowAheadUs;
    const int64_t prewarmEndUs = currentTimelineUs + video_policy::kMainPrewarmAheadUs;

    std::vector<const RegisteredLayer*> allMainLayers;
    std::vector<const RegisteredLayer*> pipCandidates;
    allMainLayers.reserve(8);
    pipCandidates.reserve(registeredLayers_.size());

    for (const auto& kv : registeredLayers_) {
        const RegisteredLayer& layer = kv.second;
        if (layer.spec.isMain) {
            allMainLayers.push_back(&layer);
        } else if (overlapsVisibleWindow(layer.spec, windowStartUs, windowEndUs)) {
            pipCandidates.push_back(&layer);
        }
    }

    // Sort all Main clips chronologically for deterministic primary + gapless next-clip selection.
    std::sort(allMainLayers.begin(), allMainLayers.end(),
              [](const RegisteredLayer* a, const RegisteredLayer* b) {
                  if (a->spec.timelineStartUs != b->spec.timelineStartUs) {
                      return a->spec.timelineStartUs < b->spec.timelineStartUs;
                  }
                  return a->spec.layerId < b->spec.layerId;
              });

    const RegisteredLayer* primaryMain = nullptr;
    const RegisteredLayer* nextMain = nullptr;

    // 1) Find Primary Main spanning currentTimelineUs (or nearest valid clip if on boundary/gap).
    size_t primaryIndex = allMainLayers.size();
    for (size_t i = 0; i < allMainLayers.size(); ++i) {
        const auto& s = allMainLayers[i]->spec;
        if (currentTimelineUs >= s.timelineStartUs && currentTimelineUs < s.timelineEndUs) {
            primaryMain = allMainLayers[i];
            primaryIndex = i;
            break;
        }
    }
    if (primaryMain == nullptr && !allMainLayers.empty()) {
        // Check exact end-of-clip boundary or nearest clip in visible window.
        for (size_t i = 0; i < allMainLayers.size(); ++i) {
            const auto& s = allMainLayers[i]->spec;
            if (overlapsVisibleWindow(s, windowStartUs, windowEndUs)) {
                primaryMain = allMainLayers[i];
                primaryIndex = i;
                break;
            }
        }
    }

    // 2) Dual-slot Gapless Next Main selection (kMaxActiveMainDecoders = 2):
    //    - During a transition overlap window (currentTimelineUs >= next.startUs && < primary.endUs),
    //      BOTH Main A and Main B decode live in parallel (prewarm = false).
    //    - Otherwise, pre-warm the immediate next sequential main clip when within 1.5s of the cut.
    bool nextMainActivelyOverlapping = false;
    if (primaryMain != nullptr && primaryIndex + 1 < allMainLayers.size()) {
        const RegisteredLayer* candidateNext = allMainLayers[primaryIndex + 1];
        const bool isTransitionOverlap =
            (currentTimelineUs >= candidateNext->spec.timelineStartUs) &&
            (currentTimelineUs < primaryMain->spec.timelineEndUs);
        const bool withinPrewarmHorizon =
            isTransitionOverlap ||
            (candidateNext->spec.timelineStartUs <= prewarmEndUs) ||
            (primaryMain->spec.timelineEndUs <= prewarmEndUs);
        const bool distinctSurface =
            (candidateNext->window != primaryMain->window) &&
            (candidateNext->spec.slotIndex != primaryMain->spec.slotIndex);
        if (withinPrewarmHorizon && distinctSurface) {
            nextMain = candidateNext;
            nextMainActivelyOverlapping = isTransitionOverlap;
        }
    }

    if (primaryMain != nullptr) {
        const int32_t slot = (primaryMain->spec.slotIndex == video_policy::kMainSlotB)
            ? video_policy::kMainSlotB
            : video_policy::kMainSlotA;
        activeMainSlotIndex_.store(slot, std::memory_order_release);
    }

    // 3) Select up to 4 visible PiP layers ordered by z-order.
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

    // Priority list: Primary Main -> Next/Transition Main -> Visible PiPs (max 6 total).
    struct DesiredEntry {
        const RegisteredLayer* layer = nullptr;
        bool prewarm = false;
    };
    std::vector<DesiredEntry> desired;
    desired.reserve(video_policy::kMaxActiveDecoders);
    std::unordered_set<int32_t> desiredIds;

    if (primaryMain != nullptr) {
        desired.push_back(DesiredEntry{primaryMain, false});
        desiredIds.insert(primaryMain->spec.layerId);
    }
    if (nextMain != nullptr && desiredIds.find(nextMain->spec.layerId) == desiredIds.end()) {
        desired.push_back(DesiredEntry{nextMain, !nextMainActivelyOverlapping});
        desiredIds.insert(nextMain->spec.layerId);
    }
    for (const RegisteredLayer* pip : pipCandidates) {
        if (desiredIds.insert(pip->spec.layerId).second) {
            desired.push_back(DesiredEntry{pip, false});
        }
    }

    // 4) Evict decoders no longer in desired set BEFORE spawning new ones to release VPU slots & ANativeWindows.
    for (auto it = activeDecoders_.begin(); it != activeDecoders_.end();) {
        if (desiredIds.find(it->first) == desiredIds.end()) {
            retireActiveDecoderLocked(it->second);
            it = activeDecoders_.erase(it);
        } else {
            ++it;
        }
    }

    // Also ensure no existing active decoder holds the same ANativeWindow* as a newly desired layer
    // (defensive guard during rapid clip re-slot transitions).
    for (const DesiredEntry& req : desired) {
        if (activeDecoders_.find(req.layer->spec.layerId) != activeDecoders_.end()) continue;
        for (auto it = activeDecoders_.begin(); it != activeDecoders_.end();) {
            auto regIt = registeredLayers_.find(it->first);
            if (regIt != registeredLayers_.end() && regIt->second.window == req.layer->window) {
                retireActiveDecoderLocked(it->second);
                it = activeDecoders_.erase(it);
            } else {
                ++it;
            }
        }
    }

    // 5) Compute effective concurrent HW decoder budget and device quirks from NativeDeviceQuirkRegistry.
    const auto& quirksReg = NativeDeviceQuirkRegistry::instance();
    const NativeDeviceQuirks deviceQuirks = quirksReg.currentQuirks();
    const auto perfTier = static_cast<NativePerformanceTier>(swTier_.load(std::memory_order_acquire));
    int32_t effectiveHwCap = quirksReg.resolveEffectiveHwDecoderCap(maxHardwareDecoders_);
    if (perfTier == NativePerformanceTier::LOW) {
        effectiveHwCap = std::min<int32_t>(effectiveHwCap, 2);
    }

    int32_t hwSlotsUsed = 0;
    for (const auto& kv : activeDecoders_) {
        if (kv.second && kv.second->isUsingHardware()) {
            ++hwSlotsUsed;
        }
    }

    // 6) Guarantee Main A and Main B (gapless prewarm / transitions) get strict HW priority
    //    by reclaiming HW slots from lowest-priority PiPs if needed.
    const int32_t mainLayersWantingHw =
        ((primaryMain != nullptr && !primaryMain->spec.preferSoftwareDecode) ? 1 : 0) +
        ((nextMain != nullptr && !nextMain->spec.preferSoftwareDecode) ? 1 : 0);
    int32_t activeMainHwCount = 0;
    if (primaryMain != nullptr) {
        auto it = activeDecoders_.find(primaryMain->spec.layerId);
        if (it != activeDecoders_.end() && it->second && it->second->isUsingHardware()) {
            ++activeMainHwCount;
        }
    }
    if (nextMain != nullptr) {
        auto it = activeDecoders_.find(nextMain->spec.layerId);
        if (it != activeDecoders_.end() && it->second && it->second->isUsingHardware()) {
            ++activeMainHwCount;
        }
    }
    const int32_t mainHwDeficit = std::max<int32_t>(
        0,
        std::min<int32_t>(mainLayersWantingHw, effectiveHwCap) - activeMainHwCount
    );
    if (mainHwDeficit > 0 && (hwSlotsUsed + mainHwDeficit) > effectiveHwCap) {
        int32_t toReclaim = (hwSlotsUsed + mainHwDeficit) - effectiveHwCap;
        for (auto it = pipCandidates.rbegin(); it != pipCandidates.rend() && toReclaim > 0; ++it) {
            const int32_t pipId = (*it)->spec.layerId;
            auto decIt = activeDecoders_.find(pipId);
            if (decIt != activeDecoders_.end() && decIt->second && decIt->second->isUsingHardware()) {
                retireActiveDecoderLocked(decIt->second);
                activeDecoders_.erase(decIt);
                --hwSlotsUsed;
                --toReclaim;
            }
        }
    }

    // 7) Update prewarm state for already-active decoders and spawn newly admitted layers.
    const int32_t reservedMainHwSlots = std::min<int32_t>(mainLayersWantingHw, effectiveHwCap);
    const bool routePipToSw = NativeDeviceQuirkRegistry::shouldRoutePipToSoftware(
        deviceQuirks,
        reservedMainHwSlots,
        effectiveHwCap
    );
    const bool isScrub = scrubbing_.load(std::memory_order_acquire);
    for (const DesiredEntry& req : desired) {
        auto existingIt = activeDecoders_.find(req.layer->spec.layerId);
        if (existingIt != activeDecoders_.end() && existingIt->second) {
            existingIt->second->setPrewarmMode(req.prewarm);
            existingIt->second->setScrubbing(isScrub);
            continue;
        }

        // Never connect a new AMediaCodec (nor force unnecessary SW fallback) onto an
        // ANativeWindow whose retiring MediaCodec has not finished disconnecting yet.
        // - For pre-warming clips ahead of a cut, defer spawn by 1 tick (~2-5ms) with zero block.
        // - For immediately active clips (seek / cut / PiP), wait cleanly only on that window's disconnect.
        if (isWindowRetiring(req.layer->window)) {
            if (req.prewarm) {
                continue;
            }
            waitForWindowNotRetiring(req.layer->window, /*timeoutMs=*/250);
        }

        const bool isMainLayer = req.layer->spec.isMain;
        const bool wantHw =
            !req.layer->spec.preferSoftwareDecode &&
            (hwSlotsUsed < effectiveHwCap) &&
            (isMainLayer || !routePipToSw);
        const bool forceSoftware = !wantHw;

        const auto tier = static_cast<NativePerformanceTier>(swTier_.load(std::memory_order_acquire));
        const int32_t previewCap = swActivePreviewCapPx_.load(std::memory_order_acquire);
        const int32_t hwCores = std::max<int32_t>(2, static_cast<int32_t>(std::thread::hardware_concurrency()));
        const int32_t swMaxShortSide = isMainLayer
            ? NativePerformanceGovernor::swMainMaxShortSidePx(tier, previewCap)
            : NativePerformanceGovernor::swPipMaxShortSidePx(tier);
        const int32_t swThreads = NativePerformanceGovernor::swThreadCount(tier, isMainLayer, hwCores);

        auto decoder = std::make_unique<NativeVideoTrackDecoder>(
            req.layer->spec,
            req.layer->window,
            masterClock_,
            forceSoftware,
            swFrameReadyCallback_,
            swMaxShortSide,
            swThreads
        );
        if (req.layer->hasTimeMap) {
            decoder->updateTimingSpec(
                req.layer->spec.timelineStartUs,
                req.layer->spec.timelineEndUs,
                req.layer->timeMap
            );
        }
        decoder->setPrewarmMode(req.prewarm);
        decoder->setScrubbing(isScrub);
        if (decoder->start()) {
            if (decoder->isUsingHardware()) {
                ++hwSlotsUsed;
            }
            activeDecoders_.emplace(req.layer->spec.layerId, std::move(decoder));
        }
    }

    // 8) Rebuild slot -> active layerId map & update lock-free HUD stats.
    slotToLayerId_.fill(-1);
    for (const auto& kv : activeDecoders_) {
        if (!kv.second) continue;
        const int32_t slot = kv.second->slotIndex();
        if (slot >= 0 && slot < video_policy::kTotalSurfaceSlots) {
            slotToLayerId_[slot] = kv.first;
        }
    }
    publishPerfStatsLocked();
}

} // namespace flowcut
