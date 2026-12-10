package com.flowcut.app.engine

import com.flowcut.app.engine.perf.Level
import com.flowcut.app.engine.perf.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadScalingPolicyTest {

    @Test
    fun resolveScalesPreviewTextStickerImageAndPipAcrossTiersAndLoad() {
        val lightHigh = LoadScalingPolicy.resolve(
            tier = Tier.HIGH,
            governorLevel = Level.FULL,
            activeVisualCount = 4,
            activePipCount = 1,
            cpuCores = 8
        )
        assertEquals(LoadScalingPolicy.DEFAULT_PREVIEW_TEXT_TEX_PIXELS, lightHigh.maxTextTexPixels)
        assertEquals(LoadScalingPolicy.DEFAULT_PREVIEW_STICKER_DIM, lightHigh.previewStickerMaxDim)
        assertEquals(LoadScalingPolicy.DEFAULT_PREVIEW_IMAGE_DIM, lightHigh.previewImageMaxDim)
        assertEquals(1.0f, lightHigh.pipDimScaleFactor, 0.0001f)
        assertEquals(6, lightHigh.audioDecodeThreads)

        // Max load: 40 Text/Stickers + 4 PIPs = 44 visual layers on MID & LOW devices
        val maxMid = LoadScalingPolicy.resolve(
            tier = Tier.MID,
            governorLevel = Level.FULL,
            activeVisualCount = 44,
            activePipCount = 4,
            cpuCores = 6
        )
        assertEquals(LoadScalingPolicy.HEAVY_LOAD_TEXT_TEX_PIXELS, maxMid.maxTextTexPixels)
        assertEquals(LoadScalingPolicy.HEAVY_LOAD_STICKER_DIM, maxMid.previewStickerMaxDim)
        assertEquals(LoadScalingPolicy.MODERATE_LOAD_IMAGE_DIM, maxMid.previewImageMaxDim)
        assertTrue("Mid tier at 44 layers + 4 PIPs should gently trim PIP preview dims", maxMid.pipDimScaleFactor < 1.0f)

        val maxLow = LoadScalingPolicy.resolve(
            tier = Tier.LOW,
            governorLevel = Level.MINIMAL,
            activeVisualCount = 44,
            activePipCount = 4,
            cpuCores = 4
        )
        assertEquals(LoadScalingPolicy.LOW_TIER_HEAVY_TEXT_TEX_PIXELS, maxLow.maxTextTexPixels)
        assertEquals(LoadScalingPolicy.LOW_TIER_HEAVY_STICKER_DIM, maxLow.previewStickerMaxDim)
        assertEquals(LoadScalingPolicy.HEAVY_LOAD_IMAGE_DIM, maxLow.previewImageMaxDim)
        assertTrue("Low tier at max load must scale PIP preview more aggressively than Mid tier", maxLow.pipDimScaleFactor < maxMid.pipDimScaleFactor)
        assertEquals(4, maxLow.audioDecodeThreads)
    }

    @Test
    fun shouldFreezeDynamicTextRebakeOnlyDuringLivePlaybackOrScrubWithExistingTex() {
        assertTrue(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = true,
                isScrubOrFling = false,
                isExport = false,
                hasExistingMatchingTex = true
            )
        )
        assertTrue(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = false,
                isScrubOrFling = true,
                isExport = false,
                hasExistingMatchingTex = true
            )
        )
        // Paused editing MUST allow dynamic high-res re-bake
        assertFalse(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = false,
                isScrubOrFling = false,
                isExport = false,
                hasExistingMatchingTex = true
            )
        )
        // Offline export MUST NEVER freeze dynamic text quality
        assertFalse(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = true,
                isScrubOrFling = false,
                isExport = true,
                hasExistingMatchingTex = true
            )
        )
        // First-time bake with no cached texture MUST NOT freeze
        assertFalse(
            LoadScalingPolicy.shouldFreezeDynamicTextRebake(
                isPlaying = true,
                isScrubOrFling = false,
                isExport = false,
                hasExistingMatchingTex = false
            )
        )
    }

    @Test
    fun fastOverlayQuadEligibilityCoversPlainQuadsAndRejectsEffects() {
        assertTrue(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = false,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 1,
                chromaEnabled = false,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = true,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = false,
                colorAdjustIsIdentity = false,
                legacyBrightness = 0f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
        assertFalse(
            LoadScalingPolicy.isFastOverlayQuadEligible(
                maskType = 0,
                chromaEnabled = false,
                colorAdjustIsIdentity = true,
                legacyBrightness = 0.2f,
                legacyContrast = 1f,
                legacySaturation = 1f,
                legacyClarity = 0f,
                legacyUhd = 0f
            )
        )
    }

    @Test
    fun scalePipPreviewDimPreservesAlignmentAndFloor() {
        assertEquals(640, LoadScalingPolicy.scalePipPreviewDim(640, 1.0f))
        val scaled = LoadScalingPolicy.scalePipPreviewDim(640, 0.72f)
        assertEquals(0, scaled % 16)
        assertTrue(scaled in 224 until 640)
        assertEquals(224, LoadScalingPolicy.scalePipPreviewDim(240, 0.6f))
    }
}
