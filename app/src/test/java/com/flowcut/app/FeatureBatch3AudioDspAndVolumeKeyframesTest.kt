package com.flowcut.app

import com.flowcut.app.editor.EditorUndoHistory
import com.flowcut.app.editor.EditorUndoSnapshot
import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioEqPreset
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.AudioVolumeKeyframeMath
import com.flowcut.app.engine.ExportRenderState
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.RenderStateStore
import com.flowcut.app.engine.VoiceEffect
import com.flowcut.app.engine.nativeengine.NativeAudioTrackSpec
import com.flowcut.app.engine.nativeengine.NativeTimelineSnapshotMapper
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Project
import com.flowcut.app.storage.FullProjectDraft
import com.flowcut.app.storage.decodeFullDraft
import com.flowcut.app.storage.projectJson
import com.flowcut.app.storage.toDomain
import com.flowcut.app.storage.toDraft
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureBatch3AudioDspAndVolumeKeyframesTest {

    // -----------------------------------------------------------------------
    // 1. AudioDspConfig, Presets, VoiceEffect & Zero-Cost Bypass Invariants
    // -----------------------------------------------------------------------

    @Test
    fun audioDspConfig_presetsSanitizationAndZeroCostBypassInvariants() {
        val def = AudioDspConfig.DEFAULT
        assertTrue(def.isDefault)
        assertTrue(def.isEqFlat)
        assertTrue(def.isTrackDspBypassed)
        assertEquals(AudioEqPreset.FLAT, def.eqPreset)
        assertEquals(VoiceEffect.NONE, def.voiceEffect)
        assertEquals(0.0f, def.noiseReduction, 0.0001f)
        assertFalse(def.autoDuck)
        assertEquals(AudioDspConfig.DEFAULT_DUCK_AMOUNT, def.duckAmount, 0.0001f)

        // All 7 canonical VoiceEffects + safe out-of-range fallback
        assertEquals(7, VoiceEffect.entries.size)
        for (fx in VoiceEffect.entries) {
            assertEquals(fx, VoiceEffect.fromId(fx.id))
            assertTrue(fx.label.isNotBlank())
        }
        assertEquals(VoiceEffect.NONE, VoiceEffect.fromId(-5))
        assertEquals(VoiceEffect.NONE, VoiceEffect.fromId(99))

        // All EQ presets have 5 valid bands within [-12, +12] dB
        assertEquals(7, AudioEqPreset.entries.size)
        for (preset in AudioEqPreset.entries) {
            assertEquals(AudioDspConfig.BAND_COUNT, preset.bandsDb.size)
            assertEquals(preset, AudioEqPreset.fromNameOrFlat(preset.name))
            for (g in preset.bandsDb) {
                assertTrue(g in AudioDspConfig.MIN_EQ_DB..AudioDspConfig.MAX_EQ_DB)
            }
        }
        assertEquals(AudioEqPreset.FLAT, AudioEqPreset.fromNameOrFlat("UNKNOWN_PRESET"))

        // Out-of-range, NaN, and Infinity sanitization
        val dirty = AudioDspConfig(
            eqPreset = AudioEqPreset.CUSTOM,
            eqBandsDb = listOf(-40f, Float.NaN, 25f, Float.POSITIVE_INFINITY),
            voiceEffect = VoiceEffect.HALL,
            noiseReduction = 2.5f,
            autoDuck = true,
            duckAmount = 1.5f
        ).sanitized()
        assertEquals(AudioDspConfig.BAND_COUNT, dirty.eqBandsDb.size)
        assertEquals(-12f, dirty.eqBandsDb[0], 0.0001f)
        assertEquals(0f, dirty.eqBandsDb[1], 0.0001f)
        assertEquals(12f, dirty.eqBandsDb[2], 0.0001f)
        assertEquals(0f, dirty.eqBandsDb[3], 0.0001f)
        assertEquals(0f, dirty.eqBandsDb[4], 0.0001f)
        assertEquals(1.0f, dirty.noiseReduction, 0.0001f)
        assertEquals(AudioDspConfig.MAX_DUCK_AMOUNT, dirty.duckAmount, 0.0001f)
        assertFalse(dirty.isDefault)
        assertFalse(dirty.isEqFlat)
        assertFalse(dirty.isTrackDspBypassed)

        // Auto-duck alone keeps per-track DSP bypassed (zero-cost fast path for EQ/VoiceFX/Denoise)
        val duckOnly = AudioDspConfig(autoDuck = true, duckAmount = 0.65f).sanitized()
        assertTrue(duckOnly.isEqFlat)
        assertTrue(duckOnly.isTrackDspBypassed)
        assertFalse(duckOnly.isDefault)
    }

    // -----------------------------------------------------------------------
    // 2. Volume Keyframes: Interpolation, Upsert/Remove, Split & Trim Remapping
    // -----------------------------------------------------------------------

    @Test
    fun volumeKeyframeMath_interpolatesClampsUpsertsAndRemovesCorrectly() {
        // Empty keyframes fall back to fallbackVolume
        assertEquals(0.8f, AudioVolumeKeyframeMath.evaluateVolume(emptyList(), 1_500_000L, 0.8f), 0.0001f)

        // Unsorted + duplicate + out-of-range input sanitized cleanly
        val raw = listOf(
            AudioVolumeKeyframe(localTimeMs = 2000L, volume = 0.2f),
            AudioVolumeKeyframe(localTimeMs = -100L, volume = 3.5f),
            AudioVolumeKeyframe(localTimeMs = 1000L, volume = 1.0f),
            AudioVolumeKeyframe(localTimeMs = 1000L, volume = 1.4f) // duplicate timestamp -> last wins
        )
        val clean = AudioVolumeKeyframeMath.sanitizeList(raw)
        assertEquals(3, clean.size)
        assertEquals(0L, clean[0].localTimeMs)
        assertEquals(2.0f, clean[0].volume, 0.0001f)
        assertEquals(1000L, clean[1].localTimeMs)
        assertEquals(1.4f, clean[1].volume, 0.0001f)
        assertEquals(2000L, clean[2].localTimeMs)
        assertEquals(0.2f, clean[2].volume, 0.0001f)

        // Edge clamping & exact piecewise-linear midpoint interpolation
        assertEquals(2.0f, AudioVolumeKeyframeMath.evaluateVolume(clean, 0L, 1.0f), 0.0001f)
        assertEquals(1.7f, AudioVolumeKeyframeMath.evaluateVolume(clean, 500_000L, 1.0f), 0.0001f)
        assertEquals(0.8f, AudioVolumeKeyframeMath.evaluateVolume(clean, 1_500_000L, 1.0f), 0.0001f)
        assertEquals(0.2f, AudioVolumeKeyframeMath.evaluateVolume(clean, 5_000_000L, 1.0f), 0.0001f)

        // Upsert within tolerance replaces existing point instead of creating near-duplicate
        val upserted = AudioVolumeKeyframeMath.upsertKeyframe(clean, localTimeMs = 1015L, volume = 0.6f)
        assertEquals(3, upserted.size)
        assertEquals(0.6f, AudioVolumeKeyframeMath.evaluateVolume(upserted, 1_000_000L, 1.0f), 0.0001f)

        // Remove near point drops only that point
        val removed = AudioVolumeKeyframeMath.removeKeyframeNear(upserted, localTimeMs = 1010L)
        assertEquals(2, removed.size)
        assertEquals(0L, removed[0].localTimeMs)
        assertEquals(2000L, removed[1].localTimeMs)
    }

    @Test
    fun volumeKeyframeMath_splitAndTrimPreserveExactContinuity() {
        val kfs = listOf(
            AudioVolumeKeyframe(localTimeMs = 0L, volume = 0.0f),
            AudioVolumeKeyframe(localTimeMs = 4000L, volume = 2.0f)
        )
        // Split at 2000ms -> boundary volume is 1.0f on BOTH halves
        val (left, right) = AudioVolumeKeyframeMath.splitKeyframes(
            keyframes = kfs,
            splitLocalMs = 2000L,
            totalDurationMs = 4000L,
            fallbackVolume = 1.0f
        )
        assertEquals(0.0f, AudioVolumeKeyframeMath.evaluateVolume(left, 0L, 1.0f), 0.0001f)
        assertEquals(1.0f, AudioVolumeKeyframeMath.evaluateVolume(left, 2_000_000L, 1.0f), 0.0001f)
        assertEquals(1.0f, AudioVolumeKeyframeMath.evaluateVolume(right, 0L, 1.0f), 0.0001f)
        assertEquals(2.0f, AudioVolumeKeyframeMath.evaluateVolume(right, 2_000_000L, 1.0f), 0.0001f)

        // Trim head by 1000ms and tail to 2000ms duration -> spans [1000ms..3000ms] => [0.5f..1.5f]
        val trimmed = AudioVolumeKeyframeMath.remapOnTrim(
            keyframes = kfs,
            deltaStartMs = 1000L,
            newDurationMs = 2000L,
            fallbackVolume = 1.0f
        )
        assertEquals(0.5f, AudioVolumeKeyframeMath.evaluateVolume(trimmed, 0L, 1.0f), 0.0001f)
        assertEquals(1.0f, AudioVolumeKeyframeMath.evaluateVolume(trimmed, 1_000_000L, 1.0f), 0.0001f)
        assertEquals(1.5f, AudioVolumeKeyframeMath.evaluateVolume(trimmed, 2_000_000L, 1.0f), 0.0001f)
    }

    // -----------------------------------------------------------------------
    // 3. Preview/Export 1:1 Parity, Snapshot Mapper & Content Hash Invariance
    // -----------------------------------------------------------------------

    @Test
    fun snapshotMapper_carriesAudioDspAndVolumeKeyframesIdenticallyForPreviewAndExport() {
        RenderStateStore.resetAll()
        try {
            val clip = Clip(
                id = "main_dsp_1",
                path = "/storage/emulated/0/Movies/voice.mp4",
                durationMs = 5000L,
                width = 1080,
                height = 1920,
                rotation = 0
            )
            val mainDsp = AudioDspConfig(
                eqPreset = AudioEqPreset.PODCAST,
                eqBandsDb = AudioEqPreset.PODCAST.bandsDb,
                voiceEffect = VoiceEffect.DEEP,
                noiseReduction = 0.45f,
                autoDuck = false,
                duckAmount = 0.72f
            )
            val mainKfs = listOf(
                AudioVolumeKeyframe(localTimeMs = 0L, volume = 0.0f),
                AudioVolumeKeyframe(localTimeMs = 1500L, volume = 1.3f),
                AudioVolumeKeyframe(localTimeMs = 4000L, volume = 0.8f)
            )
            // Base volume is 0.0f, but volume keyframes rise to 1.3f -> MUST NOT be muted!
            RenderStateStore.setClipVolume(clip.id, 0.0f)
            RenderStateStore.setClipAudioDsp(clip.id, mainDsp)
            RenderStateStore.setClipVolumeKeyframes(clip.id, mainKfs)

            val musicOverlay = OverlayItem(
                id = "bgm_1",
                type = LayerType.AUDIO,
                laneIndex = 0,
                zIndex = 0,
                startUs = 0L,
                endUs = 5_000_000L,
                mediaPath = "/storage/emulated/0/Music/bgm.mp3",
                volume = 0.9f,
                audioDsp = AudioDspConfig(
                    eqPreset = AudioEqPreset.WARM,
                    eqBandsDb = AudioEqPreset.WARM.bandsDb,
                    voiceEffect = VoiceEffect.NONE,
                    noiseReduction = 0.0f,
                    autoDuck = true,
                    duckAmount = 0.75f
                ),
                volumeKeyframes = listOf(
                    AudioVolumeKeyframe(localTimeMs = 0L, volume = 0.9f),
                    AudioVolumeKeyframe(localTimeMs = 2500L, volume = 0.35f)
                )
            )

            // Preview snapshot path
            val previewSnap = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 20L,
                clips = listOf(clip),
                overlays = listOf(musicOverlay),
                aspectRatio = 9f / 16f,
                clipVolumes = RenderStateStore.clipVolumes,
                clipAudioDsp = RenderStateStore.clipAudioDsp,
                clipVolumeKeyframes = RenderStateStore.clipVolumeKeyframes
            )

            // Export snapshot path
            val exportState = ExportRenderState.captureFromRenderStateStore()
            val exportSnap = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 20L,
                clips = listOf(clip),
                overlays = listOf(musicOverlay),
                aspectRatio = 9f / 16f,
                clipVolumes = exportState.clipVolumes,
                clipAudioDsp = exportState.clipAudioDsp,
                clipVolumeKeyframes = exportState.clipVolumeKeyframes
            )

            assertEquals(2, previewSnap.audioItems.size)
            assertEquals(previewSnap.audioItems, exportSnap.audioItems)

            val mainAudio = previewSnap.audioItems.first { it.stableKey == clip.id }
            assertFalse("Clip with positive volume keyframes must NOT be muted", mainAudio.muted)
            assertEquals(mainDsp, mainAudio.audioDsp)
            assertEquals(mainKfs, mainAudio.volumeKeyframes)

            val bgmAudio = previewSnap.audioItems.first { it.stableKey == musicOverlay.id }
            assertTrue(bgmAudio.audioDsp.autoDuck)
            assertEquals(0.75f, bgmAudio.audioDsp.duckAmount, 0.0001f)
            assertEquals(2, bgmAudio.volumeKeyframes.size)

            // Verify NativeAudioTrackSpec carries identical DSP & volume keyframes
            val trackSpec = NativeAudioTrackSpec(
                fd = 1,
                length = 1024L,
                timelineStartUs = bgmAudio.timelineStartUs,
                timelineEndUs = bgmAudio.timelineEndUs,
                sourceInUs = bgmAudio.sourceStartUs,
                volume = bgmAudio.volume,
                muted = bgmAudio.muted,
                fadeInUs = bgmAudio.fadeInUs,
                fadeOutUs = bgmAudio.fadeOutUs,
                speed = bgmAudio.speed,
                trackKind = bgmAudio.trackKind,
                audioDsp = bgmAudio.audioDsp,
                volumeKeyframes = bgmAudio.volumeKeyframes
            )
            assertEquals(bgmAudio.audioDsp, trackSpec.audioDsp)
            assertEquals(bgmAudio.volumeKeyframes, trackSpec.volumeKeyframes)
        } finally {
            RenderStateStore.resetAll()
        }
    }

    @Test
    fun overlayContentHash_isInvariantToAudioDspAndVolumeKeyframeChanges() {
        val base = OverlayItem(
            id = "pip_vid_dsp",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 1,
            startUs = 0L,
            endUs = 4_000_000L,
            mediaPath = "/tmp/pip.mp4"
        )
        val mutated = base.copy(
            audioDsp = AudioDspConfig(
                eqPreset = AudioEqPreset.VOCAL_CLARITY,
                eqBandsDb = AudioEqPreset.VOCAL_CLARITY.bandsDb,
                voiceEffect = VoiceEffect.ECHO,
                noiseReduction = 0.6f,
                autoDuck = true,
                duckAmount = 0.8f
            ),
            volumeKeyframes = listOf(
                AudioVolumeKeyframe(localTimeMs = 0L, volume = 1.0f),
                AudioVolumeKeyframe(localTimeMs = 2000L, volume = 0.4f)
            )
        )
        assertEquals(
            "Audio DSP and volume keyframes must never force graphic texture re-rasterization",
            NativeTimelineSnapshotMapper.computeOverlayContentHash(base),
            NativeTimelineSnapshotMapper.computeOverlayContentHash(mutated)
        )
    }

    // -----------------------------------------------------------------------
    // 4. RenderStateStore Lifecycle & Undo/Redo Deep-Copy Isolation
    // -----------------------------------------------------------------------

    @Test
    fun renderStateStore_andUndoHistory_preserveAudioDspAndVolumeKeyframes() {
        RenderStateStore.resetAll()
        try {
            val dsp = AudioDspConfig(
                eqPreset = AudioEqPreset.VOCAL_CLARITY,
                eqBandsDb = AudioEqPreset.VOCAL_CLARITY.bandsDb,
                voiceEffect = VoiceEffect.HALL,
                noiseReduction = 0.35f,
                autoDuck = true,
                duckAmount = 0.70f
            )
            val kfs = listOf(
                AudioVolumeKeyframe(localTimeMs = 200L, volume = 0.5f),
                AudioVolumeKeyframe(localTimeMs = 1800L, volume = 1.5f)
            )
            RenderStateStore.setClipAudioDsp("c1", dsp)
            RenderStateStore.setClipVolumeKeyframes("c1", kfs)
            assertEquals(dsp, RenderStateStore.getClipAudioDsp("c1"))
            assertEquals(kfs, RenderStateStore.getClipVolumeKeyframes("c1"))

            RenderStateStore.copyClipMetadata("c1", "c1_dup")
            assertEquals(dsp, RenderStateStore.getClipAudioDsp("c1_dup"))
            assertEquals(kfs, RenderStateStore.getClipVolumeKeyframes("c1_dup"))

            RenderStateStore.removeClipMetadata("c1_dup")
            assertEquals(AudioDspConfig.DEFAULT, RenderStateStore.getClipAudioDsp("c1_dup"))
            assertTrue(RenderStateStore.getClipVolumeKeyframes("c1_dup").isEmpty())

            // Undo / Redo round-trip with defensive copy isolation
            val project = Project(
                clips = listOf(Clip(id = "c1", path = "/tmp/a.mp4", durationMs = 3000L, width = 1080, height = 1920, rotation = 0))
            )
            val history = EditorUndoHistory(maxCapacity = 10)
            val before = EditorUndoSnapshot(project = project)
            val after = EditorUndoSnapshot(
                project = project,
                audioDsp = mapOf("c1" to dsp),
                volumeKeyframes = mapOf("c1" to kfs)
            )
            history.push(before)
            val undone = history.undo(current = after)
            assertNotNull(undone)
            assertTrue(undone!!.audioDsp.isEmpty())
            assertTrue(undone.volumeKeyframes.isEmpty())

            val redone = history.redo(current = undone)
            assertNotNull(redone)
            assertEquals(dsp, redone!!.audioDsp["c1"])
            assertEquals(kfs, redone.volumeKeyframes["c1"])
        } finally {
            RenderStateStore.resetAll()
        }
    }

    // -----------------------------------------------------------------------
    // 5. ProjectStore Round-Trip & 100% Legacy Draft Backward Compatibility
    // -----------------------------------------------------------------------

    @Test
    fun projectStore_roundTripsAudioDspAndVolumeKeyframes_andDecodesLegacyDraftsCleanly() {
        val clip = Clip(id = "c_audio_fx", path = "/tmp/clip.mp4", durationMs = 6000L, width = 1080, height = 1920, rotation = 0)
        val clipDsp = AudioDspConfig(
            eqPreset = AudioEqPreset.BASS_BOOST,
            eqBandsDb = AudioEqPreset.BASS_BOOST.bandsDb,
            voiceEffect = VoiceEffect.ROBOT,
            noiseReduction = 0.55f,
            autoDuck = false,
            duckAmount = 0.72f
        )
        val clipKfs = listOf(
            AudioVolumeKeyframe(localTimeMs = 0L, volume = 1.0f),
            AudioVolumeKeyframe(localTimeMs = 3000L, volume = 0.4f),
            AudioVolumeKeyframe(localTimeMs = 5500L, volume = 1.2f)
        )
        val audioOverlay = OverlayItem(
            id = "aud_1",
            type = LayerType.AUDIO,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 6_000_000L,
            mediaPath = "/tmp/music.mp3",
            volume = 0.85f,
            audioDsp = AudioDspConfig(
                eqPreset = AudioEqPreset.TREBLE_BOOST,
                eqBandsDb = AudioEqPreset.TREBLE_BOOST.bandsDb,
                voiceEffect = VoiceEffect.RADIO,
                noiseReduction = 0.25f,
                autoDuck = true,
                duckAmount = 0.80f
            ),
            volumeKeyframes = listOf(
                AudioVolumeKeyframe(localTimeMs = 500L, volume = 0.9f),
                AudioVolumeKeyframe(localTimeMs = 4500L, volume = 0.2f)
            )
        )

        val draft = FullProjectDraft(
            draftId = "draft_batch3",
            title = "Batch 3 Pro Audio",
            project = Project(clips = listOf(clip)),
            layerItems = listOf(audioOverlay.toDraft()),
            clipAudioDsp = mapOf(clip.id to clipDsp.toDraft()),
            clipVolumeKeyframes = mapOf(clip.id to clipKfs.map { it.toDraft() })
        )
        val encoded = projectJson.encodeToString(draft)
        val decoded = decodeFullDraft(encoded)

        assertEquals(clipDsp, decoded.clipAudioDsp[clip.id]?.toDomain())
        assertEquals(clipKfs, decoded.clipVolumeKeyframes[clip.id]?.map { it.toDomain() })

        val decodedOv = decoded.layerItems.first().toDomain()
        assertEquals(audioOverlay.audioDsp, decodedOv.audioDsp)
        assertEquals(audioOverlay.volumeKeyframes, decodedOv.volumeKeyframes)

        // Legacy draft without clipAudioDsp, clipVolumeKeyframes, or overlay audioDsp / volumeKeyframes
        val legacyJson = """
            {
              "version": 2,
              "draftId": "legacy_pre_batch3",
              "title": "Legacy Audio Draft",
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
                  "id": "legacy_aud",
                  "type": "AUDIO",
                  "laneIndex": 0,
                  "zIndex": 0,
                  "startUs": 0,
                  "endUs": 3000000,
                  "mediaPath": "/storage/emulated/0/Music/old.mp3",
                  "volume": 0.75
                }
              ],
              "aspectRatioModeName": "RATIO_9_16"
            }
        """.trimIndent()

        val legacyDecoded = decodeFullDraft(legacyJson)
        assertTrue(legacyDecoded.clipAudioDsp.isEmpty())
        assertTrue(legacyDecoded.clipVolumeKeyframes.isEmpty())
        val legacyOv = legacyDecoded.layerItems.first().toDomain()
        assertEquals(AudioDspConfig.DEFAULT, legacyOv.audioDsp)
        assertTrue(legacyOv.volumeKeyframes.isEmpty())
        assertEquals(0.75f, legacyOv.volume, 0.0001f)
    }
}
