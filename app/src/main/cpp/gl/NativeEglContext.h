#pragma once

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <android/native_window.h>

#include <cstdint>
#include <string>

namespace flowcut {

/**
 * Pure C++ EGL 1.5 / OpenGL ES 3.0 context manager strictly owned by [NativeRenderThread].
 *
 * Lifecycle design:
 *  - `initialize()` creates the EGLDisplay, chooses an RGBA8888 ES3 config, creates the
 *    EGLContext, and allocates a persistent 1x1 pbuffer fallback surface so all GL shaders,
 *    FBOs, and OES textures survive Android SurfaceView detach/recreation without leaking.
 *  - `attachWindow(ANativeWindow*)` acquires the native window, creates the EGLWindowSurface,
 *    and binds it current.
 *  - `detachWindow()` unbinds the window surface (`eglMakeCurrent(NO_SURFACE)`), destroys it,
 *    releases `ANativeWindow*`, and re-binds the pbuffer surface so GL objects stay alive.
 *  - `swapBuffers(presentationTimeNs)` sets `eglPresentationTimeANDROID` when available and
 *    presents the rendered frame.
 */
class NativeEglContext {
public:
    NativeEglContext() = default;
    ~NativeEglContext();

    NativeEglContext(const NativeEglContext&) = delete;
    NativeEglContext& operator=(const NativeEglContext&) = delete;

    bool initialize(bool recordableSurface = false);
    bool attachWindow(ANativeWindow* window);
    void detachWindow();
    bool makeCurrentWindow();
    bool makeCurrentPbuffer();
    bool swapBuffers(int64_t presentationTimeNs = 0);
    void queryWindowSize(int32_t& outWidth, int32_t& outHeight) const;
    /** Queries `glGetString(GL_RENDERER)` once on the current EGL thread. */
    [[nodiscard]] std::string queryGlRenderer() const;
    void release();

    [[nodiscard]] bool isInitialized() const noexcept {
        return display_ != EGL_NO_DISPLAY && context_ != EGL_NO_CONTEXT;
    }

    [[nodiscard]] bool hasWindowSurface() const noexcept {
        return windowSurface_ != EGL_NO_SURFACE && window_ != nullptr;
    }

    [[nodiscard]] int32_t eglMajor() const noexcept { return eglMajor_; }
    [[nodiscard]] int32_t eglMinor() const noexcept { return eglMinor_; }
    [[nodiscard]] const char* eglVersionString() const noexcept { return eglVersionString_; }

private:
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface pbufferSurface_ = EGL_NO_SURFACE;
    EGLSurface windowSurface_ = EGL_NO_SURFACE;
    ANativeWindow* window_ = nullptr;

    PFNEGLPRESENTATIONTIMEANDROIDPROC eglPresentationTimeFn_ = nullptr;
    EGLint nativeVisualId_ = 0;
    int32_t eglMajor_ = 0;
    int32_t eglMinor_ = 0;
    const char* eglVersionString_ = "";
    bool recordableSurface_ = false;
};

} // namespace flowcut
