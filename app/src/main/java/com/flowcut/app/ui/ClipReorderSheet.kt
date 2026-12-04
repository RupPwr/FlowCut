package com.flowcut.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Project
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import com.flowcut.app.model.ProgramTimeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Pure, deterministic clip reordering logic decoupled from Compose UI for fast unit testing.
 * Handles list reordering, transition & junction-mode preservation for intact adjacent pairs,
 * drag-offset preservation on slot swaps, and synced playhead computation.
 */
object ClipReorderLogic {
    const val GRID_COLUMNS = 4
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "heif")

    fun <T> reorderList(items: List<T>, fromIndex: Int, toIndex: Int): List<T> {
        if (items.isEmpty()) return items
        if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) {
            return items
        }
        val mutable = items.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        return mutable
    }

    fun hasOrderChanged(originalIds: List<String>, reorderedIds: List<String>): Boolean {
        if (originalIds.size != reorderedIds.size) return true
        for (i in originalIds.indices) {
            if (originalIds[i] != reorderedIds[i]) return true
        }
        return false
    }

    fun isValidPermutation(originalIds: List<String>, candidateIds: List<String>): Boolean {
        if (originalIds.size != candidateIds.size) return false
        val originalSet = originalIds.toHashSet()
        if (originalSet.size != originalIds.size) return false
        val candidateSet = candidateIds.toHashSet()
        return candidateSet.size == candidateIds.size && candidateSet == originalSet
    }

    /**
     * Preserves an existing transition only when the exact adjacent clip pair (leftId -> rightId)
     * remains adjacent in the same order after reordering, clamped to Section 4 invariants
     * (transition duration <= min(leftDur, rightDur) / 2). Newly formed junctions default to NONE.
     */
    fun remapTransitionsForReorder(
        originalClips: List<Clip>,
        reorderedClips: List<Clip>,
        originalTransitions: List<Transition>
    ): List<Transition> {
        if (reorderedClips.size <= 1) return emptyList()

        val originalPairTransitions = HashMap<Pair<String, String>, Transition>(originalTransitions.size)
        for (j in 0 until originalClips.size - 1) {
            val trans = originalTransitions.getOrNull(j) ?: continue
            originalPairTransitions[originalClips[j].id to originalClips[j + 1].id] = trans
        }

        val result = ArrayList<Transition>(reorderedClips.size - 1)
        for (j in 0 until reorderedClips.size - 1) {
            val left = reorderedClips[j]
            val right = reorderedClips[j + 1]
            val existing = originalPairTransitions[left.id to right.id]
            if (existing != null && existing.type != TransitionType.NONE) {
                val maxAllowed = minOf(left.durationMs, right.durationMs) / 2L
                val safeDur = existing.durationMs.coerceIn(0L, maxOf(0L, maxAllowed))
                result.add(existing.copy(durationMs = safeDur))
            } else {
                result.add(Transition(type = TransitionType.NONE, durationMs = 0L))
            }
        }
        return result
    }

    /**
     * Preserves custom GL junction transition styles for clip pairs that remained adjacent in order.
     */
    fun remapJunctionModesForReorder(
        originalClips: List<Clip>,
        reorderedClips: List<Clip>,
        existingModes: Map<Int, Int>
    ): Map<Int, Int> {
        if (reorderedClips.size <= 1 || existingModes.isEmpty()) return emptyMap()

        val originalPairModes = HashMap<Pair<String, String>, Int>(existingModes.size)
        for ((j, mode) in existingModes) {
            if (j in 0 until originalClips.size - 1) {
                originalPairModes[originalClips[j].id to originalClips[j + 1].id] = mode
            }
        }

        val remapped = LinkedHashMap<Int, Int>()
        for (j in 0 until reorderedClips.size - 1) {
            val mode = originalPairModes[reorderedClips[j].id to reorderedClips[j + 1].id]
            if (mode != null) {
                remapped[j] = mode
            }
        }
        return remapped
    }

    /**
     * Resolves the synchronized timeline playhead position (in ms) after committing a clip reorder.
     * When [focusClipId] exists in [reorderedClips], seeks directly to its new start position so
     * both Timeline and Preview immediately display the reordered clip in lockstep.
     */
    fun resolveSyncedPlayheadMsAfterReorder(
        reorderedClips: List<Clip>,
        reorderedTransitions: List<Transition>,
        focusClipId: String?,
        previousPlayheadMs: Long
    ): Long {
        if (reorderedClips.isEmpty()) return 0L
        val timeline = ProgramTimeline(Project(clips = reorderedClips, transitions = reorderedTransitions))
        val totalMs = timeline.total.coerceAtLeast(0L)
        if (focusClipId != null) {
            val idx = reorderedClips.indexOfFirst { it.id == focusClipId }
            if (idx in timeline.startMs.indices) {
                return timeline.startMs[idx].coerceIn(0L, totalMs)
            }
        }
        return previousPlayheadMs.coerceIn(0L, totalMs)
    }

    /**
     * Compensates drag translation offset on slot swap so the dragged square stays glued
     * under the user's finger with zero visual jump.
     */
    fun computeDragOffsetAfterSwap(
        currentDragOffsetX: Float,
        currentDragOffsetY: Float,
        fromSlotX: Int,
        fromSlotY: Int,
        toSlotX: Int,
        toSlotY: Int
    ): Pair<Float, Float> {
        return Pair(
            currentDragOffsetX + (fromSlotX - toSlotX).toFloat(),
            currentDragOffsetY + (fromSlotY - toSlotY).toFloat()
        )
    }

    fun isImagePath(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in IMAGE_EXTENSIONS
    }

    fun formatClipDurationMs(durationMs: Long): String {
        val safeMs = durationMs.coerceAtLeast(0L)
        val totalSeconds = TimeUnit.MILLISECONDS.toSeconds(safeMs)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        if (minutes > 0L) {
            return String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
        val remainderMs = safeMs - TimeUnit.SECONDS.toMillis(totalSeconds)
        val tenths = (remainderMs / 100L).coerceIn(0L, 9L)
        return String.format(Locale.US, "%d.%ds", seconds, tenths)
    }
}

/**
 * Bounded async thumbnail cache dedicated to the Clip Reorder square grid.
 * Decodes small 180x180 RGB_565 thumbnails once off the main thread so drag-and-drop runs at 60 FPS.
 */
private object ClipReorderThumbnailCache {
    private const val TARGET_SIZE_PX = 180
    private val cache = object : LruCache<String, ImageBitmap>(64) {}

    fun buildKey(path: String, sourceInUs: Long): String = "$path@$sourceInUs"

    fun peek(key: String): ImageBitmap? = synchronized(cache) { cache.get(key) }

    suspend fun loadOrDecode(path: String, sourceInUs: Long): ImageBitmap? {
        val key = buildKey(path, sourceInUs)
        peek(key)?.let { return it }

        return withContext(Dispatchers.IO) {
            peek(key)?.let { return@withContext it }
            val decoded = decodeThumbnailBitmap(path, sourceInUs)
            val imageBitmap = decoded?.asImageBitmap()
            if (imageBitmap != null) {
                synchronized(cache) {
                    cache.put(key, imageBitmap)
                }
            }
            imageBitmap
        }
    }

    private fun decodeThumbnailBitmap(path: String, sourceInUs: Long): Bitmap? {
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.exists()) return null

        return if (ClipReorderLogic.isImagePath(path)) {
            decodeSampledImage(path)
        } else {
            decodeVideoFrame(path, sourceInUs)
        }
    }

    private fun decodeSampledImage(path: String): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            var sample = 1
            while ((srcW / (sample * 2)) >= TARGET_SIZE_PX && (srcH / (sample * 2)) >= TARGET_SIZE_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(path, opts)
        }.getOrNull()
    }

    private fun decodeVideoFrame(path: String, sourceInUs: Long): Bitmap? {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {}
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val safeTimeUs = sourceInUs.coerceAtLeast(0L)
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val params = MediaMetadataRetriever.BitmapParams().apply {
                        preferredConfig = Bitmap.Config.RGB_565
                    }
                    retriever.getScaledFrameAtTime(
                        safeTimeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        TARGET_SIZE_PX,
                        TARGET_SIZE_PX,
                        params
                    )
                } catch (_: Throwable) {
                    null
                } ?: retriever.getScaledFrameAtTime(
                    safeTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    TARGET_SIZE_PX,
                    TARGET_SIZE_PX
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    safeTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    TARGET_SIZE_PX,
                    TARGET_SIZE_PX
                )
            } else {
                retriever.getFrameAtTime(safeTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            if (raw != null && (raw.width > TARGET_SIZE_PX * 2 || raw.height > TARGET_SIZE_PX * 2)) {
                val scale = TARGET_SIZE_PX.toFloat() / minOf(raw.width, raw.height).coerceAtLeast(1)
                val outW = (raw.width * scale).toInt().coerceAtLeast(1)
                val outH = (raw.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(raw, outW, outH, true)
                if (scaled !== raw) raw.recycle()
                scaled
            } else {
                raw
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}

/**
 * Compact state holder for the Main Clip Layer Long-Press Reorder Bottom Sheet.
 * Kept outside EditorScreen() to preserve JVM 64KB bytecode headroom.
 */
internal class ClipReorderSheetState {
    var isVisible by mutableStateOf(false)
    var initialClipId by mutableStateOf<String?>(null)

    fun open(clipId: String?) {
        initialClipId = clipId
        isVisible = true
    }

    fun dismiss() {
        isVisible = false
        initialClipId = null
    }
}

@Composable
internal fun ClipReorderSheetHost(
    state: ClipReorderSheetState,
    clips: List<Clip>,
    resolvedViewModel: EditorViewModel?,
    snapshotHolder: com.flowcut.app.core.timeline.SnapshotHolder,
    playbackController: com.flowcut.app.core.playback.PlaybackController,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit,
    onSeek: (Long) -> Unit,
    onSelectClip: (Int) -> Unit
) {
    if (!state.isVisible || clips.isEmpty()) return

    val clipSourceInUsMap = remember(clips, resolvedViewModel) {
        clips.associate { clip ->
            clip.id to (resolvedViewModel?.clipTimeMaps?.get(clip.id)?.inUs ?: 0L)
        }
    }

    ClipReorderBottomSheet(
        clips = clips,
        clipSourceInUs = clipSourceInUsMap,
        initialClipId = state.initialClipId,
        onCancel = { state.dismiss() },
        onDone = { reorderedIds, lastMovedClipId ->
            val result = resolvedViewModel?.reorderClips(
                orderedClipIds = reorderedIds,
                focusClipId = lastMovedClipId
            )
            if (result != null) {
                snapshotHolder.current = result.newSnapshot
                playbackController.seekTo(msToUs(result.syncedPlayheadMs))
                onSeek(result.syncedPlayheadMs)
                result.newSelectedClipIndex?.let { onSelectClip(it) }
                previewRenderer.clearTrimPreview()
                previewRenderer.requestAccurateSeek()
                onWakeFrameDriver()
            }
            state.dismiss()
        }
    )
}

/**
 * Main Clip Layer Reorder Bottom Sheet.
 * Displays all timeline clips as equal-sized 1:1 square cards in a 4-column grid,
 * supports smooth 60 FPS long-press drag & drop reordering via GPU graphicsLayer translation
 * + animated neighbor placement, and commits changes only on Done (✓) while discarding on Close (✕).
 */
@Composable
internal fun ClipReorderBottomSheet(
    clips: List<Clip>,
    clipSourceInUs: Map<String, Long>,
    initialClipId: String?,
    onCancel: () -> Unit,
    onDone: (reorderedClipIds: List<String>, lastMovedClipId: String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val hapticFeedback = LocalHapticFeedback.current
    val density = LocalDensity.current
    val edgeScrollZonePx = with(density) { 44.dp.toPx() }
    val maxAutoScrollPxPerSec = with(density) { 420.dp.toPx() }

    val originalIds = remember(clips) { clips.map { it.id } }
    var workingClips by remember(clips) { mutableStateOf(clips) }
    var draggingClipId by remember { mutableStateOf<String?>(null) }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var lastMovedClipId by remember(initialClipId) { mutableStateOf(initialClipId) }
    var autoScrollVelocityPxPerSec by remember { mutableFloatStateOf(0f) }

    val gridState = rememberLazyGridState()
    val currentWorkingClips by rememberUpdatedState(workingClips)
    val currentDraggingId by rememberUpdatedState(draggingClipId)

    val hasChanges = remember(originalIds, workingClips) {
        ClipReorderLogic.hasOrderChanged(originalIds, workingClips.map { it.id })
    }

    // Smooth vsync-aligned auto-scroll when dragging near the top or bottom edge of the grid
    LaunchedEffect(draggingClipId) {
        if (draggingClipId == null) {
            autoScrollVelocityPxPerSec = 0f
            return@LaunchedEffect
        }
        var lastFrameNs = 0L
        while (isActive && draggingClipId != null) {
            val scrollDelta = withFrameNanos { frameNs ->
                val delta = if (lastFrameNs != 0L && autoScrollVelocityPxPerSec != 0f) {
                    val dtSec = ((frameNs - lastFrameNs).coerceIn(0L, 50_000_000L)) * 1e-9f
                    autoScrollVelocityPxPerSec * dtSec
                } else {
                    0f
                }
                lastFrameNs = frameNs
                delta
            }
            if (scrollDelta != 0f) {
                val consumed = gridState.scrollBy(scrollDelta)
                if (consumed != 0f) {
                    dragOffsetY += consumed
                }
            }
        }
    }

    val handleCancel = {
        draggingClipId = null
        dragOffsetX = 0f
        dragOffsetY = 0f
        autoScrollVelocityPxPerSec = 0f
        onCancel()
    }

    val handleDone = {
        draggingClipId = null
        dragOffsetX = 0f
        dragOffsetY = 0f
        autoScrollVelocityPxPerSec = 0f
        onDone(workingClips.map { it.id }, lastMovedClipId)
    }

    BackHandler { handleCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = handleCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp)
        ) {
            // Top Header: Close (✕), Title + Count, Done (✓)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleCancel,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = "Reorder Clips",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                        Text(
                            text = "• ${workingClips.size}",
                            color = if (hasChanges) PINK_RED_ACCENT else Color(0xFF8E8E93),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                    Text(
                        text = if (workingClips.size > 1) {
                            "Long press & drag to reorder"
                        } else {
                            "Add more clips to reorder"
                        },
                        color = Color(0xFF8E8E93),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = handleDone,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 4-Column Square Clip Grid with Zero-Layout-Pass GPU Drag & Drop
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(ClipReorderLogic.GRID_COLUMNS),
                    state = gridState,
                    userScrollEnabled = draggingClipId == null,
                    contentPadding = PaddingValues(0.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(gridState) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { downOffset ->
                                    val hitInfo = gridState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
                                        val left = info.offset.x.toFloat()
                                        val top = info.offset.y.toFloat()
                                        val right = left + info.size.width.toFloat()
                                        val bottom = top + info.size.height.toFloat()
                                        downOffset.x in left..right && downOffset.y in top..bottom
                                    }
                                    val clipId = hitInfo?.key as? String
                                    if (clipId != null) {
                                        draggingClipId = clipId
                                        lastMovedClipId = clipId
                                        dragOffsetX = 0f
                                        dragOffsetY = 0f
                                        autoScrollVelocityPxPerSec = 0f
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                    }
                                },
                                onDragEnd = {
                                    draggingClipId = null
                                    dragOffsetX = 0f
                                    dragOffsetY = 0f
                                    autoScrollVelocityPxPerSec = 0f
                                },
                                onDragCancel = {
                                    draggingClipId = null
                                    dragOffsetX = 0f
                                    dragOffsetY = 0f
                                    autoScrollVelocityPxPerSec = 0f
                                },
                                onDrag = { change, dragAmount ->
                                    val activeId = currentDraggingId ?: return@detectDragGesturesAfterLongPress
                                    change.consume()
                                    dragOffsetX += dragAmount.x
                                    dragOffsetY += dragAmount.y

                                    val visibleItems = gridState.layoutInfo.visibleItemsInfo
                                    val draggedInfo = visibleItems.firstOrNull { it.key == activeId }
                                        ?: return@detectDragGesturesAfterLongPress

                                    val draggedCenterX = draggedInfo.offset.x + (draggedInfo.size.width * 0.5f) + dragOffsetX
                                    val draggedCenterY = draggedInfo.offset.y + (draggedInfo.size.height * 0.5f) + dragOffsetY

                                    // Auto-scroll velocity when dragging near top/bottom viewport edge
                                    val viewportHeight = gridState.layoutInfo.viewportSize.height.toFloat()
                                    autoScrollVelocityPxPerSec = when {
                                        draggedCenterY < edgeScrollZonePx && gridState.canScrollBackward -> {
                                            val factor = ((edgeScrollZonePx - draggedCenterY) / edgeScrollZonePx).coerceIn(0f, 1f)
                                            -maxAutoScrollPxPerSec * factor
                                        }
                                        draggedCenterY > viewportHeight - edgeScrollZonePx && gridState.canScrollForward -> {
                                            val factor = ((draggedCenterY - (viewportHeight - edgeScrollZonePx)) / edgeScrollZonePx).coerceIn(0f, 1f)
                                            maxAutoScrollPxPerSec * factor
                                        }
                                        else -> 0f
                                    }

                                    val targetInfo = visibleItems.firstOrNull { candidate ->
                                        candidate.key != activeId &&
                                            draggedCenterX >= candidate.offset.x.toFloat() &&
                                            draggedCenterX <= (candidate.offset.x + candidate.size.width).toFloat() &&
                                            draggedCenterY >= candidate.offset.y.toFloat() &&
                                            draggedCenterY <= (candidate.offset.y + candidate.size.height).toFloat()
                                    }

                                    if (targetInfo != null) {
                                        val targetId = targetInfo.key as? String ?: return@detectDragGesturesAfterLongPress
                                        val listNow = currentWorkingClips
                                        val fromIdx = listNow.indexOfFirst { it.id == activeId }
                                        val toIdx = listNow.indexOfFirst { it.id == targetId }
                                        if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) {
                                            val (adjustedX, adjustedY) = ClipReorderLogic.computeDragOffsetAfterSwap(
                                                currentDragOffsetX = dragOffsetX,
                                                currentDragOffsetY = dragOffsetY,
                                                fromSlotX = draggedInfo.offset.x,
                                                fromSlotY = draggedInfo.offset.y,
                                                toSlotX = targetInfo.offset.x,
                                                toSlotY = targetInfo.offset.y
                                            )
                                            dragOffsetX = adjustedX
                                            dragOffsetY = adjustedY
                                            workingClips = ClipReorderLogic.reorderList(listNow, fromIdx, toIdx)
                                            lastMovedClipId = activeId
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    }
                                }
                            )
                        }
                ) {
                    itemsIndexed(
                        items = workingClips,
                        key = { _, clip -> clip.id }
                    ) { index, clip ->
                        val isDragging = clip.id == draggingClipId
                        val isHighlighted = isDragging || (draggingClipId == null && clip.id == lastMovedClipId)
                        val sourceInUs = clipSourceInUs[clip.id] ?: 0L

                        val itemModifier = if (isDragging) {
                            Modifier
                                .zIndex(10f)
                                .graphicsLayer {
                                    translationX = dragOffsetX
                                    translationY = dragOffsetY
                                    scaleX = 1.07f
                                    scaleY = 1.07f
                                    shadowElevation = 20f
                                    alpha = 0.96f
                                }
                        } else {
                            Modifier
                                .zIndex(0f)
                                .animateItem(
                                    placementSpec = spring(
                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                        stiffness = Spring.StiffnessMediumLow
                                    )
                                )
                        }

                        ClipReorderSquareCard(
                            clip = clip,
                            orderNumber = index + 1,
                            sourceInUs = sourceInUs,
                            isDragging = isDragging,
                            isHighlighted = isHighlighted,
                            modifier = itemModifier
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClipReorderSquareCard(
    clip: Clip,
    orderNumber: Int,
    sourceInUs: Long,
    isDragging: Boolean,
    isHighlighted: Boolean,
    modifier: Modifier = Modifier
) {
    val cacheKey = remember(clip.path, sourceInUs) {
        ClipReorderThumbnailCache.buildKey(clip.path, sourceInUs)
    }
    var thumbnail by remember(cacheKey) {
        mutableStateOf(ClipReorderThumbnailCache.peek(cacheKey))
    }

    LaunchedEffect(cacheKey) {
        if (thumbnail == null) {
            thumbnail = ClipReorderThumbnailCache.loadOrDecode(clip.path, sourceInUs)
        }
    }

    val durationText = remember(clip.durationMs) {
        ClipReorderLogic.formatClipDurationMs(clip.durationMs)
    }
    val shape = FlowCutShapes.Control

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .background(DARK_CARD_BG)
            .border(
                BorderStroke(
                    width = if (isDragging) 2.2.dp else if (isHighlighted) 1.5.dp else 0.75.dp,
                    color = if (isDragging || isHighlighted) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                ),
                shape = shape
            )
    ) {
        val bmp = thumbnail
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "Clip $orderNumber",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0xFF282A34), Color(0xFF17181E))
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Movie,
                    contentDescription = "Clip $orderNumber",
                    tint = Color(0xFF6E7180),
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        // Top-left Order Number Badge
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(5.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(
                    if (isDragging) PINK_RED_ACCENT else Color(0xCC0D0E12)
                )
                .padding(horizontal = 5.dp, vertical = 1.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "$orderNumber",
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }

        // Top-right subtle drag handle glyph
        Icon(
            imageVector = Icons.Default.DragIndicator,
            contentDescription = null,
            tint = if (isDragging) PINK_RED_ACCENT else Color.White.copy(alpha = 0.70f),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(14.dp)
        )

        // Bottom Duration Scrim
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xD90D0E12))
                    )
                )
                .padding(horizontal = 5.dp, vertical = 4.dp),
            contentAlignment = Alignment.CenterEnd
        ) {
            Text(
                text = durationText,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip
            )
        }
    }
}
