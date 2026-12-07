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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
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
import com.flowcut.app.engine.OverlayItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Random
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
    onDismiss: () -> Unit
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

    fun stopPreview() {
        previewRequestSeq++
        val mp = previewPlayer
        previewPlayer = null
        previewingId = null
        if (mp != null) {
            try { mp.stop() } catch (_: Throwable) {}
            try { mp.release() } catch (_: Throwable) {}
        }
    }

    DisposableEffect(Unit) {
        onDispose {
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
                                                if (token == previewRequestSeq) previewingId = null
                                                return@launch
                                            }
                                            val mp = MediaPlayer()
                                            try {
                                                mp.setDataSource(path)
                                                mp.prepare()
                                                mp.setOnCompletionListener { player ->
                                                    if (previewPlayer === player) {
                                                        previewPlayer = null
                                                        previewingId = null
                                                    }
                                                    try { player.release() } catch (_: Throwable) {}
                                                }
                                                mp.setOnErrorListener { player, _, _ ->
                                                    if (previewPlayer === player) {
                                                        previewPlayer = null
                                                        previewingId = null
                                                    }
                                                    try { player.release() } catch (_: Throwable) {}
                                                    true
                                                }
                                                mp.start()
                                                previewPlayer = mp
                                            } catch (_: Throwable) {
                                                try { mp.release() } catch (_: Throwable) {}
                                                if (token == previewRequestSeq) previewingId = null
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
    onDismiss: () -> Unit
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

    fun stopPreview() {
        previewRequestSeq++
        val mp = previewPlayer
        previewPlayer = null
        previewingId = null
        if (mp != null) {
            try { mp.stop() } catch (_: Throwable) {}
            try { mp.release() } catch (_: Throwable) {}
        }
    }

    DisposableEffect(Unit) {
        onDispose {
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
                                                        if (token == previewRequestSeq) previewingId = null
                                                        return@launch
                                                    }
                                                    val mp = MediaPlayer()
                                                    try {
                                                        mp.setDataSource(path)
                                                        mp.prepare()
                                                        mp.setOnCompletionListener { player ->
                                                            if (previewPlayer === player) {
                                                                previewPlayer = null
                                                                previewingId = null
                                                            }
                                                            try { player.release() } catch (_: Throwable) {}
                                                        }
                                                        mp.setOnErrorListener { player, _, _ ->
                                                            if (previewPlayer === player) {
                                                                previewPlayer = null
                                                                previewingId = null
                                                            }
                                                            try { player.release() } catch (_: Throwable) {}
                                                            true
                                                        }
                                                        mp.start()
                                                        previewPlayer = mp
                                                    } catch (_: Throwable) {
                                                        try { mp.release() } catch (_: Throwable) {}
                                                        if (token == previewRequestSeq) previewingId = null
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
    onDismiss: () -> Unit
) {
    val colors = FlowCutTheme.colors
    var isRecording by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableLongStateOf(0L) }
    var activeRecorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var recordFile by remember { mutableStateOf<File?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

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

    fun abortActiveRecording(deleteFile: Boolean = true) {
        val recorder = activeRecorder
        activeRecorder = null
        val wasRecording = isRecording
        isRecording = false
        if (recorder != null) {
            try { recorder.stop() } catch (_: Throwable) {}
            try { recorder.release() } catch (_: Throwable) {}
        }
        if (deleteFile && wasRecording) {
            try { recordFile?.delete() } catch (_: Throwable) {}
            recordFile = null
            elapsedMs = 0L
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if ((event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) && isRecording) {
                abortActiveRecording(deleteFile = true)
                errorMessage = "Recording stopped because app moved to background."
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            abortActiveRecording(deleteFile = true)
        }
    }

    fun createAndStartRecorder(outFile: File, sampleRate: Int): MediaRecorder {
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
            abortActiveRecording(deleteFile = true)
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
                            if (!isRecording) {
                                val hasPerm = ContextCompat.checkSelfPermission(
                                    context,
                                    android.Manifest.permission.RECORD_AUDIO
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED

                                if (!hasPerm) {
                                    permissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                                    return@clickable
                                }

                                errorMessage = null
                                elapsedMs = 0L
                                val outFile = File(persistentMediaDir(context), "voice_${System.currentTimeMillis()}.m4a")
                                recordFile = outFile
                                val startedRecorder = try {
                                    try {
                                        createAndStartRecorder(outFile, 48_000)
                                    } catch (_: Exception) {
                                        if (outFile.exists()) outFile.delete()
                                        createAndStartRecorder(outFile, 44_100)
                                    }
                                } catch (_: Exception) {
                                    if (outFile.exists()) outFile.delete()
                                    recordFile = null
                                    null
                                }

                                if (startedRecorder != null) {
                                    activeRecorder = startedRecorder
                                    isRecording = true
                                } else {
                                    errorMessage = "Microphone unavailable. Close other recording apps and try again."
                                    Toast.makeText(context, "Could not start microphone recording", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                isRecording = false
                                var stopSucceeded = true
                                try {
                                    activeRecorder?.stop()
                                } catch (_: Exception) {
                                    stopSucceeded = false
                                }
                                try {
                                    activeRecorder?.release()
                                } catch (_: Exception) {}
                                activeRecorder = null

                                val finalFile = recordFile
                                val recordedMs = elapsedMs
                                val durUs = (recordedMs * 1000L).coerceAtLeast(OverlayItem.MIN_DURATION_US)
                                if (stopSucceeded && recordedMs >= 200L && finalFile != null && finalFile.exists() && finalFile.length() > 512L) {
                                    onAddRecording(finalFile.absolutePath, durUs)
                                } else {
                                    try { finalFile?.delete() } catch (_: Exception) {}
                                    recordFile = null
                                    elapsedMs = 0L
                                    errorMessage = "Recording was too short or failed. Please record for at least 0.5s."
                                    Toast.makeText(context, "Recording failed or too short — please try again", Toast.LENGTH_SHORT).show()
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
                    abortActiveRecording(deleteFile = true)
                    onDismiss()
                },
                onConfirm = {
                    abortActiveRecording(deleteFile = true)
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
    onDismiss: () -> Unit
) {
    var volume by remember(item.id) { mutableFloatStateOf(item.volume) }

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
                label = "Volume",
                value = volume,
                onValueChange = {
                    volume = it
                    onUpdateVolume(it)
                },
                valueRange = 0.0f..2.0f,
                valueText = "${(volume * 100f).roundToInt()}%",
                valueWidth = 46.dp,
                accentValueText = true
            )

            EditorSheetBottomBar(
                title = "Volume",
                onLeadingClick = onDismiss,
                onConfirm = {
                    onUpdateVolume(volume)
                    onDismiss()
                }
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
    val file = File(dir, "${id}.wav")
    if (file.exists() && file.length() > 1000L) {
        return file.absolutePath
    }

    val sampleRate = 44100
    val numSamples = (sampleRate * durationSec).toInt()
    val bytesPerSample = 2 // 16-bit
    val numChannels = 1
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
    }

    output.write(pcm.array())
    file.writeBytes(output.toByteArray())
    return file.absolutePath
}
