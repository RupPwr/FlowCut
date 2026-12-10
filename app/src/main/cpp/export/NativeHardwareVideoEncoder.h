#pragma once

#include <android/native_window.h>
#include <media/NdkMediaCodec.h>

#include <cstdint>
#include <string>

#include "export/NativeExportConfig.h"
#include "export/NativeFfmpegMp4Muxer.h"

namespace flowcut {

/**
 * NDK `AMediaCodec` Surface-Input Hardware/Software Video Encoder for Phase 4 Export.
 *
 * - Supports H.264 (`video/avc`) and H.265 (`video/hevc`).
 * - Strictly excludes `*.secure` codecs via `NativeDeviceQuirkRegistry::isSecureCodecName`.
 * - Honors explicit `preferredEncoderName` from `ExportCapabilities` when provided, or
 *   falls back cleanly across hardware and canonical software encoders (`c2.android.avc.encoder`,
 *   `c2.android.hevc.encoder`, `OMX.google.h264.encoder`).
 * - Progressive format configuration ladder (`primary` -> `compatible` -> `minimal`) matching
 *   FlowCut's cross-device OEM compatibility matrix (BT.709 SDR tags, `max-bframes=0`, VBR/CBR).
 * - Exposes `ANativeWindow* inputSurface()` for zero-copy EGL -> `AMediaCodec` rendering.
 */
class NativeHardwareVideoEncoder {
public:
    NativeHardwareVideoEncoder() = default;
    ~NativeHardwareVideoEncoder();

    NativeHardwareVideoEncoder(const NativeHardwareVideoEncoder&) = delete;
    NativeHardwareVideoEncoder& operator=(const NativeHardwareVideoEncoder&) = delete;

    bool open(const NativeExportConfig& config, std::string& outError);

    /** Non-owning pointer valid while encoder is open (`NativeEglContext::attachWindow` acquires its own ref). */
    [[nodiscard]] ANativeWindow* inputSurface() const noexcept { return inputSurface_; }

    /**
     * Drains available output buffers from `AMediaCodec` into [muxer].
     * When [waitForEos] is true, blocks cleanly (with safety deadline) until EOS arrives.
     */
    bool drainOutput(NativeFfmpegMp4Muxer& muxer, bool waitForEos, std::string& outError);

    /** Signals EOS on the surface input after the final `eglSwapBuffers`. */
    bool signalEndOfInputStream(std::string& outError);

    void close();

    [[nodiscard]] bool isOpen() const noexcept { return codec_ != nullptr; }
    [[nodiscard]] const std::string& activeCodecName() const noexcept { return activeCodecName_; }
    [[nodiscard]] bool activeCodecIsHardware() const noexcept { return activeCodecIsHardware_; }

private:
    bool tryCreateAndConfigure(
        const std::string& explicitName,
        const char* mime,
        const NativeExportConfig& config,
        std::string& outError
    );
    bool configureFormatLadder(
        AMediaCodec*& codec,
        const std::string& explicitName,
        const char* mime,
        const NativeExportConfig& config,
        bool isHardware
    );
    static bool isSoftwareEncoderName(const std::string& name) noexcept;

    AMediaCodec* codec_ = nullptr;
    ANativeWindow* inputSurface_ = nullptr;
    std::string activeCodecName_;
    bool activeCodecIsHardware_ = true;
    bool started_ = false;
    bool eosSignaled_ = false;
    bool outputEos_ = false;
    int64_t lastOutputPtsUs_ = -1;
};

} // namespace flowcut
