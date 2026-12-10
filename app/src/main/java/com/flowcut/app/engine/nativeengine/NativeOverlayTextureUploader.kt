package com.flowcut.app.engine.nativeengine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.media.ExifInterface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.TextBorderMath
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Zero-GC Overlay GPU Texture Uploader for the C++20 Native Engine (Phase 3B).
 *
 * Rasterizes `TEXT` (preserving full Android Devanagari/Hindi/Emoji/custom fonts/borders/shadows/
 * label pills via `StaticLayout`), `STICKER` (emoji glyph or image), and static `IMAGE` overlays
 * **once on content edit** in Kotlin, pushes the `ARGB_8888` bitmap across the unified JNI gateway
 * (`NativeEngineBridge.uploadOverlayTexture` -> `-ljnigraphics` `AndroidBitmap_lockPixels`), and
 * immediately recycles the temporary Java `Bitmap`.
 *
 * Keyframe, transform, animation, mask, chroma-key, color-adjust, and mosaic edits leave
 * [NativeTimelineSnapshotMapper.computeOverlayContentHash] unchanged and allocate **0 Bitmaps**.
 */
class NativeOverlayTextureUploader(
    private val appContext: Context
) {
    private val lock = Any()
    private val uploadedHashes = HashMap<String, Long>()
    private val typefaceCache = HashMap<String, Typeface>()

    /**
     * Deterministic text layout metrics matching [bakeText] 1:1, used for live preview sizing
     * and real-time Right-Mid Circular Button width/word-wrapping drags.
     */
    data class TextLayoutMetrics(
        val textW: Int,
        val textH: Int,
        val padX: Int,
        val padY: Int,
        val bmpW: Int,
        val bmpH: Int,
        val effScale: Float,
        val minWrapWidthPx: Int,
        val maxWrapWidthPx: Int,
        val effectiveWrapWidthPx: Int,
        val lineCount: Int
    ) {
        val aspectRatio: Float get() = if (bmpH > 0) bmpW.toFloat() / bmpH.toFloat() else 1f
    }

    private data class BakedDims(
        val width: Int,
        val height: Int,
        val contentHash: Long
    )

    companion object {
        private val bakedDimensions = java.util.concurrent.ConcurrentHashMap<String, BakedDims>()
        private val sharedTypefaceCache = HashMap<String, Typeface>()
        private val sharedTypefaceLock = Any()

        /**
         * Thread-safe query returning the exact aspect ratio (width / height) of the currently uploaded
         * GPU texture for [item], or null if not yet uploaded for the item's current content hash.
         */
        fun getBakedAspectRatio(item: OverlayItem): Float? {
            val dims = bakedDimensions[item.id] ?: return null
            if (dims.width <= 0 || dims.height <= 0) return null
            if (dims.contentHash != NativeTimelineSnapshotMapper.computeOverlayContentHash(item)) return null
            return dims.width.toFloat() / dims.height.toFloat()
        }

        private fun resolveSharedTypeface(
            fontName: String,
            customFontPath: String,
            isBold: Boolean,
            isItalic: Boolean
        ): Typeface {
            val style = when {
                isBold && isItalic -> Typeface.BOLD_ITALIC
                isBold -> Typeface.BOLD
                isItalic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            val cacheKey = "$fontName|$customFontPath|$style"
            synchronized(sharedTypefaceLock) {
                sharedTypefaceCache[cacheKey]?.let { return it }
            }
            val resolved: Typeface = run {
                if (customFontPath.isNotEmpty()) {
                    val file = File(customFontPath)
                    if (file.exists()) {
                        try {
                            val tf = Typeface.createFromFile(file)
                            return@run Typeface.create(tf, style)
                        } catch (_: Throwable) {}
                    }
                }
                val boldStyle = if (isItalic) Typeface.BOLD_ITALIC else Typeface.BOLD
                val italicStyle = if (isBold) Typeface.BOLD_ITALIC else Typeface.ITALIC
                when (fontName.lowercase()) {
                    "permanentmarker", "marker", "casual" -> Typeface.create("casual", style)
                    "bebas", "bebas-bold" -> Typeface.create("sans-serif-condensed", boldStyle)
                    "condensed" -> Typeface.create("sans-serif-condensed", style)
                    "condensed-light" -> Typeface.create("sans-serif-condensed-light", style)
                    "aileron" -> Typeface.create("sans-serif", style)
                    "roboto-thin", "thin" -> Typeface.create("sans-serif-thin", style)
                    "roboto-light", "light" -> Typeface.create("sans-serif-light", style)
                    "roboto-black", "heavy" -> Typeface.create("sans-serif-black", style)
                    "roboto-italic", "slant" -> Typeface.create("sans-serif", italicStyle)
                    "serif-bold" -> Typeface.create(Typeface.SERIF, boldStyle)
                    "serif-classic", "serif" -> Typeface.create(Typeface.SERIF, style)
                    "serif-italic", "editorial" -> Typeface.create(Typeface.SERIF, italicStyle)
                    "monospace", "mono" -> Typeface.create(Typeface.MONOSPACE, style)
                    "mono-bold" -> Typeface.create(Typeface.MONOSPACE, boldStyle)
                    "slab-mono", "typewriter" -> Typeface.create("serif-monospace", style)
                    "cursive", "script" -> Typeface.create("cursive", style)
                    "smallcaps", "caps" -> Typeface.create("sans-serif-smallcaps", style)
                    else -> Typeface.create("sans-serif-medium", style)
                }
            }
            synchronized(sharedTypefaceLock) {
                if (sharedTypefaceCache.size >= 64) sharedTypefaceCache.clear()
                sharedTypefaceCache[cacheKey] = resolved
            }
            return resolved
        }

        private fun measureWidestWord(rawText: String, paint: TextPaint): Int {
            var maxWordW = 0f
            var i = 0
            val len = rawText.length
            while (i < len) {
                while (i < len && rawText[i].isWhitespace()) i++
                if (i >= len) break
                val start = i
                while (i < len && !rawText[i].isWhitespace()) i++
                val w = StaticLayout.getDesiredWidth(rawText, start, i, paint)
                if (w > maxWordW) maxWordW = w
            }
            return ceil(maxWordW).toInt()
        }

        /**
         * Measures exact text layout dimensions, wrapping bounds, and line count for [item],
         * matching [bakeText] 1:1. Safe to call on the UI thread during interactive width-wrapping drags.
         */
        fun measureTextLayoutMetrics(
            item: OverlayItem,
            overrideWrapWidthPx: Int? = null,
            maxBitmapDimPx: Int = 2048
        ): TextLayoutMetrics? {
            if (item.type != LayerType.TEXT) return null
            val displayText = if (item.text.isBlank()) "Your Text" else item.text
            val rawText = if (item.isUppercase) displayText.uppercase() else displayText
            if (rawText.isEmpty()) return null

            val typeface = resolveSharedTypeface(item.fontName, item.customFontPath, item.isBold, item.isItalic)
            val alignment = when (item.textAlign) {
                0 -> Layout.Alignment.ALIGN_NORMAL
                2 -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_CENTER
            }
            val lineSpacingMultiplier = item.lineSpacing.coerceIn(0.55f, 2.80f)
            val hasLabel = item.labelAlpha > 0.01f || item.bgStyle in 1..2
            val textPaintFlags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
            val effScale = 1.0f
            val textPaint = TextPaint(textPaintFlags).apply {
                color = 0xFFFFFFFF.toInt()
                textSize = 68f * effScale
                this.typeface = typeface
                letterSpacing = item.letterSpacing.coerceIn(-0.08f, 1.40f)
                isUnderlineText = item.isUnderline
                isFakeBoldText = item.isBold
            }

            val desiredWidth = ceil(StaticLayout.getDesiredWidth(rawText, textPaint)).toInt().coerceAtLeast(1)
            val maxTextW = minOf(1920, maxBitmapDimPx).coerceAtLeast(512)
            val maxWrapW = desiredWidth.coerceIn(1, maxTextW)
            val widestWordW = measureWidestWord(rawText, textPaint)
            val minCharW = ceil(textPaint.textSize * 1.15f).toInt().coerceAtLeast(1)
            val minWrapW = widestWordW
                .coerceAtMost(480.coerceAtLeast(minCharW))
                .coerceAtLeast(minCharW)
                .coerceAtMost(maxWrapW)

            val requestedWrapPx = overrideWrapWidthPx ?: item.intrinsicWidth
            val textW = if (requestedWrapPx > 0) {
                requestedWrapPx.coerceIn(minWrapW, maxWrapW)
            } else {
                maxWrapW
            }

            val layout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, textPaint, textW)
                .setAlignment(alignment)
                .setLineSpacing(0f, lineSpacingMultiplier)
                .setIncludePad(true)
                .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

            val textH = layout.height.coerceAtLeast(1)
            val strokeOffset = TextBorderMath.resolveBorderPaddingPx(item.borderThickness, item.borderAlpha) * effScale
            val padX = if (hasLabel) (64f * effScale).toInt() else (40f * effScale + strokeOffset).toInt()
            val padY = if (hasLabel) (44f * effScale).toInt() else (28f * effScale + strokeOffset).toInt()
            val bmpW = (textW + padX * 2).coerceIn(1, maxBitmapDimPx)
            val bmpH = (textH + padY * 2).coerceIn(1, maxBitmapDimPx)

            return TextLayoutMetrics(
                textW = textW,
                textH = textH,
                padX = padX,
                padY = padY,
                bmpW = bmpW,
                bmpH = bmpH,
                effScale = effScale,
                minWrapWidthPx = minWrapW,
                maxWrapWidthPx = maxWrapW,
                effectiveWrapWidthPx = textW.coerceIn(minWrapW, maxWrapW),
                lineCount = layout.lineCount.coerceAtLeast(1)
            )
        }

        fun measureTextAspectRatio(item: OverlayItem): Float? =
            measureTextLayoutMetrics(item)?.aspectRatio
    }

    /**
     * Synchronizes active graphic overlays (`TEXT`, `STICKER`, `IMAGE`) with C++
     * `NativeOverlayTextureCache`, evicting removed items and uploading only newly added or
     * content-modified overlays.
     */
    fun syncOverlays(
        sessionHandle: Long,
        overlays: List<OverlayItem>,
        maxBitmapDimPx: Int
    ) {
        if (sessionHandle == 0L) return
        val safeMaxDim = maxBitmapDimPx.coerceIn(512, 2048)

        val graphicItems = overlays.asSequence()
            .filter {
                (it.type == LayerType.TEXT ||
                    it.type == LayerType.STICKER ||
                    it.type == LayerType.IMAGE) && it.isValid()
            }
            .toList()

        val activeIds = HashSet<String>(graphicItems.size)
        for (item in graphicItems) {
            activeIds.add(item.id)
        }

        val toUpload = ArrayList<Pair<OverlayItem, Long>>()
        var needsEvict = false
        synchronized(lock) {
            val iter = uploadedHashes.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key !in activeIds) {
                    iter.remove()
                    needsEvict = true
                }
            }
            for (item in graphicItems) {
                val hash = NativeTimelineSnapshotMapper.computeOverlayContentHash(item)
                if (hash != 0L && uploadedHashes[item.id] != hash) {
                    toUpload.add(item to hash)
                }
            }
        }

        if (needsEvict) {
            bakedDimensions.keys.retainAll(activeIds)
            NativeEngineBridge.evictUnusedOverlayTextures(sessionHandle, activeIds.toTypedArray())
        }

        for ((item, hash) in toUpload) {
            val bmp = rasterizeOverlay(item, safeMaxDim) ?: continue
            val bmpW = bmp.width
            val bmpH = bmp.height
            val uploaded = try {
                NativeEngineBridge.uploadOverlayTexture(sessionHandle, item.id, hash, bmp)
            } finally {
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
            if (uploaded) {
                bakedDimensions[item.id] = BakedDims(bmpW, bmpH, hash)
                synchronized(lock) {
                    uploadedHashes[item.id] = hash
                }
            }
        }
    }

    /**
     * Rasterizes active graphic overlays (`TEXT`, `STICKER`, `IMAGE`) once at full export resolution
     * (up to 2048px) and uploads them directly into an isolated C++ export session's texture cache,
     * immediately recycling every temporary Java Bitmap.
     */
    fun uploadToExportSession(
        exportHandle: Long,
        overlays: List<OverlayItem>,
        maxBitmapDimPx: Int = 2048
    ): Int {
        if (exportHandle == 0L) return 0
        val safeMaxDim = maxBitmapDimPx.coerceIn(512, 2048)
        var uploadedCount = 0
        for (item in overlays) {
            if (!item.isValid()) continue
            if (item.type != LayerType.TEXT &&
                item.type != LayerType.STICKER &&
                item.type != LayerType.IMAGE
            ) {
                continue
            }
            val hash = NativeTimelineSnapshotMapper.computeOverlayContentHash(item)
            if (hash == 0L) continue
            val bmp = rasterizeOverlay(item, safeMaxDim) ?: continue
            val ok = try {
                NativeEngineBridge.exportUploadOverlayTexture(exportHandle, item.id, hash, bmp)
            } finally {
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
            if (ok) uploadedCount++
        }
        return uploadedCount
    }

    /** Clears tracked content hashes (e.g. on `suspendForExport()` or `release()`). */
    fun reset() {
        synchronized(lock) {
            uploadedHashes.clear()
        }
    }

    private fun rasterizeOverlay(item: OverlayItem, maxBitmapDimPx: Int): Bitmap? = try {
        when (item.type) {
            LayerType.TEXT -> bakeText(item, maxBitmapDimPx)
            LayerType.STICKER -> bakeSticker(item, maxBitmapDimPx)
            LayerType.IMAGE -> bakeImage(item.mediaPath, maxBitmapDimPx)
            else -> null
        }
    } catch (_: Throwable) {
        null
    }

    private fun resolveTypeface(
        fontName: String,
        customFontPath: String,
        isBold: Boolean,
        isItalic: Boolean
    ): Typeface {
        val style = when {
            isBold && isItalic -> Typeface.BOLD_ITALIC
            isBold -> Typeface.BOLD
            isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val cacheKey = "$fontName|$customFontPath|$style"
        synchronized(lock) {
            typefaceCache[cacheKey]?.let { return it }
        }

        val resolved: Typeface = run {
            if (customFontPath.isNotEmpty()) {
                val file = File(customFontPath)
                if (file.exists()) {
                    try {
                        val tf = Typeface.createFromFile(file)
                        return@run Typeface.create(tf, style)
                    } catch (_: Throwable) {}
                }
            }
            val boldStyle = if (isItalic) Typeface.BOLD_ITALIC else Typeface.BOLD
            val italicStyle = if (isBold) Typeface.BOLD_ITALIC else Typeface.ITALIC
            when (fontName.lowercase()) {
                "permanentmarker", "marker", "casual" -> Typeface.create("casual", style)
                "bebas", "bebas-bold" -> Typeface.create("sans-serif-condensed", boldStyle)
                "condensed" -> Typeface.create("sans-serif-condensed", style)
                "condensed-light" -> Typeface.create("sans-serif-condensed-light", style)
                "aileron" -> Typeface.create("sans-serif", style)
                "roboto-thin", "thin" -> Typeface.create("sans-serif-thin", style)
                "roboto-light", "light" -> Typeface.create("sans-serif-light", style)
                "roboto-black", "heavy" -> Typeface.create("sans-serif-black", style)
                "roboto-italic", "slant" -> Typeface.create("sans-serif", italicStyle)
                "serif-bold" -> Typeface.create(Typeface.SERIF, boldStyle)
                "serif-classic", "serif" -> Typeface.create(Typeface.SERIF, style)
                "serif-italic", "editorial" -> Typeface.create(Typeface.SERIF, italicStyle)
                "monospace", "mono" -> Typeface.create(Typeface.MONOSPACE, style)
                "mono-bold" -> Typeface.create(Typeface.MONOSPACE, boldStyle)
                "slab-mono", "typewriter" -> Typeface.create("serif-monospace", style)
                "cursive", "script" -> Typeface.create("cursive", style)
                "smallcaps", "caps" -> Typeface.create("sans-serif-smallcaps", style)
                else -> Typeface.create("sans-serif-medium", style)
            }
        }
        synchronized(lock) {
            if (typefaceCache.size >= 64) typefaceCache.clear()
            typefaceCache[cacheKey] = resolved
        }
        return resolved
    }

    private fun measureWidestWordWidthPx(text: String, paint: TextPaint): Int {
        var maxWordW = 0f
        var start = 0
        val n = text.length
        while (start < n) {
            while (start < n && text[start].isWhitespace()) start++
            var end = start
            while (end < n && !text[end].isWhitespace()) end++
            if (end > start) {
                val w = paint.measureText(text, start, end)
                if (w > maxWordW) maxWordW = w
            }
            start = end
        }
        return ceil(maxWordW).toInt()
    }

    /**
     * 1-to-1 mirror of `OverlayTextureCache.bakeText` preserving full Android Devanagari/Hindi/Emoji
     * shaping, custom fonts, label pill, `TextBorderMath` outline, and drop shadow.
     */
    private fun bakeText(item: OverlayItem, maxBitmapDimPx: Int): Bitmap? {
        val displayText = if (item.text.isBlank()) "Your Text" else item.text
        val rawText = if (item.isUppercase) displayText.uppercase() else displayText
        if (rawText.isEmpty()) return null

        val textA = (item.textAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
        val fillColor = (item.textColorArgb and 0x00FFFFFF) or (textA shl 24)
        val typeface = resolveTypeface(item.fontName, item.customFontPath, item.isBold, item.isItalic)
        val alignment = when (item.textAlign) {
            0 -> Layout.Alignment.ALIGN_NORMAL
            2 -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        val lineSpacingMultiplier = item.lineSpacing.coerceIn(0.55f, 2.80f)
        val hasLabel = item.labelAlpha > 0.01f || item.bgStyle in 1..2

        val textPaintFlags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
        val effScale = 1.0f
        val textPaint = TextPaint(textPaintFlags).apply {
            color = fillColor
            textSize = 68f * effScale
            this.typeface = typeface
            letterSpacing = item.letterSpacing.coerceIn(-0.08f, 1.40f)
            isUnderlineText = item.isUnderline
            isFakeBoldText = item.isBold
        }

        val desiredWidth = ceil(StaticLayout.getDesiredWidth(rawText, textPaint)).toInt().coerceAtLeast(1)
        val maxTextW = minOf(1920, maxBitmapDimPx).coerceAtLeast(512)
        val maxWrapW = desiredWidth.coerceIn(1, maxTextW)
        val widestWordW = measureWidestWordWidthPx(rawText, textPaint)
        val minCharW = ceil(textPaint.textSize * 1.15f).toInt().coerceAtLeast(1)
        val minWrapW = widestWordW
            .coerceAtMost(480.coerceAtLeast(minCharW))
            .coerceAtLeast(minCharW)
            .coerceAtMost(maxWrapW)

        val textW = if (item.intrinsicWidth > 0) {
            item.intrinsicWidth.coerceIn(minWrapW, maxWrapW)
        } else {
            maxWrapW
        }

        val layout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, textPaint, textW)
            .setAlignment(alignment)
            .setLineSpacing(0f, lineSpacingMultiplier)
            .setIncludePad(true)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()

        val textH = layout.height.coerceAtLeast(1)
        val strokeOffset = TextBorderMath.resolveBorderPaddingPx(item.borderThickness, item.borderAlpha) * effScale
        val padX = if (hasLabel) (64f * effScale).toInt() else (40f * effScale + strokeOffset).toInt()
        val padY = if (hasLabel) (44f * effScale).toInt() else (28f * effScale + strokeOffset).toInt()

        val bmpW = (textW + padX * 2).coerceIn(1, maxBitmapDimPx)
        val bmpH = (textH + padY * 2).coerceIn(1, maxBitmapDimPx)

        val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 1. Label / Background Pill
        if (item.labelAlpha > 0.01f) {
            val labelA = (item.labelAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = (item.labelColorArgb and 0x00FFFFFF) or (labelA shl 24)
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            canvas.drawRoundRect(rect, 32f * effScale, 32f * effScale, bgPaint)
        } else if (item.bgStyle == 1 || item.bgStyle == 2) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (item.bgStyle == 1) 0xCC000000.toInt() else 0xFFFFFFFF.toInt()
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            canvas.drawRoundRect(rect, 32f * effScale, 32f * effScale, bgPaint)
        }

        // 2. Border / Stroke Outline (strictly invisible at 0% opacity or 0% thickness)
        if (TextBorderMath.isBorderVisible(item.borderAlpha, item.borderThickness)) {
            val borderColor = TextBorderMath.resolveBorderColorArgb(item.borderColorArgb, item.borderAlpha)
            val strokeW = TextBorderMath.resolveBorderStrokeWidthPx(
                borderThickness = item.borderThickness,
                borderAlpha = item.borderAlpha,
                effScale = effScale
            )
            if (strokeW > 0f) {
                val strokePaint = TextPaint(textPaintFlags).apply {
                    color = borderColor
                    textSize = textPaint.textSize
                    this.typeface = textPaint.typeface
                    letterSpacing = textPaint.letterSpacing
                    isFakeBoldText = textPaint.isFakeBoldText
                    style = Paint.Style.STROKE
                    strokeWidth = strokeW
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                }
                val strokeLayout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, strokePaint, textW)
                    .setAlignment(alignment)
                    .setLineSpacing(0f, lineSpacingMultiplier)
                    .setIncludePad(true)
                    .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build()
                canvas.save()
                canvas.translate(padX.toFloat(), padY.toFloat())
                strokeLayout.draw(canvas)
                canvas.restore()
            }
        }

        // 3. Drop Shadow
        if (item.shadowAlpha >= TextBorderMath.MIN_VISIBLE_EPSILON) {
            val shadowA = (item.shadowAlpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(1, 255)
            val shadowColor = (item.shadowColorArgb and 0x00FFFFFF) or (shadowA shl 24)
            val shadowRadius = ((item.shadowAlpha.coerceIn(0f, 1f) * 22f).coerceAtLeast(1f) * effScale).coerceAtMost(96f)
            textPaint.setShadowLayer(shadowRadius, 8f * effScale, 8f * effScale, shadowColor)
        }

        // 4. Primary text fill
        canvas.save()
        canvas.translate(padX.toFloat(), padY.toFloat())
        layout.draw(canvas)
        canvas.restore()

        return bitmap
    }

    private fun bakeSticker(item: OverlayItem, maxBitmapDimPx: Int): Bitmap? {
        if (item.mediaPath.isNotBlank()) {
            return bakeImage(item.mediaPath, minOf(maxBitmapDimPx, 1024))
        }
        val glyph = item.text
        if (glyph.isEmpty()) return null

        val size = minOf(512, maxBitmapDimPx).coerceIn(128, 512)
        val dimRatio = size.toFloat() / 256f
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 170f * dimRatio
            textAlign = Paint.Align.CENTER
            setShadowLayer(14f * dimRatio, 0f, 6f * dimRatio, 0x55000000.toInt())
        }
        val maxGlyphWidth = size * 0.84f
        val measuredWidth = paint.measureText(glyph)
        if (measuredWidth > maxGlyphWidth && measuredWidth > 0f) {
            paint.textSize = (paint.textSize * (maxGlyphWidth / measuredWidth)).coerceAtLeast(24f)
        }
        val fontMetrics = paint.fontMetrics
        val center = size / 2f
        val baseline = center - (fontMetrics.descent + fontMetrics.ascent) / 2f
        canvas.drawText(glyph, center, baseline, paint)
        return bitmap
    }

    private fun bakeImage(path: String, maxBitmapDimPx: Int): Bitmap? {
        if (path.isBlank()) return null

        val rawBitmap: Bitmap?
        var orientation = ExifInterface.ORIENTATION_NORMAL

        if (path.startsWith("content://")) {
            val uri = Uri.parse(path)
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
            val sampleSize = computeInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxBitmapDimPx)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            rawBitmap = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
            orientation = try {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            } catch (_: Throwable) {
                ExifInterface.ORIENTATION_NORMAL
            }
        } else {
            val resolvedPath = if (path.startsWith("file://")) Uri.parse(path).path ?: path else path
            val file = File(resolvedPath)
            if (!file.exists() || !file.canRead()) return null
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(resolvedPath, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
            val sampleSize = computeInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxBitmapDimPx)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            rawBitmap = BitmapFactory.decodeFile(resolvedPath, decodeOpts)
            orientation = try {
                ExifInterface(resolvedPath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } catch (_: Throwable) {
                ExifInterface.ORIENTATION_NORMAL
            }
        }

        if (rawBitmap == null) return null

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        }

        val oriented = if (!matrix.isIdentity) {
            val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
            if (rotated != rawBitmap) rawBitmap.recycle()
            rotated
        } else {
            rawBitmap
        }

        val curMax = maxOf(oriented.width, oriented.height)
        val clamped = if (curMax > maxBitmapDimPx) {
            val scale = maxBitmapDimPx.toFloat() / curMax.toFloat()
            val finalW = (oriented.width * scale).roundToInt().coerceAtLeast(1)
            val finalH = (oriented.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(oriented, finalW, finalH, true)
            if (scaled != oriented) oriented.recycle()
            scaled
        } else {
            oriented
        }

        // Guarantee ARGB_8888 for AndroidBitmap_lockPixels RGBA8 upload in C++
        return if (clamped.config != Bitmap.Config.ARGB_8888) {
            val copy = clamped.copy(Bitmap.Config.ARGB_8888, false)
            clamped.recycle()
            copy
        } else {
            clamped
        }
    }

    private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sampleSize = 1
        val maxSide = maxOf(width, height)
        while (maxSide / (sampleSize * 2) >= maxDim) {
            sampleSize *= 2
        }
        return sampleSize
    }
}
