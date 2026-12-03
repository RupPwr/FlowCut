package com.flowcut.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.core.content.ContextCompat
import com.flowcut.app.editor.AppScreen
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.TransitionRenderer
import com.flowcut.app.model.MAX_CLIPS
import com.flowcut.app.shared.ExportState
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
import com.flowcut.app.ui.HomeScreen
import com.flowcut.app.ui.PreEditCanvasScreen
import com.flowcut.app.ui.SettingsScreen

class MainActivity : ComponentActivity() {

    private val viewModel: EditorViewModel by viewModels()
    private var jankStats: androidx.metrics.performance.JankStats? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                // Logs or tracks jank if needed in debug
            }
        } catch (e: Exception) {
            // Best effort
        }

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

                val handleEditorBackPress = {
                    editorExitGuard.onBackPressed()
                    Unit
                }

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

                // Safe photo picker max limit (must be <= MediaStore.getPickImagesMaxLimit())
                val maxPickerItems = remember {
                    val systemLimit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        try {
                            android.provider.MediaStore.getPickImagesMaxLimit()
                        } catch (_: Exception) {
                            100
                        }
                    } else {
                        try {
                            val method = android.provider.MediaStore::class.java.getMethod("getPickImagesMaxLimit")
                            (method.invoke(null) as? Int) ?: 100
                        } catch (_: Exception) {
                            100
                        }
                    }
                    minOf(MAX_CLIPS, maxOf(2, systemLimit))
                }

                // 1. New Project Video Pickers
                val newProjectMultiplePicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = maxPickerItems)
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        viewModel.createNewProject(uris)
                    }
                }

                val newProjectFallbackPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.GetMultipleContents()
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        viewModel.createNewProject(uris)
                    }
                }

                // 2. Editor "Add clips" Pickers (appends to existing project)
                val remainingSlots = maxOf(2, minOf(maxPickerItems, MAX_CLIPS - uiState.project.clips.size))
                val editorMultiplePicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = remainingSlots)
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        viewModel.importClips(uris)
                    }
                }

                val editorFallbackPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.GetMultipleContents()
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        viewModel.importClips(uris)
                    }
                }

                // Media Permission for Android 11 (API 30) fallback when photo picker is not available
                val mediaPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_VIDEO
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }

                var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { isGranted ->
                    if (isGranted) {
                        pendingAction?.invoke()
                    } else {
                        viewModel.showToast("Storage permission is required to select videos")
                    }
                    pendingAction = null
                }

                val launchWithPermissionIfNeeded: (() -> Unit) -> Unit = { action ->
                    val isPhotoPickerAvail = ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this@MainActivity)
                    if (isPhotoPickerAvail || ContextCompat.checkSelfPermission(this@MainActivity, mediaPermission) == PackageManager.PERMISSION_GRANTED) {
                        action()
                    } else {
                        pendingAction = action
                        permissionLauncher.launch(mediaPermission)
                    }
                }

                val openNewProjectPicker = {
                    launchWithPermissionIfNeeded {
                        if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this@MainActivity)) {
                            newProjectMultiplePicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
                        } else {
                            newProjectFallbackPicker.launch("video/*")
                        }
                    }
                }

                val openEditorAddClipsPicker = {
                    val slots = MAX_CLIPS - uiState.project.clips.size
                    if (slots <= 0) {
                        viewModel.showToast("Maximum clip limit reached ($MAX_CLIPS clips)")
                    } else {
                        launchWithPermissionIfNeeded {
                            if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this@MainActivity)) {
                                editorMultiplePicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                                )
                            } else {
                                editorFallbackPicker.launch("video/*")
                            }
                        }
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

                // Navigation: HomeScreen, SettingsScreen, PreEditCanvasScreen, EditorScreen
                when (uiState.currentScreen) {
                    AppScreen.HOME -> {
                        HomeScreen(
                            currentProject = uiState.project,
                            drafts = uiState.savedDrafts,
                            onNewProjectClick = openNewProjectPicker,
                            onResumeProjectClick = { viewModel.openExistingProject() },
                            onResetAndNewProjectClick = {
                                viewModel.resetProject {
                                    openNewProjectPicker()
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
                                onExportButtonClick = { viewModel.openExportSheet() },
                                onAddClipsClick = openEditorAddClipsPicker,
                                onUndoClick = { viewModel.undo() },
                                onRedoClick = { viewModel.redo() },
                                onPlayPauseClick = { viewModel.playPause() },
                                onSeekScrub = { ms -> viewModel.scrubTo(ms) },
                                onSelectClip = { index -> viewModel.selectClip(index) },
                                onDeleteClip = { index -> viewModel.deleteClip(index) },
                                onSelectJunction = { index -> viewModel.selectJunction(index) },
                                onDeselectAll = { viewModel.deselectAll() },
                                onApplyTransition = { type -> viewModel.applyTransition(type) },
                                onUpdateTransitionDuration = { dur -> viewModel.updateTransitionDurationLive(dur) },
                                onCommitTransitionDuration = { dur -> viewModel.commitTransitionDuration(dur) },
                                onRemoveTransition = { viewModel.removeTransition() },
                                onCloseDurationSheet = { viewModel.closeDurationSheet() },
                                onStartExport = { viewModel.startExport() },
                                onCancelExport = { viewModel.cancelExport() },
                                onShareExport = {
                                    uiState.exportedUri?.let { uri ->
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "video/mp4"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        startActivity(Intent.createChooser(shareIntent, "Share video"))
                                    }
                                },
                                onCloseExportSheet = { viewModel.closeExportSheet() },
                                onPlaybackStateChange = { playing -> viewModel.onPlaybackStateChange(playing) },
                                onPlayheadUpdate = { ms -> viewModel.onPlayheadUpdate(ms) }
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
                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "video/mp4"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    startActivity(Intent.createChooser(shareIntent, "Share video"))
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
        viewModel.onTrimMemory(level)
    }

    override fun onDestroy() {
        super.onDestroy()
        PreviewEventLog.log(PreviewEventType.ACTIVITY_LIFECYCLE, reason = "onDestroy")
        ResourceTracker.logAliveCounts("MainActivity.onDestroy")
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
