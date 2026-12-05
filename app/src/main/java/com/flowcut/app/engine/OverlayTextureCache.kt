package com.flowcut.app.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.flowcut.app.engine.perf.ResourceTracker
import com.flowcut.app.engine.proxy.ProxyStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Holder for a baked OpenGL GL_TEXTURE_2D overlay texture.
 * Mutable fields allow zero-allocation cache hits on 60/120fps render loops (Rule R10).
 */
class CachedOverlayTex(
    override var texId: Int = 0,
    var contentHash: Int = 0,
    override var width: Int = 0,
    override var height: Int = 0,
    var lastUsedNs: Long = 0L,
    var kind: String = "",
    var bakedScale: Float = 1.0f,
    var unscaledWidth: Int = 0,
    var unscaledHeight: Int = 0
) : LayerTexture {
    val byteSize: Long get() = width.toLong() * height.toLong() * 4L
}

/**
 * One-time GPU Texture Baker & Cache for multi-layer overlays (TEXT, STICKER, IMAGE).
 * Instantiated per GL context (PreviewRenderer and ExportEngine) and freed on release().
 */
class OverlayTextureCache(
    @Volatile var proxyStore: ProxyStore? = null,
    pipDecodeThreads: Int = defaultPipDecodeThreads()
) : TextureProvider, PipTextureProvider {

    @Volatile
    var maxByteBudget: Long = defaultMaxByteBudget

    @Volatile
    var pipUpdateFps: Int = defaultPipUpdateFps

    var bakeScale: Float = 1.0f

    private val cache = HashMap<String, CachedOverlayTex>()
    private data class BakedDimensions(val width: Int, val height: Int, val contentHash: Int)
    private val bakedDimensions = ConcurrentHashMap<String, BakedDimensions>()
    private val videoStates = HashMap<String, VideoPipState>()
    private val tempTexIds = IntArray(1)
    private val retrieverPool = RetrieverPool(maxEntries = 4)
    private var accessCounter = 0L
    private val pendingPruneRequested = AtomicBoolean(false)
    private val pendingRemoveIds = ConcurrentLinkedQueue<String>()
    @Volatile
    private var isReleased = false
    private var cachedMaxGlTextureSize = 0

    private fun hasCurrentGlContext(): Boolean {
        return try {
            EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
            false
        }
    }

    private fun maxSupportedTextureSize(): Int {
        if (cachedMaxGlTextureSize > 0) return cachedMaxGlTextureSize
        if (!hasCurrentGlContext()) return 2048
        val maxTex = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        val detected = if (maxTex[0] > 0) maxTex[0] else 2048
        cachedMaxGlTextureSize = detected.coerceIn(1024, 4096)
        return cachedMaxGlTextureSize
    }

    private fun maxTextTexPixels(): Long {
        val budgetPixels = (maxByteBudget / 8L) / 4L
        return budgetPixels.coerceIn(2_097_152L, ExportDecodePolicy.DEFAULT_MAX_TEXT_TEX_PIXELS)
    }

    /**
     * Thread-safe prune request safe to invoke from PerfGovernor or Main/onTrimMemory threads.
     * Actual map eviction and glDeleteTextures run on the GL thread during the next draw pass.
     */
    fun requestPrune() {
        pendingPruneRequested.set(true)
    }

    /**
     * Thread-safe removal request safe to invoke from UI/ViewModel threads when deleting an overlay.
     * Actual glDeleteTextures runs safely on the GL thread during the next draw pass.
     */
    fun requestRemove(itemId: String) {
        if (itemId.isNotEmpty()) {
            pendingRemoveIds.offer(itemId)
        }
    }

    private fun drainPendingPruneOnGlThread(protectedItemId: String) {
        if (hasCurrentGlContext()) {
            while (true) {
                val id = pendingRemoveIds.poll() ?: break
                if (id != protectedItemId) {
                    remove(id)
                }
            }
        }
        if (pendingPruneRequested.get() && pendingPruneRequested.compareAndSet(true, false)) {
            pruneToBudget(protectedItemId)
        }
    }

    /**
     * Dedicated background executor for non-blocking preview PIP video frame decoding.
     */
    private val pipDecodeExecutor = Executors.newFixedThreadPool(pipDecodeThreads.coerceIn(1, 4)) { runnable ->
        Thread(runnable, "FlowCut-PipDecode").apply { isDaemon = true }
    }

    /**
     * Callback invoked whenever a new video overlay frame has been decoded on the background thread.
     */
    var onFrameReady: (() -> Unit)? = null

    /**
     * Computes deterministic content hash for an overlay item.
     * Scale, Pan, Rotation, and Opacity transforms are strictly excluded so dynamic
     * 60fps animations and preview drags never trigger unnecessary texture re-baking!
     */
    fun computeContentHash(item: OverlayItem): Int {
        var h = item.type.ordinal
        h = 31 * h + item.text.hashCode()
        h = 31 * h + item.textColorArgb
        h = 31 * h + item.bgStyle
        h = 31 * h + item.mediaPath.hashCode()
        h = 31 * h + item.fontIndex
        h = 31 * h + item.textAlpha.toBits()
        h = 31 * h + item.labelColorArgb
        h = 31 * h + item.labelAlpha.toBits()
        h = 31 * h + item.borderColorArgb
        h = 31 * h + item.borderAlpha.toBits()
        h = 31 * h + item.shadowColorArgb
        h = 31 * h + item.shadowAlpha.toBits()
        h = 31 * h + item.fontName.hashCode()
        h = 31 * h + item.customFontPath.hashCode()
        h = 31 * h + item.textAlign
        h = 31 * h + item.letterSpacing.toBits()
        h = 31 * h + item.lineSpacing.toBits()
        h = 31 * h + if (item.isBold) 1 else 0
        h = 31 * h + if (item.isItalic) 1 else 0
        h = 31 * h + if (item.isUnderline) 1 else 0
        h = 31 * h + if (item.isUppercase) 1 else 0
        h = 31 * h + if (item.type == LayerType.TEXT) item.intrinsicWidth else 0
        h = 31 * h + (bakeScale.coerceIn(1.0f, 2.5f) * 100).toInt()
        return h
    }

    /**
     * Fast retrieval of baked texture.
     * Returns cached (texId, width, height) in < 0.001 ms with ZERO heap allocations
     * during playback (Rule R10).
     */
    fun getOrBakeTexture(item: OverlayItem): CachedOverlayTex? {
        return getOrBakeTexture(item, overlayScale = 1.0f, displayWidth = 0, displayHeight = 0)
    }

    /**
     * Scale- and viewport-aware texture retrieval.
     * For [LayerType.TEXT], dynamically matches rasterization resolution to on-screen pixel density
     * using hysteresis-quantized buckets so zoomed text stays razor sharp without frame-by-frame
     * re-baking during pinch-zoom or keyframe animations.
     */
    fun getOrBakeTexture(
        item: OverlayItem,
        overlayScale: Float,
        displayWidth: Int,
        displayHeight: Int
    ): CachedOverlayTex? {
        if (item.type == LayerType.VIDEO) {
            return getOrUpdateVideoTexture(item, item.startUs, isSynchronous = false)
        }
        drainPendingPruneOnGlThread(item.id)
        val targetHash = computeContentHash(item)
        val existing = cache[item.id]
        val useDynamicTextScale = item.type == LayerType.TEXT && displayWidth > 0 && displayHeight > 0

        var dynamicTextTargetScale: Float? = null
        if (existing != null && existing.contentHash == targetHash && existing.texId > 0) {
            if (!useDynamicTextScale) {
                existing.lastUsedNs = ++accessCounter
                return existing
            }
            if (existing.unscaledWidth > 0 && existing.unscaledHeight > 0) {
                val maxTexDim = maxSupportedTextureSize()
                val maxTexPixels = maxTextTexPixels()
                val maxSafeScale = ExportDecodePolicy.resolveSafeTextBakeScale(
                    requestedBakeScale = ExportDecodePolicy.MAX_TEXT_BAKE_SCALE,
                    unscaledBmpW = existing.unscaledWidth,
                    unscaledBmpH = existing.unscaledHeight,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                val desiredScale = ExportDecodePolicy.computeDynamicTextBakeScale(
                    unscaledBmpW = existing.unscaledWidth,
                    unscaledBmpH = existing.unscaledHeight,
                    overlayScale = overlayScale,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    cropLeft = item.cropLeft,
                    cropTop = item.cropTop,
                    cropRight = item.cropRight,
                    cropBottom = item.cropBottom,
                    baseBakeScale = bakeScale,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                val quantizedScale = ExportDecodePolicy.selectQuantizedTextBakeScale(
                    desiredScale = desiredScale,
                    currentBakedScale = existing.bakedScale,
                    maxSafeScale = maxSafeScale
                )
                if (abs(quantizedScale - existing.bakedScale) <= 0.01f) {
                    existing.lastUsedNs = ++accessCounter
                    return existing
                }
                dynamicTextTargetScale = quantizedScale
            }
        }

        // Texture needs rasterization and GL upload
        var bakedTextResult: BakedTextResult? = null
        val bitmap = when (item.type) {
            LayerType.TEXT -> {
                val currentBakedScale = if (existing != null && existing.contentHash == targetHash && existing.texId > 0) {
                    existing.bakedScale
                } else {
                    0f
                }
                bakedTextResult = bakeText(
                    item = item,
                    overlayScale = overlayScale,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    currentBakedScale = currentBakedScale,
                    precomputedTargetScale = dynamicTextTargetScale
                )
                bakedTextResult?.bitmap
            }
            LayerType.STICKER -> bakeSticker(item)
            LayerType.IMAGE -> bakeImage(item)
            else -> null
        } ?: return null

        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) {
            bitmap.recycle()
            return null
        }

        val oldTexId = existing?.texId ?: 0
        val targetTexId = if (oldTexId > 0) {
            oldTexId
        } else {
            GLES20.glGenTextures(1, tempTexIds, 0)
            tempTexIds[0]
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)

        if (item.type == LayerType.TEXT) {
            // Trilinear mipmaps keep zoomed-out text smooth and shimmer-free on Android 11+ (GLES 3.0)
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            if (GLES20.glGetError() == GLES20.GL_NO_ERROR) {
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            } else {
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            }
        } else {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        // Immediately recycle the temporary CPU bitmap after GPU upload
        bitmap.recycle()

        val entry = existing ?: CachedOverlayTex().also { cache[item.id] = it }
        entry.texId = targetTexId
        entry.contentHash = targetHash
        entry.width = w
        entry.height = h
        entry.kind = item.type.name
        entry.lastUsedNs = ++accessCounter
        if (bakedTextResult != null) {
            entry.bakedScale = bakedTextResult.effScale
            entry.unscaledWidth = bakedTextResult.unscaledWidth
            entry.unscaledHeight = bakedTextResult.unscaledHeight
        } else {
            entry.bakedScale = bakeScale
            entry.unscaledWidth = w
            entry.unscaledHeight = h
        }
        bakedDimensions[item.id] = BakedDimensions(w, h, targetHash)

        pruneToBudget(item.id)
        return entry
    }

    /**
     * Thread-safe query returning the exact aspect ratio (width / height) of the currently baked
     * GPU texture for [item], or null if not yet baked for the item's current content hash.
     */
    fun getBakedAspectRatio(item: OverlayItem): Float? {
        val dims = bakedDimensions[item.id] ?: return null
        if (dims.width <= 0 || dims.height <= 0) return null
        if (dims.contentHash != computeContentHash(item)) return null
        return dims.width.toFloat() / dims.height.toFloat()
    }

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

    private data class BuiltTextLayout(
        val rawText: String,
        val textPaint: TextPaint,
        val alignment: Layout.Alignment,
        val lineSpacingMultiplier: Float,
        val layout: StaticLayout,
        val metrics: TextLayoutMetrics,
        val unscaledBmpW: Int = metrics.bmpW,
        val unscaledBmpH: Int = metrics.bmpH
    )

    private data class BakedTextResult(
        val bitmap: Bitmap,
        val effScale: Float,
        val unscaledWidth: Int,
        val unscaledHeight: Int
    )

    private fun measureWidestWordWidthPx(rawText: String, paint: TextPaint): Int {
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

    private fun buildTextLayout(
        item: OverlayItem,
        overrideWrapWidthPx: Int?,
        maxTexDim: Int,
        fillColor: Int,
        requestedScaleOverride: Float? = null,
        maxTexPixels: Long = 0L,
        precomputedBaseLayout: BuiltTextLayout? = null
    ): BuiltTextLayout? {
        val displayText = if (item.text.isBlank()) "Your Text" else item.text
        val rawText = if (item.isUppercase) displayText.uppercase() else displayText
        if (rawText.isEmpty()) return null

        val requestedScale = (requestedScaleOverride ?: bakeScale).coerceIn(1.0f, ExportDecodePolicy.MAX_TEXT_BAKE_SCALE)
        val typeface = resolveTypeface(item.fontName, item.customFontPath, item.isBold, item.isItalic)
        val alignment = when (item.textAlign) {
            0 -> Layout.Alignment.ALIGN_NORMAL
            2 -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        val lineSpacingMultiplier = item.lineSpacing.coerceIn(0.55f, 2.80f)
        val hasLabel = item.labelAlpha > 0.01f || item.bgStyle in 1..2

        fun buildAtScale(
            scale: Float,
            baseRef: BuiltTextLayout? = null
        ): BuiltTextLayout {
            val textPaint = TextPaint(
                Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
            ).apply {
                color = fillColor
                textSize = 68f * scale
                this.typeface = typeface
                letterSpacing = item.letterSpacing.coerceIn(-0.08f, 1.40f)
                isUnderlineText = item.isUnderline
                isFakeBoldText = item.isBold
            }

            val desiredWidth = ceil(StaticLayout.getDesiredWidth(rawText, textPaint)).toInt().coerceAtLeast(1)
            val maxTextW = (1920f * scale).roundToInt().coerceIn(512, maxTexDim)
            val maxWrapScaledW = desiredWidth.coerceIn(1, maxTextW)

            val widestWordScaledW = measureWidestWordWidthPx(rawText, textPaint)
            val minCharScaledW = ceil(textPaint.textSize * 1.15f).toInt().coerceAtLeast(1)
            val widestWordCapScaledW = (480f * scale).toInt().coerceAtLeast(minCharScaledW)
            val minWrapScaledW = widestWordScaledW
                .coerceAtMost(widestWordCapScaledW)
                .coerceAtLeast(minCharScaledW)
                .coerceAtMost(maxWrapScaledW)

            val requestedWrapPx = overrideWrapWidthPx ?: item.intrinsicWidth
            val textW = if (baseRef != null && scale > 1.01f) {
                // Anchor scaled wrap width to baseLayout so line breaks and aspect ratio stay 1:1 across zoom levels
                val scaledBaseW = ceil(baseRef.metrics.textW * scale).toInt().coerceAtLeast(1)
                if (baseRef.metrics.lineCount == 1 && requestedWrapPx <= 0) {
                    maxOf(desiredWidth, scaledBaseW).coerceIn(1, maxTextW)
                } else {
                    scaledBaseW.coerceIn(minWrapScaledW, maxWrapScaledW)
                }
            } else if (requestedWrapPx > 0) {
                (requestedWrapPx * scale).roundToInt().coerceIn(minWrapScaledW, maxWrapScaledW)
            } else {
                maxWrapScaledW
            }

            val layout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, textPaint, textW)
                .setAlignment(alignment)
                .setLineSpacing(0f, lineSpacingMultiplier)
                .setIncludePad(true)
                .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

            val textH = layout.height.coerceAtLeast(1)
            val strokeOffset = ((item.borderAlpha.coerceIn(0f, 1f) * 20f).toInt() + 16) * scale
            val padX = if (hasLabel) (64f * scale).toInt() else (40f * scale + strokeOffset).toInt()
            val padY = if (hasLabel) (44f * scale).toInt() else (28f * scale + strokeOffset).toInt()

            val bmpW = (textW + padX * 2).coerceIn(1, maxTexDim)
            val bmpH = (textH + padY * 2).coerceIn(1, maxTexDim)

            val minWrapUnscaled = ceil(minWrapScaledW / scale).toInt().coerceAtLeast(1)
            val maxWrapUnscaled = ceil(maxWrapScaledW / scale).toInt().coerceAtLeast(minWrapUnscaled)
            val effWrapUnscaled = (textW / scale).roundToInt().coerceIn(minWrapUnscaled, maxWrapUnscaled)

            return BuiltTextLayout(
                rawText = rawText,
                textPaint = textPaint,
                alignment = alignment,
                lineSpacingMultiplier = lineSpacingMultiplier,
                layout = layout,
                metrics = TextLayoutMetrics(
                    textW = textW,
                    textH = textH,
                    padX = padX,
                    padY = padY,
                    bmpW = bmpW,
                    bmpH = bmpH,
                    effScale = scale,
                    minWrapWidthPx = minWrapUnscaled,
                    maxWrapWidthPx = maxWrapUnscaled,
                    effectiveWrapWidthPx = effWrapUnscaled,
                    lineCount = layout.lineCount.coerceAtLeast(1)
                ),
                unscaledBmpW = baseRef?.metrics?.bmpW ?: bmpW,
                unscaledBmpH = baseRef?.metrics?.bmpH ?: bmpH
            )
        }

        if (requestedScale <= 1.0f) {
            return precomputedBaseLayout ?: buildAtScale(1.0f)
        }

        // Measure unscaled dimensions first so high-resolution zoomed text / exports NEVER clamp
        // width or height asymmetrically against maxTexDim (which would alter line-wrapping or aspect ratio).
        val baseLayout = precomputedBaseLayout ?: buildAtScale(1.0f)
        val safeScale = ExportDecodePolicy.resolveSafeTextBakeScale(
            requestedBakeScale = requestedScale,
            unscaledBmpW = baseLayout.metrics.bmpW,
            unscaledBmpH = baseLayout.metrics.bmpH,
            maxTexDim = maxTexDim,
            maxTexPixels = maxTexPixels
        )
        return if (safeScale <= 1.01f) baseLayout else buildAtScale(safeScale, baseRef = baseLayout)
    }

    /**
     * Measures exact text layout dimensions, wrapping bounds, and line count for [item],
     * optionally previewing a candidate [overrideWrapWidthPx] (in unscaled effScale=1 bake units).
     * Safe to call on the UI thread during interactive width-wrapping drags.
     */
    fun measureTextLayoutMetrics(item: OverlayItem, overrideWrapWidthPx: Int? = null): TextLayoutMetrics? {
        if (item.type != LayerType.TEXT) return null
        val maxTexDim = if (cachedMaxGlTextureSize > 0) cachedMaxGlTextureSize else 2048
        return buildTextLayout(
            item = item,
            overrideWrapWidthPx = overrideWrapWidthPx,
            maxTexDim = maxTexDim,
            fillColor = 0xFFFFFFFF.toInt(),
            requestedScaleOverride = 1.0f
        )?.metrics
    }

    /**
     * Computes the exact aspect ratio (bmpW / bmpH) that [bakeText] produces for [item],
     * using identical typeface, StaticLayout, letter/line spacing, wrap width, border, and label padding math.
     * Safe to call on the UI thread when the GPU texture has not yet been uploaded for a live edit.
     */
    fun measureTextAspectRatio(item: OverlayItem): Float? {
        return measureTextLayoutMetrics(item)?.aspectRatio
    }

    /**
     * Computes total VRAM bytes currently occupied by cached textures.
     */
    fun currentTotalBytes(): Long {
        var total = 0L
        for (entry in cache.values) {
            if (entry.texId > 0) total += entry.byteSize
        }
        for (v in videoStates.values) {
            if (v.texEntry.texId > 0) total += v.texEntry.byteSize
        }
        return total
    }

    fun pruneToBudget(protectedItemId: String) {
        val total = currentTotalBytes()
        if (total <= maxByteBudget) return
        pruneToBudget(java.util.Collections.singleton(protectedItemId))
    }

    /**
     * LRU Cache Pruning (Task T5.4):
     * Evicts oldest unreferenced textures via glDeleteTextures when total bytes exceed maxByteBudget.
     * Protected items (currently visible/active in frame) are NEVER evicted.
     */
    fun pruneToBudget(protectedItemIds: Set<String> = emptySet()) {
        if (!hasCurrentGlContext()) {
            // Never mutate unsynchronized GL maps or call glDeleteTextures without an active EGL context.
            pendingPruneRequested.set(true)
            return
        }
        var total = currentTotalBytes()
        if (total <= maxByteBudget) return

        val candidates = cache.entries
            .filter { it.value.texId > 0 && it.key !in protectedItemIds }
            .sortedBy { it.value.lastUsedNs }

        for ((id, entry) in candidates) {
            if (total <= maxByteBudget) break
            if (entry.texId > 0) {
                tempTexIds[0] = entry.texId
                GLES20.glDeleteTextures(1, tempTexIds, 0)
                entry.texId = 0
            }
            total -= entry.byteSize
            cache.remove(id)
            bakedDimensions.remove(id)
        }

        if (total > maxByteBudget) {
            val videoCandidates = videoStates.entries
                .filter { it.value.texEntry.texId > 0 && it.key !in protectedItemIds }
                .sortedBy { it.value.texEntry.lastUsedNs }

            for ((id, vState) in videoCandidates) {
                if (total <= maxByteBudget) break
                if (vState.texEntry.texId > 0) {
                    tempTexIds[0] = vState.texEntry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                    vState.texEntry.texId = 0
                }
                total -= vState.texEntry.byteSize
                synchronized(vState.lock) {
                    vState.removed = true
                    vState.hasDirtyBitmap = false
                    vState.backBitmap?.recycle()
                    vState.backBitmap = null
                }
                videoStates.remove(id)
            }
        }
    }

    private fun resolveTypeface(fontName: String, customFontPath: String, isBold: Boolean, isItalic: Boolean): Typeface {
        val style = when {
            isBold && isItalic -> Typeface.BOLD_ITALIC
            isBold -> Typeface.BOLD
            isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }

        if (customFontPath.isNotEmpty()) {
            val file = java.io.File(customFontPath)
            if (file.exists()) {
                try {
                    val tf = Typeface.createFromFile(file)
                    return Typeface.create(tf, style)
                } catch (_: Throwable) {}
            }
        }

        val boldStyle = if (isItalic) Typeface.BOLD_ITALIC else Typeface.BOLD
        val italicStyle = if (isBold) Typeface.BOLD_ITALIC else Typeface.ITALIC

        return when (fontName.lowercase()) {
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

    private fun bakeText(
        item: OverlayItem,
        overlayScale: Float = 1.0f,
        displayWidth: Int = 0,
        displayHeight: Int = 0,
        currentBakedScale: Float = 0f,
        precomputedTargetScale: Float? = null
    ): BakedTextResult? {
        val textA = (item.textAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
        val fillTextColor = (item.textColorArgb and 0x00FFFFFF) or (textA shl 24)
        val maxTexDim = maxSupportedTextureSize()
        val maxTexPixels = maxTextTexPixels()

        val baseLayout = buildTextLayout(
            item = item,
            overrideWrapWidthPx = null,
            maxTexDim = maxTexDim,
            fillColor = fillTextColor,
            requestedScaleOverride = 1.0f
        ) ?: return null

        val targetScale = when {
            precomputedTargetScale != null -> precomputedTargetScale
            displayWidth > 0 && displayHeight > 0 -> {
                val maxSafeScale = ExportDecodePolicy.resolveSafeTextBakeScale(
                    requestedBakeScale = ExportDecodePolicy.MAX_TEXT_BAKE_SCALE,
                    unscaledBmpW = baseLayout.metrics.bmpW,
                    unscaledBmpH = baseLayout.metrics.bmpH,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                val desiredScale = ExportDecodePolicy.computeDynamicTextBakeScale(
                    unscaledBmpW = baseLayout.metrics.bmpW,
                    unscaledBmpH = baseLayout.metrics.bmpH,
                    overlayScale = overlayScale,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    cropLeft = item.cropLeft,
                    cropTop = item.cropTop,
                    cropRight = item.cropRight,
                    cropBottom = item.cropBottom,
                    baseBakeScale = bakeScale,
                    maxTexDim = maxTexDim,
                    maxTexPixels = maxTexPixels
                )
                ExportDecodePolicy.selectQuantizedTextBakeScale(
                    desiredScale = desiredScale,
                    currentBakedScale = currentBakedScale,
                    maxSafeScale = maxSafeScale
                )
            }
            else -> bakeScale
        }

        val built = buildTextLayout(
            item = item,
            overrideWrapWidthPx = null,
            maxTexDim = maxTexDim,
            fillColor = fillTextColor,
            requestedScaleOverride = targetScale,
            maxTexPixels = maxTexPixels,
            precomputedBaseLayout = baseLayout
        ) ?: return null

        val rawText = built.rawText
        val textPaint = built.textPaint
        val alignment = built.alignment
        val lineSpacingMultiplier = built.lineSpacingMultiplier
        val layout = built.layout
        val effScale = built.metrics.effScale
        val textW = built.metrics.textW
        val padX = built.metrics.padX
        val padY = built.metrics.padY
        val bmpW = built.metrics.bmpW
        val bmpH = built.metrics.bmpH

        val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 1. Label / Background Pill
        if (item.labelAlpha > 0.01f) {
            val labelA = (item.labelAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
            val labelColor = (item.labelColorArgb and 0x00FFFFFF) or (labelA shl 24)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = labelColor
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            val cornerRadius = 32f * effScale
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
        } else if (item.bgStyle == 1) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xCC000000.toInt()
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            val cornerRadius = 32f * effScale
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
        } else if (item.bgStyle == 2) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.FILL
            }
            val rect = RectF(12f * effScale, 10f * effScale, bmpW - 12f * effScale, bmpH - 10f * effScale)
            val cornerRadius = 32f * effScale
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
        }

        val textPaintFlags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG

        // 2. Border / Stroke Outline with dynamic stroke width up to 20px
        if (item.borderAlpha > 0.01f) {
            val borderA = (item.borderAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
            val borderColor = (item.borderColorArgb and 0x00FFFFFF) or (borderA shl 24)
            val dynamicStrokeWidth = (item.borderAlpha.coerceIn(0f, 1f) * 20f).coerceAtLeast(1.5f) * effScale
            val strokePaint = TextPaint(textPaintFlags).apply {
                color = borderColor
                textSize = textPaint.textSize
                this.typeface = textPaint.typeface
                letterSpacing = textPaint.letterSpacing
                isFakeBoldText = textPaint.isFakeBoldText
                style = Paint.Style.STROKE
                strokeWidth = dynamicStrokeWidth
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            val strokeLayout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, strokePaint, textW)
                .setAlignment(alignment)
                .setLineSpacing(0f, lineSpacingMultiplier)
                .setIncludePad(true)
                .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

            canvas.save()
            canvas.translate(padX.toFloat(), padY.toFloat())
            strokeLayout.draw(canvas)
            canvas.restore()
        } else if (item.bgStyle == 0 && item.labelAlpha <= 0.01f && item.shadowAlpha <= 0.01f) {
            val strokePaint = TextPaint(textPaintFlags).apply {
                color = 0xEE000000.toInt()
                textSize = textPaint.textSize
                this.typeface = textPaint.typeface
                letterSpacing = textPaint.letterSpacing
                isFakeBoldText = textPaint.isFakeBoldText
                style = Paint.Style.STROKE
                strokeWidth = 10f * effScale
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                setShadowLayer(
                    (8f * effScale).coerceAtMost(64f),
                    2f * effScale,
                    4f * effScale,
                    0x88000000.toInt()
                )
            }
            val strokeLayout = StaticLayout.Builder.obtain(rawText, 0, rawText.length, strokePaint, textW)
                .setAlignment(alignment)
                .setLineSpacing(0f, lineSpacingMultiplier)
                .setIncludePad(true)
                .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

            canvas.save()
            canvas.translate(padX.toFloat(), padY.toFloat())
            strokeLayout.draw(canvas)
            canvas.restore()
        }

        // 3. Drop Shadow with dynamic radius up to 22f and (8f, 8f) offset
        if (item.shadowAlpha > 0.01f) {
            val shadowA = (item.shadowAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
            val shadowColor = (item.shadowColorArgb and 0x00FFFFFF) or (shadowA shl 24)
            val shadowRadius = ((item.shadowAlpha.coerceIn(0f, 1f) * 22f).coerceAtLeast(1f) * effScale).coerceAtMost(96f)
            textPaint.setShadowLayer(shadowRadius, 8f * effScale, 8f * effScale, shadowColor)
        }

        // 4. Draw primary text fill
        canvas.save()
        canvas.translate(padX.toFloat(), padY.toFloat())
        layout.draw(canvas)
        canvas.restore()

        return BakedTextResult(
            bitmap = bitmap,
            effScale = effScale,
            unscaledWidth = built.unscaledBmpW,
            unscaledHeight = built.unscaledBmpH
        )
    }

    private fun bakeSticker(item: OverlayItem): Bitmap? {
        if (item.mediaPath.isNotBlank()) {
            return bakeImage(item)
        }
        val glyph = item.text
        if (glyph.isEmpty()) return null

        val effScale = bakeScale.coerceIn(1.0f, 2.5f)
        val size = (256 * effScale).roundToInt().coerceIn(256, 1024)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 170f * effScale
            textAlign = Paint.Align.CENTER
            setShadowLayer(14f * effScale, 0f, 6f * effScale, 0x55000000.toInt())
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

    private fun bakeImage(item: OverlayItem): Bitmap? {
        val path = item.mediaPath
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.exists() || !file.canRead()) return null

        val boundsOpts = android.graphics.BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        android.graphics.BitmapFactory.decodeFile(path, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        // Scale max dimension cleanly with bakeScale (1024px in live preview, up to 2048px in 4K export)
        val maxImageDim = (1024f * bakeScale.coerceIn(1.0f, 2.0f))
            .roundToInt()
            .coerceIn(1024, minOf(2048, maxSupportedTextureSize()))
        var sampleSize = 1
        val maxDim = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        while (maxDim / (sampleSize * 2) >= maxImageDim) {
            sampleSize *= 2
        }

        val decodeOpts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rawBitmap = android.graphics.BitmapFactory.decodeFile(path, decodeOpts) ?: return null

        // Respect EXIF orientation
        val orientation = try {
            val exif = ExifInterface(path)
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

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
            if (rotated != rawBitmap) {
                rawBitmap.recycle()
            }
            rotated
        } else {
            rawBitmap
        }

        // Clamp final dimension <= maxImageDim if still slightly over
        val curMax = maxOf(oriented.width, oriented.height)
        if (curMax > maxImageDim) {
            val scale = maxImageDim.toFloat() / curMax.toFloat()
            val finalW = (oriented.width * scale).roundToInt().coerceAtLeast(1)
            val finalH = (oriented.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(oriented, finalW, finalH, true)
            if (scaled != oriented) {
                oriented.recycle()
            }
            return scaled
        }
        return oriented
    }

    /**
     * Computes target dimensions for PIP video frame extraction.
     * Live preview caps at 640px for smooth decode; offline export honors tier-appropriate [maxDimCap].
     */
    private fun computePipTargetDimensions(
        intrinsicWidth: Int,
        intrinsicHeight: Int,
        maxDimCap: Int = 640
    ): Pair<Int, Int> {
        val inW = if (intrinsicWidth > 0) intrinsicWidth else 640
        val inH = if (intrinsicHeight > 0) intrinsicHeight else 360
        val maxDim = maxDimCap.coerceIn(320, maxSupportedTextureSize())
        val cappedMax = minOf(maxOf(inW, inH), maxDim)
        val targetW: Int
        val targetH: Int
        if (inW >= inH) {
            targetW = cappedMax
            targetH = ((cappedMax.toLong() * inH.toLong()) / inW.toLong()).toInt().coerceAtLeast(16)
        } else {
            targetH = cappedMax
            targetW = ((cappedMax.toLong() * inW.toLong()) / inH.toLong()).toInt().coerceAtLeast(16)
        }
        return Pair(((targetW / 2) * 2).coerceAtLeast(16), ((targetH / 2) * 2).coerceAtLeast(16))
    }

    /**
     * Extracts a scaled video frame from the thread-safe bounded retriever pool.
     * - Live preview prefers 640px all-intra proxy when available.
     * - Offline export ([preferOriginalSource] = true) prefers original high-res source media,
     *   falling back to proxy only if original decode fails.
     */
    private fun extractScaledVideoFrame(
        path: String,
        targetSourceUs: Long,
        targetW: Int,
        targetH: Int,
        preferKeyframeFastPath: Boolean,
        preferOriginalSource: Boolean = false
    ): Bitmap? {
        if (path.isEmpty()) return null
        val store = proxyStore ?: defaultProxyStore
        val proxyPath = store?.getReadyProxyPath(path)
        val primaryPath = if (preferOriginalSource || proxyPath == null) path else proxyPath
        val secondaryPath = if (primaryPath == path) proxyPath else path
        val usingProxyPrimary = (primaryPath == proxyPath && proxyPath != null)
        val effectiveOption = if (!usingProxyPrimary && preferKeyframeFastPath) {
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        } else {
            MediaMetadataRetriever.OPTION_CLOSEST
        }

        val safeUs = targetSourceUs.coerceAtLeast(0L)
        var bmp = retrieverPool.decodeFrame(
            path = primaryPath,
            targetSourceUs = safeUs,
            option = effectiveOption,
            targetW = targetW,
            targetH = targetH
        )
        // On some codecs / near clip tails, OPTION_CLOSEST returns null; retry with OPTION_CLOSEST_SYNC
        // so Video PIP layers never silently vanish during offline export.
        if (bmp == null && effectiveOption != MediaMetadataRetriever.OPTION_CLOSEST_SYNC) {
            bmp = retrieverPool.decodeFrame(
                path = primaryPath,
                targetSourceUs = safeUs,
                option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                targetW = targetW,
                targetH = targetH
            )
        }
        if (bmp == null && secondaryPath != null && secondaryPath != primaryPath) {
            val fallbackOption = if (preferKeyframeFastPath && !preferOriginalSource) {
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            } else {
                MediaMetadataRetriever.OPTION_CLOSEST
            }
            bmp = retrieverPool.decodeFrame(
                path = secondaryPath,
                targetSourceUs = safeUs,
                option = fallbackOption,
                targetW = targetW,
                targetH = targetH
            )
            if (bmp == null && fallbackOption != MediaMetadataRetriever.OPTION_CLOSEST_SYNC) {
                bmp = retrieverPool.decodeFrame(
                    path = secondaryPath,
                    targetSourceUs = safeUs,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    targetW = targetW,
                    targetH = targetH
                )
            }
        }
        return bmp
    }

    /**
     * Dynamic frame-accurate video overlay texture retrieval.
     * - Quantizes to effectiveFps buckets so texture only updates when frame advances.
     * - Offline Export: Synchronously extracts exact full-resolution frame at targetSourceUs (OPTION_CLOSEST),
     *   supporting up to 60fps matching [exportFpsOverride].
     * - Live Preview: Non-blocking background decode on pipDecodeExecutor with zero GL thread allocations (Rule R10).
     */
    fun getOrUpdateVideoTexture(
        item: OverlayItem,
        timelineUs: Long,
        isSynchronous: Boolean = false,
        exportFpsOverride: Int = 0,
        exportMaxDimOverride: Int = 0
    ): CachedOverlayTex? {
        if (item.mediaPath.isEmpty()) return null
        drainPendingPruneOnGlThread(item.id)
        val localUs = (timelineUs - item.startUs).coerceAtLeast(0L)
        val speedVal = if (item.speed > 0f) item.speed.toDouble() else 1.0
        val rawSourceUs = item.sourceInUs + (localUs.toDouble() * speedVal).toLong()
        val targetSourceUs = if (item.naturalDurationUs > 0L) {
            rawSourceUs.coerceIn(0L, (item.naturalDurationUs - 1_000L).coerceAtLeast(0L))
        } else {
            rawSourceUs.coerceAtLeast(0L)
        }
        val effectiveFps = if (isSynchronous && exportFpsOverride > 0) {
            exportFpsOverride.coerceIn(15, 60)
        } else {
            pipUpdateFps.coerceIn(10, 30)
        }
        val bucketStepUs = 1_000_000L / effectiveFps.toLong()
        val frameBucket = targetSourceUs / bucketStepUs

        if (isSynchronous) {
            // Offline Export: 100% frame-accurate synchronous decode at full export tier resolution
            val state = videoStates.getOrPut(item.id) { VideoPipState(item.id) }
            if (state.currentBucket != frameBucket || state.texEntry.texId == 0 || state.mediaPath != item.mediaPath) {
                state.mediaPath = item.mediaPath
                val maxExportDim = if (exportMaxDimOverride > 0) exportMaxDimOverride else defaultExportPipMaxDim
                val (targetW, targetH) = computePipTargetDimensions(
                    intrinsicWidth = item.intrinsicWidth,
                    intrinsicHeight = item.intrinsicHeight,
                    maxDimCap = maxExportDim
                )
                val bmp = extractScaledVideoFrame(
                    path = item.mediaPath,
                    targetSourceUs = targetSourceUs,
                    targetW = targetW,
                    targetH = targetH,
                    preferKeyframeFastPath = false,
                    preferOriginalSource = true
                )
                if (bmp != null && !bmp.isRecycled) {
                    val w = bmp.width
                    val h = bmp.height
                    if (w <= 0 || h <= 0) {
                        bmp.recycle()
                    } else {
                        val targetTexId = if (state.texEntry.texId > 0) {
                            state.texEntry.texId
                        } else {
                            GLES20.glGenTextures(1, tempTexIds, 0)
                            tempTexIds[0]
                        }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTexId)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        bmp.recycle()

                        state.texEntry.texId = targetTexId
                        state.texEntry.width = w
                        state.texEntry.height = h
                        state.currentBucket = frameBucket
                        pruneToBudget(item.id)
                    }
                }
            }
            if (state.texEntry.texId > 0) {
                state.texEntry.lastUsedNs = ++accessCounter
                return state.texEntry
            }
            return null
        }

        // Live Preview: Non-blocking asynchronous decoding
        var state = videoStates[item.id]
        if (state == null) {
            val newState = VideoPipState(item.id)
            newState.decodeTask = Runnable {
                if (isReleased || newState.removed) {
                    newState.isDecoding = false
                    return@Runnable
                }
                val path = newState.mediaPath
                val decodeBucket = newState.targetBucket
                val decodeSourceUs = newState.targetSourceUs
                val fastKeyframe = newState.useKeyframeFastPath
                val (dstW, dstH) = computePipTargetDimensions(newState.intrinsicWidth, newState.intrinsicHeight)
                val t0 = System.nanoTime()
                val decoded = extractScaledVideoFrame(
                    path = path,
                    targetSourceUs = decodeSourceUs,
                    targetW = dstW,
                    targetH = dstH,
                    preferKeyframeFastPath = fastKeyframe
                )
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                newState.lastDecodeDurationMs = elapsedMs
                if (decoded != null && !decoded.isRecycled) {
                    var shouldNotify = false
                    synchronized(newState.lock) {
                        if (isReleased || newState.removed) {
                            decoded.recycle()
                        } else {
                            val old = newState.backBitmap
                            newState.backBitmap = decoded
                            newState.pendingDecodedBucket = decodeBucket
                            newState.hasDirtyBitmap = true
                            shouldNotify = true
                            if (old != null && old != decoded && !old.isRecycled) {
                                old.recycle()
                            }
                        }
                    }
                    if (shouldNotify) {
                        newState.lastFailedBucket = -1L
                        onFrameReady?.invoke()
                    }
                } else {
                    newState.lastFailedBucket = decodeBucket
                    newState.lastFailedAtMs = System.currentTimeMillis()
                }
                newState.isDecoding = false
            }
            videoStates[item.id] = newState
            state = newState
        }

        // Keep live PiP metadata up to date even if the user replaces or edits the item
        if (state.mediaPath != item.mediaPath) {
            state.mediaPath = item.mediaPath
            state.currentBucket = -1L
            state.lastFailedBucket = -1L
            state.lastDecodeDurationMs = 0L
        }
        state.intrinsicWidth = item.intrinsicWidth
        state.intrinsicHeight = item.intrinsicHeight

        // Upload ready decoded frame on GL thread
        if (state.hasDirtyBitmap) {
            var bmpToUpload: Bitmap? = null
            var uploadedBucket = state.currentBucket
            synchronized(state.lock) {
                bmpToUpload = state.backBitmap
                uploadedBucket = state.pendingDecodedBucket
                state.backBitmap = null
                state.hasDirtyBitmap = false
            }
            if (bmpToUpload != null && !bmpToUpload!!.isRecycled) {
                val w = bmpToUpload!!.width
                val h = bmpToUpload!!.height
                if (w <= 0 || h <= 0) {
                    bmpToUpload!!.recycle()
                } else {
                    val targetTexId = if (state.texEntry.texId > 0) {
                        state.texEntry.texId
                    } else {
                        GLES20.glGenTextures(1, tempTexIds, 0)
                        tempTexIds[0]
                    }
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTexId)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmpToUpload, 0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                    bmpToUpload!!.recycle()

                    state.texEntry.texId = targetTexId
                    state.texEntry.width = w
                    state.texEntry.height = h
                    state.currentBucket = uploadedBucket
                    pruneToBudget(item.id)
                }
            }
        }

        // Trigger background decoding if timestamp bucket advanced (and not cooling down after a decode failure)
        val nowMs = System.currentTimeMillis()
        val skipFailed = PipDecodePolicy.shouldSkipFailedBucket(
            failedBucket = state.lastFailedBucket,
            targetBucket = frameBucket,
            lastFailedAtMs = state.lastFailedAtMs,
            nowMs = nowMs
        )
        if (state.currentBucket != frameBucket && !state.isDecoding && !skipFailed) {
            val store = proxyStore ?: defaultProxyStore
            val hasProxy = store?.getReadyProxyPath(item.mediaPath) != null
            state.useKeyframeFastPath = PipDecodePolicy.shouldUseKeyframeFastPath(
                isSynchronousExport = false,
                hasReadyProxy = hasProxy,
                lastBucket = state.currentBucket,
                targetBucket = frameBucket,
                lastDecodeDurationMs = state.lastDecodeDurationMs
            )
            state.targetBucket = frameBucket
            state.targetSourceUs = targetSourceUs
            state.isDecoding = true
            try {
                pipDecodeExecutor.execute(state.decodeTask)
            } catch (_: Throwable) {
                state.isDecoding = false
            }
        }

        if (state.texEntry.texId > 0) {
            state.texEntry.lastUsedNs = ++accessCounter
            return state.texEntry
        }
        return null
    }

    override fun getTexture(item: OverlayItem): LayerTexture? = getOrBakeTexture(item)

    override fun getTexture(
        item: OverlayItem,
        overlayScale: Float,
        displayWidth: Int,
        displayHeight: Int
    ): LayerTexture? = getOrBakeTexture(
        item = item,
        overlayScale = overlayScale,
        displayWidth = displayWidth,
        displayHeight = displayHeight
    )

    override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture? =
        getOrUpdateVideoTexture(item, timelineUs, isSynchronous = false)

    override fun releaseTexture(itemId: String) = remove(itemId)

    override fun releaseKind(kind: String) = clearKind(kind)

    fun clearKind(kind: String) {
        val deleteIds = IntArray(1)
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.kind.equals(kind, ignoreCase = true)) {
                if (entry.value.texId > 0) {
                    deleteIds[0] = entry.value.texId
                    GLES20.glDeleteTextures(1, deleteIds, 0)
                    entry.value.texId = 0
                }
                bakedDimensions.remove(entry.key)
                iterator.remove()
            }
        }
    }

    fun remove(itemId: String) {
        bakedDimensions.remove(itemId)
        val cached = cache.remove(itemId)
        if (cached != null && cached.texId > 0) {
            tempTexIds[0] = cached.texId
            GLES20.glDeleteTextures(1, tempTexIds, 0)
            cached.texId = 0
        }
        val vState = videoStates.remove(itemId)
        if (vState != null) {
            if (vState.texEntry.texId > 0) {
                tempTexIds[0] = vState.texEntry.texId
                GLES20.glDeleteTextures(1, tempTexIds, 0)
                vState.texEntry.texId = 0
            }
            synchronized(vState.lock) {
                vState.removed = true
                vState.hasDirtyBitmap = false
                vState.backBitmap?.recycle()
                vState.backBitmap = null
            }
        }
    }

    fun clear() {
        val glActive = hasCurrentGlContext()
        for (entry in cache.values) {
            if (entry.texId > 0) {
                if (glActive) {
                    tempTexIds[0] = entry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                }
                entry.texId = 0
            }
        }
        cache.clear()
        bakedDimensions.clear()

        for (vState in videoStates.values) {
            if (vState.texEntry.texId > 0) {
                if (glActive) {
                    tempTexIds[0] = vState.texEntry.texId
                    GLES20.glDeleteTextures(1, tempTexIds, 0)
                }
                vState.texEntry.texId = 0
            }
            synchronized(vState.lock) {
                vState.removed = true
                vState.backBitmap?.recycle()
                vState.backBitmap = null
                vState.hasDirtyBitmap = false
            }
        }
        videoStates.clear()
    }

    fun release() {
        isReleased = true
        onFrameReady = null
        try {
            pipDecodeExecutor.shutdownNow()
            pipDecodeExecutor.awaitTermination(150L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {}
        retrieverPool.release()
        clear()
    }

    companion object {
        @Volatile
        var defaultProxyStore: ProxyStore? = null

        @Volatile
        var defaultMaxByteBudget: Long = 128L * 1024L * 1024L

        @Volatile
        var defaultPipUpdateFps: Int = 30

        @Volatile
        var defaultExportPipMaxDim: Int = 1080

        fun defaultPipDecodeThreads(): Int =
            if (Runtime.getRuntime().availableProcessors() >= 4) 2 else 1

        fun pruneDefaultCache() {
            PreviewRenderer.activeInstance?.overlayTextureCache?.requestPrune()
        }

        fun requestRemoveFromDefaultCache(itemId: String) {
            PreviewRenderer.activeInstance?.overlayTextureCache?.requestRemove(itemId)
        }
    }
}

private class VideoPipState(
    val itemId: String,
    val texEntry: CachedOverlayTex = CachedOverlayTex(),
    @Volatile var mediaPath: String = "",
    @Volatile var intrinsicWidth: Int = 640,
    @Volatile var intrinsicHeight: Int = 360,
    var currentBucket: Long = -1L,
    var pendingDecodedBucket: Long = -1L,
    @Volatile var targetBucket: Long = -1L,
    @Volatile var targetSourceUs: Long = 0L,
    @Volatile var useKeyframeFastPath: Boolean = false,
    @Volatile var lastDecodeDurationMs: Long = 0L,
    @Volatile var lastFailedBucket: Long = -1L,
    @Volatile var lastFailedAtMs: Long = 0L,
    @Volatile var isDecoding: Boolean = false,
    @Volatile var hasDirtyBitmap: Boolean = false,
    @Volatile var removed: Boolean = false,
    var backBitmap: Bitmap? = null,
    val lock: Any = Any()
) {
    var decodeTask: Runnable? = null
}

private class RetrieverPool(private val maxEntries: Int = 4) {
    private val entries = ArrayList<RetrieverEntry>(maxEntries)
    @Volatile
    private var released = false

    class RetrieverEntry(
        var path: String = "",
        val retriever: MediaMetadataRetriever = MediaMetadataRetriever().also {
            ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
        },
        var lastUsedTime: Long = 0L,
        val lock: Any = Any()
    )

    @Synchronized
    private fun acquireEntry(path: String): RetrieverEntry? {
        if (released || path.isEmpty()) return null
        val now = System.currentTimeMillis()
        val existing = entries.firstOrNull { it.path == path }
        if (existing != null) {
            existing.lastUsedTime = now
            return existing
        }
        if (entries.size < maxEntries) {
            val entry = RetrieverEntry(path, MediaMetadataRetriever().also {
                ResourceTracker.onCreated(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
            }, now)
            return try {
                entry.retriever.setDataSource(path)
                entries.add(entry)
                entry
            } catch (_: Throwable) {
                try {
                    entry.retriever.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
                } catch (_: Throwable) {}
                null
            }
        }
        val lru = entries.minByOrNull { it.lastUsedTime } ?: entries[0]
        synchronized(lru.lock) {
            return try {
                lru.retriever.setDataSource(path)
                lru.path = path
                lru.lastUsedTime = now
                lru
            } catch (_: Throwable) {
                // Failed setDataSource can leave the native MediaMetadataRetriever in a broken state
                // while lru.path still points at an older media file; evict and release it cleanly.
                lru.path = ""
                entries.remove(lru)
                try {
                    lru.retriever.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
                } catch (_: Throwable) {}
                null
            }
        }
    }

    /**
     * Thread-safely decodes a scaled frame using a per-entry lock so concurrent
     * pipDecodeExecutor threads never invoke JNI on the same MediaMetadataRetriever simultaneously.
     */
    fun decodeFrame(
        path: String,
        targetSourceUs: Long,
        option: Int,
        targetW: Int,
        targetH: Int
    ): Bitmap? {
        val entry = acquireEntry(path) ?: return null
        synchronized(entry.lock) {
            if (released || entry.path != path) return null
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    entry.retriever.getScaledFrameAtTime(targetSourceUs, option, targetW, targetH)
                        ?: entry.retriever.getFrameAtTime(targetSourceUs, option)
                } else {
                    entry.retriever.getFrameAtTime(targetSourceUs, option)
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    @Synchronized
    fun release() {
        released = true
        for (e in entries) {
            synchronized(e.lock) {
                try {
                    e.retriever.release()
                    ResourceTracker.onReleased(ResourceTracker.ResourceType.MEDIA_METADATA_RETRIEVER, "RetrieverPool")
                } catch (_: Throwable) {}
            }
        }
        entries.clear()
    }
}

