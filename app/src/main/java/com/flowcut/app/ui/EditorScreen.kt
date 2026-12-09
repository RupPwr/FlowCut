package com.flowcut.app.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.export.Aspect
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.LastPage
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FirstPage
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.flowcut.app.editor.EditorUiState
import com.flowcut.app.editor.EditorViewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.StrokeCap
import kotlin.math.roundToInt
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flowcut.app.ALL_FEATURES
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.withFrameNanos
import com.flowcut.app.audio.AudioEngine
import com.flowcut.app.audio.AudioFeature
import com.flowcut.app.audio.ClipAudioContributor
import com.flowcut.app.core.feature.DefaultFeatureRegistry
import com.flowcut.app.core.model.map
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlaybackController
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.editor.OverlayEndAlignment
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.FrameDriver
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.USE_NEW_CORE
import com.flowcut.app.model.AUTO_PLAY_MARGIN_MS
import com.flowcut.app.model.ProgramTimeline
import com.flowcut.app.model.Project
import com.flowcut.app.model.Transition
import com.flowcut.app.editor.LoadingSources
import com.flowcut.app.editor.LoadingStateManager
import com.flowcut.app.ui.loader.FlowCutLoadingIndicator
import com.flowcut.app.model.TransitionType
import com.flowcut.app.shared.ExportState
import com.flowcut.app.ui.timeline.TimelineCanvas
import com.flowcut.app.ui.timeline.TimelineFocusState
import com.flowcut.app.ui.timeline.TimelineSelection
import com.flowcut.app.ui.timeline.TimelineZoomState

private fun hitTestPreviewOverlays(
    tapPos: Offset,
    outerW: Float,
    outerH: Float,
    overlayItems: List<com.flowcut.app.engine.OverlayItem>,
    playheadUs: Long,
    preferredTopOverlayId: String? = null,
    canvasAspect: Float = 9f / 16f,
    density: Float = 3f,
    bakedAspectProvider: ((com.flowcut.app.engine.OverlayItem) -> Float?)? = null
): com.flowcut.app.engine.OverlayItem? {
    val viewport = PreviewOverlayBoxMath.computePreviewViewport(outerW, outerH, canvasAspect)
    val evaluator = com.flowcut.app.engine.AnimatedTransformEvaluator()

    // Active visual overlays at current playhead sorted front-to-back
    val activeItems = overlayItems.filter {
        (it.type == com.flowcut.app.engine.LayerType.IMAGE ||
         it.type == com.flowcut.app.engine.LayerType.VIDEO ||
         it.type == com.flowcut.app.engine.LayerType.TEXT ||
         it.type == com.flowcut.app.engine.LayerType.STICKER ||
         it.type == com.flowcut.app.engine.LayerType.MOSAIC) &&
        playheadUs in it.startUs..it.endUs
    }.sortedWith(
        compareBy<com.flowcut.app.engine.OverlayItem> { if (it.id == preferredTopOverlayId) 1 else 0 }
            .thenBy { it.zIndex }
            .thenBy { it.laneIndex }
    ).reversed()

    val textPadPx = 4f * density
    val minBoxWPx = 64f * density
    val minBoxHPx = 44f * density
    val minHandleSepPx = 56f * density
    val tapTolerancePx = 8f * density

    for (item in activeItems) {
        val effTransform = evaluator.evaluate(item, playheadUs)
        val aTex = PreviewOverlayBoxMath.resolveOverlayTextureAspect(item, bakedAspectProvider)
        val metrics = PreviewOverlayBoxMath.computeQuadMetrics(
            itemType = item.type,
            transform = effTransform,
            textureAspect = aTex,
            canvasAspect = canvasAspect,
            viewport = viewport,
            textPadPx = textPadPx,
            minBoxWPx = minBoxWPx,
            minBoxHPx = minBoxHPx,
            minHandleSeparationPx = minHandleSepPx
        )
        if (PreviewOverlayBoxMath.isPointInsideBox(tapPos, metrics, effTransform.rotationDeg, tapTolerancePx)) {
            return item
        }
    }
    return null
}

@Composable
fun EditorScreen(
    timeline: ProgramTimeline,
    currentMs: Long,
    isPlaying: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    selectedClipIndex: Int?,
    selectedJunctionIndex: Int?,
    glSurfaceView: View?,
    exportSheetVisible: Boolean,
    durationSheetVisible: Boolean,
    exportState: ExportState,
    onBackClick: () -> Unit,
    onExportButtonClick: () -> Unit,
    onAddClipsClick: () -> Unit,
    onUndoClick: () -> Unit,
    onRedoClick: () -> Unit,
    onPlayPauseClick: () -> Unit,
    onSeekScrub: (Long) -> Unit,
    onSelectClip: (Int) -> Unit,
    onDeleteClip: (Int) -> Unit,
    onSelectJunction: (Int) -> Unit,
    onDeselectAll: () -> Unit,
    onApplyTransition: (TransitionType) -> Unit,
    onUpdateTransitionDuration: (Long) -> Unit,
    onCommitTransitionDuration: (Long) -> Unit,
    onRemoveTransition: () -> Unit,
    onCloseDurationSheet: () -> Unit,
    onStartExport: () -> Unit,
    onCancelExport: () -> Unit,
    onShareExport: () -> Unit,
    onCloseExportSheet: () -> Unit,
    modifier: Modifier = Modifier,
    onPlaybackStateChange: (Boolean) -> Unit = {},
    onPlayheadUpdate: (Long) -> Unit = {},
    onCommitTrim: (clipIndex: Int, newInUs: Long, newOutUs: Long, newDurationMs: Long) -> Unit = { _, _, _, _ -> },
    onSplitClick: (() -> Unit)? = null,
    onRotateClip: (() -> Unit)? = null,
    onFlipClip: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val colors = FlowCutTheme.colors
    val hapticFeedback = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()

    remember(context) {
        com.flowcut.app.engine.nativeengine.NativeEngineConfig.initialize(context)
        true
    }
    val useNativePreviewEngine by com.flowcut.app.engine.nativeengine.NativeEngineConfig
        .nativeEngineEnabledFlow
        .collectAsState()
    val showNativePerfHud by com.flowcut.app.engine.nativeengine.NativeEngineConfig
        .nativePerfHudEnabledFlow
        .collectAsState()
    val allocateLegacyEngine = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
        .shouldAllocateLegacyEngine(useNativePreviewEngine)
    val allocateNativeEngine = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
        .shouldAllocateNativeEngine(useNativePreviewEngine)
    val useNativePreviewEngineState = rememberUpdatedState(useNativePreviewEngine)
    var nativeFirstFrameLatched by remember(useNativePreviewEngine) { mutableStateOf(false) }
    val nativePreviewController = remember(allocateNativeEngine, context) {
        if (allocateNativeEngine) {
            com.flowcut.app.engine.nativeengine.NativePreviewController(
                context = context,
                onFirstFrameLatched = { nativeFirstFrameLatched = true }
            )
        } else {
            null
        }
    }
    val nativePreviewControllerState = rememberUpdatedState(nativePreviewController)
    DisposableEffect(nativePreviewController) {
        onDispose { nativePreviewController?.release() }
    }
    LaunchedEffect(useNativePreviewEngine) {
        android.util.Log.d(
            "FlowCutNativeDiag",
            "Engine mode active: ${if (useNativePreviewEngine) "NATIVE (zero legacy engine allocation)" else "LEGACY (zero native session allocation)"}"
        )
    }

    val hasClips = timeline.n > 0
    val selectedTransitionName = selectedJunctionIndex?.let { j ->
        val t = timeline.project.transitions.getOrNull(j)?.type
        if (t != null && t != TransitionType.NONE) t.displayName else null
    }

    val resolvedViewModel = runCatching { androidx.lifecycle.viewmodel.compose.viewModel<com.flowcut.app.editor.EditorViewModel>() }.getOrNull()
    val vmUiState = resolvedViewModel?.uiState?.collectAsState()?.value
    val projectRevision = vmUiState?.projectRevision ?: 0L

    // New Core Foundation wiring (Section 8, 10, 15)
    val coreProject = remember(timeline.project, projectRevision) {
        com.flowcut.app.editor.toCoreProject(
            project = timeline.project,
            clipTimeMaps = resolvedViewModel?.clipTimeMaps ?: emptyMap()
        )
    }

    val snapshotHolder = remember { SnapshotHolder(TimelineSnapshot(1L, coreProject)) }
    val audioContributor = remember(allocateLegacyEngine, snapshotHolder) {
        if (allocateLegacyEngine) ClipAudioContributor(snapshotHolder) else null
    }
    val featureRegistry = remember(allocateLegacyEngine, audioContributor) {
        if (!allocateLegacyEngine || audioContributor == null) {
            null
        } else {
            DefaultFeatureRegistry().apply {
                ALL_FEATURES.forEach { feature ->
                    if (feature is AudioFeature) {
                        feature.contributor = audioContributor
                    }
                    feature.register(this)
                }
            }
        }
    }
    val audioEngine = remember(allocateLegacyEngine, featureRegistry, audioContributor) {
        if (!allocateLegacyEngine || featureRegistry == null || audioContributor == null) {
            null
        } else {
            AudioEngine(featureRegistry, context.applicationContext).apply {
                onPlaybackStarted = { fromUs -> audioContributor.onPlaybackStarting(fromUs) }
                onPlaybackStopped = { audioContributor.onPlaybackStopped() }
            }
        }
    }

    val playbackController = remember(audioEngine, snapshotHolder) {
        val controller = if (audioEngine != null) {
            PlaybackController(clock = audioEngine.clock, holder = snapshotHolder)
        } else {
            PlaybackController(holder = snapshotHolder)
        }
        controller.apply {
            val initialUs = msToUs(currentMs).coerceIn(0L, msToUs(snapshotHolder.current.totalMs).coerceAtLeast(0L))
            if (initialUs > 0L) {
                seekTo(initialUs)
            }
            seekEventListener = object : PlaybackController.SeekEventListener {
                override fun onSeekEvent(source: String, targetUs: Long, playheadUs: Long, coalesced: Boolean) {
                    if (useNativePreviewEngineState.value) {
                        nativePreviewControllerState.value?.seekToMs(usToMs(targetUs))
                    }
                    com.flowcut.app.engine.perf.PreviewEventLog.log(
                        eventType = com.flowcut.app.engine.perf.PreviewEventType.SEEK_ENTER,
                        arg0 = targetUs,
                        arg1 = playheadUs,
                        reason = if (coalesced) "${source}_coalesced" else source
                    )
                }
            }
        }
    }
    val zoomState = remember { TimelineZoomState() }
    val frameTick = remember { mutableLongStateOf(0L) }
    val displayedMs = remember { mutableLongStateOf(currentMs) }
    val nativeScrubTickerPulse = remember { mutableLongStateOf(0L) }

    val isTimelineScrollingState = remember { mutableStateOf(false) }
    var isTimelineScrolling by isTimelineScrollingState
    var timelineBoundsInRoot by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }

    val isPlayingState = rememberUpdatedState(isPlaying)
    val onPlaybackStateChangeState = rememberUpdatedState(onPlaybackStateChange)
    val onPlayheadUpdateState = rememberUpdatedState(onPlayheadUpdate)

    val stateDirtyCounter = remember { java.util.concurrent.atomic.AtomicLong(1L) }
    val previewLoadingCoordinator = remember { com.flowcut.app.engine.PreviewLoadingCoordinator() }
    val localLoadingManager = remember(coroutineScope, resolvedViewModel) {
        resolvedViewModel?.loadingManager ?: LoadingStateManager(coroutineScope)
    }
    val postScrubPrepCallbacks = remember {
        object {
            var prepareSettled: ((Long, Boolean) -> Unit)? = null
            var invalidateSettled: (() -> Unit)? = null
            var markSettled: ((Long) -> Unit)? = null
            var cancel: (() -> Unit)? = null
        }
    }

    val previewRenderer = remember(allocateLegacyEngine, playbackController, featureRegistry) {
        if (!allocateLegacyEngine || featureRegistry == null) {
            null
        } else {
            PreviewRenderer(
                holder = snapshotHolder,
                playhead = playbackController.playhead,
                context = context,
                featureRegistry = featureRegistry
            ).apply {
                onRenderRequested = {
                    if (!useNativePreviewEngineState.value) {
                        stateDirtyCounter.incrementAndGet()
                        this.glSurfaceView?.requestRender()
                    }
                }
            }
        }
    }

    val frameDriver = remember(allocateLegacyEngine, playbackController, previewRenderer) {
        if (!allocateLegacyEngine || previewRenderer == null) {
            null
        } else {
            var lastReportedSec = -1L
            var lastReportedMode = PlayMode.PAUSED
            var lastInteractiveActive = false
            var lastRequestedTimeUs = -1L
            var lastRequestedTrimPreviewUs = -1L
            var lastRequestedMode = PlayMode.PAUSED
            var lastRenderDirtyVersion = -1L
            var lastGlRenderRequestNs = 0L

            FrameDriver(
                controller = playbackController,
                frameTick = frameTick,
                onRequestRender = {
                    val tUs = playbackController.playhead.timeUs
                    val tMs = usToMs(tUs)
                    val curSec = tMs / 1000L
                    val mode = playbackController.playhead.mode

                    val trimInteractiveActive = previewRenderer.trimPreviewTimeUs >= 0L &&
                            previewRenderer.trimPreviewMode != PlayMode.PAUSED
                    val interactiveActive = (mode == PlayMode.SCRUBBING || mode == PlayMode.FLINGING || mode == PlayMode.PLAYING || trimInteractiveActive)
                    if (interactiveActive != lastInteractiveActive) {
                        lastInteractiveActive = interactiveActive
                        com.flowcut.app.shared.BackgroundWorkGate.setInteractiveActive(interactiveActive)
                    }

                if (mode != PlayMode.FLINGING && mode != PlayMode.SCRUBBING) {
                    if (isTimelineScrollingState.value) {
                        isTimelineScrollingState.value = false
                    }
                }

                // 1. Local fast state: updates on every frame (read strictly in draw phase / 1Hz leaf - Rule R3)
                displayedMs.longValue = tMs

                // 2. ViewModel state: NEVER trigger root UI state recomposition while actively scrolling,
                // flinging, or playing! Sync to ViewModel only when settling to PAUSED (or paused discrete jumps).
                if (mode != lastReportedMode) {
                    val wasPlaying = lastReportedMode == PlayMode.PLAYING
                    val decision = previewLoadingCoordinator.onModeChanged(
                        mode = mode,
                        targetTimeUs = tUs,
                        isTimelineScrolling = isTimelineScrollingState.value
                    )
                    if (!decision.showSeekLoader) {
                        localLoadingManager.setLoading(LoadingSources.SEEKING, false)
                    }
                    if (wasPlaying && mode == PlayMode.PAUSED) {
                        previewRenderer.onPausedFromPlayback()
                        postScrubPrepCallbacks.markSettled?.invoke(tUs)
                    } else if (mode != PlayMode.PAUSED) {
                        postScrubPrepCallbacks.cancel?.invoke()
                        postScrubPrepCallbacks.invalidateSettled?.invoke()
                        if (previewRenderer.isWaitingForFrame) {
                            previewRenderer.isWaitingForFrame = false
                        }
                    }
                }

                val stoppedMoving = (lastReportedMode == PlayMode.SCRUBBING || lastReportedMode == PlayMode.FLINGING) && mode == PlayMode.PAUSED
                if (stoppedMoving) {
                    postScrubPrepCallbacks.prepareSettled?.invoke(tUs, true)
                }
                val stoppedActive = (lastReportedMode != PlayMode.PAUSED) && mode == PlayMode.PAUSED
                if (stoppedActive || (mode == PlayMode.PAUSED && curSec != lastReportedSec)) {
                    lastReportedSec = curSec
                    onPlayheadUpdateState.value.invoke(tMs)
                }
                lastReportedMode = mode

                if (isPlayingState.value && mode != PlayMode.PLAYING) {
                    onPlaybackStateChangeState.value.invoke(false)
                }

                // 3. Skip redundant renders when paused, but never drop renders while waiting for a frame
                val currentDirtyVersion = stateDirtyCounter.get()
                val isDirty = currentDirtyVersion != lastRenderDirtyVersion
                val currentTrimPreviewUs = previewRenderer.trimPreviewTimeUs
                val trimPreviewChanged = currentTrimPreviewUs != lastRequestedTrimPreviewUs
                val isPausedJump = com.flowcut.app.engine.PreviewLoadingCoordinator.shouldTreatAsPausedJump(
                    previousMode = lastRequestedMode,
                    currentMode = mode,
                    previousTimeUs = lastRequestedTimeUs,
                    currentTimeUs = tUs
                )
                if (isPausedJump) {
                    previewLoadingCoordinator.onExplicitSeekRequested(tUs)
                    postScrubPrepCallbacks.prepareSettled?.invoke(tUs, true)
                }
                val isTrimPlaybackActive = currentTrimPreviewUs >= 0L &&
                        previewRenderer.trimPreviewMode == PlayMode.PLAYING
                val shouldRender = (mode != PlayMode.PAUSED) ||
                        (tUs != lastRequestedTimeUs) ||
                        trimPreviewChanged ||
                        (mode != lastRequestedMode) ||
                        previewRenderer.isWaitingForFrame ||
                        isDirty

                if (shouldRender && !isTrimPlaybackActive) {
                    val isUrgentRender = stoppedMoving ||
                        stoppedActive ||
                        isPausedJump ||
                        mode == PlayMode.PAUSED ||
                        mode != lastRequestedMode ||
                        trimPreviewChanged ||
                        isDirty ||
                        previewRenderer.isWaitingForFrame
                    val minIntervalNs = if (isUrgentRender) {
                        0L
                    } else if (mode == PlayMode.PLAYING) {
                        com.flowcut.app.engine.perf.PreviewAdaptivePolicy.resolvePlaybackRenderIntervalNs(
                            displayRefreshHz = com.flowcut.app.engine.OverlayTextureCache.defaultDeviceProfile.displayRefreshHz
                        )
                    } else {
                        com.flowcut.app.ui.timeline.TimelineAdaptivePolicy.minPreviewRenderIntervalNsDuringMotion(
                            tier = com.flowcut.app.ui.media.ThumbnailService.activeProfile.tier,
                            governorLevel = com.flowcut.app.engine.perf.QualityGovernor.latestLevel,
                            playMode = mode
                        )
                    }
                    val nowRenderNs = if (minIntervalNs > 0L) System.nanoTime() else 0L
                    val skipQueuedPlayRender = !isUrgentRender && mode == PlayMode.PLAYING && previewRenderer.isGlDrawInFlight
                    if (!skipQueuedPlayRender && (minIntervalNs == 0L || (nowRenderNs - lastGlRenderRequestNs) >= minIntervalNs)) {
                        lastGlRenderRequestNs = if (nowRenderNs != 0L) nowRenderNs else System.nanoTime()
                        lastRequestedTimeUs = tUs
                        lastRequestedTrimPreviewUs = currentTrimPreviewUs
                        lastRequestedMode = mode
                        lastRenderDirtyVersion = currentDirtyVersion
                        if (com.flowcut.app.BuildConfig.PERF_TELEMETRY && mode == PlayMode.PLAYING) {
                            com.flowcut.app.engine.PacePerfTracker.onRequestRender(
                                com.flowcut.app.engine.RenderRequestCaller.FRAME_DRIVER_TICK,
                                mode
                            )
                        }
                        if (previewRenderer.glSurfaceView != null) {
                            previewRenderer.glSurfaceView.requestRender()
                        } else {
                            previewRenderer.requestRender()
                        }
                    }
                    }
                }
            )
        }
    }
    frameDriver?.keepAlive = { !useNativePreviewEngineState.value && (previewRenderer?.owesFrame == true) }

    // Lightweight Compose scrub/fling ticker active ONLY in Native C++ mode (zero FrameDriver allocation)
    val wakeNativeScrubTicker: () -> Unit = remember {
        { nativeScrubTickerPulse.longValue = nativeScrubTickerPulse.longValue + 1L }
    }
    LaunchedEffect(useNativePreviewEngine, nativePreviewController, playbackController, nativeScrubTickerPulse.longValue) {
        if (!useNativePreviewEngine) return@LaunchedEffect
        val controller = nativePreviewController ?: return@LaunchedEffect
        var wasScrubbing = false
        while (kotlinx.coroutines.currentCoroutineContext().isActive && playbackController.needsFrames()) {
            androidx.compose.runtime.withFrameNanos { nowNs ->
                playbackController.tick(nowNs)
                frameTick.longValue = frameTick.longValue + 1L
            }
            val mode = playbackController.playhead.mode
            val tMs = usToMs(playbackController.playhead.timeUs)
            if (mode != PlayMode.FLINGING && mode != PlayMode.SCRUBBING && isTimelineScrollingState.value) {
                isTimelineScrollingState.value = false
            }
            if (!isPlayingState.value) {
                displayedMs.longValue = tMs
                val isScrubNow = (mode == PlayMode.SCRUBBING || mode == PlayMode.FLINGING)
                if (isScrubNow && !wasScrubbing) {
                    controller.setScrubbing(true)
                    wasScrubbing = true
                } else if (!isScrubNow && wasScrubbing) {
                    controller.setScrubbing(false)
                    wasScrubbing = false
                    onPlayheadUpdateState.value.invoke(tMs)
                }
                controller.seekToMs(tMs)
            }
        }
        if (wasScrubbing) {
            controller.setScrubbing(false)
            val settledMs = usToMs(playbackController.playhead.timeUs)
            displayedMs.longValue = settledMs
            controller.seekToMs(settledMs)
            onPlayheadUpdateState.value.invoke(settledMs)
        }
    }

    val postScrubPrepState = remember {
        object {
            var job: kotlinx.coroutines.Job? = null
            val gen = java.util.concurrent.atomic.AtomicLong(0L)
            var lastPreparedUs: Long = -1L
            var lastPreparedSnapshotVersion: Long = -1L
            var lastPreparedLayerPlan: com.flowcut.app.engine.CompiledLayerPlan? = null
        }
    }
    val invalidateSettledPrepCache: () -> Unit = remember {
        {
            postScrubPrepState.lastPreparedUs = -1L
            postScrubPrepState.lastPreparedSnapshotVersion = -1L
            postScrubPrepState.lastPreparedLayerPlan = null
        }
    }
    val markSettledPrepCache: (Long) -> Unit = remember {
        { settledUs ->
            postScrubPrepState.lastPreparedUs = settledUs.coerceAtLeast(0L)
            postScrubPrepState.lastPreparedSnapshotVersion = snapshotHolder.current.version
            postScrubPrepState.lastPreparedLayerPlan = com.flowcut.app.engine.PreviewRenderer.currentLayerPlan
        }
    }
    val isSettledPrepCacheValidFor: (Long) -> Boolean = remember {
        { targetUs ->
            com.flowcut.app.engine.PlaybackReadinessPolicy.isSettledPositionReusable(
                targetUs = targetUs,
                lastPreparedUs = postScrubPrepState.lastPreparedUs,
                currentSnapshotVersion = snapshotHolder.current.version,
                lastPreparedSnapshotVersion = postScrubPrepState.lastPreparedSnapshotVersion,
                sameLayerPlan = (com.flowcut.app.engine.PreviewRenderer.currentLayerPlan === postScrubPrepState.lastPreparedLayerPlan)
            )
        }
    }
    val cancelPostScrubPrep: () -> Unit = remember(localLoadingManager) {
        {
            postScrubPrepState.gen.incrementAndGet()
            postScrubPrepState.job?.cancel()
            postScrubPrepState.job = null
            localLoadingManager.stopLoading(LoadingSources.POST_SCRUB_PREP)
            localLoadingManager.stopLoading(LoadingSources.PLAYBACK_PREP)
        }
    }
    val schedulePostScrubPrepMonitor: (Long) -> Unit = { targetUs ->
        cancelPostScrubPrep()
        val renderer = previewRenderer
        val contributor = audioContributor
        val safeTargetUs = targetUs.coerceAtLeast(0L)
        val snapshot = snapshotHolder.current
        val hasMainClips = snapshot.project.clips.isNotEmpty()
        val glAttached = renderer?.glSurfaceView != null
        if (renderer != null && contributor != null && glAttached && !isTimelineScrollingState.value && playbackController.playhead.mode == PlayMode.PAUSED) {
            val layerPlan = com.flowcut.app.engine.PreviewRenderer.currentLayerPlan
            val activePipCount = renderer.overlayTextureCache.countActivePipsAt(safeTargetUs, layerPlan)
            val activeAudioOverlayCount = contributor.countActiveAudibleOverlaysAt(safeTargetUs)
            val isHeavyMultiLayer = (activePipCount > 0 || activeAudioOverlayCount > 0)
            val budget = com.flowcut.app.engine.PlaybackReadinessPolicy.resolveBudget(
                tier = com.flowcut.app.engine.OverlayTextureCache.defaultTier,
                activePipCount = activePipCount,
                governorLevel = com.flowcut.app.engine.OverlayTextureCache.defaultGovernorLevel
            )
            val mainReady = !hasMainClips || (renderer.isFirstFrameLatched && !renderer.owesFrame)
            val pipsReady = activePipCount == 0 ||
                renderer.overlayTextureCache.areActivePipsReadyForPlayback(safeTargetUs, layerPlan)
            val audioReady = contributor.isAudioReadyForPlayback(safeTargetUs, budget.minAudioBufferedMs)
            if (com.flowcut.app.engine.PlaybackReadinessPolicy.shouldMonitorPostScrubProcessing(
                    hasMainClips = hasMainClips,
                    isHeavyMultiLayer = isHeavyMultiLayer,
                    isMainVideoReady = mainReady,
                    areActivePipsReady = pipsReady,
                    isAudioReady = audioReady
                )
            ) {
                val myGen = postScrubPrepState.gen.incrementAndGet()
                localLoadingManager.startLoading(
                    source = LoadingSources.POST_SCRUB_PREP,
                    message = "Processing...",
                    immediate = false
                )
                postScrubPrepState.job = coroutineScope.launch {
                    val startMs = android.os.SystemClock.elapsedRealtime()
                    try {
                        while (isActive &&
                            postScrubPrepState.gen.get() == myGen &&
                            !isTimelineScrollingState.value &&
                            playbackController.playhead.mode == PlayMode.PAUSED &&
                            kotlin.math.abs(playbackController.playhead.timeUs - safeTargetUs) <= 20_000L
                        ) {
                            val elapsedMs = android.os.SystemClock.elapsedRealtime() - startMs
                            val curSnapshot = snapshotHolder.current
                            val curPlan = com.flowcut.app.engine.PreviewRenderer.currentLayerPlan
                            val curHasClips = curSnapshot.project.clips.isNotEmpty()
                            val curMainReady = !curHasClips ||
                                (renderer.isFirstFrameLatched && !renderer.owesFrame)
                            val curPipsReady = activePipCount == 0 ||
                                renderer.overlayTextureCache.areActivePipsReadyForPlayback(safeTargetUs, curPlan)
                            val curAudioReady = contributor.isAudioReadyForPlayback(safeTargetUs, budget.minAudioBufferedMs)

                            val keepWaiting = com.flowcut.app.engine.PlaybackReadinessPolicy.shouldKeepWaiting(
                                hasMainClips = curHasClips,
                                isMainVideoReady = curMainReady,
                                areActivePipsReady = curPipsReady,
                                isAudioReady = curAudioReady,
                                elapsedMs = elapsedMs,
                                maxWaitMs = budget.maxWaitMs
                            )
                            if (!keepWaiting) break

                            if (!curMainReady || !curPipsReady) {
                                renderer.requestRender()
                            }
                            delay(budget.pollIntervalMs)
                        }
                    } finally {
                        if (postScrubPrepState.gen.get() == myGen) {
                            postScrubPrepState.job = null
                            localLoadingManager.stopLoading(LoadingSources.POST_SCRUB_PREP)
                        }
                    }
                }
            }
        }
    }
    val prepareSettledPositionIfNeeded: (Long, Boolean) -> Unit = { settledUs, forceMainSeek ->
        val renderer = previewRenderer
        val contributor = audioContributor
        val safeUs = settledUs.coerceAtLeast(0L)
        if (renderer != null && contributor != null && !isSettledPrepCacheValidFor(safeUs)) {
            markSettledPrepCache(safeUs)
            val snapshot = snapshotHolder.current
            val hasMainClips = snapshot.project.clips.isNotEmpty()
            val layerPlan = com.flowcut.app.engine.PreviewRenderer.currentLayerPlan
            val activePipCount = renderer.overlayTextureCache.countActivePipsAt(safeUs, layerPlan)
            val budget = com.flowcut.app.engine.PlaybackReadinessPolicy.resolveBudget(
                tier = com.flowcut.app.engine.OverlayTextureCache.defaultTier,
                activePipCount = activePipCount,
                governorLevel = com.flowcut.app.engine.OverlayTextureCache.defaultGovernorLevel
            )
            val mainReady = !hasMainClips || (renderer.isFirstFrameLatched && !renderer.owesFrame)
            if (forceMainSeek || !mainReady) {
                renderer.requestAccurateSeek()
            }
            if (activePipCount > 0 &&
                !renderer.overlayTextureCache.areActivePipsReadyForPlayback(safeUs, layerPlan)
            ) {
                renderer.overlayTextureCache.prepareActivePipsForPlayback(safeUs, layerPlan)
            }
            if (!contributor.isAudioReadyForPlayback(safeUs, budget.minAudioBufferedMs)) {
                contributor.prewarmForScrubEnd(safeUs)
            }
            schedulePostScrubPrepMonitor(safeUs)
        }
    }
    postScrubPrepCallbacks.prepareSettled = prepareSettledPositionIfNeeded
    postScrubPrepCallbacks.invalidateSettled = invalidateSettledPrepCache
    postScrubPrepCallbacks.markSettled = markSettledPrepCache
    postScrubPrepCallbacks.cancel = cancelPostScrubPrep
    DisposableEffect(cancelPostScrubPrep) {
        onDispose { cancelPostScrubPrep() }
    }

    val startPlaybackLockstep: (Long) -> Unit = { startUs ->
        invalidateSettledPrepCache()
        previewRenderer?.onPlaybackStarted(startUs)
        playbackController.play()
        previewLoadingCoordinator.onModeChanged(
            mode = PlayMode.PLAYING,
            targetTimeUs = startUs,
            isTimelineScrolling = false
        )
        previewRenderer?.isWaitingForFrame = false
        localLoadingManager.setLoading(LoadingSources.SEEKING, false)
        localLoadingManager.stopLoading(LoadingSources.PLAYBACK_PREP)
        previewRenderer?.requestRender()
        frameDriver?.wake()
        onPlaybackStateChange(true)
    }

    val handlePlayPauseRequest: () -> Unit = {
        if (useNativePreviewEngineState.value) {
            cancelPostScrubPrep()
            val controller = nativePreviewControllerState.value
            if (isPlayingState.value) {
                controller?.setPlaying(false)
                val pausedMs = controller?.currentMasterClockMs() ?: displayedMs.longValue
                displayedMs.longValue = pausedMs
                playbackController.syncExternalClockUs(msToUs(pausedMs))
                onPlayheadUpdateState.value.invoke(pausedMs)
                onPlaybackStateChange(false)
            } else {
                val totalMs = snapshotHolder.current.totalMs
                var startMs = usToMs(playbackController.playhead.timeUs)
                if (totalMs > 0L && startMs >= totalMs) {
                    startMs = 0L
                    playbackController.syncExternalClockUs(0L)
                    displayedMs.longValue = 0L
                    onPlayheadUpdateState.value.invoke(0L)
                }
                controller?.seekToMs(startMs)
                controller?.setPlaying(true)
                onPlaybackStateChange(true)
            }
        } else if (!USE_NEW_CORE) {
            onPlayPauseClick()
        } else if (playbackController.playhead.mode == PlayMode.PLAYING) {
            cancelPostScrubPrep()
            playbackController.pause()
            val pausedUs = playbackController.playhead.timeUs
            markSettledPrepCache(pausedUs)
            previewLoadingCoordinator.onModeChanged(
                mode = PlayMode.PAUSED,
                targetTimeUs = pausedUs,
                isTimelineScrolling = isTimelineScrolling
            )
            previewRenderer?.onPausedFromPlayback()
            localLoadingManager.setLoading(LoadingSources.SEEKING, false)
            frameDriver?.wake()
            onPlaybackStateChange(false)
        } else {
            val renderer = previewRenderer
            val contributor = audioContributor
            cancelPostScrubPrep()
            val rawPlayheadUs = playbackController.playhead.timeUs
            val alreadySettledAtPlayhead = playbackController.playhead.mode == PlayMode.PAUSED &&
                isSettledPrepCacheValidFor(rawPlayheadUs)
            val wasScrubbingOrFlinging = if (alreadySettledAtPlayhead) {
                if (isTimelineScrolling) {
                    isTimelineScrolling = false
                }
                false
            } else {
                com.flowcut.app.engine.PlaybackReadinessPolicy.isScrubOrFlingMode(
                    mode = playbackController.playhead.mode,
                    isTimelineScrolling = isTimelineScrolling
                )
            }
            if (wasScrubbingOrFlinging) {
                playbackController.pause()
                isTimelineScrolling = false
            }
            val totalMs = snapshotHolder.current.totalMs
            val didWrapToStart = totalMs > 0L && playbackController.playhead.timeUs >= msToUs(totalMs)
            if (didWrapToStart) {
                invalidateSettledPrepCache()
                playbackController.seekTo(0L)
            }
            val startUs = playbackController.playhead.timeUs
            if (renderer == null || contributor == null) {
                startPlaybackLockstep(startUs)
            } else {
                val snapshot = snapshotHolder.current
                val hasMainClips = snapshot.project.clips.isNotEmpty()
                val layerPlan = com.flowcut.app.engine.PreviewRenderer.currentLayerPlan
                val activePipCount = renderer.overlayTextureCache.countActivePipsAt(startUs, layerPlan)
                val activeAudioOverlayCount = contributor.countActiveAudibleOverlaysAt(startUs)
                val isHeavyMultiLayer = (activePipCount > 0 || activeAudioOverlayCount > 0)
                val readinessBudget = com.flowcut.app.engine.PlaybackReadinessPolicy.resolveBudget(
                    tier = com.flowcut.app.engine.OverlayTextureCache.defaultTier,
                    activePipCount = activePipCount,
                    governorLevel = com.flowcut.app.engine.OverlayTextureCache.defaultGovernorLevel
                )
                val mainReadyNow = !hasMainClips || (renderer.isFirstFrameLatched && !renderer.owesFrame)
                val pipsReadyNow = activePipCount == 0 ||
                    renderer.overlayTextureCache.areActivePipsReadyForPlayback(startUs, layerPlan)
                val audioReadyNow = contributor.isAudioReadyForPlayback(startUs, readinessBudget.minAudioBufferedMs)
                val decision = com.flowcut.app.engine.PlaybackReadinessPolicy.decidePlayStart(
                    hasMainClips = hasMainClips,
                    wasScrubbingOrFlinging = wasScrubbingOrFlinging,
                    didWrapToStart = didWrapToStart,
                    isMainVideoReady = mainReadyNow,
                    areActivePipsReady = pipsReadyNow,
                    isAudioReady = audioReadyNow,
                    isHeavyMultiLayer = isHeavyMultiLayer
                )
                if (decision == com.flowcut.app.engine.PlayStartDecision.START_IMMEDIATELY ||
                    renderer.glSurfaceView == null
                ) {
                    startPlaybackLockstep(startUs)
                } else {
                    // Prepare ONLY missing/invalid subsystems; reuse all resources already synced by scrubbing/pause.
                    val myGen = postScrubPrepState.gen.incrementAndGet()
                    val prepWork = com.flowcut.app.engine.PlaybackReadinessPolicy.computeMissingPlayPrepWork(
                        hasMainClips = hasMainClips,
                        wasScrubbingOrFlinging = wasScrubbingOrFlinging,
                        didWrapToStart = didWrapToStart,
                        isMainVideoReady = mainReadyNow,
                        activePipCount = activePipCount,
                        areActivePipsReady = pipsReadyNow,
                        isAudioReady = audioReadyNow
                    )
                    if (prepWork.needMainSeek) {
                        renderer.requestAccurateSeek()
                    }
                    if (prepWork.needPipPrep) {
                        renderer.overlayTextureCache.prepareActivePipsForPlayback(startUs, layerPlan)
                    }
                    if (prepWork.needAudioPrep) {
                        contributor.prewarmForScrubEnd(startUs)
                    }
                    if (prepWork.needMainSeek || prepWork.needPipPrep) {
                        renderer.requestRender()
                    }
                    localLoadingManager.startLoading(
                        source = LoadingSources.PLAYBACK_PREP,
                        message = "Processing...",
                        immediate = false
                    )
                    postScrubPrepState.job = coroutineScope.launch {
                        val startMs = android.os.SystemClock.elapsedRealtime()
                        var shouldStart = false
                        try {
                            while (isActive &&
                                postScrubPrepState.gen.get() == myGen &&
                                !isTimelineScrollingState.value &&
                                playbackController.playhead.mode == PlayMode.PAUSED
                            ) {
                                val elapsedMs = android.os.SystemClock.elapsedRealtime() - startMs
                                val curSnapshot = snapshotHolder.current
                                val curPlan = com.flowcut.app.engine.PreviewRenderer.currentLayerPlan
                                val curHasClips = curSnapshot.project.clips.isNotEmpty()
                                val curMainReady = !curHasClips ||
                                    (renderer.isFirstFrameLatched && !renderer.owesFrame)
                                val curPipsReady = activePipCount == 0 ||
                                    renderer.overlayTextureCache.areActivePipsReadyForPlayback(startUs, curPlan)
                                val curAudioReady = contributor.isAudioReadyForPlayback(
                                    startUs,
                                    readinessBudget.minAudioBufferedMs
                                )
                                val keepWaiting = com.flowcut.app.engine.PlaybackReadinessPolicy.shouldKeepWaiting(
                                    hasMainClips = curHasClips,
                                    isMainVideoReady = curMainReady,
                                    areActivePipsReady = curPipsReady,
                                    isAudioReady = curAudioReady,
                                    elapsedMs = elapsedMs,
                                    maxWaitMs = readinessBudget.maxWaitMs
                                )
                                if (!keepWaiting) {
                                    shouldStart = true
                                    break
                                }
                                if (!curMainReady || !curPipsReady) {
                                    renderer.requestRender()
                                }
                                delay(readinessBudget.pollIntervalMs)
                            }
                        } finally {
                            if (postScrubPrepState.gen.get() == myGen) {
                                postScrubPrepState.job = null
                                localLoadingManager.stopLoading(LoadingSources.PLAYBACK_PREP)
                            }
                        }
                        if (shouldStart &&
                            postScrubPrepState.gen.get() == myGen &&
                            !isTimelineScrollingState.value &&
                            playbackController.playhead.mode == PlayMode.PAUSED
                        ) {
                            startPlaybackLockstep(playbackController.playhead.timeUs)
                        }
                    }
                }
            }
        }
    }

    val stopTimelineScrollNow: () -> Unit = {
        cancelPostScrubPrep()
        val wasScrolling = isTimelineScrolling
        playbackController.pause()
        isTimelineScrolling = false
        if (useNativePreviewEngineState.value) {
            nativePreviewControllerState.value?.setScrubbing(false)
            val settledMs = usToMs(playbackController.playhead.timeUs)
            displayedMs.longValue = settledMs
            nativePreviewControllerState.value?.seekToMs(settledMs)
            onPlayheadUpdateState.value.invoke(settledMs)
        } else if (wasScrolling) {
            val settledUs = playbackController.playhead.timeUs
            previewLoadingCoordinator.onExplicitSeekRequested(
                targetTimeUs = settledUs,
                clearSettledUnconditionally = true
            )
            prepareSettledPositionIfNeeded(settledUs, true)
        } else {
            previewRenderer?.onPausedFromPlayback()
        }
        frameDriver?.wake()
    }
    val currentStopTimelineScrollNow by rememberUpdatedState(stopTimelineScrollNow)

    EditorEngineSideEffects(
        coreProject = coreProject,
        isPlaying = isPlaying,
        currentMs = currentMs,
        snapshotHolder = snapshotHolder,
        playbackController = playbackController,
        audioEngine = audioEngine,
        audioContributor = audioContributor,
        frameDriver = frameDriver,
        previewRenderer = previewRenderer,
        previewLoadingCoordinator = previewLoadingCoordinator,
        displayedMs = displayedMs,
        coroutineScope = coroutineScope,
        onPlaybackStateChangeState = onPlaybackStateChangeState,
        onPlayheadUpdateState = onPlayheadUpdateState,
        onCancelPlayPrep = cancelPostScrubPrep,
        useNativePreviewEngine = useNativePreviewEngine,
        nativePreviewController = nativePreviewController
    )

    var isStickerReplaceMode by remember { mutableStateOf(false) }

    val handleSplit: () -> Unit = {
        if (useNativePreviewEngineState.value && isPlayingState.value) {
            nativePreviewControllerState.value?.setPlaying(false)
            onPlaybackStateChange(false)
        } else if (playbackController.playhead.mode == PlayMode.PLAYING) {
            playbackController.pause()
            previewRenderer?.onPausedFromPlayback()
            frameDriver?.wake()
            onPlaybackStateChange(false)
        }
        val currentPlayheadUs = playbackController.playhead.timeUs
        val result = resolvedViewModel?.splitAtPlayhead(
            playheadUs = currentPlayheadUs,
            preferredClipIndex = selectedClipIndex
        )
        if (result != null) {
            snapshotHolder.current = result.newSnapshot
            playbackController.seekTo(currentPlayheadUs)
            previewLoadingCoordinator.onExplicitSeekRequested(
                targetTimeUs = currentPlayheadUs,
                clearSettledUnconditionally = true
            )
            previewRenderer?.requestRender()
            frameDriver?.wake()
        }
    }

    var isTrimSheetVisible by remember { mutableStateOf(false) }
    var isVolumeSheetVisible by remember { mutableStateOf(false) }
    var isSpeedSheetVisible by remember { mutableStateOf(false) }
    var isAdjustSheetVisible by remember { mutableStateOf(false) }
    var isBackgroundSheetVisible by remember { mutableStateOf(false) }
    var isOpacitySheetVisible by remember { mutableStateOf(false) }
    var isTextSheetVisible by remember { mutableStateOf(false) }
    var isTextToolbarActive by remember { mutableStateOf(false) }
    var trimTargetClipIndex by remember { mutableIntStateOf(-1) }
    var editingTextOverlayId by remember { mutableStateOf<String?>(null) }
    var isNewTextOverlay by remember { mutableStateOf(false) }
    var isStickerSheetVisible by remember { mutableStateOf(false) }
    var isTextColorSheetVisible by remember { mutableStateOf(false) }
    var isTextFontSheetVisible by remember { mutableStateOf(false) }
    val animationSession = remember { LayerAnimationSessionState() }
    var isTextAdjustSheetVisible by remember { mutableStateOf(false) }
    var activeTextOverlayId by remember { mutableStateOf<String?>(null) }
    var overlappingConflictItemIds by remember { mutableStateOf<List<String>?>(null) }
    var customFontPaths by remember { mutableStateOf<List<String>>(emptyList()) }
    var isAudioSoundsSheetVisible by remember { mutableStateOf(false) }
    var isAudioEffectsSheetVisible by remember { mutableStateOf(false) }
    var isAudioRecordSheetVisible by remember { mutableStateOf(false) }
    var isAudioFadeSheetVisible by remember { mutableStateOf(false) }
    var isAudioVolumeSheetVisible by remember { mutableStateOf(false) }
    var isAudioSpeedSheetVisible by remember { mutableStateOf(false) }
    var isPipMaskSheetVisible by remember { mutableStateOf(false) }
    var isPipCropSheetVisible by remember { mutableStateOf(false) }
    var isPipCutoutSheetVisible by remember { mutableStateOf(false) }
    var isPipCutoutMenuActive by remember { mutableStateOf(false) }
    val chromaKeySession = remember { ChromaKeySessionState() }
    val filterEffectSheets = remember { FilterEffectSheetState() }
    val clipReorderSheet = remember { ClipReorderSheetState() }
    var isOverlayAdjustSheetVisible by remember { mutableStateOf(false) }
    var isAutoCaptionsSheetVisible by remember { mutableStateOf(false) }
    var isAspectRatioSheetVisible by remember { mutableStateOf(false) }
    val clipCropSheet = remember { ClipCropSheetState() }

    LaunchedEffect(vmUiState?.selectedOverlayId, selectedClipIndex, vmUiState?.focusMode) {
        val currentFocus = vmUiState?.focusMode
        if (currentFocus !is TimelineFocusState.S2_PIP_ITEM) {
            isPipCutoutMenuActive = false
        }
        if (chromaKeySession.isVisible) {
            val stillValid = when (chromaKeySession.targetType) {
                ChromaKeyTargetType.MAIN_CLIP ->
                    selectedClipIndex != null && selectedClipIndex == chromaKeySession.clipIndex
                ChromaKeyTargetType.PIP_OVERLAY ->
                    vmUiState?.selectedOverlayId != null && vmUiState?.selectedOverlayId == chromaKeySession.overlayId
            }
            if (!stillValid) {
                chromaKeySession.dismiss()
            }
        }
        if (animationSession.isVisible) {
            val animStillValid = when (animationSession.targetType) {
                LayerAnimationTargetType.MAIN_CLIP ->
                    selectedClipIndex != null && selectedClipIndex == animationSession.clipIndex
                LayerAnimationTargetType.VISUAL_OVERLAY,
                LayerAnimationTargetType.FILTER_EFFECT,
                LayerAnimationTargetType.AUDIO ->
                    vmUiState?.selectedOverlayId != null && vmUiState?.selectedOverlayId == animationSession.overlayId
            }
            if (!animStillValid) {
                animationSession.dismiss()
            }
        }
    }

    val density = LocalDensity.current.density
    var showCoverDialog by remember { mutableStateOf(false) }
    var customCoverBitmap by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var playPauseBoundsInRoot by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }

    val mediaLaunchers = rememberEditorMediaLaunchers(
        context = context,
        selectedClipIndex = selectedClipIndex,
        activeTextOverlayId = activeTextOverlayId,
        resolvedViewModel = resolvedViewModel,
        playbackController = playbackController,
        previewRenderer = previewRenderer,
        frameDriver = frameDriver,
        snapshotHolder = snapshotHolder,
        coroutineScope = coroutineScope,
        onCustomFontsLoaded = { customFontPaths = it },
        onCustomFontAdded = { customFontPaths = customFontPaths + it },
        onCoverDialogDismissed = { showCoverDialog = false }
    )
    val openReplacePicker = mediaLaunchers.openReplacePicker
    val openOverlayPicker = mediaLaunchers.openOverlayPicker
    val openImagePicker = openOverlayPicker
    val openLocalAudioPicker = mediaLaunchers.openLocalAudioPicker
    val openExtractVideoPicker = mediaLaunchers.openExtractVideoPicker
    val fontPickerLauncher = mediaLaunchers.fontPickerLauncher
    val galleryCoverPicker = mediaLaunchers.galleryCoverPicker

    val resolveTextOverlayOrToast: () -> com.flowcut.app.engine.OverlayItem? = {
        val playheadUs = playbackController.playhead.timeUs
        val item = resolvedViewModel?.getOrResolveTextOverlayAt(playheadUs)
        if (item == null) {
            Toast.makeText(context, "No text layer at playhead", Toast.LENGTH_SHORT).show()
        }
        item
    }

    val handleOpenText: () -> Unit = {
        val vm = resolvedViewModel
        if (vm != null) {
            if (!com.flowcut.app.engine.canAddLayerItem(vm.layerItems, com.flowcut.app.engine.LayerType.TEXT)) {
                Toast.makeText(context, com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.TEXT), Toast.LENGTH_SHORT).show()
            } else {
                if (playbackController.playhead.mode == PlayMode.PLAYING) {
                    playbackController.pause()
                    frameDriver?.wake()
                    onPlaybackStateChange(false)
                }
                val playheadUs = playbackController.playhead.timeUs
                val newItem = vm.addTextOverlay("", 0xFFFFFFFF.toInt(), 0, playheadUs, 3_000_000L)
                if (newItem != null) {
                    isNewTextOverlay = true
                    editingTextOverlayId = newItem.id
                    isVolumeSheetVisible = false
                    isSpeedSheetVisible = false
                    isAdjustSheetVisible = false
                    isBackgroundSheetVisible = false
                    isOpacitySheetVisible = false
                    isTrimSheetVisible = false
                    isStickerSheetVisible = false
                    isTextSheetVisible = true
                    isTextToolbarActive = true
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                }
            }
        }
    }

    val handleOpenSticker: () -> Unit = {
        val vm = resolvedViewModel
        if (vm != null) {
            if (!com.flowcut.app.engine.canAddLayerItem(vm.layerItems, com.flowcut.app.engine.LayerType.STICKER)) {
                Toast.makeText(context, com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.STICKER), Toast.LENGTH_SHORT).show()
            } else {
                if (playbackController.playhead.mode == PlayMode.PLAYING) {
                    playbackController.pause()
                    frameDriver?.wake()
                    onPlaybackStateChange(false)
                }
                isStickerReplaceMode = false
                isVolumeSheetVisible = false
                isSpeedSheetVisible = false
                isAdjustSheetVisible = false
                isBackgroundSheetVisible = false
                isOpacitySheetVisible = false
                isTrimSheetVisible = false
                isTextSheetVisible = false
                filterEffectSheets.dismissAll()
                isStickerSheetVisible = true
            }
        }
    }

    val handleOpenTrim: () -> Unit = {
        if (hasClips) {
            if (playbackController.playhead.mode != PlayMode.PAUSED) {
                playbackController.pause()
                isTimelineScrolling = false
                frameDriver?.wake()
                onPlaybackStateChange(false)
            }
            trimTargetClipIndex = selectedClipIndex ?: -1
            isVolumeSheetVisible = false
            isSpeedSheetVisible = false
            isAdjustSheetVisible = false
            isBackgroundSheetVisible = false
            isOpacitySheetVisible = false
            isTextSheetVisible = false
            isTextToolbarActive = false
            isStickerSheetVisible = false
            isTextColorSheetVisible = false
            isTextFontSheetVisible = false
            animationSession.dismiss()
            isTextAdjustSheetVisible = false
            isAudioSoundsSheetVisible = false
            isAudioEffectsSheetVisible = false
            isAudioRecordSheetVisible = false
            isAudioFadeSheetVisible = false
            isAudioVolumeSheetVisible = false
            isAudioSpeedSheetVisible = false
            isPipMaskSheetVisible = false
            isPipCropSheetVisible = false
            isPipCutoutSheetVisible = false
            isPipCutoutMenuActive = false
            chromaKeySession.dismiss()
            filterEffectSheets.dismissAll()
            isOverlayAdjustSheetVisible = false
            isAutoCaptionsSheetVisible = false
            isAspectRatioSheetVisible = false
            clipCropSheet.dismiss()
            isTrimSheetVisible = true
        } else {
            Toast.makeText(context, "No clips in project", Toast.LENGTH_SHORT).show()
        }
    }

    val handleOpenSpeed: () -> Unit = {
        var targetIdx = selectedClipIndex
        if (targetIdx == null) {
            val playheadMs = usToMs(playbackController.playhead.timeUs)
            val main = snapshotHolder.current.main
            for (i in 0 until main.n) {
                if (playheadMs >= main.startMs[i] && playheadMs < main.endMs[i]) {
                    targetIdx = i
                    onSelectClip(i)
                    break
                }
            }
        }
        if (targetIdx != null && targetIdx in 0 until snapshotHolder.current.main.n) {
            val targetClip = snapshotHolder.current.project.clips.getOrNull(targetIdx)
            if (targetClip != null && targetClip.map().speedNum == 0) {
                val msg = if (targetClip.isStill) {
                    "Drag trim handles to adjust Photo or Color duration"
                } else {
                    "Speed cannot be changed on a Freeze frame"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } else {
                if (playbackController.playhead.mode == PlayMode.PLAYING) {
                    playbackController.pause()
                    frameDriver?.wake()
                    onPlaybackStateChange(false)
                }
                isTrimSheetVisible = false
                isVolumeSheetVisible = false
                isAdjustSheetVisible = false
                isBackgroundSheetVisible = false
                isOpacitySheetVisible = false
                clipCropSheet.dismiss()
                isSpeedSheetVisible = true
            }
        } else {
            Toast.makeText(context, "No clip selected or under playhead", Toast.LENGTH_SHORT).show()
        }
    }

    val isMainTrackMuted = vmUiState?.isMainTrackMuted ?: false
    val currentFocus = vmUiState?.focusMode ?: com.flowcut.app.ui.timeline.TimelineFocusState.S0_NONE

    val isLoaderVisible by localLoadingManager.isLoadingVisible.collectAsState()
    val currentLoadingMessage by localLoadingManager.loadingMessage.collectAsState()

    val coverPath = vmUiState?.customCoverPath
    val coverTimeUs = vmUiState?.coverTimeUs ?: 0L
    val clips: List<com.flowcut.app.model.Clip> = vmUiState?.project?.clips ?: emptyList()

    // Silently prewarm audio decoders at current playhead when project clips load while paused,
    // so tapping Play starts instantaneously with zero unnecessary loading or buffering delay.
    LaunchedEffect(useNativePreviewEngine, clips.size, clips.firstOrNull()?.id) {
        if (!useNativePreviewEngine && clips.isNotEmpty() && playbackController.playhead.mode == PlayMode.PAUSED) {
            audioContributor?.prewarmForScrubEnd(playbackController.playhead.timeUs.coerceAtLeast(0L))
        }
    }

    EditorSeekAndCoverEffects(
        isTimelineScrolling = isTimelineScrolling,
        isTimelineScrollingState = isTimelineScrollingState,
        previewLoadingCoordinator = previewLoadingCoordinator,
        previewRenderer = previewRenderer,
        localLoadingManager = localLoadingManager,
        coroutineScope = coroutineScope,
        playbackController = playbackController,
        currentFocus = currentFocus,
        coverPath = coverPath,
        coverTimeUs = coverTimeUs,
        clips = clips,
        snapshotHolder = snapshotHolder,
        resolvedViewModel = resolvedViewModel,
        onCoverBitmapDecoded = { customCoverBitmap = it }
    )

    var applyToAllState by remember { mutableStateOf(UniversalApplyToAllState()) }

    val triggerApplyToAll: (ApplyToAllRequest) -> Unit = { request ->
        applyToAllState = UniversalApplyToAllPolicy.onSettingChanged(applyToAllState, request)
    }

    val markAppliedToAllExternally: (ApplyToAllRequest, UniversalApplyToAllSnapshot?) -> Unit = { request, snapshot ->
        applyToAllState = UniversalApplyToAllPolicy.onAppliedExternally(applyToAllState, request, snapshot)
    }

    val cancelApplyToAllForOperation: (ApplyToAllOperation) -> Unit = { operation ->
        applyToAllState = UniversalApplyToAllPolicy.onCancelled(applyToAllState, operation)
    }

    val triggerApplyToAllPill: () -> Unit = {
        val clipIndex = selectedClipIndex
        val clipId = clipIndex?.let { resolvedViewModel?.uiState?.value?.project?.clips?.getOrNull(it)?.id }
        if (clipIndex != null && clipId != null) {
            triggerApplyToAll(
                ApplyToAllRequest(
                    operation = ApplyToAllOperation.TRANSFORM,
                    sourceClipId = clipId,
                    sourceClipIndex = clipIndex
                )
            )
        }
    }

    // 3-second auto-hide timer that automatically cancels and restarts on every subsequent user change or toggle.
    LaunchedEffect(applyToAllState.isVisible, applyToAllState.timerGeneration) {
        if (!applyToAllState.isVisible) return@LaunchedEffect
        val expectedGeneration = applyToAllState.timerGeneration
        delay(UniversalApplyToAllPolicy.AUTO_HIDE_DELAY_MS)
        applyToAllState = UniversalApplyToAllPolicy.onAutoHideElapsed(applyToAllState, expectedGeneration)
    }

    LaunchedEffect(selectedClipIndex, selectedJunctionIndex) {
        applyToAllState = UniversalApplyToAllPolicy.onSelectionChanged(
            current = applyToAllState,
            selectedClipIndex = selectedClipIndex,
            selectedJunctionIndex = selectedJunctionIndex
        )
    }

    // Observe clip-level tool mutations emitted directly by ViewModel (Main Clip Animation, Chroma Key, Filter).
    val clipToolChangeEvent by (
        resolvedViewModel?.clipToolChangeEvent?.collectAsState()
            ?: remember { mutableStateOf(null) }
        )
    LaunchedEffect(clipToolChangeEvent?.version) {
        val event = clipToolChangeEvent ?: return@LaunchedEffect
        val op = when (event.kind) {
            "ANIMATION" -> ApplyToAllOperation.ANIMATION
            "CHROMA_KEY" -> ApplyToAllOperation.CHROMA_KEY
            "FILTER" -> ApplyToAllOperation.FILTER
            else -> return@LaunchedEffect
        }
        if (event.isCancel) {
            cancelApplyToAllForOperation(op)
        } else if (event.clipId.isNotEmpty() && event.clipIndex >= 0) {
            triggerApplyToAll(
                ApplyToAllRequest(
                    operation = op,
                    sourceClipId = event.clipId,
                    sourceClipIndex = event.clipIndex
                )
            )
        }
    }

    // Ensure RenderStateStore & ClipAudioContributor always stay synchronized with ViewModel after any clip sheet closes
    // (for example, if the user applied a setting to all clips via the Preview button while a sheet was open and then dismissed the sheet).
    var hadClipSheetOpen by remember { mutableStateOf(false) }
    val anyClipParamSheetOpen =
        isVolumeSheetVisible || isSpeedSheetVisible || isAdjustSheetVisible || isBackgroundSheetVisible || isOpacitySheetVisible
    LaunchedEffect(anyClipParamSheetOpen) {
        if (hadClipSheetOpen && !anyClipParamSheetOpen) {
            resolvedViewModel?.resyncActiveRenderAndAudioState()
            previewRenderer?.requestRender()
            frameDriver?.wake()
        }
        hadClipSheetOpen = anyClipParamSheetOpen
    }

    val localDensityForSheets = androidx.compose.ui.platform.LocalDensity.current
    val sheetNavBarBottomPx = WindowInsets.navigationBars.getBottom(localDensityForSheets).toFloat()
    val editorImeInsets = WindowInsets.ime
    androidx.compose.runtime.SideEffect {
        EditorSheetMetricsHost.updateInsets(
            navBottomPx = sheetNavBarBottomPx,
            density = density
        )
    }
    DisposableEffect(Unit) {
        onDispose { EditorSheetMetricsHost.reset() }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surface0)
            .onGloballyPositioned { coords ->
                if (editorImeInsets.getBottom(localDensityForSheets) <= 0) {
                    EditorSheetMetricsHost.updateRoot(
                        bottomPx = coords.boundsInRoot().bottom,
                        navBottomPx = sheetNavBarBottomPx,
                        density = density
                    )
                }
            }
            .editorTouchInterceptor(
                isActivelyScrolling = {
                    isTimelineScrolling ||
                        playbackController.playhead.mode == PlayMode.FLINGING ||
                        playbackController.playhead.mode == PlayMode.SCRUBBING
                },
                isPlaying = { playbackController.playhead.mode == PlayMode.PLAYING },
                timelineBounds = { timelineBoundsInRoot },
                playPauseBounds = { playPauseBoundsInRoot },
                onStopScroll = currentStopTimelineScrollNow,
                onPausePlayback = {
                    playbackController.pause()
                    frameDriver?.wake()
                    onPlaybackStateChange(false)
                }
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
        ) {
            // Main content with balanced 10 dp horizontal padding
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
            ) {
                val currentAspectRatioMode = vmUiState?.aspectRatioMode ?: PreviewRenderer.currentAspectRatioMode
                val currentRatioLabel = currentAspectRatioMode.label
                val targetCanvasAspect = remember(currentAspectRatioMode, timeline.project.clips) {
                    if (currentAspectRatioMode == AspectRatioMode.ORIGINAL) {
                        val clip0 = timeline.project.clips.firstOrNull()
                        if (clip0 != null) {
                            val w = if (clip0.rotation == 90 || clip0.rotation == 270) clip0.height else clip0.width
                            val h = if (clip0.rotation == 90 || clip0.rotation == 270) clip0.width else clip0.height
                            if (w > 0 && h > 0) w.toFloat() / h.toFloat() else (9f / 16f)
                        } else {
                            9f / 16f
                        }
                    } else if (currentAspectRatioMode.ratioWidth > 0 && currentAspectRatioMode.ratioHeight > 0) {
                        currentAspectRatioMode.ratioWidth.toFloat() / currentAspectRatioMode.ratioHeight.toFloat()
                    } else if (currentAspectRatioMode.aspect > 0f) {
                        currentAspectRatioMode.aspect
                    } else {
                        9f / 16f
                    }
                }

                val currentLayerItems = resolvedViewModel?.layerItems ?: emptyList()
                val hasVideoPipsInTimeline = remember(currentLayerItems) {
                    currentLayerItems.any { it.type == com.flowcut.app.engine.LayerType.VIDEO }
                }

                LaunchedEffect(
                    useNativePreviewEngine,
                    previewRenderer,
                    targetCanvasAspect,
                    currentAspectRatioMode,
                    timeline.project.clips.firstOrNull()?.id,
                    hasVideoPipsInTimeline
                ) {
                    val renderer = previewRenderer ?: return@LaunchedEffect
                    if (useNativePreviewEngine) return@LaunchedEffect
                    val firstClip = timeline.project.clips.firstOrNull()
                    renderer.setAspectRatioMode(currentAspectRatioMode, firstClip)
                    if (firstClip != null) {
                        val adaptiveShortSide = com.flowcut.app.engine.perf.PreviewAdaptivePolicy.resolvePreviewSurfaceShortSidePx(
                            device = com.flowcut.app.engine.OverlayTextureCache.defaultDeviceProfile,
                            tier = com.flowcut.app.engine.OverlayTextureCache.defaultTier,
                            hasVideoPips = hasVideoPipsInTimeline,
                            governorLevel = com.flowcut.app.engine.perf.QualityGovernor.latestLevel
                        )
                        val bufferSize = com.flowcut.app.engine.PreviewAspectFitMath.computePreviewBufferSize(
                            targetAspect = targetCanvasAspect,
                            shortSidePx = adaptiveShortSide
                        )
                        val activeSurface = if (USE_NEW_CORE && renderer.glSurfaceView != null) {
                            renderer.glSurfaceView
                        } else {
                            glSurfaceView
                        }
                        (activeSurface as? android.view.SurfaceView)?.holder?.setFixedSize(
                            bufferSize.width,
                            bufferSize.height
                        )
                    }
                    renderer.glSurfaceView?.requestRender()
                    frameDriver?.wake()
                }

                // Android 11-16 (API 30-36) seamless preview Surface frame-rate voting:
                // Prevents Android 15/16 Adaptive Refresh Rate (ARR) from hunting between
                // 60Hz/90Hz/120Hz mid-playback on high-refresh devices (e.g. OPPO K14x 5G),
                // while leaving Android 11-14 60Hz/90Hz devices (e.g. Xiaomi Note 11T 5G) untouched.
                LaunchedEffect(isPlaying, useNativePreviewEngine) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        val activeSurface = (nativePreviewController?.surfaceView
                            ?: if (USE_NEW_CORE && previewRenderer?.glSurfaceView != null) {
                                previewRenderer?.glSurfaceView
                            } else {
                                glSurfaceView
                            }) as? android.view.SurfaceView
                        val surface = activeSurface?.holder?.surface
                        if (surface != null && surface.isValid) {
                            val profile = com.flowcut.app.engine.OverlayTextureCache.defaultDeviceProfile
                            val pacing = com.flowcut.app.engine.perf.PreviewAdaptivePolicy.resolvePlaybackFramePacing(
                                displayRefreshHz = profile.displayRefreshHz,
                                sdk = android.os.Build.VERSION.SDK_INT
                            )
                            val targetHz = if (isPlaying) pacing.preferredSurfaceFrameRateHz else 0f
                            try {
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                                    surface.setFrameRate(
                                        targetHz,
                                        android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                                        android.view.Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                                    )
                                } else if (targetHz > 0f || pacing.preferredSurfaceFrameRateHz > 0f) {
                                    surface.setFrameRate(
                                        targetHz,
                                        android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                                    )
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }

                val openAspectRatioSheet = {
                    if (isPlaying) {
                        onPlayPauseClick()
                    }
                    isTrimSheetVisible = false
                    isVolumeSheetVisible = false
                    isSpeedSheetVisible = false
                    isAdjustSheetVisible = false
                    isBackgroundSheetVisible = false
                    isOpacitySheetVisible = false
                    isTextSheetVisible = false
                    isStickerSheetVisible = false
                    isTextColorSheetVisible = false
                    isTextFontSheetVisible = false
                    animationSession.dismiss()
                    isTextAdjustSheetVisible = false
                    isAudioSoundsSheetVisible = false
                    isAudioEffectsSheetVisible = false
                    isAudioRecordSheetVisible = false
                    isAudioFadeSheetVisible = false
                    isAudioVolumeSheetVisible = false
                    isAudioSpeedSheetVisible = false
                    isPipMaskSheetVisible = false
                    isPipCropSheetVisible = false
                    isPipCutoutSheetVisible = false
                    isPipCutoutMenuActive = false
                    chromaKeySession.dismiss()
                    filterEffectSheets.dismissAll()
                    isOverlayAdjustSheetVisible = false
                    isAutoCaptionsSheetVisible = false
                    clipCropSheet.dismiss()

                    resolvedViewModel?.startAspectRatioEditing()
                    isAspectRatioSheetVisible = true
                }

                // 1. Top bar: 42 dp (Left: [←  Project Title], Right: [Ratio] [Export])
                EditorTopBar(
                    projectTitle = vmUiState?.activeProjectTitle ?: "Project 1",
                    hasClips = hasClips,
                    isLoaderActive = isLoaderVisible,
                    colors = colors,
                    aspectRatioLabel = currentRatioLabel,
                    onRatioClick = openAspectRatioSheet,
                    onRenameProject = { newName -> resolvedViewModel?.renameActiveProject(newName) },
                    onBackClick = onBackClick,
                    onExportButtonClick = onExportButtonClick
                )

                Spacer(modifier = Modifier.height(4.dp))

                // 2. Preview box: weight 1f, minimum 200 dp (claims maximum usable vertical area)
                LaunchedEffect(
                    nativePreviewController,
                    timeline.project.clips,
                    timeline.project.transitions,
                    currentLayerItems,
                    targetCanvasAspect,
                    projectRevision
                ) {
                    nativePreviewController?.syncTimeline(
                        clips = timeline.project.clips,
                        overlays = currentLayerItems.filterIsInstance<com.flowcut.app.engine.OverlayItem>(),
                        aspectRatio = targetCanvasAspect,
                        clipTimeMaps = resolvedViewModel?.clipTimeMaps ?: emptyMap(),
                        transitions = timeline.project.transitions
                    )
                }
                LaunchedEffect(useNativePreviewEngine, nativePreviewController, isPlaying, timeline.total) {
                    val controller = nativePreviewController ?: return@LaunchedEffect
                    controller.setPlaying(isPlaying)
                    if (useNativePreviewEngine && isPlaying) {
                        val totalMs = timeline.total.coerceAtLeast(0L)
                        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                            val clockMs = controller.currentMasterClockMs().coerceAtLeast(0L)
                            val clampedMs = if (totalMs > 0L) clockMs.coerceAtMost(totalMs) else clockMs
                            displayedMs.longValue = clampedMs
                            playbackController.syncExternalClockUs(msToUs(clampedMs))
                            frameTick.longValue = frameTick.longValue + 1L
                            if (totalMs > 0L && clockMs >= totalMs) {
                                controller.setPlaying(false)
                                onPlayheadUpdateState.value.invoke(totalMs)
                                onPlaybackStateChangeState.value.invoke(false)
                                break
                            }
                            delay(16L)
                        }
                    }
                }
                LaunchedEffect(useNativePreviewEngine, nativePreviewController, currentMs, isPlaying) {
                    if (useNativePreviewEngine && !isPlaying) {
                        nativePreviewController?.seekToMs(currentMs)
                    }
                }
                val activePreviewSurfaceView = nativePreviewController?.surfaceView
                    ?: if (USE_NEW_CORE && previewRenderer?.glSurfaceView != null) {
                        previewRenderer?.glSurfaceView
                    } else {
                        glSurfaceView
                    }

                EditorPreviewSection(
                    hasClips = hasClips,
                    selectedTransitionName = selectedTransitionName,
                    onAddClipsClick = onAddClipsClick,
                    glSurfaceView = activePreviewSurfaceView,
                    isFirstFrameLatchedOverride = if (useNativePreviewEngine) nativeFirstFrameLatched else null,
                    targetCanvasAspect = targetCanvasAspect,
                    currentRatioLabel = currentRatioLabel,
                    openAspectRatioSheet = openAspectRatioSheet,
                    clips = timeline.project.clips,
                    currentLoadingMessage = currentLoadingMessage,
                    isLoaderVisible = isLoaderVisible,
                    selectedClipIndex = selectedClipIndex,
                    vmUiState = vmUiState,
                    resolvedViewModel = resolvedViewModel,
                    previewRenderer = previewRenderer,
                    playbackController = playbackController,
                    frameDriver = frameDriver,
                    snapshotHolder = snapshotHolder,
                    frameTick = frameTick,
                    density = density,
                    clipCropSheet = clipCropSheet,
                    chromaKeySession = chromaKeySession,
                    applyToAllState = applyToAllState,
                    accentColor = colors.accent,
                    triggerApplyToAllPill = triggerApplyToAllPill,
                    onToggleApplyToAll = {
                        val vm = resolvedViewModel
                        val req = applyToAllState.activeRequest
                        if (vm != null && req != null) {
                            val currentProject = vm.uiState.value.project
                            val activeClip = (req.sourceClipIndex ?: selectedClipIndex)
                                ?.let { currentProject.clips.getOrNull(it) }
                                ?: req.sourceClipId?.let { id -> currentProject.clips.find { it.id == id } }

                            if (!applyToAllState.isApplied) {
                                val capturedSnapshot: UniversalApplyToAllSnapshot? = when (req.operation) {
                                    ApplyToAllOperation.TRANSFORM -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipTransforms()
                                            vm.applyTransformToAll(clipId)
                                            UniversalApplyToAllSnapshot.Transforms(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.CROP -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipTransforms()
                                            vm.applyCropToAll(clipId)
                                            UniversalApplyToAllSnapshot.Transforms(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.SPEED -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val (prevProject, prevMaps) = vm.captureSpeedState()
                                            val targetSpeed = req.speedOverride ?: vm.getClipSpeed(clipId)
                                            vm.commitApplySpeedToAll(targetSpeed)
                                            UniversalApplyToAllSnapshot.Speeds(clipId, prevProject, prevMaps)
                                        } else null
                                    }
                                    ApplyToAllOperation.VOLUME -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipVolumes()
                                            val targetVolume = req.volumeOverride ?: vm.getClipVolume(clipId)
                                            vm.commitApplyVolumeToAll(targetVolume)
                                            UniversalApplyToAllSnapshot.Volumes(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.ADJUST -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipColorAdjusts()
                                            val targetAdjust = req.adjustOverride ?: vm.getClipColorAdjust(clipId)
                                            vm.commitApplyColorAdjustToAll(targetAdjust)
                                            UniversalApplyToAllSnapshot.ColorAdjusts(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.BACKGROUND -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipBackgrounds()
                                            val targetBg = req.backgroundOverride ?: vm.getClipBackground(clipId)
                                            vm.commitApplyBackgroundToAll(targetBg)
                                            UniversalApplyToAllSnapshot.Backgrounds(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.OPACITY -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipOpacities()
                                            val targetOpacity = req.opacityOverride ?: vm.getClipOpacity(clipId)
                                            vm.applyOpacityToAll(targetOpacity)
                                            UniversalApplyToAllSnapshot.Opacities(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.ANIMATION -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipAnimations()
                                            val targetAnim = req.animationOverride ?: vm.getClipAnimation(clipId)
                                            vm.applyAnimationToAll(targetAnim)
                                            UniversalApplyToAllSnapshot.Animations(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.CHROMA_KEY -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipChromaKeys()
                                            val targetChroma = req.chromaKeyOverride ?: vm.getClipChromaKey(clipId)
                                            vm.applyChromaKeyToAll(targetChroma)
                                            UniversalApplyToAllSnapshot.ChromaKeys(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.FILTER -> {
                                        val clipId = activeClip?.id ?: req.sourceClipId
                                        if (clipId != null) {
                                            val prev = vm.captureAllClipFilters()
                                            val filterState = vm.getClipFilterState(clipId)
                                            val presetId = req.filterPresetIdOverride ?: filterState.filterPresetId
                                            val intensity = req.filterIntensityOverride ?: filterState.filterIntensity
                                            vm.commitApplyFilterToAll(presetId, intensity)
                                            UniversalApplyToAllSnapshot.Filters(clipId, prev)
                                        } else null
                                    }
                                    ApplyToAllOperation.TRANSITION -> {
                                        val junctionIdx = req.sourceJunctionIndex ?: selectedJunctionIndex
                                        if (junctionIdx != null && currentProject.clips.size >= 2) {
                                            val (prevTransitions, prevModes) = vm.captureAllTransitions()
                                            val mode = req.transitionModeOverride ?: vm.getJunctionTransitionMode(junctionIdx)
                                            val durMs = req.transitionDurationMsOverride
                                                ?: currentProject.transitions.getOrNull(junctionIdx)?.durationMs
                                                ?: 500L
                                            vm.commitApplyTransitionToAll(mode, durMs)
                                            UniversalApplyToAllSnapshot.Transitions(junctionIdx, prevTransitions, prevModes)
                                        } else null
                                    }
                                }
                                if (capturedSnapshot != null) {
                                    applyToAllState = UniversalApplyToAllPolicy.onAppliedFromPreview(
                                        current = applyToAllState,
                                        snapshot = capturedSnapshot
                                    )
                                }
                            } else {
                                when (val snap = applyToAllState.preApplySnapshot) {
                                    is UniversalApplyToAllSnapshot.Transforms ->
                                        vm.restoreOtherClipTransforms(snap.sourceClipId, snap.previousTransforms)
                                    is UniversalApplyToAllSnapshot.Opacities ->
                                        vm.restoreOtherClipOpacities(snap.sourceClipId, snap.previousOpacities)
                                    is UniversalApplyToAllSnapshot.Volumes ->
                                        vm.restoreOtherClipVolumes(snap.sourceClipId, snap.previousVolumes)
                                    is UniversalApplyToAllSnapshot.Speeds ->
                                        vm.restoreOtherClipSpeeds(snap.sourceClipId, snap.previousProject, snap.previousTimeMaps)
                                    is UniversalApplyToAllSnapshot.ColorAdjusts ->
                                        vm.restoreOtherClipColorAdjusts(snap.sourceClipId, snap.previousAdjusts)
                                    is UniversalApplyToAllSnapshot.Backgrounds ->
                                        vm.restoreOtherClipBackgrounds(snap.sourceClipId, snap.previousBackgrounds)
                                    is UniversalApplyToAllSnapshot.Animations ->
                                        vm.restoreOtherClipAnimations(snap.sourceClipId, snap.previousAnimations)
                                    is UniversalApplyToAllSnapshot.ChromaKeys ->
                                        vm.restoreOtherClipChromaKeys(snap.sourceClipId, snap.previousChromaKeys)
                                    is UniversalApplyToAllSnapshot.Filters ->
                                        vm.restoreOtherClipFilters(snap.sourceClipId, snap.previousFilters)
                                    is UniversalApplyToAllSnapshot.Transitions ->
                                        vm.restoreOtherTransitions(snap.sourceJunctionIndex, snap.previousTransitions, snap.previousJunctionModes)
                                    null -> Unit
                                }
                                applyToAllState = UniversalApplyToAllPolicy.onRestoredFromPreview(applyToAllState)
                            }
                            if (USE_NEW_CORE) {
                                snapshotHolder.current = vm.getSnapshot()
                            }
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                        }
                    },
                    isTextToolbarActive = isTextToolbarActive,
                    onDeselectPreviewOverlay = {
                        isTextToolbarActive = false
                        isPipCutoutMenuActive = false
                        resolvedViewModel?.deselectAll()
                        previewRenderer?.selectedOverlayIdForPreview = null
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    },
                    onDeleteOverlayFromPreview = {
                        isTextSheetVisible = false
                        isTextColorSheetVisible = false
                        isTextFontSheetVisible = false
                        animationSession.dismiss()
                        isTextAdjustSheetVisible = false
                        isOpacitySheetVisible = false
                        editingTextOverlayId = null
                        activeTextOverlayId = null
                        previewRenderer?.selectedOverlayIdForPreview = null
                        resolvedViewModel?.deleteSelectedOverlay()
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    },
                    onEditTextOverlayFromPreview = { overlayId ->
                        if (playbackController.playhead.mode == PlayMode.PLAYING) {
                            playbackController.pause()
                            frameDriver?.wake()
                            onPlaybackStateChange(false)
                        }
                        isVolumeSheetVisible = false
                        isSpeedSheetVisible = false
                        isAdjustSheetVisible = false
                        isBackgroundSheetVisible = false
                        isTrimSheetVisible = false
                        isOpacitySheetVisible = false
                        isTextColorSheetVisible = false
                        isTextFontSheetVisible = false
                        animationSession.dismiss()
                        isTextAdjustSheetVisible = false
                        editingTextOverlayId = overlayId
                        isNewTextOverlay = false
                        isTextSheetVisible = true
                    },
                    onDuplicateOverlayFromPreview = {
                        if (isTextSheetVisible) {
                            resolvedViewModel?.discardPendingOverlayUndo()
                            isTextSheetVisible = false
                            editingTextOverlayId = null
                        }
                        val copied = resolvedViewModel?.duplicateSelectedOverlayInPlace()
                        if (copied != null) {
                            previewRenderer?.selectedOverlayIdForPreview = copied.id
                            if (copied.type == com.flowcut.app.engine.LayerType.TEXT && activeTextOverlayId != null) {
                                activeTextOverlayId = copied.id
                            }
                        }
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 200.dp)
                        .fillMaxWidth(),
                    showNativePerfHud = useNativePreviewEngine && showNativePerfHud,
                    nativeSessionHandle = nativePreviewController?.sessionHandleForMetrics ?: 0L
                )

                Spacer(modifier = Modifier.height(3.dp))

                EditorTransportAndTimelineSection(
                    context = context,
                    timeline = timeline,
                    currentMs = currentMs,
                    selectedClipIndex = selectedClipIndex,
                    selectedJunctionIndex = selectedJunctionIndex,
                    vmUiState = vmUiState,
                    resolvedViewModel = resolvedViewModel,
                    snapshotHolder = snapshotHolder,
                    playbackController = playbackController,
                    zoomState = zoomState,
                    frameTick = frameTick,
                    displayedMs = displayedMs,
                    previewRenderer = previewRenderer,
                    frameDriver = frameDriver,
                    onWakeNativeTicker = wakeNativeScrubTicker,
                    previewLoadingCoordinator = previewLoadingCoordinator,
                    localLoadingManager = localLoadingManager,
                    density = density,
                    canUndo = canUndo,
                    canRedo = canRedo,
                    isPlaying = isPlaying,
                    isLoaderVisible = isLoaderVisible,
                    isTimelineScrolling = isTimelineScrolling,
                    isMainTrackMuted = isMainTrackMuted,
                    customCoverBitmap = customCoverBitmap,
                    editorImeInsets = editorImeInsets,
                    localDensityForSheets = localDensityForSheets,
                    hapticFeedback = hapticFeedback,
                    onUndoClick = onUndoClick,
                    onRedoClick = onRedoClick,
                    onPlayPauseClick = onPlayPauseClick,
                    onHandlePlayPauseRequest = handlePlayPauseRequest,
                    onCancelPlayPrep = cancelPostScrubPrep,
                    onScrubPrewarm = { settledUs ->
                        prepareSettledPositionIfNeeded(settledUs, true)
                    },
                    onPlaybackStateChange = onPlaybackStateChange,
                    onSeekScrub = onSeekScrub,
                    onSelectClip = onSelectClip,
                    onDeleteClip = onDeleteClip,
                    onSelectJunction = onSelectJunction,
                    onDeselectAll = onDeselectAll,
                    onApplyTransition = onApplyTransition,
                    onAddClipsClick = onAddClipsClick,
                    onCommitTrim = onCommitTrim,
                    onSetPlayPauseBounds = { playPauseBoundsInRoot = it },
                    onPositionTimeline = { timelineBoundsInRoot = it },
                    onScrollingStateChanged = { scrolling ->
                        if (scrolling) {
                            cancelPostScrubPrep()
                            invalidateSettledPrepCache()
                        }
                        isTimelineScrolling = scrolling
                    },
                    onOpenCoverDialog = { showCoverDialog = true },
                    onSetOverlappingConflictItemIds = { overlappingConflictItemIds = it },
                    onLongPressClip = { clipIdx ->
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (playbackController.playhead.mode == PlayMode.PLAYING) {
                            playbackController.pause()
                            frameDriver?.wake()
                            onPlaybackStateChange(false)
                        }
                        filterEffectSheets.dismissAll()
                        isVolumeSheetVisible = false
                        isSpeedSheetVisible = false
                        isAdjustSheetVisible = false
                        isBackgroundSheetVisible = false
                        isTrimSheetVisible = false
                        isOpacitySheetVisible = false
                        clipReorderSheet.open(timeline.project.clips.getOrNull(clipIdx)?.id)
                    }
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            val dismissNonFilterSheets: () -> Unit = {
                isVolumeSheetVisible = false
                isSpeedSheetVisible = false
                isAdjustSheetVisible = false
                isBackgroundSheetVisible = false
                isTrimSheetVisible = false
                isOpacitySheetVisible = false
                isPipMaskSheetVisible = false
                isPipCropSheetVisible = false
                isPipCutoutSheetVisible = false
                isPipCutoutMenuActive = false
                chromaKeySession.dismiss()
                animationSession.dismiss()
                isOverlayAdjustSheetVisible = false
                isTextColorSheetVisible = false
                isTextFontSheetVisible = false
                isTextAdjustSheetVisible = false
                isTextSheetVisible = false
                isStickerSheetVisible = false
                isAudioSoundsSheetVisible = false
                isAudioEffectsSheetVisible = false
                isAudioRecordSheetVisible = false
                isAudioFadeSheetVisible = false
                isAudioVolumeSheetVisible = false
                isAudioSpeedSheetVisible = false
                isAspectRatioSheetVisible = false
                isAutoCaptionsSheetVisible = false
                clipCropSheet.dismiss()
            }

            EditorBottomToolbarHost(
                context = context,
                timeline = timeline,
                selectedClipIndex = selectedClipIndex,
                vmUiState = vmUiState,
                resolvedViewModel = resolvedViewModel,
                snapshotHolder = snapshotHolder,
                playbackController = playbackController,
                previewRenderer = previewRenderer,
                frameDriver = frameDriver,
                filterEffectSheets = filterEffectSheets,
                chromaKeySession = chromaKeySession,
                animationSession = animationSession,
                clipCropSheet = clipCropSheet,
                isLoaderVisible = isLoaderVisible,
                isTextToolbarActive = isTextToolbarActive,
                isPipCutoutMenuActive = isPipCutoutMenuActive,
                dismissNonFilterSheets = dismissNonFilterSheets,
                resolveTextOverlayOrToast = resolveTextOverlayOrToast,
                handleOpenText = handleOpenText,
                handleOpenSticker = handleOpenSticker,
                handleOpenTrim = handleOpenTrim,
                handleOpenSpeed = handleOpenSpeed,
                handleSplit = handleSplit,
                openOverlayPicker = openOverlayPicker,
                openReplacePicker = openReplacePicker,
                openLocalAudioPicker = openLocalAudioPicker,
                openExtractVideoPicker = openExtractVideoPicker,
                onSplitClick = onSplitClick,
                onRotateClip = onRotateClip,
                onFlipClip = onFlipClip,
                onDeleteClip = onDeleteClip,
                onDeselectAll = onDeselectAll,
                onPlaybackStateChange = onPlaybackStateChange,
                onPlayheadUpdate = onPlayheadUpdate,
                triggerApplyToAllPill = triggerApplyToAllPill,
                onSetTextToolbarActive = { isTextToolbarActive = it },
                onSetPipCutoutMenuActive = { isPipCutoutMenuActive = it },
                onSetStickerReplaceMode = { isStickerReplaceMode = it },
                onOpenToolSheet = { sheet, overlayId ->
                    when (sheet) {
                        EditorToolSheet.VOLUME -> {
                            isAdjustSheetVisible = false
                            isBackgroundSheetVisible = false
                            isSpeedSheetVisible = false
                            isTrimSheetVisible = false
                            isOpacitySheetVisible = false
                            clipCropSheet.dismiss()
                            isVolumeSheetVisible = true
                        }
                        EditorToolSheet.ADJUST -> {
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isBackgroundSheetVisible = false
                            isTrimSheetVisible = false
                            isOpacitySheetVisible = false
                            clipCropSheet.dismiss()
                            isAdjustSheetVisible = true
                        }
                        EditorToolSheet.BACKGROUND -> {
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isAdjustSheetVisible = false
                            isTrimSheetVisible = false
                            isOpacitySheetVisible = false
                            chromaKeySession.dismiss()
                            animationSession.dismiss()
                            clipCropSheet.dismiss()
                            isBackgroundSheetVisible = true
                        }
                        EditorToolSheet.OPACITY -> {
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isAdjustSheetVisible = false
                            isBackgroundSheetVisible = false
                            isTrimSheetVisible = false
                            clipCropSheet.dismiss()
                            isOpacitySheetVisible = true
                        }
                        EditorToolSheet.PIP_MASK -> {
                            isPipCutoutSheetVisible = false
                            isPipCutoutMenuActive = false
                            chromaKeySession.dismiss()
                            isPipCropSheetVisible = false
                            isPipMaskSheetVisible = true
                        }
                        EditorToolSheet.PIP_CROP -> {
                            isPipCutoutSheetVisible = false
                            isPipCutoutMenuActive = false
                            chromaKeySession.dismiss()
                            isPipMaskSheetVisible = false
                            isPipCropSheetVisible = true
                        }
                        EditorToolSheet.PIP_CUTOUT_MENU -> {
                            isPipMaskSheetVisible = false
                            isPipCropSheetVisible = false
                            isPipCutoutSheetVisible = false
                            isPipCutoutMenuActive = true
                        }
                        EditorToolSheet.PIP_CHROMA_PREP -> {
                            isPipMaskSheetVisible = false
                            isPipCropSheetVisible = false
                            isPipCutoutSheetVisible = false
                        }
                        EditorToolSheet.OVERLAY_ADJUST -> {
                            isOverlayAdjustSheetVisible = true
                        }
                        EditorToolSheet.AUTO_CAPTIONS -> {
                            isAutoCaptionsSheetVisible = true
                        }
                        EditorToolSheet.STICKER_REPLACE -> {
                            isStickerReplaceMode = true
                            isStickerSheetVisible = true
                        }
                        EditorToolSheet.AUDIO_SOUNDS -> isAudioSoundsSheetVisible = true
                        EditorToolSheet.AUDIO_EFFECTS -> isAudioEffectsSheetVisible = true
                        EditorToolSheet.AUDIO_RECORD -> isAudioRecordSheetVisible = true
                        EditorToolSheet.AUDIO_FADE -> {
                            animationSession.dismiss()
                            isAudioFadeSheetVisible = true
                        }
                        EditorToolSheet.AUDIO_VOLUME -> isAudioVolumeSheetVisible = true
                        EditorToolSheet.AUDIO_SPEED -> isAudioSpeedSheetVisible = true
                        EditorToolSheet.CLIP_CROP -> {
                            isTrimSheetVisible = false
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isAdjustSheetVisible = false
                            isBackgroundSheetVisible = false
                            isOpacitySheetVisible = false
                            isAspectRatioSheetVisible = false
                            filterEffectSheets.dismissAll()
                            clipCropSheet.open()
                        }
                        EditorToolSheet.TEXT_EDITOR -> {
                            isNewTextOverlay = false
                            editingTextOverlayId = overlayId
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isAdjustSheetVisible = false
                            isBackgroundSheetVisible = false
                            isTrimSheetVisible = false
                            isOpacitySheetVisible = false
                            isTextColorSheetVisible = false
                            isTextFontSheetVisible = false
                            animationSession.dismiss()
                            isTextAdjustSheetVisible = false
                            isTextSheetVisible = true
                        }
                        EditorToolSheet.TEXT_FONT -> {
                            activeTextOverlayId = overlayId
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isAdjustSheetVisible = false
                            isBackgroundSheetVisible = false
                            isTrimSheetVisible = false
                            isOpacitySheetVisible = false
                            isTextColorSheetVisible = false
                            animationSession.dismiss()
                            isTextAdjustSheetVisible = false
                            isTextFontSheetVisible = true
                        }
                        EditorToolSheet.TEXT_COLOR -> {
                            activeTextOverlayId = overlayId
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isAdjustSheetVisible = false
                            isBackgroundSheetVisible = false
                            isTrimSheetVisible = false
                            isOpacitySheetVisible = false
                            isTextFontSheetVisible = false
                            animationSession.dismiss()
                            isTextAdjustSheetVisible = false
                            isTextColorSheetVisible = true
                        }
                        EditorToolSheet.TEXT_ADJUST -> {
                            activeTextOverlayId = overlayId
                            isVolumeSheetVisible = false
                            isSpeedSheetVisible = false
                            isAdjustSheetVisible = false
                            isOverlayAdjustSheetVisible = false
                            isBackgroundSheetVisible = false
                            isTrimSheetVisible = false
                            isOpacitySheetVisible = false
                            isTextColorSheetVisible = false
                            isTextFontSheetVisible = false
                            animationSession.dismiss()
                            isTextAdjustSheetVisible = true
                        }
                    }
                }
            )
        }

        EditorPrimarySheetsHost(
            selectedClipIndex = selectedClipIndex,
            selectedJunctionIndex = selectedJunctionIndex,
            selectedOverlayId = vmUiState?.selectedOverlayId,
            activeRatioMode = vmUiState?.aspectRatioMode ?: PreviewRenderer.currentAspectRatioMode,
            currentProject = vmUiState?.project ?: com.flowcut.app.model.Project(),
            timeline = timeline,
            exportSheetVisible = exportSheetVisible,
            isTrimSheetVisible = isTrimSheetVisible,
            trimTargetClipIndex = trimTargetClipIndex,
            isVolumeSheetVisible = isVolumeSheetVisible,
            isSpeedSheetVisible = isSpeedSheetVisible,
            isAdjustSheetVisible = isAdjustSheetVisible,
            isBackgroundSheetVisible = isBackgroundSheetVisible,
            isOpacitySheetVisible = isOpacitySheetVisible,
            isAspectRatioSheetVisible = isAspectRatioSheetVisible,
            isTextSheetVisible = isTextSheetVisible,
            editingTextOverlayId = editingTextOverlayId,
            isNewTextOverlay = isNewTextOverlay,
            isStickerSheetVisible = isStickerSheetVisible,
            isStickerReplaceMode = isStickerReplaceMode,
            isTextColorSheetVisible = isTextColorSheetVisible,
            isTextFontSheetVisible = isTextFontSheetVisible,
            isTextAdjustSheetVisible = isTextAdjustSheetVisible,
            activeTextOverlayId = activeTextOverlayId,
            customFontPaths = customFontPaths,
            clipCropSheet = clipCropSheet,
            snapshotHolder = snapshotHolder,
            playbackController = playbackController,
            previewRenderer = previewRenderer,
            frameDriver = frameDriver,
            resolvedViewModel = resolvedViewModel,
            coroutineScope = coroutineScope,
            fontPickerLauncher = fontPickerLauncher,
            onStartExport = onStartExport,
            onCloseExportSheet = onCloseExportSheet,
            onDeselectAll = onDeselectAll,
            onCommitTrim = onCommitTrim,
            onPlayheadUpdate = onPlayheadUpdate,
            applyToAllState = applyToAllState,
            onTriggerApplyToAll = triggerApplyToAll,
            onAppliedToAllExternally = markAppliedToAllExternally,
            onCancelApplyToAll = cancelApplyToAllForOperation,
            onDismissTrim = { isTrimSheetVisible = false },
            onDismissVolume = { isVolumeSheetVisible = false },
            onDismissSpeed = { isSpeedSheetVisible = false },
            onDismissAdjust = { isAdjustSheetVisible = false },
            onDismissBackground = { isBackgroundSheetVisible = false },
            onDismissOpacity = { isOpacitySheetVisible = false },
            onDismissAspectRatio = { isAspectRatioSheetVisible = false },
            onCloseTextEditor = {
                isTextSheetVisible = false
                editingTextOverlayId = null
                isNewTextOverlay = false
            },
            onCloseStickerPicker = { isStickerSheetVisible = false },
            onCloseTextColor = {
                isTextColorSheetVisible = false
                activeTextOverlayId = null
            },
            onCloseTextFont = {
                isTextFontSheetVisible = false
                activeTextOverlayId = null
            },
            onCloseTextAdjust = {
                isTextAdjustSheetVisible = false
                activeTextOverlayId = null
            }
        )

        EditorAuxSheetsHost(
            context = context,
            isPlaying = isPlaying,
            isOverlayAdjustSheetVisible = isOverlayAdjustSheetVisible,
            isAutoCaptionsSheetVisible = isAutoCaptionsSheetVisible,
            isPipMaskSheetVisible = isPipMaskSheetVisible,
            isPipCropSheetVisible = isPipCropSheetVisible,
            isPipCutoutSheetVisible = isPipCutoutSheetVisible,
            isAudioSoundsSheetVisible = isAudioSoundsSheetVisible,
            isAudioEffectsSheetVisible = isAudioEffectsSheetVisible,
            isAudioRecordSheetVisible = isAudioRecordSheetVisible,
            isAudioFadeSheetVisible = isAudioFadeSheetVisible,
            isAudioVolumeSheetVisible = isAudioVolumeSheetVisible,
            isAudioSpeedSheetVisible = isAudioSpeedSheetVisible,
            showCoverDialog = showCoverDialog,
            overlappingConflictItemIds = overlappingConflictItemIds,
            selectedOverlayId = vmUiState?.selectedOverlayId,
            clips = timeline.project.clips,
            filterEffectSheets = filterEffectSheets,
            chromaKeySession = chromaKeySession,
            animationSession = animationSession,
            clipReorderSheet = clipReorderSheet,
            resolvedViewModel = resolvedViewModel,
            snapshotHolder = snapshotHolder,
            playbackController = playbackController,
            previewRenderer = previewRenderer,
            frameDriver = frameDriver,
            galleryCoverPicker = galleryCoverPicker,
            onPlaybackStateChange = onPlaybackStateChange,
            onPlayheadUpdate = onPlayheadUpdate,
            onSeekScrub = onSeekScrub,
            onSelectClip = onSelectClip,
            onDismissOverlayAdjust = { isOverlayAdjustSheetVisible = false },
            onDismissAutoCaptions = { isAutoCaptionsSheetVisible = false },
            onDismissPipMask = { isPipMaskSheetVisible = false },
            onDismissPipCrop = { isPipCropSheetVisible = false },
            onDismissPipCutout = { isPipCutoutSheetVisible = false },
            onDismissConflictDialog = { overlappingConflictItemIds = null },
            onDismissAudioSounds = { isAudioSoundsSheetVisible = false },
            onDismissAudioEffects = { isAudioEffectsSheetVisible = false },
            onDismissAudioRecord = { isAudioRecordSheetVisible = false },
            onDismissAudioFade = { isAudioFadeSheetVisible = false },
            onDismissAudioVolume = { isAudioVolumeSheetVisible = false },
            onDismissAudioSpeed = { isAudioSpeedSheetVisible = false },
            onDismissCoverDialog = { showCoverDialog = false }
        )
    }
}

private enum class EditorToolSheet {
    VOLUME,
    ADJUST,
    BACKGROUND,
    OPACITY,
    PIP_MASK,
    PIP_CROP,
    PIP_CUTOUT_MENU,
    PIP_CHROMA_PREP,
    OVERLAY_ADJUST,
    AUTO_CAPTIONS,
    STICKER_REPLACE,
    AUDIO_SOUNDS,
    AUDIO_EFFECTS,
    AUDIO_RECORD,
    AUDIO_FADE,
    AUDIO_VOLUME,
    AUDIO_SPEED,
    CLIP_CROP,
    TEXT_EDITOR,
    TEXT_FONT,
    TEXT_COLOR,
    TEXT_ADJUST
}

@Composable
private fun EditorBottomToolbarHost(
    context: android.content.Context,
    timeline: ProgramTimeline,
    selectedClipIndex: Int?,
    vmUiState: com.flowcut.app.editor.EditorUiState?,
    resolvedViewModel: EditorViewModel?,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: PlaybackController,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    filterEffectSheets: FilterEffectSheetState,
    chromaKeySession: ChromaKeySessionState,
    animationSession: LayerAnimationSessionState,
    clipCropSheet: ClipCropSheetState,
    isLoaderVisible: Boolean,
    isTextToolbarActive: Boolean,
    isPipCutoutMenuActive: Boolean,
    dismissNonFilterSheets: () -> Unit,
    resolveTextOverlayOrToast: () -> com.flowcut.app.engine.OverlayItem?,
    handleOpenText: () -> Unit,
    handleOpenSticker: () -> Unit,
    handleOpenTrim: () -> Unit,
    handleOpenSpeed: () -> Unit,
    handleSplit: () -> Unit,
    openOverlayPicker: () -> Unit,
    openReplacePicker: () -> Unit,
    openLocalAudioPicker: () -> Unit,
    openExtractVideoPicker: () -> Unit,
    onSplitClick: (() -> Unit)?,
    onRotateClip: (() -> Unit)?,
    onFlipClip: (() -> Unit)?,
    onDeleteClip: (Int) -> Unit,
    onDeselectAll: () -> Unit,
    onPlaybackStateChange: (Boolean) -> Unit,
    onPlayheadUpdate: (Long) -> Unit,
    triggerApplyToAllPill: () -> Unit,
    onSetTextToolbarActive: (Boolean) -> Unit,
    onSetPipCutoutMenuActive: (Boolean) -> Unit,
    onSetStickerReplaceMode: (Boolean) -> Unit,
    onOpenToolSheet: (EditorToolSheet, String?) -> Unit
) {
    val activeOverlayForToolbar = vmUiState?.selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
    val isTextOverlay = activeOverlayForToolbar?.type == com.flowcut.app.engine.LayerType.TEXT
    val isPipActive = vmUiState?.focusMode is com.flowcut.app.ui.timeline.TimelineFocusState.S1_PIP_GROUP ||
        vmUiState?.focusMode is com.flowcut.app.ui.timeline.TimelineFocusState.S2_PIP_ITEM
    val isPipItemSelected = vmUiState?.focusMode is com.flowcut.app.ui.timeline.TimelineFocusState.S2_PIP_ITEM
    val selectedPipItem = if (isPipItemSelected) activeOverlayForToolbar else null
    val isPipVideo = selectedPipItem?.type == com.flowcut.app.engine.LayerType.VIDEO
    val currentPlayheadUs = playbackController.playhead.timeUs
    val canSplitPip = selectedPipItem != null &&
        currentPlayheadUs >= (selectedPipItem.startUs + 200_000L) &&
        currentPlayheadUs <= (selectedPipItem.endUs - 200_000L)

    val isFilterOverlay = activeOverlayForToolbar?.type == com.flowcut.app.engine.LayerType.FILTER
    val isEffectOverlay = activeOverlayForToolbar?.type == com.flowcut.app.engine.LayerType.EFFECT
    val isMosaicOverlay = activeOverlayForToolbar?.type == com.flowcut.app.engine.LayerType.MOSAIC

    val isStickerItem = !isMosaicOverlay && (
        vmUiState?.focusMode is com.flowcut.app.ui.timeline.TimelineFocusState.S3_STICKER_ITEM ||
            activeOverlayForToolbar?.type == com.flowcut.app.engine.LayerType.STICKER
    )
    val selectedStickerItem = if (isStickerItem) activeOverlayForToolbar else null
    val canSplitSticker = selectedStickerItem != null &&
        currentPlayheadUs >= (selectedStickerItem.startUs + 200_000L) &&
        currentPlayheadUs <= (selectedStickerItem.endUs - 200_000L)

    val isPipOverlay = activeOverlayForToolbar?.type == com.flowcut.app.engine.LayerType.IMAGE ||
        activeOverlayForToolbar?.type == com.flowcut.app.engine.LayerType.VIDEO ||
        isPipActive

    val isAudioGroupActive = vmUiState?.focusMode is com.flowcut.app.ui.timeline.TimelineFocusState.S5_AUDIO_GROUP
    val isAudioItemSelected = vmUiState?.focusMode is com.flowcut.app.ui.timeline.TimelineFocusState.S6_AUDIO_ITEM
    val isAudioActive = isAudioGroupActive || isAudioItemSelected
    val selectedAudioItem = if (isAudioItemSelected) activeOverlayForToolbar else null
    val canSplitAudio = selectedAudioItem != null &&
        currentPlayheadUs >= (selectedAudioItem.startUs + 200_000L) &&
        currentPlayheadUs <= (selectedAudioItem.endUs - 200_000L)

    val isOverlaySelectedForToolbar = vmUiState?.selectedOverlayId != null || isPipActive || isAudioActive || isStickerItem || isMosaicOverlay
    val isTextToolbarMode = selectedClipIndex == null && (isTextToolbarActive || (isOverlaySelectedForToolbar && isTextOverlay))

    val pauseIfPlaying: () -> Unit = {
        if (playbackController.playhead.mode == PlayMode.PLAYING) {
            playbackController.pause()
            frameDriver?.wake()
            onPlaybackStateChange(false)
        }
    }

    val openOverlayAnimation: (com.flowcut.app.engine.OverlayItem?) -> Unit = { item ->
        if (item != null) {
            pauseIfPlaying()
            dismissNonFilterSheets()
            filterEffectSheets.dismissAll()
            animationSession.openForOverlay(item)
        }
    }

    Box(modifier = Modifier.fillMaxWidth()) {
        BottomToolbar(
            isClipSelected = selectedClipIndex != null,
            isOverlaySelected = isOverlaySelectedForToolbar,
            isPipOverlaySelected = isPipOverlay,
            isPipActive = isPipActive,
            isPipItemSelected = isPipItemSelected,
            isPipCutoutMenuActive = isPipCutoutMenuActive,
            isPipVideo = isPipVideo,
            canSplitPip = canSplitPip,
            isAudioActive = isAudioActive,
            isAudioItemSelected = isAudioItemSelected,
            canSplitAudio = canSplitAudio,
            isTextOverlaySelected = isTextOverlay,
            isTextToolbarActive = isTextToolbarActive,
            hasTextOverlay = resolvedViewModel?.hasTextOverlay() == true,
            isFilterOverlaySelected = isFilterOverlay,
            isEffectOverlaySelected = isEffectOverlay,
            isMosaicSelected = isMosaicOverlay,
            isStickerSelected = isStickerItem,
            canSplitSticker = canSplitSticker,
            onMosaicClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                openMosaicFromToolbar(
                    state = filterEffectSheets,
                    resolvedViewModel = resolvedViewModel,
                    selectedOverlayId = vmUiState?.selectedOverlayId,
                    playheadUs = playbackController.playhead.timeUs,
                    forceNew = false,
                    onCapReached = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                )
            },
            onAddMosaicClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                openMosaicFromToolbar(
                    state = filterEffectSheets,
                    resolvedViewModel = resolvedViewModel,
                    selectedOverlayId = vmUiState?.selectedOverlayId,
                    playheadUs = playbackController.playhead.timeUs,
                    forceNew = true,
                    onCapReached = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                )
            },
            onEditMosaicClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                val target = activeOverlayForToolbar?.takeIf { it.type == com.flowcut.app.engine.LayerType.MOSAIC }
                    ?: resolvedViewModel?.layerItems?.firstOrNull {
                        it.type == com.flowcut.app.engine.LayerType.MOSAIC &&
                            playbackController.playhead.timeUs in it.startUs..it.endUs
                    }
                if (target != null) {
                    resolvedViewModel?.selectOverlay(target.id)
                    filterEffectSheets.openMosaicEdit(target)
                }
            },
            onAdjustMosaicClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                val target = activeOverlayForToolbar?.takeIf { it.type == com.flowcut.app.engine.LayerType.MOSAIC }
                    ?: resolvedViewModel?.layerItems?.firstOrNull {
                        it.type == com.flowcut.app.engine.LayerType.MOSAIC &&
                            playbackController.playhead.timeUs in it.startUs..it.endUs
                    }
                if (target != null) {
                    resolvedViewModel?.selectOverlay(target.id)
                    filterEffectSheets.openMosaicAdjust(target)
                }
            },
            onAddStickerClick = {
                onSetStickerReplaceMode(false)
                handleOpenSticker()
            },
            onStickerAnimationClick = {
                val item = selectedStickerItem
                    ?: vmUiState?.selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
                openOverlayAnimation(item)
            },
            onStickerAdjustClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.OVERLAY_ADJUST, null)
            },
            onStickerReplaceClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.STICKER_REPLACE, null)
            },
            onPipAdjustClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.OVERLAY_ADJUST, null)
            },
            onCaptionsClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.AUTO_CAPTIONS, null)
            },
            onAddFilterOverlayClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                openFilterFromToolbar(
                    state = filterEffectSheets,
                    resolvedViewModel = resolvedViewModel,
                    selectedOverlayId = vmUiState?.selectedOverlayId,
                    playheadUs = playbackController.playhead.timeUs,
                    forceNewAtPlayhead = true,
                    onCapReached = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                )
            },
            onEditFilterOverlayClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                val target = activeOverlayForToolbar?.takeIf { it.type == com.flowcut.app.engine.LayerType.FILTER }
                    ?: resolvedViewModel?.layerItems?.firstOrNull {
                        it.type == com.flowcut.app.engine.LayerType.FILTER &&
                            playbackController.playhead.timeUs in it.startUs..it.endUs
                    }
                if (target != null) {
                    resolvedViewModel?.selectOverlay(target.id)
                    filterEffectSheets.openFilterEdit(target)
                }
            },
            onAdjustFilterOverlayClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                val target = activeOverlayForToolbar?.takeIf { it.type == com.flowcut.app.engine.LayerType.FILTER }
                    ?: resolvedViewModel?.layerItems?.firstOrNull {
                        it.type == com.flowcut.app.engine.LayerType.FILTER &&
                            playbackController.playhead.timeUs in it.startUs..it.endUs
                    }
                if (target != null) {
                    resolvedViewModel?.selectOverlay(target.id)
                    filterEffectSheets.openFilterAdjust(target)
                }
            },
            onAddEffectOverlayClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                openEffectFromToolbar(
                    state = filterEffectSheets,
                    resolvedViewModel = resolvedViewModel,
                    selectedOverlayId = vmUiState?.selectedOverlayId,
                    playheadUs = playbackController.playhead.timeUs,
                    forceNewAtPlayhead = true,
                    onCapReached = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                )
            },
            onEditEffectOverlayClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                val target = activeOverlayForToolbar?.takeIf { it.type == com.flowcut.app.engine.LayerType.EFFECT }
                    ?: resolvedViewModel?.layerItems?.firstOrNull {
                        it.type == com.flowcut.app.engine.LayerType.EFFECT &&
                            playbackController.playhead.timeUs in it.startUs..it.endUs
                    }
                if (target != null) {
                    resolvedViewModel?.selectOverlay(target.id)
                    filterEffectSheets.openEffectEdit(target)
                }
            },
            onAdjustEffectOverlayClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                val target = activeOverlayForToolbar?.takeIf { it.type == com.flowcut.app.engine.LayerType.EFFECT }
                    ?: resolvedViewModel?.layerItems?.firstOrNull {
                        it.type == com.flowcut.app.engine.LayerType.EFFECT &&
                            playbackController.playhead.timeUs in it.startUs..it.endUs
                    }
                if (target != null) {
                    resolvedViewModel?.selectOverlay(target.id)
                    filterEffectSheets.openEffectAdjust(target)
                }
            },
            onPipCutoutClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.PIP_CUTOUT_MENU, null)
            },
            onClosePipCutoutMenu = {
                onSetPipCutoutMenuActive(false)
            },
            onPipChromaKeyClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.PIP_CHROMA_PREP, null)
                val pipOverlay = vmUiState?.selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
                if (pipOverlay != null) {
                    chromaKeySession.openForPip(pipOverlay)
                }
            },
            onPipMaskClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.PIP_MASK, null)
            },
            onPipCropClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.PIP_CROP, null)
            },
            onAddOverlayClick = openOverlayPicker,
            onAudioClick = {
                val playheadUs = playbackController.playhead.timeUs
                val audioAtPlayhead = resolvedViewModel?.layerItems?.firstOrNull {
                    it.type == com.flowcut.app.engine.LayerType.AUDIO &&
                        playheadUs in it.startUs..it.endUs
                }
                if (audioAtPlayhead != null) {
                    resolvedViewModel?.selectOverlay(audioAtPlayhead.id)
                } else {
                    resolvedViewModel?.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
                }
            },
            onBackToAudioGroup = {
                resolvedViewModel?.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
            },
            onAudioSoundsClick = { onOpenToolSheet(EditorToolSheet.AUDIO_SOUNDS, null) },
            onAudioLocalClick = openLocalAudioPicker,
            onAudioEffectsClick = { onOpenToolSheet(EditorToolSheet.AUDIO_EFFECTS, null) },
            onAudioExtractClick = openExtractVideoPicker,
            onAudioRecordClick = { onOpenToolSheet(EditorToolSheet.AUDIO_RECORD, null) },
            onAudioFadeClick = { onOpenToolSheet(EditorToolSheet.AUDIO_FADE, null) },
            onAudioAnimationClick = {
                val item = selectedAudioItem
                    ?: vmUiState?.selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
                openOverlayAnimation(item)
            },
            onDeleteAudioClick = {
                resolvedViewModel?.deleteSelectedOverlay()
                previewRenderer?.requestRender()
                frameDriver?.wake()
            },
            onSplitClick = onSplitClick ?: {
                if (isTextToolbarMode) {
                    val textItem = resolveTextOverlayOrToast()
                    if (textItem != null) {
                        val playheadUs = playbackController.playhead.timeUs
                        resolvedViewModel?.splitOverlay(textItem.id, playheadUs)
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    }
                } else if (vmUiState?.selectedOverlayId != null) {
                    val playheadUs = playbackController.playhead.timeUs
                    resolvedViewModel?.splitSelectedOverlayAtPlayhead(playheadUs)
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                } else {
                    handleSplit()
                }
                Unit
            },
            onTrimClick = handleOpenTrim,
            onCropClick = {
                if (selectedClipIndex != null && selectedClipIndex in 0 until timeline.project.clips.size) {
                    pauseIfPlaying()
                    onOpenToolSheet(EditorToolSheet.CLIP_CROP, null)
                }
            },
            onVolumeClick = {
                if (isAudioItemSelected || (isPipItemSelected && isPipVideo)) {
                    onOpenToolSheet(EditorToolSheet.AUDIO_VOLUME, null)
                } else {
                    onOpenToolSheet(EditorToolSheet.VOLUME, null)
                }
            },
            onSpeedClick = {
                if (isAudioItemSelected || (isPipItemSelected && isPipVideo)) {
                    onOpenToolSheet(EditorToolSheet.AUDIO_SPEED, null)
                } else {
                    handleOpenSpeed()
                }
            },
            onAdjustClick = {
                pauseIfPlaying()
                if (isTextToolbarMode) {
                    val textItem = resolveTextOverlayOrToast()
                    if (textItem != null) {
                        onOpenToolSheet(EditorToolSheet.TEXT_ADJUST, textItem.id)
                    }
                } else {
                    onOpenToolSheet(EditorToolSheet.ADJUST, null)
                }
            },
            onBackgroundClick = {
                pauseIfPlaying()
                onOpenToolSheet(EditorToolSheet.BACKGROUND, null)
            },
            onChromaKeyClick = {
                val idx = selectedClipIndex
                val clip = idx?.let { timeline.project.clips.getOrNull(it) }
                if (idx != null && clip != null) {
                    pauseIfPlaying()
                    dismissNonFilterSheets()
                    filterEffectSheets.dismissAll()
                    val currentChroma = resolvedViewModel?.getClipChromaKey(clip.id)
                        ?: com.flowcut.app.engine.ClipChromaKey.DEFAULT
                    chromaKeySession.openForMainClip(idx, clip.id, currentChroma)
                }
            },
            onClipAnimationClick = {
                val idx = selectedClipIndex
                val clip = idx?.let { timeline.project.clips.getOrNull(it) }
                if (idx != null && clip != null) {
                    pauseIfPlaying()
                    dismissNonFilterSheets()
                    filterEffectSheets.dismissAll()
                    val main = snapshotHolder.current.main
                    val clipStartUs = if (idx in 0 until main.n) msToUs(main.startMs[idx]) else 0L
                    val clipDurUs = if (idx in 0 until main.n) {
                        msToUs((main.endMs[idx] - main.startMs[idx]).coerceAtLeast(1L))
                    } else {
                        msToUs(clip.durationMs.coerceAtLeast(100L))
                    }
                    val currentAnim = resolvedViewModel?.getClipAnimation(clip.id)
                        ?: com.flowcut.app.engine.ClipAnimation.DEFAULT
                    animationSession.openForMainClip(idx, clip.id, clipStartUs, clipDurUs, currentAnim)
                }
            },
            onRotateClick = onRotateClip ?: {
                if (vmUiState?.selectedOverlayId != null) {
                    resolvedViewModel?.rotateSelectedOverlay(playbackController.playhead.timeUs)
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                } else {
                    resolvedViewModel?.rotateSelectedClip()
                    if (USE_NEW_CORE) {
                        resolvedViewModel?.let { vm ->
                            snapshotHolder.current = vm.getSnapshot()
                        }
                    }
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                    triggerApplyToAllPill()
                }
                Unit
            },
            onFlipClick = onFlipClip ?: {
                if (vmUiState?.selectedOverlayId != null) {
                    resolvedViewModel?.flipSelectedOverlay()
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                } else {
                    resolvedViewModel?.flipSelectedClip()
                    if (USE_NEW_CORE) {
                        resolvedViewModel?.let { vm ->
                            snapshotHolder.current = vm.getSnapshot()
                        }
                    }
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                    triggerApplyToAllPill()
                }
                Unit
            },
            onOpacityClick = {
                pauseIfPlaying()
                if (isTextToolbarMode) {
                    val textItem = resolveTextOverlayOrToast()
                    if (textItem != null) {
                        onOpenToolSheet(EditorToolSheet.TEXT_ADJUST, textItem.id)
                    }
                } else {
                    onOpenToolSheet(EditorToolSheet.OPACITY, null)
                }
            },
            onCopyClick = {
                if (isTextToolbarMode) {
                    val textItem = resolveTextOverlayOrToast()
                    if (textItem != null) {
                        resolvedViewModel?.copySelectedOverlay()
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    }
                } else if (vmUiState?.selectedOverlayId != null) {
                    resolvedViewModel?.copySelectedOverlay()
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                } else if (selectedClipIndex != null) {
                    val result = resolvedViewModel?.duplicateClip(selectedClipIndex)
                    if (result != null) {
                        if (USE_NEW_CORE) {
                            snapshotHolder.current = result.newSnapshot
                        }
                        playbackController.seekTo(msToUs(result.newStartMs))
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    }
                }
            },
            onReplaceClick = {
                if (selectedClipIndex != null) {
                    openReplacePicker()
                }
            },
            onFreezeClick = {
                if (selectedClipIndex != null) {
                    val playheadUs = playbackController.playhead.timeUs
                    val result = resolvedViewModel?.freezeSelectedClip(playheadUs)
                    if (result != null) {
                        if (USE_NEW_CORE) {
                            snapshotHolder.current = result.newSnapshot
                        }
                        playbackController.seekTo(msToUs(result.freezeStartMs))
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    }
                }
            },
            onDeleteClipClick = if (isTextToolbarMode) {
                {
                    val textItem = resolveTextOverlayOrToast()
                    if (textItem != null) {
                        resolvedViewModel?.removeLayerItem(textItem.id)
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    }
                }
            } else if (vmUiState?.selectedOverlayId != null) {
                {
                    resolvedViewModel?.deleteSelectedOverlay()
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                }
            } else selectedClipIndex?.let { k ->
                {
                    onDeleteClip(k)
                    if (USE_NEW_CORE) {
                        resolvedViewModel?.let { vm ->
                            val newSnap = vm.getSnapshot()
                            snapshotHolder.current = newSnap
                            val maxUs = msToUs(newSnap.totalMs).coerceAtLeast(0L)
                            val clampedUs = playbackController.playhead.timeUs.coerceIn(0L, maxUs)
                            if (clampedUs != playbackController.playhead.timeUs) {
                                playbackController.seekTo(clampedUs)
                                onPlayheadUpdate(usToMs(clampedUs))
                            }
                            previewRenderer?.requestAccurateSeek()
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                        }
                    }
                }
            },
            onClearSelection = {
                onSetTextToolbarActive(false)
                resolvedViewModel?.setFocusMode(TimelineFocusState.S0_NONE)
                onDeselectAll()
            },
            onLockedItemClick = {
                Toast.makeText(context, "Coming soon", Toast.LENGTH_SHORT).show()
            },
            onTextClick = {
                val playheadUs = playbackController.playhead.timeUs
                val textAtPlayhead = resolvedViewModel?.findTextOverlayAtPlayhead(playheadUs)
                if (textAtPlayhead == null) {
                    handleOpenText()
                } else {
                    resolvedViewModel.selectOverlay(textAtPlayhead.id)
                    onSetTextToolbarActive(true)
                }
            },
            onAddTextClick = handleOpenText,
            onStickerClick = handleOpenSticker,
            onImageClick = openOverlayPicker,
            onOverlayClick = openOverlayPicker,
            onEditTextOverlayClick = {
                val textItem = resolveTextOverlayOrToast()
                if (textItem != null) {
                    pauseIfPlaying()
                    onOpenToolSheet(EditorToolSheet.TEXT_EDITOR, textItem.id)
                }
            },
            onFontClick = {
                val textItem = resolveTextOverlayOrToast()
                if (textItem != null) {
                    pauseIfPlaying()
                    onOpenToolSheet(EditorToolSheet.TEXT_FONT, textItem.id)
                }
            },
            onColorClick = {
                val textItem = resolveTextOverlayOrToast()
                if (textItem != null) {
                    pauseIfPlaying()
                    onOpenToolSheet(EditorToolSheet.TEXT_COLOR, textItem.id)
                }
            },
            onAnimationClick = {
                val targetItem = when {
                    isPipItemSelected -> selectedPipItem
                    isTextToolbarMode -> resolveTextOverlayOrToast()
                    else -> vmUiState?.selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
                }
                openOverlayAnimation(targetItem)
            },
            onFilterEffectAnimationClick = {
                val targetItem = vmUiState?.selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
                openOverlayAnimation(targetItem)
            },
            onMosaicAnimationClick = {
                val targetItem = vmUiState?.selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
                openOverlayAnimation(targetItem)
            },
            onFilterClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                openFilterFromToolbar(
                    state = filterEffectSheets,
                    resolvedViewModel = resolvedViewModel,
                    selectedOverlayId = vmUiState?.selectedOverlayId,
                    playheadUs = playbackController.playhead.timeUs,
                    forceNewAtPlayhead = false,
                    onCapReached = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                )
            },
            onEffectClick = {
                pauseIfPlaying()
                dismissNonFilterSheets()
                openEffectFromToolbar(
                    state = filterEffectSheets,
                    resolvedViewModel = resolvedViewModel,
                    selectedOverlayId = vmUiState?.selectedOverlayId,
                    playheadUs = playbackController.playhead.timeUs,
                    forceNewAtPlayhead = false,
                    onCapReached = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                )
            }
        )
        TouchBlocker(blocked = isLoaderVisible, modifier = Modifier.matchParentSize())
    }
}

@Composable
private fun EditorEngineSideEffects(
    coreProject: com.flowcut.app.core.model.Project,
    isPlaying: Boolean,
    currentMs: Long,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: PlaybackController,
    audioEngine: com.flowcut.app.audio.AudioEngine?,
    audioContributor: com.flowcut.app.audio.ClipAudioContributor?,
    frameDriver: FrameDriver?,
    previewRenderer: PreviewRenderer?,
    previewLoadingCoordinator: com.flowcut.app.engine.PreviewLoadingCoordinator,
    displayedMs: androidx.compose.runtime.MutableLongState,
    coroutineScope: kotlinx.coroutines.CoroutineScope,
    onPlaybackStateChangeState: androidx.compose.runtime.State<(Boolean) -> Unit>,
    onPlayheadUpdateState: androidx.compose.runtime.State<(Long) -> Unit>,
    onCancelPlayPrep: () -> Unit = {},
    useNativePreviewEngine: Boolean = false,
    nativePreviewController: com.flowcut.app.engine.nativeengine.NativePreviewController? = null
) {
    LaunchedEffect(coreProject, useNativePreviewEngine, previewRenderer, frameDriver) {
        com.flowcut.app.engine.perf.PreviewEventLog.log(com.flowcut.app.engine.perf.PreviewEventType.SEEK_ENTER, reason = "coreProject_edit")
        snapshotHolder.current = TimelineSnapshot(System.nanoTime(), coreProject)
        if (!useNativePreviewEngine) {
            previewRenderer?.requestRender(com.flowcut.app.engine.RenderRequestCaller.LAUNCHED_EFFECT_PROJECT)
            frameDriver?.wake()
        }
    }

    EditorLifecycleEffect(
        playbackController = playbackController,
        audioEngine = audioEngine,
        frameDriver = frameDriver,
        previewRenderer = previewRenderer,
        previewLoadingCoordinator = previewLoadingCoordinator,
        snapshotHolder = snapshotHolder,
        displayedMs = displayedMs,
        vmPlayheadMs = currentMs,
        coroutineScope = coroutineScope,
        onPlaybackStateChangeState = onPlaybackStateChangeState,
        onPlayheadUpdateState = onPlayheadUpdateState,
        onCancelPlayPrep = onCancelPlayPrep,
        useNativePreviewEngine = useNativePreviewEngine,
        nativePreviewController = nativePreviewController
    )

    DisposableEffect(frameDriver, previewRenderer, audioEngine, audioContributor, playbackController) {
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        audioEngine?.onAudioFocusLost = {
            val pauseAction = {
                if (playbackController.playhead.mode == PlayMode.PLAYING) {
                    playbackController.pause()
                    onPlaybackStateChangeState.value.invoke(false)
                }
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                pauseAction()
            } else {
                mainHandler.post(pauseAction)
            }
        }
        if (!useNativePreviewEngine) {
            previewRenderer?.startPrefetch(coroutineScope)
        }
        onDispose {
            onCancelPlayPrep()
            com.flowcut.app.shared.BackgroundWorkGate.setInteractiveActive(false)
            audioEngine?.onAudioFocusLost = null
            frameDriver?.stop()
            previewRenderer?.release()
            audioEngine?.release()
            audioContributor?.release()
        }
    }

    LaunchedEffect(previewRenderer, useNativePreviewEngine) {
        val renderer = previewRenderer ?: return@LaunchedEffect
        if (useNativePreviewEngine) return@LaunchedEffect
        if (snapshotHolder.current.project.clips.isNotEmpty() && !renderer.isFirstFrameLatched) {
            com.flowcut.app.shared.BackgroundWorkGate.setInteractiveActive(true)
            try {
                var waitedMs = 0L
                while (snapshotHolder.current.project.clips.isNotEmpty() &&
                    !renderer.isFirstFrameLatched &&
                    waitedMs < 1200L
                ) {
                    delay(50L)
                    waitedMs += 50L
                }
            } finally {
                val modeNow = playbackController.playhead.mode
                val trimInteractiveActive = renderer.trimPreviewTimeUs >= 0L &&
                    renderer.trimPreviewMode != PlayMode.PAUSED
                if (modeNow == PlayMode.PAUSED && !trimInteractiveActive) {
                    com.flowcut.app.shared.BackgroundWorkGate.setInteractiveActive(false)
                }
            }
        }
    }

    LaunchedEffect(isPlaying, useNativePreviewEngine, frameDriver) {
        if (useNativePreviewEngine) return@LaunchedEffect
        if (isPlaying) {
            if (playbackController.playhead.mode != PlayMode.PLAYING) {
                playbackController.play()
                frameDriver?.wake()
            }
        } else {
            if (playbackController.playhead.mode == PlayMode.PLAYING) {
                playbackController.pause()
                frameDriver?.wake()
            }
        }
    }
}

@Composable
private fun EditorTransportAndTimelineSection(
    context: android.content.Context,
    timeline: ProgramTimeline,
    currentMs: Long,
    selectedClipIndex: Int?,
    selectedJunctionIndex: Int?,
    vmUiState: com.flowcut.app.editor.EditorUiState?,
    resolvedViewModel: EditorViewModel?,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: PlaybackController,
    zoomState: TimelineZoomState,
    frameTick: androidx.compose.runtime.MutableLongState,
    displayedMs: androidx.compose.runtime.MutableLongState,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    onWakeNativeTicker: () -> Unit = {},
    previewLoadingCoordinator: com.flowcut.app.engine.PreviewLoadingCoordinator,
    localLoadingManager: com.flowcut.app.editor.LoadingStateManager,
    density: Float,
    canUndo: Boolean,
    canRedo: Boolean,
    isPlaying: Boolean,
    isLoaderVisible: Boolean,
    isTimelineScrolling: Boolean,
    isMainTrackMuted: Boolean,
    customCoverBitmap: androidx.compose.ui.graphics.ImageBitmap?,
    editorImeInsets: WindowInsets,
    localDensityForSheets: androidx.compose.ui.unit.Density,
    hapticFeedback: androidx.compose.ui.hapticfeedback.HapticFeedback,
    onUndoClick: () -> Unit,
    onRedoClick: () -> Unit,
    onPlayPauseClick: () -> Unit,
    onHandlePlayPauseRequest: () -> Unit,
    onCancelPlayPrep: () -> Unit,
    onScrubPrewarm: (Long) -> Unit,
    onPlaybackStateChange: (Boolean) -> Unit,
    onSeekScrub: (Long) -> Unit,
    onSelectClip: (Int) -> Unit,
    onDeleteClip: (Int) -> Unit,
    onSelectJunction: (Int) -> Unit,
    onDeselectAll: () -> Unit,
    onApplyTransition: (TransitionType) -> Unit,
    onAddClipsClick: () -> Unit,
    onCommitTrim: (Int, Long, Long, Long) -> Unit,
    onSetPlayPauseBounds: (androidx.compose.ui.geometry.Rect) -> Unit,
    onPositionTimeline: (androidx.compose.ui.geometry.Rect) -> Unit,
    onScrollingStateChanged: (Boolean) -> Unit,
    onOpenCoverDialog: () -> Unit,
    onSetOverlappingConflictItemIds: (List<String>?) -> Unit,
    onLongPressClip: (Int) -> Unit
) {
    val currentFocus = vmUiState?.focusMode ?: TimelineFocusState.S0_NONE
    val selection = remember(selectedClipIndex, selectedJunctionIndex, vmUiState?.selectedOverlayId) {
        selectedClipIndex?.let { TimelineSelection.ClipSelected(it) }
            ?: selectedJunctionIndex?.let { TimelineSelection.JunctionSelected(it) }
            ?: vmUiState?.selectedOverlayId?.let { TimelineSelection.OverlaySelected(it) }
            ?: TimelineSelection.None
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                if (editorImeInsets.getBottom(localDensityForSheets) <= 0) {
                    val bounds = coords.boundsInRoot()
                    EditorSheetMetricsHost.updateControlBar(
                        bottomPx = bounds.bottom,
                        topPx = bounds.top
                    )
                }
            }
    ) {
        TransportControlsRow(
            vmUiState = vmUiState,
            resolvedViewModel = resolvedViewModel,
            selection = selection,
            currentFocus = currentFocus,
            frameTick = frameTick,
            displayedMs = displayedMs,
            playbackController = playbackController,
            previewRenderer = previewRenderer,
            frameDriver = frameDriver,
            density = density,
            canUndo = canUndo,
            canRedo = canRedo,
            onUndoClick = onUndoClick,
            onRedoClick = onRedoClick,
            timelineTotalMs = timeline.total,
            isPlaying = isPlaying,
            onPlayPauseClick = onPlayPauseClick,
            onHandlePlayPauseRequest = onHandlePlayPauseRequest,
            onCancelPlayPrep = onCancelPlayPrep,
            onScrubPrewarm = onScrubPrewarm,
            onPlaybackStateChange = onPlaybackStateChange,
            onSeekScrub = onSeekScrub,
            snapshotHolder = snapshotHolder,
            previewLoadingCoordinator = previewLoadingCoordinator,
            localLoadingManager = localLoadingManager,
            isTimelineScrolling = isTimelineScrolling,
            onSetPlayPauseBounds = onSetPlayPauseBounds
        )
        TouchBlocker(blocked = isLoaderVisible, modifier = Modifier.matchParentSize())
    }

    Spacer(modifier = Modifier.height(3.dp))

    if (USE_NEW_CORE) {
        val noopBool = remember { { _: Boolean -> } }
        EditorTimelineCanvasHost(
            snapshotHolder = snapshotHolder,
            playbackController = playbackController,
            zoomState = zoomState,
            frameTick = frameTick,
            selection = selection,
            currentFocus = currentFocus,
            layerItems = resolvedViewModel?.layerItems ?: emptyList(),
            isLoaderActive = isLoaderVisible,
            customCoverBitmap = customCoverBitmap,
            selectedClipIndex = selectedClipIndex,
            timelineTransitions = timeline.project.transitions,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            frameDriver = frameDriver,
            onWakeNativeTicker = onWakeNativeTicker,
            isMainTrackMuted = isMainTrackMuted,
            onPositionTimeline = onPositionTimeline,
            onScrollingStateChanged = onScrollingStateChanged,
            onThumbnailGeneratingChanged = noopBool,
            onWaveformGeneratingChanged = noopBool,
            onSelectClip = onSelectClip,
            onSelectJunction = onSelectJunction,
            onDeselectAll = onDeselectAll,
            onApplyTransition = onApplyTransition,
            onAddClipsClick = onAddClipsClick,
            onCommitTrim = onCommitTrim,
            onOpenCoverDialog = onOpenCoverDialog,
            onSetOverlappingConflictItemIds = onSetOverlappingConflictItemIds,
            onLongPressClip = onLongPressClip
        )
    } else {
        TimelineBlock(
            timeline = timeline,
            currentMs = currentMs,
            selectedClipIndex = selectedClipIndex,
            selectedJunctionIndex = selectedJunctionIndex,
            onSelectClip = onSelectClip,
            onDeleteClip = onDeleteClip,
            onSelectJunction = onSelectJunction,
            onOpenDurationSheet = {
                selectedJunctionIndex?.let { j ->
                    val currentT = timeline.project.transitions.getOrNull(j)
                    if (currentT != null && currentT.type != TransitionType.NONE) {
                        onApplyTransition(currentT.type)
                    }
                }
            },
            onDeselectAll = onDeselectAll,
            onScrub = onSeekScrub,
            onAddClipsClick = onAddClipsClick,
            onAudioTrackClick = {
                Toast.makeText(context, "Coming soon", Toast.LENGTH_SHORT).show()
            }
        )
    }
}

@Composable
private fun EditorPrimarySheetsHost(
    selectedClipIndex: Int?,
    selectedJunctionIndex: Int?,
    selectedOverlayId: String?,
    activeRatioMode: AspectRatioMode,
    currentProject: com.flowcut.app.model.Project,
    timeline: ProgramTimeline,
    exportSheetVisible: Boolean,
    isTrimSheetVisible: Boolean,
    trimTargetClipIndex: Int,
    isVolumeSheetVisible: Boolean,
    isSpeedSheetVisible: Boolean,
    isAdjustSheetVisible: Boolean,
    isBackgroundSheetVisible: Boolean,
    isOpacitySheetVisible: Boolean,
    isAspectRatioSheetVisible: Boolean,
    isTextSheetVisible: Boolean,
    editingTextOverlayId: String?,
    isNewTextOverlay: Boolean,
    isStickerSheetVisible: Boolean,
    isStickerReplaceMode: Boolean,
    isTextColorSheetVisible: Boolean,
    isTextFontSheetVisible: Boolean,
    isTextAdjustSheetVisible: Boolean,
    activeTextOverlayId: String?,
    customFontPaths: List<String>,
    clipCropSheet: ClipCropSheetState,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: PlaybackController,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    resolvedViewModel: EditorViewModel?,
    coroutineScope: kotlinx.coroutines.CoroutineScope,
    fontPickerLauncher: androidx.activity.compose.ManagedActivityResultLauncher<Array<String>, android.net.Uri?>,
    onStartExport: () -> Unit,
    onCloseExportSheet: () -> Unit,
    onDeselectAll: () -> Unit,
    onCommitTrim: (Int, Long, Long, Long) -> Unit,
    onPlayheadUpdate: (Long) -> Unit,
    applyToAllState: UniversalApplyToAllState,
    onTriggerApplyToAll: (ApplyToAllRequest) -> Unit,
    onAppliedToAllExternally: (ApplyToAllRequest, UniversalApplyToAllSnapshot?) -> Unit,
    onCancelApplyToAll: (ApplyToAllOperation) -> Unit,
    onDismissTrim: () -> Unit,
    onDismissVolume: () -> Unit,
    onDismissSpeed: () -> Unit,
    onDismissAdjust: () -> Unit,
    onDismissBackground: () -> Unit,
    onDismissOpacity: () -> Unit,
    onDismissAspectRatio: () -> Unit,
    onCloseTextEditor: () -> Unit,
    onCloseStickerPicker: () -> Unit,
    onCloseTextColor: () -> Unit,
    onCloseTextFont: () -> Unit,
    onCloseTextAdjust: () -> Unit
) {
    TransitionSheetHost(
        selectedJunctionIndex = selectedJunctionIndex,
        resolvedViewModel = resolvedViewModel,
        snapshotHolder = snapshotHolder,
        playbackController = playbackController,
        frameDriver = frameDriver,
        previewRenderer = previewRenderer,
        coroutineScope = coroutineScope,
        applyToAllState = applyToAllState,
        onTriggerApplyToAll = onTriggerApplyToAll,
        onAppliedToAllExternally = onAppliedToAllExternally,
        onCancelApplyToAll = onCancelApplyToAll,
        onDeselectAll = onDeselectAll
    )

    ExportConfigSheetHost(
        exportSheetVisible = exportSheetVisible,
        resolvedViewModel = resolvedViewModel,
        timelineTotal = timeline.total,
        onStartExport = onStartExport,
        onCloseExportSheet = onCloseExportSheet
    )

    ClipActionSheetsHost(
        isTrimSheetVisible = isTrimSheetVisible,
        trimTargetClipIndex = trimTargetClipIndex,
        isVolumeSheetVisible = isVolumeSheetVisible,
        isSpeedSheetVisible = isSpeedSheetVisible,
        isAdjustSheetVisible = isAdjustSheetVisible,
        isBackgroundSheetVisible = isBackgroundSheetVisible,
        isOpacitySheetVisible = isOpacitySheetVisible,
        selectedClipIndex = selectedClipIndex,
        currentProject = currentProject,
        snapshotHolder = snapshotHolder,
        playbackController = playbackController,
        previewRenderer = previewRenderer,
        frameDriver = frameDriver,
        resolvedViewModel = resolvedViewModel,
        onCommitTrim = onCommitTrim,
        onPlayheadUpdate = onPlayheadUpdate,
        applyToAllState = applyToAllState,
        onTriggerApplyToAll = onTriggerApplyToAll,
        onAppliedToAllExternally = onAppliedToAllExternally,
        onCancelApplyToAll = onCancelApplyToAll,
        onDismissTrim = onDismissTrim,
        onDismissVolume = onDismissVolume,
        onDismissSpeed = onDismissSpeed,
        onDismissAdjust = onDismissAdjust,
        onDismissBackground = onDismissBackground,
        onDismissOpacity = onDismissOpacity
    )

    OverlayOpacitySheetHost(
        isOpacitySheetVisible = isOpacitySheetVisible,
        selectedClipIndex = selectedClipIndex,
        selectedOverlayId = selectedOverlayId,
        playheadUs = playbackController.playhead.timeUs,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() },
        onDismiss = onDismissOpacity
    )

    AspectRatioSheetHost(
        isVisible = isAspectRatioSheetVisible,
        activeRatioMode = activeRatioMode,
        timeline = timeline,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() },
        onDismiss = onDismissAspectRatio
    )

    ClipCropSheetHost(
        state = clipCropSheet,
        selectedClipIndex = selectedClipIndex,
        timeline = timeline,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        snapshotHolder = snapshotHolder,
        useNewCore = USE_NEW_CORE,
        onWakeFrameDriver = { frameDriver?.wake() },
        onCropCommitted = {
            val clipIdx = selectedClipIndex
            val clipId = clipIdx?.let { currentProject.clips.getOrNull(it)?.id }
            if (clipIdx != null && clipId != null) {
                onTriggerApplyToAll(
                    ApplyToAllRequest(
                        operation = ApplyToAllOperation.CROP,
                        sourceClipId = clipId,
                        sourceClipIndex = clipIdx
                    )
                )
            }
        }
    )

    TextAndStickerSheetsHost(
        isTextSheetVisible = isTextSheetVisible,
        editingTextOverlayId = editingTextOverlayId,
        isNewTextOverlay = isNewTextOverlay,
        isStickerSheetVisible = isStickerSheetVisible,
        isStickerReplaceMode = isStickerReplaceMode,
        isTextColorSheetVisible = isTextColorSheetVisible,
        isTextFontSheetVisible = isTextFontSheetVisible,
        isTextAdjustSheetVisible = isTextAdjustSheetVisible,
        activeTextOverlayId = activeTextOverlayId,
        customFontPaths = customFontPaths,
        playheadUs = playbackController.playhead.timeUs,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() },
        onCloseTextEditor = onCloseTextEditor,
        onCloseStickerPicker = onCloseStickerPicker,
        onCloseTextColor = onCloseTextColor,
        onCloseTextFont = onCloseTextFont,
        onPickCustomFont = {
            fontPickerLauncher.launch(arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf", "*/*"))
        },
        onCloseTextAdjust = onCloseTextAdjust
    )
}

@Composable
private fun EditorAuxSheetsHost(
    context: android.content.Context,
    isPlaying: Boolean,
    isOverlayAdjustSheetVisible: Boolean,
    isAutoCaptionsSheetVisible: Boolean,
    isPipMaskSheetVisible: Boolean,
    isPipCropSheetVisible: Boolean,
    isPipCutoutSheetVisible: Boolean,
    isAudioSoundsSheetVisible: Boolean,
    isAudioEffectsSheetVisible: Boolean,
    isAudioRecordSheetVisible: Boolean,
    isAudioFadeSheetVisible: Boolean,
    isAudioVolumeSheetVisible: Boolean,
    isAudioSpeedSheetVisible: Boolean,
    showCoverDialog: Boolean,
    overlappingConflictItemIds: List<String>?,
    selectedOverlayId: String?,
    clips: List<com.flowcut.app.model.Clip>,
    filterEffectSheets: FilterEffectSheetState,
    chromaKeySession: ChromaKeySessionState,
    animationSession: LayerAnimationSessionState,
    clipReorderSheet: ClipReorderSheetState,
    resolvedViewModel: EditorViewModel?,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: PlaybackController,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    galleryCoverPicker: androidx.activity.compose.ManagedActivityResultLauncher<androidx.activity.result.PickVisualMediaRequest, android.net.Uri?>,
    onPlaybackStateChange: (Boolean) -> Unit,
    onPlayheadUpdate: (Long) -> Unit,
    onSeekScrub: (Long) -> Unit,
    onSelectClip: (Int) -> Unit,
    onDismissOverlayAdjust: () -> Unit,
    onDismissAutoCaptions: () -> Unit,
    onDismissPipMask: () -> Unit,
    onDismissPipCrop: () -> Unit,
    onDismissPipCutout: () -> Unit,
    onDismissConflictDialog: () -> Unit,
    onDismissAudioSounds: () -> Unit,
    onDismissAudioEffects: () -> Unit,
    onDismissAudioRecord: () -> Unit,
    onDismissAudioFade: () -> Unit,
    onDismissAudioVolume: () -> Unit,
    onDismissAudioSpeed: () -> Unit,
    onDismissCoverDialog: () -> Unit
) {
    // Phase 8 Sheets: Overlay Adjust (Opacity/Brightness/Contrast/Saturation) & Auto-Captions
    Phase8SheetsHost(
        isOverlayAdjustVisible = isOverlayAdjustSheetVisible,
        isAutoCaptionsVisible = isAutoCaptionsSheetVisible,
        selectedOverlayId = selectedOverlayId,
        playheadUs = playbackController.playhead.timeUs,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() },
        onDismissOverlayAdjust = onDismissOverlayAdjust,
        onDismissAutoCaptions = onDismissAutoCaptions
    )

    // Filter, Effect, and Mosaic Picker + Intensity Adjustment BottomSheets
    FilterAndEffectSheetsHost(
        state = filterEffectSheets,
        playheadUs = playbackController.playhead.timeUs,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() }
    )

    // PIP Advanced GPU Tools BottomSheets (Mask, Crop, Cutout)
    PipAdvancedSheetsHost(
        isMaskVisible = isPipMaskSheetVisible,
        isCropVisible = isPipCropSheetVisible,
        isCutoutVisible = isPipCutoutSheetVisible,
        selectedOverlayId = selectedOverlayId,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() },
        onDismissMask = onDismissPipMask,
        onDismissCrop = onDismissPipCrop,
        onDismissCutout = onDismissPipCutout
    )

    // Unified Chroma Key BottomSheet (shared identically by Main Clip & PIP layers)
    ChromaKeySheetHost(
        state = chromaKeySession,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() }
    )

    // Unified Animation BottomSheet (Main Video, Text/Pin, Sticker, PIP, Mosaic, Filter/Effect, Music/Audio)
    LayerAnimationSheetHost(
        state = animationSession,
        isPlaying = isPlaying,
        playbackController = playbackController,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() },
        onPlaybackStateChange = onPlaybackStateChange,
        onPlayheadUpdate = onPlayheadUpdate
    )

    // Main Clip Reorder BottomSheet (long-press drag & drop)
    ClipReorderSheetHost(
        state = clipReorderSheet,
        clips = clips,
        resolvedViewModel = resolvedViewModel,
        snapshotHolder = snapshotHolder,
        playbackController = playbackController,
        previewRenderer = previewRenderer,
        onWakeFrameDriver = { frameDriver?.wake() },
        onSeek = onSeekScrub,
        onSelectClip = onSelectClip
    )

    // Overlapping Layer Conflict Picker Dialog
    OverlappingLayerConflictDialog(
        conflictItemIds = overlappingConflictItemIds,
        allLayers = resolvedViewModel?.layerItems ?: emptyList(),
        selectedOverlayId = selectedOverlayId,
        onSelectOverlay = { id ->
            resolvedViewModel?.selectOverlay(id)
            onDismissConflictDialog()
        },
        onDismiss = onDismissConflictDialog
    )

    // Audio BottomSheets (Phase C: 4-Row Audio System)
    val currentAudioItem = selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }

    AudioCreationSheetsHost(
        context = context,
        isSoundsVisible = isAudioSoundsSheetVisible,
        isEffectsVisible = isAudioEffectsSheetVisible,
        isRecordVisible = isAudioRecordSheetVisible,
        playbackController = playbackController,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        frameDriver = frameDriver,
        onDismissSounds = onDismissAudioSounds,
        onDismissEffects = onDismissAudioEffects,
        onDismissRecord = onDismissAudioRecord
    )

    AudioAdjustmentSheetsHost(
        isFadeVisible = isAudioFadeSheetVisible,
        isVolumeVisible = isAudioVolumeSheetVisible,
        isSpeedVisible = isAudioSpeedSheetVisible,
        currentAudioItem = currentAudioItem,
        resolvedViewModel = resolvedViewModel,
        previewRenderer = previewRenderer,
        frameDriver = frameDriver,
        onDismissFade = onDismissAudioFade,
        onDismissVolume = onDismissAudioVolume,
        onDismissSpeed = onDismissAudioSpeed
    )

    if (showCoverDialog) {
        CoverSelectionDialogHost(
            context = context,
            playbackController = playbackController,
            resolvedViewModel = resolvedViewModel,
            galleryCoverPicker = galleryCoverPicker,
            onDismiss = onDismissCoverDialog
        )
    }
}

@Composable
private fun EditorPreviewSection(
    hasClips: Boolean,
    selectedTransitionName: String?,
    onAddClipsClick: () -> Unit,
    glSurfaceView: android.view.View?,
    targetCanvasAspect: Float,
    currentRatioLabel: String,
    openAspectRatioSheet: () -> Unit,
    clips: List<com.flowcut.app.model.Clip>,
    currentLoadingMessage: String,
    isLoaderVisible: Boolean,
    selectedClipIndex: Int?,
    vmUiState: com.flowcut.app.editor.EditorUiState?,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    playbackController: PlaybackController,
    frameDriver: FrameDriver?,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    frameTick: androidx.compose.runtime.MutableLongState,
    density: Float,
    clipCropSheet: ClipCropSheetState,
    chromaKeySession: ChromaKeySessionState,
    applyToAllState: UniversalApplyToAllState,
    accentColor: Color,
    triggerApplyToAllPill: () -> Unit,
    onToggleApplyToAll: () -> Unit,
    isTextToolbarActive: Boolean,
    onDeselectPreviewOverlay: () -> Unit,
    onDeleteOverlayFromPreview: () -> Unit,
    onEditTextOverlayFromPreview: (String) -> Unit,
    onDuplicateOverlayFromPreview: () -> Unit,
    modifier: Modifier = Modifier,
    isFirstFrameLatchedOverride: Boolean? = null,
    showNativePerfHud: Boolean = false,
    nativeSessionHandle: Long = 0L
) {
    Box(
        modifier = modifier.background(Color(0xFF0E0F13))
    ) {
        PreviewBox(
            hasClips = hasClips,
            selectedTransitionName = selectedTransitionName,
            onAddVideoClick = onAddClipsClick,
            glSurfaceView = glSurfaceView,
            targetCanvasAspect = targetCanvasAspect,
            aspectRatioLabel = currentRatioLabel,
            onRatioClick = openAspectRatioSheet,
            modifier = Modifier.fillMaxSize()
        )

        // Instant thumbnail placeholder ONLY on initial cold launch before first GL frame ever latches
        FirstClipThumbnailOverlay(
            isFirstFrameLatched = isFirstFrameLatchedOverride ?: (previewRenderer?.hasEverLatchedPreviewFrame == true || previewRenderer?.isFirstFrameLatched == true),
            clips = clips,
            targetCanvasAspect = targetCanvasAspect
        )

        // Android Default Native Loader (CircularProgressIndicator + "Processing...")
        FlowCutLoadingIndicator(
            modifier = Modifier.align(Alignment.Center),
            message = currentLoadingMessage,
            isVisible = isLoaderVisible
        )

        val activeOverlayId = vmUiState?.selectedOverlayId
        val activeOverlay = if (activeOverlayId != null) resolvedViewModel?.getOverlayItem(activeOverlayId) else null

        // Isolated in child Composable so crossing overlay [startUs, endUs) boundaries during
        // timeline scrolling never recomposes EditorPreviewSection or PreviewBox.
        PreviewSpatialOverlayLayer(
            hasClips = hasClips,
            selectedClipIndex = selectedClipIndex,
            activeOverlayId = activeOverlayId,
            activeOverlay = activeOverlay,
            clipCropVisible = clipCropSheet.isVisible,
            chromaKeyVisible = chromaKeySession.isVisible,
            targetCanvasAspect = targetCanvasAspect,
            density = density,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            frameDriver = frameDriver,
            playbackController = playbackController,
            frameTick = frameTick,
            isTextToolbarActive = isTextToolbarActive,
            onDeselectPreviewOverlay = onDeselectPreviewOverlay,
            onDeleteOverlayFromPreview = onDeleteOverlayFromPreview,
            onEditTextOverlayFromPreview = onEditTextOverlayFromPreview,
            onDuplicateOverlayFromPreview = onDuplicateOverlayFromPreview,
            modifier = Modifier.fillMaxSize()
        )

        // On-Preview Free Transform Gestures overlay when a clip is selected (disabled while Crop or Chroma Key tool is open)
        if (hasClips && selectedClipIndex != null && !clipCropSheet.isVisible && !chromaKeySession.isVisible) {
            val activeClip = vmUiState?.project?.clips?.getOrNull(selectedClipIndex)
            val activeClipId = activeClip?.id
            if (activeClipId != null) {
                PreviewClipTransformOverlay(
                    activeClipId = activeClipId,
                    activeClip = activeClip,
                    selectedClipIndex = selectedClipIndex,
                    resolvedViewModel = resolvedViewModel,
                    previewRenderer = previewRenderer,
                    frameDriver = frameDriver,
                    snapshotHolder = snapshotHolder,
                    triggerApplyToAllPill = { triggerApplyToAllPill() },
                    targetCanvasAspect = targetCanvasAspect
                )
            }
        }

        // On-Preview Interactive Custom Crop overlay (drag edges/corners/interior or pinch directly on Preview)
        if (hasClips && clipCropSheet.isVisible && clipCropSheet.isCustomCropActive) {
            PreviewCustomCropOverlay(
                cropRect = clipCropSheet.customCropRect,
                targetCanvasAspect = targetCanvasAspect,
                clipDisplayWidth = clipCropSheet.activeClipDisplayWidth,
                clipDisplayHeight = clipCropSheet.activeClipDisplayHeight,
                rotationDeg = clipCropSheet.liveRotationDeg,
                isFlippedH = clipCropSheet.liveIsFlippedH,
                onCropChange = { updatedRect ->
                    clipCropSheet.updateCustomCropFromPreview(updatedRect)
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        // On-Preview Interactive Chroma Key Color Picker Loupe (shared by Main Clip & PIP layers)
        PreviewChromaColorPickerHost(
            hasClips = hasClips,
            state = chromaKeySession,
            targetCanvasAspect = targetCanvasAspect,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = { frameDriver?.wake() },
            modifier = Modifier.fillMaxSize()
        )

        // Compact "Apply to All" toggle button slightly lifted from the bottom-right corner of preview
        if (UniversalApplyToAllPolicy.shouldShowPreviewButton(
                state = applyToAllState,
                clipCount = clips.size,
                selectedClipIndex = selectedClipIndex,
                isCropSheetVisible = clipCropSheet.isVisible,
                isChromaKeyVisible = chromaKeySession.isVisible
            )
        ) {
            PreviewApplyToAllButton(
                isApplied = applyToAllState.isApplied,
                accentColor = accentColor,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 8.dp, bottom = 10.dp),
                onClick = onToggleApplyToAll
            )
        }

        // Opt-in Live Native Perf HUD (zero overhead when disabled or in Legacy mode)
        if (showNativePerfHud) {
            NativePerfHudOverlay(
                enabled = true,
                sessionHandle = nativeSessionHandle,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
            )
        }

        // Touch blocker over preview area while loader is active
        TouchBlocker(blocked = isLoaderVisible, modifier = Modifier.matchParentSize())
    }
}

@Composable
private fun NativePerfHudOverlay(
    enabled: Boolean,
    sessionHandle: Long,
    modifier: Modifier = Modifier
) {
    if (!enabled) return
    var metrics by remember(sessionHandle) {
        mutableStateOf(com.flowcut.app.engine.nativeengine.NativePerfMetrics())
    }
    LaunchedEffect(enabled, sessionHandle) {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            metrics = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                com.flowcut.app.engine.nativeengine.NativeEngineBridge.getPerfMetrics(sessionHandle)
            }
            delay(500L)
        }
    }
    Column(
        modifier = modifier
            .background(Color(0xB80B0D12), RoundedCornerShape(8.dp))
            .border(0.75.dp, Color(0x40FFFFFF), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp)
    ) {
        Text(
            text = metrics.previewFpsLabel(),
            color = Color(0xFF7CF7B4),
            fontSize = 10.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            lineHeight = 13.sp
        )
        Text(
            text = "Gov ${metrics.governorResolutionLabel()}",
            color = Color(0xFFE6ECF5),
            fontSize = 10.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            lineHeight = 13.sp
        )
        Text(
            text = metrics.decoderModesLabel(),
            color = Color(0xFFBFD4F2),
            fontSize = 10.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            lineHeight = 13.sp
        )
        Text(
            text = metrics.lastExportLabel(),
            color = Color(0xFFF6C87A),
            fontSize = 10.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            lineHeight = 13.sp
        )
    }
}

@Composable
private fun PreviewSpatialOverlayLayer(
    hasClips: Boolean,
    selectedClipIndex: Int?,
    activeOverlayId: String?,
    activeOverlay: com.flowcut.app.engine.OverlayItem?,
    clipCropVisible: Boolean,
    chromaKeyVisible: Boolean,
    targetCanvasAspect: Float,
    density: Float,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    frameDriver: com.flowcut.app.engine.FrameDriver?,
    playbackController: PlaybackController,
    frameTick: MutableLongState,
    isTextToolbarActive: Boolean,
    onDeselectPreviewOverlay: () -> Unit,
    onDeleteOverlayFromPreview: () -> Unit,
    onEditTextOverlayFromPreview: (String) -> Unit,
    onDuplicateOverlayFromPreview: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeOverlayState = rememberUpdatedState(activeOverlay)
    val animEvaluator = remember { com.flowcut.app.engine.AnimatedTransformEvaluator() }
    val isSelectedOverlayActiveAtPlayhead by remember(activeOverlayId) {
        derivedStateOf {
            val ov = activeOverlayState.value
            if (ov == null) {
                false
            } else {
                @Suppress("UNUSED_VARIABLE")
                val tick = frameTick.longValue
                val playheadUs = playbackController.playhead.timeUs
                com.flowcut.app.editor.isOverlayActiveAtTime(ov.startUs, ov.endUs, playheadUs)
            }
        }
    }

    val isSpatialOverlayBoxActive = !clipCropVisible &&
        !chromaKeyVisible &&
        selectedClipIndex == null &&
        isSelectedOverlayActiveAtPlayhead &&
        activeOverlay != null &&
        activeOverlay.type != com.flowcut.app.engine.LayerType.FILTER &&
        activeOverlay.type != com.flowcut.app.engine.LayerType.EFFECT &&
        activeOverlay.type != com.flowcut.app.engine.LayerType.AUDIO &&
        activeOverlayId != null

    Box(modifier = modifier) {
        if (hasClips && selectedClipIndex == null && !isSpatialOverlayBoxActive && !clipCropVisible && !chromaKeyVisible) {
            val currentTapAspectState by rememberUpdatedState(targetCanvasAspect)
            val currentTapVmState by rememberUpdatedState(resolvedViewModel)
            val currentSelectedOverlayIdState by rememberUpdatedState(activeOverlayId)
            val currentTextToolbarActiveState by rememberUpdatedState(isTextToolbarActive)
            val currentOnDeselectPreviewOverlay by rememberUpdatedState(onDeselectPreviewOverlay)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures { tapOffset ->
                            val playheadUs = playbackController.playhead.timeUs
                            val curVm = currentTapVmState
                            val hit = hitTestPreviewOverlays(
                                tapPos = tapOffset,
                                outerW = size.width.toFloat(),
                                outerH = size.height.toFloat(),
                                overlayItems = curVm?.layerItems ?: emptyList(),
                                playheadUs = playheadUs,
                                canvasAspect = currentTapAspectState,
                                density = density,
                                bakedAspectProvider = { ov ->
                                    previewRenderer?.overlayTextureCache?.getBakedAspectRatio(ov)
                                        ?: runCatching { previewRenderer?.overlayTextureCache?.measureTextAspectRatio(ov) }.getOrNull()
                                }
                            )
                            if (hit != null) {
                                val newFocus = when (hit.type) {
                                    com.flowcut.app.engine.LayerType.IMAGE, com.flowcut.app.engine.LayerType.VIDEO ->
                                        TimelineFocusState.S2_PIP_ITEM(hit.id)
                                    com.flowcut.app.engine.LayerType.STICKER, com.flowcut.app.engine.LayerType.MOSAIC ->
                                        TimelineFocusState.S3_STICKER_ITEM(hit.id)
                                    com.flowcut.app.engine.LayerType.TEXT ->
                                        TimelineFocusState.S4_TEXT_ITEM(hit.id)
                                    com.flowcut.app.engine.LayerType.FILTER, com.flowcut.app.engine.LayerType.EFFECT ->
                                        TimelineFocusState.S7_FILTER_EFFECT_ITEM(hit.id)
                                    else -> TimelineFocusState.S0_NONE
                                }
                                curVm?.selectOverlay(hit.id)
                                curVm?.setFocusMode(newFocus)
                                previewRenderer?.selectedOverlayIdForPreview = hit.id
                                previewRenderer?.requestRender()
                                frameDriver?.wake()
                            } else if (shouldDeselectOverlayOnEmptyPreviewTap(
                                    hasHitOverlay = false,
                                    isInsideSelectedBox = false,
                                    selectedOverlayId = currentSelectedOverlayIdState,
                                    isTextToolbarActive = currentTextToolbarActiveState
                                )
                            ) {
                                currentOnDeselectPreviewOverlay()
                            }
                        }
                    }
            )
        }

        if (hasClips && isSpatialOverlayBoxActive) {
            val nonNullActiveOverlay = activeOverlay!!
            val nonNullActiveOverlayId = activeOverlayId!!
            PreviewOverlayTransformBox(
                activeOverlayId = nonNullActiveOverlayId,
                activeOverlay = nonNullActiveOverlay,
                targetCanvasAspect = targetCanvasAspect,
                resolvedViewModel = resolvedViewModel,
                previewRenderer = previewRenderer,
                frameDriver = frameDriver,
                playbackController = playbackController,
                animEvaluator = animEvaluator,
                frameTick = frameTick,
                isTextToolbarActive = isTextToolbarActive,
                onDeselectOverlay = onDeselectPreviewOverlay,
                onDeleteOverlay = onDeleteOverlayFromPreview,
                onEditTextOverlay = onEditTextOverlayFromPreview,
                onDuplicateOverlay = onDuplicateOverlayFromPreview
            )
        }
    }
}

@Composable
private fun AudioCreationSheetsHost(
    context: android.content.Context,
    isSoundsVisible: Boolean,
    isEffectsVisible: Boolean,
    isRecordVisible: Boolean,
    playbackController: PlaybackController,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    onDismissSounds: () -> Unit,
    onDismissEffects: () -> Unit,
    onDismissRecord: () -> Unit
) {
    if (isSoundsVisible) {
        AudioSoundsSheet(
            context = context,
            onAddSound = { path, title ->
                val vm = resolvedViewModel ?: return@AudioSoundsSheet
                val playheadUs = playbackController.playhead.timeUs
                val totalUs = msToUs(vm.uiState.value.project.clips.sumOf { it.durationMs })
                val remainingUs = (totalUs - playheadUs).coerceAtLeast(1_000_000L)
                val durUs = minOf(5_000_000L, remainingUs).coerceAtLeast(com.flowcut.app.engine.OverlayItem.MIN_DURATION_US)
                val createdAudio = vm.addAudioOverlay(
                    mediaPath = path,
                    title = title,
                    startUs = playheadUs,
                    durationUs = durUs,
                    audioSubType = 0
                )
                if (createdAudio != null) {
                    vm.selectOverlay(createdAudio.id)
                } else {
                    vm.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
                }
                previewRenderer?.requestRender()
                frameDriver?.wake()
                onDismissSounds()
            },
            onDismiss = onDismissSounds
        )
    }

    if (isEffectsVisible) {
        AudioEffectsSheet(
            context = context,
            onAddEffect = { path, title, durSec ->
                val vm = resolvedViewModel ?: return@AudioEffectsSheet
                val playheadUs = playbackController.playhead.timeUs
                val durUs = (durSec * 1_000_000L).toLong().coerceAtLeast(com.flowcut.app.engine.OverlayItem.MIN_DURATION_US)
                val createdAudio = vm.addAudioOverlay(
                    mediaPath = path,
                    title = title,
                    startUs = playheadUs,
                    durationUs = durUs,
                    audioSubType = 0
                )
                if (createdAudio != null) {
                    vm.selectOverlay(createdAudio.id)
                } else {
                    vm.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
                }
                previewRenderer?.requestRender()
                frameDriver?.wake()
                onDismissEffects()
            },
            onDismiss = onDismissEffects
        )
    }

    if (isRecordVisible) {
        AudioVoiceRecordSheet(
            context = context,
            onAddRecording = { path, durUs ->
                val vm = resolvedViewModel ?: return@AudioVoiceRecordSheet
                val playheadUs = playbackController.playhead.timeUs
                val createdAudio = vm.addAudioOverlay(
                    mediaPath = path,
                    title = "Voiceover",
                    startUs = playheadUs,
                    durationUs = durUs,
                    audioSubType = 1
                )
                if (createdAudio != null) {
                    vm.selectOverlay(createdAudio.id)
                } else {
                    vm.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
                }
                previewRenderer?.requestRender()
                frameDriver?.wake()
                onDismissRecord()
            },
            onDismiss = onDismissRecord
        )
    }
}

@Composable
private fun EditorTimelineCanvasHost(
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: PlaybackController,
    zoomState: TimelineZoomState,
    frameTick: MutableLongState,
    selection: TimelineSelection,
    currentFocus: TimelineFocusState,
    layerItems: List<com.flowcut.app.engine.OverlayItem>,
    isLoaderActive: Boolean = false,
    customCoverBitmap: androidx.compose.ui.graphics.ImageBitmap?,
    selectedClipIndex: Int?,
    timelineTransitions: List<com.flowcut.app.model.Transition>,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    frameDriver: com.flowcut.app.engine.FrameDriver?,
    onWakeNativeTicker: () -> Unit = {},
    isMainTrackMuted: Boolean,
    onPositionTimeline: (androidx.compose.ui.geometry.Rect) -> Unit,
    onScrollingStateChanged: (Boolean) -> Unit,
    onThumbnailGeneratingChanged: (Boolean) -> Unit = {},
    onWaveformGeneratingChanged: (Boolean) -> Unit = {},
    onSelectClip: (Int) -> Unit,
    onSelectJunction: (Int) -> Unit,
    onDeselectAll: () -> Unit,
    onApplyTransition: (TransitionType) -> Unit,
    onAddClipsClick: () -> Unit,
    onCommitTrim: (Int, Long, Long, Long) -> Unit,
    onOpenCoverDialog: () -> Unit,
    onSetOverlappingConflictItemIds: (List<String>?) -> Unit,
    onLongPressClip: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val timelineHeight = 260.dp

    var showOverlayTrimMenu by remember { mutableStateOf(false) }
    var trimMenuTargetOverlayId by remember { mutableStateOf<String?>(null) }
    var trimMenuIsRightHandle by remember { mutableStateOf(true) }
    var trimMenuTapOffset by remember { mutableStateOf<Offset?>(null) }

    val currentOnPositionTimeline by rememberUpdatedState(onPositionTimeline)
    val currentOnScrollingStateChanged by rememberUpdatedState(onScrollingStateChanged)
    val currentOnSelectClip by rememberUpdatedState(onSelectClip)
    val currentOnSelectJunction by rememberUpdatedState(onSelectJunction)
    val currentOnDeselectAll by rememberUpdatedState(onDeselectAll)
    val currentOnApplyTransition by rememberUpdatedState(onApplyTransition)
    val currentOnAddClipsClick by rememberUpdatedState(onAddClipsClick)
    val currentOnCommitTrim by rememberUpdatedState(onCommitTrim)
    val currentOnOpenCoverDialog by rememberUpdatedState(onOpenCoverDialog)
    val currentOnSetOverlappingConflict by rememberUpdatedState(onSetOverlappingConflictItemIds)
    val currentOnLongPressClip by rememberUpdatedState(onLongPressClip)
    val currentTimelineTransitions by rememberUpdatedState(timelineTransitions)

    val onScrollingChangedCached = remember {
        { scrolling: Boolean ->
            if (scrolling) showOverlayTrimMenu = false
            currentOnScrollingStateChanged(scrolling)
        }
    }
    val onOverlayTrimHandleTapCached = remember {
        { id: String, isRight: Boolean, offset: Offset ->
            trimMenuTargetOverlayId = id
            trimMenuIsRightHandle = isRight
            trimMenuTapOffset = offset
            showOverlayTrimMenu = true
        }
    }
    val onSelectCached: (TimelineSelection) -> Unit = remember(resolvedViewModel) {
        { sel: TimelineSelection ->
            when (sel) {
                is TimelineSelection.ClipSelected -> currentOnSelectClip(sel.index)
                is TimelineSelection.JunctionSelected -> {
                    if (resolvedViewModel?.isJunctionTransitionEligible(sel.index) != false) {
                        currentOnSelectJunction(sel.index)
                    }
                }
                is TimelineSelection.TransitionClicked -> {
                    if (resolvedViewModel?.isJunctionTransitionEligible(sel.junctionIndex) != false) {
                        currentOnSelectJunction(sel.junctionIndex)
                    }
                }
                is TimelineSelection.OverlaySelected -> {
                    currentOnSetOverlappingConflict(null)
                    resolvedViewModel?.selectOverlay(sel.itemId)
                }
                is TimelineSelection.OverlappingPinsClicked -> currentOnSetOverlappingConflict(sel.itemIds)
                TimelineSelection.PipGroupClicked -> resolvedViewModel?.setFocusMode(TimelineFocusState.S1_PIP_GROUP)
                TimelineSelection.CoverClicked -> currentOnOpenCoverDialog()
                TimelineSelection.AddClipClicked -> currentOnAddClipsClick()
                TimelineSelection.AudioGroupClicked -> resolvedViewModel?.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
                TimelineSelection.None -> {
                    currentOnSetOverlappingConflict(null)
                    currentOnDeselectAll()
                }
                is TimelineSelection.LaneItemSelected,
                is TimelineSelection.TrimHandleLeft,
                is TimelineSelection.TrimHandleRight -> {}
                TimelineSelection.TrackMuteClicked -> resolvedViewModel?.toggleTrackMute()
            }
            Unit
        }
    }
    val onLongPressCached = remember(resolvedViewModel) {
        { sel: TimelineSelection ->
            when (sel) {
                is TimelineSelection.ClipSelected -> currentOnLongPressClip(sel.index)
                is TimelineSelection.JunctionSelected -> {
                    val j = sel.index
                    if (resolvedViewModel?.isJunctionTransitionEligible(j) != false) {
                        val currentT = currentTimelineTransitions.getOrNull(j)
                        if (currentT != null && currentT.type != TransitionType.NONE) {
                            currentOnApplyTransition(currentT.type)
                        }
                    }
                }
                else -> {}
            }
        }
    }
    val onCommitTrimCached = remember(resolvedViewModel, previewRenderer, snapshotHolder, frameDriver) {
        { k: Int, inUs: Long, outUs: Long, durMs: Long ->
            previewRenderer?.clearTrimPreview()
            resolvedViewModel?.commitClipTrim(k, inUs, outUs, durMs)
            if (USE_NEW_CORE) {
                resolvedViewModel?.let { vm -> snapshotHolder.current = vm.getSnapshot() }
            }
            currentOnCommitTrim(k, inUs, outUs, durMs)
            previewRenderer?.requestAccurateSeek()
            frameDriver?.wake()
            Unit
        }
    }
    val onCommitOverlayTrimCached = remember(resolvedViewModel, previewRenderer, frameDriver) {
        { id: String, startUs: Long, endUs: Long ->
            resolvedViewModel?.commitOverlayTrim(id, startUs, endUs)
            previewRenderer?.requestRender()
            frameDriver?.wake()
            Unit
        }
    }
    val onLiveOverlayTrimCached = remember(resolvedViewModel, previewRenderer, playbackController, frameDriver) {
        { id: String, startUs: Long, endUs: Long ->
            val needsRender = resolvedViewModel?.liveOverlayTrim(
                itemId = id,
                newStartUs = startUs,
                newEndUs = endUs,
                currentPlayheadUs = playbackController.playhead.timeUs
            ) ?: false
            if (needsRender) {
                previewRenderer?.requestRender()
            }
            frameDriver?.wake()
            Unit
        }
    }
    val onCancelOverlayTrimCached = remember(resolvedViewModel, previewRenderer, frameDriver) {
        {
            resolvedViewModel?.cancelLiveOverlayTrim()
            previewRenderer?.requestRender()
            frameDriver?.wake()
            Unit
        }
    }
    val onCommitOverlayMoveCached = remember(resolvedViewModel, previewRenderer, frameDriver) {
        { id: String, laneIndex: Int, startUs: Long, endUs: Long ->
            resolvedViewModel?.commitOverlayMove(id, laneIndex, startUs, endUs)
            previewRenderer?.requestRender()
            frameDriver?.wake()
            Unit
        }
    }
    val onLiveOverlayMoveCached = remember(resolvedViewModel, previewRenderer, frameDriver) {
        { id: String, laneIndex: Int, startUs: Long, endUs: Long ->
            resolvedViewModel?.liveOverlayMove(id, laneIndex, startUs, endUs)
            previewRenderer?.requestRender()
            frameDriver?.wake()
            Unit
        }
    }
    val onLiveMoveKeyframeCached = remember(resolvedViewModel, previewRenderer, frameDriver) {
        { id: String, keyframeIndex: Int, newOffsetUs: Long ->
            resolvedViewModel?.liveMoveKeyframe(id, keyframeIndex, newOffsetUs)
            previewRenderer?.requestRender()
            frameDriver?.wake()
            Unit
        }
    }
    val onCommitMoveKeyframeCached = remember(resolvedViewModel, previewRenderer, frameDriver) {
        { id: String, keyframeIndex: Int, newOffsetUs: Long ->
            resolvedViewModel?.commitMoveKeyframe(id, keyframeIndex, newOffsetUs)
            previewRenderer?.requestAccurateSeek()
            previewRenderer?.requestRender()
            frameDriver?.wake()
            Unit
        }
    }
    val onKeyframeSeekCached = remember(previewRenderer, frameDriver) {
        { _: Long ->
            previewRenderer?.requestAccurateSeek()
            previewRenderer?.requestRender()
            frameDriver?.wake()
            Unit
        }
    }
    val onTrimPreviewCached = remember(previewRenderer, frameDriver, onWakeNativeTicker) {
        { previewUs: Long ->
            val prev = previewRenderer?.trimPreviewTimeUs ?: -1L
            previewRenderer?.trimPreviewMode = if (previewUs >= 0L) PlayMode.SCRUBBING else PlayMode.PAUSED
            previewRenderer?.trimPreviewTimeUs = previewUs
            if (previewUs >= 0L) {
                if (previewUs != prev) {
                    previewRenderer?.requestRender()
                }
            } else if (prev >= 0L) {
                previewRenderer?.requestAccurateSeek()
            }
            if (frameDriver != null) frameDriver.wake() else onWakeNativeTicker()
        }
    }
    val getClipNaturalDurationUsCached = remember(snapshotHolder, resolvedViewModel) {
        { k: Int ->
            resolveClipNaturalDurationUs(snapshotHolder.current.project.clips.getOrNull(k), resolvedViewModel, k)
        }
    }
    val onWakeFrameDriverCached = remember(frameDriver, onWakeNativeTicker) {
        { if (frameDriver != null) frameDriver.wake() else onWakeNativeTicker() }
    }
    val onToggleTrackMuteCached = remember(resolvedViewModel) { { resolvedViewModel?.toggleTrackMute(); Unit } }
    val onToastCached = remember(resolvedViewModel) { { msg: String -> resolvedViewModel?.showToast(msg); Unit } }

    LaunchedEffect(selection) {
        showOverlayTrimMenu = false
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(timelineHeight)
            .clip(FlowCutShapes.Control)
            .onGloballyPositioned { coords ->
                currentOnPositionTimeline(coords.boundsInRoot())
            }
    ) {
        TimelineCanvas(
            holder = snapshotHolder,
            playhead = playbackController.playhead,
            controller = playbackController,
            zoomState = zoomState,
            frameTick = frameTick,
            selection = selection,
            focusMode = currentFocus,
            overlayItems = layerItems,
            isLoaderActive = isLoaderActive,
            customCoverBitmap = customCoverBitmap,
            onScrollingStateChanged = onScrollingChangedCached,
            onThumbnailGeneratingChanged = onThumbnailGeneratingChanged,
            onWaveformGeneratingChanged = onWaveformGeneratingChanged,
            onOverlayTrimHandleTap = onOverlayTrimHandleTapCached,
            onSelect = onSelectCached,
            onLongPress = onLongPressCached,
            onCommitTrim = onCommitTrimCached,
            onCommitOverlayTrim = onCommitOverlayTrimCached,
            onLiveOverlayTrim = onLiveOverlayTrimCached,
            onCancelOverlayTrim = onCancelOverlayTrimCached,
            onCommitOverlayMove = onCommitOverlayMoveCached,
            onLiveOverlayMove = onLiveOverlayMoveCached,
            onLiveMoveKeyframe = onLiveMoveKeyframeCached,
            onCommitMoveKeyframe = onCommitMoveKeyframeCached,
            onKeyframeSeek = onKeyframeSeekCached,
            onTrimPreview = onTrimPreviewCached,
            getClipNaturalDurationUs = getClipNaturalDurationUsCached,
            onWakeFrameDriver = onWakeFrameDriverCached,
            isMainTrackMuted = isMainTrackMuted,
            onToggleTrackMute = onToggleTrackMuteCached,
            onToast = onToastCached,
            modifier = Modifier.fillMaxSize()
        )

        if (showOverlayTrimMenu && trimMenuTargetOverlayId != null && trimMenuTapOffset != null) {
            val targetId = trimMenuTargetOverlayId!!
            val anchor = trimMenuTapOffset!!
            val localDensity = LocalDensity.current
            val menuW = 148.dp
            val menuH = 88.dp
            val menuWPx = with(localDensity) { menuW.toPx() }
            val menuHPx = with(localDensity) { menuH.toPx() }
            val marginPx = with(localDensity) { 8.dp.toPx() }
            val gapPx = with(localDensity) { 8.dp.toPx() }

            val rawX = anchor.x - (menuWPx / 2f)
            val clampedX = rawX.coerceAtLeast(marginPx)
            val rawY = anchor.y - menuHPx - gapPx
            val clampedY = if (rawY < -menuHPx / 2f) {
                anchor.y + with(localDensity) { 24.dp.toPx() }
            } else {
                rawY
            }

            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(clampedX.roundToInt(), clampedY.roundToInt()),
                onDismissRequest = { showOverlayTrimMenu = false },
                properties = PopupProperties(focusable = false, dismissOnClickOutside = true, dismissOnBackPress = true)
            ) {
                Surface(
                    shape = FlowCutDialogTokens.Shape,
                    color = FlowCutDialogTokens.ContainerColor,
                    border = BorderStroke(1.dp, FlowCutDialogTokens.InputBorderColor),
                    shadowElevation = 8.dp,
                    modifier = Modifier.width(menuW)
                ) {
                    Column(
                        modifier = Modifier.padding(vertical = 4.dp)
                    ) {
                        val triggerAlignment = { alignment: OverlayEndAlignment ->
                            val success = resolvedViewModel?.alignOverlayEdge(
                                itemId = targetId,
                                isRightHandle = trimMenuIsRightHandle,
                                alignment = alignment
                            ) ?: false
                            if (success) {
                                if (USE_NEW_CORE) {
                                    resolvedViewModel?.let { vm ->
                                        snapshotHolder.current = vm.getSnapshot()
                                    }
                                }
                                previewRenderer?.requestRender()
                                frameDriver?.wake()
                            }
                            showOverlayTrimMenu = false
                        }

                        if (!trimMenuIsRightHandle) {
                            // Left Handle (<): Clip Start & Video Start
                            // 1. Clip Start
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { triggerAlignment(OverlayEndAlignment.CLIP_START) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Clip Start",
                                    tint = FlowCutAccentEnd,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Clip Start",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                thickness = 0.5.dp,
                                color = Color(0xFF2E2E38)
                            )

                            // 2. Video Start
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { triggerAlignment(OverlayEndAlignment.VIDEO_START) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.FirstPage,
                                    contentDescription = "Video Start",
                                    tint = FlowCutAccentEnd,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Video Start",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        } else {
                            // Right Handle (>): Clip End & Video End
                            // 1. Clip End
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { triggerAlignment(OverlayEndAlignment.CLIP_END) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = "Clip End",
                                    tint = FlowCutAccentEnd,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Clip End",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                thickness = 0.5.dp,
                                color = Color(0xFF2E2E38)
                            )

                            // 2. Video End
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { triggerAlignment(OverlayEndAlignment.VIDEO_END) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.LastPage,
                                    contentDescription = "Video End",
                                    tint = FlowCutAccentEnd,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Video End",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun resolveClipNaturalDurationUs(
    clip: com.flowcut.app.core.model.Clip?,
    resolvedViewModel: EditorViewModel?,
    k: Int
): Long {
    // Never run synchronous MediaMetadataRetriever I/O on the Compose/Main thread.
    return resolvedViewModel?.getClipNaturalDurationUs(k)
        ?: clip?.let { msToUs(it.durationMs) }
        ?: 0L
}

private fun Modifier.editorTouchInterceptor(
    isActivelyScrolling: () -> Boolean,
    isPlaying: () -> Boolean,
    timelineBounds: () -> androidx.compose.ui.geometry.Rect,
    playPauseBounds: () -> androidx.compose.ui.geometry.Rect,
    onStopScroll: () -> Unit,
    onPausePlayback: () -> Unit
): Modifier = this.pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
        if (isActivelyScrolling()) {
            if (!timelineBounds().contains(down.position)) {
                onStopScroll()
                down.consume()
                do {
                    val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        } else if (isPlaying()) {
            if (!playPauseBounds().contains(down.position)) {
                onPausePlayback()
            }
        }
    }
}

@Composable
private fun AudioAdjustmentSheetsHost(
    isFadeVisible: Boolean,
    isVolumeVisible: Boolean,
    isSpeedVisible: Boolean,
    currentAudioItem: com.flowcut.app.engine.OverlayItem?,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    frameDriver: com.flowcut.app.engine.FrameDriver?,
    onDismissFade: () -> Unit,
    onDismissVolume: () -> Unit,
    onDismissSpeed: () -> Unit
) {
    if (currentAudioItem == null) return
    if (isFadeVisible) {
        AudioFadeSheet(
            item = currentAudioItem,
            onUpdateFade = { inUs, outUs ->
                resolvedViewModel?.updateAudioFade(currentAudioItem.id, inUs, outUs)
                previewRenderer?.requestRender()
                frameDriver?.wake()
            },
            onDismiss = onDismissFade
        )
    }
    if (isVolumeVisible) {
        AudioVolumeSheet(
            item = currentAudioItem,
            onUpdateVolume = { vol ->
                resolvedViewModel?.updateAudioVolume(currentAudioItem.id, vol)
                previewRenderer?.requestRender()
                frameDriver?.wake()
            },
            onDismiss = onDismissVolume
        )
    }
    if (isSpeedVisible) {
        AudioSpeedSheet(
            item = currentAudioItem,
            onUpdateSpeed = { spd ->
                resolvedViewModel?.updateAudioSpeed(currentAudioItem.id, spd)
                previewRenderer?.requestRender()
                frameDriver?.wake()
            },
            onDismiss = onDismissSpeed
        )
    }
}

@Composable
private fun CoverSelectionDialogHost(
    context: android.content.Context,
    playbackController: com.flowcut.app.core.playback.PlaybackController,
    resolvedViewModel: EditorViewModel?,
    galleryCoverPicker: androidx.activity.result.ActivityResultLauncher<androidx.activity.result.PickVisualMediaRequest>,
    onDismiss: () -> Unit
) {
    CoverSelectionSheet(
        onSelectCurrentFrame = {
            val playheadUs = playbackController.playhead.timeUs
            resolvedViewModel?.setCoverFromTimelineFrame(playheadUs)
            resolvedViewModel?.showToast("Cover set from current frame")
            onDismiss()
        },
        onChooseGallery = {
            try {
                galleryCoverPicker.launch(
                    androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            } catch (_: Exception) {
                android.widget.Toast.makeText(context, "Cannot open image picker", android.widget.Toast.LENGTH_SHORT).show()
            }
        },
        onDismiss = onDismiss,
        currentPlayheadTimeFormatted = formatTimeMs(com.flowcut.app.core.time.usToMs(playbackController.playhead.timeUs))
    )
}

@Composable
private fun ExportConfigSheetHost(
    exportSheetVisible: Boolean,
    resolvedViewModel: EditorViewModel?,
    timelineTotal: Long,
    onStartExport: () -> Unit,
    onCloseExportSheet: () -> Unit
) {
    if (!exportSheetVisible) return

    val uiState = resolvedViewModel?.uiState?.collectAsState()?.value
    val res = uiState?.exportResolution ?: 1080
    val fps = uiState?.exportFps ?: 30
    val bitrateBps = uiState?.exportBitrateBps ?: 14_000_000
    val ratioMode = uiState?.aspectRatioMode ?: AspectRatioMode.RATIO_9_16
    val exportAspect = if (ratioMode == AspectRatioMode.ORIGINAL) {
        val clip0 = uiState?.project?.clips?.firstOrNull()
        if (clip0 != null) {
            val rot = clip0.rotation
            val dispW = if (rot == 90 || rot == 270) clip0.height else clip0.width
            val dispH = if (rot == 90 || rot == 270) clip0.width else clip0.height
            Aspect(dispW.coerceAtLeast(1), dispH.coerceAtLeast(1))
        } else {
            Aspect.R9_16
        }
    } else {
        Aspect(ratioMode.ratioWidth.coerceAtLeast(1), ratioMode.ratioHeight.coerceAtLeast(1))
    }
    ExportConfigSheet(
        exportAspect = exportAspect,
        initialResolution = res,
        initialFps = fps,
        initialBitrateBps = bitrateBps,
        totalDurationMs = timelineTotal,
        onStartExport = { selectedRes, selectedFps, selectedBitrate ->
            if (resolvedViewModel != null) {
                resolvedViewModel.startExportWithConfig(selectedRes, selectedFps, selectedBitrate)
            } else {
                onStartExport()
            }
        },
        onDismiss = onCloseExportSheet
    )
}

@Composable
private fun TransportControlsRow(
    vmUiState: EditorUiState?,
    resolvedViewModel: EditorViewModel?,
    selection: TimelineSelection,
    currentFocus: TimelineFocusState,
    frameTick: MutableLongState,
    displayedMs: MutableLongState,
    playbackController: PlaybackController,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    density: Float,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndoClick: () -> Unit,
    onRedoClick: () -> Unit,
    timelineTotalMs: Long,
    isPlaying: Boolean,
    onPlayPauseClick: () -> Unit,
    onHandlePlayPauseRequest: () -> Unit,
    onCancelPlayPrep: () -> Unit,
    onScrubPrewarm: (Long) -> Unit,
    onPlaybackStateChange: (Boolean) -> Unit,
    onSeekScrub: (Long) -> Unit,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    previewLoadingCoordinator: com.flowcut.app.engine.PreviewLoadingCoordinator,
    localLoadingManager: LoadingStateManager,
    isTimelineScrolling: Boolean,
    onSetPlayPauseBounds: (androidx.compose.ui.geometry.Rect) -> Unit
) {
    val sliderScrubState = remember {
        object {
            var isDragging: Boolean = false
            var lastTargetUs: Long = -1L
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(EditorControlBarHeight),
        verticalAlignment = Alignment.CenterVertically
    ) {
        KeyframeDiamondButton(
            allOverlayItems = resolvedViewModel?.layerItems ?: emptyList(),
            selectedOverlayId = vmUiState?.selectedOverlayId,
            selection = selection,
            currentFocus = currentFocus,
            frameTick = frameTick,
            playbackController = playbackController,
            resolvedViewModel = resolvedViewModel,
            previewRenderer = previewRenderer,
            frameDriver = frameDriver,
            density = density
        )

        PlaybackRow(
            modifier = Modifier
                .weight(1f)
                .onGloballyPositioned { coords ->
                    val rowBounds = coords.boundsInRoot()
                    val btnWidth = 48f * density
                    onSetPlayPauseBounds(
                        androidx.compose.ui.geometry.Rect(
                            left = rowBounds.right - btnWidth,
                            top = rowBounds.top - (6f * density),
                            right = rowBounds.right + (6f * density),
                            bottom = rowBounds.bottom + (6f * density)
                        )
                    )
                },
            canUndo = canUndo,
            canRedo = canRedo,
            onUndoClick = {
                onUndoClick()
                if (USE_NEW_CORE) {
                    resolvedViewModel?.let { vm ->
                        snapshotHolder.current = vm.getSnapshot()
                        frameDriver?.wake()
                        previewRenderer?.requestRender()
                    }
                }
            },
            onRedoClick = {
                onRedoClick()
                if (USE_NEW_CORE) {
                    resolvedViewModel?.let { vm ->
                        snapshotHolder.current = vm.getSnapshot()
                        frameDriver?.wake()
                        previewRenderer?.requestRender()
                    }
                }
            },
            currentMsProvider = { displayedMs.longValue },
            totalMs = timelineTotalMs,
            isPlaying = isPlaying,
            onPlayPauseClick = {
                if (USE_NEW_CORE) {
                    sliderScrubState.isDragging = false
                    sliderScrubState.lastTargetUs = -1L
                    onHandlePlayPauseRequest()
                } else {
                    onPlayPauseClick()
                }
            },
            onScrubStart = {
                if (USE_NEW_CORE) {
                    onCancelPlayPrep()
                    sliderScrubState.isDragging = true
                    sliderScrubState.lastTargetUs = playbackController.playhead.timeUs
                    playbackController.beginScrub()
                    previewLoadingCoordinator.onModeChanged(
                        mode = PlayMode.SCRUBBING,
                        targetTimeUs = playbackController.playhead.timeUs,
                        isTimelineScrolling = false
                    )
                    previewRenderer?.isWaitingForFrame = false
                    localLoadingManager.setLoading(LoadingSources.SEEKING, false)
                    frameDriver?.wake()
                }
            },
            onSeekScrub = { targetMs ->
                if (USE_NEW_CORE) {
                    val maxUs = msToUs(snapshotHolder.current.totalMs).coerceAtLeast(0L)
                    val targetUs = msToUs(targetMs).coerceIn(0L, maxUs)
                    if (sliderScrubState.isDragging) {
                        val baseUs = if (sliderScrubState.lastTargetUs >= 0L) {
                            sliderScrubState.lastTargetUs
                        } else {
                            playbackController.playhead.timeUs
                        }
                        val deltaUs = targetUs - baseUs
                        sliderScrubState.lastTargetUs = targetUs
                        if (deltaUs != 0L) {
                            playbackController.scrubBy(deltaUs)
                        }
                    } else {
                        playbackController.seekTo(targetUs)
                        previewLoadingCoordinator.onExplicitSeekRequested(targetUs)
                    }
                    frameDriver?.wake()
                } else {
                    onSeekScrub(targetMs)
                }
            },
            onScrubEnd = {
                if (USE_NEW_CORE) {
                    val finalTargetUs = sliderScrubState.lastTargetUs
                    sliderScrubState.isDragging = false
                    sliderScrubState.lastTargetUs = -1L
                    playbackController.endScrub(0.0)
                    if (finalTargetUs >= 0L) {
                        playbackController.seekTo(finalTargetUs)
                    }
                    val settledUs = playbackController.playhead.timeUs
                    previewLoadingCoordinator.onExplicitSeekRequested(
                        targetTimeUs = settledUs,
                        clearSettledUnconditionally = true
                    )
                    onScrubPrewarm(settledUs)
                    frameDriver?.wake()
                }
            }
        )
    }
}

@Composable
private fun KeyframeDiamondButton(
    allOverlayItems: List<com.flowcut.app.engine.OverlayItem>,
    selectedOverlayId: String?,
    selection: TimelineSelection,
    currentFocus: TimelineFocusState,
    frameTick: MutableLongState,
    playbackController: PlaybackController,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    density: Float
) {
    val context = LocalContext.current
    val diamondPath = remember { Path() }

    fun resolveExplicitId(): String? =
        selectedOverlayId
            ?: (selection as? TimelineSelection.OverlaySelected)?.itemId
            ?: when (val fm = currentFocus) {
                is TimelineFocusState.S2_PIP_ITEM -> fm.itemId
                is TimelineFocusState.S3_STICKER_ITEM -> fm.itemId
                is TimelineFocusState.S4_TEXT_ITEM -> fm.itemId
                else -> null
            }

    // Read directly from live layerItems instead of caching a mutable SnapshotStateList identity in remember().
    fun resolveTargetOverlay(playheadUs: Long): com.flowcut.app.engine.OverlayItem? {
        val items = resolvedViewModel?.layerItems ?: allOverlayItems
        val idx = com.flowcut.app.editor.KeyframeOps.resolveTargetOverlayIndex(items, resolveExplicitId(), playheadUs)
        return if (idx >= 0) items[idx] else null
    }

    Box(
        modifier = Modifier
            .width(38.dp)
            .fillMaxHeight()
            .clip(CircleShape)
            .clickable(role = androidx.compose.ui.semantics.Role.Button) {
                val currentPlayheadUs = playbackController.playhead.timeUs
                val targetKeyframeOverlay = resolveTargetOverlay(currentPlayheadUs)
                if (targetKeyframeOverlay != null) {
                    if (selectedOverlayId != targetKeyframeOverlay.id) {
                        resolvedViewModel?.selectOverlay(targetKeyframeOverlay.id)
                    }
                    val wasInRange = currentPlayheadUs in targetKeyframeOverlay.startUs..targetKeyframeOverlay.endUs
                    val effectivePlayheadUs = if (wasInRange && currentPlayheadUs < targetKeyframeOverlay.endUs) {
                        currentPlayheadUs
                    } else {
                        com.flowcut.app.editor.KeyframeOps.computeVisibleSeekUs(
                            targetKeyframeOverlay,
                            (currentPlayheadUs - targetKeyframeOverlay.startUs).coerceIn(0L, targetKeyframeOverlay.durationUs)
                        )
                    }
                    if (currentPlayheadUs != effectivePlayheadUs) {
                        playbackController.seekTo(effectivePlayheadUs)
                        previewRenderer?.requestAccurateSeek()
                    }
                    val effLocalUs = (effectivePlayheadUs - targetKeyframeOverlay.startUs).coerceIn(0L, targetKeyframeOverlay.durationUs)
                    val hasMatch = com.flowcut.app.editor.KeyframeOps.findClosestIndex(
                        targetKeyframeOverlay.keyframes,
                        effLocalUs
                    ) >= 0
                    if (!wasInRange && hasMatch) {
                        // Button showed '+' outside overlay bounds; jump to reveal the boundary keyframe rather than deleting it.
                    } else if (hasMatch) {
                        resolvedViewModel?.removeKeyframeAtPlayhead(effectivePlayheadUs)
                    } else {
                        resolvedViewModel?.addOrUpdateKeyframeAtPlayhead(effectivePlayheadUs)
                    }
                    previewRenderer?.requestRender()
                    frameDriver?.wake()
                } else {
                    Toast.makeText(context, "Select a Text, Sticker, Mosaic, or PIP layer to add keyframes", Toast.LENGTH_SHORT).show()
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            @Suppress("UNUSED_VARIABLE")
            val tick = frameTick.longValue
            val currentPlayheadUs = playbackController.playhead.timeUs
            val targetKeyframeOverlay = resolveTargetOverlay(currentPlayheadUs)
            val canKeyframe = targetKeyframeOverlay != null
            val hasKeyframeAtPlayhead = targetKeyframeOverlay != null &&
                currentPlayheadUs in targetKeyframeOverlay.startUs..targetKeyframeOverlay.endUs &&
                com.flowcut.app.editor.KeyframeOps.findClosestIndex(
                    targetKeyframeOverlay.keyframes,
                    (currentPlayheadUs - targetKeyframeOverlay.startUs).coerceIn(0L, targetKeyframeOverlay.durationUs)
                ) >= 0

            val alpha = if (canKeyframe) 1f else 0.35f
            val diamondColor = if (hasKeyframeAtPlayhead) FlowCutAccentEnd.copy(alpha = alpha) else Color.White.copy(alpha = alpha)
            val badgeColor = diamondColor

            val cx = size.width * 0.42f
            val cy = size.height * 0.5f
            val r = 5.5f * density

            diamondPath.rewind()
            diamondPath.moveTo(cx, cy - r)
            diamondPath.lineTo(cx + r, cy)
            diamondPath.lineTo(cx, cy + r)
            diamondPath.lineTo(cx - r, cy)
            diamondPath.close()

            if (hasKeyframeAtPlayhead) {
                drawPath(path = diamondPath, color = diamondColor)
            } else {
                drawPath(path = diamondPath, color = diamondColor, style = Stroke(width = 1.6f * density))
            }

            // Badge + or - at upper right
            val badgeX = size.width * 0.74f
            val badgeY = size.height * 0.36f
            val armLen = 2.6f * density

            // Minus arm (horizontal line)
            drawLine(
                color = badgeColor,
                start = Offset(badgeX - armLen, badgeY),
                end = Offset(badgeX + armLen, badgeY),
                strokeWidth = 1.7f * density,
                cap = StrokeCap.Round
            )

            // Plus vertical arm (if not hasKeyframeAtPlayhead)
            if (!hasKeyframeAtPlayhead) {
                drawLine(
                    color = badgeColor,
                    start = Offset(badgeX, badgeY - armLen),
                    end = Offset(badgeX, badgeY + armLen),
                    strokeWidth = 1.7f * density,
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

/**
 * Dedicated Host for PIP Advanced GPU Tools BottomSheets (Phase 7: Mask, Crop, Cutout / Chroma Key).
 * Isolated into a separate composable method to avoid JVM 64KB MethodTooLargeException in EditorScreen.
 */
@Composable
private fun PipAdvancedSheetsHost(
    isMaskVisible: Boolean,
    isCropVisible: Boolean,
    isCutoutVisible: Boolean,
    selectedOverlayId: String?,
    resolvedViewModel: com.flowcut.app.editor.EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    onWakeFrameDriver: () -> Unit,
    onDismissMask: () -> Unit,
    onDismissCrop: () -> Unit,
    onDismissCutout: () -> Unit
) {
    if (selectedOverlayId == null) return
    val overlayItem = resolvedViewModel?.getOverlayItem(selectedOverlayId) ?: return

    if (isMaskVisible) {
        val origMaskType = remember(selectedOverlayId) { overlayItem.maskType }
        val origMaskFeather = remember(selectedOverlayId) { overlayItem.maskFeather }
        val origMaskInvert = remember(selectedOverlayId) { overlayItem.maskInvert }
        PipMaskSheet(
            initialMaskType = overlayItem.maskType,
            initialMaskFeather = overlayItem.maskFeather,
            initialMaskInvert = overlayItem.maskInvert,
            onLiveChange = { maskType, feather, invert ->
                resolvedViewModel?.liveUpdatePipMask(selectedOverlayId, maskType, feather, invert)
                previewRenderer?.requestRender()
                onWakeFrameDriver()
            },
            onDone = { maskType, feather, invert ->
                resolvedViewModel?.updatePipMask(selectedOverlayId, maskType, feather, invert)
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onDismissMask()
            },
            onCancel = {
                resolvedViewModel?.liveUpdatePipMask(selectedOverlayId, origMaskType, origMaskFeather, origMaskInvert)
                resolvedViewModel?.discardPendingOverlayUndo()
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onDismissMask()
            }
        )
    }

    if (isCropVisible) {
        val origLeft = remember(selectedOverlayId) { overlayItem.cropLeft }
        val origTop = remember(selectedOverlayId) { overlayItem.cropTop }
        val origRight = remember(selectedOverlayId) { overlayItem.cropRight }
        val origBottom = remember(selectedOverlayId) { overlayItem.cropBottom }
        PipCropSheet(
            initialCropLeft = overlayItem.cropLeft,
            initialCropTop = overlayItem.cropTop,
            initialCropRight = overlayItem.cropRight,
            initialCropBottom = overlayItem.cropBottom,
            intrinsicWidth = overlayItem.intrinsicWidth,
            intrinsicHeight = overlayItem.intrinsicHeight,
            rotation = (overlayItem.transform.rotationDeg.toInt() % 360 + 360) % 360,
            onLiveChange = { left, top, right, bottom ->
                resolvedViewModel?.liveUpdatePipCrop(selectedOverlayId, left, top, right, bottom)
                previewRenderer?.requestRender()
                onWakeFrameDriver()
            },
            onDone = { left, top, right, bottom ->
                resolvedViewModel?.updatePipCrop(selectedOverlayId, left, top, right, bottom)
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onDismissCrop()
            },
            onCancel = {
                resolvedViewModel?.liveUpdatePipCrop(selectedOverlayId, origLeft, origTop, origRight, origBottom)
                resolvedViewModel?.discardPendingOverlayUndo()
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onDismissCrop()
            }
        )
    }

    if (isCutoutVisible) {
        val origEnabled = remember(selectedOverlayId) { overlayItem.chromaEnabled }
        val origColor = remember(selectedOverlayId) { overlayItem.chromaColorArgb }
        val origThreshold = remember(selectedOverlayId) { overlayItem.chromaThreshold }
        val origBlend = remember(selectedOverlayId) { overlayItem.chromaBlend }
        PipCutoutSheet(
            initialChromaEnabled = overlayItem.chromaEnabled,
            initialChromaColorArgb = overlayItem.chromaColorArgb,
            initialChromaThreshold = overlayItem.chromaThreshold,
            initialChromaBlend = overlayItem.chromaBlend,
            onLiveChange = { enabled, colorArgb, threshold, blend ->
                resolvedViewModel?.liveUpdatePipCutout(selectedOverlayId, enabled, colorArgb, threshold, blend)
                previewRenderer?.requestRender()
                onWakeFrameDriver()
            },
            onDone = { enabled, colorArgb, threshold, blend ->
                resolvedViewModel?.updatePipCutout(selectedOverlayId, enabled, colorArgb, threshold, blend)
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onDismissCutout()
            },
            onCancel = {
                resolvedViewModel?.liveUpdatePipCutout(selectedOverlayId, origEnabled, origColor, origThreshold, origBlend)
                resolvedViewModel?.discardPendingOverlayUndo()
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onDismissCutout()
            }
        )
    }
}

/**
 * Dedicated Host for Overlay Opacity BottomSheet.
 * Isolated into a separate composable method to avoid JVM 64KB MethodTooLargeException in EditorScreen.
 */
@Composable
private fun OverlayOpacitySheetHost(
    isOpacitySheetVisible: Boolean,
    selectedClipIndex: Int?,
    selectedOverlayId: String?,
    playheadUs: Long,
    resolvedViewModel: com.flowcut.app.editor.EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    onWakeFrameDriver: () -> Unit,
    onDismiss: () -> Unit
) {
    if (!isOpacitySheetVisible || selectedClipIndex != null || selectedOverlayId == null) return
    val activeOverlayId = selectedOverlayId
    val activeOverlay = resolvedViewModel?.getOverlayItem(activeOverlayId) ?: return

    val colors = FlowCutTheme.colors
    val sessionPlayheadUs = remember(activeOverlayId) { playheadUs }
    val origOpacity = remember(activeOverlayId) {
        resolvedViewModel.getOverlayTransformAt(activeOverlayId, sessionPlayheadUs)?.opacity ?: activeOverlay.transform.opacity
    }
    var sliderOpacity by remember(activeOverlayId) { mutableFloatStateOf(origOpacity) }
    var isCommitted by remember(activeOverlayId) { mutableStateOf(false) }

    LaunchedEffect(activeOverlayId) {
        resolvedViewModel.beginOverlayEditSession()
    }

    BackHandler {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel.cancelOverlayEditSession()
            previewRenderer?.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    DisposableEffect(activeOverlayId) {
        onDispose {
            if (!isCommitted) {
                resolvedViewModel.cancelOverlayEditSession()
                previewRenderer?.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    val handleCancelOpacity = {
        if (!isCommitted) {
            isCommitted = true
            resolvedViewModel.cancelOverlayEditSession()
            previewRenderer?.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }
    val percent = (sliderOpacity * 100f).roundToInt().coerceIn(0, 100)

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = handleCancelOpacity,
        wrapContentHeight = true,
        scrollContent = true,
        allowBackgroundInteraction = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.ControlSpacing)
        ) {
            EditorSheetSliderRow(
                label = "Opacity",
                value = sliderOpacity,
                onValueChange = { newOp ->
                    sliderOpacity = newOp
                    resolvedViewModel.setOverlayOpacityLive(activeOverlayId, newOp, sessionPlayheadUs)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                },
                valueRange = 0.0f..1.0f,
                valueText = "$percent%",
                accentValueText = true
            )

            EditorSheetBottomBar(
                title = "Opacity",
                onLeadingClick = handleCancelOpacity,
                onConfirm = {
                    isCommitted = true
                    resolvedViewModel.commitOverlayOpacity(activeOverlayId, sliderOpacity, sessionPlayheadUs)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onDismiss()
                },
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "Reset",
                        selected = false,
                        enabled = sliderOpacity < 0.999f,
                        onClick = {
                            sliderOpacity = 1.0f
                            resolvedViewModel.setOverlayOpacityLive(activeOverlayId, 1.0f, sessionPlayheadUs)
                            previewRenderer?.requestRender()
                            onWakeFrameDriver()
                        }
                    )
                }
            )
        }
    }
}

/**
 * Dedicated Host for Text & Sticker BottomSheets (Phase 3 Typography Suite).
 * Isolated into a separate composable method to avoid JVM 64KB MethodTooLargeException in EditorScreen.
 */
@Composable
private fun TextAndStickerSheetsHost(
    isTextSheetVisible: Boolean,
    editingTextOverlayId: String?,
    isNewTextOverlay: Boolean,
    isStickerSheetVisible: Boolean,
    isStickerReplaceMode: Boolean = false,
    isTextColorSheetVisible: Boolean,
    isTextFontSheetVisible: Boolean,
    isTextAdjustSheetVisible: Boolean,
    activeTextOverlayId: String?,
    customFontPaths: List<String>,
    playheadUs: Long,
    resolvedViewModel: com.flowcut.app.editor.EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    onWakeFrameDriver: () -> Unit,
    onCloseTextEditor: () -> Unit,
    onCloseStickerPicker: () -> Unit,
    onCloseTextColor: () -> Unit,
    onCloseTextFont: () -> Unit,
    onPickCustomFont: () -> Unit,
    onCloseTextAdjust: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var customImageStickerPaths by remember { mutableStateOf<List<String>>(emptyList()) }
    var customEmojiStickers by remember { mutableStateOf<List<String>>(emptyList()) }
    var recentEmojiStickers by remember { mutableStateOf<List<String>>(emptyList()) }
    var newlyImportedStickerPath by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val images = CustomStickerStorage.loadCustomImageStickers(context)
            val customEmojis = CustomStickerStorage.loadCustomEmojis(context)
            val recentEmojis = CustomStickerStorage.loadRecentEmojis(context)
            Triple(images, customEmojis, recentEmojis)
        }
        customImageStickerPaths = loaded.first
        customEmojiStickers = loaded.second
        recentEmojiStickers = loaded.third
    }

    val handleImportedStickerUri: (android.net.Uri) -> Unit = { uri ->
        val vm = resolvedViewModel
        coroutineScope.launch {
            vm?.setProcessingEdit(true)
            try {
                val savedPath = withContext(Dispatchers.IO) {
                    CustomStickerStorage.importImageSticker(context, uri)
                }
                if (savedPath != null) {
                    customImageStickerPaths = listOf(savedPath) + customImageStickerPaths.filterNot { it == savedPath }
                    newlyImportedStickerPath = savedPath
                    Toast.makeText(context, "Sticker imported to Custom", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Failed to import sticker image", Toast.LENGTH_SHORT).show()
                }
            } finally {
                vm?.setProcessingEdit(false)
            }
        }
    }

    val stickerImagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            handleImportedStickerUri(uri)
        }
    }

    val stickerImageFallbackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            handleImportedStickerUri(uri)
        }
    }

    // Text Editor BottomSheet (Phase 3 Overlays)
    if (isTextSheetVisible && editingTextOverlayId != null) {
        val targetId = editingTextOverlayId
        val textItem = resolvedViewModel?.getOverlayItem(targetId)
        if (textItem != null) {
            val origText = remember(targetId) { textItem.text }
            val origColor = remember(targetId) { textItem.textColorArgb }
            val origStyle = remember(targetId) { textItem.bgStyle }

            TextEditorSheet(
                initialText = textItem.text,
                initialColorArgb = textItem.textColorArgb,
                initialBgStyle = textItem.bgStyle,
                onLiveChange = { txt, col, sty ->
                    resolvedViewModel?.liveUpdateTextOverlay(targetId, txt, col, sty)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                },
                onDone = { txt, col, sty ->
                    resolvedViewModel?.updateTextOverlay(targetId, txt, col, sty)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextEditor()
                },
                onCancel = {
                    if (isNewTextOverlay) {
                        resolvedViewModel?.discardPendingOverlayUndo()
                        resolvedViewModel?.removeLayerItem(targetId, recordUndo = false)
                    } else {
                        resolvedViewModel?.liveUpdateTextOverlay(targetId, origText, origColor, origStyle)
                        resolvedViewModel?.discardPendingOverlayUndo()
                    }
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextEditor()
                }
            )
        } else {
            onCloseTextEditor()
        }
    }

    // Sticker Picker BottomSheet (Control-Bar extended, full standard emojis & custom stickers)
    if (isStickerSheetVisible) {
        var didCommitSticker by remember { mutableStateOf(false) }

        DisposableEffect(Unit) {
            onDispose {
                if (!didCommitSticker) {
                    resolvedViewModel?.clearTemporaryStickerPreview()
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                }
            }
        }

        StickerPickerSheet(
            onPreviewSticker = { glyph ->
                resolvedViewModel?.previewTemporarySticker(
                    stickerGlyph = glyph,
                    mediaPath = "",
                    isReplaceMode = isStickerReplaceMode,
                    playheadUs = playheadUs
                )
                previewRenderer?.requestRender()
                onWakeFrameDriver()
            },
            onPreviewImageSticker = { filePath ->
                resolvedViewModel?.previewTemporarySticker(
                    stickerGlyph = "",
                    mediaPath = filePath,
                    isReplaceMode = isStickerReplaceMode,
                    playheadUs = playheadUs
                )
                previewRenderer?.requestRender()
                onWakeFrameDriver()
            },
            onClearPreview = {
                resolvedViewModel?.clearTemporaryStickerPreview()
                previewRenderer?.requestRender()
                onWakeFrameDriver()
            },
            onSelectSticker = { glyph ->
                didCommitSticker = true
                val updated = StickerCatalogLogic.addRecentEmoji(recentEmojiStickers, glyph)
                recentEmojiStickers = updated
                CustomStickerStorage.saveRecentEmojis(context, updated)
                resolvedViewModel?.commitTemporaryStickerPreview(
                    stickerGlyph = glyph,
                    mediaPath = "",
                    isReplaceMode = isStickerReplaceMode,
                    playheadUs = playheadUs,
                    durationUs = 3_000_000L
                )
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onCloseStickerPicker()
            },
            onAddImageClick = {
                try {
                    stickerImagePickerLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                } catch (_: Exception) {
                    try {
                        stickerImageFallbackLauncher.launch("image/*")
                    } catch (_: Exception) {
                        Toast.makeText(context, "Cannot open image picker", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = {
                didCommitSticker = false
                resolvedViewModel?.clearTemporaryStickerPreview()
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onCloseStickerPicker()
            },
            isReplaceMode = isStickerReplaceMode,
            customImageStickers = customImageStickerPaths,
            customEmojiStickers = customEmojiStickers,
            recentEmojiStickers = recentEmojiStickers,
            newlyImportedStickerPath = newlyImportedStickerPath,
            onConsumeNewlyImportedSticker = { newlyImportedStickerPath = null },
            onSelectImageSticker = { filePath ->
                didCommitSticker = true
                resolvedViewModel?.commitTemporaryStickerPreview(
                    stickerGlyph = "",
                    mediaPath = filePath,
                    isReplaceMode = isStickerReplaceMode,
                    playheadUs = playheadUs,
                    durationUs = 3_000_000L
                )
                previewRenderer?.requestRender()
                onWakeFrameDriver()
                onCloseStickerPicker()
            },
            onAddCustomEmoji = { raw ->
                val updated = StickerCatalogLogic.addCustomEmoji(customEmojiStickers, raw)
                customEmojiStickers = updated
                CustomStickerStorage.saveCustomEmojis(context, updated)
            },
            onDeleteCustomImageSticker = { path ->
                customImageStickerPaths = customImageStickerPaths.filterNot { it == path }
                coroutineScope.launch(Dispatchers.IO) {
                    CustomStickerStorage.deleteCustomImageSticker(context, path)
                }
            },
            onDeleteCustomEmoji = { glyph ->
                val updated = StickerCatalogLogic.removeCustomEmoji(customEmojiStickers, glyph)
                customEmojiStickers = updated
                CustomStickerStorage.saveCustomEmojis(context, updated)
            }
        )
    }

    // Text Color BottomSheet (Phase 3 Typography Suite)
    if (isTextColorSheetVisible && activeTextOverlayId != null) {
        val targetId = activeTextOverlayId
        val textItem = resolvedViewModel?.getOverlayItem(targetId)
        if (textItem != null) {
            val origTextColor = remember(targetId) { textItem.textColorArgb }
            val origTextAlpha = remember(targetId) { textItem.textAlpha }
            val origLabelColor = remember(targetId) { textItem.labelColorArgb }
            val origLabelAlpha = remember(targetId) { textItem.labelAlpha }
            val origBorderColor = remember(targetId) { textItem.borderColorArgb }
            val origBorderAlpha = remember(targetId) { textItem.borderAlpha }
            val origBorderThickness = remember(targetId) { textItem.borderThickness }
            val origShadowColor = remember(targetId) { textItem.shadowColorArgb }
            val origShadowAlpha = remember(targetId) { textItem.shadowAlpha }

            TextColorSheet(
                initialTextColor = textItem.textColorArgb,
                initialTextAlpha = textItem.textAlpha,
                initialLabelColor = textItem.labelColorArgb,
                initialLabelAlpha = textItem.labelAlpha,
                initialBorderColor = textItem.borderColorArgb,
                initialBorderAlpha = textItem.borderAlpha,
                initialBorderThickness = textItem.borderThickness,
                initialShadowColor = textItem.shadowColorArgb,
                initialShadowAlpha = textItem.shadowAlpha,
                onLiveChange = { tc, ta, lc, la, bc, ba, bt, sc, sa ->
                    resolvedViewModel?.liveUpdateTextColorAndAlpha(targetId, tc, ta, lc, la, bc, ba, sc, sa, bt)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                },
                onDone = { tc, ta, lc, la, bc, ba, bt, sc, sa ->
                    resolvedViewModel?.updateTextColorAndAlpha(targetId, tc, ta, lc, la, bc, ba, sc, sa, bt)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextColor()
                },
                onCancel = {
                    resolvedViewModel?.liveUpdateTextColorAndAlpha(
                        targetId,
                        origTextColor, origTextAlpha,
                        origLabelColor, origLabelAlpha,
                        origBorderColor, origBorderAlpha,
                        origShadowColor, origShadowAlpha,
                        origBorderThickness
                    )
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextColor()
                }
            )
        } else {
            onCloseTextColor()
        }
    }

    // Text Font BottomSheet (Phase 3 Typography Suite)
    if (isTextFontSheetVisible && activeTextOverlayId != null) {
        val targetId = activeTextOverlayId
        val textItem = resolvedViewModel?.getOverlayItem(targetId)
        if (textItem != null) {
            val origFontName = remember(targetId) { textItem.fontName }
            val origCustomPath = remember(targetId) { textItem.customFontPath }

            TextFontSheet(
                initialFontName = textItem.fontName,
                initialCustomFontPath = textItem.customFontPath,
                customFonts = customFontPaths,
                onPickCustomFont = onPickCustomFont,
                onLiveChange = { fontName, customFontPath ->
                    resolvedViewModel?.updateTextFont(targetId, fontName, customFontPath)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                },
                onDone = { fontName, customFontPath ->
                    resolvedViewModel?.updateTextFont(targetId, fontName, customFontPath)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextFont()
                },
                onCancel = {
                    resolvedViewModel?.updateTextFont(targetId, origFontName, origCustomPath)
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextFont()
                }
            )
        } else {
            onCloseTextFont()
        }
    }

    // Text Adjust BottomSheet (Phase 3 Typography Suite)
    if (isTextAdjustSheetVisible && activeTextOverlayId != null) {
        val targetId = activeTextOverlayId
        val textItem = resolvedViewModel?.getOverlayItem(targetId)
        if (textItem != null) {
            val sessionPlayheadUs = remember(targetId) { playheadUs }
            val initialOpacity = remember(targetId) {
                resolvedViewModel.getOverlayTransformAt(targetId, sessionPlayheadUs)?.opacity ?: textItem.transform.opacity
            }
            LaunchedEffect(targetId) {
                resolvedViewModel.beginOverlayEditSession()
            }

            TextAdjustSheet(
                initialTextAlign = textItem.textAlign,
                initialLetterSpacing = textItem.letterSpacing,
                initialLineSpacing = textItem.lineSpacing,
                initialTextAlpha = initialOpacity,
                initialIsBold = textItem.isBold,
                initialIsItalic = textItem.isItalic,
                initialIsUnderline = textItem.isUnderline,
                initialIsUppercase = textItem.isUppercase,
                onLiveChange = { align, letter, line, alpha, bold, italic, underline, uppercase ->
                    resolvedViewModel.liveUpdateTextAdjust(
                        targetId, align, letter, line, alpha,
                        bold, italic, underline, uppercase,
                        playheadUs = sessionPlayheadUs
                    )
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                },
                onDone = { align, letter, line, alpha, bold, italic, underline, uppercase ->
                    resolvedViewModel.updateTextAdjust(
                        targetId, align, letter, line, alpha,
                        bold, italic, underline, uppercase,
                        playheadUs = sessionPlayheadUs
                    )
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextAdjust()
                },
                onCancel = {
                    resolvedViewModel.cancelOverlayEditSession()
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                    onCloseTextAdjust()
                }
            )
        } else {
            onCloseTextAdjust()
        }
    }
}

/**
 * Dedicated Host for Phase 8 Sheets: Overlay Adjust (Opacity/Brightness/Contrast/Saturation) & Auto-Captions.
 * Isolated into a separate composable method to avoid JVM 64KB MethodTooLargeException in EditorScreen.
 */
@Composable
private fun Phase8SheetsHost(
    isOverlayAdjustVisible: Boolean,
    isAutoCaptionsVisible: Boolean,
    selectedOverlayId: String?,
    playheadUs: Long,
    resolvedViewModel: com.flowcut.app.editor.EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    onWakeFrameDriver: () -> Unit,
    onDismissOverlayAdjust: () -> Unit,
    onDismissAutoCaptions: () -> Unit
) {
    if (isOverlayAdjustVisible && selectedOverlayId != null) {
        val overlayItem = resolvedViewModel?.getOverlayItem(selectedOverlayId)
        if (overlayItem != null) {
            LaunchedEffect(selectedOverlayId) {
                resolvedViewModel.beginOverlayEditSession()
            }

            if (overlayItem.type == com.flowcut.app.engine.LayerType.VIDEO ||
                overlayItem.type == com.flowcut.app.engine.LayerType.IMAGE
            ) {
                val initialPipAdjust = remember(selectedOverlayId) {
                    resolvedViewModel.getEffectivePipColorAdjust(overlayItem)
                }
                val originalPipAdjusts = remember(selectedOverlayId) {
                    resolvedViewModel.getAllPipColorAdjusts()
                }
                PipAdjustSheet(
                    initialAdjust = initialPipAdjust,
                    onLiveChange = { adjust, applyToAll ->
                        resolvedViewModel.liveUpdatePipColorAdjust(
                            itemId = selectedOverlayId,
                            adjust = adjust,
                            applyToAllPip = applyToAll,
                            originalPipAdjusts = originalPipAdjusts
                        )
                        previewRenderer?.requestRender()
                        onWakeFrameDriver()
                    },
                    onRevertUncommitted = {
                        resolvedViewModel.cancelOverlayEditSession()
                        previewRenderer?.requestRender()
                        onWakeFrameDriver()
                    },
                    onDone = { adjust, applyToAll ->
                        resolvedViewModel.commitPipColorAdjust(
                            itemId = selectedOverlayId,
                            adjust = adjust,
                            applyToAllPip = applyToAll
                        )
                        previewRenderer?.requestRender()
                        onWakeFrameDriver()
                        onDismissOverlayAdjust()
                    },
                    onDismiss = onDismissOverlayAdjust
                )
            } else {
                val sessionPlayheadUs = remember(selectedOverlayId) { playheadUs }
                val initialOpacity = remember(selectedOverlayId) {
                    resolvedViewModel.getOverlayTransformAt(selectedOverlayId, sessionPlayheadUs)?.opacity ?: overlayItem.transform.opacity
                }

                OverlayAdjustSheet(
                    initialOpacity = initialOpacity,
                    initialBrightness = overlayItem.adjustBrightness,
                    initialContrast = overlayItem.adjustContrast,
                    initialSaturation = overlayItem.adjustSaturation,
                    initialClarity = overlayItem.adjustClarity,
                    initialUhd = overlayItem.adjustUhd,
                    onLiveChange = { op, br, co, sa, cl, uh ->
                        resolvedViewModel.liveUpdateOverlayAdjust(
                            selectedOverlayId, op, br, co, sa, cl, uh,
                            playheadUs = sessionPlayheadUs
                        )
                        previewRenderer?.requestRender()
                        onWakeFrameDriver()
                    },
                    onDone = { op, br, co, sa, cl, uh ->
                        resolvedViewModel.updateOverlayAdjust(
                            selectedOverlayId, op, br, co, sa, cl, uh,
                            playheadUs = sessionPlayheadUs
                        )
                        previewRenderer?.requestRender()
                        onWakeFrameDriver()
                        onDismissOverlayAdjust()
                    },
                    onCancel = {
                        resolvedViewModel.cancelOverlayEditSession()
                        previewRenderer?.requestRender()
                        onWakeFrameDriver()
                        onDismissOverlayAdjust()
                    },
                    sheetSize = EditorSheetSize.LARGE
                )
            }
        } else {
            onDismissOverlayAdjust()
        }
    }

    if (isAutoCaptionsVisible) {
        val selectedItem = selectedOverlayId?.let { resolvedViewModel?.getOverlayItem(it) }
        val audioItem = if (selectedItem?.type == com.flowcut.app.engine.LayerType.AUDIO) selectedItem else null
        val projectDurationUs = resolvedViewModel?.getProjectTotalDurationUs()?.coerceAtLeast(1_000_000L) ?: 1_000_000L
        val spanStartUs = (audioItem?.startUs ?: 0L).coerceAtLeast(0L)
        val spanEndUs = if (audioItem != null && audioItem.endUs > spanStartUs) {
            minOf(audioItem.endUs, projectDurationUs)
        } else {
            projectDurationUs
        }
        AutoCaptionsSheet(
            onGenerateCaptions = { phrases ->
                val added = resolvedViewModel?.generateCaptions(phrases, spanStartUs, spanEndUs) ?: 0
                if (added > 0) {
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                }
            },
            onGenerateFromText = { rawText ->
                val added = resolvedViewModel?.generateCaptionsFromText(rawText, spanStartUs, spanEndUs) ?: 0
                if (added > 0) {
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                }
            },
            onImportTimedCues = { cues, applySpanOffset ->
                val offsetUs = if (applySpanOffset && audioItem != null) spanStartUs else 0L
                val added = resolvedViewModel?.generateTimedCaptions(cues, offsetUs = offsetUs) ?: 0
                if (added > 0) {
                    previewRenderer?.requestRender()
                    onWakeFrameDriver()
                }
            },
            timelineSpanStartUs = spanStartUs,
            timelineSpanEndUs = spanEndUs,
            onDismiss = onDismissAutoCaptions
        )
    }
}

@Composable
private fun OverlappingLayerConflictDialog(
    conflictItemIds: List<String>?,
    allLayers: List<com.flowcut.app.engine.OverlayItem>,
    selectedOverlayId: String?,
    onSelectOverlay: (String) -> Unit,
    onDismiss: () -> Unit
) {
    if (conflictItemIds == null) return
    val conflictItems = remember(conflictItemIds, allLayers) {
        conflictItemIds.mapNotNull { id -> allLayers.firstOrNull { it.id == id } }
    }

    if (conflictItems.isNotEmpty()) {
        FlowCutCustomDialog(
            onDismissRequest = onDismiss,
            title = "Select Layer",
            confirmAction = FlowCutDialogAction(
                label = "Cancel",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = onDismiss
            )
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val rows = conflictItems.chunked(5)
                rows.forEach { rowItems ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        rowItems.forEach { item ->
                            val isSelected = item.id == selectedOverlayId
                            val isText = item.type == com.flowcut.app.engine.LayerType.TEXT
                            val isFilter = item.type == com.flowcut.app.engine.LayerType.FILTER
                            val isEffect = item.type == com.flowcut.app.engine.LayerType.EFFECT
                            val badgeBg = when (item.type) {
                                com.flowcut.app.engine.LayerType.TEXT -> Color(0xFFF59E0B)
                                com.flowcut.app.engine.LayerType.FILTER -> Color(0xFF06B6D4)
                                com.flowcut.app.engine.LayerType.EFFECT -> Color(0xFFA855F7)
                                com.flowcut.app.engine.LayerType.MOSAIC -> Color(0xFFD97706)
                                else -> Color(0xFF68C95B)
                            }

                            Surface(
                                modifier = Modifier
                                    .size(width = 48.dp, height = 34.dp)
                                    .clickable {
                                        onSelectOverlay(item.id)
                                    },
                                shape = FlowCutShapes.Control,
                                color = badgeBg,
                                border = if (isSelected) BorderStroke(2.dp, Color.White) else null
                            ) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isText) {
                                        val textSnippet = if (item.text.isNotBlank()) {
                                            item.text.take(5)
                                        } else "Text"
                                        Text(
                                            text = textSnippet,
                                            color = Color.White,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1
                                        )
                                    } else if (isFilter) {
                                        Text(
                                            text = "F",
                                            color = Color.White,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    } else if (isEffect) {
                                        Text(
                                            text = "E",
                                            color = Color.White,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    } else {
                                        if (item.type == com.flowcut.app.engine.LayerType.STICKER && item.text.isNotBlank() && item.text.length <= 4) {
                                            Text(
                                                text = item.text,
                                                fontSize = 14.sp
                                            )
                                        } else {
                                            Canvas(modifier = Modifier.size(20.dp, 16.dp)) {
                                                val strokeW = 1.4.dp.toPx()
                                                drawRoundRect(
                                                    color = Color.White,
                                                    topLeft = Offset.Zero,
                                                    size = size,
                                                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                                                    style = Stroke(width = strokeW)
                                                )
                                                drawCircle(
                                                    color = Color.White,
                                                    radius = 2.dp.toPx(),
                                                    center = Offset(5.5.dp.toPx(), 5.dp.toPx())
                                                )
                                                val mountainPath = Path().apply {
                                                    moveTo(3.dp.toPx(), size.height - 3.dp.toPx())
                                                    lineTo(9.dp.toPx(), 8.dp.toPx())
                                                    lineTo(13.dp.toPx(), 11.dp.toPx())
                                                    lineTo(17.dp.toPx(), size.height - 3.dp.toPx())
                                                }
                                                drawPath(mountainPath, color = Color.White, style = Stroke(width = strokeW))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.FirstClipThumbnailOverlay(
    isFirstFrameLatched: Boolean,
    clips: List<com.flowcut.app.model.Clip>,
    targetCanvasAspect: Float = 9f / 16f
) {
    if (!USE_NEW_CORE || isFirstFrameLatched || clips.isEmpty()) return
    val firstClipPath = clips.firstOrNull()?.path ?: return
    var thumbBmp by remember(firstClipPath) {
        mutableStateOf(FirstClipThumbnailCache.peek(firstClipPath))
    }
    LaunchedEffect(firstClipPath) {
        if (thumbBmp == null || thumbBmp?.isRecycled == true) {
            val bmp = withContext(Dispatchers.IO) {
                FirstClipThumbnailCache.get(firstClipPath)
            }
            thumbBmp = bmp
        }
    }
    thumbBmp?.let { bmp ->
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val thumbBox = com.flowcut.app.engine.PreviewAspectFitMath.computeCanvasBoxSize(
                containerWidth = maxWidth.value,
                containerHeight = maxHeight.value,
                targetAspect = targetCanvasAspect
            )
            val thumbMod = Modifier.size(thumbBox.width.dp, thumbBox.height.dp)
            val bmpAspect = if (bmp.height > 0) bmp.width.toFloat() / bmp.height.toFloat() else targetCanvasAspect
            val thumbScale = if (com.flowcut.app.engine.PreviewAspectFitMath.shouldSnapCoverMicroMismatch(bmpAspect, targetCanvasAspect)) {
                androidx.compose.ui.layout.ContentScale.Crop
            } else {
                androidx.compose.ui.layout.ContentScale.Fit
            }
            Box(
                modifier = thumbMod
                    .clip(RectangleShape)
            ) {
                androidx.compose.foundation.Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = thumbScale
                )
            }
        }
    }
}

private object FirstClipThumbnailCache {
    private val cache = android.util.LruCache<String, android.graphics.Bitmap>(4)

    fun peek(path: String): android.graphics.Bitmap? {
        if (path.isEmpty()) return null
        val cached = cache.get(path) ?: return null
        if (cached.isRecycled) {
            cache.remove(path)
            return null
        }
        return cached
    }

    fun get(path: String): android.graphics.Bitmap? {
        peek(path)?.let { return it }
        if (path.isEmpty()) return null
        return try {
            val file = java.io.File(path)
            if (!file.exists()) return null
            val bmp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                android.media.ThumbnailUtils.createVideoThumbnail(file, android.util.Size(540, 960), null)
            } else {
                @Suppress("DEPRECATION")
                android.media.ThumbnailUtils.createVideoThumbnail(path, android.provider.MediaStore.Video.Thumbnails.MINI_KIND)
            }
            if (bmp != null) {
                cache.put(path, bmp)
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }
}

@Composable
private fun TransitionSheetHost(
    selectedJunctionIndex: Int?,
    resolvedViewModel: EditorViewModel?,
    snapshotHolder: SnapshotHolder,
    playbackController: PlaybackController,
    frameDriver: FrameDriver?,
    previewRenderer: PreviewRenderer?,
    coroutineScope: CoroutineScope,
    applyToAllState: UniversalApplyToAllState,
    onTriggerApplyToAll: (ApplyToAllRequest) -> Unit,
    onAppliedToAllExternally: (ApplyToAllRequest, UniversalApplyToAllSnapshot?) -> Unit,
    onCancelApplyToAll: (ApplyToAllOperation) -> Unit,
    onDeselectAll: () -> Unit
) {
    if (selectedJunctionIndex == null) return
    val j = selectedJunctionIndex
    val isEligible = resolvedViewModel?.isJunctionTransitionEligible(j) ?: true
    if (!isEligible) {
        LaunchedEffect(j) {
            onDeselectAll()
        }
        return
    }
    val initialMode = resolvedViewModel?.getJunctionTransitionMode(j) ?: 0
    val maxDur = resolvedViewModel?.getMaxTransitionDuration(j) ?: 1000L
    if (maxDur <= 0L) {
        LaunchedEffect(j) {
            onDeselectAll()
        }
        return
    }
    val uiState = resolvedViewModel?.uiState?.collectAsState()?.value
    val defaultDur = (maxDur / 2L).coerceAtLeast(100L)
    val existingDur = uiState?.project?.transitions?.getOrNull(j)?.durationMs
    val initialDur = if (initialMode <= 0 || existingDur == null || existingDur <= 0L) {
        defaultDur
    } else {
        existingDur.coerceIn(100L, maxDur)
    }

    var previewJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(j) {
        onDispose {
            previewJob?.cancel()
            previewJob = null
        }
    }

    fun triggerAutoPreview() {
        previewJob?.cancel()
        val s = snapshotHolder.current
        if (j in 0 until s.main.n - 1 && s.main.dMs[j] > 0L) {
            val transStartUs = msToUs(s.main.startMs[j + 1])
            val transEndUs = msToUs(s.main.endMs[j])
            val totalUs = msToUs(s.main.totalMs)
            val previewStartUs = (transStartUs - 650_000L).coerceAtLeast(0L)
            val previewStopUs = (transEndUs + 400_000L).coerceAtMost(totalUs)
            playbackController.pause()
            playbackController.seekTo(previewStartUs)
            previewRenderer?.requestRender()
            frameDriver?.wake()
            previewJob = coroutineScope.launch {
                // Allow the seek tick and standby Slot B prewarm to settle before starting playback
                withFrameNanos { }
                withFrameNanos { }
                delay(90L)
                if (!isActive) return@launch
                playbackController.play()
                frameDriver?.wake()
                while (isActive) {
                    withFrameNanos { }
                    if (playbackController.playhead.mode != PlayMode.PLAYING) {
                        break
                    }
                    if (playbackController.playhead.timeUs >= previewStopUs) {
                        playbackController.pause()
                        frameDriver?.wake()
                        break
                    }
                }
            }
        }
    }

    TransitionSheet(
        activeJunctionIndex = j,
        initialMode = initialMode,
        initialDurationMs = initialDur,
        maxDurationMs = maxDur,
        onTransitionChanged = { mode, durMs ->
            resolvedViewModel?.setTransitionLive(j, mode, durMs)
            resolvedViewModel?.let { vm ->
                snapshotHolder.current = vm.getSnapshot()
            }
            previewRenderer?.requestRender()
            frameDriver?.wake()
            onTriggerApplyToAll(
                ApplyToAllRequest(
                    operation = ApplyToAllOperation.TRANSITION,
                    sourceJunctionIndex = j,
                    transitionModeOverride = mode,
                    transitionDurationMsOverride = durMs
                )
            )
            if (mode > 0) {
                triggerAutoPreview()
            } else {
                previewJob?.cancel()
                playbackController.pause()
            }
        },
        onDurationLiveChanged = { mode, durMs ->
            previewJob?.cancel()
            playbackController.pause()
            resolvedViewModel?.setTransitionLive(j, mode, durMs)
            resolvedViewModel?.let { vm ->
                val snap = vm.getSnapshot()
                snapshotHolder.current = snap
                if (j in 0 until snap.main.n - 1 && snap.main.dMs[j] > 0L) {
                    val midUs = (msToUs(snap.main.startMs[j + 1]) + msToUs(snap.main.endMs[j])) / 2L
                    playbackController.seekTo(midUs)
                }
            }
            previewRenderer?.requestRender()
            frameDriver?.wake()
            onTriggerApplyToAll(
                ApplyToAllRequest(
                    operation = ApplyToAllOperation.TRANSITION,
                    sourceJunctionIndex = j,
                    transitionModeOverride = mode,
                    transitionDurationMsOverride = durMs
                )
            )
        },
        onApplyToAll = { mode, durMs ->
            previewJob?.cancel()
            previewJob = null
            val preSnap = resolvedViewModel?.captureAllTransitions()?.let { (prevT, prevM) ->
                UniversalApplyToAllSnapshot.Transitions(j, prevT, prevM)
            }
            resolvedViewModel?.commitApplyTransitionToAll(mode, durMs)
            resolvedViewModel?.let { vm ->
                snapshotHolder.current = vm.getSnapshot()
            }
            previewRenderer?.requestRender()
            frameDriver?.wake()
            onAppliedToAllExternally(
                ApplyToAllRequest(
                    operation = ApplyToAllOperation.TRANSITION,
                    sourceJunctionIndex = j,
                    transitionModeOverride = mode,
                    transitionDurationMsOverride = durMs
                ),
                preSnap
            )
            onDeselectAll()
        },
        onDone = { mode, durMs ->
            previewJob?.cancel()
            previewJob = null
            resolvedViewModel?.setTransitionLive(j, mode, durMs)
            resolvedViewModel?.commitTransition(j, mode, durMs)
            resolvedViewModel?.let { vm ->
                snapshotHolder.current = vm.getSnapshot()
            }
            previewRenderer?.requestRender()
            frameDriver?.wake()
            onTriggerApplyToAll(
                ApplyToAllRequest(
                    operation = ApplyToAllOperation.TRANSITION,
                    sourceJunctionIndex = j,
                    transitionModeOverride = mode,
                    transitionDurationMsOverride = durMs
                )
            )
            onDeselectAll()
        },
        onCancel = {
            previewJob?.cancel()
            val alreadyAppliedViaPreview =
                applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.TRANSITION
            if (!alreadyAppliedViaPreview) {
                resolvedViewModel?.cancelTransition()
                onCancelApplyToAll(ApplyToAllOperation.TRANSITION)
            }
            resolvedViewModel?.let { vm ->
                snapshotHolder.current = vm.getSnapshot()
            }
            previewRenderer?.requestRender()
            frameDriver?.wake()
            onDeselectAll()
        },
        onDismiss = {
            previewJob?.cancel()
            val alreadyAppliedViaPreview =
                applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.TRANSITION
            if (!alreadyAppliedViaPreview) {
                resolvedViewModel?.cancelTransition()
                onCancelApplyToAll(ApplyToAllOperation.TRANSITION)
            }
            resolvedViewModel?.let { vm ->
                snapshotHolder.current = vm.getSnapshot()
            }
            previewRenderer?.requestRender()
            frameDriver?.wake()
            onDeselectAll()
        }
    )
}

/**
 * Transparent touch-consuming barrier that intercepts all pointer events
 * when [blocked] is true. Emits nothing when [blocked] is false.
 */
@Composable
private fun TouchBlocker(
    blocked: Boolean,
    modifier: Modifier = Modifier
) {
    if (blocked) {
        Box(
            modifier = modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        )
    }
}

/**
 * Top App Bar with back button, project title, aspect ratio badge, export button,
 * and touch-blocking overlay when loader is active.
 */
@Composable
private fun EditorTopBar(
    projectTitle: String = "Project 1",
    hasClips: Boolean,
    isLoaderActive: Boolean = false,
    colors: FlowCutColors,
    aspectRatioLabel: String = "9:16",
    onRatioClick: () -> Unit = {},
    onRenameProject: (String) -> Unit = {},
    onBackClick: () -> Unit,
    onExportButtonClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameDraftText by remember(projectTitle) { mutableStateOf(projectTitle) }

    if (showRenameDialog) {
        FlowCutCustomDialog(
            onDismissRequest = { showRenameDialog = false },
            title = "Rename Project",
            confirmAction = FlowCutDialogAction(
                label = "Save",
                role = FlowCutDialogActionRole.PRIMARY,
                enabled = renameDraftText.trim().isNotEmpty(),
                onClick = {
                    val trimmed = renameDraftText.trim()
                    if (trimmed.isNotEmpty()) onRenameProject(trimmed)
                    showRenameDialog = false
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Cancel",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { showRenameDialog = false }
            )
        ) {
            FlowCutDialogTextField(
                value = renameDraftText,
                onValueChange = { if (it.length <= 40) renameDraftText = it },
                placeholder = "Project name"
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) { onBackClick() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(22.dp)
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = projectTitle,
                    color = colors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            renameDraftText = projectTitle
                            showRenameDialog = true
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                )
            }

            Box(
                modifier = Modifier
                    .widthIn(min = 48.dp)
                    .clip(FlowCutShapes.Control)
                    .background(Color(0xFF24242A), FlowCutShapes.Control)
                    .clickable { onRatioClick() }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = aspectRatioLabel,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            FlowCutGradientButton(
                onClick = {
                    if (!hasClips) {
                        Toast.makeText(context, "Add clips first", Toast.LENGTH_SHORT).show()
                    } else {
                        onExportButtonClick()
                    }
                },
                shape = FlowCutShapes.Control,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Text(
                    text = "Export",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
        TouchBlocker(blocked = isLoaderActive, modifier = Modifier.matchParentSize())
    }
}

/**
 * On-Preview Free Transform Gestures overlay when a clip is selected.
 */
@Composable
private fun PreviewClipTransformOverlay(
    activeClipId: String,
    activeClip: com.flowcut.app.model.Clip?,
    selectedClipIndex: Int,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    triggerApplyToAllPill: () -> Unit,
    targetCanvasAspect: Float = 9f / 16f,
    modifier: Modifier = Modifier
) {
    val hapticFeedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    var isTransforming by remember { mutableStateOf(false) }
    var guideSnapCenterX by remember { mutableStateOf(false) }
    var guideSnapCenterY by remember { mutableStateOf(false) }
    var guideSnapEdgeLeft by remember { mutableStateOf(false) }
    var guideSnapEdgeRight by remember { mutableStateOf(false) }
    var guideSnapEdgeTop by remember { mutableStateOf(false) }
    var guideSnapEdgeBottom by remember { mutableStateOf(false) }
    var guideBadgeText by remember { mutableStateOf<String?>(null) }

    val currentCanvasAspect by rememberUpdatedState(targetCanvasAspect)
    val currentViewModel by rememberUpdatedState(resolvedViewModel)
    val currentClip by rememberUpdatedState(activeClip)

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(selectedClipIndex, activeClipId) {
                var lastTapTimeMs = 0L
                var lastTapPosition = Offset.Zero

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downTime = System.currentTimeMillis()
                    val downPos = down.position
                    var isDragOrTransform = false

                    val initialTransform = currentViewModel?.getClipTransform(activeClipId)
                        ?: PreviewRenderer.getClipTransform(activeClipId)

                    var rawPanX = initialTransform.panX
                    var rawPanY = initialTransform.panY
                    var rawScale = initialTransform.scale
                    var rawRotationDeg = initialTransform.rotationDeg
                    val isFlippedH = initialTransform.isFlippedH

                    var currentTransform = initialTransform

                    var totalMovedPx = 0f

                    var prevSnapCenterX = false
                    var prevSnapCenterY = false
                    var prevSnapEdgeLeft = false
                    var prevSnapEdgeRight = false
                    var prevSnapEdgeTop = false
                    var prevSnapEdgeBottom = false
                    var prevSnapScale100 = false
                    var prevSnapRotationCardinal = false

                    do {
                        val event = awaitPointerEvent()
                        val pressedList = event.changes.filter { it.pressed }
                        if (pressedList.isEmpty()) break

                        val outerW = size.width.toFloat().coerceAtLeast(1f)
                        val outerH = size.height.toFloat().coerceAtLeast(1f)
                        val containerAspect = if (outerH > 0f) outerW / outerH else 1f
                        val aScreen = currentCanvasAspect
                        val previewW: Float
                        val previewH: Float
                        if (aScreen > containerAspect) {
                            previewW = outerW
                            previewH = (outerW / aScreen).coerceAtMost(outerH).coerceAtLeast(1f)
                        } else {
                            previewH = outerH
                            previewW = (outerH * aScreen).coerceAtMost(outerW).coerceAtLeast(1f)
                        }

                        if (pressedList.size == 1) {
                            val p = pressedList[0]
                            val dx = p.position.x - p.previousPosition.x
                            val dy = p.position.y - p.previousPosition.y
                            val moveDist = kotlin.math.sqrt(dx * dx + dy * dy)
                            totalMovedPx += moveDist

                            if (totalMovedPx > 10f) {
                                isDragOrTransform = true
                                p.consume()

                                rawPanX = (rawPanX + dx / previewW).coerceIn(-1.5f, 1.5f)
                                rawPanY = (rawPanY - dy / previewH).coerceIn(-1.5f, 1.5f)
                            }
                        } else if (pressedList.size >= 2) {
                            isDragOrTransform = true
                            val p1 = pressedList[0]
                            val p2 = pressedList[1]
                            p1.consume()
                            p2.consume()

                            val prevPos1 = p1.previousPosition
                            val prevPos2 = p2.previousPosition
                            val currPos1 = p1.position
                            val currPos2 = p2.position

                            // 1. Pan (centroid delta)
                            val prevCenter = (prevPos1 + prevPos2) / 2f
                            val currCenter = (currPos1 + currPos2) / 2f
                            val dPan = currCenter - prevCenter
                            rawPanX = (rawPanX + dPan.x / previewW).coerceIn(-1.5f, 1.5f)
                            rawPanY = (rawPanY - dPan.y / previewH).coerceIn(-1.5f, 1.5f)

                            // 2. Zoom (distance ratio)
                            val prevDist = (prevPos1 - prevPos2).getDistance()
                            val currDist = (currPos1 - currPos2).getDistance()
                            val zoomRatio = if (prevDist > 1f) currDist / prevDist else 1f
                            rawScale = (rawScale * zoomRatio).coerceIn(0.25f, 5.0f)

                            // 3. Twist (rotation delta)
                            val prevAngle = Math.toDegrees(kotlin.math.atan2((prevPos2.y - prevPos1.y).toDouble(), (prevPos2.x - prevPos1.x).toDouble())).toFloat()
                            val currAngle = Math.toDegrees(kotlin.math.atan2((currPos2.y - currPos1.y).toDouble(), (currPos2.x - currPos1.x).toDouble())).toFloat()
                            var angleDelta = currAngle - prevAngle
                            while (angleDelta > 180f) angleDelta -= 360f
                            while (angleDelta < -180f) angleDelta += 360f
                            rawRotationDeg += angleDelta
                        }

                        if (isDragOrTransform) {
                            // --- Compute Snapping from Raw Accumulators ---
                            // 1. Rotation Snap
                            val normRot = ((rawRotationDeg % 360f) + 360f) % 360f
                            val nearestCardinal = (Math.round(normRot / 90f) * 90f).toFloat()
                            val diffRot = kotlin.math.abs(normRot - nearestCardinal)
                            val snapRotationCardinal = diffRot <= 3.0f
                            val snappedRotationDeg = if (snapRotationCardinal) (nearestCardinal % 360f) else rawRotationDeg

                            // 2. Scale Snap (smooth magnetic snap within tight 0.03f threshold)
                            val diffScale = kotlin.math.abs(rawScale - 1.0f)
                            val snapScale100 = diffScale < 0.03f
                            val snappedScale = if (snapScale100) 1.0f else rawScale

                            // 3. Effective Dimensions for Edge Snapping (True FIT-mode matching PreviewRenderer)
                            val dispW = currentClip?.displayWidth ?: 1080
                            val dispH = currentClip?.displayHeight ?: 1920
                            val aClip = PreviewRenderer.computeVideoAspect(dispW, dispH, currentTransform).coerceAtLeast(0.01f)

                            val cardinalAngle = ((Math.round(snappedRotationDeg / 90f) * 90) % 360 + 360) % 360
                            val isRot90or270 = (cardinalAngle == 90 || cardinalAngle == 270) && kotlin.math.abs(snappedRotationDeg - cardinalAngle) < 15f
                            val effAspect = if (isRot90or270) (1.0f / aClip) else aClip

                            // True FIT-mode: when effAspect >= aScreen, width fits canvas (hw = 0.5f), height letterboxed (hh = 0.5f * (aScreen / effAspect))
                            val baseHw = if (effAspect >= aScreen) 0.5f else 0.5f * (effAspect / aScreen)
                            val baseHh = if (effAspect >= aScreen) 0.5f * (aScreen / effAspect) else 0.5f
                            val hw = baseHw * snappedScale
                            val hh = baseHh * snappedScale

                            // Target pan offsets for edge flush alignment
                            val targetPanXLeft = hw - 0.5f
                            val targetPanXRight = 0.5f - hw
                            val targetPanYBottom = hh - 0.5f
                            val targetPanYTop = 0.5f - hh

                            // 4. Center & Edge Snap for panX
                            var snappedPanX = rawPanX
                            var snapCenterX = false
                            var snapEdgeLeft = false
                            var snapEdgeRight = false

                            if (kotlin.math.abs(rawPanX) < 0.035f) {
                                snappedPanX = 0f
                                snapCenterX = true
                            } else if (kotlin.math.abs(rawPanX - targetPanXLeft) < 0.035f) {
                                snappedPanX = targetPanXLeft
                                snapEdgeLeft = true
                            } else if (kotlin.math.abs(rawPanX - targetPanXRight) < 0.035f) {
                                snappedPanX = targetPanXRight
                                snapEdgeRight = true
                            }

                            // 5. Center & Edge Snap for panY
                            var snappedPanY = rawPanY
                            var snapCenterY = false
                            var snapEdgeBottom = false
                            var snapEdgeTop = false

                            if (kotlin.math.abs(rawPanY) < 0.035f) {
                                snappedPanY = 0f
                                snapCenterY = true
                            } else if (kotlin.math.abs(rawPanY - targetPanYBottom) < 0.035f) {
                                snappedPanY = targetPanYBottom
                                snapEdgeBottom = true
                            } else if (kotlin.math.abs(rawPanY - targetPanYTop) < 0.035f) {
                                snappedPanY = targetPanYTop
                                snapEdgeTop = true
                            }

                            // --- Haptic Feedback Tick on State Transition ---
                            val newlySnapped = (!prevSnapCenterX && snapCenterX) ||
                                    (!prevSnapCenterY && snapCenterY) ||
                                    (!prevSnapEdgeLeft && snapEdgeLeft) ||
                                    (!prevSnapEdgeRight && snapEdgeRight) ||
                                    (!prevSnapEdgeTop && snapEdgeTop) ||
                                    (!prevSnapEdgeBottom && snapEdgeBottom) ||
                                    (!prevSnapScale100 && snapScale100) ||
                                    (!prevSnapRotationCardinal && snapRotationCardinal)

                            if (newlySnapped) {
                                try {
                                    hapticFeedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                } catch (_: Throwable) {}
                            }

                            prevSnapCenterX = snapCenterX
                            prevSnapCenterY = snapCenterY
                            prevSnapEdgeLeft = snapEdgeLeft
                            prevSnapEdgeRight = snapEdgeRight
                            prevSnapEdgeTop = snapEdgeTop
                            prevSnapEdgeBottom = snapEdgeBottom
                            prevSnapScale100 = snapScale100
                            prevSnapRotationCardinal = snapRotationCardinal

                            // --- Update Compose Guide Overlay State ---
                            isTransforming = true
                            guideSnapCenterX = snapCenterX
                            guideSnapCenterY = snapCenterY
                            guideSnapEdgeLeft = snapEdgeLeft
                            guideSnapEdgeRight = snapEdgeRight
                            guideSnapEdgeTop = snapEdgeTop
                            guideSnapEdgeBottom = snapEdgeBottom

                            // Badge text: show rotation or scale
                            guideBadgeText = when {
                                snapRotationCardinal -> "${snappedRotationDeg.toInt()}°"
                                snapScale100 -> "100%"
                                pressedList.size >= 2 && kotlin.math.abs(rawRotationDeg - initialTransform.rotationDeg) > 1.5f ->
                                    "${Math.round(snappedRotationDeg)}°"
                                pressedList.size >= 2 && kotlin.math.abs(rawScale - initialTransform.scale) > 0.03f ->
                                    "${Math.round(snappedScale * 100f)}%"
                                else -> null
                            }

                            currentTransform = currentTransform.copy(
                                scale = snappedScale,
                                panX = snappedPanX,
                                panY = snappedPanY,
                                rotationDeg = snappedRotationDeg,
                                isFlippedH = isFlippedH
                            )
                            PreviewRenderer.setClipTransform(activeClipId, currentTransform)
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                        }
                    } while (true)

                    // Clear visual guides immediately on gesture end
                    isTransforming = false
                    guideSnapCenterX = false
                    guideSnapCenterY = false
                    guideSnapEdgeLeft = false
                    guideSnapEdgeRight = false
                    guideSnapEdgeTop = false
                    guideSnapEdgeBottom = false
                    guideBadgeText = null

                    // Gesture completed (all fingers up)
                    if (isDragOrTransform) {
                        currentViewModel?.commitClipTransform(selectedClipIndex, currentTransform)
                        if (USE_NEW_CORE) {
                            currentViewModel?.let { vm ->
                                snapshotHolder.current = vm.getSnapshot()
                            }
                        }
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                        triggerApplyToAllPill()
                    } else {
                        // Check for double-tap
                        val upTime = System.currentTimeMillis()
                        val tapDuration = upTime - downTime
                        val tapDist = (downPos - lastTapPosition).getDistance()

                        if (tapDuration < 300L && (upTime - lastTapTimeMs) < 350L && tapDist < 60f) {
                            // Double-tap detected: reset transform!
                            val resetTransform = currentTransform.copy(
                                scale = 1.0f,
                                panX = 0f,
                                panY = 0f,
                                rotationDeg = 0f
                            )
                            currentViewModel?.commitClipTransform(selectedClipIndex, resetTransform)
                            if (USE_NEW_CORE) {
                                currentViewModel?.let { vm ->
                                    snapshotHolder.current = vm.getSnapshot()
                                }
                            }
                            PreviewRenderer.setClipTransform(activeClipId, resetTransform)
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                            triggerApplyToAllPill()
                            lastTapTimeMs = 0L
                        } else if (tapDuration < 300L) {
                            lastTapTimeMs = upTime
                            lastTapPosition = downPos
                        }
                    }
                }
            }
    ) {
        // Aspect-locked Guide Overlay Canvas & Badge
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val guideBox = com.flowcut.app.engine.PreviewAspectFitMath.computeCanvasBoxSize(
                containerWidth = maxWidth.value,
                containerHeight = maxHeight.value,
                targetAspect = targetCanvasAspect
            )
            val guideMod = Modifier.size(guideBox.width.dp, guideBox.height.dp)
            Box(
                modifier = guideMod
            ) {
                if (isTransforming) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokeWidth1_5 = 1.5.dp.toPx()
                        val strokeWidth2 = 2.dp.toPx()
                        val cyanColor = Color(0xFF00E5FF)

                        // Vertical Center Guide
                        if (guideSnapCenterX) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(size.width / 2f, 0f),
                                end = Offset(size.width / 2f, size.height),
                                strokeWidth = strokeWidth1_5
                            )
                        }

                        // Horizontal Center Guide
                        if (guideSnapCenterY) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(0f, size.height / 2f),
                                end = Offset(size.width, size.height / 2f),
                                strokeWidth = strokeWidth1_5
                            )
                        }

                        // Edge Guides (inset by strokeWidth2 / 2f so the entire 2dp stroke is visible)
                        if (guideSnapEdgeLeft) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(strokeWidth2 / 2f, 0f),
                                end = Offset(strokeWidth2 / 2f, size.height),
                                strokeWidth = strokeWidth2
                            )
                        }
                        if (guideSnapEdgeRight) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(size.width - strokeWidth2 / 2f, 0f),
                                end = Offset(size.width - strokeWidth2 / 2f, size.height),
                                strokeWidth = strokeWidth2
                            )
                        }
                        if (guideSnapEdgeTop) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(0f, strokeWidth2 / 2f),
                                end = Offset(size.width, strokeWidth2 / 2f),
                                strokeWidth = strokeWidth2
                            )
                        }
                        if (guideSnapEdgeBottom) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(0f, size.height - strokeWidth2 / 2f),
                                end = Offset(size.width, size.height - strokeWidth2 / 2f),
                                strokeWidth = strokeWidth2
                            )
                        }
                    }

                    // Rotation / Scale live readout (cardless)
                    if (guideBadgeText != null) {
                        PreviewTransformReadout(
                            text = guideBadgeText!!,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewOverlayTransformBox(
    activeOverlayId: String,
    activeOverlay: com.flowcut.app.engine.OverlayItem,
    targetCanvasAspect: Float,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: com.flowcut.app.engine.PreviewRenderer?,
    frameDriver: com.flowcut.app.engine.FrameDriver?,
    playbackController: com.flowcut.app.core.playback.PlaybackController,
    animEvaluator: com.flowcut.app.engine.AnimatedTransformEvaluator,
    frameTick: androidx.compose.runtime.MutableLongState,
    isTextToolbarActive: Boolean,
    onDeselectOverlay: () -> Unit,
    onDeleteOverlay: () -> Unit,
    onEditTextOverlay: (String) -> Unit,
    onDuplicateOverlay: () -> Unit
) {
    val hapticFeedback = LocalHapticFeedback.current

    var isTransforming by remember { mutableStateOf(false) }
    var guideSnapCenterX by remember { mutableStateOf(false) }
    var guideSnapCenterY by remember { mutableStateOf(false) }
    var guideSnapEdgeLeft by remember { mutableStateOf(false) }
    var guideSnapEdgeRight by remember { mutableStateOf(false) }
    var guideSnapEdgeTop by remember { mutableStateOf(false) }
    var guideSnapEdgeBottom by remember { mutableStateOf(false) }
    var guideBadgeText by remember { mutableStateOf<String?>(null) }

    val activeOverlayContentHash = remember(activeOverlay) {
        previewRenderer?.overlayTextureCache?.computeContentHash(activeOverlay) ?: activeOverlay.hashCode()
    }
    val measuredActiveTextAspect = remember(activeOverlay.id, activeOverlayContentHash) {
        if (activeOverlay.type == com.flowcut.app.engine.LayerType.TEXT) {
            previewRenderer?.overlayTextureCache?.getBakedAspectRatio(activeOverlay)
                ?: runCatching { previewRenderer?.overlayTextureCache?.measureTextAspectRatio(activeOverlay) }.getOrNull()
        } else {
            null
        }
    }

    val currentOverlayState by rememberUpdatedState(activeOverlay)
    val currentCanvasAspectState by rememberUpdatedState(targetCanvasAspect)
    val currentViewModelState by rememberUpdatedState(resolvedViewModel)
    val currentMeasuredTextAspectState by rememberUpdatedState(measuredActiveTextAspect)
    val currentTextToolbarActive by rememberUpdatedState(isTextToolbarActive)
    val currentOnDeselect by rememberUpdatedState(onDeselectOverlay)
    val currentOnDelete by rememberUpdatedState(onDeleteOverlay)
    val currentOnEditText by rememberUpdatedState(onEditTextOverlay)
    val currentOnDuplicate by rememberUpdatedState(onDuplicateOverlay)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(activeOverlayId) {
                var lastTapTimeMs = 0L
                var lastTapPosition = Offset.Zero

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downTime = System.currentTimeMillis()
                    val downPos = down.position
                    var isDragOrTransform = false

                    val curOverlay = currentOverlayState
                    val curAspect = currentCanvasAspectState
                    val curVm = currentViewModelState

                    val currentPlayheadUs = playbackController.playhead.timeUs
                    // Copy evaluated transform so Canvas.onDraw never mutates our gesture baseline
                    val visualTransform = animEvaluator.evaluate(curOverlay, currentPlayheadUs).copy()
                    val initialTransform = if (curOverlay.keyframes.isNotEmpty()) {
                        // Evaluate keyframes without transient IN/OUT/LOOP offsets so dragging never bakes animation offsets into keyframes
                        if (curOverlay.animInType != 0 || curOverlay.animOutType != 0 || curOverlay.animLoopType != 0) {
                            animEvaluator.evaluate(
                                curOverlay.copy(animInType = 0, animOutType = 0, animLoopType = 0),
                                currentPlayheadUs
                            ).copy()
                        } else {
                            visualTransform.copy()
                        }
                    } else {
                        curOverlay.transform.copy()
                    }

                    var rawPanX = initialTransform.panX
                    var rawPanY = initialTransform.panY
                    var rawScale = initialTransform.scale
                    var rawRotationDeg = initialTransform.rotationDeg
                    val isFlippedH = initialTransform.isFlippedH

                    var currentTransform = initialTransform.copy()
                    var totalMovedPx = 0f

                    val outerW = size.width.toFloat().coerceAtLeast(1f)
                    val outerH = size.height.toFloat().coerceAtLeast(1f)
                    val viewport = PreviewOverlayBoxMath.computePreviewViewport(outerW, outerH, curAspect)
                    val previewW = viewport.width
                    val previewH = viewport.height

                    val aTex = PreviewOverlayBoxMath.resolveOverlayTextureAspect(curOverlay) { ov ->
                        previewRenderer?.overlayTextureCache?.getBakedAspectRatio(ov)
                            ?: currentMeasuredTextAspectState
                    }
                    val textPadPx = 4.dp.toPx()
                    val minBoxWPx = 64.dp.toPx()
                    val minBoxHPx = 44.dp.toPx()
                    val minHandleSepPx = 56.dp.toPx()

                    // Hit-test handles against the visually rendered transform (matches Canvas 1:1)
                    val visualMetrics = PreviewOverlayBoxMath.computeQuadMetrics(
                        itemType = curOverlay.type,
                        transform = visualTransform,
                        textureAspect = aTex,
                        canvasAspect = curAspect,
                        viewport = viewport,
                        textPadPx = textPadPx,
                        minBoxWPx = minBoxWPx,
                        minBoxHPx = minBoxHPx,
                        minHandleSeparationPx = minHandleSepPx
                    )
                    val handles = PreviewOverlayBoxMath.computeHandlePositions(
                        metrics = visualMetrics,
                        rotationDeg = visualTransform.rotationDeg
                    )
                    val hitRadius = 28.dp.toPx()
                    var activeHandle = PreviewOverlayBoxMath.hitTestHandle(
                        tapPos = downPos,
                        handles = handles,
                        itemType = curOverlay.type,
                        hitRadiusPx = hitRadius
                    )
                    val centerOffset = Offset(visualMetrics.centerX, visualMetrics.centerY)
                    val minAnchorDistPx = 16.dp.toPx()
                    val minRotateRadiusPx = 12.dp.toPx()
                    val tapMoveSlopPx = 10.dp.toPx()
                    val handleMoveSlopPx = 3.dp.toPx()
                    val doubleTapDistPx = 28.dp.toPx()

                    // Right-Mid Circular Button (●) on Text overlays adjusts Text Width & real-time Word Wrapping
                    val isTextWrapDrag = activeHandle == PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE &&
                        curOverlay.type == com.flowcut.app.engine.LayerType.TEXT
                    val initialTextLayout = if (isTextWrapDrag) {
                        runCatching { previewRenderer?.overlayTextureCache?.measureTextLayoutMetrics(curOverlay) }.getOrNull()
                    } else {
                        null
                    }
                    val initialBaseTransform = curOverlay.transform.copy()
                    val initialKeyframes = curOverlay.keyframes.toList()
                    var lastAppliedWrapWidthPx = curOverlay.intrinsicWidth
                    var lastWrapScaleMultiplier = 1.0f
                    var lastWrapLineCount = initialTextLayout?.lineCount ?: 1
                    var didUpdateTextWrap = false

                    var prevSnapCenterX = false
                    var prevSnapCenterY = false
                    var prevSnapEdgeLeft = false
                    var prevSnapEdgeRight = false
                    var prevSnapEdgeTop = false
                    var prevSnapEdgeBottom = false
                    var prevSnapScale100 = false
                    var prevSnapRotationCardinal = false

                    do {
                        val event = awaitPointerEvent()
                        val pressedList = event.changes.filter { it.pressed }
                        if (pressedList.isEmpty()) break

                        val isMultiTouch = pressedList.size >= 2
                        if (isMultiTouch && activeHandle != PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE &&
                            activeHandle != PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE) {
                            // Smoothly promote to 2-finger pinch/rotate/pan on the body
                            activeHandle = PreviewOverlayBoxMath.HANDLE_BODY
                        }

                        if (pressedList.size == 1) {
                            val p = pressedList[0]
                            val dx = p.position.x - p.previousPosition.x
                            val dy = p.position.y - p.previousPosition.y
                            val moveDist = kotlin.math.sqrt(dx * dx + dy * dy)
                            totalMovedPx += moveDist

                            when (activeHandle) {
                                PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE -> {
                                    if (totalMovedPx > handleMoveSlopPx) {
                                        isDragOrTransform = true
                                        p.consume()

                                        rawScale = PreviewOverlayBoxMath.computeBottomRightHandleScale(
                                            initialScale = initialTransform.scale,
                                            center = centerOffset,
                                            downPos = downPos,
                                            currPos = p.position,
                                            minAnchorDistPx = minAnchorDistPx
                                        )
                                        rawRotationDeg += PreviewOverlayBoxMath.computeRotationDeltaDeg(
                                            center = centerOffset,
                                            prevPos = p.previousPosition,
                                            currPos = p.position,
                                            minRadiusPx = minRotateRadiusPx
                                        )
                                    }
                                }
                                PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE -> {
                                    if (totalMovedPx > handleMoveSlopPx) {
                                        isDragOrTransform = true
                                        p.consume()

                                        if (isTextWrapDrag && initialTextLayout != null) {
                                            val desiredWrapWidthPx = PreviewOverlayBoxMath.computeDesiredTextWrapWidthPx(
                                                downPos = downPos,
                                                currPos = p.position,
                                                rotationDeg = visualTransform.rotationDeg,
                                                initialQuadWidthPx = visualMetrics.rawQuadW,
                                                initialBmpWidthPx = initialTextLayout.bmpW,
                                                initialPadXPx = initialTextLayout.padX,
                                                effScale = initialTextLayout.effScale,
                                                minWrapWidthPx = initialTextLayout.minWrapWidthPx,
                                                maxWrapWidthPx = initialTextLayout.maxWrapWidthPx
                                            )
                                            if (!didUpdateTextWrap || desiredWrapWidthPx != lastAppliedWrapWidthPx) {
                                                val newLayout = runCatching {
                                                    previewRenderer?.overlayTextureCache?.measureTextLayoutMetrics(
                                                        curOverlay,
                                                        overrideWrapWidthPx = desiredWrapWidthPx
                                                    )
                                                }.getOrNull()
                                                if (newLayout != null) {
                                                    val compensatedVisualScale = PreviewOverlayBoxMath.computeConstantFontScale(
                                                        initialScale = initialTransform.scale,
                                                        initialBmpW = initialTextLayout.bmpW,
                                                        initialBmpH = initialTextLayout.bmpH,
                                                        newBmpW = newLayout.bmpW,
                                                        newBmpH = newLayout.bmpH,
                                                        canvasAspect = curAspect
                                                    )
                                                    val scaleMultiplier = if (initialTransform.scale > 0.0001f) {
                                                        compensatedVisualScale / initialTransform.scale
                                                    } else {
                                                        1.0f
                                                    }
                                                    if (didUpdateTextWrap && newLayout.lineCount != lastWrapLineCount) {
                                                        try {
                                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        } catch (_: Throwable) {}
                                                    }
                                                    lastAppliedWrapWidthPx = desiredWrapWidthPx
                                                    lastWrapScaleMultiplier = scaleMultiplier
                                                    lastWrapLineCount = newLayout.lineCount
                                                    didUpdateTextWrap = true

                                                    isTransforming = true
                                                    guideBadgeText = PreviewOverlayBoxMath.formatTextWrapBadge(newLayout.lineCount)

                                                    curVm?.setTextWrapWidthLive(
                                                        itemId = activeOverlayId,
                                                        wrapWidthPx = desiredWrapWidthPx,
                                                        baseTransform = initialBaseTransform,
                                                        baseKeyframes = initialKeyframes,
                                                        scaleMultiplier = scaleMultiplier
                                                    )
                                                    previewRenderer?.requestRender()
                                                    frameDriver?.wake()
                                                }
                                            } else {
                                                isTransforming = true
                                                guideBadgeText = PreviewOverlayBoxMath.formatTextWrapBadge(lastWrapLineCount)
                                            }
                                        } else {
                                            rawScale = PreviewOverlayBoxMath.computeRightMidHandleScale(
                                                initialScale = initialTransform.scale,
                                                center = centerOffset,
                                                downPos = downPos,
                                                currPos = p.position,
                                                rotationDeg = initialTransform.rotationDeg,
                                                minAnchorProjPx = minAnchorDistPx
                                            )
                                        }
                                    }
                                }
                                PreviewOverlayBoxMath.HANDLE_DELETE,
                                PreviewOverlayBoxMath.HANDLE_EDIT_TEXT,
                                PreviewOverlayBoxMath.HANDLE_DUPLICATE -> {
                                    if (totalMovedPx > tapMoveSlopPx) {
                                        isDragOrTransform = true
                                    }
                                }
                                else -> { // HANDLE_BODY: 1-finger Pan
                                    if (totalMovedPx > tapMoveSlopPx) {
                                        isDragOrTransform = true
                                        p.consume()

                                        rawPanX = (rawPanX + dx / previewW).coerceIn(-1.5f, 1.5f)
                                        rawPanY = (rawPanY - dy / previewH).coerceIn(-1.5f, 1.5f)
                                    }
                                }
                            }
                        } else if (pressedList.size >= 2 && activeHandle == PreviewOverlayBoxMath.HANDLE_BODY) {
                            isDragOrTransform = true
                            val p1 = pressedList[0]
                            val p2 = pressedList[1]
                            p1.consume()
                            p2.consume()

                            val prevPos1 = p1.previousPosition
                            val prevPos2 = p2.previousPosition
                            val currPos1 = p1.position
                            val currPos2 = p2.position

                            // 1. Pan (centroid delta)
                            val prevCenter = (prevPos1 + prevPos2) / 2f
                            val currCenter = (currPos1 + currPos2) / 2f
                            val dPan = currCenter - prevCenter
                            rawPanX = (rawPanX + dPan.x / previewW).coerceIn(-1.5f, 1.5f)
                            rawPanY = (rawPanY - dPan.y / previewH).coerceIn(-1.5f, 1.5f)

                            // 2. Zoom (distance ratio, preserving wrapped low scales smoothly)
                            val prevDist = (prevPos1 - prevPos2).getDistance()
                            val currDist = (currPos1 - currPos2).getDistance()
                            if (prevDist > 4f && currDist > 4f) {
                                val zoomRatio = currDist / prevDist
                                val minPinchScale = minOf(
                                    PreviewOverlayBoxMath.MIN_OVERLAY_SCALE,
                                    initialTransform.scale.coerceAtLeast(PreviewOverlayBoxMath.MIN_WRAP_COMPENSATED_SCALE)
                                )
                                val maxPinchScale = maxOf(
                                    PreviewOverlayBoxMath.MAX_OVERLAY_SCALE,
                                    initialTransform.scale.coerceAtMost(PreviewOverlayBoxMath.MAX_WRAP_COMPENSATED_SCALE)
                                )
                                rawScale = (rawScale * zoomRatio).coerceIn(minPinchScale, maxPinchScale)
                            }

                            // 3. Twist (rotation delta)
                            val prevAngle = Math.toDegrees(kotlin.math.atan2((prevPos2.y - prevPos1.y).toDouble(), (prevPos2.x - prevPos1.x).toDouble())).toFloat()
                            val currAngle = Math.toDegrees(kotlin.math.atan2((currPos2.y - currPos1.y).toDouble(), (currPos2.x - currPos1.x).toDouble())).toFloat()
                            var angleDelta = currAngle - prevAngle
                            while (angleDelta > 180f) angleDelta -= 360f
                            while (angleDelta < -180f) angleDelta += 360f
                            rawRotationDeg += angleDelta
                        }

                        val isTransformHandle = activeHandle == PreviewOverlayBoxMath.HANDLE_BODY ||
                            activeHandle == PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE ||
                            (activeHandle == PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE && !isTextWrapDrag)

                        if (isDragOrTransform && isTransformHandle) {
                            val allowPanSnap = activeHandle == PreviewOverlayBoxMath.HANDLE_BODY
                            val allowScaleSnap = activeHandle == PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE ||
                                (activeHandle == PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE && !isTextWrapDrag) ||
                                pressedList.size >= 2
                            val allowRotationSnap = activeHandle == PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE ||
                                pressedList.size >= 2

                            val snap = PreviewOverlayBoxMath.computeOverlaySnap(
                                rawPanX = rawPanX,
                                rawPanY = rawPanY,
                                rawScale = rawScale,
                                rawRotationDeg = rawRotationDeg,
                                baseHw = visualMetrics.baseHw,
                                baseHh = visualMetrics.baseHh,
                                canvasAspect = curAspect,
                                allowPanSnap = allowPanSnap,
                                allowScaleSnap = allowScaleSnap,
                                allowRotationSnap = allowRotationSnap
                            )

                            val newlySnapped = (!prevSnapCenterX && snap.snapCenterX) ||
                                    (!prevSnapCenterY && snap.snapCenterY) ||
                                    (!prevSnapEdgeLeft && snap.snapEdgeLeft) ||
                                    (!prevSnapEdgeRight && snap.snapEdgeRight) ||
                                    (!prevSnapEdgeTop && snap.snapEdgeTop) ||
                                    (!prevSnapEdgeBottom && snap.snapEdgeBottom) ||
                                    (!prevSnapScale100 && snap.snapScale100) ||
                                    (!prevSnapRotationCardinal && snap.snapRotationCardinal)

                            if (newlySnapped) {
                                try {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                } catch (_: Throwable) {}
                            }

                            prevSnapCenterX = snap.snapCenterX
                            prevSnapCenterY = snap.snapCenterY
                            prevSnapEdgeLeft = snap.snapEdgeLeft
                            prevSnapEdgeRight = snap.snapEdgeRight
                            prevSnapEdgeTop = snap.snapEdgeTop
                            prevSnapEdgeBottom = snap.snapEdgeBottom
                            prevSnapScale100 = snap.snapScale100
                            prevSnapRotationCardinal = snap.snapRotationCardinal

                            isTransforming = true
                            guideSnapCenterX = snap.snapCenterX
                            guideSnapCenterY = snap.snapCenterY
                            guideSnapEdgeLeft = snap.snapEdgeLeft
                            guideSnapEdgeRight = snap.snapEdgeRight
                            guideSnapEdgeTop = snap.snapEdgeTop
                            guideSnapEdgeBottom = snap.snapEdgeBottom
                            guideBadgeText = PreviewOverlayBoxMath.formatTransformBadge(
                                activeHandle = activeHandle,
                                pointerCount = pressedList.size,
                                initialTransform = initialTransform,
                                snap = snap
                            )

                            currentTransform = currentTransform.copy(
                                scale = snap.scale,
                                panX = snap.panX,
                                panY = snap.panY,
                                rotationDeg = snap.rotationDeg,
                                isFlippedH = isFlippedH
                            )
                            curVm?.setOverlayTransformLive(activeOverlayId, currentTransform, currentPlayheadUs)
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                        }
                    } while (true)

                    // Clear visual guides immediately on gesture end
                    isTransforming = false
                    guideSnapCenterX = false
                    guideSnapCenterY = false
                    guideSnapEdgeLeft = false
                    guideSnapEdgeRight = false
                    guideSnapEdgeTop = false
                    guideSnapEdgeBottom = false
                    guideBadgeText = null

                    // Gesture completed (all fingers up)
                    if (isDragOrTransform) {
                        if (isTextWrapDrag && didUpdateTextWrap) {
                            curVm?.commitTextWrapWidth(
                                itemId = activeOverlayId,
                                wrapWidthPx = lastAppliedWrapWidthPx,
                                baseTransform = initialBaseTransform,
                                baseKeyframes = initialKeyframes,
                                scaleMultiplier = lastWrapScaleMultiplier
                            )
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                        } else if (activeHandle == PreviewOverlayBoxMath.HANDLE_BODY ||
                            activeHandle == PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE ||
                            (activeHandle == PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE && !isTextWrapDrag)) {
                            curVm?.commitOverlayTransform(activeOverlayId, currentTransform, currentPlayheadUs)
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                        }
                    } else {
                        val upTime = System.currentTimeMillis()
                        val tapDuration = upTime - downTime
                        if (tapDuration < 400L) {
                            when (activeHandle) {
                                PreviewOverlayBoxMath.HANDLE_DELETE -> { // Top-Left: Delete Overlay
                                    try {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                    } catch (_: Throwable) {}
                                    currentOnDelete()
                                }
                                PreviewOverlayBoxMath.HANDLE_EDIT_TEXT -> { // Top-Right: Edit Text Overlay
                                    try {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    } catch (_: Throwable) {}
                                    currentOnEditText(activeOverlayId)
                                }
                                PreviewOverlayBoxMath.HANDLE_DUPLICATE -> { // Bottom-Left: Duplicate In-Place
                                    try {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    } catch (_: Throwable) {}
                                    currentOnDuplicate()
                                }
                                else -> { // Double-tap on Body resets transform; single-tap selects another overlay
                                    val insideSelectedBox = PreviewOverlayBoxMath.isPointInsideBox(
                                        point = downPos,
                                        metrics = visualMetrics,
                                        rotationDeg = visualTransform.rotationDeg,
                                        extraTolerancePx = 12.dp.toPx()
                                    )
                                    val tapDist = (downPos - lastTapPosition).getDistance()
                                    if (insideSelectedBox && (upTime - lastTapTimeMs) < 350L && tapDist < doubleTapDistPx) {
                                        val resetTransform = currentTransform.copy(
                                            scale = 1.0f,
                                            panX = 0f,
                                            panY = 0f,
                                            rotationDeg = 0f
                                        )
                                        curVm?.commitOverlayTransform(activeOverlayId, resetTransform, currentPlayheadUs)
                                        previewRenderer?.requestRender()
                                        frameDriver?.wake()
                                        lastTapTimeMs = 0L
                                    } else {
                                        lastTapTimeMs = if (insideSelectedBox) upTime else 0L
                                        lastTapPosition = downPos

                                        // Allow tapping directly on another PIP/Text/Sticker quad on Preview screen
                                        val playheadUs = playbackController.playhead.timeUs
                                        val hit = hitTestPreviewOverlays(
                                            tapPos = downPos,
                                            outerW = outerW,
                                            outerH = outerH,
                                            overlayItems = curVm?.layerItems ?: emptyList(),
                                            playheadUs = playheadUs,
                                            preferredTopOverlayId = activeOverlayId,
                                            canvasAspect = curAspect,
                                            density = density,
                                            bakedAspectProvider = { ov ->
                                                previewRenderer?.overlayTextureCache?.getBakedAspectRatio(ov)
                                                    ?: runCatching { previewRenderer?.overlayTextureCache?.measureTextAspectRatio(ov) }.getOrNull()
                                            }
                                        )
                                        if (hit != null && hit.id != activeOverlayId) {
                                            val newFocus = when (hit.type) {
                                                com.flowcut.app.engine.LayerType.IMAGE, com.flowcut.app.engine.LayerType.VIDEO ->
                                                    TimelineFocusState.S2_PIP_ITEM(hit.id)
                                                com.flowcut.app.engine.LayerType.STICKER, com.flowcut.app.engine.LayerType.MOSAIC ->
                                                    TimelineFocusState.S3_STICKER_ITEM(hit.id)
                                                com.flowcut.app.engine.LayerType.TEXT ->
                                                    TimelineFocusState.S4_TEXT_ITEM(hit.id)
                                                else -> TimelineFocusState.S0_NONE
                                            }
                                            curVm?.selectOverlay(hit.id)
                                            curVm?.setFocusMode(newFocus)
                                            previewRenderer?.selectedOverlayIdForPreview = hit.id
                                            previewRenderer?.requestRender()
                                            frameDriver?.wake()
                                        } else if (shouldDeselectOverlayOnEmptyPreviewTap(
                                                hasHitOverlay = hit != null,
                                                isInsideSelectedBox = insideSelectedBox,
                                                selectedOverlayId = activeOverlayId,
                                                isTextToolbarActive = currentTextToolbarActive
                                            )
                                        ) {
                                            currentOnDeselect()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
    ) {
        // Aspect-locked Guide Overlay Canvas & Badge
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val selBox = com.flowcut.app.engine.PreviewAspectFitMath.computeCanvasBoxSize(
                containerWidth = maxWidth.value,
                containerHeight = maxHeight.value,
                targetAspect = targetCanvasAspect
            )
            val selFrameMod = Modifier.size(selBox.width.dp, selBox.height.dp)
            Box(
                modifier = selFrameMod
            ) {
                // Interactive CapCut-Style Selection Frame + 5 Action Badges around Selected Overlay
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val selOverlay = activeOverlay
                    val hasTimeAnimation = selOverlay.keyframes.isNotEmpty() ||
                        selOverlay.animInType > 0 ||
                        selOverlay.animOutType > 0 ||
                        selOverlay.animLoopType > 0
                    if (hasTimeAnimation) {
                        @Suppress("UNUSED_VARIABLE")
                        val drawTick = frameTick.longValue
                    }
                    val currentPlayhead = playbackController.playhead.timeUs
                    val effTransform = if (hasTimeAnimation) {
                        animEvaluator.evaluate(selOverlay, currentPlayhead)
                    } else {
                        selOverlay.transform
                    }
                    val aTex = PreviewOverlayBoxMath.resolveOverlayTextureAspect(selOverlay) { ov ->
                        previewRenderer?.overlayTextureCache?.getBakedAspectRatio(ov)
                            ?: measuredActiveTextAspect
                    }
                    val canvasViewport = PreviewOverlayBoxMath.PreviewViewportRect(
                        left = 0f,
                        top = 0f,
                        width = size.width,
                        height = size.height
                    )
                    val metrics = PreviewOverlayBoxMath.computeQuadMetrics(
                        itemType = selOverlay.type,
                        transform = effTransform,
                        textureAspect = aTex,
                        canvasAspect = targetCanvasAspect,
                        viewport = canvasViewport,
                        textPadPx = 4.dp.toPx(),
                        minBoxWPx = 64.dp.toPx(),
                        minBoxHPx = 44.dp.toPx(),
                        minHandleSeparationPx = 56.dp.toPx()
                    )
                    val boxW = metrics.boxW
                    val boxH = metrics.boxH
                    val handleBoxW = metrics.handleBoxW
                    val handleBoxH = metrics.handleBoxH
                    val cx = metrics.centerX
                    val cy = metrics.centerY

                    withTransform({
                        rotate(effTransform.rotationDeg, pivot = Offset(cx, cy))
                    }) {
                        val left = cx - boxW / 2f
                        val top = cy - boxH / 2f
                        val hLeft = cx - handleBoxW / 2f
                        val hTop = cy - handleBoxH / 2f
                        val strokeWidth = 1.dp.toPx()
                        val cornerBadgeRadius = 12.dp.toPx()

                        // 1.dp White stroke bounding frame - hugs borders 100% flush
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(left, top),
                            size = Size(boxW, boxH),
                            style = Stroke(width = strokeWidth)
                        )

                        // 1. Top-Left: Delete Button (✕) - Dark circle + white outline + white ✕
                        val topLeftCenter = Offset(hLeft, hTop)
                        drawCircle(
                            color = Color(0xFF1E1E24),
                            radius = cornerBadgeRadius,
                            center = topLeftCenter
                        )
                        drawCircle(
                            color = Color.White,
                            radius = cornerBadgeRadius,
                            center = topLeftCenter,
                            style = Stroke(width = 1.5.dp.toPx())
                        )
                        val crossSpan = 4.dp.toPx()
                        drawLine(
                            color = Color.White,
                            start = topLeftCenter + Offset(-crossSpan, -crossSpan),
                            end = topLeftCenter + Offset(crossSpan, crossSpan),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = Color.White,
                            start = topLeftCenter + Offset(crossSpan, -crossSpan),
                            end = topLeftCenter + Offset(-crossSpan, crossSpan),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round
                        )

                        // 2. Top-Right: Edit Button (✎ Pencil) - Pink circle + white pencil (Text overlays only)
                        val topRightCenter = Offset(hLeft + handleBoxW, hTop)
                        if (selOverlay.type == com.flowcut.app.engine.LayerType.TEXT) {
                            drawCircle(
                                color = FlowCutAccentEnd,
                                radius = cornerBadgeRadius,
                                center = topRightCenter
                            )
                            // White diagonal pencil icon
                            drawLine(
                                color = Color.White,
                                start = topRightCenter + Offset(-4.dp.toPx(), 4.dp.toPx()),
                                end = topRightCenter + Offset(3.5.dp.toPx(), -3.5.dp.toPx()),
                                strokeWidth = 2.5.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = Color.White,
                                start = topRightCenter + Offset(-4.dp.toPx(), 4.dp.toPx()),
                                end = topRightCenter + Offset(-5.dp.toPx(), 5.dp.toPx()),
                                strokeWidth = 1.5.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }

                        // 3. Bottom-Left: Duplicate / Copy Button (❐)
                        val bottomLeftCenter = Offset(hLeft, hTop + handleBoxH)
                        drawCircle(
                            color = FlowCutAccentEnd,
                            radius = cornerBadgeRadius,
                            center = bottomLeftCenter
                        )
                        val sqSize = 6.dp.toPx()
                        drawRect(
                            color = Color.White,
                            topLeft = bottomLeftCenter + Offset(-2.dp.toPx(), -5.dp.toPx()),
                            size = Size(sqSize, sqSize),
                            style = Stroke(width = 1.2.dp.toPx())
                        )
                        drawRect(
                            color = FlowCutAccentEnd,
                            topLeft = bottomLeftCenter + Offset(-5.dp.toPx(), -2.dp.toPx()),
                            size = Size(sqSize, sqSize)
                        )
                        drawRect(
                            color = Color.White,
                            topLeft = bottomLeftCenter + Offset(-5.dp.toPx(), -2.dp.toPx()),
                            size = Size(sqSize, sqSize),
                            style = Stroke(width = 1.2.dp.toPx())
                        )

                        // 4. Bottom-Right: 1-Finger Scale & Rotate Handle (⤡)
                        val bottomRightCenter = Offset(hLeft + handleBoxW, hTop + handleBoxH)
                        drawCircle(
                            color = FlowCutAccentEnd,
                            radius = cornerBadgeRadius,
                            center = bottomRightCenter
                        )
                        val arrowSpan = 5.dp.toPx()
                        val arrowHead = 2.5.dp.toPx()
                        // Diagonal line shaft
                        drawLine(
                            color = Color.White,
                            start = bottomRightCenter + Offset(-arrowSpan, -arrowSpan),
                            end = bottomRightCenter + Offset(arrowSpan, arrowSpan),
                            strokeWidth = 1.8.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        // Top-left arrowhead
                        drawLine(
                            color = Color.White,
                            start = bottomRightCenter + Offset(-arrowSpan, -arrowSpan),
                            end = bottomRightCenter + Offset(-arrowSpan + arrowHead, -arrowSpan),
                            strokeWidth = 1.8.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = Color.White,
                            start = bottomRightCenter + Offset(-arrowSpan, -arrowSpan),
                            end = bottomRightCenter + Offset(-arrowSpan, -arrowSpan + arrowHead),
                            strokeWidth = 1.8.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        // Bottom-right arrowhead
                        drawLine(
                            color = Color.White,
                            start = bottomRightCenter + Offset(arrowSpan, arrowSpan),
                            end = bottomRightCenter + Offset(arrowSpan - arrowHead, arrowSpan),
                            strokeWidth = 1.8.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = Color.White,
                            start = bottomRightCenter + Offset(arrowSpan, arrowSpan),
                            end = bottomRightCenter + Offset(arrowSpan, arrowSpan - arrowHead),
                            strokeWidth = 1.8.dp.toPx(),
                            cap = StrokeCap.Round
                        )

                        // 5. Edge Midpoint: Solid Accent Handle Dot (●) on the RIGHT edge
                        val edgeDotRadius = 6.dp.toPx()
                        val edgeDotStroke = 1.dp.toPx()
                        val pinkDotColor = FlowCutAccentEnd
                        val dotBorderColor = Color.White.copy(alpha = 0.5f)

                        val rmx = hLeft + handleBoxW
                        val rmy = hTop + handleBoxH / 2f
                        drawCircle(color = pinkDotColor, radius = edgeDotRadius, center = Offset(rmx, rmy))
                        drawCircle(color = dotBorderColor, radius = edgeDotRadius, center = Offset(rmx, rmy), style = Stroke(width = edgeDotStroke))
                    }
                }
                if (isTransforming) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokeWidth1_5 = 1.5.dp.toPx()
                        val strokeWidth2 = 2.dp.toPx()
                        val cyanColor = Color(0xFF00E5FF)

                        if (guideSnapCenterX) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(size.width / 2f, 0f),
                                end = Offset(size.width / 2f, size.height),
                                strokeWidth = strokeWidth2
                            )
                        }
                        if (guideSnapCenterY) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(0f, size.height / 2f),
                                end = Offset(size.width, size.height / 2f),
                                strokeWidth = strokeWidth2
                            )
                        }
                        if (guideSnapEdgeLeft) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(0f, 0f),
                                end = Offset(0f, size.height),
                                strokeWidth = strokeWidth1_5
                            )
                        }
                        if (guideSnapEdgeRight) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(size.width, 0f),
                                end = Offset(size.width, size.height),
                                strokeWidth = strokeWidth1_5
                            )
                        }
                        if (guideSnapEdgeTop) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(0f, 0f),
                                end = Offset(size.width, 0f),
                                strokeWidth = strokeWidth1_5
                            )
                        }
                        if (guideSnapEdgeBottom) {
                            drawLine(
                                color = cyanColor,
                                start = Offset(0f, size.height),
                                end = Offset(size.width, size.height),
                                strokeWidth = strokeWidth1_5
                            )
                        }
                    }

                    // Snapping / Transform live readout (cardless)
                    if (guideBadgeText != null) {
                        PreviewTransformReadout(
                            text = guideBadgeText!!,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 10.dp)
                        )
                    }
                }
            }
        }
    }
}

internal object PreviewApplyToAllStyle {
    val CornerRadius = FlowCutCorners.Control
    val Shape = FlowCutShapes.Control
    val HorizontalPadding = 8.dp
    val VerticalPadding = 5.dp
    val BorderWidth = 0.75.dp
    const val ContainerAlpha = 0.88f
}

@Composable
private fun PreviewApplyToAllButton(
    isApplied: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val containerColor = colors.surface1.copy(alpha = PreviewApplyToAllStyle.ContainerAlpha)
    val borderColor = if (isApplied) accentColor.copy(alpha = 0.75f) else colors.border

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(PreviewApplyToAllStyle.Shape)
            .background(containerColor, PreviewApplyToAllStyle.Shape)
            .border(
                width = PreviewApplyToAllStyle.BorderWidth,
                color = borderColor,
                shape = PreviewApplyToAllStyle.Shape
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(
                horizontal = PreviewApplyToAllStyle.HorizontalPadding,
                vertical = PreviewApplyToAllStyle.VerticalPadding
            )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(if (isApplied) accentColor else Color.Transparent)
                    .border(
                        width = 1.25.dp,
                        color = if (isApplied) accentColor else colors.textSecondary,
                        shape = CircleShape
                    )
            ) {
                if (isApplied) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Applied to All",
                        tint = colors.onAccent,
                        modifier = Modifier.size(10.dp)
                    )
                }
            }
            Text(
                text = "Apply to All",
                color = colors.textPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun AspectRatioSheetHost(
    isVisible: Boolean,
    activeRatioMode: AspectRatioMode,
    timeline: ProgramTimeline,
    resolvedViewModel: EditorViewModel?,
    previewRenderer: PreviewRenderer?,
    onWakeFrameDriver: () -> Unit,
    onDismiss: () -> Unit
) {
    if (!isVisible) return
    val handleCancel = {
        resolvedViewModel?.cancelAspectRatio()
        val restored = resolvedViewModel?.uiState?.value?.aspectRatioMode
            ?: PreviewRenderer.currentAspectRatioMode
        previewRenderer?.setAspectRatioMode(restored, timeline.project.clips.firstOrNull())
        previewRenderer?.requestRender()
        onWakeFrameDriver()
        onDismiss()
    }
    AspectRatioSheet(
        activeRatio = activeRatioMode,
        onRatioChanged = { mode ->
            resolvedViewModel?.setAspectRatioLive(mode)
            previewRenderer?.setAspectRatioMode(mode, timeline.project.clips.firstOrNull())
            previewRenderer?.requestRender()
            onWakeFrameDriver()
        },
        onDone = { mode ->
            resolvedViewModel?.commitAspectRatio(mode)
            previewRenderer?.setAspectRatioMode(mode, timeline.project.clips.firstOrNull())
            previewRenderer?.requestRender()
            onWakeFrameDriver()
            onDismiss()
        },
        onCancel = handleCancel,
        onDismiss = handleCancel
    )
}

/**
 * Minimal, compact, cardless live transform readout floating over the top-center of the preview.
 * Uses crisp tabular monospace typography with a tight high-contrast dark shadow so rotation angles
 * and scale percentages remain effortlessly legible over any footage without a background card.
 */
@Composable
private fun PreviewTransformReadout(
    text: String,
    modifier: Modifier = Modifier
) {
    val readoutStyle = TextStyle(
        color = Color.White,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.Monospace,
        fontFeatureSettings = "tnum",
        letterSpacing = 0.3.sp,
        shadow = Shadow(
            color = Color(0xEC000000),
            offset = Offset(0f, 1.5f),
            blurRadius = 6f
        )
    )
    val separatorStyle = TextStyle(
        color = Color.White.copy(alpha = 0.62f),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.Monospace,
        shadow = Shadow(
            color = Color(0xEC000000),
            offset = Offset(0f, 1.5f),
            blurRadius = 6f
        )
    )

    val parts = text.split("•")
    if (parts.size > 1) {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            parts.forEachIndexed { index, rawPart ->
                if (index > 0) {
                    Text(
                        text = "·",
                        style = separatorStyle,
                        maxLines = 1
                    )
                }
                Text(
                    text = rawPart.trim(),
                    style = readoutStyle,
                    maxLines = 1
                )
            }
        }
    } else {
        Text(
            text = text,
            style = readoutStyle,
            maxLines = 1,
            modifier = modifier
        )
    }
}

@Composable
private fun ClipActionSheetsHost(
    isTrimSheetVisible: Boolean,
    trimTargetClipIndex: Int,
    isVolumeSheetVisible: Boolean,
    isSpeedSheetVisible: Boolean,
    isAdjustSheetVisible: Boolean,
    isBackgroundSheetVisible: Boolean,
    isOpacitySheetVisible: Boolean,
    selectedClipIndex: Int?,
    currentProject: com.flowcut.app.model.Project,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: com.flowcut.app.core.playback.PlaybackController,
    previewRenderer: com.flowcut.app.engine.PreviewRenderer?,
    frameDriver: com.flowcut.app.engine.FrameDriver?,
    resolvedViewModel: EditorViewModel?,
    onCommitTrim: (clipIndex: Int, inUs: Long, outUs: Long, newDurationMs: Long) -> Unit,
    onPlayheadUpdate: (Long) -> Unit,
    applyToAllState: UniversalApplyToAllState,
    onTriggerApplyToAll: (ApplyToAllRequest) -> Unit,
    onAppliedToAllExternally: (ApplyToAllRequest, UniversalApplyToAllSnapshot?) -> Unit,
    onCancelApplyToAll: (ApplyToAllOperation) -> Unit,
    onDismissTrim: () -> Unit,
    onDismissVolume: () -> Unit,
    onDismissSpeed: () -> Unit,
    onDismissAdjust: () -> Unit,
    onDismissBackground: () -> Unit,
    onDismissOpacity: () -> Unit
) {
    // Trim BottomSheet / Panel for selected clip OR global timeline trim
    if (isTrimSheetVisible) {
        TrimSheet(
            clipIndex = trimTargetClipIndex,
            snapshotHolder = snapshotHolder,
            previewRenderer = previewRenderer,
            frameDriver = frameDriver,
            getClipNaturalDurationUs = { k ->
                val clip = snapshotHolder.current.project.clips.getOrNull(k)
                resolveClipNaturalDurationUs(clip, resolvedViewModel, k)
            },
            onCommitTrim = { k, inUs, outUs ->
                val vm = resolvedViewModel
                if (vm != null) {
                    vm.commitClipTrim(k, inUs, outUs)
                    val updatedSnapshot = vm.getSnapshot()
                    val updatedDurMs = updatedSnapshot.project.clips.getOrNull(k)?.durationMs
                        ?: usToMs((outUs - inUs).coerceAtLeast(0L))
                    onCommitTrim(k, inUs, outUs, updatedDurMs)
                    snapshotHolder.current = updatedSnapshot
                    val newTotalUs = msToUs(updatedSnapshot.totalMs)
                    val clampedPlayheadUs = playbackController.playhead.timeUs.coerceIn(0L, newTotalUs)
                    playbackController.seekTo(clampedPlayheadUs)
                    onPlayheadUpdate(usToMs(clampedPlayheadUs))
                } else {
                    val fallbackDurMs = usToMs((outUs - inUs).coerceAtLeast(0L))
                    onCommitTrim(k, inUs, outUs, fallbackDurMs)
                }
                previewRenderer?.requestAccurateSeek()
                previewRenderer?.requestRender()
                frameDriver?.wake()
            },
            onCommitGlobalTrim = { startUs, endUs ->
                val vm = resolvedViewModel
                if (vm != null) {
                    vm.onPlayheadUpdate(usToMs(playbackController.playhead.timeUs))
                    val committed = vm.commitGlobalTimelineTrim(startUs, endUs)
                    val updatedSnapshot = vm.getSnapshot()
                    snapshotHolder.current = updatedSnapshot
                    if (committed) {
                        val newTotalUs = msToUs(updatedSnapshot.totalMs)
                        val targetPlayheadUs = msToUs(vm.uiState.value.currentMs).coerceIn(0L, newTotalUs)
                        playbackController.seekTo(targetPlayheadUs)
                        onPlayheadUpdate(usToMs(targetPlayheadUs))
                    }
                }
                previewRenderer?.requestAccurateSeek()
                previewRenderer?.requestRender()
                frameDriver?.wake()
            },
            onDismiss = onDismissTrim
        )
    }

    // Volume BottomSheet (0% to 200%) for selected clip
    if (isVolumeSheetVisible && selectedClipIndex != null) {
        val activeClipId = currentProject.clips.getOrNull(selectedClipIndex)?.id
        var volumeCommitted by remember(selectedClipIndex) { mutableStateOf(false) }
        var lastObservedVolume by remember(selectedClipIndex, activeClipId) {
            mutableFloatStateOf(activeClipId?.let { resolvedViewModel?.getClipVolume(it) } ?: 1.0f)
        }
        VolumeSheet(
            clipIndex = selectedClipIndex,
            snapshotHolder = snapshotHolder,
            getClipVolume = { id -> resolvedViewModel?.getClipVolume(id) ?: 1.0f },
            getPreMuteVolume = { id -> resolvedViewModel?.getPreMuteVolume(id) ?: 1.0f },
            onSetLiveVolume = { id, vol ->
                ClipAudioContributor.setClipVolume(id, vol)
                if (activeClipId != null && id == activeClipId && kotlin.math.abs(vol - lastObservedVolume) > 0.0005f) {
                    lastObservedVolume = vol
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.VOLUME,
                            sourceClipId = activeClipId,
                            sourceClipIndex = selectedClipIndex,
                            volumeOverride = vol
                        )
                    )
                }
            },
            onCommitSingleVolume = { idx, vol ->
                volumeCommitted = true
                resolvedViewModel?.commitClipVolume(idx, vol)
                val clipId = currentProject.clips.getOrNull(idx)?.id ?: activeClipId
                if (clipId != null) {
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.VOLUME,
                            sourceClipId = clipId,
                            sourceClipIndex = idx,
                            volumeOverride = vol
                        )
                    )
                }
            },
            onCommitApplyAllVolume = { vol ->
                volumeCommitted = true
                val preSnap = activeClipId?.let { id ->
                    resolvedViewModel?.captureAllClipVolumes()?.let { prev ->
                        UniversalApplyToAllSnapshot.Volumes(id, prev)
                    }
                }
                resolvedViewModel?.commitApplyVolumeToAll(vol)
                if (activeClipId != null) {
                    onAppliedToAllExternally(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.VOLUME,
                            sourceClipId = activeClipId,
                            sourceClipIndex = selectedClipIndex,
                            volumeOverride = vol
                        ),
                        preSnap
                    )
                }
            },
            onDismiss = {
                val appliedViaPreview =
                    applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.VOLUME
                if (!volumeCommitted && !appliedViaPreview) {
                    onCancelApplyToAll(ApplyToAllOperation.VOLUME)
                }
                onDismissVolume()
            }
        )
    }

    // Speed BottomSheet (0.2x to 4.0x) for selected clip
    if (isSpeedSheetVisible && selectedClipIndex != null) {
        val activeClipId = currentProject.clips.getOrNull(selectedClipIndex)?.id
        val initialProject = remember(selectedClipIndex) { currentProject }
        val initialTimeMaps = remember(selectedClipIndex) { HashMap(resolvedViewModel?.clipTimeMaps ?: emptyMap()) }
        var speedCommitted by remember(selectedClipIndex) { mutableStateOf(false) }

        SpeedSheet(
            clipIndex = selectedClipIndex,
            snapshotHolder = snapshotHolder,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = { frameDriver?.wake() },
            getClipSpeed = { id -> resolvedViewModel?.getClipSpeed(id) ?: 1.0f },
            getMaxSpeedForClip = { k -> resolvedViewModel?.getMaxSpeedForClip(k) ?: 4.0f },
            onSetLiveSpeed = { k, spd ->
                resolvedViewModel?.setLiveClipSpeed(k, spd)
                resolvedViewModel?.let { vm ->
                    snapshotHolder.current = vm.getSnapshot()
                }
                val clipId = currentProject.clips.getOrNull(k)?.id ?: activeClipId
                if (clipId != null) {
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.SPEED,
                            sourceClipId = clipId,
                            sourceClipIndex = k,
                            speedOverride = spd
                        )
                    )
                }
            },
            onCommitSingleSpeed = { k, spd, initProj, initMaps ->
                speedCommitted = true
                resolvedViewModel?.commitClipSpeed(k, spd, initProj, initMaps)
                resolvedViewModel?.let { vm ->
                    snapshotHolder.current = vm.getSnapshot()
                    frameDriver?.wake()
                }
                val clipId = currentProject.clips.getOrNull(k)?.id ?: activeClipId
                if (clipId != null) {
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.SPEED,
                            sourceClipId = clipId,
                            sourceClipIndex = k,
                            speedOverride = spd
                        )
                    )
                }
            },
            onCommitApplyAllSpeed = { spd, initProj, initMaps ->
                speedCommitted = true
                val preSnap = activeClipId?.let { id ->
                    UniversalApplyToAllSnapshot.Speeds(id, initProj, HashMap(initMaps))
                }
                resolvedViewModel?.commitApplySpeedToAll(spd, initProj, initMaps)
                resolvedViewModel?.let { vm ->
                    snapshotHolder.current = vm.getSnapshot()
                    frameDriver?.wake()
                }
                if (activeClipId != null) {
                    onAppliedToAllExternally(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.SPEED,
                            sourceClipId = activeClipId,
                            sourceClipIndex = selectedClipIndex,
                            speedOverride = spd
                        ),
                        preSnap
                    )
                }
            },
            onRevertSpeed = { initProj, initMaps ->
                val appliedViaPreview =
                    applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.SPEED
                if (!appliedViaPreview) {
                    resolvedViewModel?.revertSpeedEdit(initProj, initMaps)
                    onCancelApplyToAll(ApplyToAllOperation.SPEED)
                }
                resolvedViewModel?.let { vm ->
                    snapshotHolder.current = vm.getSnapshot()
                    frameDriver?.wake()
                }
            },
            initialProject = initialProject,
            initialTimeMaps = initialTimeMaps,
            onDismiss = {
                val appliedViaPreview =
                    applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.SPEED
                if (!speedCommitted && !appliedViaPreview) {
                    onCancelApplyToAll(ApplyToAllOperation.SPEED)
                }
                onDismissSpeed()
            }
        )
    }

    // Color Adjust BottomSheet (CapCut/VN style) for selected clip
    if (isAdjustSheetVisible && selectedClipIndex != null) {
        val activeClipId = currentProject.clips.getOrNull(selectedClipIndex)?.id
        var adjustCommitted by remember(selectedClipIndex) { mutableStateOf(false) }
        var lastObservedAdjust by remember(selectedClipIndex, activeClipId) {
            mutableStateOf(activeClipId?.let { resolvedViewModel?.getClipColorAdjust(it) } ?: ClipColorAdjust.DEFAULT)
        }
        AdjustSheet(
            clipIndex = selectedClipIndex,
            snapshotHolder = snapshotHolder,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = {
                frameDriver?.wake()
                if (!adjustCommitted && activeClipId != null) {
                    val liveAdjust = PreviewRenderer.getClipColorAdjust(activeClipId)
                    if (liveAdjust != lastObservedAdjust) {
                        lastObservedAdjust = liveAdjust
                        onTriggerApplyToAll(
                            ApplyToAllRequest(
                                operation = ApplyToAllOperation.ADJUST,
                                sourceClipId = activeClipId,
                                sourceClipIndex = selectedClipIndex,
                                adjustOverride = liveAdjust
                            )
                        )
                    }
                }
            },
            getClipColorAdjust = { id -> resolvedViewModel?.getClipColorAdjust(id) ?: ClipColorAdjust.DEFAULT },
            onCommitSingleAdjust = { idx, adj ->
                adjustCommitted = true
                resolvedViewModel?.commitClipColorAdjust(idx, adj)
                previewRenderer?.requestRender()
                frameDriver?.wake()
                val clipId = currentProject.clips.getOrNull(idx)?.id ?: activeClipId
                if (clipId != null) {
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.ADJUST,
                            sourceClipId = clipId,
                            sourceClipIndex = idx,
                            adjustOverride = adj
                        )
                    )
                }
            },
            onCommitApplyAllAdjust = { adj ->
                adjustCommitted = true
                val preSnap = activeClipId?.let { id ->
                    resolvedViewModel?.captureAllClipColorAdjusts()?.let { prev ->
                        UniversalApplyToAllSnapshot.ColorAdjusts(id, prev)
                    }
                }
                resolvedViewModel?.commitApplyColorAdjustToAll(adj)
                previewRenderer?.requestRender()
                frameDriver?.wake()
                if (activeClipId != null) {
                    onAppliedToAllExternally(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.ADJUST,
                            sourceClipId = activeClipId,
                            sourceClipIndex = selectedClipIndex,
                            adjustOverride = adj
                        ),
                        preSnap
                    )
                }
            },
            onDismiss = {
                val appliedViaPreview =
                    applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.ADJUST
                if (!adjustCommitted && !appliedViaPreview) {
                    onCancelApplyToAll(ApplyToAllOperation.ADJUST)
                }
                onDismissAdjust()
            }
        )
    }

    // Canvas Background BottomSheet (CapCut/VN style) for selected clip
    if (isBackgroundSheetVisible && selectedClipIndex != null) {
        val activeClipId = currentProject.clips.getOrNull(selectedClipIndex)?.id
        var backgroundCommitted by remember(selectedClipIndex) { mutableStateOf(false) }
        var lastObservedBackground by remember(selectedClipIndex, activeClipId) {
            mutableStateOf(activeClipId?.let { resolvedViewModel?.getClipBackground(it) } ?: ClipBackground.DEFAULT)
        }
        BackgroundSheet(
            clipIndex = selectedClipIndex,
            snapshotHolder = snapshotHolder,
            previewRenderer = previewRenderer,
            onWakeFrameDriver = {
                frameDriver?.wake()
                if (!backgroundCommitted && activeClipId != null) {
                    val liveBg = PreviewRenderer.getClipBackground(activeClipId)
                    if (liveBg != lastObservedBackground) {
                        lastObservedBackground = liveBg
                        onTriggerApplyToAll(
                            ApplyToAllRequest(
                                operation = ApplyToAllOperation.BACKGROUND,
                                sourceClipId = activeClipId,
                                sourceClipIndex = selectedClipIndex,
                                backgroundOverride = liveBg
                            )
                        )
                    }
                }
            },
            getClipBackground = { id -> resolvedViewModel?.getClipBackground(id) ?: ClipBackground.DEFAULT },
            onCommitSingleBackground = { idx, bg ->
                backgroundCommitted = true
                resolvedViewModel?.commitClipBackground(idx, bg)
                previewRenderer?.requestRender()
                frameDriver?.wake()
                val clipId = currentProject.clips.getOrNull(idx)?.id ?: activeClipId
                if (clipId != null) {
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.BACKGROUND,
                            sourceClipId = clipId,
                            sourceClipIndex = idx,
                            backgroundOverride = bg
                        )
                    )
                }
            },
            onCommitApplyAllBackground = { bg ->
                backgroundCommitted = true
                val preSnap = activeClipId?.let { id ->
                    resolvedViewModel?.captureAllClipBackgrounds()?.let { prev ->
                        UniversalApplyToAllSnapshot.Backgrounds(id, prev)
                    }
                }
                resolvedViewModel?.commitApplyBackgroundToAll(bg)
                previewRenderer?.requestRender()
                frameDriver?.wake()
                if (activeClipId != null) {
                    onAppliedToAllExternally(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.BACKGROUND,
                            sourceClipId = activeClipId,
                            sourceClipIndex = selectedClipIndex,
                            backgroundOverride = bg
                        ),
                        preSnap
                    )
                }
            },
            onDismiss = {
                val appliedViaPreview =
                    applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.BACKGROUND
                if (!backgroundCommitted && !appliedViaPreview) {
                    onCancelApplyToAll(ApplyToAllOperation.BACKGROUND)
                }
                onDismissBackground()
            }
        )
    }

    // Opacity BottomSheet (0% to 100%) for selected clip
    if (isOpacitySheetVisible && selectedClipIndex != null) {
        val activeClipId = currentProject.clips.getOrNull(selectedClipIndex)?.id
        var opacityCommitted by remember(selectedClipIndex) { mutableStateOf(false) }
        var lastObservedOpacity by remember(selectedClipIndex, activeClipId) {
            mutableFloatStateOf(
                activeClipId?.let { resolvedViewModel?.getClipOpacity(it) ?: PreviewRenderer.getClipOpacity(it) } ?: 1.0f
            )
        }
        OpacitySheet(
            clipIndex = selectedClipIndex,
            snapshotHolder = snapshotHolder,
            getClipOpacity = { id ->
                resolvedViewModel?.getClipOpacity(id) ?: PreviewRenderer.getClipOpacity(id)
            },
            onSetLiveOpacity = { id, opacity ->
                resolvedViewModel?.setClipOpacityLive(id, opacity)
                previewRenderer?.requestRender()
                frameDriver?.wake()
                if (activeClipId != null && id == activeClipId && kotlin.math.abs(opacity - lastObservedOpacity) > 0.0005f) {
                    lastObservedOpacity = opacity
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.OPACITY,
                            sourceClipId = activeClipId,
                            sourceClipIndex = selectedClipIndex,
                            opacityOverride = opacity
                        )
                    )
                }
            },
            onCommitSingleOpacity = { idx, opacity ->
                opacityCommitted = true
                resolvedViewModel?.commitClipOpacity(idx, opacity)
                previewRenderer?.requestRender()
                frameDriver?.wake()
                val clipId = currentProject.clips.getOrNull(idx)?.id ?: activeClipId
                if (clipId != null) {
                    onTriggerApplyToAll(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.OPACITY,
                            sourceClipId = clipId,
                            sourceClipIndex = idx,
                            opacityOverride = opacity
                        )
                    )
                }
            },
            onCommitApplyAllOpacity = { opacity ->
                opacityCommitted = true
                val preSnap = activeClipId?.let { id ->
                    resolvedViewModel?.captureAllClipOpacities()?.let { prev ->
                        UniversalApplyToAllSnapshot.Opacities(id, prev)
                    }
                }
                resolvedViewModel?.applyOpacityToAll(opacity)
                previewRenderer?.requestRender()
                frameDriver?.wake()
                if (activeClipId != null) {
                    onAppliedToAllExternally(
                        ApplyToAllRequest(
                            operation = ApplyToAllOperation.OPACITY,
                            sourceClipId = activeClipId,
                            sourceClipIndex = selectedClipIndex,
                            opacityOverride = opacity
                        ),
                        preSnap
                    )
                }
            },
            onDismiss = {
                val appliedViaPreview =
                    applyToAllState.isApplied && applyToAllState.activeRequest?.operation == ApplyToAllOperation.OPACITY
                if (!opacityCommitted && !appliedViaPreview) {
                    onCancelApplyToAll(ApplyToAllOperation.OPACITY)
                }
                onDismissOpacity()
            }
        )
    }
}




