#include "export/NativeOfflineVideoDecoder.h"

#include <GLES2/gl2ext.h>
#include <android/log.h>
#include <media/NdkMediaFormat.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <thread>

#include "codec/NativeDeviceQuirkRegistry.h"
#include "video/NativeColorConversion.h"

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutOfflineVidDec";
constexpr std::array<float, 16> kIdentityMatrix = {
    1.0f, 0.0f, 0.0f, 0.0f,
    0.0f, 1.0f, 0.0f, 0.0f,
    0.0f, 0.0f, 1.0f, 0.0f,
    0.0f, 0.0f, 0.0f, 1.0f
};

} // namespace

NativeOfflineVideoDecoder::~NativeOfflineVideoDecoder() {
    close();
}

bool NativeOfflineVideoDecoder::open(
    int fd,
    int64_t fdLength,
    const std::string& fallbackPath,
    bool forceSoftware,
    bool isMainTrack,
    int32_t exportFps
) {
    close();

    forceSoftware_ = forceSoftware;
    isMainTrack_ = isMainTrack;
    exportFps_ = std::clamp(exportFps, 15, 120);
    fallbackPath_ = fallbackPath;
    fdLength_ = fdLength;

    if (fd >= 0) {
        ownedFd_ = ::dup(fd);
    }

    auto openDemuxer = [&]() -> bool {
        if (ownedFd_ >= 0 && demuxer_.openFromFd(ownedFd_, fdLength_, /*fastProbe=*/false)) {
            return true;
        }
        if (!fallbackPath_.empty()) {
            std::string cleanPath = fallbackPath_;
            if (cleanPath.rfind("file://", 0) == 0) {
                cleanPath = cleanPath.substr(7);
            }
            if (demuxer_.openFromPath(cleanPath, /*fastProbe=*/false)) {
                return true;
            }
        }
        return false;
    };

    if (!openDemuxer() || !demuxer_.streamInfo().hasVideo) {
        close();
        return false;
    }

    const auto& info = demuxer_.streamInfo();
    rotationDegrees_ = ((info.rotationDegrees % 360) + 360) % 360;
    const float fps = (info.avgFps > 1.0f && info.avgFps < 240.0f) ? info.avgFps : 30.0f;
    frameDurationUs_ = static_cast<int64_t>(std::llround(1000000.0 / static_cast<double>(fps)));

    // Consult NativeDeviceQuirkRegistry (single-VPU, HDR/10-bit, Dolby Vision, runtime learned failures)
    const NativeDecodeRouteDecision route = NativeDeviceQuirkRegistry::instance().decideDecodeRoute(
        info.toColorInfo(),
        isMainTrack_,
        /*layerId=*/0
    );
    const bool useSwImmediately = forceSoftware_ ||
        (route != NativeDecodeRouteDecision::UseHardware) ||
        info.bitsPerComponent > 8 ||
        info.isDolbyVision;

    if (!useSwImmediately) {
        if (openHardwareDecoder()) {
            opened_ = true;
            return true;
        }
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "Offline Zero-Copy HW OES decoder failed for %s (%dx%d); falling back to FFmpeg SW",
            info.videoMimeType.c_str(), info.width, info.height
        );
    }

    if (openSoftwareDecoder()) {
        opened_ = true;
        return true;
    }

    close();
    return false;
}

bool NativeOfflineVideoDecoder::openHardwareDecoder() {
    closeHardwareDecoder();
    if (!demuxer_.selectStream(NativeMediaKind::Video, /*enableBitstreamFilter=*/true)) {
        return false;
    }

    const auto& info = demuxer_.streamInfo();
    if (info.videoMimeType.empty()) return false;

    // 1. Allocate GL_TEXTURE_EXTERNAL_OES + SurfaceTexture + ANativeWindow on the export EGL context
    if (oesTexId_ == 0u) {
        glGenTextures(1, &oesTexId_);
        if (oesTexId_ == 0u) return false;
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexId_);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    }

    if (!createExportSurfaceTexture(oesTexId_, exportSurface_) || !exportSurface_.isValid()) {
        releaseOesSurfaceGl();
        return false;
    }

    // 2. Create and validate hardware AMediaCodec decoder
    AMediaCodec* codec = AMediaCodec_createDecoderByType(info.videoMimeType.c_str());
    if (codec == nullptr) {
        releaseOesSurfaceGl();
        return false;
    }

    char* rawName = nullptr;
    std::string codecName;
    if (AMediaCodec_getName(codec, &rawName) == AMEDIA_OK && rawName != nullptr) {
        codecName = rawName;
        AMediaCodec_releaseName(codec, rawName);
    }
    if (!NativeDeviceQuirkRegistry::isHardwareCodecAllowed(codecName)) {
        AMediaCodec_delete(codec);
        releaseOesSurfaceGl();
        return false;
    }

    AMediaFormat* fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, info.videoMimeType.c_str());
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, info.width);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, info.height);
    if (rotationDegrees_ != 0) {
        // Matches NativeVideoTrackDecoder: SurfaceTexture folds container rotation into stMatrix
        AMediaFormat_setInt32(fmt, "rotation-degrees", rotationDegrees_);
    }
    if (!demuxer_.activeCsd().empty()) {
        AMediaFormat_setBuffer(fmt, "csd-0", demuxer_.activeCsd().data(), demuxer_.activeCsd().size());
    }

    const media_status_t cfgStatus = AMediaCodec_configure(
        codec,
        fmt,
        exportSurface_.nativeWindow,
        nullptr,
        0
    );
    AMediaFormat_delete(fmt);
    if (cfgStatus != AMEDIA_OK) {
        NativeDeviceQuirkRegistry::instance().recordHwCodecFailure(
            info.videoMimeType, info.width, info.height, /*layerId=*/0, true, isMainTrack_
        );
        AMediaCodec_delete(codec);
        releaseOesSurfaceGl();
        return false;
    }

    if (AMediaCodec_start(codec) != AMEDIA_OK) {
        NativeDeviceQuirkRegistry::instance().recordHwCodecFailure(
            info.videoMimeType, info.width, info.height, /*layerId=*/0, true, isMainTrack_
        );
        AMediaCodec_delete(codec);
        releaseOesSurfaceGl();
        return false;
    }

    hwPacket_ = av_packet_alloc();
    if (hwPacket_ == nullptr) {
        AMediaCodec_stop(codec);
        AMediaCodec_delete(codec);
        releaseOesSurfaceGl();
        return false;
    }

    hwCodec_ = codec;
    hwWidth_ = info.width;
    hwHeight_ = info.height;
    const bool swapped = (rotationDegrees_ == 90 || rotationDegrees_ == 270);
    uploadedWidth_ = swapped ? info.height : info.width;
    uploadedHeight_ = swapped ? info.width : info.height;
    oesStMatrix_ = kIdentityMatrix;
    usingHardware_ = true;
    hasUploadedFrame_ = false;
    inputEos_ = false;
    outputEos_ = false;
    lastDecodedPtsUs_ = -1;
    lastRequestedTargetUs_ = -1;

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Opened Zero-Copy HW OES offline decoder '%s' (%s %dx%d rot=%d main=%d)",
        codecName.c_str(), info.videoMimeType.c_str(),
        info.width, info.height, rotationDegrees_, isMainTrack_ ? 1 : 0
    );
    return true;
}

bool NativeOfflineVideoDecoder::openSoftwareDecoder() {
    closeHardwareDecoder();
    releaseOesSurfaceGl();
    closeSoftwareDecoder();
    swFallbackAttempted_ = true;

    if (!demuxer_.selectStream(NativeMediaKind::Video, /*enableBitstreamFilter=*/false)) {
        return false;
    }

    const AVCodecParameters* par = demuxer_.activeCodecParameters();
    if (par == nullptr) return false;

    const AVCodec* decoder = avcodec_find_decoder(par->codec_id);
    if (decoder == nullptr) return false;

    swCodecCtx_ = avcodec_alloc_context3(decoder);
    if (swCodecCtx_ == nullptr) return false;

    if (avcodec_parameters_to_context(swCodecCtx_, par) < 0) {
        closeSoftwareDecoder();
        return false;
    }
    const int32_t hwCores = static_cast<int32_t>(std::thread::hardware_concurrency());
    const int32_t mainThreads = std::min<int32_t>(4, std::max<int32_t>(2, hwCores));
    swCodecCtx_->thread_count = isMainTrack_ ? mainThreads : 2;
    swCodecCtx_->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;

    if (avcodec_open2(swCodecCtx_, decoder, nullptr) < 0) {
        closeSoftwareDecoder();
        return false;
    }

    swFrame_ = av_frame_alloc();
    swPacket_ = av_packet_alloc();
    if (swFrame_ == nullptr || swPacket_ == nullptr) {
        closeSoftwareDecoder();
        return false;
    }

    usingHardware_ = false;
    hasUploadedFrame_ = false;
    inputEos_ = false;
    outputEos_ = false;
    lastDecodedPtsUs_ = -1;
    lastRequestedTargetUs_ = -1;
    return true;
}

int64_t NativeOfflineVideoDecoder::prerollToleranceUs() const noexcept {
    const int64_t safeSrc = (frameDurationUs_ > 0) ? frameDurationUs_ : 33333LL;
    const int64_t safeExport = 1000000LL / static_cast<int64_t>(std::clamp(exportFps_, 15, 120));
    const int64_t halfStep = std::min(safeSrc, safeExport) / 2LL;
    return std::clamp<int64_t>(halfStep, 4000LL, 16000LL);
}

bool NativeOfflineVideoDecoder::shouldReuseCurrentFrame(int64_t targetSourceUs) const noexcept {
    if (!hasUploadedFrame_ || lastDecodedPtsUs_ < 0) return false;
    if (targetSourceUs == lastRequestedTargetUs_) return true;

    const int64_t safeSrc = (frameDurationUs_ > 0) ? frameDurationUs_ : 33333LL;
    const int64_t tol = prerollToleranceUs();

    if (outputEos_ && targetSourceUs >= lastDecodedPtsUs_ - tol) return true;
    if (std::abs(targetSourceUs - lastDecodedPtsUs_) <= tol) return true;

    const int64_t nextFrameDueUs = lastDecodedPtsUs_ + safeSrc - tol;
    if (targetSourceUs > lastDecodedPtsUs_ && targetSourceUs < nextFrameDueUs) return true;

    if (lastRequestedTargetUs_ >= 0 && targetSourceUs >= lastRequestedTargetUs_ &&
        lastDecodedPtsUs_ > targetSourceUs) {
        const int64_t aheadUs = lastDecodedPtsUs_ - targetSourceUs;
        const int64_t maxHold = std::max<int64_t>(safeSrc, 1000000LL / exportFps_);
        if (aheadUs <= maxHold) return true;
    }
    return false;
}

bool NativeOfflineVideoDecoder::shouldSeekBeforeStep(int64_t targetSourceUs) const noexcept {
    if (lastDecodedPtsUs_ < 0) return true;
    const int64_t tol = prerollToleranceUs();
    if (targetSourceUs < lastDecodedPtsUs_ - tol) return true;
    if (outputEos_ && targetSourceUs < lastDecodedPtsUs_ - tol) return true;
    if (targetSourceUs > lastDecodedPtsUs_ + 1500000LL) return true;
    return false;
}

bool NativeOfflineVideoDecoder::seekToSourceUs(int64_t targetSourceUs) {
    const int64_t safeUs = std::max<int64_t>(0, targetSourceUs);
    if (!demuxer_.seekToUs(safeUs)) {
        return false;
    }
    if (usingHardware_ && hwCodec_ != nullptr) {
        AMediaCodec_flush(hwCodec_);
    } else if (swCodecCtx_ != nullptr) {
        avcodec_flush_buffers(swCodecCtx_);
    }
    inputEos_ = false;
    outputEos_ = false;
    lastDecodedPtsUs_ = -1;
    return true;
}

bool NativeOfflineVideoDecoder::decodeFrameAtSourceUs(int64_t targetSourceUs) {
    if (!opened_) return false;
    const int64_t safeTargetUs = std::max<int64_t>(0, targetSourceUs);

    if (shouldReuseCurrentFrame(safeTargetUs)) {
        lastRequestedTargetUs_ = safeTargetUs;
        return true;
    }

    if (shouldSeekBeforeStep(safeTargetUs)) {
        seekToSourceUs(safeTargetUs);
    }

    bool ok = false;
    if (usingHardware_) {
        ok = stepHardwareToUs(safeTargetUs);
        if (!ok && !swFallbackAttempted_) {
            const auto& info = demuxer_.streamInfo();
            NativeDeviceQuirkRegistry::instance().recordHwCodecFailure(
                info.videoMimeType, hwWidth_, hwHeight_, /*layerId=*/0, false, isMainTrack_
            );
            __android_log_print(
                ANDROID_LOG_WARN, kLogTag,
                "Offline Zero-Copy HW OES decode fault at %lldus; switching seamlessly to FFmpeg SW",
                static_cast<long long>(safeTargetUs)
            );
            if (openSoftwareDecoder()) {
                seekToSourceUs(safeTargetUs);
                ok = stepSoftwareToUs(safeTargetUs);
            }
        }
    } else {
        ok = stepSoftwareToUs(safeTargetUs);
    }

    lastRequestedTargetUs_ = safeTargetUs;
    return ok || hasUploadedFrame_;
}

bool NativeOfflineVideoDecoder::stepHardwareToUs(int64_t targetSourceUs) {
    if (hwCodec_ == nullptr || hwPacket_ == nullptr || !exportSurface_.isValid()) return false;

    const int64_t tol = prerollToleranceUs();
    int maxIterations = 2000;
    int consecutiveIdlePolls = 0;

    while (maxIterations-- > 0 && !outputEos_) {
        bool didWork = false;

        // 1. Batch-feed available input slots without blocking so B-frame/DPB pipelines never starve
        for (int feedIter = 0; feedIter < 8 && !inputEos_; ++feedIter) {
            const ssize_t inIdx = AMediaCodec_dequeueInputBuffer(hwCodec_, 0);
            if (inIdx < 0) {
                break;
            }
            didWork = true;
            size_t inCap = 0;
            uint8_t* inBuf = AMediaCodec_getInputBuffer(hwCodec_, static_cast<size_t>(inIdx), &inCap);
            int64_t pktPtsUs = 0;
            bool isKey = false;
            const int readRes = demuxer_.readNextPacket(hwPacket_, pktPtsUs, isKey);
            if (readRes == 1) {
                if (inBuf == nullptr || hwPacket_->size < 0 || static_cast<size_t>(hwPacket_->size) > inCap) {
                    av_packet_unref(hwPacket_);
                    AMediaCodec_queueInputBuffer(hwCodec_, static_cast<size_t>(inIdx), 0, 0, 0, 0);
                    return false;
                }
                std::memcpy(inBuf, hwPacket_->data, static_cast<size_t>(hwPacket_->size));
                AMediaCodec_queueInputBuffer(
                    hwCodec_, static_cast<size_t>(inIdx), 0,
                    static_cast<size_t>(hwPacket_->size),
                    static_cast<uint64_t>(std::max<int64_t>(0, pktPtsUs)),
                    0
                );
                av_packet_unref(hwPacket_);
            } else {
                av_packet_unref(hwPacket_);
                AMediaCodec_queueInputBuffer(
                    hwCodec_, static_cast<size_t>(inIdx), 0, 0, 0,
                    AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM
                );
                inputEos_ = true;
                break;
            }
        }

        // 2. Drain decoded surface buffer (non-blocking first; 500us short backoff only when idle)
        AMediaCodecBufferInfo info{};
        const int64_t outTimeoutUs = didWork ? 0LL : 500LL;
        const ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(hwCodec_, &info, outTimeoutUs);
        if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat* fmt = AMediaCodec_getOutputFormat(hwCodec_);
            if (fmt != nullptr) {
                int32_t v = 0;
                if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, &v) && v > 0) hwWidth_ = v;
                if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &v) && v > 0) hwHeight_ = v;
                int32_t cl = 0, ct = 0, cr = 0, cb = 0;
                if (AMediaFormat_getInt32(fmt, "crop-left", &cl) &&
                    AMediaFormat_getInt32(fmt, "crop-top", &ct) &&
                    AMediaFormat_getInt32(fmt, "crop-right", &cr) &&
                    AMediaFormat_getInt32(fmt, "crop-bottom", &cb) &&
                    cr >= cl && cb >= ct) {
                    hwWidth_ = cr - cl + 1;
                    hwHeight_ = cb - ct + 1;
                }
                const bool swapped = (rotationDegrees_ == 90 || rotationDegrees_ == 270);
                uploadedWidth_ = swapped ? hwHeight_ : hwWidth_;
                uploadedHeight_ = swapped ? hwWidth_ : hwHeight_;
                AMediaFormat_delete(fmt);
            }
            consecutiveIdlePolls = 0;
            continue;
        }
        if (outIdx == AMEDIACODEC_INFO_TRY_AGAIN_LATER || outIdx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            if (!didWork) {
                ++consecutiveIdlePolls;
                if (consecutiveIdlePolls > 1000) {
                    return false;
                }
            } else {
                consecutiveIdlePolls = 0;
            }
            continue;
        }
        if (outIdx < 0) {
            return false;
        }

        consecutiveIdlePolls = 0;
        const bool isEos = (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0;
        const int64_t ptsUs = info.presentationTimeUs;
        const bool reachedTarget = (ptsUs >= targetSourceUs - tol) || isEos;
        const bool shouldRender = reachedTarget && (info.size > 0);

        if (shouldRender) {
            // Zero-Copy: release straight to ASurfaceTexture -> GPU OES sampler (no CPU copy!)
            resetExportSurfaceLatch(exportSurface_);
            const media_status_t relStatus = AMediaCodec_releaseOutputBuffer(
                hwCodec_, static_cast<size_t>(outIdx), /*render=*/true
            );
            if (relStatus != AMEDIA_OK) {
                return false;
            }

            if (!awaitExportSurfaceFrame(exportSurface_, /*timeoutMs=*/1500)) {
                __android_log_print(
                    ANDROID_LOG_WARN, kLogTag,
                    "Timed out awaiting OES frame latch at pts=%lldus",
                    static_cast<long long>(ptsUs)
                );
                return false;
            }

            if (ASurfaceTexture_updateTexImage(exportSurface_.surfaceTexture) != 0) {
                return false;
            }
            ASurfaceTexture_getTransformMatrix(exportSurface_.surfaceTexture, oesStMatrix_.data());
            lastDecodedPtsUs_ = ptsUs;
            hasUploadedFrame_ = true;

            if (isEos) {
                outputEos_ = true;
            }
            return true;
        }

        // Discard preroll frames or empty EOS buffers without touching the surface
        AMediaCodec_releaseOutputBuffer(hwCodec_, static_cast<size_t>(outIdx), /*render=*/false);
        if (isEos) {
            outputEos_ = true;
            return hasUploadedFrame_;
        }
    }

    return hasUploadedFrame_;
}

bool NativeOfflineVideoDecoder::stepSoftwareToUs(int64_t targetSourceUs) {
    if (swCodecCtx_ == nullptr || swFrame_ == nullptr || swPacket_ == nullptr) return false;

    const int64_t tol = prerollToleranceUs();
    const AVStream* stream = demuxer_.activeStream();
    const AVRational tb = (stream != nullptr) ? stream->time_base : AVRational{1, 1000000};
    const int64_t startOffsetUs = demuxer_.streamInfo().videoStartTimeUs;

    int maxIterations = 800;
    while (maxIterations-- > 0 && !outputEos_) {
        const int rxErr = avcodec_receive_frame(swCodecCtx_, swFrame_);
        if (rxErr == 0) {
            int64_t rawPts = (swFrame_->best_effort_timestamp != AV_NOPTS_VALUE)
                ? swFrame_->best_effort_timestamp
                : swFrame_->pts;
            int64_t ptsUs = (rawPts != AV_NOPTS_VALUE)
                ? std::max<int64_t>(0, av_rescale_q(rawPts, tb, AVRational{1, 1000000}) - startOffsetUs)
                : std::max<int64_t>(0, lastDecodedPtsUs_ + frameDurationUs_);

            const bool reached = (ptsUs >= targetSourceUs - tol) || inputEos_;
            if (reached && swFrame_->width > 0 && swFrame_->height > 0) {
                const auto srcFmt = static_cast<AVPixelFormat>(swFrame_->format);
                const AVColorSpace frameCs = (swFrame_->colorspace != AVCOL_SPC_UNSPECIFIED)
                    ? swFrame_->colorspace
                    : static_cast<AVColorSpace>(demuxer_.streamInfo().colorSpace);
                const AVColorRange frameRange = swFrame_->color_range;
                const AVColorTransferCharacteristic frameTrc = (swFrame_->color_trc != AVCOL_TRC_UNSPECIFIED)
                    ? swFrame_->color_trc
                    : static_cast<AVColorTransferCharacteristic>(demuxer_.streamInfo().colorTransfer);

                if (ensureSwsContext(swFrame_->width, swFrame_->height, srcFmt, frameCs, frameRange, frameTrc)) {
                    const int32_t rgbaStride = swFrame_->width * 4;
                    rgbaTopDown_.resize(static_cast<size_t>(rgbaStride) * swFrame_->height);
                    uint8_t* dstData[4] = {rgbaTopDown_.data(), nullptr, nullptr, nullptr};
                    int dstLinesize[4] = {rgbaStride, 0, 0, 0};

                    sws_scale(
                        swsCtx_,
                        swFrame_->data,
                        swFrame_->linesize,
                        0,
                        swFrame_->height,
                        dstData,
                        dstLinesize
                    );
                    color_conv::applyHdrToneMapInPlace(
                        rgbaTopDown_.data(),
                        rgbaStride,
                        swFrame_->width,
                        swFrame_->height,
                        frameTrc
                    );
                    uploadRgbaToGl(rgbaTopDown_.data(), rgbaStride, swFrame_->width, swFrame_->height, rotationDegrees_);
                    lastDecodedPtsUs_ = ptsUs;
                }
                av_frame_unref(swFrame_);
                return hasUploadedFrame_;
            }
            av_frame_unref(swFrame_);
            continue;
        }

        if (rxErr == AVERROR_EOF) {
            outputEos_ = true;
            return hasUploadedFrame_;
        }
        if (rxErr != AVERROR(EAGAIN)) {
            return hasUploadedFrame_;
        }

        if (inputEos_) {
            outputEos_ = true;
            return hasUploadedFrame_;
        }

        int64_t pktPtsUs = 0;
        bool isKey = false;
        const int readRes = demuxer_.readNextPacket(swPacket_, pktPtsUs, isKey);
        if (readRes == 1) {
            avcodec_send_packet(swCodecCtx_, swPacket_);
            av_packet_unref(swPacket_);
        } else {
            av_packet_unref(swPacket_);
            avcodec_send_packet(swCodecCtx_, nullptr);
            inputEos_ = true;
        }
    }

    return hasUploadedFrame_;
}

bool NativeOfflineVideoDecoder::ensureSwsContext(
    int32_t srcW,
    int32_t srcH,
    AVPixelFormat srcFmt,
    AVColorSpace colorSpace,
    AVColorRange colorRange,
    AVColorTransferCharacteristic colorTrc
) {
    if (srcW <= 0 || srcH <= 0 || srcFmt == AV_PIX_FMT_NONE) return false;
    if (swsCtx_ != nullptr && swsSrcW_ == srcW && swsSrcH_ == srcH && swsSrcFmt_ == srcFmt) {
        return true;
    }
    if (swsCtx_ != nullptr) {
        sws_freeContext(swsCtx_);
        swsCtx_ = nullptr;
    }
    swsCtx_ = color_conv::createRgbaSwsContext(
        srcW, srcH, srcFmt,
        srcW, srcH,
        colorSpace, colorRange, colorTrc
    );
    if (swsCtx_ == nullptr) return false;
    swsSrcW_ = srcW;
    swsSrcH_ = srcH;
    swsSrcFmt_ = srcFmt;
    return true;
}

bool NativeOfflineVideoDecoder::uploadRgbaToGl(
    const uint8_t* rgbaTopDown,
    int32_t srcStrideBytes,
    int32_t rawW,
    int32_t rawH,
    int32_t rotationDeg
) {
    if (rgbaTopDown == nullptr || rawW <= 0 || rawH <= 0) return false;

    const int32_t rot = ((rotationDeg % 360) + 360) % 360;
    const int32_t dstW = (rot == 90 || rot == 270) ? rawH : rawW;
    const int32_t dstH = (rot == 90 || rot == 270) ? rawW : rawH;
    const size_t dstRowBytes = static_cast<size_t>(dstW) * 4u;
    rgbaBottomUp_.resize(dstRowBytes * static_cast<size_t>(dstH));

    // Convert top-down RGBA + container rotation into upright bottom-up OpenGL RGBA8 texture rows.
    if (rot == 0) {
        for (int32_t y = 0; y < rawH; ++y) {
            const uint8_t* srcRow = rgbaTopDown + static_cast<size_t>(y) * static_cast<size_t>(srcStrideBytes);
            uint8_t* dstRow = rgbaBottomUp_.data() + static_cast<size_t>(rawH - 1 - y) * dstRowBytes;
            std::memcpy(dstRow, srcRow, dstRowBytes);
        }
    } else {
        for (int32_t sy = 0; sy < rawH; ++sy) {
            const uint8_t* srcRow = rgbaTopDown + static_cast<size_t>(sy) * static_cast<size_t>(srcStrideBytes);
            for (int32_t sx = 0; sx < rawW; ++sx) {
                int32_t dx = sx;
                int32_t dy = sy;
                if (rot == 90) {
                    dx = rawH - 1 - sy;
                    dy = sx;
                } else if (rot == 180) {
                    dx = rawW - 1 - sx;
                    dy = rawH - 1 - sy;
                } else if (rot == 270) {
                    dx = sy;
                    dy = rawW - 1 - sx;
                }
                const int32_t glY = dstH - 1 - dy;
                const uint8_t* sp = srcRow + static_cast<size_t>(sx) * 4u;
                uint8_t* dp = rgbaBottomUp_.data() + static_cast<size_t>(glY) * dstRowBytes + static_cast<size_t>(dx) * 4u;
                dp[0] = sp[0];
                dp[1] = sp[1];
                dp[2] = sp[2];
                dp[3] = sp[3];
            }
        }
    }

    if (glTexId_ == 0u) {
        glGenTextures(1, &glTexId_);
        glBindTexture(GL_TEXTURE_2D, glTexId_);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    } else {
        glBindTexture(GL_TEXTURE_2D, glTexId_);
    }

    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    if (uploadedWidth_ != dstW || uploadedHeight_ != dstH) {
        glTexImage2D(
            GL_TEXTURE_2D, 0, GL_RGBA8, dstW, dstH, 0,
            GL_RGBA, GL_UNSIGNED_BYTE, rgbaBottomUp_.data()
        );
        uploadedWidth_ = dstW;
        uploadedHeight_ = dstH;
    } else {
        glTexSubImage2D(
            GL_TEXTURE_2D, 0, 0, 0, dstW, dstH,
            GL_RGBA, GL_UNSIGNED_BYTE, rgbaBottomUp_.data()
        );
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    hasUploadedFrame_ = true;
    return true;
}

void NativeOfflineVideoDecoder::releaseOesSurfaceGl() {
    destroyExportSurfaceTexture(exportSurface_);
    if (oesTexId_ != 0u) {
        glDeleteTextures(1, &oesTexId_);
        oesTexId_ = 0u;
    }
    oesStMatrix_ = kIdentityMatrix;
}

void NativeOfflineVideoDecoder::releaseGl() {
    // Always stop/delete hwCodec_ before releasing the ANativeWindow/SurfaceTexture it writes to.
    closeHardwareDecoder();
    releaseOesSurfaceGl();
    if (glTexId_ != 0u) {
        glDeleteTextures(1, &glTexId_);
        glTexId_ = 0u;
    }
    uploadedWidth_ = 0;
    uploadedHeight_ = 0;
    hasUploadedFrame_ = false;
}

void NativeOfflineVideoDecoder::closeHardwareDecoder() {
    if (hwCodec_ != nullptr) {
        AMediaCodec_stop(hwCodec_);
        AMediaCodec_delete(hwCodec_);
        hwCodec_ = nullptr;
    }
    if (hwPacket_ != nullptr) {
        av_packet_free(&hwPacket_);
    }
    usingHardware_ = false;
}

void NativeOfflineVideoDecoder::closeSoftwareDecoder() {
    if (swPacket_ != nullptr) {
        av_packet_free(&swPacket_);
    }
    if (swFrame_ != nullptr) {
        av_frame_free(&swFrame_);
    }
    if (swCodecCtx_ != nullptr) {
        avcodec_free_context(&swCodecCtx_);
    }
}

void NativeOfflineVideoDecoder::close() {
    closeHardwareDecoder();
    destroyExportSurfaceTexture(exportSurface_);
    closeSoftwareDecoder();
    demuxer_.close();
    if (swsCtx_ != nullptr) {
        sws_freeContext(swsCtx_);
        swsCtx_ = nullptr;
    }
    if (ownedFd_ >= 0) {
        ::close(ownedFd_);
        ownedFd_ = -1;
    }
    rgbaTopDown_.clear();
    rgbaBottomUp_.clear();
    swsSrcW_ = 0;
    swsSrcH_ = 0;
    swsSrcFmt_ = AV_PIX_FMT_NONE;
    opened_ = false;
    inputEos_ = false;
    outputEos_ = false;
    swFallbackAttempted_ = false;
    lastDecodedPtsUs_ = -1;
    lastRequestedTargetUs_ = -1;
}

} // namespace flowcut
