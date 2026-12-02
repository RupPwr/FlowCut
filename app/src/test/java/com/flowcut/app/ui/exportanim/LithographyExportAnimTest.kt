package com.flowcut.app.ui.exportanim

import com.flowcut.app.shared.ExportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class LithographyExportAnimTest {

    @Test
    fun randomPixelRevealEngine_startsAtZero_andReveals100PercentAtCompletion() {
        val engine = RandomPixelRevealEngine(gridSize = 40, seed = 42L)
        assertTrue("Circular wafer should contain hundreds of cells", engine.totalCells > 900)

        engine.updateForProgress(0f, nowSec = 0f)
        assertEquals(0, engine.revealedCount)

        val addedHalf = engine.updateForProgress(0.5f, nowSec = 1.0f)
        assertTrue("Should expose roughly half the cells at 0.5f", addedHalf > engine.totalCells / 3)
        assertTrue("Should stay close to 50%", abs(engine.revealedCount - engine.totalCells / 2) <= 2)

        engine.updateForProgress(1.0f, nowSec = 2.0f)
        assertEquals("100% of circular wafer cells must be revealed at progress = 1.0f", engine.totalCells, engine.revealedCount)

        for (id in 0 until engine.totalCells) {
            assertTrue("Cell $id must be revealed at completion", engine.isRevealed(id))
        }
    }

    @Test
    fun randomPixelRevealEngine_isProvablyNonDirectional_acrossAllFourQuadrants() {
        val engine = RandomPixelRevealEngine(gridSize = 44, seed = 1337L)
        engine.updateForProgress(0.25f, nowSec = 0.5f)

        var q1 = 0
        var q2 = 0
        var q3 = 0
        var q4 = 0
        for (rank in 0 until engine.revealedCount) {
            val cell = engine.cells[engine.revealOrder[rank]]
            when {
                cell.normX >= 0f && cell.normY >= 0f -> q1++
                cell.normX < 0f && cell.normY >= 0f -> q2++
                cell.normX < 0f && cell.normY < 0f -> q3++
                else -> q4++
            }
        }

        // At 25% progress, every single quadrant of the circular wafer must have active random hits
        val minExpectedPerQuadrant = engine.revealedCount / 8
        assertTrue("Q1 too sparse ($q1 < $minExpectedPerQuadrant)", q1 >= minExpectedPerQuadrant)
        assertTrue("Q2 too sparse ($q2 < $minExpectedPerQuadrant)", q2 >= minExpectedPerQuadrant)
        assertTrue("Q3 too sparse ($q3 < $minExpectedPerQuadrant)", q3 >= minExpectedPerQuadrant)
        assertTrue("Q4 too sparse ($q4 < $minExpectedPerQuadrant)", q4 >= minExpectedPerQuadrant)

        // Verify Pearson correlation between reveal rank and X/Y position is near zero (no L->R or T->B sweep)
        val n = engine.totalCells.toDouble()
        var sumR = 0.0
        var sumX = 0.0
        var sumY = 0.0
        for (rank in 0 until engine.totalCells) {
            val c = engine.cells[engine.revealOrder[rank]]
            sumR += rank
            sumX += c.normX
            sumY += c.normY
        }
        val meanR = sumR / n
        val meanX = sumX / n
        val meanY = sumY / n

        var covRX = 0.0
        var covRY = 0.0
        var varR = 0.0
        var varX = 0.0
        var varY = 0.0
        for (rank in 0 until engine.totalCells) {
            val c = engine.cells[engine.revealOrder[rank]]
            val dr = rank - meanR
            val dx = c.normX - meanX
            val dy = c.normY - meanY
            covRX += dr * dx
            covRY += dr * dy
            varR += dr * dr
            varX += dx * dx
            varY += dy * dy
        }
        val corrX = covRX / sqrt(varR * varX)
        val corrY = covRY / sqrt(varR * varY)

        assertTrue("Reveal order must not sweep horizontally (|corrX|=${abs(corrX)})", abs(corrX) < 0.15)
        assertTrue("Reveal order must not sweep vertically (|corrY|=${abs(corrY)})", abs(corrY) < 0.15)
    }

    @Test
    fun exportProgressController_neverFakesProgressAheadOfRealEncoder() {
        val controller = ExportProgressController()
        controller.updateRealProgress(0.35f, LithographyStatus.SCANNING)

        // Step 120 frames (2 full seconds) without any new encoder progress
        repeat(120) {
            val display = controller.step(1f / 60f, LithographyStatus.SCANNING)
            assertTrue("Display progress ($display) must never exceed real progress (0.35f)", display <= 0.35001f)
        }
        assertEquals(0.35f, controller.displayProgress, 0.001f)

        // If cancelled at 0.35f, progress must stay frozen at 0.35f
        controller.updateRealProgress(0.35f, LithographyStatus.CANCELLED)
        repeat(60) {
            val display = controller.step(1f / 60f, LithographyStatus.CANCELLED)
            assertEquals(0.35f, display, 0.001f)
        }
    }

    @Test
    fun animationStateManager_handlesScanningCompletedCancelledAndErrorTransitions() {
        val manager = AnimationStateManager()
        val reveal = RandomPixelRevealEngine(gridSize = 32, seed = 99L)

        assertTrue(manager.syncExternalState(LithographyStatus.SCANNING, 0.4f))
        var snap = manager.tick(0.016f, reveal.revealedCount, reveal.totalCells)
        assertEquals(LithographyStatus.SCANNING, snap.status)
        assertTrue(snap.beamPower > 0f)
        assertTrue(snap.isActiveLoopNeeded)

        // Transition to COMPLETED -> displayProgress reaches 1.0f and beams power down
        manager.syncExternalState(LithographyStatus.COMPLETED, 1.0f)
        repeat(150) {
            snap = manager.tick(0.016f, reveal.totalCells, reveal.totalCells)
        }
        assertEquals(1.0f, snap.displayProgress, 0.0001f)
        assertEquals(0.0f, snap.beamPower, 0.001f)
        assertEquals(1.0f, snap.completionSweepProgress, 0.001f)
        assertFalse("Completed animation should stop ticking once settled to save battery", snap.isActiveLoopNeeded)

        // Bridge mapping check for Cancel vs Error
        assertEquals(
            LithographyStatus.CANCELLED,
            LithographyExportBridge.mapExportStateToStatus(ExportState.Failed, "Export cancelled by user")
        )
        assertEquals(
            LithographyStatus.ERROR,
            LithographyExportBridge.mapExportStateToStatus(ExportState.Failed, "Encoder codec failure")
        )
    }

    @Test
    fun scanningBeamController_defaultsToSingleBeam_targetsRandomLocationsWithinWafer_andPowersDownOnStop() {
        val reveal = RandomPixelRevealEngine(gridSize = 36, seed = 777L)
        val controller = ScanningBeamController()

        assertEquals("Default scanning controller must emit strictly one beam", 1, controller.beams.size)

        // Advance progress & step single beam rapidly
        val newlyExposed = reveal.updateForProgress(0.30f, nowSec = 0.2f)
        repeat(30) {
            controller.step(
                deltaSec = 0.016f,
                beamPower = 1.0f,
                newlyRevealedCount = newlyExposed,
                revealEngine = reveal
            )
        }

        val beam = controller.beams[0]
        val rSq = beam.currentX * beam.currentX + beam.currentY * beam.currentY
        assertTrue("Single beam escaped wafer boundary (rSq=$rSq)", rSq <= 1.0f)
        assertTrue("Single beam should be active during scanning", beam.intensity > 0.5f)
        assertTrue("Single beam should perform rapid hops", beam.hopCount >= 10)

        // Power down cleanly when stopped
        controller.step(deltaSec = 0.016f, beamPower = 0f, newlyRevealedCount = 0, revealEngine = reveal)
        assertEquals("Single beam intensity must drop to 0 when powered off", 0f, beam.intensity, 0.0001f)
    }

    @Test
    fun lithographySceneGeometry_centersSingleNozzleDirectlyAboveWaferInsideBounds() {
        val geom = LithographySceneGeometry()
        geom.update(1080f, 1200f)

        assertEquals(540f, geom.waferCenterX, 0.5f)
        assertEquals(540f, geom.apertureCenterX, 0.5f)
        assertTrue("Nozzle must sit clearly above wafer top rim", geom.apertureOriginY < geom.waferCenterY - geom.waferRy)
        assertTrue("Wafer chuck must remain inside machine horizontal span", geom.chuckRx < geom.machineWidth * 0.40f)
        assertTrue("Machine must fit inside canvas width", geom.machineLeft >= 0f && geom.machineLeft + geom.machineWidth <= geom.width)
    }
}
