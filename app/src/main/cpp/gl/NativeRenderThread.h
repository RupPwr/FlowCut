#pragma once

#include <android/choreographer.h>
#include <android/looper.h>
#include <android/native_window.h>
#include <android/surface_texture.h>

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <thread>

#include "audio/NativeMasterClock.h"
#include "core/NativePerformanceGovernor.h"
#include "core/NativeTimelineGraph.h"
#include "gl/NativeEglContext.h"
#include "gl/NativeGlCompositor.h"
#include "gl/NativeImageTextureCache.h"
#include "gl/NativeOverlayTextureCache.h"
#include "gl/NativeSurfaceSlotManager.h"
#include "video/NativeDecoderPool.h"

namespace flowcut {

/**
 * Dedicated C++ EGL 1.5 / OpenGL ES 3.0 render thread exclusively owning [NativeEglContext],
 * [NativeGlCompositor], [NativeImageTextureCache] GL uploads, and GL calls into
 * [NativeSurfaceSlotManager].
 *
 * Key guarantees:
 *  - Zero GL calls ever run on Java/UI/Binder threads.
 *  - Feeds `GL_RENDERER` string to `NativeDeviceQuirkRegistry` immediately upon EGL initialization.
 *  - Driven by NDK `AChoreographer_postFrameCallback64` on an `ALooper` while playing for
 *    vsync-locked frame pacing, and parks at 0% CPU when paused until woken on-demand.
 *  - `detachWindowSync()` blocks the caller strictly until the render thread calls
 *    `eglMakeCurrent(NO_SURFACE)` and releases `ANativeWindow*`.
 */
class NativeRenderThread {
public:
    static constexpr int kTotalSurfaceSlots = NativeSurfaceSlotManager::kTotalSurfaceSlots; // 6

    NativeRenderThread(
        const NativeMasterClock& masterClock,
        const NativeTimelineGraph& timelineGraph,
        NativeImageTextureCache& imageCache,
        NativeOverlayTextureCache& overlayCache,
        NativePerformanceGovernor& perfGovernor,
        NativeDecoderPool& decoderPool,
        NativeGlCompositor& compositor,
        NativeSurfaceSlotManager& surfaceSlots
    );
    ~NativeRenderThread();

    NativeRenderThread(const NativeRenderThread&) = delete;
    NativeRenderThread& operator=(const NativeRenderThread&) = delete;

    /** Starts the render thread and synchronously initializes EGL + GL compositor + 6 surface slots. */
    bool start(int32_t shortSideCapPx);

    /**
     * Synchronously attaches an Android Surface (`ANativeWindow*`) on the render thread,
     * sizes the preview FBO, writes up to [outTexCount] OES texture IDs to [outOesTexIds],
     * and draws one frame.
     */
    bool attachWindowSync(
        ANativeWindow* window,
        int32_t width,
        int32_t height,
        int32_t shortSideCapPx,
        int32_t* outOesTexIds,
        int32_t outTexCount = kTotalSurfaceSlots
    );

    /** Asynchronously resizes the compositor viewport & capped FBO on the render thread. */
    void resizeWindow(int32_t width, int32_t height, int32_t shortSideCapPx);

    /** Synchronous barrier for `SurfaceHolder.Callback.surfaceDestroyed`. */
    void detachWindowSync();

    /** Copies up to [outTexCount] currently allocated OES texture IDs (valid once `start()` succeeded). */
    bool getOesTexIds(int32_t* outOesTexIds, int32_t outTexCount = kTotalSurfaceSlots) const;

    /** Enables or disables continuous `AChoreographer` vsync rendering while playing. */
    void setPlaying(bool playing);

    /** Requests an immediate on-demand frame render (for scrubbing, seeks, snapshot edits, OES/SW updates). */
    void requestRender();

    /** Schedules an asynchronous GL task to execute strictly on `NativeRenderThread` with GL context current. */
    void postGlTask(std::function<void()> fn);

    /** Synchronously tears down GL resources, EGL context, and joins the render thread. */
    void stopSync();

    [[nodiscard]] bool isRunning() const noexcept {
        return running_.load(std::memory_order_acquire);
    }

private:
    struct Command {
        std::function<void()> fn;
        std::mutex* doneMutex = nullptr;
        std::condition_variable* doneCv = nullptr;
        bool* doneFlag = nullptr;
    };

    void threadMain(int32_t initialShortSideCapPx);
    void drainCommands();
    void renderOnce(int64_t presentationTimeNs);
    void scheduleVsyncIfNeeded();
    void wakeLooper();

    void postAsync(std::function<void()> fn);
    bool postSync(std::function<void()> fn);

    static void onChoreographerFrame(int64_t frameTimeNanos, void* data);

    const NativeMasterClock& masterClock_;
    const NativeTimelineGraph& timelineGraph_;
    NativeImageTextureCache& imageCache_;
    NativeOverlayTextureCache& overlayCache_;
    NativePerformanceGovernor& perfGovernor_;
    NativeDecoderPool& decoderPool_;
    NativeGlCompositor& compositor_;
    NativeSurfaceSlotManager& surfaceSlots_;

    NativeEglContext egl_;
    std::thread thread_;

    mutable std::mutex stateMutex_;
    std::condition_variable startCv_;
    bool startCompleted_ = false;
    bool startSucceeded_ = false;
    std::array<int32_t, kTotalSurfaceSlots> oesTexIds_{{0, 0, 0, 0, 0, 0}};

    std::mutex cmdMutex_;
    std::deque<Command> cmdQueue_;

    std::mutex looperMutex_;
    ALooper* looper_ = nullptr;
    AChoreographer* choreographer_ = nullptr; // render-thread only

    std::atomic<bool> running_{false};
    std::atomic<bool> stopRequested_{false};
    std::atomic<bool> playing_{false};
    std::atomic<bool> renderRequested_{false};

    // Render-thread only state
    bool glInitialized_ = false;
    bool vsyncPosted_ = false;
    bool vsyncDue_ = false;
    int64_t lastVsyncTimeNs_ = 0;
    int64_t lastRenderedVsyncNs_ = 0;
};

} // namespace flowcut
