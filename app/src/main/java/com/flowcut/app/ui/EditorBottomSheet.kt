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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
 * Three-tier Editor Screen bottom sheet classification:
 * - [SMALL]: Compact adaptive height for single-slider / single-row / dual-control tools.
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
 * Anchored to the Chroma Key reference bottom sheet's clean spacing, edge-to-edge geometry,
 * typography, icon sizing, and adaptive height rules.
 */
object EditorBottomSheetTokens {
    val CornerRadius = FlowCutCorners.SheetTop
    val Shape = FlowCutShapes.BottomSheet
    val BorderWidth = 0.75.dp
    val SideBorderWidth = 0.dp
    val HorizontalMargin = 0.dp
    const val DrawSideBorders = false
    val ShadowElevation = 12.dp

    // Chroma-reference universal sheet chrome & spacing tokens
    val HorizontalPadding = 20.dp
    val CompactHorizontalPadding = 16.dp
    val TopPadding = 14.dp
    val BottomPadding = 10.dp
    val ControlSpacing = 14.dp
    val SectionSpacing = 12.dp
    val SideBySideSliderGap = 14.dp
    val ActionBarHeight = 42.dp
    val ActionIconButtonSize = 40.dp
    val ActionIconSize = 22.dp
    val ConfirmIconSize = 24.dp
    val LabelWidth = 74.dp
    val ValueReadoutWidth = 42.dp
    val ChipHeight = 32.dp
    val TabHeight = 34.dp
    val TitleFontSize = 15.sp
    val LabelFontSize = 13.5.sp
    val CompactLabelFontSize = 12.5.sp
    val ValueFontSize = 13.5.sp

    const val SmallHeightDp = 232f
    const val DefaultLargeHeightDp = 304f
    const val DefaultControlBarHeightDp = 338f
    const val MinLargeHeightDp = 264f
    const val MinControlBarHeightDp = 298f
    const val MaxLargeHeightDp = 620f
    const val MinSmallLargeGapDp = 40f
    const val MinSmallHeightDp = 180f

    const val AdaptiveMinSmallCapDp = 160f
    const val AdaptiveMinLargeCapDp = 220f
    const val AdaptiveMinControlBarCapDp = 240f
    const val AdaptiveSmallViewportRatio = 0.54f
    const val AdaptiveLargeViewportRatio = 0.68f
    const val AdaptiveControlBarViewportRatio = 0.74f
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

    /**
     * Computes the safe maximum height ceiling (in dp, excluding bottom system bar inset)
     * for adaptive (`wrapContentHeight = true`) bottom sheets so compact tools hug their content
     * tightly while larger tools never collide with the preview, status bar, or open IME on any
     * screen size (compact, standard, tall, or split-screen).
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
        val tierPreferredMax = when (size) {
            EditorSheetSize.SMALL -> maxOf(resolvedTierHeightDp, 280f)
            EditorSheetSize.LARGE -> maxOf(resolvedTierHeightDp, 380f)
            EditorSheetSize.CONTROL_BAR -> maxOf(resolvedTierHeightDp, 440f)
        }.coerceAtMost(EditorBottomSheetTokens.MaxLargeHeightDp)

        if (containerHeightPx <= 0f || density <= 0f) {
            return tierPreferredMax
        }

        val bottomInsetPx = maxOf(navBarBottomPx.coerceAtLeast(0f), imeBottomPx.coerceAtLeast(0f))
        val availableViewportDp =
            ((containerHeightPx - statusBarTopPx.coerceAtLeast(0f) - bottomInsetPx) / density) - 16f
        if (availableViewportDp <= 0f) {
            return tierPreferredMax
        }

        if (imeBottomPx > 0f) {
            return minOf(tierPreferredMax, availableViewportDp.coerceAtLeast(140f))
        }

        val (ratio, minCap) = when (size) {
            EditorSheetSize.SMALL -> EditorBottomSheetTokens.AdaptiveSmallViewportRatio to EditorBottomSheetTokens.AdaptiveMinSmallCapDp
            EditorSheetSize.LARGE -> EditorBottomSheetTokens.AdaptiveLargeViewportRatio to EditorBottomSheetTokens.AdaptiveMinLargeCapDp
            EditorSheetSize.CONTROL_BAR -> EditorBottomSheetTokens.AdaptiveControlBarViewportRatio to EditorBottomSheetTokens.AdaptiveMinControlBarCapDp
        }
        val viewportBoundedCap = (availableViewportDp * ratio).coerceAtLeast(minOf(minCap, availableViewportDp))
        return minOf(tierPreferredMax, viewportBoundedCap).coerceAtLeast(140f)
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
 * Uniform Edge-to-Edge Editor Screen Bottom Sheet container anchored to the Chroma Key reference
 * design language:
 * - Zero left/right side margins or borders, crisp top hairline border with 6.dp top corners.
 * - Supports adaptive wrapping (`wrapContentHeight = true`) bounded safely by viewport & IME height
 *   so compact tools hug their controls while complex tools stay scrollable and never clip.
 * - Preserves deterministic Control-Bar-anchored sizing for full-timeline picker sheets.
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
                        when {
                            wrapContentHeight -> Modifier.heightIn(max = adaptiveMaxHeightDp)
                            fitContent -> Modifier.heightIn(min = resolvedHeightDp)
                            else -> Modifier.height(resolvedHeightDp)
                        }
                    )
                    .then(if (scrollContent && !fitContent) Modifier.verticalScroll(rememberScrollState()) else Modifier),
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
        verticalArrangement = Arrangement.spacedBy(2.dp)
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
                overflow = TextOverflow.Ellipsis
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
        else -> colors.surface2
    }
    val borderColor = if (selected) activeAccent else colors.border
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
            .background(bgColor)
            .border(
                BorderStroke(if (selected) 1.2.dp else 0.75.dp, borderColor),
                FlowCutShapes.Control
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
