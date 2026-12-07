package com.flowcut.app.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.media.ExifInterface
import android.view.Surface
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Direct still-clip helper supporting zero-encode static image clips (JPEG/PNG/WebP/HEIC/BMP)
 * and lightweight `.fcolor` solid/gradient descriptors across preview playback, export,
 * timeline thumbnails, cover extraction, and clip reordering.
 */
object StillClipMediaDecoder {

    const val COLOR_FILE_EXTENSION: String = "fcolor"

    private const val DESCRIPTOR_HEADER = "FCOLOR_V1"

    private val STATIC_IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "gif", "avif"
    )

    data class ColorDescriptor(
        val width: Int,
        val height: Int,
        val primaryArgb: Int,
        val secondaryArgb: Int?
    )

    private fun extractExtension(path: String): String {
        val dot = path.lastIndexOf('.')
        if (dot < 0 || dot >= path.length - 1) return ""
        return path.substring(dot + 1).lowercase(Locale.US)
    }

    fun isColorPresetPath(path: String): Boolean {
        if (path.isEmpty()) return false
        return extractExtension(path) == COLOR_FILE_EXTENSION
    }

    fun isStaticImageFilePath(path: String): Boolean {
        if (path.isEmpty()) return false
        return extractExtension(path) in STATIC_IMAGE_EXTENSIONS
    }

    fun isDirectStillClipPath(path: String): Boolean {
        return isColorPresetPath(path) || isStaticImageFilePath(path)
    }

    fun writeColorDescriptor(
        destFile: File,
        width: Int,
        height: Int,
        primaryArgb: Int,
        secondaryArgb: Int?
    ) {
        destFile.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val content = buildString {
            append(DESCRIPTOR_HEADER).append('\n')
            append("width=").append(safeW).append('\n')
            append("height=").append(safeH).append('\n')
            append("primary=").append(primaryArgb).append('\n')
            if (secondaryArgb != null) {
                append("secondary=").append(secondaryArgb).append('\n')
            }
        }
        destFile.writeText(content, Charsets.UTF_8)
    }

    fun readColorDescriptor(path: String): ColorDescriptor? {
        if (path.isEmpty()) return null
        val file = File(path)
        if (!file.exists() || !file.isFile) return null
        return try {
            val lines = file.readLines(Charsets.UTF_8)
            if (lines.isEmpty()) return null
            var width = 0
            var height = 0
            var primary: Int? = null
            var secondary: Int? = null
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed == DESCRIPTOR_HEADER) continue
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val key = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                when (key) {
                    "width" -> width = value.toIntOrNull() ?: 0
                    "height" -> height = value.toIntOrNull() ?: 0
                    "primary" -> primary = parseIntOrHex(value)
                    "secondary" -> secondary = parseIntOrHex(value)
                }
            }
            val p = primary ?: return null
            if (width <= 0 || height <= 0) return null
            ColorDescriptor(
                width = width,
                height = height,
                primaryArgb = p,
                secondaryArgb = secondary
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseIntOrHex(raw: String): Int? {
        if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return null
        return if (raw.startsWith("0x", ignoreCase = true)) {
            raw.substring(2).toLongOrNull(16)?.toInt()
        } else if (raw.startsWith("#")) {
            raw.substring(1).toLongOrNull(16)?.toInt()
        } else {
            raw.toIntOrNull() ?: raw.toLongOrNull(16)?.toInt()
        }
    }

    fun decodePreviewBitmap(
        path: String,
        maxW: Int,
        maxH: Int,
        preferredConfig: Bitmap.Config = Bitmap.Config.RGB_565
    ): Bitmap? {
        if (path.isEmpty()) return null
        val safeMaxW = maxW.coerceAtLeast(1)
        val safeMaxH = maxH.coerceAtLeast(1)
        if (isColorPresetPath(path)) {
            val desc = readColorDescriptor(path) ?: return null
            val scale = minOf(
                safeMaxW.toFloat() / desc.width.toFloat(),
                safeMaxH.toFloat() / desc.height.toFloat(),
                1f
            )
            val outW = (desc.width * scale).roundToInt().coerceIn(1, safeMaxW)
            val outH = (desc.height * scale).roundToInt().coerceIn(1, safeMaxH)
            return try {
                val bmp = Bitmap.createBitmap(outW, outH, preferredConfig)
                val canvas = Canvas(bmp)
                drawColorDescriptor(canvas, outW, outH, desc)
                bmp
            } catch (_: Throwable) {
                null
            }
        }

        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            var sample = 1
            while (srcW / (sample * 2) >= safeMaxW && srcH / (sample * 2) >= safeMaxH) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = preferredConfig
            }
            var working = BitmapFactory.decodeFile(path, decodeOpts) ?: return null
            working = applyExifOrientationIfNeeded(path, working)

            if (working.width > safeMaxW || working.height > safeMaxH) {
                val scale = minOf(
                    safeMaxW.toFloat() / working.width.toFloat(),
                    safeMaxH.toFloat() / working.height.toFloat()
                )
                val outW = (working.width * scale).roundToInt().coerceAtLeast(1)
                val outH = (working.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = try {
                    Bitmap.createScaledBitmap(working, outW, outH, true)
                } catch (_: Throwable) {
                    working
                }
                if (scaled !== working) {
                    working.recycle()
                    working = scaled
                }
            }
            working
        } catch (_: Throwable) {
            null
        }
    }

    fun renderDirectStillToSurface(
        surface: Surface,
        surfaceTexture: SurfaceTexture?,
        clipWidth: Int,
        clipHeight: Int,
        path: String
    ): Boolean {
        if (!surface.isValid || path.isEmpty()) return false
        val file = File(path)
        if (!file.exists() || !file.isFile) return false

        val colorDesc = if (isColorPresetPath(path)) readColorDescriptor(path) else null
        if (isColorPresetPath(path) && colorDesc == null) return false

        val targetW = when {
            clipWidth > 0 -> clipWidth.coerceIn(64, 1920)
            colorDesc != null -> colorDesc.width.coerceIn(64, 1920)
            else -> 1080
        }
        val targetH = when {
            clipHeight > 0 -> clipHeight.coerceIn(64, 1920)
            colorDesc != null -> colorDesc.height.coerceIn(64, 1920)
            else -> 1920
        }

        val bitmapToDraw: Bitmap? = if (colorDesc == null) {
            decodePreviewBitmap(
                path = path,
                maxW = targetW,
                maxH = targetH,
                preferredConfig = Bitmap.Config.ARGB_8888
            ) ?: return false
        } else {
            null
        }

        return try {
            try {
                surfaceTexture?.setDefaultBufferSize(targetW, targetH)
            } catch (_: Throwable) {}

            val canvas = surface.lockCanvas(null) ?: return false
            try {
                val cw = canvas.width.coerceAtLeast(1)
                val ch = canvas.height.coerceAtLeast(1)
                if (colorDesc != null) {
                    drawColorDescriptor(canvas, cw, ch, colorDesc)
                } else if (bitmapToDraw != null) {
                    canvas.drawColor(Color.BLACK)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                    val srcRect = Rect(0, 0, bitmapToDraw.width, bitmapToDraw.height)
                    val dstRect = Rect(0, 0, cw, ch)
                    canvas.drawBitmap(bitmapToDraw, srcRect, dstRect, paint)
                }
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (bitmapToDraw != null && !bitmapToDraw.isRecycled) {
                bitmapToDraw.recycle()
            }
        }
    }

    private fun drawColorDescriptor(
        canvas: Canvas,
        width: Int,
        height: Int,
        desc: ColorDescriptor
    ) {
        val secondary = desc.secondaryArgb
        if (secondary == null || secondary == desc.primaryArgb) {
            canvas.drawColor(desc.primaryArgb)
        } else {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    height.toFloat().coerceAtLeast(1f),
                    desc.primaryArgb,
                    secondary,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    private fun applyExifOrientationIfNeeded(path: String, bmp: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bmp
        }
        return try {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (rotated !== bmp) {
                bmp.recycle()
            }
            rotated
        } catch (_: Throwable) {
            bmp
        }
    }
}
