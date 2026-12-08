/**
 * Feature:     pip
 * File role:   renderer
 * Responsible: Isolated preview renderer for VIDEO (PiP) overlay items on the GL thread
 * Depends on:  core/feature, engine/LayerPlan, engine/RenderServices
 * Used by:     PipFeature, OverlayStagePass
 * Never touches: PreviewRenderer directly, TransitionRenderer directly, other features
 */
package com.flowcut.app.features.pip

import com.flowcut.app.core.feature.LayerItem
import com.flowcut.app.core.feature.LayerRenderer
import com.flowcut.app.core.feature.PassCtx
import com.flowcut.app.engine.AnimatedTransformEvaluator
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import com.flowcut.app.engine.RenderServices
import com.flowcut.app.engine.RenderServicesAware

/**
 * Isolated preview renderer for the VIDEO (PiP) layer kind.
 * Contains all VIDEO-specific preview rendering logic previously in PreviewRenderer / LegacyLayerRenderer.
 */
class PipLayerRenderer(
    var services: RenderServices? = null
) : LayerRenderer, RenderServicesAware {

    override val id: String = ID
    override val kinds: Set<String> = KINDS

    private val animEvaluator = AnimatedTransformEvaluator()

    override fun attachRenderServices(services: RenderServices) {
        this.services = services
    }

    override fun onGlCreated() {
        // Texture decoding and GL upload happen on-demand via pipTextureProvider
    }

    override fun onGlDestroyed() {
        // Release any plugin-owned state or resources
    }

    override fun draw(layer: LayerItem, ctx: PassCtx, selected: Boolean) {
        val item = layer as? OverlayItem ?: return
        if (item.type != LayerType.VIDEO) return

        val effTransform = animEvaluator.evaluate(item, ctx.tUs)
        if (effTransform.opacity <= 0.001f) return

        val s = services ?: return
        val cached = s.pipTextureProvider.getVideoTexture(item, ctx.tUs) ?: return

        if (cached.texId > 0) {
            val stMat = if (cached.isExternalOes) cached.stMatrix else null
            if (stMat != null && s.quadDrawer.supportsDirectOesOverlay) {
                val drawn = s.quadDrawer.drawOverlayOesQuadWithClipAdjust(
                    oesTexId = cached.texId,
                    stMatrix = stMat,
                    texWidth = cached.width,
                    texHeight = cached.height,
                    transform = effTransform,
                    opacity = effTransform.opacity,
                    displayWidth = ctx.outputWidth,
                    displayHeight = ctx.outputHeight,
                    cropLeft = item.cropLeft,
                    cropTop = item.cropTop,
                    cropRight = item.cropRight,
                    cropBottom = item.cropBottom,
                    maskType = item.maskType,
                    maskFeather = item.maskFeather,
                    maskInvert = item.maskInvert,
                    chromaEnabled = item.chromaEnabled,
                    chromaColorArgb = item.chromaColorArgb,
                    chromaThreshold = item.chromaThreshold,
                    chromaBlend = item.chromaBlend,
                    colorAdjust = item.colorAdjust,
                    legacyBrightness = item.adjustBrightness,
                    legacyContrast = item.adjustContrast,
                    legacySaturation = item.adjustSaturation,
                    legacyClarity = item.adjustClarity,
                    legacyUhd = item.adjustUhd
                )
                if (drawn) return
                // Direct OES failed mid-frame: re-query provider so OverlayTextureCache can immediately
                // blit the latched OES SurfaceTexture into a real GL_TEXTURE_2D on this exact frame.
                val fallback = s.pipTextureProvider.getVideoTexture(item, ctx.tUs) ?: cached
                // Fallback PipOesBlitter.blit() mutates raw GL program/FBO/OES texture state mid-batch;
                // invalidate QuadDrawer's GlStateCache so the subsequent 2D draw never skips rebinding.
                s.quadDrawer.invalidateGlStateCache()
                if (fallback.texId > 0) {
                    s.quadDrawer.drawOverlayQuadWithClipAdjust(
                        texId = fallback.texId,
                        texWidth = fallback.width,
                        texHeight = fallback.height,
                        transform = effTransform,
                        opacity = effTransform.opacity,
                        displayWidth = ctx.outputWidth,
                        displayHeight = ctx.outputHeight,
                        cropLeft = item.cropLeft,
                        cropTop = item.cropTop,
                        cropRight = item.cropRight,
                        cropBottom = item.cropBottom,
                        maskType = item.maskType,
                        maskFeather = item.maskFeather,
                        maskInvert = item.maskInvert,
                        chromaEnabled = item.chromaEnabled,
                        chromaColorArgb = item.chromaColorArgb,
                        chromaThreshold = item.chromaThreshold,
                        chromaBlend = item.chromaBlend,
                        colorAdjust = item.colorAdjust,
                        legacyBrightness = item.adjustBrightness,
                        legacyContrast = item.adjustContrast,
                        legacySaturation = item.adjustSaturation,
                        legacyClarity = item.adjustClarity,
                        legacyUhd = item.adjustUhd
                    )
                }
                return
            }
            s.quadDrawer.drawOverlayQuadWithClipAdjust(
                texId = cached.texId,
                texWidth = cached.width,
                texHeight = cached.height,
                transform = effTransform,
                opacity = effTransform.opacity,
                displayWidth = ctx.outputWidth,
                displayHeight = ctx.outputHeight,
                cropLeft = item.cropLeft,
                cropTop = item.cropTop,
                cropRight = item.cropRight,
                cropBottom = item.cropBottom,
                maskType = item.maskType,
                maskFeather = item.maskFeather,
                maskInvert = item.maskInvert,
                chromaEnabled = item.chromaEnabled,
                chromaColorArgb = item.chromaColorArgb,
                chromaThreshold = item.chromaThreshold,
                chromaBlend = item.chromaBlend,
                colorAdjust = item.colorAdjust,
                legacyBrightness = item.adjustBrightness,
                legacyContrast = item.adjustContrast,
                legacySaturation = item.adjustSaturation,
                legacyClarity = item.adjustClarity,
                legacyUhd = item.adjustUhd
            )
        }
    }

    companion object {
        const val ID = "pip_layer_renderer"
        const val KIND_VIDEO = "VIDEO"
        val KINDS: Set<String> = setOf(KIND_VIDEO)
    }
}
