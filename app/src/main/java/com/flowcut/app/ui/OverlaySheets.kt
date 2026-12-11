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
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material3.HorizontalDivider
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
import com.flowcut.app.engine.LayerAnimPreset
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
import com.flowcut.app.engine.BlendMode
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipMask
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatAlignLeft
import androidx.compose.material.icons.automirrored.filled.FormatAlignRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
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
import com.flowcut.app.engine.RenderStateStore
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
import androidx.compose.ui.draw.alpha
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
            size = EditorSheetSize.LARGE,
            onDismiss = onCancel,
            modifier = modifier,
            wrapContentHeight = TextBoxUpwardShiftMath.WRAP_CONTENT_HEIGHT,
            fitContent = TextBoxUpwardShiftMath.FIT_CONTENT,
            applyImePadding = true,
            imeCompactMinHeight = TextBoxUpwardShiftMath.IME_COMPACT_MIN_HEIGHT_DP.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = EditorBottomSheetTokens.HorizontalPadding,
                        end = EditorBottomSheetTokens.HorizontalPadding,
                        top = EditorBottomSheetTokens.TopPadding,
                        bottom = EditorBottomSheetTokens.BottomPadding
                    ),
                verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SectionSpacing)
            ) {
                // 1. Fixed-dimension Text Input Box whose text shifts upward as new lines are added.
                // Using fill = false prevents empty vertical expansion when the keyboard dismisses.
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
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
                            .background(colors.surface2)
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

                // 2. Chroma-reference bottom action bar
                EditorSheetBottomBar(
                    title = "Edit Text",
                    onLeadingClick = onCancel,
                    onConfirm = {
                        val finalTxt = textFieldValue.text
                        onDone(finalTxt, selectedColorArgb, selectedBgStyle)
                    }
                )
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

    val colors = FlowCutTheme.colors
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
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = false,
        applyImePadding = true,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = 8.dp,
                    bottom = 8.dp
                )
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                val estimatedRowsHeight = if (activeTab == 2) 204.dp else 188.dp
                val freeSpace = (maxHeight - estimatedRowsHeight).coerceAtLeast(0.dp)
                val sectionGap = if (freeSpace >= 20.dp) {
                    freeSpace / 5f
                } else {
                    (freeSpace / 3f).coerceIn(2.dp, 4.dp)
                }
                val channelGap = if (freeSpace >= 20.dp) {
                    sectionGap
                } else {
                    ((freeSpace - sectionGap * 3f) / 2f).coerceAtLeast(0.dp)
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = maxHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(sectionGap)
                ) {
                    // Top Selection Menu (TEXT | LABEL | BORDER | SHADOW) + Done (✓) on far right
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val borderVisible = com.flowcut.app.engine.TextBorderMath.isBorderVisible(borderAlpha, borderThickness)
                        val tabs = listOf(
                            Triple("TEXT", textColor, textAlpha >= com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON),
                            Triple("LABEL", labelColor, labelAlpha >= com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON),
                            Triple("BORDER", borderColor, borderVisible),
                            Triple("SHADOW", shadowColor, shadowAlpha >= com.flowcut.app.engine.TextBorderMath.MIN_VISIBLE_EPSILON)
                        )
                        tabs.forEachIndexed { index, (title, tabColor, isEffectActive) ->
                            EditorSheetCategoryTab(
                                selected = activeTab == index,
                                label = title,
                                showActiveDot = isEffectActive,
                                activeDotColor = Color(tabColor or 0xFF000000.toInt()),
                                onClick = {
                                    focusManager.clearFocus()
                                    activeTab = index
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Spacer(modifier = Modifier.width(2.dp))

                        Box(
                            modifier = Modifier
                                .size(EditorBottomSheetTokens.TabHeight)
                                .clip(FlowCutShapes.Control)
                                .clickable {
                                    focusManager.clearFocus()
                                    onDone(
                                        textColor, textAlpha,
                                        labelColor, labelAlpha,
                                        borderColor, borderAlpha, borderThickness,
                                        shadowColor, shadowAlpha
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = "Apply Color",
                                tint = colors.textPrimary,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }

                    // Unified RGB Color Mixer with clickable Color Preview opening Color Palette
                    FlowCutRgbColorControl(
                        colorArgb = currentSelectedColor,
                        onColorChange = { pickedArgb -> pickColor(pickedArgb) },
                        verticalSpacing = sectionGap,
                        channelSpacing = channelGap
                    )

                    // Sliders: Side-by-Side Horizontal layout for Border tab (Thickness | Opacity),
                    // single full-width Chroma-style slider row for Text / Label / Shadow tabs.
                    if (activeTab == 2) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SideBySideSliderGap),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            EditorSheetCompactSliderColumn(
                                label = "Thickness",
                                value = borderThickness,
                                onValueChange = { changeBorderThickness(it) },
                                valueRange = 0.0f..1.0f,
                                valueText = "${(borderThickness * 100).roundToInt()}%",
                                modifier = Modifier.weight(1f)
                            )
                            EditorSheetCompactSliderColumn(
                                label = "Opacity",
                                value = borderAlpha,
                                onValueChange = { changeAlpha(it) },
                                valueRange = 0.0f..1.0f,
                                valueText = "${(borderAlpha * 100).roundToInt()}%",
                                modifier = Modifier.weight(1f)
                            )
                        }
                    } else {
                        EditorSheetSliderRow(
                            label = "Opacity",
                            value = currentSelectedAlpha,
                            onValueChange = { changeAlpha(it) },
                            valueRange = 0.0f..1.0f,
                            valueText = "${(currentSelectedAlpha * 100).roundToInt()}%",
                            labelWidth = 54.dp,
                            valueWidth = FlowCutColorControlUiSpec.VALUE_FIELD_WIDTH,
                            accentValueText = true
                        )
                    }
                }
            }
        }
    }
}

// Shared RGB channel controls & top-screen Color Palette live in FlowCutColorPicker.kt.

/**
 * Pure UI specification for [TextFontSheet], mirroring the universal 4-column square grid
 * density and Fixed Large sheet spacing tokens across all scrolling tools.
 */
object TextFontSheetUiSpec {
    const val GRID_COLUMNS = EditorBottomSheetTokens.GridColumns
    val GRID_SPACING = FilterSheetUiSpec.GRID_SPACING
    val SHEET_HORIZONTAL_PADDING = FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING
    val SHEET_TOP_PADDING = FilterSheetUiSpec.SHEET_TOP_PADDING
    val SHEET_BOTTOM_PADDING = FilterSheetUiSpec.SHEET_BOTTOM_PADDING
    val SECTION_SPACING = FilterSheetUiSpec.SECTION_SPACING
    const val WRAP_CONTENT_HEIGHT = true
}

/**
 * 2. TextFontSheet:
 * - Compact 5-column vertical grid where each font is rendered inside its own square box.
 * - Maximizes visible font count with tight spacing and zero unused bottom chrome.
 * - Includes compact (+ Import) custom .ttf/.otf font import action in the bottom bar.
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

    val fontCategories = remember { listOf("All", "Sans", "Serif", "Script", "Mono", "Custom") }
    var activeCategory by remember {
        mutableStateOf(if (initialCustomFontPath.isNotEmpty()) "Custom" else "All")
    }

    val filteredCustomFonts = remember(validCustomFonts, activeCategory) {
        if (activeCategory == "All" || activeCategory == "Custom") validCustomFonts else emptyList()
    }
    val filteredBuiltInPresets = remember(builtInPresets, activeCategory) {
        when (activeCategory) {
            "All" -> builtInPresets
            "Sans" -> builtInPresets.filter {
                it.id in setOf(
                    "Roboto-Medium", "Roboto-Black", "BEBAS", "Condensed",
                    "Aileron", "Roboto-Thin", "Roboto-Italic", "SmallCaps"
                )
            }
            "Serif" -> builtInPresets.filter { it.id.startsWith("Serif-") }
            "Script" -> builtInPresets.filter { it.id in setOf("PermanentMarker", "Cursive") }
            "Mono" -> builtInPresets.filter { it.id in setOf("Monospace", "Mono-Bold", "Slab-Mono") }
            else -> emptyList()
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

    val colors = FlowCutTheme.colors

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = TextFontSheetUiSpec.WRAP_CONTENT_HEIGHT,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = 4.dp,
                    bottom = TextFontSheetUiSpec.SHEET_BOTTOM_PADDING
                )
        ) {
            // Top Menu Bar matching Animation Bottom Sheet (Import + | Categories | ✓)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EditorBottomSheetTokens.ActionBarHeight)
                    .padding(horizontal = TextFontSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable(onClick = onPickCustomFont),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "Import Custom Font",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(colors.border)
                )
                Spacer(modifier = Modifier.width(10.dp))

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    fontCategories.forEach { category ->
                        val selected = activeCategory == category
                        val hasCustomDot = category == "Custom" && validCustomFonts.isNotEmpty()
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clickable { activeCategory = category }
                                .padding(horizontal = 2.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = category,
                                    color = if (selected) colors.textPrimary else colors.textSecondary,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                if (hasCustomDot) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(5.dp)
                                            .clip(CircleShape)
                                            .background(colors.accent)
                                    )
                                }
                            }
                            if (selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(24.dp)
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(1.5.dp))
                                        .background(colors.accent)
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable { onDone(selectedFontName, selectedCustomPath) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Apply Font",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.border
            )

            Spacer(modifier = Modifier.height(8.dp))

            if (filteredCustomFonts.isEmpty() && filteredBuiltInPresets.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = TextFontSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "No custom fonts imported yet",
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center
                        )
                        EditorSheetToggleChip(
                            label = "Import Font",
                            selected = false,
                            icon = Icons.Default.Add,
                            onClick = onPickCustomFont
                        )
                    }
                }
            } else {
                // 4-Column Vertical Grid of uniform square font boxes
                LazyVerticalGrid(
                    columns = GridCells.Fixed(TextFontSheetUiSpec.GRID_COLUMNS),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(
                        horizontal = TextFontSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                        vertical = 2.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(TextFontSheetUiSpec.GRID_SPACING),
                    verticalArrangement = Arrangement.spacedBy(TextFontSheetUiSpec.GRID_SPACING)
                ) {
                    items(
                        items = filteredCustomFonts,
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
                        items = filteredBuiltInPresets,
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
}

@Composable
private fun FontGridBox(
    previewGlyph: String,
    displayName: String,
    typeface: android.graphics.Typeface,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val colors = FlowCutTheme.colors
    EditorSheetSquareTile(
        isSelected = isSelected,
        onClick = onClick
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = previewGlyph,
                color = if (isSelected) colors.accent else colors.textPrimary,
                fontSize = 20.sp,
                lineHeight = 22.sp,
                fontFamily = FontFamily(typeface),
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = displayName,
                color = if (isSelected) colors.accent else colors.textSecondary,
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
    var activeTab by remember { mutableIntStateOf(0) } // 0: In, 1: Out, 2: Combo
    var showBookmarkedOnly by remember { mutableStateOf(false) }
    var bookmarkedKeys by remember { mutableStateOf(setOf<String>()) }

    val inPresets = remember {
        listOf(
            LayerAnimPreset(0, "None"),
            LayerAnimPreset(1, "Fade In"),
            LayerAnimPreset(2, "Zoom In"),
            LayerAnimPreset(3, "Slide Up"),
            LayerAnimPreset(4, "Slide Down"),
            LayerAnimPreset(5, "Slide Left"),
            LayerAnimPreset(6, "Slide Right"),
            LayerAnimPreset(7, "Bounce In"),
            LayerAnimPreset(8, "Spin In"),
            LayerAnimPreset(9, "Pop In")
        )
    }

    val outPresets = remember {
        listOf(
            LayerAnimPreset(0, "None"),
            LayerAnimPreset(1, "Fade Out"),
            LayerAnimPreset(2, "Zoom Out"),
            LayerAnimPreset(3, "Slide Up"),
            LayerAnimPreset(4, "Slide Down"),
            LayerAnimPreset(5, "Slide Left"),
            LayerAnimPreset(6, "Slide Right"),
            LayerAnimPreset(7, "Spin Out")
        )
    }

    val loopPresets = remember {
        listOf(
            LayerAnimPreset(0, "None"),
            LayerAnimPreset(1, "Pulse"),
            LayerAnimPreset(2, "Shake"),
            LayerAnimPreset(3, "Float"),
            LayerAnimPreset(4, "Spin"),
            LayerAnimPreset(5, "Flash"),
            LayerAnimPreset(6, "Rainbow")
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
    val activeBookmarkedIds = remember(bookmarkedKeys, activeTab) {
        val prefix = "${activeTab}_"
        bookmarkedKeys.mapNotNull { key ->
            if (key.startsWith(prefix)) key.removePrefix(prefix).toIntOrNull() else null
        }.toSet()
    }
    val displayedPresets = remember(currentPresets, showBookmarkedOnly, activeBookmarkedIds) {
        filterAnimationPresets(
            presets = currentPresets,
            showBookmarkedOnly = showBookmarkedOnly,
            bookmarkedIds = activeBookmarkedIds
        )
    }
    val sliderEnabled = (activeTab == 0 && animInType > 0) || (activeTab == 1 && animOutType > 0)
    val currentDurSec = (if (activeTab == 0) animInDurationUs else animOutDurationUs) / 1_000_000.0f

    BackHandler { onCancel() }

    val tabBadgeText = when (activeTab) {
        0 -> "IN"
        1 -> "OUT"
        else -> "COMBO"
    }
    val colors = FlowCutTheme.colors

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = false,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = 4.dp,
                    bottom = LayerAnimationSheetUiSpec.SHEET_BOTTOM_PADDING
                )
        ) {
            AnimationSheetHeader(
                activeTab = activeTab,
                hasIn = animInType > 0,
                hasOut = animOutType > 0,
                hasCombo = animLoopType > 0,
                showBookmarkedOnly = showBookmarkedOnly,
                onBookmarkToggle = { showBookmarkedOnly = !showBookmarkedOnly },
                onTabSelected = { activeTab = it },
                onDone = {
                    onDone(animInType, animInDurationUs, animOutType, animOutDurationUs, animLoopType)
                }
            )

            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.border
            )

            Spacer(modifier = Modifier.height(8.dp))

            // 4-Column Vertical Grid of Uniform Square Preview Boxes with names below
            LazyVerticalGrid(
                columns = GridCells.Fixed(LayerAnimationSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(
                    horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    vertical = 0.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(LayerAnimationSheetUiSpec.GRID_SPACING),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(
                    items = displayedPresets,
                    key = { preset -> "anim:$activeTab:${preset.id}" }
                ) { preset ->
                    val isSelected = currentSelectedPresetId == preset.id
                    val bookmarkKey = "${activeTab}_${preset.id}"
                    AnimationPresetSquareItem(
                        name = preset.name,
                        emblemText = tabBadgeText,
                        isNone = preset.id == 0,
                        isSelected = isSelected,
                        activeTab = activeTab,
                        isBookmarked = bookmarkKey in bookmarkedKeys,
                        onLongClick = {
                            bookmarkedKeys = if (bookmarkKey in bookmarkedKeys) {
                                bookmarkedKeys - bookmarkKey
                            } else {
                                bookmarkedKeys + bookmarkKey
                            }
                        },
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

            Spacer(modifier = Modifier.height(LayerAnimationSheetUiSpec.SECTION_SPACING))
            AnimationDurationSliderBar(
                valueSec = currentDurSec.coerceIn(0.1f, 2.0f),
                valueRange = 0.1f..2.0f,
                enabled = sliderEnabled,
                onValueChange = { newSec ->
                    val newUs = (newSec * 1_000_000L).toLong()
                    if (activeTab == 0) {
                        animInDurationUs = newUs
                    } else if (activeTab == 1) {
                        animOutDurationUs = newUs
                    }
                    notifyChange()
                }
            )
        }
    }
}

/**
 * Pure UI specification for [TextAdjustSheet], enforcing clean zero-box inactive controls,
 * selective highlighting on active/selected states, and full Control Bar ceiling height.
 */
object TextAdjustSheetUiSpec {
    const val WRAP_CONTENT_HEIGHT = false
    const val SHOW_UNSELECTED_ALIGNMENT_BOX = false
    const val SHOW_UNSELECTED_FORMAT_BOX = false
    val FORMAT_TOGGLE_HEIGHT = 46.dp
    val HORIZONTAL_GAP = 8.dp
}

/**
 * 4. TextAdjustSheet:
 * - Compact edge-to-edge layout matching Font, Color, and Animation sheets with zero dead space.
 * - Top: Text Alignment options (Left, Center, Right) + 3 sliders in order (Line, Character, Opacity).
 * - Bottom: 4 Formatting toggle buttons — Bold (B), Italic (I), Underline (U), Uppercase (AA),
 *   highlighted with a background box ONLY when active.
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

    val colors = FlowCutTheme.colors

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = TextAdjustSheetUiSpec.WRAP_CONTENT_HEIGHT,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.ControlSpacing)
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                val useEvenDistribution = maxHeight >= 210.dp
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = maxHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = if (useEvenDistribution) {
                        Arrangement.SpaceBetween
                    } else {
                        Arrangement.spacedBy(EditorBottomSheetTokens.ControlSpacing)
                    }
                ) {
                    // 1. Alignment Options Row (Left | Center | Right) — selected-only highlight
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(TextAdjustSheetUiSpec.HORIZONTAL_GAP)
                    ) {
                        val aligns = listOf(
                            Triple(0, "Left", Icons.AutoMirrored.Filled.FormatAlignLeft),
                            Triple(1, "Center", Icons.Default.FormatAlignCenter),
                            Triple(2, "Right", Icons.AutoMirrored.Filled.FormatAlignRight)
                        )
                        aligns.forEach { (alignVal, alignLabel, icon) ->
                            EditorSheetCategoryTab(
                                selected = textAlign == alignVal,
                                label = alignLabel,
                                icon = icon,
                                onClick = {
                                    textAlign = alignVal
                                    notifyChange()
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    // 2. Line Slider
                    EditorSheetSliderRow(
                        label = "Line",
                        value = lineSpacing,
                        valueRange = 0.55f..2.80f,
                        valueText = String.format(Locale.US, "%.1fx", lineSpacing),
                        labelWidth = 74.dp,
                        valueWidth = 44.dp,
                        accentValueText = true,
                        onValueChange = {
                            lineSpacing = it
                            notifyChange()
                        }
                    )

                    // 3. Character Slider
                    EditorSheetSliderRow(
                        label = "Character",
                        value = letterSpacing,
                        valueRange = -0.08f..1.40f,
                        valueText = "${(letterSpacing * 100).roundToInt()}%",
                        labelWidth = 74.dp,
                        valueWidth = 44.dp,
                        accentValueText = true,
                        onValueChange = {
                            letterSpacing = it
                            notifyChange()
                        }
                    )

                    // 4. Opacity Slider
                    EditorSheetSliderRow(
                        label = "Opacity",
                        value = textAlpha,
                        valueRange = 0.0f..1.0f,
                        valueText = "${(textAlpha * 100).roundToInt()}%",
                        labelWidth = 74.dp,
                        valueWidth = 44.dp,
                        accentValueText = true,
                        onValueChange = {
                            textAlpha = it
                            notifyChange()
                        }
                    )

                    // 5. Formatting Toggles — Bold (B), Italic (I), Underline (U), Uppercase (AA)
                    // Clean transparent surface when inactive; highlight box shown ONLY when active.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(TextAdjustSheetUiSpec.HORIZONTAL_GAP)
                    ) {
                        val toggles = listOf(
                            Triple("B", "Bold", isBold),
                            Triple("I", "Italic", isItalic),
                            Triple("U", "Underline", isUnderline),
                            Triple("AA", "Uppercase", isUppercase)
                        )
                        toggles.forEachIndexed { idx, (symbol, caption, active) ->
                            val showBox = EditorBottomSheetMath.shouldShowControlBackground(isSelected = active)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(TextAdjustSheetUiSpec.FORMAT_TOGGLE_HEIGHT)
                                    .clip(FlowCutShapes.Control)
                                    .then(
                                        if (showBox) {
                                            Modifier
                                                .background(colors.bgAccent)
                                                .border(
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
                                    .clickable {
                                        when (idx) {
                                            0 -> isBold = !isBold
                                            1 -> isItalic = !isItalic
                                            2 -> isUnderline = !isUnderline
                                            3 -> isUppercase = !isUppercase
                                        }
                                        notifyChange()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = symbol,
                                        color = if (active) colors.accent else colors.textPrimary,
                                        fontSize = if (idx == 3) 14.sp else 15.sp,
                                        lineHeight = 17.sp,
                                        fontWeight = if (active || idx == 0 || idx == 3) FontWeight.Bold else FontWeight.SemiBold,
                                        fontStyle = if (idx == 1) FontStyle.Italic else FontStyle.Normal,
                                        textDecoration = if (idx == 2) TextDecoration.Underline else TextDecoration.None
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = caption,
                                        color = if (active) colors.accent else colors.textSecondary,
                                        fontSize = 9.5.sp,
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

            EditorSheetBottomBar(
                title = "Adjust",
                onLeadingClick = onCancel,
                onConfirm = {
                    onDone(textAlign, letterSpacing, lineSpacing, textAlpha, isBold, isItalic, isUnderline, isUppercase)
                }
            )
        }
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
    onWakePreview: () -> Unit = {},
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
                RenderStateStore.setClipFilter(id, presetId, intensity)
            } else {
                RenderStateStore.setClipFilter(id, orig.filterPresetId, orig.filterIntensity)
            }
        }
        onWakePreview()
    }

    val handleClose = {
        if (!isCommitted) {
            RenderStateStore.clearLiveFilterOverride()
            onWakePreview()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        RenderStateStore.clearLiveFilterOverride()
        onCommitSingleFilter(targetClipIndex, selectedPresetId, currentIntensity)
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                RenderStateStore.clearLiveFilterOverride()
                onWakePreview()
            }
        }
    }

    FilterGridBottomSheet(
        selectedPresetId = selectedPresetId,
        onSelectPreset = { preset ->
            selectedPresetId = preset.id
            applyLive(preset.id, currentIntensity)
        },
        onDismiss = handleClose,
        onConfirmClick = handleDone,
        modifier = modifier
    )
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
    onWakePreview: () -> Unit = {},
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
        RenderStateStore.setClipEffect(clip.id, presetId, intensity)
        onWakePreview()
    }

    val handleClose = {
        if (!isCommitted) {
            RenderStateStore.clearLiveFilterOverride(clip.id)
            onWakePreview()
        }
        onDismiss()
    }

    val handleDone = {
        isCommitted = true
        RenderStateStore.clearLiveFilterOverride(clip.id)
        onCommitSingleEffect(targetClipIndex, selectedPresetId, currentIntensity)
        onDismiss()
    }

    BackHandler { handleClose() }

    DisposableEffect(Unit) {
        onDispose {
            if (!isCommitted) {
                RenderStateStore.clearLiveFilterOverride(clip.id)
                onWakePreview()
            }
        }
    }

    EffectGridBottomSheet(
        selectedPresetId = selectedPresetId,
        onSelectPreset = { preset ->
            selectedPresetId = preset.id
            applyLive(preset.id, currentIntensity)
        },
        onDismiss = handleClose,
        onConfirmClick = handleDone,
        modifier = modifier
    )
}

/**
 * Pure UI specification for [PipMaskSheet], aligning grid density, padding,
 * selective highlighting, and wrap-content height with the rest of the editor's polished sheets.
 */
object MaskSheetUiSpec {
    const val GRID_COLUMNS = 5
    const val WRAP_CONTENT_HEIGHT = false
    const val SHOW_UNSELECTED_ITEM_BACKGROUND = false
    val GRID_SPACING = FilterSheetUiSpec.GRID_SPACING
    val SHEET_HORIZONTAL_PADDING = FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING
    val SHEET_TOP_PADDING = FilterSheetUiSpec.SHEET_TOP_PADDING
    val SHEET_BOTTOM_PADDING = FilterSheetUiSpec.SHEET_BOTTOM_PADDING
    val SECTION_SPACING = FilterSheetUiSpec.SECTION_SPACING
}

/**
 * Dedicated PIP Mask BottomSheet matching Animation Bottom Sheet's exact design & structure:
 * - Top Menu Bar (`[Bookmark] | [All] [Shape] [Split] ... [✓]`) + divider
 * - 5-column Square Grid with uniform preview boxes, names below, and crisp white selection border
 * - Bottom Feather slider bar + Invert toggle
 */
@Composable
fun PipMaskSheet(
    initialMaskType: Int,
    initialMaskFeather: Float,
    initialMaskInvert: Boolean,
    onLiveChange: (maskType: Int, feather: Float, invert: Boolean) -> Unit,
    onDone: (maskType: Int, feather: Float, invert: Boolean) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    initialMask: ClipMask? = null,
    onLiveMaskChange: ((ClipMask) -> Unit)? = null,
    onDoneMask: ((ClipMask) -> Unit)? = null
) {
    val startMask = remember(initialMask, initialMaskType, initialMaskFeather, initialMaskInvert) {
        (initialMask ?: ClipMask(
            type = initialMaskType,
            feather = initialMaskFeather,
            invert = initialMaskInvert
        )).sanitized()
    }
    var selectedMaskType by remember(startMask) { mutableIntStateOf(startMask.type) }
    var feather by remember(startMask) { mutableFloatStateOf(startMask.feather.coerceIn(0.0f, 1.0f)) }
    var invert by remember(startMask) { mutableStateOf(startMask.invert) }
    var centerX by remember(startMask) { mutableFloatStateOf(startMask.centerX) }
    var centerY by remember(startMask) { mutableFloatStateOf(startMask.centerY) }
    var maskWidth by remember(startMask) { mutableFloatStateOf(startMask.width) }
    var maskHeight by remember(startMask) { mutableFloatStateOf(startMask.height) }
    var rotationDeg by remember(startMask) { mutableFloatStateOf(startMask.rotationDeg) }
    var cornerRadius by remember(startMask) { mutableFloatStateOf(startMask.cornerRadius) }
    var activeCategory by remember { mutableStateOf("All") }
    var showBookmarkedOnly by remember { mutableStateOf(false) }
    var bookmarkedIds by remember { mutableStateOf(setOf<Int>()) }

    fun currentMask(): ClipMask = ClipMask(
        type = selectedMaskType,
        feather = feather,
        invert = invert,
        centerX = centerX,
        centerY = centerY,
        width = maskWidth,
        height = maskHeight,
        rotationDeg = rotationDeg,
        cornerRadius = cornerRadius
    ).sanitized()

    fun notifyChange() {
        val m = currentMask()
        onLiveMaskChange?.invoke(m)
        onLiveChange(m.type, m.feather, m.invert)
    }

    fun handleDone() {
        val m = currentMask()
        onDoneMask?.invoke(m)
        onDone(m.type, m.feather, m.invert)
    }

    fun handleReset() {
        selectedMaskType = ClipMask.TYPE_NONE
        feather = ClipMask.DEFAULT.feather
        invert = ClipMask.DEFAULT.invert
        centerX = ClipMask.DEFAULT.centerX
        centerY = ClipMask.DEFAULT.centerY
        maskWidth = ClipMask.DEFAULT.width
        maskHeight = ClipMask.DEFAULT.height
        rotationDeg = ClipMask.DEFAULT.rotationDeg
        cornerRadius = ClipMask.DEFAULT.cornerRadius
        if (activeCategory == "Adjust") activeCategory = "All"
        notifyChange()
    }

    BackHandler { onCancel() }

    val colors = FlowCutTheme.colors

    val maskShapes = remember {
        listOf(
            Triple(0, "None", Icons.Default.Block),
            Triple(1, "Circle", Icons.Default.Circle),
            Triple(2, "Rect", Icons.Default.CropSquare),
            Triple(3, "Heart", Icons.Default.Favorite),
            Triple(4, "Star", Icons.Default.Star),
            Triple(5, "Linear", Icons.Default.Splitscreen),
            Triple(6, "Mirror", Icons.Default.ViewAgenda)
        )
    }

    val categories = remember { listOf("All", "Shape", "Split", "Adjust") }
    val activeSelectionCategory = when (selectedMaskType) {
        1, 2, 3, 4 -> "Shape"
        5, 6 -> "Split"
        else -> null
    }
    val displayedShapes = remember(maskShapes, activeCategory, showBookmarkedOnly, bookmarkedIds) {
        val noneItem = maskShapes.firstOrNull { it.first == 0 }
        val nonNone = maskShapes.filter { it.first != 0 }
        val catFiltered = when (activeCategory) {
            "Shape" -> nonNone.filter { it.first in setOf(1, 2, 3, 4) }
            "Split" -> nonNone.filter { it.first in setOf(5, 6) }
            else -> nonNone
        }
        val finalList = if (showBookmarkedOnly) {
            catFiltered.filter { it.first in bookmarkedIds }
        } else {
            catFiltered
        }
        if (noneItem != null) listOf(noneItem) + finalList else finalList
    }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = MaskSheetUiSpec.WRAP_CONTENT_HEIGHT,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = 4.dp,
                    bottom = LayerAnimationSheetUiSpec.SHEET_BOTTOM_PADDING
                )
        ) {
            // Top Menu Bar matching Animation Bottom Sheet header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EditorBottomSheetTokens.ActionBarHeight)
                    .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable { showBookmarkedOnly = !showBookmarkedOnly },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (showBookmarkedOnly) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                        contentDescription = "Bookmarked Masks",
                        tint = if (showBookmarkedOnly) colors.accent else colors.textSecondary,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(colors.border)
                )
                Spacer(modifier = Modifier.width(10.dp))

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    categories.forEach { category ->
                        val selected = activeCategory == category
                        val enabled = category != "Adjust" || selectedMaskType > 0
                        val hasActiveDot = category != "All" && category != "Adjust" && activeSelectionCategory == category
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .alpha(if (enabled) 1f else 0.42f)
                                .then(if (enabled) Modifier.clickable { activeCategory = category } else Modifier)
                                .padding(horizontal = 2.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = category,
                                    color = if (selected) colors.textPrimary else colors.textSecondary,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                if (hasActiveDot) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(5.dp)
                                            .clip(CircleShape)
                                            .background(colors.accent)
                                    )
                                }
                            }
                            if (selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(24.dp)
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(1.5.dp))
                                        .background(colors.accent)
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(FlowCutShapes.Control)
                        .alpha(if (selectedMaskType > 0) 1f else 0.42f)
                        .then(if (selectedMaskType > 0) Modifier.clickable { handleReset() } else Modifier),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Reset Mask",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Spacer(modifier = Modifier.width(4.dp))

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable { handleDone() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Apply Mask",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.border
            )

            Spacer(modifier = Modifier.height(8.dp))

            if (activeCategory == "Adjust" && selectedMaskType > 0) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MaskGeometrySliderRow(
                        label = "Width",
                        value = maskWidth,
                        valueRange = 0.1f..1.8f,
                        valueText = "${(maskWidth * 100f).roundToInt()}%",
                        onValueChange = { maskWidth = it; notifyChange() }
                    )
                    MaskGeometrySliderRow(
                        label = "Height",
                        value = maskHeight,
                        valueRange = 0.1f..1.8f,
                        valueText = "${(maskHeight * 100f).roundToInt()}%",
                        onValueChange = { maskHeight = it; notifyChange() }
                    )
                    MaskGeometrySliderRow(
                        label = "Pos X",
                        value = centerX,
                        valueRange = 0.0f..1.0f,
                        valueText = "${((centerX - 0.5f) * 200f).roundToInt()}%",
                        onValueChange = { centerX = it; notifyChange() }
                    )
                    MaskGeometrySliderRow(
                        label = "Pos Y",
                        value = centerY,
                        valueRange = 0.0f..1.0f,
                        valueText = "${((centerY - 0.5f) * 200f).roundToInt()}%",
                        onValueChange = { centerY = it; notifyChange() }
                    )
                    MaskGeometrySliderRow(
                        label = "Rotate",
                        value = rotationDeg,
                        valueRange = -180f..180f,
                        valueText = "${rotationDeg.roundToInt()}°",
                        onValueChange = { rotationDeg = it; notifyChange() }
                    )
                    if (selectedMaskType == ClipMask.TYPE_RECT) {
                        MaskGeometrySliderRow(
                            label = "Corner",
                            value = cornerRadius,
                            valueRange = 0.0f..1.0f,
                            valueText = "${(cornerRadius * 100f).roundToInt()}%",
                            onValueChange = { cornerRadius = it; notifyChange() }
                        )
                    }
                }
            } else {
                // 5-Column Square Grid matching Animation Bottom Sheet's item styling
                LazyVerticalGrid(
                    columns = GridCells.Fixed(MaskSheetUiSpec.GRID_COLUMNS),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(
                        horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                        vertical = 0.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(LayerAnimationSheetUiSpec.GRID_SPACING),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(displayedShapes, key = { it.first }) { (typeId, label, icon) ->
                        AnimationPresetSquareItem(
                            name = label,
                            emblemText = "",
                            isNone = typeId == 0,
                            isSelected = selectedMaskType == typeId,
                            customIcon = icon,
                            isBookmarked = typeId in bookmarkedIds,
                            onLongClick = {
                                bookmarkedIds = if (typeId in bookmarkedIds) {
                                    bookmarkedIds - typeId
                                } else {
                                    bookmarkedIds + typeId
                                }
                            },
                            onClick = {
                                selectedMaskType = typeId
                                notifyChange()
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(LayerAnimationSheetUiSpec.SECTION_SPACING))

            // Bottom Control Bar: Soft Feather Slider (0..100%) + Invert Toggle
            val featherEnabled = selectedMaskType > 0
            val featherPct = (feather.coerceIn(0f, 1f) * 100f).roundToInt()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .alpha(if (featherEnabled) 1f else 0.42f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Feather",
                        color = colors.textSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(46.dp)
                    )
                    FlowCutSlider(
                        value = feather.coerceIn(0f, 1f),
                        onValueChange = { norm ->
                            feather = norm.coerceIn(0f, 1f)
                            notifyChange()
                        },
                        valueRange = 0f..1f,
                        enabled = featherEnabled,
                        valueLabel = "$featherPct%",
                        showValueBubble = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "$featherPct%",
                        color = colors.textPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(36.dp)
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                EditorSheetToggleChip(
                    label = "Invert",
                    selected = invert,
                    onClick = {
                        if (featherEnabled) {
                            invert = !invert
                            notifyChange()
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun MaskGeometrySliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit
) {
    val colors = FlowCutTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = colors.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(52.dp)
        )
        FlowCutSlider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            valueLabel = valueText,
            showValueBubble = true,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = valueText,
            color = colors.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(42.dp)
        )
    }
}

/**
 * Layer Blend Mode & Opacity BottomSheet for Video PiP, Image, Sticker, and Text overlays.
 * Supports all 8 GLES 3.0 blend modes with live canvas preview, Reset, Undo/Redo on confirm,
 * and clean Cancel revert.
 */
@Composable
fun BlendModeSheet(
    initialBlendMode: BlendMode,
    initialOpacity: Float,
    onLiveChange: (BlendMode, Float) -> Unit,
    onDone: (BlendMode, Float) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedMode by remember(initialBlendMode) { mutableStateOf(initialBlendMode) }
    var opacity by remember(initialOpacity) { mutableFloatStateOf(initialOpacity.coerceIn(0f, 1f)) }
    val colors = FlowCutTheme.colors

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = onCancel,
        wrapContentHeight = true,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    top = 4.dp,
                    bottom = LayerAnimationSheetUiSpec.SHEET_BOTTOM_PADDING
                )
        ) {
            // Top bar: Reset | Title | Confirm
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EditorBottomSheetTokens.ActionBarHeight)
                    .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable {
                            selectedMode = BlendMode.NORMAL
                            opacity = 1.0f
                            onLiveChange(selectedMode, opacity)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Reset Blend Mode",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Text(
                    text = "Blend",
                    color = colors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(FlowCutShapes.Control)
                        .clickable { onDone(selectedMode, opacity) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Apply Blend Mode",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = colors.border
            )

            Spacer(modifier = Modifier.height(12.dp))

            // 8 Blend Mode Chips (2 clean 4-column rows for instant single-tap comparison)
            val modes = remember { BlendMode.entries.toList() }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                modes.chunked(4).forEach { rowModes ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowModes.forEach { mode ->
                            val isSelected = selectedMode == mode
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (isSelected) colors.accent.copy(alpha = 0.16f)
                                        else colors.surface2
                                    )
                                    .border(
                                        width = if (isSelected) 1.5.dp else 0.5.dp,
                                        color = if (isSelected) colors.accent else colors.border,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .clickable {
                                        selectedMode = mode
                                        onLiveChange(selectedMode, opacity)
                                    }
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = mode.label,
                                    color = if (isSelected) colors.textPrimary else colors.textSecondary,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Live Opacity Slider (0%..100%)
            val opacityPct = (opacity * 100f).roundToInt()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = LayerAnimationSheetUiSpec.SHEET_HORIZONTAL_PADDING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Opacity",
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.width(52.dp)
                )
                FlowCutSlider(
                    value = opacity,
                    onValueChange = { next ->
                        opacity = next.coerceIn(0f, 1f)
                        onLiveChange(selectedMode, opacity)
                    },
                    valueRange = 0f..1f,
                    valueLabel = "$opacityPct%",
                    showValueBubble = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "$opacityPct%",
                    color = colors.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.width(40.dp)
                )
            }
        }
    }
}

/**
 * Dedicated PIP Crop BottomSheet matching the Ratio & Main Crop BottomSheets:
 * - 5-column square grid with Original, Custom (manual free crop), and all AspectRatioMode presets
 * - Precision manual edge trim sliders (Left, Top, Right, Bottom) shown when Custom Crop is active
 * - Clean unselected tiles and wrap-content height with zero wasted space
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

    val initiallyUncropped = remember(initialCropLeft, initialCropTop, initialCropRight, initialCropBottom) {
        kotlin.math.abs(initialCropLeft) < 0.005f &&
            kotlin.math.abs(initialCropTop) < 0.005f &&
            kotlin.math.abs(1f - initialCropRight) < 0.005f &&
            kotlin.math.abs(1f - initialCropBottom) < 0.005f
    }
    var selectedMode by remember {
        mutableStateOf<AspectRatioMode?>(if (initiallyUncropped) AspectRatioMode.ORIGINAL else null)
    }

    val otherRatios = remember { AspectRatioMode.entries.filter { it != AspectRatioMode.ORIGINAL } }

    fun notifyChange() {
        onLiveChange(cropLeft, cropTop, cropRight, cropBottom)
    }

    fun applyPreset(mode: AspectRatioMode) {
        selectedMode = mode
        if (mode == AspectRatioMode.ORIGINAL) {
            cropLeft = 0.0f
            cropTop = 0.0f
            cropRight = 1.0f
            cropBottom = 1.0f
            notifyChange()
            return
        }
        val targetAspect = if (mode.aspect > 0f) {
            mode.aspect
        } else {
            mode.ratioWidth.toFloat() / mode.ratioHeight.toFloat().coerceAtLeast(1f)
        }
        val isRotSwapped = (rotation == 90 || rotation == 270)
        val rawW = if (intrinsicWidth > 0) intrinsicWidth.toFloat() else 1080f
        val rawH = if (intrinsicHeight > 0) intrinsicHeight.toFloat() else 1920f
        val mediaW = if (isRotSwapped) rawH else rawW
        val mediaH = if (isRotSwapped) rawW else rawH
        val mediaAspect = mediaW / mediaH

        if (mediaAspect > targetAspect) {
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

    // Build unified 4-column grid entries: Original, then all aspect ratio presets
    val gridItems = remember(otherRatios) {
        buildList<AspectRatioMode> {
            add(AspectRatioMode.ORIGINAL)
            addAll(otherRatios)
        }
    }

    BackHandler { onCancel() }

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = CropSheetUiSpec.WRAP_CONTENT_HEIGHT,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = CropSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    end = CropSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    top = CropSheetUiSpec.SHEET_TOP_PADDING,
                    bottom = CropSheetUiSpec.SHEET_BOTTOM_PADDING
                ),
            verticalArrangement = Arrangement.spacedBy(CropSheetUiSpec.SECTION_SPACING)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(CropSheetUiSpec.SECTION_SPACING)
            ) {
                // 4-Column Square Grid (Original + all Aspect Ratio options)
                val rows = remember(gridItems) { gridItems.chunked(CropSheetUiSpec.GRID_COLUMNS) }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(CropSheetUiSpec.GRID_SPACING)
                ) {
                    rows.forEach { rowEntries ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(CropSheetUiSpec.GRID_SPACING)
                        ) {
                            rowEntries.forEach { entry ->
                                AspectRatioSquareTile(
                                    mode = entry,
                                    isSelected = selectedMode == entry,
                                    onClick = { applyPreset(entry) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            repeat(CropSheetUiSpec.GRID_COLUMNS - rowEntries.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            EditorSheetBottomBar(
                title = "Crop",
                badgeText = selectedMode?.label,
                onLeadingClick = onCancel,
                onConfirm = { onDone(cropLeft, cropTop, cropRight, cropBottom) },
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "Reset",
                        selected = false,
                        icon = Icons.Default.Refresh,
                        onClick = { applyPreset(AspectRatioMode.ORIGINAL) }
                    )
                }
            )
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
        wrapContentHeight = true,
        allowBackgroundInteraction = true,
        applyImePadding = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.ControlSpacing)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.ControlSpacing)
            ) {
                // Unified RGB Color Control + Top Color Palette
                FlowCutRgbColorControl(
                    colorArgb = selectedColorArgb,
                    onColorChange = { nextArgb ->
                        selectedColorArgb = nextArgb
                        if (!chromaEnabled) chromaEnabled = true
                        notifyChange()
                    },
                    verticalSpacing = 8.dp
                )

                // Intensity Slider (Threshold: 0.0f..0.8f)
                EditorSheetSliderRow(
                    label = "Intensity",
                    value = threshold / 0.8f,
                    onValueChange = { norm ->
                        threshold = norm * 0.8f
                        notifyChange()
                    },
                    valueRange = 0f..1f,
                    valueText = "${(threshold / 0.8f * 100f).roundToInt()}%"
                )

                // Edge Feather Slider (Blend: 0.01f..0.4f)
                EditorSheetSliderRow(
                    label = "Feather",
                    value = (blend - 0.01f) / 0.39f,
                    onValueChange = { norm ->
                        blend = 0.01f + norm * 0.39f
                        notifyChange()
                    },
                    valueRange = 0f..1f,
                    valueText = "${((blend - 0.01f) / 0.39f * 100f).roundToInt()}%"
                )
            }

            EditorSheetBottomBar(
                title = "Cutout",
                onLeadingClick = onCancel,
                onConfirm = { onDone(chromaEnabled, selectedColorArgb, threshold, blend) },
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = if (chromaEnabled) "Active" else "Off",
                        selected = chromaEnabled,
                        onClick = {
                            chromaEnabled = !chromaEnabled
                            notifyChange()
                        }
                    )
                }
            )
        }
    }
}

/**
 * PIP Adjust Sheet — delegates directly to the Main Clip Adjust bottom sheet
 * ([com.flowcut.app.features.filter.ColorAdjustBottomSheet]) so all 12 options, icons,
 * slider behavior, Reset, All, Cancel, and Done are 100% identical between PIP and Main Clip.
 */
@Composable
fun PipAdjustSheet(
    initialAdjust: ClipColorAdjust,
    onLiveChange: (adjust: ClipColorAdjust, applyToAll: Boolean) -> Unit,
    onRevertUncommitted: () -> Unit,
    onDone: (adjust: ClipColorAdjust, applyToAll: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    com.flowcut.app.features.filter.ColorAdjustBottomSheet(
        initialAdjust = initialAdjust,
        onApplyLive = onLiveChange,
        onRevertUncommitted = onRevertUncommitted,
        onConfirm = onDone,
        onDismiss = onDismiss,
        modifier = modifier
    )
}

/**
 * Pure UI specification for [OverlayAdjustSheet] (Sticker Adjust),
 * matching [TextAdjustSheetUiSpec] for Control Bar ceiling height, consistent spacing, and zero dead space.
 */
object OverlayAdjustSheetUiSpec {
    const val WRAP_CONTENT_HEIGHT = false
    val CONTROL_SPACING = EditorBottomSheetTokens.ControlSpacing
    val LABEL_WIDTH = 78.dp
    val VALUE_WIDTH = 46.dp
    const val EVEN_DISTRIBUTION_MIN_HEIGHT_DP = 188f
}

private data class OverlayAdjustSliderSpec(
    val label: String,
    val normalizedValue: Float,
    val valueText: String,
    val onNormalizedChange: (Float) -> Unit
)

/**
 * Overlay Adjust Sheet (Opacity, Brightness, Contrast, Saturation, Clarity, UHD)
 * reaching flush below the Control Bar with evenly distributed compact slider rows.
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

    val bDisplay = (brightness * 100f).roundToInt()
    val cDisplay = ((contrast - 1.0f) * 100f).roundToInt()
    val sDisplay = ((saturation - 1.0f) * 100f).roundToInt()
    val clDisplay = (clarity * 50f).roundToInt()
    val uhdDisplay = (uhd * 100f).roundToInt()

    val sliderSpecs = listOf(
        OverlayAdjustSliderSpec(
            label = "Opacity",
            normalizedValue = opacity,
            valueText = "${(opacity * 100f).roundToInt()}%",
            onNormalizedChange = {
                opacity = it
                notifyChange()
            }
        ),
        OverlayAdjustSliderSpec(
            label = "Brightness",
            normalizedValue = brightness + 0.5f,
            valueText = if (bDisplay > 0) "+$bDisplay%" else "$bDisplay%",
            onNormalizedChange = { norm ->
                brightness = norm - 0.5f
                notifyChange()
            }
        ),
        OverlayAdjustSliderSpec(
            label = "Contrast",
            normalizedValue = (contrast - 0.5f) / 1.3f,
            valueText = if (cDisplay > 0) "+$cDisplay%" else "$cDisplay%",
            onNormalizedChange = { norm ->
                contrast = 0.5f + norm * 1.3f
                notifyChange()
            }
        ),
        OverlayAdjustSliderSpec(
            label = "Saturation",
            normalizedValue = saturation / 2.0f,
            valueText = if (sDisplay > 0) "+$sDisplay%" else "$sDisplay%",
            onNormalizedChange = { norm ->
                saturation = norm * 2.0f
                notifyChange()
            }
        ),
        OverlayAdjustSliderSpec(
            label = "Clarity",
            normalizedValue = (clarity + 1.0f) * 0.5f,
            valueText = if (clDisplay > 0) "+$clDisplay" else "$clDisplay",
            onNormalizedChange = { norm ->
                clarity = (norm * 2.0f - 1.0f).coerceIn(-1.0f, 1.0f)
                notifyChange()
            }
        ),
        OverlayAdjustSliderSpec(
            label = "UHD",
            normalizedValue = uhd,
            valueText = "$uhdDisplay%",
            onNormalizedChange = { norm ->
                uhd = norm.coerceIn(0.0f, 1.0f)
                notifyChange()
            }
        )
    )

    EditorBottomSheet(
        size = sheetSize,
        onDismiss = onCancel,
        wrapContentHeight = OverlayAdjustSheetUiSpec.WRAP_CONTENT_HEIGHT,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(OverlayAdjustSheetUiSpec.CONTROL_SPACING)
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                val useEvenDistribution = maxHeight >= OverlayAdjustSheetUiSpec.EVEN_DISTRIBUTION_MIN_HEIGHT_DP.dp
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (useEvenDistribution) Modifier.heightIn(min = maxHeight) else Modifier)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = if (useEvenDistribution) {
                        Arrangement.SpaceBetween
                    } else {
                        Arrangement.spacedBy(OverlayAdjustSheetUiSpec.CONTROL_SPACING)
                    }
                ) {
                    sliderSpecs.forEach { spec ->
                        EditorSheetSliderRow(
                            label = spec.label,
                            value = spec.normalizedValue,
                            onValueChange = spec.onNormalizedChange,
                            valueRange = 0f..1f,
                            valueText = spec.valueText,
                            labelWidth = OverlayAdjustSheetUiSpec.LABEL_WIDTH,
                            valueWidth = OverlayAdjustSheetUiSpec.VALUE_WIDTH,
                            accentValueText = true
                        )
                    }
                }
            }

            EditorSheetBottomBar(
                title = "Adjust",
                onLeadingClick = onCancel,
                onConfirm = { onDone(opacity, brightness, contrast, saturation, clarity, uhd) },
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "Reset",
                        selected = false,
                        icon = Icons.Default.Refresh,
                        onClick = { resetAll() }
                    )
                }
            )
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

internal object CaptionSheetUiSpec {
    val SHEET_SIZE = EditorSheetSize.LARGE
    const val WRAP_CONTENT_HEIGHT = false
    const val ENABLE_OUTER_SCROLL = false
    const val SHOW_UNNECESSARY_BACKGROUND_BOXES = false
    val TOP_PADDING = 8.dp
    val BOTTOM_PADDING = EditorBottomSheetTokens.BottomPadding
    val SECTION_SPACING = 6.dp
    val UTILITY_BUTTON_HEIGHT = 36.dp
    val PRIMARY_BUTTON_HEIGHT = 40.dp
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

    val colors = FlowCutTheme.colors
    var isScriptFocused by remember { mutableStateOf(false) }
    val scriptScrollState = rememberScrollState()
    val scriptFocusRequester = remember { FocusRequester() }
    val scriptTapInteraction = remember { MutableInteractionSource() }
    val keyboardController = LocalSoftwareKeyboardController.current

    BackHandler(onBack = handleDismiss)

    EditorBottomSheet(
        size = CaptionSheetUiSpec.SHEET_SIZE,
        onDismiss = handleDismiss,
        modifier = modifier,
        wrapContentHeight = CaptionSheetUiSpec.WRAP_CONTENT_HEIGHT,
        scrollContent = CaptionSheetUiSpec.ENABLE_OUTER_SCROLL,
        fitContent = true,
        applyImePadding = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = CaptionSheetUiSpec.TOP_PADDING,
                    bottom = CaptionSheetUiSpec.BOTTOM_PADDING
                ),
            verticalArrangement = Arrangement.spacedBy(CaptionSheetUiSpec.SECTION_SPACING)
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
                    color = if (isSrtMode) colors.accent else colors.textSecondary,
                    fontSize = 11.5.sp,
                    lineHeight = 14.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                if (importErrorMessage != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Error",
                            tint = colors.danger,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = importErrorMessage.orEmpty(),
                            color = colors.danger,
                            fontSize = 11.5.sp,
                            lineHeight = 14.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    when {
                        isImportingFile -> {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                CircularProgressIndicator(
                                    color = colors.accent,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(26.dp)
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "Loading subtitle file...",
                                    color = colors.textPrimary.copy(alpha = 0.85f),
                                    fontSize = 12.sp
                                )
                            }
                        }

                        activeImported != null -> {
                            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                val maxPreviewCues = when {
                                    maxHeight >= 120.dp -> 3
                                    maxHeight >= 88.dp -> 2
                                    else -> 1
                                }
                                Column(modifier = Modifier.fillMaxSize()) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Subtitles,
                                                contentDescription = "SRT File",
                                                tint = colors.accent,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = activeImported.fileName,
                                                    color = colors.textPrimary,
                                                    fontSize = 12.5.sp,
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
                                                    color = colors.textSecondary,
                                                    fontSize = 11.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Text(
                                                text = "Clear",
                                                color = colors.accent,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier
                                                    .clip(FlowCutShapes.Control)
                                                    .clickable {
                                                        importedSrt = null
                                                        importErrorMessage = null
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                            )
                                        }

                                        activeImported.cues.take(maxPreviewCues).forEach { cue ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 1.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = formatCuePreviewTimestamp(cue.startUs),
                                                    color = colors.accent,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(
                                                    text = cue.text.replace('\n', ' '),
                                                    color = colors.textPrimary.copy(alpha = 0.85f),
                                                    fontSize = 11.5.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                            }
                                        }
                                    }
                                    HorizontalDivider(thickness = 1.dp, color = colors.border)
                                }
                            }
                        }

                        else -> {
                            // Script / SRT Input directly on sheet surface (zero unnecessary container boxes)
                            Column(modifier = Modifier.fillMaxSize()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                        .clickable(
                                            interactionSource = scriptTapInteraction,
                                            indication = null
                                        ) {
                                            try {
                                                scriptFocusRequester.requestFocus()
                                            } catch (_: Throwable) {}
                                            keyboardController?.show()
                                        }
                                        .verticalScroll(scriptScrollState)
                                        .padding(vertical = 4.dp)
                                ) {
                                    BasicTextField(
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
                                            .focusRequester(scriptFocusRequester)
                                            .onFocusChanged { isScriptFocused = it.isFocused },
                                        textStyle = TextStyle(
                                            color = colors.textPrimary,
                                            fontSize = 13.5.sp,
                                            lineHeight = 18.sp
                                        ),
                                        cursorBrush = SolidColor(colors.accent),
                                        decorationBox = { innerTextField ->
                                            Box(modifier = Modifier.fillMaxWidth()) {
                                                if (scriptText.isEmpty()) {
                                                    Text(
                                                        text = "Paste script lines or SRT timestamps...\nExample:\n00:00:00,000 --> 00:00:02,500\nWelcome back everyone!",
                                                        color = colors.textMuted,
                                                        fontSize = 12.sp,
                                                        lineHeight = 15.5.sp
                                                    )
                                                }
                                                innerTextField()
                                            }
                                        }
                                    )
                                }
                                HorizontalDivider(
                                    thickness = if (isScriptFocused) 1.5.dp else 1.dp,
                                    color = if (isScriptFocused) colors.accent else colors.border
                                )
                            }
                        }
                    }
                }

                // Utility actions: Import .SRT + Auto-Split Lines (clean borderless controls, zero background boxes)
                val importEnabled = !isImportingFile && !isProcessingAction
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(CaptionSheetUiSpec.UTILITY_BUTTON_HEIGHT),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(FlowCutShapes.Control)
                            .clickable(enabled = importEnabled) {
                                try {
                                    srtPickerLauncher.launch(arrayOf("text/*", "application/x-subrip", "*/*"))
                                } catch (_: Exception) {
                                    val msg = "No file picker available"
                                    importErrorMessage = msg
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.UploadFile,
                            contentDescription = "Import SRT",
                            tint = if (importEnabled) colors.accent else colors.textMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (activeImported != null) "Change .SRT" else "Import .SRT",
                            color = if (importEnabled) colors.accent else colors.textMuted,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }

                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(16.dp)
                            .background(colors.border)
                    )

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(FlowCutShapes.Control)
                            .clickable(enabled = canAutoSplit) {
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Subtitles,
                            contentDescription = "Split Script",
                            tint = if (canAutoSplit) colors.textPrimary else colors.textMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Auto-Split Lines",
                            color = if (canAutoSplit) colors.textPrimary else colors.textMuted,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                val applyCaptionsAction: () -> Unit = {
                    if (canGenerate) {
                        if (activeImported != null && onImportTimedCues != null) {
                            onImportTimedCues(activeImported.cues, true)
                            handleDismiss()
                        } else if (activeImported != null && onGenerateFromText != null) {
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
                    }
                }

                FlowCutGradientButton(
                    onClick = applyCaptionsAction,
                    enabled = canGenerate,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(CaptionSheetUiSpec.PRIMARY_BUTTON_HEIGHT),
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
                        color = if (canGenerate) Color.White else Color.White.copy(alpha = 0.45f),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

            EditorSheetBottomBar(
                title = "Captions & SRT",
                badgeText = if (detectedCount > 0) "$detectedCount" else null,
                onLeadingClick = handleDismiss,
                onConfirm = handleDismiss,
                confirmContentDescription = "Close"
            )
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
        androidx.compose.runtime.mutableIntStateOf(
            MosaicSheetUiSpec.sanitizeStyleId(initialStyle, fallback = 0)
        )
    }
    val preservedIntensity = FilterSheetUiSpec.sanitizeMosaicIntensity(initialIntensity)
    val preservedFeather = FilterSheetUiSpec.sanitizeMosaicFeather(initialFeather)

    BackHandler {
        onLiveUpdate(initialStyle, preservedIntensity, preservedFeather)
        onDismiss()
    }

    val handleCancel = {
        onLiveUpdate(initialStyle, preservedIntensity, preservedFeather)
        onDismiss()
    }
    val handleConfirm = {
        onCommit(style, preservedIntensity, preservedFeather)
        onDismiss()
    }

    MosaicGridBottomSheet(
        selectedStyle = style,
        onSelectPreset = { preset ->
            style = preset.id
            onLiveUpdate(preset.id, preservedIntensity, preservedFeather)
        },
        onDismiss = handleCancel,
        onConfirmClick = handleConfirm
    )
}

/**
 * Pure UI specification for Ratio Bottom Sheets ([AspectRatioSheet], [CanvasRatioSheet]).
 * Uses a 5-column square grid with clean transparent unselected items and wrap-content height
 * so zero unnecessary background boxes or empty vertical space appear.
 */
object RatioSheetUiSpec {
    const val GRID_COLUMNS = FilterSheetUiSpec.GRID_COLUMNS
    const val WRAP_CONTENT_HEIGHT = true
    const val SHOW_UNSELECTED_ITEM_BACKGROUND = false
    val GRID_SPACING = FilterSheetUiSpec.GRID_SPACING
    val SHEET_HORIZONTAL_PADDING = FilterSheetUiSpec.SHEET_HORIZONTAL_PADDING
    val SHEET_TOP_PADDING = FilterSheetUiSpec.SHEET_TOP_PADDING
    val SHEET_BOTTOM_PADDING = FilterSheetUiSpec.SHEET_BOTTOM_PADDING
    val SECTION_SPACING = FilterSheetUiSpec.SECTION_SPACING
}

/**
 * Shared 1:1 square tile for aspect ratio options used across [AspectRatioSheet],
 * [CanvasRatioSheet], [ClipCropSheet], and [PipCropSheet] for 100% consistent visual language.
 */
@Composable
internal fun AspectRatioSquareTile(
    mode: AspectRatioMode,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = FlowCutTheme.colors
    EditorSheetSquareTile(
        isSelected = isSelected,
        onClick = onClick,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 3.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier.size(20.dp),
                contentAlignment = Alignment.Center
            ) {
                val frameAspect = ClipCropMath.frameAspectForIcon(mode)
                val maxDim = 16.dp
                val (mW, mH) = if (frameAspect >= 1f) {
                    maxDim to (maxDim / frameAspect).coerceAtLeast(5.5.dp)
                } else {
                    (maxDim * frameAspect).coerceAtLeast(5.5.dp) to maxDim
                }
                Box(
                    modifier = Modifier
                        .size(mW, mH)
                        .border(
                            width = 1.5.dp,
                            color = if (isSelected) colors.accent else colors.textSecondary,
                            shape = RoundedCornerShape(2.dp)
                        )
                        .background(if (isSelected) colors.accent.copy(alpha = 0.2f) else Color.Transparent)
                )
            }
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = mode.label,
                color = if (isSelected) colors.accent else colors.textPrimary,
                fontSize = 10.5.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            Text(
                text = ClipCropMath.subtitleForAspectRatio(mode),
                color = if (isSelected) colors.textPrimary.copy(alpha = 0.85f) else colors.textSecondary,
                fontSize = 8.sp,
                lineHeight = 9.5.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Dedicated Aspect Ratio BottomSheet.
 * Displays all 13 supported aspect ratios (Original, 9:16, 16:9, 1:1, 4:5, 4:3, 3:4, 5:4, 3:2, 2:3, 2:1, 1:2, 21:9)
 * in a clean 5-column square grid with proportional frame icons, selected-only accent highlight,
 * live preview updates on tile tap, and Cancel (✕) / Done (✓) controls.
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
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = RatioSheetUiSpec.WRAP_CONTENT_HEIGHT,
        allowBackgroundInteraction = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = RatioSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    end = RatioSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    top = RatioSheetUiSpec.SHEET_TOP_PADDING,
                    bottom = RatioSheetUiSpec.SHEET_BOTTOM_PADDING
                ),
            verticalArrangement = Arrangement.spacedBy(RatioSheetUiSpec.SECTION_SPACING)
        ) {
            // 4-Column Square Grid of all 13 Aspect Ratios
            LazyVerticalGrid(
                columns = GridCells.Fixed(RatioSheetUiSpec.GRID_COLUMNS),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = PaddingValues(0.dp),
                horizontalArrangement = Arrangement.spacedBy(RatioSheetUiSpec.GRID_SPACING),
                verticalArrangement = Arrangement.spacedBy(RatioSheetUiSpec.GRID_SPACING)
            ) {
                items(ratios, key = { it.name }) { r ->
                    val isSelected = selectedRatio == r
                    AspectRatioSquareTile(
                        mode = r,
                        isSelected = isSelected,
                        onClick = {
                            selectedRatio = r
                            onRatioChanged(r)
                        }
                    )
                }
            }

            EditorSheetBottomBar(
                title = "Aspect Ratio",
                badgeText = selectedRatio.label,
                onLeadingClick = onCancel,
                onConfirm = { onDone(selectedRatio) }
            )
        }
    }
}

/**
 * Dedicated Aspect Ratio & Canvas Background BottomSheet (Phase 9).
 * - All supported Aspect Ratios in a 5-column square grid matching [AspectRatioSheet]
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

    val colors = FlowCutTheme.colors

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = { onCancel?.invoke() ?: onDismiss() },
        wrapContentHeight = RatioSheetUiSpec.WRAP_CONTENT_HEIGHT,
        allowBackgroundInteraction = true,
        applyImePadding = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = RatioSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    end = RatioSheetUiSpec.SHEET_HORIZONTAL_PADDING,
                    top = RatioSheetUiSpec.SHEET_TOP_PADDING,
                    bottom = RatioSheetUiSpec.SHEET_BOTTOM_PADDING
                ),
            verticalArrangement = Arrangement.spacedBy(RatioSheetUiSpec.SECTION_SPACING)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(RatioSheetUiSpec.SECTION_SPACING)
            ) {
                // Section 1: Aspect Ratio Presets (4-column square grid matching AspectRatioSheet)
                val ratioRows = remember(ratios) { ratios.chunked(RatioSheetUiSpec.GRID_COLUMNS) }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(RatioSheetUiSpec.GRID_SPACING)
                ) {
                    ratioRows.forEach { rowModes ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(RatioSheetUiSpec.GRID_SPACING)
                        ) {
                            rowModes.forEach { r ->
                                AspectRatioSquareTile(
                                    mode = r,
                                    isSelected = selectedRatio == r,
                                    onClick = {
                                        selectedRatio = r
                                        onRatioChanged(r)
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            repeat(RatioSheetUiSpec.GRID_COLUMNS - rowModes.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }

                // Section 2: Canvas Background Fill Tabs (Blur / Color / Gradient)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("Blur", "Color", "Gradient").forEach { tab ->
                        EditorSheetCategoryTab(
                            selected = bgTab == tab,
                            label = tab,
                            onClick = { bgTab = tab },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                when (bgTab) {
                    "Blur" -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val blurLevels = listOf(0.25f, 0.50f, 0.75f, 1.0f)
                            blurLevels.forEachIndexed { idx, lvl ->
                                val isSelected = selectedBg.gradientIndex < 0 && selectedBg.type == BackgroundType.BLUR && kotlin.math.abs(selectedBg.blurLevel - lvl) < 0.05f
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(50.dp)
                                        .clip(FlowCutShapes.Control)
                                        .then(
                                            if (isSelected) {
                                                Modifier
                                                    .background(colors.bgAccent)
                                                    .border(
                                                        width = EditorBottomSheetTokens.SelectionBorderWidth,
                                                        color = colors.accent,
                                                        shape = FlowCutShapes.Control
                                                    )
                                            } else {
                                                Modifier
                                            }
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
                                            color = if (isSelected) colors.accent else colors.textPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = "${(lvl * 100).toInt()}%",
                                            color = colors.textSecondary,
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                    "Color" -> {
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
                            verticalSpacing = 8.dp
                        )
                    }
                    "Gradient" -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.GridSpacing)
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
                                            .size(52.dp)
                                            .background(
                                                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                                                    listOf(topCol, botCol)
                                                ),
                                                shape = FlowCutShapes.Control
                                            )
                                            .border(
                                                width = if (isSelected) EditorBottomSheetTokens.SelectionBorderWidth else EditorBottomSheetTokens.UnselectedBorderWidth,
                                                color = if (isSelected) colors.accent else colors.border,
                                                shape = FlowCutShapes.Control
                                            )
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "G${gIdx + 1}",
                                        color = if (isSelected) colors.accent else colors.textSecondary,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }
            }

            EditorSheetBottomBar(
                title = "Canvas",
                onLeadingClick = { onCancel?.invoke() ?: onDismiss() },
                onConfirm = { onDone?.invoke(selectedRatio, selectedBg) ?: onDismiss() },
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "All",
                        selected = false,
                        onClick = { onApplyBackgroundToAll(selectedBg) }
                    )
                }
            )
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

    val colors = FlowCutTheme.colors

    EditorBottomSheet(
        size = EditorSheetSize.LARGE,
        onDismiss = onCancel,
        wrapContentHeight = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EditorBottomSheetTokens.CompactHorizontalPadding,
                    end = EditorBottomSheetTokens.CompactHorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.SectionSpacing)
        ) {
            // 4-Column Square Grid of Transition Presets
            LazyVerticalGrid(
                columns = GridCells.Fixed(EditorBottomSheetTokens.GridColumns),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = PaddingValues(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.GridSpacing),
                verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.GridSpacing)
            ) {
                items(transitionItems, key = { it.first }) { (mode, name, icon) ->
                    val isSelected = selectedMode == mode
                    EditorSheetSquareTile(
                        isSelected = isSelected,
                        onClick = {
                            val prevMode = selectedMode
                            selectedMode = mode
                            if (mode > 0 && prevMode == 0) {
                                currentDurationMs = defaultDurMs
                            }
                            onTransitionChanged(mode, currentDurationMs)
                        }
                    ) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = name,
                                tint = if (isSelected) colors.accent else colors.textPrimary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = name,
                                color = if (isSelected) colors.accent else colors.textPrimary.copy(alpha = 0.85f),
                                fontSize = 10.sp,
                                lineHeight = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            // Duration Slider Row (Chroma-reference styling)
            EditorSheetSliderRow(
                label = "Duration",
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
                valueText = String.format(java.util.Locale.US, "%.1fs", durSec)
            )

            EditorSheetBottomBar(
                title = "Transition",
                onLeadingClick = { onCancel() },
                onConfirm = { onDone(selectedMode, currentDurationMs) },
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "All",
                        selected = false,
                        onClick = { onApplyToAll(selectedMode, currentDurationMs) }
                    )
                }
            )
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

    val colors = FlowCutTheme.colors

    EditorBottomSheet(
        size = EditorSheetSize.COMPACT,
        onDismiss = onCancel,
        wrapContentHeight = true,
        scrollContent = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EditorBottomSheetTokens.HorizontalPadding,
                    end = EditorBottomSheetTokens.HorizontalPadding,
                    top = EditorBottomSheetTokens.TopPadding,
                    bottom = EditorBottomSheetTokens.BottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(EditorBottomSheetTokens.ControlSpacing)
        ) {
            // Parameter Slider Row (Chroma-reference styling)
            EditorSheetSliderRow(
                label = paramName,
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
                valueText = displayValue,
                labelWidth = 78.dp,
                valueWidth = 46.dp
            )

            // 5 Selectable Parameter Items evenly aligned across full width (selected-only box)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                params.forEach { (idx, name, icon) ->
                    val isSelected = selectedParamIndex == idx
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(54.dp)
                            .clip(FlowCutShapes.Control)
                            .then(
                                if (isSelected) {
                                    Modifier
                                        .background(colors.bgAccent)
                                        .border(
                                            width = EditorBottomSheetTokens.SelectionBorderWidth,
                                            color = colors.accent,
                                            shape = FlowCutShapes.Control
                                        )
                                } else {
                                    Modifier
                                }
                            )
                            .clickable { selectedParamIndex = idx }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = name,
                            tint = if (isSelected) colors.accent else colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = name,
                            color = if (isSelected) colors.accent else colors.textSecondary,
                            fontSize = 10.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            EditorSheetBottomBar(
                title = "Adjust",
                onLeadingClick = { onCancel() },
                onConfirm = { onDone(adjust) },
                leadingExtra = {
                    IconButton(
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
                        modifier = Modifier.size(EditorBottomSheetTokens.ActionIconButtonSize)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reset",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                },
                trailingExtra = {
                    EditorSheetToggleChip(
                        label = "All",
                        selected = false,
                        onClick = { onApplyToAll(adjust) }
                    )
                }
            )
        }
    }
}

