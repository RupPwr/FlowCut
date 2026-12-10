package com.flowcut.app.engine.perf

/**
 * Recoverable exception thrown when an active hardware or software export codec
 * stalls beyond its configured watchdog threshold.
 *
 * Allows [com.flowcut.app.engine.export.ExportCoordinator] and [com.flowcut.app.engine.export.ExportDevicePolicy]
 * to record the stall in [SessionGuard] and retry cleanly on the next fallback pass.
 */
class CodecStallException(
    val stage: String,
    val stalledMs: Long,
    val codecName: String? = null,
    message: String = "Codec stalled in $stage after ${stalledMs}ms" +
        if (codecName != null) " ($codecName)" else ""
) : RuntimeException(message)
