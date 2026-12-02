package com.flowcut.app.ui

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flowcut.app.storage.PreEditSelectionLogic
import com.flowcut.app.storage.PreEditSessionState
import com.flowcut.app.storage.PreEditVideoItem
import com.flowcut.app.storage.TrimRangeMs
import com.flowcut.app.storage.TrimSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val FILMSTRIP_FRAME_COUNT = 10
private const val FILMSTRIP_CACHE_MAX_VIDEOS = 4

/**
 * Clean, minimal Select & Trim Clips screen opened before the Main Editor whenever an imported
 * video exceeds 15 minutes or a multi-clip batch exceeds the 15-minute timeline limit.
 *
 * Layout hierarchy (top to bottom):
 * 1. Top Bar: Back, Title, primary Import / Add CTA
 * 2. Budget Strip: Selected duration / 15:00 limit + slim progress track + optional notice
 * 3. Uncluttered Preview Stage: Full-height centered video preview
 * 4. Playback Bar: Play/Pause, live playhead timecode, active selection length
 * 5. Feature Action Bar: Distinct, evenly styled buttons for Dual Trim & Include/Exclude
 * 6. Focused Trim Timeline: Single spacious filmstrip with left/right handles & slide window
 * 7. Multi-Clip Strip (only when >1 video): Minimal numbered thumbnails preserving import order
 */
@Composable
fun PreEditCanvasScreen(
    session: PreEditSessionState,
    onBackClick: () -> Unit,
    onConfirmImport: () -> Unit,
    onSelectVideo: (Int) -> Unit,
    onSelectSlot: (TrimSlot) -> Unit,
    onUpdateRange: (videoIndex: Int, slot: TrimSlot, startMs: Long, endMs: Long, anchorIsLeft: Boolean?) -> Unit,
    onSlideRange: (videoIndex: Int, slot: TrimSlot, deltaMs: Long) -> Unit,
    onEnableSecondaryTrim: (videoIndex: Int) -> Unit,
    onDisableSecondaryTrim: (videoIndex: Int) -> Unit,
    onToggleIncludeVideo: (videoIndex: Int) -> Unit,
    onClearNotice: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val activeItem = session.activeItem
    val activeCandidate = activeItem?.candidate
    val activeRange = remember(activeItem, session.activeSlot) {
        PreEditCanvasUiModel.activeRange(activeItem, session.activeSlot)
    }
    val ghostRange = remember(activeItem, session.activeSlot) {
        PreEditCanvasUiModel.siblingGhostRange(activeItem, session.activeSlot)
    }
    val headerState = remember(session) { PreEditCanvasUiModel.buildHeader(session) }

    var isPlaying by remember { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }
    var playheadMs by remember { mutableLongStateOf(activeRange.startMs) }
    var playerPrepared by remember { mutableStateOf(false) }
    var mediaPlayerRef by remember { mutableStateOf<MediaPlayer?>(null) }
    var activeSurfaceRef by remember { mutableStateOf<Surface?>(null) }
    var lastScrubSeekUptimeMs by remember { mutableLongStateOf(0L) }

    val currentActiveRange by rememberUpdatedState(activeRange)
    val currentIsPlaying by rememberUpdatedState(isPlaying)
    val currentIsScrubbing by rememberUpdatedState(isScrubbing)

    val filmstripCache = remember { mutableStateMapOf<String, List<ImageBitmap?>>() }
    val filmstripOrder = remember { mutableListOf<String>() }
    val queueThumbCache = remember { mutableStateMapOf<String, ImageBitmap>() }

    fun seekPlayer(targetMs: Long, exact: Boolean) {
        val mp = mediaPlayerRef ?: return
        if (!playerPrepared) return
        val clamped = targetMs.coerceIn(0L, (activeCandidate?.durationMs ?: targetMs).coerceAtLeast(0L))
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val mode = if (exact) MediaPlayer.SEEK_CLOSEST else MediaPlayer.SEEK_PREVIOUS_SYNC
                mp.seekTo(clamped, mode)
            } else {
                mp.seekTo(clamped.toInt())
            }
        } catch (_: Throwable) {}
    }

    fun requestScrubSeek(targetMs: Long) {
        playheadMs = targetMs
        val now = SystemClock.uptimeMillis()
        if (now - lastScrubSeekUptimeMs >= 55L) {
            lastScrubSeekUptimeMs = now
            seekPlayer(targetMs, exact = false)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                isPlaying = false
                try {
                    if (mediaPlayerRef?.isPlaying == true) mediaPlayerRef?.pause()
                } catch (_: Throwable) {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(activeCandidate?.uriString) {
        isPlaying = false
        playerPrepared = false
        val uriStr = activeCandidate?.uriString
        var mp: MediaPlayer? = null
        if (uriStr != null) {
            playheadMs = activeRange.startMs
            try {
                mp = MediaPlayer().apply {
                    setDataSource(context, Uri.parse(uriStr))
                    setOnPreparedListener { preparedPlayer ->
                        playerPrepared = true
                        activeSurfaceRef?.let { surf ->
                            if (surf.isValid) {
                                try { preparedPlayer.setSurface(surf) } catch (_: Throwable) {}
                            }
                        }
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                preparedPlayer.seekTo(currentActiveRange.startMs, MediaPlayer.SEEK_CLOSEST)
                            } else {
                                preparedPlayer.seekTo(currentActiveRange.startMs.toInt())
                            }
                        } catch (_: Throwable) {}
                    }
                    setOnCompletionListener {
                        isPlaying = false
                        playheadMs = currentActiveRange.startMs
                        seekPlayer(currentActiveRange.startMs, exact = true)
                    }
                    setOnErrorListener { _, _, _ ->
                        isPlaying = false
                        true
                    }
                    prepareAsync()
                }
                mediaPlayerRef = mp
            } catch (_: Throwable) {
                try { mp?.release() } catch (_: Throwable) {}
                mediaPlayerRef = null
            }
        }
        onDispose {
            isPlaying = false
            playerPrepared = false
            mediaPlayerRef = null
            try { mp?.stop() } catch (_: Throwable) {}
            try { mp?.release() } catch (_: Throwable) {}
        }
    }

    LaunchedEffect(session.activeVideoIndex, session.activeSlot) {
        isPlaying = false
        try {
            if (mediaPlayerRef?.isPlaying == true) mediaPlayerRef?.pause()
        } catch (_: Throwable) {}
        playheadMs = activeRange.startMs
        if (playerPrepared) {
            seekPlayer(activeRange.startMs, exact = true)
        }
    }

    LaunchedEffect(isPlaying, playerPrepared, activeCandidate?.uriString) {
        val mp = mediaPlayerRef
        if (!isPlaying || !playerPrepared || mp == null) {
            try {
                if (mp?.isPlaying == true) mp.pause()
            } catch (_: Throwable) {}
            return@LaunchedEffect
        }

        val startRange = currentActiveRange
        if (playheadMs < startRange.startMs || playheadMs >= startRange.endMs - 80L) {
            playheadMs = startRange.startMs
            seekPlayer(startRange.startMs, exact = true)
        }
        try {
            mp.start()
        } catch (_: Throwable) {
            isPlaying = false
            return@LaunchedEffect
        }

        var lastLoopSeekUptimeMs = 0L
        while (isActive && currentIsPlaying) {
            if (currentIsScrubbing) {
                try { if (mp.isPlaying) mp.pause() } catch (_: Throwable) {}
                isPlaying = false
                break
            }
            val r = currentActiveRange
            val pos = try { mp.currentPosition.toLong() } catch (_: Throwable) { playheadMs }
            val now = SystemClock.uptimeMillis()
            if (pos >= r.endMs && now - lastLoopSeekUptimeMs >= 180L) {
                lastLoopSeekUptimeMs = now
                playheadMs = r.startMs
                seekPlayer(r.startMs, exact = true)
            } else if (now - lastLoopSeekUptimeMs >= 180L) {
                playheadMs = pos.coerceIn(r.startMs, r.endMs)
            }
            delay(33L)
        }
    }

    LaunchedEffect(activeCandidate?.uriString) {
        val cand = activeCandidate ?: return@LaunchedEffect
        val key = cand.uriString
        if (filmstripCache.containsKey(key)) return@LaunchedEffect

        filmstripCache[key] = List(FILMSTRIP_FRAME_COUNT) { null }
        filmstripOrder.remove(key)
        filmstripOrder.add(key)
        while (filmstripOrder.size > FILMSTRIP_CACHE_MAX_VIDEOS) {
            val oldest = filmstripOrder.removeAt(0)
            if (oldest != key) filmstripCache.remove(oldest)
        }

        val decoded = withContext(Dispatchers.IO) {
            decodeFilmstripThumbnails(
                context = context,
                uri = Uri.parse(key),
                durationMs = cand.durationMs,
                count = FILMSTRIP_FRAME_COUNT,
                thumbW = 112,
                thumbH = 68
            )
        }
        if (isActive) {
            filmstripCache[key] = decoded
            decoded.firstOrNull()?.let { first ->
                if (!queueThumbCache.containsKey(key)) {
                    queueThumbCache[key] = first
                }
            }
        }
    }

    LaunchedEffect(session.items.map { it.candidate.uriString }) {
        if (session.items.size <= 1) return@LaunchedEffect
        for (item in session.items) {
            val key = item.candidate.uriString
            if (queueThumbCache.containsKey(key)) continue
            val thumb = withContext(Dispatchers.IO) {
                decodeSingleThumbnail(context, Uri.parse(key), thumbW = 96, thumbH = 96)
            }
            if (isActive && thumb != null) {
                queueThumbCache[key] = thumb
            }
        }
    }

    val togglePlayback = {
        if (activeItem?.included == true && playerPrepared) {
            isPlaying = !isPlaying
        }
    }

    val dividerColor = colors.border.copy(alpha = 0.45f)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 1. Top Bar
        PreEditTopBar(
            state = headerState,
            onBackClick = onBackClick,
            onConfirmImport = onConfirmImport
        )
        HorizontalDivider(thickness = 1.dp, color = dividerColor)

        // 2. Minimal Budget Progress Strip + Optional Inline Notice
        PreEditBudgetStrip(
            state = headerState,
            notice = session.limitNotice,
            onClearNotice = onClearNotice
        )

        // 3. Unobstructed Video Preview Stage
        PreEditPreviewStage(
            activeItem = activeItem,
            isPlaying = isPlaying,
            canIncludeClip = !session.isDurationLimitReached && session.remainingClipSlots >= 1,
            onTogglePlayback = togglePlayback,
            onIncludeClip = { onToggleIncludeVideo(session.activeVideoIndex) },
            onSurfaceAvailable = { surf ->
                activeSurfaceRef?.release()
                activeSurfaceRef = surf
                try {
                    mediaPlayerRef?.setSurface(surf)
                    if (playerPrepared) {
                        seekPlayer(playheadMs, exact = true)
                    }
                } catch (_: Throwable) {}
            },
            onSurfaceDestroyed = {
                try { mediaPlayerRef?.setSurface(null) } catch (_: Throwable) {}
                activeSurfaceRef?.release()
                activeSurfaceRef = null
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )

        if (activeItem != null && activeCandidate != null) {
            val actionBarState = remember(session, activeItem) {
                PreEditCanvasUiModel.buildActionBar(session, activeItem)
            }
            val activeSlot = if (session.activeSlot == TrimSlot.SECONDARY && activeItem.secondaryRange != null) {
                TrimSlot.SECONDARY
            } else {
                TrimSlot.PRIMARY
            }
            val maxSpanMs = remember(session, activeSlot) {
                PreEditSelectionLogic.maxAllowedDurationForSlot(
                    state = session,
                    videoIndex = session.activeVideoIndex,
                    slot = activeSlot
                )
            }

            // 4. Playback & Timecode Bar
            HorizontalDivider(thickness = 1.dp, color = dividerColor)
            PreEditPlaybackBar(
                isIncluded = activeItem.included,
                isPlaying = isPlaying,
                playheadMs = playheadMs,
                sourceDurationMs = activeCandidate.durationMs,
                selectionDurationMs = activeRange.durationMs,
                onTogglePlay = togglePlayback
            )

            // 5. Dedicated Feature Action Bar (Separate buttons per action)
            HorizontalDivider(thickness = 1.dp, color = dividerColor)
            PreEditActionBar(
                state = actionBarState,
                onSelectSlot = onSelectSlot,
                onEnableSecondaryTrim = { onEnableSecondaryTrim(session.activeVideoIndex) },
                onDisableSecondaryTrim = { onDisableSecondaryTrim(session.activeVideoIndex) },
                onToggleInclude = { onToggleIncludeVideo(session.activeVideoIndex) }
            )

            // 6. Focused Single-Track Trim Timeline
            PreEditTrimSection(
                isIncluded = activeItem.included,
                hasDualCut = activeItem.secondaryRange != null,
                activeSlot = activeSlot,
                range = activeRange,
                ghostRange = ghostRange,
                videoDurationMs = activeCandidate.durationMs,
                maxSpanMs = maxSpanMs,
                playheadMs = playheadMs,
                thumbnails = filmstripCache[activeCandidate.uriString].orEmpty(),
                onRangeChange = { newStart, newEnd, anchorIsLeft ->
                    isScrubbing = true
                    isPlaying = false
                    onUpdateRange(session.activeVideoIndex, activeSlot, newStart, newEnd, anchorIsLeft)
                    val clampedEnd = newEnd.coerceAtMost(newStart + maxSpanMs)
                    val clampedStart = newStart.coerceAtLeast(newEnd - maxSpanMs)
                    val focusTime = if (anchorIsLeft == true) clampedStart else clampedEnd
                    requestScrubSeek(focusTime.coerceIn(0L, activeCandidate.durationMs))
                },
                onSlide = { deltaMs ->
                    isScrubbing = true
                    isPlaying = false
                    val prev = activeRange
                    onSlideRange(session.activeVideoIndex, activeSlot, deltaMs)
                    val clampedStart = (prev.startMs + deltaMs).coerceIn(
                        0L,
                        (activeCandidate.durationMs - prev.durationMs).coerceAtLeast(0L)
                    )
                    requestScrubSeek(clampedStart)
                },
                onDragEnd = {
                    isScrubbing = false
                    seekPlayer(playheadMs, exact = true)
                }
            )
        }

        // 7. Multi-Clip Selector Strip (only when more than 1 video is queued)
        if (session.items.size > 1) {
            HorizontalDivider(thickness = 1.dp, color = dividerColor)
            PreEditVideoQueueStrip(
                session = session,
                queueThumbCache = queueThumbCache,
                onSelectVideo = onSelectVideo
            )
        }
    }
}

@Composable
private fun PreEditTopBar(
    state: PreEditHeaderUiState,
    onBackClick: () -> Unit,
    onConfirmImport: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .background(colors.surface0)
            .padding(start = 4.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onBackClick,
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back",
                tint = colors.textPrimary
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = state.title,
                color = colors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (state.subtitle != null) {
                Text(
                    text = state.subtitle,
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        FlowCutGradientButton(
            onClick = onConfirmImport,
            enabled = state.canConfirm,
            shape = FlowCutShapes.Control,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
            modifier = Modifier.height(34.dp)
        ) {
            Text(
                text = state.ctaLabel,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun PreEditBudgetStrip(
    state: PreEditHeaderUiState,
    notice: String?,
    onClearNotice: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface0)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = state.budgetLabel,
                color = colors.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = state.remainingLabel,
                color = if (state.isLimitReached) colors.danger else colors.textSecondary,
                fontSize = 12.sp,
                fontWeight = if (state.isLimitReached) FontWeight.SemiBold else FontWeight.Normal
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(FlowCutShapes.Micro)
                .background(colors.surface2)
        ) {
            if (state.budgetProgress > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(state.budgetProgress)
                        .fillMaxHeight()
                        .background(if (state.isLimitReached) colors.danger else colors.accent)
                )
            }
        }

        if (!notice.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(FlowCutShapes.Control)
                    .background(colors.surface1)
                    .clickable { onClearNotice() }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = notice,
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss message",
                    tint = colors.textMuted,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}

@Composable
private fun PreEditPreviewStage(
    activeItem: PreEditVideoItem?,
    isPlaying: Boolean,
    canIncludeClip: Boolean,
    onTogglePlayback: () -> Unit,
    onIncludeClip: () -> Unit,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeCandidate = activeItem?.candidate
    Box(
        modifier = modifier
            .background(Color.Black)
            .clickable(enabled = activeItem?.included == true) { onTogglePlayback() },
        contentAlignment = Alignment.Center
    ) {
        if (activeCandidate != null) {
            val aspect = remember(activeCandidate.displayWidth, activeCandidate.displayHeight) {
                if (activeCandidate.displayWidth > 0 && activeCandidate.displayHeight > 0) {
                    (activeCandidate.displayWidth.toFloat() / activeCandidate.displayHeight.toFloat())
                        .coerceIn(0.45f, 2.2f)
                } else {
                    9f / 16f
                }
            }

            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .aspectRatio(aspect)
                    .clip(FlowCutShapes.Control)
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = true
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    onSurfaceAvailable(Surface(st))
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    onSurfaceDestroyed()
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    }
                )

                if (activeItem.included && !isPlaying) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(FlowCutShapes.Control)
                            .background(Color(0x88000000)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Play selection",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                } else if (!activeItem.included) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xB8000000)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(horizontal = 20.dp)
                        ) {
                            Text(
                                text = "Clip Excluded",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Include this clip to trim and preview it",
                                color = Color(0xFFB4BDCB),
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            FlowCutGradientButton(
                                onClick = onIncludeClip,
                                enabled = canIncludeClip,
                                shape = FlowCutShapes.Control,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text(
                                    text = "Include Clip",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreEditPlaybackBar(
    isIncluded: Boolean,
    isPlaying: Boolean,
    playheadMs: Long,
    sourceDurationMs: Long,
    selectionDurationMs: Long,
    onTogglePlay: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(colors.surface0)
            .padding(start = 8.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onTogglePlay,
            enabled = isIncluded,
            modifier = Modifier.size(40.dp)
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (isPlaying) "Pause" else "Play",
                tint = if (isIncluded) colors.textPrimary else colors.textMuted,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = PreEditSelectionLogic.formatPreciseTimeMs(playheadMs),
            color = if (isIncluded) colors.textPrimary else colors.textMuted,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = " / ${PreEditSelectionLogic.formatTimeMs(sourceDurationMs)}",
            color = colors.textMuted,
            fontSize = 12.sp
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = if (isIncluded) {
                "Selection ${PreEditSelectionLogic.formatTimeMs(selectionDurationMs)}"
            } else {
                "Excluded"
            },
            color = if (isIncluded) colors.accent else colors.textMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PreEditActionBar(
    state: PreEditActionBarUiState,
    onSelectSlot: (TrimSlot) -> Unit,
    onEnableSecondaryTrim: () -> Unit,
    onDisableSecondaryTrim: () -> Unit,
    onToggleInclude: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface1)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.isClipIncluded) {
                if (!state.hasSecondaryCut) {
                    PreEditFeatureButton(
                        label = "Add 2nd Cut",
                        icon = Icons.Rounded.ContentCut,
                        selected = false,
                        dimmed = !state.canPotentiallyAddSecondCut,
                        onClick = onEnableSecondaryTrim
                    )
                } else {
                    PreEditFeatureButton(
                        label = "Part 1",
                        selected = state.activeSlot == TrimSlot.PRIMARY,
                        onClick = { onSelectSlot(TrimSlot.PRIMARY) }
                    )
                    PreEditFeatureButton(
                        label = "Part 2",
                        selected = state.activeSlot == TrimSlot.SECONDARY,
                        onClick = { onSelectSlot(TrimSlot.SECONDARY) }
                    )
                    PreEditFeatureButton(
                        label = "Remove 2nd",
                        icon = Icons.Rounded.DeleteOutline,
                        selected = false,
                        onClick = onDisableSecondaryTrim
                    )
                }
            } else {
                Text(
                    text = "Trimming disabled while excluded",
                    color = colors.textMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (state.showIncludeExcludeButton) {
            Spacer(modifier = Modifier.width(8.dp))
            PreEditFeatureButton(
                label = state.includeExcludeLabel,
                icon = if (state.isClipIncluded) {
                    Icons.Rounded.RemoveCircleOutline
                } else {
                    Icons.Rounded.AddCircleOutline
                },
                selected = !state.isClipIncluded,
                onClick = onToggleInclude
            )
        }
    }
}

@Composable
private fun PreEditFeatureButton(
    label: String,
    onClick: () -> Unit,
    icon: ImageVector? = null,
    selected: Boolean = false,
    dimmed: Boolean = false
) {
    val colors = FlowCutTheme.colors
    val containerColor = if (selected) colors.accent else colors.surface2
    val contentColor = if (selected) colors.onAccent else colors.textPrimary

    Row(
        modifier = Modifier
            .height(34.dp)
            .alpha(if (dimmed) 0.5f else 1f)
            .clip(FlowCutShapes.Control)
            .background(containerColor, FlowCutShapes.Control)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(15.dp)
            )
        }
        Text(
            text = label,
            color = contentColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
private fun PreEditTrimSection(
    isIncluded: Boolean,
    hasDualCut: Boolean,
    activeSlot: TrimSlot,
    range: TrimRangeMs,
    ghostRange: TrimRangeMs?,
    videoDurationMs: Long,
    maxSpanMs: Long,
    playheadMs: Long,
    thumbnails: List<ImageBitmap?>,
    onRangeChange: (newStartMs: Long, newEndMs: Long, anchorIsLeft: Boolean?) -> Unit,
    onSlide: (deltaMs: Long) -> Unit,
    onDragEnd: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface1)
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
    ) {
        if (isIncluded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Start ${PreEditSelectionLogic.formatTimeMs(range.startMs)}",
                    color = colors.textSecondary,
                    fontSize = 11.5.sp
                )
                val centerLabel = if (hasDualCut) {
                    val slotName = if (activeSlot == TrimSlot.PRIMARY) "Part 1" else "Part 2"
                    "$slotName · ${PreEditSelectionLogic.formatTimeMs(range.durationMs)}"
                } else {
                    PreEditSelectionLogic.formatTimeMs(range.durationMs)
                }
                Text(
                    text = centerLabel,
                    color = colors.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "End ${PreEditSelectionLogic.formatTimeMs(range.endMs)}",
                    color = colors.textSecondary,
                    fontSize = 11.5.sp
                )
            }

            PreEditTrimTrackCanvas(
                startMs = range.startMs,
                endMs = range.endMs,
                videoDurationMs = videoDurationMs,
                maxSpanMs = maxSpanMs,
                accentColor = colors.accent,
                ghostRange = ghostRange,
                playheadMs = playheadMs,
                thumbnails = thumbnails,
                onRangeChange = onRangeChange,
                onSlide = onSlide,
                onDragEnd = onDragEnd
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(74.dp)
                    .clip(FlowCutShapes.Control)
                    .background(colors.surface0.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Tap Include to select a trim range for this clip",
                    color = colors.textMuted,
                    fontSize = 12.sp
                )
            }
        }
    }
}

/**
 * Interactive filmstrip trim timeline supporting left handle drag, right handle drag,
 * center window slide, and a subtle sibling indicator when Dual Trim is active.
 */
@Composable
private fun PreEditTrimTrackCanvas(
    startMs: Long,
    endMs: Long,
    videoDurationMs: Long,
    maxSpanMs: Long,
    accentColor: Color,
    ghostRange: TrimRangeMs?,
    playheadMs: Long?,
    thumbnails: List<ImageBitmap?>,
    onRangeChange: (newStartMs: Long, newEndMs: Long, anchorIsLeft: Boolean?) -> Unit,
    onSlide: (deltaMs: Long) -> Unit,
    onDragEnd: () -> Unit,
    trackMarginDp: Dp = 14.dp,
    trackHeightDp: Dp = 46.dp
) {
    val density = LocalDensity.current.density
    val colors = FlowCutTheme.colors
    val currentStartMs by rememberUpdatedState(startMs)
    val currentEndMs by rememberUpdatedState(endMs)
    val currentVideoDurMs by rememberUpdatedState(videoDurationMs)
    val currentMaxSpanMs by rememberUpdatedState(maxSpanMs)
    val currentOnRangeChange by rememberUpdatedState(onRangeChange)
    val currentOnSlide by rememberUpdatedState(onSlide)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)

    // -1 = left handle, 1 = right handle, 2 = slide body, 0 = idle
    var dragMode by remember { mutableIntStateOf(0) }

    val selectionStroke = remember(density) { Stroke(width = 2.dp.value * density) }
    val chevronStroke = remember(density) { Stroke(width = 1.8f * density, cap = StrokeCap.Round) }
    val handleWidthPx = remember(density) { 14f * density }
    val handleHeightPx = remember(density) { 36f * density }
    val handleCornerRadiusPx = remember(density) { 5f * density }
    val handleHitRadiusPx = remember(density) { 30f * density }
    val cornerRadiusPx = remember(density) { 6f * density }
    val chevronHalfWPx = remember(density) { 2.2f * density }
    val chevronHalfHPx = remember(density) { 5f * density }

    val trackOutlinePath = remember { Path() }
    val leftHandlePath = remember { Path() }
    val rightHandlePath = remember { Path() }
    val leftChevronPath = remember { Path() }
    val rightChevronPath = remember { Path() }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .systemGestureExclusion()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)

                    val safeDur = maxOf(1L, currentVideoDurMs)
                    val trackMarginPx = trackMarginDp.toPx()
                    val trackW = maxOf(1f, size.width - 2f * trackMarginPx)

                    val initStart = currentStartMs
                    val initEnd = currentEndMs
                    val sLeftX = trackMarginPx + ((initStart.toDouble() / safeDur) * trackW).toFloat()
                    val sRightX = trackMarginPx + ((initEnd.toDouble() / safeDur) * trackW).toFloat()

                    val leftCenterX = sLeftX - handleWidthPx / 2f
                    val rightCenterX = sRightX + handleWidthPx / 2f
                    val downX = down.position.x
                    val leftDist = abs(downX - leftCenterX)
                    val rightDist = abs(downX - rightCenterX)

                    val mode: Int = when {
                        leftDist <= handleHitRadiusPx && rightDist <= handleHitRadiusPx ->
                            if (leftDist <= rightDist) -1 else 1
                        leftDist <= handleHitRadiusPx -> -1
                        rightDist <= handleHitRadiusPx -> 1
                        downX in sLeftX..sRightX -> 2
                        downX < sLeftX -> -1
                        else -> 1
                    }

                    val startTouchX = downX
                    val touchSlopPx = viewConfiguration.touchSlop
                    var didExceedSlop = false
                    var lastStart = initStart
                    var lastEnd = initEnd
                    var lastSlideDelta = 0L
                    dragMode = mode

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val dx = change.position.x - startTouchX
                            if (!didExceedSlop) {
                                if (abs(dx) < touchSlopPx) continue
                                didExceedSlop = true
                            }

                            val dragDur = maxOf(1L, currentVideoDurMs)
                            val minDur = minOf(PreEditSelectionLogic.MIN_SEGMENT_MS, dragDur)
                            val maxSpan = currentMaxSpanMs.coerceIn(minDur, dragDur)
                            val deltaMs = ((dx / trackW).toDouble() * dragDur).roundToLong()

                            when (mode) {
                                -1 -> {
                                    val rawStart = (initStart + deltaMs).coerceIn(0L, maxOf(0L, initEnd - minDur))
                                    val effectiveStart = rawStart.coerceAtLeast(maxOf(0L, initEnd - maxSpan))
                                    val hitCap = rawStart < effectiveStart
                                    if (effectiveStart != lastStart || hitCap) {
                                        lastStart = effectiveStart
                                        currentOnRangeChange(rawStart, initEnd, true)
                                    }
                                }
                                1 -> {
                                    val rawEnd = (initEnd + deltaMs).coerceIn(minOf(dragDur, initStart + minDur), dragDur)
                                    val effectiveEnd = rawEnd.coerceAtMost(minOf(dragDur, initStart + maxSpan))
                                    val hitCap = rawEnd > effectiveEnd
                                    if (effectiveEnd != lastEnd || hitCap) {
                                        lastEnd = effectiveEnd
                                        currentOnRangeChange(initStart, rawEnd, false)
                                    }
                                }
                                2 -> {
                                    val stepDelta = deltaMs - lastSlideDelta
                                    if (stepDelta != 0L) {
                                        lastSlideDelta = deltaMs
                                        currentOnSlide(stepDelta)
                                    }
                                }
                            }
                            change.consume()
                        }
                    } finally {
                        dragMode = 0
                        if (didExceedSlop) {
                            currentOnDragEnd()
                        }
                    }
                }
            }
    ) {
        val safeDur = maxOf(1L, videoDurationMs)
        val trackMarginPx = trackMarginDp.toPx()
        val trackW = maxOf(1f, size.width - 2f * trackMarginPx)
        val trackH = trackHeightDp.toPx()
        val trackTop = (size.height - trackH) / 2f
        val trackBottom = trackTop + trackH
        val trackLeft = trackMarginPx
        val trackRight = trackLeft + trackW

        val sLeftX = trackLeft + ((startMs.toDouble() / safeDur) * trackW).toFloat().coerceIn(0f, trackW)
        val sRightX = trackLeft + ((endMs.toDouble() / safeDur) * trackW).toFloat().coerceIn(0f, trackW)

        trackOutlinePath.reset()
        trackOutlinePath.addRoundRect(
            RoundRect(
                left = trackLeft,
                top = trackTop,
                right = trackRight,
                bottom = trackBottom,
                cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
            )
        )

        clipPath(trackOutlinePath) {
            drawRect(
                color = colors.surface2,
                topLeft = Offset(trackLeft, trackTop),
                size = Size(trackW, trackH)
            )

            if (thumbnails.isNotEmpty()) {
                val count = thumbnails.size
                val tileW = trackW / count.toFloat()
                val dstTopInt = trackTop.roundToInt()
                val dstHeightInt = maxOf(1, ceil(trackH.toDouble()).toInt())
                for (i in 0 until count) {
                    val bmp = thumbnails[i]
                    val dstLeft = trackLeft + i * tileW
                    val dstLeftInt = dstLeft.roundToInt()
                    val dstRightInt = (trackLeft + (i + 1) * tileW).roundToInt()
                    val dstWidthInt = maxOf(1, dstRightInt - dstLeftInt)
                    if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                        val dstAspect = dstWidthInt.toFloat() / dstHeightInt.toFloat()
                        val bmpAspect = bmp.width.toFloat() / bmp.height.toFloat()
                        val srcW: Int
                        val srcH: Int
                        val srcX: Int
                        val srcY: Int
                        if (bmpAspect > dstAspect) {
                            srcH = bmp.height
                            srcW = (bmp.height * dstAspect).roundToInt().coerceIn(1, bmp.width)
                            srcX = ((bmp.width - srcW) / 2).coerceAtLeast(0)
                            srcY = 0
                        } else {
                            srcW = bmp.width
                            srcH = (bmp.width / dstAspect).roundToInt().coerceIn(1, bmp.height)
                            srcX = 0
                            srcY = ((bmp.height - srcH) / 2).coerceAtLeast(0)
                        }
                        drawImage(
                            image = bmp,
                            srcOffset = IntOffset(srcX, srcY),
                            srcSize = IntSize(srcW, srcH),
                            dstOffset = IntOffset(dstLeftInt, dstTopInt),
                            dstSize = IntSize(dstWidthInt, dstHeightInt)
                        )
                    } else {
                        drawRect(
                            color = if (i % 2 == 0) colors.surface2 else colors.surface1,
                            topLeft = Offset(dstLeft, trackTop),
                            size = Size(tileW + 0.5f, trackH)
                        )
                    }
                }
            }

            if (sLeftX > trackLeft) {
                drawRect(
                    color = Color(0xB8000000),
                    topLeft = Offset(trackLeft, trackTop),
                    size = Size(sLeftX - trackLeft, trackH)
                )
            }
            if (sRightX < trackRight) {
                drawRect(
                    color = Color(0xB8000000),
                    topLeft = Offset(sRightX, trackTop),
                    size = Size(trackRight - sRightX, trackH)
                )
            }

            // Subtle neutral highlight for the sibling Dual Trim selection on the same video
            if (ghostRange != null) {
                val gLeftX = trackLeft + ((ghostRange.startMs.toDouble() / safeDur) * trackW).toFloat().coerceIn(0f, trackW)
                val gRightX = trackLeft + ((ghostRange.endMs.toDouble() / safeDur) * trackW).toFloat().coerceIn(0f, trackW)
                if (gRightX > gLeftX + 2f) {
                    drawRect(
                        color = Color.White.copy(alpha = 0.16f),
                        topLeft = Offset(gLeftX, trackTop),
                        size = Size(gRightX - gLeftX, trackH)
                    )
                    drawRect(
                        color = Color.White.copy(alpha = 0.7f),
                        topLeft = Offset(gLeftX, trackBottom - 2.5f * density),
                        size = Size(gRightX - gLeftX, 2.5f * density)
                    )
                }
            }

            if (playheadMs != null) {
                val playX = (trackLeft + ((playheadMs.toDouble() / safeDur) * trackW).toFloat())
                    .coerceIn(sLeftX, maxOf(sLeftX, sRightX))
                drawLine(
                    color = Color(0x99000000),
                    start = Offset(playX, trackTop + 2f * density),
                    end = Offset(playX, trackBottom - 2f * density),
                    strokeWidth = 3.5f * density,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = Color.White,
                    start = Offset(playX, trackTop + 2f * density),
                    end = Offset(playX, trackBottom - 2f * density),
                    strokeWidth = 2f * density,
                    cap = StrokeCap.Round
                )
            }
        }

        // Crisp selection outline
        val halfStroke = selectionStroke.width / 2f
        val bLeft = sLeftX + halfStroke
        val bRight = maxOf(bLeft, sRightX - halfStroke)
        val bTop = trackTop + halfStroke
        val bBottom = trackBottom - halfStroke
        drawRoundRect(
            color = accentColor,
            topLeft = Offset(bLeft, bTop),
            size = Size(bRight - bLeft, bBottom - bTop),
            cornerRadius = CornerRadius(maxOf(0f, cornerRadiusPx - halfStroke)),
            style = selectionStroke
        )

        // Left & Right Trim Handles
        val centerY = (trackTop + trackBottom) / 2f
        val handleTop = centerY - handleHeightPx / 2f
        val handleBottom = centerY + handleHeightPx / 2f
        val r = minOf(handleCornerRadiusPx, handleWidthPx / 2f, (handleBottom - handleTop) / 2f)

        val leftColor = if (dragMode == -1) Color.White else accentColor
        val rightColor = if (dragMode == 1) Color.White else accentColor

        val leftHandleLeft = sLeftX - handleWidthPx
        val leftHandleRight = sLeftX + 1f
        leftHandlePath.reset()
        leftHandlePath.moveTo(leftHandleRight, handleTop)
        leftHandlePath.lineTo(leftHandleLeft + r, handleTop)
        leftHandlePath.quadraticTo(leftHandleLeft, handleTop, leftHandleLeft, handleTop + r)
        leftHandlePath.lineTo(leftHandleLeft, handleBottom - r)
        leftHandlePath.quadraticTo(leftHandleLeft, handleBottom, leftHandleLeft + r, handleBottom)
        leftHandlePath.lineTo(leftHandleRight, handleBottom)
        leftHandlePath.close()
        drawPath(path = leftHandlePath, color = leftColor)

        val rightHandleLeft = sRightX - 1f
        val rightHandleRight = sRightX + handleWidthPx
        rightHandlePath.reset()
        rightHandlePath.moveTo(rightHandleLeft, handleTop)
        rightHandlePath.lineTo(rightHandleRight - r, handleTop)
        rightHandlePath.quadraticTo(rightHandleRight, handleTop, rightHandleRight, handleTop + r)
        rightHandlePath.lineTo(rightHandleRight, handleBottom - r)
        rightHandlePath.quadraticTo(rightHandleRight, handleBottom, rightHandleRight - r, handleBottom)
        rightHandlePath.lineTo(rightHandleLeft, handleBottom)
        rightHandlePath.close()
        drawPath(path = rightHandlePath, color = rightColor)

        val leftChevronColor = if (dragMode == -1) Color(0xFF141416) else Color.White
        val rightChevronColor = if (dragMode == 1) Color(0xFF141416) else Color.White

        val leftCx = sLeftX - handleWidthPx / 2f
        leftChevronPath.reset()
        leftChevronPath.moveTo(leftCx + chevronHalfWPx, centerY - chevronHalfHPx)
        leftChevronPath.lineTo(leftCx - chevronHalfWPx, centerY)
        leftChevronPath.lineTo(leftCx + chevronHalfWPx, centerY + chevronHalfHPx)
        drawPath(path = leftChevronPath, color = leftChevronColor, style = chevronStroke)

        val rightCx = sRightX + handleWidthPx / 2f
        rightChevronPath.reset()
        rightChevronPath.moveTo(rightCx - chevronHalfWPx, centerY - chevronHalfHPx)
        rightChevronPath.lineTo(rightCx + chevronHalfWPx, centerY)
        rightChevronPath.lineTo(rightCx - chevronHalfWPx, centerY + chevronHalfHPx)
        drawPath(path = rightChevronPath, color = rightChevronColor, style = chevronStroke)
    }
}

@Composable
private fun PreEditVideoQueueStrip(
    session: PreEditSessionState,
    queueThumbCache: Map<String, ImageBitmap>,
    onSelectVideo: (Int) -> Unit
) {
    val colors = FlowCutTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface0)
            .padding(top = 10.dp, bottom = 12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Clips (${session.items.size})",
                color = colors.textSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "${session.totalSelectedClipCount} selected",
                color = colors.textMuted,
                fontSize = 11.5.sp
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(session.items, key = { _, item -> item.candidate.id }) { index, item ->
                val isActive = index == session.activeVideoIndex
                val thumb = queueThumbCache[item.candidate.uriString]
                val caption = PreEditCanvasUiModel.clipQueueCaption(item)

                Column(
                    modifier = Modifier
                        .width(78.dp)
                        .clickable { onSelectVideo(index) },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .clip(FlowCutShapes.Control)
                            .background(colors.surface1)
                            .then(
                                if (isActive) {
                                    Modifier.border(2.dp, colors.accent, FlowCutShapes.Control)
                                } else {
                                    Modifier
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (thumb != null) {
                            Image(
                                bitmap = thumb,
                                contentDescription = item.candidate.displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.VideoFile,
                                contentDescription = null,
                                tint = colors.textMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        if (!item.included) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color(0xA6000000)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Excluded",
                                    color = Color(0xFFD1D5DB),
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }

                        // Flat minimal clip order label (bottom-left)
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(3.dp)
                                .clip(FlowCutShapes.Micro)
                                .background(if (isActive) colors.accent else Color(0xB30E0E10))
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = "${index + 1}",
                                color = Color.White,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        text = caption,
                        color = when {
                            !item.included -> colors.textMuted
                            isActive -> colors.textPrimary
                            item.secondaryRange != null -> colors.accent
                            else -> colors.textSecondary
                        },
                        fontSize = 10.5.sp,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

private fun decodeFilmstripThumbnails(
    context: android.content.Context,
    uri: Uri,
    durationMs: Long,
    count: Int,
    thumbW: Int,
    thumbH: Int
): List<ImageBitmap?> {
    val result = MutableList<ImageBitmap?>(count) { null }
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri)
        val safeDurUs = maxOf(1_000_000L, durationMs * 1000L)
        for (i in 0 until count) {
            val frac = (i.toDouble() + 0.5) / count.toDouble()
            val timeUs = (safeDurUs * frac).toLong().coerceIn(0L, safeDurUs - 1L)
            val bmp: Bitmap? = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        thumbW,
                        thumbH
                    )
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                result[i] = bmp.asImageBitmap()
            }
        }
    } catch (_: Throwable) {
    } finally {
        try { retriever.release() } catch (_: Throwable) {}
    }
    return result
}

private fun decodeSingleThumbnail(
    context: android.content.Context,
    uri: Uri,
    thumbW: Int,
    thumbH: Int
): ImageBitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(context, uri)
        val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, thumbW, thumbH)
        } else {
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
        bmp?.asImageBitmap()
    } catch (_: Throwable) {
        null
    } finally {
        try { retriever.release() } catch (_: Throwable) {}
    }
}
