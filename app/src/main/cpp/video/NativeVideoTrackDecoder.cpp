#include "video/NativeVideoTrackDecoder.h"

#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaError.h>
#include <media/NdkMediaFormat.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <utility>

#include "codec/NativeDeviceQuirkRegistry.h"
#include "video/NativeColorConversion.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutNativeDiag";
constexpr int64_t kDequeueTimeoutUs = 3000;
constexpr int kMaxFeedPerTick = 8;
constexpr int kMaxDrainPerTick = 16;

// Globally monotonic generation counter shared across all SW decoder instances so
// reusing Surface slots (0 <-> 5) never stalls a new clip behind an older clip's slot generation.
std::atomic<uint64_t> gGlobalSwFrameSeq{0};

int64_t resolveFileLength(int fd, int64_t requested) {
    if (requested > 0) return requested;
    struct stat st {};
    if (::fstat(fd, &st) == 0 && st.st_size > 0) return static_cast<int64_t>(st.st_size);
    const off_t endPos = ::lseek(fd, 0, SEEK_END);
    if (endPos > 0) {
        ::lseek(fd, 0, SEEK_SET);
        return static_cast<int64_t>(endPos);
    }
    return 0x7fffffffLL;
}

int64_t monotonicNowMs() noexcept {
    return NativeMasterClock::monotonicNowNs() / 1000000LL;
}

const char* routeDecisionName(NativeDecodeRouteDecision decision) noexcept {
    switch (decision) {
        case NativeDecodeRouteDecision::UseHardware: return "USE_HW";
        case NativeDecodeRouteDecision::ForceSoftwareHdrOr10Bit: return "SW_HDR_10BIT";
        case NativeDecodeRouteDecision::ForceSoftwareDeviceQuirk: return "SW_DEVICE_QUIRK";
        case NativeDecodeRouteDecision::ForceSoftwareRuntimeLearned: return "SW_RUNTIME_LEARNED";
        case NativeDecodeRouteDecision::ForceSoftwareUnsupportedProfile: return "SW_UNSUPPORTED";
        default: return "UNKNOWN";
    }
}

AMediaFormat* buildHardwareMediaFormat(
    const NativeDemuxerStreamInfo& info,
    const std::vector<uint8_t>& csd,
    bool includeOperatingRate,
    float targetMaxFps
) {
    AMediaFormat* fmt = AMediaFormat_new();
    if (fmt == nullptr) return nullptr;

    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, info.videoMimeType.c_str());
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, info.width);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, info.height);
    if (info.durationUs > 0) {
        AMediaFormat_setInt64(fmt, AMEDIAFORMAT_KEY_DURATION, info.durationUs);
    }
    if (info.rotationDegrees != 0) {
        AMediaFormat_setInt32(fmt, "rotation-degrees", info.rotationDegrees);
    }
    if (!csd.empty()) {
        AMediaFormat_setBuffer(fmt, "csd-0", csd.data(), csd.size());
    }
    if (includeOperatingRate) {
        const float opRate = (targetMaxFps > 0.0f) ? targetMaxFps : 60.0f;
        AMediaFormat_setFloat(fmt, "operating-rate", opRate);
    }
    return fmt;
}

void computeBoundedSwPreviewSize(
    int32_t srcW,
    int32_t srcH,
    int32_t maxShortSidePx,
    int32_t& outW,
    int32_t& outH
) noexcept {
    const int32_t safeW = std::max<int32_t>(2, srcW);
    const int32_t safeH = std::max<int32_t>(2, srcH);
    const int32_t safeCap = std::clamp<int32_t>(maxShortSidePx, 240, 1080);
    const int32_t shortSide = std::min(safeW, safeH);
    if (shortSide <= safeCap) {
        outW = std::max<int32_t>(2, safeW & ~1);
        outH = std::max<int32_t>(2, safeH & ~1);
        return;
    }
    const double scale = static_cast<double>(safeCap) / static_cast<double>(shortSide);
    outW = std::max<int32_t>(2, static_cast<int32_t>(std::llround(safeW * scale)) & ~1);
    outH = std::max<int32_t>(2, static_cast<int32_t>(std::llround(safeH * scale)) & ~1);
}

} // namespace

struct NativeVideoTrackDecoder::FfmpegSwContext {
    AVCodecContext* codecCtx = nullptr;
    SwsContext* swsCtx = nullptr;
    AVPacket* packet = nullptr;
    AVFrame* frame = nullptr;
    AVFrame* rgbaFrame = nullptr;
    std::vector<uint8_t> swBackBuffer;
    int swsSrcWidth = 0;
    int swsSrcHeight = 0;
    int swsDstWidth = 0;
    int swsDstHeight = 0;
    AVPixelFormat swsSrcFmt = AV_PIX_FMT_NONE;
    bool hasPendingPacket = false;

    ~FfmpegSwContext() {
        if (swsCtx) sws_freeContext(swsCtx);
        if (rgbaFrame) av_frame_free(&rgbaFrame);
        if (frame) av_frame_free(&frame);
        if (packet) av_packet_free(&packet);
        if (codecCtx) avcodec_free_context(&codecCtx);
    }
};

NativeVideoTrackDecoder::NativeVideoTrackDecoder(
    const NativeVideoLayerSpec& spec,
    ANativeWindow* window,
    const NativeMasterClock& masterClock,
    bool forceSoftware,
    std::function<void()> onSwFrameReady,
    int32_t swMaxShortSidePx,
    int32_t swThreadCount
) : spec_(spec),
    liveTimelineStartUs_(spec.timelineStartUs),
    liveTimelineEndUs_(spec.timelineEndUs),
    masterClock_(masterClock),
    forceSoftware_(forceSoftware || spec.preferSoftwareDecode),
    onSwFrameReady_(std::move(onSwFrameReady)) {
    const int32_t defaultShortSide = spec.isMain ? 720 : 540;
    swMaxShortSidePx_.store(
        std::clamp<int32_t>(swMaxShortSidePx > 0 ? swMaxShortSidePx : defaultShortSide, 240, 1080),
        std::memory_order_release
    );
    const int32_t hwCores = std::max<int32_t>(2, static_cast<int32_t>(std::thread::hardware_concurrency()));
    const int32_t defaultThreads = spec.isMain ? std::clamp<int32_t>(hwCores, 2, 4) : 2;
    swThreadCount_.store(
        std::clamp<int32_t>(swThreadCount > 0 ? swThreadCount : defaultThreads, 1, 4),
        std::memory_order_release
    );
    const int64_t timelineDurUs = std::max<int64_t>(0, spec.timelineEndUs - spec.timelineStartUs);
    const int32_t rateScaled = (spec.playbackRate > 0.001f)
        ? std::max<int32_t>(1, static_cast<int32_t>(std::llround(static_cast<double>(spec.playbackRate) * 1000.0)))
        : 1000;
    const int64_t estimatedSrcSpan =
        (timelineDurUs / 1000) * static_cast<int64_t>(rateScaled) +
        ((timelineDurUs % 1000) * static_cast<int64_t>(rateScaled)) / 1000;
    liveTimeMap_ = NativeTimeMap::fromLinear(
        std::max<int64_t>(0, spec.sourceInUs),
        std::max<int64_t>(0, spec.sourceInUs) + std::max<int64_t>(0, estimatedSrcSpan),
        rateScaled,
        1000,
        false
    );
    if (spec.fd >= 0) {
        dupFd_ = ::dup(spec.fd);
        if (dupFd_ >= 0) {
            resolvedLength_ = resolveFileLength(dupFd_, spec.length);
        }
    }
    if (window != nullptr) {
        ANativeWindow_acquire(window);
        window_ = window;
    }
}

NativeVideoTrackDecoder::~NativeVideoTrackDecoder() {
    stopAndRelease();
}

bool NativeVideoTrackDecoder::start() {
    if (dupFd_ < 0 || !spec_.isValid()) {
        return false;
    }
    stopRequested_.store(false, std::memory_order_release);
    if (!workerThread_.joinable()) {
        workerThread_ = std::thread(&NativeVideoTrackDecoder::decodeLoop, this);
    }
    return true;
}

void NativeVideoTrackDecoder::requestStopAsync() noexcept {
    stopRequested_.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(wakeMutex_);
        localWakeToken_.fetch_add(1, std::memory_order_release);
    }
    wakeCv_.notify_all();
}

void NativeVideoTrackDecoder::stopAndRelease() {
    requestStopAsync();
    if (workerThread_.joinable()) {
        workerThread_.join();
    }

    closeAllBackends();

    if (window_ != nullptr) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }

    if (dupFd_ >= 0) {
        ::close(dupFd_);
        dupFd_ = -1;
    }

    activeMode_.store(static_cast<int32_t>(NativeDecodeMode::NONE), std::memory_order_release);
    isStalled_.store(false, std::memory_order_release);
}

void NativeVideoTrackDecoder::notifyWake() {
    {
        std::lock_guard<std::mutex> lock(wakeMutex_);
        localWakeToken_.fetch_add(1, std::memory_order_release);
    }
    wakeCv_.notify_one();
}

void NativeVideoTrackDecoder::notifySeek() {
    forceReseekRequested_.store(true, std::memory_order_release);
    notifyWake();
}

void NativeVideoTrackDecoder::setPrewarmMode(bool prewarm) {
    const bool prev = prewarmMode_.exchange(prewarm, std::memory_order_acq_rel);
    if (prev != prewarm) {
        if (prewarm) {
            prewarmFrameRendered_.store(false, std::memory_order_release);
        }
        notifyWake();
    }
}

void NativeVideoTrackDecoder::setScrubbing(bool scrubbing) {
    const bool prev = scrubbing_.exchange(scrubbing, std::memory_order_acq_rel);
    if (prev != scrubbing) {
        notifyWake();
    }
}

void NativeVideoTrackDecoder::setSwDecodeBudget(int32_t maxShortSidePx, int32_t threadCount) noexcept {
    if (maxShortSidePx > 0) {
        swMaxShortSidePx_.store(std::clamp<int32_t>(maxShortSidePx, 240, 1080), std::memory_order_release);
    }
    if (threadCount > 0) {
        swThreadCount_.store(std::clamp<int32_t>(threadCount, 1, 4), std::memory_order_release);
    }
}

bool NativeVideoTrackDecoder::copyLatestSwFrameIfNewer(
    uint64_t lastGeneration,
    NativeSwRgbaFrame& outFrame
) const {
    std::lock_guard<std::mutex> lock(swFrameMutex_);
    if (swFrameConsumed_ || swFrameMailbox_.generation == 0 || swFrameMailbox_.generation <= lastGeneration) {
        return false;
    }
    if (!swFrameMailbox_.valid()) {
        return false;
    }
    // Recycled 2-buffer ping-pong exchange: zero heap allocation / zero memcpy.
    outFrame.width = swFrameMailbox_.width;
    outFrame.height = swFrameMailbox_.height;
    outFrame.ptsUs = swFrameMailbox_.ptsUs;
    outFrame.rotationDegrees = swFrameMailbox_.rotationDegrees;
    outFrame.generation = swFrameMailbox_.generation;
    outFrame.rgba.swap(swFrameMailbox_.rgba);
    swFrameConsumed_ = true;
    return true;
}

NativeLayerStats NativeVideoTrackDecoder::getStats() const noexcept {
    NativeLayerStats s;
    s.activeMode = activeMode();
    s.droppedFrames = droppedFrames_.load(std::memory_order_relaxed);
    s.renderedFrames = renderedFrames_.load(std::memory_order_relaxed);
    s.lastPtsUs = lastPtsUs_.load(std::memory_order_relaxed);
    s.isStalled = isStalled_.load(std::memory_order_relaxed);
    return s;
}

NativeDecodeMode NativeVideoTrackDecoder::activeMode() const noexcept {
    return static_cast<NativeDecodeMode>(activeMode_.load(std::memory_order_acquire));
}

bool NativeVideoTrackDecoder::isUsingHardware() const noexcept {
    return activeMode() == NativeDecodeMode::HW_MEDIACODEC;
}

void NativeVideoTrackDecoder::updateTimingSpec(
    int64_t timelineStartUs,
    int64_t timelineEndUs,
    const NativeTimeMap& timeMap
) {
    {
        std::lock_guard<std::mutex> lock(timingMutex_);
        liveTimelineStartUs_ = std::max<int64_t>(0, timelineStartUs);
        liveTimelineEndUs_ = std::max<int64_t>(liveTimelineStartUs_, timelineEndUs);
        liveTimeMap_ = timeMap;
    }
    forceReseekRequested_.store(true, std::memory_order_release);
    notifyWake();
}

int64_t NativeVideoTrackDecoder::mapTimelineToSourceUs(int64_t timelineUs) const noexcept {
    std::lock_guard<std::mutex> lock(timingMutex_);
    const int64_t clamped = std::clamp(timelineUs, liveTimelineStartUs_, liveTimelineEndUs_);
    const int64_t localUs = std::max<int64_t>(0, clamped - liveTimelineStartUs_);
    if (!liveTimeMap_.empty()) {
        return std::max<int64_t>(0, liveTimeMap_.timelineToSourceUs(localUs));
    }
    const double rate = (spec_.playbackRate > 0.01f) ? static_cast<double>(spec_.playbackRate) : 1.0;
    const int64_t offsetUs = static_cast<int64_t>(
        std::llround(static_cast<double>(localUs) * rate)
    );
    return std::max<int64_t>(0, spec_.sourceInUs + offsetUs);
}

int64_t NativeVideoTrackDecoder::computeWallSleepUs(int64_t earlySourceUs, int64_t timelineUs) const noexcept {
    if (earlySourceUs <= video_policy::kEarlyPresentMarginUs) {
        return 0;
    }
    double clipSpeed = 1.0;
    {
        std::lock_guard<std::mutex> lock(timingMutex_);
        const int64_t clamped = std::clamp(timelineUs, liveTimelineStartUs_, liveTimelineEndUs_);
        const int64_t localUs = std::max<int64_t>(0, clamped - liveTimelineStartUs_);
        if (!liveTimeMap_.empty()) {
            const float segSpeed = liveTimeMap_.effectiveSpeedAt(localUs);
            clipSpeed = (segSpeed > 0.0f) ? static_cast<double>(segSpeed) : 1.0;
        } else if (spec_.playbackRate > 0.01f) {
            clipSpeed = static_cast<double>(spec_.playbackRate);
        }
    }
    const float masterRate = masterClock_.getPlaybackRate();
    const double clockSpeed = (masterRate > 0.01f) ? static_cast<double>(masterRate) : 1.0;
    const double effectiveSpeed = std::max(0.1, clipSpeed * clockSpeed);
    const int64_t wallEarlyUs = static_cast<int64_t>(
        std::llround(static_cast<double>(earlySourceUs) / effectiveSpeed)
    );
    return std::clamp<int64_t>(wallEarlyUs - 2000, 0, 150000);
}

bool NativeVideoTrackDecoder::isCodecFatalError(int64_t status) const noexcept {
    if (status == AMEDIACODEC_ERROR_INSUFFICIENT_RESOURCE ||
        status == AMEDIACODEC_ERROR_RECLAIMED) {
        return true;
    }
    if (status < 0 &&
        status != AMEDIACODEC_INFO_TRY_AGAIN_LATER &&
        status != AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED &&
        status != AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
        return true;
    }
    return false;
}

bool NativeVideoTrackDecoder::shouldPaceFrame(int64_t nowMs) const noexcept {
    float maxFps = spec_.targetMaxFps;
    const NativeDecodeMode mode = activeMode();
    if (!spec_.isMain && (mode == NativeDecodeMode::SW_FFMPEG || mode == NativeDecodeMode::SW_MEDIACODEC)) {
        if (maxFps <= 0.0f || maxFps > video_policy::kDefaultSwPipMaxFps) {
            maxFps = video_policy::kDefaultSwPipMaxFps;
        }
    }
    if (maxFps <= 0.0f || lastRenderedMonoMs_ <= 0) return false;
    const int64_t minIntervalMs = static_cast<int64_t>(1000.0f / maxFps);
    return (nowMs - lastRenderedMonoMs_) < minIntervalMs;
}

void NativeVideoTrackDecoder::closeMediaCodecBackend() {
    if (codec_ != nullptr) {
        AMediaCodec_stop(codec_);
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
    }
    if (hwPacket_ != nullptr) {
        av_packet_free(&hwPacket_);
        hwPacket_ = nullptr;
    }
    demuxer_.close();
    inputEos_ = false;
    outputEos_ = false;
}

void NativeVideoTrackDecoder::closeFfmpegSwBackend() {
    ffmpegSw_.reset();
    demuxer_.close();
    inputEos_ = false;
    outputEos_ = false;
}

void NativeVideoTrackDecoder::closeAllBackends() {
    closeMediaCodecBackend();
    closeFfmpegSwBackend();
}

bool NativeVideoTrackDecoder::openHardwareCodec() {
    closeAllBackends();
    if (dupFd_ < 0 || window_ == nullptr) return false;

    if (!demuxer_.openFromFd(dupFd_, resolvedLength_, false)) {
        return false;
    }
    if (!demuxer_.selectStream(NativeMediaKind::Video, /*enableBitstreamFilter=*/true)) {
        demuxer_.close();
        return false;
    }

    const NativeDemuxerStreamInfo& info = demuxer_.streamInfo();
    if (!info.hasVideo || info.videoMimeType.empty() || info.width <= 0 || info.height <= 0) {
        demuxer_.close();
        return false;
    }

    videoMime_ = info.videoMimeType;
    videoWidth_ = info.width;
    videoHeight_ = info.height;
    videoRotationDegrees_ = info.rotationDegrees;

    // Consult NativeDeviceQuirkRegistry upfront (SoC rules, HDR/10-bit, runtime learner).
    const auto& registry = NativeDeviceQuirkRegistry::instance();
    const NativeDecodeRouteDecision route = registry.decideDecodeRoute(
        info.toColorInfo(),
        spec_.isMain,
        spec_.layerId
    );
    if (route != NativeDecodeRouteDecision::UseHardware) {
        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "QuirkRegistry routed layerId=%d (%s %dx%d %dbit) to SW_FFMPEG reason=%s",
            spec_.layerId,
            info.videoMimeType.c_str(),
            info.width,
            info.height,
            info.bitsPerComponent,
            routeDecisionName(route)
        );
        demuxer_.close();
        return false;
    }

    const NativeDeviceQuirks quirks = registry.currentQuirks();
    const bool allowOpRate = !spec_.disableOperatingRateKey && !quirks.disableOperatingRateKey;

    AMediaCodec* dec = AMediaCodec_createDecoderByType(info.videoMimeType.c_str());
    if (dec == nullptr) {
        NativeDeviceQuirkRegistry::instance().recordHwCodecFailure(
            info.videoMimeType, info.width, info.height, spec_.layerId, true, spec_.isMain
        );
        demuxer_.close();
        return false;
    }

    AMediaFormat* fmt = buildHardwareMediaFormat(info, demuxer_.activeCsd(), allowOpRate, spec_.targetMaxFps);
    if (fmt == nullptr) {
        AMediaCodec_delete(dec);
        demuxer_.close();
        return false;
    }

    media_status_t cfgStatus = AMediaCodec_configure(dec, fmt, window_, nullptr, 0);
    AMediaFormat_delete(fmt);

    if (cfgStatus != AMEDIA_OK && allowOpRate) {
        // Retry once without operating-rate key for OEM codecs that reject float operating-rate.
        AMediaFormat* cleanFmt = buildHardwareMediaFormat(info, demuxer_.activeCsd(), false, 0.0f);
        if (cleanFmt != nullptr) {
            cfgStatus = AMediaCodec_configure(dec, cleanFmt, window_, nullptr, 0);
            AMediaFormat_delete(cleanFmt);
            if (cfgStatus == AMEDIA_OK) {
                NativeDeviceQuirkRegistry::instance().recordOperatingRateFailure();
            }
        }
    }

    if (cfgStatus != AMEDIA_OK) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kLogTag,
            "HW AMediaCodec_configure failed (layer=%d mime=%s status=%d); learning & falling back to SW_FFMPEG",
            spec_.layerId, info.videoMimeType.c_str(), static_cast<int>(cfgStatus)
        );
        NativeDeviceQuirkRegistry::instance().recordHwCodecFailure(
            info.videoMimeType, info.width, info.height, spec_.layerId, true, spec_.isMain
        );
        AMediaCodec_delete(dec);
        demuxer_.close();
        return false;
    }

    const media_status_t startStatus = AMediaCodec_start(dec);
    if (startStatus != AMEDIA_OK) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kLogTag,
            "HW AMediaCodec_start failed (layer=%d mime=%s status=%d); learning & falling back to SW_FFMPEG",
            spec_.layerId, info.videoMimeType.c_str(), static_cast<int>(startStatus)
        );
        NativeDeviceQuirkRegistry::instance().recordHwCodecFailure(
            info.videoMimeType, info.width, info.height, spec_.layerId, true, spec_.isMain
        );
        AMediaCodec_delete(dec);
        demuxer_.close();
        return false;
    }

    hwPacket_ = av_packet_alloc();
    if (hwPacket_ == nullptr) {
        AMediaCodec_stop(dec);
        AMediaCodec_delete(dec);
        demuxer_.close();
        return false;
    }

    codec_ = dec;
    inputEos_ = false;
    outputEos_ = false;
    lastProgressMonoMs_ = monotonicNowMs();
    isStalled_.store(false, std::memory_order_release);
    activeMode_.store(static_cast<int32_t>(NativeDecodeMode::HW_MEDIACODEC), std::memory_order_release);

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "Layer open: layerId=%d slot=%d isMain=%d mode=HW_MEDIACODEC(FFmpegDemux) mime=%s %dx%d rot=%d",
        spec_.layerId, spec_.slotIndex, spec_.isMain ? 1 : 0,
        info.videoMimeType.c_str(), info.width, info.height, info.rotationDegrees
    );
    return true;
}

bool NativeVideoTrackDecoder::openFfmpegSwBackend() {
    closeAllBackends();
    if (dupFd_ < 0) return false;

    if (!demuxer_.openFromFd(dupFd_, resolvedLength_, false)) {
        return false;
    }
    if (!demuxer_.selectStream(NativeMediaKind::Video, /*enableBitstreamFilter=*/false)) {
        demuxer_.close();
        return false;
    }

    const AVCodecParameters* par = demuxer_.activeCodecParameters();
    if (par == nullptr) {
        demuxer_.close();
        return false;
    }

    const AVCodec* decoder = avcodec_find_decoder(par->codec_id);
    if (decoder == nullptr) {
        demuxer_.close();
        return false;
    }

    auto sw = std::make_unique<FfmpegSwContext>();
    sw->codecCtx = avcodec_alloc_context3(decoder);
    if (!sw->codecCtx) {
        demuxer_.close();
        return false;
    }
    if (avcodec_parameters_to_context(sw->codecCtx, par) < 0) {
        demuxer_.close();
        return false;
    }

    // Cap SW FFmpeg thread count per device tier (LOW: 2/1; MID/HIGH: clamp(cores,2,4)/2).
    sw->codecCtx->thread_count = std::clamp<int32_t>(
        swThreadCount_.load(std::memory_order_acquire), 1, 4
    );
    sw->codecCtx->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;

    if (avcodec_open2(sw->codecCtx, decoder, nullptr) < 0) {
        demuxer_.close();
        return false;
    }

    sw->packet = av_packet_alloc();
    sw->frame = av_frame_alloc();
    sw->rgbaFrame = av_frame_alloc();
    if (!sw->packet || !sw->frame || !sw->rgbaFrame) {
        demuxer_.close();
        return false;
    }

    const NativeDemuxerStreamInfo& info = demuxer_.streamInfo();
    videoMime_ = info.videoMimeType;
    videoWidth_ = info.width;
    videoHeight_ = info.height;
    videoRotationDegrees_ = info.rotationDegrees;

    ffmpegSw_ = std::move(sw);
    inputEos_ = false;
    outputEos_ = false;
    lastProgressMonoMs_ = monotonicNowMs();
    isStalled_.store(false, std::memory_order_release);
    activeMode_.store(static_cast<int32_t>(NativeDecodeMode::SW_FFMPEG), std::memory_order_release);

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "Layer open: layerId=%d slot=%d isMain=%d mode=SW_FFMPEG(GL_TEXTURE_2D) codec=%s %dx%d rot=%d",
        spec_.layerId, spec_.slotIndex, spec_.isMain ? 1 : 0,
        info.videoCodecName.c_str(), info.width, info.height, info.rotationDegrees
    );
    return true;
}

bool NativeVideoTrackDecoder::openSoftwareFallback() {
    swFallbackAttempted_ = true;
    return openFfmpegSwBackend();
}

void NativeVideoTrackDecoder::seekActiveBackend(int64_t targetSourceUs) {
    const int64_t safeTarget = std::max<int64_t>(0, targetSourceUs);
    lastDecodedSourceUs_ = -1;
    lastHardSeekSourceUs_ = safeTarget;
    lastHardSeekMonoMs_ = monotonicNowMs();
    const NativeDecodeMode mode = activeMode();
    if (mode == NativeDecodeMode::HW_MEDIACODEC) {
        if (demuxer_.isOpen() && codec_ != nullptr) {
            demuxer_.seekToUs(safeTarget);
            AMediaCodec_flush(codec_);
            inputEos_ = false;
            outputEos_ = false;
            lastProgressMonoMs_ = monotonicNowMs();
        }
    } else if (mode == NativeDecodeMode::SW_FFMPEG && ffmpegSw_ && ffmpegSw_->codecCtx) {
        if (demuxer_.isOpen()) {
            demuxer_.seekToUs(safeTarget);
            avcodec_flush_buffers(ffmpegSw_->codecCtx);
            if (ffmpegSw_->hasPendingPacket && ffmpegSw_->packet != nullptr) {
                av_packet_unref(ffmpegSw_->packet);
                ffmpegSw_->hasPendingPacket = false;
            }
            inputEos_ = false;
            outputEos_ = false;
            lastProgressMonoMs_ = monotonicNowMs();
        }
    }
}

void NativeVideoTrackDecoder::publishSwRgbaFrameSwap(
    std::vector<uint8_t>& backBuffer,
    int32_t width,
    int32_t height,
    int64_t ptsUs,
    int32_t rotationDegrees
) {
    if (width <= 0 || height <= 0) return;
    const size_t expectedBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 4u;
    if (backBuffer.size() < expectedBytes) return;

    {
        std::lock_guard<std::mutex> lock(swFrameMutex_);
        swFrameMailbox_.rgba.swap(backBuffer);
        swFrameMailbox_.width = width;
        swFrameMailbox_.height = height;
        swFrameMailbox_.ptsUs = ptsUs;
        swFrameMailbox_.rotationDegrees = rotationDegrees;
        swFrameCounter_ = gGlobalSwFrameSeq.fetch_add(1, std::memory_order_acq_rel) + 1;
        swFrameMailbox_.generation = swFrameCounter_;
        swFrameConsumed_ = false;
    }

    if (onSwFrameReady_) {
        onSwFrameReady_();
    }
}

bool NativeVideoTrackDecoder::stepMediaCodec(
    int64_t targetSourceUs,
    bool playing,
    bool forceExactFrame,
    bool fastKeyframeSnap
) {
    if (codec_ == nullptr || !demuxer_.isOpen() || hwPacket_ == nullptr) return false;

    // 1) Feed available Annex-B packets non-blockingly so B-frame/DPB pipelines never starve.
    bool fedAnyInput = false;
    for (int feedIter = 0;
         feedIter < kMaxFeedPerTick && !inputEos_ && !stopRequested_.load(std::memory_order_acquire);
         ++feedIter) {
        if (fastKeyframeSnap && masterClock_.getSeekGeneration() != observedSeekGen_) {
            // Latest-wins fast-scrub coalescing: abort stale GOP decode immediately when a newer scrub arrived.
            return true;
        }
        const ssize_t inIdx = AMediaCodec_dequeueInputBuffer(codec_, 0);
        if (inIdx == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
            break;
        }
        if (isCodecFatalError(static_cast<int64_t>(inIdx))) {
            return false;
        }
        if (inIdx < 0) {
            break;
        }

        size_t bufSize = 0;
        uint8_t* buf = AMediaCodec_getInputBuffer(codec_, static_cast<size_t>(inIdx), &bufSize);
        if (buf == nullptr || bufSize == 0) {
            break;
        }

        int64_t pktPtsUs = 0;
        bool isKeyframe = false;
        const int readStatus = demuxer_.readNextPacket(hwPacket_, pktPtsUs, isKeyframe);
        if (readStatus <= 0) {
            AMediaCodec_queueInputBuffer(
                codec_, static_cast<size_t>(inIdx), 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM
            );
            inputEos_ = true;
            fedAnyInput = true;
            break;
        }
        const size_t copyBytes = std::min<size_t>(
            bufSize,
            static_cast<size_t>(std::max<int>(0, hwPacket_->size))
        );
        if (copyBytes > 0 && hwPacket_->data != nullptr) {
            std::memcpy(buf, hwPacket_->data, copyBytes);
        }
        const uint32_t flags = isKeyframe ? AMEDIACODEC_BUFFER_FLAG_KEY_FRAME : 0u;
        const media_status_t qRes = AMediaCodec_queueInputBuffer(
            codec_,
            static_cast<size_t>(inIdx),
            0,
            copyBytes,
            static_cast<uint64_t>(std::max<int64_t>(0, pktPtsUs)),
            flags
        );
        av_packet_unref(hwPacket_);
        if (isCodecFatalError(static_cast<int64_t>(qRes))) return false;
        fedAnyInput = true;
    }

    // 2) Drain output buffers with aggressive audio-master late-frame drop & fast scrub keyframe-snap.
    for (int iter = 0; iter < kMaxDrainPerTick && !stopRequested_.load(std::memory_order_acquire); ++iter) {
        if (fastKeyframeSnap && masterClock_.getSeekGeneration() != observedSeekGen_) {
            return true;
        }
        AMediaCodecBufferInfo info{};
        const int64_t outTimeoutUs = (iter == 0 && !fedAnyInput) ? kDequeueTimeoutUs : 0;
        const ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(codec_, &info, outTimeoutUs);
        if (outIdx == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
            break;
        }
        if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED ||
            outIdx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            continue;
        }
        if (isCodecFatalError(static_cast<int64_t>(outIdx))) {
            return false;
        }
        if (outIdx < 0) {
            break;
        }

        const int64_t nowMs = monotonicNowMs();
        lastProgressMonoMs_ = nowMs;
        isStalled_.store(false, std::memory_order_release);

        if ((info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0) {
            outputEos_ = true;
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
            break;
        }

        const int64_t ptsUs = info.presentationTimeUs;
        lastDecodedSourceUs_ = ptsUs;
        if (playing) {
            const int64_t liveTimelineUs = masterClock_.getCurrentTimelineUs();
            const int64_t liveTargetUs = mapTimelineToSourceUs(liveTimelineUs);
            const int64_t lagUs = liveTargetUs - ptsUs;
            if (!inputEos_ && lagUs > video_policy::kLateDropThresholdUs) {
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                droppedFrames_.fetch_add(1, std::memory_order_relaxed);
                if (lagUs > video_policy::kHardSeekThresholdUs &&
                    (nowMs - lastHardSeekMonoMs_) >= video_policy::kCatchupSeekCooldownMs) {
                    seekActiveBackend(liveTargetUs);
                    break;
                }
                continue;
            }
            if (!spec_.isMain && shouldPaceFrame(nowMs)) {
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                continue;
            }
            const int64_t earlyUs = ptsUs - liveTargetUs;
            const int64_t sleepUs = computeWallSleepUs(earlyUs, liveTimelineUs);
            if (sleepUs > 0) {
                std::unique_lock<std::mutex> lock(wakeMutex_);
                const uint64_t token = localWakeToken_.load(std::memory_order_acquire);
                wakeCv_.wait_for(lock, std::chrono::microseconds(sleepUs), [&]() {
                    return stopRequested_.load(std::memory_order_acquire) ||
                           !masterClock_.isPlaying() ||
                           prewarmMode_.load(std::memory_order_acquire) ||
                           scrubbing_.load(std::memory_order_acquire) ||
                           localWakeToken_.load(std::memory_order_acquire) != token;
                });
                if (stopRequested_.load(std::memory_order_acquire) ||
                    !masterClock_.isPlaying() ||
                    prewarmMode_.load(std::memory_order_acquire) ||
                    scrubbing_.load(std::memory_order_acquire) ||
                    localWakeToken_.load(std::memory_order_acquire) != token) {
                    AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                    break;
                }
            }
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), true);
            const int64_t count = renderedFrames_.fetch_add(1, std::memory_order_relaxed) + 1;
            if (count == 1) {
                __android_log_print(
                    ANDROID_LOG_INFO, kLogTag,
                    "First HW frame rendered: layerId=%d slot=%d isMain=%d ptsUs=%lld",
                    spec_.layerId, spec_.slotIndex, spec_.isMain ? 1 : 0, static_cast<long long>(ptsUs)
                );
            }
            lastPtsUs_.store(ptsUs, std::memory_order_relaxed);
            lastRenderedSourceUs_ = ptsUs;
            lastRenderedMonoMs_ = monotonicNowMs();
            break;
        } else if (forceExactFrame) {
            if (!fastKeyframeSnap && !inputEos_ && ptsUs < targetSourceUs - video_policy::kEarlyPresentMarginUs) {
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                continue;
            }
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), true);
            renderedFrames_.fetch_add(1, std::memory_order_relaxed);
            lastPtsUs_.store(ptsUs, std::memory_order_relaxed);
            lastRenderedSourceUs_ = ptsUs;
            lastRenderedMonoMs_ = monotonicNowMs();
            lastPausedTargetUs_ = targetSourceUs;
            lastPausedWasKeyframeSnap_ = fastKeyframeSnap;
            if (prewarmMode_.load(std::memory_order_acquire)) {
                prewarmFrameRendered_.store(true, std::memory_order_release);
            }
            break;
        } else {
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
            break;
        }
    }
    return true;
}

bool NativeVideoTrackDecoder::stepFfmpegSw(
    int64_t targetSourceUs,
    bool playing,
    bool forceExactFrame,
    bool fastKeyframeSnap
) {
    if (!ffmpegSw_ || !ffmpegSw_->codecCtx || !demuxer_.isOpen()) {
        return false;
    }

    constexpr int kMaxSwFeedPerTick = 8;
    for (int feedIter = 0;
         feedIter < kMaxSwFeedPerTick && !inputEos_ && !stopRequested_.load(std::memory_order_acquire);
         ++feedIter) {
        if (fastKeyframeSnap && masterClock_.getSeekGeneration() != observedSeekGen_) {
            return true;
        }
        if (!ffmpegSw_->hasPendingPacket) {
            int64_t pktPtsUs = 0;
            bool isKeyframe = false;
            const int readStatus = demuxer_.readNextPacket(ffmpegSw_->packet, pktPtsUs, isKeyframe);
            if (readStatus > 0) {
                ffmpegSw_->hasPendingPacket = true;
            } else if (readStatus == 0) {
                const int eosRes = avcodec_send_packet(ffmpegSw_->codecCtx, nullptr);
                if (eosRes == AVERROR(EAGAIN)) {
                    break;
                }
                inputEos_ = true;
                break;
            } else {
                return false;
            }
        }

        const int sendRes = avcodec_send_packet(ffmpegSw_->codecCtx, ffmpegSw_->packet);
        if (sendRes == 0) {
            av_packet_unref(ffmpegSw_->packet);
            ffmpegSw_->hasPendingPacket = false;
        } else if (sendRes == AVERROR(EAGAIN)) {
            // Preserve the unsent packet for the next tick and drain decoded frames below.
            break;
        } else {
            av_packet_unref(ffmpegSw_->packet);
            ffmpegSw_->hasPendingPacket = false;
            return false;
        }
    }

    AVStream* stream = demuxer_.activeStream();
    const int64_t startUs = demuxer_.streamInfo().videoStartTimeUs;

    for (int iter = 0; iter < kMaxDrainPerTick && !stopRequested_.load(std::memory_order_acquire); ++iter) {
        if (fastKeyframeSnap && masterClock_.getSeekGeneration() != observedSeekGen_) {
            return true;
        }
        const int recRes = avcodec_receive_frame(ffmpegSw_->codecCtx, ffmpegSw_->frame);
        if (recRes == AVERROR(EAGAIN)) break;
        if (recRes == AVERROR_EOF) {
            outputEos_ = true;
            break;
        }
        if (recRes < 0) return false;

        const int64_t nowMs = monotonicNowMs();
        lastProgressMonoMs_ = nowMs;
        isStalled_.store(false, std::memory_order_release);

        int64_t ptsUs = 0;
        if (stream != nullptr && ffmpegSw_->frame->best_effort_timestamp != AV_NOPTS_VALUE) {
            const int64_t rawUs = av_rescale_q(
                ffmpegSw_->frame->best_effort_timestamp,
                stream->time_base,
                AVRational{1, 1000000}
            );
            ptsUs = std::max<int64_t>(0, rawUs - startUs);
        }
        lastDecodedSourceUs_ = ptsUs;

        if (playing) {
            const int64_t liveTimelineUs = masterClock_.getCurrentTimelineUs();
            const int64_t liveTargetUs = mapTimelineToSourceUs(liveTimelineUs);
            const int64_t lagUs = liveTargetUs - ptsUs;
            if (!inputEos_ && lagUs > video_policy::kLateDropThresholdUs) {
                av_frame_unref(ffmpegSw_->frame);
                droppedFrames_.fetch_add(1, std::memory_order_relaxed);
                // If SW decode lags > 350 ms behind audio master clock, jump straight to nearest keyframe
                // at current audio timestamp instead of slow-motion stepping through stale frames.
                if (lagUs > video_policy::kSwKeyframeCatchupThresholdUs &&
                    (nowMs - lastHardSeekMonoMs_) >= video_policy::kCatchupSeekCooldownMs) {
                    seekActiveBackend(liveTargetUs);
                    break;
                }
                continue;
            }
            if (!spec_.isMain && shouldPaceFrame(nowMs)) {
                av_frame_unref(ffmpegSw_->frame);
                continue;
            }
            const int64_t earlyUs = ptsUs - liveTargetUs;
            const int64_t sleepUs = computeWallSleepUs(earlyUs, liveTimelineUs);
            if (sleepUs > 0) {
                std::unique_lock<std::mutex> lock(wakeMutex_);
                const uint64_t token = localWakeToken_.load(std::memory_order_acquire);
                wakeCv_.wait_for(lock, std::chrono::microseconds(sleepUs), [&]() {
                    return stopRequested_.load(std::memory_order_acquire) ||
                           !masterClock_.isPlaying() ||
                           prewarmMode_.load(std::memory_order_acquire) ||
                           scrubbing_.load(std::memory_order_acquire) ||
                           localWakeToken_.load(std::memory_order_acquire) != token;
                });
                if (stopRequested_.load(std::memory_order_acquire) ||
                    !masterClock_.isPlaying() ||
                    prewarmMode_.load(std::memory_order_acquire) ||
                    scrubbing_.load(std::memory_order_acquire) ||
                    localWakeToken_.load(std::memory_order_acquire) != token) {
                    av_frame_unref(ffmpegSw_->frame);
                    break;
                }
            }
        } else if (forceExactFrame && !fastKeyframeSnap && !inputEos_ &&
                   ptsUs < targetSourceUs - video_policy::kEarlyPresentMarginUs) {
            av_frame_unref(ffmpegSw_->frame);
            continue;
        }

        const int w = ffmpegSw_->frame->width;
        const int h = ffmpegSw_->frame->height;
        const auto srcFmt = static_cast<AVPixelFormat>(ffmpegSw_->frame->format);
        if (w <= 0 || h <= 0) {
            av_frame_unref(ffmpegSw_->frame);
            continue;
        }

        const AVColorSpace frameCs = (ffmpegSw_->frame->colorspace != AVCOL_SPC_UNSPECIFIED)
            ? ffmpegSw_->frame->colorspace
            : static_cast<AVColorSpace>(demuxer_.streamInfo().colorSpace);
        const AVColorRange frameRange = ffmpegSw_->frame->color_range;
        const AVColorTransferCharacteristic frameTrc = (ffmpegSw_->frame->color_trc != AVCOL_TRC_UNSPECIFIED)
            ? ffmpegSw_->frame->color_trc
            : static_cast<AVColorTransferCharacteristic>(demuxer_.streamInfo().colorTransfer);

        const int32_t maxShortSide = swMaxShortSidePx_.load(std::memory_order_acquire);
        int32_t dstW = w;
        int32_t dstH = h;
        computeBoundedSwPreviewSize(w, h, maxShortSide, dstW, dstH);

        if (!ffmpegSw_->swsCtx ||
            ffmpegSw_->swsSrcWidth != w || ffmpegSw_->swsSrcHeight != h ||
            ffmpegSw_->swsDstWidth != dstW || ffmpegSw_->swsDstHeight != dstH ||
            ffmpegSw_->swsSrcFmt != srcFmt) {
            if (ffmpegSw_->swsCtx) sws_freeContext(ffmpegSw_->swsCtx);
            ffmpegSw_->swsCtx = color_conv::createRgbaSwsContext(
                w, h, srcFmt, dstW, dstH, frameCs, frameRange, frameTrc
            );
            ffmpegSw_->swsSrcWidth = w;
            ffmpegSw_->swsSrcHeight = h;
            ffmpegSw_->swsDstWidth = dstW;
            ffmpegSw_->swsDstHeight = dstH;
            ffmpegSw_->swsSrcFmt = srcFmt;
        }

        if (ffmpegSw_->swsCtx) {
            const size_t requiredBytes = static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 4u;
            if (ffmpegSw_->swBackBuffer.size() != requiredBytes) {
                ffmpegSw_->swBackBuffer.resize(requiredBytes);
            }
            uint8_t* dstPlanes[4] = { ffmpegSw_->swBackBuffer.data(), nullptr, nullptr, nullptr };
            int dstLinesizes[4] = { dstW * 4, 0, 0, 0 };

            sws_scale(
                ffmpegSw_->swsCtx,
                ffmpegSw_->frame->data,
                ffmpegSw_->frame->linesize,
                0,
                h,
                dstPlanes,
                dstLinesizes
            );
            color_conv::applyHdrToneMapInPlace(
                dstPlanes[0],
                dstLinesizes[0],
                dstW,
                dstH,
                frameTrc
            );

            // Publish downscaled RGBA8888 via recycled 2-buffer ping-pong swap (zero memcpy,
            // zero per-frame reallocations, zero ANativeWindow_lock calls).
            publishSwRgbaFrameSwap(
                ffmpegSw_->swBackBuffer,
                dstW,
                dstH,
                ptsUs,
                videoRotationDegrees_
            );

            renderedFrames_.fetch_add(1, std::memory_order_relaxed);
            lastPtsUs_.store(ptsUs, std::memory_order_relaxed);
            lastRenderedSourceUs_ = ptsUs;
            lastRenderedMonoMs_ = monotonicNowMs();
            if (!playing) {
                lastPausedTargetUs_ = targetSourceUs;
                lastPausedWasKeyframeSnap_ = fastKeyframeSnap;
                if (prewarmMode_.load(std::memory_order_acquire)) {
                    prewarmFrameRendered_.store(true, std::memory_order_release);
                }
            }
        }
        av_frame_unref(ffmpegSw_->frame);
        break;
    }
    return true;
}

void NativeVideoTrackDecoder::decodeLoop() {
    bool opened = false;
    if (!forceSoftware_) {
        opened = openHardwareCodec();
    }
    if (!opened) {
        opened = openSoftwareFallback();
    }
    if (!opened) {
        activeMode_.store(static_cast<int32_t>(NativeDecodeMode::NONE), std::memory_order_release);
        return;
    }

    observedSeekGen_ = masterClock_.getSeekGeneration();
    const bool initialPrewarm = prewarmMode_.load(std::memory_order_acquire);
    wasPrewarming_ = initialPrewarm;
    const int64_t initTargetUs = initialPrewarm
        ? mapTimelineToSourceUs(liveTimelineStartUs_)
        : mapTimelineToSourceUs(masterClock_.getCurrentTimelineUs());
    seekActiveBackend(initTargetUs);

    while (!stopRequested_.load(std::memory_order_acquire)) {
        const bool isPrewarming = prewarmMode_.load(std::memory_order_acquire);
        const bool isScrubbing = scrubbing_.load(std::memory_order_acquire);
        const bool playing = !isPrewarming && !isScrubbing && masterClock_.isPlaying();
        const uint64_t seekGen = masterClock_.getSeekGeneration();
        const int64_t timelineUs = isPrewarming
            ? liveTimelineStartUs_
            : masterClock_.getCurrentTimelineUs();
        const int64_t targetSourceUs = mapTimelineToSourceUs(timelineUs);

        // If transitioning out of pre-warm into active playback, keep the already-latched 1st frame
        // warm and seamlessly continue decoding forward if we are right at the clip start!
        if (wasPrewarming_ && !isPrewarming) {
            wasPrewarming_ = false;
            const bool closeToStart = (lastRenderedSourceUs_ >= 0) &&
                (std::abs(targetSourceUs - lastRenderedSourceUs_) <= video_policy::kHardSeekThresholdUs);
            if (!closeToStart) {
                seekActiveBackend(targetSourceUs);
                lastRenderedSourceUs_ = -1;
            }
            lastPausedTargetUs_ = -1;
        } else if (!wasPrewarming_ && isPrewarming) {
            wasPrewarming_ = true;
            prewarmFrameRendered_.store(false, std::memory_order_release);
            seekActiveBackend(targetSourceUs);
            lastRenderedSourceUs_ = -1;
            lastPausedTargetUs_ = -1;
        }

        const bool seekChanged = (seekGen != observedSeekGen_) ||
            forceReseekRequested_.exchange(false, std::memory_order_acq_rel);
        const bool redundantScrubSeek = seekChanged && isScrubbing && !isPrewarming &&
            lastPausedWasKeyframeSnap_ && (lastPausedTargetUs_ == targetSourceUs);
        const bool scrubSettledNeedsExact = !isScrubbing && !isPrewarming && lastPausedWasKeyframeSnap_;
        const int64_t catchupPosUs = std::max(lastRenderedSourceUs_, lastDecodedSourceUs_);
        const int64_t loopNowMs = monotonicNowMs();
        const int64_t behindThresholdUs = (activeMode() == NativeDecodeMode::SW_FFMPEG)
            ? video_policy::kSwKeyframeCatchupThresholdUs
            : video_policy::kHardSeekThresholdUs;
        const bool farAhead = !isPrewarming && (lastRenderedSourceUs_ >= 0) &&
            (lastRenderedSourceUs_ > targetSourceUs + video_policy::kHardSeekThresholdUs);
        const bool farBehind = !isPrewarming && (catchupPosUs >= 0) &&
            (targetSourceUs > catchupPosUs + behindThresholdUs) &&
            ((loopNowMs - lastHardSeekMonoMs_) >= video_policy::kCatchupSeekCooldownMs) &&
            (lastHardSeekSourceUs_ < 0 ||
             targetSourceUs > lastHardSeekSourceUs_ + behindThresholdUs);

        if (redundantScrubSeek) {
            observedSeekGen_ = seekGen;
        } else if (seekChanged || farAhead || farBehind || scrubSettledNeedsExact) {
            observedSeekGen_ = seekGen;
            seekActiveBackend(targetSourceUs);
            lastRenderedSourceUs_ = -1;
            lastPausedTargetUs_ = -1;
            lastPausedWasKeyframeSnap_ = false;
        }

        // Park at 0% CPU when pre-warm 1st frame is ready OR paused on exact target frame.
        const bool prewarmDone = isPrewarming && prewarmFrameRendered_.load(std::memory_order_acquire);
        const bool pausedDone = !playing && !isPrewarming &&
            (lastPausedTargetUs_ == targetSourceUs) &&
            !seekChanged &&
            !(lastPausedWasKeyframeSnap_ && !isScrubbing);

        if (prewarmDone || pausedDone) {
            std::unique_lock<std::mutex> lock(wakeMutex_);
            const uint64_t token = localWakeToken_.load(std::memory_order_acquire);
            wakeCv_.wait(lock, [&]() {
                return stopRequested_.load(std::memory_order_acquire) ||
                       (!prewarmMode_.load(std::memory_order_acquire) &&
                        !scrubbing_.load(std::memory_order_acquire) &&
                        masterClock_.isPlaying()) ||
                       masterClock_.getSeekGeneration() != observedSeekGen_ ||
                       localWakeToken_.load(std::memory_order_acquire) != token;
            });
            continue;
        }

        const bool forceExact = !playing && (isPrewarming || lastPausedTargetUs_ != targetSourceUs);
        const bool fastKeyframeSnap = isScrubbing && !isPrewarming;
        const NativeDecodeMode mode = activeMode();
        bool stepOk = false;
        if (mode == NativeDecodeMode::HW_MEDIACODEC) {
            stepOk = stepMediaCodec(targetSourceUs, playing, forceExact, fastKeyframeSnap);
        } else if (mode == NativeDecodeMode::SW_FFMPEG) {
            stepOk = stepFfmpegSw(targetSourceUs, playing, forceExact, fastKeyframeSnap);
        }

        const int64_t nowMs = monotonicNowMs();
        const bool watchdogStalled = !outputEos_ && (playing || forceExact) &&
            (nowMs - lastProgressMonoMs_ >= video_policy::kWatchdogStallTimeoutMs);

        if (watchdogStalled) {
            isStalled_.store(true, std::memory_order_release);
        }

        // Silent Software Fallback on HW error or stall watchdog timeout + teach DeviceQuirkRegistry.
        if ((!stepOk || watchdogStalled) && mode == NativeDecodeMode::HW_MEDIACODEC && !swFallbackAttempted_) {
            __android_log_print(
                ANDROID_LOG_WARN,
                kLogTag,
                "HW decoder failure/stall (layer=%d stepOk=%d stalled=%d); teaching QuirkRegistry & switching to SW_FFMPEG",
                spec_.layerId, stepOk ? 1 : 0, watchdogStalled ? 1 : 0
            );
            NativeDeviceQuirkRegistry::instance().recordHwCodecFailure(
                videoMime_, videoWidth_, videoHeight_, spec_.layerId, !stepOk, spec_.isMain
            );
            if (openSoftwareFallback()) {
                seekActiveBackend(targetSourceUs);
                lastRenderedSourceUs_ = -1;
                lastPausedTargetUs_ = -1;
                continue;
            }
            break;
        }

        if (!stepOk) {
            isStalled_.store(true, std::memory_order_release);
            break;
        }

        if (outputEos_) {
            if (!playing) {
                lastPausedTargetUs_ = targetSourceUs;
                lastPausedWasKeyframeSnap_ = false;
                if (isPrewarming) {
                    prewarmFrameRendered_.store(true, std::memory_order_release);
                }
            } else {
                std::unique_lock<std::mutex> lock(wakeMutex_);
                const uint64_t token = localWakeToken_.load(std::memory_order_acquire);
                wakeCv_.wait_for(lock, std::chrono::milliseconds(16), [&]() {
                    return stopRequested_.load(std::memory_order_acquire) ||
                           masterClock_.getSeekGeneration() != observedSeekGen_ ||
                           localWakeToken_.load(std::memory_order_acquire) != token;
                });
            }
        }
    }
}

} // namespace flowcut
