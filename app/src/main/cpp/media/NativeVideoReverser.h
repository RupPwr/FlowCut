#pragma once

#include <cstdint>
#include <functional>
#include <string>

namespace flowcut {

/**
 * Structured result returned by `NativeVideoReverser::reverseVideoClip` across JNI.
 * Matches Kotlin `NativeReverseVideoResult` error code constants 1:1.
 */
struct NativeReverseResult {
    static constexpr int32_t kErrOk = 0;
    static constexpr int32_t kErrInvalidArgs = 1;
    static constexpr int32_t kErrCancelled = 2;
    static constexpr int32_t kErrOpenFailed = 3;
    static constexpr int32_t kErrNoVideo = 4;
    static constexpr int32_t kErrDecodeFailed = 5;
    static constexpr int32_t kErrEncodeFailed = 6;
    static constexpr int32_t kErrMuxFailed = 7;
    static constexpr int32_t kErrNoSpace = 8;

    bool success = false;
    int32_t errorCode = kErrOk;
    std::string errorMessage;
    int64_t durationUs = 0;
    int32_t width = 0;
    int32_t height = 0;
    bool hasAudio = false;
};

/**
 * Crash-proof, bounded-RAM C++20 Chunked Offline Reverse Video & Audio Engine (Feature Batch 4).
 *
 * Guarantees:
 * - Strictly bounded RAM per chunk (`<= 52 MB` on LOW / 32-bit `armeabi-v7a` `< 64 MB`,
 *   `<= 84 MB` on MID/HIGH `< 96 MB`); NEVER buffers an entire decoded clip in RAM.
 * - Backward GOP-aligned chunk decoding (`AVSEEK_FLAG_BACKWARD`) with compact YUV420P frame
 *   buffering, adaptive chunk sizing, and hard rolling RAM cap enforcement.
 * - HDR/10-bit SDR tone-mapping via `flowcut::color_conv` (PQ/HLG/BT.2020 -> sRGB SDR).
 * - Reuses FlowCut's 3-tier `AMediaCodec` HW -> `c2.android.*` SW video encoder ladder
 *   (`NativeHardwareVideoEncoder`) + `NativeFfmpegMp4Muxer` (`+faststart`, display-matrix rotation
 *   preserved, strictly monotonic output PTS clamped cleanly to `15..60 fps`).
 * - Matching backward chunked audio reversal via `libswresample` (48 kHz stereo float32, L/R
 *   channel order preserved) -> `NativeOfflineAudioEncoder` (AAC) -> `NativeFfmpegMp4Muxer`,
 *   or clean video-only MP4 when no audio stream exists.
 * - Monotonic `0..100` progress callback, responsive cancellation polling, and guaranteed
 *   `::unlink()` cleanup of partial output files on cancel, `ENOSPC`, or any error.
 */
class NativeVideoReverser {
public:
    using ProgressCallback = std::function<void(int32_t percent)>;

    /** Allocates a monotonic non-zero cancellation token ID. */
    static int64_t allocateCancelToken();

    /** Signals cancellation for [cancelTokenId] (safe to call from any thread). */
    static void requestCancel(int64_t cancelTokenId);

    /** Returns true if [cancelTokenId] has been cancelled. */
    static bool isCancelled(int64_t cancelTokenId);

    /** Releases tracking state for a finished [cancelTokenId]. */
    static void releaseCancelToken(int64_t cancelTokenId);

    /** Computes hard per-chunk RAM budget in bytes (`< 64 MB` LOW/32-bit, `< 96 MB` MID/HIGH). */
    static int64_t computeRamBudgetBytes(
        int64_t totalRamMb,
        bool is32Bit,
        bool isSafeMode
    ) noexcept;

    /** Computes adaptive chunk duration in microseconds for the given resolution & RAM budget. */
    static int64_t computeAdaptiveChunkDurationUs(
        int32_t width,
        int32_t height,
        float fps,
        int64_t ramBudgetBytes
    ) noexcept;

    /** Clamps VFR/degenerate source FPS into clean `[15.0f..60.0f]` output cadence. */
    static float clampOutputFps(float rawFps) noexcept;

    /**
     * Converts demuxer CW rotation degrees (`0, 90, 180, 270`) into `av_display_rotation_set`
     * CCW rotation degrees so the reversed MP4 probes back with identical orientation.
     */
    static int32_t encodeMuxRotationForSource(int32_t sourceRotationDegrees) noexcept;

    /** Reverses interleaved stereo float32 frames in-place while preserving Left/Right channel order. */
    static void reverseStereoInterleavedFrames(float* interleavedPcm, size_t frameCount) noexcept;

    /**
     * Reverses video (and optional audio) from `[trimInUs, trimOutUs]` of [inputFd] into
     * [outputPath]. When `trimOutUs <= 0`, reverses to end of clip.
     */
    static NativeReverseResult reverseVideoClip(
        int inputFd,
        int64_t inputLength,
        const std::string& outputPath,
        int64_t trimInUs,
        int64_t trimOutUs,
        int64_t cancelTokenId,
        const ProgressCallback& progressCallback
    );

    /** Self-contained diagnostics check wired into `NativeFoundationDiagnostics`. */
    static bool runDiagnosticsCheck(std::string& outDetail);
};

} // namespace flowcut
