#pragma once

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#include "audio/NativeAudioDsp.h"
#include "audio/NativeAudioLimiter.h"
#include "audio/NativeAudioRingBuffer.h"
#include "audio/NativeAudioTrackDecoder.h"
#include "audio/NativeMasterClock.h"
#include "core/NativeSharedFd.h"
#include "core/NativeTimelineSnapshot.h"

namespace flowcut {

/**
 * Unlimited multi-track native FFmpeg (`libswresample`) audio mixing pipeline.
 *
 * Architecture:
 *  - Removes the legacy 5-track cap: accepts any number of simultaneous tracks (Main clip audio,
 *    PiP video audio, and dedicated `LayerType.AUDIO` overlay tracks).
 *  - Lazily activates FFmpeg decoders only for tracks overlapping `[mixCursorUs, mixCursorUs + 1.5s]`
 *    and evicts decoders once behind the playhead to bound FDs and memory on large timelines.
 *  - Supports zero-teardown incremental parameter updates (`updateTrackParams`) so dragging volume,
 *    fade, EQ, Voice FX, Denoise, or Auto-Duck sliders NEVER closes/reopens FFmpeg decoders or
 *    flushes the ring buffer.
 *  - Applies transparent look-ahead brickwall limiting (`NativeBrickwallLimiter`: unity below
 *    -1.0 dBFS, true ceiling -0.3 dBFS) identically in both live preview and offline export.
 *  - Pre-mixes all overlapping tracks into ONE lock-free SPSC `NativeAudioRingBuffer` (`masterMixBuffer_`)
 *    at 48,000 Hz stereo float32 PCM so `NativeOboeMixer::onAudioReady` remains strictly lock-free,
 *    zero-allocation, and O(numFrames) regardless of total track count.
 */
class NativeAudioMixerPipeline {
public:
    static constexpr int32_t kOutputSampleRate = NativeAudioTrackDecoder::kOutputSampleRate; // 48000
    static constexpr int32_t kOutputChannels = NativeAudioTrackDecoder::kOutputChannels;     // 2
    static constexpr int32_t kMixChunkFrames = 240;                                          // 5 ms @ 48 kHz

    explicit NativeAudioMixerPipeline(NativeMasterClock& clock);
    ~NativeAudioMixerPipeline();

    NativeAudioMixerPipeline(const NativeAudioMixerPipeline&) = delete;
    NativeAudioMixerPipeline& operator=(const NativeAudioMixerPipeline&) = delete;

    /**
     * Replaces the full timeline audio track list (unlimited count). Duplicates each caller FD
     * via `::dup(fd)` so caller FD lifecycle is never disturbed. Starts background worker if needed.
     */
    bool configureTracks(const std::vector<NativeAudioTrackSpec>& specs);

    /**
     * Zero-teardown incremental audio parameter update (`H-1`): updates volume, mute, fades,
     * DSP config, volume keyframes, and animation in-place on existing live decoders WITHOUT
     * duping FDs, tearing down FFmpeg decoders, or flushing the ring buffer.
     *
     * Returns `false` if track count or `itemId`s do not match the currently configured tracks
     * (caller should fall back to `configureTracks()`).
     */
    bool updateTrackParams(const std::vector<NativeAudioTrackSpec>& updatedParams);

    /**
     * Updates active main-track transition overlap windows for synchronized equal-power audio
     * crossfades (`cos(p*PI/2)` outgoing, `sin(p*PI/2)` incoming) with zero Oboe-thread locking.
     */
    void setTransitions(const std::vector<NativeTransitionItem>& transitions);

    /**
     * Deterministic offline export configuration (NO Oboe, NO background worker thread).
     * Duplicates caller FDs via `::dup(fd)` and installs tracks + transition crossfades immediately.
     */
    bool configureTracksOffline(
        const std::vector<NativeAudioTrackSpec>& specs,
        const std::vector<NativeTransitionItem>& transitions
    );

    /**
     * Attaches piecewise `NativeTimeMap` (speed ramps + freeze-frame silence) and `NativeAnimationSpec`
     * (`AUDIO_IN/OUT/LOOP`) from the active `NativeTimelineSnapshot` onto staged `NativeAudioTrackSpec`s
     * for both real-time preview and deterministic offline export (deterministic `itemId` matching first,
     * with tuple fallback only when `itemId` is empty).
     */
    static void attachSnapshotMetadata(
        std::vector<NativeAudioTrackSpec>& specs,
        const NativeTimelineSnapshot& snapshot
    );

    /**
     * Synchronously mixes [frameCount] stereo float32 frames starting at [startTimelineUs] into
     * [outInterleavedStereo] (length >= frameCount * 2) in exact 5 ms (`kMixChunkFrames`) sub-blocks
     * matching real-time preview granularity, using identical FFmpeg decode, libswresample 48kHz,
     * fade-in/out, WSOLA speed, equal-power transition crossfade, and `NativeBrickwallLimiter` math.
     */
    void renderOfflineFrames(
        int64_t startTimelineUs,
        float* outInterleavedStereo,
        int32_t frameCount
    );

    /** Signals a seek flush (silences stale pre-seek audio) and wakes the mixer worker immediately. */
    void notifySeekOrWake();

    /** Wakes the mixer worker on play/resume/rate change WITHOUT flushing pre-rolled paused audio. */
    void notifyWake();

    /**
     * Background suspend (`H-8`): parks the mixer worker, closes all open FFmpeg audio decoders,
     * and releases all retained duplicated FDs so backgrounded multi-track projects free RAM & FDs
     * on 2-3 GB devices while preserving configured track specs/metadata.
     */
    void suspendForBackground();

    /** Unparks the mixer worker after `suspendForBackground()` and resumes pre-roll once FDs are ready. */
    void resumeFromBackground();

    /**
     * Memory-pressure trim (`H-8`): when paused/idle, closes open FFmpeg audio decoders without
     * dropping retained FDs or track metadata so the next play/seek lazily reopens them cleanly.
     */
    void trimIdleDecoders();

    /** Stops worker thread and releases all FFmpeg decoders and duplicated FDs. */
    void releaseAll();

    /** Lock-free single SPSC ring buffer consumed directly by `NativeOboeMixer::onAudioReady`. */
    NativeAudioRingBuffer& masterMixBuffer() noexcept { return masterMixBuffer_; }

    /** Diagnostic count of currently configured tracks. */
    size_t trackCount() const noexcept {
        return configuredTrackCount_.load(std::memory_order_relaxed);
    }

    /** Diagnostic count of currently open FFmpeg audio decoders. */
    size_t activeDecoderCount() const noexcept {
        return activeDecoderCount_.load(std::memory_order_acquire);
    }

    /** Diagnostic count of live retained shared FDs owned by this mixer pipeline. */
    size_t liveSharedFdCount() const noexcept {
        return sharedFdPool_.liveCount();
    }

    /** Diagnostic flag indicating whether mixer worker is currently suspended for background. */
    bool isSuspended() const noexcept {
        return suspendedAtomic_.load(std::memory_order_acquire);
    }

private:
    struct StagedTrack {
        NativeAudioTrackSpec spec;
        std::shared_ptr<NativeSharedFd> sharedFd;
    };

    struct TrackEntry {
        NativeAudioTrackSpec spec;
        std::shared_ptr<NativeSharedFd> sharedFd;
        std::unique_ptr<NativeAudioTrackDecoder> decoder;
        std::unique_ptr<NativeTrackAudioDsp> dsp;
        bool openFailed = false;
        int64_t expectedSourceUs = -1;
        float smoothedGain = -1.0f;
    };

    void workerLoop();
    void applyPendingTracksLocked();
    void applyPendingParamUpdatesLocked();
    void closeAllTrackEntries();
    void releaseDecodersAndFdsForSuspend();
    void closeIdleDecodersOnly();
    void recountActiveDecoders() noexcept;
    void resetForSeek(int64_t targetTimelineUs);
    bool mixTrackEntryIntoBuffer(
        TrackEntry& entry,
        int64_t chunkStartUs,
        int64_t chunkEndUs,
        int64_t preopenHorizonUs,
        int64_t evictBeforeUs,
        int32_t frameCount,
        float* outInterleavedStereo,
        const float* sidechainActivityOrNull,
        float masterRate
    );
    void mixWindowIntoBuffer(
        int64_t windowStartUs,
        float* outInterleavedStereo,
        int32_t frameCount,
        float masterRate = 1.0f
    );
    void renderNextMixChunk(float masterRate);

    NativeMasterClock& clock_;
    NativeAudioRingBuffer masterMixBuffer_;

    std::vector<TrackEntry> tracks_;
    std::vector<NativeTransitionItem> activeTransitions_;
    std::vector<float> mixScratch_;
    std::vector<float> trackScratch_;
    std::vector<float> sidechainActivityScratch_;
    NativeSidechainDucker sidechainDucker_;
    audio_dsp::NativeBrickwallLimiter masterLimiter_;

    int64_t mixCursorUs_ = 0;
    double mixCursorExactUs_ = 0.0;
    uint64_t observedSeekGen_ = 0;
    float observedPlaybackRate_ = 1.0f;
    int32_t consecutiveDriftChecks_ = 0;
    std::chrono::steady_clock::time_point lastResyncMono_{};
    std::atomic<size_t> configuredTrackCount_{0};
    std::atomic<size_t> activeDecoderCount_{0};
    std::atomic<bool> suspendedAtomic_{false};

    NativeSharedFdPool sharedFdPool_;

    std::mutex controlMutex_;
    std::condition_variable controlCv_;
    std::condition_variable suspendAckCv_;
    std::vector<StagedTrack> pendingSpecs_;
    std::vector<NativeAudioTrackSpec> pendingParamUpdates_;
    std::vector<std::string> configuredTrackIds_;
    std::vector<NativeTransitionItem> pendingTransitions_;
    bool hasPendingConfig_ = false;
    bool hasPendingParamUpdates_ = false;
    bool hasPendingTransitions_ = false;
    bool suspended_ = false;
    bool pendingSuspendRelease_ = false;
    bool pendingTrimDecoders_ = false;
    bool stopRequested_ = false;
    bool workerStarted_ = false;
    std::thread workerThread_;
};

} // namespace flowcut
