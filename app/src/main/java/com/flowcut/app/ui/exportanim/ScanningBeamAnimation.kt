package com.flowcut.app.ui.exportanim

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Runtime state for the single high-speed scanning beam targeting random pixel
 * and pixel-cluster locations across the silicon wafer.
 */
class ScanningBeamState(
    val index: Int,
    val isPrimary: Boolean,
    val hopIntervalSec: Float,
    val slewSpeed: Float
) {
    /** Current normalized wafer UV coordinate inside unit circle `[-1f, 1f]`. */
    var currentX: Float = 0f
    var currentY: Float = 0f

    /** Active target normalized wafer UV coordinate inside unit circle `[-1f, 1f]`. */
    var targetX: Float = 0f
    var targetY: Float = 0f

    /** Intensity `[0f, 1f]` modulated by active beam power + arrival impact surge. */
    var intensity: Float = 0f

    /** Impact flash surge `[0f, 1f]` when beam snaps onto a fresh pixel cluster. */
    var impactSurge: Float = 0f

    internal var hopTimer: Float = 0f
    internal var hopCount: Int = 0

    /** Fixed-size ring buffer of recent impact coordinates for subtle photonic trail decay. */
    val trailX = FloatArray(TRAIL_CAPACITY)
    val trailY = FloatArray(TRAIL_CAPACITY)
    val trailLife = FloatArray(TRAIL_CAPACITY)
    var trailHead: Int = 0

    fun reset() {
        currentX = 0f
        currentY = 0f
        targetX = 0f
        targetY = 0f
        intensity = 0f
        impactSurge = 0f
        hopTimer = 0f
        hopCount = 0
        trailLife.fill(0f)
        trailHead = 0
    }

    fun recordImpact(nx: Float, ny: Float) {
        trailX[trailHead] = nx
        trailY[trailHead] = ny
        trailLife[trailHead] = 1f
        trailHead = (trailHead + 1) % TRAIL_CAPACITY
    }

    companion object {
        const val TRAIL_CAPACITY = 10
    }
}

/**
 * Pure-Kotlin high-speed single-beam stepper kinematics controller.
 *
 * Drives strictly ONE ultra-fast scanning beam emitted from the machine's central
 * projection nozzle, snapping dynamically across random pixel and pixel-cluster
 * locations across the entire circular silicon wafer.
 */
class ScanningBeamController(
    beamCount: Int = 1
) {
    val beams: Array<ScanningBeamState> = Array(beamCount.coerceIn(1, 3)) { idx ->
        when (idx) {
            0 -> ScanningBeamState(
                index = 0,
                isPrimary = true,
                hopIntervalSec = 0.036f, // ~27.8 rapid random cluster strikes/sec
                slewSpeed = 54f
            )
            else -> ScanningBeamState(
                index = idx,
                isPrimary = false,
                hopIntervalSec = 0.044f + (idx - 1) * 0.008f,
                slewSpeed = 42f
            )
        }
    }

    fun reset() {
        for (b in beams) b.reset()
    }

    /**
     * Advances the scanning beam by `deltaSec`, locking rapidly onto random freshly
     * revealed or frontier pixel clusters from [revealEngine] while maintaining wide
     * dynamic spatial jumps across the wafer.
     */
    fun step(
        deltaSec: Float,
        beamPower: Float,
        newlyRevealedCount: Int,
        revealEngine: RandomPixelRevealEngine
    ) {
        val dt = deltaSec.coerceIn(0f, 0.05f)
        val hasProgressBurst = newlyRevealedCount > 0

        for (i in beams.indices) {
            val b = beams[i]

            // Decay photonic afterglow trail points cleanly
            for (t in 0 until ScanningBeamState.TRAIL_CAPACITY) {
                if (b.trailLife[t] > 0f) {
                    b.trailLife[t] = (b.trailLife[t] - dt * 4.4f).coerceAtLeast(0f)
                }
            }

            if (beamPower <= 0.005f) {
                b.intensity = 0f
                b.impactSurge = (b.impactSurge - dt * 5f).coerceAtLeast(0f)
                continue
            }

            // Advance hop cadence; accelerate slightly when real export delivers fresh pixel bursts
            val speedBoost = if (hasProgressBurst) 1.32f else 1.0f
            b.hopTimer += dt * speedBoost

            if (b.hopTimer >= b.hopIntervalSec || (b.hopCount == 0 && beamPower > 0.05f)) {
                b.hopTimer = 0f
                b.hopCount++

                // Pick a spatially dynamic random target cell across the wafer
                var candidate = revealEngine.pickBeamTargetCell(b.index, b.hopCount)
                var bestCandidate = candidate
                var bestDistSq = distSq(candidate.normX, candidate.normY, b.targetX, b.targetY)

                if (bestDistSq < 0.14f) {
                    for (attempt in 1..4) {
                        val alt = revealEngine.pickBeamTargetCell(b.index + attempt * 2, b.hopCount + attempt * 5)
                        val dSq = distSq(alt.normX, alt.normY, b.targetX, b.targetY)
                        if (dSq > bestDistSq) {
                            bestDistSq = dSq
                            bestCandidate = alt
                            if (dSq >= 0.24f) break
                        }
                    }
                    candidate = bestCandidate
                }

                b.targetX = candidate.normX
                b.targetY = candidate.normY
                b.impactSurge = 1f
                b.recordImpact(candidate.normX, candidate.normY)
            }

            // Ultra-snappy damped exponential slew to target pixel cluster
            val alpha = min(1f, 1f - kotlin.math.exp((-b.slewSpeed * dt).toDouble()).toFloat())
            b.currentX += (b.targetX - b.currentX) * alpha
            b.currentY += (b.targetY - b.currentY) * alpha

            // Clamp strictly inside circular wafer boundary
            val rSq = b.currentX * b.currentX + b.currentY * b.currentY
            if (rSq > 0.96f * 0.96f) {
                val inv = 0.96f / sqrt(rSq)
                b.currentX *= inv
                b.currentY *= inv
            }

            b.impactSurge = (b.impactSurge - dt * 7.2f).coerceAtLeast(0f)
            val flicker = 0.90f + 0.10f * sin(b.hopCount * 2.31f + b.hopTimer * 52f)
            b.intensity = (beamPower * flicker).coerceIn(0f, 1f)
        }
    }

    private fun distSq(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return dx * dx + dy * dy
    }
}

/**
 * Renders strictly ONE focused scanning beam emitted directly from the Central Scanning Unit's
 * aperture nozzle onto the active random pixel cluster on the silicon wafer, accompanied by
 * subtle realistic volumetric glow, plasma impact flash, and decaying pixel-exposure trails.
 *
 * Zero per-frame Path allocations.
 */
class ScanningBeamRenderer {

    private val outerConePath = Path()
    private val mainConePath = Path()
    private val spotDiamondPath = Path()
    private val innerSpotPath = Path()

    fun drawBeams(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        controller: ScanningBeamController,
        snapshot: LithographyAnimationSnapshot
    ) {
        if (snapshot.beamPower <= 0.005f) return

        // Strictly draw ONLY the single primary scanning beam from the central unit
        val primary = controller.beams.firstOrNull() ?: return

        // 1. Subtle decaying photonic afterglow on recently printed random clusters
        drawImpactTrails(drawScope, geometry, primary, snapshot.beamPower)

        // 2. Single focused optical beam from exact central nozzle aperture to active target cluster
        if (primary.intensity > 0.02f) {
            drawSingleCentralBeam(drawScope, geometry, primary)
        }
    }

    private fun drawImpactTrails(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        beam: ScanningBeamState,
        beamPower: Float
    ) {
        val spotRadius = geometry.waferRx * 0.044f
        for (t in 0 until ScanningBeamState.TRAIL_CAPACITY) {
            val life = beam.trailLife[t]
            if (life <= 0.04f) continue
            val pos = geometry.waferUvToScreen(beam.trailX[t], beam.trailY[t])
            val alpha = (life * life * 0.44f * beamPower).coerceIn(0f, 1f)
            val r = spotRadius * (1.0f + (1f - life) * 0.45f)
            drawScope.drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFDCEFFF).copy(alpha = alpha),
                        Color(0xFF3E9BFF).copy(alpha = alpha * 0.46f),
                        Color.Transparent
                    ),
                    center = pos,
                    radius = r
                ),
                radius = r,
                center = pos,
                blendMode = BlendMode.Plus
            )
        }
    }

    private fun drawSingleCentralBeam(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        beam: ScanningBeamState
    ) {
        val hit = geometry.waferUvToScreen(beam.currentX, beam.currentY)

        // Exact fixed center origin at the Central Scanning Unit emitter nozzle
        val originX = geometry.apertureCenterX
        val originY = geometry.apertureOriginY

        val dx = hit.x - originX
        val dy = hit.y - originY
        val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
        val perpX = -dy / len
        val perpY = dx / len

        val intensity = beam.intensity
        val surge = 0.85f + 0.15f * beam.impactSurge

        // A. Subtle outer atmospheric volumetric glow sheath around the single beam
        val outerTopHalfW = geometry.apertureHalfWidth * 1.15f
        val outerBotHalfW = geometry.waferRx * 0.055f
        outerConePath.reset()
        outerConePath.moveTo(originX + perpX * outerTopHalfW, originY + perpY * outerTopHalfW)
        outerConePath.lineTo(hit.x + perpX * outerBotHalfW, hit.y + perpY * outerBotHalfW)
        outerConePath.lineTo(hit.x - perpX * outerBotHalfW, hit.y - perpY * outerBotHalfW)
        outerConePath.lineTo(originX - perpX * outerTopHalfW, originY - perpY * outerTopHalfW)
        outerConePath.close()

        val outerAlpha = 0.16f * intensity * surge
        drawScope.drawPath(
            path = outerConePath,
            brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFF4BA8FF).copy(alpha = outerAlpha * 1.15f),
                    0.50f to Color(0xFF3A8FFF).copy(alpha = outerAlpha * 0.72f),
                    1.0f to Color(0xFF7BC8FF).copy(alpha = outerAlpha * 1.25f)
                ),
                start = Offset(originX, originY),
                end = hit
            ),
            blendMode = BlendMode.Plus
        )

        // B. Focused optical beam body emerging cleanly from nozzle aperture
        val mainTopHalfW = geometry.apertureHalfWidth * 0.52f
        val mainBotHalfW = geometry.waferRx * 0.024f
        mainConePath.reset()
        mainConePath.moveTo(originX + perpX * mainTopHalfW, originY + perpY * mainTopHalfW)
        mainConePath.lineTo(hit.x + perpX * mainBotHalfW, hit.y + perpY * mainBotHalfW)
        mainConePath.lineTo(hit.x - perpX * mainBotHalfW, hit.y - perpY * mainBotHalfW)
        mainConePath.lineTo(originX - perpX * mainTopHalfW, originY - perpY * mainTopHalfW)
        mainConePath.close()

        val mainAlpha = 0.44f * intensity * surge
        drawScope.drawPath(
            path = mainConePath,
            brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFF7CC4FF).copy(alpha = mainAlpha),
                    0.48f to Color(0xFF4CA4FF).copy(alpha = mainAlpha * 0.85f),
                    1.0f to Color(0xFFD4EEFF).copy(alpha = min(1f, mainAlpha * 1.35f))
                ),
                start = Offset(originX, originY),
                end = hit
            ),
            blendMode = BlendMode.Plus
        )

        // C. Razor-sharp high-energy core filament connecting nozzle tip to active pixel cluster
        val coreStroke = (geometry.machineWidth * 0.0046f).coerceIn(1.5f, 3.8f)
        drawScope.drawLine(
            brush = Brush.linearGradient(
                colors = listOf(
                    Color(0xFFEAF7FF).copy(alpha = 0.90f * intensity),
                    Color(0xFFB5E0FF).copy(alpha = 0.86f * intensity),
                    Color(0xFFFFFFFF).copy(alpha = 0.98f * intensity)
                ),
                start = Offset(originX, originY),
                end = hit
            ),
            start = Offset(originX, originY),
            end = hit,
            strokeWidth = coreStroke,
            cap = StrokeCap.Round
        )

        // D. Subtle nozzle aperture emission bloom right at the central emitter exit
        val nozzleGlowR = geometry.apertureHalfWidth * 2.4f
        drawScope.drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFFB8E2FF).copy(alpha = 0.48f * intensity),
                    Color(0xFF3E9BFF).copy(alpha = 0.16f * intensity),
                    Color.Transparent
                ),
                center = Offset(originX, originY),
                radius = nozzleGlowR
            ),
            radius = nozzleGlowR,
            center = Offset(originX, originY),
            blendMode = BlendMode.Plus
        )

        // E. Sharp perspective die-exposure impact patch on the wafer surface
        val patchRx = geometry.waferRx * (0.044f + 0.012f * beam.impactSurge)
        val patchRy = patchRx * (geometry.waferRy / geometry.waferRx)
        val angle = 0.14f
        val ca = cos(angle)
        val sa = sin(angle)

        fun buildImpactQuad(path: Path, rx: Float, ry: Float) {
            path.reset()
            val ux = rx * ca
            val uy = ry * sa
            val vx = -rx * sa * 0.65f
            val vy = ry * ca
            path.moveTo(hit.x - ux - vx, hit.y - uy - vy)
            path.lineTo(hit.x + ux - vx, hit.y + uy - vy)
            path.lineTo(hit.x + ux + vx, hit.y + uy + vy)
            path.lineTo(hit.x - ux + vx, hit.y - uy + vy)
            path.close()
        }

        buildImpactQuad(spotDiamondPath, patchRx * 1.25f, patchRy * 1.25f)
        drawScope.drawPath(
            path = spotDiamondPath,
            color = Color(0xFF7CC8FF).copy(alpha = (0.68f * intensity).coerceIn(0f, 1f)),
            blendMode = BlendMode.Plus
        )

        buildImpactQuad(innerSpotPath, patchRx * 0.72f, patchRy * 0.72f)
        drawScope.drawPath(
            path = innerSpotPath,
            color = Color(0xFFF5FAFF).copy(alpha = (0.96f * intensity).coerceIn(0f, 1f))
        )
    }
}

/**
 * Shared 3D industrial scene coordinate projection so the complete grounded Machine Body,
 * Base Platform, Wafer Stage & Clamps, Circular Silicon Wafer, Central Scanning Unit,
 * Single Scanning Beam, and Lighting align with sub-pixel geometric precision across every
 * screen width and aspect ratio.
 */
class LithographySceneGeometry {
    var width: Float = 1f
        private set
    var height: Float = 1f
        private set

    // Complete grounded machine chassis bounding frame inside the full-width canvas
    var machineLeft: Float = 0f
        private set
    var machineTop: Float = 0f
        private set
    var machineWidth: Float = 1f
        private set
    var machineHeight: Float = 1f
        private set

    // Circular silicon wafer projected into 3/4 perspective ellipse seated on the electrostatic chuck
    var waferCenterX: Float = 0f
        private set
    var waferCenterY: Float = 0f
        private set
    var waferRx: Float = 1f
        private set
    var waferRy: Float = 1f
        private set

    // Wafer chuck outer radius (surrounding the wafer and supporting the 4 holder clamps)
    var chuckRx: Float = 1f
        private set
    var chuckRy: Float = 1f
        private set

    // Central Scanning Unit single emitter nozzle coordinates (dead-center above wafer)
    var apertureCenterX: Float = 0f
        private set
    var apertureOriginY: Float = 0f
        private set
    var apertureHalfWidth: Float = 1f
        private set

    fun update(canvasWidth: Float, canvasHeight: Float) {
        if (abs(canvasWidth - width) < 0.5f && abs(canvasHeight - height) < 0.5f) return
        width = canvasWidth.coerceAtLeast(1f)
        height = canvasHeight.coerceAtLeast(1f)

        // Reserve clean bottom zone (~15% height) for unboxed percentage counter so nothing overlaps
        val stageH = height * 0.85f
        machineWidth = min(width * 0.92f, stageH * 1.14f)
        machineHeight = machineWidth * 0.84f
        machineLeft = (width - machineWidth) * 0.5f
        machineTop = ((stageH - machineHeight) * 0.52f).coerceAtLeast(height * 0.025f)

        val cx = width * 0.5f

        // Circular silicon wafer seated squarely on the machined wafer chuck platform
        waferCenterX = cx
        waferCenterY = machineTop + machineHeight * 0.665f
        waferRx = machineWidth * 0.258f
        waferRy = waferRx * 0.45f

        chuckRx = waferRx * 1.15f
        chuckRy = waferRy * 1.15f

        // Single Central Scanning Unit emitter nozzle directly above wafer center
        apertureCenterX = cx
        apertureOriginY = machineTop + machineHeight * 0.370f
        apertureHalfWidth = machineWidth * 0.024f
    }

    /** Projects wafer-local unit-circle coordinates `nx, ny in [-1..1]` onto 2D Canvas screen space. */
    fun waferUvToScreen(nx: Float, ny: Float): Offset {
        return Offset(
            x = waferCenterX + nx * waferRx,
            y = waferCenterY + ny * waferRy
        )
    }
}
