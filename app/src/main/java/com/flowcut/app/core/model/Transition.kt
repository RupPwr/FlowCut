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

    fun isEligible(leftClipDurationMs: Long, rightClipDurationMs: Long): Boolean =
        leftClipDurationMs >= MIN_CLIP_DURATION_MS && rightClipDurationMs >= MIN_CLIP_DURATION_MS
}


