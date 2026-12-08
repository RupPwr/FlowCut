package com.flowcut.app.ui.timeline

import com.flowcut.app.core.model.Clip
import com.flowcut.app.core.model.Project
import com.flowcut.app.core.model.Transition
import com.flowcut.app.core.playback.PlayMode
import com.flowcut.app.core.timeline.TimelineSnapshot
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.QualityGovernor
import com.flowcut.app.engine.perf.UiPerfMonitor
import com.flowcut.app.model.ProgramTimeline
import com.flowcut.app.ui.media.ThumbnailTier
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.flowcut.app.model.Clip as UiClip
import com.flowcut.app.model.Project as UiProject
import com.flowcut.app.model.Transition as UiTransition

class TimelinePerformanceOptimizationTest {

    @Before
    fun setUp() {
        UiPerfMonitor.reset()
        QualityGovernor(trackGlobal = true).reset()
    }

    @After
    fun tearDown() {
        UiPerfMonitor.reset()
        QualityGovernor(trackGlobal = true).reset()
    }

    @Test
    fun overlayIndexBuckets280MaxLayersWithPrecomputedLabelsAndIds() {
        val items = ArrayList<OverlayItem>(280)
        for (i in 0 until 40) {
            val s = i * 500_000L
            val e = s + 400_000L
            items.add(OverlayItem(id = "txt_$i", type = LayerType.TEXT, laneIndex = 0, zIndex = i, startUs = s, endUs = e, text = "Line1\nLine2_$i"))
            items.add(OverlayItem(id = "stk_$i", type = LayerType.STICKER, laneIndex = 0, zIndex = i, startUs = s, endUs = e, text = "Stk\n$i"))
            items.add(OverlayItem(id = "flt_$i", type = LayerType.FILTER, laneIndex = 0, zIndex = i, startUs = s, endUs = e))
            items.add(OverlayItem(id = "eff_$i", type = LayerType.EFFECT, laneIndex = 0, zIndex = i, startUs = s, endUs = e))
            items.add(OverlayItem(id = "mos_$i", type = LayerType.MOSAIC, laneIndex = 0, zIndex = i, startUs = s, endUs = e))
            items.add(
                OverlayItem(
                    id = "pip_$i",
                    type = if (i % 2 == 0) LayerType.VIDEO else LayerType.IMAGE,
                    laneIndex = i % 4,
                    zIndex = i,
                    startUs = s,
                    endUs = e + if (i == 39) 2_000_000L else 0L,
                    mediaPath = "/tmp/pip_$i.mp4"
                )
            )
            items.add(
                OverlayItem(
                    id = "aud_$i",
                    type = LayerType.AUDIO,
                    laneIndex = i % 4,
                    zIndex = i,
                    startUs = s,
                    endUs = e,
                    text = if (i % 2 == 0) "" else "Track_$i",
                    audioSubType = if (i % 2 == 0) 1 else 0
                )
            )
        }

        val index = TimelineOverlayIndex.build(items)

        assertEquals(200, index.rowAPins.size)
        assertEquals(40, index.textItems.size)
        assertEquals(40, index.stickerItems.size)
        assertEquals(40, index.filterItems.size)
        assertEquals(40, index.effectItems.size)
        assertEquals(40, index.mosaicItems.size)
        assertEquals(40, index.pipItems.size)
        assertEquals(40, index.audioItems.size)
        assertEquals(4, index.activePipLaneCount)
        assertEquals(2_400_000L, index.maxPipDurationUs)
        assertTrue(index.hasPipItems)
        assertTrue(index.hasAudioItems)

        assertEquals(10, index.pipLaneItems(0).size)
        assertEquals(10, index.pipLaneItems(3).size)
        assertTrue(index.pipLaneItems(99).isEmpty())

        assertNotNull(index.findById("txt_17"))
        assertNull(index.findById("missing"))
        assertNull(index.findById(null))

        val txt0 = index.findById("txt_0")!!
        assertEquals("Line1 Line2_0", index.getSingleLineText(txt0))

        val voiceover = index.findById("aud_0")!!
        val music = index.findById("aud_1")!!
        assertEquals("🎤 1", index.getAudioDisplayLabel(voiceover))
        assertEquals("♪ Track_1", index.getAudioDisplayLabel(music))

        val empty = TimelineOverlayIndex.build(emptyList())
        assertSame(TimelineOverlayIndex.EMPTY, empty)
        assertFalse(empty.hasPipItems)
        assertFalse(empty.hasAudioItems)
    }

    @Test
    fun clipMapCacheReusesArrayWithoutReallocationUnlessClipListChanges() {
        val clips = listOf(
            Clip(id = "c1", path = "/tmp/c1.mp4", durationMs = 3_000L, width = 1080, height = 1920, rotation = 0),
            Clip(id = "c2", path = "/tmp/c2.mp4", durationMs = 5_000L, width = 1080, height = 1920, rotation = 0)
        )
        val cache = TimelineClipMapCache()
        val first = cache.getMaps(clips)
        val second = cache.getMaps(clips)
        assertSame(first, second)
        assertEquals(2, first.size)
        assertEquals(3_000_000L, first[0].outUs)

        val updatedClips = clips + Clip(id = "c3", path = "/tmp/c3.mp4", durationMs = 2_000L, width = 1080, height = 1920, rotation = 0)
        val third = cache.getMaps(updatedClips)
        assertEquals(3, third.size)
    }

    @Test
    fun hitTesterWithOverlayIndexMatchesFallbackScan() {
        val snapshot = TimelineSnapshot(
            version = 1L,
            project = Project(
                clips = listOf(Clip(id = "c1", path = "/tmp/c1.mp4", durationMs = 10_000L, width = 1080, height = 1920, rotation = 0)),
                transitions = emptyList()
            )
        )
        val overlays = listOf(
            OverlayItem(id = "txt1", type = LayerType.TEXT, laneIndex = 0, zIndex = 1, startUs = 1_000_000L, endUs = 4_000_000L),
            OverlayItem(id = "pip1", type = LayerType.VIDEO, laneIndex = 1, zIndex = 2, startUs = 1_500_000L, endUs = 4_500_000L),
            OverlayItem(id = "aud1", type = LayerType.AUDIO, laneIndex = 2, zIndex = 3, startUs = 1_000_000L, endUs = 5_000_000L)
        )
        val index = TimelineOverlayIndex.build(overlays)
        val zoom = TimelineZoomState()
        val density = 2f
        val halfW = 540f
        val playheadUs = 2_000_000L
        val pipX = zoom.timeUsToX(2_000_000L, playheadUs, halfW, density)
        val pipLane1Y = (TimelineHitTester.rowDTopDp(false) + TimelineHitTester.LOWER_ROW_STEP_DP + TimelineHitTester.LOWER_ROW_HEIGHT_DP / 2f) * density

        val hitWithIndex = TimelineHitTester.hitTest(
            tapX = pipX,
            tapY = pipLane1Y,
            playheadUs = playheadUs,
            halfWidthPx = halfW,
            density = density,
            snapshot = snapshot,
            zoomState = zoom,
            overlayItems = overlays,
            focusMode = TimelineFocusState.S1_PIP_GROUP,
            overlayIndex = index
        )
        val hitWithoutIndex = TimelineHitTester.hitTest(
            tapX = pipX,
            tapY = pipLane1Y,
            playheadUs = playheadUs,
            halfWidthPx = halfW,
            density = density,
            snapshot = snapshot,
            zoomState = zoom,
            overlayItems = overlays,
            focusMode = TimelineFocusState.S1_PIP_GROUP,
            overlayIndex = null
        )
        assertEquals(TimelineSelection.OverlaySelected("pip1"), hitWithIndex)
        assertEquals(hitWithoutIndex, hitWithIndex)

        val audioLane2Y = (TimelineHitTester.rowDTopDp(false) + 2f * TimelineHitTester.LOWER_ROW_STEP_DP + TimelineHitTester.LOWER_ROW_HEIGHT_DP / 2f) * density
        val audioHitIndexed = TimelineHitTester.hitTest(
            tapX = pipX,
            tapY = audioLane2Y,
            playheadUs = playheadUs,
            halfWidthPx = halfW,
            density = density,
            snapshot = snapshot,
            zoomState = zoom,
            overlayItems = overlays,
            focusMode = TimelineFocusState.S5_AUDIO_GROUP,
            overlayIndex = index
        )
        assertEquals(TimelineSelection.OverlaySelected("aud1"), audioHitIndexed)
    }

    @Test
    fun adaptivePolicyScalesAcrossAndroid11LowEndToFlagshipTiers() {
        // Static flagship/high preserves crisp 3dp waveform density and smooth reveal animations
        assertEquals(3.0f, TimelineAdaptivePolicy.waveformStepDp(ThumbnailTier.FLAGSHIP, Level.FULL, PlayMode.PAUSED, isFastFling = false, transientUiPressure = false), 0.01f)
        assertTrue(TimelineAdaptivePolicy.allowThumbnailRevealAnimation(ThumbnailTier.HIGH, Level.FULL, isHeavyWorkDeferred = false, transientUiPressure = false))

        // Low-end and constrained levels throttle reveal animations, increase waveform step, and cap collapsed audio tracks
        assertFalse(TimelineAdaptivePolicy.allowThumbnailRevealAnimation(ThumbnailTier.LOW, Level.FULL, isHeavyWorkDeferred = false, transientUiPressure = false))
        assertFalse(TimelineAdaptivePolicy.allowThumbnailRevealAnimation(ThumbnailTier.FLAGSHIP, Level.FULL, isHeavyWorkDeferred = true, transientUiPressure = false))
        assertFalse(TimelineAdaptivePolicy.allowThumbnailRevealAnimation(ThumbnailTier.FLAGSHIP, Level.REDUCED, isHeavyWorkDeferred = false, transientUiPressure = false))

        assertTrue(TimelineAdaptivePolicy.waveformStepDp(ThumbnailTier.ULTRA_LOW, Level.MINIMAL, PlayMode.FLINGING, isFastFling = true, transientUiPressure = true) >= 5.0f)
        assertEquals(2, TimelineAdaptivePolicy.maxCollapsedSoundTracksToSample(ThumbnailTier.ULTRA_LOW, Level.FULL, transientUiPressure = false))
        assertEquals(4, TimelineAdaptivePolicy.maxCollapsedSoundTracksToSample(ThumbnailTier.HIGH, Level.FULL, transientUiPressure = false))

        // Idle pause uses zero disk yield and zero request debounce; active fling yields longer on low-end
        assertEquals(0L, TimelineAdaptivePolicy.diskWorkerInteractiveYieldMs(ThumbnailTier.ULTRA_LOW, Level.MINIMAL, isHeavyWorkDeferred = false, transientUiPressure = false))
        assertEquals(0L, TimelineAdaptivePolicy.thumbnailRequestDebounceMs(ThumbnailTier.LOW, Level.REDUCED, PlayMode.PAUSED, isFastFling = false))
        assertTrue(
            TimelineAdaptivePolicy.diskWorkerInteractiveYieldMs(ThumbnailTier.LOW, Level.REDUCED, isHeavyWorkDeferred = true, transientUiPressure = false) >
                TimelineAdaptivePolicy.diskWorkerInteractiveYieldMs(ThumbnailTier.FLAGSHIP, Level.FULL, isHeavyWorkDeferred = true, transientUiPressure = false)
        )

        // Motion GL preview render interval lets Timeline UI run at 60+ fps while easing low-end/throttled GL work
        assertEquals(0L, TimelineAdaptivePolicy.minPreviewRenderIntervalNsDuringMotion(ThumbnailTier.FLAGSHIP, Level.FULL, PlayMode.SCRUBBING, transientUiPressure = false))
        assertEquals(0L, TimelineAdaptivePolicy.minPreviewRenderIntervalNsDuringMotion(ThumbnailTier.ULTRA_LOW, Level.MINIMAL, PlayMode.PAUSED, transientUiPressure = true))
        assertTrue(TimelineAdaptivePolicy.minPreviewRenderIntervalNsDuringMotion(ThumbnailTier.LOW, Level.FULL, PlayMode.FLINGING, transientUiPressure = false) > 0L)
    }

    @Test
    fun uiPerfMonitorReportsUiJankBurstsAndDrivesGlobalQualityGovernor() {
        val gov = QualityGovernor(upgradeAfterMs = 30_000L, trackGlobal = true)
        assertEquals(Level.FULL, QualityGovernor.latestLevel)

        // 3 consecutive severe UI janks (>32ms) trigger fast transient pressure
        UiPerfMonitor.recordFrame(35_000_000L, isJank = true, nowNs = 1_000L)
        UiPerfMonitor.recordFrame(36_000_000L, isJank = true, nowNs = 2_000L)
        UiPerfMonitor.recordFrame(34_000_000L, isJank = true, nowNs = 3_000L)
        assertTrue(UiPerfMonitor.isTransientUiPressureActive(nowNs = 4_000L))

        // Add normal frames so window sample >= 10 frames: 3/12 = 25% UI jank -> downgrades governor to REDUCED
        repeat(9) { idx ->
            UiPerfMonitor.recordFrame(12_000_000L, isJank = false, nowNs = 5_000L + idx)
        }
        val jankPct = UiPerfMonitor.sampleWindowJankPct()
        assertEquals(25.0f, jankPct, 0.1f)

        val level = gov.update(
            nowMs = 1_000L,
            moderate = false,
            severe = false,
            headroom = Float.NaN,
            lateFramePct = jankPct,
            memLow = false
        )
        assertEquals(Level.REDUCED, level)
        assertEquals(Level.REDUCED, QualityGovernor.latestLevel)
    }

    @Test
    fun programTimelineEqualityMatchesStructuralContentForComposeSkipping() {
        val p1 = UiProject(
            clips = listOf(UiClip(id = "a", path = "/tmp/a.mp4", durationMs = 2000L, width = 1080, height = 1920, rotation = 0)),
            transitions = emptyList()
        )
        val p2 = UiProject(
            clips = listOf(UiClip(id = "a", path = "/tmp/a.mp4", durationMs = 2000L, width = 1080, height = 1920, rotation = 0)),
            transitions = emptyList()
        )
        val t1 = ProgramTimeline(p1)
        val t2 = ProgramTimeline(p2)
        assertEquals(t1, t2)
        assertEquals(t1.hashCode(), t2.hashCode())
    }

    @Test
    fun programTimelineUpdatesStructuralIdentityWhenClipsAreImported() {
        val emptyProject = UiProject()
        val emptyTimeline = ProgramTimeline(emptyProject)
        val firstClip = UiClip(id = "c1", path = "/tmp/c1.mp4", durationMs = 3000L, width = 1080, height = 1920, rotation = 0)
        val importedProject = ProgramTimeline.addClips(emptyProject, listOf(firstClip))
        val importedOne = ProgramTimeline(importedProject)
        assertNotEquals(emptyTimeline, importedOne)
        assertEquals(1, importedOne.n)
        assertEquals(3000L, importedOne.totalMs)

        val secondClip = UiClip(id = "c2", path = "/tmp/c2.mp4", durationMs = 4500L, width = 1080, height = 1920, rotation = 0)
        val appendedProject = ProgramTimeline.addClips(importedProject, listOf(secondClip))
        val appendedTwo = ProgramTimeline(appendedProject)
        assertNotEquals(importedOne, appendedTwo)
        assertEquals(2, appendedTwo.n)
        assertEquals(7500L, appendedTwo.totalMs)
    }

    @Test
    fun timelineCanvasMethodsAndLambdasStayFarBelowDexRegisterLimit() {
        fun registerSlotCost(paramTypes: Array<Class<*>>, hasReceiver: Boolean): Int {
            var slots = if (hasReceiver) 1 else 0
            for (t in paramTypes) {
                slots += if (t == java.lang.Long.TYPE || t == java.lang.Double.TYPE) 2 else 1
            }
            return slots
        }

        val hostClass = Class.forName("com.flowcut.app.ui.timeline.TimelineCanvasKt")
        var maxSlots = 0
        var widestMember = ""

        for (m in hostClass.declaredMethods) {
            val isStatic = java.lang.reflect.Modifier.isStatic(m.modifiers)
            val cost = registerSlotCost(m.parameterTypes, hasReceiver = !isStatic)
            if (cost > maxSlots) {
                maxSlots = cost
                widestMember = m.name
            }
        }
        for (nested in hostClass.declaredClasses) {
            for (ctor in nested.declaredConstructors) {
                val cost = registerSlotCost(ctor.parameterTypes, hasReceiver = true)
                if (cost > maxSlots) {
                    maxSlots = cost
                    widestMember = "${nested.simpleName}.<init>"
                }
            }
            for (m in nested.declaredMethods) {
                val isStatic = java.lang.reflect.Modifier.isStatic(m.modifiers)
                val cost = registerSlotCost(m.parameterTypes, hasReceiver = !isStatic)
                if (cost > maxSlots) {
                    maxSlots = cost
                    widestMember = "${nested.simpleName}.${m.name}"
                }
            }
        }

        assertTrue(
            "TimelineCanvasKt widest method/lambda '$widestMember' uses $maxSlots register slots (must stay safely below DEX 255-slot invoke-range limit)",
            maxSlots <= 150
        )
    }
}
