package com.flowcut.app.ui

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flowcut.app.audio.AudioEngine
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.playback.PlaybackController
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.editor.LoadingSources
import com.flowcut.app.editor.LoadingStateManager
import com.flowcut.app.engine.FrameDriver
import com.flowcut.app.engine.PreviewLoadingCoordinator
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.USE_NEW_CORE
import com.flowcut.app.engine.export.ExportCoordinator
import com.flowcut.app.model.Clip
import com.flowcut.app.shared.BackgroundWorkGate
import com.flowcut.app.shared.ExportState
import com.flowcut.app.storage.StillClipMediaDecoder
import com.flowcut.app.ui.timeline.TimelineFocusState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal data class EditorMediaLaunchers(
    val openReplacePicker: () -> Unit,
    val openOverlayPicker: () -> Unit,
    val openLocalAudioPicker: () -> Unit,
    val openExtractVideoPicker: () -> Unit,
    val fontPickerLauncher: ManagedActivityResultLauncher<Array<String>, android.net.Uri?>,
    val galleryCoverPicker: ManagedActivityResultLauncher<PickVisualMediaRequest, android.net.Uri?>
)

/**
 * Pure decision rule for tapping empty space on the Preview canvas:
 * returns true when the tap missed all overlays and the currently selected overlay box,
 * while an overlay or the Text toolbar is active, so selection resets back to Main Toolbar.
 */
internal fun shouldDeselectOverlayOnEmptyPreviewTap(
    hasHitOverlay: Boolean,
    isInsideSelectedBox: Boolean,
    selectedOverlayId: String?,
    isTextToolbarActive: Boolean
): Boolean = !hasHitOverlay && !isInsideSelectedBox && (selectedOverlayId != null || isTextToolbarActive)

/**
 * Finds the top-most Text layer actively visible under [playheadUs] using strict [startUs, endUs) range semantics.
 */
internal fun findTextOverlayAtPlayhead(
    layers: List<com.flowcut.app.engine.OverlayItem>,
    playheadUs: Long
): com.flowcut.app.engine.OverlayItem? = layers
    .filter {
        it.type == com.flowcut.app.engine.LayerType.TEXT &&
            it.endUs > it.startUs &&
            playheadUs >= it.startUs &&
            playheadUs < it.endUs
    }
    .maxByOrNull { it.zIndex }

/**
 * Pure decision rule for tapping the Main Toolbar "Text" button:
 * when no Text layer exists under [playheadUs], directly activate Edit Text.
 */
internal fun shouldActivateEditTextOnMainTextClick(
    layers: List<com.flowcut.app.engine.OverlayItem>,
    playheadUs: Long
): Boolean = findTextOverlayAtPlayhead(layers, playheadUs) == null

/**
 * Pure playhead restore resolver when returning from Recent Apps / background.
 * Prefers the exact microsecond position saved on ON_PAUSE/ON_STOP, falls back to the
 * live controller playhead or ViewModel playhead, and clamps strictly to [0, totalDurationUs].
 */
internal fun resolveLifecycleRestorePlayheadUs(
    savedPlayheadUs: Long,
    currentPlayheadUs: Long,
    vmPlayheadMs: Long,
    totalDurationMs: Long
): Long {
    val maxUs = msToUs(totalDurationMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    val preferredUs = when {
        savedPlayheadUs >= 0L -> savedPlayheadUs
        currentPlayheadUs > 0L -> currentPlayheadUs
        vmPlayheadMs > 0L -> msToUs(vmPlayheadMs)
        else -> 0L
    }
    return preferredUs.coerceIn(0L, maxUs)
}

/**
 * Manages Activity/App foreground-background transitions cleanly:
 * - Saves exact playhead position across Recent Apps & process/config transitions
 * - Suspends playback, audio, prefetch, GL rendering, video decoders, and BackgroundWorkGate in background
 * - Restores the exact last preview frame on resume without jumping back to an older keyframe or Clip 0
 */
@Composable
internal fun EditorLifecycleEffect(
    playbackController: PlaybackController,
    audioEngine: AudioEngine?,
    frameDriver: FrameDriver?,
    previewRenderer: PreviewRenderer?,
    previewLoadingCoordinator: PreviewLoadingCoordinator,
    snapshotHolder: SnapshotHolder,
    displayedMs: androidx.compose.runtime.MutableLongState,
    vmPlayheadMs: Long,
    coroutineScope: CoroutineScope,
    onPlaybackStateChangeState: State<(Boolean) -> Unit>,
    onPlayheadUpdateState: State<(Long) -> Unit>,
    onCancelPlayPrep: () -> Unit = {},
    useNativePreviewEngine: Boolean = false,
    nativePreviewController: com.flowcut.app.engine.nativeengine.NativePreviewController? = null
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var savedLifecyclePlayheadUs by rememberSaveable { mutableLongStateOf(-1L) }
    var suspendedByLifecycle by remember { mutableStateOf(false) }
    var glPausedByLifecycle by remember { mutableStateOf(false) }
    val currentVmPlayheadMs by rememberUpdatedState(vmPlayheadMs)
    val currentOnCancelPlayPrep by rememberUpdatedState(onCancelPlayPrep)
    val currentUseNative by rememberUpdatedState(useNativePreviewEngine)
    val currentNativeController by rememberUpdatedState(nativePreviewController)

    DisposableEffect(lifecycleOwner, playbackController, audioEngine, frameDriver, previewRenderer, nativePreviewController) {
        val observer = LifecycleEventObserver { _, event ->
            if (currentUseNative) {
                when (event) {
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                        currentNativeController?.onHostPause()
                        val savedMs = currentNativeController?.currentMasterClockMs()
                            ?: usToMs(playbackController.playhead.timeUs)
                        savedLifecyclePlayheadUs = msToUs(savedMs)
                        displayedMs.longValue = savedMs
                        onPlayheadUpdateState.value.invoke(savedMs)
                        onPlaybackStateChangeState.value.invoke(false)
                        audioEngine?.clock?.stop()
                        frameDriver?.stop()
                        BackgroundWorkGate.setInteractiveActive(false)
                        BackgroundWorkGate.setAppBackgrounded(true)
                    }
                    Lifecycle.Event.ON_RESUME -> {
                        BackgroundWorkGate.setAppBackgrounded(false)
                        currentNativeController?.onHostResume()
                    }
                    else -> Unit
                }
                return@LifecycleEventObserver
            }
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    currentOnCancelPlayPrep()
                    val savedUs = playbackController.playhead.timeUs
                    savedLifecyclePlayheadUs = savedUs
                    if (playbackController.playhead.mode == PlayMode.PLAYING) {
                        playbackController.pause()
                        previewRenderer?.onPausedFromPlayback()
                        onPlaybackStateChangeState.value.invoke(false)
                    }
                    audioEngine?.clock?.stop()
                    val savedMs = usToMs(savedUs)
                    displayedMs.longValue = savedMs
                    onPlayheadUpdateState.value.invoke(savedMs)
                    BackgroundWorkGate.setInteractiveActive(false)
                    BackgroundWorkGate.setAppBackgrounded(true)
                    frameDriver?.stop()
                }
                Lifecycle.Event.ON_STOP -> {
                    val savedUs = playbackController.playhead.timeUs
                    if (savedUs >= 0L) {
                        savedLifecyclePlayheadUs = savedUs
                        val savedMs = usToMs(savedUs)
                        displayedMs.longValue = savedMs
                        onPlayheadUpdateState.value.invoke(savedMs)
                    }
                    if (playbackController.playhead.mode == PlayMode.PLAYING) {
                        playbackController.pause()
                        onPlaybackStateChangeState.value.invoke(false)
                    }
                    audioEngine?.clock?.stop()
                    BackgroundWorkGate.setInteractiveActive(false)
                    BackgroundWorkGate.setAppBackgrounded(true)
                    frameDriver?.stop()
                    val exportStateNow = ExportCoordinator.state.value
                    val isExportingNow = exportStateNow is ExportState.Exporting || exportStateNow is ExportState.Paused
                    if (!isExportingNow && !suspendedByLifecycle) {
                        previewRenderer?.suspendForLifecycle()
                        suspendedByLifecycle = true
                    }
                    if (!glPausedByLifecycle) {
                        previewRenderer?.glSurfaceView?.onPause()
                        glPausedByLifecycle = true
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    BackgroundWorkGate.setAppBackgrounded(false)
                    if (glPausedByLifecycle) {
                        previewRenderer?.glSurfaceView?.onResume()
                        glPausedByLifecycle = false
                    }
                    val restoreUs = resolveLifecycleRestorePlayheadUs(
                        savedPlayheadUs = savedLifecyclePlayheadUs,
                        currentPlayheadUs = playbackController.playhead.timeUs,
                        vmPlayheadMs = currentVmPlayheadMs,
                        totalDurationMs = snapshotHolder.current.totalMs
                    )
                    playbackController.seekTo(restoreUs)
                    val restoreMs = usToMs(restoreUs)
                    displayedMs.longValue = restoreMs
                    onPlayheadUpdateState.value.invoke(restoreMs)

                    val exportStateNow = ExportCoordinator.state.value
                    val isExportingNow = exportStateNow is ExportState.Exporting || exportStateNow is ExportState.Paused
                    if (suspendedByLifecycle && !isExportingNow) {
                        suspendedByLifecycle = false
                        previewRenderer?.startPrefetch(coroutineScope)
                        previewRenderer?.resumeFromLifecycle()
                    } else if (!isExportingNow) {
                        previewRenderer?.requestAccurateSeek()
                        previewRenderer?.requestRender()
                    }
                    if (!isExportingNow) {
                        previewLoadingCoordinator.onExplicitSeekRequested(
                            targetTimeUs = restoreUs,
                            clearSettledUnconditionally = true
                        )
                        frameDriver?.wake()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            BackgroundWorkGate.setAppBackgrounded(false)
        }
    }
}

@Composable
internal fun rememberEditorMediaLaunchers(
    context: Context,
    selectedClipIndex: Int?,
    activeTextOverlayId: String?,
    resolvedViewModel: EditorViewModel?,
    playbackController: PlaybackController,
    previewRenderer: PreviewRenderer?,
    frameDriver: FrameDriver?,
    snapshotHolder: SnapshotHolder,
    coroutineScope: CoroutineScope,
    onCustomFontsLoaded: (List<String>) -> Unit,
    onCustomFontAdded: (String) -> Unit,
    onCoverDialogDismissed: () -> Unit
): EditorMediaLaunchers {
    val currentSelectedClipIndex by rememberUpdatedState(selectedClipIndex)
    val currentActiveTextOverlayId by rememberUpdatedState(activeTextOverlayId)

    LaunchedEffect(Unit) {
        val fonts = withContext(Dispatchers.IO) {
            val fontsDir = File(context.filesDir, "fonts")
            if (fontsDir.exists() && fontsDir.isDirectory) {
                fontsDir.listFiles { f -> f.extension.equals("ttf", true) || f.extension.equals("otf", true) }
                    ?.map { it.absolutePath }
                    .orEmpty()
            } else {
                emptyList()
            }
        }
        onCustomFontsLoaded(fonts)
    }

    val handleReplaceClipUri: (android.net.Uri) -> Unit = { uri ->
        val clipIdx = currentSelectedClipIndex
        if (clipIdx != null) {
            resolvedViewModel?.replaceSelectedClipUri(clipIdx, uri) {
                previewRenderer?.clearTrimPreview()
                if (USE_NEW_CORE) {
                    resolvedViewModel.let { vm ->
                        snapshotHolder.current = vm.getSnapshot()
                    }
                }
                val maxTimelineUs = msToUs(snapshotHolder.current.totalMs).coerceAtLeast(0L)
                val clampedPlayheadUs = playbackController.playhead.timeUs.coerceIn(0L, maxTimelineUs)
                playbackController.seekTo(clampedPlayheadUs)
                previewRenderer?.invalidateDecoders()
                previewRenderer?.requestAccurateSeek()
                frameDriver?.wake()
            }
        }
    }

    val replacePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            handleReplaceClipUri(uri)
        }
    }

    val replaceFallbackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            handleReplaceClipUri(uri)
        }
    }

    val handleOverlayUri: (android.net.Uri) -> Unit = { uri ->
        val vm = resolvedViewModel
        if (vm != null) {
            val mimeType = context.contentResolver.getType(uri) ?: ""
            val isVideo = mimeType.startsWith("video/")
            val targetType = if (isVideo) com.flowcut.app.engine.LayerType.VIDEO else com.flowcut.app.engine.LayerType.IMAGE
            if (!com.flowcut.app.engine.canAddLayerItem(vm.layerItems, targetType)) {
                Toast.makeText(context, com.flowcut.app.editor.getLayerCapLimitMessage(targetType), Toast.LENGTH_SHORT).show()
            } else {
                val prefix = if (isVideo) "overlay_vid_" else "overlay_img_"
                val playheadUs = playbackController.playhead.timeUs
                coroutineScope.launch {
                    vm.setProcessingEdit(true)
                    try {
                        val cachePath = withContext(Dispatchers.IO) {
                            copyUriToCacheFile(context, uri, prefix)
                        }
                        if (cachePath != null) {
                            val addedItem = if (isVideo) {
                                vm.addVideoOverlayAsync(cachePath, playheadUs, 3_000_000L)
                            } else {
                                vm.addImageOverlay(cachePath, playheadUs, 3_000_000L)
                            }
                            if (addedItem != null) {
                                previewRenderer?.requestRender()
                                frameDriver?.wake()
                            }
                        } else {
                            Toast.makeText(context, "Failed to import overlay media", Toast.LENGTH_SHORT).show()
                        }
                    } finally {
                        vm.setProcessingEdit(false)
                    }
                }
            }
        }
    }

    val overlayPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) handleOverlayUri(uri)
    }

    val overlayFallbackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) handleOverlayUri(uri)
    }

    val fontPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val targetId = currentActiveTextOverlayId
            coroutineScope.launch {
                try {
                    val fontFile = withContext(Dispatchers.IO) {
                        val extension = uri.path?.substringAfterLast('.', "")?.lowercase() ?: ""
                        val ext = if (extension == "otf") ".otf" else ".ttf"
                        val fontsDir = File(context.filesDir, "fonts").apply { mkdirs() }
                        val outFile = File(fontsDir, "font_${System.currentTimeMillis()}$ext")
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            outFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        if (outFile.exists() && outFile.length() > 0) outFile else null
                    }
                    if (fontFile != null) {
                        onCustomFontAdded(fontFile.absolutePath)
                        if (targetId != null) {
                            resolvedViewModel?.updateTextFont(targetId, "Custom", fontFile.absolutePath)
                            previewRenderer?.requestRender()
                            frameDriver?.wake()
                        }
                        Toast.makeText(context, "Imported font: ${fontFile.nameWithoutExtension}", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "Failed to load font: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val localAudioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val vm = resolvedViewModel ?: return@rememberLauncherForActivityResult
            val playheadUs = playbackController.playhead.timeUs
            val rawName = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Local Audio"
            coroutineScope.launch {
                vm.setProcessingEdit(true)
                try {
                    val result = withContext(Dispatchers.IO) {
                        val cachePath = copyUriToCacheFile(context, uri, "audio_local_") ?: return@withContext null
                        var durMs = 5000L
                        val nativeMeta = if (com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()) {
                            com.flowcut.app.engine.nativeengine.NativeEngineBridge
                                .probeMediaMetadataFromPathOrUri(context, cachePath)
                        } else {
                            null
                        }
                        if (nativeMeta != null && nativeMeta.durationUs > 0L) {
                            durMs = (nativeMeta.durationUs / 1000L).coerceAtLeast(100L)
                        } else {
                            val retriever = android.media.MediaMetadataRetriever()
                            try {
                                retriever.setDataSource(cachePath)
                                durMs = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 5000L
                            } catch (_: Exception) {
                            } finally {
                                try { retriever.release() } catch (_: Exception) {}
                            }
                        }
                        cachePath to durMs
                    }
                    if (result != null) {
                        val (cachePath, durMs) = result
                        val totalUs = vm.getProjectTotalDurationUs()
                        val remainingUs = (totalUs - playheadUs).coerceAtLeast(1_000_000L)
                        val finalDurUs = minOf(durMs * 1000L, remainingUs).coerceAtLeast(com.flowcut.app.engine.OverlayItem.MIN_DURATION_US)
                        val createdAudio = vm.addAudioOverlay(
                            mediaPath = cachePath,
                            title = rawName,
                            startUs = playheadUs,
                            durationUs = finalDurUs,
                            audioSubType = 0
                        )
                        if (createdAudio != null) {
                            vm.selectOverlay(createdAudio.id)
                        } else {
                            vm.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
                        }
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    } else {
                        Toast.makeText(context, "Failed to import audio file", Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    vm.setProcessingEdit(false)
                }
            }
        }
    }

    val extractVideoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            val vm = resolvedViewModel ?: return@rememberLauncherForActivityResult
            coroutineScope.launch {
                vm.setProcessingEdit(true)
                try {
                    val extractOutcome = withContext(Dispatchers.IO) {
                        val useNativeExtract = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                            .shouldUseNativeFfmpegMediaTools(
                                nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
                            )
                        var extractedPath: String? = null
                        var extractedDurUs = 0L
                        if (useNativeExtract) {
                            val uniqueSuffix = java.util.UUID.randomUUID().toString().substring(0, 8)
                            val outFile = File(
                                persistentMediaDir(context),
                                "audio_extract_${System.currentTimeMillis()}_${uniqueSuffix}.m4a"
                            )
                            val res = com.flowcut.app.engine.nativeengine.NativeEngineBridge
                                .extractAudioStreamFromUri(context, uri, outFile.absolutePath)
                            if (res.success && outFile.exists() && outFile.length() > 0L) {
                                extractedPath = outFile.absolutePath
                                extractedDurUs = res.muxedDurationUs
                            } else {
                                try { outFile.delete() } catch (_: Throwable) {}
                            }
                        }
                        val finalPath = extractedPath ?: copyUriToCacheFile(context, uri, "audio_extract_")
                        if (finalPath == null) {
                            null
                        } else {
                            var durMs = if (extractedDurUs > 0L) (extractedDurUs / 1000L).coerceAtLeast(100L) else 0L
                            if (durMs <= 0L) {
                                val nativeMeta = if (com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()) {
                                    com.flowcut.app.engine.nativeengine.NativeEngineBridge
                                        .probeMediaMetadataFromPathOrUri(context, finalPath)
                                } else {
                                    null
                                }
                                if (nativeMeta != null && nativeMeta.durationUs > 0L) {
                                    durMs = (nativeMeta.durationUs / 1000L).coerceAtLeast(100L)
                                } else {
                                    val retriever = android.media.MediaMetadataRetriever()
                                    try {
                                        retriever.setDataSource(finalPath)
                                        durMs = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 5000L
                                    } catch (_: Exception) {
                                        durMs = 5000L
                                    } finally {
                                        try { retriever.release() } catch (_: Exception) {}
                                    }
                                }
                            }
                            finalPath to durMs.coerceAtLeast(100L)
                        }
                    }
                    if (extractOutcome != null) {
                        val (cachePath, durMs) = extractOutcome
                        val playheadUs = playbackController.playhead.timeUs
                        val totalUs = vm.getProjectTotalDurationUs()
                        val remainingUs = (totalUs - playheadUs).coerceAtLeast(1_000_000L)
                        val finalDurUs = minOf(durMs * 1000L, remainingUs).coerceAtLeast(com.flowcut.app.engine.OverlayItem.MIN_DURATION_US)
                        val createdAudio = vm.addAudioOverlay(
                            mediaPath = cachePath,
                            title = "Extracted Audio",
                            startUs = playheadUs,
                            durationUs = finalDurUs,
                            audioSubType = 0
                        )
                        if (createdAudio != null) {
                            vm.selectOverlay(createdAudio.id)
                        } else {
                            vm.setFocusMode(TimelineFocusState.S5_AUDIO_GROUP)
                        }
                        previewRenderer?.requestRender()
                        frameDriver?.wake()
                    }
                } finally {
                    vm.setProcessingEdit(false)
                }
            }
        }
    }

    val galleryCoverPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
        onResult = { uri ->
            if (uri != null) {
                coroutineScope.launch {
                    resolvedViewModel?.setProcessingEdit(true)
                    try {
                        val cachePath = withContext(Dispatchers.IO) {
                            copyUriToCacheFile(context, uri, "cover_img_")
                        }
                        if (cachePath != null) {
                            resolvedViewModel?.setCoverFromGalleryImage(cachePath)
                            resolvedViewModel?.showToast("Cover updated")
                        } else {
                            resolvedViewModel?.setCoverFromGalleryImage(uri.toString())
                        }
                        onCoverDialogDismissed()
                    } finally {
                        resolvedViewModel?.setProcessingEdit(false)
                    }
                }
            }
        }
    )

    val openReplacePicker: () -> Unit = {
        try {
            replacePickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
        } catch (_: Exception) {
            try {
                replaceFallbackLauncher.launch("video/*")
            } catch (_: Exception) {
                Toast.makeText(context, "Cannot open video picker", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val openOverlayPicker: () -> Unit = {
        val vm = resolvedViewModel
        if (vm != null && !com.flowcut.app.engine.canAddLayerItem(vm.layerItems, com.flowcut.app.engine.LayerType.IMAGE)) {
            Toast.makeText(context, com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.IMAGE), Toast.LENGTH_SHORT).show()
        } else {
            try {
                overlayPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                )
            } catch (_: Exception) {
                try {
                    overlayFallbackLauncher.launch("*/*")
                } catch (_: Exception) {
                    Toast.makeText(context, "Cannot open media picker", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val openLocalAudioPicker: () -> Unit = {
        val vm = resolvedViewModel
        if (vm != null && !com.flowcut.app.engine.canAddLayerItem(vm.layerItems, com.flowcut.app.engine.LayerType.AUDIO)) {
            Toast.makeText(context, com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.AUDIO), Toast.LENGTH_SHORT).show()
        } else {
            try {
                localAudioPickerLauncher.launch("audio/*")
            } catch (_: Exception) {
                Toast.makeText(context, "Cannot open audio picker", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val openExtractVideoPicker: () -> Unit = {
        val vm = resolvedViewModel
        if (vm != null && !com.flowcut.app.engine.canAddLayerItem(vm.layerItems, com.flowcut.app.engine.LayerType.AUDIO)) {
            Toast.makeText(context, com.flowcut.app.editor.getLayerCapLimitMessage(com.flowcut.app.engine.LayerType.AUDIO), Toast.LENGTH_SHORT).show()
        } else {
            try {
                extractVideoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            } catch (_: Exception) {
                Toast.makeText(context, "Cannot open video picker", Toast.LENGTH_SHORT).show()
            }
        }
    }

    return EditorMediaLaunchers(
        openReplacePicker = openReplacePicker,
        openOverlayPicker = openOverlayPicker,
        openLocalAudioPicker = openLocalAudioPicker,
        openExtractVideoPicker = openExtractVideoPicker,
        fontPickerLauncher = fontPickerLauncher,
        galleryCoverPicker = galleryCoverPicker
    )
}

@Composable
internal fun EditorSeekAndCoverEffects(
    isTimelineScrolling: Boolean,
    isTimelineScrollingState: State<Boolean>,
    previewLoadingCoordinator: PreviewLoadingCoordinator,
    previewRenderer: PreviewRenderer?,
    localLoadingManager: LoadingStateManager,
    coroutineScope: CoroutineScope,
    playbackController: PlaybackController,
    currentFocus: TimelineFocusState,
    coverPath: String?,
    coverTimeUs: Long,
    clips: List<Clip>,
    snapshotHolder: SnapshotHolder,
    resolvedViewModel: EditorViewModel?,
    onCoverBitmapDecoded: (ImageBitmap?) -> Unit
) {
    // 1. Timeline scrolling / scrubbing must NEVER block interaction with a global Processing overlay.
    LaunchedEffect(isTimelineScrolling, previewRenderer) {
        previewLoadingCoordinator.onTimelineScrollingChanged(isTimelineScrolling)
        if (isTimelineScrolling) {
            previewRenderer?.isWaitingForFrame = false
            localLoadingManager.setLoading(LoadingSources.SEEKING, false)
        }
    }

    // 2. Seeking / Frame catchup: thread-safe single-owner coordination across GLThread,
    // SurfaceTexture callback thread, and Main thread with monotonic request-generation guards.
    DisposableEffect(previewRenderer, coroutineScope, previewLoadingCoordinator, localLoadingManager) {
        val renderer = previewRenderer
        if (renderer == null) {
            previewLoadingCoordinator.reset()
            localLoadingManager.setLoading(LoadingSources.SEEKING, false)
            return@DisposableEffect onDispose {}
        }
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var seekLoaderGuardJob: Job? = null

        fun runOnMain(block: () -> Unit) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post(block)
            }
        }

        renderer.onSeekRequested = {
            val targetUs = playbackController.playhead.timeUs
            previewLoadingCoordinator.onExplicitSeekRequested(
                targetTimeUs = targetUs,
                clearSettledUnconditionally = true
            )
            runOnMain {
                seekLoaderGuardJob?.cancel()
                seekLoaderGuardJob = null
            }
        }

        renderer.onWaitingForFrameChanged = { waiting ->
            val modeNow = playbackController.playhead.mode
            val scrollingNow = isTimelineScrollingState.value
            val targetUsNow = playbackController.playhead.timeUs
            val firstLatchedNow = renderer.isFirstFrameLatched
            val decision = previewLoadingCoordinator.onRendererWaitingChanged(
                waiting = waiting,
                playMode = modeNow,
                isTimelineScrolling = scrollingNow,
                targetTimeUs = targetUsNow,
                isFirstFrameLatched = firstLatchedNow
            )
            runOnMain {
                if (decision.guardGeneration != previewLoadingCoordinator.currentGeneration()) {
                    return@runOnMain
                }
                seekLoaderGuardJob?.cancel()
                seekLoaderGuardJob = null
                localLoadingManager.setLoading(
                    LoadingSources.SEEKING,
                    decision.showSeekLoader,
                    "Processing..."
                )
                if (decision.showSeekLoader && decision.shouldStartGuardTimer) {
                    val armedGeneration = decision.guardGeneration
                    seekLoaderGuardJob = coroutineScope.launch {
                        delay(1200L)
                        val action = previewLoadingCoordinator.onGuardTimeout(
                            firedGeneration = armedGeneration,
                            currentTargetTimeUs = playbackController.playhead.timeUs
                        )
                        if (action.shouldSettleRenderer) {
                            renderer.markPausedFrameSettled()
                            localLoadingManager.setLoading(LoadingSources.SEEKING, false)
                        }
                    }
                }
            }
        }
        onDispose {
            runOnMain {
                seekLoaderGuardJob?.cancel()
                seekLoaderGuardJob = null
            }
            renderer.onSeekRequested = null
            renderer.onWaitingForFrameChanged = null
            previewLoadingCoordinator.reset()
            localLoadingManager.setLoading(LoadingSources.SEEKING, false)
        }
    }

    LaunchedEffect(currentFocus, previewRenderer) {
        val renderer = previewRenderer ?: return@LaunchedEffect
        val selId = when (currentFocus) {
            is TimelineFocusState.S2_PIP_ITEM -> currentFocus.itemId
            is TimelineFocusState.S3_STICKER_ITEM -> currentFocus.itemId
            is TimelineFocusState.S4_TEXT_ITEM -> currentFocus.itemId
            is TimelineFocusState.S7_FILTER_EFFECT_ITEM -> currentFocus.itemId
            else -> null
        }
        if (renderer.selectedOverlayIdForPreview != selId) {
            renderer.selectedOverlayIdForPreview = selId
            renderer.requestRender()
        }
    }

    val coverDecodeKey = remember(coverPath, coverTimeUs, clips) {
        if (!coverPath.isNullOrEmpty()) {
            "img:$coverPath"
        } else if (clips.isEmpty()) {
            "empty"
        } else {
            val snapshot = snapshotHolder.current
            val n = snapshot.main.n
            var targetClip = clips.first()
            var clipStartUs = 0L
            for (k in 0 until n) {
                val kStartUs = msToUs(snapshot.main.startMs[k])
                val kEndUs = msToUs(snapshot.main.endMs[k])
                if (coverTimeUs in kStartUs..kEndUs) {
                    targetClip = clips.getOrNull(k) ?: clips.first()
                    clipStartUs = kStartUs
                    break
                }
            }
            val tm = resolvedViewModel?.clipTimeMaps?.get(targetClip.id)
            val inUs = tm?.inUs ?: 0L
            val speedFactor = if (tm != null && tm.speedDen > 0) tm.speedNum.toDouble() / tm.speedDen.toDouble() else 1.0
            val frameOffsetUs = (coverTimeUs - clipStartUs).coerceAtLeast(0L)
            val sourceTimeUs = inUs + (frameOffsetUs * speedFactor).toLong()
            "vid:${targetClip.path}:${sourceTimeUs / 100_000L}"
        }
    }

    LaunchedEffect(coverDecodeKey) {
        val decoded: ImageBitmap? = withContext(Dispatchers.IO) {
            try {
                if (!coverPath.isNullOrEmpty()) {
                    val file = File(coverPath)
                    if (file.exists()) {
                        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        android.graphics.BitmapFactory.decodeFile(coverPath, opts)
                        var sample = 1
                        while (opts.outWidth / (sample * 2) >= 80 && opts.outHeight / (sample * 2) >= 80) {
                            sample *= 2
                        }
                        val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                        android.graphics.BitmapFactory.decodeFile(coverPath, decodeOpts)?.asImageBitmap()
                    } else {
                        null
                    }
                } else if (clips.isNotEmpty()) {
                    val snapshot = snapshotHolder.current
                    val n = snapshot.main.n
                    var targetClip = clips.first()
                    var clipStartUs = 0L
                    var found = false
                    for (k in 0 until n) {
                        val kStartUs = msToUs(snapshot.main.startMs[k])
                        val kEndUs = msToUs(snapshot.main.endMs[k])
                        if (coverTimeUs in kStartUs..kEndUs) {
                            targetClip = clips.getOrNull(k) ?: clips.first()
                            clipStartUs = kStartUs
                            found = true
                            break
                        }
                    }
                    if (!found && clips.isNotEmpty()) {
                        targetClip = clips.first()
                        clipStartUs = 0L
                    }

                    val file = File(targetClip.path)
                    if (file.exists() && StillClipMediaDecoder.isDirectStillClipPath(targetClip.path)) {
                        val raw = StillClipMediaDecoder.decodePreviewBitmap(
                            path = targetClip.path,
                            maxW = 128,
                            maxH = 128,
                            preferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                        )
                        if (raw != null) {
                            val scaled = android.graphics.Bitmap.createScaledBitmap(raw, 76, 84, true)
                            if (scaled !== raw && !raw.isRecycled) raw.recycle()
                            scaled.asImageBitmap()
                        } else {
                            null
                        }
                    } else if (file.exists()) {
                        val tm = resolvedViewModel?.clipTimeMaps?.get(targetClip.id)
                        val inUs = tm?.inUs ?: 0L
                        val speedFactor = if (tm != null && tm.speedDen > 0) tm.speedNum.toDouble() / tm.speedDen.toDouble() else 1.0
                        val frameOffsetUs = (coverTimeUs - clipStartUs).coerceAtLeast(0L)
                        val sourceTimeUs = (inUs + (frameOffsetUs * speedFactor).toLong()).coerceAtLeast(0L)

                        val nativeRaw = if (com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                                .shouldUseNativeFfmpegMediaTools(
                                    nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                                    nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
                                )
                        ) {
                            com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmap(
                                filePath = targetClip.path,
                                timeUs = sourceTimeUs,
                                maxEdgePx = 128,
                                fastKeyframe = true,
                                preferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                            )
                        } else {
                            null
                        }

                        if (nativeRaw != null) {
                            val scaled = android.graphics.Bitmap.createScaledBitmap(nativeRaw, 76, 84, true)
                            if (scaled != nativeRaw && !nativeRaw.isRecycled) nativeRaw.recycle()
                            scaled.asImageBitmap()
                        } else {
                            val retriever = android.media.MediaMetadataRetriever()
                            try {
                                retriever.setDataSource(targetClip.path)
                                val raw = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                                    retriever.getScaledFrameAtTime(
                                        sourceTimeUs,
                                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                        128,
                                        128
                                    ) ?: retriever.getFrameAtTime(
                                        sourceTimeUs,
                                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                                    )
                                } else {
                                    retriever.getFrameAtTime(
                                        sourceTimeUs,
                                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                                    )
                                }
                                if (raw != null) {
                                    val scaled = android.graphics.Bitmap.createScaledBitmap(raw, 76, 84, true)
                                    if (scaled != raw) raw.recycle()
                                    scaled.asImageBitmap()
                                } else {
                                    null
                                }
                            } catch (_: Exception) {
                                null
                            } finally {
                                try { retriever.release() } catch (_: Exception) {}
                            }
                        }
                    } else {
                        null
                    }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }
        onCoverBitmapDecoded(decoded)
    }
}
