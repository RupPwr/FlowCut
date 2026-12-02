package com.flowcut.app.ui.exportanim

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Production-ready Futuristic Lithography Export Animation Canvas.
 *
 * Orchestrates all 7 modular subsystems at 60 FPS without ever blocking the UI thread
 * or the active video encoding pipeline:
 * 1. [AnimationStateManager] + [ExportProgressController] — real export progress sync (`0.0f..1.0f`)
 * 2. [RandomPixelRevealEngine] — non-linear, multi-quadrant randomized pixel & micro-cluster reveal
 * 3. [WaferSurfaceRenderer] + [WaferPixelCompositor] — 3D isometric circular silicon wafer printing
 * 4. [LithographyMachineRenderer] — 3D optical gantry, titanium wafer chuck, pneumatic tubing, collimator
 * 5. [ScanningBeamController] + [ScanningBeamRenderer] — multi-beam high-speed EUV volumetric cones
 * 6. [GlowAndLightingEffects] — surface bloom, polished silicon reflection, photonic sparks & state halos
 *
 * @param progress Real export progress strictly in `0.0f..1.0f` from Export Pipeline.
 * @param status Current [LithographyStatus] (`SCANNING`, `COMPLETED`, `CANCELLED`, `ERROR`, `IDLE`).
 * @param sourceFrame Edited video preview [Bitmap] to be randomly pixel-printed onto the wafer.
 * @param modifier Layout modifier (recommended aspect ratio ~1:1 or 4:3.6 for cinematic machine framing).
 */
@Composable
fun LithographyExportCanvas(
    progress: Float,
    status: LithographyStatus,
    sourceFrame: Bitmap?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Adaptive density for smooth 60 FPS even on low-RAM Android 11+ devices
    val isLowRamDevice = remember(context) { detectLowRamTier(context) }
    val gridSize = if (isLowRamDevice) {
        RandomPixelRevealEngine.LOW_RAM_GRID_SIZE
    } else {
        RandomPixelRevealEngine.DEFAULT_GRID_SIZE
    }
    val beamCount = if (isLowRamDevice) 2 else 3

    // Modular engine instances (retained across recompositions, zero GC churn per frame)
    val stateManager = remember { AnimationStateManager() }
    val revealEngine = remember(gridSize) { RandomPixelRevealEngine(gridSize = gridSize) }
    val beamController = remember(beamCount) { ScanningBeamController(beamCount = beamCount) }
    val waferCompositor = remember { WaferPixelCompositor(textureSize = WaferPixelCompositor.DEFAULT_TEXTURE_SIZE) }
    val geometry = remember { LithographySceneGeometry() }
    val machineRenderer = remember { LithographyMachineRenderer() }
    val waferRenderer = remember { WaferSurfaceRenderer() }
    val beamRenderer = remember { ScanningBeamRenderer() }
    val lightingEffects = remember { GlowAndLightingEffects() }

    var snapshot by remember { mutableStateOf(LithographyAnimationSnapshot()) }
    var frameInvalidationTick by remember { mutableLongStateOf(0L) }
    var isLifecycleResumed by remember { mutableStateOf(true) }

    val latestProgress by rememberUpdatedState(progress.coerceIn(0f, 1f))
    val latestStatus by rememberUpdatedState(status)

    // Lifecycle awareness: pause 60 FPS frame choreography if activity goes to background
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) isLifecycleResumed = true
            else if (event == Lifecycle.Event.ON_PAUSE) isLifecycleResumed = false
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Release reusable offscreen wafer Bitmap cleanly when leaving ExportScreen
    DisposableEffect(waferCompositor) {
        onDispose {
            waferCompositor.release()
        }
    }

    // Prepare circular edited video pixels off the main thread, then swap atomically on Main thread
    LaunchedEffect(sourceFrame) {
        if (sourceFrame != null && !sourceFrame.isRecycled) {
            val prepared = withContext(Dispatchers.Default) {
                waferCompositor.prepareSourceVideoPixels(sourceFrame)
            }
            if (prepared != null) {
                waferCompositor.applyPreparedVideoPixels(
                    prepared = prepared,
                    revealEngine = revealEngine,
                    nowSec = snapshot.elapsedSec
                )
                frameInvalidationTick++
            }
        }
    }

    // Push external real progress & status transitions immediately into AnimationStateManager
    LaunchedEffect(status, progress) {
        val startedNewSession = stateManager.syncExternalState(status, progress)
        if (startedNewSession) {
            revealEngine.reseed(System.nanoTime())
            beamController.reset()
            lightingEffects.reset()
            waferCompositor.rebuildFullComposite(revealEngine, 0f)
            frameInvalidationTick++
        } else if (status == LithographyStatus.IDLE) {
            stateManager.reset()
            revealEngine.resetRevealState()
            beamController.reset()
            lightingEffects.reset()
            waferCompositor.rebuildFullComposite(revealEngine, 0f)
            frameInvalidationTick++
        }
    }

    // Smooth 60 FPS Choreographer loop driven strictly by real export progress
    LaunchedEffect(isLifecycleResumed, status) {
        if (!isLifecycleResumed) return@LaunchedEffect

        var lastFrameNanos = 0L
        while (isActive) {
            val frameNanos = withFrameNanos { it }
            val dt = if (lastFrameNanos == 0L) {
                1f / 60f
            } else {
                ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            }
            lastFrameNanos = frameNanos

            // Keep state manager synced with latest real export progress every frame
            stateManager.syncExternalState(latestStatus, latestProgress)

            val nextSnap = stateManager.tick(
                deltaSec = dt,
                revealedCells = revealEngine.revealedCount,
                totalCells = revealEngine.totalCells
            )

            val newlyExposed = revealEngine.updateForProgress(
                progress = nextSnap.displayProgress,
                nowSec = nextSnap.elapsedSec
            )

            beamController.step(
                deltaSec = dt,
                beamPower = nextSnap.beamPower,
                newlyRevealedCount = newlyExposed,
                revealEngine = revealEngine
            )

            lightingEffects.step(
                deltaSec = dt,
                beamController = beamController,
                snapshot = nextSnap
            )

            waferCompositor.syncFrame(
                revealEngine = revealEngine,
                nowSec = nextSnap.elapsedSec
            )

            snapshot = nextSnap.copy(
                revealedCells = revealEngine.revealedCount,
                totalCells = revealEngine.totalCells
            )
            frameInvalidationTick++

            if (!nextSnap.isActiveLoopNeeded) {
                break
            }
        }
    }

    val borderBrush = remember(status) {
        when (status) {
            LithographyStatus.SCANNING -> Brush.linearGradient(
                listOf(Color(0xFF5D6BFF).copy(alpha = 0.72f), Color(0xFF2B3146), Color(0xFF839BFF).copy(alpha = 0.52f))
            )
            LithographyStatus.COMPLETED -> Brush.linearGradient(
                listOf(Color(0xFF34D399).copy(alpha = 0.75f), Color(0xFF233834), Color(0xFF38BDF8).copy(alpha = 0.55f))
            )
            LithographyStatus.CANCELLED -> Brush.linearGradient(
                listOf(Color(0xFFF59E0B).copy(alpha = 0.65f), Color(0xFF362E22))
            )
            LithographyStatus.ERROR -> Brush.linearGradient(
                listOf(Color(0xFFFF4D4F).copy(alpha = 0.75f), Color(0xFF3A2226))
            )
            LithographyStatus.IDLE -> Brush.linearGradient(
                listOf(Color(0xFF2B2F3F), Color(0xFF1F222E))
            )
        }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF0A0C12))
            .border(width = 1.2.dp, brush = borderBrush, shape = RoundedCornerShape(20.dp))
    ) {
        // Multi-pass 3D Photolithography Renderer
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Read frameInvalidationTick to guarantee crisp 60 FPS Canvas redraws
            @Suppress("UNUSED_VARIABLE")
            val tick = frameInvalidationTick

            geometry.update(size.width, size.height)

            // Pass 1: Cleanroom industrial chamber + 3D Isometric Wafer Stage Platform
            machineRenderer.drawChamberAndWaferStage(this, geometry, snapshot)

            // Pass 2: Circular Semiconductor Wafer with Live Random-Pixel Video Printing
            waferRenderer.drawWafer(this, geometry, waferCompositor, snapshot)

            // Pass 3: Multi-Beam High-Speed Volumetric EUV Scanning Cones & Die Impact Patches
            beamRenderer.drawBeams(this, geometry, beamController, snapshot)

            // Pass 4: Upper Cantilevered Optical Projection Column & Collimator Turret (true 3D occlusion!)
            machineRenderer.drawUpperOpticalColumn(this, geometry, beamController, snapshot)

            // Pass 5: HDR Surface Bloom, Silicon Light Reflection, Photonic Sparks & State Halos
            lightingEffects.drawLightingAndEffects(this, geometry, beamController, snapshot)
        }

        // Minimal, studio-grade corner status badge (top-left, crisp & unobtrusive)
        val badgeColor = when (status) {
            LithographyStatus.SCANNING -> Color(0xFF7D92FF)
            LithographyStatus.COMPLETED -> Color(0xFF34D399)
            LithographyStatus.CANCELLED -> Color(0xFFF59E0B)
            LithographyStatus.ERROR -> Color(0xFFFF4D4F)
            LithographyStatus.IDLE -> Color(0xFF94A3B8)
        }
        val statusText = when (status) {
            LithographyStatus.SCANNING -> "EUV PRINTING"
            LithographyStatus.COMPLETED -> "WAFER COMPLETE"
            LithographyStatus.CANCELLED -> "SCAN HALTED"
            LithographyStatus.ERROR -> "SYSTEM FAULT"
            LithographyStatus.IDLE -> "STANDBY"
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xB80B0D14))
                .border(0.8.dp, badgeColor.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                .padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(badgeColor.copy(alpha = if (status == LithographyStatus.SCANNING) 0.55f + 0.45f * snapshot.statusPulse else 1f))
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = statusText,
                color = Color(0xFFE6ECFF),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp
            )
        }

        // Clean real-progress readout in bottom-right corner of the lithography chamber
        val realPct = when (status) {
            LithographyStatus.COMPLETED -> 100
            else -> (snapshot.realProgress * 100f).roundToInt().coerceIn(0, 100)
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(12.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xC40B0D14))
                .border(0.8.dp, badgeColor.copy(alpha = 0.42f), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Text(
                text = "$realPct%",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.4.sp
            )
        }
    }
}

private fun detectLowRamTier(context: Context): Boolean {
    return try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        if (am.isLowRamDevice) return true
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalRamGb = memInfo.totalMem / (1024L * 1024L * 1024L)
        totalRamGb in 1L..3L
    } catch (_: Throwable) {
        false
    }
}
