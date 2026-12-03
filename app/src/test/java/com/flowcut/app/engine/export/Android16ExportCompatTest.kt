package com.flowcut.app.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Android16ExportCompatTest {

    @Test
    fun `foregroundServiceTypePriority returns unmasked MEDIA_PROCESSING then DATA_SYNC on Android 15 and 16`() {
        assertEquals(0x2000, Android16ExportCompat.FGS_TYPE_MEDIA_PROCESSING)
        assertEquals(1, Android16ExportCompat.FGS_TYPE_DATA_SYNC)

        // Verify the exact bitmask bug we fixed: androidx.core 1.13's 0x40000FFF mask zeroed 0x2000.
        assertEquals(0, Android16ExportCompat.FGS_TYPE_MEDIA_PROCESSING and 0x40000FFF)

        assertEquals(
            listOf(Android16ExportCompat.FGS_TYPE_MEDIA_PROCESSING, Android16ExportCompat.FGS_TYPE_DATA_SYNC),
            Android16ExportCompat.foregroundServiceTypePriority(36)
        )
        assertEquals(
            listOf(Android16ExportCompat.FGS_TYPE_MEDIA_PROCESSING, Android16ExportCompat.FGS_TYPE_DATA_SYNC),
            Android16ExportCompat.foregroundServiceTypePriority(35)
        )
        assertEquals(
            listOf(Android16ExportCompat.FGS_TYPE_DATA_SYNC),
            Android16ExportCompat.foregroundServiceTypePriority(34)
        )
    }

    @Test
    fun `mediaStoreInsertColumns and finalizeColumns strictly exclude read-only Android 16 columns`() {
        val insertCols = Android16ExportCompat.mediaStoreInsertColumns(
            displayName = "FlowCut_20261203_120000.mp4",
            relativePath = "Movies/FlowCut"
        )
        assertEquals(
            setOf("_display_name", "mime_type", "relative_path", "is_pending"),
            insertCols.keys
        )
        assertEquals("video/mp4", insertCols["mime_type"])
        assertEquals(1, insertCols["is_pending"])

        val forbiddenReadOnly = setOf("_size", "width", "height", "duration")
        for (col in forbiddenReadOnly) {
            assertFalse("Insert columns must not include read-only $col", insertCols.containsKey(col))
        }

        val finalizeCols = Android16ExportCompat.mediaStoreFinalizeColumns()
        assertEquals(mapOf("is_pending" to 0), finalizeCols)
        for (col in forbiddenReadOnly) {
            assertFalse("Finalize columns must not include read-only $col", finalizeCols.containsKey(col))
        }
    }

    @Test
    fun `mediaStoreRelativePaths tries Movies FlowCut then falls back to Movies`() {
        assertEquals(
            listOf("Movies/FlowCut", "Movies"),
            Android16ExportCompat.mediaStoreRelativePaths("Movies")
        )
    }

    @Test
    fun `isSecureOrUnsupportedEncoderName filters secure DRM codecs while keeping normal encoders`() {
        assertTrue(Android16ExportCompat.isSecureOrUnsupportedEncoderName("c2.qti.avc.encoder.secure"))
        assertTrue(Android16ExportCompat.isSecureOrUnsupportedEncoderName("OMX.qcom.video.encoder.avc.secure"))
        assertTrue(Android16ExportCompat.isSecureOrUnsupportedEncoderName("c2.mtk.hevc.encoder.secure.v2"))

        assertFalse(Android16ExportCompat.isSecureOrUnsupportedEncoderName("c2.qti.avc.encoder"))
        assertFalse(Android16ExportCompat.isSecureOrUnsupportedEncoderName("c2.android.avc.encoder"))
        assertFalse(Android16ExportCompat.isSecureOrUnsupportedEncoderName("c2.android.hevc.encoder"))
        assertFalse(Android16ExportCompat.isSecureOrUnsupportedEncoderName("c2.android.aac.encoder"))
    }

    @Test
    fun `sanitizeMuxerSampleFlags strips EOS and CODEC_CONFIG while preserving KEY_FRAME and PARTIAL_FRAME`() {
        val codecConfig = 2
        val endOfStream = 4
        val keyFrame = Android16ExportCompat.FLAG_KEY_FRAME
        val partialFrame = Android16ExportCompat.FLAG_PARTIAL_FRAME

        assertEquals(keyFrame, Android16ExportCompat.sanitizeMuxerSampleFlags(keyFrame or endOfStream))
        assertEquals(0, Android16ExportCompat.sanitizeMuxerSampleFlags(endOfStream))
        assertEquals(0, Android16ExportCompat.sanitizeMuxerSampleFlags(codecConfig))
        assertEquals(
            keyFrame or partialFrame,
            Android16ExportCompat.sanitizeMuxerSampleFlags(keyFrame or partialFrame or endOfStream or codecConfig)
        )
    }

    @Test
    fun `resolveDisplayDimensions honors CTU crop bounds and 90 or 270 degree track rotation`() {
        // 64-px CTU padded 1920x1088 with crop [0..1919, 0..1079] -> exact 1920x1080
        assertEquals(
            Pair(1920, 1080),
            Android16ExportCompat.resolveDisplayDimensions(
                rawWidth = 1920,
                rawHeight = 1088,
                rotationDegrees = 0,
                cropLeft = 0,
                cropRight = 1919,
                cropTop = 0,
                cropBottom = 1079
            )
        )

        // Landscape-encoded 4K (3840x2160) rotated 90 deg for portrait display -> 2160x3840
        assertEquals(
            Pair(2160, 3840),
            Android16ExportCompat.resolveDisplayDimensions(
                rawWidth = 3840,
                rawHeight = 2160,
                rotationDegrees = 90
            )
        )

        // Rotated 270 deg with CTU crop
        assertEquals(
            Pair(1080, 1920),
            Android16ExportCompat.resolveDisplayDimensions(
                rawWidth = 1920,
                rawHeight = 1088,
                rotationDegrees = 270,
                cropLeft = 0,
                cropRight = 1919,
                cropTop = 0,
                cropBottom = 1079
            )
        )
    }

    @Test
    fun `rankCandidates with softwareOnly guarantees software fallback even when hardware claims full support`() {
        val hw = ExportCapabilities.EncoderCandidateInfo(
            choice = ExportCapabilities.Choice(
                codecName = "c2.qti.avc.encoder",
                hardware = true,
                width = 1080,
                height = 1920,
                minBps = 200_000,
                maxBps = 100_000_000,
                isCanonicalCodec2 = true
            ),
            sizeSupported = true,
            sizeAndRateSupported = true
        )
        val sw = ExportCapabilities.EncoderCandidateInfo(
            choice = ExportCapabilities.Choice(
                codecName = "c2.android.avc.encoder",
                hardware = false,
                width = 1080,
                height = 1920,
                minBps = 200_000,
                maxBps = 45_000_000,
                isCanonicalCodec2 = true
            ),
            sizeSupported = true,
            sizeAndRateSupported = true
        )

        // Normal ranking puts HW first
        assertEquals(
            listOf("c2.qti.avc.encoder", "c2.android.avc.encoder"),
            ExportCapabilities.rankCandidates(listOf(hw, sw), allowSoftware = true).map { it.codecName }
        )

        // softwareOnly = true strictly excludes HW so Pass 2/3 genuinely fall back to SW
        assertEquals(
            listOf("c2.android.avc.encoder"),
            ExportCapabilities.rankCandidates(
                listOf(hw, sw),
                allowSoftware = true,
                softwareOnly = true
            ).map { it.codecName }
        )

        // excludedCodecNames skips a hardware encoder that already failed mid-export
        assertEquals(
            listOf("c2.android.avc.encoder"),
            ExportCapabilities.rankCandidates(
                listOf(hw, sw),
                allowSoftware = true,
                excludedCodecNames = setOf("c2.qti.avc.encoder")
            ).map { it.codecName }
        )
    }

    @Test
    fun `buildAttemptPlan enforces HW pass then guaranteed softwareOnly fallback across all resolutions and FPS without downgrades`() {
        val resolutions = listOf(720, 1080, 1440, 2160)
        val fpsList = listOf(24, 30, 60)

        for (shortSide in resolutions) {
            for (fps in fpsList) {
                val req = OutputSpec(Aspect.R9_16, shortSide, fps, Quality.HIGH, OutCodec.AVC)
                val plan = ExportCoordinator.buildAttemptPlan(req)

                assertEquals(6, plan.size)
                // Pass 1: HW only
                assertFalse(plan[0].softwareOnly)
                assertFalse(plan[1].softwareOnly)
                // Pass 2 & Pass 3: strictly softwareOnly
                assertTrue(plan[2].softwareOnly)
                assertTrue(plan[3].softwareOnly)
                assertTrue(plan[4].softwareOnly)
                assertTrue(plan[5].softwareOnly)

                // Every attempt strictly preserves user-selected resolution & FPS
                for (attempt in plan) {
                    assertEquals(shortSide, attempt.spec.shortSide)
                    assertEquals(fps, attempt.spec.fps)
                    assertEquals(req.size(), attempt.spec.size())
                }
            }
        }
    }
}
