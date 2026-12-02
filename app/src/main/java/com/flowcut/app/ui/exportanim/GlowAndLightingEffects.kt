package com.flowcut.app.ui.exportanim

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Dedicated Glow, Volumetric Surface Reflection, Photonic Micro-Spark Particle Pool,
 * Completion Verification Sweep, and Error/Cancel Industrial Lighting renderer.
 *
 * Zero per-frame heap allocations (uses a fixed-size primitive particle pool).
 */
class GlowAndLightingEffects {

    companion object {
        private const val MAX_SPARKS = 24
    }

    // Fixed-size zero-allocation photonic micro-spark pool
    private val sparkX = FloatArray(MAX_SPARKS)
    private val sparkY = FloatArray(MAX_SPARKS)
    private val sparkVx = FloatArray(MAX_SPARKS)
    private val sparkVy = FloatArray(MAX_SPARKS)
    private val sparkLife = FloatArray(MAX_SPARKS)
    private val sparkMaxLife = FloatArray(MAX_SPARKS)
    private var nextSparkSlot = 0
    private var sparkSeed = 0x5A17C3

    private val waferClipPath = Path()

    fun reset() {
        sparkLife.fill(0f)
        nextSparkSlot = 0
    }

    /**
     * Advances micro-sparks and emits subtle photonic scintillation particles
     * directly from active beam wafer impact points.
     */
    fun step(
        deltaSec: Float,
        beamController: ScanningBeamController,
        snapshot: LithographyAnimationSnapshot
    ) {
        val dt = deltaSec.coerceIn(0f, 0.05f)

        // Advance living sparks
        for (i in 0 until MAX_SPARKS) {
            if (sparkLife[i] > 0f) {
                sparkLife[i] = (sparkLife[i] - dt).coerceAtLeast(0f)
                sparkX[i] += sparkVx[i] * dt
                sparkY[i] += sparkVy[i] * dt
                // Gentle upward drift into the EUV beam column
                sparkVy[i] -= dt * 0.45f
            }
        }

        // Emit fresh micro-sparks on beam impact surges during active scanning
        if (snapshot.status == LithographyStatus.SCANNING && snapshot.beamPower > 0.25f) {
            for (beam in beamController.beams) {
                if (beam.impactSurge > 0.72f) {
                    val emitCount = if (beam.isPrimary) 2 else 1
                    for (k in 0 until emitCount) {
                        spawnSpark(beam.currentX, beam.currentY)
                    }
                }
            }
        }
    }

    private fun nextRandFloat(): Float {
        // Ultra-fast xorshift32 PRNG (zero allocation)
        var x = sparkSeed
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        sparkSeed = x
        return ((x ushr 8) and 0xFFFFFF).toFloat() / 0x1000000.toFloat()
    }

    private fun spawnSpark(nx: Float, ny: Float) {
        val idx = nextSparkSlot
        nextSparkSlot = (nextSparkSlot + 1) % MAX_SPARKS
        val angle = nextRandFloat() * (Math.PI.toFloat() * 2f)
        val speed = 0.14f + nextRandFloat() * 0.34f
        sparkX[idx] = nx
        sparkY[idx] = ny
        sparkVx[idx] = cos(angle) * speed
        sparkVy[idx] = sin(angle) * speed - 0.18f
        val life = 0.20f + nextRandFloat() * 0.26f
        sparkLife[idx] = life
        sparkMaxLife[idx] = life
    }

    /**
     * Draws multi-layered surface glow, wafer light reflection, micro-sparks,
     * completion verification sweep, and cancel/error industrial lighting cues.
     */
    fun drawLightingAndEffects(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        beamController: ScanningBeamController,
        snapshot: LithographyAnimationSnapshot
    ) {
        val cx = geometry.waferCenterX
        val cy = geometry.waferCenterY
        val rx = geometry.waferRx
        val ry = geometry.waferRy
        val waferRect = Rect(cx - rx, cy - ry, cx + rx, cy + ry)
        waferClipPath.reset()
        waferClipPath.addOval(waferRect)

        // 1. Active EUV Surface Bloom & Polished Silicon Light Reflections
        if (snapshot.beamPower > 0.01f) {
            for (beam in beamController.beams) {
                if (beam.intensity <= 0.02f) continue
                val hit = geometry.waferUvToScreen(beam.currentX, beam.currentY)
                val baseRadius = if (beam.isPrimary) rx * 0.42f else rx * 0.22f
                val surgeScale = 1f + beam.impactSurge * 0.22f
                val radius = baseRadius * surgeScale
                val alpha = (if (beam.isPrimary) 0.56f else 0.34f) * beam.intensity

                // Wide ambient violet-blue light spill onto wafer & surrounding metallic stage
                drawScope.drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.00f to Color(0xFFEAF2FF).copy(alpha = min(1f, alpha * 1.15f)),
                            0.22f to Color(0xFF8CA5FF).copy(alpha = alpha * 0.72f),
                            0.55f to Color(0xFF5B6BFF).copy(alpha = alpha * 0.28f),
                            1.00f to Color.Transparent
                        ),
                        center = hit,
                        radius = radius
                    ),
                    radius = radius,
                    center = hit,
                    blendMode = BlendMode.Plus
                )
            }

            // Secondary specular reflection across wafer glass clipped strictly to wafer oval
            val primary = beamController.beams.firstOrNull()
            if (primary != null && primary.intensity > 0.05f) {
                val hit = geometry.waferUvToScreen(primary.currentX, primary.currentY)
                drawScope.clipPath(waferClipPath) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF9FB8FF).copy(alpha = 0.22f * primary.intensity),
                                Color(0xFF6378FF).copy(alpha = 0.08f * primary.intensity),
                                Color.Transparent
                            ),
                            center = hit,
                            radius = rx * 0.78f
                        ),
                        radius = rx * 0.78f,
                        center = hit,
                        blendMode = BlendMode.Plus
                    )
                }
            }
        }

        // 2. Photonic Micro-Sparks rising from freshly exposed pixel clusters
        for (i in 0 until MAX_SPARKS) {
            val life = sparkLife[i]
            if (life <= 0f) continue
            val normLife = (life / sparkMaxLife[i]).coerceIn(0f, 1f)
            val pos = geometry.waferUvToScreen(sparkX[i], sparkY[i])
            val radius = (1.6f + normLife * 2.2f)
            drawScope.drawCircle(
                color = Color(0xFFD6E4FF).copy(alpha = normLife * 0.85f),
                radius = radius,
                center = pos,
                blendMode = BlendMode.Plus
            )
        }

        // 3. Completion Holographic Verification Wave across fully printed wafer
        if (snapshot.status == LithographyStatus.COMPLETED) {
            val sweep = snapshot.completionSweepProgress
            if (sweep in 0.001f..0.999f) {
                drawScope.clipPath(waferClipPath) {
                    val waveX = waferRect.left - rx * 0.35f + (waferRect.width + rx * 0.70f) * sweep
                    val bandHalfW = rx * 0.26f
                    val fade = sin(sweep * Math.PI.toFloat()).coerceIn(0f, 1f)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0.0f to Color.Transparent,
                                0.42f to Color(0xFF34D399).copy(alpha = 0.32f * fade),
                                0.50f to Color(0xFFE6FFF6).copy(alpha = 0.65f * fade),
                                0.58f to Color(0xFF38BDF8).copy(alpha = 0.28f * fade),
                                1.0f to Color.Transparent
                            ),
                            startX = waveX - bandHalfW,
                            endX = waveX + bandHalfW
                        ),
                        topLeft = waferRect.topLeft,
                        size = waferRect.size,
                        blendMode = BlendMode.Plus
                    )
                }
            }

            // Calm museum-grade emerald halo around completed wafer
            drawScope.drawOval(
                color = Color(0xFF34D399).copy(alpha = 0.22f + 0.08f * snapshot.statusPulse),
                topLeft = Offset(waferRect.left - 3f, waferRect.top - 3f),
                size = Size(waferRect.width + 6f, waferRect.height + 6f),
                style = Stroke(width = 3.5f),
                blendMode = BlendMode.Plus
            )
        }

        // 4. Cancelled / Error Industrial Containment Rim & Fault Beacon
        if (snapshot.status == LithographyStatus.CANCELLED || snapshot.status == LithographyStatus.ERROR) {
            val isError = snapshot.status == LithographyStatus.ERROR
            val tint = if (isError) Color(0xFFFF4D4F) else Color(0xFFF59E0B)
            val pulseAlpha = if (isError) (0.28f + 0.34f * snapshot.statusPulse) else (0.24f + 0.16f * snapshot.statusPulse)

            drawScope.clipPath(waferClipPath) {
                drawRect(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.35f to Color.Transparent,
                            0.85f to tint.copy(alpha = pulseAlpha * 0.35f),
                            1.00f to tint.copy(alpha = pulseAlpha * 0.65f)
                        ),
                        center = Offset(cx, cy),
                        radius = rx
                    ),
                    topLeft = waferRect.topLeft,
                    size = waferRect.size
                )
            }
            drawScope.drawOval(
                color = tint.copy(alpha = pulseAlpha),
                topLeft = Offset(waferRect.left - 2f, waferRect.top - 2f),
                size = Size(waferRect.width + 4f, waferRect.height + 4f),
                style = Stroke(width = 2.6f),
                blendMode = BlendMode.Plus
            )
        }
    }
}
