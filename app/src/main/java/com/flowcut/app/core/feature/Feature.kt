package com.flowcut.app.core.feature

import androidx.compose.runtime.Stable
import com.flowcut.app.core.timeline.TimelineSnapshot

/**
 * Context provided to [LanePainter] during draw phase.
 * Pure Kotlin interface; drawing primitives are abstracted so core has zero UI framework dependencies.
 */
interface PainterCtx {
    val snapshot: TimelineSnapshot
    val halfWidthPx: Float
    val offsetPx: Long
    val pxPerUs: Double
    val leftMs: Long
    val rightMs: Long
    val density: Float

    fun timeMsToX(timeMs: Long): Float
    fun timeUsToX(timeUs: Long): Float

    // Drawing primitives
    fun drawRect(x: Float, y: Float, width: Float, height: Float, colorArgb: Int)
    fun drawText(text: String, x: Float, y: Float, colorArgb: Int, fontSizeSp: Float = 12f)
}

/**
 * Contributed by a feature to paint items on its assigned timeline lanes (UI thread).
 */
@Stable
interface LanePainter {
    fun draw(ctx: PainterCtx, laneIndex: Int, from: Int, to: Int)
}

