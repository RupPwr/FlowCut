#include "gl/NativeEglContext.h"

#include <android/log.h>

namespace flowcut {
namespace {
constexpr const char* kEglTag = "FlowCutNativeEgl";
} // namespace

NativeEglContext::~NativeEglContext() {
    release();
}

bool NativeEglContext::initialize() {
    if (isInitialized()) return true;

    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display_ == EGL_NO_DISPLAY) {
        __android_log_print(ANDROID_LOG_ERROR, kEglTag, "eglGetDisplay failed (0x%x)", eglGetError());
        return false;
    }

    EGLint major = 0;
    EGLint minor = 0;
    if (!eglInitialize(display_, &major, &minor)) {
        __android_log_print(ANDROID_LOG_ERROR, kEglTag, "eglInitialize failed (0x%x)", eglGetError());
        display_ = EGL_NO_DISPLAY;
        return false;
    }
    eglMajor_ = static_cast<int32_t>(major);
    eglMinor_ = static_cast<int32_t>(minor);

    const EGLint configAttribs[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 0,
        EGL_STENCIL_SIZE, 0,
        EGL_NONE
    };

    EGLint numConfigs = 0;
    if (!eglChooseConfig(display_, configAttribs, &config_, 1, &numConfigs) || numConfigs <= 0) {
        // Fallback: retry with EGL_OPENGL_ES3_BIT_KHR or ES2-compatible config on unusual OEMs
        const EGLint fallbackAttribs[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_NONE
        };
        if (!eglChooseConfig(display_, fallbackAttribs, &config_, 1, &numConfigs) || numConfigs <= 0) {
            __android_log_print(ANDROID_LOG_ERROR, kEglTag, "eglChooseConfig failed (0x%x)", eglGetError());
            release();
            return false;
        }
    }

    eglGetConfigAttrib(display_, config_, EGL_NATIVE_VISUAL_ID, &nativeVisualId_);

    const EGLint contextAttribs[] = {
        EGL_CONTEXT_CLIENT_VERSION, 3,
        EGL_NONE
    };
    context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, contextAttribs);
    if (context_ == EGL_NO_CONTEXT) {
        __android_log_print(ANDROID_LOG_ERROR, kEglTag, "eglCreateContext(GLES3) failed (0x%x)", eglGetError());
        release();
        return false;
    }

    const EGLint pbufferAttribs[] = {
        EGL_WIDTH, 1,
        EGL_HEIGHT, 1,
        EGL_NONE
    };
    pbufferSurface_ = eglCreatePbufferSurface(display_, config_, pbufferAttribs);
    if (pbufferSurface_ == EGL_NO_SURFACE) {
        __android_log_print(ANDROID_LOG_ERROR, kEglTag, "eglCreatePbufferSurface failed (0x%x)", eglGetError());
        release();
        return false;
    }

    eglPresentationTimeFn_ = reinterpret_cast<PFNEGLPRESENTATIONTIMEANDROIDPROC>(
        eglGetProcAddress("eglPresentationTimeANDROID")
    );

    if (!makeCurrentPbuffer()) {
        __android_log_print(ANDROID_LOG_ERROR, kEglTag, "Initial eglMakeCurrent(pbuffer) failed (0x%x)", eglGetError());
        release();
        return false;
    }

    __android_log_print(
        ANDROID_LOG_INFO,
        kEglTag,
        "NativeEglContext initialized (EGL %d.%d, presentationTime=%d)",
        eglMajor_,
        eglMinor_,
        eglPresentationTimeFn_ != nullptr ? 1 : 0
    );
    return true;
}

bool NativeEglContext::attachWindow(ANativeWindow* window) {
    if (!isInitialized() || window == nullptr) return false;

    detachWindow();

    ANativeWindow_acquire(window);
    if (nativeVisualId_ != 0) {
        ANativeWindow_setBuffersGeometry(window, 0, 0, nativeVisualId_);
    }

    EGLSurface surface = eglCreateWindowSurface(display_, config_, window, nullptr);
    if (surface == EGL_NO_SURFACE) {
        __android_log_print(ANDROID_LOG_ERROR, kEglTag, "eglCreateWindowSurface failed (0x%x)", eglGetError());
        ANativeWindow_release(window);
        makeCurrentPbuffer();
        return false;
    }

    window_ = window;
    windowSurface_ = surface;

    if (!makeCurrentWindow()) {
        __android_log_print(ANDROID_LOG_ERROR, kEglTag, "eglMakeCurrent(window) failed (0x%x)", eglGetError());
        detachWindow();
        return false;
    }

    // Request non-blocking swap interval 1 for smooth vsync alignment
    eglSwapInterval(display_, 1);
    return true;
}

void NativeEglContext::detachWindow() {
    if (display_ != EGL_NO_DISPLAY && windowSurface_ != EGL_NO_SURFACE) {
        // Explicitly unbind the display surface before destroying it so SurfaceFlinger never races.
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(display_, windowSurface_);
        windowSurface_ = EGL_NO_SURFACE;
    }
    if (window_ != nullptr) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
    // Re-bind the 1x1 pbuffer fallback so GL shaders, FBOs, and OES textures stay intact.
    if (display_ != EGL_NO_DISPLAY && pbufferSurface_ != EGL_NO_SURFACE && context_ != EGL_NO_CONTEXT) {
        eglMakeCurrent(display_, pbufferSurface_, pbufferSurface_, context_);
    }
}

bool NativeEglContext::makeCurrentWindow() {
    if (display_ == EGL_NO_DISPLAY || windowSurface_ == EGL_NO_SURFACE || context_ == EGL_NO_CONTEXT) {
        return false;
    }
    return eglMakeCurrent(display_, windowSurface_, windowSurface_, context_) == EGL_TRUE;
}

bool NativeEglContext::makeCurrentPbuffer() {
    if (display_ == EGL_NO_DISPLAY || pbufferSurface_ == EGL_NO_SURFACE || context_ == EGL_NO_CONTEXT) {
        return false;
    }
    return eglMakeCurrent(display_, pbufferSurface_, pbufferSurface_, context_) == EGL_TRUE;
}

bool NativeEglContext::swapBuffers(int64_t presentationTimeNs) {
    if (display_ == EGL_NO_DISPLAY || windowSurface_ == EGL_NO_SURFACE) {
        return false;
    }
    if (presentationTimeNs > 0 && eglPresentationTimeFn_ != nullptr) {
        eglPresentationTimeFn_(display_, windowSurface_, static_cast<EGLnsecsANDROID>(presentationTimeNs));
    }
    const EGLBoolean ok = eglSwapBuffers(display_, windowSurface_);
    if (!ok) {
        const EGLint err = eglGetError();
        if (err == EGL_BAD_SURFACE || err == EGL_BAD_NATIVE_WINDOW) {
            __android_log_print(ANDROID_LOG_WARN, kEglTag, "eglSwapBuffers lost surface (0x%x); detaching", err);
            detachWindow();
        }
        return false;
    }
    return true;
}

void NativeEglContext::queryWindowSize(int32_t& outWidth, int32_t& outHeight) const {
    outWidth = 0;
    outHeight = 0;
    if (display_ == EGL_NO_DISPLAY || windowSurface_ == EGL_NO_SURFACE) return;
    EGLint w = 0;
    EGLint h = 0;
    if (eglQuerySurface(display_, windowSurface_, EGL_WIDTH, &w) &&
        eglQuerySurface(display_, windowSurface_, EGL_HEIGHT, &h)) {
        outWidth = static_cast<int32_t>(w);
        outHeight = static_cast<int32_t>(h);
    }
}

void NativeEglContext::release() {
    if (display_ != EGL_NO_DISPLAY) {
        if (windowSurface_ != EGL_NO_SURFACE) {
            eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            eglDestroySurface(display_, windowSurface_);
            windowSurface_ = EGL_NO_SURFACE;
        }
        if (window_ != nullptr) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (pbufferSurface_ != EGL_NO_SURFACE) {
            eglDestroySurface(display_, pbufferSurface_);
            pbufferSurface_ = EGL_NO_SURFACE;
        }
        if (context_ != EGL_NO_CONTEXT) {
            eglDestroyContext(display_, context_);
            context_ = EGL_NO_CONTEXT;
        }
        eglTerminate(display_);
        display_ = EGL_NO_DISPLAY;
    } else if (window_ != nullptr) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
    config_ = nullptr;
    eglPresentationTimeFn_ = nullptr;
    nativeVisualId_ = 0;
    eglMajor_ = 0;
    eglMinor_ = 0;
}

} // namespace flowcut
