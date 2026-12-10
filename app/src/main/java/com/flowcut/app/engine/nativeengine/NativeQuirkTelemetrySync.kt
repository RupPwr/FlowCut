package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.RuntimeFailureSignal

/**
 * Synchronizes monotonic runtime fault counters emitted by C++ `NativeDeviceQuirkRegistry`
 * (`NativePerfMetrics`) into persistent Kotlin [RuntimeFailureSignal]s inside [DeviceCapabilityStore]
 * so learned device quirks survive cold restarts.
 *
 * Pure JVM-testable with injectable signal sink & promotion callback.
 */
class NativeQuirkTelemetrySync(
    private val recordSignal: (RuntimeFailureSignal) -> Boolean = DeviceCapabilityStore::recordRuntimeFailure,
    private val onPromoted: () -> Unit = { NativeEngineConfig.syncLearnedQuirksToNative() }
) {
    private val lock = Any()
    private var lastOpRateFailures: Int = 0
    private var lastMainHwFailures: Int = 0
    private var lastPipHwFailures: Int = 0

    /**
     * Computes positive deltas since the previous [metrics] poll and feeds each observed fault
     * into [recordSignal]. Returns the total number of new failure events ingested.
     */
    fun ingestMetrics(metrics: NativePerfMetrics): Int {
        var totalIngested = 0
        var promotedAny = false

        val opDelta: Int
        val mainDelta: Int
        val pipDelta: Int
        synchronized(lock) {
            val curOp = metrics.quirkOpRateFailures.coerceAtLeast(0)
            opDelta = (curOp - lastOpRateFailures).coerceIn(0, 8)
            if (curOp > lastOpRateFailures) lastOpRateFailures = curOp

            val curMain = metrics.quirkMainHwFailures.coerceAtLeast(0)
            mainDelta = (curMain - lastMainHwFailures).coerceIn(0, 8)
            if (curMain > lastMainHwFailures) lastMainHwFailures = curMain

            val curPip = metrics.quirkPipHwFailures.coerceAtLeast(0)
            pipDelta = (curPip - lastPipHwFailures).coerceIn(0, 8)
            if (curPip > lastPipHwFailures) lastPipHwFailures = curPip
        }

        repeat(opDelta) {
            totalIngested++
            if (recordSignal(RuntimeFailureSignal.OPERATING_RATE_CONFIGURE_FAILURE)) {
                promotedAny = true
            }
        }
        repeat(mainDelta) {
            totalIngested++
            if (recordSignal(RuntimeFailureSignal.MAIN_HW_DECODE_STALL)) {
                promotedAny = true
            }
        }
        repeat(pipDelta) {
            totalIngested++
            if (recordSignal(RuntimeFailureSignal.PIP_HW_DECODE_STALL)) {
                promotedAny = true
            }
        }

        if (promotedAny) {
            onPromoted()
        }
        return totalIngested
    }

    fun reset() {
        synchronized(lock) {
            lastOpRateFailures = 0
            lastMainHwFailures = 0
            lastPipHwFailures = 0
        }
    }

    companion object {
        val shared = NativeQuirkTelemetrySync()
    }
}
