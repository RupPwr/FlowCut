#include "video/NativeVideoTrackDecoder.h"

#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaError.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <limits>
#include <vector>

#ifndef FLOWCUT_HAS_FFMPEG
#define FLOWCUT_HAS_FFMPEG 0
#endif

#if FLOWCUT_HAS_FFMPEG
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}
#endif

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutNativeDiag";
constexpr int64_t kDequeueTimeoutUs = 8000;
constexpr int kMaxDrainPerTick = 8;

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

std::vector<const char*> softwareCodecCandidatesForMime(const std::string& mime) {
    if (mime == "video/avc") {
        return {"c2.android.avc.decoder", "OMX.google.h264.decoder"};
    }
    if (mime == "video/hevc") {
        return {"c2.android.hevc.decoder", "OMX.google.hevc.decoder"};
    }
    if (mime == "video/x-vnd.on2.vp9") {
        return {"c2.android.vp9.decoder", "OMX.google.vp9.decoder"};
    }
    if (mime == "video/x-vnd.on2.vp8") {
        return {"c2.android.vp8.decoder", "OMX.google.vp8.decoder"};
    }
    if (mime == "video/av01") {
        return {"c2.android.av1.decoder"};
    }
    if (mime == "video/mp4v-es") {
        return {"c2.android.mpeg4.decoder", "OMX.google.mpeg4.decoder"};
    }
    return {};
}

} // namespace

struct NativeVideoTrackDecoder::FfmpegContext {
#if FLOWCUT_HAS_FFMPEG
    static constexpr int kAvioBufferSize = 32 * 1024;

    AVFormatContext* fmtCtx = nullptr;
    AVIOContext* avioCtx = nullptr;
    AVCodecContext* codecCtx = nullptr;
    SwsContext* swsCtx = nullptr;
    AVPacket* packet = nullptr;
    AVFrame* frame = nullptr;
    AVFrame* rgbaFrame = nullptr;
    uint8_t* rgbaBuffer = nullptr;
    int videoStreamIndex = -1;
    int swsWidth = 0;
    int swsHeight = 0;
    AVPixelFormat swsSrcFmt = AV_PIX_FMT_NONE;
    int fd = -1;
    int64_t fileSize = 0;
    int64_t readOffset = 0;

    static int readPacket(void* opaque, uint8_t* buf, int bufSize) {
        auto* ctx = static_cast<FfmpegContext*>(opaque);
        if (!ctx || ctx->fd < 0 || bufSize <= 0) return AVERROR_EOF;
        const int64_t remaining = (ctx->fileSize > 0) ? (ctx->fileSize - ctx->readOffset) : bufSize;
        if (remaining <= 0) return AVERROR_EOF;
        const size_t toRead = static_cast<size_t>(std::min<int64_t>(bufSize, remaining));
        const ssize_t n = ::pread(ctx->fd, buf, toRead, static_cast<off_t>(ctx->readOffset));
        if (n <= 0) return AVERROR_EOF;
        ctx->readOffset += n;
        return static_cast<int>(n);
    }

    static int64_t seek(void* opaque, int64_t offset, int whence) {
        auto* ctx = static_cast<FfmpegContext*>(opaque);
        if (!ctx || ctx->fd < 0) return -1;
        if (whence == AVSEEK_SIZE) return ctx->fileSize;
        int64_t nextPos = ctx->readOffset;
        if (whence == SEEK_SET) nextPos = offset;
        else if (whence == SEEK_CUR) nextPos = ctx->readOffset + offset;
        else if (whence == SEEK_END) nextPos = ctx->fileSize + offset;
        else return -1;
        if (nextPos < 0) return -1;
        ctx->readOffset = nextPos;
        return nextPos;
    }
#else
    int unusedPlaceholder = 0;
#endif
};

NativeVideoTrackDecoder::NativeVideoTrackDecoder(
    const NativeVideoLayerSpec& spec,
    ANativeWindow* window,
    const NativeMasterClock& masterClock,
    bool forceSoftware
) : spec_(spec),
    liveTimelineStartUs_(spec.timelineStartUs),
    liveTimelineEndUs_(spec.timelineEndUs),
    masterClock_(masterClock),
    forceSoftware_(forceSoftware || spec.preferSoftwareDecode) {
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
    if (dupFd_ < 0 || window_ == nullptr || !spec_.isValid()) {
        return false;
    }
    stopRequested_.store(false, std::memory_order_release);
    if (!workerThread_.joinable()) {
        workerThread_ = std::thread(&NativeVideoTrackDecoder::decodeLoop, this);
    }
    return true;
}

void NativeVideoTrackDecoder::stopAndRelease() {
    // Strict reverse-order teardown:
    // 1) Stop & join worker thread
    stopRequested_.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(wakeMutex_);
        localWakeToken_.fetch_add(1, std::memory_order_release);
    }
    wakeCv_.notify_all();
    if (workerThread_.joinable()) {
        workerThread_.join();
    }

    // 2) Release active codec / extractor / FFmpeg contexts
    closeAllBackends();

    // 3) Release ANativeWindow
    if (window_ != nullptr) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }

    // 4) Close duplicated FD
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
    notifyWake();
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
    // Wake the decode loop to refresh the current frame without tearing down the codec.
    notifySeek();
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
    if (extractor_ != nullptr) {
        AMediaExtractor_delete(extractor_);
        extractor_ = nullptr;
    }
    inputEos_ = false;
    outputEos_ = false;
}

void NativeVideoTrackDecoder::closeFfmpegBackend() {
#if FLOWCUT_HAS_FFMPEG
    if (ffmpeg_ != nullptr) {
        if (ffmpeg_->swsCtx) sws_freeContext(ffmpeg_->swsCtx);
        if (ffmpeg_->rgbaBuffer) av_free(ffmpeg_->rgbaBuffer);
        if (ffmpeg_->rgbaFrame) av_frame_free(&ffmpeg_->rgbaFrame);
        if (ffmpeg_->frame) av_frame_free(&ffmpeg_->frame);
        if (ffmpeg_->packet) av_packet_free(&ffmpeg_->packet);
        if (ffmpeg_->codecCtx) avcodec_free_context(&ffmpeg_->codecCtx);
        if (ffmpeg_->fmtCtx) avformat_close_input(&ffmpeg_->fmtCtx);
        if (ffmpeg_->avioCtx) {
            av_freep(&ffmpeg_->avioCtx->buffer);
            avio_context_free(&ffmpeg_->avioCtx);
        }
        delete ffmpeg_;
        ffmpeg_ = nullptr;
    }
#else
    delete ffmpeg_;
    ffmpeg_ = nullptr;
#endif
}

void NativeVideoTrackDecoder::closeAllBackends() {
    closeMediaCodecBackend();
    closeFfmpegBackend();
}

bool NativeVideoTrackDecoder::openHardwareCodec() {
    closeAllBackends();
    if (dupFd_ < 0 || window_ == nullptr) return false;

    AMediaExtractor* ext = AMediaExtractor_new();
    if (ext == nullptr) return false;
    if (AMediaExtractor_setDataSourceFd(ext, dupFd_, 0, resolvedLength_) != AMEDIA_OK) {
        AMediaExtractor_delete(ext);
        return false;
    }

    const size_t trackCount = AMediaExtractor_getTrackCount(ext);
    int videoTrack = -1;
    AMediaFormat* videoFmt = nullptr;
    std::string mime;
    for (size_t i = 0; i < trackCount; ++i) {
        AMediaFormat* fmt = AMediaExtractor_getTrackFormat(ext, i);
        if (fmt == nullptr) continue;
        const char* m = nullptr;
        if (AMediaFormat_getString(fmt, AMEDIAFORMAT_KEY_MIME, &m) && m != nullptr &&
            std::strncmp(m, "video/", 6) == 0) {
            videoTrack = static_cast<int>(i);
            videoFmt = fmt;
            mime = m;
            break;
        }
        AMediaFormat_delete(fmt);
    }

    if (videoTrack < 0 || videoFmt == nullptr || mime.empty()) {
        AMediaExtractor_delete(ext);
        return false;
    }

    AMediaExtractor_selectTrack(ext, static_cast<size_t>(videoTrack));
    videoMime_ = mime;

    if (!spec_.disableOperatingRateKey) {
        const float opRate = (spec_.targetMaxFps > 0.0f) ? spec_.targetMaxFps : 60.0f;
        AMediaFormat_setFloat(videoFmt, "operating-rate", opRate);
    }

    AMediaCodec* dec = AMediaCodec_createDecoderByType(mime.c_str());
    if (dec == nullptr) {
        AMediaFormat_delete(videoFmt);
        AMediaExtractor_delete(ext);
        return false;
    }

    media_status_t cfgStatus = AMediaCodec_configure(dec, videoFmt, window_, nullptr, 0);
    AMediaFormat_delete(videoFmt);
    if (cfgStatus != AMEDIA_OK && !spec_.disableOperatingRateKey) {
        // Retry once with clean format (no operating-rate key) for OEM codecs rejecting float key.
        AMediaFormat* cleanFmt = AMediaExtractor_getTrackFormat(ext, static_cast<size_t>(videoTrack));
        if (cleanFmt != nullptr) {
            cfgStatus = AMediaCodec_configure(dec, cleanFmt, window_, nullptr, 0);
            AMediaFormat_delete(cleanFmt);
        }
    }
    if (cfgStatus != AMEDIA_OK) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "HW AMediaCodec_configure failed (layer=%d mime=%s status=%d); switching to SW",
                            spec_.layerId, mime.c_str(), static_cast<int>(cfgStatus));
        AMediaCodec_delete(dec);
        AMediaExtractor_delete(ext);
        return false;
    }

    const media_status_t startStatus = AMediaCodec_start(dec);
    if (startStatus != AMEDIA_OK) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "HW AMediaCodec_start failed (layer=%d mime=%s status=%d); switching to SW",
                            spec_.layerId, mime.c_str(), static_cast<int>(startStatus));
        AMediaCodec_delete(dec);
        AMediaExtractor_delete(ext);
        return false;
    }

    extractor_ = ext;
    codec_ = dec;
    inputEos_ = false;
    outputEos_ = false;
    __android_log_print(ANDROID_LOG_INFO, kLogTag,
                        "Layer open: layerId=%d isMain=%d fdValid=%d length=%lld decoderMode=HW_MEDIACODEC mime=%s",
                        spec_.layerId, spec_.isMain ? 1 : 0, dupFd_ >= 0 ? 1 : 0,
                        static_cast<long long>(resolvedLength_), mime.c_str());
    lastProgressMonoMs_ = monotonicNowMs();
    isStalled_.store(false, std::memory_order_release);
    activeMode_.store(static_cast<int32_t>(NativeDecodeMode::HW_MEDIACODEC), std::memory_order_release);
    return true;
}

bool NativeVideoTrackDecoder::openSoftwareMediaCodec() {
    closeAllBackends();
    if (dupFd_ < 0 || window_ == nullptr) return false;

    AMediaExtractor* ext = AMediaExtractor_new();
    if (ext == nullptr) return false;
    if (AMediaExtractor_setDataSourceFd(ext, dupFd_, 0, resolvedLength_) != AMEDIA_OK) {
        AMediaExtractor_delete(ext);
        return false;
    }

    const size_t trackCount = AMediaExtractor_getTrackCount(ext);
    int videoTrack = -1;
    AMediaFormat* videoFmt = nullptr;
    std::string mime;
    for (size_t i = 0; i < trackCount; ++i) {
        AMediaFormat* fmt = AMediaExtractor_getTrackFormat(ext, i);
        if (fmt == nullptr) continue;
        const char* m = nullptr;
        if (AMediaFormat_getString(fmt, AMEDIAFORMAT_KEY_MIME, &m) && m != nullptr &&
            std::strncmp(m, "video/", 6) == 0) {
            videoTrack = static_cast<int>(i);
            videoFmt = fmt;
            mime = m;
            break;
        }
        AMediaFormat_delete(fmt);
    }

    if (videoTrack < 0 || videoFmt == nullptr || mime.empty()) {
        AMediaExtractor_delete(ext);
        return false;
    }

    AMediaExtractor_selectTrack(ext, static_cast<size_t>(videoTrack));
    videoMime_ = mime;

    AMediaCodec* dec = nullptr;
    const auto candidates = softwareCodecCandidatesForMime(mime);
    for (const char* name : candidates) {
        dec = AMediaCodec_createCodecByName(name);
        if (dec != nullptr) {
            if (AMediaCodec_configure(dec, videoFmt, window_, nullptr, 0) == AMEDIA_OK &&
                AMediaCodec_start(dec) == AMEDIA_OK) {
                break;
            }
            AMediaCodec_delete(dec);
            dec = nullptr;
        }
    }

    AMediaFormat_delete(videoFmt);
    if (dec == nullptr) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "SW AMediaCodec fallback unavailable (layer=%d mime=%s)",
                            spec_.layerId, mime.c_str());
        AMediaExtractor_delete(ext);
        return false;
    }

    extractor_ = ext;
    codec_ = dec;
    inputEos_ = false;
    outputEos_ = false;
    lastProgressMonoMs_ = monotonicNowMs();
    isStalled_.store(false, std::memory_order_release);
    activeMode_.store(static_cast<int32_t>(NativeDecodeMode::SW_MEDIACODEC), std::memory_order_release);
    return true;
}

bool NativeVideoTrackDecoder::openFfmpegBackend() {
#if FLOWCUT_HAS_FFMPEG
    closeAllBackends();
    if (dupFd_ < 0 || window_ == nullptr) return false;

    auto* ctx = new FfmpegContext();
    ctx->fd = dupFd_;
    ctx->fileSize = resolvedLength_;
    ctx->readOffset = 0;

    auto* avioBuf = static_cast<uint8_t*>(av_malloc(FfmpegContext::kAvioBufferSize));
    if (!avioBuf) {
        delete ctx;
        return false;
    }
    ctx->avioCtx = avio_alloc_context(
        avioBuf,
        FfmpegContext::kAvioBufferSize,
        0,
        ctx,
        &FfmpegContext::readPacket,
        nullptr,
        &FfmpegContext::seek
    );
    if (!ctx->avioCtx) {
        av_free(avioBuf);
        delete ctx;
        return false;
    }

    ctx->fmtCtx = avformat_alloc_context();
    if (!ctx->fmtCtx) {
        ffmpeg_ = ctx;
        closeFfmpegBackend();
        return false;
    }
    ctx->fmtCtx->pb = ctx->avioCtx;
    ctx->fmtCtx->flags |= AVFMT_FLAG_CUSTOM_IO;

    if (avformat_open_input(&ctx->fmtCtx, nullptr, nullptr, nullptr) < 0 ||
        avformat_find_stream_info(ctx->fmtCtx, nullptr) < 0) {
        ffmpeg_ = ctx;
        closeFfmpegBackend();
        return false;
    }

    ctx->videoStreamIndex = av_find_best_stream(ctx->fmtCtx, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    if (ctx->videoStreamIndex < 0) {
        ffmpeg_ = ctx;
        closeFfmpegBackend();
        return false;
    }

    AVStream* stream = ctx->fmtCtx->streams[ctx->videoStreamIndex];
    const AVCodec* decoder = avcodec_find_decoder(stream->codecpar->codec_id);
    if (!decoder) {
        ffmpeg_ = ctx;
        closeFfmpegBackend();
        return false;
    }

    ctx->codecCtx = avcodec_alloc_context3(decoder);
    if (!ctx->codecCtx ||
        avcodec_parameters_to_context(ctx->codecCtx, stream->codecpar) < 0 ||
        avcodec_open2(ctx->codecCtx, decoder, nullptr) < 0) {
        ffmpeg_ = ctx;
        closeFfmpegBackend();
        return false;
    }

    ctx->packet = av_packet_alloc();
    ctx->frame = av_frame_alloc();
    ctx->rgbaFrame = av_frame_alloc();
    if (!ctx->packet || !ctx->frame || !ctx->rgbaFrame) {
        ffmpeg_ = ctx;
        closeFfmpegBackend();
        return false;
    }

    ffmpeg_ = ctx;
    inputEos_ = false;
    outputEos_ = false;
    lastProgressMonoMs_ = monotonicNowMs();
    isStalled_.store(false, std::memory_order_release);
    activeMode_.store(static_cast<int32_t>(NativeDecodeMode::SW_FFMPEG), std::memory_order_release);
    return true;
#else
    return false;
#endif
}

bool NativeVideoTrackDecoder::openSoftwareFallback() {
    swFallbackAttempted_ = true;
#if FLOWCUT_HAS_FFMPEG
    if (openFfmpegBackend()) return true;
#endif
    return openSoftwareMediaCodec();
}

void NativeVideoTrackDecoder::seekActiveBackend(int64_t targetSourceUs) {
    const int64_t safeTarget = std::max<int64_t>(0, targetSourceUs);
    const NativeDecodeMode mode = activeMode();
    if (mode == NativeDecodeMode::HW_MEDIACODEC || mode == NativeDecodeMode::SW_MEDIACODEC) {
        if (extractor_ != nullptr && codec_ != nullptr) {
            AMediaExtractor_seekTo(extractor_, safeTarget, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
            AMediaCodec_flush(codec_);
            inputEos_ = false;
            outputEos_ = false;
            lastProgressMonoMs_ = monotonicNowMs();
        }
    }
#if FLOWCUT_HAS_FFMPEG
    else if (mode == NativeDecodeMode::SW_FFMPEG && ffmpeg_ != nullptr && ffmpeg_->fmtCtx && ffmpeg_->codecCtx) {
        AVStream* stream = ffmpeg_->fmtCtx->streams[ffmpeg_->videoStreamIndex];
        const int64_t ts = av_rescale_q(safeTarget, AVRational{1, 1000000}, stream->time_base);
        av_seek_frame(ffmpeg_->fmtCtx, ffmpeg_->videoStreamIndex, ts, AVSEEK_FLAG_BACKWARD);
        avcodec_flush_buffers(ffmpeg_->codecCtx);
        inputEos_ = false;
        outputEos_ = false;
        lastProgressMonoMs_ = monotonicNowMs();
    }
#endif
}

bool NativeVideoTrackDecoder::stepMediaCodec(int64_t targetSourceUs, bool playing, bool forceExactFrame) {
    if (codec_ == nullptr || extractor_ == nullptr) return false;

    // 1) Feed one input buffer if available and not at EOS
    if (!inputEos_) {
        const ssize_t inIdx = AMediaCodec_dequeueInputBuffer(codec_, kDequeueTimeoutUs);
        if (inIdx >= 0) {
            size_t bufSize = 0;
            uint8_t* buf = AMediaCodec_getInputBuffer(codec_, static_cast<size_t>(inIdx), &bufSize);
            if (buf != nullptr && bufSize > 0) {
                const ssize_t sampleSize = AMediaExtractor_readSampleData(extractor_, buf, bufSize);
                if (sampleSize < 0) {
                    AMediaCodec_queueInputBuffer(
                        codec_, static_cast<size_t>(inIdx), 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM
                    );
                    inputEos_ = true;
                } else {
                    const int64_t ptsUs = std::max<int64_t>(0, AMediaExtractor_getSampleTime(extractor_));
                    const media_status_t qRes = AMediaCodec_queueInputBuffer(
                        codec_, static_cast<size_t>(inIdx), 0, static_cast<size_t>(sampleSize),
                        static_cast<uint64_t>(ptsUs), 0
                    );
                    if (isCodecFatalError(static_cast<int64_t>(qRes))) return false;
                    AMediaExtractor_advance(extractor_);
                }
            }
        } else if (isCodecFatalError(static_cast<int64_t>(inIdx))) {
            return false;
        }
    }

    // 2) Drain output buffers with smart frame dropping
    for (int iter = 0; iter < kMaxDrainPerTick && !stopRequested_.load(std::memory_order_acquire); ++iter) {
        AMediaCodecBufferInfo info{};
        const ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(codec_, &info, kDequeueTimeoutUs);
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
        if (playing) {
            const int64_t liveTargetUs = mapTimelineToSourceUs(masterClock_.getCurrentTimelineUs());
            if (ptsUs < liveTargetUs - video_policy::kLateDropThresholdUs) {
                // Smart frame drop: late > 33ms -> drop without rendering to stay synchronized.
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                droppedFrames_.fetch_add(1, std::memory_order_relaxed);
                continue;
            }
            if (shouldPaceFrame(nowMs)) {
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                droppedFrames_.fetch_add(1, std::memory_order_relaxed);
                break;
            }
            const int64_t earlyUs = ptsUs - liveTargetUs;
            if (earlyUs > video_policy::kEarlyPresentMarginUs) {
                const int64_t sleepUs = std::min<int64_t>(earlyUs - 2000, 40000);
                std::unique_lock<std::mutex> lock(wakeMutex_);
                const uint64_t token = localWakeToken_.load(std::memory_order_acquire);
                wakeCv_.wait_for(lock, std::chrono::microseconds(sleepUs), [&]() {
                    return stopRequested_.load(std::memory_order_acquire) ||
                           localWakeToken_.load(std::memory_order_acquire) != token;
                });
            }
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), true);
            const int64_t count = renderedFrames_.fetch_add(1, std::memory_order_relaxed) + 1;
            if (count == 1) {
                __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                    "First frame rendered: layerId=%d isMain=%d firstFrameRendered=1 ptsUs=%lld mode=%d",
                                    spec_.layerId, spec_.isMain ? 1 : 0, static_cast<long long>(ptsUs),
                                    static_cast<int>(activeMode()));
            }
            lastPtsUs_.store(ptsUs, std::memory_order_relaxed);
            lastRenderedSourceUs_ = ptsUs;
            lastRenderedMonoMs_ = monotonicNowMs();
            break;
        } else if (forceExactFrame) {
            if (ptsUs < targetSourceUs - video_policy::kEarlyPresentMarginUs) {
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                droppedFrames_.fetch_add(1, std::memory_order_relaxed);
                continue;
            }
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), true);
            const int64_t count = renderedFrames_.fetch_add(1, std::memory_order_relaxed) + 1;
            if (count == 1) {
                __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                    "First frame rendered (paused): layerId=%d isMain=%d firstFrameRendered=1 ptsUs=%lld mode=%d",
                                    spec_.layerId, spec_.isMain ? 1 : 0, static_cast<long long>(ptsUs),
                                    static_cast<int>(activeMode()));
            }
            lastPtsUs_.store(ptsUs, std::memory_order_relaxed);
            lastRenderedSourceUs_ = ptsUs;
            lastRenderedMonoMs_ = monotonicNowMs();
            lastPausedTargetUs_ = targetSourceUs;
            break;
        } else {
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
            break;
        }
    }
    return true;
}

bool NativeVideoTrackDecoder::stepFfmpeg(int64_t targetSourceUs, bool playing, bool forceExactFrame) {
#if FLOWCUT_HAS_FFMPEG
    if (ffmpeg_ == nullptr || !ffmpeg_->fmtCtx || !ffmpeg_->codecCtx || window_ == nullptr) {
        return false;
    }

    if (!inputEos_) {
        const int readRes = av_read_frame(ffmpeg_->fmtCtx, ffmpeg_->packet);
        if (readRes >= 0) {
            if (ffmpeg_->packet->stream_index == ffmpeg_->videoStreamIndex) {
                avcodec_send_packet(ffmpeg_->codecCtx, ffmpeg_->packet);
            }
            av_packet_unref(ffmpeg_->packet);
        } else {
            avcodec_send_packet(ffmpeg_->codecCtx, nullptr);
            inputEos_ = true;
        }
    }

    for (int iter = 0; iter < kMaxDrainPerTick && !stopRequested_.load(std::memory_order_acquire); ++iter) {
        const int recRes = avcodec_receive_frame(ffmpeg_->codecCtx, ffmpeg_->frame);
        if (recRes == AVERROR(EAGAIN)) break;
        if (recRes == AVERROR_EOF) {
            outputEos_ = true;
            break;
        }
        if (recRes < 0) return false;

        const int64_t nowMs = monotonicNowMs();
        lastProgressMonoMs_ = nowMs;
        isStalled_.store(false, std::memory_order_release);

        AVStream* stream = ffmpeg_->fmtCtx->streams[ffmpeg_->videoStreamIndex];
        const int64_t rawPts = (ffmpeg_->frame->best_effort_timestamp != AV_NOPTS_VALUE)
            ? ffmpeg_->frame->best_effort_timestamp : 0;
        const int64_t ptsUs = av_rescale_q(rawPts, stream->time_base, AVRational{1, 1000000});

        if (playing) {
            const int64_t liveTargetUs = mapTimelineToSourceUs(masterClock_.getCurrentTimelineUs());
            if (ptsUs < liveTargetUs - video_policy::kLateDropThresholdUs || shouldPaceFrame(nowMs)) {
                droppedFrames_.fetch_add(1, std::memory_order_relaxed);
                continue;
            }
        } else if (forceExactFrame && ptsUs < targetSourceUs - video_policy::kEarlyPresentMarginUs) {
            droppedFrames_.fetch_add(1, std::memory_order_relaxed);
            continue;
        }

        const int w = ffmpeg_->frame->width;
        const int h = ffmpeg_->frame->height;
        const auto srcFmt = static_cast<AVPixelFormat>(ffmpeg_->frame->format);
        if (w <= 0 || h <= 0) continue;

        if (!ffmpeg_->swsCtx || ffmpeg_->swsWidth != w || ffmpeg_->swsHeight != h ||
            ffmpeg_->swsSrcFmt != srcFmt) {
            if (ffmpeg_->swsCtx) sws_freeContext(ffmpeg_->swsCtx);
            if (ffmpeg_->rgbaBuffer) av_free(ffmpeg_->rgbaBuffer);
            ffmpeg_->swsCtx = sws_getContext(
                w, h, srcFmt, w, h, AV_PIX_FMT_RGBA, SWS_BILINEAR, nullptr, nullptr, nullptr
            );
            const int numBytes = av_image_get_buffer_size(AV_PIX_FMT_RGBA, w, h, 1);
            ffmpeg_->rgbaBuffer = static_cast<uint8_t*>(av_malloc(static_cast<size_t>(numBytes)));
            av_image_fill_arrays(
                ffmpeg_->rgbaFrame->data, ffmpeg_->rgbaFrame->linesize,
                ffmpeg_->rgbaBuffer, AV_PIX_FMT_RGBA, w, h, 1
            );
            ffmpeg_->swsWidth = w;
            ffmpeg_->swsHeight = h;
            ffmpeg_->swsSrcFmt = srcFmt;
            ANativeWindow_setBuffersGeometry(window_, w, h, WINDOW_FORMAT_RGBA_8888);
        }

        if (ffmpeg_->swsCtx && ffmpeg_->rgbaBuffer) {
            sws_scale(
                ffmpeg_->swsCtx,
                ffmpeg_->frame->data, ffmpeg_->frame->linesize, 0, h,
                ffmpeg_->rgbaFrame->data, ffmpeg_->rgbaFrame->linesize
            );

            ANativeWindow_Buffer outBuf{};
            if (ANativeWindow_lock(window_, &outBuf, nullptr) == 0) {
                auto* dst = static_cast<uint8_t*>(outBuf.bits);
                const uint8_t* src = ffmpeg_->rgbaFrame->data[0];
                const int copyW = std::min(w, outBuf.width);
                const int copyH = std::min(h, outBuf.height);
                const size_t rowBytes = static_cast<size_t>(copyW) * 4;
                for (int y = 0; y < copyH; ++y) {
                    std::memcpy(
                        dst + static_cast<size_t>(y) * static_cast<size_t>(outBuf.stride) * 4,
                        src + static_cast<size_t>(y) * static_cast<size_t>(ffmpeg_->rgbaFrame->linesize[0]),
                        rowBytes
                    );
                }
                ANativeWindow_unlockAndPost(window_);
                renderedFrames_.fetch_add(1, std::memory_order_relaxed);
                lastPtsUs_.store(ptsUs, std::memory_order_relaxed);
                lastRenderedSourceUs_ = ptsUs;
                lastRenderedMonoMs_ = monotonicNowMs();
                if (!playing) lastPausedTargetUs_ = targetSourceUs;
            }
        }
        break;
    }
    return true;
#else
    (void)targetSourceUs;
    (void)playing;
    (void)forceExactFrame;
    return false;
#endif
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
    const int64_t initTargetUs = mapTimelineToSourceUs(masterClock_.getCurrentTimelineUs());
    seekActiveBackend(initTargetUs);

    while (!stopRequested_.load(std::memory_order_acquire)) {
        const bool playing = masterClock_.isPlaying();
        const uint64_t seekGen = masterClock_.getSeekGeneration();
        const int64_t timelineUs = masterClock_.getCurrentTimelineUs();
        const int64_t targetSourceUs = mapTimelineToSourceUs(timelineUs);

        const bool seekChanged = (seekGen != observedSeekGen_);
        const bool farBehind = (lastRenderedSourceUs_ >= 0) &&
            (targetSourceUs > lastRenderedSourceUs_ + video_policy::kHardSeekThresholdUs ||
             targetSourceUs + video_policy::kLateDropThresholdUs < lastRenderedSourceUs_);

        if (seekChanged || farBehind) {
            observedSeekGen_ = seekGen;
            seekActiveBackend(targetSourceUs);
            lastRenderedSourceUs_ = -1;
            lastPausedTargetUs_ = -1;
        }

        // On pause/scrub: once exact target frame is rendered, park on condition_variable (zero CPU spin).
        if (!playing && lastPausedTargetUs_ == targetSourceUs && !seekChanged) {
            std::unique_lock<std::mutex> lock(wakeMutex_);
            const uint64_t token = localWakeToken_.load(std::memory_order_acquire);
            wakeCv_.wait(lock, [&]() {
                return stopRequested_.load(std::memory_order_acquire) ||
                       masterClock_.isPlaying() ||
                       masterClock_.getSeekGeneration() != observedSeekGen_ ||
                       localWakeToken_.load(std::memory_order_acquire) != token;
            });
            continue;
        }

        const bool forceExact = !playing && (lastPausedTargetUs_ != targetSourceUs);
        const NativeDecodeMode mode = activeMode();
        bool stepOk = false;
        if (mode == NativeDecodeMode::HW_MEDIACODEC || mode == NativeDecodeMode::SW_MEDIACODEC) {
            stepOk = stepMediaCodec(targetSourceUs, playing, forceExact);
        } else if (mode == NativeDecodeMode::SW_FFMPEG) {
            stepOk = stepFfmpeg(targetSourceUs, playing, forceExact);
        }

        const int64_t nowMs = monotonicNowMs();
        const bool watchdogStalled = !outputEos_ && (playing || forceExact) &&
            (nowMs - lastProgressMonoMs_ >= video_policy::kWatchdogStallTimeoutMs);

        if (watchdogStalled) {
            isStalled_.store(true, std::memory_order_release);
        }

        // Silent Software Fallback on HW error or stall watchdog timeout
        if ((!stepOk || watchdogStalled) && mode == NativeDecodeMode::HW_MEDIACODEC && !swFallbackAttempted_) {
            __android_log_print(
                ANDROID_LOG_WARN,
                kLogTag,
                "HW decoder failure/stall (layer=%d stepOk=%d stalled=%d); falling back silently to SW",
                spec_.layerId, stepOk ? 1 : 0, watchdogStalled ? 1 : 0
            );
            if (openSoftwareFallback()) {
                seekActiveBackend(targetSourceUs);
                lastRenderedSourceUs_ = -1;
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
