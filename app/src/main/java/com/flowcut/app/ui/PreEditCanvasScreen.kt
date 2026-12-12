package com.flowcut.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.VideoFile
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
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
 * Clean, minimal Select & Trim screen allowing simple start-and-end video trimming.
 *
 * Layout hierarchy (top to bottom):
 * 1. Full-height uncluttered video preview stage with bottom-left restart & play/pause controls
 * 2. Bottom control panel:
 *    - Header row: Cancel (X), Title ("Import" / "Add"), Confirm (Check)
 *    - Timestamps row: start time (accent), "Total <duration>", end time (accent)
 *    - Simple filmstrip trim scrubber with accent border and circular start/end drag handles
 *    - Optional compact clip strip only when importing multiple clips
 */
@Composable
fun PreEditCanvasScreen(
    session: PreEditSessionState,
    isImporting: Boolean = false,
    onBackClick: () -> Unit,
    onConfirmImport: () -> Unit,
    onSelectVideo: (Int) -> Unit,
    onUpdateRange: (videoIndex: Int, startMs: Long, endMs: Long, anchorIsLeft: Boolean?) -> Unit,
    onSlideRange: (videoIndex: Int, deltaMs: Long) -> Unit,
    onToggleIncludeVideo: (videoIndex: Int) -> Unit,
    onClearNotice: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val activeItem = session.activeItem
    val activeCandidate = activeItem?.candidate
    val activeRange = remember(activeItem) { PreEditCanvasUiModel.activeRange(activeItem) }
    val uiState = remember(session) { PreEditCanvasUiModel.buildTrimUiState(session) }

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

    val audioFocusController = remember(context) {
        SecondaryAudioFocusController.createForTransientPlayback(
            context = context,
            onFocusLost = {
                isPlaying = false
                try {
                    if (mediaPlayerRef?.isPlaying == true) mediaPlayerRef?.pause()
                } catch (_: Throwable) {}
            }
        )
    }

    fun pausePreviewAndAbandonFocus() {
        isPlaying = false
        try {
            if (mediaPlayerRef?.isPlaying == true) mediaPlayerRef?.pause()
        } catch (_: Throwable) {}
        audioFocusController.abandonFocus()
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                pausePreviewAndAbandonFocus()
            }
        }
        val noisyReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    pausePreviewAndAbandonFocus()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        var noisyRegistered = false
        try {
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyRegistered = true
        } catch (_: Throwable) {
            noisyRegistered = false
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (noisyRegistered) {
                try { context.unregisterReceiver(noisyReceiver) } catch (_: Throwable) {}
            }
            audioFocusController.abandonFocus()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            try { mediaPlayerRef?.setSurface(null) } catch (_: Throwable) {}
            try { activeSurfaceRef?.release() } catch (_: Throwable) {}
            activeSurfaceRef = null
            audioFocusController.abandonFocus()
        }
    }

    // Keyed on isImporting too so MediaPlayer releases its hardware video decoder the instant
    // import starts, freeing codec slots on 3GB low-end devices during 4K->1080p transcodes.
    DisposableEffect(activeCandidate?.uriString, isImporting) {
        isPlaying = false
        playerPrepared = false
        audioFocusController.abandonFocus()
        val uriStr = if (isImporting) null else activeCandidate?.uriString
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
                        audioFocusController.abandonFocus()
                        playheadMs = currentActiveRange.startMs
                        seekPlayer(currentActiveRange.startMs, exact = true)
                    }
                    setOnErrorListener { _, _, _ ->
                        isPlaying = false
                        audioFocusController.abandonFocus()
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
            audioFocusController.abandonFocus()
            try { mp?.setSurface(null) } catch (_: Throwable) {}
            try { mp?.stop() } catch (_: Throwable) {}
            try { mp?.release() } catch (_: Throwable) {}
        }
    }

    LaunchedEffect(session.activeVideoIndex) {
        pausePreviewAndAbandonFocus()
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
            if (!isPlaying) {
                audioFocusController.abandonFocus()
            }
            return@LaunchedEffect
        }

        if (!audioFocusController.requestFocusForStart()) {
            isPlaying = false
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
            audioFocusController.abandonFocus()
            return@LaunchedEffect
        }

        var lastLoopSeekUptimeMs = 0L
        while (isActive && currentIsPlaying) {
            if (currentIsScrubbing) {
                pausePreviewAndAbandonFocus()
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

    // Pause playback immediately once import begins so hardware decoders & file I/O are 100% free
    LaunchedEffect(isImporting) {
        if (isImporting) {
            pausePreviewAndAbandonFocus()
        }
    }

    LaunchedEffect(activeCandidate?.uriString, isImporting) {
        if (isImporting) return@LaunchedEffect
        val cand = activeCandidate ?: return@LaunchedEffect
        val key = cand.uriString
        val existingStrip = filmstripCache[key]
        if (existingStrip != null && existingStrip.all { it != null }) return@LaunchedEffect

        val thumbProfile = com.flowcut.app.ui.media.ThumbnailService.activeProfile
        val frameCount = thumbProfile.preEditFilmstripCount.coerceIn(6, 12)
        val thumbW = thumbProfile.preEditThumbWidthPx
        val thumbH = thumbProfile.preEditThumbHeightPx

        val liveFrames = MutableList<ImageBitmap?>(frameCount) { null }
        filmstripCache[key] = liveFrames.toList()
        filmstripOrder.remove(key)
        filmstripOrder.add(key)
        while (filmstripOrder.size > FILMSTRIP_CACHE_MAX_VIDEOS) {
            val oldest = filmstripOrder.removeAt(0)
            if (oldest != key) filmstripCache.remove(oldest)
        }

        val completed = withContext(Dispatchers.IO) {
            decodeFilmstripThumbnailsProgressive(
                context = context,
                uri = Uri.parse(key),
                durationMs = cand.durationMs,
                count = frameCount,
                thumbW = thumbW,
                thumbH = thumbH,
                shouldCancel = { !isActive },
                onFrameDecoded = { idx, bmp ->
                    liveFrames[idx] = bmp
                    val snapshot = liveFrames.toList()
                    withContext(Dispatchers.Main) {
                        if (isActive) {
                            filmstripCache[key] = snapshot
                            if (idx == 0 && !queueThumbCache.containsKey(key)) {
                                queueThumbCache[key] = bmp
                            }
                        }
                    }
                }
            )
        }
        if (!completed && liveFrames.none { it != null }) {
            filmstripCache.remove(key)
        }
    }

    LaunchedEffect(session.items.map { it.candidate.uriString }, isImporting) {
        if (isImporting || session.items.size <= 1) return@LaunchedEffect
        val thumbSize = com.flowcut.app.ui.media.ThumbnailService.activeProfile.pipThumbSizePx
        for (item in session.items) {
            if (!isActive) break
            val key = item.candidate.uriString
            if (queueThumbCache.containsKey(key)) continue
            val thumb = withContext(Dispatchers.IO) {
                decodeSingleThumbnail(context, Uri.parse(key), thumbW = thumbSize, thumbH = thumbSize)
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

    val restartPlayback = {
        if (activeItem?.included == true) {
            playheadMs = activeRange.startMs
            seekPlayer(activeRange.startMs, exact = true)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 1. Clean Full-Height Preview Stage + Bottom-Left Restart & Play/Pause Controls
        PreEditPreviewStage(
            activeItem = activeItem,
            isPlaying = isPlaying,
            canIncludeClip = !session.isDurationLimitReached && session.remainingClipSlots >= 1,
            onTogglePlayback = togglePlayback,
            onRestartPlayback = restartPlayback,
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

        // 2. Clean Bottom Trim Control Panel
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surface0)
        ) {
            // Header: Cancel (X), Title ("Import" / "Add"), Confirm (Check)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        onClearNotice()
                        onBackClick()
                    },
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Cancel",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Text(
                    text = uiState.headerTitle,
                    color = colors.textPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                IconButton(
                    onClick = {
                        isPlaying = false
                        try {
                            if (mediaPlayerRef?.isPlaying == true) mediaPlayerRef?.pause()
                        } catch (_: Throwable) {}
                        onConfirmImport()
                    },
                    enabled = uiState.canConfirm && !isImporting,
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Confirm",
                        tint = if (uiState.canConfirm) colors.textPrimary else colors.textMuted,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            if (activeItem != null && activeCandidate != null) {
                val maxSpanMs = remember(session) {
                    PreEditSelectionLogic.maxAllowedDuration(
                        state = session,
                        videoIndex = session.activeVideoIndex
                    )
                }

                // Start Time (accent underlined) | Total <duration> | End Time (accent underlined)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 4.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = uiState.startTimeLabel,
                        color = if (activeItem.included) colors.accent else colors.textMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        textDecoration = if (activeItem.included) TextDecoration.Underline else TextDecoration.None
                    )
                    Text(
                        text = if (activeItem.included) uiState.totalDurationLabel else "Excluded",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal
                    )
                    Text(
                        text = uiState.endTimeLabel,
                        color = if (activeItem.included) colors.accent else colors.textMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        textDecoration = if (activeItem.included) TextDecoration.Underline else TextDecoration.None
                    )
                }

                // Simple Start/End Filmstrip Scrubber
                if (activeItem.included) {
                    PreEditTrimTrackCanvas(
                        startMs = activeRange.startMs,
                        endMs = activeRange.endMs,
                        videoDurationMs = activeCandidate.durationMs,
                        maxSpanMs = maxSpanMs,
                        accentColor = colors.accent,
                        playheadMs = playheadMs,
                        thumbnails = filmstripCache[activeCandidate.uriString].orEmpty(),
                        onRangeChange = { newStart, newEnd, anchorIsLeft ->
                            isScrubbing = true
                            isPlaying = false
                            onUpdateRange(session.activeVideoIndex, newStart, newEnd, anchorIsLeft)
                            val clampedEnd = newEnd.coerceAtMost(newStart + maxSpanMs)
                            val clampedStart = newStart.coerceAtLeast(newEnd - maxSpanMs)
                            val focusTime = if (anchorIsLeft == true) clampedStart else clampedEnd
                            requestScrubSeek(focusTime.coerceIn(0L, activeCandidate.durationMs))
                        },
                        onSlide = { deltaMs ->
                            isScrubbing = true
                            isPlaying = false
                            val prev = activeRange
                            onSlideRange(session.activeVideoIndex, deltaMs)
                            val clampedStart = (prev.startMs + deltaMs).coerceIn(
                                0L,
                                (activeCandidate.durationMs - prev.durationMs).coerceAtLeast(0L)
                            )
                            requestScrubSeek(clampedStart)
                        },
                        onDragEnd = {
                            isScrubbing = false
                            seekPlayer(playheadMs, exact = true)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = if (uiState.showMultiClipStrip) 10.dp else 22.dp)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = if (uiState.showMultiClipStrip) 10.dp else 22.dp)
                            .height(52.dp)
                            .clip(FlowCutShapes.Control)
                            .background(colors.surface1)
                            .clickable { onToggleIncludeVideo(session.activeVideoIndex) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Tap to include clip",
                            color = colors.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
            }

            // Minimal Multi-Clip Selector Strip (only shown when more than 1 video is imported)
            if (uiState.showMultiClipStrip) {
                PreEditVideoQueueStrip(
                    session = session,
                    queueThumbCache = queueThumbCache,
                    onSelectVideo = onSelectVideo,
                    onToggleIncludeVideo = onToggleIncludeVideo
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
    onRestartPlayback: () -> Unit,
    onIncludeClip: () -> Unit,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    val activeCandidate = activeItem?.candidate

    Box(
        modifier = modifier
            .background(colors.surface1)
            .clickable(enabled = activeItem?.included == true) { onTogglePlayback() }
    ) {
        if (activeCandidate != null) {
            val aspect = remember(activeCandidate.displayWidth, activeCandidate.displayHeight) {
                if (activeCandidate.displayWidth > 0 && activeCandidate.displayHeight > 0) {
                    (activeCandidate.displayWidth.toFloat() / activeCandidate.displayHeight.toFloat())
                        .coerceIn(0.45f, 2.2f)
                } else {
                    16f / 9f
                }
            }

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 44.dp),
                contentAlignment = Alignment.Center
            ) {
                val videoBox = com.flowcut.app.engine.PreviewAspectFitMath.computeCanvasBoxSize(
                    containerWidth = maxWidth.value,
                    containerHeight = maxHeight.value,
                    targetAspect = aspect
                )
                val videoModifier = Modifier.size(videoBox.width.dp, videoBox.height.dp)

                Box(
                    modifier = videoModifier.background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    val latestOnSurfaceAvailable by rememberUpdatedState(onSurfaceAvailable)
                    val latestOnSurfaceDestroyed by rememberUpdatedState(onSurfaceDestroyed)
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                isOpaque = true
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                        latestOnSurfaceAvailable(Surface(st))
                                    }

                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        latestOnSurfaceDestroyed()
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                }
                            }
                        }
                    )

                    if (!activeItem.included) {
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
                                Spacer(modifier = Modifier.height(10.dp))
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

        // Bottom-left minimalist transport controls: Restart (|<) and Play/Pause
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val enabled = activeItem?.included == true
            IconButton(
                onClick = onRestartPlayback,
                enabled = enabled,
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = "Seek to trim start",
                    tint = if (enabled) colors.textPrimary else colors.textMuted,
                    modifier = Modifier.size(22.dp)
                )
            }
            IconButton(
                onClick = onTogglePlayback,
                enabled = enabled,
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    tint = if (enabled) colors.textPrimary else colors.textMuted,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

/**
 * Simple filmstrip trim scrubber with rectangular accent selection frame and circular
 * left/right trim handles matching the clean single-range trim design.
 */
@Composable
private fun PreEditTrimTrackCanvas(
    startMs: Long,
    endMs: Long,
    videoDurationMs: Long,
    maxSpanMs: Long,
    accentColor: Color,
    playheadMs: Long?,
    thumbnails: List<ImageBitmap?>,
    onRangeChange: (newStartMs: Long, newEndMs: Long, anchorIsLeft: Boolean?) -> Unit,
    onSlide: (deltaMs: Long) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
    trackMarginDp: Dp = 10.dp,
    trackHeightDp: Dp = 44.dp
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

    // -1 = left handle, 1 = right handle, 2 = slide selection window, 0 = idle
    var dragMode by remember { mutableIntStateOf(0) }

    val selectionStroke = remember(density) { Stroke(width = 2.5f * density) }
    val handleRadiusPx = remember(density) { 9f * density }
    val handleActiveRadiusPx = remember(density) { 10.5f * density }
    val handleHitRadiusPx = remember(density) { 28f * density }

    Canvas(
        modifier = modifier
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

                    val downX = down.position.x
                    val leftDist = abs(downX - sLeftX)
                    val rightDist = abs(downX - sRightX)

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

        // Base filmstrip background
        drawRect(
            color = colors.surface2,
            topLeft = Offset(trackLeft, trackTop),
            size = Size(trackW, trackH)
        )

        // Video thumbnails across filmstrip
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

        // Dimmed overlays outside trimmed start..end
        if (sLeftX > trackLeft) {
            drawRect(
                color = Color(0xA8000000),
                topLeft = Offset(trackLeft, trackTop),
                size = Size(sLeftX - trackLeft, trackH)
            )
        }
        if (sRightX < trackRight) {
            drawRect(
                color = Color(0xA8000000),
                topLeft = Offset(sRightX, trackTop),
                size = Size(trackRight - sRightX, trackH)
            )
        }

        // Subtle playhead indicator inside selected region
        if (playheadMs != null && playheadMs > startMs && playheadMs < endMs) {
            val playX = (trackLeft + ((playheadMs.toDouble() / safeDur) * trackW).toFloat())
                .coerceIn(sLeftX, maxOf(sLeftX, sRightX))
            drawLine(
                color = Color.White.copy(alpha = 0.9f),
                start = Offset(playX, trackTop + 2f * density),
                end = Offset(playX, trackBottom - 2f * density),
                strokeWidth = 2f * density,
                cap = StrokeCap.Round
            )
        }

        // Crisp rectangular accent border around selected start..end range
        val halfStroke = selectionStroke.width / 2f
        val rectLeft = sLeftX
        val rectRight = maxOf(rectLeft + selectionStroke.width, sRightX)
        drawRect(
            color = accentColor,
            topLeft = Offset(rectLeft, trackTop - halfStroke),
            size = Size(rectRight - rectLeft, trackH + selectionStroke.width),
            style = selectionStroke
        )

        // Left & Right circular accent handles centered on selection edges
        val centerY = (trackTop + trackBottom) / 2f
        val leftRadius = if (dragMode == -1) handleActiveRadiusPx else handleRadiusPx
        val rightRadius = if (dragMode == 1) handleActiveRadiusPx else handleRadiusPx

        drawCircle(
            color = accentColor,
            radius = leftRadius,
            center = Offset(sLeftX, centerY)
        )
        drawCircle(
            color = accentColor,
            radius = rightRadius,
            center = Offset(sRightX, centerY)
        )
    }
}

@Composable
private fun PreEditVideoQueueStrip(
    session: PreEditSessionState,
    queueThumbCache: Map<String, ImageBitmap>,
    onSelectVideo: (Int) -> Unit,
    onToggleIncludeVideo: (Int) -> Unit
) {
    val colors = FlowCutTheme.colors
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        itemsIndexed(session.items, key = { _, item -> item.candidate.id }) { index, item ->
            val isActive = index == session.activeVideoIndex
            val thumb = queueThumbCache[item.candidate.uriString]
            val caption = PreEditCanvasUiModel.clipQueueCaption(item)

            Column(
                modifier = Modifier
                    .width(68.dp)
                    .clickable {
                        if (isActive && !item.included) {
                            onToggleIncludeVideo(index)
                        } else {
                            onSelectVideo(index)
                        }
                    },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp)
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
                            modifier = Modifier.size(16.dp)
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
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(2.dp)
                            .clip(FlowCutShapes.Micro)
                            .background(if (isActive) colors.accent else Color(0xB30E0E10))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = "${index + 1}",
                            color = Color.White,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(3.dp))

                Text(
                    text = caption,
                    color = when {
                        !item.included -> colors.textMuted
                        isActive -> colors.textPrimary
                        else -> colors.textSecondary
                    },
                    fontSize = 10.sp,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

private suspend fun decodeFilmstripThumbnailsProgressive(
    context: android.content.Context,
    uri: Uri,
    durationMs: Long,
    count: Int,
    thumbW: Int,
    thumbH: Int,
    shouldCancel: () -> Boolean = { false },
    onFrameDecoded: suspend (Int, ImageBitmap) -> Unit
): Boolean {
    if (shouldCancel() || count <= 0) return false
    try {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
    } catch (_: Throwable) {}

    val safeDurUs = maxOf(1_000_000L, durationMs * 1000L)
    val timestampsUs = LongArray(count) { i ->
        val frac = (i.toDouble() + 0.5) / count.toDouble()
        (safeDurUs * frac).toLong().coerceIn(0L, safeDurUs - 1L)
    }
    val cancelToken = com.flowcut.app.engine.nativeengine.NativeEngineBridge.nextThumbnailStripCancelToken()
    val cancelHandle = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
        if (cause is kotlinx.coroutines.CancellationException) {
            com.flowcut.app.engine.nativeengine.NativeEngineBridge.cancelThumbnailStrip(cancelToken)
        }
    }
    val bitmaps = try {
        com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailStripFromUri(
            context = context,
            uri = uri,
            timestampsUs = timestampsUs,
            maxEdgePx = maxOf(thumbW, thumbH).coerceIn(32, 384),
            fastKeyframe = true,
            preferredConfig = Bitmap.Config.RGB_565,
            cancelToken = cancelToken
        )
    } finally {
        cancelHandle?.dispose()
    }
    if (shouldCancel()) {
        for (bmp in bitmaps) {
            try { bmp?.recycle() } catch (_: Throwable) {}
        }
        return false
    }
    var completedAll = bitmaps.isNotEmpty()
    for (i in 0 until count) {
        if (shouldCancel()) {
            completedAll = false
            for (rem in i until bitmaps.size) {
                try { bitmaps[rem]?.recycle() } catch (_: Throwable) {}
            }
            break
        }
        val bmp = bitmaps.getOrNull(i)
        if (bmp != null) {
            onFrameDecoded(i, bmp.asImageBitmap())
        } else {
            completedAll = false
        }
    }
    return completedAll
}

private fun decodeSingleThumbnail(
    context: android.content.Context,
    uri: Uri,
    thumbW: Int,
    thumbH: Int
): ImageBitmap? {
    try {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
    } catch (_: Throwable) {}

    return com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmapFromUri(
        context = context,
        uri = uri,
        timeUs = 0L,
        maxEdgePx = maxOf(thumbW, thumbH).coerceIn(32, 384),
        fastKeyframe = true,
        preferredConfig = Bitmap.Config.RGB_565
    )?.asImageBitmap()
}
