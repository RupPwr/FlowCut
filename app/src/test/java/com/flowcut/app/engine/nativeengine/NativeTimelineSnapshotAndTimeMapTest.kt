package com.flowcut.app.engine.nativeengine

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.core.model.ClipRenderParams
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class NativeTimelineSnapshotAndTimeMapTest {

    private data class WireTimeSegment(
        val localStartUs: Long,
        val localEndUs: Long,
        val sourceStartUs: Long,
        val sourceEndUs: Long,
        val speedNum: Int,
        val speedDen: Int,
        val isFreeze: Boolean
    ) {
        /** Exact mirror of `NativeTimeMap::timelineToSourceUs` 128-bit integer math. */
        fun evalSourceUs(localTimelineUs: Long): Long {
            val clamped = localTimelineUs.coerceIn(localStartUs, localEndUs)
            if (isFreeze || speedNum <= 0) return sourceStartUs
            val delta = clamped - localStartUs
            val scaled = BigInteger.valueOf(delta)
                .multiply(BigInteger.valueOf(speedNum.toLong()))
                .divide(BigInteger.valueOf(speedDen.toLong()))
                .longValueExact()
            val mapped = sourceStartUs + scaled
            return mapped.coerceIn(sourceStartUs, maxOf(sourceStartUs, sourceEndUs))
        }
    }

    @Test
    fun singleJniGateway_onlyNativeEngineBridgeDeclaresNativeMethods() {
        val bridgeNativeCount = NativeEngineBridge::class.java.declaredMethods
            .count { Modifier.isNative(it.modifiers) }
        val poolBridgeNativeCount = NativeVideoPoolBridge::class.java.declaredMethods
            .count { Modifier.isNative(it.modifiers) }
        val layoutMathNativeCount = NativePreviewLayoutMath::class.java.declaredMethods
            .count { Modifier.isNative(it.modifiers) }

        assertTrue("NativeEngineBridge must host all JNI native methods", bridgeNativeCount >= 20)
        assertEquals("NativeVideoPoolBridge must delegate cleanly with 0 native methods", 0, poolBridgeNativeCount)
        assertEquals("NativePreviewLayoutMath must delegate cleanly with 0 native methods", 0, layoutMathNativeCount)
    }

    @Test
    fun handleRegistryBridge_degradesGracefullyOnJvm() {
        assertEquals(0L, NativeEngineBridge.createSession())
        NativeEngineBridge.destroySession(0L)
        NativeEngineBridge.destroySession(99L)
        NativeEngineBridge.detachDisplaySurface(99L)
        NativeEngineBridge.requestRender(99L)

        val directBuf = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
        val summary = NativeEngineBridge.applyTimelineSnapshot(0L, directBuf, 64)
        assertFalse(summary.applied)
        assertFalse(summary.hasStructuralDecoderChanges)
    }

    @Test
    fun nativeTimeMap_matchesKotlinTimeMapParityAcrossSpeedsTrimAndFreeze() {
        val cases = listOf(
            "normal_1x" to TimeMap(inUs = 0L, outUs = 5_000_000L, speedNum = 1, speedDen = 1),
            "slowmo_0_5x" to TimeMap(inUs = 1_000_000L, outUs = 4_000_000L, speedNum = 1, speedDen = 2),
            "fast_2x" to TimeMap(inUs = 500_000L, outUs = 6_500_000L, speedNum = 2, speedDen = 1),
            "fractional_1_5x" to TimeMap(inUs = 250_000L, outUs = 6_250_000L, speedNum = 3, speedDen = 2),
            "trimmed_1x" to TimeMap(inUs = 2_000_000L, outUs = 7_000_000L, speedNum = 1, speedDen = 1),
            "freeze_hold" to TimeMap(inUs = 3_250_000L, outUs = 6_250_000L, speedNum = 0, speedDen = 100)
        )

        for ((label, ktTimeMap) in cases) {
            val timelineDurUs = ktTimeMap.timelineDurationUs()
            val clip = Clip(
                id = "clip_$label",
                path = "/storage/emulated/0/Movies/$label.mp4",
                durationMs = (timelineDurUs / 1000L).coerceAtLeast(1L),
                width = 1920,
                height = 1080,
                rotation = 0,
                frameRate = 30
            )
            val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 7L,
                clips = listOf(clip),
                overlays = emptyList(),
                aspectRatio = 16f / 9f,
                clipTimeMaps = mapOf(clip.id to ktTimeMap)
            )
            val (buf, written) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snapshot)
            assertTrue("Serialized snapshot for $label must be non-empty", written > 52)

            // Parse binary header & first main clip segment exactly as NativeTimelineSnapshot.cpp does.
            buf.order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(NativeTimelineSnapshotMapper.WIRE_MAGIC, buf.int)
            assertEquals(NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION, buf.int)
            assertEquals(7L, buf.long)
            assertEquals(timelineDurUs, buf.long)
            buf.int // canvasW
            buf.int // canvasH
            buf.float // canvasFps
            assertEquals(1, buf.int) // mainCount
            assertEquals(0, buf.int) // overlayCount
            val expectedAudioCount = if (ktTimeMap.speedNum == 0) 0 else 1
            assertEquals(expectedAudioCount, buf.int) // audioCount
            assertEquals(0, buf.int) // transitionCount
            assertEquals(0, buf.int) // overlayEffectCount (v3)
            assertEquals(0, buf.int) // graphicOverlayCount (v4)

            buf.int // itemId
            assertEquals(clip.id, readWireString(buf))
            assertEquals(clip.path, readWireString(buf))
            assertEquals(1.toByte(), buf.get()) // isMain
            assertEquals(0, buf.int) // zOrder
            assertEquals(0L, buf.long) // timelineStartUs
            assertEquals(timelineDurUs, buf.long) // timelineEndUs

            assertEquals(1, buf.int) // segment count
            val seg = WireTimeSegment(
                localStartUs = buf.long,
                localEndUs = buf.long,
                sourceStartUs = buf.long,
                sourceEndUs = buf.long,
                speedNum = buf.int,
                speedDen = buf.int,
                isFreeze = buf.get() != 0.toByte()
            )
            assertEquals("Freeze flag mismatch for $label", ktTimeMap.speedNum == 0, seg.isFreeze)

            val sampleFractions = listOf(0L, 1L, 2L, 3L, 4L)
            for (q in sampleFractions) {
                val localUs = (timelineDurUs * q) / 4L
                val expected = ktTimeMap.sourceUs(localUs)
                val actual = seg.evalSourceUs(localUs)
                assertEquals("TimeMap parity mismatch for $label at localUs=$localUs", expected, actual)
            }
        }
    }

    @Test
    fun incrementalDiff_transformTrimSpeedAndFilterEditsKeepDecodersActive() {
        val clip1 = Clip(
            id = "main_1",
            path = "/movies/a.mp4",
            durationMs = 5000L,
            width = 1920,
            height = 1080,
            rotation = 0,
            frameRate = 30
        )
        val clip2 = Clip(
            id = "main_2",
            path = "/movies/b.mp4",
            durationMs = 4000L,
            width = 1920,
            height = 1080,
            rotation = 0,
            frameRate = 30
        )
        val pip1 = OverlayItem(
            id = "pip_1",
            type = LayerType.VIDEO,
            laneIndex = 1,
            zIndex = 10,
            startUs = 1_000_000L,
            endUs = 4_000_000L,
            mediaPath = "/movies/pip.mp4",
            intrinsicWidth = 1080,
            intrinsicHeight = 1920
        )

        val v1 = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 1L,
            clips = listOf(clip1, clip2),
            overlays = listOf(pip1),
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(
                clip1.id to TimeMap(0L, 5_000_000L, 1, 1),
                clip2.id to TimeMap(0L, 4_000_000L, 1, 1)
            )
        )

        // Initial commit: all 3 items are ADDED
        val initialDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(null, v1)
        assertEquals(3, initialDiff.size)
        assertTrue(initialDiff.all { it.kind == IncrementalVideoDiffKind.ADDED })

        // 1. Trim edit on clip1 (changes inUs/outUs and duration -> shifts clip2 start)
        val v2Trim = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 2L,
            clips = listOf(clip1.copy(durationMs = 3000L), clip2),
            overlays = listOf(pip1),
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(
                clip1.id to TimeMap(1_000_000L, 4_000_000L, 1, 1),
                clip2.id to TimeMap(0L, 4_000_000L, 1, 1)
            )
        )
        val trimDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(v1, v2Trim)
        assertEquals(2, trimDiff.size)
        assertTrue(
            "Trim edit must NEVER tear down decoders",
            trimDiff.all { it.kind == IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY }
        )

        // 2. Speed edit on clip1 (1x -> 2x)
        val v3Speed = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 3L,
            clips = listOf(clip1.copy(durationMs = 1500L), clip2),
            overlays = listOf(pip1),
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(
                clip1.id to TimeMap(1_000_000L, 4_000_000L, 2, 1),
                clip2.id to TimeMap(0L, 4_000_000L, 1, 1)
            )
        )
        val speedDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(v2Trim, v3Speed)
        assertTrue(speedDiff.isNotEmpty())
        assertTrue(
            "Speed edit must update NativeTimeMap in-place without teardown",
            speedDiff.all { it.kind == IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY }
        )

        // 3. Transform, opacity, crop & filter edit on main clip + PiP
        val editedClip1 = clip1.copy(
            durationMs = 1500L,
            renderParams = ClipRenderParams(
                filter = ClipFilterParams(filterPresetId = 3, filterIntensity = 0.65f)
            )
        )
        val editedPip = pip1.copy(
            transform = ClipTransform(panX = 0.2f, panY = -0.15f, scale = 0.45f, rotationDeg = 12f, opacity = 0.8f),
            cropLeft = 0.1f,
            cropRight = 0.9f
        )
        val v4Params = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 4L,
            clips = listOf(editedClip1, clip2),
            overlays = listOf(editedPip),
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(
                clip1.id to TimeMap(1_000_000L, 4_000_000L, 2, 1),
                clip2.id to TimeMap(0L, 4_000_000L, 1, 1)
            )
        )
        val paramsDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(v3Speed, v4Params)
        assertEquals(2, paramsDiff.size)
        assertTrue(
            "Filter/transform edits must keep decoders active without teardown",
            paramsDiff.all { it.kind == IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY }
        )

        // 4. Media path replacement on PiP -> ONLY PiP is MEDIA_CHANGED
        val v5ReplacePip = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 5L,
            clips = listOf(editedClip1, clip2),
            overlays = listOf(editedPip.copy(mediaPath = "/movies/pip_v2.mp4")),
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(
                clip1.id to TimeMap(1_000_000L, 4_000_000L, 2, 1),
                clip2.id to TimeMap(0L, 4_000_000L, 1, 1)
            )
        )
        val replaceDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(v4Params, v5ReplacePip)
        assertEquals(1, replaceDiff.size)
        assertEquals(IncrementalVideoDiffKind.MEDIA_CHANGED, replaceDiff[0].kind)
        assertEquals(pip1.id, replaceDiff[0].stableKey)

        // 5. Deleting clip2 -> ONLY clip2 is REMOVED
        val v6Delete = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 6L,
            clips = listOf(editedClip1),
            overlays = listOf(editedPip.copy(mediaPath = "/movies/pip_v2.mp4")),
            aspectRatio = 16f / 9f,
            clipTimeMaps = mapOf(
                clip1.id to TimeMap(1_000_000L, 4_000_000L, 2, 1)
            )
        )
        val deleteDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(v5ReplacePip, v6Delete)
        assertEquals(1, deleteDiff.size)
        assertEquals(IncrementalVideoDiffKind.REMOVED, deleteDiff[0].kind)
        assertEquals(clip2.id, deleteDiff[0].stableKey)
    }

    @Test
    fun buildSnapshot_appliesTransitionOverlapMatchingMainIndex() {
        val c1 = Clip("c1", "/a.mp4", 4000L, 1920, 1080, 0)
        val c2 = Clip("c2", "/b.mp4", 4000L, 1920, 1080, 0)
        val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 1L,
            clips = listOf(c1, c2),
            overlays = emptyList(),
            aspectRatio = 16f / 9f,
            transitions = listOf(Transition(type = TransitionType.FADE, durationMs = 1000L))
        )
        assertEquals(7_000_000L, snapshot.totalDurationUs)
        assertEquals(0L, snapshot.mainClips[0].timelineStartUs)
        assertEquals(4_000_000L, snapshot.mainClips[0].timelineEndUs)
        assertEquals(3_000_000L, snapshot.mainClips[1].timelineStartUs)
        assertEquals(7_000_000L, snapshot.mainClips[1].timelineEndUs)
        assertEquals(1, snapshot.transitions.size)
        assertEquals(3_000_000L, snapshot.transitions[0].timelineStartUs)
        assertEquals(4_000_000L, snapshot.transitions[0].timelineEndUs)
    }

    @Test
    fun buildSnapshot_includesLayerTypeAudioOverlaysInWireV2() {
        assertEquals(6, NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION)

        val mainClip = Clip("main_1", "/movies/main.mp4", 6000L, 1920, 1080, 0)
        val pipOverlay = OverlayItem(
            id = "pip_1",
            type = LayerType.VIDEO,
            laneIndex = 1,
            zIndex = 5,
            startUs = 500_000L,
            endUs = 4_500_000L,
            mediaPath = "/movies/pip.mp4",
            volume = 0.7f,
            fadeInUs = 200_000L,
            fadeOutUs = 300_000L,
            speed = 1.25f
        )
        val audioOverlays = (1..6).map { idx ->
            OverlayItem(
                id = "bgm_$idx",
                type = LayerType.AUDIO,
                laneIndex = idx,
                zIndex = idx,
                startUs = idx * 100_000L,
                endUs = 5_000_000L,
                mediaPath = "/music/track_$idx.aac",
                volume = if (idx == 6) 0.0f else 0.85f,
                fadeInUs = 400_000L,
                fadeOutUs = 600_000L,
                speed = if (idx == 2) 1.5f else 1.0f
            )
        }

        val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 42L,
            clips = listOf(mainClip),
            overlays = listOf(pipOverlay) + audioOverlays,
            aspectRatio = 16f / 9f
        )

        // 1 Main + 1 PiP + 6 LayerType.AUDIO = 8 unlimited simultaneous audio items
        assertEquals(8, snapshot.audioItems.size)
        assertEquals(NativeAudioTrackSpec.TRACK_KIND_MAIN, snapshot.audioItems[0].trackKind)
        assertEquals(NativeAudioTrackSpec.TRACK_KIND_PIP, snapshot.audioItems[1].trackKind)
        for (i in 2 until 8) {
            assertEquals(NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY, snapshot.audioItems[i].trackKind)
            assertEquals(400_000L, snapshot.audioItems[i].fadeInUs)
            assertEquals(600_000L, snapshot.audioItems[i].fadeOutUs)
        }
        assertEquals(1.5f, snapshot.audioItems[3].speed, 1e-3f)
        assertTrue(snapshot.audioItems[7].muted)

        // Verify binary v5 serialization matches NativeTimelineSnapshot::deserialize byte-for-byte
        val (buf, written) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snapshot)
        buf.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(NativeTimelineSnapshotMapper.WIRE_MAGIC, buf.int)
        assertEquals(NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION, buf.int) // wire version 6
        assertEquals(42L, buf.long)
        buf.long // totalDurationUs
        buf.int // canvasW
        buf.int // canvasH
        buf.float // canvasFps
        val mainCount = buf.int
        val overlayCount = buf.int
        val audioCount = buf.int
        val transitionCount = buf.int
        val overlayEffectCount = buf.int
        val graphicOverlayCount = buf.int
        assertEquals(1, mainCount)
        assertEquals(1, overlayCount)
        assertEquals(8, audioCount)
        assertEquals(0, transitionCount)
        assertEquals(0, overlayEffectCount)
        assertEquals(0, graphicOverlayCount)

        // Skip video items (1 main + 1 overlay)
        repeat(mainCount + overlayCount) { skipWireVideoItem(buf) }

        // Read all 8 audio items and verify v2 `trackKind` trailing int32
        val parsedTrackKinds = ArrayList<Int>(audioCount)
        repeat(audioCount) {
            buf.int // itemId
            readWireString(buf) // stableKey
            readWireString(buf) // mediaUri
            buf.long // timelineStartUs
            buf.long // timelineEndUs
            val segCount = buf.int
            repeat(segCount) {
                buf.long; buf.long; buf.long; buf.long; buf.int; buf.int; buf.get()
            }
            buf.float // volume
            buf.get() // muted
            buf.long // fadeInUs
            buf.long // fadeOutUs
            parsedTrackKinds.add(buf.int) // v2 trackKind
            // v5 audio animation spec (3 ints + 3 longs = 36 bytes)
            buf.int; buf.long; buf.int; buf.long; buf.int; buf.long
        }

        assertEquals(
            listOf(
                NativeAudioTrackSpec.TRACK_KIND_MAIN,
                NativeAudioTrackSpec.TRACK_KIND_PIP,
                NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
                NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
                NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
                NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
                NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY,
                NativeAudioTrackSpec.TRACK_KIND_AUDIO_OVERLAY
            ),
            parsedTrackKinds
        )
        assertEquals("Buffer position must exactly match written byte length", written, buf.position())
    }

    private fun skipWireVideoItem(buf: ByteBuffer) {
        buf.int // itemId
        readWireString(buf) // stableKey
        readWireString(buf) // mediaUri
        buf.get() // isMain
        buf.int // zOrder
        buf.long // timelineStartUs
        buf.long // timelineEndUs
        val segCount = buf.int
        repeat(segCount) {
            buf.long; buf.long; buf.long; buf.long; buf.int; buf.int; buf.get()
        }
        buf.int; buf.int; buf.int; buf.int; buf.get() // displayW, displayH, rot, fps, isStill
        repeat(10) { buf.float } // transform floats
        buf.get() // visible
        buf.int; buf.float; buf.int; buf.float; buf.float; buf.float; buf.float // legacy filters & color
        // v3 extended transform
        buf.float; buf.float; buf.float; buf.float // panX, panY, userScale, rotationDeg
        buf.get(); buf.get(); buf.get() // isFlippedH, isFlippedV, customCropEnabled
        buf.float // targetCropAspect
        // v3 12 color adjustments
        repeat(12) { buf.float }
        // v3 background
        buf.int; buf.int; buf.float; buf.int
        // v3 chroma key
        buf.get(); buf.int; buf.float; buf.float
        // v4 mask
        buf.int; buf.float; buf.get()
        // v4 animation
        buf.int; buf.long; buf.int; buf.long; buf.int; buf.long
        // v4 keyframes
        val kfCount = buf.int
        repeat(kfCount) {
            buf.long; buf.float; buf.float; buf.float; buf.float; buf.float
        }
        // v6 mask geometry (centerX, centerY, width, height, rotationDeg, cornerRadius) + blendMode
        repeat(6) { buf.float }
        buf.int
    }

    private fun readWireString(buf: ByteBuffer): String {
        val len = buf.int
        val bytes = ByteArray(len)
        buf.get(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }
}
