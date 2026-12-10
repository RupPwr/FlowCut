#include "export/NativeHardwareVideoEncoder.h"

#include <android/log.h>
#include <media/NdkMediaFormat.h>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <vector>

#include "codec/NativeDeviceQuirkRegistry.h"

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutNativeVidEnc";
constexpr int32_t kColorFormatSurface = 0x7F000789; // MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
constexpr int32_t kBitrateModeVbr = 1;            // BITRATE_MODE_VBR
constexpr int32_t kBitrateModeCbr = 2;            // BITRATE_MODE_CBR
constexpr int32_t kColorStandardBt709 = 1;
constexpr int32_t kColorTransferSdrVideo = 3;
constexpr int32_t kColorRangeLimited = 2;

std::string toLowerCopy(const std::string& s) {
    std::string out = s;
    std::transform(out.begin(), out.end(), out.begin(), [](unsigned char c) {
        return static_cast<char>(std::tolower(c));
    });
    return out;
}

} // namespace

NativeHardwareVideoEncoder::~NativeHardwareVideoEncoder() {
    close();
}

bool NativeHardwareVideoEncoder::isSoftwareEncoderName(const std::string& name) noexcept {
    const std::string lower = toLowerCopy(name);
    return lower.rfind("c2.android.", 0) == 0 ||
           lower.rfind("omx.google.", 0) == 0 ||
           lower.find(".sw.") != std::string::npos ||
           lower.find("software") != std::string::npos;
}

bool NativeHardwareVideoEncoder::open(const NativeExportConfig& config, std::string& outError) {
    close();
    outError.clear();

    if (config.width < 16 || config.height < 16 || config.fps <= 0) {
        outError = "Invalid video encoder dimensions or FPS";
        return false;
    }

    const bool isHevc = (config.videoCodec == NativeExportVideoCodec::HEVC);
    const char* mime = isHevc ? "video/hevc" : "video/avc";

    // Build ordered candidate list obeying forceSoftwareEncode / preferredEncoderName / non-secure rules
    std::vector<std::string> candidates;
    if (!config.preferredEncoderName.empty() &&
        !NativeDeviceQuirkRegistry::isSecureCodecName(config.preferredEncoderName)) {
        const bool prefIsSw = isSoftwareEncoderName(config.preferredEncoderName);
        if (!config.forceSoftwareEncode || prefIsSw) {
            candidates.push_back(config.preferredEncoderName);
        }
    }

    if (!config.forceSoftwareEncode) {
        // Empty name triggers AMediaCodec_createEncoderByType(mime) (platform preferred HW encoder)
        candidates.emplace_back("");
    }

    // Canonical software fallback encoders (always available on Android 10-16)
    if (isHevc) {
        candidates.emplace_back("c2.android.hevc.encoder");
        candidates.emplace_back("OMX.google.hevc.encoder");
    } else {
        candidates.emplace_back("c2.android.avc.encoder");
        candidates.emplace_back("OMX.google.h264.encoder");
    }

    std::string lastErr;
    for (const auto& name : candidates) {
        if (tryCreateAndConfigure(name, mime, config, lastErr)) {
            return true;
        }
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "Encoder candidate '%s' (%s) failed: %s",
            name.empty() ? "<default>" : name.c_str(),
            mime,
            lastErr.c_str()
        );
    }

    outError = lastErr.empty() ? "No suitable video encoder could be configured" : lastErr;
    return false;
}

bool NativeHardwareVideoEncoder::tryCreateAndConfigure(
    const std::string& explicitName,
    const char* mime,
    const NativeExportConfig& config,
    std::string& outError
) {
    AMediaCodec* codec = explicitName.empty()
        ? AMediaCodec_createEncoderByType(mime)
        : AMediaCodec_createCodecByName(explicitName.c_str());
    if (codec == nullptr) {
        outError = "AMediaCodec create failed for " + (explicitName.empty() ? std::string(mime) : explicitName);
        return false;
    }

    std::string resolvedName = explicitName;
    char* rawName = nullptr;
    if (AMediaCodec_getName(codec, &rawName) == AMEDIA_OK && rawName != nullptr) {
        resolvedName = rawName;
        AMediaCodec_releaseName(codec, rawName);
    }

    if (NativeDeviceQuirkRegistry::isSecureCodecName(resolvedName)) {
        AMediaCodec_delete(codec);
        outError = "Rejected secure encoder: " + resolvedName;
        return false;
    }

    const bool isHw = !isSoftwareEncoderName(resolvedName);
    if (!configureFormatLadder(codec, explicitName, mime, config, isHw)) {
        if (codec != nullptr) {
            AMediaCodec_delete(codec);
        }
        outError = "AMediaCodec_configure failed for " + resolvedName;
        return false;
    }

    ANativeWindow* surface = nullptr;
    const media_status_t surfStatus = AMediaCodec_createInputSurface(codec, &surface);
    if (surfStatus != AMEDIA_OK || surface == nullptr) {
        AMediaCodec_delete(codec);
        outError = "AMediaCodec_createInputSurface failed (" + std::to_string(static_cast<int>(surfStatus)) + ")";
        return false;
    }

    const media_status_t startStatus = AMediaCodec_start(codec);
    if (startStatus != AMEDIA_OK) {
        ANativeWindow_release(surface);
        AMediaCodec_delete(codec);
        outError = "AMediaCodec_start failed (" + std::to_string(static_cast<int>(startStatus)) + ")";
        return false;
    }

    codec_ = codec;
    inputSurface_ = surface;
    activeCodecName_ = resolvedName;
    activeCodecIsHardware_ = isHw;
    started_ = true;
    eosSignaled_ = false;
    outputEos_ = false;
    lastOutputPtsUs_ = -1;

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Started NDK video encoder '%s' (hw=%d, %dx%d @ %dfps, %d bps, rot=%d)",
        activeCodecName_.c_str(),
        activeCodecIsHardware_ ? 1 : 0,
        config.width,
        config.height,
        config.fps,
        config.videoBitrateBps,
        config.encodeRotationDegrees
    );
    return true;
}

bool NativeHardwareVideoEncoder::configureFormatLadder(
    AMediaCodec*& codec,
    const std::string& explicitName,
    const char* mime,
    const NativeExportConfig& config,
    bool isHardware
) {
    const int32_t safeBitrate = std::max<int32_t>(500000, config.videoBitrateBps);
    const int32_t iFrameInterval = config.lowMemoryMode ? 2 : 1;

    // 3 progressive tiers: 0=full (profile/level/color/bitrateMode), 1=compatible (no profile/level), 2=minimal
    for (int tier = 0; tier < 3; ++tier) {
        if (codec == nullptr) {
            codec = explicitName.empty()
                ? AMediaCodec_createEncoderByType(mime)
                : AMediaCodec_createCodecByName(explicitName.c_str());
            if (codec == nullptr) {
                return false;
            }
        }

        AMediaFormat* fmt = AMediaFormat_new();
        if (fmt == nullptr) return false;

        AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, mime);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, config.width);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, config.height);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, kColorFormatSurface);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_BIT_RATE, safeBitrate);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, config.fps);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, iFrameInterval);

        if (tier <= 1) {
            AMediaFormat_setInt32(fmt, "bitrate-mode", config.supportsVbr ? kBitrateModeVbr : kBitrateModeCbr);
            AMediaFormat_setInt32(fmt, "max-bframes", 0);
            AMediaFormat_setInt32(fmt, "color-standard", kColorStandardBt709);
            AMediaFormat_setInt32(fmt, "color-transfer", kColorTransferSdrVideo);
            AMediaFormat_setInt32(fmt, "color-range", kColorRangeLimited);
        }

        if (tier == 0 && isHardware && config.profile > 0) {
            AMediaFormat_setInt32(fmt, "profile", config.profile);
            if (config.level > 0) {
                AMediaFormat_setInt32(fmt, "level", config.level);
            }
        }

        const media_status_t st = AMediaCodec_configure(
            codec, fmt, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE
        );
        AMediaFormat_delete(fmt);
        if (st == AMEDIA_OK) {
            __android_log_print(
                ANDROID_LOG_INFO, kLogTag,
                "Configured encoder '%s' on format ladder tier=%d",
                explicitName.empty() ? mime : explicitName.c_str(), tier
            );
            return true;
        }
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "Encoder '%s' tier=%d configure failed (status=%d)",
            explicitName.empty() ? mime : explicitName.c_str(), tier, static_cast<int>(st)
        );
        // Never call AMediaCodec_stop() on an unstarted/failed-configure codec;
        // delete and allocate a fresh instance for the next tier.
        AMediaCodec_delete(codec);
        codec = nullptr;
    }

    return false;
}

bool NativeHardwareVideoEncoder::signalEndOfInputStream(std::string& outError) {
    if (codec_ == nullptr || !started_) return true;
    if (eosSignaled_) return true;
    eosSignaled_ = true;
    const media_status_t st = AMediaCodec_signalEndOfInputStream(codec_);
    if (st != AMEDIA_OK) {
        outError = "AMediaCodec_signalEndOfInputStream failed (" + std::to_string(static_cast<int>(st)) + ")";
        return false;
    }
    return true;
}

bool NativeHardwareVideoEncoder::drainOutput(
    NativeFfmpegMp4Muxer& muxer,
    bool waitForEos,
    std::string& outError
) {
    if (codec_ == nullptr || !started_ || outputEos_) return true;

    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(waitForEos ? 10 : 2);
    int consecutiveTryAgain = 0;

    while (!outputEos_) {
        AMediaCodecBufferInfo info{};
        const int64_t timeoutUs = waitForEos ? 10000LL : 0LL;
        const ssize_t idx = AMediaCodec_dequeueOutputBuffer(codec_, &info, timeoutUs);

        if (idx == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
            if (!waitForEos) {
                return true;
            }
            ++consecutiveTryAgain;
            if (std::chrono::steady_clock::now() >= deadline || consecutiveTryAgain > 800) {
                __android_log_print(
                    ANDROID_LOG_WARN, kLogTag,
                    "Timed out waiting for encoder EOS after %d polls; finishing with %lld video pkts",
                    consecutiveTryAgain,
                    static_cast<long long>(muxer.videoPacketsWritten())
                );
                outputEos_ = true;
                return muxer.videoPacketsWritten() > 0;
            }
            continue;
        }

        consecutiveTryAgain = 0;

        if (idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat* outFmt = AMediaCodec_getOutputFormat(codec_);
            if (outFmt != nullptr) {
                void* csd0 = nullptr;
                size_t csd0Size = 0;
                void* csd1 = nullptr;
                size_t csd1Size = 0;
                AMediaFormat_getBuffer(outFmt, "csd-0", &csd0, &csd0Size);
                AMediaFormat_getBuffer(outFmt, "csd-1", &csd1, &csd1Size);
                if (csd0 != nullptr && csd0Size > 0) {
                    muxer.setVideoCodecConfig(
                        static_cast<const uint8_t*>(csd0),
                        csd0Size,
                        static_cast<const uint8_t*>(csd1),
                        csd1Size
                    );
                }
                AMediaFormat_delete(outFmt);
            }
            continue;
        }

        if (idx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            continue;
        }

        if (idx < 0) {
            outError = "AMediaCodec_dequeueOutputBuffer returned error " + std::to_string(static_cast<long long>(idx));
            return false;
        }

        size_t bufSize = 0;
        uint8_t* bufData = AMediaCodec_getOutputBuffer(codec_, static_cast<size_t>(idx), &bufSize);

        const bool isCodecConfig = (info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) != 0;
        const bool isEos = (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0;
        const bool isKeyframe = (info.flags & 1u /* BUFFER_FLAG_KEY_FRAME */) != 0;

        bool writeOk = true;
        if (bufData != nullptr && info.size > 0 &&
            static_cast<size_t>(info.offset) + static_cast<size_t>(info.size) <= bufSize) {
            const uint8_t* payload = bufData + info.offset;
            const size_t payloadSize = static_cast<size_t>(info.size);

            if (isCodecConfig) {
                muxer.setVideoCodecConfig(payload, payloadSize, nullptr, 0);
            } else {
                int64_t ptsUs = std::max<int64_t>(0, info.presentationTimeUs);
                if (lastOutputPtsUs_ >= 0 && ptsUs <= lastOutputPtsUs_) {
                    ptsUs = lastOutputPtsUs_ + 1;
                }
                lastOutputPtsUs_ = ptsUs;
                writeOk = muxer.writeVideoPacket(payload, payloadSize, ptsUs, isKeyframe, outError);
            }
        }

        AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(idx), false);
        if (!writeOk) {
            return false;
        }
        if (isEos) {
            outputEos_ = true;
            return true;
        }
    }

    return true;
}

void NativeHardwareVideoEncoder::close() {
    if (codec_ != nullptr) {
        if (started_) {
            AMediaCodec_stop(codec_);
            started_ = false;
        }
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
    }
    if (inputSurface_ != nullptr) {
        ANativeWindow_release(inputSurface_);
        inputSurface_ = nullptr;
    }
    activeCodecName_.clear();
    eosSignaled_ = false;
    outputEos_ = false;
    lastOutputPtsUs_ = -1;
}

} // namespace flowcut
