package com.flowcut.app.ui.exportanim

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/**
 * Renders the 3D futuristic industrial Photolithography Machine based on the ASML-style
 * semiconductor wafer scanner reference:
 *
 * - Pass 1 ([drawChamberAndWaferStage]): Drawn BEHIND the wafer and volumetric EUV beams.
 *   Includes deep cleanroom chamber backdrop, left background gantry wall, 3/4 isometric
 *   brushed-titanium wafer chuck platform with extruded vertical walls, 4 recessed black
 *   vacuum-chuck leveling pucks, graphite wafer alignment clamps, micro-sensor wires, and
 *   the iconic curved cyan-blue pneumatic micro-tube with white coupler fittings.
 *
 * - Pass 2 ([drawUpperOpticalColumn]): Drawn IN FRONT of the upper beam origin for genuine
 *   3D occlusion & depth. Includes the cantilevered multi-bevel optical projection lens head
 *   with curved beam aperture throat illuminated dynamically by EUV beam bounce, cast under-
 *   housing shadows, and the top-left cylindrical optical collimator/mirror turret.
 *
 * Zero per-frame Path allocations.
 */
class LithographyMachineRenderer {

    private val stageTopPath = Path()
    private val stageFrontLeftPath = Path()
    private val stageFrontRightPath = Path()
    private val leftClampPath = Path()
    private val rightClampPath = Path()
    private val tubePath = Path()
    private val wire1Path = Path()
    private val wire2Path = Path()

    private val leftGantryPath = Path()
    private val rightOpticsMainPath = Path()
    private val rightOpticsUnderPath = Path()
    private val rightOpticsLeftFacePath = Path()
    private val leftOpticsWingPath = Path()
    private val beamThroatGlowPath = Path()
    private val collimatorBeamPath = Path()

    /**
     * Pass 1: Cleanroom industrial chamber + 3D isometric Wafer Chuck Stage Platform.
     */
    fun drawChamberAndWaferStage(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        snapshot: LithographyAnimationSnapshot
    ) {
        val w = geometry.width
        val h = geometry.height

        // 1. Cleanroom dark metallic vacuum chamber backdrop
        drawScope.drawRect(
            brush = Brush.verticalGradient(
                colorStops = arrayOf(
                    0.00f to Color(0xFF0A0C12),
                    0.42f to Color(0xFF141822),
                    0.75f to Color(0xFF0E1118),
                    1.00f to Color(0xFF08090E)
                )
            ),
            size = Size(w, h)
        )

        // Subtle left chamber wall metallic sheen & cleanroom deck reflection (matches bright left floor plane in reference)
        leftGantryPath.reset()
        leftGantryPath.moveTo(0f, h * 0.45f)
        leftGantryPath.lineTo(w * 0.44f, h * 0.41f)
        leftGantryPath.lineTo(w * 0.14f, h * 0.78f)
        leftGantryPath.lineTo(0f, h * 0.74f)
        leftGantryPath.close()
        drawScope.drawPath(
            path = leftGantryPath,
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF282D39), Color(0xFF474E5E), Color(0xFF1D202A)),
                start = Offset(0f, h * 0.45f),
                end = Offset(w * 0.35f, h * 0.76f)
            )
        )

        // Dark mechanical rail recess under front-left of stage
        drawScope.drawLine(
            color = Color(0xFF06070B),
            start = Offset(0f, h * 0.86f),
            end = Offset(w * 0.28f, h * 0.62f),
            strokeWidth = h * 0.045f
        )

        // 2. Heavy 3/4 Isometric Precision Wafer Chuck / Stage Platform
        val cx = geometry.waferCenterX
        val cy = geometry.waferCenterY
        val rx = geometry.waferRx
        val ry = geometry.waferRy

        // Isometric deck polygon corners (tilted slightly to match reference camera angle)
        val pTopLeft = Offset(cx - rx * 1.48f, cy - ry * 0.36f)
        val pTopBack = Offset(cx - rx * 0.34f, cy - ry * 1.62f)
        val pTopRight = Offset(cx + rx * 1.62f, cy - ry * 0.56f)
        val pTopFront = Offset(cx + rx * 0.56f, cy + ry * 1.54f)

        val stageDepthY = ry * 0.52f

        // Drop shadow under floating precision stage
        stageFrontLeftPath.reset()
        stageFrontLeftPath.moveTo(pTopLeft.x - rx * 0.06f, pTopLeft.y + stageDepthY * 0.85f)
        stageFrontLeftPath.lineTo(pTopFront.x, pTopFront.y + stageDepthY * 1.25f)
        stageFrontLeftPath.lineTo(pTopRight.x + rx * 0.05f, pTopRight.y + stageDepthY * 1.15f)
        stageFrontLeftPath.lineTo(pTopRight.x, pTopRight.y + stageDepthY * 0.35f)
        stageFrontLeftPath.close()
        drawScope.drawPath(
            path = stageFrontLeftPath,
            color = Color(0xAA030407)
        )

        // Extruded front-left metallic wall of stage
        stageFrontLeftPath.reset()
        stageFrontLeftPath.moveTo(pTopLeft.x, pTopLeft.y)
        stageFrontLeftPath.lineTo(pTopFront.x, pTopFront.y)
        stageFrontLeftPath.lineTo(pTopFront.x, pTopFront.y + stageDepthY)
        stageFrontLeftPath.lineTo(pTopLeft.x, pTopLeft.y + stageDepthY)
        stageFrontLeftPath.close()
        drawScope.drawPath(
            path = stageFrontLeftPath,
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF6B7282), Color(0xFF474D5C), Color(0xFF333845)),
                startY = pTopLeft.y,
                endY = pTopFront.y + stageDepthY
            )
        )

        // Extruded front-right shaded metallic wall of stage
        stageFrontRightPath.reset()
        stageFrontRightPath.moveTo(pTopFront.x, pTopFront.y)
        stageFrontRightPath.lineTo(pTopRight.x, pTopRight.y)
        stageFrontRightPath.lineTo(pTopRight.x, pTopRight.y + stageDepthY)
        stageFrontRightPath.lineTo(pTopFront.x, pTopFront.y + stageDepthY)
        stageFrontRightPath.close()
        drawScope.drawPath(
            path = stageFrontRightPath,
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF434957), Color(0xFF282C36), Color(0xFF1A1D25)),
                startY = pTopRight.y,
                endY = pTopFront.y + stageDepthY
            )
        )

        // Top machined brushed-titanium/ceramic stage deck
        stageTopPath.reset()
        stageTopPath.moveTo(pTopLeft.x, pTopLeft.y)
        stageTopPath.lineTo(pTopBack.x, pTopBack.y)
        stageTopPath.lineTo(pTopRight.x, pTopRight.y)
        stageTopPath.lineTo(pTopFront.x, pTopFront.y)
        stageTopPath.close()
        drawScope.drawPath(
            path = stageTopPath,
            brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.00f to Color(0xFF8B93A4),
                    0.35f to Color(0xFF777F90),
                    0.70f to Color(0xFF596070),
                    1.00f to Color(0xFF3D4351)
                ),
                start = pTopLeft,
                end = pTopRight
            )
        )

        // Crisp machined top bevel highlight along stage perimeter
        drawScope.drawPath(
            path = stageTopPath,
            color = Color(0x55E2E8F0),
            style = Stroke(width = 1.4f)
        )

        // Subtle recessed inner stage groove line along front-left edge
        drawScope.drawLine(
            color = Color(0x4410131A),
            start = Offset(pTopLeft.x + (pTopFront.x - pTopLeft.x) * 0.04f, pTopLeft.y + stageDepthY * 0.45f),
            end = Offset(pTopFront.x - (pTopFront.x - pTopLeft.x) * 0.04f, pTopFront.y + stageDepthY * 0.45f),
            strokeWidth = 1.2f
        )

        // 3. Four matte-black precision vacuum-chuck corner bolts (iconic detail from reference image!)
        val boltRx = rx * 0.105f
        val boltRy = ry * 0.095f
        val bolts = arrayOf(
            Offset(cx - rx * 1.16f, cy + ry * 0.04f),
            Offset(cx + rx * 0.44f, cy + ry * 1.18f),
            Offset(cx + rx * 1.18f, cy - ry * 0.42f),
            Offset(cx - rx * 0.34f, cy - ry * 1.18f)
        )
        for (b in bolts) {
            drawScope.drawOval(
                color = Color(0xFF0E1015),
                topLeft = Offset(b.x - boltRx, b.y - boltRy),
                size = Size(boltRx * 2f, boltRy * 2f)
            )
            drawScope.drawOval(
                color = Color(0x33FFFFFF),
                topLeft = Offset(b.x - boltRx, b.y - boltRy),
                size = Size(boltRx * 2f, boltRy * 2f),
                style = Stroke(width = 0.9f)
            )
        }

        // 4. Dark graphite wafer alignment clamp brackets (left-rear & right-front of circular wafer)
        leftClampPath.reset()
        leftClampPath.moveTo(cx - rx * 1.14f, cy - ry * 0.46f)
        leftClampPath.lineTo(cx - rx * 0.80f, cy - ry * 0.82f)
        leftClampPath.lineTo(cx - rx * 0.56f, cy - ry * 0.62f)
        leftClampPath.lineTo(cx - rx * 0.92f, cy - ry * 0.24f)
        leftClampPath.close()
        drawScope.drawPath(path = leftClampPath, color = Color(0xFF282B33))

        rightClampPath.reset()
        rightClampPath.moveTo(cx + rx * 0.86f, cy - ry * 0.12f)
        rightClampPath.lineTo(cx + rx * 1.24f, cy + ry * 0.06f)
        rightClampPath.lineTo(cx + rx * 0.84f, cy + ry * 0.68f)
        rightClampPath.lineTo(cx + rx * 0.50f, cy + ry * 0.46f)
        rightClampPath.close()
        drawScope.drawPath(path = rightClampPath, color = Color(0xFF1F2229))
        drawScope.drawPath(path = rightClampPath, color = Color(0x28FFFFFF), style = Stroke(width = 1f))

        // 5. Left-side Cyan-Blue Pneumatic/Coolant Micro-Tubing + Dual Black Sensor Wires (reference signature detail!)
        val tubeStart = Offset(cx - rx * 1.06f, cy - ry * 0.04f)
        val tubeCtrl = Offset(cx - rx * 1.26f, cy + ry * 0.42f)
        val tubeEnd = Offset(cx - rx * 0.72f, cy + ry * 0.66f)
        val couplerEnd = Offset(cx - rx * 0.42f, cy + ry * 0.82f)

        // Subtle shadow beneath tubing
        tubePath.reset()
        tubePath.moveTo(tubeStart.x, tubeStart.y + 3f)
        tubePath.quadraticTo(tubeCtrl.x, tubeCtrl.y + 3f, tubeEnd.x, tubeEnd.y + 3f)
        drawScope.drawPath(
            path = tubePath,
            color = Color(0x44000000),
            style = Stroke(width = rx * 0.042f, cap = StrokeCap.Round)
        )

        // Curved cyan-blue coolant micro-tube
        tubePath.reset()
        tubePath.moveTo(tubeStart.x, tubeStart.y)
        tubePath.quadraticTo(tubeCtrl.x, tubeCtrl.y, tubeEnd.x, tubeEnd.y)
        drawScope.drawPath(
            path = tubePath,
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF4DA6E8), Color(0xFF69C3FF), Color(0xFF3E8ED0)),
                start = tubeStart,
                end = tubeEnd
            ),
            style = Stroke(width = rx * 0.036f, cap = StrokeCap.Round)
        )

        // White ceramic coupler manifold + collar rings
        drawScope.drawLine(
            color = Color(0xFFDDE3EC),
            start = tubeEnd,
            end = couplerEnd,
            strokeWidth = rx * 0.046f,
            cap = StrokeCap.Round
        )
        drawScope.drawCircle(
            color = Color(0xFFEAF0F7),
            radius = rx * 0.044f,
            center = couplerEnd
        )
        drawScope.drawCircle(
            color = Color(0xFF94A3B8),
            radius = rx * 0.020f,
            center = couplerEnd
        )
        // Black ferrule collar joining cyan tube to white coupler
        drawScope.drawCircle(
            color = Color(0xFF151820),
            radius = rx * 0.022f,
            center = tubeEnd
        )

        // Dual fine black micro-sensor leads connecting chuck rim to coupler
        val sensorPad = Offset(cx - rx * 0.90f, cy + ry * 0.06f)
        wire1Path.reset()
        wire1Path.moveTo(sensorPad.x, sensorPad.y)
        wire1Path.quadraticTo(cx - rx * 0.96f, cy + ry * 0.42f, tubeEnd.x + rx * 0.06f, tubeEnd.y + ry * 0.02f)
        drawScope.drawPath(
            path = wire1Path,
            color = Color(0xFF1B1F27),
            style = Stroke(width = 1.4f, cap = StrokeCap.Round)
        )
        wire2Path.reset()
        wire2Path.moveTo(sensorPad.x + rx * 0.05f, sensorPad.y + ry * 0.04f)
        wire2Path.quadraticTo(cx - rx * 0.86f, cy + ry * 0.44f, tubeEnd.x + rx * 0.14f, tubeEnd.y + ry * 0.07f)
        drawScope.drawPath(
            path = wire2Path,
            color = Color(0xFF1B1F27),
            style = Stroke(width = 1.3f, cap = StrokeCap.Round)
        )

        // 6. Subtle industrial status indicator LED bar embedded on front-left stage face
        val ledColor = when (snapshot.status) {
            LithographyStatus.SCANNING -> Color(0xFF6B8AFF)
            LithographyStatus.COMPLETED -> Color(0xFF34D399)
            LithographyStatus.CANCELLED -> Color(0xFFF59E0B)
            LithographyStatus.ERROR -> Color(0xFFFF4D4F)
            LithographyStatus.IDLE -> Color(0xFF64748B)
        }
        val ledStart = Offset(
            pTopLeft.x + (pTopFront.x - pTopLeft.x) * 0.66f,
            pTopLeft.y + (pTopFront.y - pTopLeft.y) * 0.66f + stageDepthY * 0.48f
        )
        val ledEnd = Offset(
            pTopLeft.x + (pTopFront.x - pTopLeft.x) * 0.86f,
            pTopLeft.y + (pTopFront.y - pTopLeft.y) * 0.86f + stageDepthY * 0.48f
        )
        val ledAlpha = if (snapshot.status == LithographyStatus.IDLE) 0.35f else (0.65f + 0.35f * snapshot.statusPulse)
        drawScope.drawLine(
            color = ledColor.copy(alpha = ledAlpha * 0.35f),
            start = ledStart,
            end = ledEnd,
            strokeWidth = 7f,
            cap = StrokeCap.Round,
            blendMode = BlendMode.Plus
        )
        drawScope.drawLine(
            color = ledColor.copy(alpha = ledAlpha),
            start = ledStart,
            end = ledEnd,
            strokeWidth = 2.4f,
            cap = StrokeCap.Round
        )
    }

    /**
     * Pass 2: Cantilevered Upper Optical Projection Lens Housing & Top-Left Collimator Turret.
     * Drawn AFTER beams so the upper optical throat genuinely wraps around and occludes the beam origin!
     */
    fun drawUpperOpticalColumn(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        beamController: ScanningBeamController,
        snapshot: LithographyAnimationSnapshot
    ) {
        val w = geometry.width
        val h = geometry.height
        val apX = geometry.apertureCenterX
        val apW = geometry.apertureHalfWidth

        val primaryBeam = beamController.beams.firstOrNull()
        val beamShiftX = (primaryBeam?.currentX ?: 0f) * geometry.waferRx * 0.12f
        val beamGlowStrength = snapshot.beamPower

        // 1. Left-side angled metallic housing wing (matches left-side sloped gray optical chassis in reference!)
        leftOpticsWingPath.reset()
        leftOpticsWingPath.moveTo(0f, 0f)
        leftOpticsWingPath.lineTo(apX - apW * 1.12f, 0f)
        leftOpticsWingPath.lineTo(apX - apW * 0.90f, h * 0.37f)
        leftOpticsWingPath.lineTo(w * 0.21f, h * 0.35f)
        leftOpticsWingPath.lineTo(w * 0.14f, h * 0.19f)
        leftOpticsWingPath.lineTo(w * 0.19f, h * 0.18f)
        leftOpticsWingPath.lineTo(w * 0.10f, 0f)
        leftOpticsWingPath.close()

        drawScope.drawPath(
            path = leftOpticsWingPath,
            brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.00f to Color(0xFF424752),
                    0.50f to Color(0xFF606675),
                    0.85f to Color(0xFF7B8292),
                    1.00f to Color(0xFF515866)
                ),
                start = Offset(0f, 0f),
                end = Offset(apX, h * 0.36f)
            )
        )
        drawScope.drawPath(
            path = leftOpticsWingPath,
            color = Color(0x30FFFFFF),
            style = Stroke(width = 1.1f)
        )

        // 2. Massive Right-Side Cantilevered Projection Optics Column (dominant architectural hero in reference!)
        val throatRightTopX = apX + apW * 1.15f
        val throatRightBotX = apX + apW * 0.72f
        val columnBottomY = h * 0.445f

        // Shaded inner curved throat face facing the EUV beam
        rightOpticsLeftFacePath.reset()
        rightOpticsLeftFacePath.moveTo(throatRightTopX, 0f)
        rightOpticsLeftFacePath.lineTo(throatRightTopX + w * 0.04f, 0f)
        rightOpticsLeftFacePath.lineTo(throatRightBotX + w * 0.03f, columnBottomY)
        rightOpticsLeftFacePath.lineTo(throatRightBotX - w * 0.01f, columnBottomY * 0.95f)
        rightOpticsLeftFacePath.close()

        drawScope.drawPath(
            path = rightOpticsLeftFacePath,
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF3B4254), Color(0xFF565E73), Color(0xFF2B303D)),
                start = Offset(throatRightTopX, 0f),
                end = Offset(throatRightBotX, columnBottomY)
            )
        )

        // Main outer brushed titanium face of the right cantilevered optics column
        rightOpticsMainPath.reset()
        rightOpticsMainPath.moveTo(throatRightTopX + w * 0.032f, 0f)
        rightOpticsMainPath.lineTo(w, 0f)
        rightOpticsMainPath.lineTo(w, columnBottomY + h * 0.055f)
        rightOpticsMainPath.lineTo(w * 0.78f, columnBottomY + h * 0.045f)
        rightOpticsMainPath.lineTo(w * 0.65f, columnBottomY + h * 0.015f)
        rightOpticsMainPath.lineTo(throatRightBotX + w * 0.025f, columnBottomY)
        rightOpticsMainPath.close()

        drawScope.drawPath(
            path = rightOpticsMainPath,
            brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.00f to Color(0xFF4A505D),
                    0.35f to Color(0xFF666D7D),
                    0.75f to Color(0xFF7B8291),
                    1.00f to Color(0xFF555B69)
                ),
                start = Offset(throatRightTopX, 0f),
                end = Offset(w, columnBottomY)
            )
        )

        // Under-belly dark recessed lens step on bottom edge of right housing
        rightOpticsUnderPath.reset()
        rightOpticsUnderPath.moveTo(throatRightBotX + w * 0.025f, columnBottomY)
        rightOpticsUnderPath.lineTo(w * 0.65f, columnBottomY + h * 0.015f)
        rightOpticsUnderPath.lineTo(w * 0.65f, columnBottomY + h * 0.032f)
        rightOpticsUnderPath.lineTo(throatRightBotX + w * 0.045f, columnBottomY + h * 0.014f)
        rightOpticsUnderPath.close()
        drawScope.drawPath(path = rightOpticsUnderPath, color = Color(0xFF2C313B))

        // Sharp machined specular ridge running down the optical throat edge
        drawScope.drawLine(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0x66CBD5E1),
                    Color(0x99E2E8F0),
                    Color(0x4494A3B8)
                ),
                startY = 0f,
                endY = columnBottomY
            ),
            start = Offset(throatRightTopX + w * 0.032f, 0f),
            end = Offset(throatRightBotX + w * 0.025f, columnBottomY),
            strokeWidth = 1.6f
        )

        // 3. Dynamic EUV Beam-Bounce Specular Light inside the metallic aperture cavity!
        if (beamGlowStrength > 0.02f) {
            beamThroatGlowPath.reset()
            beamThroatGlowPath.moveTo(throatRightTopX - w * 0.01f, 0f)
            beamThroatGlowPath.lineTo(throatRightTopX + w * 0.055f, 0f)
            beamThroatGlowPath.lineTo(throatRightBotX + w * 0.045f, columnBottomY)
            beamThroatGlowPath.lineTo(throatRightBotX - w * 0.02f, columnBottomY * 0.96f)
            beamThroatGlowPath.close()

            drawScope.drawPath(
                path = beamThroatGlowPath,
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color(0xFF8396FF).copy(alpha = 0.42f * beamGlowStrength),
                        Color(0xFF6376FF).copy(alpha = 0.14f * beamGlowStrength),
                        Color.Transparent
                    ),
                    startX = throatRightBotX - w * 0.01f + beamShiftX * 0.25f,
                    endX = throatRightTopX + w * 0.06f
                ),
                blendMode = BlendMode.Plus
            )
        }

        // 4. Upper-Left Secondary Cylindrical Optical Collimator / Mirror Turret (iconic top-left detail in reference!)
        val turretCx = w * 0.265f
        val turretCy = h * 0.045f
        val turretRx = w * 0.082f
        val turretRy = turretRx * 0.34f
        val turretHeight = h * 0.055f

        // Cylindrical metallic wall of collimator ring
        drawScope.drawRoundRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color(0xFF6D7484), Color(0xFFACB4C4), Color(0xFF565D6C)),
                startX = turretCx - turretRx,
                endX = turretCx + turretRx
            ),
            topLeft = Offset(turretCx - turretRx, turretCy),
            size = Size(turretRx * 2f, turretHeight),
            cornerRadius = CornerRadius(turretRx * 0.35f, turretRy)
        )

        // Bottom rim lip of turret
        drawScope.drawOval(
            color = Color(0xFF8A92A3),
            topLeft = Offset(turretCx - turretRx, turretCy + turretHeight - turretRy),
            size = Size(turretRx * 2f, turretRy * 2f)
        )
        drawScope.drawOval(
            color = Color(0xFF2B303C),
            topLeft = Offset(turretCx - turretRx * 0.92f, turretCy + turretHeight - turretRy * 0.85f),
            size = Size(turretRx * 1.84f, turretRy * 1.70f)
        )

        // Top glowing EUV violet-blue crystal lens inside collimator turret
        val turretGlow = if (snapshot.status == LithographyStatus.SCANNING) {
            0.65f + 0.35f * snapshot.statusPulse
        } else if (snapshot.status == LithographyStatus.COMPLETED) {
            0.35f
        } else {
            0.12f
        }
        collimatorBeamPath.reset()
        collimatorBeamPath.moveTo(turretCx - turretRx * 0.78f, 0f)
        collimatorBeamPath.lineTo(turretCx + turretRx * 0.78f, 0f)
        collimatorBeamPath.lineTo(turretCx + turretRx * 0.72f, turretCy + turretRy * 0.35f)
        collimatorBeamPath.lineTo(turretCx - turretRx * 0.72f, turretCy + turretRy * 0.35f)
        collimatorBeamPath.close()

        drawScope.drawPath(
            path = collimatorBeamPath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF8D9EFF).copy(alpha = 0.65f * turretGlow),
                    Color(0xFF6D80FF).copy(alpha = 0.38f * turretGlow)
                ),
                startY = 0f,
                endY = turretCy + turretRy
            ),
            blendMode = BlendMode.Plus
        )

        drawScope.drawOval(
            color = Color(0xFFD0D8E8),
            topLeft = Offset(turretCx - turretRx, turretCy - turretRy),
            size = Size(turretRx * 2f, turretRy * 2f),
            style = Stroke(width = 1.6f)
        )
    }
}
