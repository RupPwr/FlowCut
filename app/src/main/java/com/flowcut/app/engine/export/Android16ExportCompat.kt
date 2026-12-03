package com.flowcut.app.engine.export

/**
 * Pure-Kotlin Android 15/16 (API 35/36) export compatibility rules and policies.
 *
 * Isolates all platform-sensitive decisions (foreground service type ordering, MediaStore
 * Scoped Storage column hygiene, secure codec filtering, MediaMuxer sample flag sanitization,
 * and display-dimension crop resolution) so they can be deterministically verified on the JVM.
 *
 * Zero `android.*` dependencies.
 */
object Android16ExportCompat {

    /** Mirrors `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` (0x00000001). */
    const val FGS_TYPE_DATA_SYNC: Int = 1

    /** Mirrors `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` (0x00002000, API 35+). */
    const val FGS_TYPE_MEDIA_PROCESSING: Int = 1 shl 13

    /** Mirrors `MediaCodec.BUFFER_FLAG_KEY_FRAME` (1). */
    const val FLAG_KEY_FRAME: Int = 1

    /** Mirrors `MediaCodec.BUFFER_FLAG_PARTIAL_FRAME` (8). */
    const val FLAG_PARTIAL_FRAME: Int = 8

    /**
     * Ordered foreground service types to attempt via native `Service.startForeground(id, notif, type)`.
     *
     * Important: `androidx.core:core:1.13.x`'s `ServiceCompat.startForeground()` masks types with
     * `0x40000FFF`, stripping `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` (`0x2000`) to `0` and
     * throwing `MissingForegroundServiceTypeException` on Android 15/16 (`targetSdk = 36`).
     * Calling native `Service.startForeground` with this ordered list avoids that corruption and
     * falls back to `DATA_SYNC` if `MEDIA_PROCESSING` is rejected by OEM/quota policy.
     */
    fun foregroundServiceTypePriority(sdkInt: Int): List<Int> {
        return if (sdkInt >= 35) {
            listOf(FGS_TYPE_MEDIA_PROCESSING, FGS_TYPE_DATA_SYNC)
        } else {
            listOf(FGS_TYPE_DATA_SYNC)
        }
    }

    /**
     * Writable MediaStore columns for creating a pending exported MP4 under Android 11-16
     * Scoped Storage. Read-only system-computed columns (`_size`, `width`, `height`, `duration`)
     * are deliberately omitted because Android 15/16 `MediaProvider` rejects or fails on them
     * and computes them automatically when `is_pending` transitions from 1 to 0.
     */
    fun mediaStoreInsertColumns(
        displayName: String,
        relativePath: String
    ): Map<String, Any> = linkedMapOf(
        "_display_name" to displayName,
        "mime_type" to "video/mp4",
        "relative_path" to relativePath,
        "is_pending" to 1
    )

    /**
     * Finalization columns when publishing a completed export to MediaStore.
     * Setting ONLY `is_pending = 0` triggers authoritative MediaProvider indexing without
     * triggering Android 15/16 read-only column rejections.
     */
    fun mediaStoreFinalizeColumns(): Map<String, Any> = linkedMapOf(
        "is_pending" to 0
    )

    /**
     * Ordered `RELATIVE_PATH` candidates for MediaStore video inserts.
     * Falls back to top-level `Movies` if a device's MediaProvider rejects subfolder creation.
     */
    fun mediaStoreRelativePaths(moviesDirName: String = "Movies"): List<String> = listOf(
        "$moviesDirName/FlowCut",
        moviesDirName
    )

    /**
     * Returns true if an encoder name represents a DRM/secure codec (e.g. `*.secure`) that
     * cannot encode unencrypted EGL surfaces and must be skipped during normal video export.
     */
    fun isSecureOrUnsupportedEncoderName(codecName: String): Boolean {
        val lower = codecName.lowercase()
        return lower.endsWith(".secure") || lower.contains(".secure.")
    }

    /**
     * Sanitizes `MediaCodec.BufferInfo.flags` before passing a non-empty sample to `MediaMuxer`.
     * Strips `BUFFER_FLAG_END_OF_STREAM` and `BUFFER_FLAG_CODEC_CONFIG` so strict Android 16
     * MPEG4Writer builds never mis-handle muxed sample flags.
     */
    fun sanitizeMuxerSampleFlags(codecFlags: Int): Int {
        return codecFlags and (FLAG_KEY_FRAME or FLAG_PARTIAL_FRAME)
    }

    /**
     * Resolves display dimensions from an extracted MP4 video track format, preferring explicit
     * crop bounds (when present for 32/64-px CTU-padded HEVC/AVC bitstreams) over padded
     * `width`/`height`, then applying track rotation metadata (90° / 270°).
     */
    fun resolveDisplayDimensions(
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        cropLeft: Int? = null,
        cropRight: Int? = null,
        cropTop: Int? = null,
        cropBottom: Int? = null
    ): Pair<Int, Int> {
        val croppedW = if (cropLeft != null && cropRight != null && cropRight >= cropLeft) {
            cropRight - cropLeft + 1
        } else {
            rawWidth
        }
        val croppedH = if (cropTop != null && cropBottom != null && cropBottom >= cropTop) {
            cropBottom - cropTop + 1
        } else {
            rawHeight
        }
        val effectiveW = if (croppedW > 0) croppedW else rawWidth
        val effectiveH = if (croppedH > 0) croppedH else rawHeight
        val normalizedRot = ((rotationDegrees % 360) + 360) % 360
        return if (normalizedRot == 90 || normalizedRot == 270) {
            Pair(effectiveH, effectiveW)
        } else {
            Pair(effectiveW, effectiveH)
        }
    }
}
