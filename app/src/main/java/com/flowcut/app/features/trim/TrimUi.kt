/**
 * Feature:     trim
 * File role:   ui
 * Responsible: Bottom sheet UI container, header actions, and lifecycle for trim
 * Depends on:  core/timeline, core/time, engine/preview, shared, features/trim/TrimTrackCanvas
 * Used by:     Index, ui
 * Never touches: Preview/Player directly, other features
 */
package com.flowcut.app.features.trim

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.core.model.map
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.FrameDriver
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.shared.BackgroundWorkGate
import com.flowcut.app.shared.SharedConstants
import com.flowcut.app.shared.TimeFormatters
import com.flowcut.app.ui.EditorBottomSheet
import com.flowcut.app.ui.EditorBottomSheetTokens
import com.flowcut.app.ui.EditorSheetBottomBar
import com.flowcut.app.ui.EditorSheetSize
import com.flowcut.app.ui.FlowCutTheme
import com.flowcut.app.ui.media.ThumbnailService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun TrimSheetUi(
    clipIndex: Int = -1,
    snapshotHolder: SnapshotHolder,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    getClipNaturalDurationUs: (Int) -> Long = { 0L },
    onCommitTrim: (clipIndex: Int, newInUs: Long, newOutUs: Long) -> Unit = { _, _, _ -> },
    onCommitGlobalTrim: (globalStartUs: Long, globalEndUs: Long) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val originalSnapshot = remember(clipIndex) { snapshotHolder.current }
    val isGlobal = clipIndex < 0

    val clip = if (!isGlobal) originalSnapshot.project.clips.getOrNull(clipIndex) else null
    if (!isGlobal && clip == null) {
        LaunchedEffect(clipIndex) {
            onDismiss()
        }
        return
    }

    val initialMap = remember(clipIndex, clip) { clip?.map() }
    val isStillClip = !isGlobal && (clip?.isStill == true)
    val isFreezeClip = !isGlobal && !isStillClip && (initialMap?.speedNum == 0)
    val isSingleFrameClip = isFreezeClip || isStillClip
    val speedNum = if (isGlobal || isSingleFrameClip) 1 else (initialMap?.speedNum ?: 1)
    val speedDen = if (isGlobal || isSingleFrameClip) 1 else (initialMap?.speedDen ?: 1)

    // Offload MediaMetadataRetriever I/O off the Main thread (BUG-24)
    var resolvedNaturalDurationUs by remember(clipIndex) { mutableLongStateOf(0L) }
    LaunchedEffect(clipIndex, isGlobal, isSingleFrameClip) {
        if (!isGlobal && !isSingleFrameClip) {
            val loadedUs = withContext(Dispatchers.IO) {
                runCatching { getClipNaturalDurationUs(clipIndex) }.getOrDefault(0L)
            }
            if (loadedUs > 0L) {
                resolvedNaturalDurationUs = loadedUs
            }
        }
    }

    val maxSourceUs = remember(clipIndex, clip, initialMap, isGlobal, isStillClip, originalSnapshot, resolvedNaturalDurationUs) {
        if (isGlobal) {
            maxOf(msToUs(originalSnapshot.main.totalMs), SharedConstants.MIN_TRIM_DURATION_US)
        } else {
            TrimLogic.resolveClipMaxSourceUs(
                initialMap = initialMap,
                reportedNaturalUs = resolvedNaturalDurationUs,
                clipDurationMs = clip?.durationMs ?: 200L,
                isStill = isStillClip
            )
        }
    }

    val minDurationUs = remember(isGlobal, isSingleFrameClip, speedNum, speedDen, maxSourceUs) {
        val rawMin = if (isGlobal || isSingleFrameClip) {
            SharedConstants.MIN_TRIM_DURATION_US
        } else {
            TrimLogic.minSourceDurationUsForSpeed(speedNum, speedDen)
        }
        rawMin.coerceAtMost(maxSourceUs)
    }

    val maxAllowedSpanUs = remember(clipIndex, isGlobal, isFreezeClip, isStillClip, speedNum, speedDen, maxSourceUs, originalSnapshot) {
        if (isGlobal) {
            maxSourceUs
        } else {
            val otherClipsMs = originalSnapshot.project.clips
                .filterIndexed { idx, _ -> idx != clipIndex }
                .sumOf { it.durationMs }
            val remainingProjectUs = msToUs((SharedConstants.MAX_PROJECT_DURATION_MS - otherClipsMs).coerceAtLeast(0L))
            val allowedByCapUs = when {
                isStillClip -> remainingProjectUs
                isFreezeClip -> minOf(TrimLogic.FREEZE_MAX_DURATION_US, remainingProjectUs)
                else -> TrimLogic.maxSourceSpanUsForSpeed(speedNum, speedDen, remainingProjectUs)
            }
            val currentSpanUs = if (isSingleFrameClip) {
                msToUs(clip?.durationMs ?: 200L)
            } else {
                (initialMap?.let { it.outUs - it.inUs } ?: maxSourceUs).coerceAtLeast(minDurationUs)
            }
            maxOf(allowedByCapUs, currentSpanUs).coerceIn(minDurationUs, maxSourceUs)
        }
    }

    val initialBounds = remember(clipIndex, isGlobal, isSingleFrameClip, initialMap, clip, maxSourceUs, minDurationUs, maxAllowedSpanUs) {
        when {
            isGlobal -> Pair(0L, maxSourceUs)
            isSingleFrameClip -> {
                val curSingleFrameUs = msToUs(clip?.durationMs ?: 200L)
                TrimLogic.clampTrimRange(
                    desiredInUs = 0L,
                    desiredOutUs = curSingleFrameUs,
                    maxSourceUs = maxSourceUs,
                    minDurationUs = minDurationUs,
                    maxSpanUs = maxAllowedSpanUs
                )
            }
            else -> TrimLogic.clampTrimRange(
                desiredInUs = initialMap?.inUs ?: 0L,
                desiredOutUs = initialMap?.outUs ?: maxSourceUs,
                maxSourceUs = maxSourceUs,
                minDurationUs = minDurationUs,
                maxSpanUs = maxAllowedSpanUs
            )
        }
    }

    var tempInUs by remember(clipIndex) { mutableLongStateOf(initialBounds.first) }
    var tempOutUs by remember(clipIndex) { mutableLongStateOf(initialBounds.second) }
    var didCommit by remember(clipIndex) { mutableStateOf(false) }
    var isPreviewPlaying by remember(clipIndex) { mutableStateOf(false) }
    val previewPlayheadTrackUsState = remember(clipIndex) { mutableLongStateOf(initialBounds.first) }
    val isScrubbingClipRef = remember(clipIndex) { BooleanArray(1) }
    var lastAppliedInUs by remember(clipIndex) { mutableLongStateOf(Long.MIN_VALUE) }
    var lastAppliedOutUs by remember(clipIndex) { mutableLongStateOf(Long.MIN_VALUE) }

    // Main-Clip-Layer-aligned canonical 10s filmstrip slots (adaptive 6..8 slots, duration-proportional,
    // short clips skipped under high clip count, zero duplicate decoding across shared ThumbnailService)
    val filmstripSlotCount = remember {
        TrimLogic.resolveFilmstripSlotCount(ThumbnailService.activeProfile.preEditFilmstripCount)
    }
    val filmstripSlots = remember(originalSnapshot, isGlobal, isSingleFrameClip, isStillClip, clip, initialMap, maxSourceUs, filmstripSlotCount) {
        val globalClips = if (isGlobal) {
            originalSnapshot.project.clips.mapIndexed { idx, c ->
                GlobalFilmstripClip(
                    path = c.path,
                    startUs = msToUs(originalSnapshot.main.startMs.getOrElse(idx) { 0L }),
                    endUs = msToUs(originalSnapshot.main.endMs.getOrElse(idx) { 0L }),
                    map = c.map(),
                    isStill = c.isStill
                )
            }
        } else emptyList()
        TrimLogic.buildFilmstripSlots(
            slotCount = filmstripSlotCount,
            maxSourceUs = maxSourceUs,
            isGlobal = isGlobal,
            isFreezeClip = isSingleFrameClip,
            singleClipPath = clip?.path.orEmpty(),
            singleClipFreezeUs = if (isStillClip) 0L else (initialMap?.inUs ?: 0L),
            globalClips = globalClips,
            singleClipInUs = initialMap?.inUs ?: 0L,
            singleClipOutUs = initialMap?.outUs ?: maxSourceUs,
            singleClipSpeedNum = initialMap?.speedNum ?: 100,
            singleClipSpeedDen = initialMap?.speedDen ?: 100,
            singleClipIsStill = isStillClip
        )
    }

    var thumbVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(filmstripSlots) {
        val service = ThumbnailService.activeInstance ?: return@LaunchedEffect
        if (filmstripSlots.isEmpty()) return@LaunchedEffect
        val eligible = TrimLogic.planUniqueThumbnailRequests(filmstripSlots)
        if (eligible.isEmpty()) return@LaunchedEffect
        val missingRequests = ArrayList<ThumbnailService.TileRequest>(eligible.size)
        for (slot in eligible) {
            val req = ThumbnailService.TileRequest.exact(slot.path, slot.sourceTimeUs)
            if (!service.hasExactInMemory(req.key)) {
                missingRequests.add(req)
            }
        }
        if (missingRequests.isNotEmpty()) {
            service.requestSupplementTiles(missingRequests) {
                thumbVersion++
            }
        }
    }

    val applyTrimToPreviewSnapshot: (Long, Long) -> Unit = { inUs, outUs ->
        if (!isGlobal && clip != null && (inUs != lastAppliedInUs || outUs != lastAppliedOutUs)) {
            val newProject = if (isSingleFrameClip) {
                val maxDurMs = if (isStillClip) {
                    usToMs(maxAllowedSpanUs).coerceAtLeast(200L)
                } else {
                    usToMs(TrimLogic.FREEZE_MAX_DURATION_US)
                }
                val singleFrameDurMs = usToMs((outUs - inUs).coerceAtLeast(SharedConstants.MIN_TRIM_DURATION_US))
                    .coerceIn(200L, maxDurMs)
                val updatedClips = originalSnapshot.project.clips.toMutableList()
                updatedClips[clipIndex] = clip.copy(durationMs = singleFrameDurMs)
                val updatedTransitions = originalSnapshot.project.transitions.toMutableList()
                for (j in maxOf(0, clipIndex - 1)..minOf(updatedTransitions.size - 1, clipIndex)) {
                    val maxAllowed = minOf(updatedClips[j].durationMs, updatedClips[j + 1].durationMs) / 2L
                    if (updatedTransitions[j].durationMs > maxAllowed) {
                        updatedTransitions[j] = updatedTransitions[j].copy(durationMs = maxAllowed)
                    }
                }
                originalSnapshot.project.copy(clips = updatedClips, transitions = updatedTransitions)
            } else {
                val cmd = TrimCommands.createTrimCommand(
                    clipIndex = clipIndex,
                    clip = clip,
                    newInUs = inUs,
                    newOutUs = outUs,
                    maxSourceUs = maxSourceUs
                )
                cmd.apply(originalSnapshot.project)
            }
            lastAppliedInUs = inUs
            lastAppliedOutUs = outUs
            snapshotHolder.current = TimelineSnapshot(System.nanoTime(), newProject)
        }
    }

    LaunchedEffect(clipIndex) {
        if (!isGlobal) {
            previewRenderer?.trimPreviewMode = PlayMode.PAUSED
            previewRenderer?.trimPreviewTimeUs = msToUs(snapshotHolder.current.main.startMs.getOrElse(clipIndex) { 0L })
            previewRenderer?.requestAccurateSeek()
        }
    }

    // In-sheet segment Play/Pause preview loop driven cleanly by vsync (single render per frame, zero recomposition)
    LaunchedEffect(isPreviewPlaying, clipIndex) {
        if (!isPreviewPlaying) return@LaunchedEffect
        if (!isGlobal) {
            applyTrimToPreviewSnapshot(tempInUs, tempOutUs)
        }
        val activeSnapshot = snapshotHolder.current
        val segmentTimelineStartUs = if (isGlobal) {
            tempInUs
        } else {
            msToUs(activeSnapshot.main.startMs.getOrElse(clipIndex) { 0L })
        }
        val segmentTimelineEndUs = if (isGlobal) {
            tempOutUs
        } else {
            msToUs(activeSnapshot.main.endMs.getOrElse(clipIndex) { 0L })
        }
        val segmentDurationUs = (segmentTimelineEndUs - segmentTimelineStartUs).coerceAtLeast(0L)
        if (segmentDurationUs <= 0L) {
            isPreviewPlaying = false
            previewPlayheadTrackUsState.longValue = -1L
            return@LaunchedEffect
        }

        val trackStartUs = tempInUs
        val trackEndUs = tempOutUs
        var elapsedUs = TrimLogic.resolveTrimPreviewResumeElapsedUs(
            pausedTrackUs = previewPlayheadTrackUsState.longValue,
            trackStartUs = trackStartUs,
            trackEndUs = trackEndUs,
            segmentDurationUs = segmentDurationUs
        )
        val initialStep = TrimLogic.stepTrimPreviewPlayback(
            prevElapsedUs = elapsedUs,
            frameDeltaNs = 0L,
            segmentStartUs = segmentTimelineStartUs,
            segmentEndUs = segmentTimelineEndUs,
            trackStartUs = trackStartUs,
            trackEndUs = trackEndUs
        )
        var reachedEndNaturally = false

        try {
            BackgroundWorkGate.setInteractiveActive(true)
            previewRenderer?.trimPreviewMode = PlayMode.PLAYING
            previewPlayheadTrackUsState.longValue = initialStep.trackUs
            previewRenderer?.trimPreviewTimeUs = initialStep.timelineUs
            previewRenderer?.requestRender()

            // Establish vsync baseline after initial render request so startup seek latency never causes a time jump
            var lastFrameNanos = withFrameNanos { it }

            while (isPreviewPlaying && !isScrubbingClipRef[0]) {
                val frameNanos = withFrameNanos { it }
                if (!isPreviewPlaying || isScrubbingClipRef[0]) {
                    break
                }
                val step = TrimLogic.stepTrimPreviewPlayback(
                    prevElapsedUs = elapsedUs,
                    frameDeltaNs = frameNanos - lastFrameNanos,
                    segmentStartUs = segmentTimelineStartUs,
                    segmentEndUs = segmentTimelineEndUs,
                    trackStartUs = trackStartUs,
                    trackEndUs = trackEndUs
                )
                lastFrameNanos = frameNanos
                elapsedUs = step.elapsedUs

                if (step.reachedEnd) {
                    reachedEndNaturally = true
                    previewPlayheadTrackUsState.longValue = step.trackUs
                    previewRenderer?.trimPreviewMode = PlayMode.PAUSED
                    previewRenderer?.trimPreviewTimeUs = step.timelineUs
                    previewRenderer?.requestAccurateSeek()
                    isPreviewPlaying = false
                    break
                }

                previewPlayheadTrackUsState.longValue = step.trackUs
                previewRenderer?.trimPreviewTimeUs = step.timelineUs
                previewRenderer?.requestRender()
            }
        } finally {
            if (!isScrubbingClipRef[0]) {
                BackgroundWorkGate.setInteractiveActive(false)
                if (previewRenderer?.trimPreviewMode == PlayMode.PLAYING) {
                    previewRenderer.trimPreviewMode = PlayMode.PAUSED
                }
                if (!reachedEndNaturally && (previewRenderer?.trimPreviewTimeUs ?: -1L) >= 0L) {
                    previewRenderer?.requestAccurateSeek()
                }
            }
        }
    }

    DisposableEffect(clipIndex) {
        onDispose {
            isScrubbingClipRef[0] = false
            isPreviewPlaying = false
            previewPlayheadTrackUsState.longValue = -1L
            BackgroundWorkGate.setInteractiveActive(false)
            if (!didCommit) {
                snapshotHolder.current = originalSnapshot
            }
            previewRenderer?.clearTrimPreview()
            previewRenderer?.requestAccurateSeek()
            frameDriver?.wake()
        }
    }

    val handleClose = {
        isScrubbingClipRef[0] = false
        isPreviewPlaying = false
        previewPlayheadTrackUsState.longValue = -1L
        BackgroundWorkGate.setInteractiveActive(false)
        didCommit = false
        previewRenderer?.clearTrimPreview()
        snapshotHolder.current = originalSnapshot
        previewRenderer?.requestAccurateSeek()
        frameDriver?.wake()
        onDismiss()
    }

    val handleDone = {
        isScrubbingClipRef[0] = false
        isPreviewPlaying = false
        previewPlayheadTrackUsState.longValue = -1L
        BackgroundWorkGate.setInteractiveActive(false)
        didCommit = true
        previewRenderer?.clearTrimPreview()
        if (isGlobal) {
            onCommitGlobalTrim(tempInUs, tempOutUs)
        } else {
            onCommitTrim(clipIndex, tempInUs, tempOutUs)
        }
        previewRenderer?.requestAccurateSeek()
        frameDriver?.wake()
        onDismiss()
    }

    BackHandler { handleClose() }

    val junctionTicksUs = remember(originalSnapshot, isGlobal) {
        if (isGlobal && originalSnapshot.main.n > 1) {
            (0 until originalSnapshot.main.n - 1).map { idx ->
                val transHalfMs = originalSnapshot.main.dMs.getOrElse(idx) { 0L } / 2L
                msToUs((originalSnapshot.main.endMs[idx] - transHalfMs).coerceAtLeast(0L))
            }
        } else emptyList()
    }

    val updateSnapshotAndPreview: (Long, Long, Boolean) -> Unit = { inUs, outUs, isLeft ->
        previewRenderer?.trimPreviewMode = PlayMode.SCRUBBING
        if (isGlobal) {
            previewRenderer?.trimPreviewTimeUs = if (isLeft) inUs else maxOf(0L, outUs - 1_000L)
            previewRenderer?.requestRender()
        } else if (clip != null) {
            applyTrimToPreviewSnapshot(inUs, outUs)
            val trimmedEdgeUs = if (isLeft) {
                msToUs(snapshotHolder.current.main.startMs.getOrElse(clipIndex) { 0L })
            } else {
                val endMs = snapshotHolder.current.main.endMs.getOrElse(clipIndex) { 0L }
                val startMs = snapshotHolder.current.main.startMs.getOrElse(clipIndex) { 0L }
                maxOf(msToUs(startMs), msToUs(endMs) - 1_000L)
            }
            previewRenderer?.trimPreviewTimeUs = trimmedEdgeUs
            previewRenderer?.requestRender()
        }
    }

    val selectedTimelineDurationUs = TrimLogic.timelineDurationUsForRange(
        inUs = tempInUs,
        outUs = tempOutUs,
        speedNum = speedNum,
        speedDen = speedDen
    )
    val maxTimelineDurationUs = TrimLogic.timelineDurationUsForRange(
        inUs = 0L,
        outUs = maxSourceUs,
        speedNum = speedNum,
        speedDen = speedDen
    )
    val displayInUs = TrimLogic.timelineDurationUsForRange(0L, tempInUs, speedNum, speedDen)
    val displayOutUs = TrimLogic.timelineDurationUsForRange(0L, tempOutUs, speedNum, speedDen)

    val resolveScrubTimelineUsForTrack: (Long) -> Long = { trackUs ->
        val segStartUs: Long
        val segEndUs: Long
        if (isGlobal) {
            segStartUs = tempInUs
            segEndUs = tempOutUs
        } else {
            val activeSnapshot = snapshotHolder.current
            segStartUs = msToUs(activeSnapshot.main.startMs.getOrElse(clipIndex) { 0L })
            segEndUs = msToUs(activeSnapshot.main.endMs.getOrElse(clipIndex) { 0L })
        }
        TrimLogic.resolveScrubTimelineUs(
            trackUs = trackUs,
            trackStartUs = tempInUs,
            trackEndUs = tempOutUs,
            segmentStartUs = segStartUs,
            segmentEndUs = segEndUs
        )
    }

    val trackMarginDp = 24.dp
    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = handleClose,
        wrapContentHeight = true,
        fitContent = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    top = 12.dp,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            TrimTrackCanvas(
                tempInUs = tempInUs,
                tempOutUs = tempOutUs,
                maxSourceUs = maxSourceUs,
                isGlobal = isGlobal,
                junctionTicksUs = junctionTicksUs,
                minDurationUs = minDurationUs,
                maxSpanUs = maxAllowedSpanUs,
                lockLeftHandle = isFreezeClip,
                onTrimChange = { newIn, newOut, isLeft ->
                    if (isPreviewPlaying) {
                        isPreviewPlaying = false
                    }
                    previewPlayheadTrackUsState.longValue = if (isLeft) newIn else newOut
                    tempInUs = newIn
                    tempOutUs = newOut
                    updateSnapshotAndPreview(newIn, newOut, isLeft)
                },
                onDragEnd = {
                    previewRenderer?.trimPreviewMode = PlayMode.PAUSED
                    previewRenderer?.requestAccurateSeek()
                },
                onScrubStart = { trackUs ->
                    isScrubbingClipRef[0] = true
                    if (isPreviewPlaying) {
                        isPreviewPlaying = false
                    }
                    BackgroundWorkGate.setInteractiveActive(true)
                    if (!isGlobal && (tempInUs != initialBounds.first || tempOutUs != initialBounds.second)) {
                        applyTrimToPreviewSnapshot(tempInUs, tempOutUs)
                    }
                    previewPlayheadTrackUsState.longValue = trackUs
                    previewRenderer?.trimPreviewMode = PlayMode.SCRUBBING
                    previewRenderer?.trimPreviewTimeUs = resolveScrubTimelineUsForTrack(trackUs)
                    previewRenderer?.requestRender()
                },
                onScrubChange = { trackUs ->
                    previewPlayheadTrackUsState.longValue = trackUs
                    previewRenderer?.trimPreviewMode = PlayMode.SCRUBBING
                    previewRenderer?.trimPreviewTimeUs = resolveScrubTimelineUsForTrack(trackUs)
                    previewRenderer?.requestRender()
                },
                onScrubEnd = { finalTrackUs ->
                    isScrubbingClipRef[0] = false
                    BackgroundWorkGate.setInteractiveActive(false)
                    previewPlayheadTrackUsState.longValue = finalTrackUs
                    previewRenderer?.trimPreviewMode = PlayMode.PAUSED
                    previewRenderer?.trimPreviewTimeUs = resolveScrubTimelineUsForTrack(finalTrackUs)
                    previewRenderer?.requestAccurateSeek()
                },
                filmstripSlots = filmstripSlots,
                thumbnailVersion = thumbVersion,
                resolveThumbnail = { path, timeUs ->
                    ThumbnailService.activeInstance?.peekExact(path, timeUs)
                },
                previewPlayheadUsProvider = { previewPlayheadTrackUsState.longValue.takeIf { it >= 0L } },
                trackMarginDp = trackMarginDp
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = EditorBottomSheetTokens.HorizontalPadding),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = colors.textSecondary, fontWeight = FontWeight.Medium)) {
                                append("In ")
                            }
                            withStyle(SpanStyle(color = colors.textPrimary, fontWeight = FontWeight.SemiBold)) {
                                append(TimeFormatters.formatDurationUs(displayInUs))
                            }
                        },
                        fontSize = 12.sp,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                if (!isScrubbingClipRef[0]) {
                                    isPreviewPlaying = !isPreviewPlaying
                                }
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(if (isPreviewPlaying) colors.accent else colors.surface2),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isPreviewPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPreviewPlaying) "Pause trimmed preview" else "Play trimmed preview",
                            tint = if (isPreviewPlaying) colors.onAccent else colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = colors.textSecondary, fontWeight = FontWeight.Medium)) {
                                append("Out ")
                            }
                            withStyle(SpanStyle(color = colors.textPrimary, fontWeight = FontWeight.SemiBold)) {
                                append(TimeFormatters.formatDurationUs(displayOutUs))
                            }
                        },
                        fontSize = 12.sp,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            EditorSheetBottomBar(
                title = when {
                    isGlobal -> "Trim Timeline"
                    isFreezeClip -> "Trim Freeze"
                    else -> "Trim Clip"
                },
                badgeText = "${TimeFormatters.formatDurationUs(selectedTimelineDurationUs)} / ${TimeFormatters.formatDurationUs(maxTimelineDurationUs)}",
                onLeadingClick = handleClose,
                onConfirm = handleDone,
                leadingContentDescription = "Discard trim and close",
                confirmContentDescription = "Commit trim",
                modifier = Modifier.padding(horizontal = EditorBottomSheetTokens.HorizontalPadding)
            )
        }
    }
}
