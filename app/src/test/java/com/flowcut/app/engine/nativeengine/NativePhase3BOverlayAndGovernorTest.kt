package com.flowcut.app.engine.nativeengine

import com.flowcut.app.engine.AnimatedTransformEvaluator
import com.flowcut.app.engine.ClipColorAdjust
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.model.Clip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Phase 3B Verification Suite:
 *  - Multi-device cross-tier Performance Governor & VPU routing matrix (2GB Unisoc, MT6833P single-VPU,
 *    Exynos 10-bit/HDR stream, 12GB Snapdragon flagship)
 *  - Runtime EMA frame-time governor step-down (floor 480p) + offline Export full-res bypass
 *  - Snapshot Wire Format v4 round-trip + v3 backward compatibility
 *  - Zero video decoder teardowns on keyframe/text/sticker/mask/chroma/mosaic edits
 *  - Zero-GC contentHash invariance across transform/keyframe/mask/chroma/opacity edits
 *  - Keyframe smoothstep & IN/OUT/LOOP animation parity against Kotlin AnimatedTransformEvaluator
 */
class NativePhase3BOverlayAndGovernorTest {

    // =========================================================================
    // 1. 4-Device Simulated Cross-Device Matrix
    // =========================================================================

    @Test
    fun deviceMatrix_2gbUnisocBudget_classifiesLowTierAndForcesSwPip() {
        val policy = NativePerformanceGovernorPolicy.evaluate(
            NativePerformanceGovernorPolicy.DeviceProfileInput(
                manufacturer = "itel",
                brand = "itel",
                hardware = "sp9863a",
                boardPlatform = "ums9230",
                socModel = "Unisoc Tiger T606",
                glRenderer = "Mali-G31",
                sdkInt = 30,
                totalRamMb = 2048L,
                is64Bit = false
            )
        )
        assertEquals(NativePerformanceGovernorPolicy.Tier.LOW, policy.tier)
        assertEquals(540, policy.initialPreviewCapPx)
        assertTrue(policy.reducedBlurTaps)
        assertEquals(64, policy.overlayCacheBudgetMb)
        assertEquals(1024, policy.maxOverlayBitmapDimPx)
        assertEquals(1, policy.maxConcurrentHwDecoders)
        assertTrue(policy.isSingleVpuChipset)
        assertTrue(policy.preferSoftwarePipDecode)
        assertTrue(NativePerformanceGovernorPolicy.shouldRoutePipToSoftware(policy, activeMainHwDecoders = 1, activeTotalHwDecoders = 1))
    }

    @Test
    fun deviceMatrix_mt6833pSingleVpu_reservesHwForMainABAndRoutesPipToSoftware() {
        val policy = NativePerformanceGovernorPolicy.evaluate(
            NativePerformanceGovernorPolicy.DeviceProfileInput(
                manufacturer = "realme",
                brand = "realme",
                hardware = "mt6833",
                boardPlatform = "mt6833",
                socModel = "MT6833P",
                glRenderer = "Mali-G57 MC2",
                sdkInt = 31,
                totalRamMb = 6144L,
                is64Bit = true
            )
        )
        assertEquals(NativePerformanceGovernorPolicy.Tier.MID, policy.tier)
        assertEquals(720, policy.initialPreviewCapPx)
        assertFalse(policy.reducedBlurTaps)
        assertEquals(128, policy.overlayCacheBudgetMb)
        assertEquals(1536, policy.maxOverlayBitmapDimPx)
        assertTrue("MT6833P must be flagged singleVpu", policy.isSingleVpuChipset)
        assertEquals(2, policy.maxConcurrentHwDecoders)
        assertTrue("MT6833P must auto-route Video PiP to FFmpeg SW to protect Main A+B transitions", policy.preferSoftwarePipDecode)
        assertTrue(NativePerformanceGovernorPolicy.shouldRoutePipToSoftware(policy, activeMainHwDecoders = 2, activeTotalHwDecoders = 2))
    }

    @Test
    fun deviceMatrix_exynos10BitHdrStream_routesCleanlyToSoftwareFallback() {
        val policy = NativePerformanceGovernorPolicy.evaluate(
            NativePerformanceGovernorPolicy.DeviceProfileInput(
                manufacturer = "samsung",
                brand = "samsung",
                hardware = "exynos1280",
                boardPlatform = "s5e8825",
                socModel = "Exynos 1280",
                glRenderer = "Mali-G68",
                sdkInt = 33,
                totalRamMb = 6144L,
                is64Bit = true
            )
        )
        assertEquals(NativePerformanceGovernorPolicy.Tier.MID, policy.tier)
        assertTrue(policy.isSingleVpuChipset)
        assertTrue(policy.preferSoftwarePipDecode)
        // 10-bit PQ/HLG/BT.2020 streams must route cleanly to SW fallback without HW color corruption
        assertTrue(
            NativePerformanceGovernorPolicy.shouldRouteStreamToSoftwareForColorOrDepth(
                bitsPerComponent = 10,
                isHdrTransfer = true,
                isBt2020Primaries = true
            )
        )
        assertFalse(
            NativePerformanceGovernorPolicy.shouldRouteStreamToSoftwareForColorOrDepth(
                bitsPerComponent = 8,
                isHdrTransfer = false,
                isBt2020Primaries = false
            )
        )
    }

    @Test
    fun deviceMatrix_12gbSnapdragonFlagship_classifiesHighTierWithHwPipAllowed() {
        val policy = NativePerformanceGovernorPolicy.evaluate(
            NativePerformanceGovernorPolicy.DeviceProfileInput(
                manufacturer = "OnePlus",
                brand = "OnePlus",
                hardware = "qcom",
                boardPlatform = "kalama",
                socModel = "SM8550",
                glRenderer = "Adreno (TM) 740",
                sdkInt = 34,
                totalRamMb = 12288L,
                is64Bit = true
            )
        )
        assertEquals(NativePerformanceGovernorPolicy.Tier.HIGH, policy.tier)
        assertEquals(1080, policy.initialPreviewCapPx)
        assertFalse(policy.reducedBlurTaps)
        assertEquals(256, policy.overlayCacheBudgetMb)
        assertEquals(2048, policy.maxOverlayBitmapDimPx)
        assertFalse(policy.isSingleVpuChipset)
        assertEquals(4, policy.maxConcurrentHwDecoders)
        assertFalse(policy.preferSoftwarePipDecode)
        assertFalse(NativePerformanceGovernorPolicy.shouldRoutePipToSoftware(policy, activeMainHwDecoders = 2, activeTotalHwDecoders = 2))
        // Once all 4 HW slots are saturated, additional PiPs automatically route to SW
        assertTrue(NativePerformanceGovernorPolicy.shouldRoutePipToSoftware(policy, activeMainHwDecoders = 2, activeTotalHwDecoders = 4))
    }

    // =========================================================================
    // 2. Runtime EMA Governor Step-Down + Export Full-Resolution Bypass
    // =========================================================================

    @Test
    fun runtimeGovernor_stepsDownAfter20ConsecutiveSlowFramesNeverBelow480p_andNeverCapsExport() {
        val gov = NativePerformanceGovernorPolicy.RuntimeEmaGovernor(initialCapPx = 1080)
        assertEquals(1080, gov.activePreviewCapPx)

        // 19 slow frames must not step down yet
        var stepped = false
        repeat(19) {
            stepped = stepped || gov.recordFrameTimeMs(30.0f, vsyncBudgetMs = 16.67f)
        }
        assertFalse(stepped)
        assertEquals(1080, gov.activePreviewCapPx)

        // 20th consecutive slow frame steps 1080 -> 720
        assertTrue(gov.recordFrameTimeMs(30.0f, vsyncBudgetMs = 16.67f))
        assertEquals(720, gov.activePreviewCapPx)
        assertEquals(1, gov.stepDownCount)

        // Next 20 slow frames step 720 -> 540 and enable reducedBlurTaps
        repeat(19) { assertFalse(gov.recordFrameTimeMs(30.0f)) }
        assertTrue(gov.recordFrameTimeMs(30.0f))
        assertEquals(540, gov.activePreviewCapPx)
        assertTrue(gov.reducedBlurTaps)
        assertEquals(2, gov.stepDownCount)

        // Next 20 slow frames step 540 -> 480 (floor)
        repeat(19) { assertFalse(gov.recordFrameTimeMs(30.0f)) }
        assertTrue(gov.recordFrameTimeMs(30.0f))
        assertEquals(480, gov.activePreviewCapPx)
        assertEquals(3, gov.stepDownCount)

        // Further slow frames NEVER drop below 480p floor
        repeat(40) { assertFalse(gov.recordFrameTimeMs(40.0f)) }
        assertEquals(480, gov.activePreviewCapPx)

        // Interactive preview obeys active 480p cap
        val (prevW, prevH) = NativePerformanceGovernorPolicy.resolveRenderDimensions(
            surfaceW = 1080,
            surfaceH = 1920,
            activePreviewCapPx = gov.activePreviewCapPx,
            isExport = false
        )
        assertEquals(480, minOf(prevW, prevH))

        // Offline export ALWAYS bypasses preview cap and renders full 1080p / 4K resolution
        val (exp1080W, exp1080H) = NativePerformanceGovernorPolicy.resolveRenderDimensions(
            surfaceW = 1080,
            surfaceH = 1920,
            activePreviewCapPx = gov.activePreviewCapPx,
            isExport = true
        )
        assertEquals(1080, exp1080W)
        assertEquals(1920, exp1080H)

        val (exp4kW, exp4kH) = NativePerformanceGovernorPolicy.resolveRenderDimensions(
            surfaceW = 2160,
            surfaceH = 3840,
            activePreviewCapPx = gov.activePreviewCapPx,
            isExport = true
        )
        assertEquals(2160, exp4kW)
        assertEquals(3840, exp4kH)
    }

    // =========================================================================
    // 3. Snapshot v4 Round-Trip, Zero-Teardown Diff & Zero-GC Content Hash
    // =========================================================================

    @Test
    fun snapshotV4_roundTripPreservesVideoPipAndGraphicOverlaysWithMasksAnimationsKeyframesAndMosaic() {
        val clip = Clip("main-1", "file:///storage/main.mp4", 6_000L, 1920, 1080, 0)
        val pip = OverlayItem(
            id = "pip-1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 10,
            startUs = 500_000L,
            endUs = 5_000_000L,
            mediaPath = "file:///storage/pip.mp4",
            intrinsicWidth = 1280,
            intrinsicHeight = 720,
            transform = ClipTransform(panX = 0.1f, panY = -0.05f, scale = 0.6f, rotationDeg = 10f, opacity = 0.9f, isFlippedH = true),
            maskType = 3, // Heart
            maskFeather = 0.12f,
            maskInvert = true,
            chromaEnabled = true,
            chromaColorArgb = 0xFF00EE44.toInt(),
            chromaThreshold = 0.32f,
            chromaBlend = 0.18f,
            animInType = 4, // Zoom In
            animInDurationUs = 450_000L,
            animOutType = 1, // Fade Out
            animOutDurationUs = 350_000L,
            animLoopType = 2, // Float
            animLoopDurationUs = 1_200_000L,
            keyframes = listOf(
                OverlayKeyframe(0L, panX = -0.2f, panY = 0f, scale = 0.5f, rotationDeg = 0f, opacity = 0.7f),
                OverlayKeyframe(2_000_000L, panX = 0.2f, panY = 0.1f, scale = 0.9f, rotationDeg = 20f, opacity = 1.0f)
            )
        )
        val hindiText = OverlayItem(
            id = "text-hindi-1",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 20,
            startUs = 0L,
            endUs = 4_000_000L,
            text = "नमस्ते FlowCut 🔥",
            textColorArgb = 0xFFFFEE00.toInt(),
            borderAlpha = 0.85f,
            borderThickness = 0.5f,
            labelAlpha = 0.6f,
            labelColorArgb = 0xFF112233.toInt(),
            animInType = 1,
            animLoopType = 1,
            keyframes = listOf(
                OverlayKeyframe(500_000L, panX = 0f, panY = -0.2f, scale = 1.1f, rotationDeg = -5f, opacity = 1f)
            )
        )
        val sticker = OverlayItem(
            id = "sticker-1",
            type = LayerType.STICKER,
            laneIndex = 1,
            zIndex = 22,
            startUs = 200_000L,
            endUs = 3_000_000L,
            text = "🚀"
        )
        val imagePip = OverlayItem(
            id = "img-1",
            type = LayerType.IMAGE,
            laneIndex = 1,
            zIndex = 15,
            startUs = 0L,
            endUs = 3_500_000L,
            mediaPath = "file:///storage/logo.png",
            maskType = 1, // Circle
            maskFeather = 0.08f,
            colorAdjust = ClipColorAdjust(brightness = 0.1f, contrast = 0.2f)
        )
        val mosaic = OverlayItem(
            id = "mosaic-1",
            type = LayerType.MOSAIC,
            laneIndex = 2,
            zIndex = 30,
            startUs = 1_000_000L,
            endUs = 4_500_000L,
            transform = ClipTransform(panX = 0.05f, panY = 0.05f, scale = 0.45f, opacity = 0.95f),
            maskType = 2, // RoundedRect
            maskFeather = 0.15f,
            mosaicStyle = 1, // Gaussian Blur
            mosaicIntensity = 0.72f,
            mosaicFeather = 0.14f
        )

        val snap = NativeTimelineSnapshotMapper.buildSnapshot(
            version = 99L,
            clips = listOf(clip),
            overlays = listOf(mosaic, hindiText, pip, sticker, imagePip),
            aspectRatio = 9f / 16f
        )
        val (buf, written) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snap)
        assertTrue(written > 200)

        val parsed = NativeTimelineSnapshotMapper.deserializeFromBuffer(buf)
        assertNotNull(parsed)
        parsed!!

        assertEquals(99L, parsed.version)
        assertEquals(1, parsed.overlayClips.size)
        val pPip = parsed.overlayClips[0]
        assertEquals(3, pPip.mask.type)
        assertEquals(0.12f, pPip.mask.feather, 1e-4f)
        assertTrue(pPip.mask.invert)
        assertEquals(4, pPip.animation.inType)
        assertEquals(450_000L, pPip.animation.inDurationUs)
        assertEquals(1, pPip.animation.outType)
        assertEquals(2, pPip.animation.loopType)
        assertEquals(2, pPip.keyframes.size)
        assertEquals(2_000_000L, pPip.keyframes[1].offsetUs)
        assertEquals(20f, pPip.keyframes[1].rotationDeg, 1e-4f)

        // Graphic overlays sorted back-to-front by zIndex: img(15), text(20), sticker(22), mosaic(30)
        assertEquals(4, parsed.graphicOverlays.size)
        assertEquals(listOf("img-1", "text-hindi-1", "sticker-1", "mosaic-1"), parsed.graphicOverlays.map { it.stableKey })
        assertEquals(NativeSnapshotGraphicOverlayItem.KIND_IMAGE, parsed.graphicOverlays[0].layerKind)
        assertEquals(NativeSnapshotGraphicOverlayItem.KIND_TEXT, parsed.graphicOverlays[1].layerKind)
        assertEquals(NativeSnapshotGraphicOverlayItem.KIND_STICKER, parsed.graphicOverlays[2].layerKind)
        assertEquals(NativeSnapshotGraphicOverlayItem.KIND_MOSAIC, parsed.graphicOverlays[3].layerKind)

        val pMosaic = parsed.graphicOverlays[3]
        assertEquals(1, pMosaic.mosaic.style)
        assertEquals(0.72f, pMosaic.mosaic.intensity, 1e-4f)
        assertEquals(0.14f, pMosaic.mosaic.feather, 1e-4f)
        assertEquals(2, pMosaic.mask.type)
        assertNotEquals(0L, parsed.graphicOverlays[1].contentHash)
        assertEquals(0L, pMosaic.contentHash)
    }

    @Test
    fun editingKeyframesTextMaskChromaMosaic_triggersZeroVideoDecoderTeardownsAndZeroBitmapRebakes() {
        val clip = Clip("main-1", "file:///storage/main.mp4", 6_000L, 1920, 1080, 0)
        val pip = OverlayItem(
            id = "pip-1",
            type = LayerType.VIDEO,
            laneIndex = 0,
            zIndex = 10,
            startUs = 0L,
            endUs = 5_000_000L,
            mediaPath = "file:///storage/pip.mp4"
        )
        val text = OverlayItem(
            id = "txt-1",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 20,
            startUs = 0L,
            endUs = 4_000_000L,
            text = "Hello World"
        )
        val mosaic = OverlayItem(
            id = "mos-1",
            type = LayerType.MOSAIC,
            laneIndex = 1,
            zIndex = 30,
            startUs = 0L,
            endUs = 4_000_000L,
            mosaicStyle = 0
        )

        val hashBefore = NativeTimelineSnapshotMapper.computeOverlayContentHash(text)
        val textTransformed = text.copy(
            transform = ClipTransform(panX = 0.25f, panY = -0.15f, scale = 1.6f, rotationDeg = 35f, opacity = 0.7f),
            maskType = 1,
            maskFeather = 0.2f,
            chromaEnabled = true,
            animInType = 4,
            animLoopType = 1,
            keyframes = listOf(OverlayKeyframe(1_000_000L, 0.3f, 0.1f, 1.4f, 15f, 0.8f)),
            startUs = 500_000L,
            endUs = 3_500_000L,
            zIndex = 25
        )
        val hashAfterTransform = NativeTimelineSnapshotMapper.computeOverlayContentHash(textTransformed)
        assertEquals(
            "Transform/keyframe/animation/mask/chroma/timing edits MUST NOT alter contentHash (0 Bitmap re-bakes)",
            hashBefore,
            hashAfterTransform
        )

        val hashAfterTextEdit = NativeTimelineSnapshotMapper.computeOverlayContentHash(
            textTransformed.copy(text = "नमस्ते Updated")
        )
        assertNotEquals("Editing actual text string MUST change contentHash", hashBefore, hashAfterTextEdit)

        val snapBefore = NativeTimelineSnapshotMapper.buildSnapshot(1L, listOf(clip), listOf(pip, text, mosaic), 16f / 9f)
        val snapAfter = NativeTimelineSnapshotMapper.buildSnapshot(
            2L,
            listOf(clip),
            listOf(
                pip.copy(
                    maskType = 4,
                    chromaEnabled = true,
                    keyframes = listOf(OverlayKeyframe(1_000_000L, 0.15f, -0.1f, 0.8f, 12f, 0.9f))
                ),
                textTransformed.copy(text = "नमस्ते Updated"),
                mosaic.copy(mosaicStyle = 4, mosaicIntensity = 0.85f)
            ),
            16f / 9f
        )

        val videoDiff = NativeTimelineSnapshotMapper.computeIncrementalVideoDiff(snapBefore, snapAfter)
        assertTrue(
            "Keyframe/mask/chroma/text/mosaic edits must trigger 0 structural video decoder teardowns",
            videoDiff.none {
                it.kind == IncrementalVideoDiffKind.ADDED ||
                    it.kind == IncrementalVideoDiffKind.REMOVED ||
                    it.kind == IncrementalVideoDiffKind.MEDIA_CHANGED
            }
        )
        assertEquals(1, videoDiff.size)
        assertEquals(IncrementalVideoDiffKind.TRANSFORM_OR_PARAMS_ONLY, videoDiff[0].kind)
    }

    @Test
    fun wireFormatV3Buffer_stillDeserializesCleanlyUnderV4Reader() {
        val buf = ByteBuffer.allocateDirect(1024).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(NativeTimelineSnapshotMapper.WIRE_MAGIC)
        buf.putInt(NativeTimelineSnapshotMapper.WIRE_FORMAT_VERSION_V3)
        buf.putLong(77L)
        buf.putLong(3_000_000L)
        buf.putInt(1080); buf.putInt(1920); buf.putFloat(30f)
        buf.putInt(1); buf.putInt(0); buf.putInt(0); buf.putInt(0); buf.putInt(0)

        // Single main clip (v3 layout, NO v4 suffix)
        buf.putInt(501)
        writeString(buf, "clip-v3")
        writeString(buf, "file:///v3.mp4")
        buf.put(1); buf.putInt(0); buf.putLong(0L); buf.putLong(3_000_000L)
        buf.putInt(1)
        buf.putLong(0L); buf.putLong(3_000_000L); buf.putLong(0L); buf.putLong(3_000_000L)
        buf.putInt(1); buf.putInt(1); buf.put(0)
        buf.putInt(1920); buf.putInt(1080); buf.putInt(0); buf.putInt(30); buf.put(0)
        buf.putFloat(0.5f); buf.putFloat(0.5f); buf.putFloat(1f); buf.putFloat(1f); buf.putFloat(0f)
        buf.putFloat(0f); buf.putFloat(0f); buf.putFloat(1f); buf.putFloat(1f)
        buf.putFloat(1f); buf.put(1)
        buf.putInt(0); buf.putFloat(0.8f); buf.putInt(0); buf.putFloat(0.7f)
        buf.putFloat(0f); buf.putFloat(1f); buf.putFloat(1f)
        // v3 suffix
        buf.putFloat(0.1f); buf.putFloat(-0.1f); buf.putFloat(1.2f); buf.putFloat(5f)
        buf.put(0); buf.put(0); buf.put(0); buf.putFloat(0f)
        repeat(12) { buf.putFloat(0f) }
        buf.putInt(1); buf.putInt(0xFF112233.toInt()); buf.putFloat(0.5f); buf.putInt(-1)
        buf.put(0); buf.putInt(0xFF00FF00.toInt()); buf.putFloat(0.35f); buf.putFloat(0.2f)
        buf.flip()

        val parsed = NativeTimelineSnapshotMapper.deserializeFromBuffer(buf)
        assertNotNull("v3 wire buffer must remain backward compatible", parsed)
        parsed!!
        assertEquals(77L, parsed.version)
        assertEquals(1, parsed.mainClips.size)
        assertEquals(0, parsed.mainClips[0].mask.type)
        assertTrue(parsed.mainClips[0].keyframes.isEmpty())
        assertTrue(parsed.graphicOverlays.isEmpty())
    }

    // =========================================================================
    // 4. Keyframe Smoothstep & Animation Evaluator Parity
    // =========================================================================

    @Test
    fun keyframeSmoothstepAndFadeInOut_matchesKotlinAnimatedTransformEvaluator() {
        val item = OverlayItem(
            id = "anim-1",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 10,
            startUs = 1_000_000L,
            endUs = 5_000_000L,
            animInType = 1, // Fade In
            animInDurationUs = 1_000_000L,
            animOutType = 1, // Fade Out
            animOutDurationUs = 1_000_000L,
            keyframes = listOf(
                OverlayKeyframe(0L, panX = 0.0f, panY = 0.0f, scale = 1.0f, rotationDeg = 0f, opacity = 1.0f),
                OverlayKeyframe(4_000_000L, panX = 0.4f, panY = -0.2f, scale = 2.0f, rotationDeg = 40f, opacity = 1.0f)
            )
        )
        val evaluator = AnimatedTransformEvaluator()

        // Midpoint (t = 0.5 -> smoothstep(0.5) = 0.5, outside IN/OUT fade windows -> opacity = 1.0)
        val mid = evaluator.evaluate(item, 3_000_000L)
        assertEquals(0.2f, mid.panX, 1e-4f)
        assertEquals(-0.1f, mid.panY, 1e-4f)
        assertEquals(1.5f, mid.scale, 1e-4f)
        assertEquals(20f, mid.rotationDeg, 1e-4f)
        assertEquals(1.0f, mid.opacity, 1e-4f)

        // Quarter point inside Fade In (localUs = 500_000L -> linearT=0.125 -> smoothstep=0.04296875)
        val early = evaluator.evaluate(item, 1_500_000L)
        val expectedSmooth = 0.125f * 0.125f * (3f - 2f * 0.125f)
        assertEquals(0.4f * expectedSmooth, early.panX, 1e-4f)
        assertTrue("Fade-in midpoint opacity must be between 0.1 and 0.9", early.opacity in 0.1f..0.9f)
    }

    private fun writeString(buf: ByteBuffer, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        buf.putInt(bytes.size)
        buf.put(bytes)
    }
}
