package com.flowcut.app.ui.exportanim

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Operational state of the Photolithography Export Animation System.
 */
enum class LithographyStatus {
    IDLE,
    SCANNING,
    PAUSED,
    COMPLETED,
    CANCELLED,
    ERROR
}

/**
 * Immutable frame-by-frame snapshot produced by [AnimationStateManager] and consumed
 * by all renderers (Machine, Wafer, Beams, Glow & Lighting).
 */
data class LithographyAnimationSnapshot(
    val status: LithographyStatus = LithographyStatus.IDLE,
    val realProgress: Float = 0f,
    val displayProgress: Float = 0f,
    val elapsedSec: Float = 0f,
    val deltaSec: Float = 0f,
    val beamPower: Float = 0f,
    val completionSweepProgress: Float = 0f,
    val statusPulse: Float = 0f,
    val revealedCells: Int = 0,
    val totalCells: Int = 0,
    val isActiveLoopNeeded: Boolean = false
)

/**
 * Synchronizes real export progress (0.0f..1.0f) into smooth, visually responsive
 * display progress without ever fabricating fake progress ahead of the real encoder.
 *
 * Design guarantees:
 * - [displayProgress] is strictly bounded to `[0f, realProgress]` during active export
 *   (never overshoots or simulates fake forward progress when encoder stalls).
 * - On [LithographyStatus.COMPLETED], snaps cleanly to `1.0f` so 100% of pixels reveal.
 * - On [LithographyStatus.CANCELLED] or [LithographyStatus.ERROR], freezes cleanly at the
 *   exact progress reached when the export halted.
 */
class ExportProgressController {

    var realProgress: Float = 0f
        private set

    var displayProgress: Float = 0f
        private set

    fun reset() {
        realProgress = 0f
        displayProgress = 0f
    }

    /**
     * Feeds the latest ground-truth export progress from the Export Pipeline.
     */
    fun updateRealProgress(progress: Float, status: LithographyStatus) {
        val clamped = progress.coerceIn(0f, 1f)
        when (status) {
            LithographyStatus.IDLE -> {
                realProgress = 0f
                displayProgress = 0f
            }
            LithographyStatus.SCANNING -> {
                // Keep progress monotonic within an export session unless explicitly reset
                realProgress = max(realProgress, clamped)
            }
            LithographyStatus.COMPLETED -> {
                realProgress = 1f
            }
            LithographyStatus.PAUSED,
            LithographyStatus.CANCELLED,
            LithographyStatus.ERROR -> {
                // Freeze at exact real progress reached; never advance further
                if (clamped > 0f) {
                    realProgress = max(realProgress, clamped)
                }
            }
        }
    }

    /**
     * Advances smooth display interpolation toward [realProgress] on each 60 FPS frame tick.
     * Strictly guarantees `displayProgress <= realProgress`.
     */
    fun step(deltaSec: Float, status: LithographyStatus): Float {
        val dt = deltaSec.coerceIn(0f, 0.1f)
        when (status) {
            LithographyStatus.IDLE -> {
                displayProgress = 0f
            }
            LithographyStatus.SCANNING -> {
                val target = realProgress
                if (displayProgress < target) {
                    val gap = target - displayProgress
                    // Exponential catch-up with fast minimum slew so pixel printing feels crisp
                    val stepAmount = max(gap * min(1f, dt * 11f), dt * 0.18f)
                    displayProgress = min(target, displayProgress + stepAmount)
                } else if (displayProgress > target) {
                    displayProgress = target
                }
            }
            LithographyStatus.COMPLETED -> {
                val target = 1f
                if (displayProgress < target) {
                    val gap = target - displayProgress
                    val stepAmount = max(gap * min(1f, dt * 14f), dt * 0.45f)
                    displayProgress = min(target, displayProgress + stepAmount)
                } else {
                    displayProgress = 1f
                }
            }
            LithographyStatus.PAUSED,
            LithographyStatus.CANCELLED,
            LithographyStatus.ERROR -> {
                // Freeze immediately where export stopped; do not fake additional printing
                displayProgress = min(displayProgress, realProgress)
            }
        }
        return displayProgress
    }
}

/**
 * Coordinates lifecycle transitions, real progress synchronization, laser power ramps,
 * completion holographic verification sweep, and error/cancel indicators.
 */
class AnimationStateManager(
    val progressController: ExportProgressController = ExportProgressController()
) {
    var status: LithographyStatus = LithographyStatus.IDLE
        private set

    private var elapsedSec: Float = 0f
    private var beamPower: Float = 0f
    private var completionSweepProgress: Float = 0f
    private var completionSettleTimer: Float = 0f
    private var statusPulsePhase: Float = 0f

    fun reset() {
        status = LithographyStatus.IDLE
        progressController.reset()
        elapsedSec = 0f
        beamPower = 0f
        completionSweepProgress = 0f
        completionSettleTimer = 0f
        statusPulsePhase = 0f
    }

    /**
     * Pushes external export pipeline state into the animation state machine.
     * Returns `true` if a brand-new export session started (signaling reveal engine to re-seed).
     */
    fun syncExternalState(newStatus: LithographyStatus, realProgress: Float): Boolean {
        val startedNewSession = newStatus == LithographyStatus.SCANNING &&
            ((status != LithographyStatus.SCANNING && status != LithographyStatus.PAUSED) ||
                (realProgress <= 0.001f && progressController.realProgress > 0.1f))

        if (startedNewSession) {
            progressController.reset()
            completionSweepProgress = 0f
            completionSettleTimer = 0f
        }

        if (newStatus == LithographyStatus.COMPLETED && status != LithographyStatus.COMPLETED) {
            completionSweepProgress = 0f
            completionSettleTimer = 0f
        }

        status = newStatus
        progressController.updateRealProgress(realProgress, newStatus)
        return startedNewSession
    }

    /**
     * Advances the state machine by one display frame (`deltaSec`).
     */
    fun tick(
        deltaSec: Float,
        revealedCells: Int,
        totalCells: Int
    ): LithographyAnimationSnapshot {
        val dt = deltaSec.coerceIn(0f, 0.05f)
        elapsedSec += dt

        val displayProgress = progressController.step(dt, status)

        // Smooth laser beam power envelope
        val targetBeamPower = when (status) {
            LithographyStatus.SCANNING -> 1f
            LithographyStatus.COMPLETED -> if (displayProgress < 0.999f) 0.85f else 0f
            LithographyStatus.IDLE,
            LithographyStatus.PAUSED,
            LithographyStatus.CANCELLED,
            LithographyStatus.ERROR -> 0f
        }
        val rampSpeed = if (targetBeamPower > beamPower) 7.5f else 5.0f
        beamPower = moveToward(beamPower, targetBeamPower, dt * rampSpeed)

        // Completion verification sheen sweeps once across wafer after 100% pixels settle
        if (status == LithographyStatus.COMPLETED && displayProgress >= 0.999f) {
            if (completionSweepProgress < 1f) {
                completionSweepProgress = min(1f, completionSweepProgress + dt * 0.92f)
            } else {
                completionSettleTimer += dt
            }
        } else if (status != LithographyStatus.COMPLETED) {
            completionSweepProgress = 0f
            completionSettleTimer = 0f
        }

        // Gentle industrial beacon pulse for active/cancelled/error LEDs
        statusPulsePhase = (statusPulsePhase + dt * 2.8f) % (Math.PI.toFloat() * 2f)
        val statusPulse = 0.5f + 0.5f * kotlin.math.sin(statusPulsePhase)

        val isActiveLoopNeeded = when (status) {
            LithographyStatus.SCANNING -> true
            LithographyStatus.COMPLETED -> displayProgress < 1f || beamPower > 0.005f || completionSweepProgress < 1f || completionSettleTimer < 0.7f
            LithographyStatus.CANCELLED,
            LithographyStatus.ERROR -> true // Keep subtle status beacon alive while on screen
            LithographyStatus.PAUSED,
            LithographyStatus.IDLE -> beamPower > 0.005f
        }

        return LithographyAnimationSnapshot(
            status = status,
            realProgress = progressController.realProgress,
            displayProgress = displayProgress,
            elapsedSec = elapsedSec,
            deltaSec = dt,
            beamPower = beamPower,
            completionSweepProgress = completionSweepProgress,
            statusPulse = statusPulse,
            revealedCells = revealedCells,
            totalCells = totalCells,
            isActiveLoopNeeded = isActiveLoopNeeded
        )
    }

    private fun moveToward(current: Float, target: Float, maxDelta: Float): Float {
        return when {
            abs(target - current) <= maxDelta -> target
            target > current -> current + maxDelta
            else -> current - maxDelta
        }
    }
}
