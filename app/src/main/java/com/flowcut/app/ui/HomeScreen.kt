package com.flowcut.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowcut.app.engine.PreviewRenderer
import com.flowcut.app.model.Project
import com.flowcut.app.storage.DraftLibraryUtils
import com.flowcut.app.storage.ProjectDraftSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Pure formatting helpers for [HomeScreen] draft tiles and metadata.
 */
object HomeScreenUtils {
    /**
     * Formats duration in reference compact style `m:ss.t` (e.g. `0:02.5`, `0:15.5`, `1:18.0`).
     */
    fun formatDraftDuration(durationMs: Long): String {
        val safeMs = durationMs.coerceAtLeast(0L)
        val totalTenths = (safeMs + 50L) / 100L
        val tenths = totalTenths % 10L
        val totalSeconds = totalTenths / 10L
        val seconds = totalSeconds % 60L
        val minutes = totalSeconds / 60L
        return String.format(Locale.US, "%d:%02d.%d", minutes, seconds, tenths)
    }
}

private enum class DraftsLayoutMode {
    GRID,
    LIST
}

/**
 * FlowCut HomeScreen:
 * - Minimal dark studio header with FlowCut wordmark and settings icon
 * - Prominent centered "New Project" hero banner using FlowCut's Blue Gradient theme (#0251C0 -> #297CE8)
 * - Clean "Drafts" section directly below (no extra feature shortcuts row) with info trigger & grid/list toggle
 * - 3-column full-bleed thumbnail draft grid with bottom-left duration (`m:ss.t`) and bottom-right `•••` actions
 */
@Composable
fun HomeScreen(
    currentProject: Project,
    onNewProjectClick: () -> Unit,
    onResumeProjectClick: () -> Unit,
    onResetAndNewProjectClick: () -> Unit,
    modifier: Modifier = Modifier,
    drafts: List<ProjectDraftSummary> = emptyList(),
    onOpenDraft: ((String) -> Unit)? = null,
    onRenameDraft: ((String, String) -> Unit)? = null,
    onDuplicateDraft: ((String) -> Unit)? = null,
    onDeleteDraft: ((String) -> Unit)? = null
) {
    val colors = FlowCutTheme.colors

    // Fallback summary if caller hasn't migrated to multi-draft list yet
    val effectiveDrafts = remember(drafts, currentProject) {
        if (drafts.isNotEmpty()) {
            drafts
        } else if (currentProject.clips.isNotEmpty()) {
            listOf(
                ProjectDraftSummary(
                    id = "__current__",
                    title = "Current Draft",
                    updatedAtMs = System.currentTimeMillis(),
                    clipCount = currentProject.clips.size,
                    totalDurationMs = currentProject.clips.sumOf { it.durationMs },
                    aspectRatioLabel = PreviewRenderer.currentAspectRatioMode.label,
                    coverPath = currentProject.clips.firstOrNull()?.path,
                    coverTimeUs = 0L
                )
            )
        } else {
            emptyList()
        }
    }

    var layoutMode by remember { mutableStateOf(DraftsLayoutMode.GRID) }
    var showDraftsInfoDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var renamingDraft by remember { mutableStateOf<ProjectDraftSummary?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingDraft by remember { mutableStateOf<ProjectDraftSummary?>(null) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surface0)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 1. Minimal Top Brand Header (Wordmark on left, Settings icon on right)
            item(span = { GridItemSpan(3) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "FlowCut",
                        fontSize = 23.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = colors.textPrimary,
                        letterSpacing = (-0.4).sp
                    )

                    IconButton(
                        onClick = { showSettingsDialog = true },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Settings",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }

            // 2. Hero "New Project" Gradient Card (FlowCut Blue Gradient theme, centered [+] & label)
            item(span = { GridItemSpan(3) }) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 14.dp)
                        .height(128.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.accentGradient)
                        .clickable { onNewProjectClick() },
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Color.White),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Create New Project",
                                tint = colors.accentStart,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "New Project",
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White,
                            letterSpacing = 0.1.sp
                        )
                    }
                }
            }

            // 3. "Drafts" Section Header (Drafts + info icon on left, list/grid toggle on right)
            item(span = { GridItemSpan(3) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { showDraftsInfoDialog = true }
                            .padding(vertical = 4.dp, horizontal = 2.dp)
                    ) {
                        Text(
                            text = "Drafts",
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = "About drafts",
                            tint = colors.textMuted,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            layoutMode = if (layoutMode == DraftsLayoutMode.GRID) {
                                DraftsLayoutMode.LIST
                            } else {
                                DraftsLayoutMode.GRID
                            }
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (layoutMode == DraftsLayoutMode.GRID) {
                                Icons.AutoMirrored.Filled.FormatListBulleted
                            } else {
                                Icons.Default.GridView
                            },
                            contentDescription = if (layoutMode == DraftsLayoutMode.GRID) {
                                "Switch to list view"
                            } else {
                                "Switch to grid view"
                            },
                            tint = colors.textSecondary,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }
            }

            // 4. Drafts Grid / List or Clean Empty State
            if (effectiveDrafts.isEmpty()) {
                item(span = { GridItemSpan(3) }) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surface1,
                        border = BorderStroke(0.5.dp, colors.border)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 34.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(colors.surface2),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Movie,
                                    contentDescription = null,
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "No drafts yet",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.textPrimary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Tap New Project above to start editing. Your work auto-saves here.",
                                fontSize = 12.5.sp,
                                color = colors.textSecondary,
                                lineHeight = 18.sp,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            } else if (layoutMode == DraftsLayoutMode.GRID) {
                items(effectiveDrafts, key = { it.id }) { draft ->
                    DraftGridTile(
                        draft = draft,
                        colors = colors,
                        onOpen = {
                            if (draft.id == "__current__" || onOpenDraft == null) {
                                onResumeProjectClick()
                            } else {
                                onOpenDraft(draft.id)
                            }
                        },
                        onRenameClick = if (onRenameDraft != null && draft.id != "__current__") {
                            {
                                renamingDraft = draft
                                renameText = draft.title
                            }
                        } else null,
                        onDuplicateClick = if (onDuplicateDraft != null && draft.id != "__current__") {
                            { onDuplicateDraft(draft.id) }
                        } else null,
                        onDeleteClick = {
                            deletingDraft = draft
                        }
                    )
                }
            } else {
                items(effectiveDrafts, key = { it.id }, span = { GridItemSpan(3) }) { draft ->
                    DraftListRow(
                        draft = draft,
                        colors = colors,
                        onOpen = {
                            if (draft.id == "__current__" || onOpenDraft == null) {
                                onResumeProjectClick()
                            } else {
                                onOpenDraft(draft.id)
                            }
                        },
                        onRenameClick = if (onRenameDraft != null && draft.id != "__current__") {
                            {
                                renamingDraft = draft
                                renameText = draft.title
                            }
                        } else null,
                        onDuplicateClick = if (onDuplicateDraft != null && draft.id != "__current__") {
                            { onDuplicateDraft(draft.id) }
                        } else null,
                        onDeleteClick = {
                            deletingDraft = draft
                        }
                    )
                }
            }
        }
    }

    // Drafts Info Dialog
    if (showDraftsInfoDialog) {
        AlertDialog(
            onDismissRequest = { showDraftsInfoDialog = false },
            containerColor = colors.surface1,
            title = {
                Text(
                    text = "About Drafts",
                    color = colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp
                )
            },
            text = {
                Text(
                    text = "Projects are auto-saved locally in FlowCut as you edit. Keep original media files in your device gallery so drafts remain playable.",
                    color = colors.textSecondary,
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp
                )
            },
            confirmButton = {
                TextButton(onClick = { showDraftsInfoDialog = false }) {
                    Text("Got it", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }

    // Settings / Studio Info Dialog
    if (showSettingsDialog) {
        AlertDialog(
            onDismissRequest = { showSettingsDialog = false },
            containerColor = colors.surface1,
            title = {
                Text(
                    text = "FlowCut Settings",
                    color = colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Saved Drafts", color = colors.textSecondary, fontSize = 13.5.sp)
                        Text(
                            text = "${effectiveDrafts.size}",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Auto-Save", color = colors.textSecondary, fontSize = 13.5.sp)
                        Text(
                            text = "Enabled",
                            color = colors.accent,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Drafts Layout", color = colors.textSecondary, fontSize = 13.5.sp)
                        Text(
                            text = if (layoutMode == DraftsLayoutMode.GRID) "3-Column Grid" else "List View",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettingsDialog = false }) {
                    Text("Close", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }

    // Rename Draft Dialog
    renamingDraft?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingDraft = null },
            containerColor = colors.surface1,
            title = {
                Text(
                    text = "Rename Project",
                    color = colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp
                )
            },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { if (it.length <= 40) renameText = it },
                    singleLine = true,
                    placeholder = { Text("Project name", color = colors.textMuted) },
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surface2,
                        unfocusedContainerColor = colors.surface2,
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary,
                        focusedIndicatorColor = colors.accent,
                        unfocusedIndicatorColor = colors.border,
                        cursorColor = colors.accent
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = renameText.trim()
                        if (trimmed.isNotEmpty()) {
                            onRenameDraft?.invoke(target.id, trimmed)
                        }
                        renamingDraft = null
                    }
                ) {
                    Text("Save", color = colors.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingDraft = null }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
    }

    // Delete Draft Confirmation Dialog
    deletingDraft?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingDraft = null },
            containerColor = colors.surface1,
            title = {
                Text(
                    text = "Delete \"${target.title}\"?",
                    color = colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp
                )
            },
            text = {
                Text(
                    text = "This removes the saved draft from FlowCut. Original videos in your gallery stay safe.",
                    color = colors.textSecondary,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingDraft = null
                        if (target.id == "__current__" || onDeleteDraft == null) {
                            onResetAndNewProjectClick()
                        } else {
                            onDeleteDraft(target.id)
                        }
                    }
                ) {
                    Text("Delete", color = colors.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingDraft = null }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
    }
}

/**
 * Full-bleed 3-column draft thumbnail tile matching the reference layout:
 * subtle rounded corners, clean bottom scrim, duration bottom-left, `•••` menu bottom-right.
 */
@Composable
private fun DraftGridTile(
    draft: ProjectDraftSummary,
    colors: FlowCutColors,
    onOpen: () -> Unit,
    onRenameClick: (() -> Unit)?,
    onDuplicateClick: (() -> Unit)?,
    onDeleteClick: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var thumbBitmap by remember(draft.id, draft.coverPath, draft.coverTimeUs) {
        mutableStateOf<Bitmap?>(null)
    }

    LaunchedEffect(draft.id, draft.coverPath, draft.coverTimeUs) {
        val path = draft.coverPath ?: return@LaunchedEffect
        thumbBitmap = withContext(Dispatchers.IO) {
            decodeDraftThumbnail(path, draft.coverTimeUs)
        }
    }

    val durationFormatted = remember(draft.totalDurationMs) {
        HomeScreenUtils.formatDraftDuration(draft.totalDurationMs)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.76f)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.surface2)
            .clickable { onOpen() }
    ) {
        if (thumbBitmap != null) {
            Image(
                bitmap = thumbBitmap!!.asImageBitmap(),
                contentDescription = draft.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier
                    .size(28.dp)
                    .align(Alignment.Center)
            )
        }

        // Bottom readability scrim
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))
                    )
                )
        )

        // Bottom overlay row: duration on left, horizontal three-dot overflow on right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(start = 7.dp, end = 2.dp, bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = durationFormatted,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                maxLines = 1
            )

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(26.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreHoriz,
                        contentDescription = "Draft options",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }

                DraftOptionsMenu(
                    expanded = menuExpanded,
                    draftTitle = draft.title,
                    colors = colors,
                    onDismiss = { menuExpanded = false },
                    onRenameClick = onRenameClick,
                    onDuplicateClick = onDuplicateClick,
                    onDeleteClick = onDeleteClick
                )
            }
        }
    }
}

/**
 * Compact list row shown when the user toggles from 3-column Grid to List view.
 */
@Composable
private fun DraftListRow(
    draft: ProjectDraftSummary,
    colors: FlowCutColors,
    onOpen: () -> Unit,
    onRenameClick: (() -> Unit)?,
    onDuplicateClick: (() -> Unit)?,
    onDeleteClick: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var thumbBitmap by remember(draft.id, draft.coverPath, draft.coverTimeUs) {
        mutableStateOf<Bitmap?>(null)
    }

    LaunchedEffect(draft.id, draft.coverPath, draft.coverTimeUs) {
        val path = draft.coverPath ?: return@LaunchedEffect
        thumbBitmap = withContext(Dispatchers.IO) {
            decodeDraftThumbnail(path, draft.coverTimeUs)
        }
    }

    val durationFormatted = remember(draft.totalDurationMs) {
        HomeScreenUtils.formatDraftDuration(draft.totalDurationMs)
    }
    val clipText = if (draft.clipCount == 1) "1 clip" else "${draft.clipCount} clips"
    val timeAgo = remember(draft.updatedAtMs) {
        DraftLibraryUtils.formatRelativeTime(draft.updatedAtMs, System.currentTimeMillis())
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surface1)
            .border(0.5.dp, colors.border, RoundedCornerShape(10.dp))
            .clickable { onOpen() }
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(width = 56.dp, height = 70.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(colors.surface2),
            contentAlignment = Alignment.Center
        ) {
            if (thumbBitmap != null) {
                Image(
                    bitmap = thumbBitmap!!.asImageBitmap(),
                    contentDescription = draft.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = colors.textMuted,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = draft.title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "$durationFormatted · $clipText",
                fontSize = 12.sp,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = timeAgo,
                fontSize = 11.sp,
                color = colors.textMuted,
                maxLines = 1
            )
        }

        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.MoreHoriz,
                    contentDescription = "Draft options",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            DraftOptionsMenu(
                expanded = menuExpanded,
                draftTitle = draft.title,
                colors = colors,
                onDismiss = { menuExpanded = false },
                onRenameClick = onRenameClick,
                onDuplicateClick = onDuplicateClick,
                onDeleteClick = onDeleteClick
            )
        }
    }
}

@Composable
private fun DraftOptionsMenu(
    expanded: Boolean,
    draftTitle: String,
    colors: FlowCutColors,
    onDismiss: () -> Unit,
    onRenameClick: (() -> Unit)?,
    onDuplicateClick: (() -> Unit)?,
    onDeleteClick: () -> Unit
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = colors.surface2
    ) {
        if (draftTitle.isNotBlank()) {
            Text(
                text = draftTitle,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
            HorizontalDivider(color = colors.border, thickness = 0.5.dp)
        }
        if (onRenameClick != null) {
            DropdownMenuItem(
                text = { Text("Rename", color = colors.textPrimary, fontSize = 13.sp) },
                leadingIcon = {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(17.dp)
                    )
                },
                onClick = {
                    onDismiss()
                    onRenameClick()
                }
            )
        }
        if (onDuplicateClick != null) {
            DropdownMenuItem(
                text = { Text("Duplicate", color = colors.textPrimary, fontSize = 13.sp) },
                leadingIcon = {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(17.dp)
                    )
                },
                onClick = {
                    onDismiss()
                    onDuplicateClick()
                }
            )
        }
        DropdownMenuItem(
            text = { Text("Delete", color = colors.danger, fontSize = 13.sp) },
            leadingIcon = {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = null,
                    tint = colors.danger,
                    modifier = Modifier.size(17.dp)
                )
            },
            onClick = {
                onDismiss()
                onDeleteClick()
            }
        )
    }
}

private fun decodeDraftThumbnail(path: String, coverTimeUs: Long): Bitmap? {
    val file = File(path)
    if (!file.exists() || !file.canRead()) return null

    // Handle custom image cover files directly without MediaMetadataRetriever
    val lower = path.lowercase(Locale.US)
    val isImage = lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
        lower.endsWith(".png") || lower.endsWith(".webp")
    if (isImage) {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            val maxDim = maxOf(opts.outWidth, opts.outHeight)
            while (maxDim / (sample * 2) >= 360) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) {
            null
        }
    }

    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        val raw = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                coverTimeUs.coerceAtLeast(0L),
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                360,
                480
            ) ?: retriever.getFrameAtTime(coverTimeUs.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } else {
            retriever.getFrameAtTime(coverTimeUs.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
        if (raw != null && (raw.width > 480 || raw.height > 480)) {
            val scale = 420f / maxOf(raw.width, raw.height).toFloat()
            val scaled = Bitmap.createScaledBitmap(
                raw,
                (raw.width * scale).toInt().coerceAtLeast(1),
                (raw.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (scaled != raw) raw.recycle()
            scaled
        } else {
            raw
        }
    } catch (_: Exception) {
        null
    } finally {
        try { retriever.release() } catch (_: Exception) {}
    }
}
