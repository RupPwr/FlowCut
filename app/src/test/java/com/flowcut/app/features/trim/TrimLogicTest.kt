package com.flowcut.app.features.trim

import com.flowcut.app.core.time.TimeMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrimLogicTest {

    @Test
    fun `clampTrimRange preserves valid bounds`() {
        val (inUs, outUs) = TrimLogic.clampTrimRange(
            desiredInUs = 1_000_000L,
            desiredOutUs = 4_000_000L,
            maxSourceUs = 10_000_000L
        )
        assertEquals(1_000_000L, inUs)
        assertEquals(4_000_000L, outUs)
    }

    @Test
    fun `clampTrimRange enforces minimum duration`() {
        val minUs = 200_000L
        val (inUs, outUs) = TrimLogic.clampTrimRange(
            desiredInUs = 1_000_000L,
            desiredOutUs = 1_050_000L, // only 50ms apart
            maxSourceUs = 10_000_000L,
            minDurationUs = minUs
        )
        assertEquals(1_000_000L, inUs)
        assertEquals(1_200_000L, outUs)
    }

    @Test
    fun `clampTrimRange clamps negative inUs and excessive outUs`() {
        val (inUs, outUs) = TrimLogic.clampTrimRange(
            desiredInUs = -500_000L,
            desiredOutUs = 25_000_000L,
            maxSourceUs = 10_000_000L
        )
        assertEquals(0L, inUs)
        assertEquals(10_000_000L, outUs)
    }

    @Test
    fun `createTrimmedTimeMap preserves existing speed ratio`() {
        val original = TimeMap(
            inUs = 0L,
            outUs = 5_000_000L,
            speedNum = 3,
            speedDen = 2
        )
        val trimmed = TrimLogic.createTrimmedTimeMap(
            currentMap = original,
            clipDurationMs = 5000L,
            newInUs = 1_000_000L,
            newOutUs = 3_000_000L
        )
        assertEquals(1_000_000L, trimmed.inUs)
        assertEquals(3_000_000L, trimmed.outUs)
        assertEquals(3, trimmed.speedNum)
        assertEquals(2, trimmed.speedDen)
    }

    @Test
    fun `clampTrimRange does not crash when maxSourceUs is smaller than minDurationUs`() {
        val (inUs, outUs) = TrimLogic.clampTrimRange(
            desiredInUs = 50_000L,
            desiredOutUs = 80_000L,
            maxSourceUs = 100_000L,
            minDurationUs = 200_000L
        )
        assertEquals(0L, inUs)
        assertEquals(100_000L, outUs)
    }

    @Test
    fun `clampTrimRange handles zero or negative maxSourceUs safely`() {
        val (inUs, outUs) = TrimLogic.clampTrimRange(
            desiredInUs = 100_000L,
            desiredOutUs = 500_000L,
            maxSourceUs = 0L
        )
        assertEquals(0L, inUs)
        assertEquals(0L, outUs)
    }

    @Test
    fun `clampTrimRange enforces maxSpanUs cap`() {
        val (inUs, outUs) = TrimLogic.clampTrimRange(
            desiredInUs = 1_000_000L,
            desiredOutUs = 9_000_000L,
            maxSourceUs = 10_000_000L,
            minDurationUs = 200_000L,
            maxSpanUs = 5_000_000L
        )
        assertEquals(1_000_000L, inUs)
        assertEquals(6_000_000L, outUs)
    }

    @Test
    fun `createTrimmedTimeMap allows extending previously trimmed clip when maxSourceUs is provided`() {
        val trimmedClipMap = TimeMap(inUs = 2_000_000L, outUs = 6_000_000L, speedNum = 1, speedDen = 1)
        val extended = TrimLogic.createTrimmedTimeMap(
            currentMap = trimmedClipMap,
            clipDurationMs = 4_000L,
            newInUs = 1_000_000L,
            newOutUs = 9_000_000L,
            maxSourceUs = 10_000_000L
        )
        assertEquals(1_000_000L, extended.inUs)
        assertEquals(9_000_000L, extended.outUs)
    }

    @Test
    fun `createTrimmedTimeMap enforces speed-adjusted minimum source span at 4x`() {
        val fastMap = TimeMap(inUs = 0L, outUs = 10_000_000L, speedNum = 400, speedDen = 100)
        val trimmed = TrimLogic.createTrimmedTimeMap(
            currentMap = fastMap,
            clipDurationMs = 2_500L,
            newInUs = 1_000_000L,
            newOutUs = 1_200_000L, // only 50ms timeline at 4x
            maxSourceUs = 10_000_000L
        )
        assertEquals(1_000_000L, trimmed.inUs)
        assertEquals(1_800_000L, trimmed.outUs)
        assertEquals(200_000L, trimmed.timelineDurationUs())
    }

    @Test
    fun `createTrimmedTimeMap preserves freeze frame invariant`() {
        val freezeMap = TimeMap(inUs = 5_000_000L, outUs = 5_000_000L, speedNum = 0, speedDen = 100)
        val trimmed = TrimLogic.createTrimmedTimeMap(
            currentMap = freezeMap,
            clipDurationMs = 3_000L,
            newInUs = 0L,
            newOutUs = 6_000_000L,
            maxSourceUs = 30_000_000L
        )
        assertEquals(5_000_000L, trimmed.inUs)
        assertEquals(5_000_000L, trimmed.outUs)
        assertEquals(0, trimmed.speedNum)
        assertEquals(100, trimmed.speedDen)
    }

    @Test
    fun `resolveClipMaxSourceUs does not inflate slow-motion clip beyond natural media duration`() {
        // 10s source clip at 0.5x has 20s timeline durationMs
        val slowMap = TimeMap(inUs = 0L, outUs = 10_000_000L, speedNum = 50, speedDen = 100)
        val resolved = TrimLogic.resolveClipMaxSourceUs(
            initialMap = slowMap,
            reportedNaturalUs = 10_000_000L,
            clipDurationMs = 20_000L
        )
        assertEquals(10_000_000L, resolved)
    }

    @Test
    fun `resolveClipMaxSourceUs returns 30s ceiling for freeze clips`() {
        val freezeMap = TimeMap(inUs = 4_000_000L, outUs = 4_000_000L, speedNum = 0, speedDen = 100)
        val resolved = TrimLogic.resolveClipMaxSourceUs(
            initialMap = freezeMap,
            reportedNaturalUs = 10_000_000L,
            clipDurationMs = 3_000L
        )
        assertEquals(30_000_000L, resolved)
    }

    @Test
    fun `resolveClipMaxSourceUs does not inflate very short clip beyond natural duration`() {
        val shortMap = TimeMap(inUs = 0L, outUs = 120_000L, speedNum = 100, speedDen = 100)
        val resolved = TrimLogic.resolveClipMaxSourceUs(
            initialMap = shortMap,
            reportedNaturalUs = 120_000L,
            clipDurationMs = 120L
        )
        assertEquals(120_000L, resolved)
    }

    @Test
    fun `planGlobalTimelineTrim returns null without crashing when timeline is shorter than min duration`() {
        val clips = listOf(
            GlobalTrimClipInput(
                originalIndex = 0,
                clipStartUs = 0L,
                clipEndUs = 150_000L,
                currentMap = TimeMap(0L, 150_000L),
                durationMs = 150L
            )
        )
        val plan = TrimLogic.planGlobalTimelineTrim(
            clips = clips,
            totalUs = 150_000L,
            globalStartUs = 0L,
            globalEndUs = 150_000L
        )
        assertNull(plan)
    }

    @Test
    fun `planGlobalTimelineTrim clamps start near timeline end without crashing`() {
        val clips = listOf(
            GlobalTrimClipInput(
                originalIndex = 0,
                clipStartUs = 0L,
                clipEndUs = 5_000_000L,
                currentMap = TimeMap(0L, 5_000_000L),
                durationMs = 5_000L
            )
        )
        val plan = TrimLogic.planGlobalTimelineTrim(
            clips = clips,
            totalUs = 5_000_000L,
            globalStartUs = 4_950_000L, // > totalUs - 200ms
            globalEndUs = 5_000_000L
        )
        assertNotNull(plan)
        assertEquals(4_800_000L, plan!!.clampedStartUs)
        assertEquals(5_000_000L, plan.clampedEndUs)
        assertEquals(1, plan.kept.size)
        assertEquals(200L, plan.kept[0].newDurationMs)
    }

    @Test
    fun `planGlobalTimelineTrim returns null on no-op full range`() {
        val clips = listOf(
            GlobalTrimClipInput(
                originalIndex = 0,
                clipStartUs = 0L,
                clipEndUs = 5_000_000L,
                currentMap = TimeMap(0L, 5_000_000L),
                durationMs = 5_000L
            )
        )
        val plan = TrimLogic.planGlobalTimelineTrim(
            clips = clips,
            totalUs = 5_000_000L,
            globalStartUs = 0L,
            globalEndUs = 5_000_000L
        )
        assertNull(plan)
    }

    @Test
    fun `planGlobalTimelineTrim drops sub-minimum leading sliver and advances effectiveShiftStartUs`() {
        val clips = listOf(
            GlobalTrimClipInput(
                originalIndex = 0,
                clipStartUs = 0L,
                clipEndUs = 5_000_000L,
                currentMap = TimeMap(0L, 5_000_000L),
                durationMs = 5_000L
            ),
            GlobalTrimClipInput(
                originalIndex = 1,
                clipStartUs = 5_000_000L,
                clipEndUs = 10_000_000L,
                currentMap = TimeMap(0L, 5_000_000L),
                durationMs = 5_000L
            )
        )
        val plan = TrimLogic.planGlobalTimelineTrim(
            clips = clips,
            totalUs = 10_000_000L,
            globalStartUs = 4_950_000L, // leaves only 50ms sliver of clip 0
            globalEndUs = 10_000_000L
        )
        assertNotNull(plan)
        assertEquals(1, plan!!.kept.size)
        assertEquals(1, plan.kept[0].originalIndex)
        assertEquals(5_000L, plan.kept[0].newDurationMs)
        assertEquals(5_000_000L, plan.effectiveShiftStartUs)
    }

    @Test
    fun `planGlobalTimelineTrim preserves freeze frame invariant and non-1x speed bounds`() {
        val clips = listOf(
            GlobalTrimClipInput(
                originalIndex = 0,
                clipStartUs = 0L,
                clipEndUs = 2_000_000L,
                currentMap = TimeMap(inUs = 3_000_000L, outUs = 3_000_000L, speedNum = 0, speedDen = 100),
                durationMs = 2_000L
            ),
            GlobalTrimClipInput(
                originalIndex = 1,
                clipStartUs = 2_000_000L,
                clipEndUs = 4_500_000L,
                currentMap = TimeMap(inUs = 0L, outUs = 5_000_000L, speedNum = 200, speedDen = 100),
                durationMs = 2_500L
            )
        )
        val plan = TrimLogic.planGlobalTimelineTrim(
            clips = clips,
            totalUs = 4_500_000L,
            globalStartUs = 500_000L,
            globalEndUs = 4_000_000L
        )
        assertNotNull(plan)
        assertEquals(2, plan!!.kept.size)
        val freezePlan = plan.kept[0]
        assertEquals(3_000_000L, freezePlan.newInUs)
        assertEquals(3_000_000L, freezePlan.newOutUs)
        assertEquals(0, freezePlan.speedNum)
        assertEquals(1_500L, freezePlan.newDurationMs)

        val fastPlan = plan.kept[1]
        assertEquals(0L, fastPlan.newInUs)
        assertEquals(4_000_000L, fastPlan.newOutUs)
        assertEquals(200, fastPlan.speedNum)
        assertEquals(2_000L, fastPlan.newDurationMs)
        assertTrue(fastPlan.newOutUs >= fastPlan.newInUs)
    }

    @Test
    fun `planGlobalTimelineTrim fallback preserves freeze invariant when only slivers overlap`() {
        val clips = listOf(
            GlobalTrimClipInput(
                originalIndex = 0,
                clipStartUs = 0L,
                clipEndUs = 120_000L,
                currentMap = TimeMap(inUs = 2_000_000L, outUs = 2_000_000L, speedNum = 0, speedDen = 100),
                durationMs = 120L
            ),
            GlobalTrimClipInput(
                originalIndex = 1,
                clipStartUs = 120_000L,
                clipEndUs = 250_000L,
                currentMap = TimeMap(inUs = 4_000_000L, outUs = 4_000_000L, speedNum = 0, speedDen = 100),
                durationMs = 130L
            )
        )
        val plan = TrimLogic.planGlobalTimelineTrim(
            clips = clips,
            totalUs = 250_000L,
            globalStartUs = 20_000L,
            globalEndUs = 240_000L
        )
        assertNotNull(plan)
        assertEquals(1, plan!!.kept.size)
        assertEquals(1, plan.kept[0].originalIndex)
        assertEquals(4_000_000L, plan.kept[0].newInUs)
        assertEquals(4_000_000L, plan.kept[0].newOutUs)
        assertEquals(200L, plan.kept[0].newDurationMs)
    }

    @Test
    fun `remapJunctionModesForKeptClips preserves only consecutive surviving junctions`() {
        val existing = mapOf(0 to 3, 1 to 7, 2 to 11, 3 to 15)
        // Original clips 1, 2, and 4 survived -> junction 1->2 becomes index 0 (mode 7), 2->4 has no junction
        val remapped = TrimLogic.remapJunctionModesForKeptClips(existing, listOf(1, 2, 4))
        assertEquals(mapOf(0 to 7), remapped)
    }

    @Test
    fun `buildFilmstripSlots aligns single clip onto canonical 10-second segments and reuses cache`() {
        // Short 8s clip has only 1 canonical 10s segment (0s) -> all visual slots reuse 0s (zero duplicate decodes!)
        val shortSlots = TrimLogic.buildFilmstripSlots(
            slotCount = 6,
            maxSourceUs = 8_000_000L,
            isGlobal = false,
            isFreezeClip = false,
            singleClipPath = "/tmp/short.mp4"
        )
        assertEquals(6, shortSlots.size)
        assertTrue(shortSlots.all { it.path == "/tmp/short.mp4" && it.sourceTimeUs == 0L })
        assertEquals(1, TrimLogic.planUniqueThumbnailRequests(shortSlots).size)

        // 60s clip with 6 slots maps directly to canonical 10s timestamps: 0s, 10s, 20s, 30s, 40s, 50s
        val minuteSlots = TrimLogic.buildFilmstripSlots(
            slotCount = 6,
            maxSourceUs = 60_000_000L,
            isGlobal = false,
            isFreezeClip = false,
            singleClipPath = "/tmp/min.mp4"
        )
        assertEquals(
            listOf(0L, 10_000_000L, 20_000_000L, 30_000_000L, 40_000_000L, 50_000_000L),
            minuteSlots.map { it.sourceTimeUs }
        )
        assertEquals(6, TrimLogic.planUniqueThumbnailRequests(minuteSlots).size)
    }

    @Test
    fun `buildFilmstripSlots pins all slots to freeze timestamp for freeze clips`() {
        val slots = TrimLogic.buildFilmstripSlots(
            slotCount = 3,
            maxSourceUs = 30_000_000L,
            isGlobal = false,
            isFreezeClip = true,
            singleClipPath = "/tmp/freeze.mp4",
            singleClipFreezeUs = 4_250_000L
        )
        assertEquals(3, slots.size)
        assertTrue(slots.all { it.path == "/tmp/freeze.mp4" && it.sourceTimeUs == 4_250_000L })
        assertEquals(1, TrimLogic.planUniqueThumbnailRequests(slots).size)
    }

    @Test
    fun `buildFilmstripSlots distributes global slots proportionally by duration on canonical 10s timestamps`() {
        // Clip 1: 60s (75% of 80s total), Clip 2: 20s at 2x speed (25% of 80s total)
        val globalClips = listOf(
            GlobalFilmstripClip(
                path = "/tmp/c1.mp4",
                startUs = 0L,
                endUs = 60_000_000L,
                map = TimeMap(inUs = 0L, outUs = 60_000_000L, speedNum = 100, speedDen = 100)
            ),
            GlobalFilmstripClip(
                path = "/tmp/c2.mp4",
                startUs = 60_000_000L,
                endUs = 80_000_000L,
                map = TimeMap(inUs = 0L, outUs = 40_000_000L, speedNum = 200, speedDen = 100)
            )
        )
        val slots = TrimLogic.buildFilmstripSlots(
            slotCount = 8,
            maxSourceUs = 80_000_000L,
            isGlobal = true,
            isFreezeClip = false,
            singleClipPath = "",
            globalClips = globalClips
        )
        assertEquals(8, slots.size)
        // 75% clip gets 6 slots, 25% clip gets 2 slots
        assertEquals(6, slots.count { it.path == "/tmp/c1.mp4" })
        assertEquals(2, slots.count { it.path == "/tmp/c2.mp4" })
        // First slot of Clip 2 hits segment 0 (0s), second slot hits segment 1 at 2x speed (20s source)
        val c2Slots = slots.filter { it.path == "/tmp/c2.mp4" }
        assertEquals(0L, c2Slots[0].sourceTimeUs)
        assertEquals(20_000_000L, c2Slots[1].sourceTimeUs)

        // Unique requests prioritize longer clip first
        val planned = TrimLogic.planUniqueThumbnailRequests(slots)
        assertEquals("/tmp/c1.mp4", planned.first().path)
    }

    @Test
    fun `buildFilmstripSlots skips short clips and prioritizes long clips when clip count is high`() {
        // 20 tiny 1s clips at the start [0..20s] + 2 long 90s clips [20s..200s] (22 clips total > 8 slots)
        val clips = mutableListOf<GlobalFilmstripClip>()
        for (i in 0 until 20) {
            val s = i.toLong() * 1_000_000L
            val e = s + 1_000_000L
            clips.add(
                GlobalFilmstripClip(
                    path = "/tmp/short_$i.mp4",
                    startUs = s,
                    endUs = e,
                    map = TimeMap(inUs = 0L, outUs = 1_000_000L, speedNum = 100, speedDen = 100)
                )
            )
        }
        clips.add(
            GlobalFilmstripClip(
                path = "/tmp/long_A.mp4",
                startUs = 20_000_000L,
                endUs = 110_000_000L,
                map = TimeMap(inUs = 0L, outUs = 90_000_000L, speedNum = 100, speedDen = 100)
            )
        )
        clips.add(
            GlobalFilmstripClip(
                path = "/tmp/long_B.mp4",
                startUs = 110_000_000L,
                endUs = 200_000_000L,
                map = TimeMap(inUs = 0L, outUs = 90_000_000L, speedNum = 100, speedDen = 100)
            )
        )

        val slots = TrimLogic.buildFilmstripSlots(
            slotCount = 8,
            maxSourceUs = 200_000_000L,
            isGlobal = true,
            isFreezeClip = false,
            singleClipPath = "",
            globalClips = clips
        )
        assertEquals(8, slots.size)
        // Every single slot overlaps long_A or long_B (slot 0 spans 0..25s -> overlaps long_A by 5s > any 1s short clip!)
        assertTrue("Short clips must be skipped in favor of long clips", slots.all { it.path == "/tmp/long_A.mp4" || it.path == "/tmp/long_B.mp4" })

        // Even when a timeline is made of 30 tiny 1s clips + 1 long 10s clip (40s total):
        // short clips (< 2.5s threshold) must have allowDecodeIfMissing == false so no wasted decodes occur.
        val tinyPlusOneLong = mutableListOf<GlobalFilmstripClip>()
        for (i in 0 until 30) {
            val s = i.toLong() * 1_000_000L
            tinyPlusOneLong.add(
                GlobalFilmstripClip(
                    path = "/tmp/tiny_$i.mp4",
                    startUs = s,
                    endUs = s + 1_000_000L,
                    map = TimeMap(inUs = 0L, outUs = 1_000_000L, speedNum = 100, speedDen = 100)
                )
            )
        }
        tinyPlusOneLong.add(
            GlobalFilmstripClip(
                path = "/tmp/long_only.mp4",
                startUs = 30_000_000L,
                endUs = 40_000_000L,
                map = TimeMap(inUs = 0L, outUs = 10_000_000L, speedNum = 100, speedDen = 100)
            )
        )
        val mixedSlots = TrimLogic.buildFilmstripSlots(
            slotCount = 8,
            maxSourceUs = 40_000_000L,
            isGlobal = true,
            isFreezeClip = false,
            singleClipPath = "",
            globalClips = tinyPlusOneLong
        )
        val requests = TrimLogic.planUniqueThumbnailRequests(mixedSlots)
        assertTrue("Only the long clip should trigger new decoding when short clips flood the timeline", requests.all { it.path == "/tmp/long_only.mp4" })
    }

    @Test
    fun `stepTrimPreviewPlayback advances monotonically clamps spikes and stops cleanly at end without looping`() {
        val segStartUs = 2_000_000L
        val segEndUs = 3_000_000L
        val trackStartUs = 1_000_000L
        val trackEndUs = 3_000_000L // e.g. 2x speed source range

        // Frame 1: normal 16.667ms vsync delta
        val step1 = TrimLogic.stepTrimPreviewPlayback(
            prevElapsedUs = 0L,
            frameDeltaNs = 16_667_000L,
            segmentStartUs = segStartUs,
            segmentEndUs = segEndUs,
            trackStartUs = trackStartUs,
            trackEndUs = trackEndUs
        )
        assertEquals(16_667L, step1.elapsedUs)
        assertEquals(segStartUs + 16_667L, step1.timelineUs)
        assertEquals(false, step1.reachedEnd)
        assertTrue(step1.trackUs > trackStartUs && step1.trackUs < trackEndUs)

        // Frame 2: huge 250ms stall spike must be clamped to MAX_TRIM_PREVIEW_FRAME_DT_US (50ms)
        val step2 = TrimLogic.stepTrimPreviewPlayback(
            prevElapsedUs = step1.elapsedUs,
            frameDeltaNs = 250_000_000L,
            segmentStartUs = segStartUs,
            segmentEndUs = segEndUs,
            trackStartUs = trackStartUs,
            trackEndUs = trackEndUs
        )
        assertEquals(step1.elapsedUs + TrimLogic.MAX_TRIM_PREVIEW_FRAME_DT_US, step2.elapsedUs)
        assertTrue(step2.timelineUs > step1.timelineUs)
        assertEquals(false, step2.reachedEnd)

        // Frame 3: negative/zero frameDeltaNs must never step backward
        val step3 = TrimLogic.stepTrimPreviewPlayback(
            prevElapsedUs = step2.elapsedUs,
            frameDeltaNs = -5_000_000L,
            segmentStartUs = segStartUs,
            segmentEndUs = segEndUs,
            trackStartUs = trackStartUs,
            trackEndUs = trackEndUs
        )
        assertEquals(step2.elapsedUs, step3.elapsedUs)
        assertEquals(step2.timelineUs, step3.timelineUs)
        assertEquals(false, step3.reachedEnd)

        // Final frame reaching Out boundary stops cleanly instead of wrapping back to In
        val endStep = TrimLogic.stepTrimPreviewPlayback(
            prevElapsedUs = 980_000L,
            frameDeltaNs = 33_333_000L,
            segmentStartUs = segStartUs,
            segmentEndUs = segEndUs,
            trackStartUs = trackStartUs,
            trackEndUs = trackEndUs
        )
        assertEquals(true, endStep.reachedEnd)
        assertEquals(1_000_000L, endStep.elapsedUs)
        assertEquals(segEndUs - 1_000L, endStep.timelineUs)
        assertEquals(trackEndUs, endStep.trackUs)
    }

    @Test
    fun `resolveTrimPreviewResumeElapsedUs resumes mid-segment and restarts when unset or near end`() {
        // Unset (-1L) starts from 0
        assertEquals(
            0L,
            TrimLogic.resolveTrimPreviewResumeElapsedUs(
                pausedTrackUs = -1L,
                trackStartUs = 1_000_000L,
                trackEndUs = 5_000_000L,
                segmentDurationUs = 2_000_000L
            )
        )

        // Paused at midpoint (3s in [1s, 5s]) resumes at 50% of 2s timeline = 1s
        assertEquals(
            1_000_000L,
            TrimLogic.resolveTrimPreviewResumeElapsedUs(
                pausedTrackUs = 3_000_000L,
                trackStartUs = 1_000_000L,
                trackEndUs = 5_000_000L,
                segmentDurationUs = 2_000_000L
            )
        )

        // Paused right at Out boundary restarts cleanly from 0
        assertEquals(
            0L,
            TrimLogic.resolveTrimPreviewResumeElapsedUs(
                pausedTrackUs = 4_995_000L,
                trackStartUs = 1_000_000L,
                trackEndUs = 5_000_000L,
                segmentDurationUs = 2_000_000L
            )
        )
    }

    @Test
    fun `resolveClipMaxSourceUs allows still photo and color clips to extend past 3s and 30s`() {
        val stillMap = TimeMap(inUs = 0L, outUs = 0L, speedNum = 0, speedDen = 100)
        // Fresh 3s still clip gets at least STILL_TRIM_SHEET_BASE_MAX_US (60s) range in Trim Sheet
        val freshMax = TrimLogic.resolveClipMaxSourceUs(
            initialMap = stillMap,
            reportedNaturalUs = 3_000_000L,
            clipDurationMs = 3_000L,
            isStill = true
        )
        assertEquals(TrimLogic.STILL_TRIM_SHEET_BASE_MAX_US, freshMax)

        // Already-extended 90s still clip preserves full 90s range without shrinking
        val extendedMax = TrimLogic.resolveClipMaxSourceUs(
            initialMap = stillMap,
            reportedNaturalUs = 3_000_000L,
            clipDurationMs = 90_000L,
            isStill = true
        )
        assertEquals(90_000_000L, extendedMax)
    }

    @Test
    fun `planGlobalTimelineTrim preserves still clip longer than 30s without freeze truncation`() {
        val clips = listOf(
            GlobalTrimClipInput(
                originalIndex = 0,
                clipStartUs = 0L,
                clipEndUs = 50_000_000L, // 50s still photo clip
                currentMap = TimeMap(inUs = 0L, outUs = 0L, speedNum = 0, speedDen = 100),
                durationMs = 50_000L,
                isStill = true
            )
        )
        val plan = TrimLogic.planGlobalTimelineTrim(
            clips = clips,
            totalUs = 50_000_000L,
            globalStartUs = 5_000_000L,
            globalEndUs = 45_000_000L
        )
        assertNotNull(plan)
        assertEquals(1, plan!!.kept.size)
        assertEquals(0L, plan.kept[0].newInUs)
        assertEquals(0L, plan.kept[0].newOutUs)
        assertEquals(0, plan.kept[0].speedNum)
        assertEquals(40_000L, plan.kept[0].newDurationMs)
    }

    @Test
    fun `resolveTrackTouchTarget distinguishes handles from interior clip scrub across normal narrow and locked trims`() {
        // Standard clip selection [100f, 400f]
        assertEquals(
            TrimTrackTouchTarget.LEFT_HANDLE,
            TrimLogic.resolveTrackTouchTarget(
                touchX = 88f,
                selectionLeftX = 100f,
                selectionRightX = 400f,
                handleWidthPx = 30f,
                handleOuterHitRadiusPx = 72f,
                handleInnerHitMarginPx = 12f,
                lockLeftHandle = false
            )
        )
        assertEquals(
            TrimTrackTouchTarget.RIGHT_HANDLE,
            TrimLogic.resolveTrackTouchTarget(
                touchX = 415f,
                selectionLeftX = 100f,
                selectionRightX = 400f,
                handleWidthPx = 30f,
                handleOuterHitRadiusPx = 72f,
                handleInnerHitMarginPx = 12f,
                lockLeftHandle = false
            )
        )
        // Interior touches anywhere inside clip layer initiate scrubbing
        assertEquals(
            TrimTrackTouchTarget.CLIP_SCRUB,
            TrimLogic.resolveTrackTouchTarget(
                touchX = 250f,
                selectionLeftX = 100f,
                selectionRightX = 400f,
                handleWidthPx = 30f,
                handleOuterHitRadiusPx = 72f,
                handleInnerHitMarginPx = 12f,
                lockLeftHandle = false
            )
        )
        // Narrow clip [200f, 230f] still preserves an interior scrub zone
        assertEquals(
            TrimTrackTouchTarget.CLIP_SCRUB,
            TrimLogic.resolveTrackTouchTarget(
                touchX = 215f,
                selectionLeftX = 200f,
                selectionRightX = 230f,
                handleWidthPx = 30f,
                handleOuterHitRadiusPx = 72f,
                handleInnerHitMarginPx = 12f,
                lockLeftHandle = false
            )
        )
        // Locked left handle (freeze clip) allows scrubbing near left edge and ignores touches outside left
        assertEquals(
            TrimTrackTouchTarget.CLIP_SCRUB,
            TrimLogic.resolveTrackTouchTarget(
                touchX = 104f,
                selectionLeftX = 100f,
                selectionRightX = 400f,
                handleWidthPx = 30f,
                handleOuterHitRadiusPx = 72f,
                handleInnerHitMarginPx = 12f,
                lockLeftHandle = true
            )
        )
        assertEquals(
            TrimTrackTouchTarget.NONE,
            TrimLogic.resolveTrackTouchTarget(
                touchX = 50f,
                selectionLeftX = 100f,
                selectionRightX = 400f,
                handleWidthPx = 30f,
                handleOuterHitRadiusPx = 72f,
                handleInnerHitMarginPx = 12f,
                lockLeftHandle = true
            )
        )
    }

    @Test
    fun `resolveScrubTrackUs maps touch coordinates accurately and clamps to selected trim bounds`() {
        // Track [50f..450f] (width 400f) representing 0..10s, trimmed to [2s..8s]
        assertEquals(
            5_000_000L,
            TrimLogic.resolveScrubTrackUs(
                touchX = 250f,
                trackLeftPx = 50f,
                trackWidthPx = 400f,
                maxSourceUs = 10_000_000L,
                minTrackUs = 2_000_000L,
                maxTrackUs = 8_000_000L
            )
        )
        // Dragging past left trim boundary clamps cleanly to minTrackUs
        assertEquals(
            2_000_000L,
            TrimLogic.resolveScrubTrackUs(
                touchX = 60f,
                trackLeftPx = 50f,
                trackWidthPx = 400f,
                maxSourceUs = 10_000_000L,
                minTrackUs = 2_000_000L,
                maxTrackUs = 8_000_000L
            )
        )
        // Dragging past right trim boundary clamps cleanly to maxTrackUs
        assertEquals(
            8_000_000L,
            TrimLogic.resolveScrubTrackUs(
                touchX = 440f,
                trackLeftPx = 50f,
                trackWidthPx = 400f,
                maxSourceUs = 10_000_000L,
                minTrackUs = 2_000_000L,
                maxTrackUs = 8_000_000L
            )
        )
        // Non-finite input safely falls back to minTrackUs
        assertEquals(
            2_000_000L,
            TrimLogic.resolveScrubTrackUs(
                touchX = Float.NaN,
                trackLeftPx = 50f,
                trackWidthPx = 400f,
                maxSourceUs = 10_000_000L,
                minTrackUs = 2_000_000L,
                maxTrackUs = 8_000_000L
            )
        )
    }

    @Test
    fun `resolveScrubTimelineUs maps track timestamps accurately across speed-scaled segments and boundaries`() {
        // 2x speed clip: source [2s..6s] (4s span) mapped onto timeline [10s..12s] (2s span)
        assertEquals(
            10_000_000L,
            TrimLogic.resolveScrubTimelineUs(
                trackUs = 2_000_000L,
                trackStartUs = 2_000_000L,
                trackEndUs = 6_000_000L,
                segmentStartUs = 10_000_000L,
                segmentEndUs = 12_000_000L
            )
        )
        assertEquals(
            11_000_000L,
            TrimLogic.resolveScrubTimelineUs(
                trackUs = 4_000_000L,
                trackStartUs = 2_000_000L,
                trackEndUs = 6_000_000L,
                segmentStartUs = 10_000_000L,
                segmentEndUs = 12_000_000L
            )
        )
        // At Out boundary, clamps cleanly to endFrameTimelineUs (segmentEndUs - 1ms)
        assertEquals(
            11_999_000L,
            TrimLogic.resolveScrubTimelineUs(
                trackUs = 6_000_000L,
                trackStartUs = 2_000_000L,
                trackEndUs = 6_000_000L,
                segmentStartUs = 10_000_000L,
                segmentEndUs = 12_000_000L
            )
        )
    }
}
