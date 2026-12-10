#include "gl/NativeOverlayTextureCache.h"

#include <algorithm>
#include <cstring>

namespace flowcut {
namespace {

constexpr int32_t kMaxSingleOverlayDim = 4096;

} // namespace

void NativeOverlayTextureCache::setMaxByteBudget(int64_t maxBytes) noexcept {
    std::lock_guard<std::mutex> lock(stagingMutex_);
    maxBudgetBytes_ = std::max<int64_t>(16LL * 1024LL * 1024LL, maxBytes);
}

bool NativeOverlayTextureCache::stageRgbaUpload(
    const std::string& overlayId,
    int64_t contentHash,
    const uint8_t* rgbaPixels,
    int32_t width,
    int32_t height,
    int32_t strideBytes,
    bool premultipliedAlpha
) {
    if (overlayId.empty() || rgbaPixels == nullptr || width <= 0 || height <= 0 ||
        width > kMaxSingleOverlayDim || height > kMaxSingleOverlayDim) {
        return false;
    }
    const int32_t rowBytes = width * 4;
    if (strideBytes < rowBytes) {
        return false;
    }

    {
        std::lock_guard<std::mutex> lock(stagingMutex_);
        const auto knownIt = knownHashes_.find(overlayId);
        if (knownIt != knownHashes_.end() && knownIt->second == contentHash &&
            pendingUploads_.find(overlayId) == pendingUploads_.end()) {
            // Already resident at the exact same contentHash -> zero-copy no-op.
            return true;
        }
    }

    StagedUpload upload;
    upload.overlayId = overlayId;
    upload.contentHash = contentHash;
    upload.width = width;
    upload.height = height;
    upload.premultipliedAlpha = premultipliedAlpha;
    upload.packedRgba.resize(static_cast<size_t>(rowBytes) * static_cast<size_t>(height));

    if (strideBytes == rowBytes) {
        std::memcpy(upload.packedRgba.data(), rgbaPixels, upload.packedRgba.size());
    } else {
        for (int32_t y = 0; y < height; ++y) {
            std::memcpy(
                upload.packedRgba.data() + static_cast<size_t>(y) * static_cast<size_t>(rowBytes),
                rgbaPixels + static_cast<size_t>(y) * static_cast<size_t>(strideBytes),
                static_cast<size_t>(rowBytes)
            );
        }
    }

    std::lock_guard<std::mutex> lock(stagingMutex_);
    knownHashes_[overlayId] = contentHash;
    pendingUploads_[overlayId] = std::move(upload);
    return true;
}

void NativeOverlayTextureCache::requestEvictUnused(const std::vector<std::string>& activeOverlayIds) {
    std::lock_guard<std::mutex> lock(stagingMutex_);
    pendingKeepIds_.clear();
    pendingKeepIds_.reserve(activeOverlayIds.size());
    for (const auto& id : activeOverlayIds) {
        if (!id.empty()) {
            pendingKeepIds_.insert(id);
        }
    }
    hasPendingEvictList_ = true;

    for (auto it = knownHashes_.begin(); it != knownHashes_.end();) {
        if (pendingKeepIds_.find(it->first) == pendingKeepIds_.end()) {
            pendingUploads_.erase(it->first);
            it = knownHashes_.erase(it);
        } else {
            ++it;
        }
    }
}

bool NativeOverlayTextureCache::drainPendingOnGlThread() {
    std::unordered_map<std::string, StagedUpload> toUpload;
    bool applyEvict = false;
    std::unordered_set<std::string> keepIds;
    int64_t budgetBytes = 128LL * 1024LL * 1024LL;

    {
        std::lock_guard<std::mutex> lock(stagingMutex_);
        budgetBytes = maxBudgetBytes_;
        if (!pendingUploads_.empty()) {
            toUpload.swap(pendingUploads_);
        }
        if (hasPendingEvictList_) {
            applyEvict = true;
            keepIds = pendingKeepIds_;
            hasPendingEvictList_ = false;
        }
    }

    bool changed = false;

    if (applyEvict) {
        for (auto it = glEntries_.begin(); it != glEntries_.end();) {
            if (keepIds.find(it->first) == keepIds.end()) {
                if (it->second.textureId != 0) {
                    glDeleteTextures(1, &it->second.textureId);
                }
                totalResidentBytes_ = std::max<int64_t>(0, totalResidentBytes_ - it->second.byteSize);
                it = glEntries_.erase(it);
                changed = true;
            } else {
                ++it;
            }
        }
    }

    if (toUpload.empty()) {
        if (totalResidentBytes_ > budgetBytes) {
            evictToBudgetLockedOnGlThread("");
        }
        return changed;
    }

    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);

    for (auto& kv : toUpload) {
        StagedUpload& up = kv.second;
        if (up.width <= 0 || up.height <= 0 || up.packedRgba.empty()) continue;

        auto& entry = glEntries_[up.overlayId];
        const bool sameDims = (entry.textureId != 0 && entry.width == up.width && entry.height == up.height);
        if (entry.textureId == 0) {
            glGenTextures(1, &entry.textureId);
            glBindTexture(GL_TEXTURE_2D, entry.textureId);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        } else {
            glBindTexture(GL_TEXTURE_2D, entry.textureId);
        }

        if (sameDims) {
            glTexSubImage2D(
                GL_TEXTURE_2D,
                0,
                0,
                0,
                up.width,
                up.height,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                up.packedRgba.data()
            );
        } else {
            totalResidentBytes_ = std::max<int64_t>(0, totalResidentBytes_ - entry.byteSize);
            glTexImage2D(
                GL_TEXTURE_2D,
                0,
                GL_RGBA8,
                up.width,
                up.height,
                0,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                up.packedRgba.data()
            );
            entry.width = up.width;
            entry.height = up.height;
            entry.byteSize = static_cast<int64_t>(up.width) * static_cast<int64_t>(up.height) * 4LL;
            totalResidentBytes_ += entry.byteSize;
        }

        entry.contentHash = up.contentHash;
        entry.premultipliedAlpha = up.premultipliedAlpha;
        entry.lastUsedTick = ++useTick_;
        changed = true;

        evictToBudgetLockedOnGlThread(up.overlayId);
    }

    glBindTexture(GL_TEXTURE_2D, 0);
    return changed;
}

bool NativeOverlayTextureCache::resolveTextureOnGlThread(
    const std::string& overlayId,
    int64_t expectedContentHash,
    NativeOverlayTextureHandle& outHandle
) {
    auto it = glEntries_.find(overlayId);
    if (it == glEntries_.end() || it->second.textureId == 0) {
        return false;
    }
    // Even if expectedContentHash is transiently newer while upload is in flight,
    // display the resident texture to prevent flicker (no blank frames during rapid text edits).
    (void)expectedContentHash;
    it->second.lastUsedTick = ++useTick_;
    outHandle.textureId = it->second.textureId;
    outHandle.width = it->second.width;
    outHandle.height = it->second.height;
    outHandle.contentHash = it->second.contentHash;
    outHandle.premultipliedAlpha = it->second.premultipliedAlpha;
    return true;
}

void NativeOverlayTextureCache::evictToBudgetLockedOnGlThread(const std::string& protectedId) {
    int64_t budgetBytes = 128LL * 1024LL * 1024LL;
    {
        std::lock_guard<std::mutex> lock(stagingMutex_);
        budgetBytes = maxBudgetBytes_;
    }
    while (totalResidentBytes_ > budgetBytes && glEntries_.size() > 1) {
        auto victimIt = glEntries_.end();
        uint64_t oldestTick = UINT64_MAX;
        for (auto it = glEntries_.begin(); it != glEntries_.end(); ++it) {
            if (it->first == protectedId) continue;
            if (it->second.lastUsedTick < oldestTick) {
                oldestTick = it->second.lastUsedTick;
                victimIt = it;
            }
        }
        if (victimIt == glEntries_.end()) break;

        if (victimIt->second.textureId != 0) {
            glDeleteTextures(1, &victimIt->second.textureId);
        }
        totalResidentBytes_ = std::max<int64_t>(0, totalResidentBytes_ - victimIt->second.byteSize);
        const std::string evictedId = victimIt->first;
        glEntries_.erase(victimIt);

        std::lock_guard<std::mutex> lock(stagingMutex_);
        knownHashes_.erase(evictedId);
    }
}

void NativeOverlayTextureCache::trimMemoryOnGlThread(int32_t level) {
    if (level >= 2) {
        releaseGl();
        return;
    }

    int64_t budgetBytes = 128LL * 1024LL * 1024LL;
    {
        std::lock_guard<std::mutex> lock(stagingMutex_);
        budgetBytes = maxBudgetBytes_;
    }
    const int64_t targetBytes = (level == 1)
        ? std::max<int64_t>(8LL * 1024LL * 1024LL, budgetBytes / 4LL)
        : std::max<int64_t>(16LL * 1024LL * 1024LL, budgetBytes / 2LL);

    while (totalResidentBytes_ > targetBytes && !glEntries_.empty()) {
        auto victimIt = glEntries_.end();
        uint64_t oldestTick = UINT64_MAX;
        for (auto it = glEntries_.begin(); it != glEntries_.end(); ++it) {
            if (it->second.lastUsedTick < oldestTick) {
                oldestTick = it->second.lastUsedTick;
                victimIt = it;
            }
        }
        if (victimIt == glEntries_.end()) break;
        if (victimIt->second.textureId != 0) {
            glDeleteTextures(1, &victimIt->second.textureId);
        }
        totalResidentBytes_ = std::max<int64_t>(0, totalResidentBytes_ - victimIt->second.byteSize);
        const std::string evictedId = victimIt->first;
        glEntries_.erase(victimIt);

        std::lock_guard<std::mutex> lock(stagingMutex_);
        knownHashes_.erase(evictedId);
    }
}

void NativeOverlayTextureCache::releaseGl() {
    for (auto& kv : glEntries_) {
        if (kv.second.textureId != 0) {
            glDeleteTextures(1, &kv.second.textureId);
        }
    }
    glEntries_.clear();
    totalResidentBytes_ = 0;

    std::lock_guard<std::mutex> lock(stagingMutex_);
    pendingUploads_.clear();
    knownHashes_.clear();
    pendingKeepIds_.clear();
    hasPendingEvictList_ = false;
}

} // namespace flowcut
