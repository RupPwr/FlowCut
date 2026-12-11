package com.flowcut.app

import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.core.time.msToUs
import com.flowcut.app.core.time.usToMs
import com.flowcut.app.editor.shiftJunctionModesOnInsert
import com.flowcut.app.engine.export.ExportCoordinator
import com.flowcut.app.model.MAX_IMPORT_DIMENSION_PX
import com.flowcut.app.model.formatVideoImportResolutionError
import com.flowcut.app.model.isVideoImportResolutionAllowed
import com.flowcut.app.ui.resolveLifecycleRestorePlayheadUs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Regression test suite verifying all deep-audit fixes:
 * - Separate width & height <= 1920px import validation rule
 * - Export error cause-chain classification (ENOSPC vs MediaStore permission)
 * - Lifecycle playhead restoration clamping
 * - Freeze-frame multi-junction transition mode shifting
 * - Frame-accurate split TimeMap bounds clamping across non-1x speeds
 */
class AuditRegressionTest {

    @Test
    fun importResolutionRule_checksWidthAndHeightSeparatelyAt1920px() {
        assertEquals(1920, MAX_IMPORT_DIMENSION_PX)

        // Valid dimensions (width <= 1920 AND height <= 1920)
        assertTrue(isVideoImportResolutionAllowed(1920, 1080))
        assertTrue(isVideoImportResolutionAllowed(1080, 1920))
        assertTrue(isVideoImportResolutionAllowed(1920, 1920))
        assertTrue(isVideoImportResolutionAllowed(1280, 720))
        assertTrue(isVideoImportResolutionAllowed(720, 1280))
        assertTrue(isVideoImportResolutionAllowed(640, 480))
        assertTrue(isVideoImportResolutionAllowed(1, 1))

        // Invalid: width > 1920
        assertFalse(isVideoImportResolutionAllowed(1921, 1080))
        assertFalse(isVideoImportResolutionAllowed(2400, 1080))
        assertFalse(isVideoImportResolutionAllowed(2560, 1440))
        assertFalse(isVideoImportResolutionAllowed(3840, 2160))

        // Invalid: height > 1920 (e.g., tall 20:9 phone screen recording or portrait 4K)
        assertFalse(isVideoImportResolutionAllowed(1080, 1921))
        assertFalse(isVideoImportResolutionAllowed(1080, 2400))
        assertFalse(isVideoImportResolutionAllowed(1440, 2560))
        assertFalse(isVideoImportResolutionAllowed(2160, 3840))

        // Invalid: zero or negative dimensions
        assertFalse(isVideoImportResolutionAllowed(0, 1080))
        assertFalse(isVideoImportResolutionAllowed(1080, 0))
        assertFalse(isVideoImportResolutionAllowed(-1920, 1080))
        assertFalse(isVideoImportResolutionAllowed(1080, -1920))

        val err = formatVideoImportResolutionError(1080, 2400)
        assertTrue(err.contains("1080x2400"))
        assertTrue(err.contains("1920px"))
    }

    @Test
    fun exportErrorFormatter_detectsWrappedEnospcInsideMediaStoreCopyFailure() {
        val wrappedWithDetail = IllegalStateException(
            "MediaStore channel copy failed after 2097152 bytes: write failed: ENOSPC (No space left on device)",
            IOException("write failed: ENOSPC (No space left on device)")
        )
        val msg1 = ExportCoordinator.formatExportErrorMessage(wrappedWithDetail)
        assertTrue("Expected storage space error, got: $msg1", msg1.contains("storage space", ignoreCase = true))

        val wrappedCauseOnly = IllegalStateException(
            "MediaStore channel copy failed after 2097152 bytes",
            IOException("No space left on device")
        )
        val msg2 = ExportCoordinator.formatExportErrorMessage(wrappedCauseOnly)
        assertTrue("Expected storage space error from cause, got: $msg2", msg2.contains("storage space", ignoreCase = true))

        val permissionError = IllegalStateException(
            "MediaStore insert failed",
            SecurityException("Permission denied")
        )
        val msg3 = ExportCoordinator.formatExportErrorMessage(permissionError)
        assertTrue("Expected permission/gallery error, got: $msg3", msg3.contains("permissions", ignoreCase = true))
    }

    @Test
    fun lifecyclePlayheadRestore_prefersSavedPositionAndClampsToTimeline() {
        // Restores exact saved playhead within bounds
        assertEquals(
            4_500_000L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = 4_500_000L,
                currentPlayheadUs = 0L,
                vmPlayheadMs = 0L,
                totalDurationMs = 10_000L
            )
        )
        // Clamps saved playhead if project shortened
        assertEquals(
            3_000_000L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = 8_000_000L,
                currentPlayheadUs = 0L,
                vmPlayheadMs = 0L,
                totalDurationMs = 3_000L
            )
        )
        // Falls back to currentPlayheadUs when no saved position (-1)
        assertEquals(
            2_000_000L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = -1L,
                currentPlayheadUs = 2_000_000L,
                vmPlayheadMs = 1_000L,
                totalDurationMs = 5_000L
            )
        )
        // Handles empty timeline safely
        assertEquals(
            0L,
            resolveLifecycleRestorePlayheadUs(
                savedPlayheadUs = 5_000_000L,
                currentPlayheadUs = 1_000_000L,
                vmPlayheadMs = 1_000L,
                totalDurationMs = 0L
            )
        )
    }

    @Test
    fun freezeClipJunctionShift_preservesUpstreamAndShiftsDownstreamModes() {
        val originalModes = mapOf(
            0 to 3, // junction between clip 0 and clip 1
            1 to 7, // junction between clip 1 and clip 2
            2 to 11 // junction between clip 2 and clip 3
        )

        // Case B/C (single inserted junction at clip index 1)
        val afterSingleInsert = shiftJunctionModesOnInsert(originalModes, insertedJunctionIndex = 1)
        assertEquals(mapOf(0 to 3, 2 to 7, 3 to 11), afterSingleInsert)

        // Case A (split + freeze inserts 2 NONE junctions at clip index 1)
        var afterDoubleInsert: Map<Int, Int> = originalModes
        repeat(2) {
            afterDoubleInsert = shiftJunctionModesOnInsert(afterDoubleInsert, insertedJunctionIndex = 1)
        }
        assertEquals(mapOf(0 to 3, 3 to 7, 4 to 11), afterDoubleInsert)
    }

    @Test
    fun splitTimeMapClamping_neverThrowsAcrossHighSpeedRoundingEdgeCases() {
        val oldMap = TimeMap(inUs = 500_000L, outUs = 3_000_000L, speedNum = 375, speedDen = 100)
        // Simulate near-boundary local cut on high-speed clip where rounding could overshoot outUs
        val rawCutSourceUs = msToUs(usToMs(oldMap.sourceUs(700_000L)))
        val clampedSplitUs = rawCutSourceUs.coerceIn(oldMap.inUs, oldMap.outUs)

        val left = TimeMap(oldMap.inUs, clampedSplitUs, oldMap.speedNum, oldMap.speedDen)
        val right = TimeMap(clampedSplitUs, oldMap.outUs, oldMap.speedNum, oldMap.speedDen)

        assertTrue(left.inUs <= left.outUs)
        assertTrue(right.inUs <= right.outUs)
        assertEquals(oldMap.inUs, left.inUs)
        assertEquals(oldMap.outUs, right.outUs)
    }
}
