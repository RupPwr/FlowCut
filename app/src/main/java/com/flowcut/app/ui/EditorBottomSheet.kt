package com.flowcut.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Three-tier Editor Screen bottom sheet classification:
 * - [SMALL]: Uniform, compact fixed height for single-slider / single-row tools.
 * - [LARGE]: Full timeline coverage whose top edge attaches directly below the Control Bar.
 * - [CONTROL_BAR]: Extended coverage whose top edge aligns flush with the top of the Control Bar,
 *   keeping the Video Preview completely visible while maximizing workspace for tool controls.
 */
enum class EditorSheetSize {
    SMALL,
    LARGE,
    CONTROL_BAR
}

/**
 * Single source of truth for the Editor Screen bottom sheet design system.
 * Enforces subtle, structured corners (not overly rounded), consistent surface/border,
 * and deterministic Small/Large/Control-Bar heights.
 */
object EditorBottomSheetTokens {
    val CornerRadius = FlowCutCorners.SheetTop
    val Shape = FlowCutShapes.BottomSheet
    val BorderWidth = 0.75.dp
    val ShadowElevation = 12.dp

    const val SmallHeightDp = 232f
    const val DefaultLargeHeightDp = 304f
    const val DefaultControlBarHeightDp = 338f
    const val MinLargeHeightDp = 264f
    const val MinControlBarHeightDp = 298f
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
     * Computes the exact content height (in dp, excluding system navigation bar inset)
     * required for a Control-Bar-extended Bottom Sheet so its top edge aligns flush with
     * the top edge of the Editor Control Bar, right beneath the Video Preview.
     */
    fun computeControlBarSheetHeightDp(
        editorRootBottomPx: Float,
        controlBarTopPx: Float,
        navBarBottomPx: Float,
        density: Float
    ): Float {
        if (editorRootBottomPx <= 0f || controlBarTopPx <= 0f || density <= 0f) {
            return EditorBottomSheetTokens.DefaultControlBarHeightDp
        }
        val availablePx = (editorRootBottomPx - controlBarTopPx - navBarBottomPx.coerceAtLeast(0f))
            .coerceAtLeast(0f)
        if (availablePx <= 0f) {
            return EditorBottomSheetTokens.DefaultControlBarHeightDp
        }
        val dp = availablePx / density
        return dp.coerceIn(
            EditorBottomSheetTokens.MinControlBarHeightDp,
            EditorBottomSheetTokens.MaxLargeHeightDp
        )
    }

    /**
     * Resolves the fixed sheet height (in dp, above navigation bar insets) for the requested tier.
     * - [EditorSheetSize.CONTROL_BAR] extends cleanly up to the top edge of the Control Bar.
     * - [EditorSheetSize.LARGE] fills the exact space below the Control Bar.
     * - [EditorSheetSize.SMALL] remains a uniform, stable compact height across all Small tools.
     */
    fun resolveSheetHeightDp(
        size: EditorSheetSize,
        measuredLargeHeightDp: Float,
        measuredControlBarHeightDp: Float = (measuredLargeHeightDp + 34f)
    ): Float {
        val safeLarge = measuredLargeHeightDp.coerceIn(
            EditorBottomSheetTokens.MinLargeHeightDp,
            EditorBottomSheetTokens.MaxLargeHeightDp
        )
        return when (size) {
            EditorSheetSize.CONTROL_BAR -> measuredControlBarHeightDp.coerceIn(
                EditorBottomSheetTokens.MinControlBarHeightDp,
                EditorBottomSheetTokens.MaxLargeHeightDp
            )
            EditorSheetSize.LARGE -> safeLarge
            EditorSheetSize.SMALL -> {
                val maxAllowedSmall = (safeLarge - EditorBottomSheetTokens.MinSmallLargeGapDp)
                    .coerceAtLeast(EditorBottomSheetTokens.MinSmallHeightDp)
                EditorBottomSheetTokens.SmallHeightDp.coerceAtMost(maxAllowedSmall)
            }
        }
    }

    /**
     * Adjusts a sheet's content height while the soft keyboard (IME) is open so the sheet
     * keeps its top edge near the Control Bar without covering the Video Preview, while
     * guaranteeing at least [minImeContentHeightDp] for comfortable typing.
     */
    fun computeImeAdjustedHeightDp(
        baseContentHeightDp: Float,
        navBarBottomDp: Float,
        imeBottomDp: Float,
        minImeContentHeightDp: Float
    ): Float {
        if (imeBottomDp <= 0f) return baseContentHeightDp
        val totalSpanFromBottomDp = baseContentHeightDp + navBarBottomDp.coerceAtLeast(0f)
        val remainingAboveImeDp = totalSpanFromBottomDp - imeBottomDp
        val safeMin = minImeContentHeightDp.coerceIn(120f, baseContentHeightDp)
        return remainingAboveImeDp.coerceIn(safeMin, baseContentHeightDp)
    }

    /**
     * Ensures a bottom sheet positioned directly above the soft keyboard never overflows
     * into the top status bar on compact displays while preserving full sheet height on
     * standard displays.
     */
    fun clampHeightAboveImeDp(
        desiredHeightDp: Float,
        containerHeightPx: Float,
        imeBottomPx: Float,
        statusBarTopPx: Float,
        density: Float
    ): Float {
        if (imeBottomPx <= 0f || containerHeightPx <= 0f || density <= 0f) {
            return desiredHeightDp
        }
        val availableAboveImeDp = ((containerHeightPx - imeBottomPx - statusBarTopPx.coerceAtLeast(0f)) / density) - 8f
        if (availableAboveImeDp <= 0f) return desiredHeightDp
        val maxAllowedDp = availableAboveImeDp.coerceAtLeast(140f)
        return desiredHeightDp.coerceAtMost(maxAllowedDp)
    }
}

@Immutable
data class EditorSheetMetrics(
    val largeSheetHeightDp: Float = EditorBottomSheetTokens.DefaultLargeHeightDp,
    val controlBarSheetHeightDp: Float = EditorBottomSheetTokens.DefaultControlBarHeightDp,
    val editorRootBottomPx: Float = 0f,
    val controlBarTopPx: Float = 0f,
    val controlBarBottomPx: Float = 0f,
    val editorNavBarBottomPx: Float = 0f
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
    private var controlBarTopPx: Float = 0f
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

    fun updateInsets(navBottomPx: Float, density: Float) {
        if (navBarBottomPx == navBottomPx && screenDensity == density) return
        navBarBottomPx = navBottomPx
        screenDensity = density
        recompute()
    }

    fun updateControlBar(bottomPx: Float, topPx: Float = controlBarTopPx) {
        controlBarBottomPx = bottomPx
        if (topPx > 0f) {
            controlBarTopPx = topPx
        }
        recompute()
    }

    fun reset() {
        rootBottomPx = 0f
        controlBarTopPx = 0f
        controlBarBottomPx = 0f
        navBarBottomPx = 0f
        screenDensity = 0f
        current = EditorSheetMetrics()
    }

    private fun recompute() {
        val computedLarge = EditorBottomSheetMath.computeLargeSheetHeightDp(
            editorRootBottomPx = rootBottomPx,
            controlBarBottomPx = controlBarBottomPx,
            navBarBottomPx = navBarBottomPx,
            density = screenDensity
        )
        val computedControlBar = EditorBottomSheetMath.computeControlBarSheetHeightDp(
            editorRootBottomPx = rootBottomPx,
            controlBarTopPx = controlBarTopPx,
            navBarBottomPx = navBarBottomPx,
            density = screenDensity
        )
        val next = EditorSheetMetrics(
            largeSheetHeightDp = computedLarge,
            controlBarSheetHeightDp = computedControlBar,
            editorRootBottomPx = rootBottomPx,
            controlBarTopPx = controlBarTopPx,
            controlBarBottomPx = controlBarBottomPx,
            editorNavBarBottomPx = navBarBottomPx
        )
        if (current != next) {
            current = next
        }
    }
}

/**
 * Uniform Editor Screen Bottom Sheet container.
 *
 * Strictly scoped to the Editor Screen layout:
 * - Subtle 10.dp top corners with consistent surface and crisp hairline border.
 * - Fixed, uniform height for [EditorSheetSize.SMALL] sheets.
 * - Control-Bar-bottom-anchored height for [EditorSheetSize.LARGE] sheets covering the full Timeline.
 * - Control-Bar-top-anchored height for [EditorSheetSize.CONTROL_BAR] sheets extending right up to the Preview.
 */
@Composable
fun EditorBottomSheet(
    size: EditorSheetSize,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    scrimColor: Color = Color.Transparent,
    applyImePadding: Boolean = false,
    imeCompactMinHeight: Dp? = null,
    scrollContent: Boolean = false,
    fitContent: Boolean = false,
    wrapContentHeight: Boolean = false,
    allowBackgroundInteraction: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = FlowCutTheme.colors
    val localDensity = LocalDensity.current
    val densityValue = localDensity.density
    val metrics = LocalEditorSheetMetrics.current ?: EditorSheetMetricsHost.current

    var localContainerHeightPx by remember { mutableFloatStateOf(0f) }
    val localNavBarBottomPx = WindowInsets.navigationBars.getBottom(localDensity).toFloat()
    val localImeBottomPx = WindowInsets.ime.getBottom(localDensity).toFloat()
    val localStatusBarTopPx = WindowInsets.statusBars.getTop(localDensity).toFloat()

    // Account for Dialog windows whose local navigationBars inset may differ from EditorScreen's root.
    val effectiveLargeHeightDp = if (
        localContainerHeightPx > 0f &&
        metrics.controlBarBottomPx > 0f &&
        densityValue > 0f
    ) {
        EditorBottomSheetMath.computeLargeSheetHeightDp(
            editorRootBottomPx = localContainerHeightPx,
            controlBarBottomPx = metrics.controlBarBottomPx,
            navBarBottomPx = localNavBarBottomPx,
            density = densityValue
        )
    } else {
        metrics.largeSheetHeightDp
    }

    val effectiveControlBarHeightDp = if (
        localContainerHeightPx > 0f &&
        metrics.controlBarTopPx > 0f &&
        densityValue > 0f
    ) {
        EditorBottomSheetMath.computeControlBarSheetHeightDp(
            editorRootBottomPx = localContainerHeightPx,
            controlBarTopPx = metrics.controlBarTopPx,
            navBarBottomPx = localNavBarBottomPx,
            density = densityValue
        )
    } else {
        metrics.controlBarSheetHeightDp
    }

    val baseResolvedHeightDp = EditorBottomSheetMath.resolveSheetHeightDp(
        size = size,
        measuredLargeHeightDp = effectiveLargeHeightDp,
        measuredControlBarHeightDp = effectiveControlBarHeightDp
    )

    val imeAdjustedHeightFloat = if (
        applyImePadding &&
        imeCompactMinHeight != null &&
        localImeBottomPx > 0f &&
        densityValue > 0f
    ) {
        EditorBottomSheetMath.computeImeAdjustedHeightDp(
            baseContentHeightDp = baseResolvedHeightDp,
            navBarBottomDp = localNavBarBottomPx / densityValue,
            imeBottomDp = localImeBottomPx / densityValue,
            minImeContentHeightDp = imeCompactMinHeight.value
        )
    } else {
        baseResolvedHeightDp
    }

    val effectiveContainerPx = if (localContainerHeightPx > 0f) localContainerHeightPx else metrics.editorRootBottomPx
    val resolvedHeightDp = if (applyImePadding && localImeBottomPx > 0f) {
        EditorBottomSheetMath.clampHeightAboveImeDp(
            desiredHeightDp = imeAdjustedHeightFloat,
            containerHeightPx = effectiveContainerPx,
            imeBottomPx = localImeBottomPx,
            statusBarTopPx = localStatusBarTopPx,
            density = densityValue
        ).dp
    } else {
        imeAdjustedHeightFloat.dp
    }

    val bottomSystemBarInsets = if (applyImePadding) {
        // When keyboard opens, exclude IME from navigationBars so the sheet rests flush on top of the keyboard
        WindowInsets.navigationBars.exclude(WindowInsets.ime)
    } else {
        WindowInsets.navigationBars
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                if (localImeBottomPx <= 0f) {
                    val h = coords.size.height.toFloat()
                    if (h > 0f && localContainerHeightPx != h) {
                        localContainerHeightPx = h
                    }
                }
            }
            .then(if (applyImePadding) Modifier.imePadding() else Modifier),
        contentAlignment = Alignment.BottomCenter
    ) {
        // Dismiss scrim above the sheet (omitted when preview above sheet must remain interactive)
        if (!allowBackgroundInteraction) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (scrimColor != Color.Transparent) Modifier.background(scrimColor) else Modifier)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) { onDismiss() }
            )
        }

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
                    .windowInsetsPadding(bottomSystemBarInsets)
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
