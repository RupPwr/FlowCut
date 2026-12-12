#include "export/NativeExportSession.h"

#include <GLES3/gl3.h>
#include <android/log.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <mutex>
#include <sstream>
#include <thread>
#include <unordered_set>

#include "audio/NativeAudioMixerPipeline.h"
#include "audio/NativeMasterClock.h"
#include "codec/NativeDeviceQuirkRegistry.h"
#include "core/NativePerformanceGovernor.h"
#include "export/NativeFfmpegMp4Muxer.h"
#include "export/NativeHardwareVideoEncoder.h"
#include "export/NativeOfflineAudioEncoder.h"
#include "export/NativeOfflineVideoDecoder.h"
#include "gl/NativeEglContext.h"
#include "gl/NativeGlCompositor.h"

namespace flowcut {
namespace {

constexpr const char* kLogTag = "FlowCutNativeExport";
constexpr std::array<float, 16> kIdentityMat4 = {
    1.0f, 0.0f, 0.0f, 0.0f,
    0.0f, 1.0f, 0.0f, 0.0f,
    0.0f, 0.0f, 1.0f, 0.0f,
    0.0f, 0.0f, 0.0f, 1.0f
};

int64_t resolveFdSize(int fd, int64_t requested) {
    if (requested > 0) return requested;
    struct stat st {};
    if (::fstat(fd, &st) == 0 && st.st_size > 0) return static_cast<int64_t>(st.st_size);
    return -1;
}

std::mutex gLastExportMetricsMutex;
NativeLastExportMetrics gLastExportMetrics{};

} // namespace

NativeExportSession::NativeExportSession() {
    // Default conservative budget before runWorker() resolves exact device-tier + lowMemoryMode budget
    overlayCache_.setMaxByteBudget(128LL * 1024LL * 1024LL);
}

NativeExportSession::~NativeExportSession() {
    stopAndJoin();
    closeStagedFds();
}

void NativeExportSession::closeStagedFds() {
    std::lock_guard<std::mutex> lock(stateMutex_);
    stagedMediaFds_.clear();
    stagedAudioTracks_.clear();
    stagedAudioFds_.clear();
    sharedFdPool_.clearWeakIndex();
}

bool NativeExportSession::applyTimelineSnapshot(const uint8_t* data, size_t size) {
    if (data == nullptr || size == 0) return false;
    auto parsed = std::make_shared<NativeTimelineSnapshot>();
    if (!NativeTimelineSnapshot::deserialize(data, size, *parsed)) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Export snapshot parse failed (size=%zu)", size);
        return false;
    }
    std::lock_guard<std::mutex> lock(stateMutex_);
    if (started_) return false;
    snapshot_ = std::move(parsed);
    return true;
}

bool NativeExportSession::registerMediaFd(const std::string& mediaKey, int fd, int64_t length) {
    if (mediaKey.empty() || fd < 0) return false;
    auto sharedFd = sharedFdPool_.acquire(fd, mediaKey);
    if (!sharedFd || !sharedFd->valid()) return false;
    const int resolvedFd = sharedFd->fd();
    const int64_t resolvedLen = resolveFdSize(resolvedFd, length);

    // Also register with NativeImageTextureCache so still images / freeze frames can open via FD
    imageCache_.registerFdSource(mediaKey, resolvedFd, resolvedLen);

    std::lock_guard<std::mutex> lock(stateMutex_);
    if (started_) {
        return false;
    }
    stagedMediaFds_[mediaKey] = StagedFd{std::move(sharedFd), resolvedLen};
    return true;
}

bool NativeExportSession::configureAudioTracks(const std::vector<NativeAudioTrackSpec>& specs) {
    std::vector<NativeAudioTrackSpec> duped;
    std::vector<std::shared_ptr<NativeSharedFd>> sharedFds;
    duped.reserve(specs.size());
    sharedFds.reserve(specs.size());
    for (const auto& s : specs) {
        if (s.fd < 0 || s.timelineEndUs <= s.timelineStartUs) continue;
        auto sharedFd = sharedFdPool_.acquire(s.fd);
        if (!sharedFd || !sharedFd->valid()) continue;
        NativeAudioTrackSpec copy = s;
        copy.fd = sharedFd->fd();
        copy.length = resolveFdSize(sharedFd->fd(), s.length);
        duped.push_back(copy);
        sharedFds.push_back(std::move(sharedFd));
    }

    std::lock_guard<std::mutex> lock(stateMutex_);
    if (started_) {
        return false;
    }
    stagedAudioTracks_ = std::move(duped);
    stagedAudioFds_ = std::move(sharedFds);
    return true;
}

bool NativeExportSession::stageOverlayTexture(
    const std::string& overlayId,
    int64_t contentHash,
    const uint8_t* rgbaPixels,
    int32_t width,
    int32_t height,
    int32_t strideBytes,
    bool premultipliedAlpha
) {
    return overlayCache_.stageRgbaUpload(
        overlayId, contentHash, rgbaPixels, width, height, strideBytes, premultipliedAlpha
    );
}

bool NativeExportSession::start(const NativeExportConfig& config) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        if (started_ || !snapshot_) {
            return false;
        }
        if (config.outputPath.empty() || config.width < 16 || config.height < 16 || config.fps <= 0) {
            return false;
        }
        config_ = config;
        started_ = true;
        paused_ = false;
        cancelRequested_.store(false, std::memory_order_release);
        thermalPaceDelayMs_.store(std::clamp(config.thermalPaceDelayMs, 0, 100), std::memory_order_release);
        pendingTrimLevel_.store(-1, std::memory_order_release);
    }

    {
        std::lock_guard<std::mutex> lock(progressMutex_);
        progress_ = NativeExportProgress{};
        progress_.state = static_cast<int32_t>(NativeExportState::Running);
    }

    workerThread_ = std::thread(&NativeExportSession::runWorker, this);
    return true;
}

void NativeExportSession::pause() {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        if (!started_ || cancelRequested_.load(std::memory_order_acquire)) return;
        paused_ = true;
    }
    {
        std::lock_guard<std::mutex> lock(progressMutex_);
        if (progress_.state == static_cast<int32_t>(NativeExportState::Running)) {
            progress_.state = static_cast<int32_t>(NativeExportState::Paused);
            progress_.etaMs = -1;
        }
    }
}

void NativeExportSession::resume() {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        if (!started_ || !paused_) return;
        paused_ = false;
    }
    {
        std::lock_guard<std::mutex> lock(progressMutex_);
        if (progress_.state == static_cast<int32_t>(NativeExportState::Paused)) {
            progress_.state = static_cast<int32_t>(NativeExportState::Running);
        }
    }
    pauseCv_.notify_all();
}

void NativeExportSession::cancel() {
    cancelRequested_.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        paused_ = false;
    }
    pauseCv_.notify_all();
}

void NativeExportSession::stopAndJoin() {
    cancel();
    if (workerThread_.joinable()) {
        workerThread_.join();
    }
    imageCache_.shutdown();
}

void NativeExportSession::setThermalPaceDelayMs(int32_t delayMs) noexcept {
    thermalPaceDelayMs_.store(std::clamp<int32_t>(delayMs, 0, 100), std::memory_order_release);
}

void NativeExportSession::requestTrimMemory(int32_t level) noexcept {
    const int32_t clamped = std::clamp<int32_t>(level, 0, 2);
    int32_t prev = pendingTrimLevel_.load(std::memory_order_acquire);
    while (clamped > prev &&
           !pendingTrimLevel_.compare_exchange_weak(
               prev, clamped, std::memory_order_acq_rel, std::memory_order_acquire)) {
    }
}

NativeExportProgress NativeExportSession::getProgress() const {
    std::lock_guard<std::mutex> lock(progressMutex_);
    return progress_;
}

NativeLastExportMetrics NativeExportSession::lastCompletedExportMetrics() {
    std::lock_guard<std::mutex> lock(gLastExportMetricsMutex);
    return gLastExportMetrics;
}

bool NativeExportSession::waitIfPausedOrCancelled() {
    if (cancelRequested_.load(std::memory_order_acquire)) return false;
    std::unique_lock<std::mutex> lock(stateMutex_);
    if (!paused_) return !cancelRequested_.load(std::memory_order_acquire);
    pauseCv_.wait(lock, [&]() {
        return !paused_ || cancelRequested_.load(std::memory_order_acquire);
    });
    return !cancelRequested_.load(std::memory_order_acquire);
}

void NativeExportSession::setStateFailed(int32_t errorCode, const std::string& message) {
    __android_log_print(ANDROID_LOG_WARN, kLogTag, "Export failed (code=%d): %s", errorCode, message.c_str());
    std::lock_guard<std::mutex> lock(progressMutex_);
    progress_.state = static_cast<int32_t>(NativeExportState::Failed);
    progress_.errorCode = errorCode;
    progress_.errorMessage = message;
    progress_.etaMs = -1;
}

void NativeExportSession::setStateCancelled() {
    std::lock_guard<std::mutex> lock(progressMutex_);
    progress_.state = static_cast<int32_t>(NativeExportState::Cancelled);
    progress_.errorCode = 0;
    progress_.errorMessage = "Export cancelled.";
    progress_.etaMs = -1;
}

void NativeExportSession::runWorker() {
    const auto exportStartMono = std::chrono::steady_clock::now();

    std::shared_ptr<NativeTimelineSnapshot> snap;
    NativeExportConfig cfg;
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        snap = snapshot_;
        cfg = config_;
    }

    if (!snap || snap->totalDurationUs <= 0) {
        setStateFailed(1, "Timeline snapshot is empty");
        return;
    }

    const int32_t fps = std::clamp(cfg.fps, 15, 120);
    const int64_t totalDurationUs = snap->totalDurationUs;
    const int64_t totalFrames = std::max<int64_t>(
        1,
        static_cast<int64_t>(std::llround((static_cast<double>(totalDurationUs) * static_cast<double>(fps)) / 1000000.0))
    );

    {
        std::lock_guard<std::mutex> lock(progressMutex_);
        progress_.totalFrames = totalFrames;
        progress_.renderedFrames = 0;
        progress_.progress = 0.0f;
    }

    // All RAII export resources live strictly on this worker thread and unwind cleanly on ANY exit.
    NativeEglContext egl;
    NativeGlCompositor compositor;
    NativeFfmpegMp4Muxer muxer;
    NativeHardwareVideoEncoder videoEncoder;
    NativeMasterClock dummyClock;
    NativeAudioMixerPipeline offlineAudioMixer(dummyClock);
    NativeOfflineAudioEncoder audioEncoder;
    std::unordered_map<int32_t, std::unique_ptr<NativeOfflineVideoDecoder>> videoDecoders;
    GLuint syntheticClipTex = 0u;

    std::mutex audioQueueMutex;
    std::condition_variable audioQueueCv;
    std::deque<NativeEncodedAudioPacket> encodedAudioQueue;
    std::atomic<bool> audioWorkerStop{false};
    bool audioWorkerFailed = false;
    std::string audioWorkerErr;
    std::thread audioThread;

    auto cleanupAll = [&](bool abortOutput) {
        audioWorkerStop.store(true, std::memory_order_release);
        audioQueueCv.notify_all();
        pauseCv_.notify_all();
        if (audioThread.joinable()) {
            audioThread.join();
        }
        if (egl.isInitialized()) {
            egl.makeCurrentPbuffer();
            for (auto& kv : videoDecoders) {
                if (kv.second) kv.second->releaseGl();
            }
            if (syntheticClipTex != 0u) {
                glDeleteTextures(1, &syntheticClipTex);
                syntheticClipTex = 0u;
            }
            overlayCache_.releaseGl();
            imageCache_.releaseGl();
            compositor.release();
        }
        for (auto& kv : videoDecoders) {
            if (kv.second) kv.second->close();
        }
        videoDecoders.clear();
        imageCache_.shutdown();
        audioEncoder.close();
        offlineAudioMixer.releaseAll();
        egl.detachWindow();
        videoEncoder.close();
        egl.release();
        if (abortOutput) {
            muxer.abortAndCleanup();
        }
    };

    std::string errMsg;

    // 1. Open FFmpeg MP4 muxer
    if (!muxer.open(cfg, errMsg)) {
        cleanupAll(true);
        setStateFailed(10, errMsg);
        return;
    }

    // 2. Open FFmpeg AAC encoder and run offline audio mix + encode concurrently with video pipeline
    if (cfg.enableAudio) {
        std::vector<NativeAudioTrackSpec> enrichedAudio;
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            enrichedAudio = stagedAudioTracks_;
        }
        NativeAudioMixerPipeline::attachSnapshotMetadata(enrichedAudio, *snap);

        if (!audioEncoder.open(cfg, errMsg)) {
            cleanupAll(true);
            setStateFailed(11, errMsg);
            return;
        }
        muxer.setAudioCodecConfig(
            audioEncoder.extradata(),
            audioEncoder.extradataSize(),
            audioEncoder.initialPaddingSamples()
        );

        audioThread = std::thread([&, enrichedAudio = std::move(enrichedAudio)]() {
            offlineAudioMixer.configureTracksOffline(enrichedAudio, snap->transitions);
            constexpr int64_t kWorkerBatchUs = 200000LL;
            for (int64_t t = kWorkerBatchUs; ; t += kWorkerBatchUs) {
                if (cancelRequested_.load(std::memory_order_acquire) ||
                    audioWorkerStop.load(std::memory_order_acquire)) {
                    break;
                }
                // Respect export pause() cleanly on audioThread (`M-4`) so pausing halts audio
                // decode/mix/AAC encoding too without busy-spinning or deadlocking on resume/cancel.
                {
                    std::unique_lock<std::mutex> pauseLk(stateMutex_);
                    pauseCv_.wait(pauseLk, [&]() {
                        return !paused_ ||
                               cancelRequested_.load(std::memory_order_acquire) ||
                               audioWorkerStop.load(std::memory_order_acquire);
                    });
                }
                if (cancelRequested_.load(std::memory_order_acquire) ||
                    audioWorkerStop.load(std::memory_order_acquire)) {
                    break;
                }
                {
                    std::unique_lock<std::mutex> lk(audioQueueMutex);
                    audioQueueCv.wait(lk, [&]() {
                        return cancelRequested_.load(std::memory_order_acquire) ||
                               audioWorkerStop.load(std::memory_order_acquire) ||
                               encodedAudioQueue.size() < 256u;
                    });
                    if (cancelRequested_.load(std::memory_order_acquire) ||
                        audioWorkerStop.load(std::memory_order_acquire)) {
                        break;
                    }
                }
                // Re-check pause state after waking from queue backpressure before encoding next batch.
                {
                    std::unique_lock<std::mutex> pauseLk(stateMutex_);
                    pauseCv_.wait(pauseLk, [&]() {
                        return !paused_ ||
                               cancelRequested_.load(std::memory_order_acquire) ||
                               audioWorkerStop.load(std::memory_order_acquire);
                    });
                }
                if (cancelRequested_.load(std::memory_order_acquire) ||
                    audioWorkerStop.load(std::memory_order_acquire)) {
                    break;
                }
                const int64_t target = std::min(t, totalDurationUs);
                std::vector<NativeEncodedAudioPacket> batch;
                std::string localErr;
                if (!audioEncoder.encodeBatchBuffered(target, totalDurationUs, offlineAudioMixer, batch, localErr)) {
                    std::lock_guard<std::mutex> lk(audioQueueMutex);
                    audioWorkerFailed = true;
                    audioWorkerErr = localErr;
                    break;
                }
                if (target >= totalDurationUs) {
                    if (!audioEncoder.flushBuffered(batch, localErr)) {
                        std::lock_guard<std::mutex> lk(audioQueueMutex);
                        audioWorkerFailed = true;
                        audioWorkerErr = localErr;
                        break;
                    }
                }
                if (!batch.empty()) {
                    std::lock_guard<std::mutex> lk(audioQueueMutex);
                    for (auto& pkt : batch) {
                        encodedAudioQueue.push_back(std::move(pkt));
                    }
                    audioQueueCv.notify_all();
                }
                if (target >= totalDurationUs) {
                    break;
                }
            }
            audioQueueCv.notify_all();
        });
    }

    // 3. Open NDK AMediaCodec surface-input video encoder
    if (!videoEncoder.open(cfg, errMsg)) {
        cleanupAll(true);
        setStateFailed(12, errMsg);
        return;
    }

    {
        std::lock_guard<std::mutex> lock(progressMutex_);
        progress_.activeEncoderName = videoEncoder.activeCodecName();
        progress_.activeEncoderIsHardware = videoEncoder.activeCodecIsHardware();
    }

    // 4. Initialize isolated EGL 1.5 / GLES 3.0 context with EGL_RECORDABLE_ANDROID and bind encoder surface
    if (!egl.initialize(/*recordableSurface=*/true)) {
        cleanupAll(true);
        setStateFailed(13, "Export EGL 1.5 initialization failed");
        return;
    }
    if (!egl.attachWindow(videoEncoder.inputSurface())) {
        cleanupAll(true);
        setStateFailed(14, "Export EGL attachWindow(AMediaCodec input surface) failed");
        return;
    }

    const auto& quirkReg = NativeDeviceQuirkRegistry::instance();
    const NativePerformanceProfile exportProfile = NativePerformanceGovernor::evaluateProfile(
        quirkReg.currentIdentity(), quirkReg.currentQuirks()
    );
    const NativePerformanceTier effectiveTier = cfg.lowMemoryMode
        ? NativePerformanceTier::LOW
        : exportProfile.tier;
    overlayCache_.setMaxByteBudget(
        NativePerformanceGovernor::exportOverlayCacheBudgetBytes(exportProfile.tier, cfg.lowMemoryMode)
    );
    imageCache_.setMaxCachedTextures(
        NativePerformanceGovernor::imageCacheMaxTextures(effectiveTier)
    );
    compositor.setMaxFboPoolEntries(
        NativePerformanceGovernor::fboPoolMaxEntries(effectiveTier)
    );

    const int32_t maxRenderSide = std::max(cfg.width, cfg.height);
    if (!compositor.onSurfaceCreated(maxRenderSide)) {
        cleanupAll(true);
        setStateFailed(15, "Export NativeGlCompositor initialization failed");
        return;
    }
    compositor.onSurfaceChanged(cfg.width, cfg.height, maxRenderSide);

    // Upload all staged full-export-resolution Text/Sticker/Image overlays once on the export GL thread
    overlayCache_.drainPendingOnGlThread();

    // Pre-decode any still image / freeze-frame clips synchronously before frame 0
    std::mutex imgReadyMutex;
    std::condition_variable imgReadyCv;
    imageCache_.setTextureReadyCallback([&]() {
        imgReadyCv.notify_all();
    });

    for (const auto& mc : snap->mainClips) {
        const bool isFreeze = mc.timeMap.isFreezeAt(0);
        if (!mc.isStill && !isFreeze) continue;
        const int64_t freezeSrcUs = isFreeze ? mc.timeMap.timelineToSourceUs(0) : 0;
        const std::string cacheKey = NativeImageTextureCache::makeCacheKey(
            mc.mediaUri, mc.isStill, isFreeze, freezeSrcUs
        );
        // If caller registered FD under mediaUri or stableKey, forward to exact cacheKey too
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            auto it = stagedMediaFds_.find(mc.stableKey);
            if (it == stagedMediaFds_.end()) it = stagedMediaFds_.find(mc.mediaUri);
            if (it != stagedMediaFds_.end() && it->second.sharedFd && it->second.sharedFd->valid()) {
                imageCache_.registerFdSource(cacheKey, it->second.sharedFd->fd(), it->second.length);
            }
        }
        const auto waitStart = std::chrono::steady_clock::now();
        while (!cancelRequested_.load(std::memory_order_acquire)) {
            const NativeCachedImageTexture tex = imageCache_.resolveOrRequestOnGlThread(
                cacheKey, mc.mediaUri, mc.isStill, isFreeze, freezeSrcUs, mc.rotation
            );
            if (tex.valid()) break;
            if (std::chrono::steady_clock::now() - waitStart > std::chrono::seconds(3)) break;
            std::unique_lock<std::mutex> lk(imgReadyMutex);
            imgReadyCv.wait_for(lk, std::chrono::milliseconds(15));
        }
    }

    // Synthetic clip texture fallback ONLY when running standalone C++ smoke test (mediaUri == "synthetic://")
    const bool hasSyntheticClip = std::any_of(
        snap->mainClips.begin(),
        snap->mainClips.end(),
        [](const NativeVideoItem& c) { return c.mediaUri.rfind("synthetic://", 0) == 0; }
    );
    if (hasSyntheticClip) {
        glGenTextures(1, &syntheticClipTex);
        std::vector<uint8_t> pixels(128u * 128u * 4u);
        for (int y = 0; y < 128; ++y) {
            for (int x = 0; x < 128; ++x) {
                const size_t idx = (static_cast<size_t>(y) * 128u + static_cast<size_t>(x)) * 4u;
                pixels[idx + 0] = static_cast<uint8_t>((x * 2) & 0xFF);
                pixels[idx + 1] = static_cast<uint8_t>((y * 2) & 0xFF);
                pixels[idx + 2] = 196u;
                pixels[idx + 3] = 255u;
            }
        }
        glBindTexture(GL_TEXTURE_2D, syntheticClipTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 128, 128, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
        glBindTexture(GL_TEXTURE_2D, 0);
    }

    // Helper: lazily open or retrieve a frame-exact offline decoder for a video clip/PiP item
    const bool forceSwDecode = cfg.forceSoftwareDecode || (cfg.retryPass >= 1) || cfg.lowMemoryMode;
    const NativeDeviceQuirks deviceQuirks = NativeDeviceQuirkRegistry::instance().currentQuirks();
    const int32_t effectiveHwCap = NativeDeviceQuirkRegistry::instance().resolveEffectiveHwDecoderCap(4);
    auto resolveOrOpenVideoDecoder = [&](const NativeVideoItem& item) -> NativeOfflineVideoDecoder* {
        if (item.isStill || item.timeMap.isFreezeAt(0) || item.mediaUri.rfind("synthetic://", 0) == 0) {
            return nullptr;
        }
        auto it = videoDecoders.find(item.itemId);
        if (it != videoDecoders.end()) {
            return it->second.get();
        }
        int fd = -1;
        int64_t fdLen = -1;
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            auto fdIt = stagedMediaFds_.find(item.stableKey);
            if (fdIt == stagedMediaFds_.end()) fdIt = stagedMediaFds_.find(item.mediaUri);
            if (fdIt != stagedMediaFds_.end() && fdIt->second.sharedFd && fdIt->second.sharedFd->valid()) {
                fd = fdIt->second.sharedFd->fd();
                fdLen = fdIt->second.length;
            }
        }

        // Count active HW decoders so PiP clips use zero-copy HW decode on Pass 0 whenever
        // NativeDeviceQuirkRegistry confirms available HW slots (routing only overflow/constrained PiPs to SW).
        int32_t activeHwDecoders = 0;
        for (const auto& kv : videoDecoders) {
            if (kv.second && kv.second->isUsingHardware()) {
                ++activeHwDecoders;
            }
        }
        // Reserve 1 HW slot for the HW video encoder + Main A (2 total reserved when checking PiP)
        const int32_t reservedMainAndEncoderSlots = videoEncoder.activeCodecIsHardware() ? 2 : 1;
        const bool routePipToSw = !item.isMain && (
            NativeDeviceQuirkRegistry::shouldRoutePipToSoftware(
                deviceQuirks, reservedMainAndEncoderSlots, effectiveHwCap
            ) ||
            (activeHwDecoders + 1 > effectiveHwCap)
        );
        const bool preferSwForItem = forceSwDecode || routePipToSw;

        auto dec = std::make_unique<NativeOfflineVideoDecoder>();
        if (!dec->open(fd, fdLen, item.mediaUri, preferSwForItem, item.isMain, fps)) {
            __android_log_print(
                ANDROID_LOG_WARN, kLogTag,
                "Failed to open offline decoder for itemId=%d key=%s",
                item.itemId, item.stableKey.c_str()
            );
            videoDecoders[item.itemId] = nullptr;
            return nullptr;
        }
        NativeOfflineVideoDecoder* raw = dec.get();
        videoDecoders[item.itemId] = std::move(dec);
        return raw;
    };

    const int64_t frameStepUs = std::max<int64_t>(1, 1000000LL / static_cast<int64_t>(fps));
    constexpr int64_t kAudioBatchWindowUs = 200000LL; // ~200ms MP4 interleave batches (6x fewer audio calls)
    int64_t lastAudioEncodedTargetUs = 0;

    int64_t totalDecodeUs = 0;
    int64_t totalDecOpenUs = 0;
    int64_t totalGlRenderUs = 0;
    int64_t totalSwapUs = 0;
    int64_t totalEncDrainUs = 0;
    int64_t totalAudioUs = 0;
    int64_t fastPathFrames = 0;

    const int64_t setupUs = std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::steady_clock::now() - exportStartMono
    ).count();

    if (!egl.makeCurrentWindow()) {
        cleanupAll(true);
        setStateFailed(16, "eglMakeCurrent(encoder surface) failed");
        return;
    }

    auto drainReadyAudioPackets = [&](int64_t upToPtsUs, bool drainAllRemaining) -> bool {
        if (!cfg.enableAudio) return true;
        std::vector<NativeEncodedAudioPacket> toMux;
        {
            std::lock_guard<std::mutex> lk(audioQueueMutex);
            if (audioWorkerFailed) {
                errMsg = audioWorkerErr.empty() ? "Concurrent offline audio worker failed" : audioWorkerErr;
                return false;
            }
            while (!encodedAudioQueue.empty()) {
                if (!drainAllRemaining && encodedAudioQueue.front().ptsUs > upToPtsUs) {
                    break;
                }
                toMux.push_back(std::move(encodedAudioQueue.front()));
                encodedAudioQueue.pop_front();
            }
        }
        if (!toMux.empty()) {
            audioQueueCv.notify_all();
            for (const auto& pkt : toMux) {
                if (!muxer.writeAudioPacket(pkt.data.data(), pkt.data.size(), pkt.ptsUs, pkt.durationUs, errMsg)) {
                    return false;
                }
            }
        }
        return true;
    };

    // 5. Frame-exact offline render + encode loop
    for (int64_t frameIdx = 0; frameIdx < totalFrames; ++frameIdx) {
        if (!waitIfPausedOrCancelled()) {
            cleanupAll(true);
            setStateCancelled();
            return;
        }

        const int64_t timelineUs = std::min<int64_t>(
            totalDurationUs,
            static_cast<int64_t>((frameIdx * 1000000LL) / static_cast<int64_t>(fps))
        );

        // Identify active main clip(s) (handles both single clip and transition overlap A+B)
        std::vector<const NativeVideoItem*> activeMainItems;
        for (const auto& tr : snap->transitions) {
            if (tr.typeGlId > 0 && tr.durationUs > 0 &&
                timelineUs >= tr.timelineStartUs && timelineUs < tr.timelineEndUs &&
                tr.junctionIndex >= 0 &&
                static_cast<size_t>(tr.junctionIndex + 1) < snap->mainClips.size()) {
                activeMainItems.push_back(&snap->mainClips[static_cast<size_t>(tr.junctionIndex)]);
                activeMainItems.push_back(&snap->mainClips[static_cast<size_t>(tr.junctionIndex + 1)]);
                break;
            }
        }
        if (activeMainItems.empty() && !snap->mainClips.empty()) {
            const NativeVideoItem* selected = &snap->mainClips.back();
            for (const auto& mc : snap->mainClips) {
                if (timelineUs >= mc.timelineStartUs && timelineUs < mc.timelineEndUs) {
                    selected = &mc;
                    break;
                }
                if (timelineUs < mc.timelineStartUs) {
                    selected = &mc;
                    break;
                }
            }
            activeMainItems.push_back(selected);
        }

        // Identify active PiP video overlays (up to 4 simultaneous slots 1..4)
        std::vector<const NativeVideoItem*> activePipItems;
        for (const auto& ov : snap->overlayClips) {
            if (!ov.transform.visible) continue;
            if (timelineUs >= ov.timelineStartUs && timelineUs < ov.timelineEndUs) {
                activePipItems.push_back(&ov);
                if (activePipItems.size() >= static_cast<size_t>(video_policy::kMaxActivePipDecoders)) {
                    break;
                }
            }
        }

        // Evict completed video decoders whose timeline window is well behind timelineUs (bounds RAM/FDs)
        std::unordered_set<int32_t> keepItemIds;
        for (const auto* item : activeMainItems) keepItemIds.insert(item->itemId);
        for (const auto* item : activePipItems) keepItemIds.insert(item->itemId);
        for (auto it = videoDecoders.begin(); it != videoDecoders.end(); ) {
            const int32_t id = it->first;
            bool finished = (keepItemIds.find(id) == keepItemIds.end());
            if (finished) {
                // Keep decoders only if they will still be needed in the future (within next 2s)
                for (const auto& mc : snap->mainClips) {
                    if (mc.itemId == id && mc.timelineEndUs > timelineUs && mc.timelineStartUs <= timelineUs + 2000000LL) {
                        finished = false;
                        break;
                    }
                }
            }
            if (finished) {
                if (it->second) {
                    it->second->releaseGl();
                    it->second->close();
                }
                it = videoDecoders.erase(it);
            } else {
                ++it;
            }
        }

        // Populate NativeFrameInputs (slot 0 = Main A, slot 5 = Main B, slots 1..4 = PiP 0..3)
        NativeFrameInputs inputs;
        inputs.bypassPreviewScale = true; // CRITICAL: ALWAYS full export resolution & full blur quality!
        inputs.encodeRotationDegrees = cfg.encodeRotationDegrees;
        inputs.reducedBlurTaps = false;
        inputs.imageCache = &imageCache_;
        inputs.overlayCache = &overlayCache_;

        std::unordered_map<int32_t, int32_t> itemSlotMap;
        auto bindDecodedItemToSlot = [&](const NativeVideoItem& item, int32_t slotIdx) {
            itemSlotMap[item.itemId] = slotIdx;
            if (item.mediaUri.rfind("synthetic://", 0) == 0 && syntheticClipTex != 0u) {
                inputs.slots[slotIdx].swTexId = syntheticClipTex;
                inputs.slots[slotIdx].is2D = true;
                inputs.slots[slotIdx].hasFrame = true;
                inputs.slots[slotIdx].stMatrix = kIdentityMat4;
                return;
            }
            if (item.isStill || item.timeMap.isFreezeAt(0)) {
                return; // Handled directly by NativeGlCompositor via inputs.imageCache
            }
            if (NativeOfflineVideoDecoder* dec = resolveOrOpenVideoDecoder(item)) {
                const int64_t localUs = std::max<int64_t>(0, timelineUs - item.timelineStartUs);
                const int64_t srcUs = item.timeMap.timelineToSourceUs(localUs);
                if (dec->decodeFrameAtSourceUs(srcUs) && dec->hasFrame()) {
                    if (dec->isOesTexture()) {
                        inputs.slots[slotIdx].oesTexId = dec->oesTextureId();
                        inputs.slots[slotIdx].swTexId = 0u;
                        inputs.slots[slotIdx].is2D = false;
                        inputs.slots[slotIdx].hasFrame = true;
                        inputs.slots[slotIdx].stMatrix = dec->stMatrix();
                    } else {
                        inputs.slots[slotIdx].swTexId = dec->textureId();
                        inputs.slots[slotIdx].oesTexId = 0u;
                        inputs.slots[slotIdx].is2D = true;
                        inputs.slots[slotIdx].hasFrame = true;
                        inputs.slots[slotIdx].stMatrix = kIdentityMat4;
                    }
                }
            }
        };

        bool usedFastPath = false;
        inputs.outUsedDirectSinglePass = &usedFastPath;
        inputs.slotIndexForItemId = [&itemSlotMap](int32_t itemId) -> int32_t {
            auto it = itemSlotMap.find(itemId);
            return (it != itemSlotMap.end()) ? it->second : -1;
        };

        const auto decodeStart = std::chrono::steady_clock::now();
        const bool hadMainDecBefore = !activeMainItems.empty() &&
            (videoDecoders.find(activeMainItems[0]->itemId) != videoDecoders.end());
        if (!activeMainItems.empty()) {
            bindDecodedItemToSlot(*activeMainItems[0], video_policy::kMainSlotA);
            inputs.fallbackMainSlot = video_policy::kMainSlotA;
            if (activeMainItems.size() > 1) {
                bindDecodedItemToSlot(*activeMainItems[1], video_policy::kMainSlotB);
            }
        }
        for (size_t i = 0; i < activePipItems.size(); ++i) {
            // Slots 1..4 are reserved for active PiP layers (Slot 0 = Main A, Slot 5 = Main B)
            bindDecodedItemToSlot(*activePipItems[i], 1 + static_cast<int32_t>(i));
        }
        const int64_t decElapsedUs = std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now() - decodeStart
        ).count();
        if (!hadMainDecBefore && !activeMainItems.empty()) {
            totalDecOpenUs += decElapsedUs;
        }
        totalDecodeUs += decElapsedUs;

        // Render frame through the exact shared GLES 3.0 render graph directly into AMediaCodec surface
        const auto glStart = std::chrono::steady_clock::now();
        compositor.renderFrame(*snap, timelineUs, 0u, cfg.width, cfg.height, inputs);
        totalGlRenderUs += std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now() - glStart
        ).count();
        if (usedFastPath) {
            ++fastPathFrames;
        }

        // Non-zero monotonic EGL timestamp (+1ms offset) avoids driver 0L / CLOCK_MONOTONIC fallback
        // on frame 0 that causes MediaCodec GraphicBufferSource to drop subsequent frames.
        const int64_t ptsNs = ((frameIdx * 1000000000LL) / static_cast<int64_t>(fps)) + 1000000LL;
        const auto swapStart = std::chrono::steady_clock::now();
        if (!egl.swapBuffers(ptsNs)) {
            cleanupAll(true);
            setStateFailed(17, "eglSwapBuffers(encoder surface) failed");
            return;
        }
        totalSwapUs += std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now() - swapStart
        ).count();

        // Single pipelined non-blocking drain per frame right after swapBuffers
        const auto drainStart = std::chrono::steady_clock::now();
        if (!videoEncoder.drainOutput(muxer, /*waitForEos=*/false, errMsg)) {
            cleanupAll(true);
            setStateFailed(18, errMsg);
            return;
        }
        totalEncDrainUs += std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now() - drainStart
        ).count();

        // Drain pre-encoded AAC packets from concurrent audio thread in ~200ms MP4 interleave batches
        if (cfg.enableAudio) {
            const int64_t audioTargetUs = std::min<int64_t>(totalDurationUs, timelineUs + frameStepUs);
            const bool isLastFrame = (frameIdx + 1 >= totalFrames);
            if (isLastFrame || (audioTargetUs - lastAudioEncodedTargetUs) >= kAudioBatchWindowUs) {
                const auto audStart = std::chrono::steady_clock::now();
                if (!drainReadyAudioPackets(audioTargetUs, /*drainAllRemaining=*/false)) {
                    cleanupAll(true);
                    setStateFailed(19, errMsg);
                    return;
                }
                totalAudioUs += std::chrono::duration_cast<std::chrono::microseconds>(
                    std::chrono::steady_clock::now() - audStart
                ).count();
                lastAudioEncodedTargetUs = audioTargetUs;
            }
        }

        // Update progress & ETA atomically
        {
            const auto now = std::chrono::steady_clock::now();
            const int64_t elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - exportStartMono).count();
            const int64_t doneFrames = frameIdx + 1;
            const float pct = std::clamp(
                static_cast<float>(doneFrames) / static_cast<float>(std::max<int64_t>(1, totalFrames)),
                0.0f,
                0.98f
            );
            int64_t etaMs = -1;
            if (doneFrames >= 3 && elapsedMs > 50) {
                const double msPerFrame = static_cast<double>(elapsedMs) / static_cast<double>(doneFrames);
                etaMs = static_cast<int64_t>(std::llround(msPerFrame * static_cast<double>(totalFrames - doneFrames)));
            }
            std::lock_guard<std::mutex> lock(progressMutex_);
            progress_.renderedFrames = doneFrames;
            progress_.progress = pct;
            progress_.etaMs = etaMs;
            progress_.encodedVideoPackets = muxer.videoPacketsWritten();
            progress_.encodedAudioPackets = muxer.audioPacketsWritten();
        }

        const int32_t trimLevel = pendingTrimLevel_.exchange(-1, std::memory_order_acq_rel);
        if (trimLevel >= 0) {
            compositor.trimMemoryOnGlThread(trimLevel);
            // Keep at least conservative LRU caches in export so active stills/overlays stay valid.
            const int32_t cacheTrim = std::min<int32_t>(trimLevel, 1);
            imageCache_.trimMemoryOnGlThread(cacheTrim);
            overlayCache_.trimMemoryOnGlThread(cacheTrim);
        }

        // Dynamic thermal/battery/RAM pacing updated live by Kotlin ExportDevicePolicy
        const int32_t liveThermalDelayMs = thermalPaceDelayMs_.load(std::memory_order_acquire);
        if (liveThermalDelayMs > 0) {
            std::this_thread::sleep_for(std::chrono::milliseconds(liveThermalDelayMs));
        }
    }

    // 6. Signal video EOS and drain remaining encoder packets
    if (cancelRequested_.load(std::memory_order_acquire)) {
        cleanupAll(true);
        setStateCancelled();
        return;
    }

    const auto eosDrainStart = std::chrono::steady_clock::now();
    if (!videoEncoder.signalEndOfInputStream(errMsg) ||
        !videoEncoder.drainOutput(muxer, /*waitForEos=*/true, errMsg)) {
        cleanupAll(true);
        setStateFailed(20, errMsg);
        return;
    }
    const int64_t eosOnlyDrainUs = std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::steady_clock::now() - eosDrainStart
    ).count();
    totalEncDrainUs += eosOnlyDrainUs;

    // 7. Join concurrent audio worker and flush remaining AAC packets into MP4 muxer
    if (cfg.enableAudio) {
        const auto audFlushStart = std::chrono::steady_clock::now();
        if (audioThread.joinable()) {
            audioThread.join();
        }
        if (!drainReadyAudioPackets(totalDurationUs, /*drainAllRemaining=*/true)) {
            cleanupAll(true);
            setStateFailed(21, errMsg);
            return;
        }
        totalAudioUs += std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now() - audFlushStart
        ).count();
    }

    const int64_t finalVidPkts = muxer.videoPacketsWritten();
    const int64_t finalAudPkts = muxer.audioPacketsWritten();
    const bool finalEncoderIsHw = videoEncoder.activeCodecIsHardware();

    // 8. Finalize MP4 container (+faststart moov relocation)
    if (!muxer.finalize(errMsg)) {
        cleanupAll(true);
        setStateFailed(22, errMsg);
        return;
    }
    const int64_t muxTotalUs = muxer.totalMuxUs();
    const int64_t muxVidUs = muxer.videoMuxUs();
    const int64_t muxAudUs = muxer.audioMuxUs();

    // 9. Clean RAII teardown of all GPU/codec/FD resources
    const auto cleanupStart = std::chrono::steady_clock::now();
    cleanupAll(false);
    const int64_t cleanupUs = std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::steady_clock::now() - cleanupStart
    ).count();

    const int64_t totalElapsedMs = std::max<int64_t>(
        1,
        std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - exportStartMono
        ).count()
    );
    const double exportedDurationMs = static_cast<double>(totalDurationUs) / 1000.0;
    const float speedXRealtime = static_cast<float>(
        std::max(0.0, exportedDurationMs / static_cast<double>(totalElapsedMs))
    );
    const int64_t decodeMs = totalDecodeUs / 1000;
    const int64_t decOpenMs = totalDecOpenUs / 1000;
    const int64_t glRenderMs = totalGlRenderUs / 1000;
    const int64_t swapMs = totalSwapUs / 1000;
    const int64_t encDrainMs = std::max<int64_t>(0, (totalEncDrainUs - muxVidUs) / 1000);
    const int64_t eosDrainMs = eosOnlyDrainUs / 1000;
    const int64_t audioMs = std::max<int64_t>(0, (totalAudioUs - muxAudUs) / 1000);
    const int64_t muxMs = muxTotalUs / 1000;
    const int64_t setupMs = setupUs / 1000;
    const int64_t cleanupMs = cleanupUs / 1000;
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "EXPORT_STAGE_TIMING: %dx%d @%dfps hw=%d setupMs=%lld (decF0Ms=%lld) decodeMs=%lld glRenderMs=%lld swapMs=%lld encDrainMs=%lld (eosWaitMs=%lld) audioMs=%lld muxMs=%lld cleanupMs=%lld fastPathFrames=%lld/%lld totalElapsedMs=%lld speedX=%.2fx",
        cfg.width,
        cfg.height,
        fps,
        finalEncoderIsHw ? 1 : 0,
        static_cast<long long>(setupMs),
        static_cast<long long>(decOpenMs),
        static_cast<long long>(decodeMs),
        static_cast<long long>(glRenderMs),
        static_cast<long long>(swapMs),
        static_cast<long long>(encDrainMs),
        static_cast<long long>(eosDrainMs),
        static_cast<long long>(audioMs),
        static_cast<long long>(muxMs),
        static_cast<long long>(cleanupMs),
        static_cast<long long>(fastPathFrames),
        static_cast<long long>(totalFrames),
        static_cast<long long>(totalElapsedMs),
        speedXRealtime
    );
    {
        std::lock_guard<std::mutex> lock(gLastExportMetricsMutex);
        gLastExportMetrics.valid = true;
        gLastExportMetrics.width = (cfg.displayWidth > 0) ? cfg.displayWidth : cfg.width;
        gLastExportMetrics.height = (cfg.displayHeight > 0) ? cfg.displayHeight : cfg.height;
        gLastExportMetrics.encoderIsHardware = finalEncoderIsHw;
        gLastExportMetrics.retryPass = cfg.retryPass;
        gLastExportMetrics.speedXRealtime = speedXRealtime;
    }

    {
        std::lock_guard<std::mutex> lock(progressMutex_);
        progress_.renderedFrames = totalFrames;
        progress_.progress = 1.0f;
        progress_.etaMs = 0;
        progress_.encodedVideoPackets = finalVidPkts;
        progress_.encodedAudioPackets = finalAudPkts;
        progress_.state = static_cast<int32_t>(NativeExportState::Completed);
        progress_.errorCode = 0;
        progress_.errorMessage.clear();
    }
}

bool NativeExportSession::runSyntheticSmokeTest(
    const std::string& outputPath,
    std::string& outSummary
) {
    outSummary.clear();
    if (outputPath.empty()) {
        outSummary = "FAIL: empty outputPath";
        return false;
    }

    // Build a synthetic 1.0s v4 snapshot (720x1280 @ 30fps, synthetic gradient clip + filter + graphic overlay)
    std::vector<uint8_t> snapBuf;
    auto append = [&](const void* p, size_t n) {
        const auto* b = static_cast<const uint8_t*>(p);
        snapBuf.insert(snapBuf.end(), b, b + n);
    };
    auto wU32 = [&](uint32_t v) { append(&v, 4); };
    auto wI32 = [&](int32_t v) { append(&v, 4); };
    auto wU64 = [&](uint64_t v) { append(&v, 8); };
    auto wI64 = [&](int64_t v) { append(&v, 8); };
    auto wF32 = [&](float v) { append(&v, 4); };
    auto wU8 = [&](uint8_t v) { snapBuf.push_back(v); };
    auto wStr = [&](const std::string& s) {
        wU32(static_cast<uint32_t>(s.size()));
        if (!s.empty()) append(s.data(), s.size());
    };

    wU32(NativeTimelineSnapshot::kWireMagic);
    wU32(NativeTimelineSnapshot::kWireFormatVersion); // v4
    wU64(1u);
    wI64(1000000LL); // 1.0s
    wI32(720);
    wI32(1280);
    wF32(30.0f);
    wU32(1u); // 1 main clip
    wU32(0u); // 0 pip video overlays
    wU32(0u); // 0 file audio tracks (syntheticTestTone generates 440Hz AAC!)
    wU32(0u); // 0 transitions
    wU32(0u); // 0 overlay effects
    wU32(1u); // 1 graphic overlay (TEXT badge)

    // Synthetic Main Clip (v4)
    wI32(1);
    wStr("smoke-main-1");
    wStr("synthetic://smoke");
    wU8(1u);
    wI32(0);
    wI64(0LL); wI64(1000000LL);
    wU32(1u);
    wI64(0LL); wI64(1000000LL);
    wI64(0LL); wI64(1000000LL);
    wI32(1); wI32(1); wU8(0u);
    wI32(720); wI32(1280); wI32(0); wI32(30);
    wU8(0u);
    wF32(0.5f); wF32(0.5f);
    wF32(1.0f); wF32(1.0f);
    wF32(0.0f);
    wF32(0.0f); wF32(0.0f); wF32(1.0f); wF32(1.0f);
    wF32(1.0f); wU8(1u);
    wI32(4); wF32(0.6f); // Filter #4
    wI32(0); wF32(0.0f);
    wF32(0.0f); wF32(1.0f); wF32(1.0f);
    // v3 extended
    wF32(0.0f); wF32(0.0f); wF32(1.0f); wF32(0.0f);
    wU8(0u); wU8(0u); wU8(0u); wF32(0.0f);
    for (int i = 0; i < 12; ++i) wF32(0.0f);
    wI32(3); wI32(static_cast<int32_t>(0xFF102030u)); wF32(0.5f); wI32(1); // Gradient bg
    wU8(0u); wI32(static_cast<int32_t>(0xFF00FF00u)); wF32(0.35f); wF32(0.2f);
    // v4 suffix
    wI32(0); wF32(0.0f); wU8(0u);
    wI32(0); wI64(500000LL); wI32(0); wI64(500000LL); wI32(0); wI64(1000000LL);
    wU32(0u);

    // Graphic Overlay (v4)
    wI32(101);
    wStr("smoke-badge");
    wI32(NativeGraphicOverlayItem::kKindText);
    wI64(777777LL);
    wI32(10);
    wI64(0LL); wI64(1000000LL);
    wI32(64); wI32(64);
    wF32(0.0f); wF32(0.0f); wF32(0.45f); wF32(0.0f); wF32(0.95f);
    wU8(1u); wU8(0u); wU8(0u);
    wF32(0.0f); wF32(0.0f); wF32(1.0f); wF32(1.0f);
    wI32(1); wF32(0.05f); wU8(0u);
    wU8(0u); wI32(static_cast<int32_t>(0xFF00FF00u)); wF32(0.35f); wF32(0.2f);
    for (int i = 0; i < 12; ++i) wF32(0.0f);
    wI32(0); wF32(0.5f); wF32(0.0f);
    wI32(1); wI64(300000LL); wI32(0); wI64(300000LL); wI32(0); wI64(1000000LL);
    wU32(0u);

    NativeExportSession session;
    if (!session.applyTimelineSnapshot(snapBuf.data(), snapBuf.size())) {
        outSummary = "FAIL: synthetic snapshot parse failed";
        return false;
    }

    std::vector<uint8_t> badgeRgba(64u * 64u * 4u, 240u);
    session.stageOverlayTexture("smoke-badge", 777777LL, badgeRgba.data(), 64, 64, 64 * 4, true);

    NativeExportConfig cfg;
    cfg.outputPath = outputPath;
    cfg.width = 720;
    cfg.height = 1280;
    cfg.displayWidth = 720;
    cfg.displayHeight = 1280;
    cfg.fps = 30;
    cfg.videoCodec = NativeExportVideoCodec::H264;
    cfg.videoBitrateBps = 4000000;
    cfg.audioBitrateBps = 128000;
    cfg.audioSampleRate = 48000;
    cfg.audioChannels = 2;
    cfg.retryPass = 0;
    cfg.enableAudio = true;
    cfg.syntheticTestTone = true;

    const auto t0 = std::chrono::steady_clock::now();
    if (!session.start(cfg)) {
        outSummary = "FAIL: session.start() returned false";
        return false;
    }

    session.workerThread_.join();
    const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t0
    ).count();

    const NativeExportProgress p = session.getProgress();
    const bool ok = (p.state == static_cast<int32_t>(NativeExportState::Completed)) &&
                    (p.encodedVideoPackets > 0) &&
                    (p.encodedAudioPackets > 0);

    std::ostringstream oss;
    oss << (ok ? "PASS" : "FAIL")
        << " | encoder=" << (p.activeEncoderName.empty() ? "none" : p.activeEncoderName)
        << " (hw=" << (p.activeEncoderIsHardware ? 1 : 0) << ")"
        << " | frames=" << p.renderedFrames << "/" << p.totalFrames
        << " | pkts(v=" << p.encodedVideoPackets << ",a=" << p.encodedAudioPackets << ")"
        << " | " << elapsedMs << "ms";
    if (!ok && !p.errorMessage.empty()) {
        oss << " | err=" << p.errorMessage;
    }
    outSummary = oss.str();
    return ok;
}

// =========================================================================
// NativeExportHandleRegistry
// =========================================================================

NativeExportHandleRegistry& NativeExportHandleRegistry::instance() {
    static NativeExportHandleRegistry registry;
    return registry;
}

NativeExportHandle NativeExportHandleRegistry::createSession() {
    const NativeExportHandle handle = nextHandle_.fetch_add(1, std::memory_order_relaxed);
    auto session = std::make_shared<NativeExportSession>();
    std::lock_guard<std::mutex> lock(mutex_);
    sessions_[handle] = std::move(session);
    return handle;
}

std::shared_ptr<NativeExportSession> NativeExportHandleRegistry::find(NativeExportHandle handle) const {
    if (handle <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(mutex_);
    auto it = sessions_.find(handle);
    return (it != sessions_.end()) ? it->second : nullptr;
}

bool NativeExportHandleRegistry::destroySession(NativeExportHandle handle) {
    std::shared_ptr<NativeExportSession> session;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = sessions_.find(handle);
        if (it == sessions_.end()) return false;
        session = std::move(it->second);
        sessions_.erase(it);
    }
    if (session) {
        session->stopAndJoin();
    }
    return true;
}

size_t NativeExportHandleRegistry::activeCount() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return sessions_.size();
}

} // namespace flowcut
