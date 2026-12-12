#include "core/NativeFoundationDiagnostics.h"

#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/log.h>
#include <fcntl.h>
#include <media/NdkMediaCodec.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <memory>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

#include "audio/NativeAudioDsp.h"
#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeAudioRingBuffer.h"
#include "audio/NativeMasterClock.h"
#include "audio/NativeOboeMixer.h"
#include "codec/NativeDeviceQuirkRegistry.h"
#include "core/NativeEngine.h"
#include "core/NativeHandleRegistry.h"
#include "core/NativePerformanceGovernor.h"
#include "core/NativeTimeMap.h"
#include "core/NativeTimelineSnapshot.h"
#include "export/NativeExportSession.h"
#include "export/NativeOfflineAudioEncoder.h"
#include "gl/NativeEglContext.h"
#include "gl/NativeGlCompositor.h"
#include "media/NativeVideoReverser.h"
#include "video/NativeVideoTypes.h"

#ifndef FLOWCUT_ABI_NAME
#define FLOWCUT_ABI_NAME "unknown"
#endif

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutDiagSuite";

std::string formatAvVersion(unsigned ver) {
    char buf[32];
    std::snprintf(
        buf,
        sizeof(buf),
        "%u.%u.%u",
        AV_VERSION_MAJOR(ver),
        AV_VERSION_MINOR(ver),
        AV_VERSION_MICRO(ver)
    );
    return std::string(buf);
}

struct MemInfoMb {
    int64_t totalMb = 0;
    int64_t availMb = 0;
};

MemInfoMb readProcMemInfoMb() {
    MemInfoMb info;
    std::ifstream in("/proc/meminfo");
    if (!in.is_open()) return info;
    std::string line;
    while (std::getline(in, line)) {
        long long kb = 0;
        if (line.rfind("MemTotal:", 0) == 0) {
            if (std::sscanf(line.c_str(), "MemTotal: %lld kB", &kb) == 1) {
                info.totalMb = static_cast<int64_t>(kb / 1024);
            }
        } else if (line.rfind("MemAvailable:", 0) == 0) {
            if (std::sscanf(line.c_str(), "MemAvailable: %lld kB", &kb) == 1) {
                info.availMb = static_cast<int64_t>(kb / 1024);
            }
        }
        if (info.totalMb > 0 && info.availMb > 0) break;
    }
    return info;
}

class SnapshotWriter {
public:
    void writeU32(uint32_t v) { appendBytes(&v, sizeof(v)); }
    void writeI32(int32_t v) { appendBytes(&v, sizeof(v)); }
    void writeU64(uint64_t v) { appendBytes(&v, sizeof(v)); }
    void writeI64(int64_t v) { appendBytes(&v, sizeof(v)); }
    void writeF32(float v) { appendBytes(&v, sizeof(v)); }
    void writeU8(uint8_t v) { bytes_.push_back(v); }
    void writeString(const std::string& s) {
        writeU32(static_cast<uint32_t>(s.size()));
        if (!s.empty()) {
            appendBytes(s.data(), s.size());
        }
    }
    const std::vector<uint8_t>& bytes() const noexcept { return bytes_; }

private:
    void appendBytes(const void* src, size_t n) {
        const auto* p = static_cast<const uint8_t*>(src);
        bytes_.insert(bytes_.end(), p, p + n);
    }
    std::vector<uint8_t> bytes_;
};

std::vector<uint8_t> buildSyntheticSnapshotV2(uint64_t version) {
    SnapshotWriter w;
    w.writeU32(NativeTimelineSnapshot::kWireMagic);
    w.writeU32(NativeTimelineSnapshot::kWireFormatVersionV2);
    w.writeU64(version);
    w.writeI64(4000000LL); // 4s total duration
    w.writeI32(1080);
    w.writeI32(1920);
    w.writeF32(30.0f);
    w.writeU32(1u); // 1 main clip
    w.writeU32(0u); // 0 overlays
    w.writeU32(1u); // 1 audio item
    w.writeU32(0u); // 0 transitions

    // Main clip item
    w.writeI32(101);
    w.writeString("diag-main-1");
    w.writeString("file:///diag/main.mp4");
    w.writeU8(1u); // isMain
    w.writeI32(0); // zOrder
    w.writeI64(0LL);
    w.writeI64(4000000LL);
    // 1 linear TimeMap segment (1x, source 1s..5s)
    w.writeU32(1u);
    w.writeI64(0LL);
    w.writeI64(4000000LL);
    w.writeI64(1000000LL);
    w.writeI64(5000000LL);
    w.writeI32(1);
    w.writeI32(1);
    w.writeU8(0u);
    w.writeI32(1920);
    w.writeI32(1080);
    w.writeI32(0);
    w.writeI32(30);
    w.writeU8(0u); // isStill
    // Transform
    w.writeF32(0.5f); w.writeF32(0.5f);
    w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(1.0f);
    w.writeU8(1u); // visible
    // Effects
    w.writeI32(0); w.writeF32(0.8f);
    w.writeI32(0); w.writeF32(0.7f);
    w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);

    // Audio item (v2 includes trackKind)
    w.writeI32(201);
    w.writeString("diag-audio-1");
    w.writeString("file:///diag/bgm.m4a");
    w.writeI64(0LL);
    w.writeI64(4000000LL);
    w.writeU32(1u);
    w.writeI64(0LL);
    w.writeI64(4000000LL);
    w.writeI64(0LL);
    w.writeI64(4000000LL);
    w.writeI32(1);
    w.writeI32(1);
    w.writeU8(0u);
    w.writeF32(0.85f);
    w.writeU8(0u); // muted
    w.writeI64(250000LL);
    w.writeI64(500000LL);
    w.writeI32(NativeAudioItem::kTrackKindAudioOverlay);

    return w.bytes();
}

std::vector<uint8_t> buildSyntheticSnapshotV3(uint64_t version, float brightness, int32_t bgMode) {
    SnapshotWriter w;
    w.writeU32(NativeTimelineSnapshot::kWireMagic);
    w.writeU32(NativeTimelineSnapshot::kWireFormatVersionV3); // v3
    w.writeU64(version);
    w.writeI64(4000000LL);
    w.writeI32(1080);
    w.writeI32(1920);
    w.writeF32(30.0f);
    w.writeU32(1u); // 1 main clip
    w.writeU32(0u); // 0 video overlays
    w.writeU32(1u); // 1 audio item
    w.writeU32(1u); // 1 transition
    w.writeU32(1u); // 1 overlay effect/filter item (v3)

    // Main clip item (v3)
    w.writeI32(101);
    w.writeString("diag-main-1");
    w.writeString("file:///diag/main.mp4");
    w.writeU8(1u);
    w.writeI32(0);
    w.writeI64(0LL);
    w.writeI64(4000000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI64(1000000LL); w.writeI64(5000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeI32(1920); w.writeI32(1080); w.writeI32(0); w.writeI32(30);
    w.writeU8(0u);
    // Transform
    w.writeF32(0.5f); w.writeF32(0.5f);
    w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(1.0f);
    w.writeU8(1u);
    // Legacy effect block
    w.writeI32(2); w.writeF32(0.85f);
    w.writeI32(0); w.writeF32(0.7f);
    w.writeF32(brightness); w.writeF32(1.1f); w.writeF32(1.05f);
    // v3 extended transform
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(0.0f);
    w.writeU8(0u); w.writeU8(0u); w.writeU8(0u); w.writeF32(0.0f);
    // v3 12 color adjusts
    w.writeF32(brightness); w.writeF32(0.1f); w.writeF32(0.05f); w.writeF32(0.0f);
    w.writeF32(0.15f); w.writeF32(-0.05f); w.writeF32(0.1f); w.writeF32(-0.1f);
    w.writeF32(0.2f); w.writeF32(0.25f); w.writeF32(0.3f); w.writeF32(0.4f);
    // v3 background
    w.writeI32(bgMode); w.writeI32(static_cast<int32_t>(0xFF112233u)); w.writeF32(0.6f); w.writeI32(-1);
    // v3 chroma key
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);

    // Audio item
    w.writeI32(201);
    w.writeString("diag-audio-1");
    w.writeString("file:///diag/bgm.m4a");
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(4000000LL); w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeF32(0.85f); w.writeU8(0u);
    w.writeI64(250000LL); w.writeI64(500000LL);
    w.writeI32(NativeAudioItem::kTrackKindAudioOverlay);

    // Transition item
    w.writeI32(0); w.writeI32(4); w.writeI64(500000LL); w.writeI64(1750000LL); w.writeI64(2250000LL);

    // Overlay effect/filter item (v3)
    w.writeI32(301);
    w.writeString("diag-fx-1");
    w.writeU8(1u); // isEffect
    w.writeI32(10);
    w.writeI64(500000LL);
    w.writeI64(2500000LL);
    w.writeI32(3); // Glitch
    w.writeF32(0.75f);

    return w.bytes();
}

std::vector<uint8_t> buildSyntheticSnapshotV4(
    uint64_t version,
    float kfPanX,
    int64_t textHash,
    int32_t maskType,
    int32_t mosaicStyle
) {
    SnapshotWriter w;
    w.writeU32(NativeTimelineSnapshot::kWireMagic);
    w.writeU32(NativeTimelineSnapshot::kWireFormatVersionV4); // v4 backward compat
    w.writeU64(version);
    w.writeI64(4000000LL);
    w.writeI32(1080);
    w.writeI32(1920);
    w.writeF32(30.0f);
    w.writeU32(1u); // 1 main clip
    w.writeU32(1u); // 1 video PiP overlay
    w.writeU32(1u); // 1 audio item
    w.writeU32(0u); // 0 transitions
    w.writeU32(0u); // 0 overlayEffects
    w.writeU32(2u); // 2 graphic overlays (TEXT + MOSAIC)

    // Main clip (v4)
    w.writeI32(101);
    w.writeString("diag-main-1");
    w.writeString("file:///diag/main.mp4");
    w.writeU8(1u);
    w.writeI32(0);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI64(1000000LL); w.writeI64(5000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeI32(1920); w.writeI32(1080); w.writeI32(0); w.writeI32(30);
    w.writeU8(0u);
    w.writeF32(0.5f); w.writeF32(0.5f);
    w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(1.0f); w.writeU8(1u);
    w.writeI32(0); w.writeF32(0.8f);
    w.writeI32(0); w.writeF32(0.7f);
    w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    // v3 extended
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(0.0f);
    w.writeU8(0u); w.writeU8(0u); w.writeU8(0u); w.writeF32(0.0f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(0); w.writeI32(static_cast<int32_t>(0xFF000000u)); w.writeF32(0.5f); w.writeI32(-1);
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);
    // v4 suffix (mask + anim + keyframes)
    w.writeI32(0); w.writeF32(0.0f); w.writeU8(0u);
    w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(1000000LL);
    w.writeU32(0u);

    // Video PiP overlay (v4) with mask + anim + 2 keyframes
    w.writeI32(102);
    w.writeString("diag-pip-1");
    w.writeString("file:///diag/pip.mp4");
    w.writeU8(0u);
    w.writeI32(10);
    w.writeI64(500000LL); w.writeI64(3500000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(3000000LL);
    w.writeI64(0LL); w.writeI64(3000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeI32(1280); w.writeI32(720); w.writeI32(0); w.writeI32(30);
    w.writeU8(0u);
    w.writeF32(0.5f); w.writeF32(0.5f);
    w.writeF32(0.6f); w.writeF32(0.6f);
    w.writeF32(0.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(1.0f); w.writeU8(1u);
    w.writeI32(0); w.writeF32(0.8f);
    w.writeI32(0); w.writeF32(0.7f);
    w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    // v3 extended
    w.writeF32(kfPanX); w.writeF32(0.0f); w.writeF32(0.6f); w.writeF32(12.0f);
    w.writeU8(0u); w.writeU8(0u); w.writeU8(0u); w.writeF32(0.0f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(0); w.writeI32(static_cast<int32_t>(0xFF000000u)); w.writeF32(0.5f); w.writeI32(-1);
    w.writeU8(1u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.25f);
    // v4 suffix (mask + anim + 2 keyframes)
    w.writeI32(maskType); w.writeF32(0.1f); w.writeU8(0u);
    w.writeI32(1); w.writeI64(500000LL); w.writeI32(1); w.writeI64(500000LL); w.writeI32(0); w.writeI64(1000000LL);
    w.writeU32(2u);
    w.writeI64(0LL); w.writeF32(kfPanX); w.writeF32(0.0f); w.writeF32(0.5f); w.writeF32(0.0f); w.writeF32(0.8f);
    w.writeI64(2000000LL); w.writeF32(kfPanX + 0.2f); w.writeF32(0.1f); w.writeF32(0.8f); w.writeF32(15.0f); w.writeF32(1.0f);

    // Audio item
    w.writeI32(201);
    w.writeString("diag-audio-1");
    w.writeString("file:///diag/bgm.m4a");
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(4000000LL); w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeF32(0.85f); w.writeU8(0u);
    w.writeI64(250000LL); w.writeI64(500000LL);
    w.writeI32(NativeAudioItem::kTrackKindAudioOverlay);

    // Graphic Overlay 1: TEXT
    w.writeI32(401);
    w.writeString("diag-text-1");
    w.writeI32(NativeGraphicOverlayItem::kKindText);
    w.writeI64(textHash);
    w.writeI32(20);
    w.writeI64(0LL); w.writeI64(3000000LL);
    w.writeI32(640); w.writeI32(180);
    w.writeF32(kfPanX); w.writeF32(-0.15f); w.writeF32(1.0f); w.writeF32(0.0f); w.writeF32(1.0f);
    w.writeU8(1u); w.writeU8(0u); w.writeU8(0u);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeI32(0); w.writeF32(0.0f); w.writeU8(0u);
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(0); w.writeF32(0.5f); w.writeF32(0.0f);
    w.writeI32(4); w.writeI64(500000LL); w.writeI32(1); w.writeI64(400000LL); w.writeI32(1); w.writeI64(1000000LL);
    w.writeU32(1u);
    w.writeI64(1000000LL); w.writeF32(kfPanX); w.writeF32(-0.1f); w.writeF32(1.1f); w.writeF32(5.0f); w.writeF32(1.0f);

    // Graphic Overlay 2: MOSAIC
    w.writeI32(402);
    w.writeString("diag-mosaic-1");
    w.writeI32(NativeGraphicOverlayItem::kKindMosaic);
    w.writeI64(0LL);
    w.writeI32(25);
    w.writeI64(500000LL); w.writeI64(2500000LL);
    w.writeI32(400); w.writeI32(400);
    w.writeF32(0.1f); w.writeF32(0.1f); w.writeF32(0.5f); w.writeF32(0.0f); w.writeF32(0.95f);
    w.writeU8(1u); w.writeU8(0u); w.writeU8(0u);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeI32(1); w.writeF32(0.15f); w.writeU8(0u);
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(mosaicStyle); w.writeF32(0.65f); w.writeF32(0.15f);
    w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(1000000LL);
    w.writeU32(0u);

    return w.bytes();
}

std::vector<uint8_t> buildSyntheticSnapshotV5(
    uint64_t version,
    int32_t mainAnimInType,
    int32_t fxAnimInType,
    int32_t audioAnimInType
) {
    SnapshotWriter w;
    w.writeU32(NativeTimelineSnapshot::kWireMagic);
    w.writeU32(NativeTimelineSnapshot::kWireFormatVersionV5); // v5 backward compat
    w.writeU64(version);
    w.writeI64(4000000LL);
    w.writeI32(1080);
    w.writeI32(1920);
    w.writeF32(30.0f);
    w.writeU32(1u); // 1 main clip
    w.writeU32(0u); // 0 video overlays
    w.writeU32(1u); // 1 audio item (piecewise 8x + freeze + v5 animation)
    w.writeU32(0u); // 0 transitions
    w.writeU32(1u); // 1 overlayEffect (v5 animation)
    w.writeU32(0u); // 0 graphic overlays

    // Main clip with v4/v5 animation + keyframe
    w.writeI32(101);
    w.writeString("diag-main-1");
    w.writeString("file:///diag/main.mp4");
    w.writeU8(1u);
    w.writeI32(0);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeI32(1920); w.writeI32(1080); w.writeI32(0); w.writeI32(30);
    w.writeU8(0u);
    w.writeF32(0.5f); w.writeF32(0.5f);
    w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(1.0f); w.writeU8(1u);
    w.writeI32(0); w.writeF32(0.8f);
    w.writeI32(0); w.writeF32(0.7f);
    w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(0.0f);
    w.writeU8(0u); w.writeU8(0u); w.writeU8(0u); w.writeF32(0.0f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(0); w.writeI32(static_cast<int32_t>(0xFF000000u)); w.writeF32(0.5f); w.writeI32(-1);
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);
    w.writeI32(0); w.writeF32(0.0f); w.writeU8(0u);
    w.writeI32(mainAnimInType); w.writeI64(500000LL);
    w.writeI32(1); w.writeI64(400000LL);
    w.writeI32(0); w.writeI64(1000000LL);
    w.writeU32(1u);
    w.writeI64(500000LL); w.writeF32(0.1f); w.writeF32(-0.05f); w.writeF32(1.2f); w.writeF32(5.0f); w.writeF32(0.95f);

    // Audio item with 2 piecewise TimeMap segments (8x speed + freeze silence) + v5 animation
    w.writeI32(201);
    w.writeString("diag-audio-1");
    w.writeString("file:///diag/bgm.m4a");
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeU32(2u);
    w.writeI64(0LL); w.writeI64(2000000LL); w.writeI64(0LL); w.writeI64(16000000LL);
    w.writeI32(8); w.writeI32(1); w.writeU8(0u);
    w.writeI64(2000000LL); w.writeI64(4000000LL); w.writeI64(16000000LL); w.writeI64(16000000LL);
    w.writeI32(0); w.writeI32(1); w.writeU8(1u);
    w.writeF32(1.5f); w.writeU8(0u);
    w.writeI64(250000LL); w.writeI64(500000LL);
    w.writeI32(NativeAudioItem::kTrackKindAudioOverlay);
    w.writeI32(audioAnimInType); w.writeI64(600000LL);
    w.writeI32(1); w.writeI64(500000LL);
    w.writeI32(2); w.writeI64(1000000LL);

    // Overlay effect with v5 animation
    w.writeI32(301);
    w.writeString("diag-fx-1");
    w.writeU8(1u);
    w.writeI32(10);
    w.writeI64(500000LL); w.writeI64(2500000LL);
    w.writeI32(3);
    w.writeF32(0.75f);
    w.writeI32(fxAnimInType); w.writeI64(400000LL);
    w.writeI32(1); w.writeI64(400000LL);
    w.writeI32(1); w.writeI64(800000LL);

    return w.bytes();
}

std::vector<uint8_t> buildSyntheticSnapshotV6(
    uint64_t version,
    int32_t mainMaskType,
    float mainMaskFeather,
    bool mainMaskInvert,
    int32_t pipBlendMode,
    int32_t textBlendMode
) {
    SnapshotWriter w;
    w.writeU32(NativeTimelineSnapshot::kWireMagic);
    w.writeU32(NativeTimelineSnapshot::kWireFormatVersion); // v6
    w.writeU64(version);
    w.writeI64(4000000LL);
    w.writeI32(1080);
    w.writeI32(1920);
    w.writeF32(30.0f);
    w.writeU32(1u); // 1 main clip
    w.writeU32(1u); // 1 video PiP overlay
    w.writeU32(0u); // 0 audio
    w.writeU32(0u); // 0 transitions
    w.writeU32(0u); // 0 overlayEffects
    w.writeU32(1u); // 1 graphic overlay (TEXT)

    // Main clip (v6) with mask + geometry
    w.writeI32(101);
    w.writeString("diag-main-1");
    w.writeString("file:///diag/main.mp4");
    w.writeU8(1u);
    w.writeI32(0);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI64(0LL); w.writeI64(4000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeI32(1920); w.writeI32(1080); w.writeI32(0); w.writeI32(30);
    w.writeU8(0u);
    w.writeF32(0.5f); w.writeF32(0.5f);
    w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(1.0f); w.writeU8(1u);
    w.writeI32(0); w.writeF32(0.8f);
    w.writeI32(0); w.writeF32(0.7f);
    w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(0.0f);
    w.writeU8(0u); w.writeU8(0u); w.writeU8(0u); w.writeF32(0.0f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(1); w.writeI32(static_cast<int32_t>(0xFF223344u)); w.writeF32(0.5f); w.writeI32(-1);
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);
    w.writeI32(mainMaskType); w.writeF32(mainMaskFeather); w.writeU8(mainMaskInvert ? 1u : 0u);
    w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(1000000LL);
    w.writeU32(0u);
    // v6 suffix (blendMode + 6 mask geometry floats)
    w.writeI32(0);
    w.writeF32(0.45f); w.writeF32(0.55f); w.writeF32(0.85f); w.writeF32(0.90f); w.writeF32(15.0f); w.writeF32(0.22f);

    // Video PiP overlay (v6) with blendMode + mask geometry
    w.writeI32(102);
    w.writeString("diag-pip-1");
    w.writeString("file:///diag/pip.mp4");
    w.writeU8(0u);
    w.writeI32(10);
    w.writeI64(500000LL); w.writeI64(3500000LL);
    w.writeU32(1u);
    w.writeI64(0LL); w.writeI64(3000000LL);
    w.writeI64(0LL); w.writeI64(3000000LL);
    w.writeI32(1); w.writeI32(1); w.writeU8(0u);
    w.writeI32(1280); w.writeI32(720); w.writeI32(0); w.writeI32(30);
    w.writeU8(0u);
    w.writeF32(0.5f); w.writeF32(0.5f);
    w.writeF32(0.6f); w.writeF32(0.6f);
    w.writeF32(0.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.85f); w.writeU8(1u);
    w.writeI32(0); w.writeF32(0.8f);
    w.writeI32(0); w.writeF32(0.7f);
    w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(0.6f); w.writeF32(0.0f);
    w.writeU8(0u); w.writeU8(0u); w.writeU8(0u); w.writeF32(0.0f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(0); w.writeI32(static_cast<int32_t>(0xFF000000u)); w.writeF32(0.5f); w.writeI32(-1);
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);
    w.writeI32(1); w.writeF32(0.4f); w.writeU8(0u);
    w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(1000000LL);
    w.writeU32(0u);
    w.writeI32(pipBlendMode);
    w.writeF32(0.5f); w.writeF32(0.5f); w.writeF32(1.0f); w.writeF32(1.0f); w.writeF32(0.0f); w.writeF32(0.15f);

    // Graphic Overlay (v6): TEXT with blendMode
    w.writeI32(401);
    w.writeString("diag-text-1");
    w.writeI32(NativeGraphicOverlayItem::kKindText);
    w.writeI64(555666777LL);
    w.writeI32(20);
    w.writeI64(0LL); w.writeI64(3000000LL);
    w.writeI32(640); w.writeI32(180);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(0.0f); w.writeF32(0.9f);
    w.writeU8(1u); w.writeU8(0u); w.writeU8(0u);
    w.writeF32(0.0f); w.writeF32(0.0f); w.writeF32(1.0f); w.writeF32(1.0f);
    w.writeI32(0); w.writeF32(0.0f); w.writeU8(0u);
    w.writeU8(0u); w.writeI32(static_cast<int32_t>(0xFF00FF00u)); w.writeF32(0.35f); w.writeF32(0.2f);
    for (int i = 0; i < 12; ++i) w.writeF32(0.0f);
    w.writeI32(0); w.writeF32(0.5f); w.writeF32(0.0f);
    w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(500000LL); w.writeI32(0); w.writeI64(1000000LL);
    w.writeU32(0u);
    // v6 suffix
    w.writeI32(textBlendMode);
    w.writeF32(0.5f); w.writeF32(0.5f); w.writeF32(1.0f); w.writeF32(1.0f); w.writeF32(0.0f); w.writeF32(0.15f);

    return w.bytes();
}

struct LayerCheckResult {
    bool passed = false;
    std::string summary;
};

LayerCheckResult checkLayers1And2() {
    LayerCheckResult res;
    std::ostringstream oss;

    auto& registry = NativeHandleRegistry::instance();
    const size_t baselineCount = registry.activeCount();

    // 1. Rapidly create & destroy 5 isolated handles, verifying monotonic non-zero handles
    std::vector<NativeEngineHandle> handles;
    handles.reserve(5);
    bool handlesOk = true;
    NativeEngineHandle prevHandle = 0;
    for (int i = 0; i < 5; ++i) {
        const NativeEngineHandle h = registry.createEngine();
        if (h <= 0 || h <= prevHandle || !registry.find(h)) {
            handlesOk = false;
        }
        prevHandle = h;
        handles.push_back(h);
    }
    for (NativeEngineHandle h : handles) {
        if (!registry.destroyEngine(h) || registry.find(h) != nullptr) {
            handlesOk = false;
        }
    }
    const bool countRestored = (registry.activeCount() == baselineCount);

    // 2. Snapshot v2 + v3 + v4 + v5 round-trip, zero-teardown animation/param edit diff & Export Suspend Guard
    bool snapshotV2Ok = false;
    bool snapshotV3Ok = false;
    bool snapshotV4Ok = false;
    bool snapshotV5Ok = false;
    bool snapshotV6Ok = false;
    bool zeroTeardownOk = false;
    bool zeroTeardownV4Ok = false;
    bool zeroTeardownV5Ok = false;
    bool zeroTeardownV6Ok = false;
    bool suspendGuardOk = false;
    const NativeEngineHandle testHandle = registry.createEngine();
    if (auto engine = registry.find(testHandle)) {
        const std::vector<uint8_t> bufV2 = buildSyntheticSnapshotV2(7u);
        const NativeSnapshotDiff diffV2 = engine->applyTimelineSnapshot(bufV2.data(), bufV2.size());
        const auto snapV2 = engine->currentTimelineSnapshot();
        snapshotV2Ok = diffV2.applied &&
                       snapV2 != nullptr &&
                       snapV2->version == 7u &&
                       snapV2->mainClips.size() == 1u &&
                       snapV2->audioItems.size() == 1u &&
                       snapV2->audioItems[0].trackKind == NativeAudioItem::kTrackKindAudioOverlay;

        const std::vector<uint8_t> bufV3 = buildSyntheticSnapshotV3(8u, 0.25f, 2);
        const NativeSnapshotDiff diffV3 = engine->applyTimelineSnapshot(bufV3.data(), bufV3.size());
        const auto snapV3 = engine->currentTimelineSnapshot();
        snapshotV3Ok = diffV3.applied &&
                       snapV3 != nullptr &&
                       snapV3->version == 8u &&
                       snapV3->mainClips.size() == 1u &&
                       std::fabs(snapV3->mainClips[0].effects.colorAdjust.uhd - 0.4f) < 0.001f &&
                       snapV3->mainClips[0].effects.background.mode == 2 &&
                       snapV3->transitions.size() == 1u &&
                       snapV3->transitions[0].typeGlId == 4 &&
                       snapV3->overlayEffects.size() == 1u &&
                       snapV3->overlayEffects[0].presetId == 3;

        // Mutating brightness + background mode must produce 0 decoder teardowns.
        const std::vector<uint8_t> bufV3Edit = buildSyntheticSnapshotV3(9u, 0.65f, 1);
        const NativeSnapshotDiff diffEdit = engine->applyTimelineSnapshot(bufV3Edit.data(), bufV3Edit.size());
        zeroTeardownOk = diffEdit.applied &&
                         diffEdit.addedCount == 0 &&
                         diffEdit.removedCount == 0 &&
                         diffEdit.mediaChangedCount == 0 &&
                         diffEdit.transformOrParamsOnlyCount == 1;

        // v4 round-trip (PiP with mask/anim/keyframes + TEXT + MOSAIC graphic overlays)
        const std::vector<uint8_t> bufV4 = buildSyntheticSnapshotV4(10u, 0.05f, 123456789LL, 3, 1);
        const NativeSnapshotDiff diffV4 = engine->applyTimelineSnapshot(bufV4.data(), bufV4.size());
        const auto snapV4 = engine->currentTimelineSnapshot();
        snapshotV4Ok = diffV4.applied &&
                       snapV4 != nullptr &&
                       snapV4->version == 10u &&
                       snapV4->overlayClips.size() == 1u &&
                       snapV4->overlayClips[0].mask.type == 3 &&
                       snapV4->overlayClips[0].keyframes.size() == 2u &&
                       snapV4->graphicOverlays.size() == 2u &&
                       snapV4->graphicOverlays[0].layerKind == NativeGraphicOverlayItem::kKindText &&
                       snapV4->graphicOverlays[1].layerKind == NativeGraphicOverlayItem::kKindMosaic &&
                       snapV4->graphicOverlays[1].mosaic.style == 1;

        // Mutating PiP keyframes/mask + Text hash + Mosaic style must trigger 0 video decoder teardowns.
        const std::vector<uint8_t> bufV4Edit = buildSyntheticSnapshotV4(11u, 0.25f, 987654321LL, 4, 2);
        const NativeSnapshotDiff diffV4Edit = engine->applyTimelineSnapshot(bufV4Edit.data(), bufV4Edit.size());
        zeroTeardownV4Ok = diffV4Edit.applied &&
                           diffV4Edit.addedCount == 0 &&
                           diffV4Edit.removedCount == 0 &&
                           diffV4Edit.mediaChangedCount == 0 &&
                           diffV4Edit.graphicOverlaysChanged;

        // v5 round-trip (main-clip anim + keyframes, overlayEffect anim, audio anim + 8x/freeze TimeMap)
        const std::vector<uint8_t> bufV5 = buildSyntheticSnapshotV5(12u, 2, 1, 1);
        const NativeSnapshotDiff diffV5 = engine->applyTimelineSnapshot(bufV5.data(), bufV5.size());
        const auto snapV5 = engine->currentTimelineSnapshot();
        snapshotV5Ok = diffV5.applied &&
                       snapV5 != nullptr &&
                       snapV5->version == 12u &&
                       snapV5->mainClips.size() == 1u &&
                       snapV5->mainClips[0].animation.inType == 2 &&
                       snapV5->mainClips[0].keyframes.size() == 1u &&
                       snapV5->audioItems.size() == 1u &&
                       snapV5->audioItems[0].animation.inType == 1 &&
                       snapV5->audioItems[0].timeMap.segments().size() == 2u &&
                       std::fabs(snapV5->audioItems[0].timeMap.effectiveSpeedAt(500000LL) - 8.0f) < 0.01f &&
                       snapV5->audioItems[0].timeMap.isFreezeAt(2500000LL) &&
                       snapV5->overlayEffects.size() == 1u &&
                       snapV5->overlayEffects[0].animation.inType == 1;

        // Mutating main-clip, filter/effect, and audio animations must produce 0 video decoder teardowns.
        const std::vector<uint8_t> bufV5Edit = buildSyntheticSnapshotV5(13u, 4, 2, 3);
        const NativeSnapshotDiff diffV5Edit = engine->applyTimelineSnapshot(bufV5Edit.data(), bufV5Edit.size());
        zeroTeardownV5Ok = diffV5Edit.applied &&
                           diffV5Edit.addedCount == 0 &&
                           diffV5Edit.removedCount == 0 &&
                           diffV5Edit.mediaChangedCount == 0 &&
                           diffV5Edit.transformOrParamsOnlyCount == 1 &&
                           diffV5Edit.overlayEffectsChanged &&
                           diffV5Edit.audioTopologyChanged;

        // v6 round-trip (main-clip mask + feather + invert + geometry & PiP/Text blendMode)
        const std::vector<uint8_t> bufV6 = buildSyntheticSnapshotV6(14u, 2, 0.45f, true, 3, 7);
        const NativeSnapshotDiff diffV6 = engine->applyTimelineSnapshot(bufV6.data(), bufV6.size());
        const auto snapV6 = engine->currentTimelineSnapshot();
        snapshotV6Ok = diffV6.applied &&
                       snapV6 != nullptr &&
                       snapV6->version == 14u &&
                       snapV6->mainClips.size() == 1u &&
                       snapV6->mainClips[0].mask.type == 2 &&
                       std::fabs(snapV6->mainClips[0].mask.feather - 0.45f) < 0.001f &&
                       snapV6->mainClips[0].mask.invert &&
                       std::fabs(snapV6->mainClips[0].mask.cornerRadius - 0.22f) < 0.001f &&
                       snapV6->overlayClips.size() == 1u &&
                       snapV6->overlayClips[0].blendMode == 3 &&
                       snapV6->graphicOverlays.size() == 1u &&
                       snapV6->graphicOverlays[0].blendMode == 7;

        // Mutating main-clip mask & overlay blend modes must produce 0 video decoder teardowns.
        const std::vector<uint8_t> bufV6Edit = buildSyntheticSnapshotV6(15u, 4, 0.8f, false, 2, 1);
        const NativeSnapshotDiff diffV6Edit = engine->applyTimelineSnapshot(bufV6Edit.data(), bufV6Edit.size());
        zeroTeardownV6Ok = diffV6Edit.applied &&
                           diffV6Edit.addedCount == 0 &&
                           diffV6Edit.removedCount == 0 &&
                           diffV6Edit.mediaChangedCount == 0 &&
                           diffV6Edit.transformOrParamsOnlyCount == 2 &&
                           diffV6Edit.graphicOverlaysChanged;

        engine->seekTo(2500000LL);
        engine->suspendForExport();
        const bool suspendedStateOk = engine->isSuspendedForExport() &&
                                      engine->preservedPlayheadUs() == 2500000LL &&
                                      !engine->play() &&
                                      engine->currentTimelineSnapshot() != nullptr;
        engine->resumeAfterExport();
        const bool resumedStateOk = !engine->isSuspendedForExport() &&
                                    engine->getMasterClockUs() == 2500000LL;
        suspendGuardOk = suspendedStateOk && resumedStateOk;
    }
    registry.destroyEngine(testHandle);
    const bool finalCountRestored = (registry.activeCount() == baselineCount);

    // 3. NativeTimeMap microsecond speed/trim/freeze invariants
    const NativeTimeMap speed2x = NativeTimeMap::fromLinear(1000000LL, 5000000LL, 2, 1, false);
    const bool linearOk = (speed2x.timelineDurationUs() == 2000000LL) &&
                          (speed2x.timelineToSourceUs(500000LL) == 2000000LL) &&
                          (speed2x.sourceToTimelineUs(3000000LL) == 1000000LL);

    std::vector<NativeTimeSegment> freezeSegs(2);
    freezeSegs[0].localTimelineStartUs = 0LL;
    freezeSegs[0].localTimelineEndUs = 1000000LL;
    freezeSegs[0].sourceStartUs = 0LL;
    freezeSegs[0].sourceEndUs = 1000000LL;
    freezeSegs[0].speedNum = 1;
    freezeSegs[0].speedDen = 1;
    freezeSegs[0].isFreeze = false;

    freezeSegs[1].localTimelineStartUs = 1000000LL;
    freezeSegs[1].localTimelineEndUs = 2500000LL;
    freezeSegs[1].sourceStartUs = 1000000LL;
    freezeSegs[1].sourceEndUs = 1000000LL;
    freezeSegs[1].speedNum = 0;
    freezeSegs[1].speedDen = 1;
    freezeSegs[1].isFreeze = true;

    const NativeTimeMap freezeMap = NativeTimeMap::fromSegments(std::move(freezeSegs));
    const bool freezeOk = (freezeMap.timelineDurationUs() == 2500000LL) &&
                          freezeMap.isFreezeAt(1750000LL) &&
                          (freezeMap.timelineToSourceUs(1750000LL) == 1000000LL);

    res.passed = handlesOk && countRestored && finalCountRestored &&
                 snapshotV2Ok && snapshotV3Ok && snapshotV4Ok && snapshotV5Ok && snapshotV6Ok &&
                 zeroTeardownOk && zeroTeardownV4Ok && zeroTeardownV5Ok && zeroTeardownV6Ok &&
                 suspendGuardOk && linearOk && freezeOk;
    oss << "handles5x=" << (handlesOk && countRestored && finalCountRestored ? "OK" : "FAIL")
        << ", snapV2/V3/V4/V5/V6=" << (snapshotV2Ok && snapshotV3Ok && snapshotV4Ok && snapshotV5Ok && snapshotV6Ok ? "OK" : "FAIL")
        << ", zeroTeardown=" << (zeroTeardownOk && zeroTeardownV4Ok && zeroTeardownV5Ok && zeroTeardownV6Ok ? "OK" : "FAIL")
        << ", suspendGuard=" << (suspendGuardOk ? "OK" : "FAIL")
        << ", timeMap(2x+freeze)=" << (linearOk && freezeOk ? "OK" : "FAIL");
    res.summary = oss.str();
    return res;
}

LayerCheckResult checkLayer3AFfmpeg() {
    LayerCheckResult res;
    std::ostringstream oss;

    const std::string avfVer = formatAvVersion(avformat_version());
    const std::string avcVer = formatAvVersion(avcodec_version());
    const std::string swrVer = formatAvVersion(swresample_version());
    const std::string swsVer = formatAvVersion(swscale_version());
    const std::string avuVer = formatAvVersion(avutil_version());

    const bool bsfH264 = (av_bsf_get_by_name("h264_mp4toannexb") != nullptr);
    const bool bsfHevc = (av_bsf_get_by_name("hevc_mp4toannexb") != nullptr);
    const bool bsfAac = (av_bsf_get_by_name("aac_adtstoasc") != nullptr);
    const bool allBsfsOk = bsfH264 && bsfHevc && bsfAac;

    const bool mp4MuxerOk = (av_guess_format("mp4", nullptr, nullptr) != nullptr);
    const bool aacEncOk = (avcodec_find_encoder(AV_CODEC_ID_AAC) != nullptr);

    // Synthetic SwrContext resample: 44.1kHz stereo S16 -> 48kHz stereo FLT
    bool swrOk = false;
    int convertedFrames = 0;
    {
        AVChannelLayout inLayout{};
        AVChannelLayout outLayout{};
        av_channel_layout_default(&inLayout, 2);
        av_channel_layout_default(&outLayout, 2);

        SwrContext* swr = nullptr;
        const int allocRes = swr_alloc_set_opts2(
            &swr,
            &outLayout, AV_SAMPLE_FMT_FLT, 48000,
            &inLayout, AV_SAMPLE_FMT_S16, 44100,
            0, nullptr
        );
        av_channel_layout_uninit(&inLayout);
        av_channel_layout_uninit(&outLayout);

        if (allocRes >= 0 && swr != nullptr && swr_init(swr) >= 0) {
            constexpr int kInFrames = 441; // 10ms @ 44.1kHz
            std::vector<int16_t> inPcm(static_cast<size_t>(kInFrames) * 2);
            for (int i = 0; i < kInFrames; ++i) {
                const double phase = 2.0 * 3.14159265358979323846 * 440.0 * static_cast<double>(i) / 44100.0;
                const auto sample = static_cast<int16_t>(std::sin(phase) * 16000.0);
                inPcm[static_cast<size_t>(i) * 2] = sample;
                inPcm[static_cast<size_t>(i) * 2 + 1] = sample;
            }
            constexpr int kMaxOutFrames = 640;
            std::vector<float> outPcm(static_cast<size_t>(kMaxOutFrames) * 2, 0.0f);
            const uint8_t* inPtrs[1] = {reinterpret_cast<const uint8_t*>(inPcm.data())};
            uint8_t* outPtrs[1] = {reinterpret_cast<uint8_t*>(outPcm.data())};

            convertedFrames = swr_convert(swr, outPtrs, kMaxOutFrames, inPtrs, kInFrames);
            if (convertedFrames > 0) {
                bool anyNonZero = false;
                bool allFinite = true;
                for (int i = 0; i < convertedFrames * 2; ++i) {
                    const float v = outPcm[static_cast<size_t>(i)];
                    if (!std::isfinite(v)) allFinite = false;
                    if (std::fabs(v) > 0.01f) anyNonZero = true;
                }
                swrOk = anyNonZero && allFinite;
            }
        }
        if (swr != nullptr) {
            swr_free(&swr);
        }
    }

    // Batch 1 (C-6): Verify offline AAC encoder priming PTS monotonicity & 44.1kHz mono resampler safety
    bool offlineAacOk = true;
    {
        auto testProfile = [](int32_t sr, int32_t ch) -> bool {
            NativeMasterClock dummyClock;
            NativeAudioMixerPipeline dummyMixer(dummyClock);
            NativeOfflineAudioEncoder enc;
            NativeExportConfig cfg;
            cfg.audioSampleRate = sr;
            cfg.audioChannels = ch;
            cfg.audioBitrateBps = (ch == 1) ? 96000 : 128000;
            cfg.enableAudio = true;
            cfg.syntheticTestTone = true;
            std::string err;
            if (!enc.open(cfg, err)) return false;
            if (enc.initialPaddingSamples() < 0) return false;
            std::vector<NativeEncodedAudioPacket> pkts;
            if (!enc.encodeBatchBuffered(100000LL, 100000LL, dummyMixer, pkts, err)) return false;
            if (!enc.flushBuffered(pkts, err)) return false;
            enc.close();
            if (pkts.size() < 2u) return false;
            for (size_t i = 1; i < pkts.size(); ++i) {
                if (pkts[i].ptsUs <= pkts[i - 1].ptsUs) {
                    return false; // Duplicate or non-monotonic priming PTS detected!
                }
            }
            return true;
        };
        offlineAacOk = testProfile(48000, 2) && testProfile(44100, 1);
    }

    std::string revDiagDetail;
    const bool reverserOk = NativeVideoReverser::runDiagnosticsCheck(revDiagDetail);

    res.passed = allBsfsOk && mp4MuxerOk && aacEncOk && swrOk && offlineAacOk && reverserOk;
    oss << "avf=" << avfVer
        << " avc=" << avcVer
        << " swr=" << swrVer
        << " sws=" << swsVer
        << " avu=" << avuVer
        << " | bsf(h264/hevc/aac)=" << (allBsfsOk ? "OK" : "FAIL")
        << " mp4Mux=" << (mp4MuxerOk ? "OK" : "FAIL")
        << " aacEnc=" << (aacEncOk ? "OK" : "FAIL")
        << " swr44.1->48k=" << (swrOk ? "OK" : "FAIL") << "(" << convertedFrames << "f)"
        << " offlineAacPriming=" << (offlineAacOk ? "OK" : "FAIL")
        << " " << revDiagDetail;
    res.summary = oss.str();
    return res;
}

LayerCheckResult checkLayer3BOboe() {
    LayerCheckResult res;
    std::ostringstream oss;

    NativeMasterClock clock;
    NativeAudioMixerPipeline pipeline(clock);
    NativeOboeMixer mixer(clock, pipeline);

    clock.seekTo(0);
    clock.play();
    const bool started = mixer.startPlayback();

    std::string apiName = "Closed";
    int32_t sr = 0;
    int32_t burst = 0;
    int64_t callbacks = 0;
    int64_t advancedUs = 0;

    if (started) {
        apiName = mixer.audioApiName();
        sr = mixer.activeSampleRate();
        burst = mixer.activeFramesPerBurst();

        // Wait up to 180ms for real-time Oboe callback & MasterClock advancement
        for (int attempt = 0; attempt < 12; ++attempt) {
            std::this_thread::sleep_for(std::chrono::milliseconds(15));
            callbacks = mixer.callbackCount();
            advancedUs = clock.getCurrentTimelineUs();
            if (callbacks >= 2 && advancedUs > 0) {
                break;
            }
        }
    }

    clock.pause();
    mixer.release();
    pipeline.releaseAll();

    // Exercise Feature Batch 3 C++20 Pro Audio DSP Suite (zero-cost bypass, 5-band EQ,
    // all 7 Voice FX, HPF+Expander Denoise, Volume Keyframes, and Sidechain Auto-Ducking)
    bool dspOk = true;
    {
        NativeTrackAudioDsp dsp;
        NativeAudioDspConfig bypassCfg;
        dsp.configure(bypassCfg);
        if (!dsp.isBypassed()) dspOk = false;

        constexpr int32_t kTestFrames = 960; // 20 ms @ 48 kHz
        std::vector<float> buf(static_cast<size_t>(kTestFrames) * 2, 0.0f);
        auto fillTone = [&](float freqHz, float amp) {
            for (int32_t i = 0; i < kTestFrames; ++i) {
                const float s = amp * std::sin(6.2831853f * freqHz * static_cast<float>(i) / 48000.0f);
                buf[static_cast<size_t>(i) * 2] = s;
                buf[static_cast<size_t>(i) * 2 + 1] = s;
            }
        };
        auto allFinite = [&]() -> bool {
            for (float v : buf) {
                if (!std::isfinite(v)) return false;
            }
            return true;
        };

        // 1) 5-Band EQ + Denoise + all 7 Voice FX produce finite non-NaN output
        for (int32_t fx = NativeAudioDspConfig::kVoiceEffectNone; fx <= NativeAudioDspConfig::kVoiceEffectMax; ++fx) {
            NativeAudioDspConfig cfg;
            cfg.eqBandsDb = {4.5f, -2.0f, 1.5f, 3.0f, 5.0f};
            cfg.voiceEffect = fx;
            cfg.noiseReduction = 0.65f;
            dsp.configure(cfg);
            dsp.resetState();
            fillTone(440.0f, 0.35f);
            dsp.processBlock(buf.data(), kTestFrames);
            if (!allFinite()) {
                dspOk = false;
                break;
            }
        }

        // 2) Sidechain auto-ducking rises on speech and resets cleanly on seek
        NativeSidechainDucker ducker;
        std::vector<float> activity(kTestFrames, 0.0f);
        fillTone(300.0f, 0.4f);
        for (int pass = 0; pass < 8; ++pass) {
            ducker.analyzeForeground(buf.data(), kTestFrames, activity.data());
        }
        if (ducker.currentActivity() < 0.5f) dspOk = false;
        ducker.reset();
        if (ducker.currentActivity() != 0.0f) dspOk = false;

        // 3) Volume keyframe piecewise interpolation
        const std::vector<NativeAudioVolumeKeyframe> kfs = {{0, 0.0f}, {1000, 2.0f}};
        const float midVol = evaluateAudioVolumeKeyframes(kfs, 500000LL, 1.0f);
        if (std::fabs(midVol - 1.0f) > 0.001f) dspOk = false;
    }

    // Batch 1 (C-1, C-3, M-2): RingBuffer epoch-barrier flush & paused pre-roll, MasterClock zero-warmupUs
    // & concurrent writer/reader monotonicity, and 5ms offline sub-block parity.
    bool batch1AudioOk = true;
    {
        // (a) RingBuffer: paused seek resets availableRead to 0 and preserves post-seek pre-roll
        NativeAudioRingBuffer rb;
        std::vector<float> preSeek(240u * 2u, 0.25f);
        std::vector<float> postSeek(240u * 2u, 0.75f);
        std::vector<float> outMix(240u * 2u, 0.0f);
        rb.writeFrames(preSeek.data(), 240u);
        rb.requestFlush();
        if (rb.availableRead() != 0u) batch1AudioOk = false;
        rb.commitFlushAtWritePos(/*consumerPlaying=*/false);
        if (rb.availableRead() != 0u) batch1AudioOk = false;
        rb.writeFrames(postSeek.data(), 240u);
        if (rb.availableRead() != 240u) batch1AudioOk = false;
        const uint32_t readPaused = rb.readAndMixAdd(outMix.data(), 240u, 1.0f);
        if (readPaused != 240u || std::fabs(outMix[0] - 0.75f) > 1e-4f) batch1AudioOk = false;

        // (b) RingBuffer: playing seek skips pre-seek without wiping post-seek samples
        rb.writeFrames(preSeek.data(), 240u);
        rb.requestFlush();
        rb.commitFlushAtWritePos(/*consumerPlaying=*/true);
        rb.writeFrames(postSeek.data(), 240u);
        std::fill(outMix.begin(), outMix.end(), 0.0f);
        const uint32_t readPlaying = rb.readAndMixAdd(outMix.data(), 240u, 1.0f);
        if (readPlaying != 240u || std::fabs(outMix[0] - 0.75f) > 1e-4f) batch1AudioOk = false;

        // (c) MasterClock: zero warmupUs startup jump + concurrent monotonic progression
        NativeMasterClock testClock;
        testClock.seekTo(1000000LL);
        testClock.setAudioStreamHealthy(true);
        testClock.play();
        std::this_thread::sleep_for(std::chrono::milliseconds(35));
        testClock.onAudioCallbackRendered(192, 48000, 0); // 4000 us
        const int64_t afterFirstCb = testClock.getCurrentTimelineUs();
        if (afterFirstCb < 1000000LL || afterFirstCb > 1020000LL) {
            batch1AudioOk = false; // Erroneous +warmupUs jump regressed!
        }

        std::atomic<bool> monoOk{true};
        std::atomic<bool> stopWriters{false};
        std::thread writerThread([&]() {
            for (int i = 0; i < 40 && !stopWriters.load(std::memory_order_relaxed); ++i) {
                testClock.setAudioStreamHealthy((i % 2) == 0);
                std::this_thread::yield();
            }
        });
        int64_t prevUs = testClock.getCurrentTimelineUs();
        for (int i = 0; i < 200; ++i) {
            testClock.onAudioCallbackRendered(192, 48000, 0);
            const int64_t curUs = testClock.getCurrentTimelineUs();
            if (curUs < prevUs) {
                monoOk.store(false, std::memory_order_relaxed);
            }
            prevUs = curUs;
        }
        stopWriters.store(true, std::memory_order_relaxed);
        writerThread.join();
        if (!monoOk.load(std::memory_order_relaxed)) batch1AudioOk = false;

        // (d) Offline 5ms (240-frame) sub-block rendering handles arbitrary block sizes cleanly
        NativeAudioMixerPipeline offlinePipeline(testClock);
        std::vector<float> offlineBuf(1024u * 2u, 1.0f);
        offlinePipeline.renderOfflineFrames(0LL, offlineBuf.data(), 1024);
        for (float v : offlineBuf) {
            if (!std::isfinite(v) || std::fabs(v) > 1e-5f) {
                batch1AudioOk = false;
                break;
            }
        }
    }

    // Batch 2 (C-2, C-3, H-3, H-7): Transparent NativeBrickwallLimiter, NativeLatencySmoother spike
    // rejection & monotonic BT latency compensation, and NativeAudioQuirkProfile tiering.
    bool batch2AudioOk = true;
    {
        // (a) NativeBrickwallLimiter: unity below -1.0 dBFS & true ceiling <= -0.3 dBFS on 6x hot sum
        audio_dsp::NativeBrickwallLimiter limiter;
        constexpr int32_t kLimFrames = 480;
        std::vector<float> quietSig(static_cast<size_t>(kLimFrames) * 2u, 0.0f);
        std::vector<float> quietOrig(static_cast<size_t>(kLimFrames) * 2u, 0.0f);
        for (int32_t f = 0; f < kLimFrames; ++f) {
            const float v = 0.85f * std::sin(6.2831853f * 440.0f * static_cast<float>(f) / 48000.0f);
            quietSig[static_cast<size_t>(f) * 2u] = v;
            quietSig[static_cast<size_t>(f) * 2u + 1u] = v;
            quietOrig[static_cast<size_t>(f) * 2u] = v;
            quietOrig[static_cast<size_t>(f) * 2u + 1u] = v;
        }
        limiter.processBlock(quietSig.data(), kLimFrames);
        if (std::fabs(limiter.currentGain() - 1.0f) > 1e-5f) batch2AudioOk = false;
        for (int32_t f = audio_dsp::NativeBrickwallLimiter::kLookaheadFrames; f < kLimFrames; ++f) {
            const int32_t srcF = f - audio_dsp::NativeBrickwallLimiter::kLookaheadFrames;
            if (std::fabs(quietSig[static_cast<size_t>(f) * 2u] - quietOrig[static_cast<size_t>(srcF) * 2u]) > 1e-5f) {
                batch2AudioOk = false;
                break;
            }
        }

        // 6 overlapping hot tracks peaking at 4.8f must never exceed -0.3 dBFS ceiling
        std::vector<float> hotSig(static_cast<size_t>(kLimFrames) * 2u, 0.0f);
        for (int32_t f = 0; f < kLimFrames; ++f) {
            const float v = 4.8f * std::sin(6.2831853f * 1000.0f * static_cast<float>(f) / 48000.0f);
            hotSig[static_cast<size_t>(f) * 2u] = v;
            hotSig[static_cast<size_t>(f) * 2u + 1u] = v;
        }
        limiter.processBlock(hotSig.data(), kLimFrames);
        for (float v : hotSig) {
            if (!std::isfinite(v) || std::fabs(v) > audio_dsp::NativeBrickwallLimiter::kCeilingLinear + 1e-5f) {
                batch2AudioOk = false;
                break;
            }
        }
        limiter.reset();
        if (std::fabs(limiter.currentGain() - 1.0f) > 1e-5f) batch2AudioOk = false;

        // (b) NativeLatencySmoother: 5-sample median + slow EMA rejects MediaTek spikes & converges on BT
        NativeLatencySmoother smoother;
        for (int i = 0; i < 5; ++i) smoother.pushSampleMs(25.0);
        const int64_t beforeSpike = smoother.currentUs();
        const int64_t afterSpike = smoother.pushSampleMs(185.0); // single-sample MediaTek staircase jump
        const int64_t afterInvalid = smoother.pushSampleMs(900.0); // out-of-range > 500ms rejected
        if (std::abs(afterSpike - beforeSpike) > 1000LL || afterInvalid != afterSpike) {
            batch2AudioOk = false;
        }
        for (int i = 0; i < 40; ++i) smoother.pushSampleMs(220.0); // sustained BT A2DP latency
        if (smoother.currentUs() < 180000LL || smoother.currentUs() > 225000LL) {
            batch2AudioOk = false;
        }

        // (c) NativeMasterClock remains strictly monotonic when BT output latency ramps upward
        NativeMasterClock btClock;
        btClock.seekTo(2000000LL);
        btClock.setAudioStreamHealthy(true);
        btClock.play();
        btClock.onAudioCallbackRendered(240, 48000, 0);
        int64_t prevBtUs = btClock.getCurrentTimelineUs();
        for (int i = 0; i < 20; ++i) {
            btClock.setOutputLatencyUs(static_cast<int64_t>(i) * 12000LL); // 0 -> 228 ms ramp
            btClock.onAudioCallbackRendered(240, 48000, 0);
            const int64_t curBtUs = btClock.getCurrentTimelineUs();
            if (curBtUs < prevBtUs) {
                batch2AudioOk = false;
                break;
            }
            prevBtUs = curBtUs;
        }

        // (d) NativeAudioQuirkProfile differentiates budget MediaTek/Unisoc vs flagship HIGH tier
        NativeDeviceIdentity budgetId;
        budgetId.hardware = "mt6765";
        budgetId.boardPlatform = "mt6765";
        budgetId.manufacturer = "Xiaomi";
        budgetId.sdkInt = 31;
        budgetId.totalRamMb = 3072;
        const auto budgetQuirks = NativeDeviceQuirkRegistry::evaluateIdentity(budgetId);
        const auto budgetAudio = NativeDeviceQuirkRegistry::evaluateAudioQuirkProfile(budgetId, budgetQuirks, false);

        NativeDeviceIdentity flagshipId;
        flagshipId.hardware = "qcom";
        flagshipId.boardPlatform = "pineapple";
        flagshipId.socModel = "SM8650";
        flagshipId.manufacturer = "Samsung";
        flagshipId.sdkInt = 35;
        flagshipId.totalRamMb = 12288;
        const auto flagshipQuirks = NativeDeviceQuirkRegistry::evaluateIdentity(flagshipId);
        const auto flagshipAudio = NativeDeviceQuirkRegistry::evaluateAudioQuirkProfile(flagshipId, flagshipQuirks, false);

        if (budgetAudio.preferLowLatency || budgetAudio.initialBurstMultiplier < 3 ||
            !flagshipAudio.preferLowLatency || flagshipAudio.initialBurstMultiplier != 2) {
            batch2AudioOk = false;
        }
    }

    // Batch 3 (H-8, M-4): Background suspend releases all audio decoders & retained FDs while
    // preserving track metadata, and export session pause/resume/cancel lifecycle stays deadlock-free.
    bool batch3AudioOk = true;
    {
        // (a) H-8: NativeAudioMixerPipeline suspendForBackground releases FDs & decoders cleanly
        NativeMasterClock bgClock;
        NativeAudioMixerPipeline bgPipeline(bgClock);
        const int nullFd = ::open("/dev/null", O_RDONLY);
        if (nullFd >= 0) {
            NativeAudioTrackSpec spec;
            spec.fd = nullFd;
            spec.length = 1024;
            spec.timelineStartUs = 0;
            spec.timelineEndUs = 2000000LL;
            spec.sourceInUs = 0;
            spec.volume = 1.0f;
            spec.itemId = "diag-bg-track-1";
            bgPipeline.configureTracks({spec});
            ::close(nullFd);

            // Suspend for background: must release 100% of retained FDs & open decoders while
            // preserving configured track count metadata.
            bgPipeline.suspendForBackground();
            if (!bgPipeline.isSuspended() ||
                bgPipeline.activeDecoderCount() != 0u ||
                bgPipeline.liveSharedFdCount() != 0u ||
                bgPipeline.trackCount() != 1u) {
                batch3AudioOk = false;
            }
            bgPipeline.resumeFromBackground();
            if (bgPipeline.isSuspended()) {
                batch3AudioOk = false;
            }
            bgPipeline.trimIdleDecoders();
            if (bgPipeline.activeDecoderCount() != 0u) {
                batch3AudioOk = false;
            }
            bgPipeline.releaseAll();
            if (bgPipeline.liveSharedFdCount() != 0u || bgPipeline.trackCount() != 0u) {
                batch3AudioOk = false;
            }
        } else {
            batch3AudioOk = false;
        }

        // (b) M-4: NativeExportSession pause/resume/cancel lifecycle never deadlocks
        {
            NativeExportSession pauseTestSession;
            pauseTestSession.pause();
            pauseTestSession.resume();
            pauseTestSession.cancel();
            pauseTestSession.stopAndJoin();
        }
    }

    res.passed = started && callbacks > 0 && advancedUs > 0 && dspOk &&
                 batch1AudioOk && batch2AudioOk && batch3AudioOk;
    oss << "api=" << apiName
        << " sr=" << sr << "Hz"
        << " burst=" << burst
        << " callbacks=" << callbacks
        << " clockAdvUs=" << advancedUs
        << " proDsp=" << (dspOk ? "OK" : "FAIL")
        << " batch1Audio=" << (batch1AudioOk ? "OK" : "FAIL")
        << " batch2Audio=" << (batch2AudioOk ? "OK" : "FAIL")
        << " batch3Audio=" << (batch3AudioOk ? "OK" : "FAIL");
    res.summary = oss.str();
    return res;
}

bool probeNdkNonSecureDecoder(const char* mime, std::string& outName, bool& outSecureRejected) {
    outName.clear();
    outSecureRejected = false;
    AMediaCodec* codec = AMediaCodec_createDecoderByType(mime);
    if (codec == nullptr) {
        return false;
    }
    char* rawName = nullptr;
    if (AMediaCodec_getName(codec, &rawName) == AMEDIA_OK && rawName != nullptr) {
        outName = rawName;
        AMediaCodec_releaseName(codec, rawName);
    } else {
        outName = "unknown";
    }
    AMediaCodec_delete(codec);
    outSecureRejected = NativeDeviceQuirkRegistry::isSecureCodecName(outName);
    return !outSecureRejected;
}

bool probeFfmpegSwDecoder(AVCodecID codecId) {
    const AVCodec* dec = avcodec_find_decoder(codecId);
    if (dec == nullptr) return false;
    AVCodecContext* ctx = avcodec_alloc_context3(dec);
    if (ctx == nullptr) return false;
    const bool ok = (avcodec_open2(ctx, dec, nullptr) >= 0);
    avcodec_free_context(&ctx);
    return ok;
}

LayerCheckResult checkLayer4CodecsAndQuirks() {
    LayerCheckResult res;
    std::ostringstream oss;

    auto& quirksReg = NativeDeviceQuirkRegistry::instance();
    const NativeDeviceIdentity id = quirksReg.currentIdentity();
    const NativeDeviceQuirks q = quirksReg.currentQuirks();

    // 1. Secure codec exclusion policy check
    const bool secureFilterOk =
        NativeDeviceQuirkRegistry::isSecureCodecName("c2.qti.avc.decoder.secure") &&
        !NativeDeviceQuirkRegistry::isHardwareCodecAllowed("c2.qti.avc.decoder.secure") &&
        NativeDeviceQuirkRegistry::isHardwareCodecAllowed("c2.qti.avc.decoder");

    // 2. NDK AMediaCodec non-secure H.264 & HEVC probe
    std::string avcName;
    std::string hevcName;
    bool avcSec = false;
    bool hevcSec = false;
    const bool avcOk = probeNdkNonSecureDecoder("video/avc", avcName, avcSec);
    const bool hevcOk = probeNdkNonSecureDecoder("video/hevc", hevcName, hevcSec);

    // 3. FFmpeg SW fallback decoders (h264 & hevc)
    const bool swH264Ok = probeFfmpegSwDecoder(AV_CODEC_ID_H264);
    const bool swHevcOk = probeFfmpegSwDecoder(AV_CODEC_ID_HEVC);

    // 4. Runtime HW->SW downgrade learner verification (isolated key, cleaned immediately)
    constexpr const char* kTestMime = "video/x-flowcut-diag-test";
    constexpr int32_t kTestLayerId = -991122;
    quirksReg.clearRuntimeFailureForTest(kTestMime, 1920, 1080, kTestLayerId);

    NativeStreamColorInfo testStream;
    testStream.mimeType = kTestMime;
    testStream.width = 1920;
    testStream.height = 1080;
    testStream.bitsPerComponent = 8;

    const bool beforeFailIsHw =
        !quirksReg.isRuntimeForcedSoftware(kTestMime, 1920, 1080, kTestLayerId);
    quirksReg.recordHwCodecFailure(kTestMime, 1920, 1080, kTestLayerId, /*immediateForceSoftware=*/true);
    const NativeDecodeRouteDecision afterDecision =
        quirksReg.decideDecodeRoute(testStream, /*isMainLayer=*/true, kTestLayerId);
    const bool downgradedOk =
        quirksReg.isRuntimeForcedSoftware(kTestMime, 1920, 1080, kTestLayerId) &&
        (afterDecision == NativeDecodeRouteDecision::ForceSoftwareRuntimeLearned);
    quirksReg.clearRuntimeFailureForTest(kTestMime, 1920, 1080, kTestLayerId);
    const bool cleanedOk =
        !quirksReg.isRuntimeForcedSoftware(kTestMime, 1920, 1080, kTestLayerId);
    const bool runtimeDowngradeOk = beforeFailIsHw && downgradedOk && cleanedOk;

    NativePerformanceGovernor perfGovernor;
    perfGovernor.refreshFromDeviceQuirks();

    // 5. Preview Smoothness Upgrade verification:
    //    - Late-frame drop threshold (40 ms) & SW keyframe catch-up (350 ms)
    //    - GL_RENDERER classification (PowerVR Rogue GE8320/GE8300, Mali-G52 MC1, Mali-T830/T720, Adreno 505/506/610)
    //    - Startup tier-locked preview pacing (LOW 540p/30fps/<=5 blur taps vs MID 720p vs HIGH 1080p/60fps)
    //    - Vsync cadence gate (30 fps skips alternate 60 Hz ticks) + Export unscaled full-res parity
    bool smoothnessPolicyOk = true;
    {
        if (video_policy::kLateDropThresholdUs != 40000 ||
            video_policy::kSwKeyframeCatchupThresholdUs != 350000) {
            smoothnessPolicyOk = false;
        }
        const char* kLowGpus[] = {
            "PowerVR Rogue GE8320",
            "PowerVR Rogue GE8300",
            "Mali-G52 MC1",
            "Mali-T830",
            "Mali-T720",
            "Adreno (TM) 505",
            "Adreno (TM) 506",
            "Adreno (TM) 610"
        };
        for (const char* gpu : kLowGpus) {
            NativeDeviceIdentity lowId;
            lowId.glRenderer = gpu;
            lowId.totalRamMb = 8192;
            lowId.is64Bit = true;
            lowId.sdkInt = 33;
            const auto lowQuirks = NativeDeviceQuirkRegistry::evaluateIdentity(lowId);
            const auto lowProf = NativePerformanceGovernor::evaluateProfile(lowId, lowQuirks);
            if (!NativePerformanceGovernor::isLowTierGpuRenderer(gpu) ||
                lowProf.tier != NativePerformanceTier::LOW ||
                lowProf.initialPreviewShortSideCapPx != 540 ||
                std::fabs(lowProf.targetPreviewFps - 30.0f) > 0.1f ||
                !lowProf.reducedBlurTaps ||
                lowProf.maxBlurTaps > 5 ||
                lowProf.maxHwPipSlots != 1) {
                smoothnessPolicyOk = false;
            }
        }
        // MID tier (6 GB, Adreno 618) vs HIGH tier (12 GB, Adreno 750)
        NativeDeviceIdentity midId;
        midId.socModel = "Snapdragon 732G";
        midId.glRenderer = "Adreno (TM) 618";
        midId.totalRamMb = 6144;
        midId.is64Bit = true;
        midId.sdkInt = 33;
        const auto midProf = NativePerformanceGovernor::evaluateProfile(
            midId, NativeDeviceQuirkRegistry::evaluateIdentity(midId)
        );
        if (midProf.tier != NativePerformanceTier::MID ||
            midProf.initialPreviewShortSideCapPx != 720 ||
            std::fabs(midProf.minAdaptivePreviewFps - 30.0f) > 0.1f ||
            std::fabs(midProf.targetPreviewFps - 60.0f) > 0.1f) {
            smoothnessPolicyOk = false;
        }

        NativeDeviceIdentity highId;
        highId.socModel = "SM8650";
        highId.glRenderer = "Adreno (TM) 750";
        highId.totalRamMb = 12288;
        highId.is64Bit = true;
        highId.sdkInt = 35;
        const auto highProf = NativePerformanceGovernor::evaluateProfile(
            highId, NativeDeviceQuirkRegistry::evaluateIdentity(highId)
        );
        if (highProf.tier != NativePerformanceTier::HIGH ||
            highProf.initialPreviewShortSideCapPx != 1080 ||
            std::fabs(highProf.targetPreviewFps - 60.0f) > 0.1f ||
            highProf.reducedBlurTaps ||
            highProf.maxHwPipSlots < 3) {
            smoothnessPolicyOk = false;
        }

        // Verify 30 FPS vsync cadence gate on 60 Hz display renders exactly 30/60 ticks
        int32_t lowDrawn = 0;
        int64_t lastDrawnNs = 0;
        for (int32_t tick = 1; tick <= 60; ++tick) {
            const int64_t vsyncNs = static_cast<int64_t>(tick) * 16666667LL;
            if (NativePerformanceGovernor::shouldDrawOnVsync(vsyncNs, lastDrawnNs, 30.0f)) {
                ++lowDrawn;
                lastDrawnNs = vsyncNs;
            }
        }
        if (lowDrawn != 30) {
            smoothnessPolicyOk = false;
        }

        // Offline export ALWAYS remains full unscaled resolution regardless of preview governor cap
        int32_t expW = 0;
        int32_t expH = 0;
        perfGovernor.resolveRenderDimensions(1080, 1920, /*isExport=*/true, expW, expH);
        if (expW != 1080 || expH != 1920) {
            smoothnessPolicyOk = false;
        }
    }

    // 6. Phase 4 Export NDK non-secure encoder & handle registry check
    std::string avcEncName;
    bool avcEncOk = false;
    {
        AMediaCodec* enc = AMediaCodec_createEncoderByType("video/avc");
        if (enc != nullptr) {
            char* rawName = nullptr;
            if (AMediaCodec_getName(enc, &rawName) == AMEDIA_OK && rawName != nullptr) {
                avcEncName = rawName;
                AMediaCodec_releaseName(enc, rawName);
            } else {
                avcEncName = "unknown";
            }
            AMediaCodec_delete(enc);
            avcEncOk = !NativeDeviceQuirkRegistry::isSecureCodecName(avcEncName);
        }
    }
    auto& expReg = NativeExportHandleRegistry::instance();
    const size_t expBefore = expReg.activeCount();
    const NativeExportHandle expH = expReg.createSession();
    const bool expHandleOk = (expH > 0) && (expReg.find(expH) != nullptr) &&
                             expReg.destroySession(expH) && (expReg.activeCount() == expBefore);

    res.passed = secureFilterOk && avcOk && hevcOk && swH264Ok && swHevcOk &&
                 runtimeDowngradeOk && smoothnessPolicyOk && avcEncOk && expHandleOk;
    oss << "maxHwDec=" << q.maxConcurrentHwDecoders
        << " singleVpu=" << (q.isSingleVpuChipset ? 1 : 0)
        << " swPip=" << (q.preferSoftwarePipDecode ? 1 : 0)
        << " | gov=[" << perfGovernor.formatSummary() << "]"
        << " | smoothness=" << (smoothnessPolicyOk ? "OK" : "FAIL")
        << " | avc=" << (avcOk ? avcName : "FAIL")
        << " hevc=" << (hevcOk ? hevcName : "FAIL")
        << " avcEnc=" << (avcEncOk ? avcEncName : "FAIL")
        << " expReg=" << (expHandleOk ? "OK" : "FAIL")
        << " | swFF(h264/hevc)=" << (swH264Ok && swHevcOk ? "OK" : "FAIL")
        << " hw->swDowngrade=" << (runtimeDowngradeOk ? "OK" : "FAIL")
        << " (api=" << id.sdkInt << ")";
    res.summary = oss.str();
    return res;
}

bool hasGlExtension(const char* targetExt) {
    if (targetExt == nullptr) return false;
    GLint numExt = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &numExt);
    if (numExt > 0) {
        for (GLint i = 0; i < numExt; ++i) {
            const auto* ext = reinterpret_cast<const char*>(glGetStringi(GL_EXTENSIONS, static_cast<GLuint>(i)));
            if (ext != nullptr && std::strcmp(ext, targetExt) == 0) {
                return true;
            }
        }
    }
    const auto* allExt = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
    if (allExt != nullptr && std::strstr(allExt, targetExt) != nullptr) {
        return true;
    }
    return false;
}

LayerCheckResult checkLayer5EglAndGles3() {
    LayerCheckResult res;

    // Run EGL/GLES3 check on a dedicated worker thread so caller thread EGL state is never touched.
    std::thread worker([&res]() {
        std::ostringstream oss;
        NativeEglContext egl;
        if (!egl.initialize() || !egl.makeCurrentPbuffer()) {
            res.passed = false;
            res.summary = "EGL 1.5 / GLES 3.0 offscreen pbuffer initialization FAILED";
            egl.release();
            return;
        }

        const int32_t eglMaj = egl.eglMajor();
        const int32_t eglMin = egl.eglMinor();
        const auto* vendorRaw = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
        const auto* rendererRaw = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
        const auto* versionRaw = reinterpret_cast<const char*>(glGetString(GL_VERSION));
        const std::string vendor = vendorRaw ? vendorRaw : "unknown";
        const std::string renderer = rendererRaw ? rendererRaw : "unknown";
        const std::string version = versionRaw ? versionRaw : "unknown";

        if (!renderer.empty() && renderer != "unknown") {
            NativeDeviceQuirkRegistry::instance().setGlRenderer(renderer);
        }

        GLint majorVer = 0;
        glGetIntegerv(GL_MAJOR_VERSION, &majorVer);
        const bool gles3Ok = (majorVer >= 3);
        const bool oesEssl3 = hasGlExtension("GL_OES_EGL_image_external_essl3");

        // Drain any stale error before shader compile + draw check
        while (glGetError() != GL_NO_ERROR) {}

        NativeGlCompositor compositor;
        const bool shadersOk = compositor.onSurfaceCreated(540);
        compositor.onSurfaceChanged(640, 360, 540);

        std::array<GLuint, NativeGlCompositor::kMaxSlots> oesTex{};
        std::array<GLuint, NativeGlCompositor::kMaxSlots> swTex{};
        glGenTextures(NativeGlCompositor::kMaxSlots, oesTex.data());
        glGenTextures(NativeGlCompositor::kMaxSlots, swTex.data());

        std::array<std::array<float, 16>, NativeGlCompositor::kMaxSlots> identityMats{};
        for (auto& m : identityMats) {
            m.fill(0.0f);
            m[0] = 1.0f; m[5] = 1.0f; m[10] = 1.0f; m[15] = 1.0f;
        }

        std::string phase3Summary;
        bool phase3Ok = false;
        if (shadersOk) {
            compositor.onDrawFrame(oesTex, swTex, identityMats, /*readyMask=*/0u, /*sw2dMask=*/0u);
            glFinish();
            phase3Ok = compositor.runPhase3ADiagnostics(phase3Summary);
        }
        const GLenum drawErr = glGetError();

        glDeleteTextures(NativeGlCompositor::kMaxSlots, oesTex.data());
        glDeleteTextures(NativeGlCompositor::kMaxSlots, swTex.data());
        compositor.release();
        egl.release();

        res.passed = (eglMaj >= 1) && gles3Ok && oesEssl3 && shadersOk && phase3Ok && (drawErr == GL_NO_ERROR);
        oss << "EGL=" << eglMaj << "." << eglMin
            << " GL='" << vendor << " / " << renderer << " / " << version << "'"
            << " | OES_essl3=" << (oesEssl3 ? "OK" : "MISSING")
            << " shaders=" << (shadersOk ? "OK" : "FAIL")
            << " phase3=[" << (phase3Ok ? "OK: " : "FAIL: ") << phase3Summary << "]"
            << " drawGlErr=0x" << std::hex << static_cast<unsigned>(drawErr) << std::dec;
        res.summary = oss.str();
    });
    worker.join();
    return res;
}

} // namespace

std::string NativeFoundationDiagnostics::runAllChecks() {
    const auto t0 = std::chrono::steady_clock::now();

    const NativeDeviceIdentity id = NativeDeviceQuirkRegistry::instance().currentIdentity();
    const MemInfoMb mem = readProcMemInfoMb();

    const LayerCheckResult l12 = checkLayers1And2();
    const LayerCheckResult l3a = checkLayer3AFfmpeg();
    const LayerCheckResult l3b = checkLayer3BOboe();
    const LayerCheckResult l4 = checkLayer4CodecsAndQuirks();
    const LayerCheckResult l5 = checkLayer5EglAndGles3();

    const bool allPass = l12.passed && l3a.passed && l3b.passed && l4.passed && l5.passed;
    const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t0
    ).count();

    std::ostringstream report;
    report << "=== FlowCut 5-Layer Native Foundation Diagnostics ===\n";
    report << "Device: " << (id.manufacturer.empty() ? "unknown" : id.manufacturer)
           << " " << (id.model.empty() ? "unknown" : id.model)
           << " | API " << id.sdkInt
           << " | ABI " << FLOWCUT_ABI_NAME << "\n";
    report << "SoC: platform=" << (id.boardPlatform.empty() ? "n/a" : id.boardPlatform)
           << " hw=" << (id.hardware.empty() ? "n/a" : id.hardware)
           << " soc=" << (id.socModel.empty() ? "n/a" : id.socModel)
           << " | RAM=" << mem.availMb << "/" << mem.totalMb << " MB\n\n";

    report << "[LAYER 1&2] " << (l12.passed ? "PASS" : "FAIL") << " - " << l12.summary << "\n";
    report << "[LAYER 3A]  " << (l3a.passed ? "PASS" : "FAIL") << " - " << l3a.summary << "\n";
    report << "[LAYER 3B]  " << (l3b.passed ? "PASS" : "FAIL") << " - " << l3b.summary << "\n";
    report << "[LAYER 4]   " << (l4.passed ? "PASS" : "FAIL") << " - " << l4.summary << "\n";
    report << "[LAYER 5]   " << (l5.passed ? "PASS" : "FAIL") << " - " << l5.summary << "\n\n";
    report << "OVERALL: " << (allPass ? "PASS" : "FAIL") << " (" << elapsedMs << " ms)";

    const std::string output = report.str();
    __android_log_print(
        allPass ? ANDROID_LOG_INFO : ANDROID_LOG_WARN,
        kLogTag,
        "%s",
        output.c_str()
    );
    return output;
}

} // namespace flowcut
