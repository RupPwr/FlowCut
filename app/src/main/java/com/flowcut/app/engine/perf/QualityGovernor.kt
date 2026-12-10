package com.flowcut.app.engine.perf

enum class Level { FULL, REDUCED, MINIMAL }

/** Proactive frame-budget pressure signal derived from native GL/governor telemetry. */
enum class FrameBudgetPressure { CALM, MODERATE_JANK, SEVERE_JANK }

/**
 * Pure Kotlin classifier mapping native C++ frame-time EMA, governor step-downs, and UI JankStats
 * into [FrameBudgetPressure] for [QualityGovernor] without `android.*` dependencies.
 */
object NativePreviewPressureEvaluator {
    fun resolvePressure(
        isPlaying: Boolean,
        emaFrameTimeMs: Float,
        governorStepDowns: Int,
        uiJankPct: Float
    ): FrameBudgetPressure {
        if (uiJankPct >= 35f) return FrameBudgetPressure.SEVERE_JANK
        if (isPlaying) {
            if (governorStepDowns >= 2 || emaFrameTimeMs >= 28.0f) {
                return FrameBudgetPressure.SEVERE_JANK
            }
            if (governorStepDowns >= 1 || emaFrameTimeMs > 20.0f) {
                return FrameBudgetPressure.MODERATE_JANK
            }
        }
        return if (uiJankPct > 12f) FrameBudgetPressure.MODERATE_JANK else FrameBudgetPressure.CALM
    }
}

/**
 * Pure Kotlin performance state machine governing runtime quality levels.
 * Zero android.* dependencies to ensure 100% JVM unit testability.
 *
 * Rules:
 * - Downgrade is INSTANT (e.g. from FULL directly to MINIMAL on severe thermal/memory pressure).
 * - Upgrade is CAUTIOUS: steps up one level at a time only after [upgradeAfterMs] (30 seconds) of sustained calm.
 * - Float.NaN for thermal headroom safely evaluates to false, falling back to frame timing and OS status.
 */
class QualityGovernor(
    private val upgradeAfterMs: Long = 30_000L,
    private val trackGlobal: Boolean = false,
    private val sustainedSevereJankMs: Long = 12_000L,
    private val onSustainedSevereJank: (() -> Unit)? = null
) {

    companion object {
        @Volatile
        var latestLevel: Level = Level.FULL
            internal set
    }

    @Volatile
    var currentLevel: Level = Level.FULL
        private set

    init {
        if (trackGlobal) latestLevel = currentLevel
    }

    private var calmSince: Long = -1L
    private var severeJankMinimalSince: Long = -1L
    private var reportedSustainedSevereJank: Boolean = false

    /**
     * Updates quality level based on current telemetry signals.
     *
     * @param nowMs Current monotonic millisecond timestamp (e.g. SystemClock.uptimeMillis).
     * @param moderate True if PowerManager thermal status is >= MODERATE.
     * @param severe True if PowerManager thermal status is >= SEVERE.
     * @param headroom Forecast thermal headroom (1.0 = throttling threshold, NaN = unsupported).
     * @param lateFramePct Percentage of rendered frames exceeding deadline over recent sampling window.
     * @param memLow True if system reported low memory (e.g. TRIM_MEMORY_RUNNING_CRITICAL).
     * @param budgetPressure Proactive rolling frame-budget signal from native GL & UI telemetry.
     */
    fun update(
        nowMs: Long,
        moderate: Boolean,
        severe: Boolean,
        headroom: Float,
        lateFramePct: Float,
        memLow: Boolean,
        budgetPressure: FrameBudgetPressure = FrameBudgetPressure.CALM
    ): Level {
        val target = when {
            severe || headroom >= 1.0f || memLow ||
                budgetPressure == FrameBudgetPressure.SEVERE_JANK -> Level.MINIMAL
            moderate || headroom >= 0.95f || lateFramePct > 8f ||
                budgetPressure == FrameBudgetPressure.MODERATE_JANK -> Level.REDUCED
            else -> Level.FULL
        }

        if (target.ordinal > currentLevel.ordinal) {
            // Drop immediately
            currentLevel = target
            calmSince = -1L
        } else if (target.ordinal < currentLevel.ordinal) {
            // Step up cautiously after sustained calm
            if (calmSince < 0L) {
                calmSince = nowMs
            } else if (nowMs - calmSince >= upgradeAfterMs) {
                currentLevel = Level.values()[currentLevel.ordinal - 1]
                calmSince = -1L
            }
        } else {
            calmSince = -1L
        }

        // Report sustained SEVERE_JANK persisting even after MINIMAL downgrade (at most once per session).
        if (!reportedSustainedSevereJank &&
            currentLevel == Level.MINIMAL &&
            budgetPressure == FrameBudgetPressure.SEVERE_JANK
        ) {
            if (severeJankMinimalSince < 0L) {
                severeJankMinimalSince = nowMs
            } else if (nowMs - severeJankMinimalSince >= sustainedSevereJankMs) {
                reportedSustainedSevereJank = true
                onSustainedSevereJank?.invoke()
            }
        } else {
            severeJankMinimalSince = -1L
        }

        if (trackGlobal) latestLevel = currentLevel
        return currentLevel
    }

    fun reset() {
        currentLevel = Level.FULL
        calmSince = -1L
        severeJankMinimalSince = -1L
        reportedSustainedSevereJank = false
        if (trackGlobal) latestLevel = Level.FULL
    }
}
