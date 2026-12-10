#include "gl/NativeImageTextureCache.h"

#include <android/log.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstring>
#include <fstream>
#include <sstream>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/display.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}

#include "codec/NativeDeviceQuirkRegistry.h"
#include "media/NativeFfmpegDemuxer.h"

namespace flowcut {
namespace {

constexpr const char* kImgTag = "FlowCutImgCache";

std::string stripFileScheme(const std::string& uri) {
    constexpr const char* kPrefix = "file://";
    if (uri.rfind(kPrefix, 0) == 0) {
        return uri.substr(std::strlen(kPrefix));
    }
    return uri;
}

bool endsWithIgnoreCase(const std::string& s, const char* suffix) {
    const size_t slen = std::strlen(suffix);
    if (s.size() < slen) return false;
    const size_t off = s.size() - slen;
    for (size_t i = 0; i < slen; ++i) {
        const char a = static_cast<char>(std::tolower(static_cast<unsigned char>(s[off + i])));
        const char b = static_cast<char>(std::tolower(static_cast<unsigned char>(suffix[i])));
        if (a != b) return false;
    }
    return true;
}

bool parseHexArgb(const std::string& str, uint8_t& r, uint8_t& g, uint8_t& b, uint8_t& a) {
    std::string hex = str;
    if (!hex.empty() && hex[0] == '#') hex = hex.substr(1);
    if (hex.rfind("0x", 0) == 0 || hex.rfind("0X", 0) == 0) hex = hex.substr(2);
    if (hex.size() != 6 && hex.size() != 8) return false;

    uint32_t val = 0;
    try {
        val = static_cast<uint32_t>(std::stoul(hex, nullptr, 16));
    } catch (...) {
        return false;
    }
    if (hex.size() == 6) {
        a = 255;
        r = static_cast<uint8_t>((val >> 16) & 0xFFu);
        g = static_cast<uint8_t>((val >> 8) & 0xFFu);
        b = static_cast<uint8_t>(val & 0xFFu);
    } else {
        a = static_cast<uint8_t>((val >> 24) & 0xFFu);
        r = static_cast<uint8_t>((val >> 16) & 0xFFu);
        g = static_cast<uint8_t>((val >> 8) & 0xFFu);
        b = static_cast<uint8_t>(val & 0xFFu);
    }
    return true;
}

int32_t resolveMaxDecodeDimPx(int32_t glMaxTexSize) {
    const NativeDeviceQuirks q = NativeDeviceQuirkRegistry::instance().currentQuirks();
    int32_t tierCap = 1920;
    if (q.isSingleVpuChipset || q.maxConcurrentHwDecoders <= 2) {
        tierCap = 1280;
    }
    if (glMaxTexSize > 0) {
        tierCap = std::min(tierCap, glMaxTexSize);
    }
    return std::clamp<int32_t>(tierCap, 512, 2048);
}

void computeScaledDimensions(int32_t srcW, int32_t srcH, int32_t maxDim, int32_t& outW, int32_t& outH) {
    const int32_t sw = std::max<int32_t>(2, srcW);
    const int32_t sh = std::max<int32_t>(2, srcH);
    const int32_t longSide = std::max(sw, sh);
    if (longSide <= maxDim) {
        outW = sw;
        outH = sh;
        return;
    }
    const double scale = static_cast<double>(maxDim) / static_cast<double>(longSide);
    outW = std::max<int32_t>(2, static_cast<int32_t>(std::llround(sw * scale)));
    outH = std::max<int32_t>(2, static_cast<int32_t>(std::llround(sh * scale)));
}

/**
 * Converts top-down RGBA8888 buffer (row 0 = top) into GL bottom-up RGBA8888 buffer (row 0 = bottom)
 * while applying clockwise rotation metadata (0, 90, 180, 270 degrees).
 */
void rotateAndFlipToGlBottomUp(
    const uint8_t* srcRgba,
    int32_t srcW,
    int32_t srcH,
    int32_t rotationDeg,
    std::vector<uint8_t>& dstRgba,
    int32_t& dstW,
    int32_t& dstH
) {
    const int32_t rot = ((rotationDeg % 360) + 360) % 360;
    if (rot == 90 || rot == 270) {
        dstW = srcH;
        dstH = srcW;
    } else {
        dstW = srcW;
        dstH = srcH;
    }

    dstRgba.resize(static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 4u);

    for (int32_t y = 0; y < srcH; ++y) {
        for (int32_t x = 0; x < srcW; ++x) {
            int32_t rx = x;
            int32_t ry = y;
            if (rot == 90) {
                rx = srcH - 1 - y;
                ry = x;
            } else if (rot == 180) {
                rx = srcW - 1 - x;
                ry = srcH - 1 - y;
            } else if (rot == 270) {
                rx = y;
                ry = srcW - 1 - x;
            }
            // Flip Y so GL texture row 0 = visual bottom (standard GL bottom-up convention)
            const int32_t glY = dstH - 1 - ry;
            const size_t srcOff = (static_cast<size_t>(y) * static_cast<size_t>(srcW) + static_cast<size_t>(x)) * 4u;
            const size_t dstOff = (static_cast<size_t>(glY) * static_cast<size_t>(dstW) + static_cast<size_t>(rx)) * 4u;
            std::memcpy(dstRgba.data() + dstOff, srcRgba + srcOff, 4u);
        }
    }
}

} // namespace

NativeImageTextureCache::NativeImageTextureCache() = default;

NativeImageTextureCache::~NativeImageTextureCache() {
    shutdown();
}

std::string NativeImageTextureCache::makeCacheKey(
    const std::string& mediaUri,
    bool isStill,
    bool isFreeze,
    int64_t freezeSourceUs
) {
    if (isStill) {
        return "still:" + mediaUri;
    }
    if (isFreeze) {
        return "freeze:" + mediaUri + "@" + std::to_string(std::max<int64_t>(0, freezeSourceUs));
    }
    return "img:" + mediaUri;
}

void NativeImageTextureCache::setTextureReadyCallback(std::function<void()> callback) {
    std::lock_guard<std::mutex> lock(mutex_);
    onReadyCallback_ = std::move(callback);
}

void NativeImageTextureCache::setMaxCachedTextures(size_t maxEntries) noexcept {
    maxCachedTextures_.store(
        std::clamp<size_t>(maxEntries, 2u, kMaxCachedGlTextures),
        std::memory_order_release
    );
}

void NativeImageTextureCache::registerFdSource(const std::string& cacheKey, int fd, int64_t length) {
    if (cacheKey.empty() || fd < 0) return;
    auto sharedFd = sharedFdPool_.acquire(fd, cacheKey);
    if (!sharedFd || !sharedFd->valid()) return;

    std::lock_guard<std::mutex> lock(mutex_);
    fdSources_[cacheKey] = FdSource{std::move(sharedFd), length};
    // Allow re-attempt if an earlier attempt failed before FD was registered.
    failedKeys_.erase(cacheKey);
}

void NativeImageTextureCache::ensureWorkerStarted() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (workerStarted_ || stopRequested_) return;
    workerStarted_ = true;
    workerThread_ = std::thread(&NativeImageTextureCache::workerLoop, this);
}

NativeCachedImageTexture NativeImageTextureCache::resolveOrRequestOnGlThread(
    const std::string& cacheKey,
    const std::string& mediaUri,
    bool isStill,
    bool isFreeze,
    int64_t freezeSourceUs,
    int32_t rotationHintDeg
) {
    if (glMaxTextureSize_ <= 0) {
        GLint maxTex = 2048;
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTex);
        glMaxTextureSize_ = std::max<int32_t>(512, maxTex);
    }

    drainPendingUploadsOnGlThread();

    auto it = glEntries_.find(cacheKey);
    if (it != glEntries_.end() && it->second.texId != 0u) {
        it->second.lastUsedTick = ++lruTick_;
        return NativeCachedImageTexture{it->second.texId, it->second.width, it->second.height};
    }

    if (cacheKey.empty() || mediaUri.empty()) {
        return NativeCachedImageTexture{};
    }

    ensureWorkerStarted();
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (stopRequested_) return NativeCachedImageTexture{};
        if (inFlightKeys_.find(cacheKey) == inFlightKeys_.end() &&
            failedKeys_.find(cacheKey) == failedKeys_.end()) {
            inFlightKeys_.insert(cacheKey);
            DecodeRequest req;
            req.cacheKey = cacheKey;
            req.mediaUri = mediaUri;
            req.isStill = isStill;
            req.isFreeze = isFreeze;
            req.freezeSourceUs = std::max<int64_t>(0, freezeSourceUs);
            req.rotationHintDeg = rotationHintDeg;
            req.maxDimPx = resolveMaxDecodeDimPx(glMaxTextureSize_);
            requestQueue_.push_back(std::move(req));
            cv_.notify_one();
        }
    }

    return NativeCachedImageTexture{};
}

void NativeImageTextureCache::drainPendingUploadsOnGlThread() {
    std::deque<DecodedRgba> localUploads;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (readyUploads_.empty()) return;
        localUploads.swap(readyUploads_);
    }

    while (!localUploads.empty()) {
        DecodedRgba item = std::move(localUploads.front());
        localUploads.pop_front();
        if (!item.success || item.width <= 0 || item.height <= 0 || item.rgba.empty()) continue;

        auto existing = glEntries_.find(item.cacheKey);
        if (existing != glEntries_.end() && existing->second.texId != 0u) {
            glDeleteTextures(1, &existing->second.texId);
            glEntries_.erase(existing);
        }

        GLuint texId = 0u;
        glGenTextures(1, &texId);
        if (texId == 0u) continue;

        glBindTexture(GL_TEXTURE_2D, texId);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(
            GL_TEXTURE_2D,
            0,
            GL_RGBA8,
            item.width,
            item.height,
            0,
            GL_RGBA,
            GL_UNSIGNED_BYTE,
            item.rgba.data()
        );
        glBindTexture(GL_TEXTURE_2D, 0);

        GlEntry entry;
        entry.texId = texId;
        entry.width = item.width;
        entry.height = item.height;
        entry.lastUsedTick = ++lruTick_;
        glEntries_[item.cacheKey] = entry;

        __android_log_print(
            ANDROID_LOG_INFO, kImgTag,
            "Uploaded still/freeze GL_TEXTURE_2D (%dx%d tex=%u key=%s)",
            item.width, item.height, texId, item.cacheKey.c_str()
        );
    }

    enforceLruCapOnGlThread(maxCachedTextures_.load(std::memory_order_acquire));
}

void NativeImageTextureCache::enforceLruCapOnGlThread(size_t targetCap) {
    while (glEntries_.size() > targetCap) {
        auto oldest = glEntries_.end();
        uint64_t minTick = UINT64_MAX;
        for (auto it = glEntries_.begin(); it != glEntries_.end(); ++it) {
            if (it->second.lastUsedTick < minTick) {
                minTick = it->second.lastUsedTick;
                oldest = it;
            }
        }
        if (oldest == glEntries_.end()) break;
        if (oldest->second.texId != 0u) {
            glDeleteTextures(1, &oldest->second.texId);
        }
        glEntries_.erase(oldest);
    }
}

void NativeImageTextureCache::trimMemoryOnGlThread(int32_t level) {
    const size_t cap = maxCachedTextures_.load(std::memory_order_acquire);
    const size_t targetKeep = (level >= 2) ? 0u : ((level == 1) ? 2u : std::max<size_t>(2u, cap / 2u));
    enforceLruCapOnGlThread(targetKeep);
    if (level >= 2) {
        std::lock_guard<std::mutex> lock(mutex_);
        readyUploads_.clear();
    }
}

void NativeImageTextureCache::evictUnusedOnGlThread(const std::unordered_set<std::string>& activeKeys) {
    for (auto it = glEntries_.begin(); it != glEntries_.end();) {
        if (activeKeys.find(it->first) == activeKeys.end()) {
            if (it->second.texId != 0u) {
                glDeleteTextures(1, &it->second.texId);
            }
            it = glEntries_.erase(it);
        } else {
            ++it;
        }
    }

    std::lock_guard<std::mutex> lock(mutex_);
    for (auto it = fdSources_.begin(); it != fdSources_.end();) {
        if (activeKeys.find(it->first) == activeKeys.end()) {
            it = fdSources_.erase(it);
        } else {
            ++it;
        }
    }
    for (auto it = failedKeys_.begin(); it != failedKeys_.end();) {
        if (activeKeys.find(*it) == activeKeys.end()) {
            it = failedKeys_.erase(it);
        } else {
            ++it;
        }
    }
}

void NativeImageTextureCache::releaseGl() {
    for (auto& kv : glEntries_) {
        if (kv.second.texId != 0u) {
            glDeleteTextures(1, &kv.second.texId);
        }
    }
    glEntries_.clear();
    glMaxTextureSize_ = 0;
}

void NativeImageTextureCache::shutdown() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        stopRequested_ = true;
        requestQueue_.clear();
        readyUploads_.clear();
        inFlightKeys_.clear();
        failedKeys_.clear();
    }
    cv_.notify_all();

    if (workerThread_.joinable()) {
        workerThread_.join();
    }

    std::lock_guard<std::mutex> lock(mutex_);
    workerStarted_ = false;
    fdSources_.clear();
    sharedFdPool_.clearWeakIndex();
}

void NativeImageTextureCache::workerLoop() {
    while (true) {
        DecodeRequest req;
        int dupFd = -1;
        int64_t fdLength = -1;
        {
            std::unique_lock<std::mutex> lock(mutex_);
            cv_.wait(lock, [this]() {
                return stopRequested_ || !requestQueue_.empty();
            });
            if (stopRequested_) break;
            req = std::move(requestQueue_.front());
            requestQueue_.pop_front();

            auto fdIt = fdSources_.find(req.cacheKey);
            if (fdIt != fdSources_.end() && fdIt->second.sharedFd && fdIt->second.sharedFd->valid()) {
                dupFd = ::dup(fdIt->second.sharedFd->fd());
                fdLength = fdIt->second.length;
            }
        }

        DecodedRgba result = decodeItemOffThread(req);
        if (!result.success && dupFd >= 0) {
            result = DecodedRgba{};
            result.cacheKey = req.cacheKey;
            result.success = decodeViaFfmpeg(req, dupFd, fdLength, result);
        }
        if (dupFd >= 0) {
            ::close(dupFd);
        }

        std::function<void()> cb;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            inFlightKeys_.erase(req.cacheKey);
            if (result.success) {
                readyUploads_.push_back(std::move(result));
                cb = onReadyCallback_;
            } else {
                failedKeys_.insert(req.cacheKey);
            }
        }
        if (cb) {
            cb();
        }
    }
}

NativeImageTextureCache::DecodedRgba NativeImageTextureCache::decodeItemOffThread(const DecodeRequest& req) {
    DecodedRgba out;
    out.cacheKey = req.cacheKey;

    const std::string fsPath = stripFileScheme(req.mediaUri);
    if (endsWithIgnoreCase(fsPath, ".fcolor")) {
        out.success = decodeFcolorFile(fsPath, req.maxDimPx, out);
        return out;
    }

    // Try direct filesystem path if it is not a content:// URI
    if (req.mediaUri.rfind("content://", 0) != 0) {
        int rawFd = ::open(fsPath.c_str(), O_RDONLY);
        if (rawFd >= 0) {
            struct stat st {};
            const int64_t len = (::fstat(rawFd, &st) == 0 && st.st_size > 0)
                ? static_cast<int64_t>(st.st_size) : -1;
            out.success = decodeViaFfmpeg(req, rawFd, len, out);
            ::close(rawFd);
            return out;
        }
    }
    return out;
}

bool NativeImageTextureCache::decodeFcolorFile(const std::string& path, int32_t maxDimPx, DecodedRgba& out) {
    std::ifstream in(path);
    if (!in.is_open()) return false;

    int32_t width = 1080;
    int32_t height = 1920;
    uint8_t r1 = 0, g1 = 0, b1 = 0, a1 = 255;
    uint8_t r2 = 0, g2 = 0, b2 = 0, a2 = 255;
    bool hasSecondary = false;
    bool horizontal = false;

    std::string line;
    while (std::getline(in, line)) {
        if (line.empty()) continue;
        if (!line.empty() && line.back() == '\r') line.pop_back();
        const size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        const std::string key = line.substr(0, eq);
        const std::string val = line.substr(eq + 1);
        if (key == "width") {
            width = std::clamp<int32_t>(std::atoi(val.c_str()), 16, maxDimPx);
        } else if (key == "height") {
            height = std::clamp<int32_t>(std::atoi(val.c_str()), 16, maxDimPx);
        } else if (key == "primary" || key == "color") {
            parseHexArgb(val, r1, g1, b1, a1);
        } else if (key == "secondary") {
            if (parseHexArgb(val, r2, g2, b2, a2)) {
                hasSecondary = true;
            }
        } else if (key == "gradient" && val == "horizontal") {
            horizontal = true;
        }
    }

    int32_t dstW = 0, dstH = 0;
    computeScaledDimensions(width, height, std::min<int32_t>(maxDimPx, 512), dstW, dstH);
    out.width = dstW;
    out.height = dstH;
    out.rgba.resize(static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 4u);

    for (int32_t y = 0; y < dstH; ++y) {
        // GL bottom-up: y=dstH-1 is top (t=0), y=0 is bottom (t=1)
        const float ty = (dstH > 1) ? static_cast<float>(dstH - 1 - y) / static_cast<float>(dstH - 1) : 0.0f;
        for (int32_t x = 0; x < dstW; ++x) {
            const float tx = (dstW > 1) ? static_cast<float>(x) / static_cast<float>(dstW - 1) : 0.0f;
            const float t = hasSecondary ? (horizontal ? tx : ty) : 0.0f;
            const size_t off = (static_cast<size_t>(y) * static_cast<size_t>(dstW) + static_cast<size_t>(x)) * 4u;
            out.rgba[off + 0] = static_cast<uint8_t>(std::clamp(r1 + (r2 - r1) * t, 0.0f, 255.0f));
            out.rgba[off + 1] = static_cast<uint8_t>(std::clamp(g1 + (g2 - g1) * t, 0.0f, 255.0f));
            out.rgba[off + 2] = static_cast<uint8_t>(std::clamp(b1 + (b2 - b1) * t, 0.0f, 255.0f));
            out.rgba[off + 3] = static_cast<uint8_t>(std::clamp(a1 + (a2 - a1) * t, 0.0f, 255.0f));
        }
    }
    return true;
}

bool NativeImageTextureCache::decodeViaFfmpeg(
    const DecodeRequest& req,
    int dupFd,
    int64_t fdLength,
    DecodedRgba& out
) {
    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromFd(dupFd, fdLength, /*fastProbe=*/false)) {
        return false;
    }
    if (!demuxer.selectStream(NativeMediaKind::Video, /*enableBitstreamFilter=*/false)) {
        return false;
    }

    const AVCodecParameters* params = demuxer.activeCodecParameters();
    if (params == nullptr) return false;

    const AVCodec* codec = avcodec_find_decoder(params->codec_id);
    if (codec == nullptr) return false;

    AVCodecContext* ctx = avcodec_alloc_context3(codec);
    if (ctx == nullptr) return false;

    bool ok = false;
    AVFrame* frame = av_frame_alloc();
    AVPacket* pkt = av_packet_alloc();
    SwsContext* sws = nullptr;

    if (frame != nullptr && pkt != nullptr &&
        avcodec_parameters_to_context(ctx, params) >= 0 &&
        avcodec_open2(ctx, codec, nullptr) >= 0) {
        if (req.isFreeze && !req.isStill && req.freezeSourceUs > 0) {
            demuxer.seekToUs(req.freezeSourceUs);
            avcodec_flush_buffers(ctx);
        }

        // Decode until we reach the first frame >= freezeSourceUs (or the first image frame for stills).
        int decodedFrames = 0;
        constexpr int kMaxFreezeProbeFrames = 90;
        bool haveFrame = false;
        AVFrame* bestFrame = av_frame_alloc();
        const AVStream* stream = demuxer.activeStream();
        const AVRational timeBase = (stream != nullptr) ? stream->time_base : AVRational{1, 1000000};
        const int64_t startTimeUs = demuxer.streamInfo().videoStartTimeUs;

        while (decodedFrames < kMaxFreezeProbeFrames) {
            int64_t pktPtsUs = 0;
            bool isKey = false;
            const int readRes = demuxer.readNextPacket(pkt, pktPtsUs, isKey);
            if (readRes <= 0) {
                avcodec_send_packet(ctx, nullptr); // flush
                while (avcodec_receive_frame(ctx, frame) == 0) {
                    av_frame_unref(bestFrame);
                    av_frame_ref(bestFrame, frame);
                    haveFrame = true;
                    if (req.isStill) break;
                }
                break;
            }

            if (avcodec_send_packet(ctx, pkt) >= 0) {
                while (avcodec_receive_frame(ctx, frame) == 0) {
                    ++decodedFrames;
                    av_frame_unref(bestFrame);
                    av_frame_ref(bestFrame, frame);
                    haveFrame = true;

                    const int64_t rawPts = (frame->best_effort_timestamp != AV_NOPTS_VALUE)
                        ? frame->best_effort_timestamp
                        : frame->pts;
                    int64_t ptsUs = pktPtsUs;
                    if (rawPts != AV_NOPTS_VALUE && timeBase.den > 0) {
                        const int64_t scaled = av_rescale_q(rawPts, timeBase, AVRational{1, 1000000});
                        ptsUs = std::max<int64_t>(0, scaled - startTimeUs);
                    }
                    if (req.isStill || !req.isFreeze || ptsUs >= req.freezeSourceUs - 16000) {
                        av_packet_unref(pkt);
                        goto frame_ready;
                    }
                }
            }
            av_packet_unref(pkt);
        }

    frame_ready:
        if (haveFrame && bestFrame != nullptr && bestFrame->width > 0 && bestFrame->height > 0) {
            int32_t scaledW = 0, scaledH = 0;
            computeScaledDimensions(bestFrame->width, bestFrame->height, req.maxDimPx, scaledW, scaledH);

            sws = sws_getContext(
                bestFrame->width, bestFrame->height, static_cast<AVPixelFormat>(bestFrame->format),
                scaledW, scaledH, AV_PIX_FMT_RGBA,
                SWS_BILINEAR, nullptr, nullptr, nullptr
            );
            if (sws != nullptr) {
                std::vector<uint8_t> topDownRgba(
                    static_cast<size_t>(scaledW) * static_cast<size_t>(scaledH) * 4u
                );
                uint8_t* dstData[4] = {topDownRgba.data(), nullptr, nullptr, nullptr};
                int dstLinesize[4] = {scaledW * 4, 0, 0, 0};

                const int scaledRows = sws_scale(
                    sws, bestFrame->data, bestFrame->linesize, 0, bestFrame->height,
                    dstData, dstLinesize
                );
                if (scaledRows > 0) {
                    const int32_t streamRot = demuxer.streamInfo().rotationDegrees;
                    const int32_t effectiveRot = (streamRot != 0) ? streamRot : req.rotationHintDeg;
                    rotateAndFlipToGlBottomUp(
                        topDownRgba.data(),
                        scaledW,
                        scaledH,
                        effectiveRot,
                        out.rgba,
                        out.width,
                        out.height
                    );
                    ok = !out.rgba.empty();
                }
            }
        }
        if (bestFrame != nullptr) av_frame_free(&bestFrame);
    }

    if (sws != nullptr) sws_freeContext(sws);
    if (pkt != nullptr) av_packet_free(&pkt);
    if (frame != nullptr) av_frame_free(&frame);
    avcodec_free_context(&ctx);
    return ok;
}

} // namespace flowcut
