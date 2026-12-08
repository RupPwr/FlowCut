package com.flowcut.app.ui

import android.view.View
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import com.flowcut.app.engine.PreviewAspectFitMath
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

@Composable
fun PreviewBox(
    hasClips: Boolean,
    selectedTransitionName: String?,
    onAddVideoClick: () -> Unit,
    modifier: Modifier = Modifier,
    glSurfaceView: View? = null,
    targetCanvasAspect: Float = 9f / 16f,
    aspectRatioLabel: String = "9:16",
    onRatioClick: (() -> Unit)? = null
) {
    val colors = FlowCutTheme.colors

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RectangleShape)
            .background(colors.surface1)
    ) {
        if (!hasClips) {
            // Empty state: "Add video" button
            OutlinedButton(
                onClick = onAddVideoClick,
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = colors.accent
                ),
                border = BorderStroke(1.dp, colors.accent),
                shape = FlowCutShapes.Control,
                modifier = Modifier.align(Alignment.Center)
            ) {
                Icon(
                    imageVector = Icons.Default.VideoLibrary,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp)
                )
                Text(
                    text = "Add video",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        } else {
            // Centered aspect-locked canvas matching targetCanvasAspect
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                val canvasBox = PreviewAspectFitMath.computeCanvasBoxSize(
                    containerWidth = maxWidth.value,
                    containerHeight = maxHeight.value,
                    targetAspect = targetCanvasAspect
                )
                val canvasMod = Modifier.size(canvasBox.width.dp, canvasBox.height.dp)
                Box(
                    modifier = canvasMod
                        .clip(RectangleShape)
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    if (glSurfaceView != null) {
                        androidx.compose.runtime.key(glSurfaceView) {
                            AndroidView(
                                factory = {
                                    com.flowcut.app.engine.perf.PreviewEventLog.log(com.flowcut.app.engine.perf.PreviewEventType.ANDROID_VIEW_LIFECYCLE, reason = "factory")
                                    glSurfaceView
                                },
                                update = { view ->
                                    com.flowcut.app.engine.perf.PreviewEventLog.log(com.flowcut.app.engine.perf.PreviewEventType.ANDROID_VIEW_LIFECYCLE, reason = "update")
                                    if (view.width == 0 || view.height == 0) {
                                        view.requestLayout()
                                    }
                                },
                                onRelease = {
                                    com.flowcut.app.engine.perf.PreviewEventLog.log(com.flowcut.app.engine.perf.PreviewEventType.ANDROID_VIEW_LIFECYCLE, reason = "release")
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }

        // Top-left label: transition name if junction selected & transition not NONE
        if (!selectedTransitionName.isNullOrBlank() && selectedTransitionName != "None") {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(colors.surface2, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = selectedTransitionName,
                    color = colors.textPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
