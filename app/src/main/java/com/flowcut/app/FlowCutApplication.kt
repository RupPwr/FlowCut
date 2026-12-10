package com.flowcut.app

import android.app.Application
import com.flowcut.app.engine.nativeengine.NativeEngineConfig
import com.flowcut.app.engine.perf.DeviceCapabilityStore

/**
 * Process-level Application entry point initializing device capability governance and FlowCut's
 * self-healing [NativeEngineConfig] / [com.flowcut.app.engine.nativeengine.NativeEngineCircuitBreaker]
 * before any Activity, Service, preview session, or export session starts.
 */
class FlowCutApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DeviceCapabilityStore.initialize(applicationContext)
        NativeEngineConfig.initialize(applicationContext)
    }
}
