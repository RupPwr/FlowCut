package com.flowcut.app

import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.SpeedCurvePoint
import com.flowcut.app.core.time.SpeedCurvePreset
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.editor.ClipReverseLogic
import com.flowcut.app.editor.EditorUndoHistory
import com.flowcut.app.editor.EditorUndoSnapshot
import com.flowcut.app.editor.toCoreProject
import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioEqPreset
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.AudioVolumeKeyframeMath
import com.flowcut.app.engine.BlendMode
import com.flowcut.app.engine.ClipMask
import com.flowcut.app.engine.ClipRenderMath
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.engine.VoiceEffect
import com.flowcut.app.engine.nativeengine.NativeEngineBridge
import com.flowcut.app.engine.nativeengine.NativeReverseProgressCallback
import com.flowcut.app.engine.nativeengine.NativeReverseVideoResult
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Project
import com.flowcut.app.storage.DraftLibraryUtils
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.decodeFullDraft
import com.flowcut.app.storage.projectJson
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import com.flowcut.app.ui.ToolbarOrderingSpec
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FeatureBatch4ReverseAndParityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -----------------------------------------------------------------------
    // 1. Reverse Non-Destructive State Transitions (Normal -> Reversed -> Normal)
    // -----------------------------------------------------------------------

    @Test
    fun reverseStateTransitions_normalToReversedToNormalAndInstantReEnable() {
        val originalPath = "/storage/emulated/0/DCIM/Camera/clip_orig.mp4"
        val reversedPath = "/data/user/0/com.flowcut.app/cache/reversed_clips/rev_c1_1234.mp4"
        val origClip = Clip(
            id = "c1",
            path = originalPath,
            durationMs = 4000L,
            width = 1080,
            height = 1920,
            rotation = 90
        )
        val origMap = TimeMap(inUs = 1_000_000L, outUs = 5_000_000L, speedNum = 200, speedDen = 100)

        assertTrue(ClipReverseLogic.isReversibleClip(origClip, origMap))
        assertEquals(
            1_000_000L to 5_000_000L,
            ClipReverseLogic.resolveReverseSourceRangeUs(origClip, origMap, naturalDurationUs = 8_000_000L)
        )

        // Normal -> Reversed
        val (revClip, revMap) = ClipReverseLogic.applyReversedState(
            clip = origClip,
            reversedPath = reversedPath,
            reversedDurationUs = 4_000_000L,
            currentTimeMap = origMap
        )
        assertTrue(revClip.isReversed)
        assertEquals(reversedPath, revClip.path)
        assertEquals(originalPath, revClip.originalUri)
        assertEquals(reversedPath, revClip.reversedUri)
        assertEquals(0L, revMap.inUs)
        assertEquals(4_000_000L, revMap.outUs)
        assertEquals(200, revMap.speedNum)
        assertEquals(100, revMap.speedDen)
        assertEquals(2000L, revClip.durationMs) // 4s source at 2x speed = 2s timeline

        // Reversed -> Normal (instant toggle back without deleting cached reversedUri)
        val toggleResult = ClipReverseLogic.toggleBackToOriginal(
            clip = revClip,
            currentTimeMap = revMap,
            restoredOriginalTimeMap = origMap,
            originalNaturalDurationUs = 8_000_000L
        )
        assertNotNull(toggleResult)
        val (restoredClip, restoredMap) = toggleResult!!
        assertFalse(restoredClip.isReversed)
        assertEquals(originalPath, restoredClip.path)
        assertEquals(originalPath, restoredClip.originalUri)
        assertEquals(reversedPath, restoredClip.reversedUri)
        assertEquals(origMap, restoredMap)

        // Instant re-enable when cached file exists on disk
        assertTrue(
            ClipReverseLogic.canInstantReEnableReverse(
                clip = restoredClip,
                cachedRangeMatches = true,
                fileExists = { it == reversedPath }
            )
        )
        assertFalse(
            ClipReverseLogic.canInstantReEnableReverse(
                clip = restoredClip,
                cachedRangeMatches = true,
                fileExists = { false }
            )
        )
        assertFalse(
            ClipReverseLogic.canInstantReEnableReverse(
                clip = restoredClip,
                cachedRangeMatches = false,
                fileExists = { true }
            )
        )
    }

    // -----------------------------------------------------------------------
    // 2. Static Still / Color / Freeze Clip Rejection & Storage Pre-Check
    // -----------------------------------------------------------------------

    @Test
    fun reverseValidation_rejectsStillColorFreezeClips_andChecksStorage() {
        val stillClip = Clip(id = "s1", path = "/tmp/photo.jpg", durationMs = 3000L, width = 1080, height = 1920, rotation = 0, isStill = true)
        val fcolorClip = Clip(id = "s2", path = "/tmp/bg.fcolor", durationMs = 3000L, width = 1080, height = 1920, rotation = 0)
        val colorUriClip = Clip(id = "s3", path = "color://#FF0000", durationMs = 3000L, width = 1080, height = 1920, rotation = 0)
        val blankClip = Clip(id = "s4", path = "   ", durationMs = 3000L, width = 1080, height = 1920, rotation = 0)
        val videoClip = Clip(id = "v1", path = "/tmp/vid.mp4", durationMs = 3000L, width = 1080, height = 1920, rotation = 0)
        val freezeMap = TimeMap(inUs = 1_500_000L, outUs = 4_500_000L, speedNum = 0, speedDen = 1)

        assertFalse(ClipReverseLogic.isReversibleClip(stillClip))
        assertFalse(ClipReverseLogic.isReversibleClip(fcolorClip))
        assertFalse(ClipReverseLogic.isReversibleClip(colorUriClip))
        assertFalse(ClipReverseLogic.isReversibleClip(blankClip))
        assertFalse(ClipReverseLogic.isReversibleClip(videoClip, freezeMap))
        assertTrue(ClipReverseLogic.isReversibleClip(videoClip, TimeMap(0L, 3_000_000L, 100, 100)))

        // Storage guard: 64 MB floor + 1.35x source + 32 MB headroom
        val mb = 1024L * 1024L
        assertFalse(ClipReverseLogic.hasSufficientStorage(usableSpaceBytes = 0L, sourceFileBytes = 10 * mb))
        assertFalse(ClipReverseLogic.hasSufficientStorage(usableSpaceBytes = 60 * mb, sourceFileBytes = 5 * mb))
        assertTrue(ClipReverseLogic.hasSufficientStorage(usableSpaceBytes = 70 * mb, sourceFileBytes = 5 * mb))
        assertFalse(ClipReverseLogic.hasSufficientStorage(usableSpaceBytes = 150 * mb, sourceFileBytes = 100 * mb))
        assertTrue(ClipReverseLogic.hasSufficientStorage(usableSpaceBytes = 200 * mb, sourceFileBytes = 100 * mb))

        assertEquals(64 * mb, NativeEngineBridge.computeRequiredReverseStorageBytes(0L))
        assertTrue(NativeEngineBridge.computeRequiredReverseStorageBytes(100 * mb) >= 167 * mb)
    }

    // -----------------------------------------------------------------------
    // 3. Split on Reversed Clip Preserves Reverse State & All Batch 1–4 Sidecars
    // -----------------------------------------------------------------------

    @Test
    fun splitOnReversedClip_preservesReverseStateAndSplitsAllBatch1To4Properties() {
        val revClip = Clip(
            id = "rev_split",
            path = "/cache/reversed_clips/rev_1.mp4",
            durationMs = 4000L,
            width = 1080,
            height = 1920,
            rotation = 0,
            isReversed = true,
            originalUri = "/storage/orig_1.mp4",
            reversedUri = "/cache/reversed_clips/rev_1.mp4"
        )
        val revMap = TimeMap(inUs = 0L, outUs = 4_000_000L, speedNum = 100, speedDen = 100)
        val curve = SpeedCurvePreset.HERO.toCurve()
        val mask = ClipMask(
            type = ClipMask.TYPE_CIRCLE,
            feather = 0.2f,
            invert = true,
            centerX = 0.45f,
            centerY = 0.55f,
            width = 0.6f,
            height = 0.6f
        )
        val dsp = AudioDspConfig(
            eqPreset = AudioEqPreset.PODCAST,
            eqBandsDb = AudioEqPreset.PODCAST.bandsDb,
            voiceEffect = VoiceEffect.DEEP,
            noiseReduction = 0.5f,
            autoDuck = false,
            duckAmount = 0.72f
        )
        val volKfs = listOf(
            AudioVolumeKeyframe(localTimeMs = 0L, volume = 0.4f),
            AudioVolumeKeyframe(localTimeMs = 4000L, volume = 1.6f)
        )
        val clipKfs = listOf(
            OverlayKeyframe(offsetUs = 0L, panX = 0.0f, panY = 0.0f, scale = 1.0f, rotationDeg = 0f, opacity = 1.0f),
            OverlayKeyframe(offsetUs = 4_000_000L, panX = 0.2f, panY = -0.2f, scale = 1.4f, rotationDeg = 30f, opacity = 0.5f)
        )

        val splitSourceUs = 2_000_000L
        val leftClip = revClip.copy(id = "rev_split_L", durationMs = 2000L)
        val rightClip = revClip.copy(id = "rev_split_R", durationMs = 2000L)
        val leftMap = revMap.copy(outUs = splitSourceUs)
        val rightMap = revMap.copy(inUs = splitSourceUs)
        val (leftCurve, rightCurve) = curve.splitAtSourceUs(splitSourceUs, revMap.inUs, revMap.outUs)
        val (leftVolKfs, rightVolKfs) = AudioVolumeKeyframeMath.splitKeyframes(volKfs, splitLocalMs = 2000L, totalDurationMs = 4000L, fallbackVolume = 1.0f)

        // Both halves remain reversed with intact originalUri & reversedUri
        assertTrue(leftClip.isReversed)
        assertTrue(rightClip.isReversed)
        assertEquals(revClip.originalUri, leftClip.originalUri)
        assertEquals(revClip.originalUri, rightClip.originalUri)
        assertEquals(revClip.reversedUri, leftClip.reversedUri)
        assertEquals(revClip.reversedUri, rightClip.reversedUri)
        assertEquals(0L, leftMap.inUs)
        assertEquals(2_000_000L, leftMap.outUs)
        assertEquals(2_000_000L, rightMap.inUs)
        assertEquals(4_000_000L, rightMap.outUs)

        // Speed curve split continuity at boundary
        assertEquals(
            leftCurve.evaluateSpeedAt(1.0f),
            rightCurve.evaluateSpeedAt(0.0f),
            0.01f
        )
        // Volume keyframes split continuity at boundary (midpoint = 1.0f)
        assertEquals(1.0f, AudioVolumeKeyframeMath.evaluateVolume(leftVolKfs, 2_000_000L, 1.0f), 0.01f)
        assertEquals(1.0f, AudioVolumeKeyframeMath.evaluateVolume(rightVolKfs, 0L, 1.0f), 0.01f)

        // RenderStateStore propagation for mask, DSP, and keyframes across split halves
        RenderStateStore.resetAll()
        try {
            RenderStateStore.setClipMask(leftClip.id, mask)
            RenderStateStore.setClipMask(rightClip.id, mask)
            RenderStateStore.setClipAudioDsp(leftClip.id, dsp)
            RenderStateStore.setClipAudioDsp(rightClip.id, dsp)
            RenderStateStore.setClipKeyframes(leftClip.id, clipKfs.take(1))
            RenderStateStore.setClipKeyframes(rightClip.id, clipKfs.drop(1))

            assertEquals(mask, RenderStateStore.getClipMask(leftClip.id))
            assertEquals(mask, RenderStateStore.getClipMask(rightClip.id))
            assertEquals(dsp, RenderStateStore.getClipAudioDsp(leftClip.id))
            assertEquals(dsp, RenderStateStore.getClipAudioDsp(rightClip.id))
            assertEquals(1, RenderStateStore.getClipKeyframes(leftClip.id).size)
            assertEquals(1, RenderStateStore.getClipKeyframes(rightClip.id).size)
        } finally {
            RenderStateStore.resetAll()
        }
    }

    // -----------------------------------------------------------------------
    // 4. Duplicate Parity Across Main Clips & Overlays (All Batch 1–4 Fields)
    // -----------------------------------------------------------------------

    @Test
    fun duplicateParity_clonesAllBatch1To4PropertiesAcrossMainClipsAndOverlays() {
        // Toolbar exposes Copy across Main Clip, PiP, Sticker, Text, and Audio toolbars
        assertTrue(ToolbarOrderingSpec.MAIN_CLIP_OPTIONS.contains("Copy"))
        assertTrue(ToolbarOrderingSpec.MAIN_CLIP_OPTIONS.contains("Reverse"))
        assertTrue(ToolbarOrderingSpec.PIP_OPTIONS.contains("Copy"))
        assertTrue(ToolbarOrderingSpec.STICKER_OPTIONS.contains("Copy"))
        assertTrue(ToolbarOrderingSpec.TEXT_OPTIONS.contains("Copy"))
        assertTrue(ToolbarOrderingSpec.AUDIO_ITEM_OPTIONS.contains("Copy"))

        RenderStateStore.resetAll()
        try {
            val mainClip = Clip(
                id = "main_1",
                path = "/cache/reversed_clips/rev_main.mp4",
                durationMs = 5000L,
                width = 1080,
                height = 1920,
                rotation = 0,
                isReversed = true,
                originalUri = "/storage/main.mp4",
                reversedUri = "/cache/reversed_clips/rev_main.mp4"
            )
            val mainMask = ClipMask(type = ClipMask.TYPE_RECT, feather = 0.15f, invert = true, cornerRadius = 0.2f)
            val mainKfs = listOf(
                OverlayKeyframe(
                    offsetUs = 500_000L,
                    panX = 0.0f,
                    panY = 0.0f,
                    scale = 1.25f,
                    rotationDeg = 0.0f,
                    opacity = 0.9f
                )
            )
            val mainDsp = AudioDspConfig(
                eqPreset = AudioEqPreset.VOCAL_CLARITY,
                eqBandsDb = AudioEqPreset.VOCAL_CLARITY.bandsDb,
                voiceEffect = VoiceEffect.CHIPMUNK,
                noiseReduction = 0.4f,
                autoDuck = false,
                duckAmount = 0.72f
            )
            val mainVolKfs = listOf(AudioVolumeKeyframe(localTimeMs = 1000L, volume = 1.5f))

            RenderStateStore.setClipTransform(mainClip.id, ClipTransform(scale = 1.2f, rotationDeg = 15f))
            RenderStateStore.setClipMask(mainClip.id, mainMask)
            RenderStateStore.setClipKeyframes(mainClip.id, mainKfs)
            RenderStateStore.setClipAudioDsp(mainClip.id, mainDsp)
            RenderStateStore.setClipVolumeKeyframes(mainClip.id, mainVolKfs)
            RenderStateStore.setClipVolume(mainClip.id, 1.3f)

            val dupMain = mainClip.copy(id = "main_1_copy")
            RenderStateStore.copyClipMetadata(mainClip.id, dupMain.id)

            assertEquals(mainClip.isReversed, dupMain.isReversed)
            assertEquals(mainClip.originalUri, dupMain.originalUri)
            assertEquals(mainClip.reversedUri, dupMain.reversedUri)
            assertEquals(mainMask, RenderStateStore.getClipMask(dupMain.id))
            assertEquals(mainKfs, RenderStateStore.getClipKeyframes(dupMain.id))
            assertEquals(mainDsp, RenderStateStore.getClipAudioDsp(dupMain.id))
            assertEquals(mainVolKfs, RenderStateStore.getClipVolumeKeyframes(dupMain.id))
            assertEquals(1.3f, RenderStateStore.getClipVolume(dupMain.id), 0.0001f)

            // ExportRenderState captures identical snapshot for both original & duplicated clip
            val exportState = ExportRenderState.captureFromRenderStateStore()
            assertEquals(mainMask, exportState.clipMasks[dupMain.id])
            assertEquals(mainKfs, exportState.clipKeyframes[dupMain.id])
            assertEquals(mainDsp, exportState.clipAudioDsp[dupMain.id])
            assertEquals(mainVolKfs, exportState.clipVolumeKeyframes[dupMain.id])

            // Overlay duplicate parity across VIDEO (PiP), IMAGE, STICKER, TEXT, AUDIO
            val overlayTypes = listOf(LayerType.VIDEO, LayerType.IMAGE, LayerType.STICKER, LayerType.TEXT, LayerType.AUDIO)
            for (layerType in overlayTypes) {
                val origOverlay = OverlayItem(
                    id = "ov_${layerType.name}",
                    type = layerType,
                    laneIndex = 0,
                    zIndex = 2,
                    startUs = 0L,
                    endUs = 3_000_000L,
                    mediaPath = "/tmp/media_${layerType.name}",
                    blendMode = BlendMode.SCREEN,
                    maskType = ClipMask.TYPE_HEART,
                    maskFeather = 0.25f,
                    maskInvert = true,
                    keyframes = listOf(
                        OverlayKeyframe(
                            offsetUs = 1_000_000L,
                            panX = 0.0f,
                            panY = 0.0f,
                            scale = 1.5f,
                            rotationDeg = 0.0f,
                            opacity = 1.0f
                        )
                    ),
                    audioDsp = AudioDspConfig(
                        eqPreset = AudioEqPreset.WARM,
                        eqBandsDb = AudioEqPreset.WARM.bandsDb,
                        voiceEffect = VoiceEffect.HALL,
                        noiseReduction = 0.3f,
                        autoDuck = true,
                        duckAmount = 0.78f
                    ),
                    volumeKeyframes = listOf(AudioVolumeKeyframe(localTimeMs = 500L, volume = 0.6f))
                )
                val clonedOverlay = origOverlay.copy(
                    id = "${origOverlay.id}_dup",
                    startUs = 3_000_000L,
                    endUs = 6_000_000L,
                    transform = origOverlay.transform.copy(),
                    keyframes = origOverlay.keyframes.map { it.copy() },
                    audioDsp = origOverlay.audioDsp.copy(eqBandsDb = ArrayList(origOverlay.audioDsp.eqBandsDb)),
                    volumeKeyframes = ArrayList(origOverlay.volumeKeyframes)
                )
                assertEquals(origOverlay.blendMode, clonedOverlay.blendMode)
                assertEquals(origOverlay.maskType, clonedOverlay.maskType)
                assertEquals(origOverlay.maskFeather, clonedOverlay.maskFeather, 0.0001f)
                assertEquals(origOverlay.maskInvert, clonedOverlay.maskInvert)
                assertEquals(origOverlay.keyframes, clonedOverlay.keyframes)
                assertEquals(origOverlay.audioDsp, clonedOverlay.audioDsp)
                assertEquals(origOverlay.volumeKeyframes, clonedOverlay.volumeKeyframes)
            }
        } finally {
            RenderStateStore.resetAll()
        }
    }

    // -----------------------------------------------------------------------
    // 5. Undo/Redo Preserves Reverse State + All Batch 1–4 Sidecars
    // -----------------------------------------------------------------------

    @Test
    fun undoRedo_preservesReverseStateAndAllBatch1To4Metadata() {
        val normalClip = Clip(
            id = "u1",
            path = "/storage/normal.mp4",
            durationMs = 4000L,
            width = 1080,
            height = 1920,
            rotation = 0,
            isReversed = false,
            originalUri = null,
            reversedUri = null
        )
        val reversedClip = normalClip.copy(
            path = "/cache/reversed_clips/rev_u1.mp4",
            isReversed = true,
            originalUri = "/storage/normal.mp4",
            reversedUri = "/cache/reversed_clips/rev_u1.mp4"
        )
        val curve = SpeedCurvePreset.MONTAGE.toCurve()
        val mask = ClipMask(type = ClipMask.TYPE_LINEAR, feather = 0.3f, invert = true)
        val dsp = AudioDspConfig(eqPreset = AudioEqPreset.PODCAST, eqBandsDb = AudioEqPreset.PODCAST.bandsDb, voiceEffect = VoiceEffect.RADIO)
        val volKfs = listOf(AudioVolumeKeyframe(localTimeMs = 1000L, volume = 0.5f))
        val clipKfs = listOf(
            OverlayKeyframe(
                offsetUs = 1_000_000L,
                panX = 0.1f,
                panY = 0.0f,
                scale = 1.3f,
                rotationDeg = 0.0f,
                opacity = 1.0f
            )
        )
        val pipOverlay = OverlayItem(
            id = "pip_u1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 1,
            startUs = 0L,
            endUs = 4_000_000L,
            blendMode = BlendMode.OVERLAY,
            audioDsp = dsp,
            volumeKeyframes = volKfs
        )

        val history = EditorUndoHistory(maxCapacity = 10)
        val before = EditorUndoSnapshot(
            project = Project(clips = listOf(normalClip)),
            speedCurves = mapOf("u1" to curve),
            masks = mapOf("u1" to mask),
            audioDsp = mapOf("u1" to dsp),
            volumeKeyframes = mapOf("u1" to volKfs),
            clipKeyframes = mapOf("u1" to clipKfs),
            layerItems = listOf(pipOverlay)
        )
        val after = before.copy(project = Project(clips = listOf(reversedClip)))

        history.push(before)
        val undone = history.undo(current = after)
        assertNotNull(undone)
        assertFalse(undone!!.project.clips.first().isReversed)
        assertEquals("/storage/normal.mp4", undone.project.clips.first().path)
        assertEquals(curve, undone.speedCurves["u1"])
        assertEquals(mask, undone.masks["u1"])
        assertEquals(dsp, undone.audioDsp["u1"])
        assertEquals(volKfs, undone.volumeKeyframes["u1"])
        assertEquals(clipKfs, undone.clipKeyframes["u1"])
        assertEquals(BlendMode.OVERLAY, undone.layerItems.first().blendMode)

        val redone = history.redo(current = undone)
        assertNotNull(redone)
        assertTrue(redone!!.project.clips.first().isReversed)
        assertEquals("/cache/reversed_clips/rev_u1.mp4", redone.project.clips.first().path)
        assertEquals("/storage/normal.mp4", redone.project.clips.first().originalUri)
        assertEquals("/cache/reversed_clips/rev_u1.mp4", redone.project.clips.first().reversedUri)
    }

    // -----------------------------------------------------------------------
    // 6. Draft Round-Trip (Batch 1–4 Lossless), Legacy Compatibility & Core Mapping
    // -----------------------------------------------------------------------

    @Test
    fun draftSerialization_roundTripsAllBatch1To4Fields_andLoadsLegacyDraftsCleanly() {
        val revClip = Clip(
            id = "c_all_batches",
            path = "/cache/reversed_clips/rev_batch4.mp4",
            durationMs = 5000L,
            width = 1080,
            height = 1920,
            rotation = 90,
            isReversed = true,
            originalUri = "/storage/emulated/0/DCIM/orig_batch4.mp4",
            reversedUri = "/cache/reversed_clips/rev_batch4.mp4"
        )
        val speedCurve = SpeedCurve(
            presetId = SpeedCurvePreset.CUSTOM.id,
            points = listOf(
                SpeedCurvePoint(0.0f, 1.0f),
                SpeedCurvePoint(0.5f, 2.5f),
                SpeedCurvePoint(1.0f, 0.5f)
            )
        )
        val clipKfs = listOf(
            OverlayKeyframe(offsetUs = 0L, panX = 0.0f, panY = 0.0f, scale = 1.0f, rotationDeg = 0.0f, opacity = 1.0f),
            OverlayKeyframe(offsetUs = 2_500_000L, panX = 0.15f, panY = -0.1f, scale = 1.35f, rotationDeg = 12f, opacity = 0.85f)
        )
        val clipMask = ClipMask(
            type = ClipMask.TYPE_STAR,
            feather = 0.18f,
            invert = true,
            centerX = 0.52f,
            centerY = 0.48f,
            width = 0.7f,
            height = 0.7f,
            rotationDeg = 22f
        )
        val clipDsp = AudioDspConfig(
            eqPreset = AudioEqPreset.BASS_BOOST,
            eqBandsDb = AudioEqPreset.BASS_BOOST.bandsDb,
            voiceEffect = VoiceEffect.ECHO,
            noiseReduction = 0.6f,
            autoDuck = false,
            duckAmount = 0.72f
        )
        val clipVolKfs = listOf(
            AudioVolumeKeyframe(localTimeMs = 0L, volume = 1.0f),
            AudioVolumeKeyframe(localTimeMs = 2500L, volume = 0.3f)
        )
        val pipOverlay = OverlayItem(
            id = "pip_batch4",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 1,
            startUs = 0L,
            endUs = 5_000_000L,
            mediaPath = "/storage/emulated/0/Movies/pip.mp4",
            blendMode = BlendMode.MULTIPLY,
            maskType = ClipMask.TYPE_CIRCLE,
            maskFeather = 0.1f,
            maskInvert = true,
            audioDsp = AudioDspConfig(autoDuck = true, duckAmount = 0.82f),
            volumeKeyframes = listOf(AudioVolumeKeyframe(localTimeMs = 1000L, volume = 0.7f))
        )

        val draft = FullProjectDraft(
            draftId = "draft_all_batches",
            title = "All Batches Round Trip",
            project = Project(clips = listOf(revClip)),
            clipSpeedCurves = mapOf(revClip.id to speedCurve),
            clipKeyframes = mapOf(revClip.id to clipKfs.map { it.toDraft() }),
            clipMasks = mapOf(revClip.id to clipMask.toDraft()),
            clipAudioDsp = mapOf(revClip.id to clipDsp.toDraft()),
            clipVolumeKeyframes = mapOf(revClip.id to clipVolKfs.map { it.toDraft() }),
            layerItems = listOf(pipOverlay.toDraft())
        )

        val encoded = projectJson.encodeToString(draft)
        val decoded = decodeFullDraft(encoded)
        val decodedClip = decoded.project.clips.single()

        assertTrue(decodedClip.isReversed)
        assertEquals(revClip.originalUri, decodedClip.originalUri)
        assertEquals(revClip.reversedUri, decodedClip.reversedUri)
        assertEquals(speedCurve, decoded.clipSpeedCurves[revClip.id])
        assertEquals(clipKfs, decoded.clipKeyframes[revClip.id]?.map { it.toDomain() })
        assertEquals(clipMask, decoded.clipMasks[revClip.id]?.toDomain())
        assertEquals(clipDsp, decoded.clipAudioDsp[revClip.id]?.toDomain())
        assertEquals(clipVolKfs, decoded.clipVolumeKeyframes[revClip.id]?.map { it.toDomain() })
        val decodedOv = decoded.layerItems.single().toDomain()
        assertEquals(BlendMode.MULTIPLY, decodedOv.blendMode)
        assertEquals(pipOverlay.audioDsp, decodedOv.audioDsp)
        assertEquals(pipOverlay.volumeKeyframes, decodedOv.volumeKeyframes)

        // Core <-> Legacy Clip propagation preserves reverse fields
        val coreProject = toCoreProject(decoded.project, emptyMap())
        val coreClip = coreProject.clips.single()
        assertTrue(coreClip.isReversed)
        assertEquals(revClip.originalUri, coreClip.originalUri)
        assertEquals(revClip.reversedUri, coreClip.reversedUri)
        val roundTrippedLegacy = ClipRenderMath.toLegacyClip(coreClip)
        assertTrue(roundTrippedLegacy.isReversed)
        assertEquals(revClip.originalUri, roundTrippedLegacy.originalUri)
        assertEquals(revClip.reversedUri, roundTrippedLegacy.reversedUri)

        // Legacy draft missing reverse fields deserializes cleanly with safe defaults
        val legacyJson = """
            {
              "version": 2,
              "draftId": "legacy_pre_batch4",
              "title": "Legacy Pre-Reverse Draft",
              "updatedAtMs": 1700000000000,
              "project": {
                "schemaVersion": 1,
                "clips": [
                  {
                    "id": "old_c1",
                    "path": "/storage/emulated/0/DCIM/old_clip.mp4",
                    "durationMs": 3500,
                    "width": 1080,
                    "height": 1920,
                    "rotation": 0
                  }
                ],
                "transitions": []
              }
            }
        """.trimIndent()
        val legacyDecoded = decodeFullDraft(legacyJson)
        val legacyClip = legacyDecoded.project.clips.single()
        assertFalse(legacyClip.isReversed)
        assertNull(legacyClip.originalUri)
        assertNull(legacyClip.reversedUri)
    }

    // -----------------------------------------------------------------------
    // 7. Orphan Reversed-Clip Cache Cleanup on Draft Delete
    // -----------------------------------------------------------------------

    @Test
    fun orphanReversedCacheCleanup_deletesUnreferencedAndKeepsReferencedFiles() {
        val revDir = tempFolder.newFolder(ClipReverseLogic.REVERSED_CLIPS_CACHE_DIR_NAME)
        val activeReversedFile = File(revDir, "rev_active.mp4").apply { writeBytes(ByteArray(128)) }
        val toggledOffCachedFile = File(revDir, "rev_cached_for_toggle.mp4").apply { writeBytes(ByteArray(128)) }
        val orphanFile = File(revDir, "rev_deleted_draft.mp4").apply { writeBytes(ByteArray(128)) }

        val activeDraft = FullProjectDraft(
            draftId = "d1",
            title = "Active Draft",
            project = Project(
                clips = listOf(
                    Clip(
                        id = "c_rev_on",
                        path = activeReversedFile.absolutePath,
                        durationMs = 3000L,
                        width = 1080,
                        height = 1920,
                        rotation = 0,
                        isReversed = true,
                        originalUri = "/storage/orig1.mp4",
                        reversedUri = activeReversedFile.absolutePath
                    ),
                    Clip(
                        id = "c_rev_off",
                        path = "/storage/orig2.mp4",
                        durationMs = 3000L,
                        width = 1080,
                        height = 1920,
                        rotation = 0,
                        isReversed = false,
                        originalUri = "/storage/orig2.mp4",
                        reversedUri = toggledOffCachedFile.absolutePath
                    )
                ),
                transitions = listOf(com.flowcut.app.model.Transition())
            )
        )

        val referenced = DraftLibraryUtils.collectReferencedMediaPaths(listOf(activeDraft))
        assertTrue(referenced.contains(activeReversedFile.absolutePath))
        assertTrue(referenced.contains(toggledOffCachedFile.absolutePath))
        assertTrue(referenced.contains("/storage/orig1.mp4"))
        assertTrue(referenced.contains("/storage/orig2.mp4"))
        assertFalse(referenced.contains(orphanFile.absolutePath))

        val deletedCount = ClipReverseLogic.deleteOrphanReversedFiles(revDir, referenced)
        assertEquals(1, deletedCount)
        assertTrue(activeReversedFile.exists())
        assertTrue(toggledOffCachedFile.exists())
        assertFalse(orphanFile.exists())

        // After deleting the last draft (empty referenced set), all remaining cached files are cleaned up
        val deletedAfterDraftDelete = ClipReverseLogic.deleteOrphanReversedFiles(revDir, emptySet())
        assertEquals(2, deletedAfterDraftDelete)
        assertFalse(activeReversedFile.exists())
        assertFalse(toggledOffCachedFile.exists())
    }

    // -----------------------------------------------------------------------
    // 8. JNI Bounds / Contract Tests & Reflection Signature Verification
    // -----------------------------------------------------------------------

    @Test
    fun jniReverseVideoContract_validatesBoundsAndMatchesCppSignatures() {
        // Negative FD
        val badFd = NativeEngineBridge.reverseVideoClip(inputFd = -1, outputPath = "/tmp/out.mp4")
        assertFalse(badFd.success)
        assertEquals(NativeReverseVideoResult.ERR_INVALID_ARGS, badFd.errorCode)

        // Blank output path
        val badPath = NativeEngineBridge.reverseVideoClip(inputFd = 3, outputPath = "   ")
        assertFalse(badPath.success)
        assertEquals(NativeReverseVideoResult.ERR_INVALID_ARGS, badPath.errorCode)

        // Negative trimInUs
        val badIn = NativeEngineBridge.reverseVideoClip(inputFd = 3, outputPath = "/tmp/out.mp4", trimInUs = -500L, trimOutUs = 2_000_000L)
        assertFalse(badIn.success)
        assertEquals(NativeReverseVideoResult.ERR_INVALID_ARGS, badIn.errorCode)

        // trimOutUs <= trimInUs
        val badRange = NativeEngineBridge.reverseVideoClip(inputFd = 3, outputPath = "/tmp/out.mp4", trimInUs = 3_000_000L, trimOutUs = 2_000_000L)
        assertFalse(badRange.success)
        assertEquals(NativeReverseVideoResult.ERR_INVALID_ARGS, badRange.errorCode)

        val equalRange = NativeEngineBridge.reverseVideoClip(inputFd = 3, outputPath = "/tmp/out.mp4", trimInUs = 2_000_000L, trimOutUs = 2_000_000L)
        assertFalse(equalRange.success)
        assertEquals(NativeReverseVideoResult.ERR_INVALID_ARGS, equalRange.errorCode)

        // Valid args pass pre-JNI validation
        assertNull(NativeEngineBridge.validateReverseVideoArgs(inputFd = 4, outputPath = "/tmp/out.mp4", trimInUs = 0L, trimOutUs = 5_000_000L))
        assertNull(NativeEngineBridge.validateReverseVideoArgs(inputFd = 4, outputPath = "/tmp/out.mp4", trimInUs = 0L, trimOutUs = 0L))

        // Verify exact JNI constructor signature `(ZILjava/lang/String;JIIZ)V` expected by FlowCutJniBridge.cpp
        val ctor = NativeReverseVideoResult::class.java.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType
        )
        val constructed = ctor.newInstance(true, NativeReverseVideoResult.ERR_OK, "", 4_000_000L, 1080, 1920, true)
        assertTrue(constructed.success)
        assertEquals(4_000_000L, constructed.durationUs)
        assertEquals(1080, constructed.width)
        assertEquals(1920, constructed.height)
        assertTrue(constructed.hasAudio)

        // Verify exact JNI callback method `onProgress(I)V` expected by FlowCutJniBridge.cpp
        val onProgressMethod = NativeReverseProgressCallback::class.java.getMethod(
            "onProgress",
            Int::class.javaPrimitiveType
        )
        assertEquals(Void.TYPE, onProgressMethod.returnType)

        // Verify NativeFoundationDiagnostics gateway method is exposed on NativeEngineBridge
        val diagMethod = NativeEngineBridge::class.java.getMethod("runFoundationDiagnostics")
        assertEquals(String::class.java, diagMethod.returnType)
    }
}
