#include "audio/NativeOboeMixer.h"
#include "codec/NativeDeviceQuirkRegistry.h"

#include <android/log.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstring>

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutOboeMixer";
constexpr int32_t kLatencyPollIntervalCallbacks = 10;
constexpr int32_t kXRunExpandCooldownCallbacks = 25;
constexpr int32_t kPauseFadeWaitMaxMs = 12;
constexpr float kOutputSafetyCeiling = 0.99f;

struct OboeTierAttempt {
    const char* label;
    oboe::AudioApi api;
    oboe::PerformanceMode perfMode;
    oboe::AudioFormat format;
};

} // namespace

NativeOboeMixer::NativeOboeMixer(NativeMasterClock& clock, NativeAudioMixerPipeline& mixerPipeline)
    : clock_(clock),
      mixerPipeline_(mixerPipeline),
      rtFloatScratch_(static_cast<size_t>(kMaxRtCallbackFrames) * kChannels, 0.0f),
      rtSrcBuf_(static_cast<size_t>(kMaxRtSrcFrames) * kChannels, 0.0f) {}

NativeOboeMixer::~NativeOboeMixer() {
    release();
}

void NativeOboeMixer::ensureControlWorkerStarted() {
    std::lock_guard<std::mutex> lock(controlWorkerMutex_);
    if (controlWorkerStarted_) return;
    controlWorkerStop_ = false;
    controlWorkerStarted_ = true;
    controlWorkerThread_ = std::thread(&NativeOboeMixer::controlWorkerLoop, this);
}

void NativeOboeMixer::stopControlWorker() {
    {
        std::lock_guard<std::mutex> lock(controlWorkerMutex_);
        controlWorkerStop_ = true;
    }
    controlWorkerCv_.notify_all();
    if (controlWorkerThread_.joinable()) {
        controlWorkerThread_.join();
    }
    {
        std::lock_guard<std::mutex> lock(controlWorkerMutex_);
        controlWorkerStarted_ = false;
        controlWorkerStop_ = false;
    }
}

void NativeOboeMixer::controlWorkerLoop() {
    constexpr std::array<int32_t, 4> kBackoffMs = {50, 150, 350, 700};

    while (true) {
        {
            std::unique_lock<std::mutex> lock(controlWorkerMutex_);
            controlWorkerCv_.wait_for(
                lock,
                std::chrono::milliseconds(50),
                [this]() {
                    return controlWorkerStop_ ||
                           pendingReopen_.load(std::memory_order_acquire) ||
                           pendingBufferExpand_.load(std::memory_order_acquire);
                }
            );
            if (controlWorkerStop_) {
                break;
            }
        }

        if (shuttingDown_.load(std::memory_order_acquire) ||
            suspended_.load(std::memory_order_acquire)) {
            pendingReopen_.store(false, std::memory_order_release);
            pendingBufferExpand_.store(false, std::memory_order_release);
            continue;
        }

        // 1. Handle async exponential-backoff stream reopen (headset/BT/HAL disconnect recovery)
        if (pendingReopen_.exchange(false, std::memory_order_acq_rel)) {
            bool reopened = false;
            for (size_t attempt = 0; attempt < kBackoffMs.size(); ++attempt) {
                {
                    std::unique_lock<std::mutex> waitLock(controlWorkerMutex_);
                    controlWorkerCv_.wait_for(
                        waitLock,
                        std::chrono::milliseconds(kBackoffMs[attempt]),
                        [this]() {
                            return controlWorkerStop_ ||
                                   shuttingDown_.load(std::memory_order_acquire) ||
                                   suspended_.load(std::memory_order_acquire);
                        }
                    );
                }
                if (controlWorkerStop_ ||
                    shuttingDown_.load(std::memory_order_acquire) ||
                    suspended_.load(std::memory_order_acquire)) {
                    break;
                }

                std::lock_guard<std::mutex> streamLock(streamMutex_);
                if (shuttingDown_.load(std::memory_order_acquire) ||
                    suspended_.load(std::memory_order_acquire)) {
                    break;
                }
                if (openStreamLocked()) {
                    reopened = true;
                    if (clock_.isPlaying()) {
                        pauseFadeRequested_.store(false, std::memory_order_release);
                        fadeTriggerGeneration_.fetch_add(1, std::memory_order_release);
                        if (stream_->requestStart() == oboe::Result::OK) {
                            clock_.setAudioStreamHealthy(true);
                            mixerPipeline_.notifyWake();
                        } else {
                            clock_.setAudioStreamHealthy(false);
                        }
                    }
                    __android_log_print(
                        ANDROID_LOG_INFO, kLogTag,
                        "Oboe async reopen succeeded on attempt %zu (%s, %dHz, buf=%d)",
                        attempt + 1,
                        stream_->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio" : "OpenSLES",
                        stream_->getSampleRate(),
                        stream_->getBufferSizeInFrames()
                    );
                    break;
                }
            }
            if (!reopened && !shuttingDown_.load(std::memory_order_acquire) &&
                !suspended_.load(std::memory_order_acquire)) {
                __android_log_print(
                    ANDROID_LOG_WARN, kLogTag,
                    "Oboe async reopen exhausted all 4 backoff attempts; falling back to CLOCK_MONOTONIC"
                );
                clock_.setAudioStreamHealthy(false);
            }
        }

        // 2. Handle off-RT adaptive xRun buffer expansion (never called from onAudioReady)
        if (pendingBufferExpand_.exchange(false, std::memory_order_acq_rel)) {
            std::lock_guard<std::mutex> streamLock(streamMutex_);
            if (stream_ && !shuttingDown_.load(std::memory_order_acquire) &&
                !suspended_.load(std::memory_order_acquire)) {
                const int32_t burst = std::max<int32_t>(64, activeFramesPerBurst_.load(std::memory_order_acquire));
                const int32_t maxTarget = maxTargetBufferFrames_.load(std::memory_order_acquire);
                const int32_t current = stream_->getBufferSizeInFrames();
                if (current > 0 && current < maxTarget) {
                    const int32_t nextTarget = std::min(current + burst, maxTarget);
                    const auto res = stream_->setBufferSizeInFrames(nextTarget);
                    if (res) {
                        activeBufferFrames_.store(res.value(), std::memory_order_release);
                        __android_log_print(
                            ANDROID_LOG_INFO, kLogTag,
                            "Adaptive xRun buffer expansion: %d -> %d frames (max=%d)",
                            current, res.value(), maxTarget
                        );
                    }
                }
            }
        }
    }
}

bool NativeOboeMixer::startPlayback() {
    shuttingDown_.store(false, std::memory_order_release);
    suspended_.store(false, std::memory_order_release);
    pauseFadeRequested_.store(false, std::memory_order_release);
    pendingReopen_.store(false, std::memory_order_release);
    ensureControlWorkerStarted();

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
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "Oboe requestStart failed: %s; retrying reopen",
                                oboe::convertToText(res));
            // Stream may have gone stale after OS route change: reopen once cleanly before failing.
            if (!openStreamLocked() || stream_->requestStart() != oboe::Result::OK) {
                clock_.setAudioStreamHealthy(false);
                return false;
            }
        }
    }
    clock_.setAudioStreamHealthy(true);
    return true;
}

void NativeOboeMixer::pausePlayback() {
    // Request a click-free ~5 ms fade-down inside onAudioReady BEFORE calling requestPause().
    pauseFadeRequested_.store(true, std::memory_order_release);

    if (streamOpened_.load(std::memory_order_acquire) &&
        rtRampGainSnapshot_.load(std::memory_order_acquire) > 0.005f) {
        const int64_t startCb = callbackCount_.load(std::memory_order_acquire);
        int32_t waitedMs = 0;
        while (waitedMs < kPauseFadeWaitMaxMs) {
            if (rtRampGainSnapshot_.load(std::memory_order_acquire) <= 0.005f) {
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
            ++waitedMs;
            // Bail early if callbacks are not actively flowing (e.g. stream paused/disconnected).
            if (waitedMs >= 6 && callbackCount_.load(std::memory_order_acquire) == startCb) {
                break;
            }
        }
    }

    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!stream_) return;
    const oboe::StreamState state = stream_->getState();
    if (state == oboe::StreamState::Started || state == oboe::StreamState::Starting) {
        stream_->requestPause();
    }
}

void NativeOboeMixer::closeStream() {
    suspended_.store(true, std::memory_order_release);
    pendingReopen_.store(false, std::memory_order_release);
    pendingBufferExpand_.store(false, std::memory_order_release);
    pauseFadeRequested_.store(true, std::memory_order_release);
    fadeTriggerGeneration_.fetch_add(1, std::memory_order_release);
    clock_.setAudioStreamHealthy(false);
    clock_.setOutputLatencyUs(0);
    std::lock_guard<std::mutex> lock(streamMutex_);
    closeStreamLocked();
}

void NativeOboeMixer::onSeek() {
    // Trigger smooth ~3 ms fade-down + ~5 ms fade-up in onAudioReady (no hard-zero pop).
    seekFadeRequested_.store(true, std::memory_order_release);
}

void NativeOboeMixer::release() {
    shuttingDown_.store(true, std::memory_order_release);
    suspended_.store(true, std::memory_order_release);
    pendingReopen_.store(false, std::memory_order_release);
    pendingBufferExpand_.store(false, std::memory_order_release);
    clock_.setAudioStreamHealthy(false);
    clock_.setOutputLatencyUs(0);
    stopControlWorker();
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
    return activeSampleRate_.load(std::memory_order_acquire);
}

int32_t NativeOboeMixer::activeFramesPerBurst() const {
    return activeFramesPerBurst_.load(std::memory_order_acquire);
}

int32_t NativeOboeMixer::activeBufferSizeInFrames() const {
    return activeBufferFrames_.load(std::memory_order_acquire);
}

bool NativeOboeMixer::openStreamLocked() {
    closeStreamLocked();

    const NativeAudioQuirkProfile audioProfile =
        NativeDeviceQuirkRegistry::instance().currentAudioQuirkProfile();

    // 4-tier cross-device Oboe fallback chain:
    //   Tier 1: AAudio + (LowLatency if profile allows else None) + Float32
    //   Tier 2: AAudio + PerformanceMode::None + Float32
    //   Tier 3: AAudio + PerformanceMode::None + Int16
    //   Tier 4: OpenSLES + PerformanceMode::None + Int16
    std::vector<OboeTierAttempt> tiers;
    tiers.reserve(4);
    const OboeTierAttempt tier1{
        audioProfile.preferLowLatency ? "AAudio/LowLatency/Float" : "AAudio/None/Float",
        oboe::AudioApi::AAudio,
        audioProfile.preferLowLatency ? oboe::PerformanceMode::LowLatency : oboe::PerformanceMode::None,
        oboe::AudioFormat::Float
    };
    const OboeTierAttempt tier2{
        "AAudio/None/Float",
        oboe::AudioApi::AAudio,
        oboe::PerformanceMode::None,
        oboe::AudioFormat::Float
    };
    const OboeTierAttempt tier3{
        "AAudio/None/I16",
        oboe::AudioApi::AAudio,
        oboe::PerformanceMode::None,
        oboe::AudioFormat::I16
    };
    const OboeTierAttempt tier4{
        "OpenSLES/None/I16",
        oboe::AudioApi::OpenSLES,
        oboe::PerformanceMode::None,
        oboe::AudioFormat::I16
    };

    if (audioProfile.preferOpenSles) {
        tiers.push_back(tier4);
        tiers.push_back(tier2);
        tiers.push_back(tier3);
    } else {
        tiers.push_back(tier1);
        if (audioProfile.preferLowLatency) {
            tiers.push_back(tier2);
        }
        tiers.push_back(tier3);
        tiers.push_back(tier4);
    }

    std::shared_ptr<oboe::AudioStream> opened;
    const char* selectedLabel = "none";
    for (const auto& tier : tiers) {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setAudioApi(tier.api)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setFormat(tier.format)
            ->setPerformanceMode(tier.perfMode)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Movie)
            ->setDataCallback(this)
            ->setErrorCallback(this);

        std::shared_ptr<oboe::AudioStream> candidate;
        const oboe::Result res = builder.openStream(candidate);
        if (res == oboe::Result::OK && candidate) {
            opened = std::move(candidate);
            selectedLabel = tier.label;
            break;
        }
        __android_log_print(
            ANDROID_LOG_WARN, kLogTag,
            "Oboe tier '%s' open failed: %s",
            tier.label,
            oboe::convertToText(res)
        );
    }

    if (!opened) {
        streamOpened_.store(false, std::memory_order_release);
        return false;
    }

    const int32_t actualSr = opened->getSampleRate() > 0 ? opened->getSampleRate() : kSampleRate;
    const int32_t burst = std::max<int32_t>(64, opened->getFramesPerBurst());
    const int32_t capacity = std::max<int32_t>(burst, opened->getBufferCapacityInFrames());
    const int32_t initTarget = std::clamp<int32_t>(
        audioProfile.initialBurstMultiplier * burst,
        burst,
        capacity
    );
    const int32_t maxTarget = std::clamp<int32_t>(
        audioProfile.maxBurstMultiplier * burst,
        initTarget,
        capacity
    );

    const auto bufRes = opened->setBufferSizeInFrames(initTarget);
    const int32_t appliedBuf = bufRes ? bufRes.value() : opened->getBufferSizeInFrames();

    // Update RT-visible stream configuration BEFORE publishing streamOpened_ / starting callbacks.
    activeSampleRate_.store(actualSr, std::memory_order_release);
    activeFormat_.store(static_cast<int32_t>(opened->getFormat()), std::memory_order_release);
    activeAudioApi_.store(static_cast<int32_t>(opened->getAudioApi()), std::memory_order_release);
    activeFramesPerBurst_.store(burst, std::memory_order_release);
    activeBufferFrames_.store(appliedBuf > 0 ? appliedBuf : initTarget, std::memory_order_release);
    maxTargetBufferFrames_.store(maxTarget, std::memory_order_release);

    const float srF = static_cast<float>(actualSr);
    rtDuckAlpha_ = 1.0f - std::exp(-1.0f / std::max(1.0f, 0.005f * srF));
    rtRampStep_ = 1.0f / std::max(1.0f, 0.005f * srF);
    rtSeekDownStep_ = 1.0f / std::max(1.0f, 0.003f * srF);
    rtSmoothedDuck_ = duckGain_.load(std::memory_order_acquire);
    currentRampGain_ = 0.0f;
    rtRampGainSnapshot_.store(0.0f, std::memory_order_release);
    rtSeekFadingDown_ = false;
    rtSrcAvailFrames_ = 0;
    rtSrcPhase_ = 0.0;
    rtLastXRunCount_ = 0;
    rtXRunCooldownCallbacks_ = 0;
    rtLatencyPollCounter_ = 0;
    latencySmoother_.reset();

    if (opened->getAudioApi() != oboe::AudioApi::AAudio) {
        // OpenSLES does not implement calculateLatencyMillis(); seed conservative buffer latency.
        const int64_t estUs =
            (static_cast<int64_t>(appliedBuf > 0 ? appliedBuf : initTarget) * 1000000LL) /
            static_cast<int64_t>(actualSr);
        latencySmoother_.seedUs(estUs);
        clock_.setOutputLatencyUs(estUs);
    } else {
        clock_.setOutputLatencyUs(0);
    }

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Oboe opened tier=%s api=%s fmt=%s sr=%dHz burst=%d buf=%d/%d (maxTarget=%d)",
        selectedLabel,
        opened->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio" : "OpenSLES",
        opened->getFormat() == oboe::AudioFormat::I16 ? "I16" : "Float",
        actualSr,
        burst,
        appliedBuf,
        capacity,
        maxTarget
    );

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
    rtRampGainSnapshot_.store(0.0f, std::memory_order_release);
}

void NativeOboeMixer::setAudioDuckGain(float gain) noexcept {
    const float clamped = std::isfinite(gain) ? std::clamp(gain, 0.0f, 1.0f) : 1.0f;
    duckGain_.store(clamped, std::memory_order_release);
}

void NativeOboeMixer::pullResampled48kToActiveRateRt(
    float* dstInterleaved,
    int32_t outFrames,
    int32_t targetSampleRate
) noexcept {
    // STRICT REAL-TIME PATH: ZERO heap allocations, ZERO locks.
    if (outFrames <= 0) return;

    if (targetSampleRate == kSampleRate || targetSampleRate <= 0) {
        std::memset(dstInterleaved, 0, static_cast<size_t>(outFrames) * kChannels * sizeof(float));
        mixerPipeline_.masterMixBuffer().readAndMixAdd(
            dstInterleaved,
            static_cast<uint32_t>(outFrames),
            1.0f
        );
        return;
    }

    const double step = static_cast<double>(kSampleRate) / static_cast<double>(targetSampleRate);
    const int32_t neededSrc = std::min<int32_t>(
        kMaxRtSrcFrames,
        static_cast<int32_t>(std::ceil(rtSrcPhase_ + step * static_cast<double>(outFrames))) + 2
    );

    if (rtSrcAvailFrames_ < neededSrc) {
        const int32_t toPull = neededSrc - rtSrcAvailFrames_;
        float* writePtr = rtSrcBuf_.data() + static_cast<size_t>(rtSrcAvailFrames_) * kChannels;
        std::memset(writePtr, 0, static_cast<size_t>(toPull) * kChannels * sizeof(float));
        mixerPipeline_.masterMixBuffer().readAndMixAdd(
            writePtr,
            static_cast<uint32_t>(toPull),
            1.0f
        );
        rtSrcAvailFrames_ += toPull;
    }

    const int32_t maxIdx = std::max<int32_t>(0, rtSrcAvailFrames_ - 1);
    for (int32_t f = 0; f < outFrames; ++f) {
        const int32_t idx0 = std::clamp<int32_t>(static_cast<int32_t>(rtSrcPhase_), 0, maxIdx);
        const int32_t idx1 = std::min<int32_t>(idx0 + 1, maxIdx);
        const float frac = static_cast<float>(rtSrcPhase_ - static_cast<double>(idx0));
        const size_t s0 = static_cast<size_t>(idx0) * kChannels;
        const size_t s1 = static_cast<size_t>(idx1) * kChannels;
        const size_t d = static_cast<size_t>(f) * kChannels;
        dstInterleaved[d] = rtSrcBuf_[s0] + (rtSrcBuf_[s1] - rtSrcBuf_[s0]) * frac;
        dstInterleaved[d + 1] = rtSrcBuf_[s0 + 1] + (rtSrcBuf_[s1 + 1] - rtSrcBuf_[s0 + 1]) * frac;
        rtSrcPhase_ += step;
    }

    const int32_t consumed = std::min<int32_t>(static_cast<int32_t>(rtSrcPhase_), rtSrcAvailFrames_);
    if (consumed > 0) {
        const int32_t remain = rtSrcAvailFrames_ - consumed;
        if (remain > 0) {
            std::memmove(
                rtSrcBuf_.data(),
                rtSrcBuf_.data() + static_cast<size_t>(consumed) * kChannels,
                static_cast<size_t>(remain) * kChannels * sizeof(float)
            );
        }
        rtSrcAvailFrames_ = remain;
        rtSrcPhase_ -= static_cast<double>(consumed);
        if (rtSrcPhase_ < 0.0) rtSrcPhase_ = 0.0;
    }
}

void NativeOboeMixer::writeFloatScratchToOutputRt(
    void* audioData,
    int32_t frameOffset,
    int32_t chunkFrames,
    bool useInt16
) noexcept {
    const size_t sampleCount = static_cast<size_t>(chunkFrames) * kChannels;
    const size_t dstSampleOffset = static_cast<size_t>(frameOffset) * kChannels;
    if (!useInt16) {
        auto* outF = static_cast<float*>(audioData) + dstSampleOffset;
        std::memcpy(outF, rtFloatScratch_.data(), sampleCount * sizeof(float));
        return;
    }

    auto* outI16 = static_cast<int16_t*>(audioData) + dstSampleOffset;
    uint32_t rng = rtDitherState_;
    constexpr float kDitherScale = 1.0f / 65536.0f; // +-0.5 LSB TPDF dither at 16-bit
    for (size_t i = 0; i < sampleCount; ++i) {
        // Fast lock-free xorshift32 TPDF dither (zero allocation, zero branch)
        rng ^= rng << 13;
        rng ^= rng >> 17;
        rng ^= rng << 5;
        const float r1 = static_cast<float>(rng & 0xFFFFu);
        rng ^= rng << 13;
        rng ^= rng >> 17;
        rng ^= rng << 5;
        const float r2 = static_cast<float>(rng & 0xFFFFu);
        const float dither = (r1 - r2) * kDitherScale;

        const float scaled = rtFloatScratch_[i] * 32767.0f + dither;
        const int32_t q = static_cast<int32_t>(std::lrintf(scaled));
        outI16[i] = static_cast<int16_t>(std::clamp<int32_t>(q, -32768, 32767));
    }
    rtDitherState_ = rng;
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

    const bool useInt16 =
        (activeFormat_.load(std::memory_order_relaxed) == static_cast<int32_t>(oboe::AudioFormat::I16));
    const int32_t sr = (audioStream != nullptr && audioStream->getSampleRate() > 0)
        ? audioStream->getSampleRate()
        : activeSampleRate_.load(std::memory_order_relaxed);

    const bool playing = clock_.isPlaying();
    const bool pauseFading = pauseFadeRequested_.load(std::memory_order_acquire);

    const uint64_t fadeGen = fadeTriggerGeneration_.load(std::memory_order_acquire);
    if (fadeGen != rtObservedFadeGen_) {
        rtObservedFadeGen_ = fadeGen;
        rtSrcAvailFrames_ = 0;
        rtSrcPhase_ = 0.0;
        rtSeekFadingDown_ = false;
        if (playing && !pauseFading) {
            currentRampGain_ = 0.0f;
        }
    }

    if (seekFadeRequested_.exchange(false, std::memory_order_acq_rel)) {
        // Begin smooth ~3 ms fade-down instead of abruptly snapping currentRampGain_ to 0.0f.
        if (currentRampGain_ > 0.001f) {
            rtSeekFadingDown_ = true;
        } else {
            rtSrcAvailFrames_ = 0;
            rtSrcPhase_ = 0.0;
        }
    }

    const float targetDuck = duckGain_.load(std::memory_order_acquire);
    const float duckAlpha = rtDuckAlpha_;
    const float rampStep = rtRampStep_;
    const float seekDownStep = rtSeekDownStep_;
    const bool activelyPlaying = playing && !pauseFading;

    float env = currentRampGain_;
    float smoothedDuck = rtSmoothedDuck_;

    int32_t frameOffset = 0;
    while (frameOffset < numFrames) {
        const int32_t chunkFrames = std::min<int32_t>(numFrames - frameOffset, kMaxRtCallbackFrames);
        const size_t chunkSamples = static_cast<size_t>(chunkFrames) * kChannels;

        if (activelyPlaying || env > 0.0001f) {
            pullResampled48kToActiveRateRt(rtFloatScratch_.data(), chunkFrames, sr);

            for (int32_t f = 0; f < chunkFrames; ++f) {
                smoothedDuck += (targetDuck - smoothedDuck) * duckAlpha;

                if (rtSeekFadingDown_) {
                    env = std::max(0.0f, env - seekDownStep);
                    if (env <= 0.0001f) {
                        env = 0.0f;
                        rtSeekFadingDown_ = false;
                        rtSrcAvailFrames_ = 0;
                        rtSrcPhase_ = 0.0;
                    }
                } else {
                    const float targetGain = activelyPlaying ? 1.0f : 0.0f;
                    if (env < targetGain) {
                        env = std::min(targetGain, env + rampStep);
                    } else if (env > targetGain) {
                        env = std::max(targetGain, env - rampStep);
                    }
                }

                // NativeAudioMixerPipeline already applies shared NativeBrickwallLimiter (-0.3 dBFS);
                // multiplying by env * smoothedDuck (both <= 1.0f) stays strictly below ceiling.
                const float g = env * smoothedDuck;
                const size_t idx = static_cast<size_t>(f) * kChannels;
                const float l = rtFloatScratch_[idx] * g;
                const float r = rtFloatScratch_[idx + 1] * g;
                rtFloatScratch_[idx] = std::isfinite(l)
                    ? std::clamp(l, -kOutputSafetyCeiling, kOutputSafetyCeiling)
                    : 0.0f;
                rtFloatScratch_[idx + 1] = std::isfinite(r)
                    ? std::clamp(r, -kOutputSafetyCeiling, kOutputSafetyCeiling)
                    : 0.0f;
            }
        } else {
            std::memset(rtFloatScratch_.data(), 0, chunkSamples * sizeof(float));
            // Keep duck smoother tracking even while paused so resume has no sudden step.
            smoothedDuck += (targetDuck - smoothedDuck) * std::min(1.0f, duckAlpha * static_cast<float>(chunkFrames));
        }

        writeFloatScratchToOutputRt(audioData, frameOffset, chunkFrames, useInt16);
        frameOffset += chunkFrames;
    }

    currentRampGain_ = env;
    rtSmoothedDuck_ = smoothedDuck;
    rtRampGainSnapshot_.store(env, std::memory_order_release);
    rtWasPlaying_ = playing;

    if (audioStream != nullptr) {
        // 1. Lock-free adaptive xRun monitoring (flag off-RT worker without blocking or syscalls)
        if (rtXRunCooldownCallbacks_ > 0) {
            --rtXRunCooldownCallbacks_;
        }
        const auto xrunRes = audioStream->getXRunCount();
        if (xrunRes) {
            const int32_t xruns = xrunRes.value();
            if (xruns > rtLastXRunCount_) {
                rtLastXRunCount_ = xruns;
                if (rtXRunCooldownCallbacks_ <= 0 &&
                    activeBufferFrames_.load(std::memory_order_relaxed) <
                        maxTargetBufferFrames_.load(std::memory_order_relaxed)) {
                    pendingBufferExpand_.store(true, std::memory_order_release);
                    rtXRunCooldownCallbacks_ = kXRunExpandCooldownCallbacks;
                }
            }
        }

        // 2. Lock-free Bluetooth/HAL latency polling every 10 callbacks (5-sample median + slow EMA)
        if (playing && !pauseFading) {
            if ((++rtLatencyPollCounter_ % kLatencyPollIntervalCallbacks) == 0 &&
                activeAudioApi_.load(std::memory_order_relaxed) == static_cast<int32_t>(oboe::AudioApi::AAudio)) {
                const auto latRes = audioStream->calculateLatencyMillis();
                if (latRes) {
                    const int64_t smoothedUs = latencySmoother_.pushSampleMs(latRes.value());
                    clock_.setOutputLatencyUs(smoothedUs);
                }
            }
            clock_.onAudioCallbackRendered(numFrames, sr > 0 ? sr : kSampleRate, 0);
        }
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
        "Oboe stream closed with %s; scheduling async exponential-backoff reopen",
        oboe::convertToText(error)
    );

    pendingReopen_.store(true, std::memory_order_release);
    controlWorkerCv_.notify_one();
}

} // namespace flowcut
