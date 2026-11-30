package com.flowcut.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class EditorExitDecision {
    SHOW_CONFIRMATION,
    IGNORED_TOO_SOON,
    EXIT_EDITOR
}

/**
 * Pure, deterministic double-back-press exit policy for EditorScreen.
 * Requires two consecutive Back presses separated by at least [MIN_CONFIRM_INTERVAL_MS]
 * (prevents accidental double-tap bounce) and within [MAX_CONFIRM_WINDOW_MS]
 * (prevents stale back presses from exiting unexpectedly).
 */
object EditorExitBackPolicy {
    const val MIN_CONFIRM_INTERVAL_MS: Long = 250L
    const val MAX_CONFIRM_WINDOW_MS: Long = 2500L

    fun evaluateBackPress(
        firstPressAtMs: Long?,
        nowMs: Long,
        minIntervalMs: Long = MIN_CONFIRM_INTERVAL_MS,
        maxWindowMs: Long = MAX_CONFIRM_WINDOW_MS
    ): EditorExitDecision {
        if (firstPressAtMs == null) return EditorExitDecision.SHOW_CONFIRMATION
        val elapsedMs = nowMs - firstPressAtMs
        return when {
            elapsedMs < 0L -> EditorExitDecision.SHOW_CONFIRMATION
            elapsedMs < minIntervalMs -> EditorExitDecision.IGNORED_TOO_SOON
            elapsedMs <= maxWindowMs -> EditorExitDecision.EXIT_EDITOR
            else -> EditorExitDecision.SHOW_CONFIRMATION
        }
    }

    fun remainingWindowMs(
        firstPressAtMs: Long?,
        nowMs: Long,
        maxWindowMs: Long = MAX_CONFIRM_WINDOW_MS
    ): Long {
        if (firstPressAtMs == null) return 0L
        val elapsedMs = nowMs - firstPressAtMs
        if (elapsedMs < 0L) return maxWindowMs
        return (maxWindowMs - elapsedMs).coerceAtLeast(0L)
    }
}

/**
 * Observable state holder coordinating the mandatory double-back-press exit confirmation
 * across both hardware/gesture Back and Top Bar Back clicks on EditorScreen.
 */
class EditorExitGuardState(
    private val minIntervalMs: Long = EditorExitBackPolicy.MIN_CONFIRM_INTERVAL_MS,
    private val maxWindowMs: Long = EditorExitBackPolicy.MAX_CONFIRM_WINDOW_MS
) {
    var isDialogVisible by mutableStateOf(false)
        private set

    var confirmationToken by mutableIntStateOf(0)
        private set

    var firstPressAtMs: Long? = null
        private set

    val confirmWindowMs: Long
        get() = maxWindowMs

    fun onBackPressed(nowMs: Long): EditorExitDecision {
        val decision = EditorExitBackPolicy.evaluateBackPress(
            firstPressAtMs = firstPressAtMs,
            nowMs = nowMs,
            minIntervalMs = minIntervalMs,
            maxWindowMs = maxWindowMs
        )
        when (decision) {
            EditorExitDecision.SHOW_CONFIRMATION -> {
                firstPressAtMs = nowMs
                isDialogVisible = true
                confirmationToken += 1
            }
            EditorExitDecision.IGNORED_TOO_SOON -> {
                // Keep confirmation dialog open and original timestamp intact to prevent accidental exit.
                isDialogVisible = true
            }
            EditorExitDecision.EXIT_EDITOR -> {
                reset()
            }
        }
        return decision
    }

    fun reset() {
        firstPressAtMs = null
        isDialogVisible = false
    }
}

/**
 * In-window Confirmation Dialog overlay for EditorScreen exit.
 * Kept inside the activity window (rather than a separate Android Dialog window) so the
 * mandatory 2nd System Back press routes directly to the Editor exit BackHandler, while
 * starting the scrim below the 44dp Top Bar keeps the Top Bar Back button directly tappable too.
 */
@Composable
fun EditorExitConfirmationOverlay(
    state: EditorExitGuardState,
    onStayClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress = remember { Animatable(1f) }

    LaunchedEffect(state.isDialogVisible, state.confirmationToken) {
        if (state.isDialogVisible) {
            progress.snapTo(1f)
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(
                    durationMillis = state.confirmWindowMs.toInt(),
                    easing = LinearEasing
                )
            )
            state.reset()
        } else {
            progress.snapTo(1f)
        }
    }

    AnimatedVisibility(
        visible = state.isDialogVisible,
        enter = fadeIn(animationSpec = tween(140)),
        exit = fadeOut(animationSpec = tween(140)),
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(top = 44.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onStayClick
                ),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = DARK_SHEET_BG,
                border = BorderStroke(1.dp, DARK_SURFACE_BORDER),
                shadowElevation = 16.dp,
                modifier = Modifier
                    .padding(horizontal = 28.dp)
                    .widthIn(max = 320.dp)
                    .fillMaxWidth()
                    .animateEnterExit(
                        enter = scaleIn(initialScale = 0.94f, animationSpec = tween(150)),
                        exit = scaleOut(targetScale = 0.94f, animationSpec = tween(120))
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { /* Consume taps inside card without dismissing */ }
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(PINK_RED_ACCENT.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                            contentDescription = "Exit Editor",
                            tint = PINK_RED_ACCENT,
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "Exit Editor?",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = "Press Back again to exit the editor. Your draft is saved automatically.",
                        color = Color(0xFFB8BBC6),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    // Smooth countdown indicator showing the active double-back confirmation window
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(DARK_CARD_BG)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(progress.value.coerceIn(0f, 1f))
                                .clip(RoundedCornerShape(2.dp))
                                .background(PINK_RED_ACCENT)
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Surface(
                            onClick = onStayClick,
                            shape = RoundedCornerShape(10.dp),
                            color = DARK_CARD_BG,
                            border = BorderStroke(0.75.dp, DARK_SURFACE_BORDER),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(38.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "Stay in Editor",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
