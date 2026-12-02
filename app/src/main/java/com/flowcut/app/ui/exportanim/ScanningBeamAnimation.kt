package com.flowcut.app.ui.exportanim

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Runtime state for a single high-speed EUV scanning beam targeting random wafer locations.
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
        const val TRAIL_CAPACITY = 8
    }
}

/**
 * Pure-Kotlin high-speed multi-beam stepper kinematics controller.
 *
 * Drives 1 massive Primary EUV projection cone (matching the dramatic wide violet beam
 * in the reference lithography scanner) plus 2 ultra-fast Secondary micro-exposure beams
 * darting simultaneously across independent random pixel clusters on the circular wafer.
 */
class ScanningBeamController(
    beamCount: Int = 3
) {
    val beams: Array<ScanningBeamState> = Array(beamCount.coerceIn(1, 4)) { idx ->
        when (idx) {
            0 -> ScanningBeamState(
                index = 0,
                isPrimary = true,
                hopIntervalSec = 0.068f, // ~14.7 rapid industrial reticle jumps/sec
                slewSpeed = 28f
            )
            1 -> ScanningBeamState(
                index = 1,
                isPrimary = false,
                hopIntervalSec = 0.048f, // ~20.8 rapid micro-cluster hits/sec
                slewSpeed = 36f
            )
            else -> ScanningBeamState(
                index = idx,
                isPrimary = false,
                hopIntervalSec = 0.041f + (idx - 2) * 0.009f, // ~24 hits/sec
                slewSpeed = 40f
            )
        }
    }

    fun reset() {
        for (b in beams) b.reset()
    }

    /**
     * Advances all scanning beams by `deltaSec`, locking onto freshly revealed random cells
     * from [revealEngine] across different areas of the wafer simultaneously.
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

            // Decay photonic trail points
            for (t in 0 until ScanningBeamState.TRAIL_CAPACITY) {
                if (b.trailLife[t] > 0f) {
                    b.trailLife[t] = (b.trailLife[t] - dt * 3.8f).coerceAtLeast(0f)
                }
            }

            if (beamPower <= 0.005f) {
                b.intensity = 0f
                b.impactSurge = (b.impactSurge - dt * 5f).coerceAtLeast(0f)
                continue
            }

            // Advance hop cadence; accelerate slightly when real export delivers fresh pixel bursts
            val speedBoost = if (hasProgressBurst) 1.35f else 1.0f
            b.hopTimer += dt * speedBoost

            if (b.hopTimer >= b.hopIntervalSec || (b.hopCount == 0 && beamPower > 0.05f)) {
                b.hopTimer = 0f
                b.hopCount++

                // Pick a distinct random target cell for this beam
                var candidate = revealEngine.pickBeamTargetCell(b.index, b.hopCount)
                // Avoid stacking secondary beam right on top of primary beam if another cell exists
                if (!b.isPrimary && beams.isNotEmpty()) {
                    val primary = beams[0]
                    val dx = candidate.normX - primary.targetX
                    val dy = candidate.normY - primary.targetY
                    if (dx * dx + dy * dy < 0.09f) {
                        candidate = revealEngine.pickBeamTargetCell(b.index + 3, b.hopCount + 5)
                    }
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
            if (rSq > 0.98f * 0.98f) {
                val inv = 0.98f / kotlin.math.sqrt(rSq)
                b.currentX *= inv
                b.currentY *= inv
            }

            b.impactSurge = (b.impactSurge - dt * 6.5f).coerceAtLeast(0f)
            val flicker = 0.88f + 0.12f * sin(b.hopCount * 2.17f + b.hopTimer * 45f)
            b.intensity = (beamPower * flicker).coerceIn(0f, 1f)
        }
    }
}

/**
 * Renders the volumetric EUV/DUV scanning beam cones, laser core filaments,
 * glowing isometric die-exposure impact squares, and rapid photonic trails.
 *
 * Zero per-frame Path allocations (reuses pre-allocated [Path] instances).
 */
class ScanningBeamRenderer {

    private val outerConePath = Path()
    private val mainConePath = Path()
    private val coreConePath = Path()
    private val spotDiamondPath = Path()
    private val innerSpotPath = Path()

    fun drawBeams(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        controller: ScanningBeamController,
        snapshot: LithographyAnimationSnapshot
    ) {
        if (snapshot.beamPower <= 0.005f) return

        // 1. Draw subtle photonic afterimage dots on wafer surface first
        drawImpactTrails(drawScope, geometry, controller, snapshot.beamPower)

        // 2. Draw secondary high-speed micro-beams behind the main volumetric projection cone
        for (i in controller.beams.lastIndex downTo 1) {
            val beam = controller.beams[i]
            if (beam.intensity > 0.02f) {
                drawSingleVolumetricBeam(drawScope, geometry, beam)
            }
        }

        // 3. Draw primary dramatic tapered EUV projection cone on top (signature visual from reference image)
        val primary = controller.beams.firstOrNull()
        if (primary != null && primary.intensity > 0.02f) {
            drawSingleVolumetricBeam(drawScope, geometry, primary)
        }
    }

    private fun drawImpactTrails(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        controller: ScanningBeamController,
        beamPower: Float
    ) {
        for (beam in controller.beams) {
            val spotRadius = if (beam.isPrimary) geometry.waferRx * 0.042f else geometry.waferRx * 0.028f
            for (t in 0 until ScanningBeamState.TRAIL_CAPACITY) {
                val life = beam.trailLife[t]
                if (life <= 0.04f) continue
                val pos = geometry.waferUvToScreen(beam.trailX[t], beam.trailY[t])
                val alpha = (life * life * 0.48f * beamPower).coerceIn(0f, 1f)
                drawScope.drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFFDCE6FF).copy(alpha = alpha),
                            Color(0xFF6B7CFF).copy(alpha = alpha * 0.5f),
                            Color.Transparent
                        ),
                        center = pos,
                        radius = spotRadius * (1.2f + (1f - life) * 0.6f)
                    ),
                    radius = spotRadius * (1.2f + (1f - life) * 0.6f),
                    center = pos,
                    blendMode = BlendMode.Plus
                )
            }
        }
    }

    private fun drawSingleVolumetricBeam(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        beam: ScanningBeamState
    ) {
        val hit = geometry.waferUvToScreen(beam.currentX, beam.currentY)

        // Upper optical aperture origin shifts slightly with target X for authentic lens steering parallax
        val apertureOriginX = geometry.apertureCenterX + beam.currentX * geometry.waferRx * (if (beam.isPrimary) 0.10f else 0.22f)
        val apertureOriginY = geometry.apertureOriginY

        val topHalfW = if (beam.isPrimary) geometry.apertureHalfWidth * 1.02f else geometry.apertureHalfWidth * 0.26f
        val botHalfW = if (beam.isPrimary) geometry.waferRx * 0.052f else geometry.waferRx * 0.024f
        val intensity = beam.intensity

        // A. Wide atmospheric outer scatter sheath
        outerConePath.reset()
        outerConePath.moveTo(apertureOriginX - topHalfW * 1.48f, apertureOriginY)
        outerConePath.lineTo(apertureOriginX + topHalfW * 1.48f, apertureOriginY)
        outerConePath.lineTo(hit.x + botHalfW * 2.4f, hit.y)
        outerConePath.lineTo(hit.x - botHalfW * 2.4f, hit.y)
        outerConePath.close()

        val outerAlpha = (if (beam.isPrimary) 0.24f else 0.14f) * intensity
        drawScope.drawPath(
            path = outerConePath,
            brush = Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFF5D6BFF).copy(alpha = outerAlpha * 0.9f),
                    0.55f to Color(0xFF6F80FF).copy(alpha = outerAlpha * 0.68f),
                    1.0f to Color(0xFF8AA8FF).copy(alpha = outerAlpha * 0.95f)
                ),
                startY = apertureOriginY,
                endY = hit.y
            ),
            blendMode = BlendMode.Plus
        )

        // B. Crisp tapered main EUV volumetric cone (reference image iconic periwinkle-violet cone!)
        mainConePath.reset()
        mainConePath.moveTo(apertureOriginX - topHalfW, apertureOriginY)
        mainConePath.lineTo(apertureOriginX + topHalfW, apertureOriginY)
        mainConePath.lineTo(hit.x + botHalfW, hit.y)
        mainConePath.lineTo(hit.x - botHalfW, hit.y)
        mainConePath.close()

        val mainAlpha = (if (beam.isPrimary) 0.64f else 0.36f) * intensity
        drawScope.drawPath(
            path = mainConePath,
            brush = Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFF7B8BFF).copy(alpha = mainAlpha),
                    0.45f to Color(0xFF7286FF).copy(alpha = mainAlpha * 0.88f),
                    0.85f to Color(0xFF8CA5FF).copy(alpha = mainAlpha * 0.94f),
                    1.0f to Color(0xFFD6E2FF).copy(alpha = min(1f, mainAlpha * 1.25f))
                ),
                startY = apertureOriginY,
                endY = hit.y
            )
        )

        // C. High-energy inner photonic filament core
        coreConePath.reset()
        coreConePath.moveTo(apertureOriginX - topHalfW * 0.36f, apertureOriginY)
        coreConePath.lineTo(apertureOriginX + topHalfW * 0.36f, apertureOriginY)
        coreConePath.lineTo(hit.x + botHalfW * 0.55f, hit.y)
        coreConePath.lineTo(hit.x - botHalfW * 0.55f, hit.y)
        coreConePath.close()

        val coreAlpha = (if (beam.isPrimary) 0.34f else 0.28f) * intensity * (0.85f + 0.15f * beam.impactSurge)
        drawScope.drawPath(
            path = coreConePath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFFB3C4FF).copy(alpha = coreAlpha * 0.65f),
                    Color(0xFFEAF0FF).copy(alpha = coreAlpha)
                ),
                startY = apertureOriginY,
                endY = hit.y
            ),
            blendMode = BlendMode.Plus
        )

        // D. Sharp isometric die-exposure light patch on wafer surface (bright glowing tilted square in reference!)
        val patchRx = if (beam.isPrimary) geometry.waferRx * 0.068f else geometry.waferRx * 0.038f
        val patchRy = patchRx * (geometry.waferRy / geometry.waferRx)
        // Slight isometric tilt matching stage axes
        val angle = 0.24f
        val ca = cos(angle)
        val sa = sin(angle)

        fun buildTiltedQuad(path: Path, rx: Float, ry: Float) {
            path.reset()
            val ux = rx * ca
            val uy = ry * sa
            val vx = -rx * sa * 0.7f
            val vy = ry * ca
            path.moveTo(hit.x - ux - vx, hit.y - uy - vy)
            path.lineTo(hit.x + ux - vx, hit.y + uy - vy)
            path.lineTo(hit.x + ux + vx, hit.y + uy + vy)
            path.lineTo(hit.x - ux + vx, hit.y - uy + vy)
            path.close()
        }

        buildTiltedQuad(spotDiamondPath, patchRx * 1.15f, patchRy * 1.15f)
        drawScope.drawPath(
            path = spotDiamondPath,
            color = Color(0xFFB5C8FF).copy(alpha = (0.72f * intensity).coerceIn(0f, 1f)),
            blendMode = BlendMode.Plus
        )

        buildTiltedQuad(innerSpotPath, patchRx * 0.78f, patchRy * 0.78f)
        drawScope.drawPath(
            path = innerSpotPath,
            color = Color(0xFFF3F6FF).copy(alpha = (0.95f * intensity).coerceIn(0f, 1f))
        )
    }
}

/**
 * Shared 3D isometric scene coordinate projection so Machine, Wafer, Beams, and Lighting
 * align with sub-pixel geometric precision across every phone screen aspect ratio.
 */
class LithographySceneGeometry {
    var width: Float = 1f
        private set
    var height: Float = 1f
        private set

    // Circular silicon wafer projected into 3/4 isometric ellipse
    var waferCenterX: Float = 0f
        private set
    var waferCenterY: Float = 0f
        private set
    var waferRx: Float = 1f
        private set
    var waferRy: Float = 1f
        private set

    // Optical projection aperture origin (top-center lens throat where beam emerges)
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

        // Position circular wafer in lower-center of stage matching the reference framing
        waferCenterX = width * 0.53f
        waferCenterY = height * 0.645f
        waferRx = min(width * 0.305f, height * 0.37f)
        waferRy = waferRx * 0.56f // 3/4 isometric foreshortening ratio

        // Upper optical lens aperture slightly left-of-center above wafer (matches beam angle in photo)
        apertureCenterX = width * 0.475f
        apertureOriginY = height * 0.02f
        apertureHalfWidth = waferRx * 0.34f
    }

    /** Projects wafer-local unit-circle coordinates `nx, ny in [-1..1]` onto 2D Canvas screen space. */
    fun waferUvToScreen(nx: Float, ny: Float): Offset {
        return Offset(
            x = waferCenterX + nx * waferRx,
            y = waferCenterY + ny * waferRy
        )
    }
}
