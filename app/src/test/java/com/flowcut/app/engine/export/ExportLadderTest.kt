package com.flowcut.app.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportLadderTest {

    @Test
    fun test4K60FpsNeverStepsDownResolutionOrFps() {
        val req = OutputSpec(Aspect.R16_9, 2160, 60, Quality.HIGH, OutCodec.AVC)
        val list = ExportLadder.candidates(req)

        assertEquals(2, list.size)
        assertEquals(req, list[0])
        assertEquals(req.copy(codec = OutCodec.HEVC), list[1])

        // Strictly preserve user-selected resolution and FPS across all candidates
        assertTrue(list.all { it.shortSide == 2160 && it.fps == 60 && it.aspect == Aspect.R16_9 })
    }

    @Test
    fun test1080p30FpsNeverStepsDownResolutionOrFps() {
        val req = OutputSpec(Aspect.R9_16, 1080, 30, Quality.HIGH, OutCodec.HEVC)
        val list = ExportLadder.candidates(req)

        assertEquals(2, list.size)
        assertEquals(req, list[0])
        assertEquals(req.copy(codec = OutCodec.AVC), list[1])

        assertTrue(list.all { it.shortSide == 1080 && it.fps == 30 && it.aspect == Aspect.R9_16 })
    }
}
