package com.flowcut.app.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.view.Surface
import java.io.File
import java.util.Locale

/**
 * Zero-encode decoder & renderer for direct Still Clips (Photos and `.fcolor` Color/Gradient presets).
 *
 * Eliminates expensive 90-frame H.264 `.mp4` encoding during Gallery import:
 * - Colors / Gradients are stored as ~48-byte `.fcolor` descriptors and painted straight onto
 *   preview/export surfaces or tiny thumbnail bitmaps in < 1ms.
 * - Photos are stored directly as compact normalized JPEG/PNG/WebP assets and rendered cleanly
 *   onto [SurfaceTexture] or thumbnail canvases without invoking MediaExtractor or MediaCodec.
 */
object StillClipMediaDecoder {

    const val COLOR_FILE_EXTENSION = "fcolor"
    private const val COLOR_HEADER = "FCOLOR1"

    private val IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "bmp", "heic", "heif"
    )

    data class ColorClipDescriptor(
        val width: Int,
        val height: Int,
        val primaryArgb: Int,
        val secondaryArgb: Int?
    )

    fun isColorPresetPath(path: String): Boolean {
        if (path.isBlank()) return false
        return path.substringAfterLast('.', "").lowercase(Locale.US) == COLOR_FILE_EXTENSION
    }

    fun isStaticImageFilePath(path: String): Boolean {
        if (path.isBlank()) return false
        val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in IMAGE_EXTENSIONS
    }

    fun isDirectStillClipPath(path: String): Boolean =
        isColorPresetPath(path) || isStaticImageFilePath(path)

    fun writeColorDescriptor(
        destFile: File,
        width: Int,
        height: Int,
        primaryArgb: Int,
        secondaryArgb: Int?
    ) {
        val secPart = secondaryArgb?.toString() ?: ""
        destFile.writeText("$COLOR_HEADER|$width|$height|$primaryArgb|$secPart", Charsets.UTF_8)
    }

    fun readColorDescriptor(path: String): ColorClipDescriptor? {
        if (!isColorPresetPath(path)) return null
        val file = File(path)
        if (!file.exists() || !file.isFile) return null
        return try {
            val parts = file.readText(Charsets.UTF_8).trim().split('|')
            if (parts.size < 4 || parts[0] != COLOR_HEADER) return null
            val w = parts[1].toIntOrNull()?.coerceIn(64, 4096) ?: 720
            val h = parts[2].toIntOrNull()?.coerceIn(64, 4096) ?: 1280
            val primary = parts[3].toIntOrNull() ?: return null
            val secondary = parts.getOrNull(4)?.takeIf { it.isNotBlank() }?.toIntOrNull()
            ColorClipDescriptor(
                width = w,
                height = h,
                primaryArgb = primary,
                secondaryArgb = secondary
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun drawColorDescriptor(
        canvas: Canvas,
        width: Int,
        height: Int,
        descriptor: ColorClipDescriptor
    ) {
        val wF = width.coerceAtLeast(1).toFloat()
        val hF = height.coerceAtLeast(1).toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        val secondary = descriptor.secondaryArgb
        if (secondary != null) {
            paint.shader = LinearGradient(
                0f, 0f, wF, hF,
                descriptor.primaryArgb, secondary,
                Shader.TileMode.CLAMP
            )
        } else {
            paint.color = descriptor.primaryArgb
        }
        canvas.drawRect(0f, 0f, wF, hF, paint)
    }

    /**
     * Renders a direct still clip (`.fcolor` preset or normalized photo file) once into
     * [surface] / [surfaceTexture] so Android BufferQueue notifies `onFrameAvailableListener` for
     * both PreviewRenderer and ExportEngine without touching MediaCodec.
     */
    fun renderDirectStillToSurface(
        surface: Surface,
        surfaceTexture: SurfaceTexture,
        clipWidth: Int,
        clipHeight: Int,
        path: String
    ): Boolean {
        val file = File(path)
        if (!file.exists() || !file.isFile || !surface.isValid) return false

        if (isColorPresetPath(path)) {
            val descriptor = readColorDescriptor(path) ?: return false
            val targetW = clipWidth.coerceAtLeast(64)
            val targetH = clipHeight.coerceAtLeast(64)
            return renderCanvasToSurface(surface, surfaceTexture, targetW, targetH) { canvas, w, h ->
                drawColorDescriptor(canvas, w, h, descriptor)
            }
        }

        if (!isStaticImageFilePath(path)) return false
        val targetW = clipWidth.coerceAtLeast(64)
        val targetH = clipHeight.coerceAtLeast(64)
        val bitmap = decodeImageBitmapForDimensions(
            path = path,
            targetMaxW = targetW,
            targetMaxH = targetH,
            preferredConfig = Bitmap.Config.ARGB_8888
        ) ?: return false
        return try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            renderCanvasToSurface(surface, surfaceTexture, targetW, targetH) { canvas, w, h ->
                canvas.drawColor(Color.BLACK, PorterDuff.Mode.SRC)
                canvas.drawBitmap(bitmap, null, Rect(0, 0, w, h), paint)
            }
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * Decodes a compact bitmap for timeline filmstrips, clip reorder grids, cover previews,
     * and export lithography previews.
     */
    fun decodePreviewBitmap(
        path: String,
        maxW: Int,
        maxH: Int,
        preferredConfig: Bitmap.Config = Bitmap.Config.RGB_565
    ): Bitmap? {
        val safeMaxW = maxW.coerceAtLeast(16)
        val safeMaxH = maxH.coerceAtLeast(16)

        if (isColorPresetPath(path)) {
            val desc = readColorDescriptor(path) ?: return null
            val scale = minOf(safeMaxW.toFloat() / desc.width.toFloat(), safeMaxH.toFloat() / desc.height.toFloat())
            val outW = (desc.width * scale).toInt().coerceIn(8, safeMaxW)
            val outH = (desc.height * scale).toInt().coerceIn(8, safeMaxH)
            val bmp = try {
                Bitmap.createBitmap(outW, outH, preferredConfig)
            } catch (_: OutOfMemoryError) {
                return null
            }
            val canvas = Canvas(bmp)
            drawColorDescriptor(canvas, outW, outH, desc)
            return bmp
        }

        if (!isStaticImageFilePath(path)) return null
        return decodeImageBitmapForDimensions(path, safeMaxW, safeMaxH, preferredConfig)
    }

    private fun renderCanvasToSurface(
        surface: Surface,
        surfaceTexture: SurfaceTexture,
        width: Int,
        height: Int,
        drawBlock: (Canvas, Int, Int) -> Unit
    ): Boolean {
        return try {
            surfaceTexture.setDefaultBufferSize(width, height)
            val canvas = surface.lockCanvas(null) ?: return false
            try {
                drawBlock(canvas, canvas.width.coerceAtLeast(1), canvas.height.coerceAtLeast(1))
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun decodeImageBitmapForDimensions(
        path: String,
        targetMaxW: Int,
        targetMaxH: Int,
        preferredConfig: Bitmap.Config = Bitmap.Config.RGB_565
    ): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            var sample = 1
            while ((srcW / (sample * 2)) >= targetMaxW && (srcH / (sample * 2)) >= targetMaxH) {
                sample *= 2
            }

            val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
            val effectiveConfig = if (
                preferredConfig == Bitmap.Config.ARGB_8888 ||
                ext == "png" || ext == "webp"
            ) {
                Bitmap.Config.ARGB_8888
            } else {
                preferredConfig
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = effectiveConfig
            }
            val raw = BitmapFactory.decodeFile(path, opts) ?: return null
            if (raw.width <= targetMaxW && raw.height <= targetMaxH) {
                return raw
            }

            val scale = minOf(targetMaxW.toFloat() / raw.width.toFloat(), targetMaxH.toFloat() / raw.height.toFloat())
            val outW = (raw.width * scale).toInt().coerceAtLeast(2)
            val outH = (raw.height * scale).toInt().coerceAtLeast(2)
            val scaled = Bitmap.createScaledBitmap(raw, outW, outH, true)
            if (scaled !== raw && !raw.isRecycled) {
                raw.recycle()
            }
            scaled
        } catch (_: Throwable) {
            null
        }
    }
}
