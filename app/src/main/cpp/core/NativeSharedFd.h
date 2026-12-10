#pragma once

#include <sys/stat.h>
#include <unistd.h>

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>

namespace flowcut {

/**
 * Reference-counted POSIX file descriptor owner.
 *
 * All FlowCut FFmpeg/NDK readers (`NativeFfmpegDemuxer`) use positional `::pread()` with
 * per-reader byte offsets, so multiple split clips or audio segments referencing the same
 * underlying media file can safely share a single retained `::dup()`'d FD without colliding
 * on kernel file offsets or exhausting Android's 1024-FD process limit.
 */
class NativeSharedFd {
public:
    explicit NativeSharedFd(int ownedFd) noexcept : fd_(ownedFd) {}

    ~NativeSharedFd() {
        if (fd_ >= 0) {
            ::close(fd_);
            fd_ = -1;
        }
    }

    NativeSharedFd(const NativeSharedFd&) = delete;
    NativeSharedFd& operator=(const NativeSharedFd&) = delete;

    [[nodiscard]] int fd() const noexcept { return fd_; }
    [[nodiscard]] bool valid() const noexcept { return fd_ >= 0; }

private:
    int fd_ = -1;
};

/**
 * Thread-safe deduplicating pool of `NativeSharedFd` instances keyed by `(st_dev, st_ino)` for
 * regular files (with canonical string-key fallback for non-regular/synthetic FDs).
 *
 * Uses `std::weak_ptr` internally so retained FDs are closed deterministically the instant the
 * last active clip/track referencing that media file is detached or released.
 */
class NativeSharedFdPool {
public:
    NativeSharedFdPool() = default;
    ~NativeSharedFdPool() = default;

    NativeSharedFdPool(const NativeSharedFdPool&) = delete;
    NativeSharedFdPool& operator=(const NativeSharedFdPool&) = delete;

    std::shared_ptr<NativeSharedFd> acquire(int sourceFd, const std::string& canonicalKey = {}) {
        if (sourceFd < 0) return nullptr;

        InodeKey inodeKey{};
        bool hasInode = false;
        struct stat st {};
        if (::fstat(sourceFd, &st) == 0 && S_ISREG(st.st_mode) && st.st_ino != 0) {
            inodeKey.dev = static_cast<uint64_t>(st.st_dev);
            inodeKey.ino = static_cast<uint64_t>(st.st_ino);
            hasInode = true;
        }

        std::lock_guard<std::mutex> lock(mutex_);

        if (hasInode) {
            auto it = byInode_.find(inodeKey);
            if (it != byInode_.end()) {
                if (auto existing = it->second.lock()) {
                    if (!canonicalKey.empty()) {
                        byKey_[canonicalKey] = existing;
                    }
                    return existing;
                }
                byInode_.erase(it);
            }
        }

        if (!canonicalKey.empty()) {
            auto it = byKey_.find(canonicalKey);
            if (it != byKey_.end()) {
                if (auto existing = it->second.lock()) {
                    if (hasInode) {
                        byInode_[inodeKey] = existing;
                    }
                    return existing;
                }
                byKey_.erase(it);
            }
        }

        const int dupFd = ::dup(sourceFd);
        if (dupFd < 0) {
            return nullptr;
        }

        auto shared = std::make_shared<NativeSharedFd>(dupFd);
        if (hasInode) {
            byInode_[inodeKey] = shared;
        }
        if (!canonicalKey.empty()) {
            byKey_[canonicalKey] = shared;
        }
        pruneExpiredLocked();
        return shared;
    }

    void clearWeakIndex() {
        std::lock_guard<std::mutex> lock(mutex_);
        byInode_.clear();
        byKey_.clear();
    }

    [[nodiscard]] size_t liveCount() const {
        std::lock_guard<std::mutex> lock(mutex_);
        size_t count = 0;
        for (const auto& kv : byInode_) {
            if (!kv.second.expired()) ++count;
        }
        if (count == 0) {
            for (const auto& kv : byKey_) {
                if (!kv.second.expired()) ++count;
            }
        }
        return count;
    }

private:
    struct InodeKey {
        uint64_t dev = 0;
        uint64_t ino = 0;
        bool operator==(const InodeKey& other) const noexcept {
            return dev == other.dev && ino == other.ino;
        }
    };

    struct InodeKeyHash {
        size_t operator()(const InodeKey& k) const noexcept {
            const uint64_t mixed = k.dev * 0x9e3779b97f4a7c15ULL ^ (k.ino + 0x517cc1b727220a95ULL);
            return static_cast<size_t>(mixed ^ (mixed >> 32));
        }
    };

    void pruneExpiredLocked() {
        if (byInode_.size() > 64) {
            for (auto it = byInode_.begin(); it != byInode_.end();) {
                if (it->second.expired()) {
                    it = byInode_.erase(it);
                } else {
                    ++it;
                }
            }
        }
        if (byKey_.size() > 64) {
            for (auto it = byKey_.begin(); it != byKey_.end();) {
                if (it->second.expired()) {
                    it = byKey_.erase(it);
                } else {
                    ++it;
                }
            }
        }
    }

    mutable std::mutex mutex_;
    std::unordered_map<InodeKey, std::weak_ptr<NativeSharedFd>, InodeKeyHash> byInode_;
    std::unordered_map<std::string, std::weak_ptr<NativeSharedFd>> byKey_;
};

} // namespace flowcut
