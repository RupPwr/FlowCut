package com.flowcut.app.engine.perf

/** Proactive frame-budget pressure signal derived from rolling GL frame timing. */
enum class FrameBudgetPressure { CALM, MODERATE_JANK, SEVERE_JANK }

/**
 * Pure-Kotlin, zero-allocation rolling-window frame-time tracker for the GL render thread.
 *
 * Uses primitive [LongArray] ring buffers and an in-place insertion-sorted scratch buffer
 * to compute rolling average draw time, p95 draw time, frame interval average, over-budget
 * percentage, and hysteresis-gated [FrameBudgetPressure] with zero heap allocations per frame.
 */
class RenderFrameBudgetTracker(
    val windowSize: Int = DEFAULT_WINDOW_SIZE,
    val targetFrameBudgetNs: Long = DEFAULT_60FPS_BUDGET_NS,
    private val moderateStreakThreshold: Int = DEFAULT_MODERATE_STREAK,
    private val severeStreakThreshold: Int = DEFAULT_SEVERE_STREAK,
    private val recoveryCalmFrames: Int = DEFAULT_RECOVERY_CALM_FRAMES,
) {
    init {
        require(windowSize >= 4) { "windowSize must be >= 4" }
        require(targetFrameBudgetNs > 0L) { "targetFrameBudgetNs must be positive" }
        require(moderateStreakThreshold >= 1) { "moderateStreakThreshold must be >= 1" }
        require(severeStreakThreshold >= moderateStreakThreshold) {
            "severeStreakThreshold must be >= moderateStreakThreshold"
        }
        require(recoveryCalmFrames >= 1) { "recoveryCalmFrames must be >= 1" }
    }

    private val drawDurationsNs = LongArray(windowSize)
    private val frameIntervalsNs = LongArray(windowSize)
    private val sortScratch = LongArray(windowSize)

    private var drawIndex = 0
    private var drawCount = 0
    private var drawSumNs = 0L
    private var overBudgetWindowCount = 0

    private var intervalIndex = 0
    private var intervalCount = 0
    private var intervalSumNs = 0L
    private var lastFrameStartNs = 0L

    private var consecutiveOverBudget = 0
    private var consecutiveCalm = 0

    @Volatile var sampleCount: Int = 0
        private set
    @Volatile var rollingAvgDrawNs: Long = 0L
        private set
    @Volatile var p95DrawNs: Long = 0L
        private set
    @Volatile var rollingAvgIntervalNs: Long = 0L
        private set
    @Volatile var overBudgetPct: Float = 0f
        private set
    @Volatile var consecutiveOverBudgetStreak: Int = 0
        private set
    @Volatile var pressureState: FrameBudgetPressure = FrameBudgetPressure.CALM
        private set

    fun recordFrame(drawDurationNs: Long, frameStartNs: Long, isPlaying: Boolean): Boolean {
        val clampedDraw = drawDurationNs.coerceAtLeast(0L)
        val isOverBudget = clampedDraw > targetFrameBudgetNs

        if (drawCount == windowSize) {
            val evicted = drawDurationsNs[drawIndex]
            drawSumNs -= evicted
            if (evicted > targetFrameBudgetNs) {
                overBudgetWindowCount = (overBudgetWindowCount - 1).coerceAtLeast(0)
            }
        } else {
            drawCount++
        }

        drawDurationsNs[drawIndex] = clampedDraw
        drawSumNs += clampedDraw
        if (isOverBudget) {
            overBudgetWindowCount++
            consecutiveOverBudget++
            consecutiveCalm = 0
        } else {
            consecutiveOverBudget = 0
            consecutiveCalm++
        }
        drawIndex = (drawIndex + 1) % windowSize

        if (isPlaying) {
            if (lastFrameStartNs > 0L && frameStartNs > lastFrameStartNs) {
                val intervalNs = frameStartNs - lastFrameStartNs
                if (intervalNs <= MAX_VALID_INTERVAL_NS) recordInterval(intervalNs)
            }
            lastFrameStartNs = frameStartNs
        } else {
            lastFrameStartNs = 0L
        }

        val computedP95 = computeP95ZeroAlloc()
        val computedOverPct = if (drawCount > 0) {
            (overBudgetWindowCount.toFloat() / drawCount.toFloat()) * 100f
        } else 0f

        updatePressureHysteresis(computedP95, computedOverPct)

        sampleCount = drawCount
        rollingAvgDrawNs = if (drawCount > 0) drawSumNs / drawCount else 0L
        p95DrawNs = computedP95
        rollingAvgIntervalNs = if (intervalCount > 0) intervalSumNs / intervalCount else 0L
        overBudgetPct = computedOverPct
        consecutiveOverBudgetStreak = consecutiveOverBudget
        return isOverBudget
    }

    fun onPlaybackPaused() {
        lastFrameStartNs = 0L
    }

    fun reset() {
        for (i in 0 until windowSize) {
            drawDurationsNs[i] = 0L
            frameIntervalsNs[i] = 0L
            sortScratch[i] = 0L
        }
        drawIndex = 0; drawCount = 0; drawSumNs = 0L; overBudgetWindowCount = 0
        intervalIndex = 0; intervalCount = 0; intervalSumNs = 0L; lastFrameStartNs = 0L
        consecutiveOverBudget = 0; consecutiveCalm = 0
        sampleCount = 0; rollingAvgDrawNs = 0L; p95DrawNs = 0L; rollingAvgIntervalNs = 0L
        overBudgetPct = 0f; consecutiveOverBudgetStreak = 0
        pressureState = FrameBudgetPressure.CALM
    }

    private fun recordInterval(intervalNs: Long) {
        if (intervalCount == windowSize) intervalSumNs -= frameIntervalsNs[intervalIndex]
        else intervalCount++
        frameIntervalsNs[intervalIndex] = intervalNs
        intervalSumNs += intervalNs
        intervalIndex = (intervalIndex + 1) % windowSize
    }

    private fun computeP95ZeroAlloc(): Long {
        val n = drawCount
        if (n <= 0) return 0L
        for (i in 0 until n) sortScratch[i] = drawDurationsNs[i]
        for (i in 1 until n) {
            val key = sortScratch[i]
            var j = i - 1
            while (j >= 0 && sortScratch[j] > key) {
                sortScratch[j + 1] = sortScratch[j]
                j--
            }
            sortScratch[j + 1] = key
        }
        return sortScratch[((n - 1) * 95) / 100]
    }

    private fun updatePressureHysteresis(p95Ns: Long, overPct: Float) {
        val severeP95Threshold = (targetFrameBudgetNs * 7L) / 4L
        val moderateP95Threshold = (targetFrameBudgetNs * 23L) / 20L
        val isSevereNow = consecutiveOverBudget >= severeStreakThreshold ||
            (drawCount >= severeStreakThreshold && (p95Ns > severeP95Threshold || overPct >= 40f))
        val isModerateNow = consecutiveOverBudget >= moderateStreakThreshold ||
            (drawCount >= moderateStreakThreshold && (p95Ns > moderateP95Threshold || overPct >= 20f))

        pressureState = when (pressureState) {
            FrameBudgetPressure.CALM -> when {
                isSevereNow -> FrameBudgetPressure.SEVERE_JANK
                isModerateNow -> FrameBudgetPressure.MODERATE_JANK
                else -> FrameBudgetPressure.CALM
            }
            FrameBudgetPressure.MODERATE_JANK -> when {
                isSevereNow -> FrameBudgetPressure.SEVERE_JANK
                consecutiveCalm >= recoveryCalmFrames && !isModerateNow -> FrameBudgetPressure.CALM
                else -> FrameBudgetPressure.MODERATE_JANK
            }
            FrameBudgetPressure.SEVERE_JANK -> when {
                consecutiveCalm >= recoveryCalmFrames && !isModerateNow -> FrameBudgetPressure.CALM
                consecutiveCalm >= (recoveryCalmFrames / 2).coerceAtLeast(1) && !isSevereNow ->
                    FrameBudgetPressure.MODERATE_JANK
                else -> FrameBudgetPressure.SEVERE_JANK
            }
        }
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE = 60
        const val DEFAULT_60FPS_BUDGET_NS = 16_666_667L
        const val DEFAULT_MODERATE_STREAK = 4
        const val DEFAULT_SEVERE_STREAK = 10
        const val DEFAULT_RECOVERY_CALM_FRAMES = 30
        private const val MAX_VALID_INTERVAL_NS = 500_000_000L
    }
}
