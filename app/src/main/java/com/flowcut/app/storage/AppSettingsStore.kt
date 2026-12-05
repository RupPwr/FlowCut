package com.flowcut.app.storage

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

enum class AppLanguage(
    val code: String,
    val displayName: String,
    val nativeName: String
) {
    ENGLISH("en", "English", "English"),
    HINDI("hi", "Hindi", "हिन्दी"),
    SPANISH("es", "Spanish", "Español"),
    FRENCH("fr", "French", "Français"),
    GERMAN("de", "German", "Deutsch"),
    INDONESIAN("id", "Indonesian", "Bahasa Indonesia"),
    PORTUGUESE("pt", "Portuguese", "Português");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ENGLISH
    }
}

enum class FaqCategory(val label: String) {
    ALL("All"),
    EDITING("Editing"),
    EXPORT("Export"),
    AUDIO("Audio"),
    DRAFTS("Drafts")
}

data class FaqItem(
    val id: String,
    val category: FaqCategory,
    val question: String,
    val answer: String
)

enum class FeedbackCategory(val label: String) {
    BUG("Bug Report"),
    FEATURE("Feature Request"),
    EXPORT("Export Issue"),
    GENERAL("General")
}

@Serializable
data class VideoSettings(
    val defaultResolution: Int = 1080,
    val defaultFps: Int = 30,
    val defaultBitratePreset: Int = 1,
    val defaultAspectRatioId: Int = -1,
    val autoSaveEnabled: Boolean = true,
    val keepScreenOnPreview: Boolean = true
)

@Serializable
data class FeedbackEntry(
    val id: String,
    val categoryName: String,
    val rating: Int,
    val message: String,
    val email: String = "",
    val includeDeviceInfo: Boolean = true,
    val timestampMs: Long
)

data class AppSettingsState(
    val language: AppLanguage = AppLanguage.ENGLISH,
    val videoSettings: VideoSettings = VideoSettings(),
    val hasCustomVideoDefaults: Boolean = false,
    val feedbackHistory: List<FeedbackEntry> = emptyList()
)

/**
 * Pure-Kotlin formatting, validation, and FAQ filtering helpers for Settings.
 * Zero android.* usage so all rules are 100% JVM unit-testable.
 */
object SettingsLogic {

    const val SUPPORT_EMAIL = "support@flowcut.app"
    const val MAX_FEEDBACK_LENGTH = 1000

    val DEFAULT_FAQ_ITEMS: List<FaqItem> = listOf(
        FaqItem(
            id = "faq_trim_15min",
            category = FaqCategory.EDITING,
            question = "Why does the Select & Trim screen open for long videos?",
            answer = "FlowCut projects support up to 15 minutes of combined timeline duration for smooth real-time playback and reliable exports. When a video or batch exceeds 15 minutes, the Select & Trim screen lets you choose the exact start and end range before entering the editor."
        ),
        FaqItem(
            id = "faq_split_trim",
            category = FaqCategory.EDITING,
            question = "How do I trim, split, or change speed on a clip?",
            answer = "Tap any clip on the main timeline track to open the Main Clip toolbar. From there you can access Trim, Split, Volume, Speed, Delete, Crop, Adjust, Filter, Effect, Background, Rotate, Flip, Opacity, Copy, Replace, and Freeze."
        ),
        FaqItem(
            id = "faq_keyframes",
            category = FaqCategory.EDITING,
            question = "How do keyframes work for overlays and motion?",
            answer = "Select a clip or overlay, move the playhead to your starting timestamp, and tap the Diamond Keyframe button in the control bar. Move to another timestamp and reposition, scale, or rotate the item to animate smoothly between keyframes."
        ),
        FaqItem(
            id = "faq_export_quality",
            category = FaqCategory.EXPORT,
            question = "What resolutions and frame rates can I export?",
            answer = "FlowCut supports 480p, 720p, 1080p, and 2K exports at 24, 25, 30, 50, or 60 fps. You can set your preferred defaults anytime inside Settings → Video Setting."
        ),
        FaqItem(
            id = "faq_export_location",
            category = FaqCategory.EXPORT,
            question = "Where are my exported videos saved?",
            answer = "Exported MP4 videos are saved directly to your device gallery under Movies/FlowCut so you can immediately view or share them from your Gallery or Files app."
        ),
        FaqItem(
            id = "faq_audio_voiceover",
            category = FaqCategory.AUDIO,
            question = "Can I add background music, sound effects, or voiceovers?",
            answer = "Yes. Tap Audio in the bottom toolbar to add local music, built-in sound effects, extract audio from another video, or record a live voiceover directly onto the timeline."
        ),
        FaqItem(
            id = "faq_audio_volume",
            category = FaqCategory.AUDIO,
            question = "How do I mute a clip or apply volume to all clips?",
            answer = "Select a clip and tap Volume to adjust its loudness from 0% to 200% or mute it. You can toggle 'Apply to All' inside the Volume sheet to apply the same audio level across every clip."
        ),
        FaqItem(
            id = "faq_drafts_autosave",
            category = FaqCategory.DRAFTS,
            question = "Are my projects saved automatically?",
            answer = "Yes. When Auto-Save Drafts is enabled in Video Setting, edits are saved locally as drafts on your Home screen. You can rename, duplicate, or batch-delete drafts from the Home screen anytime."
        ),
        FaqItem(
            id = "faq_clear_cache",
            category = FaqCategory.DRAFTS,
            question = "Will Clear Cache delete my saved drafts or exported videos?",
            answer = "No. Clear Cache only removes temporary thumbnail and preview cache files stored in the app's cache folder. Your saved drafts, original media files, and exported gallery videos remain completely untouched."
        )
    )

    fun resolutionLabel(resolution: Int): String = when (resolution) {
        720 -> "720p"
        1080 -> "1080p"
        1440 -> "2K"
        2160 -> "4K"
        else -> "${resolution}p"
    }

    fun bitratePresetLabel(preset: Int): String = when (preset) {
        0 -> "Standard"
        2 -> "Ultra"
        else -> "High"
    }

    fun aspectRatioLabel(aspectRatioId: Int): String = when (aspectRatioId) {
        -1 -> "Auto"
        0 -> "9:16"
        1 -> "16:9"
        2 -> "1:1"
        3 -> "4:5"
        4 -> "4:3"
        5 -> "3:4"
        else -> "Auto"
    }

    fun formatVideoSettingsSummary(settings: VideoSettings): String {
        val res = resolutionLabel(settings.defaultResolution)
        val ratio = aspectRatioLabel(settings.defaultAspectRatioId)
        return "$res · ${settings.defaultFps} fps · $ratio"
    }

    fun formatByteSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun filterFaqItems(
        items: List<FaqItem>,
        query: String,
        category: FaqCategory
    ): List<FaqItem> {
        val trimmed = query.trim().lowercase(Locale.US)
        return items.filter { item ->
            val categoryMatch = category == FaqCategory.ALL || item.category == category
            val queryMatch = trimmed.isEmpty() ||
                item.question.lowercase(Locale.US).contains(trimmed) ||
                item.answer.lowercase(Locale.US).contains(trimmed) ||
                item.category.label.lowercase(Locale.US).contains(trimmed)
            categoryMatch && queryMatch
        }
    }

    fun validateFeedback(message: String, email: String): String? {
        val trimmedMessage = message.trim()
        if (trimmedMessage.length < 5) {
            return "Please write at least 5 characters describing your feedback."
        }
        if (trimmedMessage.length > MAX_FEEDBACK_LENGTH) {
            return "Feedback message must be under $MAX_FEEDBACK_LENGTH characters."
        }
        val trimmedEmail = email.trim()
        if (trimmedEmail.isNotEmpty()) {
            val emailRegex = Regex("""^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$""")
            if (!emailRegex.matches(trimmedEmail)) {
                return "Please enter a valid email address or leave it blank."
            }
        }
        return null
    }

    fun buildFeedbackEmailSubject(category: FeedbackCategory, versionName: String): String =
        "[FlowCut $versionName] ${category.label}"

    fun buildFeedbackEmailBody(
        category: FeedbackCategory,
        rating: Int,
        message: String,
        email: String,
        deviceInfo: String?
    ): String = buildString {
        appendLine("Category: ${category.label}")
        if (rating in 1..5) {
            appendLine("Rating: $rating / 5")
        }
        val cleanEmail = email.trim()
        if (cleanEmail.isNotEmpty()) {
            appendLine("Reply-To: $cleanEmail")
        }
        appendLine()
        appendLine(message.trim())
        if (!deviceInfo.isNullOrBlank()) {
            appendLine()
            appendLine("--- Diagnostics ---")
            appendLine(deviceInfo.trim())
        }
    }.trimEnd()

    fun buildInviteShareText(versionName: String): String =
        "Edit smooth, high-quality videos right on your phone with FlowCut ($versionName) — fast trimming, overlays, audio mixing, filters, and up to 2K export."
}

/**
 * SharedPreferences-backed persistence for Settings, Video Defaults, Feedback History, and Cache management.
 */
class AppSettingsStore(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): AppSettingsState {
        val language = AppLanguage.fromCode(prefs.getString(KEY_LANGUAGE, AppLanguage.ENGLISH.code))
        val hasCustomVideo = prefs.getBoolean(KEY_HAS_CUSTOM_VIDEO, false)
        val videoSettings = VideoSettings(
            defaultResolution = prefs.getInt(KEY_VIDEO_RESOLUTION, 1080).coerceAtMost(1440),
            defaultFps = prefs.getInt(KEY_VIDEO_FPS, 30),
            defaultBitratePreset = prefs.getInt(KEY_VIDEO_BITRATE_PRESET, 1),
            defaultAspectRatioId = prefs.getInt(KEY_VIDEO_ASPECT_ID, -1),
            autoSaveEnabled = prefs.getBoolean(KEY_AUTO_SAVE_ENABLED, true),
            keepScreenOnPreview = prefs.getBoolean(KEY_KEEP_SCREEN_ON_PREVIEW, true)
        )
        val historyJson = prefs.getString(KEY_FEEDBACK_HISTORY, null)
        val history = if (!historyJson.isNullOrBlank()) {
            try {
                json.decodeFromString<List<FeedbackEntry>>(historyJson)
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        return AppSettingsState(
            language = language,
            videoSettings = videoSettings,
            hasCustomVideoDefaults = hasCustomVideo,
            feedbackHistory = history
        )
    }

    fun saveLanguage(language: AppLanguage) {
        prefs.edit().putString(KEY_LANGUAGE, language.code).apply()
    }

    fun saveVideoSettings(settings: VideoSettings, isCustom: Boolean = true) {
        prefs.edit()
            .putBoolean(KEY_HAS_CUSTOM_VIDEO, isCustom)
            .putInt(KEY_VIDEO_RESOLUTION, settings.defaultResolution.coerceAtMost(1440))
            .putInt(KEY_VIDEO_FPS, settings.defaultFps)
            .putInt(KEY_VIDEO_BITRATE_PRESET, settings.defaultBitratePreset)
            .putInt(KEY_VIDEO_ASPECT_ID, settings.defaultAspectRatioId)
            .putBoolean(KEY_AUTO_SAVE_ENABLED, settings.autoSaveEnabled)
            .putBoolean(KEY_KEEP_SCREEN_ON_PREVIEW, settings.keepScreenOnPreview)
            .apply()
    }

    fun saveFeedbackHistory(entries: List<FeedbackEntry>) {
        val trimmed = entries.take(MAX_HISTORY_ENTRIES)
        val encoded = try {
            json.encodeToString(trimmed)
        } catch (_: Throwable) {
            "[]"
        }
        prefs.edit().putString(KEY_FEEDBACK_HISTORY, encoded).apply()
    }

    /**
     * Computes actual disk bytes in temporary app cache directories only.
     * Never inspects or modifies saved project drafts in filesDir.
     */
    fun calculateCacheSizeBytes(): Long {
        var total = 0L
        total += directorySizeBytes(context.cacheDir)
        context.externalCacheDir?.let { total += directorySizeBytes(it) }
        return total
    }

    /**
     * Clears temporary app cache directories only and returns total freed bytes.
     * Saved drafts and gallery exports are never deleted.
     */
    fun clearCache(): Long {
        val before = calculateCacheSizeBytes()
        clearDirectoryContents(context.cacheDir)
        context.externalCacheDir?.let { clearDirectoryContents(it) }
        val after = calculateCacheSizeBytes()
        return (before - after).coerceAtLeast(0L)
    }

    private fun directorySizeBytes(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var sum = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            sum += if (child.isDirectory) directorySizeBytes(child) else child.length().coerceAtLeast(0L)
        }
        return sum
    }

    private fun clearDirectoryContents(dir: File?) {
        if (dir == null || !dir.exists()) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            try {
                if (child.isDirectory) {
                    child.deleteRecursively()
                } else {
                    child.delete()
                }
            } catch (_: Throwable) {
                // Best effort; ignore files locked by OS
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "flowcut_app_settings"
        private const val KEY_LANGUAGE = "language_code"
        private const val KEY_HAS_CUSTOM_VIDEO = "has_custom_video_defaults"
        private const val KEY_VIDEO_RESOLUTION = "video_default_resolution"
        private const val KEY_VIDEO_FPS = "video_default_fps"
        private const val KEY_VIDEO_BITRATE_PRESET = "video_default_bitrate_preset"
        private const val KEY_VIDEO_ASPECT_ID = "video_default_aspect_id"
        private const val KEY_AUTO_SAVE_ENABLED = "video_auto_save_enabled"
        private const val KEY_KEEP_SCREEN_ON_PREVIEW = "video_keep_screen_on_preview"
        private const val KEY_FEEDBACK_HISTORY = "feedback_history_json"
        private const val MAX_HISTORY_ENTRIES = 20
    }
}
