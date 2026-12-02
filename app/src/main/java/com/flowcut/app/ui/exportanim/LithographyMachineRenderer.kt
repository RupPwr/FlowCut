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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Renders the complete, physically grounded industrial Semiconductor Lithography Machine:
 *
 * - Pass 1 ([drawChamberAndWaferStage]): Drawn BEHIND the wafer and single scanning beam.
 *   1. Seamless full-width dark chamber floor plane + deep ambient occlusion contact shadow
 *      grounding the entire machine firmly on the surface (zero floating appearance).
 *   2. Enclosed rear structural bulkhead wall with vertical stiffener ribs & cross-brace.
 *   3. Heavy anti-vibration base platform deck with pneumatic isolation leveling feet,
 *      solid front apron wall with recessed slot & hex fasteners, and recessed X/Y linear
 *      rail bed with twin polished stainless steel guide shafts & rail end-blocks.
 *   4. Precision stage carriage + heavy cylindrical machined Electrostatic Wafer Chuck +
 *      rear articulated mechanical wafer holder clamps.
 *
 * - Pass 2 ([drawFrontWaferClamps]): Drawn right AFTER the circular silicon wafer so the
 *   front mechanical wafer holder clamps physically grip and overlap the front wafer rim.
 *
 * - Pass 3 ([drawUpperOpticalColumn]): Drawn IN FRONT of the upper beam origin for genuine
 *   3D occlusion & depth. Includes dual vertical Gantry Support Columns bolted solidly onto
 *   the base deck with flange plates & triangular structural gussets, the rigid horizontal
 *   Upper Optical Bridge with cooling ribs & bolted end caps, and the centered multi-tiered
 *   Central Scanning Unit (projection optics barrel, thermal fins, tapered focusing cone,
 *   and single central emitter aperture nozzle).
 *
 * Zero per-frame Path allocations.
 */
class LithographyMachineRenderer {

    private val deckTopPath = Path()
    private val railWellPath = Path()
    private val bridgeTopPath = Path()
    private val nozzleConePath = Path()
    private val leftGussetPath = Path()
    private val rightGussetPath = Path()
    private val clampPath = Path()

    /**
     * Pass 1: Chamber floor + grounded base platform + linear rail bed + rear structural
     * bulkhead + wafer stage carriage + cylindrical electrostatic chuck + rear wafer clamps.
     */
    fun drawChamberAndWaferStage(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        snapshot: LithographyAnimationSnapshot
    ) {
        val canvasW = geometry.width
        val canvasH = geometry.height
        val left = geometry.machineLeft
        val top = geometry.machineTop
        val mW = geometry.machineWidth
        val mH = geometry.machineHeight
        val cx = geometry.waferCenterX

        // 1. Seamless full-width obsidian chamber backdrop & grounded floor horizon
        drawChamberFloorAndShadow(
            drawScope = drawScope,
            canvasW = canvasW,
            canvasH = canvasH,
            cx = cx,
            mW = mW,
            mH = mH,
            top = top
        )

        // 2. Enclosed rear structural bulkhead connecting left/right columns & base deck
        drawRearBulkhead(drawScope = drawScope, left = left, top = top, mW = mW, mH = mH)

        // 3. Anti-vibration isolation feet, heavy base deck plinth, and recessed linear rail bed
        drawBasePlatformAndRails(drawScope = drawScope, left = left, top = top, mW = mW, mH = mH)

        // 4. Precision wafer stage carriage, cylindrical electrostatic chuck & rear holder clamps
        drawWaferStageAndChuck(drawScope = drawScope, geometry = geometry, mW = mW, mH = mH)
    }

    /**
     * Pass 2: Front mechanical wafer holder clamps gripping the front rim of the silicon wafer.
     */
    fun drawFrontWaferClamps(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry
    ) {
        drawWaferClampAtAngle(drawScope = drawScope, geometry = geometry, angleDeg = 142f)
        drawWaferClampAtAngle(drawScope = drawScope, geometry = geometry, angleDeg = 38f)
    }

    /**
     * Pass 3: Dual vertical gantry support columns (bolted to base deck), horizontal upper
     * optical bridge, and centered Central Scanning Unit with single emitter nozzle.
     */
    fun drawUpperOpticalColumn(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        beamController: ScanningBeamController,
        snapshot: LithographyAnimationSnapshot
    ) {
        val left = geometry.machineLeft
        val top = geometry.machineTop
        val mW = geometry.machineWidth
        val mH = geometry.machineHeight

        val primaryBeam = beamController.beams.firstOrNull()
        val liveIntensity = if (snapshot.beamPower > 0.02f) {
            (primaryBeam?.intensity ?: snapshot.beamPower).coerceIn(0f, 1f)
        } else {
            0f
        }

        // 1. Dual vertical gantry support columns with base mounting flanges & structural gussets
        drawGantryColumnsAndBridge(drawScope = drawScope, left = left, top = top, mW = mW, mH = mH)

        // 2. Central Scanning Unit (projection optics barrel + single central aperture nozzle)
        drawCentralScanningUnit(
            drawScope = drawScope,
            geometry = geometry,
            top = top,
            mW = mW,
            mH = mH,
            liveIntensity = liveIntensity
        )
    }

    private fun drawChamberFloorAndShadow(
        drawScope: DrawScope,
        canvasW: Float,
        canvasH: Float,
        cx: Float,
        mW: Float,
        mH: Float,
        top: Float
    ) {
        val horizonY = top + mH * 0.70f
        val baseBottomY = top + mH * 0.935f

        // Seamless edge-to-edge obsidian background
        drawScope.drawRect(
            color = Color(0xFF0A0B0E),
            size = Size(canvasW, canvasH)
        )

        // Subtle chamber floor plane below horizon spanning 100% screen width
        drawScope.drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF0B0D12),
                    Color(0xFF0F1219),
                    Color(0xFF0A0B0E)
                ),
                startY = horizonY,
                endY = canvasH
            ),
            topLeft = Offset(0f, horizonY),
            size = Size(canvasW, (canvasH - horizonY).coerceAtLeast(0f))
        )

        // Subtle machined floor horizon seam line
        drawScope.drawLine(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    Color.Transparent,
                    Color(0xFF202634).copy(alpha = 0.45f),
                    Color(0xFF2C3446).copy(alpha = 0.55f),
                    Color(0xFF202634).copy(alpha = 0.45f),
                    Color.Transparent
                ),
                startX = 0f,
                endX = canvasW
            ),
            start = Offset(0f, horizonY),
            end = Offset(canvasW, horizonY),
            strokeWidth = 1.2f
        )

        // Heavy grounded ambient-occlusion contact shadow directly under base & leveling feet
        val shadowRx = mW * 0.55f
        val shadowRy = mH * 0.068f
        drawScope.drawOval(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.Black.copy(alpha = 0.82f),
                    Color.Black.copy(alpha = 0.44f),
                    Color.Transparent
                ),
                center = Offset(cx, baseBottomY + mH * 0.014f),
                radius = shadowRx
            ),
            topLeft = Offset(cx - shadowRx, baseBottomY - shadowRy * 0.40f),
            size = Size(shadowRx * 2f, shadowRy * 1.95f)
        )
    }

    private fun drawRearBulkhead(
        drawScope: DrawScope,
        left: Float,
        top: Float,
        mW: Float,
        mH: Float
    ) {
        val wallLeft = left + mW * 0.145f
        val wallRight = left + mW * 0.855f
        val wallTop = top + mH * 0.165f
        val wallBottom = top + mH * 0.560f
        val wallW = wallRight - wallLeft
        val wallH = wallBottom - wallTop

        // Recessed industrial chamber backplate uniting left/right gantry columns
        drawScope.drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF0E1118),
                    Color(0xFF131722),
                    Color(0xFF0D1017)
                ),
                startY = wallTop,
                endY = wallBottom
            ),
            topLeft = Offset(wallLeft, wallTop),
            size = Size(wallW, wallH)
        )

        // Vertical structural stiffener ribs on rear bulkhead
        val ribW = mW * 0.014f
        val ribPositions = floatArrayOf(0.24f, 0.37f, 0.63f, 0.76f)
        for (pos in ribPositions) {
            val rx = left + mW * pos
            drawScope.drawRect(
                color = Color(0xFF1A202D),
                topLeft = Offset(rx - ribW * 0.5f, wallTop + mH * 0.02f),
                size = Size(ribW, wallH - mH * 0.02f)
            )
            drawScope.drawLine(
                color = Color(0xFF090B10),
                start = Offset(rx + ribW * 0.5f, wallTop + mH * 0.02f),
                end = Offset(rx + ribW * 0.5f, wallBottom),
                strokeWidth = 1.2f
            )
        }

        // Rear horizontal structural cross-brace behind optical axis
        val braceY = top + mH * 0.425f
        val braceH = mH * 0.036f
        drawScope.drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF1E2433), Color(0xFF131721)),
                startY = braceY,
                endY = braceY + braceH
            ),
            topLeft = Offset(wallLeft, braceY),
            size = Size(wallW, braceH)
        )
        drawScope.drawLine(
            color = Color(0xFF2F384C).copy(alpha = 0.65f),
            start = Offset(wallLeft, braceY),
            end = Offset(wallRight, braceY),
            strokeWidth = 1f
        )
    }

    private fun drawBasePlatformAndRails(
        drawScope: DrawScope,
        left: Float,
        top: Float,
        mW: Float,
        mH: Float
    ) {
        val deckBackY = top + mH * 0.545f
        val deckFrontY = top + mH * 0.865f
        val apronBottomY = top + mH * 0.922f
        val footBottomY = top + mH * 0.958f

        // 1. Pneumatic Anti-Vibration Leveling Feet anchored under base corners
        val footW = mW * 0.115f
        val footH = footBottomY - apronBottomY
        val footPositions = floatArrayOf(left + mW * 0.075f, left + mW * 0.810f)
        for (fx in footPositions) {
            drawScope.drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color(0xFF191E28), Color(0xFF333C4F), Color(0xFF151923)),
                    startX = fx,
                    endX = fx + footW
                ),
                topLeft = Offset(fx, apronBottomY - 1f),
                size = Size(footW, footH * 0.62f)
            )
            drawScope.drawRoundRect(
                color = Color(0xFF0E1117),
                topLeft = Offset(fx - footW * 0.06f, apronBottomY + footH * 0.56f),
                size = Size(footW * 1.12f, footH * 0.44f),
                cornerRadius = CornerRadius(3f, 3f)
            )
            drawScope.drawLine(
                color = Color(0xFF45516A).copy(alpha = 0.62f),
                start = Offset(fx, apronBottomY + footH * 0.56f),
                end = Offset(fx + footW, apronBottomY + footH * 0.56f),
                strokeWidth = 1f
            )
        }

        // 2. Heavy Machined Base Platform Top Deck (3/4 perspective trapezoid)
        deckTopPath.reset()
        deckTopPath.moveTo(left + mW * 0.088f, deckBackY)
        deckTopPath.lineTo(left + mW * 0.912f, deckBackY)
        deckTopPath.lineTo(left + mW * 0.975f, deckFrontY)
        deckTopPath.lineTo(left + mW * 0.025f, deckFrontY)
        deckTopPath.close()

        drawScope.drawPath(
            path = deckTopPath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF181D27),
                    Color(0xFF222938),
                    Color(0xFF283042)
                ),
                startY = deckBackY,
                endY = deckFrontY
            )
        )
        drawScope.drawPath(
            path = deckTopPath,
            color = Color(0xFF3D475E).copy(alpha = 0.58f),
            style = Stroke(width = 1.2f)
        )

        // 3. Recessed X/Y Precision Linear Rail Bed inset into Base Platform
        val wellBackY = top + mH * 0.578f
        val wellFrontY = top + mH * 0.835f
        railWellPath.reset()
        railWellPath.moveTo(left + mW * 0.182f, wellBackY)
        railWellPath.lineTo(left + mW * 0.818f, wellBackY)
        railWellPath.lineTo(left + mW * 0.858f, wellFrontY)
        railWellPath.lineTo(left + mW * 0.142f, wellFrontY)
        railWellPath.close()

        drawScope.drawPath(
            path = railWellPath,
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF0C0F15), Color(0xFF121722)),
                startY = wellBackY,
                endY = wellFrontY
            )
        )
        drawScope.drawPath(
            path = railWellPath,
            color = Color(0xFF30394D).copy(alpha = 0.62f),
            style = Stroke(width = 1.1f)
        )

        // Twin polished stainless linear guide rails with bolted rail end-blocks
        drawLinearGuideRail(
            drawScope = drawScope,
            startX = left + mW * 0.184f,
            endX = left + mW * 0.816f,
            y = top + mH * 0.618f,
            thickness = mH * 0.012f
        )
        drawLinearGuideRail(
            drawScope = drawScope,
            startX = left + mW * 0.152f,
            endX = left + mW * 0.848f,
            y = top + mH * 0.806f,
            thickness = mH * 0.015f
        )

        // 4. Solid Front Vertical Apron Wall of Base Platform
        val frontLeft = left + mW * 0.025f
        val frontW = mW * 0.950f
        val apronH = apronBottomY - deckFrontY
        drawScope.drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF242B3B),
                    Color(0xFF171C26),
                    Color(0xFF11151D)
                ),
                startY = deckFrontY,
                endY = apronBottomY
            ),
            topLeft = Offset(frontLeft, deckFrontY),
            size = Size(frontW, apronH)
        )

        // Crisp front-top chamfer specular line
        drawScope.drawLine(
            color = Color(0xFF525F7B),
            start = Offset(frontLeft, deckFrontY),
            end = Offset(frontLeft + frontW, deckFrontY),
            strokeWidth = 1.6f
        )

        // Recessed central service slot on front apron
        val slotW = mW * 0.34f
        val slotH = apronH * 0.34f
        val slotX = left + (mW - slotW) * 0.5f
        val slotY = deckFrontY + (apronH - slotH) * 0.5f
        drawScope.drawRoundRect(
            color = Color(0xFF0A0C12),
            topLeft = Offset(slotX, slotY),
            size = Size(slotW, slotH),
            cornerRadius = CornerRadius(2f, 2f)
        )
        drawScope.drawLine(
            color = Color(0xFF313A4D),
            start = Offset(slotX, slotY + slotH),
            end = Offset(slotX + slotW, slotY + slotH),
            strokeWidth = 1f
        )

        // Machined hex fasteners on front apron shoulders
        val boltY = deckFrontY + apronH * 0.5f
        val boltR = (mW * 0.0055f).coerceIn(1.8f, 3.6f)
        val boltOffsets = floatArrayOf(0.065f, 0.108f, 0.892f, 0.935f)
        for (bxNorm in boltOffsets) {
            val bx = left + mW * bxNorm
            drawScope.drawCircle(color = Color(0xFF0B0D12), radius = boltR * 1.25f, center = Offset(bx, boltY))
            drawScope.drawCircle(color = Color(0xFF455069), radius = boltR * 0.78f, center = Offset(bx, boltY))
        }
    }

    private fun drawLinearGuideRail(
        drawScope: DrawScope,
        startX: Float,
        endX: Float,
        y: Float,
        thickness: Float
    ) {
        val w = endX - startX
        drawScope.drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF535F78),
                    Color(0xFF8492AD),
                    Color(0xFF2B3242),
                    Color(0xFF141821)
                ),
                startY = y - thickness * 0.5f,
                endY = y + thickness * 0.5f
            ),
            topLeft = Offset(startX, y - thickness * 0.5f),
            size = Size(w, thickness)
        )
        val blockW = w * 0.036f
        val blockH = thickness * 1.9f
        drawScope.drawRect(
            color = Color(0xFF272F3F),
            topLeft = Offset(startX, y - blockH * 0.5f),
            size = Size(blockW, blockH)
        )
        drawScope.drawRect(
            color = Color(0xFF272F3F),
            topLeft = Offset(endX - blockW, y - blockH * 0.5f),
            size = Size(blockW, blockH)
        )
    }

    private fun drawWaferStageAndChuck(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        mW: Float,
        mH: Float
    ) {
        val waferCx = geometry.waferCenterX
        val waferCy = geometry.waferCenterY
        val chuckRx = geometry.chuckRx
        val chuckRy = geometry.chuckRy
        val chuckSkirtH = mH * 0.048f
        val carriageY = waferCy + chuckSkirtH + mH * 0.008f

        // 1. Contact shadow cast by wafer chuck pedestal onto linear rail bed
        drawScope.drawOval(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.Black.copy(alpha = 0.74f),
                    Color.Black.copy(alpha = 0.28f),
                    Color.Transparent
                ),
                center = Offset(waferCx, carriageY + mH * 0.006f),
                radius = chuckRx * 1.14f
            ),
            topLeft = Offset(waferCx - chuckRx * 1.14f, carriageY - chuckRy * 0.94f),
            size = Size(chuckRx * 2.28f, chuckRy * 2.02f)
        )

        // 2. Precision Stage Sub-Carriage Ring seated directly on the twin linear guide rails
        val carriageRx = chuckRx * 1.07f
        val carriageRy = chuckRy * 1.04f
        drawScope.drawOval(
            brush = Brush.horizontalGradient(
                colors = listOf(Color(0xFF151923), Color(0xFF2C3548), Color(0xFF12161F)),
                startX = waferCx - carriageRx,
                endX = waferCx + carriageRx
            ),
            topLeft = Offset(waferCx - carriageRx, carriageY - carriageRy),
            size = Size(carriageRx * 2f, carriageRy * 2f)
        )
        drawScope.drawOval(
            color = Color(0xFF3A445C),
            topLeft = Offset(waferCx - carriageRx, carriageY - mH * 0.012f - carriageRy),
            size = Size(carriageRx * 2f, carriageRy * 2f),
            style = Stroke(width = 1.2f)
        )

        // 3. Heavy Cylindrical Machined Electrostatic Wafer Chuck Pedestal
        val chuckBottomCy = waferCy + chuckSkirtH
        drawScope.drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    Color(0xFF181D27),
                    Color(0xFF2B3447),
                    Color(0xFF3E4962),
                    Color(0xFF242B3A),
                    Color(0xFF131720)
                ),
                startX = waferCx - chuckRx,
                endX = waferCx + chuckRx
            ),
            topLeft = Offset(waferCx - chuckRx, waferCy),
            size = Size(chuckRx * 2f, chuckSkirtH)
        )

        // Curved bottom lip of cylindrical chuck
        drawScope.drawOval(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    Color(0xFF161A24),
                    Color(0xFF2E374B),
                    Color(0xFF3C4760),
                    Color(0xFF212836),
                    Color(0xFF12161F)
                ),
                startX = waferCx - chuckRx,
                endX = waferCx + chuckRx
            ),
            topLeft = Offset(waferCx - chuckRx, chuckBottomCy - chuckRy),
            size = Size(chuckRx * 2f, chuckRy * 2f)
        )

        // Top chamfered metallic chuck shoulder
        drawScope.drawOval(
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF343E54), Color(0xFF1F2635)),
                startY = waferCy - chuckRy,
                endY = waferCy + chuckRy
            ),
            topLeft = Offset(waferCx - chuckRx, waferCy - chuckRy),
            size = Size(chuckRx * 2f, chuckRy * 2f)
        )
        drawScope.drawOval(
            color = Color(0xFF556380).copy(alpha = 0.72f),
            topLeft = Offset(waferCx - chuckRx, waferCy - chuckRy),
            size = Size(chuckRx * 2f, chuckRy * 2f),
            style = Stroke(width = 1.3f)
        )

        // Inner recessed dark ceramic electrostatic vacuum platen
        val platenRx = chuckRx * 0.93f
        val platenRy = chuckRy * 0.93f
        drawScope.drawOval(
            color = Color(0xFF10141D),
            topLeft = Offset(waferCx - platenRx, waferCy - platenRy),
            size = Size(platenRx * 2f, platenRy * 2f)
        )

        // 4. Rear Wafer Holder Clamps (back-left & back-right, anchored on chuck shoulder)
        drawWaferClampAtAngle(drawScope = drawScope, geometry = geometry, angleDeg = -142f)
        drawWaferClampAtAngle(drawScope = drawScope, geometry = geometry, angleDeg = -38f)
    }

    private fun drawWaferClampAtAngle(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        angleDeg: Float
    ) {
        val waferCx = geometry.waferCenterX
        val waferCy = geometry.waferCenterY
        val chuckRx = geometry.chuckRx
        val chuckRy = geometry.chuckRy
        val waferRx = geometry.waferRx
        val waferRy = geometry.waferRy
        val mW = geometry.machineWidth

        val rad = angleDeg * (PI / 180.0)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        // Outer anchor bolted onto machined chuck shoulder
        val outerX = waferCx + cosA * chuckRx * 0.98f
        val outerY = waferCy + sinA * chuckRy * 0.98f

        // Inner retaining jaw gripping wafer rim
        val innerX = waferCx + cosA * waferRx * 0.95f
        val innerY = waferCy + sinA * waferRy * 0.95f - mW * 0.004f

        val dx = innerX - outerX
        val dy = innerY - outerY
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
        val px = -dy / len
        val py = dx / len
        val halfBase = mW * 0.017f
        val halfTip = mW * 0.009f

        clampPath.reset()
        clampPath.moveTo(outerX + px * halfBase, outerY + py * halfBase)
        clampPath.lineTo(innerX + px * halfTip, innerY + py * halfTip)
        clampPath.lineTo(innerX - px * halfTip, innerY - py * halfTip)
        clampPath.lineTo(outerX - px * halfBase, outerY - py * halfBase)
        clampPath.close()

        drawScope.drawPath(
            path = clampPath,
            color = Color.Black.copy(alpha = 0.45f),
            style = Stroke(width = 2.4f)
        )
        drawScope.drawPath(
            path = clampPath,
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF556480), Color(0xFF2B3447)),
                start = Offset(outerX, outerY),
                end = Offset(innerX, innerY)
            )
        )
        drawScope.drawPath(
            path = clampPath,
            color = Color(0xFF7485A6).copy(alpha = 0.72f),
            style = Stroke(width = 1f)
        )

        val boltR = (mW * 0.007f).coerceIn(2f, 4.5f)
        drawScope.drawCircle(color = Color(0xFF141822), radius = boltR, center = Offset(outerX, outerY))
        drawScope.drawCircle(color = Color(0xFF8394B5), radius = boltR * 0.52f, center = Offset(outerX, outerY))
    }

    private fun drawGantryColumnsAndBridge(
        drawScope: DrawScope,
        left: Float,
        top: Float,
        mW: Float,
        mH: Float
    ) {
        val colTopY = top + mH * 0.160f
        val colBottomY = top + mH * 0.765f
        val colW = mW * 0.088f
        val leftColX = left + mW * 0.072f
        val rightColX = left + mW * 0.840f

        // 1. Structural triangular gusset brackets bracing columns solidly onto base deck
        val gussetTopY = colBottomY - mH * 0.11f
        val gussetFootY = colBottomY + mH * 0.010f

        leftGussetPath.reset()
        leftGussetPath.moveTo(leftColX + colW, gussetTopY)
        leftGussetPath.lineTo(leftColX + colW + mW * 0.052f, gussetFootY)
        leftGussetPath.lineTo(leftColX + colW, gussetFootY)
        leftGussetPath.close()
        drawScope.drawPath(
            path = leftGussetPath,
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF2A3346), Color(0xFF181D28)),
                startY = gussetTopY,
                endY = gussetFootY
            )
        )
        drawScope.drawPath(
            path = leftGussetPath,
            color = Color(0xFF424E69).copy(alpha = 0.65f),
            style = Stroke(width = 1f)
        )

        rightGussetPath.reset()
        rightGussetPath.moveTo(rightColX, gussetTopY)
        rightGussetPath.lineTo(rightColX - mW * 0.052f, gussetFootY)
        rightGussetPath.lineTo(rightColX, gussetFootY)
        rightGussetPath.close()
        drawScope.drawPath(
            path = rightGussetPath,
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF2A3346), Color(0xFF181D28)),
                startY = gussetTopY,
                endY = gussetFootY
            )
        )
        drawScope.drawPath(
            path = rightGussetPath,
            color = Color(0xFF424E69).copy(alpha = 0.65f),
            style = Stroke(width = 1f)
        )

        // 2. Dual vertical machined gantry columns
        drawVerticalGantryColumn(drawScope, leftColX, colTopY, colBottomY, colW, mH, isLeft = true)
        drawVerticalGantryColumn(drawScope, rightColX, colTopY, colBottomY, colW, mH, isLeft = false)

        // 3. Upper horizontal optical bridge crossbeam spanning cleanly over both columns
        val bridgeTopBackY = top + mH * 0.040f
        val bridgeFrontTopY = top + mH * 0.080f
        val bridgeFrontBottomY = top + mH * 0.168f
        val bridgeLeft = left + mW * 0.052f
        val bridgeRight = left + mW * 0.948f
        val bridgeW = bridgeRight - bridgeLeft
        val bridgeFaceH = bridgeFrontBottomY - bridgeFrontTopY

        bridgeTopPath.reset()
        bridgeTopPath.moveTo(left + mW * 0.088f, bridgeTopBackY)
        bridgeTopPath.lineTo(left + mW * 0.912f, bridgeTopBackY)
        bridgeTopPath.lineTo(bridgeRight, bridgeFrontTopY)
        bridgeTopPath.lineTo(bridgeLeft, bridgeFrontTopY)
        bridgeTopPath.close()

        drawScope.drawPath(
            path = bridgeTopPath,
            brush = Brush.verticalGradient(
                colors = listOf(Color(0xFF2C3548), Color(0xFF39445C)),
                startY = bridgeTopBackY,
                endY = bridgeFrontTopY
            )
        )

        drawScope.drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF272F40),
                    Color(0xFF1B212E),
                    Color(0xFF131721)
                ),
                startY = bridgeFrontTopY,
                endY = bridgeFrontBottomY
            ),
            topLeft = Offset(bridgeLeft, bridgeFrontTopY),
            size = Size(bridgeW, bridgeFaceH)
        )

        // Top chamfer highlight & bottom structural shadow lip
        drawScope.drawLine(
            color = Color(0xFF5A6885),
            start = Offset(bridgeLeft, bridgeFrontTopY),
            end = Offset(bridgeRight, bridgeFrontTopY),
            strokeWidth = 1.6f
        )
        drawScope.drawLine(
            color = Color(0xFF0A0C11),
            start = Offset(bridgeLeft, bridgeFrontBottomY),
            end = Offset(bridgeRight, bridgeFrontBottomY),
            strokeWidth = 1.8f
        )

        // Horizontal machined stiffening/cooling ribs along bridge front face
        val ribStart = left + mW * 0.20f
        val ribEnd = left + mW * 0.80f
        for (r in 0..2) {
            val ry = bridgeFrontTopY + bridgeFaceH * (0.30f + r * 0.21f)
            drawScope.drawLine(
                color = Color(0xFF0E1118),
                start = Offset(ribStart, ry),
                end = Offset(ribEnd, ry),
                strokeWidth = 1.4f
            )
            drawScope.drawLine(
                color = Color(0xFF353F54).copy(alpha = 0.62f),
                start = Offset(ribStart, ry + 1.4f),
                end = Offset(ribEnd, ry + 1.4f),
                strokeWidth = 0.9f
            )
        }

        // Bolted bridge-to-column end-cap plates
        val capW = colW * 1.15f
        val rivetR = (mW * 0.0042f).coerceIn(1.4f, 3f)
        val capPositions = floatArrayOf(bridgeLeft + mW * 0.015f, bridgeRight - capW - mW * 0.015f)
        for (cxPos in capPositions) {
            drawScope.drawRect(
                color = Color(0xFF242B3B),
                topLeft = Offset(cxPos, bridgeFrontTopY + bridgeFaceH * 0.14f),
                size = Size(capW, bridgeFaceH * 0.72f)
            )
            drawScope.drawRect(
                color = Color(0xFF3F4A62).copy(alpha = 0.62f),
                topLeft = Offset(cxPos, bridgeFrontTopY + bridgeFaceH * 0.14f),
                size = Size(capW, bridgeFaceH * 0.72f),
                style = Stroke(width = 1f)
            )
            drawScope.drawCircle(
                color = Color(0xFF606E8B),
                radius = rivetR,
                center = Offset(cxPos + capW * 0.25f, bridgeFrontTopY + bridgeFaceH * 0.5f)
            )
            drawScope.drawCircle(
                color = Color(0xFF606E8B),
                radius = rivetR,
                center = Offset(cxPos + capW * 0.75f, bridgeFrontTopY + bridgeFaceH * 0.5f)
            )
        }
    }

    private fun drawVerticalGantryColumn(
        drawScope: DrawScope,
        x: Float,
        topY: Float,
        bottomY: Float,
        colW: Float,
        mH: Float,
        isLeft: Boolean
    ) {
        val colH = bottomY - topY

        // Heavy base mounting flange seated squarely on the base deck shoulder
        val flangePad = colW * 0.24f
        val flangeH = mH * 0.032f
        drawScope.drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color(0xFF191E29), Color(0xFF343F54), Color(0xFF151923)),
                startX = x - flangePad,
                endX = x + colW + flangePad
            ),
            topLeft = Offset(x - flangePad, bottomY - flangeH * 0.45f),
            size = Size(colW + flangePad * 2f, flangeH)
        )
        drawScope.drawLine(
            color = Color(0xFF4E5B78),
            start = Offset(x - flangePad, bottomY - flangeH * 0.45f),
            end = Offset(x + colW + flangePad, bottomY - flangeH * 0.45f),
            strokeWidth = 1.2f
        )

        // Main vertical brushed titanium pillar body
        drawScope.drawRect(
            brush = Brush.horizontalGradient(
                colors = if (isLeft) {
                    listOf(Color(0xFF151922), Color(0xFF2A3346), Color(0xFF374259), Color(0xFF1C222F))
                } else {
                    listOf(Color(0xFF1C222F), Color(0xFF374259), Color(0xFF2A3346), Color(0xFF151922))
                },
                startX = x,
                endX = x + colW
            ),
            topLeft = Offset(x, topY),
            size = Size(colW, colH)
        )

        // Recessed precision vertical channel groove
        val slotW = colW * 0.24f
        val slotX = x + (colW - slotW) * 0.5f
        drawScope.drawRect(
            color = Color(0xFF0E1118),
            topLeft = Offset(slotX, topY + mH * 0.03f),
            size = Size(slotW, colH - mH * 0.06f)
        )

        // Inner vertical linear conduit shaft
        val conduitX = if (isLeft) x + colW - colW * 0.08f else x + colW * 0.08f
        drawScope.drawLine(
            color = Color(0xFF4C5975).copy(alpha = 0.72f),
            start = Offset(conduitX, topY + mH * 0.02f),
            end = Offset(conduitX, bottomY - mH * 0.02f),
            strokeWidth = 1.8f
        )

        // Crisp outer silhouette edge highlight
        val edgeX = if (isLeft) x else x + colW
        drawScope.drawLine(
            color = Color(0xFF495670).copy(alpha = 0.58f),
            start = Offset(edgeX, topY),
            end = Offset(edgeX, bottomY),
            strokeWidth = 1.1f
        )
    }

    private fun drawCentralScanningUnit(
        drawScope: DrawScope,
        geometry: LithographySceneGeometry,
        top: Float,
        mW: Float,
        mH: Float,
        liveIntensity: Float
    ) {
        val cx = geometry.apertureCenterX
        val nozzleY = geometry.apertureOriginY

        // 1. Upper Mounting Flange bolted into the underside of the Upper Bridge
        val flangeTop = top + mH * 0.166f
        val flangeH = mH * 0.032f
        val flangeHalfW = mW * 0.134f
        drawScope.drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color(0xFF171C26), Color(0xFF303A4F), Color(0xFF404C66), Color(0xFF252D3D), Color(0xFF141821)),
                startX = cx - flangeHalfW,
                endX = cx + flangeHalfW
            ),
            topLeft = Offset(cx - flangeHalfW, flangeTop),
            size = Size(flangeHalfW * 2f, flangeH)
        )
        drawScope.drawLine(
            color = Color(0xFF536280).copy(alpha = 0.72f),
            start = Offset(cx - flangeHalfW, flangeTop + flangeH),
            end = Offset(cx + flangeHalfW, flangeTop + flangeH),
            strokeWidth = 1.1f
        )

        // 2. Main Cylindrical Projection Optics Barrel
        val barrelTop = flangeTop + flangeH
        val barrelH = mH * 0.092f
        val barrelHalfW = mW * 0.095f
        drawScope.drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    Color(0xFF151923),
                    Color(0xFF273042),
                    Color(0xFF43506B),
                    Color(0xFF293245),
                    Color(0xFF12161F)
                ),
                startX = cx - barrelHalfW,
                endX = cx + barrelHalfW
            ),
            topLeft = Offset(cx - barrelHalfW, barrelTop),
            size = Size(barrelHalfW * 2f, barrelH)
        )

        // Precision machined thermal cooling fins on barrel
        for (fin in 1..3) {
            val fy = barrelTop + barrelH * (fin * 0.24f)
            drawScope.drawLine(
                color = Color(0xFF0A0C12),
                start = Offset(cx - barrelHalfW, fy),
                end = Offset(cx + barrelHalfW, fy),
                strokeWidth = 1.8f
            )
            drawScope.drawLine(
                color = Color(0xFF536280).copy(alpha = 0.58f),
                start = Offset(cx - barrelHalfW, fy + 1.8f),
                end = Offset(cx + barrelHalfW, fy + 1.8f),
                strokeWidth = 0.9f
            )
        }

        // 3. Stepped Precision Optics Collar
        val collarTop = barrelTop + barrelH
        val collarH = mH * 0.034f
        val collarHalfW = mW * 0.070f
        drawScope.drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color(0xFF161B25), Color(0xFF333E54), Color(0xFF495876), Color(0xFF242C3C), Color(0xFF131720)),
                startX = cx - collarHalfW,
                endX = cx + collarHalfW
            ),
            topLeft = Offset(cx - collarHalfW, collarTop),
            size = Size(collarHalfW * 2f, collarH)
        )

        // 4. Tapered Focusing Cone ending cleanly at the Single Central Emitter Nozzle
        val coneTop = collarTop + collarH
        val coneTopHalfW = mW * 0.058f
        val coneTipHalfW = geometry.apertureHalfWidth

        nozzleConePath.reset()
        nozzleConePath.moveTo(cx - coneTopHalfW, coneTop)
        nozzleConePath.lineTo(cx + coneTopHalfW, coneTop)
        nozzleConePath.lineTo(cx + coneTipHalfW, nozzleY)
        nozzleConePath.lineTo(cx - coneTipHalfW, nozzleY)
        nozzleConePath.close()

        drawScope.drawPath(
            path = nozzleConePath,
            brush = Brush.horizontalGradient(
                colors = listOf(Color(0xFF171C26), Color(0xFF3B4760), Color(0xFF576787), Color(0xFF283042), Color(0xFF131720)),
                startX = cx - coneTopHalfW,
                endX = cx + coneTopHalfW
            )
        )
        drawScope.drawLine(
            color = Color(0xFF66789A).copy(alpha = 0.68f),
            start = Offset(cx - coneTopHalfW, coneTop),
            end = Offset(cx + coneTopHalfW, coneTop),
            strokeWidth = 1.1f
        )

        // 5. Single Central Optical Emitter Aperture Ring
        val apertureRx = coneTipHalfW * 0.96f
        val apertureRy = apertureRx * 0.42f
        drawScope.drawOval(
            color = Color(0xFF0A0D14),
            topLeft = Offset(cx - apertureRx, nozzleY - apertureRy),
            size = Size(apertureRx * 2f, apertureRy * 2f)
        )
        drawScope.drawOval(
            color = if (liveIntensity > 0.02f) Color(0xFF6EC4FF) else Color(0xFF4B5872),
            topLeft = Offset(cx - apertureRx, nozzleY - apertureRy),
            size = Size(apertureRx * 2f, apertureRy * 2f),
            style = Stroke(width = 1.4f)
        )

        if (liveIntensity > 0.02f) {
            drawScope.drawOval(
                color = Color(0xFFE3F5FF).copy(alpha = 0.88f * liveIntensity),
                topLeft = Offset(cx - apertureRx * 0.56f, nozzleY - apertureRy * 0.56f),
                size = Size(apertureRx * 1.12f, apertureRy * 1.12f),
                blendMode = BlendMode.Plus
            )
        }
    }
}
