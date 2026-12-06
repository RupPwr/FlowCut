package com.flowcut.app.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import android.app.ActivityManager
import android.content.Context
import android.provider.OpenableColumns
import com.flowcut.app.editor.CaptionCue
import com.flowcut.app.editor.CaptionParser
import com.flowcut.app.editor.EditorUiState
import com.flowcut.app.editor.EditorViewModel
import com.flowcut.app.editor.SrtImportError
import com.flowcut.app.editor.SrtParseResult
import com.flowcut.app.engine.OverlayItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.UploadFile
import com.flowcut.app.engine.ClipColorAdjust
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatAlignLeft
import androidx.compose.material.icons.automirrored.filled.FormatAlignRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Splitscreen
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FormatAlignCenter
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.InvertColors
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.PanoramaFishEye
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.text.style.TextOverflow
import com.flowcut.app.core.timeline.SnapshotHolder
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.BackgroundType
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipFilterState
import com.flowcut.app.engine.PreviewRenderer
import kotlin.math.roundToInt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.flowcut.app.engine.export.Aspect
import com.flowcut.app.engine.export.BitrateTable
import com.flowcut.app.engine.export.ExportBenchmark
import com.flowcut.app.engine.export.ExportCapabilities
import com.flowcut.app.engine.export.ExportCoordinator
import com.flowcut.app.engine.export.ExportEstimator
import com.flowcut.app.engine.export.OutCodec
import com.flowcut.app.engine.export.OutputSpec
import com.flowcut.app.engine.export.Quality
import com.flowcut.app.engine.perf.SessionGuard
import java.io.File
import java.util.Locale

data class OverlayTextColor(val name: String, val argb: Int)

val CURATED_OVERLAY_COLORS = listOf(
    OverlayTextColor("White", 0xFFFFFFFF.toInt()),
    OverlayTextColor("Black", 0xFF000000.toInt()),
    OverlayTextColor("Yellow", 0xFFFFEB3B.toInt()),
    OverlayTextColor("Cyan", 0xFF00E5FF.toInt()),
    OverlayTextColor("Red", 0xFFFF1744.toInt()),
    OverlayTextColor("Neon Green", 0xFF00E676.toInt()),
    OverlayTextColor("Pink", 0xFFFF4081.toInt()),
    OverlayTextColor("Orange", 0xFFFF9100.toInt()),
    OverlayTextColor("Royal Blue", 0xFF2979FF.toInt()),
    OverlayTextColor("Violet", 0xFF7C4DFF.toInt()),
    OverlayTextColor("Gold", 0xFFFFD700.toInt()),
    OverlayTextColor("Coral", 0xFFFF6E40.toInt()),
    OverlayTextColor("Lime", 0xFFAEEA00.toInt()),
    OverlayTextColor("Magenta", 0xFFE040FB.toInt())
)

val EXPRESSIVE_STICKERS = listOf(
    "🔥", "❤️", "😂", "😍", "✨", "💯", "👍", "🎉",
    "🚀", "⚡", "💥", "🎵", "⭐", "👑", "😎", "🙌",
    "💡", "🎯", "🏆", "💎", "💬", "❗", "❓", "➡️",
    "✅", "❌", "👀", "🎬", "📸", "🌟", "🌈", "🎁"
)

/**
 * Dedicated Text Editor BottomSheet with auto-focus, real-time live preview updates,
 * 3 background styles (Outline / Dark Pill / Solid Pill), and a palette of 14 curated colors.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextEditorSheet(
    initialText: String = "",
    initialColorArgb: Int = 0xFFFFFFFF.toInt(),
    initialBgStyle: Int = 0,
    onLiveChange: (text: String, colorArgb: Int, bgStyle: Int) -> Unit = { _, _, _ -> },
    onDone: (text: String, colorArgb: Int, bgStyle: Int) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors

    val startText = if (initialText == "Your Text" || initialText.isBlank()) "" else initialText
    var textFieldValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = startText,
                selection = TextRange(startText.length)
            )
        )
    }
    var selectedColorArgb by remember { mutableIntStateOf(initialColorArgb) }
    var selectedBgStyle by remember { mutableIntStateOf(initialBgStyle) }

    var isTextFieldFocused by remember { mutableStateOf(false) }
    var lastEditedFromText by remember { mutableStateOf(startText) }
    var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
    val textScrollState = rememberScrollState()
    val containerInteractionSource = remember { MutableInteractionSource() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current

    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        try {
            focusRequester.requestFocus()
        } catch (_: Throwable) {}
    }

    LaunchedEffect(textFieldValue.text, textLayoutResult) {
        val freshLayout = textLayoutResult?.takeIf { it.layoutInput.text.text == textFieldValue.text }
        val cursorLine = freshLayout?.getLineForOffset(
            textFieldValue.selection.end.coerceIn(0, textFieldValue.text.length)
        )
        val totalLines = freshLayout?.lineCount
        if (textScrollState.value != 0 && TextBoxUpwardShiftMath.shouldSnapScrollToBottom(
                previousText = lastEditedFromText,
                currentText = textFieldValue.text,
                selectionEnd = textFieldValue.selection.end,
                cursorVisualLine = cursorLine,
                totalVisualLines = totalLines
            )
        ) {
            textScrollState.scrollTo(0)
        }
        if (freshLayout != null) {
            lastEditedFromText = textFieldValue.text
        }
    }

    fun notifyChange(newText: String, newColor: Int, newStyle: Int) {
        onLiveChange(newText, newColor, newStyle)
    }

    BackHandler {
        onCancel()
    }

    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        EditorBottomSheet(
            size = EditorSheetSize.CONTROL_BAR,
            onDismiss = onCancel,
            modifier = modifier,
            applyImePadding = true,
            imeCompactMinHeight = 132.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 6.dp, bottom = 12.dp, start = 16.dp, end = 16.dp)
            ) {
                // 1. Header Row (Cancel ✕, Title, Done ✓)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = onCancel) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    Text(
                        text = "Edit Text",
                        color = colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )

                    IconButton(
                        onClick = {
                            val finalTxt = textFieldValue.text
                            onDone(finalTxt, selectedColorArgb, selectedBgStyle)
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Done",
                            tint = colors.accent,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // 2. Fixed-dimension Text Input Box whose text shifts upward as new lines are added
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    val textLineHeight = TextBoxUpwardShiftMath.TEXT_LINE_HEIGHT_SP.sp
                    val lineHeightDp = with(density) { textLineHeight.toDp().value }
                    val fixedBoxHeight = TextBoxUpwardShiftMath.computeFixedBoxHeightDp(
                        lineHeightDp = lineHeightDp,
                        maxAvailableHeightDp = maxHeight.value
                    ).dp
                    val boxShape = RoundedCornerShape(TextBoxUpwardShiftMath.CORNER_RADIUS_DP.dp)

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(fixedBoxHeight)
                            .clip(boxShape)
                            .background(colors.surface1)
                            .border(
                                width = (
                                    if (isTextFieldFocused) TextBoxUpwardShiftMath.FOCUSED_BORDER_WIDTH_DP
                                    else TextBoxUpwardShiftMath.UNFOCUSED_BORDER_WIDTH_DP
                                ).dp,
                                color = if (isTextFieldFocused) colors.accent else colors.border,
                                shape = boxShape
                            )
                            .clickable(
                                interactionSource = containerInteractionSource,
                                indication = null
                            ) {
                                try {
                                    focusRequester.requestFocus()
                                } catch (_: Throwable) {}
                                keyboardController?.show()
                            }
                            .padding(
                                horizontal = TextBoxUpwardShiftMath.CONTENT_PADDING_HORIZONTAL_DP.dp,
                                vertical = TextBoxUpwardShiftMath.CONTENT_PADDING_VERTICAL_DP.dp
                            )
                    ) {
                        BoxWithConstraints(
                            modifier = Modifier.fillMaxSize()
                        ) {
                            val viewportHeight = maxHeight
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(textScrollState, reverseScrolling = true)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = viewportHeight),
                                    contentAlignment = Alignment.BottomStart
                                ) {
                                    BasicTextField(
                                        value = textFieldValue,
                                        onValueChange = { newValue ->
                                            if (newValue.text != textFieldValue.text) {
                                                lastEditedFromText = textFieldValue.text
                                            }
                                            textFieldValue = newValue
                                            notifyChange(newValue.text, selectedColorArgb, selectedBgStyle)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(focusRequester)
                                            .onFocusChanged { isTextFieldFocused = it.isFocused },
                                        textStyle = TextStyle(
                                            color = colors.textPrimary,
                                            fontSize = TextBoxUpwardShiftMath.TEXT_FONT_SIZE_SP.sp,
                                            lineHeight = textLineHeight,
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                        cursorBrush = SolidColor(colors.accent),
                                        onTextLayout = { textLayoutResult = it },
                                        decorationBox = { innerTextField ->
                                            Box(modifier = Modifier.fillMaxWidth()) {
                                                if (textFieldValue.text.isEmpty()) {
                                                    Text(
                                                        text = "Your Text",
                                                        color = colors.textSecondary,
                                                        fontSize = TextBoxUpwardShiftMath.TEXT_FONT_SIZE_SP.sp,
                                                        lineHeight = textLineHeight
                                                    )
                                                }
                                                innerTextField()
                                            }
                                        }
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

// StickerPickerSheet moved to StickerPickerSheet.kt with Control-Bar height, full standard keyboard emojis,
// persistent custom stickers, gallery import, and management controls.

// ---------------------------------------------------------------------------
// Design Constants for Text Tool Suite Sheets (Matches CapCut / Reference UI)
// ---------------------------------------------------------------------------
val PINK_RED_ACCENT = FlowCutAccentEnd
val DARK_SHEET_BG = Color(0xFF1C1C1E)
val DARK_CARD_BG = Color(0xFF2B2B2E)
val DARK_SURFACE_BORDER = Color(0xFF38383A)

val TEXT_COLOR_PALETTE = listOf(
    0xFFFFFFFF.toInt(), // White
    0xFF000000.toInt(), // Black
    0xFF8E8E93.toInt(), // Gray
    0xFFD1D1D6.toInt(), // Light Gray
    0xFFFFEB3B.toInt(), // Yellow
    0xFFFFC107.toInt(), // Amber
    0xFFFF9800.toInt(), // Orange
    0xFFFF5722.toInt(), // Coral
    0xFFFF1744.toInt(), // Red
    0xFFFF4081.toInt(), // Pink
    0xFF9C27B0.toInt(), // Purple
    0xFF673AB7.toInt(), // Deep Purple
    0xFF2196F3.toInt(), // Blue
    0xFF00E5FF.toInt(), // Cyan
    0xFF009688.toInt(), // Teal
    0xFF4CAF50.toInt()  // Green
)

val RICH_CUSTOM_PALETTE_40 = listOf(
    // Row 1: Grayscale & Neutrals
    0xFFFFFFFF.toInt(), 0xFFE0E0E0.toInt(), 0xFFBDBDBD.toInt(), 0xFF9E9E9E.toInt(), 
    0xFF757575.toInt(), 0xFF616161.toInt(), 0xFF424242.toInt(), 0xFF000000.toInt(),
    // Row 2: Warm Reds & Oranges
    0xFFFF1744.toInt(), 0xFFFF5252.toInt(), 0xFFFF6E40.toInt(), 0xFFFF9100.toInt(), 
    0xFFFFAB00.toInt(), 0xFFFFD700.toInt(), 0xFFFFEB3B.toInt(), 0xFFFFF176.toInt(),
    // Row 3: Limes, Greens & Teals
    0xFFAEEA00.toInt(), 0xFF76FF03.toInt(), 0xFF00E676.toInt(), 0xFF1DE9B6.toInt(), 
    0xFF00BFA5.toInt(), 0xFF009688.toInt(), 0xFF4CAF50.toInt(), 0xFF2E7D32.toInt(),
    // Row 4: Cyans, Blues & Indigos
    0xFF00E5FF.toInt(), 0xFF00B0FF.toInt(), 0xFF2979FF.toInt(), 0xFF3D5AFE.toInt(), 
    0xFF536DFE.toInt(), 0xFF1976D2.toInt(), 0xFF0D47A1.toInt(), 0xFF303F9F.toInt(),
    // Row 5: Purples, Magentas & Pinks
    0xFF651FFF.toInt(), 0xFF7C4DFF.toInt(), 0xFFD500F9.toInt(), 0xFFE040FB.toInt(), 
    0xFFFF4081.toInt(), 0xFFFF80AB.toInt(), 0xFFF50057.toInt(), 0xFF880E4F.toInt()
)

data class FontPreset(
    val id: String,
    val displayName: String,
    val previewText: String = "FlowCut Video Editor",
    val typeface: android.graphics.Typeface
)

data class AnimPreset(
    val id: Int,
    val name: String
)

/**
 * 1. TextColorSheet:
 * - Compact edge-to-edge space management matching TextFontSheet.
 * - 4 Mode tabs (TEXT | LABEL | BORDER | SHADOW) with active color indicators.
 * - Pure RGB color mixer with 3 sliders (Red, Green, Blue, 0..255) + direct numeric input fields.
 * - Live color preview bar + inline Opacity slider with zero wasted space.
 */
@Composable
fun TextColorSheet(
    initialTextColor: Int = 0xFFFFFFFF.toInt(),
    initialTextAlpha: Float = 1.0f,
    initialLabelColor: Int = 0x00000000,
    initialLabelAlpha: Float = 0.0f,
    initialBorderColor: Int = 0xFF000000.toInt(),
    initialBorderAlpha: Float = 0.0f,
    initialBorderThickness: Float = com.flowcut.app.engine.TextBorderMath.DEFAULT_BORDER_THICKNESS,
    initialShadowColor: Int = 0xFF000000.toInt(),
    initialShadowAlpha: Float = 0.6f,
    onLiveChange: (
        textColor: Int, textAlpha: Float,
        labelColor: Int, labelAlpha: Float,
        borderColor: Int, borderAlpha: Float, borderThickness: Float,
        shadowColor: Int, shadowAlpha: Float
    ) -> Unit,
    onDone: (
        textColor: Int, textAlpha: Float,
        labelColor: Int, labelAlpha: Float,
        borderColor: Int, borderAlpha: Float, borderThickness: Float,
        shadowColor: Int, shadowAlpha: Float
    ) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusManager = LocalFocusManager.current
    var textColor by remember { mutableIntStateOf(initialTextColor) }
    var textAlpha by remember { mutableFloatStateOf(com.flowcut.app.engine.TextBorderMath.normalizeFraction(initialTextAlpha)) }
    var labelColor by remember { mutableIntStateOf(initialLabelColor) }
    var labelAlpha by remember { mutableFloatStateOf(com.flowcut.app.engine.TextBorderMath.normalizeFraction(initialLabelAlpha)) }
    var borderColor by remember { mutableIntStateOf(initialBorderColor) }
    var borderAlpha by remember { mutableFloatStateOf(com.flowcut.app.engine.TextBorderMath.normalizeFraction(initialBorderAlpha)) }
    var borderThickness by remember { mutableFloatStateOf(com.flowcut.app.engine.TextBorderMath.normalizeFraction(initialBorderThickness)) }
    var userZeroedBorderOpacity by remember { mutableStateOf(false) }
    var shadowColor by remember { mutableIntStateOf(initialShadowColor) }
    var shadowAlpha by remember { mutableFloatStateOf(com.flowcut.app.engine.TextBorderMath.normalizeFraction(initialShadowAlpha)) }

    var activeTab by remember { mutableIntStateOf(0) } // 0: TEXT, 1: LABEL, 2: BORDER, 3: SHADOW

    fun notifyChange() {
        onLiveChange(
            textColor, textAlpha,
            labelColor, labelAlpha,
            borderColor, borderAlpha, borderThickness,
            shadowColor, shadowAlpha
        )
    }

    fun pickColor(colorArgb: Int) {
        when (activeTab) {
            0 -> {
                textColor = colorArgb
                if (textAlpha < com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON) textAlpha = 1.0f
            }
            1 -> {
                labelColor = colorArgb
                if (labelAlpha < com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON) labelAlpha = 1.0f
            }
            2 -> {
                borderColor = colorArgb
                val (nextAlpha, nextThickness) = com.flowcut.app.engine.TextBorderMath.resolveOnBorderColorPick(
                    currentAlpha = borderAlpha,
                    currentThickness = borderThickness
                )
                borderAlpha = nextAlpha
                borderThickness = nextThickness
                userZeroedBorderOpacity = false
            }
            3 -> {
                shadowColor = colorArgb
                if (shadowAlpha < com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON) shadowAlpha = 0.8f
            }
        }
        notifyChange()
    }

    fun changeAlpha(newAlpha: Float) {
        val snapped = com.flowcut.app.engine.TextBorderMath.normalizeFraction(newAlpha)
        when (activeTab) {
            0 -> textAlpha = snapped
            1 -> labelAlpha = snapped
            2 -> {
                borderAlpha = snapped
                userZeroedBorderOpacity = (snapped < com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON)
                borderThickness = com.flowcut.app.engine.TextBorderMath.resolveThicknessOnOpacityChange(
                    currentThickness = borderThickness,
                    newAlpha = snapped
                )
            }
            3 -> shadowAlpha = snapped
        }
        notifyChange()
    }

    fun changeBorderThickness(newThickness: Float) {
        val snapped = com.flowcut.app.engine.TextBorderMath.normalizeFraction(newThickness)
        borderThickness = snapped
        borderAlpha = com.flowcut.app.engine.TextBorderMath.resolveAlphaOnThicknessChange(
            currentAlpha = borderAlpha,
            newThickness = snapped,
            userZeroedOpacity = userZeroedBorderOpacity
        )
        notifyChange()
    }

    val currentSelectedColor = when (activeTab) {
        0 -> textColor
        1 -> labelColor
        2 -> borderColor
        else -> shadowColor
    }
    val currentSelectedAlpha = when (activeTab) {
        0 -> textAlpha
        1 -> labelAlpha
        2 -> borderAlpha
        else -> shadowAlpha
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = onCancel,
        applyImePadding = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 10.dp, start = 12.dp, end = 12.dp)
        ) {
            // Compact Header Row (Close ✕ | Color Title | Done ✓)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
            ) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = "Color",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.Center)
                )

                IconButton(
                    onClick = {
                        focusManager.clearFocus()
                        onDone(
                            textColor, textAlpha,
                            labelColor, labelAlpha,
                            borderColor, borderAlpha, borderThickness,
                            shadowColor, shadowAlpha
                        )
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Compact 4 Mode Tabs (TEXT | LABEL | BORDER | SHADOW)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val borderVisible = com.flowcut.app.engine.TextBorderMath.isBorderVisible(borderAlpha, borderThickness)
                val tabs = listOf(
                    Triple("TEXT", textColor, textAlpha >= com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON),
                    Triple("LABEL", labelColor, labelAlpha >= com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON),
                    Triple("BORDER", borderColor, borderVisible),
                    Triple("SHADOW", shadowColor, shadowAlpha >= com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON)
                )
                tabs.forEachIndexed { index, (title, tabColor, isEffectActive) ->
                    val isTabSelected = activeTab == index
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .clickable {
                                focusManager.clearFocus()
                                activeTab = index
                            },
                        shape = FlowCutShapes.Control,
                        color = if (isTabSelected) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
                        border = BorderStroke(
                            width = if (isTabSelected) 1.5.dp else 0.75.dp,
                            color = if (isTabSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            if (isEffectActive) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(Color(tabColor or 0xFF000000.toInt()))
                                        .border(0.5.dp, Color.White.copy(alpha = 0.55f), CircleShape)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                            }
                            Text(
                                text = title,
                                color = if (isTabSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.72f),
                                fontSize = 11.sp,
                                fontWeight = if (isTabSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // RGB Mixer Body (fills available height cleanly with scroll fallback on small viewports)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Unified RGB Color Mixer with clickable Color Preview opening Top Color Palette
                FlowCutRgbColorControl(
                    colorArgb = currentSelectedColor,
                    onColorChange = { pickedArgb -> pickColor(pickedArgb) },
                    verticalSpacing = 10.dp
                )

                // Independent Border Thickness Slider (visible on BORDER tab)
                if (activeTab == 2) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Thickness",
                            color = Color.White.copy(alpha = 0.78f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.width(58.dp)
                        )
                        FlowCutSlider(
                            value = borderThickness,
                            onValueChange = { changeBorderThickness(it) },
                            valueRange = 0.0f..1.0f,
                            valueLabel = "${(borderThickness * 100).roundToInt()}%",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${(borderThickness * 100).roundToInt()}%",
                            color = PINK_RED_ACCENT,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(42.dp)
                        )
                    }
                }

                // Compact Inline Opacity Slider
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Opacity",
                        color = Color.White.copy(alpha = 0.78f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(58.dp)
                    )
                    FlowCutSlider(
                        value = currentSelectedAlpha,
                        onValueChange = { changeAlpha(it) },
                        valueRange = 0.0f..1.0f,
                        valueLabel = "${(currentSelectedAlpha * 100).roundToInt()}%",
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${(currentSelectedAlpha * 100).roundToInt()}%",
                        color = PINK_RED_ACCENT,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.End,
                        modifier = Modifier.width(42.dp)
                    )
                }
            }
        }
    }
}

// Shared RGB channel controls & top-screen Color Palette live in FlowCutColorPicker.kt.

/**
 * 2. TextFontSheet:
 * - Compact 4-column vertical grid where each font is rendered inside its own balanced box.
 * - Maximizes visible font count with tight spacing and zero unused bottom chrome.
 * - Includes compact (+ Add) custom .ttf/.otf font import action in the header.
 */
@Composable
fun TextFontSheet(
    initialFontName: String = "Roboto-Medium",
    initialCustomFontPath: String = "",
    customFonts: List<String> = emptyList(),
    onPickCustomFont: () -> Unit,
    onLiveChange: (fontName: String, customFontPath: String) -> Unit,
    onDone: (fontName: String, customFontPath: String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedFontName by remember { mutableStateOf(initialFontName) }
    var selectedCustomPath by remember { mutableStateOf(initialCustomFontPath) }

    LaunchedEffect(initialFontName, initialCustomFontPath) {
        selectedFontName = initialFontName
        selectedCustomPath = initialCustomFontPath
    }

    val builtInPresets = remember {
        listOf(
            FontPreset("Roboto-Medium", "Roboto", "Aa", android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)),
            FontPreset("Roboto-Black", "Heavy", "Aa", android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.NORMAL)),
            FontPreset("BEBAS", "Bebas", "AA", android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)),
            FontPreset("Condensed", "Narrow", "Aa", android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.NORMAL)),
            FontPreset("Aileron", "Aileron", "Aa", android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)),
            FontPreset("Roboto-Thin", "Thin", "Aa", android.graphics.Typeface.create("sans-serif-thin", android.graphics.Typeface.NORMAL)),
            FontPreset("Roboto-Italic", "Slant", "Aa", android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.ITALIC)),
            FontPreset("SmallCaps", "Caps", "Aa", android.graphics.Typeface.create("sans-serif-smallcaps", android.graphics.Typeface.NORMAL)),
            FontPreset("Serif-Bold", "Serif Bold", "Aa", android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD)),
            FontPreset("Serif-Classic", "Classic", "Aa", android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.NORMAL)),
            FontPreset("Serif-Italic", "Editorial", "Aa", android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.ITALIC)),
            FontPreset("PermanentMarker", "Marker", "Aa", android.graphics.Typeface.create("casual", android.graphics.Typeface.NORMAL)),
            FontPreset("Cursive", "Script", "Aa", android.graphics.Typeface.create("cursive", android.graphics.Typeface.NORMAL)),
            FontPreset("Monospace", "Mono", "Aa", android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.NORMAL)),
            FontPreset("Mono-Bold", "Code", "Aa", android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)),
            FontPreset("Slab-Mono", "Typewriter", "Aa", android.graphics.Typeface.create("serif-monospace", android.graphics.Typeface.NORMAL))
        )
    }

    val validCustomFonts = remember(customFonts) {
        customFonts.mapNotNull { path ->
            val file = File(path)
            if (file.exists()) path to file.nameWithoutExtension else null
        }
    }

    fun selectBuiltin(preset: FontPreset) {
        selectedFontName = preset.id
        selectedCustomPath = ""
        onLiveChange(preset.id, "")
    }

    fun selectCustom(path: String) {
        selectedFontName = "Custom"
        selectedCustomPath = path
        onLiveChange("Custom", path)
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = onCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp, start = 10.dp, end = 10.dp)
        ) {
            // Compact Header Row (Close ✕ | Font Title | + Import & Done ✓)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
            ) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = "Font",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.Center)
                )

                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Surface(
                        modifier = Modifier
                            .height(28.dp)
                            .clickable { onPickCustomFont() },
                        shape = FlowCutShapes.Control,
                        color = DARK_CARD_BG,
                        border = BorderStroke(0.75.dp, DARK_SURFACE_BORDER)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Import Font (.ttf, .otf)",
                                tint = PINK_RED_ACCENT,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "Import",
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    IconButton(
                        onClick = { onDone(selectedFontName, selectedCustomPath) },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Done",
                            tint = PINK_RED_ACCENT,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // 4-Column Vertical Grid filling the full available bottom sheet height
            LazyVerticalGrid(
                columns = GridCells.Fixed(4),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(
                    items = validCustomFonts,
                    key = { (path, _) -> "custom:$path" }
                ) { (customPath, fontName) ->
                    val isSelected = selectedCustomPath == customPath
                    val customTf = remember(customPath) {
                        try {
                            android.graphics.Typeface.createFromFile(File(customPath))
                        } catch (_: Exception) {
                            android.graphics.Typeface.DEFAULT
                        }
                    }

                    FontGridBox(
                        previewGlyph = "Aa",
                        displayName = fontName,
                        typeface = customTf,
                        isSelected = isSelected,
                        onClick = { selectCustom(customPath) }
                    )
                }

                items(
                    items = builtInPresets,
                    key = { preset -> "builtin:${preset.id}" }
                ) { preset ->
                    val isSelected = selectedFontName == preset.id && selectedCustomPath.isEmpty()

                    FontGridBox(
                        previewGlyph = preset.previewText,
                        displayName = preset.displayName,
                        typeface = preset.typeface,
                        isSelected = isSelected,
                        onClick = { selectBuiltin(preset) }
                    )
                }
            }
        }
    }
}

@Composable
private fun FontGridBox(
    previewGlyph: String,
    displayName: String,
    typeface: android.graphics.Typeface,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(62.dp)
            .clickable(onClick = onClick),
        shape = FlowCutShapes.Control,
        color = if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 0.75.dp,
            color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 4.dp, vertical = 4.dp)
        ) {
            if (isSelected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
                    tint = PINK_RED_ACCENT,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(12.dp)
                )
            }

            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = previewGlyph,
                    color = if (isSelected) PINK_RED_ACCENT else Color.White,
                    fontSize = 18.sp,
                    lineHeight = 20.sp,
                    fontFamily = FontFamily(typeface),
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = displayName,
                    color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.72f),
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * 3. TextAnimationSheet:
 * - Compact 4-column vertical grid layout matching TextFontSheet (zero horizontal scrolling).
 * - Compact IN | OUT | LOOP tab bar with active indicators.
 * - Balanced individual animation boxes with inline Duration slider for IN/OUT tabs.
 */
@Composable
fun TextAnimationSheet(
    initialAnimInType: Int = 0,
    initialAnimInDurationUs: Long = 500_000L,
    initialAnimOutType: Int = 0,
    initialAnimOutDurationUs: Long = 500_000L,
    initialAnimLoopType: Int = 0,
    onLiveChange: (inType: Int, inDurationUs: Long, outType: Int, outDurationUs: Long, loopType: Int) -> Unit,
    onDone: (inType: Int, inDurationUs: Long, outType: Int, outDurationUs: Long, loopType: Int) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var animInType by remember { mutableIntStateOf(initialAnimInType) }
    var animInDurationUs by remember { mutableLongStateOf(initialAnimInDurationUs) }
    var animOutType by remember { mutableIntStateOf(initialAnimOutType) }
    var animOutDurationUs by remember { mutableLongStateOf(initialAnimOutDurationUs) }
    var animLoopType by remember { mutableIntStateOf(initialAnimLoopType) }
    var activeTab by remember { mutableIntStateOf(0) } // 0: IN, 1: OUT, 2: LOOP

    val inPresets = remember {
        listOf(
            AnimPreset(0, "None"),
            AnimPreset(1, "Fade In"),
            AnimPreset(2, "Zoom In"),
            AnimPreset(3, "Slide Up"),
            AnimPreset(4, "Slide Down"),
            AnimPreset(5, "Slide Left"),
            AnimPreset(6, "Slide Right"),
            AnimPreset(7, "Bounce In"),
            AnimPreset(8, "Spin In"),
            AnimPreset(9, "Pop In")
        )
    }

    val outPresets = remember {
        listOf(
            AnimPreset(0, "None"),
            AnimPreset(1, "Fade Out"),
            AnimPreset(2, "Zoom Out"),
            AnimPreset(3, "Slide Up"),
            AnimPreset(4, "Slide Down"),
            AnimPreset(5, "Slide Left"),
            AnimPreset(6, "Slide Right"),
            AnimPreset(7, "Spin Out")
        )
    }

    val loopPresets = remember {
        listOf(
            AnimPreset(0, "None"),
            AnimPreset(1, "Pulse"),
            AnimPreset(2, "Shake"),
            AnimPreset(3, "Float"),
            AnimPreset(4, "Spin"),
            AnimPreset(5, "Flash"),
            AnimPreset(6, "Rainbow")
        )
    }

    fun notifyChange() {
        onLiveChange(animInType, animInDurationUs, animOutType, animOutDurationUs, animLoopType)
    }

    val currentPresets = when (activeTab) {
        0 -> inPresets
        1 -> outPresets
        else -> loopPresets
    }
    val currentSelectedPresetId = when (activeTab) {
        0 -> animInType
        1 -> animOutType
        else -> animLoopType
    }
    val showDurationSlider = (activeTab == 0 && animInType > 0) || (activeTab == 1 && animOutType > 0)

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = onCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp, start = 10.dp, end = 10.dp)
        ) {
            // Compact Header Row (Close ✕ | Animation Title | Done ✓)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
            ) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = "Animation",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.Center)
                )

                IconButton(
                    onClick = {
                        onDone(animInType, animInDurationUs, animOutType, animOutDurationUs, animLoopType)
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Compact 3 Mode Tabs (IN | OUT | LOOP)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val tabs = listOf(
                    "IN" to (animInType > 0),
                    "OUT" to (animOutType > 0),
                    "LOOP" to (animLoopType > 0)
                )
                tabs.forEachIndexed { idx, (tabTitle, hasActiveAnim) ->
                    val isTabSelected = activeTab == idx
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .clickable { activeTab = idx },
                        shape = FlowCutShapes.Control,
                        color = if (isTabSelected) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
                        border = BorderStroke(
                            width = if (isTabSelected) 1.5.dp else 0.75.dp,
                            color = if (isTabSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        )
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            if (hasActiveAnim) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(PINK_RED_ACCENT)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                            }
                            Text(
                                text = tabTitle,
                                color = if (isTabSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.72f),
                                fontSize = 11.sp,
                                fontWeight = if (isTabSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 4-Column Vertical Grid of Animation Boxes (Zero Horizontal Scrolling)
            LazyVerticalGrid(
                columns = GridCells.Fixed(4),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(vertical = 1.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(
                    items = currentPresets,
                    key = { preset -> "anim:$activeTab:${preset.id}" }
                ) { preset ->
                    val isSelected = currentSelectedPresetId == preset.id
                    AnimationGridBox(
                        preset = preset,
                        isSelected = isSelected,
                        onClick = {
                            when (activeTab) {
                                0 -> animInType = preset.id
                                1 -> animOutType = preset.id
                                2 -> animLoopType = preset.id
                            }
                            notifyChange()
                        }
                    )
                }
            }

            // Compact Inline Duration Slider for active IN or OUT animations
            if (showDurationSlider) {
                val currentDurUs = if (activeTab == 0) animInDurationUs else animOutDurationUs
                val currentDurSec = currentDurUs / 1_000_000.0f

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Duration",
                        color = Color.White.copy(alpha = 0.78f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.width(52.dp)
                    )
                    FlowCutSlider(
                        value = currentDurSec,
                        onValueChange = { newSec ->
                            val newUs = (newSec * 1_000_000L).toLong()
                            if (activeTab == 0) {
                                animInDurationUs = newUs
                            } else {
                                animOutDurationUs = newUs
                            }
                            notifyChange()
                        },
                        valueRange = 0.1f..2.0f,
                        valueLabel = String.format(Locale.US, "%.1fs", currentDurSec),
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = String.format(Locale.US, "%.1fs", currentDurSec),
                        color = PINK_RED_ACCENT,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.End,
                        modifier = Modifier.width(34.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun AnimationGridBox(
    preset: AnimPreset,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clickable(onClick = onClick),
        shape = FlowCutShapes.Control,
        color = if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 0.75.dp,
            color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(6.dp)
        ) {
            if (isSelected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
                    tint = PINK_RED_ACCENT,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(13.dp)
                )
            }

            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                if (preset.id == 0) {
                    Icon(
                        imageVector = Icons.Default.Block,
                        contentDescription = "None",
                        tint = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.65f),
                        modifier = Modifier.size(24.dp)
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = "ABC",
                            color = if (isSelected) PINK_RED_ACCENT else Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = preset.name,
                    color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.82f),
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * 4. TextAdjustSheet:
 * - Compact edge-to-edge layout matching Font, Color, and Animation sheets.
 * - Top: Text Alignment options (Left, Center, Right) + 3 sliders in order (Line, Character, Opacity).
 * - Bottom: 4 Formatting toggle buttons — Bold (B), Italic (I), Underline (U), Uppercase (AA).
 */
@Composable
fun TextAdjustSheet(
    initialTextAlign: Int = 1,
    initialLetterSpacing: Float = 0.0f,
    initialLineSpacing: Float = 1.0f,
    initialTextAlpha: Float = 1.0f,
    initialIsBold: Boolean = false,
    initialIsItalic: Boolean = false,
    initialIsUnderline: Boolean = false,
    initialIsUppercase: Boolean = false,
    onLiveChange: (
        align: Int, letterSpacing: Float, lineSpacing: Float, textAlpha: Float,
        isBold: Boolean, isItalic: Boolean, isUnderline: Boolean, isUppercase: Boolean
    ) -> Unit,
    onDone: (
        align: Int, letterSpacing: Float, lineSpacing: Float, textAlpha: Float,
        isBold: Boolean, isItalic: Boolean, isUnderline: Boolean, isUppercase: Boolean
    ) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var textAlign by remember { mutableIntStateOf(initialTextAlign) }
    var letterSpacing by remember { mutableFloatStateOf(initialLetterSpacing) }
    var lineSpacing by remember { mutableFloatStateOf(initialLineSpacing) }
    var textAlpha by remember { mutableFloatStateOf(initialTextAlpha) }
    var isBold by remember { mutableStateOf(initialIsBold) }
    var isItalic by remember { mutableStateOf(initialIsItalic) }
    var isUnderline by remember { mutableStateOf(initialIsUnderline) }
    var isUppercase by remember { mutableStateOf(initialIsUppercase) }

    fun notifyChange() {
        onLiveChange(textAlign, letterSpacing, lineSpacing, textAlpha, isBold, isItalic, isUnderline, isUppercase)
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = onCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 10.dp, start = 12.dp, end = 12.dp)
        ) {
            // Compact Header Row (Close ✕ | Adjust Title | Done ✓)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
            ) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = "Adjust",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.Center)
                )

                IconButton(
                    onClick = {
                        onDone(textAlign, letterSpacing, lineSpacing, textAlpha, isBold, isItalic, isUnderline, isUppercase)
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Top Section: Text Alignment (Left, Center, Right) + 3 Sliders (Line, Character, Opacity)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Alignment Options Row (Left | Center | Right)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val aligns = listOf(
                        Triple(0, "Left", Icons.AutoMirrored.Filled.FormatAlignLeft),
                        Triple(1, "Center", Icons.Default.FormatAlignCenter),
                        Triple(2, "Right", Icons.AutoMirrored.Filled.FormatAlignRight)
                    )
                    aligns.forEach { (alignVal, alignLabel, icon) ->
                        val isSelected = textAlign == alignVal
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .clickable {
                                    textAlign = alignVal
                                    notifyChange()
                                },
                            shape = FlowCutShapes.Control,
                            color = if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
                            border = BorderStroke(
                                width = if (isSelected) 1.5.dp else 0.75.dp,
                                color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                            )
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = alignLabel,
                                    tint = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.78f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = alignLabel,
                                    color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.78f),
                                    fontSize = 11.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // 1. Line Slider
                AdjustInlineSliderRow(
                    label = "Line",
                    value = lineSpacing,
                    valueRange = 0.55f..2.80f,
                    valueText = String.format(Locale.US, "%.1fx", lineSpacing),
                    onValueChange = {
                        lineSpacing = it
                        notifyChange()
                    }
                )

                // 2. Character Slider
                AdjustInlineSliderRow(
                    label = "Character",
                    value = letterSpacing,
                    valueRange = -0.08f..1.40f,
                    valueText = "${(letterSpacing * 100).roundToInt()}%",
                    onValueChange = {
                        letterSpacing = it
                        notifyChange()
                    }
                )

                // 3. Opacity Slider
                AdjustInlineSliderRow(
                    label = "Opacity",
                    value = textAlpha,
                    valueRange = 0.0f..1.0f,
                    valueText = "${(textAlpha * 100).roundToInt()}%",
                    onValueChange = {
                        textAlpha = it
                        notifyChange()
                    }
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Bottom Section: 4 Formatting Buttons — Bold (B), Italic (I), Underline (U), Uppercase (AA)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val toggles = listOf(
                    Triple("B", "Bold", isBold),
                    Triple("I", "Italic", isItalic),
                    Triple("U", "Underline", isUnderline),
                    Triple("AA", "Uppercase", isUppercase)
                )
                toggles.forEachIndexed { idx, (symbol, caption, active) ->
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .clickable {
                                when (idx) {
                                    0 -> isBold = !isBold
                                    1 -> isItalic = !isItalic
                                    2 -> isUnderline = !isUnderline
                                    3 -> isUppercase = !isUppercase
                                }
                                notifyChange()
                            },
                        shape = FlowCutShapes.Control,
                        color = if (active) PINK_RED_ACCENT.copy(alpha = 0.16f) else DARK_CARD_BG,
                        border = BorderStroke(
                            width = if (active) 1.5.dp else 0.75.dp,
                            color = if (active) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                        )
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = symbol,
                                color = if (active) PINK_RED_ACCENT else Color.White,
                                fontSize = if (idx == 3) 14.sp else 15.sp,
                                lineHeight = 17.sp,
                                fontWeight = if (active || idx == 0 || idx == 3) FontWeight.Bold else FontWeight.SemiBold,
                                fontStyle = if (idx == 1) FontStyle.Italic else FontStyle.Normal,
                                textDecoration = if (idx == 2) TextDecoration.Underline else TextDecoration.None
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = caption,
                                color = if (active) PINK_RED_ACCENT else Color.White.copy(alpha = 0.65f),
                                fontSize = 9.sp,
                                lineHeight = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdjustInlineSliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.82f),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(62.dp)
        )
        FlowCutSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            valueLabel = valueText,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = valueText,
            color = PINK_RED_ACCENT,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(40.dp)
        )
    }
}

// ---------------------------------------------------------------------------
// Phase 4: Pro Color Filters & GPU Visual Effects Suite
// ---------------------------------------------------------------------------

data class FilterPresetInfo(
    val id: Int,
    val name: String,
    val gradient: Brush
)

val FILTER_PRESETS = listOf(
    FilterPresetInfo(0, "None", Brush.verticalGradient(listOf(Color(0xFF2C2C2E), Color(0xFF1C1C1E)))),
    FilterPresetInfo(1, "Vivid", Brush.verticalGradient(listOf(Color(0xFFFF334B), Color(0xFF007AFF)))),
    FilterPresetInfo(2, "Warm", Brush.verticalGradient(listOf(Color(0xFFFF9500), Color(0xFFFFCC00)))),
    FilterPresetInfo(3, "Cool", Brush.verticalGradient(listOf(Color(0xFF00C6FF), Color(0xFF0072FF)))),
    FilterPresetInfo(4, "Teal & Orange", Brush.horizontalGradient(listOf(Color(0xFF008080), Color(0xFFFF8C00)))),
    FilterPresetInfo(5, "Vintage", Brush.verticalGradient(listOf(Color(0xFF8B5A2B), Color(0xFFD2B48C)))),
    FilterPresetInfo(6, "Noir B&W", Brush.verticalGradient(listOf(Color(0xFF000000), Color(0xFFFFFFFF)))),
    FilterPresetInfo(7, "Matte Fade", Brush.verticalGradient(listOf(Color(0xFF4A5568), Color(0xFFCBD5E0)))),
    FilterPresetInfo(8, "Cyberpunk", Brush.horizontalGradient(listOf(Color(0xFFFF007F), Color(0xFF00F0FF)))),
    FilterPresetInfo(9, "Golden Hour", Brush.verticalGradient(listOf(Color(0xFFFF7E00), Color(0xFFFFD700)))),
    FilterPresetInfo(10, "Dramatic", Brush.verticalGradient(listOf(Color(0xFF14171A), Color(0xFF657786)))),
    FilterPresetInfo(11, "Pastel", Brush.horizontalGradient(listOf(Color(0xFFFBCFE8), Color(0xFFA7F3D0))))
)

data class EffectPresetInfo(
    val id: Int,
    val name: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val gradient: Brush,
    val iconTint: Color = Color.White
)

val EFFECT_PRESETS = listOf(
    EffectPresetInfo(0, "None", Icons.Default.Block, Brush.verticalGradient(listOf(Color(0xFF2C2C2E), Color(0xFF1C1C1E))), Color(0xFF8E8E93)),
    EffectPresetInfo(1, "RGB Split", Icons.Default.InvertColors, Brush.horizontalGradient(listOf(Color(0xFFFF0055), Color(0xFF00EEFF)))),
    EffectPresetInfo(2, "Vignette", Icons.Default.PanoramaFishEye, Brush.radialGradient(listOf(Color(0xFF444444), Color(0xFF000000)))),
    EffectPresetInfo(3, "VHS", Icons.Default.GraphicEq, Brush.verticalGradient(listOf(Color(0xFF5E2BFF), Color(0xFF00F5D4)))),
    EffectPresetInfo(4, "Pulse", Icons.Default.Favorite, Brush.verticalGradient(listOf(Color(0xFFFF0055), Color(0xFFFF5252)))),
    EffectPresetInfo(5, "Shake", Icons.Default.Vibration, Brush.verticalGradient(listOf(Color(0xFFFF9100), Color(0xFFFFD600)))),
    EffectPresetInfo(6, "Flash", Icons.Default.FlashOn, Brush.verticalGradient(listOf(Color(0xFFFFEA00), Color(0xFFFFFFFF))), Color.Black),
    EffectPresetInfo(7, "Glow", Icons.Default.Lightbulb, Brush.verticalGradient(listOf(Color(0xFF9D4EDD), Color(0xFFFF70A6)))),
    EffectPresetInfo(8, "Pixelate", Icons.Default.GridOn, Brush.verticalGradient(listOf(Color(0xFF06D6A0), Color(0xFF118AB2))))
)

/**
 * Dedicated FilterSheet anchored cleanly at Alignment.BottomCenter matching our dark + #FF2D55 theme.
 * Features a top row with "Intensity" label + pink slider (0% to 100%, default 80%), "Apply to All" button,
 * Cancel (✕), and Done (✓), plus a scrollable row of 12 Filter Cards (68.dp x 84.dp) with color-graded preview swatches.
 */
@Composable
fun FilterSheet(
    targetClipIndex: Int,
    snapshotHolder: SnapshotHolder,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    getClipFilterState: (clipId: String) -> ClipFilterState,
    onCommitSingleFilter: (clipIndex: Int, presetId: Int, intensity: Float) -> Unit,
    onCommitApplyAllFilter: (presetId: Int, intensity: Float) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentSnapshot = snapshotHolder.current
    val clip = currentSnapshot.project.clips.getOrNull(targetClipIndex)
    if (clip == null) {
        LaunchedEffect(targetClipIndex) {
            onDismiss()
        }
        return
    }

    val originalClipFilter = remember(clip.id) { getClipFilterState(clip.id) }
    val originalAllStates = remember {
        currentSnapshot.project.clips.associate { it.id to getClipFilterState(it.id) }
    }

    var selectedPresetId by remember(clip.id) { mutableIntStateOf(originalClipFilter.filterPresetId) }
    var currentIntensity by remember(clip.id) {
        mutableFloatStateOf(if (originalClipFilter.filterIntensity in 0.01f..1.0f) originalClipFilter.filterIntensity else 0.80f)
    }
    var isCommitted by remember { mutableStateOf(false) }

    fun applyLive(presetId: Int, intensity: Float) {
        for ((id, orig) in originalAllStates) {
            if (id == clip.id) {
                PreviewRenderer.setClipFilter(id, presetId, intensity)
            } else {
                PreviewRenderer.setClipFilter(id, orig.filterPresetId, orig.filterIntensity)
            }
        }
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            PreviewRenderer.clearLiveFilterOverride()
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        PreviewRenderer.clearLiveFilterOverride()
        onCommitSingleFilter(targetClipIndex, selectedPresetId, currentIntensity)
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                PreviewRenderer.clearLiveFilterOverride()
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    val activePresetName = FilterSheetUiSpec.resolveFilterPresetName(selectedPresetId)

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp)
        ) {
            // Compact Top Actions Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Filters",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $activePresetName",
                        color = if (selectedPresetId > 0) PINK_RED_ACCENT else Color(0xFF8E8E93),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = handleDone,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 4-Column Grid of Uniform Square Filter Boxes
            LazyVerticalGrid(
                columns = GridCells.Fixed(FilterSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(
                    items = FILTER_PRESETS,
                    key = { it.id }
                ) { preset ->
                    FilterSquareGridCard(
                        preset = preset,
                        isSelected = preset.id == selectedPresetId,
                        onClick = {
                            selectedPresetId = preset.id
                            applyLive(preset.id, currentIntensity)
                        }
                    )
                }
            }
        }
    }
}

/**
 * Dedicated EffectSheet anchored cleanly at Alignment.BottomCenter matching our dark + #FF2D55 theme.
 * Features a top row with "Intensity" label + pink slider (0% to 100%, default 70%), Cancel (✕), and Done (✓),
 * plus a scrollable row of 8 Visual Effect Cards (None + 8 effects = 9 cards, 68.dp x 84.dp) with expressive icons and colored preview badges.
 */
@Composable
fun EffectSheet(
    targetClipIndex: Int,
    snapshotHolder: SnapshotHolder,
    previewRenderer: PreviewRenderer,
    onWakeFrameDriver: () -> Unit = {},
    getClipFilterState: (clipId: String) -> ClipFilterState,
    onCommitSingleEffect: (clipIndex: Int, presetId: Int, intensity: Float) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentSnapshot = snapshotHolder.current
    val clip = currentSnapshot.project.clips.getOrNull(targetClipIndex)
    if (clip == null) {
        LaunchedEffect(targetClipIndex) {
            onDismiss()
        }
        return
    }

    val originalClipFilter = remember(clip.id) { getClipFilterState(clip.id) }
    var selectedPresetId by remember(clip.id) { mutableIntStateOf(originalClipFilter.effectPresetId) }
    var currentIntensity by remember(clip.id) {
        mutableFloatStateOf(if (originalClipFilter.effectIntensity in 0.01f..1.0f) originalClipFilter.effectIntensity else 0.70f)
    }
    var isCommitted by remember { mutableStateOf(false) }

    fun applyLive(presetId: Int, intensity: Float) {
        PreviewRenderer.setClipEffect(clip.id, presetId, intensity)
        previewRenderer.requestRender()
        onWakeFrameDriver()
    }

    val handleClose = {
        if (!isCommitted) {
            PreviewRenderer.clearLiveFilterOverride(clip.id)
            previewRenderer.requestRender()
            onWakeFrameDriver()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        PreviewRenderer.clearLiveFilterOverride(clip.id)
        onCommitSingleEffect(targetClipIndex, selectedPresetId, currentIntensity)
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                PreviewRenderer.clearLiveFilterOverride(clip.id)
                previewRenderer.requestRender()
                onWakeFrameDriver()
            }
        }
    }

    val activePresetName = FilterSheetUiSpec.resolveEffectPresetName(selectedPresetId)

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = handleClose,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp)
        ) {
            // Compact Top Actions Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = handleClose,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Effects",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $activePresetName",
                        color = if (selectedPresetId > 0) PINK_RED_ACCENT else Color(0xFF8E8E93),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = handleDone,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 4-Column Grid of Uniform Square Effect Boxes
            LazyVerticalGrid(
                columns = GridCells.Fixed(FilterSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(
                    items = EFFECT_PRESETS,
                    key = { it.id }
                ) { preset ->
                    EffectSquareGridCard(
                        preset = preset,
                        isSelected = preset.id == selectedPresetId,
                        onClick = {
                            selectedPresetId = preset.id
                            applyLive(preset.id, currentIntensity)
                        }
                    )
                }
            }
        }
    }
}

/**
 * Dedicated PIP Mask BottomSheet with live preview and zero heap allocations on render loop.
 * Supported Shapes:
 * 0: None, 1: Circle, 2: Rect (Rounded Rect), 3: Heart, 4: Star, 5: Linear Split, 6: Mirror Band
 */
@Composable
fun PipMaskSheet(
    initialMaskType: Int,
    initialMaskFeather: Float,
    initialMaskInvert: Boolean,
    onLiveChange: (maskType: Int, feather: Float, invert: Boolean) -> Unit,
    onDone: (maskType: Int, feather: Float, invert: Boolean) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedMaskType by remember { mutableIntStateOf(initialMaskType) }
    var feather by remember { mutableFloatStateOf(initialMaskFeather.coerceIn(0.0f, 0.5f)) }
    var invert by remember { mutableStateOf(initialMaskInvert) }

    fun notifyChange() {
        onLiveChange(selectedMaskType, feather, invert)
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = onCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            // Header Row: Cancel (✕), "Mask", Invert chip, Done (✓)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel", tint = Color.White)
                }
                Text(
                    text = "Mask",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                // Invert toggle chip
                Box(
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .background(if (invert) PINK_RED_ACCENT else DARK_CARD_BG)
                        .border(BorderStroke(1.dp, if (invert) PINK_RED_ACCENT else DARK_SURFACE_BORDER), FlowCutShapes.Control)
                        .clickable {
                            invert = !invert
                            notifyChange()
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Invert",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                IconButton(
                    onClick = { onDone(selectedMaskType, feather, invert) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(Icons.Default.Check, contentDescription = "Done", tint = PINK_RED_ACCENT)
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center
            ) {

                    // Feather Slider Row
                    if (selectedMaskType > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Feather",
                                color = Color.White.copy(alpha = 0.8f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.width(60.dp)
                            )
                            FlowCutSlider(
                                value = feather / 0.5f,
                                onValueChange = { norm ->
                                    feather = norm * 0.5f
                                    notifyChange()
                                },
                                valueRange = 0f..1f,
                                valueLabel = "${(feather / 0.5f * 100f).roundToInt()}",
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "${(feather / 0.5f * 100f).roundToInt()}%",
                                color = PINK_RED_ACCENT,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.width(42.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                    }

                    // 7 Shape Cards Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val maskShapes = listOf(
                            Triple(0, "None", Icons.Default.Block),
                            Triple(1, "Circle", Icons.Default.Circle),
                            Triple(2, "Rect", Icons.Default.CropSquare),
                            Triple(3, "Heart", Icons.Default.Favorite),
                            Triple(4, "Star", Icons.Default.Star),
                            Triple(5, "Linear", Icons.Default.Splitscreen),
                            Triple(6, "Mirror", Icons.Default.ViewAgenda)
                        )
                        for ((typeId, label, icon) in maskShapes) {
                            val isSelected = selectedMaskType == typeId
                            Column(
                                modifier = Modifier
                                    .size(width = 64.dp, height = 76.dp)
                                    .clip(FlowCutShapes.Control)
                                    .border(
                                        BorderStroke(
                                            if (isSelected) 2.dp else 0.5.dp,
                                            if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER
                                        ),
                                        FlowCutShapes.Control
                                    )
                                    .background(DARK_CARD_BG)
                                    .clickable {
                                        selectedMaskType = typeId
                                        notifyChange()
                                    }
                                    .padding(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.SpaceBetween
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(42.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.2f) else Color(0xFF202022)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = label,
                                        tint = if (isSelected) PINK_RED_ACCENT else Color.White,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Text(
                                    text = label,
                                    color = if (isSelected) PINK_RED_ACCENT else Color.White,
                                    fontSize = 10.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
            }
        }
    }
}

/**
 * Dedicated PIP Crop BottomSheet with aspect ratio presets and 4 normalized edge trim sliders.
 * UV bounds: [cropLeft..cropRight, cropTop..cropBottom]
 */
@Composable
fun PipCropSheet(
    initialCropLeft: Float,
    initialCropTop: Float,
    initialCropRight: Float,
    initialCropBottom: Float,
    intrinsicWidth: Int = 1080,
    intrinsicHeight: Int = 1920,
    rotation: Int = 0,
    onLiveChange: (left: Float, top: Float, right: Float, bottom: Float) -> Unit,
    onDone: (left: Float, top: Float, right: Float, bottom: Float) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val minSpan = 0.08f
    var cropLeft by remember { mutableFloatStateOf(initialCropLeft.coerceIn(0f, 0.92f)) }
    var cropTop by remember { mutableFloatStateOf(initialCropTop.coerceIn(0f, 0.92f)) }
    var cropRight by remember { mutableFloatStateOf(initialCropRight.coerceIn((cropLeft + minSpan).coerceAtMost(1f), 1f)) }
    var cropBottom by remember { mutableFloatStateOf(initialCropBottom.coerceIn((cropTop + minSpan).coerceAtMost(1f), 1f)) }

    fun notifyChange() {
        onLiveChange(cropLeft, cropTop, cropRight, cropBottom)
    }

    fun applyPreset(targetAspect: Float?) {
        if (targetAspect == null) {
            // Reset to full
            cropLeft = 0.0f
            cropTop = 0.0f
            cropRight = 1.0f
            cropBottom = 1.0f
            notifyChange()
            return
        }
        val isRotSwapped = (rotation == 90 || rotation == 270)
        val rawW = if (intrinsicWidth > 0) intrinsicWidth.toFloat() else 1080f
        val rawH = if (intrinsicHeight > 0) intrinsicHeight.toFloat() else 1920f
        val mediaW = if (isRotSwapped) rawH else rawW
        val mediaH = if (isRotSwapped) rawW else rawH
        val mediaAspect = mediaW / mediaH

        if (mediaAspect > targetAspect) {
            // Media is wider than target aspect: crop left and right
            val effectiveW = targetAspect / mediaAspect
            val margin = ((1.0f - effectiveW) / 2.0f).coerceIn(0f, 0.45f)
            if (isRotSwapped) {
                cropTop = margin
                cropBottom = 1.0f - margin
                cropLeft = 0.0f
                cropRight = 1.0f
            } else {
                cropLeft = margin
                cropRight = 1.0f - margin
                cropTop = 0.0f
                cropBottom = 1.0f
            }
        } else {
            // Media is taller than target aspect: crop top and bottom
            val effectiveH = mediaAspect / targetAspect
            val margin = ((1.0f - effectiveH) / 2.0f).coerceIn(0f, 0.45f)
            if (isRotSwapped) {
                cropLeft = margin
                cropRight = 1.0f - margin
                cropTop = 0.0f
                cropBottom = 1.0f
            } else {
                cropLeft = 0.0f
                cropRight = 1.0f
                cropTop = margin
                cropBottom = 1.0f - margin
            }
        }
        notifyChange()
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            // Header Row: Cancel (✕), "Crop", Reset chip, Done (✓)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel", tint = Color.White)
                }
                Text(
                    text = "Crop",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Box(
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .background(DARK_CARD_BG)
                        .border(BorderStroke(1.dp, DARK_SURFACE_BORDER), FlowCutShapes.Control)
                        .clickable { applyPreset(null) }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Reset",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                IconButton(
                    onClick = { onDone(cropLeft, cropTop, cropRight, cropBottom) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(Icons.Default.Check, contentDescription = "Done", tint = PINK_RED_ACCENT)
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {

                    // Preset Buttons Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val presets = listOf(
                            "Free" to null,
                            "1:1" to 1.0f,
                            "9:16" to (9f / 16f),
                            "16:9" to (16f / 9f),
                            "4:5" to (4f / 5f),
                            "3:4" to (3f / 4f)
                        )
                        for ((label, aspectVal) in presets) {
                            Box(
                                modifier = Modifier
                                    .clip(FlowCutShapes.Control)
                                    .background(DARK_CARD_BG)
                                    .border(BorderStroke(1.dp, DARK_SURFACE_BORDER), FlowCutShapes.Control)
                                    .clickable { applyPreset(aspectVal) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // 4 Sliders (Left, Top, Right, Bottom)
                    // Left Trim
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Left", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.width(48.dp))
                        FlowCutSlider(
                            value = cropLeft,
                            onValueChange = { v ->
                                cropLeft = v.coerceIn(0f, (cropRight - minSpan).coerceAtLeast(0f))
                                notifyChange()
                            },
                            valueRange = 0f..0.92f,
                            valueLabel = "${(cropLeft * 100f).roundToInt()}",
                            modifier = Modifier.weight(1f)
                        )
                        Text("${(cropLeft * 100f).roundToInt()}%", color = PINK_RED_ACCENT, fontSize = 11.sp, modifier = Modifier.width(36.dp))
                    }

                    // Top Trim
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Top", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.width(48.dp))
                        FlowCutSlider(
                            value = cropTop,
                            onValueChange = { v ->
                                cropTop = v.coerceIn(0f, (cropBottom - minSpan).coerceAtLeast(0f))
                                notifyChange()
                            },
                            valueRange = 0f..0.92f,
                            valueLabel = "${(cropTop * 100f).roundToInt()}",
                            modifier = Modifier.weight(1f)
                        )
                        Text("${(cropTop * 100f).roundToInt()}%", color = PINK_RED_ACCENT, fontSize = 11.sp, modifier = Modifier.width(36.dp))
                    }

                    // Right Trim
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Right", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.width(48.dp))
                        FlowCutSlider(
                            value = 1.0f - cropRight,
                            onValueChange = { trim ->
                                cropRight = (1.0f - trim).coerceIn((cropLeft + minSpan).coerceAtMost(1f), 1f)
                                notifyChange()
                            },
                            valueRange = 0f..0.92f,
                            valueLabel = "${((1.0f - cropRight) * 100f).roundToInt()}",
                            modifier = Modifier.weight(1f)
                        )
                        Text("${((1.0f - cropRight) * 100f).roundToInt()}%", color = PINK_RED_ACCENT, fontSize = 11.sp, modifier = Modifier.width(36.dp))
                    }

                    // Bottom Trim
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Bottom", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.width(48.dp))
                        FlowCutSlider(
                            value = 1.0f - cropBottom,
                            onValueChange = { trim ->
                                cropBottom = (1.0f - trim).coerceIn((cropTop + minSpan).coerceAtMost(1f), 1f)
                                notifyChange()
                            },
                            valueRange = 0f..0.92f,
                            valueLabel = "${((1.0f - cropBottom) * 100f).roundToInt()}",
                            modifier = Modifier.weight(1f)
                        )
                        Text("${((1.0f - cropBottom) * 100f).roundToInt()}%", color = PINK_RED_ACCENT, fontSize = 11.sp, modifier = Modifier.width(36.dp))
                    }
            }
        }
    }
}

/**
 * Dedicated PIP Cutout / Chroma Key BottomSheet.
 * Supports color selection swatches (Green, Blue, Black, White, Red, Yellow, Cyan, Magenta),
 * threshold intensity, and edge smoothing blend.
 */
@Composable
fun PipCutoutSheet(
    initialChromaEnabled: Boolean,
    initialChromaColorArgb: Int,
    initialChromaThreshold: Float,
    initialChromaBlend: Float,
    onLiveChange: (enabled: Boolean, colorArgb: Int, threshold: Float, blend: Float) -> Unit,
    onDone: (enabled: Boolean, colorArgb: Int, threshold: Float, blend: Float) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var chromaEnabled by remember { mutableStateOf(initialChromaEnabled) }
    var selectedColorArgb by remember { mutableIntStateOf(initialChromaColorArgb) }
    var threshold by remember { mutableFloatStateOf(initialChromaThreshold.coerceIn(0.0f, 0.8f)) }
    var blend by remember { mutableFloatStateOf(initialChromaBlend.coerceIn(0.01f, 0.4f)) }

    fun notifyChange() {
        onLiveChange(chromaEnabled, selectedColorArgb, threshold, blend)
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        applyImePadding = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            // Header Row: Cancel (✕), "Cutout / Chroma", Switch chip, Done (✓)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel", tint = Color.White)
                }
                Text(
                    text = "Cutout / Chroma",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Box(
                    modifier = Modifier
                        .clip(FlowCutShapes.Control)
                        .background(if (chromaEnabled) PINK_RED_ACCENT else DARK_CARD_BG)
                        .border(BorderStroke(1.dp, if (chromaEnabled) PINK_RED_ACCENT else DARK_SURFACE_BORDER), FlowCutShapes.Control)
                        .clickable {
                            chromaEnabled = !chromaEnabled
                            notifyChange()
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (chromaEnabled) "Active" else "Disabled",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                IconButton(
                    onClick = { onDone(chromaEnabled, selectedColorArgb, threshold, blend) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(Icons.Default.Check, contentDescription = "Done", tint = PINK_RED_ACCENT)
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {

                    // Unified RGB Color Control + Top Color Palette (matches Text Color Design)
                    FlowCutRgbColorControl(
                        colorArgb = selectedColorArgb,
                        onColorChange = { nextArgb ->
                            selectedColorArgb = nextArgb
                            if (!chromaEnabled) chromaEnabled = true
                            notifyChange()
                        },
                        verticalSpacing = 8.dp
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    // Intensity Slider (Threshold: 0.0f..0.8f)
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Intensity",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(68.dp)
                        )
                        FlowCutSlider(
                            value = threshold / 0.8f,
                            onValueChange = { norm ->
                                threshold = norm * 0.8f
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = "${(threshold / 0.8f * 100f).roundToInt()}",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${(threshold / 0.8f * 100f).roundToInt()}%",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(42.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // Edge Feather Slider (Blend: 0.01f..0.4f)
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Feather",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(68.dp)
                        )
                        FlowCutSlider(
                            value = (blend - 0.01f) / 0.39f,
                            onValueChange = { norm ->
                                blend = 0.01f + norm * 0.39f
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = "${((blend - 0.01f) / 0.39f * 100f).roundToInt()}",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${((blend - 0.01f) / 0.39f * 100f).roundToInt()}%",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(42.dp)
                        )
                    }
            }
        }
    }
}

/**
 * Compact Overlay Adjust Sheet with 4 pink/red sliders (Opacity, Brightness, Contrast, Saturation)
 * and a Reset button, matching Phase 8 VideoGuru Spec.
 */
@Composable
fun OverlayAdjustSheet(
    initialOpacity: Float = 1.0f,
    initialBrightness: Float = 0.0f,
    initialContrast: Float = 1.0f,
    initialSaturation: Float = 1.0f,
    initialClarity: Float = 0.0f,
    initialUhd: Float = 0.0f,
    onLiveChange: (opacity: Float, brightness: Float, contrast: Float, saturation: Float, clarity: Float, uhd: Float) -> Unit,
    onDone: (opacity: Float, brightness: Float, contrast: Float, saturation: Float, clarity: Float, uhd: Float) -> Unit,
    onCancel: () -> Unit,
    sheetSize: EditorSheetSize = EditorSheetSize.LARGE,
    modifier: Modifier = Modifier
) {
    var opacity by remember { mutableFloatStateOf(initialOpacity.coerceIn(0.0f, 1.0f)) }
    var brightness by remember { mutableFloatStateOf(initialBrightness.coerceIn(-0.5f, 0.5f)) }
    var contrast by remember { mutableFloatStateOf(initialContrast.coerceIn(0.5f, 1.8f)) }
    var saturation by remember { mutableFloatStateOf(initialSaturation.coerceIn(0.0f, 2.0f)) }
    var clarity by remember { mutableFloatStateOf(initialClarity.coerceIn(-1.0f, 1.0f)) }
    var uhd by remember { mutableFloatStateOf(initialUhd.coerceIn(0.0f, 1.0f)) }

    fun notifyChange() {
        onLiveChange(opacity, brightness, contrast, saturation, clarity, uhd)
    }

    fun resetAll() {
        opacity = 1.0f
        brightness = 0.0f
        contrast = 1.0f
        saturation = 1.0f
        clarity = 0.0f
        uhd = 0.0f
        notifyChange()
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = sheetSize,
        onDismiss = onCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            // Header Row: Cancel (✕), "Adjust Overlay", Reset Pill, Done (✓)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel", tint = Color.White)
                }

                Text(
                    text = "Adjust Overlay",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .clip(FlowCutShapes.Control)
                            .background(DARK_CARD_BG)
                            .clickable { resetAll() }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = "Reset",
                            color = PINK_RED_ACCENT,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(
                        onClick = { onDone(opacity, brightness, contrast, saturation, clarity, uhd) },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(Icons.Default.Check, contentDescription = "Done", tint = PINK_RED_ACCENT)
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {

                    // 1. Opacity Slider (0.0f..1.0f)
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Opacity",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(76.dp)
                        )
                        FlowCutSlider(
                            value = opacity,
                            onValueChange = {
                                opacity = it
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = "${(opacity * 100f).roundToInt()}",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${(opacity * 100f).roundToInt()}%",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(44.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // 2. Brightness Slider (-0.5f..0.5f, norm 0f..1f)
                    val bDisplay = (brightness * 100f).roundToInt()
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Brightness",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(76.dp)
                        )
                        FlowCutSlider(
                            value = (brightness + 0.5f),
                            onValueChange = { norm ->
                                brightness = norm - 0.5f
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = if (bDisplay > 0) "+$bDisplay" else "$bDisplay",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (bDisplay > 0) "+$bDisplay%" else "$bDisplay%",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(44.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // 3. Contrast Slider (0.5f..1.8f, norm 0f..1f)
                    val cDisplay = ((contrast - 1.0f) * 100f).roundToInt()
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Contrast",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(76.dp)
                        )
                        FlowCutSlider(
                            value = (contrast - 0.5f) / 1.3f,
                            onValueChange = { norm ->
                                contrast = 0.5f + norm * 1.3f
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = if (cDisplay > 0) "+$cDisplay" else "$cDisplay",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (cDisplay > 0) "+$cDisplay%" else "$cDisplay%",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(44.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // 4. Saturation Slider (0.0f..2.0f, norm 0f..1f)
                    val sDisplay = ((saturation - 1.0f) * 100f).roundToInt()
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Saturation",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(76.dp)
                        )
                        FlowCutSlider(
                            value = saturation / 2.0f,
                            onValueChange = { norm ->
                                saturation = norm * 2.0f
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = if (sDisplay > 0) "+$sDisplay" else "$sDisplay",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (sDisplay > 0) "+$sDisplay%" else "$sDisplay%",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(44.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // 5. Clarity Slider (-1.0f..1.0f, display -50..+50)
                    val clDisplay = (clarity * 50f).roundToInt()
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Clarity",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(76.dp)
                        )
                        FlowCutSlider(
                            value = (clarity + 1.0f) * 0.5f,
                            onValueChange = { norm ->
                                clarity = (norm * 2.0f - 1.0f).coerceIn(-1.0f, 1.0f)
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = if (clDisplay > 0) "+$clDisplay" else "$clDisplay",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (clDisplay > 0) "+$clDisplay" else "$clDisplay",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(44.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // 6. UHD Slider (0.0f..1.0f, display 0..100)
                    val uhdDisplay = (uhd * 100f).roundToInt()
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "UHD",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.width(76.dp)
                        )
                        FlowCutSlider(
                            value = uhd,
                            onValueChange = { norm ->
                                uhd = norm.coerceIn(0.0f, 1.0f)
                                notifyChange()
                            },
                            valueRange = 0f..1f,
                            valueLabel = "$uhdDisplay",
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "$uhdDisplay%",
                            color = PINK_RED_ACCENT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(44.dp)
                        )
                    }
            }
        }
    }
}

private data class ImportedSrtPreviewState(
    val fileName: String,
    val cues: List<CaptionCue>,
    val skippedMalformedBlocks: Int,
    val truncatedByLimit: Boolean
)

private data class ResolvedSubtitleFileMeta(
    val displayName: String,
    val sizeBytes: Long?,
    val mimeType: String?
)

private fun querySubtitleFileMetadata(context: Context, uri: android.net.Uri): ResolvedSubtitleFileMeta {
    var displayName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "subtitle.srt"
    var sizeBytes: Long? = null
    val mimeType = try {
        context.contentResolver.getType(uri)
    } catch (_: Throwable) {
        null
    }
    try {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    val queriedName = cursor.getString(nameIdx)
                    if (!queriedName.isNullOrBlank()) {
                        displayName = queriedName
                    }
                }
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    val queriedSize = cursor.getLong(sizeIdx)
                    if (queriedSize >= 0L) {
                        sizeBytes = queriedSize
                    }
                }
            }
        }
    } catch (_: Throwable) {
        // Some third-party document providers omit OpenableColumns; fall back safely to streaming bounds.
    }
    return ResolvedSubtitleFileMeta(
        displayName = displayName,
        sizeBytes = sizeBytes,
        mimeType = mimeType
    )
}

private fun queryDeviceTotalRamMb(context: Context): Long {
    return try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am != null) {
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            (info.totalMem / (1024L * 1024L)).coerceAtLeast(1024L)
        } else {
            4096L
        }
    } catch (_: Throwable) {
        4096L
    }
}

private fun formatCuePreviewTimestamp(timeUs: Long): String {
    val totalSec = (timeUs / 1_000_000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

/**
 * Captions & SRT Sheet allowing users to import .srt/.vtt subtitle files or paste/type a script
 * with automatic sentence splitting and word-weighted caption timing.
 * All file I/O, validation, and subtitle parsing run off the Main Thread with bounded memory.
 */
@Composable
fun AutoCaptionsSheet(
    onGenerateCaptions: (phrases: List<String>) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onGenerateFromText: ((rawText: String) -> Unit)? = null,
    onImportTimedCues: ((cues: List<CaptionCue>, applySpanOffset: Boolean) -> Unit)? = null,
    timelineSpanStartUs: Long = 0L,
    timelineSpanEndUs: Long = 0L
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var scriptText by remember { mutableStateOf("") }
    var importedSrt by remember { mutableStateOf<ImportedSrtPreviewState?>(null) }
    var isImportingFile by remember { mutableStateOf(false) }
    var isProcessingAction by remember { mutableStateOf(false) }
    var importErrorMessage by remember { mutableStateOf<String?>(null) }
    var activeImportJob by remember { mutableStateOf<Job?>(null) }

    var manualIsSrt by remember { mutableStateOf(false) }
    var manualDetectedCount by remember { mutableIntStateOf(0) }

    DisposableEffect(Unit) {
        onDispose {
            activeImportJob?.cancel()
            activeImportJob = null
        }
    }

    // Debounced off-main-thread analysis for manually typed/pasted script text.
    LaunchedEffect(scriptText, importedSrt) {
        if (importedSrt != null) {
            manualIsSrt = false
            manualDetectedCount = 0
            return@LaunchedEffect
        }
        val currentText = scriptText
        if (currentText.isBlank()) {
            manualIsSrt = false
            manualDetectedCount = 0
            return@LaunchedEffect
        }
        if (currentText.length > 256) {
            delay(140L)
        }
        val (detectedSrt, count) = withContext(Dispatchers.Default) {
            val hasTimestamps = CaptionParser.containsSrtTimestamps(currentText)
            val cuesCount = if (hasTimestamps) {
                CaptionParser.parseSrt(
                    input = currentText,
                    minDurationUs = OverlayItem.MIN_DURATION_US,
                    maxCues = CaptionParser.DEFAULT_MAX_PARSED_CUES
                ).size
            } else {
                var nonEmptyLines = 0
                for (line in currentText.lineSequence()) {
                    if (line.isNotBlank()) nonEmptyLines++
                }
                nonEmptyLines
            }
            hasTimestamps to cuesCount
        }
        manualIsSrt = detectedSrt
        manualDetectedCount = count
    }

    val srtPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        activeImportJob?.cancel()
        importErrorMessage = null
        isImportingFile = true

        activeImportJob = coroutineScope.launch {
            try {
                val (fileName, parseResult) = withContext(Dispatchers.IO) {
                    val meta = querySubtitleFileMetadata(context, uri)
                    val metadataFailure = CaptionParser.validateSelectedFileMetadata(
                        displayName = meta.displayName,
                        mimeType = meta.mimeType,
                        fileSizeBytes = meta.sizeBytes
                    )
                    if (metadataFailure != null) {
                        return@withContext meta.displayName to metadataFailure
                    }

                    val totalRamMb = queryDeviceTotalRamMb(context)
                    val adaptiveMaxBytes = CaptionParser.maxSrtBytesForRamMb(totalRamMb)
                    val adaptiveMaxCues = CaptionParser.maxCuesForRamMb(totalRamMb)

                    val stream = try {
                        context.contentResolver.openInputStream(uri)
                    } catch (_: Throwable) {
                        null
                    }
                    if (stream == null) {
                        return@withContext meta.displayName to SrtParseResult.Failure(
                            error = SrtImportError.READ_ERROR,
                            message = "Unable to open the selected SRT file."
                        )
                    }

                    val result = stream.use { input ->
                        CaptionParser.parseSrtStream(
                            inputStream = input,
                            offsetUs = 0L,
                            minDurationUs = OverlayItem.MIN_DURATION_US,
                            maxBytes = adaptiveMaxBytes,
                            maxCues = adaptiveMaxCues,
                            isCancelled = { !isActive }
                        )
                    }
                    meta.displayName to result
                }

                when (parseResult) {
                    is SrtParseResult.Success -> {
                        importedSrt = ImportedSrtPreviewState(
                            fileName = fileName,
                            cues = parseResult.cues,
                            skippedMalformedBlocks = parseResult.skippedMalformedBlocks,
                            truncatedByLimit = parseResult.truncatedByLimit
                        )
                        importErrorMessage = null
                    }
                    is SrtParseResult.Failure -> {
                        if (parseResult.error != SrtImportError.CANCELLED) {
                            importErrorMessage = parseResult.message
                            Toast.makeText(context, parseResult.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                val msg = "Invalid SRT file. Please select a valid .srt file."
                importErrorMessage = msg
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } finally {
                isImportingFile = false
            }
        }
    }

    val activeImported = importedSrt
    val isSrtMode = activeImported != null || manualIsSrt
    val detectedCount = activeImported?.cues?.size ?: manualDetectedCount
    val canGenerate = detectedCount > 0 && !isImportingFile && !isProcessingAction
    val canAutoSplit = activeImported == null && !manualIsSrt && scriptText.isNotBlank() && !isImportingFile && !isProcessingAction

    val handleDismiss: () -> Unit = {
        activeImportJob?.cancel()
        activeImportJob = null
        onDismiss()
    }

    Dialog(
        onDismissRequest = handleDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        EditorBottomSheet(
            size = EditorSheetSize.CONTROL_BAR,
            onDismiss = handleDismiss,
            modifier = modifier,
            applyImePadding = true
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                // Header Row: Close (✕), Title "Captions & SRT"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = handleDismiss, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                    }

                    Text(
                        text = "Captions & SRT",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Spacer(modifier = Modifier.size(36.dp))
                }

                Spacer(modifier = Modifier.height(8.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = when {
                            isImportingFile -> "Reading and validating subtitle file..."
                            activeImported != null -> {
                                val countLabel = if (activeImported.truncatedByLimit) "${detectedCount}+" else "$detectedCount"
                                "SRT file ready ($countLabel timed cues detected):"
                            }
                            manualIsSrt -> "SRT/VTT timestamps detected ($detectedCount timed cues will be placed accurately):"
                            else -> "Import an .srt/.vtt file or paste your script (word-weighted timing across video):"
                        },
                        color = if (isSrtMode) PINK_RED_ACCENT else Color.White.copy(alpha = 0.72f),
                        fontSize = 12.sp
                    )

                    if (importErrorMessage != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(FlowCutShapes.Control)
                                .background(Color(0xFF3A1A22))
                                .border(1.dp, PINK_RED_ACCENT.copy(alpha = 0.65f), FlowCutShapes.Control)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Error",
                                tint = PINK_RED_ACCENT,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = importErrorMessage.orEmpty(),
                                color = Color.White,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    when {
                        isImportingFile -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(152.dp)
                                    .clip(FlowCutShapes.Control)
                                    .background(DARK_CARD_BG)
                                    .border(1.dp, DARK_SURFACE_BORDER, FlowCutShapes.Control),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    CircularProgressIndicator(
                                        color = PINK_RED_ACCENT,
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(28.dp)
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Text(
                                        text = "Loading subtitle file...",
                                        color = Color.White.copy(alpha = 0.8f),
                                        fontSize = 12.5.sp
                                    )
                                }
                            }
                        }

                        activeImported != null -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 152.dp)
                                    .clip(FlowCutShapes.Control)
                                    .background(DARK_CARD_BG)
                                    .border(1.dp, PINK_RED_ACCENT.copy(alpha = 0.45f), FlowCutShapes.Control)
                                    .padding(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Subtitles,
                                        contentDescription = "SRT File",
                                        tint = PINK_RED_ACCENT,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = activeImported.fileName,
                                            color = Color.White,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val detailParts = buildList {
                                            val cueCountText = if (activeImported.truncatedByLimit) {
                                                "${activeImported.cues.size}+ cues"
                                            } else {
                                                "${activeImported.cues.size} cues"
                                            }
                                            add(cueCountText)
                                            if (activeImported.skippedMalformedBlocks > 0) {
                                                add("${activeImported.skippedMalformedBlocks} invalid skipped")
                                            }
                                        }
                                        Text(
                                            text = detailParts.joinToString(" • "),
                                            color = Color.White.copy(alpha = 0.65f),
                                            fontSize = 11.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            importedSrt = null
                                            importErrorMessage = null
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = "Clear",
                                            color = PINK_RED_ACCENT,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(8.dp))

                                activeImported.cues.take(3).forEach { cue ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = formatCuePreviewTimestamp(cue.startUs),
                                            color = PINK_RED_ACCENT.copy(alpha = 0.9f),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = cue.text.replace('\n', ' '),
                                            color = Color.White.copy(alpha = 0.85f),
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }

                        else -> {
                            // Script / SRT Input TextField (bounded length to prevent MultiParagraph UI freeze on huge pastes)
                            OutlinedTextField(
                                value = scriptText,
                                onValueChange = { next ->
                                    importErrorMessage = null
                                    scriptText = if (next.length > CaptionParser.MAX_MANUAL_SCRIPT_CHARS) {
                                        next.substring(0, CaptionParser.MAX_MANUAL_SCRIPT_CHARS)
                                    } else {
                                        next
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(152.dp),
                                placeholder = {
                                    Text(
                                        text = "Paste script lines or SRT timestamps...\nExample:\n00:00:00,000 --> 00:00:02,500\nWelcome back everyone!",
                                        color = Color.White.copy(alpha = 0.35f),
                                        fontSize = 12.5.sp
                                    )
                                },
                                textStyle = TextStyle(
                                    color = Color.White,
                                    fontSize = 13.5.sp
                                ),
                                colors = TextFieldDefaults.colors(
                                    focusedContainerColor = DARK_CARD_BG,
                                    unfocusedContainerColor = DARK_CARD_BG,
                                    focusedIndicatorColor = PINK_RED_ACCENT,
                                    unfocusedIndicatorColor = DARK_SURFACE_BORDER,
                                    cursorColor = PINK_RED_ACCENT
                                ),
                                shape = FlowCutShapes.Control
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Utility actions: Import .SRT file + Smart Auto-Split paragraph
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                try {
                                    srtPickerLauncher.launch(arrayOf("text/*", "application/x-subrip", "*/*"))
                                } catch (_: Exception) {
                                    val msg = "No file picker available"
                                    importErrorMessage = msg
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            enabled = !isImportingFile && !isProcessingAction,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                            shape = FlowCutShapes.Control,
                            border = BorderStroke(1.dp, PINK_RED_ACCENT.copy(alpha = 0.6f)),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = PINK_RED_ACCENT.copy(alpha = 0.12f)
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.UploadFile,
                                contentDescription = "Import SRT",
                                tint = PINK_RED_ACCENT,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (activeImported != null) "Change .SRT" else "Import .SRT",
                                color = PINK_RED_ACCENT,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                if (!canAutoSplit) return@OutlinedButton
                                val sourceText = scriptText
                                isProcessingAction = true
                                coroutineScope.launch {
                                    try {
                                        val split = withContext(Dispatchers.Default) {
                                            CaptionParser.splitScriptIntoLines(sourceText)
                                        }
                                        if (split.isNotEmpty()) {
                                            scriptText = split.joinToString("\n")
                                        }
                                    } finally {
                                        isProcessingAction = false
                                    }
                                }
                            },
                            enabled = canAutoSplit,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                            shape = FlowCutShapes.Control,
                            border = BorderStroke(
                                1.dp,
                                if (canAutoSplit) Color.White.copy(alpha = 0.35f) else DARK_SURFACE_BORDER
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = DARK_CARD_BG
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.Subtitles,
                                contentDescription = "Split Script",
                                tint = if (canAutoSplit) Color.White else Color.White.copy(alpha = 0.35f),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Auto-Split Lines",
                                color = if (canAutoSplit) Color.White else Color.White.copy(alpha = 0.35f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    FlowCutGradientButton(
                        onClick = {
                            if (!canGenerate) return@FlowCutGradientButton
                            if (activeImported != null && onImportTimedCues != null) {
                                onImportTimedCues(activeImported.cues, true)
                                handleDismiss()
                            } else if (activeImported != null && onGenerateFromText != null) {
                                // Fallback when caller only wires legacy callback
                                onGenerateCaptions(activeImported.cues.map { it.text })
                                handleDismiss()
                            } else {
                                val raw = scriptText
                                isProcessingAction = true
                                coroutineScope.launch {
                                    try {
                                        if (onImportTimedCues != null) {
                                            val parsedCues = withContext(Dispatchers.Default) {
                                                val effStart = timelineSpanStartUs.coerceAtLeast(0L)
                                                val effEnd = if (timelineSpanEndUs > effStart) timelineSpanEndUs else effStart + 1_000_000L
                                                CaptionParser.parseInputToTimedCues(
                                                    input = raw,
                                                    startUs = effStart,
                                                    endUs = effEnd,
                                                    minDurationUs = OverlayItem.MIN_DURATION_US,
                                                    maxCues = CaptionParser.DEFAULT_MAX_PARSED_CUES
                                                )
                                            }
                                            if (parsedCues.isNotEmpty()) {
                                                onImportTimedCues(parsedCues, false)
                                                handleDismiss()
                                            } else {
                                                importErrorMessage = "No valid captions found."
                                            }
                                        } else if (onGenerateFromText != null) {
                                            onGenerateFromText(raw)
                                            handleDismiss()
                                        } else {
                                            val phrases = withContext(Dispatchers.Default) {
                                                raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                                            }
                                            onGenerateCaptions(phrases)
                                            handleDismiss()
                                        }
                                    } finally {
                                        isProcessingAction = false
                                    }
                                }
                            }
                        },
                        enabled = canGenerate,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = FlowCutShapes.Control
                    ) {
                        Text(
                            text = when {
                                isImportingFile -> "Loading SRT..."
                                isProcessingAction -> "Applying Captions..."
                                !canGenerate -> "Add Captions"
                                isSrtMode -> "Import $detectedCount Timed Cues"
                                else -> "Add $detectedCount Captions"
                            },
                            color = if (canGenerate) Color.White else Color.White.copy(alpha = 0.4f),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

/**
 * Dedicated Interactive GPU Mosaic / Privacy Blur BottomSheet.
 * Extends to the top of the Control Bar with a 4-column grid of equal-sized 1:1 square Mosaic cards
 * (intensity/feather sliders live in the dedicated Mosaic Adjust interface).
 */
@Composable
fun MosaicSheet(
    initialStyle: Int = 0,
    initialIntensity: Float = 0.5f,
    initialFeather: Float = 0.05f,
    onLiveUpdate: (style: Int, intensity: Float, feather: Float) -> Unit,
    onCommit: (style: Int, intensity: Float, feather: Float) -> Unit,
    onDismiss: () -> Unit
) {
    var style by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableIntStateOf(if (initialStyle in 0..7) initialStyle else 0)
    }
    val preservedIntensity = FilterSheetUiSpec.sanitizeMosaicIntensity(initialIntensity)
    val preservedFeather = FilterSheetUiSpec.sanitizeMosaicFeather(initialFeather)

    BackHandler {
        onLiveUpdate(initialStyle, preservedIntensity, preservedFeather)
        onDismiss()
    }

    val activeStyleName = FilterSheetUiSpec.resolveMosaicStyleName(style)

    EditorBottomSheet(
        size = EditorSheetSize.CONTROL_BAR,
        onDismiss = {
            onLiveUpdate(initialStyle, preservedIntensity, preservedFeather)
            onDismiss()
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 6.dp, bottom = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = {
                        onLiveUpdate(initialStyle, preservedIntensity, preservedFeather)
                        onDismiss()
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Mosaic",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        text = "• $activeStyleName",
                        color = PINK_RED_ACCENT,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = {
                        onCommit(style, preservedIntensity, preservedFeather)
                        onDismiss()
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            LazyVerticalGrid(
                columns = GridCells.Fixed(FilterSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(
                    items = MOSAIC_PRESETS,
                    key = { it.id }
                ) { preset ->
                    MosaicSquareGridCard(
                        preset = preset,
                        isSelected = preset.id == style,
                        onClick = {
                            style = preset.id
                            onLiveUpdate(preset.id, preservedIntensity, preservedFeather)
                        }
                    )
                }
            }
        }
    }
}

/**
 * Dedicated Aspect Ratio BottomSheet.
 * Displays all 13 supported aspect ratios (Original, 9:16, 16:9, 1:1, 4:5, 4:3, 3:4, 5:4, 3:2, 2:3, 2:1, 1:2, 21:9)
 * with visual proportional frame icons, #FF2D55 active highlight, live preview updates on card tap,
 * and Cancel (✕) / Done (✓) controls.
 */
@Composable
fun AspectRatioSheet(
    activeRatio: AspectRatioMode,
    onRatioChanged: (AspectRatioMode) -> Unit,
    onDone: (AspectRatioMode) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedRatio by androidx.compose.runtime.remember(activeRatio) { androidx.compose.runtime.mutableStateOf(activeRatio) }
    val ratios = AspectRatioMode.entries

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = onCancel,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 12.dp)
        ) {
            // Header: [✕]  ASPECT RATIO  [✓]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel",
                        tint = Color.White
                    )
                }

                Text(
                    text = "ASPECT RATIO",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )

                IconButton(
                    onClick = { onDone(selectedRatio) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT
                    )
                }
            }

            Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(DARK_SURFACE_BORDER))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.Center
            ) {
                // Presets row: 13 cards (Original through 21:9)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                ratios.forEach { r ->
                    val isSelected = selectedRatio == r
                    Column(
                        modifier = Modifier
                            .width(76.dp)
                            .height(86.dp)
                            .background(DARK_CARD_BG, FlowCutShapes.Control)
                            .border(
                                width = if (isSelected) 2.dp else 1.dp,
                                color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER,
                                shape = FlowCutShapes.Control
                            )
                            .clickable {
                                selectedRatio = r
                                onRatioChanged(r)
                            }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Visual proportional frame icon
                        Box(
                            modifier = Modifier.size(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            val frameAspect = when (r) {
                                AspectRatioMode.ORIGINAL -> 9f / 16f
                                else -> if (r.aspect > 0f) r.aspect else (r.ratioWidth.toFloat() / r.ratioHeight.toFloat())
                            }
                            val maxDim = 20.dp
                            val (mW, mH) = if (frameAspect >= 1f) {
                                maxDim to (maxDim / frameAspect).coerceAtLeast(6.dp)
                            } else {
                                (maxDim * frameAspect).coerceAtLeast(6.dp) to maxDim
                            }
                            Box(
                                modifier = Modifier
                                    .size(mW, mH)
                                    .border(
                                        width = 1.5.dp,
                                        color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.7f),
                                        shape = RoundedCornerShape(2.dp)
                                    )
                                    .background(if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.2f) else Color.Transparent)
                            )
                        }

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = r.label,
                                color = if (isSelected) PINK_RED_ACCENT else Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = when (r) {
                                    AspectRatioMode.ORIGINAL -> "Source"
                                    AspectRatioMode.RATIO_9_16 -> "Reels/Shorts"
                                    AspectRatioMode.RATIO_16_9 -> "YouTube"
                                    AspectRatioMode.RATIO_1_1 -> "Square"
                                    AspectRatioMode.RATIO_4_5 -> "Portrait"
                                    AspectRatioMode.RATIO_4_3 -> "Classic"
                                    AspectRatioMode.RATIO_3_4 -> "Photo"
                                    AspectRatioMode.RATIO_5_4 -> "Monitor"
                                    AspectRatioMode.RATIO_3_2 -> "Standard"
                                    AspectRatioMode.RATIO_2_3 -> "Vertical"
                                    AspectRatioMode.RATIO_2_1 -> "Cinema"
                                    AspectRatioMode.RATIO_1_2 -> "Tall"
                                    AspectRatioMode.RATIO_21_9 -> "Ultrawide"
                                },
                                color = Color.White.copy(alpha = 0.6f),
                                fontSize = 9.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
                }
            }
        }
    }
}

/**
 * Dedicated Aspect Ratio & Canvas Background BottomSheet (Phase 9).
 * - 6 Pro Aspect Ratios: 9:16, 16:9, 1:1, 4:5, 4:3, 21:9
 * - Canvas Background Fill for letterbox/pillarbox areas:
 *   1. Blur (4 levels)
 *   2. Color (Black, White, Dark Gray, Pastel/Vibrant solid colors)
 *   3. Gradient (6 smooth 2-color vertical gradients)
 * - "Apply to All" button
 * - Cancel (✕) / Done (✓)
 */
@Composable
fun CanvasRatioSheet(
    activeRatio: AspectRatioMode,
    activeBackground: ClipBackground,
    onRatioChanged: (AspectRatioMode) -> Unit,
    onBackgroundChanged: (ClipBackground) -> Unit,
    onApplyBackgroundToAll: (ClipBackground) -> Unit,
    onDone: ((AspectRatioMode, ClipBackground) -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    var selectedRatio by androidx.compose.runtime.remember(activeRatio) { androidx.compose.runtime.mutableStateOf(activeRatio) }
    var selectedBg by androidx.compose.runtime.remember(activeBackground) { androidx.compose.runtime.mutableStateOf(activeBackground) }
    var bgTab by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(
            if (activeBackground.gradientIndex in 0..5) {
                "Gradient"
            } else when (activeBackground.type) {
                BackgroundType.BLUR -> "Blur"
                BackgroundType.COLOR -> "Color"
                BackgroundType.NONE -> "Blur"
            }
        )
    }

    val ratios = AspectRatioMode.entries

    val gradientPresets = listOf(
        Pair(Color(0xFF1E0D40), Color(0xFF8C1A73)), // 0: Deep Purple to Magenta
        Pair(Color(0xFF0D1A40), Color(0xFF0080A6)), // 1: Midnight Blue to Cyan
        Pair(Color(0xFFA6331A), Color(0xFF400D26)), // 2: Sunset to Deep Red
        Pair(Color(0xFF0D3326), Color(0xFF1A7366)), // 3: Emerald to Teal
        Pair(Color(0xFF1A1F47), Color(0xFF994059)), // 4: Twilight Navy to Rose
        Pair(Color(0xFF333338), Color(0xFF0A0A0D))  // 5: Charcoal to Pitch Black
    )

    BackHandler { onCancel?.invoke() ?: onDismiss() }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = { onCancel?.invoke() ?: onDismiss() },
        applyImePadding = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 10.dp)
        ) {
            // Header: [✕]  ASPECT RATIO & CANVAS  [✓]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = { onCancel?.invoke() ?: onDismiss() },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color.White
                    )
                }

                Text(
                    text = "CANVAS & ASPECT RATIO",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )

                IconButton(
                    onClick = { onDone?.invoke(selectedRatio, selectedBg) ?: onDismiss() },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT
                    )
                }
            }

            Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(DARK_SURFACE_BORDER))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                // Section 1: Aspect Ratio Presets
                Text(
                    text = "Aspect Ratio",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ratios.forEach { r ->
                        val isSelected = selectedRatio == r
                        Column(
                            modifier = Modifier
                                .width(76.dp)
                                .height(86.dp)
                                .background(DARK_CARD_BG, FlowCutShapes.Control)
                                .border(
                                    width = if (isSelected) 2.dp else 1.dp,
                                    color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER,
                                    shape = FlowCutShapes.Control
                                )
                                .clickable {
                                    selectedRatio = r
                                    onRatioChanged(r)
                                }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Box(
                                modifier = Modifier.size(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val frameAspect = if (r.aspect > 0f) r.aspect else 9f / 16f
                                val maxDim = 20.dp
                                val (mW, mH) = if (frameAspect >= 1f) {
                                    maxDim to (maxDim / frameAspect).coerceAtLeast(6.dp)
                                } else {
                                    (maxDim * frameAspect).coerceAtLeast(6.dp) to maxDim
                                }
                                Box(
                                    modifier = Modifier
                                        .size(mW, mH)
                                        .border(
                                            width = 1.5.dp,
                                            color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.7f),
                                            shape = RoundedCornerShape(2.dp)
                                        )
                                        .background(if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.2f) else Color.Transparent)
                                )
                            }
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = r.label,
                                    color = if (isSelected) PINK_RED_ACCENT else Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = when (r) {
                                        AspectRatioMode.ORIGINAL -> "Source"
                                        AspectRatioMode.RATIO_9_16 -> "Reels/Shorts"
                                        AspectRatioMode.RATIO_16_9 -> "YouTube"
                                        AspectRatioMode.RATIO_1_1 -> "Square"
                                        AspectRatioMode.RATIO_4_5 -> "Portrait"
                                        AspectRatioMode.RATIO_4_3 -> "Classic"
                                        AspectRatioMode.RATIO_3_4 -> "Photo"
                                        AspectRatioMode.RATIO_5_4 -> "Monitor"
                                        AspectRatioMode.RATIO_3_2 -> "Standard"
                                        AspectRatioMode.RATIO_2_3 -> "Vertical"
                                        AspectRatioMode.RATIO_2_1 -> "Cinema"
                                        AspectRatioMode.RATIO_1_2 -> "Tall"
                                        AspectRatioMode.RATIO_21_9 -> "Ultrawide"
                                    },
                                    color = Color.White.copy(alpha = 0.6f),
                                    fontSize = 9.sp,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                // Section 2: Canvas Background Fill (Letterbox / Pillarbox)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Canvas Background",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )

                    // 3 Tabs: Blur, Color, Gradient
                    Row(
                        modifier = Modifier
                            .background(DARK_CARD_BG, FlowCutShapes.Control)
                            .padding(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf("Blur", "Color", "Gradient").forEach { tab ->
                            val isTabSelected = bgTab == tab
                            Box(
                                modifier = Modifier
                                    .clip(FlowCutShapes.Control)
                                    .background(
                                        if (isTabSelected) PINK_RED_ACCENT else Color.Transparent,
                                        FlowCutShapes.Control
                                    )
                                    .clickable { bgTab = tab }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = tab,
                                    color = if (isTabSelected) Color.White else Color.White.copy(alpha = 0.6f),
                                    fontSize = 11.sp,
                                    fontWeight = if (isTabSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                when (bgTab) {
                    "Blur" -> {
                        // 4 Blur Levels: 25%, 50%, 75%, 100%
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            val blurLevels = listOf(0.25f, 0.50f, 0.75f, 1.0f)
                            blurLevels.forEachIndexed { idx, lvl ->
                                val isSelected = selectedBg.gradientIndex < 0 && selectedBg.type == BackgroundType.BLUR && kotlin.math.abs(selectedBg.blurLevel - lvl) < 0.05f
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(54.dp)
                                        .background(DARK_CARD_BG, FlowCutShapes.Control)
                                        .border(
                                            width = if (isSelected) 2.dp else 1.dp,
                                            color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER,
                                            shape = FlowCutShapes.Control
                                        )
                                        .clickable {
                                            val newBg = ClipBackground(type = BackgroundType.BLUR, blurLevel = lvl, gradientIndex = -1)
                                            selectedBg = newBg
                                            onBackgroundChanged(newBg)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = "Level ${idx + 1}",
                                            color = if (isSelected) PINK_RED_ACCENT else Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = "${(lvl * 100).toInt()}%",
                                            color = Color.White.copy(alpha = 0.5f),
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                    "Color" -> {
                        // Unified RGB Color Control + Top Color Palette (matches Text Color Design)
                        FlowCutRgbColorControl(
                            colorArgb = selectedBg.colorArgb,
                            onColorChange = { nextArgb ->
                                val newBg = ClipBackground(
                                    type = BackgroundType.COLOR,
                                    colorArgb = nextArgb,
                                    gradientIndex = -1
                                )
                                selectedBg = newBg
                                onBackgroundChanged(newBg)
                            },
                            verticalSpacing = 10.dp
                        )
                    }
                    "Gradient" -> {
                        // 6 Vertical Gradients
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            gradientPresets.forEachIndexed { gIdx, (topCol, botCol) ->
                                val isSelected = selectedBg.gradientIndex == gIdx
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.clickable {
                                        val newBg = ClipBackground(type = BackgroundType.COLOR, gradientIndex = gIdx)
                                        selectedBg = newBg
                                        onBackgroundChanged(newBg)
                                    }
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(width = 46.dp, height = 54.dp)
                                            .background(
                                                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                                                    listOf(topCol, botCol)
                                                ),
                                                shape = FlowCutShapes.Control
                                            )
                                            .border(
                                                width = if (isSelected) 2.5.dp else 1.dp,
                                                color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER,
                                                shape = FlowCutShapes.Control
                                            )
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "G${gIdx + 1}",
                                        color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.7f),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                // Apply to All Button
                OutlinedButton(
                    onClick = {
                        onApplyBackgroundToAll(selectedBg)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp),
                    shape = FlowCutShapes.Control,
                    border = BorderStroke(1.dp, PINK_RED_ACCENT.copy(alpha = 0.7f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = PINK_RED_ACCENT.copy(alpha = 0.12f)
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Apply to All",
                        tint = PINK_RED_ACCENT,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Apply Canvas Background to All Clips",
                        color = PINK_RED_ACCENT,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

/**
 * Phase 10A: TransitionSheet
 * Interactive Clip-to-Clip transitions on Row C junctions.
 */
@Composable
fun TransitionSheet(
    activeJunctionIndex: Int,
    initialMode: Int = 0,
    initialDurationMs: Long = 600L,
    maxDurationMs: Long = 1000L,
    onTransitionChanged: (mode: Int, durationMs: Long) -> Unit,
    onDurationLiveChanged: ((mode: Int, durationMs: Long) -> Unit)? = null,
    onApplyToAll: (mode: Int, durationMs: Long) -> Unit,
    onDone: (mode: Int, durationMs: Long) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedMode by androidx.compose.runtime.remember(activeJunctionIndex) {
        androidx.compose.runtime.mutableIntStateOf(initialMode)
    }
    val defaultDurMs = (maxDurationMs / 2L).coerceAtLeast(100L)
    var currentDurationMs by androidx.compose.runtime.remember(activeJunctionIndex) {
        val startDur = if (initialMode <= 0 || initialDurationMs <= 0L) defaultDurMs else initialDurationMs.coerceIn(100L, maxDurationMs)
        androidx.compose.runtime.mutableLongStateOf(startDur)
    }

    val maxSec = (maxDurationMs / 1000f).coerceAtLeast(0.2f)
    val durSec = (currentDurationMs / 1000f).coerceIn(0.1f, maxSec)

    val transitionItems = listOf(
        Triple(0, "None", Icons.Default.Block),
        Triple(1, "Dissolve", Icons.Default.Grain),
        Triple(2, "Black", Icons.Default.Circle),
        Triple(3, "White", Icons.Default.FlashOn),
        Triple(4, "Slide L", Icons.Default.ViewAgenda),
        Triple(5, "Slide R", Icons.Default.Splitscreen),
        Triple(6, "Zoom In", Icons.Default.Add),
        Triple(7, "Zoom Out", Icons.Default.Remove),
        Triple(8, "Wipe", Icons.Default.CropSquare)
    )

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.SMALL,
        onDismiss = onCancel
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 10.dp)
        ) {
            // Header: [✕]  TRANSITION  [✓]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = { onCancel() },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color.White
                    )
                }

                Text(
                    text = "TRANSITION",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )

                IconButton(
                    onClick = { onDone(selectedMode, currentDurationMs) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT
                    )
                }
            }

            Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(DARK_SURFACE_BORDER))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.Center
            ) {
                // Top Row: Duration Slider & Apply to All
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Duration: ${String.format(java.util.Locale.US, "%.1fs", durSec)} / ${String.format(java.util.Locale.US, "%.1fs", maxSec)} max",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )

                    OutlinedButton(
                        onClick = { onApplyToAll(selectedMode, currentDurationMs) },
                        shape = FlowCutShapes.Control,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        border = BorderStroke(1.dp, PINK_RED_ACCENT.copy(alpha = 0.8f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = PINK_RED_ACCENT.copy(alpha = 0.12f)
                        ),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text(
                            text = "Apply to All",
                            color = PINK_RED_ACCENT,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                FlowCutSlider(
                    value = durSec,
                    onValueChange = { newSec ->
                        val newMs = (newSec * 1000f).toLong().coerceIn(100L, maxDurationMs)
                        if (newMs != currentDurationMs) {
                            currentDurationMs = newMs
                            if (selectedMode > 0) {
                                onDurationLiveChanged?.invoke(selectedMode, newMs)
                            }
                        }
                    },
                    onValueChangeFinished = {
                        if (selectedMode > 0) {
                            onTransitionChanged(selectedMode, currentDurationMs)
                        }
                    },
                    valueRange = 0.1f..maxSec,
                    enabled = selectedMode > 0,
                    valueLabel = String.format(java.util.Locale.US, "%.1fs", durSec),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(14.dp))

                // 9 Transition Cards Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    transitionItems.forEach { (mode, name, icon) ->
                        val isSelected = selectedMode == mode
                        Column(
                            modifier = Modifier
                                .width(74.dp)
                                .height(82.dp)
                                .background(DARK_CARD_BG, FlowCutShapes.Control)
                                .border(
                                    width = if (isSelected) 2.dp else 1.dp,
                                    color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER,
                                    shape = FlowCutShapes.Control
                                )
                                .clickable {
                                    val prevMode = selectedMode
                                    selectedMode = mode
                                    if (mode > 0 && prevMode == 0) {
                                        currentDurationMs = defaultDurMs
                                    }
                                    onTransitionChanged(mode, currentDurationMs)
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .background(
                                        if (isSelected) PINK_RED_ACCENT.copy(alpha = 0.18f) else Color.Transparent,
                                        CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = name,
                                    tint = if (isSelected) PINK_RED_ACCENT else Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Text(
                                text = name,
                                color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.85f),
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Phase 10A: ClipAdjustSheet
 * Main Video Clip Pro Color Adjustments (Brightness, Contrast, Saturation, Warmth, Vignette)
 */
@Composable
fun ClipAdjustSheet(
    initialAdjust: ClipColorAdjust,
    onAdjustChanged: (ClipColorAdjust) -> Unit,
    onApplyToAll: (ClipColorAdjust) -> Unit,
    onReset: () -> Unit,
    onDone: (ClipColorAdjust) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    var adjust by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(initialAdjust)
    }

    // 5 Selectable Parameter Tabs
    var selectedParamIndex by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableIntStateOf(0)
    }

    val params = listOf(
        Triple(0, "Brightness", Icons.Default.BrightnessMedium),
        Triple(1, "Contrast", Icons.Default.Contrast),
        Triple(2, "Saturation", Icons.Default.ColorLens),
        Triple(3, "Warmth", Icons.Default.Thermostat),
        Triple(4, "Vignette", Icons.Default.PanoramaFishEye)
    )

    // Current parameter percentage for slider
    val currentPercent: Float = when (selectedParamIndex) {
        0 -> (adjust.brightness / 0.5f) * 50f
        1 -> (adjust.contrast / 0.5f) * 50f
        2 -> (adjust.saturation / 0.5f) * 50f
        3 -> (adjust.warmth / 0.5f) * 50f
        4 -> adjust.vignette * 100f
        else -> 0f
    }

    val paramRange = if (selectedParamIndex == 4) 0f..100f else -50f..50f
    val paramName = params.getOrNull(selectedParamIndex)?.second ?: "Adjust"
    val displayValue = if (selectedParamIndex == 4) {
        "${currentPercent.toInt()}%"
    } else {
        val v = currentPercent.toInt()
        if (v > 0) "+$v%" else "$v%"
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 10.dp)
        ) {
            // Header: [✕]  PRO COLOR ADJUST  [✓]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = { onCancel() },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color.White
                    )
                }

                Text(
                    text = "ADJUST",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )

                IconButton(
                    onClick = { onDone(adjust) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Done",
                        tint = PINK_RED_ACCENT
                    )
                }
            }

            Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(DARK_SURFACE_BORDER))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                // Parameter Name and Live Value
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = paramName,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        text = displayValue,
                        color = PINK_RED_ACCENT,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Custom Blue Gradient Slider
                FlowCutSlider(
                    value = currentPercent,
                    onValueChange = { newVal ->
                        val updated = when (selectedParamIndex) {
                            0 -> adjust.copy(brightness = (newVal / 50f) * 0.5f)
                            1 -> adjust.copy(contrast = (newVal / 50f) * 0.5f)
                            2 -> adjust.copy(saturation = (newVal / 50f) * 0.5f)
                            3 -> adjust.copy(warmth = (newVal / 50f) * 0.5f)
                            4 -> adjust.copy(vignette = (newVal / 100f).coerceIn(0f, 1f))
                            else -> adjust
                        }
                        adjust = updated
                        onAdjustChanged(updated)
                    },
                    valueRange = paramRange,
                    valueLabel = displayValue,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(14.dp))

                // 5 Selectable Parameter Chips Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    params.forEach { (idx, name, icon) ->
                        val isSelected = selectedParamIndex == idx
                        Column(
                            modifier = Modifier
                                .width(70.dp)
                                .height(68.dp)
                                .background(DARK_CARD_BG, FlowCutShapes.Control)
                                .border(
                                    width = if (isSelected) 2.dp else 1.dp,
                                    color = if (isSelected) PINK_RED_ACCENT else DARK_SURFACE_BORDER,
                                    shape = FlowCutShapes.Control
                                )
                                .clickable {
                                    selectedParamIndex = idx
                                }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = name,
                                tint = if (isSelected) PINK_RED_ACCENT else Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = name,
                                color = if (isSelected) PINK_RED_ACCENT else Color.White.copy(alpha = 0.75f),
                                fontSize = 10.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                // Bottom Buttons: Reset & Apply to All
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val resetAdjust = when (selectedParamIndex) {
                                0 -> adjust.copy(brightness = 0f)
                                1 -> adjust.copy(contrast = 0f)
                                2 -> adjust.copy(saturation = 0f)
                                3 -> adjust.copy(warmth = 0f)
                                4 -> adjust.copy(vignette = 0f)
                                else -> ClipColorAdjust.DEFAULT
                            }
                            adjust = resetAdjust
                            onAdjustChanged(resetAdjust)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp),
                        shape = FlowCutShapes.Control,
                        border = BorderStroke(1.dp, DARK_SURFACE_BORDER),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = DARK_CARD_BG
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reset",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Reset",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    FlowCutGradientButton(
                        onClick = {
                            onApplyToAll(adjust)
                        },
                        modifier = Modifier
                            .weight(1.3f)
                            .height(40.dp),
                        shape = FlowCutShapes.Control
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Apply to All",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Apply to All Clips",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

