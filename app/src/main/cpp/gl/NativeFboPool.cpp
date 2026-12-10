#include "gl/NativeFboPool.h"

#include <android/log.h>

#include <algorithm>

namespace flowcut {
namespace {
constexpr const char* kPoolTag = "FlowCutFboPool";
} // namespace

NativeFboPool::~NativeFboPool() {
    // Note: GL resources should be explicitly freed on GL thread via releaseAll().
    entries_.clear();
}

void NativeFboPool::beginFrame() noexcept {
    ++frameCounter_;
}

NativeFboTarget NativeFboPool::acquire(int32_t width, int32_t height) {
    const int32_t safeW = std::max<int32_t>(2, width);
    const int32_t safeH = std::max<int32_t>(2, height);

    for (size_t i = 0; i < entries_.size(); ++i) {
        Entry& e = entries_[i];
        if (!e.inUse && e.width == safeW && e.height == safeH && e.fbo != 0u && e.tex != 0u) {
            e.inUse = true;
            e.lastUsedFrame = frameCounter_;
            ++totalReused_;
            return NativeFboTarget{e.fbo, e.tex, e.width, e.height, static_cast<int32_t>(i)};
        }
    }

    if (entries_.size() >= maxPoolEntries_) {
        evictOldestFreeEntry();
    }

    Entry created;
    if (!createEntry(safeW, safeH, created)) {
        return NativeFboTarget{};
    }
    created.inUse = true;
    created.lastUsedFrame = frameCounter_;
    ++totalCreated_;

    const int32_t idx = static_cast<int32_t>(entries_.size());
    entries_.push_back(created);
    return NativeFboTarget{created.fbo, created.tex, created.width, created.height, idx};
}

void NativeFboPool::release(NativeFboTarget& target) noexcept {
    if (target.poolIndex >= 0 && static_cast<size_t>(target.poolIndex) < entries_.size()) {
        Entry& e = entries_[static_cast<size_t>(target.poolIndex)];
        if (e.fbo == target.fbo && e.tex == target.tex) {
            e.inUse = false;
            e.lastUsedFrame = frameCounter_;
        }
    }
    target = NativeFboTarget{};
}

void NativeFboPool::endFrame() {
    for (auto& e : entries_) {
        e.inUse = false;
    }

    const size_t idleKeepFloor = std::min<size_t>(8u, maxPoolEntries_ / 2u);
    if (entries_.size() > idleKeepFloor && frameCounter_ > kUnusedTrimFrames) {
        for (size_t i = entries_.size(); i > 0; --i) {
            Entry& e = entries_[i - 1];
            if (!e.inUse && (frameCounter_ - e.lastUsedFrame) > kUnusedTrimFrames) {
                destroyEntry(e);
                entries_.erase(entries_.begin() + static_cast<ptrdiff_t>(i - 1));
                if (entries_.size() <= idleKeepFloor) break;
            }
        }
    }
}

void NativeFboPool::setMaxPoolEntries(size_t maxEntries) {
    maxPoolEntries_ = std::clamp<size_t>(maxEntries, 4u, kMaxPoolEntries);
    while (entries_.size() > maxPoolEntries_) {
        const size_t before = entries_.size();
        evictOldestFreeEntry();
        if (entries_.size() == before) break;
    }
}

void NativeFboPool::trimIdle(int32_t level) {
    const size_t targetKeep = (level >= 2) ? 0u : ((level == 1) ? 2u : 4u);
    while (entries_.size() > targetKeep) {
        const size_t before = entries_.size();
        evictOldestFreeEntry();
        if (entries_.size() == before) break;
    }
}

void NativeFboPool::releaseAll() {
    for (auto& e : entries_) {
        destroyEntry(e);
    }
    entries_.clear();
    frameCounter_ = 0;
}

size_t NativeFboPool::activeLeaseCount() const noexcept {
    size_t count = 0;
    for (const auto& e : entries_) {
        if (e.inUse) ++count;
    }
    return count;
}

bool NativeFboPool::createEntry(int32_t width, int32_t height, Entry& outEntry) {
    GLuint tex = 0;
    GLuint fbo = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);

    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glBindTexture(GL_TEXTURE_2D, 0);

    if (status != GL_FRAMEBUFFER_COMPLETE) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kPoolTag,
            "Pooled FBO incomplete (%dx%d status=0x%x)",
            width, height, status
        );
        if (fbo != 0u) glDeleteFramebuffers(1, &fbo);
        if (tex != 0u) glDeleteTextures(1, &tex);
        return false;
    }

    outEntry.fbo = fbo;
    outEntry.tex = tex;
    outEntry.width = width;
    outEntry.height = height;
    outEntry.inUse = false;
    outEntry.lastUsedFrame = frameCounter_;
    return true;
}

void NativeFboPool::destroyEntry(Entry& entry) noexcept {
    if (entry.fbo != 0u) {
        glDeleteFramebuffers(1, &entry.fbo);
        entry.fbo = 0u;
    }
    if (entry.tex != 0u) {
        glDeleteTextures(1, &entry.tex);
        entry.tex = 0u;
    }
    entry.width = 0;
    entry.height = 0;
    entry.inUse = false;
}

void NativeFboPool::evictOldestFreeEntry() {
    size_t bestIdx = entries_.size();
    uint64_t oldestFrame = UINT64_MAX;
    for (size_t i = 0; i < entries_.size(); ++i) {
        if (!entries_[i].inUse && entries_[i].lastUsedFrame < oldestFrame) {
            oldestFrame = entries_[i].lastUsedFrame;
            bestIdx = i;
        }
    }
    if (bestIdx < entries_.size()) {
        destroyEntry(entries_[bestIdx]);
        entries_.erase(entries_.begin() + static_cast<ptrdiff_t>(bestIdx));
    }
}

} // namespace flowcut
