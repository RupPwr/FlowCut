#include "core/NativeEngine.h"

#include <android/log.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <unordered_map>
#include <unordered_set>

#include "export/NativeExportSession.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libswresample/swresample.h>
}

#ifndef FLOWCUT_HAS_FFMPEG
#define FLOWCUT_HAS_FFMPEG 1
#endif

#ifndef FLOWCUT_ABI_NAME
#define FLOWCUT_ABI_NAME "unknown"
#endif

namespace flowcut {
namespace {
constexpr const char* kLogTag = "FlowCutNative";

void populateGovernorAndExportMetrics(
    const NativeGovernorSnapshot& govSnap,
    NativePerfMetricsSnapshot& out
) {
    out.governorTier = NativePerformanceGovernor::tierName(govSnap.tier);
    out.governorCapPx = govSnap.activePreviewCapPx;
    out.governorStepDowns = govSnap.stepDownCount;
    out.emaFrameTimeMs = govSnap.emaFrameTimeMs;
    const NativeQuirkTelemetrySnapshot quirkSnap =
        NativeDeviceQuirkRegistry::instance().telemetrySnapshot();
    out.quirkOpRateFailures = quirkSnap.operatingRateFailures;
    out.quirkMainHwFailures = quirkSnap.mainHwFailures;
    out.quirkPipHwFailures = quirkSnap.pipHwFailures;
    const NativeLastExportMetrics exp = NativeExportSession::lastCompletedExportMetrics();
    if (exp.valid) {
        out.hasLastExport = true;
        out.lastExportWidth = exp.width;
        out.lastExportHeight = exp.height;
        out.lastExportEncoderIsHw = exp.encoderIsHardware;
        out.lastExportRetryPass = exp.retryPass;
        out.lastExportSpeedX = exp.speedXRealtime;
    }
}
} // namespace

NativeEngine::NativeEngine()
    : audioMixerPipeline_(std::make_unique<NativeAudioMixerPipeline>(masterClock_)),
      oboeMixer_(std::make_unique<NativeOboeMixer>(masterClock_, *audioMixerPipeline_)),
      videoPool_(std::make_unique<NativeDecoderPool>(masterClock_)),
      glCompositor_(std::make_unique<NativeGlCompositor>()),
      imageCache_(std::make_unique<NativeImageTextureCache>()),
      overlayCache_(std::make_unique<NativeOverlayTextureCache>()),
      perfGovernor_(std::make_unique<NativePerformanceGovernor>()),
      surfaceSlots_(std::make_unique<NativeSurfaceSlotManager>()),
      renderThread_(std::make_unique<NativeRenderThread>(
          masterClock_, timelineGraph_, *imageCache_, *overlayCache_, *perfGovernor_,
          *videoPool_, *glCompositor_, *surfaceSlots_
      )) {
    if (videoPool_) {
        videoPool_->setSwFrameReadyCallback([this]() {
            if (!shutdownDone_.load(std::memory_order_acquire) && renderThread_) {
                renderThread_->requestRender();
            }
        });
        videoPool_->setRetireWakeCallback([this]() {
            if (!shutdownDone_.load(std::memory_order_acquire) && renderThread_) {
                renderThread_->requestRender();
            }
        });
        if (perfGovernor_) {
            videoPool_->setSwDecodeTier(perfGovernor_->currentTier(), perfGovernor_->activePreviewCapPx());
        }
    }
    if (imageCache_) {
        imageCache_->setTextureReadyCallback([this]() {
            if (!shutdownDone_.load(std::memory_order_acquire) && renderThread_) {
                renderThread_->requestRender();
            }
        });
    }
}

NativeEngine::~NativeEngine() {
    shutdown();
}

void NativeEngine::shutdown() {
    if (shutdownDone_.exchange(true, std::memory_order_acq_rel)) {
        return;
    }

    masterClock_.pause();
    if (videoPool_) {
        videoPool_->setSwFrameReadyCallback(nullptr);
        videoPool_->setRetireWakeCallback(nullptr);
    }
    if (imageCache_) {
        imageCache_->setTextureReadyCallback(nullptr);
    }
    if (renderThread_) {
        renderThread_->setPlaying(false);
        renderThread_->detachWindowSync();
        renderThread_->stopSync();
    }
    if (imageCache_) {
        imageCache_->shutdown();
    }
    releaseVideoPool();
    if (surfaceSlots_) {
        surfaceSlots_->releaseAll();
    }
    releaseAudio();
    timelineGraph_.clear();

    __android_log_print(ANDROID_LOG_INFO, kLogTag, "NativeEngine shutdown complete");
}

void NativeEngine::suspendForExport() {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    if (suspendedForExport_.exchange(true, std::memory_order_acq_rel)) {
        return;
    }

    const int64_t currentUs = masterClock_.getCurrentTimelineUs();
    preservedPlayheadUs_.store(currentUs, std::memory_order_release);

    masterClock_.pause();
    if (renderThread_) {
        renderThread_->setPlaying(false);
    }
    if (oboeMixer_) {
        oboeMixer_->release();
    }
    if (audioMixerPipeline_) {
        audioMixerPipeline_->releaseAll();
    }
    if (videoPool_) {
        videoPool_->releaseAll();
    }
    if (surfaceSlots_) {
        surfaceSlots_->detachAllSurfaceTextures();
    }
    if (overlayCache_) {
        overlayCache_->requestEvictUnused({});
        if (renderThread_) {
            renderThread_->postGlTask([this]() {
                if (overlayCache_) {
                    overlayCache_->drainPendingOnGlThread();
                }
            });
        }
    }

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeEngine suspended for export (preservedPlayheadUs=%lld, snapshotPreserved=%d)",
        static_cast<long long>(currentUs),
        timelineGraph_.currentSnapshot() ? 1 : 0
    );
}

void NativeEngine::resumeAfterExport() {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    if (!suspendedForExport_.exchange(false, std::memory_order_acq_rel)) {
        return;
    }

    const int64_t targetUs = preservedPlayheadUs_.load(std::memory_order_acquire);
    masterClock_.seekTo(targetUs);
    if (audioMixerPipeline_) {
        audioMixerPipeline_->notifySeekOrWake();
    }
    if (videoPool_) {
        videoPool_->notifySeek();
    }
    if (renderThread_) {
        renderThread_->requestRender();
    }

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeEngine resumed after export (restoredPlayheadUs=%lld)",
        static_cast<long long>(targetUs)
    );
}

void NativeEngine::suspendForBackground() {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    if (suspendedForBackground_.exchange(true, std::memory_order_acq_rel)) {
        return;
    }

    const int64_t currentUs = masterClock_.getCurrentTimelineUs();
    preservedPlayheadUs_.store(currentUs, std::memory_order_release);

    masterClock_.pause();
    if (renderThread_) {
        renderThread_->setPlaying(false);
    }
    if (oboeMixer_) {
        oboeMixer_->closeStream();
    }
    if (audioMixerPipeline_) {
        audioMixerPipeline_->suspendForBackground();
    }
    if (videoPool_) {
        videoPool_->suspendAll();
    }
    trimMemory(1);

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeEngine suspended for background (preservedPlayheadUs=%lld)",
        static_cast<long long>(currentUs)
    );
}

void NativeEngine::resumeFromBackground() {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    const bool wasSuspended = suspendedForBackground_.exchange(false, std::memory_order_acq_rel);
    if (!wasSuspended && !suspendedForExport_.load(std::memory_order_acquire)) {
        if (renderThread_) {
            renderThread_->requestRender();
        }
        return;
    }
    if (suspendedForExport_.load(std::memory_order_acquire)) {
        return;
    }

    if (videoPool_) {
        videoPool_->resumeFromSuspend();
    }
    if (audioMixerPipeline_) {
        audioMixerPipeline_->resumeFromBackground();
    }
    if (renderThread_) {
        renderThread_->requestRender();
    }

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeEngine resumed from background (playheadUs=%lld)",
        static_cast<long long>(masterClock_.getCurrentTimelineUs())
    );
}

void NativeEngine::trimMemory(int32_t level) {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    const int32_t clampedLevel = std::clamp<int32_t>(level, 0, 2);
    if (clampedLevel >= 1 && !masterClock_.isPlaying() && audioMixerPipeline_) {
        audioMixerPipeline_->trimIdleDecoders();
    }
    if (!renderThread_) return;
    renderThread_->postGlTask([this, clampedLevel]() {
        if (shutdownDone_.load(std::memory_order_acquire)) return;
        if (glCompositor_) {
            glCompositor_->trimMemoryOnGlThread(clampedLevel);
        }
        if (imageCache_) {
            imageCache_->trimMemoryOnGlThread(clampedLevel);
        }
        if (overlayCache_) {
            overlayCache_->trimMemoryOnGlThread(clampedLevel);
        }
    });
}

std::string NativeEngine::getFfmpegVersionInfo() {
    const unsigned avf = avformat_version();
    const unsigned avc = avcodec_version();
    const unsigned swr = swresample_version();
    const unsigned avu = avutil_version();
    const char* info = av_version_info();

    char buf[256];
    std::snprintf(
        buf,
        sizeof(buf),
        "FFmpeg %s (avformat=%u.%u.%u, avcodec=%u.%u.%u, swresample=%u.%u.%u, avutil=%u.%u.%u)",
        (info != nullptr) ? info : "unknown",
        AV_VERSION_MAJOR(avf), AV_VERSION_MINOR(avf), AV_VERSION_MICRO(avf),
        AV_VERSION_MAJOR(avc), AV_VERSION_MINOR(avc), AV_VERSION_MICRO(avc),
        AV_VERSION_MAJOR(swr), AV_VERSION_MINOR(swr), AV_VERSION_MICRO(swr),
        AV_VERSION_MAJOR(avu), AV_VERSION_MINOR(avu), AV_VERSION_MICRO(avu)
    );
    return std::string(buf);
}

std::shared_ptr<NativeEngine> NativeEngine::createShared() {
    std::shared_ptr<NativeEngine> engine(new NativeEngine());
    const std::string ffmpegVer = getFfmpegVersionInfo();
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeEngine created (abi=%s, ffmpeg=%d [%s], oboe=%s)",
        FLOWCUT_ABI_NAME,
        FLOWCUT_HAS_FFMPEG,
        ffmpegVer.c_str(),
        oboe::getVersionText()
    );
    return engine;
}

NativeEngine* NativeEngine::create() {
    auto* engine = new NativeEngine();
    const std::string ffmpegVer = getFfmpegVersionInfo();
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeEngine created (abi=%s, ffmpeg=%d [%s], oboe=%s)",
        FLOWCUT_ABI_NAME,
        FLOWCUT_HAS_FFMPEG,
        ffmpegVer.c_str(),
        oboe::getVersionText()
    );
    return engine;
}

void NativeEngine::destroy(NativeEngine* engine) {
    if (engine == nullptr) return;
    engine->shutdown();
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "NativeEngine destroyed");
    delete engine;
}

bool NativeEngine::hasFfmpeg() const noexcept {
    return FLOWCUT_HAS_FFMPEG != 0;
}

bool NativeEngine::oboeAvailable() const noexcept {
    const char* version = oboe::getVersionText();
    return version != nullptr && version[0] != '\0';
}

NativeEngineCapabilities NativeEngine::queryCapabilities() const {
    NativeEngineCapabilities caps;
    caps.hasFfmpeg = hasFfmpeg();
    caps.oboeAvailable = oboeAvailable();
    caps.activeAbi = FLOWCUT_ABI_NAME;
    const char* oboeVer = oboe::getVersionText();
    caps.oboeVersion = (oboeVer != nullptr) ? oboeVer : "";
    return caps;
}

NativeSnapshotDiff NativeEngine::applyTimelineSnapshot(const uint8_t* data, size_t sizeBytes) {
    NativeSnapshotDiff emptyDiff;
    if (shutdownDone_.load(std::memory_order_acquire) || data == nullptr || sizeBytes == 0) {
        return emptyDiff;
    }

    auto parsed = std::make_shared<NativeTimelineSnapshot>();
    if (!NativeTimelineSnapshot::deserialize(data, sizeBytes, *parsed)) {
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "Failed to deserialize NativeTimelineSnapshot (%zu bytes)", sizeBytes
        );
        return emptyDiff;
    }

    const NativeSnapshotDiff diff = timelineGraph_.commitSnapshot(parsed);
    if (!diff.applied) {
        return diff;
    }

    applySnapshotTransformsAndTimings(*parsed, diff);

    if (renderThread_) {
        renderThread_->requestRender();
    }
    return diff;
}

std::shared_ptr<const NativeTimelineSnapshot> NativeEngine::currentTimelineSnapshot() const {
    return timelineGraph_.currentSnapshot();
}

void NativeEngine::applySnapshotTransformsAndTimings(
    const NativeTimelineSnapshot& snapshot,
    const NativeSnapshotDiff& diff
) {
    if (audioMixerPipeline_) {
        audioMixerPipeline_->setTransitions(snapshot.transitions);
    }

    if (videoPool_) {
        std::unordered_map<int32_t, const NativeVideoItem*> byId;
        byId.reserve(snapshot.mainClips.size() + snapshot.overlayClips.size());
        for (const auto& c : snapshot.mainClips) byId.emplace(c.itemId, &c);
        for (const auto& o : snapshot.overlayClips) byId.emplace(o.itemId, &o);

        for (const auto& change : diff.videoChanges) {
            if (change.kind == NativeClipDiffKind::Removed ||
                change.kind == NativeClipDiffKind::MediaChanged) {
                videoPool_->detachLayer(change.itemId);
            } else if (change.kind == NativeClipDiffKind::TransformOrParamsOnly ||
                       change.kind == NativeClipDiffKind::Added) {
                auto it = byId.find(change.itemId);
                if (it != byId.end() && !it->second->usesStaticTextureCache()) {
                    const NativeVideoItem* item = it->second;
                    videoPool_->updateLayerTiming(
                        item->itemId,
                        item->timelineStartUs,
                        item->timelineEndUs,
                        item->timeMap,
                        item->zOrder
                    );
                }
            }
        }
    }

    if (imageCache_ && renderThread_ && (diff.removedCount > 0 || diff.mediaChangedCount > 0)) {
        std::unordered_set<std::string> activeStaticKeys;
        for (const auto& c : snapshot.mainClips) {
            if (c.usesStaticTextureCache()) {
                activeStaticKeys.insert(NativeImageTextureCache::makeCacheKey(
                    c.mediaUri, c.isStill, c.isFreezeFrame(), c.timeMap.timelineToSourceUs(0)
                ));
            }
        }
        renderThread_->postGlTask([this, keys = std::move(activeStaticKeys)]() {
            if (imageCache_) {
                imageCache_->evictUnusedOnGlThread(keys);
            }
        });
    }
}

bool NativeEngine::attachDisplaySurface(
    ANativeWindow* window,
    int32_t width,
    int32_t height,
    int32_t shortSideCapPx,
    int32_t* outOesTexIds,
    int32_t outTexCount
) {
    if (shutdownDone_.load(std::memory_order_acquire) || !renderThread_ || window == nullptr) {
        return false;
    }
    return renderThread_->attachWindowSync(
        window, width, height, shortSideCapPx, outOesTexIds, outTexCount
    );
}

void NativeEngine::resizeDisplaySurface(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx) {
    if (shutdownDone_.load(std::memory_order_acquire) || !renderThread_) return;
    renderThread_->resizeWindow(viewWidth, viewHeight, shortSideCapPx);
}

void NativeEngine::detachDisplaySurface() {
    if (!renderThread_) return;
    renderThread_->detachWindowSync();
}

void NativeEngine::requestRender() {
    if (shutdownDone_.load(std::memory_order_acquire) || !renderThread_) return;
    renderThread_->requestRender();
}

bool NativeEngine::configureAudioTracks(const std::vector<NativeAudioTrackSpec>& specs) {
    if (shutdownDone_.load(std::memory_order_acquire) || !audioMixerPipeline_) return false;
    std::vector<NativeAudioTrackSpec> enriched = specs;
    if (auto snap = timelineGraph_.currentSnapshot()) {
        NativeAudioMixerPipeline::attachSnapshotMetadata(enriched, *snap);
    }
    return audioMixerPipeline_->configureTracks(enriched);
}

bool NativeEngine::updateAudioTrackParams(const std::vector<NativeAudioTrackSpec>& specs) {
    if (shutdownDone_.load(std::memory_order_acquire) || !audioMixerPipeline_) return false;
    std::vector<NativeAudioTrackSpec> enriched = specs;
    if (auto snap = timelineGraph_.currentSnapshot()) {
        NativeAudioMixerPipeline::attachSnapshotMetadata(enriched, *snap);
    }
    return audioMixerPipeline_->updateTrackParams(enriched);
}

bool NativeEngine::play() {
    if (shutdownDone_.load(std::memory_order_acquire) ||
        suspendedForExport_.load(std::memory_order_acquire)) {
        return false;
    }
    if (suspendedForBackground_.exchange(false, std::memory_order_acq_rel) && videoPool_) {
        videoPool_->resumeFromSuspend();
    }
    scrubbing_.store(false, std::memory_order_release);
    if (videoPool_) videoPool_->setScrubbing(false);
    masterClock_.play();
    if (audioMixerPipeline_) audioMixerPipeline_->notifyWake();
    if (videoPool_) videoPool_->notifyPlaybackStateChanged();
    if (renderThread_) renderThread_->setPlaying(true);
    if (oboeMixer_) return oboeMixer_->startPlayback();
    return false;
}

void NativeEngine::pause() {
    masterClock_.pause();
    if (oboeMixer_) oboeMixer_->pausePlayback();
    if (videoPool_) videoPool_->notifyPlaybackStateChanged();
    if (renderThread_) {
        renderThread_->setPlaying(false);
        renderThread_->requestRender();
    }
}

void NativeEngine::seekTo(int64_t timelineUs) {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    masterClock_.seekTo(timelineUs);
    // While actively paused-scrubbing, skip flushing/waking Oboe & audio decoders on every drag tick
    // to prevent audio ringbuffer bursts/clicks and wasted CPU decode. Audio syncs once on scrub settle.
    if (!scrubbing_.load(std::memory_order_acquire)) {
        if (oboeMixer_) oboeMixer_->onSeek();
        if (audioMixerPipeline_) audioMixerPipeline_->notifySeekOrWake();
    }
    if (videoPool_) videoPool_->notifySeek();
    if (renderThread_) renderThread_->requestRender();
}

void NativeEngine::setScrubbing(bool scrubbing) {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    const bool wasScrubbing = scrubbing_.exchange(scrubbing, std::memory_order_acq_rel);
    if (scrubbing) {
        masterClock_.pause();
        if (oboeMixer_) oboeMixer_->pausePlayback();
        if (renderThread_) renderThread_->setPlaying(false);
    }
    if (videoPool_) {
        videoPool_->setScrubbing(scrubbing);
    }
    // On scrub settle (true -> false), flush Oboe ringbuffer silently while paused so the next play()
    // starts cleanly at the settled timestamp with zero clicks or stale audio samples.
    if (wasScrubbing && !scrubbing) {
        if (oboeMixer_) oboeMixer_->onSeek();
        if (audioMixerPipeline_) audioMixerPipeline_->notifySeekOrWake();
    }
    if (renderThread_) {
        renderThread_->requestRender();
    }
}

void NativeEngine::setPlaybackRate(float rate) {
    masterClock_.setPlaybackRate(rate);
    if (audioMixerPipeline_) audioMixerPipeline_->notifyWake();
}

void NativeEngine::setAudioDuckGain(float gain) noexcept {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    if (oboeMixer_) oboeMixer_->setAudioDuckGain(gain);
}

int64_t NativeEngine::getMasterClockUs() const noexcept {
    return masterClock_.getCurrentTimelineUs();
}

void NativeEngine::releaseAudio() {
    masterClock_.pause();
    if (oboeMixer_) oboeMixer_->release();
    if (audioMixerPipeline_) audioMixerPipeline_->releaseAll();
}

void NativeEngine::configureVideoPool(int32_t maxHardwareDecoders) {
    if (shutdownDone_.load(std::memory_order_acquire) || !videoPool_) return;
    videoPool_->configure(maxHardwareDecoders);
}

bool NativeEngine::attachVideoLayer(const NativeVideoLayerSpec& spec, ANativeWindow* window) {
    if (shutdownDone_.load(std::memory_order_acquire) ||
        suspendedForExport_.load(std::memory_order_acquire) ||
        !videoPool_) {
        return false;
    }
    NativeTimeMap initialTimeMap;
    const NativeTimeMap* initialTimeMapPtr = nullptr;
    if (auto snap = timelineGraph_.currentSnapshot()) {
        const auto& items = spec.isMain ? snap->mainClips : snap->overlayClips;
        for (const auto& item : items) {
            if (item.itemId == spec.layerId) {
                if (!item.timeMap.empty()) {
                    initialTimeMap = item.timeMap;
                    initialTimeMapPtr = &initialTimeMap;
                }
                break;
            }
        }
    }
    const bool ok = videoPool_->attachLayer(spec, window, initialTimeMapPtr);
    if (ok && renderThread_) {
        renderThread_->requestRender();
    }
    return ok;
}

void NativeEngine::detachVideoLayer(int32_t layerId) {
    if (!videoPool_) return;
    videoPool_->detachLayer(layerId);
    if (renderThread_) {
        renderThread_->requestRender();
    }
}

void NativeEngine::updateVisibleWindow(int64_t timelineUs) {
    if (shutdownDone_.load(std::memory_order_acquire) || !videoPool_) return;
    videoPool_->updateTimelineWindow(timelineUs);
}

NativeLayerStats NativeEngine::getLayerStats(int32_t layerId) const {
    if (!videoPool_) return NativeLayerStats{};
    return videoPool_->getLayerStats(layerId);
}

void NativeEngine::releaseVideoPool() {
    if (videoPool_) videoPool_->releaseAll();
}

bool NativeEngine::initGl(int32_t shortSideCapPx, int32_t* outOesTexIds, int32_t outTexCount) {
    if (shutdownDone_.load(std::memory_order_acquire) || !renderThread_) return false;
    if (!renderThread_->start(shortSideCapPx)) {
        return false;
    }
    return renderThread_->getOesTexIds(outOesTexIds, outTexCount);
}

void NativeEngine::resizeGl(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx) {
    resizeDisplaySurface(viewWidth, viewHeight, shortSideCapPx);
}

bool NativeEngine::attachSlotSurfaceTexture(int32_t slotIndex, ASurfaceTexture* surfaceTexture) {
    if (shutdownDone_.load(std::memory_order_acquire) || !surfaceSlots_) {
        if (surfaceTexture != nullptr) ASurfaceTexture_release(surfaceTexture);
        return false;
    }
    return surfaceSlots_->attachSurfaceTexture(slotIndex, surfaceTexture);
}

void NativeEngine::markSlotFrameAvailable(int32_t slotIndex) noexcept {
    if (surfaceSlots_) surfaceSlots_->markSlotFrameAvailable(slotIndex);
    if (renderThread_ && !shutdownDone_.load(std::memory_order_acquire)) {
        renderThread_->requestRender();
    }
}

bool NativeEngine::hasFirstMainFrame() const noexcept {
    return surfaceSlots_ && surfaceSlots_->hasFirstMainFrame();
}

void NativeEngine::updateLayerTransforms(const float* packedTransforms, int32_t slotCount) {
    if (glCompositor_) glCompositor_->updateLayerTransforms(packedTransforms, slotCount);
    if (renderThread_ && !shutdownDone_.load(std::memory_order_acquire)) {
        renderThread_->requestRender();
    }
}

void NativeEngine::renderFrame() {
    requestRender();
}

void NativeEngine::releaseGl() {
    detachDisplaySurface();
}

bool NativeEngine::registerStaticMediaFd(const std::string& cacheKey, int fd, int64_t length) {
    if (shutdownDone_.load(std::memory_order_acquire) || !imageCache_ || cacheKey.empty() || fd < 0) {
        return false;
    }
    imageCache_->registerFdSource(cacheKey, fd, length);
    if (renderThread_) {
        renderThread_->requestRender();
    }
    return true;
}

bool NativeEngine::uploadOverlayTexture(
    const std::string& overlayId,
    int64_t contentHash,
    const uint8_t* rgbaPixels,
    int32_t width,
    int32_t height,
    int32_t strideBytes,
    bool premultipliedAlpha
) {
    if (shutdownDone_.load(std::memory_order_acquire) || !overlayCache_) {
        return false;
    }
    const bool staged = overlayCache_->stageRgbaUpload(
        overlayId, contentHash, rgbaPixels, width, height, strideBytes, premultipliedAlpha
    );
    if (staged && renderThread_) {
        renderThread_->requestRender();
    }
    return staged;
}

void NativeEngine::evictUnusedOverlayTextures(const std::vector<std::string>& activeOverlayIds) {
    if (shutdownDone_.load(std::memory_order_acquire) || !overlayCache_) return;
    overlayCache_->requestEvictUnused(activeOverlayIds);
    if (renderThread_) {
        renderThread_->requestRender();
    }
}

NativeGovernorSnapshot NativeEngine::getPerformanceGovernorSnapshot() const {
    if (!perfGovernor_) return NativeGovernorSnapshot{};
    return perfGovernor_->snapshot();
}

int32_t NativeEngine::maxOverlayBitmapDimPx() const noexcept {
    if (!perfGovernor_) return 1536;
    return perfGovernor_->maxOverlayBitmapDimPx();
}

NativePerfMetricsSnapshot NativeEngine::getPerfMetricsSnapshot() const {
    NativePerfMetricsSnapshot out;
    populateGovernorAndExportMetrics(getPerformanceGovernorSnapshot(), out);

    if (glCompositor_) {
        out.renderWidth = glCompositor_->renderWidthAtomic();
        out.renderHeight = glCompositor_->renderHeightAtomic();
    }

    if (videoPool_) {
        const NativeDecoderPoolPerfStats poolStats = videoPool_->getPerfStats();
        out.droppedFrames = poolStats.droppedFrames;
        out.mainHwDecoders = poolStats.mainHwCount;
        out.mainSwDecoders = poolStats.mainSwCount;
        out.pipHwDecoders = poolStats.pipHwCount;
        out.pipSwDecoders = poolStats.pipSwCount;
    }

    const int64_t nowNs = NativeMasterClock::monotonicNowNs();
    const int64_t totalFrames = surfaceSlots_ ? surfaceSlots_->framesDrawn() : 0;
    {
        std::lock_guard<std::mutex> lock(perfSampleMutex_);
        if (lastPerfSampleNs_ > 0 && nowNs > lastPerfSampleNs_) {
            const int64_t dtNs = nowNs - lastPerfSampleNs_;
            const int64_t dFrames = std::max<int64_t>(0, totalFrames - lastPerfSampleFrames_);
            if (dtNs >= 150000000LL) {
                const float fps = static_cast<float>(
                    (static_cast<double>(dFrames) * 1000000000.0) / static_cast<double>(dtNs)
                );
                lastMeasuredFps_ = fps;
                lastPerfSampleNs_ = nowNs;
                lastPerfSampleFrames_ = totalFrames;
                out.previewFps = fps;
            } else {
                out.previewFps = lastMeasuredFps_;
            }
        } else {
            lastPerfSampleNs_ = nowNs;
            lastPerfSampleFrames_ = totalFrames;
            out.previewFps = 0.0f;
        }
    }

    return out;
}

void NativeEngine::refreshSafeModeProfile() {
    if (shutdownDone_.load(std::memory_order_acquire)) return;
    if (perfGovernor_) {
        perfGovernor_->refreshFromDeviceQuirks();
        if (videoPool_) {
            videoPool_->setSwDecodeTier(perfGovernor_->currentTier(), perfGovernor_->activePreviewCapPx());
        }
    }
}

std::string NativeEngine::buildDefaultPerfMetricsJson() {
    NativePerfMetricsSnapshot out;
    NativePerformanceGovernor fallbackGov;
    populateGovernorAndExportMetrics(fallbackGov.snapshot(), out);
    return formatPerfMetricsJson(out);
}

std::string NativeEngine::formatPerfMetricsJson(const NativePerfMetricsSnapshot& m) {
    const int64_t fpsTenths = std::max<int64_t>(
        0,
        static_cast<int64_t>(std::llround(static_cast<double>(std::max(0.0f, m.previewFps)) * 10.0))
    );
    const int64_t emaHundredths = std::max<int64_t>(
        0,
        static_cast<int64_t>(std::llround(static_cast<double>(std::max(0.0f, m.emaFrameTimeMs)) * 100.0))
    );
    const int64_t speedHundredths = std::max<int64_t>(
        0,
        static_cast<int64_t>(std::llround(static_cast<double>(std::max(0.0f, m.lastExportSpeedX)) * 100.0))
    );
    const std::string safeTier = m.governorTier.empty() ? "MID" : m.governorTier;

    char buf[768];
    std::snprintf(
        buf,
        sizeof(buf),
        "{\"previewFps\":%lld.%lld,\"droppedFrames\":%lld,\"governorTier\":\"%s\","
        "\"governorCapPx\":%d,\"governorStepDowns\":%d,\"emaFrameTimeMs\":%lld.%02lld,"
        "\"quirkOpRateFailures\":%d,\"quirkMainHwFailures\":%d,\"quirkPipHwFailures\":%d,"
        "\"renderWidth\":%d,\"renderHeight\":%d,"
        "\"mainHwDecoders\":%d,\"mainSwDecoders\":%d,"
        "\"pipHwDecoders\":%d,\"pipSwDecoders\":%d,"
        "\"hasLastExport\":%s,\"lastExportWidth\":%d,\"lastExportHeight\":%d,"
        "\"lastExportEncoderIsHw\":%s,\"lastExportRetryPass\":%d,"
        "\"lastExportSpeedX\":%lld.%02lld}",
        static_cast<long long>(fpsTenths / 10),
        static_cast<long long>(fpsTenths % 10),
        static_cast<long long>(std::max<int64_t>(0, m.droppedFrames)),
        safeTier.c_str(),
        m.governorCapPx,
        std::max<int32_t>(0, m.governorStepDowns),
        static_cast<long long>(emaHundredths / 100),
        static_cast<long long>(emaHundredths % 100),
        std::max<int32_t>(0, m.quirkOpRateFailures),
        std::max<int32_t>(0, m.quirkMainHwFailures),
        std::max<int32_t>(0, m.quirkPipHwFailures),
        m.renderWidth,
        m.renderHeight,
        m.mainHwDecoders,
        m.mainSwDecoders,
        m.pipHwDecoders,
        m.pipSwDecoders,
        m.hasLastExport ? "true" : "false",
        m.lastExportWidth,
        m.lastExportHeight,
        m.lastExportEncoderIsHw ? "true" : "false",
        m.lastExportRetryPass,
        static_cast<long long>(speedHundredths / 100),
        static_cast<long long>(speedHundredths % 100)
    );
    return std::string(buf);
}

} // namespace flowcut
