package com.flowcut.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Two-tier Editor Screen bottom sheet classification:
 * - [SMALL]: Uniform, compact fixed height for single-slider / single-row tools.
 * - [LARGE]: Full timeline coverage whose top edge attaches directly to the Control Bar.
 */
enum class EditorSheetSize {
    SMALL,
    LARGE
}

/**
 * Single source of truth for the Editor Screen bottom sheet design system.
 * Enforces subtle, structured corners (not overly rounded), consistent surface/border,
 * and deterministic Small/Large heights.
 */
object EditorBottomSheetTokens {
    val CornerRadius = 10.dp
    val Shape = RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)
    val BorderWidth = 0.75.dp
    val ShadowElevation = 12.dp

    const val SmallHeightDp = 232f
    const val DefaultLargeHeightDp = 304f
    const val MinLargeHeightDp = 264f
    const val MaxLargeHeightDp = 620f
    const val MinSmallLargeGapDp = 40f
    const val MinSmallHeightDp = 180f
}

/**
 * Pure, deterministic layout math for Editor Screen bottom sheets.
 */
object EditorBottomSheetMath {

    /**
     * Computes the exact content height (in dp, excluding system navigation bar inset)
     * required for a Large Bottom Sheet so its top edge sits flush against the bottom edge
     * of the Editor Control Bar while covering the entire Timeline and Bottom Toolbar.
     */
    fun computeLargeSheetHeightDp(
        editorRootBottomPx: Float,
        controlBarBottomPx: Float,
        navBarBottomPx: Float,
        density: Float
    ): Float {
        if (editorRootBottomPx <= 0f || controlBarBottomPx <= 0f || density <= 0f) {
            return EditorBottomSheetTokens.DefaultLargeHeightDp
        }
        val availablePx = (editorRootBottomPx - controlBarBottomPx - navBarBottomPx.coerceAtLeast(0f))
            .coerceAtLeast(0f)
        if (availablePx <= 0f) {
            return EditorBottomSheetTokens.DefaultLargeHeightDp
        }
        val dp = availablePx / density
        return dp.coerceIn(
            EditorBottomSheetTokens.MinLargeHeightDp,
            EditorBottomSheetTokens.MaxLargeHeightDp
        )
    }

    /**
     * Resolves the fixed sheet height (in dp, above navigation bar insets) for the requested tier.
     * - [EditorSheetSize.LARGE] fills the exact space below the Control Bar.
     * - [EditorSheetSize.SMALL] remains a uniform, stable compact height across all Small tools.
     */
    fun resolveSheetHeightDp(
        size: EditorSheetSize,
        measuredLargeHeightDp: Float
    ): Float {
        val safeLarge = measuredLargeHeightDp.coerceIn(
            EditorBottomSheetTokens.MinLargeHeightDp,
            EditorBottomSheetTokens.MaxLargeHeightDp
        )
        return when (size) {
            EditorSheetSize.LARGE -> safeLarge
            EditorSheetSize.SMALL -> {
                val maxAllowedSmall = (safeLarge - EditorBottomSheetTokens.MinSmallLargeGapDp)
                    .coerceAtLeast(EditorBottomSheetTokens.MinSmallHeightDp)
                EditorBottomSheetTokens.SmallHeightDp.coerceAtMost(maxAllowedSmall)
            }
        }
    }
}

@Immutable
data class EditorSheetMetrics(
    val largeSheetHeightDp: Float = EditorBottomSheetTokens.DefaultLargeHeightDp
)

val LocalEditorSheetMetrics = staticCompositionLocalOf<EditorSheetMetrics?> { null }

/**
 * Scoped layout metrics state updated by EditorScreen's root and Control Bar bounds.
 * Avoids wrapping EditorScreen's full body in a high-capture CompositionLocalProvider lambda
 * (which causes excessive DEX register pressure in debug builds) while keeping sheet sizing
 * reactive and strictly scoped to the active EditorScreen session.
 */
internal object EditorSheetMetricsHost {
    private var rootBottomPx: Float = 0f
    private var controlBarBottomPx: Float = 0f
    private var navBarBottomPx: Float = 0f
    private var screenDensity: Float = 0f

    var current: EditorSheetMetrics by mutableStateOf(EditorSheetMetrics())
        private set

    fun updateRoot(bottomPx: Float, navBottomPx: Float, density: Float) {
        rootBottomPx = bottomPx
        navBarBottomPx = navBottomPx
        screenDensity = density
        recompute()
    }

    fun updateControlBar(bottomPx: Float) {
        controlBarBottomPx = bottomPx
        recompute()
    }

    fun reset() {
        rootBottomPx = 0f
        controlBarBottomPx = 0f
        navBarBottomPx = 0f
        screenDensity = 0f
        current = EditorSheetMetrics()
    }

    private fun recompute() {
        val computed = EditorBottomSheetMath.computeLargeSheetHeightDp(
            editorRootBottomPx = rootBottomPx,
            controlBarBottomPx = controlBarBottomPx,
            navBarBottomPx = navBarBottomPx,
            density = screenDensity
        )
        if (current.largeSheetHeightDp != computed) {
            current = EditorSheetMetrics(largeSheetHeightDp = computed)
        }
    }
}

/**
 * Uniform Editor Screen Bottom Sheet container.
 *
 * Strictly scoped to the Editor Screen layout:
 * - Subtle 10.dp top corners with consistent surface and crisp hairline border.
 * - Fixed, uniform height for [EditorSheetSize.SMALL] sheets.
 * - Control-Bar-anchored height for [EditorSheetSize.LARGE] sheets covering the full Timeline.
 */
@Composable
fun EditorBottomSheet(
    size: EditorSheetSize,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    scrimColor: Color = Color.Transparent,
    applyImePadding: Boolean = false,
    scrollContent: Boolean = false,
    fitContent: Boolean = false,
    wrapContentHeight: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = FlowCutTheme.colors
    val metrics = LocalEditorSheetMetrics.current ?: EditorSheetMetricsHost.current
    val resolvedHeightDp = EditorBottomSheetMath.resolveSheetHeightDp(
        size = size,
        measuredLargeHeightDp = metrics.largeSheetHeightDp
    ).dp

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (applyImePadding) Modifier.imePadding() else Modifier),
        contentAlignment = Alignment.BottomCenter
    ) {
        // Dismiss scrim above the sheet
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (scrimColor != Color.Transparent) Modifier.background(scrimColor) else Modifier)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() }
                ) { onDismiss() }
        )

        // Uniform bottom sheet panel
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() }
                ) { /* Consume touches inside sheet */ },
            shape = EditorBottomSheetTokens.Shape,
            color = colors.surface1,
            tonalElevation = 0.dp,
            shadowElevation = EditorBottomSheetTokens.ShadowElevation,
            border = BorderStroke(EditorBottomSheetTokens.BorderWidth, colors.borderStrong)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .then(
                        when {
                            wrapContentHeight -> Modifier
                            fitContent -> Modifier.heightIn(min = resolvedHeightDp)
                            else -> Modifier.height(resolvedHeightDp)
                        }
                    )
                    .then(if (scrollContent && !fitContent && !wrapContentHeight) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                content = content
            )
        }
    }
}
