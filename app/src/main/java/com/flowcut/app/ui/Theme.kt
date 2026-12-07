package com.flowcut.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Unified FlowCut Corner Radius Design Tokens.
 * Modeled after the crisp 6.dp corner style of the Export Screen's "Cancel Export" reference dialog.
 *
 * Protected exceptions (intentionally retain their own distinct shapes):
 * - Home Screen "New Project" hero button
 * - Timeline "Add Clip (+)" button
 */
object FlowCutCorners {
    val Dialog = 6.dp
    val SheetTop = 6.dp
    val Control = 6.dp
    val TimelineLayer = 0.5.dp
    val Micro = 3.dp
}

/**
 * Reusable Compose [RoundedCornerShape] tokens backed by [FlowCutCorners].
 */
object FlowCutShapes {
    val Dialog = RoundedCornerShape(FlowCutCorners.Dialog)
    val BottomSheet = RoundedCornerShape(
        topStart = FlowCutCorners.SheetTop,
        topEnd = FlowCutCorners.SheetTop
    )
    val Control = RoundedCornerShape(FlowCutCorners.Control)
    val TimelineLayer = RoundedCornerShape(FlowCutCorners.TimelineLayer)
    val Micro = RoundedCornerShape(FlowCutCorners.Micro)
}

/**
 * Canonical visual tokens derived directly from the Export Screen's "Cancel Export" reference dialog.
 * Every confirmation, warning, info, input, and progress dialog across the app consumes these tokens.
 */
object FlowCutDialogTokens {
    val CornerRadius = FlowCutCorners.Dialog
    val Shape = FlowCutShapes.Dialog
    val ContainerColor = Color(0xFF141720)
    val InputContainerColor = Color(0xFF1C202B)
    val InputBorderColor = Color(0xFF2B3140)
    val DividerColor = Color(0xFF242936)
    val TitleColor = Color(0xFFF3F6FA)
    val BodyColor = Color(0xFFB4BDCB)
    val MutedColor = Color(0xFF8C96A8)
    val DismissTextColor = Color(0xFF9EA8B8)
    val DestructiveTextColor = Color(0xFFEF5350)
    val TitleFontSize = 17.sp
    val BodyFontSize = 13.5.sp
    val BodyLineHeight = 19.sp
}

/**
 * Primary FlowCut Blue Accent Gradient (Left to Right / 90°).
 */
val FlowCutAccentStart = Color(0xFF0251C0)
val FlowCutAccentEnd = Color(0xFF297CE8)

val FlowCutAccentGradient: Brush = Brush.horizontalGradient(
    colors = listOf(FlowCutAccentStart, FlowCutAccentEnd)
)

val FlowCutAccentGradientDisabled: Brush = Brush.horizontalGradient(
    colors = listOf(FlowCutAccentStart.copy(alpha = 0.38f), FlowCutAccentEnd.copy(alpha = 0.38f))
)

@Immutable
data class FlowCutColors(
    val surface0: Color,
    val surface1: Color,
    val surface2: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val border: Color,
    val borderStrong: Color,
    val accent: Color,
    val accentStart: Color = FlowCutAccentStart,
    val accentEnd: Color = FlowCutAccentEnd,
    val accentGradient: Brush = FlowCutAccentGradient,
    val onAccent: Color,
    val bgAccent: Color,
    val danger: Color
)

@Immutable
data class ClipColorScheme(
    val bg: Color,
    val text: Color
)

val LightColors = FlowCutColors(
    surface0 = Color(0xFFFFFFFF),
    surface1 = Color(0xFFF5F4F7),
    surface2 = Color(0xFFEBEAEF),
    textPrimary = Color(0xFF141416),
    textSecondary = Color(0xFF5F5E66),
    textMuted = Color(0xFF8C8B94),
    border = Color(0x26141416),
    borderStrong = Color(0x40141416),
    accent = FlowCutAccentStart,
    accentStart = FlowCutAccentStart,
    accentEnd = FlowCutAccentEnd,
    accentGradient = FlowCutAccentGradient,
    onAccent = Color(0xFFFFFFFF),
    bgAccent = Color(0xFFE5F0FF),
    danger = Color(0xFFDC2626)
)

val DarkColors = FlowCutColors(
    surface0 = Color(0xFF0E0E10),
    surface1 = Color(0xFF18181C),
    surface2 = Color(0xFF24242A),
    textPrimary = Color(0xFFF7F7FA),
    textSecondary = Color(0xFFA1A1AA),
    textMuted = Color(0xFF71717A),
    border = Color(0x24FFFFFF),
    borderStrong = Color(0x3DFFFFFF),
    accent = FlowCutAccentEnd,
    accentStart = FlowCutAccentStart,
    accentEnd = FlowCutAccentEnd,
    accentGradient = FlowCutAccentGradient,
    onAccent = Color(0xFFFFFFFF),
    bgAccent = Color(0x2E297CE8),
    danger = Color(0xFFEF4444)
)

fun getClipColors(colorIndex: Int, isDark: Boolean): ClipColorScheme {
    return when (colorIndex % 3) {
        0 -> if (isDark) {
            ClipColorScheme(bg = Color(0xFF3C3489), text = Color(0xFFCECBF6))
        } else {
            ClipColorScheme(bg = Color(0xFFCECBF6), text = Color(0xFF3C3489))
        }
        1 -> if (isDark) {
            ClipColorScheme(bg = Color(0xFF085041), text = Color(0xFF9FE1CB))
        } else {
            ClipColorScheme(bg = Color(0xFF9FE1CB), text = Color(0xFF085041))
        }
        else -> if (isDark) {
            ClipColorScheme(bg = Color(0xFF712B13), text = Color(0xFFF5C4B3))
        } else {
            ClipColorScheme(bg = Color(0xFFF5C4B3), text = Color(0xFF712B13))
        }
    }
}

val LocalFlowCutColors = staticCompositionLocalOf { DarkColors }

object FlowCutTheme {
    val colors: FlowCutColors
        @Composable
        get() = LocalFlowCutColors.current
}

/**
 * Primary filled button styled with the FlowCut Blue Accent Gradient (#0251C0 -> #297CE8, Left to Right).
 */
@Composable
fun FlowCutGradientButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = FlowCutShapes.Control,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit
) {
    val brush = if (enabled) FlowCutAccentGradient else FlowCutAccentGradientDisabled
    val contentColor = if (enabled) Color.White else Color.White.copy(alpha = 0.38f)

    Box(
        modifier = modifier
            .clip(shape)
            .background(brush = brush, shape = shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(contentPadding),
        contentAlignment = Alignment.Center
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                content = content
            )
        }
    }
}

/**
 * Horizontal progress bar filled with the FlowCut Blue Accent Gradient (#0251C0 -> #297CE8, Left to Right).
 */
@Composable
fun FlowCutGradientProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    trackColor: Color = Color(0xFF262833),
    shape: Shape = RoundedCornerShape(50)
) {
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .clip(shape)
            .background(trackColor, shape)
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .fillMaxHeight()
                    .background(FlowCutAccentGradient, shape)
            )
        }
    }
}

@Composable
fun FlowCutTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val flowCutColors = if (darkTheme) DarkColors else LightColors
    val materialColorScheme = if (darkTheme) {
        darkColorScheme(
            background = flowCutColors.surface0,
            surface = flowCutColors.surface1,
            primary = flowCutColors.accent,
            onPrimary = flowCutColors.onAccent
        )
    } else {
        lightColorScheme(
            background = flowCutColors.surface0,
            surface = flowCutColors.surface1,
            primary = flowCutColors.accent,
            onPrimary = flowCutColors.onAccent
        )
    }

    CompositionLocalProvider(LocalFlowCutColors provides flowCutColors) {
        MaterialTheme(
            colorScheme = materialColorScheme,
            content = content
        )
    }
}
