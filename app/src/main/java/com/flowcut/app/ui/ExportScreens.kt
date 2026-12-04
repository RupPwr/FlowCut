package com.flowcut.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.editor.EditorUiState
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.BitrateTable
import com.flowcut.app.engine.export.DeviceExportCapabilityReport
import com.flowcut.app.engine.export.ExportCapabilitiesCache
import com.flowcut.app.engine.export.ExportCoordinator
import com.flowcut.app.engine.export.ExportEstimator
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.PresetSupportTier
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.shared.ExportState
import com.flowcut.app.ui.exportanim.LithographyExportBridge
import com.flowcut.app.ui.exportanim.LithographyExportCanvas
import com.flowcut.app.ui.exportanim.LithographyStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ExportConfigSheet(
    exportAspect: Aspect = Aspect.R9_16,
    initialResolution: Int = 1080,
    initialFps: Int = 30,
    initialBitrateBps: Int? = null,
    totalDurationMs: Long = 0L,
    onStartExport: (resolution: Int, fps: Int, bitrateBps: Int) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var capabilityReport by remember(exportAspect) {
        mutableStateOf<DeviceExportCapabilityReport?>(null)
    }
    LaunchedEffect(exportAspect) {
        capabilityReport = ExportCapabilitiesCache.getReport(context, exportAspect)
    }

    val resolutionOptions = remember {
        listOf(
            480 to "480p",
            720 to "720p (HD)",
            1080 to "1080p (FHD)",
            1440 to "1440p (2K)",
            2160 to "2160p (4K)"
        )
    }
    val initialResIndex = remember(initialResolution) {
        val idx = resolutionOptions.indexOfFirst { it.first == initialResolution }
        if (idx >= 0) idx else 2 // default 1080p
    }
    var resolutionIndex by remember { mutableFloatStateOf(initialResIndex.toFloat()) }
    val currentResPair = resolutionOptions[resolutionIndex.roundToInt().coerceIn(0, 4)]
    val currentResolution = currentResPair.first
    val currentResolutionLabel = currentResPair.second

    val fpsOptions = remember { listOf(24, 25, 30, 50, 60) }
    val initialFpsIndex = remember(initialFps) {
        val idx = fpsOptions.indexOf(initialFps)
        if (idx >= 0) idx else 2 // default 30 FPS
    }
    var fpsIndex by remember { mutableFloatStateOf(initialFpsIndex.toFloat()) }
    val currentFps = fpsOptions[fpsIndex.roundToInt().coerceIn(0, 4)]

    val qualityOptions = remember {
        listOf(
            Quality.LOW to "Low",
            Quality.MEDIUM to "Medium",
            Quality.HIGH to "High",
            Quality.ULTRA to "Ultra",
            Quality.EXTREME to "Extreme"
        )
    }
    val initialQualityIndex = remember(exportAspect, initialBitrateBps, initialResolution, initialFps) {
        if (initialBitrateBps != null && initialBitrateBps > 0) {
            val diffs = qualityOptions.mapIndexed { idx, q ->
                val spec = OutputSpec(exportAspect, initialResolution, initialFps, q.first, OutCodec.AVC)
                val s = spec.size()
                val bps = BitrateTable.videoBps(s.w, s.h, spec.fps, spec.quality, spec.codec)
                idx to kotlin.math.abs(bps - initialBitrateBps)
            }
            diffs.minByOrNull { it.second }?.first ?: 2
        } else {
            2 // default High
        }
    }
    var qualityIndex by remember { mutableFloatStateOf(initialQualityIndex.toFloat()) }
    val currentQualityPair = qualityOptions[qualityIndex.roundToInt().coerceIn(0, 4)]
    val currentQuality = currentQualityPair.first
    val currentQualityLabel = currentQualityPair.second

    val candidateSpec = remember(exportAspect, currentResolution, currentFps, currentQuality) {
        OutputSpec(exportAspect, currentResolution, currentFps, currentQuality, OutCodec.AVC)
    }
    val targetBitrateBps = remember(candidateSpec) {
        val s = candidateSpec.size()
        BitrateTable.videoBps(s.w, s.h, candidateSpec.fps, candidateSpec.quality, candidateSpec.codec)
    }
    val bitrateMbps = targetBitrateBps / 1_000_000f

    val presetCapability = remember(capabilityReport, currentResolution, currentFps) {
        capabilityReport?.lookup(currentResolution, currentFps)
    }
    val canExportPreset = presetCapability?.isSupported ?: true

    val estimatedSizeBytes = remember(targetBitrateBps, totalDurationMs) {
        ExportEstimator.sizeBytes(targetBitrateBps, totalDurationMs)
    }
    val approxSizeMb = estimatedSizeBytes.toDouble() / (1024.0 * 1024.0)
    val formattedDuration = remember(totalDurationMs) {
        String.format(Locale.US, "%02d:%02d", totalDurationMs / 60000L, (totalDurationMs % 60000L) / 1000L)
    }

    BackHandler { onDismiss() }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onDismiss,
        scrimColor = Color.Black.copy(alpha = 0.45f),
        wrapContentHeight = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 10.dp)
        ) {
            // Top Header: Cancel (✕), Title ("Export Settings"), and Export button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = "Export Settings",
                    color = Color.White,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold
                )

                FlowCutGradientButton(
                    onClick = {
                        onStartExport(currentResolution, currentFps, targetBitrateBps)
                    },
                    enabled = canExportPreset,
                    modifier = Modifier.height(32.dp),
                    shape = FlowCutShapes.Control,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Export",
                        tint = Color.White,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Export",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // All 3 sliders + compact plain-text export summary
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Slider 1 — Resolution (Quality)
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Resolution",
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = currentResolutionLabel,
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    FlowCutSlider(
                        value = resolutionIndex,
                        onValueChange = { newVal ->
                            resolutionIndex = newVal
                        },
                        valueRange = 0f..4f,
                        steps = 3,
                        valueLabel = currentResolutionLabel,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        resolutionOptions.forEachIndexed { idx, pair ->
                            val isSelected = idx == resolutionIndex.roundToInt().coerceIn(0, 4)

                            Text(
                                text = pair.second,
                                color = if (isSelected) Color.White else Color.White.copy(alpha = 0.6f),
                                fontSize = 10.5.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }

                // Slider 2 — Frame Rate (FPS)
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Frame Rate",
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${currentFps} FPS",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    FlowCutSlider(
                        value = fpsIndex,
                        onValueChange = { newVal ->
                            fpsIndex = newVal
                        },
                        valueRange = 0f..4f,
                        steps = 3,
                        valueLabel = "$currentFps",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        fpsOptions.forEachIndexed { idx, fpsVal ->
                            val isSelected = idx == fpsIndex.roundToInt().coerceIn(0, 4)

                            Text(
                                text = "$fpsVal",
                                color = if (isSelected) Color.White else Color.White.copy(alpha = 0.6f),
                                fontSize = 10.5.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }

                // Slider 3 — Quality / Bitrate
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Quality",
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "$currentQualityLabel • ${String.format(Locale.US, "%.1f", bitrateMbps)} Mbps",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    FlowCutSlider(
                        value = qualityIndex,
                        onValueChange = { newVal ->
                            qualityIndex = newVal
                        },
                        valueRange = 0f..4f,
                        steps = 3,
                        valueLabel = currentQualityLabel,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        qualityOptions.forEachIndexed { idx, qPair ->
                            val isSelected = idx == qualityIndex.roundToInt().coerceIn(0, 4)

                            Text(
                                text = qPair.second,
                                color = if (isSelected) Color.White else Color.White.copy(alpha = 0.6f),
                                fontSize = 10.5.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }

                // Honest device-capability status line (never fakes support or silently downgrades)
                val capabilityMessage: Pair<String, Color>? = when (presetCapability?.supportTier) {
                    PresetSupportTier.UNSUPPORTED -> {
                        val reason = presetCapability.detailReason
                            ?: "Not supported by hardware or software encoders on this device."
                        reason to Color(0xFFF26D6D)
                    }
                    PresetSupportTier.SOFTWARE_FALLBACK -> {
                        val reason = presetCapability.detailReason
                            ?: "Software encoding will be used at ${com.flowcut.app.engine.export.Resolutions.label(currentResolution)} ${currentFps} FPS (may take longer)"
                        reason to Color(0xFFE5B84B).copy(alpha = 0.85f)
                    }
                    else -> null
                }
                if (capabilityMessage != null) {
                    Text(
                        text = capabilityMessage.first,
                        color = capabilityMessage.second,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Normal,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp)
                    )
                }

                // Compact plain-text export details (Duration & Estimated Size) with no box or background
                Text(
                    text = "Duration: $formattedDuration  •  Est. Size: ~${String.format(Locale.US, "%.1f", approxSizeMb)} MB",
                    color = Color.White.copy(alpha = 0.62f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                )
            }
        }
    }
}

/**
 * Dedicated Full-Screen ExportScreen (AppScreen.EXPORT)
 * Studio Dark Theme (#0E0F13), Center Visual Card with Cover Thumbnail & Animated Progress Ring,
 * Dynamic State Handling (Exporting, Done, Failed), and BackHandler.
 */
@Composable
fun ExportScreen(
    uiState: EditorUiState,
    aspectRatioMode: AspectRatioMode = AspectRatioMode.RATIO_9_16,
    onBackClick: () -> Unit,
    onPauseExport: () -> Unit = {},
    onResumeExport: () -> Unit = {},
    onCancelExport: (reason: String) -> Unit,
    onRetryExport: () -> Unit,
    onShareExport: () -> Unit
) {
    var showCancelConfirmDialog by remember { mutableStateOf(false) }

    fun handleBackOrCancel() {
        val currentState = uiState.exportState
        if (currentState is ExportState.Exporting || currentState is ExportState.Paused) {
            showCancelConfirmDialog = true
        } else {
            onBackClick()
        }
    }

    BackHandler(enabled = true) {
        handleBackOrCancel()
    }

    // Load the user's real edited video preview frame off the main thread
    var editedPreviewBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(uiState.project.clips) {
        val firstClip = uiState.project.clips.firstOrNull()
        if (firstClip != null) {
            var loaded: android.graphics.Bitmap? = null
            try {
                loaded = withContext(Dispatchers.IO) {
                    LithographyExportBridge.loadEditedPreviewFrame(firstClip, targetMaxDim = 360)
                }
                val previous = editedPreviewBitmap
                editedPreviewBitmap = loaded
                loaded = null
                if (previous != null && previous !== editedPreviewBitmap && !previous.isRecycled) {
                    previous.recycle()
                }
            } finally {
                if (loaded != null && !loaded.isRecycled) {
                    loaded.recycle()
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            editedPreviewBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            editedPreviewBitmap = null
        }
    }

    val state = uiState.exportState
    val lithographyStatus = remember(state, uiState.exportErrorMessage) {
        LithographyExportBridge.mapExportStateToStatus(state, uiState.exportErrorMessage)
    }

    // Preserve the exact real progress reached if export is cancelled or fails midway
    var lastRealProgress by remember { mutableFloatStateOf(0f) }
    val realProgress = when (state) {
        is ExportState.Exporting -> {
            val p = state.progress.coerceIn(0f, 1f)
            lastRealProgress = p
            p
        }
        is ExportState.Paused -> {
            val p = state.progress.coerceIn(0f, 1f)
            lastRealProgress = p
            p
        }
        is ExportState.Done -> {
            lastRealProgress = 1f
            1f
        }
        is ExportState.Failed -> lastRealProgress
        is ExportState.Ready -> {
            lastRealProgress = 0f
            0f
        }
    }

    val titleText = when (lithographyStatus) {
        LithographyStatus.SCANNING -> "Exporting"
        LithographyStatus.PAUSED -> "Export Paused"
        LithographyStatus.COMPLETED -> "Export Complete"
        LithographyStatus.CANCELLED -> "Export Cancelled"
        LithographyStatus.ERROR -> "Export Failed"
        LithographyStatus.IDLE -> "Export"
    }

    val targetBitrate = if (uiState.exportBitrateBps > 0) {
        uiState.exportBitrateBps
    } else {
        EditorViewModel.calculateTargetBitrateBps(
            uiState.exportResolution,
            uiState.exportFps,
            uiState.exportBitratePreset
        )
    }
    val bitrateMbps = targetBitrate / 1_000_000f

    val surfaceObsidian = Color(0xFF0A0B0E)
    val tonalSurface = Color(0xFF151821)
    val buttonShape = FlowCutShapes.Control

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaceObsidian)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 1. Minimal Industrial Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .height(44.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { handleBackOrCancel() },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = Color(0xFFE8ECF4)
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Text(
                    text = titleText,
                    color = Color(0xFFF3F6FA),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.2.sp
                )
            }

            // 2. Full-Width Borderless Lithography Animation Stage (100% horizontal screen width, zero border/outline)
            LithographyExportCanvas(
                progress = realProgress,
                status = lithographyStatus,
                sourceFrame = editedPreviewBitmap,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )

            // 3. Minimal Industrial-Tech Bottom Controls Panel (no unnecessary borders, pills, or excess rounding)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Unboxed export specification metadata
                Text(
                    text = "${uiState.exportResolution}p  ·  ${uiState.exportFps} FPS  ·  ${String.format(Locale.US, "%.1f", bitrateMbps)} Mbps",
                    color = Color(0xFF8C96A8),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.3.sp,
                    textAlign = TextAlign.Center
                )

                val fallbackNotice = uiState.exportFallbackNotice ?: ExportCoordinator.fallbackNotice
                if (fallbackNotice != null) {
                    Text(
                        text = fallbackNotice,
                        color = Color(0xFFE5B84B),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center
                    )
                }

                when (state) {
                    is ExportState.Exporting -> {
                        FlowCutGradientProgressBar(
                            progress = realProgress,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp),
                            trackColor = Color(0xFF1C202B),
                            shape = RoundedCornerShape(2.dp)
                        )

                        val phaseText = uiState.exportPhaseLabel ?: "Rendering & encoding"
                        val etaText = uiState.exportEtaLabel
                        val liveStatusLine = if (etaText != null) "$phaseText  ·  $etaText" else phaseText
                        Text(
                            text = liveStatusLine,
                            color = Color(0xFFA6B0C2),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center
                        )

                        Text(
                            text = "Keep the app open until export finishes",
                            color = Color(0xFF6B7486),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Normal,
                            textAlign = TextAlign.Center
                        )

                        Spacer(modifier = Modifier.height(2.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ExportTonalActionButton(
                                text = "Pause",
                                textColor = Color(0xFFE5EAF2),
                                containerColor = tonalSurface,
                                shape = buttonShape,
                                onClick = onPauseExport,
                                modifier = Modifier.weight(1f)
                            )
                            ExportTonalActionButton(
                                text = "Cancel",
                                textColor = Color(0xFFEF5350),
                                containerColor = tonalSurface,
                                shape = buttonShape,
                                onClick = { handleBackOrCancel() },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    is ExportState.Paused -> {
                        FlowCutGradientProgressBar(
                            progress = realProgress,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp),
                            trackColor = Color(0xFF1C202B),
                            shape = RoundedCornerShape(2.dp)
                        )

                        Text(
                            text = "Export paused — tap Resume to continue",
                            color = Color(0xFFA6B0C2),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center
                        )

                        Spacer(modifier = Modifier.height(2.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FlowCutGradientButton(
                                onClick = onResumeExport,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp),
                                shape = buttonShape
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = "Resume",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Resume",
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            ExportTonalActionButton(
                                text = "Cancel",
                                textColor = Color(0xFFEF5350),
                                containerColor = tonalSurface,
                                shape = buttonShape,
                                onClick = { handleBackOrCancel() },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    is ExportState.Done -> {
                        val verifiedSummary = uiState.exportVerifiedSummary ?: ExportCoordinator.lastVerification?.summaryLabel()
                        if (verifiedSummary != null) {
                            Text(
                                text = verifiedSummary,
                                color = Color(0xFF66BB6A),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                textAlign = TextAlign.Center
                            )
                        }
                        Text(
                            text = "Saved to Movies/FlowCut",
                            color = Color(0xFF9EA8B8),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )

                        Spacer(modifier = Modifier.height(2.dp))

                        FlowCutGradientButton(
                            onClick = onShareExport,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = buttonShape
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = "Share",
                                tint = Color.White,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Share Video",
                                color = Color.White,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        ExportTonalActionButton(
                            text = "Back to Editor",
                            textColor = Color(0xFFE5EAF2),
                            containerColor = tonalSurface,
                            shape = buttonShape,
                            onClick = onBackClick
                        )
                    }

                    is ExportState.Failed -> {
                        Text(
                            text = uiState.exportErrorMessage ?: "Export was stopped. Try again.",
                            color = Color(0xFFF26D6D),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Normal,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 8.dp)
                        )

                        Spacer(modifier = Modifier.height(2.dp))

                        FlowCutGradientButton(
                            onClick = onRetryExport,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = buttonShape
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Retry",
                                tint = Color.White,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Retry Export",
                                color = Color.White,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        ExportTonalActionButton(
                            text = "Back to Editor",
                            textColor = Color(0xFFE5EAF2),
                            containerColor = tonalSurface,
                            shape = buttonShape,
                            onClick = onBackClick
                        )
                    }

                    else -> {
                        ExportTonalActionButton(
                            text = "Back to Editor",
                            textColor = Color(0xFFE5EAF2),
                            containerColor = tonalSurface,
                            shape = buttonShape,
                            onClick = onBackClick
                        )
                    }
                }
            }
        }

        if (showCancelConfirmDialog) {
            FlowCutDialog(
                onDismissRequest = { showCancelConfirmDialog = false },
                title = "Cancel Export?",
                message = "Your video is still exporting. Stop exporting and return to the editor?",
                confirmAction = FlowCutDialogAction(
                    label = "Cancel Export",
                    role = FlowCutDialogActionRole.DESTRUCTIVE,
                    onClick = {
                        showCancelConfirmDialog = false
                        onCancelExport("Export cancelled by user")
                        onBackClick()
                    }
                ),
                dismissAction = FlowCutDialogAction(
                    label = "Continue",
                    role = FlowCutDialogActionRole.NEUTRAL,
                    onClick = { showCancelConfirmDialog = false }
                )
            )
        }
    }
}

@Composable
private fun ExportTonalActionButton(
    text: String,
    textColor: Color,
    containerColor: Color,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth()
) {
    Box(
        modifier = modifier
            .height(46.dp)
            .clip(shape)
            .background(containerColor, shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
