package com.flowcut.app

import com.flowcut.app.editor.EditorUndoHistory
import com.flowcut.app.editor.EditorUndoSnapshot
import com.flowcut.app.engine.BlendMode
import com.flowcut.app.engine.ClipMask
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.engine.nativeengine.NativeExportPolicy
import com.flowcut.app.engine.nativeengine.NativeTimelineSnapshotMapper
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Project
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.decodeFullDraft
import com.flowcut.app.storage.projectJson
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FeatureBatch2BlendModesAndClipMaskTest {

    // -----------------------------------------------------------------------
    // 1. BlendMode & ClipMask Domain Contracts
    // -----------------------------------------------------------------------

    @Test
    fun blendModeEnum_coversAllEightCanonicalModesAndSafeFallback() {
        assertEquals(8, BlendMode.entries.size)
        val expected = listOf(
            0 to BlendMode.NORMAL,
            1 to BlendMode.MULTIPLY,
            2 to BlendMode.SCREEN,
            3 to BlendMode.OVERLAY,
            4 to BlendMode.ADD,
            5 to BlendMode.DARKEN,
            6 to BlendMode.LIGHTEN,
            7 to BlendMode.SOFT_LIGHT
        )
        for ((id, mode) in expected) {
            assertEquals(id, mode.id)
            assertEquals(mode, BlendMode.fromId(id))
            assertTrue(mode.label.isNotBlank())
        }
        assertEquals(BlendMode.NORMAL, BlendMode.fromId(-1))
        assertEquals(BlendMode.NORMAL, BlendMode.fromId(99))
    }

    @Test
    fun clipMask_sanitizesBoundsAndDetectsActiveState() {
        assertFalse(ClipMask.DEFAULT.isActive)
        // Out-of-range mask type safely falls back to TYPE_NONE (inactive)
        val invalidType = ClipMask(type = 99).sanitized()
        assertEquals(ClipMask.TYPE_NONE, invalidType.type)
        assertFalse(invalidType.isActive)

        val raw = ClipMask(
            type = ClipMask.TYPE_MIRROR,
            feather = 1.7f,
            invert = true,
            centerX = -0.3f,
            centerY = 2.0f,
            width = 0.001f,
            height = 5.0f,
            rotationDeg = Float.NaN,
            cornerRadius = -0.5f
        ).sanitized()
        assertEquals(ClipMask.TYPE_MIRROR, raw.type)
        assertTrue(raw.isActive)
        assertEquals(1.0f, raw.feather, 0.0001f)
        assertEquals(0.0f, raw.centerX, 0.0001f)
        assertEquals(1.0f, raw.centerY, 0.0001f)
        assertEquals(0.1f, raw.width, 0.0001f)
        assertEquals(2.0f, raw.height, 0.0001f)
        assertEquals(0.0f, raw.rotationDeg, 0.0001f)
        assertEquals(0.0f, raw.cornerRadius, 0.0001f)
    }

    // -----------------------------------------------------------------------
    // 2. Snapshot v6 Serialization, Round-Trip & Preview/Export 1:1 Parity
    // -----------------------------------------------------------------------

    @Test
    fun snapshotV6_roundTripsAllBlendModesAndMainClipMasks_withPreviewExportByteParity() {
        RenderStateStore.resetAll()
        try {
            val clip1 = Clip(
                id = "main_masked_1",
                path = "/storage/emulated/0/Movies/clip1.mp4",
                durationMs = 4000L,
                width = 1080,
                height = 1920,
                rotation = 0
            )
            val clip2 = Clip(
                id = "main_masked_2",
                path = "/storage/emulated/0/Movies/clip2.mp4",
                durationMs = 4000L,
                width = 1080,
                height = 1920,
                rotation = 0
            )
            val mainMask1 = ClipMask(
                type = ClipMask.TYPE_HEART,
                feather = 0.42f,
                invert = true,
                centerX = 0.45f,
                centerY = 0.55f,
                width = 0.9f,
                height = 0.8f,
                rotationDeg = 22.5f,
                cornerRadius = 0.3f
            )
            val mainMask2 = ClipMask(
                type = ClipMask.TYPE_LINEAR,
                feather = 0.85f,
                invert = false,
                centerX = 0.5f,
                centerY = 0.4f,
                width = 1.0f,
                height = 1.0f,
                rotationDeg = -35f,
                cornerRadius = 0.0f
            )
            RenderStateStore.setClipMask(clip1.id, mainMask1)
            RenderStateStore.setClipMask(clip2.id, mainMask2)

            // Create overlays covering Video PiP, Image, Sticker, and Text across all 8 blend modes
            val overlays = listOf(
                OverlayItem(
                    id = "pip_vid_1",
                    type = LayerType.VIDEO,
                    laneIndex = 0,
                    zIndex = 1,
                    startUs = 0L,
                    endUs = 4_000_000L,
                    mediaPath = "/storage/emulated/0/Movies/pip.mp4",
                    blendMode = BlendMode.SCREEN,
                    transform = ClipTransform(opacity = 0.78f),
                    maskType = ClipMask.TYPE_RECT,
                    maskFeather = 0.65f,
                    maskInvert = true,
                    maskCenterX = 0.48f,
                    maskCenterY = 0.52f,
                    maskWidth = 0.75f,
                    maskHeight = 0.60f,
                    maskRotationDeg = 15f,
                    maskCornerRadius = 0.35f
                ),
                OverlayItem(
                    id = "pip_img_1",
                    type = LayerType.IMAGE,
                    laneIndex = 1,
                    zIndex = 2,
                    startUs = 0L,
                    endUs = 4_000_000L,
                    mediaPath = "/storage/emulated/0/Pictures/logo.png",
                    blendMode = BlendMode.MULTIPLY,
                    transform = ClipTransform(opacity = 0.85f),
                    maskType = ClipMask.TYPE_CIRCLE,
                    maskFeather = 0.25f,
                    maskInvert = false,
                    maskCenterX = 0.52f,
                    maskCenterY = 0.48f,
                    maskWidth = 0.90f,
                    maskHeight = 0.90f,
                    maskRotationDeg = 0f,
                    maskCornerRadius = 0.15f
                ),
                OverlayItem(
                    id = "stk_1",
                    type = LayerType.STICKER,
                    laneIndex = 2,
                    zIndex = 3,
                    startUs = 0L,
                    endUs = 4_000_000L,
                    text = "🔥",
                    blendMode = BlendMode.ADD,
                    transform = ClipTransform(opacity = 0.92f)
                ),
                OverlayItem(
                    id = "txt_1",
                    type = LayerType.TEXT,
                    laneIndex = 3,
                    zIndex = 4,
                    startUs = 0L,
                    endUs = 4_000_000L,
                    text = "FLOWCUT",
                    blendMode = BlendMode.SOFT_LIGHT,
                    transform = ClipTransform(opacity = 0.88f)
                )
            )

            // Preview path
            val previewSnap = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 12L,
                clips = listOf(clip1, clip2),
                overlays = overlays,
                aspectRatio = 9f / 16f,
                clipMasks = RenderStateStore.clipMasks
            )

            // Export path
            val exportState = ExportRenderState.captureFromRenderStateStore()
            val exportSnap = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 12L,
                clips = listOf(clip1, clip2),
                overlays = overlays,
                aspectRatio = 9f / 16f,
                clipTransforms = exportState.clipTransforms,
                clipColorAdjusts = exportState.clipColorAdjusts,
                clipBackgrounds = exportState.clipBackgrounds,
                clipChromaKeys = exportState.clipChromaKeys,
                clipMasks = exportState.clipMasks,
                liveFilterOverrides = exportState.liveFilterOverrides,
                junctionTransitionTypes = exportState.junctionTransitionTypes,
                clipVolumes = exportState.clipVolumes,
                isMainTrackMuted = exportState.isMainTrackMuted,
                clipAnimations = exportState.clipAnimations,
                clipKeyframes = exportState.clipKeyframes
            )

            val (previewBuf, previewSize) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(previewSnap)
            val (exportBuf, exportSize) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(exportSnap)
            assertEquals(previewSize, exportSize)

            val previewBytes = ByteArray(previewSize).also { previewBuf.get(it) }
            val exportBytes = ByteArray(exportSize).also { exportBuf.get(it) }
            assertArrayEquals("Preview and Export Snapshot v6 bytes must match 1:1", previewBytes, exportBytes)

            // Round-trip deserialize v6 and verify all fields
            val decoded = NativeTimelineSnapshotMapper.deserializeFromBuffer(
                ByteBuffer.wrap(previewBytes).order(ByteOrder.LITTLE_ENDIAN)
            )
            assertNotNull(decoded)
            decoded!!
            assertEquals(2, decoded.mainClips.size)
            val m1 = decoded.mainClips[0].mask
            assertEquals(ClipMask.TYPE_HEART, m1.type)
            assertEquals(0.42f, m1.feather, 0.0001f)
            assertTrue(m1.invert)
            assertEquals(0.45f, m1.centerX, 0.0001f)
            assertEquals(0.55f, m1.centerY, 0.0001f)
            assertEquals(0.9f, m1.width, 0.0001f)
            assertEquals(0.8f, m1.height, 0.0001f)
            assertEquals(22.5f, m1.rotationDeg, 0.0001f)
            assertEquals(0.3f, m1.cornerRadius, 0.0001f)

            assertEquals(1, decoded.overlayClips.size)
            val pipVid = decoded.overlayClips[0]
            assertEquals(BlendMode.SCREEN.id, pipVid.blendMode)
            assertEquals(ClipMask.TYPE_RECT, pipVid.mask.type)
            assertEquals(0.65f, pipVid.mask.feather, 0.0001f)
            assertTrue(pipVid.mask.invert)
            assertEquals(0.35f, pipVid.mask.cornerRadius, 0.0001f)

            assertEquals(3, decoded.graphicOverlays.size)
            assertEquals(BlendMode.MULTIPLY.id, decoded.graphicOverlays[0].blendMode)
            assertEquals(BlendMode.ADD.id, decoded.graphicOverlays[1].blendMode)
            assertEquals(BlendMode.SOFT_LIGHT.id, decoded.graphicOverlays[2].blendMode)
            assertEquals(ClipMask.TYPE_CIRCLE, decoded.graphicOverlays[0].mask.type)
            assertEquals(0.25f, decoded.graphicOverlays[0].mask.feather, 0.0001f)

            // Verify every single BlendMode (0..7) round-trips cleanly
            for (mode in BlendMode.entries) {
                val singleSnap = NativeTimelineSnapshotMapper.buildSnapshot(
                    version = 100L + mode.id,
                    clips = listOf(clip1),
                    overlays = listOf(overlays[3].copy(id = "txt_${mode.id}", blendMode = mode)),
                    aspectRatio = 9f / 16f
                )
                val (buf, size) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(singleSnap)
                val bytes = ByteArray(size).also { buf.get(it) }
                val rt = NativeTimelineSnapshotMapper.deserializeFromBuffer(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
                assertNotNull(rt)
                assertEquals(mode.id, rt!!.graphicOverlays.first().blendMode)
            }
        } finally {
            RenderStateStore.resetAll()
        }
    }

    @Test
    fun overlayContentHash_isInvariantToBlendModeAndMaskChanges() {
        val base = OverlayItem(
            id = "txt_hash_test",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 1,
            startUs = 0L,
            endUs = 3_000_000L,
            text = "Hello Blend",
            blendMode = BlendMode.NORMAL,
            maskType = 0,
            maskFeather = 0.0f
        )
        val mutated = base.copy(
            blendMode = BlendMode.OVERLAY,
            maskType = ClipMask.TYPE_STAR,
            maskFeather = 0.7f,
            maskInvert = true,
            maskCenterX = 0.3f,
            maskRotationDeg = 45f
        )
        assertEquals(
            "Changing GPU-only blendMode/mask must NOT re-rasterize bitmap textures",
            NativeTimelineSnapshotMapper.computeOverlayContentHash(base),
            NativeTimelineSnapshotMapper.computeOverlayContentHash(mutated)
        )
    }

    // -----------------------------------------------------------------------
    // 3. Direct Single-Pass Fast Path Bypass & Metadata Lifecycle
    // -----------------------------------------------------------------------

    @Test
    fun directSinglePassPolicy_bypassesWhenMainClipHasMask_andStaysEnabledWhenUnmasked() {
        assertTrue(
            NativeExportPolicy.canUseDirectSinglePass(
                targetFbo = 0,
                hasActiveTransition = false,
                colorAdjustNeutral = true,
                chromaKeyEnabled = false,
                backgroundMode = 0,
                clipFilterPresetId = 0,
                clipFilterIntensity = 0f,
                clipEffectPresetId = 0,
                clipEffectIntensity = 0f,
                hasActiveOverlayEffect = false,
                hasActiveVideoOverlay = false,
                hasActiveGraphicOverlay = false,
                hasMainClipMask = false
            )
        )
        assertFalse(
            "Masked main clip must bypass direct single-pass to composite over canvas background",
            NativeExportPolicy.canUseDirectSinglePass(
                targetFbo = 0,
                hasActiveTransition = false,
                colorAdjustNeutral = true,
                chromaKeyEnabled = false,
                backgroundMode = 0,
                clipFilterPresetId = 0,
                clipFilterIntensity = 0f,
                clipEffectPresetId = 0,
                clipEffectIntensity = 0f,
                hasActiveOverlayEffect = false,
                hasActiveVideoOverlay = false,
                hasActiveGraphicOverlay = false,
                hasMainClipMask = true
            )
        )
    }

    @Test
    fun renderStateStore_andUndoHistory_preserveClipMasksAcrossCopyRemoveAndUndoRedo() {
        RenderStateStore.resetAll()
        try {
            val mask = ClipMask(
                type = ClipMask.TYPE_STAR,
                feather = 0.55f,
                invert = true,
                centerX = 0.4f,
                centerY = 0.6f,
                width = 0.9f,
                height = 0.7f,
                rotationDeg = 30f
            )
            RenderStateStore.setClipMask("c1", mask)
            assertEquals(mask, RenderStateStore.getClipMask("c1"))

            // Copy metadata (used by split / duplicate / freeze)
            RenderStateStore.copyClipMetadata("c1", "c1_copy")
            assertEquals(mask, RenderStateStore.getClipMask("c1_copy"))

            // Remove metadata cleans up cleanly
            RenderStateStore.removeClipMetadata("c1_copy")
            assertEquals(ClipMask.DEFAULT, RenderStateStore.getClipMask("c1_copy"))

            // Undo/Redo preservation
            val project = Project(
                clips = listOf(Clip(id = "c1", path = "/tmp/a.mp4", durationMs = 3000L, width = 1080, height = 1920, rotation = 0))
            )
            val history = EditorUndoHistory(maxCapacity = 10)
            val snapBefore = EditorUndoSnapshot(project = project, masks = emptyMap())
            val snapAfter = EditorUndoSnapshot(project = project, masks = mapOf("c1" to mask))
            history.push(snapBefore)
            val undone = history.undo(current = snapAfter)
            assertNotNull(undone)
            assertTrue(undone!!.masks.isEmpty())

            val redone = history.redo(current = undone)
            assertNotNull(redone)
            assertEquals(mask, redone!!.masks["c1"])
        } finally {
            RenderStateStore.resetAll()
        }
    }

    // -----------------------------------------------------------------------
    // 4. ProjectStore Persistence & 100% Legacy Draft Backward Compatibility
    // -----------------------------------------------------------------------

    @Test
    fun projectStore_roundTripsBlendModesAndClipMasks_andDecodesLegacyDraftsCleanly() {
        val clip = Clip(id = "c_mask", path = "/tmp/a.mp4", durationMs = 5000L, width = 1080, height = 1920, rotation = 0)
        val clipMask = ClipMask(
            type = ClipMask.TYPE_MIRROR,
            feather = 0.60f,
            invert = true,
            centerX = 0.45f,
            centerY = 0.52f,
            width = 0.85f,
            height = 0.75f,
            rotationDeg = 12f,
            cornerRadius = 0.2f
        )
        val overlay = OverlayItem(
            id = "ov_blend_1",
            type = LayerType.IMAGE,
            laneIndex = 0,
            zIndex = 2,
            startUs = 0L,
            endUs = 4_000_000L,
            mediaPath = "/tmp/logo.png",
            blendMode = BlendMode.DARKEN,
            maskType = ClipMask.TYPE_CIRCLE,
            maskFeather = 0.35f,
            maskInvert = true,
            maskCenterX = 0.42f,
            maskCenterY = 0.58f,
            maskWidth = 0.70f,
            maskHeight = 0.70f,
            maskRotationDeg = -18f,
            maskCornerRadius = 0.10f
        )

        val draft = FullProjectDraft(
            draftId = "draft_batch2",
            title = "Batch 2 Test",
            project = Project(clips = listOf(clip)),
            layerItems = listOf(overlay.toDraft()),
            clipMasks = mapOf(clip.id to clipMask.toDraft())
        )
        val encoded = projectJson.encodeToString(draft)
        val decoded = decodeFullDraft(encoded)

        assertEquals(clipMask, decoded.clipMasks[clip.id]?.toDomain())
        val decodedOverlay = decoded.layerItems.first().toDomain()
        assertEquals(BlendMode.DARKEN, decodedOverlay.blendMode)
        assertEquals(ClipMask.TYPE_CIRCLE, decodedOverlay.maskType)
        assertEquals(0.35f, decodedOverlay.maskFeather, 0.0001f)
        assertTrue(decodedOverlay.maskInvert)
        assertEquals(0.42f, decodedOverlay.maskCenterX, 0.0001f)
        assertEquals(-18f, decodedOverlay.maskRotationDeg, 0.0001f)

        // Legacy draft without clipMasks, blendMode, or maskCenterX..maskCornerRadius
        val legacyJson = """
            {
              "version": 2,
              "draftId": "legacy_pre_batch2",
              "title": "Legacy Draft",
              "updatedAtMs": 1700000000000,
              "project": {
                "schemaVersion": 1,
                "clips": [
                  {
                    "id": "legacy_c1",
                    "path": "/storage/emulated/0/DCIM/old.mp4",
                    "durationMs": 4000,
                    "width": 1080,
                    "height": 1920,
                    "rotation": 0
                  }
                ],
                "transitions": []
              },
              "layerItems": [
                {
                  "id": "legacy_txt",
                  "type": "TEXT",
                  "laneIndex": 0,
                  "zIndex": 1,
                  "startUs": 0,
                  "endUs": 3000000,
                  "text": "Old Text",
                  "maskType": 1,
                  "maskFeather": 0.1
                }
              ],
              "aspectRatioModeName": "RATIO_9_16"
            }
        """.trimIndent()

        val legacyDecoded = decodeFullDraft(legacyJson)
        assertTrue(legacyDecoded.clipMasks.isEmpty())
        val legacyOv = legacyDecoded.layerItems.first().toDomain()
        assertEquals(BlendMode.NORMAL, legacyOv.blendMode)
        assertEquals(1, legacyOv.maskType)
        assertEquals(0.1f, legacyOv.maskFeather, 0.0001f)
        assertEquals(0.5f, legacyOv.maskCenterX, 0.0001f)
        assertEquals(1.0f, legacyOv.maskWidth, 0.0001f)
        assertEquals(0.15f, legacyOv.maskCornerRadius, 0.0001f)
    }

    // -----------------------------------------------------------------------
    // 5. Snapshot Binary Backward Compatibility (v5 buffer decodes cleanly)
    // -----------------------------------------------------------------------

    @Test
    fun snapshotDeserializer_decodesLegacyV5BinaryBufferCleanly() {
        // Construct a valid minimal v5 binary snapshot (0 overlays, 0 main clips, 0 audio, 0 transitions)
        // matching the exact header layout of WIRE_FORMAT_VERSION_V5 = 5.
        val buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(NativeTimelineSnapshotMapper.WIRE_MAGIC)
        buf.putInt(NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V5)
        buf.putLong(55L)        // version
        buf.putLong(5_000_000L) // totalDurationUs
        buf.putInt(1080)        // canvasWidth
        buf.putInt(1920)        // canvasHeight
        buf.putFloat(30f)       // canvasFps
        buf.putInt(0)           // mainClipCount
        buf.putInt(0)           // overlayClipCount
        buf.putInt(0)           // audioItemCount
        buf.putInt(0)           // transitionCount
        buf.putInt(0)           // overlayEffectCount
        buf.putInt(0)           // graphicOverlayCount
        buf.flip()

        val decoded = NativeTimelineSnapshotMapper.deserializeFromBuffer(buf)
        assertNotNull("Legacy v5 snapshot must still decode cleanly alongside v6", decoded)
        assertEquals(55L, decoded!!.version)
        assertEquals(5_000_000L, decoded.totalDurationUs)
        assertEquals(1080, decoded.canvasWidth)
        assertEquals(1920, decoded.canvasHeight)
    }
}
