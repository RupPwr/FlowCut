package com.flowcut.app.engine.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileOutputStream

/**
 * Dedicated Android 11–16 Scoped Storage MP4 publisher.
 *
 * Writes finalized export files to `MediaStore.Video.Media` using strictly writable Scoped Storage
 * columns (via [Android16ExportCompat]), chunked streaming with real byte-level progress and
 * immediate cancellation responsiveness, `FileDescriptor.sync()` durability, and automatic
 * deletion of pending entries on any failure or cancellation.
 */
internal object ExportMediaStoreWriter {

    fun publishMp4(
        context: Context,
        sourceFile: File,
        displayName: String,
        copyBufferSizeBytes: Int,
        isCancelled: () -> Boolean,
        onBytesCopied: (copiedBytes: Long, totalBytes: Long) -> Unit
    ): Uri {
        val contentResolver = context.contentResolver
        val videoCollectionUri = try {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } catch (_: Throwable) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        var insertedUri: Uri? = null
        var lastInsertError: Throwable? = null
        for (relativePath in Android16ExportCompat.mediaStoreRelativePaths(Environment.DIRECTORY_MOVIES)) {
            if (isCancelled()) {
                throw CancellationException("Export cancelled by user")
            }
            val values = ContentValues().apply {
                for ((k, v) in Android16ExportCompat.mediaStoreInsertColumns(displayName, relativePath)) {
                    when (v) {
                        is String -> put(k, v)
                        is Int -> put(k, v)
                        is Long -> put(k, v)
                    }
                }
            }
            try {
                val candidateUri = contentResolver.insert(videoCollectionUri, values)
                if (candidateUri != null) {
                    insertedUri = candidateUri
                    break
                }
            } catch (e: Throwable) {
                lastInsertError = e
                Log.w("EXPORT", "MediaStore insert failed for relativePath=$relativePath: ${e.message}")
            }
        }

        val uri = insertedUri
            ?: throw IllegalStateException(
                "Failed to create MediaStore entry: ${lastInsertError?.message ?: "MediaProvider returned null"}",
                lastInsertError
            )

        val totalBytes = sourceFile.length().coerceAtLeast(1L)
        val buffer = ByteArray(copyBufferSizeBytes.coerceIn(8 * 1024, 256 * 1024))

        try {
            val pfd = try {
                contentResolver.openFileDescriptor(uri, "w")
            } catch (_: Throwable) {
                null
            }

            if (pfd != null) {
                pfd.use { descriptor ->
                    FileOutputStream(descriptor.fileDescriptor).use { out ->
                        copyStreamWithProgress(sourceFile, out, buffer, totalBytes, isCancelled, onBytesCopied)
                        out.flush()
                        try {
                            descriptor.fileDescriptor.sync()
                        } catch (_: Throwable) {}
                    }
                }
            } else {
                val stream = contentResolver.openOutputStream(uri, "w")
                    ?: contentResolver.openOutputStream(uri)
                    ?: error("Failed to open output stream to MediaStore URI")
                stream.use { out ->
                    copyStreamWithProgress(sourceFile, out, buffer, totalBytes, isCancelled, onBytesCopied)
                    out.flush()
                }
            }

            if (isCancelled()) {
                throw CancellationException("Export cancelled by user")
            }

            // Flip ONLY IS_PENDING = 0 so Android 11-16 MediaProvider indexes the MP4 authoritatively
            // without triggering read-only column rejections.
            val finalizeValues = ContentValues().apply {
                for ((k, v) in Android16ExportCompat.mediaStoreFinalizeColumns()) {
                    when (v) {
                        is Int -> put(k, v)
                        is String -> put(k, v)
                        is Long -> put(k, v)
                    }
                }
            }
            contentResolver.update(uri, finalizeValues, null, null)
            return uri
        } catch (e: Throwable) {
            try {
                contentResolver.delete(uri, null, null)
            } catch (_: Throwable) {}
            throw e
        }
    }

    private fun copyStreamWithProgress(
        sourceFile: File,
        out: java.io.OutputStream,
        buffer: ByteArray,
        totalBytes: Long,
        isCancelled: () -> Boolean,
        onBytesCopied: (copiedBytes: Long, totalBytes: Long) -> Unit
    ) {
        var copied = 0L
        var lastReported = 0L
        val reportStep = (totalBytes / 12L).coerceIn(64L * 1024L, 2L * 1024L * 1024L)
        sourceFile.inputStream().use { input ->
            while (true) {
                if (isCancelled()) {
                    throw CancellationException("Export cancelled by user")
                }
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) {
                    out.write(buffer, 0, read)
                    copied += read.toLong()
                    if (copied - lastReported >= reportStep || copied >= totalBytes) {
                        lastReported = copied
                        onBytesCopied(copied, totalBytes)
                    }
                }
            }
        }
    }
}
