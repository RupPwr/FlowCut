package com.flowcut.app.engine

import com.flowcut.app.model.Project
import com.flowcut.app.editor.EditorUndoHistory
import com.flowcut.app.editor.EditorUndoSnapshot
import com.flowcut.app.storage.ClipChromaKeyDraft
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.decodeFullDraft
import com.flowcut.app.storage.projectJson
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import com.flowcut.app.ui.ChromaKeySessionState
import com.flowcut.app.ui.ChromaKeyTargetType
import com.flowcut.app.ui.ToolbarOrderingSpec
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Comprehensive unit tests for the unified Chroma Key feature across both
 * Main Clip Layer and PIP Layer:
 * - Pure math conversions & 3x3 RGBA patch averaging
 * - ClipChromaKey effective activation thresholds
 * - RenderStateStore & ExportRenderState isolation and metadata copying
 * - ProjectStore JSON draft round-trip persistence
 * - EditorUndoHistory undo/redo snapshots
 * - ToolbarOrderingSpec ordering (Chroma Key immediately after Background; PIP Cutout only Chroma Key)
 * - ChromaKeySessionState transitions (open, sample color, reset, dismiss)
 */
class ChromaKeyAuditTest {

    @Before
    fun setUp() {
        RenderStateStore.resetAll()
    }

    @After
    fun tearDown() {
        RenderStateStore.resetAll()
    }

    @Test
    fun strengthPercentAndThresholdRoundTripAndClamp() {
        assertEquals(0.0f, ChromaKeyMath.strengthPercentToThreshold(-15), 1e-6f)
        assertEquals(0.0f, ChromaKeyMath.strengthPercentToThreshold(0), 1e-6f)
        assertEquals(ClipChromaKey.MAX_THRESHOLD, ChromaKeyMath.strengthPercentToThreshold(100), 1e-6f)
        assertEquals(ClipChromaKey.MAX_THRESHOLD, ChromaKeyMath.strengthPercentToThreshold(150), 1e-6f)

        for (pct in listOf(0, 1, 25, 45, 73, 100)) {
            val threshold = ChromaKeyMath.strengthPercentToThreshold(pct)
            assertEquals(pct, ChromaKeyMath.thresholdToStrengthPercent(threshold))
        }

        assertEquals(0, ChromaKeyMath.thresholdToStrengthPercent(Float.NaN))
        assertEquals(0, ChromaKeyMath.thresholdToStrengthPercent(Float.NEGATIVE_INFINITY))
        assertEquals(0, ChromaKeyMath.thresholdToStrengthPercent(-0.5f))
        assertEquals(100, ChromaKeyMath.thresholdToStrengthPercent(2.0f))
    }

    @Test
    fun shadowPercentAndBlendRoundTripAndClamp() {
        assertEquals(0.0f, ChromaKeyMath.shadowPercentToBlend(-10), 1e-6f)
        assertEquals(0.0f, ChromaKeyMath.shadowPercentToBlend(0), 1e-6f)
        assertEquals(ClipChromaKey.MAX_SHADOW, ChromaKeyMath.shadowPercentToBlend(100), 1e-6f)
        assertEquals(ClipChromaKey.MAX_SHADOW, ChromaKeyMath.shadowPercentToBlend(180), 1e-6f)

        for (pct in listOf(0, 15, 45, 73, 100)) {
            val blend = ChromaKeyMath.shadowPercentToBlend(pct)
            assertEquals(pct, ChromaKeyMath.blendToShadowPercent(blend))
        }

        assertEquals(0, ChromaKeyMath.blendToShadowPercent(Float.NaN))
        assertEquals(0, ChromaKeyMath.blendToShadowPercent(-1.0f))
        assertEquals(100, ChromaKeyMath.blendToShadowPercent(5.0f))
    }

    @Test
    fun clampSampleNormCoordHandlesBoundsAndNonFinite() {
        assertEquals(0.5f, ChromaKeyMath.clampSampleNormCoord(Float.NaN), 1e-6f)
        assertEquals(0.5f, ChromaKeyMath.clampSampleNormCoord(Float.POSITIVE_INFINITY), 1e-6f)
        assertEquals(0.0f, ChromaKeyMath.clampSampleNormCoord(-0.25f), 1e-6f)
        assertEquals(1.0f, ChromaKeyMath.clampSampleNormCoord(1.75f), 1e-6f)
        assertEquals(0.37f, ChromaKeyMath.clampSampleNormCoord(0.37f), 1e-6f)
    }

    @Test
    fun averageRgbaPatchToArgbAveragesUniformAndMixedPatches() {
        // Invalid inputs fall back to DEFAULT_KEY_COLOR_ARGB
        assertEquals(
            ClipChromaKey.DEFAULT_KEY_COLOR_ARGB,
            ChromaKeyMath.averageRgbaPatchToArgb(ByteArray(0), 0)
        )
        assertEquals(
            ClipChromaKey.DEFAULT_KEY_COLOR_ARGB,
            ChromaKeyMath.averageRgbaPatchToArgb(ByteArray(4), 9)
        )

        // 2 pixels: (200, 100, 50, 255) and (100, 200, 150, 128) -> opaque avg (150, 150, 100)
        val rgba = byteArrayOf(
            200.toByte(), 100.toByte(), 50.toByte(), 255.toByte(),
            100.toByte(), 200.toByte(), 150.toByte(), 128.toByte()
        )
        val avg = ChromaKeyMath.averageRgbaPatchToArgb(rgba, 2)
        val expected = (0xFF shl 24) or (150 shl 16) or (150 shl 8) or 100
        assertEquals(expected, avg)
    }

    @Test
    fun clipChromaKeyEffectivelyActiveBoundary() {
        assertFalse(ClipChromaKey.DEFAULT.isEffectivelyActive)
        assertFalse(ClipChromaKey(enabled = false, threshold = 0.5f, shadow = 0.2f).isEffectivelyActive)
        assertFalse(ClipChromaKey(enabled = true, threshold = 0.0f, shadow = 0.2f).isEffectivelyActive)
        assertFalse(ClipChromaKey(enabled = true, threshold = 0.0005f, shadow = 0.2f).isEffectivelyActive)
        assertTrue(ClipChromaKey(enabled = true, threshold = 0.20f, shadow = 0.10f).isEffectivelyActive)
    }

    @Test
    fun renderStateStoreAndExportStatePreserveChromaKeys() {
        val pinkKey = ClipChromaKey(
            enabled = true,
            colorArgb = 0xFFC55A6B.toInt(),
            threshold = ChromaKeyMath.strengthPercentToThreshold(45),
            shadow = ChromaKeyMath.shadowPercentToBlend(73)
        )
        RenderStateStore.setClipChromaKey("clip-1", pinkKey)
        assertEquals(pinkKey, RenderStateStore.getClipChromaKey("clip-1"))
        assertEquals(ClipChromaKey.DEFAULT, RenderStateStore.getClipChromaKey("missing"))

        // Copy sidecar metadata (used on clip split / duplicate)
        RenderStateStore.copyClipMetadata("clip-1", "clip-1-copy")
        assertEquals(pinkKey, RenderStateStore.getClipChromaKey("clip-1-copy"))

        // Export snapshot captures chroma keys defensively
        val exportFromStore = ExportRenderState.captureFromRenderStateStore()
        assertEquals(pinkKey, exportFromStore.getClipChromaKey("clip-1"))
        assertEquals(pinkKey, exportFromStore.getClipChromaKey("clip-1-copy"))

        // Removing metadata from live store does not mutate the captured export snapshot
        RenderStateStore.removeClipMetadata("clip-1")
        assertEquals(ClipChromaKey.DEFAULT, RenderStateStore.getClipChromaKey("clip-1"))
        assertEquals(pinkKey, exportFromStore.getClipChromaKey("clip-1"))

        // ExportRenderState.captureFromEditor preserves explicitly passed chromaKeys
        val explicitMap = mutableMapOf("clip-2" to pinkKey)
        val exportFromEditor = ExportRenderState.captureFromEditor(
            transforms = emptyMap(),
            colorAdjusts = emptyMap(),
            backgrounds = emptyMap(),
            liveFilterOverrides = emptyMap(),
            junctionTransitions = emptyMap(),
            volumes = emptyMap(),
            isMainTrackMuted = false,
            layerItems = emptyList(),
            chromaKeys = explicitMap
        )
        explicitMap.clear()
        assertEquals(pinkKey, exportFromEditor.getClipChromaKey("clip-2"))
    }

    @Test
    fun projectStoreJsonRoundTripPreservesClipChromaKeys() {
        val key = ClipChromaKey(
            enabled = true,
            colorArgb = 0xFF22AA44.toInt(),
            threshold = 0.36f,
            shadow = 0.292f
        )
        val draft = FullProjectDraft(
            draftId = "draft-chroma",
            title = "Chroma Test",
            clipChromaKeys = mapOf("clip-a" to key.toDraft())
        )

        val encoded = projectJson.encodeToString(draft)
        val decoded = decodeFullDraft(encoded)
        val restored = decoded.clipChromaKeys["clip-a"]
        assertNotNull(restored)
        assertEquals(key, restored!!.toDomain())

        // Domain conversion clamps out-of-range persisted values safely
        val clamped = ClipChromaKeyDraft(
            enabled = true,
            colorArgb = 0xFF112233.toInt(),
            threshold = 9.0f,
            shadow = -2.0f
        ).toDomain()
        assertEquals(ClipChromaKey.MAX_THRESHOLD, clamped.threshold, 1e-6f)
        assertEquals(0.0f, clamped.shadow, 1e-6f)
    }

    @Test
    fun undoHistoryPreservesChromaKeysAcrossUndoAndRedo() {
        val history = EditorUndoHistory()
        val beforeKey = ClipChromaKey.DEFAULT
        val afterKey = ClipChromaKey(
            enabled = true,
            colorArgb = 0xFFC55A6B.toInt(),
            threshold = ChromaKeyMath.strengthPercentToThreshold(45),
            shadow = ChromaKeyMath.shadowPercentToBlend(73)
        )

        val beforeSnap = EditorUndoSnapshot(
            project = Project(),
            chromaKeys = mapOf("clip-1" to beforeKey)
        )
        val afterSnap = EditorUndoSnapshot(
            project = Project(),
            chromaKeys = mapOf("clip-1" to afterKey)
        )

        history.push(beforeSnap)
        val undone = history.undo(afterSnap)
        assertNotNull(undone)
        assertEquals(beforeKey, undone!!.chromaKeys["clip-1"])

        val redone = history.redo(beforeSnap)
        assertNotNull(redone)
        assertEquals(afterKey, redone!!.chromaKeys["clip-1"])
    }

    @Test
    fun toolbarOrderingSpecMatchesCutoutAndMainClipRequirements() {
        // PIP Cutout menu must contain ONLY Chroma Key for now
        assertEquals(listOf("Chroma Key"), ToolbarOrderingSpec.PIP_CUTOUT_OPTIONS)

        // Main Clip toolbar must place Chroma Key immediately after Background
        val bgIdx = ToolbarOrderingSpec.MAIN_CLIP_OPTIONS.indexOf("Background")
        val chromaIdx = ToolbarOrderingSpec.MAIN_CLIP_OPTIONS.indexOf("Chroma Key")
        assertTrue("Background must exist in MAIN_CLIP_OPTIONS", bgIdx >= 0)
        assertEquals("Chroma Key must immediately follow Background", bgIdx + 1, chromaIdx)
    }

    @Test
    fun chromaKeySessionStateHandlesMainClipAndPipFlowsConsistently() {
        val session = ChromaKeySessionState()

        // 1. Main clip initial open (disabled) -> picking color auto-enables with default Strength/Shadow
        session.openForMainClip(index = 0, id = "clip-0", current = ClipChromaKey.DEFAULT)
        assertTrue(session.isVisible)
        assertEquals(ChromaKeyTargetType.MAIN_CLIP, session.targetType)
        assertFalse(session.chromaEnabled)
        assertEquals(0.0f, session.threshold, 1e-6f)

        val pickedPink = 0xFFC55A6B.toInt()
        session.applySampledColor(pickedPink)
        assertTrue(session.chromaEnabled)
        assertEquals(pickedPink, session.pickedColorArgb)
        assertEquals(
            ChromaKeyMath.INITIAL_PICK_STRENGTH_PERCENT,
            ChromaKeyMath.thresholdToStrengthPercent(session.threshold)
        )
        assertEquals(
            ChromaKeyMath.INITIAL_PICK_SHADOW_PERCENT,
            ChromaKeyMath.blendToShadowPercent(session.shadow)
        )

        // Reset clears active keying
        session.resetValues()
        assertFalse(session.chromaEnabled)
        assertEquals(0.0f, session.threshold, 1e-6f)
        assertEquals(0.0f, session.shadow, 1e-6f)

        session.dismiss()
        assertFalse(session.isVisible)

        // 2. PIP overlay open with existing active chroma preserves exact threshold & shadow
        val pipOverlay = OverlayItem(
            id = "pip-1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 10,
            startUs = 0L,
            endUs = 3_000_000L,
            chromaEnabled = true,
            chromaColorArgb = pickedPink,
            chromaThreshold = ChromaKeyMath.strengthPercentToThreshold(45),
            chromaBlend = ChromaKeyMath.shadowPercentToBlend(73)
        )
        session.openForPip(pipOverlay)
        assertTrue(session.isVisible)
        assertEquals(ChromaKeyTargetType.PIP_OVERLAY, session.targetType)
        assertEquals("pip-1", session.overlayId)
        assertTrue(session.chromaEnabled)
        assertEquals(45, ChromaKeyMath.thresholdToStrengthPercent(session.threshold))
        assertEquals(73, ChromaKeyMath.blendToShadowPercent(session.shadow))
    }
}
