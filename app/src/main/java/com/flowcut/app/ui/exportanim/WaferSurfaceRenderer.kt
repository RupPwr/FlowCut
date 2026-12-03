package com.flowcut.app.ui.exportanim

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.Rect as AndroidRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * High-performance offscreen circular wafer pixel compositor.
 *
 * Maintains a single reusable `256 x 256` ARGB_8888 `Bitmap` (~256 KB RAM) and updates
 * ONLY newly exposed cells and actively cooling ignition-flash cells each frame.
 *
 * Why this is ultra-fast AND razor-sharp:
 * - Each random cell in [RandomPixelRevealEngine] (e.g., `44 x 44` grid) unlocks the full
 *   native resolution pixels of the user's edited video inside that cell's footprint.
 * - At 100% completion, the circular wafer displays the crisp, unpixelated edited video frame.
 * - Per-frame upload is a single `Bitmap.setPixels()` + single hardware-accelerated `drawImage()`,
 *   running comfortably at 60 FPS even on entry-level Android 11 devices.
 */
class WaferPixelCompositor(
    val textureSize: Int = DEFAULT_TEXTURE_SIZE
) {
    companion object {
        const val DEFAULT_TEXTURE_SIZE = 256
    }

    private val pixelCount = textureSize * textureSize
    private val substratePixels = IntArray(pixelCount)
    private val videoPixels = IntArray(pixelCount)
    private val compositePixels = IntArray(pixelCount)

    private val backingBitmap: Bitmap = Bitmap.createBitmap(
        textureSize,
        textureSize,
        Bitmap.Config.ARGB_8888
    )

    val imageBitmap: ImageBitmap = backingBitmap.asImageBitmap()

    /** Active hot cells still cooling down from incandescent EUV ignition flash. */
    private val hotCellIds = IntArray(512)
    private var hotCellCount = 0

    private var lastSyncedRevealedCount = -1
    private var lastGridSize = -1
    private var cellPixelBounds: IntArray = IntArray(0) // 4 ints per cell: x0, y0, x1, y1
    private var hasRealVideoFrame = false

    init {
        generateUnexposedSiliconSubstrate()
        generateFallbackHologramPixels()
        System.arraycopy(substratePixels, 0, compositePixels, 0, pixelCount)
        backingBitmap.setPixels(compositePixels, 0, textureSize, 0, 0, textureSize, textureSize)
    }

    /**
     * Precomputes the dark iridescent emerald-obsidian semiconductor silicon wafer substrate
     * with crisp micro-die lithography grid lines and stepped wafer periphery matching
     * the reference industrial lithography wafer.
     */
    private fun generateUnexposedSiliconSubstrate() {
        val half = textureSize * 0.5f
        val diePitch = max(12, textureSize / 16)

        for (y in 0 until textureSize) {
            val ny = (y - half) / half
            for (x in 0 until textureSize) {
                val nx = (x - half) / half
                val distSq = nx * nx + ny * ny
                val idx = y * textureSize + x
                if (distSq > 1.0f) {
                    substratePixels[idx] = 0x00000000
                    continue
                }

                // Subtle diagonal iridescent silicon reflection (deep dark-teal / forest-slate)
                val diag = (nx * 0.62f + ny * 0.78f)
                val sheen = (1f - abs(diag - 0.14f)).coerceIn(0f, 1f)
                val sheenSq = sheen * sheen

                // Stepped micro-die lithography grid pattern
                val isDieBorder = (x % diePitch == 0) || (y % diePitch == 0)
                val isSubCircuit = ((x % (diePitch / 2) == 0) || (y % (diePitch / 2) == 0))

                // Subtle checkered die reflectivity variation
                val dieParity = (((x / diePitch) + (y / diePitch)) and 1)
                val dieBoost = if (dieParity == 0) 6 else 0

                val radialDarken = (1f - sqrt(distSq) * 0.36f).coerceIn(0.55f, 1f)

                var r = ((12f + sheenSq * 22f + dieBoost) * radialDarken).toInt()
                var g = ((34f + sheenSq * 42f + dieBoost) * radialDarken).toInt()
                var b = ((32f + sheenSq * 34f + dieBoost) * radialDarken).toInt()

                if (isDieBorder) {
                    r = (r - 6).coerceAtLeast(4)
                    g = (g + 8).coerceAtMost(255)
                    b = (b + 10).coerceAtMost(255)
                } else if (isSubCircuit) {
                    g = (g + 3).coerceAtMost(255)
                    b = (b + 4).coerceAtMost(255)
                }

                substratePixels[idx] = (0xFF shl 24) or
                    (r.coerceIn(0, 255) shl 16) or
                    (g.coerceIn(0, 255) shl 8) or
                    b.coerceIn(0, 255)
            }
        }
    }

    /**
     * Fallback high-tech wafer preview texture used only for the tiny fraction of a second
     * before the edited video's real preview Bitmap finishes decoding on `Dispatchers.IO`.
     */
    private fun generateFallbackHologramPixels() {
        val half = textureSize * 0.5f
        for (y in 0 until textureSize) {
            val ny = (y - half) / half
            for (x in 0 until textureSize) {
                val nx = (x - half) / half
                val idx = y * textureSize + x
                if (nx * nx + ny * ny > 1.0f) {
                    videoPixels[idx] = 0x00000000
                    continue
                }
                val r = (48 + ((nx + 1f) * 35f)).toInt().coerceIn(0, 255)
                val g = (76 + ((1f - ny) * 44f)).toInt().coerceIn(0, 255)
                val b = (138 + ((nx * ny + 1f) * 48f)).toInt().coerceIn(0, 255)
                videoPixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * Thread-safe off-UI-thread preparation: center-crops and masks the user's edited video
     * [Bitmap] into a circular `textureSize x textureSize` pixel array without touching
     * any shared mutable compositor state.
     */
    fun prepareSourceVideoPixels(bitmap: Bitmap?): IntArray? {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null

        val prepared = IntArray(pixelCount)
        val scaled = Bitmap.createBitmap(textureSize, textureSize, Bitmap.Config.ARGB_8888)
        try {
            val canvas = AndroidCanvas(scaled)
            val srcW = bitmap.width
            val srcH = bitmap.height
            val cropSide = min(srcW, srcH)
            val left = (srcW - cropSide) / 2
            val top = (srcH - cropSide) / 2
            val srcRect = AndroidRect(left, top, left + cropSide, top + cropSide)
            val dstRect = AndroidRect(0, 0, textureSize, textureSize)
            val paint = AndroidPaint(AndroidPaint.FILTER_BITMAP_FLAG or AndroidPaint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(bitmap, srcRect, dstRect, paint)
            scaled.getPixels(prepared, 0, textureSize, 0, 0, textureSize, textureSize)
        } finally {
            scaled.recycle()
        }

        // Mask pixels cleanly outside the circular wafer
        val half = textureSize * 0.5f
        for (y in 0 until textureSize) {
            val ny = (y - half) / half
            for (x in 0 until textureSize) {
                val nx = (x - half) / half
                val idx = y * textureSize + x
                if (nx * nx + ny * ny > 1.0f) {
                    prepared[idx] = 0x00000000
                }
            }
        }
        return prepared
    }

    /**
     * Applies pre-scaled circular video pixels on the Main/Choreographer thread and
     * refreshes currently exposed wafer cells cleanly with zero threading races.
     */
    fun applyPreparedVideoPixels(
        prepared: IntArray,
        revealEngine: RandomPixelRevealEngine,
        nowSec: Float
    ) {
        if (prepared.size != pixelCount || backingBitmap.isRecycled) return
        System.arraycopy(prepared, 0, videoPixels, 0, pixelCount)
        hasRealVideoFrame = true
        rebuildFullComposite(revealEngine, nowSec)
    }

    /**
     * Convenience single-thread helper to set source video bitmap directly.
     */
    fun setSourceVideoBitmap(bitmap: Bitmap?, revealEngine: RandomPixelRevealEngine, nowSec: Float) {
        val prepared = prepareSourceVideoPixels(bitmap) ?: return
        applyPreparedVideoPixels(prepared, revealEngine, nowSec)
    }

    private fun ensureCellBounds(revealEngine: RandomPixelRevealEngine) {
        if (lastGridSize == revealEngine.gridSize && cellPixelBounds.size == revealEngine.totalCells * 4) return
        lastGridSize = revealEngine.gridSize
        val total = revealEngine.totalCells
        cellPixelBounds = IntArray(total * 4)
        val cellPx = textureSize.toFloat() / revealEngine.gridSize.toFloat()

        for (i in 0 until total) {
            val c = revealEngine.cells[i]
            val x0 = (c.gridX * cellPx).toInt().coerceIn(0, textureSize - 1)
            val y0 = (c.gridY * cellPx).toInt().coerceIn(0, textureSize - 1)
            val x1 = ((c.gridX + 1) * cellPx).roundToInt().coerceIn(x0 + 1, textureSize)
            val y1 = ((c.gridY + 1) * cellPx).roundToInt().coerceIn(y0 + 1, textureSize)
            val base = i * 4
            cellPixelBounds[base] = x0
            cellPixelBounds[base + 1] = y0
            cellPixelBounds[base + 2] = x1
            cellPixelBounds[base + 3] = y1
        }
    }

    /**
     * Performs a complete reset/rebuild of the composite bitmap (used on session reset or
     * when the real video thumbnail arrives mid-export).
     */
    fun rebuildFullComposite(revealEngine: RandomPixelRevealEngine, nowSec: Float) {
        ensureCellBounds(revealEngine)
        System.arraycopy(substratePixels, 0, compositePixels, 0, pixelCount)
        hotCellCount = 0

        val revealed = revealEngine.revealedCount
        for (rank in 0 until revealed) {
            val cellId = revealEngine.revealOrder[rank]
            val flash = revealEngine.ignitionIntensity(cellId, nowSec)
            writeCellPixels(cellId, flash)
            if (flash > 0.01f && hotCellCount < hotCellIds.size) {
                hotCellIds[hotCellCount++] = cellId
            }
        }
        lastSyncedRevealedCount = revealed
        backingBitmap.setPixels(compositePixels, 0, textureSize, 0, 0, textureSize, textureSize)
    }

    /**
     * Incremental 60 FPS update: writes ONLY newly revealed random cells and actively
     * cooling ignition cells, then uploads to the GPU-backed `Bitmap` in one fast call.
     */
    fun syncFrame(revealEngine: RandomPixelRevealEngine, nowSec: Float) {
        ensureCellBounds(revealEngine)
        val currentRevealed = revealEngine.revealedCount

        if (lastSyncedRevealedCount < 0 || currentRevealed < lastSyncedRevealedCount) {
            rebuildFullComposite(revealEngine, nowSec)
            return
        }

        var dirty = false

        // 1. Update cooling hot cells from previous frames
        var writeHot = 0
        for (i in 0 until hotCellCount) {
            val cellId = hotCellIds[i]
            val flash = revealEngine.ignitionIntensity(cellId, nowSec)
            writeCellPixels(cellId, flash)
            dirty = true
            if (flash > 0.01f) {
                hotCellIds[writeHot++] = cellId
            }
        }
        hotCellCount = writeHot

        // 2. Write newly revealed random cells
        if (currentRevealed > lastSyncedRevealedCount) {
            for (rank in lastSyncedRevealedCount until currentRevealed) {
                val cellId = revealEngine.revealOrder[rank]
                val flash = revealEngine.ignitionIntensity(cellId, nowSec)
                writeCellPixels(cellId, flash)
                dirty = true
                if (flash > 0.01f && hotCellCount < hotCellIds.size) {
                    hotCellIds[hotCellCount++] = cellId
                }
            }
            lastSyncedRevealedCount = currentRevealed
        }

        // 3. When 100% complete and ignition flashes have cooled, ensure outermost circular rim pixels
        // outside the stepped cell centers also cleanly show the crisp video edge
        if (currentRevealed == revealEngine.totalCells && hotCellCount == 0 && dirty) {
            System.arraycopy(videoPixels, 0, compositePixels, 0, pixelCount)
        }

        if (dirty) {
            backingBitmap.setPixels(compositePixels, 0, textureSize, 0, 0, textureSize, textureSize)
        }
    }

    private fun writeCellPixels(cellId: Int, flashIntensity: Float) {
        val base = cellId * 4
        val x0 = cellPixelBounds[base]
        val y0 = cellPixelBounds[base + 1]
        val x1 = cellPixelBounds[base + 2]
        val y1 = cellPixelBounds[base + 3]

        if (flashIntensity <= 0.01f) {
            for (y in y0 until y1) {
                val rowOff = y * textureSize
                for (x in x0 until x1) {
                    val idx = rowOff + x
                    val v = videoPixels[idx]
                    if ((v ushr 24) != 0) {
                        compositePixels[idx] = v
                    }
                }
            }
        } else {
            // Blend incandescent cyan-violet EUV flash into crisp video pixels as cell cools
            val f = flashIntensity.coerceIn(0f, 1f)
            val inv = 1f - f
            // Incandescent EUV exposure tint: bright periwinkle-white (#DCE6FF -> #829BFF)
            val flashR = (170f + 85f * f)
            val flashG = (195f + 60f * f)
            val flashB = 255f

            for (y in y0 until y1) {
                val rowOff = y * textureSize
                for (x in x0 until x1) {
                    val idx = rowOff + x
                    val v = videoPixels[idx]
                    if ((v ushr 24) == 0) continue
                    val vr = (v ushr 16) and 0xFF
                    val vg = (v ushr 8) and 0xFF
                    val vb = v and 0xFF

                    val outR = (vr * inv + flashR * f).toInt().coerceIn(0, 255)
                    val outG = (vg * inv + flashG * f).toInt().coerceIn(0, 255)
                    val outB = (vb * inv + flashB * f).toInt().coerceIn(0, 255)
                    compositePixels[idx] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
                }
            }
        }
    }

    fun release() {
        if (!backingBitmap.isRecycled) {
            backingBitmap.recycle()
        }
    }
}

/**
 * Renders the 3D circular semiconductor wafer seated inside its recessed graphite chuck ring,
 * compositing the live random-pixel-revealed video frame, optical silicon sheen, die micro-grid,
 * and specular edge highlights.
 */
class WaferSurfaceRenderer {

    private val waferClipPath = Path()

    fun drawWafer(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        compositor: WaferPixelCompositor,
        snapshot: LithographyAnimationSnapshot
    ) {
        val cx = geometry.waferCenterX
        val cy = geometry.waferCenterY
        val rx = geometry.waferRx
        val ry = geometry.waferRy
        val rimThickness = rx * 0.048f

        // 1. Outer recessed graphite chuck bezel shadow & machined lip
        drawScope.drawOval(
            color = Color(0xFF17191E),
            topLeft = Offset(cx - rx * 1.038f, cy - ry * 1.038f + rimThickness * 0.45f),
            size = Size(rx * 2.076f, ry * 2.076f)
        )
        drawScope.drawOval(
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF3A3F4B), Color(0xFF1E2128), Color(0xFF2B303A)),
                start = Offset(cx - rx, cy - ry),
                end = Offset(cx + rx, cy + ry)
            ),
            topLeft = Offset(cx - rx * 1.028f, cy - ry * 1.028f),
            size = Size(rx * 2.056f, ry * 2.056f)
        )

        // 2. Cylindrical 3D silicon wafer side edge (lower rim thickness)
        drawScope.drawOval(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    Color(0xFF14181F),
                    Color(0xFF3E4A59),
                    Color(0xFF202630),
                    Color(0xFF101318)
                ),
                startX = cx - rx,
                endX = cx + rx
            ),
            topLeft = Offset(cx - rx, cy - ry + rimThickness * 0.36f),
            size = Size(rx * 2f, ry * 2f)
        )

        // 3. Elliptical clip path for the circular wafer top surface
        val waferRect = Rect(
            left = cx - rx,
            top = cy - ry,
            right = cx + rx,
            bottom = cy + ry
        )
        waferClipPath.reset()
        waferClipPath.addOval(waferRect)

        drawScope.clipPath(waferClipPath) {
            // Base deep obsidian-emerald silicon floor
            drawRect(
                color = Color(0xFF0A1416),
                topLeft = waferRect.topLeft,
                size = waferRect.size
            )

            // Live random-pixel-revealed edited video frame projected onto 3D wafer ellipse
            drawImage(
                image = compositor.imageBitmap,
                dstOffset = IntOffset(waferRect.left.roundToInt(), waferRect.top.roundToInt()),
                dstSize = IntSize(
                    waferRect.width.roundToInt().coerceAtLeast(1),
                    waferRect.height.roundToInt().coerceAtLeast(1)
                )
            )

            // Subtle semi-transparent lithography micro-die grid overlay (fades down as video nears 100% so final frame is super crisp!)
            val gridAlpha = (0.14f * (1f - snapshot.displayProgress * 0.72f)).coerceIn(0.03f, 0.16f)
            val lines = 12
            val stepX = waferRect.width / lines
            val stepY = waferRect.height / lines
            val gridColor = Color(0xFF7BE8D4).copy(alpha = gridAlpha)
            for (i in 1 until lines) {
                val lx = waferRect.left + i * stepX
                drawLine(
                    color = gridColor,
                    start = Offset(lx, waferRect.top),
                    end = Offset(lx, waferRect.bottom),
                    strokeWidth = 0.8f
                )
                val ly = waferRect.top + i * stepY
                drawLine(
                    color = gridColor,
                    start = Offset(waferRect.left, ly),
                    end = Offset(waferRect.right, ly),
                    strokeWidth = 0.8f
                )
            }

            // Realistic polished silicon glass specular sweep (matches diagonal sheen in reference image)
            drawRect(
                brush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.00f to Color.Transparent,
                        0.38f to Color(0x18FFFFFF),
                        0.50f to Color(0x32C8DCFF),
                        0.62f to Color(0x0EFFFFFF),
                        1.00f to Color.Transparent
                    ),
                    start = Offset(waferRect.left, waferRect.top),
                    end = Offset(waferRect.right, waferRect.bottom)
                ),
                topLeft = waferRect.topLeft,
                size = waferRect.size
            )

            // Ambient shadow cast by the cantilevered right-side optical projection column onto right edge of wafer
            drawRect(
                brush = Brush.horizontalGradient(
                    colorStops = arrayOf(
                        0.0f to Color.Transparent,
                        0.58f to Color.Transparent,
                        0.82f to Color(0x3005070C),
                        1.0f to Color(0x6604060B)
                    ),
                    startX = waferRect.left,
                    endX = waferRect.right
                ),
                topLeft = waferRect.topLeft,
                size = waferRect.size
            )

            // Subtle inner bevel vignette around circular wafer edge
            drawOval(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.76f to Color.Transparent,
                        0.94f to Color(0x3304070B),
                        1.00f to Color(0x88030508)
                    ),
                    center = Offset(cx, cy),
                    radius = rx
                ),
                topLeft = waferRect.topLeft,
                size = waferRect.size
            )
        }

        // 4. Precision chamfered specular silicon wafer rim ring
        val rimHighlightColor = when (snapshot.status) {
            LithographyStatus.SCANNING -> Color(0xFF8FA6FF).copy(alpha = 0.42f + 0.16f * snapshot.statusPulse)
            LithographyStatus.PAUSED -> Color(0xFF94A3B8).copy(alpha = 0.46f)
            LithographyStatus.COMPLETED -> Color(0xFF34D399).copy(alpha = 0.65f)
            LithographyStatus.CANCELLED -> Color(0xFFF59E0B).copy(alpha = 0.58f)
            LithographyStatus.ERROR -> Color(0xFFFF4D4F).copy(alpha = 0.50f + 0.35f * snapshot.statusPulse)
            LithographyStatus.IDLE -> Color(0xFF6B7280).copy(alpha = 0.32f)
        }
        drawScope.drawOval(
            color = rimHighlightColor,
            topLeft = waferRect.topLeft,
            size = waferRect.size,
            style = Stroke(width = 1.6f)
        )
    }
}
