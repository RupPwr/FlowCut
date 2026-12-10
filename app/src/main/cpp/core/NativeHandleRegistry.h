#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

namespace flowcut {

class NativeEngine;

using NativeEngineHandle = int64_t;

/**
 * Thread-safe instance handle registry mapping opaque monotonic `jlong` IDs to
 * `std::shared_ptr<NativeEngine>`.
 *
 * Eliminates raw pointer casts across JNI and guarantees idempotent, race-free destruction:
 *  - In-flight JNI calls retain a strong `std::shared_ptr<NativeEngine>` copy.
 *  - `destroyEngine(handle)` removes the entry under the lock, then synchronously shuts down
 *    the engine outside the lock, safely ignoring stale or duplicate handles.
 */
class NativeHandleRegistry {
public:
    static NativeHandleRegistry& instance();

    NativeHandleRegistry(const NativeHandleRegistry&) = delete;
    NativeHandleRegistry& operator=(const NativeHandleRegistry&) = delete;

    /** Allocates a new NativeEngine session and returns its unique non-zero opaque handle. */
    NativeEngineHandle createEngine();

    /** Looks up a live session handle; returns nullptr if handle is 0, unknown, or destroyed. */
    [[nodiscard]] std::shared_ptr<NativeEngine> find(NativeEngineHandle handle) const;

    /**
     * Idempotently removes and synchronously shuts down the engine associated with [handle].
     * Returns true if an active engine was found and destroyed, false for stale/duplicate handles.
     */
    bool destroyEngine(NativeEngineHandle handle);

    /** Returns count of currently registered active sessions. */
    [[nodiscard]] size_t activeCount() const;

    /** Returns a thread-safe snapshot of all currently live engine sessions. */
    [[nodiscard]] std::vector<std::shared_ptr<NativeEngine>> snapshotAll() const;

private:
    NativeHandleRegistry() = default;

    mutable std::mutex mutex_;
    NativeEngineHandle nextHandle_ = 1;
    std::unordered_map<NativeEngineHandle, std::shared_ptr<NativeEngine>> engines_;
};

} // namespace flowcut
