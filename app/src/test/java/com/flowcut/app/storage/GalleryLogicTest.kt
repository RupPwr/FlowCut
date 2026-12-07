package com.flowcut.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GalleryLogicTest {

    @Test
    fun tabsContainVideoPhotoAndColorWithoutAll() {
        val labels = GalleryTab.entries.map { it.label }
        assertEquals(listOf("VIDEO", "PHOTO", "COLOR"), labels)
        assertFalse("ALL" in labels)
    }

    @Test
    fun formatVideoDurationMatchesGalleryReference() {
        assertEquals("0:00", GalleryLogic.formatVideoDuration(0L))
        assertEquals("0:00", GalleryLogic.formatVideoDuration(-500L))
        assertEquals("0:07", GalleryLogic.formatVideoDuration(7_000L))
        assertEquals("0:20", GalleryLogic.formatVideoDuration(20_000L))
        assertEquals("1:18", GalleryLogic.formatVideoDuration(78_000L))
        assertEquals("20:00", GalleryLogic.formatVideoDuration(1_200_000L))
        assertEquals("1:05:12", GalleryLogic.formatVideoDuration(3_912_000L))
    }

    @Test
    fun selectionPreservesExactOrderAcrossVideoPhotoAndColor() {
        val video = GalleryLogic.fromMediaItem(
            GalleryMediaItem(
                id = 101L,
                uriString = "content://media/external/video/media/101",
                displayName = "clip1.mp4",
                durationMs = 15_000L,
                width = 1080,
                height = 1920,
                dateAddedSec = 1000L,
                kind = GalleryMediaKind.VIDEO
            )
        )
        val photo = GalleryLogic.fromMediaItem(
            GalleryMediaItem(
                id = 202L,
                uriString = "content://media/external/images/media/202",
                displayName = "photo.jpg",
                durationMs = 0L,
                width = 1080,
                height = 1920,
                dateAddedSec = 1001L,
                kind = GalleryMediaKind.PHOTO
            )
        )
        val color = GalleryLogic.fromColorPreset(GalleryLogic.COLOR_PRESETS.first())

        var selected = emptyList<GallerySelectionItem>()
        selected = GalleryLogic.toggleSelection(selected, video, maxCount = 5)
        selected = GalleryLogic.toggleSelection(selected, color, maxCount = 5)
        selected = GalleryLogic.toggleSelection(selected, photo, maxCount = 5)

        assertEquals(listOf(video.selectionKey, color.selectionKey, photo.selectionKey), selected.map { it.selectionKey })
        assertEquals(GalleryLogic.DEFAULT_STILL_CLIP_DURATION_MS, photo.durationMs)
        assertEquals(GalleryLogic.DEFAULT_STILL_CLIP_DURATION_MS, color.durationMs)

        val orderMap = GalleryLogic.selectionOrderMap(selected)
        assertEquals(1, orderMap[video.selectionKey])
        assertEquals(2, orderMap[color.selectionKey])
        assertEquals(3, orderMap[photo.selectionKey])

        // Removing middle item shifts remaining indices cleanly
        selected = GalleryLogic.removeSelection(selected, color.selectionKey)
        val updatedMap = GalleryLogic.selectionOrderMap(selected)
        assertEquals(1, updatedMap[video.selectionKey])
        assertEquals(2, updatedMap[photo.selectionKey])
        assertFalse(color.selectionKey in updatedMap)

        // Toggling existing item removes it
        selected = GalleryLogic.toggleSelection(selected, video, maxCount = 5)
        assertEquals(listOf(photo.selectionKey), selected.map { it.selectionKey })
    }

    @Test
    fun selectionEnforcesMaxCap() {
        val p1 = GalleryLogic.fromColorPreset(GalleryLogic.COLOR_PRESETS[0])
        val p2 = GalleryLogic.fromColorPreset(GalleryLogic.COLOR_PRESETS[1])
        val p3 = GalleryLogic.fromColorPreset(GalleryLogic.COLOR_PRESETS[2])

        var selected = emptyList<GallerySelectionItem>()
        selected = GalleryLogic.toggleSelection(selected, p1, maxCount = 2)
        selected = GalleryLogic.toggleSelection(selected, p2, maxCount = 2)
        selected = GalleryLogic.toggleSelection(selected, p3, maxCount = 2)

        assertEquals(2, selected.size)
        assertEquals(listOf(p1.selectionKey, p2.selectionKey), selected.map { it.selectionKey })
    }

    @Test
    fun colorPresetsHaveUniqueIdsAndIncludeSolidsAndGradients() {
        val presets = GalleryLogic.COLOR_PRESETS
        assertTrue(presets.size >= 16)
        assertEquals(presets.size, presets.map { it.id }.toSet().size)
        assertTrue(presets.any { !it.isGradient })
        assertTrue(presets.any { it.isGradient })
    }

    @Test
    fun mediaPermissionRulesAcrossAndroidVersions() {
        // Android 11-12 (API 30-32)
        assertEquals(
            listOf("android.permission.READ_EXTERNAL_STORAGE"),
            GalleryLogic.requiredMediaPermissions(30)
        )
        assertTrue(GalleryLogic.hasAnyGalleryMediaAccess(30, setOf("android.permission.READ_EXTERNAL_STORAGE")))
        assertFalse(GalleryLogic.hasAnyGalleryMediaAccess(30, emptySet()))
        assertFalse(GalleryLogic.isPartialMediaAccessOnly(30, setOf("android.permission.READ_EXTERNAL_STORAGE")))

        // Android 13 (API 33)
        assertEquals(
            listOf("android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_IMAGES"),
            GalleryLogic.requiredMediaPermissions(33)
        )
        assertTrue(GalleryLogic.hasAnyGalleryMediaAccess(33, setOf("android.permission.READ_MEDIA_VIDEO")))
        assertTrue(GalleryLogic.hasAnyGalleryMediaAccess(33, setOf("android.permission.READ_MEDIA_IMAGES")))
        assertFalse(GalleryLogic.hasAnyGalleryMediaAccess(33, emptySet()))

        // Android 14-16 (API 34-36) partial & full access
        assertEquals(
            listOf(
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
            ),
            GalleryLogic.requiredMediaPermissions(36)
        )
        assertTrue(
            GalleryLogic.hasAnyGalleryMediaAccess(
                36,
                setOf("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
            )
        )
        assertTrue(
            GalleryLogic.isPartialMediaAccessOnly(
                36,
                setOf("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
            )
        )
        assertFalse(
            GalleryLogic.isPartialMediaAccessOnly(
                36,
                setOf(
                    "android.permission.READ_MEDIA_VIDEO",
                    "android.permission.READ_MEDIA_IMAGES",
                    "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
                )
            )
        )
    }

    @Test
    fun directStillPathClassificationAndColorDescriptorRoundTrip() {
        assertTrue(StillClipMediaDecoder.isColorPresetPath("/tmp/clip.fcolor"))
        assertFalse(StillClipMediaDecoder.isColorPresetPath("/tmp/clip.jpg"))
        assertTrue(StillClipMediaDecoder.isStaticImageFilePath("/tmp/photo.JPG"))
        assertTrue(StillClipMediaDecoder.isStaticImageFilePath("/tmp/photo.webp"))
        assertTrue(StillClipMediaDecoder.isDirectStillClipPath("/tmp/clip.fcolor"))
        assertTrue(StillClipMediaDecoder.isDirectStillClipPath("/tmp/photo.png"))
        assertFalse(StillClipMediaDecoder.isDirectStillClipPath("/tmp/video.mp4"))

        val solidFile = File.createTempFile("solid_", ".fcolor")
        val gradFile = File.createTempFile("grad_", ".fcolor")
        try {
            StillClipMediaDecoder.writeColorDescriptor(solidFile, 720, 1280, 0xFFE50914.toInt(), null)
            StillClipMediaDecoder.writeColorDescriptor(gradFile, 1080, 1920, 0xFF112233.toInt(), 0xFF445566.toInt())

            val solid = StillClipMediaDecoder.readColorDescriptor(solidFile.absolutePath)
            assertNotNull(solid)
            assertEquals(720, solid!!.width)
            assertEquals(1280, solid.height)
            assertEquals(0xFFE50914.toInt(), solid.primaryArgb)
            assertNull(solid.secondaryArgb)

            val grad = StillClipMediaDecoder.readColorDescriptor(gradFile.absolutePath)
            assertNotNull(grad)
            assertEquals(1080, grad!!.width)
            assertEquals(1920, grad.height)
            assertEquals(0xFF112233.toInt(), grad.primaryArgb)
            assertEquals(0xFF445566.toInt(), grad.secondaryArgb)
        } finally {
            solidFile.delete()
            gradFile.delete()
        }
    }
}
