package com.flowcut.app.core.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Immutable
@Serializable
data class Transition(
    val type: TransitionType = TransitionType.NONE,
    val durationMs: Long = 0L
)

@Serializable
enum class TransitionType(val glId: Int, val displayName: String) {
    NONE(0, "None"),
    SLIDE(1, "Slide"),
    CIRCLE(2, "Circle"),
    ZOOM(3, "Zoom"),
    FADE(4, "Fade")
}

object TransitionConstraints {
    /**
     * Minimum available duration (1.40 seconds) required for BOTH adjacent main-track clips
     * before a transition animation may be enabled or applied between them.
     */
    const val MIN_CLIP_DURATION_MS: Long = 1400L

    /** Minimum non-zero transition duration (0.10s). */
    const val MIN_TRANSITION_DURATION_MS: Long = 100L

    /** Global upper cap for a single transition overlap (3.00s). */
    const val MAX_TRANSITION_DURATION_CAP_MS: Long = 3000L

    fun isEligible(leftClipDurationMs: Long, rightClipDurationMs: Long): Boolean =
        leftClipDurationMs >= MIN_CLIP_DURATION_MS && rightClipDurationMs >= MIN_CLIP_DURATION_MS

    /**
     * Canonical maximum safe transition overlap duration between two adjacent clips.
     * Bounded by `min(left, right) / 2` so consecutive junctions on either side of any clip
     * satisfy `d[j - 1] + d[j] <= dur[j]` (zero 3-way clip overlap across MainIndex, Preview,
     * Audio, and Export), and capped at [MAX_TRANSITION_DURATION_CAP_MS].
     */
    fun maxDurationMs(leftClipDurationMs: Long, rightClipDurationMs: Long): Long {
        if (!isEligible(leftClipDurationMs, rightClipDurationMs)) return 0L
        return minOf(minOf(leftClipDurationMs, rightClipDurationMs) / 2L, MAX_TRANSITION_DURATION_CAP_MS)
    }

    /**
     * Clamps [requestedMs] into the valid overlap range for two adjacent clips,
     * returning 0L when the junction is ineligible.
     */
    fun clampDurationMs(requestedMs: Long, leftClipDurationMs: Long, rightClipDurationMs: Long): Long {
        val maxMs = maxDurationMs(leftClipDurationMs, rightClipDurationMs)
        if (maxMs <= 0L) return 0L
        return requestedMs.coerceIn(minOf(MIN_TRANSITION_DURATION_MS, maxMs), maxMs)
    }
}



