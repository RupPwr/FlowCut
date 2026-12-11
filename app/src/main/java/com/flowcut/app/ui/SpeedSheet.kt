package com.flowcut.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.features.speed.SpeedSheet as FeatureSpeedSheet
import com.flowcut.app.model.Project

/**
 * Backward compatibility alias for SpeedSheet delegating directly to features/speed/Index.kt.
 * Adheres to Section 2 (public API rule) of ARCHITECTURE_RULES.md.
 */
@Composable
fun SpeedSheet(
    clipIndex: Int,
    snapshotHolder: SnapshotHolder,
    onWakePreview: () -> Unit = {},
    getClipSpeed: (clipId: String) -> Float,
    getMaxSpeedForClip: (clipIndex: Int) -> Float,
    onSetLiveSpeed: (clipIndex: Int, speed: Float) -> Unit,
    onCommitSingleSpeed: (clipIndex: Int, speed: Float, initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    onCommitApplyAllSpeed: (speed: Float, initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    onRevertSpeed: (initialProject: Project, initialTimeMaps: Map<String, TimeMap>) -> Unit,
    initialProject: Project,
    initialTimeMaps: Map<String, TimeMap>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    getClipSpeedCurve: (clipId: String) -> SpeedCurve? = { null },
    onSetLiveSpeedCurve: (clipIndex: Int, curve: SpeedCurve?) -> Unit = { _, _ -> },
    onCommitSpeedCurve: (
        clipIndex: Int,
        curve: SpeedCurve?,
        initialProject: Project,
        initialTimeMaps: Map<String, TimeMap>,
        initialSpeedCurves: Map<String, SpeedCurve>
    ) -> Unit = { _, _, _, _, _ -> },
    initialSpeedCurves: Map<String, SpeedCurve> = emptyMap()
) {
    FeatureSpeedSheet(
        clipIndex = clipIndex,
        snapshotHolder = snapshotHolder,
        onWakePreview = onWakePreview,
        getClipSpeed = getClipSpeed,
        getMaxSpeedForClip = getMaxSpeedForClip,
        onSetLiveSpeed = onSetLiveSpeed,
        onCommitSingleSpeed = onCommitSingleSpeed,
        onCommitApplyAllSpeed = onCommitApplyAllSpeed,
        onRevertSpeed = onRevertSpeed,
        initialProject = initialProject,
        initialTimeMaps = initialTimeMaps,
        onDismiss = onDismiss,
        modifier = modifier,
        getClipSpeedCurve = getClipSpeedCurve,
        onSetLiveSpeedCurve = onSetLiveSpeedCurve,
        onCommitSpeedCurve = onCommitSpeedCurve,
        initialSpeedCurves = initialSpeedCurves
    )
}
