package com.flowcut.app.editor

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.flowcut.app.engine.perf.DeviceCapabilityMatrix
import com.flowcut.app.engine.perf.DeviceCapabilityStore
import com.flowcut.app.engine.perf.DeviceProfile
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.QualityBudget
import com.flowcut.app.engine.perf.QualityGovernor
import com.flowcut.app.engine.perf.ThermalMonitor
import com.flowcut.app.engine.perf.UiPerfMonitor
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.flowcut.app.audio.ClipAudioContributor
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.core.timeline.MainIndex
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.ActiveLayerSet
import com.flowcut.app.engine.AnimatedTransformEvaluator
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.BackgroundType
import com.flowcut.app.engine.ClipAnimation
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipChromaKey
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.CompiledLayerPlan
import com.flowcut.app.engine.ExportEngine
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.ExportCapabilitiesCache
import com.flowcut.app.engine.export.ExportCapabilityResolver
import com.flowcut.app.engine.export.ExportCoordinator
import com.flowcut.app.engine.export.ExportRequest
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.engine.LayerTrackGroup
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.engine.PreviewEngine
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.engine.canAddLayer
import com.flowcut.app.engine.canAddLayerItem
import com.flowcut.app.engine.getLayerCap
import com.flowcut.app.engine.clampItemTrimBoundsOnRow
import com.flowcut.app.engine.findAvailableRowOrClamp
import com.flowcut.app.engine.media.ColorInfoCheck
import com.flowcut.app.engine.trackGroup
import com.flowcut.app.ui.timeline.TimelineFocusState
import com.flowcut.app.model.AUTO_PLAY_MARGIN_MS
import com.flowcut.app.model.Clip
import com.flowcut.app.engine.OverlayTextureCache
import com.flowcut.app.engine.PipDecodePolicy
import com.flowcut.app.engine.proxy.PipProxyGenerator
import com.flowcut.app.engine.proxy.ProxyStore
import com.flowcut.app.model.MAX_4K_LONG_SIDE
import com.flowcut.app.model.MAX_4K_SHORT_SIDE
import com.flowcut.app.model.MAX_CLIPS
import com.flowcut.app.model.MAX_TOTAL_MS
import com.flowcut.app.model.ProgramTimeline
import com.flowcut.app.model.Project
import com.flowcut.app.model.TRANSITION_DEFAULT_MS
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import com.flowcut.app.storage.ClipImporter
import com.flowcut.app.storage.DraftLibraryUtils
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.JunctionTransitionDraft
import com.flowcut.app.storage.ImportProgressMath
import com.flowcut.app.storage.NewerProjectException
import com.flowcut.app.storage.PreEditImportMode
import com.flowcut.app.storage.PreEditSelectionLogic
import com.flowcut.app.storage.AppLanguage
import com.flowcut.app.storage.AppSettingsState
import com.flowcut.app.storage.AppSettingsStore
import com.flowcut.app.storage.FeedbackCategory
import com.flowcut.app.storage.FeedbackEntry
import com.flowcut.app.storage.GalleryMediaKind
import com.flowcut.app.storage.GalleryMode
import com.flowcut.app.storage.GallerySelectionItem
import com.flowcut.app.storage.GalleryThumbnailCache
import com.flowcut.app.storage.PreEditSessionState
import com.flowcut.app.storage.ProjectDraftSummary
import com.flowcut.app.storage.ProjectStore
import com.flowcut.app.storage.StillClipGenerator
import com.flowcut.app.storage.VideoSettings
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import com.flowcut.app.shared.ExportState
import com.flowcut.app.ui.media.PipThumbLoader
import com.flowcut.app.ui.media.ThumbnailCapabilityPolicy
import com.flowcut.app.ui.media.ThumbnailService
import com.flowcut.app.ui.media.ThumbnailTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

enum class AppScreen {
    HOME,
    GALLERY,
    SETTINGS,
    PRE_EDIT_IMPORT,
    EDITOR,
    EXPORT
}

data class EditorUiState(
    val currentScreen: AppScreen = AppScreen.HOME,
    val galleryMode: GalleryMode = GalleryMode.NEW_PROJECT,
    val appSettings: AppSettingsState = AppSettingsState(),
    val preEditSession: PreEditSessionState? = null,
    val activeDraftId: String? = null,
    val activeProjectTitle: String = "Project 1",
    val savedDrafts: List<ProjectDraftSummary> = emptyList(),
    val project: Project = Project(),
    val projectRevision: Long = 0L,
    val currentMs: Long = 0L,
    val isPlaying: Boolean = false,
    val selectedClipIndex: Int? = null,
    val selectedJunctionIndex: Int? = null,
    val selectedOverlayId: String? = null,
    val focusMode: TimelineFocusState = TimelineFocusState.S0_NONE,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val isImporting: Boolean = false,
    val isProcessingEdit: Boolean = false,
    val importProgressText: String = "",
    val importProgressFraction: Float? = null,
    val durationSheetVisible: Boolean = false,
    val exportSheetVisible: Boolean = false,
    val exportState: ExportState = ExportState.Ready,
    val exportedUri: Uri? = null,
    val exportErrorMessage: String? = null,
    val exportFallbackNotice: String? = null,
    val exportVerifiedSummary: String? = null,
    val exportPhaseLabel: String? = null,
    val exportEtaLabel: String? = null,
    val exportResolution: Int = 1080,
    val exportFps: Int = 30,
    val exportBitratePreset: Int = 1,
    val exportBitrateBps: Int = 14_000_000,
    val toastMessage: String? = null,
    val isMainTrackMuted: Boolean = false,
    val coverTimeUs: Long = 0L,
    val customCoverPath: String? = null,
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.RATIO_9_16,
    val canvasBgMode: Int = 0,
    val canvasBlurLevel: Float = 0.5f,
    val canvasColorArgb: Int = 0xFF000000.toInt(),
    val canvasGradientId: Int = -1
) {
    val isProcessing: Boolean get() = isProcessingEdit || isImporting

    val aspectRatioFloat: Float get() = when {
        aspectRatioMode == AspectRatioMode.ORIGINAL -> {
            val c = project.clips.firstOrNull()
            if (c != null && c.displayWidth > 0 && c.displayHeight > 0) {
                c.displayWidth.toFloat() / c.displayHeight.toFloat()
            } else {
                9f / 16f
            }
        }
        aspectRatioMode.aspect > 0f -> aspectRatioMode.aspect
        else -> 9f / 16f
    }
}

data class SplitResult(
    val newSnapshot: TimelineSnapshot,
    val newRightClipIndex: Int
)

data class DuplicateResult(
    val newSnapshot: TimelineSnapshot,
    val newIndex: Int,
    val newStartMs: Long
)

data class FreezeResult(
    val newSnapshot: TimelineSnapshot,
    val freezeIndex: Int,
    val freezeStartMs: Long
)

data class ReorderResult(
    val newSnapshot: TimelineSnapshot,
    val syncedPlayheadMs: Long,
    val newSelectedClipIndex: Int?
)

class EditorViewModel(application: Application) : AndroidViewModel(application) {

    val capabilityMatrix: DeviceCapabilityMatrix = DeviceCapabilityStore.getOrInitialize(application)
    val deviceProfile: DeviceProfile = capabilityMatrix.profile
    val qualityBudget: QualityBudget = capabilityMatrix.qualityBudget

    private val perfExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "FlowCut-PerfGovernor")
    }
    private val thermalMonitor = ThermalMonitor(application, perfExecutor)
    val qualityGovernor = QualityGovernor(
        trackGlobal = true,
        onSustainedSevereJank = {
            DeviceCapabilityStore.recordRuntimeFailure(
                com.flowcut.app.engine.perf.RuntimeFailureSignal.SUSTAINED_SEVERE_PREVIEW_JANK
            )
        }
    )

    private val isMemoryPressureActive = AtomicBoolean(false)
    private var lastLateFrames: Long = 0L
    private var lastRenderedFrames: Long = 0L

    private val projectStore = ProjectStore(application)
    private val settingsStore = AppSettingsStore(application)
    private val proxyStore = ProxyStore(application)
    @Volatile
    private var pipProxyGeneratorCreated: Boolean = false
    private val pipProxyGenerator: PipProxyGenerator by lazy {
        pipProxyGeneratorCreated = true
        PipProxyGenerator(application, proxyStore, viewModelScope)
    }
    private val clipImporter = ClipImporter(application)
    private val stillClipGenerator = StillClipGenerator(application)
    private val exportEngine = ExportEngine(application)
    private val undoHistory = EditorUndoHistory()
    private val animEvaluator = AnimatedTransformEvaluator()

    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    val loadingManager = LoadingStateManager(viewModelScope)
    val isLoadingVisible: StateFlow<Boolean> = loadingManager.isLoadingVisible
    val loadingMessage: StateFlow<String> = loadingManager.loadingMessage

    fun setLoading(source: String, isLoading: Boolean, message: String = "Processing...") {
        loadingManager.setLoading(source, isLoading, message)
    }

    fun startLoading(source: String, message: String = "Processing...") {
        loadingManager.startLoading(source, message)
    }

    fun stopLoading(source: String) {
        loadingManager.stopLoading(source)
    }

    fun isSourceLoading(source: String): Boolean = loadingManager.isSourceLoading(source)

    @Volatile
    private var cachedTimelineEntry: Pair<Project, ProgramTimeline>? = null

    val timeline: ProgramTimeline
        get() {
            val proj = _uiState.value.project
            val cached = cachedTimelineEntry
            if (cached != null && cached.first === proj) return cached.second
            val built = ProgramTimeline(proj)
            cachedTimelineEntry = proj to built
            return built
        }

    var previewEngine: PreviewEngine? = null

    private var autoSaveJob: Job? = null
    @Volatile
    private var isImmediateFlushInFlight: Boolean = false
    private var isNewerProjectBlocked = false
    private var exportJob: Job? = null
    private var pendingExportLaunchJob: Job? = null
    private var autoPlayJob: Job? = null
    private var activeImportJob: Job? = null
    private val hydratingDurationPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private var preDragProjectSnapshot: Project? = null

    val clipTimeMaps = mutableMapOf<String, TimeMap>()
    val clipNaturalDurations = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val pathNaturalDurationsCache = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun cancelImport() {
        val job = activeImportJob
        activeImportJob = null
        job?.cancel()
        resetImportUiState()
    }

    private fun resetImportUiState() {
        _uiState.update {
            it.copy(
                isImporting = false,
                importProgressText = "",
                importProgressFraction = null
            )
        }
    }

    // Per-clip volume (0.0f to 2.0f, default 1.0f) and pre-mute memory
    val clipVolumes = mutableMapOf<String, Float>()
    val savedPreMuteVolumes = mutableMapOf<String, Float>()

    // Per-clip transform (rotation: 0/90/180/270, isFlippedH: Boolean)
    val clipTransforms = mutableMapOf<String, ClipTransform>()

    // Per-clip color adjustments (Requirement 1 & 4)
    val clipColorAdjusts = mutableMapOf<String, ClipColorAdjust>()

    // Per-clip canvas background (NONE, COLOR, BLUR)
    val clipBackgrounds = mutableMapOf<String, ClipBackground>()

    // Per-clip chroma key configuration (shared engine & UI behavior with PIP chroma key)
    val clipChromaKeys = mutableMapOf<String, ClipChromaKey>()

    // Per-clip IN / OUT / LOOP animations for Main Video Clips
    val clipAnimations = mutableMapOf<String, ClipAnimation>()

    // Multi-layer Overlay Items
    private var preSheetAspectRatioMode: AspectRatioMode = AspectRatioMode.RATIO_9_16
    private var isAspectRatioUserLocked: Boolean = false
    private var preSheetUserLocked: Boolean = false
    private val _layerItems = mutableStateListOf<OverlayItem>()
    val layerItems: List<OverlayItem> get() = _layerItems

    fun getProjectTotalDurationMs(project: Project = _uiState.value.project): Long =
        ProgramTimeline(project).total

    fun getProjectTotalDurationUs(project: Project = _uiState.value.project): Long =
        msToUs(getProjectTotalDurationMs(project))

    private var temporaryPreviewStickers: List<OverlayItem> = emptyList()
    private var temporaryPreviewReplaceTargetId: String? = null

    private fun resolveImageStickerDimensions(mediaPath: String): Pair<Int, Int> {
        if (mediaPath.isBlank()) return 0 to 0
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(mediaPath, opts)
            var w = opts.outWidth
            var h = opts.outHeight
            if (w > 0 && h > 0) {
                val exif = ExifInterface(mediaPath)
                val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orientation == ExifInterface.ORIENTATION_ROTATE_270
                ) {
                    val tmp = w
                    w = h
                    h = tmp
                }
                w to h
            } else {
                0 to 0
            }
        } catch (_: Throwable) {
            0 to 0
        }
    }

    /**
     * Shows a sticker immediately in Video Preview as a temporary draft without modifying
     * committed Timeline layers, Undo history, or AutoSave state.
     */
    fun previewTemporarySticker(
        stickerGlyph: String = "",
        mediaPath: String = "",
        isReplaceMode: Boolean = false,
        playheadUs: Long = 0L
    ): Boolean {
        if (stickerGlyph.isBlank() && mediaPath.isBlank()) {
            clearTemporaryStickerPreview()
            return false
        }
        val replaceTarget = if (isReplaceMode) {
            val selId = _uiState.value.selectedOverlayId
            if (selId != null) _layerItems.firstOrNull { it.id == selId } else null
        } else {
            null
        }
        if (!isReplaceMode && !canAddLayerItem(_layerItems, LayerType.STICKER)) {
            showToast(getLayerCapLimitMessage(LayerType.STICKER))
            return false
        }
        val (intrinsicW, intrinsicH) = resolveImageStickerDimensions(mediaPath)
        val tempItem = com.flowcut.app.ui.StickerPreviewSessionLogic.buildTemporaryPreviewItem(
            stickerGlyph = stickerGlyph,
            mediaPath = mediaPath,
            intrinsicWidth = intrinsicW,
            intrinsicHeight = intrinsicH,
            playheadUs = playheadUs,
            projectTotalDurationUs = getProjectTotalDurationUs(),
            topZIndex = getTopZIndex(),
            replaceTarget = replaceTarget
        ) ?: return false

        temporaryPreviewReplaceTargetId = replaceTarget?.id
        temporaryPreviewStickers = listOf(tempItem)
        syncLayerPlan(audioChanged = false, scheduleSave = false)
        return true
    }

    /**
     * Clears all temporary sticker previews and restores Preview to the exact committed Project state.
     */
    fun clearTemporaryStickerPreview() {
        val hadPreview = temporaryPreviewStickers.isNotEmpty() || temporaryPreviewReplaceTargetId != null
        val prevIds = temporaryPreviewStickers.map { it.id }
        val prevReplaceId = temporaryPreviewReplaceTargetId
        temporaryPreviewStickers = emptyList()
        temporaryPreviewReplaceTargetId = null
        for (id in prevIds) {
            if (id != prevReplaceId) {
                OverlayTextureCache.requestRemoveFromDefaultCache(id)
            }
        }
        if (hadPreview) {
            syncLayerPlan(audioChanged = false, scheduleSave = false)
        }
    }

    /**
     * Permanently applies the chosen sticker into Timeline/Project when the user taps Done.
     */
    fun commitTemporaryStickerPreview(
        stickerGlyph: String = "",
        mediaPath: String = "",
        isReplaceMode: Boolean = false,
        playheadUs: Long = 0L,
        durationUs: Long = 3_000_000L
    ): Boolean {
        val prevIds = temporaryPreviewStickers.map { it.id }
        val prevReplaceId = temporaryPreviewReplaceTargetId
        temporaryPreviewStickers = emptyList()
        temporaryPreviewReplaceTargetId = null
        for (id in prevIds) {
            if (id != prevReplaceId) {
                OverlayTextureCache.requestRemoveFromDefaultCache(id)
            }
        }
        return if (isReplaceMode) {
            replaceSelectedSticker(newTextOrEmoji = stickerGlyph, newMediaPath = mediaPath)
        } else if (mediaPath.isNotBlank()) {
            addImageStickerOverlay(mediaPath = mediaPath, startUs = playheadUs, durationUs = durationUs) != null
        } else if (stickerGlyph.isNotBlank()) {
            addStickerOverlay(stickerGlyph = stickerGlyph, startUs = playheadUs, durationUs = durationUs) != null
        } else {
            syncLayerPlan(audioChanged = false, scheduleSave = false)
            false
        }
    }

    private fun syncLayerPlan(audioChanged: Boolean = true, scheduleSave: Boolean = true) {
        val items = _layerItems.toList()
        val previewItems = com.flowcut.app.ui.StickerPreviewSessionLogic.mergeForPreview(
            committedItems = items,
            temporaryItems = temporaryPreviewStickers,
            replaceTargetId = temporaryPreviewReplaceTargetId
        )
        val plan = CompiledLayerPlan.compile(previewItems)
        PreviewRenderer.setLayerPlan(plan)
        if (audioChanged) {
            val audioOverlays = items.filter { it.type == LayerType.AUDIO || (it.type == LayerType.VIDEO && it.volume > 0.001f) }
            ClipAudioContributor.syncAudioOverlays(audioOverlays)
        }
        if (scheduleSave) {
            scheduleAutoSave()
        }
    }

    private var pendingBackgroundUndoSnapshot: EditorUndoSnapshot? = null
    private var pendingChromaKeyUndoSnapshot: EditorUndoSnapshot? = null
    private var pendingAnimationUndoSnapshot: EditorUndoSnapshot? = null
    private var pendingColorAdjustUndoSnapshot: EditorUndoSnapshot? = null
    private var pendingOverlayUndoSnapshot: EditorUndoSnapshot? = null
    private var preOverlaySessionSelectedId: String? = null
    private var preOverlaySessionFocusMode: TimelineFocusState = TimelineFocusState.S0_NONE

    /**
     * Lightweight notification emitted by clip-level tools hosted outside EditorScreen
     * (e.g. Main Clip Animation, Chroma Key, Filter) so the Universal Apply to All pill
     * appears and resets its 3-second timer immediately upon any change.
     */
    data class ClipToolChangeEvent(
        val version: Long,
        val kind: String,
        val clipId: String,
        val clipIndex: Int,
        val isCancel: Boolean = false
    )

    private var clipToolChangeSeq: Long = 0L
    private val _clipToolChangeEvent = MutableStateFlow<ClipToolChangeEvent?>(null)
    val clipToolChangeEvent: StateFlow<ClipToolChangeEvent?> = _clipToolChangeEvent.asStateFlow()

    private fun emitClipToolChange(kind: String, clipId: String, clipIndex: Int, isCancel: Boolean = false) {
        clipToolChangeSeq += 1L
        _clipToolChangeEvent.value = ClipToolChangeEvent(
            version = clipToolChangeSeq,
            kind = kind,
            clipId = clipId,
            clipIndex = clipIndex,
            isCancel = isCancel
        )
    }

    private var trimAnchorItemId: String? = null
    private var trimAnchorStartUs: Long = 0L
    private var trimAnchorEndUs: Long = 0L
    private var trimAnchorSourceInUs: Long = 0L
    private var trimAnchorKeyframes: List<OverlayKeyframe> = emptyList()
    private var lastLiveTrimStartUs: Long = Long.MIN_VALUE
    private var lastLiveTrimEndUs: Long = Long.MIN_VALUE

    private var keyframeMoveAnchorItemId: String? = null
    private var keyframeMoveAnchorList: List<OverlayKeyframe> = emptyList()
    private var keyframeMoveAnchorIndex: Int = -1

    private fun clearOverlayDragAnchors() {
        trimAnchorItemId = null
        trimAnchorKeyframes = emptyList()
        lastLiveTrimStartUs = Long.MIN_VALUE
        lastLiveTrimEndUs = Long.MIN_VALUE
        keyframeMoveAnchorItemId = null
        keyframeMoveAnchorList = emptyList()
        keyframeMoveAnchorIndex = -1
    }

    private fun captureOverlayUndoIfNeeded() {
        if (pendingOverlayUndoSnapshot == null) {
            pendingOverlayUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        }
    }

    private fun pushOverlayUndoFromPendingOrNow() {
        val pre = pendingOverlayUndoSnapshot
        pendingOverlayUndoSnapshot = null
        if (pre != null) {
            pushCapturedUndoSnapshot(pre)
        } else {
            pushUndoState()
        }
    }

    fun beginOverlayEditSession() {
        pendingOverlayUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        preOverlaySessionSelectedId = _uiState.value.selectedOverlayId
        preOverlaySessionFocusMode = _uiState.value.focusMode
    }

    fun cancelOverlayEditSession() {
        val pre = pendingOverlayUndoSnapshot
        pendingOverlayUndoSnapshot = null
        clearOverlayDragAnchors()
        if (pre != null) {
            val preIds = pre.layerItems.mapTo(HashSet()) { it.id }
            for (cur in _layerItems) {
                if (cur.id !in preIds) {
                    OverlayTextureCache.requestRemoveFromDefaultCache(cur.id)
                }
            }
            _layerItems.clear()
            _layerItems.addAll(pre.layerItems)
            syncLayerPlan(audioChanged = true, scheduleSave = false)
            _uiState.update {
                it.copy(
                    selectedOverlayId = preOverlaySessionSelectedId,
                    focusMode = preOverlaySessionFocusMode
                )
            }
        }
    }

    fun discardPendingOverlayUndo() {
        pendingOverlayUndoSnapshot = null
    }

    private fun releaseLayerItemResources(removed: OverlayItem) {
        OverlayTextureCache.requestRemoveFromDefaultCache(removed.id)
        if (removed.type == LayerType.VIDEO && removed.mediaPath.isNotEmpty()) {
            val stillUsed = _layerItems.any { it.type == LayerType.VIDEO && it.mediaPath == removed.mediaPath }
            if (!stillUsed) {
                proxyStore.deleteProxyFor(removed.mediaPath)
            }
        }
    }

    private fun shiftKeyframesForTrim(
        baseKeyframes: List<OverlayKeyframe>,
        deltaStartUs: Long,
        newDurationUs: Long
    ): List<OverlayKeyframe> = KeyframeOps.shiftForTrim(baseKeyframes, deltaStartUs, newDurationUs, animEvaluator)

    private fun resolveValidFilterEffectMoveStart(
        itemId: String,
        type: LayerType,
        durUs: Long,
        desiredStartUs: Long,
        totalTimelineUs: Long
    ): Long {
        val safeTotal = totalTimelineUs.coerceAtLeast(durUs)
        val sameTypeNeighbors = _layerItems
            .filter { it.id != itemId && it.type == type }
            .sortedBy { it.startUs }

        var bestStart: Long? = null
        var bestDist = Long.MAX_VALUE

        fun considerGap(gapStart: Long, gapEnd: Long) {
            val clampedGapStart = gapStart.coerceIn(0L, safeTotal)
            val clampedGapEnd = gapEnd.coerceIn(clampedGapStart, safeTotal)
            if (clampedGapEnd - clampedGapStart >= durUs) {
                val cand = desiredStartUs.coerceIn(clampedGapStart, clampedGapEnd - durUs)
                val dist = kotlin.math.abs(cand - desiredStartUs)
                if (dist < bestDist) {
                    bestDist = dist
                    bestStart = cand
                }
            }
        }

        if (sameTypeNeighbors.isEmpty()) {
            return desiredStartUs.coerceIn(0L, (safeTotal - durUs).coerceAtLeast(0L))
        }

        considerGap(0L, sameTypeNeighbors.first().startUs)
        for (i in 0 until sameTypeNeighbors.size - 1) {
            considerGap(sameTypeNeighbors[i].endUs, sameTypeNeighbors[i + 1].startUs)
        }
        considerGap(sameTypeNeighbors.last().endUs, safeTotal)

        return bestStart ?: _layerItems.firstOrNull { it.id == itemId }?.startUs ?: 0L
    }

    private fun reconcileLayerItemsToProject(newProject: Project, shiftDeltaUs: Long = 0L) {
        if (_layerItems.isEmpty()) return
        val newTotalUs = getProjectTotalDurationUs(newProject)
        if (newTotalUs < OverlayItem.MIN_DURATION_US) {
            val removed = _layerItems.toList()
            _layerItems.clear()
            for (r in removed) releaseLayerItemResources(r)
            syncLayerPlan(audioChanged = true, scheduleSave = false)
            _uiState.update { it.copy(selectedOverlayId = null, focusMode = TimelineFocusState.S0_NONE) }
            return
        }
        val updated = mutableListOf<OverlayItem>()
        val dropped = mutableListOf<OverlayItem>()
        var changed = false
        for (item in _layerItems) {
            val shiftedStart = item.startUs + shiftDeltaUs
            val shiftedEnd = item.endUs + shiftDeltaUs
            val clampedStart = shiftedStart.coerceIn(0L, newTotalUs)
            val clampedEnd = shiftedEnd.coerceIn(0L, newTotalUs)
            if (clampedEnd - clampedStart < OverlayItem.MIN_DURATION_US) {
                dropped.add(item)
                changed = true
                continue
            }
            if (clampedStart == item.startUs && clampedEnd == item.endUs) {
                updated.add(item)
                continue
            }
            changed = true
            val leftClipDeltaUs = (clampedStart - shiftedStart).coerceAtLeast(0L)
            val newDurUs = clampedEnd - clampedStart
            val newSourceInUs = if ((item.type == LayerType.AUDIO || item.type == LayerType.VIDEO) && leftClipDeltaUs > 0L) {
                (item.sourceInUs + kotlin.math.round(leftClipDeltaUs.toDouble() * item.speed.toDouble()).toLong()).coerceAtLeast(0L)
            } else item.sourceInUs
            val newKeyframes = shiftKeyframesForTrim(item.keyframes, leftClipDeltaUs, newDurUs)
            val maxFade = (newDurUs / 2L).coerceAtLeast(0L)
            updated.add(
                item.copy(
                    startUs = clampedStart,
                    endUs = clampedEnd,
                    sourceInUs = newSourceInUs,
                    keyframes = newKeyframes,
                    fadeInUs = item.fadeInUs.coerceIn(0L, maxFade),
                    fadeOutUs = item.fadeOutUs.coerceIn(0L, maxFade)
                )
            )
        }
        if (changed) {
            _layerItems.clear()
            _layerItems.addAll(updated)
            for (d in dropped) releaseLayerItemResources(d)
            val remainingIds = updated.mapTo(HashSet()) { it.id }
            val curSel = _uiState.value.selectedOverlayId
            val curFocusItem = _uiState.value.focusMode.currentSelectedItemId
            if ((curSel != null && curSel !in remainingIds) || (curFocusItem != null && curFocusItem !in remainingIds)) {
                _uiState.update { it.copy(selectedOverlayId = null, focusMode = TimelineFocusState.S0_NONE) }
            }
            syncLayerPlan(audioChanged = true, scheduleSave = false)
        }
    }

    private fun pushCapturedUndoSnapshot(snapshot: EditorUndoSnapshot) {
        undoHistory.push(snapshot)
        _uiState.update {
            it.copy(
                canUndo = undoHistory.canUndo,
                canRedo = undoHistory.canRedo
            )
        }
    }

    fun getClipBackground(clipId: String): ClipBackground =
        clipBackgrounds[clipId] ?: ClipBackground.DEFAULT

    fun getClipChromaKey(clipId: String): ClipChromaKey =
        clipChromaKeys[clipId] ?: ClipChromaKey.DEFAULT

    fun setClipChromaKeyLive(clipIndex: Int, chromaKey: ClipChromaKey) {
        val clip = _uiState.value.project.clips.getOrNull(clipIndex) ?: return
        if (pendingChromaKeyUndoSnapshot == null) {
            pendingChromaKeyUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        }
        clipChromaKeys[clip.id] = chromaKey
        RenderStateStore.setClipChromaKey(clip.id, chromaKey)
    }

    fun commitClipChromaKey(clipIndex: Int, chromaKey: ClipChromaKey) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return

        val preEdit = pendingChromaKeyUndoSnapshot
        pendingChromaKeyUndoSnapshot = null
        if (preEdit != null) {
            pushCapturedUndoSnapshot(preEdit)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        clipChromaKeys[clip.id] = chromaKey
        RenderStateStore.setClipChromaKey(clip.id, chromaKey)
        updateProject(currentProject, recordUndo = false)
        emitClipToolChange("CHROMA_KEY", clip.id, clipIndex)
    }

    fun discardPendingChromaKeyUndo() {
        pendingChromaKeyUndoSnapshot = null
        emitClipToolChange("CHROMA_KEY", "", -1, isCancel = true)
    }

    fun getClipAnimation(clipId: String): ClipAnimation =
        clipAnimations[clipId] ?: ClipAnimation.DEFAULT

    fun setClipAnimationLive(clipIndex: Int, animation: ClipAnimation) {
        val clip = _uiState.value.project.clips.getOrNull(clipIndex) ?: return
        val previous = clipAnimations[clip.id] ?: ClipAnimation.DEFAULT
        if (pendingAnimationUndoSnapshot == null) {
            pendingAnimationUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        }
        if (animation.isActive) {
            clipAnimations[clip.id] = animation
        } else {
            clipAnimations.remove(clip.id)
        }
        RenderStateStore.setClipAnimation(clip.id, animation)
        if (animation != previous) {
            emitClipToolChange("ANIMATION", clip.id, clipIndex)
        }
    }

    fun commitClipAnimation(clipIndex: Int, animation: ClipAnimation) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return

        val preEdit = pendingAnimationUndoSnapshot
        pendingAnimationUndoSnapshot = null
        if (preEdit != null) {
            pushCapturedUndoSnapshot(preEdit)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        if (animation.isActive) {
            clipAnimations[clip.id] = animation
        } else {
            clipAnimations.remove(clip.id)
        }
        RenderStateStore.setClipAnimation(clip.id, animation)
        updateProject(currentProject, recordUndo = false)
        emitClipToolChange("ANIMATION", clip.id, clipIndex)
    }

    fun discardPendingAnimationUndo() {
        pendingAnimationUndoSnapshot = null
        emitClipToolChange("ANIMATION", "", -1, isCancel = true)
    }

    fun commitClipBackground(clipIndex: Int, background: ClipBackground) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return

        val preDrag = pendingBackgroundUndoSnapshot
        pendingBackgroundUndoSnapshot = null
        if (preDrag != null) {
            pushCapturedUndoSnapshot(preDrag)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        clipBackgrounds[clip.id] = background
        PreviewRenderer.setClipBackground(clip.id, background)

        val bgMode = if (background.gradientIndex in 0..5) 3 else when (background.type) {
            BackgroundType.NONE -> 0
            BackgroundType.COLOR -> 1
            BackgroundType.BLUR -> 2
        }
        _uiState.update {
            it.copy(
                canvasBgMode = bgMode,
                canvasBlurLevel = background.blurLevel,
                canvasColorArgb = background.colorArgb,
                canvasGradientId = background.gradientIndex
            )
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun setClipBackgroundLive(clipIndex: Int, background: ClipBackground) {
        val clip = _uiState.value.project.clips.getOrNull(clipIndex) ?: return
        if (pendingBackgroundUndoSnapshot == null) {
            pendingBackgroundUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        }
        clipBackgrounds[clip.id] = background
        PreviewRenderer.setClipBackground(clip.id, background)
        val bgMode = if (background.gradientIndex in 0..5) 3 else when (background.type) {
            BackgroundType.NONE -> 0
            BackgroundType.COLOR -> 1
            BackgroundType.BLUR -> 2
        }
        _uiState.update {
            it.copy(
                canvasBgMode = bgMode,
                canvasBlurLevel = background.blurLevel,
                canvasColorArgb = background.colorArgb,
                canvasGradientId = background.gradientIndex
            )
        }
    }

    fun commitApplyBackgroundToAll(background: ClipBackground) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        val preDrag = pendingBackgroundUndoSnapshot
        pendingBackgroundUndoSnapshot = null
        if (preDrag != null) {
            pushCapturedUndoSnapshot(preDrag)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        for (c in currentProject.clips) {
            clipBackgrounds[c.id] = background
            PreviewRenderer.setClipBackground(c.id, background)
        }

        val bgMode = if (background.gradientIndex in 0..5) 3 else when (background.type) {
            BackgroundType.NONE -> 0
            BackgroundType.COLOR -> 1
            BackgroundType.BLUR -> 2
        }
        _uiState.update {
            it.copy(
                canvasBgMode = bgMode,
                canvasBlurLevel = background.blurLevel,
                canvasColorArgb = background.colorArgb,
                canvasGradientId = background.gradientIndex
            )
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun setApplyBackgroundToAllLive(background: ClipBackground) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isNotEmpty() && pendingBackgroundUndoSnapshot == null) {
            pendingBackgroundUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        }
        for (c in currentProject.clips) {
            clipBackgrounds[c.id] = background
            PreviewRenderer.setClipBackground(c.id, background)
        }
        val bgMode = if (background.gradientIndex in 0..5) 3 else when (background.type) {
            BackgroundType.NONE -> 0
            BackgroundType.COLOR -> 1
            BackgroundType.BLUR -> 2
        }
        _uiState.update {
            it.copy(
                canvasBgMode = bgMode,
                canvasBlurLevel = background.blurLevel,
                canvasColorArgb = background.colorArgb,
                canvasGradientId = background.gradientIndex
            )
        }
    }

    fun getClipColorAdjust(clipId: String): ClipColorAdjust =
        clipColorAdjusts[clipId] ?: ClipColorAdjust.DEFAULT

    fun setClipColorAdjustLive(clipIndex: Int, adjust: ClipColorAdjust) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return
        if (pendingColorAdjustUndoSnapshot == null) {
            pendingColorAdjustUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        }
        clipColorAdjusts[clip.id] = adjust
        PreviewRenderer.setClipColorAdjust(clip.id, adjust)
    }

    fun setApplyColorAdjustToAllLive(adjust: ClipColorAdjust) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isNotEmpty() && pendingColorAdjustUndoSnapshot == null) {
            pendingColorAdjustUndoSnapshot = captureCurrentSnapshot().defensiveCopy()
        }
        for (c in currentProject.clips) {
            clipColorAdjusts[c.id] = adjust
            PreviewRenderer.setClipColorAdjust(c.id, adjust)
        }
    }

    fun resetClipColorAdjust(clipIndex: Int) {
        setClipColorAdjustLive(clipIndex, ClipColorAdjust.DEFAULT)
    }

    fun commitClipColorAdjust(clipIndex: Int, adjust: ClipColorAdjust) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return

        val preDrag = pendingColorAdjustUndoSnapshot
        pendingColorAdjustUndoSnapshot = null
        if (preDrag != null) {
            pushCapturedUndoSnapshot(preDrag)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        clipColorAdjusts[clip.id] = adjust
        PreviewRenderer.setClipColorAdjust(clip.id, adjust)

        updateProject(currentProject, recordUndo = false)
    }

    fun commitApplyColorAdjustToAll(adjust: ClipColorAdjust) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        val preDrag = pendingColorAdjustUndoSnapshot
        pendingColorAdjustUndoSnapshot = null
        if (preDrag != null) {
            pushCapturedUndoSnapshot(preDrag)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        for (c in currentProject.clips) {
            clipColorAdjusts[c.id] = adjust
            PreviewRenderer.setClipColorAdjust(c.id, adjust)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun getClipFilterState(clipId: String): com.flowcut.app.engine.ClipFilterState =
        _uiState.value.project.clips.find { it.id == clipId }?.renderParams?.filter
            ?: com.flowcut.app.engine.ClipFilterState.DEFAULT

    fun commitClipFilter(clipIndex: Int, presetId: Int, intensity: Float) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return

        PreviewRenderer.clearLiveFilterOverride(clip.id)
        val existing = clip.renderParams.filter
        val updated = existing.copy(filterPresetId = presetId, filterIntensity = intensity)
        val updatedClip = clip.copy(renderParams = clip.renderParams.copy(filter = updated))
        val updatedClips = currentProject.clips.toMutableList()
        updatedClips[clipIndex] = updatedClip
        val newProject = currentProject.copy(clips = updatedClips)

        updateProject(newProject, recordUndo = true)
        emitClipToolChange("FILTER", clip.id, clipIndex)
    }

    fun commitApplyFilterToAll(presetId: Int, intensity: Float) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        PreviewRenderer.clearLiveFilterOverride()
        val updatedClips = currentProject.clips.map { c ->
            val existing = c.renderParams.filter
            val updated = existing.copy(filterPresetId = presetId, filterIntensity = intensity)
            c.copy(renderParams = c.renderParams.copy(filter = updated))
        }
        val newProject = currentProject.copy(clips = updatedClips)
        updateProject(newProject, recordUndo = true)
    }

    fun commitClipEffect(clipIndex: Int, presetId: Int, intensity: Float) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return

        PreviewRenderer.clearLiveFilterOverride(clip.id)
        val existing = clip.renderParams.filter
        val updated = existing.copy(effectPresetId = presetId, effectIntensity = intensity)
        val updatedClip = clip.copy(renderParams = clip.renderParams.copy(filter = updated))
        val updatedClips = currentProject.clips.toMutableList()
        updatedClips[clipIndex] = updatedClip
        val newProject = currentProject.copy(clips = updatedClips)

        updateProject(newProject, recordUndo = true)
    }

    fun addFilterLayer(
        presetId: Int,
        intensity: Float,
        startUs: Long,
        durationUs: Long = 3_000_000L,
        recordUndo: Boolean = true
    ): OverlayItem? {
        val totalUs = getProjectTotalDurationUs().coerceAtLeast(OverlayItem.MIN_DURATION_US)
        val clampedStart = startUs.coerceIn(0L, maxOf(0L, totalUs - OverlayItem.MIN_DURATION_US))

        val existingItem = _layerItems.firstOrNull { it.type == LayerType.FILTER && clampedStart in it.startUs until it.endUs }
        if (existingItem != null) {
            val updated = existingItem.copy(filterPresetId = presetId, filterIntensity = intensity)
            updateLayerItem(updated, recordUndo = recordUndo)
            selectOverlay(updated.id)
            return updated
        }

        if (!canAddLayerItem(_layerItems, LayerType.FILTER)) {
            showToast(getLayerCapLimitMessage(LayerType.FILTER))
            return null
        }

        val nextItem = _layerItems
            .filter { it.type == LayerType.FILTER && it.startUs > clampedStart }
            .minByOrNull { it.startUs }
        val availableEndUs = minOf(clampedStart + durationUs, nextItem?.startUs ?: totalUs, totalUs)
        if (availableEndUs - clampedStart < OverlayItem.MIN_DURATION_US) {
            showToast("Not enough space between existing filters/effects at this position")
            return null
        }

        val newItem = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.FILTER,
            laneIndex = 0,
            zIndex = (_layerItems.maxOfOrNull { it.zIndex } ?: 0) + 1,
            startUs = clampedStart,
            endUs = availableEndUs,
            filterPresetId = presetId,
            filterIntensity = intensity
        )
        return if (addLayerItem(newItem, recordUndo = recordUndo)) {
            selectOverlay(newItem.id)
            newItem
        } else null
    }

    fun addEffectLayer(
        presetId: Int,
        intensity: Float,
        startUs: Long,
        durationUs: Long = 3_000_000L,
        recordUndo: Boolean = true
    ): OverlayItem? {
        val totalUs = getProjectTotalDurationUs().coerceAtLeast(OverlayItem.MIN_DURATION_US)
        val clampedStart = startUs.coerceIn(0L, maxOf(0L, totalUs - OverlayItem.MIN_DURATION_US))

        val existingItem = _layerItems.firstOrNull { it.type == LayerType.EFFECT && clampedStart in it.startUs until it.endUs }
        if (existingItem != null) {
            val updated = existingItem.copy(effectPresetId = presetId, effectIntensity = intensity)
            updateLayerItem(updated, recordUndo = recordUndo)
            selectOverlay(updated.id)
            return updated
        }

        if (!canAddLayerItem(_layerItems, LayerType.EFFECT)) {
            showToast(getLayerCapLimitMessage(LayerType.EFFECT))
            return null
        }

        val nextItem = _layerItems
            .filter { it.type == LayerType.EFFECT && it.startUs > clampedStart }
            .minByOrNull { it.startUs }
        val availableEndUs = minOf(clampedStart + durationUs, nextItem?.startUs ?: totalUs, totalUs)
        if (availableEndUs - clampedStart < OverlayItem.MIN_DURATION_US) {
            showToast("Not enough space between existing filters/effects at this position")
            return null
        }

        val newItem = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.EFFECT,
            laneIndex = 0,
            zIndex = (_layerItems.maxOfOrNull { it.zIndex } ?: 0) + 1,
            startUs = clampedStart,
            endUs = availableEndUs,
            effectPresetId = presetId,
            effectIntensity = intensity
        )
        return if (addLayerItem(newItem, recordUndo = recordUndo)) {
            selectOverlay(newItem.id)
            newItem
        } else null
    }

    fun applyFilterLayerToAll(itemId: String): Boolean {
        val target = _layerItems.firstOrNull { it.id == itemId && it.type == LayerType.FILTER } ?: return false
        val totalUs = getProjectTotalDurationUs()
        if (totalUs < OverlayItem.MIN_DURATION_US) return false
        captureOverlayUndoIfNeeded()
        // Maintain strict non-overlapping FILTER invariant by replacing any other filter pins
        _layerItems.removeAll { it.type == LayerType.FILTER && it.id != itemId }
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx >= 0) {
            _layerItems[idx] = target.copy(startUs = 0L, endUs = totalUs, laneIndex = 0)
        }
        syncLayerPlan(audioChanged = false, scheduleSave = false)
        return true
    }

    fun addMosaicOverlay(startUs: Long, durationUs: Long = 3_000_000L): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.MOSAIC)) {
            showToast(getLayerCapLimitMessage(LayerType.MOSAIC))
            return null
        }
        val totalUs = getProjectTotalDurationUs().coerceAtLeast(OverlayItem.MIN_DURATION_US)
        val clampedStart = startUs.coerceIn(0L, maxOf(0L, totalUs - OverlayItem.MIN_DURATION_US))
        val endUs = minOf(clampedStart + durationUs, totalUs).coerceAtLeast(clampedStart + OverlayItem.MIN_DURATION_US)
        val newItem = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.MOSAIC,
            laneIndex = -1,
            zIndex = (_layerItems.maxOfOrNull { it.zIndex } ?: 0) + 1,
            startUs = clampedStart,
            endUs = endUs
        )
        return if (addLayerItem(newItem)) {
            selectOverlay(newItem.id)
            newItem
        } else null
    }

    fun updateSelectedFilterLayer(presetId: Int, intensity: Float): OverlayItem? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return null
        val item = _layerItems[idx]
        if (item.type != LayerType.FILTER) return null
        captureOverlayUndoIfNeeded()
        val updated = item.copy(filterPresetId = presetId, filterIntensity = intensity)
        _layerItems[idx] = updated
        syncLayerPlan(audioChanged = false, scheduleSave = false)
        return updated
    }

    fun updateSelectedEffectLayer(presetId: Int, intensity: Float): OverlayItem? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return null
        val item = _layerItems[idx]
        if (item.type != LayerType.EFFECT) return null
        captureOverlayUndoIfNeeded()
        val updated = item.copy(effectPresetId = presetId, effectIntensity = intensity)
        _layerItems[idx] = updated
        syncLayerPlan(audioChanged = false, scheduleSave = false)
        return updated
    }

    fun commitSelectedFilterLayer(presetId: Int, intensity: Float) {
        val selectedId = _uiState.value.selectedOverlayId ?: return
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return
        pushOverlayUndoFromPendingOrNow()
        val item = _layerItems[idx]
        _layerItems[idx] = item.copy(filterPresetId = presetId, filterIntensity = intensity)
        syncLayerPlan(audioChanged = false, scheduleSave = true)
    }

    fun commitSelectedEffectLayer(presetId: Int, intensity: Float) {
        val selectedId = _uiState.value.selectedOverlayId ?: return
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return
        pushOverlayUndoFromPendingOrNow()
        val item = _layerItems[idx]
        _layerItems[idx] = item.copy(effectPresetId = presetId, effectIntensity = intensity)
        syncLayerPlan(audioChanged = false, scheduleSave = true)
    }

    fun addMosaicLayer(
        style: Int,
        intensity: Float,
        feather: Float,
        startUs: Long,
        durationUs: Long = 3_000_000L,
        recordUndo: Boolean = true
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.MOSAIC)) {
            showToast(getLayerCapLimitMessage(LayerType.MOSAIC))
            return null
        }
        val totalUs = getProjectTotalDurationUs().coerceAtLeast(OverlayItem.MIN_DURATION_US)
        val clampedStart = startUs.coerceIn(0L, maxOf(0L, totalUs - OverlayItem.MIN_DURATION_US))
        val endUs = minOf(clampedStart + durationUs, totalUs)
            .coerceAtLeast(clampedStart + OverlayItem.MIN_DURATION_US)
        val newItem = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.MOSAIC,
            laneIndex = -1,
            zIndex = (_layerItems.maxOfOrNull { it.zIndex } ?: 0) + 1,
            startUs = clampedStart,
            endUs = endUs,
            mosaicStyle = style.coerceIn(-1, 7),
            mosaicIntensity = intensity.coerceIn(0.1f, 1.0f),
            mosaicFeather = feather.coerceIn(0.0f, 0.3f)
        )
        return if (addLayerItem(newItem, recordUndo = recordUndo)) {
            selectOverlay(newItem.id)
            newItem
        } else null
    }

    fun updateSelectedMosaicLayer(style: Int, intensity: Float, feather: Float): OverlayItem? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return null
        val item = _layerItems[idx]
        if (item.type != LayerType.MOSAIC) return null
        captureOverlayUndoIfNeeded()
        val updated = item.copy(
            mosaicStyle = style.coerceIn(-1, 7),
            mosaicIntensity = intensity.coerceIn(0.1f, 1.0f),
            mosaicFeather = feather.coerceIn(0.0f, 0.3f)
        )
        _layerItems[idx] = updated
        syncLayerPlan(audioChanged = false, scheduleSave = false)
        return updated
    }

    fun commitSelectedMosaicLayer(style: Int, intensity: Float, feather: Float) {
        val selectedId = _uiState.value.selectedOverlayId ?: return
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return
        val item = _layerItems[idx]
        if (item.type != LayerType.MOSAIC) return
        pushOverlayUndoFromPendingOrNow()
        _layerItems[idx] = item.copy(
            mosaicStyle = style.coerceIn(-1, 7),
            mosaicIntensity = intensity.coerceIn(0.1f, 1.0f),
            mosaicFeather = feather.coerceIn(0.0f, 0.3f)
        )
        syncLayerPlan(audioChanged = false, scheduleSave = true)
    }

    fun getClipTransform(clipId: String): ClipTransform =
        clipTransforms[clipId] ?: ClipTransform.DEFAULT

    fun rotateSelectedClip(): ClipTransform? {
        val selectedIndex = _uiState.value.selectedClipIndex ?: return null
        val clip = _uiState.value.project.clips.getOrNull(selectedIndex) ?: return null
        val current = clipTransforms[clip.id] ?: ClipTransform.DEFAULT
        val nextDeg = (((Math.round(current.rotationDeg / 90.0) * 90 + 90) % 360 + 360) % 360).toFloat()
        val newTransform = current.copy(rotationDeg = nextDeg)

        val currentProject = _uiState.value.project
        pushUndoState(projectSnapshot = currentProject)

        clipTransforms[clip.id] = newTransform
        PreviewRenderer.setClipTransform(clip.id, newTransform)

        updateProject(currentProject, recordUndo = false)
        return newTransform
    }

    fun flipSelectedClip(): ClipTransform? {
        val selectedIndex = _uiState.value.selectedClipIndex ?: return null
        val clip = _uiState.value.project.clips.getOrNull(selectedIndex) ?: return null
        val current = clipTransforms[clip.id] ?: ClipTransform.DEFAULT
        val newTransform = current.copy(isFlippedH = !current.isFlippedH)

        val currentProject = _uiState.value.project
        pushUndoState(projectSnapshot = currentProject)

        clipTransforms[clip.id] = newTransform
        PreviewRenderer.setClipTransform(clip.id, newTransform)

        updateProject(currentProject, recordUndo = false)
        return newTransform
    }

    fun commitClipTransform(clipIndex: Int, transform: ClipTransform) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return

        pushUndoState(projectSnapshot = currentProject)

        clipTransforms[clip.id] = transform
        PreviewRenderer.setClipTransform(clip.id, transform)

        updateProject(currentProject, recordUndo = false)
    }

    fun getClipOpacity(clipId: String): Float =
        getClipTransform(clipId).opacity

    fun setClipTransformLive(clipId: String, transform: ClipTransform) {
        clipTransforms[clipId] = transform
        PreviewRenderer.setClipTransform(clipId, transform)
    }

    fun setClipOpacityLive(clipId: String, opacity: Float) {
        val current = getClipTransform(clipId)
        val updated = current.copy(opacity = opacity.coerceIn(0f, 1f))
        clipTransforms[clipId] = updated
        PreviewRenderer.setClipTransform(clipId, updated)
    }

    fun commitClipOpacity(clipIndex: Int, opacity: Float) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return
        val current = getClipTransform(clip.id)
        val updated = current.copy(opacity = opacity.coerceIn(0f, 1f))
        commitClipTransform(clipIndex, updated)
    }

    fun applyOpacityToAll(opacity: Float) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return
        val clamped = opacity.coerceIn(0f, 1f)

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            val current = clipTransforms[c.id] ?: ClipTransform.DEFAULT
            val newTransform = current.copy(opacity = clamped)
            clipTransforms[c.id] = newTransform
            PreviewRenderer.setClipTransform(c.id, newTransform)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun resetClipOpacity(clipIndex: Int) {
        commitClipOpacity(clipIndex, 1.0f)
    }

    // --- Layer Operations (Phase 2A Foundation & Phase 3 Overlays) ---

    fun findNextAvailableLane(startUs: Long, endUs: Long, excludeItemId: String? = null): Int {
        val occupiedLanes = _layerItems
            .filter { (it.type == LayerType.TEXT || it.type == LayerType.STICKER) && it.id != excludeItemId && it.startUs < endUs && it.endUs > startUs }
            .map { it.laneIndex }
            .toSet()
        var lane = 0
        while (lane in occupiedLanes) {
            lane++
        }
        return lane
    }

    /**
     * Dedicated PIP lane allocator for LayerType.IMAGE and LayerType.VIDEO.
     * Strictly packs into lanes 0, 1, 2, 3 without vertical gaps or sharing with text/stickers.
     */
    fun findNextAvailablePipLane(startUs: Long, endUs: Long, excludeItemId: String? = null): Int {
        val occupiedLanes = _layerItems
            .filter { (it.type == LayerType.IMAGE || it.type == LayerType.VIDEO) && it.id != excludeItemId && it.startUs < endUs && it.endUs > startUs }
            .map { it.laneIndex.coerceIn(0, 3) }
            .toSet()
        for (lane in 0..3) {
            if (lane !in occupiedLanes) return lane
        }
        return 0
    }

    fun getTopZIndex(): Int {
        return (_layerItems.maxOfOrNull { it.zIndex } ?: 0) + 1
    }

    fun addLayerItem(item: OverlayItem, recordUndo: Boolean = true): Boolean {
        if (!canAddLayerItem(_layerItems, item.type)) {
            showToast(getLayerCapLimitMessage(item.type))
            return false
        }
        val trackGrp = item.trackGroup()
        val totalDurationUs = getProjectTotalDurationUs()

        val resolvedStartUs: Long
        val resolvedEndUs: Long
        val assignedLane: Int

        if (trackGrp != null) {
            // PIP or AUDIO: use deterministic 4-row non-overlapping allocator
            val alloc = findAvailableRowOrClamp(
                items = _layerItems,
                group = trackGrp,
                desiredStartUs = item.startUs,
                desiredDurationUs = item.durationUs,
                totalProjectDurationUs = totalDurationUs,
                excludeItemId = item.id
            )
            if (alloc == null) {
                showToast("All 4 tracks are full at this position")
                return false
            }
            assignedLane = alloc.laneIndex
            resolvedStartUs = alloc.startUs
            resolvedEndUs = alloc.endUs
        } else {
            // Text, Sticker, Mosaic, Filter, Effect: clamp strictly to ProgramTimeline total (Fix H9)
            val safeTotal = totalDurationUs.coerceAtLeast(OverlayItem.MIN_DURATION_US)
            resolvedStartUs = item.startUs.coerceIn(0L, maxOf(0L, safeTotal - OverlayItem.MIN_DURATION_US))
            resolvedEndUs = item.endUs.coerceIn(resolvedStartUs + OverlayItem.MIN_DURATION_US, safeTotal)
            if (item.type == LayerType.FILTER || item.type == LayerType.EFFECT) {
                val hasSameTypeOverlap = _layerItems.any {
                    it.id != item.id && it.type == item.type && it.startUs < resolvedEndUs && it.endUs > resolvedStartUs
                }
                if (hasSameTypeOverlap) {
                    showToast("Not enough space between existing filters/effects at this position")
                    return false
                }
                assignedLane = 0
            } else {
                assignedLane = if (item.laneIndex < 0) findNextAvailableLane(resolvedStartUs, resolvedEndUs) else item.laneIndex
            }
        }

        val assignedZ = if (item.zIndex <= 0) getTopZIndex() else item.zIndex
        val resolvedItem = item.copy(
            laneIndex = assignedLane,
            startUs = resolvedStartUs,
            endUs = resolvedEndUs,
            zIndex = assignedZ
        )

        if (recordUndo) {
            pushUndoState()
        }
        _layerItems.add(resolvedItem)
        val affectsAudio = resolvedItem.type == LayerType.AUDIO || resolvedItem.type == LayerType.VIDEO
        syncLayerPlan(audioChanged = affectsAudio, scheduleSave = recordUndo)
        val newFocus = when (resolvedItem.type) {
            LayerType.TEXT -> TimelineFocusState.S4_TEXT_ITEM(resolvedItem.id)
            LayerType.STICKER, LayerType.MOSAIC -> TimelineFocusState.S3_STICKER_ITEM(resolvedItem.id)
            LayerType.VIDEO, LayerType.IMAGE -> TimelineFocusState.S2_PIP_ITEM(resolvedItem.id)
            LayerType.AUDIO -> TimelineFocusState.S6_AUDIO_ITEM(resolvedItem.id)
            LayerType.FILTER, LayerType.EFFECT -> TimelineFocusState.S7_FILTER_EFFECT_ITEM(resolvedItem.id)
            else -> TimelineFocusState.S0_NONE
        }
        _uiState.update {
            it.copy(
                selectedOverlayId = resolvedItem.id,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                focusMode = newFocus
            )
        }
        if (recordUndo) {
            updateProject(_uiState.value.project, recordUndo = false)
        }
        return true
    }

    fun addAudioOverlay(
        mediaPath: String,
        title: String = "Sound",
        startUs: Long,
        durationUs: Long = 3_000_000L,
        audioSubType: Int = 0,
        sourceInUs: Long = 0L,
        volume: Float = 1.0f,
        naturalDurationUs: Long = durationUs
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.AUDIO)) {
            showToast(getLayerCapLimitMessage(LayerType.AUDIO))
            return null
        }
        val endUs = startUs + durationUs
        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.AUDIO,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = endUs,
            text = title,
            mediaPath = mediaPath,
            audioSubType = audioSubType,
            volume = volume,
            sourceInUs = sourceInUs,
            naturalDurationUs = if (naturalDurationUs > 0L) naturalDurationUs else durationUs
        )
        return if (addLayerItem(item)) _layerItems.lastOrNull() else null
    }

    fun hasTextOverlay(): Boolean {
        return _layerItems.any { it.type == LayerType.TEXT }
    }

    fun findTextOverlayAtPlayhead(playheadUs: Long): OverlayItem? {
        return _layerItems
            .filter {
                it.type == LayerType.TEXT &&
                    it.endUs > it.startUs &&
                    playheadUs >= it.startUs &&
                    playheadUs < it.endUs
            }
            .maxByOrNull { it.zIndex }
    }

    fun addTextOverlay(
        text: String = "",
        textColorArgb: Int = 0xFFFFFFFF.toInt(),
        bgStyle: Int = 0,
        startUs: Long,
        durationUs: Long = 3_000_000L
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.TEXT)) {
            showToast(getLayerCapLimitMessage(LayerType.TEXT))
            return null
        }
        val endUs = startUs + durationUs
        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.TEXT,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = endUs,
            text = text,
            textColorArgb = textColorArgb,
            bgStyle = bgStyle
        )
        return if (addLayerItem(item)) _layerItems.lastOrNull() else null
    }

    fun addStickerOverlay(
        stickerGlyph: String,
        startUs: Long,
        durationUs: Long = 3_000_000L
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.STICKER)) {
            showToast(getLayerCapLimitMessage(LayerType.STICKER))
            return null
        }
        val endUs = startUs + durationUs
        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.STICKER,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = endUs,
            text = stickerGlyph
        )
        return if (addLayerItem(item)) _layerItems.lastOrNull() else null
    }

    /**
     * Adds an interactive GPU Mosaic / Privacy Blur Region (Phase 9) to the timeline.
     */
    fun addMosaicOverlay(
        startUs: Long,
        durationUs: Long = 3_000_000L,
        style: Int = 0,
        intensity: Float = 0.5f,
        feather: Float = 0.05f
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.MOSAIC)) {
            showToast(getLayerCapLimitMessage(LayerType.MOSAIC))
            return null
        }
        val endUs = startUs + durationUs
        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.MOSAIC,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = endUs,
            mosaicStyle = style,
            mosaicIntensity = intensity,
            mosaicFeather = feather
        )
        return if (addLayerItem(item)) _layerItems.lastOrNull() else null
    }

    fun liveUpdateMosaic(itemId: String, style: Int, intensity: Float, feather: Float) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx >= 0) {
            captureOverlayUndoIfNeeded()
            val old = _layerItems[idx]
            val updated = old.copy(mosaicStyle = style, mosaicIntensity = intensity, mosaicFeather = feather)
            _layerItems[idx] = updated
            syncLayerPlan(audioChanged = false, scheduleSave = false)
        }
    }

    fun updateMosaic(itemId: String, style: Int, intensity: Float, feather: Float): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        return updateLayerItem(item.copy(
            mosaicStyle = style,
            mosaicIntensity = intensity,
            mosaicFeather = feather
        ))
    }

    fun resolveEffectiveAspect(mode: AspectRatioMode = _uiState.value.aspectRatioMode): Float =
        resolveEffectiveAspectForClip(mode, _uiState.value.project.clips.firstOrNull())

    fun findMatchingAspectRatioMode(displayWidth: Int, displayHeight: Int): AspectRatioMode =
        findMatchingAspectRatioModeForDimensions(displayWidth, displayHeight)

    fun startAspectRatioEditing() {
        preSheetAspectRatioMode = _uiState.value.aspectRatioMode
        preSheetUserLocked = isAspectRatioUserLocked
    }

    fun setAspectRatioLive(mode: AspectRatioMode) {
        isAspectRatioUserLocked = true
        _uiState.update { it.copy(aspectRatioMode = mode) }
        val effective = resolveEffectiveAspect(mode)
        PreviewRenderer.setAspectRatioMode(mode, _uiState.value.project.clips.firstOrNull())
        PreviewRenderer.setCanvasAspectRatio(effective)
    }

    fun setAspectRatioLive(modeIndex: Int) {
        setAspectRatioLive(AspectRatioMode.fromIndex(modeIndex))
    }

    fun setAspectRatioMode(mode: AspectRatioMode) {
        setAspectRatioLive(mode)
    }

    fun commitAspectRatio(mode: AspectRatioMode? = null) {
        isAspectRatioUserLocked = true
        val finalMode = mode ?: _uiState.value.aspectRatioMode
        if (finalMode != preSheetAspectRatioMode) {
            pushUndoState(
                projectSnapshot = _uiState.value.project,
                aspectRatioSnapshot = preSheetAspectRatioMode
            )
            preSheetAspectRatioMode = finalMode
        }
        _uiState.update {
            it.copy(
                aspectRatioMode = finalMode,
                canUndo = undoHistory.canUndo,
                canRedo = undoHistory.canRedo
            )
        }
        val effective = resolveEffectiveAspect(finalMode)
        PreviewRenderer.setAspectRatioMode(finalMode, _uiState.value.project.clips.firstOrNull())
        PreviewRenderer.setCanvasAspectRatio(effective)
        scheduleAutoSave()
    }

    fun cancelAspectRatio() {
        isAspectRatioUserLocked = preSheetUserLocked
        _uiState.update { it.copy(aspectRatioMode = preSheetAspectRatioMode) }
        val effective = resolveEffectiveAspect(preSheetAspectRatioMode)
        PreviewRenderer.setAspectRatioMode(preSheetAspectRatioMode, _uiState.value.project.clips.firstOrNull())
        PreviewRenderer.setCanvasAspectRatio(effective)
    }

    /**
     * Atomically commits both the selected per-clip crop [AspectRatioMode] and clip [rotationDeg]
     * from ClipCropSheet as a single Undo history step, preserving panX/panY/scale/flip/opacity
     * and leaving the project's canvas aspect ratio and source video dimensions untouched.
     */
    fun commitClipCropAndRotation(
        clipIndex: Int,
        mode: AspectRatioMode,
        rotationDeg: Float,
        customCropEnabled: Boolean = false,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f
    ): Boolean {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return false
        val originalTransform = clipTransforms[clip.id] ?: ClipTransform.DEFAULT
        val cleanRotation = if (rotationDeg.isFinite()) rotationDeg else originalTransform.rotationDeg
        var angleDiff = (cleanRotation - originalTransform.rotationDeg) % 360f
        if (angleDiff > 180f) angleDiff -= 360f else if (angleDiff < -180f) angleDiff += 360f
        val safeLeft = if (customCropEnabled) cropLeft.coerceIn(0f, 0.85f) else 0.0f
        val safeTop = if (customCropEnabled) cropTop.coerceIn(0f, 0.85f) else 0.0f
        val safeRight = if (customCropEnabled) cropRight.coerceIn(safeLeft + 0.15f, 1.0f) else 1.0f
        val safeBottom = if (customCropEnabled) cropBottom.coerceIn(safeTop + 0.15f, 1.0f) else 1.0f
        val effectiveCustom = customCropEnabled &&
            (safeLeft > 0.0005f || safeTop > 0.0005f || safeRight < 0.9995f || safeBottom < 0.9995f)
        val finalMode = if (effectiveCustom) AspectRatioMode.ORIGINAL else mode

        val cropChanged = finalMode != originalTransform.cropAspectMode ||
            effectiveCustom != originalTransform.customCropEnabled ||
            (effectiveCustom && (
                kotlin.math.abs(safeLeft - originalTransform.cropLeft) >= 0.0005f ||
                    kotlin.math.abs(safeTop - originalTransform.cropTop) >= 0.0005f ||
                    kotlin.math.abs(safeRight - originalTransform.cropRight) >= 0.0005f ||
                    kotlin.math.abs(safeBottom - originalTransform.cropBottom) >= 0.0005f
                ))
        val rotationChanged = kotlin.math.abs(angleDiff) >= 0.001f

        if (cropChanged || rotationChanged) {
            pushUndoState(projectSnapshot = currentProject)
            val updatedTransform = originalTransform.copy(
                rotationDeg = cleanRotation,
                cropAspectMode = finalMode,
                customCropEnabled = effectiveCustom,
                cropLeft = if (effectiveCustom) safeLeft else 0.0f,
                cropTop = if (effectiveCustom) safeTop else 0.0f,
                cropRight = if (effectiveCustom) safeRight else 1.0f,
                cropBottom = if (effectiveCustom) safeBottom else 1.0f
            )
            clipTransforms[clip.id] = updatedTransform
            PreviewRenderer.setClipTransform(clip.id, updatedTransform)
            updateProject(currentProject, recordUndo = false)
            return true
        } else {
            PreviewRenderer.setClipTransform(clip.id, originalTransform)
            return false
        }
    }

    /**
     * Imports a custom photo sticker from StickerPickerSheet into Row A / Row B as LayerType.STICKER.
     */
    fun addImageStickerOverlay(
        mediaPath: String,
        startUs: Long,
        durationUs: Long = 3_000_000L
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.STICKER)) {
            showToast(getLayerCapLimitMessage(LayerType.STICKER))
            return null
        }
        val endUs = startUs + durationUs
        var intrinsicWidth = 0
        var intrinsicHeight = 0
        try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(mediaPath, boundsOpts)
            var w = boundsOpts.outWidth
            var h = boundsOpts.outHeight
            if (w > 0 && h > 0) {
                val exif = ExifInterface(mediaPath)
                val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orientation == ExifInterface.ORIENTATION_ROTATE_270
                ) {
                    val tmp = w
                    w = h
                    h = tmp
                }
                intrinsicWidth = w
                intrinsicHeight = h
            }
        } catch (_: Throwable) {}

        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.STICKER,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = endUs,
            mediaPath = mediaPath,
            intrinsicWidth = intrinsicWidth,
            intrinsicHeight = intrinsicHeight
        )
        return if (addLayerItem(item)) _layerItems.lastOrNull() else null
    }

    fun addImageOverlay(
        mediaPath: String,
        startUs: Long,
        durationUs: Long = 3_000_000L
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.IMAGE)) {
            showToast(getLayerCapLimitMessage(LayerType.IMAGE))
            return null
        }
        val endUs = startUs + durationUs
        var intrinsicWidth = 0
        var intrinsicHeight = 0
        try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(mediaPath, boundsOpts)
            var w = boundsOpts.outWidth
            var h = boundsOpts.outHeight
            if (w > 0 && h > 0) {
                val exif = ExifInterface(mediaPath)
                val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orientation == ExifInterface.ORIENTATION_ROTATE_270
                ) {
                    val tmp = w
                    w = h
                    h = tmp
                }
                intrinsicWidth = w
                intrinsicHeight = h
            }
        } catch (_: Throwable) {}

        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.IMAGE,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = endUs,
            mediaPath = mediaPath,
            intrinsicWidth = intrinsicWidth,
            intrinsicHeight = intrinsicHeight
        )
        return if (addLayerItem(item)) _layerItems.lastOrNull() else null
    }

    fun addVideoOverlay(
        mediaPath: String,
        startUs: Long,
        durationUs: Long = 3_000_000L
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.VIDEO)) {
            showToast(getLayerCapLimitMessage(LayerType.VIDEO))
            try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
            return null
        }

        val nativeActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()
        val nativeMeta = if (
            com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                nativeEngineActive = nativeActive,
                nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
            )
        ) {
            com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadataFromPath(mediaPath)
        } else {
            null
        }

        val endUs = startUs + durationUs
        var naturalDurUs = 0L
        var formatW = 0
        var formatH = 0
        var formatRot = -1
        var retrW = 0
        var retrH = 0
        var retrRot = 0

        if (nativeMeta != null && nativeMeta.hasVideo && nativeMeta.width > 0 && nativeMeta.height > 0 && nativeMeta.durationUs > 0L) {
            // Native C++ FFmpeg probe succeeded: bypass MediaExtractor, MediaMetadataRetriever, and legacy
            // ColorInfoCheck HDR/10-bit upfront rejection (C++ NativeDeviceQuirkRegistry routes HDR/10-bit to SW+tone-map).
            if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport(
                    nativeMeta.videoCodec,
                    nativeEngineActive = true
                )
            ) {
                showToast("Unsupported video format")
                try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                return null
            }
            naturalDurUs = nativeMeta.durationUs
            retrW = nativeMeta.width
            retrH = nativeMeta.height
            retrRot = nativeMeta.rotation
        } else {
            // Legacy Kotlin fallback (or when Native mode is inactive / circuit-broken)
            val extractor = MediaExtractor()
            var videoTrackFormat: MediaFormat? = null
            try {
                extractor.setDataSource(mediaPath)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("video/")) {
                        videoTrackFormat = format
                        break
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { extractor.release() } catch (_: Throwable) {}
            }

            if (videoTrackFormat == null) {
                showToast("Unsupported video format")
                try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                return null
            }

            val videoMime = videoTrackFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            val bypassHdrReject = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                .shouldBypassLegacyHdrRejection(nativeActive)
            if (!bypassHdrReject) {
                val isAvc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                val isHevc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                val isDolbyVision = videoMime.contains("dolby-vision", ignoreCase = true)
                if (isDolbyVision) {
                    showToast("HDR / 10-bit videos abhi support nahi hain.")
                    try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                    return null
                }
                if (!isAvc && !isHevc) {
                    showToast("Unsupported video format")
                    try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                    return null
                }
                val verdict = ColorInfoCheck.check(videoTrackFormat)
                if (verdict != ColorInfoCheck.Verdict.OK) {
                    showToast("HDR / 10-bit videos abhi support nahi hain.")
                    try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                    return null
                }
            }

            formatW = if (videoTrackFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                videoTrackFormat.getInteger(MediaFormat.KEY_WIDTH)
            } else 0
            formatH = if (videoTrackFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                videoTrackFormat.getInteger(MediaFormat.KEY_HEIGHT)
            } else 0
            formatRot = if (videoTrackFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoTrackFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else -1

            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(mediaPath)
                val widthStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val heightStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val rotationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                val durMsStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                naturalDurUs = (durMsStr?.toLongOrNull() ?: 0L) * 1000L
                retrW = widthStr?.toIntOrNull() ?: 0
                retrH = heightStr?.toIntOrNull() ?: 0
                retrRot = rotationStr?.toIntOrNull() ?: 0
            } catch (_: Throwable) {
            } finally {
                try { retriever.release() } catch (_: Throwable) {}
            }
        }

        val canonicalRot = when {
            formatRot in listOf(0, 90, 180, 270) -> formatRot
            retrRot in listOf(0, 90, 180, 270) -> retrRot
            else -> 0
        }

        val rawW: Int
        val rawH: Int
        if (formatW > 0 && formatH > 0) {
            rawW = formatW
            rawH = formatH
        } else if (retrW > 0 && retrH > 0) {
            if ((canonicalRot == 90 || canonicalRot == 270) && retrW < retrH) {
                // Guard against OEM MediaMetadataRetriever implementations that already return pre-rotated display dimensions
                rawW = retrH
                rawH = retrW
            } else {
                rawW = retrW
                rawH = retrH
            }
        } else {
            rawW = maxOf(formatW, retrW)
            rawH = maxOf(formatH, retrH)
        }

        val displayW = if (canonicalRot == 90 || canonicalRot == 270) rawH else rawW
        val displayH = if (canonicalRot == 90 || canonicalRot == 270) rawW else rawH
        val shortSide = minOf(displayW, displayH)
        val longSide = maxOf(displayW, displayH)

        if (shortSide > MAX_4K_SHORT_SIDE || longSide > MAX_4K_LONG_SIDE) {
            showToast("Video resolution (${displayW}x${displayH}) exceeds maximum 4K limit (${MAX_4K_LONG_SIDE}px).")
            try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
            return null
        }

        val intrinsicWidth = displayW
        val intrinsicHeight = displayH

        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.VIDEO,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = endUs,
            mediaPath = mediaPath,
            intrinsicWidth = intrinsicWidth,
            intrinsicHeight = intrinsicHeight,
            naturalDurationUs = if (naturalDurUs > 0L) naturalDurUs else durationUs
        )
        val added = if (addLayerItem(item)) _layerItems.lastOrNull() else null
        if (added != null) {
            schedulePipProxyForAddedVideoLayer(added)
        }
        return added
    }

    /**
     * Suspending version of [addVideoOverlay] that runs MediaExtractor + MediaMetadataRetriever
     * probing strictly on [Dispatchers.IO] and commits the resulting overlay on the caller thread.
     */
    suspend fun addVideoOverlayAsync(
        mediaPath: String,
        startUs: Long,
        durationUs: Long = 3_000_000L
    ): OverlayItem? {
        if (!canAddLayerItem(_layerItems, LayerType.VIDEO)) {
            showToast(getLayerCapLimitMessage(LayerType.VIDEO))
            withContext(Dispatchers.IO) {
                try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
            }
            return null
        }

        data class ProbeOutcome(
            val errorToast: String? = null,
            val displayW: Int = 0,
            val displayH: Int = 0,
            val naturalDurUs: Long = 0L
        )

        val outcome = withContext(Dispatchers.IO) {
            val nativeActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()
            val nativeMeta = if (
                com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                    nativeEngineActive = nativeActive,
                    nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
                )
            ) {
                com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadataFromPath(mediaPath)
            } else {
                null
            }

            var formatW = 0
            var formatH = 0
            var formatRot = -1
            var naturalDurUs = 0L
            var retrW = 0
            var retrH = 0
            var retrRot = 0

            if (nativeMeta != null && nativeMeta.hasVideo && nativeMeta.width > 0 && nativeMeta.height > 0 && nativeMeta.durationUs > 0L) {
                if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.isVideoCodecAllowedForImport(
                        nativeMeta.videoCodec,
                        nativeEngineActive = true
                    )
                ) {
                    try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                    return@withContext ProbeOutcome(errorToast = "Unsupported video format")
                }
                naturalDurUs = nativeMeta.durationUs
                retrW = nativeMeta.width
                retrH = nativeMeta.height
                retrRot = nativeMeta.rotation
            } else {
                val extractor = MediaExtractor()
                var videoTrackFormat: MediaFormat? = null
                try {
                    extractor.setDataSource(mediaPath)
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/")) {
                            videoTrackFormat = format
                            break
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { extractor.release() } catch (_: Throwable) {}
                }

                if (videoTrackFormat == null) {
                    try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                    return@withContext ProbeOutcome(errorToast = "Unsupported video format")
                }

                val videoMime = videoTrackFormat.getString(MediaFormat.KEY_MIME).orEmpty()
                val bypassHdrReject = com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy
                    .shouldBypassLegacyHdrRejection(nativeActive)
                if (!bypassHdrReject) {
                    val isAvc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                    val isHevc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                    if (videoMime.contains("dolby-vision", ignoreCase = true)) {
                        try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                        return@withContext ProbeOutcome(errorToast = "HDR / 10-bit videos abhi support nahi hain.")
                    }
                    if (!isAvc && !isHevc) {
                        try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                        return@withContext ProbeOutcome(errorToast = "Unsupported video format")
                    }
                    if (ColorInfoCheck.check(videoTrackFormat) != ColorInfoCheck.Verdict.OK) {
                        try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                        return@withContext ProbeOutcome(errorToast = "HDR / 10-bit videos abhi support nahi hain.")
                    }
                }

                formatW = if (videoTrackFormat.containsKey(MediaFormat.KEY_WIDTH)) videoTrackFormat.getInteger(MediaFormat.KEY_WIDTH) else 0
                formatH = if (videoTrackFormat.containsKey(MediaFormat.KEY_HEIGHT)) videoTrackFormat.getInteger(MediaFormat.KEY_HEIGHT) else 0
                formatRot = if (videoTrackFormat.containsKey(MediaFormat.KEY_ROTATION)) videoTrackFormat.getInteger(MediaFormat.KEY_ROTATION) else -1

                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(mediaPath)
                    naturalDurUs = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
                    retrW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    retrH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    retrRot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                } catch (_: Throwable) {
                } finally {
                    try { retriever.release() } catch (_: Throwable) {}
                }
            }

            val canonicalRot = when {
                formatRot in listOf(0, 90, 180, 270) -> formatRot
                retrRot in listOf(0, 90, 180, 270) -> retrRot
                else -> 0
            }
            val rawW: Int
            val rawH: Int
            if (formatW > 0 && formatH > 0) {
                rawW = formatW
                rawH = formatH
            } else if (retrW > 0 && retrH > 0) {
                if ((canonicalRot == 90 || canonicalRot == 270) && retrW < retrH) {
                    rawW = retrH
                    rawH = retrW
                } else {
                    rawW = retrW
                    rawH = retrH
                }
            } else {
                rawW = maxOf(formatW, retrW)
                rawH = maxOf(formatH, retrH)
            }
            val displayW = if (canonicalRot == 90 || canonicalRot == 270) rawH else rawW
            val displayH = if (canonicalRot == 90 || canonicalRot == 270) rawW else rawH
            val shortSide = minOf(displayW, displayH)
            val longSide = maxOf(displayW, displayH)
            if (shortSide > MAX_4K_SHORT_SIDE || longSide > MAX_4K_LONG_SIDE) {
                try { java.io.File(mediaPath).delete() } catch (_: Throwable) {}
                return@withContext ProbeOutcome(
                    errorToast = "Video resolution (${displayW}x${displayH}) exceeds maximum 4K limit (${MAX_4K_LONG_SIDE}px)."
                )
            }
            ProbeOutcome(displayW = displayW, displayH = displayH, naturalDurUs = naturalDurUs)
        }

        if (outcome.errorToast != null) {
            showToast(outcome.errorToast)
            return null
        }

        val item = OverlayItem(
            id = UUID.randomUUID().toString(),
            type = LayerType.VIDEO,
            laneIndex = -1,
            zIndex = 0,
            startUs = startUs,
            endUs = startUs + durationUs,
            mediaPath = mediaPath,
            intrinsicWidth = outcome.displayW,
            intrinsicHeight = outcome.displayH,
            naturalDurationUs = if (outcome.naturalDurUs > 0L) outcome.naturalDurUs else durationUs
        )
        val added = if (addLayerItem(item)) _layerItems.lastOrNull() else null
        if (added != null) {
            schedulePipProxyForAddedVideoLayer(added)
        }
        return added
    }

    private fun schedulePipProxyForAddedVideoLayer(added: OverlayItem) {
        if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldScheduleLegacyPipProxy(
                com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()
            )
        ) {
            // Native C++ engine decodes original PiP media directly (HW + FFmpeg SW fallback) with zero proxy transcoding.
            return
        }
        val mediaPath = added.mediaPath
        if (mediaPath.isEmpty()) return
        // Always warm ProxyStore's lock-free in-memory lookup off Main/GL thread.
        pipProxyGenerator.warmReadyProxyCache(mediaPath)
        val videoLayers = _layerItems.filter { it.type == LayerType.VIDEO && it.mediaPath.isNotEmpty() }
        val totalVideoPips = videoLayers.size
        val hwExhausted = OverlayTextureCache.liveHardwareBudgetCap.get() <
            OverlayTextureCache.defaultPlaybackProfile.maxHardwareStreamDecoders
        val needsProxy = qualityBudget.autoProxy ||
            qualityGovernor.currentLevel != Level.FULL ||
            PipDecodePolicy.shouldAutoGenerateProxy(
                tier = qualityBudget.tier,
                totalVideoPipCount = totalVideoPips,
                intrinsicWidth = added.intrinsicWidth,
                intrinsicHeight = added.intrinsicHeight,
                hwExhausted = hwExhausted
            )
        if (needsProxy) {
            // If stacking a 2nd+ PIP crossed the multi-layer proxy threshold on HIGH tier,
            // also enqueue idle-gated proxies for previously added PIP layers.
            if (totalVideoPips >= 2) {
                for (layer in videoLayers) {
                    pipProxyGenerator.getOrGenerateProxy(layer.mediaPath).invokeOnCompletion {
                        PreviewRenderer.activeInstance?.requestRender()
                        previewEngine?.requestRender()
                    }
                }
            } else {
                pipProxyGenerator.getOrGenerateProxy(mediaPath).invokeOnCompletion {
                    PreviewRenderer.activeInstance?.requestRender()
                    previewEngine?.requestRender()
                }
            }
        }
    }

    fun updateTextOverlay(itemId: String, text: String, textColorArgb: Int, bgStyle: Int, fontIndex: Int? = null): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        val updated = item.copy(
            text = text,
            textColorArgb = textColorArgb,
            bgStyle = bgStyle,
            fontIndex = fontIndex ?: item.fontIndex,
            zIndex = getTopZIndex()
        )
        return updateLayerItem(updated)
    }

    fun updateTextFont(itemId: String, fontIndex: Int): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        val updated = item.copy(fontIndex = fontIndex)
        return updateLayerItem(updated)
    }

    fun getOrResolveTextOverlayAt(playheadUs: Long): OverlayItem? {
        val selectedId = _uiState.value.selectedOverlayId
        if (selectedId != null) {
            val item = _layerItems.firstOrNull { it.id == selectedId }
            if (item != null && item.type == LayerType.TEXT) {
                return item
            }
        }
        val itemUnderPlayhead = _layerItems
            .filter { it.type == LayerType.TEXT && it.startUs <= playheadUs && playheadUs <= it.endUs }
            .maxByOrNull { it.zIndex }

        if (itemUnderPlayhead != null) {
            selectOverlay(itemUnderPlayhead.id)
            return itemUnderPlayhead
        }
        return null
    }

    fun splitOverlay(itemId: String, playheadUs: Long): String? {
        selectOverlay(itemId)
        return splitSelectedOverlayAtPlayhead(playheadUs)
    }

    fun updateTextColorAndAlpha(
        itemId: String,
        textColor: Int, textAlpha: Float,
        labelColor: Int, labelAlpha: Float,
        borderColor: Int, borderAlpha: Float,
        shadowColor: Int, shadowAlpha: Float,
        borderThickness: Float? = null
    ): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        val updated = item.copy(
            textColorArgb = textColor,
            textAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(textAlpha),
            labelColorArgb = labelColor,
            labelAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(labelAlpha),
            borderColorArgb = borderColor,
            borderAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(borderAlpha),
            borderThickness = com.flowcut.app.engine.TextBorderMath.normalizeFraction(borderThickness ?: item.borderThickness),
            shadowColorArgb = shadowColor,
            shadowAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(shadowAlpha)
        )
        return updateLayerItem(updated)
    }

    fun liveUpdateTextColorAndAlpha(
        itemId: String,
        textColor: Int, textAlpha: Float,
        labelColor: Int, labelAlpha: Float,
        borderColor: Int, borderAlpha: Float,
        shadowColor: Int, shadowAlpha: Float,
        borderThickness: Float? = null
    ) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        val updated = cur.copy(
            textColorArgb = textColor,
            textAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(textAlpha),
            labelColorArgb = labelColor,
            labelAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(labelAlpha),
            borderColorArgb = borderColor,
            borderAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(borderAlpha),
            borderThickness = com.flowcut.app.engine.TextBorderMath.normalizeFraction(borderThickness ?: cur.borderThickness),
            shadowColorArgb = shadowColor,
            shadowAlpha = com.flowcut.app.engine.TextBorderMath.normalizeFraction(shadowAlpha)
        )
        _layerItems[idx] = updated
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun updateTextColorAndAlpha(
        itemId: String,
        tabIndex: Int,
        colorArgb: Int,
        alpha: Float
    ): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        val updated = when (tabIndex) {
            0 -> item.copy(textColorArgb = colorArgb, textAlpha = alpha)
            1 -> item.copy(labelColorArgb = colorArgb, labelAlpha = alpha)
            2 -> item.copy(borderColorArgb = colorArgb, borderAlpha = alpha)
            else -> item.copy(shadowColorArgb = colorArgb, shadowAlpha = alpha)
        }
        return updateLayerItem(updated)
    }

    fun liveUpdateTextColorAndAlpha(
        itemId: String,
        tabIndex: Int,
        colorArgb: Int,
        alpha: Float
    ) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        val updated = when (tabIndex) {
            0 -> cur.copy(textColorArgb = colorArgb, textAlpha = alpha)
            1 -> cur.copy(labelColorArgb = colorArgb, labelAlpha = alpha)
            2 -> cur.copy(borderColorArgb = colorArgb, borderAlpha = alpha)
            else -> cur.copy(shadowColorArgb = colorArgb, shadowAlpha = alpha)
        }
        _layerItems[idx] = updated
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun updateTextFont(itemId: String, fontName: String, customPath: String = ""): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        val updated = item.copy(fontName = fontName, customFontPath = customPath)
        return updateLayerItem(updated)
    }

    fun updateTextAnimation(
        itemId: String,
        inType: Int,
        inDurUs: Long,
        outType: Int,
        outDurUs: Long,
        loopType: Int,
        loopDurUs: Long = ClipAnimation.DEFAULT_LOOP_DURATION_US
    ): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        val updated = item.copy(
            animInType = inType,
            animInDurationUs = inDurUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
            animOutType = outType,
            animOutDurationUs = outDurUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
            animLoopType = loopType,
            animLoopDurationUs = loopDurUs.coerceIn(ClipAnimation.MIN_LOOP_DURATION_US, ClipAnimation.MAX_LOOP_DURATION_US)
        )
        return updateLayerItem(updated)
    }

    fun liveUpdateTextAnimation(
        itemId: String,
        inType: Int,
        inDurUs: Long,
        outType: Int,
        outDurUs: Long,
        loopType: Int,
        loopDurUs: Long = ClipAnimation.DEFAULT_LOOP_DURATION_US
    ) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        _layerItems[idx] = cur.copy(
            animInType = inType,
            animInDurationUs = inDurUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
            animOutType = outType,
            animOutDurationUs = outDurUs.coerceIn(ClipAnimation.MIN_IN_OUT_DURATION_US, ClipAnimation.MAX_IN_OUT_DURATION_US),
            animLoopType = loopType,
            animLoopDurationUs = loopDurUs.coerceIn(ClipAnimation.MIN_LOOP_DURATION_US, ClipAnimation.MAX_LOOP_DURATION_US)
        )
        syncLayerPlan(audioChanged = (cur.type == LayerType.AUDIO), scheduleSave = false)
    }

    fun updateTextAdjust(
        itemId: String,
        textAlign: Int,
        letterSpacing: Float,
        lineSpacing: Float,
        opacity: Float,
        isBold: Boolean,
        isItalic: Boolean,
        isUnderline: Boolean,
        isUppercase: Boolean,
        playheadUs: Long? = null
    ): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        val updated = itemWithUpdatedOpacity(item, opacity, playheadUs).copy(
            textAlign = textAlign,
            letterSpacing = letterSpacing,
            lineSpacing = lineSpacing,
            isBold = isBold,
            isItalic = isItalic,
            isUnderline = isUnderline,
            isUppercase = isUppercase
        )
        return updateLayerItem(updated)
    }

    fun liveUpdateTextAdjust(
        itemId: String,
        textAlign: Int,
        letterSpacing: Float,
        lineSpacing: Float,
        opacity: Float,
        isBold: Boolean,
        isItalic: Boolean,
        isUnderline: Boolean,
        isUppercase: Boolean,
        playheadUs: Long? = null
    ) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        _layerItems[idx] = itemWithUpdatedOpacity(cur, opacity, playheadUs).copy(
            textAlign = textAlign,
            letterSpacing = letterSpacing,
            lineSpacing = lineSpacing,
            isBold = isBold,
            isItalic = isItalic,
            isUnderline = isUnderline,
            isUppercase = isUppercase
        )
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun cycleSelectedTextFont(): Int {
        val selectedId = _uiState.value.selectedOverlayId ?: return 0
        val item = _layerItems.firstOrNull { it.id == selectedId } ?: return 0
        val nextFont = (item.fontIndex + 1) % 6
        updateTextFont(selectedId, nextFont)
        return nextFont
    }

    fun liveUpdateTextOverlay(itemId: String, text: String, textColorArgb: Int, bgStyle: Int, fontIndex: Int? = null) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        _layerItems[idx] = cur.copy(
            text = text,
            textColorArgb = textColorArgb,
            bgStyle = bgStyle,
            fontIndex = fontIndex ?: cur.fontIndex
        )
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun removeLayerItem(itemId: String, recordUndo: Boolean = true): Boolean {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return false
        val itemToRemove = _layerItems[idx]
        if (recordUndo) {
            pushUndoState()
        }
        _layerItems.removeAt(idx)
        releaseLayerItemResources(itemToRemove)
        val affectsAudio = itemToRemove.type == LayerType.AUDIO || itemToRemove.type == LayerType.VIDEO
        syncLayerPlan(audioChanged = affectsAudio, scheduleSave = recordUndo)
        _uiState.update {
            if (it.selectedOverlayId == itemId || it.focusMode.currentSelectedItemId == itemId) {
                it.copy(selectedOverlayId = null, focusMode = TimelineFocusState.S0_NONE)
            } else {
                it
            }
        }
        if (recordUndo) {
            updateProject(_uiState.value.project, recordUndo = false)
        }
        return true
    }

    fun updateLayerItem(item: OverlayItem, recordUndo: Boolean = true): Boolean {
        val idx = _layerItems.indexOfFirst { it.id == item.id }
        if (idx < 0) return false
        if (recordUndo) {
            pushOverlayUndoFromPendingOrNow()
        }
        _layerItems[idx] = item
        val affectsAudio = item.type == LayerType.AUDIO || item.type == LayerType.VIDEO
        syncLayerPlan(audioChanged = affectsAudio, scheduleSave = recordUndo)
        _uiState.update {
            it.copy(
                selectedOverlayId = item.id,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        if (recordUndo) {
            updateProject(_uiState.value.project, recordUndo = false)
        }
        return true
    }

    // Phase 7: Advanced GPU Tools (Mask, Crop, Cutout / Chroma Key)
    fun liveUpdatePipMask(itemId: String, maskType: Int, maskFeather: Float, maskInvert: Boolean) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        _layerItems[idx] = cur.copy(
            maskType = maskType,
            maskFeather = maskFeather,
            maskInvert = maskInvert
        )
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun updatePipMask(itemId: String, maskType: Int, maskFeather: Float, maskInvert: Boolean): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        return updateLayerItem(item.copy(
            maskType = maskType,
            maskFeather = maskFeather,
            maskInvert = maskInvert
        ))
    }

    fun liveUpdatePipCrop(itemId: String, cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        _layerItems[idx] = cur.copy(
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropRight = cropRight,
            cropBottom = cropBottom
        )
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun updatePipCrop(itemId: String, cropLeft: Float, cropTop: Float, cropRight: Float, cropBottom: Float): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        return updateLayerItem(item.copy(
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropRight = cropRight,
            cropBottom = cropBottom
        ))
    }

    fun liveUpdatePipCutout(itemId: String, chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        _layerItems[idx] = cur.copy(
            chromaEnabled = chromaEnabled,
            chromaColorArgb = chromaColorArgb,
            chromaThreshold = chromaThreshold,
            chromaBlend = chromaBlend
        )
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun updatePipCutout(itemId: String, chromaEnabled: Boolean, chromaColorArgb: Int, chromaThreshold: Float, chromaBlend: Float): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        return updateLayerItem(item.copy(
            chromaEnabled = chromaEnabled,
            chromaColorArgb = chromaColorArgb,
            chromaThreshold = chromaThreshold,
            chromaBlend = chromaBlend
        ))
    }

    // Phase 8: Sticker Replace, Color Adjustment, and Captions Generator
    fun replaceSelectedSticker(newTextOrEmoji: String = "", newMediaPath: String = ""): Boolean {
        val selectedId = _uiState.value.selectedOverlayId ?: return false
        val item = _layerItems.firstOrNull { it.id == selectedId } ?: return false

        var intrinsicW = item.intrinsicWidth
        var intrinsicH = item.intrinsicHeight
        if (newMediaPath.isNotEmpty()) {
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(newMediaPath, opts)
                var w = opts.outWidth
                var h = opts.outHeight
                if (w > 0 && h > 0) {
                    val exif = ExifInterface(newMediaPath)
                    val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                    if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                        orientation == ExifInterface.ORIENTATION_ROTATE_270
                    ) {
                        val tmp = w
                        w = h
                        h = tmp
                    }
                    intrinsicW = w
                    intrinsicH = h
                }
            } catch (_: Throwable) {}
        } else if (newTextOrEmoji.isNotEmpty()) {
            intrinsicW = 0
            intrinsicH = 0
        }

        val updated = item.copy(
            text = newTextOrEmoji,
            mediaPath = newMediaPath,
            intrinsicWidth = intrinsicW,
            intrinsicHeight = intrinsicH
        )
        return updateLayerItem(updated)
    }

    fun liveUpdateOverlayAdjust(
        itemId: String,
        opacity: Float,
        brightness: Float,
        contrast: Float,
        saturation: Float,
        clarity: Float = 0.0f,
        uhd: Float = 0.0f,
        playheadUs: Long? = null
    ) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val cur = _layerItems[idx]
        _layerItems[idx] = itemWithUpdatedOpacity(cur, opacity, playheadUs).copy(
            adjustBrightness = brightness.coerceIn(-0.5f, 0.5f),
            adjustContrast = contrast.coerceIn(0.5f, 1.8f),
            adjustSaturation = saturation.coerceIn(0.0f, 2.0f),
            adjustClarity = clarity.coerceIn(-1.0f, 1.0f),
            adjustUhd = uhd.coerceIn(0.0f, 1.0f)
        )
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun updateOverlayAdjust(
        itemId: String,
        opacity: Float,
        brightness: Float,
        contrast: Float,
        saturation: Float,
        clarity: Float = 0.0f,
        uhd: Float = 0.0f,
        playheadUs: Long? = null
    ): Boolean {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return false
        return updateLayerItem(itemWithUpdatedOpacity(item, opacity, playheadUs).copy(
            adjustBrightness = brightness.coerceIn(-0.5f, 0.5f),
            adjustContrast = contrast.coerceIn(0.5f, 1.8f),
            adjustSaturation = saturation.coerceIn(0.0f, 2.0f),
            adjustClarity = clarity.coerceIn(-1.0f, 1.0f),
            adjustUhd = uhd.coerceIn(0.0f, 1.0f)
        ))
    }

    private fun isPipOverlayType(type: LayerType): Boolean =
        type == LayerType.VIDEO || type == LayerType.IMAGE

    fun getEffectivePipColorAdjust(item: OverlayItem): ClipColorAdjust {
        if (!item.colorAdjust.isIdentity) return item.colorAdjust
        val hasLegacy = item.adjustBrightness != 0.0f ||
            item.adjustContrast != 1.0f ||
            item.adjustSaturation != 1.0f ||
            item.adjustClarity != 0.0f ||
            item.adjustUhd != 0.0f
        if (!hasLegacy) return ClipColorAdjust.DEFAULT
        return ClipColorAdjust(
            brightness = (item.adjustBrightness / 0.35f).coerceIn(-1.0f, 1.0f),
            contrast = ((item.adjustContrast - 1.0f) / 0.85f).coerceIn(-1.0f, 1.0f),
            saturation = (item.adjustSaturation - 1.0f).coerceIn(-1.0f, 1.0f),
            clarity = item.adjustClarity.coerceIn(-1.0f, 1.0f),
            sharpPlus = item.adjustUhd.coerceIn(0.0f, 1.0f)
        )
    }

    fun getAllPipColorAdjusts(): Map<String, ClipColorAdjust> =
        _layerItems
            .filter { isPipOverlayType(it.type) }
            .associate { it.id to getEffectivePipColorAdjust(it) }

    private fun OverlayItem.withPipColorAdjust(adjust: ClipColorAdjust): OverlayItem = copy(
        colorAdjust = adjust,
        adjustBrightness = 0.0f,
        adjustContrast = 1.0f,
        adjustSaturation = 1.0f,
        adjustClarity = 0.0f,
        adjustUhd = 0.0f
    )

    fun liveUpdatePipColorAdjust(
        itemId: String,
        adjust: ClipColorAdjust,
        applyToAllPip: Boolean,
        originalPipAdjusts: Map<String, ClipColorAdjust>
    ) {
        if (_layerItems.none { it.id == itemId }) return
        captureOverlayUndoIfNeeded()
        var changed = false
        for (i in _layerItems.indices) {
            val cur = _layerItems[i]
            if (!isPipOverlayType(cur.type)) continue
            val targetAdjust = if (applyToAllPip || cur.id == itemId) {
                adjust
            } else {
                originalPipAdjusts[cur.id] ?: cur.colorAdjust
            }
            if (cur.colorAdjust != targetAdjust ||
                cur.adjustBrightness != 0.0f ||
                cur.adjustContrast != 1.0f ||
                cur.adjustSaturation != 1.0f ||
                cur.adjustClarity != 0.0f ||
                cur.adjustUhd != 0.0f
            ) {
                _layerItems[i] = cur.withPipColorAdjust(targetAdjust)
                changed = true
            }
        }
        if (changed) {
            syncLayerPlan(audioChanged = false, scheduleSave = false)
        }
    }

    fun commitPipColorAdjust(
        itemId: String,
        adjust: ClipColorAdjust,
        applyToAllPip: Boolean
    ): Boolean {
        val targetItem = _layerItems.firstOrNull { it.id == itemId } ?: return false
        pushOverlayUndoFromPendingOrNow()
        for (i in _layerItems.indices) {
            val cur = _layerItems[i]
            if (applyToAllPip) {
                if (isPipOverlayType(cur.type)) {
                    _layerItems[i] = cur.withPipColorAdjust(adjust)
                }
            } else if (cur.id == itemId) {
                _layerItems[i] = cur.withPipColorAdjust(adjust)
            }
        }
        val affectsAudio = targetItem.type == LayerType.VIDEO
        syncLayerPlan(audioChanged = affectsAudio, scheduleSave = true)
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun getRemainingCaptionSlots(): Int {
        val currentTextCount = _layerItems.count { it.type == LayerType.TEXT }
        return (40 - currentTextCount).coerceAtLeast(0)
    }

    fun generateCaptionsFromText(
        rawText: String,
        startUs: Long = 0L,
        endUs: Long = 0L
    ): Int {
        val timelineDuration = getProjectTotalDurationUs().coerceAtLeast(1_000_000L)
        val effectiveStart = startUs.coerceAtLeast(0L)
        val effectiveEnd = if (endUs > effectiveStart) minOf(endUs, timelineDuration) else timelineDuration
        val remainingSlots = getRemainingCaptionSlots()
        if (remainingSlots <= 0) {
            showToast(getLayerCapLimitMessage(LayerType.TEXT))
            return 0
        }
        val cues = CaptionParser.parseInputToTimedCues(
            input = rawText,
            startUs = effectiveStart,
            endUs = effectiveEnd,
            minDurationUs = OverlayItem.MIN_DURATION_US,
            maxCues = remainingSlots.coerceAtLeast(1)
        )
        return generateTimedCaptions(cues)
    }

    fun generateCaptions(
        phrases: List<String>,
        startUs: Long = 0L,
        endUs: Long = 0L
    ): Int {
        val timelineDuration = getProjectTotalDurationUs().coerceAtLeast(1_000_000L)
        val effectiveStart = startUs.coerceAtLeast(0L)
        val effectiveEnd = if (endUs > effectiveStart) minOf(endUs, timelineDuration) else timelineDuration
        val cues = CaptionParser.distributePhrasesToTimedCues(
            phrases = phrases,
            startUs = effectiveStart,
            endUs = effectiveEnd,
            minDurationUs = OverlayItem.MIN_DURATION_US
        )
        return generateTimedCaptions(cues)
    }

    fun generateTimedCaptions(
        cues: List<CaptionCue>,
        offsetUs: Long = 0L
    ): Int {
        if (cues.isEmpty()) return 0
        val availableSlots = getRemainingCaptionSlots()
        if (availableSlots <= 0) {
            showToast(getLayerCapLimitMessage(LayerType.TEXT))
            return 0
        }

        val timelineDuration = getProjectTotalDurationUs().coerceAtLeast(1_000_000L)
        val fit = CaptionParser.fitCuesToTimeline(
            cues = cues,
            timelineDurationUs = timelineDuration,
            offsetUs = offsetUs,
            minDurationUs = OverlayItem.MIN_DURATION_US,
            maxSlots = availableSlots
        )
        if (fit.cuesToAdd.isEmpty()) {
            if (fit.skippedOutOfRangeCount > 0) {
                showToast("No captions fit within the video duration")
            }
            return 0
        }

        // Single atomic undo checkpoint for the entire caption batch
        pushUndoState()

        var addedCount = 0
        var lastAddedId: String? = null
        var nextZ = getTopZIndex()
        for (cue in fit.cuesToAdd) {
            val assignedLane = findNextAvailableLane(cue.startUs, cue.endUs)
            val id = UUID.randomUUID().toString()
            val item = OverlayItem(
                id = id,
                type = LayerType.TEXT,
                laneIndex = assignedLane,
                zIndex = nextZ++,
                startUs = cue.startUs,
                endUs = cue.endUs,
                text = cue.text,
                textColorArgb = 0xFFFFFFFF.toInt(),
                bgStyle = 1,
                transform = ClipTransform(scale = 0.85f, panY = 0.65f)
            )
            _layerItems.add(item)
            lastAddedId = id
            addedCount++
        }

        if (fit.cappedBySlotLimit) {
            showToast(getLayerCapLimitMessage(LayerType.TEXT))
        }

        if (addedCount > 0) {
            syncLayerPlan()
            val focusId = lastAddedId
            if (focusId != null) {
                _uiState.update {
                    it.copy(
                        selectedOverlayId = focusId,
                        selectedClipIndex = null,
                        selectedJunctionIndex = null,
                        focusMode = TimelineFocusState.S4_TEXT_ITEM(focusId)
                    )
                }
            }
            updateProject(_uiState.value.project, recordUndo = false)
        }
        return addedCount
    }

    fun copyLayerItem(itemId: String, inPlace: Boolean = false): OverlayItem? {
        val existing = _layerItems.firstOrNull { it.id == itemId } ?: return null
        if (!canAddLayerItem(_layerItems, existing.type)) {
            showToast(getLayerCapLimitMessage(existing.type))
            return null
        }

        val durUs = existing.durationUs
        val newStartUs: Long
        val newEndUs: Long

        if (inPlace && existing.type != LayerType.FILTER && existing.type != LayerType.EFFECT) {
            // Preview Adjustment Box duplicate: keep identical timeline window so the copy
            // appears immediately at the current playhead on a new non-overlapping lane.
            newStartUs = existing.startUs
            newEndUs = existing.endUs
        } else if (existing.type == LayerType.FILTER || existing.type == LayerType.EFFECT) {
            val totalUs = getProjectTotalDurationUs().coerceAtLeast(OverlayItem.MIN_DURATION_US)
            val sameType = _layerItems.filter { it.type == existing.type }.sortedBy { it.startUs }

            var foundSlot: Pair<Long, Long>? = null

            // 1. Check gap immediately after existing.endUs
            val afterItems = sameType.filter { it.startUs >= existing.endUs }
            val firstNextStart = afterItems.firstOrNull()?.startUs ?: totalUs
            if (firstNextStart - existing.endUs >= OverlayItem.MIN_DURATION_US) {
                foundSlot = Pair(existing.endUs, minOf(existing.endUs + durUs, firstNextStart))
            } else {
                // 2. Search gaps between subsequent items
                for (i in afterItems.indices) {
                    val gapStart = afterItems[i].endUs
                    val gapEnd = afterItems.getOrNull(i + 1)?.startUs ?: totalUs
                    if (gapEnd - gapStart >= OverlayItem.MIN_DURATION_US) {
                        foundSlot = Pair(gapStart, minOf(gapStart + durUs, gapEnd))
                        break
                    }
                }
            }

            // 3. If no slot found after existing.endUs, search earlier gaps from 0L
            if (foundSlot == null) {
                if (sameType.isNotEmpty() && sameType.first().startUs >= OverlayItem.MIN_DURATION_US) {
                    foundSlot = Pair(0L, minOf(durUs, sameType.first().startUs))
                } else {
                    for (i in 0 until (sameType.indexOf(existing).takeIf { it >= 0 } ?: (sameType.size - 1))) {
                        val gapStart = sameType[i].endUs
                        val gapEnd = sameType[i + 1].startUs
                        if (gapEnd - gapStart >= OverlayItem.MIN_DURATION_US) {
                            foundSlot = Pair(gapStart, minOf(gapStart + durUs, gapEnd))
                            break
                        }
                    }
                }
            }

            if (foundSlot == null) {
                showToast("Not enough space between existing filters/effects")
                return null
            }

            newStartUs = foundSlot.first
            newEndUs = foundSlot.second
        } else {
            newStartUs = existing.endUs
            newEndUs = newStartUs + durUs
        }

        val (copyTransform, copyKeyframes) = if (inPlace && existing.type != LayerType.FILTER && existing.type != LayerType.EFFECT) {
            val (newPanX, newPanY) = com.flowcut.app.ui.PreviewOverlayBoxMath.computeDuplicateOffset(
                existing.transform.panX,
                existing.transform.panY
            )
            val dx = newPanX - existing.transform.panX
            val dy = newPanY - existing.transform.panY
            val shiftedKfs = if (existing.keyframes.isNotEmpty()) {
                existing.keyframes.map { kf ->
                    kf.copy(
                        panX = (kf.panX + dx).coerceIn(-1.5f, 1.5f),
                        panY = (kf.panY + dy).coerceIn(-1.5f, 1.5f)
                    )
                }
            } else {
                existing.keyframes
            }
            existing.transform.copy(panX = newPanX, panY = newPanY) to shiftedKfs
        } else {
            existing.transform to existing.keyframes
        }

        val copy = existing.copy(
            id = UUID.randomUUID().toString(),
            laneIndex = if (existing.type == LayerType.FILTER || existing.type == LayerType.EFFECT) 0 else -1,
            startUs = newStartUs,
            endUs = newEndUs,
            transform = copyTransform,
            keyframes = copyKeyframes,
            zIndex = 0
        )
        return if (addLayerItem(copy)) _layerItems.lastOrNull() else null
    }

    fun duplicateSelectedOverlay(): OverlayItem? = copySelectedOverlay()

    fun duplicateSelectedOverlayInPlace(): OverlayItem? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        return copyLayerItem(selectedId, inPlace = true)
    }

    private fun captureCurrentSnapshot(
        projectSnapshot: Project = _uiState.value.project,
        timeMapsSnapshot: Map<String, TimeMap> = clipTimeMaps,
        aspectRatioSnapshot: AspectRatioMode = _uiState.value.aspectRatioMode,
        junctionModesSnapshot: Map<Int, Int> = junctionTransitionModes
    ): EditorUndoSnapshot = EditorUndoSnapshot(
        project = projectSnapshot,
        timeMaps = timeMapsSnapshot,
        volumes = clipVolumes,
        transforms = clipTransforms,
        colorAdjusts = clipColorAdjusts,
        backgrounds = clipBackgrounds,
        chromaKeys = clipChromaKeys,
        animations = clipAnimations,
        layerItems = _layerItems,
        aspectRatioMode = aspectRatioSnapshot,
        junctionTransitionModes = junctionModesSnapshot
    )

    private fun pushUndoState(
        projectSnapshot: Project = _uiState.value.project,
        timeMapsSnapshot: Map<String, TimeMap> = clipTimeMaps,
        aspectRatioSnapshot: AspectRatioMode = _uiState.value.aspectRatioMode,
        junctionModesSnapshot: Map<Int, Int> = junctionTransitionModes
    ) {
        undoHistory.push(
            captureCurrentSnapshot(
                projectSnapshot = projectSnapshot,
                timeMapsSnapshot = timeMapsSnapshot,
                aspectRatioSnapshot = aspectRatioSnapshot,
                junctionModesSnapshot = junctionModesSnapshot
            )
        )
        _uiState.update {
            it.copy(
                canUndo = undoHistory.canUndo,
                canRedo = undoHistory.canRedo
            )
        }
    }

    fun selectOverlay(itemId: String?) {
        if (itemId == null) {
            _uiState.update {
                it.copy(
                    selectedOverlayId = null,
                    focusMode = TimelineFocusState.S0_NONE
                )
            }
            return
        }
        val item = _layerItems.firstOrNull { it.id == itemId }
        val newFocus = when (item?.type) {
            LayerType.TEXT -> TimelineFocusState.S4_TEXT_ITEM(itemId)
            LayerType.STICKER, LayerType.MOSAIC -> TimelineFocusState.S3_STICKER_ITEM(itemId)
            LayerType.VIDEO, LayerType.IMAGE -> TimelineFocusState.S2_PIP_ITEM(itemId)
            LayerType.AUDIO -> TimelineFocusState.S6_AUDIO_ITEM(itemId)
            LayerType.FILTER, LayerType.EFFECT -> TimelineFocusState.S7_FILTER_EFFECT_ITEM(itemId)
            else -> TimelineFocusState.S0_NONE
        }
        _uiState.update {
            it.copy(
                selectedOverlayId = itemId,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                focusMode = newFocus
            )
        }
    }

    fun setFocusMode(mode: TimelineFocusState) {
        val itemId = mode.currentSelectedItemId
        _uiState.update {
            it.copy(
                focusMode = mode,
                selectedOverlayId = itemId,
                selectedClipIndex = if (mode is TimelineFocusState.S0_NONE) it.selectedClipIndex else null,
                selectedJunctionIndex = if (mode is TimelineFocusState.S0_NONE) it.selectedJunctionIndex else null
            )
        }
    }

    fun getOverlayItem(itemId: String): OverlayItem? =
        _layerItems.firstOrNull { it.id == itemId }

    fun getOverlayOpacity(itemId: String): Float =
        getOverlayItem(itemId)?.transform?.opacity ?: 1.0f

    fun splitSelectedOverlayAtPlayhead(playheadUs: Long): String? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return null
        val item = _layerItems[idx]

        val minSplitUs = item.startUs + OverlayItem.MIN_DURATION_US
        val maxSplitUs = item.endUs - OverlayItem.MIN_DURATION_US
        if (playheadUs < minSplitUs || playheadUs > maxSplitUs) return null

        if (!canAddLayerItem(_layerItems, item.type)) {
            showToast(getLayerCapLimitMessage(item.type))
            return null
        }

        pushUndoState()

        val splitOffsetUs = playheadUs - item.startUs
        val leftDurationUs = playheadUs - item.startUs
        val rightDurationUs = item.endUs - playheadUs

        val (leftKeyframes, rightKeyframes) = KeyframeOps.splitKeyframes(item, splitOffsetUs, playheadUs, animEvaluator)

        val leftMaxFade = (leftDurationUs / 2L).coerceAtLeast(0L)
        val rightMaxFade = (rightDurationUs / 2L).coerceAtLeast(0L)

        val leftItem = item.copy(
            endUs = playheadUs,
            naturalDurationUs = item.naturalDurationUs,
            keyframes = leftKeyframes,
            fadeInUs = item.fadeInUs.coerceIn(0L, leftMaxFade),
            fadeOutUs = 0L,
            animOutType = 0
        )
        val rightId = UUID.randomUUID().toString()
        val topZ = getTopZIndex()
        val rightSourceInUs = if (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO) {
            item.sourceInUs + kotlin.math.round(leftDurationUs.toDouble() * item.speed.toDouble()).toLong()
        } else {
            item.sourceInUs
        }
        val rightItem = item.copy(
            id = rightId,
            startUs = playheadUs,
            endUs = item.endUs,
            sourceInUs = rightSourceInUs,
            naturalDurationUs = item.naturalDurationUs,
            zIndex = topZ,
            keyframes = rightKeyframes,
            fadeInUs = 0L,
            fadeOutUs = item.fadeOutUs.coerceIn(0L, rightMaxFade),
            animInType = 0
        )

        _layerItems[idx] = leftItem
        _layerItems.add(rightItem)
        syncLayerPlan(audioChanged = (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO))

        val newFocus = when (item.type) {
            LayerType.VIDEO, LayerType.IMAGE -> TimelineFocusState.S2_PIP_ITEM(rightId)
            LayerType.TEXT -> TimelineFocusState.S4_TEXT_ITEM(rightId)
            LayerType.STICKER, LayerType.MOSAIC -> TimelineFocusState.S3_STICKER_ITEM(rightId)
            LayerType.AUDIO -> TimelineFocusState.S6_AUDIO_ITEM(rightId)
            LayerType.FILTER, LayerType.EFFECT -> TimelineFocusState.S7_FILTER_EFFECT_ITEM(rightId)
            else -> _uiState.value.focusMode
        }

        _uiState.update {
            it.copy(
                selectedOverlayId = rightId,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                focusMode = newFocus
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
        return rightId
    }

    fun copySelectedOverlay(): OverlayItem? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        return copyLayerItem(selectedId)
    }

    fun deleteSelectedOverlay(): Boolean {
        val selectedId = _uiState.value.selectedOverlayId ?: return false
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return false
        val item = _layerItems[idx]

        pushUndoState()
        _layerItems.removeAt(idx)
        releaseLayerItemResources(item)
        syncLayerPlan(audioChanged = (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO))

        val nextFocus = when (item.type) {
            LayerType.AUDIO -> TimelineFocusState.S5_AUDIO_GROUP
            LayerType.VIDEO, LayerType.IMAGE -> TimelineFocusState.S1_PIP_GROUP
            else -> TimelineFocusState.S0_NONE
        }

        _uiState.update {
            it.copy(
                selectedOverlayId = null,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                focusMode = nextFocus
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun rotateSelectedOverlay(playheadUs: Long? = null): ClipTransform? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return null
        val item = _layerItems[idx]

        val (updatedItem, newTransform) = KeyframeOps.computeNextRotation(item, playheadUs, animEvaluator)

        pushUndoState()
        val topZ = getTopZIndex()
        _layerItems[idx] = updatedItem.copy(zIndex = topZ)
        syncLayerPlan()
        _uiState.update {
            it.copy(
                selectedOverlayId = item.id,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
        return newTransform
    }

    fun flipSelectedOverlay(): ClipTransform? {
        val selectedId = _uiState.value.selectedOverlayId ?: return null
        val idx = _layerItems.indexOfFirst { it.id == selectedId }
        if (idx < 0) return null
        val item = _layerItems[idx]

        val current = item.transform
        val newTransform = current.copy(isFlippedH = !current.isFlippedH)

        pushUndoState()
        val topZ = getTopZIndex()
        _layerItems[idx] = item.copy(transform = newTransform, zIndex = topZ)
        syncLayerPlan()
        _uiState.update {
            it.copy(
                selectedOverlayId = item.id,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
        return newTransform
    }

    /**
     * Lightweight, zero-recomposition live overlay trim update during active handle dragging.
     * Avoids mutating Compose SnapshotStateList `_layerItems` and skips audio mixer rebuilds
     * until commit, updating PreviewRenderer only when the trimmed edge can affect the frame
     * at [currentPlayheadUs]. Returns true iff PreviewRenderer needs to render a new frame.
     */
    fun liveOverlayTrim(
        itemId: String,
        newStartUs: Long,
        newEndUs: Long,
        currentPlayheadUs: Long = Long.MIN_VALUE
    ): Boolean {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return false
        val item = _layerItems[idx]
        captureOverlayUndoIfNeeded()
        if (trimAnchorItemId != itemId) {
            trimAnchorItemId = itemId
            trimAnchorStartUs = item.startUs
            trimAnchorEndUs = item.endUs
            trimAnchorSourceInUs = item.sourceInUs
            trimAnchorKeyframes = item.keyframes
            lastLiveTrimStartUs = item.startUs
            lastLiveTrimEndUs = item.endUs
        }

        val prevStartUs = lastLiveTrimStartUs
        val prevEndUs = lastLiveTrimEndUs
        if (newStartUs == prevStartUs && newEndUs == prevEndUs) return false
        val newDurUs = newEndUs - newStartUs
        if (newDurUs <= 0L) return false

        lastLiveTrimStartUs = newStartUs
        lastLiveTrimEndUs = newEndUs

        // Audio layers have no visual representation in PreviewRenderer; commit handles audio sync once.
        if (item.type == LayerType.AUDIO) {
            return false
        }

        // Only recompile PreviewRenderer's layer plan when the trimmed item affects the stationary playhead frame.
        // Uses strict half-open [startUs, endUs) matching CompiledLayerPlan.resolveAt so Pin Text never lingers outside its range.
        val needsPreviewUpdate = if (currentPlayheadUs == Long.MIN_VALUE) {
            true
        } else {
            val wasVisible = isOverlayActiveAtTime(prevStartUs, prevEndUs, currentPlayheadUs)
            val isVisible = isOverlayActiveAtTime(newStartUs, newEndUs, currentPlayheadUs)
            val hasDynamicTimelineEffect = item.type == LayerType.VIDEO ||
                trimAnchorKeyframes.isNotEmpty() ||
                item.animInType > 0 ||
                item.animOutType > 0 ||
                item.animLoopType > 0
            (wasVisible != isVisible) || (isVisible && hasDynamicTimelineEffect)
        }
        if (!needsPreviewUpdate) return false

        val deltaFromAnchor = newStartUs - trimAnchorStartUs
        val newSourceInUs = if (item.type == LayerType.VIDEO) {
            (trimAnchorSourceInUs + kotlin.math.round(deltaFromAnchor.toDouble() * item.speed.toDouble()).toLong()).coerceAtLeast(0L)
        } else {
            item.sourceInUs
        }
        val newKeyframes = shiftKeyframesForTrim(trimAnchorKeyframes, deltaFromAnchor, newDurUs)
        val maxFade = (newDurUs / 2L).coerceAtLeast(0L)
        val previewItem = item.copy(
            startUs = newStartUs,
            endUs = newEndUs,
            sourceInUs = newSourceInUs,
            keyframes = newKeyframes,
            fadeInUs = item.fadeInUs.coerceIn(0L, maxFade),
            fadeOutUs = item.fadeOutUs.coerceIn(0L, maxFade)
        )
        val previewItems = ArrayList<OverlayItem>(_layerItems.size)
        for (i in _layerItems.indices) {
            previewItems.add(if (i == idx) previewItem else _layerItems[i])
        }
        PreviewRenderer.setLayerPlan(CompiledLayerPlan.compile(previewItems))
        return true
    }

    fun cancelLiveOverlayTrim() {
        val hadActiveTrim = trimAnchorItemId != null
        trimAnchorItemId = null
        trimAnchorKeyframes = emptyList()
        lastLiveTrimStartUs = Long.MIN_VALUE
        lastLiveTrimEndUs = Long.MIN_VALUE
        pendingOverlayUndoSnapshot = null
        if (hadActiveTrim) {
            PreviewRenderer.setLayerPlan(CompiledLayerPlan.compile(_layerItems.toList()))
        }
    }

    fun commitOverlayTrim(itemId: String, newStartUs: Long, newEndUs: Long) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) {
            trimAnchorItemId = null
            trimAnchorKeyframes = emptyList()
            lastLiveTrimStartUs = Long.MIN_VALUE
            lastLiveTrimEndUs = Long.MIN_VALUE
            pendingOverlayUndoSnapshot = null
            return
        }
        val item = _layerItems[idx]
        val totalDurationUs = getProjectTotalDurationUs()
        val bounds = com.flowcut.app.ui.timeline.TimelineTrimMath.resolveOverlayTrimBounds(
            items = _layerItems,
            itemId = itemId,
            totalProjectDurationUs = totalDurationUs
        )
        val clampedStartUs: Long
        val clampedEndUs: Long
        if (bounds != null) {
            clampedStartUs = newStartUs.coerceIn(bounds.minAllowedStartUs, bounds.maxAllowedStartUs)
            clampedEndUs = newEndUs.coerceIn(
                (clampedStartUs + bounds.minDurationUs).coerceAtMost(bounds.maxAllowedEndUs),
                bounds.maxAllowedEndUs
            )
        } else {
            val pair = clampItemTrimBoundsOnRow(
                items = _layerItems,
                itemId = itemId,
                candidateStartUs = newStartUs,
                candidateEndUs = newEndUs,
                totalProjectDurationUs = totalDurationUs
            )
            clampedStartUs = pair.first
            clampedEndUs = pair.second
        }
        val newDurUs = clampedEndUs - clampedStartUs
        val minAllowedDurUs = bounds?.minDurationUs ?: OverlayItem.MIN_DURATION_US
        if (newDurUs < minAllowedDurUs) {
            cancelLiveOverlayTrim()
            return
        }

        val hasAnchor = trimAnchorItemId == itemId
        val baseStartUs = if (hasAnchor) trimAnchorStartUs else item.startUs
        val baseSourceInUs = if (hasAnchor) trimAnchorSourceInUs else item.sourceInUs
        val baseKeyframes = if (hasAnchor) trimAnchorKeyframes else item.keyframes
        trimAnchorItemId = null
        trimAnchorKeyframes = emptyList()
        lastLiveTrimStartUs = Long.MIN_VALUE
        lastLiveTrimEndUs = Long.MIN_VALUE

        // If user dragged back to exact original bounds, skip creating a no-op undo entry
        if (clampedStartUs == item.startUs && clampedEndUs == item.endUs) {
            pendingOverlayUndoSnapshot = null
            syncLayerPlan(audioChanged = false, scheduleSave = false)
            return
        }

        pushOverlayUndoFromPendingOrNow()
        val topZ = getTopZIndex()
        val deltaFromBase = clampedStartUs - baseStartUs
        val newSourceInUs = if (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO) {
            (baseSourceInUs + kotlin.math.round(deltaFromBase.toDouble() * item.speed.toDouble()).toLong()).coerceAtLeast(0L)
        } else item.sourceInUs
        val newKeyframes = shiftKeyframesForTrim(baseKeyframes, deltaFromBase, newDurUs)
        val maxFade = (newDurUs / 2L).coerceAtLeast(0L)
        _layerItems[idx] = item.copy(
            startUs = clampedStartUs,
            endUs = clampedEndUs,
            sourceInUs = newSourceInUs,
            keyframes = newKeyframes,
            fadeInUs = item.fadeInUs.coerceIn(0L, maxFade),
            fadeOutUs = item.fadeOutUs.coerceIn(0L, maxFade),
            zIndex = topZ
        )
        syncLayerPlan(audioChanged = (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO), scheduleSave = true)
        _uiState.update {
            it.copy(
                selectedOverlayId = itemId,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
    }

    fun alignOverlayEdge(
        itemId: String,
        isRightHandle: Boolean,
        alignment: OverlayEndAlignment
    ): Boolean {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return false
        val item = _layerItems[idx]
        val tl = ProgramTimeline(_uiState.value.project)
        if (tl.n == 0) return false

        val totalDurationUs = msToUs(tl.totalMs)
        val (targetStartUs, targetEndUs) = resolveOverlayHandleSnapBounds(
            itemStartUs = item.startUs,
            itemEndUs = item.endUs,
            isRightHandle = isRightHandle,
            action = alignment,
            tl = tl,
            minSpanUs = OverlayItem.MIN_DURATION_US
        )

        val (clampedStartUs, clampedEndUs) = clampItemTrimBoundsOnRow(
            items = _layerItems,
            itemId = itemId,
            candidateStartUs = targetStartUs,
            candidateEndUs = targetEndUs,
            totalProjectDurationUs = totalDurationUs
        )

        if (clampedStartUs == item.startUs && clampedEndUs == item.endUs) return false

        pushUndoState()
        val topZ = getTopZIndex()
        val deltaStartUs = clampedStartUs - item.startUs
        val newDurUs = clampedEndUs - clampedStartUs
        val newSourceInUs = if (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO) {
            (item.sourceInUs + kotlin.math.round(deltaStartUs.toDouble() * item.speed.toDouble()).toLong()).coerceAtLeast(0L)
        } else item.sourceInUs
        val newKeyframes = shiftKeyframesForTrim(item.keyframes, deltaStartUs, newDurUs)
        val maxFade = (newDurUs / 2L).coerceAtLeast(0L)

        _layerItems[idx] = item.copy(
            startUs = clampedStartUs,
            endUs = clampedEndUs,
            sourceInUs = newSourceInUs,
            keyframes = newKeyframes,
            fadeInUs = item.fadeInUs.coerceIn(0L, maxFade),
            fadeOutUs = item.fadeOutUs.coerceIn(0L, maxFade),
            zIndex = topZ
        )
        syncLayerPlan(audioChanged = (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO))
        _uiState.update {
            it.copy(
                selectedOverlayId = itemId,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun alignOverlayEdge(itemId: String, playheadUs: Long, alignment: OverlayEndAlignment): Boolean {
        val isRightHandle = when (alignment) {
            OverlayEndAlignment.LEFT_CLIP_END,
            OverlayEndAlignment.LEFT_VIDEO_END -> false
            OverlayEndAlignment.RIGHT_CLIP_END,
            OverlayEndAlignment.RIGHT_VIDEO_END -> true
            OverlayEndAlignment.CLIP_START,
            OverlayEndAlignment.VIDEO_START -> false
            OverlayEndAlignment.CLIP_END,
            OverlayEndAlignment.VIDEO_END -> true
        }
        return alignOverlayEdge(itemId, isRightHandle, alignment)
    }

    fun extendOverlayEndTime(itemId: String, playheadUs: Long, alignment: OverlayEndAlignment): Boolean {
        return alignOverlayEdge(itemId, playheadUs, alignment)
    }

    fun liveOverlayMove(itemId: String, newLaneIndex: Int, newStartUs: Long, newEndUs: Long) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        val item = _layerItems[idx]
        captureOverlayUndoIfNeeded()

        if (item.type == LayerType.AUDIO) {
            return
        }

        val totalTimelineUs = getProjectTotalDurationUs().coerceAtLeast(OverlayItem.MIN_DURATION_US)
        val dur = item.durationUs
        val clampedStartUs: Long
        val clampedEndUs: Long
        val resolvedLane: Int
        if (item.type == LayerType.FILTER || item.type == LayerType.EFFECT) {
            clampedStartUs = resolveValidFilterEffectMoveStart(
                itemId = itemId,
                type = item.type,
                durUs = dur,
                desiredStartUs = newStartUs,
                totalTimelineUs = totalTimelineUs
            )
            clampedEndUs = clampedStartUs + dur
            resolvedLane = 0
        } else {
            val maxStart = (totalTimelineUs - dur).coerceAtLeast(0L)
            clampedStartUs = newStartUs.coerceIn(0L, maxStart)
            clampedEndUs = clampedStartUs + dur
            resolvedLane = newLaneIndex
        }

        val previewItem = item.copy(
            laneIndex = resolvedLane,
            startUs = clampedStartUs,
            endUs = clampedEndUs
        )
        val previewItems = ArrayList<OverlayItem>(_layerItems.size)
        for (i in _layerItems.indices) {
            previewItems.add(if (i == idx) previewItem else _layerItems[i])
        }
        PreviewRenderer.setLayerPlan(CompiledLayerPlan.compile(previewItems))
    }

    fun commitOverlayMove(itemId: String, newLaneIndex: Int, newStartUs: Long, newEndUs: Long) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) {
            pendingOverlayUndoSnapshot = null
            return
        }
        val item = _layerItems[idx]

        val totalTimelineUs = getProjectTotalDurationUs().coerceAtLeast(OverlayItem.MIN_DURATION_US)
        val dur = item.durationUs
        val clampedStartUs: Long
        val clampedEndUs: Long
        val resolvedLane: Int
        if (item.type == LayerType.FILTER || item.type == LayerType.EFFECT) {
            clampedStartUs = resolveValidFilterEffectMoveStart(
                itemId = itemId,
                type = item.type,
                durUs = dur,
                desiredStartUs = newStartUs,
                totalTimelineUs = totalTimelineUs
            )
            clampedEndUs = clampedStartUs + dur
            resolvedLane = 0
        } else {
            val maxStart = (totalTimelineUs - dur).coerceAtLeast(0L)
            clampedStartUs = newStartUs.coerceIn(0L, maxStart)
            clampedEndUs = clampedStartUs + dur
            resolvedLane = newLaneIndex
        }

        pushOverlayUndoFromPendingOrNow()
        val topZ = getTopZIndex()
        _layerItems[idx] = item.copy(
            laneIndex = resolvedLane,
            startUs = clampedStartUs,
            endUs = clampedEndUs,
            zIndex = topZ
        )
        syncLayerPlan(audioChanged = (item.type == LayerType.AUDIO || item.type == LayerType.VIDEO), scheduleSave = true)
        _uiState.update {
            it.copy(
                selectedOverlayId = itemId,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
    }

    fun updateAudioVolume(itemId: String, volume: Float): Boolean {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return false
        val item = _layerItems[idx]
        val clamped = volume.coerceIn(0.0f, 2.0f)
        pushUndoState()
        _layerItems[idx] = item.copy(volume = clamped)
        syncLayerPlan(audioChanged = true)
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun updateAudioFade(itemId: String, fadeInUs: Long, fadeOutUs: Long): Boolean {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return false
        val item = _layerItems[idx]
        val duration = item.endUs - item.startUs
        val maxFade = (duration / 2L).coerceAtLeast(0L)
        val clampedIn = fadeInUs.coerceIn(0L, maxFade)
        val clampedOut = fadeOutUs.coerceIn(0L, maxFade)
        pushUndoState()
        _layerItems[idx] = item.copy(fadeInUs = clampedIn, fadeOutUs = clampedOut)
        syncLayerPlan(audioChanged = true)
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun updateAudioSpeed(itemId: String, speed: Float): Boolean {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return false
        val item = _layerItems[idx]
        val clampedSpeed = speed.coerceIn(0.2f, 4.0f)
        pushUndoState()

        val newEndUs = if (item.type == LayerType.VIDEO || item.type == LayerType.AUDIO) {
            val totalProjectDurationUs = getProjectTotalDurationUs()
                .coerceAtLeast(OverlayItem.MIN_DURATION_US)
            val currentItemDurationUs = (item.endUs - item.startUs).coerceAtLeast(OverlayItem.MIN_DURATION_US)
            val currentSpeed = if (item.speed > 0f) item.speed.toDouble() else 1.0
            val sourceDurationUs = (currentItemDurationUs.toDouble() * currentSpeed).toLong()
            val newDurationUs = (sourceDurationUs.toDouble() / clampedSpeed.toDouble()).toLong()
                .coerceAtLeast(OverlayItem.MIN_DURATION_US)

            // Clamp strictly against neighbor items in the SAME track group and laneIndex (Fix M1)
            val itemGroup = item.trackGroup()
            val nextNeighbor = _layerItems.filter {
                it.trackGroup() == itemGroup && it.laneIndex == item.laneIndex && it.id != item.id && it.startUs >= item.endUs
            }.minByOrNull { it.startUs }
            val maxAllowedEndUs = minOf(nextNeighbor?.startUs ?: totalProjectDurationUs, totalProjectDurationUs)
            minOf(item.startUs + newDurationUs, maxAllowedEndUs)
                .coerceAtLeast(item.startUs + OverlayItem.MIN_DURATION_US)
        } else {
            item.endUs
        }

        val updatedDur = (newEndUs - item.startUs).coerceAtLeast(OverlayItem.MIN_DURATION_US)
        val maxFade = (updatedDur / 2L).coerceAtLeast(0L)
        _layerItems[idx] = item.copy(
            speed = clampedSpeed,
            endUs = newEndUs,
            fadeInUs = item.fadeInUs.coerceIn(0L, maxFade),
            fadeOutUs = item.fadeOutUs.coerceIn(0L, maxFade)
        )
        syncLayerPlan(audioChanged = true)
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun setOverlayOpacityLive(itemId: String, opacity: Float, playheadUs: Long? = null) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val item = _layerItems[idx]
        _layerItems[idx] = itemWithUpdatedOpacity(item, opacity, playheadUs)
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun commitOverlayOpacity(itemId: String, opacity: Float, playheadUs: Long? = null) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) {
            pendingOverlayUndoSnapshot = null
            return
        }
        val item = _layerItems[idx]

        pushOverlayUndoFromPendingOrNow()
        _layerItems[idx] = itemWithUpdatedOpacity(item, opacity, playheadUs)
        syncLayerPlan(audioChanged = false, scheduleSave = true)
        updateProject(_uiState.value.project, recordUndo = false)
    }

    private fun itemWithUpdatedOpacity(
        item: OverlayItem,
        opacity: Float,
        playheadUs: Long?
    ): OverlayItem = KeyframeOps.withUpdatedOpacity(item, opacity, playheadUs, animEvaluator)

    /**
     * Returns the effective keyframe-interpolated (or base) transform for [itemId] at [playheadUs]
     * without transient IN/OUT/LOOP offsets, for UI controls such as opacity/adjust sliders.
     */
    fun getOverlayTransformAt(itemId: String, playheadUs: Long): ClipTransform? {
        val item = _layerItems.firstOrNull { it.id == itemId } ?: return null
        return KeyframeOps.evaluateWithoutTransientAnimations(
            animEvaluator,
            item,
            playheadUs.coerceIn(item.startUs, item.endUs)
        )
    }

    fun resolveTargetVisualOverlay(playheadUs: Long): Pair<Int, OverlayItem>? {
        val explicitId = _uiState.value.selectedOverlayId
            ?: when (val fm = _uiState.value.focusMode) {
                is TimelineFocusState.S2_PIP_ITEM -> fm.itemId
                is TimelineFocusState.S3_STICKER_ITEM -> fm.itemId
                is TimelineFocusState.S4_TEXT_ITEM -> fm.itemId
                else -> null
            }
        val idx = KeyframeOps.resolveTargetOverlayIndex(_layerItems, explicitId, playheadUs)
        return if (idx >= 0) Pair(idx, _layerItems[idx]) else null
    }

    fun addOrUpdateKeyframeAtPlayhead(playheadUs: Long): Boolean {
        val resolved = resolveTargetVisualOverlay(playheadUs) ?: return false
        val idx = resolved.first
        val item = resolved.second

        pushUndoState()
        val updatedItem = KeyframeOps.addOrUpdateAtPlayhead(item, playheadUs, animEvaluator)
        _layerItems[idx] = updatedItem
        syncLayerPlan(audioChanged = false)
        _uiState.update {
            it.copy(
                selectedOverlayId = item.id,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                focusMode = KeyframeOps.focusModeForVisualOverlay(item, it.focusMode)
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun removeKeyframeAtPlayhead(playheadUs: Long): Boolean {
        val resolved = resolveTargetVisualOverlay(playheadUs) ?: return false
        val idx = resolved.first
        val item = resolved.second
        val updatedItem = KeyframeOps.removeAtPlayhead(item, playheadUs) ?: return false

        pushUndoState()
        _layerItems[idx] = updatedItem
        syncLayerPlan(audioChanged = false)
        _uiState.update {
            it.copy(
                selectedOverlayId = item.id,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                focusMode = KeyframeOps.focusModeForVisualOverlay(item, it.focusMode)
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
        return true
    }

    fun liveMoveKeyframe(itemId: String, keyframeIndex: Int, newOffsetUs: Long) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        val item = _layerItems[idx]
        if (item.keyframes.isEmpty()) return
        captureOverlayUndoIfNeeded()
        if (keyframeMoveAnchorItemId != itemId || keyframeMoveAnchorIndex < 0) {
            if (keyframeIndex !in item.keyframes.indices) return
            keyframeMoveAnchorItemId = itemId
            keyframeMoveAnchorList = item.keyframes
            keyframeMoveAnchorIndex = keyframeIndex
        }
        val movedKfs = KeyframeOps.buildMovedList(
            anchorList = keyframeMoveAnchorList,
            anchorIndex = keyframeMoveAnchorIndex,
            newOffsetUs = newOffsetUs,
            durationUs = item.durationUs
        )
        val previewItem = item.copy(keyframes = movedKfs)
        val previewItems = ArrayList<OverlayItem>(_layerItems.size)
        for (i in _layerItems.indices) {
            previewItems.add(if (i == idx) previewItem else _layerItems[i])
        }
        PreviewRenderer.setLayerPlan(CompiledLayerPlan.compile(previewItems))
    }

    fun commitMoveKeyframe(itemId: String, keyframeIndex: Int, newOffsetUs: Long) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) {
            keyframeMoveAnchorItemId = null
            keyframeMoveAnchorList = emptyList()
            keyframeMoveAnchorIndex = -1
            pendingOverlayUndoSnapshot = null
            return
        }
        val item = _layerItems[idx]
        val hasAnchor = (keyframeMoveAnchorItemId == itemId && keyframeMoveAnchorIndex >= 0)
        val anchorList = if (hasAnchor) keyframeMoveAnchorList else item.keyframes
        val anchorIndex = if (hasAnchor) keyframeMoveAnchorIndex else keyframeIndex
        keyframeMoveAnchorItemId = null
        keyframeMoveAnchorList = emptyList()
        keyframeMoveAnchorIndex = -1

        if (anchorIndex !in anchorList.indices) {
            pendingOverlayUndoSnapshot = null
            return
        }

        pushOverlayUndoFromPendingOrNow()
        val topZ = getTopZIndex()
        val movedKfs = KeyframeOps.buildMovedList(
            anchorList = anchorList,
            anchorIndex = anchorIndex,
            newOffsetUs = newOffsetUs,
            durationUs = item.durationUs
        )
        _layerItems[idx] = item.copy(keyframes = movedKfs, zIndex = topZ)
        syncLayerPlan(audioChanged = false, scheduleSave = true)
        _uiState.update {
            it.copy(
                selectedOverlayId = itemId,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                focusMode = KeyframeOps.focusModeForVisualOverlay(item, it.focusMode)
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
    }

    fun setOverlayTransformLive(itemId: String, transform: ClipTransform, playheadUs: Long? = null) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        captureOverlayUndoIfNeeded()
        val item = _layerItems[idx]
        _layerItems[idx] = KeyframeOps.applyTransformForEdit(item, transform, playheadUs)
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    fun commitOverlayTransform(itemId: String, transform: ClipTransform, playheadUs: Long? = null) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) {
            pendingOverlayUndoSnapshot = null
            return
        }
        val item = _layerItems[idx]

        pushOverlayUndoFromPendingOrNow()
        val topZ = getTopZIndex()
        _layerItems[idx] = KeyframeOps.applyTransformForEdit(item, transform, playheadUs).copy(zIndex = topZ)
        syncLayerPlan(audioChanged = false, scheduleSave = true)
        _uiState.update {
            it.copy(
                selectedOverlayId = itemId,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
    }

    /**
     * Atomically updates a text overlay's explicit word-wrapping width (stored in [OverlayItem.intrinsicWidth]
     * in unscaled effScale=1 bake pixels; 0 = natural unwrapped width) together with its constant-font-size
     * compensated scale across both base transform and any keyframes so Preview renders smoothly without flicker.
     */
    fun setTextWrapWidthLive(
        itemId: String,
        wrapWidthPx: Int,
        baseTransform: ClipTransform,
        baseKeyframes: List<OverlayKeyframe>,
        scaleMultiplier: Float
    ) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) return
        val item = _layerItems[idx]
        if (item.type != LayerType.TEXT) return
        captureOverlayUndoIfNeeded()

        val safeWrapW = wrapWidthPx.coerceAtLeast(0)
        val safeMult = scaleMultiplier.coerceIn(0.05f, 20f)
        val newTransform = baseTransform.copy(
            scale = (baseTransform.scale * safeMult).coerceIn(0.05f, 8.0f)
        )
        val newKeyframes = if (baseKeyframes.isNotEmpty()) {
            baseKeyframes.map { kf ->
                kf.copy(scale = (kf.scale * safeMult).coerceIn(0.05f, 8.0f))
            }
        } else {
            item.keyframes
        }
        _layerItems[idx] = item.copy(
            intrinsicWidth = safeWrapW,
            transform = newTransform,
            keyframes = newKeyframes
        )
        syncLayerPlan(audioChanged = false, scheduleSave = false)
    }

    /**
     * Commits a text overlay's word-wrapping width and constant-font-size scale into a single Undo step
     * and schedules draft persistence.
     */
    fun commitTextWrapWidth(
        itemId: String,
        wrapWidthPx: Int,
        baseTransform: ClipTransform,
        baseKeyframes: List<OverlayKeyframe>,
        scaleMultiplier: Float
    ) {
        val idx = _layerItems.indexOfFirst { it.id == itemId }
        if (idx < 0) {
            pendingOverlayUndoSnapshot = null
            return
        }
        val item = _layerItems[idx]
        if (item.type != LayerType.TEXT) {
            pendingOverlayUndoSnapshot = null
            return
        }

        pushOverlayUndoFromPendingOrNow()
        val topZ = getTopZIndex()
        val safeWrapW = wrapWidthPx.coerceAtLeast(0)
        val safeMult = scaleMultiplier.coerceIn(0.05f, 20f)
        val newTransform = baseTransform.copy(
            scale = (baseTransform.scale * safeMult).coerceIn(0.05f, 8.0f)
        )
        val newKeyframes = if (baseKeyframes.isNotEmpty()) {
            baseKeyframes.map { kf ->
                kf.copy(scale = (kf.scale * safeMult).coerceIn(0.05f, 8.0f))
            }
        } else {
            item.keyframes
        }
        _layerItems[idx] = item.copy(
            intrinsicWidth = safeWrapW,
            transform = newTransform,
            keyframes = newKeyframes,
            zIndex = topZ
        )
        syncLayerPlan(audioChanged = false, scheduleSave = true)
        _uiState.update {
            it.copy(
                selectedOverlayId = itemId,
                selectedClipIndex = null,
                selectedJunctionIndex = null
            )
        }
        updateProject(_uiState.value.project, recordUndo = false)
    }

    fun captureAllClipTransforms(): Map<String, ClipTransform> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to (clipTransforms[c.id] ?: ClipTransform.DEFAULT).copy()
        }
    }

    fun applyTransformToAll(sourceClipId: String) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return
        val sourceTransform = clipTransforms[sourceClipId] ?: ClipTransform.DEFAULT

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            val current = clipTransforms[c.id] ?: ClipTransform.DEFAULT
            val newTransform = current.copy(
                scale = sourceTransform.scale,
                panX = sourceTransform.panX,
                panY = sourceTransform.panY,
                rotationDeg = sourceTransform.rotationDeg,
                isFlippedH = sourceTransform.isFlippedH,
                cropAspectMode = sourceTransform.cropAspectMode,
                customCropEnabled = sourceTransform.customCropEnabled,
                cropLeft = sourceTransform.cropLeft,
                cropTop = sourceTransform.cropTop,
                cropRight = sourceTransform.cropRight,
                cropBottom = sourceTransform.cropBottom
            )
            clipTransforms[c.id] = newTransform
            PreviewRenderer.setClipTransform(c.id, newTransform)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun restoreOtherClipTransforms(
        sourceClipId: String,
        previousTransforms: Map<String, ClipTransform>
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            if (c.id == sourceClipId) continue
            val restored = (previousTransforms[c.id] ?: ClipTransform.DEFAULT).copy()
            clipTransforms[c.id] = restored
            PreviewRenderer.setClipTransform(c.id, restored)
        }

        updateProject(currentProject, recordUndo = false)
    }

    // --- Universal Apply to All Capture / Apply / Restore Helpers ---

    fun applyCropToAll(sourceClipId: String) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return
        val sourceTransform = clipTransforms[sourceClipId] ?: ClipTransform.DEFAULT

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            val current = clipTransforms[c.id] ?: ClipTransform.DEFAULT
            val updated = current.copy(
                rotationDeg = sourceTransform.rotationDeg,
                cropAspectMode = sourceTransform.cropAspectMode,
                customCropEnabled = sourceTransform.customCropEnabled,
                cropLeft = sourceTransform.cropLeft,
                cropTop = sourceTransform.cropTop,
                cropRight = sourceTransform.cropRight,
                cropBottom = sourceTransform.cropBottom
            )
            clipTransforms[c.id] = updated
            PreviewRenderer.setClipTransform(c.id, updated)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun captureAllClipOpacities(): Map<String, Float> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to (clipTransforms[c.id]?.opacity ?: ClipTransform.DEFAULT.opacity)
        }
    }

    fun restoreOtherClipOpacities(sourceClipId: String, previousOpacities: Map<String, Float>) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            if (c.id == sourceClipId) continue
            val current = clipTransforms[c.id] ?: ClipTransform.DEFAULT
            val restoredOpacity = (previousOpacities[c.id] ?: ClipTransform.DEFAULT.opacity).coerceIn(0f, 1f)
            val restored = current.copy(opacity = restoredOpacity)
            clipTransforms[c.id] = restored
            PreviewRenderer.setClipTransform(c.id, restored)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun captureAllClipVolumes(): Map<String, Float> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to (clipVolumes[c.id] ?: 1.0f)
        }
    }

    fun restoreOtherClipVolumes(sourceClipId: String, previousVolumes: Map<String, Float>) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            if (c.id == sourceClipId) continue
            val restoredVol = (previousVolumes[c.id] ?: 1.0f).coerceIn(0.0f, 2.0f)
            clipVolumes[c.id] = restoredVol
            ClipAudioContributor.setClipVolume(c.id, restoredVol)
            if (restoredVol > 0.0001f) {
                savedPreMuteVolumes[c.id] = restoredVol
            }
        }

        val isAllMuted = isAllClipsMuted()
        ClipAudioContributor.isMainTrackMuted = isAllMuted
        _uiState.update { it.copy(isMainTrackMuted = isAllMuted) }

        updateProject(currentProject, recordUndo = false)
    }

    fun captureSpeedState(): Pair<Project, Map<String, TimeMap>> {
        return _uiState.value.project to HashMap(clipTimeMaps)
    }

    fun restoreOtherClipSpeeds(
        sourceClipId: String,
        previousProject: Project,
        previousTimeMaps: Map<String, TimeMap>
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        val prevById = previousProject.clips.associateBy { it.id }
        pushUndoState(projectSnapshot = currentProject, timeMapsSnapshot = HashMap(clipTimeMaps))

        val restoredClips = currentProject.clips.map { c ->
            if (c.id == sourceClipId) {
                c
            } else {
                val prevClip = prevById[c.id]
                if (prevClip != null) c.copy(durationMs = prevClip.durationMs) else c
            }
        }
        for (c in restoredClips) {
            if (c.id == sourceClipId) continue
            val prevMap = previousTimeMaps[c.id]
            if (prevMap != null) {
                clipTimeMaps[c.id] = prevMap
            } else {
                clipTimeMaps.remove(c.id)
            }
        }
        val restoredProject = currentProject.copy(clips = restoredClips)
        reconcileLayerItemsToProject(restoredProject)
        updateProject(restoredProject, recordUndo = false)
    }

    fun captureAllClipColorAdjusts(): Map<String, ClipColorAdjust> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to (clipColorAdjusts[c.id] ?: ClipColorAdjust.DEFAULT).copy()
        }
    }

    fun restoreOtherClipColorAdjusts(
        sourceClipId: String,
        previousAdjusts: Map<String, ClipColorAdjust>
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            if (c.id == sourceClipId) continue
            val restored = (previousAdjusts[c.id] ?: ClipColorAdjust.DEFAULT).copy()
            clipColorAdjusts[c.id] = restored
            PreviewRenderer.setClipColorAdjust(c.id, restored)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun captureAllClipBackgrounds(): Map<String, ClipBackground> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to (clipBackgrounds[c.id] ?: ClipBackground.DEFAULT).copy()
        }
    }

    fun restoreOtherClipBackgrounds(
        sourceClipId: String,
        previousBackgrounds: Map<String, ClipBackground>
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            if (c.id == sourceClipId) continue
            val restored = (previousBackgrounds[c.id] ?: ClipBackground.DEFAULT).copy()
            clipBackgrounds[c.id] = restored
            PreviewRenderer.setClipBackground(c.id, restored)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun captureAllClipAnimations(): Map<String, ClipAnimation> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to (clipAnimations[c.id] ?: ClipAnimation.DEFAULT).copy()
        }
    }

    fun applyAnimationToAll(animation: ClipAnimation) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        val preEdit = pendingAnimationUndoSnapshot
        pendingAnimationUndoSnapshot = null
        if (preEdit != null) {
            pushCapturedUndoSnapshot(preEdit)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        for (c in currentProject.clips) {
            if (animation.isActive) {
                clipAnimations[c.id] = animation
            } else {
                clipAnimations.remove(c.id)
            }
            RenderStateStore.setClipAnimation(c.id, animation)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun restoreOtherClipAnimations(
        sourceClipId: String,
        previousAnimations: Map<String, ClipAnimation>
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            if (c.id == sourceClipId) continue
            val restored = (previousAnimations[c.id] ?: ClipAnimation.DEFAULT).copy()
            if (restored.isActive) {
                clipAnimations[c.id] = restored
            } else {
                clipAnimations.remove(c.id)
            }
            RenderStateStore.setClipAnimation(c.id, restored)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun captureAllClipChromaKeys(): Map<String, ClipChromaKey> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to (clipChromaKeys[c.id] ?: ClipChromaKey.DEFAULT).copy()
        }
    }

    fun applyChromaKeyToAll(chromaKey: ClipChromaKey) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        val preEdit = pendingChromaKeyUndoSnapshot
        pendingChromaKeyUndoSnapshot = null
        if (preEdit != null) {
            pushCapturedUndoSnapshot(preEdit)
        } else {
            pushUndoState(projectSnapshot = currentProject)
        }

        for (c in currentProject.clips) {
            clipChromaKeys[c.id] = chromaKey
            RenderStateStore.setClipChromaKey(c.id, chromaKey)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun restoreOtherClipChromaKeys(
        sourceClipId: String,
        previousChromaKeys: Map<String, ClipChromaKey>
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            if (c.id == sourceClipId) continue
            val restored = (previousChromaKeys[c.id] ?: ClipChromaKey.DEFAULT).copy()
            clipChromaKeys[c.id] = restored
            RenderStateStore.setClipChromaKey(c.id, restored)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun captureAllClipFilters(): Map<String, com.flowcut.app.engine.ClipFilterState> {
        val currentProject = _uiState.value.project
        return currentProject.clips.associate { c ->
            c.id to c.renderParams.filter.copy()
        }
    }

    fun restoreOtherClipFilters(
        sourceClipId: String,
        previousFilters: Map<String, com.flowcut.app.engine.ClipFilterState>
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        PreviewRenderer.clearLiveFilterOverride()
        val updatedClips = currentProject.clips.map { c ->
            if (c.id == sourceClipId) {
                c
            } else {
                val prev = previousFilters[c.id] ?: com.flowcut.app.engine.ClipFilterState.DEFAULT
                c.copy(
                    renderParams = c.renderParams.copy(
                        filter = c.renderParams.filter.copy(
                            filterPresetId = prev.filterPresetId,
                            filterIntensity = prev.filterIntensity
                        )
                    )
                )
            }
        }
        val newProject = currentProject.copy(clips = updatedClips)
        updateProject(newProject, recordUndo = true)
    }

    fun captureAllTransitions(): Pair<List<Transition>, Map<Int, Int>> {
        val currentProject = _uiState.value.project
        return currentProject.transitions.map { it.copy() } to HashMap(junctionTransitionModes)
    }

    fun restoreOtherTransitions(
        sourceJunctionIndex: Int,
        previousTransitions: List<Transition>,
        previousModes: Map<Int, Int>
    ) {
        val currentProject = _uiState.value.project
        val targetSize = maxOf(0, currentProject.clips.size - 1)
        if (targetSize <= 0) return

        pushUndoState(projectSnapshot = currentProject)

        val currentTransitions = currentProject.transitions
        val restoredTransitions = MutableList(targetSize) { j ->
            if (j == sourceJunctionIndex) {
                currentTransitions.getOrNull(j) ?: Transition()
            } else {
                previousTransitions.getOrNull(j) ?: Transition()
            }
        }

        for (j in 0 until targetSize) {
            if (j == sourceJunctionIndex) continue
            val prevMode = previousModes[j] ?: 0
            if (prevMode > 0) {
                junctionTransitionModes[j] = prevMode
                PreviewRenderer.setJunctionTransitionType(j, prevMode)
            } else {
                junctionTransitionModes.remove(j)
                PreviewRenderer.setJunctionTransitionType(j, 0)
            }
        }

        val restoredProject = currentProject.copy(transitions = restoredTransitions)
        reconcileLayerItemsToProject(restoredProject)
        updateProject(restoredProject, recordUndo = false)
    }

    fun resyncActiveRenderAndAudioState() {
        val currentProject = _uiState.value.project
        syncAllRenderAndAudioState(
            project = currentProject,
            aspectRatioMode = _uiState.value.aspectRatioMode,
            mainTrackMuted = isAllClipsMuted()
        )
    }

    fun commitClipScale(clipIndex: Int, scale: Float, panX: Float, panY: Float) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return
        val current = clipTransforms[clip.id] ?: ClipTransform.DEFAULT
        val newTransform = current.copy(
            scale = scale.coerceIn(0.5f, 4.0f),
            panX = panX.coerceIn(-1.0f, 1.0f),
            panY = panY.coerceIn(-1.0f, 1.0f)
        )

        pushUndoState(projectSnapshot = currentProject)

        clipTransforms[clip.id] = newTransform
        PreviewRenderer.setClipTransform(clip.id, newTransform)

        updateProject(currentProject, recordUndo = false)
    }

    fun commitApplyScaleToAll(scale: Float, panX: Float, panY: Float) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        pushUndoState(projectSnapshot = currentProject)

        val clampedScale = scale.coerceIn(0.5f, 4.0f)
        val clampedPanX = panX.coerceIn(-1.0f, 1.0f)
        val clampedPanY = panY.coerceIn(-1.0f, 1.0f)

        for (c in currentProject.clips) {
            val current = clipTransforms[c.id] ?: ClipTransform.DEFAULT
            val newTransform = current.copy(
                scale = clampedScale,
                panX = clampedPanX,
                panY = clampedPanY
            )
            clipTransforms[c.id] = newTransform
            PreviewRenderer.setClipTransform(c.id, newTransform)
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun getClipVolume(clipId: String): Float = clipVolumes[clipId] ?: 1.0f

    fun getPreMuteVolume(clipId: String): Float = savedPreMuteVolumes[clipId] ?: 1.0f

    fun isAllClipsMuted(): Boolean {
        val clips = _uiState.value.project.clips
        return clips.isNotEmpty() && clips.all { (clipVolumes[it.id] ?: 1.0f) <= 0.0001f }
    }

    /**
     * Toggles timeline track-level mute state with 100% bidirectional sync:
     * - If any clip is currently unmuted (> 0f): saves non-zero volumes and mutes all clips to 0f.
     * - If all clips are currently muted (<= 0.0001f): restores each clip to its saved pre-mute volume (or 1.0f).
     */
    fun toggleTrackMute() {
        val currentProject = _uiState.value.project
        val clips = currentProject.clips
        if (clips.isEmpty()) return

        val currentlyAllMuted = isAllClipsMuted()

        pushUndoState(projectSnapshot = currentProject)

        if (!currentlyAllMuted) {
            // Mute everything: save current non-zero volumes
            for (c in clips) {
                val currentVol = clipVolumes[c.id] ?: 1.0f
                if (currentVol > 0.0001f) {
                    savedPreMuteVolumes[c.id] = currentVol
                }
                clipVolumes[c.id] = 0.0f
                ClipAudioContributor.setClipVolume(c.id, 0.0f)
            }
            ClipAudioContributor.isMainTrackMuted = true
            _uiState.update { it.copy(isMainTrackMuted = true) }
        } else {
            // Unmute everything: restore saved pre-mute volumes or default to 1.0f
            for (c in clips) {
                val restored = savedPreMuteVolumes[c.id]?.takeIf { it > 0.0001f } ?: 1.0f
                clipVolumes[c.id] = restored
                ClipAudioContributor.setClipVolume(c.id, restored)
            }
            ClipAudioContributor.isMainTrackMuted = false
            _uiState.update { it.copy(isMainTrackMuted = false) }
        }

        updateProject(currentProject, recordUndo = false)
    }

    fun setCoverFromTimelineFrame(timeUs: Long) {
        _uiState.update { it.copy(coverTimeUs = timeUs, customCoverPath = null) }
        scheduleAutoSave()
    }

    fun setCoverFromGalleryImage(path: String) {
        _uiState.update { it.copy(customCoverPath = path, coverTimeUs = 0L) }
        scheduleAutoSave()
    }

    fun commitClipVolume(clipIndex: Int, volume: Float) {
        val currentProject = _uiState.value.project
        val clip = currentProject.clips.getOrNull(clipIndex) ?: return
        val clampedVol = volume.coerceIn(0.0f, 2.0f)

        pushUndoState(projectSnapshot = currentProject)

        clipVolumes[clip.id] = clampedVol
        ClipAudioContributor.setClipVolume(clip.id, clampedVol)
        if (clampedVol > 0.0001f) {
            savedPreMuteVolumes[clip.id] = clampedVol
        }

        val isAllMuted = isAllClipsMuted()
        ClipAudioContributor.isMainTrackMuted = isAllMuted
        _uiState.update { it.copy(isMainTrackMuted = isAllMuted) }

        updateProject(currentProject, recordUndo = false)
    }

    fun commitApplyVolumeToAll(volume: Float) {
        val currentProject = _uiState.value.project
        val clampedVol = volume.coerceIn(0.0f, 2.0f)

        pushUndoState(projectSnapshot = currentProject)

        for (c in currentProject.clips) {
            clipVolumes[c.id] = clampedVol
            ClipAudioContributor.setClipVolume(c.id, clampedVol)
            if (clampedVol > 0.0001f) {
                savedPreMuteVolumes[c.id] = clampedVol
            }
        }

        val isAllMuted = clampedVol <= 0.0001f
        ClipAudioContributor.isMainTrackMuted = isAllMuted
        _uiState.update { it.copy(isMainTrackMuted = isAllMuted) }

        updateProject(currentProject, recordUndo = false)
    }

    /**
     * Non-blocking natural duration lookup safe to call from Compose / Main thread.
     * Returns the cached exact file duration if available, otherwise immediately falls back
     * to clip metadata and asynchronously hydrates exact media duration on [Dispatchers.IO].
     */
    fun getClipNaturalDurationUs(clipIndex: Int): Long {
        val clip = _uiState.value.project.clips.getOrNull(clipIndex) ?: return 0L
        if (clip.isStill) return msToUs(clip.durationMs)
        clipNaturalDurations[clip.id]?.let { return it }
        pathNaturalDurationsCache[clip.path]?.let { cached ->
            clipNaturalDurations[clip.id] = cached
            return cached
        }
        val fallbackUs = msToUs(clip.durationMs)
        hydrateClipNaturalDurationAsync(clip)
        return fallbackUs
    }

    private fun hydrateClipNaturalDurationAsync(clip: Clip) {
        if (clip.isStill || clip.path.isBlank()) return
        if (!hydratingDurationPaths.add(clip.path)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val exactUs = getMediaFileDurationUs(clip)
                if (exactUs > 0L) {
                    clipNaturalDurations[clip.id] = exactUs
                }
            } catch (_: Throwable) {
            } finally {
                hydratingDurationPaths.remove(clip.path)
            }
        }
    }

    private fun hydrateProjectNaturalDurationsAsync(clips: List<Clip>) {
        if (clips.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            for (clip in clips) {
                if (clip.isStill || clip.path.isBlank()) continue
                val cached = pathNaturalDurationsCache[clip.path]
                if (cached != null && cached > 0L) {
                    clipNaturalDurations[clip.id] = cached
                    continue
                }
                if (!hydratingDurationPaths.add(clip.path)) continue
                try {
                    val exactUs = getMediaFileDurationUs(clip)
                    if (exactUs > 0L) {
                        clipNaturalDurations[clip.id] = exactUs
                    }
                } catch (_: Throwable) {
                } finally {
                    hydratingDurationPaths.remove(clip.path)
                }
            }
        }
    }

    private fun getMediaFileDurationUs(clip: Clip): Long {
        pathNaturalDurationsCache[clip.path]?.let { return it }
        return try {
            val file = java.io.File(clip.path)
            if (file.exists()) {
                if (
                    com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldUseNativeFfmpegMediaTools(
                        nativeEngineActive = com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive(),
                        nativeLibLoaded = com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
                    )
                ) {
                    val nativeDurUs = com.flowcut.app.engine.nativeengine.NativeEngineBridge
                        .probeMediaMetadataFromPath(file.absolutePath)?.durationUs ?: 0L
                    if (nativeDurUs > 0L) {
                        pathNaturalDurationsCache[clip.path] = nativeDurUs
                        return nativeDurUs
                    }
                }
                var containerDurUs = 0L
                val retriever = android.media.MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    val durStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    containerDurUs = durStr?.toLongOrNull()?.let { msToUs(it) } ?: 0L
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }

                var videoTrackDurUs = 0L
                val extractor = android.media.MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    for (i in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(i)
                        val mime = fmt.getString(android.media.MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/")) {
                            if (fmt.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                                videoTrackDurUs = fmt.getLong(android.media.MediaFormat.KEY_DURATION).coerceAtLeast(0L)
                            }
                            break
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { extractor.release() } catch (_: Exception) {}
                }

                val dur = when {
                    videoTrackDurUs > 0L && containerDurUs > 0L -> minOf(containerDurUs, videoTrackDurUs)
                    videoTrackDurUs > 0L -> videoTrackDurUs
                    containerDurUs > 0L -> containerDurUs
                    else -> msToUs(clip.durationMs)
                }
                pathNaturalDurationsCache[clip.path] = dur
                dur
            } else {
                msToUs(clip.durationMs)
            }
        } catch (_: Exception) {
            msToUs(clip.durationMs)
        }
    }

    fun commitClipTrim(clipIndex: Int, newInUs: Long, newOutUs: Long, targetDurationMs: Long? = null) {
        val currentProject = _uiState.value.project
        if (clipIndex !in currentProject.clips.indices) return
        val oldClip = currentProject.clips[clipIndex]
        val isStill = oldClip.isStill
        val oldMap = clipTimeMaps[oldClip.id] ?: if (isStill) {
            TimeMap(0L, 0L, speedNum = 0, speedDen = 100)
        } else {
            TimeMap(0L, msToUs(oldClip.durationMs))
        }
        val speedNum = oldMap.speedNum
        val speedDen = oldMap.speedDen
        val isSingleFrameClip = isStill || (speedNum == 0)
        val anchorInUs = if (isStill) 0L else oldMap.inUs

        val safeInUs = newInUs.coerceAtLeast(0L)
        val safeOutUs = maxOf(safeInUs, newOutUs)

        val otherClipsDurUs = msToUs(currentProject.clips.filterIndexed { idx, _ -> idx != clipIndex }.sumOf { it.durationMs })
        val proposedTimelineDurUs = if (isSingleFrameClip) {
            // Single-frame clip (Photo/Color still or Freeze): inUs == outUs == anchorInUs.
            // Still clips extend freely up to the 15-minute timeline cap; Freeze clips cap at 30s.
            val dur = targetDurationMs ?: run {
                val diffUs = kotlin.math.abs(newOutUs - newInUs)
                if (diffUs > 0L) usToMs(diffUs) else oldClip.durationMs
            }
            val maxSingleFrameMs = if (isStill) usToMs(MAX_TIMELINE_DURATION_US) else 30_000L
            msToUs(dur.coerceIn(200L, maxSingleFrameMs))
        } else {
            com.flowcut.app.features.trim.TrimLogic.timelineDurationUsForRange(
                inUs = safeInUs,
                outUs = safeOutUs,
                speedNum = speedNum,
                speedDen = speedDen
            )
        }

        val effectiveTimelineDurUs: Long
        val finalMap: TimeMap
        val newDurationMs: Long

        if (otherClipsDurUs + proposedTimelineDurUs > MAX_TIMELINE_DURATION_US) {
            val remainingUs = MAX_TIMELINE_DURATION_US - otherClipsDurUs
            if (remainingUs < OverlayItem.MIN_DURATION_US) {
                showToast("Maximum timeline duration is 15 minutes")
                return
            }
            effectiveTimelineDurUs = remainingUs
            newDurationMs = usToMs(remainingUs)
            if (isSingleFrameClip) {
                finalMap = TimeMap(anchorInUs, anchorInUs, 0, speedDen)
            } else {
                val allowedMediaDeltaUs = (remainingUs * speedNum.toLong()) / speedDen.toLong()
                val adjustedOutUs = safeInUs + allowedMediaDeltaUs
                finalMap = TimeMap(safeInUs, adjustedOutUs, speedNum, speedDen)
            }
            showToast("Maximum timeline duration is 15 minutes")
        } else {
            effectiveTimelineDurUs = proposedTimelineDurUs
            newDurationMs = usToMs(effectiveTimelineDurUs)
            if (newDurationMs < 200L) return
            finalMap = if (isSingleFrameClip) {
                TimeMap(anchorInUs, anchorInUs, 0, speedDen)
            } else {
                TimeMap(safeInUs, safeOutUs, speedNum, speedDen)
            }
        }

        // Skip no-op trim commits so unchanged Done taps do not pollute Undo history
        if (newDurationMs == oldClip.durationMs && finalMap == oldMap) {
            return
        }

        val newClip = oldClip.copy(durationMs = newDurationMs)
        val newClips = currentProject.clips.toMutableList()
        newClips[clipIndex] = newClip

        // Adjust adjacent transitions if needed (Section 4 invariants: transition <= min(d1, d2) / 2)
        val newTransitions = currentProject.transitions.toMutableList()
        clampAdjacentTransitionDurations(newClips, newTransitions, clipIndex - 1, clipIndex)

        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)
        // Capture Undo snapshot BEFORE mutating clipTimeMaps so Undo restores the original TimeMap
        pushUndoState(projectSnapshot = currentProject)
        clipTimeMaps[newClip.id] = finalMap
        reconcileLayerItemsToProject(newProject)
        updateProject(newProject, recordUndo = false)
    }

    fun commitGlobalTimelineTrim(globalStartUs: Long, globalEndUs: Long): Boolean {
        val currentProject = _uiState.value.project
        val n = currentProject.clips.size
        if (n == 0) return false
        val snapshot = getSnapshot()
        val mainIndex = snapshot.main
        val totalMs = mainIndex.totalMs
        val totalUs = msToUs(totalMs)

        val clipInputs = List(n) { i ->
            val clip = currentProject.clips[i]
            val oldMap = clipTimeMaps[clip.id] ?: if (clip.isStill) {
                TimeMap(0L, 0L, speedNum = 0, speedDen = 100)
            } else {
                TimeMap(0L, msToUs(clip.durationMs))
            }
            com.flowcut.app.features.trim.GlobalTrimClipInput(
                originalIndex = i,
                clipStartUs = msToUs(mainIndex.startMs[i]),
                clipEndUs = msToUs(mainIndex.endMs[i]),
                currentMap = oldMap,
                durationMs = clip.durationMs,
                isStill = clip.isStill
            )
        }

        val plan = com.flowcut.app.features.trim.TrimLogic.planGlobalTimelineTrim(
            clips = clipInputs,
            totalUs = totalUs,
            globalStartUs = globalStartUs,
            globalEndUs = globalEndUs
        ) ?: return false

        // Capture Undo snapshot BEFORE mutating clipTimeMaps, metadata maps, or junction modes
        pushUndoState(projectSnapshot = currentProject)

        val kept = plan.kept
        val newClips = kept.map { item ->
            currentProject.clips[item.originalIndex].copy(durationMs = item.newDurationMs)
        }
        val newTransitions = mutableListOf<Transition>()
        for (j in 0 until newClips.size - 1) {
            val origA = kept[j].originalIndex
            val origB = kept[j + 1].originalIndex
            val trans = if (origB == origA + 1 && origA < currentProject.transitions.size) {
                val existing = currentProject.transitions[origA]
                val maxAllowed = minOf(newClips[j].durationMs, newClips[j + 1].durationMs) / 2L
                if (existing.durationMs > maxAllowed) existing.copy(durationMs = maxAllowed) else existing
            } else {
                Transition(type = TransitionType.NONE, durationMs = 0L)
            }
            newTransitions.add(trans)
        }

        val keptIds = newClips.mapTo(HashSet()) { it.id }
        for (oldClip in currentProject.clips) {
            if (oldClip.id !in keptIds) {
                clipTimeMaps.remove(oldClip.id)
                clipNaturalDurations.remove(oldClip.id)
                clipVolumes.remove(oldClip.id)
                savedPreMuteVolumes.remove(oldClip.id)
                clipTransforms.remove(oldClip.id)
                clipColorAdjusts.remove(oldClip.id)
                clipBackgrounds.remove(oldClip.id)
                clipChromaKeys.remove(oldClip.id)
                clipAnimations.remove(oldClip.id)
                RenderStateStore.removeClipMetadata(oldClip.id)
            }
        }

        for (k in kept) {
            val clipId = currentProject.clips[k.originalIndex].id
            clipTimeMaps[clipId] = TimeMap(k.newInUs, k.newOutUs, k.speedNum, k.speedDen)
        }

        val remappedModes = com.flowcut.app.features.trim.TrimLogic.remapJunctionModesForKeptClips(
            existingModes = junctionTransitionModes,
            keptOriginalIndices = kept.map { it.originalIndex }
        )
        junctionTransitionModes.clear()
        junctionTransitionModes.putAll(remappedModes)
        PreviewRenderer.syncJunctionTransitions(junctionTransitionModes)

        val isAllMuted = newClips.isNotEmpty() && newClips.all { (clipVolumes[it.id] ?: 1.0f) <= 0.0001f }
        RenderStateStore.isMainTrackMuted = isAllMuted
        ClipAudioContributor.isMainTrackMuted = isAllMuted

        val prevCurrentMs = _uiState.value.currentMs
        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)
        reconcileLayerItemsToProject(newProject, shiftDeltaUs = -plan.effectiveShiftStartUs)
        updateProject(newProject, recordUndo = false)

        val newTotalMs = ProgramTimeline(newProject).total
        val shiftedCurrentMs = (prevCurrentMs - usToMs(plan.effectiveShiftStartUs)).coerceIn(0L, maxOf(0L, newTotalMs))
        previewEngine?.seekTo(shiftedCurrentMs)
        _uiState.update {
            it.copy(
                currentMs = shiftedCurrentMs,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                isMainTrackMuted = isAllMuted
            )
        }
        return true
    }

    fun getClipSpeed(clipId: String): Float {
        val map = clipTimeMaps[clipId] ?: return 1.0f
        return if (map.speedDen > 0 && map.speedNum > 0L) {
            val raw = map.speedNum.toFloat() / map.speedDen.toFloat()
            (kotlin.math.round(raw * 100f) / 100f).coerceIn(0.2f, 4.0f)
        } else 1.0f
    }

    fun getMaxSpeedForClip(clipIndex: Int): Float {
        val clip = _uiState.value.project.clips.getOrNull(clipIndex) ?: return 4.0f
        val oldMap = clipTimeMaps[clip.id] ?: TimeMap(0L, msToUs(clip.durationMs))
        if (oldMap.speedNum == 0) return 1.0f
        val sourceSpanUs = maxOf(200_000L, oldMap.outUs - oldMap.inUs)
        return (sourceSpanUs.toFloat() / 200_000f).coerceIn(0.2f, 4.0f)
    }

    fun setLiveClipSpeed(clipIndex: Int, speed: Float, scheduleSave: Boolean = false) {
        val currentProject = _uiState.value.project
        if (clipIndex !in currentProject.clips.indices) return
        val oldClip = currentProject.clips[clipIndex]
        val oldMap = clipTimeMaps[oldClip.id] ?: TimeMap(0L, msToUs(oldClip.durationMs))
        if (oldMap.speedNum == 0) return // Preserve freeze-frame clips untouched
        val sourceSpanUs = oldMap.outUs - oldMap.inUs
        if (sourceSpanUs <= 0L) return

        val maxSpeed = (sourceSpanUs.toFloat() / 200_000f).coerceIn(0.2f, 4.0f)
        val clampedSpeed = if (speed.isFinite()) speed.coerceIn(0.2f, maxSpeed) else 1.0f
        val rawSpeedNum = maxOf(1, (clampedSpeed * 100f).roundToInt())
        val speedDen = 100

        val timelineDurUs = (sourceSpanUs * speedDen.toLong()) / rawSpeedNum.toLong()

        val otherClipsDurUs = msToUs(currentProject.clips.filterIndexed { idx, _ -> idx != clipIndex }.sumOf { it.durationMs })
        val effectiveTimelineDurUs: Long
        val finalSpeedNum: Int

        if (otherClipsDurUs + timelineDurUs > MAX_TIMELINE_DURATION_US) {
            val remainingUs = MAX_TIMELINE_DURATION_US - otherClipsDurUs
            if (remainingUs < OverlayItem.MIN_DURATION_US) {
                showToast("Maximum timeline duration is 15 minutes")
                return
            }
            effectiveTimelineDurUs = remainingUs
            finalSpeedNum = maxOf(1, ((sourceSpanUs * speedDen.toLong()) / effectiveTimelineDurUs).toInt())
            showToast("Maximum timeline duration is 15 minutes")
        } else {
            effectiveTimelineDurUs = timelineDurUs
            finalSpeedNum = rawSpeedNum
        }

        val newDurMs = maxOf(200L, usToMs(effectiveTimelineDurUs))

        // Skip redundant project rebuilds if neither speed nor duration changed
        if (oldMap.speedNum == finalSpeedNum && oldMap.speedDen == speedDen && oldClip.durationMs == newDurMs) {
            if (scheduleSave) scheduleAutoSave()
            return
        }

        val newClip = oldClip.copy(durationMs = newDurMs)
        val newClips = currentProject.clips.toMutableList()
        newClips[clipIndex] = newClip

        val newTransitions = currentProject.transitions.toMutableList()
        clampAdjacentTransitionDurations(newClips, newTransitions, clipIndex - 1, clipIndex)

        clipTimeMaps[oldClip.id] = TimeMap(oldMap.inUs, oldMap.outUs, finalSpeedNum, speedDen)
        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)
        updateProject(newProject, recordUndo = false, scheduleSave = scheduleSave)
    }

    fun commitClipSpeed(
        clipIndex: Int,
        speed: Float,
        initialProject: Project? = null,
        initialTimeMaps: Map<String, TimeMap>? = null
    ) {
        val currentProject = _uiState.value.project
        if (clipIndex !in currentProject.clips.indices) return
        val targetClip = currentProject.clips[clipIndex]
        val snapProject = initialProject ?: currentProject
        val snapTimeMaps = initialTimeMaps ?: HashMap(clipTimeMaps)
        val origMap = snapTimeMaps[targetClip.id] ?: TimeMap(0L, msToUs(targetClip.durationMs))
        if (origMap.speedNum == 0) return // Freeze-frame clip is immutable for speed

        val sourceSpanUs = origMap.outUs - origMap.inUs
        val maxSpeed = (sourceSpanUs.toFloat() / 200_000f).coerceIn(0.2f, 4.0f)
        val clampedSpeed = if (speed.isFinite()) speed.coerceIn(0.2f, maxSpeed) else 1.0f
        val targetSpeedNum = maxOf(1, (clampedSpeed * 100f).roundToInt())
        val origSpeedNum = if (origMap.speedDen > 0) ((origMap.speedNum * 100L) / origMap.speedDen).toInt() else 100

        if (targetSpeedNum != origSpeedNum) {
            pushUndoState(projectSnapshot = snapProject, timeMapsSnapshot = snapTimeMaps)
            setLiveClipSpeed(clipIndex, clampedSpeed, scheduleSave = true)
            reconcileLayerItemsToProject(_uiState.value.project)
        } else {
            // Ensure project state cleanly matches original snapshot with no redundant undo step
            clipTimeMaps.clear()
            clipTimeMaps.putAll(snapTimeMaps)
            updateProject(snapProject, recordUndo = false, scheduleSave = false)
        }
    }

    fun commitApplySpeedToAll(
        speed: Float,
        initialProject: Project? = null,
        initialTimeMaps: Map<String, TimeMap>? = null
    ) {
        val currentProject = _uiState.value.project
        if (currentProject.clips.isEmpty()) return

        val snapProject = initialProject ?: currentProject
        val snapTimeMaps = initialTimeMaps ?: HashMap(clipTimeMaps)

        val speedDen = 100
        val newClips = snapProject.clips.toMutableList()
        val tempMaps = mutableMapOf<String, TimeMap>()
        var accumulatedUs = 0L
        var hitCap = false
        var anyModified = false

        for (i in newClips.indices) {
            val clip = newClips[i]
            val oldMap = snapTimeMaps[clip.id] ?: TimeMap(0L, msToUs(clip.durationMs))
            // Preserve freeze-frame clips untouched
            if (oldMap.speedNum == 0) {
                tempMaps[clip.id] = oldMap
                accumulatedUs += msToUs(clip.durationMs)
                continue
            }
            val sourceSpanUs = oldMap.outUs - oldMap.inUs
            if (sourceSpanUs <= 0L) {
                tempMaps[clip.id] = oldMap
                accumulatedUs += msToUs(clip.durationMs)
                continue
            }
            val maxSpeed = (sourceSpanUs.toFloat() / 200_000f).coerceIn(0.2f, 4.0f)
            val clampedSpeed = if (speed.isFinite()) speed.coerceIn(0.2f, maxSpeed) else 1.0f
            val rawSpeedNum = maxOf(1, (clampedSpeed * 100f).roundToInt())

            val timelineDurUs = (sourceSpanUs * speedDen.toLong()) / rawSpeedNum.toLong()

            if (accumulatedUs + timelineDurUs <= MAX_TIMELINE_DURATION_US) {
                val newDurMs = maxOf(200L, usToMs(timelineDurUs))
                newClips[i] = clip.copy(durationMs = newDurMs)
                val nextMap = TimeMap(oldMap.inUs, oldMap.outUs, rawSpeedNum, speedDen)
                tempMaps[clip.id] = nextMap
                if (nextMap != oldMap || newDurMs != clip.durationMs) anyModified = true
                accumulatedUs += timelineDurUs
            } else {
                val remainingUs = MAX_TIMELINE_DURATION_US - accumulatedUs
                if (remainingUs >= OverlayItem.MIN_DURATION_US) {
                    val newDurMs = usToMs(remainingUs)
                    newClips[i] = clip.copy(durationMs = newDurMs)
                    val adjustedSpeedNum = maxOf(1, ((sourceSpanUs * speedDen.toLong()) / remainingUs).toInt())
                    val nextMap = TimeMap(oldMap.inUs, oldMap.outUs, adjustedSpeedNum, speedDen)
                    tempMaps[clip.id] = nextMap
                    if (nextMap != oldMap || newDurMs != clip.durationMs) anyModified = true
                    accumulatedUs = MAX_TIMELINE_DURATION_US
                } else {
                    tempMaps[clip.id] = oldMap
                }
                hitCap = true
                break
            }
        }

        if (!anyModified) {
            clipTimeMaps.clear()
            clipTimeMaps.putAll(snapTimeMaps)
            updateProject(snapProject, recordUndo = false, scheduleSave = false)
            return
        }

        pushUndoState(projectSnapshot = snapProject, timeMapsSnapshot = snapTimeMaps)

        if (hitCap) {
            showToast("Maximum timeline duration is 15 minutes")
        }

        clipTimeMaps.clear()
        clipTimeMaps.putAll(snapTimeMaps)
        clipTimeMaps.putAll(tempMaps)

        val newTransitions = snapProject.transitions.toMutableList()
        clampAdjacentTransitionDurations(newClips, newTransitions)

        val newProject = snapProject.copy(clips = newClips, transitions = newTransitions)
        reconcileLayerItemsToProject(newProject)
        updateProject(newProject, recordUndo = false, scheduleSave = true)
    }

    fun revertSpeedEdit(originalProject: Project, originalTimeMaps: Map<String, TimeMap>) {
        clipTimeMaps.clear()
        clipTimeMaps.putAll(originalTimeMaps)
        updateProject(originalProject, recordUndo = false, scheduleSave = false)
    }

    fun splitAtPlayhead(playheadUs: Long, preferredClipIndex: Int? = null): SplitResult? {
        val currentProject = _uiState.value.project
        val tl = ProgramTimeline(currentProject)
        if (tl.n == 0) {
            showToast("No clips to split")
            return null
        }

        val tMs = usToMs(playheadUs)

        // 1. Exact Target Clip & Local Cut Position at playhead.timeUs
        val targetK: Int = if (preferredClipIndex != null && preferredClipIndex in 0 until tl.n) {
            val clipStartUs = msToUs(tl.startMs[preferredClipIndex])
            val clipEndUs = msToUs(tl.endMs[preferredClipIndex])
            if (playheadUs > clipStartUs && playheadUs < clipEndUs) {
                preferredClipIndex
            } else {
                val candidate = tl.lastStartAtOrBefore(tMs)
                if (candidate in 0 until tl.n && tMs >= tl.startMs[candidate] && tMs < tl.endMs[candidate]) {
                    candidate
                } else -1
            }
        } else {
            val candidate = tl.lastStartAtOrBefore(tMs)
            if (candidate in 0 until tl.n && tMs >= tl.startMs[candidate] && tMs < tl.endMs[candidate]) {
                candidate
            } else -1
        }

        if (targetK !in 0 until tl.n) {
            showToast("No clip under playhead to split")
            return null
        }

        // 2. Enforce 0.2s (200 ms / 200_000L us) Minimum Clip Duration Rule
        val startUs = msToUs(tl.startMs[targetK])
        val localCutUs = playheadUs - startUs
        val clipDurationUs = msToUs(tl.durMs[targetK])

        if (localCutUs < 200_000L || (clipDurationUs - localCutUs) < 200_000L) {
            showToast("Cannot split: clips must be at least 0.2s")
            return null
        }

        // 3. Frame-Accurate TimeMap Split & Natural Duration Preservation (instant in-memory op)
        val oldClip = currentProject.clips[targetK]
        val oldMap = clipTimeMaps[oldClip.id] ?: if (oldClip.isStill) {
            TimeMap(0L, 0L, speedNum = 0, speedDen = 100)
        } else {
            TimeMap(0L, msToUs(oldClip.durationMs))
        }

        val leftDurMs = usToMs(localCutUs)
        val alignedLocalCutUs = msToUs(leftDurMs)
        val splitSourceUs = msToUs(usToMs(oldMap.sourceUs(alignedLocalCutUs)))
        val rightDurMs = oldClip.durationMs - leftDurMs

        val leftMap = TimeMap(
            inUs = oldMap.inUs,
            outUs = splitSourceUs,
            speedNum = oldMap.speedNum,
            speedDen = oldMap.speedDen
        )
        val rightClipId = java.util.UUID.randomUUID().toString()
        val rightMap = TimeMap(
            inUs = splitSourceUs,
            outUs = oldMap.outUs,
            speedNum = oldMap.speedNum,
            speedDen = oldMap.speedDen
        )

        val leftClip = oldClip.copy(durationMs = leftDurMs)
        val rightClip = oldClip.copy(id = rightClipId, durationMs = rightDurMs)

        val newClips = currentProject.clips.toMutableList()
        newClips[targetK] = leftClip
        newClips.add(targetK + 1, rightClip)

        // 4. Transitions: insert NONE at junction targetK and preserve existing transitions
        val newTransitions = ArrayList<Transition>(currentProject.transitions.size + 1)
        for (i in 0 until targetK) {
            newTransitions.add(currentProject.transitions[i])
        }
        newTransitions.add(Transition(TransitionType.NONE, 0L))
        for (i in targetK until currentProject.transitions.size) {
            newTransitions.add(currentProject.transitions[i])
        }

        // Adjust adjacent transitions if needed (duration <= min(d1, d2) / 2)
        clampAdjacentTransitionDurations(newClips, newTransitions, targetK - 1, targetK + 1)

        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)

        // Push current state onto Undo stack BEFORE applying the split
        pushUndoState(projectSnapshot = currentProject)

        // Shift custom GL transition styles so junctions after targetK stay aligned with newTransitions
        val shiftedModes = shiftJunctionModesOnInsert(junctionTransitionModes, targetK)
        junctionTransitionModes.clear()
        junctionTransitionModes.putAll(shiftedModes)
        PreviewRenderer.syncJunctionTransitions(junctionTransitionModes)

        // Register natural duration and timeMaps for both halves
        val naturalDur = if (oldClip.isStill) {
            msToUs(oldClip.durationMs)
        } else {
            clipNaturalDurations[oldClip.id] ?: getMediaFileDurationUs(oldClip)
        }
        clipNaturalDurations[oldClip.id] = naturalDur
        clipNaturalDurations[rightClipId] = naturalDur
        clipTimeMaps[oldClip.id] = leftMap
        clipTimeMaps[rightClipId] = rightMap

        // Inherit volume, transform, color adjust, and canvas background for both halves
        copyClipRenderAndAudioMetadata(fromClipId = oldClip.id, toClipId = rightClipId)

        // Update project and select the new Right Clip (targetK + 1)
        updateProject(newProject, recordUndo = false)
        _uiState.update {
            it.copy(
                selectedClipIndex = targetK + 1,
                selectedJunctionIndex = null
            )
        }

        val newSnapshot = getSnapshot()
        return SplitResult(newSnapshot, targetK + 1)
    }

    fun duplicateClip(clipIndex: Int): DuplicateResult? {
        val currentProject = _uiState.value.project
        if (clipIndex !in currentProject.clips.indices) return null
        val oldClip = currentProject.clips[clipIndex]

        val currentTotalUs = msToUs(currentProject.clips.sumOf { it.durationMs })
        val oldClipDurUs = msToUs(oldClip.durationMs)
        val oldMap = clipTimeMaps[oldClip.id] ?: if (oldClip.isStill) {
            TimeMap(0L, 0L, speedNum = 0, speedDen = 100)
        } else {
            TimeMap(0L, msToUs(oldClip.durationMs))
        }

        val newClip: Clip
        val newMap: TimeMap

        if (currentTotalUs + oldClipDurUs > MAX_TIMELINE_DURATION_US) {
            val remainingUs = MAX_TIMELINE_DURATION_US - currentTotalUs
            if (remainingUs < OverlayItem.MIN_DURATION_US) {
                showToast("Maximum timeline duration is 15 minutes")
                return null
            }
            val clampedDurMs = usToMs(remainingUs)
            val newId = java.util.UUID.randomUUID().toString()
            newClip = oldClip.copy(id = newId, durationMs = clampedDurMs)
            newMap = if (oldClip.isStill || oldMap.speedNum == 0) {
                oldMap
            } else {
                val speedFactor = if (oldMap.speedDen > 0 && oldMap.speedNum > 0) {
                    oldMap.speedNum.toDouble() / oldMap.speedDen.toDouble()
                } else 1.0
                val mediaDeltaUs = (remainingUs.toDouble() * speedFactor).toLong()
                TimeMap(oldMap.inUs, (oldMap.inUs + mediaDeltaUs).coerceAtMost(oldMap.outUs), oldMap.speedNum, oldMap.speedDen)
            }
            showToast("Maximum timeline duration is 15 minutes")
        } else {
            val newId = java.util.UUID.randomUUID().toString()
            newClip = oldClip.copy(id = newId)
            newMap = oldMap
        }
        val newId = newClip.id

        val newClips = currentProject.clips.toMutableList()
        val insertIndex = clipIndex + 1
        newClips.add(insertIndex, newClip)

        // Transitions: insert NONE at junction clipIndex
        val newTransitions = ArrayList<Transition>(currentProject.transitions.size + 1)
        for (i in 0 until clipIndex) {
            newTransitions.add(currentProject.transitions[i])
        }
        newTransitions.add(Transition(TransitionType.NONE, 0L))
        for (i in clipIndex until currentProject.transitions.size) {
            newTransitions.add(currentProject.transitions[i])
        }

        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)

        // Push current state onto Undo stack
        pushUndoState(projectSnapshot = currentProject)

        // Shift custom GL transition styles so junctions after clipIndex stay aligned with newTransitions
        val shiftedModes = shiftJunctionModesOnInsert(junctionTransitionModes, clipIndex)
        junctionTransitionModes.clear()
        junctionTransitionModes.putAll(shiftedModes)
        PreviewRenderer.syncJunctionTransitions(junctionTransitionModes)

        // Copy ALL per-clip metadata from oldClip.id to newId
        clipTimeMaps[newId] = newMap
        val natDur = clipNaturalDurations[oldClip.id] ?: getMediaFileDurationUs(oldClip)
        clipNaturalDurations[newId] = natDur
        copyClipRenderAndAudioMetadata(fromClipId = oldClip.id, toClipId = newId)

        updateProject(newProject, recordUndo = false)

        val newTimeline = ProgramTimeline(newProject)
        val newStartMs = newTimeline.startMs[insertIndex]

        _uiState.update {
            it.copy(
                selectedClipIndex = insertIndex,
                selectedJunctionIndex = null,
                currentMs = newStartMs
            )
        }

        val snapshot = getSnapshot()
        return DuplicateResult(snapshot, insertIndex, newStartMs)
    }

    /**
     * Reorders Main Clip Layer clips according to [orderedClipIds] while keeping all per-clip
     * metadata (trim/speed TimeMap, volume, transforms, color adjust, background), transitions,
     * Undo history, Timeline snapshot, and Preview playhead strictly synchronized.
     */
    fun reorderClips(
        orderedClipIds: List<String>,
        focusClipId: String? = null
    ): ReorderResult? {
        val currentProject = _uiState.value.project
        val currentClips = currentProject.clips
        if (currentClips.size <= 1) return null

        val originalIds = currentClips.map { it.id }
        if (!com.flowcut.app.ui.ClipReorderLogic.isValidPermutation(originalIds, orderedClipIds)) {
            return null
        }
        if (!com.flowcut.app.ui.ClipReorderLogic.hasOrderChanged(originalIds, orderedClipIds)) {
            return null
        }

        val clipById = currentClips.associateBy { it.id }
        val newClips = orderedClipIds.mapNotNull { clipById[it] }
        if (newClips.size != currentClips.size) return null

        val newTransitions = com.flowcut.app.ui.ClipReorderLogic.remapTransitionsForReorder(
            originalClips = currentClips,
            reorderedClips = newClips,
            originalTransitions = currentProject.transitions
        )

        // Capture Undo snapshot BEFORE mutating junction modes or project order
        pushUndoState(projectSnapshot = currentProject)

        val remappedModes = com.flowcut.app.ui.ClipReorderLogic.remapJunctionModesForReorder(
            originalClips = currentClips,
            reorderedClips = newClips,
            existingModes = junctionTransitionModes
        )
        junctionTransitionModes.clear()
        junctionTransitionModes.putAll(remappedModes)
        PreviewRenderer.syncJunctionTransitions(junctionTransitionModes)

        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)
        reconcileLayerItemsToProject(newProject)
        updateProject(newProject, recordUndo = false)

        val syncedPlayheadMs = com.flowcut.app.ui.ClipReorderLogic.resolveSyncedPlayheadMsAfterReorder(
            reorderedClips = newClips,
            reorderedTransitions = newTransitions,
            focusClipId = focusClipId,
            previousPlayheadMs = _uiState.value.currentMs
        )
        val focusIdx = focusClipId?.let { id -> newClips.indexOfFirst { it.id == id }.takeIf { it >= 0 } }

        previewEngine?.seekTo(syncedPlayheadMs)
        _uiState.update {
            it.copy(
                currentMs = syncedPlayheadMs,
                selectedClipIndex = focusIdx,
                selectedJunctionIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE
            )
        }

        val snapshot = getSnapshot()
        return ReorderResult(
            newSnapshot = snapshot,
            syncedPlayheadMs = syncedPlayheadMs,
            newSelectedClipIndex = focusIdx
        )
    }

    fun replaceSelectedClip(clipIndex: Int, newImportedClip: Clip): TimelineSnapshot? {
        val currentProject = _uiState.value.project
        if (clipIndex !in currentProject.clips.indices) return null
        val oldClip = currentProject.clips[clipIndex]

        val newNaturalMs = newImportedClip.durationMs
        val targetDurMs: Long
        if (newNaturalMs >= oldClip.durationMs) {
            targetDurMs = oldClip.durationMs
        } else {
            targetDurMs = maxOf(200L, newNaturalMs)
        }
        val targetDurUs = msToUs(targetDurMs)
        val newMap = TimeMap(inUs = 0L, outUs = targetDurUs, speedNum = 100, speedDen = 100)

        val newClipId = newImportedClip.id
        val updatedClip = Clip(
            id = newClipId,
            path = newImportedClip.path,
            durationMs = targetDurMs,
            width = newImportedClip.width,
            height = newImportedClip.height,
            rotation = newImportedClip.rotation,
            frameRate = newImportedClip.frameRate
        )

        val newClips = currentProject.clips.toMutableList()
        newClips[clipIndex] = updatedClip

        val newTransitions = currentProject.transitions.toMutableList()
        if (newNaturalMs < oldClip.durationMs) {
            clampAdjacentTransitionDurations(newClips, newTransitions, clipIndex - 1, clipIndex)
        }

        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)

        // Push current state onto Undo stack
        pushUndoState(projectSnapshot = currentProject)

        // Clean up oldClip.id mappings and register newClipId
        val fileMediaDurUs = getMediaFileDurationUs(newImportedClip)
        val trueSourceDurationUs = maxOf(msToUs(newNaturalMs), fileMediaDurUs)

        clipNaturalDurations.remove(oldClip.id)
        clipNaturalDurations[newClipId] = trueSourceDurationUs
        if (oldClip.path != newImportedClip.path) {
            pathNaturalDurationsCache.remove(oldClip.path)
        }
        pathNaturalDurationsCache[newImportedClip.path] = trueSourceDurationUs

        clipTimeMaps.remove(oldClip.id)
        clipTimeMaps[newClipId] = newMap

        val origVol = clipVolumes.remove(oldClip.id) ?: 1.0f
        clipVolumes[newClipId] = origVol
        savedPreMuteVolumes.remove(oldClip.id)

        clipTransforms.remove(oldClip.id)
        clipTransforms[newClipId] = ClipTransform.DEFAULT
        clipColorAdjusts.remove(oldClip.id)
        clipColorAdjusts[newClipId] = ClipColorAdjust.DEFAULT
        clipBackgrounds.remove(oldClip.id)
        clipBackgrounds[newClipId] = ClipBackground.DEFAULT
        clipChromaKeys.remove(oldClip.id)
        clipChromaKeys[newClipId] = ClipChromaKey.DEFAULT
        clipAnimations.remove(oldClip.id)

        RenderStateStore.removeClipMetadata(oldClip.id)
        RenderStateStore.setClipTransform(newClipId, ClipTransform.DEFAULT)
        RenderStateStore.setClipColorAdjust(newClipId, ClipColorAdjust.DEFAULT)
        RenderStateStore.setClipBackground(newClipId, ClipBackground.DEFAULT)
        RenderStateStore.setClipChromaKey(newClipId, ClipChromaKey.DEFAULT)
        RenderStateStore.setClipAnimation(newClipId, ClipAnimation.DEFAULT)
        RenderStateStore.setClipVolume(newClipId, origVol)

        reconcileLayerItemsToProject(newProject)
        updateProject(newProject, recordUndo = false)

        _uiState.update {
            it.copy(
                selectedClipIndex = clipIndex,
                selectedJunctionIndex = null
            )
        }

        return getSnapshot()
    }

    fun replaceSelectedClipUri(clipIndex: Int, uri: android.net.Uri, onReplaced: () -> Unit = {}) {
        if (activeImportJob?.isActive == true) return
        activeImportJob = viewModelScope.launch {
            try {
                _uiState.update {
                    it.copy(
                        isImporting = true,
                        importProgressText = "Replacing clip...",
                        importProgressFraction = 0.05f
                    )
                }
                val imported = clipImporter.importUris(
                    uris = listOf(uri),
                    currentTotalMs = 0L,
                    onProgress = { _, _ -> },
                    onError = { message -> showToast(message) },
                    onProgressFraction = { frac ->
                        _uiState.update {
                            it.copy(importProgressFraction = frac.coerceIn(0.05f, 0.98f))
                        }
                    }
                )
                if (imported.isNotEmpty()) {
                    replaceSelectedClip(clipIndex, imported[0])
                    onReplaced()
                }
            } catch (_: CancellationException) {
                // User cancelled cleanly
            } catch (e: Throwable) {
                showToast(e.message ?: "Failed to replace clip")
            } finally {
                activeImportJob = null
                resetImportUiState()
            }
        }
    }

    fun freezeSelectedClip(playheadUs: Long): FreezeResult? {
        val currentProject = _uiState.value.project
        val selectedK = _uiState.value.selectedClipIndex ?: return null
        if (selectedK !in currentProject.clips.indices) return null

        val tl = ProgramTimeline(currentProject)
        val startUs = msToUs(tl.startMs[selectedK])
        val endUs = msToUs(tl.endMs[selectedK])
        val oldClip = currentProject.clips[selectedK]
        val oldMap = clipTimeMaps[oldClip.id] ?: TimeMap(0L, msToUs(oldClip.durationMs))

        val currentTotalUs = msToUs(currentProject.clips.sumOf { it.durationMs })
        val proposedFreezeDurUs = 3_000_000L
        val freezeDurationMs: Long

        if (currentTotalUs + proposedFreezeDurUs > MAX_TIMELINE_DURATION_US) {
            val remainingUs = MAX_TIMELINE_DURATION_US - currentTotalUs
            if (remainingUs < OverlayItem.MIN_DURATION_US) {
                showToast("Maximum timeline duration is 15 minutes")
                return null
            }
            freezeDurationMs = usToMs(remainingUs)
            showToast("Maximum timeline duration is 15 minutes")
        } else {
            freezeDurationMs = 3000L
        }

        val freezeClipId = java.util.UUID.randomUUID().toString()

        val newClips = currentProject.clips.toMutableList()
        val newTransitions: ArrayList<Transition>
        val freezeIndex: Int
        val freezeSourceUs: Long

        val preFreezeTimeMaps = HashMap(clipTimeMaps)
        var rightClipId: String? = null
        var rightMap: TimeMap? = null

        when {
            // Case B: Near start (< startUs + 200_000L) -> insert before clip k
            playheadUs < startUs + 200_000L -> {
                freezeSourceUs = oldMap.inUs
                freezeIndex = selectedK
                val freezeClip = oldClip.copy(id = freezeClipId, durationMs = freezeDurationMs)
                newClips.add(freezeIndex, freezeClip)

                newTransitions = ArrayList(currentProject.transitions.size + 1)
                for (i in 0 until selectedK) {
                    newTransitions.add(currentProject.transitions[i])
                }
                newTransitions.add(Transition(TransitionType.NONE, 0L))
                for (i in selectedK until currentProject.transitions.size) {
                    newTransitions.add(currentProject.transitions[i])
                }
            }
            // Case C: Near end (> endUs - 200_000L) -> insert after clip k
            playheadUs > endUs - 200_000L -> {
                freezeSourceUs = (oldMap.outUs - 33_000L).coerceAtLeast(oldMap.inUs)
                freezeIndex = selectedK + 1
                val freezeClip = oldClip.copy(id = freezeClipId, durationMs = freezeDurationMs)
                newClips.add(freezeIndex, freezeClip)

                newTransitions = ArrayList(currentProject.transitions.size + 1)
                for (i in 0 until selectedK) {
                    newTransitions.add(currentProject.transitions[i])
                }
                newTransitions.add(Transition(TransitionType.NONE, 0L))
                for (i in selectedK until currentProject.transitions.size) {
                    newTransitions.add(currentProject.transitions[i])
                }
            }
            // Case A: Strictly inside clip k (>= 200_000L on left and right) -> split and insert in between
            else -> {
                val localCutUs = playheadUs - startUs
                val leftDurMs = usToMs(localCutUs)
                val alignedLocalCutUs = msToUs(leftDurMs)
                val splitSourceUs = msToUs(usToMs(oldMap.sourceUs(alignedLocalCutUs)))
                val rightDurMs = oldClip.durationMs - leftDurMs

                freezeSourceUs = splitSourceUs
                freezeIndex = selectedK + 1

                val leftClip = oldClip.copy(durationMs = leftDurMs)
                val freezeClip = oldClip.copy(id = freezeClipId, durationMs = freezeDurationMs)
                val rClipId = java.util.UUID.randomUUID().toString()
                rightClipId = rClipId
                val rightClip = oldClip.copy(id = rClipId, durationMs = rightDurMs)

                newClips[selectedK] = leftClip
                newClips.add(freezeIndex, freezeClip)
                newClips.add(freezeIndex + 1, rightClip)

                clipTimeMaps[oldClip.id] = TimeMap(oldMap.inUs, splitSourceUs, oldMap.speedNum, oldMap.speedDen)
                rightMap = TimeMap(splitSourceUs, oldMap.outUs, oldMap.speedNum, oldMap.speedDen)

                newTransitions = ArrayList(currentProject.transitions.size + 2)
                for (i in 0 until selectedK) {
                    newTransitions.add(currentProject.transitions[i])
                }
                newTransitions.add(Transition(TransitionType.NONE, 0L))
                newTransitions.add(Transition(TransitionType.NONE, 0L))
                for (i in selectedK until currentProject.transitions.size) {
                    newTransitions.add(currentProject.transitions[i])
                }
            }
        }

        // Clamp adjacent transitions if needed (duration <= min(d1, d2) / 2)
        clampAdjacentTransitionDurations(newClips, newTransitions, selectedK - 1, freezeIndex + 1)

        val newProject = currentProject.copy(clips = newClips, transitions = newTransitions)

        // Push pre-freeze state onto Undo stack (with preFreezeTimeMaps before Case A mutation)
        pushUndoState(projectSnapshot = currentProject, timeMapsSnapshot = preFreezeTimeMaps)

        // Set up freeze clip metadata (silent still frame inheriting visual style)
        clipTimeMaps[freezeClipId] = TimeMap(
            inUs = freezeSourceUs,
            outUs = freezeSourceUs,
            speedNum = 0,
            speedDen = 100
        )
        val origNaturalDur = clipNaturalDurations[oldClip.id] ?: getMediaFileDurationUs(oldClip)
        clipNaturalDurations[freezeClipId] = origNaturalDur
        copyClipRenderAndAudioMetadata(fromClipId = oldClip.id, toClipId = freezeClipId, overrideVolume = 0f)

        // If Case A, also register rightClip metadata
        if (rightClipId != null && rightMap != null) {
            clipTimeMaps[rightClipId] = rightMap
            clipNaturalDurations[rightClipId] = origNaturalDur
            copyClipRenderAndAudioMetadata(fromClipId = oldClip.id, toClipId = rightClipId)
        }

        updateProject(newProject, recordUndo = false)

        val newTimeline = ProgramTimeline(newProject)
        val freezeStartMs = newTimeline.startMs[freezeIndex]

        _uiState.update {
            it.copy(
                selectedClipIndex = freezeIndex,
                selectedJunctionIndex = null,
                currentMs = freezeStartMs
            )
        }

        val snapshot = getSnapshot()
        return FreezeResult(snapshot, freezeIndex, freezeStartMs)
    }

    init {
        viewModelScope.launch {
            var lastImporting = false
            var lastImportText = ""
            _uiState.collect { state ->
                val importing = state.isImporting
                val text = state.importProgressText.ifBlank { "Importing media..." }
                if (importing != lastImporting || (importing && text != lastImportText)) {
                    lastImporting = importing
                    lastImportText = text
                    loadingManager.setLoading(
                        source = LoadingSources.IMPORTING,
                        isLoading = importing,
                        message = text,
                        immediate = true
                    )
                }
            }
        }
        OverlayTextureCache.defaultProxyStore = proxyStore
        OverlayTextureCache.defaultMaxByteBudget = qualityBudget.overlayTexBudgetMb * 1024L * 1024L
        OverlayTextureCache.defaultPipUpdateFps = qualityBudget.pipUpdateFps
        OverlayTextureCache.defaultExportPipMaxDim = qualityBudget.exportPipMaxDim
        OverlayTextureCache.configureAdaptivePipProfile(deviceProfile, qualityBudget)
        ClipAudioContributor.maxOverlayDecoders = qualityBudget.maxAudioOverlayDecoders
        val initialThumbProfile = ThumbnailCapabilityPolicy.resolve(capabilityMatrix)
        ThumbnailService.applyGlobalProfile(initialThumbProfile)
        ThumbnailService.getOrCreateShared(application, viewModelScope)

        // Load persisted app settings and apply either user-configured or device-recommended export defaults
        val loadedSettings = settingsStore.load()
        val effectiveVideoSettings = if (loadedSettings.hasCustomVideoDefaults) {
            loadedSettings.videoSettings
        } else {
            loadedSettings.videoSettings.copy(
                defaultResolution = qualityBudget.recommendedExportResolution,
                defaultFps = qualityBudget.recommendedExportFps
            )
        }
        val initRes = effectiveVideoSettings.defaultResolution
        val initFps = effectiveVideoSettings.defaultFps
        val initBitratePreset = effectiveVideoSettings.defaultBitratePreset
        val initAspectMode = AspectRatioMode.entries.firstOrNull {
            it.id == effectiveVideoSettings.defaultAspectRatioId
        } ?: AspectRatioMode.RATIO_9_16
        _uiState.update {
            it.copy(
                appSettings = loadedSettings.copy(videoSettings = effectiveVideoSettings),
                exportResolution = initRes,
                exportFps = initFps,
                exportBitratePreset = initBitratePreset,
                exportBitrateBps = computeTargetExportBitrateBps(initRes, initFps, initBitratePreset),
                aspectRatioMode = if (effectiveVideoSettings.defaultAspectRatioId >= 0) initAspectMode else it.aspectRatioMode
            )
        }

        thermalMonitor.start()
        perfExecutor.scheduleWithFixedDelay({
            try {
                val nowMs = SystemClock.uptimeMillis()
                val currentLate = PreviewRenderer.activeLateFrames()
                val currentRendered = PreviewRenderer.activeRenderedFrames()
                val dLate = (currentLate - lastLateFrames).coerceAtLeast(0L)
                val dRendered = (currentRendered - lastRenderedFrames).coerceAtLeast(0L)
                lastLateFrames = currentLate
                lastRenderedFrames = currentRendered

                val glLatePct = if (dRendered >= 12L) (dLate.toFloat() / dRendered.toFloat()) * 100f else 0f
                val budgetTracker = PreviewRenderer.activeFrameBudgetTracker()
                val trackerLatePct = if (budgetTracker != null && budgetTracker.sampleCount >= 12) {
                    budgetTracker.overBudgetPct
                } else {
                    0f
                }
                val budgetPressure = budgetTracker?.pressureState
                    ?: com.flowcut.app.engine.perf.FrameBudgetPressure.CALM
                val uiJankPct = UiPerfMonitor.sampleWindowJankPct()
                val latePct = maxOf(glLatePct, trackerLatePct, uiJankPct)
                val level = qualityGovernor.update(
                    nowMs = nowMs,
                    moderate = thermalMonitor.isModerate,
                    severe = thermalMonitor.isSevere,
                    headroom = thermalMonitor.headroom,
                    lateFramePct = latePct,
                    memLow = isMemoryPressureActive.get(),
                    budgetPressure = budgetPressure
                )

                val targetFps = com.flowcut.app.engine.perf.PreviewAdaptivePolicy.resolveGovernorPipUpdateFps(
                    tier = qualityBudget.tier,
                    baseBudgetFps = qualityBudget.pipUpdateFps,
                    governorLevel = level
                )
                OverlayTextureCache.defaultPipUpdateFps = targetFps
                OverlayTextureCache.updateGovernorLevel(level)

                val liveThumbProfile = ThumbnailCapabilityPolicy.resolve(
                    matrix = DeviceCapabilityStore.currentMatrix(),
                    governorLevel = level,
                    isThermalThrottling = thermalMonitor.isModerate || thermalMonitor.isSevere,
                    isMemoryLow = isMemoryPressureActive.get()
                )
                if (liveThumbProfile != ThumbnailService.activeProfile) {
                    ThumbnailService.applyGlobalProfile(liveThumbProfile)
                }

                if (level != Level.FULL) {
                    OverlayTextureCache.pruneDefaultCache()
                    ThumbnailService.trimActiveMemory(liveThumbProfile.maxMemEntries)
                    PipThumbLoader.trimActiveMemory(liveThumbProfile.pipThumbMaxEntries / 2)
                }
            } catch (_: Throwable) {}
        }, 2, 3, TimeUnit.SECONDS)

        loadInitialProject()
        viewModelScope.launch {
            ExportCoordinator.state.collect { state ->
                when (state) {
                    is ExportState.Exporting -> {
                        OverlayTextureCache.suspendDefaultVideoDecoders()
                        ThumbnailService.pauseActiveProcessing("export")
                        _uiState.update {
                            it.copy(
                                exportState = state,
                                exportFallbackNotice = null,
                                currentScreen = if (it.currentScreen == AppScreen.HOME) it.currentScreen else AppScreen.EXPORT
                            )
                        }
                    }
                    is ExportState.Paused -> {
                        ThumbnailService.resumeActiveProcessing("export")
                        _uiState.update {
                            it.copy(
                                exportState = state,
                                exportFallbackNotice = null,
                                exportPhaseLabel = "Export paused",
                                exportEtaLabel = null,
                                currentScreen = if (it.currentScreen == AppScreen.HOME) it.currentScreen else AppScreen.EXPORT
                            )
                        }
                    }
                    is ExportState.Done -> {
                        ThumbnailService.resumeActiveProcessing("export")
                        _uiState.update {
                            it.copy(
                                exportState = ExportState.Done,
                                exportedUri = ExportCoordinator.exportedUri,
                                exportFallbackNotice = null,
                                exportVerifiedSummary = null,
                                exportPhaseLabel = null,
                                exportEtaLabel = null
                            )
                        }
                    }
                    is ExportState.Failed -> {
                        ThumbnailService.resumeActiveProcessing("export")
                        _uiState.update {
                            it.copy(
                                exportState = ExportState.Failed,
                                exportErrorMessage = ExportCoordinator.errorMessage ?: "Couldn't export this video. Please try again.",
                                exportVerifiedSummary = null,
                                exportPhaseLabel = null,
                                exportEtaLabel = null
                            )
                        }
                    }
                    is ExportState.Ready -> {
                        ThumbnailService.resumeActiveProcessing("export")
                    }
                }
            }
        }
        viewModelScope.launch {
            ExportCoordinator.progressSnapshot.collect { snap ->
                _uiState.update { state ->
                    if (state.exportState is ExportState.Exporting || state.exportState is ExportState.Paused) {
                        state.copy(
                            exportPhaseLabel = snap?.phaseLabel,
                            exportEtaLabel = snap?.formattedEta()
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun initPreviewEngine(engine: PreviewEngine) {
        previewEngine = engine
        engine.timeline = timeline
    }

    fun buildFullProjectDraft(): FullProjectDraft {
        val currProject = _uiState.value.project
        val timeMapsDraft = clipTimeMaps.mapValues { it.value.toDraft() }
        val transformsDraft = clipTransforms.mapValues { it.value.toDraft() }
        val colorAdjustsDraft = clipColorAdjusts.mapValues { it.value.toDraft() }
        val backgroundsDraft = clipBackgrounds.mapValues { it.value.toDraft() }
        val chromaKeysDraft = clipChromaKeys.mapValues { it.value.toDraft() }
        val animationsDraft = clipAnimations.mapValues { it.value.toDraft() }
        val filterStatesDraft = currProject.clips.associate { it.id to it.renderParams.filter.toDraft() }
        val junctionsDraft = mutableMapOf<Int, JunctionTransitionDraft>()
        val maxJunctions = maxOf(0, currProject.clips.size - 1)
        for (i in 0 until maxJunctions) {
            val mode = getJunctionTransitionMode(i)
            val dur = currProject.transitions.getOrNull(i)?.durationMs ?: 0L
            junctionsDraft[i] = JunctionTransitionDraft(styleMode = mode, durationMs = dur)
        }
        val layersDraft = _layerItems.map { it.toDraft() }

        val state = _uiState.value
        return FullProjectDraft(
            version = 2,
            draftId = state.activeDraftId ?: "",
            title = state.activeProjectTitle,
            updatedAtMs = System.currentTimeMillis(),
            project = currProject,
            aspectRatioModeName = state.aspectRatioMode.name,
            isMainTrackMuted = state.isMainTrackMuted,
            coverTimeUs = state.coverTimeUs,
            customCoverPath = state.customCoverPath,
            canvasBgMode = state.canvasBgMode,
            canvasBlurLevel = state.canvasBlurLevel,
            canvasColorArgb = state.canvasColorArgb,
            canvasGradientId = state.canvasGradientId,
            clipTimeMaps = timeMapsDraft,
            clipVolumes = HashMap(clipVolumes),
            savedPreMuteVolumes = HashMap(savedPreMuteVolumes),
            clipTransforms = transformsDraft,
            clipColorAdjusts = colorAdjustsDraft,
            clipBackgrounds = backgroundsDraft,
            clipChromaKeys = chromaKeysDraft,
            clipAnimations = animationsDraft,
            clipFilterStates = filterStatesDraft,
            junctionTransitions = junctionsDraft,
            layerItems = layersDraft
        )
    }

    fun scheduleAutoSave() {
        if (isNewerProjectBlocked) return
        if (!_uiState.value.appSettings.videoSettings.autoSaveEnabled) return
        autoSaveJob?.cancel()
        autoSaveJob = viewModelScope.launch {
            delay(500L)
            persistActiveDraftNow()
        }
    }

    // ---- Gallery Navigation Actions ----

    fun openGallery(mode: GalleryMode = GalleryMode.NEW_PROJECT) {
        if (_uiState.value.isPlaying) {
            playPause()
        }
        _uiState.update {
            it.copy(
                galleryMode = mode,
                currentScreen = AppScreen.GALLERY
            )
        }
    }

    fun closeGallery() {
        val state = _uiState.value
        val target = if (state.galleryMode == GalleryMode.APPEND_TO_EDITOR && state.project.clips.isNotEmpty()) {
            AppScreen.EDITOR
        } else {
            AppScreen.HOME
        }
        _uiState.update { it.copy(currentScreen = target) }
    }

    // ---- App Settings Actions ----

    fun openSettings() {
        navigateTo(AppScreen.SETTINGS)
    }

    fun closeSettings() {
        navigateTo(AppScreen.HOME)
    }

    fun updateAppLanguage(language: AppLanguage) {
        settingsStore.saveLanguage(language)
        _uiState.update { st ->
            st.copy(appSettings = st.appSettings.copy(language = language))
        }
    }

    fun updateVideoSettings(videoSettings: VideoSettings) {
        settingsStore.saveVideoSettings(videoSettings, isCustom = true)
        val matchedAspect = AspectRatioMode.entries.firstOrNull { it.id == videoSettings.defaultAspectRatioId }
        _uiState.update { st ->
            st.copy(
                appSettings = st.appSettings.copy(
                    videoSettings = videoSettings,
                    hasCustomVideoDefaults = true
                ),
                exportResolution = videoSettings.defaultResolution,
                exportFps = videoSettings.defaultFps,
                exportBitratePreset = videoSettings.defaultBitratePreset,
                exportBitrateBps = computeTargetExportBitrateBps(
                    videoSettings.defaultResolution,
                    videoSettings.defaultFps,
                    videoSettings.defaultBitratePreset
                ),
                aspectRatioMode = if (matchedAspect != null && videoSettings.defaultAspectRatioId >= 0 && st.project.clips.isEmpty()) {
                    matchedAspect
                } else {
                    st.aspectRatioMode
                }
            )
        }
    }

    fun resetVideoSettings() {
        val recommended = VideoSettings(
            defaultResolution = qualityBudget.recommendedExportResolution,
            defaultFps = qualityBudget.recommendedExportFps,
            defaultBitratePreset = 1,
            defaultAspectRatioId = -1,
            autoSaveEnabled = true,
            keepScreenOnPreview = true
        )
        settingsStore.saveVideoSettings(recommended, isCustom = false)
        _uiState.update { st ->
            st.copy(
                appSettings = st.appSettings.copy(
                    videoSettings = recommended,
                    hasCustomVideoDefaults = false
                ),
                exportResolution = recommended.defaultResolution,
                exportFps = recommended.defaultFps,
                exportBitratePreset = recommended.defaultBitratePreset,
                exportBitrateBps = computeTargetExportBitrateBps(
                    recommended.defaultResolution,
                    recommended.defaultFps,
                    recommended.defaultBitratePreset
                )
            )
        }
    }

    fun submitFeedback(
        category: FeedbackCategory,
        rating: Int,
        message: String,
        email: String,
        includeDeviceInfo: Boolean
    ) {
        val entry = FeedbackEntry(
            id = UUID.randomUUID().toString(),
            categoryName = category.label,
            rating = rating.coerceIn(1, 5),
            message = message.trim(),
            email = email.trim(),
            includeDeviceInfo = includeDeviceInfo,
            timestampMs = System.currentTimeMillis()
        )
        _uiState.update { st ->
            val updated = listOf(entry) + st.appSettings.feedbackHistory
            settingsStore.saveFeedbackHistory(updated)
            st.copy(appSettings = st.appSettings.copy(feedbackHistory = updated.take(20)))
        }
    }

    fun deleteFeedbackEntry(entryId: String) {
        _uiState.update { st ->
            val updated = st.appSettings.feedbackHistory.filterNot { it.id == entryId }
            settingsStore.saveFeedbackHistory(updated)
            st.copy(appSettings = st.appSettings.copy(feedbackHistory = updated))
        }
    }

    fun calculateCacheSizeBytes(): Long = settingsStore.calculateCacheSizeBytes()

    fun clearAppCache(): Long = settingsStore.clearCache()

    private suspend fun persistActiveDraftNow() {
        if (isNewerProjectBlocked) return
        val draft = buildFullProjectDraft()
        if (draft.project.clips.isEmpty() && draft.draftId.isBlank()) return
        val savedSummary = projectStore.saveDraft(draft)
        val refreshedList = projectStore.listDrafts()
        _uiState.update {
            it.copy(
                activeDraftId = savedSummary.id,
                activeProjectTitle = savedSummary.title,
                savedDrafts = refreshedList
            )
        }
    }

    private fun copyClipRenderAndAudioMetadata(
        fromClipId: String,
        toClipId: String,
        overrideVolume: Float? = null
    ) {
        val origVol = clipVolumes[fromClipId] ?: 1.0f
        val targetVol = overrideVolume ?: origVol
        clipVolumes[fromClipId] = origVol
        clipVolumes[toClipId] = targetVol
        if (overrideVolume == null) {
            savedPreMuteVolumes[fromClipId]?.let { savedPreMuteVolumes[toClipId] = it }
        }

        val origTransform = clipTransforms[fromClipId] ?: ClipTransform.DEFAULT
        clipTransforms[fromClipId] = origTransform
        clipTransforms[toClipId] = origTransform.copy()

        val origAdjust = clipColorAdjusts[fromClipId] ?: ClipColorAdjust.DEFAULT
        clipColorAdjusts[fromClipId] = origAdjust
        clipColorAdjusts[toClipId] = origAdjust

        val origBg = clipBackgrounds[fromClipId] ?: ClipBackground.DEFAULT
        clipBackgrounds[fromClipId] = origBg
        clipBackgrounds[toClipId] = origBg

        val origChroma = clipChromaKeys[fromClipId] ?: ClipChromaKey.DEFAULT
        clipChromaKeys[fromClipId] = origChroma
        clipChromaKeys[toClipId] = origChroma

        val origAnim = clipAnimations[fromClipId] ?: ClipAnimation.DEFAULT
        if (origAnim.isActive) {
            clipAnimations[fromClipId] = origAnim
            clipAnimations[toClipId] = origAnim
        } else {
            clipAnimations.remove(toClipId)
        }

        RenderStateStore.setClipVolume(fromClipId, origVol)
        RenderStateStore.setClipTransform(fromClipId, origTransform)
        RenderStateStore.setClipColorAdjust(fromClipId, origAdjust)
        RenderStateStore.setClipBackground(fromClipId, origBg)
        RenderStateStore.setClipChromaKey(fromClipId, origChroma)
        RenderStateStore.setClipAnimation(fromClipId, origAnim)
        RenderStateStore.copyClipMetadata(fromClipId, toClipId, overrideVolume)
    }

    private fun syncAllRenderAndAudioState(
        project: Project,
        aspectRatioMode: AspectRatioMode,
        mainTrackMuted: Boolean
    ) {
        val items = _layerItems.toList()
        val plan = CompiledLayerPlan.compile(items)
        RenderStateStore.syncAll(
            transforms = clipTransforms,
            colorAdjusts = clipColorAdjusts,
            backgrounds = clipBackgrounds,
            junctionTransitions = junctionTransitionModes,
            volumes = clipVolumes,
            mainTrackMuted = mainTrackMuted,
            layerPlan = plan,
            aspectRatioMode = aspectRatioMode,
            firstClip = project.clips.firstOrNull(),
            chromaKeys = clipChromaKeys,
            animations = clipAnimations
        )
        val audioOverlays = items.filter { it.type == LayerType.AUDIO || (it.type == LayerType.VIDEO && it.volume > 0.001f) }
        ClipAudioContributor.syncAudioOverlays(audioOverlays)
    }

    private fun applyLoadedDraft(
        draft: FullProjectDraft,
        summaries: List<ProjectDraftSummary>,
        navigateToEditor: Boolean = false
    ) {
        val rawLoaded = draft.project
        // Backward-compat: migrate legacy draft.clipFilterStates into clip.renderParams.filter if needed
        val loaded = if (draft.clipFilterStates.isNotEmpty()) {
            val updatedClips = rawLoaded.clips.map { clip ->
                if (clip.renderParams.filter == com.flowcut.app.core.model.ClipFilterParams.DEFAULT) {
                    val legacyFilter = draft.clipFilterStates[clip.id]?.toDomain()
                    if (legacyFilter != null) {
                        clip.copy(renderParams = clip.renderParams.copy(filter = legacyFilter))
                    } else clip
                } else clip
            }
            rawLoaded.copy(clips = updatedClips)
        } else rawLoaded

        undoHistory.clear()
        clipNaturalDurations.clear()
        for (clip in loaded.clips) {
            val cached = pathNaturalDurationsCache[clip.path]
            clipNaturalDurations[clip.id] = cached ?: msToUs(clip.durationMs)
        }
        hydrateProjectNaturalDurationsAsync(loaded.clips)

        // Restore TimeMaps
        clipTimeMaps.clear()
        for ((clipId, tmDraft) in draft.clipTimeMaps) {
            clipTimeMaps[clipId] = tmDraft.toDomain()
        }
        for (clip in loaded.clips) {
            if (clip.isStill && clipTimeMaps[clip.id]?.speedNum != 0) {
                clipTimeMaps[clip.id] = TimeMap(0L, 0L, speedNum = 0, speedDen = 100)
            }
        }

        // Restore Volumes & Mute State
        clipVolumes.clear()
        clipVolumes.putAll(draft.clipVolumes)
        savedPreMuteVolumes.clear()
        savedPreMuteVolumes.putAll(draft.savedPreMuteVolumes)

        // Restore Transforms, Color Adjusts, Backgrounds
        clipTransforms.clear()
        clipTransforms.putAll(draft.clipTransforms.mapValues { it.value.toDomain() })

        clipColorAdjusts.clear()
        clipColorAdjusts.putAll(draft.clipColorAdjusts.mapValues { it.value.toDomain() })

        clipBackgrounds.clear()
        clipBackgrounds.putAll(draft.clipBackgrounds.mapValues { it.value.toDomain() })

        clipChromaKeys.clear()
        clipChromaKeys.putAll(draft.clipChromaKeys.mapValues { it.value.toDomain() })

        clipAnimations.clear()
        clipAnimations.putAll(draft.clipAnimations.mapValues { it.value.toDomain() })

        // Restore Junction Transitions
        junctionTransitionModes.clear()
        for ((idx, transDraft) in draft.junctionTransitions) {
            if (transDraft.styleMode > 0) {
                junctionTransitionModes[idx] = transDraft.styleMode
            }
        }

        // Restore Aspect Ratio
        val restoredAspectMode = AspectRatioMode.entries.firstOrNull { it.name == draft.aspectRatioModeName }
            ?: AspectRatioMode.RATIO_9_16
        preSheetAspectRatioMode = restoredAspectMode
        isAspectRatioUserLocked = loaded.clips.isNotEmpty()

        // Restore Overlays
        _layerItems.clear()
        for (itemDraft in draft.layerItems) {
            _layerItems.add(itemDraft.toDomain())
        }
        val sanitizedLoaded = enforceTransitionEligibility(loaded)
        syncAllRenderAndAudioState(
            project = sanitizedLoaded,
            aspectRatioMode = restoredAspectMode,
            mainTrackMuted = draft.isMainTrackMuted
        )
        warmProxiesForVideoLayers()

        val resolvedDraftId = draft.draftId.takeIf { it.isNotBlank() }
        val resolvedTitle = draft.title.trim().ifEmpty {
            summaries.firstOrNull { it.id == resolvedDraftId }?.title ?: "Project 1"
        }

        _uiState.update {
            it.copy(
                currentScreen = if (navigateToEditor) AppScreen.EDITOR else it.currentScreen,
                activeDraftId = resolvedDraftId,
                activeProjectTitle = resolvedTitle,
                savedDrafts = summaries,
                project = sanitizedLoaded,
                currentMs = 0L,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE,
                canUndo = undoHistory.canUndo,
                canRedo = undoHistory.canRedo,
                isMainTrackMuted = draft.isMainTrackMuted,
                coverTimeUs = draft.coverTimeUs,
                customCoverPath = draft.customCoverPath,
                aspectRatioMode = restoredAspectMode,
                canvasBgMode = draft.canvasBgMode,
                canvasBlurLevel = draft.canvasBlurLevel,
                canvasColorArgb = draft.canvasColorArgb,
                canvasGradientId = draft.canvasGradientId
            )
        }
        previewEngine?.let { engine ->
            engine.timeline = ProgramTimeline(sanitizedLoaded)
            engine.seekTo(0L)
        }
        if (sanitizedLoaded.clips.isNotEmpty()) {
            val activePaths = sanitizedLoaded.clips.mapTo(HashSet(sanitizedLoaded.clips.size)) { it.path }
            ThumbnailService.activeInstance?.prunePendingForPathsNotIn(activePaths)
            scheduleBackgroundThumbnailsForClips(
                clips = sanitizedLoaded.clips,
                timelineStartOffsetUs = 0L,
                priorityPlayheadUs = 0L
            )
        }
    }

    private fun clearInMemoryProjectState() {
        clearOverlayDragAnchors()
        pendingOverlayUndoSnapshot = null
        undoHistory.clear()
        clipTimeMaps.clear()
        clipNaturalDurations.clear()
        clipVolumes.clear()
        savedPreMuteVolumes.clear()
        clipTransforms.clear()
        clipColorAdjusts.clear()
        clipBackgrounds.clear()
        clipChromaKeys.clear()
        clipAnimations.clear()
        pendingChromaKeyUndoSnapshot = null
        pendingAnimationUndoSnapshot = null
        _layerItems.clear()
        preSheetAspectRatioMode = AspectRatioMode.RATIO_9_16
        isAspectRatioUserLocked = false
        junctionTransitionModes.clear()
        preSheetTransitions = null
        preSheetJunctionModes = null
        RenderStateStore.resetAll()
        syncLayerPlan()
    }

    private fun loadInitialProject() {
        viewModelScope.launch {
            try {
                val summaries = projectStore.listDrafts()
                val draft = projectStore.loadFull()
                projectStore.cleanupOrphanClipsAcrossAllDrafts(
                    extraActiveProject = draft.project,
                    extraActiveDraft = draft
                )
                applyLoadedDraft(draft = draft, summaries = summaries, navigateToEditor = false)
            } catch (e: NewerProjectException) {
                isNewerProjectBlocked = true
                showToast("Project was created with a newer version of FlowCut")
            }
        }
    }

    private fun enforceTransitionEligibility(project: Project): Project {
        val sanitizedTransitions = project.transitions.toMutableList()
        val modesBefore = HashMap(junctionTransitionModes)
        val changed = sanitizeTransitionsForClipDurations(
            clips = project.clips,
            transitions = sanitizedTransitions,
            junctionModes = junctionTransitionModes
        )
        if (modesBefore != junctionTransitionModes) {
            PreviewRenderer.syncJunctionTransitions(junctionTransitionModes)
        }
        return if (changed) project.copy(transitions = sanitizedTransitions) else project
    }

    private fun updateProject(
        newProject: Project,
        recordUndo: Boolean = true,
        scheduleSave: Boolean = true
    ) {
        if (recordUndo) {
            pushUndoState(projectSnapshot = _uiState.value.project)
        }
        val sanitizedProject = enforceTransitionEligibility(newProject)
        val newTimeline = ProgramTimeline(sanitizedProject)
        val clampedMs = _uiState.value.currentMs.coerceIn(0L, maxOf(0L, newTimeline.total))

        _uiState.update { state ->
            val activeJ = state.selectedJunctionIndex
            val keepJunction = activeJ != null && isJunctionTransitionEligible(sanitizedProject.clips, activeJ)
            state.copy(
                project = sanitizedProject,
                projectRevision = state.projectRevision + 1L,
                currentMs = clampedMs,
                selectedJunctionIndex = if (keepJunction) activeJ else null,
                durationSheetVisible = if (keepJunction) state.durationSheetVisible else false,
                canUndo = undoHistory.canUndo,
                canRedo = undoHistory.canRedo
            )
        }

        previewEngine?.let { engine ->
            engine.timeline = newTimeline
            engine.seekTo(clampedMs)
        }

        if (scheduleSave) {
            // Debounced 500ms auto-save
            scheduleAutoSave()
        }
    }

    fun onPlayheadUpdate(newMs: Long) {
        _uiState.update { it.copy(currentMs = newMs) }
    }

    fun onPlaybackStateChange(isPlaying: Boolean) {
        _uiState.update { it.copy(isPlaying = isPlaying) }
    }

    fun playPause() {
        val engine = if (com.flowcut.app.engine.nativeengine.NativeEngineConfig.USE_NATIVE_ENGINE) null else previewEngine
        if (engine != null) {
            if (engine.isPlaying) {
                engine.pause()
            } else {
                engine.play()
            }
        } else {
            _uiState.update { it.copy(isPlaying = !it.isPlaying) }
        }
    }

    fun pause() {
        val engine = if (com.flowcut.app.engine.nativeengine.NativeEngineConfig.USE_NATIVE_ENGINE) null else previewEngine
        if (engine != null) {
            if (engine.isPlaying) {
                engine.pause()
            }
        } else {
            _uiState.update { it.copy(isPlaying = false) }
        }
    }

    private var preciseSeekJob: Job? = null

    fun scrubTo(ms: Long) {
        val engine = if (com.flowcut.app.engine.nativeengine.NativeEngineConfig.USE_NATIVE_ENGINE) null else previewEngine
        if (engine != null) {
            if (engine.isPlaying) {
                engine.pause()
            }
            _uiState.update { it.copy(currentMs = ms) }
            engine.seekTo(ms, fastScrub = true)

            // Debounce precise seek by 120ms (Section 19.8)
            preciseSeekJob?.cancel()
            preciseSeekJob = viewModelScope.launch {
                delay(120L)
                engine.seekTo(ms, fastScrub = false)
            }
        } else {
            _uiState.update { it.copy(currentMs = ms, isPlaying = false) }
        }
    }

    fun seekTo(ms: Long) {
        val engine = if (com.flowcut.app.engine.nativeengine.NativeEngineConfig.USE_NATIVE_ENGINE) null else previewEngine
        if (engine != null) {
            if (engine.isPlaying) {
                engine.pause()
            }
            engine.seekTo(ms)
            _uiState.update { it.copy(currentMs = ms) }
        } else {
            _uiState.update { it.copy(currentMs = ms, isPlaying = false) }
        }
    }

    fun selectClip(index: Int) {
        _uiState.update {
            it.copy(
                selectedClipIndex = index,
                selectedJunctionIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE
            )
        }
    }

    fun deselectAll() {
        _uiState.update {
            it.copy(
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE
            )
        }
    }

    fun deleteClip(index: Int) {
        val currentProject = _uiState.value.project
        if (index !in currentProject.clips.indices) return
        // Capture undo snapshot BEFORE deleting per-clip metadata so Undo restores all settings
        pushUndoState(projectSnapshot = currentProject)
        val deletedId = currentProject.clips[index].id
        clipTimeMaps.remove(deletedId)
        clipNaturalDurations.remove(deletedId)
        clipVolumes.remove(deletedId)
        savedPreMuteVolumes.remove(deletedId)
        clipTransforms.remove(deletedId)
        clipColorAdjusts.remove(deletedId)
        clipBackgrounds.remove(deletedId)
        clipChromaKeys.remove(deletedId)
        clipAnimations.remove(deletedId)
        RenderStateStore.removeClipMetadata(deletedId)
        val newProject = ProgramTimeline.deleteClip(currentProject, index)
        val shiftedModes = shiftJunctionModesOnDeleteClip(junctionTransitionModes, index, currentProject.clips.size)
        junctionTransitionModes.clear()
        junctionTransitionModes.putAll(shiftedModes)
        PreviewRenderer.syncJunctionTransitions(junctionTransitionModes)
        val isAllMuted = newProject.clips.isNotEmpty() && newProject.clips.all { (clipVolumes[it.id] ?: 1.0f) <= 0.0001f }
        RenderStateStore.isMainTrackMuted = isAllMuted
        reconcileLayerItemsToProject(newProject)
        updateProject(newProject, recordUndo = false)
        val nextSelectedClipIndex = resolveSelectionIndexAfterClipDelete(
            deletedIndex = index,
            remainingClipCount = newProject.clips.size
        )
        val newTotalMs = getSnapshot().totalMs.coerceAtLeast(0L)
        _uiState.update {
            it.copy(
                selectedClipIndex = nextSelectedClipIndex,
                selectedJunctionIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE,
                isMainTrackMuted = isAllMuted,
                currentMs = it.currentMs.coerceIn(0L, newTotalMs)
            )
        }
    }

    fun navigateTo(screen: AppScreen) {
        if (screen == AppScreen.HOME && _uiState.value.currentScreen == AppScreen.EDITOR) {
            autoSaveJob?.cancel()
            viewModelScope.launch {
                persistActiveDraftNow()
            }
        }
        _uiState.update { it.copy(currentScreen = screen) }
    }

    fun saveDraftAndExitToHome() {
        autoSaveJob?.cancel()
        pause()
        viewModelScope.launch {
            try {
                persistActiveDraftNow()
            } finally {
                _uiState.update { it.copy(currentScreen = AppScreen.HOME) }
            }
        }
    }

    fun openDraft(draftId: String) {
        if (isNewerProjectBlocked) {
            showToast("Project was created with a newer version of FlowCut")
            return
        }
        val state = _uiState.value
        if (state.activeDraftId == draftId && state.project.clips.isNotEmpty()) {
            openExistingProject()
            return
        }
        viewModelScope.launch {
            try {
                // Persist current active draft before switching
                if (state.project.clips.isNotEmpty() && state.activeDraftId != null && state.activeDraftId != draftId) {
                    persistActiveDraftNow()
                }
                val loaded = projectStore.loadDraft(draftId)
                val summaries = projectStore.listDrafts()
                if (loaded != null) {
                    applyLoadedDraft(draft = loaded, summaries = summaries, navigateToEditor = true)
                } else {
                    _uiState.update { it.copy(savedDrafts = summaries) }
                    showToast("Draft could not be opened")
                }
            } catch (e: NewerProjectException) {
                isNewerProjectBlocked = true
                showToast("Project was created with a newer version of FlowCut")
            }
        }
    }

    fun renameDraft(draftId: String, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            val updated = projectStore.renameDraft(draftId, clean)
            _uiState.update { state ->
                state.copy(
                    savedDrafts = updated,
                    activeProjectTitle = if (state.activeDraftId == draftId) clean else state.activeProjectTitle
                )
            }
        }
    }

    fun renameActiveProject(newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        val activeId = _uiState.value.activeDraftId
        if (activeId != null) {
            renameDraft(activeId, clean)
        } else {
            _uiState.update { it.copy(activeProjectTitle = clean) }
            scheduleAutoSave()
        }
    }

    fun duplicateDraft(draftId: String) {
        viewModelScope.launch {
            val res = projectStore.duplicateDraft(draftId)
            if (res != null) {
                _uiState.update { it.copy(savedDrafts = res.second) }
                showToast("Draft duplicated")
            }
        }
    }

    fun deleteDraft(draftId: String) {
        deleteDrafts(listOf(draftId))
    }

    fun deleteDrafts(draftIds: Collection<String>) {
        val ids = draftIds.filter { it.isNotBlank() }.toSet()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val includesFallbackCurrent = "__current__" in ids
            val persistedIds = ids.filterNot { it == "__current__" }.toSet()
            val activeId = _uiState.value.activeDraftId
            val wasActiveDeleted = includesFallbackCurrent || (activeId != null && activeId in persistedIds)
            val remaining = if (persistedIds.isNotEmpty()) {
                projectStore.deleteDrafts(persistedIds)
            } else {
                projectStore.listDrafts()
            }
            if (wasActiveDeleted) {
                val nextId = remaining.firstOrNull()?.id
                val nextDraft = if (nextId != null) projectStore.loadDraft(nextId) else null
                if (nextDraft != null) {
                    applyLoadedDraft(draft = nextDraft, summaries = remaining, navigateToEditor = false)
                } else {
                    clearInMemoryProjectState()
                    _uiState.update {
                        it.copy(
                            activeDraftId = null,
                            activeProjectTitle = DraftLibraryUtils.generateNextDefaultTitle(emptyList()),
                            savedDrafts = remaining,
                            project = Project(),
                            currentMs = 0L,
                            selectedClipIndex = null,
                            selectedJunctionIndex = null,
                            selectedOverlayId = null,
                            focusMode = TimelineFocusState.S0_NONE,
                            canUndo = false,
                            canRedo = false,
                            coverTimeUs = 0L,
                            customCoverPath = null
                        )
                    }
                }
            } else {
                _uiState.update { it.copy(savedDrafts = remaining) }
            }
            val toastText = if (ids.size == 1) "Draft deleted" else "${ids.size} drafts deleted"
            showToast(toastText)
        }
    }

    fun openExistingProject() {
        if (isNewerProjectBlocked) {
            showToast("Project was created with a newer version of FlowCut")
            return
        }
        val state = _uiState.value
        if (state.project.clips.isNotEmpty()) {
            isAspectRatioUserLocked = true
        }
        syncAllRenderAndAudioState(
            project = state.project,
            aspectRatioMode = state.aspectRatioMode,
            mainTrackMuted = state.isMainTrackMuted
        )
        warmProxiesForVideoLayers()
        _uiState.update { it.copy(currentScreen = AppScreen.EDITOR) }
        previewEngine?.seekTo(state.currentMs)
    }

    private fun warmProxiesForVideoLayers() {
        if (!com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy.shouldScheduleLegacyPipProxy(
                com.flowcut.app.engine.nativeengine.NativeEngineConfig.isNativeEngineActive()
            )
        ) {
            return
        }
        val videoLayers = _layerItems.filter { it.type == LayerType.VIDEO && it.mediaPath.isNotEmpty() }
        if (videoLayers.isEmpty()) return
        val totalVideoPips = videoLayers.size
        val hwExhausted = OverlayTextureCache.liveHardwareBudgetCap.get() <
            OverlayTextureCache.defaultPlaybackProfile.maxHardwareStreamDecoders
        for (item in videoLayers) {
            // Non-blocking off-thread lookup keeps Main Thread free of disk I/O and SHA-256 hashing.
            pipProxyGenerator.warmReadyProxyCache(item.mediaPath)
            val shouldGenerate = qualityBudget.autoProxy ||
                qualityGovernor.currentLevel != Level.FULL ||
                PipDecodePolicy.shouldAutoGenerateProxy(
                    tier = qualityBudget.tier,
                    totalVideoPipCount = totalVideoPips,
                    intrinsicWidth = item.intrinsicWidth,
                    intrinsicHeight = item.intrinsicHeight,
                    hwExhausted = hwExhausted
                )
            if (shouldGenerate) {
                pipProxyGenerator.getOrGenerateProxy(item.mediaPath).invokeOnCompletion {
                    PreviewRenderer.activeInstance?.requestRender()
                    previewEngine?.requestRender()
                }
            }
        }
    }

    fun resetProject(onComplete: () -> Unit = {}) {
        isNewerProjectBlocked = false
        viewModelScope.launch {
            projectStore.clearAll()
            proxyStore.clearAll()
            if (pipProxyGeneratorCreated) {
                pipProxyGenerator.cancelAll()
            }
            undoHistory.clear()
            clipTimeMaps.clear()
            clipNaturalDurations.clear()
            clipVolumes.clear()
            savedPreMuteVolumes.clear()
            clipTransforms.clear()
            clipColorAdjusts.clear()
            clipBackgrounds.clear()
            clipChromaKeys.clear()
            clipAnimations.clear()
            pendingChromaKeyUndoSnapshot = null
            pendingAnimationUndoSnapshot = null
            _layerItems.clear()
            preSheetAspectRatioMode = AspectRatioMode.RATIO_9_16
            isAspectRatioUserLocked = false
            junctionTransitionModes.clear()
            preSheetTransitions = null
            preSheetJunctionModes = null
            RenderStateStore.resetAll()
            ClipAudioContributor.releaseSharedOverlayDecoders()
            com.flowcut.app.ui.DraftThumbnailCache.clear()
            syncLayerPlan()
            _uiState.update {
                it.copy(
                    project = Project(),
                    activeDraftId = null,
                    activeProjectTitle = "Project 1",
                    savedDrafts = emptyList(),
                    focusMode = TimelineFocusState.S0_NONE,
                    currentMs = 0L,
                    selectedClipIndex = null,
                    selectedJunctionIndex = null,
                    selectedOverlayId = null,
                    isMainTrackMuted = false,
                    coverTimeUs = 0L,
                    customCoverPath = null,
                    aspectRatioMode = AspectRatioMode.RATIO_9_16,
                    canvasBgMode = 0,
                    canvasBlurLevel = 0.5f,
                    canvasColorArgb = 0xFF000000.toInt(),
                    canvasGradientId = -1,
                    canUndo = false,
                    canRedo = false
                )
            }
            previewEngine?.let { engine ->
                engine.timeline = ProgramTimeline(Project())
                engine.seekTo(0L)
            }
            onComplete()
        }
    }

    private data class ClampedImportResult(
        val clips: List<Clip>,
        val hitCap: Boolean
    )

    private fun clampClipsToRemainingTimeline(
        imported: List<Clip>,
        startingAccumulatedUs: Long
    ): ClampedImportResult {
        val clampedClips = mutableListOf<Clip>()
        var accumulatedUs = startingAccumulatedUs
        var hitCap = false

        for (c in imported) {
            val clipDurUs = msToUs(c.durationMs)
            if (accumulatedUs + clipDurUs <= MAX_TIMELINE_DURATION_US) {
                clampedClips.add(c)
                clipNaturalDurations[c.id] = clipDurUs
                pathNaturalDurationsCache[c.path] = clipDurUs
                if (c.isStill) {
                    clipTimeMaps[c.id] = TimeMap(0L, 0L, speedNum = 0, speedDen = 100)
                }
                accumulatedUs += clipDurUs
            } else {
                val remainingUs = MAX_TIMELINE_DURATION_US - accumulatedUs
                if (remainingUs >= OverlayItem.MIN_DURATION_US) {
                    val clampedDurMs = usToMs(remainingUs)
                    val clampedClip = c.copy(durationMs = clampedDurMs)
                    clampedClips.add(clampedClip)
                    clipNaturalDurations[c.id] = clipDurUs
                    pathNaturalDurationsCache[c.path] = clipDurUs
                    clipTimeMaps[c.id] = if (c.isStill) {
                        TimeMap(0L, 0L, speedNum = 0, speedDen = 100)
                    } else {
                        TimeMap(0L, remainingUs)
                    }
                    accumulatedUs = MAX_TIMELINE_DURATION_US
                }
                hitCap = true
                break
            }
        }
        return ClampedImportResult(clampedClips, hitCap)
    }

    private fun scheduleBackgroundThumbnailsForClips(
        clips: List<Clip>,
        timelineStartOffsetUs: Long = 0L,
        priorityPlayheadUs: Long = msToUs(_uiState.value.currentMs)
    ) {
        if (clips.isEmpty()) return
        val specs = ArrayList<ThumbnailService.ClipSegmentSpec>(clips.size)
        var cursorUs = timelineStartOffsetUs.coerceAtLeast(0L)
        for (clip in clips) {
            val durUs = msToUs(clip.durationMs).coerceAtLeast(0L)
            if (clip.path.isNotEmpty() && durUs > 0L) {
                val tm = clipTimeMaps[clip.id]
                val inUs = tm?.inUs ?: 0L
                val outUs = tm?.outUs ?: durUs
                val speedNum = tm?.speedNum ?: 100
                val speedDen = tm?.speedDen ?: 100
                specs.add(
                    ThumbnailService.ClipSegmentSpec(
                        path = clip.path,
                        durationUs = durUs,
                        sourceInUs = inUs,
                        sourceOutUs = outUs,
                        speedNum = speedNum,
                        speedDen = speedDen,
                        isStill = clip.isStill,
                        timelineStartUs = cursorUs
                    )
                )
            }
            cursorUs += durUs
        }
        if (specs.isNotEmpty()) {
            ThumbnailService.getOrCreateShared(getApplication(), viewModelScope)
                .scheduleImportBatchGeneration(
                    clips = specs,
                    priorityPlayheadUs = priorityPlayheadUs
                )
        }
    }

    private fun scheduleSingleImportedClipThumbnails(
        clip: Clip,
        timeMap: TimeMap?,
        timelineStartOffsetUs: Long = 0L,
        priorityPlayheadUs: Long = timelineStartOffsetUs
    ) {
        val durUs = msToUs(clip.durationMs).coerceAtLeast(0L)
        if (clip.path.isEmpty() || durUs <= 0L) return
        val inUs = timeMap?.inUs ?: 0L
        val outUs = timeMap?.outUs ?: durUs
        val speedNum = timeMap?.speedNum ?: if (clip.isStill) 0 else 100
        val speedDen = timeMap?.speedDen ?: 100
        val spec = ThumbnailService.ClipSegmentSpec(
            path = clip.path,
            durationUs = durUs,
            sourceInUs = inUs,
            sourceOutUs = outUs,
            speedNum = speedNum,
            speedDen = speedDen,
            isStill = clip.isStill,
            timelineStartUs = timelineStartOffsetUs.coerceAtLeast(0L)
        )
        ThumbnailService.getOrCreateShared(getApplication(), viewModelScope)
            .scheduleImportBatchGeneration(
                clips = listOf(spec),
                priorityPlayheadUs = priorityPlayheadUs
            )
    }

    private suspend fun commitNewImportedProject(clampedClips: List<Clip>) {
        val existingSummaries = withContext(Dispatchers.IO) {
            projectStore.listDrafts()
        }
        val newDraftId = UUID.randomUUID().toString()
        val newTitle = DraftLibraryUtils.generateNextDefaultTitle(existingSummaries.map { it.title })
        val firstClip = clampedClips.first()
        val autoMode = findMatchingAspectRatioMode(firstClip.displayWidth, firstClip.displayHeight)
        val newProject = ProgramTimeline.addClips(Project(), clampedClips)

        preSheetAspectRatioMode = autoMode
        val effective = resolveEffectiveAspect(autoMode)
        PreviewRenderer.setAspectRatioMode(autoMode, firstClip)
        PreviewRenderer.setCanvasAspectRatio(effective)
        updateProject(newProject, recordUndo = false)
        val activePaths = clampedClips.mapTo(HashSet(clampedClips.size)) { it.path }
        ThumbnailService.activeInstance?.prunePendingForPathsNotIn(activePaths)
        scheduleBackgroundThumbnailsForClips(clampedClips, timelineStartOffsetUs = 0L, priorityPlayheadUs = 0L)

        // Atomically dismiss the blocking import dialog and navigate into EditorScreen
        _uiState.update {
            it.copy(
                activeDraftId = newDraftId,
                activeProjectTitle = newTitle,
                preEditSession = null,
                currentScreen = AppScreen.EDITOR,
                isImporting = false,
                importProgressText = "",
                importProgressFraction = null,
                currentMs = 0L,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE,
                isMainTrackMuted = false,
                coverTimeUs = 0L,
                customCoverPath = null,
                aspectRatioMode = autoMode,
                canvasBgMode = 0,
                canvasBlurLevel = 0.5f,
                canvasColorArgb = 0xFF000000.toInt(),
                canvasGradientId = -1
            )
        }
        previewEngine?.seekTo(0L)
        previewEngine?.requestRender()
        // Persist draft asynchronously off the blocking import dialog path
        viewModelScope.launch {
            try {
                persistActiveDraftNow()
            } catch (_: Throwable) {}
        }
    }

    fun createNewProject(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (activeImportJob?.isActive == true) return
        isNewerProjectBlocked = false
        val urisToProcess = uris.take(MAX_CLIPS)

        activeImportJob = viewModelScope.launch {
            try {
                _uiState.update {
                    it.copy(
                        isImporting = true,
                        importProgressText = "Checking 1/${urisToProcess.size}...",
                        importProgressFraction = 0.02f
                    )
                }

                val candidates = clipImporter.probeUris(
                    uris = urisToProcess,
                    onProgress = { cur, tot ->
                        _uiState.update { it.copy(importProgressText = "Checking $cur/$tot...") }
                    },
                    onError = { message ->
                        showToast(message)
                    },
                    onProgressFraction = { frac ->
                        _uiState.update {
                            it.copy(importProgressFraction = ImportProgressMath.stageProgress(0.02f, 0.15f, frac))
                        }
                    }
                )

                if (candidates.isEmpty()) {
                    return@launch
                }

                if (PreEditSelectionLogic.needsPreEditCanvas(candidates, existingProjectDurationMs = 0L)) {
                    val session = PreEditSelectionLogic.createInitialSession(
                        mode = PreEditImportMode.NEW_PROJECT,
                        candidates = candidates,
                        existingProjectDurationMs = 0L,
                        existingClipCount = 0,
                        maxClipCount = MAX_CLIPS
                    )
                    _uiState.update {
                        it.copy(
                            isImporting = false,
                            importProgressText = "",
                            importProgressFraction = null,
                            preEditSession = session,
                            currentScreen = AppScreen.PRE_EDIT_IMPORT
                        )
                    }
                    return@launch
                }

                // All selected clips are <= 15 minutes and fit within the 15-minute timeline limit: direct import
                if (_uiState.value.project.clips.isNotEmpty()) {
                    autoSaveJob?.cancel()
                    try {
                        persistActiveDraftNow()
                    } catch (_: Throwable) {}
                }

                _uiState.update {
                    it.copy(
                        importProgressText = "Importing 1/${candidates.size}...",
                        importProgressFraction = 0.16f
                    )
                }

                var importThumbCursorUs = 0L
                val imported = clipImporter.importProbedCandidates(
                    candidates = candidates,
                    currentTotalMs = 0L,
                    onProgress = { cur, tot ->
                        _uiState.update { it.copy(importProgressText = "Importing $cur/$tot...") }
                    },
                    onError = { message ->
                        showToast(message)
                    },
                    onProgressFraction = { frac ->
                        _uiState.update {
                            it.copy(importProgressFraction = ImportProgressMath.stageProgress(0.16f, 0.96f, frac))
                        }
                    },
                    onClipReady = { clip, tm ->
                        scheduleSingleImportedClipThumbnails(
                            clip = clip,
                            timeMap = tm,
                            timelineStartOffsetUs = importThumbCursorUs,
                            priorityPlayheadUs = 0L
                        )
                        importThumbCursorUs += msToUs(clip.durationMs).coerceAtLeast(0L)
                    }
                )

                if (imported.isNotEmpty()) {
                    clearInMemoryProjectState()
                    val clamped = clampClipsToRemainingTimeline(imported, startingAccumulatedUs = 0L)
                    if (clamped.hitCap) {
                        showToast("Maximum timeline duration is 15 minutes")
                    }
                    if (clamped.clips.isNotEmpty()) {
                        commitNewImportedProject(clamped.clips)
                    }
                }
            } catch (_: CancellationException) {
                // User cancelled import cleanly
            } catch (e: Throwable) {
                showToast(e.message ?: "Failed to import clips")
            } finally {
                activeImportJob = null
                resetImportUiState()
            }
        }
    }

    fun importClips(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (activeImportJob?.isActive == true) return
        val currentClips = _uiState.value.project.clips
        val wasEmpty = currentClips.isEmpty()
        val currentClipsCount = currentClips.size
        if (currentClipsCount >= MAX_CLIPS) {
            showToast("Maximum clip limit reached ($MAX_CLIPS clips)")
            return
        }

        val currentTotalMs = currentClips.sumOf { it.durationMs }
        val currentTotalUs = msToUs(currentTotalMs)
        if (currentTotalUs >= MAX_TIMELINE_DURATION_US) {
            showToast("Maximum timeline duration is 15 minutes")
            return
        }

        val availableSlots = MAX_CLIPS - currentClipsCount
        val urisToProcess = uris.take(availableSlots)

        activeImportJob = viewModelScope.launch {
            try {
                _uiState.update {
                    it.copy(
                        isImporting = true,
                        importProgressText = "Checking 1/${urisToProcess.size}...",
                        importProgressFraction = 0.02f
                    )
                }

                val candidates = clipImporter.probeUris(
                    uris = urisToProcess,
                    onProgress = { cur, tot ->
                        _uiState.update { it.copy(importProgressText = "Checking $cur/$tot...") }
                    },
                    onError = { message ->
                        showToast(message)
                    },
                    onProgressFraction = { frac ->
                        _uiState.update {
                            it.copy(importProgressFraction = ImportProgressMath.stageProgress(0.02f, 0.15f, frac))
                        }
                    }
                )

                if (candidates.isEmpty()) {
                    return@launch
                }

                if (PreEditSelectionLogic.needsPreEditCanvas(candidates, existingProjectDurationMs = currentTotalMs)) {
                    if (_uiState.value.isPlaying) {
                        playPause()
                    }
                    val session = PreEditSelectionLogic.createInitialSession(
                        mode = PreEditImportMode.APPEND_TO_EDITOR,
                        candidates = candidates,
                        existingProjectDurationMs = currentTotalMs,
                        existingClipCount = currentClipsCount,
                        maxClipCount = MAX_CLIPS
                    )
                    _uiState.update {
                        it.copy(
                            isImporting = false,
                            importProgressText = "",
                            importProgressFraction = null,
                            preEditSession = session,
                            currentScreen = AppScreen.PRE_EDIT_IMPORT
                        )
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        importProgressText = "Importing 1/${candidates.size}...",
                        importProgressFraction = 0.16f
                    )
                }

                var appendThumbCursorUs = msToUs(_uiState.value.project.clips.sumOf { it.durationMs })
                val appendPriorityUs = msToUs(_uiState.value.currentMs)
                val imported = clipImporter.importProbedCandidates(
                    candidates = candidates,
                    currentTotalMs = timeline.total,
                    onProgress = { cur, tot ->
                        _uiState.update { it.copy(importProgressText = "Importing $cur/$tot...") }
                    },
                    onError = { message ->
                        showToast(message)
                    },
                    onProgressFraction = { frac ->
                        _uiState.update {
                            it.copy(importProgressFraction = ImportProgressMath.stageProgress(0.16f, 0.96f, frac))
                        }
                    },
                    onClipReady = { clip, tm ->
                        scheduleSingleImportedClipThumbnails(
                            clip = clip,
                            timeMap = tm,
                            timelineStartOffsetUs = appendThumbCursorUs,
                            priorityPlayheadUs = appendPriorityUs
                        )
                        appendThumbCursorUs += msToUs(clip.durationMs).coerceAtLeast(0L)
                    }
                )

                if (imported.isNotEmpty()) {
                    val startAccUs = msToUs(_uiState.value.project.clips.sumOf { it.durationMs })
                    val clamped = clampClipsToRemainingTimeline(imported, startingAccumulatedUs = startAccUs)
                    if (clamped.hitCap) {
                        showToast("Maximum timeline duration is 15 minutes")
                    }

                    if (clamped.clips.isNotEmpty()) {
                        val newProject = ProgramTimeline.addClips(_uiState.value.project, clamped.clips)
                        updateProject(newProject, recordUndo = true)
                        scheduleBackgroundThumbnailsForClips(
                            clips = clamped.clips,
                            timelineStartOffsetUs = startAccUs
                        )

                        if (wasEmpty && !isAspectRatioUserLocked) {
                            val firstClip = clamped.clips.first()
                            val autoMode = findMatchingAspectRatioMode(firstClip.displayWidth, firstClip.displayHeight)
                            _uiState.update {
                                it.copy(
                                    aspectRatioMode = autoMode,
                                    currentScreen = AppScreen.EDITOR
                                )
                            }
                            preSheetAspectRatioMode = autoMode
                            val effective = resolveEffectiveAspect(autoMode)
                            PreviewRenderer.setAspectRatioMode(autoMode, firstClip)
                            PreviewRenderer.setCanvasAspectRatio(effective)
                            previewEngine?.requestRender()
                        } else if (_uiState.value.currentScreen == AppScreen.GALLERY) {
                            _uiState.update { it.copy(currentScreen = AppScreen.EDITOR) }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // User cancelled import cleanly
            } catch (e: Throwable) {
                showToast(e.message ?: "Failed to import clips")
            } finally {
                activeImportJob = null
                resetImportUiState()
            }
        }
    }

    /**
     * Imports an ordered selection of Videos, Photos, and/or Color canvases from the in-app Gallery Screen.
     * Pure-video selections delegate directly to [createNewProject]/[importClips] to preserve the
     * full long-video Select & Trim Canvas workflow; Photo/Color/Mixed selections process in exact
     * user selection order.
     */
    fun importFromGallery(items: List<GallerySelectionItem>, mode: GalleryMode) {
        if (items.isEmpty()) return
        if (activeImportJob?.isActive == true) return

        val allVideos = items.all { it.kind == GalleryMediaKind.VIDEO && !it.uriString.isNullOrBlank() }
        if (allVideos) {
            val uris = items.mapNotNull { it.uriString?.let(Uri::parse) }
            if (uris.isNotEmpty()) {
                if (mode == GalleryMode.NEW_PROJECT) {
                    createNewProject(uris)
                } else {
                    importClips(uris)
                }
            }
            return
        }

        val currentClips = _uiState.value.project.clips
        val wasEmpty = currentClips.isEmpty()
        val availableSlots = if (mode == GalleryMode.APPEND_TO_EDITOR) {
            val remaining = MAX_CLIPS - currentClips.size
            if (remaining <= 0) {
                showToast("Maximum clip limit reached ($MAX_CLIPS clips)")
                return
            }
            val currentTotalUs = msToUs(currentClips.sumOf { it.durationMs })
            if (currentTotalUs >= MAX_TIMELINE_DURATION_US) {
                showToast("Maximum timeline duration is 15 minutes")
                return
            }
            remaining
        } else {
            MAX_CLIPS
        }

        val itemsToProcess = items.take(availableSlots)
        val hasVideos = itemsToProcess.any { it.kind == GalleryMediaKind.VIDEO }
        isNewerProjectBlocked = false

        activeImportJob = viewModelScope.launch {
            var progressOverlayJob: Job? = null
            try {
                val totalCount = itemsToProcess.size
                if (hasVideos) {
                    _uiState.update {
                        it.copy(
                            isImporting = true,
                            importProgressText = "Preparing 1/$totalCount...",
                            importProgressFraction = 0.03f
                        )
                    }
                } else {
                    // Photos & Colors usually complete in a few milliseconds; defer the modal
                    // spinner briefly so fast imports enter the Editor without loading flash.
                    progressOverlayJob = launch {
                        delay(160L)
                        _uiState.update {
                            it.copy(
                                isImporting = true,
                                importProgressText = "Preparing 1/$totalCount...",
                                importProgressFraction = 0.08f
                            )
                        }
                    }
                }

                if (mode == GalleryMode.NEW_PROJECT && _uiState.value.project.clips.isNotEmpty()) {
                    autoSaveJob?.cancel()
                    try {
                        persistActiveDraftNow()
                    } catch (_: Throwable) {}
                }

                val activeProfile = ThumbnailService.activeProfile
                val photoMaxLongSide = when (activeProfile.tier) {
                    ThumbnailTier.ULTRA_LOW, ThumbnailTier.LOW -> 1080
                    else -> StillClipGenerator.DEFAULT_PHOTO_MAX_LONG_SIDE
                }
                val stillSemaphore = Semaphore(activeProfile.galleryDecodeParallelism.coerceIn(1, 3))
                val videoSemaphore = Semaphore(1)

                val slotResults = arrayOfNulls<List<Clip>>(totalCount)
                val completedCount = AtomicInteger(0)
                val failedMessages = Collections.synchronizedList(mutableListOf<String>())
                var runningVideoTotalMs = if (mode == GalleryMode.APPEND_TO_EDITOR) timeline.total else 0L

                fun reportItemCompleted() {
                    val done = completedCount.incrementAndGet()
                    if (hasVideos || _uiState.value.isImporting) {
                        val nextIdx = (done + 1).coerceAtMost(totalCount)
                        val frac = (0.04f + (done.toFloat() / totalCount.toFloat()) * 0.90f).coerceIn(0.04f, 0.96f)
                        _uiState.update { st ->
                            st.copy(
                                importProgressText = "Preparing $nextIdx/$totalCount...",
                                importProgressFraction = frac
                            )
                        }
                    }
                }

                coroutineScope {
                    itemsToProcess.mapIndexed { index, item ->
                        async(Dispatchers.IO) {
                            when (item.kind) {
                                GalleryMediaKind.COLOR -> {
                                    val preset = item.colorPreset
                                    if (preset != null) {
                                        val clip = stillClipGenerator.generateFromColorPreset(
                                            preset = preset,
                                            isCancelled = { !isActive }
                                        )
                                        if (clip != null) {
                                            slotResults[index] = listOf(clip)
                                        }
                                    }
                                    reportItemCompleted()
                                }

                                GalleryMediaKind.PHOTO -> {
                                    val uriStr = item.uriString
                                    if (!uriStr.isNullOrBlank()) {
                                        val clip = stillSemaphore.withPermit {
                                            stillClipGenerator.generateFromPhoto(
                                                uri = Uri.parse(uriStr),
                                                maxLongSide = photoMaxLongSide,
                                                isCancelled = { !isActive }
                                            )
                                        }
                                        if (clip != null) {
                                            slotResults[index] = listOf(clip)
                                        } else {
                                            failedMessages.add("Could not prepare photo: ${item.displayName}")
                                        }
                                    }
                                    reportItemCompleted()
                                }

                                GalleryMediaKind.VIDEO -> {
                                    val uriStr = item.uriString
                                    if (!uriStr.isNullOrBlank()) {
                                        videoSemaphore.withPermit {
                                            val stepStart = 0.04f + (completedCount.get().toFloat() / totalCount.toFloat()) * 0.90f
                                            val stepEnd = 0.04f + ((completedCount.get() + 1).toFloat() / totalCount.toFloat()) * 0.90f
                                            val candidates = clipImporter.probeUris(
                                                uris = listOf(Uri.parse(uriStr)),
                                                onProgress = { _, _ -> },
                                                onError = { msg -> failedMessages.add(msg) }
                                            )
                                            val candidate = candidates.firstOrNull()
                                            if (candidate != null) {
                                                if (candidate.durationMs > com.flowcut.app.model.MAX_CLIP_MS) {
                                                    failedMessages.add("Videos over 15 minutes must be trimmed separately")
                                                } else {
                                                    val baseOffsetMs = runningVideoTotalMs
                                                    val imported = clipImporter.importProbedCandidates(
                                                        candidates = listOf(candidate),
                                                        currentTotalMs = baseOffsetMs,
                                                        onProgress = { _, _ -> },
                                                        onError = { msg -> failedMessages.add(msg) },
                                                        onProgressFraction = { localFrac ->
                                                            _uiState.update { st ->
                                                                st.copy(
                                                                    importProgressFraction = ImportProgressMath.stageProgress(
                                                                        stepStart,
                                                                        stepEnd,
                                                                        localFrac
                                                                    )
                                                                )
                                                            }
                                                        },
                                                        onClipReady = { clip, tm ->
                                                            val offsetUs = msToUs(baseOffsetMs)
                                                            scheduleSingleImportedClipThumbnails(
                                                                clip = clip,
                                                                timeMap = tm,
                                                                timelineStartOffsetUs = offsetUs,
                                                                priorityPlayheadUs = if (mode == GalleryMode.NEW_PROJECT) 0L else msToUs(_uiState.value.currentMs)
                                                            )
                                                        }
                                                    )
                                                    if (imported.isNotEmpty()) {
                                                        slotResults[index] = imported
                                                        runningVideoTotalMs += imported.sumOf { it.durationMs }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    reportItemCompleted()
                                }
                            }
                        }
                    }.awaitAll()
                }

                progressOverlayJob?.cancel()
                failedMessages.firstOrNull()?.let { showToast(it) }

                val importedClips = ArrayList<Clip>(totalCount)
                for (slot in slotResults) {
                    if (!slot.isNullOrEmpty()) importedClips.addAll(slot)
                }

                if (importedClips.isEmpty()) {
                    return@launch
                }

                if (mode == GalleryMode.NEW_PROJECT) {
                    clearInMemoryProjectState()
                    val clamped = clampClipsToRemainingTimeline(importedClips, startingAccumulatedUs = 0L)
                    if (clamped.hitCap) {
                        showToast("Maximum timeline duration is 15 minutes")
                    }
                    if (clamped.clips.isNotEmpty()) {
                        commitNewImportedProject(clamped.clips)
                    }
                } else {
                    val startAccUs = msToUs(_uiState.value.project.clips.sumOf { it.durationMs })
                    val clamped = clampClipsToRemainingTimeline(importedClips, startingAccumulatedUs = startAccUs)
                    if (clamped.hitCap) {
                        showToast("Maximum timeline duration is 15 minutes")
                    }
                    if (clamped.clips.isNotEmpty()) {
                        val newProject = ProgramTimeline.addClips(_uiState.value.project, clamped.clips)
                        updateProject(newProject, recordUndo = true)
                        scheduleBackgroundThumbnailsForClips(
                            clips = clamped.clips,
                            timelineStartOffsetUs = startAccUs
                        )
                        if (wasEmpty && !isAspectRatioUserLocked) {
                            val firstClip = clamped.clips.first()
                            val autoMode = findMatchingAspectRatioMode(firstClip.displayWidth, firstClip.displayHeight)
                            _uiState.update {
                                it.copy(
                                    aspectRatioMode = autoMode,
                                    currentScreen = AppScreen.EDITOR
                                )
                            }
                            preSheetAspectRatioMode = autoMode
                            val effective = resolveEffectiveAspect(autoMode)
                            PreviewRenderer.setAspectRatioMode(autoMode, firstClip)
                            PreviewRenderer.setCanvasAspectRatio(effective)
                            previewEngine?.requestRender()
                        } else {
                            _uiState.update { it.copy(currentScreen = AppScreen.EDITOR) }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // User cancelled cleanly
            } catch (e: Throwable) {
                showToast(e.message ?: "Failed to prepare selected media")
            } finally {
                progressOverlayJob?.cancel()
                activeImportJob = null
                resetImportUiState()
            }
        }
    }

    // ---- Pre-Editing Canvas / Clip Selection Screen Actions ----

    fun preEditSelectVideo(index: Int) {
        _uiState.update { st ->
            val session = st.preEditSession ?: return@update st
            st.copy(preEditSession = PreEditSelectionLogic.selectVideo(session, index))
        }
    }

    fun preEditUpdateRange(
        videoIndex: Int,
        startMs: Long,
        endMs: Long,
        anchorIsLeft: Boolean?
    ) {
        _uiState.update { st ->
            val session = st.preEditSession ?: return@update st
            st.copy(
                preEditSession = PreEditSelectionLogic.updateRange(
                    state = session,
                    videoIndex = videoIndex,
                    requestedStartMs = startMs,
                    requestedEndMs = endMs,
                    anchorIsLeft = anchorIsLeft
                )
            )
        }
    }

    fun preEditSlideRange(videoIndex: Int, deltaMs: Long) {
        _uiState.update { st ->
            val session = st.preEditSession ?: return@update st
            st.copy(
                preEditSession = PreEditSelectionLogic.slideRange(
                    state = session,
                    videoIndex = videoIndex,
                    deltaMs = deltaMs
                )
            )
        }
    }

    fun preEditToggleIncludeVideo(videoIndex: Int) {
        _uiState.update { st ->
            val session = st.preEditSession ?: return@update st
            st.copy(preEditSession = PreEditSelectionLogic.toggleIncludeVideo(session, videoIndex))
        }
    }

    fun preEditClearNotice() {
        _uiState.update { st ->
            val session = st.preEditSession ?: return@update st
            st.copy(preEditSession = PreEditSelectionLogic.clearNotice(session))
        }
    }

    fun cancelPreEditImport() {
        val mode = _uiState.value.preEditSession?.mode ?: PreEditImportMode.NEW_PROJECT
        val returnScreen = if (mode == PreEditImportMode.APPEND_TO_EDITOR) AppScreen.EDITOR else AppScreen.HOME
        _uiState.update {
            it.copy(
                preEditSession = null,
                currentScreen = returnScreen
            )
        }
    }

    fun confirmPreEditImport() {
        if (activeImportJob?.isActive == true) return
        val session = _uiState.value.preEditSession ?: return
        val segments = PreEditSelectionLogic.collectConfirmedSegments(session)
        if (segments.isEmpty()) {
            showToast("Select at least one clip to import")
            return
        }

        activeImportJob = viewModelScope.launch {
            try {
                _uiState.update {
                    it.copy(
                        isImporting = true,
                        importProgressText = "Preparing 1/${segments.size}...",
                        importProgressFraction = 0.04f
                    )
                }

                if (session.mode == PreEditImportMode.NEW_PROJECT && _uiState.value.project.clips.isNotEmpty()) {
                    autoSaveJob?.cancel()
                    try {
                        persistActiveDraftNow()
                    } catch (_: Throwable) {}
                }

                var preEditThumbCursorUs = if (session.mode == PreEditImportMode.NEW_PROJECT) {
                    0L
                } else {
                    msToUs(_uiState.value.project.clips.sumOf { it.durationMs })
                }
                val preEditPriorityUs = if (session.mode == PreEditImportMode.NEW_PROJECT) {
                    0L
                } else {
                    msToUs(_uiState.value.currentMs)
                }
                val importedResults = clipImporter.importConfirmedSegments(
                    segments = segments,
                    onProgress = { cur, tot ->
                        _uiState.update { it.copy(importProgressText = "Preparing $cur/$tot...") }
                    },
                    onError = { message ->
                        showToast(message)
                    },
                    onProgressFraction = { frac ->
                        _uiState.update {
                            it.copy(importProgressFraction = ImportProgressMath.stageProgress(0.05f, 0.96f, frac))
                        }
                    },
                    onClipReady = { clip, tm ->
                        scheduleSingleImportedClipThumbnails(
                            clip = clip,
                            timeMap = tm,
                            timelineStartOffsetUs = preEditThumbCursorUs,
                            priorityPlayheadUs = preEditPriorityUs
                        )
                        preEditThumbCursorUs += msToUs(clip.durationMs).coerceAtLeast(0L)
                    }
                )

                if (importedResults.isNotEmpty()) {
                    if (session.mode == PreEditImportMode.NEW_PROJECT) {
                        clearInMemoryProjectState()
                        val importedClips = mutableListOf<Clip>()
                        var accumulatedUs = 0L

                        for (res in importedResults) {
                            val durUs = msToUs(res.clip.durationMs)
                            if (accumulatedUs + durUs <= MAX_TIMELINE_DURATION_US) {
                                importedClips.add(res.clip)
                                clipNaturalDurations[res.clip.id] = res.naturalDurationUs
                                pathNaturalDurationsCache[res.clip.path] = res.naturalDurationUs
                                if (res.timeMap != null) {
                                    clipTimeMaps[res.clip.id] = res.timeMap
                                }
                                accumulatedUs += durUs
                            } else {
                                val remainingUs = MAX_TIMELINE_DURATION_US - accumulatedUs
                                if (remainingUs >= OverlayItem.MIN_DURATION_US) {
                                    val baseIn = res.timeMap?.inUs ?: 0L
                                    val clampedClip = res.clip.copy(durationMs = usToMs(remainingUs))
                                    importedClips.add(clampedClip)
                                    clipNaturalDurations[res.clip.id] = res.naturalDurationUs
                                    pathNaturalDurationsCache[res.clip.path] = res.naturalDurationUs
                                    clipTimeMaps[res.clip.id] = TimeMap(baseIn, baseIn + remainingUs)
                                    accumulatedUs = MAX_TIMELINE_DURATION_US
                                }
                                break
                            }
                        }

                        if (importedClips.isNotEmpty()) {
                            commitNewImportedProject(importedClips)
                        }
                    } else {
                        val wasEmpty = _uiState.value.project.clips.isEmpty()
                        val importedClips = mutableListOf<Clip>()
                        var accumulatedUs = msToUs(_uiState.value.project.clips.sumOf { it.durationMs })

                        for (res in importedResults) {
                            val durUs = msToUs(res.clip.durationMs)
                            if (accumulatedUs + durUs <= MAX_TIMELINE_DURATION_US) {
                                importedClips.add(res.clip)
                                clipNaturalDurations[res.clip.id] = res.naturalDurationUs
                                pathNaturalDurationsCache[res.clip.path] = res.naturalDurationUs
                                if (res.timeMap != null) {
                                    clipTimeMaps[res.clip.id] = res.timeMap
                                }
                                accumulatedUs += durUs
                            } else {
                                val remainingUs = MAX_TIMELINE_DURATION_US - accumulatedUs
                                if (remainingUs >= OverlayItem.MIN_DURATION_US) {
                                    val baseIn = res.timeMap?.inUs ?: 0L
                                    val clampedClip = res.clip.copy(durationMs = usToMs(remainingUs))
                                    importedClips.add(clampedClip)
                                    clipNaturalDurations[res.clip.id] = res.naturalDurationUs
                                    pathNaturalDurationsCache[res.clip.path] = res.naturalDurationUs
                                    clipTimeMaps[res.clip.id] = TimeMap(baseIn, baseIn + remainingUs)
                                    accumulatedUs = MAX_TIMELINE_DURATION_US
                                }
                                break
                            }
                        }

                        if (importedClips.isNotEmpty()) {
                            val appendStartUs = msToUs(_uiState.value.project.clips.sumOf { it.durationMs })
                            val newProject = ProgramTimeline.addClips(_uiState.value.project, importedClips)
                            updateProject(newProject, recordUndo = true)
                            scheduleBackgroundThumbnailsForClips(
                                clips = importedClips,
                                timelineStartOffsetUs = appendStartUs
                            )

                            if (wasEmpty && !isAspectRatioUserLocked) {
                                val firstClip = importedClips.first()
                                val autoMode = findMatchingAspectRatioMode(firstClip.displayWidth, firstClip.displayHeight)
                                preSheetAspectRatioMode = autoMode
                                val effective = resolveEffectiveAspect(autoMode)
                                PreviewRenderer.setAspectRatioMode(autoMode, firstClip)
                                PreviewRenderer.setCanvasAspectRatio(effective)
                                _uiState.update {
                                    it.copy(
                                        aspectRatioMode = autoMode,
                                        preEditSession = null,
                                        currentScreen = AppScreen.EDITOR,
                                        isImporting = false,
                                        importProgressText = "",
                                        importProgressFraction = null
                                    )
                                }
                                previewEngine?.requestRender()
                            } else {
                                _uiState.update {
                                    it.copy(
                                        preEditSession = null,
                                        currentScreen = AppScreen.EDITOR,
                                        isImporting = false,
                                        importProgressText = "",
                                        importProgressFraction = null
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // User cancelled cleanly
            } catch (e: Throwable) {
                showToast(e.message ?: "Failed to import selected clips")
            } finally {
                activeImportJob = null
                resetImportUiState()
            }
        }
    }

    private val junctionTransitionModes = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private var preSheetTransitions: List<Transition>? = null
    private var preSheetJunctionModes: Map<Int, Int>? = null

    fun isJunctionTransitionEligible(junctionIndex: Int): Boolean =
        isJunctionTransitionEligible(_uiState.value.project.clips, junctionIndex)

    fun selectJunction(index: Int) {
        val clips = _uiState.value.project.clips
        if (!isJunctionTransitionEligible(clips, index)) return
        preSheetTransitions = _uiState.value.project.transitions
        preSheetJunctionModes = HashMap(junctionTransitionModes)
        _uiState.update {
            it.copy(
                selectedJunctionIndex = index,
                selectedClipIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE
            )
        }
    }

    fun mapTransitionModeToModel(mode: Int): TransitionType =
        mapTransitionModeToModelType(mode)

    fun getMaxTransitionDuration(junctionIndex: Int): Long {
        val clips = _uiState.value.project.clips
        if (!isJunctionTransitionEligible(clips, junctionIndex)) return 0L
        return com.flowcut.app.core.model.TransitionConstraints.maxDurationMs(
            clips[junctionIndex].durationMs,
            clips[junctionIndex + 1].durationMs
        )
    }

    fun getJunctionTransitionMode(junctionIndex: Int): Int {
        if (!isJunctionTransitionEligible(_uiState.value.project.clips, junctionIndex)) return 0
        val stored = junctionTransitionModes[junctionIndex]
        if (stored != null) return stored
        return inferTransitionModeFromModelType(_uiState.value.project.transitions.getOrNull(junctionIndex)?.type)
    }

    fun setTransitionLive(junctionIndex: Int, mode: Int, durationMs: Long) {
        val currentProject = _uiState.value.project
        val targetSize = maxOf(0, currentProject.clips.size - 1)
        val newTransitions = currentProject.transitions.toMutableList()
        while (newTransitions.size < targetSize) {
            newTransitions.add(Transition())
        }
        if (junctionIndex !in newTransitions.indices) return
        val eligible = isJunctionTransitionEligible(currentProject.clips, junctionIndex)
        val effectiveMode = if (eligible) mode else 0
        if (effectiveMode <= 0) {
            junctionTransitionModes.remove(junctionIndex)
            PreviewRenderer.setJunctionTransitionType(junctionIndex, 0)
            newTransitions[junctionIndex] = Transition(TransitionType.NONE, 0L)
        } else {
            junctionTransitionModes[junctionIndex] = effectiveMode
            PreviewRenderer.setJunctionTransitionType(junctionIndex, effectiveMode)
            val maxDur = getMaxTransitionDuration(junctionIndex)
            val defaultDur = (maxDur / 2L).coerceAtLeast(100L)
            val effectiveDur = if (durationMs <= 0L) defaultDur else durationMs
            val clampedDur = effectiveDur.coerceIn(100L, maxDur)
            val modelType = mapTransitionModeToModel(effectiveMode)
            newTransitions[junctionIndex] = Transition(modelType, clampedDur)
        }
        val newProject = currentProject.copy(transitions = newTransitions)
        updateProject(newProject, recordUndo = false)
    }

    fun commitTransition(junctionIndex: Int, mode: Int, durationMs: Long) {
        val currentProject = _uiState.value.project
        val eligible = isJunctionTransitionEligible(currentProject.clips, junctionIndex)
        if (mode > 0 && !eligible) {
            cancelTransition()
            return
        }
        val pre = preSheetTransitions
        if (pre != null) {
            pushUndoState(
                projectSnapshot = currentProject.copy(transitions = pre),
                junctionModesSnapshot = preSheetJunctionModes ?: junctionTransitionModes
            )
            preSheetTransitions = null
            preSheetJunctionModes = null
            _uiState.update {
                it.copy(
                    canUndo = undoHistory.canUndo,
                    canRedo = undoHistory.canRedo
                )
            }
        }
        setTransitionLive(junctionIndex, mode, durationMs)
        reconcileLayerItemsToProject(_uiState.value.project)
    }

    fun commitApplyTransitionToAll(mode: Int, durationMs: Long) {
        val currentProject = _uiState.value.project
        val targetSize = maxOf(0, currentProject.clips.size - 1)
        if (targetSize <= 0) return
        val eligibleCount = (0 until targetSize).count { isJunctionTransitionEligible(currentProject.clips, it) }
        if (mode > 0 && eligibleCount == 0) {
            showToast("Both adjacent clips must be at least 1.40s for transitions")
            return
        }
        pushUndoState(projectSnapshot = currentProject)
        val newTransitions = currentProject.transitions.toMutableList()
        while (newTransitions.size < targetSize) {
            newTransitions.add(Transition())
        }
        val modelType = if (mode <= 0) TransitionType.NONE else mapTransitionModeToModel(mode)
        var skippedIneligibleCount = 0
        for (j in newTransitions.indices) {
            val eligible = isJunctionTransitionEligible(currentProject.clips, j)
            if (mode <= 0 || !eligible) {
                if (mode > 0 && !eligible) skippedIneligibleCount++
                newTransitions[j] = Transition(TransitionType.NONE, 0L)
                junctionTransitionModes.remove(j)
                PreviewRenderer.setJunctionTransitionType(j, 0)
            } else {
                val maxDur = getMaxTransitionDuration(j)
                val defaultDur = (maxDur / 2L).coerceAtLeast(100L)
                val effectiveDur = if (durationMs <= 0L) defaultDur else durationMs
                val clampedDur = effectiveDur.coerceIn(100L, maxDur)
                newTransitions[j] = Transition(modelType, clampedDur)
                junctionTransitionModes[j] = mode
                PreviewRenderer.setJunctionTransitionType(j, mode)
            }
        }
        val newProject = currentProject.copy(transitions = newTransitions)
        reconcileLayerItemsToProject(newProject)
        updateProject(newProject, recordUndo = false)
        if (mode > 0 && skippedIneligibleCount > 0) {
            showToast("Applied to eligible clips ($skippedIneligibleCount skipped under 1.40s)")
        }
    }

    fun cancelTransition() {
        val pre = preSheetTransitions
        val preModes = preSheetJunctionModes
        if (pre != null) {
            val currentProject = _uiState.value.project
            val restoredProject = currentProject.copy(transitions = pre)
            if (preModes != null) {
                junctionTransitionModes.clear()
                junctionTransitionModes.putAll(preModes)
                PreviewRenderer.syncJunctionTransitions(preModes)
            }
            updateProject(restoredProject, recordUndo = false)
            preSheetTransitions = null
            preSheetJunctionModes = null
        }
    }

    fun applyTransition(type: TransitionType) {
        val junctionIndex = _uiState.value.selectedJunctionIndex ?: return
        val currentProject = _uiState.value.project
        if (!isJunctionTransitionEligible(currentProject.clips, junctionIndex)) {
            _uiState.update { it.copy(selectedJunctionIndex = null, durationSheetVisible = false) }
            return
        }
        val currentT = currentProject.transitions.getOrNull(junctionIndex) ?: return

        if (currentT.type == type) {
            // Same type: open Duration sheet
            _uiState.update { it.copy(durationSheetVisible = true) }
            return
        }

        val maxDur = timeline.maxDuration(junctionIndex)
        if (maxDur < 300L) {
            showToast("Clip is too short for this transition")
            return
        }

        val newDuration = if (currentT.type == TransitionType.NONE) {
            minOf(TRANSITION_DEFAULT_MS, maxDur)
        } else {
            minOf(currentT.durationMs, maxDur)
        }

        val newTransitions = currentProject.transitions.toMutableList()
        newTransitions[junctionIndex] = Transition(type, newDuration)
        val newProject = currentProject.copy(transitions = newTransitions)

        updateProject(newProject, recordUndo = true)
        reconcileLayerItemsToProject(newProject)

        // Auto-play preview:
        // overlapStart - 700 ms to overlapEnd + 700 ms, then pause
        val tl = ProgramTimeline(newProject)
        val overlapStart = tl.start[junctionIndex + 1]
        val overlapEnd = tl.end[junctionIndex]
        val playStart = maxOf(0L, overlapStart - AUTO_PLAY_MARGIN_MS)
        val playEnd = minOf(tl.total, overlapEnd + AUTO_PLAY_MARGIN_MS)

        seekTo(playStart)
        previewEngine?.play()

        autoPlayJob?.cancel()
        autoPlayJob = viewModelScope.launch {
            while (true) {
                delay(16L)
                val cur = _uiState.value.currentMs
                if (cur >= playEnd || !_uiState.value.isPlaying) {
                    previewEngine?.pause()
                    break
                }
            }
        }
    }

    fun onDurationSliderStart() {
        preDragProjectSnapshot = _uiState.value.project
    }

    fun updateTransitionDurationLive(durMs: Long) {
        val junctionIndex = _uiState.value.selectedJunctionIndex ?: return
        val currentProject = _uiState.value.project
        if (!isJunctionTransitionEligible(currentProject.clips, junctionIndex)) {
            _uiState.update { it.copy(selectedJunctionIndex = null, durationSheetVisible = false) }
            return
        }
        val currentT = currentProject.transitions.getOrNull(junctionIndex) ?: return
        val newTransitions = currentProject.transitions.toMutableList()
        newTransitions[junctionIndex] = currentT.copy(durationMs = durMs)
        val newProject = currentProject.copy(transitions = newTransitions)

        // Live update without undo step
        updateProject(newProject, recordUndo = false)
    }

    fun commitTransitionDuration(finalMs: Long) {
        val junctionIndex = _uiState.value.selectedJunctionIndex ?: return
        if (!isJunctionTransitionEligible(_uiState.value.project.clips, junctionIndex)) {
            preDragProjectSnapshot = null
            _uiState.update { it.copy(selectedJunctionIndex = null, durationSheetVisible = false) }
            return
        }
        val snapshot = preDragProjectSnapshot
        if (snapshot != null) {
            pushUndoState(projectSnapshot = snapshot)
            preDragProjectSnapshot = null
            _uiState.update {
                it.copy(
                    canUndo = undoHistory.canUndo,
                    canRedo = undoHistory.canRedo
                )
            }
        }
        updateTransitionDurationLive(finalMs)
        reconcileLayerItemsToProject(_uiState.value.project)
    }

    fun removeTransition() {
        val junctionIndex = _uiState.value.selectedJunctionIndex ?: return
        val newTransitions = _uiState.value.project.transitions.toMutableList()
        newTransitions[junctionIndex] = Transition(TransitionType.NONE, 0L)
        val newProject = _uiState.value.project.copy(transitions = newTransitions)
        updateProject(newProject, recordUndo = true)
        _uiState.update { it.copy(durationSheetVisible = false) }
    }

    fun closeDurationSheet() {
        _uiState.update { it.copy(durationSheetVisible = false) }
    }

    private fun restoreSnapshot(restored: EditorUndoSnapshot) {
        clearOverlayDragAnchors()
        pendingOverlayUndoSnapshot = null
        clipTimeMaps.clear()
        clipTimeMaps.putAll(restored.timeMaps)

        clipVolumes.clear()
        clipVolumes.putAll(restored.volumes)

        clipTransforms.clear()
        clipTransforms.putAll(restored.transforms)

        clipColorAdjusts.clear()
        clipColorAdjusts.putAll(restored.colorAdjusts)

        clipBackgrounds.clear()
        clipBackgrounds.putAll(restored.backgrounds)

        clipChromaKeys.clear()
        clipChromaKeys.putAll(restored.chromaKeys)
        clipAnimations.clear()
        clipAnimations.putAll(restored.animations)
        pendingChromaKeyUndoSnapshot = null
        pendingAnimationUndoSnapshot = null

        _layerItems.clear()
        _layerItems.addAll(restored.layerItems)

        junctionTransitionModes.clear()
        junctionTransitionModes.putAll(restored.junctionTransitionModes)

        preSheetAspectRatioMode = restored.aspectRatioMode
        val isAllMuted = restored.project.clips.isNotEmpty() && restored.project.clips.all { (clipVolumes[it.id] ?: 1.0f) <= 0.0001f }

        val sanitizedRestored = enforceTransitionEligibility(restored.project)
        syncAllRenderAndAudioState(
            project = sanitizedRestored,
            aspectRatioMode = restored.aspectRatioMode,
            mainTrackMuted = isAllMuted
        )
        updateProject(sanitizedRestored, recordUndo = false)
        _uiState.update {
            it.copy(
                aspectRatioMode = restored.aspectRatioMode,
                selectedClipIndex = null,
                selectedJunctionIndex = null,
                selectedOverlayId = null,
                focusMode = TimelineFocusState.S0_NONE,
                isMainTrackMuted = isAllMuted
            )
        }
    }

    fun undo() {
        val previous = undoHistory.undo(captureCurrentSnapshot()) ?: return
        restoreSnapshot(previous)
    }

    fun redo() {
        val next = undoHistory.redo(captureCurrentSnapshot()) ?: return
        restoreSnapshot(next)
    }

    fun openExportSheet() {
        pause()
        _uiState.update {
            it.copy(
                exportResolution = ExportCapabilityResolver.clampExportResolution(it.exportResolution, capabilityMatrix),
                exportSheetVisible = true,
                exportState = ExportState.Ready
            )
        }
    }

    fun closeExportSheet() {
        val currentExport = _uiState.value.exportState
        if (currentExport is ExportState.Exporting || currentExport is ExportState.Paused) return
        _uiState.update { it.copy(exportSheetVisible = false) }
    }

    private fun resolveCurrentExportAspect(project: Project, ratioMode: AspectRatioMode): Aspect {
        return if (ratioMode == AspectRatioMode.ORIGINAL) {
            val clip0 = project.clips.firstOrNull()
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
    }

    fun setExportResolution(resolution: Int) {
        val safeResolution = ExportCapabilityResolver.clampExportResolution(resolution, capabilityMatrix)
        _uiState.update { it.copy(exportResolution = safeResolution) }
    }

    fun setExportFps(fps: Int) {
        _uiState.update { it.copy(exportFps = fps) }
    }

    fun setExportBitratePreset(preset: Int) {
        _uiState.update { it.copy(exportBitratePreset = preset) }
    }

    fun setExportBitrateBps(bitrateBps: Int) {
        _uiState.update { it.copy(exportBitrateBps = bitrateBps) }
    }

    fun setExportConfig(resolution: Int, fps: Int, bitratePreset: Int) {
        val safeResolution = ExportCapabilityResolver.clampExportResolution(resolution, capabilityMatrix)
        val calculatedBps = calculateTargetBitrateBps(safeResolution, fps, bitratePreset)
        _uiState.update {
            it.copy(
                exportResolution = safeResolution,
                exportFps = fps,
                exportBitratePreset = bitratePreset,
                exportBitrateBps = calculatedBps
            )
        }
    }

    fun setExportConfigWithBitrate(resolution: Int, fps: Int, bitrateBps: Int) {
        val safeResolution = ExportCapabilityResolver.clampExportResolution(resolution, capabilityMatrix)
        _uiState.update {
            it.copy(
                exportResolution = safeResolution,
                exportFps = fps,
                exportBitrateBps = bitrateBps
            )
        }
    }

    fun getTargetBitrateBps(
        resolution: Int = _uiState.value.exportResolution,
        fps: Int = _uiState.value.exportFps,
        bitratePreset: Int = _uiState.value.exportBitratePreset
    ): Int = calculateTargetBitrateBps(resolution, fps, bitratePreset)

    fun getSnapshot(): TimelineSnapshot =
        buildTimelineSnapshot(_uiState.value.project, clipTimeMaps)

    fun startExportWithConfig(
        resolution: Int = _uiState.value.exportResolution,
        fps: Int = _uiState.value.exportFps,
        bitrateBps: Int = _uiState.value.exportBitrateBps
    ) {
        val safeResolution = ExportCapabilityResolver.clampExportResolution(resolution, capabilityMatrix)
        pause()
        // Reclaim UI thumbnail & overlay cache memory before export so low-RAM devices have maximum headroom
        try { ThumbnailService.trimActiveMemory(0) } catch (_: Throwable) {}
        try { OverlayTextureCache.pruneDefaultCache() } catch (_: Throwable) {}
        _uiState.update {
            it.copy(
                exportResolution = safeResolution,
                exportFps = fps,
                exportBitrateBps = bitrateBps,
                exportSheetVisible = false,
                currentScreen = AppScreen.EXPORT,
                exportState = ExportState.Exporting(0f),
                exportErrorMessage = null,
                exportFallbackNotice = null,
                exportVerifiedSummary = null,
                exportPhaseLabel = "Preparing export",
                exportEtaLabel = null
            )
        }

        val currentProject = _uiState.value.project
        val ratioMode = _uiState.value.aspectRatioMode
        val mainTrackMuted = isAllClipsMuted()
        syncAllRenderAndAudioState(currentProject, ratioMode, mainTrackMuted)

        val exportRenderState = ExportRenderState.captureFromEditor(
            transforms = clipTransforms,
            colorAdjusts = clipColorAdjusts,
            backgrounds = clipBackgrounds,
            liveFilterOverrides = RenderStateStore.liveFilterOverrides,
            junctionTransitions = junctionTransitionModes,
            volumes = clipVolumes,
            isMainTrackMuted = mainTrackMuted,
            layerItems = _layerItems.toList(),
            chromaKeys = clipChromaKeys,
            animations = clipAnimations
        )

        val snapshot = getSnapshot()
        val aspect = resolveCurrentExportAspect(currentProject, ratioMode)
        val quality = ExportCapabilityResolver.resolveQualityForBitrate(
            aspect = aspect,
            shortSide = safeResolution,
            fps = fps,
            bitrateBps = bitrateBps,
            codec = OutCodec.AVC
        )

        // Probe codec capabilities strictly off the Main Thread to eliminate UI stalls/ANRs
        val appContext = getApplication<Application>()
        pendingExportLaunchJob?.cancel()
        pendingExportLaunchJob = viewModelScope.launch(Dispatchers.Default) {
            val preferredCodec = ExportCapabilitiesCache.selectPreferredCodecCached(
                aspect = aspect,
                shortSide = safeResolution,
                fps = fps,
                quality = quality
            )
            if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive.let { it == true }) {
                return@launch
            }
            val spec = OutputSpec(
                aspect = aspect,
                shortSide = safeResolution,
                fps = fps,
                quality = quality,
                codec = preferredCodec
            )
            val request = ExportRequest(
                snapshot = snapshot,
                spec = spec,
                explicitBitrateBps = if (bitrateBps > 0) bitrateBps else null,
                renderState = exportRenderState
            )
            if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive.let { it == true }) {
                return@launch
            }
            com.flowcut.app.engine.nativeengine.NativePreviewController.suspendActiveForExport()
            ExportCoordinator.start(appContext, request)
        }
    }

    fun startExport() {
        val targetBitrate = if (_uiState.value.exportBitrateBps > 0) {
            _uiState.value.exportBitrateBps
        } else {
            getTargetBitrateBps(_uiState.value.exportResolution, _uiState.value.exportFps, _uiState.value.exportBitratePreset)
        }
        startExportWithConfig(
            resolution = _uiState.value.exportResolution,
            fps = _uiState.value.exportFps,
            bitrateBps = targetBitrate
        )
    }

    fun pauseExport() {
        ExportCoordinator.pause()
    }

    fun resumeExport() {
        ExportCoordinator.resume()
    }

    fun cancelExport(reason: String = "Export cancelled.") {
        pendingExportLaunchJob?.cancel()
        pendingExportLaunchJob = null
        ExportCoordinator.cancel(reason)
        if (!ExportCoordinator.isRunning()) {
            com.flowcut.app.engine.nativeengine.NativePreviewController.resumeActiveAfterExport()
        }
        _uiState.update {
            it.copy(
                exportState = ExportState.Failed,
                exportErrorMessage = reason,
                exportPhaseLabel = null,
                exportEtaLabel = null
            )
        }
    }

    fun returnToEditorFromExport() {
        pendingExportLaunchJob?.cancel()
        pendingExportLaunchJob = null
        val currentExport = _uiState.value.exportState
        if (currentExport is ExportState.Exporting || currentExport is ExportState.Paused) {
            cancelExport("Export cancelled.")
        }
        // Only resume preview decoders immediately if export is no longer active;
        // otherwise ExportCoordinator.run()'s finally block resumes them once codecs finish releasing.
        if (!ExportCoordinator.isRunning()) {
            PreviewRenderer.resumeActiveDecoders()
            com.flowcut.app.engine.nativeengine.NativePreviewController.resumeActiveAfterExport()
        }
        _uiState.update {
            it.copy(
                currentScreen = AppScreen.EDITOR,
                exportState = ExportState.Ready,
                exportSheetVisible = false,
                exportErrorMessage = null,
                exportFallbackNotice = null,
                exportPhaseLabel = null,
                exportEtaLabel = null
            )
        }
    }

    fun flushAutoSaveNow() {
        if (isNewerProjectBlocked) return
        // Avoid cancelling an immediate flush that onAppBackground() just started milliseconds before onAppStop()
        if (isImmediateFlushInFlight && autoSaveJob?.isActive == true) return
        val hadPending = autoSaveJob?.isActive == true
        autoSaveJob?.cancel()
        autoSaveJob = null
        if (hadPending || _uiState.value.project.clips.isNotEmpty()) {
            isImmediateFlushInFlight = true
            autoSaveJob = viewModelScope.launch {
                try {
                    persistActiveDraftNow()
                } catch (_: Throwable) {
                } finally {
                    isImmediateFlushInFlight = false
                }
            }
        }
    }

    fun onAppBackground() {
        flushAutoSaveNow()
        previewEngine?.onPause()
    }

    fun onAppStop() {
        flushAutoSaveNow()
    }

    fun onAppResume() {
        isMemoryPressureActive.set(false)
        previewEngine?.onResume()
    }

    fun setProcessingEdit(processing: Boolean) {
        _uiState.update { it.copy(isProcessingEdit = processing) }
        loadingManager.setLoading(
            source = LoadingSources.HEAVY_PROCESSING,
            isLoading = processing,
            message = "Processing...",
            immediate = true
        )
    }

    fun showToast(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
    }

    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    companion object {
        const val KEYFRAME_MATCH_TOLERANCE_US: Long = KeyframeOps.MATCH_TOLERANCE_US

        fun calculateRecommendedBitrateBps(resolution: Int, fps: Int): Int =
            computeRecommendedExportBitrateBps(resolution, fps)

        fun calculateTargetBitrateBps(resolution: Int, fps: Int, bitratePreset: Int): Int =
            computeTargetExportBitrateBps(resolution, fps, bitratePreset)
    }

    fun onTrimMemory(level: Int) {
        val isSeverePressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        val isUiHiddenOrBg = level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND

        // OverlayTextureCache, ThumbnailService, and GlFrameBufferPool cache trimming are
        // coordinated centrally via MemoryPressureCoordinator from MainActivity.onTrimMemory.
        if (isSeverePressure) {
            isMemoryPressureActive.set(true)
            val updatedLevel = qualityGovernor.update(
                nowMs = SystemClock.uptimeMillis(),
                moderate = thermalMonitor.isModerate,
                severe = thermalMonitor.isSevere,
                headroom = thermalMonitor.headroom,
                lateFramePct = 0f,
                memLow = true
            )
            OverlayTextureCache.updateGovernorLevel(updatedLevel)
            val emergencyProfile = ThumbnailCapabilityPolicy.resolve(
                device = deviceProfile,
                governorLevel = Level.MINIMAL,
                isThermalThrottling = thermalMonitor.isSevere,
                isMemoryLow = true
            )
            ThumbnailService.applyGlobalProfile(emergencyProfile)
            PipThumbLoader.trimActiveMemory(24)
            GalleryThumbnailCache.trimMemory()
        } else if (isUiHiddenOrBg) {
            PipThumbLoader.trimActiveMemory(48)
            GalleryThumbnailCache.trimMemory()
        }
    }

    override fun onCleared() {
        super.onCleared()
        pendingExportLaunchJob?.cancel()
        pendingExportLaunchJob = null
        try {
            thermalMonitor.stop()
            perfExecutor.shutdownNow()
        } catch (_: Throwable) {}
        try {
            clipImporter.release()
        } catch (_: Throwable) {}
        try {
            ClipAudioContributor.releaseSharedOverlayDecoders()
        } catch (_: Throwable) {}
        try {
            ThumbnailService.activeInstance?.clearMemory()
            GalleryThumbnailCache.clear()
            com.flowcut.app.ui.DraftThumbnailCache.clear()
        } catch (_: Throwable) {}
        if (pipProxyGeneratorCreated) {
            pipProxyGenerator.release()
        }
        previewEngine?.release()
    }
}

/**
 * Pure selection resolver when deleting a clip at [deletedIndex] from the Main Clip Layer.
 * Automatically selects the immediately following clip; if none exists, selects the previous clip,
 * or null when no clips remain.
 */
internal fun resolveSelectionIndexAfterClipDelete(
    deletedIndex: Int,
    remainingClipCount: Int
): Int? {
    if (remainingClipCount <= 0) return null
    val safeDeleted = deletedIndex.coerceAtLeast(0)
    return if (safeDeleted < remainingClipCount) safeDeleted else remainingClipCount - 1
}

/**
 * Strict half-open visibility check [startUs, endUs) matching CompiledLayerPlan.resolveAt
 * so Pin / Text layers never render or linger outside their timeline duration range.
 */
internal fun isOverlayActiveAtTime(
    startUs: Long,
    endUs: Long,
    timeUs: Long
): Boolean = endUs > startUs && timeUs >= startUs && timeUs < endUs


