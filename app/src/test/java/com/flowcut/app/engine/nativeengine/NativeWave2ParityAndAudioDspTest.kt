package com.flowcut.app.engine.nativeengine

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.ClipAnimation
import com.flowcut.app.engine.LayerAnimationEvaluator
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.model.Clip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Wave 2 Stabilization JVM parity test suite verifying:
 *  1. Snapshot v5 round-trip for main-clip animations + keyframes, filter/effect overlay animations,
 *     audio overlay `AUDIO_IN/OUT/LOOP` animations, and piecewise multi-segment audio `TimeMap` speed
 *     ramps up to `10.0x` + freeze-silence segments.
 *  2. Full backward compatibility deserializing wire formats v1, v2, v3, and v4.
 *  3. Zero video decoder teardowns (`TRANSFORM_OR_PARAMS_ONLY` / empty structural diff) on animation
 *     and keyframe edits across all 3 restored animation targets.
 *  4. Exact 1-to-1 parity with `ClipAudioContributor` for quadratic perceptual gain (`slider^2` up to
 *     `4.0x` boost), `1/sqrt(N)` multi-stream headroom, and unified Preview == Export `softLimit`.
 *  5. Piecewise `TimeMap` speed ramp & `>4.0x` (`6.0x`, `10.0x`) timestamp/duration sync parity with
 *     Kotlin `TimeMap` plus `AUDIO_IN/OUT/LOOP` animation gain parity with `LayerAnimationEvaluator`.
 */
class NativeWave2ParityAndAudioDspTest {

    @Test
    fun snapshotV5_roundTripsAllThreeAnimationTargetsKeyframesAndPiecewise10xAudioTimeMap() {
        assertEquals(5, NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION)

        val clip = Clip("main_clip_1", "/movies/hero.mp4", 6_000L, 1920, 1080, 0)
        val mainAnim = ClipAnimation(
            inType = 2, // Zoom In
            inDurationUs = 600_000L,
            outType = 1, // Fade Out
            outDurationUs = 450_000L,
            loopType = 1, // Pulse
            loopDurationUs = 1_200_000L
        )
        val mainKfs = listOf(
            OverlayKeyframe(offsetUs = 0L, panX = -0.1f, panY = 0.0f, scale = 1.0f, rotationDeg = 0f, opacity = 0.85f),
            OverlayKeyframe(offsetUs = 3_000_000L, panX = 0.15f, panY = -0.05f, scale = 1.35f, rotationDeg = 12f, opacity = 1.0f)
        )
        // Piecewise speed curve: 0.5x (0..1s) -> 8.0x (1s..2s) -> Freeze silence (2s..3s) -> 10.0x (3s..6s)
        val piecewiseSegments = listOf(
            NativeSnapshotTimeSegment(
                localTimelineStartUs = 0L,
                localTimelineEndUs = 1_000_000L,
                sourceStartUs = 0L,
                sourceEndUs = 500_000L,
                speedNum = 1,
                speedDen = 2,
                isFreeze = false
            ),
            NativeSnapshotTimeSegment(
                localTimelineStartUs = 1_000_000L,
                localTimelineEndUs = 2_000_000L,
                sourceStartUs = 500_000L,
                sourceEndUs = 8_500_000L,
                speedNum = 8,
                speedDen = 1,
                isFreeze = false
            ),
            NativeSnapshotTimeSegment(
                localTimelineStartUs = 2_000_000L,
                localTimelineEndUs = 3_000_000L,
                sourceStartUs = 8_500_000L,
                sourceEndUs = 8_500_000L,
                speedNum = 0,
                speedDen = 1,
                isFreeze = true
            ),
            NativeSnapshotTimeSegment(
                localTimelineStartUs = 3_000_000L,
                localTimelineEndUs = 6_000_000L,
                sourceStartUs = 8_500_000L,
                sourceEndUs = 38_500_000L,
                speedNum = 10,
                speedDen = 1,
                isFreeze = false
            )
        )

        val filterOverlay = OverlayItem(
            id = "flt_1",
            type = LayerType.FILTER,
            laneIndex = 0,
            zIndex = 5,
            startUs = 500_000L,
            endUs = 4_500_000L,
            filterPresetId = 3,
            filterIntensity = 0.85f,
            animInType = 1, // Fade In
            animInDurationUs = 400_000L,
            animOutType = 2, // Sharp Cut / Fade Out
            animOutDurationUs = 350_000L,
            animLoopType = 1, // Pulse
            animLoopDurationUs = 900_000L
        )
        val effectOverlay = OverlayItem(
            id = "fx_1",
            type = LayerType.EFFECT,
            laneIndex = 1,
            zIndex = 6,
            startUs = 1_000_000L,
            endUs = 5_000_000L,
            effectPresetId = 4,
            effectIntensity = 0.75f,
            animInType = 2,
            animInDurationUs = 500_000L,
            animOutType = 1,
            animOutDurationUs = 500_000L,
            animLoopType = 2,
            animLoopDurationUs = 700_000L
        )
        val audioOverlay = OverlayItem(
            id = "bgm_1",
            type = LayerType.AUDIO,
            laneIndex = 0,
            zIndex = 1,
            startUs = 0L,
            endUs = 6_000_000L,
            mediaPath = "/music/theme.m4a",
            volume = 1.6f,
            fadeInUs = 300_000L,
            fadeOutUs = 400_000L,
            speed = 8.5f,
            animInType = 2, // Audio Swell In
            animInDurationUs = 800_000L,
            animOutType = 1, // Audio Fade Out
            animOutDurationUs = 600_000L,
            animLoopType = 1, // Audio Pulse
            animLoopDurationUs = 1_000_000L
        )

        val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 77L,
            clips = listOf(clip),
            overlays = listOf(filterOverlay, effectOverlay, audioOverlay),
            aspectRatio = 9f / 16f,
            clipAnimations = mapOf(clip.id to mainAnim),
            clipKeyframes = mapOf(clip.id to mainKfs),
            clipTimeSegments = mapOf(clip.id to piecewiseSegments)
        )

        val (buf, written) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snapshot)
        assertTrue("Serialized buffer must be non-empty", written > 100)

        val parsed = NativeTimelineSnapshotMapper.deserializeFromBuffer(buf)
        assertNotNull("v5 snapshot must deserialize cleanly", parsed)
        parsed!!

        assertEquals(77L, parsed.version)
        assertEquals(1, parsed.mainClips.size)
        val parsedMain = parsed.mainClips[0]
        assertEquals(2, parsedMain.animation.inType)
        assertEquals(600_000L, parsedMain.animation.inDurationUs)
        assertEquals(1, parsedMain.animation.outType)
        assertEquals(450_000L, parsedMain.animation.outDurationUs)
        assertEquals(1, parsedMain.animation.loopType)
        assertEquals(1_200_000L, parsedMain.animation.loopDurationUs)
        assertEquals(2, parsedMain.keyframes.size)
        assertEquals(1.35f, parsedMain.keyframes[1].scale, 1e-4f)
        assertEquals(4, parsedMain.timeSegments.size)
        assertEquals(10.0f, parsedMain.timeSegments[3].effectiveSpeed, 1e-4f)
        assertTrue(parsedMain.timeSegments[2].isFreeze)

        // Filter & Effect overlay animations round-trip
        assertEquals(2, parsed.overlayEffects.size)
        assertEquals(1, parsed.overlayEffects[0].animation.inType)
        assertEquals(400_000L, parsed.overlayEffects[0].animation.inDurationUs)
        assertEquals(2, parsed.overlayEffects[0].animation.outType)
        assertEquals(1, parsed.overlayEffects[0].animation.loopType)
        assertEquals(2, parsed.overlayEffects[1].animation.inType)
        assertEquals(2, parsed.overlayEffects[1].animation.loopType)

        // Main audio carries piecewise 10x + freeze TimeMap; Audio overlay carries 8.5x speed + AUDIO_IN/OUT/LOOP
        assertEquals(2, parsed.audioItems.size)
        val parsedMainAudio = parsed.audioItems[0]
        assertEquals(4, parsedMainAudio.timeSegments.size)
        assertEquals(8.0f, parsedMainAudio.timeSegments[1].effectiveSpeed, 1e-4f)
        assertTrue(parsedMainAudio.timeSegments[2].isFreeze)
        assertEquals(10.0f, parsedMainAudio.timeSegments[3].effectiveSpeed, 1e-4f)

        val parsedBgm = parsed.audioItems[1]
        assertEquals(8.5f, parsedBgm.speed, 1e-3f)
        assertEquals(2, parsedBgm.animation.inType)
        assertEquals(800_000L, parsedBgm.animation.inDurationUs)
        assertEquals(1, parsedBgm.animation.outType)
        assertEquals(600_000L, parsedBgm.animation.outDurationUs)
        assertEquals(1, parsedBgm.animation.loopType)
        assertEquals(1_000_000L, parsedBgm.animation.loopDurationUs)
    }

    @Test
    fun snapshotDeserializer_preservesBackwardCompatibilityWithWireV1V2V3AndV4() {
        for (wireVer in listOf(
            NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V1,
            NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V2,
            NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V3,
            NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V4
        )) {
            val buf = buildLegacyWireBuffer(wireVer)
            val parsed = NativeTimelineSnapshotMapper.deserializeFromBuffer(buf)
            assertNotNull("Wire format v$wireVer must deserialize cleanly", parsed)
            parsed!!
            assertEquals(wireVer.toLong(), parsed.version)
            assertEquals(1, parsed.mainClips.size)
            assertEquals("legacy_clip_$wireVer", parsed.mainClips[0].stableKey)
            assertEquals(1, parsed.audioItems.size)
            assertEquals(0, parsed.audioItems[0].animation.inType)
            if (wireVer >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V3) {
                assertEquals(1, parsed.overlayEffects.size)
                assertEquals(0, parsed.overlayEffects[0].animation.inType)
            } else {
                assertEquals(0, parsed.overlayEffects.size)
            }
            if (wireVer >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V4) {
                assertEquals(3, parsed.mainClips[0].mask.type)
                assertEquals(2, parsed.mainClips[0].animation.inType)
            }
        }
    }

    @Test
    fun animationAndKeyframeEdits_causeZeroVideoDecoderTeardowns() {
        val clip = Clip("c1", "/movies/a.mp4", 5_000L, 1920, 1080, 0)
        val filterBase = OverlayItem(
            id = "flt1", type = LayerType.FILTER, laneIndex = 0, zIndex = 5, startUs = 0L, endUs = 4_000_000L,
            filterPresetId = 2, filterIntensity = 0.8f, animInType = 0
        )
        val audioBase = OverlayItem(
            id = "aud1", type = LayerType.AUDIO, laneIndex = 0, zIndex = 1, startUs = 0L, endUs = 4_000_000L,
            mediaPath = "/music/bgm.aac", volume = 1.0f, animInType = 0
        )

        val snap1 = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 1L,
            clips = listOf(clip),
            overlays = listOf(filterBase, audioBase),
            aspectRatio = 16f / 9f,
            clipAnimations = mapOf(clip.id to ClipAnimation(inType = 0)),
            clipKeyframes = emptyMap()
        )

        // Edit ALL 3 animation targets + add main-clip keyframes
        val snap2 = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 2L,
            clips = listOf(clip),
            overlays = listOf(
                filterBase.copy(animInType = 1, animOutType = 1, animLoopType = 1),
                audioBase.copy(animInType = 2, animOutType = 1, animLoopType = 1)
            ),
            aspectRatio = 16f / 9f,
            clipAnimations = mapOf(clip.id to ClipAnimation(inType = 2, outType = 1, loopType = 1)),
            clipKeyframes = mapOf(
                clip.id to listOf(
                    OverlayKeyframe(0L, 0f, 0f, 1.0f, 0f, 1.0f),
                    OverlayKeyframe(2_000_000L, 0.2f, 0.1f, 1.3f, 10f, 0.9f)
                )
            )
        )

        val diff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(snap1, snap2)
        assertEquals(1, diff.size)
        assertEquals(IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY, diff[0].kind)
        assertTrue(
            "Zero ADDED / REMOVED / MEDIA_CHANGED teardowns allowed on animation edits",
            diff.none {
                it.kind == IncrementalVideoDiffKind.ADDED ||
                    it.kind == IncrementalVideoDiffKind.REMOVED ||
                    it.kind == IncrementalVideoDiffKind.MEDIA_CHANGED
            }
        )
    }

    @Test
    fun quadraticPerceptualGainHeadroomAndUnifiedSoftLimiter_matchDspSpecExactly() {
        // 1. Quadratic perceptual gain parity (0.0 .. 2.0 slider -> 0.0 .. 4.0 gain)
        val sliders = floatArrayOf(0.0f, 0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        for (v in sliders) {
            val clamped = v.coerceIn(0f, 2f)
            val expectedGain = if (clamped <= 1.0f) clamped * clamped else 1.0f + (clamped - 1.0f) * 3.0f
            val nativeMirrorGain = NativeAudioTrackSpec.computePerceptualGain(v)
            assertEquals("Perceptual gain mismatch at slider=$v", expectedGain, nativeMirrorGain, 1e-6f)
        }
        assertEquals(0.25f, NativeAudioTrackSpec.computePerceptualGain(0.5f), 1e-6f)
        assertEquals(4.0f, NativeAudioTrackSpec.computePerceptualGain(2.0f), 1e-6f)
        assertEquals(4.0f, NativeAudioTrackSpec.computePerceptualGain(5.0f), 1e-6f) // clamps at 2.0 -> 4.0x
        assertEquals(0.0f, NativeAudioTrackSpec.computePerceptualGain(Float.NaN), 1e-6f)

        // 2. Multi-stream equal-power headroom 1/sqrt(N) parity
        for (n in 0..8) {
            val expectedHeadroom = if (n <= 1) 1.0f else (1.0 / kotlin.math.sqrt(n.toDouble())).toFloat()
            val nativeMirrorHeadroom = NativeAudioTrackSpec.computeMultiStreamHeadroomGain(n)
            assertEquals("Headroom mismatch at activeStreams=$n", expectedHeadroom, nativeMirrorHeadroom, 1e-6f)
        }
        assertEquals(1.0f, NativeAudioTrackSpec.computeMultiStreamHeadroomGain(1), 1e-6f)
        assertEquals(0.70710677f, NativeAudioTrackSpec.computeMultiStreamHeadroomGain(2), 1e-5f)
        assertEquals(0.5f, NativeAudioTrackSpec.computeMultiStreamHeadroomGain(4), 1e-5f)

        // 3. Unified soft limiter parity (Preview NativeOboeMixer == Export NativeAudioMixerPipeline)
        val samples = floatArrayOf(-5.0f, -2.0f, -1.0f, -0.6f, -0.3f, 0.0f, 0.3f, 0.6f, 0.8f, 1.2f, 2.5f, 10.0f)
        for (x in samples) {
            val nativeLimited = NativeAudioTrackSpec.softLimit(x)
            assertTrue("softLimit must stay strictly inside (-0.99, +0.99)", kotlin.math.abs(nativeLimited) < 0.99f)
            if (kotlin.math.abs(x) <= 0.6f) {
                assertEquals("Linear region must be transparent at x=$x", x, nativeLimited, 1e-6f)
            }
        }
        // Linear transparent region |x| <= 0.6f
        assertEquals(0.42f, NativeAudioTrackSpec.softLimit(0.42f), 1e-7f)
        assertEquals(-0.6f, NativeAudioTrackSpec.softLimit(-0.6f), 1e-7f)
        // Non-finite guard
        assertEquals(0.0f, NativeAudioTrackSpec.softLimit(Float.NaN), 1e-7f)
        assertEquals(0.0f, NativeAudioTrackSpec.softLimit(Float.POSITIVE_INFINITY), 1e-7f)
    }

    @Test
    fun highSpeedAudioUpTo10xAndPiecewiseTimeMapSync_matchesKotlinTimeMapAndAudioAnimationCurves() {
        // 1. Speed bounds allow 0.1x..10.0x (removing old 0.25x..4.0x clamp)
        assertEquals(0.1f, NativeAudioTrackSpec.MIN_SPEED, 1e-6f)
        assertEquals(10.0f, NativeAudioTrackSpec.MAX_SPEED, 1e-6f)

        // Verify 6.0x and 10.0x durations & source timestamps match Kotlin TimeMap microsecond-for-microsecond
        val tm6x = TimeMap(inUs = 1_000_000L, outUs = 13_000_000L, speedNum = 6, speedDen = 1)
        assertEquals(2_000_000L, tm6x.timelineDurationUs())
        assertEquals(7_000_000L, tm6x.sourceUs(1_000_000L))

        val tm10x = TimeMap(inUs = 0L, outUs = 30_000_000L, speedNum = 10, speedDen = 1)
        assertEquals(3_000_000L, tm10x.timelineDurationUs())
        assertEquals(15_000_000L, tm10x.sourceUs(1_500_000L))

        val clip10x = Clip("fast_10x", "/movies/timelapse.mp4", 3_000L, 1920, 1080, 0)
        val snap10x = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 1L,
            clips = listOf(clip10x),
            overlays = emptyList(),
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(clip10x.id to tm10x)
        )
        assertEquals(10.0f, snap10x.audioItems[0].speed, 1e-4f)
        assertEquals(30_000_000L, snap10x.audioItems[0].sourceEndUs)
        assertEquals(3_000_000L, snap10x.audioItems[0].timelineEndUs)

        // 2. AUDIO_IN / AUDIO_OUT / AUDIO_LOOP gain envelope parity with LayerAnimationEvaluator
        val audioAnim = NativeSnapshotAnimation(
            inType = 1, // Fade In
            inDurationUs = 1_000_000L,
            outType = 1, // Fade Out
            outDurationUs = 1_000_000L,
            loopType = 1, // Pulse
            loopDurationUs = 1_000_000L
        )
        val durUs = 4_000_000L
        for (sampleUs in longArrayOf(0L, 250_000L, 500_000L, 1_500_000L, 2_250_000L, 3_500_000L, 4_000_000L)) {
            val expectedAnimGain = LayerAnimationEvaluator.evaluateAudioAnimationGain(
                inType = audioAnim.inType,
                inDurationUs = audioAnim.inDurationUs,
                outType = audioAnim.outType,
                outDurationUs = audioAnim.outDurationUs,
                loopType = audioAnim.loopType,
                loopDurationUs = audioAnim.loopDurationUs,
                localUs = sampleUs,
                layerDurationUs = durUs
            )
            val expectedTotal = NativeAudioTrackSpec.computePerceptualGain(1.5f) * expectedAnimGain
            val actualTotal = NativeAudioTrackSpec.computeEnvelopeGain(
                localUs = sampleUs,
                clipDurationUs = durUs,
                fadeInUs = 0L,
                fadeOutUs = 0L,
                volume = 1.5f,
                muted = false,
                animation = audioAnim
            )
            assertEquals("Audio animation envelope mismatch at t=${sampleUs}us", expectedTotal, actualTotal, 1e-5f)
        }
    }

    private fun buildLegacyWireBuffer(wireVersion: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
        fun putStr(s: String) {
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            buf.putInt(bytes.size)
            buf.put(bytes)
        }
        buf.putInt(NativeTimelineSnapshotMapper.WIRE_MAGIC)
        buf.putInt(wireVersion)
        buf.putLong(wireVersion.toLong()) // snapshot version
        buf.putLong(4_000_000L) // totalDurationUs
        buf.putInt(1080)
        buf.putInt(1920)
        buf.putFloat(30f)
        buf.putInt(1) // mainCount
        buf.putInt(0) // overlayCount
        buf.putInt(1) // audioCount
        buf.putInt(0) // transitionCount
        if (wireVersion >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V3) {
            buf.putInt(1) // overlayEffectCount
        }
        if (wireVersion >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V4) {
            buf.putInt(0) // graphicOverlayCount
        }

        // 1 main video clip
        buf.putInt(101)
        putStr("legacy_clip_$wireVersion")
        putStr("/movies/legacy.mp4")
        buf.put(1.toByte()) // isMain
        buf.putInt(0) // zOrder
        buf.putLong(0L); buf.putLong(4_000_000L)
        buf.putInt(1) // 1 segment
        buf.putLong(0L); buf.putLong(4_000_000L)
        buf.putLong(0L); buf.putLong(4_000_000L)
        buf.putInt(1); buf.putInt(1); buf.put(0.toByte())
        buf.putInt(1920); buf.putInt(1080); buf.putInt(0); buf.putInt(30); buf.put(0.toByte())
        // transform
        buf.putFloat(0.5f); buf.putFloat(0.5f); buf.putFloat(1f); buf.putFloat(1f); buf.putFloat(0f)
        buf.putFloat(0f); buf.putFloat(0f); buf.putFloat(1f); buf.putFloat(1f); buf.putFloat(1f)
        buf.put(1.toByte())
        // legacy filter/color
        buf.putInt(0); buf.putFloat(0.8f); buf.putInt(0); buf.putFloat(0.7f)
        buf.putFloat(0f); buf.putFloat(1f); buf.putFloat(1f)
        if (wireVersion >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V3) {
            buf.putFloat(0f); buf.putFloat(0f); buf.putFloat(1f); buf.putFloat(0f)
            buf.put(0.toByte()); buf.put(0.toByte()); buf.put(0.toByte()); buf.putFloat(0f)
            repeat(12) { buf.putFloat(0f) }
            buf.putInt(0); buf.putInt(0xFF000000.toInt()); buf.putFloat(0.5f); buf.putInt(-1)
            buf.put(0.toByte()); buf.putInt(0xFF00FF00.toInt()); buf.putFloat(0.35f); buf.putFloat(0.2f)
        }
        if (wireVersion >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V4) {
            // mask + animation + 0 keyframes
            buf.putInt(3); buf.putFloat(0.1f); buf.put(0.toByte())
            buf.putInt(2); buf.putLong(500_000L); buf.putInt(0); buf.putLong(500_000L); buf.putInt(0); buf.putLong(1_000_000L)
            buf.putInt(0)
        }

        // 1 audio item (no v5 trailing animation in v1..v4)
        buf.putInt(201)
        putStr("legacy_aud_$wireVersion")
        putStr("/music/legacy.aac")
        buf.putLong(0L); buf.putLong(4_000_000L)
        buf.putInt(1)
        buf.putLong(0L); buf.putLong(4_000_000L)
        buf.putLong(0L); buf.putLong(4_000_000L)
        buf.putInt(1); buf.putInt(1); buf.put(0.toByte())
        buf.putFloat(1.0f); buf.put(0.toByte())
        buf.putLong(0L); buf.putLong(0L)
        if (wireVersion >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V2) {
            buf.putInt(NativeAudioTrackSpec.TRACK_KIND_MAIN)
        }

        // 1 overlayEffect for v3/v4 (no v5 trailing animation)
        if (wireVersion >= NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V3) {
            buf.putInt(301)
            putStr("legacy_fx_$wireVersion")
            buf.put(1.toByte())
            buf.putInt(5)
            buf.putLong(0L); buf.putLong(2_000_000L)
            buf.putInt(2)
            buf.putFloat(0.75f)
        }

        buf.flip()
        return buf
    }
}
