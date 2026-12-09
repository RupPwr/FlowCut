#pragma once

#include <string>

namespace flowcut {

/**
 * 5-Layer Real-Device Native Foundation Self-Test Suite.
 *
 * Exercises every layer of FlowCut's C++20 native engine on live hardware without leaking
 * sessions, FDs, MediaCodec instances, Oboe streams, GL contexts, or DeviceQuirk state:
 *  - Layer 1 & 2: JNI handle registry lifecycle, TimelineSnapshot v2, TimeMap, Export Suspend Guard
 *  - Layer 3A: LGPL FFmpeg 5-library link/versions, BSFs, MP4 muxer, AAC encoder, SwrContext resample
 *  - Layer 3B: Google Oboe low-latency output stream + Master Clock progression
 *  - Layer 4: NDK AMediaCodec non-secure H.264/HEVC probe, DeviceQuirkRegistry, FFmpeg SW fallback
 *  - Layer 5: Dedicated-thread C++ EGL 1.5 / OpenGL ES 3.0 pbuffer + NativeGlCompositor shaders & draw
 */
class NativeFoundationDiagnostics {
public:
    /** Runs all 5 layers synchronously (must be invoked off the UI thread) and returns a PASS/FAIL report. */
    static std::string runAllChecks();
};

} // namespace flowcut
