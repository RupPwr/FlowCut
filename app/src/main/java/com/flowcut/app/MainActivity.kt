package com.flowcut.app

import android.content.Intent
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.MemoryPressureCoordinator
import com.flowcut.app.engine.perf.UiPerfMonitor
import com.flowcut.app.editor.AppScreen
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.TransitionRenderer
import com.flowcut.app.model.MAX_CLIPS
import com.flowcut.app.shared.ExportState
import com.flowcut.app.storage.GalleryMode
import com.flowcut.app.ui.EditorExitConfirmationOverlay
import com.flowcut.app.ui.EditorExitGuardState
import com.flowcut.app.ui.EditorScreen
import com.flowcut.app.engine.perf.SessionGuard
import com.flowcut.app.engine.perf.PreviewEventLog
import com.flowcut.app.engine.perf.PreviewEventType
import com.flowcut.app.engine.perf.PreviewWatchdog
import com.flowcut.app.engine.perf.ResourceTracker
import com.flowcut.app.ui.FlowCutProgressDialog
import com.flowcut.app.ui.FlowCutTheme
import com.flowcut.app.ui.GalleryScreen
import com.flowcut.app.ui.HomeScreen
import com.flowcut.app.ui.PreEditCanvasScreen
import com.flowcut.app.ui.SettingsScreen

class MainActivity : ComponentActivity() {

    private val viewModel: EditorViewModel by viewModels()
    private var jankStats: androidx.metrics.performance.JankStats? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceCapabilityStore.initialize(applicationContext)
        SessionGuard(this).recordCrashIfAny()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        enableEdgeToEdge()

        try {
            jankStats = androidx.metrics.performance.JankStats.createAndTrack(window) { frameData ->
                UiPerfMonitor.recordFrame(frameData.frameDurationUiNanos, frameData.isJank)
            }
        } catch (e: Exception) {
            // Best effort
        }

        if (savedInstanceState == null) {
            val importUriString = intent?.getStringExtra("import_uri")
            if (importUriString != null) {
                val uri = android.net.Uri.parse(importUriString)
                viewModel.createNewProject(listOf(uri))
            } else if (intent?.getBooleanExtra("open_editor", false) == true) {
                viewModel.navigateTo(AppScreen.EDITOR)
            }

            if (intent?.getBooleanExtra("test_shader_init", false) == true) {
                testShaderWarmup()
            }
        }

        setContent {
            FlowCutTheme {
                val uiState by viewModel.uiState.collectAsState()

                val editorExitGuard = remember { EditorExitGuardState() }

                LaunchedEffect(
                    uiState.currentScreen,
                    uiState.exportSheetVisible,
                    uiState.durationSheetVisible,
                    uiState.isImporting
                ) {
                    if (uiState.currentScreen != AppScreen.EDITOR ||
                        uiState.exportSheetVisible ||
                        uiState.durationSheetVisible ||
                        uiState.isImporting
                    ) {
                        editorExitGuard.reset()
                    }
                }

                val handleEditorBackPress: () -> Unit = remember(editorExitGuard) {
                    {
                        editorExitGuard.onBackPressed()
                        Unit
                    }
                }
                val onExportButtonClickCached: () -> Unit = remember(viewModel) { { viewModel.openExportSheet() } }
                val onUndoClickCached: () -> Unit = remember(viewModel) { { viewModel.undo() } }
                val onRedoClickCached: () -> Unit = remember(viewModel) { { viewModel.redo() } }
                val onPlayPauseClickCached: () -> Unit = remember(viewModel) { { viewModel.playPause() } }
                val onSeekScrubCached: (Long) -> Unit = remember(viewModel) { { ms -> viewModel.scrubTo(ms) } }
                val onSelectClipCached: (Int) -> Unit = remember(viewModel) { { index -> viewModel.selectClip(index) } }
                val onDeleteClipCached: (Int) -> Unit = remember(viewModel) { { index -> viewModel.deleteClip(index) } }
                val onSelectJunctionCached: (Int) -> Unit = remember(viewModel) { { index -> viewModel.selectJunction(index) } }
                val onDeselectAllCached: () -> Unit = remember(viewModel) { { viewModel.deselectAll() } }
                val onApplyTransitionCached: (com.flowcut.app.model.TransitionType) -> Unit = remember(viewModel) { { type -> viewModel.applyTransition(type) } }
                val onUpdateTransitionDurationCached: (Long) -> Unit = remember(viewModel) { { dur -> viewModel.updateTransitionDurationLive(dur) } }
                val onCommitTransitionDurationCached: (Long) -> Unit = remember(viewModel) { { dur -> viewModel.commitTransitionDuration(dur) } }
                val onRemoveTransitionCached: () -> Unit = remember(viewModel) { { viewModel.removeTransition() } }
                val onCloseDurationSheetCached: () -> Unit = remember(viewModel) { { viewModel.closeDurationSheet() } }
                val onStartExportCached: () -> Unit = remember(viewModel) { { viewModel.startExport() } }
                val onCancelExportCached: () -> Unit = remember(viewModel) { { viewModel.cancelExport() } }
                val onShareExportCached: () -> Unit = remember(viewModel) {
                    {
                        viewModel.uiState.value.exportedUri?.let { uri ->
                            shareExportedVideo(uri)
                        }
                    }
                }
                val onCloseExportSheetCached: () -> Unit = remember(viewModel) { { viewModel.closeExportSheet() } }
                val onPlaybackStateChangeCached: (Boolean) -> Unit = remember(viewModel) { { playing -> viewModel.onPlaybackStateChange(playing) } }
                val onPlayheadUpdateCached: (Long) -> Unit = remember(viewModel) { { ms -> viewModel.onPlayheadUpdate(ms) } }

                // Show exit & save-to-drafts confirmation dialog before leaving EditorScreen
                BackHandler(enabled = uiState.currentScreen == AppScreen.EDITOR) {
                    handleEditorBackPress()
                }

                BackHandler(enabled = uiState.currentScreen == AppScreen.PRE_EDIT_IMPORT) {
                    viewModel.cancelPreEditImport()
                }

                BackHandler(enabled = uiState.currentScreen == AppScreen.SETTINGS) {
                    viewModel.closeSettings()
                }

                BackHandler(enabled = uiState.currentScreen == AppScreen.GALLERY && !uiState.isImporting) {
                    viewModel.closeGallery()
                }

                val openNewProjectGallery = {
                    viewModel.openGallery(GalleryMode.NEW_PROJECT)
                }

                val openEditorAddClipsGallery = {
                    val slots = MAX_CLIPS - uiState.project.clips.size
                    if (slots <= 0) {
                        viewModel.showToast("Maximum clip limit reached ($MAX_CLIPS clips)")
                    } else {
                        viewModel.openGallery(GalleryMode.APPEND_TO_EDITOR)
                    }
                }

                // Toast observer
                LaunchedEffect(uiState.toastMessage) {
                    uiState.toastMessage?.let { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        viewModel.clearToast()
                    }
                }

                // Keep screen on during export or active playback when enabled in Video Setting
                LaunchedEffect(
                    uiState.exportState,
                    uiState.isPlaying,
                    uiState.appSettings.videoSettings.keepScreenOnPreview
                ) {
                    val keepOn = uiState.exportState is ExportState.Exporting ||
                        (uiState.isPlaying && uiState.appSettings.videoSettings.keepScreenOnPreview)
                    if (keepOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                // Navigation: HomeScreen, GalleryScreen, SettingsScreen, PreEditCanvasScreen, EditorScreen
                when (uiState.currentScreen) {
                    AppScreen.HOME -> {
                        HomeScreen(
                            currentProject = uiState.project,
                            drafts = uiState.savedDrafts,
                            onNewProjectClick = openNewProjectGallery,
                            onResumeProjectClick = { viewModel.openExistingProject() },
                            onResetAndNewProjectClick = {
                                viewModel.resetProject {
                                    openNewProjectGallery()
                                }
                            },
                            onOpenDraft = { draftId -> viewModel.openDraft(draftId) },
                            onRenameDraft = { draftId, title -> viewModel.renameDraft(draftId, title) },
                            onDuplicateDraft = { draftId -> viewModel.duplicateDraft(draftId) },
                            onDeleteDraft = { draftId -> viewModel.deleteDraft(draftId) },
                            onDeleteDrafts = { draftIds -> viewModel.deleteDrafts(draftIds) },
                            onSettingsClick = { viewModel.openSettings() }
                        )
                    }

                    AppScreen.GALLERY -> {
                        val maxSelectable = if (uiState.galleryMode == GalleryMode.APPEND_TO_EDITOR) {
                            maxOf(1, MAX_CLIPS - uiState.project.clips.size)
                        } else {
                            MAX_CLIPS
                        }
                        GalleryScreen(
                            maxSelectable = maxSelectable,
                            isImporting = uiState.isImporting,
                            onBackClick = { viewModel.closeGallery() },
                            onConfirmSelection = { items ->
                                viewModel.importFromGallery(items, uiState.galleryMode)
                            },
                            onShowMessage = { msg -> viewModel.showToast(msg) }
                        )
                    }

                    AppScreen.SETTINGS -> {
                        SettingsScreen(
                            settings = uiState.appSettings,
                            onBackClick = { viewModel.closeSettings() },
                            onLanguageSelected = { lang -> viewModel.updateAppLanguage(lang) },
                            onUpdateVideoSettings = { vs -> viewModel.updateVideoSettings(vs) },
                            onResetVideoSettings = { viewModel.resetVideoSettings() },
                            onSubmitFeedback = { category, rating, msg, email, includeDevice ->
                                viewModel.submitFeedback(category, rating, msg, email, includeDevice)
                            },
                            onDeleteFeedbackEntry = { entryId -> viewModel.deleteFeedbackEntry(entryId) },
                            onCalculateCacheBytes = { viewModel.calculateCacheSizeBytes() },
                            onClearCache = { viewModel.clearAppCache() },
                            onShowMessage = { msg -> viewModel.showToast(msg) }
                        )
                    }

                    AppScreen.PRE_EDIT_IMPORT -> {
                        val session = uiState.preEditSession
                        if (session != null) {
                            PreEditCanvasScreen(
                                session = session,
                                isImporting = uiState.isImporting,
                                onBackClick = { viewModel.cancelPreEditImport() },
                                onConfirmImport = { viewModel.confirmPreEditImport() },
                                onSelectVideo = { idx -> viewModel.preEditSelectVideo(idx) },
                                onUpdateRange = { videoIdx, startMs, endMs, anchorIsLeft ->
                                    viewModel.preEditUpdateRange(videoIdx, startMs, endMs, anchorIsLeft)
                                },
                                onSlideRange = { videoIdx, deltaMs ->
                                    viewModel.preEditSlideRange(videoIdx, deltaMs)
                                },
                                onToggleIncludeVideo = { videoIdx -> viewModel.preEditToggleIncludeVideo(videoIdx) },
                                onClearNotice = { viewModel.preEditClearNotice() }
                            )
                        }
                    }

                    AppScreen.EDITOR -> {
                        Box(modifier = Modifier.fillMaxSize()) {
                            EditorScreen(
                                timeline = viewModel.timeline,
                                currentMs = uiState.currentMs,
                                isPlaying = uiState.isPlaying,
                                canUndo = uiState.canUndo,
                                canRedo = uiState.canRedo,
                                selectedClipIndex = uiState.selectedClipIndex,
                                selectedJunctionIndex = uiState.selectedJunctionIndex,
                                glSurfaceView = null,
                                exportSheetVisible = uiState.exportSheetVisible,
                                durationSheetVisible = uiState.durationSheetVisible,
                                exportState = uiState.exportState,
                                onBackClick = handleEditorBackPress,
                                onExportButtonClick = onExportButtonClickCached,
                                onAddClipsClick = openEditorAddClipsGallery,
                                onUndoClick = onUndoClickCached,
                                onRedoClick = onRedoClickCached,
                                onPlayPauseClick = onPlayPauseClickCached,
                                onSeekScrub = onSeekScrubCached,
                                onSelectClip = onSelectClipCached,
                                onDeleteClip = onDeleteClipCached,
                                onSelectJunction = onSelectJunctionCached,
                                onDeselectAll = onDeselectAllCached,
                                onApplyTransition = onApplyTransitionCached,
                                onUpdateTransitionDuration = onUpdateTransitionDurationCached,
                                onCommitTransitionDuration = onCommitTransitionDurationCached,
                                onRemoveTransition = onRemoveTransitionCached,
                                onCloseDurationSheet = onCloseDurationSheetCached,
                                onStartExport = onStartExportCached,
                                onCancelExport = onCancelExportCached,
                                onShareExport = onShareExportCached,
                                onCloseExportSheet = onCloseExportSheetCached,
                                onPlaybackStateChange = onPlaybackStateChangeCached,
                                onPlayheadUpdate = onPlayheadUpdateCached
                            )

                            EditorExitConfirmationOverlay(
                                state = editorExitGuard,
                                onCancelClick = { editorExitGuard.onCancel() },
                                onSaveClick = {
                                    if (editorExitGuard.onConfirmSaveAndExit()) {
                                        viewModel.saveDraftAndExitToHome()
                                    }
                                }
                            )
                        }
                    }

                    AppScreen.EXPORT -> {
                        com.flowcut.app.ui.ExportScreen(
                            uiState = uiState,
                            aspectRatioMode = uiState.aspectRatioMode,
                            onBackClick = { viewModel.returnToEditorFromExport() },
                            onPauseExport = { viewModel.pauseExport() },
                            onResumeExport = { viewModel.resumeExport() },
                            onCancelExport = { reason -> viewModel.cancelExport(reason) },
                            onRetryExport = { viewModel.startExport() },
                            onShareExport = {
                                uiState.exportedUri?.let { uri ->
                                    shareExportedVideo(uri)
                                }
                            }
                        )
                    }
                }

                // Blocking import dialog with real incremental progress & safe cancellation
                if (uiState.isImporting) {
                    FlowCutProgressDialog(
                        title = uiState.importProgressText.ifBlank { "Importing..." },
                        progress = uiState.importProgressFraction,
                        onCancel = { viewModel.cancelImport() }
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        PreviewEventLog.log(PreviewEventType.ACTIVITY_LIFECYCLE, reason = "onStart")
    }

    override fun onResume() {
        super.onResume()
        PreviewEventLog.log(PreviewEventType.ACTIVITY_LIFECYCLE, reason = "onResume")
        jankStats?.isTrackingEnabled = true
        viewModel.onAppResume()
    }

    override fun onPause() {
        super.onPause()
        PreviewEventLog.log(PreviewEventType.ACTIVITY_LIFECYCLE, reason = "onPause")
        PreviewWatchdog.onActivityPauseOrStop("MainActivity.onPause")
        jankStats?.isTrackingEnabled = false
        viewModel.onAppBackground()
    }

    override fun onStop() {
        super.onStop()
        PreviewEventLog.log(PreviewEventType.ACTIVITY_LIFECYCLE, reason = "onStop")
        PreviewWatchdog.onActivityPauseOrStop("MainActivity.onStop")
        ResourceTracker.logAliveCounts("MainActivity.onStop")
        viewModel.onAppStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MemoryPressureCoordinator.dispatchTrimMemory(level)
        viewModel.onTrimMemory(level)
    }

    override fun onDestroy() {
        jankStats?.isTrackingEnabled = false
        jankStats = null
        super.onDestroy()
        PreviewEventLog.log(PreviewEventType.ACTIVITY_LIFECYCLE, reason = "onDestroy")
        ResourceTracker.logAliveCounts("MainActivity.onDestroy")
    }

    private fun shareExportedVideo(uri: android.net.Uri) {
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri("Exported video", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, "Share video").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(chooser)
        } catch (_: Throwable) {
            viewModel.showToast("Unable to open share sheet for this video")
        }
    }

    private fun testShaderWarmup() {
        Thread {
            var dpy = EGL14.EGL_NO_DISPLAY
            var ctx = EGL14.EGL_NO_CONTEXT
            var surf = EGL14.EGL_NO_SURFACE
            var renderer: TransitionRenderer? = null
            try {
                dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                if (dpy == EGL14.EGL_NO_DISPLAY) return@Thread
                val vers = IntArray(2)
                if (!EGL14.eglInitialize(dpy, vers, 0, vers, 1)) return@Thread
                val configAttrs = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, 0x0040,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val numConfigs = IntArray(1)
                EGL14.eglChooseConfig(dpy, configAttrs, 0, configs, 0, 1, numConfigs, 0)
                val cfg = configs[0] ?: return@Thread
                val ctxAttrs = intArrayOf(
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                    EGL14.EGL_NONE
                )
                ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
                if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) return@Thread
                val pbufAttrs = intArrayOf(
                    EGL14.EGL_WIDTH, 64,
                    EGL14.EGL_HEIGHT, 64,
                    EGL14.EGL_NONE
                )
                surf = EGL14.eglCreatePbufferSurface(dpy, cfg, pbufAttrs, 0)
                if (surf == null || surf == EGL14.EGL_NO_SURFACE) return@Thread
                if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) return@Thread

                android.util.Log.d("FlowCutPerf", "Offscreen EGL initialized for shader test")
                val rnd = TransitionRenderer(cacheDir)
                renderer = rnd
                val t0 = android.os.SystemClock.elapsedRealtime()
                rnd.init()
                val initMs = android.os.SystemClock.elapsedRealtime() - t0
                android.util.Log.d("FlowCutPerf", "TransitionRenderer init finished in ${initMs} ms")
            } catch (e: Exception) {
                android.util.Log.e("FlowCutPerf", "testShaderWarmup failed", e)
            } finally {
                try { renderer?.release() } catch (_: Exception) {}
                if (dpy != EGL14.EGL_NO_DISPLAY) {
                    try {
                        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    } catch (_: Exception) {}
                    if (surf != null && surf != EGL14.EGL_NO_SURFACE) {
                        try { EGL14.eglDestroySurface(dpy, surf) } catch (_: Exception) {}
                    }
                    if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) {
                        try { EGL14.eglDestroyContext(dpy, ctx) } catch (_: Exception) {}
                    }
                    // Never call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY): it is process-shared with Preview/HWUI.
                    try { EGL14.eglReleaseThread() } catch (_: Exception) {}
                }
            }
        }.start()
    }
}
