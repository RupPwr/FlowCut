package com.flowcut.app.ui

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure Kotlin color conversion and formatting helpers for [FlowCutRgbColorControl] and
 * [FlowCutColorPaletteBottomSheet]. Zero Android framework dependencies for deterministic JVM testing.
 */
object FlowCutColorMath {

    val PALETTE_QUICK_SWATCHES: List<Int> = listOf(
        0xFFFFFFFF.toInt(), 0xFFD1D1D6.toInt(), 0xFF636366.toInt(), 0xFF000000.toInt(),
        0xFFFF1744.toInt(), 0xFFFF6E40.toInt(), 0xFFFF9100.toInt(), 0xFFFFEB3B.toInt(),
        0xFFAEEA00.toInt(), 0xFF00E676.toInt(), 0xFF00BFA5.toInt(), 0xFF00E5FF.toInt(),
        0xFF2979FF.toInt(), 0xFF536DFE.toInt(), 0xFF7C4DFF.toInt(), 0xFFFF4081.toInt()
    )

    fun opaqueArgb(argb: Int): Int = argb or 0xFF000000.toInt()

    fun red(argb: Int): Int = (argb ushr 16) and 0xFF

    fun green(argb: Int): Int = (argb ushr 8) and 0xFF

    fun blue(argb: Int): Int = argb and 0xFF

    fun rgbToArgb(r: Int, g: Int, b: Int): Int {
        val cr = r.coerceIn(0, 255)
        val cg = g.coerceIn(0, 255)
        val cb = b.coerceIn(0, 255)
        return (0xFF shl 24) or (cr shl 16) or (cg shl 8) or cb
    }

    fun formatRgbLabel(argb: Int): String = "RGB(${red(argb)}, ${green(argb)}, ${blue(argb)})"

    fun formatHexLabel(argb: Int): String = String.format(Locale.US, "#%06X", 0xFFFFFF and argb)

    fun isLightColor(argb: Int): Boolean {
        val lum = 0.299f * red(argb) + 0.587f * green(argb) + 0.114f * blue(argb)
        return lum > 168f
    }

    /**
     * Converts an ARGB integer to HSV where hue is in `[0f, 360f)`, saturation in `[0f, 1f]`,
     * and value in `[0f, 1f]`.
     */
    fun argbToHsv(argb: Int): FloatArray {
        val rf = red(argb) / 255f
        val gf = green(argb) / 255f
        val bf = blue(argb) / 255f

        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC

        val hue = when {
            delta <= 1e-6f -> 0f
            maxC == rf -> 60f * (((gf - bf) / delta) % 6f)
            maxC == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        val sat = if (maxC <= 1e-6f) 0f else (delta / maxC).coerceIn(0f, 1f)
        val value = maxC.coerceIn(0f, 1f)
        return floatArrayOf(hue.coerceIn(0f, 359.999f), sat, value)
    }

    /**
     * Converts HSV (`hue` in `0f..360f`, `saturation` in `0f..1f`, `value` in `0f..1f`)
     * into an opaque ARGB integer.
     */
    fun hsvToArgb(hue: Float, saturation: Float, value: Float): Int {
        val h = ((hue % 360f) + 360f) % 360f
        val s = saturation.coerceIn(0f, 1f)
        val v = value.coerceIn(0f, 1f)

        val c = v * s
        val x = c * (1f - abs(((h / 60f) % 2f) - 1f))
        val m = v - c

        val (r1, g1, b1) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return rgbToArgb(
            r = ((r1 + m) * 255f).roundToInt(),
            g = ((g1 + m) * 255f).roundToInt(),
            b = ((b1 + m) * 255f).roundToInt()
        )
    }

    /**
     * When the user drags the Hue rainbow bar while starting from a pure grayscale color
     * (like pure white or pure black), lifts saturation/value so the new hue becomes
     * immediately visible in the live preview.
     */
    fun applyHueSelection(
        newHue: Float,
        currentSaturation: Float,
        currentValue: Float
    ): FloatArray {
        val clampedHue = newHue.coerceIn(0f, 360f)
        val nextSat = if (currentSaturation < 0.02f) 0.9f else currentSaturation.coerceIn(0f, 1f)
        val nextVal = if (currentValue < 0.02f) 0.9f else currentValue.coerceIn(0f, 1f)
        return floatArrayOf(clampedHue, nextSat, nextVal)
    }
    /**
     * Computes the optimal height (in dp) for the 2D Saturation-Value Color Area inside the
     * Main Bottom Sheet ceiling so the Color Area + Hue Slider + Swatches + Bottom Bar ALWAYS fit
     * cleanly below the Control Bar without overlapping it or leaving dead empty space on tall screens.
     */
    fun computeCustomPickerSpectrumHeightDp(
        availableMainSheetHeightDp: Float,
        preferredHeightDp: Float = FlowCutColorControlUiSpec.CUSTOM_PICKER_SPECTRUM_PREFERRED_HEIGHT.value,
        minHeightDp: Float = FlowCutColorControlUiSpec.CUSTOM_PICKER_SPECTRUM_MIN_HEIGHT.value
    ): Float {
        if (!availableMainSheetHeightDp.isFinite() || availableMainSheetHeightDp <= 0f) {
            return preferredHeightDp
        }
        val chromeHeightDp = FlowCutColorControlUiSpec.CUSTOM_PICKER_CHROME_HEIGHT_DP
        val remaining = (availableMainSheetHeightDp - chromeHeightDp).coerceAtLeast(minHeightDp)
        return remaining.coerceAtMost(preferredHeightDp)
    }
}

private val HueRainbowColors = listOf(
    Color(0xFFFF0000),
    Color(0xFFFFFF00),
    Color(0xFF00FF00),
    Color(0xFF00FFFF),
    Color(0xFF0000FF),
    Color(0xFFFF00FF),
    Color(0xFFFF0000)
)

/**
 * Pure layout specification for [FlowCutRgbColorControl] and [FlowCutColorPaletteBottomSheet],
 * keeping color controls free of unnecessary outer cards and unfocused boxes, and anchoring the
 * Custom Color Picker inside the Main Bottom Sheet ([EditorSheetSize.LARGE]) ceiling below the Control Bar.
 */
object FlowCutColorControlUiSpec {
    const val SHOW_PREVIEW_OUTER_CARD = false
    const val SHOW_CHANNEL_LABEL_BOX = false
    const val SHOW_UNFOCUSED_VALUE_BOX = false
    val CUSTOM_PICKER_SHEET_SIZE = EditorSheetSize.LARGE
    const val CUSTOM_PICKER_USES_MAIN_SHEET_CEILING = true
    val CUSTOM_PICKER_SPECTRUM_PREFERRED_HEIGHT = 152.dp
    val CUSTOM_PICKER_SPECTRUM_MIN_HEIGHT = 82.dp
    val CUSTOM_PICKER_HUE_BAR_HEIGHT = 20.dp
    val CUSTOM_PICKER_SWATCH_HEIGHT = 22.dp
    val CUSTOM_PICKER_SWATCH_ROW_GAP = 5.dp
    val CUSTOM_PICKER_SECTION_GAP = 7.dp
    // Top(10) + Bottom(6) + Preview(28) + Hue(20) + Swatches(22+5+22=49) + ActionBar(38) + 4*7(28) = 179dp
    const val CUSTOM_PICKER_CHROME_HEIGHT_DP = 179f
    val PREVIEW_ROW_HEIGHT = 32.dp
    val CHANNEL_ROW_HEIGHT = 32.dp
    val CHANNEL_LABEL_WIDTH = 24.dp
    val VALUE_FIELD_WIDTH = 44.dp
    val VALUE_FIELD_HEIGHT = 28.dp
}

/**
 * Unified FlowCut RGB Color Control matching the Text Bottom Sheet Color Design:
 * - Clean Live Mixed Color Preview Row (clickable applied-color swatch + RGB values & Hex code,
 *   zero redundant outer card box).
 * - Clicking the applied-color swatch opens [FlowCutColorPaletteBottomSheet] from bottom to top.
 * - 3 dynamic gradient RGB sliders (R / G / B, 0..255) with clean inline numeric input fields
 *   that highlight with a box only while actively focused.
 */
@Composable
fun FlowCutRgbColorControl(
    colorArgb: Int,
    onColorChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    verticalSpacing: Dp = EditorBottomSheetTokens.ControlSpacing,
    channelSpacing: Dp = verticalSpacing
) {
    val colors = FlowCutTheme.colors
    val focusManager = LocalFocusManager.current
    var isPaletteDialogOpen by remember { mutableStateOf(false) }

    val opaqueColor = FlowCutColorMath.opaqueArgb(colorArgb)
    val currentRed = FlowCutColorMath.red(opaqueColor)
    val currentGreen = FlowCutColorMath.green(opaqueColor)
    val currentBlue = FlowCutColorMath.blue(opaqueColor)

    fun updateRgb(r: Int = currentRed, g: Int = currentGreen, b: Int = currentBlue) {
        onColorChange(FlowCutColorMath.rgbToArgb(r, g, b))
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing)
    ) {
        // Clean Live Mixed Color Preview Row — clicking the swatch opens the Color Palette Bottom Sheet
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(FlowCutColorControlUiSpec.PREVIEW_ROW_HEIGHT),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val iconTint = if (FlowCutColorMath.isLightColor(opaqueColor)) {
                Color(0xCC141416)
            } else {
                Color(0xE6FFFFFF)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(26.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color(opaqueColor))
                    .border(0.75.dp, colors.borderStrong, RoundedCornerShape(5.dp))
                    .clickable {
                        focusManager.clearFocus()
                        isPaletteDialogOpen = true
                    }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Icon(
                    imageVector = Icons.Default.ColorLens,
                    contentDescription = "Open Color Palette",
                    tint = iconTint,
                    modifier = Modifier.size(15.dp)
                )
            }
            Text(
                text = FlowCutColorMath.formatRgbLabel(opaqueColor),
                color = colors.textSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = FlowCutColorMath.formatHexLabel(opaqueColor),
                color = colors.accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(channelSpacing)
        ) {
            // 3 RGB Sliders (Red, Green, Blue — Range 0..255 with Direct Numeric Input)
            FlowCutRgbChannelSliderRow(
                channelLabel = "R",
                badgeColor = Color(0xFFFF453A),
                value = currentRed,
                trackStartColor = Color(0, currentGreen, currentBlue),
                trackEndColor = Color(255, currentGreen, currentBlue),
                onValueChange = { newR -> updateRgb(r = newR) }
            )

            FlowCutRgbChannelSliderRow(
                channelLabel = "G",
                badgeColor = Color(0xFF32D74B),
                value = currentGreen,
                trackStartColor = Color(currentRed, 0, currentBlue),
                trackEndColor = Color(currentRed, 255, currentBlue),
                onValueChange = { newG -> updateRgb(g = newG) }
            )

            FlowCutRgbChannelSliderRow(
                channelLabel = "B",
                badgeColor = Color(0xFF0A84FF),
                value = currentBlue,
                trackStartColor = Color(currentRed, currentGreen, 0),
                trackEndColor = Color(currentRed, currentGreen, 255),
                onValueChange = { newB -> updateRgb(b = newB) }
            )
        }
    }

    if (isPaletteDialogOpen) {
        FlowCutColorPaletteBottomSheet(
            initialColorArgb = opaqueColor,
            onConfirm = { pickedArgb ->
                onColorChange(FlowCutColorMath.opaqueArgb(pickedArgb))
                isPaletteDialogOpen = false
            },
            onDismiss = {
                isPaletteDialogOpen = false
            }
        )
    }
}

@Composable
private fun FlowCutRgbChannelSliderRow(
    channelLabel: String,
    badgeColor: Color,
    value: Int,
    trackStartColor: Color,
    trackEndColor: Color,
    onValueChange: (Int) -> Unit
) {
    val colors = FlowCutTheme.colors
    val focusManager = LocalFocusManager.current
    var textValue by remember { mutableStateOf(value.toString()) }
    var isFocused by remember { mutableStateOf(false) }

    LaunchedEffect(value) {
        val parsed = textValue.toIntOrNull()
        val isEmptyWhileEditingZero = isFocused && textValue.isEmpty() && value == 0
        if (!isEmptyWhileEditingZero && (!isFocused || parsed != value)) {
            textValue = value.toString()
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(FlowCutColorControlUiSpec.CHANNEL_ROW_HEIGHT),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Clean Channel Label (R / G / B) without unnecessary background box
        Box(
            modifier = Modifier.width(FlowCutColorControlUiSpec.CHANNEL_LABEL_WIDTH),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = channelLabel,
                color = badgeColor,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold
            )
        }

        // Dynamic RGB Gradient Slider (0..255)
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = FlowCutSliderTokens.ThumbRadius)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Brush.horizontalGradient(listOf(trackStartColor, trackEndColor)))
            )
            FlowCutSlider(
                value = value.toFloat(),
                onValueChange = { raw ->
                    val intVal = raw.roundToInt().coerceIn(0, 255)
                    textValue = intVal.toString()
                    onValueChange(intVal)
                },
                valueRange = 0f..255f,
                valueLabel = "$value",
                showTrack = false,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Editable 0..255 Numeric Value — clean inline readout; highlights with box only when actively focused
        Box(
            modifier = Modifier
                .width(FlowCutColorControlUiSpec.VALUE_FIELD_WIDTH)
                .height(FlowCutColorControlUiSpec.VALUE_FIELD_HEIGHT)
                .clip(FlowCutShapes.Control)
                .then(
                    if (isFocused) {
                        Modifier
                            .background(colors.bgAccent)
                            .border(
                                BorderStroke(1.25.dp, colors.accent),
                                shape = FlowCutShapes.Control
                            )
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            BasicTextField(
                value = textValue,
                onValueChange = { input ->
                    val digits = input.filter { it.isDigit() }.take(3)
                    if (digits.isEmpty()) {
                        textValue = ""
                        onValueChange(0)
                    } else {
                        val clamped = (digits.toIntOrNull() ?: 0).coerceIn(0, 255)
                        textValue = clamped.toString()
                        onValueChange(clamped)
                    }
                },
                singleLine = true,
                textStyle = TextStyle(
                    color = if (isFocused) colors.accent else colors.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                ),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (textValue.isEmpty()) textValue = value.toString()
                        focusManager.clearFocus()
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { state ->
                        isFocused = state.isFocused
                        if (!state.isFocused) {
                            textValue = value.toString()
                        }
                    }
            )
        }
    }
}

private const val PALETTE_ENTER_DURATION_MS = 240
private const val PALETTE_EXIT_DURATION_MS = 190

/**
 * Compatibility alias forwarding to [FlowCutColorPaletteBottomSheet].
 */
@Composable
fun FlowCutTopColorPaletteDialog(
    initialColorArgb: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    FlowCutColorPaletteBottomSheet(
        initialColorArgb = initialColorArgb,
        onConfirm = onConfirm,
        onDismiss = onDismiss
    )
}

/**
 * Bottom-anchored Color Palette Bottom Sheet matching FlowCut's Chroma-reference adaptive
 * [EditorBottomSheet] styling. Slides smoothly upward from the bottom edge on open and slides
 * downward on close without shifting the underlying Editor Preview or Timeline layout.
 */
@Composable
fun FlowCutColorPaletteBottomSheet(
    initialColorArgb: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = FlowCutTheme.colors
    val scope = rememberCoroutineScope()
    val startOpaque = remember(initialColorArgb) { FlowCutColorMath.opaqueArgb(initialColorArgb) }
    val initialHsv = remember(startOpaque) { FlowCutColorMath.argbToHsv(startOpaque) }

    var hue by remember(startOpaque) { mutableFloatStateOf(initialHsv[0]) }
    var saturation by remember(startOpaque) { mutableFloatStateOf(initialHsv[1]) }
    var brightness by remember(startOpaque) { mutableFloatStateOf(initialHsv[2]) }

    val draftColorArgb = FlowCutColorMath.hsvToArgb(hue, saturation, brightness)

    var isSheetVisible by remember { mutableStateOf(false) }
    var isClosing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        isSheetVisible = true
    }

    fun closeSheet(commit: Boolean) {
        if (isClosing) return
        isClosing = true
        isSheetVisible = false
        val committedColor = draftColorArgb
        scope.launch {
            delay(PALETTE_EXIT_DURATION_MS.toLong())
            if (commit) {
                onConfirm(committedColor)
            } else {
                onDismiss()
            }
        }
    }

    Dialog(
        onDismissRequest = { closeSheet(commit = false) },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        // Strip default Dialog dim/animations and lock soft-input behavior so only the smooth
        // Compose bottom-to-top sheet transition plays without perturbing the underlying Editor.
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.let { window ->
                window.setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT
                )
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                window.decorView.setPadding(0, 0, 0, 0)
                window.setDimAmount(0f)
                window.setWindowAnimations(0)
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            }
        }

        val localDensity = LocalDensity.current
        val densityValue = localDensity.density
        val metrics = LocalEditorSheetMetrics.current ?: EditorSheetMetricsHost.current
        var localContainerHeightPx by remember { mutableFloatStateOf(0f) }
        val localNavBarBottomPx = WindowInsets.navigationBars.getBottom(localDensity).toFloat()
        val localStatusBarTopPx = WindowInsets.statusBars.getTop(localDensity).toFloat()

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
        val resolvedMainHeightDp = EditorBottomSheetMath.resolveSheetHeightDp(
            size = FlowCutColorControlUiSpec.CUSTOM_PICKER_SHEET_SIZE,
            measuredLargeHeightDp = effectiveLargeHeightDp
        )
        val effectiveContainerPx = if (localContainerHeightPx > 0f) localContainerHeightPx else metrics.editorRootBottomPx
        val mainSheetMaxHeightDp = EditorBottomSheetMath.computeAdaptiveMaxHeightDp(
            size = FlowCutColorControlUiSpec.CUSTOM_PICKER_SHEET_SIZE,
            resolvedTierHeightDp = resolvedMainHeightDp,
            containerHeightPx = effectiveContainerPx,
            statusBarTopPx = localStatusBarTopPx,
            navBarBottomPx = localNavBarBottomPx,
            imeBottomPx = 0f,
            density = densityValue
        ).dp
        val spectrumHeightDp = FlowCutColorMath.computeCustomPickerSpectrumHeightDp(
            availableMainSheetHeightDp = mainSheetMaxHeightDp.value
        ).dp

        BackHandler { closeSheet(commit = false) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    val h = coords.size.height.toFloat()
                    if (h > 0f && localContainerHeightPx != h) {
                        localContainerHeightPx = h
                    }
                }
        ) {
            // Subtle background scrim keeping the Video Preview & Control Bar visible and stationary above
            AnimatedVisibility(
                visible = isSheetVisible,
                enter = fadeIn(animationSpec = tween(durationMillis = PALETTE_ENTER_DURATION_MS)),
                exit = fadeOut(animationSpec = tween(durationMillis = PALETTE_EXIT_DURATION_MS)),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.42f))
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() }
                        ) { closeSheet(commit = false) }
                )
            }

            // Bottom-to-top animated Custom Color Picker anchored inside Main Bottom Sheet ceiling
            AnimatedVisibility(
                visible = isSheetVisible,
                enter = slideInVertically(
                    animationSpec = tween(
                        durationMillis = PALETTE_ENTER_DURATION_MS,
                        easing = FastOutSlowInEasing
                    ),
                    initialOffsetY = { fullHeight -> fullHeight }
                ),
                exit = slideOutVertically(
                    animationSpec = tween(
                        durationMillis = PALETTE_EXIT_DURATION_MS,
                        easing = FastOutLinearInEasing
                    ),
                    targetOffsetY = { fullHeight -> fullHeight }
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .editorBottomSheetTopBorder(colors.borderStrong)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() }
                        ) { /* Consume touches inside palette */ },
                    shape = EditorBottomSheetTokens.Shape,
                    color = colors.surface1,
                    tonalElevation = 0.dp,
                    shadowElevation = EditorBottomSheetTokens.ShadowElevation,
                    border = null
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .heightIn(max = mainSheetMaxHeightDp)
                            .padding(
                                start = EditorBottomSheetTokens.HorizontalPadding,
                                end = EditorBottomSheetTokens.HorizontalPadding,
                                top = EditorBottomSheetTokens.TopPadding,
                                bottom = EditorBottomSheetTokens.BottomPadding
                            ),
                        verticalArrangement = Arrangement.spacedBy(FlowCutColorControlUiSpec.CUSTOM_PICKER_SECTION_GAP)
                    ) {
                        // Clean Live Selected Color Preview Row (no unnecessary outer card box)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(24.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(Color(draftColorArgb))
                                    .border(0.75.dp, colors.borderStrong, RoundedCornerShape(5.dp))
                            )
                            Text(
                                text = FlowCutColorMath.formatRgbLabel(draftColorArgb),
                                color = colors.textSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                            Text(
                                text = FlowCutColorMath.formatHexLabel(draftColorArgb),
                                color = colors.accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        // Interactive 2D Saturation-Value Color Area sized cleanly within Main Bottom Sheet ceiling
                        SaturationValueSpectrumPanel(
                            hue = hue,
                            saturation = saturation,
                            brightness = brightness,
                            onChange = { nextSat, nextVal ->
                                saturation = nextSat
                                brightness = nextVal
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .height(spectrumHeightDp)
                        )

                        // Interactive Full-Spectrum Hue Slider Bar
                        HueSpectrumBar(
                            hue = hue,
                            onHueChange = { nextHue ->
                                val adjusted = FlowCutColorMath.applyHueSelection(
                                    newHue = nextHue,
                                    currentSaturation = saturation,
                                    currentValue = brightness
                                )
                                hue = adjusted[0]
                                saturation = adjusted[1]
                                brightness = adjusted[2]
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(FlowCutColorControlUiSpec.CUSTOM_PICKER_HUE_BAR_HEIGHT)
                        )

                        // Quick-Pick Studio Swatches (2 balanced rows of 8)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(FlowCutColorControlUiSpec.CUSTOM_PICKER_SWATCH_ROW_GAP)
                        ) {
                            FlowCutColorMath.PALETTE_QUICK_SWATCHES.chunked(8).forEach { rowColors ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    rowColors.forEach { swatchArgb ->
                                        val isSelected = draftColorArgb == swatchArgb
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(FlowCutColorControlUiSpec.CUSTOM_PICKER_SWATCH_HEIGHT)
                                                .clip(FlowCutShapes.Control)
                                                .background(Color(swatchArgb))
                                                .border(
                                                    width = if (isSelected) 2.dp else 0.75.dp,
                                                    color = if (isSelected) {
                                                        colors.accent
                                                    } else {
                                                        colors.border
                                                    },
                                                    shape = FlowCutShapes.Control
                                                )
                                                .clickable {
                                                    val hsv = FlowCutColorMath.argbToHsv(swatchArgb)
                                                    hue = hsv[0]
                                                    saturation = hsv[1]
                                                    brightness = hsv[2]
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isSelected) {
                                                Icon(
                                                    imageVector = Icons.Default.Check,
                                                    contentDescription = "Selected Color",
                                                    tint = if (FlowCutColorMath.isLightColor(swatchArgb)) {
                                                        Color(0xFF141416)
                                                    } else {
                                                        Color.White
                                                    },
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Chroma-reference Bottom Action Bar (Cancel ✕ | Color Palette | Done ✓)
                        EditorSheetBottomBar(
                            title = "Color Palette",
                            onLeadingClick = { closeSheet(commit = false) },
                            onConfirm = { closeSheet(commit = true) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SaturationValueSpectrumPanel(
    hue: Float,
    saturation: Float,
    brightness: Float,
    onChange: (saturation: Float, brightness: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnChange by rememberUpdatedState(onChange)
    val pureHueColor = remember(hue) {
        Color(FlowCutColorMath.hsvToArgb(hue = hue, saturation = 1f, value = 1f))
    }

    Box(
        modifier = modifier
            .clip(FlowCutShapes.Control)
            .border(0.75.dp, DARK_SURFACE_BORDER, FlowCutShapes.Control)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val w = maxOf(1f, size.width.toFloat())
                    val h = maxOf(1f, size.height.toFloat())
                    latestOnChange(
                        (down.position.x / w).coerceIn(0f, 1f),
                        (1f - down.position.y / h).coerceIn(0f, 1f)
                    )
                    down.consume()

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        if (!change.pressed) break
                        val curW = maxOf(1f, size.width.toFloat())
                        val curH = maxOf(1f, size.height.toFloat())
                        latestOnChange(
                            (change.position.x / curW).coerceIn(0f, 1f),
                            (1f - change.position.y / curH).coerceIn(0f, 1f)
                        )
                        change.consume()
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Horizontal saturation gradient: White -> Pure Hue
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color.White, pureHueColor)
                )
            )
            // Vertical brightness/value gradient: Transparent -> Pure Black
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color.Black)
                )
            )

            // Crisp dual-ring selector handle
            val cx = (saturation.coerceIn(0f, 1f) * size.width)
            val cy = ((1f - brightness.coerceIn(0f, 1f)) * size.height)
            val center = Offset(cx, cy)
            val outerRadius = 9.dp.toPx()
            val innerRadius = 7.dp.toPx()

            drawCircle(
                color = Color(0x99000000),
                radius = outerRadius + 1.dp.toPx(),
                center = center,
                style = Stroke(width = 2.dp.toPx())
            )
            drawCircle(
                color = Color(FlowCutColorMath.hsvToArgb(hue, saturation, brightness)),
                radius = innerRadius,
                center = center
            )
            drawCircle(
                color = Color.White,
                radius = outerRadius,
                center = center,
                style = Stroke(width = 2.2.dp.toPx())
            )
        }
    }
}

@Composable
private fun HueSpectrumBar(
    hue: Float,
    onHueChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnHueChange by rememberUpdatedState(onHueChange)

    Box(
        modifier = modifier
            .clip(FlowCutShapes.Control)
            .border(0.75.dp, DARK_SURFACE_BORDER, FlowCutShapes.Control)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val w = maxOf(1f, size.width.toFloat())
                    latestOnHueChange(((down.position.x / w).coerceIn(0f, 1f)) * 360f)
                    down.consume()

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        if (!change.pressed) break
                        val curW = maxOf(1f, size.width.toFloat())
                        latestOnHueChange(((change.position.x / curW).coerceIn(0f, 1f)) * 360f)
                        change.consume()
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(brush = Brush.horizontalGradient(HueRainbowColors))

            val thumbRadius = (size.height * 0.44f).coerceAtLeast(6.dp.toPx())
            val trackStart = thumbRadius
            val trackEnd = (size.width - thumbRadius).coerceAtLeast(trackStart)
            val frac = (hue.coerceIn(0f, 360f) / 360f)
            val cx = trackStart + frac * (trackEnd - trackStart)
            val center = Offset(cx, size.height * 0.5f)

            drawCircle(
                color = Color(0x88000000),
                radius = thumbRadius + 1.dp.toPx(),
                center = center
            )
            drawCircle(
                color = Color.White,
                radius = thumbRadius,
                center = center
            )
            drawCircle(
                color = Color(FlowCutColorMath.hsvToArgb(hue, 1f, 1f)),
                radius = (thumbRadius - 2.5.dp.toPx()).coerceAtLeast(2.dp.toPx()),
                center = center
            )
        }
    }
}
