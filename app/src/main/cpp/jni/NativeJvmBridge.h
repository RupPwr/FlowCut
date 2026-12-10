#pragma once

#include <GLES3/gl3.h>
#include <android/native_window.h>
#include <android/surface_texture.h>
#include <jni.h>

#include <cstdint>

namespace flowcut {

/**
 * Owns a JNI-backed `SurfaceTexture` + NDK `ASurfaceTexture*` + `ANativeWindow*` pair
 * for zero-copy hardware `AMediaCodec` -> `GL_TEXTURE_EXTERNAL_OES` offline export decode.
 */
struct NativeExportSurfaceHandle {
    jobject helperGlobalRef = nullptr;
    ASurfaceTexture* surfaceTexture = nullptr;
    ANativeWindow* nativeWindow = nullptr;

    [[nodiscard]] bool isValid() const noexcept {
        return helperGlobalRef != nullptr &&
               surfaceTexture != nullptr &&
               nativeWindow != nullptr;
    }
};

/**
 * Allocates a Java `NativeExportSurfaceTexture` bound to [oesTexId] on the calling export GL
 * thread, wraps it into an NDK `ASurfaceTexture*`, and acquires its `ANativeWindow*` producer.
 */
bool createExportSurfaceTexture(GLuint oesTexId, NativeExportSurfaceHandle& outHandle);

/** Clears the frame-available latch immediately prior to `AMediaCodec_releaseOutputBuffer(..., true)`. */
void resetExportSurfaceLatch(const NativeExportSurfaceHandle& handle);

/** Blocks up to [timeoutMs] waiting for `SurfaceTexture.OnFrameAvailableListener` to signal arrival. */
bool awaitExportSurfaceFrame(const NativeExportSurfaceHandle& handle, int64_t timeoutMs);

/** Releases the `ANativeWindow*`, `ASurfaceTexture*`, Java `SurfaceTexture`, and JNI global ref. */
void destroyExportSurfaceTexture(NativeExportSurfaceHandle& handle);

} // namespace flowcut
