#include "core/NativeHandleRegistry.h"

#include "core/NativeEngine.h"

namespace flowcut {

NativeHandleRegistry& NativeHandleRegistry::instance() {
    static NativeHandleRegistry registry;
    return registry;
}

NativeEngineHandle NativeHandleRegistry::createEngine() {
    auto engine = NativeEngine::createShared();
    if (!engine) return 0;

    std::lock_guard<std::mutex> lock(mutex_);
    NativeEngineHandle handle = nextHandle_++;
    if (handle <= 0) {
        nextHandle_ = 1;
        handle = nextHandle_++;
    }
    engines_.emplace(handle, std::move(engine));
    return handle;
}

std::shared_ptr<NativeEngine> NativeHandleRegistry::find(NativeEngineHandle handle) const {
    if (handle <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(mutex_);
    auto it = engines_.find(handle);
    if (it == engines_.end()) return nullptr;
    return it->second;
}

bool NativeHandleRegistry::destroyEngine(NativeEngineHandle handle) {
    if (handle <= 0) return false;

    std::shared_ptr<NativeEngine> removed;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = engines_.find(handle);
        if (it == engines_.end()) {
            return false;
        }
        removed = std::move(it->second);
        engines_.erase(it);
    }

    // Shutdown outside the registry mutex so concurrent lookups never block on thread join.
    if (removed) {
        removed->shutdown();
    }
    return true;
}

size_t NativeHandleRegistry::activeCount() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return engines_.size();
}

std::vector<std::shared_ptr<NativeEngine>> NativeHandleRegistry::snapshotAll() const {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<std::shared_ptr<NativeEngine>> out;
    out.reserve(engines_.size());
    for (const auto& kv : engines_) {
        if (kv.second) {
            out.push_back(kv.second);
        }
    }
    return out;
}

} // namespace flowcut
