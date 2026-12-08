#include "media/NativeMetadataProbe.h"

#include <android/log.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>

#ifndef FLOWCUT_HAS_FFMPEG
#define FLOWCUT_HAS_FFMPEG 0
#endif

#if FLOWCUT_HAS_FFMPEG
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/dict.h>
#include <libavutil/display.h>
#include <libavutil/mathematics.h>
}
#endif

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutProbe";

class ScopedFd {
public:
    explicit ScopedFd(int fd) : fd_(fd) {}
    ~ScopedFd() {
        if (fd_ >= 0) ::close(fd_);
    }
    int get() const noexcept { return fd_; }
    bool valid() const noexcept { return fd_ >= 0; }

private:
    int fd_;
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
};

int32_t normalizeRotation(int32_t degrees) {
    int32_t norm = ((degrees % 360) + 360) % 360;
    if (norm == 90 || norm == 180 || norm == 270) return norm;
    return 0;
}

int64_t resolveFdLength(int fd, int64_t requestedLength) {
    if (requestedLength > 0) return requestedLength;
    struct stat st {};
    if (::fstat(fd, &st) == 0 && st.st_size > 0) {
        return static_cast<int64_t>(st.st_size);
    }
    return std::numeric_limits<int64_t>::max();
}

#if FLOWCUT_HAS_FFMPEG
struct FdAvioState {
    int fd = -1;
    int64_t pos = 0;
    int64_t size = 0;
};

int avioReadPacket(void* opaque, uint8_t* buf, int bufSize) {
    auto* state = static_cast<FdAvioState*>(opaque);
    if (state == nullptr || state->fd < 0 || bufSize <= 0) return AVERROR_EOF;
    if (state->size > 0 && state->pos >= state->size) return AVERROR_EOF;
    int64_t toRead = bufSize;
    if (state->size > 0 && state->pos + toRead > state->size) {
        toRead = state->size - state->pos;
    }
    ssize_t n = ::pread(state->fd, buf, static_cast<size_t>(toRead), static_cast<off_t>(state->pos));
    if (n <= 0) return AVERROR_EOF;
    state->pos += n;
    return static_cast<int>(n);
}

int64_t avioSeek(void* opaque, int64_t offset, int whence) {
    auto* state = static_cast<FdAvioState*>(opaque);
    if (state == nullptr || state->fd < 0) return -1;
    if (whence == AVSEEK_SIZE) {
        return state->size > 0 ? state->size : -1;
    }
    int64_t nextPos = state->pos;
    switch (whence & ~AVSEEK_FORCE) {
        case SEEK_SET: nextPos = offset; break;
        case SEEK_CUR: nextPos = state->pos + offset; break;
        case SEEK_END:
            if (state->size <= 0) return -1;
            nextPos = state->size + offset;
            break;
        default: return -1;
    }
    if (nextPos < 0) return -1;
    state->pos = nextPos;
    return state->pos;
}

bool probeWithFfmpeg(int dupFd, int64_t length, NativeMediaMetadataResult& out) {
    constexpr int kAvioBufSize = 32 * 1024;
    auto* avioBuf = static_cast<uint8_t*>(av_malloc(kAvioBufSize));
    if (avioBuf == nullptr) return false;

    FdAvioState state;
    state.fd = dupFd;
    state.pos = 0;
    state.size = (length > 0 && length < std::numeric_limits<int64_t>::max()) ? length : 0;

    AVIOContext* avioCtx = avio_alloc_context(
        avioBuf, kAvioBufSize, 0, &state, &avioReadPacket, nullptr, &avioSeek
    );
    if (avioCtx == nullptr) {
        av_free(avioBuf);
        return false;
    }

    AVFormatContext* fmtCtx = avformat_alloc_context();
    if (fmtCtx == nullptr) {
        av_freep(&avioCtx->buffer);
        avio_context_free(&avioCtx);
        return false;
    }

    fmtCtx->pb = avioCtx;
    fmtCtx->flags |= AVFMT_FLAG_CUSTOM_IO;
    fmtCtx->probesize = 256 * 1024;
    fmtCtx->max_analyze_duration = 500000;

    bool ok = false;
    if (avformat_open_input(&fmtCtx, nullptr, nullptr, nullptr) == 0) {
        if (avformat_find_stream_info(fmtCtx, nullptr) >= 0) {
            if (fmtCtx->duration != AV_NOPTS_VALUE && fmtCtx->duration > 0) {
                out.durationUs = av_rescale_q(fmtCtx->duration, AV_TIME_BASE_Q, AVRational{1, 1000000});
            }
            for (unsigned i = 0; i < fmtCtx->nb_streams; ++i) {
                AVStream* st = fmtCtx->streams[i];
                if (st == nullptr || st->codecpar == nullptr) continue;
                const AVCodecParameters* par = st->codecpar;
                if (par->codec_type == AVMEDIA_TYPE_VIDEO && out.width == 0) {
                    out.width = par->width;
                    out.height = par->height;
                    const char* codecName = avcodec_get_name(par->codec_id);
                    if (codecName != nullptr) out.videoCodec = codecName;
                    AVRational rate = st->avg_frame_rate.num > 0 ? st->avg_frame_rate : st->r_frame_rate;
                    if (rate.num > 0 && rate.den > 0) {
                        out.fps = static_cast<float>(av_q2d(rate));
                    }
                    if (out.durationUs <= 0 && st->duration != AV_NOPTS_VALUE && st->duration > 0) {
                        out.durationUs = av_rescale_q(st->duration, st->time_base, AVRational{1, 1000000});
                    }
                    if (const AVDictionaryEntry* rotEntry = av_dict_get(st->metadata, "rotate", nullptr, 0)) {
                        if (rotEntry->value != nullptr) {
                            out.rotation = normalizeRotation(std::atoi(rotEntry->value));
                        }
                    }
                    ok = (out.width > 0 && out.height > 0);
                } else if (par->codec_type == AVMEDIA_TYPE_AUDIO && !out.hasAudio) {
                    out.hasAudio = true;
                    out.audioSampleRate = par->sample_rate;
                    out.audioChannels = par->ch_layout.nb_channels;
                    if (out.durationUs <= 0 && st->duration != AV_NOPTS_VALUE && st->duration > 0) {
                        out.durationUs = av_rescale_q(st->duration, st->time_base, AVRational{1, 1000000});
                    }
                }
            }
            if (ok || out.hasAudio) {
                out.valid = true;
                out.usedFfmpeg = true;
                ok = true;
            }
        }
        avformat_close_input(&fmtCtx);
    } else {
        avformat_free_context(fmtCtx);
    }
    av_freep(&avioCtx->buffer);
    avio_context_free(&avioCtx);
    return ok;
}
#endif

bool probeWithMediaExtractor(int dupFd, int64_t length, NativeMediaMetadataResult& out) {
    AMediaExtractor* extractor = AMediaExtractor_new();
    if (extractor == nullptr) return false;

    const media_status_t status = AMediaExtractor_setDataSourceFd(extractor, dupFd, 0, length);
    if (status != AMEDIA_OK) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "AMediaExtractor_setDataSourceFd failed: %d", status);
        AMediaExtractor_delete(extractor);
        return false;
    }

    const size_t trackCount = AMediaExtractor_getTrackCount(extractor);
    bool foundVideo = false;
    int64_t maxDurationUs = 0;

    for (size_t i = 0; i < trackCount; ++i) {
        AMediaFormat* fmt = AMediaExtractor_getTrackFormat(extractor, i);
        if (fmt == nullptr) continue;

        const char* mime = nullptr;
        if (!AMediaFormat_getString(fmt, AMEDIAFORMAT_KEY_MIME, &mime) || mime == nullptr) {
            AMediaFormat_delete(fmt);
            continue;
        }

        int64_t trackDurationUs = 0;
        if (AMediaFormat_getInt64(fmt, AMEDIAFORMAT_KEY_DURATION, &trackDurationUs) && trackDurationUs > maxDurationUs) {
            maxDurationUs = trackDurationUs;
        }

        if (!foundVideo && std::strncmp(mime, "video/", 6) == 0) {
            foundVideo = true;
            out.videoCodec = mime;
            int32_t w = 0;
            int32_t h = 0;
            AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, &w);
            AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &h);
            out.width = w > 0 ? w : 0;
            out.height = h > 0 ? h : 0;

            float fpsFloat = 0.0f;
            int32_t fpsInt = 0;
            if (AMediaFormat_getFloat(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, &fpsFloat) && fpsFloat > 0.0f) {
                out.fps = fpsFloat;
            } else if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, &fpsInt) && fpsInt > 0) {
                out.fps = static_cast<float>(fpsInt);
            }

            int32_t rot = 0;
            if (AMediaFormat_getInt32(fmt, "rotation-degrees", &rot)) {
                out.rotation = normalizeRotation(rot);
            }
        } else if (!out.hasAudio && std::strncmp(mime, "audio/", 6) == 0) {
            out.hasAudio = true;
            int32_t sr = 0;
            int32_t ch = 0;
            if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, &sr) && sr > 0) {
                out.audioSampleRate = sr;
            }
            if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &ch) && ch > 0) {
                out.audioChannels = ch;
            }
        }

        AMediaFormat_delete(fmt);
    }

    AMediaExtractor_delete(extractor);
    out.durationUs = maxDurationUs;
    out.usedFfmpeg = false;
    out.valid = foundVideo || out.hasAudio;
    return out.valid;
}

} // namespace

NativeMediaMetadataResult NativeMetadataProbe::probeFromFd(int fd, int64_t length) {
    NativeMediaMetadataResult result;
    if (fd < 0) return result;

    ScopedFd duplicated(::dup(fd));
    if (!duplicated.valid()) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup(fd=%d) failed", fd);
        return result;
    }

    const int64_t effectiveLength = resolveFdLength(duplicated.get(), length);

#if FLOWCUT_HAS_FFMPEG
    if (probeWithFfmpeg(duplicated.get(), effectiveLength, result)) {
        return result;
    }
    // Reset result and fall back cleanly to AMediaExtractor on any FFmpeg probe miss.
    result = NativeMediaMetadataResult{};
    ::lseek(duplicated.get(), 0, SEEK_SET);
#endif

    probeWithMediaExtractor(duplicated.get(), effectiveLength, result);
    return result;
}

} // namespace flowcut
