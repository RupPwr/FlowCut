package com.flowcut.app.ui.exportanim

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.util.Size
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.model.Clip
import com.flowcut.app.shared.ExportState
import com.flowcut.app.storage.StillClipMediaDecoder
import java.io.File

/**
 * Bridges FlowCut's real Export Pipeline (`ExportState`, `RenderStateStore`, `Clip`)
 * into the Photolithography Export Animation System.
 */
object LithographyExportBridge {

    /**
     * Maps FlowCut's [ExportState] + error/cancel reason into a crisp [LithographyStatus].
     */
    fun mapExportStateToStatus(
        exportState: ExportState,
        errorMessage: String?
    ): LithographyStatus {
        return when (exportState) {
            is ExportState.Ready -> LithographyStatus.IDLE
            is ExportState.Exporting -> LithographyStatus.SCANNING
            is ExportState.Paused -> LithographyStatus.PAUSED
            is ExportState.Done -> LithographyStatus.COMPLETED
            is ExportState.Failed -> {
                val msg = errorMessage.orEmpty()
                val isCancelled = msg.contains("cancel", ignoreCase = true) ||
                    msg.contains("background", ignoreCase = true)
                if (isCancelled) LithographyStatus.CANCELLED else LithographyStatus.ERROR
            }
        }
    }

    /**
     * Extracts a compact, low-RAM preview frame from the user's edited video clip,
     * applying active [ClipColorAdjust] and [ClipTransform] from [RenderStateStore]
     * so the wafer prints the user's actual edited video look.
     *
     * Must be called off the main thread (`Dispatchers.IO`).
     */
    fun loadEditedPreviewFrame(
        clip: Clip,
        targetMaxDim: Int = 360
    ): Bitmap? {
        val raw = decodeCompactFrame(clip, targetMaxDim) ?: return null
        val colorAdjust = RenderStateStore.getClipColorAdjust(clip.id)
        val transform = RenderStateStore.getClipTransform(clip.id)

        if (colorAdjust.isIdentity && transform.rotationDeg == 0f && !transform.isFlippedH) {
            return raw
        }

        val styled = applyBasicEdits(raw, colorAdjust, transform)
        if (styled !== raw && !raw.isRecycled) {
            raw.recycle()
        }
        return styled
    }

    private fun decodeCompactFrame(clip: Clip, maxDim: Int): Bitmap? {
        if (StillClipMediaDecoder.isDirectStillClipPath(clip.path)) {
            return StillClipMediaDecoder.decodePreviewBitmap(
                path = clip.path,
                maxW = maxDim,
                maxH = maxDim,
                preferredConfig = Bitmap.Config.ARGB_8888
            )
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(clip.path)
            // Sample ~12% into the clip (avoids pure-black fade-in frame 0 when possible)
            val sampleUs = ((clip.durationMs.coerceAtLeast(1_000L) * 0.12f).toLong()
                .coerceIn(0L, 4_000L)) * 1_000L

            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    sampleUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDim,
                    maxDim
                )
            } else {
                retriever.getFrameAtTime(sampleUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            if (frame != null) return frame
        } catch (_: Throwable) {
            // Fall through to ThumbnailUtils fallback
        } finally {
            try { retriever.release() } catch (_: Throwable) {}
        }

        return try {
            val file = File(clip.path)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ThumbnailUtils.createVideoThumbnail(file, Size(maxDim, maxDim), null)
            } else {
                @Suppress("DEPRECATION")
                ThumbnailUtils.createVideoThumbnail(
                    clip.path,
                    android.provider.MediaStore.Video.Thumbnails.MINI_KIND
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyBasicEdits(
        source: Bitmap,
        adjust: ClipColorAdjust,
        transform: ClipTransform
    ): Bitmap {
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val matrix = Matrix()
        val cx = source.width * 0.5f
        val cy = source.height * 0.5f
        if (transform.isFlippedH) {
            matrix.postScale(-1f, 1f, cx, cy)
        }
        if (transform.rotationDeg != 0f) {
            matrix.postRotate(transform.rotationDeg, cx, cy)
        }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (!adjust.isIdentity) {
            val cm = ColorMatrix()

            // Saturation (-1..1 -> 0..2)
            val sat = (1f + adjust.saturation).coerceIn(0f, 2f)
            if (sat != 1f) {
                val satMatrix = ColorMatrix()
                satMatrix.setSaturation(sat)
                cm.postConcat(satMatrix)
            }

            // Contrast + Brightness + Exposure + Warmth
            val contrast = (1f + adjust.contrast * 0.65f).coerceIn(0.35f, 1.85f)
            val brightnessOffset = (adjust.brightness * 55f + adjust.exposure * 48f)
            val translate = (-0.5f * contrast + 0.5f) * 255f + brightnessOffset
            val warmthR = 1f + adjust.warmth * 0.14f
            val warmthB = 1f - adjust.warmth * 0.14f

            val toneMatrix = ColorMatrix(
                floatArrayOf(
                    contrast * warmthR, 0f, 0f, 0f, translate,
                    0f, contrast, 0f, 0f, translate,
                    0f, 0f, contrast * warmthB, 0f, translate,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            cm.postConcat(toneMatrix)
            paint.colorFilter = ColorMatrixColorFilter(cm)
        }

        canvas.drawBitmap(source, matrix, paint)
        return out
    }
}
