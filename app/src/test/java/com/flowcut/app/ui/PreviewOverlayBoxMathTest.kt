package com.flowcut.app.ui

import androidx.compose.ui.geometry.Offset
import com.flowcut.app.engine.ClipTransform
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class PreviewOverlayBoxMathTest {

    @Test
    fun computePreviewViewport_centersHorizontallyForPortraitAndVerticallyForLandscape() {
        // 9:16 portrait canvas inside a wider 1080x1000 container -> pillarboxed horizontally
        val portrait = PreviewOverlayBoxMath.computePreviewViewport(
            outerW = 1080f,
            outerH = 1000f,
            canvasAspect = 9f / 16f
        )
        assertEquals(1000f, portrait.height, 0.01f)
        assertEquals(562.5f, portrait.width, 0.01f)
        assertEquals((1080f - 562.5f) / 2f, portrait.left, 0.01f)
        assertEquals(0f, portrait.top, 0.01f)

        // 16:9 landscape canvas inside a taller 1080x1000 container -> letterboxed vertically (non-zero top!)
        val landscape = PreviewOverlayBoxMath.computePreviewViewport(
            outerW = 1080f,
            outerH = 1000f,
            canvasAspect = 16f / 9f
        )
        assertEquals(1080f, landscape.width, 0.01f)
        assertEquals(607.5f, landscape.height, 0.01f)
        assertEquals(0f, landscape.left, 0.01f)
        assertEquals((1000f - 607.5f) / 2f, landscape.top, 0.01f)

        // 1:1 square canvas inside 1080x1200 container -> vertically centered
        val square = PreviewOverlayBoxMath.computePreviewViewport(
            outerW = 1080f,
            outerH = 1200f,
            canvasAspect = 1f
        )
        assertEquals(1080f, square.width, 0.01f)
        assertEquals(1080f, square.height, 0.01f)
        assertEquals(0f, square.left, 0.01f)
        assertEquals(60f, square.top, 0.01f)
    }

    @Test
    fun computeBaseHalfExtents_matchesOpenGlOverlayMvpFormula() {
        // Wide text (aspect 3.0) on 9:16 canvas: hh * aScreen = (0.6/3) * (9/16) = 0.1125 <= 0.6 -> unclamped
        val (wideHw, wideHh) = PreviewOverlayBoxMath.computeBaseHalfExtents(
            textureAspect = 3.0f,
            canvasAspect = 9f / 16f
        )
        assertEquals(0.6f, wideHw, 0.0001f)
        assertEquals(0.2f, wideHh, 0.0001f)

        // Tall multiline text (aspect 0.5) on 16:9 canvas:
        // initial hh = 1.2, hh * (16/9) = 2.1333 > 0.6 -> scaled down so hh * aScreen == 0.6
        val aspect16x9 = 16f / 9f
        val (tallHw, tallHh) = PreviewOverlayBoxMath.computeBaseHalfExtents(
            textureAspect = 0.5f,
            canvasAspect = aspect16x9
        )
        assertEquals(0.6f, tallHh * aspect16x9, 0.0001f)
        assertEquals(0.5f, tallHw / tallHh, 0.0001f)
    }

    @Test
    fun resolveOverlayTextureAspect_prefersLiveBakedAspectForText() {
        val item = OverlayItem(
            id = "t1",
            type = LayerType.TEXT,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L,
            text = "Hi"
        )
        val fromBaked = PreviewOverlayBoxMath.resolveOverlayTextureAspect(item) { 4.25f }
        assertEquals(4.25f, fromBaked, 0.001f)

        val fallback = PreviewOverlayBoxMath.resolveOverlayTextureAspect(item) { null }
        assertTrue(fallback > 0.4f && fallback <= 12.0f)

        // Cropped image overlay uses intrinsic aspect * crop ratios
        val img = OverlayItem(
            id = "img1",
            type = LayerType.IMAGE,
            laneIndex = 0,
            zIndex = 0,
            startUs = 0L,
            endUs = 3_000_000L,
            intrinsicWidth = 2000,
            intrinsicHeight = 1000,
            cropLeft = 0.25f,
            cropRight = 0.75f,
            cropTop = 0f,
            cropBottom = 1f
        )
        assertEquals(1.0f, PreviewOverlayBoxMath.resolveOverlayTextureAspect(img), 0.001f)
    }

    @Test
    fun computeQuadMetrics_includesViewportTopOffsetForLetterboxedCanvas() {
        val viewport = PreviewOverlayBoxMath.computePreviewViewport(1080f, 1000f, 16f / 9f)
        val transform = ClipTransform(scale = 1.5f, panX = 0.1f, panY = -0.2f, rotationDeg = 0f)
        val metrics = PreviewOverlayBoxMath.computeQuadMetrics(
            itemType = LayerType.TEXT,
            transform = transform,
            textureAspect = 2.0f,
            canvasAspect = 16f / 9f,
            viewport = viewport,
            textPadPx = 12f,
            minBoxWPx = 120f,
            minBoxHPx = 80f,
            minHandleSeparationPx = 100f
        )

        val expectedCx = viewport.left + viewport.width / 2f + 0.1f * viewport.width
        val expectedCy = viewport.top + viewport.height / 2f - (-0.2f) * viewport.height
        assertEquals(expectedCx, metrics.centerX, 0.01f)
        assertEquals(expectedCy, metrics.centerY, 0.01f)
        assertEquals(metrics.baseHw * 1.5f * viewport.width, metrics.rawQuadW, 0.01f)
        assertEquals(metrics.baseHh * 1.5f * viewport.width, metrics.rawQuadH, 0.01f)
    }

    @Test
    fun hitTestHandle_picksNearestHandleEvenOnCompactOrRotatedBox() {
        val viewport = PreviewOverlayBoxMath.PreviewViewportRect(0f, 0f, 1000f, 1000f)
        val metrics = PreviewOverlayBoxMath.computeQuadMetrics(
            itemType = LayerType.TEXT,
            transform = ClipTransform(scale = 0.25f, panX = 0f, panY = 0f, rotationDeg = 45f),
            textureAspect = 1.5f,
            canvasAspect = 1f,
            viewport = viewport,
            textPadPx = 8f,
            minBoxWPx = 64f,
            minBoxHPx = 44f,
            minHandleSeparationPx = 56f
        )
        val handles = PreviewOverlayBoxMath.computeHandlePositions(metrics, rotationDeg = 45f)
        val hitRadius = 84f // Intentionally large enough that neighboring handles overlap

        // Each handle center must strictly resolve to itself (nearest Euclidean wins)
        assertEquals(
            PreviewOverlayBoxMath.HANDLE_DELETE,
            PreviewOverlayBoxMath.hitTestHandle(handles.topLeft, handles, LayerType.TEXT, hitRadius)
        )
        assertEquals(
            PreviewOverlayBoxMath.HANDLE_EDIT_TEXT,
            PreviewOverlayBoxMath.hitTestHandle(handles.topRight, handles, LayerType.TEXT, hitRadius)
        )
        assertEquals(
            PreviewOverlayBoxMath.HANDLE_DUPLICATE,
            PreviewOverlayBoxMath.hitTestHandle(handles.bottomLeft, handles, LayerType.TEXT, hitRadius)
        )
        assertEquals(
            PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE,
            PreviewOverlayBoxMath.hitTestHandle(handles.bottomRight, handles, LayerType.TEXT, hitRadius)
        )
        assertEquals(
            PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE,
            PreviewOverlayBoxMath.hitTestHandle(handles.rightMid, handles, LayerType.TEXT, hitRadius)
        )

        // Non-TEXT overlays must NOT trigger HANDLE_EDIT_TEXT at topRight
        val stickerHit = PreviewOverlayBoxMath.hitTestHandle(handles.topRight, handles, LayerType.STICKER, 20f)
        assertEquals(PreviewOverlayBoxMath.HANDLE_BODY, stickerHit)
    }

    @Test
    fun isPointInsideBox_accountsForRotation() {
        val viewport = PreviewOverlayBoxMath.PreviewViewportRect(0f, 0f, 1000f, 1000f)
        val metrics = PreviewOverlayBoxMath.OverlayQuadMetrics(
            baseHw = 0.4f,
            baseHh = 0.1f,
            rawQuadW = 400f,
            rawQuadH = 100f,
            boxW = 400f,
            boxH = 100f,
            handleBoxW = 400f,
            handleBoxH = 100f,
            centerX = 500f,
            centerY = 500f
        )
        // Rotated 90°: box is now 100px wide (x: 450..550) and 400px tall (y: 300..700)
        assertTrue(PreviewOverlayBoxMath.isPointInsideBox(Offset(500f, 680f), metrics, 90f))
        assertFalse(PreviewOverlayBoxMath.isPointInsideBox(Offset(680f, 500f), metrics, 90f))
    }

    @Test
    fun computeBottomRightHandleScale_isAnchorBasedAndZeroDrift() {
        val center = Offset(500f, 500f)
        val downPos = Offset(600f, 500f) // distance = 100
        // Double distance -> double scale
        val doubled = PreviewOverlayBoxMath.computeBottomRightHandleScale(
            initialScale = 1.2f,
            center = center,
            downPos = downPos,
            currPos = Offset(700f, 500f),
            minAnchorDistPx = 16f
        )
        assertEquals(2.4f, doubled, 0.001f)

        // Returning to start position recovers exact initial scale with zero drift
        val returned = PreviewOverlayBoxMath.computeBottomRightHandleScale(
            initialScale = 1.2f,
            center = center,
            downPos = downPos,
            currPos = downPos,
            minAnchorDistPx = 16f
        )
        assertEquals(1.2f, returned, 0.0001f)

        // Clamped cleanly to unified bounds [0.2, 6.0]
        val clampedMax = PreviewOverlayBoxMath.computeBottomRightHandleScale(
            initialScale = 2.0f,
            center = center,
            downPos = downPos,
            currPos = Offset(1500f, 500f),
            minAnchorDistPx = 16f
        )
        assertEquals(PreviewOverlayBoxMath.MAX_OVERLAY_SCALE, clampedMax, 0.0001f)

        val clampedMin = PreviewOverlayBoxMath.computeBottomRightHandleScale(
            initialScale = 0.5f,
            center = center,
            downPos = downPos,
            currPos = center,
            minAnchorDistPx = 16f
        )
        assertEquals(PreviewOverlayBoxMath.MIN_OVERLAY_SCALE, clampedMin, 0.0001f)
    }

    @Test
    fun computeRotationDeltaDeg_wrapsAcross180AndGuardsNearCenter() {
        val center = Offset(500f, 500f)
        // Crossing -180° / +180° boundary clockwise (from 175° to -175° = +10°)
        val rad1 = Math.toRadians(175.0)
        val rad2 = Math.toRadians(-175.0)
        val prev = Offset(center.x + 100f * cos(rad1).toFloat(), center.y + 100f * sin(rad1).toFloat())
        val curr = Offset(center.x + 100f * cos(rad2).toFloat(), center.y + 100f * sin(rad2).toFloat())
        val delta = PreviewOverlayBoxMath.computeRotationDeltaDeg(center, prev, curr, minRadiusPx = 12f)
        assertEquals(10f, delta, 0.05f)

        // Near center -> guarded to 0f to prevent erratic 180° flips
        val guarded = PreviewOverlayBoxMath.computeRotationDeltaDeg(
            center = center,
            prevPos = Offset(505f, 500f),
            currPos = Offset(495f, 500f),
            minRadiusPx = 12f
        )
        assertEquals(0f, guarded, 0.0001f)
    }

    @Test
    fun computeRightMidHandleScale_projectsOntoRotatedLocalXAxisIgnoringPerpendicularWobble() {
        val center = Offset(500f, 500f)
        // Text rotated 90° clockwise: local +X points straight down (0, +1), perpendicular is horizontal
        val downPos = Offset(500f, 600f) // projection along +Y is +100
        // Move perpendicular (+200 in X) while keeping projection at +150 in Y
        val scaled = PreviewOverlayBoxMath.computeRightMidHandleScale(
            initialScale = 1.0f,
            center = center,
            downPos = downPos,
            currPos = Offset(700f, 650f),
            rotationDeg = 90f,
            minAnchorProjPx = 16f
        )
        assertEquals(1.5f, scaled, 0.001f)
    }

    @Test
    fun computeOverlaySnap_enforcesAxisIsolationAndTrueRotatedEdgeSnapping() {
        // 1. Pan-only gesture MUST NOT alter slight rotation (2°) or near-100% scale (1.02f)
        val panOnly = PreviewOverlayBoxMath.computeOverlaySnap(
            rawPanX = 0.01f,
            rawPanY = -0.01f,
            rawScale = 1.02f,
            rawRotationDeg = 2.0f,
            baseHw = 0.6f,
            baseHh = 0.2f,
            canvasAspect = 9f / 16f,
            allowPanSnap = true,
            allowScaleSnap = false,
            allowRotationSnap = false
        )
        assertEquals(0f, panOnly.panX, 0.0001f)
        assertEquals(0f, panOnly.panY, 0.0001f)
        assertTrue(panOnly.snapCenterX && panOnly.snapCenterY)
        assertEquals(1.02f, panOnly.scale, 0.0001f)
        assertEquals(2.0f, panOnly.rotationDeg, 0.0001f)
        assertFalse(panOnly.snapScale100)
        assertFalse(panOnly.snapRotationCardinal)

        // 2. Handle Scale+Rotate MUST NOT alter panX/panY even when near center
        val handleScaleRotate = PreviewOverlayBoxMath.computeOverlaySnap(
            rawPanX = 0.015f,
            rawPanY = -0.015f,
            rawScale = 1.02f,
            rawRotationDeg = 88.5f,
            baseHw = 0.6f,
            baseHh = 0.2f,
            canvasAspect = 9f / 16f,
            allowPanSnap = false,
            allowScaleSnap = true,
            allowRotationSnap = true
        )
        assertEquals(0.015f, handleScaleRotate.panX, 0.0001f)
        assertEquals(-0.015f, handleScaleRotate.panY, 0.0001f)
        assertFalse(handleScaleRotate.snapCenterX || handleScaleRotate.snapCenterY)
        assertEquals(1.0f, handleScaleRotate.scale, 0.0001f)
        assertEquals(90f, handleScaleRotate.rotationDeg, 0.0001f)
        assertTrue(handleScaleRotate.snapScale100 && handleScaleRotate.snapRotationCardinal)

        // 3. True rotated-AABB edge flush snap:
        // baseHw = 0.6, baseHh = 0.2, scale = 1.0 -> halfW = 0.3, halfH = 0.1 (in previewW units)
        // At rotation = 0°: left edge flush when panX = -0.5 + 0.3 = -0.2
        val flushLeft0 = PreviewOverlayBoxMath.computeOverlaySnap(
            rawPanX = -0.19f,
            rawPanY = 0.25f,
            rawScale = 1.0f,
            rawRotationDeg = 0f,
            baseHw = 0.6f,
            baseHh = 0.2f,
            canvasAspect = 9f / 16f,
            allowPanSnap = true,
            allowScaleSnap = false,
            allowRotationSnap = false
        )
        assertTrue(flushLeft0.snapEdgeLeft)
        assertEquals(-0.2f, flushLeft0.panX, 0.0001f)

        // At rotation = 90°: half-width along screen X becomes halfH = 0.1 -> left edge flush at panX = -0.4
        val flushLeft90 = PreviewOverlayBoxMath.computeOverlaySnap(
            rawPanX = -0.39f,
            rawPanY = 0.25f,
            rawScale = 1.0f,
            rawRotationDeg = 90f,
            baseHw = 0.6f,
            baseHh = 0.2f,
            canvasAspect = 9f / 16f,
            allowPanSnap = true,
            allowScaleSnap = false,
            allowRotationSnap = false
        )
        assertTrue(flushLeft90.snapEdgeLeft)
        assertEquals(-0.4f, flushLeft90.panX, 0.0001f)
    }

    @Test
    fun formatTransformBadge_reportsActiveHandleFeedbackCleanly() {
        val initial = ClipTransform(scale = 1.0f, panX = 0f, panY = 0f, rotationDeg = 0f)
        val rightScaleSnap = PreviewOverlayBoxMath.OverlaySnapResult(
            panX = 0f, panY = 0f, scale = 1.35f, rotationDeg = 0f,
            snapCenterX = false, snapCenterY = false,
            snapEdgeLeft = false, snapEdgeRight = false,
            snapEdgeTop = false, snapEdgeBottom = false,
            snapScale100 = false, snapRotationCardinal = false
        )
        assertEquals(
            "135%",
            PreviewOverlayBoxMath.formatTransformBadge(
                PreviewOverlayBoxMath.HANDLE_RIGHT_SCALE, 1, initial, rightScaleSnap
            )
        )

        val panOnlySnap = rightScaleSnap.copy(scale = 1.0f, rotationDeg = 0f)
        assertNull(
            PreviewOverlayBoxMath.formatTransformBadge(
                PreviewOverlayBoxMath.HANDLE_BODY, 1, initial, panOnlySnap
            )
        )

        val cardinalAnd100 = rightScaleSnap.copy(
            scale = 1.0f, rotationDeg = 90f, snapScale100 = true, snapRotationCardinal = true
        )
        assertEquals(
            "90° • 100%",
            PreviewOverlayBoxMath.formatTransformBadge(
                PreviewOverlayBoxMath.HANDLE_SCALE_ROTATE, 1, initial, cardinalAnd100
            )
        )
    }

    @Test
    fun computeDuplicateOffset_keepsDuplicateVisibleAndStaysWithinSafeBounds() {
        val (dx1, dy1) = PreviewOverlayBoxMath.computeDuplicateOffset(0f, 0f)
        assertEquals(0.06f, dx1, 0.0001f)
        assertEquals(-0.06f, dy1, 0.0001f)

        // Near bottom-right corner -> flips direction inward instead of clipping off-screen
        val (dx2, dy2) = PreviewOverlayBoxMath.computeDuplicateOffset(0.40f, -0.40f)
        assertTrue(dx2 < 0.40f && dx2 >= -0.45f)
        assertTrue(dy2 > -0.40f && dy2 <= 0.45f)
    }

    @Test
    fun computeDesiredTextWrapWidthPx_narrowsOnLeftDragWidensOnRightDragAndRespectsBounds() {
        // 3-word text: unscaled textW=500, padX=50 -> bmpW=600, effScale=1.0, rendered quadW=600px (1:1)
        val downPos = Offset(800f, 500f)

        // Drag LEFT by 100px -> symmetric delta = -200px -> desired bmpW=400 -> textW=300
        val narrowed = PreviewOverlayBoxMath.computeDesiredTextWrapWidthPx(
            downPos = downPos,
            currPos = Offset(700f, 500f),
            rotationDeg = 0f,
            initialQuadWidthPx = 600f,
            initialBmpWidthPx = 600,
            initialPadXPx = 50,
            effScale = 1.0f,
            minWrapWidthPx = 180,
            maxWrapWidthPx = 500
        )
        assertEquals(300, narrowed)

        // Drag far LEFT past min -> clamps cleanly to minWrapWidthPx (180)
        val clampedMin = PreviewOverlayBoxMath.computeDesiredTextWrapWidthPx(
            downPos = downPos,
            currPos = Offset(400f, 500f),
            rotationDeg = 0f,
            initialQuadWidthPx = 600f,
            initialBmpWidthPx = 600,
            initialPadXPx = 50,
            effScale = 1.0f,
            minWrapWidthPx = 180,
            maxWrapWidthPx = 500
        )
        assertEquals(180, clampedMin)

        // Starting narrow (textW=200, padX=50 -> bmpW=300, quadW=300) and dragging RIGHT by 150px ->
        // symmetric delta = +300 -> desired bmpW=600 -> textW=500 == maxWrapWidthPx -> returns 0 (natural unwrapped)
        val unwrapped = PreviewOverlayBoxMath.computeDesiredTextWrapWidthPx(
            downPos = Offset(650f, 500f),
            currPos = Offset(800f, 500f),
            rotationDeg = 0f,
            initialQuadWidthPx = 300f,
            initialBmpWidthPx = 300,
            initialPadXPx = 50,
            effScale = 1.0f,
            minWrapWidthPx = 180,
            maxWrapWidthPx = 500
        )
        assertEquals(0, unwrapped)

        // Single short word where min == max returns 0 cleanly
        val singleWord = PreviewOverlayBoxMath.computeDesiredTextWrapWidthPx(
            downPos = downPos,
            currPos = Offset(600f, 500f),
            rotationDeg = 0f,
            initialQuadWidthPx = 200f,
            initialBmpWidthPx = 200,
            initialPadXPx = 50,
            effScale = 1.0f,
            minWrapWidthPx = 100,
            maxWrapWidthPx = 100
        )
        assertEquals(0, singleWord)
    }

    @Test
    fun computeDesiredTextWrapWidthPx_projectsOntoRotatedLocalXAxisAndScalesByEffScale() {
        // Text rotated 90° clockwise: local +X points straight down (+Y), horizontal wobble is ignored.
        // effScale = 2.0: scaled textW=1000, padX=100 -> bmpW=1200, quadW=600 (0.5 screen px per scaled bake px)
        val downPos = Offset(500f, 800f)
        // Move UP by 50px along -Y (local -X -> narrow) with huge +300px perpendicular X wobble
        // deltaProj = -50px -> desiredQuadW = 500 -> desiredBmpW = 1000 -> desiredScaledTextW = 800 -> unscaled = 400
        val wrapped = PreviewOverlayBoxMath.computeDesiredTextWrapWidthPx(
            downPos = downPos,
            currPos = Offset(800f, 750f),
            rotationDeg = 90f,
            initialQuadWidthPx = 600f,
            initialBmpWidthPx = 1200,
            initialPadXPx = 100,
            effScale = 2.0f,
            minWrapWidthPx = 180,
            maxWrapWidthPx = 500
        )
        assertEquals(400, wrapped)
    }

    @Test
    fun computeConstantFontScale_keepsVisualFontSizeInvariantAcrossWrappingAndAspectRatios() {
        // Case 1: 9:16 portrait canvas — 1-line "One Two Three" (600x150) wraps to 3 lines (280x380)
        val aspect9x16 = 9f / 16f
        val previewW = 1080f
        val initScale = 1.0f
        val (baseHw0, baseHh0) = PreviewOverlayBoxMath.computeBaseHalfExtents(600f / 150f, aspect9x16)
        val initPxPerBakeW = (baseHw0 * initScale * previewW) / 600f
        val initPxPerBakeH = (baseHh0 * initScale * previewW) / 150f

        val newScale = PreviewOverlayBoxMath.computeConstantFontScale(
            initialScale = initScale,
            initialBmpW = 600,
            initialBmpH = 150,
            newBmpW = 280,
            newBmpH = 380,
            canvasAspect = aspect9x16
        )
        val (baseHw1, baseHh1) = PreviewOverlayBoxMath.computeBaseHalfExtents(280f / 380f, aspect9x16)
        val newPxPerBakeW = (baseHw1 * newScale * previewW) / 280f
        val newPxPerBakeH = (baseHh1 * newScale * previewW) / 380f

        assertEquals(initPxPerBakeW, newPxPerBakeW, 0.001f)
        assertEquals(initPxPerBakeH, newPxPerBakeH, 0.001f)

        // Case 2: 16:9 landscape canvas where tall wrapped text hits hh * aScreen > 0.6f clamp
        val aspect16x9 = 16f / 9f
        val (landHw0, _) = PreviewOverlayBoxMath.computeBaseHalfExtents(600f / 150f, aspect16x9)
        val landInitPxPerBake = (landHw0 * initScale * previewW) / 600f

        val landNewScale = PreviewOverlayBoxMath.computeConstantFontScale(
            initialScale = initScale,
            initialBmpW = 600,
            initialBmpH = 150,
            newBmpW = 200,
            newBmpH = 600,
            canvasAspect = aspect16x9
        )
        val (landHw1, landHh1) = PreviewOverlayBoxMath.computeBaseHalfExtents(200f / 600f, aspect16x9)
        assertEquals(landInitPxPerBake, (landHw1 * landNewScale * previewW) / 200f, 0.001f)
        assertEquals(landInitPxPerBake, (landHh1 * landNewScale * previewW) / 600f, 0.001f)

        // Round-trip back to original 600x150 recovers exact initialScale with zero drift
        val roundTripScale = PreviewOverlayBoxMath.computeConstantFontScale(
            initialScale = landNewScale,
            initialBmpW = 200,
            initialBmpH = 600,
            newBmpW = 600,
            newBmpH = 150,
            canvasAspect = aspect16x9
        )
        assertEquals(initScale, roundTripScale, 0.001f)
    }

    @Test
    fun computeBottomRightHandleScale_preservesLowCompensatedScaleWithoutJumping() {
        val center = Offset(500f, 500f)
        val downPos = Offset(600f, 500f)
        val unchanged = PreviewOverlayBoxMath.computeBottomRightHandleScale(
            initialScale = 0.12f,
            center = center,
            downPos = downPos,
            currPos = downPos,
            minAnchorDistPx = 16f
        )
        assertEquals(0.12f, unchanged, 0.0001f)
    }

    @Test
    fun formatTextWrapBadge_formatsSingularAndPluralLineCounts() {
        assertEquals("1 line", PreviewOverlayBoxMath.formatTextWrapBadge(1))
        assertEquals("2 lines", PreviewOverlayBoxMath.formatTextWrapBadge(2))
        assertEquals("3 lines", PreviewOverlayBoxMath.formatTextWrapBadge(3))
    }
}

