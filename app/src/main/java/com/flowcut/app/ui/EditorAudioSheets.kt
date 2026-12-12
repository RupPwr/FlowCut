package com.flowcut.app.ui

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioEqPreset
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.AudioVolumeKeyframeMath
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.VoiceEffect
import com.flowcut.app.engine.nativeengine.NativeEngineBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

@Composable
internal fun CoverSelectionSheet(
    onSelectCurrentFrame: () -> Unit,
    onChooseGallery: () -> Unit,
    onDismiss: () -> Unit,
    currentPlayheadTimeFormatted: String
) {
    val colors = FlowCutTheme.colors

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = onDismiss,
        wrapContentHeight = true,
        scrollContent = true,
        scrimColor = Color.Black.copy(alpha = 0.45f)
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
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Option 1: Use Current Frame
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(FlowCutShapes.Control)
                    .clickable { onSelectCurrentFrame() }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.VideoFile,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Use Current Frame",
                        color = colors.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Set cover to timeline video frame at $currentPlayheadTimeFormatted",
                        color = colors.textSecondary,
                        fontSize = 11.5.sp
                    )
                }
            }

            // Option 2: Choose from Gallery
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(FlowCutShapes.Control)
                    .clickable { onChooseGallery() }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Image,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Choose from Gallery",
                        color = colors.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Pick a custom photo or thumbnail from your device",
                        color = colors.textSecondary,
                        fontSize = 11.5.sp
                    )
                }
            }

            EditorSheetBottomBar(
                title = "Select Cover",
                onLeadingClick = onDismiss,
                onConfirm = onDismiss
            )
        }
    }
}

internal fun persistentMediaDir(context: Context): File =
    File(context.filesDir, "media").apply { if (!exists()) mkdirs() }

internal fun copyUriToCacheFile(context: Context, uri: Uri, prefix: String): String? {
    return try {
        val rawSubType = context.contentResolver.getType(uri)
            ?.substringAfterLast('/')
            ?.substringBefore(';')
            ?.lowercase()
        val extension = when (rawSubType) {
            "jpeg" -> ".jpg"
            "mpeg" -> ".mp3"
            "x-wav", "wav" -> ".wav"
            "x-matroska", "matroska" -> ".mkv"
            "quicktime" -> ".mov"
            "3gpp", "3gp" -> ".3gp"
            "mp4", "m4a", "aac", "png", "webp", "gif", "ogg", "webm", "mkv" -> ".$rawSubType"
            null, "" -> ".bin"
            else -> ".${rawSubType.replace(Regex("[^a-z0-9]"), "").ifEmpty { "bin" }}"
        }
        val uniqueSuffix = java.util.UUID.randomUUID().toString().substring(0, 8)
        val targetFile = File(persistentMediaDir(context), "${prefix}${System.currentTimeMillis()}_${uniqueSuffix}${extension}")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(targetFile).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: return null
        if (!targetFile.exists() || targetFile.length() <= 0L) {
            targetFile.delete()
            return null
        }
        targetFile.absolutePath
    } catch (_: Exception) {
        null
    }
}

private data class SoundBeat(val id: String, val title: String, val genre: String, val durationSec: Float = 5.0f)
private data class SoundFx(val id: String, val title: String, val durationSec: Float)

@Composable
internal fun AudioSoundsSheet(
    context: Context,
    onAddSound: (path: String, title: String) -> Unit,
    onDismiss: () -> Unit,
    onPauseTimelinePlayback: () -> Unit = {}
) {
    val colors = FlowCutTheme.colors
    val beats = remember {
        listOf(
            SoundBeat("pop", "Upbeat Pop", "Bright Pop • 120 BPM"),
            SoundBeat("chill", "Lo-Fi Chill", "Mellow Piano • 80 BPM"),
            SoundBeat("cinematic", "Cinematic Pulse", "Dramatic Pulse • 100 BPM"),
            SoundBeat("trap", "Trap Beat", "Energetic Trap • 130 BPM"),
            SoundBeat("acoustic", "Acoustic Warmth", "Gentle Acoustic • 90 BPM"),
            SoundBeat("synthwave", "Synthwave", "Retro 80s Synth • 110 BPM")
        )
    }
    var previewPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var previewingId by remember { mutableStateOf<String?>(null) }
    var previewRequestSeq by remember { mutableIntStateOf(0) }
    var isDisposed by remember { mutableStateOf(false) }
    val sheetScope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    lateinit var focusController: SecondaryAudioFocusController

    fun stopPreview() {
        previewRequestSeq++
        val mp = previewPlayer
        previewPlayer = null
        previewingId = null
        if (mp != null) {
            try { mp.setOnPreparedListener(null) } catch (_: Throwable) {}
            try { mp.setOnCompletionListener(null) } catch (_: Throwable) {}
            try { mp.setOnErrorListener(null) } catch (_: Throwable) {}
            try { mp.stop() } catch (_: Throwable) {}
            try { mp.release() } catch (_: Throwable) {}
        }
        focusController.abandonFocus()
    }

    focusController = remember(context) {
        SecondaryAudioFocusController.createForTransientPlayback(
            context = context,
            onPauseTimelinePlayback = onPauseTimelinePlayback,
            onFocusLost = { stopPreview() }
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                stopPreview()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            isDisposed = true
            stopPreview()
        }
    }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = {
            stopPreview()
            onDismiss()
        },
        wrapContentHeight = true,
        scrimColor = Color.Black.copy(alpha = 0.45f)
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
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SectionSpacing)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                beats.forEach { beat ->
                    val isPlaying = previewingId == beat.id
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FlowCutShapes.Control)
                            .then(
                                if (isPlaying) {
                                    Modifier
                                        .background(colors.bgAccent)
                                        .border(
                                            EditorBottomSheetTokens.SelectionBorderWidth,
                                            colors.accent,
                                            FlowCutShapes.Control
                                        )
                                } else {
                                    Modifier
                                }
                            )
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            IconButton(
                                modifier = Modifier.size(34.dp),
                                onClick = {
                                    if (isPlaying) {
                                        stopPreview()
                                    } else {
                                        stopPreview()
                                        if (!focusController.requestFocusForStart()) {
                                            return@IconButton
                                        }
                                        val token = ++previewRequestSeq
                                        previewingId = beat.id
                                        sheetScope.launch {
                                            val path = try {
                                                withContext(Dispatchers.IO) {
                                                    generateSynthesizedAudioFile(context, beat.id, beat.genre, beat.title, beat.durationSec)
                                                }
                                            } catch (_: Throwable) {
                                                null
                                            }
                                            if (isDisposed || token != previewRequestSeq || path == null) {
                                                if (token == previewRequestSeq) {
                                                    previewingId = null
                                                    focusController.abandonFocus()
                                                }
                                                return@launch
                                            }
                                            val mp = MediaPlayer()
                                            previewPlayer = mp
                                            try {
                                                mp.setDataSource(path)
                                                mp.setOnPreparedListener { player ->
                                                    if (isDisposed || token != previewRequestSeq || previewPlayer !== player) {
                                                        try { player.release() } catch (_: Throwable) {}
                                                        return@setOnPreparedListener
                                                    }
                                                    try {
                                                        player.start()
                                                    } catch (_: Throwable) {
                                                        stopPreview()
                                                    }
                                                }
                                                mp.setOnCompletionListener { player ->
                                                    if (previewPlayer === player) {
                                                        previewPlayer = null
                                                        previewingId = null
                                                        focusController.abandonFocus()
                                                    }
                                                    try { player.release() } catch (_: Throwable) {}
                                                }
                                                mp.setOnErrorListener { player, _, _ ->
                                                    if (previewPlayer === player) {
                                                        previewPlayer = null
                                                        previewingId = null
                                                        focusController.abandonFocus()
                                                    }
                                                    try { player.release() } catch (_: Throwable) {}
                                                    true
                                                }
                                                mp.prepareAsync()
                                            } catch (_: Throwable) {
                                                if (previewPlayer === mp) previewPlayer = null
                                                try { mp.release() } catch (_: Throwable) {}
                                                if (token == previewRequestSeq) {
                                                    previewingId = null
                                                    focusController.abandonFocus()
                                                }
                                            }
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    contentDescription = "Preview",
                                    tint = colors.accent
                                )
                            }
                            Column {
                                Text(beat.title, color = colors.textPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                                Text(beat.genre, color = colors.textSecondary, fontSize = 11.sp)
                            }
                        }

                        Surface(
                            shape = FlowCutShapes.Control,
                            color = colors.accent,
                            modifier = Modifier.clickable {
                                stopPreview()
                                sheetScope.launch {
                                    val path = try {
                                        withContext(Dispatchers.IO) {
                                            generateSynthesizedAudioFile(context, beat.id, beat.genre, beat.title, beat.durationSec)
                                        }
                                    } catch (_: Throwable) {
                                        null
                                    }
                                    if (!isDisposed && path != null) {
                                        onAddSound(path, beat.title)
                                    }
                                }
                            }
                        ) {
                            Text(
                                text = "USE",
                                color = Color.White,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }

            EditorSheetBottomBar(
                title = "Sound Collection",
                onLeadingClick = {
                    stopPreview()
                    onDismiss()
                },
                onConfirm = {
                    stopPreview()
                    onDismiss()
                }
            )
        }
    }
}

private const val AUDIO_FX_PREFS = "flowcut_audio_fx_prefs"
private const val KEY_RECENT_FX_IDS = "recent_fx_ids_v1"
private const val KEY_SAVED_FX_IDS = "saved_fx_ids_v1"

private fun loadAudioFxIdList(context: Context, key: String): List<String> {
    val raw = context.getSharedPreferences(AUDIO_FX_PREFS, Context.MODE_PRIVATE)
        .getString(key, null)
        .orEmpty()
    if (raw.isBlank()) return emptyList()
    return raw.split(",").filter { it.isNotBlank() }
}

private fun saveAudioFxIdList(context: Context, key: String, ids: List<String>) {
    context.getSharedPreferences(AUDIO_FX_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(key, ids.joinToString(","))
        .apply()
}

@Composable
internal fun AudioEffectsSheet(
    context: Context,
    onAddEffect: (path: String, title: String, durSec: Float) -> Unit,
    onDismiss: () -> Unit,
    onPauseTimelinePlayback: () -> Unit = {}
) {
    val colors = FlowCutTheme.colors
    val effects = remember {
        listOf(
            SoundFx("whoosh", "Whoosh", 0.6f),
            SoundFx("pop_fx", "Pop", 0.2f),
            SoundFx("ding", "Ding", 1.0f),
            SoundFx("applause", "Applause", 1.5f),
            SoundFx("swoosh", "Swoosh", 0.4f),
            SoundFx("glitch", "Glitch", 0.5f),
            SoundFx("bassdrop", "Bass Drop", 1.2f),
            SoundFx("beep", "Beep", 0.3f)
        )
    }
    var activeTab by remember { mutableIntStateOf(0) } // 0: All, 1: Recent, 2: Saved
    var recentIds by remember { mutableStateOf(loadAudioFxIdList(context, KEY_RECENT_FX_IDS)) }
    var savedIds by remember { mutableStateOf(loadAudioFxIdList(context, KEY_SAVED_FX_IDS).toSet()) }

    fun markRecent(fxId: String) {
        val updated = (listOf(fxId) + recentIds.filterNot { it == fxId }).take(16)
        recentIds = updated
        saveAudioFxIdList(context, KEY_RECENT_FX_IDS, updated)
    }

    fun toggleSaved(fxId: String) {
        val updated = if (fxId in savedIds) savedIds - fxId else savedIds + fxId
        savedIds = updated
        saveAudioFxIdList(context, KEY_SAVED_FX_IDS, updated.toList())
    }

    val displayedEffects = remember(effects, activeTab, recentIds, savedIds) {
        when (activeTab) {
            1 -> recentIds.mapNotNull { id -> effects.firstOrNull { it.id == id } }
            2 -> effects.filter { it.id in savedIds }
            else -> effects
        }
    }

    var previewPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var previewingId by remember { mutableStateOf<String?>(null) }
    var previewRequestSeq by remember { mutableIntStateOf(0) }
    var isDisposed by remember { mutableStateOf(false) }
    val sheetScope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    lateinit var focusController: SecondaryAudioFocusController

    fun stopPreview() {
        previewRequestSeq++
        val mp = previewPlayer
        previewPlayer = null
        previewingId = null
        if (mp != null) {
            try { mp.setOnPreparedListener(null) } catch (_: Throwable) {}
            try { mp.setOnCompletionListener(null) } catch (_: Throwable) {}
            try { mp.setOnErrorListener(null) } catch (_: Throwable) {}
            try { mp.stop() } catch (_: Throwable) {}
            try { mp.release() } catch (_: Throwable) {}
        }
        focusController.abandonFocus()
    }

    focusController = remember(context) {
        SecondaryAudioFocusController.createForTransientPlayback(
            context = context,
            onPauseTimelinePlayback = onPauseTimelinePlayback,
            onFocusLost = { stopPreview() }
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                stopPreview()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            isDisposed = true
            stopPreview()
        }
    }

    BackHandler {
        stopPreview()
        onDismiss()
    }

    val isDarkSurface = colors.surface1.red < 0.5f
    val selectionBorderColor = if (isDarkSurface) Color.White else colors.textPrimary

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = {
            stopPreview()
            onDismiss()
        },
        wrapContentHeight = false,
        scrimColor = Color.Black.copy(alpha = 0.45f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = 4.dp,
                    bottom = EditorBottomSheetTokens.BottomPadding
                )
        ) {
            // Top Menu matching Animation Bottom Sheet (Bookmark | All · Recent · Saved | ✓)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EditorBottomSheetTokens.ActionBarHeight)
                    .padding(horizontal = EditorBottomSheetTokens.HorizontalPadding),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable {
                            activeTab = if (activeTab == 2) 0 else 2
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (activeTab == 2) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                        contentDescription = "Saved Effects",
                        tint = if (activeTab == 2) colors.accent else colors.textSecondary,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(colors.border)
                )
                Spacer(modifier = Modifier.width(10.dp))

                val tabs = listOf(
                    Triple(0, "All", false),
                    Triple(1, "Recent", recentIds.isNotEmpty()),
                    Triple(2, "Saved", savedIds.isNotEmpty())
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    tabs.forEach { (idx, label, hasItems) ->
                        val selected = activeTab == idx
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clickable { activeTab = idx }
                                .padding(horizontal = 2.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = label,
                                    color = if (selected) colors.textPrimary else colors.textSecondary,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                if (hasItems) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(5.dp)
                                            .clip(CircleShape)
                                            .background(colors.accent)
                                    )
                                }
                            }
                            if (selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(24.dp)
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(1.5.dp))
                                        .background(colors.accent)
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable {
                            stopPreview()
                            onDismiss()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.border
            )

            Spacer(modifier = Modifier.height(8.dp))

            if (displayedEffects.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = EditorBottomSheetTokens.HorizontalPadding),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (activeTab == 1) {
                            "No recent sound effects yet"
                        } else {
                            "Tap bookmark on any effect to save it"
                        },
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(EditorBottomSheetTokens.GridColumns),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(
                        horizontal = EditorBottomSheetTokens.HorizontalPadding,
                        vertical = 2.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.GridSpacing),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(displayedEffects, key = { it.id }) { fx ->
                        val isPlaying = previewingId == fx.id
                        val isSaved = fx.id in savedIds
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    stopPreview()
                                    markRecent(fx.id)
                                    sheetScope.launch {
                                        val path = try {
                                            withContext(Dispatchers.IO) {
                                                generateSynthesizedAudioFile(context, fx.id, "fx", fx.title, fx.durationSec)
                                            }
                                        } catch (_: Throwable) {
                                            null
                                        }
                                        if (!isDisposed && path != null) {
                                            onAddEffect(path, fx.title, fx.durationSec)
                                        }
                                    }
                                },
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .then(
                                        if (isPlaying) {
                                            Modifier
                                                .border(
                                                    BorderStroke(1.8.dp, selectionBorderColor),
                                                    shape = RoundedCornerShape(8.dp)
                                                )
                                                .padding(2.dp)
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color(0xFF283044), Color(0xFF1A1F2C))
                                        )
                                    )
                            ) {
                                // Centered Play/Stop Preview button
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(if (isPlaying) colors.accent else Color(0x40FFFFFF))
                                        .clickable {
                                            if (isPlaying) {
                                                stopPreview()
                                            } else {
                                                stopPreview()
                                                if (!focusController.requestFocusForStart()) {
                                                    return@clickable
                                                }
                                                markRecent(fx.id)
                                                val token = ++previewRequestSeq
                                                previewingId = fx.id
                                                sheetScope.launch {
                                                    val path = try {
                                                        withContext(Dispatchers.IO) {
                                                            generateSynthesizedAudioFile(context, fx.id, "fx", fx.title, fx.durationSec)
                                                        }
                                                    } catch (_: Throwable) {
                                                        null
                                                    }
                                                    if (isDisposed || token != previewRequestSeq || path == null) {
                                                        if (token == previewRequestSeq) {
                                                            previewingId = null
                                                            focusController.abandonFocus()
                                                        }
                                                        return@launch
                                                    }
                                                    val mp = MediaPlayer()
                                                    previewPlayer = mp
                                                    try {
                                                        mp.setDataSource(path)
                                                        mp.setOnPreparedListener { player ->
                                                            if (isDisposed || token != previewRequestSeq || previewPlayer !== player) {
                                                                try { player.release() } catch (_: Throwable) {}
                                                                return@setOnPreparedListener
                                                            }
                                                            try {
                                                                player.start()
                                                            } catch (_: Throwable) {
                                                                stopPreview()
                                                            }
                                                        }
                                                        mp.setOnCompletionListener { player ->
                                                            if (previewPlayer === player) {
                                                                previewPlayer = null
                                                                previewingId = null
                                                                focusController.abandonFocus()
                                                            }
                                                            try { player.release() } catch (_: Throwable) {}
                                                        }
                                                        mp.setOnErrorListener { player, _, _ ->
                                                            if (previewPlayer === player) {
                                                                previewPlayer = null
                                                                previewingId = null
                                                                focusController.abandonFocus()
                                                            }
                                                            try { player.release() } catch (_: Throwable) {}
                                                            true
                                                        }
                                                        mp.prepareAsync()
                                                    } catch (_: Throwable) {
                                                        if (previewPlayer === mp) previewPlayer = null
                                                        try { mp.release() } catch (_: Throwable) {}
                                                        if (token == previewRequestSeq) {
                                                            previewingId = null
                                                            focusController.abandonFocus()
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                                        contentDescription = "Preview ${fx.title}",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                // Top-right Bookmark toggle
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(26.dp)
                                        .clip(FlowCutShapes.Control)
                                        .clickable { toggleSaved(fx.id) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (isSaved) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                                        contentDescription = if (isSaved) "Unsave ${fx.title}" else "Save ${fx.title}",
                                        tint = if (isSaved) colors.accent else Color.White.copy(alpha = 0.72f),
                                        modifier = Modifier.size(14.dp)
                                    )
                                }

                                // Subtle duration badge at bottom-start
                                Text(
                                    text = "${fx.durationSec}s",
                                    color = Color.White.copy(alpha = 0.75f),
                                    fontSize = 9.sp,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(horizontal = 5.dp, vertical = 4.dp)
                                )
                            }

                            Spacer(modifier = Modifier.height(5.dp))

                            Text(
                                text = fx.title,
                                color = if (isPlaying) colors.textPrimary else colors.textSecondary,
                                fontSize = 10.5.sp,
                                lineHeight = 12.sp,
                                fontWeight = if (isPlaying) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AudioVoiceRecordSheet(
    context: Context,
    onAddRecording: (path: String, durationUs: Long) -> Unit,
    onDismiss: () -> Unit,
    onPauseTimelinePlayback: () -> Unit = {}
) {
    val colors = FlowCutTheme.colors
    var isRecording by remember { mutableStateOf(false) }
    var isBusy by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableLongStateOf(0L) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val sheetScope = rememberCoroutineScope()
    // Non-cancellable IO scope dedicated to MediaRecorder lifecycle serialization so prepare(),
    // start(), stop(), and release() NEVER block the Main Thread or race on rapid taps/dismissal.
    val recorderIoScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val recorderMutex = remember { Mutex() }
    val disposedFlag = remember { AtomicBoolean(false) }
    val recorderState = remember {
        object {
            var recorder: MediaRecorder? = null
            var file: File? = null
        }
    }

    lateinit var focusController: SecondaryAudioFocusController

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            errorMessage = "Microphone permission is required to record voiceover."
            Toast.makeText(context, "Microphone permission required for voice recording", Toast.LENGTH_SHORT).show()
        } else {
            errorMessage = null
        }
    }

    LaunchedEffect(isRecording) {
        if (isRecording) {
            val start = SystemClock.elapsedRealtime()
            while (isRecording) {
                elapsedMs = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
                delay(50L)
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current

    fun abortActiveRecordingAsync(deleteFile: Boolean = true, reasonMessage: String? = null) {
        isRecording = false
        isBusy = false
        if (reasonMessage != null) {
            errorMessage = reasonMessage
        }
        focusController.abandonFocus()
        recorderIoScope.launch {
            recorderMutex.withLock {
                val mr = recorderState.recorder
                val f = recorderState.file
                recorderState.recorder = null
                recorderState.file = null
                if (mr != null) {
                    try { mr.stop() } catch (_: Throwable) {}
                    try { mr.release() } catch (_: Throwable) {}
                }
                if (deleteFile && f != null) {
                    try { f.delete() } catch (_: Throwable) {}
                }
            }
            if (deleteFile && !disposedFlag.get()) {
                withContext(Dispatchers.Main) {
                    elapsedMs = 0L
                }
            }
        }
    }

    focusController = remember(context) {
        SecondaryAudioFocusController.createForVoiceRecording(
            context = context,
            onPauseTimelinePlayback = onPauseTimelinePlayback,
            onFocusLost = {
                if (isRecording || isBusy) {
                    abortActiveRecordingAsync(
                        deleteFile = true,
                        reasonMessage = "Recording stopped because another app requested audio focus."
                    )
                }
            }
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if ((event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) &&
                (isRecording || isBusy)
            ) {
                abortActiveRecordingAsync(
                    deleteFile = true,
                    reasonMessage = "Recording stopped because app moved to background."
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            disposedFlag.set(true)
            lifecycleOwner.lifecycle.removeObserver(observer)
            abortActiveRecordingAsync(deleteFile = true)
        }
    }

    fun createAndStartRecorderOnIo(outFile: File, sampleRate: Int): MediaRecorder {
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioChannels(1)
            mr.setAudioEncodingBitRate(128_000)
            mr.setAudioSamplingRate(sampleRate)
            mr.setOutputFile(outFile.absolutePath)
            mr.prepare()
            mr.start()
            return mr
        } catch (e: Exception) {
            try { mr.release() } catch (_: Exception) {}
            throw e
        }
    }

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = {
            abortActiveRecordingAsync(deleteFile = true)
            onDismiss()
        },
        wrapContentHeight = true,
        scrollContent = false,
        fitContent = true,
        scrimColor = Color.Black.copy(alpha = 0.45f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = 8.dp,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val min = elapsedMs / 60000L
            val sec = (elapsedMs % 60000L) / 1000.0
            val timerStr = String.format(Locale.US, "%02d:%04.1f", min, sec)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = timerStr,
                        color = if (isRecording) colors.accent else colors.textPrimary,
                        fontSize = 24.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = errorMessage ?: if (isRecording) {
                            "Recording... Tap to stop & add"
                        } else if (isBusy) {
                            "Preparing microphone..."
                        } else {
                            "Tap button to record"
                        },
                        color = if (errorMessage != null) colors.danger else colors.textSecondary,
                        fontSize = 11.5.sp,
                        lineHeight = 14.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Circular Record / Stop button (56dp touch target)
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(colors.danger)
                        .clickable {
                            if (isBusy) return@clickable
                            if (!isRecording) {
                                val hasPerm = ContextCompat.checkSelfPermission(
                                    context,
                                    android.Manifest.permission.RECORD_AUDIO
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED

                                if (!hasPerm) {
                                    permissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                                    return@clickable
                                }

                                if (!focusController.requestFocusForStart()) {
                                    errorMessage = "Audio focus unavailable. Pause other audio apps and try again."
                                    return@clickable
                                }

                                errorMessage = null
                                elapsedMs = 0L
                                isBusy = true

                                sheetScope.launch {
                                    val outFile = File(persistentMediaDir(context), "voice_${System.currentTimeMillis()}.m4a")
                                    val started = withContext(Dispatchers.IO) {
                                        recorderMutex.withLock {
                                            if (disposedFlag.get()) return@withLock false
                                            // Ensure any lingering recorder is cleaned before starting
                                            recorderState.recorder?.let { prev ->
                                                try { prev.stop() } catch (_: Throwable) {}
                                                try { prev.release() } catch (_: Throwable) {}
                                                recorderState.recorder = null
                                            }
                                            val mr = try {
                                                try {
                                                    createAndStartRecorderOnIo(outFile, 48_000)
                                                } catch (_: Exception) {
                                                    if (outFile.exists()) outFile.delete()
                                                    createAndStartRecorderOnIo(outFile, 44_100)
                                                }
                                            } catch (_: Exception) {
                                                if (outFile.exists()) outFile.delete()
                                                null
                                            }
                                            if (mr == null) {
                                                recorderState.file = null
                                                return@withLock false
                                            }
                                            if (disposedFlag.get()) {
                                                try { mr.stop() } catch (_: Throwable) {}
                                                try { mr.release() } catch (_: Throwable) {}
                                                try { outFile.delete() } catch (_: Throwable) {}
                                                return@withLock false
                                            }
                                            recorderState.recorder = mr
                                            recorderState.file = outFile
                                            true
                                        }
                                    }

                                    if (disposedFlag.get()) return@launch
                                    isBusy = false
                                    if (started) {
                                        isRecording = true
                                    } else {
                                        focusController.abandonFocus()
                                        errorMessage = "Microphone unavailable. Close other recording apps and try again."
                                        Toast.makeText(context, "Could not start microphone recording", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            } else {
                                isRecording = false
                                isBusy = true
                                val recordedMs = elapsedMs

                                sheetScope.launch {
                                    data class StopResult(
                                        val stopSucceeded: Boolean,
                                        val file: File?,
                                        val probedDurationUs: Long?
                                    )
                                    val result = withContext(Dispatchers.IO) {
                                        recorderMutex.withLock {
                                            val mr = recorderState.recorder
                                            val f = recorderState.file
                                            recorderState.recorder = null
                                            recorderState.file = null
                                            var ok = true
                                            if (mr != null) {
                                                try {
                                                    mr.stop()
                                                } catch (_: Throwable) {
                                                    ok = false
                                                }
                                                try {
                                                    mr.release()
                                                } catch (_: Throwable) {}
                                            } else {
                                                ok = false
                                            }
                                            val probedUs = if (ok && f != null && f.exists() && f.length() > 512L) {
                                                try {
                                                    NativeEngineBridge.probeMediaMetadataFromPath(f.absolutePath)?.durationUs
                                                } catch (_: Throwable) {
                                                    null
                                                }
                                            } else {
                                                null
                                            }
                                            StopResult(ok, f, probedUs)
                                        }
                                    }

                                    focusController.abandonFocus()
                                    if (disposedFlag.get()) return@launch
                                    isBusy = false

                                    val finalFile = result.file
                                    val validLength = (result.probedDurationUs != null && result.probedDurationUs >= 200_000L) ||
                                        recordedMs >= 200L
                                    if (result.stopSucceeded && validLength && finalFile != null && finalFile.exists() && finalFile.length() > 512L) {
                                        val durUs = resolveRecordedAudioDurationUs(
                                            probedDurationUs = result.probedDurationUs,
                                            fallbackElapsedMs = recordedMs
                                        )
                                        onAddRecording(finalFile.absolutePath, durUs)
                                    } else {
                                        withContext(Dispatchers.IO) {
                                            try { finalFile?.delete() } catch (_: Throwable) {}
                                        }
                                        elapsedMs = 0L
                                        errorMessage = "Recording was too short or failed. Please record for at least 0.5s."
                                        Toast.makeText(context, "Recording failed or too short — please try again", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isRecording) {
                        Box(modifier = Modifier.size(18.dp).background(Color.White, RoundedCornerShape(4.dp)))
                    } else {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Record",
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }

            EditorSheetBottomBar(
                title = "Voiceover",
                onLeadingClick = {
                    abortActiveRecordingAsync(deleteFile = true)
                    onDismiss()
                },
                onConfirm = {
                    abortActiveRecordingAsync(deleteFile = true)
                    onDismiss()
                }
            )
        }
    }
}

@Composable
internal fun AudioFadeSheet(
    item: OverlayItem,
    onUpdateFade: (fadeInUs: Long, fadeOutUs: Long) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val maxFadeSec = ((item.endUs - item.startUs) / 2_000_000.0f).coerceIn(0.1f, 5.0f)
    var fadeInSec by remember(item.id) { mutableFloatStateOf((item.fadeInUs / 1_000_000f).coerceIn(0f, maxFadeSec)) }
    var fadeOutSec by remember(item.id) { mutableFloatStateOf((item.fadeOutUs / 1_000_000f).coerceIn(0f, maxFadeSec)) }

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = onDismiss,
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
                label = "Fade in",
                value = fadeInSec,
                onValueChange = {
                    fadeInSec = it
                    onUpdateFade((it * 1_000_000L).toLong(), (fadeOutSec * 1_000_000L).toLong())
                },
                valueRange = 0f..maxFadeSec,
                valueText = String.format(Locale.US, "%.1fs", fadeInSec),
                accentValueText = true
            )

            EditorSheetSliderRow(
                label = "Fade out",
                value = fadeOutSec,
                onValueChange = {
                    fadeOutSec = it
                    onUpdateFade((fadeInSec * 1_000_000L).toLong(), (it * 1_000_000L).toLong())
                },
                valueRange = 0f..maxFadeSec,
                valueText = String.format(Locale.US, "%.1fs", fadeOutSec),
                accentValueText = true
            )

            EditorSheetBottomBar(
                title = "Fade",
                onLeadingClick = onDismiss,
                onConfirm = {
                    onUpdateFade((fadeInSec * 1_000_000L).toLong(), (fadeOutSec * 1_000_000L).toLong())
                    onDismiss()
                }
            )
        }
    }
}

@Composable
internal fun AudioVolumeSheet(
    item: OverlayItem,
    onUpdateVolume: (volume: Float) -> Unit,
    onDismiss: () -> Unit,
    currentLocalMs: Long = 0L,
    onLiveVolumeAt: ((volume: Float, localMs: Long?) -> Unit)? = null,
    onToggleKeyframe: ((localMs: Long) -> Boolean)? = null,
    onJumpToLocalMs: ((localMs: Long) -> Unit)? = null,
    onConfirmVolume: (() -> Unit)? = null,
    onCancelVolume: ((originalVolume: Float, originalKeyframes: List<AudioVolumeKeyframe>) -> Unit)? = null
) {
    val colors = FlowCutTheme.colors
    val originalVolume = remember(item.id) { item.volume }
    val originalKeyframes = remember(item.id) { item.volumeKeyframes.toList() }
    val keyframes = item.volumeKeyframes
    val evaluatedVolume = remember(item.volume, keyframes, currentLocalMs) {
        AudioVolumeKeyframeMath.evaluateVolume(keyframes, currentLocalMs * 1000L, item.volume)
    }
    var volume by remember(item.id) { mutableFloatStateOf(evaluatedVolume) }
    LaunchedEffect(evaluatedVolume) {
        volume = evaluatedVolume
    }
    var isCommitted by remember(item.id) { mutableStateOf(false) }

    val handleCancel = {
        if (!isCommitted && onCancelVolume != null) {
            onCancelVolume(originalVolume, originalKeyframes)
        }
        onDismiss()
    }

    val handleConfirm = {
        isCommitted = true
        if (onConfirmVolume != null) {
            onConfirmVolume()
        } else {
            onUpdateVolume(volume)
        }
        onDismiss()
    }

    BackHandler { handleCancel() }

    DisposableEffect(item.id) {
        onDispose {
            if (!isCommitted && onCancelVolume != null) {
                onCancelVolume(originalVolume, originalKeyframes)
            }
        }
    }

    val activeKfIdx = AudioVolumeKeyframeMath.findKeyframeIndexNear(keyframes, currentLocalMs)
    val prevKf = keyframes.lastOrNull { it.localTimeMs < currentLocalMs - AudioVolumeKeyframeMath.MATCH_TOLERANCE_MS }
    val nextKf = keyframes.firstOrNull { it.localTimeMs > currentLocalMs + AudioVolumeKeyframeMath.MATCH_TOLERANCE_MS }

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = handleCancel,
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
                label = "Volume",
                value = volume,
                onValueChange = { newVal ->
                    volume = newVal
                    if (onLiveVolumeAt != null) {
                        onLiveVolumeAt(newVal, currentLocalMs)
                    } else {
                        onUpdateVolume(newVal)
                    }
                },
                valueRange = 0.0f..2.0f,
                valueText = "${(volume * 100f).roundToInt()}%",
                valueWidth = 46.dp,
                accentValueText = true
            )

            if (onToggleKeyframe != null) {
                VolumeKeyframeControlBar(
                    isAtKeyframe = activeKfIdx >= 0,
                    keyframeCount = keyframes.size,
                    hasPrev = prevKf != null,
                    hasNext = nextKf != null,
                    onPrev = { prevKf?.let { onJumpToLocalMs?.invoke(it.localTimeMs) } },
                    onToggle = { onToggleKeyframe(currentLocalMs) },
                    onNext = { nextKf?.let { onJumpToLocalMs?.invoke(it.localTimeMs) } }
                )
            }

            EditorSheetBottomBar(
                title = "Volume",
                onLeadingClick = handleCancel,
                onConfirm = handleConfirm
            )
        }
    }
}

@Composable
internal fun VolumeKeyframeControlBar(
    isAtKeyframe: Boolean,
    keyframeCount: Int,
    hasPrev: Boolean,
    hasNext: Boolean,
    onPrev: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FlowCutShapes.Control)
            .background(colors.surface2)
            .border(0.75.dp, colors.border, FlowCutShapes.Control)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = if (keyframeCount > 0) "Keyframes ($keyframeCount)" else "Volume Keyframes",
            color = colors.textSecondary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(FlowCutShapes.Control)
                    .background(if (hasPrev) colors.surface1 else Color.Transparent)
                    .clickable(enabled = hasPrev, onClick = onPrev),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.ChevronLeft,
                    contentDescription = "Previous volume keyframe",
                    tint = if (hasPrev) colors.textPrimary else colors.textSecondary.copy(alpha = 0.35f),
                    modifier = Modifier.size(18.dp)
                )
            }

            Row(
                modifier = Modifier
                    .clip(FlowCutShapes.Control)
                    .background(if (isAtKeyframe) colors.accent.copy(alpha = 0.18f) else colors.surface1)
                    .border(
                        width = 1.dp,
                        color = if (isAtKeyframe) colors.accent else colors.border,
                        shape = FlowCutShapes.Control
                    )
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = if (isAtKeyframe) "◆" else "◇",
                    color = if (isAtKeyframe) colors.accent else colors.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (isAtKeyframe) "Remove" else "Add",
                    color = if (isAtKeyframe) colors.accent else colors.textPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(FlowCutShapes.Control)
                    .background(if (hasNext) colors.surface1 else Color.Transparent)
                    .clickable(enabled = hasNext, onClick = onNext),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = "Next volume keyframe",
                    tint = if (hasNext) colors.textPrimary else colors.textSecondary.copy(alpha = 0.35f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
internal fun AudioDspSheet(
    initialDsp: AudioDspConfig,
    showAutoDuck: Boolean = true,
    onLiveDspChange: (AudioDspConfig) -> Unit,
    onConfirm: (AudioDspConfig) -> Unit,
    onCancel: (AudioDspConfig) -> Unit,
    onApplyToAll: ((AudioDspConfig) -> Unit)? = null
) {
    val colors = FlowCutTheme.colors
    val safeInitial = remember(initialDsp) { initialDsp.sanitized() }
    var dsp by remember(safeInitial) { mutableStateOf(safeInitial) }
    var activeTab by remember { mutableIntStateOf(0) } // 0: EQ, 1: Voice FX, 2: Denoise
    var applyToAll by remember { mutableStateOf(false) }
    var isCommitted by remember(safeInitial) { mutableStateOf(false) }

    fun updateDsp(next: AudioDspConfig) {
        val clean = next.sanitized()
        dsp = clean
        onLiveDspChange(clean)
    }

    val handleCancel = {
        if (!isCommitted) {
            onCancel(safeInitial)
        }
    }

    val handleConfirm = {
        isCommitted = true
        if (applyToAll && onApplyToAll != null) {
            onApplyToAll(dsp)
        } else {
            onConfirm(dsp)
        }
    }

    BackHandler { handleCancel() }

    DisposableEffect(safeInitial) {
        onDispose {
            if (!isCommitted) {
                onCancel(safeInitial)
            }
        }
    }

    val eqPresets = remember {
        listOf(
            AudioEqPreset.FLAT to "Flat",
            AudioEqPreset.VOCAL_CLARITY to "Vocal",
            AudioEqPreset.BASS_BOOST to "Bass",
            AudioEqPreset.TREBLE_BOOST to "Treble",
            AudioEqPreset.PODCAST to "Podcast",
            AudioEqPreset.WARM to "Warm"
        )
    }
    val voiceEffects = remember {
        listOf(
            VoiceEffect.NONE to "Natural",
            VoiceEffect.CHIPMUNK to "High pitch",
            VoiceEffect.DEEP to "Deep bass",
            VoiceEffect.ROBOT to "Metallic",
            VoiceEffect.ECHO to "Slapback",
            VoiceEffect.RADIO to "Bandpass",
            VoiceEffect.HALL to "Spacious"
        )
    }
    val bandLabels = AudioDspConfig.BAND_LABELS
    val tabLabels = remember(showAutoDuck) {
        listOf("EQ", "Voice FX", if (showAutoDuck) "Denoise & Duck" else "Denoise")
    }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = handleCancel,
        wrapContentHeight = true,
        scrollContent = false,
        allowBackgroundInteraction = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = 6.dp,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Sleek tab strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                tabLabels.forEachIndexed { idx, label ->
                    val selected = activeTab == idx
                    val hasDot = when (idx) {
                        0 -> !dsp.isEqFlat
                        1 -> dsp.voiceEffect != VoiceEffect.NONE
                        else -> dsp.noiseReduction > 0.001f || (showAutoDuck && dsp.autoDuck)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clickable { activeTab = idx }
                            .padding(horizontal = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (selected) colors.textPrimary else colors.textSecondary,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                            if (hasDot) {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(colors.accent)
                                )
                            }
                        }
                        if (selected) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .width(24.dp)
                                    .height(2.5.dp)
                                    .clip(RoundedCornerShape(1.5.dp))
                                    .background(colors.accent)
                            )
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = colors.border)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (activeTab) {
                    0 -> {
                        // Preset strip + Reset EQ
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            eqPresets.forEach { (preset, label) ->
                                val isSel = dsp.eqPreset == preset
                                Box(
                                    modifier = Modifier
                                        .clip(FlowCutShapes.Control)
                                        .background(if (isSel) colors.accent else colors.surface2)
                                        .border(
                                            width = 0.75.dp,
                                            color = if (isSel) colors.accent else colors.border,
                                            shape = FlowCutShapes.Control
                                        )
                                        .clickable {
                                            updateDsp(dsp.withEqPreset(preset))
                                        }
                                        .padding(horizontal = 11.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = label,
                                        color = if (isSel) Color.White else colors.textPrimary,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            if (!dsp.isEqFlat) {
                                Box(
                                    modifier = Modifier
                                        .clip(FlowCutShapes.Control)
                                        .background(colors.surface2)
                                        .border(0.75.dp, colors.border, FlowCutShapes.Control)
                                        .clickable {
                                            updateDsp(dsp.withEqPreset(AudioEqPreset.FLAT))
                                        }
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = "Reset EQ",
                                            tint = colors.textSecondary,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = "Reset",
                                            color = colors.textSecondary,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }

                        // 5 Band Sliders
                        val bands = dsp.eqBandsDb
                        for (bandIdx in 0 until AudioDspConfig.BAND_COUNT) {
                            val gain = bands.getOrElse(bandIdx) { 0f }
                            val gainText = if (gain > 0.05f) {
                                String.format(Locale.US, "+%.1fdB", gain)
                            } else if (gain < -0.05f) {
                                String.format(Locale.US, "%.1fdB", gain)
                            } else {
                                "0.0dB"
                            }
                            EditorSheetSliderRow(
                                label = bandLabels[bandIdx],
                                value = gain,
                                onValueChange = { newGain ->
                                    updateDsp(dsp.withBandDb(bandIdx, newGain))
                                },
                                valueRange = AudioDspConfig.MIN_EQ_DB..AudioDspConfig.MAX_EQ_DB,
                                valueText = gainText,
                                valueWidth = 52.dp,
                                accentValueText = kotlin.math.abs(gain) > 0.05f
                            )
                        }
                    }

                    1 -> {
                        // Voice FX selector chips in 2-column rows
                        val chunked = voiceEffects.chunked(2)
                        chunked.forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItems.forEach { (fx, subtitle) ->
                                    val isSel = dsp.voiceEffect == fx
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(FlowCutShapes.Control)
                                            .background(if (isSel) colors.accent.copy(alpha = 0.16f) else colors.surface2)
                                            .border(
                                                width = if (isSel) 1.25.dp else 0.75.dp,
                                                color = if (isSel) colors.accent else colors.border,
                                                shape = FlowCutShapes.Control
                                            )
                                            .clickable { updateDsp(dsp.copy(voiceEffect = fx)) }
                                            .padding(horizontal = 12.dp, vertical = 9.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = fx.label,
                                            color = if (isSel) colors.accent else colors.textPrimary,
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = subtitle,
                                            color = colors.textSecondary,
                                            fontSize = 10.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (rowItems.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }

                    else -> {
                        // Denoise + Sidechain Auto-Ducking
                        EditorSheetSliderRow(
                            label = "Denoise",
                            value = dsp.noiseReduction,
                            onValueChange = { v ->
                                updateDsp(dsp.copy(noiseReduction = v.coerceIn(0f, 1f)))
                            },
                            valueRange = 0f..1f,
                            valueText = "${(dsp.noiseReduction * 100f).roundToInt()}%",
                            valueWidth = 46.dp,
                            accentValueText = dsp.noiseReduction > 0.005f
                        )
                        Text(
                            text = "Deterministic DSP high-pass rumble filter and soft noise gate.",
                            color = colors.textSecondary,
                            fontSize = 11.sp
                        )

                        if (showAutoDuck) {
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = colors.border,
                                modifier = Modifier.padding(vertical = 2.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Auto-Duck Music",
                                        color = colors.textPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "Automatically lowers this track when dialogue or voiceover plays",
                                        color = colors.textSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Switch(
                                    checked = dsp.autoDuck,
                                    onCheckedChange = { enabled ->
                                        updateDsp(dsp.copy(autoDuck = enabled))
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.White,
                                        checkedTrackColor = colors.accent
                                    )
                                )
                            }

                            if (dsp.autoDuck) {
                                EditorSheetSliderRow(
                                    label = "Duck Depth",
                                    value = dsp.duckAmount,
                                    onValueChange = { v ->
                                        updateDsp(
                                            dsp.copy(
                                                duckAmount = v.coerceIn(0f, AudioDspConfig.MAX_DUCK_AMOUNT)
                                            )
                                        )
                                    },
                                    valueRange = 0f..AudioDspConfig.MAX_DUCK_AMOUNT,
                                    valueText = "${(dsp.duckAmount * 100f).roundToInt()}%",
                                    valueWidth = 46.dp,
                                    accentValueText = true
                                )
                            }
                        }
                    }
                }

                if (onApplyToAll != null) {
                    EditorSheetToggleChip(
                        label = "Apply Audio FX to All Clips",
                        icon = Icons.Default.DoneAll,
                        selected = applyToAll,
                        onClick = { applyToAll = !applyToAll },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            EditorSheetBottomBar(
                title = "Audio FX",
                onLeadingClick = handleCancel,
                leadingContentDescription = "Discard Audio FX",
                onConfirm = handleConfirm,
                confirmContentDescription = "Apply Audio FX"
            )
        }
    }
}

@Composable
internal fun AudioSpeedSheet(
    item: OverlayItem,
    onUpdateSpeed: (speed: Float) -> Unit,
    onDismiss: () -> Unit
) {
    var speed by remember(item.id) { mutableFloatStateOf(item.speed) }

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = onDismiss,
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
                label = "Speed",
                value = speed,
                onValueChange = {
                    speed = it
                    onUpdateSpeed(it)
                },
                valueRange = 0.2f..4.0f,
                valueText = String.format(Locale.US, "%.1fx", speed),
                valueWidth = 44.dp,
                accentValueText = true
            )

            EditorSheetBottomBar(
                title = "Speed",
                onLeadingClick = onDismiss,
                onConfirm = {
                    onUpdateSpeed(speed)
                    onDismiss()
                }
            )
        }
    }
}

internal fun generateSynthesizedAudioFile(
    context: Context,
    id: String,
    genreOrType: String,
    title: String,
    durationSec: Float
): String {
    val dir = File(persistentMediaDir(context), "synth_audio").apply { mkdirs() }
    val file = File(dir, "${id}_48k_stereo.wav")
    if (file.exists() && file.length() > 1000L) {
        return file.absolutePath
    }

    val sampleRate = 48000
    val numSamples = (sampleRate * durationSec).toInt()
    val bytesPerSample = 2 // 16-bit
    val numChannels = 2 // Native 48 kHz stereo matching FlowCut mixer bus
    val dataSize = numSamples * numChannels * bytesPerSample

    val output = ByteArrayOutputStream(44 + dataSize)
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray(Charsets.US_ASCII))
    header.putInt(36 + dataSize)
    header.put("WAVE".toByteArray(Charsets.US_ASCII))
    header.put("fmt ".toByteArray(Charsets.US_ASCII))
    header.putInt(16) // Subchunk1Size
    header.putShort(1.toShort()) // PCM format
    header.putShort(numChannels.toShort())
    header.putInt(sampleRate)
    header.putInt(sampleRate * numChannels * bytesPerSample)
    header.putShort((numChannels * bytesPerSample).toShort())
    header.putShort(16.toShort())
    header.put("data".toByteArray(Charsets.US_ASCII))
    header.putInt(dataSize)
    output.write(header.array())

    val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
    val baseFreq = when (id) {
        "pop" -> 440.0
        "chill" -> 261.63
        "cinematic" -> 130.81
        "trap" -> 146.83
        "acoustic" -> 329.63
        "synthwave" -> 220.0
        "whoosh" -> 100.0
        "pop_fx" -> 800.0
        "ding" -> 880.0
        "applause" -> 500.0
        "swoosh" -> 600.0
        "glitch" -> 350.0
        "bassdrop" -> 150.0
        "beep" -> 1000.0
        else -> 440.0
    }

    var phase = 0.0
    val random = Random(42)

    for (i in 0 until numSamples) {
        val t = i.toDouble() / sampleRate
        val progress = i.toDouble() / numSamples

        val sampleVal: Double = when (id) {
            "whoosh" -> {
                val noise = (random.nextDouble() * 2.0 - 1.0)
                val env = Math.sin(progress * Math.PI)
                noise * env * 0.7
            }
            "applause" -> {
                val noise = (random.nextDouble() * 2.0 - 1.0)
                val env = (1.0 - progress * 0.7).coerceIn(0.0, 1.0)
                noise * env * 0.5
            }
            "ding" -> {
                val env = Math.exp(-progress * 4.0)
                Math.sin(2.0 * Math.PI * 880.0 * t) * env * 0.8
            }
            "pop_fx" -> {
                val freq = 800.0 * (1.0 - progress) + 150.0
                phase += 2.0 * Math.PI * freq / sampleRate
                val env = (1.0 - progress).coerceIn(0.0, 1.0)
                Math.sin(phase) * env * 0.8
            }
            "beep" -> {
                Math.sin(2.0 * Math.PI * 1000.0 * t) * 0.6
            }
            "bassdrop" -> {
                val freq = (150.0 * Math.exp(-progress * 3.0)).coerceAtLeast(30.0)
                phase += 2.0 * Math.PI * freq / sampleRate
                val env = (1.0 - progress * 0.5).coerceIn(0.0, 1.0)
                Math.sin(phase) * env * 0.9
            }
            "glitch" -> {
                val mod = if ((i / 400) % 2 == 0) 1.5 else 0.8
                Math.sin(2.0 * Math.PI * baseFreq * mod * t) * 0.6
            }
            "swoosh" -> {
                val freq = 600.0 * (1.0 - progress) + 80.0
                phase += 2.0 * Math.PI * freq / sampleRate
                val env = Math.sin(progress * Math.PI)
                Math.sin(phase) * env * 0.7
            }
            else -> {
                val beatTime = t * 2.0
                val noteIdx = (beatTime.toInt()) % 4
                val noteMult = when (noteIdx) {
                    0 -> 1.0
                    1 -> 1.25
                    2 -> 1.5
                    3 -> 2.0
                    else -> 1.0
                }
                val curFreq = baseFreq * noteMult
                phase += 2.0 * Math.PI * curFreq / sampleRate
                val noteEnv = 1.0 - (beatTime - beatTime.toInt()) * 0.5
                Math.sin(phase) * noteEnv * 0.6
            }
        }

        val clamped = (sampleVal * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
        pcm.putShort(clamped)
        pcm.putShort(clamped)
    }

    output.write(pcm.array())
    file.writeBytes(output.toByteArray())
    return file.absolutePath
}
