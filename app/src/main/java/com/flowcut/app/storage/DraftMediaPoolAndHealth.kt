package com.flowcut.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.engine.LayerType
import com.flowcut.app.model.MIN_CLIP_MS
import kotlinx.serialization.Serializable
import java.io.File
import java.util.Locale
import java.util.UUID

const val CURRENT_DRAFT_SCHEMA_VERSION: Int = 2

/**
 * Normalized media asset entry stored once per unique source media URI inside
 * `FullProjectDraft.assets` (`schemaVersion = 2`).
 *
 * Multiple timeline clips (e.g., split/duplicated segments) and overlays share a single
 * [MediaAssetDraft] by [assetId], enabling zero-duplication blueprints and atomic multi-clip
 * re-linking when a source file is moved or restored.
 */
@Serializable
data class MediaAssetDraft(
    val assetId: String,
    val type: String, // "VIDEO", "AUDIO", "IMAGE"
    val uri: String,
    val durationUs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val fileSizeBytes: Long = -1L,
    val isInternalCopy: Boolean = false,
    val displayName: String = ""
) {
    companion object {
        const val TYPE_VIDEO: String = "VIDEO"
        const val TYPE_AUDIO: String = "AUDIO"
        const val TYPE_IMAGE: String = "IMAGE"
    }
}

/**
 * Isolated per-project directory layout under `filesDir/drafts/{projectId}/`:
 * - `project.json` — full non-destructive blueprint (atomic write)
 * - `project.json.bak` — mirror backup of previous valid blueprint
 * - `cover.jpg` — lightweight pre-rendered cover thumbnail
 * - `cache/` — project-scoped thumbnails, waveforms, and generated/reversed clips
 */
object DraftDirectoryLayout {
    const val DRAFTS_ROOT_DIR_NAME: String = "drafts"
    const val PROJECT_JSON_NAME: String = "project.json"
    const val PROJECT_JSON_BACKUP_NAME: String = "project.json.bak"
    const val COVER_JPG_NAME: String = "cover.jpg"
    const val CACHE_DIR_NAME: String = "cache"
    const val REVERSED_CLIPS_SUBDIR_NAME: String = "reversed_clips"
    const val THUMBNAILS_SUBDIR_NAME: String = "thumbnails"
    const val WAVEFORMS_SUBDIR_NAME: String = "waveforms"
    const val LEGACY_INDEX_FILE_NAME: String = "index.json"

    private val SAFE_ID_REGEX = Regex("[^a-zA-Z0-9_-]")

    fun sanitizeProjectId(projectId: String): String {
        val cleaned = projectId.trim().replace(SAFE_ID_REGEX, "_")
        return cleaned.ifBlank { "draft_${UUID.randomUUID()}" }
    }

    fun draftsRoot(filesDir: File): File = File(filesDir, DRAFTS_ROOT_DIR_NAME)

    fun projectDir(filesDir: File, projectId: String): File =
        File(draftsRoot(filesDir), sanitizeProjectId(projectId))

    fun projectJsonFile(filesDir: File, projectId: String): File =
        File(projectDir(filesDir, projectId), PROJECT_JSON_NAME)

    fun projectJsonBackupFile(filesDir: File, projectId: String): File =
        File(projectDir(filesDir, projectId), PROJECT_JSON_BACKUP_NAME)

    fun coverFile(filesDir: File, projectId: String): File =
        File(projectDir(filesDir, projectId), COVER_JPG_NAME)

    fun cacheDir(filesDir: File, projectId: String): File =
        File(projectDir(filesDir, projectId), CACHE_DIR_NAME)

    fun reversedClipsDir(filesDir: File, projectId: String): File =
        File(cacheDir(filesDir, projectId), REVERSED_CLIPS_SUBDIR_NAME)

    fun thumbnailsDir(filesDir: File, projectId: String): File =
        File(cacheDir(filesDir, projectId), THUMBNAILS_SUBDIR_NAME)

    fun waveformsDir(filesDir: File, projectId: String): File =
        File(cacheDir(filesDir, projectId), WAVEFORMS_SUBDIR_NAME)

    /** Legacy flat file path used by schemaVersion = 1 multi-draft storage (`filesDir/drafts/{id}.json`). */
    fun legacyFlatDraftFile(filesDir: File, projectId: String): File =
        File(draftsRoot(filesDir), "${sanitizeProjectId(projectId)}.json")
}

/**
 * Pure-Kotlin Zero-Copy URI classification policy.
 *
 * Gallery MediaStore URIs, persistable SAF Document URIs, and local file URIs are referenced
 * directly with 0 bytes copied (`isInternalCopy = false`). Ephemeral third-party content URIs
 * that cannot be persisted safely fall back to internal copying (`isInternalCopy = true`).
 */
object ZeroCopyImportPolicy {

    fun isContentUri(pathOrUri: String): Boolean =
        pathOrUri.startsWith("content://", ignoreCase = true)

    fun isFileUri(pathOrUri: String): Boolean =
        pathOrUri.startsWith("file://", ignoreCase = true)

    fun isVirtualColorUri(pathOrUri: String): Boolean =
        pathOrUri.startsWith("color://", ignoreCase = true) ||
            pathOrUri.endsWith(".fcolor", ignoreCase = true)

    /**
     * Returns true for MediaStore URIs (`content://media/...`) which remain readable across app
     * restarts via FlowCut's runtime media permissions (`READ_MEDIA_VIDEO` / `READ_MEDIA_IMAGES` /
     * `READ_MEDIA_AUDIO`) without requiring SAF `takePersistableUriPermission`.
     */
    fun isMediaStoreUri(uriString: String): Boolean {
        val lower = uriString.trim().lowercase(Locale.US)
        return lower.startsWith("content://media/")
    }

    /**
     * Decides whether importing [uriString] should use a zero-copy URI reference instead of
     * copying the full media file into internal app storage.
     */
    fun shouldUseZeroCopy(
        uriString: String,
        hasPersistablePermission: Boolean,
        isReadableSeekableFd: Boolean
    ): Boolean {
        if (!isReadableSeekableFd) return false
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return false
        if (!isContentUri(trimmed)) {
            // Local filesystem path or file:// URI is directly readable without copying.
            return true
        }
        if (isMediaStoreUri(trimmed)) {
            return true
        }
        return hasPersistablePermission
    }

    /**
     * Best-effort attempt to acquire a persistable read URI permission for SAF / Document picker
     * `content://` URIs. Returns true if granted or already held by this app.
     */
    fun tryTakePersistableReadPermission(context: Context, uri: Uri): Boolean {
        if (!isContentUri(uri.toString())) return true
        val resolver = context.contentResolver
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return true
        } catch (_: SecurityException) {
            // Expected for MediaStore or non-persistable URIs; check existing persisted grants below.
        } catch (_: Throwable) {
        }
        return try {
            val target = uri.toString()
            resolver.persistedUriPermissions.any { perm ->
                perm.isReadPermission && perm.uri.toString() == target
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun isInternalAppPath(pathOrUri: String, internalRootPaths: Set<String> = emptySet()): Boolean {
        if (pathOrUri.isBlank() || isContentUri(pathOrUri)) return false
        val normalized = if (isFileUri(pathOrUri)) {
            pathOrUri.removePrefix("file://")
        } else {
            pathOrUri
        }
        for (root in internalRootPaths) {
            val cleanRoot = root.trimEnd('/')
            if (cleanRoot.isNotEmpty() &&
                (normalized == cleanRoot || normalized.startsWith("$cleanRoot/"))
            ) {
                return true
            }
        }
        return normalized.contains("/files/clips/") ||
            normalized.contains("/files/media/") ||
            normalized.contains("/files/drafts/") ||
            normalized.contains("/cache/reversed_clips/")
    }

    fun inferDisplayName(uriOrPath: String): String {
        if (uriOrPath.isBlank()) return "Media"
        val clean = uriOrPath.substringBefore('?')
        val segment = clean.substringAfterLast('/')
        return if (segment.isNotBlank()) segment else "Media"
    }

    fun queryDisplayNameOrFallback(context: Context, uriOrPath: String): String {
        if (isContentUri(uriOrPath)) {
            try {
                context.contentResolver.query(
                    Uri.parse(uriOrPath),
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            val name = cursor.getString(idx)
                            if (!name.isNullOrBlank()) return name
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return inferDisplayName(uriOrPath)
    }
}

/**
 * Normalizes a [FullProjectDraft] into the `schemaVersion = 2` deduplicated [MediaAssetDraft] pool
 * and provides atomic multi-clip / multi-overlay re-linking when source media moves or is restored.
 */
object DraftAssetPoolNormalizer {

    private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac", "amr")
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "gif", "avif", "fcolor")

    fun inferAssetTypeForClip(isStill: Boolean, uri: String): String {
        if (isStill || StillClipMediaDecoder.isDirectStillClipPath(uri)) {
            return MediaAssetDraft.TYPE_IMAGE
        }
        val ext = uri.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.US)
        return when {
            ext in IMAGE_EXTENSIONS -> MediaAssetDraft.TYPE_IMAGE
            ext in AUDIO_EXTENSIONS -> MediaAssetDraft.TYPE_AUDIO
            else -> MediaAssetDraft.TYPE_VIDEO
        }
    }

    fun inferAssetTypeForOverlay(layerTypeName: String, uri: String): String {
        val layerType = LayerType.entries.firstOrNull { it.name == layerTypeName }
        return when (layerType) {
            LayerType.AUDIO -> MediaAssetDraft.TYPE_AUDIO
            LayerType.IMAGE, LayerType.STICKER -> MediaAssetDraft.TYPE_IMAGE
            LayerType.VIDEO -> MediaAssetDraft.TYPE_VIDEO
            else -> {
                val ext = uri.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.US)
                when {
                    ext in AUDIO_EXTENSIONS -> MediaAssetDraft.TYPE_AUDIO
                    ext in IMAGE_EXTENSIONS -> MediaAssetDraft.TYPE_IMAGE
                    else -> MediaAssetDraft.TYPE_VIDEO
                }
            }
        }
    }

    /**
     * Populates/updates [FullProjectDraft.assets] by deduplicating all clip & overlay source URIs,
     * preserving existing [MediaAssetDraft.assetId] entries where possible, linking `Clip.assetId`
     * and `OverlayItemDraft.assetId`, and stamping `schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION`.
     */
    fun normalize(
        draft: FullProjectDraft,
        internalRootPaths: Set<String> = emptySet(),
        fileSizeResolver: (String) -> Long = { defaultFileSizeResolver(it) },
        displayNameResolver: (String) -> String = { ZeroCopyImportPolicy.inferDisplayName(it) }
    ): FullProjectDraft {
        val existingByUri = LinkedHashMap<String, MediaAssetDraft>()
        val existingById = LinkedHashMap<String, MediaAssetDraft>()
        for (asset in draft.assets) {
            if (asset.uri.isNotBlank() && asset.assetId.isNotBlank()) {
                existingByUri[asset.uri] = asset
                existingById[asset.assetId] = asset
            }
        }

        val poolByUri = LinkedHashMap<String, MediaAssetDraft>()
        val usedIds = HashSet<String>()
        var nextCounter = 1

        fun allocateAssetId(preferredId: String?): String {
            if (!preferredId.isNullOrBlank() && usedIds.add(preferredId)) {
                return preferredId
            }
            while (true) {
                val candidate = "asset_$nextCounter"
                nextCounter++
                if (usedIds.add(candidate)) return candidate
            }
        }

        fun registerAsset(
            uri: String,
            type: String,
            preferredAssetId: String?,
            durationUs: Long,
            width: Int,
            height: Int
        ): String {
            val cleanUri = uri.trim()
            val already = poolByUri[cleanUri]
            if (already != null) {
                // Enrich missing metadata if a later reference knows duration/dimensions
                val enriched = already.copy(
                    durationUs = maxOf(already.durationUs, durationUs),
                    width = if (already.width > 0) already.width else width,
                    height = if (already.height > 0) already.height else height
                )
                poolByUri[cleanUri] = enriched
                return enriched.assetId
            }
            val prev = existingByUri[cleanUri]
                ?: preferredAssetId?.let { existingById[it] }?.takeIf { it.uri == cleanUri }
            val assetId = allocateAssetId(prev?.assetId ?: preferredAssetId)
            val resolvedSize = when {
                prev != null && prev.fileSizeBytes >= 0L -> prev.fileSizeBytes
                else -> fileSizeResolver(cleanUri)
            }
            val resolvedName = prev?.displayName?.takeIf { it.isNotBlank() }
                ?: displayNameResolver(cleanUri)
            val isInternal = prev?.isInternalCopy
                ?: ZeroCopyImportPolicy.isInternalAppPath(cleanUri, internalRootPaths)

            val entry = MediaAssetDraft(
                assetId = assetId,
                type = prev?.type?.takeIf { it.isNotBlank() } ?: type,
                uri = cleanUri,
                durationUs = maxOf(prev?.durationUs ?: 0L, durationUs),
                width = if ((prev?.width ?: 0) > 0) prev!!.width else width,
                height = if ((prev?.height ?: 0) > 0) prev!!.height else height,
                fileSizeBytes = resolvedSize,
                isInternalCopy = isInternal,
                displayName = resolvedName
            )
            poolByUri[cleanUri] = entry
            return assetId
        }

        // 1. Register main timeline clips (including non-destructive originalUri & reversedUri)
        val updatedClips = draft.project.clips.map { clip ->
            val clipTimeMap = draft.clipTimeMaps[clip.id]
            val estimatedDurUs = maxOf(
                msToUs(clip.durationMs),
                clipTimeMap?.outUs ?: 0L
            )
            val clipType = inferAssetTypeForClip(clip.isStill, clip.path)
            val primaryAssetId = if (clip.path.isNotBlank()) {
                registerAsset(
                    uri = clip.path,
                    type = clipType,
                    preferredAssetId = clip.assetId,
                    durationUs = estimatedDurUs,
                    width = clip.width,
                    height = clip.height
                )
            } else {
                clip.assetId
            }

            // Also preserve originalUri & reversedUri in the normalized asset pool
            clip.originalUri?.takeIf { it.isNotBlank() && it != clip.path }?.let { origUri ->
                registerAsset(
                    uri = origUri,
                    type = inferAssetTypeForClip(clip.isStill, origUri),
                    preferredAssetId = null,
                    durationUs = estimatedDurUs,
                    width = clip.width,
                    height = clip.height
                )
            }
            clip.reversedUri?.takeIf { it.isNotBlank() && it != clip.path }?.let { revUri ->
                registerAsset(
                    uri = revUri,
                    type = MediaAssetDraft.TYPE_VIDEO,
                    preferredAssetId = null,
                    durationUs = estimatedDurUs,
                    width = clip.width,
                    height = clip.height
                )
            }

            if (clip.assetId != primaryAssetId) clip.copy(assetId = primaryAssetId) else clip
        }

        // 2. Register media-backed overlay items (PIP video, image, sticker files, audio tracks)
        val updatedLayers = draft.layerItems.map { item ->
            if (item.mediaPath.isNotBlank() && !ZeroCopyImportPolicy.isVirtualColorUri(item.mediaPath)) {
                val overlayType = inferAssetTypeForOverlay(item.type, item.mediaPath)
                val durUs = maxOf(item.naturalDurationUs, (item.endUs - item.startUs).coerceAtLeast(0L))
                val assetId = registerAsset(
                    uri = item.mediaPath,
                    type = overlayType,
                    preferredAssetId = item.assetId,
                    durationUs = durUs,
                    width = item.intrinsicWidth,
                    height = item.intrinsicHeight
                )
                if (item.assetId != assetId) item.copy(assetId = assetId) else item
            } else {
                item
            }
        }

        return draft.copy(
            schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
            project = draft.project.copy(clips = updatedClips),
            layerItems = updatedLayers,
            assets = poolByUri.values.toList()
        )
    }

    /**
     * Atomically re-links a missing [MediaAssetDraft] (`assetId`) to [newUri] across the asset
     * pool, every referencing [Clip] (including split/duplicated clips and reverse references),
     * and every referencing [OverlayItemDraft]. Clamps `TimeMap` ranges if the replacement file
     * is shorter than the original trim range.
     */
    fun relinkAsset(
        draft: FullProjectDraft,
        assetId: String,
        newUri: String,
        newDisplayName: String = "",
        newDurationUs: Long = 0L,
        newWidth: Int = 0,
        newHeight: Int = 0,
        newFileSizeBytes: Long = -1L,
        isInternalCopy: Boolean = false
    ): FullProjectDraft {
        val cleanNewUri = newUri.trim()
        if (cleanNewUri.isEmpty()) return draft

        val normalized = if (draft.assets.isEmpty()) normalize(draft) else draft
        val targetAsset = normalized.assets.firstOrNull { it.assetId == assetId } ?: return normalized
        val oldUri = targetAsset.uri

        val resolvedName = newDisplayName.trim().ifEmpty {
            ZeroCopyImportPolicy.inferDisplayName(cleanNewUri)
        }

        val updatedAssets = normalized.assets.map { asset ->
            if (asset.assetId == assetId) {
                asset.copy(
                    uri = cleanNewUri,
                    durationUs = if (newDurationUs > 0L) newDurationUs else asset.durationUs,
                    width = if (newWidth > 0) newWidth else asset.width,
                    height = if (newHeight > 0) newHeight else asset.height,
                    fileSizeBytes = if (newFileSizeBytes >= 0L) newFileSizeBytes else asset.fileSizeBytes,
                    isInternalCopy = isInternalCopy,
                    displayName = resolvedName
                )
            } else {
                asset
            }
        }

        val updatedTimeMaps = LinkedHashMap(normalized.clipTimeMaps)
        val updatedClips = normalized.project.clips.map { clip ->
            val matchesPrimary = clip.assetId == assetId || clip.path == oldUri
            val matchesOriginal = clip.originalUri == oldUri
            val matchesReversed = clip.reversedUri == oldUri
            if (!matchesPrimary && !matchesOriginal && !matchesReversed) {
                clip
            } else {
                var newClip = clip
                if (matchesPrimary) {
                    newClip = newClip.copy(
                        path = cleanNewUri,
                        assetId = assetId,
                        width = if (newWidth > 0) newWidth else clip.width,
                        height = if (newHeight > 0) newHeight else clip.height
                    )
                }
                if (matchesOriginal) {
                    newClip = newClip.copy(originalUri = cleanNewUri)
                }
                if (matchesReversed) {
                    newClip = newClip.copy(reversedUri = cleanNewUri)
                }
                // Clamp clip TimeMap & timeline duration if replacement media is shorter
                if (matchesPrimary && newDurationUs > 0L && !clip.isStill) {
                    val existingTm = updatedTimeMaps[clip.id]
                    if (existingTm != null && existingTm.speedNum > 0) {
                        val clampedOut = existingTm.outUs.coerceAtMost(newDurationUs)
                        val clampedIn = existingTm.inUs.coerceAtMost((clampedOut - 100_000L).coerceAtLeast(0L))
                        val finalOut = maxOf(clampedIn + 100_000L, clampedOut).coerceAtMost(newDurationUs)
                        val clampedTm = existingTm.copy(inUs = clampedIn, outUs = finalOut)
                        updatedTimeMaps[clip.id] = clampedTm
                        val newDurMs = usToMs(clampedTm.toDomain().timelineDurationUs())
                            .coerceAtLeast(MIN_CLIP_MS.coerceAtMost(usToMs(newDurationUs).coerceAtLeast(100L)))
                        newClip = newClip.copy(durationMs = newDurMs)
                    } else if (msToUs(clip.durationMs) > newDurationUs) {
                        newClip = newClip.copy(durationMs = usToMs(newDurationUs).coerceAtLeast(100L))
                    }
                }
                newClip
            }
        }

        val updatedLayers = normalized.layerItems.map { item ->
            val matchesOverlay = item.assetId == assetId || (item.mediaPath.isNotBlank() && item.mediaPath == oldUri)
            if (!matchesOverlay) {
                item
            } else {
                var nextItem = item.copy(
                    mediaPath = cleanNewUri,
                    assetId = assetId,
                    intrinsicWidth = if (newWidth > 0) newWidth else item.intrinsicWidth,
                    intrinsicHeight = if (newHeight > 0) newHeight else item.intrinsicHeight,
                    naturalDurationUs = if (newDurationUs > 0L) newDurationUs else item.naturalDurationUs
                )
                if (newDurationUs > 0L && nextItem.sourceInUs >= newDurationUs) {
                    nextItem = nextItem.copy(sourceInUs = 0L)
                }
                nextItem
            }
        }

        val updatedCustomCover = if (normalized.customCoverPath == oldUri) cleanNewUri else normalized.customCoverPath

        return normalized.copy(
            schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
            project = normalized.project.copy(clips = updatedClips),
            clipTimeMaps = updatedTimeMaps,
            layerItems = updatedLayers,
            customCoverPath = updatedCustomCover,
            assets = updatedAssets
        )
    }

    private fun defaultFileSizeResolver(uriOrPath: String): Long {
        if (uriOrPath.isBlank() || ZeroCopyImportPolicy.isContentUri(uriOrPath)) return -1L
        return try {
            val resolved = if (ZeroCopyImportPolicy.isFileUri(uriOrPath)) {
                uriOrPath.removePrefix("file://")
            } else {
                uriOrPath
            }
            val file = File(resolved)
            if (file.exists() && file.isFile) file.length() else -1L
        } catch (_: Throwable) {
            -1L
        }
    }
}

/**
 * Describes a single missing source asset referenced by a draft so the Missing Media Re-Link UI
 * can show what is missing and let the user replace it in one tap.
 */
data class MissingMediaAssetInfo(
    val assetId: String,
    val type: String, // "VIDEO", "AUDIO", "IMAGE"
    val originalUri: String,
    val displayName: String,
    val affectedClipIds: List<String> = emptyList(),
    val affectedOverlayIds: List<String> = emptyList(),
    val durationUs: Long = 0L
) {
    val referenceCount: Int
        get() = affectedClipIds.size + affectedOverlayIds.size

    val pickerMimeType: String
        get() = when (type) {
            MediaAssetDraft.TYPE_AUDIO -> "audio/*"
            MediaAssetDraft.TYPE_IMAGE -> "image/*"
            else -> "video/*"
        }
}

/**
 * Aggregate media-availability report for a loaded or saved draft.
 */
data class DraftMediaHealthReport(
    val missingAssets: List<MissingMediaAssetInfo> = emptyList(),
    val missingClipIds: Set<String> = emptySet(),
    val missingOverlayIds: Set<String> = emptySet()
) {
    val hasMissingMedia: Boolean
        get() = missingAssets.isNotEmpty()
}

/**
 * Inspects all active clips and overlays in a [FullProjectDraft] against a media availability
 * predicate (pure-Kotlin for JVM tests, plus Android [ContentResolver] helper).
 */
object DraftMediaHealthChecker {

    fun inspectDraft(
        draft: FullProjectDraft,
        isUriAvailable: (String) -> Boolean
    ): DraftMediaHealthReport {
        val normalized = if (draft.assets.isEmpty() && (draft.project.clips.isNotEmpty() || draft.layerItems.isNotEmpty())) {
            DraftAssetPoolNormalizer.normalize(draft)
        } else {
            draft
        }

        val assetsById = normalized.assets.associateBy { it.assetId }
        val assetsByUri = normalized.assets.associateBy { it.uri }

        val availabilityCache = HashMap<String, Boolean>()
        fun checkAvailable(uri: String): Boolean {
            if (uri.isBlank() || ZeroCopyImportPolicy.isVirtualColorUri(uri)) return true
            return availabilityCache.getOrPut(uri) { isUriAvailable(uri) }
        }

        val missingClipIds = LinkedHashSet<String>()
        val missingOverlayIds = LinkedHashSet<String>()
        val affectedClipsByAsset = LinkedHashMap<String, MutableList<String>>()
        val affectedOverlaysByAsset = LinkedHashMap<String, MutableList<String>>()
        val missingAssetMeta = LinkedHashMap<String, MediaAssetDraft>()

        for (clip in normalized.project.clips) {
            val activePath = clip.path
            if (activePath.isBlank() || ZeroCopyImportPolicy.isVirtualColorUri(activePath)) continue
            if (!checkAvailable(activePath)) {
                missingClipIds.add(clip.id)
                val asset = clip.assetId?.let { assetsById[it] }
                    ?: assetsByUri[activePath]
                    ?: MediaAssetDraft(
                        assetId = clip.assetId ?: "missing_${clip.id}",
                        type = DraftAssetPoolNormalizer.inferAssetTypeForClip(clip.isStill, activePath),
                        uri = activePath,
                        durationUs = msToUs(clip.durationMs),
                        width = clip.width,
                        height = clip.height,
                        displayName = ZeroCopyImportPolicy.inferDisplayName(activePath)
                    )
                missingAssetMeta.putIfAbsent(asset.assetId, asset)
                affectedClipsByAsset.getOrPut(asset.assetId) { ArrayList() }.add(clip.id)
            }
        }

        for (item in normalized.layerItems) {
            val path = item.mediaPath
            if (path.isBlank() || ZeroCopyImportPolicy.isVirtualColorUri(path)) continue
            if (!checkAvailable(path)) {
                missingOverlayIds.add(item.id)
                val asset = item.assetId?.let { assetsById[it] }
                    ?: assetsByUri[path]
                    ?: MediaAssetDraft(
                        assetId = item.assetId ?: "missing_ov_${item.id}",
                        type = DraftAssetPoolNormalizer.inferAssetTypeForOverlay(item.type, path),
                        uri = path,
                        durationUs = maxOf(item.naturalDurationUs, (item.endUs - item.startUs).coerceAtLeast(0L)),
                        width = item.intrinsicWidth,
                        height = item.intrinsicHeight,
                        displayName = ZeroCopyImportPolicy.inferDisplayName(path)
                    )
                missingAssetMeta.putIfAbsent(asset.assetId, asset)
                affectedOverlaysByAsset.getOrPut(asset.assetId) { ArrayList() }.add(item.id)
            }
        }

        val missingAssets = missingAssetMeta.values.map { asset ->
            MissingMediaAssetInfo(
                assetId = asset.assetId,
                type = asset.type,
                originalUri = asset.uri,
                displayName = asset.displayName.ifBlank { ZeroCopyImportPolicy.inferDisplayName(asset.uri) },
                affectedClipIds = affectedClipsByAsset[asset.assetId].orEmpty(),
                affectedOverlayIds = affectedOverlaysByAsset[asset.assetId].orEmpty(),
                durationUs = asset.durationUs
            )
        }

        return DraftMediaHealthReport(
            missingAssets = missingAssets,
            missingClipIds = missingClipIds,
            missingOverlayIds = missingOverlayIds
        )
    }

    /**
     * Checks whether [uriOrPath] is readable on Android via `ContentResolver` (for `content://`)
     * or `java.io.File` (for filesystem paths / `file://`).
     */
    fun isMediaUriAvailable(context: Context, uriOrPath: String): Boolean {
        val trimmed = uriOrPath.trim()
        if (trimmed.isEmpty() || ZeroCopyImportPolicy.isVirtualColorUri(trimmed)) return true
        return if (ZeroCopyImportPolicy.isContentUri(trimmed)) {
            try {
                val uri = Uri.parse(trimmed)
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    pfd.use { fd ->
                        // statSize == 0 indicates an empty/deleted stub; -1 is valid for streaming providers
                        fd.statSize != 0L
                    }
                } else {
                    context.contentResolver.openInputStream(uri)?.use { true } ?: false
                }
            } catch (_: Throwable) {
                false
            }
        } else {
            try {
                val resolved = if (ZeroCopyImportPolicy.isFileUri(trimmed)) {
                    Uri.parse(trimmed).path ?: trimmed.removePrefix("file://")
                } else {
                    trimmed
                }
                val file = File(resolved)
                file.exists() && file.canRead() && file.length() > 0L
            } catch (_: Throwable) {
                false
            }
        }
    }
}
