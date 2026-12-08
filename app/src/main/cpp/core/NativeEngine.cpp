#include "core/NativeEngine.h"

#include <android/log.h>
#include <oboe/Oboe.h>

#ifndef FLOWCUT_HAS_FFMPEG
#define FLOWCUT_HAS_FFMPEG 0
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
      surfaceSlots_(std::make_unique<NativeSurfaceSlotManager>()) {}

NativeEngine::~NativeEngine() {
    releaseVideoPool();
    if (surfaceSlots_) surfaceSlots_->releaseAll();
    releaseAudio();
}

NativeEngine* NativeEngine::create() {
    auto* engine = new NativeEngine();
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "NativeEngine created (abi=%s, ffmpeg=%d, oboe=%s)",
        FLOWCUT_ABI_NAME,
        FLOWCUT_HAS_FFMPEG,
        oboe::getVersionText()
    );
    return engine;
}

void NativeEngine::destroy(NativeEngine* engine) {
    if (engine == nullptr) return;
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

bool NativeEngine::configureAudioTracks(const std::vector<NativeAudioTrackSpec>& specs) {
    if (!trackDecoder_) return false;
    return trackDecoder_->configureTracks(specs);
}

bool NativeEngine::play() {
    masterClock_.play();
    if (trackDecoder_) trackDecoder_->notifySeekOrWake();
    if (videoPool_) videoPool_->notifyPlaybackStateChanged();
    if (oboeMixer_) return oboeMixer_->startPlayback();
    return false;
}

void NativeEngine::pause() {
    masterClock_.pause();
    if (oboeMixer_) oboeMixer_->pausePlayback();
    if (videoPool_) videoPool_->notifyPlaybackStateChanged();
}

void NativeEngine::seekTo(int64_t timelineUs) {
    masterClock_.seekTo(timelineUs);
    if (oboeMixer_) oboeMixer_->onSeek();
    if (trackDecoder_) trackDecoder_->notifySeekOrWake();
    if (videoPool_) videoPool_->notifySeek();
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
    if (videoPool_) videoPool_->configure(maxHardwareDecoders);
}

bool NativeEngine::attachVideoLayer(const NativeVideoLayerSpec& spec, ANativeWindow* window) {
    if (!videoPool_) return false;
    return videoPool_->attachLayer(spec, window);
}

void NativeEngine::detachVideoLayer(int32_t layerId) {
    if (videoPool_) videoPool_->detachLayer(layerId);
}

void NativeEngine::updateVisibleWindow(int64_t timelineUs) {
    if (videoPool_) videoPool_->updateTimelineWindow(timelineUs);
}

NativeLayerStats NativeEngine::getLayerStats(int32_t layerId) const {
    if (!videoPool_) return NativeLayerStats{};
    return videoPool_->getLayerStats(layerId);
}

void NativeEngine::releaseVideoPool() {
    if (videoPool_) videoPool_->releaseAll();
}

bool NativeEngine::initGl(int32_t shortSideCapPx, int32_t outOesTexIds[NativeGlCompositor::kMaxSlots]) {
    if (!glCompositor_ || !surfaceSlots_) return false;
    if (!glCompositor_->onSurfaceCreated(shortSideCapPx)) {
        return false;
    }
    surfaceSlots_->onGlContextCreated(outOesTexIds);
    return true;
}

void NativeEngine::resizeGl(int32_t viewWidth, int32_t viewHeight, int32_t shortSideCapPx) {
    if (glCompositor_) glCompositor_->onSurfaceChanged(viewWidth, viewHeight, shortSideCapPx);
}

bool NativeEngine::attachSlotSurfaceTexture(int32_t slotIndex, ASurfaceTexture* surfaceTexture) {
    if (!surfaceSlots_) {
        if (surfaceTexture != nullptr) ASurfaceTexture_release(surfaceTexture);
        return false;
    }
    return surfaceSlots_->attachSurfaceTexture(slotIndex, surfaceTexture);
}

void NativeEngine::markSlotFrameAvailable(int32_t slotIndex) noexcept {
    if (surfaceSlots_) surfaceSlots_->markSlotFrameAvailable(slotIndex);
}

bool NativeEngine::hasFirstMainFrame() const noexcept {
    return surfaceSlots_ && surfaceSlots_->hasFirstMainFrame();
}

void NativeEngine::updateLayerTransforms(const float* packedTransforms, int32_t slotCount) {
    if (glCompositor_) glCompositor_->updateLayerTransforms(packedTransforms, slotCount);
}

void NativeEngine::renderFrame() {
    if (!surfaceSlots_ || !videoPool_ || !glCompositor_) return;
    surfaceSlots_->renderFrame(masterClock_, *videoPool_, *glCompositor_);
}

void NativeEngine::releaseGl() {
    if (surfaceSlots_) surfaceSlots_->releaseGl();
    if (glCompositor_) glCompositor_->release();
}

} // namespace flowcut
