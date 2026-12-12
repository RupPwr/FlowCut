package com.flowcut.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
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
import com.flowcut.app.engine.RenderStateStore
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

    fun toggleDraftSelection(selectedIds: Set<String>, draftId: String): Set<String> {
        return if (draftId in selectedIds) {
            selectedIds - draftId
        } else {
            selectedIds + draftId
        }
    }

    fun toggleSelectAllDrafts(selectedIds: Set<String>, allDraftIds: List<String>): Set<String> {
        if (allDraftIds.isEmpty()) return emptySet()
        val allSelected = allDraftIds.all { it in selectedIds }
        return if (allSelected) emptySet() else allDraftIds.toSet()
    }

    fun pruneSelection(selectedIds: Set<String>, availableDraftIds: Collection<String>): Set<String> {
        if (selectedIds.isEmpty() || availableDraftIds.isEmpty()) return emptySet()
        val available = availableDraftIds.toSet()
        return selectedIds.filterTo(LinkedHashSet()) { it in available }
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
    onDeleteDraft: ((String) -> Unit)? = null,
    onDeleteDrafts: ((Set<String>) -> Unit)? = null,
    onSettingsClick: () -> Unit = {}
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
                    aspectRatioLabel = RenderStateStore.currentAspectRatioMode.label,
                    coverPath = currentProject.clips.firstOrNull()?.path,
                    coverTimeUs = 0L
                )
            )
        } else {
            emptyList()
        }
    }

    var layoutMode by remember { mutableStateOf(DraftsLayoutMode.GRID) }
    var isSelectionMode by remember { mutableStateOf(false) }
    var selectedDraftIds by remember { mutableStateOf(emptySet<String>()) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var showDraftsInfoDialog by remember { mutableStateOf(false) }
    var renamingDraft by remember { mutableStateOf<ProjectDraftSummary?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingDraft by remember { mutableStateOf<ProjectDraftSummary?>(null) }

    LaunchedEffect(effectiveDrafts) {
        val pruned = HomeScreenUtils.pruneSelection(selectedDraftIds, effectiveDrafts.map { it.id })
        if (pruned != selectedDraftIds) {
            selectedDraftIds = pruned
        }
        if (effectiveDrafts.isEmpty() && isSelectionMode) {
            isSelectionMode = false
            selectedDraftIds = emptySet()
            showBatchDeleteDialog = false
        }
    }

    BackHandler(enabled = isSelectionMode) {
        isSelectionMode = false
        selectedDraftIds = emptySet()
        showBatchDeleteDialog = false
    }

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
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = if (isSelectionMode) 92.dp else 24.dp
            ),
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
                        onClick = onSettingsClick,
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

            // 3. "Drafts" Section Header (Drafts + info icon on left, menu / selection-close on right)
            item(span = { GridItemSpan(3) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    if (isSelectionMode) {
                        Text(
                            text = if (selectedDraftIds.isEmpty()) {
                                "Select drafts"
                            } else {
                                "${selectedDraftIds.size} selected"
                            },
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary,
                            modifier = Modifier.padding(vertical = 4.dp, horizontal = 2.dp)
                        )
                    } else {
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
                    }

                    IconButton(
                        onClick = {
                            if (isSelectionMode) {
                                isSelectionMode = false
                                selectedDraftIds = emptySet()
                                showBatchDeleteDialog = false
                            } else if (effectiveDrafts.isNotEmpty()) {
                                selectedDraftIds = emptySet()
                                isSelectionMode = true
                            }
                        },
                        enabled = isSelectionMode || effectiveDrafts.isNotEmpty(),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (isSelectionMode) {
                                Icons.Default.Close
                            } else {
                                Icons.AutoMirrored.Filled.FormatListBulleted
                            },
                            contentDescription = if (isSelectionMode) {
                                "Exit selection mode"
                            } else {
                                "Select drafts"
                            },
                            tint = when {
                                isSelectionMode -> colors.textPrimary
                                effectiveDrafts.isNotEmpty() -> colors.textSecondary
                                else -> colors.textMuted.copy(alpha = 0.45f)
                            },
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
                        shape = FlowCutShapes.Control,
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
                    val isSelected = draft.id in selectedDraftIds
                    DraftGridTile(
                        draft = draft,
                        colors = colors,
                        isSelectionMode = isSelectionMode,
                        isSelected = isSelected,
                        onToggleSelect = {
                            selectedDraftIds = HomeScreenUtils.toggleDraftSelection(selectedDraftIds, draft.id)
                        },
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
                    val isSelected = draft.id in selectedDraftIds
                    DraftListRow(
                        draft = draft,
                        colors = colors,
                        isSelectionMode = isSelectionMode,
                        isSelected = isSelected,
                        onToggleSelect = {
                            selectedDraftIds = HomeScreenUtils.toggleDraftSelection(selectedDraftIds, draft.id)
                        },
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

        // Bottom Selection Action Bar: Select All & Delete (clean, borderless, normal background)
        if (isSelectionMode) {
            val allDraftIds = effectiveDrafts.map { it.id }
            val allSelected = allDraftIds.isNotEmpty() && allDraftIds.all { it in selectedDraftIds }
            val hasSelection = selectedDraftIds.isNotEmpty()

            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(colors.surface0)
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Select All / Deselect All Action (no box, no outline, no border)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable(enabled = allDraftIds.isNotEmpty()) {
                            selectedDraftIds = HomeScreenUtils.toggleSelectAllDrafts(
                                selectedDraftIds,
                                allDraftIds
                            )
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.DoneAll,
                        contentDescription = null,
                        tint = if (allSelected) colors.accent else colors.textPrimary,
                        modifier = Modifier.size(19.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (allSelected) "Deselect All" else "Select All",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (allSelected) colors.accent else colors.textPrimary,
                        maxLines = 1
                    )
                }

                // Delete Selected Drafts Action (no box, no outline, no border)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable(enabled = hasSelection) {
                            showBatchDeleteDialog = true
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = null,
                        tint = if (hasSelection) colors.danger else colors.textMuted,
                        modifier = Modifier.size(19.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (hasSelection) "Delete (${selectedDraftIds.size})" else "Delete",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (hasSelection) colors.danger else colors.textMuted,
                        maxLines = 1
                    )
                }
            }
        }
    }

    // Drafts Info Dialog
    if (showDraftsInfoDialog) {
        FlowCutDialog(
            onDismissRequest = { showDraftsInfoDialog = false },
            title = "About Drafts",
            message = "Projects are auto-saved locally in FlowCut as you edit. Keep original media files in your device gallery so drafts remain playable.",
            confirmAction = FlowCutDialogAction(
                label = "Got it",
                role = FlowCutDialogActionRole.PRIMARY,
                onClick = { showDraftsInfoDialog = false }
            )
        )
    }

    // Rename Draft Dialog
    renamingDraft?.let { target ->
        FlowCutCustomDialog(
            onDismissRequest = { renamingDraft = null },
            title = "Rename Project",
            confirmAction = FlowCutDialogAction(
                label = "Save",
                role = FlowCutDialogActionRole.PRIMARY,
                enabled = renameText.trim().isNotEmpty(),
                onClick = {
                    val trimmed = renameText.trim()
                    if (trimmed.isNotEmpty()) {
                        onRenameDraft?.invoke(target.id, trimmed)
                    }
                    renamingDraft = null
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Cancel",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { renamingDraft = null }
            )
        ) {
            FlowCutDialogTextField(
                value = renameText,
                onValueChange = { if (it.length <= 40) renameText = it },
                placeholder = "Project name"
            )
        }
    }

    // Batch Delete Selected Drafts Confirmation Dialog
    if (showBatchDeleteDialog && selectedDraftIds.isNotEmpty()) {
        val count = selectedDraftIds.size
        val singleTarget = if (count == 1) {
            effectiveDrafts.firstOrNull { it.id in selectedDraftIds }
        } else {
            null
        }
        FlowCutDialog(
            onDismissRequest = { showBatchDeleteDialog = false },
            title = if (singleTarget != null) {
                "Delete \"${singleTarget.title}\"?"
            } else {
                "Delete $count drafts?"
            },
            message = "This removes the selected saved drafts from FlowCut. Original videos in your gallery stay safe.",
            confirmAction = FlowCutDialogAction(
                label = "Delete",
                role = FlowCutDialogActionRole.DESTRUCTIVE,
                onClick = {
                    val idsToDelete = selectedDraftIds
                    showBatchDeleteDialog = false
                    isSelectionMode = false
                    selectedDraftIds = emptySet()
                    if (onDeleteDrafts != null) {
                        onDeleteDrafts(idsToDelete)
                    } else if (onDeleteDraft != null) {
                        idsToDelete.forEach { id ->
                            if (id == "__current__") {
                                onResetAndNewProjectClick()
                            } else {
                                onDeleteDraft(id)
                            }
                        }
                    } else if ("__current__" in idsToDelete) {
                        onResetAndNewProjectClick()
                    }
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Cancel",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { showBatchDeleteDialog = false }
            )
        )
    }

    // Delete Draft Confirmation Dialog
    deletingDraft?.let { target ->
        FlowCutDialog(
            onDismissRequest = { deletingDraft = null },
            title = "Delete \"${target.title}\"?",
            message = "This removes the saved draft from FlowCut. Original videos in your gallery stay safe.",
            confirmAction = FlowCutDialogAction(
                label = "Delete",
                role = FlowCutDialogActionRole.DESTRUCTIVE,
                onClick = {
                    deletingDraft = null
                    if (target.id == "__current__" || onDeleteDraft == null) {
                        onResetAndNewProjectClick()
                    } else {
                        onDeleteDraft(target.id)
                    }
                }
            ),
            dismissAction = FlowCutDialogAction(
                label = "Cancel",
                role = FlowCutDialogActionRole.NEUTRAL,
                onClick = { deletingDraft = null }
            )
        )
    }
}

/**
 * Full-bleed 3-column draft thumbnail tile matching the reference layout:
 * subtle rounded corners, clean bottom scrim, duration bottom-left, `•••` menu (or circular selection button) bottom-right.
 */
@Composable
private fun DraftGridTile(
    draft: ProjectDraftSummary,
    colors: FlowCutColors,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onToggleSelect: () -> Unit,
    onOpen: () -> Unit,
    onRenameClick: (() -> Unit)?,
    onDuplicateClick: (() -> Unit)?,
    onDeleteClick: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var thumbBitmap by remember(draft.id, draft.coverPath, draft.coverTimeUs) {
        mutableStateOf(
            draft.coverPath?.let { DraftThumbnailCache.get(it, draft.coverTimeUs) }
        )
    }

    LaunchedEffect(isSelectionMode) {
        if (isSelectionMode) menuExpanded = false
    }

    LaunchedEffect(draft.id, draft.coverPath, draft.coverTimeUs) {
        val path = draft.coverPath ?: return@LaunchedEffect
        if (thumbBitmap != null) return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            decodeDraftThumbnail(path, draft.coverTimeUs)
        }
        if (decoded != null) {
            thumbBitmap = decoded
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
            .then(
                if (isSelectionMode && isSelected) {
                    Modifier.border(2.dp, colors.accent, RoundedCornerShape(6.dp))
                } else {
                    Modifier
                }
            )
            .clickable {
                if (isSelectionMode) {
                    onToggleSelect()
                } else {
                    onOpen()
                }
            }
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

        if (draft.hasMissingMedia) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color(0xD92B2112))
                    .border(1.dp, Color(0xFFF59E0B), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "Missing media",
                    tint = Color(0xFFF59E0B),
                    modifier = Modifier.size(13.dp)
                )
            }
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

        // Bottom overlay row: duration on left, horizontal three-dot overflow or circular selection button on right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(start = 7.dp, end = 4.dp, bottom = 3.dp),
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

            if (isSelectionMode) {
                DraftSelectionCircleButton(
                    selected = isSelected,
                    colors = colors,
                    onClick = onToggleSelect
                )
            } else {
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
}

/**
 * Compact list row shown when the user toggles from 3-column Grid to List view.
 */
@Composable
private fun DraftListRow(
    draft: ProjectDraftSummary,
    colors: FlowCutColors,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onToggleSelect: () -> Unit,
    onOpen: () -> Unit,
    onRenameClick: (() -> Unit)?,
    onDuplicateClick: (() -> Unit)?,
    onDeleteClick: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var thumbBitmap by remember(draft.id, draft.coverPath, draft.coverTimeUs) {
        mutableStateOf(
            draft.coverPath?.let { DraftThumbnailCache.get(it, draft.coverTimeUs) }
        )
    }

    LaunchedEffect(isSelectionMode) {
        if (isSelectionMode) menuExpanded = false
    }

    LaunchedEffect(draft.id, draft.coverPath, draft.coverTimeUs) {
        val path = draft.coverPath ?: return@LaunchedEffect
        if (thumbBitmap != null) return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            decodeDraftThumbnail(path, draft.coverTimeUs)
        }
        if (decoded != null) {
            thumbBitmap = decoded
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
            .clip(FlowCutShapes.Control)
            .background(colors.surface1)
            .border(
                if (isSelectionMode && isSelected) 1.5.dp else 0.5.dp,
                if (isSelectionMode && isSelected) colors.accent else colors.border,
                FlowCutShapes.Control
            )
            .clickable {
                if (isSelectionMode) {
                    onToggleSelect()
                } else {
                    onOpen()
                }
            }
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = timeAgo,
                    fontSize = 11.sp,
                    color = colors.textMuted,
                    maxLines = 1
                )
                if (draft.hasMissingMedia) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = "Missing media",
                        tint = Color(0xFFF59E0B),
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = "Missing media",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFF59E0B),
                        maxLines = 1
                    )
                }
            }
        }

        if (isSelectionMode) {
            DraftSelectionCircleButton(
                selected = isSelected,
                colors = colors,
                onClick = onToggleSelect
            )
        } else {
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
}

@Composable
private fun DraftSelectionCircleButton(
    selected: Boolean,
    colors: FlowCutColors,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(
                    if (selected) colors.accent else Color.Black.copy(alpha = 0.45f)
                )
                .border(
                    width = 1.5.dp,
                    color = if (selected) Color.White else Color.White.copy(alpha = 0.9f),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
                    tint = Color.White,
                    modifier = Modifier.size(13.dp)
                )
            }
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

internal object DraftThumbnailCache {
    private const val MAX_BYTES = 8 * 1024 * 1024 // 8 MB cap across HomeScreen draft covers
    private val cache = object : android.util.LruCache<String, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.allocationByteCount.coerceAtLeast(1)
        }
    }

    fun keyFor(path: String, coverTimeUs: Long): String {
        val mtime = if (path.startsWith("content://", ignoreCase = true)) {
            0L
        } else {
            val file = File(path)
            if (file.exists()) file.lastModified() else 0L
        }
        return "$path|$coverTimeUs|$mtime"
    }

    fun get(path: String, coverTimeUs: Long): Bitmap? {
        val bmp = cache.get(keyFor(path, coverTimeUs))
        return if (bmp != null && !bmp.isRecycled) bmp else null
    }

    fun put(path: String, coverTimeUs: Long, bitmap: Bitmap) {
        if (!bitmap.isRecycled) {
            cache.put(keyFor(path, coverTimeUs), bitmap)
        }
    }

    fun clear() {
        cache.evictAll()
    }
}

private fun decodeDraftThumbnail(path: String, coverTimeUs: Long): Bitmap? {
    DraftThumbnailCache.get(path, coverTimeUs)?.let { return it }
    val isContentUri = path.startsWith("content://", ignoreCase = true)
    if (!isContentUri) {
        val file = File(path)
        if (!file.exists() || !file.canRead()) return null
    }
    try {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
    } catch (_: Throwable) {}

    val thumbProfile = com.flowcut.app.ui.media.ThumbnailService.activeProfile
    val targetW = (thumbProfile.galleryThumbSizePx * 4 / 3).coerceIn(220, 380)
    val targetH = (targetW * 4 / 3).coerceIn(280, 480)

    if (isContentUri) {
        val ctx = com.flowcut.app.FlowCutApplication.appContext ?: return null
        val uri = Uri.parse(path)
        val mime = try { ctx.contentResolver.getType(uri).orEmpty() } catch (_: Throwable) { "" }
        val decoded = if (mime.startsWith("image/")) {
            com.flowcut.app.storage.StillClipMediaDecoder.decodePreviewBitmapFromUri(
                context = ctx,
                uri = uri,
                maxW = targetW,
                maxH = targetH,
                preferredConfig = Bitmap.Config.RGB_565
            )
        } else {
            com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmapFromUri(
                context = ctx,
                uri = uri,
                timeUs = coverTimeUs.coerceAtLeast(0L),
                maxEdgePx = targetH,
                fastKeyframe = true,
                preferredConfig = Bitmap.Config.RGB_565
            )
        }
        if (decoded != null) DraftThumbnailCache.put(path, coverTimeUs, decoded)
        return decoded
    }

    // Handle custom image cover files and .fcolor stills directly without invoking FFmpeg video probing
    if (com.flowcut.app.storage.StillClipMediaDecoder.isDirectStillClipPath(path)) {
        val decoded = if (com.flowcut.app.storage.StillClipMediaDecoder.isColorPresetPath(path)) {
            com.flowcut.app.storage.StillClipMediaDecoder.decodePreviewBitmap(
                path = path,
                maxW = targetW,
                maxH = targetH,
                preferredConfig = Bitmap.Config.RGB_565
            )
        } else {
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, opts)
                if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
                var sample = 1
                val maxDim = maxOf(opts.outWidth, opts.outHeight)
                while (maxDim / (sample * 2) >= targetW) sample *= 2
                BitmapFactory.decodeFile(
                    path,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                )
            } catch (_: Exception) {
                null
            }
        }
        if (decoded != null) DraftThumbnailCache.put(path, coverTimeUs, decoded)
        return decoded
    }

    val result = com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractScaledThumbnailBitmap(
        filePath = path,
        timeUs = coverTimeUs.coerceAtLeast(0L),
        maxEdgePx = targetH,
        fastKeyframe = true,
        preferredConfig = Bitmap.Config.RGB_565
    )
    if (result != null) DraftThumbnailCache.put(path, coverTimeUs, result)
    return result
}
