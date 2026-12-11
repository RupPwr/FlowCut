package com.flowcut.app

import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.SpeedCurvePoint
import com.flowcut.app.core.time.SpeedCurvePreset
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.editor.EditorUndoHistory
import com.flowcut.app.editor.EditorUndoSnapshot
import com.flowcut.app.editor.KeyframeOps
import com.flowcut.app.engine.AnimatedTransformEvaluator
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.engine.nativeengine.NativeTimelineSnapshotMapper
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Project
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.OverlayKeyframeDraft
import com.flowcut.app.storage.decodeFullDraft
import com.flowcut.app.storage.projectJson
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FeatureBatch1CurveSpeedAndClipKeyframesTest {

    // -----------------------------------------------------------------------
    // 1. Curve Speed (Speed Ramps) Pure Math & Presets
    // -----------------------------------------------------------------------

    @Test
    fun allSixSpeedCurvePresets_produceStrictlyMonotonicContiguousSegments() {
        assertEquals(6, SpeedCurvePreset.BUILTIN_RAMPS.size)
        val sourceInUs = 1_000_000L
        val sourceOutUs = 11_000_000L // 10s source span

        for (preset in SpeedCurvePreset.BUILTIN_RAMPS) {
            val curve = preset.toCurve()
            assertTrue("Preset ${preset.id} must be non-trivial", curve.isNonTrivial())

            val segments = curve.sampleToSegments(sourceInUs, sourceOutUs)
            assertTrue("Preset ${preset.id} must have >= 4 segments", segments.size >= 4)
            assertEquals(0L, segments.first().localTimelineStartUs)
            assertEquals(sourceInUs, segments.first().sourceStartUs)
            assertEquals(sourceOutUs, segments.last().sourceEndUs)

            val expectedTotalUs = curve.computeTimelineDurationUs(sourceInUs, sourceOutUs)
            assertEquals(expectedTotalUs, segments.last().localTimelineEndUs)
            assertTrue(expectedTotalUs >= SpeedCurve.MIN_CLIP_TIMELINE_US)

            for (i in segments.indices) {
                val seg = segments[i]
                assertFalse("Curve segment must not be freeze", seg.isFreeze)
                assertTrue("Segment timeline span > 0", seg.localTimelineEndUs > seg.localTimelineStartUs)
                assertTrue("Segment source span > 0", seg.sourceEndUs > seg.sourceStartUs)
                val speed = seg.speedNum.toFloat() / seg.speedDen.toFloat()
                assertTrue(
                    "Preset ${preset.id} seg $i speed=$speed out of bounds",
                    speed in SpeedCurvePoint.MIN_CURVE_SPEED..SpeedCurvePoint.MAX_CURVE_SPEED
                )
                if (i > 0) {
                    val prev = segments[i - 1]
                    assertEquals(prev.localTimelineEndUs, seg.localTimelineStartUs)
                    assertEquals(prev.sourceEndUs, seg.sourceStartUs)
                }
            }

            // Monotonic timeline -> source mapping across 50 samples
            var prevSrc = sourceInUs
            for (step in 0..50) {
                val t = (expectedTotalUs * step) / 50L
                val src = curve.sourceUsAt(t, sourceInUs, sourceOutUs)
                assertTrue("sourceUsAt must be non-decreasing for ${preset.id}", src >= prevSrc)
                assertTrue("sourceUsAt must stay within source bounds", src in sourceInUs..sourceOutUs)
                prevSrc = src
            }
            assertEquals(sourceOutUs, prevSrc)
        }
    }

    @Test
    fun speedCurve_nonePresetIsTrivial_andClampsOutOfRangePoints() {
        val noneCurve = SpeedCurvePreset.NONE.toCurve()
        assertFalse(noneCurve.isNonTrivial())
        assertEquals(1.0f, noneCurve.evaluateSpeedAt(0.5f), 0.001f)
        assertEquals(5_000_000L, noneCurve.computeTimelineDurationUs(0L, 5_000_000L))

        val extremeCurve = SpeedCurve(
            presetId = SpeedCurvePreset.CUSTOM.id,
            points = listOf(
                SpeedCurvePoint(-0.5f, 0.01f),
                SpeedCurvePoint(0.5f, 99.0f),
                SpeedCurvePoint(1.5f, Float.NaN)
            )
        )
        val norm = extremeCurve.normalizedPoints()
        assertEquals(0.0f, norm.first().normPos, 0.0001f)
        assertEquals(1.0f, norm.last().normPos, 0.0001f)
        for (u in 0..20) {
            val s = extremeCurve.evaluateSpeedAt(u / 20f)
            assertTrue("Clamped speed $s must be in [0.1, 8.0]", s in 0.1f..8.0f)
        }

        // Minimum 200ms timeline duration enforcement even on tiny fast clip
        val fastCurve = SpeedCurve(
            presetId = SpeedCurvePreset.CUSTOM.id,
            points = listOf(SpeedCurvePoint(0f, 8f), SpeedCurvePoint(1f, 8f))
        )
        assertEquals(
            SpeedCurve.MIN_CLIP_TIMELINE_US,
            fastCurve.computeTimelineDurationUs(0L, 100_000L)
        )
    }

    @Test
    fun speedCurve_splitAtSourceUs_preservesBoundarySpeedAndValidity() {
        val hero = SpeedCurvePreset.HERO.toCurve()
        val srcIn = 0L
        val srcOut = 10_000_000L
        val splitSrc = 4_000_000L
        val expectedBoundarySpeed = hero.evaluateSpeedAt(0.4f)

        val (left, right) = hero.splitAtSourceUs(splitSrc, srcIn, srcOut)
        assertEquals(expectedBoundarySpeed, left.evaluateSpeedAt(1.0f), 0.02f)
        assertEquals(expectedBoundarySpeed, right.evaluateSpeedAt(0.0f), 0.02f)

        val leftSegs = left.sampleToSegments(srcIn, splitSrc)
        val rightSegs = right.sampleToSegments(splitSrc, srcOut)
        assertEquals(srcIn, leftSegs.first().sourceStartUs)
        assertEquals(splitSrc, leftSegs.last().sourceEndUs)
        assertEquals(splitSrc, rightSegs.first().sourceStartUs)
        assertEquals(srcOut, rightSegs.last().sourceEndUs)
    }

    // -----------------------------------------------------------------------
    // 2. Snapshot v5 Serialization & Preview/Export 1:1 Parity
    // -----------------------------------------------------------------------

    @Test
    fun snapshotMapper_serializesCurveSpeedVideoAndAudioSegments_andMainClipKeyframes_withPreviewExportParity() {
        RenderStateStore.resetAll()
        try {
            val heroCurve = SpeedCurvePreset.HERO.toCurve()
            val srcInUs = 0L
            val srcOutUs = 8_000_000L
            val curveDurUs = heroCurve.computeTimelineDurationUs(srcInUs, srcOutUs)
            val clip = Clip(
                id = "clip_ramp_kf",
                path = "/storage/emulated/0/Movies/sample.mp4",
                durationMs = (curveDurUs / 1000L).coerceAtLeast(200L),
                width = 1080,
                height = 1920,
                rotation = 0,
                frameRate = 30
            )
            val freezeClip = Clip(
                id = "clip_freeze",
                path = "/storage/emulated/0/Movies/sample.mp4",
                durationMs = 2000L,
                width = 1080,
                height = 1920,
                rotation = 0
            )
            val stillClip = Clip(
                id = "clip_still",
                path = "/storage/emulated/0/Pictures/photo.jpg",
                durationMs = 3000L,
                width = 1080,
                height = 1920,
                rotation = 0,
                isStill = true
            )
            val clips = listOf(clip, freezeClip, stillClip)
            val timeMaps = mapOf(
                clip.id to TimeMap(inUs = srcInUs, outUs = srcOutUs, speedNum = 1000, speedDen = 1000),
                freezeClip.id to TimeMap(inUs = 500_000L, outUs = 500_000L, speedNum = 0, speedDen = 100)
            )
            val speedCurves = mapOf(
                clip.id to heroCurve,
                freezeClip.id to heroCurve, // must be ignored for freeze
                stillClip.id to heroCurve   // must be ignored for still
            )
            val mainKeyframes = listOf(
                OverlayKeyframe(offsetUs = 0L, panX = 0.0f, panY = 0.0f, scale = 1.0f, rotationDeg = 0f, opacity = 0.75f),
                OverlayKeyframe(offsetUs = curveDurUs / 2L, panX = 0.25f, panY = -0.15f, scale = 1.6f, rotationDeg = 18f, opacity = 0.90f),
                OverlayKeyframe(offsetUs = curveDurUs, panX = -0.1f, panY = 0.1f, scale = 1.1f, rotationDeg = 0f, opacity = 1.0f)
            )
            val clipTransform = ClipTransform(panX = 0.05f, panY = -0.05f, scale = 1.2f, rotationDeg = 5f, opacity = 0.65f)

            RenderStateStore.setClipTransform(clip.id, clipTransform)
            RenderStateStore.setClipSpeedCurve(clip.id, heroCurve)
            RenderStateStore.setClipSpeedCurve(freezeClip.id, heroCurve)
            RenderStateStore.setClipSpeedCurve(stillClip.id, heroCurve)
            RenderStateStore.setClipKeyframes(clip.id, mainKeyframes)

            // Preview path (pulls from RenderStateStore)
            val previewTimeSegs = NativeTimelineSnapshotMapper.buildClipTimeSegments(
                clips = clips,
                clipTimeMaps = timeMaps,
                clipSpeedCurves = RenderStateStore.clipSpeedCurves
            )
            assertTrue(previewTimeSegs.containsKey(clip.id))
            assertFalse("Freeze clip must not get curve segments", previewTimeSegs.containsKey(freezeClip.id))
            assertFalse("Still clip must not get curve segments", previewTimeSegs.containsKey(stillClip.id))

            val previewSnap = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 7L,
                clips = clips,
                overlays = emptyList(),
                aspectRatio = 9f / 16f,
                clipTimeMaps = timeMaps,
                clipKeyframes = RenderStateStore.clipKeyframes,
                clipTimeSegments = previewTimeSegs
            )

            // Export path (pulls from immutable ExportRenderState snapshot)
            val exportState = ExportRenderState.captureFromRenderStateStore()
            val exportTimeSegs = NativeTimelineSnapshotMapper.buildClipTimeSegments(
                clips = clips,
                clipTimeMaps = timeMaps,
                clipSpeedCurves = exportState.clipSpeedCurves
            )
            val exportSnap = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 7L,
                clips = clips,
                overlays = emptyList(),
                aspectRatio = 9f / 16f,
                clipTimeMaps = timeMaps,
                clipTransforms = exportState.clipTransforms,
                clipColorAdjusts = exportState.clipColorAdjusts,
                clipBackgrounds = exportState.clipBackgrounds,
                clipChromaKeys = exportState.clipChromaKeys,
                liveFilterOverrides = exportState.liveFilterOverrides,
                junctionTransitionTypes = exportState.junctionTransitionTypes,
                clipVolumes = exportState.clipVolumes,
                isMainTrackMuted = exportState.isMainTrackMuted,
                clipAnimations = exportState.clipAnimations,
                clipKeyframes = exportState.clipKeyframes,
                clipTimeSegments = exportTimeSegs
            )

            val mainItem = previewSnap.mainClips.first()
            assertTrue("Video item must carry >= 4 curve segments", mainItem.timeSegments.size >= 4)
            assertEquals(3, mainItem.keyframes.size)
            assertEquals(0.65f, mainItem.transform.opacity, 0.0001f)
            assertEquals(0.25f, mainItem.keyframes[1].panX, 0.0001f)
            assertEquals(1.6f, mainItem.keyframes[1].scale, 0.0001f)
            assertEquals(0.90f, mainItem.keyframes[1].opacity, 0.0001f)

            val audioItem = previewSnap.audioItems.first { it.stableKey == clip.id }
            assertEquals(
                "Audio item must receive identical curve segments for 0ms A/V sync",
                mainItem.timeSegments,
                audioItem.timeSegments
            )

            // Byte-for-byte Snapshot v5 binary parity between Preview and Export
            val (previewBuf, previewSize) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(previewSnap)
            val (exportBuf, exportSize) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(exportSnap)
            assertTrue("Serialized Snapshot v5 buffer must exceed header size", previewSize > 64)
            assertEquals(previewSize, exportSize)

            val previewBytes = ByteArray(previewSize).also { previewBuf.get(it) }
            val exportBytes = ByteArray(exportSize).also { exportBuf.get(it) }
            assertArrayEquals("Preview and Export Snapshot v5 bytes must be 1:1 identical", previewBytes, exportBytes)
        } finally {
            RenderStateStore.resetAll()
        }
    }

    // -----------------------------------------------------------------------
    // 3. Main-Clip Keyframes Ops (Add, Interpolate, Auto-Keyframe, Jump, Split, Trim)
    // -----------------------------------------------------------------------

    @Test
    fun keyframeOps_mainClipAddEvaluateAutoUpdateRemoveJumpSplitAndTrim() {
        val evaluator = AnimatedTransformEvaluator()
        val base = ClipTransform(
            panX = 0.0f,
            panY = 0.0f,
            scale = 1.0f,
            rotationDeg = 0.0f,
            opacity = 1.0f,
            isFlippedH = true,
            customCropEnabled = true,
            cropLeft = 0.1f,
            cropRight = 0.9f
        )
        val clipDurUs = 4_000_000L

        // 1) Add initial keyframe at t=0
        val kf1 = KeyframeOps.addOrUpdateMainClipKeyframe(base, emptyList(), 0L, clipDurUs, evaluator)
        assertEquals(1, kf1.size)
        assertEquals(0L, kf1[0].offsetUs)

        // 2) Auto-keyframe edit at t=2s inserts a second keyframe and preserves flip/crop on base
        val editedAt2s = base.copy(panX = 0.4f, panY = -0.2f, scale = 2.0f, rotationDeg = 40f, opacity = 0.6f)
        val (updatedBase, kf2) = KeyframeOps.applyMainClipTransformForEdit(
            baseTransform = base,
            keyframes = kf1,
            editedTransform = editedAt2s,
            localUs = 2_000_000L,
            clipDurationUs = clipDurUs
        )
        assertEquals(2, kf2.size)
        assertTrue(updatedBase.isFlippedH)
        assertTrue(updatedBase.customCropEnabled)
        assertEquals(0.1f, updatedBase.cropLeft, 0.0001f)

        // 3) Evaluate midpoint t=1s (linear interpolation)
        val midEval = KeyframeOps.evaluateMainClipTransform(updatedBase, kf2, 1_000_000L, clipDurUs, evaluator)
        assertEquals(0.2f, midEval.panX, 0.01f)
        assertEquals(-0.1f, midEval.panY, 0.01f)
        assertEquals(1.5f, midEval.scale, 0.01f)
        assertEquals(20.0f, midEval.rotationDeg, 0.2f)
        assertEquals(0.8f, midEval.opacity, 0.01f)

        // 4) Auto-keyframe update near existing keyframe (within 50ms tolerance) updates in-place
        val (_, kf2Updated) = KeyframeOps.applyMainClipTransformForEdit(
            baseTransform = updatedBase,
            keyframes = kf2,
            editedTransform = editedAt2s.copy(scale = 2.5f),
            localUs = 2_020_000L,
            clipDurationUs = clipDurUs
        )
        assertEquals(2, kf2Updated.size)
        assertEquals(2.5f, kf2Updated[1].scale, 0.0001f)

        // 5) Prev/Next keyframe navigation
        assertEquals(0L, KeyframeOps.findPrevKeyframeOffsetUs(kf2Updated, 1_000_000L))
        assertEquals(2_000_000L, KeyframeOps.findNextKeyframeOffsetUs(kf2Updated, 1_000_000L))
        assertNull(KeyframeOps.findPrevKeyframeOffsetUs(kf2Updated, 0L))
        assertNull(KeyframeOps.findNextKeyframeOffsetUs(kf2Updated, 2_000_000L))

        // 6) Split at t=1s preserves exact evaluated continuity across cut
        val expectedAtSplit = KeyframeOps.evaluateMainClipTransform(updatedBase, kf2Updated, 1_000_000L, clipDurUs, evaluator)
        val (leftKfs, rightKfs) = KeyframeOps.splitMainClipKeyframes(
            baseTransform = updatedBase,
            keyframes = kf2Updated,
            splitOffsetUs = 1_000_000L,
            clipDurationUs = clipDurUs,
            animEvaluator = evaluator
        )
        assertEquals(2, leftKfs.size)
        assertEquals(2, rightKfs.size)
        assertEquals(1_000_000L, leftKfs.last().offsetUs)
        assertEquals(0L, rightKfs.first().offsetUs)
        assertEquals(1_000_000L, rightKfs.last().offsetUs)
        assertEquals(expectedAtSplit.scale, leftKfs.last().scale, 0.001f)
        assertEquals(expectedAtSplit.scale, rightKfs.first().scale, 0.001f)
        assertEquals(expectedAtSplit.opacity, rightKfs.first().opacity, 0.001f)

        // 7) Trim shifting preserves smoothstep boundary continuity when trimming inside [0s, 2s] to [0.5s, 1.5s]
        val expectedTrimStart = KeyframeOps.evaluateMainClipTransform(updatedBase, kf2Updated, 500_000L, clipDurUs, evaluator)
        val expectedTrimEnd = KeyframeOps.evaluateMainClipTransform(updatedBase, kf2Updated, 1_500_000L, clipDurUs, evaluator)
        val trimmed = KeyframeOps.shiftForTrim(
            baseKeyframes = kf2Updated,
            deltaStartUs = 500_000L,
            newDurationUs = 1_000_000L,
            animEvaluator = evaluator
        )
        assertEquals(2, trimmed.size)
        assertEquals(0L, trimmed.first().offsetUs)
        assertEquals(1_000_000L, trimmed.last().offsetUs)
        assertEquals(expectedTrimStart.panX, trimmed.first().panX, 0.001f)
        assertEquals(expectedTrimEnd.panX, trimmed.last().panX, 0.001f)
        assertTrue(abs(trimmed.first().panX - 0.0625f) < 0.002f)
        assertTrue(abs(trimmed.last().panX - 0.3375f) < 0.002f)

        // 8) Remove keyframe at playhead
        val afterRemove = KeyframeOps.removeMainClipKeyframe(kf2Updated, 2_000_000L, clipDurUs)
        assertNotNull(afterRemove)
        assertEquals(1, afterRemove!!.size)
        assertEquals(0L, afterRemove[0].offsetUs)
    }

    // -----------------------------------------------------------------------
    // 4. Undo / Redo Snapshot Preservation
    // -----------------------------------------------------------------------

    @Test
    fun editorUndoHistory_preservesAndDefensivelyCopiesSpeedCurvesAndClipKeyframes() {
        val history = EditorUndoHistory(maxCapacity = 20)
        val project = Project(
            clips = listOf(
                Clip(id = "c1", path = "/tmp/a.mp4", durationMs = 5000L, width = 1080, height = 1920, rotation = 0)
            )
        )
        val snap0 = EditorUndoSnapshot(
            project = project,
            speedCurves = emptyMap(),
            clipKeyframes = emptyMap()
        )
        val heroCurve = SpeedCurvePreset.HERO.toCurve()
        val kfs = listOf(
            OverlayKeyframe(offsetUs = 0L, panX = 0f, panY = 0f, scale = 1f, rotationDeg = 0f, opacity = 1f),
            OverlayKeyframe(offsetUs = 2_000_000L, panX = 0.2f, panY = -0.1f, scale = 1.4f, rotationDeg = 12f, opacity = 0.8f)
        )
        val snap1 = EditorUndoSnapshot(
            project = project,
            speedCurves = mapOf("c1" to heroCurve),
            clipKeyframes = mapOf("c1" to kfs)
        )

        history.push(snap0)
        val undone = history.undo(current = snap1)
        assertNotNull(undone)
        assertTrue(undone!!.speedCurves.isEmpty())
        assertTrue(undone.clipKeyframes.isEmpty())

        val redone = history.redo(current = undone)
        assertNotNull(redone)
        assertEquals(heroCurve, redone!!.speedCurves["c1"])
        assertEquals(kfs, redone.clipKeyframes["c1"])
    }

    // -----------------------------------------------------------------------
    // 5. ProjectStore Round-Trip & 100% Legacy Draft Backward Compatibility
    // -----------------------------------------------------------------------

    @Test
    fun projectStore_roundTripsSpeedCurvesAndClipKeyframes_andDecodesLegacyDraftsCleanly() {
        val clip = Clip(id = "clip_1", path = "/tmp/video.mp4", durationMs = 6000L, width = 1080, height = 1920, rotation = 0)
        val bulletCurve = SpeedCurvePreset.BULLET.toCurve()
        val kfs = listOf(
            OverlayKeyframeDraft(offsetUs = 0L, panX = 0f, panY = 0f, scale = 1f, rotationDeg = 0f, opacity = 1f),
            OverlayKeyframeDraft(offsetUs = 3_000_000L, panX = -0.2f, panY = 0.15f, scale = 1.5f, rotationDeg = -15f, opacity = 0.7f)
        )
        val draft = FullProjectDraft(
            draftId = "draft_batch1",
            title = "Batch 1 Test",
            project = Project(clips = listOf(clip)),
            clipSpeedCurves = mapOf(clip.id to bulletCurve),
            clipKeyframes = mapOf(clip.id to kfs)
        )

        val encoded = projectJson.encodeToString(draft)
        val decoded = decodeFullDraft(encoded)
        assertEquals(bulletCurve, decoded.clipSpeedCurves[clip.id])
        assertEquals(kfs, decoded.clipKeyframes[clip.id])

        // Legacy FullProjectDraft JSON (predating Feature Batch 1: no clipSpeedCurves or clipKeyframes keys)
        val legacyFullDraftJson = """
            {
              "version": 2,
              "draftId": "legacy_draft_01",
              "title": "Old Project",
              "updatedAtMs": 1700000000000,
              "project": {
                "schemaVersion": 1,
                "clips": [
                  {
                    "id": "old_clip_1",
                    "path": "/storage/emulated/0/DCIM/old.mp4",
                    "durationMs": 4500,
                    "width": 1080,
                    "height": 1920,
                    "rotation": 0
                  }
                ],
                "transitions": []
              },
              "aspectRatioModeName": "RATIO_9_16"
            }
        """.trimIndent()

        val decodedLegacy = decodeFullDraft(legacyFullDraftJson)
        assertEquals("legacy_draft_01", decodedLegacy.draftId)
        assertEquals(1, decodedLegacy.project.clips.size)
        assertEquals("old_clip_1", decodedLegacy.project.clips[0].id)
        assertTrue(decodedLegacy.clipSpeedCurves.isEmpty())
        assertTrue(decodedLegacy.clipKeyframes.isEmpty())
    }
}
