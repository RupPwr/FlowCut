#include "audio/NativeOboeMixer.h"
#include "audio/NativeAudioLimiter.h"

#include <android/log.h>

#include <algorithm>
#include <cstring>

namespace flowcut {
namespace {
constexpr const char* kLogTag = "FlowCutOboeMixer";
} // namespace

NativeOboeMixer::NativeOboeMixer(NativeMasterClock& clock, NativeAudioMixerPipeline& mixerPipeline)
    : clock_(clock), mixerPipeline_(mixerPipeline) {}

NativeOboeMixer::~NativeOboeMixer() {
    release();
}

bool NativeOboeMixer::startPlayback() {
    shuttingDown_.store(false, std::memory_order_release);
    suspended_.store(false, std::memory_order_release);
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!stream_ && !openStreamLocked()) {
        clock_.setAudioStreamHealthy(false);
        return false;
    }
    fadeTriggerGeneration_.fetch_add(1, std::memory_order_release);
    const oboe::StreamState state = stream_->getState();
    if (state != oboe::StreamState::Started && state != oboe::StreamState::Starting) {
        const oboe::Result res = stream_->requestStart();
        if (res != oboe::Result::OK) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "Oboe requestStart failed: %s",
                                oboe::convertToText(res));
            clock_.setAudioStreamHealthy(false);
            return false;
        }
    }
    clock_.setAudioStreamHealthy(true);
    return true;
}

void NativeOboeMixer::pausePlayback() {
    fadeTriggerGeneration_.fetch_add(1, std::memory_order_release);
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!stream_) return;
    const oboe::StreamState state = stream_->getState();
    if (state == oboe::StreamState::Started || state == oboe::StreamState::Starting) {
        stream_->requestPause();
    }
}

void NativeOboeMixer::closeStream() {
    suspended_.store(true, std::memory_order_release);
    fadeTriggerGeneration_.fetch_add(1, std::memory_order_release);
    clock_.setAudioStreamHealthy(false);
    std::lock_guard<std::mutex> lock(streamMutex_);
    closeStreamLocked();
}

void NativeOboeMixer::onSeek() {
    fadeTriggerGeneration_.fetch_add(1, std::memory_order_release);
}

void NativeOboeMixer::release() {
    shuttingDown_.store(true, std::memory_order_release);
    suspended_.store(true, std::memory_order_release);
    clock_.setAudioStreamHealthy(false);
    std::lock_guard<std::mutex> lock(streamMutex_);
    closeStreamLocked();
}

std::string NativeOboeMixer::audioApiName() const {
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!stream_) return "Closed";
    switch (stream_->getAudioApi()) {
        case oboe::AudioApi::AAudio: return "AAudio";
        case oboe::AudioApi::OpenSLES: return "OpenSLES";
        default: return "Unspecified";
    }
}

int32_t NativeOboeMixer::activeSampleRate() const {
    std::lock_guard<std::mutex> lock(streamMutex_);
    return stream_ ? stream_->getSampleRate() : 0;
}

int32_t NativeOboeMixer::activeFramesPerBurst() const {
    std::lock_guard<std::mutex> lock(streamMutex_);
    return stream_ ? stream_->getFramesPerBurst() : 0;
}

bool NativeOboeMixer::openStreamLocked() {
    closeStreamLocked();

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setSampleRate(kSampleRate)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setChannelCount(oboe::ChannelCount::Stereo)
        ->setFormat(oboe::AudioFormat::Float)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Movie)
        ->setDataCallback(this)
        ->setErrorCallback(this);

    std::shared_ptr<oboe::AudioStream> opened;
    const oboe::Result res = builder.openStream(opened);
    if (res != oboe::Result::OK || !opened) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Oboe openStream failed: %s",
                            oboe::convertToText(res));
        streamOpened_.store(false, std::memory_order_release);
        return false;
    }

    stream_ = std::move(opened);
    streamOpened_.store(true, std::memory_order_release);
    return true;
}

void NativeOboeMixer::closeStreamLocked() {
    streamOpened_.store(false, std::memory_order_release);
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }
}

void NativeOboeMixer::setAudioDuckGain(float gain) noexcept {
    const float clamped = std::isfinite(gain) ? std::clamp(gain, 0.0f, 1.0f) : 1.0f;
    duckGain_.store(clamped, std::memory_order_release);
}

oboe::DataCallbackResult NativeOboeMixer::onAudioReady(
    oboe::AudioStream* audioStream,
    void* audioData,
    int32_t numFrames
) {
    // STRICT REAL-TIME PATH: ZERO heap allocations, ZERO mutex locks, ZERO JNI, ZERO logging.
    callbackCount_.fetch_add(1, std::memory_order_relaxed);
    if (audioData == nullptr || numFrames <= 0) {
        return oboe::DataCallbackResult::Continue;
    }

    auto* out = static_cast<float*>(audioData);
    const size_t totalSamples = static_cast<size_t>(numFrames) * kChannels;
    std::memset(out, 0, totalSamples * sizeof(float));

    const bool playing = clock_.isPlaying();
    const uint64_t fadeGen = fadeTriggerGeneration_.load(std::memory_order_acquire);
    if (fadeGen != rtObservedFadeGen_) {
        rtObservedFadeGen_ = fadeGen;
        if (playing) {
            currentRampGain_ = 0.0f;
        }
    }

    if (playing || currentRampGain_ > 0.0001f) {
        // Single lock-free SPSC read of pre-mixed unlimited tracks at 48kHz stereo float32.
        mixerPipeline_.masterMixBuffer().readAndMixAdd(
            out,
            static_cast<uint32_t>(numFrames),
            1.0f
        );

        const float targetGain = playing ? 1.0f : 0.0f;
        const float duckGain = duckGain_.load(std::memory_order_acquire);
        const float rampStep = 1.0f / kDeclickRampFrames;
        float env = currentRampGain_;

        for (int32_t f = 0; f < numFrames; ++f) {
            if (env < targetGain) {
                env = std::min(targetGain, env + rampStep);
            } else if (env > targetGain) {
                env = std::max(targetGain, env - rampStep);
            }
            const size_t idx = static_cast<size_t>(f) * kChannels;
            out[idx] = audio_dsp::softLimitSample(out[idx] * env * duckGain);
            out[idx + 1] = audio_dsp::softLimitSample(out[idx + 1] * env * duckGain);
        }
        currentRampGain_ = env;
    }

    rtWasPlaying_ = playing;

    if (playing && audioStream != nullptr) {
        // Anchor directly to CLOCK_MONOTONIC at callback completion time (anchorNs = 0).
        // Using audioStream->getTimestamp() introduces hardware HAL latency/staircase jumps
        // relative to callback buffer writes on MediaTek shared AAudio streams.
        const int32_t sr = audioStream->getSampleRate() > 0 ? audioStream->getSampleRate() : kSampleRate;
        clock_.onAudioCallbackRendered(numFrames, sr, 0);
    }

    return oboe::DataCallbackResult::Continue;
}

void NativeOboeMixer::onErrorAfterClose(oboe::AudioStream* /* audioStream */, oboe::Result error) {
    clock_.setAudioStreamHealthy(false);
    if (shuttingDown_.load(std::memory_order_acquire) ||
        suspended_.load(std::memory_order_acquire)) {
        return;
    }

    __android_log_print(
        ANDROID_LOG_WARN, kLogTag,
        "Oboe stream closed with %s; attempting seamless reopen",
        oboe::convertToText(error)
    );

    std::lock_guard<std::mutex> lock(streamMutex_);
    if (shuttingDown_.load(std::memory_order_acquire) ||
        suspended_.load(std::memory_order_acquire)) {
        return;
    }
    if (!openStreamLocked()) return;

    if (clock_.isPlaying()) {
        fadeTriggerGeneration_.fetch_add(1, std::memory_order_release);
        if (stream_->requestStart() == oboe::Result::OK) {
            clock_.setAudioStreamHealthy(true);
        }
    }
}

} // namespace flowcut
