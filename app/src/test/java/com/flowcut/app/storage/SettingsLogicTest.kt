package com.flowcut.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLogicTest {

    @Test
    fun formatByteSize_formatsBytesKilobytesMegabytesAndGigabytes() {
        assertEquals("0 B", SettingsLogic.formatByteSize(0L))
        assertEquals("512 B", SettingsLogic.formatByteSize(512L))
        assertEquals("1.5 KB", SettingsLogic.formatByteSize(1536L))
        assertEquals("2.5 MB", SettingsLogic.formatByteSize((2.5 * 1024 * 1024).toLong()))
        assertEquals("1.50 GB", SettingsLogic.formatByteSize((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun formatVideoSettingsSummary_reflectsResolutionFpsAndAspectRatio() {
        val defaultSummary = SettingsLogic.formatVideoSettingsSummary(VideoSettings())
        assertEquals("1080p · 30 fps · Auto", defaultSummary)

        val customSummary = SettingsLogic.formatVideoSettingsSummary(
            VideoSettings(
                defaultResolution = 2160,
                defaultFps = 60,
                defaultAspectRatioId = 0
            )
        )
        assertEquals("4K · 60 fps · 9:16", customSummary)
    }

    @Test
    fun filterFaqItems_filtersByCategoryAndSearchQuery() {
        val all = SettingsLogic.DEFAULT_FAQ_ITEMS
        assertTrue(all.size >= 8)

        val exportOnly = SettingsLogic.filterFaqItems(all, "", FaqCategory.EXPORT)
        assertTrue(exportOnly.isNotEmpty())
        assertTrue(exportOnly.all { it.category == FaqCategory.EXPORT })

        val cacheResults = SettingsLogic.filterFaqItems(all, "cache", FaqCategory.ALL)
        assertEquals(1, cacheResults.size)
        assertEquals("faq_clear_cache", cacheResults.first().id)

        val emptyResults = SettingsLogic.filterFaqItems(all, "zzzz_nonexistent_term", FaqCategory.ALL)
        assertTrue(emptyResults.isEmpty())
    }

    @Test
    fun validateFeedback_rejectsShortMessageOrInvalidEmailAndAcceptsValidInput() {
        assertNotNull(SettingsLogic.validateFeedback("hi", ""))
        assertNotNull(SettingsLogic.validateFeedback("Valid feedback message", "invalid-email"))
        assertNull(SettingsLogic.validateFeedback("Great editor, 4K export works smoothly!", ""))
        assertNull(SettingsLogic.validateFeedback("Audio sync feedback details", "user@example.com"))
    }

    @Test
    fun buildFeedbackEmailBody_includesCategoryRatingMessageAndOptionalDiagnostics() {
        val body = SettingsLogic.buildFeedbackEmailBody(
            category = FeedbackCategory.EXPORT,
            rating = 4,
            message = "4K 60fps export finished cleanly.",
            email = "editor@flowcut.app",
            deviceInfo = "App: FlowCut 1.0.0"
        )
        assertTrue(body.contains("Category: Export Issue"))
        assertTrue(body.contains("Rating: 4 / 5"))
        assertTrue(body.contains("Reply-To: editor@flowcut.app"))
        assertTrue(body.contains("4K 60fps export finished cleanly."))
        assertTrue(body.contains("App: FlowCut 1.0.0"))
    }

    @Test
    fun appLanguage_resolvesByCodeWithSafeFallback() {
        assertEquals(AppLanguage.HINDI, AppLanguage.fromCode("hi"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromCode("unknown_code"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromCode(null))
    }
}
