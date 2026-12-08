package com.flowcut.app.engine

/**
 * Holder for a baked OpenGL texture or a zero-copy external OES SurfaceTexture.
 */
interface LayerTexture {
    val texId: Int
    val width: Int
    val height: Int
    /** True when [texId] is bound to `GL_TEXTURE_EXTERNAL_OES` instead of `GL_TEXTURE_2D`. */
    val isExternalOes: Boolean get() = false
    /** 4x4 `SurfaceTexture.getTransformMatrix()` array when [isExternalOes] is true. */
    val stMatrix: FloatArray? get() = null
}

/**
 * Narrow texture provider interface allowing layer renderers to obtain baked textures
 * and release their kind's cache entries without accessing internal cache structures.
 */
interface TextureProvider {
    fun getTexture(item: OverlayItem): LayerTexture?
    fun getTexture(
        item: OverlayItem,
        overlayScale: Float,
        displayWidth: Int,
        displayHeight: Int
    ): LayerTexture? = getTexture(item)
    fun releaseTexture(itemId: String)
    fun releaseKind(kind: String)
}

/**
 * Narrow video texture provider interface allowing layer renderers to obtain
 * dynamic frame-accurate video textures without accessing internal cache structures.
 */
interface PipTextureProvider {
    /**
     * Optional zero-allocation frame-start hook invoked once per GL frame before any overlay
     * layer draws, enabling coordinated multi-layer PIP scheduling, active-set eviction
     * protection, and adaptive budget updates across up to 4 concurrent PIP layers.
     */
    fun beginFrame(timelineUs: Long, plan: CompiledLayerPlan, activeLayerSet: ActiveLayerSet) {}
    fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture?
    fun releaseTexture(itemId: String)
}

/**
 * Narrow quad drawing interface allowing layer renderers to draw overlay quads
 * without accessing TransitionRenderer or PreviewRenderer directly.
 */
interface QuadDrawer {
    /**
     * True when this QuadDrawer supports zero-copy compositing of `GL_TEXTURE_EXTERNAL_OES`
     * video textures directly onto the output framebuffer without an intermediate FBO blit.
     */
    val supportsDirectOesOverlay: Boolean get() = false

    /**
     * Optional zero-allocation batch scope invoked once per frame around all overlay quad draws
     * in OverlayStagePass, eliminating per-quad GL_BLEND, VAO, program, and uniform state churn
     * when compositing 40+ simultaneous Text/Sticker/PIP layers.
     */
    fun beginOverlayBatch() {}
    fun endOverlayBatch() {}

    /**
     * Invalidates cached program/texture/batch bindings after an external direct GL pass
     * (e.g., `PipOesBlitter.blit` mid-batch fallback or `OverlayTextureCache.beginFrame`)
     * mutates GL state directly outside the quad drawer's state cache.
     */
    fun invalidateGlStateCache() {}

    fun drawOverlayQuad(
        texId: Int,
        texWidth: Int,
        texHeight: Int,
        transform: ClipTransform,
        opacity: Float = 1.0f,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f,
        maskType: Int = 0,
        maskFeather: Float = 0.05f,
        maskInvert: Boolean = false,
        chromaEnabled: Boolean = false,
        chromaColorArgb: Int = 0xFF00FF00.toInt(),
        chromaThreshold: Float = 0.25f,
        chromaBlend: Float = 0.10f,
        adjustBrightness: Float = 0.0f,
        adjustContrast: Float = 1.0f,
        adjustSaturation: Float = 1.0f,
        adjustClarity: Float = 0.0f,
        adjustUhd: Float = 0.0f
    )

    fun drawOverlayQuadWithClipAdjust(
        texId: Int,
        texWidth: Int,
        texHeight: Int,
        transform: ClipTransform,
        opacity: Float = 1.0f,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f,
        maskType: Int = 0,
        maskFeather: Float = 0.05f,
        maskInvert: Boolean = false,
        chromaEnabled: Boolean = false,
        chromaColorArgb: Int = 0xFF00FF00.toInt(),
        chromaThreshold: Float = 0.25f,
        chromaBlend: Float = 0.10f,
        colorAdjust: ClipColorAdjust = ClipColorAdjust.DEFAULT,
        legacyBrightness: Float = 0.0f,
        legacyContrast: Float = 1.0f,
        legacySaturation: Float = 1.0f,
        legacyClarity: Float = 0.0f,
        legacyUhd: Float = 0.0f
    ) {
        drawOverlayQuad(
            texId = texId,
            texWidth = texWidth,
            texHeight = texHeight,
            transform = transform,
            opacity = opacity,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropRight = cropRight,
            cropBottom = cropBottom,
            maskType = maskType,
            maskFeather = maskFeather,
            maskInvert = maskInvert,
            chromaEnabled = chromaEnabled,
            chromaColorArgb = chromaColorArgb,
            chromaThreshold = chromaThreshold,
            chromaBlend = chromaBlend,
            adjustBrightness = legacyBrightness,
            adjustContrast = legacyContrast,
            adjustSaturation = legacySaturation,
            adjustClarity = legacyClarity,
            adjustUhd = legacyUhd
        )
    }

    /**
     * Zero-copy direct compositing of an external OES `SurfaceTexture` onto the active framebuffer.
     * Eliminates per-PIP offscreen FBO attachment switches, RGBA8888 texture allocations, and
     * intermediate DRAM bandwidth on mobile TBDR GPUs. Returns true when drawn directly.
     */
    fun drawOverlayOesQuadWithClipAdjust(
        oesTexId: Int,
        stMatrix: FloatArray,
        texWidth: Int,
        texHeight: Int,
        transform: ClipTransform,
        opacity: Float = 1.0f,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920,
        cropLeft: Float = 0.0f,
        cropTop: Float = 0.0f,
        cropRight: Float = 1.0f,
        cropBottom: Float = 1.0f,
        maskType: Int = 0,
        maskFeather: Float = 0.05f,
        maskInvert: Boolean = false,
        chromaEnabled: Boolean = false,
        chromaColorArgb: Int = 0xFF00FF00.toInt(),
        chromaThreshold: Float = 0.25f,
        chromaBlend: Float = 0.10f,
        colorAdjust: ClipColorAdjust = ClipColorAdjust.DEFAULT,
        legacyBrightness: Float = 0.0f,
        legacyContrast: Float = 1.0f,
        legacySaturation: Float = 1.0f,
        legacyClarity: Float = 0.0f,
        legacyUhd: Float = 0.0f
    ): Boolean = false
}

/**
 * Narrow mosaic drawing interface allowing layer renderers to draw mosaic regions
 * without accessing TransitionRenderer or PreviewRenderer directly.
 */
interface MosaicDrawer {
    fun drawMosaicRegion(
        videoTexId: Int,
        videoMat: FloatArray,
        crop: FloatArray,
        transform: ClipTransform,
        mosaicStyle: Int = 0,
        mosaicIntensity: Float = 0.5f,
        mosaicFeather: Float = 0.05f,
        opacity: Float = 1.0f,
        displayWidth: Int = 1080,
        displayHeight: Int = 1920
    )
}

/**
 * Narrow services interface provided to layer renderers on the GL thread.
 * Decouples plugins from PreviewRenderer and TransitionRenderer internals.
 */
interface RenderServices {
    val quadDrawer: QuadDrawer
    val textureProvider: TextureProvider
    val mosaicDrawer: MosaicDrawer
    val pipTextureProvider: PipTextureProvider
}

/**
 * Optional interface for LayerRenderers requiring host RenderServices injection.
 */
interface RenderServicesAware {
    fun attachRenderServices(services: RenderServices)
}

/**
 * No-op implementation of MosaicDrawer for testing or fallbacks.
 */
class NoOpMosaicDrawer : MosaicDrawer {
    override fun drawMosaicRegion(
        videoTexId: Int,
        videoMat: FloatArray,
        crop: FloatArray,
        transform: ClipTransform,
        mosaicStyle: Int,
        mosaicIntensity: Float,
        mosaicFeather: Float,
        opacity: Float,
        displayWidth: Int,
        displayHeight: Int
    ) {
        // No-op
    }
}

/**
 * No-op implementation of PipTextureProvider for testing or fallbacks.
 */
class NoOpPipTextureProvider : PipTextureProvider {
    override fun getVideoTexture(item: OverlayItem, timelineUs: Long): LayerTexture? = null
    override fun releaseTexture(itemId: String) {}
}

/**
 * Default implementation of RenderServices.
 */
data class DefaultRenderServices(
    override val quadDrawer: QuadDrawer,
    override val textureProvider: TextureProvider,
    override val mosaicDrawer: MosaicDrawer = NoOpMosaicDrawer(),
    override val pipTextureProvider: PipTextureProvider = NoOpPipTextureProvider()
) : RenderServices {
    constructor(
        quadDrawer: QuadDrawer,
        textureProvider: TextureProvider
    ) : this(quadDrawer, textureProvider, NoOpMosaicDrawer(), NoOpPipTextureProvider())

    constructor(
        quadDrawer: QuadDrawer,
        textureProvider: TextureProvider,
        mosaicDrawer: MosaicDrawer
    ) : this(quadDrawer, textureProvider, mosaicDrawer, NoOpPipTextureProvider())
}
