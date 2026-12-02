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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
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
import com.flowcut.app.storage.PreEditImportMode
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

private val PrimaryTrimColor = Color(0xFF297CE8)
private val SecondaryTrimColor = Color(0xFF10B981)
private val WarningAmber = Color(0xFFF59E0B)

private const val FILMSTRIP_FRAME_COUNT = 10
private const val FILMSTRIP_CACHE_MAX_VIDEOS = 4

/**
 * Dedicated Pre-Editing Canvas / Clip Selection Screen opened before Main Editor whenever
 * a user imports any >15-minute video or multiple videos exceeding the 15-minute timeline limit.
 *
 * Supports:
 * - Single >15m video trimming with synchronized live preview
 * - Independent Dual Trim Selection (2 Trimming Boxes -> 2 separate clips in Editor)
 * - Multi-video queue in exact selection order with strict 15:00 combined budget enforcement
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
        if (activeItem == null) {
            TrimRangeMs(0L, 1_000L)
        } else if (session.activeSlot == TrimSlot.SECONDARY && activeItem.secondaryRange != null) {
            activeItem.secondaryRange
        } else {
            activeItem.primaryRange
        }
    }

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

    // Bounded in-memory thumbnail caches (low RAM, automatically cleared when leaving screen)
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

    // Pause cleanly if app moves to background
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
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Load MediaPlayer whenever active source video changes
    DisposableEffect(activeCandidate?.uriString) {
        isPlaying = false
        playerPrepared = false
        val uriStr = activeCandidate?.uriString
        var mp: MediaPlayer? = null
        if (uriStr != null) {
            val initialPos = activeRange.startMs
            playheadMs = initialPos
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

    // Sync playhead when switching between Part 1 and Part 2 on the same video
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

    // Smooth synchronized playback loop bounded strictly to activeRange [startMs..endMs]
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

    // Lightweight async filmstrip thumbnails for active video (10 tiny scaled keyframes on IO)
    LaunchedEffect(activeCandidate?.uriString) {
        val cand = activeCandidate ?: return@LaunchedEffect
        val key = cand.uriString
        if (filmstripCache.containsKey(key)) return@LaunchedEffect

        val placeholders = MutableList<ImageBitmap?>(FILMSTRIP_FRAME_COUNT) { null }
        filmstripCache[key] = placeholders.toList()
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

    // Lightweight queue strip thumbnails for multi-video batches (1 tiny 96x96 frame each on IO)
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface0)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 1. Top Bar
        PreEditTopBar(
            session = session,
            onBackClick = onBackClick,
            onConfirmImport = onConfirmImport
        )

        // 2. Combined 15:00 Timeline Budget Bar + Optional Limit Notice
        PreEditBudgetBar(
            session = session,
            onClearNotice = onClearNotice
        )

        // 3. Synchronized Video Preview Stage
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF070709))
                .clickable(enabled = activeItem?.included == true) { togglePlayback() },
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
                        .padding(vertical = 8.dp, horizontal = 14.dp)
                        .aspectRatio(aspect)
                        .clip(RoundedCornerShape(10.dp))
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
                                        val surf = Surface(st)
                                        activeSurfaceRef?.release()
                                        activeSurfaceRef = surf
                                        try {
                                            mediaPlayerRef?.setSurface(surf)
                                            if (playerPrepared) {
                                                seekPlayer(playheadMs, exact = true)
                                            }
                                        } catch (_: Throwable) {}
                                    }

                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        try { mediaPlayerRef?.setSurface(null) } catch (_: Throwable) {}
                                        activeSurfaceRef?.release()
                                        activeSurfaceRef = null
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                }
                            }
                        }
                    )

                    if (activeItem?.included == false) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color(0xAA000000)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "Video Paused",
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Tap Include below to add within 15:00 limit",
                                    color = Color(0xFFD1D5DB),
                                    fontSize = 11.sp
                                )
                            }
                        }
                    } else if (!isPlaying) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color(0x99000000))
                                .border(1.dp, Color(0x55FFFFFF), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = "Play selection",
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }

                // Active selection indicator badge (top-left of preview stage)
                if (activeItem.included) {
                    val slotColor = if (session.activeSlot == TrimSlot.PRIMARY) PrimaryTrimColor else SecondaryTrimColor
                    val slotLabel = if (session.activeSlot == TrimSlot.PRIMARY) "Part 1" else "Part 2"
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xCC121217))
                            .border(1.dp, slotColor.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(slotColor)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "$slotLabel • ${PreEditSelectionLogic.formatTimeMs(activeRange.durationMs)}",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // 4. Synchronized Transport & Active Video Bar
        if (activeItem != null && activeCandidate != null) {
            PreEditTransportBar(
                item = activeItem,
                activeRange = activeRange,
                playheadMs = playheadMs,
                isPlaying = isPlaying,
                showIncludeToggle = session.items.size > 1 || !activeItem.included,
                onTogglePlay = togglePlayback,
                onToggleInclude = { onToggleIncludeVideo(session.activeVideoIndex) }
            )
        }

        // 5. Dual Independent Trimming Boxes Panel
        if (activeItem != null && activeCandidate != null) {
            val activeThumbs = filmstripCache[activeCandidate.uriString].orEmpty()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 268.dp)
                    .background(colors.surface1)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (activeItem.included) {
                    // Trim Box 1 (Primary)
                    val maxSpanPrimary = PreEditSelectionLogic.maxAllowedDurationForSlot(
                        state = session,
                        videoIndex = session.activeVideoIndex,
                        slot = TrimSlot.PRIMARY
                    )
                    PreEditTrimBoxCard(
                        title = "Part 1",
                        accentColor = PrimaryTrimColor,
                        isFocused = session.activeSlot == TrimSlot.PRIMARY,
                        range = activeItem.primaryRange,
                        ghostRange = activeItem.secondaryRange,
                        ghostColor = SecondaryTrimColor,
                        videoDurationMs = activeCandidate.durationMs,
                        maxSpanMs = maxSpanPrimary,
                        playheadMs = if (session.activeSlot == TrimSlot.PRIMARY) playheadMs else null,
                        thumbnails = activeThumbs,
                        removable = false,
                        onFocus = { onSelectSlot(TrimSlot.PRIMARY) },
                        onRangeChange = { newStart, newEnd, anchorIsLeft ->
                            isScrubbing = true
                            isPlaying = false
                            onUpdateRange(session.activeVideoIndex, TrimSlot.PRIMARY, newStart, newEnd, anchorIsLeft)
                            val clampedEnd = newEnd.coerceAtMost(newStart + maxSpanPrimary)
                            val clampedStart = newStart.coerceAtLeast(newEnd - maxSpanPrimary)
                            val focusTime = if (anchorIsLeft == true) clampedStart else clampedEnd
                            requestScrubSeek(focusTime.coerceIn(0L, activeCandidate.durationMs))
                        },
                        onSlide = { deltaMs ->
                            isScrubbing = true
                            isPlaying = false
                            val prev = activeItem.primaryRange
                            onSlideRange(session.activeVideoIndex, TrimSlot.PRIMARY, deltaMs)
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
                        onRemove = {}
                    )

                    // Trim Box 2 (Secondary / Dual Trim)
                    val secondary = activeItem.secondaryRange
                    if (secondary != null) {
                        val maxSpanSecondary = PreEditSelectionLogic.maxAllowedDurationForSlot(
                            state = session,
                            videoIndex = session.activeVideoIndex,
                            slot = TrimSlot.SECONDARY
                        )
                        PreEditTrimBoxCard(
                            title = "Part 2",
                            accentColor = SecondaryTrimColor,
                            isFocused = session.activeSlot == TrimSlot.SECONDARY,
                            range = secondary,
                            ghostRange = activeItem.primaryRange,
                            ghostColor = PrimaryTrimColor,
                            videoDurationMs = activeCandidate.durationMs,
                            maxSpanMs = maxSpanSecondary,
                            playheadMs = if (session.activeSlot == TrimSlot.SECONDARY) playheadMs else null,
                            thumbnails = activeThumbs,
                            removable = true,
                            onFocus = { onSelectSlot(TrimSlot.SECONDARY) },
                            onRangeChange = { newStart, newEnd, anchorIsLeft ->
                                isScrubbing = true
                                isPlaying = false
                                onUpdateRange(session.activeVideoIndex, TrimSlot.SECONDARY, newStart, newEnd, anchorIsLeft)
                                val clampedEnd = newEnd.coerceAtMost(newStart + maxSpanSecondary)
                                val clampedStart = newStart.coerceAtLeast(newEnd - maxSpanSecondary)
                                val focusTime = if (anchorIsLeft == true) clampedStart else clampedEnd
                                requestScrubSeek(focusTime.coerceIn(0L, activeCandidate.durationMs))
                            },
                            onSlide = { deltaMs ->
                                isScrubbing = true
                                isPlaying = false
                                val prev = secondary
                                onSlideRange(session.activeVideoIndex, TrimSlot.SECONDARY, deltaMs)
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
                            onRemove = { onDisableSecondaryTrim(session.activeVideoIndex) }
                        )
                    } else {
                        // Clean, prominent Dual Trim activator directly below Part 1
                        val canPotentiallyAddPart2 = session.remainingClipSlots >= 1 &&
                            activeCandidate.durationMs >= PreEditSelectionLogic.MIN_SEGMENT_MS * 2 &&
                            (!session.isDurationLimitReached || activeItem.primaryRange.durationMs >= PreEditSelectionLogic.MIN_SEGMENT_MS * 2)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.surface2.copy(alpha = if (canPotentiallyAddPart2) 1f else 0.55f))
                                .border(
                                    1.dp,
                                    if (canPotentiallyAddPart2) SecondaryTrimColor.copy(alpha = 0.5f) else colors.border,
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable { onEnableSecondaryTrim(session.activeVideoIndex) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(SecondaryTrimColor.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCut,
                                    contentDescription = "Add Part 2",
                                    tint = SecondaryTrimColor,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Add Part 2 (Dual Trim)",
                                    color = colors.textPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (canPotentiallyAddPart2) {
                                        "Pick a second independent clip from this video"
                                    } else {
                                        "15:00 limit reached — shorten a clip to add Part 2"
                                    },
                                    color = colors.textSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                                tint = if (canPotentiallyAddPart2) SecondaryTrimColor else colors.textMuted,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                } else {
                    // Excluded / Paused video card
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.surface2)
                            .border(1.dp, WarningAmber.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "This video is currently paused",
                                color = colors.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (session.isDurationLimitReached) {
                                    "15:00 limit is full. Trim another video to include this one."
                                } else {
                                    "${PreEditSelectionLogic.formatTimeMs(session.remainingDurationMs)} available in timeline."
                                },
                                color = colors.textSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        FlowCutGradientButton(
                            onClick = { onToggleIncludeVideo(session.activeVideoIndex) },
                            enabled = !session.isDurationLimitReached && session.remainingClipSlots >= 1,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = "Include",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // 6. Multi-Video Queue Strip (exact selection order)
        if (session.items.size > 1) {
            PreEditVideoQueueStrip(
                session = session,
                queueThumbCache = queueThumbCache,
                onSelectVideo = onSelectVideo,
                onToggleIncludeVideo = onToggleIncludeVideo
            )
        }
    }
}

@Composable
private fun PreEditTopBar(
    session: PreEditSessionState,
    onBackClick: () -> Unit,
    onConfirmImport: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val clipCount = session.totalSelectedClipCount
    val ctaLabel = if (session.mode == PreEditImportMode.APPEND_TO_EDITOR) {
        if (clipCount > 0) "Add ($clipCount)" else "Add"
    } else {
        if (clipCount > 0) "Import ($clipCount)" else "Import"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface0)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBackClick) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back",
                tint = colors.textPrimary
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Select & Trim Clips",
                color = colors.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val subtitle = if (session.items.size > 1) {
                "Video ${session.activeVideoIndex + 1} of ${session.items.size} • $clipCount clip${if (clipCount == 1) "" else "s"} ready"
            } else {
                val durStr = session.activeItem?.candidate?.durationMs?.let { PreEditSelectionLogic.formatTimeMs(it) } ?: ""
                "Source $durStr • $clipCount clip${if (clipCount == 1) "" else "s"} selected"
            }
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        FlowCutGradientButton(
            onClick = onConfirmImport,
            enabled = session.canConfirm,
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp)
        ) {
            Text(
                text = ctaLabel,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
    }
}

@Composable
private fun PreEditBudgetBar(
    session: PreEditSessionState,
    onClearNotice: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val ratio = (session.combinedProjectDurationMs.toFloat() / session.maxTotalDurationMs.coerceAtLeast(1L).toFloat())
        .coerceIn(0f, 1f)
    val isFull = session.isDurationLimitReached

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface1)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val leftLabel = if (session.existingProjectDurationMs > 0L) {
                "Timeline ${PreEditSelectionLogic.formatTimeMs(session.combinedProjectDurationMs)} / ${PreEditSelectionLogic.formatTimeMs(session.maxTotalDurationMs)}"
            } else {
                "Selected ${PreEditSelectionLogic.formatTimeMs(session.combinedProjectDurationMs)} / ${PreEditSelectionLogic.formatTimeMs(session.maxTotalDurationMs)}"
            }
            Text(
                text = leftLabel,
                color = colors.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = if (isFull) {
                    "15:00 limit reached"
                } else {
                    "${PreEditSelectionLogic.formatTimeMs(session.remainingDurationMs)} remaining"
                },
                color = if (isFull) WarningAmber else colors.textSecondary,
                fontSize = 11.sp,
                fontWeight = if (isFull) FontWeight.SemiBold else FontWeight.Medium
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        if (isFull) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(50))
                    .background(WarningAmber)
            )
        } else {
            FlowCutGradientProgressBar(
                progress = ratio,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
            )
        }

        val notice = session.limitNotice
        if (!notice.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(7.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(WarningAmber.copy(alpha = 0.14f))
                    .border(1.dp, WarningAmber.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                    .clickable { onClearNotice() }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = WarningAmber,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = notice,
                    color = colors.textPrimary,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun PreEditTransportBar(
    item: PreEditVideoItem,
    activeRange: TrimRangeMs,
    playheadMs: Long,
    isPlaying: Boolean,
    showIncludeToggle: Boolean,
    onTogglePlay: () -> Unit,
    onToggleInclude: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface0)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onTogglePlay,
            enabled = item.included,
            modifier = Modifier.size(36.dp)
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (isPlaying) "Pause" else "Play",
                tint = if (item.included) colors.textPrimary else colors.textMuted,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = PreEditSelectionLogic.formatPreciseTimeMs(playheadMs),
                    color = colors.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "  /  ${PreEditSelectionLogic.formatTimeMs(item.candidate.durationMs)}",
                    color = colors.textMuted,
                    fontSize = 12.sp
                )
            }
            Text(
                text = item.candidate.displayName,
                color = colors.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (showIncludeToggle) {
            Surface(
                onClick = onToggleInclude,
                shape = RoundedCornerShape(8.dp),
                color = if (item.included) colors.bgAccent else colors.surface2,
                border = BorderStroke(
                    1.dp,
                    if (item.included) colors.accent.copy(alpha = 0.6f) else colors.border
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (item.included) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                        contentDescription = null,
                        tint = if (item.included) colors.accent else colors.textSecondary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (item.included) "Included" else "Paused",
                        color = if (item.included) colors.textPrimary else colors.textSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        } else {
            Text(
                text = "Selection ${PreEditSelectionLogic.formatTimeMs(activeRange.durationMs)}",
                color = colors.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun PreEditTrimBoxCard(
    title: String,
    accentColor: Color,
    isFocused: Boolean,
    range: TrimRangeMs,
    ghostRange: TrimRangeMs?,
    ghostColor: Color,
    videoDurationMs: Long,
    maxSpanMs: Long,
    playheadMs: Long?,
    thumbnails: List<ImageBitmap?>,
    removable: Boolean,
    onFocus: () -> Unit,
    onRangeChange: (newStartMs: Long, newEndMs: Long, anchorIsLeft: Boolean?) -> Unit,
    onSlide: (deltaMs: Long) -> Unit,
    onDragEnd: () -> Unit,
    onRemove: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isFocused) colors.surface2 else colors.surface0.copy(alpha = 0.7f))
            .border(
                width = if (isFocused) 1.25.dp else 1.dp,
                color = if (isFocused) accentColor.copy(alpha = 0.85f) else colors.border,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable { onFocus() }
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(accentColor)
            )
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "${PreEditSelectionLogic.formatTimeMs(range.startMs)} – ${PreEditSelectionLogic.formatTimeMs(range.endMs)}",
                color = colors.textSecondary,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(accentColor.copy(alpha = 0.18f))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = PreEditSelectionLogic.formatTimeMs(range.durationMs),
                    color = accentColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            if (removable) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(colors.surface1)
                        .clickable { onRemove() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Remove Part 2",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        PreEditTrimTrackCanvas(
            startMs = range.startMs,
            endMs = range.endMs,
            videoDurationMs = videoDurationMs,
            maxSpanMs = maxSpanMs,
            accentColor = accentColor,
            isFocused = isFocused,
            ghostRange = ghostRange,
            ghostColor = ghostColor,
            playheadMs = playheadMs,
            thumbnails = thumbnails,
            onFocus = onFocus,
            onRangeChange = onRangeChange,
            onSlide = onSlide,
            onDragEnd = onDragEnd
        )
    }
}

/**
 * Interactive single-box filmstrip trim canvas supporting:
 * - Left handle drag (adjusts start boundary)
 * - Right handle drag (adjusts end boundary)
 * - Center body drag (slides entire trim window cleanly across long videos)
 * - Ghost highlight of the other Dual Trim box on the same source timeline
 */
@Composable
private fun PreEditTrimTrackCanvas(
    startMs: Long,
    endMs: Long,
    videoDurationMs: Long,
    maxSpanMs: Long,
    accentColor: Color,
    isFocused: Boolean,
    ghostRange: TrimRangeMs?,
    ghostColor: Color,
    playheadMs: Long?,
    thumbnails: List<ImageBitmap?>,
    onFocus: () -> Unit,
    onRangeChange: (newStartMs: Long, newEndMs: Long, anchorIsLeft: Boolean?) -> Unit,
    onSlide: (deltaMs: Long) -> Unit,
    onDragEnd: () -> Unit,
    trackMarginDp: Dp = 18.dp,
    trackHeightDp: Dp = 46.dp
) {
    val density = LocalDensity.current.density
    val currentStartMs by rememberUpdatedState(startMs)
    val currentEndMs by rememberUpdatedState(endMs)
    val currentVideoDurMs by rememberUpdatedState(videoDurationMs)
    val currentMaxSpanMs by rememberUpdatedState(maxSpanMs)
    val currentOnFocus by rememberUpdatedState(onFocus)
    val currentOnRangeChange by rememberUpdatedState(onRangeChange)
    val currentOnSlide by rememberUpdatedState(onSlide)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)

    // -1 = left handle, 1 = right handle, 2 = slide body, 0 = idle
    var dragMode by remember { mutableIntStateOf(0) }

    val selectionStroke = remember(density) { Stroke(width = 2.5f * density) }
    val chevronStroke = remember(density) { Stroke(width = 2f * density, cap = StrokeCap.Round) }
    val handleWidthPx = remember(density) { 14f * density }
    val handleHeightPx = remember(density) { 34f * density }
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
            .height(58.dp)
            .systemGestureExclusion()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    currentOnFocus()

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
                        downX in sLeftX..sRightX -> 2 // Slide entire window smoothly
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
                color = Color(0xFF1F2430),
                topLeft = Offset(trackLeft, trackTop),
                size = Size(trackW, trackH)
            )

            // Draw lightweight cached filmstrip tiles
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
                            color = if (i % 2 == 0) Color(0xFF262D3B) else Color(0xFF202633),
                            topLeft = Offset(dstLeft, trackTop),
                            size = Size(tileW + 0.5f, trackH)
                        )
                    }
                }
            }

            // Dim regions outside selected range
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

            // Subtle ghost indicator of the sibling Dual Trim selection on this same source video
            if (ghostRange != null) {
                val gLeftX = trackLeft + ((ghostRange.startMs.toDouble() / safeDur) * trackW).toFloat().coerceIn(0f, trackW)
                val gRightX = trackLeft + ((ghostRange.endMs.toDouble() / safeDur) * trackW).toFloat().coerceIn(0f, trackW)
                if (gRightX > gLeftX + 2f) {
                    drawRect(
                        color = ghostColor.copy(alpha = 0.22f),
                        topLeft = Offset(gLeftX, trackBottom - 5f * density),
                        size = Size(gRightX - gLeftX, 5f * density)
                    )
                    drawRect(
                        color = ghostColor.copy(alpha = 0.85f),
                        topLeft = Offset(gLeftX, trackBottom - 3f * density),
                        size = Size(gRightX - gLeftX, 3f * density)
                    )
                }
            }

            // Synchronized live playhead line
            if (playheadMs != null) {
                val playX = (trackLeft + ((playheadMs.toDouble() / safeDur) * trackW).toFloat())
                    .coerceIn(sLeftX, maxOf(sLeftX, sRightX))
                drawLine(
                    color = Color(0x99000000),
                    start = Offset(playX, trackTop + 2f * density),
                    end = Offset(playX, trackBottom - 2f * density),
                    strokeWidth = 4f * density,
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

        // Selection frame outline
        val borderColor = if (isFocused) accentColor else accentColor.copy(alpha = 0.65f)
        val halfStroke = selectionStroke.width / 2f
        val bLeft = sLeftX + halfStroke
        val bRight = maxOf(bLeft, sRightX - halfStroke)
        val bTop = trackTop + halfStroke
        val bBottom = trackBottom - halfStroke
        drawRoundRect(
            color = borderColor,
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

        val leftColor = if (dragMode == -1) Color.White else borderColor
        val rightColor = if (dragMode == 1) Color.White else borderColor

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
    onSelectVideo: (Int) -> Unit,
    onToggleIncludeVideo: (Int) -> Unit
) {
    val colors = FlowCutTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface0)
            .border(width = 1.dp, color = colors.border)
            .padding(top = 8.dp, bottom = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Selected Videos (${session.items.size})",
                color = colors.textSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Order preserved in Editor",
                color = colors.textMuted,
                fontSize = 10.sp
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(session.items, key = { _, item -> item.candidate.id }) { index, item ->
                val isActive = index == session.activeVideoIndex
                val thumb = queueThumbCache[item.candidate.uriString]
                val borderColor = when {
                    isActive -> PrimaryTrimColor
                    !item.included -> WarningAmber.copy(alpha = 0.45f)
                    else -> colors.border
                }

                Column(
                    modifier = Modifier
                        .width(96.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isActive) colors.surface2 else colors.surface1)
                        .border(if (isActive) 1.5.dp else 1.dp, borderColor, RoundedCornerShape(10.dp))
                        .clickable { onSelectVideo(index) }
                        .padding(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFF101218)),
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
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        if (!item.included) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color(0x99000000))
                            )
                        }

                        // Order index badge (top-left)
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(3.dp)
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(if (isActive) PrimaryTrimColor else Color(0xCC0E0E10)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "${index + 1}",
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        // Include/Pause quick toggle (top-right)
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(3.dp)
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(Color(0xBB0E0E10))
                                .clickable { onToggleIncludeVideo(index) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (item.included) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = if (item.included) "Pause video" else "Include video",
                                tint = if (item.included) SecondaryTrimColor else Color(0xFFD1D5DB),
                                modifier = Modifier.size(13.dp)
                            )
                        }

                        // >15m badge (bottom-left)
                        if (item.isOverLimitSource) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(3.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0xCC000000))
                                    .padding(horizontal = 4.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = ">15m",
                                    color = WarningAmber,
                                    fontSize = 8.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    val statusText = when {
                        !item.included -> "Paused"
                        item.secondaryRange != null -> "2x • ${PreEditSelectionLogic.formatTimeMs(item.selectedDurationMs)}"
                        else -> PreEditSelectionLogic.formatTimeMs(item.selectedDurationMs)
                    }
                    val statusColor = when {
                        !item.included -> WarningAmber
                        item.secondaryRange != null -> SecondaryTrimColor
                        else -> colors.textPrimary
                    }
                    Text(
                        text = statusText,
                        color = statusColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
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
