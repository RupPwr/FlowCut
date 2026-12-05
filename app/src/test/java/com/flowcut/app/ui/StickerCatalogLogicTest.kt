package com.flowcut.app.ui

import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StickerCatalogLogicTest {

    @Test
    fun standardEmojiCatalog_populatesAllNineGboardCategoriesWithHighVarietyAndNoDuplicates() {
        val standardCategories = listOf(
            StickerCategory.SMILEYS,
            StickerCategory.PEOPLE,
            StickerCategory.NATURE,
            StickerCategory.FOOD,
            StickerCategory.TRAVEL,
            StickerCategory.ACTIVITY,
            StickerCategory.OBJECTS,
            StickerCategory.SYMBOLS,
            StickerCategory.FLAGS
        )
        var totalStickers = 0
        standardCategories.forEach { category ->
            val items = StickerCatalogLogic.resolveEmojisForCategory(category, emptyList())
            assertTrue("Category $category should contain rich variety (>= 90), was ${items.size}", items.size >= 90)
            assertTrue("All entries in $category should be non-blank", items.all { it.isNotBlank() })
            assertEquals("Category $category must not contain duplicate glyphs", items.distinct().size, items.size)
            totalStickers += items.size
        }
        assertTrue("Total sticker collection should exceed 1100 items, was $totalStickers", totalStickers >= 1100)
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

    @Test
    fun stickerCategoryIcons_allCategoriesMapToDistinctIcons() {
        val icons = StickerCategory.values().map { stickerCategoryIcon(it) }
        assertEquals(StickerCategory.values().size, icons.toSet().size)
    }

    @Test
    fun temporaryStickerPreview_addModePreviewsWithoutMutatingCommittedItemsAndRollsBackCleanly() {
        val committed = listOf(
            OverlayItem(
                id = "existing_sticker",
                type = LayerType.STICKER,
                laneIndex = 0,
                zIndex = 2,
                startUs = 0L,
                endUs = 3_000_000L,
                text = "⭐"
            )
        )

        // Single-click sticker at exact end of video (5s) -> still visible in preview
        val temp = StickerPreviewSessionLogic.buildTemporaryPreviewItem(
            stickerGlyph = "🔥",
            playheadUs = 5_000_000L,
            projectTotalDurationUs = 5_000_000L,
            topZIndex = 3
        )
        assertNotNull(temp)
        assertEquals(StickerPreviewSessionLogic.TEMPORARY_PREVIEW_ID, temp!!.id)
        assertTrue(temp.startUs <= 5_000_000L && 5_000_000L < temp.endUs)
        assertEquals("🔥", temp.text)

        val previewList = StickerPreviewSessionLogic.mergeForPreview(committed, listOf(temp))
        assertEquals(2, previewList.size)
        assertEquals("🔥", previewList.last().text)
        // Committed list remains strictly untouched until Done
        assertEquals(1, committed.size)
        assertEquals("⭐", committed.first().text)

        // Cancel / Dismiss clears temporary list -> exact committed state restored
        val afterCancel = StickerPreviewSessionLogic.mergeForPreview(committed, emptyList())
        assertEquals(committed, afterCancel)

        // Blank selection yields null
        assertNull(
            StickerPreviewSessionLogic.buildTemporaryPreviewItem(
                stickerGlyph = "   ",
                mediaPath = "",
                playheadUs = 0L,
                projectTotalDurationUs = 5_000_000L,
                topZIndex = 3
            )
        )
    }

    @Test
    fun temporaryStickerPreview_replaceModeSubstitutesInPlaceAndPreservesTransform() {
        val original = OverlayItem(
            id = "sticker_1",
            type = LayerType.STICKER,
            laneIndex = 0,
            zIndex = 4,
            startUs = 1_000_000L,
            endUs = 4_000_000L,
            text = "😀",
            transform = ClipTransform(panX = 0.2f, panY = -0.15f, scale = 1.6f, rotationDeg = 18f)
        )
        val committed = listOf(original)

        val tempReplace = StickerPreviewSessionLogic.buildTemporaryPreviewItem(
            mediaPath = "/tmp/custom.png",
            intrinsicWidth = 256,
            intrinsicHeight = 256,
            playheadUs = 2_000_000L,
            projectTotalDurationUs = 5_000_000L,
            topZIndex = 5,
            replaceTarget = original
        )!!

        val previewList = StickerPreviewSessionLogic.mergeForPreview(
            committedItems = committed,
            temporaryItems = listOf(tempReplace),
            replaceTargetId = original.id
        )
        assertEquals(1, previewList.size)
        assertEquals("sticker_1", previewList[0].id)
        assertEquals("/tmp/custom.png", previewList[0].mediaPath)
        assertEquals("", previewList[0].text)
        assertEquals(original.transform, previewList[0].transform)
        assertEquals(original.startUs, previewList[0].startUs)
        assertEquals(original.endUs, previewList[0].endUs)

        // Cancel restores original untouched
        assertEquals("😀", committed[0].text)
        val afterCancel = StickerPreviewSessionLogic.mergeForPreview(committed, emptyList(), null)
        assertEquals("😀", afterCancel[0].text)
    }
}
