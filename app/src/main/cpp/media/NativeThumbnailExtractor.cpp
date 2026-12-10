#include "media/NativeThumbnailExtractor.h"

#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <mutex>
#include <unordered_map>
#include <vector>

#include "media/NativeFfmpegDemuxer.h"
#include "video/NativeColorConversion.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutThumbExt";
constexpr int64_t kForwardDecodeMaxGapUs = 1500000LL; // 1.5s: decode forward instead of re-seeking
constexpr int kMaxPacketsPerSeekExact = 240;
constexpr int kMaxPacketsPerSeekKeyframe = 64;
constexpr int kMaxDecodedFramesExact = 160;

// Bounded concurrency semaphore limiting active FFmpeg thumbnail decoders (prevents 4K OOM on 2-3GB RAM)
std::mutex gConcurrencyMutex;
std::condition_variable gConcurrencyCv;
int32_t gActiveExtractors = 0;

class ScopedExtractorPermit {
public:
    ScopedExtractorPermit() {
        std::unique_lock<std::mutex> lock(gConcurrencyMutex);
        gConcurrencyCv.wait(lock, []() {
            return gActiveExtractors < NativeThumbnailExtractor::kMaxConcurrentExtractors;
        });
        ++gActiveExtractors;
    }

    ~ScopedExtractorPermit() {
        {
            std::lock_guard<std::mutex> lock(gConcurrencyMutex);
            --gActiveExtractors;
        }
        gConcurrencyCv.notify_one();
    }

    ScopedExtractorPermit(const ScopedExtractorPermit&) = delete;
    ScopedExtractorPermit& operator=(const ScopedExtractorPermit&) = delete;
};

// Active batch-strip cancellation registry (strictly bounded to prevent unbounded map growth)
constexpr size_t kMaxTrackedCancelFlags = 64;
std::mutex gCancelMutex;
std::unordered_map<int64_t, std::shared_ptr<std::atomic<bool>>> gCancelFlags;
std::deque<int64_t> gCancelOrder;

void evictOldestCancelFlagsLocked() {
    while (gCancelFlags.size() >= kMaxTrackedCancelFlags && !gCancelOrder.empty()) {
        const int64_t oldest = gCancelOrder.front();
        gCancelOrder.pop_front();
        gCancelFlags.erase(oldest);
    }
    if (gCancelFlags.size() >= kMaxTrackedCancelFlags) {
        gCancelFlags.clear();
        gCancelOrder.clear();
    }
}

inline uint16_t packRgb565(uint8_t r, uint8_t g, uint8_t b) noexcept {
    return static_cast<uint16_t>(
        ((static_cast<uint16_t>(r) & 0xF8u) << 8) |
        ((static_cast<uint16_t>(g) & 0xFCu) << 3) |
        (static_cast<uint16_t>(b) >> 3)
    );
}

void clearTargetOpaqueBlack(const NativeThumbnailBitmapTarget& target) noexcept {
    if (target.pixels == nullptr || target.width <= 0 || target.height <= 0 || target.strideBytes <= 0) {
        return;
    }
    auto* base = static_cast<uint8_t*>(target.pixels);
    if (target.androidBitmapFormat == ANDROID_BITMAP_FORMAT_RGB_565) {
        for (int32_t y = 0; y < target.height; ++y) {
            std::memset(base + static_cast<size_t>(y) * static_cast<size_t>(target.strideBytes),
                        0,
                        static_cast<size_t>(target.width) * 2u);
        }
    } else if (target.androidBitmapFormat == ANDROID_BITMAP_FORMAT_RGBA_8888) {
        for (int32_t y = 0; y < target.height; ++y) {
            auto* row = reinterpret_cast<uint32_t*>(
                base + static_cast<size_t>(y) * static_cast<size_t>(target.strideBytes)
            );
            for (int32_t x = 0; x < target.width; ++x) {
                row[x] = 0xFF000000u; // opaque black (R=0,G=0,B=0,A=255)
            }
        }
    }
}

/**
 * Reusable FFmpeg decode + swscale + rotate + AndroidBitmap pixel writer session.
 * Opened ONCE per clip for single or batch-strip extraction.
 */
class ThumbnailDecodeSession {
public:
    ThumbnailDecodeSession() = default;
    ~ThumbnailDecodeSession() { close(); }

    ThumbnailDecodeSession(const ThumbnailDecodeSession&) = delete;
    ThumbnailDecodeSession& operator=(const ThumbnailDecodeSession&) = delete;

    bool openPath(const std::string& path, bool fastKeyframe) {
        if (!demuxer_.openFromPath(path, /* fastProbe= */ true)) {
            return false;
        }
        return initDecoder(fastKeyframe);
    }

    bool openFd(int fd, int64_t length, bool fastKeyframe) {
        if (!demuxer_.openFromFd(fd, length, /* fastProbe= */ true)) {
            return false;
        }
        return initDecoder(fastKeyframe);
    }

    bool extractAt(
        int64_t targetUs,
        bool fastKeyframe,
        const NativeThumbnailBitmapTarget& target
    ) {
        if (codecCtx_ == nullptr || frame_ == nullptr || packet_ == nullptr ||
            target.pixels == nullptr || target.width <= 0 || target.height <= 0) {
            return false;
        }
        if (target.androidBitmapFormat != ANDROID_BITMAP_FORMAT_RGBA_8888 &&
            target.androidBitmapFormat != ANDROID_BITMAP_FORMAT_RGB_565) {
            return false;
        }

        const int64_t safeTargetUs = std::max<int64_t>(0, targetUs);
        const int64_t durationUs = demuxer_.streamInfo().durationUs;
        const int64_t clampedTargetUs = (durationUs > 0)
            ? std::min<int64_t>(safeTargetUs, std::max<int64_t>(0, durationUs - 1000LL))
            : safeTargetUs;

        const bool decoded = decodeFrameForTimestamp(clampedTargetUs, fastKeyframe);
        if (!decoded) {
            return false;
        }
        return writeFrameToTarget(frame_, target);
    }

    void close() {
        if (swsCtx_ != nullptr) {
            sws_freeContext(swsCtx_);
            swsCtx_ = nullptr;
        }
        if (bestFrame_ != nullptr) {
            av_frame_free(&bestFrame_);
            bestFrame_ = nullptr;
        }
        if (frame_ != nullptr) {
            av_frame_free(&frame_);
            frame_ = nullptr;
        }
        if (packet_ != nullptr) {
            av_packet_free(&packet_);
            packet_ = nullptr;
        }
        if (codecCtx_ != nullptr) {
            avcodec_free_context(&codecCtx_);
            codecCtx_ = nullptr;
        }
        demuxer_.close();
        rgbaScratch_.clear();
        swsSrcW_ = 0;
        swsSrcH_ = 0;
        swsDstW_ = 0;
        swsDstH_ = 0;
        swsSrcFmt_ = AV_PIX_FMT_NONE;
        lastDecodedPtsUs_ = -1;
        hasDecodedAny_ = false;
    }

private:
    bool initDecoder(bool fastKeyframe) {
        if (!demuxer_.selectStream(NativeMediaKind::Video, /* enableBitstreamFilter= */ false)) {
            return false;
        }
        const AVCodecParameters* par = demuxer_.activeCodecParameters();
        if (par == nullptr) return false;

        const AVCodec* decoder = avcodec_find_decoder(par->codec_id);
        if (decoder == nullptr) return false;

        codecCtx_ = avcodec_alloc_context3(decoder);
        if (codecCtx_ == nullptr) return false;

        if (avcodec_parameters_to_context(codecCtx_, par) < 0) {
            close();
            return false;
        }

        // Keep thread count bounded so concurrent thumbnail extraction never starves preview/UI
        codecCtx_->thread_count = 2;
        codecCtx_->flags2 |= AV_CODEC_FLAG2_FAST;
        codecCtx_->skip_frame = fastKeyframe ? AVDISCARD_NONKEY : AVDISCARD_DEFAULT;
        fastKeyframeMode_ = fastKeyframe;

        if (avcodec_open2(codecCtx_, decoder, nullptr) < 0) {
            close();
            return false;
        }

        frame_ = av_frame_alloc();
        bestFrame_ = av_frame_alloc();
        packet_ = av_packet_alloc();
        if (frame_ == nullptr || bestFrame_ == nullptr || packet_ == nullptr) {
            close();
            return false;
        }

        rotationDegrees_ = ((demuxer_.streamInfo().rotationDegrees % 360) + 360) % 360;
        return true;
    }

    int64_t framePtsUs(const AVFrame* f) const noexcept {
        if (f == nullptr) return 0;
        const AVStream* stream = demuxer_.activeStream();
        const AVRational tb = (stream != nullptr) ? stream->time_base : AVRational{1, 1000000};
        const int64_t startOffsetUs = demuxer_.streamInfo().videoStartTimeUs;
        const int64_t raw = (f->best_effort_timestamp != AV_NOPTS_VALUE) ? f->best_effort_timestamp : f->pts;
        if (raw == AV_NOPTS_VALUE) return std::max<int64_t>(0, lastDecodedPtsUs_);
        const int64_t us = av_rescale_q(raw, tb, AVRational{1, 1000000});
        return std::max<int64_t>(0, us - std::max<int64_t>(0, startOffsetUs));
    }

    bool decodeFrameForTimestamp(int64_t targetUs, bool fastKeyframe) {
        const bool needSeek = !hasDecodedAny_ ||
            targetUs < lastDecodedPtsUs_ ||
            (targetUs - lastDecodedPtsUs_) > kForwardDecodeMaxGapUs;

        if (needSeek) {
            demuxer_.seekToUs(targetUs);
            avcodec_flush_buffers(codecCtx_);
        }

        // Fast keyframe mode skips non-key frames; if the container has intra-refresh without
        // key flags and returns nothing, retry once with AVDISCARD_DEFAULT.
        if (decodePass(targetUs, fastKeyframe)) {
            return true;
        }
        if (fastKeyframe) {
            codecCtx_->skip_frame = AVDISCARD_DEFAULT;
            demuxer_.seekToUs(targetUs);
            avcodec_flush_buffers(codecCtx_);
            const bool recovered = decodePass(targetUs, /* fastKeyframe= */ false);
            codecCtx_->skip_frame = fastKeyframeMode_ ? AVDISCARD_NONKEY : AVDISCARD_DEFAULT;
            return recovered;
        }
        return false;
    }

    bool decodePass(int64_t targetUs, bool fastKeyframe) {
        av_frame_unref(bestFrame_);
        bool hasBest = false;
        int64_t bestPtsUs = -1;
        bool inputEos = false;
        int packetsRead = 0;
        int framesDecoded = 0;
        const int maxPackets = fastKeyframe ? kMaxPacketsPerSeekKeyframe : kMaxPacketsPerSeekExact;
        constexpr int64_t kExactToleranceUs = 20000LL; // 20ms

        while (packetsRead <= maxPackets && framesDecoded < kMaxDecodedFramesExact) {
            const int rx = avcodec_receive_frame(codecCtx_, frame_);
            if (rx == 0) {
                ++framesDecoded;
                if (frame_->width > 0 && frame_->height > 0) {
                    const int64_t ptsUs = framePtsUs(frame_);
                    lastDecodedPtsUs_ = ptsUs;
                    hasDecodedAny_ = true;

                    if (fastKeyframe || ptsUs >= targetUs - kExactToleranceUs) {
                        return true;
                    }
                    // Keep latest frame before targetUs in case stream hits EOF or GOP cap
                    av_frame_unref(bestFrame_);
                    av_frame_move_ref(bestFrame_, frame_);
                    hasBest = true;
                    bestPtsUs = ptsUs;
                } else {
                    av_frame_unref(frame_);
                }
                continue;
            }
            if (rx == AVERROR_EOF) {
                break;
            }
            if (rx != AVERROR(EAGAIN)) {
                break;
            }
            if (inputEos) {
                break;
            }

            int64_t pktPtsUs = 0;
            bool isKey = false;
            const int readRes = demuxer_.readNextPacket(packet_, pktPtsUs, isKey);
            if (readRes == 1) {
                ++packetsRead;
                avcodec_send_packet(codecCtx_, packet_);
                av_packet_unref(packet_);
            } else {
                av_packet_unref(packet_);
                avcodec_send_packet(codecCtx_, nullptr);
                inputEos = true;
            }
        }

        if (hasBest) {
            av_frame_unref(frame_);
            av_frame_move_ref(frame_, bestFrame_);
            lastDecodedPtsUs_ = bestPtsUs;
            return true;
        }
        return false;
    }

    bool writeFrameToTarget(const AVFrame* src, const NativeThumbnailBitmapTarget& target) {
        if (src == nullptr || src->width <= 0 || src->height <= 0) return false;

        const int32_t rawW = src->width;
        const int32_t rawH = src->height;
        const int32_t rot = rotationDegrees_;
        const bool swapAxes = (rot == 90 || rot == 270);
        const int32_t dispW = swapAxes ? rawH : rawW;
        const int32_t dispH = swapAxes ? rawW : rawH;

        // Fit oriented display dimensions into target Bitmap preserving exact aspect ratio
        const double scale = std::min(
            static_cast<double>(target.width) / static_cast<double>(dispW),
            static_cast<double>(target.height) / static_cast<double>(dispH)
        );
        const int32_t fitW = std::clamp(
            static_cast<int32_t>(std::lround(static_cast<double>(dispW) * scale)),
            1,
            target.width
        );
        const int32_t fitH = std::clamp(
            static_cast<int32_t>(std::lround(static_cast<double>(dispH) * scale)),
            1,
            target.height
        );
        const int32_t offX = (target.width - fitW) / 2;
        const int32_t offY = (target.height - fitH) / 2;

        // Downscale BEFORE rotating so 4K frames only allocate a tiny thumbnail scratch buffer!
        const int32_t scaledRawW = swapAxes ? fitH : fitW;
        const int32_t scaledRawH = swapAxes ? fitW : fitH;

        const auto srcFmt = static_cast<AVPixelFormat>(src->format);
        const AVColorSpace frameCs = (src->colorspace != AVCOL_SPC_UNSPECIFIED)
            ? src->colorspace
            : static_cast<AVColorSpace>(demuxer_.streamInfo().colorSpace);
        const AVColorRange frameRange = src->color_range;
        const AVColorTransferCharacteristic frameTrc = (src->color_trc != AVCOL_TRC_UNSPECIFIED)
            ? src->color_trc
            : static_cast<AVColorTransferCharacteristic>(demuxer_.streamInfo().colorTransfer);

        if (swsCtx_ == nullptr || swsSrcW_ != rawW || swsSrcH_ != rawH ||
            swsDstW_ != scaledRawW || swsDstH_ != scaledRawH || swsSrcFmt_ != srcFmt) {
            if (swsCtx_ != nullptr) {
                sws_freeContext(swsCtx_);
                swsCtx_ = nullptr;
            }
            swsCtx_ = color_conv::createRgbaSwsContext(
                rawW, rawH, srcFmt,
                scaledRawW, scaledRawH,
                frameCs, frameRange, frameTrc
            );
            if (swsCtx_ == nullptr) return false;
            swsSrcW_ = rawW;
            swsSrcH_ = rawH;
            swsDstW_ = scaledRawW;
            swsDstH_ = scaledRawH;
            swsSrcFmt_ = srcFmt;
        }

        const int32_t scratchStride = scaledRawW * 4;
        rgbaScratch_.resize(static_cast<size_t>(scratchStride) * static_cast<size_t>(scaledRawH));
        uint8_t* dstPlanes[4] = {rgbaScratch_.data(), nullptr, nullptr, nullptr};
        int dstLinesizes[4] = {scratchStride, 0, 0, 0};

        const int scaledRows = sws_scale(
            swsCtx_,
            src->data,
            src->linesize,
            0,
            rawH,
            dstPlanes,
            dstLinesizes
        );
        if (scaledRows <= 0) return false;

        // Apply fast PQ/HLG LUT tone-mapping on the small thumbnail buffer if HDR
        color_conv::applyHdrToneMapInPlace(
            rgbaScratch_.data(),
            scratchStride,
            scaledRawW,
            scaledRawH,
            frameTrc
        );

        // Fill letterbox margins only if target aspect ratio differs from video display aspect
        if (fitW < target.width || fitH < target.height) {
            clearTargetOpaqueBlack(target);
        }

        auto* dstBase = static_cast<uint8_t*>(target.pixels);
        const bool isRgb565 = (target.androidBitmapFormat == ANDROID_BITMAP_FORMAT_RGB_565);

        if (rot == 0 && !isRgb565) {
            // Fast direct row memcpy for upright RGBA_8888
            const size_t copyRowBytes = static_cast<size_t>(fitW) * 4u;
            for (int32_t y = 0; y < fitH; ++y) {
                const uint8_t* srcRow = rgbaScratch_.data() + static_cast<size_t>(y) * static_cast<size_t>(scratchStride);
                uint8_t* dstRow = dstBase +
                    static_cast<size_t>(offY + y) * static_cast<size_t>(target.strideBytes) +
                    static_cast<size_t>(offX) * 4u;
                std::memcpy(dstRow, srcRow, copyRowBytes);
            }
            return true;
        }

        for (int32_t sy = 0; sy < scaledRawH; ++sy) {
            const uint8_t* srcRow = rgbaScratch_.data() + static_cast<size_t>(sy) * static_cast<size_t>(scratchStride);
            for (int32_t sx = 0; sx < scaledRawW; ++sx) {
                int32_t dx = sx;
                int32_t dy = sy;
                if (rot == 90) {
                    dx = scaledRawH - 1 - sy;
                    dy = sx;
                } else if (rot == 180) {
                    dx = scaledRawW - 1 - sx;
                    dy = scaledRawH - 1 - sy;
                } else if (rot == 270) {
                    dx = sy;
                    dy = scaledRawW - 1 - sx;
                }
                const int32_t tx = offX + dx;
                const int32_t ty = offY + dy;
                if (tx < 0 || tx >= target.width || ty < 0 || ty >= target.height) continue;

                const uint8_t* sp = srcRow + static_cast<size_t>(sx) * 4u;
                if (isRgb565) {
                    auto* dstPx = reinterpret_cast<uint16_t*>(
                        dstBase + static_cast<size_t>(ty) * static_cast<size_t>(target.strideBytes)
                    ) + tx;
                    *dstPx = packRgb565(sp[0], sp[1], sp[2]);
                } else {
                    uint8_t* dp = dstBase +
                        static_cast<size_t>(ty) * static_cast<size_t>(target.strideBytes) +
                        static_cast<size_t>(tx) * 4u;
                    dp[0] = sp[0];
                    dp[1] = sp[1];
                    dp[2] = sp[2];
                    dp[3] = 255u;
                }
            }
        }
        return true;
    }

    NativeFfmpegDemuxer demuxer_;
    AVCodecContext* codecCtx_ = nullptr;
    AVFrame* frame_ = nullptr;
    AVFrame* bestFrame_ = nullptr;
    AVPacket* packet_ = nullptr;
    SwsContext* swsCtx_ = nullptr;
    std::vector<uint8_t> rgbaScratch_;

    int32_t swsSrcW_ = 0;
    int32_t swsSrcH_ = 0;
    int32_t swsDstW_ = 0;
    int32_t swsDstH_ = 0;
    AVPixelFormat swsSrcFmt_ = AV_PIX_FMT_NONE;
    int32_t rotationDegrees_ = 0;
    bool fastKeyframeMode_ = true;
    int64_t lastDecodedPtsUs_ = -1;
    bool hasDecodedAny_ = false;
};

int32_t runStripLoop(
    ThumbnailDecodeSession& session,
    const std::vector<int64_t>& timestampsUs,
    bool fastKeyframe,
    const std::shared_ptr<std::atomic<bool>>& cancelFlag,
    const NativeBitmapWriteCallback& writeAtIndex
) {
    int32_t extractedCount = 0;
    for (size_t i = 0; i < timestampsUs.size(); ++i) {
        if (cancelFlag && cancelFlag->load(std::memory_order_acquire)) {
            break;
        }
        const int64_t tsUs = timestampsUs[i];
        const bool ok = writeAtIndex(i, [&](const NativeThumbnailBitmapTarget& target) -> bool {
            return session.extractAt(tsUs, fastKeyframe, target);
        });
        if (ok) {
            ++extractedCount;
        }
    }
    return extractedCount;
}

} // namespace

std::shared_ptr<std::atomic<bool>> NativeThumbnailExtractor::acquireCancelFlag(int64_t cancelToken) {
    if (cancelToken == 0) return nullptr;
    std::lock_guard<std::mutex> lock(gCancelMutex);
    auto it = gCancelFlags.find(cancelToken);
    if (it != gCancelFlags.end() && it->second) {
        return it->second;
    }
    evictOldestCancelFlagsLocked();
    auto flag = std::make_shared<std::atomic<bool>>(false);
    gCancelFlags[cancelToken] = flag;
    gCancelOrder.push_back(cancelToken);
    return flag;
}

void NativeThumbnailExtractor::releaseCancelFlag(int64_t cancelToken) {
    if (cancelToken == 0) return;
    std::lock_guard<std::mutex> lock(gCancelMutex);
    gCancelFlags.erase(cancelToken);
    if (gCancelFlags.empty()) {
        gCancelOrder.clear();
    }
}

void NativeThumbnailExtractor::cancelStrip(int64_t cancelToken) {
    if (cancelToken == 0) return;
    std::lock_guard<std::mutex> lock(gCancelMutex);
    auto it = gCancelFlags.find(cancelToken);
    if (it != gCancelFlags.end() && it->second) {
        it->second->store(true, std::memory_order_release);
    } else {
        // Pre-mark cancelled in case cancel arrives just before worker enters strip loop
        evictOldestCancelFlagsLocked();
        gCancelFlags[cancelToken] = std::make_shared<std::atomic<bool>>(true);
        gCancelOrder.push_back(cancelToken);
    }
}

bool NativeThumbnailExtractor::extractFrameFromPath(
    const std::string& path,
    int64_t timeUs,
    bool fastKeyframe,
    const NativeThumbnailBitmapTarget& target
) {
    if (path.empty() || target.pixels == nullptr || target.width <= 0 || target.height <= 0) {
        return false;
    }
    ScopedExtractorPermit permit;
    ThumbnailDecodeSession session;
    if (!session.openPath(path, fastKeyframe)) {
        return false;
    }
    return session.extractAt(timeUs, fastKeyframe, target);
}

bool NativeThumbnailExtractor::extractFrameFromFd(
    int fd,
    int64_t length,
    int64_t timeUs,
    bool fastKeyframe,
    const NativeThumbnailBitmapTarget& target
) {
    if (fd < 0 || target.pixels == nullptr || target.width <= 0 || target.height <= 0) {
        return false;
    }
    ScopedExtractorPermit permit;
    ThumbnailDecodeSession session;
    if (!session.openFd(fd, length, fastKeyframe)) {
        return false;
    }
    return session.extractAt(timeUs, fastKeyframe, target);
}

int32_t NativeThumbnailExtractor::extractStripFromPath(
    const std::string& path,
    const std::vector<int64_t>& timestampsUs,
    bool fastKeyframe,
    int64_t cancelToken,
    const NativeBitmapWriteCallback& writeAtIndex
) {
    if (path.empty() || timestampsUs.empty() || !writeAtIndex) {
        return 0;
    }
    auto cancelFlag = acquireCancelFlag(cancelToken);
    if (cancelFlag && cancelFlag->load(std::memory_order_acquire)) {
        releaseCancelFlag(cancelToken);
        return 0;
    }

    int32_t extracted = 0;
    {
        ScopedExtractorPermit permit;
        ThumbnailDecodeSession session;
        if (session.openPath(path, fastKeyframe)) {
            extracted = runStripLoop(session, timestampsUs, fastKeyframe, cancelFlag, writeAtIndex);
        } else {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "extractStripFromPath open failed: %s", path.c_str());
        }
    }
    releaseCancelFlag(cancelToken);
    return extracted;
}

int32_t NativeThumbnailExtractor::extractStripFromFd(
    int fd,
    int64_t length,
    const std::vector<int64_t>& timestampsUs,
    bool fastKeyframe,
    int64_t cancelToken,
    const NativeBitmapWriteCallback& writeAtIndex
) {
    if (fd < 0 || timestampsUs.empty() || !writeAtIndex) {
        return 0;
    }
    auto cancelFlag = acquireCancelFlag(cancelToken);
    if (cancelFlag && cancelFlag->load(std::memory_order_acquire)) {
        releaseCancelFlag(cancelToken);
        return 0;
    }

    int32_t extracted = 0;
    {
        ScopedExtractorPermit permit;
        ThumbnailDecodeSession session;
        if (session.openFd(fd, length, fastKeyframe)) {
            extracted = runStripLoop(session, timestampsUs, fastKeyframe, cancelFlag, writeAtIndex);
        } else {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "extractStripFromFd open failed: fd=%d", fd);
        }
    }
    releaseCancelFlag(cancelToken);
    return extracted;
}

} // namespace flowcut
