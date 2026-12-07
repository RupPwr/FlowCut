package com.flowcut.app.ui

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.ClipAnimation
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipChromaKey
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipFilterState
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.model.Project
import com.flowcut.app.model.Transition

/**
 * All clip-level and junction-level operations eligible for the Universal Apply to All system.
 */
enum class ApplyToAllOperation {
    TRANSFORM,
    CROP,
    SPEED,
    VOLUME,
    ADJUST,
    BACKGROUND,
    OPACITY,
    ANIMATION,
    CHROMA_KEY,
    FILTER,
    TRANSITION
}

/**
 * Describes the most recent compatible setting change made by the user.
 * Optional live override fields allow tapping Preview's Apply to All button even while
 * a tool bottom sheet is open with uncommitted live preview changes.
 */
data class ApplyToAllRequest(
    val operation: ApplyToAllOperation,
    val sourceClipId: String? = null,
    val sourceClipIndex: Int? = null,
    val sourceJunctionIndex: Int? = null,
    val speedOverride: Float? = null,
    val volumeOverride: Float? = null,
    val adjustOverride: ClipColorAdjust? = null,
    val backgroundOverride: ClipBackground? = null,
    val opacityOverride: Float? = null,
    val animationOverride: ClipAnimation? = null,
    val chromaKeyOverride: ClipChromaKey? = null,
    val filterPresetIdOverride: Int? = null,
    val filterIntensityOverride: Float? = null,
    val transitionModeOverride: Int? = null,
    val transitionDurationMsOverride: Long? = null
)

/**
 * Pre-apply snapshot captured right before applying an operation across all clips/junctions,
 * enabling clean one-tap toggle-off restoration for whichever tool is active.
 */
sealed class UniversalApplyToAllSnapshot {
    data class Transforms(
        val sourceClipId: String,
        val previousTransforms: Map<String, ClipTransform>
    ) : UniversalApplyToAllSnapshot()

    data class Opacities(
        val sourceClipId: String,
        val previousOpacities: Map<String, Float>
    ) : UniversalApplyToAllSnapshot()

    data class Volumes(
        val sourceClipId: String,
        val previousVolumes: Map<String, Float>
    ) : UniversalApplyToAllSnapshot()

    data class Speeds(
        val sourceClipId: String,
        val previousProject: Project,
        val previousTimeMaps: Map<String, TimeMap>
    ) : UniversalApplyToAllSnapshot()

    data class ColorAdjusts(
        val sourceClipId: String,
        val previousAdjusts: Map<String, ClipColorAdjust>
    ) : UniversalApplyToAllSnapshot()

    data class Backgrounds(
        val sourceClipId: String,
        val previousBackgrounds: Map<String, ClipBackground>
    ) : UniversalApplyToAllSnapshot()

    data class Animations(
        val sourceClipId: String,
        val previousAnimations: Map<String, ClipAnimation>
    ) : UniversalApplyToAllSnapshot()

    data class ChromaKeys(
        val sourceClipId: String,
        val previousChromaKeys: Map<String, ClipChromaKey>
    ) : UniversalApplyToAllSnapshot()

    data class Filters(
        val sourceClipId: String,
        val previousFilters: Map<String, ClipFilterState>
    ) : UniversalApplyToAllSnapshot()

    data class Transitions(
        val sourceJunctionIndex: Int,
        val previousTransitions: List<Transition>,
        val previousJunctionModes: Map<Int, Int>
    ) : UniversalApplyToAllSnapshot()
}

/**
 * Immutable UI state for the Universal Preview Apply to All button.
 * [timerGeneration] strictly increases on every user change or button toggle so
 * the 3-second auto-hide countdown reliably resets and stale timers are ignored.
 */
data class UniversalApplyToAllState(
    val isVisible: Boolean = false,
    val isApplied: Boolean = false,
    val activeRequest: ApplyToAllRequest? = null,
    val preApplySnapshot: UniversalApplyToAllSnapshot? = null,
    val timerGeneration: Long = 0L
)

/**
 * Pure, deterministic state machine and visibility policy for the Universal Apply to All system.
 */
object UniversalApplyToAllPolicy {

    /**
     * Auto-hide timeout in milliseconds (~3 seconds) after the last setting change or toggle.
     */
    const val AUTO_HIDE_DELAY_MS: Long = 3_000L

    /**
     * Triggered whenever the user changes a setting in any compatible tool (live or committed).
     * Shows the Preview Apply to All button, updates the active operation/request, clears
     * any previous applied toggle state, and restarts the 3-second auto-hide timer.
     */
    fun onSettingChanged(
        current: UniversalApplyToAllState,
        request: ApplyToAllRequest
    ): UniversalApplyToAllState = UniversalApplyToAllState(
        isVisible = true,
        isApplied = false,
        activeRequest = request,
        preApplySnapshot = null,
        timerGeneration = current.timerGeneration + 1L
    )

    /**
     * Triggered when the user taps the Preview Apply to All button to apply the active setting
     * across all compatible clips/junctions. Marks the button applied, saves the pre-apply
     * snapshot for toggle-off restoration, and restarts the 3-second timer.
     */
    fun onAppliedFromPreview(
        current: UniversalApplyToAllState,
        snapshot: UniversalApplyToAllSnapshot
    ): UniversalApplyToAllState = current.copy(
        isVisible = true,
        isApplied = true,
        preApplySnapshot = snapshot,
        timerGeneration = current.timerGeneration + 1L
    )

    /**
     * Triggered when an in-sheet Apply to All action commits directly so the Preview button
     * reflects the applied checkmark state and auto-hides after 3 seconds.
     */
    fun onAppliedExternally(
        current: UniversalApplyToAllState,
        request: ApplyToAllRequest,
        snapshot: UniversalApplyToAllSnapshot? = null
    ): UniversalApplyToAllState = UniversalApplyToAllState(
        isVisible = true,
        isApplied = true,
        activeRequest = request,
        preApplySnapshot = snapshot,
        timerGeneration = current.timerGeneration + 1L
    )

    /**
     * Triggered when the user taps the applied Preview Apply to All button again to restore
     * the other clips/junctions to their pre-apply state. Restarts the 3-second timer.
     */
    fun onRestoredFromPreview(
        current: UniversalApplyToAllState
    ): UniversalApplyToAllState = current.copy(
        isVisible = true,
        isApplied = false,
        preApplySnapshot = null,
        timerGeneration = current.timerGeneration + 1L
    )

    /**
     * Triggered when a 3-second auto-hide coroutine completes. Only hides if no newer
     * change/toggle has incremented [UniversalApplyToAllState.timerGeneration].
     */
    fun onAutoHideElapsed(
        current: UniversalApplyToAllState,
        expectedGeneration: Long
    ): UniversalApplyToAllState {
        if (current.timerGeneration != expectedGeneration) return current
        return current.copy(
            isVisible = false,
            isApplied = false,
            activeRequest = null,
            preApplySnapshot = null
        )
    }

    /**
     * Hides the button cleanly when a tool session is cancelled without committing.
     * If [operation] is provided, only hides when the active request matches that operation.
     */
    fun onCancelled(
        current: UniversalApplyToAllState,
        operation: ApplyToAllOperation? = null
    ): UniversalApplyToAllState {
        if (!current.isVisible) return current
        if (operation != null && current.activeRequest?.operation != operation) return current
        return current.copy(
            isVisible = false,
            isApplied = false,
            activeRequest = null,
            preApplySnapshot = null,
            timerGeneration = current.timerGeneration + 1L
        )
    }

    /**
     * Updates visibility when clip or junction selection changes.
     * Preserves Transition's post-commit 3-second window when the sheet deselects the junction,
     * while clearing stale buttons when the user switches to a different clip.
     */
    fun onSelectionChanged(
        current: UniversalApplyToAllState,
        selectedClipIndex: Int?,
        selectedJunctionIndex: Int?
    ): UniversalApplyToAllState {
        if (!current.isVisible) return current
        val req = current.activeRequest ?: return onCancelled(current)
        return when (req.operation) {
            ApplyToAllOperation.TRANSITION -> {
                val switchedToClip = selectedClipIndex != null
                val switchedToDifferentJunction =
                    selectedJunctionIndex != null &&
                        req.sourceJunctionIndex != null &&
                        selectedJunctionIndex != req.sourceJunctionIndex
                if (switchedToClip || switchedToDifferentJunction) {
                    onCancelled(current)
                } else {
                    current
                }
            }
            else -> {
                if (selectedClipIndex == null || selectedClipIndex != req.sourceClipIndex) {
                    onCancelled(current)
                } else {
                    current
                }
            }
        }
    }

    /**
     * Final visibility gate for rendering the existing [PreviewApplyToAllButton] inside Preview.
     */
    fun shouldShowPreviewButton(
        state: UniversalApplyToAllState,
        clipCount: Int,
        selectedClipIndex: Int?,
        isCropSheetVisible: Boolean,
        isChromaKeyVisible: Boolean
    ): Boolean {
        if (!state.isVisible || clipCount <= 0) return false
        if (isCropSheetVisible || isChromaKeyVisible) return false
        val req = state.activeRequest ?: return false
        return when (req.operation) {
            ApplyToAllOperation.TRANSITION -> clipCount >= 2
            else -> selectedClipIndex != null
        }
    }
}
