package com.flowcut.app.ui

import android.graphics.drawable.ColorDrawable
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Strict two-tier Editor Screen bottom sheet classification:
 * - [COMPACT]: Compact Adaptive Bottom Sheet. Always wraps its content tightly and caps strictly at
 *   `(Main Toolbar + Timeline Area) / 2` (always strictly shorter than [LARGE]).
 * - [LARGE]: Main Bottom Sheet. Upper limit sits flush directly below the Control Bar
 *   (`Main Toolbar + Timeline Area`) and opens up to that ceiling as needed, never overlapping
 *   the Control Bar and shrinking cleanly when content is smaller so zero empty space appears.
 */
enum class EditorSheetSize {
    COMPACT,
    LARGE
}

/**
 * Single source of truth for the Editor Screen bottom sheet design system.
 * Enforces identical compact dimensions, typography, icon sizing, padding, spacing, and
 * edge-to-edge zero-side-border geometry across ALL Large and Compact bottom sheets.
 */
object EditorBottomSheetTokens {
    val CornerRadius = FlowCutCorners.SheetTop
    val Shape = FlowCutShapes.BottomSheet
    val BorderWidth = 0.75.dp
    val SideBorderWidth = 0.dp
    val HorizontalMargin = 0.dp
    const val DrawSideBorders = false
    val ShadowElevation = 12.dp

    // Strict uniform compact UI chrome & spacing tokens (identical across Large and Compact sheets)
    val HorizontalPadding = 16.dp
    val CompactHorizontalPadding = 14.dp
    val TopPadding = 10.dp
    val BottomPadding = 6.dp
    val ControlSpacing = 8.dp
    val SectionSpacing = 8.dp
    val SideBySideSliderGap = 14.dp
    val ActionBarHeight = 38.dp
    val ActionIconButtonSize = 36.dp
    val ActionIconSize = 20.dp
    val ConfirmIconSize = 22.dp
    val LabelWidth = 72.dp
    val ValueReadoutWidth = 40.dp
    val ChipHeight = 30.dp
    val TabHeight = 32.dp
    val TitleFontSize = 14.sp
    val LabelFontSize = 13.sp
    val CompactLabelFontSize = 12.sp
    val ValueFontSize = 13.sp

    // Strict uniform 4-column square grid & selection highlight tokens across all scrolling tools
    const val GridColumns = 4
    val GridSpacing = 8.dp
    val SelectionBorderWidth = 1.5.dp
    val UnselectedBorderWidth = 0.75.dp
    val SelectionBadgeSize = 15.dp

    // Selective-highlighting policy: show background boxes only for selected/active controls
    const val DrawUnselectedControlBox = false
    const val DrawUnselectedTileBox = false

    const val DefaultLargeHeightDp = 304f
    const val MinLargeHeightDp = 120f
    const val MaxLargeHeightDp = 620f
    const val CompactMaxRatioOfLarge = 0.5f
}

/**
 * Draws ONLY the top rounded hairline border of an edge-to-edge bottom sheet, with strictly
 * zero left, right, or bottom side borders so the sheet sits flush against screen edges.
 */
internal fun Modifier.editorBottomSheetTopBorder(
    color: Color,
    strokeWidth: Dp = EditorBottomSheetTokens.BorderWidth,
    cornerRadius: Dp = EditorBottomSheetTokens.CornerRadius
): Modifier = drawWithContent {
    drawContent()
    val sw = strokeWidth.toPx()
    if (sw <= 0f || size.width <= 0f || size.height <= 0f) return@drawWithContent
    val halfStroke = sw * 0.5f
    val r = cornerRadius.toPx().coerceIn(0f, minOf(size.width * 0.5f, size.height))
    val path = Path().apply {
        if (r > halfStroke) {
            arcTo(
                rect = Rect(
                    left = halfStroke,
                    top = halfStroke,
                    right = (r * 2f) - halfStroke,
                    bottom = (r * 2f) - halfStroke
                ),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 90f,
                forceMoveTo = true
            )
            lineTo(size.width - r, halfStroke)
            arcTo(
                rect = Rect(
                    left = size.width - (r * 2f) + halfStroke,
                    top = halfStroke,
                    right = size.width - halfStroke,
                    bottom = (r * 2f) - halfStroke
                ),
                startAngleDegrees = 270f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false
            )
        } else {
            moveTo(0f, halfStroke)
            lineTo(size.width, halfStroke)
        }
    }
    drawPath(
        path = path,
        color = color,
        style = Stroke(width = sw)
    )
}

/**
 * Ensures any Dialog window hosting an edge-to-edge bottom sheet spans 100% of the screen width
 * with zero platform dialog margins or decor inset padding on all Android versions.
 */
@Composable
internal fun ConfigureEdgeToEdgeSheetDialogWindow() {
    val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
    SideEffect {
        dialogWindow?.let { window ->
            window.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
            window.decorView.setPadding(0, 0, 0, 0)
        }
    }
}

/**
 * Pure, deterministic layout math for the two-tier Editor Screen bottom sheet system.
 */
object EditorBottomSheetMath {

    /**
     * Computes the exact height (in dp, excluding system navigation bar inset) of the
     * `(Main Toolbar + Timeline Area)` below the Control Bar, so a [EditorSheetSize.LARGE]
     * sheet sits flush directly beneath the Control Bar without ever covering it.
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
     * Computes the strict maximum height (in dp) for a [EditorSheetSize.COMPACT] sheet:
     * exact `(Main Toolbar + Timeline Area) / 2` with zero artificial inflation (e.g., 270dp -> 135dp).
     * Always strictly less than [EditorSheetSize.LARGE].
     */
    fun computeCompactMaxHeightDp(measuredLargeHeightDp: Float): Float {
        val safeLarge = measuredLargeHeightDp.coerceIn(
            EditorBottomSheetTokens.MinLargeHeightDp,
            EditorBottomSheetTokens.MaxLargeHeightDp
        )
        return safeLarge * EditorBottomSheetTokens.CompactMaxRatioOfLarge
    }

    /**
     * Returns true when [size] is the Main Bottom Sheet tier ([EditorSheetSize.LARGE]) whose upper
     * ceiling sits flush directly below the Control Bar.
     */
    fun isMainSheet(size: EditorSheetSize): Boolean = size == EditorSheetSize.LARGE

    /**
     * Returns true when [size] uses a fixed height matching its tier ceiling rather than adapting
     * smaller when content is shorter. Only [EditorSheetSize.LARGE] sheets that explicitly opt out
     * of [wrapContentHeight] (e.g. multi-tab full-height keyboards/text editors) use fixed height.
     */
    fun isFixedHeight(
        size: EditorSheetSize,
        wrapContentHeight: Boolean = false
    ): Boolean = size == EditorSheetSize.LARGE && !wrapContentHeight

    /**
     * Returns true when [size] uses a strict adaptive maximum height ceiling:
     * - [EditorSheetSize.COMPACT]: ALWAYS adaptive, strictly capped at `(Main Toolbar + Timeline) / 2`.
     * - [EditorSheetSize.LARGE]: adaptive up to the Control Bar ceiling whenever [wrapContentHeight] is true,
     *   eliminating wasted empty space when content is shorter than the ceiling.
     */
    fun usesAdaptiveHeight(
        size: EditorSheetSize,
        wrapContentHeight: Boolean = true
    ): Boolean = when (size) {
        EditorSheetSize.COMPACT -> true
        EditorSheetSize.LARGE -> wrapContentHeight
    }

    /**
     * Returns true when [size] ALWAYS enforces a strict maximum height cap regardless of
     * caller flags ([EditorSheetSize.COMPACT], capped at `(Main Toolbar + Timeline) / 2`).
     */
    fun isStrictMaxHeight(size: EditorSheetSize): Boolean = size == EditorSheetSize.COMPACT

    /**
     * Resolves the canonical ceiling height (in dp, above navigation bar insets) for the requested tier:
     * - [EditorSheetSize.LARGE] = exact `(Main Toolbar + Timeline Area)` right below Control Bar.
     * - [EditorSheetSize.COMPACT] = STRICT MAXIMUM `(Main Toolbar + Timeline Area) / 2`.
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
            EditorSheetSize.COMPACT -> computeCompactMaxHeightDp(safeLarge)
        }
    }

    /**
     * Adjusts a sheet's content height while the soft keyboard (IME) is open so the sheet
     * stays cleanly below the Control Bar without covering the Video Preview, while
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
        val maxAllowedDp = availableAboveImeDp.coerceAtLeast(120f)
        return desiredHeightDp.coerceAtMost(maxAllowedDp)
    }

    /**
     * Computes the strict adaptive maximum height ceiling (in dp, excluding bottom system bar inset):
     * - [EditorSheetSize.COMPACT] is ALWAYS capped at `(Main Toolbar + Timeline Area) / 2` (and never
     *   grows to Large height).
     * - [EditorSheetSize.LARGE] is ALWAYS capped at `(Main Toolbar + Timeline Area)` so its top edge
     *   never rises above the Control Bar.
     * - On split-screen or open-IME viewports, clamps safely below the status bar.
     */
    fun computeAdaptiveMaxHeightDp(
        size: EditorSheetSize,
        resolvedTierHeightDp: Float,
        containerHeightPx: Float,
        statusBarTopPx: Float,
        navBarBottomPx: Float,
        imeBottomPx: Float,
        density: Float
    ): Float {
        val tierCapDp = when (size) {
            EditorSheetSize.COMPACT -> resolvedTierHeightDp.coerceIn(
                EditorBottomSheetTokens.MinLargeHeightDp * EditorBottomSheetTokens.CompactMaxRatioOfLarge,
                EditorBottomSheetTokens.MaxLargeHeightDp * EditorBottomSheetTokens.CompactMaxRatioOfLarge
            )
            EditorSheetSize.LARGE -> resolvedTierHeightDp.coerceIn(
                EditorBottomSheetTokens.MinLargeHeightDp,
                EditorBottomSheetTokens.MaxLargeHeightDp
            )
        }

        if (containerHeightPx <= 0f || density <= 0f) {
            return tierCapDp
        }

        val bottomInsetPx = maxOf(navBarBottomPx.coerceAtLeast(0f), imeBottomPx.coerceAtLeast(0f))
        val availableViewportDp =
            ((containerHeightPx - statusBarTopPx.coerceAtLeast(0f) - bottomInsetPx) / density) - 8f
        if (availableViewportDp <= 0f) {
            return tierCapDp
        }

        val minSafe = EditorBottomSheetTokens.MinLargeHeightDp * EditorBottomSheetTokens.CompactMaxRatioOfLarge
        return minOf(tierCapDp, availableViewportDp.coerceAtLeast(minSafe))
    }

    /**
     * Pure width calculation for each slider column inside a side-by-side horizontal slider pair
     * (e.g., Border Thickness & Opacity), guaranteeing neither slider is cramped or clipped across
     * narrow (320-360dp), standard (390-412dp), and tablet displays.
     */
    fun computeSideBySideSliderWidthDp(
        sheetWidthDp: Float,
        horizontalPaddingDp: Float = EditorBottomSheetTokens.HorizontalPadding.value,
        gapDp: Float = EditorBottomSheetTokens.SideBySideSliderGap.value
    ): Float {
        if (sheetWidthDp <= 0f) return 0f
        val usable = sheetWidthDp - (horizontalPaddingDp.coerceAtLeast(0f) * 2f) - gapDp.coerceAtLeast(0f)
        return (usable * 0.5f).coerceAtLeast(0f)
    }

    /**
     * Selective-highlighting rule shared across all bottom-sheet controls and grid tiles:
     * draw a container box ONLY when a control is selected/active or requires an explicit swatch surface.
     */
    fun shouldShowControlBackground(
        isSelected: Boolean,
        hasExplicitSurface: Boolean = false
    ): Boolean = isSelected || hasExplicitSurface
}

@Immutable
data class EditorSheetMetrics(
    val largeSheetHeightDp: Float = EditorBottomSheetTokens.DefaultLargeHeightDp,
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
        val next = EditorSheetMetrics(
            largeSheetHeightDp = computedLarge,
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
 * Uniform Edge-to-Edge Editor Screen Bottom Sheet container supporting strictly TWO tiers:
 * - [EditorSheetSize.LARGE]: Maximum height = full `(Main Toolbar + Timeline Area)` with top edge
 *   flush directly below the Control Bar.
 * - [EditorSheetSize.COMPACT]: Compact adaptive height hugging its content, strictly capped at
 *   `(Main Toolbar + Timeline Area) / 2` (always strictly shorter than [EditorSheetSize.LARGE]).
 *
 * Always spans 100% edge-to-edge horizontally with zero left/right margins or side borders.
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
    ConfigureEdgeToEdgeSheetDialogWindow()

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

    val baseResolvedHeightDp = EditorBottomSheetMath.resolveSheetHeightDp(
        size = size,
        measuredLargeHeightDp = effectiveLargeHeightDp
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

    val adaptiveMaxHeightDp = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
        size = size,
        resolvedTierHeightDp = resolvedHeightDp.value,
        containerHeightPx = effectiveContainerPx,
        statusBarTopPx = localStatusBarTopPx,
        navBarBottomPx = localNavBarBottomPx,
        imeBottomPx = if (applyImePadding) localImeBottomPx else 0f,
        density = densityValue
    ).dp

    val bottomSystemBarInsets = if (applyImePadding) {
        // When keyboard opens, exclude IME from navigationBars so the sheet rests flush on top of the keyboard
        WindowInsets.navigationBars.exclude(WindowInsets.ime)
    } else {
        WindowInsets.navigationBars
    }

    // Strict 2-tier enforcement:
    // - COMPACT: ALWAYS adapts tightly to content, strictly capped at (Main Toolbar + Timeline) / 2.
    // - LARGE (Main Sheet): ceiling sits flush directly below the Control Bar; opens up to that
    //   ceiling as needed (shrinking cleanly when wrapContentHeight = true so zero empty space appears).
    val isCompact = size == EditorSheetSize.COMPACT
    val useAdaptiveCeiling = EditorBottomSheetMath.usesAdaptiveHeight(
        size = size,
        wrapContentHeight = wrapContentHeight
    )
    val enableScroll = isCompact || (scrollContent && !fitContent)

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

        // Uniform edge-to-edge bottom sheet panel (top hairline only, zero left/right side borders)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .editorBottomSheetTopBorder(colors.borderStrong)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() }
                ) { /* Consume touches inside sheet */ },
            shape = EditorBottomSheetTokens.Shape,
            color = colors.surface1,
            tonalElevation = 0.dp,
            shadowElevation = EditorBottomSheetTokens.ShadowElevation,
            border = null
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(bottomSystemBarInsets)
                    .then(
                        if (useAdaptiveCeiling) {
                            Modifier.heightIn(max = adaptiveMaxHeightDp)
                        } else {
                            Modifier.height(adaptiveMaxHeightDp)
                        }
                    )
                    .then(if (enableScroll) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                content = content
            )
        }
    }
}

/**
 * Chroma-reference horizontal slider row shared across all FlowCut bottom sheets:
 * `[Label]` — `[Themed FlowCutSlider]` — `[Right-aligned Value Readout]`
 */
@Composable
fun EditorSheetSliderRow(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueText: String,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
    labelWidth: Dp = EditorBottomSheetTokens.LabelWidth,
    valueWidth: Dp = EditorBottomSheetTokens.ValueReadoutWidth,
    showValueBubble: Boolean = true,
    accentValueText: Boolean = false
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.42f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = colors.textPrimary.copy(alpha = 0.9f),
            fontSize = EditorBottomSheetTokens.LabelFontSize,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(labelWidth)
        )
        FlowCutSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            enabled = enabled,
            onValueChangeFinished = onValueChangeFinished,
            valueLabel = valueText,
            showValueBubble = showValueBubble,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp)
        )
        Text(
            text = valueText,
            color = if (accentValueText) colors.accent else colors.textPrimary.copy(alpha = 0.9f),
            fontSize = EditorBottomSheetTokens.ValueFontSize,
            fontWeight = if (accentValueText) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(valueWidth)
        )
    }
}

/**
 * Compact half-width slider block designed for Side-by-Side Horizontal slider pairs
 * (such as Border Thickness & Opacity). Keeps the label and value readout cleanly aligned
 * above a full-width themed [FlowCutSlider] so neither slider is ever cramped or clipped.
 */
@Composable
fun EditorSheetCompactSliderColumn(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueText: String,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
    showValueBubble: Boolean = true
) {
    val colors = FlowCutTheme.colors
    Column(
        modifier = modifier.alpha(if (enabled) 1f else 0.42f),
        verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                color = colors.textPrimary.copy(alpha = 0.88f),
                fontSize = EditorBottomSheetTokens.CompactLabelFontSize,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = valueText,
                color = colors.accent,
                fontSize = EditorBottomSheetTokens.CompactLabelFontSize,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }
        FlowCutSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            enabled = enabled,
            onValueChangeFinished = onValueChangeFinished,
            valueLabel = valueText,
            showValueBubble = showValueBubble,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * Chroma-reference bottom action bar shared consistently across tool bottom sheets:
 * `[Left Dismiss/Reset Icon]` — `[Center Tool Title + Optional Badge / ? Help]` — `[Optional Extra + Right Checkmark]`
 */
@Composable
fun EditorSheetBottomBar(
    title: String,
    onLeadingClick: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector = Icons.Default.Close,
    leadingContentDescription: String = "Cancel",
    confirmContentDescription: String = "Apply",
    badgeText: String? = null,
    onHelpClick: (() -> Unit)? = null,
    leadingExtra: (@Composable RowScope.() -> Unit)? = null,
    trailingExtra: (@Composable RowScope.() -> Unit)? = null
) {
    val colors = FlowCutTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(EditorBottomSheetTokens.ActionBarHeight)
    ) {
        Row(
            modifier = Modifier.align(Alignment.CenterStart),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            IconButton(
                onClick = onLeadingClick,
                modifier = Modifier.size(EditorBottomSheetTokens.ActionIconButtonSize)
            ) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = leadingContentDescription,
                    tint = colors.textPrimary,
                    modifier = Modifier.size(EditorBottomSheetTokens.ActionIconSize)
                )
            }
            if (leadingExtra != null) {
                leadingExtra()
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 42.dp)
                .then(
                    if (onHelpClick != null) {
                        Modifier
                            .clip(CircleShape)
                            .clickable(onClick = onHelpClick)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    } else {
                        Modifier.padding(horizontal = 8.dp)
                    }
                )
        ) {
            Text(
                text = title,
                color = colors.textPrimary.copy(alpha = 0.88f),
                fontSize = EditorBottomSheetTokens.TitleFontSize,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (!badgeText.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = badgeText,
                    color = colors.accent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .background(colors.bgAccent)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            if (onHelpClick != null) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(colors.textMuted),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "?",
                        color = colors.surface1,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 11.sp
                    )
                }
            }
        }

        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (trailingExtra != null) {
                trailingExtra()
            }
            IconButton(
                onClick = onConfirm,
                modifier = Modifier.size(EditorBottomSheetTokens.ActionIconButtonSize)
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = confirmContentDescription,
                    tint = colors.accent,
                    modifier = Modifier.size(EditorBottomSheetTokens.ConfirmIconSize)
                )
            }
        }
    }
}

/**
 * Consistent themed toggle / action chip for compact bottom-sheet tool actions
 * (e.g., Reset, Apply to All, Mute, quick presets).
 */
@Composable
fun EditorSheetToggleChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    isDanger: Boolean = false
) {
    val colors = FlowCutTheme.colors
    val activeAccent = if (isDanger) colors.danger else colors.accent
    val bgColor = when {
        selected && isDanger -> colors.danger.copy(alpha = 0.16f)
        selected -> colors.bgAccent
        else -> Color.Transparent
    }
    val contentColor = when {
        !enabled -> colors.textMuted
        selected -> activeAccent
        isDanger -> colors.danger
        else -> colors.textPrimary.copy(alpha = 0.88f)
    }

    Row(
        modifier = modifier
            .height(EditorBottomSheetTokens.ChipHeight)
            .clip(FlowCutShapes.Control)
            .then(
                if (EditorBottomSheetMath.shouldShowControlBackground(isSelected = selected)) {
                    Modifier
                        .background(bgColor)
                        .border(
                            BorderStroke(1.2.dp, activeAccent),
                            FlowCutShapes.Control
                        )
                } else {
                    Modifier
                }
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
        }
        Text(
            text = label,
            color = contentColor,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Uniform category / mode menu tab shared across ALL bottom sheets (Text Adjust, Text Color,
 * Animation, Stickers, Background, Audio Effects, etc.). Renders cleanly without an outer box
 * when unselected, and highlights ONLY the selected tab with the uniform accent box.
 */
@Composable
fun EditorSheetCategoryTab(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    icon: ImageVector? = null,
    contentDescription: String? = label,
    showActiveDot: Boolean = false,
    activeDotColor: Color = Color.Unspecified
) {
    val colors = FlowCutTheme.colors
    val dotTint = if (activeDotColor != Color.Unspecified) activeDotColor else colors.accent
    val showBox = EditorBottomSheetMath.shouldShowControlBackground(isSelected = selected)
    Box(
        modifier = modifier
            .height(EditorBottomSheetTokens.TabHeight)
            .clip(FlowCutShapes.Control)
            .then(
                if (showBox) {
                    Modifier
                        .background(colors.bgAccent)
                        .border(
                            BorderStroke(EditorBottomSheetTokens.SelectionBorderWidth, colors.accent),
                            shape = FlowCutShapes.Control
                        )
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = if (label != null) 8.dp else 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (showActiveDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(FlowCutShapes.Control)
                        .background(dotTint)
                )
                if (icon != null || label != null) {
                    Spacer(modifier = Modifier.width(5.dp))
                }
            }
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = if (selected) colors.accent else colors.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
                if (label != null) {
                    Spacer(modifier = Modifier.width(5.dp))
                }
            }
            if (label != null) {
                Text(
                    text = label,
                    color = if (selected) colors.accent else colors.textSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * Uniform 1:1 Square Grid Box shared across scrolling tools (Fonts, Stickers, Transitions,
 * Aspect Ratios, Mask, Audio Effects). Keeps unselected tiles clean without unnecessary background
 * boxes or borders unless an explicit [containerColor] preview surface is supplied; highlights
 * selected items cleanly with the uniform accent box and compact top-right check indicator.
 */
@Composable
fun EditorSheetSquareTile(
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Unspecified,
    showCheckBadge: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val colors = FlowCutTheme.colors
    val hasExplicitSurface = containerColor != Color.Unspecified
    val showSurface = EditorBottomSheetMath.shouldShowControlBackground(
        isSelected = isSelected,
        hasExplicitSurface = hasExplicitSurface
    )
    val resolvedBg = when {
        hasExplicitSurface -> containerColor
        isSelected -> colors.bgAccent
        else -> Color.Transparent
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(FlowCutShapes.Control)
            .then(
                if (showSurface) {
                    Modifier.background(resolvedBg)
                } else {
                    Modifier
                }
            )
            .then(
                if (isSelected) {
                    Modifier.border(
                        BorderStroke(
                            width = EditorBottomSheetTokens.SelectionBorderWidth,
                            color = colors.accent
                        ),
                        shape = FlowCutShapes.Control
                    )
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
    ) {
        content()
        if (isSelected && showCheckBadge) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(EditorBottomSheetTokens.SelectionBadgeSize)
                    .clip(FlowCutShapes.Control)
                    .background(colors.accent),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
                    tint = colors.onAccent,
                    modifier = Modifier.size(10.dp)
                )
            }
        }
    }
}
