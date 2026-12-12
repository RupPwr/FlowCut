#include "gl/NativeRenderThread.h"

#include <GLES3/gl3.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <string>
#include <utility>

#include "codec/NativeDeviceQuirkRegistry.h"

namespace flowcut {
namespace {
constexpr const char* kRenderTag = "FlowCutNativeRender";
} // namespace

NativeRenderThread::NativeRenderThread(
    const NativeMasterClock& masterClock,
    const NativeTimelineGraph& timelineGraph,
    NativeImageTextureCache& imageCache,
    NativeOverlayTextureCache& overlayCache,
    NativePerformanceGovernor& perfGovernor,
    NativeDecoderPool& decoderPool,
    NativeGlCompositor& compositor,
    NativeSurfaceSlotManager& surfaceSlots
) : masterClock_(masterClock),
    timelineGraph_(timelineGraph),
    imageCache_(imageCache),
    overlayCache_(overlayCache),
    perfGovernor_(perfGovernor),
    decoderPool_(decoderPool),
    compositor_(compositor),
    surfaceSlots_(surfaceSlots) {}

NativeRenderThread::~NativeRenderThread() {
    stopSync();
}

bool NativeRenderThread::start(int32_t shortSideCapPx) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        if (running_.load(std::memory_order_acquire)) {
            return startSucceeded_;
        }
        startCompleted_ = false;
        startSucceeded_ = false;
        stopRequested_.store(false, std::memory_order_release);
    }

    const int32_t safeCap = std::clamp<int32_t>(shortSideCapPx, 240, 1080);
    thread_ = std::thread(&NativeRenderThread::threadMain, this, safeCap);

    std::unique_lock<std::mutex> lock(stateMutex_);
    startCv_.wait(lock, [this]() { return startCompleted_; });
    const bool ok = startSucceeded_;
    lock.unlock();

    if (!ok && thread_.joinable()) {
        thread_.join();
    }
    return ok;
}

void NativeRenderThread::threadMain(int32_t initialShortSideCapPx) {
    ALooper* looper = ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
    if (looper != nullptr) {
        ALooper_acquire(looper);
    }
    {
        std::lock_guard<std::mutex> lock(looperMutex_);
        looper_ = looper;
    }

    choreographer_ = AChoreographer_getInstance();

    bool initOk = egl_.initialize();
    std::array<int32_t, kTotalSurfaceSlots> texIds{{0, 0, 0, 0, 0, 0}};
    if (initOk) {
        // Report GPU renderer string once to NativeDeviceQuirkRegistry strictly on the GL thread,
        // then refresh the performance governor, preview FPS pacing, and GPU cache limits on cold start.
        const std::string rendererStr = egl_.queryGlRenderer();
        if (!rendererStr.empty()) {
            NativeDeviceQuirkRegistry::instance().setGlRenderer(rendererStr);
        }
        perfGovernor_.refreshFromDeviceQuirks();
        overlayCache_.setMaxByteBudget(perfGovernor_.overlayCacheBudgetBytes());
        imageCache_.setMaxCachedTextures(perfGovernor_.imageCacheMaxTextures());
        compositor_.setMaxFboPoolEntries(perfGovernor_.fboPoolMaxEntries());
        decoderPool_.setSwDecodeTier(perfGovernor_.currentTier(), perfGovernor_.activePreviewCapPx());

        const int32_t govCap = perfGovernor_.activePreviewCapPx();
        const int32_t effectiveInitCap = (govCap > 0) ? std::min(initialShortSideCapPx, govCap) : initialShortSideCapPx;
        initOk = compositor_.onSurfaceCreated(effectiveInitCap);
        if (initOk) {
            surfaceSlots_.onGlContextCreated(texIds.data(), kTotalSurfaceSlots);
            glInitialized_ = true;
            __android_log_print(
                ANDROID_LOG_INFO,
                kRenderTag,
                "GPU tier initialized: renderer='%s' %s",
                rendererStr.empty() ? "unknown" : rendererStr.c_str(),
                perfGovernor_.formatSummary().c_str()
            );
        } else {
            egl_.release();
        }
    }

    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        oesTexIds_ = texIds;
        startSucceeded_ = initOk;
        startCompleted_ = true;
        running_.store(initOk, std::memory_order_release);
    }
    startCv_.notify_all();

    if (!initOk) {
        {
            std::lock_guard<std::mutex> lock(looperMutex_);
            if (looper_ != nullptr) {
                ALooper_release(looper_);
                looper_ = nullptr;
            }
        }
        return;
    }

    __android_log_print(
        ANDROID_LOG_INFO,
        kRenderTag,
        "NativeRenderThread started (choreographer=%d, oes=[%d,%d,%d,%d,%d,%d])",
        choreographer_ != nullptr ? 1 : 0,
        texIds[0], texIds[1], texIds[2], texIds[3], texIds[4], texIds[5]
    );

    bool wasPlayingLoop = false;
    while (!stopRequested_.load(std::memory_order_acquire)) {
        drainCommands();
        if (stopRequested_.load(std::memory_order_acquire)) break;

        const bool isPlaying = playing_.load(std::memory_order_acquire);
        const bool justStartedPlaying = isPlaying && !wasPlayingLoop;
        if (justStartedPlaying || !isPlaying) {
            lastRenderedVsyncNs_ = 0;
        }
        wasPlayingLoop = isPlaying;
        const bool hasWindow = egl_.hasWindowSurface();
        const bool onDemand = renderRequested_.exchange(false, std::memory_order_acq_rel);

        // During playback with AChoreographer attached, pace buffer swaps strictly on
        // display vsync callbacks (vsyncDue_) gated by tier-locked FPS (30 FPS LOW / 60 FPS HIGH)
        // so FrameAvailable/SW callbacks never force extra mid-vsync SurfaceFlinger swaps.
        const bool allowOnDemandDraw = !isPlaying || justStartedPlaying || (choreographer_ == nullptr);
        if (hasWindow && (vsyncDue_ || (onDemand && allowOnDemandDraw))) {
            const int64_t presentNs = vsyncDue_ ? lastVsyncTimeNs_ : 0;
            vsyncDue_ = false;
            renderOnce(presentNs);
        }

        if (isPlaying && hasWindow) {
            scheduleVsyncIfNeeded();
        }

        int timeoutMs = -1;
        if (stopRequested_.load(std::memory_order_acquire) ||
            renderRequested_.load(std::memory_order_acquire)) {
            timeoutMs = 0;
        } else if (isPlaying && hasWindow && choreographer_ == nullptr) {
            timeoutMs = std::clamp<int>(
                static_cast<int>(std::lround(perfGovernor_.activePreviewFrameBudgetMs())),
                16,
                40
            );
        }

        int outFd = -1;
        int outEvents = 0;
        void* outData = nullptr;
        const int pollRes = ALooper_pollOnce(timeoutMs, &outFd, &outEvents, &outData);
        if (pollRes == ALOOPER_POLL_TIMEOUT && isPlaying && hasWindow && choreographer_ == nullptr) {
            vsyncDue_ = true;
            lastVsyncTimeNs_ = 0;
        }
    }

    drainCommands();

    if (glInitialized_) {
        egl_.makeCurrentPbuffer();
        overlayCache_.releaseGl();
        imageCache_.releaseGl();
        surfaceSlots_.releaseGl();
        compositor_.release();
        glInitialized_ = false;
    }
    egl_.release();

    running_.store(false, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(looperMutex_);
        if (looper_ != nullptr) {
            ALooper_release(looper_);
            looper_ = nullptr;
        }
    }
    choreographer_ = nullptr;

    __android_log_print(ANDROID_LOG_INFO, kRenderTag, "NativeRenderThread exited cleanly");
}

void NativeRenderThread::drainCommands() {
    std::deque<Command> localQueue;
    {
        std::lock_guard<std::mutex> lock(cmdMutex_);
        localQueue.swap(cmdQueue_);
    }

    while (!localQueue.empty()) {
        Command cmd = std::move(localQueue.front());
        localQueue.pop_front();
        if (cmd.fn) {
            cmd.fn();
        }
        if (cmd.doneMutex != nullptr && cmd.doneCv != nullptr && cmd.doneFlag != nullptr) {
            {
                std::lock_guard<std::mutex> doneLock(*cmd.doneMutex);
                *cmd.doneFlag = true;
            }
            cmd.doneCv->notify_all();
        }
    }
}

void NativeRenderThread::renderOnce(int64_t presentationTimeNs) {
    if (!glInitialized_ || !egl_.hasWindowSurface()) return;
    if (!egl_.makeCurrentWindow()) return;

    if (presentationTimeNs > 0) {
        lastRenderedVsyncNs_ = presentationTimeNs;
    }

    const int64_t tStartNs = NativeMasterClock::monotonicNowNs();
    surfaceSlots_.renderFrame(
        masterClock_, timelineGraph_, imageCache_, overlayCache_, perfGovernor_, decoderPool_, compositor_
    );
    egl_.swapBuffers(presentationTimeNs);

    if (playing_.load(std::memory_order_acquire)) {
        const int64_t elapsedNs = NativeMasterClock::monotonicNowNs() - tStartNs;
        const float elapsedMs = static_cast<float>(elapsedNs) / 1000000.0f;
        const float budgetMs = perfGovernor_.activePreviewFrameBudgetMs();
        if (perfGovernor_.recordPreviewFrameTimeMs(elapsedMs, budgetMs)) {
            decoderPool_.setSwDecodeTier(perfGovernor_.currentTier(), perfGovernor_.activePreviewCapPx());
        }
    }
}

void NativeRenderThread::scheduleVsyncIfNeeded() {
    if (choreographer_ == nullptr || vsyncPosted_) return;
    vsyncPosted_ = true;
    AChoreographer_postFrameCallback64(choreographer_, &NativeRenderThread::onChoreographerFrame, this);
}

void NativeRenderThread::onChoreographerFrame(int64_t frameTimeNanos, void* data) {
    auto* self = static_cast<NativeRenderThread*>(data);
    if (self == nullptr) return;
    self->vsyncPosted_ = false;
    if (self->stopRequested_.load(std::memory_order_acquire)) return;
    if (!self->playing_.load(std::memory_order_acquire)) return;
    const float targetFps = self->perfGovernor_.activePreviewFps();
    if (!NativePerformanceGovernor::shouldDrawOnVsync(frameTimeNanos, self->lastRenderedVsyncNs_, targetFps)) {
        // Tier-locked pacing (e.g., 30 FPS on LOW tier on 60/90/120 Hz display): skip intermediate vsync.
        self->scheduleVsyncIfNeeded();
        return;
    }
    self->vsyncDue_ = true;
    self->lastVsyncTimeNs_ = frameTimeNanos;
}

void NativeRenderThread::wakeLooper() {
    std::lock_guard<std::mutex> lock(looperMutex_);
    if (looper_ != nullptr) {
        ALooper_wake(looper_);
    }
}

void NativeRenderThread::postAsync(std::function<void()> fn) {
    if (!running_.load(std::memory_order_acquire) || stopRequested_.load(std::memory_order_acquire)) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(cmdMutex_);
        cmdQueue_.push_back(Command{std::move(fn), nullptr, nullptr, nullptr});
    }
    wakeLooper();
}

bool NativeRenderThread::postSync(std::function<void()> fn) {
    if (!running_.load(std::memory_order_acquire) || stopRequested_.load(std::memory_order_acquire)) {
        return false;
    }
    if (std::this_thread::get_id() == thread_.get_id()) {
        if (fn) fn();
        return true;
    }

    std::mutex doneMutex;
    std::condition_variable doneCv;
    bool done = false;

    {
        std::lock_guard<std::mutex> lock(cmdMutex_);
        if (!running_.load(std::memory_order_acquire) || stopRequested_.load(std::memory_order_acquire)) {
            return false;
        }
        cmdQueue_.push_back(Command{std::move(fn), &doneMutex, &doneCv, &done});
    }
    wakeLooper();

    std::unique_lock<std::mutex> waitLock(doneMutex);
    doneCv.wait(waitLock, [&done, this]() {
        return done || !running_.load(std::memory_order_acquire);
    });
    return done;
}

bool NativeRenderThread::attachWindowSync(
    ANativeWindow* window,
    int32_t width,
    int32_t height,
    int32_t shortSideCapPx,
    int32_t* outOesTexIds,
    int32_t outTexCount
) {
    if (window == nullptr) return false;
    if (!running_.load(std::memory_order_acquire)) {
        if (!start(shortSideCapPx)) {
            return false;
        }
    }

    ANativeWindow_acquire(window);
    bool attached = false;

    const bool executed = postSync([this, window, width, height, shortSideCapPx, &attached]() {
        attached = egl_.attachWindow(window);
        if (attached) {
            int32_t actualW = width;
            int32_t actualH = height;
            if (actualW <= 0 || actualH <= 0) {
                egl_.queryWindowSize(actualW, actualH);
            }
            if (actualW > 0 && actualH > 0) {
                const int32_t govCap = perfGovernor_.activePreviewCapPx();
                const int32_t effectiveCap = (govCap > 0) ? std::min(shortSideCapPx, govCap) : shortSideCapPx;
                compositor_.onSurfaceChanged(actualW, actualH, effectiveCap);
            }
            renderOnce(0);
            if (playing_.load(std::memory_order_acquire)) {
                scheduleVsyncIfNeeded();
            }
        }
    });

    ANativeWindow_release(window);
    if (!executed || !attached) return false;

    if (outOesTexIds != nullptr && outTexCount > 0) {
        getOesTexIds(outOesTexIds, outTexCount);
    }
    return true;
}

void NativeRenderThread::resizeWindow(int32_t width, int32_t height, int32_t shortSideCapPx) {
    if (width <= 0 || height <= 0) return;
    postAsync([this, width, height, shortSideCapPx]() {
        if (!glInitialized_) return;
        if (egl_.hasWindowSurface()) {
            egl_.makeCurrentWindow();
        } else {
            egl_.makeCurrentPbuffer();
        }
        const int32_t govCap = perfGovernor_.activePreviewCapPx();
        const int32_t effectiveCap = (govCap > 0) ? std::min(shortSideCapPx, govCap) : shortSideCapPx;
        compositor_.onSurfaceChanged(width, height, effectiveCap);
        renderRequested_.store(true, std::memory_order_release);
    });
}

void NativeRenderThread::detachWindowSync() {
    if (!running_.load(std::memory_order_acquire)) return;
    postSync([this]() {
        vsyncDue_ = false;
        egl_.detachWindow();
    });
}

bool NativeRenderThread::getOesTexIds(int32_t* outOesTexIds, int32_t outTexCount) const {
    if (outOesTexIds == nullptr || outTexCount <= 0) return false;
    std::lock_guard<std::mutex> lock(stateMutex_);
    if (!startSucceeded_) return false;
    const int32_t count = std::min<int32_t>(outTexCount, kTotalSurfaceSlots);
    for (int32_t i = 0; i < count; ++i) {
        outOesTexIds[i] = oesTexIds_[i];
    }
    return true;
}

void NativeRenderThread::setPlaying(bool playing) {
    const bool prev = playing_.exchange(playing, std::memory_order_acq_rel);
    if (prev == playing) return;
    if (playing) {
        renderRequested_.store(true, std::memory_order_release);
    } else {
        perfGovernor_.resetSlowFrameStreak();
    }
    wakeLooper();
}

void NativeRenderThread::requestRender() {
    renderRequested_.store(true, std::memory_order_release);
    wakeLooper();
}

void NativeRenderThread::postGlTask(std::function<void()> fn) {
    if (!fn) return;
    postAsync([this, task = std::move(fn)]() {
        if (!glInitialized_) return;
        if (egl_.hasWindowSurface()) {
            egl_.makeCurrentWindow();
        } else {
            egl_.makeCurrentPbuffer();
        }
        task();
    });
}

void NativeRenderThread::stopSync() {
    const bool wasStopped = stopRequested_.exchange(true, std::memory_order_acq_rel);
    playing_.store(false, std::memory_order_release);
    wakeLooper();

    if (thread_.joinable()) {
        if (std::this_thread::get_id() != thread_.get_id()) {
            thread_.join();
        }
    }
    if (!wasStopped) {
        std::deque<Command> leftover;
        {
            std::lock_guard<std::mutex> lock(cmdMutex_);
            leftover.swap(cmdQueue_);
        }
        for (auto& cmd : leftover) {
            if (cmd.doneMutex != nullptr && cmd.doneCv != nullptr && cmd.doneFlag != nullptr) {
                {
                    std::lock_guard<std::mutex> doneLock(*cmd.doneMutex);
                    *cmd.doneFlag = true;
                }
                cmd.doneCv->notify_all();
            }
        }
    }
}

} // namespace flowcut
