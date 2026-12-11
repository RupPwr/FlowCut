#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#include "audio/NativeAudioDsp.h"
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
 *  - Applies per-track volume, mute, smooth microsecond-accurate fade-in / fade-out envelopes,
 *    equal-power transition audio crossfades (`cos`/`sin`), and speed/WSOLA time-scale modification
 *    on the background mixer thread.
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
     * for both real-time preview and deterministic offline export.
     */
    static void attachSnapshotMetadata(
        std::vector<NativeAudioTrackSpec>& specs,
        const NativeTimelineSnapshot& snapshot
    );

    /**
     * Synchronously mixes [frameCount] stereo float32 frames starting at [startTimelineUs] into
     * [outInterleavedStereo] (length >= frameCount * 2) using the exact same FFmpeg decode,
     * libswresample 48kHz, fade-in/out, WSOLA speed, and equal-power transition crossfade math
     * as real-time preview. Applies soft clip limiting to [-1.0, +1.0].
     */
    void renderOfflineFrames(
        int64_t startTimelineUs,
        float* outInterleavedStereo,
        int32_t frameCount
    );

    /** Wakes the mixer worker immediately after a seek, play, or pause transition. */
    void notifySeekOrWake();

    /** Stops worker thread and releases all FFmpeg decoders and duplicated FDs. */
    void releaseAll();

    /** Lock-free single SPSC ring buffer consumed directly by `NativeOboeMixer::onAudioReady`. */
    NativeAudioRingBuffer& masterMixBuffer() noexcept { return masterMixBuffer_; }

    /** Diagnostic count of currently configured tracks. */
    size_t trackCount() const noexcept {
        return configuredTrackCount_.load(std::memory_order_relaxed);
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
    void closeAllTrackEntries();
    void resetForSeek(int64_t targetTimelineUs);
    bool mixTrackEntryIntoBuffer(
        TrackEntry& entry,
        int64_t chunkStartUs,
        int64_t chunkEndUs,
        int64_t preopenHorizonUs,
        int64_t evictBeforeUs,
        int32_t frameCount,
        float* outInterleavedStereo,
        const float* sidechainActivityOrNull
    );
    void mixWindowIntoBuffer(int64_t windowStartUs, float* outInterleavedStereo, int32_t frameCount);
    void renderNextMixChunk();

    NativeMasterClock& clock_;
    NativeAudioRingBuffer masterMixBuffer_;

    std::vector<TrackEntry> tracks_;
    std::vector<NativeTransitionItem> activeTransitions_;
    std::vector<float> mixScratch_;
    std::vector<float> trackScratch_;
    std::vector<float> sidechainActivityScratch_;
    NativeSidechainDucker sidechainDucker_;

    int64_t mixCursorUs_ = 0;
    uint64_t observedSeekGen_ = 0;
    float busHeadroomGain_ = 1.0f;
    std::atomic<size_t> configuredTrackCount_{0};

    NativeSharedFdPool sharedFdPool_;

    std::mutex controlMutex_;
    std::condition_variable controlCv_;
    std::vector<StagedTrack> pendingSpecs_;
    std::vector<NativeTransitionItem> pendingTransitions_;
    bool hasPendingConfig_ = false;
    bool hasPendingTransitions_ = false;
    bool stopRequested_ = false;
    bool workerStarted_ = false;
    std::thread workerThread_;
};

} // namespace flowcut
