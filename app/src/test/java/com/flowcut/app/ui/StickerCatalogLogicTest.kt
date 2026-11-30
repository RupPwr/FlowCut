package com.flowcut.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StickerCatalogLogicTest {

    @Test
    fun standardEmojiCatalog_populatesAllEightStandardCategories() {
        val standardCategories = listOf(
            StickerCategory.SMILEYS,
            StickerCategory.PEOPLE,
            StickerCategory.NATURE,
            StickerCategory.FOOD,
            StickerCategory.ACTIVITY,
            StickerCategory.OBJECTS,
            StickerCategory.SYMBOLS,
            StickerCategory.FLAGS
        )
        standardCategories.forEach { category ->
            val items = StickerCatalogLogic.resolveEmojisForCategory(category, emptyList())
            assertTrue("Category $category should contain standard emojis", items.size >= 30)
            assertTrue("All entries in $category should be non-blank", items.all { it.isNotBlank() })
        }
    }

    @Test
    fun addRecentEmoji_movesToFrontDeduplicatesAndCaps() {
        var recents = listOf("🔥", "😂", "❤️")
        recents = StickerCatalogLogic.addRecentEmoji(recents, "❤️", maxSize = 3)
        assertEquals(listOf("❤️", "🔥", "😂"), recents)

        recents = StickerCatalogLogic.addRecentEmoji(recents, "🎉", maxSize = 3)
        assertEquals(listOf("🎉", "❤️", "🔥"), recents)

        // Blank inputs do not pollute recents
        assertEquals(recents, StickerCatalogLogic.addRecentEmoji(recents, "   ", maxSize = 3))
    }

    @Test
    fun customEmojiInput_sanitizesAddsAndRemovesCleanly() {
        assertEquals("", StickerCatalogLogic.sanitizeKeyboardEmojiInput("   \n  "))
        assertEquals("🔥💯", StickerCatalogLogic.sanitizeKeyboardEmojiInput("  🔥💯\n "))

        val added = StickerCatalogLogic.addCustomEmoji(listOf("✨"), "  🫶  ")
        assertEquals(listOf("🫶", "✨"), added)

        val deduped = StickerCatalogLogic.addCustomEmoji(added, "✨")
        assertEquals(listOf("✨", "🫶"), deduped)

        val removed = StickerCatalogLogic.removeCustomEmoji(deduped, "✨")
        assertEquals(listOf("🫶"), removed)
    }

    @Test
    fun detectImageExtension_preservesTransparencyAndFormats() {
        assertEquals(".png", StickerCatalogLogic.detectImageExtension("image/png", null))
        assertEquals(".webp", StickerCatalogLogic.detectImageExtension("image/webp", null))
        assertEquals(".jpg", StickerCatalogLogic.detectImageExtension("image/jpeg", null))
        assertEquals(".gif", StickerCatalogLogic.detectImageExtension("image/gif", null))
        assertEquals(".webp", StickerCatalogLogic.detectImageExtension(null, "/storage/sticker.WEBP"))
        assertEquals(".png", StickerCatalogLogic.detectImageExtension(null, null))
    }
}
