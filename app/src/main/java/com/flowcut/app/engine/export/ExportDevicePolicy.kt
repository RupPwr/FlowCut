package com.flowcut.app.engine.export

import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Tier
import kotlin.math.roundToInt

class ExportFrameTimeoutException(val frameIndex: Int) :
    Exception("Decoder frame $frameIndex par timeout")

/**
 * Pure-Kotlin device-adaptive policy for Android 11+ (API 30+) offline video exports.
 *
 * Adapts memory budgets, texture/PIP resolution caps, decoder instance caps, bitrate ceilings,
 * thermal/battery pacing, and failure recovery across Low-End (2–3 GB / 32-bit / 4-core),
 * Mid-Range (4–6 GB), and High-End (8+ GB 64-bit) devices without ever hard-blocking 2K/4K 60 FPS.
 *
 * Zero android.* dependencies for 100% JVM unit testability.
 */
enum class ExportThermalLevel {
    NORMAL,
    MODERATE,
    SEVERE,
    CRITICAL
}

enum class FailureRecoveryAction {
    /** Do not retry (e.g. user cancel, disk full ENOSPC, no clips, storage permission, output verification mismatch). */
    ABORT_IMMEDIATELY,
    /** Reclaim memory and retry at the exact same resolution & FPS using low-memory resource mode. */
    RETRY_LOW_MEMORY_SAME_SPEC,
    /** Try the next compatible encoder / codec at the exact same resolution & FPS. */
    TRY_NEXT_CANDIDATE
}

data class ExportRuntimeSignals(
    val availableRamMb: Long = 2048L,
    val isLowMemory: Boolean = false,
    val thermalLevel: ExportThermalLevel = ExportThermalLevel.NORMAL,
    val thermalHeadroom: Float = Float.NaN,
    val batteryPercent: Int = 100,
    val isPowerSaveMode: Boolean = false,
    val isCharging: Boolean = false
)

data class ExportRuntimePlan(
    val tier: Tier,
    val isMemoryConstrained: Boolean,
    val overlayTexBudgetMb: Int,
    val textBakeScale: Float,
    val pipMaxDim: Int,
    val maxAudioOverlayDecoders: Int,
    val maxPendingMuxerBytes: Long,
    val periodicTrimIntervalFrames: Int,
    val frameGateTimeoutMs: Long,
    val copyBufferSizeBytes: Int,
    val audioBitrateBps: Int,
    val useLowCpuPriority: Boolean
)

data class ExportPacingDecision(
    val delayMs: Long,
    val shouldTrimCaches: Boolean,
    val shouldFlushGpu: Boolean,
    val frameGateTimeoutMs: Long
)

object ExportDevicePolicy {

    /**
     * Maps Android PowerManager.THERMAL_STATUS_* integer constants (API 29+/30+) to [ExportThermalLevel].
     * 0 = NONE, 1 = LIGHT, 2 = MODERATE, 3 = SEVERE, 4 = CRITICAL, 5 = EMERGENCY, 6 = SHUTDOWN.
     */
    fun mapAndroidThermalStatus(androidThermalStatus: Int): ExportThermalLevel = when {
        androidThermalStatus >= 4 -> ExportThermalLevel.CRITICAL
        androidThermalStatus == 3 -> ExportThermalLevel.SEVERE
        androidThermalStatus == 2 -> ExportThermalLevel.MODERATE
        else -> ExportThermalLevel.NORMAL
    }

    /**
     * Resolves the effective export device tier from [DeviceCapabilityMatrix] (which already
     * accounts for 32-bit address space limits, <= 4 CPU cores, RAM, and single-VPU quirks).
     */
    fun resolveEffectiveTier(profile: DeviceProfile): Tier =
        DeviceCapabilityMatrix.resolve(profile).tier

    fun resolveEffectiveTier(matrix: DeviceCapabilityMatrix): Tier = matrix.tier

    /**
     * Builds the initial device-adaptive resource & memory plan for an offline export session.
     * When [lowMemoryMode] is true, resource caches and buffers are tightened aggressively while
     * strictly preserving the user-selected output resolution and FPS.
     */
    fun buildRuntimePlan(
        profile: DeviceProfile,
        spec: OutputSpec,
        signals: ExportRuntimeSignals = ExportRuntimeSignals(),
        isHardwareEncoder: Boolean = true,
        lowMemoryMode: Boolean = false
    ): ExportRuntimePlan {
        val tier = resolveEffectiveTier(profile)
        val outSize = spec.size()
        val shortSide = minOf(outSize.w, outSize.h)
        val longSide = maxOf(outSize.w, outSize.h)
        val isHighRes = shortSide >= 1440
        val is4k = shortSide >= 2160
        val isMemoryConstrained = lowMemoryMode ||
            signals.isLowMemory ||
            profile.isLowRam ||
            !profile.is64Bit ||
            (signals.availableRamMb in 1L..500L)

        // Overlay GPU/bitmap texture cache budget scaled strictly to device tier & available RAM
        val baseTexBudgetMb = when (tier) {
            Tier.LOW -> 28
            Tier.MID -> 64
            Tier.HIGH -> 128
        }
        val overlayTexBudgetMb = when {
            lowMemoryMode -> 12
            isMemoryConstrained -> (baseTexBudgetMb / 2).coerceIn(16, 48)
            !isHardwareEncoder && is4k -> (baseTexBudgetMb * 3 / 4).coerceAtLeast(24)
            else -> baseTexBudgetMb
        }

        // High-DPI text/image bake scale: preserve crisp 2.0x on capable 64-bit devices while
        // preventing 4x texture RAM spikes on low-RAM / 32-bit Android 11+ devices.
        val idealBakeScale = (shortSide.toFloat() / 1080f).coerceIn(1.0f, 2.0f)
        val textBakeScale = when {
            lowMemoryMode || tier == Tier.LOW || isMemoryConstrained -> 1.0f
            tier == Tier.MID -> idealBakeScale.coerceAtMost(if (isHardwareEncoder) 1.5f else 1.25f)
            else -> idealBakeScale.coerceAtMost(if (isHardwareEncoder) 2.0f else 1.5f)
        }

        // Video PIP decode cap: avoid exhausting MediaMetadataRetriever / RAM on low-end or SW exports
        val pipTierCap = when {
            lowMemoryMode -> 480
            tier == Tier.LOW -> if (isHardwareEncoder && !isMemoryConstrained) 720 else 640
            tier == Tier.MID -> if (isHardwareEncoder && !isMemoryConstrained) 1080 else 720
            else -> if (isHardwareEncoder) 1440 else 1080
        }
        val pipMaxDim = minOf(longSide, pipTierCap).coerceIn(480, pipTierCap)

        // Audio overlay decoder concurrency cap (keeps MediaCodec audio slots within OS limits)
        val maxAudioOverlayDecoders = when {
            lowMemoryMode -> 1
            tier == Tier.LOW || isMemoryConstrained -> 2
            tier == Tier.MID -> 4
            else -> 6
        }

        // Cap pre-muxer pending sample buffer in heap while tracks initialize
        val maxPendingMuxerBytes = when {
            lowMemoryMode -> 2L * 1024L * 1024L
            tier == Tier.LOW || isMemoryConstrained -> 4L * 1024L * 1024L
            tier == Tier.MID -> 8L * 1024L * 1024L
            else -> 16L * 1024L * 1024L
        }

        // Periodic cache pruning interval (more frequent on constrained / high-res / SW exports)
        val periodicTrimIntervalFrames = when {
            lowMemoryMode -> 12
            tier == Tier.LOW || isMemoryConstrained -> 24
            !isHardwareEncoder || is4k -> 45
            tier == Tier.MID -> 60
            else -> 120
        }

        // Adaptive FrameGate wait timeout so slower low-end / SW / 4K GOP seeks never spuriously time out
        val frameGateTimeoutMs = computeFrameGateTimeoutMs(
            tier = tier,
            isHardwareEncoder = isHardwareEncoder,
            isHighRes = isHighRes,
            thermalLevel = signals.thermalLevel
        )

        val copyBufferSizeBytes = when {
            lowMemoryMode -> 16 * 1024
            tier == Tier.LOW || isMemoryConstrained -> 32 * 1024
            else -> 64 * 1024
        }

        // AAC audio bitrate: 128 kbps on low-end / low-memory / power-save mode, 192 kbps on mid/high
        val audioBitrateBps = if (lowMemoryMode || tier == Tier.LOW || signals.isPowerSaveMode) 128_000 else 192_000

        // Lower worker priority on <= 4-core or LOW-tier or SW exports so system UI never ANRs
        val useLowCpuPriority = (lowMemoryMode || tier == Tier.LOW || profile.cpuCores <= 4 || !isHardwareEncoder)

        return ExportRuntimePlan(
            tier = tier,
            isMemoryConstrained = isMemoryConstrained,
            overlayTexBudgetMb = overlayTexBudgetMb,
            textBakeScale = textBakeScale,
            pipMaxDim = pipMaxDim,
            maxAudioOverlayDecoders = maxAudioOverlayDecoders,
            maxPendingMuxerBytes = maxPendingMuxerBytes,
            periodicTrimIntervalFrames = periodicTrimIntervalFrames,
            frameGateTimeoutMs = frameGateTimeoutMs,
            copyBufferSizeBytes = copyBufferSizeBytes,
            audioBitrateBps = audioBitrateBps,
            useLowCpuPriority = useLowCpuPriority
        )
    }

    /**
     * Adapts target video bitrate to the device tier & encoder mode while honoring codec bounds.
     * Prevents low-RAM / software-encoded 2K & 4K exports from stalling or exhausting encoder buffers,
     * while NEVER reducing resolution or FPS.
     */
    fun effectiveBitrateBps(
        profile: DeviceProfile,
        spec: OutputSpec,
        choice: ExportCapabilities.Choice,
        requestedBps: Int,
        lowMemoryMode: Boolean = false
    ): Int {
        val baseSafe = ExportCapabilities.effectiveBitrateBps(spec, choice, requestedBps)
        val tier = resolveEffectiveTier(profile)
        val is4k = minOf(choice.width, choice.height) >= 2160
        val is2k = minOf(choice.width, choice.height) >= 1440

        val tierScale = when {
            lowMemoryMode -> if (is4k) 0.55f else if (is2k) 0.65f else 0.75f
            choice.hardware -> when (tier) {
                Tier.LOW -> if (is4k) 0.80f else if (is2k) 0.88f else 1.0f
                else -> 1.0f
            }
            // Software encoders: trim extreme bitrates on low/mid devices to reduce CPU & RAM pressure
            tier == Tier.LOW -> if (is4k) 0.65f else if (is2k) 0.75f else 0.85f
            tier == Tier.MID -> if (is4k) 0.80f else 0.90f
            else -> 1.0f
        }
        val scaled = (baseSafe.toDouble() * tierScale.toDouble()).roundToInt()
        return ExportCapabilities.clampBitrate(scaled, choice.minBps, choice.maxBps)
    }

    /**
     * Evaluates dynamic per-frame thermal, battery, and memory pacing during long exports.
     * Keeps export at full speed (0 ms delay) when cool and healthy, and progressively throttles
     * under MODERATE / SEVERE / CRITICAL thermals or low-battery power-save conditions.
     */
    fun evaluatePacing(
        profile: DeviceProfile,
        signals: ExportRuntimeSignals,
        isHardwareEncoder: Boolean,
        isHighRes: Boolean = false
    ): ExportPacingDecision {
        val tier = resolveEffectiveTier(profile)
        val effectiveThermal = resolveEffectiveThermalLevel(signals.thermalLevel, signals.thermalHeadroom)

        val thermalDelayMs = when (effectiveThermal) {
            ExportThermalLevel.NORMAL -> 0L
            ExportThermalLevel.MODERATE -> if (isHardwareEncoder) 5L else 12L
            ExportThermalLevel.SEVERE -> if (isHardwareEncoder) 22L else 36L
            ExportThermalLevel.CRITICAL -> if (isHardwareEncoder) 65L else 95L
        }

        val batterySaverDelayMs = when {
            signals.isCharging -> 0L
            signals.batteryPercent in 1..15 -> if (isHardwareEncoder) 10L else 16L
            signals.isPowerSaveMode -> if (isHardwareEncoder) 6L else 10L
            else -> 0L
        }

        val delayMs = maxOf(thermalDelayMs, batterySaverDelayMs)
        val lowRamPressure = signals.isLowMemory || (signals.availableRamMb in 1L..380L)
        val shouldTrimCaches = lowRamPressure ||
            effectiveThermal == ExportThermalLevel.SEVERE ||
            effectiveThermal == ExportThermalLevel.CRITICAL
        val shouldFlushGpu = lowRamPressure || effectiveThermal == ExportThermalLevel.CRITICAL
        val timeoutMs = computeFrameGateTimeoutMs(
            tier = tier,
            isHardwareEncoder = isHardwareEncoder,
            isHighRes = isHighRes,
            thermalLevel = effectiveThermal
        )

        return ExportPacingDecision(
            delayMs = delayMs,
            shouldTrimCaches = shouldTrimCaches,
            shouldFlushGpu = shouldFlushGpu,
            frameGateTimeoutMs = timeoutMs
        )
    }

    /**
     * Classifies an export attempt failure so [ExportCoordinator] avoids pointless retries on
     * non-recoverable errors (disk full, permission, cancellation, verification mismatch) and
     * switches to low-memory resource mode at the exact same resolution & FPS on OutOfMemoryError.
     */
    fun classifyFailureAction(error: Throwable): FailureRecoveryAction {
        if (error is ExportVerificationException) {
            return FailureRecoveryAction.ABORT_IMMEDIATELY
        }
        if (error is OutOfMemoryError || error.cause is OutOfMemoryError) {
            return FailureRecoveryAction.RETRY_LOW_MEMORY_SAME_SPEC
        }
        if (error is com.flowcut.app.engine.perf.CodecStallException || error is ExportFrameTimeoutException) {
            return FailureRecoveryAction.TRY_NEXT_CANDIDATE
        }
        val msg = error.message.orEmpty()
        return when {
            msg.contains("cancelled", ignoreCase = true) ||
                msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space left", ignoreCase = true) ||
                msg.contains("Not enough storage", ignoreCase = true) ||
                msg.contains("No clips", ignoreCase = true) ||
                msg.contains("MediaStore", ignoreCase = true) ||
                msg.contains("output stream", ignoreCase = true) ->
                FailureRecoveryAction.ABORT_IMMEDIATELY
            else -> FailureRecoveryAction.TRY_NEXT_CANDIDATE
        }
    }

    private fun resolveEffectiveThermalLevel(
        statusLevel: ExportThermalLevel,
        headroom: Float
    ): ExportThermalLevel {
        val headroomLevel = when {
            headroom.isNaN() || headroom < 0f -> ExportThermalLevel.NORMAL
            headroom >= 0.95f -> ExportThermalLevel.CRITICAL
            headroom >= 0.88f -> ExportThermalLevel.SEVERE
            headroom >= 0.78f -> ExportThermalLevel.MODERATE
            else -> ExportThermalLevel.NORMAL
        }
        return if (headroomLevel.ordinal > statusLevel.ordinal) headroomLevel else statusLevel
    }

    private fun computeFrameGateTimeoutMs(
        tier: Tier,
        isHardwareEncoder: Boolean,
        isHighRes: Boolean,
        thermalLevel: ExportThermalLevel
    ): Long {
        var timeoutMs = when (tier) {
            Tier.LOW -> 7500L
            Tier.MID -> 5000L
            Tier.HIGH -> 3500L
        }
        if (!isHardwareEncoder) timeoutMs += 3000L
        if (isHighRes) timeoutMs += 2000L
        if (thermalLevel == ExportThermalLevel.SEVERE || thermalLevel == ExportThermalLevel.CRITICAL) {
            timeoutMs += 2500L
        }
        return timeoutMs.coerceIn(3500L, 15000L)
    }
}
