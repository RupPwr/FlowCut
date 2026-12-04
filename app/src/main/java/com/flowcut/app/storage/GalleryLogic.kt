package com.flowcut.app.storage

import androidx.compose.runtime.Immutable
import java.util.Locale

/**
 * Top-level tabs on the in-app Gallery Screen.
 * Replaces "ALL" with "COLOR" as requested so users can select Videos, Photos, or Color canvases.
 */
enum class GalleryTab(val label: String) {
    VIDEO("VIDEO"),
    PHOTO("PHOTO"),
    COLOR("COLOR")
}

enum class GalleryMode {
    NEW_PROJECT,
    APPEND_TO_EDITOR
}

enum class GalleryMediaKind {
    VIDEO,
    PHOTO,
    COLOR
}

@Immutable
data class GalleryMediaItem(
    val id: Long,
    val uriString: String,
    val displayName: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val dateAddedSec: Long,
    val kind: GalleryMediaKind
) {
    val selectionKey: String get() = "${kind.name}:$id"
    val cacheKey: String get() = "${kind.name}:$id"
}

@Immutable
data class GalleryColorPreset(
    val id: String,
    val name: String,
    val primaryArgb: Int,
    val secondaryArgb: Int? = null
) {
    val isGradient: Boolean get() = secondaryArgb != null
    val selectionKey: String get() = "COLOR:$id"
}

@Immutable
data class GallerySelectionItem(
    val selectionKey: String,
    val kind: GalleryMediaKind,
    val mediaId: Long? = null,
    val uriString: String? = null,
    val displayName: String = "",
    val durationMs: Long = 0L,
    val colorPreset: GalleryColorPreset? = null
) {
    val cacheKey: String?
        get() = if (mediaId != null && (kind == GalleryMediaKind.VIDEO || kind == GalleryMediaKind.PHOTO)) {
            "${kind.name}:$mediaId"
        } else {
            null
        }
}

/**
 * Pure-Kotlin logic, formatting, permission rules, and studio color presets for the Gallery Screen.
 * Zero `android.*` imports for fast deterministic JVM unit testing.
 */
object GalleryLogic {

    const val DEFAULT_STILL_CLIP_DURATION_MS: Long = 3_000L

    private const val PERM_READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    private const val PERM_READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    private const val PERM_READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    private const val PERM_READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"

    val COLOR_PRESETS: List<GalleryColorPreset> = listOf(
        // Essential Studio Neutrals
        GalleryColorPreset("black", "Black", 0xFF000000.toInt()),
        GalleryColorPreset("obsidian", "Obsidian", 0xFF0E0E10.toInt()),
        GalleryColorPreset("charcoal", "Charcoal", 0xFF1F222A.toInt()),
        GalleryColorPreset("white", "White", 0xFFFFFFFF.toInt()),

        // Signature Brand & Cinematic Gradients
        GalleryColorPreset("flowcut_blue", "FlowCut Blue", 0xFF0251C0.toInt(), 0xFF297CE8.toInt()),
        GalleryColorPreset("midnight", "Midnight", 0xFF0F172A.toInt(), 0xFF1E3A8A.toInt()),
        GalleryColorPreset("sunset", "Sunset", 0xFFFF512F.toInt(), 0xFFDD2476.toInt()),
        GalleryColorPreset("aurora", "Aurora", 0xFF0EA5E9.toInt(), 0xFF6366F1.toInt()),

        // Clean Solid Studio Colors
        GalleryColorPreset("crimson", "Crimson", 0xFFDC2626.toInt()),
        GalleryColorPreset("coral", "Coral", 0xFFF97316.toInt()),
        GalleryColorPreset("amber", "Amber", 0xFFEAB308.toInt()),
        GalleryColorPreset("emerald", "Emerald", 0xFF10B981.toInt()),

        GalleryColorPreset("teal", "Teal", 0xFF0D9488.toInt()),
        GalleryColorPreset("sky", "Sky Blue", 0xFF0284C7.toInt()),
        GalleryColorPreset("indigo", "Indigo", 0xFF4F46E5.toInt()),
        GalleryColorPreset("violet", "Violet", 0xFF7C3AED.toInt()),

        GalleryColorPreset("rose", "Rose", 0xFFE11D48.toInt()),
        GalleryColorPreset("warm_cream", "Cream", 0xFFF5EFE6.toInt()),
        GalleryColorPreset("sage", "Sage", 0xFF84A98C.toInt()),
        GalleryColorPreset("blush", "Blush", 0xFFF4A7B9.toInt()),

        // Additional Editorial Gradients
        GalleryColorPreset("ocean", "Ocean", 0xFF0F766E.toInt(), 0xFF0284C7.toInt()),
        GalleryColorPreset("berry", "Berry", 0xFF9333EA.toInt(), 0xFFEC4899.toInt()),
        GalleryColorPreset("gold_dusk", "Gold Dusk", 0xFFD97706.toInt(), 0xFF991B1B.toInt()),
        GalleryColorPreset("graphite", "Graphite", 0xFF27272A.toInt(), 0xFF52525B.toInt())
    )

    /**
     * Formats video duration matching the gallery reference (`0:20`, `1:18`, `20:00`, `1:05:12`).
     */
    fun formatVideoDuration(durationMs: Long): String {
        val totalSeconds = (durationMs.coerceAtLeast(0L) + 500L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    /**
     * Toggles [item] in the ordered selection list while enforcing [maxCount].
     */
    fun toggleSelection(
        current: List<GallerySelectionItem>,
        item: GallerySelectionItem,
        maxCount: Int
    ): List<GallerySelectionItem> {
        val existingIdx = current.indexOfFirst { it.selectionKey == item.selectionKey }
        if (existingIdx >= 0) {
            return current.toMutableList().apply { removeAt(existingIdx) }
        }
        if (current.size >= maxCount.coerceAtLeast(0)) {
            return current
        }
        return current + item
    }

    fun removeSelection(
        current: List<GallerySelectionItem>,
        selectionKey: String
    ): List<GallerySelectionItem> {
        return current.filterNot { it.selectionKey == selectionKey }
    }

    /**
     * Produces a 1-based lookup map from `selectionKey` -> order badge number (1, 2, 3...).
     */
    fun selectionOrderMap(selected: List<GallerySelectionItem>): Map<String, Int> {
        if (selected.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, Int>(selected.size)
        for ((index, item) in selected.withIndex()) {
            map[item.selectionKey] = index + 1
        }
        return map
    }

    fun fromMediaItem(item: GalleryMediaItem): GallerySelectionItem =
        GallerySelectionItem(
            selectionKey = item.selectionKey,
            kind = item.kind,
            mediaId = item.id,
            uriString = item.uriString,
            displayName = item.displayName,
            durationMs = if (item.kind == GalleryMediaKind.PHOTO) DEFAULT_STILL_CLIP_DURATION_MS else item.durationMs
        )

    fun fromColorPreset(preset: GalleryColorPreset): GallerySelectionItem =
        GallerySelectionItem(
            selectionKey = preset.selectionKey,
            kind = GalleryMediaKind.COLOR,
            displayName = preset.name,
            durationMs = DEFAULT_STILL_CLIP_DURATION_MS,
            colorPreset = preset
        )

    /**
     * Returns the exact runtime permissions required to query videos and photos on Android [sdkInt].
     */
    fun requiredMediaPermissions(sdkInt: Int): List<String> {
        return when {
            sdkInt >= 34 -> listOf(
                PERM_READ_MEDIA_VIDEO,
                PERM_READ_MEDIA_IMAGES,
                PERM_READ_MEDIA_VISUAL_USER_SELECTED
            )
            sdkInt >= 33 -> listOf(
                PERM_READ_MEDIA_VIDEO,
                PERM_READ_MEDIA_IMAGES
            )
            else -> listOf(PERM_READ_EXTERNAL_STORAGE)
        }
    }

    /**
     * Returns true if the app can query at least videos or photos (including Android 14+ partial access).
     */
    fun hasAnyGalleryMediaAccess(sdkInt: Int, grantedPermissions: Set<String>): Boolean {
        return when {
            sdkInt >= 34 -> {
                PERM_READ_MEDIA_VIDEO in grantedPermissions ||
                    PERM_READ_MEDIA_IMAGES in grantedPermissions ||
                    PERM_READ_MEDIA_VISUAL_USER_SELECTED in grantedPermissions
            }
            sdkInt >= 33 -> {
                PERM_READ_MEDIA_VIDEO in grantedPermissions ||
                    PERM_READ_MEDIA_IMAGES in grantedPermissions
            }
            else -> PERM_READ_EXTERNAL_STORAGE in grantedPermissions
        }
    }

    fun isPartialMediaAccessOnly(sdkInt: Int, grantedPermissions: Set<String>): Boolean {
        if (sdkInt < 34) return false
        val hasFull = PERM_READ_MEDIA_VIDEO in grantedPermissions && PERM_READ_MEDIA_IMAGES in grantedPermissions
        return !hasFull && PERM_READ_MEDIA_VISUAL_USER_SELECTED in grantedPermissions
    }
}
