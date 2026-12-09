package com.flowcut.app.engine.nativeengine

import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.core.model.ClipRenderParams
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.AspectRatioMode
import com.flowcut.app.engine.BackgroundType
import com.flowcut.app.engine.ClipBackground
import com.flowcut.app.engine.ClipChromaKey
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.sqrt

class NativePhase3ARenderGraphAndSnapshotV3Test {

    @Test
    fun snapshotV3_roundTripPreservesAll12ColorAdjustsBackgroundChromaTransformEffectsAndTransitions() {
        val clipA = Clip(
            id = "clip-a",
            path = "file:///storage/clip_a.mp4",
            durationMs = 4_000L,
            width = 1920,
            height = 1080,
            rotation = 0,
            frameRate = 30,
            renderParams = ClipRenderParams(
                filter = ClipFilterParams(
                    filterPresetId = 5,
                    filterIntensity = 0.85f,
                    effectPresetId = 2,
                    effectIntensity = 0.65f
                )
            )
        )
        val clipB = Clip(
            id = "clip-b-still",
            path = "file:///storage/photo.jpg",
            durationMs = 3_000L,
            width = 1080,
            height = 1920,
            rotation = 0,
            frameRate = 30,
            isStill = true
        )
        val clipC = Clip(
            id = "clip-c-freeze",
            path = "file:///storage/clip_c.mp4",
            durationMs = 2_000L,
            width = 1920,
            height = 1080,
            rotation = 90,
            frameRate = 30
        )

        val freezeMap = TimeMap(
            inUs = 1_500_000L,
            outUs = 3_500_000L,
            speedNum = 0,
            speedDen = 1
        )

        val adjustA = ClipColorAdjust(
            brightness = 0.25f,
            contrast = 0.15f,
            saturation = -0.20f,
            exposure = 0.30f,
            warmth = 0.40f,
            tint = -0.15f,
            highlights = 0.22f,
            shadows = -0.18f,
            sharpness = 0.50f,
            vignette = 0.35f,
            clarity = 0.60f,
            sharpPlus = 0.75f
        )
        val bgA = ClipBackground(
            type = BackgroundType.BLUR,
            colorArgb = 0xFF102030.toInt(),
            blurLevel = 0.8f,
            gradientIndex = -1
        )
        val bgB = ClipBackground(
            type = BackgroundType.COLOR,
            colorArgb = 0xFF000000.toInt(),
            blurLevel = 0.5f,
            gradientIndex = 4
        )
        val chromaA = ClipChromaKey(
            enabled = true,
            colorArgb = 0xFF00CC44.toInt(),
            threshold = 0.42f,
            shadow = 0.28f
        )
        val transformA = ClipTransform(
            scale = 1.35f,
            panX = 0.12f,
            panY = -0.08f,
            rotationDeg = 15f,
            isFlippedH = true,
            cropLeft = 0.1f,
            cropTop = 0.05f,
            cropRight = 0.9f,
            cropBottom = 0.95f,
            customCropEnabled = true,
            cropAspectMode = AspectRatioMode.RATIO_1_1
        )

        val filterOverlay = OverlayItem(
            id = "ov-filter-1",
            type = LayerType.FILTER,
            laneIndex = 0,
            startUs = 500_000L,
            endUs = 2_500_000L,
            zIndex = 5,
            filterPresetId = 9,
            filterIntensity = 0.9f
        )
        val effectOverlay = OverlayItem(
            id = "ov-effect-1",
            type = LayerType.EFFECT,
            laneIndex = 1,
            startUs = 1_000_000L,
            endUs = 3_500_000L,
            zIndex = 8,
            effectPresetId = 3,
            effectIntensity = 0.72f
        )

        val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 42L,
            clips = listOf(clipA, clipB, clipC),
            overlays = listOf(filterOverlay, effectOverlay),
            aspectRatio = 9f / 16f,
            clipTimeMaps = mapOf(clipC.id to freezeMap),
            transitions = listOf(
                Transition(type = TransitionType.SLIDE, durationMs = 600L),
                Transition(type = TransitionType.NONE, durationMs = 0L)
            ),
            clipTransforms = mapOf(clipA.id to transformA),
            clipColorAdjusts = mapOf(clipA.id to adjustA),
            clipBackgrounds = mapOf(clipA.id to bgA, clipB.id to bgB),
            clipChromaKeys = mapOf(clipA.id to chromaA),
            liveFilterOverrides = mapOf(
                clipA.id to ClipFilterParams(
                    filterPresetId = 7,
                    filterIntensity = 0.92f,
                    effectPresetId = 2,
                    effectIntensity = 0.65f
                )
            ),
            junctionTransitionTypes = mapOf(0 to 5), // Slide Right override
            clipVolumes = mapOf(clipA.id to 0.8f),
            isMainTrackMuted = false
        )

        val (buf, writtenBytes) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snapshot)
        assertTrue(writtenBytes > 0)

        val parsed = NativeTimelineSnapshotMapper.deserializeFromBuffer(buf)
        assertNotNull(parsed)
        parsed!!

        assertEquals(42L, parsed.version)
        assertEquals(3, parsed.mainClips.size)
        assertEquals(1, parsed.transitions.size)
        assertEquals(2, parsed.overlayEffects.size)

        // Verify Clip A full Phase 3A v3 fields
        val pA = parsed.mainClips[0]
        assertFalse(pA.usesStaticTextureCache)
        assertEquals(7, pA.filterPresetId) // liveFilterOverrides takes precedence
        assertEquals(0.92f, pA.filterIntensity, 1e-4f)
        assertEquals(2, pA.effectPresetId)
        assertEquals(0.65f, pA.effectIntensity, 1e-4f)
        assertEquals(0.25f, pA.colorAdjust.brightness, 1e-4f)
        assertEquals(0.15f, pA.colorAdjust.contrast, 1e-4f)
        assertEquals(-0.20f, pA.colorAdjust.saturation, 1e-4f)
        assertEquals(0.30f, pA.colorAdjust.exposure, 1e-4f)
        assertEquals(0.40f, pA.colorAdjust.warmth, 1e-4f)
        assertEquals(-0.15f, pA.colorAdjust.tint, 1e-4f)
        assertEquals(0.22f, pA.colorAdjust.highlights, 1e-4f)
        assertEquals(-0.18f, pA.colorAdjust.shadows, 1e-4f)
        assertEquals(0.50f, pA.colorAdjust.sharpness, 1e-4f)
        assertEquals(0.35f, pA.colorAdjust.vignette, 1e-4f)
        assertEquals(0.60f, pA.colorAdjust.clarity, 1e-4f)
        assertEquals(0.75f, pA.colorAdjust.uhd, 1e-4f)
        assertEquals(2, pA.background.mode) // Blur
        assertEquals(0.8f, pA.background.blurLevel, 1e-4f)
        assertTrue(pA.chromaKey.enabled)
        assertEquals(0xFF00CC44.toInt(), pA.chromaKey.keyColorArgb)
        assertEquals(0.42f, pA.chromaKey.threshold, 1e-4f)
        assertEquals(0.28f, pA.chromaKey.shadow, 1e-4f)
        assertEquals(1.35f, pA.userScale, 1e-4f)
        assertEquals(0.12f, pA.panX, 1e-4f)
        assertEquals(-0.08f, pA.panY, 1e-4f)
        assertEquals(15f, pA.rotationDeg, 1e-4f)
        assertTrue(pA.isFlippedH)
        assertFalse(pA.isFlippedV)
        assertTrue(pA.customCropEnabled)
        assertEquals(1.0f, pA.targetCropAspect, 1e-4f)

        // Verify Clip B (still image + gradient background)
        val pB = parsed.mainClips[1]
        assertTrue(pB.isStill)
        assertTrue(pB.usesStaticTextureCache)
        assertEquals(3, pB.background.mode) // Vertical gradient mode
        assertEquals(4, pB.background.gradientIndex)

        // Verify Clip C (freeze frame)
        val pC = parsed.mainClips[2]
        assertTrue(pC.isFreeze)
        assertTrue(pC.usesStaticTextureCache)
        assertEquals(1_500_000L, pC.sourceStartUs)

        // Verify transition junction override (5 = Slide Right)
        val tr0 = parsed.transitions[0]
        assertEquals(0, tr0.junctionIndex)
        assertEquals(5, tr0.typeGlId)
        assertEquals(600_000L, tr0.durationUs)

        // Verify overlay FILTER & EFFECT lanes
        val fx0 = parsed.overlayEffects[0]
        assertFalse(fx0.isEffect)
        assertEquals(9, fx0.presetId)
        assertEquals(0.9f, fx0.intensity, 1e-4f)
        val fx1 = parsed.overlayEffects[1]
        assertTrue(fx1.isEffect)
        assertEquals(3, fx1.presetId)
        assertEquals(0.72f, fx1.intensity, 1e-4f)
    }

    @Test
    fun incrementalDiff_colorFilterBackgroundTransformTransitionEditsProduceZeroDecoderTeardowns() {
        val clip = Clip(
            id = "clip-1",
            path = "file:///storage/video.mp4",
            durationMs = 5_000L,
            width = 1920,
            height = 1080,
            rotation = 0
        )

        val before = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 1L,
            clips = listOf(clip),
            overlays = emptyList(),
            aspectRatio = 16f / 9f,
            clipColorAdjusts = mapOf(clip.id to ClipColorAdjust.DEFAULT),
            clipBackgrounds = mapOf(clip.id to ClipBackground.DEFAULT),
            clipTransforms = mapOf(clip.id to ClipTransform.DEFAULT),
            liveFilterOverrides = emptyMap()
        )

        val after = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 2L,
            clips = listOf(
                clip.copy(
                    renderParams = ClipRenderParams(
                        filter = ClipFilterParams(effectPresetId = 4, effectIntensity = 0.8f)
                    )
                )
            ),
            overlays = emptyList(),
            aspectRatio = 16f / 9f,
            clipColorAdjusts = mapOf(clip.id to ClipColorAdjust(brightness = 0.4f, clarity = 0.7f, sharpPlus = 0.5f)),
            clipBackgrounds = mapOf(clip.id to ClipBackground(type = BackgroundType.BLUR, blurLevel = 0.9f)),
            clipTransforms = mapOf(clip.id to ClipTransform(scale = 1.25f, rotationDeg = 12f, isFlippedH = true)),
            liveFilterOverrides = mapOf(
                clip.id to ClipFilterParams(
                    filterPresetId = 3,
                    filterIntensity = 0.85f,
                    effectPresetId = 4,
                    effectIntensity = 0.8f
                )
            )
        )

        val diff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(before, after)
        assertEquals(1, diff.size)
        assertEquals(IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY, diff[0].kind)
        assertTrue(diff.none {
            it.kind == IncrementalVideoDiffKind.ADDED ||
                it.kind == IncrementalVideoDiffKind.REMOVED ||
                it.kind == IncrementalVideoDiffKind.MEDIA_CHANGED
        })
    }

    @Test
    fun wireFormatV1AndV2Buffers_deserializeWithBackwardCompatibility() {
        for (ver in listOf(NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V1, NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V2)) {
            val buf = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(NativeTimelineSnapshotMapper.WIRE_MAGIC)
            buf.putInt(ver)
            buf.putLong(10L + ver)
            buf.putLong(3_000_000L)
            buf.putInt(1080)
            buf.putInt(1920)
            buf.putFloat(30f)
            buf.putInt(1) // 1 main clip
            buf.putInt(0) // 0 overlays
            buf.putInt(1) // 1 audio
            buf.putInt(0) // 0 transitions

            // Main clip (v1/v2 layout)
            buf.putInt(1001)
            writeString(buf, "legacy-clip")
            writeString(buf, "file:///legacy.mp4")
            buf.put(1)
            buf.putInt(0)
            buf.putLong(0L)
            buf.putLong(3_000_000L)
            buf.putInt(1)
            buf.putLong(0L); buf.putLong(3_000_000L)
            buf.putLong(0L); buf.putLong(3_000_000L)
            buf.putInt(1); buf.putInt(1); buf.put(0)
            buf.putInt(1920); buf.putInt(1080); buf.putInt(0); buf.putInt(30)
            buf.put(0) // isStill
            buf.putFloat(0.5f); buf.putFloat(0.5f); buf.putFloat(1f); buf.putFloat(1f); buf.putFloat(0f)
            buf.putFloat(0f); buf.putFloat(0f); buf.putFloat(1f); buf.putFloat(1f)
            buf.putFloat(1f); buf.put(1)
            buf.putInt(4); buf.putFloat(0.75f); buf.putInt(1); buf.putFloat(0.6f)
            buf.putFloat(0.2f); buf.putFloat(1.3f); buf.putFloat(0.8f)

            // Audio item
            buf.putInt(2001)
            writeString(buf, "legacy-audio")
            writeString(buf, "file:///legacy.m4a")
            buf.putLong(0L); buf.putLong(3_000_000L)
            buf.putInt(1)
            buf.putLong(0L); buf.putLong(3_000_000L); buf.putLong(0L); buf.putLong(3_000_000L)
            buf.putInt(1); buf.putInt(1); buf.put(0)
            buf.putFloat(0.9f); buf.put(0)
            buf.putLong(100_000L); buf.putLong(200_000L)
            if (ver >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V2) {
                buf.putInt(NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY)
            }

            buf.flip()
            val parsed = NativeTimelineSnapshotMapper.deserializeFromBuffer(buf)
            assertNotNull("v$ver should deserialize cleanly", parsed)
            parsed!!
            assertEquals(1, parsed.mainClips.size)
            assertEquals(4, parsed.mainClips[0].filterPresetId)
            assertEquals(0.2f, parsed.mainClips[0].colorAdjust.brightness, 1e-4f)
            assertEquals(0.3f, parsed.mainClips[0].colorAdjust.contrast, 1e-4f)
            assertEquals(-0.2f, parsed.mainClips[0].colorAdjust.saturation, 1e-4f)
            assertEquals(0, parsed.overlayEffects.size)
            if (ver == NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V2) {
                assertEquals(NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY, parsed.audioItems[0].trackKind)
            }
        }
    }

    @Test
    fun transitionEasingAndEqualPowerAudioCrossfade_invariantsHold() {
        assertEquals(0.0f, NativeTimelineSnapshotMapper.easeTransitionProgress(0.0f), 1e-5f)
        assertEquals(0.5f, NativeTimelineSnapshotMapper.easeTransitionProgress(0.5f), 1e-5f)
        assertEquals(1.0f, NativeTimelineSnapshotMapper.easeTransitionProgress(1.0f), 1e-5f)

        var prev = -1f
        for (i in 0..100) {
            val p = i / 100f
            val eased = NativeTimelineSnapshotMapper.easeTransitionProgress(p)
            assertTrue("ease($p) must be monotonically non-decreasing", eased >= prev)
            prev = eased

            // Equal-power invariant: gainA^2 + gainB^2 == 1.0
            val (gainA, gainB) = NativeTimelineSnapshotMapper.computeEqualPowerCrossfadeGains(p)
            val powerSum = gainA * gainA + gainB * gainB
            assertEquals("constant-power failed at p=$p", 1.0f, powerSum, 1e-4f)
        }

        val (startA, startB) = NativeTimelineSnapshotMapper.computeEqualPowerCrossfadeGains(0f)
        assertEquals(1.0f, startA, 1e-5f)
        assertEquals(0.0f, startB, 1e-5f)

        val (midA, midB) = NativeTimelineSnapshotMapper.computeEqualPowerCrossfadeGains(0.5f)
        val expectedMid = (sqrt(2.0) / 2.0).toFloat()
        assertEquals(expectedMid, midA, 1e-4f)
        assertEquals(expectedMid, midB, 1e-4f)

        val (endA, endB) = NativeTimelineSnapshotMapper.computeEqualPowerCrossfadeGains(1f)
        assertEquals(0.0f, endA, 1e-5f)
        assertEquals(1.0f, endB, 1e-5f)
    }

    @Test
    fun resolveTransitionGlType_matchesTransitionRendererIds0Through8() {
        assertEquals(0, NativeTimelineSnapshotMapper.resolveTransitionGlType(TransitionType.NONE, -1))
        assertEquals(1, NativeTimelineSnapshotMapper.resolveTransitionGlType(TransitionType.FADE, -1))
        assertEquals(4, NativeTimelineSnapshotMapper.resolveTransitionGlType(TransitionType.SLIDE, -1))
        assertEquals(6, NativeTimelineSnapshotMapper.resolveTransitionGlType(TransitionType.ZOOM, -1))
        assertEquals(8, NativeTimelineSnapshotMapper.resolveTransitionGlType(TransitionType.CIRCLE, -1))
        for (overrideId in 1..8) {
            assertEquals(overrideId, NativeTimelineSnapshotMapper.resolveTransitionGlType(TransitionType.NONE, overrideId))
        }
    }

    private fun writeString(buf: ByteBuffer, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        buf.putInt(bytes.size)
        buf.put(bytes)
    }
}
