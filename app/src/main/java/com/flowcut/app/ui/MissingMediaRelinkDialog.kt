package com.flowcut.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.flowcut.app.storage.MediaAssetDraft
import com.flowcut.app.storage.MissingMediaAssetInfo

private val MissingMediaAmber = Color(0xFFF59E0B)
private val MissingMediaAmberBg = Color(0xFF2B2112)
private val MissingMediaAmberBorder = Color(0x66F59E0B)

/**
 * Compact non-intrusive warning banner shown at the top of the Editor when one or more
 * source media references in the active draft could not be found on disk / MediaStore.
 */
@Composable
fun MissingMediaBanner(
    missingCount: Int,
    onRelinkClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (missingCount <= 0) return
    val label = if (missingCount == 1) {
        "1 media file is missing"
    } else {
        "$missingCount media files are missing"
    }
    Row(
        modifier = modifier
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 54.dp)
            .fillMaxWidth()
            .clip(FlowCutShapes.Control)
            .background(MissingMediaAmberBg)
            .border(1.dp, MissingMediaAmberBorder, FlowCutShapes.Control)
            .clickable(onClick = onRelinkClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = "Missing media",
            tint = MissingMediaAmber,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            color = FlowCutDialogTokens.TitleColor,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(FlowCutShapes.Micro)
                .background(FlowCutAccentGradient)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Relink",
                color = Color.White,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/**
 * Actionable Missing Media Re-Link dialog allowing users to locate moved or deleted source
 * files via Android's Document Picker and atomically update all referencing clips and overlays.
 */
@Composable
fun MissingMediaRelinkDialog(
    missingAssets: List<MissingMediaAssetInfo>,
    onRelinkAsset: (MissingMediaAssetInfo) -> Unit,
    onDismiss: () -> Unit
) {
    if (missingAssets.isEmpty()) return

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            shape = FlowCutDialogTokens.Shape,
            color = FlowCutDialogTokens.ContainerColor,
            tonalElevation = 0.dp,
            shadowElevation = 12.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, FlowCutDialogTokens.DividerColor, FlowCutDialogTokens.Shape)
                    .padding(18.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(FlowCutShapes.Control)
                            .background(MissingMediaAmberBg)
                            .border(1.dp, MissingMediaAmberBorder, FlowCutShapes.Control),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MissingMediaAmber,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Missing Source Media",
                            color = FlowCutDialogTokens.TitleColor,
                            fontSize = FlowCutDialogTokens.TitleFontSize,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val subtitle = if (missingAssets.size == 1) {
                            "1 file was moved, renamed, or deleted."
                        } else {
                            "${missingAssets.size} files were moved, renamed, or deleted."
                        }
                        Text(
                            text = subtitle,
                            color = FlowCutDialogTokens.MutedColor,
                            fontSize = 12.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = "Relink each missing file to restore all timeline clips and overlays that reference it without losing edits.",
                    color = FlowCutDialogTokens.BodyColor,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp
                )

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = FlowCutDialogTokens.DividerColor, thickness = 0.5.dp)
                Spacer(modifier = Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(missingAssets, key = { it.assetId }) { asset ->
                        MissingAssetRow(
                            asset = asset,
                            onRelinkClick = { onRelinkAsset(asset) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = FlowCutDialogTokens.DividerColor, thickness = 0.5.dp)
                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(
                            text = "Continue Anyway",
                            color = FlowCutDialogTokens.DismissTextColor,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MissingAssetRow(
    asset: MissingMediaAssetInfo,
    onRelinkClick: () -> Unit
) {
    val icon = when (asset.type) {
        MediaAssetDraft.TYPE_AUDIO -> Icons.Default.AudioFile
        MediaAssetDraft.TYPE_IMAGE -> Icons.Default.Image
        else -> Icons.Default.Videocam
    }
    val clipCount = asset.affectedClipIds.size
    val overlayCount = asset.affectedOverlayIds.size
    val usageSummary = buildString {
        if (clipCount > 0) {
            append(if (clipCount == 1) "1 clip" else "$clipCount clips")
        }
        if (overlayCount > 0) {
            if (isNotEmpty()) append(" · ")
            append(if (overlayCount == 1) "1 overlay" else "$overlayCount overlays")
        }
        if (isEmpty()) append("Referenced in draft")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FlowCutShapes.Control)
            .background(FlowCutDialogTokens.InputContainerColor)
            .border(1.dp, FlowCutDialogTokens.InputBorderColor, FlowCutShapes.Control)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(FlowCutShapes.Micro)
                .background(FlowCutDialogTokens.ContainerColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = asset.type,
                tint = MissingMediaAmber,
                modifier = Modifier.size(18.dp)
            )
        }

        Spacer(modifier = Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = asset.displayName,
                color = FlowCutDialogTokens.TitleColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "${asset.type} · $usageSummary",
                color = FlowCutDialogTokens.MutedColor,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        Row(
            modifier = Modifier
                .clip(FlowCutShapes.Control)
                .background(FlowCutAccentGradient)
                .clickable(onClick = onRelinkClick)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Link,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "Relink",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
