#include "core/NativeEngine.h"

#include <android/log.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <array>
#include <cstdio>
#include <unordered_map>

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
} // namespace

NativeEngine::NativeEngine()
    : trackDecoder_(std::make_unique<NativeAudioTrackDecoder>(masterClock_)),
      oboeMixer_(std::make_unique<NativeOboeMixer>(masterClock_, *trackDecoder_)),
      videoPool_(std::make_unique<NativeDecoderPool>(masterClock_)),
      glCompositor_(std::make_unique<NativeGlCompositor>()),
      surfaceSlots_(std::make_unique<NativeSurfaceSlotManager>()),
      renderThread_(std::make_unique<NativeRenderThread>(
          masterClock_, *videoPool_, *glCompositor_, *surfaceSlots_
      )) {}

NativeEngine::~NativeEngine() {
    shutdown();
}

void NativeEngine::shutdown() {
    if (shutdownDone_.exchange(true, std::memory_order_acq_rel)) {
        return;
    }

    masterClock_.pause();
    if (renderThread_) {
        renderThread_->setPlaying(false);
        renderThread_->detachWindowSync();
        renderThread_->stopSync();
    }
    releaseVideoPool();
    if (surfaceSlots_) {
        surfaceSlots_->releaseAll();
    }
    releaseAudio();
    timelineGraph_.clear();

    __android_log_print(ANDROID_LOG_INFO, kLogTag, "NativeEngine shutdown complete");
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
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Failed to deserialize NativeTimelineSnapshot (%zu bytes)", sizeBytes);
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
    // 1) Detach only Removed or MediaChanged decoders; update TransformOrParamsOnly in-place (ZERO teardown!)
    if (videoPool_) {
        std::unordered_map<int32_t, const NativeVideoItem*> byId;
        byId.reserve(snapshot.mainClips.size() + snapshot.overlayClips.size());
        for (const auto& c : snapshot.mainClips) byId.emplace(c.itemId, &c);
        for (const auto& o : snapshot.overlayClips) byId.emplace(o.itemId, &o);

        for (const auto& change : diff.videoChanges) {
            if (change.kind == NativeClipDiffKind::Removed ||
                change.kind == NativeClipDiffKind::MediaChanged) {
                videoPool_->detachLayer(change.itemId);
            } else if (change.kind == NativeClipDiffKind::TransformOrParamsOnly) {
                auto it = byId.find(change.itemId);
                if (it != byId.end()) {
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

    // 2) Update compositor slot transforms directly from snapshot (slot 0 = Main, slots 1..4 = PiPs)
    if (glCompositor_) {
        std::array<float, NativeGlCompositor::kMaxSlots * NativeGlCompositor::kFloatsPerTransform> packed{};
        auto packSlot = [&packed](int slot, const NativeClipTransform& tr, bool visible) {
            const int base = slot * NativeGlCompositor::kFloatsPerTransform;
            packed[base + 0] = tr.centerX;
            packed[base + 1] = tr.centerY;
            packed[base + 2] = tr.scaleX;
            packed[base + 3] = tr.scaleY;
            packed[base + 4] = tr.rotationRad;
            packed[base + 5] = tr.cropL;
            packed[base + 6] = tr.cropT;
            packed[base + 7] = tr.cropR;
            packed[base + 8] = tr.cropB;
            packed[base + 9] = visible ? tr.opacity : 0.0f;
            packed[base + 10] = visible ? 1.0f : 0.0f;
        };

        NativeClipTransform defaultHidden;
        defaultHidden.visible = false;
        defaultHidden.opacity = 0.0f;

        if (!snapshot.mainClips.empty()) {
            const auto& mainClip = snapshot.mainClips.front();
            packSlot(0, mainClip.transform, mainClip.transform.visible);
        } else {
            packSlot(0, defaultHidden, false);
        }

        const int pipSlots = NativeGlCompositor::kMaxSlots - 1;
        for (int i = 0; i < pipSlots; ++i) {
            if (static_cast<size_t>(i) < snapshot.overlayClips.size()) {
                const auto& ov = snapshot.overlayClips[static_cast<size_t>(i)];
                packSlot(i + 1, ov.transform, ov.transform.visible);
            } else {
                packSlot(i + 1, defaultHidden, false);
            }
        }

        glCompositor_->updateLayerTransforms(packed.data(), NativeGlCompositor::kMaxSlots);
    }
}

bool NativeEngine::attachDisplaySurface(
    ANativeWindow* window,
    int32_t width,
    int32_t height,
    int32_t shortSideCapPx,
    int32_t outOesTexIds[NativeGlCompositor::kMaxSlots]
) {
    if (shutdownDone_.load(std::memory_order_acquire) || !renderThread_ || window == nullptr) {
        return false;
    }
    return renderThread_->attachWindowSync(window, width, height, shortSideCapPx, outOesTexIds);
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
    if (shutdownDone_.load(std::memory_order_acquire) || !trackDecoder_) return false;
    return trackDecoder_->configureTracks(specs);
}

bool NativeEngine::play() {
    if (shutdownDone_.load(std::memory_order_acquire)) return false;
    masterClock_.play();
    if (trackDecoder_) trackDecoder_->notifySeekOrWake();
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
    if (oboeMixer_) oboeMixer_->onSeek();
    if (trackDecoder_) trackDecoder_->notifySeekOrWake();
    if (videoPool_) videoPool_->notifySeek();
    if (renderThread_) renderThread_->requestRender();
}

void NativeEngine::setPlaybackRate(float rate) {
    masterClock_.setPlaybackRate(rate);
}

int64_t NativeEngine::getMasterClockUs() const noexcept {
    return masterClock_.getCurrentTimelineUs();
}

void NativeEngine::releaseAudio() {
    masterClock_.pause();
    if (oboeMixer_) oboeMixer_->release();
    if (trackDecoder_) trackDecoder_->releaseAll();
}

void NativeEngine::configureVideoPool(int32_t maxHardwareDecoders) {
    if (shutdownDone_.load(std::memory_order_acquire) || !videoPool_) return;
    videoPool_->configure(maxHardwareDecoders);
}

bool NativeEngine::attachVideoLayer(const NativeVideoLayerSpec& spec, ANativeWindow* window) {
    if (shutdownDone_.load(std::memory_order_acquire) || !videoPool_) return false;
    const bool ok = videoPool_->attachLayer(spec, window);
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

bool NativeEngine::initGl(int32_t shortSideCapPx, int32_t outOesTexIds[NativeGlCompositor::kMaxSlots]) {
    if (shutdownDone_.load(std::memory_order_acquire) || !renderThread_) return false;
    if (!renderThread_->start(shortSideCapPx)) {
        return false;
    }
    return renderThread_->getOesTexIds(outOesTexIds);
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

} // namespace flowcut
