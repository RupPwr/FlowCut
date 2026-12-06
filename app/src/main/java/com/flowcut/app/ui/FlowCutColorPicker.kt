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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
 * Unified FlowCut RGB Color Control matching the Text Bottom Sheet Color Design:
 * - Live Mixed Color Preview Card with a clickable applied-color swatch before RGB values & Hex code.
 * - Clicking the applied-color swatch opens [FlowCutColorPaletteBottomSheet] from bottom to top.
 * - 3 dynamic gradient RGB sliders (R / G / B, 0..255) with editable numeric input fields.
 */
@Composable
fun FlowCutRgbColorControl(
    colorArgb: Int,
    onColorChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    verticalSpacing: Dp = 12.dp
) {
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
        // Live Mixed Color Preview Card — clicking the color swatch opens the Color Palette Bottom Sheet
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp),
            shape = FlowCutShapes.Control,
            color = DARK_CARD_BG,
            border = BorderStroke(0.75.dp, DARK_SURFACE_BORDER)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = 5.dp),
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
                        .fillMaxSize()
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color(opaqueColor))
                        .border(0.75.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(5.dp))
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
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = FlowCutColorMath.formatHexLabel(opaqueColor),
                    color = PINK_RED_ACCENT,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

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
            .height(38.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Channel Badge (R / G / B)
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(badgeColor.copy(alpha = 0.18f))
                .border(0.75.dp, badgeColor.copy(alpha = 0.65f), RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = channelLabel,
                color = badgeColor,
                fontSize = 12.sp,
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
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Brush.horizontalGradient(listOf(trackStartColor, trackEndColor)))
                    .border(0.5.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(4.dp))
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

        // Editable 0..255 Numeric Value Box
        Surface(
            modifier = Modifier
                .width(46.dp)
                .height(30.dp),
            shape = RoundedCornerShape(6.dp),
            color = DARK_CARD_BG,
            border = BorderStroke(
                width = if (isFocused) 1.5.dp else 0.75.dp,
                color = if (isFocused) PINK_RED_ACCENT else DARK_SURFACE_BORDER
            )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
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
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    ),
                    cursorBrush = SolidColor(PINK_RED_ACCENT),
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
 * Bottom-anchored Color Palette Bottom Sheet matching FlowCut's dark studio theme and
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

        BackHandler { closeSheet(commit = false) }

        Box(modifier = Modifier.fillMaxSize()) {
            // Subtle background scrim keeping the Video Preview visible and stationary above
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

            // Bottom-to-top animated Color Palette Bottom Sheet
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
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Header: Cancel (✕) | Color Palette | Done
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                        ) {
                            IconButton(
                                onClick = { closeSheet(commit = false) },
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Cancel",
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Text(
                                text = "Color Palette",
                                color = colors.textPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.align(Alignment.Center)
                            )

                            FlowCutGradientButton(
                                onClick = { closeSheet(commit = true) },
                                shape = FlowCutShapes.Control,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .height(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = "Done",
                                    tint = Color.White,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Done",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        // Live Selected Color Preview Card (Matches Text Bottom Sheet Color Design)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(38.dp),
                            shape = FlowCutShapes.Control,
                            color = DARK_CARD_BG,
                            border = BorderStroke(0.75.dp, DARK_SURFACE_BORDER)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(Color(draftColorArgb))
                                        .border(0.75.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(5.dp))
                                )
                                Text(
                                    text = FlowCutColorMath.formatRgbLabel(draftColorArgb),
                                    color = Color.White.copy(alpha = 0.82f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                Text(
                                    text = FlowCutColorMath.formatHexLabel(draftColorArgb),
                                    color = PINK_RED_ACCENT,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        // Interactive 2D Saturation-Value Spectrum Field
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
                                .height(152.dp)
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
                                .height(24.dp)
                        )

                        // Quick-Pick Studio Swatches (2 balanced rows of 8)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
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
                                                .height(26.dp)
                                                .clip(FlowCutShapes.Control)
                                                .background(Color(swatchArgb))
                                                .border(
                                                    width = if (isSelected) 2.dp else 0.75.dp,
                                                    color = if (isSelected) {
                                                        PINK_RED_ACCENT
                                                    } else {
                                                        Color.White.copy(alpha = 0.25f)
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
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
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
