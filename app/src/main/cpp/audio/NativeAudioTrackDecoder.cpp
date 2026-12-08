#include "audio/NativeAudioTrackDecoder.h"

#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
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
#include <libswresample/swresample.h>
}
#endif

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutAudioDec";
constexpr uint32_t kTargetBufferedFrames = 48000; // ~1.0s ahead
constexpr uint32_t kSilenceChunkFrames = 1024;
constexpr int32_t kPcmEncodingFloat = 4; // AudioFormat.ENCODING_PCM_FLOAT

int64_t resolveLength(int fd, int64_t requested) {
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

} // namespace

struct NativeAudioTrackDecoder::TrackDecoderState {
    int slotIndex = 0;
    int dupFd = -1;
    int64_t length = -1;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    int64_t sourceInUs = 0;
    float volume = 1.0f;
    bool muted = false;

    AMediaExtractor* extractor = nullptr;
    AMediaCodec* codec = nullptr;
    int32_t srcSampleRate = 48000;
    int32_t srcChannels = 2;
    int32_t pcmEncoding = 2; // ENCODING_PCM_16BIT default
    bool opened = false;
    bool inputEos = false;
    bool outputEos = false;

    int64_t currentTimelineUs = 0;
    double resamplePhase = 0.0;
    float lastSampleL = 0.0f;
    float lastSampleR = 0.0f;
    bool hasLastSample = false;

    std::vector<float> stereoScratch;
    std::vector<float> resampledScratch;
};

NativeAudioTrackDecoder::NativeAudioTrackDecoder(NativeMasterClock& clock) : clock_(clock) {
    states_.resize(kMaxTracks);
    for (int i = 0; i < kMaxTracks; ++i) {
        states_[i].slotIndex = i;
    }
}

NativeAudioTrackDecoder::~NativeAudioTrackDecoder() {
    releaseAll();
}

bool NativeAudioTrackDecoder::configureTracks(const std::vector<NativeAudioTrackSpec>& specs) {
    std::vector<NativeAudioTrackSpec> duplicated;
    duplicated.reserve(std::min<size_t>(specs.size(), kMaxTracks));

    for (size_t i = 0; i < specs.size() && duplicated.size() < kMaxTracks; ++i) {
        const auto& s = specs[i];
        if (s.fd < 0 || s.timelineEndUs <= s.timelineStartUs) continue;
        int d = ::dup(s.fd);
        if (d < 0) continue;
        NativeAudioTrackSpec copy = s;
        copy.fd = d;
        copy.volume = std::clamp(s.volume, 0.0f, 2.0f);
        copy.sourceInUs = std::max<int64_t>(0, s.sourceInUs);
        duplicated.push_back(copy);
    }

    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        for (auto& old : pendingSpecs_) {
            if (old.fd >= 0) ::close(old.fd);
        }
        pendingSpecs_ = std::move(duplicated);
        hasPendingConfig_ = true;
        stopRequested_ = false;
        if (!workerStarted_) {
            workerStarted_ = true;
            workerThread_ = std::thread(&NativeAudioTrackDecoder::workerLoop, this);
        }
    }
    controlCv_.notify_all();
    return true;
}

void NativeAudioTrackDecoder::notifySeekOrWake() {
    controlCv_.notify_all();
}

void NativeAudioTrackDecoder::releaseAll() {
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        stopRequested_ = true;
        for (auto& s : pendingSpecs_) {
            if (s.fd >= 0) ::close(s.fd);
        }
        pendingSpecs_.clear();
        hasPendingConfig_ = false;
    }
    controlCv_.notify_all();
    if (workerThread_.joinable()) {
        workerThread_.join();
    }
    workerStarted_ = false;
    for (int i = 0; i < kMaxTracks; ++i) {
        slots_[i].active.store(false, std::memory_order_release);
        slots_[i].ringBuffer.clearWhenStopped();
        closeTrackDecoder(states_[i]);
    }
}

void NativeAudioTrackDecoder::workerLoop() {
    uint64_t observedSeekGen = clock_.getSeekGeneration();

    while (true) {
        bool configApplied = false;
        {
            std::unique_lock<std::mutex> lock(controlMutex_);
            if (stopRequested_) break;
            if (hasPendingConfig_) {
                applyPendingTracksLocked();
                configApplied = true;
            }
        }

        const uint64_t currentSeekGen = clock_.getSeekGeneration();
        if (configApplied || currentSeekGen != observedSeekGen) {
            observedSeekGen = currentSeekGen;
            handleSeekForAllTracks(clock_.getCurrentTimelineUs());
        }

        bool didWork = false;
        for (int i = 0; i < kMaxTracks; ++i) {
            if (!slots_[i].active.load(std::memory_order_acquire)) continue;
            if (slots_[i].ringBuffer.availableRead() >= kTargetBufferedFrames) continue;
            if (pumpTrack(states_[i])) didWork = true;
        }

        if (!didWork) {
            std::unique_lock<std::mutex> lock(controlMutex_);
            if (stopRequested_) break;
            if (!hasPendingConfig_ && clock_.getSeekGeneration() == observedSeekGen) {
                controlCv_.wait_for(lock, std::chrono::milliseconds(8));
            }
        }
    }

    for (int i = 0; i < kMaxTracks; ++i) {
        closeTrackDecoder(states_[i]);
    }
}

void NativeAudioTrackDecoder::applyPendingTracksLocked() {
    for (int i = 0; i < kMaxTracks; ++i) {
        slots_[i].active.store(false, std::memory_order_release);
        slots_[i].ringBuffer.requestFlush();
        closeTrackDecoder(states_[i]);
    }

    for (size_t i = 0; i < pendingSpecs_.size() && i < kMaxTracks; ++i) {
        const auto& spec = pendingSpecs_[i];
        TrackDecoderState& st = states_[i];
        st.dupFd = spec.fd;
        st.length = resolveLength(spec.fd, spec.length);
        st.timelineStartUs = spec.timelineStartUs;
        st.timelineEndUs = spec.timelineEndUs;
        st.sourceInUs = spec.sourceInUs;
        st.volume = spec.volume;
        st.muted = spec.muted;

        if (openTrackDecoder(st)) {
            slots_[i].volume.store(st.volume, std::memory_order_release);
            slots_[i].muted.store(st.muted, std::memory_order_release);
            slots_[i].timelineStartUs.store(st.timelineStartUs, std::memory_order_release);
            slots_[i].timelineEndUs.store(st.timelineEndUs, std::memory_order_release);
            slots_[i].active.store(true, std::memory_order_release);
        } else {
            closeTrackDecoder(st);
        }
    }

    pendingSpecs_.clear();
    hasPendingConfig_ = false;
}

void NativeAudioTrackDecoder::handleSeekForAllTracks(int64_t targetTimelineUs) {
    for (int i = 0; i < kMaxTracks; ++i) {
        if (!slots_[i].active.load(std::memory_order_acquire)) continue;
        slots_[i].ringBuffer.requestFlush();
        seekTrackToTimeline(states_[i], targetTimelineUs);
    }
}

bool NativeAudioTrackDecoder::openTrackDecoder(TrackDecoderState& st) {
    if (st.dupFd < 0) return false;
    AMediaExtractor* ext = AMediaExtractor_new();
    if (ext == nullptr) return false;
    if (AMediaExtractor_setDataSourceFd(ext, st.dupFd, 0, st.length) != AMEDIA_OK) {
        AMediaExtractor_delete(ext);
        return false;
    }

    const size_t trackCount = AMediaExtractor_getTrackCount(ext);
    int audioTrack = -1;
    AMediaFormat* audioFmt = nullptr;
    const char* mime = nullptr;

    for (size_t i = 0; i < trackCount; ++i) {
        AMediaFormat* fmt = AMediaExtractor_getTrackFormat(ext, i);
        if (fmt == nullptr) continue;
        const char* m = nullptr;
        if (AMediaFormat_getString(fmt, AMEDIAFORMAT_KEY_MIME, &m) && m != nullptr &&
            std::strncmp(m, "audio/", 6) == 0) {
            audioTrack = static_cast<int>(i);
            audioFmt = fmt;
            mime = m;
            break;
        }
        AMediaFormat_delete(fmt);
    }

    if (audioTrack < 0 || audioFmt == nullptr || mime == nullptr) {
        AMediaExtractor_delete(ext);
        return false;
    }

    AMediaExtractor_selectTrack(ext, static_cast<size_t>(audioTrack));
    AMediaCodec* dec = AMediaCodec_createDecoderByType(mime);
    if (dec == nullptr) {
        AMediaFormat_delete(audioFmt);
        AMediaExtractor_delete(ext);
        return false;
    }

    if (AMediaCodec_configure(dec, audioFmt, nullptr, nullptr, 0) != AMEDIA_OK ||
        AMediaCodec_start(dec) != AMEDIA_OK) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "Failed to configure/start audio decoder for slot=%d mime=%s",
                            st.slotIndex, mime);
        AMediaCodec_delete(dec);
        AMediaFormat_delete(audioFmt);
        AMediaExtractor_delete(ext);
        return false;
    }

    int32_t sr = 48000;
    int32_t ch = 2;
    int32_t enc = 2;
    AMediaFormat_getInt32(audioFmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, &sr);
    AMediaFormat_getInt32(audioFmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &ch);
    AMediaFormat_getInt32(audioFmt, "pcm-encoding", &enc);
    AMediaFormat_delete(audioFmt);

    st.extractor = ext;
    st.codec = dec;
    st.srcSampleRate = (sr > 0) ? sr : 48000;
    st.srcChannels = (ch > 0) ? ch : 2;
    st.pcmEncoding = enc;
    st.opened = true;
    st.inputEos = false;
    st.outputEos = false;
    st.resamplePhase = 0.0;
    st.hasLastSample = false;
    return true;
}

void NativeAudioTrackDecoder::closeTrackDecoder(TrackDecoderState& st) {
    if (st.codec != nullptr) {
        AMediaCodec_stop(st.codec);
        AMediaCodec_delete(st.codec);
        st.codec = nullptr;
    }
    if (st.extractor != nullptr) {
        AMediaExtractor_delete(st.extractor);
        st.extractor = nullptr;
    }
    if (st.dupFd >= 0) {
        ::close(st.dupFd);
        st.dupFd = -1;
    }
    st.opened = false;
    st.inputEos = false;
    st.outputEos = false;
}

bool NativeAudioTrackDecoder::seekTrackToTimeline(TrackDecoderState& st, int64_t timelineUs) {
    st.currentTimelineUs = std::max<int64_t>(0, timelineUs);
    st.resamplePhase = 0.0;
    st.hasLastSample = false;
    st.inputEos = false;
    st.outputEos = false;
    if (!st.opened || st.extractor == nullptr || st.codec == nullptr) return false;

    const int64_t offsetInTrackUs = std::max<int64_t>(0, st.currentTimelineUs - st.timelineStartUs);
    const int64_t targetSourceUs = st.sourceInUs + offsetInTrackUs;
    AMediaExtractor_seekTo(st.extractor, targetSourceUs, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
    AMediaCodec_flush(st.codec);
    return true;
}

bool NativeAudioTrackDecoder::pumpTrack(TrackDecoderState& st) {
    NativeAudioRingBuffer& rb = slots_[st.slotIndex].ringBuffer;
    const uint32_t freeFrames = rb.availableWrite();
    if (freeFrames < 512) return false;

    // Before track window: write exact silence to stay sample-locked to timeline.
    if (st.currentTimelineUs < st.timelineStartUs) {
        const int64_t gapUs = st.timelineStartUs - st.currentTimelineUs;
        const uint32_t gapFrames = static_cast<uint32_t>(
            std::min<int64_t>((gapUs * kOutputSampleRate) / 1000000LL, kSilenceChunkFrames)
        );
        const uint32_t toWrite = std::max<uint32_t>(1, std::min(gapFrames, freeFrames));
        const uint32_t written = rb.writeSilence(toWrite);
        st.currentTimelineUs += (static_cast<int64_t>(written) * 1000000LL) / kOutputSampleRate;
        return written > 0;
    }

    // Past track window or decoder EOS: pad silence so mixer maintains consistent cadence.
    if (st.currentTimelineUs >= st.timelineEndUs || !st.opened || st.outputEos) {
        const uint32_t written = rb.writeSilence(std::min(kSilenceChunkFrames, freeFrames));
        st.currentTimelineUs += (static_cast<int64_t>(written) * 1000000LL) / kOutputSampleRate;
        return written > 0;
    }

    // Feed up to 2 compressed packets to AMediaCodec.
    for (int f = 0; f < 2 && !st.inputEos; ++f) {
        const ssize_t inIdx = AMediaCodec_dequeueInputBuffer(st.codec, 0);
        if (inIdx < 0) break;
        size_t bufSize = 0;
        uint8_t* inBuf = AMediaCodec_getInputBuffer(st.codec, static_cast<size_t>(inIdx), &bufSize);
        if (inBuf == nullptr) break;
        const ssize_t sampleSize = AMediaExtractor_readSampleData(st.extractor, inBuf, bufSize);
        if (sampleSize < 0) {
            AMediaCodec_queueInputBuffer(st.codec, static_cast<size_t>(inIdx), 0, 0, 0,
                                         AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
            st.inputEos = true;
        } else {
            const int64_t ptsUs = std::max<int64_t>(0, AMediaExtractor_getSampleTime(st.extractor));
            AMediaCodec_queueInputBuffer(st.codec, static_cast<size_t>(inIdx), 0,
                                         static_cast<size_t>(sampleSize), static_cast<uint64_t>(ptsUs), 0);
            AMediaExtractor_advance(st.extractor);
        }
    }

    AMediaCodecBufferInfo info {};
    const ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(st.codec, &info, 2000);
    if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
        AMediaFormat* outFmt = AMediaCodec_getOutputFormat(st.codec);
        if (outFmt != nullptr) {
            int32_t sr = st.srcSampleRate;
            int32_t ch = st.srcChannels;
            int32_t enc = st.pcmEncoding;
            AMediaFormat_getInt32(outFmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, &sr);
            AMediaFormat_getInt32(outFmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &ch);
            AMediaFormat_getInt32(outFmt, "pcm-encoding", &enc);
            if (sr > 0) st.srcSampleRate = sr;
            if (ch > 0) st.srcChannels = ch;
            st.pcmEncoding = enc;
            AMediaFormat_delete(outFmt);
        }
        return true;
    }

    if (outIdx < 0) return false;

    if ((info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0) {
        st.outputEos = true;
    }

    size_t outBufSize = 0;
    uint8_t* outBuf = AMediaCodec_getOutputBuffer(st.codec, static_cast<size_t>(outIdx), &outBufSize);
    bool pushed = false;

    if (outBuf != nullptr && info.size > 0 && st.srcChannels > 0) {
        const uint8_t* pcmPtr = outBuf + info.offset;
        const bool isFloat = (st.pcmEncoding == kPcmEncodingFloat);
        const size_t bytesPerSample = isFloat ? sizeof(float) : sizeof(int16_t);
        const size_t srcFrames = static_cast<size_t>(info.size) / (bytesPerSample * static_cast<size_t>(st.srcChannels));

        if (srcFrames > 0) {
            // Convert decoded PCM (int16 or float, 1..N channels) to interleaved stereo float32.
            st.stereoScratch.resize(srcFrames * 2);
            if (isFloat) {
                const auto* fSrc = reinterpret_cast<const float*>(pcmPtr);
                for (size_t i = 0; i < srcFrames; ++i) {
                    const float l = fSrc[i * st.srcChannels];
                    const float r = (st.srcChannels >= 2) ? fSrc[i * st.srcChannels + 1] : l;
                    st.stereoScratch[i * 2] = l;
                    st.stereoScratch[i * 2 + 1] = r;
                }
            } else {
                constexpr float kInv32768 = 1.0f / 32768.0f;
                const auto* iSrc = reinterpret_cast<const int16_t*>(pcmPtr);
                for (size_t i = 0; i < srcFrames; ++i) {
                    const float l = static_cast<float>(iSrc[i * st.srcChannels]) * kInv32768;
                    const float r = (st.srcChannels >= 2)
                        ? static_cast<float>(iSrc[i * st.srcChannels + 1]) * kInv32768
                        : l;
                    st.stereoScratch[i * 2] = l;
                    st.stereoScratch[i * 2 + 1] = r;
                }
            }

            // Resample linearly to 48,000 Hz if source sample rate differs.
            const float* emitPtr = st.stereoScratch.data();
            size_t emitFrames = srcFrames;
            if (st.srcSampleRate != kOutputSampleRate) {
                const double step = static_cast<double>(st.srcSampleRate) / static_cast<double>(kOutputSampleRate);
                st.resampledScratch.clear();
                st.resampledScratch.reserve(static_cast<size_t>(static_cast<double>(srcFrames) / step) * 2 + 8);
                double pos = st.resamplePhase;
                while (pos < static_cast<double>(srcFrames)) {
                    const int idx0 = static_cast<int>(std::floor(pos));
                    const float frac = static_cast<float>(pos - static_cast<double>(idx0));
                    const float l0 = (idx0 < 0) ? (st.hasLastSample ? st.lastSampleL : st.stereoScratch[0])
                                                : st.stereoScratch[idx0 * 2];
                    const float r0 = (idx0 < 0) ? (st.hasLastSample ? st.lastSampleR : st.stereoScratch[1])
                                                : st.stereoScratch[idx0 * 2 + 1];
                    const int idx1 = std::min(idx0 + 1, static_cast<int>(srcFrames) - 1);
                    const float l1 = st.stereoScratch[idx1 * 2];
                    const float r1 = st.stereoScratch[idx1 * 2 + 1];
                    st.resampledScratch.push_back(l0 + (l1 - l0) * frac);
                    st.resampledScratch.push_back(r0 + (r1 - r0) * frac);
                    pos += step;
                }
                st.resamplePhase = pos - static_cast<double>(srcFrames);
                st.lastSampleL = st.stereoScratch[(srcFrames - 1) * 2];
                st.lastSampleR = st.stereoScratch[(srcFrames - 1) * 2 + 1];
                st.hasLastSample = true;
                emitPtr = st.resampledScratch.data();
                emitFrames = st.resampledScratch.size() / 2;
            }

            // Trim end cleanly at timelineEndUs.
            const int64_t remainingUs = std::max<int64_t>(0, st.timelineEndUs - st.currentTimelineUs);
            const size_t maxWindowFrames = static_cast<size_t>((remainingUs * kOutputSampleRate) / 1000000LL);
            const uint32_t toPush = static_cast<uint32_t>(std::min(emitFrames, maxWindowFrames));
            if (toPush > 0) {
                const uint32_t written = rb.writeFrames(emitPtr, toPush);
                st.currentTimelineUs += (static_cast<int64_t>(written) * 1000000LL) / kOutputSampleRate;
                pushed = written > 0;
            }
        }
    }

    AMediaCodec_releaseOutputBuffer(st.codec, static_cast<size_t>(outIdx), false);
    return pushed;
}

} // namespace flowcut
