package com.flowcut.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

internal val EditorControlBarHeight = 34.dp

fun formatTimeMs(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val mins = totalSec / 60
    val secs = totalSec % 60
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

@Composable
fun PlaybackRow(
    canUndo: Boolean,
    canRedo: Boolean,
    onUndoClick: () -> Unit,
    onRedoClick: () -> Unit,
    currentMs: Long,
    totalMs: Long,
    isPlaying: Boolean,
    onPlayPauseClick: () -> Unit,
    onSeekScrub: (Long) -> Unit,
    onScrubStart: () -> Unit = {},
    onScrubEnd: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    PlaybackRow(
        canUndo = canUndo,
        canRedo = canRedo,
        onUndoClick = onUndoClick,
        onRedoClick = onRedoClick,
        currentMsProvider = { currentMs },
        totalMs = totalMs,
        isPlaying = isPlaying,
        onPlayPauseClick = onPlayPauseClick,
        onSeekScrub = onSeekScrub,
        onScrubStart = onScrubStart,
        onScrubEnd = onScrubEnd,
        modifier = modifier
    )
}

@Composable
fun PlaybackRow(
    canUndo: Boolean,
    canRedo: Boolean,
    onUndoClick: () -> Unit,
    onRedoClick: () -> Unit,
    currentMsProvider: () -> Long,
    totalMs: Long,
    isPlaying: Boolean,
    onPlayPauseClick: () -> Unit,
    onSeekScrub: (Long) -> Unit,
    onScrubStart: () -> Unit = {},
    onScrubEnd: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(EditorControlBarHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        // 1. Undo icon (36 dp x 34 dp comfortable touch target, 20 dp crisp icon)
        Box(
            modifier = Modifier
                .width(36.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .clickable(enabled = canUndo, role = Role.Button) { onUndoClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Undo,
                contentDescription = "Undo",
                tint = if (canUndo) colors.textPrimary else colors.textPrimary.copy(alpha = 0.38f),
                modifier = Modifier.size(20.dp)
            )
        }

        // 2. Redo icon (36 dp x 34 dp comfortable touch target, 20 dp crisp icon)
        Box(
            modifier = Modifier
                .width(36.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .clickable(enabled = canRedo, role = Role.Button) { onRedoClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Redo,
                contentDescription = "Redo",
                tint = if (canRedo) colors.textPrimary else colors.textPrimary.copy(alpha = 0.38f),
                modifier = Modifier.size(20.dp)
            )
        }

        // 3. Seekbar (weight 1f, full 34 dp tall touch-scrub area; reads playhead strictly in draw phase - Rule R3)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(horizontal = 4.dp)
                .pointerInput(totalMs) {
                    detectTapGestures { offset ->
                        if (totalMs > 0 && size.width > 0) {
                            onScrubStart()
                            val targetProgress = (offset.x / size.width).coerceIn(0f, 1f)
                            onSeekScrub((targetProgress * totalMs).toLong())
                            onScrubEnd()
                        }
                    }
                }
                .pointerInput(totalMs) {
                    detectDragGestures(
                        onDragStart = { onScrubStart() },
                        onDragEnd = { onScrubEnd() },
                        onDragCancel = { onScrubEnd() },
                        onDrag = { change, _ ->
                            change.consume()
                            if (totalMs > 0 && size.width > 0) {
                                val targetProgress = (change.position.x / size.width).coerceIn(0f, 1f)
                                onSeekScrub((targetProgress * totalMs).toLong())
                            }
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
            ) {
                val liveMs = currentMsProvider()
                val progress = if (totalMs > 0) (liveMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f) else 0f
                val corner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                // Track background
                drawRoundRect(
                    color = colors.borderStrong,
                    topLeft = Offset.Zero,
                    size = size,
                    cornerRadius = corner
                )
                // Filled part
                if (progress > 0f) {
                    drawRoundRect(
                        color = colors.accent,
                        topLeft = Offset.Zero,
                        size = Size(size.width * progress, size.height),
                        cornerRadius = corner
                    )
                }
            }
        }

        // 4. Time text "mm:ss / mm:ss" isolated leaf (only recomposes once per whole second)
        PlaybackTimeLabel(
            currentMsProvider = currentMsProvider,
            totalMs = totalMs,
            color = colors.textSecondary
        )

        // 5. Play / Pause icon (38 dp x 34 dp comfortable touch target, 22 dp crisp icon)
        Box(
            modifier = Modifier
                .width(38.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .clickable(role = Role.Button) { onPlayPauseClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (isPlaying) "Pause" else "Play",
                tint = colors.textPrimary,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun PlaybackTimeLabel(
    currentMsProvider: () -> Long,
    totalMs: Long,
    color: Color
) {
    val currentSec by remember(currentMsProvider) {
        derivedStateOf { currentMsProvider().coerceAtLeast(0L) / 1000L }
    }
    val timeString = remember(currentSec, totalMs / 1000L) {
        "${formatTimeMs(currentSec * 1000L)} / ${formatTimeMs(totalMs)}"
    }
    Text(
        text = timeString,
        color = color,
        fontSize = 11.sp,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
}
