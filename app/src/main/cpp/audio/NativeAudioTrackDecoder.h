#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>
#include <vector>

#include "audio/NativeAudioRingBuffer.h"
#include "audio/NativeMasterClock.h"

namespace flowcut {

struct NativeAudioTrackSpec {
    int fd = -1;
    int64_t length = -1;
    int64_t timelineStartUs = 0;
    int64_t timelineEndUs = 0;
    int64_t sourceInUs = 0;
    float volume = 1.0f;
    bool muted = false;
};

/**
 * Lock-free view of one audio track slot consumed by [NativeOboeMixer] on the real-time thread.
 */
struct NativeAudioTrackSlot {
    NativeAudioRingBuffer ringBuffer;
    std::atomic<bool> active{false};
    std::atomic<float> volume{1.0f};
    std::atomic<bool> muted{false};
    std::atomic<int64_t> timelineStartUs{0};
    std::atomic<int64_t> timelineEndUs{0};
};

/**
 * Background multi-track audio producer decoding up to 5 concurrent tracks (1 Main + 4 PiP)
 * into per-track lock-free [NativeAudioRingBuffer]s at 48,000 Hz stereo float32 PCM.
 *
 * Uses Android NDK `AMediaExtractor` + `AMediaCodec` by default and supports optional
 * `libavformat`/`libavcodec`/`libswresample` decoding when `FLOWCUT_HAS_FFMPEG=1`.
 */
class NativeAudioTrackDecoder {
public:
    static constexpr int kMaxTracks = 5;
    static constexpr int32_t kOutputSampleRate = 48000;
    static constexpr int32_t kOutputChannels = 2;

    explicit NativeAudioTrackDecoder(NativeMasterClock& clock);
    ~NativeAudioTrackDecoder();

    NativeAudioTrackDecoder(const NativeAudioTrackDecoder&) = delete;
    NativeAudioTrackDecoder& operator=(const NativeAudioTrackDecoder&) = delete;

    /**
     * Replaces active track set (up to [kMaxTracks]). Duplicates each caller FD via `dup(fd)`
     * so caller FD lifecycle is never disturbed. Starts background producer thread if needed.
     */
    bool configureTracks(const std::vector<NativeAudioTrackSpec>& specs);

    /** Wakes the producer thread immediately after a seek or play transition. */
    void notifySeekOrWake();

    /** Stops producer thread and releases all extractors, codecs, and duplicated FDs. */
    void releaseAll();

    NativeAudioTrackSlot& trackSlot(int index) noexcept { return slots_[index]; }

private:
    struct TrackDecoderState;

    void workerLoop();
    void applyPendingTracksLocked();
    void handleSeekForAllTracks(int64_t targetTimelineUs);
    bool openTrackDecoder(TrackDecoderState& st);
    void closeTrackDecoder(TrackDecoderState& st);
    bool seekTrackToTimeline(TrackDecoderState& st, int64_t timelineUs);
    bool pumpTrack(TrackDecoderState& st);

    NativeMasterClock& clock_;
    NativeAudioTrackSlot slots_[kMaxTracks];
    std::vector<TrackDecoderState> states_;

    std::mutex controlMutex_;
    std::condition_variable controlCv_;
    std::vector<NativeAudioTrackSpec> pendingSpecs_;
    bool hasPendingConfig_{false};
    bool stopRequested_{false};
    bool workerStarted_{false};
    std::thread workerThread_;
};

} // namespace flowcut
