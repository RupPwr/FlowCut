package com.flowcut.app.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.flowcut.app.model.Clip
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Creates direct, zero-encode still clips in `filesDir/clips` from:
 * - Device photos (stream-copying already-compact JPEG/PNG/WebP assets when possible, or performing
 *   a single-pass native `ImageDecoder` normalize + compress when oversized/rotated/HEIC)
 * - Solid colors & studio gradients from the Gallery Color tab (stored as compact `.fcolor`
 *   descriptors rather than encoding 90 H.264 frames at import time)
 */
class StillClipGenerator(private val context: Context) {

    private val clipsDir: File
        get() = File(context.filesDir, "clips").apply { if (!exists()) mkdirs() }

    private data class PhotoProbe(
        val width: Int,
        val height: Int,
        val mimeType: String?,
        val exifOrientation: Int
    )

    fun generateFromPhoto(
        uri: Uri,
        durationMs: Long = GalleryLogic.DEFAULT_STILL_CLIP_DURATION_MS,
        maxLongSide: Int = DEFAULT_PHOTO_MAX_LONG_SIDE,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {}
    ): Clip? {
        if (isCancelled()) throw CancellationException("Import cancelled")
        val safeDurationMs = durationMs.coerceAtLeast(1_000L)
        val safeMaxLong = maxLongSide.coerceIn(720, 1920)
        val clipId = UUID.randomUUID().toString()
        var destFile: File? = null

        try {
            val resolverMime = try {
                context.contentResolver.getType(uri)?.lowercase(Locale.US)
            } catch (_: Throwable) {
                null
            }

            // Fast path: probe + stream-copy directly from a seekable FD when the image is already
            // compact JPEG/PNG/WebP with normal orientation (zero Bitmap decode or re-encode).
            val probe = probePhoto(uri, resolverMime)
            if (isCancelled()) throw CancellationException("Import cancelled")

            if (probe != null) {
                val ext = directCopyExtensionForMime(probe.mimeType)
                val exifTransform = resolveExifTransform(probe.exifOrientation)
                val longSide = maxOf(probe.width, probe.height)
                val shortSide = minOf(probe.width, probe.height)
                if (ext != null && !exifTransform.isTransformed && longSide <= safeMaxLong && shortSide >= 64) {
                    val copyDest = File(clipsDir, "$clipId.$ext")
                    destFile = copyDest
                    if (copyUriToFile(uri, copyDest, isCancelled)) {
                        onProgress(1f)
                        return Clip(
                            id = clipId,
                            path = copyDest.absolutePath,
                            durationMs = safeDurationMs,
                            width = (probe.width and 1.inv()).coerceAtLeast(64),
                            height = (probe.height and 1.inv()).coerceAtLeast(64),
                            rotation = 0,
                            frameRate = 30,
                            isStill = true
                        )
                    } else {
                        try { copyDest.delete() } catch (_: Throwable) {}
                        destFile = null
                    }
                }
            }

            if (isCancelled()) throw CancellationException("Import cancelled")

            // Normalized path for large camera photos, EXIF-rotated photos, or HEIC/BMP sources:
            // single-pass ImageDecoder downsample + auto-orientation with BitmapFactory fallback.
            val bitmap = decodeNormalizedPhotoBitmap(uri, safeMaxLong)
                ?: decodeNormalizedPhotoViaBitmapFactory(uri, safeMaxLong)
                ?: return null

            return try {
                if (isCancelled()) throw CancellationException("Import cancelled")
                val hasAlpha = bitmap.hasAlpha()
                val ext = if (hasAlpha) "png" else "jpg"
                val format = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val quality = if (hasAlpha) 100 else 90
                val outW = (bitmap.width and 1.inv()).coerceAtLeast(64)
                val outH = (bitmap.height and 1.inv()).coerceAtLeast(64)

                val outFile = File(clipsDir, "$clipId.$ext")
                destFile = outFile
                FileOutputStream(outFile).buffered(64 * 1024).use { out ->
                    if (!bitmap.compress(format, quality, out)) {
                        try { outFile.delete() } catch (_: Throwable) {}
                        return null
                    }
                    out.flush()
                }
                if (isCancelled()) {
                    try { outFile.delete() } catch (_: Throwable) {}
                    throw CancellationException("Import cancelled")
                }
                if (!outFile.exists() || outFile.length() <= 0L) {
                    try { outFile.delete() } catch (_: Throwable) {}
                    return null
                }
                onProgress(1f)
                Clip(
                    id = clipId,
                    path = outFile.absolutePath,
                    durationMs = safeDurationMs,
                    width = outW,
                    height = outH,
                    rotation = 0,
                    frameRate = 30,
                    isStill = true
                )
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        } catch (ce: CancellationException) {
            try { destFile?.delete() } catch (_: Throwable) {}
            throw ce
        } catch (_: Throwable) {
            try { destFile?.delete() } catch (_: Throwable) {}
            return null
        }
    }

    fun generateFromColorPreset(
        preset: GalleryColorPreset,
        width: Int = 720,
        height: Int = 1280,
        durationMs: Long = GalleryLogic.DEFAULT_STILL_CLIP_DURATION_MS,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {}
    ): Clip? {
        if (isCancelled()) throw CancellationException("Import cancelled")
        val alignedW = (width and 1.inv()).coerceAtLeast(64)
        val alignedH = (height and 1.inv()).coerceAtLeast(64)
        val safeDurationMs = durationMs.coerceAtLeast(1_000L)
        val clipId = UUID.randomUUID().toString()
        val destFile = File(clipsDir, "$clipId.${StillClipMediaDecoder.COLOR_FILE_EXTENSION}")
        return try {
            StillClipMediaDecoder.writeColorDescriptor(
                destFile = destFile,
                width = alignedW,
                height = alignedH,
                primaryArgb = preset.primaryArgb,
                secondaryArgb = preset.secondaryArgb
            )
            if (isCancelled()) {
                try { destFile.delete() } catch (_: Throwable) {}
                throw CancellationException("Import cancelled")
            }
            onProgress(1f)
            Clip(
                id = clipId,
                path = destFile.absolutePath,
                durationMs = safeDurationMs,
                width = alignedW,
                height = alignedH,
                rotation = 0,
                frameRate = 30,
                isStill = true
            )
        } catch (ce: CancellationException) {
            try { destFile.delete() } catch (_: Throwable) {}
            throw ce
        } catch (_: Throwable) {
            try { destFile.delete() } catch (_: Throwable) {}
            null
        }
    }

    private fun probePhoto(uri: Uri, resolverMime: String?): PhotoProbe? {
        val pfd: ParcelFileDescriptor? = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Throwable) {
            null
        }
        if (pfd != null) {
            pfd.use { descriptor ->
                try {
                    val fd = descriptor.fileDescriptor
                    Os.lseek(fd, 0L, OsConstants.SEEK_SET)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFileDescriptor(fd, null, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        val mime = bounds.outMimeType?.lowercase(Locale.US) ?: resolverMime
                        val exifOrientation = if (mimeSupportsExif(mime)) {
                            Os.lseek(fd, 0L, OsConstants.SEEK_SET)
                            ExifInterface(fd).getAttributeInt(
                                ExifInterface.TAG_ORIENTATION,
                                ExifInterface.ORIENTATION_NORMAL
                            )
                        } else {
                            ExifInterface.ORIENTATION_NORMAL
                        }
                        return PhotoProbe(
                            width = bounds.outWidth,
                            height = bounds.outHeight,
                            mimeType = mime,
                            exifOrientation = exifOrientation
                        )
                    }
                } catch (_: Throwable) {
                    // Fall through to stream probe for non-seekable providers
                }
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
        } catch (_: Throwable) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val mime = bounds.outMimeType?.lowercase(Locale.US) ?: resolverMime
        val exifOrientation = if (mimeSupportsExif(mime)) readExifOrientation(uri) else ExifInterface.ORIENTATION_NORMAL
        return PhotoProbe(
            width = bounds.outWidth,
            height = bounds.outHeight,
            mimeType = mime,
            exifOrientation = exifOrientation
        )
    }

    private fun copyUriToFile(uri: Uri, destFile: File, isCancelled: () -> Boolean): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (isCancelled()) throw CancellationException("Import cancelled")
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            } ?: return false
            destFile.exists() && destFile.length() > 0L
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private fun decodeNormalizedPhotoBitmap(uri: Uri, maxLongSide: Int): Bitmap? {
        return try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val srcW = info.size.width.coerceAtLeast(1)
                val srcH = info.size.height.coerceAtLeast(1)
                val longSide = maxOf(srcW, srcH)
                if (longSide > maxLongSide || (srcW and 1) != 0 || (srcH and 1) != 0 || minOf(srcW, srcH) < 64) {
                    val scale = if (longSide > maxLongSide) maxLongSide.toFloat() / longSide.toFloat() else 1f
                    val targetW = ((srcW * scale).roundToInt() and 1.inv()).coerceAtLeast(64)
                    val targetH = ((srcH * scale).roundToInt() and 1.inv()).coerceAtLeast(64)
                    decoder.setTargetSize(targetW, targetH)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeNormalizedPhotoViaBitmapFactory(uri: Uri, maxLongSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
        } catch (_: Throwable) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxLongSide) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = try {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        val exifOrientation = readExifOrientation(uri)
        val exifTransform = resolveExifTransform(exifOrientation)
        val oriented = if (exifTransform.isTransformed) {
            val m = Matrix().apply {
                if (exifTransform.flipHorizontal) postScale(-1f, 1f)
                if (exifTransform.flipVertical) postScale(1f, -1f)
                if (exifTransform.rotationDegrees != 0) postRotate(exifTransform.rotationDegrees.toFloat())
            }
            val rotated = try {
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            } catch (_: Throwable) {
                if (!raw.isRecycled) raw.recycle()
                return null
            }
            if (rotated !== raw && !raw.isRecycled) raw.recycle()
            rotated
        } else {
            raw
        }

        val scale = if (maxOf(oriented.width, oriented.height) > maxLongSide) {
            maxLongSide.toFloat() / maxOf(oriented.width, oriented.height).toFloat()
        } else {
            1f
        }
        val targetW = ((oriented.width * scale).roundToInt() and 1.inv()).coerceAtLeast(64)
        val targetH = ((oriented.height * scale).roundToInt() and 1.inv()).coerceAtLeast(64)
        if (targetW == oriented.width && targetH == oriented.height) {
            return oriented
        }
        val scaled = try {
            Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            if (!oriented.isRecycled) oriented.recycle()
            return null
        }
        val canvas = Canvas(scaled)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(oriented, null, Rect(0, 0, targetW, targetH), paint)
        if (!oriented.isRecycled) oriented.recycle()
        return scaled
    }

    private fun readExifOrientation(uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun directCopyExtensionForMime(mimeType: String?): String? = when (mimeType) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> null
    }

    private fun mimeSupportsExif(mimeType: String?): Boolean = when (mimeType) {
        "image/jpeg", "image/jpg", "image/png", "image/webp", "image/heic", "image/heif" -> true
        else -> false
    }

    internal data class ExifOrientationTransform(
        val rotationDegrees: Int = 0,
        val flipHorizontal: Boolean = false,
        val flipVertical: Boolean = false
    ) {
        val isTransformed: Boolean
            get() = rotationDegrees != 0 || flipHorizontal || flipVertical
    }

    companion object {
        const val DEFAULT_PHOTO_MAX_LONG_SIDE = 1280

        internal fun resolveExifTransform(orientation: Int): ExifOrientationTransform = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> ExifOrientationTransform(rotationDegrees = 90)
            ExifInterface.ORIENTATION_ROTATE_180 -> ExifOrientationTransform(rotationDegrees = 180)
            ExifInterface.ORIENTATION_ROTATE_270 -> ExifOrientationTransform(rotationDegrees = 270)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifOrientationTransform(flipHorizontal = true)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifOrientationTransform(flipVertical = true)
            ExifInterface.ORIENTATION_TRANSPOSE -> ExifOrientationTransform(rotationDegrees = 90, flipHorizontal = true)
            ExifInterface.ORIENTATION_TRANSVERSE -> ExifOrientationTransform(rotationDegrees = 270, flipHorizontal = true)
            else -> ExifOrientationTransform()
        }

        /**
         * Computes the full YUV420 byte count accounting for hardware encoder stride/sliceHeight
         * padding so MediaCodec never truncates bottom chroma rows on Qualcomm/MediaTek/Exynos.
         */
        internal fun computeYuvInputBufferSize(
            width: Int,
            height: Int,
            stride: Int,
            sliceHeight: Int,
            bufferCapacity: Int
        ): Int {
            val safeW = width.coerceAtLeast(2)
            val safeH = height.coerceAtLeast(2)
            val effStride = stride.coerceAtLeast(safeW)
            val effSliceH = sliceHeight.coerceAtLeast(safeH)
            val paddedBytes = ((effStride.toLong() * effSliceH.toLong()) * 3L) / 2L
            val tightBytes = ((safeW.toLong() * safeH.toLong()) * 3L) / 2L
            val required = maxOf(paddedBytes, tightBytes)
            return if (bufferCapacity > 0) {
                minOf(bufferCapacity.toLong(), required).toInt().coerceAtLeast(1)
            } else {
                required.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
        }
    }
}
