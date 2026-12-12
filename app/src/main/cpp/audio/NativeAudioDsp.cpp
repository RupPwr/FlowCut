#include "audio/NativeAudioDsp.h"
#include "audio/NativeAudioLimiter.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace flowcut {
namespace {

constexpr double kTwoPiD = 6.28318530717958647692;
constexpr float kDenormalGuard = 1e-24f;

// 5-Band EQ canonical center frequencies (Hz)
constexpr std::array<double, NativeAudioDspConfig::kEqBandCount> kEqFreqHz = {
    60.0, 230.0, 910.0, 3600.0, 12000.0
};

// Pitch shift ratios: Chipmunk = +6 semitones (2^(6/12)), Deep = -5 semitones (2^(-5/12))
constexpr float kChipmunkPitchRatio = 1.41421356f;
constexpr float kDeepPitchRatio = 0.74915354f;

inline float sanitizeSample(float x) noexcept {
    if (!std::isfinite(x)) return 0.0f;
    if (std::fabs(x) < kDenormalGuard) return 0.0f;
    return x;
}

inline float dbToLinear(float db) noexcept {
    return std::pow(10.0f, db / 20.0f);
}

inline float linearToDb(float lin) noexcept {
    const float safe = std::max(lin, 1e-6f);
    return 20.0f * std::log10(safe);
}

// Init-once 1024-entry Hann & Sine lookup tables for zero-transcendental per-sample DSP (`H-7`).
constexpr int32_t kTrigLutSize = 1024;
constexpr int32_t kTrigLutMask = kTrigLutSize - 1;

struct DspTrigLuts {
    std::array<float, kTrigLutSize + 1> hann{};
    std::array<float, kTrigLutSize + 1> sine{};

    DspTrigLuts() noexcept {
        for (int32_t i = 0; i <= kTrigLutSize; ++i) {
            const double phase = static_cast<double>(i) / static_cast<double>(kTrigLutSize);
            hann[static_cast<size_t>(i)] = static_cast<float>(0.5 * (1.0 - std::cos(kTwoPiD * phase)));
            sine[static_cast<size_t>(i)] = static_cast<float>(std::sin(kTwoPiD * phase));
        }
    }
};

inline const DspTrigLuts& trigLuts() noexcept {
    static const DspTrigLuts kLuts;
    return kLuts;
}

inline float lookupHann(float phase01) noexcept {
    const float pos = std::clamp(phase01, 0.0f, 1.0f) * static_cast<float>(kTrigLutSize);
    const int32_t idx = static_cast<int32_t>(pos) & kTrigLutMask;
    const float frac = pos - std::floor(pos);
    const auto& tbl = trigLuts().hann;
    return tbl[static_cast<size_t>(idx)] +
           (tbl[static_cast<size_t>(idx + 1)] - tbl[static_cast<size_t>(idx)]) * frac;
}

inline float lookupSin(float phase01) noexcept {
    float p = phase01 - std::floor(phase01);
    if (p < 0.0f) p += 1.0f;
    const float pos = p * static_cast<float>(kTrigLutSize);
    const int32_t idx = static_cast<int32_t>(pos) & kTrigLutMask;
    const float frac = pos - std::floor(pos);
    const auto& tbl = trigLuts().sine;
    return tbl[static_cast<size_t>(idx)] +
           (tbl[static_cast<size_t>(idx + 1)] - tbl[static_cast<size_t>(idx)]) * frac;
}

void computeRbjPeaking(
    double freqHz,
    double q,
    double gainDb,
    double sampleRate,
    float& outB0,
    float& outB1,
    float& outB2,
    float& outA1,
    float& outA2
) noexcept {
    const double A = std::pow(10.0, gainDb / 40.0);
    const double w0 = kTwoPiD * freqHz / sampleRate;
    const double cosW0 = std::cos(w0);
    const double sinW0 = std::sin(w0);
    const double alpha = sinW0 / (2.0 * q);

    const double b0 = 1.0 + alpha * A;
    const double b1 = -2.0 * cosW0;
    const double b2 = 1.0 - alpha * A;
    const double a0 = 1.0 + alpha / A;
    const double a1 = -2.0 * cosW0;
    const double a2 = 1.0 - alpha / A;

    outB0 = static_cast<float>(b0 / a0);
    outB1 = static_cast<float>(b1 / a0);
    outB2 = static_cast<float>(b2 / a0);
    outA1 = static_cast<float>(a1 / a0);
    outA2 = static_cast<float>(a2 / a0);
}

void computeRbjLowShelf(
    double freqHz,
    double gainDb,
    double sampleRate,
    float& outB0,
    float& outB1,
    float& outB2,
    float& outA1,
    float& outA2
) noexcept {
    const double A = std::pow(10.0, gainDb / 40.0);
    const double w0 = kTwoPiD * freqHz / sampleRate;
    const double cosW0 = std::cos(w0);
    const double sinW0 = std::sin(w0);
    const double sqrtA = std::sqrt(A);
    // Shelf slope S = 1.0 -> alpha = sin(w0) / 2 * sqrt(2)
    const double alpha = sinW0 * 0.7071067811865476;
    const double twoSqrtAAlpha = 2.0 * sqrtA * alpha;

    const double b0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha);
    const double b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0);
    const double b2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha);
    const double a0 = (A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha;
    const double a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0);
    const double a2 = (A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha;

    outB0 = static_cast<float>(b0 / a0);
    outB1 = static_cast<float>(b1 / a0);
    outB2 = static_cast<float>(b2 / a0);
    outA1 = static_cast<float>(a1 / a0);
    outA2 = static_cast<float>(a2 / a0);
}

void computeRbjHighShelf(
    double freqHz,
    double gainDb,
    double sampleRate,
    float& outB0,
    float& outB1,
    float& outB2,
    float& outA1,
    float& outA2
) noexcept {
    const double A = std::pow(10.0, gainDb / 40.0);
    const double w0 = kTwoPiD * freqHz / sampleRate;
    const double cosW0 = std::cos(w0);
    const double sinW0 = std::sin(w0);
    const double sqrtA = std::sqrt(A);
    const double alpha = sinW0 * 0.7071067811865476;
    const double twoSqrtAAlpha = 2.0 * sqrtA * alpha;

    const double b0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha);
    const double b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0);
    const double b2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha);
    const double a0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha;
    const double a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0);
    const double a2 = (A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha;

    outB0 = static_cast<float>(b0 / a0);
    outB1 = static_cast<float>(b1 / a0);
    outB2 = static_cast<float>(b2 / a0);
    outA1 = static_cast<float>(a1 / a0);
    outA2 = static_cast<float>(a2 / a0);
}

void computeButterworthHpf(
    double freqHz,
    double sampleRate,
    float& outB0,
    float& outB1,
    float& outB2,
    float& outA1,
    float& outA2
) noexcept {
    const double w0 = kTwoPiD * freqHz / sampleRate;
    const double cosW0 = std::cos(w0);
    const double sinW0 = std::sin(w0);
    const double alpha = sinW0 / 1.4142135623730951; // Q = 1/sqrt(2)

    const double b0 = (1.0 + cosW0) * 0.5;
    const double b1 = -(1.0 + cosW0);
    const double b2 = (1.0 + cosW0) * 0.5;
    const double a0 = 1.0 + alpha;
    const double a1 = -2.0 * cosW0;
    const double a2 = 1.0 - alpha;

    outB0 = static_cast<float>(b0 / a0);
    outB1 = static_cast<float>(b1 / a0);
    outB2 = static_cast<float>(b2 / a0);
    outA1 = static_cast<float>(a1 / a0);
    outA2 = static_cast<float>(a2 / a0);
}

void computeButterworthLpf(
    double freqHz,
    double sampleRate,
    float& outB0,
    float& outB1,
    float& outB2,
    float& outA1,
    float& outA2
) noexcept {
    const double w0 = kTwoPiD * freqHz / sampleRate;
    const double cosW0 = std::cos(w0);
    const double sinW0 = std::sin(w0);
    const double alpha = sinW0 / 1.4142135623730951;

    const double b0 = (1.0 - cosW0) * 0.5;
    const double b1 = 1.0 - cosW0;
    const double b2 = (1.0 - cosW0) * 0.5;
    const double a0 = 1.0 + alpha;
    const double a1 = -2.0 * cosW0;
    const double a2 = 1.0 - alpha;

    outB0 = static_cast<float>(b0 / a0);
    outB1 = static_cast<float>(b1 / a0);
    outB2 = static_cast<float>(b2 / a0);
    outA1 = static_cast<float>(a1 / a0);
    outA2 = static_cast<float>(a2 / a0);
}

} // namespace

// =========================================================================
// NativeAudioDspConfig
// =========================================================================

void NativeAudioDspConfig::sanitize() noexcept {
    for (float& db : eqBandsDb) {
        if (!std::isfinite(db)) {
            db = 0.0f;
        } else {
            db = std::clamp(db, kMinEqDb, kMaxEqDb);
        }
    }
    if (voiceEffect < kVoiceEffectNone || voiceEffect > kVoiceEffectMax) {
        voiceEffect = kVoiceEffectNone;
    }
    if (!std::isfinite(noiseReduction)) {
        noiseReduction = 0.0f;
    } else {
        noiseReduction = std::clamp(noiseReduction, 0.0f, 1.0f);
    }
    if (!std::isfinite(duckAmount)) {
        duckAmount = 0.72f;
    } else {
        duckAmount = std::clamp(duckAmount, 0.0f, kMaxDuckAmount);
    }
}

bool NativeAudioDspConfig::isEqActive() const noexcept {
    for (float db : eqBandsDb) {
        if (std::fabs(db) >= 0.05f) return true;
    }
    return false;
}

bool NativeAudioDspConfig::isVoiceEffectActive() const noexcept {
    return voiceEffect > kVoiceEffectNone && voiceEffect <= kVoiceEffectMax;
}

bool NativeAudioDspConfig::isDenoiseActive() const noexcept {
    return noiseReduction > 0.001f;
}

bool NativeAudioDspConfig::isTrackDspBypassed() const noexcept {
    return !isEqActive() && !isVoiceEffectActive() && !isDenoiseActive();
}

// =========================================================================
// Volume Keyframe Evaluation
// =========================================================================

float evaluateAudioVolumeKeyframes(
    const std::vector<NativeAudioVolumeKeyframe>& keyframes,
    int64_t localUs,
    float fallbackVolume
) noexcept {
    if (keyframes.empty()) {
        return std::isfinite(fallbackVolume)
            ? std::clamp(fallbackVolume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
            : 1.0f;
    }
    if (keyframes.size() == 1) {
        const float v = keyframes[0].volume;
        return std::isfinite(v)
            ? std::clamp(v, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
            : 1.0f;
    }

    const double localMs = static_cast<double>(std::max<int64_t>(0, localUs)) * 0.001;
    if (localMs <= static_cast<double>(keyframes.front().localTimeMs)) {
        const float v = keyframes.front().volume;
        return std::isfinite(v)
            ? std::clamp(v, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
            : 1.0f;
    }
    if (localMs >= static_cast<double>(keyframes.back().localTimeMs)) {
        const float v = keyframes.back().volume;
        return std::isfinite(v)
            ? std::clamp(v, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
            : 1.0f;
    }

    // Binary search for the first keyframe with localTimeMs > localMs
    size_t lo = 0;
    size_t hi = keyframes.size() - 1;
    while (lo + 1 < hi) {
        const size_t mid = lo + (hi - lo) / 2;
        if (static_cast<double>(keyframes[mid].localTimeMs) <= localMs) {
            lo = mid;
        } else {
            hi = mid;
        }
    }

    const auto& kf0 = keyframes[lo];
    const auto& kf1 = keyframes[hi];
    const double span = static_cast<double>(kf1.localTimeMs - kf0.localTimeMs);
    if (span <= 1e-6) {
        const float v = kf1.volume;
        return std::isfinite(v)
            ? std::clamp(v, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
            : 1.0f;
    }
    const double t = std::clamp((localMs - static_cast<double>(kf0.localTimeMs)) / span, 0.0, 1.0);
    const float v0 = std::isfinite(kf0.volume)
        ? std::clamp(kf0.volume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
        : 1.0f;
    const float v1 = std::isfinite(kf1.volume)
        ? std::clamp(kf1.volume, audio_dsp::kMinSliderVolume, audio_dsp::kMaxSliderVolume)
        : 1.0f;
    return static_cast<float>(static_cast<double>(v0) + (static_cast<double>(v1) - static_cast<double>(v0)) * t);
}

// =========================================================================
// NativeTrackAudioDsp
// =========================================================================

NativeTrackAudioDsp::NativeTrackAudioDsp() {
    // Precompute constant envelope & gain smoother alphas once (zero exp() per block/sample).
    denoiseEnvAttackAlpha_ = 1.0f - std::exp(-1.0f / (0.005f * static_cast<float>(kSampleRate)));
    denoiseEnvReleaseAlpha_ = 1.0f - std::exp(-1.0f / (0.090f * static_cast<float>(kSampleRate)));
    denoiseGainAttackAlpha_ = denoiseEnvAttackAlpha_;
    denoiseGainReleaseAlpha_ = denoiseEnvReleaseAlpha_;
    denoiseGainLut_.fill(1.0f);
    updateRadioCoefficients();
}

void NativeTrackAudioDsp::ensureBuffersAllocated() {
    if (buffersPrepared_) return;

    pitchBufL_.assign(kPitchBufFrames, 0.0f);
    pitchBufR_.assign(kPitchBufFrames, 0.0f);

    robotCombL_.assign(kRobotCombFrames, 0.0f);
    robotCombR_.assign(kRobotCombFrames, 0.0f);

    echoBufL_.assign(kEchoDelayFrames, 0.0f);
    echoBufR_.assign(kEchoDelayFrames, 0.0f);

    // Classic Freeverb/Schroeder prime-like comb & allpass lengths scaled for 48 kHz
    constexpr std::array<int32_t, 4> kCombLensL = {1557, 1617, 1491, 1422};
    constexpr std::array<int32_t, 4> kCombLensR = {1580, 1640, 1514, 1445};
    constexpr std::array<int32_t, 2> kAllpassLensL = {225, 556};
    constexpr std::array<int32_t, 2> kAllpassLensR = {248, 579};

    for (size_t i = 0; i < 4; ++i) {
        hallCombsL_[i].allocate(kCombLensL[i]);
        hallCombsR_[i].allocate(kCombLensR[i]);
    }
    for (size_t i = 0; i < 2; ++i) {
        hallAllpassL_[i].allocate(kAllpassLensL[i]);
        hallAllpassR_[i].allocate(kAllpassLensR[i]);
    }

    buffersPrepared_ = true;
}

void NativeTrackAudioDsp::configure(const NativeAudioDspConfig& config) {
    NativeAudioDspConfig clean = config;
    clean.sanitize();

    const bool voiceChanged = (clean.voiceEffect != config_.voiceEffect);
    config_ = clean;

    if (config_.isTrackDspBypassed()) {
        eqActiveCached_ = false;
        return;
    }

    // Pre-allocate delay lines once off the audio callback thread.
    ensureBuffersAllocated();
    updateEqCoefficients();
    updateDenoiseCoefficients();

    if (voiceChanged) {
        // Flush effect delay lines cleanly when switching voice effects to prevent bleed.
        std::fill(pitchBufL_.begin(), pitchBufL_.end(), 0.0f);
        std::fill(pitchBufR_.begin(), pitchBufR_.end(), 0.0f);
        pitchWritePos_ = 0;
        pitchPhase_ = 0.0f;

        std::fill(robotCombL_.begin(), robotCombL_.end(), 0.0f);
        std::fill(robotCombR_.begin(), robotCombR_.end(), 0.0f);
        robotCombPos_ = 0;
        robotOscPhase_ = 0.0f;

        std::fill(echoBufL_.begin(), echoBufL_.end(), 0.0f);
        std::fill(echoBufR_.begin(), echoBufR_.end(), 0.0f);
        echoPos_ = 0;

        radioHpf_.reset();
        radioLpf_.reset();

        for (auto& c : hallCombsL_) c.reset();
        for (auto& c : hallCombsR_) c.reset();
        for (auto& a : hallAllpassL_) a.reset();
        for (auto& a : hallAllpassR_) a.reset();
    }
}

void NativeTrackAudioDsp::resetState() noexcept {
    for (auto& f : eqFilters_) f.reset();
    denoiseHpf_.reset();
    denoiseEnv_ = 0.0f;
    denoiseGain_ = 1.0f;
    denoiseHoldCounter_ = 0;

    radioHpf_.reset();
    radioLpf_.reset();

    if (buffersPrepared_) {
        std::fill(pitchBufL_.begin(), pitchBufL_.end(), 0.0f);
        std::fill(pitchBufR_.begin(), pitchBufR_.end(), 0.0f);
        pitchWritePos_ = 0;
        pitchPhase_ = 0.0f;

        std::fill(robotCombL_.begin(), robotCombL_.end(), 0.0f);
        std::fill(robotCombR_.begin(), robotCombR_.end(), 0.0f);
        robotCombPos_ = 0;
        robotOscPhase_ = 0.0f;

        std::fill(echoBufL_.begin(), echoBufL_.end(), 0.0f);
        std::fill(echoBufR_.begin(), echoBufR_.end(), 0.0f);
        echoPos_ = 0;

        for (auto& c : hallCombsL_) c.reset();
        for (auto& c : hallCombsR_) c.reset();
        for (auto& a : hallAllpassL_) a.reset();
        for (auto& a : hallAllpassR_) a.reset();
    }
}

void NativeTrackAudioDsp::updateEqCoefficients() noexcept {
    bool anyActive = false;
    for (size_t i = 0; i < static_cast<size_t>(NativeAudioDspConfig::kEqBandCount); ++i) {
        const float targetDb = config_.eqBandsDb[i];
        const bool bandActive = std::fabs(targetDb) >= 0.05f;
        anyActive = anyActive || bandActive;

        if (std::fabs(targetDb - cachedEqDb_[i]) < 1e-4f && eqFilters_[i].active == bandActive) {
            continue;
        }
        cachedEqDb_[i] = targetDb;
        const bool wasActive = eqFilters_[i].active;
        eqFilters_[i].active = bandActive;
        if (!bandActive) {
            eqFilters_[i].setTargetCoefficients(1.0f, 0.0f, 0.0f, 0.0f, 0.0f, wasActive ? kEqSlewSamples : 0);
            continue;
        }
        float nb0 = 1.0f, nb1 = 0.0f, nb2 = 0.0f, na1 = 0.0f, na2 = 0.0f;
        if (i == 0) {
            computeRbjLowShelf(kEqFreqHz[i], targetDb, kSampleRate, nb0, nb1, nb2, na1, na2);
        } else if (i == 4) {
            computeRbjHighShelf(kEqFreqHz[i], targetDb, kSampleRate, nb0, nb1, nb2, na1, na2);
        } else {
            computeRbjPeaking(kEqFreqHz[i], 1.0, targetDb, kSampleRate, nb0, nb1, nb2, na1, na2);
        }
        eqFilters_[i].setTargetCoefficients(nb0, nb1, nb2, na1, na2, kEqSlewSamples);
    }
    eqActiveCached_ = anyActive;
}

void NativeTrackAudioDsp::updateDenoiseCoefficients() noexcept {
    if (std::fabs(config_.noiseReduction - cachedNoiseReduction_) < 1e-4f) {
        return;
    }
    cachedNoiseReduction_ = config_.noiseReduction;
    if (config_.noiseReduction <= 0.001f) {
        denoiseHpf_.active = false;
        denoiseGainLut_.fill(1.0f);
        return;
    }
    const float nr = config_.noiseReduction;
    // High-pass rumble filter smoothly scaled 85 Hz .. 110 Hz
    const double hpfHz = 85.0 + 25.0 * static_cast<double>(nr);
    float nb0 = 1.0f, nb1 = 0.0f, nb2 = 0.0f, na1 = 0.0f, na2 = 0.0f;
    computeButterworthHpf(hpfHz, kSampleRate, nb0, nb1, nb2, na1, na2);
    denoiseHpf_.setTargetCoefficients(nb0, nb1, nb2, na1, na2, kEqSlewSamples);
    denoiseHpf_.active = true;

    // Precompute linear-amplitude downward-expander LUT so processDenoise() has ZERO log10/pow/exp.
    const float thresholdDb = -48.0f + 24.0f * nr;
    const float halfKneeDb = 3.0f;
    const float expansionSlope = 0.75f * nr;
    const float minGainDb = -26.0f * nr;
    denoiseKneeTopLinear_ = std::max(1e-6f, dbToLinear(thresholdDb + halfKneeDb));
    denoiseInvKneeTopLinear_ = 1.0f / denoiseKneeTopLinear_;

    for (int32_t i = 0; i <= kDenoiseLutSize; ++i) {
        const float u = static_cast<float>(i) / static_cast<float>(kDenoiseLutSize);
        if (i == kDenoiseLutSize) {
            denoiseGainLut_[static_cast<size_t>(i)] = 1.0f;
            continue;
        }
        const float envLin = u * denoiseKneeTopLinear_;
        const float envDb = linearToDb(envLin);
        float gainReductionDb = 0.0f;
        if (envDb <= thresholdDb - halfKneeDb) {
            gainReductionDb = (envDb - thresholdDb) * expansionSlope;
        } else if (envDb < thresholdDb + halfKneeDb) {
            const float belowTop = (thresholdDb + halfKneeDb) - envDb;
            gainReductionDb = -(belowTop * belowTop) * expansionSlope / (4.0f * halfKneeDb);
        }
        gainReductionDb = std::clamp(gainReductionDb, minGainDb, 0.0f);
        denoiseGainLut_[static_cast<size_t>(i)] = dbToLinear(gainReductionDb);
    }
}

void NativeTrackAudioDsp::updateRadioCoefficients() noexcept {
    float nb0 = 1.0f, nb1 = 0.0f, nb2 = 0.0f, na1 = 0.0f, na2 = 0.0f;
    computeButterworthHpf(300.0, kSampleRate, nb0, nb1, nb2, na1, na2);
    radioHpf_.setTargetCoefficients(nb0, nb1, nb2, na1, na2, 0);
    radioHpf_.active = true;
    computeButterworthLpf(3200.0, kSampleRate, nb0, nb1, nb2, na1, na2);
    radioLpf_.setTargetCoefficients(nb0, nb1, nb2, na1, na2, 0);
    radioLpf_.active = true;
}

void NativeTrackAudioDsp::processBlock(float* interleavedStereo, int32_t frameCount) noexcept {
    if (interleavedStereo == nullptr || frameCount <= 0 || config_.isTrackDspBypassed()) {
        return;
    }

    // 1. Non-AI DSP Noise Reduction (runs first on raw signal before EQ/FX boost)
    if (config_.isDenoiseActive()) {
        processDenoise(interleavedStereo, frameCount);
    }

    // 2. 5-Band RBJ Equalizer
    if (eqActiveCached_) {
        processEq(interleavedStereo, frameCount);
    }

    // 3. Duration-Preserving Voice Effect
    switch (config_.voiceEffect) {
        case NativeAudioDspConfig::kVoiceEffectChipmunk:
            processPitchShift(interleavedStereo, frameCount, kChipmunkPitchRatio);
            break;
        case NativeAudioDspConfig::kVoiceEffectDeep:
            processPitchShift(interleavedStereo, frameCount, kDeepPitchRatio);
            break;
        case NativeAudioDspConfig::kVoiceEffectRobot:
            processRobot(interleavedStereo, frameCount);
            break;
        case NativeAudioDspConfig::kVoiceEffectEcho:
            processEcho(interleavedStereo, frameCount);
            break;
        case NativeAudioDspConfig::kVoiceEffectRadio:
            processRadio(interleavedStereo, frameCount);
            break;
        case NativeAudioDspConfig::kVoiceEffectHall:
            processHall(interleavedStereo, frameCount);
            break;
        case NativeAudioDspConfig::kVoiceEffectNone:
        default:
            break;
    }
}

void NativeTrackAudioDsp::processDenoise(float* interleavedStereo, int32_t frameCount) noexcept {
    // ZERO log10 / pow / exp per block or per sample: uses precomputed alphas + 256-entry LUT (`H-7`).
    const float envAttackAlpha = denoiseEnvAttackAlpha_;
    const float envReleaseAlpha = denoiseEnvReleaseAlpha_;
    const float gainAttackAlpha = denoiseGainAttackAlpha_;
    const float gainReleaseAlpha = denoiseGainReleaseAlpha_;
    const float kneeTopLin = denoiseKneeTopLinear_;
    const float invKneeTopLin = denoiseInvKneeTopLinear_;
    constexpr int32_t kHoldFrames = 1440; // 30 ms @ 48 kHz
    constexpr float kLutScale = static_cast<float>(kDenoiseLutSize);

    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        float l = sanitizeSample(interleavedStereo[idx]);
        float r = sanitizeSample(interleavedStereo[idx + 1]);

        // Stage A: 2nd-order Butterworth High-Pass Filter (85..110 Hz rumble removal)
        if (denoiseHpf_.active) {
            denoiseHpf_.process(l, r);
        }

        // Stage B: Stereo-linked envelope follower with hold + O(1) LUT downward expander
        const float linkedAbs = std::max(std::fabs(l), std::fabs(r));
        if (linkedAbs > denoiseEnv_) {
            denoiseEnv_ += (linkedAbs - denoiseEnv_) * envAttackAlpha;
        } else {
            denoiseEnv_ += (linkedAbs - denoiseEnv_) * envReleaseAlpha;
        }

        float targetGain = 1.0f;
        if (denoiseEnv_ >= kneeTopLin) {
            denoiseHoldCounter_ = kHoldFrames;
            targetGain = 1.0f;
        } else if (denoiseHoldCounter_ > 0) {
            --denoiseHoldCounter_;
            targetGain = 1.0f;
        } else {
            const float pos = std::clamp(denoiseEnv_ * invKneeTopLin, 0.0f, 1.0f) * kLutScale;
            const int32_t lutIdx = std::min<int32_t>(static_cast<int32_t>(pos), kDenoiseLutSize - 1);
            const float frac = pos - static_cast<float>(lutIdx);
            const float g0 = denoiseGainLut_[static_cast<size_t>(lutIdx)];
            const float g1 = denoiseGainLut_[static_cast<size_t>(lutIdx + 1)];
            targetGain = g0 + (g1 - g0) * frac;
        }

        const float smoothAlpha = (targetGain > denoiseGain_) ? gainAttackAlpha : gainReleaseAlpha;
        denoiseGain_ += (targetGain - denoiseGain_) * smoothAlpha;

        interleavedStereo[idx] = sanitizeSample(l * denoiseGain_);
        interleavedStereo[idx + 1] = sanitizeSample(r * denoiseGain_);
    }
}

void NativeTrackAudioDsp::processEq(float* interleavedStereo, int32_t frameCount) noexcept {
    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        float l = sanitizeSample(interleavedStereo[idx]);
        float r = sanitizeSample(interleavedStereo[idx + 1]);

        for (auto& band : eqFilters_) {
            if (band.active) {
                band.process(l, r);
            }
        }

        interleavedStereo[idx] = sanitizeSample(l);
        interleavedStereo[idx + 1] = sanitizeSample(r);
    }
}

void NativeTrackAudioDsp::processPitchShift(
    float* interleavedStereo,
    int32_t frameCount,
    float pitchRatio
) noexcept {
    if (!buffersPrepared_) return;

    const float windowF = static_cast<float>(kPitchWindowFrames);
    const float phaseInc = std::fabs(1.0f - pitchRatio) / windowF;
    const bool shiftUp = (pitchRatio > 1.0f);

    auto readTap = [&](float delayFrames, float& outL, float& outR) noexcept {
        // Keep a >= 2-sample safety margin behind write cursor
        const float safeDelay = std::clamp(delayFrames, 2.0f, static_cast<float>(kPitchBufFrames - 4));
        float readPos = static_cast<float>(pitchWritePos_) - safeDelay;
        while (readPos < 0.0f) readPos += static_cast<float>(kPitchBufFrames);
        const int32_t idx0 = static_cast<int32_t>(readPos) & kPitchBufMask;
        const int32_t idx1 = (idx0 + 1) & kPitchBufMask;
        const float frac = readPos - std::floor(readPos);

        outL = pitchBufL_[static_cast<size_t>(idx0)] * (1.0f - frac) +
               pitchBufL_[static_cast<size_t>(idx1)] * frac;
        outR = pitchBufR_[static_cast<size_t>(idx0)] * (1.0f - frac) +
               pitchBufR_[static_cast<size_t>(idx1)] * frac;
    };

    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        const float inL = sanitizeSample(interleavedStereo[idx]);
        const float inR = sanitizeSample(interleavedStereo[idx + 1]);

        pitchBufL_[static_cast<size_t>(pitchWritePos_)] = inL;
        pitchBufR_[static_cast<size_t>(pitchWritePos_)] = inR;

        const float p0 = pitchPhase_;
        float p1 = p0 + 0.5f;
        if (p1 >= 1.0f) p1 -= 1.0f;

        // Shift up: read delay shrinks (advances faster than write). Shift down: read delay grows.
        const float d0 = (shiftUp ? (1.0f - p0) : p0) * windowF + 4.0f;
        const float d1 = (shiftUp ? (1.0f - p1) : p1) * windowF + 4.0f;

        // Precomputed 1024-entry Hann LUT dual-tap crossfade (w0 + w1 == 1.0 identically, zero cos())
        const float w0 = lookupHann(p0);
        const float w1 = 1.0f - w0;

        float tap0L = 0.0f, tap0R = 0.0f;
        float tap1L = 0.0f, tap1R = 0.0f;
        readTap(d0, tap0L, tap0R);
        readTap(d1, tap1L, tap1R);

        interleavedStereo[idx] = sanitizeSample(tap0L * w0 + tap1L * w1);
        interleavedStereo[idx + 1] = sanitizeSample(tap0R * w0 + tap1R * w1);

        pitchWritePos_ = (pitchWritePos_ + 1) & kPitchBufMask;
        pitchPhase_ += phaseInc;
        if (pitchPhase_ >= 1.0f) {
            pitchPhase_ -= std::floor(pitchPhase_);
        }
    }
}

void NativeTrackAudioDsp::processRobot(float* interleavedStereo, int32_t frameCount) noexcept {
    if (!buffersPrepared_) return;

    constexpr float kCarrierInc = 55.0f / static_cast<float>(kSampleRate);
    constexpr float kCombFeedback = 0.45f;

    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        const float inL = sanitizeSample(interleavedStereo[idx]);
        const float inR = sanitizeSample(interleavedStereo[idx + 1]);

        const float carrier = lookupSin(robotOscPhase_);
        robotOscPhase_ += kCarrierInc;
        if (robotOscPhase_ >= 1.0f) robotOscPhase_ -= 1.0f;

        // Ring modulation blended with dry for speech intelligibility
        const float ringL = inL * carrier * 0.65f + inL * 0.35f;
        const float ringR = inR * carrier * 0.65f + inR * 0.35f;

        // 11 ms metallic comb resonator
        const size_t pos = static_cast<size_t>(robotCombPos_);
        const float delayedL = robotCombL_[pos];
        const float delayedR = robotCombR_[pos];
        const float combL = ringL + delayedL * kCombFeedback;
        const float combR = ringR + delayedR * kCombFeedback;
        robotCombL_[pos] = sanitizeSample(combL);
        robotCombR_[pos] = sanitizeSample(combR);

        if (++robotCombPos_ >= kRobotCombFrames) robotCombPos_ = 0;

        interleavedStereo[idx] = sanitizeSample(ringL * 0.55f + delayedL * 0.45f);
        interleavedStereo[idx + 1] = sanitizeSample(ringR * 0.55f + delayedR * 0.45f);
    }
}

void NativeTrackAudioDsp::processEcho(float* interleavedStereo, int32_t frameCount) noexcept {
    if (!buffersPrepared_) return;

    constexpr float kFeedback = 0.35f;
    constexpr float kWetMix = 0.35f;

    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        const float inL = sanitizeSample(interleavedStereo[idx]);
        const float inR = sanitizeSample(interleavedStereo[idx + 1]);

        const size_t pos = static_cast<size_t>(echoPos_);
        const float delayedL = echoBufL_[pos];
        const float delayedR = echoBufR_[pos];

        echoBufL_[pos] = sanitizeSample(inL + delayedL * kFeedback);
        echoBufR_[pos] = sanitizeSample(inR + delayedR * kFeedback);

        if (++echoPos_ >= kEchoDelayFrames) echoPos_ = 0;

        interleavedStereo[idx] = sanitizeSample(inL + delayedL * kWetMix);
        interleavedStereo[idx + 1] = sanitizeSample(inR + delayedR * kWetMix);
    }
}

void NativeTrackAudioDsp::processRadio(float* interleavedStereo, int32_t frameCount) noexcept {
    constexpr float kDrive = 1.8f;
    // Compensate tanh(1.8) ceiling (~0.9468) slightly for consistent loudness
    const float normInv = 1.0f / std::tanh(kDrive);

    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        float l = sanitizeSample(interleavedStereo[idx]);
        float r = sanitizeSample(interleavedStereo[idx + 1]);

        radioHpf_.process(l, r);
        radioLpf_.process(l, r);

        l = std::tanh(l * kDrive) * normInv;
        r = std::tanh(r * kDrive) * normInv;

        interleavedStereo[idx] = sanitizeSample(l);
        interleavedStereo[idx + 1] = sanitizeSample(r);
    }
}

void NativeTrackAudioDsp::processHall(float* interleavedStereo, int32_t frameCount) noexcept {
    if (!buffersPrepared_) return;

    constexpr float kCombFeedback = 0.76f;
    constexpr float kDamp1 = 0.25f;
    constexpr float kDamp2 = 1.0f - kDamp1;
    constexpr float kAllpassFeedback = 0.5f;
    constexpr float kInputGain = 0.22f;
    constexpr float kDryMix = 0.76f;
    constexpr float kWetMix = 0.28f;

    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        const float inL = sanitizeSample(interleavedStereo[idx]);
        const float inR = sanitizeSample(interleavedStereo[idx + 1]);

        const float monoIn = (inL + inR) * 0.5f * kInputGain;

        float wetL = 0.0f;
        float wetR = 0.0f;
        for (size_t c = 0; c < 4; ++c) {
            wetL += hallCombsL_[c].process(monoIn, kCombFeedback, kDamp1, kDamp2);
            wetR += hallCombsR_[c].process(monoIn, kCombFeedback, kDamp1, kDamp2);
        }
        for (size_t a = 0; a < 2; ++a) {
            wetL = hallAllpassL_[a].process(wetL, kAllpassFeedback);
            wetR = hallAllpassR_[a].process(wetR, kAllpassFeedback);
        }

        interleavedStereo[idx] = sanitizeSample(inL * kDryMix + wetL * kWetMix);
        interleavedStereo[idx + 1] = sanitizeSample(inR * kDryMix + wetR * kWetMix);
    }
}

// =========================================================================
// NativeSidechainDucker
// =========================================================================

NativeSidechainDucker::NativeSidechainDucker() noexcept {
    // 15 ms RMS window for stable speech energy detection
    rmsAlpha_ = 1.0f - std::exp(-1.0f / (0.015f * static_cast<float>(kSampleRate)));
    // 35 ms attack (duck quickly when voice enters), 320 ms release (smooth recovery on pause)
    attackAlpha_ = 1.0f - std::exp(-1.0f / (0.035f * static_cast<float>(kSampleRate)));
    releaseAlpha_ = 1.0f - std::exp(-1.0f / (0.320f * static_cast<float>(kSampleRate)));
}

void NativeSidechainDucker::reset() noexcept {
    rmsSqState_ = 0.0f;
    duckActivity_ = 0.0f;
}

void NativeSidechainDucker::analyzeForeground(
    const float* foregroundInterleavedStereo,
    int32_t frameCount,
    float* outActivity
) noexcept {
    if (foregroundInterleavedStereo == nullptr || outActivity == nullptr || frameCount <= 0) {
        return;
    }

    constexpr float kThreshSq = kSpeechThresholdLinear * kSpeechThresholdLinear;

    for (int32_t f = 0; f < frameCount; ++f) {
        const size_t idx = static_cast<size_t>(f) * 2;
        const float l = sanitizeSample(foregroundInterleavedStereo[idx]);
        const float r = sanitizeSample(foregroundInterleavedStereo[idx + 1]);
        const float energy = 0.5f * (l * l + r * r);

        rmsSqState_ += (energy - rmsSqState_) * rmsAlpha_;
        if (rmsSqState_ < kDenormalGuard) rmsSqState_ = 0.0f;

        // Smooth speech activity ramp above -32 dBFS (fully active ~6 dB above threshold)
        float targetActivity = 0.0f;
        if (rmsSqState_ > kThreshSq) {
            const float rms = std::sqrt(rmsSqState_);
            targetActivity = std::clamp(
                (rms - kSpeechThresholdLinear) / (kSpeechThresholdLinear * 1.5f),
                0.0f,
                1.0f
            );
        }

        const float alpha = (targetActivity > duckActivity_) ? attackAlpha_ : releaseAlpha_;
        duckActivity_ += (targetActivity - duckActivity_) * alpha;
        if (duckActivity_ < 1e-6f) duckActivity_ = 0.0f;
        outActivity[f] = std::clamp(duckActivity_, 0.0f, 1.0f);
    }
}

} // namespace flowcut
